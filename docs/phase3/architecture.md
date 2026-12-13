# Kiến Trúc Hệ Thống Pha 3 — Store KTPM (`Advanced Software Architecture`)

> **Bộ sơ đồ kiến trúc & sequence chuẩn hóa (`D01`–`D15`)**: Xem đầy đủ 15 sơ đồ Mermaid đối chiếu trực tiếp mã nguồn và Docker Compose tại [`docs/diagrams/README.md`](../diagrams/README.md) cùng cẩm nang giải thích 30 mẫu kiến trúc tại [`docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](../handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md).

## 1. Tổng quan tiến hóa kiến trúc (Trước và Sau Pha 3)

### 1.1. Kiến trúc Baseline cuối Pha 2 (`f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`)
Cuối Pha 2, hệ thống đã ổn định trên nền **Clean Architecture + Modular Monolith** (Java 21, Spring Boot 3.5, MySQL 8.4, Next.js 16, Nginx):
- **Biên bảo mật & điều hướng**: Nginx đóng vai trò Gatekeeper + API Gateway (`/api/*` → Spring Boot, `/bff/*` và `/*` → Next.js), kết hợp Customer BFF (`/bff/customer/storefront`) và Admin BFF (`/bff/admin/overview`).
- **Tính đúng đắn giao dịch & phân tải đọc**: Pessimistic Locking theo thứ tự khóa nhất quán (`CustomerCommandLock` → `ProductRepository.findAllByIdsForUpdate`), `Idempotency-Key` lưu DB, In-memory Cache-Aside cho Catalog và MySQL Primary–Replica GTID Replication với `ReadWriteRoutingDataSource` + `ReplicaHealthMonitor`.
- **Giới hạn còn tồn tại sau Pha 2**:
  1. Toàn bộ luồng tải tệp nhị phân hoặc báo cáo lớn nếu đi qua JVM sẽ chiếm băng thông, bộ nhớ và thread pool của API giao dịch.
  2. Tác vụ phụ sau đặt hàng (thông báo, kiểm toán, cập nhật thống kê) gắn chặt đồng bộ vào luồng request hoặc chưa có event backbone bền vững.
  3. Chưa có hàng đợi điều hòa tải, phân mức ưu tiên và pipeline xử lý lô cho các tác vụ quản trị nặng (import danh mục CSV 10.000 dòng, kết xuất báo cáo).
  4. Tích hợp dịch vụ bên ngoài (cổng thanh toán, hãng vận chuyển, nhà cung cấp email, hệ thống đơn hàng cũ) chưa có Anti-Corruption Layer, Outbound Ambassador, Retry/Circuit Breaker/Bulkhead hay điều tốc quota outbound.
  5. Chưa kiểm chứng mở rộng ngang nhiều API instance đồng thời giữ nhất quán local cache, và truy vấn thống kê sâu trên bảng giao dịch lớn (`15.000+` đơn, `45.000+` dòng chi tiết) phải quét hàng chục nghìn dòng InnoDB mỗi lượt.

### 1.2. Kiến trúc tổng thể thực tế sau Pha 3

```text
                        CUSTOMER / ADMIN BROWSER
                                   |
               [ Layer-7 WAF (compose.waf.yaml, tùy chọn) ]
                                   |
                 NGINX GATEKEEPER + API GATEWAY + LB
          (Request Filtering, Rate Limit, Correlation ID, Routing)
                     /                           \
                    v                             v
         NEXT.JS UI + BFF LAYER          STATELESS SPRING BOOT API (1..N)
     - /bff/customer/storefront           (Clean Modular Monolith: User,
     - /bff/customer/order-detail          Catalog, Cart/Order/Inventory)
     - /bff/admin/overview               - LoadAwareThrottlingFilter (Hysteresis)
     - /bff/admin/operations-overview    - Per-Instance Telemetry Sidecar
                                                  |
        +-----------------------------------------+-----------------------------------------+
        |                                         |                                         |
        v                                         v                                         v
  S3 OBJECT STORAGE                    TRANSACTIONAL OUTBOX                       PROVIDER PORTS & ACL
  (pgsty/silo S3 API)                  + RABBITMQ 4.0 BROKER                  (Shipping / Payment / Email /
  - Valet Key Presigned PUT/GET        - Exchange: store.events (topic)        Legacy Order Translators)
  - Staging -> Magic-Byte Verify       - DLX: store.events.dlx (direct)                     |
    -> Verified Bucket                 - Subscribers (Manual ACK + Dedup):     RESILIENCE4J + RATE LIMITER
  - Claim Check cho CSV & Report         * store.notification (+.dlq)         (Retry -> CircuitBreaker ->
                                         * store.analytics -> CQRS Read Model  Semaphore Bulkhead -> Smooth
                                         * store.shipping / store.audit        Micro-Cycle Email Limiter)
                                         * store.cache.invalidate.<inst>.*                  |
                                       - Priority Job Queues (prefetch=1):       NGINX OUTBOUND AMBASSADOR
                                         * store.jobs.high / normal / low     (Credential Injection, Allowlist,
                                         * Competing Job Worker Containers     Keepalive Pool, Timeout Guard)
                                         * 5-Stage CSV Pipes & Filters                      |
                                                  |                                         v
                                                  v                           EXTERNAL PROVIDER SIMULATOR
                                     READ/WRITE ROUTING DATASOURCE            (Payment / Shipping / Email /
                                    /                             \                Legacy Order System)
                                   v                               v
                         MYSQL 8.4 PRIMARY               MYSQL 8.4 GTID REPLICA
                    (Authoritative Write Model +         (Eventual-Consistency Reads
                     Outbox + CQRS Projections)           Guarded by Lag/Thread Probe)
```

---

## 2. Phân tách trách nhiệm theo Clean Architecture

Toàn bộ mã nguồn giữ nguyên kiến trúc **Modular Monolith tuân thủ Clean Architecture**, được kiểm chứng tự động bởi `ArchitectureTest` (ArchUnit):

| Tầng | Package gốc | Trách nhiệm chính | Quy tắc phụ thuộc bắt buộc |
|---|---|---|---|
| **Domain** | `vn.edu.sales.domain.*` | Thực thể nghiệp vụ (`Product`, `Order`, `OrderItem`, `User`, `PaymentRecord`, `Shipment`, `BackgroundJob`, `ProductImage`, `DomainEventEnvelope`), bất biến tiền tệ/tồn kho, máy trạng thái đơn hàng. | **Không** phụ thuộc Spring, JPA/JDBC, RabbitMQ, S3/MinIO, Resilience4j hay DTO đối tác ngoài. |
| **Application** | `vn.edu.sales.application.*` | Use-case services (`OrderCommandService`, `OrderService`, `CartService`, `ProductService`, `ProductImageService`, `NotificationService`, `BackgroundJobService`, `ProductImportPipeline`, `OrderIntegrationService`, `AdminDashboardQueryService`) và các Inbound/Outbound Ports (`port.out.*`). | Chỉ phụ thuộc `domain`; giao tiếp hạ tầng thông qua interface Port rõ trách nhiệm. |
| **Infrastructure** | `vn.edu.sales.infrastructure.*` | Triển khai kỹ thuật cho các Port: `persistence.*` (JPA/JDBC, Routing DataSource, Outbox, CQRS Projection), `storage.*` (`MinioObjectStorageAdapter`, `S3SigV4Signer`), `messaging.*` (`RabbitMessagingCoordinator`, `RabbitJobWorkerCoordinator`, Subscribers), `integration.*` (ACL Adapters, `ProviderResilienceCoordinator`), `security.*` (JWT, Rate Limiter, `LoadAwareThrottlingFilter`). | Thực thi interface của `application.port.out`; không rò rỉ kiểu dữ liệu hạ tầng ngược lên Domain/Application. |
| **Presentation / API** | `vn.edu.sales.api.*` | REST Controllers (`77` operations chuẩn hóa theo `docs/openapi.json`), kiểm tra đầu vào Bean Validation và ánh xạ lỗi thống nhất `ApiError` (`ApiExceptionHandler`). | Gọi Application Services; không chứa logic giao dịch hay SQL trực tiếp. |
| **Configuration** | `vn.edu.sales.config.*` | Khởi tạo và nối dây Dependency Injection (`ApplicationBeanConfig`, `SecurityConfig`, `DataSourceClusterConfig`, `ObjectStorageConfig`, `RabbitMessagingConfig`, `BackgroundJobConfig`, `ExternalIntegrationConfig`). | Nơi duy nhất lắp ghép Adapter cụ thể vào Application Service theo cấu hình môi trường. |

> **Công bố trung thực về ranh giới Modular Monolith**: `ArchitectureTest` (`6` quy tắc ArchUnit) cưỡng chế chặt chẽ chiều phụ thuộc giữa các tầng (`domain`, `application`, `infrastructure`, `api`, `config`), sự độc lập giữa `application.port` và `application.service`, và tính phi chu trình giữa các gói `infrastructure.persistence.*`. Trong cùng artifact Modular Monolith, các use-case service chia sẻ chung gói `application.port.out` và `domain.model` thay vì tách thành nhiều Maven artifact riêng biệt.

---

## 3. Mô hình dữ liệu và chuỗi Migration Flyway (`V1` → `V11`)

Nguyên tắc bất biến: toàn bộ migration lịch sử `V1`..`V10` được giữ nguyên tuyệt đối; mỗi đợt bổ sung schema tạo đúng một migration mới, tương thích cả **MySQL 8.4** và **H2 MySQL-mode**:

| Migration | Bảng dữ liệu | Ràng buộc toàn vẹn & Index trọng yếu | Chính sách vòng đời / đối soát |
|---|---|---|---|
| `V1`..`V4` | `users`, `products`, `orders`, `order_items`, `cart_items`, `inventory_movements`, `order_idempotency` | Khóa ngoại đầy đủ, `uk_order_idempotency_scope (user_id, operation, idempotency_key)`, composite index tìm kiếm & phân trang. | Nguồn sự thật giao dịch chính thức (Write Model). |
| `V5__product_images_and_upload_sessions.sql` | `upload_sessions`, `product_images`, `user_avatars` | `idx_upload_sessions_status_expires (status, expires_at)`, `idx_product_images_product_order (product_id, display_order)`. | Lưu `object_key` bền vững (không lưu presigned URL có hạn); worker quét thu hồi phiên `PENDING` quá hạn bằng claim nguyên tử `WHERE status='PENDING'`. |
| `V6__outbox_events_and_notifications.sql` | `outbox_events`, `processed_events`, `consumer_aggregate_versions`, `notifications`, `activity_audit_logs` | `PRIMARY KEY (consumer_name, event_id)` trên `processed_events`; `PRIMARY KEY (consumer_name, aggregate_type, aggregate_id)` trên `consumer_aggregate_versions`; `idx_outbox_dispatch (status, next_attempt_at, created_at)`. | Chống mất sự kiện giữa DB & RabbitMQ (gồm cả `JobDispatchRequested` và `EmailDeliveryRequested`); khử trùng lặp at-least-once và chặn sự kiện cũ ghi đè trạng thái mới. |
| `V7__background_jobs_and_import_results.sql` | `background_jobs`, `import_job_row_errors` | `uk_bg_jobs_idempotency (requested_by_user_id, job_type, idempotency_key)`, `idx_bg_jobs_status_prio (status, priority, created_at)`. | Tách payload CSV lớn sang Object Storage (`input_object_key`, `result_object_key` — Claim Check); lưu lỗi chi tiết từng dòng CSV. |
| `V8__payments_and_shipments.sql` | `payments`, `shipments` | `uk_payments_idempotency (idempotency_key)`, `uk_shipments_order (order_id)`, `uk_shipments_waybill (waybill_code)`. | Bảo vệ không trừ tiền hai lần khi mạng timeout (`UNKNOWN` → đối soát qua `idempotency_key` gốc) và không tạo vận đơn trùng. |
| `V9__sales_projections.sql` | `daily_sales_summary`, `product_sales_summary`, `order_status_summary`, `projected_order_states`, `projection_checkpoints` | `projected_order_states (order_id PK)` lưu phiên bản và cờ `revenue_counted`, `cancelled_counted`; `idx_proj_prod_revenue`. | Read Model chuyên biệt cho Dashboard; hỗ trợ tái lập nguyên tử (`POST /api/admin/dashboard/projections/rebuild`) từ bảng giao dịch gốc. |
| `V10__shipment_requests.sql` | `shipment_requests` | `PRIMARY KEY (order_id)`, `uk_shipment_requests_key (idempotency_key)`. | Ghi nhận ý định tạo vận đơn trước khi gọi carrier để khóa hủy đơn không an toàn; chỉ giải phóng khi carrier xác nhận `404` qua API đối soát vận đơn. |
| `V11__background_job_leases_and_recovery.sql` | Mở rộng `background_jobs` (`claim_token`, `lease_expires_at`, `last_heartbeat_at`, `max_attempts`, `next_attempt_at`) | `idx_bg_jobs_lease_recovery (status, lease_expires_at, next_attempt_at)`. | Cưỡng chế một chủ thực thi hợp lệ duy nhất tại mỗi thời điểm, rào chắn (`fencing`) mọi cập nhật từ worker cũ và phục hồi tự động job bị bỏ dở khi worker crash. |

---

## 4. Hợp đồng API, BFF, Sự kiện và Giao thức Background Job

### 4.1. Hợp đồng REST API (`77` Operations trong `docs/openapi.json`)
- **Valet Key & Media**:
  - `POST /api/admin/products/{productId}/images/upload-intents` → cấp Presigned `PUT` URL (TTL 300 giây, khóa đúng `objectKey` trong staging bucket).
  - `POST /api/admin/products/{productId}/images/{imageId}/complete` → kiểm tra kích thước thật & chữ ký magic bytes (`PNG`/`JPEG`/`WEBP`), sao chép sang verified bucket và gắn vào sản phẩm.
  - `PATCH / DELETE /api/admin/products/{productId}/images/{imageId}`, `GET /api/products/{productId}/images`, `POST /api/users/me/avatar/upload-intents`, `POST /api/users/me/avatar/{imageId}/complete`.
- **Thông báo & Quản trị Event/DLQ**:
  - `GET /api/users/me/notifications`, `GET /api/users/me/notifications/unread-count`, `PATCH /api/users/me/notifications/{id}/read`, `POST /api/users/me/notifications/read-all`.
  - `GET /api/admin/messaging/status`, `GET /api/admin/messaging/dlq/{dlqName}`, `POST /api/admin/messaging/dlq/{dlqName}/redrive`.
- **Background Jobs, CSV Pipeline & Report Export**:
  - `POST /api/admin/import-jobs/upload-intents`, `POST /api/admin/import-jobs` (`202 Accepted`), `GET /api/admin/import-jobs/{jobId}`, `GET /api/admin/import-jobs/{jobId}/errors`.
  - `POST /api/admin/report-jobs` (`202 Accepted`), `POST /api/admin/priority-jobs` (`202 Accepted`).
  - `GET /api/admin/jobs`, `GET /api/admin/jobs/{jobId}`, `POST /api/admin/jobs/{jobId}/cancel`, `GET /api/admin/jobs/queue-telemetry`.
- **Tích hợp đối tác ngoài & ACL**:
  - `POST /api/orders/shipping-quotes`, `GET /api/orders/{id}/fulfillment`, `POST /api/orders/{id}/payments`, `POST /api/orders/{id}/payments/reconcile`, `POST /api/orders/{id}/shipment`, `POST /api/orders/{id}/shipment/reconcile`.
  - `POST /api/admin/integrations/orders/{id}/shipment/reconcile`, `POST /api/admin/integrations/legacy-orders/{legacyCode}/import`, `GET /api/admin/integrations/resilience`.
- **Giám sát sức khỏe & CQRS Dashboard**:
  - `GET /api/health` (công khai tối giản), `GET /api/internal/health/live` (chỉ kiểm tra tiến trình JVM), `GET /api/internal/health/ready` (kiểm tra phụ thuộc theo vai trò process, trả `503` khi mất phụ thuộc bắt buộc), `GET /api/internal/telemetry` (chặn ở Nginx Gatekeeper đối với truy cập ngoài).
  - `GET /api/admin/dashboard/summary`, `GET /api/admin/dashboard/projection-summary`, `GET /api/admin/dashboard/analytics-live`, `POST /api/admin/dashboard/projections/rebuild`.

### 4.2. Hợp đồng BFF (Next.js Route Handlers)
1. `/bff/customer/storefront`: Gom danh mục sản phẩm trang đầu + thông tin phiên khách hàng + tóm tắt giỏ hàng.
2. `/bff/customer/order-detail`: Gom chi tiết đơn hàng (`/api/orders/{id}`) + trạng thái thanh toán/vận chuyển (`/api/orders/{id}/fulfillment`) + dòng thời gian thông báo của đơn; suy giảm cục bộ an toàn nếu nhánh phụ lỗi.
3. `/bff/admin/overview`: Gom thống kê tổng quan + đơn hàng mới + danh sách sản phẩm tồn kho thấp.
4. `/bff/admin/operations-overview`: Gom trạng thái Outbox/DLQ + hàng đợi Worker + trạng thái Circuit Breaker/Bulkhead của các đối tác ngoài cho bảng điều khiển vận hành Admin.

### 4.3. Hợp đồng Sự kiện (`DomainEventEnvelope`) và Topology RabbitMQ
Mọi sự kiện xuất bản qua `outbox_events` tuân thủ cấu trúc chuẩn:
```json
{
  "eventId": "uuid-v4",
  "eventType": "OrderCreated | OrderCompleted | OrderCancelled | ShipmentStatusChanged | ProductCreated | ProductUpdated | ProductsBatchImported | StockBelowThreshold | PaymentConfirmed",
  "schemaVersion": 1,
  "aggregateType": "ORDER | PRODUCT",
  "aggregateId": "1024",
  "aggregateVersion": 4,
  "occurredAt": "2026-12-12T14:28:55Z",
  "correlationId": "req-uuid",
  "payload": { "salesDate": "2026-12-12", "...": "..." }
}
```
- **Topic Exchange**: `store.events` (durable) + **Dead-Letter Exchange**: `store.events.dlx` (direct, durable).
- **Hàng đợi nghiệp vụ bền vững**: `store.notification` (`+.dlq`), `store.analytics` (`+.dlq`), `store.shipping` (`+.dlq`), `store.audit` (`+.dlq`).
- **Hàng đợi xóa cache liên instance**: `store.cache.invalidate.<instanceId>.<token>` (`durable=true, x-expires=180000`, bind `product.#`) để mọi API replica đều nhận sự kiện xóa cache cục bộ thay vì bị chia lẻ kiểu competing consumer.
- **Hàng đợi tác vụ nền phân mức ưu tiên**: `store.jobs.high`, `store.jobs.normal`, `store.jobs.low` (`prefetch=1` cho mỗi kênh worker, gắn Dead-Letter Exchange sang `store.jobs.dlq`).

### 4.4. Máy Trạng thái, Lease, Fencing Token và Phục hồi của Background Job (F01 & F02)

```text
  Submit (cùng TX ghi background_jobs + outbox_events[JobDispatchRequested])
                                   |
                                   v
         +--------------------> QUEUED ---------------------+
         |                         |                        |
         | (Retry còn lượt /       | tryClaimForExecution   | cancelJob
         |  Sweeper thu hồi lease  | (sinh claim_token +    v
         |  quá hạn + Outbox)      |  lease_expires_at)  CANCELLED
         |                         v
         +--------------------- RUNNING
                                 /   \
             markSucceeded      /     \  markFailed (hết max_attempts
          (khớp claim_token)   v       v  hoặc lỗi dữ liệu vĩnh viễn)
                         SUCCEEDED   FAILED (+ chuyển DLQ nếu cần)
```

1. **Durable Submission & Dispatch (F02)**: `BackgroundJobService` ghi bản ghi `background_jobs (QUEUED)` và dòng `outbox_events (aggregate_type='BACKGROUND_JOB', event_type='JobDispatchRequested')` trong **cùng một giao dịch MySQL**, sau đó gọi kích hoạt phát sớm hậu commit. Nếu API sập trước khi gọi broker hoặc RabbitMQ đang ngừng hoạt động, `RabbitMessagingCoordinator` tự quét `outbox_events` và phát bù lên `store.jobs.exchange` bằng `ConfirmedPublisher` (mandatory routing + publisher confirms). Nếu backlog `outbox_events` vượt trần an toàn, hệ thống trả `429 Too Many Requests` + `Retry-After` để điều áp đầu vào.
2. **Single Execution Owner, Heartbeat & Stale-Owner Fencing (F01)**:
   - `tryClaimForExecution` khóa dòng job trong giao dịch ngắn: từ chối tuyệt đối nếu job đang `RUNNING` và `lease_expires_at > now` (`ALREADY_RUNNING_ACTIVE_LEASE`), đã `SUCCEEDED`/`CANCELLED` (`TERMINAL_OR_NOT_FOUND`), đang chờ backoff (`RETRY_BACKOFF_ACTIVE`) hoặc đã chạm `max_attempts` (`ATTEMPTS_EXHAUSTED`).
   - Khi claim hợp lệ, DB cấp `claim_token` UUID mới và đặt `lease_expires_at = now + leaseDuration`. Trong suốt thời gian xử lý I/O ngoài giao dịch, luồng nền định kỳ gọi `renewLease(jobId, claimToken, ...)` để gia hạn.
   - Mọi thao tác cập nhật (`renewLease`, `updateProgress`, `verifyActiveClaimForUpdate`, `markSucceeded`, `releaseForRetry`, `markFailed`) đều ràng buộc `WHERE job_id = ? AND status = 'RUNNING' AND claim_token = ?`. Nếu số dòng cập nhật bằng `0`, worker cũ ném `LostJobOwnershipException` và dừng ngay lập tức, không bao giờ ghi đè tiến độ hoặc kết quả của worker mới.
3. **Chính sách Phục hồi Import CSV & Xuất Báo cáo**:
   - *Import CSV (`BATCH_PARTIAL_SUCCESS`)*: Dữ liệu được chia thành các lô (`importBatchSize = 100`). Mỗi lô mở một giao dịch ngắn, gọi `verifyActiveClaimForUpdate(jobId, claimToken)`, dùng JDBC `Savepoint` quanh lệnh chèn lô `products` để rollback sạch sang lọc từng dòng khi gặp xung đột SKU đồng thời, và thay thế lỗi dòng theo dải dòng (`replaceRowErrorsInLineRange`). Khi worker mới chạy lại job sau sự cố crash giữa chừng, các SKU đã commit ở các lô trước được nhận diện qua `findExistingSkus` nên không bao giờ chèn trùng sản phẩm hoặc nhân đôi bút toán `OPENING_BALANCE`.
   - *Xuất báo cáo CSV*: Mỗi lượt thực thi ghi tệp kết quả lên một khóa S3 ứng viên riêng theo `claimToken` (`reports/{type}/{jobId}-{tokenPrefix}.csv`) và chỉ công bố `result_object_key` thông qua `markSucceeded` có rào chắn `claim_token`; nếu mất quyền sở hữu, khóa S3 ứng viên mồ côi được xóa an toàn mà không chạm tới tệp kết quả chính thức của worker thắng cuộc.
4. **Hàng đợi ACK/DLQ**: Duplicate delivery của job đang có lease hiệu lực được worker nhận diện và `basicAck` an toàn mà không thực thi trùng. Khi job chạm trần `max_attempts`, bản ghi chuyển `FAILED` và message được chuyển sang `store.jobs.dlq` qua `ConfirmedPublisher` trước khi `basicAck` message gốc.

---

## 5. Đánh đổi kiến trúc (Trade-offs) và Giới hạn trung thực

1. **Valet Key (`-92.9%` lưu lượng mạng qua API vs `+1` bước round-trip cấp quyền)**: Tách hoàn toàn luồng byte ảnh khỏi Spring Boot (`25.37 MiB` giảm còn `1.81 MiB` cho 48 ảnh 256 KB), đổi lại trình duyệt thực hiện 3 bước (`intent` → `PUT S3` → `complete`) nên tốc độ tải file nhỏ đơn lẻ thấp hơn nhẹ so với gộp 1 request (`53.67` vs `76.61 uploads/s`), nhưng bảo vệ tuyệt đối API checkout khi có tệp lớn nhiều MB.
2. **Transactional Outbox + Pub/Sub (`+29.7%` RPS checkout vs độ trễ nhất quán cuối cùng ~`200–550 ms`)**: Ghi thêm 1 dòng `outbox_events` trong cùng transaction đặt hàng và polling theo lô tốn thêm I/O nhẹ trên Primary DB, đổi lại loại bỏ hoàn toàn độ trễ gửi thông báo/email khỏi giao dịch đặt hàng và không mất sự kiện khi RabbitMQ tạm ngừng.
3. **CQRS Read Model Projection (`15.18x` RPS Dashboard, `-99.97%` dòng InnoDB quét vs độ trễ thống kê ~`227 ms`)**: Phù hợp xuất sắc cho bảng điều khiển thống kê khi dữ liệu đạt hàng chục nghìn đơn; tuy nhiên **tuyệt đối không dùng** Read Model cho kiểm tra tồn kho, thanh toán hay idempotency, và giao diện Admin hiển thị rõ nhãn `Eventual Consistency` kèm thời điểm cập nhật và nút đối soát lại.
4. **Giới hạn môi trường triển khai hiện tại**:
   - Các cấu hình mở rộng ngang (`compose.scale.yaml` với 3 API instances) và Primary–Replica (`compose.cluster.yaml`) chạy dưới dạng **nhiều container trên cùng một máy chủ vật lý** — chứng minh tính đúng đắn phi trạng thái, ngân sách kết nối DB và điều phối khóa/cache, nhưng không được tuyên bố là triển khai đa máy chủ vật lý hay High Availability có tự động bầu chọn Primary mới (auto-failover).
   - Nginx Open Source tại biên sử dụng **passive health check** (`max_fails=2 fail_timeout=5s`, `proxy_next_upstream error;` an toàn cho request không idempotent) thay vì active health probing độc lập của bản thương mại; xác thực chữ ký JWT vẫn đặt tại Spring Security để giữ nguyên một nguồn kiểm tra RBAC + quyền sở hữu đối tượng.

---

## 6. Nghiên cứu Thiết kế Mở rộng Đa vùng — Geode Pattern (`DESIGN ONLY`)

Theo Mục XVI của đặc tả, **Geode Pattern** được thực hiện ở mức **thiết kế kiến trúc và phân tích kỹ thuật (`DESIGN ONLY`)**, không tuyên bố hai container trên một máy là Geode thực tế.

### 6.1. Kiến trúc đa vùng đề xuất (2 Geode Stamps: `VN-NORTH / Hà Nội` và `VN-SOUTH / TP.HCM`)

```text
                       GLOBAL GEO-DNS / ANYCAST EDGE
                      (Latency-based Routing + Health)
                      /                              \
                     v                                v
        GEODE STAMP A (VN-NORTH)              GEODE STAMP B (VN-SOUTH)
      +--------------------------+          +--------------------------+
      | WAF + Nginx Gateway + LB |          | WAF + Nginx Gateway + LB |
      | Next.js BFF + Stateless  |          | Next.js BFF + Stateless  |
      | Spring Boot API (N nodes)|          | Spring Boot API (N nodes)|
      | Local RabbitMQ + Workers |          | Local RabbitMQ + Workers |
      | Regional S3 + CDN Cache  |<-------->| Regional S3 + CDN Cache  |
      | Regional DB Shard / Read |  Async   | Regional DB Shard / Read |
      +--------------------------+   WAN    +--------------------------+
                     \            Replication            /
                      +-------------->|<----------------+
                        INVENTORY QUOTA & GLOBAL LEDGER
```

### 6.2. Phân tích quyền sở hữu dữ liệu (Data Ownership) & Tính nhất quán

| Nhóm dữ liệu | Chiến lược phân vùng quyền ghi | Mức nhất quán | Lý do kỹ thuật |
|---|---|---|---|
| **Catalog & Ảnh sản phẩm** (`products` metadata, `product_images`, S3 media) | Ghi tại vùng quản trị (Admin Authoritative Region), nhân bản bất đồng bộ sang mọi Geode + CDN biên. | **Eventual Consistency** (độ trễ chấp nhận `0.5 – 3 giây`). | `90%+` lưu lượng đọc của sàn TMĐT là duyệt danh mục; phục vụ trực tiếp tại Geode gần người dùng giúp giảm độ trễ mạng WAN từ `30–45 ms` xuống `< 5 ms`. |
| **Phiên người dùng, Giỏ hàng & Thông báo** (`cart_items`, `notifications`) | Phân mảnh theo **Home Geode của `user_id`** (hoặc định tuyến khách hàng cố định về Geode gần nhất kèm nhân bản nóng sang Geode dự phòng). | **Session / Read-Your-Writes Consistency** trong cùng Geode. | Chỉ một người dùng thao tác trên giỏ hàng của chính họ; xử lý hoàn toàn cục bộ tại Geode sở hữu tránh khóa xuyên vùng. |
| **Tồn kho & Đặt hàng** (`stock_quantity`, `orders`, `order_idempotency`) | **Mô hình lai hai ngưỡng (Hybrid Inventory Escrow)**:<br>1. *Mặt hàng dồi dào (`stock >= 50`)*: Chia hạn ngạch tồn kho (`Quota Escrow`) cho từng Geode (ví dụ Bắc `45%`, Nam `45%`, quỹ dự phòng trung tâm `10%`). Mỗi Geode trừ kho cục bộ bằng Pessimistic Lock mà không cần chờ WAN.<br>2. *Mặt hàng khan hiếm (`stock < 50` hoặc Flash Sale chiếc cuối)*: Thu hồi hạn ngạch về **Single Authoritative Inventory Shard**; Geode biên chuyển tiếp lệnh khóa kho về vùng sở hữu SKU. | **Strong Consistency** trên phạm vi hạn ngạch được cấp (không bao giờ bán vượt tổng tồn kho thực). | Nếu cho phép ghi Active-Active tự do lên cùng một dòng tồn kho qua nhân bản bất đồng bộ, hai Geode cùng bán chiếc cuối trong cửa sổ replication lag sẽ gây **oversell** chắc chắn. Chia hạn ngạch giúp `95%` đơn hàng hoàn tất cục bộ mà vẫn bảo toàn bất biến `SUM(allocated_quota) <= physical_stock`. |
| **Thanh toán & Đối soát** (`payments`) | Mỗi giao dịch gắn `Idempotency-Key` toàn cục (`<geodeId>:<orderId>:<attempt>`); bản ghi thanh toán thuộc cùng shard sở hữu `Order`. | **Strong / Idempotent Consistency**. | Ngăn trừ tiền trùng ngay cả khi kết nối liên vùng đứt giữa chừng và khách hàng được Geo-DNS chuyển sang Geode còn lại. |

### 6.3. Phân tích Replication Lag, Chi phí và Điều kiện áp dụng
- **Tác động của Replication Lag (`20–80 ms` Bắc–Nam hoặc `150–250 ms` liên lục địa)**: Khi một Geode bị cô lập hoặc sập đột ngột trước khi kịp gửi binlog các đơn vừa chốt sang Geode kia, việc chuyển hướng khách hàng sang Geode dự phòng có thể khiến khách tạm thời chưa thấy đơn vừa đặt cách đó vài trăm mili-giây và các hạn ngạch tồn kho thuộc Geode gặp sự cố phải bị đóng băng cho đến khi đối soát xong để tránh bán trùng.
- **Chi phí vs Lợi ích**: Geode nhân đôi chi phí hạ tầng tính toán/broker/cơ sở dữ liệu và làm tăng đáng kể độ phức tạp vận hành (quản lý tái cân bằng quota tồn kho, xử lý xung đột khi failback, giám sát độ trễ nhân bản xuyên vùng). Với quy mô hiện tại của Store KTPM phục vụ trong một quốc gia với lưu lượng tập trung, kiến trúc **Single-Region Stateless Horizontal Scaling + Primary–Replica Read Splitting + CDN Media** mang lại tỷ lệ hiệu năng/chi phí tối ưu hơn nhiều so với Geode Active-Active.
