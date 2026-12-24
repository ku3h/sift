package io.github.ku3h.sift.index;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.Fuzz;
import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.search.Bm25;
import io.github.ku3h.sift.search.Hit;
import io.github.ku3h.sift.search.Query;
import io.github.ku3h.sift.search.QueryParser;
import io.github.ku3h.sift.search.Searcher;
import io.github.ku3h.sift.search.Snippets;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Damages an index's files a few bytes at a time, as a failing disk might, then opens and searches it. Only the
 * commit file is checked in full on every open, so damage inside a segment reaches the code that decodes it. That
 * code must report the damage as an I/O error, never crash, hang or try to allocate a huge array.
 */
@Timeout(300)
class DamagedIndexFuzzTest {
    private static final List<String> WORDS = List.of("apple", "pie", "tart", "oven", "flour", "butter", "golden", "crumble",
            "baking", "sugar", "salt", "water", "bread", "dough", "crust", "cream", "lemon", "honey", "toast", "jam");

    @TempDir
    Path dir;

    @Test
    void damagedSegmentsFailOnlyAsIoErrors() throws IOException {
        Fuzz fuzz = new Fuzz(31);
        try (IndexWriter writer = IndexWriter.open(dir, Analyzer.english())) {
            for (int i = 0; i < 300; i++) {
                writer.update(new Document("https://example.com/" + i, fuzz.glue(WORDS, 4), fuzz.glue(WORDS, 120)));
            }
            writer.commit();
            for (int i = 0; i < 300; i += 7) writer.delete("https://example.com/" + i); // a deletes file too
            writer.commit();
        }
        Map<Path, byte[]> originals = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.sorted().toList()) originals.put(file, Files.readAllBytes(file));
        }
        List<Path> damageable = new ArrayList<>();
        for (Path file : originals.keySet()) {
            if (file.getFileName().toString().startsWith("seg")) damageable.add(file); // not the commit or the lock
        }
        assertTrue(damageable.size() >= 7, "a segment's six files and its deletes: " + originals.keySet());

        QueryParser parser = new QueryParser(Analyzer.english());
        List<Query> queries = List.of(parser.parse("apple"), parser.parse("apple pie"), parser.parse("\"golden crust\""),
                parser.parse("title:bread -jam"), parser.parse("sugar OR salt OR honey"), parser.anyWords("lemon cream toast"));
        Snippets snippets = new Snippets(Analyzer.english());
        int rounds = Math.max(100, Fuzz.ROUNDS / 4);
        for (int round = 0; round < rounds; round++) {
            Path target = fuzz.pick(damageable);
            byte[] bytes = originals.get(target).clone();
            int changes = 1 + fuzz.nextInt(3);
            for (int i = 0; i < changes; i++) {
                // mostly inside the file, past the header and before the footer, where only decoding can notice
                int at = bytes.length <= 40 || fuzz.nextInt(10) == 0 ? fuzz.nextInt(bytes.length) : 24 + fuzz.nextInt(bytes.length - 40);
                bytes[at] = switch (fuzz.nextInt(3)) {
                    case 0 -> (byte) (bytes[at] ^ (1 << fuzz.nextInt(8))); // one bit flipped
                    case 1 -> (byte) 0xFF;
                    default -> (byte) fuzz.nextInt(256);
                };
            }
            Files.write(target, bytes);
            long start = System.nanoTime();
            try (DiskIndex index = DiskIndex.open(dir)) {
                Searcher searcher = new Searcher(index, Bm25.DEFAULT);
                for (Query query : queries) {
                    for (Hit hit : searcher.search(query, 10).hits()) {
                        Document page = index.document(hit.doc());
                        snippets.snippet(page.body(), query);
                    }
                    searcher.searchExhaustively(query, 10);
                }
            } catch (IOException | UncheckedIOException e) {
                // what damage should look like: reads that can't throw IOException wrap it
            } catch (RuntimeException | OutOfMemoryError e) {
                throw new AssertionError("round " + round + ": damage to " + target.getFileName() + " crashed the search", e);
            } finally {
                Files.write(target, originals.get(target));
            }
            long took = (System.nanoTime() - start) / 1_000_000;
            assertTrue(took < 10_000, "round " + round + ": " + took + " ms with " + target.getFileName() + " damaged");
        }
    }
}
