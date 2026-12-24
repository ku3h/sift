package io.github.ku3h.sift.index;

import io.github.ku3h.sift.analysis.Analyzer;
import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Adds documents to the index on disk.
 *
 * <p>New documents gather in an index in memory, and once it holds about {@link Config#flushTokens()} terms it's
 * written out as a new segment. Pages are deleted or replaced by URL: a deleted page's bit is set in its segment,
 * and the segment gets a new deletes file at the next commit. Nothing a writer does is visible to readers, or
 * survives a crash, until {@link #commit()} returns. A commit writes out whatever is still in memory and the
 * segments' new deletes, then a new commit file listing every segment. A crash at any moment leaves the last commit
 * readable, and the next writer to open the directory deletes whatever the crashed one left half done.
 *
 * <p>Segments are merged on a background thread, so a search only has to visit a few. The policy is Lucene's
 * LogMergePolicy, simplified: going from the oldest segment, find the biggest segment left and every segment
 * within three quarters of a "level" of it (a level is a factor of {@link Config#mergeFactor()} in size), and merge
 * neighbouring runs of {@code mergeFactor} of them. Only neighbours merge, so documents keep the order they were
 * added in. Pages deleted while a merge runs are carried over to the new segment, which drops the pages that were
 * already deleted when it started. A merge's result becomes part of the index at the next commit. If a merge fails,
 * the index stays as it was and the writer's next call throws an {@link IOException} saying why, without doing
 * anything else; after that the writer carries on, and tries the merge again after its next flush.
 *
 * <p>Only one writer at a time: a lock on {@code write.lock} stops a second one, in this process or another, from
 * opening the same directory. Methods are synchronized, so threads can share a writer.
 */
public final class IndexWriter implements Closeable {
    /**
     * How a writer behaves.
     *
     * @param flushTokens how many terms gather in memory before they're written out as a segment. More means fewer,
     *                    bigger segments and more memory: a million terms take roughly 25 MB.
     * @param mergeFactor how many segments of about the same size are merged into one at a time
     */
    public record Config(long flushTokens, int mergeFactor) {
        public static final Config DEFAULT = new Config(2_000_000, 10);

        public Config {
            if (flushTokens < 1) throw new IllegalArgumentException("flushTokens must be at least 1, not " + flushTokens);
            if (mergeFactor < 2) throw new IllegalArgumentException("mergeFactor must be at least 2, not " + mergeFactor);
        }
    }

    /** The most documents an index can hold, deleted ones included until a merge drops them. */
    public static final int MAX_DOCS = PostingsWriter.MAX_DOC + 1;

    private static final String LOCK = "write.lock";
    /**
     * The files a writer may delete: a segment's files, its deletes, and a commit left half written. Nothing else in
     * the folder is ever touched, and the numbers are short enough to read as an int.
     */
    private static final Pattern OWN_FILE = Pattern.compile("seg(\\d{1,9})(?:\\.(?:"
            + String.join("|", SegmentInfo.EXTENSIONS) + ")|_\\d{1,9}\\.del)|" + Pattern.quote(Commit.TEMP));

    private final Path dir;
    private final Analyzer analyzer;
    private final Config config;
    private final FileChannel lock;
    private final List<Segment> segments; // committed or flushed since, in document order
    private Commit committed;
    private int nextSegment;
    private MemoryIndex buffer;
    private final Map<String, IntArray> bufferUrls = new HashMap<>();
    private final BitSet bufferDeleted = new BitSet();
    private boolean changed; // since the last commit
    private boolean closed;
    private Merge running; // at most one merge at a time
    private Throwable mergeFailure;
    /** Runs on the merge thread before each merge writes anything. Tests use it to hold a merge part way. */
    volatile Runnable beforeMerge = () -> { };

    /** A segment as the writer sees it, with deletes that may be newer than its last deletes file. */
    private static final class Segment {
        SegmentInfo info;
        final SegmentReader reader;
        DocBits deleted; // null while nothing is deleted
        int delCount;
        boolean dirty; // deleted has changes its deletes file doesn't
        Merge merging; // the merge this segment is part of, if any
        IntArray lateDeletes; // documents deleted since that merge started

        Segment(SegmentInfo info, SegmentReader reader) {
            this.info = info;
            this.reader = reader;
            this.deleted = reader.deleted() == null ? null : reader.deleted().copy();
            this.delCount = info.delCount();
        }

        boolean isDeleted(int doc) {
            return deleted != null && deleted.get(doc);
        }

        void delete(int doc) {
            if (deleted == null) deleted = new DocBits(info.maxDoc());
            deleted.set(doc);
            delCount++;
            dirty = true;
            if (merging != null) lateDeletes.add(doc);
        }

        int liveDocs() {
            return info.maxDoc() - delCount;
        }
    }

    /** Segments being merged into a new one, with their deletes as they were when it started. */
    private static final class Merge {
        final List<Segment> sources;
        final List<SegmentInfo> infos;
        final List<DocBits> deletedAtStart;
        final String name;
        volatile boolean aborted;
        boolean done; // the rest are guarded by the writer's lock
        Throwable failure;

        Merge(List<Segment> sources, String name) {
            this.sources = List.copyOf(sources);
            this.infos = sources.stream().map(source -> source.info).toList();
            this.deletedAtStart = new ArrayList<>();
            for (Segment source : sources) deletedAtStart.add(source.deleted == null ? null : source.deleted.copy());
            this.name = name;
        }
    }

    private IndexWriter(Path dir, Analyzer analyzer, Config config, FileChannel lock, Commit committed,
                        List<Segment> segments, int nextSegment) {
        this.dir = dir;
        this.analyzer = analyzer;
        this.config = config;
        this.lock = lock;
        this.committed = committed;
        this.segments = segments;
        this.nextSegment = nextSegment;
        this.buffer = new MemoryIndex(analyzer);
    }

    public static IndexWriter open(Path dir, Analyzer analyzer) throws IOException {
        return open(dir, analyzer, Config.DEFAULT);
    }

    /** Opens the index in a directory for writing, creating the directory if it doesn't exist. */
    public static IndexWriter open(Path dir, Analyzer analyzer, Config config) throws IOException {
        Files.createDirectories(dir);
        FileChannel lock = FileChannel.open(dir.resolve(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        List<Segment> segments = new ArrayList<>();
        try {
            FileLock held;
            try {
                held = lock.tryLock();
            } catch (OverlappingFileLockException e) {
                held = null; // this process holds it already
            }
            if (held == null) throw new IOException("another index writer has " + dir + " open");
            Commit committed = Commit.read(dir);
            if (committed == null) committed = Commit.empty();
            for (SegmentInfo info : committed.segments()) segments.add(new Segment(info, SegmentReader.open(dir, info)));
            // Number new segments past any file on disk, so a crashed writer's leftovers can never be mistaken for them.
            int next = committed.nextSegment();
            try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
                for (Path file : files) {
                    Matcher own = OWN_FILE.matcher(file.getFileName().toString());
                    if (own.matches() && own.group(1) != null) next = Math.max(next, Integer.parseInt(own.group(1)) + 1);
                }
            }
            IndexWriter writer = new IndexWriter(dir, analyzer, config, lock, committed, segments, next);
            writer.sweep();
            return writer;
        } catch (IOException | RuntimeException e) {
            for (Segment segment : segments) closeQuietly(segment, e);
            lock.close();
            throw e;
        }
    }

    /** Adds a document. Readers see it once a commit after this returns. */
    public synchronized void add(Document document) throws IOException {
        ensureOpen();
        checkMerges();
        if (docCount() >= MAX_DOCS) throw new IllegalStateException("the index already holds " + MAX_DOCS + " documents");
        int doc = buffer.add(document);
        bufferUrls.computeIfAbsent(document.url(), url -> new IntArray(1)).add(doc);
        changed = true;
        if (buffer.tokenCount() >= config.flushTokens()) flush();
    }

    /** Deletes every document with this URL. Readers stop finding them once a commit after this returns. */
    public synchronized void delete(String url) throws IOException {
        ensureOpen();
        checkMerges();
        IntArray buffered = bufferUrls.remove(url);
        if (buffered != null) {
            for (int i = 0; i < buffered.size(); i++) bufferDeleted.set(buffered.get(i));
            changed = true;
        }
        for (Segment segment : segments) {
            for (int doc : segment.reader.docsWithUrl(url)) {
                if (segment.isDeleted(doc)) continue;
                segment.delete(doc);
                changed = true;
            }
        }
    }

    /** Replaces every document with the new one's URL by the new one, in a single commit. */
    public synchronized void update(Document document) throws IOException {
        delete(document.url());
        add(document);
    }

    /**
     * Makes everything done since the last commit permanent and visible to readers that open the index from now on.
     * When this returns, it's on disk.
     */
    public synchronized void commit() throws IOException {
        ensureOpen();
        checkMerges();
        flush();
        if (!changed) return;
        // A segment whose pages are all deleted has nothing left to give; drop it rather than merge it.
        segments.removeIf(segment -> {
            boolean empty = segment.liveDocs() == 0 && segment.merging == null;
            if (empty) closeQuietly(segment);
            return empty;
        });
        for (Segment segment : segments) {
            if (!segment.dirty) continue;
            SegmentInfo info = segment.info.withDeletes(segment.info.delGen() + 1, segment.delCount);
            DeletesFile.write(dir, info, segment.deleted);
            segment.info = info;
            segment.dirty = false;
        }
        Commit next = new Commit(committed.generation() + 1, nextSegment, segments.stream().map(s -> s.info).toList());
        next.write(dir);
        committed = next;
        changed = false;
        sweep();
    }

    /** How many segments the index has right now, counting ones written since the last commit. */
    public synchronized int segmentCount() {
        return segments.size();
    }

    /** Waits until no merge is running and none is due, and throws if one failed. */
    public synchronized void waitForMerges() throws IOException {
        ensureOpen();
        while (running != null) {
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while waiting for merges");
            }
        }
        checkMerges();
    }

    /**
     * Merges every segment into one, dropping deleted pages, and waits until it's done. Searches over a single
     * segment are the fastest, so it suits an index that's built once and then only read. Like any merge, the result
     * becomes part of the index at the next commit.
     */
    public synchronized void forceMerge() throws IOException {
        ensureOpen();
        checkMerges();
        flush(); // which may start a merge of its own
        waitForMerges();
        boolean merged = segments.size() == 1 && segments.getFirst().delCount == 0;
        if (segments.isEmpty() || merged) return;
        // The merge thread does the work even here: interrupting a thread while it reads a file closes the file for
        // every thread, so the caller's thread never reads the segments.
        Merge merge = startMerge(segments);
        while (!merge.done) {
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while waiting for the merge, which carries on");
            }
        }
        if (merge.failure != null) {
            if (mergeFailure == merge.failure) mergeFailure = null; // reported here instead
            throw new IOException("merging the segments failed", merge.failure);
        }
        if (merge.aborted) throw new IOException("the index writer was closed before the merge finished");
    }

    /**
     * Closes the writer without committing: anything done since the last commit is dropped. A merge that's running
     * is called off.
     */
    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        boolean interrupted = false;
        if (running != null) running.aborted = true;
        while (running != null) {
            try {
                wait();
            } catch (InterruptedException e) {
                interrupted = true; // finish closing first: the merge thread still has files open
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        // A merge failure nothing has reported yet is reported now, so none goes unseen.
        boolean failed = mergeFailure != null;
        IOException failure = failed ? new IOException("a background merge failed", mergeFailure)
                : new IOException("closing the index writer failed");
        mergeFailure = null;
        for (Segment segment : segments) closeQuietly(segment, failure);
        segments.clear();
        buffer = null;
        try {
            sweep();
        } catch (IOException e) {
            failure.addSuppressed(e);
        }
        try {
            lock.close();
        } catch (IOException e) {
            failure.addSuppressed(e);
        }
        if (failed || failure.getSuppressed().length > 0) throw failure;
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("the index writer is closed");
    }

    /** Throws if a merge failed since the last time one was reported. Each failure is reported once. */
    private void checkMerges() throws IOException {
        Throwable failure = mergeFailure;
        if (failure == null) return;
        mergeFailure = null;
        throw new IOException("a background merge failed", failure);
    }

    private int docCount() {
        int docs = buffer.docCount();
        for (Segment segment : segments) docs += segment.info.maxDoc();
        return docs;
    }

    /** Writes the documents in memory out as a new segment. */
    private void flush() throws IOException {
        if (buffer.docCount() == 0) return;
        DocBits deleted = null;
        if (!bufferDeleted.isEmpty()) {
            deleted = new DocBits(buffer.docCount());
            for (int doc = bufferDeleted.nextSetBit(0); doc >= 0; doc = bufferDeleted.nextSetBit(doc + 1)) deleted.set(doc);
        }
        String name = "seg" + nextSegment++;
        SegmentInfo info = SegmentWriter.write(dir, name, List.of(new MemorySource(buffer)),
                Collections.singletonList(deleted), () -> false);
        if (info != null) segments.add(new Segment(info, SegmentReader.open(dir, info)));
        buffer = new MemoryIndex(analyzer);
        bufferUrls.clear();
        bufferDeleted.clear();
        maybeMerge();
    }

    /** Starts a merge on a background thread if one is due and none is running. */
    private void maybeMerge() {
        if (running != null || closed || mergeFailure != null) return;
        List<Segment> run = findMerge();
        if (run != null) startMerge(run);
    }

    /** Starts merging these segments on a thread of its own. */
    private Merge startMerge(List<Segment> sources) {
        Merge merge = new Merge(sources, "seg" + nextSegment++);
        for (Segment source : merge.sources) {
            source.merging = merge;
            source.lateDeletes = new IntArray(4);
        }
        running = merge;
        try {
            Thread.ofPlatform().name("sift-merge-" + merge.name).daemon(true).start(() -> runMerge(merge));
        } catch (Throwable t) { // no thread to be had: leave things as they were, rather than wait forever
            for (Segment source : merge.sources) {
                source.merging = null;
                source.lateDeletes = null;
            }
            running = null;
            throw t;
        }
        return merge;
    }

    /** The oldest run of segments due a merge, as LogMergePolicy picks them, or null if none is. */
    private List<Segment> findMerge() {
        int factor = config.mergeFactor();
        int count = segments.size();
        double[] levels = new double[count];
        for (int i = 0; i < count; i++) {
            levels[i] = Math.log(Math.max(1, segments.get(i).liveDocs())) / Math.log(factor);
        }
        int start = 0;
        while (start < count) {
            double top = levels[start];
            for (int i = start + 1; i < count; i++) top = Math.max(top, levels[i]);
            int upto = count - 1; // the last segment on the top level
            while (levels[upto] < top - 0.75) upto--;
            for (int end = start + factor; end <= upto + 1; start = end, end = start + factor) {
                List<Segment> run = segments.subList(start, end);
                if (run.stream().allMatch(segment -> segment.merging == null)) return new ArrayList<>(run);
            }
            start = upto + 1;
        }
        return null;
    }

    /** Writes the merged segment, without holding the writer's lock, then hands it to {@link #finishMerge}. */
    private void runMerge(Merge merge) {
        SegmentInfo info = null;
        Throwable failure = null;
        try {
            beforeMerge.run();
            // A merge reads every byte of its sources anyway; checking them first means damage is never copied on.
            for (SegmentInfo source : merge.infos) SegmentReader.verifySegmentFiles(dir, source);
            List<SegmentReader> readers = merge.sources.stream().map(source -> source.reader).toList();
            info = SegmentWriter.write(dir, merge.name, readers, merge.deletedAtStart, () -> merge.aborted);
        } catch (Throwable t) {
            failure = t;
        }
        finishMerge(merge, info, failure);
    }

    private synchronized void finishMerge(Merge merge, SegmentInfo info, Throwable failure) {
        try {
            if (failure != null || merge.aborted) {
                // A real failure counts even if the merge was being called off: damage found must never go unseen.
                if (failure != null && !(failure instanceof SegmentWriter.Aborted)) merge.failure = failure;
                if (info != null) deleteFiles(info);
                return;
            }
            Segment merged = null;
            if (info != null) {
                merged = new Segment(info, SegmentReader.open(dir, info));
                try {
                    carryOverDeletes(merge, merged);
                } catch (RuntimeException e) {
                    closeQuietly(merged);
                    throw e;
                }
            }
            // Nothing from here on can fail, so the segments are never left half swapped.
            int at = segments.indexOf(merge.sources.getFirst());
            segments.subList(at, at + merge.sources.size()).clear();
            if (merged != null) segments.add(at, merged);
            for (Segment source : merge.sources) closeQuietly(source);
            changed = true;
        } catch (IOException | RuntimeException e) {
            merge.failure = e;
            if (info != null) deleteFiles(info);
        } finally {
            if (merge.failure != null) mergeFailure = merge.failure;
            for (Segment source : merge.sources) {
                source.merging = null;
                source.lateDeletes = null;
            }
            merge.done = true;
            running = null;
            notifyAll();
            maybeMerge();
        }
    }

    /** Marks the pages deleted while the merge ran, which it copied, as deleted in the new segment too. */
    private static void carryOverDeletes(Merge merge, Segment merged) {
        int next = 0;
        for (int i = 0; i < merge.sources.size(); i++) {
            Segment source = merge.sources.get(i);
            DocBits before = merge.deletedAtStart.get(i);
            int[] newDocs = new int[source.info.maxDoc()];
            for (int doc = 0; doc < newDocs.length; doc++) newDocs[doc] = before != null && before.get(doc) ? -1 : next++;
            for (int k = 0; k < source.lateDeletes.size(); k++) merged.delete(newDocs[source.lateDeletes.get(k)]);
        }
    }

    private void deleteFiles(SegmentInfo info) {
        for (String name : info.files()) {
            try {
                Files.deleteIfExists(dir.resolve(name));
            } catch (IOException e) {
                // The next sweep tries again.
            }
        }
    }

    /**
     * Deletes the writer's own files that neither the last commit nor the writer's current segments use: leftovers
     * of a crash, segments flushed but never committed, and segments merged away. A file that can't be deleted yet
     * (Windows won't delete a file another program has open) is tried again at the next sweep.
     */
    private void sweep() throws IOException {
        Set<String> keep = committed.files();
        for (Segment segment : segments) keep.addAll(segment.info.files());
        String merging = running == null ? null : running.name + ".";
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!OWN_FILE.matcher(name).matches() || keep.contains(name)) continue;
                if (merging != null && name.startsWith(merging)) continue; // being written right now
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    // Still open somewhere; the next sweep tries again.
                }
            }
        }
    }

    private static void closeQuietly(Segment segment, Exception failure) {
        try {
            segment.reader.close();
        } catch (IOException e) {
            failure.addSuppressed(e);
        }
    }

    /** Closes a segment that's no longer part of the index. Closing a file only read from doesn't fail in practice. */
    private static void closeQuietly(Segment segment) {
        try {
            segment.reader.close();
        } catch (IOException e) {
            // Nothing was written through it, so nothing is lost.
        }
    }
}
