# Báo cáo Thực nghiệm Các Mô hình Kiến trúc (ARCH-0 → ARCH-5)

- **Thời điểm chạy (UTC)**: `2026-12-10T12:29:19.072628+00:00`
- **Full Commit SHA**: `c9eaf3401a96fbf7317f6082c2e5b482264b79ce` (`CLEAN`)
- **Artifact JAR**: `single-store-service-0.0.1-SNAPSHOT.jar` (`sha256=460a2a3f3ad738d0c32d979c33e14c481f277877d35a63be7280c5922577497e`)
- **Môi trường thực thi**: `Windows 11` | CPU `20` luồng | RAM `15.71 GiB` | `openjdk version "25.0.4.1" 2026-08-18 LTS`
- **Cấu hình công bằng**: JVM `-Xms512m -Xmx1024m` | Tổng ngân sách kết nối HikariCP cố định = `20` (Single-Pool `20` vs Dual-Pool `10 Primary + 10 Replica`) | Dataset `261` sản phẩm, `32` khách hàng | Lặp `3` lần × `2.5s` (lấy **Median RPS** ± `stdev`)
- **Ghi chú trung thực**: `Measured *-H2-SIMULATION models run in-process H2 MySQL-mode on a single Windows physical host (20-connection total HikariCP budget) to isolate application Cache-Aside, ReadWriteRoutingDataSource dual-pool routing, and Python Sidecar overhead. Measured *-DOCKER-* and *-MYSQL-INTEGRATED models run real Nginx 1.27 Gatekeeper/Gateway, Next.js 16 standalone BFF, Spring Boot 3.5, and MySQL 8.4 Primary-Replica GTID containers on Docker Desktop (20-connection total budget: 20 Single vs 10+10 Cluster; W3 compares 3 sequential Admin REST calls in ARCH-2 vs 1 aggregated /bff/admin/overview call in ARCH-3..ARCH-5). Single-host Docker Desktop shares one physical CPU/SSD and is distinct from multi-host WAN replication or Kaggle Linux cloud runs.`

## 1. Bảng So sánh Kết quả Median Steady-State & Phân tán

| Mô hình | Trạng thái | W1 Catalog Cached (Median RPS ± SD / P95 ms) | W2 Deep-Page Uncached (Median RPS ± SD / P95 ms) | W2 SQL (Primary / Replica) | W3 Admin Overview (Median RPS / P95 ms) | W4 Mixed 85/15 (Median RPS ± SD / Orders 201) | Oversell / Duplicate |
|---|---|---:|---:|---:|---:|---:|---:|
| **ARCH-0-H2-SINGLE** (Single-DB Baseline, Cache OFF (Pool=20)) | `MEASURED_H2_JVM_SIMULATION` | 1236.1 ± 204.38 / 61.86 | 1138.5 ± 13.42 / 61.79 | 5746 / 0 | 387.23 / 65.3 | 1042.5 ± 159.55 / 375 | 0 / 0 |
| **ARCH-1-H2-CACHED** (Single-DB Optimized, Cache ON + Batch Read (Pool=20)) | `MEASURED_H2_JVM_SIMULATION` | 1125.38 ± 57.49 / 64.08 | 824.14 ± 184.02 / 76.36 | 4166 / 0 | 396.65 / 68.83 | 978.06 ± 153.29 / 353 | 0 / 0 |
| **ARCH-2-DOCKER-GATEWAY** (MySQL 8.4 Single-DB + Nginx Gatekeeper & API Gateway (Pool=20, W3=3-API)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1138.88 ± 15.09 / 58.41 | 1007.29 ± 12.41 / 59.19 | 5094 / 0 | 368.43 / 58.33 | 949.95 ± 22.17 / 347 | 0 / 0 |
| **ARCH-3-DOCKER-BFF** (ARCH-2 + Next.js Customer & Admin BFF (Pool=20, W3=1-BFF)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1157.06 ± 27.13 / 54.68 | 1092.49 ± 45.54 / 57.7 | 5506 / 0 | 340.21 / 65.83 | 939.84 ± 56.34 / 339 | 0 / 0 |
| **ARCH-4-H2-SIMULATION** (Dual-Pool Read/Write Routing Simulation on H2 (Pool=10+10)) | `MEASURED_H2_JVM_SIMULATION` | 1146.18 ± 14.96 / 61.98 | 709.68 ± 286.99 / 88.32 | 0 / 3588 | 396.83 / 66.97 | 1052.01 ± 161.87 / 379 | 0 / 0 |
| **ARCH-4-MYSQL-INTEGRATED** (Full Stack + MySQL 8.4 GTID Primary-Replica Cluster (Pool=10+10, W3=1-BFF)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1110.52 ± 48.07 / 60.07 | 993.09 ± 29.28 / 61.52 | 0 / 5014 | 322.76 / 67.58 | 906.33 ± 38.26 / 331 | 0 / 0 |
| **ARCH-5-H2-SIMULATION** (ARCH-4 Simulation + Active Python Telemetry Sidecar (Pool=10+10)) | `MEASURED_H2_JVM_SIMULATION` | 1092.27 ± 33.04 / 65.76 | 774.85 ± 170.77 / 77.38 | 0 / 3916 | 369.05 / 69.02 | 889.3 ± 180.54 / 321 | 0 / 0 |
| **ARCH-5-MYSQL-INTEGRATED** (Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar (Pool=10+10, W3=1-BFF)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1167.01 ± 34.93 / 57.04 | 1048.73 ± 44.62 / 59.29 | 0 / 5292 | 324.71 / 70.53 | 994.56 ± 34.72 / 360 | 0 / 0 |
