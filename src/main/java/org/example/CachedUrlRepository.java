package org.example;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;

public class CachedUrlRepository {
    private static final String KEY_PREFIX = "url:";
    private static final String NULL_SENTINEL = "__NULL__";
    private static final long POSITIVE_TTL_SECONDS = 3600; // 1 hour for valid URLs
    private static final long NEGATIVE_TTL_SECONDS = 60;   // 60 seconds for 404 misses

    private final UrlRepository delegate;
    private final JedisPool jedisPool;

    public CachedUrlRepository(UrlRepository delegate) {
        this.delegate = delegate;

        JedisPoolConfig poolConfig = new JedisPoolConfig();
        poolConfig.setMaxTotal(32); // Match 32 HTTP worker threads
        poolConfig.setMaxIdle(16);
        poolConfig.setMinIdle(8);
        poolConfig.setMaxWait(Duration.ofMillis(500));
        poolConfig.setJmxEnabled(false);

        this.jedisPool = new JedisPool(poolConfig, "localhost", 6379, 1000);
    }

    public String save(String longUrl) throws SQLException {
        // Write to PostgreSQL first (source of truth)
        return delegate.save(longUrl);
    }

    public Optional<String> findLongUrl(String shortCode) throws SQLException {
        String cacheKey = KEY_PREFIX + shortCode;

        // 1. Check Redis first
        try (Jedis jedis = jedisPool.getResource()) {
            String cached = jedis.get(cacheKey);
            if (cached != null) {
                if (NULL_SENTINEL.equals(cached)) {
                    return Optional.empty();
                }
                return Optional.of(cached);
            }
        } catch (Exception e) {
            System.err.println("Redis read failed, falling back to PostgreSQL: " + e.getMessage());
        }

        // 2. Cache MISS -> Query PostgreSQL
        Optional<String> fromDb = delegate.findLongUrl(shortCode);

        // 3. Populate Redis (positive or negative cache)
        try (Jedis jedis = jedisPool.getResource()) {
            if (fromDb.isPresent()) {
                jedis.setex(cacheKey, POSITIVE_TTL_SECONDS, fromDb.get());
            } else {
                jedis.setex(cacheKey, NEGATIVE_TTL_SECONDS, NULL_SENTINEL);
            }
        } catch (Exception e) {
            System.err.println("Redis populate failed (non-fatal): " + e.getMessage());
        }

        return fromDb;
    }
}