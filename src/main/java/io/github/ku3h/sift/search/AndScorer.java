package io.github.ku3h.sift.search;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Matches documents that every part matches, and scores them with the sum of the parts.
 *
 * <p>The parts take turns jumping ahead: each one moves to the current candidate document, and whenever one lands
 * past it, that landing spot becomes the new candidate. The rarest part goes first, so the common ones mostly
 * skip instead of walking.
 */
final class AndScorer implements Scorer {
    private final Scorer[] parts;
    private int doc = -1;

    AndScorer(List<Scorer> parts) {
        this.parts = parts.toArray(Scorer[]::new);
        Arrays.sort(this.parts, Comparator.comparingLong(Scorer::cost));
    }

    @Override
    public int doc() {
        return doc;
    }

    @Override
    public int nextDoc() {
        return doc == NO_MORE_DOCS ? doc : advance(doc + 1);
    }

    @Override
    public int advance(int target) {
        if (doc >= target) return doc;
        int candidate = target;
        search:
        while (true) {
            for (Scorer part : parts) {
                int landed = part.advance(candidate);
                if (landed == NO_MORE_DOCS) return doc = NO_MORE_DOCS;
                if (landed > candidate) {
                    candidate = landed;
                    continue search;
                }
            }
            return doc = candidate; // every part is on the candidate
        }
    }

    @Override
    public double score() {
        double sum = 0;
        for (Scorer part : parts) sum += part.score();
        return sum;
    }

    @Override
    public double maxScore() {
        double sum = 0;
        for (Scorer part : parts) sum += part.maxScore();
        return sum;
    }

    @Override
    public long cost() {
        return parts[0].cost(); // never more than its rarest part
    }
}
