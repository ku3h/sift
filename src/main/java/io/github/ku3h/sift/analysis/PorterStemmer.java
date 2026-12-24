package io.github.ku3h.sift.analysis;

import java.util.Arrays;

/**
 * Cuts English words down to a common stem, so "connect", "connected", "connecting" and "connection" all become
 * "connect". This is Martin Porter's algorithm from 1980 ("An algorithm for suffix stripping"), in the version he
 * published as the reference, which differs from the paper in three small ways: "bli" becomes "ble" (the paper
 * has "abli" to "able"), "logi" becomes "log", and words of one or two letters are left alone.
 *
 * <p>The rules work on letters a to z. A consonant is any letter other than a, e, i, o and u, and other than a y
 * that comes after a consonant. Any word can then be written as an optional run of consonants, a number of
 * vowel-then-consonant pairs, and an optional run of vowels. That number, the measure m, says how much of a word
 * is left: most rules only cut a suffix when what stays in front of it is long enough. "tree" has m = 0,
 * "trouble" m = 1, "troubles" m = 2.
 *
 * <p>Stems aren't always words ("happy" becomes "happi"). They only have to be the same for words that mean
 * nearly the same thing.
 */
public final class PorterStemmer {
    private char[] b;
    private int k; // the word is b[0..k]
    private int j; // the stem in front of the suffix that ends() last matched is b[0..j]

    private PorterStemmer(String word) {
        b = word.toCharArray();
        k = b.length - 1;
    }

    /** The stem of a lowercase word made of the letters a to z. */
    public static String stem(String word) {
        if (word.length() <= 2) return word;
        PorterStemmer s = new PorterStemmer(word);
        s.step1ab();
        s.step1c();
        s.step2();
        s.step3();
        s.step4();
        s.step5();
        return new String(s.b, 0, s.k + 1);
    }

    private boolean consonant(int i) {
        return switch (b[i]) {
            case 'a', 'e', 'i', 'o', 'u' -> false;
            case 'y' -> i == 0 || !consonant(i - 1);
            default -> true;
        };
    }

    /** The measure m of the stem b[0..j]. */
    private int measure() {
        int n = 0;
        int i = 0;
        while (i <= j && consonant(i)) i++; // the leading consonants
        while (true) {
            while (i <= j && !consonant(i)) i++; // vowels
            if (i > j) return n;
            while (i <= j && consonant(i)) i++; // then consonants: one more pair
            n++;
        }
    }

    private boolean vowelInStem() {
        for (int i = 0; i <= j; i++) {
            if (!consonant(i)) return true;
        }
        return false;
    }

    /** Whether b[i-1..i] is a double consonant, like "tt" or "ss". */
    private boolean doubleConsonant(int i) {
        return i >= 1 && b[i] == b[i - 1] && consonant(i);
    }

    /**
     * Whether b[i-2..i] is consonant, vowel, consonant, with the last one not w, x or y. That's the shape of a
     * short stem that needs an e back ("hop" in "hoping" was "hope"), while "hopp" in "hopping" was "hop".
     */
    private boolean cvc(int i) {
        if (i < 2 || !consonant(i) || consonant(i - 1) || !consonant(i - 2)) return false;
        char c = b[i];
        return c != 'w' && c != 'x' && c != 'y';
    }

    /** Whether the word ends with the suffix. If it does, j is set to the end of the stem in front of it. */
    private boolean ends(String suffix) {
        int length = suffix.length();
        int from = k - length + 1;
        if (from < 0) return false;
        for (int i = 0; i < length; i++) {
            if (b[from + i] != suffix.charAt(i)) return false;
        }
        j = k - length;
        return true;
    }

    /** Replaces the suffix after b[0..j] with the given ending. */
    private void setTo(String ending) {
        int length = ending.length();
        if (j + 1 + length > b.length) b = Arrays.copyOf(b, j + 1 + length);
        ending.getChars(0, length, b, j + 1);
        k = j + length;
    }

    /** Replaces the suffix, but only if the stem in front of it has m > 0. */
    private void replace(String ending) {
        if (measure() > 0) setTo(ending);
    }

    /** Steps 1a and 1b: plurals, -ed and -ing. */
    private void step1ab() {
        if (b[k] == 's') {
            if (ends("sses")) k -= 2;
            else if (ends("ies")) setTo("i");
            else if (b[k - 1] != 's') k--;
        }
        if (ends("eed")) {
            if (measure() > 0) k--;
        } else if ((ends("ed") || ends("ing")) && vowelInStem()) {
            k = j;
            if (ends("at")) setTo("ate");
            else if (ends("bl")) setTo("ble");
            else if (ends("iz")) setTo("ize");
            else if (doubleConsonant(k)) {
                char c = b[k];
                if (c != 'l' && c != 's' && c != 'z') k--;
            } else if (measure() == 1 && cvc(k)) setTo("e");
        }
    }

    /** Step 1c: a final y becomes i when there's a vowel before it. */
    private void step1c() {
        if (ends("y") && vowelInStem()) b[k] = 'i';
    }

    /** Step 2: double suffixes become single ones, so "-ization" (-ize then -ation) becomes "-ize". */
    private void step2() {
        if (k < 1) return;
        switch (b[k - 1]) {
            case 'a' -> {
                if (ends("ational")) replace("ate");
                else if (ends("tional")) replace("tion");
            }
            case 'c' -> {
                if (ends("enci")) replace("ence");
                else if (ends("anci")) replace("ance");
            }
            case 'e' -> {
                if (ends("izer")) replace("ize");
            }
            case 'g' -> {
                if (ends("logi")) replace("log"); // Porter's addition to the paper
            }
            case 'l' -> {
                if (ends("bli")) replace("ble"); // the paper has "abli" to "able"
                else if (ends("alli")) replace("al");
                else if (ends("entli")) replace("ent");
                else if (ends("eli")) replace("e");
                else if (ends("ousli")) replace("ous");
            }
            case 'o' -> {
                if (ends("ization")) replace("ize");
                else if (ends("ation")) replace("ate");
                else if (ends("ator")) replace("ate");
            }
            case 's' -> {
                if (ends("alism")) replace("al");
                else if (ends("iveness")) replace("ive");
                else if (ends("fulness")) replace("ful");
                else if (ends("ousness")) replace("ous");
            }
            case 't' -> {
                if (ends("aliti")) replace("al");
                else if (ends("iviti")) replace("ive");
                else if (ends("biliti")) replace("ble");
            }
            default -> {
            }
        }
    }

    /** Step 3: -icate, -ative, -alize, -iciti, -ical, -ful and -ness. */
    private void step3() {
        switch (b[k]) {
            case 'e' -> {
                if (ends("icate")) replace("ic");
                else if (ends("ative")) replace("");
                else if (ends("alize")) replace("al");
            }
            case 'i' -> {
                if (ends("iciti")) replace("ic");
            }
            case 'l' -> {
                if (ends("ical")) replace("ic");
                else if (ends("ful")) replace("");
            }
            case 's' -> {
                if (ends("ness")) replace("");
            }
            default -> {
            }
        }
    }

    /** Step 4: drops the remaining suffixes, but only from stems with m > 1. */
    private void step4() {
        if (k < 1) return;
        boolean found = switch (b[k - 1]) {
            case 'a' -> ends("al");
            case 'c' -> ends("ance") || ends("ence");
            case 'e' -> ends("er");
            case 'i' -> ends("ic");
            case 'l' -> ends("able") || ends("ible");
            case 'n' -> ends("ant") || ends("ement") || ends("ment") || ends("ent");
            case 'o' -> (ends("ion") && j >= 0 && (b[j] == 's' || b[j] == 't')) || ends("ou");
            case 's' -> ends("ism");
            case 't' -> ends("ate") || ends("iti");
            case 'u' -> ends("ous");
            case 'v' -> ends("ive");
            case 'z' -> ends("ize");
            default -> false;
        };
        if (found && measure() > 1) k = j;
    }

    /** Step 5: drops a final e, and turns a final "ll" into "l", when the stem is long enough. */
    private void step5() {
        j = k;
        if (b[k] == 'e') {
            int m = measure();
            if (m > 1 || (m == 1 && !cvc(k - 1))) k--;
        }
        if (b[k] == 'l' && doubleConsonant(k) && measure() > 1) k--;
    }
}
