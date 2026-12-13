# Hướng Dẫn Triển Khai & Vận Hành Đa Profile (`Phase 3 Deployment Guide`)

> **Hướng dẫn cài đặt từ checkout sạch & xử lý sự cố từng bước**: Xem thêm [`docs/handover/07_HUONG_DAN_TRIEN_KHAI.md`](../handover/07_HUONG_DAN_TRIEN_KHAI.md) và cẩm nang vận hành 7 kịch bản demo tại [`docs/handover/06_HUONG_DAN_DEMO.md`](../handover/06_HUONG_DAN_DEMO.md).

Hệ thống Store KTPM sử dụng kiến trúc **Docker Compose phân lớp theo overlay**, cho phép khởi chạy từ cấu hình cơ bản một cơ sở dữ liệu đến cấu hình phân tán đầy đủ mà không nhân bản tệp cấu hình và không mở cổng nội bộ trái phép.

---

## 1. Chuẩn bị biến môi trường (`.env`)

Khởi tạo tự động tệp `.env` với các khóa bí mật ngẫu nhiên hợp lệ từ mẫu `.env.example` (mẫu `.env.example` để trống toàn bộ secret; tuyệt đối không commit `.env` chứa mật khẩu thật lên Git):

```powershell
# Tự động sinh mật khẩu dùng thử an toàn (MYSQL_REPLICA_PASSWORD <= 32 bytes ASCII, JWT_SECRET Base64 48 bytes)
# Không ghi đè nếu .env đã tồn tại (dùng --force nếu muốn tạo mới trên môi trường thử nghiệm)
python scripts/init_local_env.py
```

Các biến bắt buộc tối thiểu trong `.env`:
- `MYSQL_USER`, `MYSQL_PASSWORD`, `MYSQL_ROOT_PASSWORD`
- `JWT_SECRET` (chuỗi ngẫu nhiên tối thiểu 32 bytes / Base64 48 bytes)
- `BOOTSTRAP_ADMIN_EMAIL`, `BOOTSTRAP_ADMIN_PASSWORD`
- Khi bật **Cluster (`compose.cluster.yaml`)**: `MYSQL_REPLICA_PASSWORD` (**độ dài từ 16 đến tối đa 32 bytes ASCII** theo giới hạn giao thức replication của MySQL 8.4).
- Khi bật **Object Storage (`compose.storage.yaml`)**: `OBJECT_STORAGE_ACCESS_KEY`, `OBJECT_STORAGE_SECRET_KEY`.
- Khi bật **Async / Workers (`compose.async.yaml`, `compose.workers.yaml`)**: `RABBITMQ_USER`, `RABBITMQ_PASSWORD`.

> **Lưu ý an toàn dữ liệu**: Khi tắt các môi trường đang chứa dữ liệu người dùng, chỉ dùng `docker compose ... down` (**không** thêm `--volumes`). Cờ `--volumes` chỉ dùng cho các project kiểm thử/benchmark tạm thời có `--project-name` riêng.

---

## 2. Các cấp độ triển khai (`Deployment Profiles` — Mục XX)

### 2.1. Edge / Basic Deployment (Mặc định chuẩn sản xuất 1 DB)
Gồm: **Nginx Gatekeeper/Gateway + Next.js UI/BFF + Spring Boot API + MySQL 8.4 Primary**. Chỉ duy nhất cổng Gateway (`GATEWAY_HOST_PORT`, mặc định `8080`) được mở ra máy chủ; Backend và MySQL nằm hoàn toàn trong mạng nội bộ `internal: true`.

```powershell
docker compose -f compose.yaml up --build -d --wait --wait-timeout 300
```

- Giao diện cửa hàng & Admin: `http://localhost:8080`
- Kiểm tra sức khỏe công khai: `http://localhost:8080/api/health`

### 2.2. Development / Debug Mode (Mở cổng debug cục bộ trên Loopback)
Dành riêng cho lập trình viên cần gọi trực tiếp Spring Boot (`127.0.0.1:18081`), Next.js (`127.0.0.1:13000`) hoặc MySQL (`127.0.0.1:13306`):

```powershell
docker compose -f compose.yaml -f compose.debug.yaml up --build -d --wait --wait-timeout 300
```

### 2.3. Database Cluster + Telemetry Sidecar (`Primary–Replica GTID`)
Bổ sung **MySQL 8.4 GTID Replica (`super_read_only=ON`)**, định tuyến tách đọc/ghi theo mức nhất quán (`STRONG` vs `EVENTUAL`) và **Observability Sidecar**:

```powershell
docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300
```

### 2.4. Media Object Storage (`Valet Key`) & Event Backbone (`RabbitMQ + Workers`)
Bổ sung **S3 Object Storage (`pgsty/silo`)**, **RabbitMQ 4.0** và các **Competing Background Job Workers** (có thể scale linh hoạt số lượng worker xử lý import CSV & xuất báo cáo):

```powershell
docker compose `
  -f compose.yaml `
  -f compose.storage.yaml `
  -f compose.async.yaml `
  -f compose.workers.yaml `
  up --build -d --scale job-worker=2 --wait --wait-timeout 300
```

- Cổng dữ liệu S3 phục vụ trực tiếp cho Presigned URL Valet Key: `127.0.0.1:19000` (cổng quản trị console `:9001` và cổng RabbitMQ `:5672/:15672` **không** mở ra host).

### 2.5. External Integration (`Provider Simulator + Outbound Ambassador`)
Bổ sung dịch vụ giả lập đối tác bên ngoài (**Payment, Shipping, Email, Legacy Order**) đứng sau **Nginx Outbound Ambassador** (tiêm khóa API bí mật, kiểm soát allowlist và pooling kết nối trên mạng nội bộ `integration_net`):

```powershell
docker compose `
  -f compose.yaml `
  -f compose.storage.yaml `
  -f compose.async.yaml `
  -f compose.workers.yaml `
  -f compose.integration.yaml `
  up --build -d --wait --wait-timeout 300
```

### 2.6. Layer-7 WAF Profile (`DetectionOnly` / `Blocking`)
Đặt lớp **Layer-7 WAF (OWASP CRS ruleset)** phía trước Nginx Gatekeeper để lọc SQLi, XSS, Path Traversal, Command Injection:

```powershell
docker compose -f compose.yaml -f compose.waf.yaml up --build -d --wait --wait-timeout 300
```
- Truy cập qua cổng WAF: `http://localhost:18088` (`WAF_HOST_PORT`, mặc định `18088`; cấu hình `WAF_MODE=DetectionOnly` để kiểm tra false positive hoặc `WAF_MODE=Blocking` để chặn thực tế).

### 2.7. Horizontal Scaling / Advanced Topology (`3 Stateless API Instances + Per-Instance Sidecars`)
Khởi chạy **3 API instances phi trạng thái (`api`, `api-2`, `api-3`)** phía sau Nginx Load Balancer (`deploy/nginx/gatekeeper-scale.conf`), đồng bộ xóa cache sản phẩm qua RabbitMQ và gắn **3 Sidecar riêng biệt** (`telemetry-sidecar`, `-2`, `-3`) trong ngân sách kết nối MySQL có kiểm soát (`7 + 7 + 6 = 20` connections):

```powershell
$env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
docker compose `
  -f compose.yaml `
  -f compose.async.yaml `
  -f compose.scale.yaml `
  up --build -d --wait --wait-timeout 300
```

---

## 3. Lệnh Kiểm Thử & Tái Lập Thực Nghiệm

```powershell
# 1. Kiểm thử toàn bộ Backend (Unit + ArchUnit + Integration trên H2) & đóng gói Boot JAR
.\mvnw.cmd -B --no-transfer-progress verify

# 2. Kiểm thử hợp đồng OpenAPI (77 operations), WAF, Sidecar, MySQL Init & Benchmark Runner
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest discover -s performance -p "test_*.py"

# 3. Kiểm thử tích hợp đầy đủ với MySQL 8.4 + RabbitMQ 4 + Silo S3 + Simulator + Playwright E2E thật
.\scripts\verify_release_dependencies.ps1 -Offline
.\scripts\verify_release_gateway.ps1 -LocalImages

# 4. Kiểm thử Frontend TypeScript, BFF Unit Tests, ESLint và Production Build
Push-Location frontend
npx tsc --noEmit
node --test tests/checkoutKey.test.mjs tests/bff.test.mjs
npm run lint
npm run build
Pop-Location

# 5. Chạy thực nghiệm hậu kỳ F12 (1 API + 2 Competing Job Workers trên MySQL 8.4 + RabbitMQ + S3 thật)
python performance/run_release_postfix_verification.py --repetitions 3

# 6. Chạy lại bất kỳ thực nghiệm kiến trúc Pha 3 nào (BM-P3-01 .. BM-P3-14)
python performance/run_phase3_benchmarks.py --benchmark BM-P3-13 --repetitions 3
```

---

## 4. Quy trình Migration (`V1` → `V11`) và Thứ tự Nâng cấp (`Deployment Order`)

1. **Bảo toàn lịch sử schema**: Không bao giờ sửa đổi các tệp Flyway đã phát hành (`V1`..`V10`). Bản nâng cấp `V11__background_job_leases_and_recovery.sql` bổ sung các cột `claim_token`, `lease_expires_at`, `last_heartbeat_at`, `max_attempts`, `next_attempt_at` kèm giá trị mặc định tương thích ngược cho cả cơ sở dữ liệu nâng cấp lẫn cơ sở dữ liệu khởi tạo mới (bao gồm MySQL Primary–Replica GTID và H2 `schema-h2.sql`).
2. **Thứ tự triển khai bắt buộc & giới hạn Rolling Upgrade**:
   - **Bước 1**: Sao lưu MySQL Primary trước khi nâng cấp.
   - **Bước 2**: Dừng toàn bộ tiến trình `job-worker` phiên bản cũ trước khi áp dụng bản mới (**không** chạy song song worker trước `V11` và worker `V11`, vì worker cũ chưa kiểm tra giao thức `claim_token` / `lease_expires_at` có thể vi phạm quyền sở hữu thực thi của worker mới).
   - **Bước 3**: Khởi động instance `api` chính (`SPRING_FLYWAY_ENABLED=true`) để Flyway hoàn tất migration lên MySQL Primary (và nhân bản GTID sang Replica nếu bật `compose.cluster.yaml`) trước khi nhận tải.
   - **Bước 4**: Khởi động các container `job-worker` và các bản sao `api-2`, `api-3` (`SPRING_FLYWAY_ENABLED=false`, `depends_on: api: service_healthy`).
