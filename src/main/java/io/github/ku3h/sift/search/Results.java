package io.github.ku3h.sift.search;

import java.util.List;

/**
 * The best hits of a search, best first, and how many documents matched.
 *
 * @param totalMatches how many documents match, or, when {@code exact} is false, how many were scored, which is
 *                     fewer than match
 * @param exact        whether {@code totalMatches} counts every match; it doesn't when the search skipped documents
 *                     that couldn't reach the top results
 * @param hits         the best documents, best first
 */
public record Results(int totalMatches, boolean exact, List<Hit> hits) {
    public Results {
        hits = List.copyOf(hits);
    }
}
