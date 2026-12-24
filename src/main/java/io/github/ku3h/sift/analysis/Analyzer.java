package io.github.ku3h.sift.analysis;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Turns text into the terms that are indexed and searched for.
 *
 * <p>The text is split into {@link Words}, each word is {@link Folding folded} to lowercase without accents,
 * stopwords are dropped, and what's left is cut down to its {@link PorterStemmer stem}. Pages and queries go
 * through the same analyzer, so a search for "Connected" finds a page that says "connecting".
 *
 * <p>Every word gets a position, stopwords and over-long words included, so the gaps they leave stay visible: in
 * "the cat and the hat", "cat" is at 1 and "hat" at 4. Phrase searches rely on that. Only words made of the
 * letters a to z are stemmed, since Porter's rules are for English: "1990s" and "mp3" stay as they are.
 *
 * <p>An analyzer never changes once made, so any number of threads can share one.
 */
public final class Analyzer {
    /** Very common words that say almost nothing about what a page is about. */
    public static final Set<String> ENGLISH_STOPWORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "in", "is",
            "it", "of", "on", "or", "that", "the", "this", "to", "was", "were", "with");

    /** Receives each term as it's found. */
    @FunctionalInterface
    public interface Sink {
        void term(String term, int position, int start, int end);
    }

    private final Set<String> stopwords;
    private final boolean stemming;

    /**
     * @param stopwords words to leave out, written folded (lowercase, no accents)
     * @param stemming  whether to cut terms down to their stems
     */
    public Analyzer(Set<String> stopwords, boolean stemming) {
        this.stopwords = Set.copyOf(stopwords);
        this.stemming = stemming;
    }

    /** Sift's standard analyzer: English stopwords dropped, stemming on. */
    public static Analyzer english() {
        return new Analyzer(ENGLISH_STOPWORDS, true);
    }

    /** Analyzes the text and hands each term to the sink, in order. */
    public void analyze(CharSequence text, Sink sink) {
        Words words = new Words(text);
        int position = 0;
        while (words.next()) {
            int at = position++;
            if (words.tooLong()) continue;
            String term = Folding.fold(words.word());
            if (term.isEmpty() || stopwords.contains(term)) continue;
            if (stemming && isPlainLetters(term)) term = PorterStemmer.stem(term);
            sink.term(term, at, words.start(), words.end());
        }
    }

    /** The text's terms, with their positions and offsets. */
    public List<Token> tokens(CharSequence text) {
        List<Token> tokens = new ArrayList<>();
        analyze(text, (term, position, start, end) -> tokens.add(new Token(term, position, start, end)));
        return tokens;
    }

    /** Just the text's terms, in order. */
    public List<String> terms(CharSequence text) {
        List<String> terms = new ArrayList<>();
        analyze(text, (term, position, start, end) -> terms.add(term));
        return terms;
    }

    private static boolean isPlainLetters(String term) {
        for (int i = 0; i < term.length(); i++) {
            char c = term.charAt(i);
            if (c < 'a' || c > 'z') return false;
        }
        return true;
    }
}
