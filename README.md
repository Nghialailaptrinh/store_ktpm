# Store KTPM — Hệ Thống Thương Mại Điện Tử (Clean Architecture & Distributed Patterns)

> **Đồ án môn Kiến trúc phần mềm** (GVHD: ThS. Trần Mạnh Cường) · **CI**: `7/7 PASS` (`0` failed, `0` skipped)  
> **Quy mô**: `77` REST APIs + `4` BFF · `11` Flyway Migrations (`V1`–`V11`) · `24` Design Patterns thực thi + `Geode` (`DESIGN_ONLY`)

---

## 1. Hệ thống này là gì?

**Store KTPM** là hệ thống thương mại điện tử một cửa hàng (*Single-Store E-Commerce Platform*) được tiến hóa qua **3 pha kiến trúc**. Thay vì dừng ở ứng dụng CRUD hoặc tách Microservices quá sớm, dự án giữ **Modular Monolith tuân thủ Clean Architecture** ở lõi để bảo toàn giao dịch ACID (`0` oversell, `0` đặt/thu tiền trùng), đồng thời tách riêng các lớp biên, lưu trữ tệp lớn, xử lý bất đồng bộ và gọi đối tác ngoài.

- **Thứ tự ưu tiên kỹ thuật**: `Correctness → Consistency → Security → Reliability → Maintainability → Performance`.
- **Phân tầng mã nguồn (`vn.edu.sales.*`, cưỡng chế bằng `6/6` luật ArchUnit)**: `domain` *(thuần Java, `0` phụ thuộc framework)* ← `application` *(use cases & outbound ports)* ← `infrastructure` *(adapters JDBC/S3/RabbitMQ/ACL/Security)* và `api` *(`17` Controllers)*; `config` là nơi duy nhất nối dây DI.

| Lớp | Công nghệ chính |
|---|---|
| **Backend** | Java 21, Spring Boot 3.5, Spring Security + JWT, JPA/JDBC, Flyway (`V1`–`V11`), Spring AMQP, Resilience4j 2.2, ArchUnit |
| **Frontend & BFF** | Next.js 16, React 19, TypeScript 5.9, Playwright E2E |
| **Dữ liệu, MQ & S3** | MySQL 8.4 (Primary–Replica GTID), H2 (local dev/unit test), RabbitMQ 4.0, S3 Object Storage (`pgsty/silo`) |
| **Biên & Vận hành** | Nginx `1.27` (Gatekeeper, Gateway, LB, Ambassador), Python 3.12 (Sidecar, WAF, Provider Simulator, Benchmarks), Docker Compose |

---

## 2. Các đối tượng trong hệ thống

### 2.1. Tác nhân & Hệ thống liên kết
- **Khách hàng (`Customer`)**: Đăng ký/đăng nhập, quản lý hồ sơ & avatar, duyệt/tìm kiếm sản phẩm, thao tác giỏ hàng, đặt hàng chống trùng, báo giá vận chuyển, thanh toán & đối soát giao dịch, hủy đơn hoàn kho, nhận thông báo.
- **Quản trị viên (`Admin`)**: Quản lý sản phẩm & thư viện ảnh, điều chỉnh & xem lịch sử kho phân trang, xử lý đơn hàng, nhập đơn từ hệ thống cũ (`LEG-*`), Import CSV / Xuất báo cáo nền, xem Dashboard thống kê (SQL & CQRS), giám sát Outbox/DLQ và trạng thái chịu lỗi.
- **4 Đối tác bên ngoài** *(cô lập qua ACL + Nginx Outbound Ambassador, chạy bằng `provider-simulator`)*: Cổng thanh toán (`Payment`), Hãng vận chuyển (`Shipping`), Dịch vụ gửi Email *(trần `20 req/s`)* và Hệ thống đơn hàng cũ (`Legacy LEG-*`).

### 2.2. Thực thể dữ liệu chính (`11` Flyway Migrations `V1`–`V11`)
- **Lõi bán hàng (`V1`–`V4`)**: `users`, `products`, `cart_items`, `orders`, `order_items`, `inventory_movements`, `order_idempotency` (+ bộ composite indexes `V4`).
- **Media (`V5`)**: `upload_sessions`, `product_images`, `user_avatars`.
- **Bất đồng bộ & Tác vụ nền (`V6`, `V7`, `V11`)**: `outbox_events`, `processed_events`, `notifications`, `activity_audit_logs`, `background_jobs` *(kèm `claim_token`, `lease_expires_at`, `last_heartbeat_at`)*, `import_job_row_errors`.
- **Tích hợp ngoài & CQRS (`V8`, `V9`, `V10`)**: `payments`, `shipments`, `shipment_requests`, cùng các bảng đọc thống kê `daily_sales_summary`, `product_sales_summary`, `order_status_summary`.

![Sơ đồ ER nền tảng](images/ER.png)

---

## 3. Danh sách API (`77` REST Operations + `4` BFF Routes)

Đặc tả OpenAPI đầy đủ được đồng bộ tự động tại [`docs/openapi.json`](docs/openapi.json).

| Phân hệ | SL | Các nhóm endpoint chính |
|---|---:|---|
| **Xác thực & Tài khoản** | `12` | `POST /api/auth/{register,login}` · `GET /api/users/me` · `POST /api/users/me/password` · `GET/DELETE /api/users/me/avatar` · `POST /api/users/me/avatar/{upload-intents,{imageId}/complete}` · `GET/PATCH/POST /api/users/me/notifications*` |
| **Sản phẩm, Ảnh & Kho** | `17` | `GET/POST/PUT/DELETE /api/products*` · `GET /api/products/search` · `PATCH /api/products/{id}/stock` · `GET /api/admin/products{,/low-stock}` · `GET/POST/PATCH/DELETE /api/products/{productId}/images*` *(+ bản `/admin`)* · `GET /api/admin/products/{productId}/inventory` · `POST .../inventory/adjustments` |
| **Giỏ hàng & Đặt hàng** | `11` | `GET/DELETE /api/cart` · `PUT/DELETE /api/cart/items/{productId}` · `POST /api/cart/items/{productId}/increment` · `POST /api/cart/checkout` · `POST /api/orders` · `GET /api/orders/me{,/search}` · `GET /api/orders/{id}` · `PATCH /api/orders/{id}/cancel` |
| **Thanh toán, Vận chuyển & Đơn cũ** | `12` | `POST /api/orders/shipping-quotes` · `GET /api/orders/{id}/fulfillment` · `POST /api/orders/{id}/{payments,payments/reconcile,shipment,shipment/reconcile}` *(+ bản `/api/admin/integrations/orders/{id}/*`)* · `POST /api/admin/integrations/legacy-orders/{legacyCode}/import` |
| **Quản trị Đơn & Dashboard** | `8` | `GET /api/admin/orders{,/search,/{id}}` · `PATCH /api/admin/orders/{id}/status` · `GET /api/admin/dashboard/{summary,projection-summary,analytics-live}` · `POST /api/admin/dashboard/projections/rebuild` |
| **Jobs, CSV, DLQ & Hệ thống** | `17` | `POST/GET /api/admin/import-jobs*` *(upload-intents, tạo job, trạng thái, `/errors`)* · `POST /api/admin/{report-jobs,priority-jobs}` · `GET/POST /api/admin/jobs*` *(list, detail, `/cancel`, `/queue-telemetry`)* · `GET/POST /api/admin/messaging/{status,dlq/{name},dlq/{name}/redrive}` · `GET /api/admin/integrations/resilience` · `GET /api/health` · `GET /api/internal/{health/live,health/ready,telemetry}` |
| **Next.js BFF Routes** | `4` | `GET /bff/customer/storefront` · `GET /bff/customer/order-detail` · `GET /bff/admin/overview` · `GET /bff/admin/operations-overview` *(gom dữ liệu song song qua mạng nội bộ, có timeout, không chứa business rules)* |

---

## 4. Pha 1 — Kiến trúc ban đầu và các hạn chế

**Pha 1 đã làm gì:** Xây dựng trọn vẹn luồng nghiệp vụ thương mại điện tử cơ bản (xác thực JWT, sản phẩm, giỏ hàng, đặt/hủy đơn, quản trị kho/đơn) với kiến trúc 3 tầng đơn giản: Next.js (`:3000`) gọi thẳng Spring Boot (`:18080`) dùng chung 1 MySQL duy nhất (`V1`–`V3`).

![Kiến trúc ban đầu Pha 1](docs/presentation/diagrams/D02_baseline_ab.png)

**6 hạn chế của Pha 1 khi chịu tải đồng thời & lỗi thực tế:**
1. **Oversell & Deadlock tồn kho**: Trừ kho không khóa dòng theo thứ tự `productId` tăng dần → dễ bán âm kho hoặc deadlock InnoDB khi nhiều khách mua cùng lúc.
2. **Đặt đơn trùng & lệch giỏ**: Bấm lặp, mạng lag retry hoặc sửa giỏ song song checkout tạo ra đơn hàng trùng khi thiếu khóa theo khách hàng và `Idempotency-Key`.
3. **Truy vấn N+1, thiếu Index & không có Cache**: Xem lịch sử đơn kéo theo N+1 truy vấn `order_items`; thiếu composite index gây filesort; mọi lượt đọc danh mục đánh thẳng xuống 1 pool MySQL.
4. **Cộng doanh thu `O(N)` ở Client**: Admin Dashboard gọi lặp nhiều trang đơn `COMPLETED` rồi cộng tiền bằng JavaScript trên trình duyệt.
5. **Nghẽn luồng mua hàng bởi tệp lớn & tác vụ nặng**: Tải ảnh nhiều MB hoặc nhập CSV hàng chục nghìn dòng đi xuyên qua Spring Boot và chèn từng dòng làm nghẽn băng thông & thread pool.
6. **Lộ biên & phụ thuộc đối tác ngoài**: Trình duyệt gọi thẳng cổng backend không có Gatekeeper chặn endpoint nội bộ; gọi đồng bộ Payment/Shipping/Email không có cô lập lỗi làm treo cả cửa hàng hoặc dễ thu tiền 2 lần khi timeout.

---

## 5. Cải tiến Giai đoạn 1 (Pha 2) — Nhất quán, Bảo mật biên & Phân tải đọc

Pha 2 nâng cấp trực tiếp lên nền tảng Pha 1 (mốc đóng băng `Candidate C: f0ee1065`) với 4 nhóm cải tiến lớn:

![Kiến trúc sau Pha 2](docs/presentation/diagrams/D03_phase2_architecture.png)

- **Chống Oversell, Deadlock & Đặt trùng**:
  - Thêm `CustomerCommandLock` (khóa dòng `users.id`) tuần tự hóa mọi thao tác giỏ hàng & checkout của cùng 1 khách hàng.
  - Thêm bảng `order_idempotency` kiểm tra dấu vân tay `SHA-256` payload (lặp khóa + cùng payload → trả đơn cũ; đổi payload → `HTTP 409`).
  - Khóa tồn kho bằng **Pessimistic Lock** (`SELECT ... FOR UPDATE ORDER BY productId ASC`) đảm bảo `0` oversell, `0` deadlock và ghi sổ cái `inventory_movements` nguyên tử.
- **Tối ưu truy vấn SQL & Cache-Aside**:
  - Bổ sung Flyway `V4` composite indexes (`idx_orders_user_created_id`, `idx_orders_status_created_id`, `idx_inventory_product_time`), tải lô `WHERE order_id IN (...)` khử N+1, và chuyển Admin Dashboard sang 1 truy vấn SQL `COUNT/SUM` `O(1)`.
  - Thêm `InMemoryProductCache` (Cache-Aside kèm **Single-Flight** khóa theo key chống stampede, chỉ xóa cache ở `afterCommit` để rollback không làm bẩn cache).
- **Lớp biên bảo mật & BFF**:
  - Đặt **Nginx Gatekeeper / API Gateway (`:8080`)** làm điểm vào công khai duy nhất: chặn `/h2-console`, `/actuator`, `/api/internal/*` (`403 JSON`), giới hạn body (`413`), rate-limit `/api/auth` (`429`); cô lập MySQL trong mạng kín `db_net (internal: true)`.
  - Bổ sung **Next.js BFF** tổng hợp dữ liệu song song cho giao diện Khách hàng và Quản trị.
- **Phân tải đọc & Giám sát độc lập**:
  - Triển khai cụm **MySQL 8.4 Primary–Replica GTID** với `ReadWriteRoutingDataSource` tách chặt **`STRONG` (Primary)** cho ghi/auth/giỏ/đơn và **`EVENTUAL` (Replica)** cho duyệt danh mục, kèm `ReplicaHealthMonitor` (kiểm tra 5 điều kiện, tự **fail-safe về Primary** khi Replica lỗi/lag).
  - Bổ sung **Observability Sidecar** (`telemetry_collector.py`) thu thập chỉ số pool/SQL/cache qua loopback ra log JSONL xoay vòng mà không ảnh hưởng giao dịch.

---

## 6. Cải tiến Giai đoạn 2 (Pha 3) — Bất đồng bộ, Chịu lỗi & Mở rộng ngang

Pha 3 mở rộng toàn diện thành kiến trúc cuối cùng (chi tiết xem [`docs/phase3/architecture.md`](docs/phase3/architecture.md)) với 4 nhóm cải tiến lớn:

![Kiến trúc cuối cùng sau Pha 3](docs/presentation/diagrams/D04_phase3_logical.png)

- **Tách tệp nhị phân (`Valet Key` & `Claim Check`, `V5`)**:
  - Trình duyệt xin URL ký AWS SigV4 (TTL `300s`) rồi `PUT` trực tiếp ảnh sản phẩm, avatar và tệp CSV lên **S3 (`pgsty/silo :19000`)** không đi qua Spring Boot; Backend chỉ xác minh kích thước & 32-byte magic bytes trước khi công bố.
  - Message gửi qua RabbitMQ chỉ mang khóa S3 + SHA-256 (`< 300 bytes`).
- **Xử lý bất đồng bộ & Tác vụ nền (`Transactional Outbox`, `Pub/Sub`, `Priority Queue`, `Competing Consumers`, `Pipes & Filters`, `V6`/`V7`/`V11`)**:
  - Ghi `Order`/`BackgroundJob` cùng bản ghi `outbox_events` trong **1 MySQL TX** (xóa lỗi dual-write); `ConfirmedPublisher` (`FOR UPDATE SKIP LOCKED`, mandatory + confirms) tự phát bù đủ 100% khi RabbitMQ tạm dừng rồi sống lại; consumer chống trùng qua `processed_events`.
  - Tách 3 hàng đợi ưu tiên `high/normal/low` và chạy nhiều container `job-worker` cạnh tranh bằng giao thức **khóa thuê bao `claim_token` + lease 30s + heartbeat + Sweeper (`V11`)** chống chạy trùng khi worker crash.
  - Nhập CSV 10.000 dòng qua **Pipeline 5 trạm** (*Stream → Parse → Validate → Dedup → Batch Insert lô 100 dòng + JDBC Savepoint*), báo lỗi chi tiết từng dòng.
- **Cô lập đối tác ngoài & Chịu lỗi (`ACL`, `Outbound Ambassador`, `Resilience4j`, `Throttling`, `WAF`, `V8`/`V10`)**:
  - **Không bao giờ giữ DB Transaction khi gọi mạng**: commit `PENDING` rồi nhả kết nối HikariCP trước khi gọi 4 đối tác qua **4 ACL Adapters** và **Nginx Outbound Ambassador (`:8095`)** giữ 100% `X-Provider-Api-Key` (`0` secret ở JVM, keepalive, tắt proxy retry).
  - Bảo vệ bằng **Circuit Breaker**, **Semaphore Bulkhead**, **Smooth Micro-Cycle Email Rate Limiter** (trần `18/N req/s` dưới mức `20 req/s` của provider), **Load-Aware Hysteresis Throttling** và tùy chọn **Layer-7 OWASP WAF**.
  - Thanh toán gặp read timeout sau khi gửi lệnh → chuyển trạng thái **`UNKNOWN`**, khóa auto-retry mù và chỉ đồng bộ qua API đối soát theo đúng `idempotency_key` gốc.
- **Mở rộng ngang & Tối ưu phân tích (`Stateless Load Balancing`, `CQRS V9`, `Geode`)**:
  - Chạy `1..3` Spring Boot APIs phi trạng thái sau Nginx LB + đồng bộ xóa cache sản phẩm qua RabbitMQ (`~202 ms`).
  - Tách bảng **CQRS Read Model (`V9`)** cập nhật bất đồng bộ cho Admin Dashboard lớn kèm API đối soát tái lập nguyên tử (`rebuild`), cùng thiết kế đa vùng **Geode** ở mức `DESIGN_ONLY`.

**4 giới hạn trung thực của hệ thống:**
1. Cụm MySQL Primary–Replica GTID phục vụ **phân tải đọc & fail-safe đọc**, chưa có automatic write failover khi Primary chết (từ chối ghi an toàn fail-closed, `super_read_only=ON`).
2. Mở rộng ngang 3 APIs được đo đa container trên **1 máy chủ vật lý**; kiến trúc đa vùng **Geode** dừng ở mức thiết kế (`DESIGN_ONLY`).
3. Outbox + RabbitMQ bảo đảm **`at-least-once + idempotent consumer`** (không tuyên bố broker exactly-once thuần).
4. 4 đối tác ngoài chạy qua `provider-simulator` có lưu state; kiểm tra 32-byte magic bytes không thay thế re-encode ảnh chống polyglot.

---

## 7. Kết quả so sánh & Kiểm thử

### 7.1. Đối chứng Pha 1 (Before `01c069b1`) vs Pha 2 (After `f0ee1065`) trên Kaggle CPU
Môi trường cố định: Kaggle CPU (`4` vCPUs, `31.35 GiB` RAM, MySQL `8.0.46`, JDK `21`, `Pool=20`, `2.000` sản phẩm, `30` users, warm-up `30s`, đo `3×60s` lấy trung vị — **`66/66` lượt `all_invariants_passed = True`, `0%` lỗi hệ thống**; chi tiết xem [`AB_COMPARISON_REPORT.md`](performance/results/kaggle_phase2/AB_COMPARISON_REPORT.md)).

| Kịch bản | Mô tả | Before RPS / P95 | After RPS / P95 | Thay đổi nổi bật |
|---|---|---:|---:|---|
| **`K01`** | Catalog (page 0) | `221.25` / `8.0 ms` | **`226.97` / `4.0 ms`** | **P95 `-50.0%`**, JVM CPU `6.37% → 2.98%`, Cache Hit `99.99%` |
| **`K02`** | Tìm kiếm sản phẩm | `212.03` / `22.0 ms` | **`227.07` / `4.0 ms`** | RPS **`+7.1%`**, **P95 `-81.8%`**, **P99 `-83.3%`**, Cache `99.93%` |
| **`K04`** | Phân trang sâu (page 50) | `218.80` / `11.0 ms` | `218.82` / `11.0 ms` | Giữ nguyên (dùng `LIMIT/OFFSET` để giữ contract nhảy trang) |
| **`K05`** | Lịch sử đơn hàng | `220.77` / `9.0 ms` | **`223.62` / `6.0 ms`** | **P95 `-33.3%`**, JVM CPU `12.77% → 7.51%` (khử N+1 + Index `V4`) |
| **`K06`** | Checkout đồng thời | `186.42` / `44.0 ms` | `187.53` / `42.0 ms` | `0` oversell, `0` lỗi |
| **`K07`** | Hotspot (`stock=50`) | `219.83` (`0.83` Biz/s) | `219.55` (`0.83` Biz/s) | Tách rõ `201` (`50` đơn/60s) với `409` hết hàng, `0` âm kho |
| **`K08`** | Idempotency replay | `220.33` / `9.0 ms` | `220.90` / `9.0 ms` | `0` đơn trùng, `0` trừ kho lần 2 |
| **`K09`** | Hỗn hợp Đọc/Ghi (80/20) | `214.05` / `29.0 ms` | **`221.28` / `17.0 ms`** | RPS **`+3.4%`**, **P95 `-41.4%`**, JVM CPU `13.94% → 6.08%` |
| **`K10`** | Cold → Warm Cache | `221.88` / `8.0 ms` | **`227.03` / `4.0 ms`** | Warm giảm P95 `7 → 4 ms`, CPU `8.16% → 2.98%`, Hit `99.92%` |

![So sánh độ trễ P95 và P99 Before vs After trên Kaggle CPU](performance/results/kaggle_phase2/charts/02_kaggle_latency_p95_p99.png)
*Đánh đổi đo được: Cache-Aside tăng Peak RAM JVM `~90–120 MiB` (`775 → 864 MiB` ở `K01`), đổi lại giảm `>50%` CPU đọc và giảm mạnh P95/P99.*

### 7.2. So sánh 3 cơ chế khóa tồn kho (`54` lượt MySQL 8.4)
| Kịch bản | Pessimistic (`FOR UPDATE` sorted) | Atomic SQL | Optimistic (`@Version`) |
|---|---:|---:|---:|
| **`low` / `medium`** | `1,129.9` / `952.6 ops/s` (`P95 9.6 / 14.1 ms`) | `1,292.5` / `1,031.1 ops/s` | `961.3` / `790.5 ops/s` (`238` conflicts) |
| **`high` (1 SKU nóng)** | **`230.7 ops/s`** (`P95 42.8 ms`, **`0` lỗi**) | `252.5 ops/s` *(thiếu sổ cái)* | `155.3 ops/s` (**`1,737` conflicts, `135` hủy**) |
| **`multi` (nhiều SKU)** | **`283.7 ops/s`** (`P95 63.4 ms`, **`0` deadlock**) | `300.8 ops/s` *(thiếu sổ cái)* | `209.8 ops/s` (`P95 113.5 ms`, **`1,214` conflicts**) |

*Lý do chọn Pessimistic*: `0` oversell, `0` deadlock, không bão retry và khóa đọc chính xác `stock_before/after` ghi sổ cái `inventory_movements`.

### 7.3. Cụm Primary–Replica (`ARCH-4/5`) & Thực nghiệm Pha 3 (`BM-P3-01`–`14`, `F12`)
Chi tiết toàn bộ bảng đo & tệp JSON xem tại [`docs/phase3/benchmark-results.md`](docs/phase3/benchmark-results.md).

| Hạng mục / Pattern | Trước (Baseline A) | Sau cải tiến (Biến thể B) | Tác động & Đánh đổi |
|---|---|---|---|
| **Primary–Replica (`ARCH-5`, 180s)** | Đọc/ghi chung 1 Primary | **`1,128.7 RPS`**, **`134,012`** SQL đọc trên Replica | `0` oversell; Sidecar chỉ tốn `0.02%` CPU / `12.4 MiB`; tốn thêm RAM Replica (`~575 MiB`). |
| **Valet Key S3 (`BM-P3-01`)** | `25.37 MiB` qua API | **`1.81 MiB`** qua API (**`-92.9%`**) | Bảo vệ băng thông API; file nhỏ 256 KB thêm 1 round-trip (`53.7` vs `76.6 up/s`). |
| **Outbox + Pub/Sub (`BM-P3-02`)** | `73.67 RPS` Checkout | **`95.56 RPS` (`+29.7%`)**, `0` mất tin | Thêm 1 `INSERT` outbox; trễ hội tụ thông báo `~200–550 ms`. |
| **Load Leveling & Workers (`03`–`05`)** | API P95 `184.4 ms` · 1 worker `6.5 jobs/s` | API P95 **`41.5 ms` (`-77.5%`)** · 4 workers **`19.6 jobs/s` (`3.00x`)** | Priority Queue giảm **`-60.4%`** chờ việc `HIGH` (`0%` starvation); `F12` đạt **`0`** chạy trùng. |
| **CSV Pipeline 10k dòng (`BM-P3-06`)** | `85.39 s` · `93,310` SQL | **`3.22 s` (`26.5x`)** · **`1,515` SQL (`-98.4%`)** | Message Claim Check `< 300 B`; hỗ trợ báo lỗi từng dòng. |
| **CB + Bulkhead + Email + Throttle (`07`–`11`)** | R1 bão `84` gọi · Core `89.4 RPS` · `28` lỗi `429` | R3 **`4` gọi (`-95.2%`)** · Core **`149.8 RPS` (`+67.7%`)** · **`0` lỗi `429`** | Hysteresis Throttling giảm **`-61.7%`** P50 lõi; Ambassador tăng `+10.5%` RPS (`0` secret ở JVM). |
| **Stateless LB 3 APIs (`BM-P3-12`)** | Nhóm A (cố định 3 CPU): `112.4 → 76.9`<br>Nhóm B (1 node): `50.7 RPS` | Nhóm B (3 nodes, +1.5 CPU/node): **`107.6 RPS` (`2.12x`, P50 `-81.7%`)** | Chia chung CPU trên 1 máy giảm RPS (Nhóm A); cấp tài nguyên theo node scale `2.12x`, sync cache `~202 ms`. |
| **CQRS Dashboard (`BM-P3-13`)** | `46.35 RPS` · `90,057` dòng InnoDB | **`703.82 RPS` (`15.18x`)** · **`30` dòng (`-99.97%`)** | P50 `324 → 18.4 ms`, khớp `100%` doanh thu, rebuild `545 ms`. |
| **Layer-7 OWASP WAF (`BM-P3-14`)** | P50 `15.41 ms` | P50 **`16.20 ms` (`+0.79 ms`)**, chặn **`7/7`** | `0/450` false positive tiếng Việt & luồng mua hàng. |

### 7.4. Kiểm thử tự động (`GitHub Actions CI 7/7 PASS`)
Tổng hợp không cộng trùng trên hạ tầng thật (MySQL 8.4, RabbitMQ 4, Silo S3, Nginx): **`163`** Java Unit & ArchUnit (`6/6`) + **`90`** Java Integration (`11/11` suites) + **`79`** Python Infra/OpenAPI/Perf + **`7`** Frontend Node + **`1`** kịch bản 2-Instance Concurrent Payment + **`4`** Playwright E2E — **`0` failed, `0` skipped**.

---

## 8. Hướng dẫn chạy

**Yêu cầu:** Docker Desktop (Compose v2) và Python 3.11+ *(hoặc JDK 21 + Node 22 nếu chạy local không Docker)*.

### 8.1. Chạy nhanh qua Docker Compose (Khuyến nghị)
```powershell
# 1. Sinh tệp .env cục bộ tự động (không ghi đè nếu đã có, không commit lên Git)
python scripts/init_local_env.py

# 2. Khởi chạy cụm chuẩn (MySQL 8.4 + Spring Boot API + Next.js Frontend + Nginx Gatekeeper :8080)
docker compose -f compose.yaml up --build -d --wait --wait-timeout 300

# 3. (Tùy chọn) Nạp dữ liệu mẫu: 3 khách hàng, 25 sản phẩm (5 danh mục), 10 đơn hàng
python scripts/prepare_demo_dataset.py seed --gateway-url http://localhost:8080
```
- **Truy cập:** Khách hàng tại `http://localhost:8080` · Quản trị tại `http://localhost:8080/admin` *(tài khoản Admin lấy từ `BOOTSTRAP_ADMIN_EMAIL` / `BOOTSTRAP_ADMIN_PASSWORD` trong `.env`; tài khoản khách mẫu lưu tại `.env.demo.local`)*.
- **Dừng cụm:** `docker compose -f compose.yaml down`

### 8.2. Chạy các profile kiến trúc nâng cao
```powershell
# Cụm MySQL Primary–Replica GTID + Telemetry Sidecar
docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300

# Full Stack Pha 3 (thêm S3 :19000 + RabbitMQ 4 + 2 Job Workers + Ambassador + Provider Simulator)
# (Ghép thêm -f compose.waf.yaml nếu muốn bật Layer-7 OWASP WAF)
docker compose -f compose.yaml -f compose.storage.yaml -f compose.async.yaml -f compose.workers.yaml -f compose.integration.yaml up --build -d --scale job-worker=2 --wait --wait-timeout 300

# Mở rộng ngang 3 API Instances + Per-Instance Sidecars
$env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
docker compose -f compose.yaml -f compose.async.yaml -f compose.scale.yaml up --build -d --wait --wait-timeout 300
```

### 8.3. Chạy Local không dùng Docker (H2 `:18080` + Next.js `:3000`) & Kiểm thử
```powershell
# Terminal 1 — Backend H2 (tự tạo admin@example.com / Admin@123)
.\mvnw.cmd spring-boot:run

# Terminal 2 — Frontend Dev
Set-Location frontend
if (-not (Test-Path .env.local)) { Copy-Item .env.example .env.local }
npm ci; npm run dev

# Chạy bộ kiểm thử cốt lõi
.\mvnw.cmd -B verify
python -m unittest discover -s scripts -p "test_*.py"
```
