# Báo cáo Thực nghiệm Các Mô hình Kiến trúc (ARCH-0 → ARCH-5) [QUICK_REGRESSION_SMOKE]

- **Thời điểm chạy (UTC)**: `2026-12-10T15:17:37.896844+00:00`
- **Chế độ thực nghiệm**: `QUICK_REGRESSION_SMOKE` (Warm-up `2.5s` | Đo `3` lần × `3.0s` | Cooldown `0.5s`)
- **Full Commit SHA**: `a4a55fe57629aadd232ed3da87e8acd420d49cca` (`DIRTY (diff_sha256=69105882b6b4b0d7606a5e8e6a5e5f87c2e9055ac0b2eadbf6df02e80baaf3be)`)
- **Artifact JAR**: `single-store-service-0.0.1-SNAPSHOT.jar` (`sha256=460a2a3f3ad738d0c32d979c33e14c481f277877d35a63be7280c5922577497e`)
- **Môi trường thực thi**: `Windows 11` | CPU `20` luồng | RAM `15.71 GiB` | `openjdk version "25.0.4.1" 2026-08-18 LTS`
- **Cấu hình công bằng**: JVM `-Xms512m -Xmx1024m` | Tổng ngân sách kết nối HikariCP cố định = `20` (Single-Pool `20` vs Dual-Pool `10 Primary + 10 Replica`) | Dataset `800` sản phẩm, `32` khách hàng, `50` đơn hàng lịch sử
- **Ghi chú trung thực**: `Benchmark tier=QUICK_REGRESSION_SMOKE. *-H2-SIMULATION models run in-process H2 MySQL-mode on the Windows host (fixed 20-connection budget) and must not be compared directly to MySQL disk durability. To isolate each architectural layer fairly on real MySQL 8.4, ARCH-1-MYSQL-DIRECT (direct API) vs ARCH-2-DOCKER-GATEWAY (Nginx) vs ARCH-3-DOCKER-BFF (1-call Next.js BFF) vs ARCH-4-MYSQL-INTEGRATED (MySQL 8.4 GTID Primary-Replica, Sidecar OFF) vs ARCH-5-MYSQL-INTEGRATED (Sidecar ON) all share the same 20-connection total HikariCP budget and identical dataset, with per-container Docker CPU/RAM sampled via `docker stats`.`

## 1. Bảng So sánh Hiệu năng Median Steady-State, Phân tán & Đúng đắn Dữ liệu

| Mô hình | Trạng thái | W1 Catalog Cached (Median RPS ± SD / P95 ms) | W2 Deep-Page Uncached (Median RPS ± SD / P95 ms) | W2 SQL (Primary / Replica) | W3 Admin Overview (Ops/s [HTTP RPS] / P95 ms) | W4 Mixed 85/15 (Median RPS ± SD / Orders 201) | Oversell / Duplicate |
|---|---|---:|---:|---:|---:|---:|---:|
| **ARCH-0-H2-SINGLE** (Single-DB Baseline, Cache OFF (Pool=20)) | `MEASURED_H2_JVM_SIMULATION` | 841.7 ± 178.73 / 79.03 | 1088.9 ± 26.2 / 64.6 | 6576 / 0 | 389.26 [1167.78] / 65.22 | 1011.76 ± 180.66 / 440 | 0 / 0 |
| **ARCH-1-H2-CACHED** (Single-DB Optimized, Cache ON + Batch Read (Pool=20)) | `MEASURED_H2_JVM_SIMULATION` | 1111.17 ± 56.64 / 63.11 | 838.26 ± 271.4 / 72.48 | 5060 / 0 | 361.81 [1085.43] / 70.41 | 785.52 ± 147.42 / 342 | 0 / 0 |
| **ARCH-1-MYSQL-DIRECT** (MySQL 8.4 Single-DB Direct API Baseline, No Gateway/BFF (Pool=20, W3=3-API)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1196.0 ± 24.85 / 53.61 | 1051.93 ± 109.72 / 59.56 | 6364 / 0 | 385.03 [1155.08] / 59.41 | 1050.0 ± 63.02 / 455 | 0 / 0 |
| **ARCH-2-DOCKER-GATEWAY** (MySQL 8.4 Single-DB + Nginx Gatekeeper & API Gateway (Pool=20, W3=3-API)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1199.57 ± 24.5 / 53.74 | 1095.04 ± 27.74 / 57.63 | 6622 / 0 | 393.1 [1179.3] / 56.56 | 1048.24 ± 59.72 / 453 | 0 / 0 |
| **ARCH-3-DOCKER-BFF** (ARCH-2 + Next.js Customer & Admin BFF (Pool=20, W3=1-BFF)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1128.54 ± 29.16 / 59.59 | 1103.11 ± 43.72 / 58.52 | 6670 / 0 | 294.71 / 83.66 | 1013.66 ± 55.51 / 441 | 0 / 0 |
| **ARCH-4-H2-SIMULATION** (Dual-Pool Read/Write Routing Simulation on H2 (Pool=10+10)) | `MEASURED_H2_JVM_SIMULATION` | 1036.07 ± 37.33 / 68.08 | 901.78 ± 198.57 / 74.23 | 0 / 5450 | 346.71 [1040.12] / 79.06 | 1007.6 ± 114.53 / 438 | 0 / 0 |
| **ARCH-4-MYSQL-INTEGRATED** (Full Stack + MySQL 8.4 GTID Primary-Replica Cluster (Pool=10+10, Sidecar OFF)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1120.67 ± 46.71 / 61.59 | 976.82 ± 25.5 / 59.53 | 0 / 5908 | 303.93 / 73.48 | 923.0 ± 40.27 / 402 | 0 / 0 |
| **ARCH-5-H2-SIMULATION** (ARCH-4 Simulation + Active Python Telemetry Sidecar (Pool=10+10)) | `MEASURED_H2_JVM_SIMULATION` | 1059.74 ± 62.53 / 68.26 | 966.22 ± 167.98 / 69.33 | 0 / 5836 | 384.57 [1153.72] / 69.86 | 1038.48 ± 139.33 / 450 | 0 / 0 |
| **ARCH-5-MYSQL-INTEGRATED** (Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar (Pool=10+10, Sidecar ON)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1141.91 ± 22.2 / 57.25 | 1063.19 ± 21.71 / 60.85 | 0 / 6424 | 372.05 / 57.15 | 965.38 ± 27.83 / 415 | 0 / 0 |

## 2. Chi phí Tài nguyên Container Docker (CPU Avg Docker % / RAM Peak MiB — `R04`)

> Quy ước: CPU mỗi container theo chuẩn Docker (`100% = 1 logical core`; có thể vượt `100%` khi dùng đa nhân). `Total Simultaneous RAM Peak` tính từ tổng bộ nhớ tại **cùng thời điểm mẫu**, không cộng các đỉnh rời rạc.

| Mô hình | Trạng thái đo | API (CPU / Peak RAM) | MySQL Primary | MySQL Replica | Gateway (Nginx) | Frontend / BFF | Sidecar | Tổng Hệ thống (CPU Avg / Simultaneous Peak RAM) |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| **ARCH-1-MYSQL-DIRECT** | `MEASURED` (`n=25`) | 215.97% / 621.7 MiB | 61.09% / 516.9 MiB | NOT_ENABLED | 0.65% / 17.97 MiB | 0.0% / 38.14 MiB | NOT_ENABLED | 277.71% (norm 13.89%) / **1184.02 MiB** |
| **ARCH-2-DOCKER-GATEWAY** | `MEASURED` (`n=25`) | 137.99% / 480.3 MiB | 64.63% / 528.1 MiB | NOT_ENABLED | 26.55% / 21.04 MiB | 3.89% / 39.05 MiB | NOT_ENABLED | 233.06% (norm 11.65%) / **1061.79 MiB** |
| **ARCH-3-DOCKER-BFF** | `MEASURED` (`n=25`) | 96.56% / 460.9 MiB | 57.6% / 530.9 MiB | NOT_ENABLED | 18.29% / 21.34 MiB | 24.69% / 176.9 MiB | NOT_ENABLED | 197.14% (norm 9.86%) / **1186.59 MiB** |
| **ARCH-4-MYSQL-INTEGRATED** | `MEASURED` (`n=25`) | 199.39% / 547.0 MiB | 24.98% / 472.2 MiB | 50.27% / 529.9 MiB | 21.38% / 20.71 MiB | 26.24% / 188.3 MiB | CONTAINER_STOPPED | 322.26% (norm 16.11%) / **1671.53 MiB** |
| **ARCH-5-MYSQL-INTEGRATED** | `MEASURED` (`n=25`) | 123.87% / 471.4 MiB | 23.35% / 480.2 MiB | 50.73% / 534.1 MiB | 21.7% / 21.62 MiB | 26.64% / 196.5 MiB | 0.0% / 12.2 MiB | 246.29% (norm 12.31%) / **1707.09 MiB** |
