# 10 — Bộ 56 Câu Hỏi & Đáp Án Phản Biện Đồ Án Kiến Trúc Phần Mềm (`Store KTPM`)

Bộ tài liệu này tổng hợp **56 câu hỏi phản biện trọng tâm nhất** chia làm **8 nhóm chuyên đề**, bám sát bài giảng môn Kiến trúc phần mềm của **ThS. Trần Mạnh Cường** và **implementation thật trong repository**. Khi trả lời hội đồng, luôn nêu **Trả lời ngắn (1–2 câu chốt)** trước, sau đó dẫn chứng **Giải thích kỹ thuật & File/Test trong dự án**.

---

## Nhóm 1 — Kiến Trúc Tổng Thể (`Clean Architecture & Modular Monolith`)

### Câu 01. Tại sao nhóm chọn Modular Monolith thay vì Microservices?
- **Trả lời ngắn**: Vì đây là hệ thống thương mại điện tử một cửa hàng do nhóm 4 người phát triển; Modular Monolith bảo toàn giao dịch ACID cục bộ giữa Đơn hàng – Tồn kho – Giỏ hàng – Outbox mà không chịu chi phí giao dịch phân tán (Saga/2PC), độ trễ RPC liên dịch vụ và gánh nặng vận hành hàng chục database riêng.
- **Giải thích & Ví dụ dự án**: Trong một lượt checkout, hệ thống trừ `products.stock_quantity`, tạo `orders` + `order_items`, ghi `inventory_movements`, xóa `cart_items`, lưu `order_idempotency` và chèn `outbox_events` nguyên tử trong một transaction MySQL duy nhất. Khi cần mở rộng riêng khâu nặng, nhóm tách tiến trình thực thi (`api` vs `job-worker`) từ cùng một artifact JAR mà vẫn giữ mô hình đơn giản.
- **File / Test**: `pom.xml`, `compose.workers.yaml`, `OrderService.java`.

### Câu 02. Khi nào thì kiến trúc Modular Monolith hiện tại nên tách sang Microservices?
- **Trả lời ngắn**: Chỉ khi quy mô đội ngũ tách thành nhiều team độc lập chu kỳ release, hoặc một miền con có đặc tính tải/lưu trữ lệch hẳn phần còn lại và ranh giới dữ liệu đã hoàn toàn không cần JOIN/ACID chung.
- **Giải thích & Ví dụ dự án**: Nhờ đã tách `Outbound Ports` và giao tiếp hậu mãi qua `DomainEventEnvelope` trên RabbitMQ (`store.events`), nếu sau này cần tách riêng dịch vụ `Notification` hoặc `Analytics Projection` sang service độc lập, nhóm chỉ cần trỏ queue `store.notification` / `store.analytics` sang tiến trình mới mà không phải sửa `OrderService`.
- **File / Test**: `docs/phase3/architecture.md`, `RabbitMessagingCoordinator.java`.

### Câu 03. Clean Architecture giải quyết vấn đề gì cụ thể trong Store KTPM?
- **Trả lời ngắn**: Giúp toàn bộ quy tắc nghiệp vụ ở `domain` và `application` độc lập 100% khỏi Spring, MySQL/H2, RabbitMQ, S3 và Resilience4j, nhờ đó dễ kiểm thử đơn vị tốc độ cao và hoán đổi adapter hạ tầng theo profile mà không đụng tới logic đặt hàng.
- **Giải thích & Ví dụ dự án**: Ví dụ `ProductImageService` chỉ gọi `ObjectStoragePort`; khi chạy test đơn vị dùng `InMemoryObjectStorageAdapter`, khi chạy production/CI dùng `MinioObjectStorageAdapter` + `S3SigV4Signer` mà không đổi một dòng code nghiệp vụ nào.
- **File / Test**: `ObjectStoragePort.java`, `ObjectStorageConfig.java`, `ArchitectureTest.java`.

### Câu 04. Ranh giới module và các tầng hiện được cưỡng chế (enforce) tự động đến mức nào?
- **Trả lời ngắn**: Được cưỡng chế tự động trong mỗi lần build bằng `6` quy tắc ArchUnit (`ArchitectureTest`), nhưng nhóm công bố trung thực các use-case service vẫn chia sẻ chung gói `application.port.out` và `domain.model` trong cùng một Maven module.
- **Giải thích & Ví dụ dự án**: `ArchitectureTest` chặn `domain` phụ thuộc Spring/JPA/RabbitMQ/MinIO/Resilience4j, chặn `application` gọi ngược `infrastructure`/`api`, bắt buộc `application.port` độc lập với `application.service` và cấm chu trình phụ thuộc giữa các gói `infrastructure.persistence.*`.
- **File / Test**: `src/test/java/vn/edu/sales/ArchitectureTest.java`.

### Câu 05. Tại sao cả container `api` và `job-worker` lại chạy từ cùng một Spring Boot JAR?
- **Trả lời ngắn**: Đây là ưu thế chuẩn của Modular Monolith: dùng chung một codebase và pipeline kiểm thử, nhưng phân vai tiến trình lúc chạy bằng cấu hình (`APP_JOBS_WORKER_ENABLED`, `RABBITMQ_CONSUMERS_ENABLED`, `DB_POOL_MAX_SIZE`).
- **Giải thích & Ví dụ dự án**: Container `api` tắt job worker nội bộ để dành trọn 200 luồng HTTP và 20 kết nối DB cho khách mua hàng; ngược lại mỗi `job-worker` bật consumer trên `store.jobs.*` với HikariCP pool nhỏ (`4` kết nối/worker) để import CSV nặng không bao giờ làm nghẽn API.
- **File / Test**: `compose.workers.yaml`, `BackgroundJobConfig.java`.

### Câu 06. Tại sao toàn bộ wiring Dependency Injection lại gom về gói `vn.edu.sales.config`?
- **Trả lời ngắn**: Để giữ các class trong `application.service` không bị vướng annotation của Spring (`@Service`, `@Value`), giúp khởi tạo trực tiếp bằng `new` trong unit test cực nhanh và nhìn rõ toàn bộ đồ thị phụ thuộc tại một nơi.
- **Giải thích & Ví dụ dự án**: `ApplicationBeanConfig`, `ObjectStorageConfig`, `RabbitMessagingConfig`, `BackgroundJobConfig` và `ExternalIntegrationConfig` lắp ghép constructor injection bất biến (không dùng setter injection dễ gây trạng thái nửa vời).
- **File / Test**: `src/main/java/vn/edu/sales/config/ApplicationBeanConfig.java`.

---

## Nhóm 2 — Cơ Sở Dữ Liệu, Concurrency & Giao Dịch (`Database & Transactions`)

### Câu 07. Chỉ dùng `@Transactional` mặc định của MySQL có đủ chống bán vượt tồn kho (oversell) không?
- **Trả lời ngắn**: Không đủ. Mức cô lập mặc định `REPEATABLE READ` của MySQL InnoDB dùng MVCC snapshot read cho câu `SELECT` thường, nên hai giao dịch đồng thời cùng đọc thấy `stock = 1` và cùng ghi đè hoặc trừ kho vượt số lượng thực.
- **Giải thích & Ví dụ dự án**: Bắt buộc phải dùng khóa ghi tường minh (`SELECT ... FOR UPDATE` / `PESSIMISTIC_WRITE`), kiểm tra điều kiện nguyên tử ở tầng SQL hoặc kiểm soát phiên bản `@Version`.
- **File / Test**: `OrderService.java`, `MySqlCheckoutConcurrencyIT.java`.

### Câu 08. Tại sao nhóm chọn Pessimistic Locking làm cơ chế chính thức thay vì Optimistic Locking?
- **Trả lời ngắn**: Vì thực nghiệm 54 lượt trên MySQL 8.4 chứng minh dưới tranh chấp cao vào sản phẩm nóng, Optimistic Locking bị bão xung đột phiên bản và phải rollback/retry liên tục làm độ trễ đuôi tăng vọt, trong khi Pessimistic Locking xếp hàng có trật tự ngay trong InnoDB với `0` retry storm và `0` oversell.
- **Giải thích & Ví dụ dự án**: Ở kịch bản Flash Sale 100 khách mua 10 sản phẩm cuối, Pessimistic Locking cho 10 giao dịch đầu hoàn tất gọn và 90 giao dịch sau thấy `stock = 0` trả `409` ngay ở lần đầu tiên mà không phải vòng lặp thử lại.
- **File / Test**: `performance/compare_stock_locking.py`, `performance/results/release/locking-db17a42.json`.

### Câu 09. Vậy Optimistic Locking và Atomic SQL phù hợp trong trường hợp nào?
- **Trả lời ngắn**: Optimistic Locking phù hợp khi tỷ lệ đọc rất cao và xác suất hai người cùng sửa một bản ghi thấp (ví dụ Admin sửa thông tin mô tả sản phẩm); Atomic SQL (`UPDATE ... SET stock = stock - ? WHERE id = ? AND stock >= ?`) rất nhanh cho trừ bộ đếm đơn thuần nhưng khó lấy trực tiếp `stock_before` / `stock_after` chính xác để ghi bảng kiểm toán `inventory_movements` trong giao dịch nhiều mặt hàng.
- **Giải thích & Ví dụ dự án**: Trong Store KTPM, thao tác cộng thêm số lượng vào giỏ (`JdbcCartStore.increment`) tận dụng upsert nguyên tử SQL (`ON DUPLICATE KEY UPDATE`), còn đặt hàng trừ kho và ghi sổ cái `inventory_movements` dùng Pessimistic Locking để bảo toàn tuyệt đối dấu vết trước/sau.
- **File / Test**: `JdbcCartStore.java`, `OrderService.java`.

### Câu 10. Khi một đơn hàng mua nhiều sản phẩm cùng lúc, làm sao hệ thống ngăn chặn Deadlock?
- **Trả lời ngắn**: Hệ thống áp đặt thứ tự lấy khóa toàn cục cố định: luôn khóa `CustomerCommandLock(userId)` trước, sau đó sắp xếp danh sách `productId` theo thứ tự tăng dần (`TreeSet` / `sorted()`) trước khi gọi `SELECT ... FOR UPDATE`.
- **Giải thích & Ví dụ dự án**: Nếu khách A mua `(SP 5, SP 2)` và khách B mua `(SP 2, SP 5)`, cả hai luồng đều khóa `SP 2` trước rồi mới khóa `SP 5`, loại bỏ hoàn toàn chu trình chờ chéo `A chờ B, B chờ A`. Kết quả 54 lượt benchmark khóa ghi nhận `deadlock = 0`.
- **File / Test**: `OrderService.java`, `JpaProductRepositoryAdapter.java`, `MySqlConcurrencyIT.java`.

### Câu 11. `Idempotency-Key` khác với Pessimistic Locking ở điểm nào? Có bỏ một trong hai được không?
- **Trả lời ngắn**: Không bỏ được cái nào vì hai cơ chế bảo vệ hai bài toán hoàn toàn khác nhau: Pessimistic Locking chống **nhiều yêu cầu hợp lệ khác nhau** bán vượt tồn kho, còn `Idempotency-Key` chống **cùng một ý định mua hàng bị gửi lặp nhiều lần** tạo ra hai đơn hàng riêng biệt.
- **Giải thích & Ví dụ dự án**: Nếu sản phẩm còn `10` chiếc và khách bấm nút "Đặt hàng" 2 lần do mạng lag: Pessimistic Lock thấy kho vẫn đủ nên sẽ cho tạo cả 2 đơn (khách bị mua đúp!). Nhờ `OrderCommandService` kiểm tra `(user_id, operation, idempotency_key)` kèm dấu vân tay SHA-256 của payload, request thứ hai trả lại đúng mã đơn `ORD-*` đầu tiên (hoặc trả `409` nếu cùng khóa mà đổi giỏ hàng).
- **File / Test**: `OrderCommandService.java`, `OrderRequestFingerprint.java`, `OrderIdempotencyApiIT.java`.

### Câu 12. Điều gì xảy ra nếu khách hàng vừa bấm Checkout ở tab 1 vừa bấm Thêm sản phẩm mới vào giỏ ở tab 2?
- **Trả lời ngắn**: Mọi thao tác ghi giỏ hàng (`put`, `increment`, `remove`, `clear`) và `checkout` đều mở transaction và lấy cùng khóa `CustomerCommandLock.lock(userId)` nên được tuần tự hóa chặt chẽ, không bao giờ xảy ra hiện tượng `carts.clear(userId)` xóa mất sản phẩm vừa thêm ngoài đơn hàng.
- **Giải thích & Ví dụ dự án**: Nếu `put(SP Y)` vào trước, đơn hàng sẽ bao gồm cả `SP Y`; nếu `checkout(SP X)` vào trước, `checkout` tạo đơn và xóa giỏ xong rồi `put(SP Y)` mới ghi `SP Y` vào giỏ mới.
- **File / Test**: `CartService.java`, `JdbcCustomerCommandLock.java`, `MySqlConcurrencyIT.java`.

### Câu 13. Nếu hai request hủy cùng một đơn hàng chạy đồng thời (ví dụ khách bấm hủy đúng lúc Admin bấm hủy), hệ thống có bị hoàn kho hai lần không?
- **Trả lời ngắn**: Không. Thao tác hủy đơn khóa dòng đơn hàng bằng `orders.findByIdForUpdate(orderId)` (kèm khóa sản phẩm theo ID tăng dần); chỉ luồng đầu tiên thấy trạng thái cho phép hủy mới chuyển sang `CANCELLED` và cộng hoàn kho `1` lần duy nhất, luồng thứ hai thấy đã `CANCELLED` sẽ dừng/từ chối an toàn.
- **Giải thích & Ví dụ dự án**: Ngoài ra, hệ thống kiểm tra cả trạng thái thanh toán (`CONFIRMED`/`UNKNOWN`) và giữ chỗ vận đơn (`shipment_requests`) dưới cùng khóa đơn hàng để không cho phép hủy đơn đã thu tiền hoặc đang tạo vận đơn.
- **File / Test**: `OrderService.java`, `MySqlConcurrencyIT.java`, `ExternalIntegrationResilienceApiIT.java`.

### Câu 14. Tại sao không được sửa các tệp migration Flyway `V1`..`V10` đã phát hành mà phải tạo `V11`?
- **Trả lời ngắn**: Flyway lưu mã băm checksum của từng tệp SQL đã chạy trong bảng `flyway_schema_history`; sửa tệp cũ sẽ làm hỏng quá trình nâng cấp các database đang hoạt động (`Checksum mismatch`).
- **Giải thích & Ví dụ dự án**: Khi bổ sung cơ chế thuê bao `claim_token` và `lease_expires_at` cho Background Job, nhóm giữ nguyên `V7` và tạo mới `V11__background_job_leases_and_recovery.sql` với giá trị mặc định tương thích ngược cho các bản ghi cũ.
- **File / Test**: `src/main/resources/db/migration/V11__background_job_leases_and_recovery.sql`.

---

## Nhóm 3 — Hiệu Năng, Truy Vấn SQL & Cache (`Performance & Caching`)

### Câu 15. Truy vấn N+1 trong dự án đã xuất hiện ở đâu và được khử bằng cách nào?
- **Trả lời ngắn**: Xuất hiện khi lấy danh sách `20` đơn hàng trong lịch sử mua hàng: nếu tải `order_items` lười (lazy-loading) theo từng đơn sẽ tốn `1 + 20 = 21` câu SQL. Nhóm đã khử triệt để bằng cách tải trang `orders` trước rồi gom toàn bộ `orderIds` nạp `order_items` trong đúng `1` câu truy vấn lô `WHERE order_id IN (...)` (tổng cộng cố định `2` câu SQL bất kể kích thước trang).
- **Giải thích & Ví dụ dự án**: Kết hợp composite index `idx_orders_user_created_id (user_id, created_at, id)` và `idx_order_items_order (order_id)` trong `V4__query_indexes.sql`.
- **File / Test**: `OrderPersistenceTest.java`, `V4__query_indexes.sql`, `docs/phase2/phase2-acceptance.md`.

### Câu 16. Việc đánh thêm nhiều Index trong cơ sở dữ liệu có nhược điểm gì không?
- **Trả lời ngắn**: Có. Mỗi index phụ tốn thêm dung lượng đĩa/RAM InnoDB buffer pool và làm chậm các thao tác `INSERT` / `UPDATE` / `DELETE` vì MySQL phải cập nhật đồng bộ các cây B+Tree của index.
- **Giải thích & Ví dụ dự án**: Vì vậy nhóm không đánh index tràn lan mà chỉ đánh các composite index đúng theo mệnh đề `WHERE + ORDER BY` thực tế (ví dụ `(user_id, created_at, id)`, `(product_id, created_at, id)` trên `inventory_movements`, `(status, next_attempt_at, created_at)` trên `outbox_events`) và xác nhận bằng `EXPLAIN ANALYZE`.
- **File / Test**: `V4__query_indexes.sql`, `V6__outbox_events_and_notifications.sql`, `V11__background_job_leases_and_recovery.sql`.

### Câu 17. Phân trang bằng `LIMIT / OFFSET` có hạn chế gì và dự án xử lý thế nào?
- **Trả lời ngắn**: Khi `OFFSET` rất lớn (deep pagination), MySQL vẫn phải quét qua `OFFSET + LIMIT` bản ghi trên index rồi mới bỏ qua phần đầu, nên chi phí tăng tuyến tính theo độ sâu trang.
- **Giải thích & Ví dụ dự án**: Dự án tối ưu bằng cách quét ngược trên clustered primary key / covering composite index (tránh `Using filesort` và bảng tạm), giới hạn kích thước trang hợp lý và ghi nhận trung thực đặc tính tăng chi phí theo `OFFSET` ở kịch bản `K04` / `BM04`. Nếu cần cuộn vô hạn hàng triệu trang, hướng nâng cấp tiếp theo là Keyset/Cursor Pagination (`WHERE id < lastSeenId`).
- **File / Test**: `docs/phase2/phase2-acceptance.md` (Mục 2.3), `InventoryPersistenceTest.java`.

### Câu 18. Tại sao Admin Dashboard ban đầu lại sai về mặt kiến trúc và nhóm đã sửa ra sao?
- **Trả lời ngắn**: Ban đầu Frontend tải từng trang 100 đơn `COMPLETED` về trình duyệt để cộng tổng tiền bằng JavaScript (`O(N)` HTTP requests theo tổng số đơn). Nhóm đã chuyển về truy vấn SQL aggregate `O(1)` (`COUNT`, `COALESCE(SUM(total_amount), 0)`) tại Backend và ở Pha 3 nâng cấp thêm bảng **CQRS Projection** (`V9`) cho thống kê đa chiều trên hàng vạn đơn.
- **Giải thích & Ví dụ dự án**: Giữ nguyên kiểu `BigDecimal` / `DECIMAL(15,2)` không làm tròn sai tiền tệ, kiểm tra RBAC chỉ `ADMIN` được gọi và có bài test đếm số câu SQL thực thi.
- **File / Test**: `AdminDashboardQueryService.java`, `JdbcAdminDashboardReadStore.java`, `AdminDashboardApiIT.java`.

### Câu 19. Cache stale (dữ liệu cũ trong cache) và Cache Stampede được xử lý như thế nào?
- **Trả lời ngắn**: Chống Cache Stampede bằng khóa nạp theo từng khóa (`per-key Single-Flight lock`) trong `InMemoryProductCache`; chống Cache Stale bằng ba lớp: (1) chỉ xóa cache trong callback `afterCommit` của giao dịch DB, (2) phát sự kiện `ProductUpdated` qua RabbitMQ xóa cache trên mọi API instance khác, và (3) TTL ngắn có giới hạn (`30s–60s`) làm lưới an toàn cuối.
- **Giải thích & Ví dụ dự án**: Nếu một giao dịch sửa giá sản phẩm bị rollback giữa chừng, cache tuyệt đối không bị nạp giá chưa commit; và **tồn kho lúc đặt hàng luôn khóa trực tiếp trên Primary DB, không bao giờ dùng cache làm nguồn quyết định tồn kho**.
- **File / Test**: `InMemoryProductCache.java`, `ProductCacheTest.java`, `MultiInstanceCoordinationAndCacheIT.java`.

### Câu 20. Connection Pool (HikariCP) có phải đặt càng lớn càng tốt không?
- **Trả lời ngắn**: Không. Đặt pool quá lớn vượt quá số nhân xử lý của MySQL chỉ làm tăng tranh chấp mutex, context-switching và bộ nhớ trên DB server khiến thông lượng sụt giảm.
- **Giải thích & Ví dụ dự án**: Nhóm cố định tổng ngân sách kết nối ở mức `20`: khi chạy 1 API đơn dùng `Pool = 20`; khi mở rộng ngang 3 API instances (`compose.scale.yaml`) chia `7 + 7 + 6 = 20`; khi tách `1` API + `2` Job Workers trong `F12` chia `12 + 4 + 4 = 20`, kết hợp không bao giờ giữ DB connection xuyên qua cuộc gọi HTTP ra ngoài.
- **File / Test**: `compose.yaml`, `compose.scale.yaml`, `compose.workers.yaml`, `OrderIntegrationService.java`.

---

## Nhóm 4 — Biên Bảo Mật, Gateway, BFF & Valet Key (`Edge & Storage Security`)

### Câu 21. Gatekeeper khác API Gateway ở điểm nào? Tại sao dự án gộp chung vào một container Nginx?
- **Trả lời ngắn**: **Gatekeeper** là mẫu bảo mật biên (chặn đường dẫn nhạy cảm `403`, giới hạn kích thước payload `413`, rate-limit chống brute-force `429`, cách ly mạng nội bộ `internal: true`), còn **API Gateway** là mẫu điều hướng & tiện ích giao tiếp (`/api/*` → Backend, `/bff/*` & `/*` → Next.js, gắn `X-Request-Id`). Với quy mô dự án, gộp cả hai vai trò vào một tầng Nginx ở vùng biên giúp giảm số bước nhảy mạng mà vẫn tách biệt trách nhiệm rõ ràng.
- **Giải thích & Ví dụ dự án**: Ngoài ra dự án có thêm profile `compose.waf.yaml` đặt một tiến trình Layer-7 OWASP WAF tách rời phía trước Nginx Gatekeeper khi cần kiểm tra payload sâu (`+0.79 ms` P50).
- **File / Test**: `deploy/nginx/gatekeeper.conf`, `deploy/waf/waf_proxy.py`, `test_verify_gateway_and_cluster.py`.

### Câu 22. Gatekeeper khác Sidecar và khác Ambassador như thế nào?
- **Trả lời ngắn**: **Gatekeeper** đứng ở biên chung bảo vệ chiều lưu lượng **từ Internet đi vào (Inbound)** toàn hệ thống; **Ambassador** là proxy đại diện cho ứng dụng ở chiều **gọi ra dịch vụ đối tác bên ngoài (Outbound)**; còn **Sidecar** gắn sát từng instance ứng dụng (cùng network namespace) để mở rộng chức năng phụ trợ như thu thập telemetry mà không nằm trên đường đi của request người dùng.
- **Giải thích & Ví dụ dự án**: Trong Store KTPM: `gatekeeper` lọc traffic khách hàng vào `:8080`; `ambassador` giữ `X-Provider-Api-Key` khi `api` gọi ra `provider-simulator:8090`; `telemetry-sidecar` đọc thụ động `127.0.0.1:8080/api/internal/telemetry` của từng `api` container.
- **File / Test**: `gatekeeper.conf`, `ambassador.conf.template`, `telemetry_collector.py`.

### Câu 23. Tại sao trước đây Nginx từng trả lỗi `413 HTML` thay vì `JSON` ở `/api/auth/login` và bài học cấu hình là gì?
- **Trả lời ngắn**: Do quy tắc kế thừa chỉ thị của Nginx: khi một block `location` con khai báo riêng một dòng `error_page 429`, Nginx hủy toàn bộ các khai báo `error_page 413/502/504` ở cấp `server` cha.
- **Giải thích & Ví dụ dự án**: Nhóm đã đưa toàn bộ `error_page 413/429/502/504` dùng chung lên duy nhất cấp `server`, giữ `proxy_intercept_errors off` để không nuốt lỗi JSON nghiệp vụ của Spring Boot, đồng thời bảo toàn đầy đủ security headers và `X-Request-Id` trong các named locations `@*_json`.
- **File / Test**: `deploy/nginx/gatekeeper.conf`, `scripts/test_verify_gateway_and_cluster.py`.

### Câu 24. Backends for Frontends (BFF) khác với Gateway Aggregation thông thường thế nào?
- **Trả lời ngắn**: Gateway Aggregation chỉ là kỹ thuật gộp nhiều cuộc gọi backend thành một response chung, còn **BFF** thiết kế các bề mặt tổng hợp chuyên biệt theo từng loại giao diện/người dùng (Customer Storefront vs Admin Operations) để mỗi client nhận đúng hình dạng dữ liệu mình cần mà không làm phình REST API lõi.
- **Giải thích & Ví dụ dự án**: Dự án có 2 Customer BFFs (`/bff/customer/storefront`, `/bff/customer/order-detail`) và 2 Admin BFFs (`/bff/admin/overview` quét đủ các trang lấy sản phẩm sắp hết hàng, `/bff/admin/operations-overview` gom telemetry Outbox + Job Queue + Circuit Breaker). BFF dùng `AbortController` để suy giảm từng phần chứ tuyệt đối không quyết định giá hay tồn kho.
- **File / Test**: `frontend/src/app/bff/**/route.ts`, `frontend/tests/bff.test.mjs`.

### Câu 25. Valet Key bảo vệ tài nguyên hệ thống thế nào và Backend làm sao ngăn người dùng upload mã độc giả danh ảnh?
- **Trả lời ngắn**: Valet Key cấp URL ký số AWS SigV4 có thời hạn 300 giây khóa chặt vào đúng `1` khóa `products/{id}/pending/{uuid}.ext` trong bucket tạm `store-staging`, giúp giảm `92.9%` lưu lượng byte chảy qua Spring Boot. Trước khi công bố, Backend chép tệp sang khóa bất biến ở bucket `store-media` rồi kiểm tra kích thước thực `<= 5 MB` và đối chiếu 32 bytes đầu tiên (Magic Bytes) khớp chuẩn `PNG`/`JPEG`/`WEBP`.
- **Giải thích & Ví dụ dự án**: Nếu kẻ tấn công đổi tên file `.exe` hay `.html` thành `.png` rồi upload lên S3, bước `/complete` đọc magic bytes sẽ phát hiện ngay, xóa sạch đối tượng trên S3 và đánh dấu phiên `FAILED`. Ngoài ra `completeProductUpload` kiểm tra chặt `ownerUserId` chống IDOR và khử đua an toàn khi hai request `complete` chạy đồng thời.
- **File / Test**: `S3SigV4Signer.java`, `ImageSignatureValidator.java`, `ProductImageService.java`, `RealS3ValetKeyIT.java`.

### Câu 26. Các endpoint phục vụ benchmark có thể bị kẻ tấn công lợi dụng trong môi trường Production không?
- **Trả lời ngắn**: Không. Toàn bộ 4 controller/cơ chế phục vụ đo đối chứng benchmark (`APP_STORAGE_BENCHMARK_MULTIPART_ENABLED`, `APP_MESSAGING_BENCHMARK_SYNC_ENABLED`, `APP_JOBS_BENCHMARK_SYNC_ENABLED`, `APP_INTEGRATION_BENCHMARK_CONTROL_ENABLED`) đều bị tắt cứng (`false`) ở cấu hình mặc định, ngay cả tài khoản `ADMIN` gọi cũng bị từ chối.
- **Giải thích & Ví dụ dự án**: Đã được khóa bằng bài kiểm thử hồi quy chuyên biệt trong CI.
- **File / Test**: `ProductionProfileSecurityAndCrossPatternIT.java`.

---

## Nhóm 5 — Độ Tin Cậy, Chịu Lỗi & Điều Tải (`Reliability & Resilience`)

### Câu 27. Retry có thể làm hệ thống tệ hơn không? Nhóm đã chứng minh điều đó như thế nào?
- **Trả lời ngắn**: Có, rất nghiêm trọng. Khi dịch vụ đối tác đang quá tải hoặc chết hẳn, Retry đơn độc gây **bão thử lại (Retry Amplification)** nhân bội lưu lượng đập vào đối tác và giữ chặt luồng của API lâu gấp nhiều lần.
- **Giải thích & Ví dụ dự án**: Trong thực nghiệm `BM-P3-07`, khi đối tác trễ `950 ms` (> timeout `400 ms`), chế độ `R1` (chỉ có Timeout + Retry 3 lần) làm vọt số cuộc gọi mạng từ `28` lên **`84` cuộc gọi (`3x`)** và kéo độ trễ P50 lên `1,219 ms`. Khi kết hợp thêm Circuit Breaker & Bulkhead (`R3`), mạch ngắt mở sớm cắt số cuộc gọi mạng xuống chỉ còn **`4` cuộc thăm dò (`-95.2%`)** và P50 giảm còn **`3.65 ms`**.
- **File / Test**: `ProviderResilienceCoordinator.java`, `docs/phase3/benchmark-results.md` (`BM-P3-07`).

### Câu 28. Tại sao khi gọi cổng thanh toán bị Timeout mạng, hệ thống tuyệt đối KHÔNG tự động Retry hay đánh dấu `FAILED` ngay?
- **Trả lời ngắn**: Vì timeout sau khi đã gửi byte lệnh trừ tiền (`timedOutAfterSend = true`) là trạng thái **bất định**: cổng thanh toán có thể đã trừ tiền khách hàng thành công nhưng gói tin phản hồi bị rớt trên mạng. Nếu đánh dấu `FAILED` hoặc tự tạo mã giao dịch mới để retry, khách hàng sẽ bị trừ tiền hai lần!
- **Giải thích & Ví dụ dự án**: `OrderIntegrationService` chuyển giao dịch sang trạng thái **`UNKNOWN`**, khóa cứng không cho tạo lượt thanh toán mới cho đơn đó và hiển thị hướng dẫn bấm **Đối soát trạng thái thanh toán** (`POST /api/orders/{id}/payments/reconcile`) sử dụng chính `idempotencyKey` gốc (`PAY-ORD-...-ATT-1`) để hỏi lại biên nhận thực tế từ cổng thanh toán.
- **File / Test**: `OrderIntegrationService.java`, `ProviderResilienceCoordinator.java`, `ExternalIntegrationResilienceApiIT.java`.

### Câu 29. Circuit Breaker khác Retry và khác Bulkhead ở chỗ nào?
- **Trả lời ngắn**: **Retry** giúp vượt qua lỗi mạng thoáng qua trong tích tắc; **Circuit Breaker** theo dõi tỷ lệ lỗi trượt để ngắt mạch (`OPEN`) ngừng gọi hoàn toàn trong một khoảng nghỉ khi đối tác sập kéo dài; còn **Bulkhead** giới hạn số luồng đồng thời tối đa được phép gọi sang từng đối tác để một đối tác phản hồi chậm (chưa đủ lỗi để mở CB) không thể hút cạn toàn bộ thread pool của ứng dụng.
- **Giải thích & Ví dụ dự án**: Ở `BM-P3-08`, khi 11 luồng flood báo giá vận chuyển chậm `650 ms` vào API 12 threads, nhờ Semaphore Bulkhead giữ trần `max=3` cho `shippingProvider`, thông lượng duyệt hàng + đặt hàng cốt lõi tăng **`+67.7%`** (`89.36` → `149.82 RPS`) và độ trễ P50 giảm một nửa.
- **File / Test**: `ProviderResilienceCoordinator.java`, `BM-P3-08`.

### Câu 30. Tại sao không bao giờ được mở `@Transactional` bao trùm cuộc gọi HTTP ra dịch vụ đối tác bên ngoài?
- **Trả lời ngắn**: Vì mỗi `@Transactional` giữ chặt 1 kết nối vật lý từ HikariCP pool (tổng ngân sách chỉ có `20` kết nối) cùng các khóa dòng InnoDB. Nếu đối tác thanh toán/vận chuyển treo `1–2 giây`, chỉ cần 20 người dùng gọi cùng lúc là toàn bộ cửa hàng bị liệt cứng do cạn sạch connection pool!
- **Giải thích & Ví dụ dự án**: `OrderIntegrationService` chia làm 3 pha rõ rệt: Pha 1 mở TX ngắn (`< 5 ms`) khóa đơn và ghi `payments(PENDING)` rồi **commit trả kết nối về pool ngay**; Pha 2 gọi HTTP qua Ambassador ngoài TX; Pha 3 mở TX ngắn cập nhật kết quả `CONFIRMED` / `FAILED` / `UNKNOWN`.
- **File / Test**: `OrderIntegrationService.java`, `verify_two_instance_payment.mjs`.

### Câu 31. Health check công khai (`/api/health`), Liveness (`/live`) và Readiness (`/ready`) khác nhau thế nào?
- **Trả lời ngắn**: `/api/health` công khai chỉ trả `{"status":"UP"}` tối giản không lộ cấu trúc hạ tầng; **Liveness (`/api/internal/health/live`)** chỉ kiểm tra bản thân tiến trình JVM còn phản hồi để tránh restart oan khi phụ thuộc ngoài gặp lỗi; còn **Readiness (`/api/internal/health/ready`)** kiểm tra kết nối MySQL Primary, backlog Outbox an toàn và phụ thuộc theo vai trò tiến trình để báo `503` tách node khỏi bộ cân bằng tải khi chưa sẵn sàng.
- **Giải thích & Ví dụ dự án**: Các đường dẫn `/api/internal/*` bị Nginx Gatekeeper chặn `403` từ Internet, chỉ dùng cho Docker healthcheck và Sidecar nội bộ.
- **File / Test**: `InternalHealthController.java`, `HealthThrottlingAndRateLimitApiIT.java`.

### Câu 32. Throttling (Load Shedding) khác Rate Limiting ở điểm nào trong dự án?
- **Trả lời ngắn**: **Inbound Rate Limiting** giới hạn số request mỗi phút theo IP khách để chống spam/brute-force; **Outbound Rate Limiting** làm mượt tốc độ gọi ra ngoài (`18/N req/s`) để không vượt hạn ngạch `20 req/s` của nhà cung cấp email; còn **Load-Aware Throttling** dựa trên độ bão hòa tài nguyên thực tế của máy chủ (số request đang chạy, số luồng chờ HikariCP pool, backlog job) để chủ động cắt sớm (`503 + Retry-After`) các tác vụ phụ không khẩn cấp nhằm cứu luồng mua hàng cốt lõi.
- **Giải thích & Ví dụ dự án**: `LoadAwareThrottlingFilter` dùng cơ chế **Hysteresis hai ngưỡng** (`high` để bật `SHEDDING`, `low` thấp hơn hẳn để tắt về `NORMAL`) nên trong `BM-P3-11` chỉ chuyển trạng thái đúng `4` lần không bị dao động bật/tắt liên hồi, giảm `-61.7%` Core P50.
- **File / Test**: `LoadAwareThrottlingFilter.java`, `ProviderResilienceCoordinator.java`, `BM-P3-10`, `BM-P3-11`.

### Câu 33. Khi mở rộng lên 3 hoặc 4 instance consumer cùng gửi email, làm sao hệ thống không vượt trần `20 req/s` của nhà cung cấp?
- **Trả lời ngắn**: Không cần thêm Redis, `ProviderResilienceCoordinator` chia hạn ngạch toàn cục theo số instance tiêu thụ (`effectivePerInstanceRps = emailRateLimitRps / emailConsumerInstances`) và phát permit theo chu kỳ vi mô đều đặn (`1` permit mỗi `1000 / safeRps` ms).
- **Giải thích & Ví dụ dự án**: Đã kiểm chứng với 4 worker chạy đồng thời dưới quota toàn cục `18 req/s`, tổng tốc độ gửi ra luôn `<= 20 req/s` (`0` lỗi `429`). Đánh đổi trung thực: chia tĩnh nên một node nhàn rỗi không cho node khác mượn quota dư.
- **File / Test**: `ProviderResilienceCoordinator.java`, `ProductionProfileSecurityAndCrossPatternIT.java`.

### Câu 34. Nếu quá trình tạo vận đơn gặp lỗi mạng sau khi đã đặt giữ chỗ `shipment_requests`, khách có bị kẹt không hủy được đơn mãi mãi không?
- **Trả lời ngắn**: Không bị kẹt mãi và cũng không bao giờ giải phóng mù quáng. Hệ thống cung cấp cơ chế đối soát vận đơn (`POST /api/orders/{id}/shipment/reconcile` và tự động thử đối soát ngay khi lỗi): nếu hãng vận chuyển trả về vận đơn đã tạo thì lưu đồng bộ; chỉ khi hãng vận chuyển xác nhận rõ ràng `HTTP 404 SHIPMENT_NOT_FOUND` (chứng minh chưa hề tạo vận đơn) thì mới mở khóa `shipment_requests` dưới khóa đơn hàng để cho phép hủy đơn hoàn kho an toàn.
- **Giải thích & Ví dụ dự án**: Nếu hãng vận chuyển vẫn đang `503`/timeout bất định, giữ chỗ được bảo lưu để ngăn trường hợp hàng đã lên xe giao mà đơn vẫn bị hủy hoàn kho.
- **File / Test**: `OrderIntegrationService.java`, `ExternalIntegrationResilienceApiIT.java`.

---

## Nhóm 6 — Truyền Thông Bất Đồng Bộ & Tác Vụ Nền (`Messaging & Background Jobs`)

### Câu 35. Publisher–Subscriber khác Work Queue (Competing Consumers) như thế nào trong hệ thống?
- **Trả lời ngắn**: **Pub/Sub (`store.events` Topic Exchange)** nhân bản *cùng một sự kiện miền* (`OrderCreated`) ra nhiều hàng đợi độc lập để `Notification`, `Analytics CQRS`, `Shipping`, `Audit` và `Cache Invalidation` **đều cùng nhận và xử lý**; ngược lại **Work Queue (`store.jobs.exchange` Direct Exchange → `store.jobs.high/normal/low`)** phân phối mỗi thông điệp tác vụ nền cho **đúng một worker duy nhất** trong nhóm Competing Consumers xử lý.
- **Giải thích & Ví dụ dự án**: Cả hai mô hình đều xuất phát từ bảng `outbox_events` bền vững nhưng đi qua hai exchange và hai coordinator tách biệt (`RabbitMessagingCoordinator` vs `RabbitJobWorkerCoordinator`).
- **File / Test**: `RabbitMessagingCoordinator.java`, `RabbitJobWorkerCoordinator.java`, Sơ đồ `D04`, `D11`.

### Câu 36. Tại sao bắt buộc cần bảng `outbox_events` (Transactional Outbox) cho cả Domain Events lẫn Background Job Dispatch?
- **Trả lời ngắn**: Để xóa bỏ bài toán dual-write giữa MySQL và RabbitMQ: nếu commit bản ghi `orders` hoặc `background_jobs(QUEUED)` xong mới gọi trực tiếp `rabbitTemplate.send(...)`, một cú crash JVM hoặc đứt mạng broker ngay sau commit sẽ làm đơn hàng mất thông báo hoặc làm Background Job nằm chết vĩnh viễn ở `QUEUED` không worker nào nhận được.
- **Giải thích & Ví dụ dự án**: Ghi `background_jobs` và `outbox_events(JobDispatchRequested)` trong cùng giao dịch MySQL đảm bảo: hễ API đã trả `202 Accepted` thì thông điệp chắc chắn sẽ tới RabbitMQ (qua kích hoạt phát sớm hậu commit hoặc qua vòng quét phục hồi định kỳ).
- **File / Test**: `BackgroundJobService.java`, `JdbcOutboxEventStore.java`, `DurableJobDispatchOutboxIT.java`.

### Câu 37. Khi chạy nhiều API instances cùng quét bảng `outbox_events`, làm sao hai instance không phát trùng cùng một lô sự kiện?
- **Trả lời ngắn**: `JdbcOutboxEventStore.claimBatchForPublishing` sử dụng `SELECT ... FOR UPDATE SKIP LOCKED` để các instance lấy các dòng khác nhau không chặn nhau, chuyển trạng thái sang `PROCESSING` kèm `claim_token` riêng và hạn thuê `claim_expires_at` (30s); bước `markPublished` sau đó bắt buộc khớp đúng `claim_token` (fencing).
- **Giải thích & Ví dụ dự án**: Nếu một publisher bị sập sau khi đã gửi lên broker nhưng trước khi kịp ghi `PUBLISHED`, sau khi hết hạn 30s publisher khác sẽ phát lại (*at-least-once*), và tầng consumer idempotent sẽ khử trùng an toàn.
- **File / Test**: `JdbcOutboxEventStore.java`, `DurableJobDispatchOutboxIT.java`.

### Câu 38. Bật `Publisher Confirms` trên RabbitMQ có đủ để đảm bảo message không bị mất và đạt `Exactly-Once` không?
- **Trả lời ngắn**: Không đủ ở cả hai vế! Thứ nhất, nếu exchange tồn tại nhưng routing key không khớp queue nào, RabbitMQ **vẫn trả `Confirm ACK`** rồi vứt bỏ message — nên bắt buộc phải bật thêm `mandatory=true` + kiểm tra `correlation.getReturned() == null` (`ConfirmedPublisher`). Thứ hai, ngay cả khi có `mandatory` + `Confirm`, nếu mạng đứt trước khi publisher nhận được ACK thì publisher phải gửi lại, nên giao nhận vẫn là **At-Least-Once**, bắt buộc phải có **Consumer Idempotency**.
- **Giải thích & Ví dụ dự án**: Dự án có bài test chuyên biệt `ackFromBrokerCannotMaskAnUnroutableDeadLetter` chứng minh `ConfirmedPublisher` bắt dính message unroutable dù broker trả ACK.
- **File / Test**: `ConfirmedPublisher.java`, `RealRabbitMqJobsAndPipelineIT.java`.

### Câu 39. Consumer Idempotency và chống sự kiện đến ngược thứ tự (Out-of-Order) hoạt động thế nào?
- **Trả lời ngắn**: Mỗi consumer ghi nhận `(consumer_name, event_id)` vào bảng khóa chính `processed_events` trong cùng giao dịch cập nhật dữ liệu để chặn tin nhắn lặp; đồng thời kiểm tra số thứ tự `aggregate_version` trong bảng `consumer_aggregate_versions` (hoặc `projected_order_states`) để sự kiện cũ đến muộn (ví dụ `OrderCreated v=1` đến sau `OrderCancelled v=5`) không bao giờ ghi đè lùi trạng thái mới.
- **Giải thích & Ví dụ dự án**: Đối với gửi email ngoại vi (không thể rollback HTTP call), hệ thống gửi kèm khóa `NOTIF-EMAIL-{eventId}` sang đối tác và chỉ ghi `processed_events` **sau khi** gửi thành công để crash trước khi gửi vẫn được retry mà không gửi đúp.
- **File / Test**: `RealRabbitMqPubSubOutboxIT.java`, `EmailDeliveryCrashAndRecoveryIT.java`, `SalesProjectionCqrsApiIT.java`.

### Câu 40. Dead-Letter Queue (DLQ) dùng để làm gì và hệ thống ngăn mất message khi chuyển vào DLQ bằng cách nào?
- **Trả lời ngắn**: DLQ cô lập các tin nhắn độc (poison messages) hoặc job lỗi vượt trần `maxAttempts` ra khỏi hàng đợi chính để không gây kẹt vô hạn các tin nhắn hợp lệ phía sau, đồng thời lưu kèm headers chẩn đoán (`x-error-reason`, `x-attempt-count`, `x-failed-at`) cho Admin kiểm tra và `redrive` lại sau khi khắc phục.
- **Giải thích & Ví dụ dự án**: Consumer chỉ gọi `channel.basicAck` trên tin nhắn gốc **sau khi** `ConfirmedPublisher.send` đã xác nhận broker lưu bền vững bản sao vào `store.*.dlq`. Ngay cả khi nhận một `jobId` mồ côi không tồn tại trong DB (`SKIPPED_NOT_FOUND`), worker cũng thử lại có giới hạn rồi đẩy vào `store.jobs.*.dlq` chứ không ACK mất dấu.
- **File / Test**: `RabbitMessagingCoordinator.java`, `RabbitJobWorkerCoordinator.java`, `RealRabbitMqJobsAndPipelineIT.java`.

### Câu 41. Nếu hai worker cùng nhận được message trùng của một Background Job đang `RUNNING`, hoặc một worker bị sập giữa chừng khi đang import CSV, hệ thống xử lý ra sao?
- **Trả lời ngắn**: Giao thức `V11` đảm bảo tại mọi thời điểm chỉ có **duy nhất một chủ sở hữu hợp lệ**: `tryClaimForExecution` khóa dòng job, từ chối mọi message trùng khi `status='RUNNING'` và `lease_expires_at > now`, cấp `claim_token` mới và chạy luồng heartbeat gia hạn định kỳ. Nếu worker A sập thật, sau khi `lease_expires_at` hết hạn, sweeper `recoverExpiredRunningJobs` chuyển job về `QUEUED` + ghi `outbox_events` để worker B chạy tiếp.
- **Giải thích & Ví dụ dự án**: Nếu worker A chỉ bị treo GC dài rồi tỉnh dậy sau khi worker B đã tiếp quản, mọi lệnh cập nhật tiến độ, chèn lô CSV hay `markSucceeded` của A đều thất bại ngay tại `WHERE claim_token = ?` (`LostJobOwnershipException`), và file báo cáo S3 ứng viên riêng của A được dọn sạch mà không chạm vào kết quả của B. Khi B chạy lại tệp CSV, `findExistingSkus` + JDBC `Savepoint` nhận diện các SKU đã commit ở các lô trước nên không bao giờ nhân đôi sản phẩm hay bút toán `OPENING_BALANCE`.
- **File / Test**: `JdbcBackgroundJobStore.java`, `BackgroundJobService.java`, `BackgroundJobOwnershipAndFencingIT.java`, `MySqlBackgroundJobConcurrencyIT.java`.

### Câu 42. Làm sao Priority Queue ngăn việc khẩn `HIGH` bị chặn bởi hàng dài báo cáo `LOW` mà vẫn không gây bỏ đói (`starvation`) các việc `LOW`?
- **Trả lời ngắn**: Thay vì dồn tất cả vào 1 queue FIFO chung, hệ thống tách 3 queue vật lý `store.jobs.high`, `store.jobs.normal`, `store.jobs.low` và cấp phát pool consumer riêng biệt (`highConcurrency`, `normalConcurrency`, `lowConcurrency >= 1`, `prefetch=1`) trên mỗi worker.
- **Giải thích & Ví dụ dự án**: Nhờ làn `HIGH` không phải chờ làn `LOW`, trong `BM-P3-05` thời gian hoàn tất `HIGH` P50 giảm **`-60.4%`** (`1,686 ms` → `667.5 ms`), đồng thời nhờ làn `LOW` luôn có luồng bảo đảm riêng nên toàn bộ 20 việc `LOW` vẫn hoàn tất 100% (`0%` starvation).
- **File / Test**: `RabbitJobWorkerCoordinator.java`, `RealRabbitMqJobsAndPipelineIT.java`, `BM-P3-05`.

---

## Nhóm 7 — Tính Nhất Quán Dữ Liệu, Cụm DB, CQRS & Mở Rộng (`Consistency & Scaling`)

### Câu 43. Tại sao đọc trên MySQL Replica có thể gặp dữ liệu cũ và thao tác nào bắt buộc phải đọc trên Primary?
- **Trả lời ngắn**: Vì MySQL GTID Replication trong cụm là **nhân bản bất đồng bộ**: Primary commit xong trả kết quả cho khách ngay trong khi binlog cần vài mili-giây (hoặc lâu hơn khi tải nặng) để áp dụng xong trên Replica.
- **Giải thích & Ví dụ dự án**: Mọi thao tác đòi hỏi **Read-Your-Writes / Strong Consistency** (đăng nhập/xác thực tài khoản, đọc/sửa giỏ hàng, kiểm tra tồn kho đặt hàng, đọc chi tiết đơn hàng vừa tạo, kiểm tra idempotency, claim job/outbox, nạp lại chi tiết sản phẩm ngay sau khi Admin sửa) đều bắt buộc đi vào **Primary**. Chỉ các truy vấn duyệt danh sách/tìm kiếm catalog công khai mới cho phép đọc **Replica** (`withEventualConsistency`).
- **File / Test**: `ReadWriteRoutingDataSource.java`, `ProductService.java`, Sơ đồ `D15`.

### Câu 44. Làm sao `ReplicaHealthMonitor` biết một Replica đủ an toàn để nhận lưu lượng đọc?
- **Trả lời ngắn**: Phải thỏa mãn đồng thời **cả 5 điều kiện** tại một điểm quyết định duy nhất: (1) kết nối TCP sống, (2) schema đã đồng bộ đủ bảng cốt lõi, (3) `Replica_IO_Running = Yes` và `Replica_SQL_Running = Yes` không có lỗi replication, (4) bật cứng `read_only = 1` và `super_read_only = 1`, và (5) `Seconds_Behind_Source <= maxLagSeconds` (`10s`).
- **Giải thích & Ví dụ dự án**: Nếu bất kỳ điều kiện nào vi phạm (hoặc câu truy vấn đọc trên Replica vấp lỗi kết nối), hệ thống hạ cờ `healthy = false` ngay lập tức và fail-safe toàn bộ lượt đọc về Primary mà người dùng không gặp lỗi. Probe chạy trên pool gốc không qua bộ đếm telemetry để không làm sai lệch thống kê SQL ứng dụng.
- **File / Test**: `ReplicaHealthMonitor.java`, `ReadWriteRoutingDataSourceIT.java`, `verify_gateway_and_cluster.py`.

### Câu 45. Khi MySQL Primary bị sập, hệ thống có tự động chuyển quyền ghi sang Replica để đạt High Availability không?
- **Trả lời ngắn**: **Không**. Nhóm thiết kế và công bố rõ cụm Primary–Replica hiện tại phục vụ **Read Scalability và Read Fail-safe**, chưa triển khai bộ điều phối bầu chọn Primary tự động (như Orchestrator / Group Replication / InnoDB Cluster).
- **Giải thích & Ví dụ dự án**: Replica luôn giữ `super_read_only = ON`; khi Primary ngừng hoạt động, `/api/internal/health/ready` báo `503` và mọi giao dịch ghi thất bại an toàn (**fail-closed**), tuyệt đối không tự ghi sang Replica gây lệch GTID (split-brain) và mất đơn hàng khi Primary sống lại.
- **File / Test**: `compose.cluster.yaml`, `provision-cluster.sh`, `docs/phase3/architecture.md`.

### Câu 46. Áp dụng CQRS có bắt buộc phải đi kèm Event Sourcing và tách 2 cơ sở dữ liệu vật lý riêng không?
- **Trả lời ngắn**: Không bắt buộc. Bản chất của CQRS là tách biệt **mô hình Ghi giao dịch chuẩn hóa (Command/Write Model)** khỏi **mô hình Đọc tối ưu sẵn cho hiển thị/thống kê (Query/Read Model)**; việc lưu các bảng Read Model (`daily_sales_summary`, `product_sales_summary`, `order_status_summary`) trong cùng MySQL và cập nhật bất đồng bộ qua Domain Events giúp đạt hiệu quả đọc cực lớn mà không gánh độ phức tạp của Event Sourcing.
- **Giải thích & Ví dụ dự án**: Trên `15.001` đơn + `45.002` dòng chi tiết (`BM-P3-13`), CQRS nâng thông lượng Dashboard từ `46.35 RPS` lên **`703.82 RPS` (`15.18x`)** và giảm số dòng InnoDB phải quét từ `90.057` xuống **`30` dòng/lượt (`-99.97%`)**, đồng thời có API `POST /api/admin/dashboard/projections/rebuild` để tái lập nguyên tử 100% từ bảng giao dịch gốc chỉ trong `545 ms`.
- **File / Test**: `JdbcSalesProjectionAdapter.java`, `SalesProjectionCqrsApiIT.java`, `BM-P3-13`.

### Câu 47. Tại sao trong `BM-P3-12` (Horizontal Scaling), khi giữ cố định tổng `3.0` CPU cho cả cụm thì chạy 3 API instances lại có RPS thấp hơn 1 instance, còn khi cấp thêm tài nguyên theo node mới tăng `2.12x`?
- **Trả lời ngắn**: Vì trên cùng một quỹ vCPU cố định bị bó hẹp (`3.0` cores chia cho 3 tiến trình Spring Boot JVM = mỗi JVM chỉ còn `1.0` core), chi phí lập lịch đa tiến trình, 3 bộ GC, 3 pool kết nối và nhảy mạng qua Load Balancer ăn vào chính quỹ CPU hữu hạn đó; mở rộng ngang chỉ sinh lợi thông lượng khi mỗi instance mới đi kèm thêm ngân sách CPU/RAM thực tế (Nhóm B: `50.67` → `88.65` → **`107.63 RPS`, tăng `2.12x`, giảm `-81.7%` P50**).
- **Giải thích & Ví dụ dự án**: Việc báo cáo trung thực cả Nhóm A lẫn Nhóm B chứng minh nhóm hiểu rõ định luật giới hạn tài nguyên vật lý chứ không chạy theo khẩu hiệu "cứ nhân nhiều container trên 1 máy là nhanh hơn".
- **File / Test**: `docs/phase3/benchmark-results.md` (`BM-P3-12`), `compose.scale.yaml`.

### Câu 48. Tại sao mẫu Geode chỉ được ghi nhận ở mức `DESIGN_ONLY` và bài toán khó nhất nếu triển khai Geode thật là gì?
- **Trả lời ngắn**: Vì Geode đòi hỏi nhiều cụm hạ tầng đặt tại các vùng địa lý thực sự cách xa nhau (ví dụ `VN-NORTH` và `VN-SOUTH` điều phối bởi Geo-DNS/Anycast); dựng 2 container trên 1 laptop rồi gọi là Geode là ngụy tạo kỹ thuật. Bài toán khó nhất của Geode trong thương mại điện tử là **tranh chấp những sản phẩm tồn kho thấp cuối cùng xuyên vùng**: nhân bản bất đồng bộ Active-Active sẽ gây oversell chắc chắn, nên thiết kế của nhóm đề xuất mô hình **Hybrid Inventory Escrow** (chia hạn ngạch quota theo vùng khi hàng dồi dào, thu hồi về 1 shard sở hữu duy nhất khi hàng sắp cạn `< 50`).
- **Giải thích & Ví dụ dự án**: Xem phân tích đầy đủ tại Mục 6 của tài liệu kiến trúc Pha 3.
- **File / Test**: `docs/phase3/architecture.md` (Mục 6).

---

## Nhóm 8 — Phương Pháp Thực Nghiệm & Đọc Số Liệu Benchmark (`Benchmarking Methodology`)

### Câu 49. Tại sao đánh giá Before/After Pha 2 phải chạy trên cùng cấu hình Kaggle CPU và so sánh `Baseline B` với `Candidate C` chứ không lấy `Final Release D`?
- **Trả lời ngắn**: Chạy trên cùng một phiên máy ảo Kaggle CPU + MySQL 8 giúp loại bỏ hoàn toàn sai lệch phần cứng giữa máy cá nhân các thành viên; và so sánh `Baseline B` (`01c069b...`) với `Candidate C` (`f0ee1065...`) giúp **cô lập đúng hiệu quả tối ưu của Pha 2** (Index `V4`, khử N+1, Cache-Aside, Locking) mà không bị trộn lẫn chi phí của các tính năng mới thêm ở Pha 3 (Outbox, RabbitMQ, S3, Throttling).
- **Giải thích & Ví dụ dự án**: Giữa 2 mốc, runner tự động `DROP` và `CREATE` lại sạch schema MySQL, nạp lại đúng `2.000` sản phẩm với cùng heap `-Xms512m -Xmx1024m` và `Pool = 20`.
- **File / Test**: `performance/kaggle_run.py`, `performance/kaggle_load_test.ipynb`, `docs/phase2/phase2-acceptance.md`.

### Câu 50. Độ trễ `P50`, `P95` và `P99` nghĩa là gì? Tại sao không dùng độ trễ trung bình cộng (`Average`)?
- **Trả lời ngắn**: `P50` (trung vị), `P95` và `P99` cho biết `50%`, `95%` và `99%` số request hoàn tất trong thời gian không vượt quá ngưỡng đó. Trung bình cộng (`Average`) rất dễ che giấu thảm họa: nếu `95%` request nhanh `5 ms` nhưng `5%` khách đặt hàng bị treo khóa `2.000 ms`, số trung bình vẫn trông đẹp (`~104 ms`) trong khi `P95/P99` vạch trần ngay điểm nghẽn đuôi!
- **Giải thích & Ví dụ dự án**: Toàn bộ báo cáo của dự án đều báo cáo `P50`, `P95`, `P99` và lấy **trung vị qua 3 lần lặp độc lập** thay vì trung bình hay giá trị tốt nhất.
- **File / Test**: `performance/kaggle_run.py`, `performance/run_phase3_benchmarks.py`.

### Câu 51. Tại sao một hệ thống đạt RPS rất cao vẫn có thể là một hệ thống sai hoặc tệ hơn?
- **Trả lời ngắn**: Có 3 trường hợp RPS cao nhưng vô giá trị hoặc sai: (1) bỏ khóa làm bán vượt tồn kho âm (nhanh nhưng sai dữ liệu); (2) trả lỗi nhanh `500/400` hàng loạt (tốn ít CPU nên RPS vọt lên cực cao nhưng số giao dịch thành công `Biz Ops/s = 0`); hoặc (3) chỉ tính tốc độ nhận job `HTTP 202` vào hàng đợi mà lờ đi tốc độ worker thực sự xử lý xong (`Completed Jobs/s`).
- **Giải thích & Ví dụ dự án**: Vì vậy mọi runner của nhóm đều tách `HTTP RPS` khỏi `Biz Ops/s`, tách `Accepted Jobs/s` (`88.51 jobs/s`) khỏi `Completed Jobs/s` (`20.61 jobs/s` trong `F12`) và chạy kiểm tra bất biến bảo toàn 7 bảng MySQL sau mỗi lần đo.
- **File / Test**: `performance/kaggle_run.py`, `performance/run_release_postfix_verification.py`.

### Câu 52. Tại sao phải tách riêng phản hồi `HTTP 409 Conflict` khỏi tỷ lệ lỗi hệ thống (`System Error Rate`) trong bài tranh mua sản phẩm nóng (`K07`)?
- **Trả lời ngắn**: Khi sản phẩm chỉ có `50` chiếc tồn kho mà hàng nghìn request đặt mua ập tới, `50` request đầu nhận `201 Created` và toàn bộ các request sau **bắt buộc phải nhận `409 Conflict` (hết hàng)**. Nếu gộp `409` vào `System Error Rate`, một hệ thống chống oversell đúng đắn sẽ bị báo sai thành "lỗi 95%", trong khi hệ thống bán khống âm kho lại báo "0% lỗi"!
- **Giải thích & Ví dụ dự án**: `hotspot_locustfile.py` và `kaggle_run.py` tách bạch `K07_BIZ_201_SUCCESS`, `K07_BIZ_409_REJECTED` (`business_rejection_rate_pct`) và lỗi hệ thống thật `5xx`/timeout (`system_error_rate_pct == 0%`).
- **File / Test**: `performance/hotspot_locustfile.py`, `performance/test_kaggle_runner.py`.

### Câu 53. Tại sao trong `BM-P3-01` (Valet Key), thông lượng upload ảnh 256 KB lại giảm từ `76.61` xuống `53.67 uploads/s` dù mẫu thiết kế này được coi là cải tiến lớn?
- **Trả lời ngắn**: Vì với tệp nhỏ `256 KB` chạy trên mạng loopback cục bộ cực nhanh, giao thức Valet Key phải thực hiện **3 chặng HTTP** (`POST upload-intents` → `PUT S3` → `POST complete` kèm copy & đọc magic bytes trên S3) so với `1` request multipart duy nhất. Đổi lại, **băng thông mạng đi qua Spring Boot API giảm tới `-92.9%` (`25.37 MiB` → `1.81 MiB`)**!
- **Giải thích & Ví dụ dự án**: Khi tệp thực tế lớn vài MB qua mạng Internet chậm của người dùng, multipart trực tiếp sẽ giữ chặt thread Tomcat hàng chục giây làm nghẽn cả API đặt hàng, còn Valet Key giải phóng hoàn toàn API.
- **File / Test**: `docs/phase3/benchmark-results.md` (`BM-P3-01`).

### Câu 54. Tại sao ở `Baseline B`, các cột `SQL Queries` và `Cache Hit Ratio` trong báo cáo Kaggle lại ghi `NOT_AVAILABLE` thay vì `0`?
- **Trả lời ngắn**: Vì tại commit lịch sử `Baseline B` (`01c069b...`), hệ thống chưa triển khai `InMemoryProductCache` và chưa có endpoint `/api/internal/telemetry`. Theo nguyên tắc trung thực khoa học, một đại lượng không đo được ở baseline cũ phải ghi `null` / `NOT_AVAILABLE` và không tính `%`, tuyệt đối không điền `0` giả tạo.
- **Giải thích & Ví dụ dự án**: Được kiểm chứng trực tiếp bằng unit test trong `test_kaggle_runner.py`.
- **File / Test**: `performance/kaggle_run.py`, `performance/test_kaggle_runner.py`.

### Câu 55. Tại sao trong `BM-P3-06` (Import CSV `10.000` dòng), Pipeline 5 trạm lại nhanh gấp `26.5x` (`85.39s` xuống `3.22s`)?
- **Trả lời ngắn**: Vì chế độ xử lý từng dòng cũ mở giao dịch và gọi nhiều câu SQL kiểm tra/ghi cho mỗi dòng (tổng cộng **`93.310` câu SQL** cho 10.000 dòng, tốn hàng vạn lượt round-trip TCP và fsync). `ProductImportPipeline` gom theo lô `100` dòng, tra cứu trùng SKU theo tập hợp (`WHERE sku IN (...)`) và chèn batch JDBC với `rewriteBatchedStatements=true` kèm `Savepoint`, kéo tổng số câu SQL xuống chỉ còn **`1.515` câu (`-98.4%`)**.
- **Giải thích & Ví dụ dự án**: Vẫn ghi nhận chính xác `9.000` sản phẩm hợp lệ + `1.000` lỗi theo từng dòng (`100%` khớp đối soát).
- **File / Test**: `ProductImportPipeline.java`, `BM-P3-06`.

### Câu 56. Kết quả benchmark hiện tại của nhóm có chứng minh hệ thống sẵn sàng chịu tải Production quy mô lớn ngoài thực tế không?
- **Trả lời ngắn**: Không tuyên bố tuyệt đối như vậy. Các thực nghiệm chứng minh **quan hệ nhân quả định lượng của từng quyết định kiến trúc và tính đúng đắn dữ liệu dưới tương tranh/sự cố thật** trên MySQL 8.4, RabbitMQ 4 và S3 thật; tuy nhiên môi trường đo là 1 máy chủ Docker / 1 VM Kaggle với độ trễ mạng nội bộ rất thấp và đối tác thanh toán/vận chuyển là simulator.
- **Giải thích & Ví dụ dự án**: Để lên production quy mô lớn thực tế sẽ cần triển khai đa máy chủ vật lý khác vùng lỗi, hệ thống HA tự động cho MySQL Primary/RabbitMQ/S3, TLS mTLS/HTTPS đầu-cuối, bộ giải mã ảnh chuyên sâu và giám sát tập trung Prometheus/Grafana/Tracing phân tán.
- **File / Test**: `README.md` (Mục 7), `docs/phase3/release-acceptance.md`.
