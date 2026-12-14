package org.urlshortener;

import com.fasterxml.jackson.core.JsonProcessingException;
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
import java.util.regex.Pattern;

public class Main {
    private static final Logger log = LoggerFactory.getLogger(Main.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Pattern SHORT_CODE_PATTERN = Pattern.compile("^[0-9a-zA-Z]{1,11}$");
    private static final int MAX_BODY_BYTES = 8 * 1024;

    private record CreateUrlRequest(String longUrl) {}
    private record CreateUrlResponse(String shortCode, String shortUrl) {}
    private record ErrorResponse(String error) {}

    public static void main(String[] args) throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        AppConfig config = AppConfig.fromEnv();

        ExecutorService executor = Executors.newFixedThreadPool(config.workerThreads());
        UrlStore repository = new CachedUrlRepository(new UrlRepository(config), config);
        HttpServer server = startServer(config, repository, executor);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down HTTP server and resource pools...");
            server.stop(2);
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
                repository.close();
            } catch (Exception e) {
                log.warn("Error during shutdown", e);
            }
        }));

        log.info("URL Shortener started on port {}", server.getAddress().getPort());
    }

    static HttpServer startServer(AppConfig config, UrlStore store, ExecutorService executor) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(config.serverPort()), config.socketBacklog());
        server.setExecutor(executor);

        server.createContext("/health", Main::handleHealth);
        server.createContext("/api/v1/urls", exchange -> handleCreateUrl(exchange, config, store));
        server.createContext("/", exchange -> handleRedirect(exchange, store));

        server.start();
        return server;
    }

    private static void handleHealth(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendError(exchange, 405, "Method not allowed");
                return;
            }
            sendJson(exchange, 200, "{\"status\":\"UP\"}");
        } catch (Exception e) {
            log.error("Unexpected error in /health", e);
            sendError(exchange, 500, "Internal server error");
        }
    }

    private static void handleCreateUrl(HttpExchange exchange, AppConfig config, UrlStore store) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendError(exchange, 405, "Method not allowed");
                return;
            }

            byte[] rawBytes;
            try (InputStream is = exchange.getRequestBody()) {
                rawBytes = is.readNBytes(MAX_BODY_BYTES + 1);
            }
            if (rawBytes.length > MAX_BODY_BYTES) {
                sendError(exchange, 413, "Payload too large");
                return;
            }

            CreateUrlRequest request;
            try {
                request = OBJECT_MAPPER.readValue(rawBytes, CreateUrlRequest.class);
            } catch (JsonProcessingException e) {
                sendError(exchange, 400, "Invalid JSON payload");
                return;
            }

            if (request == null || !isValidHttpUrl(request.longUrl())) {
                sendError(exchange, 400, "Invalid or missing longUrl (must be http/https)");
                return;
            }

            String shortCode = store.save(request.longUrl().trim());
            String cleanBaseUrl = config.baseUrl().replaceAll("/+$", "");
            String shortUrl = cleanBaseUrl + "/" + shortCode;
            String responseJson = OBJECT_MAPPER.writeValueAsString(new CreateUrlResponse(shortCode, shortUrl));
            sendJson(exchange, 201, responseJson);
        } catch (Exception e) {
            log.error("Unexpected error creating short URL", e);
            sendError(exchange, 500, "Internal server error");
        }
    }

    private static void handleRedirect(HttpExchange exchange, UrlStore store) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendError(exchange, 405, "Method not allowed");
                return;
            }

            String path = exchange.getRequestURI().getPath();
            String shortCode = (path != null && path.startsWith("/")) ? path.substring(1) : "";

            if (!isValidShortCode(shortCode)) {
                sendError(exchange, 404, "Short URL not found");
                return;
            }

            Optional<String> longUrlOpt = store.findLongUrl(shortCode);
            if (longUrlOpt.isEmpty()) {
                sendError(exchange, 404, "Short URL not found");
                return;
            }

            exchange.getResponseHeaders().set("Location", longUrlOpt.get());
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        } catch (Exception e) {
            log.error("Unexpected error resolving short URL", e);
            sendError(exchange, 500, "Internal server error");
        }
    }

    static boolean isValidShortCode(String shortCode) {
        return shortCode != null && SHORT_CODE_PATTERN.matcher(shortCode).matches();
    }

    static boolean isValidHttpUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.trim().length() > 2048) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && uri.getHost() != null
                    && !uri.getHost().isBlank();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String jsonBody) throws IOException {
        if (exchange.getResponseCode() != -1) {
            return;
        }
        byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendError(HttpExchange exchange, int statusCode, String message) throws IOException {
        if (exchange.getResponseCode() != -1) {
            return;
        }
        String json = OBJECT_MAPPER.writeValueAsString(new ErrorResponse(message));
        sendJson(exchange, statusCode, json);
    }
}