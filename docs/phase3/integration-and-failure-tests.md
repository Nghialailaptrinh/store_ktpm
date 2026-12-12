# Báo Cáo Kiểm Thử Tích Hợp, Tương Tranh, Chịu Lỗi & End-to-End (`Phase 3 Verification`)

Tài liệu này tổng hợp toàn bộ chiến lược và bằng chứng kiểm thử đã thực thi trên nhánh `feature/phase3-advanced-architecture` theo Mục XXI của đặc tả Pha 3. Không có bất kỳ bài kiểm thử Pha 1–2 nào bị xóa, vô hiệu hóa hoặc nới lỏng assertion.

---

## 1. Kiểm thử Đơn vị & Kiến trúc (`Unit & ArchUnit Tests`)

Chạy qua `./mvnw -B --no-transfer-progress verify`:

| Nhóm kiểm thử | Lớp kiểm thử tiêu biểu | Nội dung bảo chứng | Kết quả |
|---|---|---|---|
| **Ràng buộc Clean Architecture** | `ArchitectureTest` (`4` quy tắc ArchUnit) | `domain` không phụ thuộc framework/infrastructure/API; `application` không phụ thuộc `infrastructure` hoặc `api`; ArchUnit kiểm tra chiều phụ thuộc giữa các tầng; ranh giới giữa các module nghiệp vụ còn cần xác minh; DTO đối tác ngoài và entity JPA không rò rỉ vào `domain`. | `PASS` (`4/4`) |
| **Bất biến Domain & Idempotency** | `ProductTest`, `OrderServiceTest`, `OrderCommandServiceTest`, `OrderRequestFingerprintTest` | Kiểm tra giá/tồn kho không âm, máy trạng thái đơn hàng (`PENDING` → `CONFIRMED` → `SHIPPING` → `COMPLETED` / `CANCELLED`), băm dấu vân tay `Idempotency-Key` phát hiện xung đột payload (`409`). | `PASS` |
| **Pipeline CSV 5 Trạm (Pipes & Filters)** | `ProductImportPipelineTest` | Tách và kiểm chứng độc lập 5 filter: phân tích cú pháp CSV có dấu ngoặc kép/UTF-8, kiểm tra hợp lệ giá/số lượng, chuẩn hóa SKU, khử trùng lặp nội bộ tệp + DB theo lô và ghi bút toán `OPENING_BALANCE`. | `PASS` |
| **Ký số S3 SigV4 & Valet Key** | `S3SigV4SignerTest`, `ValetKeyProductImageApiIT` | Tạo URL ký trước khóa chặt `HTTP method`, `objectKey`, `expiresInSeconds`; từ chối giả mạo đuôi tệp (magic-byte inspection), kiểm soát quyền sở hữu avatar và RBAC ảnh sản phẩm. | `PASS` |
| **Hợp đồng OpenAPI & Scripts Hạ tầng** | `scripts/test_openapi.py`, `test_waf_proxy.py`, `test_telemetry_sidecar.py`, `test_mysql_init_scripts.py`, `test_verify_gateway_and_cluster.py`, `performance/test_architecture_benchmarks.py` | Đối chiếu chính xác `75` REST operations giữa `*Controller.java` và `docs/openapi.json`; kiểm tra `0%` false positive tiếng Việt trên WAF; kiểm tra xoay vòng log Sidecar và an toàn khởi tạo MySQL GTID Replica. | `PASS` (`64/64` Python tests) |
| **Hợp đồng Frontend & BFF** | `frontend/tests/bff.test.mjs`, `checkoutIdempotency.test.mjs`, `clientBaseUrl.test.mjs` | Kiểm chứng 4 BFF routes (`storefront`, `order-detail`, `overview`, `operations-overview`) xử lý timeout `504`, HTML lỗi `502`, suy giảm từng phần và bảo toàn `Idempotency-Key` khi retry mạng. | `PASS` (`7/7` Node tests) |

---

## 2. Kiểm thử Tích hợp Hạ tầng Thật & Tương tranh (`Integration & Concurrency Tests`)

| Thành phần tích hợp | Bài kiểm thử / Script thực thi | Kịch bản tương tranh & toàn vẹn dữ liệu được kiểm chứng | Kết quả |
|---|---|---|---|
| **MySQL 8.4 Locking & Cart/Checkout Race** | `CartAndCheckoutConcurrencyIT`, `MySqlConcurrencyIT`, `MySqlCheckoutConcurrencyIT` | Tranh chấp sản phẩm tồn kho `= 1`, checkout đồng thời với `put`/`remove`/`clear` giỏ hàng dưới `CustomerCommandLock`, hủy đơn đồng thời không hoàn kho hai lần, rollback trọn vẹn khi lỗi giữa chừng. | `PASS` |
| **RabbitMQ 4.0 + Transactional Outbox + DLQ** | `OutboxAndNotificationApiIT`, `RealRabbitMqPubSubOutboxIT` (`12` kịch bản) | Ghi nguyên tử Order + Outbox; rollback đơn lỗi không phát sự kiện ma; RabbitMQ sập lúc đặt hàng rồi khôi phục vẫn giao đủ sự kiện; phát lại trùng message không nhân bản thông báo; sự kiện sai thứ tự (`v=5` trước `v=1`) không ghi đè lùi trạng thái; poison message đẩy sang `.dlq` và Admin redrive thành công. | `PASS` |
| **S3 Object Storage (`pgsty/silo`)** | `ValetKeyProductImageApiIT`, `RealS3ValetKeyIT`, `BM-P3-01` | Presigned `PUT` trực tiếp lên S3, chặn truy cập chéo bucket/key, hết hạn URL, xác minh magic bytes PNG/JPEG/WEBP, dọn dẹp phiên `PENDING` quá hạn bằng conditional claim nguyên tử. | `PASS` |
| **Competing Workers + Priority Queue + Claim Check** | `BackgroundJobAndPipelineApiIT`, `BM-P3-03`..`06` | Xếp hàng `202 Accepted`, cô lập ưu tiên `HIGH`/`NORMAL`/`LOW` không gây starvation, nhiều worker cạnh tranh `prefetch=1` không chạy trùng job, hủy job đang `QUEUED`, lưu CSV đầu vào & báo cáo đầu ra qua S3 Claim Check. | `PASS` |
| **External Provider Simulator + ACL + Resilience4j + Ambassador** | `ExternalIntegrationResilienceApiIT`, `HealthThrottlingAndRateLimitApiIT`, `BM-P3-07`..`10` | Dịch thuật mô hình qua ACL; Retry có trần; Circuit Breaker chuyển đủ `CLOSED` → `OPEN` → `HALF_OPEN` → `CLOSED`; Semaphore Bulkhead ngăn sập dây chuyền; thanh toán timeout chuyển `UNKNOWN` và đối soát idempotent không trừ tiền trùng; Outbound Rate Limiter giữ `0` lỗi `429`; Ambassador tiêm `X-Provider-Api-Key` và chặn đường dẫn lạ `403`. | `PASS` |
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
| **Background Worker gặp lỗi / khởi động lại** | Khởi động lại worker hoặc gửi lại thông điệp job đã xử lý | Kiểm tra trạng thái job nguyên tử trong `background_jobs` + khóa idempotency bảo đảm không thực thi lặp hoặc ghi đè kết quả job đã `SUCCEEDED`. | `BackgroundJobAndPipelineApiIT` | `PASS` |
| **Telemetry Sidecar dừng hoạt động** | Dừng container `telemetry-sidecar` | Ứng dụng Spring Boot hoàn toàn không phụ thuộc chiều ngược lại vào Sidecar, tiếp tục phục vụ `100%` lưu lượng nghiệp vụ. | `scripts/verify_gateway_and_cluster.py` | `PASS` |

---

## 4. Kiểm thử Trình duyệt Đầu-Cuối (`Playwright E2E` qua Nginx Gateway — Mục XXI.6)

Bộ kiểm thử Playwright (`frontend/e2e/store.spec.ts` và `frontend/e2e/phase3-advanced.spec.ts`) chạy trình duyệt thật đi xuyên qua **Nginx Gatekeeper/Gateway** (không mở cổng trực tiếp tới Backend hay MySQL):

1. **`store.spec.ts` (Bảo toàn toàn bộ E2E Pha 2)**: Đăng ký/đăng nhập khách hàng, tìm kiếm danh mục, thêm giỏ hàng, thanh toán, hủy đơn `PENDING`, thử lại thanh toán với cùng `Idempotency-Key` không tạo đơn trùng, chặn RBAC `403` trên API & BFF quản trị, đăng nhập Admin xem cảnh báo tồn kho thấp BFF và cập nhật trạng thái đơn.
2. **`phase3-advanced.spec.ts` (Mở rộng đầy đủ nghiệm thu Pha 3)**:
   - Kiểm tra chống IDOR/chiếm quyền sở hữu đơn hàng giữa hai khách hàng (`Alice` vs `Bob` → `404` trên cả `/api/orders/{id}` và `/bff/customer/order-detail`).
   - Admin xem bảng **CQRS Read Model Projection** (`cqrs-projection-panel`) kèm thông báo `Eventual Consistency`, bấm nút **Đối soát / Tái lập Projection** (`rebuild-projection-btn`) và xem bảng **Giám sát vận hành kiến trúc BFF** (`admin-operations-overview`).
   - Admin tải ảnh PNG hợp lệ trực tiếp lên S3 qua **Valet Key** (`ProductImageManagerModal` → `VERIFIED`); khách hàng mở trang chi tiết sản phẩm thấy ảnh hiển thị thực tế (`img.complete && img.naturalWidth > 0`).
   - Admin gửi tác vụ **Import CSV** và **Xuất báo cáo doanh thu** bất đồng bộ trên `/admin/jobs`; worker hoàn tất job (`SUCCEEDED`), sản phẩm CSV xuất hiện trên catalog và liên kết tải báo cáo CSV ký trước từ S3 trả dữ liệu hợp lệ (`HTTP 200`).
   - Khách hàng đặt hàng qua UI → sự kiện đi qua **Transactional Outbox + RabbitMQ** → **Chuông thông báo** (`notification-bell-button`) hiển thị thông báo đơn hàng mới.
   - Khách hàng thực hiện **Thanh toán trực tuyến thử nghiệm** (`CONFIRMED`) và **Tạo vận đơn hãng vận chuyển** (mã vận đơn + phí VC) qua Outbound Ambassador + ACL; khi tiêm lỗi sập hãng vận chuyển để mở **Circuit Breaker**, giao diện đơn hàng hiển thị rõ băng rôn cảnh báo suy giảm (`provider-degraded-banner`) mà không báo thành công giả.
