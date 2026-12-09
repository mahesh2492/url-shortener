package org.urlshortener;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

public class CachedUrlRepository implements UrlStore {
    private static final Logger log = LoggerFactory.getLogger(CachedUrlRepository.class);
    private static final String KEY_PREFIX = "url:";
    private static final String NULL_SENTINEL = "__NULL__";
    private static final int REDIS_TIMEOUT_MS = 150;
    private static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    private static final long CIRCUIT_OPEN_MS = 10_000L;

    private final UrlStore delegate;
    private final JedisPool jedisPool;
    private final Cache<String, String> positiveL1Cache;
    private final Cache<String, Boolean> negativeL1Cache;
    private final long positiveTtlSeconds;
    private final long negativeTtlSeconds;

    private final AtomicInteger consecutiveRedisFailures = new AtomicInteger(0);
    private volatile long redisCircuitOpenUntilMs = 0L;

    public CachedUrlRepository(UrlStore delegate, AppConfig config) {
        this.delegate = delegate;
        this.positiveTtlSeconds = config.redisPositiveTtlSeconds();
        this.negativeTtlSeconds = config.redisNegativeTtlSeconds();

        this.positiveL1Cache = Caffeine.newBuilder()
                .maximumSize(config.l1MaxSize())
                .expireAfterWrite(Duration.ofSeconds(config.l1TtlSeconds()))
                .build();

        // Short 5s negative L1 TTL so newly created links never stay blocked
        this.negativeL1Cache = Caffeine.newBuilder()
                .maximumSize(config.l1MaxSize())
                .expireAfterWrite(Duration.ofSeconds(5))
                .build();

        JedisPoolConfig poolConfig = new JedisPoolConfig();
        poolConfig.setMaxTotal(config.redisPoolMaxTotal());
        poolConfig.setMaxIdle(config.redisPoolMaxTotal());
        poolConfig.setMinIdle(Math.min(4, config.redisPoolMaxTotal()));
        poolConfig.setBlockWhenExhausted(true);
        poolConfig.setMaxWait(Duration.ofMillis(50));
        poolConfig.setJmxEnabled(false);

        this.jedisPool = new JedisPool(
                poolConfig,
                config.redisHost(),
                config.redisPort(),
                REDIS_TIMEOUT_MS
        );
    }

    @Override
    public String save(String longUrl) throws SQLException {
        String shortCode = delegate.save(longUrl);

        // Write-through into both caches & evict any stale negative sentinel
        negativeL1Cache.invalidate(shortCode);
        positiveL1Cache.put(shortCode, longUrl);
        writeRedis(KEY_PREFIX + shortCode, positiveTtlSeconds, longUrl);

        return shortCode;
    }

    @Override
    public Optional<String> findLongUrl(String shortCode) throws SQLException {
        // 1. Check L1 positive and negative caches
        String l1Hit = positiveL1Cache.getIfPresent(shortCode);
        if (l1Hit != null) {
            return Optional.of(l1Hit);
        }
        if (Boolean.TRUE.equals(negativeL1Cache.getIfPresent(shortCode))) {
            return Optional.empty();
        }

        // 2. Check L2 Redis (if circuit is closed)
        String cacheKey = KEY_PREFIX + shortCode;
        String l2Value = readRedis(cacheKey);
        if (l2Value != null) {
            if (NULL_SENTINEL.equals(l2Value)) {
                negativeL1Cache.put(shortCode, Boolean.TRUE);
                return Optional.empty();
            }
            positiveL1Cache.put(shortCode, l2Value);
            return Optional.of(l2Value);
        }

        // 3. Fallback to PostgreSQL
        Optional<String> fromDb = delegate.findLongUrl(shortCode);
        if (fromDb.isPresent()) {
            String url = fromDb.get();
            negativeL1Cache.invalidate(shortCode);
            positiveL1Cache.put(shortCode, url);
            writeRedis(cacheKey, positiveTtlSeconds, url);
        } else {
            negativeL1Cache.put(shortCode, Boolean.TRUE);
            writeRedis(cacheKey, negativeTtlSeconds, NULL_SENTINEL);
        }

        return fromDb;
    }

    private String readRedis(String key) {
        if (isCircuitOpen()) {
            return null;
        }
        try (Jedis jedis = jedisPool.getResource()) {
            String value = jedis.get(key);
            consecutiveRedisFailures.set(0);
            return value;
        } catch (Exception e) {
            recordRedisFailure("read", e);
            return null;
        }
    }

    private void writeRedis(String key, long ttlSeconds, String value) {
        if (isCircuitOpen()) {
            return;
        }
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.setex(key, ttlSeconds, value);
            consecutiveRedisFailures.set(0);
        } catch (Exception e) {
            recordRedisFailure("write", e);
        }
    }

    private boolean isCircuitOpen() {
        return System.currentTimeMillis() < redisCircuitOpenUntilMs;
    }

    private void recordRedisFailure(String operation, Exception e) {
        int failures = consecutiveRedisFailures.incrementAndGet();
        if (failures >= CIRCUIT_FAILURE_THRESHOLD) {
            redisCircuitOpenUntilMs = System.currentTimeMillis() + CIRCUIT_OPEN_MS;
            log.warn("Redis circuit breaker OPEN for {}ms after {} consecutive failures ({}): {}",
                    CIRCUIT_OPEN_MS, failures, operation, e.getMessage());
        } else {
            log.debug("Redis {} failed (attempt {}): {}", operation, failures, e.getMessage());
        }
    }

    @Override
    public void close() {
        if (jedisPool != null && !jedisPool.isClosed()) {
            jedisPool.close();
        }
    }
}