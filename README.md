# High-Throughput URL Shortener (Java + PostgreSQL + Redis + Caffeine)

A high-performance, low-latency URL shortener built in Java without heavy web frameworks, engineered through **bottleneck-driven incremental scaling**. Starting from an unpooled single-threaded baseline (**61 req/s, 81.8% errors**), each architectural layer was stressed with `k6` and tuned until reaching **9,009.34 req/s** with **0.00% errors** and a **3.40 ms median latency**.

---

## Architecture

![url-shortener-architecture.png](url-shortener-architecture.png)

```text
                        ┌──────────────────────────────────────────────┐
                        │           Java HTTP Server (JDK)             │
  Client / k6 ─────────▶│   Fixed Thread Pool (32) + Backlog (256)     │
                        │   • Jackson JSON parsing + 8KB body cap      │
                        │   • Short-code regex guard (^[0-9a-zA-Z]{1,11}$) │
                        └──────────────────────┬───────────────────────┘
                                               │
                                               ▼
                        ┌──────────────────────────────────────────────┐
                        │        CachedUrlRepository (Decorator)       │
                        │                                              │
                        │  1. L1 Cache: Caffeine (In-Process Heap)     │
                        │     • Max 10,000 entries | 60s positive TTL  │
                        │     • 5s negative TTL + write-through save   │
                        │     • Serves hot reads in ~50ns (0 network)  │
                        └──────────────────────┬───────────────────────┘
                                               │ L1 Miss
                                               ▼
                        ┌──────────────────────────────────────────────┐
                        │  2. L2 Cache: Redis 7 (JedisPool, max=32)    │
                        │     • 128MB maxmemory | allkeys-lru          │
                        │     • Positive TTL: 3600s | Negative: 60s    │
                        │     • Circuit breaker (trips after 3 errors  │
                        │       for 10s, 150ms fast-fail timeout)      │
                        └──────────────────────┬───────────────────────┘
                                               │ L2 Miss / Write
                                               ▼
                        ┌──────────────────────────────────────────────┐
                        │  3. Persistence: UrlRepository (HikariCP)    │
                        │     • Pool size: 20 | PostgreSQL 16 (UTC)    │
                        │     • 4-round 40-bit Feistel + Base62        |
                        |        encoding (6-7 chars, env secret)      │
                        └──────────────────────────────────────────────┘
```

## How to Run & Use (Step-by-Step)

### Prerequisites
* **Java 17+** & **Maven 3.8+**
* **Docker & Docker Compose**
* **[k6](https://k6.io/)** *(optional, for running load tests)*


### Step 1: Clone the Repository
```bash
git clone [https://github.com/mahesh2492/url-shortener.git](https://github.com/mahesh2492/url-shortener.git)
cd url-shortener
```

### Step 2: Start PostgreSQL & Redis
```bash
docker compose up -d
```

### Step 3: Run the Unit Tests
```bash
mvn test
```

### Step 4: Start the Server
```bash
mvn clean compile exec:java -Dexec.mainClass="org.urlshortener.Main"
```
The server starts on http://localhost:8080 by default.

### Step 5: Shorten & Redirect URLs

1. **Health Check**
```bash 
curl -i http://localhost:8080/health
```
2. **Create a Short URL**
```bash
curl -i -X POST http://localhost:8080/api/v1/urls \
  -H "Content-Type: application/json" \
  -d '{"longUrl":"[https://www.google.com/search?q=system+design](https://www.google.com/search?q=system+design)"}'

Expected Response (201 Created):

{
  "shortCode": "6B0vK0c",
  "shortUrl": "http://localhost:8080/6B0vK0c"
}
```

#### 3. Test the Redirect
```bash
curl -i http://localhost:8080/6B0vK0c
```

**Expected Response** (302 Found):

```http
HTTP/1.1 302 Found
Location: [https://www.google.com/search?q=system+design](https://www.google.com/search?q=system+design)
```

### Step 6: Run Load Tests
With the server running on port `8080`:
```bash
k6 run load-test.js
```

---

## Documentation & Deep Dives
* Detailed load test diagnostics: [`BENCHMARKS.md`](./BENCHMARKS.md)
* Why HikariCP, Redis, and Caffeine were chosen: [`ARCHITECTURE_DECISIONS.md`](./ARCHITECTURE_DECISIONS.md)