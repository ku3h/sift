package io.github.ku3h.sift.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ku3h.sift.Fuzz;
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
        String reply = raw(server, "GET " + target + " HTTP/1.1");
        return Integer.parseInt(reply.split(" ", 3)[1]);
    }

    /** Sends a request line and its bytes as they are, and returns the whole reply, or "" if the server hung up. */
    private static String raw(SearchServer server, String requestLine) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.address().getPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write((requestLine + "\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static final List<String> QUERY_PIECES = List.of("apple", "apples", "pie", "soup", "flour", "OR", "-", "%22",
            "+", "%20", "%2B", "%26", "%3D", "%23", "%25", "%2525", "%3F", "title%3A", "%FF", "%ED%A0%80", "%00", "%C0%AF",
            "%C3", "%C3%A9", "%E2%80%AE", "%F0%9F%98%80", "%E5%AF%BF", "%0D%0A", "%3Cscript%3E", "%3C%2Fstyle%3E",
            "%22%3E%3Cimg%20src%3Dx%20onerror%3Dalert(1)%3E", "%27", "javascript%3Aalert(1)", "%3C!--", "%5C", "%2F", "q%3D",
            "&q=other", "&limit=", "&offset=", "&", "&&", "=", "==", "5", "50", "0", "1001", "-1", "%31", "%D9%A3", "1e3",
            "99999999999", "&pad=x");

    private static final List<String> PATHS = List.of("/", "/search", "/?q=", "/search?q=", "/search?limit=3&q=",
            "/?offset=990&q=", "/search/?q=", "//search?q=", "/Search?q=", "/search;x?q=", "/%73earch?q=", "/./search?q=",
            "/favicon.ico?q=", "/?&&q=");

    @Test
    void survivesRandomAndHostileAddresses() throws Exception {
        index(PAGES);
        Fuzz fuzz = new Fuzz(21);
        try (SearchServer server = start()) {
            for (int round = 0; round < Math.max(50, Fuzz.ROUNDS / 4); round++) {
                String target = fuzz.pick(PATHS) + escaped(fuzz.glue(QUERY_PIECES, 8));
                if (!isWellFormed(target)) { // a stray %: Java's client won't send it, so send it by hand
                    int status = rawStatus(server, target);
                    assertTrue(status == 400 || status == 404, status + " for " + target);
                    continue;
                }
                HttpResponse<String> response = fuzz.nextInt(10) == 0 ? send(server, "HEAD", target) : get(server, target);
                int status = response.statusCode();
                assertTrue(status == 200 || status == 400 || status == 404, status + " for " + target + ": " + response.body());
                String type = response.headers().firstValue("Content-Type").orElse("");
                if (response.body().isEmpty()) continue;
                if (type.startsWith("application/json")) {
                    Map<String, Object> answer = JsonReader.object(response.body());
                    if (status == 400) {
                        assertTrue(answer.get("error") instanceof String, target);
                        continue;
                    }
                    assertFalse(Fuzz.hasLoneSurrogate((String) answer.get("query")), target);
                    for (Map<String, Object> result : results(answer)) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> snippet = (Map<String, Object>) result.get("snippet");
                        int length = ((String) snippet.get("text")).length();
                        for (Object mark : (List<?>) snippet.get("highlights")) {
                            List<?> span = (List<?>) mark;
                            double start = (Double) span.get(0);
                            double end = (Double) span.get(1);
                            assertTrue(start >= 0 && start < end && end <= length, "a mark outside its snippet for " + target);
                        }
                    }
                } else if (response.headers().firstValue("Content-Security-Policy").isPresent()) {
                    assertSafePage(response.body(), target); // not the JDK's own 404 page for an address like //search
                }
            }
            assertEquals(200, get(server, "/search?q=apples").statusCode(), "still answering afterwards");
        }
    }

    private static final Pattern TAG = Pattern.compile("</?([a-z][a-z0-9]*)((?:\\s+[a-z-]+(?:=\"[^\"<>]*\")?)*)\\s*/?>");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\s+([a-z-]+)(?:=\"([^\"]*)\")?");
    private static final List<String> TAGS = List.of("html", "head", "meta", "title", "link", "style", "body", "header",
            "main", "form", "a", "label", "input", "button", "p", "ol", "li", "h2", "nav", "span", "mark", "strong");

    /**
     * Each {@code <} on the page starts a well-formed tag of a kind the page uses, with no event handler, no inline
     * style or script, and links only to this site or to web addresses. Whatever was typed can't add a tag or an
     * attribute without breaking one of these.
     */
    private static void assertSafePage(String page, String context) {
        int at = page.indexOf('<');
        while (at >= 0) {
            if (!page.startsWith("<!doctype html>", at)) {
                Matcher tag = TAG.matcher(page).region(at, page.length());
                String near = page.substring(at, Math.min(page.length(), at + 100));
                assertTrue(tag.lookingAt(), "a broken tag, " + near + ", for " + context);
                assertTrue(TAGS.contains(tag.group(1)), "a <" + tag.group(1) + "> for " + context);
                Matcher attribute = ATTRIBUTE.matcher(tag.group(2));
                while (attribute.find()) {
                    String name = attribute.group(1);
                    String value = attribute.group(2) == null ? "" : attribute.group(2);
                    assertFalse(name.startsWith("on") || name.equals("style") || name.equals("srcdoc"), name + " in " + near + " for " + context);
                    if (name.equals("href") || name.equals("action") || name.equals("src")) {
                        boolean local = value.startsWith("/") && !value.startsWith("//");
                        assertTrue(local || value.startsWith("https://") || value.startsWith("http://") || value.equals("data:,"),
                                "a link to " + value + " for " + context);
                    }
                }
            }
            at = page.indexOf('<', at + 1);
        }
    }

    /**
     * Escapes what a browser escapes before it sends an address: everything but the characters an address may hold
     * (the % of escapes already made stays). Half of a surrogate pair goes as the three bytes UTF-8 would give it if
     * it could, which a careless client might send.
     */
    private static String escaped(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x7f && (Character.isLetterOrDigit(c) || "-._~!$&'()*+,;=:@/?%".indexOf(c) >= 0)) {
                out.append(c);
                continue;
            }
            byte[] bytes;
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes = text.substring(i, i + 2).getBytes(UTF_8);
                i++;
            } else if (Character.isSurrogate(c)) {
                bytes = new byte[] {(byte) (0xE0 | c >> 12), (byte) (0x80 | (c >> 6 & 0x3F)), (byte) (0x80 | (c & 0x3F))};
            } else {
                bytes = String.valueOf(c).getBytes(UTF_8);
            }
            for (byte b : bytes) out.append('%').append(String.format("%02X", b & 0xFF));
        }
        return out.toString();
    }

    private static boolean isWellFormed(String target) {
        try {
            URI.create(target);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @Test
    void neverFailsOnOddRequestLines() throws Exception {
        index(PAGES);
        try (SearchServer server = start()) {
            for (String line : List.of("GET mailto:someone HTTP/1.1", "GET * HTTP/1.1", "GET ?q=apples HTTP/1.1",
                    "GET search?q=apples HTTP/1.1", "GET //evil.example/search?q=apples HTTP/1.1",
                    "GET http://evil.example/search?q=apples HTTP/1.1", "GET urn:x:y HTTP/1.1", "GET /search?q=%u0041 HTTP/1.1",
                    "GET /search?q=% HTTP/1.1", "GET /search?q=%%41 HTTP/1.1", "HEAD mailto:x HTTP/1.1")) {
                String reply = raw(server, line);
                if (reply.isEmpty()) continue; // the JDK's server may just hang up on a line it can't read
                int status = Integer.parseInt(reply.split(" ", 3)[1]);
                assertTrue(status < 500, status + " for " + line + ":\n" + reply);
            }
            assertEquals(200, get(server, "/search?q=apples").statusCode(), "still answering afterwards");
        }
    }

    @Test
    void readsLettersSentWithoutEscapes() throws Exception {
        // curl and other tools send what they're given, so "café" can arrive as raw UTF-8 bytes, not %C3%A9.
        index(List.of(new Document("https://example.com/cafe", "Café", "A small café on the corner.")));
        try (SearchServer server = start()) {
            String reply = raw(server, "GET /search?q=caf\u00C3\u00A9 HTTP/1.1");
            String body = new String(reply.substring(reply.indexOf("\r\n\r\n") + 4).getBytes(StandardCharsets.ISO_8859_1), UTF_8);
            Map<String, Object> answer = JsonReader.object(body);
            assertEquals("café", answer.get("query"));
            assertEquals(1.0, answer.get("total"));
        }
    }

    @Test
    void takesOnlyPlainNumbersForLimitAndOffset() throws Exception {
        index(PAGES);
        try (SearchServer server = start()) {
            for (String odd : List.of("%2B5", "%D9%A3", "1e3", "0x10", "5.0", "%205", "05%20", "99999999999999999999")) {
                assertEquals(400, get(server, "/search?q=apples&limit=" + odd).statusCode(), "limit=" + odd);
                assertEquals(400, get(server, "/search?q=apples&offset=" + odd).statusCode(), "offset=" + odd);
            }
            assertEquals(200, get(server, "/search?q=apples&limit=05&offset=0").statusCode(), "leading zeros are still a number");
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
