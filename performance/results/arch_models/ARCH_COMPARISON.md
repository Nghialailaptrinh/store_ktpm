# Báo cáo Thực nghiệm Các Mô hình Kiến trúc (ARCH-0 → ARCH-5)

- **Thời điểm chạy (UTC)**: `2026-12-10T03:17:32.496471+00:00`
- **Commit SHA**: `758928a`
- **Môi trường thực thi**: `Windows 11` | CPU `20` luồng | RAM `15.71 GiB` | `openjdk version "25.0.4.1" 2026-08-18 LTS`
- **Ghi chú trung thực**: `All measured processes ran on a single physical host sharing CPU/RAM; ARCH-4/ARCH-5 local JVM run evaluates Spring ReadWriteRoutingDataSource dual-HikariPool overhead on H2 MySQL-mode (not multi-host MySQL GTID network replication). Kaggle Linux CPU + MySQL 8.x benchmark is NOT VERIFIED locally.`

## 1. Bảng So sánh Các Mô hình Đã Đo Trực tiếp (Steady-State)

| Mô hình | Trạng thái | W1 Catalog Cached (RPS / P95 ms) | W2 Deep-Page Uncached (RPS / P95 ms) | W2 Primary / Replica SQL | W3 Admin Overview (RPS / P95 ms) | W4 Mixed 85/15 (RPS / P95 ms) | Oversell / Duplicate |
|---|---|---:|---:|---:|---:|---:|---:|
| **ARCH-0** (Baseline Single-DB (Cache OFF)) | `MEASURED_LOCAL_JVM_H2` | 1054.86 / 69.81 | 1671.79 / 43.3 | 11740 / 0 | 500.52 / 60.25 | 1365.89 / 53.1 | 0 / 0 |
| **ARCH-1** (App Optimization (Cache ON + Batch Read)) | `MEASURED_LOCAL_JVM_H2` | 1686.28 / 44.1 | 1064.27 / 68.73 | 7476 / 0 | 494.52 / 64.32 | 1421.7 / 51.83 | 0 / 0 |
| **ARCH-2** (Nginx Gatekeeper + API Gateway) | `NOT_VERIFIED_DOCKER_INACTIVE` | - | - | - | - | - | - |
| **ARCH-3** (Next.js Customer & Admin BFF) | `NOT_VERIFIED_DOCKER_INACTIVE` | - | - | - | - | - | - |
| **ARCH-4** (Dual-Pool Read/Write Routing (Primary + Replica)) | `MEASURED_LOCAL_JVM_H2` | 1802.9 / 44.69 | 994.91 / 75.56 | 0 / 6992 | 456.14 / 86.48 | 1395.14 / 58.71 | 0 / 0 |
| **ARCH-5** (ARCH-4 + Active Python Telemetry Sidecar) | `MEASURED_LOCAL_JVM_H2` | 1615.69 / 44.92 | 870.23 / 85.43 | 0 / 6130 | 486.13 / 54.39 | 1178.42 / 65.13 | 0 / 0 |
