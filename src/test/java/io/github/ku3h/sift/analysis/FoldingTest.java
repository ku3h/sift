package io.github.ku3h.sift.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FoldingTest {
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(textBlock = """
            hello,     hello
            Hello,     hello
            HELLO,     hello
            mp3,       mp3
            café,      cafe
            CAFÉ,      cafe
            naïve,     naive
            Ångström,  angstrom
            İstanbul,  istanbul
            ﬁle,       file
            Ｊａｖａ,   java
            ΑΘΗΝΑ,     αθηνα
            # Letters that aren't a letter plus an accent stay as they are.
            Ærø,       ærø
            Straße,    straße
            """)
    void folds(String word, String folded) {
        assertEquals(folded, Folding.fold(word));
    }

    @Test
    void foldsAccentsWrittenAsSeparateMarks() {
        assertEquals("cafe", Folding.fold("cafe\u0301"));
        assertEquals("ecole", Folding.fold("E\u0301cole"));
    }

    @Test
    void foldsLettersOutsideTheBasicPlane() {
        assertEquals("ab", Folding.fold("\uD835\uDC00\uD835\uDC01"), "mathematical bold A and B");
    }

    @Test
    void keepsMarksThatArePartOfTheSpelling() {
        String hindi = "\u0939\u093F\u0928\u094D\u0926\u0940"; // the word "Hindi" in Devanagari
        assertEquals(hindi, Folding.fold(hindi));
    }

    @Test
    void dropsMarksAfterDigits() {
        assertEquals("1", Folding.fold("1\uFE0F\u20E3"), "the keycap emoji for 1");
    }
}
