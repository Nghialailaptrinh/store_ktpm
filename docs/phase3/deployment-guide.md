# Hướng Dẫn Triển Khai & Vận Hành Đa Profile (`Phase 3 Deployment Guide`)

Hệ thống Store KTPM sử dụng kiến trúc **Docker Compose phân lớp theo overlay**, cho phép khởi chạy từ cấu hình cơ bản một cơ sở dữ liệu đến cấu hình phân tán đầy đủ mà không nhân bản tệp cấu hình và không mở cổng nội bộ trái phép.

---

## 1. Chuẩn bị biến môi trường (`.env`)

Tạo tệp `.env` từ mẫu `.env.example` (tuyệt đối không commit `.env` chứa mật khẩu thật lên Git):

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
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
- Truy cập qua cổng WAF: `http://localhost:18082` (cấu hình `WAF_MODE=DetectionOnly` để kiểm tra false positive hoặc `WAF_MODE=Blocking` để chặn thực tế).

### 2.7. Horizontal Scaling / Advanced Topology (`3 Stateless API Instances + Per-Instance Sidecars`)
Khởi chạy **3 API instances phi trạng thái (`api`, `api-2`, `api-3`)** phía sau Nginx Load Balancer (`deploy/nginx/gatekeeper-scale.conf`), đồng bộ xóa cache sản phẩm qua RabbitMQ và gắn **3 Sidecar riêng biệt** (`telemetry-sidecar`, `-2`, `-3`) trong ngân sách kết nối MySQL có kiểm soát (`7 + 7 + 6 = 20` connections):

```powershell
$env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
docker compose `
  -f compose.yaml `
  -f compose.storage.yaml `
  -f compose.async.yaml `
  -f compose.integration.yaml `
  -f compose.scale.yaml `
  up --build -d --wait --wait-timeout 300
```

---

## 3. Lệnh Kiểm Thử & Tái Lập Thực Nghiệm

```powershell
# 1. Kiểm thử toàn bộ Backend (Unit + ArchUnit + Integration trên H2) & đóng gói Boot JAR
.\mvnw.cmd -B --no-transfer-progress verify

# 2. Kiểm thử hợp đồng OpenAPI (75 operations), WAF, Sidecar, MySQL Init & Benchmark Runner
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest discover -s performance -p "test_*.py"

# 3. Kiểm thử Frontend TypeScript, BFF Unit Tests, ESLint và Production Build
Push-Location frontend
npx tsc --noEmit
node --test tests/*.test.mjs
npm run lint
npm run build
Pop-Location

# 4. Chạy lại bất kỳ thực nghiệm kiến trúc Pha 3 nào (BM-P3-01 .. BM-P3-14)
python performance/run_phase3_benchmarks.py --benchmark BM-P3-13 --repetitions 3
```
