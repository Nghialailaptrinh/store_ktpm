# Store KTPM — Hệ Thống Thương Mại Điện Tử (Clean Architecture & Distributed Patterns)

> **Tài liệu bàn giao nhóm, sơ đồ kiến trúc & nghiệm thu**:
> - **Điểm bắt đầu cho toàn nhóm & Phân công công việc**: [`docs/handover/00_TONG_QUAN_VA_TIEN_DO.md`](docs/handover/00_TONG_QUAN_VA_TIEN_DO.md) · [`docs/handover/01_PHAN_CONG_CONG_VIEC.md`](docs/handover/01_PHAN_CONG_CONG_VIEC.md) · 3 bản giao việc độc lập: [`TV1`](docs/phan-cong/TV1_README_NOI_DUNG_SLIDE.md) · [`TV2`](docs/phan-cong/TV2_DO_LUONG_SO_SANH.md) · [`TV3`](docs/phan-cong/TV3_THUYET_TRINH_DEMO.md)
> - **Bộ 15 sơ đồ kiến trúc & sequence chuẩn hóa (`D01`–`D15`)**: [`docs/diagrams/README.md`](docs/diagrams/README.md)
> - Biên bản nghiệm thu tổng hợp & trạng thái phát hành: [`docs/phase3/release-acceptance.md`](docs/phase3/release-acceptance.md)
> - Biên bản nghiệm thu độc lập Baseline Pha 2 (16 yêu cầu gốc): [`docs/phase2/phase2-acceptance.md`](docs/phase2/phase2-acceptance.md)
> - Kiến trúc chi tiết Pha 3 & giao thức Background Job/CQRS/Geode: [`docs/phase3/architecture.md`](docs/phase3/architecture.md)
> - Ma trận truy vết 25 mẫu kiến trúc: [`docs/phase3/pattern-traceability.md`](docs/phase3/pattern-traceability.md) · [`docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md)
> - Báo cáo kiểm thử tích hợp & tiêm lỗi: [`docs/phase3/integration-and-failure-tests.md`](docs/phase3/integration-and-failure-tests.md)
> - Báo cáo thực nghiệm hiệu năng & danh mục benchmark: [`docs/phase3/benchmark-results.md`](docs/phase3/benchmark-results.md) · [`docs/handover/08_DANH_MUC_BENCHMARK.md`](docs/handover/08_DANH_MUC_BENCHMARK.md) · [`docs/phase3/evidence-manifest.json`](docs/phase3/evidence-manifest.json)

Hệ thống mua hàng trực tuyến một cửa hàng (**Store KTPM**) được phát triển qua 3 pha trên nền tảng **Modular Monolith tuân thủ Clean Architecture** (**Java 21 / Spring Boot 3.5**), kết hợp **Next.js 16 / React 19 / TypeScript (UI + Customer/Admin BFF)**, **Nginx Gatekeeper / API Gateway / Load Balancer / Outbound Ambassador**, **MySQL 8.4 Primary–Replica (GTID Replication + Read/Write Splitting)**, **RabbitMQ 4.0 (Transactional Outbox, Pub/Sub, Priority Queue, Competing Consumers)**, **S3-Compatible Object Storage (`pgsty/silo` — Valet Key & Claim Check)**, **Resilience4j** và **Observability Sidecar**.

---

## 1. Kiến trúc & Các Thành phần Chính

| Thành phần | Vai trò & Cơ chế kỹ thuật thực tế |
|---|---|
| **Nginx Gatekeeper, API Gateway & LB** (`deploy/nginx/gatekeeper.conf`, `gatekeeper-scale.conf`) | Điểm vào công khai duy nhất (`:8080`) ở chế độ deployment; chặn `/h2-console`, `/actuator`, `/swagger-ui`, `/v3/api-docs`, `/api/internal/*` (`403 JSON`); giới hạn kích thước body (`413 JSON`); rate-limit vòng ngoài `/api/auth/` (`429 JSON` + `Retry-After`); truyền `X-Request-Id` và cân bằng tải round-robin không sticky session qua nhiều API instances. *(Tùy chọn đặt thêm Layer-7 OWASP WAF qua `compose.waf.yaml`)*. |
| **Next.js UI & Customer/Admin BFF** (`frontend/src/app/bff/*`) | Trình duyệt gọi URL tương đối `/api/*` và `/bff/*` cùng origin với Gateway. Bốn BFF endpoints (`/bff/customer/storefront`, `/bff/customer/order-detail`, `/bff/admin/overview`, `/bff/admin/operations-overview`) tổng hợp song song dữ liệu qua mạng nội bộ Docker kèm `AbortController` timeout và suy giảm từng phần minh bạch, tuyệt đối không chứa logic quyết định giá/tồn kho/thanh toán. |
| **Spring Boot Modular Monolith** (`vn.edu.sales.*`) | Giữ ranh giới `api -> application -> domain <- infrastructure` được bảo vệ bởi `ArchitectureTest` (`6` luật ArchUnit). Đồng bộ hóa thao tác ghi giỏ hàng & đặt hàng bằng `CustomerCommandLock` + `Idempotency-Key` (SHA-256 payload fingerprint) + khóa `PESSIMISTIC_WRITE` sản phẩm theo thứ tự ID tăng dần; khử N+1 truy vấn đơn hàng; `InMemoryProductCache` (Single-Flight + xóa cache sau commit & qua RabbitMQ liên instance). |
| **MySQL 8.4 Primary–Replica & CQRS Read Model** (`compose.cluster.yaml`, `ReadWriteRoutingDataSource`, `V1`–`V11`) | Tách **Strong Consistency (Primary)** cho xác thực, giỏ hàng, đặt/hủy đơn, thanh toán và nạp cache chi tiết; **Eventual Consistency (Replica + Fail-safe về Primary)** được giám sát bởi `ReplicaHealthMonitor` (kiểm tra IO/SQL thread, `read_only` và ngưỡng lag). Bảng thống kê **CQRS Projection** (`V9`) cập nhật bất đồng bộ qua sự kiện kèm API đối soát tái lập nguyên tử (`POST /api/admin/dashboard/projections/rebuild`). |
| **Valet Key & Claim Check Object Storage** (`compose.storage.yaml`, `ProductImageService`) | Cấp Presigned `PUT`/`GET` URL ký số AWS SigV4 trực tiếp tới S3 (`pgsty/silo`), tách luồng nhị phân ảnh/CSV khỏi Spring Boot; xác minh kích thước & chữ ký magic bytes (`PNG`/`JPEG`/`WEBP`) trên bản sao bất biến trước khi công bố. |
| **Transactional Outbox, RabbitMQ Pub/Sub & Leased Background Jobs** (`compose.async.yaml`, `compose.workers.yaml`) | Mọi sự kiện miền, ý định gửi email (`EmailDeliveryRequested`) và thông điệp điều phối tác vụ nền (`JobDispatchRequested`) đều được ghi cùng giao dịch MySQL vào `outbox_events` và phát qua `ConfirmedPublisher` (mandatory + publisher confirms). Các `job-worker` cạnh tranh trên hàng đợi ưu tiên (`store.jobs.high/normal/low`) với giao thức **leased ownership + `claim_token` fencing + heartbeat + crash recovery sweeper** (`V11`) và pipeline nhập CSV 5 trạm (`ProductImportPipeline`). |
| **ACL, Outbound Ambassador & Resilience4j** (`compose.integration.yaml`, `ProviderResilienceCoordinator`) | Dịch thuật mô hình đối tác ngoài (Shipping, Payment, Email, Legacy Orders) qua Anti-Corruption Layer; proxy outbound qua Nginx Ambassador (tiêm `X-Provider-Api-Key`, allowlist, tắt proxy retry); bảo vệ bằng Timeout, Retry có kiểm soát, Circuit Breaker, Semaphore Bulkhead, chia hạn ngạch Outbound Email Rate Limiter theo số consumer instances và Load-Aware Hysteresis Throttling. |
| **Observability Sidecar** (`deploy/sidecar/telemetry_collector.py`) | Gắn theo namespace mạng của từng API container, thu thập định kỳ chỉ số HikariCP, SQL Primary/Replica, cache hit, replica lag, outbox/DLQ, job queue, Circuit Breaker và Throttling ra tệp JSONL xoay vòng dung lượng. |

---

## 2. Chuỗi Migration Flyway (`V1` → `V11`) & Lưu ý Nâng cấp

![Sơ đồ ER nền tảng](images/ER.png)

- Hệ thống quản lý schema qua **11 migration Flyway bất biến (`V1`..`V11`)**, tương thích cả **MySQL 8.4** và **H2 MySQL-mode** (`schema-h2.sql`).
- **Quy tắc triển khai / nâng cấp lên `V11` (`V11__background_job_leases_and_recovery.sql`)**:
  1. Sao lưu MySQL Primary trước khi nâng cấp; không bao giờ sửa các migration lịch sử `V1`..`V10`.
  2. Dừng các container `job-worker` phiên bản cũ trước khi triển khai bản mới (**không** chạy lẫn worker trước `V11` với worker `V11` để bảo toàn giao thức khóa thuê bao `claim_token`).
  3. Khởi động instance `api` chính (`SPRING_FLYWAY_ENABLED=true`) hoàn tất migration trước khi khởi động `job-worker` và các bản sao `api-2`, `api-3` (`SPRING_FLYWAY_ENABLED=false`).

---

## 3. Hướng dẫn Cài đặt & Khởi chạy Theo Profile

Chi tiết đầy đủ các biến `.env` và cấu hình mạng xem tại [`docs/phase3/deployment-guide.md`](docs/phase3/deployment-guide.md).

### 3.1. Phát triển Local Nhanh (Backend H2 `:18080` + Next.js Dev `:3000`)
```powershell
# Terminal 1 - Backend H2
.\mvnw.cmd spring-boot:run

# Terminal 2 - Frontend Dev
Set-Location frontend
if (-not (Test-Path .env.local)) { Copy-Item .env.example .env.local }
npm ci
npm run dev
```

### 3.2. Deployment Chuẩn Một DB qua Nginx Gatekeeper (`:8080`, không mở cổng nội bộ)
```powershell
# Sinh tự động tệp .env với mật khẩu ngẫu nhiên hợp lệ (MYSQL_REPLICA_PASSWORD <= 32 bytes, JWT_SECRET Base64 48 bytes)
# (Không ghi đè nếu .env đã tồn tại; tuyệt đối không commit .env lên Git)
python scripts/init_local_env.py

docker compose -f compose.yaml up --build -d --wait --wait-timeout 300

# (Tùy chọn) Nạp bộ dữ liệu demo tái lập (3 khách hàng, 25 sản phẩm / 5 danh mục, 10 đơn hàng mẫu)
python scripts/prepare_demo_dataset.py seed --gateway-url http://localhost:8080
```
- Truy cập giao diện Khách hàng & Quản trị hợp nhất tại: **http://localhost:8080** (`/admin` dành cho quản trị viên).

### 3.3. Cụm MySQL Primary–Replica GTID + Telemetry Sidecar
```powershell
# Đặt thêm MYSQL_REPLICA_PASSWORD (16..32 bytes ASCII) trong .env
docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300
```

### 3.4. Full Stack Pha 3 (Gatekeeper + BFF + MySQL + S3 Storage + RabbitMQ + Competing Workers + Ambassador + Provider Simulator)
```powershell
# Đặt thêm OBJECT_STORAGE_ACCESS_KEY/SECRET_KEY và RABBITMQ_PASSWORD trong .env
docker compose `
  -f compose.yaml `
  -f compose.storage.yaml `
  -f compose.async.yaml `
  -f compose.workers.yaml `
  -f compose.integration.yaml `
  up --build -d --scale job-worker=2 --wait --wait-timeout 300
```

### 3.5. Mở rộng Ngang 3 Stateless API Instances + Per-Instance Sidecars (`Load Balancing`)
```powershell
$env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
docker compose -f compose.yaml -f compose.async.yaml -f compose.scale.yaml up --build -d --wait --wait-timeout 300
```

---

## 4. Hợp đồng API (`77` REST Operations + `4` BFF Endpoints)

Toàn bộ đặc tả OpenAPI 3.0 được đồng bộ và kiểm chứng tự động bởi `scripts/test_openapi.py` tại [`docs/openapi.json`](docs/openapi.json):

- **Xác thực, Tài khoản & Avatar Valet Key (8)**: Đăng ký, đăng nhập, hồ sơ, đổi mật khẩu, cấp upload intent / xác nhận / xem / xóa ảnh đại diện.
- **Sản phẩm, Thư viện Ảnh Valet Key & Tồn kho Phân trang (17)**: Duyệt/tìm kiếm catalog, CRUD sản phẩm, quản lý nhiều ảnh sản phẩm qua S3 presigned URL, tra cứu tồn kho thấp, điều chỉnh kho và phân trang/lọc lịch sử biến động kho (`GET /api/admin/products/{productId}/inventory?page=&size=&type=`).
- **Giỏ hàng, Đặt hàng Idempotent & Tích hợp Thanh toán/Vận chuyển (18)**: Quản lý giỏ hàng, `increment` nguyên tử, checkout & tạo đơn trực tiếp kèm `Idempotency-Key`, hủy đơn an toàn, báo giá vận chuyển, thanh toán trực tuyến thử nghiệm, đối soát thanh toán `UNKNOWN` và tạo/đối soát vận đơn (`POST /api/orders/{id}/shipment/reconcile`).
- **Thông báo Người dùng, Background Jobs, CSV Pipeline & Quản trị Event/DLQ (19)**: Hộp thư thông báo & badge chưa đọc, nộp tác vụ Import CSV (Valet Key + Claim Check) / Xuất báo cáo (`202 Accepted`), theo dõi tiến độ, xem lỗi từng dòng CSV, hủy job `QUEUED`, giám sát Outbox/RabbitMQ và redrive Dead-Letter Queue.
- **Quản trị Đơn hàng, CQRS Dashboard, Legacy ACL & Sức khỏe Hệ thống (15)**: Tìm kiếm/cập nhật đơn hàng, đối soát thanh toán/vận đơn quản trị, nhập đơn hệ thống cũ (`LEG-*`), thống kê SQL tổng hợp & CQRS Read Model Projection (+ rebuild nguyên tử), trạng thái Circuit Breaker/Bulkhead, `/api/health` công khai và `/api/internal/health/{live,ready}`, `/api/internal/telemetry`.
- **Next.js BFF Routes (4)**: `GET /bff/customer/storefront`, `GET /bff/customer/order-detail`, `GET /bff/admin/overview`, `GET /bff/admin/operations-overview`.

---

## 5. Kiểm thử & Thực nghiệm Benchmark

```powershell
# 1. Backend Unit, ArchUnit & Integration Tests (H2)
.\mvnw.cmd -B --no-transfer-progress verify

# 2. Frontend TypeScript, Node BFF/Idempotency Tests, ESLint & Next.js Production Build
Push-Location frontend
npx tsc --noEmit
node --test tests/checkoutKey.test.mjs tests/bff.test.mjs
npm run lint
npm run build
Pop-Location

# 3. Kiểm thử hợp đồng OpenAPI (77 operations), MySQL GTID scripts, WAF, Sidecar & Benchmark Runners
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest discover -s performance -p "test_*.py"

# 4. Nghiệm thu tích hợp đầy đủ với MySQL 8.4 + RabbitMQ 4 + Silo S3 + Provider Simulator thật
.\scripts\verify_release_dependencies.ps1 -Offline

# 5. Nghiệm thu toàn stack qua Nginx Gateway + 2-Instance Concurrent Payment + Full Playwright Browser E2E
.\scripts\verify_release_gateway.ps1 -LocalImages

# 6. Đối chứng 3 chiến lược khóa tồn kho trên MySQL 8.4 (54 lượt) & thực nghiệm hậu kỳ F12
python performance/compare_stock_locking.py --output target/locking-verify.json
python performance/run_release_postfix_verification.py --repetitions 3

# 7. Thực nghiệm kiến trúc ARCH-0..ARCH-5 (Pha 2) và BM-P3-01..BM-P3-14 (Pha 3)
python performance/run_architecture_benchmarks.py --help
python performance/run_phase3_benchmarks.py --help
```

*(Hướng dẫn chạy bộ đối chứng Before/After `K01`–`K10` trên máy chủ **Kaggle CPU + MySQL 8** bằng [`performance/kaggle_load_test.ipynb`](performance/kaggle_load_test.ipynb) xem chi tiết tại [`docs/phase2/phase2-acceptance.md`](docs/phase2/phase2-acceptance.md#3-hướng-dẫn-chạy-thực-nghiệm-đối-chứng-kaggle-cpu-k01k10)).*

---

## 6. Kịch bản Demo Bảo vệ Đồ án

> Hướng dẫn vận hành đầy đủ 7 kịch bản demo (kèm lệnh kiểm chứng, cách khôi phục và phương án dự phòng) xem tại [`docs/handover/06_HUONG_DAN_DEMO.md`](docs/handover/06_HUONG_DAN_DEMO.md). Công cụ chuẩn bị dữ liệu và mô phỏng tranh chấp: [`scripts/prepare_demo_dataset.py`](scripts/prepare_demo_dataset.py) cùng dữ liệu mẫu CSV tại [`scripts/demo/sample_products_import_60.csv`](scripts/demo/sample_products_import_60.csv).

### 6.1. Demo 1 — Pha 2 (Tính đúng đắn giao dịch, Chống Oversell, Idempotency & Primary–Replica)
1. **Khởi chạy cụm Primary–Replica + Gateway**: `docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300`.
2. **Đăng nhập & Duyệt sản phẩm**: Mở `http://localhost:8080`, đăng ký tài khoản khách hàng, tìm kiếm sản phẩm và xem chi tiết tồn kho.
3. **Đặt hàng đồng thời & Chống bán vượt tồn**: Chạy kiểm chứng tranh chấp sản phẩm nóng hoặc `python performance/compare_stock_locking.py` — xác nhận tồn kho không bao giờ âm và tổng lượng xuất khớp tuyệt đối với `inventory_movements`.
4. **Retry cùng `Idempotency-Key`**: Gửi lặp yêu cầu `POST /api/cart/checkout` với cùng `Idempotency-Key` (hoặc nhấn đặt hàng khi mạng chập chờn) — hệ thống trả về đúng mã đơn `ORD-*` ban đầu, không tạo đơn thứ hai.
5. **Admin kiểm tra lịch sử tồn kho**: Đăng nhập `/admin` → vào **Quản lý tồn kho** (`/admin/inventory`), lọc loại giao dịch (`SALE`, `ADJUSTMENT_IN`, ...) và chuyển trang lịch sử biến động.
6. **Replica ngừng hoạt động & Strong Consistency**: Dừng SQL thread trên `mysql-replica` (`STOP REPLICA SQL_THREAD;`), thực hiện tạo sản phẩm / đặt hàng mới — khách hàng vẫn đọc thấy ngay đơn vừa tạo (nhờ định tuyến `STRONG` về Primary) và các truy vấn danh mục tự động fail-safe về Primary mà không lỗi gián đoạn.

### 6.2. Demo 2 — Pha 3 (Valet Key, Outbox/Pub-Sub, Leased Jobs, Resilience, Load Balancing & CQRS)
1. **Khởi chạy Full Stack Pha 3**: Dùng lệnh mục `3.4` ở trên (`--scale job-worker=2`).
2. **Upload ảnh trực tiếp bằng Valet Key**: Đăng nhập `/admin/products` → bấm **Quản lý ảnh** → chọn ảnh PNG/JPEG; trình duyệt `PUT` thẳng lên S3 (`:19000`) qua URL ký trước, Backend kiểm tra magic bytes rồi chuyển `VERIFIED`; mở trang sản phẩm khách hàng thấy ảnh hiển thị ngay.
3. **Tạo đơn & Notification Pub/Sub**: Khách hàng đặt đơn mới → dòng `outbox_events` được phát qua RabbitMQ → biểu tượng **Chuông thông báo** (`🔔`) tự động nảy số chưa đọc kèm mã đơn `ORD-*`.
4. **RabbitMQ tạm ngừng rồi phục hồi**: Tạm dừng container `rabbitmq` (`docker pause ...`), đặt thêm đơn hàng (đơn vẫn thành công `201 Created`); bỏ tạm dừng (`docker unpause ...`) → Outbox Publisher tự phát bù toàn bộ thông báo và sự kiện thống kê mà không mất bản ghi nào.
5. **Import CSV, Xuất báo cáo & Phục hồi Background Job**: Vào `/admin/jobs` → tải tệp CSV hoặc chèn mẫu CSV và bấm **Bắt đầu Import (`202 Accepted`)** cùng **Yêu cầu xuất báo cáo**; xem tiến độ worker, tải tệp báo cáo qua Presigned URL và kiểm tra lỗi từng dòng CSV. Nếu một worker bị tắt đột ngột giữa chừng, sweeper thu hồi lease quá hạn và phát lại qua Outbox để worker còn lại hoàn tất mà không chèn trùng sản phẩm.
6. **Provider Failure, Circuit Breaker & Đối soát Thanh toán**: Trên trang chi tiết đơn hàng `/orders/{id}`, thử thanh toán trực tuyến và tạo vận đơn qua Outbound Ambassador + ACL. Khi đối tác gặp sự cố kéo dài, Circuit Breaker chuyển `OPEN` hiển thị băng rôn cảnh báo suy giảm trung thực; khi thanh toán timeout chuyển `UNKNOWN`, hộp hướng dẫn khóa tạo giao dịch mới và cho phép bấm **Đối soát trạng thái thanh toán** an toàn.
7. **CQRS Dashboard & Load Balancing**: Mở `/admin` xem bảng **CQRS Read Model Projection** (`Eventual Consistency`) và bấm **Đối soát / Tái lập Projection**; chuyển sang cấu hình mục `3.5` (`3` API instances) để quan sát cân bằng tải round-robin và đồng bộ xóa cache sản phẩm xuyên các instance.

---

## 7. Giới hạn Kiến trúc & Phạm vi Kiểm chứng Trung thực

1. **Read Scalability vs High Availability**: Cụm MySQL Primary–Replica dùng nhân bản GTID bất đồng bộ để phân tải đọc và fail-safe truy vấn đọc về Primary khi Replica lỗi/trễ. Hệ thống **chưa** triển khai tự động bầu chọn Primary mới (automatic write failover); khi Primary dừng, các giao dịch ghi sẽ từ chối an toàn (fail-closed), không ghi sang Replica (`super_read_only=ON`).
2. **Đa container trên một máy chủ vs Đa máy chủ vật lý**: Topology mở rộng ngang 3 API instances (`compose.scale.yaml`) chứng minh tính phi trạng thái, quản lý ngân sách kết nối DB và đồng bộ cache qua broker, nhưng được đo trên một máy chủ Docker duy nhất; mẫu đa vùng địa lý **Geode** chỉ dừng ở mức thiết kế kiến trúc (`DESIGN ONLY`).
3. **Xác thực tệp ảnh & Nhà cung cấp giả lập**: Kiểm tra magic bytes xác thực chữ ký định dạng tệp nhưng không thay thế pipeline giải mã/tái mã hóa ảnh chống polyglot chuyên sâu trong môi trường thương mại thực tế. Cổng thanh toán/vận chuyển/email là dịch vụ giả lập (`provider-simulator`, hỗ trợ lưu trạng thái idempotency qua `SIMULATOR_STATE_FILE`); giao nhận email tuân theo ngữ nghĩa *at-least-once* kèm khóa `NOTIF-EMAIL-{eventId}`.
4. **Trạng thái CI & Kaggle CPU**:
   - **GitHub Actions CI (`7/7 PASS_CI` trên commit đóng băng mã nguồn `3195d49d819aecfe6e57582644181daa1324afcc`)**: Core CI (`5/5 PASS` tại run `49104032125`) và Release Integration (`2/2 PASS` tại run `49104032111` — `163` Surefire + `90` Failsafe = `253` Java tests, `11/11` mandatory IT suites `0` skipped, `4/4` Playwright E2E). Các commit cập nhật tài liệu bàn giao & công cụ demo tiếp theo được kiểm chứng cục bộ (`PASS_LOCAL`) và sẽ ghi nhận Run ID mới ngay khi `git push` lên GitHub.
   - **Kaggle CPU (`K01`–`K10`)**: Bộ runner đối chứng Before/After ([`performance/kaggle_run.py`](performance/kaggle_run.py), [`performance/kaggle_load_test.ipynb`](performance/kaggle_load_test.ipynb)) đã sẵn sàng (`KAGGLE_RUNNER_READY` / `KAGGLE_NOT_VERIFIED`), được bàn giao cho **Thành viên 2 (Performance & Evaluation Engineer)** thực thi trực tiếp trên phiên Kaggle CPU theo hướng dẫn [`docs/handover/04_HUONG_DAN_DO_LUONG.md`](docs/handover/04_HUONG_DAN_DO_LUONG.md).
