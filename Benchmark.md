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