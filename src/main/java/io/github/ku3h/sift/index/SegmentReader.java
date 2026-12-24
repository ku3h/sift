package io.github.ku3h.sift.index;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.ku3h.sift.store.BytesIn;
import io.github.ku3h.sift.store.CorruptIndexException;
import io.github.ku3h.sift.store.DataIn;
import io.github.ku3h.sift.store.FileFormat;
import io.github.ku3h.sift.store.FileIn;
import io.github.ku3h.sift.store.IndexFile;
import io.github.ku3h.sift.store.SortedTable;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * One segment, read from disk as a commit sees it: its files plus the deletes that were current. Document numbers
 * are the segment's own, from 0.
 *
 * <p>Opening a segment checks every file's header and footer, which is cheap; {@link #verify} reads every byte
 * against the checksums. Lengths and deletes are read into memory, since every scored document needs its lengths.
 * The rest is read from disk as searches need it. Safe to use from several threads at once.
 */
final class SegmentReader implements IndexReader, SegmentSource, Closeable {
    private static final Field[] FIELDS = Field.values();

    private final SegmentInfo info;
    private final List<IndexFile> files;
    private final IndexFile postingsFile;
    private final IndexFile positionsFile;
    private final SortedTable terms;
    private final SortedTable urls;
    private final StoredFields stored;
    private final int[][] lengths;
    private final long[] totalLengths;
    private final int[] docsWithField;
    private final DocBits deleted;

    private SegmentReader(SegmentInfo info, List<IndexFile> files, SortedTable terms, SortedTable urls,
                          StoredFields stored, int[][] lengths, long[] totalLengths, int[] docsWithField,
                          DocBits deleted) {
        this.info = info;
        this.files = files;
        this.postingsFile = files.get(1);
        this.positionsFile = files.get(2);
        this.terms = terms;
        this.urls = urls;
        this.stored = stored;
        this.lengths = lengths;
        this.totalLengths = totalLengths;
        this.docsWithField = docsWithField;
        this.deleted = deleted;
    }

    static SegmentReader open(Path dir, SegmentInfo info) throws IOException {
        List<IndexFile> files = new ArrayList<>();
        try {
            IndexFile termsFile = open(dir, info, SegmentInfo.TERMS, files);
            open(dir, info, SegmentInfo.POSTINGS, files);
            open(dir, info, SegmentInfo.POSITIONS, files);
            IndexFile storedFile = open(dir, info, SegmentInfo.STORED, files);
            IndexFile urlsFile = open(dir, info, SegmentInfo.URLS, files);
            StoredFields stored = StoredFields.open(storedFile);
            if (stored.docCount() != info.maxDoc()) throw new CorruptIndexException("wrong number of documents", storedFile);

            int[][] lengths = new int[FIELDS.length][];
            long[] totals = new long[FIELDS.length];
            int[] withField = new int[FIELDS.length];
            try (IndexFile lengthsFile = IndexFile.open(dir.resolve(info.file(SegmentInfo.LENGTHS)))) {
                long end = FileFormat.checkFooter(lengthsFile);
                FileIn in = lengthsFile.cursor();
                checkHeader(in, info, SegmentInfo.LENGTHS);
                if (in.readVInt() != info.maxDoc()) throw new CorruptIndexException("wrong number of documents", lengthsFile);
                for (Field field : FIELDS) {
                    int f = field.ordinal();
                    totals[f] = in.readVLong();
                    withField[f] = in.readVInt();
                    lengths[f] = new int[info.maxDoc()];
                    long sum = 0;
                    int nonZero = 0;
                    for (int doc = 0; doc < info.maxDoc(); doc++) {
                        int length = in.readVInt();
                        lengths[f][doc] = length;
                        sum += length;
                        if (length > 0) nonZero++;
                    }
                    if (sum != totals[f] || nonZero != withField[f]) throw new CorruptIndexException("totals don't add up", lengthsFile);
                }
                if (in.position() != end) throw new CorruptIndexException("extra bytes after the lengths", lengthsFile);
            }
            DocBits deleted = DeletesFile.read(dir, info);
            return new SegmentReader(info, files, SortedTable.open(termsFile), SortedTable.open(urlsFile), stored,
                    lengths, totals, withField, deleted);
        } catch (IOException | RuntimeException e) {
            for (IndexFile file : files) {
                try {
                    file.close();
                } catch (IOException suppressed) {
                    e.addSuppressed(suppressed);
                }
            }
            throw e;
        }
    }

    private static IndexFile open(Path dir, SegmentInfo info, String extension, List<IndexFile> files) throws IOException {
        IndexFile file = IndexFile.open(dir.resolve(info.file(extension)));
        files.add(file);
        FileFormat.checkFooter(file);
        checkHeader(file.cursor(256), info, extension);
        return file;
    }

    private static void checkHeader(DataIn in, SegmentInfo info, String extension) throws IOException {
        if (FileFormat.readHeader(in, SegmentInfo.type(extension)) != info.id()) {
            throw new CorruptIndexException("from a different segment than " + info.name(), in);
        }
    }

    /** Reads every file of the segment, deletes included, and checks each against its checksum. */
    static void verify(Path dir, SegmentInfo info) throws IOException {
        for (String name : info.files()) verify(dir.resolve(name));
    }

    /** Checks the six files that never change, leaving out the deletes, which a writer may be replacing. */
    static void verifySegmentFiles(Path dir, SegmentInfo info) throws IOException {
        for (String extension : SegmentInfo.EXTENSIONS) verify(dir.resolve(info.file(extension)));
    }

    private static void verify(Path path) throws IOException {
        try (IndexFile file = IndexFile.open(path)) {
            FileFormat.verifyChecksum(file);
        }
    }

    SegmentInfo info() {
        return info;
    }

    /** The segment's deleted documents as of the commit it was opened from, or null if there are none. */
    DocBits deleted() {
        return deleted;
    }

    /** The documents stored under a URL, deleted ones included. */
    int[] docsWithUrl(String url) throws IOException {
        BytesIn value = urls.get(url.getBytes(UTF_8));
        if (value == null) return new int[0];
        int count = value.readVInt();
        if (count > info.maxDoc()) throw new CorruptIndexException("too many documents for one URL", value);
        int[] docs = new int[count];
        int doc = 0;
        for (int i = 0; i < count; i++) {
            doc += value.readVInt();
            if (doc >= info.maxDoc()) throw new CorruptIndexException("document number out of range", value);
            docs[i] = doc;
        }
        return docs;
    }

    @Override
    public int docCount() {
        return info.maxDoc();
    }

    @Override
    public int maxDoc() {
        return info.maxDoc();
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
        return lengths[field.ordinal()][doc];
    }

    @Override
    public int docFreq(String term) {
        TermEntry entry = lookup(term);
        return entry == null ? 0 : entry.docFreq();
    }

    @Override
    public Postings postings(Field field, String term) {
        TermEntry entry = lookup(term);
        TermMeta meta = entry == null ? null : entry.fields()[field.ordinal()];
        if (meta == null) return null;
        try {
            return new SegmentPostings(postingsFile, positionsFile, meta, deleted, info.maxDoc());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Document document(int doc) {
        try {
            return stored.document(doc);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private TermEntry lookup(String term) {
        try {
            BytesIn value = terms.get(term.getBytes(UTF_8));
            return value == null ? null : TermEntry.read(value, info.maxDoc());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public TermCursor terms() throws IOException {
        SortedTable.Cursor cursor = terms.cursor();
        return new TermCursor() {
            private TermEntry entry;

            @Override
            public boolean next() throws IOException {
                if (!cursor.next()) return false;
                entry = TermEntry.read(cursor.value(), info.maxDoc());
                return true;
            }

            @Override
            public byte[] term() {
                return cursor.key();
            }

            @Override
            public Postings postings(Field field) throws IOException {
                TermMeta meta = entry.fields()[field.ordinal()];
                return meta == null ? null : new SegmentPostings(postingsFile, positionsFile, meta, null, info.maxDoc());
            }
        };
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        for (IndexFile file : files) {
            try {
                file.close();
            } catch (IOException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }

    /** A term's entry in the terms table, as {@link SegmentWriter} writes it. */
    private record TermEntry(int docFreq, TermMeta[] fields) {
        static TermEntry read(DataIn in, int maxDoc) throws IOException {
            int docFreq = in.readVInt();
            int mask = in.readByte() & 0xFF;
            if (docFreq < 1 || docFreq > maxDoc || mask == 0 || mask >>> FIELDS.length != 0) {
                throw new CorruptIndexException("bad term entry", in);
            }
            TermMeta[] fields = new TermMeta[FIELDS.length];
            for (int f = 0; f < FIELDS.length; f++) {
                if ((mask & 1 << f) == 0) continue;
                fields[f] = new TermMeta(in.readVInt(), in.readVLong(), in.readVLong());
                if (fields[f].docCount() < 1 || fields[f].docCount() > docFreq) throw new CorruptIndexException("bad term entry", in);
            }
            return new TermEntry(docFreq, fields);
        }
    }
}
