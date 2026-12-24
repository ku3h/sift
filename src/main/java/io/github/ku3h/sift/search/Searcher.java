package io.github.ku3h.sift.search;

import io.github.ku3h.sift.index.DocIterator;
import io.github.ku3h.sift.index.Field;
import io.github.ku3h.sift.index.IndexReader;
import io.github.ku3h.sift.index.Postings;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Runs queries against an index and returns the best-scoring documents.
 *
 * <p>It walks every matching document and scores each one, keeping the best few in a small heap. That's simple and
 * exact. WAND, which skips documents that can't reach the top results, comes later and will be checked against it.
 * Equal scores go to the lower document number, so results never change order between runs.
 */
public final class Searcher {
    private static final Field[] FIELDS = Field.values();
    private static final Comparator<Hit> BEST_FIRST =
            Comparator.comparingDouble(Hit::score).reversed().thenComparingInt(Hit::doc);

    private final IndexReader index;
    private final Ranking ranking;

    public Searcher(IndexReader index, Bm25 bm25) {
        this.index = index;
        this.ranking = new Ranking(index, bm25);
    }

    /** The best documents for the query, at most {@code limit} of them, best first. */
    public Results search(Query query, int limit) {
        if (limit < 0) throw new IllegalArgumentException("limit must be 0 or more, not " + limit);
        Scorer scorer = scorer(query);
        PriorityQueue<Hit> best = new PriorityQueue<>(Math.max(1, limit), BEST_FIRST.reversed());
        int total = 0;
        for (int doc = scorer.nextDoc(); doc != DocIterator.NO_MORE_DOCS; doc = scorer.nextDoc()) {
            total++;
            if (limit == 0) continue;
            double score = scorer.score();
            if (best.size() < limit) {
                best.add(new Hit(doc, score));
            } else if (score > best.peek().score()) { // a tie keeps the earlier document
                best.poll();
                best.add(new Hit(doc, score));
            }
        }
        List<Hit> hits = new ArrayList<>(best);
        hits.sort(BEST_FIRST);
        return new Results(total, hits);
    }

    private Scorer scorer(Query query) {
        return switch (query) {
            case Query.Term term -> termScorer(term.field(), term.term());
            case Query.Any any -> or(any.parts().stream().map(this::scorer).toList());
            case Query.Phrase phrase -> phraseScorer(phrase);
            case Query.All all -> all(all);
        };
    }

    /**
     * A phrase scores like a term whose count is how many times the phrase occurs, and whose rareness is the sum
     * of its terms' rareness (Lucene does the same, since counting the documents holding a phrase takes a search).
     */
    private Scorer phraseScorer(Query.Phrase phrase) {
        List<String> terms = phrase.terms();
        int[] offsets = phrase.offsets().stream().mapToInt(Integer::intValue).toArray();
        List<Field> fields = new ArrayList<>(FIELDS.length);
        List<Postings> occurrences = new ArrayList<>(FIELDS.length);
        for (Field field : FIELDS) {
            if (phrase.field() != null && field != phrase.field()) continue;
            Postings[] parts = new Postings[terms.size()];
            boolean everyTerm = true;
            for (int i = 0; i < parts.length && everyTerm; i++) {
                parts[i] = index.postings(field, terms.get(i));
                everyTerm = parts[i] != null;
            }
            if (everyTerm) {
                fields.add(field);
                occurrences.add(new PhrasePostings(parts, offsets));
            }
        }
        if (occurrences.isEmpty()) return new EmptyScorer();
        double idf = 0;
        for (String term : terms) idf += ranking.idf(term);
        return new Bm25fScorer(fields, occurrences, idf, ranking);
    }

    private Scorer all(Query.All all) {
        if (all.must().isEmpty()) return new EmptyScorer(); // exclusions alone match nothing
        Scorer matched = and(all.must().stream().map(this::scorer).toList());
        Scorer excluded = or(all.mustNot().stream().map(this::scorer).toList());
        if (matched instanceof EmptyScorer || excluded instanceof EmptyScorer) return matched;
        return new NotScorer(matched, excluded);
    }

    private static Scorer and(List<Scorer> parts) {
        if (parts.stream().anyMatch(part -> part instanceof EmptyScorer)) return new EmptyScorer();
        return parts.size() == 1 ? parts.getFirst() : new AndScorer(parts);
    }

    private Scorer termScorer(Field only, String term) {
        List<Field> fields = new ArrayList<>(FIELDS.length);
        List<Postings> postings = new ArrayList<>(FIELDS.length);
        for (Field field : FIELDS) {
            if (only != null && field != only) continue;
            Postings found = index.postings(field, term);
            if (found != null) {
                fields.add(field);
                postings.add(found);
            }
        }
        if (postings.isEmpty()) return new EmptyScorer();
        return new Bm25fScorer(fields, postings, ranking.idf(term), ranking);
    }

    private static Scorer or(List<Scorer> parts) {
        List<Scorer> live = parts.stream().filter(part -> !(part instanceof EmptyScorer)).toList();
        if (live.isEmpty()) return new EmptyScorer();
        return live.size() == 1 ? live.getFirst() : new OrScorer(live);
    }
}
