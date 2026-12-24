package io.github.ku3h.sift.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.DiskIndex;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.IndexWriter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class SearchServerTest {
    private static final List<Document> PAGES = List.of(
            new Document("https://example.com/pie", "Apple pie", "Apples, butter and flour, baked until golden. A good apple pie needs tart apples."),
            new Document("https://example.com/soup", "Tomato soup", "Tomatoes, onions and a few apples, simmered slowly."),
            new Document("https://example.com/odd", "<script>alert('title')</script>", "A page that tries <b>tricks</b> & \"quotes\" on apples."),
            new Document("https://example.com/bread", "", "Bread needs flour, water, salt and time."));

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newHttpClient();

    @AfterEach
    void closeClient() {
        client.close();
    }

    private void index(List<Document> pages) throws IOException {
        try (IndexWriter writer = IndexWriter.open(dir, Analyzer.english())) {
            for (Document page : pages) writer.update(page);
            writer.commit();
        }
    }

    private SearchServer start() throws IOException {
        return SearchServer.start(dir, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Duration.ZERO);
    }

    private HttpResponse<String> get(SearchServer server, String pathAndQuery) throws IOException, InterruptedException {
        return send(server, "GET", pathAndQuery);
    }

    private HttpResponse<String> send(SearchServer server, String method, String pathAndQuery) throws IOException, InterruptedException {
        URI uri = URI.create("http://127.0.0.1:" + server.address().getPort() + pathAndQuery);
        HttpRequest request = HttpRequest.newBuilder(uri).method(method, HttpRequest.BodyPublishers.noBody()).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> results(Map<String, Object> answer) {
        return (List<Map<String, Object>>) answer.get("results");
    }

    @Test
    @SuppressWarnings("unchecked")
    void answersInJson() throws Exception {
        index(PAGES);
        try (SearchServer server = start()) {
            HttpResponse<String> response = get(server, "/search?q=apples");
            assertEquals(200, response.statusCode());
            assertEquals("application/json; charset=utf-8", response.headers().firstValue("Content-Type").orElseThrow());
            Map<String, Object> answer = JsonReader.object(response.body());
            assertEquals("apples", answer.get("query"));
            assertEquals(3.0, answer.get("total"));
            assertEquals(true, answer.get("exact"));
            assertEquals(false, answer.get("more"));
            Map<String, Object> timings = (Map<String, Object>) answer.get("timings_ms");
            assertTrue((Double) timings.get("search") >= 0 && (Double) timings.get("snippets") >= 0);
            List<Map<String, Object>> results = results(answer);
            assertEquals("https://example.com/pie", results.getFirst().get("url"), "the title and three mentions win");
            assertEquals("Apple pie", results.getFirst().get("title"));
            double previous = Double.MAX_VALUE;
            for (Map<String, Object> result : results) {
                double score = (Double) result.get("score");
                assertTrue(score > 0 && score <= previous, "best first");
                previous = score;
                Map<String, Object> snippet = (Map<String, Object>) result.get("snippet");
                String text = (String) snippet.get("text");
                List<List<Double>> highlights = (List<List<Double>>) snippet.get("highlights");
                assertFalse(highlights.isEmpty(), text);
                for (List<Double> highlight : highlights) {
                    String word = text.substring(highlight.get(0).intValue(), highlight.get(1).intValue());
                    assertTrue(word.toLowerCase().startsWith("appl"), word + " in " + text);
                }
            }
            assertEquals("A page that tries <b>tricks</b> & \"quotes\" on apples.",
                    ((Map<String, Object>) results.get(2).get("snippet")).get("text"), "JSON carries the text as it is");
        }
    }

    @Test
    void pagesThroughResults() throws Exception {
        index(PAGES);
        try (SearchServer server = start()) {
            List<String> urls = new ArrayList<>();
            for (int offset = 0; offset < 3; offset++) {
                Map<String, Object> answer = JsonReader.object(get(server, "/search?q=apples&limit=1&offset=" + offset).body());
                assertEquals(offset < 2, answer.get("more"));
                assertEquals(1, results(answer).size());
                urls.add((String) results(answer).getFirst().get("url"));
            }
            Map<String, Object> all = JsonReader.object(get(server, "/search?q=apples").body());
            assertEquals(results(all).stream().map(result -> result.get("url")).toList(), urls);
            assertEquals(0, results(JsonReader.object(get(server, "/search?q=apples&offset=3").body())).size());
        }
    }

    @Test
    void servesASearchPage() throws Exception {
        index(PAGES);
        try (SearchServer server = start()) {
            HttpResponse<String> empty = get(server, "/");
            assertEquals(200, empty.statusCode());
            assertEquals("text/html; charset=utf-8", empty.headers().firstValue("Content-Type").orElseThrow());
            assertEquals(SearchPage.POLICY, empty.headers().firstValue("Content-Security-Policy").orElseThrow());
            assertEquals("nosniff", empty.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertTrue(empty.body().contains("<form role=\"search\" action=\"/\" method=\"get\">"));
            assertTrue(empty.body().contains(" autofocus>"));

            String page = get(server, "/?q=apples").body();
            assertTrue(page.contains("<title>apples - Sift</title>"));
            assertTrue(page.contains("<p class=\"status\">3 pages, in "), page);
            assertTrue(page.contains("<h2><a href=\"https://example.com/pie\">Apple pie</a></h2>"), page);
            assertTrue(page.contains("<mark>Apples</mark>, butter"), page);
            assertTrue(page.contains("&lt;script&gt;alert(&#39;title&#39;)&lt;/script&gt;"), "the odd title is shown as text");
            assertTrue(page.contains("tries &lt;b&gt;tricks&lt;/b&gt; &amp; &quot;quotes&quot; on <mark>apples</mark>."), page);
            assertFalse(page.contains("<script") || page.contains("<b>"), "nothing from a page becomes markup");

            Matcher style = Pattern.compile("<style>(.*?)</style>", Pattern.DOTALL).matcher(page);
            assertTrue(style.find());
            String hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(style.group(1).getBytes(UTF_8)));
            assertTrue(SearchPage.POLICY.contains("'sha256-" + hash + "'"), "the policy lets the page's own style sheet in");

            String none = get(server, "/?q=" + "durian").body();
            assertTrue(none.contains("No pages match <strong>durian</strong>."), none);
            String paged = get(server, "/?q=apples&limit=1&offset=1").body();
            assertTrue(paged.contains("rel=\"prev\"") && paged.contains("rel=\"next\""), paged);
            assertTrue(paged.contains("href=\"/?q=apples&amp;limit=1&amp;offset=2\""), "paging keeps the page size: " + paged);
            assertTrue(get(server, "/?q=apples&offset=1").body().contains("href=\"/?q=apples&amp;offset=0\""));
            String past = get(server, "/?q=apples&offset=5").body();
            assertTrue(past.contains("That's past the last of them.") && !past.contains("<ol>"), past);
            String last = get(server, "/?q=apples&limit=1&offset=1000").body();
            assertFalse(last.contains("rel=\"next\""), "no link past the furthest a page can start");
        }
    }

    @Test
    void linksOnlyToWebAddresses() throws Exception {
        index(List.of(new Document("javascript:alert(1)", "Click me", "A page about apples, saved with a strange address."),
                new Document("HTTPS://example.com/loud", "Loud apples", "Apples, in capitals.")));
        try (SearchServer server = start()) {
            String page = get(server, "/?q=apples").body();
            assertTrue(page.contains("<h2>Click me</h2>"), page);
            assertFalse(page.contains("href=\"javascript:"), page);
            assertTrue(page.contains("<h2><a href=\"HTTPS://example.com/loud\">Loud apples</a></h2>"), page);
        }
    }

    @Test
    void picksUpANewCommitWithoutARestart() throws Exception {
        index(PAGES);
        try (SearchServer server = start()) {
            assertEquals(0.0, JsonReader.object(get(server, "/search?q=rhubarb").body()).get("total"));
            index(List.of(new Document("https://example.com/crumble", "Rhubarb crumble", "Rhubarb, sugar and oats.")));
            assertEquals(1.0, JsonReader.object(get(server, "/search?q=rhubarb").body()).get("total"));
            assertEquals(1, server.openIndexes(), "the old commit was closed once nothing used it");
        }
    }

    @Test
    void keepsAnsweringWhileTheIndexChanges() throws Exception {
        index(PAGES);
        try (SearchServer server = start(); ExecutorService searchers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> done = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                done.add(searchers.submit(() -> {
                    int answered = 0;
                    for (int n = 0; n < 40; n++) {
                        HttpResponse<String> response = get(server, "/search?q=apples&limit=5");
                        assertEquals(200, response.statusCode(), response.body());
                        double total = (Double) JsonReader.object(response.body()).get("total");
                        assertTrue(total >= 3, total + " matches");
                        answered++;
                    }
                    return answered;
                }));
            }
            try (IndexWriter writer = IndexWriter.open(dir, Analyzer.english(), new IndexWriter.Config(2_000, 3))) {
                for (int commit = 0; commit < 25; commit++) {
                    for (int i = 0; i < 20; i++) {
                        writer.update(new Document("https://example.com/more/" + commit + "/" + i, "More apples " + i,
                                "Apples number " + i + " of batch " + commit + ", with some other words to fill the page."));
                    }
                    writer.commit();
                }
            }
            for (Future<Integer> answered : done) assertEquals(40, answered.get());
            try (DiskIndex index = DiskIndex.open(dir)) {
                assertTrue(index.segmentCount() < 26, index.segmentCount() + " segments: the writer merged while searches ran");
            }
            get(server, "/search?q=apples"); // the last commit is open now
            assertEquals(1, server.openIndexes(), "every replaced commit was closed");
            Map<String, Object> answer = JsonReader.object(get(server, "/search?q=apples").body());
            assertEquals(503.0, answer.get("total"), "three of the first four pages, and all 500 new ones");
        }
    }

    @Test
    void refusesWhatItCantAnswer() throws Exception {
        index(PAGES);
        try (SearchServer server = start()) {
            HttpResponse<String> post = send(server, "POST", "/search?q=apples");
            assertEquals(405, post.statusCode());
            assertEquals("GET, HEAD", post.headers().firstValue("Allow").orElseThrow());
            assertEquals(404, get(server, "/nothing").statusCode());
            assertError(get(server, "/search"), "add q, the words to search for");
            assertError(get(server, "/search?q=%20"), "add q, the words to search for");
            assertEquals(400, rawStatus(server, "/search?q=%zz"), "the JDK's server turns a broken escape away itself");
            Map<String, Object> half = JsonReader.object(get(server, "/search?q=caf%C3").body());
            assertEquals("caf\uFFFD", half.get("query"), "half a UTF-8 character becomes a replacement character");
            assertError(get(server, "/search?q=a&limit=0"), "limit must be a whole number from 1 to 50");
            assertError(get(server, "/search?q=a&limit=51"), "limit must be a whole number from 1 to 50");
            assertError(get(server, "/search?q=a&offset=1001"), "offset must be a whole number from 0 to 1000");
            assertError(get(server, "/search?q=a&offset=two"), "offset must be a whole number from 0 to 1000");
            assertError(get(server, "/search?q=" + "a".repeat(501)), "a query can be at most 500 characters");
            assertError(get(server, "/search?q=a&pad=" + "b".repeat(SearchServer.MAX_ADDRESS)), "the address is too long");
            HttpResponse<String> page = get(server, "/?q=" + "a".repeat(501));
            assertEquals(400, page.statusCode());
            assertTrue(page.body().contains("role=\"alert\">That search didn&#39;t work: a query can be at most 500 characters.</p>"),
                    page.body());
            HttpResponse<String> head = send(server, "HEAD", "/search?q=apples");
            assertEquals(200, head.statusCode());
            assertEquals("", head.body());
            assertTrue(Integer.parseInt(head.headers().firstValue("Content-Length").orElseThrow()) > 100);
        }
    }

    /** Sends a request line as it is, which java.net.URI would refuse to build, and returns the status code. */
    private static int rawStatus(SearchServer server, String target) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.address().getPort())) {
            socket.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            String reply = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            return Integer.parseInt(reply.split(" ", 3)[1]);
        }
    }

    private static void assertError(HttpResponse<String> response, String message) {
        assertEquals(400, response.statusCode(), response.body());
        assertEquals(Map.of("error", message), JsonReader.object(response.body()));
    }

    @Test
    void needsAnIndexAndClosesOnce() throws Exception {
        IOException none = assertThrows(IOException.class, this::start);
        assertEquals("there's no index at " + dir, none.getMessage());
        index(PAGES);
        SearchServer server = start();
        server.close();
        server.close();
        assertEquals(0, server.openIndexes());
    }

    @Test
    void writesJsonThatReadsBack() {
        Json json = new Json().open().name("text").value("quote \" backslash \\ line\nbreak\ttab \u0001 é 😀 half \ud800!")
                .name("n").value(-3).name("x").value(0.1 + 0.2).name("ok").value(true).name("list").openList().value(1)
                .value("two").openList().closeList().closeList().close();
        Map<String, Object> read = JsonReader.object(json.toString());
        assertEquals("quote \" backslash \\ line\nbreak\ttab \u0001 é 😀 half \uFFFD!", read.get("text"));
        assertEquals(-3.0, read.get("n"));
        assertEquals(0.1 + 0.2, read.get("x"));
        assertEquals(List.of(1.0, "two", List.of()), read.get("list"));
        assertThrows(IllegalArgumentException.class, () -> new Json().value(Double.NaN));
    }
}
