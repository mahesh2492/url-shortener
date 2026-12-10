package org.urlshortener;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CachedUrlRepositoryTest {

    static class InMemoryUrlStore implements UrlStore {
        final Map<String, String> storage = new HashMap<>();
        final AtomicInteger findCalls = new AtomicInteger(0);
        long nextId = 100_000_000L;

        @Override
        public String save(String longUrl) {
            String code = Base62Encoder.encode(nextId++, "test-secret-key");
            storage.put(code, longUrl);
            return code;
        }

        @Override
        public Optional<String> findLongUrl(String shortCode) {
            findCalls.incrementAndGet();
            return Optional.ofNullable(storage.get(shortCode));
        }

        @Override
        public void close() {}
    }

    private AppConfig testConfigWithUnreachableRedis() {
        return new AppConfig(
                8080, 4, 64, "http://localhost:8080",
                "jdbc:postgresql://localhost:5432/shortener", "postgres", "postgres", 5,
                "127.0.0.1", 6399, 4, 3600, 60, 1000, 60,
                "test-secret-key"
        );
    }

    @Test
    void servesSubsequentReadsFromL1CacheEvenWhenRedisIsDown() throws SQLException {
        InMemoryUrlStore store = new InMemoryUrlStore();
        store.storage.put("abc12", "https://example.com");

        try (CachedUrlRepository repo = new CachedUrlRepository(store, testConfigWithUnreachableRedis())) {
            assertEquals(Optional.of("https://example.com"), repo.findLongUrl("abc12"));
            assertEquals(Optional.of("https://example.com"), repo.findLongUrl("abc12"));
            assertEquals(1, store.findCalls.get(), "Second lookup should hit L1 cache");
        }
    }

    @Test
    void saveWritesThroughToL1AndClearsPriorNegativeCache() throws SQLException {
        InMemoryUrlStore store = new InMemoryUrlStore();

        try (CachedUrlRepository repo = new CachedUrlRepository(store, testConfigWithUnreachableRedis())) {
            String expectedNextCode = Base62Encoder.encode(100_000_000L, "test-secret-key");

            assertEquals(Optional.empty(), repo.findLongUrl(expectedNextCode));
            assertEquals(1, store.findCalls.get());

            String savedCode = repo.save("https://example.org/new");
            assertEquals(expectedNextCode, savedCode);

            assertEquals(Optional.of("https://example.org/new"), repo.findLongUrl(savedCode));
            assertEquals(1, store.findCalls.get(), "Write-through save() should serve from L1 without extra DB query");
        }
    }

    @Test
    void validatesShortCodesAndHttpUrls() {
        assertTrue(Main.isValidShortCode("6LAze"));
        assertTrue(Main.isValidShortCode("aB901234567"));
        assertFalse(Main.isValidShortCode("favicon.ico"));
        assertFalse(Main.isValidShortCode("tooLongCode123"));
        assertFalse(Main.isValidShortCode("../etc/passwd"));

        assertTrue(Main.isValidHttpUrl("https://example.com/path?a=1&b=2"));
        assertFalse(Main.isValidHttpUrl("javascript:alert(1)"));
        assertFalse(Main.isValidHttpUrl("file:///etc/passwd"));
        assertFalse(Main.isValidHttpUrl("not-a-url"));
    }
}