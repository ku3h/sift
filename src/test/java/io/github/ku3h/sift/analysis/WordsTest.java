package io.github.ku3h.sift.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class WordsTest {
    /** The words in the text, as Words gives them. */
    private static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        Words words = new Words(text);
        while (words.next()) out.add(words.word().toString());
        return out;
    }

    /** The stretch of the original text each word was found in. */
    private static List<String> spans(String text) {
        List<String> out = new ArrayList<>();
        Words words = new Words(text);
        while (words.next()) out.add(text.substring(words.start(), words.end()));
        return out;
    }

    @Test
    void splitsAtSpacesAndPunctuation() {
        assertEquals(List.of("Search", "engines", "rank", "pages", "fast"), words("Search engines rank pages, fast!"));
        assertEquals(List.of("state", "of", "the", "art"), words("state-of-the-art"));
    }

    @Test
    void reportsWhereEachWordSits() {
        Words words = new Words("  Search  engines!");
        assertTrue(words.next());
        assertEquals(2, words.start());
        assertEquals(8, words.end());
        assertTrue(words.next());
        assertEquals(10, words.start());
        assertEquals(17, words.end());
        assertFalse(words.next());
        assertFalse(words.next(), "stays finished");
    }

    @Test
    void keepsLettersAndDigitsTogether() {
        assertEquals(List.of("mp3", "covid19", "3", "14"), words("mp3 covid19 3.14"));
    }

    @Test
    void dropsApostrophesInsideWords() {
        assertEquals(List.of("dont", "oclock", "OSullivan", "rocknroll"), words("don't o'clock O'Sullivan rock'n'roll"));
        assertEquals(List.of("dont", "wont"), words("don\u2019t won\u02BCt"), "curly and modifier apostrophes");
        assertEquals(List.of("don't"), spans("don't"));
    }

    @Test
    void leavesOutAPossessiveS() {
        assertEquals(List.of("Kush", "projects", "KUSH"), words("Kush's projects. KUSH'S"));
        assertEquals(List.of("Kush's", "projects", "KUSH'S"), spans("Kush's projects. KUSH'S"));
        assertEquals(List.of("Kushsite"), words("Kush'site"), "only a final 's is possessive");
    }

    @Test
    void quotesAreNotPartOfWords() {
        assertEquals(List.of("quoted", "rock", "n", "roll", "students", "books"),
                words("'quoted' rock 'n' roll students' books"));
    }

    @Test
    void keepsAccentMarksWithTheirLetter() {
        // "étude" written as e plus a combining acute accent is one word, not "e" and "tude"
        assertEquals(List.of("e\u0301tude", "caf\u00E9"), words("e\u0301tude caf\u00E9"));
    }

    @Test
    void dropsSoftHyphensInsideWords() {
        assertEquals(List.of("example"), words("ex\u00ADam\u00ADple"));
        assertEquals(List.of("ex\u00ADam\u00ADple"), spans("ex\u00ADam\u00ADple"));
    }

    @Test
    void givesEachChineseCharacterItsOwnWord() {
        assertEquals(List.of("搜", "索", "引", "擎", "Java", "搜", "索"), words("搜索引擎 Java搜索"));
    }

    @Test
    void skipsSymbolsAndEmoji() {
        assertEquals(List.of("I", "Java", "C"), words("I \u2764\uFE0F Java + C++ = \uD83D\uDE00"));
    }

    @Test
    void countsOffsetsInCharsOutsideTheBasicPlane() {
        // Mathematical bold A and B are letters that take two chars each.
        Words words = new Words("\uD835\uDC00\uD835\uDC01 xyz");
        assertTrue(words.next());
        assertEquals("\uD835\uDC00\uD835\uDC01", words.word().toString());
        assertEquals(0, words.start());
        assertEquals(4, words.end());
        assertTrue(words.next());
        assertEquals(5, words.start());
    }

    @Test
    void findsNothingInTextWithoutWords() {
        assertEquals(List.of(), words(""));
        assertEquals(List.of(), words(" ,.;!? -- '' \u2764"));
    }

    @Test
    void marksWordsThatAreTooLong() {
        String longest = "x".repeat(Words.MAX_LENGTH);
        Words words = new Words(longest + " " + longest + "y next");
        assertTrue(words.next());
        assertFalse(words.tooLong());
        assertEquals(longest, words.word().toString());

        assertTrue(words.next());
        assertTrue(words.tooLong());
        assertEquals("", words.word().toString());
        assertEquals(Words.MAX_LENGTH + 1, words.end() - words.start());

        assertTrue(words.next());
        assertFalse(words.tooLong(), "the next word starts fresh");
        assertEquals("next", words.word().toString());
    }
}
