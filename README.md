# High-Throughput URL Shortener (Java + PostgreSQL + Redis + Caffeine)

A high-performance, low-latency URL shortener built in Java without heavy web frameworks, engineered through **bottleneck-driven incremental scaling**. Starting from an unpooled single-threaded baseline (**61 req/s, 81.8% errors**), each architectural layer was stressed with `k6` and tuned until reaching **9,009.34 req/s** with **0.00% errors** and a **3.40 ms median latency**.

---

## Architecture

```text
                        ┌──────────────────────────────────────────────┐
                        │           Java HTTP Server (JDK)             │
  Client / k6 ─────────▶│   Fixed Thread Pool (32) + Backlog (256)     │
                        └──────────────────────┬───────────────────────┘
                                               │
                                               ▼
                        ┌──────────────────────────────────────────────┐
                        │        CachedUrlRepository (Decorator)       │
                        │                                              │
                        │  1. L1 Cache: Caffeine (In-Process Heap)     │
                        │     • Max 10,000 entries | 60s TTL           │
                        │     • Serves hot reads in ~50ns (0 network)  │
                        └──────────────────────┬───────────────────────┘
                                               │ L1 Miss
                                               ▼
                        ┌──────────────────────────────────────────────┐
                        │  2. L2 Cache: Redis 7 (JedisPool, max=32)    │
                        │     • 128MB maxmemory | allkeys-lru          │
                        │     • Positive TTL: 3600s                    │
                        │     • Negative TTL: 60s ("__NULL__" guard)   │
                        │     • Graceful fallback on Redis outage      │
                        └──────────────────────┬───────────────────────┘
                                               │ L2 Miss / Write
                                               ▼
                        ┌──────────────────────────────────────────────┐
                        │  3. Persistence: UrlRepository (HikariCP)    │
                        │     • Pool size: 20 | PostgreSQL 16          │
                        │     • Base62 encoding over DB sequence       │
                        └──────────────────────────────────────────────┘
