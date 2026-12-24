package io.github.ku3h.sift.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.Field;
import io.github.ku3h.sift.index.MemoryIndex;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Scores worked out by hand from the BM25F formula, with k1 = 1.2 and b = 0.75. */
class RankingTest {
    private static final double CLOSE = 1e-9;
    private final MemoryIndex index = new MemoryIndex(Analyzer.english());

    private Results search(Query query, int limit) {
        return new Searcher(index, Bm25.DEFAULT).search(query, limit);
    }

    private static Query term(String term) {
        return new Query.Term(null, term);
    }

    private static void assertHit(int doc, double score, Hit hit) {
        assertEquals(doc, hit.doc(), "document");
        assertEquals(score, hit.score(), CLOSE, "score of document " + doc);
    }

    /** Three bodies of 3, 2 and 4 terms: an average length of 3. */
    private void addFruit() {
        index.add(new Document("u0", "", "apple banana apple"));
        index.add(new Document("u1", "", "banana cherry"));
        index.add(new Document("u2", "", "cherry date elderberry fig"));
    }

    @Test
    void idfFollowsTheFormula() {
        assertEquals(Math.log(8.0 / 3), Bm25.idf(3, 1), CLOSE); // ln(1 + 2.5 / 1.5)
        assertEquals(Math.log(1.6), Bm25.idf(3, 2), CLOSE); // ln(1 + 1.5 / 2.5)
        assertTrue(Bm25.idf(3, 3) > 0, "a term in every document still counts a little");
    }

    @Test
    void scoresATermByHowOftenItOccurs() {
        addFruit();
        // "apple" is in 1 of 3 documents, twice in document 0, whose length is the average, so the length
        // adjustment is 1: score = idf * 2 * 2.2 / (1.2 + 2)
        Results results = search(term("appl"), 10);
        assertEquals(1, results.totalMatches());
        assertHit(0, Math.log(8.0 / 3) * 2 * 2.2 / 3.2, results.hits().getFirst()); // 1.3486...
    }

    @Test
    void ranksAShorterPageHigherForTheSameCount() {
        addFruit();
        // "banana" is once in document 0 (length 3, adjustment 1) and once in document 1 (length 2):
        // adjustment 0.25 + 0.75 * 2/3 = 0.75, so its count becomes 1 / 0.75 = 4/3
        double idf = Math.log(1.6);
        List<Hit> hits = search(term("banana"), 10).hits();
        assertEquals(2, hits.size());
        assertHit(1, idf * (4.0 / 3) * 2.2 / (1.2 + 4.0 / 3), hits.get(0)); // 0.5442...
        assertHit(0, idf, hits.get(1)); // a single match in an average-length page scores its idf: 0.4700...
    }

    @Test
    void addsUpTheTermsAPageMatches() {
        addFruit();
        // banana or cherry: document 1 has both; document 2 has cherry in a long page (adjustment 1.25)
        double idf = Math.log(1.6);
        double shortPage = idf * (4.0 / 3) * 2.2 / (1.2 + 4.0 / 3);
        Results results = search(new Query.Any(List.of(term("banana"), term("cherri"))), 10);
        assertEquals(3, results.totalMatches());
        assertHit(1, 2 * shortPage, results.hits().get(0)); // 1.0884...
        assertHit(0, idf, results.hits().get(1)); // 0.4700...
        assertHit(2, idf * 0.8 * 2.2 / (1.2 + 0.8), results.hits().get(2)); // 0.4136...
    }

    @Test
    void countsATitleMatchDouble() {
        index.add(new Document("u0", "Java", "Coffee from Indonesia"));
        index.add(new Document("u1", "Coffee", "Java is an island"));
        // "java" is in both documents. Titles average 1 term and bodies 2 (stopwords don't count), and each
        // document is exactly average, so every length adjustment is 1.
        double idf = Math.log(1.2);
        List<Hit> hits = search(term("java"), 10).hits();
        assertHit(0, idf * 2 * 2.2 / (1.2 + 2), hits.get(0)); // the title match, weighted 2
        assertHit(1, idf, hits.get(1)); // the body match, weighted 1

        List<Hit> titleOnly = search(new Query.Term(Field.TITLE, "java"), 10).hits();
        assertEquals(1, titleOnly.size());
        assertHit(0, idf * 2 * 2.2 / 3.2, titleOnly.getFirst());
        List<Hit> bodyOnly = search(new Query.Term(Field.BODY, "java"), 10).hits();
        assertEquals(1, bodyOnly.size());
        assertHit(1, idf, bodyOnly.getFirst());
    }

    @Test
    void averagesTitleLengthOnlyOverPagesWithATitle() {
        index.add(new Document("u0", "Java", "Coffee"));
        index.add(new Document("u1", "", "Java island"));
        // Only document 0 has a title, so the average title is 1 term and its adjustment is 1. (Counting the
        // missing title as 0 would halve the average and push document 0's score down.) Bodies average 1.5 terms,
        // so document 1's adjustment is 0.25 + 0.75 * 2 / 1.5 = 1.25.
        double idf = Math.log(1.2);
        List<Hit> hits = search(term("java"), 10).hits();
        assertHit(0, idf * 2 * 2.2 / (1.2 + 2), hits.get(0));
        assertHit(1, idf * 0.8 * 2.2 / (1.2 + 0.8), hits.get(1));
    }

    @Test
    void breaksTiesByDocumentNumber() {
        index.add(new Document("u0", "Java", "Coffee from Indonesia"));
        index.add(new Document("u1", "Coffee", "Java is an island"));
        Bm25 equalFields = new Bm25(1.2, 1, 1, 0.75, 0.75);
        List<Hit> hits = new Searcher(index, equalFields).search(term("java"), 10).hits();
        assertEquals(hits.get(0).score(), hits.get(1).score(), CLOSE);
        assertEquals(List.of(0, 1), hits.stream().map(Hit::doc).toList());
    }

    @Test
    void keepsOnlyTheBestUpToTheLimit() {
        addFruit();
        Query query = new Query.Any(List.of(term("banana"), term("cherri")));
        Results one = search(query, 1);
        assertEquals(3, one.totalMatches());
        assertEquals(List.of(1), one.hits().stream().map(Hit::doc).toList());

        Results none = search(query, 0);
        assertEquals(3, none.totalMatches(), "still counts the matches");
        assertEquals(List.of(), none.hits());

        assertThrows(IllegalArgumentException.class, () -> search(query, -1));
    }

    @Test
    void findsNothingForUnknownTermsOrAnEmptyIndex() {
        assertEquals(0, search(term("appl"), 10).totalMatches(), "empty index");
        addFruit();
        assertEquals(0, search(term("durian"), 10).totalMatches());
        assertEquals(0, search(new Query.Any(List.of()), 10).totalMatches());
    }

    @Test
    void rejectsSettingsOutsideTheirRange() {
        assertThrows(IllegalArgumentException.class, () -> new Bm25(-1, 1, 1, 0.75, 0.75));
        assertThrows(IllegalArgumentException.class, () -> new Bm25(1.2, 1, 1, 1.5, 0.75));
        assertThrows(IllegalArgumentException.class, () -> new Bm25(Double.NaN, 1, 1, 0.75, 0.75));
    }
}
