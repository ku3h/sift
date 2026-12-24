package io.github.ku3h.sift.index;

import io.github.ku3h.sift.analysis.Analyzer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An index held in memory. Documents go in one at a time and can be searched right away.
 *
 * <p>Each field gets an inverted index: every term points to the documents that contain it, in order, with the
 * positions where it occurs. The index also keeps each field's length in every document, how many documents
 * contain each term, and the documents themselves. An index writer gathers new documents in one, then writes it
 * to disk as a segment.
 *
 * <p>Not safe to use from several threads at once.
 */
public final class MemoryIndex implements IndexReader {
    private static final Field[] FIELDS = Field.values();

    private final Analyzer analyzer;
    private final List<Document> documents = new ArrayList<>();
    private final List<Map<String, PostingList>> fieldTerms = new ArrayList<>(FIELDS.length);
    private final List<IntArray> fieldLengths = new ArrayList<>(FIELDS.length);
    private final long[] totalLengths = new long[FIELDS.length];
    private final int[] docsWithField = new int[FIELDS.length];
    private final Map<String, Counter> docFreqs = new HashMap<>();
    private long tokenCount;

    public MemoryIndex(Analyzer analyzer) {
        this.analyzer = analyzer;
        for (int i = 0; i < FIELDS.length; i++) {
            fieldTerms.add(new HashMap<>());
            fieldLengths.add(new IntArray(64));
        }
    }

    /** Adds a document and returns its number. */
    public int add(Document document) {
        int doc = documents.size();
        Set<String> distinct = new HashSet<>();
        for (Field field : FIELDS) {
            Map<String, PostingList> terms = fieldTerms.get(field.ordinal());
            Counter length = new Counter();
            analyzer.analyze(document.text(field), (term, position, start, end) -> {
                terms.computeIfAbsent(term, t -> new PostingList()).add(doc, position);
                distinct.add(term);
                length.value++;
            });
            fieldLengths.get(field.ordinal()).add(length.value);
            totalLengths[field.ordinal()] += length.value;
            tokenCount += length.value;
            if (length.value > 0) docsWithField[field.ordinal()]++;
        }
        for (String term : distinct) {
            docFreqs.computeIfAbsent(term, t -> new Counter()).value++;
        }
        documents.add(document);
        return doc;
    }

    /** How many terms have gone in, across all documents and fields: a measure of the memory the index uses. */
    long tokenCount() {
        return tokenCount;
    }

    /** The terms a field holds, in no particular order. */
    Set<String> terms(Field field) {
        return Collections.unmodifiableSet(fieldTerms.get(field.ordinal()).keySet());
    }

    /** How many different terms a field holds. */
    public int termCount(Field field) {
        return fieldTerms.get(field.ordinal()).size();
    }

    @Override
    public int docCount() {
        return documents.size();
    }

    @Override
    public long totalLength(Field field) {
        return totalLengths[field.ordinal()];
    }

    @Override
    public int docsWithField(Field field) {
        return docsWithField[field.ordinal()];
    }

    @Override
    public int length(int doc, Field field) {
        return fieldLengths.get(field.ordinal()).get(doc);
    }

    @Override
    public int docFreq(String term) {
        Counter count = docFreqs.get(term);
        return count == null ? 0 : count.value;
    }

    @Override
    public Postings postings(Field field, String term) {
        PostingList list = fieldTerms.get(field.ordinal()).get(term);
        return list == null ? null : list.cursor();
    }

    @Override
    public Document document(int doc) {
        return documents.get(doc);
    }

    private static final class Counter {
        int value;
    }
}
