package io.github.ku3h.sift.analysis;

/**
 * One term from analyzed text: the term itself, the position of the word it came from (counting every word,
 * stopwords included), and where that word sits in the original text, from {@code start} up to {@code end}.
 */
public record Token(String term, int position, int start, int end) {
}
