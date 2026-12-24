package io.github.ku3h.sift.crawl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WarcTest {
    private static final Instant WHEN = Instant.parse("2026-12-24T10:15:30Z");

    @TempDir
    Path dir;

    private static Response response(String url, int status, Map<String, String> headers, byte[] body, boolean truncated) {
        return new Response(Url.parse(url), WHEN, status, headers, body, truncated);
    }

    private static Response html(String url, String body) {
        return response(url, 200, Map.of("Content-Type", "text/html; charset=utf-8"), body.getBytes(StandardCharsets.UTF_8),
                false);
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(bytes);
        }
        return out.toByteArray();
    }

    private static List<Response> readAll(WarcReader reader) throws IOException {
        List<Response> all = new ArrayList<>();
        for (Response r = reader.next(); r != null; r = reader.next()) all.add(r);
        return all;
    }

    private List<Response> writeSample(Path file) throws IOException {
        Map<String, String> gzipped = new LinkedHashMap<>();
        gzipped.put("Content-Type", "text/html");
        gzipped.put("Content-Encoding", "gzip");
        gzipped.put("Transfer-Encoding", "chunked");
        List<Response> pages = List.of(
                html("https://example.com/", "<title>Home</title><p>Welcome</p>"),
                response("https://example.com/zipped", 200, gzipped, gzip("<p>small</p>".getBytes(StandardCharsets.UTF_8)), false),
                response("https://example.com/old", 301, Map.of("Location", "/new"), new byte[0], false),
                response("https://example.com/big", 200, Map.of("Content-Type", "text/html"), "<p>cut sh".getBytes(StandardCharsets.UTF_8), true));
        try (WarcWriter writer = WarcWriter.create(file, Map.of("software", "Sift test"))) {
            for (Response page : pages) writer.write(page);
        }
        return pages;
    }

    @Test
    void readsBackWhatItWrote() throws IOException {
        Path file = dir.resolve("pages.warc.gz");
        List<Response> pages = writeSample(file);
        List<Response> read;
        try (WarcReader reader = WarcReader.open(file)) {
            read = readAll(reader);
            assertFalse(reader.damaged());
        }
        assertEquals(4, read.size());
        assertEquals(pages.get(0), read.get(0));
        assertEquals(pages.get(2), read.get(2));
        assertEquals(pages.get(3), read.get(3));
        Response zipped = read.get(1);
        assertNull(zipped.header("transfer-encoding"), "chunked framing isn't stored");
        assertArrayEquals(pages.get(1).body(), zipped.body(), "the body is stored as it came, compressed");
        assertEquals("<p>small</p>", zipped.text());
        assertTrue(read.get(3).truncated());
        assertEquals("https://example.com/new", read.get(2).location().toString());
    }

    @Test
    void writesStandardRecordsEachInItsOwnGzipMember() throws IOException {
        Path file = dir.resolve("pages.warc.gz");
        writeSample(file);
        byte[] bytes = Files.readAllBytes(file);
        int members = 0;
        for (int i = 0; i + 2 < bytes.length; i++) {
            if ((bytes[i] & 0xff) == 0x1f && (bytes[i + 1] & 0xff) == 0x8b && bytes[i + 2] == 8) members++;
        }
        assertTrue(members >= 5, "a warcinfo record and four responses, each compressed on its own: " + members);
        String text;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
            text = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
        assertTrue(text.startsWith("WARC/1.1\r\nWARC-Type: warcinfo\r\n"), text.substring(0, 60));
        assertTrue(text.contains("software: Sift test\r\n"));
        assertTrue(text.contains("WARC-Type: response\r\nWARC-Record-ID: <urn:uuid:"));
        assertTrue(text.contains("WARC-Date: 2026-12-24T10:15:30Z\r\nWARC-Target-URI: https://example.com/\r\n"));
        assertTrue(text.contains("Content-Type: application/http;msgtype=response\r\n"));
        assertTrue(text.contains("HTTP/1.1 301 Moved Permanently\r\nlocation: /new\r\n\r\n"));
        assertTrue(text.contains("WARC-Truncated: length\r\n"));
        assertThrows(FileAlreadyExistsException.class, () -> WarcWriter.create(file, Map.of()), "never overwrites");
    }

    @Test
    void aRecordCutOffByACrashLosesOnlyThatRecord() throws IOException {
        Path file = dir.resolve("pages.warc.gz");
        writeSample(file);
        long size = Files.size(file);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(size - 20); // part way through the last record
        }
        try (WarcReader reader = WarcReader.open(file)) {
            assertEquals(3, readAll(reader).size());
            assertTrue(reader.damaged());
        }
    }

    @Test
    void readsUncompressedFilesToo() throws IOException {
        String http = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n<p>plain</p>";
        String record = "WARC/1.0\r\nWARC-Type: response\r\nWARC-Target-URI: <http://example.org/a>\r\n"
                + "WARC-Date: 2020-01-01T00:00:00Z\r\nContent-Type: application/http; msgtype=response\r\n"
                + "Content-Length: " + http.length() + "\r\n\r\n" + http + "\r\n\r\n";
        String request = "WARC/1.0\r\nWARC-Type: request\r\nContent-Length: 3\r\n\r\nGET\r\n\r\n";
        Path file = Files.writeString(dir.resolve("plain.warc"), request + record, StandardCharsets.ISO_8859_1);
        try (WarcReader reader = WarcReader.open(file)) {
            List<Response> read = readAll(reader);
            assertEquals(1, read.size(), "the request record is skipped");
            assertEquals("http://example.org/a", read.get(0).url().toString());
            assertEquals("<p>plain</p>", read.get(0).text());
            assertFalse(reader.damaged());
        }
    }

    @Test
    void decodesTextInTheRightCharacterSet() throws IOException {
        byte[] latin = "caf\u00e9".getBytes(StandardCharsets.ISO_8859_1);
        byte[] smartQuote = {(byte) 0x93, 'h', 'i', (byte) 0x94}; // windows-1252 curly quotes
        assertEquals("café", response("http://e.com/", 200, Map.of("Content-Type", "text/html; charset=ISO-8859-1"), latin, false).text());
        assertEquals("\u201chi\u201d", response("http://e.com/", 200, Map.of("Content-Type", "text/html;charset=\"latin1\""), smartQuote, false).text(),
                "Latin-1 labels mean windows-1252");
        byte[] meta = ("<meta charset=\"windows-1252\"><p>caf" + (char) 0xe9).getBytes(StandardCharsets.ISO_8859_1);
        assertEquals("<meta charset=\"windows-1252\"><p>café", response("http://e.com/", 200, Map.of("Content-Type", "text/html"), meta, false).text());
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'o', 'k'};
        assertEquals("ok", response("http://e.com/", 200, Map.of("Content-Type", "text/html; charset=iso-8859-1"), bom, false).text(),
                "a byte order mark beats the header");
        assertEquals("naïve", html("http://e.com/", "naïve").text());
        assertEquals("caf\uFFFD", response("http://e.com/", 200, Map.of(), latin, false).text(), "UTF-8 by default");
        Charset.forName("windows-1252"); // the JDK has it
    }

    @Test
    void sniffsPagesWithoutAContentType() {
        assertTrue(response("http://e.com/", 200, Map.of(), "  <!doctype html>".getBytes(StandardCharsets.UTF_8), false).isHtml());
        assertFalse(response("http://e.com/", 200, Map.of(), "%PDF-1.7".getBytes(StandardCharsets.UTF_8), false).isHtml());
        assertFalse(response("http://e.com/", 200, Map.of("Content-Type", "application/pdf"), new byte[0], false).isHtml());
        assertTrue(response("http://e.com/", 200, Map.of("Content-Type", "application/xhtml+xml"), new byte[0], false).isHtml());
    }

    @Test
    void capsWhatABodyDecompressesTo() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            byte[] zeros = new byte[1 << 20];
            for (int i = 0; i < 64; i++) gzip.write(zeros); // 64 MB of zeros, about 64 KB compressed
        }
        Response bomb = response("http://e.com/", 200, Map.of("Content-Encoding", "gzip"), out.toByteArray(), false);
        assertEquals(Response.MAX_DECODED_BYTES, bomb.decodedBody().length);
        Response brotli = response("http://e.com/", 200, Map.of("Content-Encoding", "br"), new byte[3], false);
        assertThrows(IOException.class, brotli::text);
    }
}
