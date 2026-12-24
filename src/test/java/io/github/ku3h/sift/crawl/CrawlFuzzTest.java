package io.github.ku3h.sift.crawl;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.ku3h.sift.Fuzz;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Random and hostile input for everything that reads what a website sends: addresses, pages, robots.txt files,
 * responses and saved WARC files. None of it may crash the crawler, and what comes out must still make sense.
 */
@Timeout(120)
class CrawlFuzzTest {
    private static final List<String> URL_PIECES = List.of(
            "http://", "https://", "HTTP://", "hTtPs://", "http:", "https:/", "//", "///", "/", "\\", "\\\\", "@", ":", "::",
            "[", "]", "[::1]", "[::ffff:127.0.0.1]", "[v1.x]", "%", "%2e", "%2E", "%2f", "%41", "%7e", "%zz", "%0", "%00",
            "%C3%A9", "%FF", "..", ".", "./", "../", "?", "#", "&", "=", "utm_source=x", "fbclid=1", "www.", "example.com",
            "EXAMPLE.COM", "a_b", "xn--", "xn--bcher-kva.de", "bücher.de", "例え.jp", " ", "\t", "\n", "0", "80", "443",
            "8080", "65535", "65536", "99999", "-", "_", "~", "javascript:", "data:", "ftp://", "mailto:", "file:///",
            "user:pass@", "a@b@", "localhost", "127.0.0.1", "0x7f.1", "2130706433", "evil.com", "...", ";", ",", "'", "\"",
            "<", ">", "{", "}", "|", "^", "`", "+", "*", "!", "$", "(", ")", "a", "b/c", "d?e=f", "#g");

    private static final List<Url> BASES = List.of(Url.parse("http://example.com/a/b?c=d"),
            Url.parse("https://xn--r8jz45g.jp/"), Url.parse("http://[::1]:8080/x/y/"), Url.parse("https://a.b.example.org"));

    private static final List<String> HTML_PIECES = List.of(
            "<", ">", "</", "/>", "<a href=\"", "<a href='", "<a href=", "\">", "'>", "</a>", "<title>", "</title>",
            "<TITLE>", "<script>", "</script>", "<script", "</script ", "<style>", "</style>", "<!--", "-->", "--!>", "<!",
            "<?", "<![CDATA[", "]]>", "&amp;", "&lt;", "&#", "&#x", "&#X", "9999999999", "110000", "D800", "DFFF", "0", "65",
            ";", "&", "&nbsp", "&notit;", "<base href=\"", "<meta charset=\"", "<meta name=\"robots\" content=\"noindex\">",
            "<noscript>", "<textarea>", "<plaintext>", "<template>", "<svg>", "<math>", "<iframe>", "<p>", "<div>", "<br>",
            "<li>", "<h1>", "<td>", "\"", "'", "=", " ", "\n", "\t", "text", "word ", "http://example.com/x",
            "javascript:alert(1)", "/rel", "../up", "#frag", "?q=1", "<a href=\"http://evil.com/\">",
            "<a href=\"javascript:x\">", "<a href=\"//other.org/\">", "<img src=x onerror=alert(1)>");

    private static final List<String> ROBOTS_PIECES = List.of(
            "User-agent:", "user-AGENT :", "*", "siftbot", "Siftbot/1.0", "googlebot", "Disallow:", "Allow:", "disallow :",
            "/", "/*", "$", "/a", "/a*b", "/%2F", "/%2f", "/%41", "/ü", "Crawl-delay:", "crawl-delay: ", "1", "0.5", "1e9",
            "-1", "NaN", "Infinity", "99999999999999999999", "Sitemap:", "\n", "\r\n", "\r", "#", "# comment", ":", " ",
            "\t", "\uFEFF", "\u0000");

    private static final List<String> TYPE_PIECES = List.of(
            "text/html", "TEXT/HTML", "application/xhtml+xml", "text/plain", "image/png", ";", " ", "charset=", "charset=\"",
            "\"", "'", "utf-8", "UTF-7", "utf-16", "utf-16le", "utf-32", "x-user-defined", "ISO-2022-JP", "gb18030",
            "shift_jis", "windows-1252", "@@@", "utf 8", "x-" + "y".repeat(300), "", "=", ",");

    @TempDir
    Path dir;

    @Test
    void addressesComeOutCanonicalAndReadTheSameWayJavaReadsThem() {
        Fuzz fuzz = new Fuzz(1);
        for (int round = 0; round < Fuzz.ROUNDS; round++) {
            String text = fuzz.glue(URL_PIECES, 10);
            checkAddress(text, Url.tryParse(text));
            Url base = fuzz.pick(BASES);
            checkAddress(base + " + " + text, base.tryResolve(text));
        }
    }

    private static void checkAddress(String input, Url url) {
        if (url == null) return;
        String text = url.toString();
        String context = "from " + escape(input) + " came " + escape(text);
        assertTrue(url.scheme().equals("http") || url.scheme().equals("https"), context);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            assertTrue(c > 0x20 && c < 0x7f, "a space, control or non-ASCII character " + context);
        }
        assertEquals(url, Url.tryParse(text), "not canonical: reading it again changes it, " + context);
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException e) {
            fail("Java's URI can't read it, so it can never be fetched: " + context + " (" + e.getMessage() + ")");
            return;
        }
        assertEquals(url.scheme(), uri.getScheme(), context);
        if (uri.getHost() != null) assertEquals(url.host(), uri.getHost(), "a different host for Java, " + context);
    }

    @Test
    void pagesNeverBreakTheParserAndOnlyGiveWebLinks() {
        Fuzz fuzz = new Fuzz(2);
        Url page = Url.parse("http://example.com/dir/page.html");
        long slowest = 0;
        for (int round = 0; round < Fuzz.ROUNDS; round++) {
            String html = fuzz.glue(HTML_PIECES, 60);
            long start = System.nanoTime();
            HtmlPage parsed = HtmlParser.parse(html, page);
            slowest = Math.max(slowest, System.nanoTime() - start);
            String context = "for " + escape(html);
            assertNotNull(parsed.title(), context);
            assertFalse(Fuzz.hasLoneSurrogate(parsed.title()) && !Fuzz.hasLoneSurrogate(html), "half a character made up " + context);
            assertFalse(Fuzz.hasLoneSurrogate(parsed.text()) && !Fuzz.hasLoneSurrogate(html), "half a character made up " + context);
            for (Url link : parsed.links()) checkAddress(html, link);
        }
        assertTrue(slowest < Duration.ofSeconds(1).toNanos(), "one small page took " + slowest / 1_000_000 + " ms");
    }

    @Test
    void characterReferencesNeverMakeHalfACharacter() {
        // A reference to a surrogate, or past the end of Unicode, is an error in HTML and reads as U+FFFD.
        for (String reference : List.of("&#xD800;", "&#xDFFF;", "&#55296;", "&#x110000;", "&#1114112;", "&#99999999999999999999;",
                "&#x0;", "&#0;", "&#xFFFFFFFFFFFF;")) {
            String text = HtmlParser.parse("<p>a" + reference + "b</p>", Url.parse("http://example.com/")).text();
            assertFalse(Fuzz.hasLoneSurrogate(text), reference + " gave half a character");
            assertEquals("a\uFFFDb", text.strip(), reference);
        }
    }

    @Test
    void robotsFilesNeverBreakTheParserOrMakeANegativeDelay() {
        Fuzz fuzz = new Fuzz(3);
        long slowest = 0;
        for (int round = 0; round < Fuzz.ROUNDS; round++) {
            String file = fuzz.glue(ROBOTS_PIECES, 80);
            long start = System.nanoTime();
            RobotsTxt robots = RobotsTxt.parse(file, Crawler.PRODUCT_TOKEN);
            for (int i = 0; i < 5; i++) robots.allows(fuzz.glue(URL_PIECES, 8));
            slowest = Math.max(slowest, System.nanoTime() - start);
            robots.crawlDelay().ifPresent(delay -> {
                assertFalse(delay.isNegative(), "a negative delay from " + escape(file));
                assertTrue(delay.compareTo(Duration.ofDays(1)) <= 0, delay + " from " + escape(file));
            });
        }
        assertTrue(slowest < Duration.ofSeconds(1).toNanos(), "one small file took " + slowest / 1_000_000 + " ms");
    }

    @Test
    void responsesFailOnlyAsIoErrors() throws IOException {
        Fuzz fuzz = new Fuzz(4);
        Url url = Url.parse("http://example.com/page");
        for (int round = 0; round < Fuzz.ROUNDS; round++) {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("content-type", fuzz.glue(TYPE_PIECES, 6));
            if (fuzz.nextInt(2) == 0) headers.put("content-encoding", fuzz.pick(List.of("gzip", "x-gzip", "GZIP", "br",
                    "deflate", "identity", "gzip, gzip", "", "zstd")));
            if (fuzz.nextInt(3) == 0) headers.put("location", fuzz.glue(URL_PIECES, 6));
            byte[] body = switch (fuzz.nextInt(4)) {
                case 0 -> fuzz.bytes(200);
                case 1 -> gzip(fuzz.glue(HTML_PIECES, 30).getBytes(UTF_8));
                case 2 -> Arrays.copyOf(gzip(fuzz.glue(HTML_PIECES, 30).getBytes(UTF_8)), fuzz.nextInt(20));
                default -> ("<meta charset=\"" + fuzz.glue(TYPE_PIECES, 2) + "\">" + fuzz.glue(HTML_PIECES, 20)).getBytes(UTF_8);
            };
            Response response = new Response(url, Instant.EPOCH, 200 + fuzz.nextInt(400), headers, body, fuzz.nextInt(2) == 0);
            String context = headers + " and " + body.length + " bytes";
            try {
                response.mediaType();
                response.isHtml();
                response.isRedirect();
                checkAddress(String.valueOf(headers.get("location")), response.location());
                String text = response.text();
                HtmlParser.parse(text, url);
            } catch (IOException e) {
                // a body that can't be decoded is fine to fail on, as an I/O error the crawler counts
            } catch (RuntimeException e) {
                throw new AssertionError("crashed on " + context, e);
            }
        }
    }

    @Test
    void damagedWarcFilesFailOnlyAsIoErrors() throws IOException {
        Path original = dir.resolve("good.warc.gz");
        try (WarcWriter writer = WarcWriter.create(original, Map.of("software", "test"))) {
            for (int i = 0; i < 3; i++) {
                writer.write(new Response(Url.parse("http://example.com/" + i), Instant.EPOCH, 200,
                        Map.of("content-type", "text/html; charset=utf-8"), ("<title>Page " + i + "</title>text").getBytes(UTF_8), false));
            }
        }
        byte[] gzipped = Files.readAllBytes(original);
        byte[] plain;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(original))) {
            plain = in.readAllBytes();
        }
        Fuzz fuzz = new Fuzz(5);
        Path damaged = dir.resolve("damaged.warc");
        for (int round = 0; round < Fuzz.ROUNDS; round++) {
            byte[] bytes = mutate(fuzz, fuzz.nextInt(3) == 0 ? gzipped : plain);
            Files.write(damaged, bytes);
            try (WarcReader reader = WarcReader.open(damaged)) {
                for (int records = 0; reader.next() != null; records++) {
                    assertTrue(records < 100, "a damaged three-record file gave more than 100 records");
                }
            } catch (IOException e) {
                // what a damaged file should do
            } catch (RuntimeException e) {
                throw new AssertionError("crashed on a damaged file (round " + round + ")", e);
            }
        }
    }

    /** One to five random changes: a byte changed, a stretch cut out or repeated, junk put in, the end cut off. */
    private static byte[] mutate(Fuzz fuzz, byte[] original) {
        byte[] bytes = original.clone();
        int changes = 1 + fuzz.nextInt(5);
        for (int i = 0; i < changes && bytes.length > 0; i++) {
            int at = fuzz.nextInt(bytes.length);
            switch (fuzz.nextInt(5)) {
                case 0 -> bytes[at] = (byte) fuzz.nextInt(256);
                case 1 -> {
                    int end = Math.min(bytes.length, at + 1 + fuzz.nextInt(40));
                    bytes = concat(Arrays.copyOfRange(bytes, 0, at), Arrays.copyOfRange(bytes, end, bytes.length));
                }
                case 2 -> {
                    int end = Math.min(bytes.length, at + 1 + fuzz.nextInt(40));
                    bytes = concat(Arrays.copyOfRange(bytes, 0, end), Arrays.copyOfRange(bytes, at, bytes.length));
                }
                case 3 -> bytes = concat(concat(Arrays.copyOfRange(bytes, 0, at), junk(fuzz)), Arrays.copyOfRange(bytes, at, bytes.length));
                default -> bytes = Arrays.copyOf(bytes, at);
            }
        }
        return bytes;
    }

    /** Junk that's often a header line a reader has to make sense of. */
    private static byte[] junk(Fuzz fuzz) {
        return switch (fuzz.nextInt(4)) {
            case 0 -> "Content-Length: 99999999999\r\n".getBytes(UTF_8);
            case 1 -> "Content-Length: -5\r\n".getBytes(UTF_8);
            case 2 -> "WARC-Target-URI: javascript:alert(1)\r\n".getBytes(UTF_8);
            default -> fuzz.bytes(30);
        };
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] both = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, both, a.length, b.length);
        return both;
    }

    private static byte[] gzip(byte[] bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(bytes);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return out.toByteArray();
    }

    /** Text with its awkward characters written as escapes, so a failure message can be read and copied. */
    private static String escape(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < text.length() && i < 400; i++) {
            char c = text.charAt(i);
            if (c >= 0x20 && c < 0x7f && c != '"' && c != '\\') out.append(c);
            else out.append(String.format("\\u%04x", (int) c));
        }
        return out.append(text.length() > 400 ? "...\"" : "\"").toString();
    }
}
