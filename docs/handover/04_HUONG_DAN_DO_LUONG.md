# 04 — Hướng Dẫn Đo Lường, Thực Nghiệm Kaggle CPU & Phân Tích Đánh Đổi (`Thành Viên 2`)

Tài liệu này được thiết kế để **Thành viên 2 (`Performance & Evaluation Engineer`)** có thể **độc lập hoàn toàn** chạy bộ benchmark đối chứng Pha 2 trên **Kaggle CPU**, khai thác đúng các bộ dữ liệu thực nghiệm Docker đã hợp lệ, vẽ đủ 8 bộ biểu đồ và viết phân tích chuẩn học thuật mà không phải viết lại bất kỳ dòng code benchmark runner nào.

---

## 1. Phương Pháp Luận Thực Nghiệm Bắt Buộc Nắm Vững

### 1.1. Các khái niệm cốt lõi
- **Baseline & Before/After**: Để đo tác động thực sự của các cải tiến Pha 2, ta cố định cặp so sánh:
  - **Before (`Baseline B`)**: `01c069b13fcbe9352041571d82d69dc78b6e47a6` (sau khi tích hợp chức năng cơ bản, trước khi tối ưu index `V4`, cache sản phẩm và khóa đồng bộ).
  - **After (`Candidate C`)**: `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` (bản hoàn thiện đóng băng Pha 2).
  - *Lưu ý quan trọng*: **Không** dùng `Final Release D` (Pha 3) thay cho `Candidate C` trong bài đo Pha 2 trên Kaggle, vì Pha 3 bổ sung thêm Outbox, Storage, Job Workers, Throttling... sẽ làm nhiễu phép cô lập hiệu quả tối ưu của Pha 2.
- **Workload (`K01`–`K10`)**: Mỗi kịch bản tải mô phỏng một hành vi thực tế riêng biệt (đọc danh mục, tìm kiếm, chi tiết, phân trang sâu, lịch sử đơn, đặt hàng đồng thời, tranh mua sản phẩm nóng, gửi lặp `Idempotency-Key`, tải hỗn hợp, và cache lạnh vs cache ấm).
- **Warm-up (`30 giây`)**: Giai đoạn làm nóng JVM JIT compiler, HikariCP connection pool và InnoDB buffer pool **không tính vào kết quả đo** (riêng `K10_COLD` chủ đích bỏ qua warm-up và tắt cache để đo trạng thái lạnh thực sự).
- **Repetition (`3 lần lặp`) & Median**: Môi trường máy ảo chia sẻ luôn có nhiễu nền; mỗi workload chạy tối thiểu `3` lần độc lập (`60 giây`/lần) và báo cáo **trung vị (`median`)** kèm độ phân tán (`min`, `max`, `stdev`), tuyệt đối không chọn riêng 1 lần chạy cao nhất ("cherry-picking").
- **Công bằng tài nguyên (`Apples-to-Apples`)**: Cả hai biến thể chạy trên **cùng một phiên máy ảo Kaggle CPU**, **cùng MySQL 8.x** (được `DROP` và `CREATE` sạch giữa 2 mốc), **cùng JDK 21 (`-Xms512m -Xmx1024m`)**, **cùng ngân sách kết nối (`HikariCP Pool = 20`)** và **cùng tập dữ liệu (`2.000` sản phẩm)**.
- **Phân biệt `HTTP RPS` với `Successful Business Ops/s`**: Ở kịch bản tranh chấp tồn kho `K07` (tồn kho cố định `50`, 30 luồng đặt liên tục trong 60 giây), sau 50 đơn thành công đầu tiên (`HTTP 201`), hệ thống trả `HTTP 409 Conflict` (hết hàng). `HTTP 409` là **từ chối nghiệp vụ đúng đắn** (không phải lỗi hệ thống `5xx`), nhưng cũng không được tính gộp thành "số đơn bán thành công mỗi giây"! Runner đã tách sẵn `http_throughput_rps`, `successful_business_ops_per_sec`, `business_rejection_rate_pct` và `system_error_rate_pct`.

---

## 2. Hướng Dẫn Chạy Benchmark Kaggle CPU Từng Bước (`Nhiệm Vụ Bắt Buộc Số 1`)

> **Cảnh báo an toàn**: Script `kaggle_run.py` thực thi `DROP DATABASE IF EXISTS single_store_team` trên MySQL cục bộ của container Kaggle để đảm bảo sạch trạng thái giữa 2 baseline. Script đã có chốt chặn chỉ cho phép chạy bên trong môi trường Linux `/kaggle/working` — không bao giờ sửa bỏ chốt chặn này để chạy đè lên MySQL cá nhân của bạn.

### Bước 1 — Khởi tạo Kaggle Notebook CPU
1. Đăng nhập vào [https://www.kaggle.com](https://www.kaggle.com) (tài khoản đã xác thực số điện thoại để bật được Internet).
2. Vào **Create → New Notebook** → Chọn **File → Import Notebook** và tải tệp [`../../performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb) từ repository lên.
3. Mở bảng **Notebook Options** (cột bên phải):
   - **Accelerator**: Chọn **`None`** (chạy thuần CPU).
   - **Internet**: Gạt sang **`On`** (bắt buộc để cài `mysql-server`, `openjdk-21-jdk-headless`, `locust` và clone Git).
4. *(Chỉ cần làm nếu repository GitHub đang để chế độ Private)*:
   - Trên GitHub: tạo Fine-grained Personal Access Token chỉ cấp quyền **Contents: Read** cho `store_ktpm`.
   - Trên Kaggle Notebook: vào menu **Add-ons → Secrets** → tạo Secret tên đúng là `GITHUB_TOKEN` và bật checkbox đính kèm vào notebook. Cell 1 của notebook sẽ tự động đọc Secret và truyền qua header bộ nhớ tạm của Git mà **không bao giờ lưu hay in token ra màn hình**.

### Bước 2 — Clone Repository & Kiểm tra SHA (Chạy Cell 1)
Chạy **Cell 1** của `kaggle_load_test.ipynb` (khi hộp thoại hỏi branch, nhấn `Enter` để dùng mặc định `feature/phase3-advanced-architecture` hoặc nhập commit SHA bàn giao). Xác nhận output in ra đủ:
```text
Runner HEAD: <40-char-sha>
Verified Before SHA: 01c069b13fcbe9352041571d82d69dc78b6e47a6
Verified After  SHA: f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4
```

### Bước 3 — Chạy Quick Smoke (~6–8 phút) để xác nhận môi trường không lỗi
Trong **Cell 2**, tạm đổi `QUICK_SMOKE = True` (hoặc mở Terminal trong Kaggle chạy lệnh dưới đây) để kiểm tra toàn bộ quá trình cài MySQL 8, JDK 21, build 2 bản JAR và chạy thử 1 lượt ngắn qua `K01`–`K10`:
```bash
cd /kaggle/working/store_ktpm
python performance/kaggle_run.py --compare-ab --quick
```
- **Cách đọc lỗi nếu Quick Smoke thất bại**:
  - `Only run this script as root inside a Kaggle Linux CPU notebook`: Bạn đang chạy ngoài Kaggle.
  - `Temporary failure resolving ...` / `apt-get failed`: Chưa bật **Internet = On** trong Notebook Options (cần xác thực SĐT tài khoản Kaggle rồi Restart Session).
  - `API exited early; inspect .../api_warm.log`: Chạy `!tail -n 80 /kaggle/working/single_store_load/*/before_B/api_warm.log` để xem chi tiết lỗi khởi động.

### Bước 4 — Chạy Official Before/After Benchmark (`K01`–`K10`, 3 lần lặp)
Sau khi Quick Smoke thành công, đặt lại `QUICK_SMOKE = False` trong **Cell 2** và chạy chính thức (hoặc chạy trực tiếp trong terminal):
```bash
cd /kaggle/working/store_ktpm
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
*(Tổng thời gian thực thi chính thức khoảng 65–85 phút cho 2 baselines × 11 lượt workload × (30s warm-up + 3×60s đo); hãy giữ tab trình duyệt mở để phiên Kaggle không bị idle timeout).*

### Bước 5 — Đóng gói, Tải về & Lưu vào Repository
1. Chạy **Cell 3** của `kaggle_load_test.ipynb` để xem trước bảng `AB_COMPARISON_REPORT.md` và xuất tệp nén `/kaggle/working/single_store_kaggle_phase2_ab_results.zip`.
2. Tải tệp `.zip` từ mục **Output (`/kaggle/working`)** về máy, giải nén thư mục chạy chính thức (`mode_tier == "OFFICIAL_KAGGLE_PHASE2_AB"`, **không** lấy thư mục của lần chạy `--quick`!) và đặt 2 tệp chính vào đúng đường dẫn đã được whitelist trong `.gitignore`:
   - `performance/results/kaggle_phase2/ab_comparison_raw.json`
   - `performance/results/kaggle_phase2/AB_COMPARISON_REPORT.md`
3. Tính mã băm SHA-256 chuẩn LF của tệp `ab_comparison_raw.json` bằng lệnh:
   ```powershell
   python -c "import hashlib, pathlib; p=pathlib.Path('performance/results/kaggle_phase2/ab_comparison_raw.json'); print(hashlib.sha256(p.read_bytes().replace(b'\r\n', b'\n')).hexdigest())"
   ```
4. Cập nhật mục `"BM-P2-KAGGLE-AB-K01-K10"` trong [`../phase3/evidence-manifest.json`](../phase3/evidence-manifest.json) (`execution_timestamp_utc`, `artifact_sha256_lf`, `"tracked_in_head": true`, `"status": "VERIFIED_LOCAL_DOCKER"`) và chạy kiểm tra:
   ```powershell
   python -m unittest scripts/test_docs_and_evidence_links.py
   ```

---

## 3. Hướng Dẫn Sử Dụng Các Bộ Benchmark Local Đã Có Trong Repository

> **Chính sách tái sử dụng thông minh**: Toàn bộ các bộ thực nghiệm Docker/MySQL dưới đây đã có bằng chứng hợp lệ (`EXISTING_VALID_EVIDENCE` trong [`08_DANH_MUC_BENCHMARK.md`](08_DANH_MUC_BENCHMARK.md)). Bạn **được phép sử dụng trực tiếp** các tệp kết quả đã kiểm chứng này để vẽ biểu đồ và phân tích mà **không bắt buộc chạy lại toàn bộ**, trừ khi muốn tự tái kiểm chứng trên máy cá nhân.

| Runner Script | Mục tiêu thực nghiệm | Phụ thuộc cần có | Lệnh chạy chuẩn (khi cần tái lập) | Nơi lưu kết quả & Cách truy xuất | Lưu ý / Sai lệch thường gặp |
|---|---|---|---|---|---|
| [`../../performance/compare_stock_locking.py`](../../performance/compare_stock_locking.py) | So sánh 3 cơ chế khóa tồn kho (`pessimistic`, `optimistic`, `atomic`) qua 6 mức tranh chấp × 3 lần lặp = 54 lượt trên MySQL 8.4 thật | Docker Desktop đang chạy + `pip install -r performance/requirements.txt mysql-connector-python` | `python performance/compare_stock_locking.py --output target/locking-rerun.json --clients 8 --operations 192 --repeats 3` | Đã có sẵn tại [`../../performance/results/release/locking-db17a42.json`](../../performance/results/release/locking-db17a42.json) | Script yêu cầu đường dẫn `--output` chưa tồn tại để tránh ghi đè nhầm; tự dừng container MySQL khi xong. |
| [`../../performance/run_architecture_benchmarks.py`](../../performance/run_architecture_benchmarks.py) | Đối chứng 6 mô hình kiến trúc Pha 2 (`ARCH-0` → `ARCH-5`: Single Node, Cache, Gateway, BFF, Primary–Replica, Cluster + Sidecar) & tải duy trì 180s | Docker Desktop + JDK 21 + Python `performance/requirements.txt` | `python performance/run_architecture_benchmarks.py --help` (chọn `--models` và `--output-stem`) | Báo cáo theo dõi tại [`../../performance/results/arch_models/ARCH_COMPARISON.md`](../../performance/results/arch_models/ARCH_COMPARISON.md) và [`../../performance/results/arch_models/ARCH_SUSTAINED_FULL.md`](../../performance/results/arch_models/ARCH_SUSTAINED_FULL.md); JSON gốc truy xuất bằng `git show 0e561fe1704da9d38170f2e40a6c502664410c94:performance/results/arch_models/arch_benchmarks.json` | Tắt các ứng dụng nặng khác trên máy trước khi đo để tránh nhiễu CPU Docker. |
| [`../../performance/run_phase3_benchmarks.py`](../../performance/run_phase3_benchmarks.py) | Đo 14 bài thực nghiệm kiến trúc nâng cao Pha 3 (`BM-P3-01` → `BM-P3-14`) trên Docker MySQL 8.4 + RabbitMQ 4 + Silo S3 + Nginx | Docker Desktop + JAR đã build (`.\mvnw.cmd -DskipTests package`) + Python deps | `python performance/run_phase3_benchmarks.py --benchmark BM-P3-13 --repetitions 3` | Bảng tổng hợp tại [`../phase3/benchmark-results.md`](../phase3/benchmark-results.md); 14 tệp JSON gốc truy xuất qua `git show 0e561fe1704da9d38170f2e40a6c502664410c94:performance/results/phase3/<ten_file>.json` | Mỗi bài tự dựng và tự xóa project Docker riêng; không tắt Docker giữa chừng. |
| [`../../performance/run_release_postfix_verification.py`](../../performance/run_release_postfix_verification.py) | Kiểm chứng hậu kỳ sau hardening `F01`–`F04` (`PF-01`..`PF-07`), tách `Accepted Jobs/s` (`202`) khỏi `Completed Jobs/s` qua 2 Worker JVMs | Docker Desktop + JDK 21 + Python deps | `python performance/run_release_postfix_verification.py --repetitions 3 --output-json target/pf.json --output-md target/PF.md` | Đã có sẵn tại [`../../performance/results/release/postfix-regression.json`](../../performance/results/release/postfix-regression.json) và [`../../performance/results/release/POSTFIX_REGRESSION_REPORT.md`](../../performance/results/release/POSTFIX_REGRESSION_REPORT.md) | Khởi chạy 3 containers + 3 JVMs cùng lúc, cần tối thiểu ~4 GB RAM trống. |
| [`../../performance/run_phase2_benchmarks.py`](../../performance/run_phase2_benchmarks.py) | Thực nghiệm thăm dò nhanh `BM01`–`BM12` (`A` vs `B` vs `C`) trên H2 MySQL-mode cục bộ | JDK 21 + Python deps (không cần Docker) | `python performance/run_phase2_benchmarks.py --output-dir target/p2_abc_check` | Đã lưu tại [`../../performance/results/phase2_ab_c/COMPARISON_REPORT.md`](../../performance/results/phase2_ab_c/COMPARISON_REPORT.md) & [`../../performance/results/phase2_ab_c/raw_benchmarks.json`](../../performance/results/phase2_ab_c/raw_benchmarks.json) | Chỉ dùng làm dữ liệu thăm dò bổ trợ trên H2; **không** thay thế bài đo MySQL 8 thật trên Kaggle CPU. |

---

## 4. Ý Nghĩa 15 Chỉ Số Đo Lường & Công Thức So Sánh Chuẩn

### 4.1. Bảng giải nghĩa chỉ số

| Chỉ số (Metric) | Đơn vị | Ý nghĩa kỹ thuật & cách diễn giải đúng |
|---|---|---|
| **RPS (`HTTP Throughput`)** | `req/s` | Tổng số HTTP requests hệ thống xử lý mỗi giây (gồm cả `2xx` và từ chối nghiệp vụ hợp lệ `409`). |
| **Biz Ops/s** | `ops/s` | Số giao dịch nghiệp vụ hoàn tất thành công mỗi giây (ví dụ số đơn `201 Created` thực sự ở `K06`/`K07`). |
| **P50 (Median Latency)** | `ms` | Độ trễ trung vị — 50% số request phản hồi nhanh hơn hoặc bằng mốc này (phản ánh trải nghiệm thông thường). |
| **P95 Latency** | `ms` | 95% số request không vượt quá mốc này (phản ánh trải nghiệm khi có tranh chấp khóa / GC nhẹ). |
| **P99 Latency** | `ms` | 99% số request không vượt quá mốc này (độ trễ đuôi — tail latency dưới tải đỉnh). |
| **CPU (`JVM` / `MySQL` / Container)** | `%` (hoặc `cores`) | Mức tiêu thụ vi xử lý trung bình trong pha đo. Giúp phát hiện tối ưu giảm tải DB hay gây tốn thêm CPU context-switch. |
| **RAM (`Peak RSS`)** | `MiB` | Đỉnh bộ nhớ vật lý thực dùng của tiến trình/container (kiểm chứng không tràn heap hay rò rỉ bộ nhớ). |
| **System Error Rate** | `%` | Tỷ lệ lỗi hệ thống (`5xx`, timeout mạng, connection refused). Yêu cầu nghiệm thu ở tải chuẩn là **`0%`**. |
| **Business Rejection (`HTTP 409`)** | `%` / `count` | Phản hồi từ chối đúng quy tắc nghiệp vụ (hết tồn kho ở `K07`, đổi payload trên cùng `Idempotency-Key`). Không phải lỗi hệ thống! |
| **SQL Count** | `queries` | Tổng số câu truy vấn ứng dụng gửi xuống DB (chứng minh hiệu quả khử N+1, batch CSV `-98.4%` SQL và Cache-Aside). |
| **Cache Hit Ratio** | `%` (`0..1`) | `cache_hits / (cache_hits + cache_misses)` — đo tỷ lệ phục vụ trực tiếp từ `InMemoryProductCache`. |
| **Pool Waiting** | `threads` | Số luồng đang xếp hàng chờ mượn kết nối HikariCP (`> 0` kéo dài báo hiệu nghẽn DB hoặc giữ transaction quá lâu). |
| **Replication Lag** | `seconds` | Độ trễ áp dụng binlog GTID trên `mysql-replica` (`Seconds_Behind_Source`; vượt `10s` sẽ tự ngắt đọc sang Primary). |
| **Job Acceptance Rate** | `jobs/s` | Tốc độ API ghi nhận tác vụ nền (`HTTP 202` + commit `outbox_events`). |
| **Job Completion Rate** | `jobs/s` | Tốc độ các container `job-worker` thực sự xử lý xong và chuyển trạng thái `SUCCEEDED`. |

### 4.2. Công thức tính tỷ lệ thay đổi (Chuẩn hóa toàn báo cáo)
- **Tăng trưởng thông lượng (`Throughput Improvement`)**:
  $$\Delta \text{Throughput (\%)} = \frac{\text{After} - \text{Before}}{\text{Before}} \times 100\%$$
  *(Dương `+` nghĩa là thông lượng tăng).*
- **Giảm độ trễ (`Latency Reduction`)**:
  $$\text{Latency Reduction (\%)} = \frac{\text{Before} - \text{After}}{\text{Before}} \times 100\%$$
  *(Hoặc nếu biểu diễn biến thiên $\Delta = (\text{After} - \text{Before}) / \text{Before} \times 100\%$ thì ghi rõ dấu âm `-60.4%` nghĩa là độ trễ giảm `60.4%`; phải ghi chú nhất quán trên tiêu đề cột!).*
- **Thay đổi tiêu thụ tài nguyên (`Resource Change — CPU / RAM / Network Bytes / SQL Rows`)**:
  $$\Delta \text{Resource (\%)} = \frac{\text{After} - \text{Before}}{\text{Before}} \times 100\%$$
- **Quy tắc xử lý giá trị biên bắt buộc**:
  - Nếu `Before == 0` hoặc `Before == NOT_AVAILABLE` (`null`, ví dụ `cache_hit_ratio` và `sql_queries` ở `Baseline B` chưa có endpoint telemetry): ghi **`N/A`** trong cột `%`, tuyệt đối không chia cho `0` hay bịa số `Before = 0` để tạo phần trăm vô nghĩa!

---

## 5. Bộ 8 Biểu Đồ Bắt Buộc & Quy Chuẩn Trực Quan Hóa

Thành viên 2 cần tạo **8 bộ biểu đồ** (xuất cả **`.png` 300 DPI** lẫn **`.svg`** kèm script Python `matplotlib` hoặc file Excel/Sheets gốc trong `performance/results/kaggle_phase2/charts/`):

1. **Chart 01 — Kaggle CPU `K01`–`K10` Throughput (`Before B` vs `After C`)**: Biểu đồ cột ghép so sánh Median `HTTP RPS` và `Biz Ops/s` (có thanh sai số `min–max` của 3 lần lặp).
2. **Chart 02 — Kaggle CPU `K01`–`K10` Tail Latency (`P95` & `P99` ms)**: Biểu đồ cột ghép chứng minh mức giảm độ trễ P95/P99 sau tối ưu index `V4` + Cache + khử N+1.
3. **Chart 03 — Kaggle CPU Resource Efficiency (`JVM` & `MySQL` CPU % + Peak RAM MiB)**: So sánh mức giảm CPU của `mysqld` ở các workload đọc/tìm kiếm và độ ổn định RAM dưới heap `-Xmx1024m`.
4. **Chart 04 — MySQL 8.4 Stock Locking Comparison (54 lượt — `locking-db17a42.json`)**: So sánh `Successful Orders/s` và `P95 Latency` của `Pessimistic` vs `Optimistic` vs `Atomic SQL` qua 6 mức tranh chấp (`low`, `medium`, `high`, `last`, `multi`, `mixed`).
5. **Chart 05 — Architecture Models Comparison (`ARCH-0` → `ARCH-5`)**: So sánh Throughput, P95 và tổng RAM container khi thêm lần lượt Cache, Gateway, BFF, Primary–Replica và Sidecar (`ARCH_COMPARISON.md`).
6. **Chart 06 — Asynchronous Scaling (`Competing Workers` & `Stateless API Horizontal Scaling`)**: Ghép 2 đồ thị từ `BM-P3-04` (`1` → `2` → `4` job workers: `6.54` → `13.06` → `19.60 jobs/s`) và `BM-P3-12` (đối chiếu trung thực Nhóm A cố định tổng CPU vs Nhóm B mở rộng tài nguyên theo `1` → `2` → `3` API nodes).
7. **Chart 07 — Resilience & Fault Isolation Impact (`BM-P3-07`, `BM-P3-08`, `BM-P3-11`)**: Minh họa số cuộc gọi mạng sang provider đang lỗi (`R1: 84 calls` → `R3: 4 calls`, `-95.2%`) và Core Checkout RPS/P50 được bảo vệ khi bật Bulkhead (`+67.7%` RPS) & Hysteresis Throttling (`-61.7%` P50).
8. **Chart 08 — Data Access & Bandwidth Offloading (`Cache Cold/Warm`, `CSV Pipeline SQL Count`, `CQRS InnoDB Rows` & `Valet Key API NetIO`)**: Tóm tắt 4 bước nhảy định lượng lớn nhất (`Valet Key -92.9%` API traffic; `CSV Pipeline -98.4%` SQL / `26.5x` rows/s; `CQRS 15.18x` RPS / `-99.97%` dòng quét).

**Mỗi biểu đồ bắt buộc ghi rõ trên subtitle hoặc caption**: *(1) Đơn vị trục tung, (2) Tên workload, (3) Cặp phiên bản/commit SHA rút gọn, (4) Môi trường chạy (Kaggle CPU MySQL 8 hay Local Docker MySQL 8.4), (5) Số lần lặp (`Median of n=3`), (6) Tên tệp dữ liệu nguồn.*

---

## 6. Khung Phân Tích 10 Câu Hỏi & Mẫu Bảng Đánh Đổi (`Trade-off Matrix`)

Với mỗi nhóm so sánh trong báo cáo phân tích gửi Thành viên 1, hãy kiểm tra đã trả lời đủ 10 câu hỏi: *(1) Vấn đề gốc? (2) Biến thể A làm gì? (3) Biến thể B đổi gì? (4) Cùng ngữ nghĩa nghiệp vụ không? (5) Cùng ngân sách tài nguyên không? (6) Đổi bao nhiêu %? (7) Nguyên nhân cơ học bên dưới (index, lock, network I/O, thread pool)? (8) Chi phí đánh đổi? (9) Bảo toàn correctness không? (10) Điều kiện áp dụng thực tế?*

Sử dụng mẫu bảng đánh đổi sau cho phần tổng kết thực nghiệm:

| Phương án / Mẫu kiến trúc | Lợi ích định lượng đo được | Hạn chế / Trường hợp chậm hơn | Chi phí phát sinh (RAM / Độ trễ / Vận hành) | Điều kiện áp dụng phù hợp |
|---|---|---|---|---|
| **Pessimistic Lock (`FOR UPDATE` sorted IDs)** | `0` oversell, `0` deadlock, ổn định dưới tranh chấp cao & đa sản phẩm | Giữ khóa dòng trong suốt TX ngắn | Chờ khóa nối tiếp trên SKU cực nóng | Mặc định cho đặt hàng cần ghi sổ cái `stock_before/after` chính xác |
| **Valet Key Direct S3 (`BM-P3-01`)** | Giảm **`-92.9%`** lưu lượng byte qua API (`25.37` → `1.81 MiB`) | Upload file nhỏ 256 KB chậm hơn multipart gộp (`53.67` vs `76.61 uploads/s`) | Thêm 2 request metadata (`intent` + `complete`) & dịch vụ S3 | Tải ảnh/CSV/báo cáo nhiều trăm KB – nhiều MB khi cần bảo vệ API giao dịch |
| **Transactional Outbox + Pub/Sub (`BM-P3-02`)** | Tăng **`+29.7%`** Checkout RPS, không mất sự kiện khi RabbitMQ sập | Thông báo không xuất hiện tức thì trong cùng mili-giây commit | Thêm 1 `INSERT` Outbox + độ trễ hội tụ `~200–520 ms` + dedup `processed_events` | Tác vụ hậu mãi (notification, email, audit, analytics) không quyết định thành bại đơn hàng |
| **Horizontal Scaling 3 APIs (`BM-P3-12`)** | Nhóm B tăng **`2.12x`** RPS (`50.67` → `107.63`), `-81.7%` P50, chịu lỗi dừng 1 node | Nhóm A (chia chung `3.0` CPU cố định cho 3 JVM) giảm còn `76.91 RPS` | Tốn thêm RAM cho mỗi JVM (~`350–450 MiB`/node) + cửa sổ xóa cache `~202 ms` | Chỉ hiệu quả khi bổ sung thêm vCPU/tài nguyên thực và chia ngân sách kết nối DB hợp lý |
| **CQRS Read Model Projection (`BM-P3-13`)** | Tăng **`15.18x`** Dashboard RPS (`46.35` → `703.82`), giảm **`-99.97%`** dòng InnoDB quét | Dữ liệu thống kê có độ trễ *Eventual Consistency* (`~227 ms`) | Bảng projection `V9`, subscriber cập nhật và cơ chế rebuild đối soát | Bảng điều khiển báo cáo trên hàng chục nghìn đơn; cấm dùng cho kiểm tra tồn kho/thanh toán |

---

## 7. Danh Sách Sản Phẩm Bàn Giao & Vị Trí Lưu Trong Repository (`Mốc M2`)

```text
performance/results/kaggle_phase2/
├── ab_comparison_raw.json          # Raw JSON gốc tải về từ Kaggle CPU (3 lần lặp K01..K10)
├── AB_COMPARISON_REPORT.md         # Báo cáo Markdown tự sinh từ kaggle_run.py
├── ANALYSIS_AND_TRADEOFFS.md       # Bài phân tích 5 nhóm so sánh & bảng đánh đổi của Thành viên 2
└── charts/
    ├── generate_charts.py          # Script Python sinh biểu đồ tái lập được (editable source)
    ├── chart_01_kaggle_rps.png     # (+ .svg)
    ├── chart_02_kaggle_p95_p99.png # (+ .svg)
    ├── chart_03_kaggle_cpu_ram.png # (+ .svg)
    ├── chart_04_stock_locking.png  # (+ .svg)
    ├── chart_05_arch_models.png    # (+ .svg)
    ├── chart_06_async_scaling.png  # (+ .svg)
    ├── chart_07_resilience.png     # (+ .svg)
    └── chart_08_offloading_cqrs.png# (+ .svg)
```
*(Đồng thời cập nhật mã băm SHA-256 của `ab_comparison_raw.json` vào `docs/phase3/evidence-manifest.json` và gửi thông báo cho Thành viên 1 + Trưởng nhóm).*
