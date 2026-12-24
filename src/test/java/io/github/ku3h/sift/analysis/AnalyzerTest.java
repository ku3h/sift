package io.github.ku3h.sift.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AnalyzerTest {
    private final Analyzer english = Analyzer.english();

    @Test
    void stemsWordsAndKeepsTheirPositions() {
        assertEquals(List.of(
                        new Token("quick", 1, 4, 9),
                        new Token("brown", 2, 10, 15),
                        new Token("fox", 3, 16, 21),
                        new Token("jump", 4, 22, 28),
                        new Token("over", 5, 29, 33),
                        new Token("lazi", 7, 38, 42),
                        new Token("dog", 8, 43, 47)),
                english.tokens("The quick brown foxes jumped over the lazy dogs"));
    }

    @Test
    void dropsStopwordsButLeavesTheirPlace() {
        assertEquals(List.of(new Token("cat", 1, 4, 7), new Token("hat", 4, 16, 19)),
                english.tokens("the cat and the hat"));
    }

    @Test
    void givesDifferentFormsOfAWordTheSameTerm() {
        assertEquals(List.of("connect", "connect", "connect", "connect"),
                english.terms("Connected, connecting, CONNECTION, connections"));
    }

    @Test
    void foldsCaseAccentsAndPossessives() {
        assertEquals(List.of(new Token("kush", 0, 0, 6), new Token("cafe", 1, 7, 11)),
                english.tokens("Kush's café"));
    }

    @Test
    void leavesTermsWithDigitsUnstemmed() {
        assertEquals(List.of("1990s", "mp3", "player"), english.terms("1990s MP3 players"));
    }

    @Test
    void skipsWordsThatAreTooLongButCountsTheirPosition() {
        String junk = "x".repeat(Words.MAX_LENGTH + 1);
        assertEquals(List.of(new Token("alpha", 0, 0, 5), new Token("beta", 2, 72, 76)),
                english.tokens("alpha " + junk + " beta"));
    }

    @Test
    void canKeepStopwordsAndSkipStemming() {
        Analyzer plain = new Analyzer(Set.of(), false);
        assertEquals(List.of("the", "cats", "were", "running"), plain.terms("The cats were running"));
    }

    @Test
    void findsNoTermsInEmptyTextOrOnlyStopwords() {
        assertEquals(List.of(), english.tokens(""));
        assertEquals(List.of(), english.terms("The OF and"));
    }

    @Test
    void stopwordsAreWrittenTheWayTheyAreMatched() {
        for (String word : Analyzer.ENGLISH_STOPWORDS) {
            assertEquals(word, Folding.fold(word), "stopwords must be folded already");
        }
    }
}
