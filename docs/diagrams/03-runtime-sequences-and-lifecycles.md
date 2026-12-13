# Sơ Đồ Tuần Tự Luồng Thực Thi & Vòng Đời Trạng Thái (`D10` → `D15`)

---

## D10 — Checkout, Idempotency & Pessimistic Locking Sequence

Chứng minh tính nguyên tử, thứ tự lấy khóa chống Deadlock (`CustomerCommandLock` theo `userId` → `products` theo `productId` tăng dần → `orders` / `inventory_movements` / `cart_items` / `order_idempotency` / `outbox_events`) và khả năng chống đặt đơn trùng khi người dùng bấm lặp hoặc retry mạng.

```mermaid
sequenceDiagram
    autonumber
    actor Buyer as "Customer Browser"
    participant Gate as "Nginx Gatekeeper (:8080)"
    participant Cmd as "OrderCommandService"
    participant CartSvc as "CartService / OrderService"
    participant DB as "MySQL 8.4 Primary [STRONG]"

    Buyer->>Gate: POST /api/cart/checkout (Authorization, Idempotency-Key: K1)
    Gate->>Cmd: Forward POST + X-Request-Id (No upstream auto-retry)

    rect rgb(235, 245, 255)
        Note over Cmd,DB: Single ACID Transaction (@Transactional on Primary)
        Cmd->>DB: 1. CustomerCommandLock.lock(userId) (SELECT id FROM users WHERE id=? FOR UPDATE)
        Cmd->>DB: 2. SELECT * FROM order_idempotency WHERE user_id=? AND operation='CART_CHECKOUT' AND idempotency_key='K1'
        alt Idempotency-Key K1 đã tồn tại
            alt SHA-256 Request Fingerprint khớp
                DB-->>Cmd: Stored Order ID
                Cmd-->>Buyer: HTTP 200/201 (Trả đúng Order gốc — Không trừ kho lần 2)
            else Payload bị thay đổi trên cùng khóa K1
                Cmd-->>Buyer: HTTP 409 IDEMPOTENCY_CONFLICT
            end
        else Lần thực thi đầu tiên của khóa K1
            Cmd->>CartSvc: checkout(email)
            CartSvc->>DB: 3. Đọc giỏ hàng hiện tại của userId
            CartSvc->>DB: 4. SELECT * FROM products WHERE id IN (sortedIds) ORDER BY id ASC FOR UPDATE
            alt Tồn kho bất kỳ sản phẩm < số lượng đặt
                DB-->>CartSvc: Insufficient Stock
                CartSvc-->>Buyer: ROLLBACK toàn bộ -> HTTP 409 BUSINESS_CONFLICT
            else Đủ tồn kho cho toàn bộ dòng hàng
                CartSvc->>DB: 5. UPDATE products SET stock_quantity = stock_quantity - qty
                CartSvc->>DB: 6. INSERT orders + order_items
                CartSvc->>DB: 7. INSERT inventory_movements (movement_type='SALE')
                CartSvc->>DB: 8. DELETE FROM cart_items WHERE user_id=?
                CartSvc->>DB: 9. INSERT outbox_events (OrderCreated, status='PENDING')
                Cmd->>DB: 10. INSERT order_idempotency (user_id, 'CART_CHECKOUT', 'K1', fingerprint, order_id)
                Cmd->>DB: COMMIT
                Cmd-->>Buyer: HTTP 201 Created (OrderResponse)
            end
        end
    end
```

---

## D11 — Pub/Sub và Transactional Outbox Sequence

Phân biệt rõ **giao dịch đặt hàng đồng bộ** với **luồng phát sự kiện miền bất đồng bộ** qua `store.events` (`topic` exchange), cơ chế `ConfirmedPublisher` (`mandatory=true` + broker `Confirm`), khử trùng lặp tại consumer (`processed_events` + `consumer_aggregate_versions`) và tự động phát bù sau khi RabbitMQ khởi động lại.

```mermaid
sequenceDiagram
    autonumber
    participant OrderSvc as "OrderService (Write TX)"
    participant DB as "MySQL 8.4 Primary\n(orders + outbox_events + processed_events)"
    participant OutboxCoord as "RabbitMessagingCoordinator\n(Outbox Publisher)"
    participant RMQ as "RabbitMQ 4.0\n(Topic Exchange: store.events)"
    participant Subs as "Idempotent Subscribers\n(Notification / Analytics CQRS / Shipping / Audit)"
    participant EmailACL as "EmailAclAdapter +\nProviderResilienceCoordinator"

    rect rgb(235, 248, 240)
        Note over OrderSvc,DB: Giao dịch nghiệp vụ gốc (Không phụ thuộc RabbitMQ đang UP hay DOWN)
        OrderSvc->>DB: INSERT orders + INSERT outbox_events(OrderCreated, PENDING) -> COMMIT
    end

    loop Scheduled Sweep (750ms) hoặc Immediate Trigger
        OutboxCoord->>DB: claimBatchForPublishing (SELECT ... FOR UPDATE SKIP LOCKED -> PROCESSING + claim_token)
        alt RabbitMQ tạm ngừng hoạt động
            OutboxCoord--xRMQ: Connection Refused / Timeout
            OutboxCoord->>DB: markPublishFailure (status='PENDING', exponential backoff next_attempt_at)
            Note over DB,RMQ: Sự kiện được giữ an toàn trong MySQL, phát bù ngay khi Broker phục hồi
        else RabbitMQ hoạt động bình thường
            OutboxCoord--)RMQ: Publish persistent JSON + CorrelationData (mandatory=true)
            RMQ-->>OutboxCoord: Publisher Confirm ACK (và không bị Returned unroutable)
            OutboxCoord->>DB: markPublished (fenced by claim_token -> status='PUBLISHED')
        end
    end

    RMQ--)Subs: Fan-out Delivery tới store.notification, store.analytics, store.shipping, store.audit (Manual ACK)
    Subs->>DB: Check & Insert processed_events(consumer_name, event_id) + aggregate_version guard
    alt Event trùng lặp hoặc phiên bản cũ (Out-of-Order)
        Subs-->>RMQ: Bỏ qua side effect -> basicAck
    else Event mới hợp lệ
        Subs->>DB: Ghi notifications / daily_sales_summary (CQRS V9) / activity_audit_logs + COMMIT
        opt Notification có yêu cầu gửi Email
            Subs->>EmailACL: Gửi qua Smooth Micro-Cycle Rate Limiter (NOTIF-EMAIL-{eventId})
        end
        Subs-->>RMQ: basicAck (Nếu lỗi quá 3 lần -> ConfirmedPublisher đẩy sang store.*.dlq rồi basicAck)
    end
```

---

## D12 — Valet Key Direct Object Storage Sequence

Tách biệt hoàn toàn **luồng Metadata JSON nhỏ** (qua `gatekeeper` → `api`) khỏi **luồng File nhị phân lớn** (trình duyệt `PUT` / `GET` trực tiếp tới `object-storage` qua chữ ký AWS SigV4 ngắn hạn), kết hợp kiểm tra kích thước thực và chữ ký Magic Bytes trên bản sao bất biến trước khi công bố.

```mermaid
sequenceDiagram
    autonumber
    actor Admin as "Admin Browser"
    participant Gate as "Nginx Gatekeeper (:8080)"
    participant ImgSvc as "ProductImageService (api)"
    participant DB as "MySQL 8.4 Primary\n(upload_sessions, product_images)"
    participant S3 as "S3 Object Storage (:19000)\n(store-staging / store-media)"

    Note over Admin,ImgSvc: Bước 1 — Luồng Metadata: Xin khóa Valet Key ngắn hạn (TTL 300s)
    Admin->>Gate: POST /api/admin/products/{id}/images/upload-intents (fileName, contentType, sizeBytes<=5MB)
    Gate->>ImgSvc: Forward JSON Metadata (~150 bytes)
    ImgSvc->>ImgSvc: Kiểm tra RBAC ADMIN, MIME cho phép, tạo stagingKey riêng biệt
    ImgSvc->>DB: INSERT upload_sessions (status='PENDING', expires_at=now+300s)
    ImgSvc-->>Admin: 201 Created { imageId, presignedPutUrl (SigV4), requiredHeaders }

    Note over Admin,S3: Bước 2 — Luồng File Nhị phân: Upload trực tiếp lên S3 (KHÔNG đi qua Gatekeeper/Spring Boot)
    Admin->>S3: HTTP PUT presignedPutUrl (Binary Image Bytes trực tiếp vào bucket store-staging)
    S3-->>Admin: HTTP 200 OK (ETag)

    Note over Admin,S3: Bước 3 — Xác minh Magic Bytes trên bản sao bất biến & Công bố
    Admin->>Gate: POST /api/admin/products/{id}/images/{imageId}/complete
    Gate->>ImgSvc: Forward Complete Command
    ImgSvc->>S3: Copy stagingKey -> candidate verifiedKey trong store-media + đọc 32 bytes đầu
    ImgSvc->>ImgSvc: Kiểm tra kích thước thực <= 5MB & Magic Bytes khớp PNG / JPEG / WEBP
    alt Giả mạo định dạng hoặc vượt kích thước
        ImgSvc->>S3: Xóa candidate verifiedKey & stagingKey
        ImgSvc->>DB: UPDATE upload_sessions SET status='FAILED'
        ImgSvc-->>Admin: HTTP 400/409 Từ chối tệp không hợp lệ
    else Tệp hợp lệ (Xử lý an toàn cả khi 2 request complete đua nhau)
        ImgSvc->>DB: Lock product + upload_session -> UPDATE VERIFIED + INSERT product_images + Outbox Event
        ImgSvc->>S3: Xóa stagingKey (và xóa candidate dư nếu thua cuộc đua đồng thời)
        ImgSvc-->>Admin: HTTP 200 OK (ProductImageView kèm Presigned GET URL)
    end
```

---

## D13 — Background Job Lifecycle, Lease Fencing & Recovery

Máy trạng thái của `background_jobs` theo schema `V11__background_job_leases_and_recovery.sql`, bảo đảm **Durable Job Dispatch** (ghi `background_jobs` + `outbox_events[JobDispatchRequested]` trong cùng giao dịch), **Single Execution Owner** (`claim_token` + `lease_expires_at` + heartbeat) và **Crash Recovery** không nhân đôi sản phẩm/bút toán kho.

```mermaid
stateDiagram-v2
    [*] --> QUEUED: "Submit Job (202 Accepted)\nCùng TX MySQL ghi background_jobs\n+ outbox_events[JobDispatchRequested]"

    QUEUED --> CANCELLED: "Admin gọi POST /api/admin/jobs/{id}/cancel\n(Trước khi worker claim;\nOutbox tự chốt không gửi hoặc worker bỏ qua)"

    QUEUED --> FAILED: "Outbox gặp routingKey không hợp lệ\nsau tối đa 5 lần mandatory return"

    QUEUED --> RUNNING: "Worker gọi tryClaimForExecution()\nCấp claim_token UUID mới,\nlease_expires_at = now + 30s,\nattempt_count = attempt_count + 1"

    state RUNNING {
        [*] --> ExecutingBatches
        ExecutingBatches --> ExecutingBatches: "Heartbeat định kỳ renewLease(claim_token)\n& Batch CSV Savepoint verifyActiveClaimForUpdate(claim_token)"
    }

    RUNNING --> SUCCEEDED: "markSucceeded(jobId, claim_token, resultKey)\nKhớp claim_token -> Lưu báo cáo S3\n+ Phát thông báo Chuông 🔔"

    RUNNING --> QUEUED: "1) Lỗi tạm thời còn lượt (attempt < max_attempts):\nreleaseForRetry(next_attempt_at)\n2) Worker sập hết hạn lease_expires_at:\nSweeper recoverExpiredRunningJobs() -> QUEUED + Outbox"

    RUNNING --> FAILED: "Lỗi dữ liệu vĩnh viễn (Checksum/Header CSV)\nhoặc chạm trần max_attempts\n-> markFailed + Đẩy sang store.jobs.*.dlq"

    CANCELLED --> [*]
    SUCCEEDED --> [*]
    FAILED --> [*]
```

---

## D14 — Payment, Ambassador, ACL & Resilience Sequence

Chứng minh nguyên tắc **tuyệt đối không mở Database Transaction xuyên qua cuộc gọi mạng ra đối tác bên ngoài**, phân tách khóa bí mật tại `ambassador`, bảo vệ bằng `ProviderResilienceCoordinator` (`Bulkhead` → `CircuitBreaker` → `Mutation Retry` không retry timeout-after-send) và xử lý trạng thái bất định **`UNKNOWN`** bằng đối soát idempotent.

```mermaid
sequenceDiagram
    autonumber
    actor Buyer as "Customer Browser"
    participant Svc as "OrderIntegrationService (api)"
    participant DB as "MySQL 8.4 Primary\n(orders, payments, outbox_events)"
    participant ACL as "PaymentAclAdapter +\nProviderResilienceCoordinator (R3)"
    participant Amb as "Nginx Outbound Ambassador (:8095)"
    participant Prov as "Payment Provider Simulator (:8090)"

    Buyer->>Svc: POST /api/orders/{id}/payments

    rect rgb(235, 245, 255)
        Note over Svc,DB: Pha 1 — Giao dịch DB ngắn (< 5ms): Kiểm tra quyền sở hữu & Khóa tạo trùng
        Svc->>DB: SELECT * FROM orders WHERE id=? FOR UPDATE
        Svc->>DB: Kiểm tra latest payment (Chặn 409 nếu đã CONFIRMED hoặc đang UNKNOWN)
        Svc->>DB: INSERT payments (status='PENDING', idempotency_key='PAY-ORD-...-ATT-1') -> COMMIT
        Note over Svc,DB: Kết nối HikariCP được trả về Pool ngay lập tức!
    end

    Note over Svc,Prov: Pha 2 — Gọi mạng Outbound hoàn toàn NGOÀI giao dịch DB
    Svc->>ACL: charge(orderCode, amount, currency, idempotencyKey)
    ACL->>ACL: Kiểm tra Semaphore Bulkhead & CircuitBreaker (Fail-fast <5ms nếu OPEN)
    ACL->>Amb: POST http://ambassador:8095/payments/charge (0 API secret trong JVM)
    Amb->>Prov: Forward POST + Inject X-Provider-Api-Key (proxy_next_upstream off)

    alt Cổng thanh toán phản hồi thành công (APPROVED)
        Prov-->>ACL: HTTP 200 { status: "SETTLED", tx_id, amount }
        ACL-->>Svc: ChargeOutcome(CONFIRMED, providerTxId)
        Svc->>DB: Pha 3 TX ngắn: Lock Order -> UPDATE payments='CONFIRMED' + Outbox(PaymentConfirmed) -> COMMIT
        Svc-->>Buyer: HTTP 200 OK (status: CONFIRMED)
    else Timeout mạng sau khi đã gửi lệnh trừ tiền (timedOutAfterSend = true)
        Prov--xAmb: Read Timeout (> 900ms) — Không rõ đối tác đã trừ tiền hay chưa!
        ACL-->>Svc: ExternalProviderTimeoutUnknownException (KHÔNG tự động retry tạo giao dịch mới)
        Svc->>DB: Pha 3 TX ngắn: UPDATE payments SET status='UNKNOWN' -> COMMIT
        Svc-->>Buyer: HTTP 200/504 (status: UNKNOWN — UI hiện hộp hướng dẫn Đối soát)

        Note over Buyer,Prov: Pha 4 — Đối soát an toàn bằng đúng idempotencyKey gốc
        Buyer->>Svc: POST /api/orders/{id}/payments/reconcile
        Svc->>ACL: lookupByIdempotencyKey('PAY-ORD-...-ATT-1')
        ACL->>Amb: GET /payments/by-key/PAY-ORD-...-ATT-1
        Amb->>Prov: Forward GET + X-Provider-Api-Key
        Prov-->>Svc: Trả biên nhận thực tế (SETTLED hoặc 404 chưa thu) -> Đồng bộ DB chính xác, 0 thu tiền 2 lần!
    end
```

---

## D15 — Read/Write Consistency Routing (`STRONG` vs `EVENTUAL`)

Quy tắc định tuyến tất định trong `ReadWriteRoutingDataSource` kết hợp bộ giám sát độc lập `ReplicaHealthMonitor` (chạy trên kết nối Replica không qua bộ đếm SQL ứng dụng).

```mermaid
flowchart TD
    Call["Application / Repository DB Operation"]
    CheckWriteTX{"Đang ở trong\nActive Write Transaction\n(@Transactional readOnly=false)?"}
    CheckScope{"ThreadLocal Consistency Scope\nhiện tại là gì?\n(Mặc định = STRONG)"}
    CheckHealth{"ReplicaHealthMonitor\nreplicaHealthy == true?\n1. Kết nối TCP & Schema đủ bảng\n2. Replica_IO_Running = Yes\n3. Replica_SQL_Running = Yes\n4. read_only=1 & super_read_only=1\n5. Seconds_Behind_Source <= maxLag (10s)"}

    RoutePrimary[("Định tuyến về\nMySQL 8.4 PRIMARY\n(Role.PRIMARY)\nBảo đảm Read-Your-Writes &\nToàn vẹn Khóa Giao dịch")]
    RouteReplica[("Định tuyến về\nMySQL 8.4 REPLICA\n(Role.REPLICA)\nPhân tải Đọc Danh mục / Tìm kiếm")]
    CatchFallback["Nếu truy vấn Replica gặp lỗi kết nối/hạ tầng\n-> Đánh dấu unhealthy & Fail-safe đọc lại trên PRIMARY\n(Không che giấu lỗi cú pháp SQL/nghiệp vụ)"]

    Call --> CheckWriteTX
    CheckWriteTX -->|"Có (Mọi thao tác Ghi, Checkout,\nCart, Outbox, Claim Job, Auth)"| RoutePrimary
    CheckWriteTX -->|"Không (Truy vấn Đọc)"| CheckScope
    CheckScope -->|"STRONG\n(Đọc đơn vừa đặt, Giỏ hàng, Tồn kho khóa,\nNạp chi tiết sau cập nhật)"| RoutePrimary
    CheckScope -->|"EVENTUAL\n(Duyệt danh sách SP, Tìm kiếm Catalog)"| CheckHealth
    CheckHealth -->|"Không đạt bất kỳ điều kiện nào\n(Replica lag, dừng SQL thread, sập)"| RoutePrimary
    CheckHealth -->|"Đạt cả 5 điều kiện"| RouteReplica
    RouteReplica -.-> CatchFallback
    CatchFallback -.-> RoutePrimary
```
