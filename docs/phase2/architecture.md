# Kiến trúc Hệ thống Hoàn chỉnh – Pha 2

## 1. Tổng quan Kiến trúc Hệ thống & Các Mẫu Đám mây (Cloud Design Patterns)

Hệ thống **Single Store E-Commerce (`store_ktpm`)** kết hợp **Modular Monolith + Clean / Hexagonal Architecture** ở nhân nghiệp vụ Backend (Spring Boot 3.5, Java 21) với **4 mẫu kiến trúc phân tán/đám mây thực dụng** ở tầng biên, giao diện và dữ liệu:

1. **Gatekeeper + API Gateway Pattern** (`deploy/nginx/gatekeeper.conf`): Điểm vào công khai duy nhất (`:8080`), cô lập `db_net` (`internal: true`), chặn sớm đường dẫn nội bộ (`/h2-console`, `/actuator`, dot-files), giới hạn kích thước body (`64 KB`), rate-limit vòng ngoài `/api/auth/` và định tuyến đồng nhất cùng origin (loại bỏ CORS chéo cổng).
2. **Backend for Frontend – BFF Pattern** (`frontend/src/app/bff/*`): Tách **Customer BFF** (`/bff/customer/storefront`) và **Admin BFF** (`/bff/admin/overview`) chạy trên tầng Server của Next.js, gom nhiều lời gọi REST nội bộ (`http://api:8080`) trong `< 1 ms` thành một payload tối ưu duy nhất cho từng nhóm người dùng.
3. **Database Cluster & Read/Write Splitting** (`DataSourceClusterConfig` + `ReadWriteRoutingDataSource`): Cụm **MySQL 8.4 Primary – Read Replica** đồng bộ qua GTID; Spring Boot tự động định tuyến `@Transactional(readOnly = true)` sang **Replica** và giữ 100% giao dịch ghi / `SELECT ... FOR UPDATE` / `CustomerCommandLock` / `IdempotencyStore` trên **Primary** (miễn nhiễm với *Replication Lag*).
4. **Observability Sidecar Pattern** (`deploy/sidecar/telemetry_collector.py`): Container phụ trợ chia sẻ không gian mạng `network_mode: "service:api"`, thu thập chỉ số SQL, Cache Hit Ratio và HikariCP qua loopback mà không can thiệp mã nguồn nghiệp vụ Java.

```mermaid
flowchart LR
    Browser["Trình duyệt (Customer / Admin)"]

    subgraph Edge["Vùng Biên (edge_net)"]
        GK["Nginx Gatekeeper & API Gateway (:8080)<br/>Sanitization + Edge Rate-Limit + Single Origin"]
    end

    subgraph AppZone["Tầng Ứng dụng & BFF"]
        subgraph NextJS["Next.js 16 Server (:3000)"]
            CustBFF["Customer BFF<br/>(/bff/customer/storefront)"]
            AdminBFF["Admin BFF<br/>(/bff/admin/overview)"]
            Pages["React 19 UI Pages"]
        end

        subgraph BackendPod["Backend Pod (Spring Boot 3.5 / Java 21)"]
            API["Clean Architecture Core<br/>api -> application -> domain <- infrastructure<br/>+ InMemoryProductCache (Single-Flight)"]
            Sidecar["Telemetry Sidecar<br/>(network_mode: service:api)"]
        end
    end

    subgraph IsolatedDB["Mạng Dữ liệu Cô lập (db_net - internal: true)"]
        Primary[("MySQL 8.4 Primary<br/>Writes, Cart, Orders, FOR UPDATE, Idempotency")]
        Replica[("MySQL 8.4 Read Replica<br/>super_read_only=ON, Catalog & Order History Reads")]
    end

    Browser -->|"HTTP :8080"| GK
    GK -->|"/ , /bff/*"| NextJS
    GK -->|"/api/*"| API
    Pages --> CustBFF & AdminBFF
    CustBFF & AdminBFF -->|"Internal edge_net"| API
    API -.->|"127.0.0.1:8080"| Sidecar
    API -->|"Write / Lock Tx"| Primary
    API -->|"@Transactional(readOnly=true)"| Replica
    Primary ==>|"GTID Binlog Replication"| Replica
```

## 2. Phân tách Trách nhiệm các Tầng Nội bộ Backend (Clean Architecture)

Ranh giới phụ thuộc giữa các package được kiểm tra tự động bằng **ArchUnit** (`ArchitectureTest`):

| Tầng / Package | Trách nhiệm chính | Quy tắc phụ thuộc (ArchUnit) |
|---|---|---|
| `vn.edu.sales.domain..` | Chứa các thực thể bất biến (`User`, `Product`, `Order`, `OrderItem`, `IdempotencyRecord`), enum trạng thái và ngoại lệ nghiệp vụ. | **Không** phụ thuộc Spring, Jakarta, JPA, JDBC hay bất kỳ tầng ngoài nào (chỉ dùng `java..`). |
| `vn.edu.sales.application..` | Điều phối ca sử dụng (`OrderCommandService`, `OrderService`, `ProductService`, `ProductQueryService`, `OrderQueryService`, `AdminDashboardQueryService`, `CartService`, `InventoryService`, `AuthService`, `PasswordChangeService`) và định nghĩa hợp đồng `port.out`. | Chỉ phụ thuộc `java..`, `domain..` và `application..`. Tuyệt đối không phụ thuộc Web, ORM hay SQL. |
| `vn.edu.sales.api..` | Nhận HTTP request, kiểm tra Bean Validation (`@Valid`), trích xuất JWT `Authentication` và `Idempotency-Key`, ánh xạ DTO JSON và chuẩn hóa phản hồi lỗi qua `ApiExceptionHandler` (`ApiError`). | Chỉ gọi `application..` và `domain..`; **không** gọi trực tiếp `infrastructure..` hoặc `config..`. |
| `vn.edu.sales.infrastructure..` | Triển khai kỹ thuật cụ thể: JPA + Spring JDBC + `ReadWriteRoutingDataSource` (`persistence`), `InMemoryProductCache` (`cache`), JWT & BCrypt & `IpWindowRateLimiter` (`security`). | Triển khai các `port.out`; **không** phụ thuộc ngược lên `api..` hoặc `config..`. |
| `vn.edu.sales.config..` | Lắp ghép Bean (`ApplicationBeanConfig`, `CacheConfig`, `DataSourceClusterConfig`, `SecurityConfig`, `TelemetryConfig`, `OpenApiConfig`). | Tầng cấu hình duy nhất nối `application` với `infrastructure`. |

## 3. Lược đồ Cơ sở Dữ liệu (Flyway V1 – V4)

Hệ thống gồm **7 bảng nghiệp vụ** quản lý qua Flyway:
1. `users`: Tài khoản khách hàng & quản trị viên (`CUSTOMER`, `ADMIN`; `ACTIVE`, `LOCKED`).
2. `products`: Danh mục sản phẩm, giá chuẩn, `stock_quantity >= 0`, `status` (`ACTIVE`/`INACTIVE`) và cột `version` (`@Version`).
3. `orders`: Đơn hàng kèm thông tin người nhận snapshot và trạng thái (`PENDING → CONFIRMED → SHIPPING → COMPLETED` hoặc `CANCELLED`).
4. `order_items`: Chi tiết mặt hàng trong đơn (snapshot `product_name`, `unit_price`, `quantity`).
5. `cart_items`: Giỏ hàng gắn theo `(user_id, product_id)` cập nhật bằng atomic upsert.
6. `inventory_movements`: Nhật ký kiểm toán xuất/nhập/hoàn kho bất biến (`OPENING_BALANCE`, `SALE`, `SALE_REVERSAL`, `ADJUSTMENT_IN`, `ADJUSTMENT_OUT`).
7. `order_idempotency` (`V3`): Lưu vết khóa chống tạo đơn trùng `(user_id, operation, request_key)` cùng băm SHA-256 (`request_hash`) và `order_id`.
