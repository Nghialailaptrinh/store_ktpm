# Công việc tuần 1 và hoàn thiện Idempotency

Tài liệu ghi lại phần việc backend thuộc Thành viên 1 trong
[`Cong_viec_tuan_1.md`](Cong_viec_tuan_1.md), cùng các bổ sung để hoàn thiện
idempotency sau phần triển khai ban đầu. Phần liệt kê phân biệt file tạo mới
với file đã có và được chỉnh sửa.

## 1. Công việc tuần 1 — xử lý đặt hàng đồng thời

### File tạo mới

- `src/main/java/vn/edu/sales/domain/model/IdempotencyOperation.java` —
  phân biệt thao tác `CREATE_ORDER` và `CHECKOUT_CART`.
- `src/main/java/vn/edu/sales/domain/model/IdempotencyRecord.java` —
  mô hình lưu key, fingerprint request, đơn hàng tương ứng và thời điểm tạo.
- `src/main/java/vn/edu/sales/application/port/out/IdempotencyStore.java` —
  hợp đồng tìm/lưu kết quả idempotency.
- `src/main/java/vn/edu/sales/application/port/out/CustomerCommandLock.java` —
  hợp đồng khóa thao tác theo khách hàng.
- `src/main/java/vn/edu/sales/application/service/OrderCommandService.java` —
  điều phối tạo đơn/checkout một lần, xử lý key và trả lại đơn đã tạo khi request
  được gửi lại.
- `src/main/java/vn/edu/sales/application/service/OrderRequestFingerprint.java` —
  tạo SHA-256 fingerprint cho payload đặt đơn và checkout.
- `src/main/java/vn/edu/sales/domain/exception/IdempotencyConflictException.java` —
  biểu diễn trường hợp một key được dùng với request khác.
- `src/main/java/vn/edu/sales/infrastructure/persistence/order/JdbcIdempotencyStore.java` —
  adapter JDBC lưu và đọc bản ghi idempotency.
- `src/main/java/vn/edu/sales/infrastructure/persistence/order/JdbcCustomerCommandLock.java` —
  adapter JDBC khóa bản ghi khách hàng trong transaction.
- `src/main/resources/db/migration/V3__order_idempotency.sql` —
  tạo bảng, khóa duy nhất và các khóa ngoại cho MySQL.
- `src/test/java/vn/edu/sales/application/service/OrderCommandServiceTest.java` —
  kiểm thử service cho lưu record, replay, conflict và validate key.
- `src/test/java/vn/edu/sales/api/OrderIdempotencyApiIT.java` —
  kiểm thử API tạo đơn có idempotency.

### File đã có được chỉnh sửa

- `src/main/java/vn/edu/sales/api/order/OrderController.java` và
  `CartController.java` — nhận header `Idempotency-Key` cho tạo đơn trực tiếp
  và checkout giỏ hàng.
- `src/main/java/vn/edu/sales/api/common/ApiExceptionHandler.java` — ánh xạ
  idempotency conflict thành lỗi HTTP `409`.
- `src/main/java/vn/edu/sales/config/ApplicationBeanConfig.java` — đăng ký
  `OrderCommandService` và các dependency.
- `src/main/resources/schema-h2.sql` — tạo bảng idempotency cho H2.
- `src/test/java/vn/edu/sales/application/service/OrderServiceTest.java`,
  `src/test/java/vn/edu/sales/application/service/ProductServiceTest.java`,
  `src/test/java/vn/edu/sales/infrastructure/persistence/CartAndOrderSearchPersistenceTest.java`,
  `InventoryPersistenceTest.java`, `ProductAuditAndSeedIT.java`,
  `ProductPersistenceTest.java` và
  `src/test/java/vn/edu/sales/support/MemberAApiTestSupport.java` — cập nhật test,
  fixture hoặc dọn dữ liệu tương ứng với thay đổi backend.

## 2. Bổ sung kiểm thử checkout cạnh tranh MySQL

- Tạo `src/test/java/vn/edu/sales/api/MySqlCheckoutConcurrencyIT.java` để kiểm
  tra hai request checkout đồng thời dùng cùng key chỉ tạo một đơn, trừ kho một
  lần và xóa giỏ một lần.
- Xóa test cũ `src/test/java/vn/edu/sales/api/MySqlConcurrencyIT.java` trong
  thay đổi hiện có của working tree.
- Test MySQL có điều kiện chạy bằng system property và profile `mysql`; không
  chạy trong các test H2 mặc định.

## 3. Hoàn thiện idempotency sau triển khai ban đầu

### File đã có được chỉnh sửa

- `src/main/java/vn/edu/sales/api/order/OrderController.java` và
  `CartController.java` — nếu client gửi header rỗng thì không còn âm thầm bỏ
  qua idempotency để tạo đơn mới; tài liệu OpenAPI cho header cũng được bổ sung.
- `src/main/java/vn/edu/sales/application/service/OrderCommandService.java` —
  chuẩn hóa khoảng trắng đầu/cuối của key trước khi dùng; key rỗng và key quá
  dài bị từ chối.
- `src/main/java/vn/edu/sales/application/service/OrderRequestFingerprint.java` —
  mã hóa fingerprint theo từng trường có độ dài, tránh hai payload khác nhau
  tạo cùng chuỗi đầu vào do chứa ký tự phân cách.
- `src/main/java/vn/edu/sales/domain/model/IdempotencyRecord.java` —
  bắt buộc các trường cần thiết, bao gồm operation, không cho tạo record thiếu
  dữ liệu.
- `src/main/java/vn/edu/sales/infrastructure/persistence/order/JdbcIdempotencyStore.java` —
  bỏ fallback operation/thời gian ngầm; dữ liệu record không hợp lệ được thể
  hiện rõ thay vì giả định giá trị mặc định.
- `src/test/java/vn/edu/sales/api/OrderIdempotencyApiIT.java` — thêm kiểm thử
  checkout replay, key có khoảng trắng, payload khác trả `409`, key trắng bị
  từ chối và fingerprint phân biệt payload chứa dấu phân cách.
- `README.md` và `docs/openapi.json` — mô tả cách dùng key, hành vi replay,
  conflict và giới hạn độ dài.

## 4. Kết quả kiểm tra

- `OrderCommandServiceTest` và `OrderIdempotencyApiIT`: 9 test thành công.
- `python -m unittest discover -s scripts -p test_openapi.py`: 8 test thành công.
- `git diff --check`: không phát hiện lỗi whitespace.

## 5. Hành vi API sau khi hoàn thiện

`POST /api/orders` và `POST /api/cart/checkout` chấp nhận header tùy chọn
`Idempotency-Key`, tối đa 120 ký tự. Cùng khách hàng, endpoint, key và nội dung
thì API trả lại đơn đã tạo, không trừ kho lần nữa. Dùng key đó với payload khác
trả `409 IDEMPOTENCY_CONFLICT`. Nếu không gửi header, request vẫn được xử lý như
một lần tạo mới để tương thích client cũ; nếu có gửi nhưng key rỗng thì trả lỗi
`400`.
