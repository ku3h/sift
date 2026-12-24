package io.github.ku3h.sift.crawl;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/**
 * Saves fetched pages in a WARC file, the standard format of web archives (ISO 28500, version 1.1).
 *
 * <p>The file starts with a warcinfo record saying what wrote it, then has a response record for each page: the
 * status line, the headers and the body, as the server sent them. Each record is compressed as a gzip member of its
 * own, so a reader can start at any record, and a crash can only damage the one being written. A body that was cut
 * short is marked {@code WARC-Truncated: length}. The file is never appended to once closed; each crawl writes a new
 * one.
 */
public final class WarcWriter implements Closeable {
    private final Path path;
    private final FileChannel channel;

    private WarcWriter(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    /** Creates a new WARC file, which must not exist yet, and writes its warcinfo record with these fields. */
    public static WarcWriter create(Path path, Map<String, String> info) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        WarcWriter writer = new WarcWriter(path, channel);
        try {
            StringBuilder fields = new StringBuilder();
            fields.append("format: WARC File Format 1.1\r\n");
            info.forEach((name, value) -> fields.append(clean(name)).append(": ").append(clean(value)).append("\r\n"));
            writer.write("warcinfo", null, Instant.now(), "application/warc-fields",
                    fields.toString().getBytes(StandardCharsets.UTF_8), false, path.getFileName().toString());
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        return writer;
    }

    public Path path() {
        return path;
    }

    /** Saves a fetched page. */
    public synchronized void write(Response response) throws IOException {
        ByteArrayOutputStream block = new ByteArrayOutputStream(response.body().length + 512);
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(response.status()).append(' ').append(reason(response.status())).append("\r\n");
        response.headers().forEach((name, value) -> {
            // The body is stored as it came off the connection, chunked framing aside, so that header goes.
            if (!name.equals("transfer-encoding")) head.append(clean(name)).append(": ").append(clean(value)).append("\r\n");
        });
        head.append("\r\n");
        block.writeBytes(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        block.writeBytes(response.body());
        write("response", response.url().toString(), response.date(), "application/http;msgtype=response",
                block.toByteArray(), response.truncated(), null);
    }

    /** Forces what's been written so far to disk. */
    public synchronized void sync() throws IOException {
        channel.force(false);
    }

    /** Forces the file to disk and closes it. */
    @Override
    public synchronized void close() throws IOException {
        if (!channel.isOpen()) return;
        try (channel) {
            channel.force(false);
        }
    }

    private void write(String type, String target, Instant date, String contentType, byte[] block, boolean truncated,
                       String filename) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("WARC/1.1\r\n");
        head.append("WARC-Type: ").append(type).append("\r\n");
        head.append("WARC-Record-ID: <urn:uuid:").append(UUID.randomUUID()).append(">\r\n");
        head.append("WARC-Date: ").append(DateTimeFormatter.ISO_INSTANT.format(date.truncatedTo(ChronoUnit.SECONDS)))
                .append("\r\n");
        if (target != null) head.append("WARC-Target-URI: ").append(target).append("\r\n");
        if (filename != null) head.append("WARC-Filename: ").append(clean(filename)).append("\r\n");
        if (truncated) head.append("WARC-Truncated: length\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(block.length).append("\r\n\r\n");
        ByteArrayOutputStream compressed = new ByteArrayOutputStream(block.length / 3 + 256);
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(head.toString().getBytes(StandardCharsets.UTF_8));
            gzip.write(block);
            gzip.write("\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        ByteBuffer buffer = ByteBuffer.wrap(compressed.toByteArray());
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    /** A header value with no line breaks, which would end the header early. */
    private static String clean(String value) {
        return value.replace('\r', ' ').replace('\n', ' ');
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 203 -> "Non-Authoritative Information";
            case 204 -> "No Content";
            case 206 -> "Partial Content";
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 303 -> "See Other";
            case 304 -> "Not Modified";
            case 307 -> "Temporary Redirect";
            case 308 -> "Permanent Redirect";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 410 -> "Gone";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "";
        };
    }
}
