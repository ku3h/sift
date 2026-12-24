package io.github.ku3h.sift.analysis;

/**
 * Splits text into words, and remembers where each one sits in the text.
 *
 * <p>A word is a run of letters and digits, and accents written as separate marks stay with their letter. An
 * apostrophe between letters is dropped and the word carries on ("don't" becomes "dont"), and a trailing "'s" is
 * left out ("Kush's" becomes "Kush"). Invisible characters inside a word, like the soft hyphens web pages use to
 * break long words, are dropped too. Each Chinese character (also used in Japanese) is a word of its own, since
 * those languages don't put spaces between words.
 *
 * <p>A word longer than {@link #MAX_LENGTH} chars still counts as a word, so positions stay right, but it's marked
 * {@link #tooLong()} and its text isn't kept: words that long are nearly always junk, like encoded data in a page.
 *
 * <p>Offsets count UTF-16 chars, the way {@link String#substring} does, so the original word can be cut back out
 * of the text, for example to highlight it. A {@code Words} is for one thread at a time.
 */
public final class Words {
    /** The longest word kept, in chars: room for any real word, or a SHA-256 hash written in hex. */
    public static final int MAX_LENGTH = 64;

    private final CharSequence text;
    private final StringBuilder word = new StringBuilder(MAX_LENGTH + 2);
    private int next;
    private int start;
    private int end;
    private boolean tooLong;

    public Words(CharSequence text) {
        this.text = text;
    }

    /** Moves to the next word. Returns false when there are no more. */
    public boolean next() {
        int n = text.length();
        int i = next;
        int cp = 0;
        while (i < n) {
            cp = Character.codePointAt(text, i);
            if (isLetter(cp) || Character.isIdeographic(cp)) break;
            i += Character.charCount(cp);
        }
        if (i >= n) {
            next = n;
            return false;
        }

        start = i;
        word.setLength(0);
        tooLong = false;
        boolean ideograph = Character.isIdeographic(cp);
        append(cp);
        i += Character.charCount(cp);
        while (i < n) {
            cp = Character.codePointAt(text, i);
            int after = i + Character.charCount(cp);
            if (isMark(cp)) {
                append(cp); // an accent belongs to the letter before it
            } else if (ideograph) {
                break;
            } else if (isLetter(cp)) {
                append(cp);
            } else if ((isApostrophe(cp) || isInvisible(cp)) && after < n && isLetter(Character.codePointAt(text, after))) {
                char following = text.charAt(after);
                if (isApostrophe(cp) && (following == 's' || following == 'S') && !continues(after + 1)) {
                    i = after + 1; // a possessive 's: left out of the word, but inside its span
                    break;
                }
                // Otherwise the apostrophe or invisible character is dropped and the word carries on.
            } else {
                break;
            }
            i = after;
        }
        end = i;
        next = i;
        return true;
    }

    /** The current word, apostrophes and invisible characters left out. Empty if it's too long. Changes on {@link #next()}. */
    public CharSequence word() {
        return word;
    }

    /** Where the current word starts in the text. */
    public int start() {
        return start;
    }

    /** Where the current word ends in the text (exclusive). */
    public int end() {
        return end;
    }

    /** Whether the current word is longer than {@link #MAX_LENGTH}. */
    public boolean tooLong() {
        return tooLong;
    }

    private void append(int cp) {
        if (tooLong) return;
        word.appendCodePoint(cp);
        if (word.length() > MAX_LENGTH) {
            tooLong = true;
            word.setLength(0);
        }
    }

    private boolean continues(int i) {
        if (i >= text.length()) return false;
        int cp = Character.codePointAt(text, i);
        return isLetter(cp) || isMark(cp);
    }

    /** A letter or digit that can carry on a word. */
    private static boolean isLetter(int cp) {
        return Character.isLetterOrDigit(cp) && !isApostrophe(cp) && !Character.isIdeographic(cp);
    }

    /** The straight apostrophe, the curly one, and the modifier letter apostrophe. */
    private static boolean isApostrophe(int cp) {
        return cp == '\'' || cp == '\u2019' || cp == '\u02BC';
    }

    /** Soft hyphen, zero-width non-joiner and joiner, word joiner, zero-width no-break space. */
    private static boolean isInvisible(int cp) {
        return cp == '\u00AD' || cp == '\u200C' || cp == '\u200D' || cp == '\u2060' || cp == '\uFEFF';
    }

    /** Accents and other marks that are drawn on or next to the letter before them. */
    static boolean isMark(int cp) {
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK
                || type == Character.ENCLOSING_MARK
                || type == Character.COMBINING_SPACING_MARK;
    }
}
