package io.github.ku3h.sift.analysis;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Brings a word to the one form it's indexed under, so differently written copies of it match.
 *
 * <p>The word is decomposed first (Unicode NFKD). That splits an accented letter into the letter and its accent,
 * and turns special forms into plain ones: the "ﬁ" ligature becomes "fi" and a full-width "Ａ" becomes "A".
 * Accents on Latin letters are then dropped ("café" becomes "cafe"), and the word is lowercased. Marks in other
 * scripts stay, because there they can be part of the spelling, like the vowel signs in Hindi.
 */
public final class Folding {
    private Folding() {
    }

    public static String fold(CharSequence word) {
        int n = word.length();
        boolean upper = false;
        int i = 0;
        for (; i < n; i++) {
            char c = word.charAt(i);
            if (c >= 0x80) break;
            if (c >= 'A' && c <= 'Z') upper = true;
        }
        if (i == n) {
            // Plain ASCII, the usual case: lowercasing is all there is to do.
            return upper ? lowerAscii(word) : word.toString();
        }

        String decomposed = Normalizer.normalize(word, Normalizer.Form.NFKD);
        StringBuilder out = new StringBuilder(decomposed.length());
        boolean dropMarks = false;
        for (int at = 0; at < decomposed.length(); ) {
            int cp = decomposed.codePointAt(at);
            at += Character.charCount(cp);
            if (Words.isMark(cp)) {
                if (dropMarks || isVariationSelector(cp)) continue;
            } else {
                // Marks are dropped after Latin letters, and after digits and symbols, where they never spell anything.
                dropMarks = !Character.isLetter(cp) || Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN;
            }
            out.appendCodePoint(cp);
        }
        return out.toString().toLowerCase(Locale.ROOT);
    }

    private static String lowerAscii(CharSequence word) {
        char[] chars = new char[word.length()];
        for (int i = 0; i < chars.length; i++) {
            char c = word.charAt(i);
            chars[i] = c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c;
        }
        return new String(chars);
    }

    /** Variation selectors only pick how a character is drawn (an emoji in color, say), never what it means. */
    private static boolean isVariationSelector(int cp) {
        return (cp >= 0xFE00 && cp <= 0xFE0F) || (cp >= 0xE0100 && cp <= 0xE01EF);
    }
}
