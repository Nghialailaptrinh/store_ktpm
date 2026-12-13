# Ngữ Cảnh Hệ Thống, Tiến Hóa Kiến Trúc & Clean Architecture (`D01` → `D05`)

---

## D01 — System Context

Phân định rõ biên hệ thống **Store KTPM**, hai nhóm người dùng chính và bốn dịch vụ đối tác bên ngoài (trong môi trường thực nghiệm được mô phỏng bởi `provider-simulator` trên mạng cô lập `integration_net`).

```mermaid
flowchart LR
    Customer["Khách hàng (Customer Browser)"]
    Admin["Quản trị viên (Admin Browser)"]

    subgraph Boundary["Hệ thống Thương mại Điện tử Store KTPM"]
        StoreSystem["Store KTPM Platform\n(Gatekeeper/Gateway + Next.js UI/BFF +\nSpring Boot Modular Monolith + MySQL 8.4 +\nRabbitMQ 4.0 + S3 Object Storage)"]
    end

    subgraph External["Hệ thống Đối tác Bên ngoài (qua Outbound Ambassador + ACL)"]
        PaymentExt["Cổng Thanh toán\n(Payment Provider API)"]
        ShippingExt["Hãng Vận chuyển\n(Carrier Quote & Waybill API)"]
        EmailExt["Nhà cung cấp Email\n(Transactional Email API - Quota 20 req/s)"]
        LegacyExt["Hệ thống Đơn hàng Cũ\n(Legacy Order System LEG-*)"]
    end

    Customer -->|"HTTPS/HTTP :8080\nDuyệt hàng, Giỏ hàng, Đặt hàng, Thanh toán"| StoreSystem
    Admin -->|"HTTPS/HTTP :8080/admin\nQuản trị SP, Kho, Đơn, CSV Job, Dashboard"| StoreSystem

    StoreSystem -->|"HTTP POST /payments/charge\nGET /payments/{idempotencyKey}"| PaymentExt
    StoreSystem -->|"HTTP POST /shipping/quotes\nPOST/GET /shipping/shipments"| ShippingExt
    StoreSystem -.->|"Async Event -> HTTP POST /emails/send\n(Smooth Micro-Cycle Rate Limiter)"| EmailExt
    StoreSystem -->|"HTTP GET /legacy/orders/{code}\n(Admin Import Translation)"| LegacyExt
```

---

## D02 — Kiến trúc Ban Đầu (`Baseline A/B`)

Kiến trúc trước khi tối ưu và hardening Pha 2 (`Baseline A = c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8`, `Baseline B = 01c069b13fcbe9352041571d82d69dc78b6e47a6`): trình duyệt gọi thẳng Backend không qua Gatekeeper/BFF, chưa có Cache sản phẩm, chưa có chỉ mục truy vấn tổng hợp `V4`, Admin Dashboard lặp nhiều trang cộng doanh thu bằng JavaScript, và thao tác giỏ hàng/checkout chưa đồng bộ khóa khách hàng thống nhất.

```mermaid
flowchart TD
    Browser["Customer / Admin Browser"]
    NextUI["Next.js Frontend (:3000)\n(Gọi trực tiếp Backend, cộng doanh thu ở Client)"]
    Monolith["Spring Boot Backend (:18080)\n(Chưa có Product Cache, chưa có Gatekeeper,\nN+1 & thiếu Composite Index V4)"]
    SingleDB[("MySQL Single Instance (:3306)\n(Schema V1..V3 - Mọi đọc/ghi dồn vào 1 DB)")]

    Browser -->|"HTTP :3000"| NextUI
    Browser -->|"HTTP :18080 /api/*\n(Trực tiếp không qua Gatekeeper)"| Monolith
    NextUI -->|"Nhiều request tuần tự\n(Lặp trang COMPLETED orders)"| Monolith
    Monolith -->|"JDBC (Đọc + Ghi trên cùng Pool)"| SingleDB
```

---

## D03 — Kiến trúc Pha 2 (`Candidate C`)

Kiến trúc đóng băng cuối Pha 2 (`Candidate C = f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`) — mốc dùng để đối chứng trực tiếp với `Baseline B` trên Kaggle CPU (`K01`–`K10`): bổ sung Nginx Gatekeeper/Gateway, Customer/Admin BFF, In-memory Cache-Aside (Single-Flight + Post-Commit Invalidation), đồng bộ hóa `CustomerCommandLock` + `Idempotency-Key` + `PESSIMISTIC_WRITE` theo thứ tự `productId` tăng dần, chỉ mục `V4`, SQL Aggregate Dashboard, cụm MySQL Primary–Replica GTID với `ReadWriteRoutingDataSource` + `ReplicaHealthMonitor` và `telemetry-sidecar`.

```mermaid
flowchart TD
    Browser["Customer / Admin Browser"]
    Gate["Nginx Gatekeeper + API Gateway (:8080)\n(deploy/nginx/gatekeeper.conf\nChặn internal paths 403, Body<=256KB 413,\nAuth Rate Limit 429, X-Request-Id)"]

    subgraph EdgeUI["Tầng Giao diện & Tổng hợp (edge_net)"]
        NextBFF["Next.js UI + BFF (:3000)\n- /bff/customer/storefront\n- /bff/admin/overview"]
    end

    subgraph AppCore["Tầng Ứng dụng Nghiệp vụ (edge_net + db_net)"]
        API["Spring Boot Modular Monolith (api:8080)\n- CustomerCommandLock + Idempotency-Key\n- Sorted PESSIMISTIC_WRITE Stock Lock\n- InMemoryProductCache (Cache-Aside)\n- AdminDashboardQueryService (SQL Aggregate)\n- ReadWriteRoutingDataSource + ReplicaHealthMonitor"]
        Sidecar["Observability Sidecar\n(telemetry_collector.py\nnetwork_mode: service:api)"]
    end

    subgraph DataCluster["Tầng Cơ sở Dữ liệu Cụm GTID (db_net - internal)"]
        Primary[("MySQL 8.4 Primary (mysql:3306)\n[STRONG Consistency: Writes + Auth + Cart + Order]")]
        Replica[("MySQL 8.4 Replica (mysql-replica:3306)\n[EVENTUAL Consistency: Catalog Reads\nsuper_read_only=ON]")]
    end

    Browser -->|"HTTP :8080 (Điểm vào công khai duy nhất)"| Gate
    Gate -->|"/* và /bff/*"| NextBFF
    Gate -->|"/api/*"| API
    NextBFF -->|"HTTP nội bộ http://api:8080/api/*"| API
    Sidecar -.->|"Poll 127.0.0.1:8080/api/internal/telemetry"| API

    API -->|"Write TX & STRONG Reads"| Primary
    API -->|"EVENTUAL Reads (Fail-safe về Primary nếu lag/lỗi)"| Replica
    Primary -.->|"Async GTID Binlog Replication"| Replica
```

---

## D04 — Kiến trúc Pha 3 Tổng thể (`Logical View`)

Tổng quan kiến trúc logic sau khi mở rộng Pha 3 (`Final Release D`), phân biệt rõ thành phần nghiệp vụ với thành phần hạ tầng, giao tiếp đồng bộ (nét liền) với bất đồng bộ (nét đứt), luồng file nhị phân với luồng metadata, và Domain Event với Job Dispatch.

```mermaid
flowchart TB
    Browser["Customer / Admin Browser"]
    WAF["Layer-7 OWASP WAF\n(compose.waf.yaml - Tùy chọn)"]
    GateLB["Nginx Gatekeeper + API Gateway + Load Balancer\n(gatekeeper.conf / gatekeeper-scale.conf)"]

    subgraph Presentation["Presentation & BFF Layer"]
        BFF["Next.js UI & 4 BFF Endpoints\n(storefront, order-detail, overview, operations-overview)"]
    end

    subgraph CoreMonolith["Stateless Spring Boot Modular Monolith (1..N Instances)"]
        Throttle["LoadAwareThrottlingFilter (Hysteresis) & IpWindowRateLimiter"]
        Biz["Application & Domain Modules\n(Account, Catalog/Media, Cart/Order/Inventory,\nBackgroundJobService, OrderIntegrationService, CQRS Query)"]
        ACL["Anti-Corruption Layer Adapters + ProviderResilienceCoordinator\n(Retry, Circuit Breaker, Semaphore Bulkhead, Email Quota Partitioning)"]
        OutboxPub["JdbcOutboxEventStore + RabbitMessagingCoordinator\n(ConfirmedPublisher: Mandatory + Publisher Confirms)"]
        SidecarP3["Per-Instance Telemetry Sidecar (JSONL Rotation)"]
    end

    subgraph StoragePlane["Object Storage Plane (Valet Key & Claim Check)"]
        S3[("S3 Object Storage (pgsty/silo)\nBuckets: store-staging -> store-media")]
    end

    subgraph AsyncPlane["Asynchronous Messaging & Worker Plane"]
        RMQ[["RabbitMQ 4.0 Broker\n- Topic Exchange: store.events (+ store.events.dlx)\n- Direct Exchange: store.jobs.exchange"]]
        EventSubs["Idempotent Domain Subscribers\n(Notification, Analytics->CQRS, Shipping, Audit, Cache Invalidate)"]
        Workers["Competing Job Worker Containers (job-worker 1..K)\n(Priority Queues high/normal/low, prefetch=1,\nLeased claim_token Fencing + 5-Stage CSV Pipeline)"]
    end

    subgraph OutboundPlane["External Integration Plane"]
        Amb["Nginx Outbound Ambassador (:8095)\n(Inject X-Provider-Api-Key, Allowlist, Keepalive, No Retry)"]
        Providers["External Provider Simulator (:8090)\n(Payment, Shipping, Email, Legacy Orders)"]
    end

    subgraph DataPlane["MySQL 8.4 Data Plane (Flyway V1..V11)"]
        DBPrimary[("MySQL 8.4 Primary\n(Transactional Write Model + outbox_events +\nbackground_jobs leases + CQRS Read Projections)")]
        DBReplica[("MySQL 8.4 GTID Replica\n(Optional Eventual-Consistency Read Replica)")]
    end

    Browser -->|"HTTP Metadata (/api/*, /bff/*)"| WAF
    WAF --> GateLB
    Browser -->|"Presigned PUT/GET (Luồng File Nhị phân Trực tiếp)"| S3
    GateLB -->|"/*, /bff/*"| BFF
    GateLB -->|"/api/*"| Throttle
    BFF -->|"Internal HTTP"| Throttle
    Throttle --> Biz
    SidecarP3 -.->|"Internal Poll /api/internal/telemetry"| Biz

    Biz -->|"Presign SigV4 & Verify Magic Bytes"| S3
    Biz -->|"ACID TX (Write + Outbox) & STRONG Reads"| DBPrimary
    Biz -->|"EVENTUAL Reads"| DBReplica
    DBPrimary -.->|"GTID Replication"| DBReplica

    OutboxPub -->|"Claim FOR UPDATE SKIP LOCKED"| DBPrimary
    OutboxPub -.->|"Publish DomainEvent (store.events)\n& JobDispatchRequested (store.jobs.exchange)"| RMQ
    RMQ -.->|"Fan-out Domain Events"| EventSubs
    EventSubs -->|"Dedup processed_events & Update CQRS V9"| DBPrimary
    EventSubs -->|"Email Delivery"| ACL
    RMQ -.->|"Priority Work Queues (prefetch=1)"| Workers
    Workers -->|"Stream CSV / Upload Report"| S3
    Workers -->|"Leased Claim, Heartbeat & Batch Savepoint"| DBPrimary

    Biz --> ACL
    ACL -->|"HTTP Outbound (Không giữ DB TX)"| Amb
    Amb -->|"HTTP + X-Provider-Api-Key"| Providers
```

---

## D05 — Clean Architecture và Business Modules

 Cấu trúc phân tầng bên trong `vn.edu.sales.*` được bảo vệ tự động bởi `ArchitectureTest` (`6` luật ArchUnit): tầng `domain` hoàn toàn thuần Java, mọi công nghệ hạ tầng (`JPA/JDBC`, `RabbitMQ`, `MinIO/S3`, `Resilience4j`, `Spring Security`) nằm ở `infrastructure` và triển khai các `Outbound Ports` do `application.port.out` định nghĩa.

```mermaid
flowchart TB
    subgraph ConfigLayer["Configuration Layer (vn.edu.sales.config.*)"]
        Cfg["ApplicationBeanConfig · SecurityConfig · DataSourceClusterConfig\nObjectStorageConfig · RabbitMessagingConfig · BackgroundJobConfig · ExternalIntegrationConfig"]
    end

    subgraph ApiLayer["Presentation / API Layer (vn.edu.sales.api.*)"]
        Controllers["REST Controllers (77 OpenAPI Operations)\nAuthController · ProductController · ProductImageController · InventoryController\nCartController · OrderController · OrderFulfillmentController · AdminOrderController\nAdminDashboardController · AdminJobController · NotificationController · InternalHealthController"]
    end

    subgraph AppLayer["Application Layer (vn.edu.sales.application.*)"]
        subgraph UseCases["Application Services (application.service.*)"]
            AuthSvc["Auth & Account\n(AuthService, AccountService)"]
            CatalogSvc["Catalog, Cache & Media\n(ProductService, ProductImageService)"]
            OrderSvc["Cart, Order & Inventory\n(CartService, OrderCommandService,\nOrderService, InventoryService)"]
            JobSvc["Async Jobs & CSV Pipeline\n(BackgroundJobService,\nProductImportPipeline)"]
            IntegSvc["Fulfillment & CQRS Dashboard\n(OrderIntegrationService, NotificationService,\nAdminDashboardQueryService)"]
        end
        subgraph Ports["Outbound Ports (application.port.out.*)"]
            OutPorts["ProductRepository · OrderRepository · CartStore · InventoryStore · CustomerCommandLock\nOrderIdempotencyStore · ObjectStoragePort · DomainEventOutboxPort · JobWorkQueuePort\nBackgroundJobStore · ShippingGatewayPort · PaymentGatewayPort · EmailGatewayPort\nLegacyOrderGatewayPort · SalesProjectionPort · TransactionRunner"]
        end
    end

    subgraph DomainLayer["Domain Layer (vn.edu.sales.domain.* — Pure Java, Zero Framework Dependencies)"]
        Entities["Domain Models, Value Objects & Business Exceptions\nUser · Product · ProductImage · UploadSession · Order · OrderItem · OrderStatus\nPaymentRecord · PaymentStatus · Shipment · BackgroundJob · JobPriority · DomainEventEnvelope"]
    end

    subgraph InfraLayer["Infrastructure Layer (vn.edu.sales.infrastructure.*)"]
        PersistInfra["persistence.*\nJPA/JDBC Stores, ReadWriteRoutingDataSource,\nReplicaHealthMonitor, JdbcOutboxEventStore,\nJdbcBackgroundJobStore, JdbcSalesProjectionAdapter"]
        MsgInfra["messaging.*\nRabbitMessagingCoordinator, RabbitJobWorkerCoordinator,\nConfirmedPublisher, Event Subscribers"]
        StoreInfra["storage.*\nMinioObjectStorageAdapter,\nS3SigV4Signer, InMemoryObjectStorageAdapter"]
        IntegInfra["integration.* & security.*\nShipping/Payment/Email/Legacy ACL Adapters,\nProviderResilienceCoordinator, JWT, LoadAwareThrottlingFilter"]
    end

    Controllers -->|"Gọi Use Cases"| UseCases
    UseCases -->|"Phụ thuộc"| Ports
    UseCases -->|"Thao tác"| Entities
    Ports -->|"Sử dụng kiểu miền"| Entities
    PersistInfra -.->|"Implements"| Ports
    MsgInfra -.->|"Implements"| Ports
    StoreInfra -.->|"Implements"| Ports
    IntegInfra -.->|"Implements"| Ports
    Cfg -.->|"Wires Constructor DI"| UseCases
    Cfg -.->|"Wires Adapters"| InfraLayer
```
