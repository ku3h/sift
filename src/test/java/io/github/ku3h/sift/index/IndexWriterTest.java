package io.github.ku3h.sift.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.search.Bm25;
import io.github.ku3h.sift.search.QueryParser;
import io.github.ku3h.sift.search.Searcher;
import io.github.ku3h.sift.store.CorruptIndexException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexWriterTest {
    /** Small enough that a couple of thousand pages make a dozen segments, which are never merged. */
    private static final IndexWriter.Config SMALL = new IndexWriter.Config(20_000, 1000);

    @TempDir
    Path dir;

    private IndexWriter writer() throws IOException {
        return IndexWriter.open(dir, Corpus.ENGLISH, SMALL);
    }

    private Set<String> files() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(file -> file.getFileName().toString()).collect(TreeSet::new, Set::add, Set::addAll);
        }
    }

    @Test
    void aDirectoryWithNoCommitIsAnEmptyIndex() throws IOException {
        try (DiskIndex index = DiskIndex.open(dir.resolve("not-made-yet"))) {
            assertEquals(0, index.docCount());
            assertEquals(0, index.generation());
            assertEquals(0, new Searcher(index, Bm25.DEFAULT).search(new QueryParser(Corpus.ENGLISH).parse("x"), 10).totalMatches());
        }
    }

    @Test
    void commitsWhileAReaderHasTheCommitFileOpen() throws Exception {
        try (IndexWriter writer = writer()) {
            writer.update(new Document("https://example.com/1", "One", "The first page."));
            writer.commit();
            // A reader looking at which commit is the latest. Windows won't let the next commit replace the file
            // until the reader lets go, which here is a tenth of a second later.
            FileChannel reading = FileChannel.open(dir.resolve(Commit.FILE), StandardOpenOption.READ);
            CompletableFuture<Void> letGo = CompletableFuture.runAsync(() -> {
                try {
                    reading.close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS));
            writer.update(new Document("https://example.com/2", "Two", "The second page."));
            writer.commit();
            letGo.join();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(2, index.generation());
            assertEquals(2, index.docCount());
        }
    }

    @Test
    void leavesEveryOtherFileInTheFolderAlone() throws IOException {
        List<String> strangers = List.of("notes.txt", "seg1.txt", "seg2.pdf", "segment.post", "seg3_x.del", "COMMIT.bak",
                "seg99999999999.post");
        for (String name : strangers) Files.writeString(dir.resolve(name), name);
        List<Document> pages = Corpus.pages(11, 300);
        try (IndexWriter writer = writer()) {
            for (Document page : pages) writer.add(page);
            writer.commit();
            writer.delete(pages.getFirst().url());
            writer.commit();
        }
        try (IndexWriter writer = writer()) { // opening cleans up again
            writer.commit();
        }
        for (String name : strangers) assertEquals(name, Files.readString(dir.resolve(name)), name + " was touched");
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(pages.size() - 1, index.liveDocCount());
            index.verify();
        }
    }

    @Test
    void committedPagesCanBeSearched() throws IOException {
        List<Document> pages = Corpus.pages(10, 2000);
        try (IndexWriter writer = writer()) {
            for (Document page : pages) writer.add(page);
            writer.commit();
            assertTrue(writer.segmentCount() > 5, writer.segmentCount() + " segments");
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(1, index.generation());
            assertTrue(index.segmentCount() > 5);
            MemoryIndex expected = Corpus.memoryIndex(pages);
            Corpus.assertSameIndex(expected, index);
            Corpus.assertSameSearches(expected, index);
            index.verify();
        }
    }

    @Test
    void pagesStayHiddenUntilCommitted() throws IOException {
        List<Document> pages = Corpus.pages(11, 600);
        try (IndexWriter writer = writer()) {
            for (Document page : pages.subList(0, 300)) writer.add(page);
            writer.commit();
            for (Document page : pages.subList(300, 600)) writer.add(page);
            try (DiskIndex before = DiskIndex.open(dir)) {
                assertEquals(300, before.docCount(), "the second 300 aren't committed");
                writer.commit();
                assertEquals(300, before.docCount(), "an open index keeps the commit it opened");
                Corpus.assertSameSearches(Corpus.memoryIndex(pages.subList(0, 300)), before);
            }
        }
        try (DiskIndex after = DiskIndex.open(dir)) {
            assertEquals(2, after.generation());
            Corpus.assertSameIndex(Corpus.memoryIndex(pages), after);
        }
    }

    @Test
    void aReopenedWriterAddsToTheIndex() throws IOException {
        List<Document> pages = Corpus.pages(12, 900);
        try (IndexWriter writer = writer()) {
            for (Document page : pages.subList(0, 400)) writer.add(page);
            writer.commit();
        }
        try (IndexWriter writer = writer()) {
            for (Document page : pages.subList(400, 900)) writer.add(page);
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            MemoryIndex expected = Corpus.memoryIndex(pages);
            Corpus.assertSameIndex(expected, index);
            Corpus.assertSameSearches(expected, index);
        }
    }

    @Test
    void aCommitWithNothingNewWritesNothing() throws IOException {
        try (IndexWriter writer = writer()) {
            writer.add(new Document("u", "t", "b"));
            writer.commit();
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(1, index.generation());
        }
    }

    @Test
    void onlyOneWriterAtATime() throws IOException {
        try (IndexWriter writer = writer()) {
            writer.add(new Document("u", "t", "b"));
            IOException e = assertThrows(IOException.class, this::writer);
            assertEquals("another index writer has " + dir + " open", e.getMessage());
        }
        try (IndexWriter again = writer()) {
            again.commit();
        }
    }

    @Test
    void closingWithoutCommittingDropsChanges() throws IOException {
        List<Document> pages = Corpus.pages(13, 800);
        Set<String> committedFiles;
        try (IndexWriter writer = writer()) {
            for (Document page : pages.subList(0, 200)) writer.add(page);
            writer.commit();
            committedFiles = files();
            for (Document page : pages.subList(200, 800)) writer.add(page);
            assertTrue(files().size() > committedFiles.size(), "segments were flushed");
        }
        assertEquals(committedFiles, files(), "flushed segments that were never committed are gone");
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(200, index.docCount());
        }
    }

    @Test
    void aNewWriterClearsUpAfterACrash() throws IOException {
        try (IndexWriter writer = writer()) {
            writer.add(new Document("u0", "t", "b"));
            writer.commit();
        }
        // What a writer killed part way might leave, and a file of someone else's.
        for (String name : List.of("seg77.post", "seg77.terms", "seg3_2.del", "COMMIT.tmp", "notes.txt")) {
            Files.writeString(dir.resolve(name), "junk");
        }
        try (IndexWriter writer = writer()) {
            Set<String> left = files();
            assertFalse(left.contains("seg77.post"));
            assertFalse(left.contains("seg3_2.del"));
            assertFalse(left.contains("COMMIT.tmp"));
            assertTrue(left.contains("notes.txt"), "not one of the index's files");
            writer.add(new Document("u1", "t", "b"));
            writer.commit();
            assertTrue(files().contains("seg78.terms"), "numbered past the leftovers: " + files());
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(2, index.docCount());
        }
    }

    @Test
    void aDamagedCommitIsReported() throws IOException {
        try (IndexWriter writer = writer()) {
            writer.add(new Document("u", "t", "b"));
            writer.commit();
        }
        Path commit = dir.resolve(Commit.FILE);
        byte[] bytes = Files.readAllBytes(commit);
        bytes[bytes.length - 12] ^= 1;
        Files.write(commit, bytes);
        assertThrows(CorruptIndexException.class, () -> DiskIndex.open(dir));
        assertThrows(CorruptIndexException.class, this::writer);
    }
}
