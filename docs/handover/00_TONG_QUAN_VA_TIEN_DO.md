# 00 — Tổng Quan Dự Án, Tiến Độ & Bản Đồ Điều Hướng Bàn Giao (`Store KTPM`)

Đây là **điểm bắt đầu bắt buộc** dành cho tất cả 4 thành viên trong nhóm trước khi bước vào giai đoạn đo lường cuối cùng, biên tập báo cáo/slide và bảo vệ đồ án môn **Kiến trúc phần mềm** (GVHD: **ThS. Trần Mạnh Cường**).

---

## 1. Giới thiệu Đề tài & Mục tiêu Đồ án

**Store KTPM** là hệ thống thương mại điện tử một cửa hàng (Single-Store E-Commerce Platform) được thiết kế để chứng minh cách tiến hóa một ứng dụng web bán hàng truyền thống thành một hệ thống có kiến trúc rõ ràng, đảm bảo **tính đúng đắn dữ liệu dưới tương tranh cao**, **hiệu năng đọc/ghi có kiểm chứng**, **khả năng chịu lỗi dịch vụ bên ngoài** và **khả năng mở rộng theo chiều ngang** mà không rơi vào bẫy phức tạp hóa sớm bằng Microservices.

Năm mục tiêu kỹ thuật cốt lõi:
1. **Tính đúng đắn & toàn vẹn giao dịch (`Correctness First`)**: Không bao giờ bán vượt tồn kho (`0` oversell), không âm kho, không tạo đơn hàng trùng hoặc thu tiền hai lần khi mạng lỗi/bấm lặp (`Idempotency-Key` + `CustomerCommandLock` + `PESSIMISTIC_WRITE` theo thứ tự ID tăng dần).
2. **Kiến trúc sạch & dễ bảo trì (`Clean Architecture + Modular Monolith`)**: Tách bạch tuyệt đối `Domain` thuần Java khỏi `Application`, `Infrastructure`, `API` và `Configuration`, cưỡng chế tự động bằng `6` quy tắc ArchUnit (`ArchitectureTest`).
3. **Hiệu năng & phân tải dữ liệu (`Performance & Read Scaling`)**: Tối ưu truy vấn/chỉ mục (`V4`), khử truy vấn N+1, Cache-Aside có kiểm soát xóa sau commit và xuyên instance, tách biên bằng Nginx Gatekeeper/Gateway + Next.js BFF, phân tải đọc qua MySQL 8.4 Primary–Replica GTID và bảng thống kê CQRS Read Model (`V9`).
4. **Xử lý bất đồng bộ & tệp lớn (`Async Messaging & Object Storage`)**: Tách luồng nhị phân ảnh/CSV sang S3 bằng **Valet Key** & **Claim Check**; đảm bảo không mất sự kiện/tác vụ bằng **Transactional Outbox** + RabbitMQ 4.0 (**Publisher–Subscriber**, **Queue-Based Load Leveling**, **Priority Queue**, **Competing Consumers** có khóa thuê bao `claim_token` fencing `V11` và **5-Stage CSV Pipes & Filters**).
5. **Độ tin cậy tích hợp ngoài (`Resilience & Security`)**: Bao bọc cổng thanh toán, vận chuyển, email và đơn hàng cũ bằng **Anti-Corruption Layer**, **Outbound Ambassador**, **Timeout**, **Retry** có kiểm soát, **Circuit Breaker**, **Semaphore Bulkhead**, **Outbound Email Quota Partitioning** và **Load-Aware Hysteresis Throttling**.

---

## 2. Quá trình Tiến hóa 3 Pha & Các Mốc Phiên bản Chuẩn Hóa

| Mốc phiên bản | Commit SHA (40 ký tự) | Vai trò nghiên cứu & nghiệm thu |
|---|---|---|
| **Baseline A** | `c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8` | Tham chiếu lịch sử đầu Pha 2 trên `main` trước khi hợp nhất nhánh thành viên. |
| **Baseline B (`Before Pha 2`)** | `01c069b13fcbe9352041571d82d69dc78b6e47a6` | Sau hợp nhất chức năng cơ bản, **trước** tối ưu chỉ mục `V4`, cache sản phẩm và hardening khóa đồng bộ. Dùng làm mốc **Before** trên Kaggle CPU. |
| **Candidate C (`After Pha 2`)** | `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` | Bản hoàn chỉnh & đóng băng kiến trúc Pha 2 (Gatekeeper/Gateway, BFF, Cache-Aside, Primary–Replica GTID, Sidecar, Pessimistic Lock & Idempotency). Dùng làm mốc **After** trên Kaggle CPU để cô lập cải tiến Pha 2 khỏi chi phí tính năng mới Pha 3. |
| **Verified Code Freeze Base** | `3195d49d819aecfe6e57582644181daa1324afcc` | Mốc đóng băng logic mã nguồn Pha 3 đã đạt **7/7 GitHub Actions jobs PASS** (`Core CI`: `49104032125`, `Release Integration`: `49104032111`). |
| **Final Release D (Handover HEAD)** | Nhánh `feature/phase3-advanced-architecture` (`git rev-parse HEAD`) | Bản bàn giao cuối bổ sung bộ sơ đồ `D01`–`D15`, công cụ tạo `.env`/dữ liệu demo tái lập, cập nhật bằng chứng CI và trọn bộ 12 tài liệu phân công `docs/handover/`. |

---

## 3. Tóm tắt Chức năng Hiện có (`77` REST Operations + `4` BFF Routes)

- **Khách hàng (`Customer Storefront & Order Lifecycle`)**: Đăng ký, đăng nhập JWT, quản lý hồ sơ & ảnh đại diện Valet Key, duyệt danh mục, tìm kiếm, xem thư viện ảnh sản phẩm, giỏ hàng nguyên tử (`put`/`increment`/`remove`/`clear`), checkout chống trùng `Idempotency-Key`, xem lịch sử/chi tiết đơn hàng qua BFF, báo giá vận chuyển, thanh toán giả lập & đối soát trạng thái `UNKNOWN`, tạo/đối soát vận đơn, hủy đơn an toàn hoàn kho đúng 1 lần và hộp thư thông báo thời gian thực (`🔔`).
- **Quản trị viên (`Admin Operations & Analytics`)**: Dashboard tổng hợp SQL `O(1)` + bảng thống kê **CQRS Read Model Projection** (`Eventual Consistency` kèm nút rebuild nguyên tử), bảng giám sát vận hành BFF (Outbox, DLQ, Job Queues, Circuit Breaker/Bulkhead), CRUD sản phẩm, quản lý thư viện ảnh Valet Key, điều chỉnh tồn kho & phân trang/lọc lịch sử biến động kho, quản lý đơn hàng, nhập đơn hệ thống cũ (`LEG-*`), nộp tác vụ nền Import CSV / Xuất báo cáo CSV (`202 Accepted`), xem lỗi từng dòng CSV, hủy job `QUEUED` và kiểm tra/redrive Dead-Letter Queue.

---

## 4. Bằng chứng Chất lượng & Trạng thái Nghiệm thu Thực tế

### 4.1. Bằng chứng CI & Kiểm thử Tự động đã xác nhận
Trên mốc đóng băng mã nguồn `3195d49d819aecfe6e57582644181daa1324afcc`:
- **GitHub Actions Core CI (`5/5 PASS`)**: [Run `49104032125`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125) (`Backend Quality`, `Frontend Quality`, `Single DB Integration`, `Gateway/BFF/E2E`, `Database Cluster Integration`).
- **GitHub Actions Release Integration (`2/2 PASS`)**: [Run `49104032111`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111) (`Release Dependencies` với MySQL 8.4 + RabbitMQ 4 + Silo S3 thật, và `Release Browser` với 2 API instances + Playwright Pha 3 đầy đủ).
- **Số lượng kiểm thử tự động (không cộng trùng)**:
  - Java Surefire Unit & ArchUnit Tests: **`163/163 PASS`**
  - Java Failsafe Integration & Concurrency Tests: **`90/90 PASS`** (`11/11` mandatory IT suites với `0` skipped)
  - Python Infrastructure, OpenAPI, Docs & Runner Tests: **`65/65` scripts + `14/14` performance PASS**
  - Frontend Node BFF & Idempotency Unit Tests: **`7/7 PASS`**, `tsc --noEmit` & `eslint` & `next build` **PASS**
  - Playwright End-to-End Browser Tests qua Nginx Gateway: **`4/4 PASS`** (`0` skipped)

### 4.2. Ba Cổng Trạng thái Bàn giao Hiện tại

| Cổng đánh giá | Trạng thái hiện tại | Giải thích căn cứ trung thực |
|---|---|---|
| **`CODE_COMPLETE`** | **`YES` (ĐÃ HOÀN TẤT)** | Toàn bộ chức năng nghiệp vụ, 24 mẫu kiến trúc thực thi (+ 1 mẫu `Geode` thiết kế), cơ chế khóa/idempotency/outbox/lease recovery/resilience và bộ công cụ benchmark/demo đã hoàn chỉnh và đóng băng phạm vi. |
| **`RELEASE_VERIFIED`** | **`YES` trên `3195d49d819aecfe6e57582644181daa1324afcc` (`7/7 CI PASS`) · Chờ chạy lại CI trên commit tài liệu bàn giao mới nhất** | Logic ứng dụng đã được xác nhận `7/7` trên GitHub Actions (`49104032125` & `49104032111`). Sau khi Trưởng nhóm push commit bổ sung `docs/handover/` & tiện ích demo, cần xác nhận 2 workflow xanh trên SHA cuối trước khi merge `main`. |
| **`ACADEMIC_ACCEPTANCE_COMPLETE`** | **`NO` (ĐANG CHUYỂN GIAO CHO NHÓM HOÀN TẤT)** | Còn 3 hạng mục học thuật thuộc phần việc của nhóm: (1) Thành viên 2 chạy thực tế `kaggle_load_test.ipynb` trên máy chủ Kaggle CPU (`K01`–`K10`) và xuất biểu đồ; (2) Thành viên 1 hoàn thiện bản trình bày README cuối & bộ Slide; (3) Thành viên 3 diễn tập demo/thuyết trình/phản biện và Trưởng nhóm duyệt merge `main`. |

---

## 5. Sơ đồ Phụ thuộc Công việc Giữa 4 Thành viên

```mermaid
flowchart LR
    M0["M0: Chốt Phiên bản Kỹ thuật\n(Trưởng nhóm Nguyễn Trung Nghĩa)\nPush branch + Xác nhận CI 7/7\n+ Gán tên 3 thành viên"]

    M1["M1: Khung Kiến trúc & Sơ đồ\n(Thành viên 1: Docs & Slide)\nChuẩn hóa mạch kể chuyện 18 slides\n+ Xuất sơ đồ D01..D15"]

    M2["M2: Thực nghiệm Kaggle & Biểu đồ\n(Thành viên 2: Performance)\nChạy Kaggle K01..K10 (B vs C)\n+ Tổng hợp bảng/biểu đồ Pha 2 & Pha 3"]

    M2Demo["Chuẩn bị Demo & Kịch bản Nói\n(Thành viên 3: Presenter & Demo)\nChạy thử 7 Demo + Quay video dự phòng\n+ Ôn 56 câu hỏi phản biện"]

    M3["M3: Hoàn thiện Slide & README Cuối\n(Thành viên 1 nhận số liệu từ Thành viên 2)\nChèn bảng/biểu đồ thật + Chốt lời dẫn"]

    M4["M4: Diễn tập Toàn Nhóm\n(Cả 4 thành viên)\nBấm giờ 15-20 phút + Diễn tập Demo\n+ Hỏi đáp phản biện chéo"]

    M5["M5: Nghiệm thu & Merge main\n(Trưởng nhóm phê duyệt)\nChecklist 11_CHECKLIST_NGHIEM_THU.md\n-> Merge PR -> CI trên main -> Tag Release"]

    M0 --> M1
    M0 --> M2
    M0 --> M2Demo
    M1 --> M3
    M2 -->|"Bàn giao Raw JSON,\nBảng so sánh & Biểu đồ"| M3
    M2 -->|"Giải thích số liệu thực nghiệm"| M2Demo
    M3 --> M4
    M2Demo --> M4
    M4 --> M5
```

---

## 6. Bản Đồ Điều Hướng Nhanh Bộ Tài Liệu Bàn Giao (`docs/handover/`)

| Tệp tài liệu | Dành cho ai | Nội dung cốt lõi |
|---|---|---|
| [`01_PHAN_CONG_CONG_VIEC.md`](01_PHAN_CONG_CONG_VIEC.md) | **Cả nhóm** | Bảng phân công chính thức 4 vai trò, sản phẩm bàn giao, tiêu chí hoàn thành và mốc `M0`–`M5`. |
| [`02_HUONG_DAN_TRUONG_NHOM.md`](02_HUONG_DAN_TRUONG_NHOM.md) | **Trưởng nhóm (Nguyễn Trung Nghĩa)** | Quy trình chốt SHA, push & kiểm tra CI 7/7, tiêu chí review số liệu/slide/demo, tạo PR và merge `main`. |
| [`03_HUONG_DAN_README_SLIDE.md`](03_HUONG_DAN_README_SLIDE.md) | **Thành viên 1 (Docs & Slide)** | Đề cương README cuối 15 mục, kịch bản chi tiết 18 slides và mạch trình bày *Vấn đề → Giải pháp → Bằng chứng → Đánh đổi*. |
| [`04_HUONG_DAN_DO_LUONG.md`](04_HUONG_DAN_DO_LUONG.md) | **Thành viên 2 (Performance)** | Hướng dẫn từng bước chạy Kaggle CPU (`K01`–`K10`), cách đọc/tái sử dụng kết quả local Docker, công thức tính và bộ 8 biểu đồ bắt buộc. |
| [`05_HUONG_DAN_THUYET_TRINH.md`](05_HUONG_DAN_THUYET_TRINH.md) | **Thành viên 3 (Presenter & Demo)** | Lộ trình nghiên cứu 15 chủ đề gắn với mã nguồn thật, cấu trúc bài nói và kịch bản diễn tập/xử lý sự cố. |
| [`06_HUONG_DAN_DEMO.md`](06_HUONG_DAN_DEMO.md) | **Thành viên 3 & Trưởng nhóm** | Runbook vận hành chi tiết 7 kịch bản Demo (`DEMO_BAT_BUOC`, `DEMO_BO_SUNG`, `DEMO_DU_PHONG`) kèm lệnh chuẩn bị, kiểm chứng và khôi phục. |
| [`07_HUONG_DAN_TRIEN_KHAI.md`](07_HUONG_DAN_TRIEN_KHAI.md) | **Cả nhóm** | Hướng dẫn cài đặt từ con số 0 trên máy mới, sinh `.env` an toàn, chạy từng profile Docker Compose và xử lý 10 lỗi thường gặp. |
| [`08_DANH_MUC_BENCHMARK.md`](08_DANH_MUC_BENCHMARK.md) | **Thành viên 2 & Thành viên 1** | Danh mục đầy đủ toàn bộ các bài benchmark (`K01`–`K10`, Locking 54 lượt, `ARCH-0..5`, `BM-P3-01..14`, `F12`) và chính sách tái sử dụng (`EXISTING_VALID_EVIDENCE` vs `KAGGLE_REQUIRED`). |
| [`09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](09_KIEN_TRUC_VA_DESIGN_PATTERNS.md) | **Cả nhóm** | Tài liệu tham chiếu chuyên sâu 29 hạng mục kiến trúc & design patterns gắn trực tiếp với class, test, benchmark và đánh đổi trong dự án. |
| [`10_BO_CAU_HOI_PHAN_BIEN.md`](10_BO_CAU_HOI_PHAN_BIEN.md) | **Thành viên 3 & Cả nhóm** | Bộ **56 câu hỏi phản biện chuyên sâu** chia 8 nhóm kèm câu trả lời ngắn, giải thích kỹ thuật và file/test minh chứng. |
| [`11_CHECKLIST_NGHIEM_THU.md`](11_CHECKLIST_NGHIEM_THU.md) | **Trưởng nhóm & Cả nhóm** | Checklist kiểm tra lần cuối 5 mảng (Kỹ thuật, Đo lường, Tài liệu, Bảo vệ, Release) trước khi nộp bài và lên hội đồng. |
| [`../diagrams/README.md`](../diagrams/README.md) | **Thành viên 1 & Thành viên 3** | Trọn bộ **15 sơ đồ kiến trúc & tuần tự Mermaid (`D01`–`D15`)** sẵn sàng nhúng hoặc xuất SVG/PNG cho slide. |
