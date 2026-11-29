Ae check trong file `cong_viec_can_lam.md` và đối chiếu tiếp nối sau `Cong_viec_tuan_1.md`.
Toàn bộ code Tuần 1 của 4 anh em và phần tối ưu chịu tải đầu Tuần 2 của Cụm B (mục 3, 4, 5) đã được hợp nhất trên `main`.

Phân công Tuần 2 (hoàn thiện toàn bộ các mục còn lại của Pha 2):
1 (Duy Khánh) – Cụm A: 6 → 13, kèm Cụm E: 8
2 (Nghĩa) – Cụm B: 14 (đánh giá trước/sau) → Cụm E: 15, 16 (tổng hợp kiến trúc & báo cáo)
3 (Bảo Long) – Cụm C: 9, 10 (hoàn thiện nghiệp vụ & UX) → Cụm E: 16 (tài liệu & demo luồng khách hàng)
4 (Duy Anh) – Cụm D: 11, 12 (hoàn thiện tích hợp & Docker Frontend) → Cụm E: 7 (bảo mật, Rate Limit & CORS)

Quy ước: `+` public / exported, `-` private / internal.
- Với Backend Java: đường dẫn tính từ `src/main/java/vn/edu/sales/` (test tính từ `src/test/java/vn/edu/sales/`). **Lưu ý bắt buộc**: đặt đúng `package vn.edu.sales.<layer>...;` để không vi phạm `ArchitectureTest` và không thêm endpoint mới ngoài 28 API trong `docs/openapi.json`.
- Với Frontend Next.js: đường dẫn tính từ `frontend/src/`.
- Các file ghi **Sửa** đã tồn tại trên `main`; các file ghi **Tạo** là file thêm mới trong Tuần 2.

---

## Hướng dẫn Git bắt buộc trước khi code Tuần 2 (để hiện đủ đóng góp trên GitHub)

1. Kiểm tra email Git local phải trùng với email tài khoản GitHub cá nhân:
```bash
git config user.name
git config user.email
```
2. Kéo `main` mới nhất (đã hợp code Tuần 1) và tách nhánh riêng cho Tuần 2:
```bash
git fetch origin
git checkout main
git pull origin main
git checkout -b week2/<ten-thanh-vien>
```
*(Ví dụ: `week2/duykhanh`, `week2/baolong`, `week2/duyanh`)*

3. Khi hoàn thành, chạy kiểm thử local rồi push nhánh và tạo **Pull Request** vào `main` (khi merge PR trên GitHub luôn chọn **Create a merge commit**, không chọn Squash).

---

## Thành viên 1 (Duy Khánh) – Quản lý Transaction, Kiểm thử đồng thời & Kiến trúc (6, 13, 8)

Tạo file (trong `src/test/java/vn/edu/sales/`):

```
api/MySqlConcurrencyIT.java
class MySqlConcurrencyIT {
  - MockMvc mvc
  - ObjectMapper json
  - JdbcTemplate jdbc
  + hundredConcurrentBuyersForStockTenSellsExactlyTenWithoutOversell(): void
  + twoBuyersCompetingForLastUnitAllowsExactlyOneOrder(): void
  + rapidDuplicateCheckoutWithSameIdempotencyKeyCreatesSingleOrder(): void
  + cancellingOrderConcurrentlyRestoresStockAtMostOnce(): void
}

api/OrderSecurityAndTransactionIT.java
class OrderSecurityAndTransactionIT {
  - MockMvc mvc
  - ObjectMapper json
  - ProductReadCache productCache
  + customerCannotReadOrCancelAnotherCustomersOrder(): void
  + customerCannotAccessAdminEndpointsOrMutateStock(): void
  + failedOrderCreationRollsBackInventoryAndOrderAtomically(): void
  + stockUpdateEvictsProductCacheImmediatelyAfterCommit(): void
}
```

Sửa file (trong `src/main/java/vn/edu/sales/`):

```
infrastructure/persistence/product/ProductRepositoryAdapter.java
  + saveAll(products): List<Product>
    // Đổi sang saveAllAndFlush(...) để bắt lỗi khóa / constraint ngay trong transaction trước khi commit

infrastructure/persistence/order/JdbcIdempotencyStore.java
  + findCompleted(userId, operation, key): Optional<IdempotencyRecord>
    // Bổ sung đọc hiện thời (FOR UPDATE trong transaction) tránh đọc snapshot cũ khi retry sát nhau

application/service/OrderCommandService.java
  + createDirect(userId, request, idempotencyKey): Order
  + checkoutCart(userId, request, idempotencyKey): Order
  - executeOnce(...): Order
    // Rà soát xử lý rollback nguyên tử khi trừ kho / lưu đơn lỗi, xử lý lock timeout & deadlock
```

Sửa file kiểm thử kiến trúc & đồng thời (trong `src/test/java/vn/edu/sales/`):

```
ArchitectureTest.java
  + domainDoesNotDependOnOuterLayers(): void
  + applicationOnlyDependsOnDomainAndJava(): void
  + infrastructureDoesNotDependOnApiOrConfig(): void
  + apiDoesNotDependOnInfrastructureOrConfig(): void
    // Rà soát toàn bộ class mới (cache, idempotency, read store, security) tuân thủ Clean Architecture

api/OrderIdempotencyApiIT.java
  + replayReturnsOriginalOrderWithoutDoubleDeduction(): void
  + reusingKeyWithDifferentPayloadReturns409Conflict(): void
  + blankIdempotencyKeyReturns400InvalidRequest(): void
```

Tạo thêm tài liệu ghi nhận phần Cụm A (để ghép vào báo cáo chung):

- `docs/phase2/concurrency-control.md` – So sánh Pessimistic Locking (`SELECT ... FOR UPDATE`), Optimistic Locking (`@Version`) và Atomic SQL Update trên MySQL 8.4; giải thích cơ chế chống oversell, chống đặt trùng (`Idempotency-Key` + `CustomerCommandLock`) và biên giao dịch rollback.

Lệnh tự kiểm tra trước khi tạo PR:
```bash
./mvnw clean verify
python -m unittest discover -s scripts -p "test_*.py"
```

---

## Thành viên 2 (Nghĩa) – Đánh giá hiệu năng Trước/Sau, So sánh kiến trúc & Tổng hợp báo cáo (14, 15, 16)

*(Lưu ý: Phần tối ưu DB khử N+1 `V4__query_indexes.sql`, `CaffeineProductCache` và phần đầu Tuần 2 tối ưu chịu tải HikariCP/Tomcat/Telemetry thuộc mục 3, 4, 5 đã hoàn thành trên `main`.)*

Tạo file kịch bản đo tự động & đối chiếu (trong `performance/`):

```
performance/run_phase2_benchmarks.py
  + run_benchmark_suite(base_url, scenarios): BenchmarkReport
  + collect_health_telemetry(base_url): TelemetrySnapshot
  + export_comparison_tables(baseline_a, baseline_b, optimized_c): void
```

Sửa file (trong `performance/`):

```
performance/kaggle_run.py
  + main(): void
    // Chạy đối chiếu trước và sau cải tiến trên cùng cấu hình Kaggle CPU / Docker MySQL

performance/compare_benchmarks.py
  + compare(before_csv, after_csv): ComparisonSummary
```

Tạo bộ tài liệu tổng hợp Pha 2 (trong `docs/phase2/` sau khi thu nhận kết quả từ các thành viên):

- `docs/phase2/architecture.md` – Sơ đồ kiến trúc Modular Monolith + Clean Architecture trước và sau cải tiến.
- `docs/phase2/database-optimization.md` – Phân tích khử N+1 đơn hàng, tối ưu tìm kiếm SARGable và `EXPLAIN` các chỉ mục `V4`.
- `docs/phase2/cache-design.md` – Thiết kế `CaffeineProductCache`, single-flight chống cache stampede và xóa cache hậu commit (`afterCommit`).
- `docs/phase2/benchmark-guide.md` & `docs/phase2/benchmark-results.md` – Hướng dẫn tái lập thực nghiệm và bảng/biểu đồ RPS, P50/P95/P99, tỷ lệ lỗi, CPU, RAM.
- `docs/phase2/architecture-comparison.md` – Đánh giá ưu/nhược điểm, hiệu năng và chi phí tài nguyên để lựa chọn kiến trúc (Mục 15).
- `docs/phase2/test-report.md` & `docs/phase2/final-audit.md` – Tổng hợp kết quả kiểm thử toàn hệ thống và nghiệm thu cuối cùng.
- Cập nhật `README.md` tổng thể hướng dẫn chạy Local, Docker Compose và Benchmark.

---

## Thành viên 3 (Bảo Long) – Hoàn thiện Frontend Khách hàng, Luồng Mua hàng & Demo (9, 10, 16)

Thư mục gốc: `frontend/src/`

Sửa các API module khách hàng:

```
features/cart/api/cartApi.ts
  + getCart(): Promise<CartLine[]>
  + setCartItemQuantity(productId: number, quantity: number): Promise<CartLine[]>
  + addItemToCart(productId: number, incrementBy?: number): Promise<CartLine[]>
    // Sửa lỗi bấm "Thêm vào giỏ" nhiều lần bị ghi đè về 1: đọc số lượng hiện có trong giỏ rồi cộng dồn (+ incrementBy)
  + removeCartItem(productId: number): Promise<void>
  + clearCart(): Promise<void>

features/orders/api/orderApi.ts
  + checkoutCart(payload: CartCheckoutPayload, idempotencyKey?: string): Promise<Order>
    // Gọi đúng POST /api/cart/checkout kèm header Idempotency-Key (UUID) thay vì chỉ gọi POST /api/orders
  + createDirectOrder(payload: CheckoutPayload, idempotencyKey?: string): Promise<Order>
  + listMyOrders(page?: number, size?: number): Promise<PagedOrders>
  + searchMyOrders(params: { status?: OrderStatus; page?: number; size?: number }): Promise<PagedOrders>
  + getMyOrderById(id: number): Promise<Order>
  + cancelMyOrder(id: number): Promise<Order>

features/catalog/api/catalogApi.ts
  + listProducts(page?: number, size?: number): Promise<PagedProducts>
  + searchProducts(q: string, page?: number, size?: number): Promise<PagedProducts>
  + getProductById(id: number): Promise<Product>
```

Sửa các trang giao diện khách hàng (bổ sung phân trang server-side, tìm kiếm, chống bấm đúp đặt hàng, loading/empty/error state & responsive mobile):

```
app/(shop)/checkout/page.tsx
function CheckoutPage() {
  - idempotencyKeyRef: MutableRefObject<string>
  + handleSubmitOrder(data: CartCheckoutPayload): Promise<void>
    // Giữ nguyên 1 Idempotency-Key cho mỗi lần mở form thanh toán để chống tạo đơn trùng khi mạng chập chờn / bấm nhiều lần; hiển thị rõ lỗi 409 khi hết hàng
}

app/(shop)/products/page.tsx
function ProductsPage() {
  + handleSearch(keyword: string): void
  + handlePageChange(nextPage: number): void
    // Nối thanh tìm kiếm với /api/products/search và điều hướng trang Trước / Sau từ totalPages của backend
}

app/(shop)/products/[id]/page.tsx
function ProductDetailPage() {
  + handleAddToCart(): Promise<void>
    // Giới hạn số lượng chọn theo stockQuantity, vô hiệu hóa nút khi hết hàng hoặc INACTIVE, báo thông báo thành công/lỗi rõ ràng
}

app/(shop)/orders/page.tsx
function OrdersPage() {
  + handleFilterStatus(status: OrderStatus | 'ALL'): void
  + handlePageChange(nextPage: number): void
    // Lọc đơn hàng theo trạng thái qua /api/orders/me/search và phân trang danh sách đơn hàng
}

lib/format.ts
  + formatVND(amount: number | string | bigint): string
  + formatDateTime(iso: string): string
```

Đóng góp tài liệu & chuẩn bị Demo (Mục 16):

- Kiểm tra giao diện hoạt động mượt trên cả màn hình Desktop và Mobile (`375px` – `1440px`).
- Chuẩn bị kịch bản demo trực tiếp luồng khách hàng: Đăng ký → Đăng nhập → Tìm kiếm & xem chi tiết → Thêm/sửa giỏ hàng → Đặt hàng (kèm thử bấm đúp kiểm tra chống trùng đơn) → Xem lịch sử & Hủy đơn.

Lệnh tự kiểm tra trước khi tạo PR:
```bash
cd frontend
npm run build
```

---

## Thành viên 4 (Duy Anh) – Hoàn thiện Tích hợp Hệ thống, Quản trị, Bảo mật & Docker (11, 12, 7)

### Phần A – Hoàn thiện Tích hợp Frontend–Backend & Quản trị (`frontend/src/`)

Sửa các file nền tảng dùng chung & quản trị:

```
lib/http/client.ts
class ApiRequestError extends Error {
  + status: number
  + code: string
  + fields?: Record<string, string>
}
  + getStoredToken(): string | null
  + setStoredToken(token: string | null): void
    // Đồng bộ lưu/khôi phục JWT qua localStorage (kiểm tra an toàn typeof window !== 'undefined')
  + generateIdempotencyKey(): string
    // Sinh UUID hỗ trợ header Idempotency-Key cho client

lib/order.ts
  + ORDER_STATUS_LABEL: Record<OrderStatus, string>
  + ORDER_STATUS_TRANSITIONS: Record<OrderStatus, OrderStatus[]>
    // Chuẩn hóa chuyển trạng thái hợp lệ: PENDING -> CONFIRMED/CANCELLED, CONFIRMED -> SHIPPING/CANCELLED, SHIPPING -> COMPLETED

lib/types/models.ts
  + CartCheckoutPayload
  + PagedProducts
    // Chuẩn hóa kiểu dữ liệu dùng chung cho cả Customer và Admin

features/admin/components/OrderStatusSelect.tsx
function OrderStatusSelect {
  + currentStatus: OrderStatus
  + onChange(nextStatus: OrderStatus): void
    // Chỉ hiển thị các trạng thái đích hợp lệ theo ORDER_STATUS_TRANSITIONS để tránh gửi request sai luật nghiệp vụ
}

features/admin/api/adminApi.ts
  + getProducts(page, size, keyword): Promise<PagedProducts>
  + getOrders(params: { status?: OrderStatus; keyword?: string; page?: number; size?: number }): Promise<PagedOrders>
  + updateOrderStatus(id: number, status: OrderStatus): Promise<Order>
  + getInventoryMovements(productId: number, page?: number, size?: number): Promise<Paged<InventoryMovement>>
  + adjustInventory(productId: number, payload): Promise<Product>

app/admin/orders/page.tsx
app/admin/products/page.tsx
app/admin/inventory/page.tsx
  // Hoàn thiện lọc trạng thái, tìm kiếm, phân trang server-side và hiển thị thông báo lỗi chuẩn từ ApiRequestError
```

### Phần B – Cải tiến Bảo mật & Độ ổn định Backend (`Mục 7` – trong `src/main/java/vn/edu/sales/`)

Tạo file:

```
infrastructure/security/IpWindowRateLimiter.java
class IpWindowRateLimiter extends OncePerRequestFilter {
  - int maxRequestsPerMinute
  - Map<String, WindowCounter> counters
  # doFilterInternal(request, response, filterChain): void
    // Giới hạn tần suất gọi /api/auth/** theo IP; trả HTTP 429 RATE_LIMITED dạng JSON ApiError khi vượt ngưỡng
}
```

Sửa file:

```
config/SecurityConfig.java
  + ipWindowRateLimiter(...): IpWindowRateLimiter
  + securityFilterChain(...): SecurityFilterChain
    // Đăng ký IpWindowRateLimiter trước JwtAuthenticationFilter
  + corsConfigurationSource(...): CorsConfigurationSource
    // Đọc danh sách origin từ cấu hình app.cors.allowed-origins (${CORS_ALLOWED_ORIGINS:http://localhost:3000,http://127.0.0.1:3000}) thay vì fix cứng 1 chuỗi
```

### Phần C – Đóng gói Docker Frontend & CI (Thư mục gốc `store_ktpm`)

Tạo thêm / Sửa:

- Tạo `frontend/Dockerfile` (multi-stage `node:22-alpine`, bật `output: 'standalone'` trong `frontend/next.config.ts`).
- Tạo `frontend/.env.example` (`NEXT_PUBLIC_API_BASE_URL=http://localhost:18080`).
- Sửa `compose.yaml` và `.env.example` để chạy trọn bộ 3 service (`mysql`, `api`, `frontend`) kèm healthcheck.
- Sửa `.github/workflows/ci.yml` bổ sung bước kiểm tra `npm ci && npm run build` cho thư mục `frontend/`.

Lệnh tự kiểm tra trước khi tạo PR:
```bash
./mvnw clean verify
cd frontend && npm run build && cd ..
docker compose config --quiet
```
