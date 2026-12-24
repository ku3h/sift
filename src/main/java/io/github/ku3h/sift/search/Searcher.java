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
 * <p>Most queries walk every matching document and score each one, keeping the best few in a small heap. An OR
 * query at the top, such as any of several words, runs with WAND instead (Broder et al., 2003): each part of the
 * query knows the most it could ever add to a score, and a document whose parts can't add up past the worst of the
 * current top results is skipped without being scored, the parts jumping past it on their skip lists. The results
 * are exactly what scoring everything would give. Until {@value #EXACT_COUNT} matches have been counted nothing is
 * skipped, so smaller counts stay exact, as in Lucene.
 *
 * <p>Equal scores go to the lower document number, so results never change order between runs.
 */
public final class Searcher {
    /** How many matches are counted, every one of them, before WAND may start skipping. */
    public static final int EXACT_COUNT = 1000;

    private static final Field[] FIELDS = Field.values();
    private static final Comparator<Hit> BEST_FIRST =
            Comparator.comparingDouble(Hit::score).reversed().thenComparingInt(Hit::doc);

    private final IndexReader index;
    private final Ranking ranking;
    private final int exactCount;

    public Searcher(IndexReader index, Bm25 bm25) {
        this(index, bm25, EXACT_COUNT);
    }

    /** A searcher that counts {@code exactCount} matches before WAND may skip: tests make it skip from the start. */
    Searcher(IndexReader index, Bm25 bm25, int exactCount) {
        if (exactCount < 0) throw new IllegalArgumentException("exactCount must be 0 or more");
        this.index = index;
        this.ranking = new Ranking(index, bm25);
        this.exactCount = exactCount;
    }

    /** The best documents for the query, at most {@code limit} of them, best first. */
    public Results search(Query query, int limit) {
        checkLimit(limit);
        Scorer scorer = scorer(query);
        if (limit > 0 && scorer instanceof OrScorer or) return wand(or.parts(), limit);
        return scoreEverything(scorer, limit);
    }

    /** The same as {@link #search}, but scoring every matching document: slower, and what WAND is checked against. */
    public Results searchExhaustively(Query query, int limit) {
        checkLimit(limit);
        return scoreEverything(scorer(query), limit);
    }

    private static void checkLimit(int limit) {
        if (limit < 0) throw new IllegalArgumentException("limit must be 0 or more, not " + limit);
    }

    private static Results scoreEverything(Scorer scorer, int limit) {
        PriorityQueue<Hit> best = new PriorityQueue<>(Math.max(1, limit), BEST_FIRST.reversed());
        int total = 0;
        for (int doc = scorer.nextDoc(); doc != DocIterator.NO_MORE_DOCS; doc = scorer.nextDoc()) {
            total++;
            if (limit > 0) offer(best, limit, doc, scorer.score());
        }
        return new Results(total, true, bestFirst(best));
    }

    /**
     * WAND over the parts of an OR query. The parts are kept in order of the document each is on. Adding up their
     * best possible scores in that order, the pivot is the first part where the sum passes the worst score in the
     * top results: no document before the pivot's can get there, so the parts behind it jump straight to it. When
     * every part up to the pivot is on the same document, that document is scored, adding the parts up in the query's
     * order, as {@link OrScorer} does, so the scores come out identical to the bit.
     */
    private Results wand(Scorer[] parts, int limit) {
        int n = parts.length;
        double[] bound = new double[n];
        int[] order = new int[n];
        for (int i = 0; i < n; i++) {
            double max = parts[i].maxScore();
            bound[i] = max >= 0 && max < Double.POSITIVE_INFINITY ? max : Double.POSITIVE_INFINITY; // never skip on NaN
            order[i] = i;
            parts[i].nextDoc();
        }
        PriorityQueue<Hit> best = new PriorityQueue<>(limit, BEST_FIRST.reversed());
        int scored = 0;
        boolean skipped = false;
        while (true) {
            sortByDoc(parts, order);
            double threshold = scored < exactCount || best.size() < limit ? Double.NEGATIVE_INFINITY : best.peek().score();
            int pivot = -1;
            double reach = 0;
            for (int k = 0; k < n && parts[order[k]].doc() != DocIterator.NO_MORE_DOCS; k++) {
                reach += bound[order[k]];
                if (reach > threshold) { // a tie would lose to the earlier document already in the top results
                    pivot = k;
                    break;
                }
            }
            if (pivot < 0) {
                skipped |= parts[order[0]].doc() != DocIterator.NO_MORE_DOCS; // nothing left can reach the top
                break;
            }
            int doc = parts[order[pivot]].doc();
            if (parts[order[0]].doc() == doc) {
                scored++;
                double score = 0;
                for (Scorer part : parts) {
                    if (part.doc() == doc) score += part.score();
                }
                offer(best, limit, doc, score);
                for (Scorer part : parts) {
                    if (part.doc() == doc) part.nextDoc();
                }
            } else {
                skipped = true;
                for (int k = 0; k < pivot; k++) parts[order[k]].advance(doc);
            }
        }
        return new Results(scored, !skipped, bestFirst(best));
    }

    /** Insertion sort by current document: the order barely changes from one step to the next. */
    private static void sortByDoc(Scorer[] parts, int[] order) {
        for (int i = 1; i < order.length; i++) {
            int part = order[i];
            int doc = parts[part].doc();
            int j = i - 1;
            while (j >= 0 && parts[order[j]].doc() > doc) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = part;
        }
    }

    private static void offer(PriorityQueue<Hit> best, int limit, int doc, double score) {
        if (best.size() < limit) {
            best.add(new Hit(doc, score));
        } else if (score > best.peek().score()) { // a tie keeps the earlier document
            best.poll();
            best.add(new Hit(doc, score));
        }
    }

    private static List<Hit> bestFirst(PriorityQueue<Hit> best) {
        List<Hit> hits = new ArrayList<>(best);
        hits.sort(BEST_FIRST);
        return hits;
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
