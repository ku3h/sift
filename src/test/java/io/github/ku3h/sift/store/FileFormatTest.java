package io.github.ku3h.sift.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileFormatTest {
    @TempDir
    Path dir;

    private Path write(String name, String type, long id, String content) throws IOException {
        Path path = dir.resolve(name);
        try (FileOut out = FileOut.create(path)) {
            FileFormat.writeHeader(out, type, id);
            out.writeString(content);
            out.finish();
        }
        return path;
    }

    @Test
    void headerSaysWhatTheFileIs() throws IOException {
        Path path = write("a", "postings", 99, "hello");
        try (IndexFile file = IndexFile.open(path)) {
            FileIn in = file.cursor();
            assertEquals(99, FileFormat.readHeader(in, "postings"));
            assertEquals("hello", in.readString());
            assertEquals(file.length() - FileFormat.FOOTER_LENGTH, FileFormat.checkFooter(file));
            FileFormat.verifyChecksum(file);

            CorruptIndexException wrongKind = assertThrows(CorruptIndexException.class,
                    () -> FileFormat.readHeader(file.cursor(), "terms"));
            assertEquals("expected a terms file, not postings (a)", wrongKind.getMessage());
        }
    }

    @Test
    void refusesFilesThatArentSifts() throws IOException {
        Path path = dir.resolve("other");
        Files.writeString(path, "just some text that isn't an index file");
        try (IndexFile file = IndexFile.open(path)) {
            assertThrows(CorruptIndexException.class, () -> FileFormat.readHeader(file.cursor(), "terms"));
            assertThrows(CorruptIndexException.class, () -> FileFormat.checkFooter(file));
        }
    }

    @Test
    void checksumCatchesAnyChangedByte() throws IOException {
        byte[] good = Files.readAllBytes(write("good", "terms", 1, "a few words to protect"));
        for (int i = 0; i < good.length; i++) {
            byte[] bad = good.clone();
            bad[i] ^= 0x10;
            Path path = dir.resolve("bad" + i);
            Files.write(path, bad);
            try (IndexFile file = IndexFile.open(path)) {
                assertThrows(CorruptIndexException.class, () -> FileFormat.verifyChecksum(file), "byte " + i);
            }
        }
    }

    @Test
    void aFileCutShortHasNoFooter() throws IOException {
        byte[] good = Files.readAllBytes(write("good", "terms", 1, "content"));
        for (int cut = 1; cut <= good.length; cut++) {
            Path path = dir.resolve("cut" + cut);
            Files.write(path, Arrays.copyOf(good, good.length - cut));
            try (IndexFile file = IndexFile.open(path)) {
                assertThrows(CorruptIndexException.class, () -> FileFormat.verifyChecksum(file), "cut " + cut);
            }
        }
    }

    @Test
    void anAbandonedFileHasNoFooter() throws IOException {
        Path path = dir.resolve("abandoned");
        try (FileOut out = FileOut.create(path)) {
            FileFormat.writeHeader(out, "terms", 1);
            out.writeString("the writer stopped here");
        }
        try (IndexFile file = IndexFile.open(path)) {
            assertThrows(CorruptIndexException.class, () -> FileFormat.checkFooter(file));
        }
    }

    @Test
    void neverOverwritesAFile() throws IOException {
        Path path = write("taken", "terms", 1, "first");
        assertThrows(FileAlreadyExistsException.class, () -> FileOut.create(path));
    }
}
