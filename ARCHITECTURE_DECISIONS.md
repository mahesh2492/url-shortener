# Architecture Decision Records (ADRs)

This document captures the technical trade-offs, alternatives rejected, and `k6` benchmark evidence behind each core infrastructure choice in this URL shortener.

---

## ADR-001: HikariCP for Database Connection Pooling

### Context & Bottleneck
In **Phase 1**, opening a raw `DriverManager.getConnection()` per HTTP request caused **81.80% request failures** and capped throughput at **~61 req/s** (`533.75 ms` average latency). Every request paid ~15–20 ms of TCP/TLS handshake and PostgreSQL backend process fork overhead, quickly exhausting PostgreSQL's `max_connections` limit under 150 concurrent virtual users.

### Decision
Adopt **HikariCP** (`maximumPoolSize=20`, `minimumIdle=5`, `connectionTimeout=3000ms`) paired with a fixed 32-thread HTTP worker pool.

### Why HikariCP Over Alternatives
* **Bytecode-Level Overhead Reduction:** Uses `FastList` instead of `ArrayList`, `ConcurrentBag` for lock-free connection borrowing, and pre-compiled statement caching—making connection acquisition sub-millisecond.
* **Controlled Backpressure (`maxPoolSize=20`):** Rather than letting 150 concurrent users overwhelm PostgreSQL CPU/disk I/O with context-switching, HikariCP queues excess callers safely up to `3000ms`. (Following the PostgreSQL sizing formula `connections ≈ (core_count * 2) + effective_spindle_count`, 20 connections saturates local Docker PostgreSQL without thrashing.)
* **Alternatives Considered:**
    * *Apache DBCP2 / C3P0:* Higher lock contention and heavier memory/CPU footprint per borrow/return cycle.
    * *PgBouncer (External Proxy):* Valuable in multi-service production fleets, but unnecessary operational hop for a single-service deployment when HikariCP already manages pooling in-process.

### Measured Impact
Throughput jumped **68x** from **~61 req/s** to **4,197.93 req/s**, and error rates dropped from **81.80% to 0.00%**.

---

## ADR-002: Redis 7 as L2 Distributed Cache

### Context & Bottleneck
URL shorteners are overwhelmingly read-heavy (90%+ `GET /{shortCode}` redirects vs. `POST` creations). Even with HikariCP, every redirect in Phase 2 still executed a disk-backed B-tree index lookup on PostgreSQL, capping throughput at **4,197.93 req/s** and leaving PostgreSQL vulnerable to traffic spikes on viral links.

### Decision
Introduce **Redis 7** (`JedisPool`, `maxTotal=32`, `maxmemory 128mb`, `allkeys-lru`) using a **Cache-Aside** pattern with:
* **Positive TTL (`3600s`):** Caches valid `shortCode -> longUrl` mappings.
* **Negative TTL (`60s` with `"__NULL__"` sentinel):** Caches non-existent short codes to prevent **cache penetration** (404 floods hitting PostgreSQL).
* **Graceful Degradation:** Catches Redis connection errors and falls back transparently to PostgreSQL.

### Why Redis Over Alternatives
* **Shared State Across Restarts & Horizontal Scaling:** Unlike in-memory caches, Redis survives JVM deployments/restarts without cold-start database stampedes and shares cache state across multiple stateless app instances behind a load balancer.
* **Built-In TTL & LRU Eviction (`allkeys-lru`):** Automatically evicts cold links when memory reaches 128 MB without custom cleanup cron jobs.
* **Lazy Population on Read (Not Write):** Writing only to PostgreSQL on `POST` and populating Redis on the first `GET` prevents single-use or batch-generated URLs from polluting cache memory.
* **Alternatives Considered:**
    * *Memcached:* Slightly simpler multithreaded key-value store, but Redis offers richer data structures (useful if extending to rate-limiting or click counters) and native persistence/replication options.

### Measured Impact
Offloaded **99.999%** of PostgreSQL read queries during `k6` load tests while maintaining **0.00% errors** (`3,871.43 req/s`, `14.32 ms` median latency).

---

## ADR-003: Caffeine as L1 In-Process JVM Heap Cache

### Context & Bottleneck
While Redis eliminated PostgreSQL read load in **Phase 3**, every redirect still paid a TCP/Docker loopback network round-trip (`App -> Redis -> App`), limiting throughput to **3,871.43 req/s** and keeping median latency at **14.32 ms**.

### Decision
Layer **Caffeine** (`maximumSize=10,000`, `expireAfterWrite=60s`) in front of Redis as an **L1 in-process cache** inside `CachedUrlRepository`.

### Why Caffeine Over Alternatives
* **Zero Network I/O on Hot Links:** Viral short links are served directly from JVM heap in ~50 nanoseconds instead of crossing a TCP socket.
* **Safe Immutability Semantics:** Once a `shortCode -> longUrl` mapping is created, it never mutates. Because mappings are immutable, L1 entries never suffer from stale-write invalidation bugs across nodes, and a short `60s` TTL keeps heap usage strictly bounded.
* **Window TinyLFU Eviction Policy:** Unlike strict LRU (where a bot scanning 10,000 random links flushes out genuinely popular links), Caffeine's Window TinyLFU tracks access frequency sketches and only admits keys that beat the eviction candidate's frequency.
* **Lock-Free Striped Concurrency:** Uses asynchronous ring buffers for read/write tracking, avoiding lock contention across all 32 HTTP worker threads.
* **Alternatives Considered:**
    * *`ConcurrentHashMap`:* Has no automatic size bounds or TTL expiration, risking `OutOfMemoryError` under sustained traffic.
    * *Guava Cache:* Predecessor to Caffeine; uses segmented LRU locks with lower hit rates and higher contention under multi-threaded load.

### Measured Impact
Throughput jumped **2.3x** from **3,871.43 req/s** to **9,009.34 req/s**, and median (`p50`) latency dropped **4.2x** from **14.32 ms** to **3.40 ms** with **0.00% errors**.

---

## Summary Matrix

| Layer | Technology | Role | Primary Problem Solved |
| :--- | :--- | :--- | :--- |
| **L1 Cache** | **Caffeine** | Hot-key JVM heap cache (`60s` TTL) | Eliminates TCP network hop for viral URLs (`3.40 ms` p50) |
| **L2 Cache** | **Redis 7** | Shared distributed cache (`3600s` TTL) | Survives app restarts, scales horizontally, blocks 404 floods |
| **DB Pool** | **HikariCP** | Bounded JDBC connection pool (`max=20`) | Eliminates connection handshake overhead (`61` $\rightarrow$ `4,198 req/s`) |
| **Storage** | **PostgreSQL 16** | Durable source of truth + `url_id_seq` | ACID durability & collision-free Base62 sequence IDs |