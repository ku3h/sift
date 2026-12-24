package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.Postings;
import java.util.Arrays;
import java.util.Objects;

/**
 * Where a phrase occurs in one field, walked like the postings of a single term: the documents that hold the
 * phrase, how many times each, and where each occurrence starts.
 *
 * <p>It first finds documents that hold every term, jumping ahead the way an AND does. In each one it takes the
 * term that occurs least often there, and for each of that term's positions checks whether every other term sits
 * at its offset from the same start.
 */
final class PhrasePostings implements Postings {
    private final Postings[] terms;
    private final int[] offsets;
    private int doc = -1;
    private int[] starts = new int[4];
    private int freq;

    PhrasePostings(Postings[] terms, int[] offsets) {
        if (terms.length == 0 || terms.length != offsets.length) {
            throw new IllegalArgumentException("a phrase needs at least one term, and one offset per term");
        }
        this.terms = terms.clone();
        this.offsets = offsets.clone();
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
        while (true) {
            candidate = everyTermFrom(candidate);
            if (candidate == NO_MORE_DOCS || findOccurrences()) return doc = candidate;
            candidate++;
        }
    }

    /** The first document at or after the target that holds every term. */
    private int everyTermFrom(int target) {
        int candidate = target;
        search:
        while (true) {
            for (Postings term : terms) {
                int landed = term.advance(candidate);
                if (landed == NO_MORE_DOCS) return NO_MORE_DOCS;
                if (landed > candidate) {
                    candidate = landed;
                    continue search;
                }
            }
            return candidate;
        }
    }

    /** Collects where the phrase starts in the current document. False if it doesn't occur there. */
    private boolean findOccurrences() {
        int rarest = 0;
        for (int i = 1; i < terms.length; i++) {
            if (terms[i].freq() < terms[rarest].freq()) rarest = i;
        }
        freq = 0;
        Postings anchor = terms[rarest];
        for (int k = 0; k < anchor.freq(); k++) {
            int start = anchor.position(k) - offsets[rarest];
            if (start >= 0 && everyTermAt(start, rarest)) {
                if (freq == starts.length) starts = Arrays.copyOf(starts, freq * 2);
                starts[freq++] = start;
            }
        }
        return freq > 0;
    }

    private boolean everyTermAt(int start, int skip) {
        for (int i = 0; i < terms.length; i++) {
            if (i != skip && !hasPosition(terms[i], start + offsets[i])) return false;
        }
        return true;
    }

    private static boolean hasPosition(Postings term, int position) {
        int low = 0;
        int high = term.freq() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int at = term.position(mid);
            if (at < position) low = mid + 1;
            else if (at > position) high = mid - 1;
            else return true;
        }
        return false;
    }

    @Override
    public int freq() {
        return freq;
    }

    @Override
    public int position(int i) {
        return starts[Objects.checkIndex(i, freq)];
    }

    @Override
    public long cost() {
        long cost = Long.MAX_VALUE;
        for (Postings term : terms) cost = Math.min(cost, term.cost());
        return cost;
    }
}
