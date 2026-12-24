package io.github.ku3h.sift.search;

import java.util.List;

/** The best hits of a search, best first, and how many documents matched in all. */
public record Results(int totalMatches, List<Hit> hits) {
    public Results {
        hits = List.copyOf(hits);
    }
}
