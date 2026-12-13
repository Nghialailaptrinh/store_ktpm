# Store KTPM — Post-Fix Release Performance & Background Job Verification (F12)

## 1. Provenance & Multi-Process Stack

- **Executed UTC**: `2026-12-13T08:27:00.123240+00:00`
- **Source Commit SHA**: `a6b370eede934235d82b42ae2f5a8303a40e7909`
- **Spring Boot JAR**: `single-store-service-0.0.1-SNAPSHOT.jar` (`SHA-256: 44c0f9f734b195f0bddb41bbacc0d6c6758acc6ea1ca175921450b86300e197e`)
- **OS / Hardware**: `Windows 11 (10.0.26300)` · `20` logical CPUs · `15.71` GiB RAM
- **Runtime & Real Dependencies**: `openjdk version "25.0.4.1" 2026-08-18 LTS` · `MySQL 8.4.13` · `RabbitMQ 4` · `Silo S3`
- **Process Topology**: `1 Stateless API JVM (Pool=12)` + `2 Competing Job Worker JVMs (Pool=4 each, total MySQL budget=20)`
- **Repetitions**: `3` measured repetitions per workload after untimed warm-up

## 2. Storefront, Checkout, Replay & Paginated Inventory Workloads (`PF-01`..`PF-06`)

| ID | Workload | Median RPS | Median P50 (ms) | Median P95 (ms) | Median P99 (ms) | Failed | API CPU % | API Peak MiB |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| `PF-01` | Catalog (GET /api/products?page=0&size=20, warm cache) | 735.15 | 17.30 | 35.07 | 40.11 | 0 | 18.34% | 790.8 |
| `PF-02` | Deep Pagination (GET /api/products?page=18&size=20) | 433.96 | 29.57 | 55.73 | 76.87 | 0 | 25.42% | 804.5 |
| `PF-03` | Concurrent Checkout (POST /api/orders with Idempotency-Key) | 165.04 | 65.68 | 122.93 | 146.57 | 0 | 22.08% | 821.6 |
| `PF-04` | Idempotency Replay (POST /api/orders same committed key) | 262.70 | 41.64 | 64.06 | 85.15 | 0 | 28.02% | 851.7 |
| `PF-05` | Mixed Read/Write (80% Catalog/Detail + 20% Checkout) | 639.85 | 15.26 | 71.47 | 95.32 | 0 | 26.86% | 863.4 |
| `PF-06` | Paginated Inventory History (GET /api/admin/products/{id}/inventory?page=0&size=20&type=ADJUSTMENT_IN) | 487.27 | 23.10 | 29.13 | 34.03 | 0 | 22.18% | 864.6 |

## 3. Background Job Submission vs Multi-Worker Completion (`PF-07` — Post F01/F02 Hardening)

> HTTP `202 Accepted` submission throughput is measured strictly separately from asynchronous multi-worker completion throughput.

| Metric | Median | Min | Max | Notes |
|---|---:|---:|---:|---|
| **Accepted Jobs/s (`HTTP 202` + Outbox commit)** | **88.51** | 54.24 | 93.93 | Transactional `background_jobs` + `outbox_events` (`JobDispatchRequested`) |
| **Submission P95 Latency (ms)** | **171.05** | 156.01 | 216.32 | API HTTP `202` latency |
| **Completed Jobs/s (`2` Competing Workers)** | **20.61** | 14.65 | 21.31 | Real S3 Claim Check CSV Import (25 rows/job) + Sales Report Export |
| **End-to-End Job Completion P50 (ms)** | **212.06** | 210.54 | 658.80 | `completed_at - created_at` across all jobs in burst |
| **End-to-End Job Completion P95 (ms)** | **316.81** | 281.69 | 777.04 | Includes queue wait + leased execution + S3 upload |
| **Backlog Drain Time (ms)** | **970.29** | 938.43 | 1365.55 | Wall-clock time to drain 20-job mixed burst to `0` queued/running |
| **Peak Queue Depth in DB** | **0** | 0 | 0 | Observed concurrent `QUEUED + RUNNING` jobs |
| **Duplicate Broker Deliveries Injected** | **4** | 4 | 4 | Extra `JobClaimCheckMessage` deliveries published mid-execution |
| **Duplicate Side Effects / Failed Jobs** | **`0 / 0`** | `0` | `0` | Leased `claim_token` fencing prevented all duplicate executions |
| **Workers CPU Avg % / RSS Peak (MiB)** | **10.80% / 1019.2** | - | - | Sum across `worker-1` + `worker-2` JVMs |
| **Max HikariCP Pool Waiting Threads** | **0** | `0` | 0 | Zero connection starvation under 20-connection budget |

## 4. Database Correctness & Conservation Invariants

- **7-Table MySQL Conservation**: `{"total_orders": 400, "negative_stock_products": 0, "orphan_order_items": 0, "duplicate_order_codes": 0, "stock_movement_conservation_mismatches": 0, "non_succeeded_background_jobs": 0, "all_invariants_passed": true}`
