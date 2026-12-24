package io.github.ku3h.sift.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.analysis.Analyzer;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class SnippetsTest {
    private static final QueryParser PARSER = new QueryParser(Analyzer.english());
    private static final Snippets SNIPPETS = new Snippets(Analyzer.english());

    /** The snippet with its marked words in brackets, which is easy to read in a test. */
    private static String marked(String text, String query) {
        Snippet snippet = SNIPPETS.snippet(text, PARSER.parse(query));
        StringBuilder out = new StringBuilder(snippet.text());
        List<Snippet.Highlight> highlights = snippet.highlights();
        for (int i = highlights.size() - 1; i >= 0; i--) {
            out.insert(highlights.get(i).end(), ']').insert(highlights.get(i).start(), '[');
        }
        return out.toString();
    }

    private static String filler(String word, int count) {
        return (word + " ").repeat(count);
    }

    @Test
    void marksTheWordsTheIndexWouldMatch() {
        assertEquals("[Running] shoes for people who [run] on roads.",
                marked("Running shoes for people who run on roads.", "run"));
        assertEquals("The [Café] is open; [cafes] close early.", marked("The Café is open; cafes close early.", "cafe"));
    }

    @Test
    void picksTheStretchWithTheMostDifferentWords() {
        String text = filler("apple", 3) + filler("filler", 60) + "apple and banana and cherry together. "
                + filler("filler", 60) + filler("banana", 5);
        String snippet = marked(text, "apple OR banana OR cherry");
        assertTrue(snippet.contains("[apple] and [banana] and [cherry] together."), snippet);
        assertTrue(snippet.startsWith("…") && snippet.endsWith("…"), snippet);
        assertEquals(Snippets.WORDS, snippet.replace("…", "").split(" ").length, snippet);
    }

    @Test
    void centresTheWordsInTheStretch() {
        String text = filler("before", 50) + "needle " + filler("after", 50);
        String snippet = marked(text, "needle");
        int at = snippet.indexOf("[needle]");
        String left = snippet.substring(0, at), right = snippet.substring(at + 8);
        assertTrue(Math.abs(left.split(" ").length - right.split(" ").length) <= 2, snippet);
    }

    @Test
    void startsAtTheTopWhenNoWordMatches() {
        String text = "A page that matched on its title. " + filler("words", 100);
        String snippet = marked(text, "title:nothing");
        assertTrue(snippet.startsWith("A page that matched on its title. words"), snippet);
        assertTrue(snippet.endsWith("…") && snippet.length() <= Snippets.MAX_CHARS + 1, snippet.length() + " characters");
    }

    @Test
    void showsAShortPageWhole() {
        assertEquals("Small [page].", marked("Small page.", "page"));
        assertEquals("", marked("", "page"));
        assertEquals("", marked("... --- !!!", "page"));
    }

    @Test
    void keepsTheEndsOfTheTextAndOnlyMarksWhatTheQueryWants() {
        String text = filler("start", 40) + "\"java\" and (kotlin), not python.\nNext line.";
        String snippet = marked(text, "java OR kotlin -python");
        assertTrue(snippet.endsWith("\"[java]\" and ([kotlin]), not python. Next line."), snippet);
        assertTrue(marked(filler("lead", 60) + "(“quoted” needle) " + filler("tail", 60), "needle").contains(" (“quoted” [needle]) "));
        assertTrue(marked(filler("lead", 14) + "(opening " + filler("words", 13) + "needle " + filler("tail", 60), "needle")
                .startsWith("…(opening words"), "an opening bracket stays with its word");
        assertEquals(Set.of("java", "kotlin"), Snippets.terms(PARSER.parse("java OR kotlin -python")));
        assertEquals(Set.of("new", "york", "citi"), Snippets.terms(PARSER.parse("\"new york\" city")));
    }

    @Test
    void staysWithinTheCharacterBudgetForLongWords() {
        String longWord = "x".repeat(60);
        String text = filler(longWord, 20) + "target " + filler(longWord, 20);
        String snippet = marked(text, "target");
        assertTrue(snippet.contains("[target]"), snippet);
        assertTrue(snippet.length() <= Snippets.MAX_CHARS + 70, snippet.length() + " characters");
    }

    @Test
    @Timeout(5)
    void looksOnlyAtTheStartOfAHugePage() {
        String text = filler("hay", 200_000) + "needle";
        Snippet snippet = SNIPPETS.snippet(text, PARSER.parse("needle"));
        assertTrue(snippet.highlights().isEmpty(), "the needle is past the part searched");
        assertTrue(snippet.text().startsWith("hay hay"));
    }
}
