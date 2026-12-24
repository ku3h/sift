package io.github.ku3h.sift.crawl;

import io.github.ku3h.sift.index.Document;
import io.github.ku3h.sift.index.IndexWriter;
import java.io.IOException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Crawls a few sites, politely, into an index.
 *
 * <p>It starts from the seed addresses and follows links, staying on the seeds' hosts, with or without
 * {@code www.}. Before anything else on an origin (scheme, host and port) it reads robots.txt and then obeys it. It
 * sends each origin one request at a time and waits between them: the crawl's delay, or the site's Crawl-delay if
 * that's longer (up to {@link Config#maxCrawlDelay()}), and longer again after a 429 or 503, as long as the
 * Retry-After header asks. Different origins are crawled at the same time, each fetch on a virtual thread.
 *
 * <p>Every response is saved to the WARC file, when there is one. A page is indexed if it's HTML with status 200,
 * doesn't ask not to be indexed, has some text, and isn't a near-duplicate of a page already indexed; its links are
 * followed unless it asks otherwise, up to {@link Config#maxDepth()} links from a seed. The index is committed every
 * {@link Config#commitEvery()} pages and at the end, the WARC file forced to disk first, so the index never holds a
 * page the WARC file could lose.
 */
public final class Crawler {
    /** How the crawler introduces itself, with a page about it, as polite crawlers do. */
    public static final String USER_AGENT = "Siftbot/0.1 (+https://github.com/ku3h/sift)";
    /** The name robots.txt files can give rules for. */
    public static final String PRODUCT_TOKEN = "siftbot";

    private static final String ACCEPT_HTML = "text/html,application/xhtml+xml;q=0.9,*/*;q=0.1";
    private static final String ACCEPT_ROBOTS = "text/plain,*/*;q=0.1";
    private static final int MAX_ROBOTS_REDIRECTS = 5;
    private static final int MAX_RETRIES = 2;
    private static final Duration MIN_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(2);
    /** The most of one page a crawl can be set to keep. */
    public static final long MAX_PAGE_BYTES = 1L << 30;

    /**
     * How a crawl goes.
     *
     * @param seeds         where it starts; it stays on these hosts
     * @param maxPages      the most pages it asks for, whatever the answer; robots.txt files don't count
     * @param maxDepth      the most links it follows away from a seed
     * @param delay         the least time between two requests to one origin
     * @param maxCrawlDelay the longest Crawl-delay it honours; a site asking for more gets this
     * @param maxInFlight   the most requests at once, to different origins
     * @param maxPageBytes  the most of a page it keeps, up to {@link #MAX_PAGE_BYTES}; the rest is cut off
     * @param timeout       how long one fetch may take, start to finish
     * @param commitEvery   how many pages it indexes between commits
     * @param userAgent     the User-Agent header it sends
     */
    public record Config(List<Url> seeds, int maxPages, int maxDepth, Duration delay, Duration maxCrawlDelay,
                         int maxInFlight, long maxPageBytes, Duration timeout, int commitEvery, String userAgent) {
        public Config {
            seeds = List.copyOf(seeds);
            if (seeds.isEmpty()) throw new IllegalArgumentException("a crawl needs at least one seed");
            if (maxPages < 1 || maxDepth < 0 || maxInFlight < 1 || maxPageBytes < 1 || commitEvery < 1) {
                throw new IllegalArgumentException("limits must be positive");
            }
            if (maxPageBytes > MAX_PAGE_BYTES) throw new IllegalArgumentException("a page can be at most 1 GiB");
            if (delay.isNegative() || maxCrawlDelay.isNegative() || timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("durations must be positive");
            }
        }

        /**
         * A thousand pages, ten links deep, a second between requests to a site (or the site's Crawl-delay, up to five
         * minutes), 32 requests at once, 30 seconds a fetch, 5 MiB a page, and a commit every 500 pages.
         */
        public static Config of(List<Url> seeds) {
            return new Config(seeds, 1000, 10, Duration.ofSeconds(1), Duration.ofMinutes(5), 32, 5L << 20,
                    Duration.ofSeconds(30), 500, USER_AGENT);
        }

        public Config withMaxPages(int maxPages) {
            return new Config(seeds, maxPages, maxDepth, delay, maxCrawlDelay, maxInFlight, maxPageBytes, timeout,
                    commitEvery, userAgent);
        }

        public Config withMaxDepth(int maxDepth) {
            return new Config(seeds, maxPages, maxDepth, delay, maxCrawlDelay, maxInFlight, maxPageBytes, timeout,
                    commitEvery, userAgent);
        }

        public Config withDelay(Duration delay) {
            return new Config(seeds, maxPages, maxDepth, delay, maxCrawlDelay, maxInFlight, maxPageBytes, timeout,
                    commitEvery, userAgent);
        }

        public Config withTimeout(Duration timeout) {
            return new Config(seeds, maxPages, maxDepth, delay, maxCrawlDelay, maxInFlight, maxPageBytes, timeout,
                    commitEvery, userAgent);
        }

        public Config withMaxPageBytes(long maxPageBytes) {
            return new Config(seeds, maxPages, maxDepth, delay, maxCrawlDelay, maxInFlight, maxPageBytes, timeout,
                    commitEvery, userAgent);
        }

        public Config withCommitEvery(int commitEvery) {
            return new Config(seeds, maxPages, maxDepth, delay, maxCrawlDelay, maxInFlight, maxPageBytes, timeout,
                    commitEvery, userAgent);
        }
    }

    /**
     * What a crawl did.
     *
     * @param fetched    pages fetched, whatever their status
     * @param indexed    pages added to the index
     * @param duplicates pages left out as near-duplicates of others
     * @param blocked    addresses robots.txt didn't allow, never fetched
     * @param redirects  responses that sent it somewhere else; the new address is queued like a link
     * @param skipped    pages fetched but not indexed for another reason: not HTML, not status 200, no text, or
     *                   asking not to be indexed
     * @param failed     fetches that failed: no connection, too slow, or a body that couldn't be decoded
     * @param took       how long the crawl took
     */
    public record Report(int fetched, int indexed, int duplicates, int blocked, int redirects, int skipped,
                         int failed, Duration took) {
    }

    /** One origin: its queue of addresses, its robots.txt, and when it may next be sent a request. */
    private static final class Host {
        final Url origin;
        final ArrayDeque<Item> queue = new ArrayDeque<>();
        RobotsTxt robots; // null until read
        long readyAt; // System.nanoTime() of the next request allowed
        long backoff; // extra wait after a 429 or 503, in nanoseconds
        boolean busy; // a request is out
        boolean scheduled; // in the ready queue

        Host(Url origin) {
            this.origin = origin;
        }
    }

    private record Item(Url url, int depth, int attempt) {
    }

    private final Config config;
    private final IndexWriter writer;
    private final WarcWriter warc;
    private final Set<String> scope = new HashSet<>(); // the seeds' hosts, without www.
    private final Set<String> scopePorts = new HashSet<>(); // host:port for seeds on a port that isn't the usual one
    private final NearDuplicates nearDuplicates = new NearDuplicates();
    private final ReentrantLock commitLock = new ReentrantLock(); // not synchronized: Java 21 would pin the virtual thread

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Map<String, Host> hosts = new HashMap<>();
    private final PriorityQueue<Host> ready = new PriorityQueue<>(Comparator.comparingLong(host -> host.readyAt));
    private final Set<String> seen = new HashSet<>();
    private int inFlight;
    private int started;
    private boolean ran;
    private volatile long startedAt;
    private boolean stopping;
    private Throwable failure;

    private final AtomicInteger fetched = new AtomicInteger();
    private final AtomicInteger indexed = new AtomicInteger();
    private final AtomicInteger duplicates = new AtomicInteger();
    private final AtomicInteger blocked = new AtomicInteger();
    private final AtomicInteger redirects = new AtomicInteger();
    private final AtomicInteger skipped = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();

    /** A crawl into this index, saving every response to {@code warc} unless it's null. */
    public Crawler(Config config, IndexWriter writer, WarcWriter warc) {
        this.config = config;
        this.writer = writer;
        this.warc = warc;
        for (Url seed : config.seeds()) {
            scope.add(withoutWww(seed.host()));
            if (seed.port() >= 0) scopePorts.add(withoutWww(seed.host()) + ":" + seed.port());
        }
    }

    /**
     * Crawls until there's nothing left in scope, the page limit is reached, or {@link #stop()} is called, then
     * commits the index. A crawler runs once.
     */
    public Report run() throws IOException, InterruptedException {
        lock.lock();
        try {
            if (ran) throw new IllegalStateException("this crawler has already run");
            ran = true;
        } finally {
            lock.unlock();
        }
        startedAt = System.nanoTime();
        try (Fetcher fetcher = new Fetcher(config.userAgent(), config.timeout());
             ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            lock.lock();
            try {
                for (Url seed : config.seeds()) enqueue(seed, 0);
                schedule(workers, fetcher);
            } finally {
                stopping = true;
                lock.unlock();
            }
        }
        if (failure instanceof IOException e) throw e;
        if (failure instanceof RuntimeException e) throw e;
        if (failure instanceof Error e) throw e;
        if (failure != null) throw new IOException("the crawl failed", failure);
        commit();
        return progress();
    }

    /** What the crawl has done so far. It can be asked from any thread while the crawl runs. */
    public Report progress() {
        long start = startedAt;
        Duration took = start == 0 ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - start);
        return new Report(fetched.get(), indexed.get(), duplicates.get(), blocked.get(), redirects.get(),
                skipped.get(), failed.get(), took);
    }

    /** Asks a running crawl to stop: requests already out finish, and their pages are indexed and committed. */
    public void stop() {
        lock.lock();
        try {
            stopping = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Hands out requests as origins become ready, until there's nothing left to do. Runs holding the lock. */
    private void schedule(ExecutorService workers, Fetcher fetcher) throws InterruptedException {
        while (true) {
            if (stopping || started >= config.maxPages()) {
                if (inFlight == 0) return;
                changed.await();
                continue;
            }
            Host host = ready.peek();
            if (host == null) {
                if (inFlight == 0) return; // nothing queued and nothing out: done
                changed.await();
                continue;
            }
            long wait = host.readyAt - System.nanoTime();
            if (wait > 0) {
                changed.awaitNanos(wait);
                continue;
            }
            if (inFlight >= config.maxInFlight()) {
                changed.await();
                continue;
            }
            ready.poll();
            host.scheduled = false;
            Item item = null;
            if (host.robots != null) {
                item = nextAllowed(host);
                if (item == null) continue; // everything left on this origin is disallowed
                started++;
            }
            host.busy = true;
            inFlight++;
            Item task = item;
            workers.execute(() -> work(host, task, fetcher));
        }
    }

    private Item nextAllowed(Host host) {
        for (Item item = host.queue.poll(); item != null; item = host.queue.poll()) {
            if (host.robots.allows(item.url().pathAndQuery())) return item;
            blocked.incrementAndGet();
        }
        return null;
    }

    /** Reads the origin's robots.txt if {@code item} is null, or else fetches the page, then frees the origin. */
    private void work(Host host, Item item, Fetcher fetcher) {
        RobotsTxt robots = null;
        try {
            if (item == null) robots = readRobots(host.origin, fetcher);
            else visit(host, item, fetcher);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) { // the index or the WARC file failed: nothing more can be saved, so stop
            lock.lock();
            try {
                if (failure == null) failure = t;
                stopping = true;
            } finally {
                lock.unlock();
            }
        } finally {
            lock.lock();
            try {
                if (item == null) host.robots = robots == null ? RobotsTxt.DISALLOW_ALL : robots;
                host.busy = false;
                inFlight--;
                host.readyAt = System.nanoTime() + gap(host);
                if (!host.queue.isEmpty()) enqueueHost(host);
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    /** How long an origin waits between requests. */
    private long gap(Host host) {
        long gap = config.delay().toNanos();
        if (host.robots != null && host.robots.crawlDelay().isPresent()) {
            Duration asked = host.robots.crawlDelay().get();
            Duration honoured = asked.compareTo(config.maxCrawlDelay()) > 0 ? config.maxCrawlDelay() : asked;
            gap = Math.max(gap, honoured.toNanos());
        }
        return gap + host.backoff;
    }

    private void visit(Host host, Item item, Fetcher fetcher) throws IOException, InterruptedException {
        Response response;
        try {
            response = fetcher.get(item.url(), ACCEPT_HTML, config.maxPageBytes());
        } catch (IOException e) {
            failed.incrementAndGet();
            return;
        }
        fetched.incrementAndGet();
        if (warc != null) warc.write(response);
        int status = response.status();
        lock.lock();
        try {
            if (status == 429 || status == 503) {
                host.backoff = Math.min(MAX_BACKOFF.toNanos(), Math.max(host.backoff * 2, retryAfter(response)));
                if (item.attempt() < MAX_RETRIES) host.queue.addFirst(new Item(item.url(), item.depth(), item.attempt() + 1));
                else skipped.incrementAndGet();
                return;
            }
            host.backoff = 0;
            if (response.isRedirect()) {
                redirects.incrementAndGet();
                enqueue(response.location(), item.depth());
                return;
            }
        } finally {
            lock.unlock();
        }
        if (status != 200 || !response.isHtml()) {
            skipped.incrementAndGet();
            return;
        }
        HtmlPage page;
        try {
            page = HtmlParser.parse(response.text(), item.url());
        } catch (IOException e) { // compressed in a way it can't undo
            failed.incrementAndGet();
            return;
        }
        if (!page.noFollow() && item.depth() < config.maxDepth()) {
            lock.lock();
            try {
                for (Url link : page.links()) enqueue(link, item.depth() + 1);
            } finally {
                lock.unlock();
            }
        }
        switch (index(writer, nearDuplicates, item.url(), page)) {
            case INDEXED -> {
                if (indexed.incrementAndGet() % config.commitEvery() == 0) commit();
            }
            case DUPLICATE -> duplicates.incrementAndGet();
            case NOT_INDEXED -> skipped.incrementAndGet();
        }
    }

    /**
     * Indexes the pages saved in a WARC file, choosing them as a crawl does, without fetching anything. Every
     * response read counts as fetched, and nothing is followed. Near-duplicates are judged against the pages indexed
     * in this call. The caller commits, and can ask the reader afterwards whether the file ended in a damaged record.
     */
    public static Report reindex(IndexWriter writer, WarcReader reader) throws IOException {
        long start = System.nanoTime();
        NearDuplicates nearDuplicates = new NearDuplicates();
        int read = 0, indexed = 0, duplicates = 0, redirects = 0, skipped = 0, failed = 0;
        for (Response response = reader.next(); response != null; response = reader.next()) {
            read++;
            if (response.isRedirect()) {
                redirects++;
                continue;
            }
            if (response.status() != 200 || !response.isHtml()) {
                skipped++;
                continue;
            }
            HtmlPage page;
            try {
                page = HtmlParser.parse(response.text(), response.url());
            } catch (IOException e) {
                failed++;
                continue;
            }
            switch (index(writer, nearDuplicates, response.url(), page)) {
                case INDEXED -> indexed++;
                case DUPLICATE -> duplicates++;
                case NOT_INDEXED -> skipped++;
            }
        }
        return new Report(read, indexed, duplicates, 0, redirects, skipped, failed,
                Duration.ofNanos(System.nanoTime() - start));
    }

    /** What happened to a page handed to {@link #index}. */
    enum Outcome { INDEXED, DUPLICATE, NOT_INDEXED }

    /**
     * Indexes a page, replacing any page already indexed at its address, unless it asks not to be indexed, has no
     * text, or is a near-duplicate of a page indexed before. Crawling and rebuilding from WARC files both use this.
     */
    static Outcome index(IndexWriter writer, NearDuplicates nearDuplicates, Url url, HtmlPage page) throws IOException {
        if (page.noIndex() || page.text().isBlank()) return Outcome.NOT_INDEXED;
        if (!nearDuplicates.add(SimHash.of(page.text()))) return Outcome.DUPLICATE;
        writer.update(new Document(url.toString(), page.title(), page.text()));
        return Outcome.INDEXED;
    }

    /** Commits the index, the WARC file forced to disk first, so the index never holds a page the WARC file could lose. */
    private void commit() throws IOException {
        commitLock.lock();
        try {
            if (warc != null) warc.sync();
            writer.commit();
        } finally {
            commitLock.unlock();
        }
    }

    /**
     * Reads an origin's robots.txt, following up to five redirects, as RFC 9309 asks, with the crawl's delay before
     * each. A robots.txt that can't be reached or read means stay away; one that doesn't exist means no rules.
     */
    private RobotsTxt readRobots(Url origin, Fetcher fetcher) throws InterruptedException {
        Url url = origin.resolve("/robots.txt");
        for (int hop = 0; hop <= MAX_ROBOTS_REDIRECTS; hop++) {
            if (hop > 0) Thread.sleep(config.delay());
            Response response;
            try {
                response = fetcher.get(url, ACCEPT_ROBOTS, RobotsTxt.MAX_LENGTH);
            } catch (IOException e) {
                return RobotsTxt.DISALLOW_ALL;
            }
            if (response.isRedirect()) {
                url = response.location();
                continue;
            }
            if (response.status() < 200 || response.status() >= 300) return RobotsTxt.forStatus(response.status());
            try {
                return RobotsTxt.parse(response.text(), PRODUCT_TOKEN);
            } catch (IOException e) {
                return RobotsTxt.DISALLOW_ALL;
            }
        }
        return RobotsTxt.ALLOW_ALL; // more than five redirects: the RFC says it may be taken as missing
    }

    /**
     * How long a 429 or 503 asks the crawler to wait, in nanoseconds: the Retry-After header's seconds or date, kept
     * between a second and two minutes.
     */
    static long retryAfter(Response response) {
        Duration wait = Duration.ZERO;
        String value = response.header("retry-after");
        if (value != null) {
            value = value.strip();
            if (value.matches("[0-9]+")) {
                wait = value.length() > 9 ? MAX_BACKOFF : Duration.ofSeconds(Long.parseLong(value));
            } else {
                try {
                    ZonedDateTime when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
                    wait = Duration.between(response.date(), when.toInstant());
                } catch (DateTimeParseException e) {
                    // neither seconds nor a date: wait the least
                }
            }
        }
        if (wait.compareTo(MIN_BACKOFF) < 0) wait = MIN_BACKOFF;
        if (wait.compareTo(MAX_BACKOFF) > 0) wait = MAX_BACKOFF;
        return wait.toNanos();
    }

    /** Queues an address if it's in scope and new. Runs holding the lock. */
    private void enqueue(Url url, int depth) {
        // Never more addresses than it could still ask for: one page can hold a hundred thousand links. Blocked ones
        // are taken back out of the count, since they never use up a request.
        if (url == null || !inScope(url) || seen.size() - blocked.get() >= config.maxPages() || !seen.add(url.toString())) return;
        Host host = hosts.computeIfAbsent(url.origin(), origin -> new Host(Url.parse(origin + "/")));
        host.queue.add(new Item(url, depth, 0));
        if (!host.busy && !host.scheduled) enqueueHost(host);
    }

    private void enqueueHost(Host host) {
        host.scheduled = true;
        ready.add(host);
        changed.signalAll();
    }

    /**
     * Whether an address is on one of the seeds' sites: the same host, give or take www., on the usual port or the
     * seed's own. Each port is a server with its own robots.txt, so following links to any port would let a page
     * make the crawler scan its host's ports.
     */
    private boolean inScope(Url url) {
        String host = withoutWww(url.host());
        return scope.contains(host) && (url.port() < 0 || scopePorts.contains(host + ":" + url.port()));
    }

    /** How many addresses it has queued so far, for the tests. */
    int addressesQueued() {
        lock.lock();
        try {
            return seen.size();
        } finally {
            lock.unlock();
        }
    }

    private static String withoutWww(String host) {
        return host.startsWith("www.") ? host.substring(4) : host;
    }
}
