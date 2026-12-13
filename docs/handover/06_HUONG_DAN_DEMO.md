# 06 — Runbook Vận Hành Chi Tiết 7 Kịch Bản Demo Bảo Vệ Đồ Án

Tài liệu này cung cấp hướng dẫn từng bước (copy-paste chạy được ngay) cho **7 kịch bản Demo kiến trúc thực tế** trên môi trường Docker thật — **không dùng mock giả lập**.

## Phân Loại Ưu Tiên Theo Thời Lượng Bảo Vệ

- **`DEMO_BAT_BUOC` (Ưu tiên cao nhất — chạy vừa trong 4–5 phút trên cùng 1 stack Full Pha 3 `D08`)**:
  - **Demo 1**: Chống Oversell (40 khách tranh 10 tồn kho) & Chống tạo đơn trùng (`Idempotency-Key`).
  - **Demo 3**: Tải ảnh trực tiếp lên S3 bằng **Valet Key** (chứng minh trên DevTools Network).
  - **Demo 4**: **Pub/Sub Chuông thông báo `🔔`** & **Transactional Outbox** chịu lỗi khi tạm dừng RabbitMQ.
  - **Demo 5**: **Background Job Import CSV 60 dòng** qua 2 Competing Workers + xem lỗi dòng & tải báo cáo S3.
- **`DEMO_BO_SUNG` (Chạy tiếp ngay trên cùng stack `D08` nếu hội đồng cho thêm 2–3 phút hoặc hỏi về Resilience/CQRS)**:
  - **Demo 6**: **Circuit Breaker `OPEN`** & Đối soát an toàn **Payment `UNKNOWN`** qua Ambassador + ACL.
- **`DEMO_DU_PHONG` (Chạy trên topology chuyên biệt `D07` / `D09` khi hội đồng yêu cầu xem trực tiếp hoặc chiếu video `.mp4` đã quay sẵn)**:
  - **Demo 2**: Cụm **MySQL Primary–Replica GTID**, dừng SQL thread trên Replica & Fail-safe về Primary.
  - **Demo 7**: **Load Balancing 3 Stateless API Instances**, xóa cache liên instance & **CQRS Read Model Rebuild**.

---

## Bước Khởi Tạo Dữ Liệu Demo Chuẩn (Dùng Chung Trước Khi Demo)

Sau khi đã tạo `.env` một lần bằng `python scripts/init_local_env.py` và khởi động stack Docker ở `http://127.0.0.1:8080`, nạp bộ dữ liệu demo chuẩn (`1` Admin, `3` Customers, `25` sản phẩm thuộc `5` danh mục gồm `3` SP tồn kho thấp + `1` SP Flash Sale tồn kho `10`, cùng `10` đơn hàng mẫu) bằng lệnh idempotent:

```powershell
python scripts/prepare_demo_dataset.py seed --gateway-url http://127.0.0.1:8080
```
- Email/mật khẩu Admin nằm trong `.env` (`BOOTSTRAP_ADMIN_EMAIL` / `BOOTSTRAP_ADMIN_PASSWORD`).
- Email/mật khẩu 3 khách hàng demo (`demo.customer1@store.local` .. `demo.customer3@store.local`) được sinh tự động vào tệp cục bộ `.env.demo.local` (đã bị `.gitignore`, không bao giờ lộ lên Git).

---

## DEMO 1 — Chống Bán Vượt Tồn Kho (`Oversell`) & `Idempotency-Key` (`DEMO_BAT_BUOC`)

- **Tên demo**: 40 khách hàng đồng thời tranh mua 10 sản phẩm Flash Sale cuối cùng & phát lại `Idempotency-Key`.
- **Mục tiêu**: Chứng minh hệ thống chặn tuyệt đối oversell dưới tranh chấp đồng thời cao và không tạo đơn thứ hai khi request đặt hàng bị gửi lặp.
- **Pattern**: `Pessimistic Locking (Sorted IDs)`, `CustomerCommandLock`, `Idempotent Receiver (SHA-256 Fingerprint)`, `ACID Transaction`.
- **Deployment profile**: Bất kỳ profile nào đang chạy (`compose.yaml` cơ bản hoặc **Full Stack Pha 3 `D08`**).
- **Điều kiện ban đầu & Dữ liệu**: Đã chạy `prepare_demo_dataset.py seed`; sản phẩm `DEMO-HOT-010` (*Flash Sale Keychron Custom Edition*) có `stockQuantity = 10`.
- **Lệnh thực hiện**:
  ```powershell
  python scripts/prepare_demo_dataset.py demo-oversell --gateway-url http://127.0.0.1:8080 --buyers 40 --hot-stock 10
  ```
- **Thao tác UI kết hợp**:
  1. Mở trang `/admin/products` và `/admin/inventory`, lọc sản phẩm `DEMO-HOT-010` để cho giảng viên thấy tồn kho trước khi chạy là `10`, sau khi 40 khách bấm mua đồng thời giảm đúng về `0` (không bao giờ âm).
  2. Xem bảng lịch sử biến động kho trên `/admin/inventory` (lọc loại `SALE`): xuất hiện đúng `10` dòng xuất kho mỗi dòng `-1`, khớp tuyệt đối từ `10 → 0`.
- **Kết quả kỳ vọng & Cách xác minh**: JSON in ra trên terminal đạt `"passed": true`:
  - `"orders_succeeded_201": 10`, `"distinct_order_codes": 10`
  - `"out_of_stock_rejected_409": 30`, `"unexpected_errors": 0`, `"final_stock_quantity": 0`
  - `"idempotency_replay_5x_same_order_code": true` (gửi lặp 5 lần đồng thời cùng `Idempotency-Key` trả về y hệt 1 mã `ORD-*`).
- **Cách giải thích cho giảng viên**: `OrderCommandService` khóa dòng khách hàng (`CustomerCommandLock`) để kiểm tra bảng `order_idempotency`, sau đó `OrderService` khóa `SELECT ... FOR UPDATE` trên bảng `products` theo thứ tự `productId` tăng dần; 10 giao dịch đầu trừ kho về `0`, 30 giao dịch sau đọc thấy `0` trả `409` sạch sẽ mà không gây deadlock.
- **Cách khôi phục để chạy lại ngay**:
  ```powershell
  python scripts/prepare_demo_dataset.py reset-hot --gateway-url http://127.0.0.1:8080 --hot-stock 10
  ```
- **Phương án dự phòng**: Mở video `demo1_oversell_idempotency.mp4` + bảng 54 lượt MySQL trong [`../phase3/release-acceptance.md`](../phase3/release-acceptance.md).

---

## DEMO 2 — Cụm MySQL Primary–Replica GTID & Fail-Safe Về Primary (`DEMO_DU_PHONG`)

- **Tên demo**: Phân tải đọc Primary–Replica, giám sát Telemetry Sidecar và tự động chuyển hướng khi Replica ngừng đồng bộ.
- **Mục tiêu**: Chứng minh tách đọc/ghi theo mức nhất quán (`STRONG` vs `EVENTUAL`) và khả năng chịu lỗi Replica mà không gián đoạn người dùng, đồng thời nêu rõ không giả nhận auto-write failover.
- **Pattern**: `Primary–Replica GTID Replication`, `Read/Write Consistency Routing`, `Health Monitoring`, `Observability Sidecar`.
- **Deployment profile**: `D07` (`compose.yaml` + `compose.cluster.yaml`).
- **Điều kiện ban đầu & Dữ liệu**: `.env` đã có `MYSQL_REPLICA_PASSWORD` (sinh bởi `init_local_env.py`).
- **Lệnh thực hiện**:
  ```powershell
  # 1. Khởi động cụm Primary–Replica + Sidecar
  docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300

  # 2. Xem bản ghi JSONL thực tế do Sidecar thu thập từ namespace mạng của API
  docker compose -f compose.yaml -f compose.cluster.yaml logs --tail=5 telemetry-sidecar

  # 3. Mô phỏng sự cố Replica bị dừng SQL Thread (lag tăng / ngừng áp dụng binlog)
  $rootPw = (Select-String -Path .env -Pattern "^MYSQL_ROOT_PASSWORD=(.*)$").Matches.Groups[1].Value.Trim()
  docker compose -f compose.yaml -f compose.cluster.yaml exec -e MYSQL_PWD=$rootPw mysql-replica mysql -uroot -e "STOP REPLICA SQL_THREAD;"
  ```
- **Thao tác UI & Kiểm chứng**:
  1. Trong lúc Replica đang dừng SQL thread, dùng Admin tạo 1 sản phẩm mới hoặc Customer đặt 1 đơn hàng mới trên `http://127.0.0.1:8080`.
  2. Khách hàng mở ngay trang **Đơn hàng của tôi** → thấy ngay đơn vừa đặt (nhờ định tuyến `STRONG` luôn đọc Primary).
  3. Mở trang **Danh sách sản phẩm** (`EVENTUAL`) → vẫn tải thành công `HTTP 200`, vì `ReplicaHealthMonitor` phát hiện `Replica_SQL_Running = No` nên tự động fail-safe toàn bộ truy vấn đọc về Primary!
- **Cách khôi phục**:
  ```powershell
  docker compose -f compose.yaml -f compose.cluster.yaml exec -e MYSQL_PWD=$rootPw mysql-replica mysql -uroot -e "START REPLICA SQL_THREAD;"
  ```
- **Cách giải thích cho giảng viên**: Nhấn mạnh `mysql-replica` bật cứng `super_read_only=ON`; cụm này giải quyết **Read Scalability & Read Fail-safe**, còn khi Primary dừng thì giao dịch ghi sẽ từ chối an toàn (fail-closed) chứ không ghi bừa sang Replica.
- **Phương án dự phòng**: Chạy kiểm chứng tự động `python scripts/verify_gateway_and_cluster.py --mode cluster --project-name single-store-team --gateway-url http://127.0.0.1:8080` hoặc chiếu video `demo2_7_replica_cqrs.mp4`.

---

## DEMO 3 — Tải Ảnh Sản Phẩm Trực Tiếp Lên S3 Bằng Valet Key (`DEMO_BAT_BUOC`)

- **Tên demo**: Cấp Presigned URL ngắn hạn, trình duyệt `PUT` thẳng ảnh lên S3 Object Storage và xác minh Magic Bytes.
- **Mục tiêu**: Chứng minh luồng file nhị phân hoàn toàn không đi qua container Nginx Gatekeeper hay Spring Boot API (`-92.9%` lưu lượng mạng qua API).
- **Pattern**: `Valet Key`, `Gatekeeper`.
- **Deployment profile**: **Full Stack Pha 3 `D08`** (`compose.yaml` + `compose.storage.yaml` + `compose.async.yaml` + `compose.workers.yaml` + `compose.integration.yaml`).
- **Lệnh khởi động Full Stack Pha 3 (dùng xuyên suốt cho Demo 3, 4, 5, 6)**:
  ```powershell
  docker compose `
    -f compose.yaml `
    -f compose.storage.yaml `
    -f compose.async.yaml `
    -f compose.workers.yaml `
    -f compose.integration.yaml `
    up --build -d --scale job-worker=2 --wait --wait-timeout 300
  python scripts/prepare_demo_dataset.py seed --gateway-url http://127.0.0.1:8080
  ```
- **Thao tác UI & Kiểm chứng trên DevTools Network**:
  1. Đăng nhập Admin tại `http://127.0.0.1:8080/login` → vào **Quản trị → Sản phẩm (`/admin/products`)**.
  2. Bấm `F12` mở tab **Network** của trình duyệt (clear log).
  3. Bấm nút **Quản lý ảnh** ở dòng sản phẩm đầu tiên → chọn 1 ảnh `.png` hoặc `.jpg` (dưới 5 MB) và bấm tải lên.
  4. Chỉ trực tiếp 3 dòng request xuất hiện trong tab **Network** cho giảng viên xem:
     - Request 1: `POST http://127.0.0.1:8080/api/admin/products/{id}/images/upload-intents` (~`150 B` JSON).
     - Request 2: `PUT http://127.0.0.1:19000/store-staging/products/...` (toàn bộ dung lượng ảnh đi **thẳng tới cổng S3 `:19000`** kèm chữ ký `X-Amz-Signature`, **không chạm `:8080`**!).
     - Request 3: `POST http://127.0.0.1:8080/api/admin/products/{id}/images/{imageId}/complete` (Backend kiểm tra kích thước thật & 32-byte magic header PNG/JPEG/WEBP, chép sang bucket `store-media` rồi xóa bản tạm).
  5. Sang cửa sổ khách hàng mở trang chi tiết sản phẩm đó → ảnh hiển thị sắc nét qua Presigned `GET` URL.
- **Cách khôi phục**: Không cần reset; có thể xóa hoặc đổi ảnh chính ngay trong modal Quản lý ảnh.
- **Phương án dự phòng**: Mở video `demo3_5_valet_key_csv_jobs.mp4` kèm bảng số liệu `BM-P3-01` (`25.37 MiB` giảm còn `1.81 MiB`).

---

## DEMO 4 — RabbitMQ Pub/Sub & Transactional Outbox Khi Broker Tạm Ngừng (`DEMO_BAT_BUOC`)

- **Tên demo**: Thông báo đơn hàng bất đồng bộ và bảo toàn sự kiện qua `outbox_events` khi RabbitMQ bị tạm dừng.
- **Mục tiêu**: Chứng minh giao dịch đặt hàng không bị khóa hay thất bại khi message broker gặp sự cố, và sự kiện được phát bù đầy đủ khi broker sống lại.
- **Pattern**: `Transactional Outbox`, `Publisher–Subscriber`, `Idempotent Consumer`.
- **Deployment profile**: Đang chạy sẵn trên **Full Stack Pha 3 `D08`**.
- **Lệnh & Thao tác UI**:
  1. **Trạng thái bình thường**: Trên cửa sổ Incognito (đăng nhập `demo.customer1@store.local`), thêm 1 sản phẩm vào giỏ và bấm **Đặt hàng** → nhìn góc trên bên phải, biểu tượng **Chuông thông báo (`🔔`)** tự động tăng số chưa đọc kèm thông báo mã đơn `ORD-*`.
  2. **Tiêm lỗi tạm dừng RabbitMQ**:
     ```powershell
     docker compose -f compose.yaml -f compose.storage.yaml -f compose.async.yaml -f compose.workers.yaml -f compose.integration.yaml pause rabbitmq
     ```
  3. **Đặt hàng khi Broker đang chết**: Khách hàng đặt tiếp 1 đơn hàng mới trên UI → Đơn hàng **vẫn thành công ngay lập tức (`201 Created`)**! Mở tab Admin (`/admin`) xem bảng **Giám sát vận hành BFF** (hoặc chuông thông báo khách hàng): sự kiện đang nằm chờ an toàn ở trạng thái `PENDING` trong bảng `outbox_events` của MySQL.
  4. **Khôi phục RabbitMQ**:
     ```powershell
     docker compose -f compose.yaml -f compose.storage.yaml -f compose.async.yaml -f compose.workers.yaml -f compose.integration.yaml unpause rabbitmq
     ```
  5. Sau vài giây, `RabbitMessagingCoordinator` tự quét `outbox_events` và phát bù có `ConfirmedPublisher` → Chuông thông báo `🔔` của khách hàng và bảng **CQRS Read Model** trên `/admin` tự động nhảy đủ số đơn vừa đặt lúc broker ngừng!
- **Cách khôi phục**: Lệnh `unpause rabbitmq` ở bước 4 đã khôi phục hoàn toàn môi trường.
- **Phương án dự phòng**: Video `demo4_6_outbox_resilience.mp4` + bài test `RealRabbitMqPubSubOutboxIT` (`scenarios7To10`).

---

## DEMO 5 — Background Job Import CSV, Competing Workers & Báo Lỗi Từng Dòng (`DEMO_BAT_BUOC`)

- **Tên demo**: Import tệp CSV 60 sản phẩm & CSV có dòng lỗi qua 2 Competing Workers + tải báo cáo S3.
- **Mục tiêu**: Chứng minh điều hòa tải (`202 Accepted`), Claim Check tách tệp CSV sang S3, 2 worker chia tải với khóa thuê bao `claim_token` (`V11`) và pipeline 5 trạm báo lỗi chính xác từng dòng.
- **Pattern**: `Queue-Based Load Leveling`, `Claim Check`, `Competing Consumers (Leased Fencing)`, `Priority Queue`, `Pipes and Filters`.
- **Deployment profile**: Đang chạy sẵn trên **Full Stack Pha 3 `D08`** (`--scale job-worker=2`).
- **Dữ liệu có sẵn**:
  - [`../../scripts/demo/sample_products_import_60.csv`](../../scripts/demo/sample_products_import_60.csv) (`60` dòng hợp lệ 100%).
  - [`../../scripts/demo/sample_products_import_partial_10.csv`](../../scripts/demo/sample_products_import_partial_10.csv) (`8` dòng hợp lệ + `2` dòng cố ý giá âm / tồn kho âm).
- **Thao tác UI**:
  1. Trên cửa sổ Admin, mở **Tác vụ nền (`/admin/jobs`)**.
  2. Chọn tệp `scripts/demo/sample_products_import_60.csv` → bấm **Bắt đầu Import** (nhận `202 Accepted` tức thì, không treo trình duyệt) và bấm thêm 2–3 yêu cầu **Xuất báo cáo doanh thu / tồn kho** để quan sát cả 2 worker (`job-worker-1`, `job-worker-2`) cùng chia nhau xử lý lên `SUCCEEDED`.
  3. Tải tiếp tệp `scripts/demo/sample_products_import_partial_10.csv` → job hoàn tất với `8` thành công, `2` dòng lỗi → bấm xem chi tiết lỗi dòng (hiển thị rõ dòng số 5 giá âm `-150000` và dòng số 8 tồn kho âm `-5`) và bấm **Tải báo cáo kết quả CSV** (Presigned S3 URL).
- **Lệnh kiểm chứng thêm (nếu giảng viên hỏi về worker crash)**:
  ```powershell
  docker compose -f compose.yaml -f compose.storage.yaml -f compose.async.yaml -f compose.workers.yaml -f compose.integration.yaml ps job-worker
  ```
  Giải thích giao thức `V11`: nếu 1 container `job-worker` bị `docker kill` giữa chừng khi đang `RUNNING`, sau khi `lease_expires_at` (30s) hết hạn, sweeper của API thu hồi job về `QUEUED` + ghi `outbox_events` để worker còn lại chạy tiếp mà `findExistingSkus` + `Savepoint` đảm bảo `0` sản phẩm/bút toán kho bị chèn trùng.
- **Phương án dự phòng**: Video `demo3_5_valet_key_csv_jobs.mp4` + số liệu `BM-P3-06` (`26.5x`, `-98.4%` SQL) và `BM-RELEASE-POSTFIX-F12`.

---

## DEMO 6 — Resilience4j Circuit Breaker & Đối Soát Thanh Toán `UNKNOWN` (`DEMO_BO_SUNG`)

- **Tên demo**: Tiêm lỗi vào đối tác giả lập để quan sát Circuit Breaker `OPEN`, cô lập lỗi và đối soát an toàn giao dịch thanh toán `UNKNOWN`.
- **Mục tiêu**: Chứng minh lỗi/độ trễ của cổng thanh toán hoặc hãng vận chuyển không làm sập cửa hàng và không bao giờ gây thu tiền hai lần.
- **Pattern**: `Anti-Corruption Layer`, `Ambassador`, `Retry`, `Circuit Breaker`, `Bulkhead`.
- **Deployment profile**: **Full Stack Pha 3 `D08`** (khi demo tiêm lỗi, bật `SIMULATOR_FAULT_CONTROL_ENABLED=true` trong `.env` trước khi `up -d`).
- **Lệnh & Thao tác UI**:
  1. **Trạng thái khỏe mạnh**: Khách hàng mở chi tiết 1 đơn hàng `/orders/{id}` → bấm **Thanh toán thử nghiệm** (`CONFIRMED`) và **Tạo vận đơn** (nhận mã vận đơn & phí VC qua `ambassador:8095`).
  2. **Tiêm lỗi hãng vận chuyển / timeout thanh toán trên `provider-simulator` (chỉ trong môi trường demo)**:
     ```powershell
     $simToken = (Select-String -Path .env -Pattern "^SIMULATOR_CONTROL_TOKEN=(.*)$").Matches.Groups[1].Value.Trim()
     $simCid = (docker compose -f compose.yaml -f compose.storage.yaml -f compose.async.yaml -f compose.workers.yaml -f compose.integration.yaml ps -q provider-simulator).Trim()
     # Cấu hình shipping trả lỗi 503 liên tiếp để mở Circuit Breaker
     docker exec $simCid python -c "import urllib.request, json; req=urllib.request.Request('http://127.0.0.1:8090/__admin/faults', data=json.dumps({'shipping': {'fail_rate': 1.0, 'status': 503}}).encode(), headers={'Content-Type':'application/json','X-Sim-Control-Token':'$simToken'}, method='POST'); print(urllib.request.urlopen(req).read().decode())"
     ```
  3. Gọi báo giá vận chuyển vài lần trên UI đơn hàng → `shippingProvider` chuyển sang **`OPEN`**, từ chối tức thì `< 5 ms` và giao diện hiện băng rôn cảnh báo suy giảm trung thực, trong khi khách khác duyệt sản phẩm và đặt hàng mới **vẫn nhanh 100%**.
  4. Nếu tiêm độ trễ thanh toán vượt `900 ms` (`{'payment': {'delay_ms': 1400}}`), giao dịch thanh toán chuyển sang trạng thái **`UNKNOWN`**, UI khóa nút thanh toán mới và hiển thị hộp **Đối soát trạng thái thanh toán** — sau khi khôi phục simulator, bấm **Đối soát** sẽ đồng bộ về đúng `CONFIRMED` với đúng `1` lần thu tiền!
- **Cách khôi phục simulator ngay lập tức**:
  ```powershell
  docker exec $simCid python -c "import urllib.request, json; req=urllib.request.Request('http://127.0.0.1:8090/__admin/faults', data=b'{}', headers={'Content-Type':'application/json','X-Sim-Control-Token':'$simToken'}, method='POST'); urllib.request.urlopen(req)"
  ```
- **Phương án dự phòng**: Video `demo4_6_outbox_resilience.mp4` + bảng kết quả `BM-P3-07` & `BM-P3-08`.

---

## DEMO 7 — Mở Rộng Ngang 3 Stateless APIs, Xóa Cache Liên Node & CQRS (`DEMO_DU_PHONG`)

- **Tên demo**: Cân bằng tải Round-Robin qua 3 container API phi trạng thái, đồng bộ xóa cache sản phẩm qua RabbitMQ và đối soát bảng thống kê CQRS.
- **Mục tiêu**: Chứng minh hệ thống scale ngang không cần sticky session, giữ tổng kết nối MySQL trong ngân sách `7 + 7 + 6 = 20` và phục vụ thống kê `O(1)` qua CQRS Read Model.
- **Pattern**: `Load Balancing`, `Cache-Aside (Cross-Instance Invalidation)`, `Observability Sidecar`, `CQRS`.
- **Deployment profile**:
  - Phần **CQRS Dashboard & Atomic Rebuild** trình diễn được **ngay trên Full Stack Pha 3 `D08`**: mở `/admin` → chỉ vào bảng **CQRS Read Model Projection** (nhãn `Eventual Consistency`) và bấm **Đối soát / Tái lập Projection** (`POST /api/admin/dashboard/projections/rebuild`).
  - Phần **3 Stateless API Instances (`D09`)**:
    ```powershell
    $env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
    docker compose -f compose.yaml -f compose.async.yaml -f compose.scale.yaml up --build -d --wait --wait-timeout 300
    docker compose -f compose.yaml -f compose.async.yaml -f compose.scale.yaml ps
    ```
- **Cách xác minh**:
  - Chạy `Demo 1` (`prepare_demo_dataset.py demo-oversell`) xuyên qua bộ cân bằng tải 3 API instances → vẫn đúng `10` đơn thành công, `0` oversell, `0` đơn trùng!
  - Admin sửa giá 1 sản phẩm → sự kiện `ProductUpdated` phát qua `store.events` tới cả 3 queue `store.cache.invalidate.api-1..3.*` giúp mọi lượt `GET /api/products/{id}` kế tiếp trên cả 3 node đều thấy giá mới ngay (~`200 ms`).
- **Cách khôi phục**:
  ```powershell
  docker compose -f compose.yaml -f compose.async.yaml -f compose.scale.yaml down
  Remove-Item Env:GATEKEEPER_CONF_FILE -ErrorAction SilentlyContinue
  ```
- **Phương án dự phòng**: Video `demo2_7_replica_cqrs.mp4` + kết quả `BM-P3-12` (`2.12x` Nhóm B) và `BM-P3-13` (`15.18x` CQRS Dashboard).
