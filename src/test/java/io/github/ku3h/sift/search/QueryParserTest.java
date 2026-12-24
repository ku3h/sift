package io.github.ku3h.sift.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.Field;
import io.github.ku3h.sift.index.MemoryIndex;
import java.util.List;
import org.junit.jupiter.api.Test;

class QueryParserTest {
    private static final Query NOTHING = new Query.All(List.of(), List.of());
    private final QueryParser parser = new QueryParser(Analyzer.english());

    private static Query term(String term) {
        return new Query.Term(null, term);
    }

    private static Query all(Query... must) {
        return new Query.All(List.of(must), List.of());
    }

    @Test
    void aSingleWordIsATerm() {
        assertEquals(term("java"), parser.parse("Java"));
    }

    @Test
    void requiresEveryWord() {
        assertEquals(all(term("search"), term("engin")), parser.parse("search engines"));
    }

    @Test
    void quotesMakeAPhrase() {
        assertEquals(new Query.Phrase(null, List.of("search", "engin"), List.of(0, 1)), parser.parse("\"Search Engines\""));
        assertEquals(new Query.Phrase(null, List.of("univers", "pennsylvania"), List.of(0, 2)),
                parser.parse("\"university of pennsylvania\""), "the stopword leaves a gap");
    }

    @Test
    void aMinusLeavesAWordOrPhraseOut() {
        assertEquals(new Query.All(List.of(term("java")), List.of(term("coffe"))), parser.parse("java -coffee"));
        assertEquals(new Query.All(List.of(term("java")), List.of(new Query.Phrase(null, List.of("coffe", "bean"), List.of(0, 1)))),
                parser.parse("java -\"coffee beans\""));
    }

    @Test
    void orAcceptsEitherWordAndBindsTighterThanTheWordsAround() {
        Query javaOrKotlin = new Query.Any(List.of(term("java"), term("kotlin")));
        assertEquals(all(javaOrKotlin, term("tutori")), parser.parse("java OR kotlin tutorial"));
        assertEquals(new Query.Any(List.of(term("java"), term("kotlin"), term("scala"))), parser.parse("java OR kotlin OR scala"));
    }

    @Test
    void lowercaseOrIsJustAWord() {
        assertEquals(all(term("java"), term("kotlin")), parser.parse("java or kotlin"));
    }

    @Test
    void aFieldNameNarrowsAWordOrPhrase() {
        assertEquals(all(new Query.Term(Field.TITLE, "java"), new Query.Phrase(Field.BODY, List.of("search", "engin"), List.of(0, 1))),
                parser.parse("title:Java BODY:\"search engine\""));
        assertEquals(new Query.All(List.of(term("java")), List.of(new Query.Term(Field.TITLE, "coffe"))),
                parser.parse("java -title:coffee"));
    }

    @Test
    void anUnknownPrefixIsJustText() {
        assertEquals(new Query.Phrase(null, List.of("http", "exampl", "com"), List.of(0, 1, 2)), parser.parse("http://example.com"));
    }

    @Test
    void aWordTheAnalyzerSplitsBecomesAPhrase() {
        assertEquals(new Query.Phrase(null, List.of("state", "art"), List.of(0, 3)), parser.parse("state-of-the-art"));
        assertEquals(new Query.Phrase(null, List.of("3", "14"), List.of(0, 1)), parser.parse("3.14"));
    }

    @Test
    void stopwordsDropOut() {
        assertEquals(term("java"), parser.parse("the java"));
        assertEquals(NOTHING, parser.parse("the of and"));
        assertEquals(NOTHING, parser.parse("   "));
        assertEquals(NOTHING, parser.parse(""));
    }

    @Test
    void forgivesMessyInput() {
        assertEquals(all(term("unclos"), new Query.Phrase(null, List.of("quot", "here"), List.of(0, 1))),
                parser.parse("unclosed \"quote here"));
        assertEquals(all(term("java"), term("kotlin")), parser.parse("java - kotlin"));
        assertEquals(all(term("java"), term("kotlin")), parser.parse("java\u00A0kotlin"), "a non-breaking space splits words too");
        assertEquals(term("java"), parser.parse("OR java OR"), "an OR with nothing on one side is ignored");
        assertEquals(term("titl"), parser.parse("title:"), "a field name with nothing after it is a word");
        assertEquals(new Query.All(List.of(term("java"), term("kotlin")), List.of(term("coffe"))),
                parser.parse("java -coffee OR kotlin"), "an OR next to an exclusion doesn't join anything");
    }

    @Test
    void anyWordsAcceptsEveryTermOnce() {
        assertEquals(new Query.Any(List.of(term("search"), term("engin"), term("rank"), term("page"))),
                parser.anyWords("Search engines rank pages"));
        assertEquals(term("flow"), parser.anyWords("flow, flows, flow"));
        assertEquals(new Query.Any(List.of()), parser.anyWords("the"));
    }

    @Test
    void searchesFromTypedTextToRankedPages() {
        MemoryIndex index = new MemoryIndex(Analyzer.english());
        index.add(new Document("u0", "Java tutorial", "Learn Java step by step"));
        index.add(new Document("u1", "Kotlin tutorial", "Kotlin runs on the JVM"));
        index.add(new Document("u2", "Java coffee", "Coffee beans from Java, Indonesia"));
        index.add(new Document("u3", "Search engines", "How a search engine ranks pages"));
        Searcher searcher = new Searcher(index, Bm25.DEFAULT);

        assertEquals(List.of(0, 1), docs(searcher, "java OR kotlin tutorial"));
        assertEquals(List.of(0), docs(searcher, "java -coffee"));
        assertEquals(List.of(3), docs(searcher, "\"search engine\""));
        assertEquals(List.of(0, 2), docs(searcher, "title:java"));
        assertEquals(List.of(), docs(searcher, "the"));
    }

    private List<Integer> docs(Searcher searcher, String typed) {
        return searcher.search(parser.parse(typed), 10).hits().stream().map(Hit::doc).sorted().toList();
    }
}
