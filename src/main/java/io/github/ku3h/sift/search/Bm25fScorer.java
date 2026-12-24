package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.Field;
import io.github.ku3h.sift.index.Postings;
import java.util.List;

/**
 * Scores one search term with BM25F across the fields it's searched in. The term's postings in each field are
 * walked side by side, so a document matches if any of those fields holds the term.
 */
final class Bm25fScorer implements Scorer {
    private final Field[] fields;
    private final Postings[] postings;
    private final double idf;
    private final Ranking ranking;
    private int doc = -1;

    Bm25fScorer(List<Field> fields, List<Postings> postings, double idf, Ranking ranking) {
        this.fields = fields.toArray(Field[]::new);
        this.postings = postings.toArray(Postings[]::new);
        this.idf = idf;
        this.ranking = ranking;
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
        for (Postings field : postings) next = Math.min(next, field.advance(target));
        return doc = next;
    }

    @Override
    public double score() {
        double freq = 0;
        for (int i = 0; i < postings.length; i++) {
            if (postings[i].doc() == doc) freq += ranking.weightedFreq(doc, fields[i], postings[i].freq());
        }
        return ranking.score(idf, freq);
    }

    @Override
    public double maxScore() {
        return ranking.maxScore(idf);
    }

    @Override
    public long cost() {
        long cost = 0;
        for (Postings field : postings) cost += field.cost();
        return cost;
    }
}
