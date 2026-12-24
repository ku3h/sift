package io.github.ku3h.sift.crawl;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Fetches pages over HTTP, one request a call, on virtual threads. It never follows a redirect itself: the crawler
 * checks a redirect's target against robots.txt and the crawl's scope like any other link.
 *
 * <p>Every fetch has a deadline for the whole exchange, body included, so a server that sends a byte a minute can't
 * hold a crawler up, and a size limit: a body over it is cut short, and the response says so.
 */
final class Fetcher implements AutoCloseable {
    private final String userAgent;
    private final Duration timeout;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient client;

    Fetcher(String userAgent, Duration timeout) {
        this.userAgent = userAgent;
        this.timeout = timeout;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                .executor(executor)
                .build();
    }

    /** Fetches a page, keeping at most {@code maxBytes} of its body. */
    Response get(Url url, String accept, long maxBytes) throws IOException, InterruptedException {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url.toString()))
                    .timeout(timeout)
                    .header("User-Agent", userAgent)
                    .header("Accept", accept)
                    .header("Accept-Encoding", "gzip")
                    .GET()
                    .build();
        } catch (IllegalArgumentException e) {
            throw new IOException("can't request " + url, e);
        }
        Instant date = Instant.now();
        CompletableFuture<HttpResponse<Body>> exchange = client.sendAsync(request, info -> new CappedBody(maxBytes));
        HttpResponse<Body> response;
        try {
            response = exchange.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw new HttpTimeoutException("no complete response from " + url + " within " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            exchange.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException("fetching " + url + " failed", cause);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        response.headers().map().forEach((name, values) -> {
            if (!name.startsWith(":")) headers.put(name, String.join(", ", values));
        });
        Body body = response.body();
        return new Response(url, date, response.statusCode(), headers, body.bytes, body.truncated);
    }

    @Override
    public void close() {
        client.shutdownNow();
        executor.shutdownNow();
    }

    private record Body(byte[] bytes, boolean truncated) {
    }

    /** Keeps the first {@code max} bytes of a body, and stops reading once it has them. */
    private static final class CappedBody implements HttpResponse.BodySubscriber<Body> {
        private final long max;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<Body> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        CappedBody(long max) {
            this.max = max;
        }

        @Override
        public CompletionStage<Body> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                int take = (int) Math.min(buffer.remaining(), max - bytes.size());
                byte[] chunk = new byte[take];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
                if (buffer.hasRemaining()) { // more than the limit: keep what fits and stop reading
                    subscription.cancel();
                    result.complete(new Body(bytes.toByteArray(), true));
                    return;
                }
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(new Body(bytes.toByteArray(), false));
        }
    }
}
