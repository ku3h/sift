package io.github.ku3h.sift.crawl;

import java.util.Arrays;

/**
 * Fingerprints of text that stay close when the text does: Charikar's SimHash, as Manku, Jain and Das Sarma used it
 * to find near-duplicate pages at Google ("Detecting Near-Duplicates for Web Crawling", WWW 2007).
 *
 * <p>The text is split into words, lowercased, and every run of three words is hashed to 64 bits. A bit of the
 * fingerprint is set when more of the hashes have it set than not. Editing a few words changes only a few of the
 * hashes, so few bits flip, if any, while unrelated texts differ in about half their bits.
 */
public final class SimHash {
    private static final long GOLDEN = 0x9E3779B97F4A7C15L;

    private SimHash() {
    }

    /** The fingerprint of a text; 0 for a text without words. */
    public static long of(String text) {
        long[] words = wordHashes(text);
        int n = words.length;
        if (n == 0) return 0;
        int[] votes = new int[64];
        int shingles = Math.max(1, n - 2);
        for (int i = 0; i < shingles; i++) {
            long hash = words[i];
            for (int j = i + 1; j < Math.min(n, i + 3); j++) hash = mix(hash * GOLDEN + words[j]);
            for (int bit = 0; bit < 64; bit++) votes[bit] += (hash >>> bit & 1) == 1 ? 1 : -1;
        }
        long fingerprint = 0;
        for (int bit = 0; bit < 64; bit++) {
            if (votes[bit] > 0) fingerprint |= 1L << bit;
        }
        return fingerprint;
    }

    /** How many bits two fingerprints differ in. */
    public static int distance(long a, long b) {
        return Long.bitCount(a ^ b);
    }

    /** A hash of each word: runs of letters and digits, in lower case. */
    private static long[] wordHashes(String text) {
        long[] hashes = new long[16];
        int count = 0;
        long hash = 0;
        boolean inWord = false;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp)) {
                if (!inWord) hash = 0xcbf29ce484222325L; // FNV-1a's starting value
                hash = (hash ^ Character.toLowerCase(cp)) * 0x100000001b3L;
                inWord = true;
            } else if (inWord) {
                if (count == hashes.length) hashes = Arrays.copyOf(hashes, count * 2);
                hashes[count++] = mix(hash);
                inWord = false;
            }
        }
        if (inWord) {
            if (count == hashes.length) hashes = Arrays.copyOf(hashes, count + 1);
            hashes[count++] = mix(hash);
        }
        return Arrays.copyOf(hashes, count);
    }

    /** MurmurHash3's finalizer: every input bit affects every output bit. */
    private static long mix(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return k;
    }
}
