# Báo Cáo Kiểm Thử Tích Hợp, Tương Tranh, Chịu Lỗi & End-to-End (`Phase 3 Verification`)

Tài liệu này tổng hợp toàn bộ chiến lược và bằng chứng kiểm thử đã thực thi trên nhánh `feature/phase3-advanced-architecture` theo Mục XXI của đặc tả Pha 3. Không có bất kỳ bài kiểm thử Pha 1–2 nào bị xóa, vô hiệu hóa hoặc nới lỏng assertion.

---

## 1. Kiểm thử Đơn vị & Kiến trúc (`Unit & ArchUnit Tests`)

Chạy qua `./mvnw -B --no-transfer-progress verify`:

| Nhóm kiểm thử | Lớp kiểm thử tiêu biểu | Nội dung bảo chứng | Kết quả |
|---|---|---|---|
| **Ràng buộc Clean Architecture** | `ArchitectureTest` (`6` quy tắc ArchUnit) | `domain` không phụ thuộc framework/infrastructure/API; `application` chỉ phụ thuộc `domain` và `java..`; `application.port` độc lập với `application.service`; `api` và `infrastructure` không phụ thuộc chéo hoặc phụ thuộc `config`; các gói `infrastructure.persistence.*` không có chu trình phụ thuộc. | `PASS_LOCAL` (`6/6`) |
| **Bất biến Domain & Idempotency** | `ProductTest`, `OrderServiceTest`, `OrderCommandServiceTest`, `OrderRequestFingerprintTest` | Kiểm tra giá/tồn kho không âm, máy trạng thái đơn hàng (`PENDING` → `CONFIRMED` → `SHIPPING` → `COMPLETED` / `CANCELLED`), băm dấu vân tay `Idempotency-Key` phát hiện xung đột payload (`409`). | `PASS_LOCAL` |
| **Pipeline CSV 5 Trạm (Pipes & Filters)** | `ProductImportPipelineTest`, `BackgroundJobOwnershipAndFencingIT` | Tách và kiểm chứng độc lập 5 filter, giao dịch từng lô có rào chắn `claim_token`, JDBC `Savepoint` khi va chạm SKU, thay thế lỗi dòng theo dải dòng (`replaceRowErrorsInLineRange`) và chống nhân bản `OPENING_BALANCE` khi phục hồi. | `PASS_LOCAL` |
| **Ký số S3 SigV4, Valet Key & Bảo mật Production** | `S3SigV4SignerTest`, `ValetKeyProductImageApiIT`, `ProductionProfileSecurityAndCrossPatternIT` | Vector chữ ký AWS SigV4, từ chối giả mạo đuôi tệp (magic-byte inspection), an toàn khi 2 luồng gọi `complete` đồng thời, kiểm soát quyền sở hữu upload/job/order và xác nhận tắt toàn bộ 4 controller benchmark ở production profile mặc định. | `PASS_LOCAL` |
| **Hợp đồng OpenAPI & Scripts Hạ tầng** | `scripts/test_openapi.py`, `test_waf_proxy.py`, `test_telemetry_sidecar.py`, `test_mysql_init_scripts.py`, `test_verify_gateway_and_cluster.py`, `performance/test_architecture_benchmarks.py`, `performance/test_kaggle_runner.py` | Đối chiếu chính xác `77` REST operations giữa `*Controller.java` và `docs/openapi.json`; kiểm tra `0%` false positive tiếng Việt trên WAF; xoay vòng log Sidecar; an toàn khởi tạo MySQL GTID Replica và bộ runner Kaggle `K01`..`K10`. | `PASS_LOCAL` (`67/67` Python tests: `54` scripts + `13` performance) |
| **Hợp đồng Frontend & BFF** | `frontend/tests/bff.test.mjs`, `frontend/tests/checkoutKey.test.mjs` | Kiểm chứng 4 BFF routes (`storefront`, `order-detail`, `overview`, `operations-overview`) xử lý timeout `504`, HTML lỗi `502`, suy giảm từng phần và bảo toàn `Idempotency-Key` khi retry mạng. | `PASS_LOCAL` (`7/7` Node tests) |

---

## 2. Kiểm thử Tích hợp Hạ tầng Thật & Tương tranh (`Integration & Concurrency Tests`)

| Thành phần tích hợp | Bài kiểm thử / Script thực thi | Kịch bản tương tranh & toàn vẹn dữ liệu được kiểm chứng | Kết quả |
|---|---|---|---|
| **MySQL 8.4 Locking, Cart/Checkout & Leased Jobs** | `CartAndCheckoutConcurrencyIT`, `MySqlConcurrencyIT`, `MySqlCheckoutConcurrencyIT`, `MySqlBackgroundJobConcurrencyIT` | Tranh chấp 100 khách / 10 tồn & 2 khách / 1 tồn, checkout đồng thời với `put`/`remove`/`clear` giỏ hàng dưới `CustomerCommandLock`, hủy đơn đồng thời không hoàn kho hai lần, 2 HikariCP pools tranh claim cùng một Background Job trên MySQL 8.4 thật chỉ 1 worker được thực thi. | `PASS_LOCAL` (`8/8` MySQL-specific ITs) |
| **RabbitMQ 4.0 + Transactional Outbox + Email Recovery + DLQ** | `OutboxAndNotificationApiIT`, `DurableJobDispatchOutboxIT`, `EmailDeliveryCrashAndRecoveryIT`, `RealRabbitMqPubSubOutboxIT` | Ghi nguyên tử Order/Job + Outbox; crash sau khi provider nhận email nhưng trước ACK không làm mất hoặc nhân đôi email khi redeliver (`NOTIF-EMAIL-{eventId}`); RabbitMQ sập lúc đặt hàng/tạo job rồi khôi phục vẫn phát bù đủ; poison message đẩy sang `.dlq` kèm xác nhận phát và redrive an toàn. | `PASS_LOCAL` |
| **S3 Object Storage (`pgsty/silo`)** | `ValetKeyProductImageApiIT`, `RealS3ValetKeyIT`, `ProductionProfileSecurityAndCrossPatternIT` | Presigned `PUT` trực tiếp lên S3, chặn truy cập chéo bucket/key, hết hạn URL, xác minh magic bytes PNG/JPEG/WEBP, khử đua `complete` đồng thời và dọn dẹp phiên `PENDING` quá hạn nguyên tử. | `PASS_LOCAL` |
| **Competing Workers + Leased Ownership + Fencing + Claim Check** | `BackgroundJobOwnershipAndFencingIT`, `DurableJobDispatchOutboxIT`, `RealRabbitMqJobsAndPipelineIT`, `BackgroundJobAndPipelineApiIT` | Chặn tuyệt đối duplicate delivery khi job đang `RUNNING` còn lease (dùng `CountDownLatch` chồng thời gian thật); worker hết hạn lease bị chặn ghi đè bởi `claim_token` (`LostJobOwnershipException`); sweeper tự phục hồi job treo từ worker crash và phát lại qua Outbox mà không tạo bút toán kho trùng. | `PASS_LOCAL` |
| **External Provider Simulator + ACL + Crash Recovery + Quota Partitioning** | `ExternalIntegrationResilienceApiIT`, `EmailDeliveryCrashAndRecoveryIT`, `HealthThrottlingAndRateLimitApiIT`, `ProductionProfileSecurityAndCrossPatternIT` | Phục hồi thanh toán `PENDING` quá hạn bằng đối soát trước khi gửi lại đúng intent gốc; từ chối `409` khi đổi payload cùng khóa trên simulator; lưu bền vững trạng thái simulator qua restart (`SIMULATOR_STATE_FILE`); giải phóng `shipment_requests` chỉ khi carrier xác nhận `404`; chia hạn ngạch `18 req/s` cho `4` competing workers giữ tổng lưu lượng `<= 20 req/s`. | `PASS_LOCAL` |
| **Multi-Instance Stateless LB & Cross-Instance Cache** | `MultiInstanceCoordinationAndCacheIT`, `BM-P3-12` (3 API containers thật) | Round-robin không sticky session qua `api-1`, `api-2`, `api-3`; 9 luồng tranh 1 sản phẩm cuối qua 3 node (`1` đơn thành công, `8` phản hồi `409`, `0` oversell); gửi cùng `Idempotency-Key` xuyên 3 node chỉ tạo `1` đơn; cập nhật sản phẩm ở `api-1` phát sự kiện RabbitMQ xóa cache ở `api-2`, `api-3` trong `~202 ms` (`0` stale reads). | `PASS` |
| **CQRS Read Model & Reconciliation** | `SalesProjectionCqrsApiIT`, `BM-P3-13` (`15.001` đơn trên MySQL 8.4 + RabbitMQ) | Cộng dồn sự kiện vòng đời đơn hàng, miễn nhiễm sự kiện trùng (không cộng doanh thu hai lần), xử lý hủy đơn, xử lý sự kiện đến ngược thứ tự (`OrderCancelled v=5` trước `OrderCreated v=1`), tái lập nguyên tử (`POST /api/admin/dashboard/projections/rebuild`) khớp `100%` với SQL trực tiếp. | `PASS` |

---

## 3. Ma trận Kiểm thử Chịu lỗi (`Failure Injection Matrix` — Mục XXI.5)

| Thành phần gặp sự cố | Kịch bản tiêm lỗi thực tế | Hành vi hệ thống quan sát được | Bằng chứng kiểm chứng | Trạng thái |
|---|---|---|---|---|
| **RabbitMQ Broker ngừng hoạt động** | Dừng container/kết nối RabbitMQ khi khách hàng đặt hàng; khởi động lại sau đó | Giao dịch đặt hàng vẫn commit thành công vào MySQL kèm dòng `outbox_events (PENDING)`; readiness API vẫn `UP` trong ngưỡng backlog an toàn; khi RabbitMQ sống lại, Outbox Publisher tự phát bù đủ sự kiện. | `RealRabbitMqPubSubOutboxIT`, `HealthThrottlingAndRateLimitApiIT` | `PASS` |
| **Notification Consumer tạm dừng** | Tắt listener thông báo trong khi phát hàng loạt đơn mới, sau đó bật lại | Tin nhắn bền vững nằm chờ trong queue `store.notification` và được tiêu thụ đầy đủ, đúng thứ tự khi consumer chạy lại. | `RealRabbitMqPubSubOutboxIT` | `PASS` |
| **Poison Message (dữ liệu hỏng/lỗi lặp)** | Đẩy message lỗi không thể xử lý quá `maxConsumerAttempts=3` | Consumer từ chối không requeue vô hạn; broker chuyển thẳng sang `store.notification.dlq` mà không chặn các tin nhắn hợp lệ phía sau; Admin xem và redrive được. | `RealRabbitMqPubSubOutboxIT` | `PASS` |
| **S3 Object Storage ngừng hoạt động** | Tắt/chặn kết nối S3 khi gọi upload ảnh | API upload trả lỗi rõ ràng, không tạo bản ghi ảnh hỏng; toàn bộ luồng duyệt sản phẩm và checkout đơn hàng tiếp tục hoạt động bình thường. | `ValetKeyProductImageApiIT`, `SystemHealthProbeService` | `PASS` |
| **Shipping Provider chậm / lỗi 500** | Cấu hình `provider-simulator` trả `HTTP 500` hoặc trễ `650–950 ms` | Bulkhead giới hạn tối đa số luồng chờ vận chuyển; sau ngưỡng lỗi, Circuit Breaker mở (`OPEN`) trả `503` tức thì (`< 5 ms`), UI hiển thị `provider-degraded-banner`, luồng đặt hàng cốt lõi không bị ảnh hưởng. | `ExternalIntegrationResilienceApiIT`, `BM-P3-07`, `BM-P3-08`, `phase3-advanced.spec.ts` | `PASS` |
| **Payment Provider timeout mạng bất định** | Cấu hình `provider-simulator` xử lý trừ tiền nhưng giữ kết nối quá `readTimeout` | Giao dịch chuyển sang trạng thái `UNKNOWN` (tuyệt đối không tự tạo mã giao dịch mới để retry mù); gọi API/nút `Đối soát trạng thái thanh toán` đồng bộ đúng kết quả `CONFIRMED` với `1` lần trừ tiền duy nhất. | `ExternalIntegrationResilienceApiIT` | `PASS` |
| **MySQL Replica dừng SQL thread / trễ lag** | Chạy `STOP REPLICA SQL_THREAD` hoặc vượt ngưỡng `maxLagSeconds` | `ReplicaHealthMonitor` đánh dấu replica không đủ điều kiện đọc và tự động định tuyến truy vấn `EVENTUAL` về Primary an toàn; chỉ fallback cho lỗi hạ tầng truy cập dữ liệu, không che giấu lỗi SQL/lập trình. | `ReadWriteRoutingDataSourceIT`, `scripts/verify_gateway_and_cluster.py` | `PASS` |
| **MySQL Primary không khả dụng** | Ngắt kết nối Primary DB | Mọi giao dịch ghi thất bại tường minh, không bao giờ chuyển giao dịch ghi sang Replica (`super_read_only=ON`); `/api/internal/health/ready` trả `503`. | `ReadWriteRoutingDataSourceIT`, `HealthThrottlingAndRateLimitApiIT` | `PASS` |
| **Một API Instance bị dừng đột ngột** | Chạy `docker stop api-2` giữa luồng tải qua Nginx Load Balancer | Nginx phát hiện lỗi kết nối thụ động (`max_fails=2 fail_timeout=5s`) và chuyển toàn bộ lưu lượng còn lại sang `api-1` và `api-3` mà không mất phiên JWT hay tạo đơn trùng. | `BM-P3-12` (`bm_p3_12_horizontal_scaling.json`) | `PASS` |
| **Background Worker chết giữa chừng hoặc nhận message trùng** | Hai worker cùng nhận `JobClaimCheckMessage` chồng thời gian (`CountDownLatch`), hoặc worker A sập khi đã commit 1 lô CSV để lại job `RUNNING` hết hạn lease | Worker B bị từ chối claim khi lease của A còn hiệu lực; khi A sập và hết hạn lease, sweeper thu hồi job + phát lại qua Outbox để B hoàn tất phần còn lại mà không chèn trùng sản phẩm hay `OPENING_BALANCE`; nếu A tỉnh dậy muộn, mọi cập nhật của A đều bị chặn bởi `claim_token`. | `BackgroundJobOwnershipAndFencingIT`, `MySqlBackgroundJobConcurrencyIT`, `RealRabbitMqJobsAndPipelineIT` | `PASS_LOCAL` |
| **Telemetry Sidecar dừng hoạt động** | Dừng container `telemetry-sidecar` | Ứng dụng Spring Boot hoàn toàn không phụ thuộc chiều ngược lại vào Sidecar, tiếp tục phục vụ `100%` lưu lượng nghiệp vụ. | `scripts/verify_gateway_and_cluster.py` | `PASS` |

---

## 4. Kiểm thử Trình duyệt Đầu-Cuối (`Playwright E2E` qua Nginx Gateway — Mục XXI.6)

Bộ kiểm thử Playwright (`frontend/e2e/store.spec.ts` và `frontend/e2e/phase3-advanced.spec.ts`) chạy trình duyệt thật đi xuyên qua **Nginx Gatekeeper/Gateway** (không mở cổng trực tiếp tới Backend hay MySQL):

1. **`store.spec.ts` (`2` kịch bản — Bảo toàn & mở rộng E2E Pha 2)**:
   - Hành trình đầy đủ khách hàng + quản trị viên: đăng ký/đăng nhập, tìm kiếm danh mục, giỏ hàng, checkout, hủy đơn `PENDING`, retry cùng `Idempotency-Key` không tạo đơn trùng, chặn RBAC `403` trên API & BFF quản trị, Admin xem cảnh báo tồn kho thấp BFF và cập nhật trạng thái đơn.
   - Quản lý lịch sử kho & Responsive Viewports: kiểm chứng chuyển trang lịch sử xuất nhập kho (`Trang 1 / 2` → `Trang 2 / 2`), lọc theo loại biến động (`ADJUSTMENT_OUT` / `Tất cả`) và hiển thị tương thích trên Mobile (`375×812`), Tablet (`768×1024`) và Desktop (`1280×800`).
2. **`phase3-advanced.spec.ts` (`2` kịch bản với `E2E_PHASE3_FULL=true` — Nghiệm thu toàn stack Pha 3)**:
   - Kiểm tra chống IDOR/chiếm quyền sở hữu đơn hàng giữa hai khách hàng (`Alice` vs `Bob` → `404` trên cả `/api/orders/{id}` và `/bff/customer/order-detail`).
   - Admin xem bảng **CQRS Read Model Projection** (`cqrs-projection-panel`) kèm thông báo `Eventual Consistency`, bấm nút **Đối soát / Tái lập Projection** (`rebuild-projection-btn`) và xem bảng **Giám sát vận hành kiến trúc BFF** (`admin-operations-overview`).
   - Admin tải ảnh PNG hợp lệ trực tiếp lên S3 qua **Valet Key** (`ProductImageManagerModal` → `VERIFIED`); khách hàng mở trang chi tiết sản phẩm thấy ảnh hiển thị thực tế (`img.complete && img.naturalWidth > 0`).
   - Admin gửi tác vụ **Import CSV** và **Xuất báo cáo doanh thu** bất đồng bộ trên `/admin/jobs`; worker hoàn tất job (`SUCCEEDED`), sản phẩm CSV xuất hiện trên catalog và liên kết tải báo cáo CSV ký trước từ S3 trả dữ liệu hợp lệ (`HTTP 200`).
   - Khách hàng đặt hàng qua UI → sự kiện đi qua **Transactional Outbox + RabbitMQ** → **Chuông thông báo** (`notification-bell-button`) hiển thị thông báo đơn hàng mới.
   - Khách hàng thực hiện **Thanh toán trực tuyến thử nghiệm** (`CONFIRMED`) và **Tạo vận đơn hãng vận chuyển** (mã vận đơn + phí VC) qua Outbound Ambassador + ACL; khi tiêm lỗi sập hãng vận chuyển để mở **Circuit Breaker**, giao diện đơn hàng hiển thị rõ băng rôn cảnh báo suy giảm (`provider-degraded-banner`) mà không báo thành công giả.
