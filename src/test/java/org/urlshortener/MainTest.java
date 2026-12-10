package org.urlshortener;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MainTest {

    private static final class InMemoryUrlStore implements UrlStore {
        private final Map<String, String> storage = new ConcurrentHashMap<>();
        private final AtomicLong nextId = new AtomicLong(100_000_000L);
        private final AtomicInteger lookupCount = new AtomicInteger(0);
        private final long[] roundKeys = Base62Encoder.deriveRoundKeys("http-test-secret");

        @Override
        public String save(String longUrl) {
            String code = Base62Encoder.encode(nextId.getAndIncrement(), roundKeys);
            storage.put(code, longUrl);
            return code;
        }

        @Override
        public Optional<String> findLongUrl(String shortCode) {
            lookupCount.incrementAndGet();
            return Optional.ofNullable(storage.get(shortCode));
        }

        @Override
        public void close() {}
    }

    private HttpServer server;
    private ExecutorService executor;
    private InMemoryUrlStore store;
    private HttpClient client;
    private String baseUrl;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryUrlStore();
        executor = Executors.newFixedThreadPool(4);
        AppConfig config = new AppConfig(
                0, 4, 32, "http://localhost:8080",
                "jdbc:postgresql://localhost:5432/shortener", "postgres", "postgres", 5,
                "localhost", 6379, 8, 3600, 60, 1000, 60,
                "http-test-secret"
        );

        server = Main.startServer(config, store, executor);
        int boundPort = server.getAddress().getPort();
        baseUrl = "http://localhost:" + boundPort;

        client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Test
    void healthEndpointReturns200() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/health")).GET().build();
        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, res.statusCode());
        assertTrue(res.body().contains("UP"));
    }

    @Test
    void createAndRedirectRoundTripWorks() throws Exception {
        String targetUrl = "https://www.google.com/search?q=system+design";
        HttpRequest createReq = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/urls"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"longUrl\":\"" + targetUrl + "\"}"))
                .build();

        HttpResponse<String> createRes = client.send(createReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(201, createRes.statusCode());

        String body = createRes.body();
        String marker = "\"shortCode\":\"";
        int start = body.indexOf(marker) + marker.length();
        int end = body.indexOf('"', start);
        String shortCode = body.substring(start, end);
        assertTrue(shortCode.length() <= 7);

        HttpRequest redirectReq = HttpRequest.newBuilder(URI.create(baseUrl + "/" + shortCode)).GET().build();
        HttpResponse<Void> redirectRes = client.send(redirectReq, HttpResponse.BodyHandlers.discarding());

        assertEquals(302, redirectRes.statusCode());
        assertEquals(Optional.of(targetUrl), redirectRes.headers().firstValue("Location"));
    }

    @Test
    void malformedShortCodeBypassesStoreAndReturns404() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/favicon.ico")).GET().build();
        HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());

        assertEquals(404, res.statusCode());
        assertEquals(0, store.lookupCount.get(), "Invalid short code format must not query UrlStore");
    }

    @Test
    void invalidPayloadsAndMethodsReturn400And405() throws Exception {
        HttpRequest badJson = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/urls"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{not-json"))
                .build();
        assertEquals(400, client.send(badJson, HttpResponse.BodyHandlers.ofString()).statusCode());

        HttpRequest ftpUrl = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/urls"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"longUrl\":\"ftp://example.com/file\"}"))
                .build();
        assertEquals(400, client.send(ftpUrl, HttpResponse.BodyHandlers.ofString()).statusCode());

        HttpRequest wrongMethod = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/urls"))
                .DELETE()
                .build();
        assertEquals(405, client.send(wrongMethod, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void validatesShortCodesAndHttpUrls() {
        assertTrue(Main.isValidShortCode("6B0vK0c"));
        assertTrue(Main.isValidShortCode("aZ09"));
        assertFalse(Main.isValidShortCode("favicon.ico"));
        assertFalse(Main.isValidShortCode(""));
        assertFalse(Main.isValidShortCode("123456789012")); // > 11 chars

        assertTrue(Main.isValidHttpUrl("https://example.com/path?a=1"));
        assertTrue(Main.isValidHttpUrl("http://localhost:8080/test"));
        assertFalse(Main.isValidHttpUrl("javascript:alert(1)"));
        assertFalse(Main.isValidHttpUrl("not-a-url"));
    }
}