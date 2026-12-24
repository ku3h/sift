package io.github.ku3h.sift.index;

import io.github.ku3h.sift.store.CorruptIndexException;
import io.github.ku3h.sift.store.FileFormat;
import io.github.ku3h.sift.store.FileIn;
import io.github.ku3h.sift.store.FileOut;
import io.github.ku3h.sift.store.IndexFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Reads and writes the file that marks a segment's deleted documents: one bit per document. */
final class DeletesFile {
    static final String TYPE = "deletes";

    private DeletesFile() {
    }

    /** Writes the segment's deletes as the generation {@code info.delGen()} names. */
    static void write(Path dir, SegmentInfo info, DocBits deleted) throws IOException {
        if (deleted.size() != info.maxDoc() || deleted.count() != info.delCount()) {
            throw new IllegalArgumentException("deletes don't match " + info);
        }
        Path path = dir.resolve(info.deletesFile());
        FileOut out = FileOut.create(path);
        try {
            FileFormat.writeHeader(out, TYPE, info.id());
            out.writeVInt(info.maxDoc());
            out.writeVInt(info.delCount());
            for (long word : deleted.words()) out.writeLong(word);
            out.finish();
        } catch (IOException | RuntimeException e) {
            try {
                out.close();
                Files.deleteIfExists(path); // half written, so the next try can write it whole
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    /** Reads the deletes {@code info.delGen()} names, or returns null if the segment has none. */
    static DocBits read(Path dir, SegmentInfo info) throws IOException {
        if (info.delGen() == 0) return null;
        try (IndexFile file = IndexFile.open(dir.resolve(info.deletesFile()))) {
            long end = FileFormat.checkFooter(file);
            FileIn in = file.cursor();
            if (FileFormat.readHeader(in, TYPE) != info.id()) throw new CorruptIndexException("from a different segment", file);
            if (in.readVInt() != info.maxDoc()) throw new CorruptIndexException("wrong document count", file);
            int delCount = in.readVInt();
            long[] words = new long[DocBits.wordsFor(info.maxDoc())];
            if (end - in.position() != 8L * words.length) throw new CorruptIndexException("wrong size", file);
            for (int i = 0; i < words.length; i++) words[i] = in.readLong();
            DocBits deleted = new DocBits(info.maxDoc(), words);
            if (delCount != info.delCount() || deleted.count() != delCount) throw new CorruptIndexException("wrong count of deletes", file);
            return deleted;
        }
    }
}
