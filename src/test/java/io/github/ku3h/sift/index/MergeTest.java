package io.github.ku3h.sift.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(120)
class MergeTest {
    @TempDir
    Path dir;

    private IndexWriter writer(long flushTokens, int mergeFactor) throws IOException {
        return IndexWriter.open(dir, Corpus.ENGLISH, new IndexWriter.Config(flushTokens, mergeFactor));
    }

    private Set<String> files() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(file -> file.getFileName().toString()).collect(TreeSet::new, Set::add, Set::addAll);
        }
    }

    private interface Work {
        void run() throws Exception;
    }

    private static CompletableFuture<Void> inBackground(Work work) {
        return CompletableFuture.runAsync(() -> {
            try {
                work.run();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(60, TimeUnit.SECONDS), "timed out");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void manySmallSegmentsBecomeAFew() throws IOException {
        List<Document> pages = Corpus.pages(30, 3000);
        try (IndexWriter writer = writer(3_000, 3)) {
            for (Document page : pages) writer.add(page);
            writer.waitForMerges();
            writer.commit();
            // About 150 segments were flushed; merging three at a time leaves a couple per size.
            assertTrue(writer.segmentCount() <= 20, writer.segmentCount() + " segments");
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            MemoryIndex expected = Corpus.memoryIndex(pages);
            Corpus.assertSameIndex(expected, index);
            Corpus.assertSameSearches(expected, index);
            index.verify();
        }
    }

    @Test
    void forceMergeLeavesOneSegmentWithoutDeletedPages() throws IOException {
        List<Document> pages = Corpus.pages(31, 1000);
        List<Document> kept = new ArrayList<>();
        try (IndexWriter writer = writer(10_000, 1000)) {
            for (Document page : pages) writer.add(page);
            writer.commit();
            for (int i = 0; i < pages.size(); i++) {
                if (i % 10 < 3) writer.delete(pages.get(i).url());
                else kept.add(pages.get(i));
            }
            writer.forceMerge();
            writer.commit();
            assertEquals(1, writer.segmentCount());
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(1, index.segmentCount());
            assertEquals(700, index.docCount(), "deleted pages are gone, not just hidden");
            MemoryIndex expected = Corpus.memoryIndex(kept);
            Corpus.assertSameIndex(expected, index);
            Corpus.assertSameSearches(expected, index);
        }
        assertTrue(files().stream().noneMatch(name -> name.endsWith(".del")), files().toString());
    }

    @Test
    void deletesMadeDuringAMergeAreKept() throws Exception {
        List<Document> pages = Corpus.pages(32, 600);
        try (IndexWriter writer = writer(5_000, 1000)) {
            for (Document page : pages) writer.add(page);
            writer.commit();
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            writer.beforeMerge = () -> {
                started.countDown();
                await(release);
            };
            CompletableFuture<Void> merging = inBackground(writer::forceMerge);
            await(started);
            for (int i = 0; i < pages.size(); i += 7) writer.delete(pages.get(i).url()); // while the merge copies them
            release.countDown();
            merging.get(60, TimeUnit.SECONDS);
            writer.commit();
        }
        List<Document> kept = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) if (i % 7 != 0) kept.add(pages.get(i));
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(1, index.segmentCount());
            assertEquals(600, index.docCount(), "the merge copied the late-deleted pages");
            assertEquals(kept.size(), index.liveDocCount(), "and they're marked deleted in the new segment");
            for (int doc = 0; doc < index.docCount(); doc++) assertEquals(doc % 7 == 0, index.isDeleted(doc));
        }
        try (IndexWriter writer = writer(5_000, 1000)) {
            writer.forceMerge();
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            Corpus.assertSameIndex(Corpus.memoryIndex(kept), index);
        }
    }

    @Test
    void closingDuringAMergeCallsItOff() throws Exception {
        List<Document> pages = Corpus.pages(33, 600);
        Set<String> committed;
        try (IndexWriter writer = writer(5_000, 1000)) {
            for (Document page : pages) writer.add(page);
            writer.commit();
            committed = files();
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            writer.beforeMerge = () -> {
                started.countDown();
                await(release);
            };
            CompletableFuture<Void> merging = inBackground(writer::forceMerge);
            await(started);
            CompletableFuture<Void> closing = inBackground(writer::close);
            Thread.sleep(100); // close is now waiting for the merge
            release.countDown();
            closing.get(60, TimeUnit.SECONDS);
            merging.get(60, TimeUnit.SECONDS);
        }
        assertEquals(committed, files(), "nothing of the merge is left");
        try (DiskIndex index = DiskIndex.open(dir)) {
            Corpus.assertSameIndex(Corpus.memoryIndex(pages), index);
        }
    }

    @Test
    void aCommitDuringAMergeLeavesItsFilesAlone() throws Exception {
        List<Document> pages = Corpus.pages(35, 400);
        try (IndexWriter writer = writer(5_000, 1000)) {
            for (Document page : pages) writer.add(page);
            writer.commit();
            int highest = files().stream().filter(name -> name.matches("seg\\d+\\.terms"))
                    .mapToInt(name -> Integer.parseInt(name.substring(3, name.indexOf('.')))).max().orElseThrow();
            Path mergeFile = dir.resolve("seg" + (highest + 1) + ".post"); // the name the merge will write to
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            writer.beforeMerge = () -> {
                started.countDown();
                await(release);
            };
            CompletableFuture<Void> merging = inBackground(writer::forceMerge);
            await(started);
            Files.writeString(mergeFile, "stands in for a file the merge is writing");
            writer.add(new Document("u-new", "", "added during the merge"));
            writer.commit(); // sweeps, but must skip the merge's files
            assertTrue(Files.exists(mergeFile), "the sweep left the merge's file alone");
            Files.delete(mergeFile);
            release.countDown();
            merging.get(60, TimeUnit.SECONDS);
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(401, index.liveDocCount());
            assertEquals(2, index.segmentCount(), "the merged pages, then the one added during the merge");
        }
    }

    @Test
    void openReadersKeepWorkingAfterAMergeDeletesTheirFiles() throws IOException {
        List<Document> pages = Corpus.pages(34, 800);
        try (IndexWriter writer = writer(10_000, 1000)) {
            for (Document page : pages) writer.add(page);
            writer.commit();
            try (DiskIndex before = DiskIndex.open(dir)) {
                assertTrue(before.segmentCount() > 3);
                writer.forceMerge();
                writer.commit(); // and the old segments' files are deleted
                Corpus.assertSameSearches(Corpus.memoryIndex(pages), before);
            }
        }
        try (DiskIndex after = DiskIndex.open(dir)) {
            assertEquals(1, after.segmentCount());
        }
    }
}
