package io.github.ku3h.sift.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.DiskIndex;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.IndexReader;
import io.github.ku3h.sift.index.IndexWriter;
import io.github.ku3h.sift.index.MemoryIndex;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** WAND has to give exactly what scoring every document gives, while scoring fewer of them. */
class WandTest {
    private static final Analyzer ENGLISH = Analyzer.english();
    private static final QueryParser PARSER = new QueryParser(ENGLISH);
    private static final List<String> WORDS = vocabulary(3000);
    private static final double[] ZIPF = zipf(WORDS.size(), 1.05);
    private static final List<Bm25> SETTINGS = List.of(Bm25.DEFAULT, new Bm25(0, 2, 1, 0.75, 0.75),
            new Bm25(3, 1, 1, 1, 1), new Bm25(1.2, 0, 1, 0, 0.5));

    @TempDir
    Path dir;

    /** Made-up words, so the analyzer keeps them apart: "bakomi", "tesura" and so on. */
    private static List<String> vocabulary(int size) {
        String[] syllables = {"ba", "ko", "mi", "te", "su", "ra", "zo", "li", "pe", "nu", "da", "fi", "go", "ha", "jo",
                "ke", "lu", "mo", "ni", "po", "ri", "sa", "tu", "vo", "wa", "yo", "zu"};
        Random random = new Random(7);
        LinkedHashSet<String> words = new LinkedHashSet<>();
        while (words.size() < size) {
            StringBuilder word = new StringBuilder();
            for (int i = 2 + random.nextInt(3); i > 0; i--) word.append(syllables[random.nextInt(syllables.length)]);
            words.add(word.toString());
        }
        return List.copyOf(words);
    }

    /** Running totals of 1 / rank^s, so a few words are everywhere and most are rare, as in real text. */
    private static double[] zipf(int size, double s) {
        double[] cumulative = new double[size];
        double sum = 0;
        for (int rank = 1; rank <= size; rank++) cumulative[rank - 1] = sum += 1 / Math.pow(rank, s);
        for (int i = 0; i < size; i++) cumulative[i] /= sum;
        return cumulative;
    }

    private static String word(Random random) {
        int at = Arrays.binarySearch(ZIPF, random.nextDouble());
        return WORDS.get(Math.min(WORDS.size() - 1, at < 0 ? -at - 1 : at));
    }

    private static String words(Random random, int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) text.append(word(random)).append(' ');
        return text.toString();
    }

    private static List<Document> pages(int count) {
        Random random = new Random(11);
        List<Document> pages = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String title = random.nextInt(5) == 0 ? "" : words(random, 1 + random.nextInt(6));
            pages.add(new Document("u" + i, title, words(random, 20 + random.nextInt(400))));
        }
        return pages;
    }

    /** Two to seven words, usually with a rarer one among them, as people search. */
    private static List<Query> queries(int count) {
        Random random = new Random(23);
        List<Query> queries = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            StringBuilder text = new StringBuilder(words(random, 2 + random.nextInt(6)));
            if (random.nextInt(4) != 0) text.append(WORDS.get(100 + random.nextInt(2000)));
            queries.add(PARSER.anyWords(text.toString()));
        }
        String a = WORDS.get(3), b = WORDS.get(40), c = WORDS.get(700), d = WORDS.get(1), e = WORDS.get(12);
        queries.add(new Query.Any(List.of(PARSER.parse(a + " " + b), PARSER.parse('"' + d + " " + e + '"'),
                PARSER.parse(c), PARSER.parse(b + " -" + e), PARSER.parse("title:" + a))));
        queries.add(new Query.Any(List.of(PARSER.parse(c + " OR " + d), PARSER.parse(e))));
        return queries;
    }

    private static MemoryIndex memoryIndex(List<Document> pages) {
        MemoryIndex index = new MemoryIndex(ENGLISH);
        for (Document page : pages) index.add(page);
        return index;
    }

    /** Checks every query at several limits, and returns how many documents WAND and the full search scored. */
    private static long[] assertSameAsScoringEverything(IndexReader index, Bm25 bm25, int exactCount) {
        Searcher searcher = new Searcher(index, bm25, exactCount);
        long wandScored = 0, allScored = 0;
        for (Query query : queries(150)) {
            for (int limit : new int[] {1, 3, 10, 100}) {
                Results all = searcher.searchExhaustively(query, limit);
                Results wand = searcher.search(query, limit);
                assertEquals(all.hits(), wand.hits(), query + " with limit " + limit + " and " + bm25);
                if (wand.exact()) {
                    assertEquals(all.totalMatches(), wand.totalMatches(), query + " was counted exactly");
                } else {
                    assertTrue(wand.totalMatches() < all.totalMatches(), query + " skipped documents");
                    assertTrue(wand.totalMatches() >= exactCount, "nothing is skipped before the exact count");
                }
                if (limit == 10) {
                    wandScored += wand.totalMatches();
                    allScored += all.totalMatches();
                }
            }
        }
        return new long[] {wandScored, allScored};
    }

    @Test
    void givesExactlyWhatScoringEverythingGives() {
        MemoryIndex index = memoryIndex(pages(4000));
        for (Bm25 bm25 : SETTINGS) {
            long[] scored = assertSameAsScoringEverything(index, bm25, 0);
            assertTrue(scored[0] < scored[1] / 2, "WAND scored " + scored[0] + " documents for the top 10s, the full search "
                    + scored[1] + " with " + bm25);
        }
    }

    @Test
    void givesTheSameOnDiskAcrossSegmentsWithDeletedPages() throws IOException {
        List<Document> pages = pages(4000);
        try (IndexWriter writer = IndexWriter.open(dir, ENGLISH, new IndexWriter.Config(60_000, 1000))) {
            for (Document page : pages) writer.add(page);
            for (int i = 0; i < pages.size(); i += 17) writer.delete(pages.get(i).url());
            writer.commit();
        }
        try (DiskIndex index = DiskIndex.open(dir)) {
            assertTrue(index.segmentCount() > 3, index.segmentCount() + " segments");
            long[] scored = assertSameAsScoringEverything(index, Bm25.DEFAULT, 0);
            assertTrue(scored[0] < scored[1] / 2, scored[0] + " against " + scored[1]);
        }
    }

    @Test
    void countsTheFirstThousandMatchesExactly() {
        MemoryIndex index = memoryIndex(pages(4000));
        Searcher searcher = new Searcher(index, Bm25.DEFAULT);
        assertSameAsScoringEverything(index, Bm25.DEFAULT, Searcher.EXACT_COUNT);
        Query common = PARSER.anyWords(WORDS.get(0) + " " + WORDS.get(2000));
        Results all = searcher.searchExhaustively(common, 10);
        Results wand = searcher.search(common, 10);
        assertTrue(all.totalMatches() > 3000, all.totalMatches() + " matches");
        assertFalse(wand.exact(), "a word on almost every page leaves plenty to skip");
        assertTrue(wand.totalMatches() >= Searcher.EXACT_COUNT && wand.totalMatches() < all.totalMatches());
        Query rare = PARSER.anyWords(WORDS.get(1500) + " " + WORDS.get(2500));
        assertTrue(searcher.search(rare, 10).exact(), "under a thousand matches are all counted");
    }

    @Test
    void breaksTiesTheSameWay() {
        MemoryIndex index = new MemoryIndex(ENGLISH);
        for (int i = 0; i < 40; i++) index.add(new Document("u" + i, "", i % 3 == 0 ? "alpha beta" : "alpha beta gamma"));
        Searcher searcher = new Searcher(index, Bm25.DEFAULT, 0);
        Query query = PARSER.anyWords("alpha beta");
        for (int limit : new int[] {1, 5, 39, 40, 41}) {
            assertEquals(searcher.searchExhaustively(query, limit).hits(), searcher.search(query, limit).hits());
        }
        assertEquals(List.of(0, 3, 6, 9, 12), searcher.search(query, 5).hits().stream().map(Hit::doc).toList(),
                "the shorter pages score higher, the earliest of them first");
    }
}
