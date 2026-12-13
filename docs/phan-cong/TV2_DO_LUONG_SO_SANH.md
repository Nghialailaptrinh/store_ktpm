# BẢN GIAO VIỆC ĐỘC LẬP — THÀNH VIÊN 2: ĐO LƯỜNG, SO SÁNH, ĐÁNH GIÁ & TRỰC QUAN HÓA

- **Vai trò**: Phụ trách thực nghiệm hiệu năng, đối chứng Before/After trên Kaggle CPU, tổng hợp số liệu, vẽ biểu đồ và phân tích đánh đổi kỹ thuật.
- **Thành viên phụ trách**: *[Chờ trưởng nhóm phân công]*
- **Trưởng nhóm kiểm duyệt**: Nguyễn Trung Nghĩa
- **Nhánh làm việc**: `feature/phase3-advanced-architecture`
- **Thời hạn bàn giao**: *[Chờ trưởng nhóm điền theo lịch bảo vệ]*

> **Phạm vi công việc**: Toàn bộ công cụ đo lường đã được chuẩn bị và kiểm thử sẵn (`14/14` unit tests trong `performance/` PASS). Bạn **không** phải sửa mã nguồn nghiệp vụ Backend/Frontend và **không** phải chạy lại hàng loạt bài đo Docker Pha 3 đã có bằng chứng hợp lệ — trọng tâm số 1 là **hoàn thành bài đo đối chứng trên Kaggle CPU** và **tổng hợp, vẽ biểu đồ, phân tích khoa học toàn bộ kết quả**.

---

## 1. Mục tiêu công việc

Cung cấp bằng chứng thực nghiệm trung thực, công bằng và có kiểm chứng tính đúng đắn dữ liệu (correctness invariants) cho các quyết định kiến trúc của nhóm. Đây là công việc **đánh giá kỹ thuật**: mọi bảng số liệu và biểu đồ bạn bàn giao phải giải thích được *đo cái gì, tại sao thay đổi, đổi lại chi phí gì và dữ liệu có nhất quán 100% hay không*, chứ không chỉ chạy lệnh rồi gửi ảnh chụp màn hình.

---

## 2. Công việc cụ thể

### 2.1. Công việc bắt buộc
1. **Nắm vững hệ thống benchmark và kho bằng chứng hiện có** qua 5 tài liệu chọn lọc tại Mục 4.
2. **Thực thi bài đo đối chứng Pha 2 (`K01`–`K10`) trên máy chủ Kaggle CPU** so sánh đúng 2 phiên bản `Before` (`01c069b1...`) và `After` (`f0ee1065...`), thu thập tệp raw JSON và báo cáo Markdown lưu vào repository.
3. **Tổng hợp & phân tích so sánh 3 cơ chế khóa tồn kho** từ bộ dữ liệu 54 lượt chạy MySQL 8.4 đã có sẵn.
4. **Tổng hợp & so sánh 6 mô hình kiến trúc triển khai (`ARCH-0` → `ARCH-5`)** từ kết quả Docker/MySQL đã có sẵn.
5. **Tổng hợp hiệu quả các Design Pattern Pha 3 (`BM-P3-01` → `BM-P3-14` & `BM-RELEASE-POSTFIX-F12`)**, phân loại rõ nguồn bằng chứng và phiên bản mã nguồn của từng phép đo.
6. **Xây dựng bộ 8 nhóm biểu đồ chuẩn học thuật (`PNG`/`SVG` + script tạo biểu đồ)** và **viết báo cáo phân tích + bảng đánh đổi** bàn giao cho Thành viên 1 và Thành viên 3.

### 2.2. Công việc bổ sung (tùy chọn, không bắt buộc)
- Chạy kiểm tra chéo cục bộ 1 bài đo nhỏ (ví dụ `compare_stock_locking.py` ra thư mục tạm `target/`) để quan sát trực tiếp cách runner kiểm tra bất biến tồn kho — **tuyệt đối không sửa hoặc ghi đè** các tệp dữ liệu lịch sử đã lưu.

---

## 3. Thứ tự thực hiện

1. **Bước 1 (Ưu tiên làm ngay ngày đầu)**: Đọc Mục 4 & Mục 5.1 → Mở Kaggle CPU Notebook chạy `--compare-ab --quick` (khoảng 6–8 phút) để xác nhận môi trường → Chạy lệnh `--compare-ab` chính thức (`3` lần lặp × `60` giây cho `K01`–`K10`) → Tải kết quả lưu vào `performance/results/kaggle_phase2/`.
2. **Bước 2**: Trích xuất số liệu trung vị (`median`) từ kết quả Kaggle vừa đo kết hợp với 3 nguồn dữ liệu hợp lệ có sẵn (`locking-db17a42.json`, `ARCH_COMPARISON.md` / `ARCH_SUSTAINED_FULL.md`, `benchmark-results.md` / `postfix-regression.json`).
3. **Bước 3**: Viết script Python (`matplotlib`/`seaborn`) hoặc bảng tính sinh ra đủ **8 nhóm biểu đồ** thống nhất đơn vị, nhãn phiên bản và nguồn dữ liệu.
4. **Bước 4**: Viết bản phân tích kỹ thuật và bảng đánh đổi cho từng nhóm thực nghiệm theo khung 8 câu hỏi ở Mục 5.6.
5. **Bước 5**: Gửi sớm bảng tổng hợp + biểu đồ cho **Thành viên 1** (để chèn vào Slide & `README.md`), giải thích các con số trọng tâm cho **Thành viên 3** và trình **Trưởng nhóm** kiểm duyệt.

---

## 4. Tài liệu và công cụ cần sử dụng

### 4.1. Năm tài liệu bắt buộc đọc
- [`../handover/04_HUONG_DAN_DO_LUONG.md`](../handover/04_HUONG_DAN_DO_LUONG.md): Hướng dẫn chi tiết phương pháp thực nghiệm, giải thích 15 metrics, công thức tính `%` cải thiện và quy tắc xử lý lỗi trên Kaggle.
- [`../handover/08_DANH_MUC_BENCHMARK.md`](../handover/08_DANH_MUC_BENCHMARK.md): Danh mục toàn bộ 20 bài thực nghiệm, lệnh trích xuất raw JSON từ lịch sử Git và phân loại `KAGGLE_REQUIRED` vs `EXISTING_VALID_EVIDENCE`.
- [`../phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md): Định nghĩa 3 mốc commit Pha 2 (`A`, `B`, `C`), kế hoạch truy vấn `EXPLAIN ANALYZE` và Yêu cầu 14.
- [`../phase3/benchmark-results.md`](../phase3/benchmark-results.md): Bảng tổng hợp kết quả trung vị của `BM-P3-01`..`BM-P3-14` và phép đo hậu kỳ `BM-RELEASE-POSTFIX-F12`.
- [`../phase3/evidence-manifest.json`](../phase3/evidence-manifest.json): Sổ đăng ký full 40-char commit SHA, môi trường phần cứng và checksum `SHA-256 LF` của từng tệp kết quả gốc.

### 4.2. Các Benchmark Runners thực tế trong `performance/`

| Công cụ / Runner | Mục đích | Chính sách sử dụng trong đợt này |
|---|---|---|
| [`../../performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb) & [`../../performance/kaggle_run.py`](../../performance/kaggle_run.py) (kèm [`hotspot_locustfile.py`](../../performance/hotspot_locustfile.py)) | Tự động khởi tạo MySQL 8 trên Kaggle CPU, build 2 commit Before/After bằng `git worktree`, chạy Locust 10 kịch bản `K01`–`K10` và kiểm tra 7 bảng MySQL. | **BẮT BUỘC CHẠY TRÊN KAGGLE CPU** (`--compare-ab`). |
| [`../../performance/compare_stock_locking.py`](../../performance/compare_stock_locking.py) | Đo đối chứng 3 chiến lược khóa tồn kho trên MySQL 8.4 qua 6 kịch bản tranh chấp × 3 lần lặp = 54 lượt. | **Tái sử dụng kết quả hợp lệ**: [`../../performance/results/release/locking-db17a42.json`](../../performance/results/release/locking-db17a42.json). |
| [`../../performance/run_architecture_benchmarks.py`](../../performance/run_architecture_benchmarks.py) | Đo so sánh 6 mô hình kiến trúc `ARCH-0` → `ARCH-5` (`--mode quick` và `--mode full` sustained 180s). | **Tái sử dụng kết quả hợp lệ**: [`ARCH_COMPARISON.md`](../../performance/results/arch_models/ARCH_COMPARISON.md), [`ARCH_SUSTAINED_FULL.md`](../../performance/results/arch_models/ARCH_SUSTAINED_FULL.md). |
| [`../../performance/run_phase3_benchmarks.py`](../../performance/run_phase3_benchmarks.py) | Đo A/B từng mẫu kiến trúc Pha 3 (`--benchmark BM-P3-01` .. `BM-P3-14`). | **Tái sử dụng kết quả hợp lệ**: tổng hợp tại [`benchmark-results.md`](../phase3/benchmark-results.md), raw JSON ghim tại commit `0e561fe1704da9d38170f2e40a6c502664410c94`. |
| [`../../performance/run_release_postfix_verification.py`](../../performance/run_release_postfix_verification.py) | Đo hồi quy sau hardening `F01`–`F04` (`1` API + `2` Worker JVMs trên MySQL 8.4 + RabbitMQ + S3 thật), tách riêng `Accepted` vs `Completed` jobs/s. | **Tái sử dụng kết quả hợp lệ**: [`POSTFIX_REGRESSION_REPORT.md`](../../performance/results/release/POSTFIX_REGRESSION_REPORT.md), [`postfix-regression.json`](../../performance/results/release/postfix-regression.json). |
| [`../../performance/run_phase2_benchmarks.py`](../../performance/run_phase2_benchmarks.py) | Bộ đo thăm dò A/B/C lịch sử trên H2 cục bộ. | Chỉ dùng làm tài liệu tham khảo lịch sử, **không** dùng thay cho kết quả MySQL 8 trên Kaggle. |

---

## 5. Hướng dẫn thực hiện chi tiết

### 5.1. Nhiệm vụ trọng tâm: Chạy thực nghiệm Kaggle CPU (`K01`–`K10`)
- **Hai phiên bản đối chứng bắt buộc** *(không được lấy HEAD Pha 3 thay cho After Pha 2 để tránh trộn chi phí các tính năng mới của Pha 3 vào phép đo tối ưu Pha 2)*:
  - **Before (`Baseline B`)**: `01c069b13fcbe9352041571d82d69dc78b6e47a6`
  - **After (`Candidate C` — Baseline Pha 2 đóng băng)**: `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`
- **Cảnh báo an toàn dữ liệu**: `kaggle_run.py` thực hiện `DROP/CREATE` reset hoàn toàn database thử nghiệm giữa mỗi giai đoạn để đảm bảo công bằng — **chỉ chạy trên môi trường Kaggle hoặc máy ảo thực nghiệm riêng, tuyệt đối không trỏ vào database chứa dữ liệu người dùng**.
- **Cấu hình đối chứng chuẩn của `kaggle_run.py`**: Java `21` (`-Xms512m -Xmx1024m`), MySQL `8.x`, HikariCP `Pool=20`, Catalog `2.000` sản phẩm, `30` concurrent users (`--spawn-rate 10`), Warm-up `30` giây, Measurement `60` giây, Repetitions `3`.
- **Trình tự 10 bước thực hiện trên Kaggle**:
  1. Tạo Notebook mới trên Kaggle → chọn **Accelerator: None (CPU)** → bật **Internet: ON** *(nếu repo ở chế độ private, thêm `GITHUB_TOKEN` vào mục **Add-ons → Secrets** của Kaggle, tuyệt đối không dán token vào URL hay ô code)*.
  2. Tải tệp [`../../performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb) lên chạy theo từng cell, hoặc chạy trực tiếp trong terminal/cell của Kaggle:
     ```bash
     git clone https://github.com/Nghialailaptrinh/store_ktpm.git /kaggle/working/store_ktpm
     cd /kaggle/working/store_ktpm
     git checkout feature/phase3-advanced-architecture
     python -m pip install -q -r performance/requirements.txt
     ```
  3. **Chạy Quick Smoke trước (~6–8 phút)**:
     ```bash
     python performance/kaggle_run.py --compare-ab --quick
     ```
  4. Kiểm tra log quick smoke kết thúc không lỗi và `all_invariants_passed: true`.
  5. **Chạy Benchmark đối chứng chính thức**:
     ```bash
     python performance/kaggle_run.py --compare-ab \
       --before-sha 01c069b13fcbe9352041571d82d69dc78b6e47a6 \
       --after-sha f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4 \
       --warmup-seconds 30 \
       --measure-seconds 60 \
       --repetitions 3 \
       --users 30 \
       --spawn-rate 10 \
       --catalog-size 2000
     ```
  6. Kiểm tra đủ **10 workloads bắt buộc** đều hoàn tất: `K01` (*Catalog*), `K02` (*Product Search*), `K03` (*Product Detail*), `K04` (*Deep Pagination*), `K05` (*Order History*), `K06` (*Concurrent Checkout*), `K07` (*Hot Product*), `K08` (*Idempotency Replay*), `K09` (*Mixed Workload*), `K10` (*Cold/Warm Cache — `K10_COLD` & `K10_WARM`*).
  7. Mở `ab_comparison_raw.json` xác nhận mọi lượt đo đều có `invariants.all_passed == true` (không âm kho, không đơn trùng ở `K08`, không bán vượt 50 sản phẩm nóng ở `K07`).
  8. Nén và tải toàn bộ thư mục `/kaggle/working/single_store_load/phase2_ab_<timestamp>/` về máy.
  9. Lưu `ab_comparison_raw.json` và `AB_COMPARISON_REPORT.md` vào đúng thư mục `performance/results/kaggle_phase2/` (thư mục này đã được mở whitelist trong `.gitignore`).
  10. Tổng hợp bảng so sánh trung vị và tính `%` thay đổi theo công thức tại [`../handover/04_HUONG_DAN_DO_LUONG.md`](../handover/04_HUONG_DAN_DO_LUONG.md).

### 5.2. Tổng hợp 3 nhóm thực nghiệm đã có bằng chứng hợp lệ (Không cần chạy lại toàn bộ)
1. **So sánh 3 cơ chế khóa tồn kho (`54` lượt — `locking-db17a42.json`)**: So sánh `Pessimistic Locking (FOR UPDATE)` vs `Optimistic Locking (@Version)` vs `Atomic SQL` về Throughput, Latency (`P50`/`P95`/`P99`), tỷ lệ thành công, số conflict/retry theo mức tranh chấp (`low` → `high` → `last` → `multi`), tính toàn vẹn tồn kho và giải thích lý do dự án chọn **Pessimistic Locking theo thứ tự `productId` tăng dần** (`0` deadlock, không bão retry khi tranh chấp cao, ghi chính xác `stock_before`/`stock_after` vào `inventory_movements`).
2. **So sánh kiến trúc triển khai `ARCH-0` → `ARCH-5` (`ARCH_COMPARISON.md` & `ARCH_SUSTAINED_FULL.md`)**: Chỉ rõ thành phần bổ sung ở từng bước (*Single DB → +Cache → +Gateway → +BFF → +Primary–Replica → +Sidecar*), vấn đề giải quyết, biến thiên RPS, Latency, tổng CPU/RAM của cụm Docker, chi phí vận hành và điều kiện áp dụng. **Không kết luận mô hình nhiều container nhất luôn tốt nhất cho mọi quy mô**.
3. **Tổng hợp hiệu quả Design Patterns Pha 3 (`BM-P3-01`..`14` & `BM-RELEASE-POSTFIX-F12`)**:
   - Phân biệt rõ: (a) các phép đo lịch sử hợp lệ tại archive commit `0e561fe1704da9d38170f2e40a6c502664410c94` (xem lệnh `git show` trong `08_DANH_MUC_BENCHMARK.md`); (b) phép đo đã chạy lại sau bản sửa lease/outbox `F01`–`F04` (`BM-RELEASE-POSTFIX-F12` tại commit `a6b370eede934235d82b42ae2f5a8303a40e7909`); (c) các pattern đánh giá qua độ tin cậy/cô lập lỗi thay vì RPS thô (Outbox recovery, Lease fencing, Payment `UNKNOWN` reconciliation); (d) mẫu `Geode` ở mức `DESIGN_ONLY` (`NOT_MEASURABLE`).
   - Ghi đúng commit SHA và môi trường của từng phép đo; **không gán khống số đo lịch sử cho SHA mới**.

### 5.3. Quy tắc vẽ 8 nhóm biểu đồ & viết phân tích kỹ thuật
- **8 nhóm biểu đồ cần tạo**: (1) *Throughput Before/After Kaggle (`K01`–`K10`)*; (2) *Độ trễ `P95`/`P99` Before/After Kaggle*; (3) *Mức tiêu thụ CPU & Peak RAM*; (4) *So sánh 3 cơ chế khóa tồn kho*; (5) *So sánh các mô hình `ARCH-0`..`ARCH-5`*; (6) *Độ co giãn theo số Worker (`BM-P3-04`) & số API Instances (`BM-P3-12` Nhóm A vs B)*; (7) *Hiệu quả Reliability Patterns (`BM-P3-07` `R0..R3`, `BM-P3-08` Bulkhead, `BM-P3-10` Rate Limit, `BM-P3-11` Throttling)*; (8) *Hiệu quả Cache, Batch CSV Pipeline `26.5x` & CQRS `15.18x`*.
- **Nguyên tắc bắt buộc khi vẽ biểu đồ & phân tích**:
  - Mọi biểu đồ phải ghi rõ **đơn vị (`RPS`, `ops/s`, `ms`, `MiB`, `%`)**, **tên workload**, **môi trường**, **số lần lặp (`median` của `n=3`, không chọn riêng lần chạy đẹp nhất)** và **commit SHA nguồn**.
  - **Không biến giá trị `null` / `NOT_AVAILABLE` thành số `0`** (ví dụ ở `Baseline B` chưa có endpoint telemetry nội bộ).
  - Trong phần viết phân tích (trả lời đủ 8 câu: *Đo gì? Tại sao đo? Khác nhau gì? Môi trường công bằng không? Đổi bao nhiêu %? Nguyên nhân? Có giữ correctness không? Đánh đổi gì?*), phải phân biệt rạch ròi 3 cặp chỉ số:
    1. **`HTTP RPS`** vs **`Successful Business Ops/s`** (ở `K07` Hot Product, phản hồi `HTTP 409` khi hết hàng là từ chối nghiệp vụ đúng đắn, không phải lỗi hệ thống `5xx` nhưng cũng không tính là đơn mua thành công).
    2. **`HTTP 202 Accepted Rate`** (`88.51 jobs/s` tốc độ nhận vào Outbox/Queue) vs **`Job Completion Rate`** (`20.61 jobs/s` tốc độ worker thực sự xử lý xong trong `PF-07`).
    3. **`Duplicate Dispatch Intents / Injected Redeliveries`** vs **`Observable Duplicate Executions`** (`0` lần chạy trùng nhờ khóa thuê bao `claim_token`).

---

## 6. Sản phẩm phải bàn giao (Vị trí lưu trong repository)

1. `performance/results/kaggle_phase2/ab_comparison_raw.json` & `performance/results/kaggle_phase2/AB_COMPARISON_REPORT.md` (kết quả gốc từ Kaggle CPU).
2. `performance/results/kaggle_phase2/charts/` — chứa toàn bộ ảnh biểu đồ (`PNG`/`SVG` độ phân giải cao) **và** script nguồn tạo biểu đồ (`plot_benchmarks.py` hoặc notebook/sheet gốc).
3. `performance/results/kaggle_phase2/EVALUATION_SUMMARY.md` — bản tổng hợp toàn bộ bảng so sánh, phân tích nguyên nhân, bảng lợi ích vs chi phí đánh đổi và danh sách nguồn số liệu kèm full commit SHA.
4. Cập nhật mã băm `SHA-256 LF` của tệp Kaggle mới vào [`../phase3/evidence-manifest.json`](../phase3/evidence-manifest.json) (kiểm tra bằng `python -m unittest scripts.test_docs_and_evidence_links`).

---

## 7. Phối hợp với các thành viên khác

- **Với Thành viên 1 (README & Slide)**: Bàn giao trọn bộ bảng tổng hợp số liệu, biểu đồ `PNG`/`SVG` và bảng đánh đổi ngay sau khi hoàn tất để Thành viên 1 cập nhật vào `README.md` và các Slide 8, 10, 12, 16.
- **Với Thành viên 3 (Thuyết trình & Demo)**: Giải thích cặn kẽ ý nghĩa các con số đột biến và các trường hợp hiệu năng giảm có chủ đích (như Valet Key trên file nhỏ, `K04` Deep Pagination `OFFSET`, `BM-P3-12` Nhóm A cố định CPU) để Thành viên 3 tự tin trả lời phản biện.
- **Với Trưởng nhóm (Nguyễn Trung Nghĩa)**: Gửi kiểm duyệt tệp `ab_comparison_raw.json` (xác nhận đúng 2 SHA đối chứng và `all_passed == true`) trước khi chốt số liệu lên slide bảo vệ.

---

## 8. Checklist nghiệm thu

- [ ] Kaggle quick smoke (`--compare-ab --quick`) chạy thành công.
- [ ] Kaggle Before/After chính thức (`--compare-ab`, `n=3`, `60s`) hoàn thành đủ `K01`–`K10`.
- [ ] Đúng hai commit đối chứng (`01c069b13fcbe9352041571d82d69dc78b6e47a6` vs `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`).
- [ ] Có đầy đủ raw results lưu tại `performance/results/kaggle_phase2/`.
- [ ] Có đủ các chỉ số `RPS`, `Biz Ops/s`, `P50`, `P95`, `P99`, `CPU`, `RAM` và `Error Rate` (không biến `NOT_AVAILABLE` thành `0`).
- [ ] Đã xác nhận `all_invariants_passed == true` trên cả 7 bảng MySQL.
- [ ] Có bảng và phân tích so sánh 3 cơ chế khóa tồn kho (54 lượt).
- [ ] Có bảng và phân tích so sánh các kiến trúc triển khai `ARCH-0`–`ARCH-5`.
- [ ] Có tổng hợp đầy đủ benchmark Pha 3 (`BM-P3-01`–`BM-P3-14` & `F12`) kèm đúng commit SHA gốc.
- [ ] Có đủ 8 nhóm biểu đồ `PNG`/`SVG` kèm script tạo biểu đồ.
- [ ] Có phân tích nguyên nhân tăng/giảm và bảng đánh đổi chi tiết.
- [ ] Đã bàn giao số liệu và biểu đồ cho Thành viên 1.
- [ ] Đã giải thích ý nghĩa kết quả thực nghiệm cho Thành viên 3.
- [ ] Được Trưởng nhóm Nguyễn Trung Nghĩa kiểm duyệt và chấp thuận.
