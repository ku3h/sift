package io.github.ku3h.sift.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.ku3h.sift.analysis.Analyzer;
import io.github.ku3h.sift.index.DiskIndex;
import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.search.Bm25;
import io.github.ku3h.sift.search.Hit;
import io.github.ku3h.sift.search.Query;
import io.github.ku3h.sift.search.QueryParser;
import io.github.ku3h.sift.search.Results;
import io.github.ku3h.sift.search.Searcher;
import io.github.ku3h.sift.search.Snippet;
import io.github.ku3h.sift.search.Snippets;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serves searches over HTTP, with the JDK's built-in server and a virtual thread for each request.
 *
 * <p>{@code GET /search?q=…} answers in JSON: how many pages matched, how long the search and the snippets took,
 * and the best pages with their addresses, titles, scores and snippets; {@code offset} and {@code limit} page
 * through them. {@code total} counts every match unless {@code exact} is false, when it's how many were scored, as
 * {@link Results} explains. {@code GET /} is a search page, built on the server, so it works without JavaScript.
 *
 * <p>Each search reads one commit of the index from start to finish. Before a search, at most once a second, the
 * server checks for a newer commit and opens it if there is one. Searches still running on the old commit finish
 * there, and it's closed after the last of them. A running search is never interrupted, because Java closes a file
 * for every reader at once when a thread reading it is interrupted.
 */
public final class SearchServer implements AutoCloseable {
    /** The longest query accepted, in characters. */
    static final int MAX_QUERY = 500;
    /** The most results on one page. */
    static final int MAX_LIMIT = 50;
    /** How far into the results a page can start. */
    static final int MAX_OFFSET = 1000;
    /** The page size when a request doesn't say. */
    static final int DEFAULT_LIMIT = 10;
    /** The longest query string read, in characters, before any decoding. */
    static final int MAX_ADDRESS = 8192;
    private static final System.Logger LOG = System.getLogger(SearchServer.class.getName());

    /** A search's answer, for the page and the JSON alike. */
    record Answer(String query, int offset, int limit, int total, boolean exact, boolean more, List<Found> found,
                  long searchNanos, long snippetNanos) {
    }

    /** One page found. */
    record Found(String url, String title, double score, Snippet snippet) {
    }

    /** A request the server can't answer, with the reason. */
    private static final class BadRequest extends Exception {
        private static final long serialVersionUID = 1L;

        BadRequest(String message) {
            super(message);
        }
    }

    /** One commit of the index, kept open for as long as a search, or the server itself, still needs it. */
    private final class OpenIndex {
        final DiskIndex index;
        final Searcher searcher;
        private final AtomicInteger users = new AtomicInteger(1); // the server is the first

        OpenIndex(DiskIndex index) {
            this.index = index;
            this.searcher = new Searcher(index, Bm25.DEFAULT);
            openIndexes.incrementAndGet();
        }

        /** Takes a share of it, unless it has already been closed. */
        boolean use() {
            for (int now = users.get(); now > 0; now = users.get()) {
                if (users.compareAndSet(now, now + 1)) return true;
            }
            return false;
        }

        /** Gives a share back. The last one closes it. */
        void done() {
            if (users.decrementAndGet() == 0) {
                openIndexes.decrementAndGet();
                try {
                    index.close();
                } catch (IOException e) {
                    // closing files only read from doesn't fail in practice, and there's no one to tell
                }
            }
        }
    }

    private final Path dir;
    private final long refreshNanos;
    private final QueryParser parser = new QueryParser(Analyzer.english());
    private final Snippets snippets = new Snippets(Analyzer.english());
    private final HttpServer server;
    private final ExecutorService executor;
    private final ReentrantLock refreshing = new ReentrantLock();
    private final AtomicInteger openIndexes = new AtomicInteger();
    private final AtomicInteger running = new AtomicInteger(); // requests being answered right now
    private volatile OpenIndex current;
    private volatile long checkedAt;
    private volatile boolean closed;

    private SearchServer(Path dir, Duration refreshEvery, HttpServer server, DiskIndex index) {
        this.dir = dir;
        this.refreshNanos = refreshEvery.toNanos();
        this.server = server;
        this.current = new OpenIndex(index);
        this.checkedAt = System.nanoTime();
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    /** Starts serving the index in {@code dir} at an address; port 0 picks a free port. */
    public static SearchServer start(Path dir, InetSocketAddress address) throws IOException {
        return start(dir, address, Duration.ofSeconds(1));
    }

    /** The same, checking for a newer commit at most once every {@code refreshEvery}. */
    static SearchServer start(Path dir, InetSocketAddress address, Duration refreshEvery) throws IOException {
        DiskIndex index = DiskIndex.open(dir);
        try {
            if (index.generation() == 0) throw new IOException("there's no index at " + dir);
            return new SearchServer(dir, refreshEvery, HttpServer.create(address, 0), index);
        } catch (IOException | RuntimeException e) {
            index.close();
            throw e;
        }
    }

    /** Where it's listening. */
    public InetSocketAddress address() {
        return server.getAddress();
    }

    /** How many commits it has open: one, plus any old ones that searches are still finishing on. */
    int openIndexes() {
        return openIndexes.get();
    }

    /** Stops taking requests, lets the ones already running finish, and closes the index. */
    @Override
    public void close() {
        refreshing.lock();
        try {
            if (closed) return;
            closed = true;
        } finally {
            refreshing.unlock();
        }
        // Requests already running get a second to send their answers. Java 21's server waits out the whole second
        // even when nothing is running, so it only gets one when something is.
        server.stop(running.get() == 0 ? 0 : 1);
        executor.close(); // waits for the requests still running, and never interrupts them
        current.done();
    }

    private void handle(HttpExchange exchange) throws IOException {
        running.incrementAndGet();
        try (exchange) {
            Headers headers = exchange.getResponseHeaders();
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "no-referrer");
            String method = exchange.getRequestMethod();
            boolean head = method.equals("HEAD");
            if (!head && !method.equals("GET")) {
                headers.set("Allow", "GET, HEAD");
                send(exchange, 405, "text/plain; charset=utf-8", "Only GET and HEAD work here.\n", false);
                return;
            }
            String path = Objects.requireNonNullElse(exchange.getRequestURI().getRawPath(), ""); // none in mailto:x
            String rawQuery = exchange.getRequestURI().getRawQuery();
            try {
                switch (path) {
                    case "/" -> page(exchange, rawQuery, head);
                    case "/search" -> api(exchange, rawQuery, head);
                    default -> send(exchange, 404, "text/plain; charset=utf-8", "There's nothing here.\n", head);
                }
            } catch (RuntimeException e) { // a bug, or a disk that failed
                LOG.log(System.Logger.Level.ERROR, "Answering " + method + " " + exchange.getRequestURI() + " failed", e);
                if (exchange.getResponseCode() == -1) {
                    send(exchange, 500, "text/plain; charset=utf-8", "The search failed.\n", head);
                }
            }
        } finally {
            running.decrementAndGet();
        }
    }

    private void api(HttpExchange exchange, String rawQuery, boolean head) throws IOException {
        Json json = new Json();
        int status = 200;
        try {
            Map<String, String> parameters = parameters(rawQuery);
            String q = parameters.get("q");
            if (q == null || q.isBlank()) throw new BadRequest("add q, the words to search for");
            write(json, search(q, parameters));
        } catch (BadRequest e) {
            status = 400;
            json.open().name("error").value(e.getMessage()).close();
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        send(exchange, status, "application/json; charset=utf-8", json + "\n", head);
    }

    private void page(HttpExchange exchange, String rawQuery, boolean head) throws IOException {
        String q = null;
        String html;
        int status = 200;
        try {
            Map<String, String> parameters = parameters(rawQuery);
            q = parameters.get("q");
            html = q == null || q.isBlank() ? SearchPage.render(q, null, null) : SearchPage.render(q, search(q, parameters), null);
        } catch (BadRequest e) {
            status = 400;
            html = SearchPage.render(q, null, "That search didn't work: " + e.getMessage() + ".");
        }
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Security-Policy", SearchPage.POLICY);
        headers.set("Cache-Control", "no-store");
        send(exchange, status, "text/html; charset=utf-8", html, head);
    }

    private Answer search(String q, Map<String, String> parameters) throws BadRequest {
        if (q.length() > MAX_QUERY) throw new BadRequest("a query can be at most " + MAX_QUERY + " characters");
        int offset = number(parameters, "offset", 0, 0, MAX_OFFSET);
        int limit = number(parameters, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        OpenIndex open = use();
        try {
            long start = System.nanoTime();
            Query query = parser.parse(q);
            Results results = open.searcher.search(query, offset + limit + 1); // one more, to know if there's a next page
            long searched = System.nanoTime();
            List<Hit> hits = results.hits();
            List<Found> found = new ArrayList<>();
            for (int i = offset; i < Math.min(hits.size(), offset + limit); i++) {
                Document page = open.index.document(hits.get(i).doc());
                found.add(new Found(page.url(), page.title(), hits.get(i).score(), snippets.snippet(page.body(), query)));
            }
            return new Answer(q, offset, limit, results.totalMatches(), results.exact(), hits.size() > offset + limit,
                    found, searched - start, System.nanoTime() - searched);
        } finally {
            open.done();
        }
    }

    /** A share of the newest commit, after checking for a newer one if it's time to. */
    private OpenIndex use() {
        refresh();
        while (true) {
            OpenIndex open = current;
            if (open.use()) return open;
            if (closed) throw new IllegalStateException("the server is closed");
            // it was replaced and closed between reading it and taking a share: take the new one
        }
    }

    private void refresh() {
        if (System.nanoTime() - checkedAt < refreshNanos || !refreshing.tryLock()) return;
        try {
            if (closed) return;
            checkedAt = System.nanoTime();
            long latest = DiskIndex.latestGeneration(dir);
            OpenIndex old = current;
            if (latest == 0 || latest == old.index.generation()) return;
            current = new OpenIndex(DiskIndex.open(dir));
            old.done();
        } catch (IOException | UncheckedIOException e) {
            // keep answering from the commit already open, and try again next time
        } finally {
            refreshing.unlock();
        }
    }

    private static void write(Json json, Answer answer) {
        json.open()
                .name("query").value(answer.query())
                .name("total").value(answer.total())
                .name("exact").value(answer.exact())
                .name("offset").value(answer.offset())
                .name("more").value(answer.more())
                .name("timings_ms").open()
                .name("search").value(answer.searchNanos() / 1e6, 3)
                .name("snippets").value(answer.snippetNanos() / 1e6, 3)
                .close()
                .name("results").openList();
        for (Found found : answer.found()) {
            json.open()
                    .name("url").value(found.url())
                    .name("title").value(found.title())
                    .name("score").value(found.score())
                    .name("snippet").open()
                    .name("text").value(found.snippet().text())
                    .name("highlights").openList();
            for (Snippet.Highlight highlight : found.snippet().highlights()) {
                json.openList().value(highlight.start()).value(highlight.end()).closeList();
            }
            json.closeList().close().close();
        }
        json.closeList().close();
    }

    /** The parameters of a query string; the first of a name counts. */
    private static Map<String, String> parameters(String rawQuery) throws BadRequest {
        Map<String, String> parameters = new HashMap<>();
        if (rawQuery == null) return parameters;
        if (rawQuery.length() > MAX_ADDRESS) throw new BadRequest("the address is too long");
        rawQuery = unescapedBytesAsUtf8(rawQuery);
        try {
            for (String pair : rawQuery.split("&")) {
                if (pair.isEmpty()) continue;
                int equals = pair.indexOf('=');
                String name = URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), UTF_8);
                String value = equals < 0 ? "" : URLDecoder.decode(pair.substring(equals + 1), UTF_8);
                parameters.putIfAbsent(name, value);
            }
        } catch (IllegalArgumentException e) {
            throw new BadRequest("the address has a broken % escape");
        }
        return parameters;
    }

    /**
     * Letters a client sent without escaping them, like curl does with {@code q=café}. The JDK's server reads each
     * byte of the address as one character, so the two bytes of "é" arrive as "Ã©"; read together they're UTF-8.
     */
    private static String unescapedBytesAsUtf8(String rawQuery) {
        boolean raw = false;
        for (int i = 0; i < rawQuery.length(); i++) {
            char c = rawQuery.charAt(i);
            if (c > 0xFF) return rawQuery; // not bytes read one by one after all: leave it
            raw |= c >= 0x80;
        }
        return raw ? new String(rawQuery.getBytes(StandardCharsets.ISO_8859_1), UTF_8) : rawQuery;
    }

    private static int number(Map<String, String> parameters, String name, int fallback, int min, int max) throws BadRequest {
        String value = parameters.get(name);
        if (value == null) return fallback;
        try {
            // Plain digits only: parseInt would also take "+5", and digits from other scripts like "٣".
            if (value.isEmpty() || value.length() > 9 || !value.chars().allMatch(c -> c >= '0' && c <= '9')) {
                throw new NumberFormatException(value);
            }
            int number = Integer.parseInt(value);
            if (number >= min && number <= max) return number;
        } catch (NumberFormatException e) {
            // said below
        }
        throw new BadRequest(name + " must be a whole number from " + min + " to " + max);
    }

    private static void send(HttpExchange exchange, int status, String type, String body, boolean head) throws IOException {
        byte[] bytes = body.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        if (head) {
            exchange.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
