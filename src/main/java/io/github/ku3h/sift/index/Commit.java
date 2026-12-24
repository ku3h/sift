package io.github.ku3h.sift.index;

import io.github.ku3h.sift.store.CorruptIndexException;
import io.github.ku3h.sift.store.FileFormat;
import io.github.ku3h.sift.store.FileIn;
import io.github.ku3h.sift.store.FileOut;
import io.github.ku3h.sift.store.IndexFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * One version of the index: the segments it's made of, in document order. The {@code COMMIT} file holds the
 * current one.
 *
 * <p>A new commit is written to {@code COMMIT.tmp}, forced to disk, and renamed over {@code COMMIT} in one step,
 * so the file is always either the old commit or the new one, never a mix. Every segment file a commit lists is on
 * disk before the commit is written.
 *
 * @param generation  counts up by one with each commit
 * @param nextSegment the number the next new segment will get
 */
record Commit(long generation, int nextSegment, List<SegmentInfo> segments) {
    static final String FILE = "COMMIT";
    static final String TEMP = "COMMIT.tmp";
    private static final String TYPE = "commit";

    Commit {
        segments = List.copyOf(segments);
    }

    static Commit empty() {
        return new Commit(0, 0, List.of());
    }

    /** Reads the current commit, or returns null if there's none yet. */
    static Commit read(Path dir) throws IOException {
        IndexFile file;
        try {
            file = IndexFile.open(dir.resolve(FILE));
        } catch (NoSuchFileException e) {
            return null;
        }
        try (file) {
            FileFormat.verifyChecksum(file); // small enough to check in full every time
            FileIn in = file.cursor();
            long generation = FileFormat.readHeader(in, TYPE);
            int nextSegment = in.readVInt();
            int count = in.readVInt();
            List<SegmentInfo> segments = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String name = in.readString();
                long id = in.readLong();
                int maxDoc = in.readVInt();
                int delGen = in.readVInt();
                int delCount = in.readVInt();
                try {
                    segments.add(new SegmentInfo(name, id, maxDoc, delGen, delCount));
                } catch (IllegalArgumentException e) {
                    throw new CorruptIndexException("bad segment entry: " + e.getMessage(), file);
                }
            }
            if (in.position() != file.length() - FileFormat.FOOTER_LENGTH) throw new CorruptIndexException("extra bytes", file);
            return new Commit(generation, nextSegment, segments);
        }
    }

    /** Writes this commit and makes it the current one. */
    void write(Path dir) throws IOException {
        Path temp = dir.resolve(TEMP);
        Files.deleteIfExists(temp); // left by a writer that stopped part way
        try (FileOut out = FileOut.create(temp)) {
            FileFormat.writeHeader(out, TYPE, generation);
            out.writeVInt(nextSegment);
            out.writeVInt(segments.size());
            for (SegmentInfo segment : segments) {
                out.writeString(segment.name());
                out.writeLong(segment.id());
                out.writeVInt(segment.maxDoc());
                out.writeVInt(segment.delGen());
                out.writeVInt(segment.delCount());
            }
            out.finish();
        }
        FileOut.syncDirectory(dir); // the names of the segment files this commit lists are on disk first
        Files.move(temp, dir.resolve(FILE), StandardCopyOption.ATOMIC_MOVE);
        FileOut.syncDirectory(dir); // and then the rename
    }

    /** Every file this commit needs. */
    Set<String> files() {
        Set<String> files = new HashSet<>();
        for (SegmentInfo segment : segments) files.addAll(segment.files());
        return files;
    }
}
