# Kiểm soát đồng thời và giao dịch đặt hàng

## So sánh cơ chế khóa

| Cơ chế | Cách hoạt động | Ưu điểm | Hạn chế |
|---|---|---|---|
| Pessimistic locking (`SELECT ... FOR UPDATE`) | Khóa dòng sản phẩm hoặc khách hàng trong giao dịch MySQL | Ngăn oversell và replay cạnh tranh; thứ tự cập nhật xác định | Chờ lock, có thể timeout/deadlock dưới tải cao |
| Optimistic locking (`@Version`) | Kiểm tra version lúc cập nhật; chênh version trả lỗi | Phù hợp thao tác đọc nhiều, ghi ít | Gửi lại request hoặc đánh giá xung đột |
| Atomic SQL update | Cập nhật tồn kho bằng điều kiện `stock_quantity >= quantity` | Đơn giản, rút ngắn critical section | Cần tách rõ rollback và thao tác liên quan |

Hệ thống sử dụng khóa bi quan cho sản phẩm và khóa câu lệnh theo khách hàng
trong luồng tạo đơn/checkout. Tồn kho được khóa theo thứ tự ID để giảm khả năng
deadlock. `saveAllAndFlush` bắt lỗi khóa/ràng buộc ngay trong transaction thay
vì để tới commit.

## Chống oversell và đặt trùng

- Mỗi giao dịch đặt hàng khóa các dòng sản phẩm cần thiết, kiểm tra
  `stockQuantity` và trừ tồn kho trước khi lưu đơn.
- `Idempotency-Key` kết hợp `(userId, operation, key)` xác định một câu lệnh.
  Bản ghi idempotency được đọc bằng `FOR UPDATE`; cùng key và payload replay trả
  lại đơn gốc, còn cùng key nhưng payload khác trả `409 IDEMPOTENCY_CONFLICT`.
- `CustomerCommandLock` khóa dòng khách hàng để hai request cùng khách hàng
  không xử lý key cạnh tranh.
- Các request hủy đơn khóa dòng đơn hàng; hủy PENDING chỉ hoàn kho một lần vì
  trạng thái chuyển sang CANCELLED trong cùng transaction.

## Biên giao dịch và rollback

Tạo hoặc checkout đơn chạy trong một transaction: khóa khách hàng/sản phẩm,
kiểm tra tồn kho, flush dữ liệu tồn kho, lưu đơn và bản ghi inventory/idempotency.
Nếu bất kỳ bước nào lỗi, transaction rollback toàn bộ tồn kho, đơn hàng, giỏ hàng
và movement. Cache sản phẩm chỉ được xóa sau commit để tránh làm cũ dữ liệu.
Lock timeout hoặc deadlock được ánh xạ thành lỗi đồng thời; client nên retry với
cùng `Idempotency-Key` khi lỗi liên quan đến transaction.
