package io.github.ku3h.sift.index;

import io.github.ku3h.sift.store.FileFormat;
import io.github.ku3h.sift.store.IndexFile;
import java.io.Closeable;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The index on disk as one commit left it, read-only. Its segments follow one another in document order: if the
 * first holds 1,000 documents, the second's document 0 is document 1,000 here.
 *
 * <p>An open index never changes, whatever a writer does afterwards: it keeps reading the files of the commit it
 * was opened at, and to see later commits you open the index again. Statistics such as document counts include
 * deleted documents until a merge drops them, as Lucene's do; searches never return deleted documents.
 *
 * <p>Safe to use from several threads at once. Close it when done, to close its files.
 */
public final class DiskIndex implements IndexReader, Closeable {
    private final Path dir;
    private final long generation;
    private final List<SegmentReader> segments;
    private final int[] starts;
    private final int maxDoc;
    private final long[] totalLengths = new long[Field.values().length];
    private final int[] docsWithField = new int[Field.values().length];
    private final int deletedCount;

    private DiskIndex(Path dir, long generation, List<SegmentReader> segments) {
        this.dir = dir;
        this.generation = generation;
        this.segments = List.copyOf(segments);
        this.starts = new int[segments.size()];
        int docs = 0;
        int deleted = 0;
        for (int i = 0; i < segments.size(); i++) {
            SegmentReader segment = segments.get(i);
            starts[i] = docs;
            docs += segment.maxDoc();
            deleted += segment.info().delCount();
            for (Field field : Field.values()) {
                totalLengths[field.ordinal()] += segment.totalLength(field);
                docsWithField[field.ordinal()] += segment.docsWithField(field);
            }
        }
        this.maxDoc = docs;
        this.deletedCount = deleted;
    }

    /** Opens the current commit. A directory with no commit yet opens as an empty index. */
    public static DiskIndex open(Path dir) throws IOException {
        // Between reading the commit and opening its segments, a writer can commit again and delete files the old
        // commit used. Then a file is missing, and reading the new commit and starting over fixes it. On Windows a
        // deleted file that someone still has open can linger, and opening it is "access denied" instead.
        for (int attempt = 1; ; attempt++) {
            Commit commit = Commit.read(dir);
            if (commit == null) return new DiskIndex(dir, 0, List.of());
            List<SegmentReader> readers = new ArrayList<>();
            try {
                for (SegmentInfo info : commit.segments()) readers.add(SegmentReader.open(dir, info));
                return new DiskIndex(dir, commit.generation(), readers);
            } catch (NoSuchFileException | AccessDeniedException e) {
                closeQuietly(readers, e);
                Commit now = Commit.read(dir);
                boolean replaced = now != null && now.generation() != commit.generation();
                if (!replaced || attempt == 10) throw e;
            } catch (IOException | RuntimeException e) {
                closeQuietly(readers, e);
                throw e;
            }
        }
    }

    private static void closeQuietly(List<SegmentReader> readers, Exception failure) {
        for (SegmentReader reader : readers) {
            try {
                reader.close();
            } catch (IOException e) {
                failure.addSuppressed(e);
            }
        }
    }

    /**
     * The generation of the latest commit in a folder, or 0 if it has none. It reads one small file, so a server can
     * ask often whether a newer commit has replaced the one it's reading.
     */
    public static long latestGeneration(Path dir) throws IOException {
        Commit commit = Commit.read(dir);
        return commit == null ? 0 : commit.generation();
    }

    /** Which commit this is: 0 for an empty index with no commit, then 1, 2, 3 and so on. */
    public long generation() {
        return generation;
    }

    /** How many segments the commit is made of. */
    public int segmentCount() {
        return segments.size();
    }

    /** How many documents can be found: all of them less the deleted ones. */
    public int liveDocCount() {
        return maxDoc - deletedCount;
    }

    /** Whether a document was deleted. Its number stays taken until a merge drops it. */
    public boolean isDeleted(int doc) {
        int s = segmentOf(doc);
        DocBits deleted = segments.get(s).deleted();
        return deleted != null && deleted.get(doc - starts[s]);
    }

    /** Reads every file of the commit and checks each against its checksum. */
    public void verify() throws IOException {
        try (IndexFile commit = IndexFile.open(dir.resolve(Commit.FILE))) {
            FileFormat.verifyChecksum(commit);
        } catch (NoSuchFileException e) {
            if (generation != 0) throw e;
        }
        for (SegmentReader segment : segments) SegmentReader.verify(dir, segment.info());
    }

    @Override
    public int docCount() {
        return maxDoc;
    }

    @Override
    public long totalLength(Field field) {
        return totalLengths[field.ordinal()];
    }

    @Override
    public int docsWithField(Field field) {
        return docsWithField[field.ordinal()];
    }

    @Override
    public int length(int doc, Field field) {
        int s = segmentOf(doc);
        return segments.get(s).length(doc - starts[s], field);
    }

    @Override
    public int docFreq(String term) {
        int docFreq = 0;
        for (SegmentReader segment : segments) docFreq += segment.docFreq(term);
        return docFreq;
    }

    @Override
    public Postings postings(Field field, String term) {
        List<Postings> parts = new ArrayList<>(segments.size());
        List<Integer> partStarts = new ArrayList<>(segments.size());
        for (int i = 0; i < segments.size(); i++) {
            Postings part = segments.get(i).postings(field, term);
            if (part == null) continue;
            parts.add(part);
            partStarts.add(starts[i]);
        }
        if (parts.isEmpty()) return null;
        if (parts.size() == 1 && partStarts.getFirst() == 0) return parts.getFirst();
        return new MultiPostings(parts.toArray(Postings[]::new), partStarts.stream().mapToInt(Integer::intValue).toArray());
    }

    @Override
    public Document document(int doc) {
        int s = segmentOf(doc);
        return segments.get(s).document(doc - starts[s]);
    }

    /** The segment holding a document. */
    private int segmentOf(int doc) {
        if (doc < 0 || doc >= maxDoc) throw new IndexOutOfBoundsException("no document " + doc + " in " + maxDoc);
        int low = 0;
        int high = starts.length - 1;
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (starts[mid] <= doc) low = mid;
            else high = mid - 1;
        }
        return low;
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        for (SegmentReader segment : segments) {
            try {
                segment.close();
            } catch (IOException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }
}
