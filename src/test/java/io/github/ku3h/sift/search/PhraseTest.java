package io.github.ku3h.sift.search;

import static io.github.ku3h.sift.index.DocIterator.NO_MORE_DOCS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.analysis.Token;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.Field;
import io.github.ku3h.sift.index.MemoryIndex;
import io.github.ku3h.sift.index.Postings;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PhraseTest {
    private static final Analyzer ENGLISH = Analyzer.english();
    private final MemoryIndex index = new MemoryIndex(ENGLISH);

    @BeforeEach
    void addPages() {
        index.add(new Document("u0", "", "New York City"));
        index.add(new Document("u1", "", "york new"));
        index.add(new Document("u2", "", "new and improved york"));
        index.add(new Document("u3", "", "University of Pennsylvania"));
        index.add(new Document("u4", "", "university in pennsylvania"));
        index.add(new Document("u5", "", "Pennsylvania University"));
        index.add(new Document("u6", "", "new york, new york"));
        index.add(new Document("u7", "New York", "travel guide"));
        index.add(new Document("u8", "new", "york"));
    }

    /** A phrase query built the way the query parser will: analyzed, with offsets from the first term. */
    private static Query phrase(Field field, String text) {
        List<Token> tokens = ENGLISH.tokens(text);
        int first = tokens.getFirst().position();
        return new Query.Phrase(field,
                tokens.stream().map(Token::term).toList(),
                tokens.stream().map(token -> token.position() - first).toList());
    }

    private List<Integer> matches(Query query) {
        return new Searcher(index, Bm25.DEFAULT).search(query, 100).hits().stream().map(Hit::doc).sorted().toList();
    }

    @Test
    void needsTheWordsSideBySideInOrder() {
        // Not 1 (wrong order), 2 (a word between) or 8 ("new" is the title and "york" the body).
        assertEquals(List.of(0, 6, 7), matches(phrase(null, "new york")));
    }

    @Test
    void keepsTheGapsStopwordsLeave() {
        assertEquals(List.of(3, 4), matches(phrase(null, "University of Pennsylvania")));
    }

    @Test
    void looksInOneFieldWhenAsked() {
        assertEquals(List.of(7), matches(phrase(Field.TITLE, "new york")));
        assertEquals(List.of(0, 6), matches(phrase(Field.BODY, "new york")));
    }

    @Test
    void countsEveryOccurrence() {
        Postings phrase = new PhrasePostings(
                new Postings[] {index.postings(Field.BODY, "new"), index.postings(Field.BODY, "york")}, new int[] {0, 1});
        assertEquals(0, phrase.nextDoc());
        assertEquals(1, phrase.freq());
        assertEquals(6, phrase.nextDoc(), "jumps over pages where the words aren't side by side");
        assertEquals(2, phrase.freq());
        assertEquals(0, phrase.position(0));
        assertEquals(2, phrase.position(1));
        assertEquals(NO_MORE_DOCS, phrase.nextDoc());
    }

    @Test
    void ranksAPhraseThatOccursTwiceFirst() {
        List<Hit> hits = new Searcher(index, Bm25.DEFAULT).search(phrase(Field.BODY, "new york"), 10).hits();
        assertEquals(List.of(6, 0), hits.stream().map(Hit::doc).toList());
    }

    @Test
    void handlesAWordRepeatedInThePhrase() {
        MemoryIndex buffalo = new MemoryIndex(ENGLISH);
        buffalo.add(new Document("u0", "", "buffalo buffalo buffalo"));
        buffalo.add(new Document("u1", "", "buffalo wings"));
        Postings twice = new PhrasePostings(
                new Postings[] {buffalo.postings(Field.BODY, "buffalo"), buffalo.postings(Field.BODY, "buffalo")},
                new int[] {0, 1});
        assertEquals(0, twice.nextDoc());
        assertEquals(2, twice.freq(), "starts at 0 and 1");
        assertEquals(NO_MORE_DOCS, twice.nextDoc());
    }

    @Test
    void worksInsideAndsAndExclusions() {
        Query city = new Query.Term(null, "citi");
        assertEquals(List.of(0), matches(new Query.All(List.of(phrase(null, "new york"), city), List.of())));
        Query newButNotNewYork = new Query.All(List.of(new Query.Term(null, "new")), List.of(phrase(null, "new york")));
        assertEquals(List.of(1, 2, 8), matches(newButNotNewYork));
    }

    @Test
    void findsNothingWhenATermIsMissing() {
        assertEquals(List.of(), matches(phrase(null, "new jersey")));
    }

    @Test
    void rejectsAPhraseWithoutTerms() {
        assertThrows(IllegalArgumentException.class, () -> new Query.Phrase(null, List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Query.Phrase(null, List.of("a", "b"), List.of(0)));
    }
}
