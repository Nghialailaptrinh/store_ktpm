# Single Store E-Commerce System (Pha 2 Full-Stack)

Hệ thống thương mại điện tử một cửa hàng hoàn chỉnh gồm **Backend Modular Monolith (Spring Boot 3.5 / Java 21)** và **Frontend Khách hàng + Quản trị (Next.js 16 / React 19 / TypeScript)**, tập trung vào kiểm soát đồng thời tồn kho, chống đặt đơn trùng lặp (Idempotency), tối ưu truy vấn cơ sở dữ liệu, Cache sản phẩm và khả năng chịu tải cao.

- Đặc tả bài toán gốc: [Đặc tả Google Docs](https://docs.google.com/document/d/1xJSMMyIZH-bQcznc303Pgg2bISfpnnQMS04c3AmLzeQ/edit?tab=t.0#heading=h.bu5gafmtg044)
- Bộ tài liệu kỹ thuật Pha 2 đầy đủ: [`docs/phase2/`](docs/phase2/)
  - [Kiểm toán & Tích hợp 3 nhánh](docs/phase2/integration-audit.md)
  - [Kiến trúc hoàn chỉnh](docs/phase2/architecture.md) & [So sánh kiến trúc trước/sau](docs/phase2/architecture-comparison.md)
  - [Kiểm soát đồng thời & Khóa dữ liệu](docs/phase2/concurrency-control.md)
  - [Tối ưu Database & Truy vấn](docs/phase2/database-optimization.md) & [Thiết kế Cache](docs/phase2/cache-design.md)
  - [Hướng dẫn Benchmark](docs/phase2/benchmark-guide.md) & [Kết quả Benchmark thực tế](docs/phase2/benchmark-results.md)
  - [Báo cáo Kiểm thử](docs/phase2/test-report.md) & [Nghiệm thu 16 hạng mục](docs/phase2/final-audit.md)

## 1. Công nghệ Sử dụng

| Thành phần | Lựa chọn |
|---|---|
| **Backend** | Java 21+, Spring Boot 3.5, Spring Security (Stateless JWT + Rate Limiter) |
| **Truy cập dữ liệu & Cache** | Spring Data JPA/Hibernate + Spring JDBC Batch Projection + Bounded Single-Flight Cache |
| **Frontend** | Next.js 16 (App Router), React 19, TypeScript 5.9 (Customer Storefront + Admin Portal) |
| **Cơ sở dữ liệu** | MySQL 8.4 (Flyway V1–V4 khi chạy Docker/Production), H2 MySQL-mode khi dev/test nhanh |
| **Đóng gói & CI/CD** | Maven Wrapper, Docker Multi-stage, Docker Compose 3-service, GitHub Actions |

## 2. Điểm nổi bật Kỹ thuật Pha 2

- **Chống bán vượt tồn kho & chống Deadlock**: Khóa bi quan `PESSIMISTIC_WRITE` theo thứ tự `productId` tăng dần kết hợp ràng buộc `CHECK` mức DB.
- **Chống đặt đơn trùng lặp (`Idempotency-Key`)**: Khóa dòng khách hàng `FOR UPDATE` + bảng `order_idempotency` đối chiếu chữ ký SHA-256 (`OrderRequestFingerprint`), an toàn khi nhấn đúp hoặc mất mạng gửi lại.
- **Khử N+1 Query & Composite Indexes (`V4`)**: `JdbcOrderReadStore` nạp danh sách đơn hàng phân trang + mặt hàng chỉ với **3 câu SQL cố định** (giảm P95 lịch sử đơn hàng **-76.5%**).
- **Cache sản phẩm chống Cache Stampede**: `CaffeineProductCache` khóa Single-Flight trên từng khóa, giới hạn bộ nhớ, TTL đơn điệu và vô hiệu hóa hai pha (`immediate + afterCommit`) khi phát sinh thay đổi sản phẩm/tồn kho/đơn hàng.
- **Giao diện hợp nhất**: Đầy đủ luồng mua hàng của khách (`/`, `/products`, `/cart`, `/checkout`, `/orders`) và cổng quản trị (`/admin`, `/admin/products`, `/admin/inventory`, `/admin/orders`) dùng chung `ApiClient` & lưu phiên `localStorage`.

## 3. Sơ đồ ER

![Sơ đồ ER](images/ER.png)

*(Pha 2 bổ sung bảng `order_idempotency` ở migration `V3` và bộ 8 chỉ mục truy vấn ở migration `V4`).*

## 4. Cài đặt và Khởi chạy Nhanh

### Cách 1: Chạy Local Nhanh (H2 In-Memory + Next.js Dev)

Yêu cầu: **JDK 21+** và **Node.js 20/22+**.

**Bước 1 – Khởi động Backend (cổng `18080`):**
```powershell
.\mvnw.cmd spring-boot:run
```
- Swagger UI: http://localhost:18080/swagger-ui.html
- Tài khoản ADMIN mẫu trên H2: `admin@example.com` / `Admin@123` (dữ liệu RAM tự xóa khi tắt JVM).

**Bước 2 – Khởi động Frontend (cổng `3000`, mở cửa sổ terminal thứ hai):**
```powershell
cd frontend
if (-not (Test-Path .env.local)) { Copy-Item .env.example .env.local }
npm install
npm run dev
```
- Giao diện Khách hàng: http://localhost:3000
- Giao diện Quản trị (đăng nhập bằng tài khoản ADMIN): http://localhost:3000/admin

### Cách 2: Khởi động Toàn Hệ thống bằng Docker Compose (`mysql` + `api` + `frontend`)

Yêu cầu: **Docker Desktop** đang chạy.

```powershell
if (-not (Test-Path -LiteralPath .env)) {
    Copy-Item -LiteralPath .env.example -Destination .env
}
```
Mở `.env` và điền các giá trị riêng tư:
- `MYSQL_PASSWORD` và `MYSQL_ROOT_PASSWORD`
- `BOOTSTRAP_ADMIN_EMAIL` và `BOOTSTRAP_ADMIN_PASSWORD` (tối thiểu 12 ký tự, đủ chữ hoa, chữ thường, chữ số và ký tự đặc biệt; chỉ khởi tạo khi bảng `users` còn trống)
- `JWT_SECRET` (chuỗi Base64 tối thiểu 32 byte ngẫu nhiên, sinh nhanh trên cả Windows PowerShell 5.1 và PowerShell 7):
```powershell
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create(); $b = New-Object byte[] 48; $rng.GetBytes($b); [Convert]::ToBase64String($b)
```

Khởi chạy cụm chuẩn (`mysql` + `api` + `frontend` + `gatekeeper`):
```powershell
docker compose config --quiet
docker compose up --build -d --wait --wait-timeout 300
docker compose ps
```
Hoặc khởi chạy **đầy đủ chế độ Database Cluster Primary–Replica + Telemetry Sidecar**:
```powershell
docker compose --profile cluster up --build -d --wait --wait-timeout 300
```
- **Cổng thống nhất qua Nginx Gatekeeper & API Gateway**: http://localhost:8080 (chặn `/h2-console`, định tuyến cả UI, `/bff/*` và `/api/*` trên cùng một origin)
- **Frontend & BFF trực tiếp (Customer & Admin)**: http://localhost:3000
- **Backend API & Swagger**: http://localhost:18081/swagger-ui.html
- **MySQL 8.4 Primary**: `127.0.0.1:3309` (schema `single_store_team`, kèm `mysql-replica` ở mạng nội bộ `db_net` khi bật `--profile cluster`)

## 5. Danh mục 28 API Endpoints Chuẩn

Đặc tả đầy đủ nằm tại [docs/openapi.json](docs/openapi.json) và bản xem offline [docs/api-preview.html](docs/api-preview.html):
- **Xác thực & Tài khoản**: `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/users/me`, `POST /api/users/me/password`
- **Sản phẩm & Tồn kho**: `GET /api/products`, `GET /api/products/search`, `GET /api/products/{id}`, `POST /api/products`, `PUT /api/products/{id}`, `PATCH /api/products/{id}/stock`, `DELETE /api/products/{id}`, `GET /api/admin/products/{productId}/inventory`, `POST /api/admin/products/{productId}/inventory/adjustments`
- **Giỏ hàng & Đơn hàng**: `GET /api/cart`, `PUT /api/cart/items/{productId}`, `DELETE /api/cart/items/{productId}`, `DELETE /api/cart`, `POST /api/cart/checkout` (hỗ trợ header `Idempotency-Key`), `POST /api/orders` (hỗ trợ header `Idempotency-Key`), `GET /api/orders/me`, `GET /api/orders/me/search`, `GET /api/orders/{id}`, `PATCH /api/orders/{id}/cancel`
- **Quản trị Đơn hàng & Hệ thống**: `GET /api/admin/orders`, `GET /api/admin/orders/search`, `GET /api/admin/orders/{id}`, `PATCH /api/admin/orders/{id}/status`, `GET /api/health`

## 6. Chạy Kiểm thử và Thực nghiệm Benchmark

```powershell
# 1. Chạy toàn bộ 156 bài test Backend (Unit, Architecture, Persistence, Concurrency, E2E)
.\mvnw.cmd clean verify

# 2. Kiểm tra build & TypeScript strict cho Frontend (13 routes)
cd frontend
npm run build
cd ..

# 3. Chạy 29 bài kiểm thử hợp đồng OpenAPI, HTTP demo và trình xuất báo cáo tải
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest performance.test_report

# 4. Chạy bộ Benchmark thực nghiệm đối chiếu Baseline A / Baseline B / Optimized C (BM01 - BM12)
python performance/run_phase2_benchmarks.py

# 5. (Khi đang bật Docker MySQL) Kiểm chứng Flyway & tranh chấp giỏ hàng trực tiếp trên MySQL
python scripts/verify_mysql.py --base-url http://localhost:18081 --exercise-cart-concurrently
```
