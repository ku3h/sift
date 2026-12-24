package io.github.ku3h.sift.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PorterStemmerTest {
    // The examples Porter's paper gives for each rule, with the stem the whole algorithm ends up with.
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(textBlock = """
            # Step 1a: plurals
            caresses,        caress
            ponies,          poni
            ties,            ti
            caress,          caress
            cats,            cat
            # Step 1b: -ed and -ing, then fixing up the end of what's left
            feed,            feed
            agreed,          agre
            plastered,       plaster
            bled,            bled
            motoring,        motor
            sing,            sing
            conflated,       conflat
            troubled,        troubl
            sized,           size
            hopping,         hop
            tanned,          tan
            falling,         fall
            hissing,         hiss
            fizzed,          fizz
            failing,         fail
            filing,          file
            # Step 1c: y to i
            happy,           happi
            sky,             sky
            # Step 2: double suffixes to single ones
            relational,      relat
            conditional,     condit
            rational,        ration
            valenci,         valenc
            hesitanci,       hesit
            digitizer,       digit
            conformabli,     conform
            radicalli,       radic
            differentli,     differ
            vileli,          vile
            analogousli,     analog
            vietnamization,  vietnam
            predication,     predic
            operator,        oper
            feudalism,       feudal
            decisiveness,    decis
            hopefulness,     hope
            callousness,     callous
            formaliti,       formal
            sensitiviti,     sensit
            sensibiliti,     sensibl
            # Step 3: -icate, -ative, -alize, -iciti, -ical, -ful, -ness
            triplicate,      triplic
            formative,       form
            formalize,       formal
            electriciti,     electr
            electrical,      electr
            hopeful,         hope
            goodness,        good
            # Step 4: suffixes dropped from long enough stems
            revival,         reviv
            allowance,       allow
            inference,       infer
            airliner,        airlin
            gyroscopic,      gyroscop
            adjustable,      adjust
            defensible,      defens
            irritant,        irrit
            replacement,     replac
            adjustment,      adjust
            dependent,       depend
            adoption,        adopt
            homologou,       homolog
            communism,       commun
            activate,        activ
            angulariti,      angular
            homologous,      homolog
            effective,       effect
            bowdlerize,      bowdler
            # Step 5: a final e, and a final ll
            probate,         probat
            rate,            rate
            cease,           ceas
            controll,        control
            roll,            roll
            # Several steps in a row
            generalizations, gener
            oscillators,     oscil
            """)
    void stemsThePapersExamples(String word, String stem) {
        assertEquals(stem, PorterStemmer.stem(word));
    }

    @Test
    void followsPortersReferenceWhereItDiffersFromThePaper() {
        assertEquals("possibl", PorterStemmer.stem("possibly"), "bli to ble (the paper has abli to able)");
        assertEquals("archaeolog", PorterStemmer.stem("archaeology"), "logi to log (not in the paper)");
        assertEquals("as", PorterStemmer.stem("as"), "two-letter words are left alone");
        assertEquals("is", PorterStemmer.stem("is"));
        assertEquals("a", PorterStemmer.stem("a"));
    }

    @Test
    void handlesWordsThatShrinkToOneLetter() {
        assertEquals("i", PorterStemmer.stem("ies"));
        assertEquals("i", PorterStemmer.stem("ied"));
    }

    @Test
    void givesRelatedWordsTheSameStem() {
        for (String word : List.of("connect", "connected", "connecting", "connection", "connections")) {
            assertEquals("connect", PorterStemmer.stem(word), word);
        }
    }

    @Test
    void matchesPortersReferenceForEveryWordInHisTestVocabulary() throws IOException {
        List<String> words = lines("/porter/voc.txt");
        List<String> stems = lines("/porter/output.txt");
        assertEquals(23_531, words.size());
        assertEquals(words.size(), stems.size());

        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < words.size(); i++) {
            String stem = PorterStemmer.stem(words.get(i));
            if (!stem.equals(stems.get(i))) wrong.add(words.get(i) + " -> " + stem + ", not " + stems.get(i));
        }
        assertEquals(List.of(), wrong.subList(0, Math.min(wrong.size(), 20)),
                wrong.size() + " of " + words.size() + " words stemmed differently");
    }

    private static List<String> lines(String resource) throws IOException {
        try (InputStream in = PorterStemmerTest.class.getResourceAsStream(resource)) {
            assertNotNull(in, resource + " is missing");
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).lines().toList();
        }
    }
}
