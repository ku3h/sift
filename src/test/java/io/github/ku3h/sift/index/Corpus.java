package io.github.ku3h.sift.index;

import static io.github.ku3h.sift.index.DocIterator.NO_MORE_DOCS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.search.Bm25;
import io.github.ku3h.sift.search.QueryParser;
import io.github.ku3h.sift.search.Searcher;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/** Made-up pages for testing the index, and checks that two indexes hold the same thing. */
final class Corpus {
    static final Analyzer ENGLISH = Analyzer.english();

    /** Common words first, so picking low indexes more often gives word counts shaped like real text. */
    private static final String[] WORDS = {
        "the", "search", "of", "engine", "and", "index", "java", "page", "to", "query", "result", "term", "a", "fast",
        "document", "in", "rank", "web", "is", "crawl", "link", "score", "phrase", "new", "york", "city", "data",
        "disk", "memory", "segment", "merge", "commit", "file", "word", "text", "title", "body", "university",
        "pennsylvania", "café", "naïve", "日本", "mp3", "1990s", "state-of-the-art", "don't", "Kush's", "connected",
        "connecting", "connection", "running", "runs", "ran"
    };

    private Corpus() {
    }

    /** Pages whose words follow a long-tailed distribution, so some terms are in thousands of pages and most in few. */
    static List<Document> pages(long seed, int count) {
        Random random = new Random(seed);
        List<Document> pages = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String title = random.nextInt(5) == 0 ? "" : words(random, random.nextInt(1, 7));
            String body = random.nextInt(20) == 0 ? "" : words(random, random.nextInt(1, 300));
            pages.add(new Document("https://example.com/" + seed + "/" + i, title, body));
        }
        return pages;
    }

    private static String words(Random random, int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) text.append(random.nextInt(12) == 0 ? ", " : " ");
            double skew = Math.pow(random.nextDouble(), 3);
            int pick = (int) (skew * (WORDS.length + 1500));
            text.append(pick < WORDS.length ? WORDS[pick] : "w" + Integer.toString(pick * 7919 % 4093, 36));
        }
        return text.toString();
    }

    static MemoryIndex memoryIndex(List<Document> pages) {
        MemoryIndex index = new MemoryIndex(ENGLISH);
        for (Document page : pages) index.add(page);
        return index;
    }

    /** Searches that cover every kind of query. */
    static final List<String> QUERIES = List.of(
            "search", "search engine", "java OR query", "index -disk", "\"new york\"", "\"new york city\"",
            "title:search", "body:\"search engine\"", "university of pennsylvania", "\"university of pennsylvania\"",
            "café", "日本", "mp3 1990s", "state-of-the-art", "connected", "kush", "nothingmatchesthis",
            "the", "-search", "rank OR score OR link", "w1 OR w2 OR w3", "segment merge commit");

    /** Checks that both indexes give the same results, scores included, for every test query. */
    static void assertSameSearches(IndexReader expected, IndexReader actual) {
        QueryParser parser = new QueryParser(ENGLISH);
        Searcher want = new Searcher(expected, Bm25.DEFAULT);
        Searcher got = new Searcher(actual, Bm25.DEFAULT);
        for (String query : QUERIES) {
            assertEquals(want.search(parser.parse(query), 50), got.search(parser.parse(query), 50), query);
            assertEquals(want.search(parser.anyWords(query), 50), got.search(parser.anyWords(query), 50), query);
        }
    }

    /** Checks that both indexes hold the same documents, statistics and postings, positions included. */
    static void assertSameIndex(MemoryIndex expected, IndexReader actual) {
        assertEquals(expected.docCount(), actual.docCount());
        for (Field field : Field.values()) {
            assertEquals(expected.totalLength(field), actual.totalLength(field), field.name());
            assertEquals(expected.docsWithField(field), actual.docsWithField(field), field.name());
            for (int doc = 0; doc < expected.docCount(); doc++) {
                assertEquals(expected.length(doc, field), actual.length(doc, field));
            }
        }
        for (int doc = 0; doc < expected.docCount(); doc++) assertEquals(expected.document(doc), actual.document(doc));
        Set<String> terms = new HashSet<>();
        for (Field field : Field.values()) terms.addAll(expected.terms(field));
        for (String term : terms) {
            assertEquals(expected.docFreq(term), actual.docFreq(term), term);
            for (Field field : Field.values()) assertSamePostings(expected.postings(field, term), actual.postings(field, term));
        }
        assertEquals(0, actual.docFreq("absent"));
        assertNull(actual.postings(Field.BODY, "absent"));
    }

    static void assertSamePostings(Postings expected, Postings actual) {
        if (expected == null) {
            assertNull(actual);
            return;
        }
        assertEquals(expected.cost(), actual.cost());
        for (int doc = expected.nextDoc(); doc != NO_MORE_DOCS; doc = expected.nextDoc()) {
            assertEquals(doc, actual.nextDoc());
            assertEquals(expected.freq(), actual.freq());
            for (int i = 0; i < expected.freq(); i++) assertEquals(expected.position(i), actual.position(i));
        }
        assertEquals(NO_MORE_DOCS, actual.nextDoc());
    }
}
