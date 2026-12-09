# Báo cáo Kiểm thử Toàn Hệ thống – Pha 2

## 1. Tổng hợp Kết quả Thực thi Kiểm thử

| Nhóm kiểm thử | Công cụ thực thi | Tổng số Test | PASS | FAIL | SKIP | Ghi chú |
|---|---|---:|---:|---:|---:|---|
| **Backend Unit & API/Persistence Tests (Surefire)** | Maven Surefire (`JUnit 5`) | **143** | **143** | 0 | 0 | 100% PASS |
| **Backend Concurrency, Security & Performance ITs (Failsafe)** | Maven Failsafe (`JUnit 5`) | **17** | **12** | 0 | **5** | 5 test MySQL-only (`MySqlCheckoutConcurrencyIT`, `MySqlConcurrencyIT`) kích hoạt bằng `-Dmysql.it.enabled=true` |
| **OpenAPI, HTTP Demo & MySQL Smoke Unit Tests** | Python `unittest` (`scripts/test_*.py`) | **27** | **27** | 0 | 0 | 100% PASS |
| **Load Benchmark Report Generator Tests** | Python `unittest` (`performance/test_report.py`) | **2** | **2** | 0 | 0 | 100% PASS |
| **Frontend TypeScript & Production Build** | Next.js `16.4.6` + `tsc` (13 routes) | **13 routes** | **13** | 0 | 0 | 100% PASS |
| **TỔNG CỘNG BỘ TEST TỰ ĐỘNG** | | **189** | **184** | **0** | **5** | **0 FAIL / 0 ERROR** |

## 2. Chi tiết Các Bộ Test Backend Java

### 2.1. Unit Tests & Architecture Rules
- `ArchitectureTest` (4 tests): Kiểm chứng tự động bằng ArchUnit rằng `domain` độc lập framework, `application` chỉ phụ thuộc `domain` và `java`, `api` và `infrastructure` không gọi chéo nhau (đã cập nhật rà soát toàn bộ class mới Tuần 1 & Tuần 2).
- `AuthServiceTest` (4 tests): Đăng ký, chuẩn hóa email chữ thường, từ chối trùng email, đăng nhập và từ chối tài khoản bị khóa.
- `PasswordChangeServiceTest` (12 tests): Ràng buộc độ mạnh mật khẩu mới, xác minh mật khẩu cũ, từ chối mật khẩu trùng mật khẩu hiện tại.
- `ProductServiceTest` (10 tests): Tạo sản phẩm, ghi nhận `OPENING_BALANCE`, cập nhật sản phẩm/kho ghi nhận `ADJUSTMENT_IN`/`ADJUSTMENT_OUT`, xóa mềm `INACTIVE`, phân trang và tìm kiếm biên.
- `ProductCacheTest` (3 tests): Kiểm tra Cache Cold Miss → Warm Hit, chống **Cache Stampede Single-Flight** (40 luồng đồng thời chỉ gọi DB đúng 1 lần), và vô hiệu hóa cache sau khi commit (`update` / `delete`).
- `OrderServiceTest` (13 tests): Tính tổng tiền từ giá DB, trừ kho, ghi lịch sử `SALE`, luồng chuyển trạng thái hợp lệ và hoàn kho `SALE_REVERSAL` đúng một lần khi hủy đơn.
- `OrderCommandServiceTest` (5 tests): Khóa khách hàng, lưu vết `IdempotencyRecord`, trả lại đơn cũ khi trùng khóa + cùng payload, ném `IdempotencyConflictException` khi trùng khóa + khác payload, từ chối khóa rỗng/quá dài.
- `ApiExceptionHandlerStandaloneTest` (12 tests): Đảm bảo chuẩn hóa phong bì lỗi `ApiError` và không rò rỉ thông tin SQL/host nội bộ ra client.

### 2.2. Persistence & Query Optimization Integration Tests
- `ProductPersistenceTest` (5 tests), `InventoryPersistenceTest` (5 tests), `CartAndOrderSearchPersistenceTest` (11 tests): Kiểm chứng ràng buộc khóa ngoại, `CHECK` âm kho, chống SQL Injection trên tìm kiếm mã đơn và rollback giao dịch giỏ hàng.
- `ProductAuditAndSeedIT` (2 tests): Kiểm chứng dữ liệu khởi tạo mẫu và nhật ký kho.
- `OrderQueryPerformanceIT` (1 test): Kiểm chứng `JdbcOrderReadStore` + `OrderQueryService` nạp phân trang 25 đơn hàng đa mặt hàng chính xác bằng truy vấn lô (3 câu SQL cố định, khử hoàn toàn N+1).

### 2.3. API, Security, Concurrency & Transaction Integration Tests
- `HealthApiTest` (1 test), `AccountApiIntegrationTest` (8 tests), `ApiErrorIntegrationTest` (5 tests), `AuthSecurityApiIntegrationTest` (8 tests): Kiểm chứng JWT hết hạn/sai chữ ký, ẩn `passwordHash`, phân quyền `401`/`403`.
- `ProductApiTest` (7 tests), `ProductSoftDeleteApiTest` (3 tests), `CartApiIntegrationTest` (9 tests), `OrderBoundaryApiTest` (8 tests), `SingleStoreApiTest` (2 tests).
- `CartCheckoutTransactionTest` (8 tests): Tiêm lỗi giả lập sau khi ghi audit và sau khi xóa giỏ để chứng minh rollback nguyên tử 100%; kiểm tra tranh chấp giỏ hàng cùng lúc.
- `OrderIdempotencyApiIT` (5 tests): Đặt đơn trực tiếp với `Idempotency-Key`, gửi lại yêu cầu thanh toán giỏ hàng sau khi giỏ đã bị xóa vẫn nhận lại đúng đơn hàng `201`, dùng cùng key với payload khác trả `409 IDEMPOTENCY_CONFLICT`, và từ chối khóa rỗng/khoảng trắng trả `400`.
- `OrderSecurityAndTransactionIT` (4 tests – đóng góp bởi Duy Khánh ở PR #3):
  1. Chặn khách hàng A xem hoặc hủy đơn hàng của khách hàng B (chống IDOR).
  2. Chặn `CUSTOMER` gọi endpoint `/api/admin/**` hoặc sửa tồn kho (`403 FORBIDDEN`).
  3. Lỗi tạo đơn giữa chừng rollback nguyên tử cả đơn hàng và tồn kho.
  4. Cập nhật tồn kho tự động vô hiệu hóa cache sản phẩm ngay sau khi commit.
- `MySqlCheckoutConcurrencyIT` (1 test) & `MySqlConcurrencyIT` (4 tests – kích hoạt trên MySQL thật với `-Dmysql.it.enabled=true`):
  1. 100 người tranh mua sản phẩm `stock = 10` → đúng 10 đơn thành công, 0 overselling.
  2. 2 người cùng mua sản phẩm cuối cùng (`stock = 1`) → đúng 1 đơn thành công.
  3. Gửi lặp nhanh thanh toán cùng `Idempotency-Key` → đúng 1 đơn hàng duy nhất.
  4. Hủy đơn đồng thời nhiều luồng → chỉ hoàn kho tối đa 1 lần.

## 3. Kiểm chứng MySQL 8.4 & CI/CD

- Trên GitHub Actions (`.github/workflows/ci.yml`), 3 job độc lập `test`, `frontend` và `mysql` (khởi chạy Docker MySQL 8.4 thật + Flyway `V1`–`V4` + `scripts/verify_mysql.py --exercise-cart-concurrently`) bảo vệ toàn bộ mọi PR trước khi merge vào `main`.
