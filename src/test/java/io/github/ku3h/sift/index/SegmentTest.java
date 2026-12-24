package io.github.ku3h.sift.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.store.CorruptIndexException;
import io.github.ku3h.sift.store.FileOut;
import io.github.ku3h.sift.store.IndexFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentTest {
    @TempDir
    Path dir;

    private SegmentInfo flush(String name, MemoryIndex memory, DocBits deleted) throws IOException {
        List<DocBits> deletes = new ArrayList<>();
        deletes.add(deleted);
        return SegmentWriter.write(dir, name, List.of(new MemorySource(memory)), deletes, () -> false);
    }

    @Test
    void aSegmentHoldsWhatTheMemoryIndexHeld() throws IOException {
        List<Document> pages = Corpus.pages(1, 3000);
        MemoryIndex memory = Corpus.memoryIndex(pages);
        SegmentInfo info = flush("seg1", memory, null);
        assertEquals(3000, info.maxDoc());
        try (SegmentReader segment = SegmentReader.open(dir, info)) {
            Corpus.assertSameIndex(memory, segment);
            Corpus.assertSameSearches(memory, segment);
            assertEquals(memory.postings(Field.BODY, "search").cost(), segment.postings(Field.BODY, "search").cost());
        }
        SegmentReader.verify(dir, info);
    }

    @Test
    void findsDocumentsByUrl() throws IOException {
        MemoryIndex memory = new MemoryIndex(Corpus.ENGLISH);
        memory.add(new Document("https://b.example", "B", ""));
        memory.add(new Document("https://a.example", "A", ""));
        memory.add(new Document("https://b.example", "B again", ""));
        try (SegmentReader segment = SegmentReader.open(dir, flush("seg1", memory, null))) {
            assertArrayEquals(new int[] {1}, segment.docsWithUrl("https://a.example"));
            assertArrayEquals(new int[] {0, 2}, segment.docsWithUrl("https://b.example"));
            assertArrayEquals(new int[0], segment.docsWithUrl("https://c.example"));
        }
    }

    @Test
    void mergingSegmentsMatchesIndexingEverythingAtOnce() throws IOException {
        List<Document> pages = Corpus.pages(2, 2500);
        List<SegmentReader> parts = new ArrayList<>();
        try {
            int[] cuts = {0, 700, 701, 1900, 2500}; // one segment with a single page
            for (int i = 0; i + 1 < cuts.length; i++) {
                MemoryIndex part = Corpus.memoryIndex(pages.subList(cuts[i], cuts[i + 1]));
                parts.add(SegmentReader.open(dir, flush("part" + i, part, null)));
            }
            SegmentInfo merged = SegmentWriter.write(dir, "merged", parts, Arrays.asList(new DocBits[parts.size()]), () -> false);
            try (SegmentReader segment = SegmentReader.open(dir, merged)) {
                MemoryIndex all = Corpus.memoryIndex(pages);
                Corpus.assertSameIndex(all, segment);
                Corpus.assertSameSearches(all, segment);
            }
        } finally {
            for (SegmentReader part : parts) part.close();
        }
    }

    @Test
    void writingLeavesOutDeletedDocuments() throws IOException {
        List<Document> pages = Corpus.pages(3, 1000);
        DocBits deleted = new DocBits(pages.size());
        List<Document> kept = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            if (i % 3 == 0 || i > 900) deleted.set(i);
            else kept.add(pages.get(i));
        }
        SegmentInfo info = flush("seg1", Corpus.memoryIndex(pages), deleted);
        assertEquals(kept.size(), info.maxDoc());
        try (SegmentReader segment = SegmentReader.open(dir, info)) {
            MemoryIndex expected = Corpus.memoryIndex(kept);
            Corpus.assertSameIndex(expected, segment);
            Corpus.assertSameSearches(expected, segment);
        }
    }

    @Test
    void nothingIsWrittenWhenEveryDocumentIsDeleted() throws IOException {
        MemoryIndex memory = Corpus.memoryIndex(Corpus.pages(4, 10));
        DocBits deleted = new DocBits(10);
        for (int i = 0; i < 10; i++) deleted.set(i);
        assertNull(flush("seg1", memory, deleted));
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void readsDeletesFromTheirFile() throws IOException {
        MemoryIndex memory = Corpus.memoryIndex(Corpus.pages(5, 300));
        SegmentInfo info = flush("seg1", memory, null);
        DocBits deleted = new DocBits(info.maxDoc());
        for (int doc = 0; doc < info.maxDoc(); doc += 2) deleted.set(doc);
        SegmentInfo withDeletes = info.withDeletes(1, deleted.count());
        DeletesFile.write(dir, withDeletes, deleted);
        try (SegmentReader segment = SegmentReader.open(dir, withDeletes)) {
            Postings search = segment.postings(Field.BODY, "search");
            for (int doc = search.nextDoc(); doc != DocIterator.NO_MORE_DOCS; doc = search.nextDoc()) {
                assertEquals(1, doc % 2, "even documents are deleted");
            }
        }
        SegmentReader.verify(dir, withDeletes);
    }

    @Test
    void refusesAFileFromAnotherSegment() throws IOException {
        SegmentInfo first = flush("seg1", Corpus.memoryIndex(Corpus.pages(6, 20)), null);
        SegmentInfo second = flush("seg2", Corpus.memoryIndex(Corpus.pages(7, 20)), null);
        Files.copy(dir.resolve(second.file(SegmentInfo.TERMS)), dir.resolve(first.file(SegmentInfo.TERMS)),
                StandardCopyOption.REPLACE_EXISTING);
        CorruptIndexException e = assertThrows(CorruptIndexException.class, () -> SegmentReader.open(dir, first));
        assertEquals("from a different segment than seg1 (seg1.terms)", e.getMessage());
    }

    @Test
    void verifyCatchesADamagedFile() throws IOException {
        SegmentInfo info = flush("seg1", Corpus.memoryIndex(Corpus.pages(8, 200)), null);
        Path postings = dir.resolve(info.file(SegmentInfo.POSTINGS));
        byte[] bytes = Files.readAllBytes(postings);
        bytes[bytes.length / 2] ^= 1;
        Files.write(postings, bytes);
        assertThrows(CorruptIndexException.class, () -> SegmentReader.verify(dir, info));
    }

    @Test
    void storesLargeDocumentsAcrossBlocks() throws IOException {
        MemoryIndex memory = new MemoryIndex(Corpus.ENGLISH);
        String big = "word ".repeat(40_000); // 200 KB, several blocks' worth on its own
        memory.add(new Document("u0", "small", "tiny"));
        memory.add(new Document("u1", "big", big));
        memory.add(new Document("u2", "after", "tiny again"));
        try (SegmentReader segment = SegmentReader.open(dir, flush("seg1", memory, null))) {
            assertEquals(big, segment.document(1).body());
            assertEquals("tiny again", segment.document(2).body());
            assertEquals(40_000, segment.length(1, Field.BODY));
        }
    }

    @Test
    void refusesABlockThatClaimsToInflateFurtherThanDeflateCan() throws IOException {
        Path path = dir.resolve("damaged.store");
        try (FileOut out = FileOut.create(path)) {
            out.writeBytes(new byte[10]); // stands in for a compressed block of ten bytes
            long indexStart = out.position();
            out.writeVInt(1); // one document
            out.writeVInt(1); // in one block
            out.writeVInt(0); // that starts at document 0
            out.writeVLong(0); // at the start of the file
            out.writeVInt(2_000_000_000); // and inflates to two billion bytes, which no ten bytes can
            out.writeVInt(10);
            out.writeLong(indexStart);
            out.finish();
        }
        try (IndexFile file = IndexFile.open(path)) {
            CorruptIndexException e = assertThrows(CorruptIndexException.class, () -> StoredFields.open(file),
                    "refused on open, before a 2 GB array is made for it");
            assertTrue(e.getMessage().startsWith("block 0 is out of place"), e.getMessage());
        }
    }
}
