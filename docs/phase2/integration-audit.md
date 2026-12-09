# Báo cáo Kiểm toán Repository và Chuẩn bị Tích hợp – Pha 2

## 1. Thông tin Repository & Môi trường Kiểm toán

- **Repository mục tiêu (`origin`)**: `https://github.com/Nghialailaptrinh/store_ktpm`
- **Repository gốc Pha 1 (`upstream`)**: `https://github.com/khoizz247/store_ktpm.git`
- **Nhánh tích hợp**: `integration/phase2` (khởi tạo từ `origin/main` tại commit `732a185`)
- **Môi trường build & runtime thực tế**:
  - OS: Windows (PowerShell)
  - JDK: OpenJDK Temurin 25.0.4.1 LTS (biên dịch `--release 21` qua Maven Wrapper 3.9.11)
  - Node.js: `v24.14.0`, npm: `11.9.0`
  - Python: `3.14.3`
  - Database: H2 2.3.232 (mặc định test/dev) và MySQL Server 9.4 đang chạy local (tương thích schema InnoDB/Flyway MySQL 8.4)

## 2. Hiện trạng Các Nhánh & Nguyên nhân CI

| Nhánh | Commit mới nhất | Quan hệ với `origin/main` (`732a185`) | Trạng thái Build/CI & Phân tích nguyên nhân |
|---|---|---|---|
| `main` (local trước fetch) | `c9cc47a` (`Giao việc 1`) | Behind 1 | **PASS** (`mvnw clean verify` + 27 test hợp đồng OpenAPI). Đây là commit ổn định cuối cùng của Pha 1 sau khi chuẩn hóa package (**Baseline A thực thi được**). |
| `origin/main` | `732a185` (`feat(model): idempotency`) | Base (0/0) | **FAIL (CI 0/2)**: Commit đẩy dở dang `IdempotencyOperation.java` và `IdempotencyRecord.java` có `import vn.edu.sales.domain.exception.IdempotencyConflictException;`, nhưng chưa commit class `IdempotencyConflictException` khiến `javac` lỗi biên dịch ngay ở job `test` (kéo theo job `mysql` bị hủy). |
| `origin/duykhanh_race_condition` | `5439791` (`fix(controller): rm unnecessary constructor`) | Ahead 3, Behind 1 (tách từ `c9cc47a`) | **PASS (CI 2/2)**: Đã bổ sung đầy đủ `IdempotencyConflictException`, `OrderCommandService`, `OrderRequestFingerprint`, `JdbcIdempotencyStore`, `JdbcCustomerCommandLock`, migration `V3__order_idempotency.sql`, `schema-h2.sql` và bộ test idempotency. |
| `origin/frontend` | `c0c8ae9` (`frontend function`) | Ahead 2, Behind 0 (tách từ `732a185`) | **FAIL (CI 0/4)**: (1) Thừa hưởng lỗi biên dịch thiếu `IdempotencyConflictException` từ `732a185`; (2) Chưa có `frontend/package.json`, `tsconfig.json` và `src/lib/http/client.ts` (phụ thuộc phần nền tảng của nhánh Duy Anh). |
| `origin/duyanh-admin-frontend` | `9f72f1e` (`add config file`) | Ahead 5, Behind 0 (tách nối tiếp trên `origin/frontend` `c0c8ae9`) | **Backend CI PASS (2/2), Frontend Build FAIL**: Duy Anh đã thêm `IdempotencyConflictException` và `SecurityConfig` CORS nên CI backend của GitHub Actions (vốn chưa chạy `npm run build`) báo 2/2 xanh; tuy nhiên build Next.js TypeScript thực tế bị lỗi biên dịch (chi tiết mục 5). |

## 3. Cấu trúc Kiến trúc Hiện tại (Trước Tích hợp)

### 3.1. Backend (`src/main/java/vn/edu/sales`)
Kiến trúc **Modular Monolith kết hợp Clean / Hexagonal Architecture**, kiểm soát tự động bằng ArchUnit (`ArchitectureTest`):
- `api`: REST Controllers & DTO (`auth`, `user`, `product`, `order`, `common`, `system`). Tổng cộng **28 API endpoints** đối chiếu chặt chẽ với `docs/openapi.json` qua `scripts/test_openapi.py`.
- `application/service`: Nghiệp vụ cốt lõi (`AuthService`, `CurrentUserService`, `PasswordChangeService`, `ProductService`, `InventoryService`, `CartService`, `OrderService`).
- `application/port/out`: Hợp đồng đầu ra (`UserRepository`, `ProductRepository`, `OrderRepository`, `OrderSearchStore`, `CartStore`, `InventoryStore`, `PasswordHasher`, `TokenProvider`, `TransactionRunner`).
- `domain`: Thực thể bất biến Java `record` (`User`, `Product`, `Order`, `OrderItem`, enums) và ngoại lệ nghiệp vụ (`BusinessConflictException`, `ResourceNotFoundException`, `InvalidCredentialsException`).
- `infrastructure`: Adapter JPA + Spring JDBC (`ProductRepositoryAdapter`, `OrderRepositoryAdapter`, `JdbcCartStore`, `JdbcOrderSearchStore`, `JdbcInventoryStore`), bảo mật (`JwtTokenProvider`, `JwtAuthenticationFilter`, `BcryptPasswordHasher`), khởi tạo dữ liệu (`BootstrapAdminConfig`, `SeedDataConfig`).
- `config`: Wiring bean (`ApplicationBeanConfig`), bảo mật (`SecurityConfig`), tài liệu (`OpenApiConfig`).

### 3.2. Database & Migration
- **MySQL (profile `mysql`)**: Quản lý bằng Flyway (`V1__initial_schema.sql`, `V2__demo_products.sql`), Hibernate chế độ `validate`. Gồm 6 bảng: `users`, `products` (có cột `version`), `orders`, `order_items`, `cart_items`, `inventory_movements`.
- **H2 (mặc định dev/test)**: Hibernate `ddl-auto: update` cho 4 bảng JPA + `schema-h2.sql` cho các bảng JDBC.

## 4. Phân tích Khác biệt & Ma trận Xung đột (Merge Conflict Risks)

1. **`origin/duykhanh_race_condition` vs `origin/main` (`732a185`)**:
   - **Xung đột add/add**: `IdempotencyOperation.java` và `IdempotencyRecord.java` được thêm ở cả `732a185` và `1dfa70e` (nội dung giống hệt nhau, Git tự giải quyết hoặc giữ bản chuẩn).
   - **Sửa đổi backend**: `OrderController.java`, `CartController.java`, `ApiExceptionHandler.java`, `ApplicationBeanConfig.java`, `schema-h2.sql` và thêm `V3__order_idempotency.sql`.
2. **`origin/frontend` (`c0c8ae9`)**:
   - Chỉ thêm mới 28 file dưới `frontend/src/...` (giao diện khách hàng: trang chủ, danh sách/tìm kiếm/chi tiết sản phẩm, đăng nhập/đăng ký, giỏ hàng, thanh toán, đơn hàng). Không đụng file backend.
3. **`origin/duyanh-admin-frontend` (`9f72f1e`)**:
   - Đã chứa toàn bộ 2 commit của `origin/frontend` (`63b00d7`, `c0c8ae9`) và thêm 3 commit (`d6a6f5d`, `982e75c`, `9f72f1e`).
   - Đổi chỗ `frontend/src/lib/auth.tsx` sang `frontend/src/features/auth/context/auth.tsx` và cập nhật import ở các trang khách hàng.
   - **Xung đột add/add với `duykhanh_race_condition`**: Cùng tạo mới `src/main/java/vn/edu/sales/domain/exception/IdempotencyConflictException.java` (cùng nội dung).
   - **Sửa đổi backend**: `SecurityConfig.java` bổ sung bean `CorsConfigurationSource`.

## 5. Các Vấn đề Kỹ thuật & Lỗi Phát hiện khi Kiểm toán

### 5.1. Nhánh `duykhanh_race_condition` (Backend Concurrency & Idempotency)
1. **Test tích hợp rỗng**: File `src/test/java/vn/edu/sales/api/MySqlConcurrencyIT.java` chỉ là class rỗng `public class MySqlConcurrencyIT {}`, chưa có kịch bản kiểm thử tranh chấp thực tế.
2. **Bỏ lọt header `Idempotency-Key` rỗng/khoảng trắng**: `OrderController` và `CartController` kiểm tra `idempotencyKey != null && !idempotencyKey.isBlank()`, khiến chuỗi toàn khoảng trắng (`"   "`) lọt xuống luồng thường thay vì bị `validateKey` trả `400 INVALID_REQUEST`.
3. **Đọc `IdempotencyStore` trong `REPEATABLE READ`**: `JdbcIdempotencyStore.findCompleted` dùng `SELECT` thường; cần khóa đọc hoặc đảm bảo nhất quán sau `CustomerCommandLock.lock(userId)` để luôn đọc bản ghi vừa commit từ transaction đồng thời trước đó.
4. **Checkout giỏ hàng đồng thời không kèm `Idempotency-Key`**: Khi cùng một khách hàng nhấn thanh toán liên tiếp không gửi header `Idempotency-Key`, cần khóa dòng khách hàng (`CustomerCommandLock.lock(userId)`) ngay trong `CartService.checkout` để tuần tự hóa tuyệt đối theo từng khách hàng.
5. **Thứ tự flush JPA trước JDBC audit**: `ProductRepositoryAdapter.saveAll` nên dùng `saveAllAndFlush` để cập nhật tồn kho và kiểm tra `@Version` xuống DB trước khi `JdbcInventoryStore` ghi `inventory_movements`.

### 5.2. Nhánh `frontend` (Bảo Long) & `duyanh-admin-frontend` (Duy Anh)
1. **Lỗi biên dịch TypeScript chặn `next build` #1**: `frontend/src/lib/http/client.ts` gán `this.fields = apiError?.fields;` trong constructor `ApiRequestError` nhưng chưa khai báo thuộc tính `readonly fields?: Record<string, string> | null;`.
2. **Lỗi biên dịch TypeScript & sai lệch enum #2**: `frontend/src/lib/order.ts` dùng key `DELIVERED: 'Đã giao'`, trong khi backend (`OrderStatus`) và `models.ts` quy định trạng thái là `COMPLETED` (`PENDING -> CONFIRMED -> SHIPPING -> COMPLETED` / `CANCELLED`).
3. **Sai luồng nghiệp vụ Checkout giỏ hàng**: `frontend/src/app/(shop)/checkout/page.tsx` đang gọi `POST /api/orders` (tạo đơn trực tiếp) thay vì `POST /api/cart/checkout`, dẫn đến **giỏ hàng không được làm trống sau khi đặt hàng thành công**, đồng thời chưa truyền `Idempotency-Key` để chống đặt đơn trùng khi nhấn đúp / mất mạng.
4. **Mất phiên đăng nhập khi F5/reload trang**: `ApiClient` trong `client.ts` chỉ lưu `accessToken` trên biến RAM (`private accessToken: string | null = null`), không đồng bộ `localStorage`, khiến người dùng reload trang bị đăng xuất ngay lập tức.
5. **Ghi đè số lượng khi bấm "Thêm vào giỏ"**: Ở trang chủ và danh sách sản phẩm, `updateItem(productId, 1)` gọi `PUT /api/cart/items/{productId}` với `quantity = 1` làm reset số lượng nếu sản phẩm đã có trong giỏ thay vì cộng dồn, và thiếu thông báo trạng thái rõ ràng.
6. **Trùng lặp thành phần dùng chung giữa Customer & Admin UI**: Trùng hàm format tiền tệ (`formatVND` vs `formatCurrency`), trùng map nhãn trạng thái đơn hàng (`ORDER_STATUS_LABEL` vs `STATUS_LABELS` vs `statusLabels`), trùng interface trong `models.ts` và `api.ts`, thiếu `next.config.ts` và `frontend/.env.example`.
7. **CORS cứng một chiều**: `SecurityConfig` mới chỉ cho phép `http://localhost:3000`, chưa hỗ trợ `http://127.0.0.1:3000` hoặc cấu hình qua biến môi trường khi triển khai Docker.

### 5.3. Tồn đọng Hiệu năng phần Trưởng nhóm (Cụm B & E)
1. **N+1 Query nghiêm trọng khi tra cứu đơn hàng**: `OrderService.search()` lấy danh sách `orderIds` từ `JdbcOrderSearchStore`, sau đó gọi `orderRepository.findById(id)` trong vòng lặp (`1 + N` câu truy vấn SQL cho mỗi trang đơn hàng).
2. **Điều kiện SQL vô hiệu hóa Index**: `JdbcOrderSearchStore` dùng `(? IS NULL OR user_id=?) AND (? IS NULL OR status=?)` và `SpringDataProductRepository.searchByStatus` dùng `(:query = '' or lower(p.name) like ...)` cản trở MySQL tối ưu B-Tree range scan; thiếu composite index tối ưu cho phân trang ổn định `(status, id DESC)` và `(user_id, status, created_at DESC, id DESC)`.
3. **Vòng lặp gọi API tuần tự ở Admin Dashboard**: `app/admin/page.tsx` lặp qua toàn bộ các trang đơn `COMPLETED` ở phía trình duyệt để cộng doanh thu.
4. **Chưa có tầng Cache sản phẩm (`ProductReadCache`)** và chưa tinh chỉnh cấu hình **HikariCP / Tomcat Thread Pool / Lock & Transaction Timeout**.
5. **CI/CD Workflow (`.github/workflows/ci.yml`)** chưa có bước kiểm tra build/typecheck cho `frontend/`.

## 6. Ghi nhận Baseline & Lịch sử Hợp nhất Thực tế trên `integration/phase2`

- **Baseline A (Codebase Pha 1 hoạt động ổn định trước tích hợp)**: Commit `c9cc47a` (`Giao việc 1`) – 62 file main, 22 file test, `mvnw clean verify` PASS 100%, 27/27 test OpenAPI PASS.
- **Đầu nhánh `origin/main` tại thời điểm bắt đầu**: Commit `732a185` (`feat(model): idempotency`) – thiếu `IdempotencyConflictException.java`.
- **Hợp nhất nhánh 1 (`origin/duykhanh_race_condition`)**: Merge commit + bản vá củng cố khóa `FOR UPDATE` idempotency, kiểm tra header rỗng và bổ sung `MySqlConcurrencyIT` (`dc90257`).
- **Hợp nhất nhánh 2 (`origin/frontend`) & nhánh 3 (`origin/duyanh-admin-frontend`) → Chốt Baseline B**: Commit **`a56f42a`** (`fix: resolve frontend-backend integration, shared modules, and CORS`) – hoàn tất tích hợp cả 3 thành viên, Next.js build 13 routes PASS.
- **Hoàn thành tối ưu phần Trưởng nhóm → Chốt Optimized C**: Commit **`f60a7bb`** (`perf: tune connection/thread pools, timeouts, auth rate limiting, and telemetry`).
