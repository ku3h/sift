package io.github.ku3h.sift.index;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** The index in memory as a source for a new segment. */
final class MemorySource implements SegmentSource {
    private final MemoryIndex index;

    MemorySource(MemoryIndex index) {
        this.index = index;
    }

    @Override
    public int maxDoc() {
        return index.docCount();
    }

    @Override
    public int length(int doc, Field field) {
        return index.length(doc, field);
    }

    @Override
    public Document document(int doc) {
        return index.document(doc);
    }

    @Override
    public TermCursor terms() {
        Set<String> all = new HashSet<>();
        for (Field field : Field.values()) all.addAll(index.terms(field));
        String[] terms = all.toArray(String[]::new);
        byte[][] keys = new byte[terms.length][];
        Integer[] order = new Integer[terms.length];
        for (int i = 0; i < terms.length; i++) {
            keys[i] = terms[i].getBytes(UTF_8);
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Arrays.compareUnsigned(keys[a], keys[b]));
        return new TermCursor() {
            private int next;
            private int current = -1;

            @Override
            public boolean next() {
                if (next == order.length) return false;
                current = order[next++];
                return true;
            }

            @Override
            public byte[] term() {
                return keys[current];
            }

            @Override
            public Postings postings(Field field) {
                return index.postings(field, terms[current]);
            }
        };
    }
}
