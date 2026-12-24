package io.github.ku3h.sift.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.search.Bm25;
import io.github.ku3h.sift.search.Hit;
import io.github.ku3h.sift.search.QueryParser;
import io.github.ku3h.sift.search.Searcher;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DeleteTest {
    /** Segments flush and merge often, so deletes land on segments that are being merged. */
    private static final IndexWriter.Config SMALL = new IndexWriter.Config(5_000, 3);

    @TempDir
    Path dir;

    private IndexWriter writer() throws IOException {
        return IndexWriter.open(dir, Corpus.ENGLISH, SMALL);
    }

    /** The URLs of the pages a query finds. */
    private static Set<String> found(IndexReader index, String query) {
        List<Hit> hits = new Searcher(index, Bm25.DEFAULT).search(new QueryParser(Corpus.ENGLISH).parse(query), 100_000).hits();
        return hits.stream().map(hit -> index.document(hit.doc()).url()).collect(Collectors.toCollection(TreeSet::new));
    }

    /** Every page that isn't deleted, by URL. */
    private static Map<String, Document> live(DiskIndex index) {
        Map<String, Document> live = new HashMap<>();
        for (int doc = 0; doc < index.docCount(); doc++) {
            if (index.isDeleted(doc)) continue;
            Document page = index.document(doc);
            assertEquals(null, live.put(page.url(), page), "one live page per URL: " + page.url());
        }
        assertEquals(live.size(), index.liveDocCount());
        return live;
    }

    @Test
    void aDeletedPageDisappearsAtTheNextCommit() throws IOException {
        try (IndexWriter writer = writer()) {
            writer.add(new Document("https://a", "Apples", "red apples"));
            writer.add(new Document("https://b", "Bananas", "yellow bananas"));
            writer.commit();
            writer.delete("https://a");
            try (DiskIndex before = DiskIndex.open(dir)) {
                assertEquals(Set.of("https://a"), found(before, "apples"), "not committed yet");
                writer.commit();
            }
        }
        try (DiskIndex after = DiskIndex.open(dir)) {
            assertEquals(Set.of(), found(after, "apples"));
            assertEquals(Set.of("https://b"), found(after, "bananas"));
            assertEquals(2, after.docCount(), "its number stays taken until a merge");
            assertEquals(1, after.liveDocCount());
            assertTrue(after.isDeleted(0));
            assertFalse(after.isDeleted(1));
            after.verify();
        }
    }

    @Test
    void deletesPagesStillInMemory() throws IOException {
        try (IndexWriter writer = writer()) {
            writer.add(new Document("https://a", "", "kept"));
            writer.add(new Document("https://b", "", "dropped"));
            writer.delete("https://b");
            writer.add(new Document("https://b", "", "added again after the delete"));
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(2, index.docCount(), "a page deleted before it reached disk is never written");
            assertEquals(Set.of(), found(index, "dropped"));
            assertEquals(Set.of("https://b"), found(index, "again"));
        }
    }

    @Test
    void updateReplacesAPage() throws IOException {
        try (IndexWriter writer = writer()) {
            writer.add(new Document("https://news", "Monday", "old story"));
            writer.commit();
            writer.update(new Document("https://news", "Tuesday", "new story"));
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(Set.of(), found(index, "old"));
            assertEquals(Set.of("https://news"), found(index, "new"));
            assertEquals(Set.of("https://news"), found(index, "story"), "found once, not twice");
            assertEquals("Tuesday", live(index).get("https://news").title());
        }
    }

    @Test
    void eachCommitWritesANewDeletesFileAndTheOldOneGoes() throws IOException {
        try (IndexWriter writer = writer()) {
            for (int i = 0; i < 10; i++) writer.add(new Document("u" + i, "", "page"));
            writer.commit();
            writer.delete("u1");
            writer.commit();
            writer.delete("u2");
            writer.commit();
        }
        try (Stream<Path> files = Files.list(dir)) {
            List<String> deletes = files.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".del")).toList();
            assertEquals(List.of("seg0_2.del"), deletes);
        }
        try (IndexWriter writer = writer()) {
            writer.delete("u3");
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(7, index.liveDocCount(), "deletes made by an earlier writer are kept");
        }
    }

    @Test
    void manyAddsDeletesAndUpdatesEndWhereTheyShould() throws IOException {
        Random random = new Random(99);
        List<Document> pages = Corpus.pages(20, 1500);
        Map<String, Document> expected = new LinkedHashMap<>();
        try (IndexWriter writer = writer()) {
            for (int i = 0; i < pages.size(); i++) {
                Document page = pages.get(i);
                writer.add(page);
                expected.put(page.url(), page);
                if (random.nextInt(4) == 0) {
                    String url = pages.get(random.nextInt(i + 1)).url();
                    writer.delete(url);
                    expected.remove(url);
                }
                if (random.nextInt(5) == 0) {
                    Document old = pages.get(random.nextInt(i + 1));
                    Document changed = new Document(old.url(), old.title() + " updated", old.body() + " revised");
                    writer.update(changed);
                    expected.put(changed.url(), changed);
                }
                if (random.nextInt(200) == 0) writer.commit();
            }
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertEquals(expected, live(index));
            MemoryIndex reference = Corpus.memoryIndex(new ArrayList<>(expected.values()));
            for (String query : Corpus.QUERIES) assertEquals(found(reference, query), found(index, query), query);
            assertEquals(found(reference, "updated"), found(index, "updated"));
            index.verify();
        }
    }
}
