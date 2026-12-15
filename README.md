# Store KTPM — Hệ Thống Thương Mại Điện Tử (Clean Architecture & Distributed Patterns)

> **Đồ án môn học**: Kiến trúc phần mềm · **GVHD**: ThS. Trần Mạnh Cường  
> **Trạng thái**: `CODE_COMPLETE` · **CI**: `7/7 PASS_CI` tại `3195d49d819aecfe6e57582644181daa1324afcc` ([Core CI `49104032125`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125) · [Release `49104032111`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111))  
> **Quy mô**: `77` REST APIs + `4` BFF · `11` Migrations (`V1`–`V11`) · `24` Design Patterns thực thi + `Geode` (`DESIGN_ONLY`)

**Tài liệu nhanh cho buổi chấm bài:**
- **Slide & Lời dẫn bảo vệ**: [`docs/presentation/Store_KTPM_Bao_Ve_Kien_Truc.pdf`](docs/presentation/Store_KTPM_Bao_Ve_Kien_Truc.pdf) · [`PPTX`](docs/presentation/Store_KTPM_Bao_Ve_Kien_Truc.pptx) · [`Lời dẫn 18 slide`](docs/presentation/LOI_DAN_THUYET_TRINH.md) · [`Đối chiếu nguồn số liệu`](docs/presentation/BANG_DOI_CHIEU_NGUON_SO_LIEU.md)
- **Kiến trúc & Sơ đồ (`D01`–`D15`)**: [`docs/phase3/architecture.md`](docs/phase3/architecture.md) · [`docs/diagrams/README.md`](docs/diagrams/README.md) · [`Ma trận 25 Design Patterns`](docs/phase3/pattern-traceability.md)
- **Nghiệm thu & Thực nghiệm**: [`Biên bản Pha 3`](docs/phase3/release-acceptance.md) · [`Biên bản Pha 2 (16 YC)`](docs/phase2/phase2-acceptance.md) · [`Báo cáo Kaggle K01–K10 & 8 Biểu đồ`](performance/results/kaggle_phase2/EVALUATION_SUMMARY.md) · [`Benchmark Pha 3`](docs/phase3/benchmark-results.md) · [`Manifest SHA-256`](docs/phase3/evidence-manifest.json)
- **Bàn giao & Demo**: [`Tổng quan tiến độ`](docs/handover/00_TONG_QUAN_VA_TIEN_DO.md) · [`Hướng dẫn Demo`](docs/handover/06_HUONG_DAN_DEMO.md) · [`Phân công`](docs/handover/01_PHAN_CONG_CONG_VIEC.md)

**Mục lục:** [1. Giới thiệu](#1-giới-thiệu-đề-tài) · [2. Mục tiêu & Yêu cầu](#2-mục-tiêu-và-yêu-cầu) · [3. Chức năng](#3-chức-năng-hệ-thống-77-rest-operations--4-bff) · [4. Vấn đề ban đầu](#4-các-vấn-đề-của-kiến-trúc-ban-đầu) · [5. Tiến hóa 3 pha](#5-quá-trình-cải-tiến-qua-3-pha) · [6. Kiến trúc tổng thể](#6-kiến-trúc-tổng-thể) · [7. Quyết định kiến trúc](#7-các-quyết-định-kiến-trúc-quan-trọng) · [8. Design Patterns](#8-các-design-pattern-đã-áp-dụng) · [9. Công nghệ](#9-công-nghệ-sử-dụng) · [10. Triển khai](#10-hướng-dẫn-triển-khai) · [11. Kiểm thử](#11-kết-quả-kiểm-thử-ci-77) · [12. Đo lường](#12-kết-quả-đo-lường) · [13. Kịch bản Demo](#13-kịch-bản-demo) · [14. Hạn chế & Đánh đổi](#14-hạn-chế-và-chi-phí-đánh-đổi) · [15. Thành viên](#15-thành-viên-và-đóng-góp)

---

## 1. Giới thiệu Đề tài

**Store KTPM** là nền tảng thương mại điện tử một cửa hàng (*Single-Store E-Commerce*) được phát triển và kiểm chứng định lượng qua **3 pha tiến hóa kiến trúc**. Thay vì dừng ở ứng dụng CRUD hoặc tách Microservices quá sớm, đồ án tập trung trả lời 3 bài toán cốt lõi:
- Giữ lõi nghiệp vụ đơn giản, bảo toàn giao dịch ACID trên **Modular Monolith + Clean Architecture** (Java 21 / Spring Boot 3.5).
- Chặn tuyệt đối **bán vượt tồn kho (`0` oversell)**, **đặt đơn trùng** và **thu tiền hai lần** dưới tranh chấp đồng thời.
- Tách tệp nhị phân lớn, tác vụ nền, thống kê dữ liệu lớn và lỗi đối tác ngoài ra khỏi luồng mua hàng bằng các thành phần biên/bất đồng bộ chuyên biệt (**Nginx**, **Next.js BFF**, **MySQL GTID**, **RabbitMQ 4**, **S3**, **Resilience4j**, **Sidecar**).

Xem sơ đồ ngữ cảnh hệ thống (`D01`) tại [`docs/diagrams/01-context-and-evolution.md#d01--system-context`](docs/diagrams/01-context-and-evolution.md#d01--system-context).

---

## 2. Mục tiêu và Yêu cầu

Thứ tự ưu tiên bất biến xuyên suốt đồ án: **`Correctness → Consistency → Security → Reliability → Maintainability → Performance`** *(không đánh đổi tồn kho/tiền tệ để lấy RPS ảo)*.

- **Chức năng**: Phủ trọn vòng đời mua hàng **Customer** (catalog, giỏ hàng nguyên tử, checkout idempotent, thanh toán/vận đơn, hủy đơn hoàn kho, hộp thư thông báo) và vận hành **Admin** (CRUD sản phẩm & ảnh Valet Key, kho phân trang, quản lý đơn, nhập đơn cũ `LEG-*`, Import CSV/Xuất báo cáo nền, CQRS Dashboard, DLQ).
- **Phi chức năng (NFR)** *(đối chiếu đủ 16 yêu cầu gốc Pha 2 tại [`docs/cong_viec_can_lam.md`](docs/cong_viec_can_lam.md) và [`docs/phase2/phase2-acceptance.md`](docs/phase2/phase2-acceptance.md))*:

| Trụ cột NFR | Tiêu chí kiểm chứng bắt buộc |
|---|---|
| **Tính đúng đắn & Giao dịch** | `0` oversell, `0` deadlock, `0` đơn trùng, bảo toàn `100%` sổ cái kho, `1` giao dịch `CONFIRMED` trên `20` request thanh toán song song qua 2 APIs. |
| **Kiến trúc sạch** | Domain thuần Java (`0` framework), `6/6` quy tắc ArchUnit PASS, `77` APIs khớp OpenAPI tự động. |
| **Hiệu năng & Đọc dữ liệu lớn** | Không N+1/filesort (`V4`), Cache warm `> 99%`, CQRS Dashboard tăng **`15.18x`** RPS (`-99.97%` dòng quét). |
| **Bất đồng bộ & Tệp lớn** | Valet Key giảm **`-92.9%`** NetIO API; CSV 10k dòng nhanh **`26.5x`**; `0` mất tin khi broker sập; `0` chạy trùng nhờ `claim_token` (`V11`). |
| **Bảo mật biên & Chịu lỗi** | Một cổng `:8080` chặn `100%` endpoint nội bộ (`403`); CB cắt **`-95.2%`** lỗi; Bulkhead cứu Core **`+67.7%`** RPS; Email **`0`** lỗi `429`. |

---

## 3. Chức năng Hệ thống (`77` REST Operations + `4` BFF)

Hợp đồng API được đồng bộ và kiểm thử tự động bởi `scripts/test_openapi.py` tại [`docs/openapi.json`](docs/openapi.json):

| Nhóm nghiệp vụ | Số lượng | Phạm vi tiêu biểu |
|---|---:|---|
| **Xác thực, Tài khoản & Avatar Valet Key** | `8` | JWT auth, hồ sơ, đổi mật khẩu, presigned upload/xác nhận/xóa avatar trên S3. |
| **Sản phẩm, Thư viện Ảnh & Tồn kho** | `17` | Catalog/tìm kiếm, CRUD, nhiều ảnh S3 Valet Key, lọc tồn thấp, điều chỉnh & phân trang lịch sử kho. |
| **Giỏ hàng, Đặt hàng & Thanh toán / Vận chuyển** | `18` | Giỏ hàng nguyên tử, checkout `Idempotency-Key`, hủy đơn hoàn kho, báo giá ship, thanh toán & đối soát `UNKNOWN`/vận đơn. |
| **Thông báo, Background Jobs, CSV & DLQ** | `19` | Thông báo realtime, nộp job Import CSV / Export (`202`), lỗi từng dòng CSV, hủy job `QUEUED`, quản trị Outbox & redrive DLQ. |
| **Quản trị Đơn, CQRS Dashboard, Legacy & Health** | `15` | Quản lý đơn, nhập `LEG-*`, SQL summary & CQRS rebuild, trạng thái CB/Bulkhead, `/api/health` & `/api/internal/*`. |
| **Next.js BFF Routes (Customer & Admin)** | `4` | `storefront`, `order-detail`, `overview`, `operations-overview` — gom song song có timeout, **không chứa business rules**. |

---

## 4. Các Vấn đề của Kiến trúc Ban đầu

Phiên bản ban đầu (`Baseline A = c9cc47a4...`, `Baseline B = 01c069b1...`) chạy đúng CRUD đơn lẻ nhưng gãy ở **6 điểm** khi chịu tải đồng thời:

![Sơ đồ kiến trúc ban đầu Baseline A/B (D02)](docs/presentation/diagrams/D02_baseline_ab.png)
*(Sơ đồ `D02` — nguồn Mermaid tại [`docs/diagrams/01-context-and-evolution.md#d02--kiến-trúc-ban-đầu-baseline-ab`](docs/diagrams/01-context-and-evolution.md#d02--kiến-trúc-ban-đầu-baseline-ab))*

1. **Oversell & Deadlock**: Trừ tồn kho không khóa hàng theo thứ tự `productId` tăng dần dễ gây âm kho hoặc deadlock InnoDB.
2. **Đặt đơn trùng & Xung đột giỏ**: Retry mạng, bấm lặp hoặc sửa giỏ song song checkout tạo đơn trùng khi thiếu `CustomerCommandLock` và `Idempotency-Key`.
3. **Truy vấn N+1, thiếu Index `V4` & Cache**: Lịch sử đơn gọi N+1 bảng `order_items`; mọi lượt đọc catalog đánh thẳng 1 pool MySQL.
4. **Cộng doanh thu `O(N)` ở Client**: Admin Dashboard lặp nhiều trang đơn `COMPLETED` cộng tiền bằng JS thay vì SQL `DECIMAL(15,2)`.
5. **Nghẽn upload ảnh & CSV**: Đẩy tệp nhị phân/CSV 10k dòng qua API và chèn từng dòng làm cạn băng thông & thread pool mua hàng.
6. **Lộ biên & Phụ thuộc đối tác ngoài**: Browser gọi thẳng `:18080` không có Gatekeeper; gọi đồng bộ Payment/Shipping/Email không có ACL/CB/Bulkhead làm sập dây chuyền hoặc thu tiền 2 lần khi timeout.

---

## 5. Quá trình Cải tiến qua 3 Pha

| Pha / Mốc phiên bản | Commit SHA (40 ký tự) | Lớp vấn đề giải quyết & Thay đổi chính |
|---|---|---|
| **Pha 1 — `Baseline A` & `B`** *(Before)* | `A`: `c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8`<br>`B`: `01c069b13fcbe9352041571d82d69dc78b6e47a6` | Hoàn thiện nghiệp vụ CRUD (`V1`–`V3`), chưa có Index `V4`, Cache, Gatekeeper hay khóa giỏ. `Baseline B` là mốc Before đo Kaggle. |
| **Pha 2 — `Candidate C`** *(Đóng băng)* | `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` | `CustomerCommandLock` + `Idempotency-Key` + `PESSIMISTIC_WRITE` sorted IDs; Index `V4`, khử N+1, SQL Aggregate; Cache-Aside Single-Flight; **Nginx Gatekeeper + BFF**; **MySQL GTID Primary–Replica + Sidecar** (`191/191` Java PASS — [`phase2-acceptance.md`](docs/phase2/phase2-acceptance.md)). |
| **Pha 3 — `Code Freeze` → `Release D`** | `3195d49d819aecfe6e57582644181daa1324afcc` *(CI 7/7)* → `HEAD` | **Valet Key & Claim Check** S3 (`V5`); **Transactional Outbox + RabbitMQ Pub/Sub + Priority/Competing Workers có `claim_token` lease (`V6`, `V7`, `V11`) + CSV 5 trạm**; **ACL + Ambassador + Resilience4j + Throttling + WAF** (`V8`, `V10`); **3 APIs LB + CQRS (`V9`) + Geode (`DESIGN_ONLY`)**. |

Xem đầy đủ chuỗi sơ đồ tiến hóa `D02 → D03 → D04` tại [`docs/diagrams/01-context-and-evolution.md`](docs/diagrams/01-context-and-evolution.md).

---

## 6. Kiến trúc Tổng thể

![Sơ đồ kiến trúc tổng thể sau Pha 3 (D04)](docs/presentation/diagrams/D04_phase3_logical.png)
*(Sơ đồ `D04` — nguồn Mermaid và trọn bộ `D01`–`D15` xem tại [`docs/diagrams/README.md`](docs/diagrams/README.md); đặc tả kiến trúc chi tiết tại [`docs/phase3/architecture.md`](docs/phase3/architecture.md))*

- **Phân tầng Clean Architecture (`vn.edu.sales.*`, cưỡng chế `6/6` luật [`ArchitectureTest.java`](src/test/java/vn/edu/sales/ArchitectureTest.java))**:
  - `domain` *(thuần Java, `0` framework)* ← `application` *(use cases & `port.out.*`)* ← `infrastructure` *(adapters JDBC/S3/RabbitMQ/ACL/Security, `0` chu trình `persistence.*`)* và `api` *(`17` REST Controllers / `77` operations)*; `config` là nơi duy nhất nối dây DI.
- **Mô hình dữ liệu & 11 Flyway Migrations (`V1`–`V11`)**: `V1`–`V4` (lõi đơn/kho/idempotency + composite indexes), `V5` (media Valet Key), `V6` (outbox & dedup), `V7` & `V11` (job leases `claim_token` + heartbeat + row errors), `V8` & `V10` (payments/shipments), `V9` (CQRS projections). *Nâng cấp `V11`: dừng worker cũ trước khi chạy migration từ `api` chính (xem [`docs/phase3/deployment-guide.md`](docs/phase3/deployment-guide.md)).*

![Sơ đồ ER nền tảng](images/ER.png)

---

## 7. Các Quyết định Kiến trúc Quan trọng

1. **Modular Monolith + Clean Architecture thay vì Microservices sớm**: Giữ trừ kho, ghi sổ cái, xóa giỏ, tạo đơn, lưu `order_idempotency` và ghi `outbox_events` nguyên tử trong **1 MySQL TX**; tách riêng tiến trình ở các điểm cần cô lập (Nginx Gatekeeper/Ambassador, Next.js BFF, Competing Workers, Telemetry Sidecar).
2. **Pessimistic Lock (`FOR UPDATE` sorted `productId`) + `CustomerCommandLock` + DB `Idempotency-Key`**: Thực nghiệm 54 lượt MySQL 8.4 chứng minh Optimistic vỡ bão retry (`1,737` conflicts, `135` thất bại ở `high`), Atomic đơn cột không khóa đọc được `stock_before/after` cho sổ cái; Pessimistic đạt `0` oversell, `0` deadlock (xem [`D10`](docs/diagrams/03-runtime-sequences-and-lifecycles.md#d10--checkout-idempotency--pessimistic-locking-sequence)).
3. **Tách chặt `STRONG` (Primary) và `EVENTUAL` (Replica & CQRS)**: Auth/cart/order/payment luôn dùng Primary; đọc catalog sang Replica chỉ khi `ReplicaHealthMonitor` đạt đủ 5 điều kiện (lỗi tự fail-safe về Primary — [`D15`](docs/diagrams/03-runtime-sequences-and-lifecycles.md#d15--readwrite-consistency-routing-strong-vs-eventual)); CQRS (`V9`) chỉ dùng cho Dashboard thống kê kèm nút đối soát rebuild.
4. **Transactional Outbox thống nhất + Leased `claim_token` Fencing (`V11`)**: Xóa dual-write cho cả Domain Events, Email và Job Dispatch qua `ConfirmedPublisher` (`SKIP LOCKED`); worker giữ khóa thuê bao 30s + heartbeat + `WHERE claim_token = ?` chống chạy trùng và sweeper tự phục hồi khi worker sập ([`D11` & `D13`](docs/diagrams/03-runtime-sequences-and-lifecycles.md)).
5. **Tách luồng nhị phân khỏi API/Broker & Không giữ DB TX qua mạng**: Ảnh/CSV đi thẳng S3 bằng Valet Key (`-92.9%` NetIO) và Claim Check (`< 300B` trên RabbitMQ); gọi 4 đối tác ngoài TX qua ACL + Ambassador + Resilience4j; timeout thanh toán chuyển `UNKNOWN` cấm auto-retry và chỉ đối soát bằng `idempotency_key` gốc ([`D12` & `D14`](docs/diagrams/03-runtime-sequences-and-lifecycles.md)).

---

## 8. Các Design Pattern đã Áp dụng

Triển khai thực tế **24 mẫu** + **1 thiết kế đa vùng (`Geode — DESIGN_ONLY`)**. Ma trận truy vết đầy đủ từng class/test xem tại [`docs/phase3/pattern-traceability.md`](docs/phase3/pattern-traceability.md) và [`docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md).

| Nhóm chuyên đề | Design Pattern | Triển khai chính trong repo | Bằng chứng đo / Giới hạn |
|---|---|---|---|
| **Bảo mật biên & Tệp** | **Gatekeeper (+ WAF)**, **Valet Key** | `gatekeeper.conf`, `waf_proxy.py`, `S3SigV4Signer`, `ProductImageService` (`V5`) | WAF chặn `7/7` (`+0.79 ms` P50, `0` FP); Valet Key giảm **`-92.9%`** NetIO API. |
| **Biên & Giao tiếp ngoài** | **Gateway Routing / Aggregation / Offloading**, **BFF**, **Sidecar** | `gatekeeper*.conf`, 4 route `frontend/src/app/bff/*`, `telemetry_collector.py` | BFF phi nghiệp vụ (`7/7` Node tests); Sidecar chỉ tốn `0.02%` CPU / `12.4 MiB` RAM. |
| **Cô lập đối tác** | **Anti-Corruption Layer (ACL)**, **Outbound Ambassador** | `Shipping/Payment/Email/LegacyOrderAclAdapter`, `ambassador.conf.template` | `BM-P3-09`: **`+10.5%`** RPS (keepalive), API giữ `0` provider secret (`+8.6 MiB` RAM). |
| **Chịu lỗi (`Resilience`)** | **Retry**, **Circuit Breaker**, **Bulkhead**, **Health Monitoring**, **Throttling**, **Rate Limiting** | `ProviderResilienceCoordinator` (Resilience4j), `LoadAwareThrottlingFilter`, Email Quota Partitioning | CB giảm **`-95.2%`** lỗi; Bulkhead **`+67.7%`** Core RPS; Email **`100%`** không `429`; Throttling **`-61.7%`** P50. |
| **Bất đồng bộ & Tác vụ** | **Pub/Sub**, **Transactional Outbox**, **Load Leveling**, **Priority Queue**, **Claim Check**, **Competing Consumers**, **Pipes & Filters** | `JdbcOutboxEventStore`, `ConfirmedPublisher`, `RabbitJobWorkerCoordinator` (`V11`), `ProductImportPipeline` (5 trạm + Savepoint) | Checkout **`+29.7%`** RPS; API 202 P95 **`-77.5%`**; 4 workers **`3.00x`**; HIGH **`-60.4%`**; CSV 10k nhanh **`26.5x`** (`-98.4%` SQL). |
| **Hiệu năng & Mở rộng** | **Cache-Aside**, **Primary–Replica GTID**, **Load Balancing**, **CQRS**, **Geode** (`DESIGN_ONLY`) | `InMemoryProductCache`, `ReadWriteRoutingDataSource`, `compose.scale.yaml`, `JdbcSalesProjectionAdapter` (`V9`) | 3 APIs **`2.12x`** RPS (Nhóm B, sync cache `~202 ms`); CQRS **`15.18x`** RPS (`-99.97%` dòng); Geode chỉ thiết kế. |

---

## 9. Công nghệ Sử dụng

| Lớp | Công nghệ & Phiên bản |
|---|---|
| **Backend** | Java 21 LTS, Spring Boot 3.5.0, Spring Security + JJWT 0.12.6, JPA/JDBC, Flyway (`V1`–`V11`), Spring AMQP, Resilience4j 2.2.0, ArchUnit 1.5.0 |
| **Frontend & BFF** | Next.js 16, React 19, TypeScript 5.9, ESLint 9, Playwright 1.55.1 |
| **Dữ liệu, MQ & S3** | MySQL 8.4 (Primary–Replica GTID), H2 (dev/unit test), RabbitMQ 4.0, S3 Object Storage (`pgsty/silo`) |
| **Biên, Proxy & Ops** | Nginx `1.27-alpine` (Gatekeeper/LB/Ambassador), Python 3.12 (Sidecar, WAF, Provider Simulator, scripts & Locust benchmarks), Docker Compose v2, GitHub Actions |

```text
store_ktpm/
├── src/main/java/vn/edu/sales/{domain,application,infrastructure,api,config}/  # Clean Architecture + 17 Controllers
├── src/main/resources/db/migration/V1..V11__*.sql                              # 11 Flyway migrations bất biến
├── frontend/src/{app,components,features,lib}/  (+ tests/, e2e/)               # Next.js 16 UI + 4 BFF + Playwright
├── deploy/{mysql,nginx,sidecar,simulator,waf}/  &  compose*.yaml               # Cấu hình hạ tầng theo profile
├── scripts/  &  performance/                                                   # Công cụ .env/demo, test & benchmark
└── docs/{openapi.json,diagrams,phase2,phase3,handover,phan-cong,presentation}/ # Toàn bộ tài liệu & slide bảo vệ
```

---

## 10. Hướng dẫn Triển khai

Chi tiết cài đặt & xử lý lỗi thường gặp xem tại [`docs/phase3/deployment-guide.md`](docs/phase3/deployment-guide.md) và [`docs/handover/07_HUONG_DAN_TRIEN_KHAI.md`](docs/handover/07_HUONG_DAN_TRIEN_KHAI.md).

```powershell
# 1. Tạo tệp .env cục bộ với mật khẩu ngẫu nhiên chuẩn (không ghi đè nếu đã có, không commit lên Git)
python scripts/init_local_env.py

# 2. Chạy chuẩn 1 DB qua Nginx Gatekeeper (truy cập http://localhost:8080 & /admin)
docker compose -f compose.yaml up --build -d --wait --wait-timeout 300

# 3. Nạp bộ dữ liệu mẫu (1 Admin trong .env, 3 Khách hàng, 25 SP / 5 danh mục, 10 đơn hàng)
python scripts/prepare_demo_dataset.py seed --gateway-url http://localhost:8080
```

**Các profile kiến trúc bổ sung (khi Demo hoặc đo lường):**
```powershell
# Cụm MySQL Primary–Replica GTID + Telemetry Sidecar (D07)
docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300

# Full Stack Pha 3 (D08 — Khuyến nghị Demo bảo vệ: S3 + RabbitMQ + 2 Workers + Ambassador + Simulator; thêm -f compose.waf.yaml nếu bật WAF)
docker compose -f compose.yaml -f compose.storage.yaml -f compose.async.yaml -f compose.workers.yaml -f compose.integration.yaml up --build -d --scale job-worker=2 --wait --wait-timeout 300

# Mở rộng ngang 3 API Instances + Per-Instance Sidecars (D09)
$env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
docker compose -f compose.yaml -f compose.async.yaml -f compose.scale.yaml up --build -d --wait --wait-timeout 300
```
*Phát triển nhanh không cần Docker (H2 `:18080` + Next.js `:3000`):* chạy `.\mvnw.cmd spring-boot:run` ở Terminal 1 và `cd frontend; Copy-Item .env.example .env.local; npm ci; npm run dev` ở Terminal 2.

---

## 11. Kết quả Kiểm thử (`CI 7/7`)

Đạt **`7/7 PASS_CI`** trên commit code-freeze `3195d49d819aecfe6e57582644181daa1324afcc` ([Core CI `49104032125`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125) `5/5` + [Release Integration `49104032111`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111) `2/2`, `0` skipped). Chi tiết tiêm lỗi xem tại [`docs/phase3/integration-and-failure-tests.md`](docs/phase3/integration-and-failure-tests.md).

| Bộ kiểm thử *(không cộng trùng)* | Số test | Lỗi / Skip | Phạm vi chính |
|---|---:|---:|---|
| **Java Surefire Unit & ArchUnit** | **`163`** | `0 / 0` | `6/6` ArchUnit, Domain, Cache, SigV4, CSV Pipeline, ACL. |
| **Java Failsafe Integration (`*IT`)** | **`90`** | `0 / 0` | `11/11` mandatory IT suites trên MySQL 8.4, RabbitMQ 4, Silo S3 & Simulator thật. |
| **Python Infra, OpenAPI & Perf** | **`79`** | `0 / 0` | `65` scripts (`77` APIs OpenAPI, WAF, GTID, links, demo tools) + `14` perf/Kaggle runners. |
| **Frontend Node + 2-Inst Payment** | **`7` + `1`** | `0 / 0` | `4` BFFs, `Idempotency-Key`; `20` thanh toán đồng thời qua 2 APIs → `1` `CONFIRMED`. |
| **Playwright E2E qua Nginx** | **`4`** | `0 / 0` | `store.spec.ts` + `phase3-advanced.spec.ts` (IDOR, 3 viewports, Valet Key, Outbox, CB, CQRS). |

```powershell
# Lệnh chạy nhanh kiểm thử cốt lõi & kiểm tra liên kết tài liệu
.\mvnw.cmd -B --no-transfer-progress verify
python -m unittest scripts.test_docs_and_evidence_links
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest discover -s performance -p "test_*.py"
# Nghiệm thu toàn hạ tầng thật: .\scripts\verify_release_dependencies.ps1 -Offline ; .\scripts\verify_release_gateway.ps1 -LocalImages
```

---

## 12. Kết quả Đo lường

Mọi thí nghiệm đều có warm-up, lặp tối thiểu `3` lần lấy trung vị, kiểm tra bảo toàn 7 bảng MySQL và truy vết SHA-256 tại [`docs/phase3/evidence-manifest.json`](docs/phase3/evidence-manifest.json). Chi tiết đầy đủ xem tại [`docs/phase3/benchmark-results.md`](docs/phase3/benchmark-results.md).

### 12.1. Đối chứng Pha 2 trên Kaggle CPU (`K01`–`K10`: `Baseline B` vs `Candidate C`)
- **Trạng thái**: **`OFFICIAL_KAGGLE_PHASE2_AB` (`66/66` lượt `all_invariants_passed = True`, `0%` lỗi hệ thống)** — đo trên Kaggle CPU VM (`4` vCPUs, `31.35 GiB` RAM, MySQL `8.0.46`, JDK `21`, `Pool=20`, `2.000` SP, `30` users, `30s` warm-up + `3×60s`, commit `244c0e1f`). Nguồn: [`AB_COMPARISON_REPORT.md`](performance/results/kaggle_phase2/AB_COMPARISON_REPORT.md), [`EVALUATION_SUMMARY.md`](performance/results/kaggle_phase2/EVALUATION_SUMMARY.md), [`ab_comparison_raw.json`](performance/results/kaggle_phase2/ab_comparison_raw.json) (`SHA-256 LF: 2e264b6...`) và trọn bộ **8 biểu đồ** tại `performance/results/kaggle_phase2/charts/`.

| Kịch bản | Mô tả | Before RPS / P95 (`01c069b1`) | After RPS / P95 (`f0ee1065`) | Thay đổi chính & Bất biến |
|---|---|---:|---:|---|
| **`K01`** | Catalog (page 0) | `221.25` / `8.0 ms` | **`226.97` / `4.0 ms`** | **P95 `-50.0%`**, JVM CPU `6.37% → 2.98%`, Cache Hit **`99.99%`** (`PASS`). |
| **`K02`** | Tìm kiếm sản phẩm | `212.03` / `22.0 ms` | **`227.07` / `4.0 ms`** | RPS **`+7.1%`**, **P95 `-81.8%`**, **P99 `-83.3%`** (`30 → 5 ms`), Cache **`99.93%`**. |
| **`K03`** | Chi tiết sản phẩm | `224.38` / `5.0 ms` | **`227.22` / `4.0 ms`** | P95 `-20.0%`, JVM CPU `5.38% → 2.67%`, Cache Hit **`99.93%`**. |
| **`K04`** | Phân trang sâu (page 50) | `218.80` / `11.0 ms` | `218.82` / `11.0 ms` | Giữ nguyên trung thực (vẫn dùng `LIMIT/OFFSET` để giữ contract nhảy trang). |
| **`K05`** | Lịch sử đơn hàng | `220.77` / `9.0 ms` | **`223.62` / `6.0 ms`** | **P95 `-33.3%`**, JVM CPU `12.77% → 7.51%` nhờ khử N+1 + Index `V4`. |
| **`K06`** | Checkout đồng thời | `186.42` / `44.0 ms` | `187.53` / `42.0 ms` | `0` oversell, `0` lỗi hệ thống (`PASS`). |
| **`K07`** | Hotspot (`stock=50`) | `219.83` (`0.83` Biz/s) / `9.0 ms` | `219.55` (`0.83` Biz/s) / `10.0 ms` | Tách rõ `201` (`50` đơn/60s = `0.83/s`) với `409` hết hàng hợp lệ, `0` âm kho. |
| **`K08`** | Idempotency replay | `220.33` / `9.0 ms` | `220.90` / `9.0 ms` | `0` đơn trùng, `0` trừ kho lần 2 (`PASS`). |
| **`K09`** | Hỗn hợp Đọc/Ghi (80/20) | `214.05` / `29.0 ms` | **`221.28` / `17.0 ms`** | RPS **`+3.4%`**, **P95 `-41.4%`**, JVM CPU `13.94% → 6.08%`, Cache `77.15%`. |
| **`K10_COLD`→`WARM`** | Cold vs Warm Cache | `221.58`→`221.88` / `8.0 ms` | `222.47`→**`227.03` / `7.0→4.0 ms`** | Warm cache giảm P95 `7 → 4 ms`, JVM CPU `8.16% → 2.98%`, Hit **`99.92%`**. |

![Độ trễ P95 & P99 Before vs After trên Kaggle CPU (K01–K10)](performance/results/kaggle_phase2/charts/02_kaggle_latency_p95_p99.png)
*(Đánh đổi đo được trên Kaggle: Cache-Aside tăng Peak RAM JVM thêm `~90–120 MiB` — ví dụ `775 → 864 MiB` ở `K01` — đổi lại giảm `>50%` CPU đọc và cắt mạnh P95/P99 tới `-83.3%`.)*

### 12.2. So sánh 3 Chiến lược Khóa Tồn kho trên MySQL 8.4 (`54` lượt — [`locking-db17a42.json`](performance/results/release/locking-db17a42.json))

| Kịch bản | Pessimistic (`FOR UPDATE` sorted) | Atomic SQL | Optimistic (`@Version`) |
|---|---:|---:|---:|
| **`low` / `medium`** | `1,129.9` / `952.6 ops/s` (`P95 9.6 / 14.1 ms`) | `1,292.5` / `1,031.1 ops/s` | `961.3` / `790.5 ops/s` (`238` conflicts) |
| **`high` (1 SKU nóng)** | **`230.7 ops/s`** (`P95 42.8 ms`, **`0` lỗi**) | `252.5 ops/s` *(thiếu sổ cái)* | `155.3 ops/s` (**`1,737` conflicts, `135` hủy**) |
| **`multi` (nhiều SKU)** | **`283.7 ops/s`** (`P95 63.4 ms`, **`0` deadlock**) | `300.8 ops/s` *(thiếu sổ cái)* | `209.8 ops/s` (`P95 113.5 ms`, **`1,214` conflicts**) |

*Kết luận*: Chọn **Pessimistic Lock (sorted IDs)** vì `0` oversell, `0` deadlock, không vỡ retry và khóa đọc chính xác `stock_before`/`stock_after` ghi sổ cái `inventory_movements`.

### 12.3. Mô hình Kiến trúc Pha 2 (`ARCH-0`–`ARCH-5`, Docker MySQL 8.4, `Pool = 20`)
- **`ARCH-4/5`** ([`ARCH_COMPARISON.md`](performance/results/arch_models/ARCH_COMPARISON.md) & [`ARCH_SUSTAINED_FULL.md`](performance/results/arch_models/ARCH_SUSTAINED_FULL.md)): Bật cụm GTID chuyển `100%` truy vấn `W2 Deep-Page` sang Replica. Ở tải bền bỉ **180 giây (`ARCH-5`)**: Catalog **`1,128.74 RPS`**, Deep-Page **`1,116.35 RPS`** (`0` Primary / **`134,012`** Replica SQL), Admin BFF **`404.22 ops/s`**, Mixed 85/15 **`1,005.37 RPS`** (`8,622` đơn, `0` oversell/duplicate); Simultaneous Peak RAM `1,760.89 MiB`, Sidecar chỉ `0.02%` CPU / `12.37 MiB`.

### 12.4. Tổng hợp 14 Bài đo Pha 3 (`BM-P3-01`–`14`) & Hậu kỳ Hardening (`F12`)

| Mã | Pattern | Trước (A) → Sau (B) | Tác động & Đánh đổi chính |
|---|---|---|---|
| **BM-P3-01** | Valet Key S3 | `25.37` → **`1.81 MiB`** API NetIO | **`-92.9%`** băng thông API; file nhỏ 256 KB thêm 1 round-trip (`53.7` vs `76.6 up/s`). |
| **BM-P3-02** | Outbox + Pub/Sub | `73.67` → **`95.56 RPS`** Checkout | **`+29.7%`** RPS, `0` mất tin; trễ hội tụ thông báo `~520 ms`. |
| **BM-P3-03** | Load Leveling (`202`) | `184.39` → **`41.45 ms`** API P95 | **`-77.5%`** P95; chuyển từ trả ngay sang polling/thông báo. |
| **BM-P3-04** | Competing Workers | `1` → `4` workers: `6.54` → **`19.60 jobs/s`** | Mở rộng **`3.00x`** (`2` workers = `2.00x`), trần MySQL `<= 24` threads. |
| **BM-P3-05** | Priority Queue | `HIGH P50`: `1,686` → **`667.5 ms`** | Giảm **`-60.4%`** chờ việc khẩn, **`0%` starvation** cho việc `LOW`. |
| **BM-P3-06** | Claim Check + CSV 5 trạm | `85.39 s` / `93,310` SQL → **`3.22 s` / `1,515` SQL** | Nhanh **`26.5x`**, giảm **`-98.4%`** SQL, message broker `< 300 B`. |
| **BM-P3-07** | Retry + CB + Bulkhead | `R1` `84` gọi → **`R3` `4` gọi** (`P50 3.65 ms`) | Giảm **`-95.2%`** gọi lỗi; chứng minh Retry đơn khuếch đại lỗi `3x`. |
| **BM-P3-08** | Semaphore Bulkhead | Core `89.36` → **`149.82 RPS`** | Tăng **`+67.7%`** Core RPS, chặn sớm `72` request vận chuyển chậm (`503`). |
| **BM-P3-09** | Outbound Ambassador | `123.11` → **`135.98 RPS`** (`+10.5%`) | API giữ `0` provider secret, keepalive giảm trễ (`+8.6 MiB` RAM). |
| **BM-P3-10** | Smooth Email Limiter | `20/48` (`28` lỗi `429`) → **`48/48` (`0` lỗi `429`)** | **`100%`** email thành công dưới trần `20 req/s` (`18 req/s` chia vi mô). |
| **BM-P3-11** | Hysteresis Throttling | Core `P50`: `43.45` → **`16.63 ms`** | Giảm **`-61.7%`** P50, cắt nhanh `403` request phụ (`503`), `4` lần chuyển trạng thái. |
| **BM-P3-12** | Stateless LB (`3` APIs) | Nhóm A (cố định 3 CPU): `112.4 → 76.9`<br>Nhóm B (+1.5 CPU/node): `50.7` → **`107.6 RPS`** | Nhóm B scale **`2.12x`** (`-81.7%` P50, sync cache `~202 ms`); Nhóm A chia chung CPU nên tụt do context-switch. |
| **BM-P3-13** | CQRS (`15.001` đơn) | `46.35` → **`703.82 RPS`** (`90,057 → 30` dòng) | **`15.18x`** RPS, **`-99.97%`** dòng quét, khớp `100%` doanh thu, rebuild `545 ms`. |
| **BM-P3-14** | Layer-7 OWASP WAF | `P50`: `15.41` → **`16.20 ms`** (`+0.79 ms`) | Chặn **`7/7` (`100%`)** tấn công, **`0/450`** false positive tiếng Việt. |

- **Hậu kỳ `BM-RELEASE-POSTFIX-F12`** ([`POSTFIX_REGRESSION_REPORT.md`](performance/results/release/POSTFIX_REGRESSION_REPORT.md), sau khi hoàn tất `V11` lease & Outbox): Catalog **`735.15 RPS`**, Checkout **`165.04 RPS`**, Accepted **`88.51 jobs/s`** vs Completed **`20.61 jobs/s`** (`2` workers), **`0` thực thi trùng** khi tiêm `4` duplicate deliveries/lượt.

---

## 13. Kịch bản Demo

Runbook từng bước và kịch bản dự phòng xem tại [`docs/handover/06_HUONG_DAN_DEMO.md`](docs/handover/06_HUONG_DAN_DEMO.md).

| Mã | Mức ưu tiên | Profile | Nội dung trình diễn & Kết quả quan sát trực tiếp |
|---|---|---|---|
| **Demo 1** | **Bắt buộc** | `D08`/`D06` | Chạy `prepare_demo_dataset.py demo-oversell --buyers 40 --hot-stock 10` → đúng `10` đơn `201`, `30` mã `409`, kho `10 → 0`; lặp `5x` `Idempotency-Key` trả đúng `1` đơn. |
| **Demo 3** | **Bắt buộc** | `D08` | Upload ảnh trên `/admin/products` — DevTools Network chứng minh `PUT` thẳng sang S3 (`:19000`) kèm `X-Amz-Signature`, không qua API. |
| **Demo 4** | **Bắt buộc** | `D08` | Chuông thông báo Pub/Sub; `pause rabbitmq` → đặt đơn vẫn `201` (`outbox PENDING`); `unpause` → phát bù đủ thông báo & CQRS. |
| **Demo 5** | **Bắt buộc** | `D08` | Nộp [`sample_products_import_60.csv`](scripts/demo/sample_products_import_60.csv) & [`sample_products_import_partial_10.csv`](scripts/demo/sample_products_import_partial_10.csv) → 2 `job-worker` chia tải, báo lỗi từng dòng & tải báo cáo S3. |
| **Demo 6** | Mở rộng | `D08` | Tiêm lỗi `503` vận chuyển → CB `OPEN` (`< 5 ms`, UI suy giảm, checkout vẫn mượt); tiêm timeout payment → `UNKNOWN` & bấm **Đối soát** về `1` giao dịch `CONFIRMED`. |
| **Demo 2** | Dự phòng | `D07` | Chạy `STOP REPLICA SQL_THREAD;` → đơn mới vẫn thấy ngay (`STRONG` về Primary), danh mục tự fail-safe về Primary `0` lỗi. |
| **Demo 7** | Dự phòng | `D08`/`D09` | Bấm **CQRS Rebuild** trên `/admin`; chạy `compose.scale.yaml` (`3` APIs) quan sát round-robin & đồng bộ xóa cache (`~202 ms`). |

---

## 14. Hạn chế và Chi phí Đánh đổi

**Đánh đổi đo được:** Cache-Aside tăng Peak RAM JVM thêm `~90–120 MiB` (Kaggle `K01`–`K10`) đổi lại giảm `>50%` CPU đọc và `-81.8%` P95 `K02`; Valet Key thêm 1 round-trip cho ảnh nhỏ (`256 KB`); Outbox & CQRS chấp nhận eventual consistency `~200–550 ms` và thêm 1 lệnh `INSERT` outbox; Pessimistic Lock tuần tự hóa tranh chấp trên cùng 1 SKU nóng; Load Balancing 3 APIs chỉ hiệu quả khi cấp đủ tài nguyên theo node (Nhóm B `2.12x`, Nhóm A giảm do chia chung CPU).

**4 Giới hạn trung thực:**
1. **Read Scaling ≠ Auto-Write Failover**: Cụm MySQL Primary–Replica GTID phân tải đọc và fail-safe đọc về Primary, **chưa** tự động bầu Primary mới khi Primary chết (từ chối ghi an toàn fail-closed, `super_read_only=ON`).
2. **Đa container trên 1 máy chủ & Geode (`DESIGN_ONLY`)**: Mở rộng 3 APIs được đo đa container trên 1 host để kiểm chứng phi trạng thái & đồng bộ cache; mô hình đa vùng **Geode** chỉ dừng ở mức thiết kế ([`docs/phase3/architecture.md`](docs/phase3/architecture.md#6-nghiên-cứu-thiết-kế-mở-rộng-đa-vùng--geode-pattern-design-only)).
3. **At-Least-Once, Simulator & Magic Bytes**: Outbox + RabbitMQ bảo đảm **at-least-once + idempotent consumer** (không tuyên bố broker exactly-once thuần); 4 đối tác chạy qua `provider-simulator`; kiểm tra magic bytes không thay thế re-encode ảnh chống polyglot.
4. **Phạm vi CI & Điều kiện đo Kaggle**: CI `7/7 PASS_CI` xác nhận trên code-freeze SHA `3195d49d` (`PASS_LOCAL` cho các commit tài liệu/kết quả đo mới chờ đẩy lên xác nhận lại CI); đối chứng Kaggle CPU (`K01`–`K10`, commit `244c0e1f`) đã hoàn tất (`66/66` lượt `PASS`) trên máy ảo đơn `4` vCPU không có Docker nên tách riêng khỏi bảng benchmark đa container Pha 3.

---

## 15. Thành viên và Đóng góp

*(Trưởng nhóm cập nhật họ tên & MSSV của Thành viên 1, 2, 3 trước khi nộp bản bảo vệ cuối — chi tiết mốc `M0`–`M5` tại [`docs/handover/01_PHAN_CONG_CONG_VIEC.md`](docs/handover/01_PHAN_CONG_CONG_VIEC.md))*

| Vai trò | Họ và tên | Mã SV | Đóng góp chính | Bản giao việc |
|---|---|---|---|---|
| **Technical Lead (Trưởng nhóm)** | **Nguyễn Trung Nghĩa** | `24020251` | Kiến trúc Pha 2–3, triển khai & đóng băng mã nguồn (`CI 7/7`), kiểm duyệt kỹ thuật & hợp nhất `main`. | [`02_HUONG_DAN_TRUONG_NHOM.md`](docs/handover/02_HUONG_DAN_TRUONG_NHOM.md) |
| **TV1 — Documentation & Slide** | *[Chờ trưởng nhóm điền]* | *[Điền sau]* | Biên tập `README.md` (15 mục), xuất sơ đồ, thiết kế Slide 18 trang (`.pptx`/`.pdf`) & lời dẫn 7 bước. | [`TV1_README_NOI_DUNG_SLIDE.md`](docs/phan-cong/TV1_README_NOI_DUNG_SLIDE.md) |
| **TV2 — Performance Engineer** | *[Chờ trưởng nhóm điền]* | *[Điền sau]* | Đo đối chứng Kaggle CPU (`K01`–`K10`), tổng hợp thực nghiệm Pha 2–3, xuất 8 biểu đồ & đánh đổi. | [`TV2_DO_LUONG_SO_SANH.md`](docs/phan-cong/TV2_DO_LUONG_SO_SANH.md) |
| **TV3 — Presenter & Demo** | *[Chờ trưởng nhóm điền]* | *[Điền sau]* | Chủ trì thuyết trình, vận hành 7 kịch bản Live Demo (kèm video dự phòng) & phản biện 56 câu hỏi. | [`TV3_THUYET_TRINH_DEMO.md`](docs/phan-cong/TV3_THUYET_TRINH_DEMO.md) |
