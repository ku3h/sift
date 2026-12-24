package io.github.ku3h.sift.crawl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * A page as the server sent it: the status, the headers, and the body before any decoding. The crawler gets one from
 * each fetch, writes it to a WARC file, and the indexer reads it back from there, so both see the same thing.
 *
 * @param url       the address that was fetched
 * @param date      when it was fetched
 * @param status    the HTTP status code
 * @param headers   the response headers, names in lower case; a header sent twice has its values joined by commas
 * @param body      the body as it came, still compressed if the server compressed it
 * @param truncated whether the body was cut short because it was too long
 */
public record Response(Url url, Instant date, int status, Map<String, String> headers, byte[] body, boolean truncated) {
    /** The most a body is decompressed to: past this, the rest is left out, so a zip bomb can't fill the memory. */
    public static final int MAX_DECODED_BYTES = 16 << 20;

    private static final Pattern META_CHARSET = Pattern.compile("<meta[^>]+charset\\s*=\\s*[\"']?\\s*([\\w.:-]+)",
            Pattern.CASE_INSENSITIVE);

    public Response {
        Map<String, String> lower = new LinkedHashMap<>();
        headers.forEach((name, value) -> lower.merge(name.toLowerCase(Locale.ROOT), value, (a, b) -> a + ", " + b));
        headers = Collections.unmodifiableMap(lower);
    }

    /** A header's value, the name's case ignored, or null if it wasn't sent. */
    public String header(String name) {
        return headers.get(name.toLowerCase(Locale.ROOT));
    }

    /** The media type from Content-Type, in lower case and without parameters, or empty if there's none. */
    public String mediaType() {
        String type = header("content-type");
        if (type == null) return "";
        int semicolon = type.indexOf(';');
        return (semicolon < 0 ? type : type.substring(0, semicolon)).strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Whether the body is an HTML page. When the server doesn't say, the body is sniffed, as browsers sniff it, just
     * enough to tell markup from anything else: it's HTML if it starts with {@code <}.
     */
    public boolean isHtml() {
        String type = mediaType();
        if (!type.isEmpty()) return type.equals("text/html") || type.equals("application/xhtml+xml");
        try {
            byte[] bytes = decodedBody();
            int start = bytes.length >= 3 && (bytes[0] & 0xff) == 0xEF && (bytes[1] & 0xff) == 0xBB ? 3 : 0;
            for (int i = start; i < Math.min(bytes.length, 512); i++) {
                if (!Character.isWhitespace(bytes[i])) return bytes[i] == '<';
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /** Whether this sends the crawler somewhere else, with the address in {@link #location()}. */
    public boolean isRedirect() {
        return (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) && location() != null;
    }

    /** Where a redirect points, resolved against the address fetched, or null if it doesn't point anywhere usable. */
    public Url location() {
        String location = header("location");
        return location == null ? null : url.tryResolve(location);
    }

    /** The body with its Content-Encoding (gzip or deflate) undone, at most {@link #MAX_DECODED_BYTES} long. */
    public byte[] decodedBody() throws IOException {
        String encoding = header("content-encoding");
        if (encoding == null) return body;
        encoding = encoding.strip().toLowerCase(Locale.ROOT);
        return switch (encoding) {
            case "", "identity" -> body;
            case "gzip", "x-gzip" -> readCapped(new GZIPInputStream(new ByteArrayInputStream(body)));
            case "deflate" -> readCapped(new InflaterInputStream(new ByteArrayInputStream(body)));
            default -> throw new IOException("can't decode a body in " + encoding + " (" + url + ")");
        };
    }

    /**
     * The body as text. The character set comes from a byte order mark, else the Content-Type header, else a
     * {@code <meta charset>} in the first 1,024 bytes, else UTF-8, as browsers decide it; bytes that don't decode
     * become U+FFFD. Labels for Latin-1 and ASCII mean windows-1252, as they do in browsers.
     */
    public String text() throws IOException {
        byte[] bytes = decodedBody();
        int bom = bytes.length >= 3 && (bytes[0] & 0xff) == 0xEF && (bytes[1] & 0xff) == 0xBB && (bytes[2] & 0xff) == 0xBF
                ? 3 : 0;
        if (bom > 0) return new String(bytes, bom, bytes.length - bom, StandardCharsets.UTF_8);
        if (bytes.length >= 2 && (bytes[0] & 0xff) == 0xFE && (bytes[1] & 0xff) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xff) == 0xFF && (bytes[1] & 0xff) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        Charset charset = charset(parameter(header("content-type"), "charset"), true);
        if (charset == null) {
            String start = new String(bytes, 0, Math.min(bytes.length, 1024), StandardCharsets.ISO_8859_1);
            Matcher meta = META_CHARSET.matcher(start);
            if (meta.find()) charset = charset(meta.group(1), false);
        }
        return new String(bytes, charset == null ? StandardCharsets.UTF_8 : charset);
    }

    private static String parameter(String headerValue, String name) {
        if (headerValue == null) return null;
        for (String part : headerValue.split(";")) {
            int equals = part.indexOf('=');
            if (equals > 0 && part.substring(0, equals).strip().equalsIgnoreCase(name)) {
                return part.substring(equals + 1).strip().replace("\"", "").replace("'", "");
            }
        }
        return null;
    }

    /** The character set a label names, or null if it names none this JDK has. A page can't declare UTF-16 itself. */
    private static Charset charset(String label, boolean fromHeader) {
        if (label == null || label.isBlank()) return null;
        String name = label.strip().toLowerCase(Locale.ROOT);
        switch (name) {
            case "iso-8859-1", "iso8859-1", "latin1", "latin-1", "l1", "us-ascii", "ascii", "cp1252", "windows-1252" -> {
                return Charset.forName("windows-1252");
            }
            case "utf8", "utf-8", "unicode-1-1-utf-8" -> {
                return StandardCharsets.UTF_8;
            }
            default -> { }
        }
        if (!fromHeader && name.startsWith("utf-16")) return StandardCharsets.UTF_8;
        try {
            return Charset.forName(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] readCapped(InputStream in) throws IOException {
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while (out.size() < MAX_DECODED_BYTES && (read = in.read(buffer)) > 0) {
                out.write(buffer, 0, Math.min(read, MAX_DECODED_BYTES - out.size()));
            }
            return out.toByteArray();
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Response r && r.url.equals(url) && r.date.equals(date) && r.status == status
                && r.headers.equals(headers) && Arrays.equals(r.body, body) && r.truncated == truncated;
    }

    @Override
    public int hashCode() {
        return (url.hashCode() * 31 + status) * 31 + Arrays.hashCode(body);
    }

    @Override
    public String toString() {
        return "Response[" + url + " " + status + ", " + body.length + " bytes" + (truncated ? ", truncated" : "") + "]";
    }
}
