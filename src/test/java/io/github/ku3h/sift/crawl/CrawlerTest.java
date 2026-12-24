package io.github.ku3h.sift.crawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.DiskIndex;
import io.github.ku3h.sift.index.IndexWriter;
import io.github.ku3h.sift.search.Bm25;
import io.github.ku3h.sift.search.QueryParser;
import io.github.ku3h.sift.search.Searcher;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Crawls small sites served on this machine. Nothing here touches the real web. */
@Timeout(60)
class CrawlerTest {
    @TempDir
    Path dir;

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException, InterruptedException;
    }

    /** One request: when the server got it, when it started answering, and who asked. */
    private record Hit(String path, long start, long end, String userAgent) {
    }

    /** A web site on this machine that remembers every request it gets. */
    private static final class Site implements AutoCloseable {
        final Map<String, Handler> pages = new ConcurrentHashMap<>();
        final List<Hit> hits = new ArrayList<>();
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpServer server;

        Site() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                long start = System.nanoTime();
                String query = exchange.getRequestURI().getRawQuery();
                String path = exchange.getRequestURI().getRawPath() + (query == null ? "" : "?" + query);
                try {
                    Handler handler = pages.get(path);
                    if (handler == null) send(exchange, 404, "text/html", "<p>not found</p>");
                    else handler.handle(exchange);
                } catch (IOException | InterruptedException e) {
                    // the crawler hung up: a cut-off page, or a timeout
                } finally {
                    long end = exchange.getAttribute("answered") instanceof Long answered ? answered : System.nanoTime();
                    synchronized (hits) {
                        hits.add(new Hit(path, start, end, exchange.getRequestHeaders().getFirst("User-Agent")));
                    }
                    exchange.close();
                }
            });
            server.start();
        }

        String url(String path) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + path;
        }

        Site page(String path, String html) {
            pages.put(path, exchange -> send(exchange, 200, "text/html; charset=utf-8", html));
            return this;
        }

        List<Hit> hits() {
            synchronized (hits) {
                List<Hit> sorted = new ArrayList<>(hits);
                sorted.sort(Comparator.comparingLong(Hit::start));
                return sorted;
            }
        }

        List<String> paths() {
            return hits().stream().map(Hit::path).toList();
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        send(exchange, status, type, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        // the crawler can't have the answer before this, so a gap measured from here is never longer than the real one
        exchange.setAttribute("answered", System.nanoTime());
        if (type != null) exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private static String words(String topic, int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) text.append(topic).append(i % 37).append(' ').append("plain").append(i).append(' ');
        return text.toString();
    }

    private IndexWriter writer() throws IOException {
        return IndexWriter.open(dir.resolve("index"), Analyzer.english());
    }

    private List<String> search(String query) throws IOException {
        try (DiskIndex index = DiskIndex.open(dir.resolve("index"))) {
            Searcher searcher = new Searcher(index, Bm25.DEFAULT);
            return searcher.search(new QueryParser(Analyzer.english()).parse(query), 20).hits().stream()
                    .map(hit -> index.document(hit.doc()).url()).toList();
        }
    }

    private static Crawler.Config config(Site site) {
        return Crawler.Config.of(List.of(Url.parse(site.url("/")))).withDelay(Duration.ofMillis(30))
                .withTimeout(Duration.ofMillis(800));
    }

    /** Requests to one site never overlap, and each starts at least {@code gap} after the one before was answered. */
    private static void assertPolite(List<Hit> hits, Duration gap) {
        for (int i = 1; i < hits.size(); i++) {
            long waited = hits.get(i).start() - hits.get(i - 1).end();
            assertTrue(waited >= gap.toNanos(), hits.get(i).path() + " came " + waited / 1_000 + " µs after "
                    + hits.get(i - 1).path());
        }
    }

    @Test
    void crawlsASitePolitelyAndIndexesWhatItShould() throws Exception {
        try (Site site = new Site()) {
            String apples = words("apple", 1000); // long enough that a one-word edit is a near-duplicate
            site.page("/robots.txt", "User-agent: *\nDisallow: /private/\n\nUser-agent: Siftbot\nDisallow: /private/\nDisallow: /secret.html\n");
            site.page("/", """
                    <title>Fruit</title><p>Welcome to the fruit site.</p>
                    <a href="a.html">a</a> <a href="/b.html">b</a> <a href="private/x.html">private</a>
                    <a href="secret.html">secret</a> <a href="/redirect">moved</a> <a href="report.pdf">pdf</a>
                    <a href="missing.html">missing</a> <a href="http://elsewhere.invalid/page">away</a>
                    <a href="mailto:someone@example.com">mail</a> <a href="a.html#part">again</a> <a href="dup.html">dup</a>
                    <a href="noindex.html">hidden</a> <a href="slow.html">slow</a> <a href="big.html">big</a>
                    <a href="zipped.html">zipped</a> <a href="latin.html">latin</a>
                    """);
            site.page("/a.html", "<title>Apples</title><p>" + apples + "</p><a href=c.html>c</a>");
            site.page("/dup.html", "<title>Apples again</title><p>" + apples.replace("plain7 ", "changed ") + "</p><a href=c.html>c</a>");
            site.page("/b.html", "<title>Bananas</title><p>Bananas are yellow and grow in bunches.</p>");
            site.page("/c.html", "<title>Cherries</title><p>Cherries are small and red.</p>");
            site.page("/target.html", "<title>Target</title><p>You were sent here by a redirect.</p>");
            site.page("/noindex.html", "<meta name=robots content='noindex, nofollow'><p>Hidden page</p><a href=never.html>n</a>");
            site.page("/big.html", "<title>Big</title><p>elephant " + "padding ".repeat(40_000) + "</p>");
            site.pages.put("/redirect", exchange -> {
                exchange.getResponseHeaders().set("Location", "/target.html");
                send(exchange, 301, null, "");
            });
            site.pages.put("/report.pdf", exchange -> send(exchange, 200, "application/pdf", "%PDF-1.4"));
            site.pages.put("/slow.html", exchange -> {
                Thread.sleep(3000);
                send(exchange, 200, "text/html", "<p>too late</p>");
            });
            site.pages.put("/zipped.html", exchange -> {
                String accepts = exchange.getRequestHeaders().getFirst("Accept-Encoding");
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                try (GZIPOutputStream gzip = new GZIPOutputStream(body)) {
                    gzip.write("<title>Zipped</title><p>Compressed words travel light.</p>".getBytes(StandardCharsets.UTF_8));
                }
                if (accepts != null && accepts.contains("gzip")) exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                send(exchange, 200, "text/html", body.toByteArray());
            });
            site.pages.put("/latin.html", exchange -> send(exchange, 200, "text/html; charset=iso-8859-1",
                    "<title>Caf\u00e9</title><p>Le caf\u00e9 est noir.</p>".getBytes(StandardCharsets.ISO_8859_1)));

            Path warcFile = dir.resolve("pages.warc.gz");
            Crawler.Report report;
            try (IndexWriter writer = writer(); WarcWriter warc = WarcWriter.create(warcFile, Map.of())) {
                report = new Crawler(config(site).withMaxPageBytes(100_000).withCommitEvery(3), writer, warc).run();
            }

            List<String> paths = site.paths();
            assertEquals("/robots.txt", paths.getFirst(), "robots.txt comes first");
            assertEquals(1, paths.stream().filter("/robots.txt"::equals).count());
            for (String never : List.of("/private/x.html", "/secret.html", "/never.html")) {
                assertFalse(paths.contains(never), never + " was fetched");
            }
            assertTrue(site.hits().stream().allMatch(hit -> Crawler.USER_AGENT.equals(hit.userAgent())));
            assertPolite(site.hits().stream().filter(hit -> !hit.path().equals("/slow.html")).toList(), Duration.ofMillis(30));

            assertEquals(new Crawler.Report(13, 8, 1, 2, 1, 3, 1, report.took()), report);
            assertEquals(List.of("http://127.0.0.1:" + Url.parse(site.url("/")).port() + "/a.html"), search("apple5"));
            assertTrue(search("compressed travel").getFirst().endsWith("/zipped.html"));
            assertTrue(search("cafe noir").getFirst().endsWith("/latin.html"));
            assertTrue(search("elephant").getFirst().endsWith("/big.html"), "a page cut short is still indexed");
            assertTrue(search("redirect").getFirst().endsWith("/target.html"));
            try (DiskIndex index = DiskIndex.open(dir.resolve("index"))) {
                assertEquals(8, index.liveDocCount());
            }
            List<String> saved = new ArrayList<>();
            try (WarcReader reader = WarcReader.open(warcFile)) {
                for (Response r = reader.next(); r != null; r = reader.next()) saved.add(r.url().pathAndQuery() + " " + r.status());
            }
            assertEquals(13, saved.size(), saved.toString());
            assertTrue(saved.contains("/redirect 301") && saved.contains("/missing.html 404") && saved.contains("/report.pdf 200"));

            Path again = dir.resolve("again");
            Crawler.Report reindexed;
            try (IndexWriter writer = IndexWriter.open(again, Analyzer.english()); WarcReader reader = WarcReader.open(warcFile)) {
                reindexed = Crawler.reindex(writer, reader);
                writer.commit();
                assertFalse(reader.damaged());
            }
            assertEquals(new Crawler.Report(13, 8, 1, 0, 1, 3, 0, reindexed.took()), reindexed,
                    "the same pages, less the one that timed out, which was never saved");
            try (DiskIndex first = DiskIndex.open(dir.resolve("index")); DiskIndex second = DiskIndex.open(again)) {
                assertEquals(urls(first), urls(second));
            }
        }
    }

    private static List<String> urls(DiskIndex index) {
        List<String> urls = new ArrayList<>();
        for (int doc = 0; doc < index.docCount(); doc++) {
            if (!index.isDeleted(doc)) urls.add(index.document(doc).url());
        }
        urls.sort(null);
        return urls;
    }

    @Test
    void crawlsSitesAtTheSameTimeButEachOneRequestAtATime() throws Exception {
        try (Site one = new Site(); Site two = new Site()) {
            for (Site site : List.of(one, two)) {
                site.pages.put("/robots.txt", exchange -> {
                    Thread.sleep(300);
                    send(exchange, 404, "text/plain", "");
                });
                String name = "site" + Url.parse(site.url("/")).port();
                site.page("/", "<p>" + words(name + "home", 20) + "</p><a href=1>1</a><a href=2>2</a><a href=3>3</a>");
                for (String page : List.of("1", "2", "3")) site.page("/" + page, "<p>" + words(name + "page" + page, 20) + "</p>");
            }
            Crawler.Config config = Crawler.Config.of(List.of(Url.parse(one.url("/")), Url.parse(two.url("/"))))
                    .withDelay(Duration.ofMillis(50));
            try (IndexWriter writer = writer()) {
                assertEquals(8, new Crawler(config, writer, null).run().indexed());
            }
            for (Site site : List.of(one, two)) {
                assertEquals(5, site.hits().size());
                assertPolite(site.hits(), Duration.ofMillis(50));
            }
            Hit first = one.hits().getFirst();
            Hit second = two.hits().getFirst();
            assertTrue(first.start() < second.end() && second.start() < first.end(), "the two sites were crawled at once");
        }
    }

    @Test
    void stopsAtTheDepthAndPageLimits() throws Exception {
        try (Site site = new Site()) {
            for (int i = 0; i < 6; i++) site.page("/d" + i, "<p>depth " + i + "</p><a href=d" + (i + 1) + ">next</a>");
            Crawler.Config deep = Crawler.Config.of(List.of(Url.parse(site.url("/d0")))).withDelay(Duration.ZERO).withMaxDepth(2);
            try (IndexWriter writer = writer()) {
                new Crawler(deep, writer, null).run();
            }
            assertEquals(List.of("/robots.txt", "/d0", "/d1", "/d2"), site.paths());
        }
        try (Site site = new Site()) {
            StringBuilder links = new StringBuilder("<p>hub</p>");
            for (int i = 0; i < 20; i++) {
                links.append("<a href=p").append(i).append(">p</a>");
                site.page("/p" + i, "<p>page number " + i + " " + words("w" + i, 10) + "</p>");
            }
            site.page("/", links.toString());
            Crawler.Report report;
            try (IndexWriter writer = writer()) {
                report = new Crawler(config(site).withDelay(Duration.ZERO).withMaxPages(5), writer, null).run();
            }
            assertEquals(5, report.fetched());
            assertEquals(6, site.hits().size(), "robots.txt and five pages");
        }
    }

    @Test
    void neverWandersToOtherPortsOnTheSameHost() throws Exception {
        // A page could link to every port of its host, and each port is a server with its own robots.txt, which
        // doesn't count towards the page limit: that would make the crawler scan the host's ports.
        try (Site site = new Site(); Site other = new Site()) {
            other.page("/", "<p>another server on the same machine</p>");
            site.page("/", "<p>home</p><a href=\"" + other.url("/") + "\">other port</a><a href=\"http://127.0.0.1:1/\">port 1</a>"
                    + "<a href=page>a page</a>");
            site.page("/page", "<p>a page on the site</p>");
            Crawler.Report report;
            try (IndexWriter writer = writer()) {
                report = new Crawler(config(site).withDelay(Duration.ZERO), writer, null).run();
            }
            assertEquals(List.of(), other.paths(), "nothing may be asked of another port");
            assertEquals(List.of("/robots.txt", "/", "/page"), site.paths());
            assertEquals(0, report.failed(), "port 1 was never tried");
        }
    }

    @Test
    void queuesNoMoreAddressesThanItWillEverAskFor() throws Exception {
        // One page can hold a hundred thousand links; queueing them all could run a crawler out of memory.
        try (Site site = new Site()) {
            StringBuilder links = new StringBuilder("<p>hub</p>");
            for (int i = 0; i < 5000; i++) links.append("<a href=p").append(i).append(">p</a>");
            site.page("/", links.toString());
            Crawler crawler;
            try (IndexWriter writer = writer()) {
                crawler = new Crawler(config(site).withDelay(Duration.ZERO).withMaxPages(3), writer, null);
                crawler.run();
            }
            assertEquals(3, crawler.progress().fetched());
            assertTrue(crawler.addressesQueued() <= 3, crawler.addressesQueued() + " addresses queued for 3 pages");
        }
    }

    @Test
    void staysAwayWhenRobotsTxtCantBeRead() throws Exception {
        try (Site site = new Site()) {
            site.pages.put("/robots.txt", exchange -> send(exchange, 503, "text/plain", "busy"));
            site.page("/", "<p>home</p>");
            try (IndexWriter writer = writer()) {
                assertEquals(0, new Crawler(config(site), writer, null).run().fetched());
            }
            assertEquals(List.of("/robots.txt"), site.paths());
        }
    }

    @Test
    void followsARobotsTxtRedirectAndHonoursItsCrawlDelay() throws Exception {
        try (Site site = new Site()) {
            site.pages.put("/robots.txt", exchange -> {
                exchange.getResponseHeaders().set("Location", "/real-robots.txt");
                send(exchange, 301, null, "");
            });
            site.page("/real-robots.txt", "User-agent: *\nCrawl-delay: 0.25\nDisallow: /no\n");
            site.page("/", "<p>home</p><a href=a>a</a><a href=no>no</a>");
            site.page("/a", "<p>page a</p>");
            try (IndexWriter writer = writer()) {
                Crawler.Report report = new Crawler(config(site).withDelay(Duration.ofMillis(10)), writer, null).run();
                assertEquals(1, report.blocked());
            }
            assertEquals(List.of("/robots.txt", "/real-robots.txt", "/", "/a"), site.paths());
            assertPolite(site.hits(), Duration.ofMillis(10));
            assertPolite(site.hits().subList(1, 4), Duration.ofMillis(250));
        }
    }

    @Test
    void backsOffWhenTheSiteSaysTooManyRequests() throws Exception {
        try (Site site = new Site()) {
            AtomicInteger asks = new AtomicInteger();
            site.page("/robots.txt", "");
            site.pages.put("/", exchange -> {
                if (asks.incrementAndGet() == 1) {
                    exchange.getResponseHeaders().set("Retry-After", "1");
                    send(exchange, 429, "text/plain", "slow down");
                } else {
                    send(exchange, 200, "text/html", "<p>patience pays</p>");
                }
            });
            try (IndexWriter writer = writer()) {
                assertEquals(1, new Crawler(config(site), writer, null).run().indexed());
            }
            List<Hit> hits = site.hits();
            assertEquals(List.of("/robots.txt", "/", "/"), hits.stream().map(Hit::path).toList());
            assertPolite(hits.subList(1, 3), Duration.ofSeconds(1));
        }
    }

    @Test
    void aRetryAfterYearsAwayDoesNotBreakTheCrawl() throws Exception {
        try (Site site = new Site()) {
            site.page("/robots.txt", "");
            Crawler.Report report;
            try (IndexWriter writer = writer()) {
                Crawler crawler = new Crawler(config(site), writer, null);
                site.pages.put("/", exchange -> {
                    crawler.stop(); // the retry would be minutes away
                    exchange.getResponseHeaders().set("Retry-After", "Fri, 31 Dec 9999 23:59:59 GMT");
                    send(exchange, 503, "text/plain", "come back much later");
                });
                report = crawler.run();
            }
            assertEquals(1, report.fetched());
            assertEquals(0, report.indexed());
        }
    }

    @Test
    void stopsWhenAsked() throws Exception {
        try (Site site = new Site()) {
            StringBuilder links = new StringBuilder("<p>hub</p>");
            for (int i = 0; i < 30; i++) {
                links.append("<a href=p").append(i).append(">p</a>");
                site.page("/p" + i, "<p>number " + i + " " + words("s" + i, 10) + "</p>");
            }
            site.page("/", links.toString());
            Crawler.Report report;
            try (IndexWriter writer = writer()) {
                Crawler crawler = new Crawler(config(site), writer, null);
                site.pages.put("/p2", exchange -> {
                    crawler.stop();
                    send(exchange, 200, "text/html", "<p>the last page</p>");
                });
                report = crawler.run();
            }
            assertEquals(4, report.fetched(), "the hub, p0 and p1, and p2, which was already out");
            try (DiskIndex index = DiskIndex.open(dir.resolve("index"))) {
                assertEquals(report.indexed(), index.liveDocCount(), "what was crawled is committed");
            }
        }
    }

    @Test
    void anIndexThatFailsStopsTheCrawl() throws Exception {
        try (Site site = new Site()) {
            site.page("/", "<p>home</p><a href=a>a</a>");
            site.page("/a", "<p>a</p>");
            IndexWriter writer = writer();
            writer.close();
            Crawler crawler = new Crawler(config(site), writer, null);
            assertThrows(IllegalStateException.class, crawler::run);
            assertFalse(site.paths().contains("/a"), "nothing more is fetched once pages can't be saved");
        }
    }

    @Test
    void readsRetryAfterAsSecondsOrADate() {
        Response response = response("120");
        assertEquals(Duration.ofSeconds(120).toNanos(), Crawler.retryAfter(response));
        assertEquals(Duration.ofSeconds(90).toNanos(), Crawler.retryAfter(response(
                DateTimeFormatter.RFC_1123_DATE_TIME.format(response.date().plusSeconds(90).atZone(ZoneOffset.UTC)))));
        assertEquals(Duration.ofSeconds(1).toNanos(), Crawler.retryAfter(response("0")), "at least a second");
        assertEquals(Duration.ofSeconds(1).toNanos(), Crawler.retryAfter(response("-5")));
        assertEquals(Duration.ofSeconds(1).toNanos(), Crawler.retryAfter(response("soon")));
        assertEquals(Duration.ofSeconds(1).toNanos(), Crawler.retryAfter(response(null)));
        assertEquals(Duration.ofMinutes(2).toNanos(), Crawler.retryAfter(response("99999999999999999999999")), "at most two minutes");
        assertEquals(Duration.ofMinutes(2).toNanos(), Crawler.retryAfter(response("Fri, 31 Dec 9999 23:59:59 GMT")));
    }

    private static Response response(String retryAfter) {
        Map<String, String> headers = retryAfter == null ? Map.of() : Map.of("Retry-After", retryAfter);
        return new Response(Url.parse("http://example.com/"), Instant.parse("2026-12-24T12:00:00Z"), 503, headers, new byte[0], false);
    }

    @Test
    void runsOnce() throws Exception {
        try (Site site = new Site()) {
            site.page("/", "<p>once</p>");
            try (IndexWriter writer = writer()) {
                Crawler crawler = new Crawler(config(site), writer, null);
                assertEquals(1, crawler.run().indexed());
                assertThrows(IllegalStateException.class, crawler::run);
            }
            assertEquals(2, site.hits().size(), "robots.txt and the page, once");
        }
    }

    @Test
    void rejectsNonsenseLimits() {
        Url seed = Url.parse("http://example.com/");
        assertThrows(IllegalArgumentException.class, () -> Crawler.Config.of(List.of()));
        assertThrows(IllegalArgumentException.class, () -> Crawler.Config.of(List.of(seed)).withMaxPages(0));
        assertThrows(IllegalArgumentException.class, () -> Crawler.Config.of(List.of(seed)).withDelay(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> Crawler.Config.of(List.of(seed)).withTimeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> Crawler.Config.of(List.of(seed)).withMaxPageBytes(Crawler.MAX_PAGE_BYTES + 1));
        assertEquals(TimeUnit.SECONDS.toMillis(1), Crawler.Config.of(List.of(seed)).delay().toMillis());
    }
}
