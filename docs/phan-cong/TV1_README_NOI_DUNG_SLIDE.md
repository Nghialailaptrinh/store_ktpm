# BẢN GIAO VIỆC ĐỘC LẬP — THÀNH VIÊN 1: README, NỘI DUNG THUYẾT TRÌNH, SƠ ĐỒ & SLIDE

- **Vai trò**: Phụ trách nội dung báo cáo tổng hợp (`README.md`), sơ đồ trình bày, thiết kế Slide và lời dẫn thuyết trình.
- **Thành viên phụ trách**: *[Chờ trưởng nhóm phân công]*
- **Trưởng nhóm kiểm duyệt**: Nguyễn Trung Nghĩa
- **Nhánh làm việc**: `feature/phase3-advanced-architecture`
- **Thời hạn bàn giao**: *[Chờ trưởng nhóm điền theo lịch bảo vệ]*

> **Phạm vi công việc**: Toàn bộ mã nguồn Backend/Frontend đã hoàn tất và đóng băng (`CI 7/7 PASS`). Bạn **không** phải viết thêm tính năng code và **không** phải đọc toàn bộ repository — chỉ cần sử dụng đúng các tài liệu được chọn lọc trong bản giao việc này để hoàn thành phần việc của mình.

---

## 1. Mục tiêu công việc

Chuyển hóa hệ thống kỹ thuật **Store KTPM** thành một câu chuyện tiến hóa kiến trúc rõ ràng, thuyết phục cho giảng viên môn **Kiến trúc phần mềm (ThS. Trần Mạnh Cường)**:
- Làm rõ quá trình phát triển từ **kiến trúc ban đầu** → **kiến trúc tối ưu nhất quán & chịu tải (Pha 2)** → **kiến trúc bất đồng bộ, chịu lỗi & mở rộng (Pha 3)**.
- Giải thích được **vấn đề thực tế nào** dẫn tới từng quyết định thiết kế, **cơ chế hoạt động** trong dự án, **bằng chứng thực nghiệm định lượng** và **chi phí đánh đổi (trade-offs)**.
- **Tuyệt đối tránh 2 lỗi phổ biến**: (1) biến bài báo cáo thành buổi giới thiệu chức năng CRUD của một website bán hàng thông thường; (2) liệt kê định nghĩa Design Pattern theo sách giáo khoa mà không gắn với mã nguồn và số liệu của nhóm.

---

## 2. Công việc cụ thể

### 2.1. Công việc bắt buộc
1. **Tìm hiểu mạch kiến trúc dự án** qua 7 tài liệu nguồn được chọn lọc tại Mục 4.
2. **Biên tập hoàn chỉnh [`README.md`](../../README.md)** ở thư mục gốc theo cấu trúc 15 mục chuẩn (tận dụng nội dung kỹ thuật đang chính xác, không làm gãy liên kết).
3. **Chọn lọc và xuất 5–7 sơ đồ cốt lõi** từ bộ `D01`–`D15` sang định dạng ảnh sắc nét (`SVG`/`PNG`) để nhúng vào Slide và báo cáo.
4. **Thiết kế bộ Slide bảo vệ (15–18 slides)** theo khung hướng dẫn tại Mục 5.2 (tạo sẵn khung chờ cho các bảng số liệu Kaggle đang được Thành viên 2 đo).
5. **Soạn văn bản lời dẫn thuyết trình** tương ứng từng slide theo mạch phân tích 7 bước để bàn giao cho Thành viên 3.
6. **Cập nhật số liệu & biểu đồ thật** ngay khi Thành viên 2 bàn giao, kiểm tra tự động liên kết Markdown trước khi nộp Trưởng nhóm duyệt.

### 2.2. Công việc bổ sung (khuyến khích nếu còn thời gian)
- Chuẩn bị thêm **2–3 slide phụ lục (Appendix)** đặt cuối file trình chiếu (ví dụ: sơ đồ `D13` chi tiết máy trạng thái Lease/Fencing `V11` của Background Job và tóm tắt thiết kế đa vùng `Geode` ở mức `DESIGN_ONLY`) để bật nhanh khi giảng viên hỏi sâu.

---

## 3. Thứ tự thực hiện (Bắt đầu ngay — không chờ Thành viên 2 đo xong)

1. **Bước 1 — Đọc tài liệu nguồn chọn lọc**: Nắm bức tranh 3 pha, các vấn đề race condition/hiệu năng/chịu lỗi và danh mục số liệu đã có sẵn.
2. **Bước 2 — Xuất bộ sơ đồ trọng tâm (`5–7` sơ đồ)**: Lấy mã Mermaid từ `docs/diagrams/` xuất ra `SVG`/`PNG` độ phân giải cao.
3. **Bước 3 — Dựng khung `README.md` và bộ 18 Slides + Lời dẫn**: Điền ngay các số liệu thực nghiệm Docker/MySQL đã khóa sổ (`Locking 54 lượt`, `ARCH-0..5`, `BM-P3-01..14`, `F12`); đặt ô giữ chỗ rõ ràng `[CHỜ BẢNG/BIỂU ĐỒ KAGGLE K01–K10 TỪ TV2]` tại vị trí đối chứng Before/After Pha 2.
4. **Bước 4 — Ghép số liệu từ Thành viên 2**: Đưa bảng kết quả Kaggle `K01`–`K10` và 8 biểu đồ chính thức vào `README.md` và Slide, đối chiếu lại nhận xét đánh đổi (không tự giả định kết quả trước khi có số đo thật).
5. **Bước 5 — Tự kiểm tra & Bàn giao**: Chạy lệnh kiểm tra link tự động, xuất bản `.pdf` của Slide, chuyển Slide + lời dẫn cho Thành viên 3 luyện tập và gửi Trưởng nhóm kiểm duyệt.

---

## 4. Tài liệu và công cụ cần sử dụng

| Tài liệu / Công cụ | Bạn cần lấy thông tin gì từ đây? |
|---|---|
| [`../handover/00_TONG_QUAN_VA_TIEN_DO.md`](../handover/00_TONG_QUAN_VA_TIEN_DO.md) | Bức tranh tổng thể 3 pha, 5 mục tiêu kỹ thuật, bảng các mốc commit SHA chuẩn (`Baseline A`, `B`, `C`, `3195d49`) và số lượng test đã PASS (`CI 7/7`). |
| [`../cong_viec_can_lam.md`](../cong_viec_can_lam.md) & [`../phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md) | Danh sách 16 yêu cầu gốc của Pha 2, kế hoạch thực thi SQL `EXPLAIN ANALYZE` trên MySQL 8.4 và bằng chứng nghiệm thu Baseline Pha 2 (`f0ee1065...`). |
| [`../phase3/architecture.md`](../phase3/architecture.md) | Kiến trúc trước/sau Pha 3, phân tầng Clean Architecture, chuỗi migration `V1`–`V11`, giao thức Background Job lease/fencing, đánh đổi kiến trúc và thiết kế `Geode` (`DESIGN_ONLY`). |
| [`../phase3/pattern-traceability.md`](../phase3/pattern-traceability.md) & [`../handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](../handover/09_KIEN_TRUC_VA_DESIGN_PATTERNS.md) | Ánh xạ từng Design Pattern với vấn đề thực tế, class triển khai, bài test, thực nghiệm và giới hạn trung thực để viết Slide 7–15 không bị lý thuyết suông. |
| [`../diagrams/README.md`](../diagrams/README.md) | Danh mục 15 sơ đồ Mermaid chuẩn hóa (`D01`–`D15`) và hướng dẫn xuất sang `SVG`/`PNG` bằng Mermaid Live Editor (`2x–3x`). |
| [`../phase3/release-acceptance.md`](../phase3/release-acceptance.md) & [`../phase3/benchmark-results.md`](../phase3/benchmark-results.md) | Bảng kiểm thử không cộng trùng (`253` Java tests, `79` Python tests, `7` Node tests, `4` Playwright E2E) và số liệu trung vị của 14 bài đo Pha 3 (`BM-P3-01..14`) + `F12`. |
| [`../handover/03_HUONG_DAN_README_SLIDE.md`](../handover/03_HUONG_DAN_README_SLIDE.md) | Tài liệu tham khảo mở rộng khi bạn cần gợi ý câu hỏi dẫn dắt chi tiết cho từng slide. |
| Kiểm tra liên kết tự động | Chạy `python -m unittest scripts.test_docs_and_evidence_links` tại thư mục gốc để đảm bảo mọi đường dẫn tương đối trong `README.md` đều hợp lệ. |

---

## 5. Hướng dẫn thực hiện

### 5.1. Biên tập `README.md` hoàn chỉnh (15 mục)
Biên tập trên nền [`../../README.md`](../../README.md) hiện tại (giữ nguyên các lệnh Docker Compose, lệnh test và đường dẫn tài liệu đang chính xác; những chi tiết sâu dẫn link sang `docs/`):
1. **Giới thiệu đề tài** · 2. **Mục tiêu và yêu cầu** (chức năng & phi chức năng) · 3. **Chức năng hệ thống** (Customer & Admin, `77` REST operations + `4` BFF) · 4. **Các vấn đề của kiến trúc ban đầu** (oversell, đặt trùng, N+1, cộng doanh thu ở client, nghẽn upload/báo cáo, phụ thuộc đối tác ngoài) · 5. **Quá trình cải tiến qua 3 pha** · 6. **Kiến trúc tổng thể** (nhúng sơ đồ `D04`) · 7. **Các quyết định kiến trúc quan trọng** · 8. **Các Design Pattern đã áp dụng** (bảng tóm tắt + link sang `pattern-traceability.md`) · 9. **Công nghệ sử dụng** · 10. **Hướng dẫn triển khai** (giữ các profile chuẩn & `init_local_env.py`) · 11. **Kết quả kiểm thử** (`CI 7/7`, phân rã rõ ràng) · 12. **Kết quả đo lường** (bảng tóm tắt Kaggle Pha 2, Locking, `ARCH-0..5`, Pha 3) · 13. **Kịch bản demo** · 14. **Hạn chế và chi phí đánh đổi** (4 giới hạn trung thực) · 15. **Thành viên và đóng góp** (để khung bảng cho Trưởng nhóm chốt tên).

### 5.2. Thiết kế bộ Slide thuyết trình (15–18 slides)
Ưu tiên đưa **6–7 sơ đồ đắt giá nhất** lên slide chính (`D02`, `D04`, `D05`, `D07`, `D10`, `D11`, `D12` hoặc `D14`), không nhồi chữ kín màn hình:

| Slide | Nội dung cần trình bày | Thông điệp chính | Sơ đồ gợi ý | Số liệu / Bằng chứng cần dùng | Nguồn trong repo |
|---:|---|---|---|---|---|
| **1** | Tên đề tài, môn học, GVHD, danh sách 4 thành viên | Định vị đồ án kiến trúc phần mềm hướng thực nghiệm | — | — | `01_PHAN_CONG_CONG_VIEC.md` |
| **2** | Tổng quan bài toán Store KTPM (Customer & Admin) | Phạm vi nghiệp vụ làm nền để giải bài toán kiến trúc | `D01` (gọn) | `77` REST APIs + `4` BFF, `11` migrations `V1..V11` | `README.md`, `docs/openapi.json` |
| **3** | Vấn đề thực tế & Yêu cầu phi chức năng | Bán hàng tải cao dễ sai tồn kho, trùng đơn, nghẽn phụ thuộc | — | Ưu tiên: `Correctness → Reliability → Performance` | `cong_viec_can_lam.md` |
| **4** | Kiến trúc ban đầu & Các điểm nghẽn | Chỉ dùng CRUD đơn giản sẽ vỡ khi tranh chấp đồng thời | **`D02`** | N+1 đơn hàng, cộng tiền `O(N)` trang ở UI, thiếu khóa giỏ | `phase2-acceptance.md` |
| **5** | Lộ trình tiến hóa kiến trúc qua 3 pha | Mỗi pha giải quyết dứt điểm một lớp vấn đề cụ thể | Timeline 3 khối | Pha 1 (Nghiệp vụ) → Pha 2 (Consistency/Read Scale) → Pha 3 (Async/Resilience) | `00_TONG_QUAN_VA_TIEN_DO.md` |
| **6** | Kiến trúc tổng thể cuối cùng | Modular Monolith ở lõi + các thành phần biên/bất đồng bộ chuyên biệt | **`D04`** | Không tách Microservices sớm, giữ giao dịch ACID trong lõi | `architecture.md` Mục 1.2 |
| **7** | Clean Architecture & Modular Monolith | Tách biệt hoàn toàn Domain thuần Java khỏi hạ tầng | **`D05`** | **`6/6` quy tắc ArchUnit** (`ArchitectureTest`) tự động chặn vi phạm | `ArchitectureTest.java`, `architecture.md` Mục 2 |
| **8** | Concurrency & Chống bán vượt tồn kho (Oversell) | So sánh thực nghiệm 3 cơ chế khóa trên MySQL 8.4 | **`D10`** (nửa đầu) | **54 lượt đo**: Pessimistic Lock đạt `0` oversell, `0` deadlock, p95 ổn định | `locking-db17a42.json`, *[Biểu đồ Khóa TV2]* |
| **9** | Quản lý Transaction & Idempotency | Khóa tồn kho chống oversell; `Idempotency-Key` chống đặt đơn trùng | **`D10`** (đầy đủ) | Thứ tự khóa `CustomerCommandLock -> products (sorted ID)` + SHA-256 fingerprint | `phase2-acceptance.md` YC 2, 6; *[Số liệu K06–K08 TV2]* |
| **10** | Tối ưu Truy vấn SQL & In-Memory Cache-Aside | Composite Index `V4`, batch khử N+1, Single-Flight cache + xóa sau commit | — | `EXPLAIN ANALYZE` MySQL 8.4 + *[Bảng/Biểu đồ Kaggle K01–K05, K10 từ TV2]* | `phase2-acceptance.md` Mục 2.3 |
| **11** | Biên bảo mật: Gatekeeper, API Gateway & BFF | Một cổng `:8080` duy nhất; BFF gom dữ liệu song song nhưng không giữ business rules | `D06` (hoặc cắt từ `D04`) | Chặn `/h2-console`, `/api/internal/*` (`403 JSON`), WAF chỉ `+0.79 ms` P50 (`BM-P3-14`) | `benchmark-results.md`, `ARCH_COMPARISON.md` |
| **12** | MySQL Primary–Replica GTID & Sidecar | Tách `STRONG` (Primary) và `EVENTUAL` (Replica) có giám sát lag/thread | **`D07`** (kèm ý `D15`) | Fail-safe về Primary khi Replica dừng; Sidecar độc lập tiến trình; *[Số liệu ARCH-4,5 TV2]* | `ARCH_SUSTAINED_FULL.md`, `architecture.md` |
| **13** | Transactional Outbox, Pub/Sub & Background Jobs | Ghi Order/Job + Outbox cùng TX; Competing Workers có Lease + `claim_token` fencing `V11` | **`D11`** (kèm máy trạng thái `D13`) | Checkout **`+29.7%` RPS** (`BM-P3-02`), API P95 **`-77.5%`** (`BM-P3-03`), 4 workers **`3.00x`**, Priority **`-60.4%`** chờ | `benchmark-results.md` (`BM-P3-02..05`, `F12`) |
| **14** | Valet Key, Claim Check & CSV Pipeline 5 Trạm | Tách file nhị phân ảnh/CSV sang S3 khỏi API và RabbitMQ | **`D12`** | Giảm **`-92.9%` băng thông API** (`BM-P3-01`); message `< 300B`; CSV 10k dòng nhanh **`26.5x`**, **`-98.4%` SQL** (`BM-P3-06`) | `benchmark-results.md` (`BM-P3-01`, `06`) |
| **15** | ACL, Ambassador, Resilience4j & Throttling | Cô lập đối tác chậm/chết, không giữ DB TX qua mạng, đối soát `UNKNOWN` | **`D14`** | CB giảm **`-95.2%` gọi mạng lỗi** (`BM-P3-07`); Bulkhead **`+67.7%` Core RPS** (`BM-P3-08`); Email **`100%` không dính `429`** (`BM-P3-10`) | `benchmark-results.md` (`BM-P3-07..11`) |
| **16** | Tổng hợp Thực nghiệm, Scaling & CQRS | Bức tranh định lượng tổng thể và điều kiện mở rộng hiệu quả | *[Biểu đồ tổng hợp từ TV2]* | Kaggle `K01..K10` (TV2) + 3 APIs **`2.12x` RPS** ở Nhóm B (`BM-P3-12`) + CQRS Dashboard **`15.18x` RPS**, **`-99.97%` dòng quét** (`BM-P3-13`) | *[Báo cáo TV2]*, `benchmark-results.md` |
| **17** | Kiểm thử Tự động (`CI 7/7`) & Kịch bản Demo | Mọi cam kết kiến trúc đều được bảo vệ bằng kiểm thử hạ tầng thật | — | `CI 7/7 PASS`, `253` Java + `79` Python + `7` Node + `4` Playwright E2E (`0` skipped), 4 Demo sống | `release-acceptance.md` Mục 3 |
| **18** | Đánh đổi, Hạn chế trung thực & Kết luận | Không có kiến trúc miễn phí — hiểu rõ giới hạn kỹ thuật mới là cốt lõi | Bảng Trade-offs | Nêu rõ: chưa có auto-write failover khi Primary chết, multi-container trên 1 host, eventual consistency `~200–520 ms`, `Geode` ở mức thiết kế | `README.md` Mục 7, `architecture.md` Mục 5 |

### 5.3. Quy tắc viết lời dẫn thuyết trình (Bắt buộc cho các Slide 7–15)
Trình bày mỗi giải pháp theo đúng trình tự 7 ý ngắn gọn:
```text
1. Vấn đề thực tế → 2. Hạn chế của cách cũ → 3. Giải pháp lựa chọn → 4. Cơ chế hoạt động
→ 5. Implementation thực tế trong dự án → 6. Kết quả thực nghiệm → 7. Chi phí đánh đổi
```
- **Lưu ý tính trung thực**: Không tuyên bố mọi cải tiến đều làm tăng RPS. Phải giải thích rõ những chỗ chấp nhận đánh đổi (ví dụ: Valet Key thêm bước cấp/xác nhận URL cho file nhỏ để đổi lấy `-92.9%` lưu lượng qua API; chạy 3 API chia chung 3 CPU trên 1 máy ở `BM-P3-12` Nhóm A chậm hơn 1 API do context-switch, chỉ tăng `2.12x` khi cấp thêm CPU/pool ở Nhóm B).

---

## 6. Sản phẩm phải bàn giao

1. **`README.md` hoàn chỉnh** tại thư mục gốc repository (đã qua kiểm tra `test_docs_and_evidence_links.py`).
2. **File Slide hoàn chỉnh** (`.pptx` hoặc liên kết Google Slides có quyền chỉnh sửa cho nhóm) + **Bản xuất `.pdf`** cố định font/bố cục.
3. **Tài liệu lời dẫn thuyết trình** tương ứng từng slide (`1` → `18`).
4. **Thư mục sơ đồ đã xuất (`SVG`/`PNG`)** dùng trong Slide và `README.md`.
5. **Bảng đối chiếu nguồn số liệu** (ghi rõ mỗi con số trên Slide lấy từ tệp báo cáo/JSON nào và commit SHA nào).

---

## 7. Phối hợp với các thành viên khác

- **Với Thành viên 2 (Đo lường)**: Gửi trước danh sách các khung bảng/biểu đồ bạn cần cho Slide 8, 10, 12, 16; nhận gói số liệu Kaggle `K01`–`K10` + 8 biểu đồ để điền vào Slide và `README.md` (tuyệt đối không tự gõ số ước lượng).
- **Với Thành viên 3 (Thuyết trình & Demo)**: Bàn giao sớm khung 18 slides và lời dẫn để Thành viên 3 khớp nhịp chuyển giữa Slide 17 và 4 kịch bản Live Demo; điều chỉnh câu chữ lời dẫn cho tự nhiên khi nói.
- **Với Trưởng nhóm (Nguyễn Trung Nghĩa)**: Gửi duyệt toàn bộ `README.md`, Slide và lời dẫn để kiểm tra độ chính xác kỹ thuật trước khi chốt bản bảo vệ.

---

## 8. Checklist nghiệm thu

- [ ] Đã hiểu quá trình phát triển dự án qua 3 pha.
- [ ] `README.md` đầy đủ 15 mục, đúng implementation thực tế và `test_docs_and_evidence_links.py` đạt `OK`.
- [ ] Slide (15–18 trang) có mạch trình bày rõ ràng, trực quan, không nhồi chữ.
- [ ] Có sơ đồ kiến trúc trước cải tiến (`D02`) và sau cải tiến (`D03`/`D04`) cùng các sơ đồ luồng cốt lõi.
- [ ] Giải thích được lý do sử dụng từng Design Pattern gắn với bài toán thực tế của Store KTPM.
- [ ] Đã tích hợp đầy đủ kết quả thực nghiệm thật (gồm cả số liệu Kaggle từ Thành viên 2).
- [ ] Có phân tích trung thực cả lợi ích lẫn chi phí đánh đổi và giới hạn hệ thống.
- [ ] Có tài liệu lời dẫn thuyết trình khớp từng slide.
- [ ] Đã bàn giao Slide + bản PDF + lời dẫn cho Thành viên 3 luyện tập.
- [ ] Được Trưởng nhóm Nguyễn Trung Nghĩa kiểm duyệt và chấp thuận.
