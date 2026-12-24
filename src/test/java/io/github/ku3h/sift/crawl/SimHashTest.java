package io.github.ku3h.sift.crawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SimHashTest {
    private static String words(Random random, int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) text.append("word").append(random.nextInt(3000)).append(' ');
        return text.toString();
    }

    @Test
    void sameWordsSameFingerprint() {
        assertEquals(SimHash.of("hello world foo bar"), SimHash.of("Hello, World!  foo -- BAR."));
        assertEquals(0, SimHash.of(""));
        assertEquals(0, SimHash.of(" ,.;!? "));
        assertNotEquals(0, SimHash.of("one"));
        assertNotEquals(SimHash.of("one two"), SimHash.of("two one"), "word order counts");
        assertEquals(SimHash.of("café"), SimHash.of("CAFÉ"));
    }

    @Test
    void smallEditsFlipFewBitsAndOtherTextsFlipHalf() {
        Random random = new Random(42);
        String original = words(random, 2000);
        String[] tokens = original.split(" ");
        long fingerprint = SimHash.of(original);
        int within = 0;
        int total = 0;
        for (int trial = 0; trial < 100; trial++) {
            String[] edited = tokens.clone();
            edited[random.nextInt(edited.length)] = "changed" + trial;
            int distance = SimHash.distance(fingerprint, SimHash.of(String.join(" ", edited)));
            total += distance;
            if (distance <= NearDuplicates.MAX_DISTANCE) within++;
        }
        assertTrue(within >= 90, within + " of 100 one-word edits were near-duplicates");
        assertTrue(total / 100.0 < 2, "one-word edits flipped " + total / 100.0 + " bits on average");

        int closest = 64;
        long unrelatedTotal = 0;
        for (int trial = 0; trial < 100; trial++) {
            int distance = SimHash.distance(fingerprint, SimHash.of(words(random, 2000)));
            closest = Math.min(closest, distance);
            unrelatedTotal += distance;
        }
        assertTrue(closest > 12, "an unrelated text came within " + closest + " bits");
        double average = unrelatedTotal / 100.0;
        assertTrue(average > 28 && average < 36, "unrelated texts were " + average + " bits apart on average");
    }

    @Test
    void findsFingerprintsWithinThreeBits() {
        NearDuplicates seen = new NearDuplicates();
        long fingerprint = 0x0123456789ABCDEFL;
        assertTrue(seen.add(fingerprint));
        assertFalse(seen.add(fingerprint));
        assertFalse(seen.add(fingerprint ^ 0b111), "three bits apart, in one block");
        assertFalse(seen.add(fingerprint ^ (1L | 1L << 20 | 1L << 40)), "three bits apart, in three blocks");
        long four = fingerprint ^ (1L | 1L << 20 | 1L << 40 | 1L << 60);
        assertTrue(seen.add(four), "four bits apart, one in every block");
        assertFalse(seen.add(four ^ 1L << 30));
        assertEquals(2, seen.size());
    }

    @Test
    void agreesWithComparingEveryPair() {
        Random random = new Random(7);
        NearDuplicates seen = new NearDuplicates();
        List<Long> added = new ArrayList<>();
        for (int i = 0; i < 4000; i++) {
            long fingerprint = random.nextLong();
            if (!added.isEmpty() && random.nextBoolean()) { // a variant of one already seen, 0 to 5 bits away
                fingerprint = added.get(random.nextInt(added.size()));
                for (int flips = random.nextInt(6); flips > 0; flips--) fingerprint ^= 1L << random.nextInt(64);
            }
            long candidate = fingerprint;
            boolean expected = added.stream().noneMatch(other -> SimHash.distance(candidate, other) <= 3);
            assertEquals(expected, seen.add(fingerprint), "fingerprint " + i);
            if (expected) added.add(fingerprint);
        }
        assertEquals(added.size(), seen.size());
    }
}
