package io.github.ku3h.sift.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SortedTableTest {
    @TempDir
    Path dir;

    private static byte[] utf8(String text) {
        return text.getBytes(UTF_8);
    }

    /** Writes the keys with "value of KEY" as each value, and opens the result. */
    private IndexFile write(List<String> keys) throws IOException {
        Path path = dir.resolve("table" + keys.size());
        try (FileOut out = FileOut.create(path)) {
            FileFormat.writeHeader(out, "table", 1);
            SortedTableWriter writer = new SortedTableWriter(out);
            for (String key : keys) writer.add(utf8(key), utf8("value of " + key));
            writer.finish();
            out.finish();
        }
        return IndexFile.open(path);
    }

    private static String value(BytesIn in) throws IOException {
        byte[] bytes = new byte[(int) in.length()];
        in.readBytes(bytes, 0, bytes.length);
        return new String(bytes, UTF_8);
    }

    @Test
    void findsEveryKeyAndNothingElse() throws IOException {
        Random random = new Random(7);
        TreeSet<String> words = new TreeSet<>();
        while (words.size() < 1000) {
            StringBuilder word = new StringBuilder();
            for (int i = random.nextInt(1, 9); i > 0; i--) word.append((char) ('a' + random.nextInt(6)));
            words.add(word.toString());
        }
        List<String> keys = new ArrayList<>(words);
        try (IndexFile file = write(keys)) {
            SortedTable table = SortedTable.open(file);
            assertEquals(1000, table.size());
            for (String key : keys) assertEquals("value of " + key, value(table.get(utf8(key))), key);
            for (String absent : List.of("", "A", "zzz", keys.getFirst() + "z", "g", "aaaaaaaaaa")) {
                if (!words.contains(absent)) assertNull(table.get(utf8(absent)), absent);
            }
            // A key that is a prefix of a stored one, or extends one, is a different key.
            String stored = keys.stream().filter(k -> k.length() > 3).findFirst().orElseThrow();
            if (!words.contains(stored.substring(0, 2))) assertNull(table.get(utf8(stored.substring(0, 2))));
            if (!words.contains(stored + "f")) assertNull(table.get(utf8(stored + "f")));
        }
    }

    @Test
    void walksKeysInOrder() throws IOException {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 130; i++) keys.add("key%04d".formatted(i));
        try (IndexFile file = write(keys)) {
            SortedTable.Cursor cursor = SortedTable.open(file).cursor();
            for (String key : keys) {
                assertTrue(cursor.next());
                assertArrayEquals(utf8(key), cursor.key());
                assertEquals("value of " + key, value(cursor.value()));
            }
            assertFalse(cursor.next());
            assertFalse(cursor.next(), "stays finished");
        }
    }

    @Test
    void handlesBlockEdges() throws IOException {
        for (int count : new int[] {1, 63, 64, 65, 128, 129}) {
            List<String> keys = new ArrayList<>();
            for (int i = 0; i < count; i++) keys.add("k" + (char) ('A' + i / 26) + (char) ('a' + i % 26));
            try (IndexFile file = write(keys)) {
                SortedTable table = SortedTable.open(file);
                for (String key : keys) assertEquals("value of " + key, value(table.get(utf8(key))), count + " keys");
                assertNull(table.get(utf8("k")), "before the first block");
                assertNull(table.get(utf8("l")), "after the last block");
            }
        }
    }

    @Test
    void anEmptyTableHasNoKeys() throws IOException {
        try (IndexFile file = write(List.of())) {
            SortedTable table = SortedTable.open(file);
            assertEquals(0, table.size());
            assertNull(table.get(utf8("anything")));
            assertFalse(table.cursor().next());
        }
    }

    @Test
    void ordersKeysByUnsignedBytes() throws IOException {
        // UTF-8 bytes sort the way code points do: z (U+007A), é (U+00E9), 日 (U+65E5), 🚀 (U+1F680).
        List<String> keys = List.of("z", "é", "日", "🚀");
        try (IndexFile file = write(keys)) {
            SortedTable table = SortedTable.open(file);
            for (String key : keys) assertEquals("value of " + key, value(table.get(utf8(key))));
        }
    }

    @Test
    void refusesKeysOutOfOrder() throws IOException {
        try (FileOut out = FileOut.create(dir.resolve("bad"))) {
            SortedTableWriter writer = new SortedTableWriter(out);
            writer.add(utf8("b"), new byte[0]);
            assertThrows(IllegalArgumentException.class, () -> writer.add(utf8("a"), new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> writer.add(utf8("b"), new byte[0]), "repeats too");
        }
    }

    @Test
    void storesValuesOfAnySize() throws IOException {
        Path path = dir.resolve("values");
        byte[] big = new byte[100_000];
        Arrays.fill(big, (byte) 7);
        try (FileOut out = FileOut.create(path)) {
            SortedTableWriter writer = new SortedTableWriter(out);
            writer.add(utf8("big"), big);
            writer.add(utf8("empty"), new byte[0]);
            writer.finish();
            out.finish();
        }
        try (IndexFile file = IndexFile.open(path)) {
            SortedTable table = SortedTable.open(file);
            assertEquals(100_000, table.get(utf8("big")).length());
            assertEquals(0, table.get(utf8("empty")).length());
        }
    }
}
