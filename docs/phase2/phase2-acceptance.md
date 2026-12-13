# Biên bản Nghiệm thu Độc lập Baseline Pha 2 — STORE_KTPM (F05 & F06)

Tài liệu này ghi nhận kết quả kiểm chứng độc lập cho **Baseline Pha 2 Candidate** tại đúng commit `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` (trước khi hợp nhất các thành phần Pha 3 như Object Storage, RabbitMQ, Payment/Shipping ACL, CQRS Projection), đồng thời đối chiếu đầy đủ **16 yêu cầu gốc** trong [`docs/cong_viec_can_lam.md`](../cong_viec_can_lam.md).

---

## 1. Mốc Commit Tham chiếu Pha 2

| Vai trò | Commit SHA (40 ký tự) | Mô tả |
|---|---|---|
| **Baseline A (Lịch sử đầu Pha 2)** | `c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8` | Kiến trúc tích hợp ban đầu trước tối ưu truy vấn và hardening. |
| **Baseline B (Before — Đối chứng Kaggle)** | `01c069b13fcbe9352041571d82d69dc78b6e47a6` | Mốc trước tối ưu chỉ mục (`V1..V3`), chưa có cache sản phẩm và hardening khóa đồng bộ giỏ hàng. |
| **Phase 2 Candidate C (After — Baseline đóng băng)** | `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` | Mốc hoàn chỉnh kiến trúc Pha 2 (`V1..V4`), Gatekeeper/Gateway Nginx, Customer/Admin BFF, Cache-Aside, MySQL Primary–Replica GTID, Read/Write Splitting, Sidecar Telemetry, Idempotency & Pessimistic Locking. |

---

## 2. Kết quả Kiểm chứng Độc lập tại `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`

Mốc `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` được checkout độc lập bằng `git worktree add --detach` (không sửa lịch sử Git, không can thiệp working tree nhánh Pha 3) và chạy kiểm thử trực tiếp với container **MySQL 8.4.8** thật:

### 2.1. Backend, Kiến trúc, Cache, Routing & MySQL Concurrency
- Lệnh thực thi: `.\mvnw.cmd -o verify "-Dmysql.it.enabled=true"` kèm biến môi trường kết nối MySQL 8.4 thật.
- Kết quả: **`191/191 PASS`** (`152` Surefire `*Test` + `39` Failsafe `*IT`, `0` failed, `0` errors, `0` skipped).
  - Concurrency trên MySQL 8.4 thật: `MySqlCheckoutConcurrencyIT` (`2/2` — 100 khách tranh 10 sản phẩm, 2 khách tranh sản phẩm tồn kho 1, 25 khách đủ tồn, idempotency replay), `MySqlConcurrencyIT` (`5/5` — checkout đồng thời với `put`/`remove`/`clear` giỏ hàng, hủy đơn đồng thời không hoàn kho 2 lần, rollback khi lỗi giữa giao dịch).
  - Read/Write Splitting & Replica Health: `ReadWriteRoutingDataSourceIT` và `ReplicaHealthMonitorTest` xác nhận eventual-consistency reads sang Replica khi healthy và tự động fallback về Primary khi Replica dừng IO/SQL thread, lag vượt ngưỡng hoặc mất kết nối.
  - Cache-Aside: `ProductCacheTest` xác nhận cold/warm cache, single-flight/concurrent loader chống stampede và post-commit invalidation (rollback không làm bẩn cache).
  - Clean Architecture: `ArchitectureTest` xác nhận ranh giới `domain` -> `application` -> `infrastructure`/`api`.

### 2.2. Gateway, BFF, Primary–Replica Scripts & OpenAPI Contract
- Lệnh thực thi:
  - `python -m unittest discover -s scripts -p "test_*.py"` -> **`51/51 PASS`** (kiểm chứng `gatekeeper.conf` trả JSON cho 403/413/429/502/504, chặn `/h2-console`/`/actuator`/`/api/internal/telemetry`, giữ `Authorization`/`Idempotency-Key`/`X-Correlation-Id`, kiểm chứng `init-primary.sh`, `init-replica.sh`, `provision-cluster.sh` GTID và OpenAPI schema).
  - `python -m unittest discover -s performance -p "test_*.py"` -> **`10/10 PASS`**.
- Frontend tại đúng mốc `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`:
  - `npx tsc --noEmit` -> **PASS** (`0` lỗi kiểu dữ liệu).
  - `node --test tests/checkoutKey.test.mjs tests/bff.test.mjs` -> **`5/5 PASS`** (kiểm chứng vòng đời khóa `Idempotency-Key` chống đặt trùng và BFF tổng hợp trang chủ khách hàng + trang tổng quan quản trị, gồm quét sản phẩm tồn kho thấp qua nhiều trang).
  - `npx eslint .` -> **PASS** (`0` errors).

### 2.3. Kế hoạch Thực thi Truy vấn SQL (`EXPLAIN ANALYZE` trên MySQL 8.4.8)

Đã trích xuất trực tiếp `EXPLAIN ANALYZE` trên schema Flyway `V1..V4` với dữ liệu thực tế:

1. **Danh sách sản phẩm (`GET /api/products?page=0&size=20`)**:
   - `-> Limit: 20 row(s) -> Filter: (products.active = true) -> Index scan on products using PRIMARY (reverse)` — không filesort, dừng sớm sau 20 dòng hợp lệ.
2. **Phân trang sâu (`GET /api/products?page=20&size=20`)**:
   - `-> Limit/Offset: 20/400 row(s) -> Filter: (products.active = true) -> Index scan on products using PRIMARY (reverse)` — quét ngược theo clustered PK không cần bảng tạm; chi phí tăng tuyến tính theo `OFFSET` là đặc tính tự nhiên của `LIMIT/OFFSET` (được ghi nhận trung thực trong phân tích hồi quy BM04).
3. **Lịch sử đơn hàng khách hàng (`GET /api/orders?page=0&size=20`) và quản trị (`GET /api/admin/orders`)**:
   - Khách hàng: sử dụng composite index `idx_orders_user_created_id (user_id, created_at, id)` theo chiều ngược (`Backward index scan`), không `Using filesort`.
   - Quản trị lọc theo trạng thái: sử dụng `idx_orders_status_created_id (status, created_at, id)`.
   - Chi tiết dòng hàng (`order_items`): tải theo lô `WHERE order_id IN (...)` qua `idx_order_items_order`, triệt tiêu hoàn toàn truy vấn N+1.
4. **Lịch sử xuất nhập kho (`GET /api/admin/products/{id}/inventory`)**:
   - `-> Limit: 20 row(s) -> Index lookup on inventory_movements using idx_inventory_product_time (product_id = ?, reverse)` — thời gian thực thi ~`0.16–0.19 ms` cho trang 20 bản ghi.
   - *Lưu ý minh bạch*: Tại mốc `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`, API lịch sử kho vẫn trả danh sách đầy đủ theo sản phẩm; bản sửa phân trang SQL `LIMIT/OFFSET` + lọc `movementType` đã được hoàn thiện trên nhánh tiếp nối tại commit `6caa14e9d1b83a1ad023c2feb7a82e834e4cd5f5` (kiểm chứng với 10.000 bản ghi trong `InventoryPersistenceTest`).
5. **Thống kê Admin Dashboard (`GET /api/admin/dashboard/summary`)**:
   - Thực hiện bằng truy vấn SQL aggregate (`COUNT`, `COALESCE(SUM(total_amount), 0)` cho đơn `COMPLETED`) trực tiếp tại MySQL, giữ kiểu `BigDecimal`/`DECIMAL(15,2)`, thay thế hoàn toàn vòng lặp cộng tiền phía trình duyệt (`O(1)` request thay vì `O(N)` trang đơn hàng).

### 2.4. Trạng thái CI và Kaggle của Baseline Pha 2
- **GitHub Actions CI**: Mốc `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` đạt **`PASS_LOCAL`** độc lập; chưa có run GitHub Actions chạy riêng trên đúng SHA `f0ee1065...`, nhưng toàn bộ bài kiểm thử hồi quy của Pha 2 (gồm MySQL 8.4 Concurrency, Primary–Replica Cluster, Gateway/BFF và Playwright E2E) đã đạt **`7/7 PASS_CI`** trên nhánh tiếp nối tại commit `3195d49d819aecfe6e57582644181daa1324afcc` (Core CI run [`49104032125`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125) và Release Integration run [`49104032111`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111)).
- **Kaggle CPU Before/After (F05 — Bàn giao cho Thành viên 2)**:
  - Đã hoàn thiện runner đối chứng tự động [`performance/kaggle_run.py`](../../performance/kaggle_run.py) (`--compare-ab`), định nghĩa 10 kịch bản `K01`..`K10` trong [`performance/hotspot_locustfile.py`](../../performance/hotspot_locustfile.py), notebook sẵn sàng chạy [`performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb), unit test [`performance/test_kaggle_runner.py`](../../performance/test_kaggle_runner.py) và hướng dẫn từng bước tại [`docs/handover/04_HUONG_DAN_DO_LUONG.md`](../handover/04_HUONG_DAN_DO_LUONG.md).
  - Do môi trường phát triển hiện tại không có quyền truy cập phiên Kaggle CPU trực tuyến, trạng thái được ghi nhận trung thực là **`KAGGLE_RUNNER_READY` / `KAGGLE_NOT_VERIFIED`** (không sinh dữ liệu giả, không lấy số đo Windows/Docker thay cho Kaggle).

---

## 3. Hướng dẫn Chạy Thực nghiệm Đối chứng Kaggle CPU (`K01`–`K10`)

Trên một Kaggle Notebook mới (**Accelerator: None / CPU**, bật **Internet**):

1. Tải lên và mở [`performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb), hoặc chạy trực tiếp trong cell terminal của Kaggle:
   ```bash
   git clone https://github.com/Nghialailaptrinh/store_ktpm.git /kaggle/working/store_ktpm
   cd /kaggle/working/store_ktpm
   git checkout feature/phase3-advanced-architecture

   # Bước 1 (tùy chọn, ~6 phút): Kiểm tra nhanh toàn bộ pipeline A/B
   python performance/kaggle_run.py --compare-ab --quick

   # Bước 2 (chính thức): Đối chứng Before (Baseline B) vs After (Candidate C)
   # Cố định: MySQL 8.x, JDK 21 (-Xms512m -Xmx1024m), HikariCP Pool=20,
   # 2.000 sản phẩm, 30 concurrent users, warm-up 30s, đo 60s x 3 lần lặp
   python performance/kaggle_run.py --compare-ab \
     --before-sha 01c069b13fcbe9352041571d82d69dc78b6e47a6 \
     --after-sha f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4 \
     --warmup-seconds 30 --measure-seconds 60 --repetitions 3 \
     --users 30 --spawn-rate 10 --catalog-size 2000
   ```
2. Sau khi hoàn tất, tải hai tệp kết quả từ `/kaggle/working/single_store_load/phase2_ab_<timestamp>/`:
   - `ab_comparison_raw.json` (chứa raw metrics từng lần lặp, JAR SHA-256, invariants 7 bảng MySQL)
   - `AB_COMPARISON_REPORT.md` (bảng tổng hợp trung vị HTTP RPS, Biz Ops/s, P50/P95/P99, Cache Hit Ratio, CPU/RAM)
   và lưu vào `performance/results/kaggle_phase2/` (đã được whitelist trong `.gitignore`).

---

## 4. Ma trận Nghiệm thu 16 Yêu cầu Gốc Pha 2 (`docs/cong_viec_can_lam.md`)

Thang trạng thái sử dụng đúng quy ước: `PASS_LOCAL`, `PASS_CI`, `PARTIALLY_VERIFIED`, `NOT_VERIFIED`, `FAIL`.

| ID | Yêu cầu gốc (`docs/cong_viec_can_lam.md`) | Implementation | Test | Benchmark | Evidence | Status |
|---:|---|---|---|---|---|---|
| 1 | **Cải tiến xử lý tranh chấp tồn kho**: Xử lý nhiều khách hàng cùng mua một sản phẩm, tránh bán vượt số lượng tồn kho; so sánh các cơ chế khóa dữ liệu để lựa chọn phương án hiệu quả. | `OrderService` khóa `PESSIMISTIC_WRITE` theo thứ tự `productId` tăng dần chống deadlock; ghi `inventory_movements` nguyên tử. | `MySqlCheckoutConcurrencyIT` (100 luồng tranh 10 tồn, 2 luồng tranh 1 tồn), `MySqlConcurrencyIT`. | 54 lượt MySQL 8.4 so sánh `pessimistic` vs `atomic` vs `optimistic` (`compare_stock_locking.py`). | [`docs/phase3/release-acceptance.md`](../phase3/release-acceptance.md) (bảng 54 lượt, SHA-256 `1bebd46...`). | `PASS_LOCAL` |
| 2 | **Cải tiến xử lý đơn hàng đồng thời**: Ngăn tạo đơn trùng khi người dùng nhấn mua nhiều lần hoặc gửi lại yêu cầu do lỗi mạng; bảo đảm tính nhất quán của đơn hàng. | `OrderCommandService`, `CustomerCommandLock`, bảng `order_idempotency` kèm SHA-256 request fingerprint (`409` nếu đổi payload). | `OrderIdempotencyApiIT`, `CartStoreConcurrencyTest`, `MySqlConcurrencyIT`, `checkoutKey.test.mjs`. | `BM09` (A/B/C), `ARCH-0..5`, kịch bản `K08`. | `MySqlConcurrencyIT` + Playwright double-click/replay E2E. | `PASS_LOCAL` |
| 3 | **Cải tiến hiệu năng truy vấn cơ sở dữ liệu**: Tối ưu câu lệnh SQL, bổ sung chỉ mục, giải quyết truy vấn N+1 và tối ưu phân trang, tìm kiếm sản phẩm, đơn hàng. | Flyway `V4__query_indexes.sql` + `V10`/`V11`, batch `WHERE order_id IN (...)` xóa N+1, SQL aggregate cho Admin Dashboard, SQL `LIMIT/OFFSET` cho lịch sử kho (`6caa14e`). | `AdminDashboardApiIT` (assert SQL count), `InventoryPersistenceTest` (10.000 dòng), `OrderPersistenceTest`. | `BM01..BM05`, `EXPLAIN ANALYZE` MySQL 8.4 mục 2.3 ở trên. | Kế hoạch `EXPLAIN ANALYZE` MySQL 8.4.8 tại mục 2.3 & `COMPARISON_REPORT.md`. | `PASS_LOCAL` |
| 4 | **Cải tiến khả năng chịu tải**: Tối ưu connection pool, xử lý request đồng thời và quản lý tài nguyên CPU, RAM để tăng số lượng người dùng hệ thống có thể phục vụ. | Ngân sách kết nối HikariCP cố định (`Pool=20`, chia Primary `12` / Replica `8` ở chế độ cụm), timeout rõ ràng, tách đọc/ghi. | `ReadWriteRoutingDataSourceIT`, `HealthThrottlingAndRateLimitApiIT`. | Quick smoke (`ARCH_COMPARISON.md`) & Sustained-load 180s (`ARCH_SUSTAINED_FULL.md`) kèm đo Docker CPU/RAM thực tế. | [`performance/results/arch_models/ARCH_SUSTAINED_FULL.md`](../../performance/results/arch_models/ARCH_SUSTAINED_FULL.md). | `PARTIALLY_VERIFIED` (đã có sustained Docker MySQL; thiếu số đo Kaggle CPU ở YC 14) |
| 5 | **Cải tiến tốc độ truy xuất dữ liệu bằng Cache**: Áp dụng cơ chế cache cho dữ liệu sản phẩm, giảm số lần truy vấn database, đồng thời bảo đảm dữ liệu được cập nhật chính xác. | `InMemoryProductCache` (Cache-Aside, TTL có giới hạn, per-key loader lock chống stampede, xóa cache sau `afterCommit` + Pub/Sub cross-instance ở Pha 3). | `ProductCacheTest`, `MultiInstanceCoordinationAndCacheIT`, `ReadWriteRoutingDataSourceIT`. | `BM01` (`635 -> 1066 RPS`), `ARCH-1..5` (`cache_hit_ratio` > `99%` khi warm), `K10_COLD`/`K10_WARM`. | `ProductCacheTest` + [`ARCH_COMPARISON.md`](../../performance/results/arch_models/ARCH_COMPARISON.md). | `PASS_LOCAL` |
| 6 | **Cải tiến quản lý giao dịch (Transaction)**: Bảo đảm việc tạo đơn hàng, trừ kho, hoàn kho và ghi lịch sử được thực hiện nguyên tử; xử lý rollback, deadlock và transaction timeout. | `@Transactional` thống nhất thứ tự khóa `CustomerCommandLock` -> `products` (sorted IDs) -> `orders`; rollback toàn phần khi lỗi ghi lịch sử/xóa giỏ. | `MySqlConcurrencyIT` (fault injection giữa giao dịch, hủy đơn đồng thời chỉ hoàn kho 1 lần), `OrderServiceTest`. | 54 lượt kiểm tra `deadlock = 0`, `timeout = 0` dưới tranh chấp cao. | `MySqlConcurrencyIT` (`8/8` MySQL concurrency tests PASS). | `PASS_LOCAL` |
| 7 | **Cải tiến bảo mật và độ ổn định**: Hoàn thiện xác thực JWT, phân quyền, giới hạn tần suất request, kiểm tra dữ liệu đầu vào và xử lý lỗi hệ thống. | Spring Security JWT stateless, RBAC (`CUSTOMER`/`ADMIN`), kiểm tra quyền sở hữu tài nguyên (chống IDOR), Nginx Gatekeeper (`limit_req`, body limit, chặn internal endpoints, JSON errors), Bean Validation & `ApiExceptionHandler`. | `AuthAndOrderValidationApiIT`, `AdminAuthorizationApiIT`, `HealthThrottlingAndRateLimitApiIT`, `test_verify_gateway_and_cluster.py`. | Kiểm chứng tải dưới rate-limit và load-shedding (`P3-09`). | `verify_release_gateway.ps1` + `test_verify_gateway_and_cluster.py`. | `PASS_LOCAL` |
| 8 | **Cải tiến kiến trúc backend**: Hoàn thiện Modular Monolith kết hợp Clean Architecture, phân chia rõ các module quản lý sản phẩm, giỏ hàng, đơn hàng, tồn kho và tài khoản. | Phân tầng `domain` (thuần Java), `application` (use cases & ports), `infrastructure` (JDBC/MySQL/Messaging/Storage adapters), `api` (REST controllers), `config` (wiring). *Công bố trung thực*: cô lập chặt ở mức tầng và persistence cycle; các use case cùng chia sẻ `application.port.out` trong Modular Monolith. | `ArchitectureTest` (6 luật ArchUnit kiểm tra phụ thuộc tầng và chống chu trình). | Không áp dụng trực tiếp. | [`src/test/java/vn/edu/sales/ArchitectureTest.java`](../../src/test/java/vn/edu/sales/ArchitectureTest.java). | `PASS_LOCAL` |
| 9 | **Xây dựng giao diện khách hàng**: Phát triển frontend bằng Next.js, gồm trang chủ, danh sách sản phẩm, tìm kiếm, chi tiết sản phẩm, đăng ký và đăng nhập. | Next.js App Router (`frontend/src/app/(shop)`), Customer BFF (`/bff/customer/home`), tìm kiếm, lọc, phân trang, chi tiết sản phẩm, đăng ký/đăng nhập/đăng xuất. | `bff.test.mjs`, Playwright E2E (`store.spec.ts`, `phase3-advanced.spec.ts`). | Đo qua Gateway/BFF trong `ARCH-3`, `ARCH-5`. | Playwright E2E `3/3 PASS` qua Nginx Gateway thật. | `PASS_LOCAL` |
| 10 | **Xây dựng giao diện mua hàng**: Thiết kế giỏ hàng, trang đặt hàng, xác nhận đơn, lịch sử mua hàng, theo dõi trạng thái và hủy đơn. | Trang giỏ hàng, checkout sinh và giữ `Idempotency-Key` theo fingerprint giỏ, lịch sử đơn, chi tiết trạng thái thanh toán/vận chuyển, hủy đơn an toàn. | `checkoutKey.test.mjs`, Playwright E2E (`store.spec.ts`, `phase3-advanced.spec.ts`). | Luồng checkout E2E và Locust `K06`/`K08`. | Playwright E2E + `checkoutKey.test.mjs`. | `PASS_LOCAL` |
| 11 | **Xây dựng giao diện quản trị**: Quản lý sản phẩm, cập nhật tồn kho, xem lịch sử xuất nhập kho, quản lý đơn hàng và cập nhật trạng thái giao hàng. | `frontend/src/app/admin/*` (Dashboard SQL summary + Admin BFF, CRUD sản phẩm, điều chỉnh kho, phân trang & lọc loại biến động lịch sử kho, quản lý đơn & trạng thái giao hàng, chống stale-response race). | `bff.test.mjs`, `InventoryPersistenceTest`, Playwright Admin E2E. | Admin Dashboard `O(1)` SQL summary (`AdminDashboardApiIT`). | `verify_release_gateway.ps1` + Playwright Admin flow. | `PASS_LOCAL` |
| 12 | **Tích hợp frontend với backend**: Kết nối REST API, xử lý xác thực, quản lý trạng thái, thông báo lỗi và bảo đảm giao diện hoạt động trên máy tính, điện thoại. | Client gọi đường dẫn tương đối `/api/*` và `/bff/*` qua cùng origin Nginx Gateway; đồng bộ `docs/openapi.json` (77 operations), xử lý loading/empty/error states và responsive layout (mobile/tablet/desktop). | `test_openapi.py`, `tsc --noEmit`, Playwright E2E (gồm kiểm tra responsive viewports). | `ARCH-2`, `ARCH-3`, `ARCH-5` qua Gateway thật. | `verify_release_gateway.ps1` + `test_openapi.py`. | `PASS_LOCAL` |
| 13 | **Xây dựng bộ kiểm thử chức năng và đồng thời**: Kiểm thử các tình huống tranh mua, hết hàng, đặt đơn trùng, lỗi giao dịch, hoàn kho và truy cập trái phép. | Bộ kiểm thử Unit + Integration + MySQL Concurrency + Multi-instance + Playwright E2E. | `191/191` Java tests tại `f0ee1065...` (`253/253` Java tests trên commit `3195d49` đạt `7/7 PASS_CI`), `79` Python tests, `7` Node tests & `4/4` Playwright E2E (`0` skipped). | Tích hợp kiểm tra bảo toàn tồn kho sau mọi bài tải. | `verify_release_dependencies.ps1` & `verify_release_gateway.ps1` (run `49104032111`). | `PASS_CI` (`3195d49`) / `PASS_LOCAL` (`f0ee106`) |
| 14 | **Đánh giá hiệu năng trước và sau cải tiến**: Sử dụng Locust đo throughput (RPS), p95/p99, tỷ lệ lỗi, CPU và RAM trên cùng cấu hình Kaggle CPU. | `performance/kaggle_run.py --compare-ab`, `performance/hotspot_locustfile.py` (`K01`..`K10`), `performance/kaggle_load_test.ipynb`. | `performance/test_kaggle_runner.py` (`3/3 PASS`), `test_report.py`. | Runner sẵn sàng (`KAGGLE_RUNNER_READY`), chưa có tệp raw thực thi từ máy chủ Kaggle CPU. | [`performance/kaggle_run.py`](../../performance/kaggle_run.py), [`performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb). | `NOT_VERIFIED` (`KAGGLE_NOT_VERIFIED`) |
| 15 | **So sánh và lựa chọn kiến trúc phù hợp**: Đánh giá ưu nhược điểm, hiệu năng và chi phí tài nguyên của từng giải pháp; giải thích lý do lựa chọn dựa trên kết quả thực nghiệm. | So sánh 3 cơ chế khóa tồn kho (54 lượt MySQL) và 6 mô hình `ARCH-0..ARCH-5` (single node, cache, gateway, BFF, replica, full cluster + sidecar) kèm phân tích đánh đổi độ trễ, RAM/CPU và tính nhất quán. | Các bài kiểm thử bất biến dữ liệu đi kèm từng mô hình. | `ARCH_COMPARISON.md`, `ARCH_SUSTAINED_FULL.md`, `locking-db17a42.json`. | [`docs/phase3/benchmark-results.md`](../phase3/benchmark-results.md) & [`docs/phase3/release-acceptance.md`](../phase3/release-acceptance.md). | `PASS_LOCAL` |
| 16 | **Hoàn thiện tài liệu và báo cáo Pha 2**: Xây dựng sơ đồ kiến trúc trước/sau, biểu đồ hiệu năng, kết quả kiểm thử, tổng kết cải tiến và chuẩn bị demo sản phẩm. | Sơ đồ kiến trúc, hướng dẫn triển khai Docker/local, kịch bản Demo 1 (Pha 2), bảng kết quả kiểm thử và ma trận nghiệm thu. Thiếu bảng số đo thực tế từ Kaggle CPU (phụ thuộc YC 14). | Kiểm tra liên kết tài liệu & OpenAPI (`test_openapi.py`). | Tổng hợp đầy đủ số đo local/Docker; chờ bổ sung số đo Kaggle CPU. | [`README.md`](../../README.md), tài liệu này & [`docs/phase3/release-acceptance.md`](../phase3/release-acceptance.md). | `PARTIALLY_VERIFIED` (chờ chèn kết quả Kaggle CPU thực tế từ YC 14) |
