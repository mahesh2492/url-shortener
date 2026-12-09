package org.urlshortener;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class Main {
    private static final Logger log = LoggerFactory.getLogger(Main.class);
    private static final int MAX_BODY_BYTES = 8192;
    private static final Pattern SHORT_CODE_PATTERN = Pattern.compile("^[0-9a-zA-Z]{1,11}$");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);

    record CreateUrlRequest(String longUrl) {}
    record CreateUrlResponse(String shortCode, String shortUrl) {}
    record ErrorResponse(String error) {}

    public static void main(String[] args) throws IOException {
        System.setProperty("sun.net.httpserver.idleInterval", "120");
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        AppConfig config = AppConfig.fromEnv();
        String baseUrl = config.baseUrl().endsWith("/") ? config.baseUrl() : config.baseUrl() + "/";

        UrlStore repository = new UrlRepository(config);
        UrlStore cachedUrlRepository = new CachedUrlRepository(repository, config);

        ExecutorService executor = Executors.newFixedThreadPool(config.workerThreads());
        HttpServer server = HttpServer.create(
                new InetSocketAddress(config.serverPort()),
                config.socketBacklog()
        );
        server.setExecutor(executor);

        // Endpoint 0: Liveness health check -> GET /health
        server.createContext("/health", exchange -> {
            try {
                if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendError(exchange, 405, "Method not allowed");
                    return;
                }
                sendJson(exchange, 200, "{\"status\":\"UP\"}");
            } catch (Exception e) {
                log.error("Unhandled error in /health handler", e);
                sendError(exchange, 500, "Internal server error");
            }
        });

        // Endpoint 1: Create short URL -> POST /api/v1/urls
        server.createContext("/api/v1/urls", exchange -> {
            try {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendError(exchange, 405, "Method not allowed");
                    return;
                }

                byte[] rawBody = readBoundedBody(exchange.getRequestBody(), MAX_BODY_BYTES);
                if (rawBody == null) {
                    sendError(exchange, 413, "Payload too large");
                    return;
                }

                CreateUrlRequest request;
                try {
                    request = OBJECT_MAPPER.readValue(rawBody, CreateUrlRequest.class);
                } catch (JsonProcessingException e) {
                    sendError(exchange, 400, "Malformed JSON payload");
                    return;
                }

                String longUrl = request != null && request.longUrl() != null ? request.longUrl().trim() : null;
                if (!isValidHttpUrl(longUrl)) {
                    sendError(exchange, 400, "Invalid or missing longUrl");
                    return;
                }

                String shortCode = cachedUrlRepository.save(longUrl);
                String json = OBJECT_MAPPER.writeValueAsString(new CreateUrlResponse(shortCode, baseUrl + shortCode));
                sendJson(exchange, 201, json);
            } catch (Exception e) {
                log.error("Unhandled error creating short URL", e);
                sendError(exchange, 500, "Internal server error");
            }
        });

        // Endpoint 2: Redirect short URL -> GET /{shortCode}
        server.createContext("/", exchange -> {
            try {
                if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    sendError(exchange, 405, "Method not allowed");
                    return;
                }

                String path = exchange.getRequestURI().getPath();
                if (path == null || path.length() <= 1) {
                    sendError(exchange, 400, "Short code required");
                    return;
                }

                String shortCode = path.substring(1);
                // Reject invalid shapes (/favicon.ico, probes) before touching Redis or DB
                if (!isValidShortCode(shortCode)) {
                    sendError(exchange, 404, "Short URL not found");
                    return;
                }

                Optional<String> longUrl = cachedUrlRepository.findLongUrl(shortCode);
                if (longUrl.isPresent()) {
                    exchange.getResponseHeaders().set("Location", longUrl.get());
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                } else {
                    sendError(exchange, 404, "Short URL not found");
                }
            } catch (Exception e) {
                log.error("Unhandled error resolving redirect", e);
                sendError(exchange, 500, "Internal server error");
            }
        });

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down URL Shortener gracefully...");
            server.stop(2);
            executor.shutdown();
            try {
                if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            cachedUrlRepository.close();
            repository.close();
            log.info("Shutdown complete.");
        }, "shutdown-hook"));

        server.start();
        log.info("URL Shortener running on {}", baseUrl);
    }

    static boolean isValidShortCode(String shortCode) {
        return shortCode != null && SHORT_CODE_PATTERN.matcher(shortCode).matches();
    }

    static boolean isValidHttpUrl(String url) {
        if (url == null || url.isBlank() || url.length() > 2048) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static byte[] readBoundedBody(InputStream is, int maxBytes) throws IOException {
        byte[] chunk = is.readNBytes(maxBytes + 1);
        return chunk.length > maxBytes ? null : chunk;
    }

    private static void sendError(HttpExchange exchange, int statusCode, String message) throws IOException {
        sendJson(exchange, statusCode, OBJECT_MAPPER.writeValueAsString(new ErrorResponse(message)));
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}