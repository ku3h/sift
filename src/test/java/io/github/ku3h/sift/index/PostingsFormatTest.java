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
        return new SegmentPostings(postingsFile, positionsFile, metas.get(term), deleted);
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
}
