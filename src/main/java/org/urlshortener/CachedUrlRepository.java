package org.urlshortener;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;

public class CachedUrlRepository implements AutoCloseable {
    private static final String KEY_PREFIX = "url:";
    private static final String NULL_SENTINEL = "__NULL__";

    private final UrlRepository delegate;
    private final JedisPool jedisPool;
    private final Cache<String, String> l1Cache;
    private final long positiveTtlSeconds;
    private final long negativeTtlSeconds;

    public CachedUrlRepository(UrlRepository delegate, AppConfig config) {
        this.delegate = delegate;
        this.positiveTtlSeconds = config.redisPositiveTtlSeconds();
        this.negativeTtlSeconds = config.redisNegativeTtlSeconds();

        // L1: Ultra-fast in-process JVM heap cache for hot links (zero network I/O)
        this.l1Cache = Caffeine.newBuilder()
                .maximumSize(config.l1MaxSize())
                .expireAfterWrite(Duration.ofSeconds(config.l1TtlSeconds()))
                .build();

        // L2: Shared distributed Redis cache
        JedisPoolConfig poolConfig = new JedisPoolConfig();
        poolConfig.setMaxTotal(config.redisPoolMaxTotal());
        poolConfig.setMaxIdle(Math.max(1, config.redisPoolMaxTotal() / 2));
        poolConfig.setMinIdle(Math.min(8, Math.max(1, config.redisPoolMaxTotal() / 4)));
        poolConfig.setMaxWait(Duration.ofMillis(500));
        poolConfig.setJmxEnabled(false);

        this.jedisPool = new JedisPool(poolConfig, config.redisHost(), config.redisPort(), 1000);
    }

    public String save(String longUrl) throws SQLException {
        return delegate.save(longUrl);
    }

    public Optional<String> findLongUrl(String shortCode) throws SQLException {
        // 1. Check L1 Local Cache (nanoseconds, no Docker/TCP hop)
        String l1Value = l1Cache.getIfPresent(shortCode);
        if (l1Value != null) {
            return NULL_SENTINEL.equals(l1Value) ? Optional.empty() : Optional.of(l1Value);
        }

        // 2. Check L2 Redis Cache
        String cacheKey = KEY_PREFIX + shortCode;
        try (Jedis jedis = jedisPool.getResource()) {
            String l2Value = jedis.get(cacheKey);
            if (l2Value != null) {
                l1Cache.put(shortCode, l2Value); // Promote hot key to L1
                return NULL_SENTINEL.equals(l2Value) ? Optional.empty() : Optional.of(l2Value);
            }
        } catch (Exception e) {
            System.err.println("Redis read failed, falling back to PostgreSQL: " + e.getMessage());
        }

        // 3. Cache MISS -> Query PostgreSQL
        Optional<String> fromDb = delegate.findLongUrl(shortCode);
        String valueToCache = fromDb.orElse(NULL_SENTINEL);

        // Populate both L1 and L2
        l1Cache.put(shortCode, valueToCache);
        try (Jedis jedis = jedisPool.getResource()) {
            long ttl = fromDb.isPresent() ? positiveTtlSeconds : negativeTtlSeconds;
            jedis.setex(cacheKey, ttl, valueToCache);
        } catch (Exception e) {
            System.err.println("Redis populate failed (non-fatal): " + e.getMessage());
        }

        return fromDb;
    }

    @Override
    public void close() {
        if (jedisPool != null && !jedisPool.isClosed()) {
            jedisPool.close();
        }
    }
}