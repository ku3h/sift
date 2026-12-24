package io.github.ku3h.sift.index;

/** A term's postings across several segments, one after another, with each segment's documents renumbered. */
final class MultiPostings implements Postings {
    private final Postings[] parts;
    private final int[] starts; // the number each part's document 0 becomes
    private int current;
    private int doc = -1;

    MultiPostings(Postings[] parts, int[] starts) {
        this.parts = parts;
        this.starts = starts;
    }

    @Override
    public int doc() {
        return doc;
    }

    @Override
    public int nextDoc() {
        while (current < parts.length) {
            int found = parts[current].nextDoc();
            if (found != NO_MORE_DOCS) return doc = starts[current] + found;
            current++;
        }
        return doc = NO_MORE_DOCS;
    }

    @Override
    public int advance(int target) {
        if (doc >= target) return doc;
        while (current < parts.length) {
            if (current + 1 < parts.length && starts[current + 1] <= target) {
                current++; // the target is past this segment
                continue;
            }
            int found = parts[current].advance(Math.max(0, target - starts[current]));
            if (found != NO_MORE_DOCS) return doc = starts[current] + found;
            current++;
        }
        return doc = NO_MORE_DOCS;
    }

    @Override
    public int freq() {
        return parts[current].freq();
    }

    @Override
    public int position(int i) {
        return parts[current].position(i);
    }

    @Override
    public long cost() {
        long cost = 0;
        for (Postings part : parts) cost += part.cost();
        return cost;
    }
}
