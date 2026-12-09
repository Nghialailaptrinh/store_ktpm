# So sánh Kiến trúc Trước và Sau Cải tiến – Pha 2

## 1. Bảng Đối chiếu Kiến trúc Tổng thể

| Thành phần | Trước Pha 2 (Baseline A – `c9cc47a`) | Sau tích hợp thành viên (Baseline B – `a56f42a`) | Sau tối ưu Pha 2 (Optimized C – `f60a7bb`) |
|---|---|---|---|
| **Giao diện người dùng** | Chỉ có REST API & Swagger preview tĩnh. | Đầy đủ Next.js 16 cho Khách hàng (`(shop)`) và Quản trị (`admin`), dùng chung `ApiClient` & `AuthContext`. | Giữ nguyên giao diện thống nhất, bổ sung đóng gói `standalone` Docker & healthcheck tự động. |
| **Xử lý đặt hàng trùng lặp** | Không có Idempotency; gửi lặp 5 lần tạo ra **5 đơn hàng trùng** (BM09: 40 đơn thừa/50 request). | Có `OrderCommandService` + `CustomerCommandLock` + bảng `order_idempotency` (`V3`), khử 100% đơn trùng. | Giữ nguyên cơ chế khóa + `FOR UPDATE` trên `order_idempotency` đảm bảo an toàn trong `REPEATABLE READ`. |
| **Đọc danh sách & chi tiết sản phẩm** | Mọi request truy vấn trực tiếp DB; `searchByStatus` luôn ghép biểu thức `OR LOWER(...) LIKE ...` kể cả khi không có từ khóa. | Chưa có cache; khi tải cao (200 users) tranh chấp kết nối với luồng đặt hàng. | Tách truy vấn chuẩn theo chỉ mục `idx_products_status_id` + tầng **Cache-Aside (`CaffeineProductCache`)** có khóa Single-Flight chống Cache Stampede & vô hiệu hóa sau commit. |
| **Đọc danh sách / lịch sử đơn hàng** | **N+1 Query**: 1 câu đếm + 1 câu lấy ID (với `(? IS NULL OR ...)` phá index) + **N câu JPA `findById`** (22+ câu SQL cho trang 20 đơn). | Vẫn còn N+1 Query trong `OrderService.search()` (P95 ở BM05 = `102.66 ms`). | **`JdbcOrderReadStore` + `OrderQueryService`**: SQL động SARGable + nạp lô `orders` & `order_items` bằng `WHERE order_id IN (...)` — cố định **3 câu SQL/trang** (P95 giảm còn **`24.09 ms`**, `-76.5%`). |
| **Quản lý kết nối, luồng & timeout** | Cấu hình mặc định Spring Boot (Hikari pool 10, không đặt lock/tx timeout tường minh). | Mặc định Spring Boot (tụt thông lượng ở 200 user từ `1.635` xuống `908 RPS`). | Cấu hình rõ HikariCP (`max=20`, `connTimeout=5s`, MySQL prepStmt cache & batch rewrite), Tomcat (`maxThreads=200`), `txTimeout=10s`, `lockTimeout=5s` (đạt **`2.256,27 RPS`** ở 200 user, `+148.5%`). |
| **Bảo mật & Quan sát thực thi** | JWT + RBAC cơ bản; chưa có rate-limit chống brute-force `/api/auth/**`; không đo được số câu SQL và tỷ lệ trúng cache. | Đã cấu hình CORS đa cổng và sửa phân quyền giao diện. | Bổ sung `IpWindowRateLimiter` (`429 RATE_LIMITED`), security headers (`nosniff`, `Referrer-Policy`) và `DataSourceTelemetryRecorder` xuất chỉ số SQL/Pool/Cache qua header `/api/health`. |

## 2. Sơ đồ Luồng Truy vấn Đơn hàng & Sản phẩm: Trước vs Sau

```mermaid
sequenceDiagram
    participant C as Client
    participant API as Controller / Service
    participant Cache as ProductReadCache
    participant DB as MySQL / H2

    Note over C,DB: TRƯỚC TỐI ƯU (Baseline A/B): Đọc lịch sử 20 đơn hàng = 22+ câu SQL (N+1)
    C->>API: GET /api/orders/me?page=0&size=20
    API->>DB: SELECT user (1) + COUNT orders (2) + SELECT 20 order IDs (3)
    loop 20 lần (N+1)
        API->>DB: SELECT orders LEFT JOIN order_items WHERE o.id = ?
    end
    API-->>C: 200 OK (P95 ~ 102 - 175 ms)

    Note over C,DB: SAU TỐI ƯU (Optimized C): Batch Read + Product Cache-Aside
    C->>API: GET /api/orders/me?page=0&size=20
    API->>DB: SELECT user (1) + COUNT orders [idx] (2) + SELECT 20 orders [idx] (3) + SELECT order_items IN (...) (4)
    API-->>C: 200 OK (P95 = 24.09 ms, giảm 76.5%)

    C->>API: GET /api/products/{id}
    API->>Cache: getOrLoad(id) [Single-Flight]
    alt Cache Hit (99.8% - 100%)
        Cache-->>API: Product (0 SQL query)
    else Cache Miss
        Cache->>DB: SELECT product WHERE id = ? (1 SQL query duy nhất)
        Cache-->>API: Product
    end
    API-->>C: 200 OK (RPS = 2,926.38, P95 = 23.4 - 30.6 ms)
```

## 3. Lý do Lựa chọn các Quyết định Kiến trúc Trọng tâm

1. **Giữ kiến trúc Modular Monolith thay vì tách Microservices**:
   - Phạm vi dự án là một cửa hàng duy nhất cần đảm bảo tính nguyên tử tuyệt đối (ACID) giữa **Đơn hàng – Tồn kho – Lịch sử kho – Xóa giỏ hàng – Idempotency**. Trong Modular Monolith, một giao dịch cơ sở dữ liệu cục bộ (`SpringTransactionRunner`) giải quyết triệt để bài toán nhất quán mà không phát sinh độ trễ mạng nội bộ hay phức tạp của Saga / 2PC.
2. **Kết hợp CQRS nhẹ ở tầng Persistence (JPA cho Command, Spring JDBC cho Read/Batch)**:
   - Ghi đơn hàng/sản phẩm tận dụng JPA Entity & `@Lock(PESSIMISTIC_WRITE)` để kiểm soát vòng đời thực thể rõ ràng; trong khi đọc danh sách phân trang lớn (`JdbcOrderReadStore`) dùng Spring JDBC chiếu thẳng sang Domain `record` giúp loại bỏ hoàn toàn overhead quản lý trạng thái Persistence Context của Hibernate và khử triệt để N+1.
3. **Chọn In-Memory Bounded Cache thay vì bổ sung Redis container**:
   - Backend chạy mô hình một instance phục vụ một cửa hàng; cache nội bộ trong JVM có độ trễ nano-giây (~0 mạng nội bộ), không thêm điểm lỗi hạ tầng (SPOF), hỗ trợ khóa Single-Flight chống Cache Stampede trực tiếp qua `ConcurrentHashMap.compute`, và đồng bộ tức thời với vòng đời giao dịch Spring (`afterCommit`).
