package org.example;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Main {
    private static final int PORT = 8080;
    private static final String BASE_URL = "http://localhost:" + PORT + "/";
    private static final Pattern LONG_URL_PATTERN = Pattern.compile("\"longUrl\"\\s*:\\s*\"([^\"]+)\"");

    public static void main(String[] args) throws IOException {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
        UrlRepository repository = new UrlRepository();
        CachedUrlRepository cachedUrlRepository = new CachedUrlRepository(repository);
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 256);
        System.setProperty("sun.net.httpserver.idleInterval", "120");
        server.setExecutor(Executors.newFixedThreadPool(32));

        // Endpoint 1: Create short URL -> POST /api/v1/urls
        server.createContext("/api/v1/urls", exchange -> {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }

            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String longUrl = extractLongUrl(body);

            if (!isValidHttpUrl(longUrl)) {
                sendJson(exchange, 400, "{\"error\":\"Invalid or missing longUrl\"}");
                return;
            }

            try {
                String shortCode = cachedUrlRepository.save(longUrl);
                String json = String.format("{\"shortCode\":\"%s\",\"shortUrl\":\"%s%s\"}",
                        shortCode, BASE_URL, shortCode);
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

        // Note: null executor uses the single server thread (intentional bottleneck for Phase 2!)
        server.setExecutor(Executors.newFixedThreadPool(32));
        server.start();
        System.out.println("URL Shortener running on " + BASE_URL);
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