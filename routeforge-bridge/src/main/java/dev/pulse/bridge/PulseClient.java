package dev.pulse.bridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * Talks to Pulse. Takes several node URLs and tries the next one when a node is down:
 * any Pulse node can coordinate any request, so the client needs no knowledge of the ring.
 */
final class PulseClient {
    static final ObjectMapper JSON = new ObjectMapper();
    private final List<String> urls;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private int preferred;

    PulseClient(List<String> urls) {
        this.urls = urls;
    }

    void write(String lines) throws IOException {
        IOException last = null;
        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get((preferred + i) % urls.size());
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url + "/write")).timeout(Duration.ofSeconds(20))
                        .POST(HttpRequest.BodyPublishers.ofString(lines)).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 204) { preferred = (preferred + i) % urls.size(); return; }
                last = new IOException("Pulse " + url + " answered " + r.statusCode() + ": " + r.body());
                if (r.statusCode() == 400) throw last;            // our bug, not the cluster's: do not retry elsewhere
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    JsonNode query(String q) throws IOException {
        IOException last = null;
        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get((preferred + i) % urls.size());
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url + "/query?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8)))
                        .timeout(Duration.ofMinutes(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) return JSON.readTree(r.body());
                last = new IOException("Pulse " + url + " answered " + r.statusCode() + ": " + r.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }
}
