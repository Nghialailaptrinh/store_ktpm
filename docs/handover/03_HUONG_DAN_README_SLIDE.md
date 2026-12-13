# 03 — Hướng Dẫn Xây Dựng README Cuối & Bộ Slide Thuyết Trình (`Thành Viên 1`)

Tài liệu này giúp **Thành viên 1 (`Documentation & Presentation Designer`)** hoàn thành toàn bộ `README.md` bản trình bày cuối cùng, bộ Slide PowerPoint / Google Slides và lời dẫn thuyết trình mà **không cần tự mò lại mã nguồn từ đầu**.

---

## 1. Triết Lý Trình Bày: Kể Câu Chuyện Kiến Trúc, Không Chép Định Nghĩa

Giảng viên môn **Kiến trúc phần mềm** không chấm điểm số lượng thuật ngữ xuất hiện trên slide. Mọi mục trong `README.md` và mỗi slide bắt buộc đi theo chuỗi nhân quả 7 bước:

```text
1. Vấn đề thực tế (Bài toán cụ thể của cửa hàng khi nhiều người mua / tải lớn / đối tác lỗi)
       ↓
2. Hạn chế của kiến trúc cũ (Vì sao code ban đầu gây oversell, đơn trùng, chậm hoặc sập dây chuyền?)
       ↓
3. Quyết định thiết kế (Chọn mẫu kiến trúc nào? Vì sao chọn phương án này thay vì phương án khác?)
       ↓
4. Cơ chế hoạt động (Sơ đồ luồng ngắn gọn, rõ ranh giới đồng bộ vs bất đồng bộ)
       ↓
5. Implementation thực tế (Class / Config / Bảng MySQL / Container nào trong repo đảm nhiệm?)
       ↓
6. Bằng chứng kiểm thử & thực nghiệm (Test IT nào bảo vệ? Số đo RPS / P95 / SQL / Băng thông thay đổi bao nhiêu?)
       ↓
7. Chi phí & Đánh đổi (Độ trễ eventual consistency, thêm bộ nhớ/bước gọi hay giới hạn là gì?)
```

---

## 2. Danh Mục Tài Liệu Nguồn Cần Đọc & Thông Tin Khai Thác Từ Từng Tệp

| Tệp tài liệu / Mã nguồn | Thông tin cốt lõi Thành viên 1 cần lấy ra |
|---|---|
| [`../../README.md`](../../README.md) | Bản README nền tảng kỹ thuật hiện tại (giữ nguyên tính chính xác của các lệnh cài đặt, migration `V1`–`V11`, `77` REST operations + `4` BFF routes và giới hạn trung thực khi nâng cấp thành bản trình bày 15 mục). |
| [`../cong_viec_can_lam.md`](../cong_viec_can_lam.md) & [`../phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md) | Danh sách 16 yêu cầu gốc Pha 2, kết quả kiểm chứng độc lập trên `Candidate C` (`f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`), kế hoạch `EXPLAIN ANALYZE` MySQL 8.4 và hướng dẫn đối chứng Kaggle `K01`–`K10`. |
| [`../phase3/architecture.md`](../phase3/architecture.md) | Tiến hóa từ Pha 2 lên Pha 3, bảng phân tầng Clean Architecture, chi tiết 11 migrations `V1`–`V11`, máy trạng thái Background Job (`claim_token` fencing) và phân tích thiết kế Geode (`DESIGN ONLY`). |
| [`../phase3/pattern-traceability.md`](../phase3/pattern-traceability.md) & [`09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](09_KIEN_TRUC_VA_DESIGN_PATTERNS.md) | Bảng ánh xạ từng Design Pattern thuộc 5 bài giảng của ThS. Trần Mạnh Cường sang class Java/Nginx/Next.js, bài test, số đo thực nghiệm và giới hạn đánh đổi. |
| [`../phase3/benchmark-results.md`](../phase3/benchmark-results.md) & [`08_DANH_MUC_BENCHMARK.md`](08_DANH_MUC_BENCHMARK.md) | Toàn bộ số liệu thực nghiệm `BM-P3-01`..`BM-P3-14`, `ARCH-0`..`ARCH-5`, 54 lượt so sánh khóa tồn kho (`locking-db17a42.json`), thực nghiệm hậu kỳ `F12` và chỗ chờ chèn bảng Kaggle CPU từ Thành viên 2. |
| [`../phase3/integration-and-failure-tests.md`](../phase3/integration-and-failure-tests.md) & [`../phase3/release-acceptance.md`](../phase3/release-acceptance.md) | Ma trận tiêm lỗi (`Failure Injection Matrix`), thống kê kiểm thử không cộng trùng và bằng chứng GitHub Actions `7/7 PASS` (`49104032125` & `49104032111`). |
| [`../diagrams/README.md`](../diagrams/README.md) (`01-..`, `02-..`, `03-..`) | Trọn bộ **15 sơ đồ Mermaid chuẩn hóa (`D01`–`D15`)** khớp tên class và container thực tế — sẵn sàng xuất SVG/PNG đưa vào slide và README. |
| Các file code tiêu biểu để chụp minh họa ngắn (5–10 dòng/ảnh nếu cần) | `src/test/java/vn/edu/sales/ArchitectureTest.java` (ArchUnit), `OrderCommandService.java` + `OrderService.java` (Idempotency + Pessimistic Lock), `ReadWriteRoutingDataSource.java` (Strong/Eventual routing), `JdbcBackgroundJobStore.java` (`claim_token` fencing), `ProviderResilienceCoordinator.java` (Retry/CB/Bulkhead/RateLimiter). |

---

## 3. Đề Cương Chuẩn 15 Mục Cho `README.md` Cuối Cùng

Khi biên tập lại [`../../README.md`](../../README.md), hãy tổ chức thành **15 mục rõ ràng, súc tích** cho người lần đầu đọc dự án (những bảng quá dài nên tóm tắt ý chính và đặt link trỏ sang `docs/phase2/`, `docs/phase3/`, `docs/diagrams/`, `docs/handover/`):

1. **Giới thiệu đề tài**: Bài toán hệ thống thương mại điện tử một cửa hàng dưới tải đồng thời và tích hợp đa dịch vụ.
2. **Mục tiêu hệ thống**: Correctness (không oversell/đơn trùng), Hiệu năng, Khả năng mở rộng đọc & ngang, Chịu lỗi dịch vụ ngoài, Bảo mật biên.
3. **Chức năng chính**: Tóm tắt 2 phân hệ Khách hàng & Quản trị viên (`77` REST APIs + `4` BFF Endpoints, link tới [`docs/openapi.json`](../openapi.json)).
4. **Vấn đề của kiến trúc ban đầu (`Baseline A/B`)**: Nhúng/liên kết sơ đồ `D02` — chỉ rõ 5 điểm yếu (race condition tồn kho/giỏ hàng, N+1 & cộng tiền ở client, không có Gatekeeper/Cache, nghẽn file lớn & gọi đồng bộ đối tác ngoài).
5. **Kiến trúc sau cải tiến (`Pha 2 Candidate C` → `Pha 3 Final Release D`)**: Nhúng sơ đồ `D04` (hoặc `D03` + `D04`) và giải thích luồng đi của request, luồng file và luồng sự kiện.
6. **Ngăn xếp công nghệ (`Tech Stack`)**: Java 21, Spring Boot 3.5, MySQL 8.4 GTID, Next.js 16 / TypeScript, Nginx 1.27, RabbitMQ 4.0, S3 (`pgsty/silo`), Resilience4j, Python Telemetry Sidecar, Docker Compose, Playwright, GitHub Actions.
7. **Các quyết định thiết kế trọng tâm (`Key Architectural Decisions`)**:
   - Vì sao chọn **Modular Monolith + Clean Architecture** thay vì Microservices?
   - Vì sao chọn **Pessimistic Locking theo thứ tự ID + DB Idempotency** làm cơ chế chính thức?
   - Vì sao tách **Strong Consistency (Primary)** và **Eventual Consistency (Replica / CQRS)**?
   - Vì sao kết hợp **Transactional Outbox** với cả Domain Events lẫn Background Job Dispatch?
8. **Danh mục Design Patterns đã áp dụng**: Bảng tóm tắt ngắn gọn + liên kết tới [`docs/handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](09_KIEN_TRUC_VA_DESIGN_PATTERNS.md) và [`docs/phase3/pattern-traceability.md`](../phase3/pattern-traceability.md).
9. **Cấu trúc thư mục mã nguồn**: Cây thư mục ngắn gọn (`src/main/java/vn/edu/sales/{domain,application,infrastructure,api,config}`, `frontend/`, `deploy/`, `performance/`, `scripts/`, `docs/`).
10. **Hướng dẫn triển khai nhanh (`Quickstart & Deployment Profiles`)**: Giữ nguyên các lệnh chuẩn đã kiểm chứng (`init_local_env.py`, Local H2, Single DB `:8080`, Primary–Replica Cluster, Full Stack Pha 3, Horizontal Scaling 3 APIs, quy tắc migration `V1`–`V11`) + link tới [`docs/handover/07_HUONG_DAN_TRIEN_KHAI.md`](07_HUONG_DAN_TRIEN_KHAI.md).
11. **Kiểm thử tự động & Bằng chứng CI**: Tóm tắt bộ test (`163` Surefire + `90` Failsafe + `79` Python + `7` Node + `4` Playwright E2E) và link CI `7/7 PASS`.
12. **Kết quả thực nghiệm nổi bật**: Bảng điểm nhấn số liệu từ Kaggle CPU `K01`–`K10` (sau khi nhận từ Thành viên 2), Locking 54 lượt, `ARCH-0..5` và `BM-P3-01..14` + link tới [`docs/handover/08_DANH_MUC_BENCHMARK.md`](08_DANH_MUC_BENCHMARK.md).
13. **Kịch bản Demo bảo vệ**: Tóm tắt 7 kịch bản Demo + lệnh nạp dữ liệu `python scripts/prepare_demo_dataset.py seed` + link tới [`docs/handover/06_HUONG_DAN_DEMO.md`](06_HUONG_DAN_DEMO.md).
14. **Giới hạn kiến trúc & Đánh đổi trung thực**: Giữ đầy đủ 4 giới hạn (Read scaling không phải auto-write failover; multi-container trên 1 host & Geode `DESIGN_ONLY`; magic-byte check & `provider-simulator`; at-least-once + idempotency).
15. **Thành viên thực hiện & Phân công đóng góp**: Bảng 4 thành viên, vai trò và liên kết tới [`docs/handover/01_PHAN_CONG_CONG_VIEC.md`](01_PHAN_CONG_CONG_VIEC.md).

> **Lưu ý bắt buộc sau khi sửa `README.md`**: Luôn chạy lệnh `python -m unittest scripts/test_docs_and_evidence_links.py` để kiểm tra không có bất kỳ đường dẫn tương đối nào bị gãy!

---

## 4. Khung Thiết Kế Chi Tiết Bộ 18 Slides Bảo Vệ (Thời Lượng Tham Khảo 15–20 Phút)

**Nguyên tắc thị giác**: Mỗi slide tối đa **3–5 ý gạch đầu dòng ngắn** (không quá 35–45 từ chữ mô tả), ưu tiên **1 sơ đồ chính hoặc 1 biểu đồ/bảng so sánh** chiếm 60% diện tích slide. Phần giải thích chi tiết đưa vào **Speaker Notes (Lời dẫn)**.

| Slide | Tiêu đề gợi ý | Mục tiêu & Câu hỏi cần trả lời | Nội dung chính trên Slide | Sơ đồ / Biểu đồ & Nguồn dữ liệu | Design Patterns liên quan | Thông điệp kết luận (Takeaway) |
|---:|---|---|---|---|---|---|
| **1** | **Store KTPM — Kiến trúc Hệ thống Thương mại Điện tử Chịu tải & Chịu lỗi** | Giới thiệu đề tài, GVHD và 4 thành viên | Tên đề tài, môn học, GVHD ThS. Trần Mạnh Cường, danh sách 4 thành viên & vai trò | Logo trường + Sơ đồ `D01` thu nhỏ | Tổng quan | Hệ thống được xây dựng, đo lường và kiểm chứng thực nghiệm qua 3 pha tiến hóa rõ ràng. |
| **2** | **Bài toán Nghiệp vụ & Phạm vi Hệ thống** | Hệ thống phục vụ ai và có những luồng nghiệp vụ nào? | Phân hệ Customer (duyệt hàng, giỏ, đặt hàng, thanh toán, vận đơn, thông báo) & Admin (SP, ảnh, kho, CSV job, CQRS dashboard); `77` REST APIs + `4` BFFs | Sơ đồ **`D01 — System Context`** (`docs/diagrams/01-context-and-evolution.md`) | System Boundary | Đầy đủ vòng đời mua hàng thực tế và kết nối 4 loại dịch vụ đối tác ngoài. |
| **3** | **5 Thách thức Thực tế Khi Hệ thống Chịu tải & Gặp sự cố** | Tại sao một CRUD website bán hàng đơn giản sẽ thất bại? | (1) 100 người cùng mua 10 SP cuối → Oversell; (2) Mạng lag bấm đặt hàng 2 lần → Đơn/thu tiền trùng; (3) Tải ảnh/CSV lớn làm nghẽn API; (4) Đối tác thanh toán/vận chuyển treo → Sập dây chuyền; (5) Thống kê 15.000+ đơn làm đơ DB | Hình minh họa 5 điểm gãy trên luồng mua hàng | Problem Framing | Mọi mẫu kiến trúc trong đồ án đều xuất phát từ một lỗi hoặc điểm nghẽn có thật. |
| **4** | **Kiến trúc Ban đầu (`Baseline A/B`) & Điểm Nghẽn** | Kiến trúc cũ bị giới hạn ở đâu? | Browser gọi thẳng Backend; không cache; thiếu composite index; Dashboard cộng tiền qua nhiều trang ở client; đọc/ghi chung 1 MySQL pool | Sơ đồ **`D02 — Kiến trúc ban đầu`**; dẫn chứng `phase2-acceptance.md` | Baseline Analysis | Kiến trúc ban đầu đúng chức năng đơn lẻ nhưng không chịu được tranh chấp và tải lớn. |
| **5** | **Mục tiêu Chất lượng (NFRs) & Phương pháp Tiến hóa** | Nhóm đặt thứ tự ưu tiên kỹ thuật thế nào? | Thứ tự bất biến: `Correctness → Consistency → Security → Reliability → Maintainability → Performance`; cô lập mốc `B` vs `C` (Pha 2) trước khi mở rộng `D` (Pha 3) | Sơ đồ chuỗi phiên bản `A → B ↔ C → D` (`00_TONG_QUAN_VA_TIEN_DO.md`) | Architectural Governance | Không bao giờ đánh đổi tính đúng đắn của tồn kho/tiền tệ để lấy chỉ số RPS ảo. |
| **6** | **Bức tranh Kiến trúc Tổng thể Sau Cải tiến (`Pha 2 → Pha 3`)** | Toàn bộ hệ thống sau cải tiến gồm những tầng nào? | Biên bảo mật Nginx + BFF → Stateless Modular Monolith → MySQL Primary–Replica + S3 Storage + RabbitMQ Outbox/Workers + Ambassador/ACL | Sơ đồ **`D04 — Kiến trúc Pha 3 Tổng thể`** | Toàn cảnh kiến trúc | Giữ lõi Modular Monolith đơn giản, chỉ tách rời hạ tầng biên, lưu trữ tệp và hàng đợi bất đồng bộ. |
| **7** | **Clean Architecture & Modular Monolith (Bảo vệ bằng ArchUnit)** | Vì sao không chia nhỏ thành Microservices? Làm sao giữ code không rối? | `Domain` thuần Java `0` phụ thuộc framework; `Application` định nghĩa Ports; `Infrastructure` chứa Adapter JDBC/RabbitMQ/S3/Resilience4j; `6` luật `ArchitectureTest` | Sơ đồ **`D05 — Clean Architecture`** + kết quả `ArchitectureTest 6/6 PASS` | Clean Architecture, Modular Monolith | Tránh chi phí giao dịch phân tán của Microservices mà vẫn thay thế độc lập từng adapter hạ tầng. |
| **8** | **Xử lý Tranh chấp Tồn kho & So sánh 3 Chiến lược Khóa** | Làm sao chặn tuyệt đối Oversell và tại sao chọn Pessimistic Lock? | So sánh thực nghiệm 54 lượt MySQL 8.4 (`Pessimistic FOR UPDATE` vs `Atomic SQL` vs `Optimistic @Version`); khóa theo thứ tự `productId` tăng dần → `0` deadlock | Biểu đồ **Locking Strategies** từ `locking-db17a42.json` (`release-acceptance.md`) | Database Locking | Pessimistic Lock + sorted IDs đảm bảo `0` oversell, `0` retry storm dưới tranh chấp cao và đọc chính xác `stock_before/after` cho sổ cái kho. |
| **9** | **Giao dịch Nguyên tử & Chống Đặt đơn Trùng (`Idempotency`)** | Chuyện gì xảy ra khi khách bấm liên tục hoặc checkout xen kẽ sửa giỏ? | `CustomerCommandLock` đồng bộ theo `userId` cho mọi thao tác giỏ & checkout; bảng `order_idempotency` kiểm tra SHA-256 fingerprint (`409` nếu đổi payload) | Sơ đồ **`D10 — Checkout & Idempotency Sequence`** + `MySqlConcurrencyIT` | Idempotency, Transaction Boundary | Retry mạng trả về đúng mã đơn `ORD-*` ban đầu; lỗi bất kỳ bước nào đều rollback nguyên tử 100%. |
| **10** | **Tối ưu Truy vấn SQL (`V4`) & In-Memory Cache-Aside** | Làm sao tăng tốc đọc danh mục và lịch sử đơn mà không đọc dữ liệu bẩn? | Khử N+1 bằng batch `WHERE order_id IN (...)`; SQL aggregate `O(1)` cho Dashboard; `InMemoryProductCache` có Single-Flight chống stampede & xóa cache *sau commit* | Bảng `EXPLAIN ANALYZE` (`phase2-acceptance.md`) + Biểu đồ `K01`–`K05`, `K10_COLD/WARM` | Cache-Aside | Giảm mạnh truy vấn lặp xuống DB, cache warm >`99%` hit rate mà rollback giao dịch không làm bẩn cache. |
| **11** | **Biên Bảo mật Gatekeeper, API Gateway & Customer/Admin BFF** | Tại sao trình duyệt không được gọi thẳng Backend? | Nginx Gatekeeper là cổng công khai duy nhất (`:8080`), chặn `/actuator`/`/h2-console`/`/api/internal/*` (`403 JSON`), rate-limit auth (`429 JSON`); 4 BFF routes gom dữ liệu song song kèm timeout | Sơ đồ **`D06`** + kết quả `BM-P3-14` (WAF `+0.79 ms`, `0` false positive tiếng Việt) | Gatekeeper, Gateway Routing/Offloading/Aggregation, BFF | Bảo vệ vùng mạng nội bộ `internal: true`, giảm round-trip trình duyệt và giữ BFF phi nghiệp vụ. |
| **12** | **Cụm MySQL Primary–Replica GTID, Read/Write Splitting & Sidecar** | Khi nào được đọc Replica và làm sao không đọc thiếu đơn vừa đặt? | `ReadWriteRoutingDataSource` mặc định `STRONG` (Primary), chỉ sang `REPLICA` khi scope `EVENTUAL` + không trong TX ghi + `ReplicaHealthMonitor` xác nhận 5 điều kiện; Sidecar thu thập JSONL thụ động | Sơ đồ **`D07`** & **`D15 — Consistency Routing`** + số liệu `ARCH-4/ARCH-5` | Primary–Replica, Sidecar, Health Monitoring | Phân tải đọc danh mục an toàn; khi Replica dừng SQL thread hoặc trễ lag, tự động fail-safe về Primary `0` lỗi khách hàng. |
| **13** | **Transactional Outbox, RabbitMQ Pub/Sub & Priority Queues** | Làm sao phát sự kiện & nhận job bền vững ngay cả khi RabbitMQ sập? | Ghi `Order`/`BackgroundJob` cùng TX MySQL với `outbox_events`; `ConfirmedPublisher` (`mandatory` + confirms); Topic fan-out `store.events` + Priority Queues `high/normal/low` | Sơ đồ **`D11 — Outbox & Pub/Sub`** + số liệu `BM-P3-02` (`+29.7%` Checkout RPS), `BM-P3-03` (`-77.5%` API P95), `BM-P3-05` (`-60.4%` HIGH P50) | Transactional Outbox, Pub/Sub, Load Leveling, Priority Queue | Tách tác vụ phụ khỏi luồng đặt hàng, không mất sự kiện khi broker sập và việc khẩn `HIGH` không bị kẹt sau báo cáo `LOW` (`0%` starvation). |
| **14** | **Valet Key, Claim Check, Competing Workers (`V11`) & CSV Pipeline** | Xử lý ảnh 5MB và tệp CSV 10.000 dòng thế nào để không nghẽn API/Broker? | Presigned SigV4 `PUT`/`GET` thẳng tới S3 (`-92.9%` lưu lượng qua API); message RabbitMQ chỉ giữ key `< 350 bytes`; khóa thuê bao `claim_token` + heartbeat + 5-stage batch pipeline | Sơ đồ **`D12 — Valet Key`** & **`D13 — Job Lifecycle`** + `BM-P3-01`, `BM-P3-04` (`3.00x` với 4 workers), `BM-P3-06` (**`26.5x`** tốc độ CSV, `-98.4%` SQL) | Valet Key, Claim Check, Competing Consumers, Pipes & Filters | Scale tuyến tính theo số worker, phục hồi tự động khi worker chết giữa chừng với `0` sản phẩm/bút toán kho trùng. |
| **15** | **ACL, Outbound Ambassador, Resilience4j & Throttling** | Bảo vệ hệ thống ra sao khi cổng thanh toán/vận chuyển/email chậm hoặc lỗi? | Không mở DB TX khi gọi mạng; Ambassador giữ API key; `R3` (Timeout + Retry + Circuit Breaker + Bulkhead); Payment timeout → `UNKNOWN` chờ đối soát; chia quota email `18/N req/s`; Hysteresis Throttling | Sơ đồ **`D14 — Payment & Resilience`** + `BM-P3-07` (`-95.2%` gọi mạng lỗi), `BM-P3-08` (`+67.7%` Core RPS), `BM-P3-10` (`0` lỗi `429`), `BM-P3-11` (`-61.7%` Core P50) | ACL, Ambassador, Retry, Circuit Breaker, Bulkhead, Rate Limiting, Throttling | Cắt đứt lỗi lan truyền từ đối tác ngoài và ngăn tuyệt đối rủi ro trừ tiền hai lần khi timeout bất định. |
| **16** | **Mở rộng Ngang (`Load Balancing`), CQRS Dashboard & Tổng hợp Số liệu** | Hệ thống mở rộng ngang và phục vụ thống kê dữ liệu lớn hiệu quả đến đâu? | 3 Stateless APIs sau Nginx LB (chia ngân sách `7+7+6=20` DB conns, xóa cache qua RabbitMQ `~202 ms`); bảng CQRS Read Model (`V9`) cho `15.001` đơn; tổng hợp biểu đồ Kaggle `K01`–`K10` | Sơ đồ **`D09`** + Biểu đồ `BM-P3-12` (`2.12x` Nhóm B), `BM-P3-13` (**`15.18x`** Dashboard RPS, `-99.97%` dòng InnoDB quét) & Biểu đồ Kaggle | Load Balancing, CQRS | Đạt hiệu năng đọc thống kê vượt trội và mở rộng ngang phi trạng thái có kiểm soát tài nguyên DB. |
| **17** | **Kiểm thử Tự động Đa tầng (`CI 7/7`) & Trình diễn Demo Thực tế** | Bằng chứng nào khẳng định toàn bộ kiến trúc chạy thật chứ không phải mô hình giấy? | Ma trận test (`163` Unit/ArchUnit + `90` Failsafe MySQL/RabbitMQ/S3 + `79` Python + `4` Playwright E2E, CI `7/7 PASS`); chuyển sang **Live Demo** | Bảng CI `7/7` (`49104032125` & `49104032111`) + Kịch bản Demo sống | Verification & Fault Injection | Mọi bất biến và kịch bản sập broker/worker/replica/provider đều có bài test tự động kiểm chứng. |
| **18** | **Đánh đổi Kiến trúc, Giới hạn Trung thực & Kết luận** | Nhóm rút ra bài học kỹ thuật gì và hệ thống còn giới hạn nào? | Bảng đánh đổi (Valet Key +1 round-trip file nhỏ; Outbox/CQRS eventual consistency `~200–520 ms`; Nhóm A cố định CPU khi tăng JVM); 4 giới hạn trung thực (không auto-write failover, 1 Docker host, Geode `DESIGN_ONLY`, simulator) | Bảng Trade-offs & Limitations (`architecture.md` Mục 5–6) | Critical Engineering Judgment | Kiến trúc tốt là kiến trúc chọn đúng đánh đổi phù hợp quy mô bài toán và minh bạch mọi giới hạn. |

---

## 5. Hướng Dẫn Soạn Lời Dẫn Thuyết Trình (`Speaker Notes`)

Với mỗi slide từ `1` đến `18`, Thành viên 1 viết một đoạn lời dẫn ngắn (`120–180` chữ/slide, tương đương `45–60` giây nói) trong phần **Speaker Notes** của PowerPoint/Google Slides và xuất riêng thành 1 tệp kịch bản cho Thành viên 3, đảm bảo trả lời đủ 5 ý:
1. **Bối cảnh / Vấn đề**: Tại sao chúng ta đang nói về thành phần này?
2. **Cơ chế cốt lõi**: Chỉ tay vào mũi tên nào trên sơ đồ để giải thích luồng đi trong 2 câu?
3. **Lý do chọn phương án**: Tại sao chọn giải pháp này thay vì phương án thay thế (ví dụ: Pessimistic vs Optimistic; Outbox vs gọi RabbitMQ trực tiếp sau commit; Valet Key vs Multipart qua API)?
4. **Con số chứng minh**: Nêu đúng 1–2 con số trung vị đắt giá nhất từ thực nghiệm.
5. **Chi phí đánh đổi**: Nêu 1 câu trung thực về chi phí hoặc điều kiện áp dụng.

---

## 6. Checklist Bàn Giao Của Thành Viên 1 Cho Trưởng Nhóm (`Mốc M3`)

- [ ] `README.md` đã biên tập đủ 15 mục, chèn số liệu Kaggle thật từ Thành viên 2 và chạy `python -m unittest scripts/test_docs_and_evidence_links.py` đạt `OK`.
- [ ] Bộ Slide 18 trang (`.pptx` / Google Slides + bản xuất `.pdf` phòng lỗi font trên máy chiếu).
- [ ] Các sơ đồ `D01`–`D15` sử dụng trong slide được lưu kèm bản gốc Mermaid/SVG chất lượng cao.
- [ ] Tài liệu lời dẫn thuyết trình theo từng slide đã chuyển cho Thành viên 3 luyện tập trước Mốc **M4**.
- [ ] Bảng truy xuất nguồn số liệu (mỗi con số trên Slide ghi rõ lấy từ tệp JSON/báo cáo nào để tra cứu tức thì khi phản biện).
