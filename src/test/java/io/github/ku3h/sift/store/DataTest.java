package io.github.ku3h.sift.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DataTest {
    @TempDir
    Path dir;

    private static byte[] vint(int value) throws IOException {
        BytesOut out = new BytesOut();
        out.writeVInt(value);
        return out.toByteArray();
    }

    private static byte[] vlong(long value) throws IOException {
        BytesOut out = new BytesOut();
        out.writeVLong(value);
        return out.toByteArray();
    }

    private static BytesIn in(int... bytes) {
        byte[] data = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) data[i] = (byte) bytes[i];
        return new BytesIn("test", data);
    }

    @Test
    void smallNumbersTakeFewBytes() throws IOException {
        assertArrayEquals(new byte[] {0}, vint(0));
        assertArrayEquals(new byte[] {127}, vint(127));
        assertArrayEquals(new byte[] {(byte) 0x80, 1}, vint(128), "lowest 7 bits first");
        assertEquals(2, vint(16_383).length);
        assertEquals(3, vint(16_384).length);
        assertEquals(5, vint(Integer.MAX_VALUE).length);
        assertEquals(1, vlong(5).length);
        assertEquals(7, vlong((1L << 49) - 1).length);
        assertEquals(9, vlong(Long.MAX_VALUE).length);
    }

    @Test
    void numbersComeBackAsTheyWent() throws IOException {
        int[] ints = {0, 1, 127, 128, 255, 16_383, 16_384, 1 << 21, (1 << 28) - 1, 1 << 28, Integer.MAX_VALUE};
        long[] longs = {0, 1, 1L << 35, (1L << 56) - 1, 1L << 56, Long.MAX_VALUE};
        BytesOut out = new BytesOut(1);
        for (int value : ints) {
            out.writeVInt(value);
            out.writeInt(value);
            out.writeInt(-value);
        }
        for (long value : longs) {
            out.writeVLong(value);
            out.writeLong(value);
            out.writeLong(-value);
        }
        BytesIn in = new BytesIn("test", out.toByteArray());
        for (int value : ints) {
            assertEquals(value, in.readVInt());
            assertEquals(value, in.readInt());
            assertEquals(-value, in.readInt());
        }
        for (long value : longs) {
            assertEquals(value, in.readVLong());
            assertEquals(value, in.readLong());
            assertEquals(-value, in.readLong());
        }
        assertEquals(in.length(), in.position(), "read everything");
    }

    @Test
    void fixedSizeNumbersAreBigEndian() throws IOException {
        BytesOut out = new BytesOut();
        out.writeInt(0x01020304);
        assertArrayEquals(new byte[] {1, 2, 3, 4}, out.toByteArray());
    }

    @Test
    void refusesNegativeVariableLengthNumbers() {
        BytesOut out = new BytesOut();
        assertThrows(IllegalArgumentException.class, () -> out.writeVInt(-1));
        assertThrows(IllegalArgumentException.class, () -> out.writeVLong(Long.MIN_VALUE));
    }

    @Test
    void textIsUtf8() throws IOException {
        BytesOut out = new BytesOut();
        for (String text : new String[] {"", "plain", "Café", "日本語", "rocket 🚀"}) out.writeString(text);
        BytesIn in = new BytesIn("test", out.toByteArray());
        for (String text : new String[] {"", "plain", "Café", "日本語", "rocket 🚀"}) assertEquals(text, in.readString());
    }

    @Test
    void spotsNumbersNoWriterWouldProduce() {
        assertThrows(CorruptIndexException.class, () -> in(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01).readVInt(),
                "six bytes");
        assertThrows(CorruptIndexException.class, () -> in(0xFF, 0xFF, 0xFF, 0xFF, 0x0F).readVInt(),
                "bit 31 set, so it would be negative");
        assertThrows(CorruptIndexException.class, () -> in(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01)
                .readVLong(), "ten bytes");
        assertThrows(CorruptIndexException.class, () -> in(0x80).readVInt(), "ends mid-number");
    }

    @Test
    void textLongerThanWhatsLeftIsCorrupt() {
        // Claims 2 GB of text: an error, not an attempt to allocate it.
        CorruptIndexException e = assertThrows(CorruptIndexException.class,
                () -> in(0xFF, 0xFF, 0xFF, 0xFF, 0x07, 'h', 'i').readString());
        assertEquals("text runs past the end (test)", e.getMessage());
    }

    @Test
    void readsAFileThroughBuffersOfAnySize() throws IOException {
        Path path = dir.resolve("data");
        Random random = new Random(42);
        byte[] blob = new byte[5000];
        random.nextBytes(blob);
        int[] numbers = random.ints(2000, 0, Integer.MAX_VALUE).toArray();
        try (FileOut out = FileOut.create(path)) {
            for (int number : numbers) out.writeVInt(number);
            out.writeString("halfway");
            out.writeBytes(blob);
            out.writeLong(-1234567890123L);
            out.finish();
        }
        try (IndexFile file = IndexFile.open(path)) {
            for (int bufferSize : new int[] {1, 3, 7, 64, 4096, 100_000}) {
                FileIn in = file.cursor(bufferSize);
                for (int number : numbers) assertEquals(number, in.readVInt(), "buffer of " + bufferSize);
                long text = in.position();
                assertEquals("halfway", in.readString());
                byte[] back = new byte[blob.length];
                in.readBytes(back, 0, back.length);
                assertArrayEquals(blob, back);
                assertEquals(-1234567890123L, in.readLong());

                in.seek(text);
                assertEquals("halfway", in.readString(), "after seeking back");
                in.seek(0);
                assertEquals(numbers[0], in.readVInt(), "after seeking to the start");
            }
        }
    }

    @Test
    void readingPastTheEndIsAnError() throws IOException {
        Path path = dir.resolve("short");
        try (FileOut out = FileOut.create(path)) {
            out.writeInt(7);
            out.finish();
        }
        try (IndexFile file = IndexFile.open(path)) {
            FileIn in = file.cursor(2);
            in.seek(file.length());
            assertThrows(CorruptIndexException.class, in::readByte);
            assertThrows(CorruptIndexException.class, () -> in.seek(file.length() + 1));
            assertThrows(CorruptIndexException.class, () -> file.read(file.length() - 2, 3));
        }
    }
}
