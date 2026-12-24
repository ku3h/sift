package io.github.ku3h.sift.index;

/** The parts of a page that are indexed. A search looks in both unless it names one, as in {@code title:java}. */
public enum Field {
    TITLE,
    BODY
}
