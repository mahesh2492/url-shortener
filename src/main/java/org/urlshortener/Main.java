package org.urlshortener;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main {
    private static final int MAX_BODY_BYTES = 8192;
    private static final Pattern LONG_URL_PATTERN = Pattern.compile("\"longUrl\"\\s*:\\s*\"([^\"]+)\"");

    public static void main(String[] args) throws IOException {
        // Must be set before HttpServer loads its static ServerConfig
        System.setProperty("sun.net.httpserver.idleInterval", "120");
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));

        AppConfig config = AppConfig.fromEnv();
        String baseUrl = config.baseUrl().endsWith("/") ? config.baseUrl() : config.baseUrl() + "/";

        UrlRepository repository = new UrlRepository(config);
        CachedUrlRepository cachedUrlRepository = new CachedUrlRepository(repository, config);

        ExecutorService executor = Executors.newFixedThreadPool(config.workerThreads());
        HttpServer server = HttpServer.create(
                new InetSocketAddress(config.serverPort()),
                config.socketBacklog()
        );
        server.setExecutor(executor);

        // Endpoint 0: Liveness health check -> GET /health
        server.createContext("/health", exchange -> {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            sendJson(exchange, 200, "{\"status\":\"UP\"}");
        });

        // Endpoint 1: Create short URL -> POST /api/v1/urls
        server.createContext("/api/v1/urls", exchange -> {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }

            byte[] rawBody = readBoundedBody(exchange.getRequestBody(), MAX_BODY_BYTES);
            if (rawBody == null) {
                sendJson(exchange, 413, "{\"error\":\"Payload too large\"}");
                return;
            }

            String body = new String(rawBody, StandardCharsets.UTF_8);
            String longUrl = extractLongUrl(body);

            if (!isValidHttpUrl(longUrl)) {
                sendJson(exchange, 400, "{\"error\":\"Invalid or missing longUrl\"}");
                return;
            }

            try {
                String shortCode = cachedUrlRepository.save(longUrl);
                String json = String.format("{\"shortCode\":\"%s\",\"shortUrl\":\"%s%s\"}",
                        shortCode, baseUrl, shortCode);
                sendJson(exchange, 201, json);
            } catch (SQLException e) {
                e.printStackTrace();
                sendJson(exchange, 500, "{\"error\":\"Database error\"}");
            }
        });

        // Endpoint 2: Redirect short URL -> GET /{shortCode}
        server.createContext("/", exchange -> {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }

            String path = exchange.getRequestURI().getPath();
            if (path == null || path.length() <= 1) {
                sendJson(exchange, 400, "{\"error\":\"Short code required\"}");
                return;
            }

            String shortCode = path.substring(1); // strip leading '/'
            try {
                Optional<String> longUrl = cachedUrlRepository.findLongUrl(shortCode);
                if (longUrl.isPresent()) {
                    exchange.getResponseHeaders().set("Location", longUrl.get());
                    exchange.sendResponseHeaders(302, -1); // 302 Found, no body
                    exchange.close();
                } else {
                    sendJson(exchange, 404, "{\"error\":\"Short URL not found\"}");
                }
            } catch (SQLException e) {
                e.printStackTrace();
                sendJson(exchange, 500, "{\"error\":\"Database error\"}");
            }
        });

        // Graceful shutdown hook for SIGTERM / Ctrl+C
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Shutting down URL Shortener gracefully...");
            server.stop(2); // Wait up to 2s for in-flight HTTP exchanges to finish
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
            System.out.println("Shutdown complete.");
        }, "shutdown-hook"));

        server.start();
        System.out.println("URL Shortener running on " + baseUrl);
    }

    private static byte[] readBoundedBody(InputStream is, int maxBytes) throws IOException {
        byte[] chunk = is.readNBytes(maxBytes + 1);
        return chunk.length > maxBytes ? null : chunk;
    }

    private static String extractLongUrl(String body) {
        Matcher matcher = LONG_URL_PATTERN.matcher(body);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    private static boolean isValidHttpUrl(String url) {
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

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}