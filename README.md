# Single Store E-Commerce System

> [Biên bản nghiệm thu ngày 13/12/2026](docs/phase3/release-acceptance.md) phân biệt kết quả theo commit, lỗi còn mở và cách chạy lại. Chưa đủ bằng chứng phát hành.

Hệ thống thương mại điện tử một cửa hàng gồm **Backend monolith tổ chức theo tầng và port/adapter (Spring Boot 3.5 / Java 21)**, **Frontend + Customer/Admin BFF (Next.js 16 / React 19 / TypeScript)**, **Nginx Gatekeeper & API Gateway**, **MySQL 8.4 Primary–Replica (GTID Replication + Read/Write Splitting)** và **Observability Sidecar**.

- Đặc tả bài toán gốc: [Đặc tả Google Docs](https://docs.google.com/document/d/1xJSMMyIZH-bQcznc303Pgg2bISfpnnQMS04c3AmLzeQ/edit?tab=t.0#heading=h.bu5gafmtg044)
- Bảng phân công công việc nhóm Pha 2:
  - [Danh sách 16 hạng mục & phân cụm](docs/cong_viec_can_lam.md)
  - [Phân công Tuần 1](docs/Cong_viec_tuan_1.md)
  - [Phân công Tuần 2](docs/Cong_viec_tuan_2.md)

## 1. Kiến trúc & Các Thành phần Chính

| Thành phần | Vai trò & Thiết kế thực tế |
|---|---|
| **Nginx Gatekeeper & API Gateway** (`deploy/nginx/gatekeeper.conf`) | Điểm vào công khai duy nhất (`:8080`) trong chế độ deployment; chặn sớm `/h2-console`, `/actuator`, `/swagger-ui`, `/v3/api-docs`, dot-files (`403`); giới hạn body `256 KB` (`413`); rate-limit vòng ngoài `/api/auth/` (`429` + `Retry-After`); ẩn header telemetry nội bộ và chuyển tiếp `X-Request-Id`. |
| **Next.js UI & Customer/Admin BFF** (`frontend/src/app/bff/*`) | Client bundle sử dụng URL tương đối `/api/*` và `/bff/*` qua cùng origin của Gateway (không bypass thẳng vào Backend). **Customer BFF** (`/bff/customer/storefront`) và **Admin BFF** (`/bff/admin/overview`) tổng hợp API qua mạng nội bộ Docker (`http://api:8080`), có timeout hủy request (`AbortController`) và báo trạng thái `degraded` / `TOKEN_INVALID` minh bạch. |
| **Spring Boot Modular Monolith** (`vn.edu.sales.*`) | Giữ nguyên Clean Architecture (`api -> application -> domain <- infrastructure`); khóa đồng nhất toàn bộ thao tác ghi giỏ hàng & checkout bằng `CustomerCommandLock` + `Idempotency-Key` (`FOR UPDATE`), khóa sản phẩm theo thứ tự ID tăng dần, khử N+1 đơn hàng (`JdbcOrderReadStore` 3 câu SQL/trang) và `InMemoryProductCache` (Single-Flight + xóa cache hậu commit). |
| **MySQL 8.4 Primary–Replica & Consistency Routing** (`compose.cluster.yaml`, `ReadWriteRoutingDataSource`) | Tách **Strong Consistency (Primary)** cho đăng nhập, phân quyền, giỏ hàng, đặt/hủy đơn, lịch sử đơn tức thời và nạp cache chi tiết sản phẩm; **Eventual Consistency (Replica + Fail-safe về Primary)** cho duyệt/tìm kiếm danh mục và thống kê tổng quan Dashboard. |
| **Observability Sidecar** (`deploy/sidecar/telemetry_collector.py`) | Chia sẻ `network_mode: "service:api"`, đọc telemetry nội bộ từ `127.0.0.1:8080/api/internal/telemetry` (tách biệt hoàn toàn khỏi `/api/health` công khai; tách riêng SQL Primary vs Replica, phân biệt `0` thực đo với `null` khi không khả dụng, tự xoay vòng giới hạn kích thước file JSONL). |

### Giới hạn Kiến trúc: Read Scalability vs High Availability (F08)
Cụm MySQL Primary–Replica hiện tại sử dụng **GTID asynchronous replication** nhằm mở rộng khả năng đọc (*Read Scalability*) cho các truy vấn chấp nhận độ trễ mili-giây và hỗ trợ **read fail-safe** về Primary khi Replica ngưng phản hồi. Hệ thống **chưa triển khai High Availability (HA) tự động cho nhánh ghi** (chưa có bầu chọn Primary mới / automatic failover / split-brain fencing): mọi giao dịch ghi luôn đi vào Primary và sẽ từ chối an toàn (fail-closed) nếu Primary ngừng hoạt động, tuyệt đối không ghi nhầm sang Replica (`super_read_only=ON`).

## 2. Sơ đồ ER

![Sơ đồ ER](images/ER.png)

*(Flyway `V1`–`V4` quản lý 7 bảng nghiệp vụ gồm `users`, `products`, `orders`, `order_items`, `cart_items`, `inventory_movements`, `order_idempotency` và bộ chỉ mục tổng hợp).*

## 3. Cài đặt và Khởi chạy

### Cách 1: Chạy Phát triển Local (2 cổng riêng: Backend H2 `:18080` + Next.js Dev `:3000`)

```powershell
# Terminal 1 - Backend H2
.\mvnw.cmd spring-boot:run

# Terminal 2 - Frontend Dev (dùng NEXT_PUBLIC_API_BASE_URL=http://localhost:18080 trong frontend/.env.local)
cd frontend
if (-not (Test-Path .env.local)) { Copy-Item .env.example .env.local }
npm ci
npm run dev
```
- Khách hàng: http://localhost:3000 | Quản trị: http://localhost:3000/admin (`admin@example.com` / `Admin@123`)

### Cách 2: Chế độ Deployment Chuẩn (Single-DB + Gatekeeper/Gateway, không bypass)

1. Tạo `.env` từ `.env.example` và cấu hình `MYSQL_PASSWORD`, `MYSQL_ROOT_PASSWORD`, `JWT_SECRET` (48 byte Base64 ngẫu nhiên), `BOOTSTRAP_ADMIN_EMAIL`, `BOOTSTRAP_ADMIN_PASSWORD` (để trống `FRONTEND_API_BASE_URL=`):
```powershell
if (-not (Test-Path -LiteralPath .env)) { Copy-Item -LiteralPath .env.example -Destination .env }
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create(); $b = New-Object byte[] 48; $rng.GetBytes($b); [Convert]::ToBase64String($b)
```
2. Khởi chạy (chỉ duy nhất cổng Gatekeeper `127.0.0.1:8080` được mở ra host):
```powershell
docker compose -f compose.yaml up --build -d --wait --wait-timeout 300
```
- Truy cập hợp nhất (UI + `/bff/*` + `/api/*`): **http://localhost:8080** (Admin: **http://localhost:8080/admin**)
- *(Tùy chọn Debug mở thêm cổng loopback `:3309`, `:18081`, `:3000`)*: `docker compose -f compose.yaml -f compose.debug.yaml up --build -d --wait`

### Cách 3: Chế độ Cụm Primary–Replica Database Cluster + Telemetry Sidecar

Đặt thêm `MYSQL_REPLICA_PASSWORD` trong `.env`, sau đó khởi chạy:
```powershell
docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300
python scripts/verify_gateway_and_cluster.py --mode cluster --gateway-url http://127.0.0.1:8080
```

## 4. Danh mục 33 API Endpoints Chuẩn ([docs/openapi.json](docs/openapi.json))

- **Xác thực & Tài khoản (4)**: `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/users/me`, `POST /api/users/me/password`
- **Sản phẩm & Tồn kho (11)**: `GET /api/products`, `GET /api/products/search`, `GET /api/products/{id}`, `POST /api/products`, `PUT /api/products/{id}`, `PATCH /api/products/{id}/stock`, `DELETE /api/products/{id}`, `GET /api/admin/products` *(Strong/Primary)*, `GET /api/admin/products/low-stock`, `GET /api/admin/products/{productId}/inventory`, `POST /api/admin/products/{productId}/inventory/adjustments`
- **Giỏ hàng & Đơn hàng (11)**: `GET /api/cart`, `PUT /api/cart/items/{productId}`, `POST /api/cart/items/{productId}/increment`, `DELETE /api/cart/items/{productId}`, `DELETE /api/cart`, `POST /api/cart/checkout` (`Idempotency-Key`), `POST /api/orders` (`Idempotency-Key`), `GET /api/orders/me`, `GET /api/orders/me/search`, `GET /api/orders/{id}`, `PATCH /api/orders/{id}/cancel`
- **Quản trị Đơn hàng, Dashboard & Hệ thống (7)**: `GET /api/admin/dashboard/summary`, `GET /api/admin/orders`, `GET /api/admin/orders/search`, `GET /api/admin/orders/{id}`, `PATCH /api/admin/orders/{id}/status`, `GET /api/health` *(Public tối giản)*, `GET /api/internal/telemetry` *(Loopback Sidecar / ADMIN)*
- *(Ngoài ra tầng Next.js BFF phục vụ `GET /bff/customer/storefront` và `GET /bff/admin/overview`).*

## 5. Kiểm thử & Thực nghiệm Benchmark

```powershell
# 1. Toàn bộ Unit, Integration & Clean Architecture (ArchUnit) tests
.\mvnw.cmd clean verify

# 2. Kiểm thử Frontend (TypeScript, ESLint, Checkout/BFF unit tests, Production Build)
cd frontend
npx tsc --noEmit
npm run lint
node --test tests/checkoutKey.test.mjs tests/bff.test.mjs
npm run build
cd ..

# 3. Kiểm thử hợp đồng OpenAPI (31 endpoints), MySQL init scripts, Telemetry Sidecar & Verifiers
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest performance.test_report

# 4. Benchmark lịch sử Pha 2 (Baseline A: c9cc47a | Baseline B: 01c069b | Optimized C: f0c1fd3)
#    Dữ liệu gốc bảo toàn tại: performance/results/phase2_ab_c/
python performance/run_phase2_benchmarks.py

# 5. Benchmark so sánh các mô hình kiến trúc ARCH-0 -> ARCH-5 (F10)
python performance/run_architecture_benchmarks.py --help
```
