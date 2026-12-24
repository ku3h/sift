/**
 * How Sift turns pages and queries into the terms it indexes and searches for.
 *
 * <p>{@link io.github.ku3h.sift.analysis.Analyzer} runs the whole chain: {@link io.github.ku3h.sift.analysis.Words}
 * splits text into words, {@link io.github.ku3h.sift.analysis.Folding} brings each one to lowercase without
 * accents, and {@link io.github.ku3h.sift.analysis.PorterStemmer} cuts it down to its stem.
 */
package io.github.ku3h.sift.analysis;
