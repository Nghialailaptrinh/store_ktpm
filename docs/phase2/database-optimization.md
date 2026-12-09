# Tối ưu Cơ sở Dữ liệu, Truy vấn và Phân trang – Pha 2

## 1. Kiểm toán Các Truy vấn Trọng tâm Trước Tối ưu

| Chức năng / API | Hiện trạng trước tối ưu (Baseline A & B) | Vấn đề phát hiện |
|---|---|---|
| `GET /api/orders/me` & `GET /api/admin/orders` | `JdbcOrderSearchStore` lấy danh sách `id` bằng mệnh đề `WHERE (? IS NULL OR user_id=?) AND (? IS NULL OR status=?)`, sau đó `OrderService` lặp `forEach` gọi `orderRepository.findById(id)` | **N+1 Query nghiêm trọng** (`1 + 1 + N` câu SQL/trang) + biểu thức `(? IS NULL OR ...)` cản trở MySQL dùng B-Tree Range Scan, phải quét bảng và `filesort`. |
| `GET /api/products?page=0&size=20` | Gọi chung `searchByStatus` có điều kiện `(:query = '' OR LOWER(p.name) LIKE ... OR LOWER(p.sku) LIKE ...)` + chỉ có index `(status, created_at)` trong khi sắp xếp theo `ORDER BY id DESC` | Không tận dụng được thứ tự index cho `ORDER BY id DESC`, phát sinh chi phí đánh giá biểu thức `OR` trên cả `SELECT` lẫn `COUNT(*)`. |
| `PUT /api/cart/items/{productId}` | Chạy `SELECT COUNT(*)` trước rồi mới `UPDATE` hoặc `INSERT` | Tốn 2 vòng lặp mạng (round-trip) cho thao tác tăng/giảm số lượng vốn rất phổ biến. |
| `POST /api/orders` & `PATCH .../status` | `OrderRepositoryAdapter.save` luôn gọi `entityManager.refresh(saved)` sau `saveAndFlush` | Phát sinh thêm 1 câu `SELECT orders LEFT JOIN order_items` dư thừa trên mỗi lần tạo/cập nhật đơn dù Hibernate 6 đã điền sẵn `@CreationTimestamp`/`@UpdateTimestamp`. |

## 2. Các Kỹ thuật Tối ưu Đã Triển khai

### 2.1. Khử triệt để N+1 Query bằng Batch Read Projection (`JdbcOrderReadStore`)
- Tạo cổng `OrderReadStore` và adapter `JdbcOrderReadStore` kết hợp `OrderQueryService`:
  1. Sinh câu lệnh SQL động **SARGable** (chỉ gắn `AND user_id = ?`, `AND status = ?`, `AND order_code LIKE ?` khi tham số thực sự có giá trị).
  2. Lấy toàn bộ dòng `orders` của trang hiện tại trong **1 câu SQL**.
  3. Gom danh sách `orderIds` trên trang và nạp toàn bộ chi tiết mặt hàng trong **1 câu SQL duy nhất**:
     ```sql
     SELECT id, order_id, product_id, product_name, unit_price, quantity
     FROM order_items
     WHERE order_id IN (?, ?, ..., ?)
     ORDER BY order_id ASC, id ASC
     ```
  4. Ghép vào `Order` record bất biến trong bộ nhớ với độ phức tạp $O(N)$.
- **Kết quả đo thực tế (BM05 – trang 20 đơn hàng)**: Số câu truy vấn giảm từ **23 câu SQL/request** xuống cố định **4 câu SQL/request** (gồm 1 câu kiểm tra user + 3 câu đơn hàng), đẩy thông lượng từ `410.48 RPS` (A) / `657.26 RPS` (B) lên **`1,550.38 RPS` (C)** và giảm độ trễ P95 **-76.5%** (từ `102.66 ms` xuống **`24.09 ms`**).

### 2.2. Tách Truy vấn Danh mục Sản phẩm Chuẩn Index (`SpringDataProductRepository`)
- Tách riêng phương thức `findByStatusOrderByIdDesc(ProductStatus status, Pageable pageable)` trong `ProductRepositoryAdapter.searchActive(...)` khi chuỗi tìm kiếm rỗng, chỉ gọi `searchByStatus` khi người dùng thực sự nhập từ khóa.
- Kết hợp composite index `idx_products_status_id (status, id DESC)`, các truy vấn phân trang sâu (BM04, trang 20–44 trên 1.000 sản phẩm không qua cache) đọc thẳng theo thứ tự lá B-Tree mà không cần `Using filesort`.

### 2.3. Thiết kế Chỉ mục Migration `V4__query_indexes.sql`
Toàn bộ chỉ mục mới được quản lý qua Flyway migration `V4__query_indexes.sql` (và đồng bộ vào `schema-h2.sql`), bám sát điều kiện `WHERE`, `JOIN` và `ORDER BY` thực tế:

| Chỉ mục | Bảng & Cột | Truy vấn được tối ưu & Lý do |
|---|---|---|
| `idx_products_status_id` | `products (status, id DESC)` | Phục vụ trực tiếp `WHERE status = 'ACTIVE' ORDER BY id DESC LIMIT ? OFFSET ?` không cần sắp xếp ngoài (`filesort`). |
| `idx_products_sku_lower` | `products (sku)` | Hỗ trợ tra cứu và đối chiếu mã SKU. |
| `idx_orders_user_created_id` | `orders (user_id, created_at DESC, id DESC)` | Phục vụ `GET /api/orders/me` của khách hàng với thứ tự sắp xếp ổn định kép `(created_at DESC, id DESC)`. |
| `idx_orders_user_status_created_id` | `orders (user_id, status, created_at DESC, id DESC)` | Phục vụ lọc đơn hàng cá nhân theo trạng thái mà không phải quét toàn bộ đơn của user. |
| `idx_orders_status_created_id` | `orders (status, created_at DESC, id DESC)` | Phục vụ trang quản trị lọc đơn theo trạng thái (`PENDING`, `COMPLETED` trên Dashboard & Admin Orders). |
| `idx_orders_created_id` | `orders (created_at DESC, id DESC)` | Phục vụ trang quản trị xem toàn bộ đơn mới nhất toàn hệ thống không cần `filesort`. |
| `idx_order_items_order_id_id` | `order_items (order_id, id)` | Tăng tốc truy vấn nạp lô `WHERE order_id IN (...) ORDER BY order_id ASC, id ASC`. |
| `idx_inventory_product_created_id` | `inventory_movements (product_id, created_at, id)` | Phục vụ xem lịch sử biến động tồn kho theo đúng thứ tự thời gian mà không cần sắp xếp lại. |

Các câu lệnh kiểm chứng kế hoạch thực thi (`EXPLAIN`) được lưu sẵn tại `performance/query-profile.sql`.

### 2.4. Chuẩn hóa Server-Side Pagination & Search
- Mọi API danh sách (`GET /api/products`, `GET /api/products/search`, `GET /api/orders/me`, `GET /api/orders/me/search`, `GET /api/admin/orders`, `GET /api/admin/orders/search`) đều phân trang hoàn toàn ở phía cơ sở dữ liệu:
  - `page` mặc định `0` (`>= 0`), `size` mặc định `20` (ràng buộc chặt `1..100`; ngoài khoảng trả `400 INVALID_REQUEST`).
  - Thứ tự sắp xếp ổn định tuyệt đối nhờ cột khóa chính làm tie-breaker (`ORDER BY id DESC` cho sản phẩm, `ORDER BY created_at DESC, id DESC` cho đơn hàng).
  - Trả đầy đủ metadata `{ items, page, size, totalElements, totalPages }` và xử lý an toàn khi trang rỗng hoặc vượt quá `totalPages`.
