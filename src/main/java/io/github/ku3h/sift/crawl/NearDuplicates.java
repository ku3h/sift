package io.github.ku3h.sift.crawl;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * The fingerprints of pages seen so far, and whether a new one is within {@link #MAX_DISTANCE} bits of any of them.
 *
 * <p>Comparing with every fingerprint would get slow, so each is filed four times, under each of its four 16-bit
 * blocks. Two fingerprints within three bits of each other differ in at most three blocks, so they agree on at least
 * one, and only fingerprints filed under one of the new one's blocks need comparing. Safe to share between threads.
 */
public final class NearDuplicates {
    /** Fingerprints at most this many bits apart are of near-duplicate pages. Manku and others found 3 works. */
    public static final int MAX_DISTANCE = 3;

    private final Map<Integer, long[]> buckets = new HashMap<>(); // the last slot of each holds its size
    private int size;

    /** Adds a fingerprint unless a near-duplicate of it was added before; says whether it was added. */
    public synchronized boolean add(long fingerprint) {
        for (int block = 0; block < 4; block++) {
            long[] bucket = buckets.get(key(block, fingerprint));
            if (bucket == null) continue;
            int count = (int) bucket[bucket.length - 1];
            for (int i = 0; i < count; i++) {
                if (SimHash.distance(fingerprint, bucket[i]) <= MAX_DISTANCE) return false;
            }
        }
        for (int block = 0; block < 4; block++) {
            int key = key(block, fingerprint);
            long[] bucket = buckets.get(key);
            if (bucket == null) bucket = new long[3];
            int count = (int) bucket[bucket.length - 1];
            if (count == bucket.length - 1) bucket = Arrays.copyOf(bucket, bucket.length * 2);
            bucket[count] = fingerprint;
            bucket[bucket.length - 1] = count + 1;
            buckets.put(key, bucket);
        }
        size++;
        return true;
    }

    /** How many fingerprints were added. */
    public synchronized int size() {
        return size;
    }

    private static int key(int block, long fingerprint) {
        return block << 16 | (int) (fingerprint >>> 16 * block & 0xFFFF);
    }
}
