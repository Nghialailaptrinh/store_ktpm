# Store KTPM — Phase 2 Kaggle CPU + MySQL 8 Before/After Benchmark Report (F05)

## 1. Provenance & Fixed Experimental Conditions

- **Generated UTC**: `2026-12-13T18:40:21.291122+00:00`
- **Environment**: `Kaggle CPU Notebook (Linux single-VM, MySQL 8.x + Java 21, no Docker daemon)` (`4` vCPUs, `31.35` GiB RAM)
- **Java / MySQL / Locust**: `openjdk version "21.0.13.1" 2026-11-17` · `MySQL 8.0.46-0ubuntu0.24.04.6` · `locust 2.32.1 from /usr/local/lib/python3.13/dist-packages/locust (Python 3.13.18)`
- **JVM Heap & DB Pool**: `-Xms512m -Xmx1024m` · `HikariCP Pool=20`
- **Dataset & Load**: `2000` catalog products · `30` concurrent users · spawn rate `10/s`
- **Timing**: warm-up `30s` · measurement `60s` × `3` repetitions (`OFFICIAL_KAGGLE_PHASE2_AB`)
- **Historical Baseline A Reference**: `c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8`
- **Before (Baseline B)**: `01c069b13fcbe9352041571d82d69dc78b6e47a6` (`JAR SHA-256: 2744d6e1c4b82f24432dd505dd38bff6c98cdb7dfd668889c7cdcc911f3ae2b7`)
- **After (Phase 2 Candidate C)**: `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` (`JAR SHA-256: 81e96b60272df98a30802d9187e9150d158420b5285ce3944166107c3608283f`)

## 2. Median Throughput, P95/P99 Latency & Correctness Across K01–K10

| Workload | Description | Before HTTP RPS | After HTTP RPS | Δ RPS | Before Biz Ops/s | After Biz Ops/s | Before P95 (ms) | After P95 (ms) | After Cache Hit | Invariants |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| `K01` | Catalog (page 0) | 221.25 | 226.97 | +2.6% | 221.25 | 226.97 | 8.00 | 4.00 | 0.9999 | `PASS` |
| `K02` | Product search | 212.03 | 227.07 | +7.1% | 212.03 | 227.07 | 22.00 | 4.00 | 0.9993 | `PASS` |
| `K03` | Product detail | 224.38 | 227.22 | +1.3% | 224.38 | 227.22 | 5.00 | 4.00 | 0.9993 | `PASS` |
| `K04` | Deep pagination (page 50) | 218.80 | 218.82 | +0.0% | 218.80 | 218.82 | 11.00 | 11.00 | NOT_AVAILABLE | `PASS` |
| `K05` | Customer order history | 220.77 | 223.62 | +1.3% | 220.77 | 223.62 | 9.00 | 6.00 | NOT_AVAILABLE | `PASS` |
| `K06` | Concurrent checkout | 186.42 | 187.53 | +0.6% | 186.42 | 187.53 | 44.00 | 42.00 | NOT_AVAILABLE | `PASS` |
| `K07` | Hot-product contention (stock=50) | 219.83 | 219.55 | -0.1% | 0.83 | 0.83 | 9.00 | 10.00 | NOT_AVAILABLE | `PASS` |
| `K08` | Idempotency replay | 220.33 | 220.90 | +0.3% | 220.33 | 220.90 | 9.00 | 9.00 | NOT_AVAILABLE | `PASS` |
| `K09` | Mixed read/write (80/20) | 214.05 | 221.28 | +3.4% | 214.05 | 221.28 | 29.00 | 17.00 | 0.7715 | `PASS` |
| `K10_COLD` | Catalog + detail (cold / uncached) | 221.58 | 222.47 | +0.4% | 221.58 | 222.47 | 8.00 | 7.00 | NOT_AVAILABLE | `PASS` |
| `K10_WARM` | Catalog + detail (warm cache) | 221.88 | 227.03 | +2.3% | 221.88 | 227.03 | 8.00 | 4.00 | 0.9992 | `PASS` |

### 2.2. P50 / P99 Latency, Error Rate & Resource Consumption (JVM & MySQL CPU/RAM)

| Workload | Before P50 (ms) | After P50 (ms) | Before P99 (ms) | After P99 (ms) | Before Sys Err % | After Sys Err % | Before JVM CPU / RAM (MiB) | After JVM CPU / RAM (MiB) | Before MySQL CPU / RAM (MiB) | After MySQL CPU / RAM (MiB) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `K01` | 5.00 | 2.00 | 11.00 | 5.00 | 0.0000 | 0.0000 | 6.37% / 775.71 | 2.98% / 863.95 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K02` | 10.00 | 2.00 | 30.00 | 5.00 | 0.0000 | 0.0000 | 6.09% / 776.30 | 2.71% / 866.25 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K03` | 3.00 | 2.00 | 7.00 | 5.00 | 0.0000 | 0.0000 | 5.38% / 796.34 | 2.67% / 867.22 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K04` | 7.00 | 6.00 | 15.00 | 15.00 | 0.0000 | 0.0000 | 6.23% / 800.49 | 7.32% / 883.57 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K05` | 6.00 | 4.00 | 12.00 | 9.00 | 0.0000 | 0.0000 | 12.77% / 838.51 | 7.51% / 902.59 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K06` | 29.00 | 27.00 | 57.00 | 54.00 | 0.0000 | 0.0000 | 18.06% / 855.98 | 17.83% / 959.18 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K07` | 6.00 | 6.00 | 15.00 | 16.00 | 0.0000 | 0.0000 | 12.44% / 857.38 | 13.01% / 960.70 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K08` | 6.00 | 6.00 | 12.00 | 11.00 | 0.0000 | 0.0000 | 11.91% / 860.69 | 12.13% / 983.93 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K09` | 7.00 | 4.00 | 39.00 | 23.00 | 0.0000 | 0.0000 | 13.94% / 894.02 | 6.08% / 987.87 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K10_COLD` | 4.00 | 4.00 | 11.00 | 10.00 | 0.0000 | 0.0000 | 8.75% / 756.85 | 8.16% / 867.75 | 0.00% / 1.84 | 0.00% / 1.84 |
| `K10_WARM` | 4.00 | 2.00 | 13.00 | 6.00 | 0.0000 | 0.0000 | 7.59% / 775.87 | 2.98% / 988.25 | 0.00% / 1.84 | 0.00% / 1.84 |

## 3. Correctness & Contention Notes

- `K07` separates HTTP `201` order creations (`Biz Ops/s`) from valid HTTP `409` out-of-stock rejections; neither baseline allows negative stock.
- `K08` replays committed `(userId, Idempotency-Key)` pairs and verifies zero extra order rows or stock deductions in MySQL.
- Metrics unavailable on `Baseline B` (such as `/api/internal/telemetry` SQL/cache counters introduced in Phase 2 hardening) are reported as `NOT_AVAILABLE` (`null` in JSON), never `0`.
