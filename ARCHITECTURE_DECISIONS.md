# Architecture Decision Records (ADRs)

This document captures the technical trade-offs, alternatives rejected, and `k6` benchmark evidence behind each core infrastructure choice in this URL shortener.

---

## ADR-001: HikariCP for Database Connection Pooling

### Context & Bottleneck
In **Phase 1**, opening a raw `DriverManager.getConnection()` per HTTP request caused **81.80% request failures** and capped throughput at **~61 req/s** (`533.75 ms` average latency). Every request paid ~15–20 ms of TCP/TLS handshake and PostgreSQL backend process fork overhead, quickly exhausting PostgreSQL's `max_connections` limit under 150 concurrent virtual users.

### Decision
Adopt **HikariCP** (`maximumPoolSize=20`, `minimumIdle=5`, `connectionTimeout=3000ms`, `TimeZone=UTC`) paired with a fixed 32-thread HTTP worker pool.

### Why HikariCP Over Alternatives
- **Bytecode-Level Overhead Reduction:** Uses `FastList` instead of `ArrayList` and `ConcurrentBag` for lock-free connection borrowing—making connection acquisition sub-millisecond while letting the PostgreSQL JDBC driver reuse server-side prepared statements.
- **Controlled Backpressure (`maxPoolSize=20`):** Rather than letting 150 concurrent users overwhelm PostgreSQL CPU/disk I/O with context-switching, HikariCP queues excess callers safely up to `3000ms`. (Following the PostgreSQL sizing formula `connections ≈ (core_count * 2) + effective_spindle_count`, 20 connections saturates local Docker PostgreSQL without thrashing.)
- **Alternatives Considered:**
  - *Apache DBCP2 / C3P0:* Higher lock contention and heavier memory/CPU footprint per borrow/return cycle.
  - *PgBouncer (External Proxy):* Valuable in multi-service production fleets, but unnecessary operational hop for a single-service deployment when HikariCP already manages pooling in-process.

### Measured Impact
Throughput jumped **68x** from **~61 req/s** to **4,197.93 req/s**, and error rates dropped from **81.80% to 0.00%**.

---

## ADR-002: Redis 7 as L2 Distributed Cache with Circuit Breaker

### Context & Bottleneck
URL shorteners are overwhelmingly read-heavy (90%+ `GET /{shortCode}` redirects vs. `POST` creations). Even with HikariCP, every redirect in Phase 2 still executed a disk-backed B-tree index lookup on PostgreSQL, capping throughput at **4,197.93 req/s** and leaving PostgreSQL vulnerable to traffic spikes on viral links. Additionally, if Redis becomes unreachable, synchronous socket timeouts on every read and write would stall worker threads.

### Decision
Introduce **Redis 7** (`JedisPool`, `maxTotal=32`, `maxmemory 128mb`, `allkeys-lru`, `150ms` socket timeout) using a **Cache-Aside + Write-Through** strategy:
- **Positive TTL (`3600s`):** Populated immediately via write-through on `POST /api/v1/urls` (evicting any prior negative sentinel) and on L2 cache misses.
- **Negative TTL (`60s` with `"__NULL__"` sentinel):** Caches valid-format non-existent short codes to prevent **cache penetration** (404 floods hitting PostgreSQL).
- **Fast-Fail Circuit Breaker:** Trips open for `10s` after `3` consecutive Redis errors, routing requests directly to PostgreSQL with `0ms` Redis timeout penalty and auto-probing once the cooldown expires.

### Why Redis Over Alternatives
- **Shared State Across Restarts & Horizontal Scaling:** Unlike in-memory caches, Redis survives JVM deployments/restarts without cold-start database stampedes and shares cache state across multiple stateless app instances behind a load balancer.
- **Built-In TTL & LRU Eviction (`allkeys-lru`):** Automatically evicts cold links when memory reaches 128 MB without custom cleanup cron jobs.
- **Write-Through on Creation:** Immediately writing newly created links to Redis prevents a race condition where a pre-creation probe cached `"__NULL__"` and caused a newly minted link to return `404` until TTL expiry.
- **Alternatives Considered:**
  - *Memcached:* Slightly simpler multithreaded key-value store, but Redis offers richer data structures and native persistence/replication options.

### Measured Impact
Offloaded **99.999%** of PostgreSQL read queries during `k6` load tests while maintaining **0.00% errors** (`3,871.43 req/s`, `14.32 ms` median latency).

---

## ADR-003: Caffeine as L1 In-Process JVM Heap Cache

### Context & Bottleneck
While Redis eliminated PostgreSQL read load in **Phase 3**, every redirect still paid a TCP/Docker loopback network round-trip (`App -> Redis -> App`), limiting throughput to **3,871.43 req/s** and keeping median latency at **14.32 ms**.

### Decision
Layer **Caffeine** (`maximumSize=10,000`, `60s` positive TTL, `5s` negative TTL) in front of Redis as an **L1 in-process cache** inside `CachedUrlRepository`.

### Why Caffeine Over Alternatives
- **Zero Network I/O on Hot Links:** Viral short links are served directly from JVM heap in ~50 nanoseconds instead of crossing a TCP socket.
- **Safe Immutability Semantics:** Once a `shortCode -> longUrl` mapping is created, it never mutates. Because mappings are immutable, L1 entries never suffer from stale-write invalidation bugs across nodes, and a short `60s` positive TTL (`5s` negative TTL) keeps heap usage strictly bounded.
- **Window TinyLFU Eviction Policy:** Unlike strict LRU (where a bot scanning 10,000 random links flushes out genuinely popular links), Caffeine's Window TinyLFU tracks access frequency sketches and only admits keys that beat the eviction candidate's frequency.
- **Lock-Free Striped Concurrency:** Uses asynchronous ring buffers for read/write tracking, avoiding lock contention across all 32 HTTP worker threads.
- **Alternatives Considered:**
  - *`ConcurrentHashMap`:* Has no automatic size bounds or TTL expiration, risking `OutOfMemoryError` under sustained traffic.
  - *Guava Cache:* Predecessor to Caffeine; uses segmented LRU locks with lower hit rates and higher contention under multi-threaded load.

### Measured Impact
Throughput jumped **2.3x** from **3,871.43 req/s** to **9,009.34 req/s**, and median (`p50`) latency dropped **4.2x** from **14.32 ms** to **3.40 ms** with **0.00% errors**.

---

## ADR-004: Keyed 40-Bit Feistel Obfuscation + Base62 & Input Guards

### Context & Bottleneck
Encoding raw sequential PostgreSQL sequence IDs (`100,000,000`, `100,000,001`, ...) directly into Base62 produces predictable, monotonic URLs (`6LAze`, `6LAzf`), revealing total link volume and allowing trivial sequential enumeration. Conversely, permuting the full 62-bit integer space stretches small IDs into 10–11 character codes. Additionally, unvalidated request paths like `/favicon.ico` polluted Redis with `"__NULL__"` entries.

### Decision
- Apply a **4-round keyed Feistel network** (round keys derived via SHA-256 from `BASE62_SECRET_KEY`) over a **40-bit domain** (`2 × 20-bit` halves, ~1.1 trillion IDs encoded as **6–7 Base62 characters**, with automatic 62-bit fallback beyond $2^{40}$), paired with a regex route guard (`^[0-9a-zA-Z]{1,11}$`) and Jackson `ObjectMapper` deserialization.

### Why Keyed 40-Bit Feistel + Base62 Over Alternatives
- **Compact 6–7 Character Codes:** Restricting the primary permutation domain to 40 bits keeps generated URLs short (~1.1 trillion unique IDs) while preserving deterministic `O(1)` encoding.
- **Zero Collisions Without DB Retries:** Because a Feistel network is a mathematical bijection, distinct sequence IDs are guaranteed to map to distinct scrambled integers—eliminating collision checks or retry loops on `INSERT`.
- **Configurable Non-Sequential Obfuscation:** Consecutive sequence IDs produce unrelated Base62 strings without exposing hard-coded round keys in source control, and existing links remain valid across key rotations because `short_code` is persisted in PostgreSQL.
- **Alternatives Considered:**
  - *62-Bit Full-Width Feistel:* Produced 10–11 character codes for small sequence values, negating URL brevity.
  - *Random `SecureRandom` / UUID substrings:* Require unique-constraint collision checks and retry loops under high write concurrency.

---

## Summary Matrix

| Layer | Technology | Role | Primary Problem Solved |
| :--- | :--- | :--- | :--- |
| **HTTP & Guard** | **JDK `HttpServer` + Jackson** | Thread pool (`32`), regex short-code guard, `8KB` body cap | Prevents malformed path cache pollution & fragile JSON parsing |
| **L1 Cache** | **Caffeine** | Hot-key JVM heap cache (`60s` pos / `5s` neg TTL) | Eliminates TCP network hop for viral URLs (`3.40 ms` p50) |
| **L2 Cache** | **Redis 7 + Circuit Breaker** | Shared distributed cache (`3600s` TTL) + write-through | Survives restarts, blocks 404 floods, fast-fails during outages |
| **DB Pool** | **HikariCP** | Bounded JDBC connection pool (`max=20`, `UTC`) | Eliminates connection handshake overhead (`61` $\rightarrow$ `4,198 req/s`) |
| **Storage** | **PostgreSQL 16** | Durable source of truth + `url_id_seq` | ACID durability & collision-free 40-bit Feistel Base62 codes |
