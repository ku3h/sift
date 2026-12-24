package io.github.ku3h.sift.index;

import static io.github.ku3h.sift.index.DocIterator.NO_MORE_DOCS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ku3h.sift.store.BytesOut;
import io.github.ku3h.sift.store.FileOut;
import io.github.ku3h.sift.store.IndexFile;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PostingsFormatTest {
    @TempDir
    Path dir;

    private final Random random = new Random(2026);
    private final List<Expected> terms = new ArrayList<>();
    private final List<TermMeta> metas = new ArrayList<>();
    private IndexFile postingsFile;
    private IndexFile positionsFile;

    /** One term's postings as they should read back. */
    private record Expected(int[] docs, int[][] positions) {
        int firstAtOrAfter(int target) {
            for (int i = 0; i < docs.length; i++) if (docs[i] >= target) return i;
            return docs.length;
        }
    }

    @BeforeEach
    void writeTerms() throws IOException {
        // Sizes on both sides of the skip interval, a long list, and gaps from 1 to huge.
        int[] sizes = {1, 2, 127, 128, 129, 256, 257, 1000, 5000};
        for (int size : sizes) terms.add(randomTerm(size, size == 1000 ? 100_000 : 40));
        terms.add(new Expected(new int[] {PostingsWriter.MAX_DOC}, new int[][] {{0, 1_000_000}}));
        Path postings = dir.resolve("p");
        Path positions = dir.resolve("q");
        try (FileOut postingsOut = FileOut.create(postings); FileOut positionsOut = FileOut.create(positions)) {
            postingsOut.writeString("something before the postings, so offsets aren't zero");
            PostingsWriter writer = new PostingsWriter(postingsOut, positionsOut);
            for (Expected term : terms) {
                writer.startTerm();
                for (int i = 0; i < term.docs().length; i++) {
                    writer.startDoc(term.docs()[i], term.positions()[i].length);
                    for (int position : term.positions()[i]) writer.addPosition(position);
                }
                metas.add(writer.finishTerm());
            }
            postingsOut.finish();
            positionsOut.finish();
        }
        postingsFile = IndexFile.open(postings);
        positionsFile = IndexFile.open(positions);
    }

    @AfterEach
    void close() throws IOException {
        postingsFile.close();
        positionsFile.close();
    }

    private Expected randomTerm(int size, int maxGap) {
        int[] docs = new int[size];
        int[][] positions = new int[size][];
        int doc = random.nextInt(maxGap);
        for (int i = 0; i < size; i++) {
            docs[i] = doc;
            doc += 1 + random.nextInt(maxGap);
            // Mostly one occurrence, as in real text, sometimes many.
            int freq = random.nextInt(4) == 0 ? 1 + random.nextInt(20) : 1;
            positions[i] = random.ints(freq * 3L, 0, 5000).distinct().limit(freq).sorted().toArray();
            if (positions[i].length < freq) positions[i] = Arrays.copyOf(positions[i], 1);
        }
        return new Expected(docs, positions);
    }

    private SegmentPostings open(int term, DocBits deleted) throws IOException {
        return new SegmentPostings(postingsFile, positionsFile, metas.get(term), deleted, PostingsWriter.MAX_DOC + 1);
    }

    private static void assertDoc(Expected term, int i, Postings postings) {
        assertEquals(term.docs()[i], postings.doc());
        assertEquals(term.positions()[i].length, postings.freq());
        for (int k = 0; k < postings.freq(); k++) assertEquals(term.positions()[i][k], postings.position(k));
    }

    @Test
    void readsBackWhatWasWritten() throws IOException {
        for (int t = 0; t < terms.size(); t++) {
            Expected term = terms.get(t);
            SegmentPostings postings = open(t, null);
            assertEquals(term.docs().length, postings.cost());
            assertEquals(-1, postings.doc());
            for (int i = 0; i < term.docs().length; i++) {
                postings.nextDoc();
                assertDoc(term, i, postings);
            }
            assertEquals(NO_MORE_DOCS, postings.nextDoc());
            assertEquals(NO_MORE_DOCS, postings.nextDoc(), "stays finished");
        }
    }

    @Test
    void readsPositionsOnlyForSomeDocuments() throws IOException {
        // Positions skipped over must not shift the ones read later.
        for (int t = 0; t < terms.size(); t++) {
            Expected term = terms.get(t);
            SegmentPostings postings = open(t, null);
            for (int i = 0; i < term.docs().length; i++) {
                postings.nextDoc();
                if (random.nextInt(5) == 0) assertDoc(term, i, postings);
            }
        }
    }

    @Test
    void jumpsAheadToTargets() throws IOException {
        for (int t = 0; t < terms.size(); t++) {
            Expected term = terms.get(t);
            int last = term.docs()[term.docs().length - 1];
            for (int round = 0; round < 20; round++) {
                SegmentPostings postings = open(t, null);
                int current = -1; // the index of the current document
                int target = 0;
                while (true) {
                    target += random.nextInt(1 + last / 8);
                    int expected;
                    int landed;
                    if (random.nextInt(4) == 0) {
                        expected = current + 1;
                        landed = postings.nextDoc();
                    } else {
                        boolean there = current >= 0 && term.docs()[current] >= target;
                        expected = there ? current : term.firstAtOrAfter(target);
                        landed = postings.advance(target);
                    }
                    if (expected == term.docs().length) {
                        assertEquals(NO_MORE_DOCS, landed);
                        break;
                    }
                    assertEquals(term.docs()[expected], landed, "target " + target);
                    current = expected;
                    if (random.nextBoolean()) assertDoc(term, current, postings);
                }
            }
        }
    }

    @Test
    void neverMovesBack() throws IOException {
        int t = 7; // the 1,000 document term
        Expected term = terms.get(t);
        SegmentPostings postings = open(t, null);
        int middle = term.docs()[500];
        assertEquals(middle, postings.advance(middle));
        assertEquals(middle, postings.advance(term.docs()[3]));
        assertEquals(term.docs()[501], postings.nextDoc());
        assertEquals(NO_MORE_DOCS, postings.advance(Integer.MAX_VALUE));
    }

    @Test
    void skipsDeletedDocuments() throws IOException {
        int t = 8; // the 5,000 document term
        Expected term = terms.get(t);
        int maxDoc = term.docs()[term.docs().length - 1] + 1;
        DocBits deleted = new DocBits(maxDoc);
        List<Integer> live = new ArrayList<>();
        for (int i = 0; i < term.docs().length; i++) {
            if (random.nextInt(3) == 0) deleted.set(term.docs()[i]);
            else live.add(i);
        }
        SegmentPostings postings = open(t, deleted);
        for (int i : live) {
            postings.nextDoc();
            assertDoc(term, i, postings);
        }
        assertEquals(NO_MORE_DOCS, postings.nextDoc());

        SegmentPostings jumping = open(t, deleted);
        for (int i = 0; i < live.size(); i += 1 + random.nextInt(300)) {
            int target = term.docs()[live.get(i)];
            assertEquals(target, jumping.advance(target));
            assertDoc(term, live.get(i), jumping);
        }
    }

    @Test
    void refusesPostingsOutOfOrder() throws IOException {
        PostingsWriter writer = new PostingsWriter(new BytesOut(), new BytesOut());
        writer.startTerm();
        writer.startDoc(5, 2);
        writer.addPosition(3);
        assertThrows(IllegalArgumentException.class, () -> writer.addPosition(3), "positions increase");
        assertThrows(IllegalStateException.class, () -> writer.startDoc(9, 1), "document 5 is missing a position");
        writer.addPosition(4);
        assertThrows(IllegalStateException.class, () -> writer.addPosition(8), "only two positions");
        assertThrows(IllegalArgumentException.class, () -> writer.startDoc(5, 1), "documents increase");
        assertThrows(IllegalArgumentException.class, () -> writer.startDoc(PostingsWriter.MAX_DOC + 1, 1));
    }

    /** Variable-length ints, as the postings writer writes them. */
    private static byte[] vints(long... values) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (long value : values) {
            while ((value & ~0x7FL) != 0) {
                out.write((int) (value & 0x7F) | 0x80);
                value >>>= 7;
            }
            out.write((int) value);
        }
        return out.toByteArray();
    }

    /** Postings written by hand, for numbers the writer would never write: what a damaged file can hold. */
    private SegmentPostings handWritten(byte[] docs, byte[] positions, int docCount, int maxDoc) throws IOException {
        Path postingsPath = dir.resolve("bad-p" + docs.length + "-" + positions.length + "-" + docCount);
        Path positionsPath = dir.resolve("bad-q" + docs.length + "-" + positions.length + "-" + docCount);
        java.nio.file.Files.write(postingsPath, docs);
        java.nio.file.Files.write(positionsPath, positions);
        IndexFile badPostings = IndexFile.open(postingsPath);
        IndexFile badPositions = IndexFile.open(positionsPath);
        opened.add(badPostings);
        opened.add(badPositions);
        return new SegmentPostings(badPostings, badPositions, new TermMeta(docCount, 0, 0), null, maxDoc);
    }

    private final List<IndexFile> opened = new ArrayList<>();

    @AfterEach
    void closeHandWritten() throws IOException {
        for (IndexFile file : opened) file.close();
    }

    private static void assertDamaged(org.junit.jupiter.api.function.Executable read, String what) {
        java.io.UncheckedIOException e = assertThrows(java.io.UncheckedIOException.class, read, what);
        assertEquals(io.github.ku3h.sift.store.CorruptIndexException.class, e.getCause().getClass(), what);
    }

    @Test
    void reportsDamagedNumbersInsteadOfUsingThem() throws IOException {
        // document 5000 in a segment of 10: past the end, which once crashed the deletes lookup
        assertDamaged(handWritten(vints(5000 << 1 | 1), new byte[0], 1, 10)::nextDoc, "a document past the end");
        // documents 3 then 3 again: a gap of 0 after the first
        SegmentPostings repeated = handWritten(vints(3 << 1 | 1, 1), new byte[0], 2, 10);
        assertEquals(3, repeated.nextDoc());
        assertDamaged(repeated::nextDoc, "the same document twice");
        // a frequency of 1 written in full, which the writer folds into the gap
        assertDamaged(handWritten(vints(2 << 1, 1), new byte[0], 1, 10)::nextDoc, "a frequency of 1 in full");
        // two billion positions in a file of four bytes: must be refused before an 8 GB array is made
        SegmentPostings huge = handWritten(vints(2 << 1, Integer.MAX_VALUE), vints(1, 2, 3, 4), 1, 10);
        assertEquals(2, huge.nextDoc());
        assertEquals(Integer.MAX_VALUE, huge.freq());
        assertDamaged(() -> huge.position(0), "more positions than the file holds");
        // positions 5 then 5 again
        SegmentPostings positions = handWritten(vints(2 << 1, 2), vints(5, 0), 1, 10);
        positions.nextDoc();
        assertDamaged(() -> positions.position(1), "positions out of order");
        // a skip entry that says the block ends at document 50 of 10, read when jumping towards document 100
        int skipped = PostingsWriter.SKIP_INTERVAL + 1;
        java.nio.ByteBuffer skip = java.nio.ByteBuffer.allocate(PostingsWriter.SKIP_ENTRY_BYTES).putInt(50).putLong(0).putLong(0);
        SegmentPostings jump = handWritten(skip.array(), new byte[0], skipped, 10);
        assertDamaged(() -> jump.advance(100), "a skip entry past the end");
    }
}
