package io.github.ku3h.sift.search;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.analysis.Token;
import io.github.ku3h.sift.index.Field;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Turns what someone types into a search box into a {@link Query}.
 *
 * <ul>
 *   <li>Every word is required, as in a web search engine: {@code java search} finds pages with both.
 *   <li>{@code OR}, in capitals, between two words accepts either: {@code java OR kotlin}. It binds tighter than
 *       the words around it, so {@code java OR kotlin tutorial} needs a tutorial in either language.
 *   <li>A minus in front leaves a word or phrase out: {@code java -coffee}.
 *   <li>Quotes find an exact phrase: {@code "search engine"}.
 *   <li>{@code title:} or {@code body:} in front of a word or phrase looks in that field only.
 * </ul>
 *
 * <p>Words go through the same analyzer as the pages. A word that's only a stopword drops out, and a word the
 * analyzer splits into several, like "state-of-the-art" or "3.14", becomes a phrase. A missing closing quote runs
 * to the end. Nothing typed is ever an error: at worst the query matches nothing.
 */
public final class QueryParser {
    private final Analyzer analyzer;

    public QueryParser(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    /** Parses a search box query. */
    public Query parse(String text) {
        List<Query> must = new ArrayList<>();
        List<Query> mustNot = new ArrayList<>();
        boolean lastWasRequired = false; // whether an OR right now would have a word on its left
        boolean orPending = false;
        int n = text.length();
        int i = 0;
        while (i < n) {
            if (isSpace(text.charAt(i))) {
                i++;
                continue;
            }
            if (isOr(text, i)) {
                orPending = lastWasRequired;
                i += 2;
                continue;
            }

            boolean excluded = text.charAt(i) == '-' && i + 1 < n && !isSpace(text.charAt(i + 1));
            if (excluded) i++;
            Field field = fieldAt(text, i);
            if (field != null) i += field.name().length() + 1;

            String words;
            if (i < n && text.charAt(i) == '"') {
                int close = text.indexOf('"', i + 1);
                if (close < 0) close = n;
                words = text.substring(i + 1, close);
                i = Math.min(n, close + 1);
            } else {
                int end = i;
                while (end < n && !isSpace(text.charAt(end)) && text.charAt(end) != '"') end++;
                words = text.substring(i, end);
                i = end;
            }

            Query clause = clause(field, words);
            if (clause == null) continue; // only stopwords or punctuation
            if (excluded) {
                mustNot.add(clause);
                lastWasRequired = false;
                orPending = false;
            } else if (orPending) {
                Query left = must.removeLast();
                List<Query> either = new ArrayList<>(left instanceof Query.Any any ? any.parts() : List.of(left));
                either.add(clause);
                must.add(new Query.Any(either));
                orPending = false;
            } else {
                must.add(clause);
                lastWasRequired = true;
            }
        }
        if (mustNot.isEmpty() && must.size() == 1) return must.getFirst();
        return new Query.All(must, mustNot);
    }

    /**
     * Every different term of the text, any of which may match, ranked by how many match and how well. Ranking
     * experiments run their sentence-long queries this way, since requiring every word of a sentence would match
     * almost nothing.
     */
    public Query anyWords(String text) {
        Set<String> terms = new LinkedHashSet<>(analyzer.terms(text));
        if (terms.size() == 1) return new Query.Term(null, terms.iterator().next());
        return new Query.Any(terms.stream().<Query>map(term -> new Query.Term(null, term)).toList());
    }

    /** A word becomes a term, several words a phrase, and nothing searchable null. */
    private Query clause(Field field, String words) {
        List<Token> tokens = analyzer.tokens(words);
        if (tokens.isEmpty()) return null;
        if (tokens.size() == 1) return new Query.Term(field, tokens.getFirst().term());
        int first = tokens.getFirst().position();
        return new Query.Phrase(field,
                tokens.stream().map(Token::term).toList(),
                tokens.stream().map(token -> token.position() - first).toList());
    }

    /** Whitespace, including the non-breaking spaces that come along when text is copied from a web page. */
    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    private static boolean isOr(String text, int i) {
        return text.startsWith("OR", i) && (i + 2 == text.length() || isSpace(text.charAt(i + 2)));
    }

    /** The field named at i, as in "title:java", or null. A name with nothing after its colon doesn't count. */
    private static Field fieldAt(String text, int i) {
        for (Field field : Field.values()) {
            String prefix = field.name().toLowerCase(Locale.ROOT) + ":";
            int after = i + prefix.length();
            if (text.regionMatches(true, i, prefix, 0, prefix.length())
                    && after < text.length()
                    && !isSpace(text.charAt(after))) {
                return field;
            }
        }
        return null;
    }
}
