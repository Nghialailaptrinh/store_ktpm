# 07 — Hướng Dẫn Cài Đặt, Triển Khai Từ Đầu & Xử Lý Sự Cố (`Clean Checkout Guide`)

Tài liệu này đảm bảo **bất kỳ thành viên nào** clone repository trên một máy tính hoàn toàn mới đều có thể tự cài đặt, khởi tạo biến môi trường an toàn, chạy từng cấu hình triển khai, kiểm thử và dọn dẹp môi trường demo mà không phụ thuộc vào máy của Trưởng nhóm.

---

## 1. Yêu Cầu Phần Cứng & Phần Mềm

### 1.1. Cấu hình phần cứng khuyến nghị
- **Phát triển Local (H2 + Next.js) hoặc Single-DB Docker**: CPU `>= 4` luồng, RAM trống `>= 4 GB`, ổ cứng trống `>= 10 GB`.
- **Full Stack Pha 3 (`8–9` containers) hoặc Horizontal Scaling (`3` APIs + `3` Sidecars)**: CPU `>= 6–8` luồng, RAM cấp cho Docker Desktop `>= 6–8 GB`, ổ cứng trống `>= 15 GB`.

### 1.2. Phần mềm cần cài đặt
| Công cụ | Phiên bản yêu cầu | Lệnh kiểm tra nhanh | Ghi chú |
|---|---|---|---|
| **Git** | `>= 2.38` | `git --version` | Hỗ trợ `git worktree` cho benchmark runner. |
| **Java JDK** | **JDK 21 LTS** (Temurin khuyến nghị) | `java -version` | Cần khi chạy backend/test trực tiếp ngoài Docker. |
| **Maven** | **Không cần cài riêng** | `.\mvnw.cmd -v` (Win) / `bash mvnw -v` (Linux/macOS) | Sử dụng Maven Wrapper `3.9.11` đi kèm repo. |
| **Node.js & npm** | **Node.js 22 LTS** (`>= 20.11`) | `node -v` · `npm -v` | Cần khi chạy `frontend` dev/build hoặc Playwright E2E. |
| **Python** | **Python 3.11 – 3.14** | `python --version` | Cần cho script tạo `.env`, nạp dữ liệu demo và benchmark. |
| **Docker & Compose** | Docker Engine `>= 24` + Compose v2 | `docker --version` · `docker compose version` | Đảm bảo Docker Desktop đang ở trạng thái **Engine running**. |

---

## 2. Clone Repository & Khởi Tạo Biến Môi Trường An Toàn (`.env`)

```powershell
# 1. Clone repository và chuyển sang nhánh release candidate
git clone https://github.com/Nghialailaptrinh/store_ktpm.git
Set-Location store_ktpm
git checkout feature/phase3-advanced-architecture

# 2. Cài đặt thư viện Python nhẹ phục vụ script kiểm chứng & benchmark
python -m pip install -r performance/requirements.txt

# 3. Tự động sinh tệp .env cục bộ với mật khẩu ngẫu nhiên chuẩn bảo mật cho TẤT CẢ các profile!
# (Script KHÔNG BAO GIỜ ghi đè tệp .env đã có nếu không truyền cờ --force)
python scripts/init_local_env.py
```

**Script [`../../scripts/init_local_env.py`](../../scripts/init_local_env.py) tự động đảm bảo các ràng buộc kỹ thuật dễ nhầm lẫn**:
- `JWT_SECRET`: Chuỗi Base64 của 48 bytes ngẫu nhiên (`>= 32 bytes` bắt buộc cho HMAC-SHA256).
- `MYSQL_REPLICA_PASSWORD`: Độ dài `29` bytes ASCII (tuân thủ nghiêm ngặt giới hạn `16..32` bytes của giao thức `CHANGE REPLICATION SOURCE TO` trên MySQL 8.4).
- `BOOTSTRAP_ADMIN_EMAIL` (`admin@store.local`) và `BOOTSTRAP_ADMIN_PASSWORD` (29 ký tự đủ chữ hoa, chữ thường, chữ số và ký tự đặc biệt theo chuẩn `BootstrapAdminConfig`). Mở tệp `.env` trên máy của bạn để lấy mật khẩu đăng nhập Admin.

---

## 3. Khởi Động Hệ Thống Theo 6 Cấp Độ Triển Khai

> **Lưu ý quan trọng về kết hợp Compose overrides**: Chỉ sử dụng đúng các tổ hợp `-f ...` đã được thiết kế và kiểm chứng dưới đây; không tự ý ghép chồng chéo mọi tệp override cùng lúc. Nếu chuyển giữa `compose.scale.yaml` và các profile đơn API, nhớ xóa biến `$env:GATEKEEPER_CONF_FILE` (`Remove-Item Env:GATEKEEPER_CONF_FILE -ErrorAction SilentlyContinue`).

### Profile A — Phát triển Local cực nhanh (Không cần Docker: H2 + Next.js Dev)
```powershell
# Terminal 1: Khởi chạy Spring Boot trên H2 MySQL-mode (:18080)
# Tự động nạp sẵn tài khoản dev H2: admin@example.com / Admin@123 + 2 sản phẩm mẫu
.\mvnw.cmd spring-boot:run

# Terminal 2: Khởi chạy giao diện Next.js (:3000)
Set-Location frontend
if (-not (Test-Path .env.local)) { Copy-Item .env.example .env.local }
npm ci
npm run dev
```
- Truy cập UI tại `http://localhost:3000` (API lắng nghe tại `http://localhost:18080/api/health`).

### Profile B — Single Database Deployment chuẩn (`D06` — chỉ mở cổng `:8080`)
```powershell
Remove-Item Env:GATEKEEPER_CONF_FILE -ErrorAction SilentlyContinue
docker compose -f compose.yaml up --build -d --wait --wait-timeout 300
```
- Giao diện Khách hàng: `http://localhost:8080`
- Giao diện Quản trị viên: `http://localhost:8080/admin` (đăng nhập bằng `BOOTSTRAP_ADMIN_EMAIL` / `BOOTSTRAP_ADMIN_PASSWORD` trong `.env`)
- Kiểm tra sức khỏe: `Invoke-RestMethod http://localhost:8080/api/health` và `http://localhost:8080/gatekeeper/health`

### Profile C — Cụm MySQL Primary–Replica GTID + Telemetry Sidecar (`D07`)
```powershell
Remove-Item Env:GATEKEEPER_CONF_FILE -ErrorAction SilentlyContinue
docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300
```

### Profile D — Full Stack Pha 3 (`D08` — Khuyến nghị cho buổi Demo Bảo vệ)
Bao gồm: Nginx Gatekeeper + Next.js BFF + Spring Boot API + MySQL 8.4 + S3 Object Storage (`:19000`) + RabbitMQ 4.0 + 2 Competing Job Workers + Nginx Outbound Ambassador + Provider Simulator.
```powershell
Remove-Item Env:GATEKEEPER_CONF_FILE -ErrorAction SilentlyContinue
docker compose `
  -f compose.yaml `
  -f compose.storage.yaml `
  -f compose.async.yaml `
  -f compose.workers.yaml `
  -f compose.integration.yaml `
  up --build -d --scale job-worker=2 --wait --wait-timeout 300

# Nạp bộ dữ liệu demo chuẩn (3 customers, 25 sản phẩm, 10 đơn hàng mẫu)
python scripts/prepare_demo_dataset.py seed --gateway-url http://127.0.0.1:8080
```

### Profile E — Mở rộng Ngang 3 Stateless API Instances + 3 Sidecars (`D09`)
```powershell
$env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
docker compose `
  -f compose.yaml `
  -f compose.async.yaml `
  -f compose.scale.yaml `
  up --build -d --wait --wait-timeout 300
```

### Profile F — Đặt thêm Layer-7 OWASP WAF phía trước Gatekeeper
```powershell
Remove-Item Env:GATEKEEPER_CONF_FILE -ErrorAction SilentlyContinue
docker compose -f compose.yaml -f compose.waf.yaml up --build -d --wait --wait-timeout 300
```
- Truy cập qua cổng WAF: `http://localhost:18088` (cấu hình qua `WAF_HOST_PORT` và `WAF_MODE=Blocking` hoặc `DetectionOnly` trong `.env`).

---

## 4. Chạy Kiểm Thử, Dừng Hệ Thống & Dọn Dẹp An Toàn

### 4.1. Các lệnh kiểm thử tự động
```powershell
# 1. Toàn bộ Unit, ArchUnit & H2 Integration Tests của Backend + đóng gói Boot JAR
.\mvnw.cmd -B --no-transfer-progress clean verify

# 2. Kiểm thử Frontend (TypeScript, Node BFF & Idempotency Tests, ESLint, Production Build)
Push-Location frontend
npm ci
npx tsc --noEmit
node --test tests/checkoutKey.test.mjs tests/bff.test.mjs
npm run lint
npm run build
Pop-Location

# 3. Kiểm thử hợp đồng OpenAPI, liên kết tài liệu, Evidence Manifest, MySQL GTID & Benchmark Runners
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest discover -s performance -p "test_*.py"

# 4. Bộ nghiệm thu phụ thuộc thật (tự dựng & tự xóa container tạm riêng, không đụng volume của bạn)
.\scripts\verify_release_dependencies.ps1
.\scripts\verify_release_gateway.ps1
```

### 4.2. Dừng hệ thống & Quy tắc bảo vệ dữ liệu
- **Dừng stack thông thường (giữ nguyên toàn bộ dữ liệu MySQL/S3/RabbitMQ đã tạo)**:
  ```powershell
  docker compose `
    -f compose.yaml `
    -f compose.storage.yaml `
    -f compose.async.yaml `
    -f compose.workers.yaml `
    -f compose.integration.yaml `
    down
  ```
- **Chỉ khi muốn khởi tạo lại một môi trường demo dùng một lần tách biệt hoàn toàn**: Hãy đặt `--project-name store-demo-temp` ngay từ lúc `up` và chỉ dùng `--volumes` trên đúng `--project-name store-demo-temp` đó. **Không bao giờ** chạy `docker volume prune` hay xóa volume mặc định khi đang có dữ liệu cần giữ.

---

## 5. Xử Lý 10 Lỗi Thường Gặp Thực Tế (`Troubleshooting`)

| Triệu chứng / Thông báo lỗi | Nguyên nhân gốc | Cách khắc phục an toàn |
|---|---|---|
| `open //./pipe/dockerDesktopLinuxEngine: The system cannot find the file specified` | Docker Desktop chưa bật hoặc Engine chưa khởi động xong. | Mở ứng dụng **Docker Desktop**, đợi biểu tượng góc dưới báo **Engine running** rồi chạy lại lệnh. |
| `Bind for 127.0.0.1:8080 failed: port is already allocated` | Cổng `8080` (hoặc `19000` của S3) đang bị ứng dụng khác trên máy chiếm. | Đổi `GATEWAY_HOST_PORT=18080` (hoặc `STORAGE_HOST_PORT=19001`) trong tệp `.env` rồi chạy lại `docker compose ... up -d`. |
| `required variable MYSQL_PASSWORD / JWT_SECRET is missing a value` | Chưa tạo tệp `.env` hoặc sao chép `.env.example` mà chưa điền giá trị. | Chạy `python scripts/init_local_env.py --force` (trên môi trường mới) để điền tự động đầy đủ các khóa ngẫu nhiên hợp lệ. |
| `BOOTSTRAP_ADMIN_PASSWORD cần 12-72 ký tự đủ độ mạnh` hoặc `JWT secret quá ngắn` | Tự gõ mật khẩu ngắn kiểu `123456` hoặc đặt `JWT_SECRET` không phải chuỗi Base64 >= 32 bytes. | Dùng giá trị chuẩn do `python scripts/init_local_env.py` sinh ra (`Adm@9...` và Base64 48 bytes). Lưu ý `BOOTSTRAP_ADMIN_*` chỉ tạo tài khoản khi bảng `users` còn trống. |
| `ERROR 3056 (HY000): The password provided for the replication user exceeds 32 characters` | `MYSQL_REPLICA_PASSWORD` dài quá `32` bytes (giới hạn cứng của MySQL 8.4 replication). | Đặt `MYSQL_REPLICA_PASSWORD` trong khoảng `16..32` ký tự ASCII (script `init_local_env.py` luôn sinh đúng `29` bytes). |
| `mysql` container ở trạng thái `starting` trong 30–60 giây đầu | Lần đầu khởi tạo volume mới, InnoDB cần khởi tạo tablespace & chứng chỉ. | Hoàn toàn bình thường; cờ `--wait --wait-timeout 300` sẽ tự đợi `mysql` sang `healthy` rồi mới bật `api`. |
| Lỗi tải thư viện Maven Central (`Connection reset` / `429 Too Many Requests`) | Mạng chập chờn hoặc Maven Central giới hạn kết nối khi tải nhiều JAR lần đầu. | Trên Linux/macOS chạy `bash scripts/bootstrap-maven.sh` trước, và thêm `-Dhttp.keepAlive=false -Daether.connector.http.retryHandler.count=6` khi build lần đầu. |
| `RabbitMQ connection refused` khi chạy `api` ngoài Docker | Mặc định `application.yml` tắt RabbitMQ (`RABBITMQ_ENABLED=false`), nhưng nếu bạn bật `true` khi chưa có broker sẽ báo lỗi kết nối. | Khi chạy local H2 đơn giản hãy giữ mặc định `RABBITMQ_ENABLED=false`; khi cần RabbitMQ hãy chạy qua `compose.async.yaml`. |
| Upload ảnh Valet Key trên trình duyệt báo lỗi mạng CORS / không kết nối được `:19000` | Bạn đổi `GATEWAY_HOST_PORT` sang cổng khác (ví dụ `18080`) nhưng mở trình duyệt bằng `localhost` khác với `CORS_ALLOWED_ORIGINS`, hoặc thiếu `-f compose.storage.yaml`. | Đảm bảo chạy kèm `-f compose.storage.yaml` và truy cập đúng cổng đã khai báo trong `GATEWAY_HOST_PORT`. |
| `Executable doesn't exist at ... playwright` khi chạy `npm run test:e2e` | Chưa cài trình duyệt Chromium cho Playwright trên máy mới. | Chạy `Set-Location frontend; npx playwright install chromium` (trên Ubuntu thêm `--with-deps`). |
