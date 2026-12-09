# So sánh Kiến trúc Trước và Sau Cải tiến – Pha 2

## 1. Bảng Đối chiếu Kiến trúc Tổng thể

| Thành phần | Trước Pha 2 (Baseline A – `c9cc47a`) | Sau tích hợp cơ sở (Baseline B – `01c069b`) | Kiến trúc Hoàn thiện Pha 2 (Hardened + Cloud Patterns) |
|---|---|---|---|
| **Tầng Biên & Định tuyến** | Gọi thẳng cổng Backend; không có lớp chắn biên. | Trình duyệt gọi chéo cổng `:3000` → `:18081` qua CORS. | **Gatekeeper + API Gateway (Nginx `:8080`)**: một điểm vào duy nhất, mạng `db_net` cô lập `internal: true`, lọc URI nhạy cảm (`/h2-console`, `/actuator`), giới hạn body `64 KB` và rate-limit biên. |
| **Giao diện & BFF** | Chỉ có REST API & tài liệu tĩnh. | Next.js 16 cho Customer & Admin; Dashboard gọi lặp `O(N/100)` trang đơn hàng về cộng tiền bằng JS. | **Customer BFF** (`/bff/customer/storefront`) & **Admin BFF** (`/bff/admin/overview`) kết hợp SQL Aggregate `O(1)` tại DB (`GET /api/admin/dashboard/summary`). |
| **Đồng thời Giỏ hàng & Đặt đơn** | Không có Idempotency; gửi lặp tạo đơn trùng. | `OrderCommandService` khóa khách hàng khi có `Idempotency-Key`, nhưng `CartService` (`put`/`remove`/`clear`) chưa đồng bộ khóa và `addItemToCart` dùng `GET → PUT` dễ mất cập nhật. | Đồng bộ `CustomerCommandLock` cho **mọi** thao tác ghi giỏ & checkout, atomic upsert `ON DUPLICATE KEY UPDATE`, cộng dồn nguyên tử `POST /api/cart/items/{id}/increment`, tách khóa `cart_items` khỏi `JOIN products`. |
| **Cơ sở dữ liệu & Cụm Đọc/Ghi** | 1 DB đơn; danh sách đơn bị **N+1 Query** (22+ câu SQL/trang). | 1 DB đơn; vẫn còn N+1 ở đơn hàng và tranh chấp pool giữa luồng đọc và luồng đặt hàng. | Khử N+1 xuống **3 câu SQL/trang** (`JdbcOrderReadStore` + Index `V4`) + **MySQL 8.4 Primary–Replica Cluster** (`LazyConnectionDataSourceProxy` + `ReadWriteRoutingDataSource` tách `@Transactional(readOnly=true)` sang Replica). |
| **Hệ thống Cache** | Không có cache. | Không có cache. | **`InMemoryProductCache`** (Cache-Aside, giới hạn kích thước, TTL đơn điệu, khóa Single-Flight chống Cache Stampede, xóa cache 2 pha `immediate + afterCommit`). |
| **Quan sát & Bảo mật** | JWT + RBAC cơ bản, không có telemetry hay rate-limit. | Thêm `IpWindowRateLimiter` nhưng lệch tên property YAML và chưa dọn bộ nhớ IP cũ. | Thống nhất cấu hình Rate Limit + tự động dọn IP hết hạn; bổ sung **Telemetry Sidecar** (`network_mode: service:api`) thu thập chỉ số SQL/Cache/HikariCP độc lập. |

## 2. Đánh giá Lựa chọn Mẫu Đám mây (Vì sao Chọn 4 Mẫu và Từ chối Ambassador)

| Mẫu kiến trúc | Quyết định | Lý do Kỹ thuật & Thực nghiệm |
|---|:---:|---|
| **Gatekeeper + API Gateway** | **Áp dụng** | Giảm tải xác thực/lọc request độc hại ngay ở tầng C (Nginx) trước khi chạm tới JVM Tomcat threads; giấu hoàn toàn mạng cơ sở dữ liệu (`internal: true`) và thống nhất origin cho trình duyệt. |
| **Database Cluster (Primary–Replica)** | **Áp dụng** | Tải thương mại điện tử thiên về đọc (`85%+` ở `BM10`). Đẩy truy vấn danh mục, tìm kiếm và lịch sử đơn sang Replica giúp giải phóng kết nối và lock cho giao dịch đặt hàng trên Primary. Toàn bộ luồng `CartService`, `FOR UPDATE` và `IdempotencyStore` giữ chặt trên Primary nên **không bao giờ bị oversell do Replication Lag** (đã kiểm chứng bằng `ReadWriteRoutingDataSourceIT`). |
| **Backend for Frontend (BFF)** | **Áp dụng** | Màn hình Admin cần tổng hợp `summary + recentOrders + lowStockAlerts`, trong khi trang chủ Khách hàng cần `featuredProducts + cartSummary`. Đặt 2 BFF ngay trên Next.js Server tận dụng hạ tầng sẵn có mà không sinh thêm container trung gian dư thừa. |
| **Observability Sidecar** | **Áp dụng (profile `cluster`)** | Tách tiến trình thu thập/ghi log telemetry khỏi JVM chính nhưng vẫn đọc qua loopback `127.0.0.1` với độ trễ bằng 0 nhờ dùng chung network namespace. |
| **Ambassador (Outbound Proxy)** | **Không áp dụng** | Ambassador chỉ phát huy giá trị khi ứng dụng gọi ra nhiều dịch vụ bên ngoài không tin cậy (cổng thanh toán VNPay/Stripe, SMS gateway, external microservices) cần bọc retry/circuit-breaker/mTLS độc lập ngôn ngữ. Hiện `store_ktpm` là Modular Monolith tự chủ chưa gọi API bên thứ 3; chèn Ambassador vào giữa `api` và `mysql` chỉ làm tăng thêm 1 chặng proxy TCP kéo dài thời gian giữ khóa `FOR UPDATE`. |
