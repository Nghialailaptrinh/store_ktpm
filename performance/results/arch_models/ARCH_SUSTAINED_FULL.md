# Báo cáo Thực nghiệm Các Mô hình Kiến trúc (ARCH-0 → ARCH-5) [FULL_SUSTAINED_LOAD]

- **Thời điểm chạy (UTC)**: `2026-12-10T15:33:44.653958+00:00`
- **Chế độ thực nghiệm**: `FULL_SUSTAINED_LOAD` (Warm-up `30.0s` | Đo `3` lần × `60.0s` | Cooldown `5.0s`)
- **Full Commit SHA**: `a4a55fe57629aadd232ed3da87e8acd420d49cca` (`DIRTY (diff_sha256=3a26a11b83145aca24f4ae19f94c9abef07ca34b375906050de5b26888eca4f6)`)
- **Artifact JAR**: `single-store-service-0.0.1-SNAPSHOT.jar` (`sha256=460a2a3f3ad738d0c32d979c33e14c481f277877d35a63be7280c5922577497e`)
- **Môi trường thực thi**: `Windows 11` | CPU `20` luồng | RAM `15.71 GiB` | `openjdk version "25.0.4.1" 2026-08-18 LTS`
- **Cấu hình công bằng**: JVM `-Xms512m -Xmx1024m` | Tổng ngân sách kết nối HikariCP cố định = `20` (Single-Pool `20` vs Dual-Pool `10 Primary + 10 Replica`) | Dataset `2000` sản phẩm, `32` khách hàng, `120` đơn hàng lịch sử
- **Ghi chú trung thực**: `Benchmark tier=FULL_SUSTAINED_LOAD. *-H2-SIMULATION models run in-process H2 MySQL-mode on the Windows host (fixed 20-connection budget) and must not be compared directly to MySQL disk durability. To isolate each architectural layer fairly on real MySQL 8.4, ARCH-1-MYSQL-DIRECT (direct API) vs ARCH-2-DOCKER-GATEWAY (Nginx) vs ARCH-3-DOCKER-BFF (1-call Next.js BFF) vs ARCH-4-MYSQL-INTEGRATED (MySQL 8.4 GTID Primary-Replica, Sidecar OFF) vs ARCH-5-MYSQL-INTEGRATED (Sidecar ON) all share the same 20-connection total HikariCP budget and identical dataset, with per-container Docker CPU/RAM sampled via `docker stats`.`

## 1. Bảng So sánh Hiệu năng Median Steady-State, Phân tán & Đúng đắn Dữ liệu

| Mô hình | Trạng thái | W1 Catalog Cached (Median RPS ± SD / P95 ms) | W2 Deep-Page Uncached (Median RPS ± SD / P95 ms) | W2 SQL (Primary / Replica) | W3 Admin Overview (Ops/s [HTTP RPS] / P95 ms) | W4 Mixed 85/15 (Median RPS ± SD / Orders 201) | Oversell / Duplicate |
|---|---|---:|---:|---:|---:|---:|---:|
| **ARCH-5-MYSQL-INTEGRATED** (Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar (Pool=10+10, Sidecar ON)) | `MEASURED_DOCKER_MYSQL_INTEGRATED` | 1128.74 ± 113.96 / 56.9 | 1116.35 ± 88.15 / 57.14 | 0 / 134012 | 404.22 / 57.98 | 1005.37 ± 34.61 / 8622 | 0 / 0 |

## 2. Chi phí Tài nguyên Container Docker (CPU Avg Docker % / RAM Peak MiB — `R04`)

> Quy ước: CPU mỗi container theo chuẩn Docker (`100% = 1 logical core`; có thể vượt `100%` khi dùng đa nhân). `Total Simultaneous RAM Peak` tính từ tổng bộ nhớ tại **cùng thời điểm mẫu**, không cộng các đỉnh rời rạc.

| Mô hình | Trạng thái đo | API (CPU / Peak RAM) | MySQL Primary | MySQL Replica | Gateway (Nginx) | Frontend / BFF | Sidecar | Tổng Hệ thống (CPU Avg / Simultaneous Peak RAM) |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| **ARCH-5-MYSQL-INTEGRATED** | `MEASURED` (`n=375`) | 127.36% / 496.7 MiB | 35.36% / 526.1 MiB | 89.51% / 574.7 MiB | 26.39% / 25.14 MiB | 28.25% / 235.0 MiB | 0.02% / 12.37 MiB | 306.89% (norm 15.34%) / **1760.89 MiB** |
