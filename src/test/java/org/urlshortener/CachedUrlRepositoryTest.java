package org.urlshortener;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CachedUrlRepositoryTest {

    private static class StubUrlRepository extends UrlRepository {
        final AtomicInteger dbLookups = new AtomicInteger(0);
        private final String stubbedUrl;

        StubUrlRepository(String stubbedUrl) {
            super();
            this.stubbedUrl = stubbedUrl;
        }

        @Override
        public Optional<String> findLongUrl(String shortCode) {
            dbLookups.incrementAndGet();
            return Optional.ofNullable(stubbedUrl);
        }
    }

    private AppConfig unreachableRedisConfig() {
        return new AppConfig(
                8080, 32, 256, "http://localhost:8080",
                "jdbc:postgresql://localhost:5432/shortener", "postgres", "postgres", 5,
                "127.0.0.1", 6399, // Unused port to simulate Redis outage
                8, 3600L, 60L, 10_000L, 60L
        );
    }

    @Test
    void fallsBackToPostgresWhenRedisIsDownAndCachesInL1() throws SQLException {
        StubUrlRepository stubDb = new StubUrlRepository("https://www.google.com/search?q=system+design");

        try (stubDb; CachedUrlRepository repo = new CachedUrlRepository(stubDb, unreachableRedisConfig())) {
            Optional<String> first = repo.findLongUrl("6LAze");
            Optional<String> second = repo.findLongUrl("6LAze");

            assertEquals(Optional.of("https://www.google.com/search?q=system+design"), first);
            assertEquals(first, second);
            assertEquals(1, stubDb.dbLookups.get());
        }
    }

    @Test
    void cachesNegativeLookupsInL1ToPreventDbPenetration() throws SQLException {
        StubUrlRepository stubDb = new StubUrlRepository(null);

        try (stubDb; CachedUrlRepository repo = new CachedUrlRepository(stubDb, unreachableRedisConfig())) {
            assertTrue(repo.findLongUrl("missing").isEmpty());
            assertTrue(repo.findLongUrl("missing").isEmpty());

            assertEquals(1, stubDb.dbLookups.get());
        }
    }
}