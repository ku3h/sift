/**
 * Sift's index: for every term, the documents that contain it and where.
 *
 * <p>{@link io.github.ku3h.sift.index.MemoryIndex} builds one in memory, and searches read it through
 * {@link io.github.ku3h.sift.index.IndexReader}, walking each term's {@link io.github.ku3h.sift.index.Postings}.
 */
package io.github.ku3h.sift.index;
