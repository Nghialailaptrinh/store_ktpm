# BÁO CÁO TỔNG HỢP ĐÁNH GIÁ HIỆU NĂNG, SO SÁNH & ĐÁNH ĐỔI (`Store KTPM`)

- **Vai trò thực hiện**: Thành viên 2 — Đo lường, So sánh, Đánh giá & Trực quan hóa
- **Ngày tổng hợp**: `2026-12-14`
- **Nguyên tắc trung thực**: Mọi số liệu báo cáo là **trung vị (`median`)** của tối thiểu `n=3` lần lặp sau giai đoạn warm-up; các giá trị telemetry chưa có ở `Baseline B` được giữ nguyên là `NOT_AVAILABLE` (`null`), **không** quy đổi thành `0`; mọi bài đo đều đối chiếu bất biến toàn vẹn dữ liệu (`invariants`).

---

## 1. Danh mục Nguồn Dữ liệu & Truy vết Commit SHA

| Nhóm thực nghiệm | Môi trường phần cứng | Commit SHA nguồn | Tệp bằng chứng | Trạng thái |
|---|---|---|---|---|
| **1. Kaggle CPU Before/After Pha 2 (`K01`–`K10`)** | Kaggle CPU VM (`4` vCPUs, `31.35 GiB` RAM, MySQL `8.0.46`, JDK `21.0.13.1`, Pool=`20`, `2.000` SP, `30u`, `30s` warm-up + `3×60s`) | Before: `01c069b13fcbe9352041571d82d69dc78b6e47a6`<br>After: `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` | [`ab_comparison_raw.json`](ab_comparison_raw.json)<br>[`AB_COMPARISON_REPORT.md`](AB_COMPARISON_REPORT.md) | `OFFICIAL_KAGGLE_PHASE2_AB` (`SHA-256 LF: 2e264b6e04172db4afc8c8e41b40f8bc0dadb4a923730806c14daa740532d8c3`) |
| **2. So sánh 3 cơ chế khóa tồn kho (`54` lượt)** | Docker MySQL `8.4.13` (`REPEATABLE READ`), `8` clients × `192` ops × `3` reps | `db17a42e8b819dfcef27bf4785c1469b8410da10` | [`locking-db17a42.json`](../release/locking-db17a42.json) | `EXISTING_VALID_EVIDENCE` |
| **3. So sánh kiến trúc `ARCH-0` → `ARCH-5`** | Local Docker (`Win11`, `20` vCPUs, `15.71 GiB` RAM, MySQL `8.4` GTID Primary–Replica + Nginx + Next.js BFF + Sidecar, Pool=`20`) | `a4a55fe57629aadd232ed3da87e8acd420d49cca` | [`ARCH_COMPARISON.md`](../arch_models/ARCH_COMPARISON.md)<br>[`ARCH_SUSTAINED_FULL.md`](../arch_models/ARCH_SUSTAINED_FULL.md) | `EXISTING_VALID_EVIDENCE` |
| **4. Design Patterns Pha 3 (`BM-P3-01`..`14`) & Postfix `F12`** | Local Docker (`MySQL 8.4` + `RabbitMQ 4` + `Silo S3` + `Nginx` + `3` JVM processes `Pool=12+4+4`) | `BM-P3-01..14`: archive `0e561fe1704da9d38170f2e40a6c502664410c94`<br>`F12`: `a6b370eede934235d82b42ae2f5a8303a40e7909` | [`benchmark-results.md`](../../../docs/phase3/benchmark-results.md)<br>[`POSTFIX_REGRESSION_REPORT.md`](../release/POSTFIX_REGRESSION_REPORT.md) | `EXISTING_VALID_EVIDENCE` (`F12` + `BM-P3-*`) |

---

## 2. Phân tích Chi tiết 4 Nhóm Thực nghiệm (Khung 8 Câu hỏi Kỹ thuật)

### 2.1. Thực nghiệm 1 — Đối chứng Before vs After Pha 2 trên Kaggle CPU (`K01`–`K10`)
- **Đo gì & Tại sao đo**: Cô lập tác động thuần túy của các tối ưu Pha 2 (composite index `V4`, khử N+1 đơn hàng qua `JdbcOrderReadStore`, `CaffeineProductCache`, tinh chỉnh HikariCP/Tomcat) trên **1 cấu hình phần cứng cố định** là Kaggle CPU (`4` vCPUs, MySQL `8.0.46`, `Pool=20`), tách khỏi các tính năng mới của Pha 3.
- **Công bằng môi trường**: Cùng máy ảo Kaggle CPU, `DROP/CREATE` sạch schema `single_store_team` giữa 2 mốc, cùng `2.000` sản phẩm, cùng `30` users và `3×60s` đo sau `30s` warm-up.
- **Thay đổi đo được & Nguyên nhân**:
  - **Nhóm đọc được Cache (`K01`, `K02`, `K03`, `K10_WARM`)**:
    - `K02` (Tìm kiếm sản phẩm): HTTP RPS tăng **`+7.1%`** (`212.03 → 227.07`), **P95 giảm `-81.8%`** (`22.00 ms → 4.00 ms`), **P99 giảm `-83.3%`** (`30.00 ms → 5.00 ms`), JVM CPU giảm hơn một nửa (`6.09% → 2.71%`), Cache Hit `99.93%`.
    - `K01` (Danh sách sản phẩm): **P95 giảm `-50.0%`** (`8.00 ms → 4.00 ms`), JVM CPU `6.37% → 2.98%`, Cache Hit `99.99%`.
    - `K10_WARM` vs `K10_COLD`: P95 giảm từ `7.00 ms → 4.00 ms`, JVM CPU giảm từ `8.16% → 2.98%`.
  - **Nhóm truy vấn DB (`K05`, `K09`)**:
    - `K05` (Lịch sử đơn hàng): **P95 giảm `-33.3%`** (`9.00 ms → 6.00 ms`), JVM CPU giảm từ `12.77% → 7.51%` nhờ khử N+1 (`attachItems` 2 câu SQL cố định) + index `V4`.
    - `K09` (Hỗn hợp 80/20): HTTP RPS tăng `+3.4%`, **P95 giảm `-41.4%`** (`29.00 ms → 17.00 ms`), JVM CPU giảm từ `13.94% → 6.08%`.
  - **Nhóm giữ nguyên có lý do (`K04`, `K07`, `K08`)**:
    - `K04` (Phân trang sâu `page=50`): `218.80 → 218.82 RPS`, `P95 = 11.00 ms` không đổi vì vẫn dùng `LIMIT/OFFSET` ở tầng sâu để giữ nguyên contract nhảy trang `Paged<T>`.
    - `K07` (Tranh mua tồn kho `50`): HTTP RPS ~`219.6`, nhưng **`Successful Business Ops/s = 0.83/s`** (đúng `50` đơn trong `60s`), phần còn lại là **`HTTP 409` từ chối hết hàng hợp lệ** (không phải lỗi hệ thống `5xx`).
- **Correctness & Đánh đổi**: `all_invariants_passed = True` trên toàn bộ `66` lượt chạy (`0` âm kho, `0` đơn trùng, `0` lỗi hệ thống). Đánh đổi: `CaffeineProductCache` làm **Peak RAM JVM tăng thêm ~`90–120 MiB`** (`775 → 864 MiB` ở `K01`, `775 → 988 MiB` ở `K10_WARM`) đổi lại giảm `>50%` CPU và giảm mạnh độ trễ đuôi.

### 2.2. Thực nghiệm 2 — So sánh 3 Cơ chế Khóa Tồn kho (`BM-P2-STOCK-LOCKING-54`)
- **Đo gì & Tại sao**: So sánh `Pessimistic (FOR UPDATE)` vs `Optimistic (@Version)` vs `Atomic SQL Update` dưới 6 mức tranh chấp (`low`, `medium`, `high`, `last`, `multi`, `mixed`).
- **Kết quả & Quyết định**:
  - Dưới tranh chấp cao (`high`), **Optimistic Locking** gây bão conflict/retry (có trường hợp cạn kiệt `12` lần thử lại), làm P99 tăng vọt.
  - **Atomic SQL** nhanh ở mức 1 cột nhưng không khóa dòng để đọc chính xác `stock_before` / `stock_after` trước khi ghi sổ cái `inventory_movements` trong giao dịch đa mặt hàng.
  - **Pessimistic Locking (`SELECT ... FOR UPDATE` theo `productId` tăng dần)** đạt **`0` deadlock, `0` timeout, `0` exhausted retries, `0` oversell** trên cả 54 lượt chạy → được chọn làm cơ chế chính thức.

### 2.3. Thực nghiệm 3 — So sánh Mô hình Triển khai `ARCH-0` → `ARCH-5`
- **Đo gì & Tại sao**: Đánh giá tác động của từng lớp hạ tầng (*Cache → Nginx Gateway → Next.js BFF → MySQL 8.4 GTID Primary–Replica → Sidecar*) trên cùng ngân sách `20` HikariCP connections (`20` single-pool vs `10+10` dual-pool).
- **Kết quả & Đánh đổi**:
  - `ARCH-2 (+Gateway)` và `ARCH-3 (+BFF)` giữ RPS cao (`~1,128–1,199 RPS` ở W1) đồng thời giảm CPU container API (`215.97% → 96.56%`) nhờ gộp gọi ở BFF và offload kết nối biên ở Nginx.
  - `ARCH-4` / `ARCH-5` (Primary–Replica `10+10`) chuyển **`100%` truy vấn đọc W2 (`5,908` / `6,424` SQL)** sang Replica, giảm CPU MySQL Primary từ `64.63% → 23.35%`, nhưng **Simultaneous Peak RAM tăng từ `1,061.79 MiB` (`ARCH-2`) lên `1,707.09 MiB` (`ARCH-5`)** và tách pool `10+10` làm giảm nhẹ W4 Mixed (`1,050 → 965 RPS`). Kết luận: mô hình đơn/gateway đủ cho tải vừa; Primary–Replica phù hợp khi tải đọc lớn cần bảo vệ Primary.

### 2.4. Thực nghiệm 4 — Design Patterns Pha 3 (`BM-P3-01`..`14`) & Postfix `F12`
- **Phân biệt 3 cặp chỉ số bắt buộc**:
  1. **`HTTP RPS` vs `Successful Business Ops/s`**: Ở `K07`, `219.55 HTTP RPS` gồm cả `HTTP 409` hết hàng hợp lệ, còn tốc độ bán thành công thực sự là `0.83 orders/s`.
  2. **`HTTP 202 Accepted Rate` vs `Job Completion Rate` (`PF-07`)**: API nhận vào Outbox đạt **`88.51 jobs/s`** (`P95 = 171.05 ms`), trong khi `2` Competing Workers hoàn tất thực tế đạt **`20.61 jobs/s`** (`Completion P50 = 212.06 ms`, xả hết burst 20 jobs trong `970.29 ms`).
  3. **`Duplicate Deliveries` vs `Observable Duplicate Executions`**: Tiêm `4` thông điệp trùng mỗi lượt vào RabbitMQ → **`0` thực thi trùng** nhờ khóa thuê bao `claim_token` + `lease_expires_at` (`F01`/`F02`).
- **Các cải tiến nổi bật**:
  - **Valet Key (`BM-P3-01`)**: Giảm **`-92.9%` băng thông mạng qua Spring Boot API** (`25.37 MiB → 1.81 MiB`).
  - **CSV 5-Stage Batch Pipeline (`BM-P3-06`)**: Tăng tốc **`26.5x`** (`117.11 → 3,108.48 rows/s`), giảm **`-98.4%` số câu SQL** (`93,310 → 1,515`).
  - **CQRS Read Model (`BM-P3-13`)**: Tăng tốc truy vấn Admin Dashboard **`15.18x`** (`46.35 → 703.82 RPS`), P50 giảm **`-94.3%`** (`324.07 ms → 18.38 ms`), giảm **`-99.97%`** số dòng InnoDB quét mỗi lượt (`90,057 → 30.0`).
  - **Reliability (`BM-P3-07/08/10/11`)**: Circuit Breaker + Bulkhead cắt **`-95.2%`** cuộc gọi tới đối tác lỗi (`84 → 4`); Outbound Rate Limiter đưa tỷ lệ gửi email thành công từ `41.67% → 100.0%` (`0` lỗi `429`); Hysteresis Throttling giảm P50 luồng lõi `-61.7%`.
  - **Horizontal Scaling (`BM-P3-12`)**: Nhóm A (cố định `3.0` CPU / `20` conns trên 1 máy) giảm từ `112.38 → 76.91 RPS` do chi phí đa JVM; Nhóm B (cấp thêm `+1.5` CPU & `+10` conns mỗi node) scale từ `50.67 → 107.63 RPS` (**`2.12x`**) và giảm P50 `-81.7%`.

---

## 3. Bảng Tổng hợp Lợi ích vs Chi phí Đánh đổi

| Giải pháp / Pattern | Lợi ích đo được | Chi phí / Đánh đổi chấp nhận |
| :--- | :--- | :--- |
| **Caffeine Cache-Aside** | `K02` P95 `-81.8%`, giảm `>50%` CPU đọc | JVM Peak RAM tăng `+90..120 MiB`; cần `afterCommit` + RabbitMQ invalidation đa node |
| **Pessimistic Lock + Idempotency** | `0` oversell, `0` deadlock, `0` đơn trùng | Tăng nhẹ độ trễ ghi & giảm RPS ghi dưới tranh chấp cực cao (`BM09`) |
| **MySQL Primary–Replica (`ARCH-4/5`)** | Chuyển `100%` đọc nặng W2 sang Replica | Simultaneous RAM tăng `+~645 MiB`; chia đôi pool (`10+10`) |
| **Valet Key S3** | Giảm `-92.9%` băng thông qua API | Thêm 1 round-trip xin/xác nhận presigned URL với file nhỏ |
| **Outbox + RabbitMQ + CQRS** | API đặt đơn `+29.7%` RPS; Dashboard `15.18x` | Eventual consistency (`~226–520 ms`) cho thông báo & read model; thêm RabbitMQ |
| **WAF (ModSecurity)** | Chặn `100%` (7/7) mẫu tấn công OWASP, `0` false positive | Cộng thêm `+0.79 ms` vào P50 |

---

## 4. Danh sách 8 Nhóm Biểu đồ Bàn giao (`charts/`)

Toàn bộ biểu đồ được sinh tự động từ [`charts/plot_benchmarks.py`](charts/plot_benchmarks.py) ở cả 2 định dạng `.png` và `.svg`:
1. `01_kaggle_throughput_before_after` — HTTP RPS & Successful Business Ops/s (`K01`–`K10`)
2. `02_kaggle_latency_p95_p99` — Độ trễ `P95` & `P99` Before/After trên Kaggle CPU
3. `03_kaggle_cpu_ram` — Tiêu thụ CPU JVM & Peak RAM Before/After trên Kaggle CPU
4. `04_stock_locking_comparison` — So sánh 3 cơ chế khóa tồn kho (`54` lượt MySQL 8.4)
5. `05_architecture_models_arch1_to_5` — Hiệu năng & Chi phí tài nguyên `ARCH-1`–`ARCH-5`
6. `06_worker_and_api_scaling` — Co giãn Worker (`BM-P3-04`) & API Instances (`BM-P3-12` Nhóm A vs B)
7. `07_reliability_patterns` — `BM-P3-07` (`R0..R3`), `BM-P3-08` Bulkhead, `BM-P3-10` Rate Limit, `BM-P3-11` Throttling
8. `08_cache_csv_pipeline_cqrs` — Cache (`K10`), CSV Pipeline (`26.5x`) & CQRS Read Model (`15.18x`)
