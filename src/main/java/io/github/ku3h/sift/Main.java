package io.github.ku3h.sift;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.crawl.Crawler;
import io.github.ku3h.sift.crawl.Url;
import io.github.ku3h.sift.crawl.WarcReader;
import io.github.ku3h.sift.crawl.WarcWriter;
import io.github.ku3h.sift.index.DiskIndex;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.IndexWriter;
import io.github.ku3h.sift.search.Bm25;
import io.github.ku3h.sift.search.Hit;
import io.github.ku3h.sift.search.Query;
import io.github.ku3h.sift.search.QueryParser;
import io.github.ku3h.sift.search.Results;
import io.github.ku3h.sift.search.Searcher;
import io.github.ku3h.sift.search.Snippet;
import io.github.ku3h.sift.search.Snippets;
import io.github.ku3h.sift.server.SearchServer;
import io.github.ku3h.sift.store.CorruptIndexException;
import java.io.Console;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Sift's command line: crawl sites into an index, rebuild an index from saved pages, search it, and serve it. */
public final class Main {
    static final String USAGE = """
            Usage:
              sift crawl <index> <url>... [--warc <file>] [--max-pages <n>] [--max-depth <n>] [--delay <seconds>]
              sift reindex <index> <warc file>...
              sift search <index> <query> [--limit <n>]
              sift serve <index> [--port <n>] [--host <address>]

            crawl     Crawls the sites the addresses are on, politely, into the index folder <index>.
                      --warc saves every response in a new WARC file, so the index can be rebuilt without crawling.
                      Ctrl+C stops the crawl and keeps what it has.
            reindex   Indexes the pages saved in WARC files.
            search    Finds the pages that match, best first. Every word is required unless joined with OR;
                      -word leaves pages out, "two words" matches a phrase and title:word looks in titles only.
            serve     Serves a search page and a JSON API (/search?q=...) on port 8080 of this machine only,
                      unless --host says otherwise. A new commit to the index is picked up as it lands.
            """;

    /** A mistake in the command, explained in the message. */
    private static final class UsageException extends Exception {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    private Main() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /** Runs one command and returns the exit status: 0 if it worked, 1 if it failed, 2 if the command was wrong. */
    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0 || Set.of("-h", "--help", "help").contains(args[0])) {
            (args.length == 0 ? err : out).print(USAGE);
            return args.length == 0 ? 2 : 0;
        }
        List<String> words = new ArrayList<>();
        Map<String, String> options = new HashMap<>();
        try {
            for (int i = 1; i < args.length; i++) {
                if (args[i].startsWith("--")) {
                    if (i + 1 == args.length) throw new UsageException(args[i] + " needs a value");
                    options.put(args[i], args[++i]);
                } else {
                    words.add(args[i]);
                }
            }
            switch (args[0]) {
                case "crawl" -> crawl(words, options, out, err);
                case "reindex" -> reindex(words, options, out, err);
                case "search" -> search(words, options, out);
                case "serve" -> serve(words, options, out);
                default -> throw new UsageException("there's no command called " + args[0]);
            }
            return 0;
        } catch (UsageException e) {
            err.println("sift: " + e.getMessage());
            err.println();
            err.print(USAGE);
            return 2;
        } catch (CorruptIndexException e) {
            err.println("sift: the index is damaged: " + e.getMessage());
            return 1;
        } catch (IOException e) {
            err.println("sift: " + e.getMessage());
            return 1;
        } catch (UncheckedIOException e) { // what reads that can't throw IOException throw instead
            IOException cause = e.getCause();
            err.println(cause instanceof CorruptIndexException ? "sift: the index is damaged: " + cause.getMessage() : "sift: " + cause.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("sift: interrupted");
            return 1;
        }
    }

    private static void crawl(List<String> words, Map<String, String> options, PrintStream out, PrintStream err)
            throws UsageException, IOException, InterruptedException {
        allow(options, "--warc", "--max-pages", "--max-depth", "--delay");
        if (words.size() < 2) throw new UsageException("crawl needs an index folder and at least one address");
        Path index = Path.of(words.getFirst());
        List<Url> seeds = new ArrayList<>();
        for (String word : words.subList(1, words.size())) {
            Url seed = Url.tryParse(word);
            if (seed == null || !(seed.scheme().equals("http") || seed.scheme().equals("https"))) {
                throw new UsageException(word + " isn't a web address (http:// or https://)");
            }
            seeds.add(seed);
        }
        Crawler.Config config = Crawler.Config.of(seeds);
        try {
            if (options.containsKey("--max-pages")) config = config.withMaxPages(number(options, "--max-pages"));
            if (options.containsKey("--max-depth")) config = config.withMaxDepth(number(options, "--max-depth"));
            if (options.containsKey("--delay")) config = config.withDelay(seconds(options.get("--delay")));
        } catch (IllegalArgumentException e) {
            throw new UsageException(e.getMessage());
        }
        Path warcFile = options.containsKey("--warc") ? Path.of(options.get("--warc")) : null;

        try (IndexWriter writer = IndexWriter.open(index, Analyzer.english());
             WarcWriter warc = warcFile == null ? null : WarcWriter.create(warcFile, Map.of("software", Crawler.USER_AGENT))) {
            Crawler crawler = new Crawler(config, writer, warc);
            CountDownLatch finished = new CountDownLatch(1);
            Thread onCtrlC = new Thread(() -> {
                crawler.stop();
                try { // let the requests already out finish, and the index commit, before the JVM goes
                    finished.await(2, TimeUnit.MINUTES);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Thread progress = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Thread.sleep(Duration.ofSeconds(10));
                        Crawler.Report so = crawler.progress();
                        err.printf(Locale.ROOT, "  %,d fetched, %,d indexed (%s)%n", so.fetched(), so.indexed(), time(so.took()));
                    }
                } catch (InterruptedException e) {
                    // done
                }
            });
            Runtime.getRuntime().addShutdownHook(onCtrlC);
            try {
                err.printf(Locale.ROOT, "Crawling %s into %s%s. Ctrl+C stops it and keeps what it has.%n",
                        seeds.size() == 1 ? seeds.getFirst() : seeds.size() + " sites", index,
                        warcFile == null ? "" : ", saving every response to " + warcFile);
                Crawler.Report report = crawler.run();
                out.printf(Locale.ROOT, "Crawled in %s.%n", time(report.took()));
                print(report, out);
            } finally {
                progress.interrupt();
                finished.countDown();
                try {
                    Runtime.getRuntime().removeShutdownHook(onCtrlC);
                } catch (IllegalStateException e) {
                    // the JVM is already shutting down, after Ctrl+C
                }
            }
        }
    }

    private static void reindex(List<String> words, Map<String, String> options, PrintStream out, PrintStream err)
            throws UsageException, IOException {
        allow(options);
        if (words.size() < 2) throw new UsageException("reindex needs an index folder and at least one WARC file");
        Path index = Path.of(words.getFirst());
        List<Path> files = words.subList(1, words.size()).stream().map(Path::of).toList();
        for (Path file : files) {
            if (!Files.isRegularFile(file)) throw new IOException("there's no file at " + file);
        }
        try (IndexWriter writer = IndexWriter.open(index, Analyzer.english())) {
            for (Path file : files) {
                try (WarcReader reader = WarcReader.open(file)) {
                    Crawler.Report report = Crawler.reindex(writer, reader);
                    writer.commit();
                    out.printf(Locale.ROOT, "Read %s in %s.%n", file, time(report.took()));
                    print(report, out);
                    if (reader.damaged()) {
                        err.printf(Locale.ROOT, "sift: %s ends in a damaged record, as a crash can leave it; everything before it was read%n",
                                file);
                    }
                }
            }
        }
    }

    private static void search(List<String> words, Map<String, String> options, PrintStream out)
            throws UsageException, IOException {
        allow(options, "--limit");
        if (words.size() < 2) throw new UsageException("search needs an index folder and a query");
        Path index = Path.of(words.getFirst());
        String query = String.join(" ", words.subList(1, words.size()));
        int limit = options.containsKey("--limit") ? number(options, "--limit") : 10;
        if (limit < 1) throw new UsageException("--limit must be at least 1");
        try (DiskIndex reader = DiskIndex.open(index)) {
            if (reader.generation() == 0) throw new IOException("there's no index at " + index);
            long start = System.nanoTime();
            Query parsed = new QueryParser(Analyzer.english()).parse(query);
            Results results = new Searcher(reader, Bm25.DEFAULT).search(parsed, limit);
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            int total = results.totalMatches();
            String count = !results.exact() ? String.format(Locale.ROOT, "At least %,d pages", total)
                    : total == 1 ? "1 page" : String.format(Locale.ROOT, "%,d pages", total);
            String shown = query.contains("\"") ? query : "\"" + query + "\"";
            out.printf(Locale.ROOT, "%s for %s (%s)%n", count, shown, time(took));
            Snippets snippets = new Snippets(Analyzer.english());
            boolean bold = isTerminal(out);
            int rank = 0;
            for (Hit hit : results.hits()) {
                Document page = reader.document(hit.doc());
                String title = page.title().isBlank() ? page.url() : page.title();
                out.printf(Locale.ROOT, "%n%2d. %s  (%.2f)%n    %s%n", ++rank, title, hit.score(), page.url());
                String snippet = wrap(snippets.snippet(page.body(), parsed), 92, bold);
                if (!snippet.isEmpty()) snippet.lines().forEach(line -> out.println("    " + line));
            }
        }
    }

    private static void serve(List<String> words, Map<String, String> options, PrintStream out)
            throws UsageException, IOException, InterruptedException {
        allow(options, "--port", "--host");
        if (words.size() != 1) throw new UsageException("serve needs one index folder");
        Path index = Path.of(words.getFirst());
        int port = options.containsKey("--port") ? number(options, "--port") : 8080;
        if (port < 0 || port > 65535) throw new UsageException("--port must be from 0 to 65535");
        String host = options.getOrDefault("--host", "127.0.0.1");
        InetSocketAddress address = new InetSocketAddress(host, port);
        if (address.isUnresolved()) throw new UsageException("can't find the address " + host);
        String shown = host.contains(":") ? "[" + host + "]" : host;
        SearchServer server;
        try {
            server = SearchServer.start(index, address);
        } catch (BindException e) { // the port is taken, or the address isn't this machine's
            throw new IOException("can't listen on " + shown + ":" + port + ": " + e.getMessage(), e);
        }
        try {
            CountDownLatch stopped = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.close(); // lets the searches already running finish
                stopped.countDown();
            }));
            out.printf(Locale.ROOT, "Searching %s at http://%s:%d/  (Ctrl+C stops it)%n", index, shown, server.address().getPort());
            stopped.await();
        } finally {
            server.close(); // closing twice does nothing
        }
    }

    /** Whether text sent to {@code out} lands on a person's terminal, where bold can be shown. */
    private static boolean isTerminal(PrintStream out) {
        Console console = System.console();
        if (out != System.out || console == null || System.getenv("NO_COLOR") != null) return false;
        try { // Java 22 and later hand out a console even when the output goes to a file, and say so here
            return (Boolean) Console.class.getMethod("isTerminal").invoke(console);
        } catch (ReflectiveOperationException e) {
            return true; // Java 21 only has a console on a terminal
        }
    }

    /** A snippet wrapped at {@code width} columns, its marked words in bold if {@code bold}. */
    static String wrap(Snippet snippet, int width, boolean bold) {
        String text = snippet.text();
        List<Snippet.Highlight> marks = snippet.highlights();
        StringBuilder out = new StringBuilder();
        int column = 0;
        int mark = 0;
        for (int start = 0; start < text.length(); ) {
            int end = text.indexOf(' ', start);
            if (end < 0) end = text.length();
            if (end > start) {
                if (column > 0 && column + 1 + end - start > width) {
                    out.append('\n');
                    column = 0;
                } else if (column > 0) {
                    out.append(' ');
                    column++;
                }
                for (int at = start; at < end; at++) {
                    while (mark < marks.size() && marks.get(mark).end() <= at) mark++;
                    boolean marked = mark < marks.size();
                    if (bold && marked && marks.get(mark).start() == at) out.append("\033[1m");
                    out.append(text.charAt(at));
                    if (bold && marked && marks.get(mark).end() == at + 1) out.append("\033[0m");
                }
                column += end - start;
            }
            start = end + 1;
        }
        return out.toString();
    }

    private static void print(Crawler.Report report, PrintStream out) {
        out.printf(Locale.ROOT, "  fetched     %,7d%n", report.fetched());
        out.printf(Locale.ROOT, "  indexed     %,7d%n", report.indexed());
        out.printf(Locale.ROOT, "  duplicates  %,7d   near copies of pages already indexed%n", report.duplicates());
        if (report.blocked() > 0) out.printf(Locale.ROOT, "  blocked     %,7d   not allowed by robots.txt%n", report.blocked());
        out.printf(Locale.ROOT, "  redirects   %,7d%n", report.redirects());
        out.printf(Locale.ROOT, "  skipped     %,7d   not HTML, not found, no text, or asked not to be indexed%n", report.skipped());
        out.printf(Locale.ROOT, "  failed      %,7d   no answer in time, no connection, or unreadable%n", report.failed());
    }

    private static void allow(Map<String, String> options, String... allowed) throws UsageException {
        for (String option : options.keySet()) {
            if (!List.of(allowed).contains(option)) throw new UsageException("there's no option " + option + " here");
        }
    }

    private static int number(Map<String, String> options, String option) throws UsageException {
        try {
            return Integer.parseInt(options.get(option));
        } catch (NumberFormatException e) {
            throw new UsageException(option + " must be a whole number, not " + options.get(option));
        }
    }

    private static Duration seconds(String value) throws UsageException {
        try {
            double seconds = Double.parseDouble(value);
            if (!(seconds >= 0) || seconds > 3600) throw new UsageException("--delay must be between 0 and 3600 seconds");
            return Duration.ofMillis(Math.round(seconds * 1000));
        } catch (NumberFormatException e) {
            throw new UsageException("--delay must be a number of seconds, not " + value);
        }
    }

    /** A duration the way a person would say it: 840 ms, 4.2 s, 3 min 5 s. */
    static String time(Duration duration) {
        long millis = duration.toMillis();
        if (millis < 1000) return millis + " ms";
        if (millis < 60_000) return String.format(Locale.ROOT, "%.1f s", millis / 1000.0);
        return String.format(Locale.ROOT, "%d min %d s", millis / 60_000, millis / 1000 % 60);
    }
}
