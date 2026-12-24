package io.github.ku3h.sift.index;

import java.util.Arrays;
import java.util.Objects;

/** One bit per document of a segment, all clear to start with. A set bit marks a deleted document. */
final class DocBits {
    private final int size;
    private final long[] words;

    DocBits(int size) {
        this(size, new long[wordsFor(size)]);
    }

    DocBits(int size, long[] words) {
        if (words.length != wordsFor(size)) throw new IllegalArgumentException(words.length + " words can't hold " + size + " bits");
        this.size = size;
        this.words = words;
    }

    static int wordsFor(int size) {
        return (size + 63) >>> 6;
    }

    int size() {
        return size;
    }

    boolean get(int i) {
        return (words[Objects.checkIndex(i, size) >>> 6] & 1L << i) != 0;
    }

    void set(int i) {
        words[Objects.checkIndex(i, size) >>> 6] |= 1L << i;
    }

    /** How many bits are set. */
    int count() {
        int count = 0;
        for (long word : words) count += Long.bitCount(word);
        return count;
    }

    DocBits copy() {
        return new DocBits(size, words.clone());
    }

    /** The bits as 64-bit words, lowest document first. A copy. */
    long[] words() {
        return Arrays.copyOf(words, words.length);
    }
}
