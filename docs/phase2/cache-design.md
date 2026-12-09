# Thiết kế Hệ thống Cache Sản phẩm – Pha 2

## 1. Đánh giá và Lựa chọn Phương án Cache

| Phương án | Ưu điểm | Nhược điểm | Quyết định |
|---|---|---|---|
| **Không dùng Cache** | Đơn giản nhất, không cần vô hiệu hóa. | Mọi lượt xem trang chủ, danh sách và chi tiết sản phẩm đều đánh vào DB, gây nghẽn connection pool khi tải cao. | Loại |
| **Local In-Memory Bounded Cache (`CaffeineProductCache`)** | Độ trễ truy xuất cỡ micro-giây trong RAM JVM, không tốn hop mạng, không thêm container hạ tầng, dễ gắn chặt với `TransactionSynchronizationManager` và khóa Single-Flight. | Cache nằm trong từng tiến trình JVM (phù hợp hoàn hảo với kiến trúc Single-Store Monolith hiện tại). | **Lựa chọn chính thức** |
| **Distributed Cache (Redis)** | Chia sẻ cache giữa nhiều bản sao backend. | Tăng độ phức tạp triển khai container, thêm độ trễ mạng tuần tự hóa JSON và nguy cơ lỗi kết nối mới, vượt quá nhu cầu thực tế của mô hình một cửa hàng. | Không bổ sung hạ tầng dư thừa |

## 2. Đặc tả Thiết kế `ProductReadCache` & `CaffeineProductCache`

Hệ thống triển khai mô hình **Cache-Aside (Read-Through với khóa Single-Flight + Invalidate-After-Commit)** thông qua port `vn.edu.sales.application.port.out.ProductReadCache` và adapter `vn.edu.sales.infrastructure.cache.CaffeineProductCache`:

| Tham số thiết kế | Cấu hình mặc định | Giải thích kỹ thuật |
|---|---|---|
| **Vùng cache 1: Chi tiết sản phẩm** | Key: `Long productId`<br/>Max: `5.000` bản ghi<br/>TTL: `60 giây` | Lưu đối tượng bất biến `Product` có trạng thái `ACTIVE`. Sản phẩm `INACTIVE` hoặc không tồn tại không được lưu dương tính. |
| **Vùng cache 2: Trang danh sách & tìm kiếm** | Key: `"{normalizedQuery}\|{page}\|{size}"`<br/>Max: `500` trang (chỉ cache `page <= 9`)<br/>TTL: `30 giây` | Tăng tốc các trang đầu (`page 0..9`) có tần suất đọc cao nhất; từ chối cache các trang phân trang quá sâu (`page > 9`) để chống tràn bộ nhớ (cache pollution). |
| **Giới hạn bộ nhớ & Eviction** | Tối đa `5.000` item + `500` page, thu hồi theo hạn TTL đơn điệu (`System.nanoTime()`) kết hợp LRU-approximate (`lastAccessNanos`). | Đảm bảo mức tiêu thụ RAM của cache chỉ vài MB, không bao giờ gây `OutOfMemoryError`. |
| **Chống Cache Stampede (Single-Flight)** | `ConcurrentHashMap.compute(key, ...)` | Khi khóa hết hạn hoặc vừa bị xóa và có hàng trăm người dùng cùng đọc một sản phẩm tại cùng thời điểm, chỉ **1 luồng duy nhất** thực thi câu lệnh SQL nạp từ DB; các luồng còn lại nhận ngay kết quả vừa nạp (**chứng minh ở BM07: 500 request đồng thời chỉ phát sinh đúng 1 câu SQL, Hit Ratio = 99.8%**). |
| **Xử lý khi Cache lỗi (Fail-Open)** | Bắt `RuntimeException`, ghi log cảnh báo và đọc trực tiếp từ `ProductRepository`. | Lỗi tầng cache không bao giờ làm gián đoạn nghiệp vụ đọc sản phẩm. |

## 3. Cơ chế Vô hiệu hóa Nhất quán Sau Giao dịch (`Post-Commit Invalidation`)

Một bài toán kinh điển của Cache-Aside là **đua dữ liệu giữa giao dịch ghi chưa commit và luồng đọc đồng thời**: nếu chỉ xóa cache trước khi DB commit, một luồng đọc khác có thể đọc dữ liệu cũ từ DB và nạp ngược lại vào cache trước khi giao dịch ghi kịp commit.

`CaffeineProductCache` giải quyết triệt để bằng cơ chế **kép** dựa trên `TransactionSynchronizationManager`:
1. **Xóa tức thời** bản ghi `productById` tương ứng và làm sạch `productPages` ngay khi lệnh ghi được gọi.
2. **Đăng ký callback `afterCommit()`** với giao dịch Spring hiện hành để thực hiện vô hiệu hóa lần hai ngay sau thời điểm DB commit thành công.
3. **Không bao giờ ghi dữ liệu chưa commit vào cache**: Nếu giao dịch bị rollback (ví dụ cập nhật lỗi hoặc hết kho), DB giữ nguyên trạng thái cũ và luồng đọc tiếp theo sẽ nạp lại đúng dữ liệu chính thức từ DB.

Các điểm kích hoạt vô hiệu hóa tự động đã phủ kín 100% đường ghi tồn kho/sản phẩm:
- `ProductService.create`, `update`, `updateStock`, `delete` (quản trị sản phẩm).
- `InventoryService.adjust` (phiếu điều chỉnh kho của Admin).
- `OrderService.create` (trừ kho khi khách đặt đơn / checkout giỏ) và `OrderService.restoreStock` (hoàn kho khi khách hoặc Admin hủy đơn).

## 4. Nguyên tắc An toàn Nghiệp vụ Tuyệt đối

Dữ liệu trong `ProductReadCache` **chỉ phục vụ hiển thị và tra cứu đọc** (`GET /api/products`, `GET /api/products/search`, `GET /api/products/{id}`). Các luồng quyết định nghiệp vụ quan trọng **không bao giờ đọc từ cache**:
- **Kiểm tra tồn kho & lấy giá bán khi đặt hàng / checkout**: `OrderService.create` luôn đọc trực tiếp từ DB bằng khóa bi quan `productRepository.findAllByIdsForUpdate(ids)`.
- **Kiểm tra quyền truy cập & trạng thái tài khoản**: Luôn xác thực qua JWT và kiểm tra trạng thái `ACTIVE` trực tiếp từ `UserRepository`.
