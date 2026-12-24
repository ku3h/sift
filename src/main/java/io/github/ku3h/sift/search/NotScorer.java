package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.DocIterator;

/** Matches what one scorer matches, minus the documents another iterator holds. Scores come from the first. */
final class NotScorer implements Scorer {
    private final Scorer include;
    private final DocIterator exclude;
    private int doc = -1;

    NotScorer(Scorer include, DocIterator exclude) {
        this.include = include;
        this.exclude = exclude;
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
        int next = include.advance(target);
        while (next != NO_MORE_DOCS && exclude.advance(next) == next) next = include.nextDoc();
        return doc = next;
    }

    @Override
    public double score() {
        return include.score();
    }

    @Override
    public double maxScore() {
        return include.maxScore();
    }

    @Override
    public long cost() {
        return include.cost();
    }
}
