# Gói Sản Phẩm Trình Bày & Bảo Vệ Đồ Án — Thành Viên 1 (`Store KTPM`)

Thư mục này chứa trọn bộ sản phẩm bàn giao của **Thành viên 1 (Documentation & Presentation Designer)** theo đúng yêu cầu tại [`../phan-cong/TV1_README_NOI_DUNG_SLIDE.md`](../phan-cong/TV1_README_NOI_DUNG_SLIDE.md) và [`../handover/03_HUONG_DAN_README_SLIDE.md`](../handover/03_HUONG_DAN_README_SLIDE.md).

---

## 1. Danh mục Sản phẩm Bàn giao

| Sản phẩm | Đường dẫn | Mô tả chi tiết |
|---|---|---|
| **Báo cáo tổng hợp gốc (15 mục)** | [`../../README.md`](../../README.md) | Đầy đủ 15 mục chuẩn, nhúng sơ đồ `D02`/`D04`, bảng 24+1 Design Patterns, kiểm thử `CI 7/7`, số đo thật + ô giữ chỗ Kaggle `K01`–`K10`, 4 giới hạn trung thực. |
| **Slide PowerPoint chỉnh sửa được (`.pptx`)** | [`Store_KTPM_Bao_Ve_Kien_Truc.pptx`](Store_KTPM_Bao_Ve_Kien_Truc.pptx) | **Đúng khung `18` trang (`Slide 1` → `18`)** theo Mục 5.2 [`TV1_README_NOI_DUNG_SLIDE.md`](../phan-cong/TV1_README_NOI_DUNG_SLIDE.md) trên mẫu chuẩn Trường ĐH Công nghệ – ĐHQGHN (UET), tích hợp sẵn **Speaker Notes** trong đủ `18/18` slide. |
| **Slide bản xuất cố định (`.pdf`)** | [`Store_KTPM_Bao_Ve_Kien_Truc.pdf`](Store_KTPM_Bao_Ve_Kien_Truc.pdf) | Bản xuất `.pdf` cố định **đúng `18` trang** 16:9 chuẩn mẫu UET phòng lỗi font trên máy chiếu. |
| **Văn bản Lời dẫn Thuyết trình** | [`LOI_DAN_THUYET_TRINH.md`](LOI_DAN_THUYET_TRINH.md) | Lời dẫn chi tiết cho đúng `18` slide (`1` → `18`), bám sát mạch **7 bước bắt buộc** trên Slide 7–15, phân bổ `15–17 phút` cho **Thành viên 3**. |
| **Bảng Đối chiếu Nguồn Số liệu** | [`BANG_DOI_CHIEU_NGUON_SO_LIEU.md`](BANG_DOI_CHIEU_NGUON_SO_LIEU.md) | Truy xuất từng con số trên Slide về tệp JSON/Markdown, Commit SHA 40 ký tự và SHA-256 LF trong [`../phase3/evidence-manifest.json`](../phase3/evidence-manifest.json). |
| **Thư mục Sơ đồ đã xuất (`12` SVG + `12` PNG)** | `diagrams/` | Gồm `D01`, `D02`, `D03`, `D04`, `D05`, `D06`, `D07`, `D10`, `D11`, `D12`, `D13`, `D14` định dạng vector `.svg` và `.png` độ phân giải cao (`2x`, phong cách Enterprise Architecture Blueprint UML). |
| **Thư mục Biểu đồ Thực nghiệm (`4` PNG 300-DPI)** | `charts/` | Sinh trực tiếp từ số liệu thật: `chart_locking_54.png`, `chart_async_pipeline.png`, `chart_resilience_protection.png`, `chart_scaling_cqrs.png`. |

---

## 2. Lưu ý Phối hợp Với Thành viên 2, Thành viên 3 & Trưởng nhóm

1. **Ghép số liệu Kaggle `K01`–`K10` từ Thành viên 2 (Mốc M2 → M3)**:
   - Hiện tại **Slide 10**, **Slide 16** và **Mục 12.1 của `README.md`** đã tạo sẵn khung chờ `[CHỜ BẢNG/BIỂU ĐỒ KAGGLE K01–K10 TỪ TV2]` (tuyệt đối không điền số ước lượng).
   - Ngay khi Thành viên 2 hoàn tất `performance/results/kaggle_phase2/ab_comparison_raw.json` và 8 biểu đồ, chỉ cần chèn trực tiếp vào 2 khung trên và cập nhật lại bản `.pdf`.
2. **Chốt họ tên 4 thành viên (Trưởng nhóm)**:
   - Cập nhật tên 3 thành viên còn lại trên **Slide 1**, **Mục 15 của `README.md`** và [`../handover/01_PHAN_CONG_CONG_VIEC.md`](../handover/01_PHAN_CONG_CONG_VIEC.md).
3. **Luyện tập thuyết trình & Live Demo (Thành viên 3)**:
   - Dùng [`LOI_DAN_THUYET_TRINH.md`](LOI_DAN_THUYET_TRINH.md) kết hợp [`../handover/06_HUONG_DAN_DEMO.md`](../handover/06_HUONG_DAN_DEMO.md) để khớp nhịp chuyển giữa **Slide 17** và 4 kịch bản Demo bắt buộc (`Demo 1, 3, 4, 5`).
   - Tra cứu nhanh [`BANG_DOI_CHIEU_NGUON_SO_LIEU.md`](BANG_DOI_CHIEU_NGUON_SO_LIEU.md) và sơ đồ `D13` (`diagrams/D13_job_lease_lifecycle.png`) khi giảng viên hỏi sâu trong phần phản biện.
