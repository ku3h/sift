package io.github.ku3h.sift.store;

import java.io.IOException;

/** A file of the index isn't what it should be: cut short, overwritten, damaged on disk, or not a Sift file at all. */
public final class CorruptIndexException extends IOException {
    private static final long serialVersionUID = 1L;

    /** @param source the file or data the problem was found in, named in the message */
    public CorruptIndexException(String message, Object source) {
        super(message + " (" + source + ")");
    }
}
