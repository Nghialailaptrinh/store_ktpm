# 01 — Phân Công Công Việc Giai Đoạn Hoàn Thiện, Đo Lường & Bảo Vệ Đồ Án

Tài liệu này quy định phạm vi trách nhiệm, đầu vào, sản phẩm bàn giao và tiêu chí nghiệm thu cho từng vai trò trong nhóm **4 thành viên**. Toàn bộ phần phát triển mã nguồn nghiệp vụ và hạ tầng đã hoàn tất (**Đóng băng chức năng — Feature Freeze**); các thành viên **không** tự ý sửa logic backend/frontend khi thực hiện nhiệm vụ của mình.

---

## 1. Bảng Phân Công Tổng Thể (Trưởng Nhóm Điền Tên Thành Viên)

> **Bản giao việc độc lập gửi trực tiếp cho từng thành viên (`docs/phan-cong/`)**: Trưởng nhóm chỉ cần gửi đúng 1 tệp tương ứng cho mỗi thành viên là người đó có thể tự thực hiện trọn vẹn phần việc của mình:
> - **Thành viên 1**: [`../phan-cong/TV1_README_NOI_DUNG_SLIDE.md`](../phan-cong/TV1_README_NOI_DUNG_SLIDE.md)
> - **Thành viên 2**: [`../phan-cong/TV2_DO_LUONG_SO_SANH.md`](../phan-cong/TV2_DO_LUONG_SO_SANH.md)
> - **Thành viên 3**: [`../phan-cong/TV3_THUYET_TRINH_DEMO.md`](../phan-cong/TV3_THUYET_TRINH_DEMO.md)

| Vai trò | Họ và tên phụ trách | Mã SV (điền sau) | Nhiệm vụ trọng tâm | Bản giao việc độc lập & Tài liệu chi tiết |
|---|---|---|---|---|
| **Technical Lead** (Trưởng nhóm) | **Nguyễn Trung Nghĩa** | `24020251` | Quản lý release candidate, xác nhận CI 7/7, kiểm duyệt tính chính xác kỹ thuật của số liệu/slide/demo, phê duyệt & merge `main` | [`02_HUONG_DAN_TRUONG_NHOM.md`](02_HUONG_DAN_TRUONG_NHOM.md) |
| **Thành viên 1 — Documentation & Presentation Designer** | *[Chờ trưởng nhóm phân công]* | *[Điền sau]* | Biên tập `README.md` bản trình bày cuối, thiết kế bộ Slide 18 trang, chuẩn hóa hình ảnh sơ đồ `D01`–`D15` và soạn lời dẫn từng slide | **[`../phan-cong/TV1_README_NOI_DUNG_SLIDE.md`](../phan-cong/TV1_README_NOI_DUNG_SLIDE.md)** · [`03_HUONG_DAN_README_SLIDE.md`](03_HUONG_DAN_README_SLIDE.md) |
| **Thành viên 2 — Performance & Evaluation Engineer** | *[Chờ trưởng nhóm phân công]* | *[Điền sau]* | Thực thi benchmark đối chứng Pha 2 trên **Kaggle CPU (`K01`–`K10`)**, tổng hợp dữ liệu Pha 2 & Pha 3, vẽ 8 bộ biểu đồ và viết phân tích đánh đổi | **[`../phan-cong/TV2_DO_LUONG_SO_SANH.md`](../phan-cong/TV2_DO_LUONG_SO_SANH.md)** · [`04_HUONG_DAN_DO_LUONG.md`](04_HUONG_DAN_DO_LUONG.md) |
| **Thành viên 3 — Presenter & Demo Operator** | *[Chờ trưởng nhóm phân công]* | *[Điền sau]* | Nắm vững mạch kiến trúc toàn hệ thống, vận hành trực tiếp các kịch bản Demo sống, quay video demo dự phòng và chủ trì thuyết trình/phản biện | **[`../phan-cong/TV3_THUYET_TRINH_DEMO.md`](../phan-cong/TV3_THUYET_TRINH_DEMO.md)** · [`05_HUONG_DAN_THUYET_TRINH.md`](05_HUONG_DAN_THUYET_TRINH.md) · [`06_HUONG_DAN_DEMO.md`](06_HUONG_DAN_DEMO.md) |

---

## 2. Các Mốc Tiến Độ Chung (`M0` → `M5`)

*(Trưởng nhóm điền ngày/giờ cụ thể sau khi có lịch bảo vệ chính thức của bộ môn)*:

| Mã mốc | Tên mốc | Ngày dự kiến | Điều kiện hoàn thành mốc | Người chịu trách nhiệm chính |
|---|---|---|---|---|
| **M0** | **Chốt phiên bản kỹ thuật** | `[____/____/2026]` | Push nhánh `feature/phase3-advanced-architecture`, xác nhận CI `7/7 PASS`, phân công tên cho 3 vai trò còn lại. | Nguyễn Trung Nghĩa |
| **M1** | **Hoàn thành khung kiến trúc sơ bộ** | `[____/____/2026]` | Chốt bố cục 18 slides, xuất xong bộ sơ đồ `D01`–`D15` sang SVG/PNG và khung nháp `README.md` (chừa ô điền số liệu Kaggle). | Thành viên 1 |
| **M2** | **Hoàn thành thực nghiệm & dựng môi trường Demo** | `[____/____/2026]` | Thành viên 2 chạy xong Kaggle CPU `K01`–`K10` (`3` lần lặp), commit raw JSON + báo cáo + 8 biểu đồ; Thành viên 3 chạy thành công các Demo bắt buộc trên máy thuyết trình. | Thành viên 2 & Thành viên 3 |
| **M3** | **Hoàn thành Slide, README & Video dự phòng** | `[____/____/2026]` | Nhúng toàn bộ bảng/biểu đồ số liệu thật vào Slide & `README.md`; hoàn tất lời dẫn thuyết trình và video quay màn hình các Demo bắt buộc. | Thành viên 1 & Thành viên 3 |
| **M4** | **Diễn tập thuyết trình & phản biện chéo** | `[____/____/2026]` | Cả nhóm diễn tập khớp thời lượng (15–20 phút), chuyển mạch mượt giữa Slide ↔ Live Demo / Video, hỏi đáp thử tối thiểu 25 câu trong bộ phản biện. | Cả 4 thành viên |
| **M5** | **Nghiệm thu cuối & bàn giao trên `main`** | `[____/____/2026]` | Hoàn thành 100% [`11_CHECKLIST_NGHIEM_THU.md`](11_CHECKLIST_NGHIEM_THU.md), Trưởng nhóm duyệt PR, merge vào `main`, xác nhận CI `7/7` trên `main` và gắn tag phát hành. | Nguyễn Trung Nghĩa |

---

## 3. Đặc Tả Chi Tiết Từng Vai Trò

### 3.1. Vai trò 0 — Technical Lead (`Nguyễn Trung Nghĩa`)
- **Mục tiêu**: Đảm bảo tính toàn vẹn kỹ thuật của toàn bộ sản phẩm bàn giao; không để bất kỳ sai lệch nào giữa mã nguồn thực tế, số liệu đo lường và nội dung trình bày trên slide/README.
- **Công việc bắt buộc**:
  1. Đẩy nhánh `feature/phase3-advanced-architecture` lên GitHub, xác nhận cả 2 workflows (`ci.yml` 5 jobs + `release-integration.yml` 2 jobs) đạt `7/7 PASS` trên SHA bàn giao.
  2. Điền tên 3 thành viên vào bảng Mục 1 của tệp này và phổ biến mốc `M0`–`M5`.
  3. Kiểm duyệt tệp `ab_comparison_raw.json` và `AB_COMPARISON_REPORT.md` do Thành viên 2 chạy từ Kaggle (kiểm tra đúng SHA `Baseline B` vs `Candidate C`, `all_invariants_passed = true`).
  4. Kiểm duyệt `README.md` và Slide của Thành viên 1 (đặc biệt kiểm tra không phóng đại giới hạn High Availability, Geode hay Exactly-Once).
  5. Phối hợp cùng Thành viên 3 xử lý các câu hỏi phản biện chuyên sâu về khóa MySQL, Outbox fencing, Lease recovery và Resilience4j.
  6. Tạo Pull Request, phê duyệt merge vào `main` và kiểm tra CI sau merge.
- **Tài liệu cần đọc**: [`00_TONG_QUAN_VA_TIEN_DO.md`](00_TONG_QUAN_VA_TIEN_DO.md), [`02_HUONG_DAN_TRUONG_NHOM.md`](02_HUONG_DAN_TRUONG_NHOM.md), [`11_CHECKLIST_NGHIEM_THU.md`](11_CHECKLIST_NGHIEM_THU.md), [`../phase3/release-acceptance.md`](../phase3/release-acceptance.md).
- **Sản phẩm bàn giao**: Release Candidate SHA xanh `7/7` CI, biên bản review PR, nhánh `main` sạch kèm release tag.

---

### 3.2. Vai trò 1 — Documentation & Presentation Designer (`Thành viên 1`)
- **Mục tiêu**: Chuyển hóa toàn bộ hệ thống kỹ thuật và số liệu thực nghiệm thành một câu chuyện kiến trúc mạch lạc, trực quan, dễ theo dõi cho giảng viên và hội đồng trong 15–20 phút.
- **Công việc bắt buộc**:
  1. Đọc hiểu tiến hóa kiến trúc Pha 1 → Pha 2 → Pha 3 và xuất các sơ đồ cần dùng từ [`../diagrams/`](../diagrams/README.md) sang định dạng SVG/PNG sắc nét.
  2. Biên tập `README.md` hoàn chỉnh theo cấu trúc 15 mục chuẩn tại [`03_HUONG_DAN_README_SLIDE.md`](03_HUONG_DAN_README_SLIDE.md) (giữ nguyên độ chính xác của các lệnh triển khai/kiểm thử hiện có, không làm hỏng relative links).
  3. Thiết kế bộ Slide bảo vệ (~18 slides) bám sát mạch: *Vấn đề → Hạn chế kiến trúc cũ → Quyết định thiết kế → Cơ chế → Implementation → Bằng chứng thực nghiệm → Đánh đổi*.
  4. Soạn thảo tài liệu lời dẫn thuyết trình tương ứng từng slide để bàn giao cho Thành viên 3.
  5. Chạy `python -m unittest scripts/test_docs_and_evidence_links.py` để chắc chắn `0` liên kết Markdown bị gãy sau khi sửa `README.md`.
- **Tài liệu cần đọc**: [`00_TONG_QUAN_VA_TIEN_DO.md`](00_TONG_QUAN_VA_TIEN_DO.md), [`03_HUONG_DAN_README_SLIDE.md`](03_HUONG_DAN_README_SLIDE.md), [`09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](09_KIEN_TRUC_VA_DESIGN_PATTERNS.md), [`../diagrams/README.md`](../diagrams/README.md), [`../phase3/architecture.md`](../phase3/architecture.md), [`../phase3/pattern-traceability.md`](../phase3/pattern-traceability.md).
- **File cần sử dụng**: `README.md`, `docs/diagrams/*.md`, biểu đồ & bảng tổng hợp từ Thành viên 2.
- **Sản phẩm bàn giao**:
  - `README.md` bản hoàn chỉnh (commit trên nhánh chung hoặc nhánh con gửi PR cho Trưởng nhóm).
  - Bộ Slide thuyết trình (`.pptx` hoặc link Google Slides + bản xuất `.pdf`).
  - Bản lời dẫn theo từng slide + danh mục nguồn số liệu đối chiếu.
- **Tiêu chí hoàn thành**: Mọi biểu đồ và con số trên slide đều chỉ rõ nguồn tệp JSON/báo cáo; không có slide chép định nghĩa lý thuyết suông; `test_docs_and_evidence_links.py` PASS `100%`.
- **Quan hệ phụ thuộc & người nhận**: Khởi tạo khung ngay sau **M0**; nhận biểu đồ/số liệu Kaggle từ **Thành viên 2** ở **M2**; bàn giao Slide + lời dẫn cho **Thành viên 3** và **Trưởng nhóm** ở **M3**.

---

### 3.3. Vai trò 2 — Performance & Evaluation Engineer (`Thành viên 2`)
- **Mục tiêu**: Hoàn tất mảnh ghép thực nghiệm đối chứng Pha 2 trên máy chủ **Kaggle CPU (`K01`–`K10`)**, tổng hợp toàn bộ bằng chứng đo lường Pha 2 & Pha 3, trực quan hóa thành biểu đồ chuẩn học thuật và phân tích trung thực cả chiều tăng lẫn chiều đánh đổi hiệu năng.
- **Công việc bắt buộc**:
  1. Tạo phiên Kaggle Notebook CPU (Internet ON), tải [`../../performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb) lên chạy bước `--quick` kiểm tra môi trường, sau đó chạy lệnh chính thức `--compare-ab` (`30s` warm-up, `60s` đo × `3` lần lặp, `30` users, `2.000` sản phẩm) so sánh `Baseline B` (`01c069b13fcbe9352041571d82d69dc78b6e47a6`) với `Candidate C` (`f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`).
  2. Tải gói kết quả từ Kaggle về lưu đúng vào `performance/results/kaggle_phase2/` (`ab_comparison_raw.json`, `AB_COMPARISON_REPORT.md`), cập nhật mã băm SHA-256 LF trong `docs/phase3/evidence-manifest.json` và trạng thái Yêu cầu 14 trong `docs/phase2/phase2-acceptance.md`.
  3. Tổng hợp số liệu từ các bộ thực nghiệm hợp lệ đã có sẵn (`EXISTING_VALID_EVIDENCE` trong [`08_DANH_MUC_BENCHMARK.md`](08_DANH_MUC_BENCHMARK.md)): 54 lượt so sánh khóa tồn kho (`locking-db17a42.json`), 6 mô hình `ARCH-0..ARCH-5`, 14 bài thực nghiệm Pha 3 (`BM-P3-01..14`) và bài hậu kỳ `BM-RELEASE-POSTFIX-F12`.
  4. Xây dựng **8 bộ biểu đồ bắt buộc** (PNG/SVG + mã nguồn Python/Excel sinh biểu đồ có thể chỉnh sửa) và bảng phân tích đánh đổi theo mẫu trong [`04_HUONG_DAN_DO_LUONG.md`](04_HUONG_DAN_DO_LUONG.md).
- **Tài liệu cần đọc**: [`00_TONG_QUAN_VA_TIEN_DO.md`](00_TONG_QUAN_VA_TIEN_DO.md), [`04_HUONG_DAN_DO_LUONG.md`](04_HUONG_DAN_DO_LUONG.md), [`08_DANH_MUC_BENCHMARK.md`](08_DANH_MUC_BENCHMARK.md), [`../phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md), [`../phase3/benchmark-results.md`](../phase3/benchmark-results.md).
- **File cần sử dụng**: `performance/kaggle_load_test.ipynb`, `performance/kaggle_run.py`, `performance/hotspot_locustfile.py`, `performance/results/release/*`, `performance/results/arch_models/*`, `docs/phase3/evidence-manifest.json`.
- **Sản phẩm bàn giao**:
  - `performance/results/kaggle_phase2/ab_comparison_raw.json` & `AB_COMPARISON_REPORT.md`
  - Thư mục biểu đồ `performance/results/kaggle_phase2/charts/` (PNG/SVG + script vẽ biểu đồ)
  - Bảng tổng hợp so sánh & phân tích đánh đổi gửi cho Thành viên 1 và Trưởng nhóm.
- **Tiêu chí hoàn thành**: `all_invariants_passed = true` trên mọi lần lặp Kaggle; không gán `0` cho metric `NOT_AVAILABLE`; mọi biểu đồ ghi rõ đơn vị, môi trường, số lần lặp (median) và commit SHA.
- **Quan hệ phụ thuộc & người nhận**: Bắt đầu ngay sau **M0**; bàn giao dữ liệu & biểu đồ cho **Thành viên 1** (đưa vào Slide/README) và **Thành viên 3** (nắm số liệu trả lời phản biện) tại mốc **M2**.

---

### 3.4. Vai trò 3 — Presenter & Demo Operator (`Thành viên 3`)
- **Mục tiêu**: Trình bày mạch lạc câu chuyện kỹ thuật của nhóm, điều khiển mượt mà các kịch bản Demo trực tiếp trên Docker thật (kèm phương án dự phòng tức thì) và trả lời thuyết phục các câu hỏi phản biện của giảng viên.
- **Công việc bắt buộc**:
  1. Cài đặt môi trường local theo [`07_HUONG_DAN_TRIEN_KHAI.md`](07_HUONG_DAN_TRIEN_KHAI.md), chạy `python scripts/init_local_env.py` và `python scripts/prepare_demo_dataset.py seed` để dựng sẵn môi trường demo chuẩn trên máy mang đi bảo vệ.
  2. Nghiên cứu hệ thống theo lộ trình 15 chủ đề trong [`05_HUONG_DAN_THUYET_TRINH.md`](05_HUONG_DAN_THUYET_TRINH.md) (đọc code các lớp trọng tâm để hiểu thật bản chất, không học vẹt slide).
  3. Thực hành thành thạo các kịch bản Demo trong [`06_HUONG_DAN_DEMO.md`](06_HUONG_DAN_DEMO.md) (tối thiểu toàn bộ nhóm `DEMO_BAT_BUOC`) và **quay sẵn video dự phòng độ phân giải 1080p** cho từng demo.
  4. Ôn luyện kỹ **56 câu hỏi phản biện** trong [`10_BO_CAU_HOI_PHAN_BIEN.md`](10_BO_CAU_HOI_PHAN_BIEN.md) và thống nhất tín hiệu phối hợp với Trưởng nhóm cho các câu hỏi đi sâu vào chi tiết SQL/code.
- **Tài liệu cần đọc**: [`00_TONG_QUAN_VA_TIEN_DO.md`](00_TONG_QUAN_VA_TIEN_DO.md), [`05_HUONG_DAN_THUYET_TRINH.md`](05_HUONG_DAN_THUYET_TRINH.md), [`06_HUONG_DAN_DEMO.md`](06_HUONG_DAN_DEMO.md), [`07_HUONG_DAN_TRIEN_KHAI.md`](07_HUONG_DAN_TRIEN_KHAI.md), [`09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](09_KIEN_TRUC_VA_DESIGN_PATTERNS.md), [`10_BO_CAU_HOI_PHAN_BIEN.md`](10_BO_CAU_HOI_PHAN_BIEN.md).
- **File cần sử dụng**: `scripts/init_local_env.py`, `scripts/prepare_demo_dataset.py`, `scripts/demo/sample_products_import_60.csv`, `compose*.yaml`, bộ Slide từ Thành viên 1.
- **Sản phẩm bàn giao**:
  - Kịch bản bấm giờ thuyết trình 15–20 phút đã khớp thực tế.
  - Môi trường Docker đã pull/build sẵn toàn bộ image trên máy demo + video demo dự phòng `.mp4`.
  - Bản phân vai trả lời phản biện đã diễn tập cùng Trưởng nhóm tại mốc **M4**.
- **Tiêu chí hoàn thành**: Thực hiện trơn tru các Demo bắt buộc không cần tra cứu lúng túng; chuyển sang phương án dự phòng trong `< 15 giây` nếu mạng/Docker trục trặc; trả lời đúng bản chất kiến trúc và đánh đổi thực tế của dự án.
