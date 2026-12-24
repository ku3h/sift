package io.github.ku3h.sift.index;

import java.util.ArrayList;
import java.util.List;

/**
 * A segment as a commit lists it: its name, the id its files carry, how many documents it holds, and which
 * generation of its deletes file is current.
 *
 * <p>A segment's files never change. Deleting documents writes a new deletes file instead, {@code NAME_GEN.del},
 * one generation newer, so readers of the last commit keep seeing the deletes that were current for them.
 *
 * @param delGen   the current deletes file's generation, or 0 if nothing in the segment is deleted
 * @param delCount how many of its documents are deleted
 */
record SegmentInfo(String name, long id, int maxDoc, int delGen, int delCount) {
    static final String TERMS = "terms";
    static final String POSTINGS = "post";
    static final String POSITIONS = "pos";
    static final String LENGTHS = "len";
    static final String STORED = "store";
    static final String URLS = "urls";
    static final List<String> EXTENSIONS = List.of(TERMS, POSTINGS, POSITIONS, LENGTHS, STORED, URLS);

    SegmentInfo {
        if (maxDoc < 1 || maxDoc > PostingsWriter.MAX_DOC + 1) throw new IllegalArgumentException("bad document count " + maxDoc);
        if (delGen < 0 || delCount < 0 || delCount > maxDoc || delGen == 0 && delCount > 0) {
            throw new IllegalArgumentException("bad deletes: generation " + delGen + ", count " + delCount);
        }
    }

    /** What the header of a file with this extension says it is. */
    static String type(String extension) {
        return switch (extension) {
            case TERMS -> "terms";
            case POSTINGS -> "postings";
            case POSITIONS -> "positions";
            case LENGTHS -> "lengths";
            case STORED -> "stored";
            case URLS -> "urls";
            default -> throw new IllegalArgumentException("no segment file ends in ." + extension);
        };
    }

    /** The name of one of the segment's files. */
    String file(String extension) {
        return name + "." + extension;
    }

    /** The name of the current deletes file. Only meaningful when {@link #delGen()} is above 0. */
    String deletesFile() {
        return name + "_" + delGen + ".del";
    }

    /** Every file this version of the segment needs. */
    List<String> files() {
        List<String> files = new ArrayList<>();
        for (String extension : EXTENSIONS) files.add(file(extension));
        if (delGen > 0) files.add(deletesFile());
        return files;
    }

    int liveDocs() {
        return maxDoc - delCount;
    }

    SegmentInfo withDeletes(int delGen, int delCount) {
        return new SegmentInfo(name, id, maxDoc, delGen, delCount);
    }
}
