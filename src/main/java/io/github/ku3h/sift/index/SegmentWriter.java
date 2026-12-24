package io.github.ku3h.sift.index;

import static io.github.ku3h.sift.index.DocIterator.NO_MORE_DOCS;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.ku3h.sift.store.BytesOut;
import io.github.ku3h.sift.store.FileFormat;
import io.github.ku3h.sift.store.FileOut;
import io.github.ku3h.sift.store.SortedTableWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

/**
 * Writes a new segment from one or more sources, in order, leaving out their deleted documents. Flushing the index
 * in memory is writing from one source; merging segments is writing from several.
 *
 * <p>A segment is six files:
 * <ul>
 *   <li>{@code .terms}: every term in a {@link io.github.ku3h.sift.store.SortedTable}, with how many documents hold
 *       it and where its postings are in each field;</li>
 *   <li>{@code .post} and {@code .pos}: postings and positions, from a {@link PostingsWriter};</li>
 *   <li>{@code .len}: each field's length in every document, with totals for the average;</li>
 *   <li>{@code .store}: the documents themselves, from a {@link StoredFieldsWriter};</li>
 *   <li>{@code .urls}: a sorted table from each URL to its documents, for deleting or replacing a page.</li>
 * </ul>
 * Terms from several sources are merged the way sorted lists are: a priority queue holds each source's current
 * term, and each term's postings are copied source by source with new document numbers. Every file is forced to
 * disk before this returns. If anything fails, or the write is called off, the files made so far are deleted.
 */
final class SegmentWriter {
    private static final Field[] FIELDS = Field.values();

    private SegmentWriter() {
    }

    /** Thrown when a write is called off part way, as when the index writer closes during a merge. */
    static final class Aborted extends IOException {
        private static final long serialVersionUID = 1L;

        Aborted() {
            super("segment write called off");
        }
    }

    /**
     * Writes the segment.
     *
     * @param deleted   each source's deleted documents, or null for a source with none
     * @param cancelled checked now and then; once it says true, the write stops and throws {@link Aborted}
     * @return the new segment, or null if every document was deleted and there was nothing to write
     */
    static SegmentInfo write(Path dir, String name, List<? extends SegmentSource> sources, List<DocBits> deleted,
                             BooleanSupplier cancelled) throws IOException {
        int[][] docMaps = new int[sources.size()][];
        int maxDoc = 0;
        for (int s = 0; s < sources.size(); s++) {
            DocBits gone = deleted.get(s);
            int[] map = new int[sources.get(s).maxDoc()];
            for (int doc = 0; doc < map.length; doc++) {
                map[doc] = gone != null && gone.get(doc) ? -1 : maxDoc++;
            }
            if (maxDoc > PostingsWriter.MAX_DOC + 1) throw new IllegalArgumentException("too many documents for one segment");
            docMaps[s] = map;
        }
        if (maxDoc == 0) return null;

        SegmentInfo info = new SegmentInfo(name, ThreadLocalRandom.current().nextLong(), maxDoc, 0, 0);
        List<FileOut> files = new ArrayList<>();
        try {
            writeLengths(create(dir, info, SegmentInfo.LENGTHS, files), info, sources, docMaps);
            writeDocuments(create(dir, info, SegmentInfo.STORED, files), create(dir, info, SegmentInfo.URLS, files),
                    info, sources, docMaps, cancelled);
            writeTerms(create(dir, info, SegmentInfo.TERMS, files), create(dir, info, SegmentInfo.POSTINGS, files),
                    create(dir, info, SegmentInfo.POSITIONS, files), sources, docMaps, cancelled);
            return info;
        } catch (IOException | RuntimeException | Error e) {
            for (FileOut file : files) {
                try {
                    file.close();
                    Files.deleteIfExists(file.path());
                } catch (IOException suppressed) {
                    e.addSuppressed(suppressed);
                }
            }
            throw e;
        }
    }

    /** Creates one of the segment's files and writes its header. */
    private static FileOut create(Path dir, SegmentInfo info, String extension, List<FileOut> files) throws IOException {
        FileOut out = FileOut.create(dir.resolve(info.file(extension)));
        files.add(out);
        FileFormat.writeHeader(out, SegmentInfo.type(extension), info.id());
        return out;
    }

    /** For each field: the total length, how many documents have the field, then every document's length. */
    private static void writeLengths(FileOut out, SegmentInfo info, List<? extends SegmentSource> sources,
                                     int[][] docMaps) throws IOException {
        out.writeVInt(info.maxDoc());
        int[] lengths = new int[info.maxDoc()];
        for (Field field : FIELDS) {
            long total = 0;
            int withField = 0;
            for (int s = 0; s < sources.size(); s++) {
                for (int doc = 0; doc < docMaps[s].length; doc++) {
                    if (docMaps[s][doc] < 0) continue;
                    int length = sources.get(s).length(doc, field);
                    lengths[docMaps[s][doc]] = length;
                    total += length;
                    if (length > 0) withField++;
                }
            }
            out.writeVLong(total);
            out.writeVInt(withField);
            for (int length : lengths) out.writeVInt(length);
        }
        out.finish();
    }

    /** The stored documents, and the table from each URL to its documents (the first number, then gaps). */
    private static void writeDocuments(FileOut storedOut, FileOut urlsOut, SegmentInfo info,
                                       List<? extends SegmentSource> sources, int[][] docMaps,
                                       BooleanSupplier cancelled) throws IOException {
        StoredFieldsWriter stored = new StoredFieldsWriter(storedOut);
        byte[][] urls = new byte[info.maxDoc()][];
        for (int s = 0; s < sources.size(); s++) {
            for (int doc = 0; doc < docMaps[s].length; doc++) {
                int newDoc = docMaps[s][doc];
                if (newDoc < 0) continue;
                Document document = sources.get(s).document(doc);
                stored.add(document);
                urls[newDoc] = document.url().getBytes(UTF_8);
                if ((newDoc & 1023) == 0 && cancelled.getAsBoolean()) throw new Aborted();
            }
        }
        stored.finish();
        storedOut.finish();

        Integer[] order = new Integer[urls.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> {
            int byUrl = Arrays.compareUnsigned(urls[a], urls[b]);
            return byUrl != 0 ? byUrl : Integer.compare(a, b);
        });
        SortedTableWriter table = new SortedTableWriter(urlsOut);
        BytesOut value = new BytesOut();
        for (int i = 0; i < order.length; ) {
            byte[] url = urls[order[i]];
            int end = i + 1;
            while (end < order.length && Arrays.equals(urls[order[end]], url)) end++;
            value.reset();
            value.writeVInt(end - i);
            int last = 0;
            for (int k = i; k < end; k++) {
                value.writeVInt(order[k] - last);
                last = order[k];
            }
            table.add(url, value.toByteArray());
            i = end;
        }
        table.finish();
        urlsOut.finish();
    }

    /** One source's place in the merge of terms. */
    private record Head(int source, SegmentSource.TermCursor cursor) {
    }

    private static final Comparator<Head> HEAD_ORDER = (a, b) -> {
        int byTerm = Arrays.compareUnsigned(a.cursor().term(), b.cursor().term());
        return byTerm != 0 ? byTerm : Integer.compare(a.source(), b.source());
    };

    /**
     * Each term's entry in the table: how many documents hold it in any field, a bit for each field it's in, and
     * for each of those fields its document count and where its postings and positions start.
     */
    private static void writeTerms(FileOut termsOut, FileOut postingsOut, FileOut positionsOut,
                                   List<? extends SegmentSource> sources, int[][] docMaps,
                                   BooleanSupplier cancelled) throws IOException {
        SortedTableWriter table = new SortedTableWriter(termsOut);
        PostingsWriter postings = new PostingsWriter(postingsOut, positionsOut);
        PriorityQueue<Head> queue = new PriorityQueue<>(HEAD_ORDER);
        for (int s = 0; s < sources.size(); s++) {
            SegmentSource.TermCursor cursor = sources.get(s).terms();
            if (cursor.next()) queue.add(new Head(s, cursor));
        }
        List<Head> same = new ArrayList<>();
        IntArray[] fieldDocs = new IntArray[FIELDS.length];
        for (int f = 0; f < FIELDS.length; f++) fieldDocs[f] = new IntArray(16);
        TermMeta[] metas = new TermMeta[FIELDS.length];
        BytesOut value = new BytesOut();
        long seen = 0;
        while (!queue.isEmpty()) {
            byte[] term = queue.peek().cursor().term();
            same.clear();
            while (!queue.isEmpty() && Arrays.equals(queue.peek().cursor().term(), term)) same.add(queue.poll());

            for (Field field : FIELDS) {
                int f = field.ordinal();
                fieldDocs[f].clear();
                metas[f] = null;
                for (Head head : same) {
                    Postings source = head.cursor().postings(field);
                    if (source == null) continue;
                    int[] map = docMaps[head.source()];
                    for (int doc = source.nextDoc(); doc != NO_MORE_DOCS; doc = source.nextDoc()) {
                        int newDoc = map[doc];
                        if (newDoc < 0) continue;
                        if (fieldDocs[f].size() == 0) postings.startTerm();
                        int freq = source.freq();
                        postings.startDoc(newDoc, freq);
                        for (int i = 0; i < freq; i++) postings.addPosition(source.position(i));
                        fieldDocs[f].add(newDoc);
                    }
                }
                if (fieldDocs[f].size() > 0) metas[f] = postings.finishTerm();
            }

            int docFreq = countDistinct(fieldDocs);
            if (docFreq > 0) {
                value.reset();
                value.writeVInt(docFreq);
                int mask = 0;
                for (int f = 0; f < FIELDS.length; f++) if (metas[f] != null) mask |= 1 << f;
                value.writeByte(mask);
                for (TermMeta meta : metas) {
                    if (meta == null) continue;
                    value.writeVInt(meta.docCount());
                    value.writeVLong(meta.postings());
                    value.writeVLong(meta.positions());
                }
                table.add(term, value.toByteArray());
            }
            for (Head head : same) if (head.cursor().next()) queue.add(head);
            if ((++seen & 255) == 0 && cancelled.getAsBoolean()) throw new Aborted();
        }
        table.finish();
        termsOut.finish();
        postingsOut.finish();
        positionsOut.finish();
    }

    /** How many different documents the sorted lists hold between them. */
    private static int countDistinct(IntArray[] lists) {
        int[] at = new int[lists.length];
        int count = 0;
        while (true) {
            int lowest = Integer.MAX_VALUE;
            for (int i = 0; i < lists.length; i++) {
                if (at[i] < lists[i].size()) lowest = Math.min(lowest, lists[i].get(at[i]));
            }
            if (lowest == Integer.MAX_VALUE) return count;
            count++;
            for (int i = 0; i < lists.length; i++) {
                if (at[i] < lists[i].size() && lists[i].get(at[i]) == lowest) at[i]++;
            }
        }
    }
}
