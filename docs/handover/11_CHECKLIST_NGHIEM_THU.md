# 11 — Checklist Nghiệm Thu Tổng Hợp Trước Khi Nộp Đồ Án & Bảo Vệ

Trưởng nhóm **Nguyễn Trung Nghĩa** cùng 3 thành viên sử dụng bảng kiểm này tại Mốc **M4** và **M5** để xác nhận toàn bộ các cổng chất lượng đã đạt 100% trước khi merge vào `main` và lên hội đồng bảo vệ.

*(Chú giải: `[x]` = Đã hoàn thành & xác minh trong repository; `[ ]` = Phần việc nhóm thực hiện và tích xác nhận trong giai đoạn bàn giao `M0`–`M5`).*

---

## 1. Kỹ Thuật (`Technical & Deployment Gate`)

- [x] Release candidate branch (`feature/phase3-advanced-architecture`) và mốc code freeze (`3195d49d819aecfe6e57582644181daa1324afcc`) đã được xác định rõ.
- [x] Phạm vi chức năng & kiến trúc đã đóng băng (không thêm tính năng hay pattern ngoài phạm vi).
- [x] Không còn lỗi P0/P1 đã biết (đã đóng toàn bộ `F01`..`F13`, lỗi Maven Wrapper Linux và lỗi vòng đời RabbitMQ IT).
- [x] CI đạt `7/7 PASS` trên mốc code freeze `3195d49d819aecfe6e57582644181daa1324afcc` ([Core CI `49104032125`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125) + [Release Integration `49104032111`](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111)).
- [x] Toàn bộ `11/11` Mandatory Integration Test Suites chạy thực tế với `0 skipped`.
- [x] Tệp `.env.example` sạch không chứa mật khẩu thật; có công cụ tạo `.env` tự động [`../../scripts/init_local_env.py`](../../scripts/init_local_env.py) và cấu hình `6/6` Docker Compose profiles hợp lệ.
- [x] Bộ dữ liệu demo tái lập ([`../../scripts/prepare_demo_dataset.py`](../../scripts/prepare_demo_dataset.py) + 2 tệp CSV mẫu trong `scripts/demo/`) đã kiểm chứng chạy thực tế.
- [x] Hướng dẫn triển khai từ đầu ([`07_HUONG_DAN_TRIEN_KHAI.md`](07_HUONG_DAN_TRIEN_KHAI.md)) đầy đủ và chính xác.
- [ ] **Trưởng nhóm xác nhận CI `7/7 PASS` trên commit bàn giao cuối cùng** sau khi push bộ tài liệu `docs/handover/`.

---

## 2. Đo Lường & Thực Nghiệm (`Performance & Evaluation Gate` — Thành viên 2)

- [x] Đóng băng đúng cặp SHA nghiên cứu Pha 2: `Baseline B` (`01c069b13fcbe9352041571d82d69dc78b6e47a6`) vs `Candidate C` (`f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`).
- [x] Runner Kaggle [`../../performance/kaggle_run.py`](../../performance/kaggle_run.py) và notebook [`../../performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb) sẵn sàng (`14/14` unit tests PASS).
- [x] Có sẵn bằng chứng hợp lệ cho: So sánh 3 cơ chế khóa 54 lượt (`locking-db17a42.json`), So sánh kiến trúc `ARCH-0..5`, 14 thực nghiệm Pha 3 (`BM-P3-01..14`) và kiểm chứng hậu kỳ `BM-RELEASE-POSTFIX-F12`.
- [ ] **Chạy thành công Kaggle Quick Smoke** (`--compare-ab --quick`) trên Kaggle CPU Notebook.
- [ ] **Chạy thành công Kaggle Official Benchmark** (`--compare-ab`, warm-up `30s`, đo `60s` × `3` lần lặp, `30` users, `2.000` sản phẩm) trên Kaggle CPU Notebook.
- [ ] Lưu `ab_comparison_raw.json` & `AB_COMPARISON_REPORT.md` vào `performance/results/kaggle_phase2/` và cập nhật SHA-256 trong [`../phase3/evidence-manifest.json`](../phase3/evidence-manifest.json).
- [ ] Thu thập đủ RPS, Biz Ops/s, P50/P95/P99, System Error Rate, Business Rejection 409, CPU/RAM và xác nhận `all_invariants_passed = true` cho `K01`–`K10`.
- [ ] Xuất đầy đủ **8 bộ biểu đồ** (PNG/SVG + mã nguồn sinh biểu đồ có thể chỉnh sửa) theo [`04_HUONG_DAN_DO_LUONG.md`](04_HUONG_DAN_DO_LUONG.md).
- [ ] Hoàn thành bài viết phân tích kết quả & bảng đánh đổi hai chiều gửi Thành viên 1 và Trưởng nhóm.

---

## 3. Tài Liệu & Slide (`Documentation & Slide Gate` — Thành viên 1)

- [x] Trọn bộ **15 sơ đồ kiến trúc & tuần tự (`D01`–`D15`)** khớp mã nguồn tại [`../diagrams/README.md`](../diagrams/README.md).
- [x] Danh mục đối chiếu đầy đủ các Design Patterns tại [`09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](09_KIEN_TRUC_VA_DESIGN_PATTERNS.md) và [`../phase3/pattern-traceability.md`](../phase3/pattern-traceability.md).
- [x] Báo cáo kiểm thử tích hợp & tiêm lỗi tại [`../phase3/integration-and-failure-tests.md`](../phase3/integration-and-failure-tests.md).
- [ ] Biên tập bản `README.md` hoàn chỉnh 15 mục dễ đọc, chèn kết quả Kaggle thật từ Thành viên 2 và kiểm tra `python -m unittest scripts/test_docs_and_evidence_links.py` đạt `OK`.
- [ ] Hoàn thành bộ Slide thuyết trình (~18 trang, kèm bản xuất `.pdf`) theo mạch *Vấn đề → Giải pháp → Số liệu → Đánh đổi*.
- [ ] Hoàn thành lời dẫn thuyết trình chi tiết cho từng slide và chuyển cho Thành viên 3.
- [ ] Ghi đầy đủ danh sách 4 thành viên, đóng góp và 4 giới hạn kiến trúc trung thực trên cả `README.md` lẫn Slide kết luận.

---

## 4. Thuyết Trình, Demo & Phản Biện (`Defense Readiness Gate` — Thành viên 3 & Cả Nhóm)

- [ ] Người thuyết trình hoàn thành lộ trình nghiên cứu 15 chủ đề trong [`05_HUONG_DAN_THUYET_TRINH.md`](05_HUONG_DAN_THUYET_TRINH.md) và hiểu rõ bản chất kiến trúc.
- [ ] Thực hành trơn tru **Demo 1 — Chống Oversell (40 khách / 10 tồn) & Idempotency-Key**.
- [ ] Thực hành trơn tru **Demo 2 — Cụm MySQL Primary–Replica GTID & Fail-safe khi dừng Replica SQL thread** (hoặc sẵn sàng video dự phòng).
- [ ] Thực hành trơn tru **Demo 3 — Upload ảnh trực tiếp lên S3 bằng Valet Key** (chỉ rõ trên DevTools Network).
- [ ] Thực hành trơn tru **Demo 4 — RabbitMQ Pub/Sub Chuông thông báo & Outbox phát bù sau khi pause/unpause broker**.
- [ ] Thực hành trơn tru **Demo 5 — Background Job Import CSV 60 dòng & xem báo lỗi dòng qua 2 Competing Workers**.
- [ ] Thực hành trơn tru **Demo 6 — Circuit Breaker `OPEN` & Đối soát an toàn Payment `UNKNOWN`** (+ **Demo 7 — CQRS Rebuild & Load Balancing**).
- [ ] Đã quay sẵn bộ **Video Demo dự phòng 1080p (`.mp4`)** lưu trên máy thuyết trình và USB dự phòng.
- [ ] Đã ôn tập và vấn đáp chéo bộ **56 câu hỏi phản biện** ([`10_BO_CAU_HOI_PHAN_BIEN.md`](10_BO_CAU_HOI_PHAN_BIEN.md)).
- [ ] Đã diễn tập toàn nhóm bấm giờ khớp khung 15–20 phút tại Mốc **M4**.

---

## 5. Phát Hành Cuối Cùng (`Final Release Gate` — Trưởng Nhóm Nguyễn Trung Nghĩa)

- [ ] Tạo Pull Request từ `feature/phase3-advanced-architecture` vào `main` theo mẫu trong [`02_HUONG_DAN_TRUONG_NHOM.md`](02_HUONG_DAN_TRUONG_NHOM.md).
- [ ] Trưởng nhóm review toàn bộ diff mã nguồn, biểu đồ, số liệu Kaggle, `README.md` và Slide.
- [ ] Cả 7/7 jobs GitHub Actions (`ci.yml` + `release-integration.yml`) báo **PASS** trên commit cuối của Pull Request.
- [ ] Trưởng nhóm chính thức phê duyệt và chọn **Create a merge commit** vào `main` (bảo toàn lịch sử đóng góp commit của các thành viên).
- [ ] Xác nhận toàn bộ `7/7` jobs GitHub Actions trên nhánh `main` báo **PASS**.
- [ ] Gắn tag phát hành (ví dụ `v3.0.0-final`) và nộp sản phẩm bàn giao cho giảng viên.
