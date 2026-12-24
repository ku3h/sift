package io.github.ku3h.sift;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.IndexWriter;
import io.github.ku3h.sift.search.Snippet;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Runs the command line as a person would, against a small site served on this machine. */
@Timeout(60)
class MainTest {
    @TempDir
    Path dir;

    private record Run(int status, String out, String err) {
    }

    private static Run run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int status = Main.run(args, new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8));
        // Windows ends printed lines with \r\n; the checks below are written with \n
        return new Run(status, out.toString(UTF_8).replace("\r\n", "\n"), err.toString(UTF_8).replace("\r\n", "\n"));
    }

    private static boolean hasLine(String text, String regex) {
        return text.lines().anyMatch(line -> line.matches(regex));
    }

    private static String withoutTimings(String text) {
        return text.replaceAll("\\((\\d+ ms|[\\d.]+ s)\\)", "(time)");
    }

    @Test
    void crawlsSearchesAndRebuildsFromTheWarcFile() throws IOException {
        Map<String, String> pages = Map.of(
                "/robots.txt", "User-agent: *\nDisallow: /drafts/\n",
                "/", "<title>Kitchen</title><p>Recipes from a small kitchen.</p><a href=pie>pie</a> <a href=soup>soup</a> <a href=drafts/cake>cake</a>",
                "/pie", "<title>Apple pie</title><p>Apples, butter, flour and a hot oven.</p>",
                "/soup", "<title>Tomato soup</title><p>Tomatoes, onions, a few apples and a slow simmer.</p>");
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String page = pages.get(path);
            byte[] body = (page == null ? "not found" : page).getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", path.endsWith(".txt") ? "text/plain" : "text/html");
            exchange.sendResponseHeaders(page == null ? 404 : 200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            String site = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            Path index = dir.resolve("index");
            Path warc = dir.resolve("kitchen.warc.gz");

            Run crawl = run("crawl", index.toString(), site, "--warc", warc.toString(), "--delay", "0.01");
            assertEquals(0, crawl.status(), crawl.err());
            assertTrue(crawl.err().startsWith("Crawling " + site + " into " + index + ", saving every response to " + warc), crawl.err());
            assertTrue(hasLine(crawl.out(), "\\s+fetched\\s+3") && hasLine(crawl.out(), "\\s+indexed\\s+3"), crawl.out());
            assertTrue(hasLine(crawl.out(), "\\s+blocked\\s+1 .*robots.txt"), crawl.out());

            Run search = run("search", index.toString(), "apples");
            assertEquals(0, search.status(), search.err());
            assertTrue(search.out().startsWith("2 pages for \"apples\" ("), search.out());
            assertTrue(search.out().contains("\n 1. Apple pie  (") && search.out().contains("\n    " + site + "pie\n"), search.out());
            assertTrue(search.out().contains("\n 2. Tomato soup  ("), search.out());
            assertTrue(search.out().contains("    Apples, butter, flour and a hot oven.\n"), "each result shows its snippet");
            assertFalse(search.out().contains("\033["), "no bold when the output isn't a terminal");
            assertTrue(run("search", index.toString(), "title:apples").out().startsWith("1 page for \"title:apples\" ("));
            assertTrue(run("search", index.toString(), "\"apple pie\" OR soup").out().startsWith("3 pages for \"apple pie\" OR soup ("), "the pie and soup pages, and the home page, which links to the soup");

            Path again = dir.resolve("again");
            Run reindex = run("reindex", again.toString(), warc.toString());
            assertEquals(0, reindex.status(), reindex.err());
            assertTrue(hasLine(reindex.out(), "\\s+indexed\\s+3"), reindex.out());
            assertEquals(withoutTimings(search.out()), withoutTimings(run("search", again.toString(), "apples").out()),
                    "the index rebuilt from the WARC file answers the same");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void explainsWhatWentWrong() throws IOException {
        Run nothing = run();
        assertEquals(2, nothing.status());
        assertTrue(nothing.err().startsWith("Usage:"));
        Run help = run("--help");
        assertEquals(0, help.status());
        assertTrue(help.out().startsWith("Usage:"));

        Run unknown = run("index", "x");
        assertEquals(2, unknown.status());
        assertTrue(unknown.err().startsWith("sift: there's no command called index\n"), unknown.err());
        String seed = "http://example.com/";
        String folder = dir.resolve("never").toString();
        assertTrue(run("crawl", folder).err().startsWith("sift: crawl needs an index folder and at least one address"));
        assertTrue(run("crawl", folder, "ftp://example.com/").err().contains("ftp://example.com/ isn't a web address"));
        assertTrue(run("crawl", folder, seed, "--max-pages", "lots").err().contains("--max-pages must be a whole number, not lots"));
        assertTrue(run("crawl", folder, seed, "--max-pages", "0").err().contains("limits must be positive"));
        assertTrue(run("crawl", folder, seed, "--delay", "-1").err().contains("--delay must be between 0 and 3600 seconds"));
        assertTrue(run("crawl", folder, seed, "--colour", "red").err().contains("there's no option --colour here"));
        assertTrue(run("search", folder, "q", "--limit").err().contains("--limit needs a value"));
        assertFalse(Files.exists(dir.resolve("never")), "a command with a mistake does nothing");

        Run missing = run("search", folder, "anything");
        assertEquals(1, missing.status());
        assertEquals("sift: there's no index at " + folder + "\n", missing.err());
        assertEquals("sift: there's no index at " + dir + "\n", run("search", dir.toString(), "anything").err(),
                "a folder that holds no index");
        Run noWarc = run("reindex", dir.resolve("index").toString(), dir.resolve("missing.warc.gz").toString());
        assertEquals(1, noWarc.status());
        assertEquals("sift: there's no file at " + dir.resolve("missing.warc.gz") + "\n", noWarc.err());
        assertFalse(Files.exists(dir.resolve("index")), "no index made for nothing");
    }

    @Test
    void saysSoWhenTheIndexIsDamaged() throws IOException {
        Path index = dir.resolve("index");
        String words = "apple pie tart oven flour butter golden crumble baking sugar salt water bread dough crust cream";
        try (IndexWriter writer = IndexWriter.open(index, Analyzer.english())) {
            for (int i = 0; i < 300; i++) writer.update(new Document("https://example.com/" + i, "Page " + i, words + " " + i));
            writer.commit();
        }
        // The middle of the postings file overwritten: the header and footer still look right, so it opens.
        Path postings = index.resolve("seg0.post");
        byte[] bytes = Files.readAllBytes(postings);
        java.util.Arrays.fill(bytes, bytes.length / 3, 2 * bytes.length / 3, (byte) 0xFF);
        Files.write(postings, bytes);
        Run run = run("search", index.toString(), String.join(" OR ", words.split(" ")));
        assertEquals(1, run.status(), run.err());
        assertTrue(run.err().startsWith("sift: the index is damaged: "), run.err());
        assertEquals(1, run.err().lines().count(), "one line, not a stack trace: " + run.err());
    }

    @Test
    void wrapsSnippetsAndMarksTheirWords() {
        Snippet snippet = new Snippet("one two three four five six", List.of(new Snippet.Highlight(4, 7), new Snippet.Highlight(14, 18)));
        assertEquals("one two\nthree four\nfive six", Main.wrap(snippet, 10, false));
        assertEquals("one \033[1mtwo\033[0m three \033[1mfour\033[0m five six", Main.wrap(snippet, 80, true));
        assertEquals("unbreakable-very-long-word\nend", Main.wrap(new Snippet("unbreakable-very-long-word end", List.of()), 10, false));
    }

    @Test
    void serveNeedsAnIndexAndAPortThatExists() {
        assertTrue(run("serve").err().startsWith("sift: serve needs one index folder"));
        assertTrue(run("serve", dir.toString(), "--port", "70000").err().startsWith("sift: --port must be from 0 to 65535"));
        Run none = run("serve", dir.toString(), "--port", "0");
        assertEquals(1, none.status());
        assertEquals("sift: there's no index at " + dir + "\n", none.err());
    }

    @Test
    void serveSaysWhichAddressItCouldNotUse() throws Exception {
        Path index = dir.resolve("index");
        try (IndexWriter writer = IndexWriter.open(index, Analyzer.english())) {
            writer.update(new Document("https://example.com/", "Home", "A page."));
            writer.commit();
        }
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Run run = run("serve", index.toString(), "--port", Integer.toString(taken.getLocalPort()));
            assertEquals(1, run.status());
            assertTrue(run.err().startsWith("sift: can't listen on 127.0.0.1:" + taken.getLocalPort() + ": "), run.err());
        }
    }

    @Test
    void saysHowLongThingsTook() {
        assertEquals("840 ms", Main.time(Duration.ofMillis(840)));
        assertEquals("4.2 s", Main.time(Duration.ofMillis(4210)));
        assertEquals("3 min 5 s", Main.time(Duration.ofSeconds(185)));
    }
}
