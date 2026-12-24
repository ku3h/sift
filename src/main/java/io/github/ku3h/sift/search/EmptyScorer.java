package io.github.ku3h.sift.search;

/** Matches nothing: for a term no document holds. */
final class EmptyScorer implements Scorer {
    private int doc = -1;

    @Override
    public int doc() {
        return doc;
    }

    @Override
    public int nextDoc() {
        return doc = NO_MORE_DOCS;
    }

    @Override
    public int advance(int target) {
        return doc = NO_MORE_DOCS;
    }

    @Override
    public long cost() {
        return 0;
    }

    @Override
    public double maxScore() {
        return 0;
    }

    @Override
    public double score() {
        throw new IllegalStateException("an empty scorer has no documents");
    }
}
