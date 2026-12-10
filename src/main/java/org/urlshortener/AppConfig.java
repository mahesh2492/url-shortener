package org.urlshortener;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public record AppConfig(
        int serverPort,
        int workerThreads,
        int socketBacklog,
        String baseUrl,
        String dbUrl,
        String dbUser,
        String dbPassword,
        int dbPoolMaxSize,
        String redisHost,
        int redisPort,
        int redisPoolMaxTotal,
        int redisPositiveTtlSeconds,
        int redisNegativeTtlSeconds,
        int l1MaxSize,
        int l1TtlSeconds,
        String base62SecretKey
) {
    private static final Logger log = LoggerFactory.getLogger(AppConfig.class);
    static final String DEV_DEFAULT_SECRET = "dev-local-default-secret-change-in-prod";

    public static AppConfig fromEnv() {
        int port = envInt("SERVER_PORT", 8080);

        String dbHost = env("DB_HOST", "localhost");
        int dbPort = envInt("DB_PORT", 5432);
        String dbName = env("DB_NAME", "shortener");
        String defaultDbUrl = String.format("jdbc:postgresql://%s:%d/%s", dbHost, dbPort, dbName);

        String appEnv = env("APP_ENV", "dev");
        String secretKey = env("BASE62_SECRET_KEY", null);
        if (secretKey == null) {
            if ("prod".equalsIgnoreCase(appEnv) || "production".equalsIgnoreCase(appEnv)) {
                throw new IllegalStateException("BASE62_SECRET_KEY must be set when APP_ENV=" + appEnv);
            }
            log.warn("BASE62_SECRET_KEY not set; using insecure development default key (set BASE62_SECRET_KEY in production)");
            secretKey = DEV_DEFAULT_SECRET;
        }

        return new AppConfig(
                port,
                envInt("WORKER_THREADS", 32),
                envInt("SOCKET_BACKLOG", 256),
                env("BASE_URL", "http://localhost:" + port),
                env("DB_URL", defaultDbUrl),
                env("DB_USER", "postgres"),
                env("DB_PASSWORD", "postgres"),
                envInt("DB_POOL_MAX_SIZE", 20),
                env("REDIS_HOST", "localhost"),
                envInt("REDIS_PORT", 6379),
                envInt("REDIS_POOL_MAX_TOTAL", 32),
                envInt("REDIS_POSITIVE_TTL_SECONDS", 3600),
                envInt("REDIS_NEGATIVE_TTL_SECONDS", 60),
                envInt("L1_MAX_SIZE", 10_000),
                envInt("L1_TTL_SECONDS", 60),
                secretKey
        );
    }

    private static String env(String key, String defaultValue) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? defaultValue : val.trim();
    }

    private static int envInt(String key, int defaultValue) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid integer for environment variable '" + key + "': '" + val.trim() + "'", e
            );
        }
    }
}