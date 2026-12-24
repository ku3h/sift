package io.github.ku3h.sift.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.Fuzz;
import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.MemoryIndex;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Random and hostile queries and pages. Nothing typed is ever an error, WAND always gives what scoring everything
 * gives, and a snippet never cuts a character in half or marks something outside itself.
 */
@Timeout(120)
class SearchFuzzTest {
    private static final List<String> WORDS = List.of("apple", "apples", "pie", "Pie", "baking", "tart", "état", "ETAT",
            "naïve", "café", "3.14", "state-of-the-art", "e-mail", "don't", "the", "a", "of", "and", "über", "東京", "😀",
            "e\u0301", "x", "running", "runs", "ran", "oven", "flour", "butter", "golden", "crumble");

    private static final List<String> QUERY_PIECES = new ArrayList<>(List.of(" ", "  ", "\t", "\n", "OR", "or", "-",
            "--", "\"", "\"\"", "title:", "body:", "TITLE:", "title:\"", "-title:", ":", "(", ")", "*", "+", "?", "'", "-\"",
            "OR OR", "- -", "\u3000"));

    static {
        QUERY_PIECES.addAll(WORDS);
    }

    private static final List<String> TEXT_PIECES = new ArrayList<>(List.of(" ", " ", " ", "\n", "\n\n", "\t", ".", ",",
            "!", "?", "(", ")", "\"", "“", "”", "'", "-", "—", "…", "x".repeat(400), "😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀😀",
            "\u00A0", "\u200B"));

    static {
        TEXT_PIECES.addAll(WORDS);
        TEXT_PIECES.addAll(WORDS);
    }

    private static MemoryIndex index(Fuzz fuzz) {
        MemoryIndex index = new MemoryIndex(Analyzer.english());
        for (int i = 0; i < 300; i++) {
            index.add(new Document("https://example.com/" + i, fuzz.glue(WORDS, 4), fuzz.glue(TEXT_PIECES, 80)));
        }
        return index;
    }

    @Test
    void nothingTypedBreaksASearchAndWandAgreesWithScoringEverything() {
        Fuzz fuzz = new Fuzz(11);
        Searcher searcher = new Searcher(index(fuzz), Bm25.DEFAULT);
        QueryParser parser = new QueryParser(Analyzer.english());
        for (int round = 0; round < Fuzz.ROUNDS; round++) {
            String typed = fuzz.glue(QUERY_PIECES, 12);
            for (Query query : List.of(parser.parse(typed), parser.anyWords(typed))) {
                int limit = 1 + fuzz.nextInt(12);
                Results fast = searcher.search(query, limit);
                Results full = searcher.searchExhaustively(query, limit);
                String context = "for " + escape(typed) + " as " + query;
                assertEquals(full.hits(), fast.hits(), context);
                if (fast.exact()) assertEquals(full.totalMatches(), fast.totalMatches(), context);
                assertTrue(fast.totalMatches() <= full.totalMatches(), context);
            }
        }
    }

    @Test
    void snippetsStayInsideTheirTextAndKeepCharactersWhole() {
        Fuzz fuzz = new Fuzz(12);
        QueryParser parser = new QueryParser(Analyzer.english());
        Snippets snippets = new Snippets(Analyzer.english());
        for (int round = 0; round < Fuzz.ROUNDS; round++) {
            String text = fuzz.glue(TEXT_PIECES, 1 + fuzz.nextInt(400));
            if (Fuzz.hasLoneSurrogate(text)) continue; // only text a page can really have: whole characters
            String typed = fuzz.glue(QUERY_PIECES, 8);
            Snippet snippet = snippets.snippet(text, parser.parse(typed));
            String shown = snippet.text();
            String context = "for " + escape(typed) + " in " + escape(text) + " gave " + escape(shown);
            assertFalse(Fuzz.hasLoneSurrogate(shown), "a character cut in half " + context);
            assertTrue(shown.length() <= Snippets.MAX_CHARS + 2, shown.length() + " characters " + context);
            int last = 0;
            for (Snippet.Highlight highlight : snippet.highlights()) {
                assertTrue(highlight.start() >= last && highlight.start() < highlight.end() && highlight.end() <= shown.length(),
                        "a mark out of order or outside the text " + context);
                assertFalse(Fuzz.hasLoneSurrogate(shown.substring(highlight.start(), highlight.end())), "a mark cuts a character " + context);
                last = highlight.end();
            }
        }
    }

    private static String escape(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < text.length() && i < 300; i++) {
            char c = text.charAt(i);
            if (c >= 0x20 && c < 0x7f && c != '"' && c != '\\') out.append(c);
            else out.append(String.format("\\u%04x", (int) c));
        }
        return out.append(text.length() > 300 ? "...\"" : "\"").toString();
    }
}
