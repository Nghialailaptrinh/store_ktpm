# 02 — Hướng Dẫn Dành Cho Trưởng Nhóm (`Nguyễn Trung Nghĩa`)

Tài liệu này là sổ tay điều hành kỹ thuật và kiểm duyệt phát hành dành riêng cho **Trưởng nhóm Nguyễn Trung Nghĩa** từ thời điểm chốt mã nguồn (**M0**) đến khi merge vào `main` và hoàn tất bảo vệ đồ án (**M5**). Nguyên tắc cốt lõi: **kiểm duyệt chặt chẽ dựa trên bằng chứng, không làm thay phần việc đã giao cho 3 thành viên còn lại**.

---

## 1. Quy Trình Chốt Release Candidate & Xác Nhận CI 7/7 (`Mốc M0`)

### Bước 1.1 — Kiểm tra trạng thái Git và tính toàn vẹn cục bộ
```powershell
Set-Location D:\store_ktpm
git status
git branch --show-current
git rev-parse HEAD
git log -5 --oneline

# Kiểm tra nhanh toàn bộ hợp đồng OpenAPI, liên kết Markdown, Evidence Manifest & Runner tests
python -m unittest discover -s scripts -p "test_*.py"
python -m unittest discover -s performance -p "test_*.py"
```

### Bước 1.2 — Đẩy nhánh phát triển lên GitHub và xác nhận 7/7 CI Jobs
```powershell
git push -u origin feature/phase3-advanced-architecture
```
Mở tab **Actions** tại `https://github.com/Nghialailaptrinh/store_ktpm/actions` và xác nhận **cả 2 workflows trên cùng một commit SHA mới nhất** đều báo xanh (**7/7 PASS**):
1. **Workflow 1 — `Verify architecture, Gateway/BFF, and MySQL Cluster` (`.github/workflows/ci.yml` — 5 jobs)**:
   - `backend-quality`
   - `frontend-quality`
   - `single-db-integration`
   - `gateway-bff-e2e`
   - `db-cluster-integration`
2. **Workflow 2 — `Release integration` (`.github/workflows/release-integration.yml` — 2 jobs)**:
   - `dependencies` (MySQL 8.4 + RabbitMQ 4 + Silo S3 thật, `0` skipped trên `11/11` mandatory IT suites)
   - `browser` (2 API instances concurrent payment + Full Playwright Phase 3 E2E `4/4 PASS`)

### Bước 1.3 — Khóa các mốc SHA nghiên cứu và phân công nhóm
- Xác nhận không ai sửa đổi hoặc rebase các mốc cố định:
  - **Baseline A**: `c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8`
  - **Baseline B (Before Pha 2)**: `01c069b13fcbe9352041571d82d69dc78b6e47a6`
  - **Candidate C (After Pha 2)**: `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`
  - **Final Release D**: SHA mới nhất trên `feature/phase3-advanced-architecture` đã xanh `7/7` CI.
- Điền họ tên, mã sinh viên và ngày dự kiến `M0`–`M5` vào [`01_PHAN_CONG_CONG_VIEC.md`](01_PHAN_CONG_CONG_VIEC.md), sau đó gửi link thư mục `docs/handover/` cho cả nhóm.

---

## 2. Hướng Dẫn Kiểm Duyệt Sản Phẩm Của Từng Thành Viên

### 2.1. Kiểm duyệt Kết quả Đo lường của Thành viên 2 (`Mốc M2`)
Khi Thành viên 2 gửi Pull Request / nhánh chứa kết quả Kaggle CPU và biểu đồ, Trưởng nhóm kiểm tra 6 điểm bắt buộc:
1. **Đúng cặp SHA đối chứng Pha 2**: Mở `performance/results/kaggle_phase2/ab_comparison_raw.json`, kiểm tra:
   - `baselines.before_B.commit_sha == "01c069b13fcbe9352041571d82d69dc78b6e47a6"`
   - `baselines.after_C.commit_sha == "f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4"`
   - `experimental_parameters.mode_tier == "OFFICIAL_KAGGLE_PHASE2_AB"` (`repetitions >= 3`, `warmup_seconds >= 30`, `measure_seconds >= 60`, `catalog_products == 2000`, `users == 30`, `total_connection_budget == 20`).
2. **Toàn vẹn dữ liệu sau tải**: Mọi workload `K01`..`K10_WARM` ở cả hai baseline đều có `all_invariants_passed: true` (`negative_stock_products == 0`, `duplicate_order_codes == 0`, `stock_movement_conservation_mismatches == 0`).
3. **Tính trung thực của Telemetry**: Ở `before_B`, các trường telemetry chưa tồn tại phải là `null` / `NOT_AVAILABLE`, tuyệt đối không bị sửa thành `0`.
4. **Cập nhật Manifest**: Kiểm tra mục `BM-P2-KAGGLE-AB-K01-K10` trong [`../phase3/evidence-manifest.json`](../phase3/evidence-manifest.json) đã được cập nhật `tracked_in_head: true`, `status: "VERIFIED_LOCAL_DOCKER"` (hoặc giữ hợp lệ theo schema test) và khớp mã băm SHA-256 LF qua `python -m unittest scripts/test_docs_and_evidence_links.py`.
5. **Chất lượng biểu đồ**: Đủ 8 biểu đồ theo [`04_HUONG_DAN_DO_LUONG.md`](04_HUONG_DAN_DO_LUONG.md), sử dụng giá trị **trung vị (median)** của 3 lần lặp, có đủ đơn vị (`RPS`, `ops/s`, `ms`, `MiB`, `%`).
6. **Phân tích đánh đổi hai chiều**: Giải thích trung thực các trường hợp hiệu năng giảm hoặc phát sinh chi phí (ví dụ `BM-P3-01` Valet Key giảm `-92.9%` băng thông API nhưng tốc độ upload file nhỏ 256 KB đơn lẻ thấp hơn multipart trực tiếp; `BM-P3-12` Nhóm A chia cùng `3.0` CPU cho 3 JVM giảm RPS do context-switch so với Nhóm B tăng tài nguyên theo node).

### 2.2. Kiểm duyệt README, Sơ đồ & Slide của Thành viên 1 (`Mốc M1 & M3`)
1. **Kiểm tra liên kết tự động**: Chạy `python -m unittest scripts/test_docs_and_evidence_links.py` — bắt buộc `OK` (`0` broken links).
2. **Đối chiếu kiến trúc thật**:
   - Không có sơ đồ nào trộn lẫn các container không chạy chung hoặc ghi sai cổng/tên endpoint (đối chiếu với [`../diagrams/`](../diagrams/README.md) và [`../openapi.json`](../openapi.json)).
   - Kiểm tra Slide & README **không** viết sai 4 giới hạn trung thực:
     1. MySQL Primary–Replica chỉ phân tải đọc & fail-safe đọc về Primary, **không** có automatic write failover khi Primary chết.
     2. Horizontal Scaling 3 API instances được kiểm chứng đa container trên 1 máy chủ Docker; **Geode** chỉ ở mức `DESIGN_ONLY`.
     3. Outbox + RabbitMQ đảm bảo **at-least-once delivery + idempotent consumer**, **không** tuyên bố broker exactly-once thuần túy.
     4. Cổng thanh toán/vận chuyển/email là `provider-simulator` phục vụ thực nghiệm kiến trúc.
3. **Chất lượng trình bày**: Mỗi slide tập trung 1 thông điệp kiến trúc rõ ràng, ít chữ, đi từ *Vấn đề → Giải pháp → Số liệu → Đánh đổi*.

### 2.3. Kiểm duyệt Demo & Phản biện của Thành viên 3 (`Mốc M2 & M4`)
1. Kiểm tra máy tính dùng để demo đã build/pull sẵn toàn bộ Docker images (tránh build Maven/Next.js trực tiếp trên giảng đường tốn thời gian hoặc lỗi mạng).
2. Yêu cầu Thành viên 3 chạy trực tiếp từ đầu ít nhất 3 demo cốt lõi: **Demo 1 (Oversell 40 khách tranh 10 tồn + Idempotency)**, **Demo 3/5 (Valet Key + CSV Background Job)** và **Demo 4/6 (Outbox khi dừng RabbitMQ + Circuit Breaker / Payment `UNKNOWN` Reconcile)**.
3. Kiểm tra tệp video `.mp4` dự phòng mở được ngay ngoại tuyến và rõ chữ.
4. Vấn đáp ngẫu nhiên 15–20 câu trong [`10_BO_CAU_HOI_PHAN_BIEN.md`](10_BO_CAU_HOI_PHAN_BIEN.md); thống nhất quy tắc: Thành viên 3 trả lời chính, Trưởng nhóm chỉ bổ sung ngắn gọn khi giảng viên hỏi xoáy vào chi tiết câu lệnh SQL, cấu hình Nginx hoặc mã nguồn Java.

---

## 3. Quy Trình Tạo Pull Request, Merge `main` & Gắn Tag Phát Hành (`Mốc M5`)

> **Nguyên tắc bắt buộc**: Chỉ thực hiện Merge vào `main` sau khi đã hoàn tất nghiệm thu nhóm tại Mốc **M4/M5** và toàn bộ `7/7` CI jobs trên nhánh phát triển đều xanh. Không bao giờ dùng `git push --force`.

### Bước 3.1 — Rà soát lần cuối trước khi mở Pull Request
- Mở [`11_CHECKLIST_NGHIEM_THU.md`](11_CHECKLIST_NGHIEM_THU.md) và đánh dấu xác nhận từng mục.
- Kiểm tra `git status` sạch và không có tệp `.env`, `.env.demo.local` hay mật khẩu thật nào bị stage (`git diff origin/main --stat`).

### Bước 3.2 — Tạo Pull Request chuẩn lên `main`
- **Base branch**: `main` ← **Compare branch**: `feature/phase3-advanced-architecture`
- **Tiêu đề PR gợi ý**: `release: finalize Store KTPM Phase 2 & Phase 3 architecture, verification, and team handover`
- **Nội dung mô tả PR cần đính kèm**:
  1. Tóm tắt kiến trúc Pha 2 & Pha 3 (`Clean Architecture Modular Monolith`, `Gatekeeper/Gateway`, `Customer & Admin BFF`, `MySQL 8.4 Primary–Replica GTID`, `Cache-Aside`, `Valet Key & Claim Check S3`, `Transactional Outbox + RabbitMQ Pub/Sub`, `Priority Queue & Leased Competing Workers V11`, `ACL + Outbound Ambassador + Resilience4j`, `Stateless Horizontal Scaling`, `CQRS Read Model Projection`).
  2. Liên kết tới Run ID của `Core CI` (`5/5 PASS`) và `Release Integration` (`2/2 PASS`).
  3. Liên kết tới [`docs/phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md), [`docs/phase3/release-acceptance.md`](../phase3/release-acceptance.md) và [`docs/handover/00_TONG_QUAN_VA_TIEN_DO.md`](00_TONG_QUAN_VA_TIEN_DO.md).
  4. Ghi chú giữ nguyên đóng góp lịch sử commit (commit attribution) của tất cả thành viên trong nhóm (**sử dụng `Create a merge commit`, KHÔNG dùng `Squash and merge`** để không xóa lịch sử đóng góp GitHub Insights của các thành viên!).

### Bước 3.3 — Xác nhận CI trên `main` và gắn Release Tag sau khi Merge
Sau khi bấm **Merge pull request (Create a merge commit)** trên GitHub:
1. Chờ cả 2 workflows (`ci.yml` + `release-integration.yml` — đã được cấu hình chạy trên `main`) hoàn tất **`7/7 PASS`** trên nhánh `main`.
2. Cập nhật local và gắn annotated tag cho bản nộp đồ án chính thức:
   ```powershell
   git checkout main
   git pull origin main
   git tag -a v3.0.0-final -m "Store KTPM Final Release for Software Architecture Defense"
   git push origin v3.0.0-final
   ```
