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
        int redisPositiveTtlSeconds,
        int redisNegativeTtlSeconds,
        int l1MaxSize,
        int l1TtlSeconds,
        String base62SecretKey
) {
    public static AppConfig fromEnv() {
        int port = envInt("SERVER_PORT", 8080);
        return new AppConfig(
                port,
                envInt("WORKER_THREADS", 32),
                envInt("SOCKET_BACKLOG", 256),
                env("BASE_URL", "http://localhost:" + port),
                env("DB_URL", "jdbc:postgresql://localhost:5432/shortener"),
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
                env("BASE62_SECRET_KEY", "dev-local-default-secret-change-in-prod")
        );
    }

    private static String env(String key, String defaultValue) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? defaultValue : val;
    }

    private static int envInt(String key, int defaultValue) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            return defaultValue;
        }
        return Integer.parseInt(val.trim());
    }
}