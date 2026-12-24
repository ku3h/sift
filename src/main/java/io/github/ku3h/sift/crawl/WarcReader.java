package io.github.ku3h.sift.crawl;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/**
 * Reads the pages back out of a WARC file, compressed ({@code .warc.gz}) or not. Only response records with HTTP
 * responses are returned; warcinfo, request, metadata and other records are skipped.
 *
 * <p>A file that ends part way through a record, as one does when the crawler was killed while writing it, gives
 * every record before that, and then {@link #damaged()} says so. So does any other damage: records after it can't be
 * found again, so reading stops there.
 */
public final class WarcReader implements Closeable {
    private static final int MAX_LINE = 64 * 1024;
    private static final int MAX_HEADERS = 256;
    private static final long MAX_BLOCK = 256L << 20;

    private final InputStream in;
    private final String name;
    private boolean damaged;
    private boolean done;

    private WarcReader(InputStream in, String name) {
        this.in = in;
        this.name = name;
    }

    public static WarcReader open(Path path) throws IOException {
        BufferedInputStream raw = new BufferedInputStream(Files.newInputStream(path), 64 * 1024);
        try {
            raw.mark(2);
            boolean gzip = raw.read() == 0x1f && raw.read() == 0x8b;
            raw.reset();
            InputStream in = gzip ? new BufferedInputStream(new GZIPInputStream(raw, 64 * 1024), 64 * 1024) : raw;
            return new WarcReader(in, path.getFileName().toString());
        } catch (IOException | RuntimeException e) {
            raw.close();
            throw e;
        }
    }

    /** The next page in the file, or null when there are no more. */
    public Response next() throws IOException {
        while (!done) {
            try {
                Map<String, String> headers = readHeaders();
                if (headers == null) {
                    done = true;
                    return null;
                }
                long length = Long.parseLong(headers.getOrDefault("content-length", "-1"));
                if (length < 0 || length > MAX_BLOCK) throw new ZipException("bad Content-Length");
                byte[] block = in.readNBytes((int) length);
                if (block.length < length) throw new EOFException();
                byte[] end = in.readNBytes(4);
                if (end.length < 4) throw new EOFException();
                if (!new String(end, StandardCharsets.ISO_8859_1).equals("\r\n\r\n")) throw new ZipException("bad record end");
                Response response = response(headers, block);
                if (response != null) return response;
            } catch (EOFException | ZipException | NumberFormatException e) {
                damaged = true;
                done = true;
            }
        }
        return null;
    }

    /** Whether reading stopped at damage, such as a record cut off by a crash, rather than at the end of the file. */
    public boolean damaged() {
        return damaged;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    /** A record's WARC headers, names in lower case, or null at a clean end of the file. */
    private Map<String, String> readHeaders() throws IOException {
        String version = readLine(true);
        while (version != null && version.isEmpty()) version = readLine(true); // stray blank lines between records
        if (version == null) return null;
        if (!version.startsWith("WARC/")) throw new ZipException("not a WARC record in " + name);
        Map<String, String> headers = new LinkedHashMap<>();
        for (String line = readLine(false); !line.isEmpty(); line = readLine(false)) {
            int colon = line.indexOf(':');
            if (colon > 0) headers.put(line.substring(0, colon).strip().toLowerCase(Locale.ROOT), line.substring(colon + 1).strip());
            if (headers.size() > MAX_HEADERS) throw new ZipException("too many headers in " + name);
        }
        return headers;
    }

    /** A line without its line break; null at the end of the file if that's allowed here. */
    private String readLine(boolean endAllowed) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (endAllowed && line.size() == 0) return null;
                throw new EOFException();
            }
            if (b == '\n') break;
            line.write(b);
            if (line.size() > MAX_LINE) throw new ZipException("line too long in " + name);
        }
        String text = line.toString(StandardCharsets.UTF_8);
        return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
    }

    /** The page in a response record, or null if the record isn't an HTTP response. */
    private static Response response(Map<String, String> headers, byte[] block) {
        if (!"response".equalsIgnoreCase(headers.get("warc-type"))) return null;
        String type = headers.getOrDefault("content-type", "");
        if (!type.toLowerCase(Locale.ROOT).startsWith("application/http")) return null;
        Url url = Url.tryParse(headers.getOrDefault("warc-target-uri", "").replace("<", "").replace(">", ""));
        if (url == null) return null;
        Instant date;
        try {
            date = Instant.parse(headers.getOrDefault("warc-date", ""));
        } catch (DateTimeParseException e) {
            date = Instant.EPOCH; // a bad date shouldn't cost the page
        }
        int headEnd = indexOf(block, "\r\n\r\n");
        int bodyStart = headEnd + 4;
        if (headEnd < 0) {
            headEnd = indexOf(block, "\n\n");
            if (headEnd < 0) return null;
            bodyStart = headEnd + 2;
        }
        String[] lines = new String(block, 0, headEnd, StandardCharsets.ISO_8859_1).split("\r?\n");
        String[] statusLine = lines[0].split(" ", 3);
        if (statusLine.length < 2 || !statusLine[0].startsWith("HTTP/")) return null;
        int status;
        try {
            status = Integer.parseInt(statusLine[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        Map<String, String> http = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) http.merge(lines[i].substring(0, colon).strip(), lines[i].substring(colon + 1).strip(), (a, b) -> a + ", " + b);
        }
        byte[] body = Arrays.copyOfRange(block, bodyStart, block.length);
        return new Response(url, date, status, http, body, headers.containsKey("warc-truncated"));
    }

    private static int indexOf(byte[] bytes, String target) {
        byte[] t = target.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (int i = 0; i + t.length <= bytes.length; i++) {
            for (int j = 0; j < t.length; j++) {
                if (bytes[i + j] != t[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
