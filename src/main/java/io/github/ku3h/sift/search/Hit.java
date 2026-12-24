package io.github.ku3h.sift.search;

/** One search result: a document and its score. */
public record Hit(int doc, double score) {
}
