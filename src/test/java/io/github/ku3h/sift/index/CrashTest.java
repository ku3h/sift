package io.github.ku3h.sift.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.ku3h.sift.search.Bm25;
import io.github.ku3h.sift.search.Hit;
import io.github.ku3h.sift.search.QueryParser;
import io.github.ku3h.sift.search.Searcher;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Kills a writer at random moments, over and over, and checks after each kill that the index opens, passes its
 * checksums, and holds exactly what some commit at or after the last acknowledged one held: nothing acknowledged
 * lost, nothing half done, no page twice.
 *
 * <p>A killed process can't lose what it handed to the operating system, so this tests the commit protocol and
 * recovery, not what reaches the platters in a power cut; that part rests on fsync. Twenty kills by default; run
 * more with {@code -Dsift.crashRuns=500}.
 */
class CrashTest {
    private static final Pattern ACK = Pattern.compile("acked (\\d+)");
    private static final Pattern OP = Pattern.compile("^op(\\d+) ");

    @TempDir
    Path tmp;

    @Test
    @Timeout(value = 15, unit = TimeUnit.MINUTES)
    void everyAcknowledgedPageSurvivesAKill() throws Exception {
        int runs = Integer.getInteger("sift.crashRuns", 20);
        long seed = Long.getLong("sift.crashSeed", System.nanoTime());
        Random random = new Random(seed);
        Path index = tmp.resolve("index");
        Path logs = Files.createDirectory(tmp.resolve("logs"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = Path.of(CrashWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + File.pathSeparator
                + Path.of(IndexWriter.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        int committed = 0;
        int acknowledged = 0;
        for (int run = 1; run <= runs; run++) {
            String context = "seed " + seed + ", run " + run;
            Path out = logs.resolve(run + ".out");
            Path err = logs.resolve(run + ".err");
            Process worker = new ProcessBuilder(java, "-Xmx256m", "-cp", classpath, CrashWorker.class.getName(),
                    index.toString(), Integer.toString(committed), Long.toString(random.nextLong()))
                    .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
            boolean exited = worker.waitFor(200 + random.nextInt(1800), TimeUnit.MILLISECONDS);
            if (exited) fail("the worker stopped on its own (" + context + "):\n" + Files.readString(err));
            worker.destroyForcibly();
            assertTrue(worker.waitFor(30, TimeUnit.SECONDS), "the worker didn't die");

            Matcher acks = ACK.matcher(Files.readString(out));
            while (acks.find()) acknowledged = Math.max(acknowledged, Integer.parseInt(acks.group(1)));
            committed = check(index, acknowledged, committed, context);
        }
        assertTrue(committed > 0, "no commit ever finished, so nothing was tested (" + seed + ")");
    }

    /** Checks the index after a kill and returns how many operations it holds. */
    private static int check(Path dir, int acknowledged, int before, String context) throws Exception {
        try (DiskIndex index = DiskIndex.open(dir)) {
            index.verify();
            Map<String, Integer> found = new TreeMap<>();
            for (int doc = 0; doc < index.docCount(); doc++) {
                if (index.isDeleted(doc)) continue;
                Document page = index.document(doc);
                Matcher op = OP.matcher(page.body());
                assertTrue(op.find(), page.body());
                Integer twice = found.put(page.url(), Integer.parseInt(op.group(1)));
                assertEquals(null, twice, page.url() + " is in the index twice (" + context + ")");
            }
            int ops = found.values().stream().mapToInt(Integer::intValue).max().orElse(0);
            assertTrue(ops >= acknowledged, ops + " operations in the index, but " + acknowledged + " acknowledged (" + context + ")");
            assertTrue(ops >= before, "the index went back from " + before + " to " + ops + " operations (" + context + ")");
            assertEquals(CrashWorker.expected(ops), found, "not the state after " + ops + " operations (" + context + ")");

            // Searches agree with the stored pages: the latest version of a few pages, found by their text.
            Searcher searcher = new Searcher(index, Bm25.DEFAULT);
            QueryParser parser = new QueryParser(Corpus.ENGLISH);
            for (Map.Entry<String, Integer> page : found.entrySet().stream().limit(25).toList()) {
                List<Hit> hits = searcher.search(parser.parse("op" + page.getValue()), 10).hits();
                boolean foundIt = hits.stream().anyMatch(hit -> index.document(hit.doc()).url().equals(page.getKey()));
                assertTrue(foundIt, "op" + page.getValue() + " doesn't find " + page.getKey() + " (" + context + ")");
            }
            return ops;
        }
    }
}
