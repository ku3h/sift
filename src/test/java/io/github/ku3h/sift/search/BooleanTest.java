package io.github.ku3h.sift.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.MemoryIndex;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BooleanTest {
    private final MemoryIndex index = new MemoryIndex(Analyzer.english());

    @BeforeEach
    void addPages() {
        index.add(new Document("u0", "", "java search engine"));
        index.add(new Document("u1", "", "python search engine"));
        index.add(new Document("u2", "", "java coffee"));
        index.add(new Document("u3", "", "kotlin search"));
    }

    private List<Integer> matches(Query query) {
        return new Searcher(index, Bm25.DEFAULT).search(query, 100).hits().stream().map(Hit::doc).sorted().toList();
    }

    private static Query term(String term) {
        return new Query.Term(null, term);
    }

    private static Query all(List<Query> must, List<Query> mustNot) {
        return new Query.All(must, mustNot);
    }

    @Test
    void needsEveryRequiredTerm() {
        assertEquals(List.of(0, 1), matches(all(List.of(term("search"), term("engin")), List.of())));
    }

    @Test
    void acceptsEitherSideOfAnOr() {
        assertEquals(List.of(0, 2, 3), matches(new Query.Any(List.of(term("java"), term("kotlin")))));
    }

    @Test
    void leavesOutExcludedTerms() {
        assertEquals(List.of(0, 3), matches(all(List.of(term("search")), List.of(term("python")))));
        assertEquals(List.of(0), matches(all(List.of(term("java")), List.of(term("coffe"), term("kotlin")))));
    }

    @Test
    void putsAnOrInsideAnAnd() {
        Query javaOrKotlin = new Query.Any(List.of(term("java"), term("kotlin")));
        assertEquals(List.of(0, 3), matches(all(List.of(javaOrKotlin, term("search")), List.of())));
    }

    @Test
    void aRequiredTermNoPageHasMatchesNothing() {
        assertEquals(List.of(), matches(all(List.of(term("java"), term("durian")), List.of())));
    }

    @Test
    void anExcludedTermNoPageHasChangesNothing() {
        assertEquals(List.of(0, 2), matches(all(List.of(term("java")), List.of(term("durian")))));
    }

    @Test
    void exclusionsAloneMatchNothing() {
        assertEquals(List.of(), matches(all(List.of(), List.of(term("java")))));
    }

    @Test
    void scoresAMatchByAddingUpItsRequiredParts() {
        double search = scoreOfFirstPage(term("search"));
        double engine = scoreOfFirstPage(term("engin"));
        assertEquals(search + engine, scoreOfFirstPage(all(List.of(term("search"), term("engin")), List.of())), 1e-12);
        assertEquals(search, scoreOfFirstPage(all(List.of(term("search")), List.of(term("python")))), 1e-12,
                "an exclusion doesn't change the score");
    }

    private double scoreOfFirstPage(Query query) {
        return new Searcher(index, Bm25.DEFAULT).search(query, 10).hits().stream()
                .filter(hit -> hit.doc() == 0)
                .findFirst()
                .orElseThrow()
                .score();
    }

    @Test
    void findsEveryMatchInLongLists() {
        MemoryIndex big = new MemoryIndex(Analyzer.english());
        for (int i = 0; i < 1000; i++) {
            StringBuilder text = new StringBuilder("filler");
            if (i % 2 == 0) text.append(" even");
            if (i % 3 == 0) text.append(" three");
            if (i % 5 == 0) text.append(" five");
            big.add(new Document("u" + i, "", text.toString()));
        }
        Searcher searcher = new Searcher(big, Bm25.DEFAULT);

        // Even and a multiple of three: the 167 multiples of 6 from 0 to 996.
        Results sixes = searcher.search(all(List.of(term("even"), term("three")), List.of()), 1000);
        assertEquals(167, sixes.totalMatches());
        assertTrue(sixes.hits().stream().allMatch(hit -> hit.doc() % 6 == 0));

        // ...but not a multiple of five: minus the 34 multiples of 30.
        Results notFives = searcher.search(all(List.of(term("even"), term("three")), List.of(term("five"))), 1000);
        assertEquals(133, notFives.totalMatches());
        assertTrue(notFives.hits().stream().allMatch(hit -> hit.doc() % 6 == 0 && hit.doc() % 30 != 0));
    }
}
