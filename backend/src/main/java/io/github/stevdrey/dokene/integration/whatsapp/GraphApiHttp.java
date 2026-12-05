// ABOUTME: Bounded, redirect-free GET and POST against the configured Graph API base URL, shared by the WhatsApp adapters.
// ABOUTME: One caller-owned deadline covers headers and body; the body is capped while streaming; the token stays here.
package io.github.stevdrey.dokene.integration.whatsapp;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import javax.net.ssl.SSLHandshakeException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/** One instance (and one {@link HttpClient}, so one connection pool) serves every Graph adapter. */
@Component
@EnableConfigurationProperties(GraphApiProperties.class)
final class GraphApiHttp {
    /** Hard cap on the bytes read from the provider; enforced while streaming, never after buffering. */
    static final int MAX_BODY_BYTES = 262_144;
    /** Graph cursors are opaque base64-like tokens; anything else is not sent back. */
    static final Pattern CURSOR = Pattern.compile("^[A-Za-z0-9_=+/-]{1,512}$");

    private final GraphApiProperties properties;
    private final HttpClient http;

    @Autowired
    GraphApiHttp(GraphApiProperties properties) {
        this(properties, client(properties));
    }

    /** Test seam only: {@code http} must refuse redirects, as the client built from the properties does. */
    GraphApiHttp(GraphApiProperties properties, HttpClient http) {
        this.properties = Objects.requireNonNull(properties, "Properties are required");
        this.http = Objects.requireNonNull(http, "HTTP client is required");
    }

    private static HttpClient client(GraphApiProperties properties) {
        Objects.requireNonNull(properties, "Properties are required");
        // Half the operation budget for connecting, so a connect that hangs fails as a connect timeout (provably not
        // sent) before the request timeout, which cannot tell whether anything was written.
        Duration half = properties.timeout().dividedBy(2);
        return HttpClient.newBuilder().connectTimeout(half.isZero() ? properties.timeout() : half)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** A {@link System#nanoTime()} deadline for one whole operation, however many pages it reads. */
    long deadline() {
        return System.nanoTime() + properties.timeout().toNanos();
    }

    /** The configured base URL followed by {@code pathAndQuery}, which the caller has already encoded. */
    URI uri(String pathAndQuery) {
        return URI.create(properties.baseUrl().toString().replaceAll("/+$", "") + "/" + pathAndQuery);
    }

    /** The status and, for a 200 within the size and time bounds, the body bytes. */
    record Reply(int status, byte[] body) {
    }

    /** Status 0 when the deadline already passed; throws on transport failure, which callers map to unavailable. */
    Reply get(URI uri, char[] token, long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return new Reply(0, null);
        }
        try {
            HttpResponse<InputStream> response = http.send(request(uri, token, remaining).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            return new Reply(status, status == 200 ? readBody(response, deadline) : discard(response));
        } catch (IOException failure) {
            throw new IllegalStateException("Provider request failed");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Provider request interrupted");
        }
    }

    /** The outcome of one POST, which says whether the request may have reached the provider. */
    sealed interface PostOutcome {
    }

    /**
     * The request provably never left. {@code connectionTried} tells a provider that could not be reached (refused,
     * connect timeout, failed TLS handshake) from a local cause that tried no connection at all (the deadline had
     * passed, or the request could not be built).
     */
    record NotSent(boolean connectionTried) implements PostOutcome {
    }

    /** The provider answered; {@code body} is null when it exceeded the size or time bound. */
    record Responded(int status, byte[] body) implements PostOutcome {
    }

    /**
     * The request may have been received but no status arrived: a timeout or I/O failure after sending, or, when
     * {@code interrupted}, the caller's own deadline cutting the exchange short.
     */
    record Unknown(boolean interrupted) implements PostOutcome {
    }

    /**
     * Sends {@code json} once and never retries; the body of any status is read within the same bounds as
     * {@link #get}. Never throws for transport failures: they are classified by whether the request could have left.
     */
    PostOutcome post(URI uri, char[] token, byte[] json, long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return new NotSent(false);
        }
        HttpRequest request;
        try {
            request = request(uri, token, remaining).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json)).build();
        } catch (IllegalArgumentException unusable) {
            // Building the request writes nothing, so an unusable one provably never left.
            return new NotSent(false);
        }
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            return new Responded(response.statusCode(), readBody(response, deadline));
        } catch (HttpConnectTimeoutException | ConnectException | SSLHandshakeException notConnected) {
            // No connection, or no completed TLS handshake: the HTTP request is written only after both.
            return new NotSent(true);
        } catch (IOException | RuntimeException afterSending) {
            // Anything else, including a malformed response header, may follow a transmitted request.
            return new Unknown(false);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Unknown(true);
        }
    }

    private HttpRequest.Builder request(URI uri, char[] token, long remainingNanos) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofNanos(remainingNanos))
                .header("Authorization", "Bearer " + new String(token)).header("Accept", "application/json");
    }

    /** The body within the size and time bounds, or null; always closes the stream, cancelling an unread exchange. */
    private byte[] readBody(HttpResponse<InputStream> response, long deadline) throws InterruptedException {
        try (InputStream stream = response.body()) {
            long declared = response.headers().firstValueAsLong("Content-Length").orElse(0);
            return declared > MAX_BODY_BYTES ? null : readBounded(stream, deadline);
        } catch (IOException closeFailed) {
            return null;
        }
    }

    /**
     * Closes the body without reading it, which cancels the exchange; a close failure is ignored because the status
     * already arrived.
     */
    private byte[] discard(HttpResponse<InputStream> response) {
        try {
            response.body().close();
        } catch (IOException closeFailed) {
            // The status is the answer; failing to cancel the unread body says nothing more about it.
        }
        return null;
    }

    /**
     * Reads at most {@code MAX_BODY_BYTES} before {@code deadline} (nanoTime), so neither a huge or endless body nor a
     * slow drip can exhaust the heap or hold the caller. Returns null when either bound is exceeded.
     */
    private byte[] readBounded(InputStream stream, long deadline) throws InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return null;
        }
        CompletableFuture<byte[]> read = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                byte[] bytes = stream.readNBytes(MAX_BODY_BYTES + 1);
                read.complete(bytes.length > MAX_BODY_BYTES ? null : bytes);
            } catch (IOException | RuntimeException failure) {
                read.completeExceptionally(failure);
            }
        });
        try {
            return read.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException failure) {
            return null;
        }
    }
}
