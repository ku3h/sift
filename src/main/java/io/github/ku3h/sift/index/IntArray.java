package io.github.ku3h.sift.index;

import java.util.Arrays;
import java.util.Objects;

/** A list of ints that grows as needed, without boxing each one. */
final class IntArray {
    private int[] values;
    private int size;

    IntArray(int capacity) {
        values = new int[Math.max(1, capacity)];
    }

    void add(int value) {
        if (size == values.length) values = Arrays.copyOf(values, size * 2);
        values[size++] = value;
    }

    int get(int i) {
        return values[Objects.checkIndex(i, size)];
    }

    void set(int i, int value) {
        values[Objects.checkIndex(i, size)] = value;
    }

    int size() {
        return size;
    }

    /** Empties the list, keeping its memory. */
    void clear() {
        size = 0;
    }
}
