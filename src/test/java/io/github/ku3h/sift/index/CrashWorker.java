package io.github.ku3h.sift.index;

import io.github.ku3h.sift.analysis.Analyzer;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * The program {@link CrashTest} starts and kills. It works through a fixed list of operations on an index,
 * committing after random batches, and prints {@code acked N} once each commit has returned: a promise that the
 * first N operations are on disk.
 *
 * <p>Operation n adds page {@code doc-n}; every 4th also replaces {@code doc-(n-2)}, and every 6th deletes
 * {@code doc-(n-1)}. Each page's text starts with {@code op} and the number of the operation that wrote it, so the
 * index itself says how far it got.
 */
public final class CrashWorker {
    private CrashWorker() {
    }

    /** Arguments: the index directory, how many operations are already committed, and a random seed. */
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        int done = Integer.parseInt(args[1]);
        Random random = new Random(Long.parseLong(args[2]));
        // Tiny segments and merges of three, so flushes and merges are under way whenever the kill lands.
        try (IndexWriter writer = IndexWriter.open(dir, Analyzer.english(), new IndexWriter.Config(400, 3))) {
            int batch = 0;
            for (int n = done + 1; n <= done + 1_000_000; n++) {
                writer.add(page(n, n));
                if (n % 4 == 0) writer.update(page(n - 2, n));
                if (n % 6 == 0) writer.delete("doc-" + (n - 1));
                if (++batch >= 1 + random.nextInt(30)) {
                    if (random.nextInt(40) == 0) writer.forceMerge();
                    writer.commit();
                    System.out.println("acked " + n);
                    System.out.flush();
                    batch = 0;
                }
            }
        }
    }

    /** Page {@code doc-id} as operation {@code op} writes it. */
    static Document page(int id, int op) {
        StringBuilder body = new StringBuilder("op" + op);
        Random words = new Random(op);
        for (int i = words.nextInt(5, 40); i > 0; i--) body.append(' ').append("w").append(words.nextInt(200));
        return new Document("doc-" + id, "Page " + id, body.toString());
    }

    /** The live pages after the first {@code ops} operations: each URL and the operation that last wrote it. */
    static Map<String, Integer> expected(int ops) {
        Map<String, Integer> live = new TreeMap<>();
        for (int n = 1; n <= ops; n++) {
            live.put("doc-" + n, n);
            if (n % 4 == 0) live.put("doc-" + (n - 2), n);
            if (n % 6 == 0) live.remove("doc-" + (n - 1));
        }
        return live;
    }
}
