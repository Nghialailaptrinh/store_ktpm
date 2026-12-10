# Báo cáo Thực nghiệm Các Mô hình Kiến trúc (ARCH-0 → ARCH-5)

- **Thời điểm chạy (UTC)**: `2026-12-10T07:41:26.383613+00:00`
- **Full Commit SHA**: `7dbce3cf9608ff40d7cc0f58cba3acf927f90a51` (`CLEAN`)
- **Artifact JAR**: `single-store-service-0.0.1-SNAPSHOT.jar` (`sha256=875abeceb6bc1ca7e58024f4fee0b885a3acda189fb1d1bafef5d1687814310d`)
- **Môi trường thực thi**: `Windows 11` | CPU `20` luồng | RAM `15.71 GiB` | `openjdk version "25.0.4.1" 2026-08-18 LTS`
- **Cấu hình công bằng**: JVM `-Xms512m -Xmx1024m` | Tổng ngân sách kết nối HikariCP cố định = `20` (Single-Pool `20` vs Dual-Pool `10 Primary + 10 Replica`) | Dataset `261` sản phẩm, `32` khách hàng | Lặp `3` lần × `2.5s` (lấy **Median RPS** ± `stdev`)
- **Ghi chú trung thực**: `Measured *-H2-SIMULATION models run on a single Windows physical host with fixed 20-connection total HikariCP budget to isolate application Cache-Aside, ReadWriteRoutingDataSource dual-pool routing, and Python Sidecar polling overhead. They MUST NOT be interpreted as multi-host MySQL 8.4 GTID network replication throughput; Docker Nginx/BFF/MySQL-Cluster models and Kaggle Linux + MySQL 8.4 benchmarks are honestly marked NOT_VERIFIED locally.`

## 1. Bảng So sánh Kết quả Median Steady-State & Phân tán

| Mô hình | Trạng thái | W1 Catalog Cached (Median RPS ± SD / P95 ms) | W2 Deep-Page Uncached (Median RPS ± SD / P95 ms) | W2 SQL (Primary / Replica) | W3 Admin 3-API (Median RPS / P95 ms) | W4 Mixed 85/15 (Median RPS ± SD / Orders 201) | Oversell / Duplicate |
|---|---|---:|---:|---:|---:|---:|---:|
| **ARCH-0-H2-SINGLE** (Single-DB Baseline, Cache OFF (Pool=20)) | `MEASURED_H2_JVM_SIMULATION` | 1588.2 ± 391.17 / 47.27 | 1824.39 ± 8.72 / 43.12 | 9168 / 0 | 594.26 / 45.51 | 1548.69 ± 260.97 / 556 | 0 / 0 |
| **ARCH-1-H2-CACHED** (Single-DB Optimized, Cache ON + Batch Read (Pool=20)) | `MEASURED_H2_JVM_SIMULATION` | 1739.21 ± 404.94 / 42.79 | 2083.91 ± 583.8 / 29.75 | 10462 / 0 | 727.63 / 33.11 | 1743.74 ± 305.6 / 626 | 0 / 0 |
| **ARCH-2-DOCKER-GATEWAY** (ARCH-1 + Nginx Gatekeeper & API Gateway) | `NOT_VERIFIED_DOCKER_INACTIVE` | - | - | - | - | - | - |
| **ARCH-3-DOCKER-BFF** (ARCH-2 + Next.js Customer & Admin BFF) | `NOT_VERIFIED_DOCKER_INACTIVE` | - | - | - | - | - | - |
| **ARCH-4-H2-SIMULATION** (Dual-Pool Read/Write Routing Simulation on H2 (Pool=10+10)) | `MEASURED_H2_JVM_SIMULATION` | 1860.71 ± 24.36 / 42.08 | 1812.47 ± 455.41 / 43.98 | 0 / 9122 | 638.7 / 43.68 | 1675.58 ± 233.69 / 602 | 0 / 0 |
| **ARCH-4-MYSQL-INTEGRATED** (Full Stack + MySQL 8.4 GTID Primary-Replica Cluster) | `NOT_VERIFIED_DOCKER_INACTIVE` | - | - | - | - | - | - |
| **ARCH-5-H2-SIMULATION** (ARCH-4 Simulation + Active Python Telemetry Sidecar (Pool=10+10)) | `MEASURED_H2_JVM_SIMULATION` | 1733.61 ± 60.31 / 43.36 | 1592.06 ± 321.05 / 43.88 | 0 / 8014 | 577.63 / 42.56 | 1613.79 ± 290.46 / 580 | 0 / 0 |
| **ARCH-5-MYSQL-INTEGRATED** (Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar) | `NOT_VERIFIED_DOCKER_INACTIVE` | - | - | - | - | - | - |
