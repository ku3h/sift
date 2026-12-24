package io.github.ku3h.sift;

import java.util.List;
import java.util.Random;

/**
 * Random but repeatable input for the fuzz tests: strings glued together from pieces that tend to break parsers, with
 * awkward characters mixed in. Each fuzz test runs {@link #ROUNDS} rounds (the slow ones, a quarter of that):
 * 2,000, unless the build is given {@code -Dsift.fuzz=<rounds>} for a longer hunt. The seed is fixed, so a failure
 * happens again on every run.
 */
public final class Fuzz {
    /** How many inputs each fuzz test tries. */
    public static final int ROUNDS = Integer.getInteger("sift.fuzz", 2000);

    private final Random random;

    public Fuzz(long seed) {
        random = new Random(seed);
    }

    public Random random() {
        return random;
    }

    public int nextInt(int bound) {
        return random.nextInt(bound);
    }

    public <T> T pick(List<T> items) {
        return items.get(random.nextInt(items.size()));
    }

    /** One to {@code maxPieces} pieces glued together, with now and then an awkward character instead of a piece. */
    public String glue(List<String> pieces, int maxPieces) {
        StringBuilder out = new StringBuilder();
        int count = 1 + random.nextInt(maxPieces);
        for (int i = 0; i < count; i++) {
            if (random.nextInt(8) == 0) out.append(character());
            else out.append(pick(pieces));
        }
        return out.toString();
    }

    /** One character, often a troublesome one. */
    public String character() {
        return switch (random.nextInt(10)) {
            case 0 -> String.valueOf((char) random.nextInt(0x20)); // a control character
            case 1 -> String.valueOf((char) (0xD800 + random.nextInt(0x800))); // half of a pair: a lone surrogate
            case 2 -> "😀"; // a whole pair
            case 3 -> "e\u0301"; // e and a combining accent
            case 4 -> "\u200B"; // zero-width space
            case 5 -> "\u202E"; // right-to-left override
            case 6 -> "\uFEFF"; // byte order mark
            case 7 -> String.valueOf((char) (0x80 + random.nextInt(0x780))); // Latin, Greek, Cyrillic, Hebrew...
            default -> String.valueOf((char) (0x20 + random.nextInt(0x5F))); // printable ASCII
        };
    }

    /** Up to {@code max} random bytes. */
    public byte[] bytes(int max) {
        byte[] bytes = new byte[random.nextInt(max + 1)];
        random.nextBytes(bytes);
        return bytes;
    }

    /** Whether a string holds half of a surrogate pair, which no encoding can carry. */
    public static boolean hasLoneSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 == text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) return true;
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }
}
