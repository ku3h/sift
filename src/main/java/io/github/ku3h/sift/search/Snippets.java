package io.github.ku3h.sift.search;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.analysis.Token;
import io.github.ku3h.sift.analysis.Words;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Picks the passage of a page that shows best why it matched: the stretch of {@value #WORDS} words with the most of
 * the query's words in it (different words first, then repeats), roughly centred on them, with those words marked.
 * Words are matched as the index matches them, so "running" is marked for a search for "run".
 *
 * <p>Only the first {@value #SCANNED} characters of a page are searched for the passage, so a huge page can't slow a
 * search down. A page with none of the words in that part, such as one that matched on its title, starts at the top.
 */
public final class Snippets {
    /** The most words in a snippet. */
    public static final int WORDS = 30;
    /** How much of a page is searched for the passage, in characters. */
    public static final int SCANNED = 100_000;
    /** The most characters a snippet aims for, unless the words it must show take more. */
    static final int MAX_CHARS = 300;
    private static final int PUNCTUATION = 3; // brackets and stops kept at each end, at most

    private final Analyzer analyzer;

    /** Snippets for an index built with this analyzer. */
    public Snippets(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    /** The best passage of a page's text for a query. */
    public Snippet snippet(String text, Query query) {
        Set<String> terms = terms(query);
        String scanned = text.length() > SCANNED ? text.substring(0, SCANNED) : text;
        List<int[]> words = new ArrayList<>(); // where each word starts and ends, by position
        Words splitter = new Words(scanned);
        while (splitter.next()) words.add(new int[] {splitter.start(), splitter.end()});
        if (words.isEmpty()) return new Snippet("", List.of());
        List<Token> matches = new ArrayList<>();
        for (Token token : analyzer.tokens(scanned)) {
            if (terms.contains(token.term())) matches.add(token);
        }

        int first = 0; // the window's first and last word
        int last = Math.min(words.size(), WORDS) - 1;
        if (!matches.isEmpty()) {
            int[] best = bestRun(matches);
            int firstMatch = matches.get(best[0]).position();
            int lastMatch = matches.get(best[1]).position();
            first = Math.max(0, firstMatch - (WORDS - (lastMatch - firstMatch + 1)) / 2);
            first = Math.max(0, Math.min(first, words.size() - WORDS));
            last = Math.min(words.size(), first + WORDS) - 1;
            while (last > lastMatch && words.get(last)[1] - words.get(first)[0] > MAX_CHARS) last--;
            while (first < firstMatch && words.get(last)[1] - words.get(first)[0] > MAX_CHARS) first++;
        } else {
            while (last > 0 && words.get(last)[1] > MAX_CHARS) last--;
        }

        int from = words.get(first)[0];
        int to = words.get(last)[1];
        // Keep "(word" and "word." whole, but only a few marks of it: a page can have thousands of dots in a row.
        for (int i = 0; i < PUNCTUATION && from > 0 && isOpening(scanned.charAt(from - 1)); i++) from--;
        for (int i = 0; i < PUNCTUATION && to < scanned.length() && isClosing(scanned.charAt(to)); i++) to++;
        if (to - from > MAX_CHARS) {
            // One word longer than the whole budget, like a long address, or matches far apart: cut inside a word,
            // around as many marked words as fit, and never through the middle of a character.
            int[] marked = markedSpan(matches, from, to);
            if (marked != null) {
                int room = MAX_CHARS - Math.min(MAX_CHARS, marked[1] - marked[0]);
                from = Math.max(from, Math.min(marked[0] - room / 2, to - MAX_CHARS));
            }
            to = from + MAX_CHARS;
            if (Character.isLowSurrogate(scanned.charAt(from))) from++;
            if (to < scanned.length() && Character.isLowSurrogate(scanned.charAt(to))) to--;
        }
        StringBuilder shown = new StringBuilder();
        int shift = -from;
        if (from > 0) {
            shown.append('…');
            shift++;
        }
        for (int i = from; i < to; i++) {
            char c = scanned.charAt(i);
            shown.append(Character.isWhitespace(c) ? ' ' : c); // one for one, so offsets stay put
        }
        if (to < text.length()) shown.append('…');
        List<Snippet.Highlight> highlights = new ArrayList<>();
        for (Token match : matches) { // a word cut short keeps the part of its mark that's shown
            int start = Math.max(match.start(), from);
            int end = Math.min(match.end(), to);
            if (start < end) highlights.add(new Snippet.Highlight(start + shift, end + shift));
        }
        return new Snippet(shown.toString(), highlights);
    }

    /** Where the first match wholly inside {@code [from, to)} starts and the last one ends, or null if none is. */
    private static int[] markedSpan(List<Token> matches, int from, int to) {
        int[] span = null;
        for (Token match : matches) {
            if (match.start() < from || match.end() > to) continue;
            if (span == null) span = new int[] {match.start(), match.end()};
            else span[1] = Math.max(span[1], match.end());
        }
        return span;
    }

    /**
     * The run of matches, first and last index, that fits in {@value #WORDS} words with the most different terms,
     * then the most matches, earliest first.
     */
    private static int[] bestRun(List<Token> matches) {
        Map<String, Integer> counts = new HashMap<>();
        int[] best = {0, 0};
        int bestDistinct = 0;
        int bestCount = 0;
        int end = 0; // one past the run's last match
        for (int start = 0; start < matches.size(); start++) {
            while (end < matches.size() && matches.get(end).position() < matches.get(start).position() + WORDS) {
                counts.merge(matches.get(end).term(), 1, Integer::sum);
                end++;
            }
            int distinct = counts.size();
            int count = end - start;
            if (distinct > bestDistinct || (distinct == bestDistinct && count > bestCount)) {
                best = new int[] {start, end - 1};
                bestDistinct = distinct;
                bestCount = count;
            }
            counts.merge(matches.get(start).term(), -1, (a, b) -> a + b == 0 ? null : a + b);
        }
        return best;
    }

    private static boolean isOpening(char c) {
        return "([{\"'“‘".indexOf(c) >= 0;
    }

    private static boolean isClosing(char c) {
        return ".,;:!?)]}\"'”’".indexOf(c) >= 0;
    }

    /** The terms a query looks for: its words and the words of its phrases, less the ones it leaves out. */
    public static Set<String> terms(Query query) {
        Set<String> terms = new HashSet<>();
        collect(query, terms);
        return terms;
    }

    private static void collect(Query query, Set<String> terms) {
        switch (query) {
            case Query.Term term -> terms.add(term.term());
            case Query.Phrase phrase -> terms.addAll(phrase.terms());
            case Query.Any any -> any.parts().forEach(part -> collect(part, terms));
            case Query.All all -> all.must().forEach(part -> collect(part, terms));
        }
    }
}
