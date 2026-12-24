package io.github.ku3h.sift.search;

import java.util.List;

/** Matches documents that any part matches. A document's score is the sum of the parts that match it. */
final class OrScorer implements Scorer {
    private final Scorer[] parts;
    private int doc = -1;

    OrScorer(List<Scorer> parts) {
        this.parts = parts.toArray(Scorer[]::new);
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
        int next = NO_MORE_DOCS;
        for (Scorer part : parts) next = Math.min(next, part.advance(target));
        return doc = next;
    }

    @Override
    public double score() {
        double sum = 0;
        for (Scorer part : parts) {
            if (part.doc() == doc) sum += part.score();
        }
        return sum;
    }

    @Override
    public double maxScore() {
        double sum = 0;
        for (Scorer part : parts) sum += part.maxScore();
        return sum;
    }

    /** The parts, in the order the query gave them. */
    Scorer[] parts() {
        return parts.clone();
    }

    @Override
    public long cost() {
        long cost = 0;
        for (Scorer part : parts) cost += part.cost();
        return cost;
    }
}
