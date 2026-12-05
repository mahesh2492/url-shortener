package org.urlshortener;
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
        long redisPositiveTtlSeconds,
        long redisNegativeTtlSeconds,
        long l1MaxSize,
        long l1TtlSeconds
) {
    public static AppConfig fromEnv() {
        int port = getInt("SERVER_PORT", 8080);
        String dbHost = getString("DB_HOST", "localhost");
        int dbPort = getInt("DB_PORT", 5432);
        String dbName = getString("DB_NAME", "shortener");
        String defaultJdbcUrl = String.format("jdbc:postgresql://%s:%d/%s", dbHost, dbPort, dbName);

        return new AppConfig(
                port,
                getInt("WORKER_THREADS", 32),
                getInt("SOCKET_BACKLOG", 256),
                getString("BASE_URL", "http://localhost:" + port),
                getString("DB_URL", defaultJdbcUrl),
                getString("DB_USER", "postgres"),
                getString("DB_PASSWORD", "postgres"),
                getInt("DB_POOL_MAX_SIZE", 20),
                getString("REDIS_HOST", "localhost"),
                getInt("REDIS_PORT", 6379),
                getInt("REDIS_POOL_MAX_TOTAL", 32),
                getLong("REDIS_POSITIVE_TTL_SECONDS", 3600L),
                getLong("REDIS_NEGATIVE_TTL_SECONDS", 60L),
                getLong("L1_MAX_SIZE", 10_000L),
                getLong("L1_TTL_SECONDS", 60L)
        );
    }

    private static String getString(String key, String defaultValue) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? defaultValue : val.trim();
    }

    private static int getInt(String key, int defaultValue) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for env var " + key + ": " + val, e);
        }
    }

    private static long getLong(String key, long defaultValue) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) return defaultValue;
        try {
            return Long.parseLong(val.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid long for env var " + key + ": " + val, e);
        }
    }
}
