package io.github.ku3h.sift.index;

import static io.github.ku3h.sift.index.DocIterator.NO_MORE_DOCS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.ku3h.sift.analysis.Analyzer;
import org.junit.jupiter.api.Test;

class MemoryIndexTest {
    private final MemoryIndex index = new MemoryIndex(Analyzer.english());

    @Test
    void numbersDocumentsInTheOrderTheyArrive() {
        assertEquals(0, index.add(new Document("https://a.example", "First", "one")));
        assertEquals(1, index.add(new Document("https://b.example", null, null)));
        assertEquals(2, index.docCount());
        assertEquals("https://b.example", index.document(1).url());
        assertEquals("", index.document(1).title());
    }

    @Test
    void recordsWhichDocumentsHoldATermAndWhere() {
        index.add(new Document("u0", "", "apple banana apple"));
        index.add(new Document("u1", "", "banana cherry"));
        index.add(new Document("u2", "", "cherry"));

        Postings apple = index.postings(Field.BODY, "appl");
        assertEquals(-1, apple.doc());
        assertEquals(0, apple.nextDoc());
        assertEquals(2, apple.freq());
        assertEquals(0, apple.position(0));
        assertEquals(2, apple.position(1));
        assertEquals(NO_MORE_DOCS, apple.nextDoc());
        assertEquals(NO_MORE_DOCS, apple.nextDoc(), "stays finished");

        Postings banana = index.postings(Field.BODY, "banana");
        assertEquals(0, banana.nextDoc());
        assertEquals(1, banana.position(0));
        assertEquals(1, banana.nextDoc());
        assertEquals(1, banana.freq());
        assertEquals(0, banana.position(0));

        assertNull(index.postings(Field.BODY, "durian"));
        assertNull(index.postings(Field.TITLE, "appl"), "the title field is separate");
    }

    @Test
    void jumpsAheadToATargetDocument() {
        for (int i = 0; i < 100; i++) {
            index.add(new Document("u" + i, "", i % 3 == 0 ? "fizz" : "buzz"));
        }
        Postings fizz = index.postings(Field.BODY, "fizz");
        assertEquals(34, fizz.cost(), "0, 3, 6 ... 99");
        assertEquals(51, fizz.advance(50));
        assertEquals(51, fizz.advance(40), "never moves back");
        assertEquals(54, fizz.nextDoc());
        assertEquals(99, fizz.advance(99));
        assertEquals(NO_MORE_DOCS, fizz.advance(100));
    }

    @Test
    void keepsFieldLengthsAndDocumentFrequencies() {
        index.add(new Document("u0", "Java search", "The Java search engine is fast"));
        index.add(new Document("u1", "Coffee", "Java coffee"));

        assertEquals(2, index.length(0, Field.TITLE));
        assertEquals(4, index.length(0, Field.BODY), "stopwords don't count");
        assertEquals(1, index.length(1, Field.TITLE));
        assertEquals(2, index.length(1, Field.BODY));
        assertEquals(3, index.totalLength(Field.TITLE));
        assertEquals(6, index.totalLength(Field.BODY));

        assertEquals(2, index.docFreq("java"), "once per document, whichever fields hold it");
        assertEquals(1, index.docFreq("search"));
        assertEquals(1, index.docFreq("coffe"));
        assertEquals(0, index.docFreq("python"));
        assertEquals(5, index.termCount(Field.BODY), "java, search, engin, fast, coffe");

        assertEquals(2, index.docsWithField(Field.TITLE));
        index.add(new Document("u2", "", "no title here"));
        assertEquals(2, index.docsWithField(Field.TITLE), "an empty title doesn't count");
        assertEquals(3, index.docsWithField(Field.BODY));
        index.add(new Document("u3", "The", "and"));
        assertEquals(2, index.docsWithField(Field.TITLE), "nor does one of only stopwords");
    }

    @Test
    void givesEveryCursorItsOwnPlace() {
        index.add(new Document("u0", "", "kiwi"));
        index.add(new Document("u1", "", "kiwi"));
        Postings first = index.postings(Field.BODY, "kiwi");
        Postings second = index.postings(Field.BODY, "kiwi");
        assertEquals(0, first.nextDoc());
        assertEquals(1, first.nextDoc());
        assertEquals(0, second.nextDoc());
    }
}
