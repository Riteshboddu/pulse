package dev.pulse.server.cluster;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * HTTP calls from one node to another. Every method is blocking; callers run them on virtual
 * threads, so blocking is cheap and the code reads top to bottom (no callback chains).
 *
 * <p>Timeouts matter more than anything else here: without them, one hung peer would hang
 * every request that touches it. Writes and reads time out after a few seconds; forecasts are
 * allowed longer because they do real computation.
 */
public final class PeerClient {
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(1000))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /** Thrown when a peer cannot be reached or answers with an error. */
    public static final class PeerException extends IOException {
        public PeerException(String msg) { super(msg); }
        public PeerException(String msg, Throwable cause) { super(msg, cause); }
    }

    public boolean health(String baseUrl) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/health"))
                    .timeout(Duration.ofMillis(800)).GET().build();
            return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Stores points on a peer. {@code hintFor} non-null = "keep these for that node, it is down". */
    public void write(String baseUrl, String lineProtocol, String hintFor) throws PeerException {
        String url = baseUrl + "/internal/write" + (hintFor == null ? "" : "?hint_for=" + enc(hintFor));
        send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString(lineProtocol)).build());
    }

    public String query(String baseUrl, String jsonBody, Duration timeout) throws PeerException {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + "/internal/query")).timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody)).build());
    }

    public String series(String baseUrl, String pattern) throws PeerException {
        return send(HttpRequest.newBuilder(URI.create(baseUrl + "/internal/series?pattern=" + enc(pattern)))
                .timeout(Duration.ofSeconds(5)).GET().build());
    }

    private String send(HttpRequest req) throws PeerException {
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() / 100 != 2) {
                throw new PeerException(req.uri().getHost() + " answered " + res.statusCode() + ": " + res.body());
            }
            return res.body();
        } catch (PeerException e) {
            throw e;
        } catch (IOException e) {
            throw new PeerException("cannot reach " + req.uri().getHost() + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PeerException("interrupted", e);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
