# Kiến trúc Hệ thống Hoàn chỉnh – Pha 2

## 1. Tổng quan Hệ thống

Hệ thống **Single Store E-Commerce (`store_ktpm`)** được tổ chức theo mô hình **Modular Monolith kết hợp Clean / Hexagonal Architecture** ở phía Backend (Spring Boot 3.5, Java 21) và **Feature-Sliced App Router** ở phía Frontend (Next.js 16, React 19, TypeScript), kết nối với MySQL 8.4 (hoặc H2 chế độ MySQL khi phát triển/kiểm thử cô lập).

```mermaid
flowchart TD
    subgraph Client["Frontend (Next.js 16 / React 19 / TypeScript)"]
        ShopUI["Giao diện Khách hàng<br/>(/, /products, /cart, /checkout, /orders)"]
        AdminUI["Giao diện Quản trị<br/>(/admin, /admin/products, /admin/inventory, /admin/orders)"]
        SharedLib["Tầng dùng chung<br/>(ApiClient + JWT Storage + IdempotencyKey + Types + Formatters)"]
        ShopUI --> SharedLib
        AdminUI --> SharedLib
    end

    subgraph Backend["Backend Modular Monolith (Spring Boot 3.5 / Java 21)"]
        SecFilter["SecurityChain: CORS + IpWindowRateLimiter + JwtAuthenticationFilter"]
        Controllers["API Layer (vn.edu.sales.api.*)<br/>Auth / User / Product / Order / Cart / Inventory / Health"]
        Services["Application Services (vn.edu.sales.application.service)<br/>OrderCommandService, OrderService, OrderQueryService,<br/>ProductService, ProductQueryService, CartService, InventoryService, AuthService"]
        Ports["Output Ports (vn.edu.sales.application.port.out)<br/>Repositories, OrderReadStore, ProductReadCache, IdempotencyStore, CustomerCommandLock"]
        Domain["Domain Layer (vn.edu.sales.domain.*)<br/>Immutable Records (Product, Order, OrderItem, User, IdempotencyRecord) + Exceptions"]
        CacheAdapter["Local Bounded Cache (CaffeineProductCache)<br/>Single-Flight + Monotonic TTL + Post-Commit Invalidation"]
        Persistence["Persistence Adapters (JPA + Spring JDBC)<br/>ProductRepositoryAdapter, OrderRepositoryAdapter, JdbcOrderReadStore,<br/>JdbcCartStore, JdbcInventoryStore, JdbcIdempotencyStore, JdbcCustomerCommandLock"]

        SecFilter --> Controllers
        Controllers --> Services
        Services --> Domain
        Services --> Ports
        Ports -.-> CacheAdapter
        Ports -.-> Persistence
    end

    DB[("MySQL 8.4 / H2 (InnoDB)<br/>users, products, orders, order_items,<br/>cart_items, inventory_movements, order_idempotency")]

    SharedLib -->|"REST JSON + Bearer JWT + Idempotency-Key"| SecFilter
    Persistence -->|"HikariCP + DataSourceTelemetryRecorder"| DB
```

## 2. Phân tách Trách nhiệm các Tầng (Clean Architecture)

Ranh giới phụ thuộc giữa các package được kiểm tra tự động bằng **ArchUnit** (`ArchitectureTest`):

| Tầng / Package | Trách nhiệm chính | Quy tắc phụ thuộc (ArchUnit) |
|---|---|---|
| `vn.edu.sales.domain..` | Chứa các thực thể bất biến (`User`, `Product`, `Order`, `OrderItem`, `IdempotencyRecord`), enum trạng thái và ngoại lệ nghiệp vụ. | **Không** phụ thuộc Spring, Jakarta, JPA, JDBC hay bất kỳ tầng ngoài nào (chỉ dùng `java..`). |
| `vn.edu.sales.application..` | Điều phối ca sử dụng (`OrderCommandService`, `OrderService`, `ProductService`, `ProductQueryService`, `OrderQueryService`, `CartService`, `InventoryService`, `AuthService`, `PasswordChangeService`) và định nghĩa hợp đồng `port.out`. | Chỉ phụ thuộc `java..`, `domain..` và `application..`. Tuyệt đối không phụ thuộc Web, ORM hay SQL. |
| `vn.edu.sales.api..` | Nhận HTTP request, kiểm tra Bean Validation (`@Valid`), trích xuất JWT `Authentication` và `Idempotency-Key`, ánh xạ DTO JSON và chuẩn hóa phản hồi lỗi qua `ApiExceptionHandler` (`ApiError`). | Chỉ gọi `application..` và `domain..`; **không** gọi trực tiếp `infrastructure..` hoặc `config..`. |
| `vn.edu.sales.infrastructure..` | Triển khai kỹ thuật cụ thể: JPA + Spring JDBC (`persistence`), Cache trong bộ nhớ (`cache`), JWT & BCrypt & Rate Limiter (`security`), khởi tạo dữ liệu (`bootstrap`). | Triển khai các `port.out`; **không** phụ thuộc ngược lên `api..` hoặc `config..`. |
| `vn.edu.sales.config..` | Nối kết Bean (`ApplicationBeanConfig`, `CacheConfig`, `SecurityConfig`, `TelemetryConfig`, `OpenApiConfig`). | Tầng lắp ghép duy nhất được phép nhìn thấy cả `application` và `infrastructure`. |

## 3. Kiến trúc Frontend Thống nhất (`frontend/src`)

Cả phân hệ khách hàng và phân hệ quản trị nằm chung trong một ứng dụng Next.js App Router duy nhất nhưng tách biệt rõ layout và phân quyền:

- `app/(auth)/`: Trang `/login`, `/register` (tự động điều hướng `ADMIN` vào `/admin` và `CUSTOMER` về trang mua hàng).
- `app/(shop)/`: Trang chủ `/`, danh sách & tìm kiếm sản phẩm `/products`, chi tiết `/products/[id]`, giỏ hàng `/cart`, thanh toán `/checkout` (gửi `POST /api/cart/checkout` kèm `Idempotency-Key`), lịch sử & chi tiết đơn hàng `/orders`, `/orders/[id]`.
- `app/admin/`: Layout bảo vệ quyền `ADMIN` (`AdminLayout`), bảng điều khiển `/admin`, quản lý sản phẩm `/admin/products`, quản lý xuất nhập tồn kho `/admin/inventory`, quản lý & duyệt trạng thái đơn hàng `/admin/orders`.
- `lib/` & `features/*/api/`: Hợp nhất một `ApiClient` duy nhất (`src/lib/http/client.ts`) tự động đính kèm Bearer JWT từ `localStorage`, đồng bộ chuẩn hóa lỗi `ApiRequestError`, dùng chung `ORDER_STATUS_LABEL`, `ORDER_STATUS_TRANSITIONS` (`src/lib/order.ts`) và bộ định dạng `formatVND`, `formatDateTime` (`src/lib/format.ts`).

## 4. Lược đồ Cơ sở Dữ liệu (Flyway V1 – V4)

Hệ thống gồm **7 bảng nghiệp vụ** quản lý qua Flyway:
1. `users`: Tài khoản khách hàng & quản trị viên (`CUSTOMER`, `ADMIN`; `ACTIVE`, `LOCKED`).
2. `products`: Danh mục sản phẩm, giá chuẩn, `stock_quantity >= 0`, `status` (`ACTIVE`/`INACTIVE`) và cột `version` (`@Version`).
3. `orders`: Đơn hàng kèm thông tin người nhận snapshot và trạng thái (`PENDING → CONFIRMED → SHIPPING → COMPLETED` hoặc `CANCELLED`).
4. `order_items`: Chi tiết mặt hàng trong đơn (snapshot `product_name`, `unit_price`, `quantity`).
5. `cart_items`: Giỏ hàng gắn theo `(user_id, product_id)`.
6. `inventory_movements`: Nhật ký kiểm toán xuất/nhập/hoàn kho bất biến (`OPENING_BALANCE`, `SALE`, `SALE_REVERSAL`, `ADJUSTMENT_IN`, `ADJUSTMENT_OUT`) với ràng buộc `stock_after = stock_before + quantity_change`.
7. `order_idempotency` (`V3`): Lưu vết khóa chống tạo đơn trùng `(user_id, operation, request_key)` cùng băm SHA-256 của request (`request_hash`) và `order_id` kết quả.
