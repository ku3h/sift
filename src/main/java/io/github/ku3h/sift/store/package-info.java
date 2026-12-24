/**
 * Bytes on disk: how numbers and text are written into index files and read back, and the header and checksummed
 * footer every file has.
 *
 * <p>Files are written once by a {@link io.github.ku3h.sift.store.FileOut} and never changed. They're read through
 * an {@link io.github.ku3h.sift.store.IndexFile}, which hands each reader its own buffered cursor.
 */
package io.github.ku3h.sift.store;
