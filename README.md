# Store KTPM — Hệ Thống Thương Mại Điện Tử (Clean Architecture & Distributed Patterns)

> **Đồ án môn học**: Kiến trúc phần mềm · **Giảng viên hướng dẫn**: ThS. Trần Mạnh Cường  
> **Trạng thái kỹ thuật**: `CODE_COMPLETE` · **GitHub Actions CI**: `7/7 PASS_CI` tại mốc đóng băng mã nguồn `3195d49d819aecfe6e57582644181daa1324afcc` ([Core CI `49104032125`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125) · [Release Integration `49104032111`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111))  
> **Quy mô hệ thống**: `77` REST Operations + `4` Next.js BFF Routes · `11` Flyway Migrations (`V1`–`V11`) · `24` Mẫu Kiến trúc thực thi + `1` Thiết kế đa vùng (`Geode — DESIGN_ONLY`)

> **Tài liệu bàn giao nhóm, sơ đồ kiến trúc & nghiệm thu**:
> - **Điểm bắt đầu cho toàn nhóm & Phân công công việc**: [`docs/handover/00_TONG_QUAN_VA_TIEN_DO.md`](docs/handover/00_TONG_QUAN_VA_TIEN_DO.md) · [`docs/handover/01_PHAN_CONG_CONG_VIEC.md`](docs/handover/01_PHAN_CONG_CONG_VIEC.md) · 3 bản giao việc độc lập: [`TV1`](docs/phan-cong/TV1_README_NOI_DUNG_SLIDE.md) · [`TV2`](docs/phan-cong/TV2_DO_LUONG_SO_SANH.md) · [`TV3`](docs/phan-cong/TV3_THUYET_TRINH_DEMO.md)
> - **Bộ 15 sơ đồ kiến trúc & sequence chuẩn hóa (`D01`–`D15`)**: [`docs/diagrams/README.md`](docs/diagrams/README.md)
> - **Gói Slide Bảo vệ (`.pptx` + `.pdf`), Lời dẫn, Sơ đồ xuất (`SVG`/`PNG`) & Bảng nguồn số liệu**: [`docs/presentation/README.md`](docs/presentation/README.md) · [`Slide PPTX`](docs/presentation/Store_KTPM_Bao_Ve_Kien_Truc.pptx) · [`Slide PDF`](docs/presentation/Store_KTPM_Bao_Ve_Kien_Truc.pdf) · [`Lời dẫn`](docs/presentation/LOI_DAN_THUYET_TRINH.md) · [`Nguồn số liệu`](docs/presentation/BANG_DOI_CHIEU_NGUON_SO_LIEU.md)
> - **Biên bản nghiệm thu tổng hợp & trạng thái phát hành**: [`docs/phase3/release-acceptance.md`](docs/phase3/release-acceptance.md)
> - **Biên bản nghiệm thu độc lập Baseline Pha 2 (16 yêu cầu gốc)**: [`docs/phase2/phase2-acceptance.md`](docs/phase2/phase2-acceptance.md)
> - **Kiến trúc chi tiết Pha 3 & giao thức Background Job / CQRS / Geode**: [`docs/phase3/architecture.md`](docs/phase3/architecture.md)
> - **Ma trận truy vết 25 mẫu kiến trúc**: [`docs/phase3/pattern-traceability.md`](docs/phase3/pattern-traceability.md) · [`docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md)
> - **Báo cáo kiểm thử tích hợp & tiêm lỗi**: [`docs/phase3/integration-and-failure-tests.md`](docs/phase3/integration-and-failure-tests.md)
> - **Báo cáo thực nghiệm hiệu năng & danh mục benchmark**: [`docs/phase3/benchmark-results.md`](docs/phase3/benchmark-results.md) · [`docs/handover/08_DANH_MUC_BENCHMARK.md`](docs/handover/08_DANH_MUC_BENCHMARK.md) · [`docs/phase3/evidence-manifest.json`](docs/phase3/evidence-manifest.json)

### Mục lục nhanh
1. [Giới thiệu Đề tài](#1-giới-thiệu-đề-tài) · 2. [Mục tiêu và Yêu cầu Hệ thống](#2-mục-tiêu-và-yêu-cầu-hệ-thống) · 3. [Chức năng Hệ thống & Hợp đồng API](#3-chức-năng-hệ-thống--hợp-đồng-api-77-rest-operations--4-bff) · 4. [Các Vấn đề của Kiến trúc Ban đầu](#4-các-vấn-đề-của-kiến-trúc-ban-đầu-baseline-ab) · 5. [Quá trình Cải tiến qua 3 Pha](#5-quá-trình-cải-tiến-kiến-trúc-qua-3-pha) · 6. [Kiến trúc Tổng thể & Mô hình Dữ liệu](#6-kiến-trúc-tổng-thể--mô-hình-dữ-liệu) · 7. [Các Quyết định Kiến trúc Quan trọng](#7-các-quyết-định-kiến-trúc-quan-trọng) · 8. [Các Design Pattern đã Áp dụng](#8-các-design-pattern-đã-áp-dụng) · 9. [Công nghệ Sử dụng & Cấu trúc Mã nguồn](#9-công-nghệ-sử-dụng--cấu-trúc-mã-nguồn) · 10. [Hướng dẫn Triển khai theo Profile](#10-hướng-dẫn-triển-khai-và-khởi-chạy-theo-profile) · 11. [Kết quả Kiểm thử & Bằng chứng CI](#11-kết-quả-kiểm-thử-tự-động--bằng-chứng-ci) · 12. [Kết quả Đo lường & Thực nghiệm Hiệu năng](#12-kết-quả-đo-lường--thực-nghiệm-hiệu-năng) · 13. [Kịch bản Demo Bảo vệ](#13-kịch-bản-demo-bảo-vệ-đồ-án) · 14. [Hạn chế và Chi phí Đánh đổi Trung thực](#14-hạn-chế-và-chi-phí-đánh-đổi-trung-thực) · 15. [Thành viên và Đóng góp](#15-thành-viên-và-đóng-góp)

---

## 1. Giới thiệu Đề tài

**Store KTPM** là hệ thống thương mại điện tử một cửa hàng (*Single-Store E-Commerce Platform*) được xây dựng và kiểm chứng thực nghiệm qua **3 pha tiến hóa kiến trúc** cho môn **Kiến trúc phần mềm (ThS. Trần Mạnh Cường)**.

Thay vì dừng ở một website bán hàng CRUD đơn lẻ hay chạy theo việc tách nhỏ thành Microservices quá sớm, dự án tập trung giải quyết bài toán kỹ thuật thực tế của một cửa hàng trực tuyến khi lưu lượng tăng cao và phụ thuộc nhiều dịch vụ bên ngoài:
- **Làm thế nào để giữ lõi nghiệp vụ đơn giản, bảo toàn giao dịch ACID** trên nền **Modular Monolith tuân thủ Clean Architecture** (**Java 21 / Spring Boot 3.5**);
- **Làm thế nào để chặn tuyệt đối bán vượt tồn kho (`0` oversell), chặn tạo đơn/thu tiền trùng** dưới tranh chấp đồng thời;
- **Làm thế nào để tách luồng tệp lớn, tác vụ quản trị nặng, thống kê dữ liệu lớn và lỗi đối tác ngoài** ra khỏi đường dẫn mua hàng cốt lõi bằng các thành phần biên và hạ tầng chuyên biệt (**Next.js 16 BFF**, **Nginx Gatekeeper / API Gateway / Load Balancer / Outbound Ambassador**, **MySQL 8.4 Primary–Replica GTID**, **RabbitMQ 4.0**, **S3 Object Storage `pgsty/silo`**, **Resilience4j** và **Observability Sidecar**).

Xem sơ đồ ngữ cảnh biên hệ thống và 4 dịch vụ đối tác bên ngoài tại **Sơ đồ `D01 — System Context`**: [`docs/diagrams/01-context-and-evolution.md#d01--system-context`](docs/diagrams/01-context-and-evolution.md#d01--system-context).

---

## 2. Mục tiêu và Yêu cầu Hệ thống

Hệ thống tuân thủ nghiêm ngặt thứ tự ưu tiên chất lượng bất biến xuyên suốt cả 3 pha:
> **`Correctness → Consistency → Security → Reliability → Maintainability → Performance`**  
> *(Tuyệt đối không đánh đổi tính đúng đắn của tồn kho, sổ cái hay thanh toán để lấy chỉ số RPS ảo.)*

### 2.1. Yêu cầu Chức năng
- **Phân hệ Khách hàng (`Customer`)**: Đăng ký/đăng nhập JWT, quản lý hồ sơ và ảnh đại diện trực tiếp lên S3, duyệt/tìm kiếm sản phẩm và thư viện ảnh, thao tác giỏ hàng nguyên tử, đặt hàng chống trùng (`Idempotency-Key`), theo dõi chi tiết đơn hàng tổng hợp qua BFF, báo giá vận chuyển, thanh toán trực tuyến giả lập kèm đối soát trạng thái bất định (`UNKNOWN`), tạo/đối soát vận đơn, hủy đơn hoàn kho an toàn đúng 1 lần và hộp thư thông báo thời gian thực.
- **Phân hệ Quản trị viên (`Admin`)**: Dashboard thống kê SQL `O(1)` song song với bảng **CQRS Read Model Projection** (`Eventual Consistency` kèm đối soát tái lập nguyên tử), bảng giám sát vận hành hệ thống (Outbox, DLQ, Job Queues, Circuit Breaker/Bulkhead), CRUD sản phẩm và thư viện ảnh Valet Key, điều chỉnh kho và phân trang/lọc lịch sử biến động kho, quản lý đơn hàng, nhập đơn hệ thống cũ (`LEG-*`), gửi tác vụ nền Import CSV / Xuất báo cáo (`202 Accepted`), theo dõi lỗi từng dòng CSV và kiểm tra/redrive Dead-Letter Queue.

### 2.2. Yêu cầu Phi chức năng & 5 Trụ cột Kỹ thuật
Danh sách 16 yêu cầu nền tảng Pha 2 được đối chiếu độc lập tại [`docs/cong_viec_can_lam.md`](docs/cong_viec_can_lam.md) và [`docs/phase2/phase2-acceptance.md`](docs/phase2/phase2-acceptance.md); toàn bộ mục tiêu kỹ thuật được quy về 5 trụ cột có tiêu chí đo kiểm cụ thể:

| Trụ cột NFR | Mục tiêu kỹ thuật bắt buộc | Tiêu chí kiểm chứng thực tế |
|---|---|---|
| **1. Tính đúng đắn & Toàn vẹn giao dịch** | Không bao giờ bán vượt tồn kho, không âm kho, không tạo đơn trùng hay trừ tiền hai lần khi retry/mạng lỗi. | `0` oversell, `0` deadlock, `100%` bảo toàn tổng `inventory_movements`, `1` giao dịch `CONFIRMED` trên `20` yêu cầu thanh toán đồng thời qua 2 API instances. |
| **2. Kiến trúc sạch & Dễ bảo trì** | Tách biệt tuyệt đối `Domain` thuần Java khỏi framework/hạ tầng trong Modular Monolith; hợp đồng API đồng bộ. | `6/6` quy tắc ArchUnit (`ArchitectureTest`) PASS; `77` REST operations khớp `docs/openapi.json`; `0` lỗi TypeScript/ESLint. |
| **3. Hiệu năng & Phân tải đọc** | Tối ưu chỉ mục SQL (`V4`), khử N+1, Cache-Aside an toàn sau commit, tách đọc Replica và Read Model cho Dashboard lớn. | `EXPLAIN ANALYZE` không filesort/N+1; Cache warm `> 99%` hit rate; CQRS Dashboard tăng **`15.18x`** RPS và giảm **`-99.97%`** dòng InnoDB quét. |
| **4. Xử lý Bất đồng bộ & Tệp lớn** | Không đẩy byte ảnh/CSV qua API/Broker; không mất sự kiện khi RabbitMQ sập; worker crash tự phục hồi không chạy trùng. | Valet Key giảm **`-92.9%`** lưu lượng mạng API; CSV 10k dòng nhanh **`26.5x`** (`-98.4%` SQL); `0` mất sự kiện/job; `0` thực thi trùng nhờ `claim_token` fencing (`V11`). |
| **5. Bảo mật biên & Chịu lỗi đối tác** | Một cổng công khai `:8080` duy nhất; cô lập hoàn toàn lỗi/độ trễ của Payment, Shipping, Email và Legacy Provider. | Chặn `100%` endpoint nội bộ (`403 JSON`); Circuit Breaker cắt **`-95.2%`** gọi mạng lỗi; Bulkhead tăng **`+67.7%`** Core RPS; Email đạt **`100%`** không dính `429`. |

---

## 3. Chức năng Hệ thống & Hợp đồng API (`77` REST Operations + `4` BFF)

Toàn bộ đặc tả OpenAPI 3.0 được đồng bộ và kiểm chứng tự động bởi `scripts/test_openapi.py` tại [`docs/openapi.json`](docs/openapi.json):

| Nhóm chức năng | Số lượng | Phạm vi nghiệp vụ & Endpoint trọng tâm |
|---|---:|---|
| **Xác thực, Tài khoản & Avatar Valet Key** | `8` | Đăng ký, đăng nhập JWT, hồ sơ, đổi mật khẩu, cấp upload intent / xác nhận / xem / xóa ảnh đại diện trực tiếp trên S3. |
| **Sản phẩm, Thư viện Ảnh Valet Key & Tồn kho** | `17` | Duyệt/tìm kiếm catalog, CRUD sản phẩm, quản lý nhiều ảnh sản phẩm qua S3 presigned URL, tra cứu tồn kho thấp, điều chỉnh kho và phân trang/lọc lịch sử biến động kho (`GET /api/admin/products/{productId}/inventory?page=&size=&type=`). |
| **Giỏ hàng, Đặt hàng Idempotent & Thanh toán / Vận chuyển** | `18` | Quản lý giỏ hàng, `increment` nguyên tử, checkout & tạo đơn trực tiếp kèm `Idempotency-Key`, hủy đơn an toàn, báo giá vận chuyển, thanh toán thử nghiệm, đối soát thanh toán `UNKNOWN` và tạo/đối soát vận đơn (`POST /api/orders/{id}/shipment/reconcile`). |
| **Thông báo, Background Jobs, CSV Pipeline & DLQ** | `19` | Hộp thư thông báo & badge chưa đọc, nộp tác vụ Import CSV (Valet Key + Claim Check) / Xuất báo cáo (`202 Accepted`), theo dõi tiến độ, xem lỗi từng dòng CSV, hủy job `QUEUED`, giám sát Outbox/RabbitMQ và redrive Dead-Letter Queue. |
| **Quản trị Đơn hàng, CQRS Dashboard, Legacy ACL & Health** | `15` | Tìm kiếm/cập nhật đơn hàng, đối soát thanh toán/vận đơn quản trị, nhập đơn hệ thống cũ (`LEG-*`), thống kê SQL tổng hợp & CQRS Read Model Projection (`POST /api/admin/dashboard/projections/rebuild`), trạng thái Circuit Breaker/Bulkhead, `/api/health` công khai và `/api/internal/health/{live,ready}`, `/api/internal/telemetry`. |
| **Next.js BFF Routes (Customer & Admin)** | `4` | `GET /bff/customer/storefront`, `GET /bff/customer/order-detail`, `GET /bff/admin/overview`, `GET /bff/admin/operations-overview` (tổng hợp song song qua mạng nội bộ Docker kèm `AbortController` timeout và suy giảm cục bộ minh bạch, **không chứa business rules**). |

---

## 4. Các Vấn đề của Kiến trúc Ban đầu (`Baseline A/B`)

Trước khi bước vào các đợt cải tiến Pha 2 và Pha 3, phiên bản ban đầu (`Baseline A = c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8`, `Baseline B = 01c069b13fcbe9352041571d82d69dc78b6e47a6`) vận hành đúng các luồng CRUD đơn lẻ nhưng lộ rõ **6 điểm gãy kiến trúc** khi đặt dưới tải đồng thời và kịch bản lỗi thực tế:

```mermaid
flowchart TD
    Browser["Customer / Admin Browser"]
    NextUI["Next.js Frontend (:3000)\n(Gọi trực tiếp Backend, cộng doanh thu ở Client)"]
    Monolith["Spring Boot Backend (:18080)\n(Chưa có Product Cache, chưa có Gatekeeper,\nN+1 & thiếu Composite Index V4)"]
    SingleDB[("MySQL Single Instance (:3306)\n(Schema V1..V3 - Mọi đọc/ghi dồn vào 1 DB)")]

    Browser -->|"HTTP :3000"| NextUI
    Browser -->|"HTTP :18080 /api/*\n(Trực tiếp không qua Gatekeeper)"| Monolith
    NextUI -->|"Nhiều request tuần tự\n(Lặp trang COMPLETED orders)"| Monolith
    Monolith -->|"JDBC (Đọc + Ghi trên cùng Pool)"| SingleDB
```
*(Sơ đồ `D02` — đồng bộ từ [`docs/diagrams/01-context-and-evolution.md#d02--kiến-trúc-ban-đầu-baseline-ab`](docs/diagrams/01-context-and-evolution.md#d02--kiến-trúc-ban-đầu-baseline-ab))*

1. **Rủi ro bán vượt tồn kho (Oversell) & Deadlock dưới tranh chấp**: Khi hàng chục khách hàng cùng đặt các sản phẩm cuối hoặc đơn chứa nhiều SKU theo thứ tự khác nhau, thiếu cơ chế khóa đồng bộ theo thứ tự `productId` tăng dần dễ dẫn đến âm kho hoặc deadlock InnoDB.
2. **Đặt đơn trùng & Xung đột thao tác giỏ hàng**: Người dùng bấm đặt hàng hai lần, mạng chập chờn gửi retry, hoặc checkout diễn ra song song với `put`/`remove`/`clear` giỏ hàng có thể tạo đơn trùng hoặc lệch dữ liệu giữa giỏ và đơn khi chưa có `CustomerCommandLock` và `Idempotency-Key` kiểm tra dấu vân tay payload.
3. **Truy vấn N+1, thiếu Composite Index (`V4`) & không có Cache**: Lấy danh sách đơn hàng kéo theo truy vấn `order_items` lặp theo từng đơn; tìm kiếm/phân trang lịch sử đơn và tồn kho chưa có chỉ mục tổng hợp; toàn bộ lượt đọc danh mục nóng đánh thẳng xuống 1 pool MySQL duy nhất.
4. **Cộng doanh thu `O(N)` trang ở phía Client**: Trang Admin Dashboard phải gọi lặp nhiều trang đơn hàng `COMPLETED` về trình duyệt để cộng tổng doanh thu bằng JavaScript — vừa chậm, vừa tạo lưu lượng thừa và có nguy cơ sai lệch số học dấu phẩy động thay vì tổng hợp `DECIMAL(15,2)` ngay tại SQL.
5. **Nghẽn luồng API bởi tải ảnh, nhập CSV & xuất báo cáo**: Đẩy tệp ảnh nhị phân hoặc CSV hàng chục nghìn dòng trực tiếp qua Spring Boot và chèn tuần tự từng dòng chiếm sạch băng thông mạng, RAM và thread pool của giao dịch đặt hàng.
6. **Phụ thuộc trực tiếp đối tác ngoài & Thiếu lớp phòng vệ biên**: Trình duyệt gọi thẳng cổng backend không có Gatekeeper chặn endpoint nội bộ (`/h2-console`, `/actuator`, `/api/internal/*`); việc gọi đồng bộ cổng thanh toán, vận chuyển, email không có ACL, Timeout/Circuit Breaker/Bulkhead hay kiểm soát quota khiến một đối tác chậm/sập làm tê liệt cả cửa hàng hoặc gây rủi ro thu tiền 2 lần khi timeout mạng.

---

## 5. Quá trình Cải tiến Kiến trúc qua 3 Pha

Mỗi pha giải quyết dứt điểm một lớp vấn đề kỹ thuật và được đóng băng theo từng mốc **Commit SHA 40 ký tự** để đối chứng công bằng:

| Giai đoạn / Mốc phiên bản | Commit SHA (40 ký tự) | Lớp vấn đề giải quyết & Thay đổi kiến trúc chính |
|---|---|---|
| **Pha 1 — `Baseline A` & `Baseline B` (`Before Pha 2`)** | `A`: `c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8`<br>`B`: `01c069b13fcbe9352041571d82d69dc78b6e47a6` | Xây dựng luồng nghiệp vụ thương mại điện tử nền tảng (`V1`–`V3`), chưa có tối ưu chỉ mục `V4`, chưa có product cache và hardening khóa giỏ/đơn. **`Baseline B`** là mốc chuẩn **Before** cho đối chứng Kaggle CPU. |
| **Pha 2 — `Candidate C` (`After Pha 2`, đóng băng)** | `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` | **Tính nhất quán & Hiệu năng đọc/ghi**: `CustomerCommandLock` + `Idempotency-Key` (SHA-256) + `PESSIMISTIC_WRITE` sorted IDs; chỉ mục `V4`, khử N+1 (`WHERE order_id IN`), SQL Aggregate Dashboard; `InMemoryProductCache` (Single-Flight + xóa sau commit); **Nginx Gatekeeper/Gateway + Customer/Admin BFF**; **MySQL 8.4 Primary–Replica GTID + `ReadWriteRoutingDataSource` + `ReplicaHealthMonitor` + Telemetry Sidecar**. Nghiệm thu độc lập tại [`docs/phase2/phase2-acceptance.md`](docs/phase2/phase2-acceptance.md) (`191/191` Java tests PASS). |
| **Pha 3 — `Verified Code Freeze Base` → `Final Release D`** | Code Freeze: `3195d49d819aecfe6e57582644181daa1324afcc`<br>Handover: `HEAD` | **Bất đồng bộ, Chịu lỗi & Mở rộng ngang (`V5`–`V11`)**: **Valet Key & Claim Check** trên S3 (`pgsty/silo`); **Transactional Outbox + RabbitMQ 4.0 Pub/Sub & DLQ**; **Queue-Based Load Leveling + Priority Queue + Competing Workers với khóa thuê bao `claim_token` fencing (`V11`) + CSV Pipes & Filters 5 trạm**; **ACL + Outbound Ambassador + Resilience4j (Retry, Circuit Breaker, Semaphore Bulkhead, Smooth Micro-Cycle Email Limiter) + Hysteresis Throttling + Layer-7 WAF**; **Stateless Load Balancing (3 APIs + Cross-Instance Cache Invalidation)**; **CQRS Read Model Projection (`V9`)** và nghiên cứu thiết kế đa vùng **Geode (`DESIGN_ONLY`)**. Đạt **`7/7 PASS_CI`** trên `3195d49d`. |

Xem chi tiết đối chiếu sơ đồ tiến hóa `D02` → `D03` → `D04` tại [`docs/diagrams/01-context-and-evolution.md`](docs/diagrams/01-context-and-evolution.md).

---

## 6. Kiến trúc Tổng thể & Mô hình Dữ liệu

### 6.1. Sơ đồ Kiến trúc Logic Tổng thể Sau Pha 3 (`D04`)

```mermaid
flowchart TB
    Browser["Customer / Admin Browser"]
    WAF["Layer-7 OWASP WAF\n(compose.waf.yaml - Tùy chọn)"]
    GateLB["Nginx Gatekeeper + API Gateway + Load Balancer\n(gatekeeper.conf / gatekeeper-scale.conf)"]

    subgraph Presentation["Presentation & BFF Layer"]
        BFF["Next.js UI & 4 BFF Endpoints\n(storefront, order-detail, overview, operations-overview)"]
    end

    subgraph CoreMonolith["Stateless Spring Boot Modular Monolith (1..N Instances)"]
        Throttle["LoadAwareThrottlingFilter (Hysteresis) & IpWindowRateLimiter"]
        Biz["Application & Domain Modules\n(Account, Catalog/Media, Cart/Order/Inventory,\nBackgroundJobService, OrderIntegrationService, CQRS Query)"]
        ACL["Anti-Corruption Layer Adapters + ProviderResilienceCoordinator\n(Retry, Circuit Breaker, Semaphore Bulkhead, Email Quota Partitioning)"]
        OutboxPub["JdbcOutboxEventStore + RabbitMessagingCoordinator\n(ConfirmedPublisher: Mandatory + Publisher Confirms)"]
        SidecarP3["Per-Instance Telemetry Sidecar (JSONL Rotation)"]
    end

    subgraph StoragePlane["Object Storage Plane (Valet Key & Claim Check)"]
        S3[("S3 Object Storage (pgsty/silo)\nBuckets: store-staging -> store-media")]
    end

    subgraph AsyncPlane["Asynchronous Messaging & Worker Plane"]
        RMQ[["RabbitMQ 4.0 Broker\n- Topic Exchange: store.events (+ store.events.dlx)\n- Direct Exchange: store.jobs.exchange"]]
        EventSubs["Idempotent Domain Subscribers\n(Notification, Analytics->CQRS, Shipping, Audit, Cache Invalidate)"]
        Workers["Competing Job Worker Containers (job-worker 1..K)\n(Priority Queues high/normal/low, prefetch=1,\nLeased claim_token Fencing + 5-Stage CSV Pipeline)"]
    end

    subgraph OutboundPlane["External Integration Plane"]
        Amb["Nginx Outbound Ambassador (:8095)\n(Inject X-Provider-Api-Key, Allowlist, Keepalive, No Retry)"]
        Providers["External Provider Simulator (:8090)\n(Payment, Shipping, Email, Legacy Orders)"]
    end

    subgraph DataPlane["MySQL 8.4 Data Plane (Flyway V1..V11)"]
        DBPrimary[("MySQL 8.4 Primary\n(Transactional Write Model + outbox_events +\nbackground_jobs leases + CQRS Read Projections)")]
        DBReplica[("MySQL 8.4 GTID Replica\n(Optional Eventual-Consistency Read Replica)")]
    end

    Browser -->|"HTTP Metadata (/api/*, /bff/*)"| WAF
    WAF --> GateLB
    Browser -->|"Presigned PUT/GET (Luồng File Nhị phân Trực tiếp)"| S3
    GateLB -->|"/*, /bff/*"| BFF
    GateLB -->|"/api/*"| Throttle
    BFF -->|"Internal HTTP"| Throttle
    Throttle --> Biz
    SidecarP3 -.->|"Internal Poll /api/internal/telemetry"| Biz

    Biz -->|"Presign SigV4 & Verify Magic Bytes"| S3
    Biz -->|"ACID TX (Write + Outbox) & STRONG Reads"| DBPrimary
    Biz -->|"EVENTUAL Reads"| DBReplica
    DBPrimary -.->|"GTID Replication"| DBReplica

    OutboxPub -->|"Claim FOR UPDATE SKIP LOCKED"| DBPrimary
    OutboxPub -.->|"Publish DomainEvent (store.events)\n& JobDispatchRequested (store.jobs.exchange)"| RMQ
    RMQ -.->|"Fan-out Domain Events"| EventSubs
    EventSubs -->|"Dedup processed_events & Update CQRS V9"| DBPrimary
    EventSubs -->|"Email Delivery"| ACL
    RMQ -.->|"Priority Work Queues (prefetch=1)"| Workers
    Workers -->|"Stream CSV / Upload Report"| S3
    Workers -->|"Leased Claim, Heartbeat & Batch Savepoint"| DBPrimary

    Biz --> ACL
    ACL -->|"HTTP Outbound (Không giữ DB TX)"| Amb
    Amb -->|"HTTP + X-Provider-Api-Key"| Providers
```
*(Sơ đồ `D04` — xem trọn bộ 15 sơ đồ kiến trúc, topology triển khai `D06`–`D09` và luồng tuần tự `D10`–`D15` tại [`docs/diagrams/README.md`](docs/diagrams/README.md))*

### 6.2. Các Thành phần Kiến trúc Chính

| Thành phần | Vai trò & Cơ chế kỹ thuật thực tế |
|---|---|
| **Nginx Gatekeeper, API Gateway & LB** (`deploy/nginx/gatekeeper.conf`, `gatekeeper-scale.conf`) | Điểm vào công khai duy nhất (`:8080`) ở chế độ deployment; chặn `/h2-console`, `/actuator`, `/swagger-ui`, `/v3/api-docs`, `/api/internal/*` (`403 JSON`); giới hạn kích thước body (`413 JSON`); rate-limit vòng ngoài `/api/auth/` (`429 JSON` + `Retry-After`); truyền `X-Request-Id` và cân bằng tải round-robin không sticky session qua nhiều API instances. *(Tùy chọn đặt thêm Layer-7 OWASP WAF qua `compose.waf.yaml`)*. |
| **Next.js UI & Customer/Admin BFF** (`frontend/src/app/bff/*`) | Trình duyệt gọi URL tương đối `/api/*` và `/bff/*` cùng origin với Gateway. Bốn BFF endpoints tổng hợp song song dữ liệu qua mạng nội bộ Docker kèm `AbortController` timeout và suy giảm từng phần minh bạch, tuyệt đối không chứa logic quyết định giá/tồn kho/thanh toán. |
| **Spring Boot Modular Monolith** (`vn.edu.sales.*`) | Giữ ranh giới Clean Architecture `api -> application -> domain <- infrastructure` được bảo vệ bởi `ArchitectureTest` (`6` luật ArchUnit). Đồng bộ hóa thao tác ghi giỏ hàng & đặt hàng bằng `CustomerCommandLock` + `Idempotency-Key` (SHA-256 payload fingerprint) + khóa `PESSIMISTIC_WRITE` sản phẩm theo thứ tự ID tăng dần; khử N+1 truy vấn đơn hàng; `InMemoryProductCache` (Single-Flight + xóa cache sau commit & qua RabbitMQ liên instance). |
| **MySQL 8.4 Primary–Replica & CQRS Read Model** (`compose.cluster.yaml`, `ReadWriteRoutingDataSource`, `V1`–`V11`) | Tách **Strong Consistency (Primary)** cho xác thực, giỏ hàng, đặt/hủy đơn, thanh toán và nạp cache chi tiết; **Eventual Consistency (Replica + Fail-safe về Primary)** được giám sát bởi `ReplicaHealthMonitor` (kiểm tra IO/SQL thread, `read_only` và ngưỡng lag). Bảng thống kê **CQRS Projection** (`V9`) cập nhật bất đồng bộ qua sự kiện kèm API đối soát tái lập nguyên tử (`POST /api/admin/dashboard/projections/rebuild`). |
| **Valet Key & Claim Check Object Storage** (`compose.storage.yaml`, `ProductImageService`) | Cấp Presigned `PUT`/`GET` URL ký số AWS SigV4 trực tiếp tới S3 (`pgsty/silo`), tách luồng nhị phân ảnh/CSV khỏi Spring Boot; xác minh kích thước & chữ ký magic bytes (`PNG`/`JPEG`/`WEBP`) trên bản sao bất biến trước khi công bố. |
| **Transactional Outbox, RabbitMQ Pub/Sub & Leased Background Jobs** (`compose.async.yaml`, `compose.workers.yaml`) | Mọi sự kiện miền, ý định gửi email (`EmailDeliveryRequested`) và thông điệp điều phối tác vụ nền (`JobDispatchRequested`) đều được ghi cùng giao dịch MySQL vào `outbox_events` và phát qua `ConfirmedPublisher` (mandatory + publisher confirms). Các `job-worker` cạnh tranh trên hàng đợi ưu tiên (`store.jobs.high/normal/low`) với giao thức **leased ownership + `claim_token` fencing + heartbeat + crash recovery sweeper** (`V11`) và pipeline nhập CSV 5 trạm (`ProductImportPipeline`). |
| **ACL, Outbound Ambassador & Resilience4j** (`compose.integration.yaml`, `ProviderResilienceCoordinator`) | Dịch thuật mô hình đối tác ngoài (Shipping, Payment, Email, Legacy Orders) qua Anti-Corruption Layer; proxy outbound qua Nginx Ambassador (tiêm `X-Provider-Api-Key`, allowlist, tắt proxy retry); bảo vệ bằng Timeout, Retry có kiểm soát, Circuit Breaker, Semaphore Bulkhead, chia hạn ngạch Outbound Email Rate Limiter theo số consumer instances và Load-Aware Hysteresis Throttling. |
| **Observability Sidecar** (`deploy/sidecar/telemetry_collector.py`) | Gắn theo namespace mạng của từng API container, thu thập định kỳ chỉ số HikariCP, SQL Primary/Replica, cache hit, replica lag, outbox/DLQ, job queue, Circuit Breaker và Throttling ra tệp JSONL xoay vòng dung lượng. |

### 6.3. Phân tầng Clean Architecture (`vn.edu.sales.*`)
Ranh giới phụ thuộc tầng được cưỡng chế tự động tại build-time bằng `6` quy tắc ArchUnit trong [`src/test/java/vn/edu/sales/ArchitectureTest.java`](src/test/java/vn/edu/sales/ArchitectureTest.java) (xem thêm **Sơ đồ `D05`**: [`docs/diagrams/01-context-and-evolution.md#d05--clean-architecture-và-business-modules`](docs/diagrams/01-context-and-evolution.md#d05--clean-architecture-và-business-modules)):
- **`domain`**: Thực thể nghiệp vụ (`Product`, `Order`, `PaymentRecord`, `Shipment`, `BackgroundJob`, `DomainEventEnvelope`) và bất biến miền — **thuần Java, `0` phụ thuộc framework/DB/broker**.
- **`application`**: Use-case services (`OrderCommandService`, `OrderService`, `ProductImageService`, `BackgroundJobService`, `ProductImportPipeline`, `OrderIntegrationService`, `AdminDashboardQueryService`) và các `port.out.*` — chỉ phụ thuộc `domain`.
- **`infrastructure`**: Các adapter triển khai Port (`persistence`, `cache`, `storage`, `messaging`, `integration`, `security`, `bootstrap`) — không có chu trình phụ thuộc giữa các gói `persistence.*`.
- **`api`**: REST Controllers (`77` operations), Bean Validation và ánh xạ lỗi thống nhất `ApiExceptionHandler`.
- **`config`**: Nơi duy nhất nối dây Dependency Injection (constructor injection bất biến).

### 6.4. Sơ đồ ER & Chuỗi Migration Flyway (`V1` → `V11`)

![Sơ đồ ER nền tảng](images/ER.png)

Hệ thống quản lý schema qua **11 migration Flyway bất biến (`V1`..`V11`)**, tương thích cả **MySQL 8.4** và **H2 MySQL-mode** (chi tiết từng bảng và chỉ mục xem tại [`docs/phase3/architecture.md#3-mô-hình-dữ-liệu-và-chuỗi-migration-flyway-v1--v11`](docs/phase3/architecture.md#3-mô-hình-dữ-liệu-và-chuỗi-migration-flyway-v1--v11)):
- **`V1`–`V4`**: Lõi giao dịch (`users`, `products`, `orders`, `order_items`, `cart_items`, `inventory_movements`, `order_idempotency`) và bộ chỉ mục tìm kiếm/phân trang `V4__query_indexes.sql`.
- **`V5`**: Media & Valet Key (`upload_sessions`, `product_images`, `user_avatars`).
- **`V6`**: Outbox & Event Idempotency (`outbox_events`, `processed_events`, `consumer_aggregate_versions`, `notifications`, `activity_audit_logs`).
- **`V7` & `V11`**: Background Jobs & Leased Fencing (`background_jobs` kèm `claim_token`, `lease_expires_at`, `last_heartbeat_at`, `max_attempts`, `next_attempt_at`, và `import_job_row_errors`).
- **`V8` & `V10`**: Tích hợp Thanh toán & Vận chuyển (`payments`, `shipments`, `shipment_requests`).
- **`V9`**: Bảng thống kê CQRS Read Model (`daily_sales_summary`, `product_sales_summary`, `order_status_summary`, `projected_order_states`, `projection_checkpoints`).

- **Quy tắc triển khai / nâng cấp an toàn lên `V11` (`V11__background_job_leases_and_recovery.sql`)**:
  1. Sao lưu MySQL Primary trước khi nâng cấp; không bao giờ sửa các migration lịch sử `V1`..`V10`.
  2. Dừng các container `job-worker` phiên bản cũ trước khi triển khai bản mới (**không** chạy lẫn worker trước `V11` với worker `V11` để bảo toàn giao thức khóa thuê bao `claim_token`).
  3. Khởi động instance `api` chính (`SPRING_FLYWAY_ENABLED=true`) hoàn tất migration trước khi khởi động `job-worker` và các bản sao `api-2`, `api-3` (`SPRING_FLYWAY_ENABLED=false`).

---

## 7. Các Quyết định Kiến trúc Quan trọng

Mỗi quyết định thiết kế trong Store KTPM đều trả lời trực tiếp câu hỏi *vì sao chọn phương án này thay vì phương án thay thế*:

1. **Chọn Modular Monolith + Clean Architecture thay vì tách Microservices sớm**:
   - *Vấn đề*: Nghiệp vụ cốt lõi của cửa hàng đòi hỏi trừ kho, ghi sổ cái `inventory_movements`, xóa giỏ hàng, tạo đơn hàng, lưu `order_idempotency` và ghi `outbox_events` trong **cùng một ranh giới nguyên tử**.
   - *Lý do*: Tách thành 4–5 Microservices có DB riêng sẽ buộc phải dùng Saga phân tán phức tạp và tạo độ trễ/rủi ro sai lệch tồn kho không đáng có ở quy mô một cửa hàng. Giữ lõi **Modular Monolith** (cưỡng chế 6 luật ArchUnit) kết hợp tách riêng tiến trình cho biên bảo mật (**Nginx**, **BFF**), tác vụ nặng (**Competing Job Workers**), thu thập telemetry (**Sidecar**) và proxy gọi ngoài (**Ambassador**) cho phép đạt đủ lợi ích mở rộng & chịu lỗi với độ phức tạp vận hành tối thiểu.
2. **Chọn Pessimistic Locking theo thứ tự `productId` tăng dần + `CustomerCommandLock` + DB `Idempotency-Key`**:
   - *Vấn đề*: Ngăn tuyệt đối oversell, deadlock, double-submit và xung đột giữa checkout với sửa giỏ hàng.
   - *Lý do từ thực nghiệm 54 lượt MySQL 8.4*: **Optimistic Locking** phát sinh bão retry (`1,737` conflicts, `135` lượt cạn kiệt retry ở kịch bản `high`; `1,214` conflicts ở `multi`). **Atomic SQL** đơn cột nhanh nhưng không khóa dòng để đọc chính xác `stock_before`/`stock_after` khi ghi sổ cái `inventory_movements` cho đơn nhiều mặt hàng. **Pessimistic Locking (`SELECT ... FOR UPDATE` theo `productId` tăng dần)** đạt **`0` oversell, `0` deadlock, `0` timeout** trên mọi lượt đo; kết hợp `CustomerCommandLock` và `order_idempotency` (SHA-256 fingerprint, trả `409` nếu đổi payload) bảo toàn tính nguyên tử 100% (xem **Sơ đồ `D10`**: [`docs/diagrams/03-runtime-sequences-and-lifecycles.md#d10--checkout-idempotency--pessimistic-locking-sequence`](docs/diagrams/03-runtime-sequences-and-lifecycles.md#d10--checkout-idempotency--pessimistic-locking-sequence)).
3. **Tách rạch ròi `STRONG` Consistency (Primary) và `EVENTUAL` Consistency (Replica & CQRS Projection)**:
   - *Vấn đề*: Phân tải đọc danh mục và tăng tốc Dashboard thống kê trên hàng chục nghìn đơn mà không để khách đọc thiếu đơn vừa đặt hay kiểm kho bằng dữ liệu cũ.
   - *Lý do*: `ReadWriteRoutingDataSource` mặc định `STRONG` (Primary) cho xác thực, giỏ hàng, đặt/hủy đơn, thanh toán; chỉ chuyển `EVENTUAL` sang Replica khi `ReplicaHealthMonitor` xác nhận đủ 5 điều kiện (IO/SQL thread chạy, `read_only=ON`, lag trong ngưỡng) và tự động fail-safe về Primary khi Replica lỗi (xem **Sơ đồ `D15`**). Tương tự, **CQRS Read Model (`V9`)** chỉ phục vụ thống kê Dashboard (`15.18x` RPS, `-99.97%` dòng quét) kèm nhãn `Eventual Consistency` và nút đối soát tái lập nguyên tử, tuyệt đối không dùng cho tồn kho hay thanh toán.
4. **Thống nhất Transactional Outbox cho cả Domain Events, Email lẫn Background Job Dispatch + Leased `claim_token` Fencing (`V11`)**:
   - *Vấn đề*: Ghi MySQL thành công rồi mới gọi RabbitMQ sẽ gây mất sự kiện/job khi API crash hoặc broker tạm dừng (dual-write); đồng thời khi nhiều worker cạnh tranh, việc nhận message trùng hoặc worker treo giữa chừng có thể làm 2 worker cùng chạy 1 job.
   - *Lý do*: Ghi `Order`/`BackgroundJob` cùng dòng `outbox_events` trong **1 MySQL TX** và phát qua `ConfirmedPublisher` (mandatory + publisher confirms). Ở tầng worker, mỗi job claim được cấp `claim_token` + `lease_expires_at`, gia hạn bằng heartbeat, rào chắn mọi SQL update bằng `WHERE job_id=? AND status='RUNNING' AND claim_token=?` (`LostJobOwnershipException`) và phục hồi tự động qua sweeper khi worker sập (xem **Sơ đồ `D11` & `D13`**).
5. **Tách luồng tệp nhị phân khỏi API/Broker & Không giữ DB Transaction khi gọi đối tác ngoài**:
   - *Vấn đề*: Ảnh 5 MB hoặc CSV 10.000 dòng làm nghẽn API/RabbitMQ; gọi mạng tới Payment/Shipping bên trong DB transaction sẽ giữ khóa InnoDB và làm cạn HikariCP pool khi đối tác chậm.
   - *Lý do*: Áp dụng **Valet Key** (AWS SigV4 Presigned `PUT`/`GET` + xác minh magic bytes, giảm **`-92.9%`** băng thông API) và **Claim Check** (message RabbitMQ `< 300 bytes`). Với đối tác ngoài, mọi lời gọi đi qua **ACL + Outbound Ambassador + Resilience4j** ngoài phạm vi DB TX; khi thanh toán timeout sau khi đã gửi yêu cầu, hệ thống chuyển trạng thái **`UNKNOWN`** và khóa retry mù, chỉ đồng bộ qua API đối soát bằng `idempotency_key` gốc (xem **Sơ đồ `D12` & `D14`**).

---

## 8. Các Design Pattern đã Áp dụng

Dự án triển khai thực tế **24 mẫu kiến trúc** (thuộc 5 chuyên đề bài giảng của ThS. Trần Mạnh Cường và 2 mẫu bổ trợ tính đúng đắn) cùng **1 mẫu nghiên cứu thiết kế đa vùng (`Geode — DESIGN_ONLY`)**. Bảng dưới đây tóm tắt gắn trực tiếp với mã nguồn và bằng chứng thực nghiệm; ma trận truy vết đầy đủ 25 mẫu xem tại [`docs/phase3/pattern-traceability.md`](docs/phase3/pattern-traceability.md) và giải thích chuyên sâu tại [`docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md).

| Nhóm chuyên đề | Design Pattern | Vấn đề thực tế giải quyết | Implementation thực tế trong repo | Bằng chứng kiểm chứng & Đánh đổi |
|---|---|---|---|---|
| **Bảo mật biên & tệp** | **Gatekeeper** (+ Layer-7 WAF) | Chặn truy cập trực tiếp vùng tin cậy, ẩn endpoint nội bộ, lọc payload tấn công | `deploy/nginx/gatekeeper.conf`, `deploy/waf/waf_proxy.py`, `compose.yaml` (`internal: true`), `compose.waf.yaml` | `BM-P3-14`: chặn `100%` (`7/7`) mẫu tấn công, `0` false positive tiếng Việt, `+0.79 ms` P50. Không thay thế RBAC/JWT trong Spring Security. |
| | **Valet Key** | Tải ảnh/CSV lớn qua Spring Boot làm nghẽn băng thông & thread pool đặt hàng | `S3SigV4Signer`, `MinioObjectStorageAdapter`, `ProductImageService`, `V5` | `BM-P3-01`: giảm **`-92.9%`** lưu lượng mạng API (`25.37 → 1.81 MiB`). Đánh đổi thêm 1 bước xin/xác nhận khóa với file nhỏ. |
| **Giao tiếp ngoài & Kiến trúc biên** | **Gateway Routing / Aggregation / Offloading & BFF** | Một điểm vào `:8080`, gom dữ liệu song song cho Customer/Admin, tách rate-limit/correlation ID | `gatekeeper.conf`, `gatekeeper-scale.conf`, 4 route trong `frontend/src/app/bff/*`, `RequestCorrelationFilter` | `ARCH-2`, `ARCH-3`, `bff.test.mjs` (`7/7`), Playwright E2E (`4/4`). BFF tuyệt đối không giữ logic giá/tồn kho/thanh toán. |
| | **Sidecar** | Thu thập telemetry DB pool, cache, lag, outbox, CB mà không pha trộn vào nghiệp vụ | `deploy/sidecar/telemetry_collector.py`, `compose.cluster.yaml`, `compose.scale.yaml` | `ARCH-5`: chỉ tốn `~0.02%` CPU & `~12.4 MiB` RAM/sidecar; tắt sidecar không ảnh hưởng `100%` giao dịch. |
| | **Anti-Corruption Layer (ACL) & Ambassador** | Cô lập schema đối tác ngoài (`fee_cents`, `LEG-*`) và tách khóa bí mật `X-Provider-Api-Key` khỏi API | `Shipping/Payment/Email/LegacyOrderAclAdapter`, `deploy/nginx/ambassador.conf.template` | `BM-P3-09`: `123.11 → 135.98 RPS` (`+10.5%` nhờ keepalive), API giữ `0` provider secret, tốn `+8.6 MiB` RAM cho Ambassador. |
| **Độ tin cậy (`Resilience`)** | **Retry, Circuit Breaker & Bulkhead** | Chặn bão retry và lỗi lan truyền khi hãng vận chuyển/thanh toán chậm hoặc sập | `ProviderResilienceCoordinator` (Resilience4j Timeout + Retry + CB + Semaphore Bulkhead) | `BM-P3-07`: `R3` giảm **`-95.2%`** cuộc gọi mạng lỗi (`P50 = 3.65 ms`). `BM-P3-08`: Bulkhead tăng **`+67.7%`** Core RPS. Không auto-retry timeout payment (`UNKNOWN`). |
| | **Health Monitoring, Throttling & Rate Limiting** | Phân biệt liveness/readiness, cắt tải phụ khi quá tải, điều tốc outbound dưới trần `20 req/s` | `InternalHealthController`, `LoadAwareThrottlingFilter` (Hysteresis), `IpWindowRateLimiter`, Email Quota Partitioning | `BM-P3-11`: giảm **`-61.7%`** Core P50 (`4` lần chuyển trạng thái). `BM-P3-10`: **`100%`** (`48/48`) email thành công, **`0`** lỗi `429`. |
| **Truyền thông bất đồng bộ** | **Publisher–Subscriber & Transactional Outbox** *(bổ trợ)* | Tách thông báo, kiểm toán, thống kê, xóa cache khỏi TX đặt hàng; chống dual-write | `JdbcOutboxEventStore` (`SKIP LOCKED`), `ConfirmedPublisher`, `RabbitMessagingCoordinator`, `Notification/Analytics/Shipping/Audit` Subscribers (`V6`) | `BM-P3-02`: Checkout tăng **`+29.7%`** RPS (`73.67 → 95.56 RPS`), `0` mất sự kiện khi RabbitMQ sập. Đánh đổi eventual consistency `~200–550 ms` & at-least-once + dedup. |
| | **Queue-Based Load Leveling, Priority Queue, Claim Check, Competing Consumers & Pipes-and-Filters** | Điều hòa burst báo cáo/import CSV 10k dòng, tránh kẹt việc khẩn, scale worker không chạy trùng | `BackgroundJobService`, `RabbitJobWorkerCoordinator`, `JdbcBackgroundJobStore` (`V11` lease/fencing), `ProductImportPipeline` (5 trạm + JDBC `Savepoint`) | `BM-P3-03`: API P95 **`-77.5%`**; `BM-P3-04`: 4 workers **`3.00x`**; `BM-P3-05`: `HIGH P50` **`-60.4%`** (`0%` starvation); `BM-P3-06`: CSV 10k dòng nhanh **`26.5x`** (`-98.4%` SQL, message `< 300 B`). |
| **Hiệu năng & Mở rộng** | **Load Balancing, Cache-Aside & Primary–Replica GTID** | Mở rộng ngang API phi trạng thái, giảm truy vấn lặp, phân tải đọc có fail-safe | `gatekeeper-scale.conf`, `compose.scale.yaml`, `InMemoryProductCache` (Single-Flight + cross-instance invalidation), `ReadWriteRoutingDataSource` | `BM-P3-12`: 3 APIs tăng **`2.12x`** RPS ở Nhóm B (`-81.7%` P50, xóa cache liên node `~202 ms`). `ARCH-5`: đọc Replica fail-safe về Primary. |
| | **CQRS** *(bổ trợ)* & **Geode** (`DESIGN_ONLY`) | Tăng tốc Dashboard thống kê trên `15.001` đơn; phân tích kiến trúc mở rộng đa vùng | `JdbcSalesProjectionAdapter`, `AnalyticsEventSubscriber`, `V9`; tài liệu thiết kế `Geode` (`VN-NORTH`/`VN-SOUTH`, `Hybrid Inventory Escrow`) | `BM-P3-13`: **`15.18x`** RPS (`46.35 → 703.82 RPS`), **`-99.97%`** dòng InnoDB quét, rebuild `545 ms`. `Geode` chỉ ở mức `DESIGN_ONLY`. |

---

## 9. Công nghệ Sử dụng & Cấu trúc Mã nguồn

### 9.1. Ngăn xếp Công nghệ (`Tech Stack`)

| Lớp hệ thống | Công nghệ & Phiên bản thực tế |
|---|---|
| **Backend Core** | **Java 21 LTS** (`eclipse-temurin:21-jre-alpine`), **Spring Boot 3.5.0**, Spring Security + **JJWT 0.12.6**, Spring Data JPA / JDBC, **Flyway** (`V1`–`V11`), **Spring AMQP 3.2.12**, **Resilience4j 2.2.0**, Springdoc OpenAPI 2.8.8, **ArchUnit 1.5.0**, Maven Wrapper `3.9.11` |
| **Frontend & BFF** | **Next.js 16**, **React 19**, **TypeScript 5.9**, ESLint 9, **Playwright 1.55.1** |
| **Cơ sở dữ liệu, Hàng đợi & Lưu trữ** | **MySQL 8.4** (Primary–Replica GTID Replication), H2 MySQL-mode (local dev / unit tests), **RabbitMQ 4.0** (`rabbitmq:4-management`), **S3-Compatible Object Storage** (`pgsty/silo`) |
| **Biên bảo mật, Proxy & Giám sát** | **Nginx `1.27-alpine`** (Gatekeeper, API Gateway, Load Balancer, Outbound Ambassador), **Python 3.12** (`telemetry_collector.py`, `waf_proxy.py`, `provider-simulator`, công cụ kiểm chứng & benchmark) |
| **Triển khai, Đo lường & CI/CD** | **Docker & Docker Compose v2** (`compose*.yaml` phân tầng theo profile), **Locust**, **GitHub Actions** (`ci.yml` + `release-integration.yml`) |

### 9.2. Cấu trúc Thư mục Mã nguồn

```text
store_ktpm/
├── src/main/java/vn/edu/sales/
│   ├── domain/                  # Thực thể nghiệp vụ & bất biến miền (thuần Java, 0 phụ thuộc framework)
│   ├── application/             # Use-case services & outbound ports (port.out.*)
│   ├── infrastructure/          # Adapters: persistence, cache, storage, messaging, integration, security, bootstrap
│   ├── api/                     # REST Controllers (77 OpenAPI operations) & ApiExceptionHandler
│   └── config/                  # Spring wiring & cấu hình hạ tầng theo profile
├── src/main/resources/db/migration/
│   └── V1..V11__*.sql           # 11 Flyway migrations bất biến (MySQL 8.4 & H2 MySQL-mode)
├── src/test/java/vn/edu/sales/  # 163 Surefire Unit/ArchUnit + 90 Failsafe Integration/Concurrency tests
├── frontend/
│   ├── src/{app,components,features,lib}/  # Next.js 16 UI + 4 BFF Route Handlers (src/app/bff/*)
│   ├── tests/                   # Node unit tests cho BFF & Idempotency-Key (7/7 PASS)
│   └── e2e/                     # Playwright E2E qua Nginx Gatekeeper (store.spec.ts, phase3-advanced.spec.ts)
├── deploy/                      # Cấu hình container: mysql/, nginx/, sidecar/, simulator/, waf/
├── compose*.yaml                # 6 compose files theo profile (base, cluster, storage, async, workers, integration, scale, waf)
├── performance/                 # Benchmark runners (Kaggle A/B, Locking 54 lượt, ARCH-0..5, BM-P3-01..14, F12) & results/
├── scripts/                     # init_local_env.py, prepare_demo_dataset.py, verify_*, test_*.py (65 tests) & demo CSVs
└── docs/                        # openapi.json, diagrams/ (D01-D15), phase2/, phase3/, handover/, phan-cong/
```

---

## 10. Hướng dẫn Triển khai và Khởi chạy theo Profile

Chi tiết yêu cầu phần mềm (JDK 21, Node 22, Python 3.11+, Docker Compose v2), danh sách đầy đủ biến `.env` và xử lý 10 lỗi thường gặp xem tại [`docs/phase3/deployment-guide.md`](docs/phase3/deployment-guide.md) và [`docs/handover/07_HUONG_DAN_TRIEN_KHAI.md`](docs/handover/07_HUONG_DAN_TRIEN_KHAI.md).

### 10.1. Phát triển Local Nhanh (Backend H2 `:18080` + Next.js Dev `:3000`)
```powershell
# Terminal 1 - Backend H2 (tự nạp sẵn admin@example.com / Admin@123)
.\mvnw.cmd spring-boot:run

# Terminal 2 - Frontend Dev
Set-Location frontend
if (-not (Test-Path .env.local)) { Copy-Item .env.example .env.local }
npm ci
npm run dev
```

### 10.2. Deployment Chuẩn Một DB qua Nginx Gatekeeper (`:8080`, không mở cổng nội bộ)
```powershell
# Sinh tự động tệp .env với mật khẩu ngẫu nhiên hợp lệ (MYSQL_REPLICA_PASSWORD <= 32 bytes, JWT_SECRET Base64 48 bytes)
# (Không ghi đè nếu .env đã tồn tại; tuyệt đối không commit .env lên Git)
python scripts/init_local_env.py

docker compose -f compose.yaml up --build -d --wait --wait-timeout 300

# (Tùy chọn) Nạp bộ dữ liệu demo tái lập (3 khách hàng, 25 sản phẩm / 5 danh mục, 10 đơn hàng mẫu)
python scripts/prepare_demo_dataset.py seed --gateway-url http://localhost:8080
```
- Truy cập giao diện Khách hàng & Quản trị hợp nhất tại: **http://localhost:8080** (`/admin` dành cho quản trị viên; lấy `BOOTSTRAP_ADMIN_EMAIL` / `BOOTSTRAP_ADMIN_PASSWORD` trong `.env`).

### 10.3. Cụm MySQL Primary–Replica GTID + Telemetry Sidecar (`D07`)
```powershell
# Yêu cầu MYSQL_REPLICA_PASSWORD (16..32 bytes ASCII) trong .env (đã tạo sẵn bởi init_local_env.py)
docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300
```

### 10.4. Full Stack Pha 3 (`D08` — Khuyến nghị cho buổi Demo Bảo vệ)
Bao gồm: Gatekeeper + BFF + MySQL 8.4 + S3 Storage (`:19000`) + RabbitMQ 4.0 + 2 Competing Job Workers + Outbound Ambassador + Provider Simulator:
```powershell
# Yêu cầu OBJECT_STORAGE_ACCESS_KEY/SECRET_KEY và RABBITMQ_PASSWORD trong .env (đã tạo sẵn bởi init_local_env.py)
docker compose `
  -f compose.yaml `
  -f compose.storage.yaml `
  -f compose.async.yaml `
  -f compose.workers.yaml `
  -f compose.integration.yaml `
  up --build -d --scale job-worker=2 --wait --wait-timeout 300
```
*(Có thể ghép thêm `-f compose.waf.yaml` để bật lớp phòng thủ Layer-7 OWASP WAF trước Nginx Gatekeeper.)*

### 10.5. Mở rộng Ngang 3 Stateless API Instances + Per-Instance Sidecars (`D09`)
```powershell
$env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
docker compose -f compose.yaml -f compose.async.yaml -f compose.scale.yaml up --build -d --wait --wait-timeout 300
```
*(Khi chuyển lại các profile 1 API khác, xóa biến môi trường: `Remove-Item Env:GATEKEEPER_CONF_FILE -ErrorAction SilentlyContinue`.)*

---

## 11. Kết quả Kiểm thử Tự động & Bằng chứng CI

Mọi cam kết kiến trúc (từ ràng buộc tầng ArchUnit đến kịch bản tiêm lỗi sập RabbitMQ, sập Worker, dừng Replica, timeout Payment) đều được bảo vệ bằng bộ kiểm thử tự động chạy trên hạ tầng Docker thật. Chi tiết ma trận tiêm lỗi xem tại [`docs/phase3/integration-and-failure-tests.md`](docs/phase3/integration-and-failure-tests.md) và [`docs/phase3/release-acceptance.md`](docs/phase3/release-acceptance.md).

### 11.1. Bằng chứng GitHub Actions CI (`7/7 PASS_CI` trên `3195d49d819aecfe6e57582644181daa1324afcc`)
- **Core CI (`5/5 PASS`)**: [Run `49104032125`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125) — `Backend Quality`, `Frontend Quality`, `Single DB Integration`, `Gateway/BFF/E2E`, `Database Cluster Integration`.
- **Release Integration (`2/2 PASS`)**: [Run `49104032111`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111) — `Release Dependency Integration` (MySQL 8.4 + RabbitMQ 4 + Silo S3 thật, `11/11` mandatory IT suites `0` skipped) và `Full Phase 3 Browser Integration` (2 API instances + Playwright `E2E_PHASE3_FULL=true`).

### 11.2. Bảng Thống kê Kiểm thử Không Cộng Trùng (`Non-Overlapping`)

| Bộ kiểm thử | Số lượng thực thi | Thất bại / Skip | Phạm vi kiểm chứng tiêu biểu |
|---|---:|---:|---|
| **Java Surefire Unit & ArchUnit (`*Test`)** | **`163`** | `0 / 0` | `ArchitectureTest` (`6/6` luật Clean Architecture), bất biến Domain, `ProductCacheTest`, `S3SigV4SignerTest`, `ProductImportPipelineTest`, `AntiCorruptionLayerTranslationTest`. |
| **Java Failsafe Integration & Concurrency (`*IT`)** | **`90`** | `0 / 0` | **`11/11` mandatory IT suites** trên hạ tầng thật: `8` MySQL 8.4 concurrency/lease ITs, `9` RabbitMQ/Outbox/Worker ITs, `1` S3 Valet Key IT (+ `4` kết hợp RabbitMQ+S3), `13` External Provider failure-injection & crash recovery ITs, `6` Multi-instance & Production Security ITs. |
| **Python Infrastructure, OpenAPI & Benchmark Tests** | **`79`** | `0 / 0` | `65` tests trong `scripts/` (hợp đồng `77` REST operations OpenAPI, WAF `0%` false positive tiếng Việt, Sidecar, MySQL GTID scripts, công cụ `.env`/demo, kiểm tra link Markdown) + `14` tests trong `performance/` (gồm Kaggle runner). |
| **Frontend Node Unit Tests (`*.test.mjs`)** | **`7`** | `0 / 0` | `bff.test.mjs` (4 BFF routes, timeout `504`, partial degradation) + `checkoutKey.test.mjs` (`Idempotency-Key` lifecycle); `tsc --noEmit`, `eslint`, `next build` PASS. |
| **2-Instance Concurrent Payment Script** | **`1`** | `0 / 0` | `scripts/verify_two_instance_payment.mjs`: `20` request thanh toán đồng thời qua 2 tiến trình API → đúng `1` giao dịch `CONFIRMED`, `1` biên nhận `SETTLED` trên simulator + `EXPLAIN ANALYZE` lịch sử kho. |
| **Playwright End-to-End Browser (`E2E_PHASE3_FULL`)** | **`4`** | `0 / 0` | `store.spec.ts` (`2`) + `phase3-advanced.spec.ts` (`2`) chạy xuyên Nginx Gateway: chống IDOR, responsive 3 cỡ màn hình, Valet Key upload S3, Outbox Notification, Import CSV / Report Job, Payment/Shipping CB `OPEN` và CQRS Rebuild. |

### 11.3. Lệnh Chạy Kiểm thử & Kiểm tra Tài liệu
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

# 3. Kiểm thử hợp đồng OpenAPI (77 operations), liên kết Markdown, MySQL GTID, WAF, Sidecar & Benchmark Runners
python -m unittest scripts.test_docs_and_evidence_links
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest discover -s performance -p "test_*.py"

# 4. Nghiệm thu tích hợp đầy đủ với MySQL 8.4 + RabbitMQ 4 + Silo S3 + Provider Simulator thật
.\scripts\verify_release_dependencies.ps1 -Offline

# 5. Nghiệm thu toàn stack qua Nginx Gateway + 2-Instance Concurrent Payment + Full Playwright Browser E2E
.\scripts\verify_release_gateway.ps1 -LocalImages
```

---

## 12. Kết quả Đo lường & Thực nghiệm Hiệu năng

Toàn bộ thí nghiệm kiến trúc tuân thủ quy tắc: **warm-up trước khi bấm giờ**, **lặp tối thiểu `3` lần độc lập**, báo cáo **giá trị trung vị (median)**, kiểm tra bảo toàn 7 bảng MySQL sau tải và truy vết mã băm SHA-256 tại [`docs/phase3/evidence-manifest.json`](docs/phase3/evidence-manifest.json) cùng danh mục 20 bài đo tại [`docs/handover/08_DANH_MUC_BENCHMARK.md`](docs/handover/08_DANH_MUC_BENCHMARK.md).

### 12.1. Đối chứng Before/After Pha 2 trên Kaggle CPU (`K01`–`K10`: `Baseline B` vs `Candidate C`)
- **Cặp phiên bản chuẩn hóa**: `Baseline B` (`01c069b13fcbe9352041571d82d69dc78b6e47a6`) vs `Candidate C` (`f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`) trên cùng cấu hình Kaggle CPU + MySQL 8.x (`JDK 21 -Xms512m -Xmx1024m`, `Pool=20`, `2.000` sản phẩm, `30` users, warm-up `30s`, đo `60s × 3` reps).
- **Trạng thái hiện tại**: **`KAGGLE_RUNNER_READY` / `KAGGLE_NOT_VERIFIED`** — runner [`performance/kaggle_run.py`](performance/kaggle_run.py) và notebook [`performance/kaggle_load_test.ipynb`](performance/kaggle_load_test.ipynb) đã sẵn sàng (hướng dẫn tại [`docs/phase2/phase2-acceptance.md#3-hướng-dẫn-chạy-thực-nghiệm-đối-chứng-kaggle-cpu-k01k10`](docs/phase2/phase2-acceptance.md#3-hướng-dẫn-chạy-thực-nghiệm-đối-chứng-kaggle-cpu-k01k10) và [`docs/handover/04_HUONG_DAN_DO_LUONG.md`](docs/handover/04_HUONG_DAN_DO_LUONG.md)).

> **[CHỜ BẢNG/BIỂU ĐỒ KAGGLE `K01`–`K10` TỪ TV2]** — Không điền số liệu ước lượng hoặc thay bằng số đo Docker Windows. Sau khi Thành viên 2 hoàn tất phiên đo Kaggle CPU và lưu `performance/results/kaggle_phase2/ab_comparison_raw.json` + `AB_COMPARISON_REPORT.md`, bảng sau sẽ được điền số trung vị thật:

| Kịch bản Kaggle | Mô tả nghiệp vụ | Baseline B (Median RPS / P95 ms) | Candidate C (Median RPS / P95 ms) | Thay đổi & Bất biến dữ liệu |
|---|---|---:|---:|---|
| **`K01`–`K05`** | Danh mục, Tìm kiếm, Phân trang sâu, Chi tiết SP, Lịch sử đơn | `[CHỜ TV2]` | `[CHỜ TV2]` | `[CHỜ TV2 — Index V4, khử N+1, Cache-Aside]` |
| **`K06`–`K08`** | Checkout thường, Tranh mua Hotspot (`409` vs `201`), Idempotency Replay | `[CHỜ TV2]` | `[CHỜ TV2]` | `[CHỜ TV2 — all_invariants_passed = true]` |
| **`K09`–`K10`** | Admin Dashboard & Cache Cold vs Warm (`K10_COLD` / `K10_WARM`) | `[CHỜ TV2]` | `[CHỜ TV2]` | `[CHỜ TV2 — SQL O(1) & Cache Hit Ratio]` |

### 12.2. So sánh 3 Chiến lược Khóa Tồn kho trên MySQL 8.4.13 (`54` lượt đo)
Nguồn: [`performance/results/release/locking-db17a42.json`](performance/results/release/locking-db17a42.json) (`SHA-256 LF: 1bebd46...`, MySQL `8.4.13 REPEATABLE-READ`, `8` clients × `192` ops × `3` reps = `54` lượt):

| Kịch bản tranh chấp | Pessimistic (`FOR UPDATE` sorted IDs) | Atomic SQL (`UPDATE ... WHERE stock >= ?`) | Optimistic (`@Version` retry) | Nhận xét chọn lựa kỹ thuật |
|---|---:|---:|---:|---|
| **`low`** (ít tranh chấp) | `1,129.9 ops/s` (`P95 = 9.62 ms`) | `1,292.5 ops/s` (`P95 = 7.81 ms`) | `961.3 ops/s` (`P95 = 11.27 ms`, `25` conflicts) | Cả 3 đều nhanh; Optimistic bắt đầu phát sinh xung đột phiên bản. |
| **`medium`** (trung bình) | `952.6 ops/s` (`P95 = 14.06 ms`) | `1,031.1 ops/s` (`P95 = 13.66 ms`) | `790.5 ops/s` (`P95 = 20.71 ms`, `213` conflicts) | Pessimistic ổn định, `0` retry. |
| **`high`** (tranh chấp cao 1 SKU) | **`230.7 ops/s`** (`P95 = 42.83 ms`, **`0` conflict/deadlock**) | `252.5 ops/s` (`P95 = 40.49 ms`) | `155.3 ops/s` (`P99 = 57.23 ms`, **`1,737` conflicts, `135` exhausted**) | **Optimistic vỡ bão retry** dưới hotspot cao. |
| **`multi`** (đơn nhiều sản phẩm) | **`283.7 ops/s`** (`P95 = 63.42 ms`, **`0` deadlock**) | `300.8 ops/s` (`P95 = 55.24 ms`) | `209.8 ops/s` (`P95 = 113.52 ms`, **`1,214` conflicts, `19` exhausted**) | Khóa theo `productId` tăng dần giữ **`0` deadlock** và đọc chính xác `stock_before`/`after` cho sổ cái `inventory_movements` (điều Atomic SQL đơn cột không bảo đảm). |
| **`mixed` & `last`** | `408.8` / `7.8 ops/s` (**`0` oversell, `100%` conservation**) | `544.4` / `7.6 ops/s` (`0` oversell) | `555.2` / `21.1 ops/s` (`137` conflicts) | Chọn **Pessimistic Locking** làm cơ chế chính thức vì `0` deadlock, `0` retry storm và nhất quán tuyệt đối sổ cái kho. |

### 12.3. So sánh Các Mô hình Kiến trúc Pha 2 (`ARCH-0` → `ARCH-5` & Sustained Load 180s)
Nguồn: [`performance/results/arch_models/ARCH_COMPARISON.md`](performance/results/arch_models/ARCH_COMPARISON.md) và [`performance/results/arch_models/ARCH_SUSTAINED_FULL.md`](performance/results/arch_models/ARCH_SUSTAINED_FULL.md) (Docker MySQL 8.4 thật, cố định tổng ngân sách `HikariCP Pool = 20`):
- **Phân tách tầng hợp lý (`ARCH-1..5`)**: Nginx Gatekeeper (`ARCH-2`) hầu như không làm giảm thông lượng đọc (`1,199.57` vs `1,196.00 RPS` Catalog); thêm BFF (`ARCH-3`) gom `3` lượt gọi Admin Overview về `1` request (`294.71 ops/s`, `+176.9 MiB` RAM Next.js); bật cụm **MySQL Primary–Replica (`ARCH-4/5`)** chuyển `100%` truy vấn đọc `W2 Deep-Page` sang Replica (`0` SQL Primary / `6,424` SQL Replica) và giữ `0` oversell / `0` duplicate.
- **Chịu tải duy trì 180 giây (`ARCH-5-MYSQL-INTEGRATED`, 6 containers, `2.000` sản phẩm)**:
  - `W1 Catalog Cached`: **`1,128.74 RPS`** (`P95 = 56.90 ms`) · `W2 Deep-Page Uncached`: **`1,116.35 RPS`** (`0` Primary / **`134,012`** Replica SQL) · `W3 Admin Overview BFF`: **`404.22 ops/s`** (`P95 = 57.98 ms`) · `W4 Mixed 85/15`: **`1,005.37 RPS`** (`8,622` đơn `201`, **`0` oversell, `0` duplicate**).
  - **Chi phí tài nguyên**: Tổng Simultaneous Peak RAM **`1,760.89 MiB`** (trong đó `telemetry-sidecar` chỉ tiêu thụ `0.02%` CPU và `12.37 MiB` RAM).

### 12.4. Tổng hợp 14 Thực nghiệm Kiến trúc Pha 3 (`BM-P3-01` → `BM-P3-14`)
Môi trường: Windows 11 (`20` vCPUs, `15.71 GiB` RAM), Local Docker (`MySQL 8.4`, `RabbitMQ 4.0`, `pgsty/silo S3`, `Nginx 1.27`), median của `3` lần lặp sau warm-up. Chi tiết và link từng tệp Raw JSON xem tại [`docs/phase3/benchmark-results.md`](docs/phase3/benchmark-results.md):

| Mã | Pattern đánh giá | Baseline (Biến thể A) | Cải tiến (Biến thể B) | Tác động định lượng & Đánh đổi trung thực |
|---|---|---|---|---|
| **BM-P3-01** | Valet Key S3 (48 ảnh 256 KB) | `25.37 MiB` qua API (`76.61 uploads/s`) | **`1.81 MiB` qua API** (`53.67 uploads/s`) | **Giảm `-92.9%` lưu lượng mạng qua API**; đánh đổi thêm 1 round-trip xin/xác nhận URL cho file nhỏ. |
| **BM-P3-02** | Transactional Outbox + Pub/Sub | `73.67 RPS`, `P50 = 149.42 ms` | **`95.56 RPS` (`+29.7%`)**, `P50 = 112.74 ms` (`-24.5%`) | `0` oversell, `0` DLQ; thông báo hội tụ bất đồng bộ sau `~520 ms`. |
| **BM-P3-03** | Queue-Based Load Leveling (`202`) | API `P95 = 184.39 ms` (`P50 = 166.71 ms`) | **API `P95 = 41.45 ms` (`-77.5%`)**, `P50 = 33.74 ms` | Giải phóng luồng HTTP ngay lập tức; đổi từ trả kết quả tức thì sang polling/thông báo. |
| **BM-P3-04** | Competing Consumers (`1` → `4` workers) | `1` worker: `6.54 jobs/s` (`6.12 s`) | `2` workers: **`13.06`** (`2.00x`); `4` workers: **`19.60 jobs/s` (`3.00x`)** | Scale gần tuyến tính, khóa trần kết nối MySQL `<= 24` threads. |
| **BM-P3-05** | Priority Queue (`HIGH` vs `LOW`) | `HIGH P50 = 1,686.20 ms` (FIFO chung) | **`HIGH P50 = 667.52 ms` (`-60.4%`)**, `P95 -46.6%` | Việc khẩn nhanh hơn `2.5x`, **`0%` starvation** cho 20 việc `LOW`. |
| **BM-P3-06** | Pipes & Filters + Claim Check (10k CSV) | `85.39 s` (`117.11 rows/s`), `93,310` SQL | **`3.22 s` (`3,108.48 rows/s`, `26.5x`)**, **`1,515` SQL (`-98.4%`)** | `100%` khớp `9.000` hợp lệ + `1.000` lỗi dòng; message broker `< 300 B`. |
| **BM-P3-07** | Retry + Circuit Breaker + Bulkhead (`R0`–`R3`) | `R1` bão retry `84` gọi mạng (`P50 = 1,219 ms`) | **`R3`: `4` gọi thăm dò (`-95.2%`)**, fail-fast **`P50 = 3.65 ms`** | Chứng minh Retry đơn độc khuếch đại lỗi `3x`; `R3` cắt đứng bão lỗi. |
| **BM-P3-08** | Semaphore Bulkhead (`shipping max=3`) | Core `89.36 RPS`, `P50 = 67.42 ms` | **Core `149.82 RPS` (`+67.7%`)**, `P50 = 33.93 ms` (`-49.7%`) | Chặn sớm `72` request vận chuyển chậm (`503`), giữ luồng mua hàng mượt. |
| **BM-P3-09** | Nginx Outbound Ambassador | `123.11 RPS`, `P50 = 62.82 ms` (API giữ secret) | **`135.98 RPS` (`+10.5%`)**, `P50 = 57.05 ms` (`0` secret ở API) | Keepalive giảm độ trễ nhẹ, tách bí mật & allowlist; tốn `+8.6 MiB` RAM. |
| **BM-P3-10** | Outbound Email Rate Limiter (`18 req/s`) | `20/48` thành công (`41.67%`), `28` lỗi `429` | **`48/48` thành công (`100.0%`)**, **`0` lỗi `429`** | Chu kỳ vi mô `1` permit / `55.6 ms` triệt tiêu dồn cụm biên giây (`~2.62 s`). |
| **BM-P3-11** | Load-Aware Hysteresis Throttling | Core `P50 = 43.45 ms`, `P95 = 72.39 ms` | **Core `P50 = 16.63 ms` (`-61.7%`)**, `P95 -33.4%` | Cắt nhanh `403` request phụ (`503`); chỉ `4` lần chuyển trạng thái, hồi phục `512.88 ms`. |
| **BM-P3-12** | Stateless Load Balancing (`1` → `3` APIs) | Nhóm A (cố định 3 CPU): `112.38 → 76.91 RPS`<br>Nhóm B (1 node): `50.67 RPS` (`P50 = 214.10 ms`) | Nhóm B (3 nodes): **`107.63 RPS` (`2.12x`)**, **`P50 = 39.08 ms` (`-81.7%`)** | Phản ánh trung thực: chia nhỏ cùng quỹ CPU trên 1 máy tốn context-switch (Nhóm A); cấp thêm CPU/pool theo node scale **`2.12x`** (Nhóm B), xóa cache liên node `202.38 ms`, `0` oversell. |
| **BM-P3-13** | CQRS Read Model (`15.001` đơn) | `46.35 RPS`, `P50 = 324.07 ms`, `90,057` dòng InnoDB/lượt | **`703.82 RPS` (`15.18x`)**, `P50 = 18.38 ms` (`-94.3%`), **`30.0` dòng (`-99.97%`)** | Khớp `100%` doanh thu (`25.785 tỷ VND`), trễ cập nhật `226.66 ms`, rebuild `545 ms`. |
| **BM-P3-14** | Layer-7 OWASP WAF (`Blocking`) | WAF OFF: `P50 = 15.41 ms` | WAF Blocking: `P50 = 16.20 ms` (**`+0.79 ms`**), chặn **`7/7` (`100%`)** | **`0/450` false positive** tiếng Việt UTF-8 & checkout hợp lệ. |

### 12.5. Kiểm chứng Hậu kỳ sau Hardening (`BM-RELEASE-POSTFIX-F12`)
Sau khi hoàn thiện khóa thuê bao `V11` (`F01`), Outbox job dispatch (`F02`) và crash recovery (`F04`), thực nghiệm hồi quy [`POSTFIX_REGRESSION_REPORT.md`](performance/results/release/POSTFIX_REGRESSION_REPORT.md) (`1` API JVM `Pool=12` + `2` Worker JVMs `Pool=4×2`, MySQL 8.4.13 + RabbitMQ 4 + Silo S3, tiêm `4` duplicate deliveries/lượt) xác nhận:
- `PF-01` Catalog warm: **`735.15 RPS`** (`P95 = 35.07 ms`) · `PF-03` Concurrent Checkout: **`165.04 RPS`** (`P95 = 122.93 ms`) · `PF-04` Idempotency Replay: **`262.70 RPS`** (`0` đơn trùng) · `PF-06` Paginated Inventory History: **`487.27 RPS`** (`P95 = 29.13 ms`).
- `PF-07` Background Job (tách riêng 2 chỉ số): **Accepted `88.51 jobs/s` (`HTTP 202`)** vs **Completed `20.61 jobs/s` (`2` workers)**, **`0` thực thi trùng**, **`0` sản phẩm / bút toán `OPENING_BALANCE` trùng** (`250/250` sản phẩm/lượt).

```powershell
# Lệnh chạy lại đối chứng 3 chiến lược khóa (54 lượt), hậu kỳ F12 và các bộ benchmark kiến trúc
python performance/compare_stock_locking.py --output target/locking-verify.json
python performance/run_release_postfix_verification.py --repetitions 3
python performance/run_architecture_benchmarks.py --help
python performance/run_phase3_benchmarks.py --help
```

---

## 13. Kịch bản Demo Bảo vệ Đồ án

Runbook vận hành chi tiết từng bước (kèm lệnh kiểm chứng, cách reset và phương án video dự phòng `< 15 giây`) xem tại [`docs/handover/06_HUONG_DAN_DEMO.md`](docs/handover/06_HUONG_DAN_DEMO.md). Dữ liệu chuẩn (`1` Admin, `3` khách hàng, `25` sản phẩm gồm `DEMO-HOT-010` tồn kho `10`, `10` đơn mẫu) được nạp idempotent bằng [`scripts/prepare_demo_dataset.py`](scripts/prepare_demo_dataset.py), kèm 2 tệp CSV mẫu [`scripts/demo/sample_products_import_60.csv`](scripts/demo/sample_products_import_60.csv) và [`scripts/demo/sample_products_import_partial_10.csv`](scripts/demo/sample_products_import_partial_10.csv).

| Mã Demo | Mức ưu tiên | Profile | Nội dung trình diễn & Bằng chứng quan sát trực tiếp |
|---|---|---|---|
| **Demo 1** | `DEMO_BAT_BUOC` | `D08` / `D06` | **Chống Oversell & `Idempotency-Key` (Pha 2)**: Chạy `prepare_demo_dataset.py demo-oversell --buyers 40 --hot-stock 10` → đúng `10` đơn `201`, `30` phản hồi `409`, tồn kho giảm chuẩn `10 → 0` trên `/admin/inventory` (`SALE`), phát lại `5x` cùng `Idempotency-Key` trả về đúng `1` mã `ORD-*`. |
| **Demo 3** | `DEMO_BAT_BUOC` | `D08` | **Upload Ảnh trực tiếp S3 bằng Valet Key**: Trên `/admin/products`, mở DevTools Network chứng minh 3 bước `upload-intents` (`:8080`) → `PUT` thẳng file ảnh sang S3 (`:19000` kèm `X-Amz-Signature`) → `complete` (magic bytes) và ảnh hiển thị ngay phía khách hàng. |
| **Demo 4** | `DEMO_BAT_BUOC` | `D08` | **Pub/Sub Chuông thông báo & Outbox khi dừng RabbitMQ**: Đặt đơn thấy chuông nhảy; `docker compose ... pause rabbitmq` → đặt thêm đơn vẫn `201 Created` (`outbox_events PENDING`); `unpause rabbitmq` → hệ thống phát bù đủ thông báo & CQRS mà không mất bản ghi. |
| **Demo 5** | `DEMO_BAT_BUOC` | `D08` | **Background Job Import CSV 60 dòng & Báo lỗi từng dòng qua 2 Workers**: Nộp `sample_products_import_60.csv` và `sample_products_import_partial_10.csv` trên `/admin/jobs` (`202 Accepted`), quan sát 2 `job-worker` chia tải, xem chi tiết 2 dòng lỗi (giá âm/tồn âm) và tải báo cáo kết quả qua Presigned S3 URL. |
| **Demo 6** | `DEMO_BO_SUNG` | `D08` | **Circuit Breaker `OPEN` & Đối soát Payment `UNKNOWN`**: Tiêm lỗi `503` hãng vận chuyển trên `provider-simulator` → `shippingProvider` mở mạch (`< 5 ms`, UI hiện băng rôn suy giảm) trong khi duyệt/đặt hàng vẫn nhanh; tiêm timeout payment → chuyển `UNKNOWN`, khóa nút tạo giao dịch mới và bấm **Đối soát** về đúng `CONFIRMED` (`1` lần thu tiền). |
| **Demo 2** | `DEMO_DU_PHONG` | `D07` | **MySQL Primary–Replica GTID & Fail-safe**: Xem log JSONL từ `telemetry-sidecar`, chạy `STOP REPLICA SQL_THREAD;` trên `mysql-replica` → khách vẫn thấy ngay đơn vừa tạo (`STRONG` về Primary) và danh mục tự fail-safe về Primary `0` lỗi. |
| **Demo 7** | `DEMO_DU_PHONG` | `D08` / `D09` | **CQRS Rebuild & Load Balancing 3 API Instances**: Bấm **Đối soát / Tái lập Projection** trên `/admin`; chuyển sang `compose.scale.yaml` (`3` APIs, ngân sách `7+7+6=20` DB conns) để quan sát round-robin và đồng bộ xóa cache sản phẩm qua RabbitMQ (`~202 ms`). |

---

## 14. Hạn chế và Chi phí Đánh đổi Trung thực

### 14.1. Tóm tắt Chi phí Đánh đổi Kiến trúc (`Trade-offs`)
- **Valet Key**: Giảm `-92.9%` lưu lượng mạng qua API và bảo vệ luồng checkout khỏi ảnh lớn, đổi lại tăng thêm 1 bước round-trip xin/xác nhận khóa khiến upload file nhỏ đơn lẻ (`256 KB`) chậm hơn multipart gộp (`53.67` vs `76.61 uploads/s`).
- **Transactional Outbox & CQRS Read Model**: Tăng `+29.7%` Checkout RPS và `15.18x` Dashboard RPS, đổi lại chấp nhận cửa sổ **Eventual Consistency** `~200–550 ms`, thêm 1 lệnh `INSERT` vào `outbox_events` và yêu cầu mọi consumer phải idempotent.
- **Pessimistic Locking (`FOR UPDATE`)**: Bảo đảm tuyệt đối `0` oversell, `0` deadlock và sổ cái kho chính xác, đổi lại các giao dịch tranh cùng một SKU nóng phải xếp hàng tuần tự tại InnoDB.
- **Mở rộng ngang (`Load Balancing`) & Phân bổ Quota tĩnh**: Chạy 3 API JVM chia chung cùng quỹ `3.0` CPU và `20` kết nối DB trên 1 máy (Nhóm A `BM-P3-12`) tốn thêm chi phí context-switch nên chậm hơn 1 API; chỉ đạt tăng tốc `2.12x` khi cấp thêm tài nguyên theo từng node (Nhóm B). Chia tĩnh hạn ngạch email `18 / N req/s` đơn giản và không cần Redis nhưng consumer bận không tự mượn phần dư của consumer rảnh.

### 14.2. Bốn Giới hạn Kiến trúc & Phạm vi Kiểm chứng Trung thực
1. **Read Scalability vs High Availability (Chưa có Auto-Write Failover)**: Cụm MySQL Primary–Replica dùng nhân bản GTID bất đồng bộ để phân tải đọc và tự động fail-safe truy vấn đọc về Primary khi Replica lỗi/trễ. Hệ thống **chưa** triển khai tự động bầu chọn Primary mới (automatic write failover); khi Primary dừng, các giao dịch ghi sẽ từ chối an toàn (fail-closed), tuyệt đối không ghi sang Replica (`super_read_only=ON`).
2. **Đa container trên 1 máy chủ vs Đa máy chủ vật lý & Geode (`DESIGN_ONLY`)**: Topology mở rộng ngang 3 API instances (`compose.scale.yaml`) chứng minh tính phi trạng thái, quản lý ngân sách kết nối DB và đồng bộ cache qua broker, nhưng được đo trên một máy chủ Docker duy nhất; mẫu đa vùng địa lý **Geode** (`VN-NORTH` / `VN-SOUTH`, `Hybrid Inventory Escrow`) chỉ dừng ở mức phân tích thiết kế kiến trúc (`DESIGN_ONLY` tại [`docs/phase3/architecture.md#6-nghiên-cứu-thiết-kế-mở-rộng-đa-vùng--geode-pattern-design-only`](docs/phase3/architecture.md#6-nghiên-cứu-thiết-kế-mở-rộng-đa-vùng--geode-pattern-design-only)).
3. **Xác thực tệp ảnh, Đối tác giả lập & Ngữ nghĩa *At-Least-Once***: Kiểm tra magic bytes xác thực chữ ký định dạng tệp nhưng không thay thế pipeline giải mã/tái mã hóa ảnh chống polyglot trong môi trường thương mại thực tế. Cổng thanh toán/vận chuyển/email là dịch vụ giả lập (`provider-simulator`, hỗ trợ lưu bền vững trạng thái idempotency qua `SIMULATOR_STATE_FILE`). Cơ chế Outbox + RabbitMQ bảo đảm ngữ nghĩa **at-least-once delivery kết hợp idempotent consumer** (`processed_events`, `NOTIF-EMAIL-{eventId}`), không tuyên bố broker exactly-once thuần túy.
4. **Trạng thái CI & Thực nghiệm Kaggle CPU**:
   - **GitHub Actions CI (`7/7 PASS_CI`)** đã được xác nhận trên commit đóng băng mã nguồn `3195d49d819aecfe6e57582644181daa1324afcc` (Core CI `49104032125` và Release Integration `49104032111`); các commit hoàn thiện tài liệu/báo cáo tiếp theo được kiểm chứng tự động cục bộ (`PASS_LOCAL`) trước khi đẩy lên kích hoạt lại CI.
   - **Kaggle CPU (`K01`–`K10`)** đang ở trạng thái **`KAGGLE_RUNNER_READY` / `KAGGLE_NOT_VERIFIED`** và được bàn giao cho **Thành viên 2** thực thi trực tiếp trên phiên Kaggle CPU Notebook (không sinh dữ liệu giả, không thay bằng kết quả local Docker).

---

## 15. Thành viên và Đóng góp

Phân công chi tiết từng giai đoạn `M0`–`M5`, đầu ra bắt buộc và tiêu chí nghiệm thu được quản lý tại [`docs/handover/01_PHAN_CONG_CONG_VIEC.md`](docs/handover/01_PHAN_CONG_CONG_VIEC.md) *(Trưởng nhóm cập nhật họ tên và mã sinh viên của các thành viên 1, 2, 3 trước khi nộp bản bảo vệ cuối)*:

| Vai trò | Họ và tên | Mã SV | Đóng góp chính & Sản phẩm bàn giao | Bản giao việc |
|---|---|---|---|---|
| **Technical Lead (Trưởng nhóm)** | **Nguyễn Trung Nghĩa** | `24020251` | Thiết kế kiến trúc Pha 2–Pha 3, triển khai và đóng băng mã nguồn (`CI 7/7`), quản lý Release Candidate, kiểm duyệt kỹ thuật số liệu/README/slide/demo và hợp nhất `main`. | [`docs/handover/02_HUONG_DAN_TRUONG_NHOM.md`](docs/handover/02_HUONG_DAN_TRUONG_NHOM.md) |
| **Thành viên 1 — Documentation & Presentation Designer** | *[Chờ trưởng nhóm điền]* | *[Điền sau]* | Biên tập hoàn chỉnh `README.md` (15 mục chuẩn), xuất bộ sơ đồ trọng tâm `D01`–`D15`, thiết kế Slide bảo vệ (`15–18` trang + `.pdf`) và soạn lời dẫn thuyết trình theo mạch 7 bước. | [`docs/phan-cong/TV1_README_NOI_DUNG_SLIDE.md`](docs/phan-cong/TV1_README_NOI_DUNG_SLIDE.md) |
| **Thành viên 2 — Performance & Evaluation Engineer** | *[Chờ trưởng nhóm điền]* | *[Điền sau]* | Chạy thực nghiệm đối chứng Pha 2 trên Kaggle CPU (`K01`–`K10`, `Baseline B` vs `Candidate C`), tổng hợp dữ liệu thực nghiệm Pha 2 & Pha 3, xuất 8 bộ biểu đồ và phân tích đánh đổi. | [`docs/phan-cong/TV2_DO_LUONG_SO_SANH.md`](docs/phan-cong/TV2_DO_LUONG_SO_SANH.md) |
| **Thành viên 3 — Presenter & Demo Operator** | *[Chờ trưởng nhóm điền]* | *[Điền sau]* | Nghiên cứu mạch kiến trúc, chuẩn bị môi trường Docker + 7 kịch bản Live Demo (kèm video dự phòng 1080p), chủ trì thuyết trình và trả lời bộ 56 câu hỏi phản biện. | [`docs/phan-cong/TV3_THUYET_TRINH_DEMO.md`](docs/phan-cong/TV3_THUYET_TRINH_DEMO.md) |
