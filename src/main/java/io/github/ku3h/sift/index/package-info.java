/**
 * Sift's index: for every term, the documents that contain it and where.
 *
 * <p>An {@link io.github.ku3h.sift.index.IndexWriter} adds documents to an index on disk, made of segments that
 * never change once written, and {@link io.github.ku3h.sift.index.IndexWriter#commit() commits} make its changes
 * permanent. A {@link io.github.ku3h.sift.index.DiskIndex} reads one commit.
 * {@link io.github.ku3h.sift.index.MemoryIndex} is an index that lives only in memory. Searches read any of them
 * through {@link io.github.ku3h.sift.index.IndexReader}, walking each term's
 * {@link io.github.ku3h.sift.index.Postings}.
 */
package io.github.ku3h.sift.index;
