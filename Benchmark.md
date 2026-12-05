# Performance Benchmarks & Scaling Log

## Test Environment & Workload
* **Hardware / OS:** Local Windows workstation, Docker Desktop (PostgreSQL 16)
* **Runtime:** Java 17 (`com.sun.net.httpserver.HttpServer`)
* **Load Generator:** Grafana k6 (`load-test.js`)
* **Traffic Profile:** 150 max Virtual Users (VUs) over 35s (`10s` ramp to 20 VUs $\rightarrow$ `20s` at 150 VUs $\rightarrow$ `5s` ramp down), **90% `GET /{shortCode}`** (`302` redirect) / **10% `POST /api/v1/urls`** (`201` create).

---

## Summary Comparison: Phase 1 vs. Phase 2

| Metric | Phase 1: Baseline (Unpooled + Single Thread) | Phase 2: HikariCP + Thread Pool + Backlog | Improvement |
| :--- | :--- | :--- | :--- |
| **Successful Throughput** | ~61 req/s (1,718 ok / 7,726 failed in 28.1s) | **4,197.93 req/s** (146,928 ok in 35.0s) | **~69x throughput** |
| **HTTP Failure Rate** | 81.80% (`connectex` connection refusals) | **0.00%** (0 failures) | **100% reliable** |
| **Average Latency** | 533.75 ms (successful requests) | **14.31 ms** | **37x faster** |
| **Median Latency (`p50`)** | 363.09 ms | **13.04 ms** | **28x faster** |
| **Tail Latency (`p95`)** | 1,420.00 ms (1.42 s) | **32.00 ms** | **44x faster** |
| **Max Latency** | 12,460.00 ms (12.46 s) | **260.69 ms** | **48x faster** |

---

## Phase-by-Phase Engineering Breakdown

### Phase 1: Unpooled & Single-Threaded Baseline
* **Configuration:** `DriverManager.getConnection()` per request, `server.setExecutor(null)` (single worker thread), default TCP accept backlog (`50`).
* **Bottleneck Observed:** The single HTTP thread serialized database I/O (~10–20 ms per TCP + Postgres auth handshake). Incoming connections rapidly filled the 50-slot OS accept queue, causing Windows Winsock to reject 81.8% of concurrent requests with TCP `RST` packets (`connectex: target machine actively refused it`).

### Phase 2: Connection Pooling & Bounded Concurrency
* **Changes Applied:**
    1. Replaced per-request `DriverManager` connections with **HikariCP** (`maximumPoolSize=20`, `minimumIdle=5`, `connectionTimeout=3000ms`).
    2. Configured `HttpServer` with a bounded thread pool (`Executors.newFixedThreadPool(32)`) to process I/O in parallel without thrashing database connections.
    3. Increased the socket accept backlog from `50` to `256` to absorb connection bursts cleanly.
* **Next Bottleneck Identified:** At ~4,200 req/s, 100% of `GET` redirects (~3,780 reads/s) still hit PostgreSQL directly, causing thread contention across the 20 DB connections. Next step: introduce a **Redis Cache-Aside** layer in Phase 3 to push past 5,000+ req/s with single-digit millisecond latency.

---

## Phase 3: Redis Cache-Aside & Bottleneck Isolation

### Summary Comparison (150 VUs, 35s, 90% Read / 10% Write)

| Metric | Phase 2 (PostgreSQL + HikariCP) | Phase 3 (Redis Cache-Aside, 32 Threads) | Phase 3b (64 Threads Experiment) |
| :--- | :--- | :--- | :--- |
| **Throughput** | 4,197.93 req/s | **3,871.43 req/s** | 2,987.18 req/s (CPU contention) |
| **Avg Latency** | 14.31 ms | **15.41 ms** | 19.90 ms |
| **p95 Latency** | 32.00 ms | **36.43 ms** | 51.29 ms |
| **Error Rate** | 0.00% | **0.00%** | 0.00% |
| **DB Read Offload** | 0% (100% hit PostgreSQL) | **99.999%** (`85,302` Redis hits / `1` DB miss) | **99.999%** |

### Key Engineering Takeaways
1. **99.999% Database Read Offload:** Redis (`JedisPool`, `maxmemory 128mb`, `allkeys-lru`, negative caching with `"__NULL__"` sentinel) absorbed 85,302 out of 85,303 redirect lookups, freeing PostgreSQL exclusively for writes and cold cache misses.
2. **Amdahl's Law & Local Environment Ceiling:** Eliminating a sub-millisecond PostgreSQL index lookup did not increase single-box throughput beyond ~4,000 req/s because total latency is dominated by Windows Docker Desktop WSL2 port-forwarding (`localhost:6379` / `5432`), single-selector `com.sun.net.httpserver.HttpServer`, and single-machine CPU sharing between k6, JVM, and Docker.
3. **Thread Pool Sizing (`32` vs `64`):** Doubling worker threads from 32 to 64 degraded throughput by 23% (`3,871` $\rightarrow$ `2,987 req/s`) due to OS thread context-switching overhead on local CPU cores.

## Phase 4: Two-Tier Hybrid Cache (L1 Caffeine + L2 Redis)

### Summary Comparison (150 VUs, 35s, 90% Read / 10% Write)

| Metric | Phase 1 (Baseline) | Phase 2 (HikariCP) | Phase 3 (L2 Redis) | Phase 4 (L1 Caffeine + L2 Redis) |
| :--- | :--- | :--- | :--- | :--- |
| **Throughput** | ~61 req/s | 4,197.93 req/s | 3,871.43 req/s | **9,009.34 req/s** |
| **Error Rate** | 81.80% | 0.00% | 0.00% | **0.00%** |
| **Avg Latency** | 533.75 ms | 14.31 ms | 15.41 ms | **6.01 ms** |
| **Median (`p50`)** | 363.09 ms | 13.04 ms | 14.32 ms | **3.40 ms** |
| **Tail (`p95`)** | 1,420.00 ms | 32.00 ms | 36.43 ms | **18.90 ms** |

### Architecture & Trade-Offs
* **L1 Caffeine (`maximumSize=10,000`, `expireAfterWrite=60s`):** Serves hot redirects from JVM heap memory in nanoseconds, eliminating Docker Desktop Windows NAT round-trips (~8,108 reads/s).
* **L2 Redis (`JedisPool`, `3600s` TTL + `60s` negative cache):** Protects PostgreSQL across restarts and multi-instance deployments while bounding L1 staleness to 60 seconds.