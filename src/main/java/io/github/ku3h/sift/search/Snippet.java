package io.github.ku3h.sift.search;

import java.util.List;

/**
 * A short passage of a page, with the query's words marked.
 *
 * @param text       the passage, with "…" at an end where it was cut from a longer text
 * @param highlights where the query's words are in {@code text}, in order, never overlapping
 */
public record Snippet(String text, List<Highlight> highlights) {
    public Snippet {
        highlights = List.copyOf(highlights);
    }

    /** One marked word: the characters of the snippet's text from {@code start} up to {@code end}. */
    public record Highlight(int start, int end) {
    }
}
