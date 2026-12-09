# Hướng dẫn Tái lập Thực nghiệm Benchmark – Pha 2

## 1. Ba Phiên bản Đối chiếu Chuẩn

Bộ benchmark Pha 2 đánh giá độc lập ba mốc commit thực tế trong lịch sử Git của dự án:

- **Baseline A (`c9cc47a`)**: Phiên bản `main` ổn định cuối cùng của Pha 1 trước khi tích hợp các nhánh thành viên. (Lưu ý: commit `732a185` ngay sau đó trên `origin/main` thiếu file `IdempotencyConflictException.java` nên không biên dịch được; do đó `c9cc47a` được dùng làm mốc Baseline A thực thi).
- **Baseline B (`a56f42a`)**: Phiên bản đã hợp nhất đầy đủ 3 nhánh thành viên (`duykhanh_race_condition`, `frontend`, `duyanh-admin-frontend`) và sửa toàn bộ lỗi tương thích tích hợp, **trước khi** áp dụng các tối ưu DB, Index, Cache và Connection Pool của trưởng nhóm.
- **Optimized C (`f60a7bb`)**: Phiên bản sau khi hoàn thành toàn bộ tối ưu truy vấn, chỉ mục `V4`, Cache sản phẩm, tinh chỉnh HikariCP/Tomcat/timeout và telemetry.

## 2. Chạy Tự động Toàn bộ 12 Kịch bản (BM01 – BM12) trên Môi trường Local / CI

Script `performance/run_phase2_benchmarks.py` tự động tạo worktree tạm cho từng commit `A`, `B`, `C` (không làm bẩn thư mục làm việc hiện tại), đóng gói fat JAR riêng biệt, khởi chạy từng bản trên cùng cổng `18095` với tham số JVM cố định (`-Xms512m -Xmx1024m`), nạp cùng bộ dữ liệu chuẩn (`1.000` sản phẩm `ACTIVE` + `30` khách hàng + `40` đơn hàng đa mặt hàng), chạy warm-up JIT 200 lượt và lặp 3 lần lấy trung vị (median) cho các kịch bản ổn định:

```powershell
# Yêu cầu: JDK 21+, Python 3.11+ có sẵn urllib3 và psutil
python performance/run_phase2_benchmarks.py

# Hoặc tái tạo báo cáo đối chiếu từ tệp raw_benchmarks.json đã thu thập:
python performance/compare_benchmarks.py performance/results/phase2_ab_c
```

Tệp kết quả sinh ra tại `performance/results/phase2_ab_c/`:
- `raw_benchmarks.json`: Toàn bộ số liệu gốc của từng kịch bản BM01–BM12 và đường cong chịu tải 1 → 200 user trên cả A, B, C.
- `comparison_summary.csv`: Bảng CSV đối chiếu phần trăm cải thiện `B → C` và `A → C`.
- `COMPARISON_REPORT.md`: Báo cáo Markdown tổng hợp tự động.

## 3. Chạy Kiểm thử Tải trên Kaggle CPU Notebook (Cố định Phần cứng Linux + MySQL 8.x)

Để đối chiếu giữa các thành viên trên phần cứng cố định của Kaggle CPU Notebook với MySQL Server thật và Locust:

1. Đẩy nhánh `integration/phase2` lên GitHub.
2. Mở Kaggle Notebook mới (chế độ **CPU**, bật **Internet**).
3. Import notebook `performance/kaggle_load_test.ipynb` (hoặc clone repo tại commit cần đo `c9cc47a`, `a56f42a`, `f60a7bb`) và chạy:

```bash
# Chạy bộ tải chuẩn 4 pha (smoke / baseline / main / high) với MySQL 8.x:
python3 performance/kaggle_run.py

# Hoặc chạy riêng kịch bản điểm nóng Pha 2 bằng Locust:
locust -f performance/hotspot_locustfile.py --headless --host http://127.0.0.1:18080 -u 100 -r 10 -t 120s
```

4. Kiểm tra kế hoạch thực thi truy vấn (`EXPLAIN`) trực tiếp trên MySQL bằng script:

```bash
mysql -u single_store_team_user -p single_store_team < performance/query-profile.sql
```

## 4. Nguyên tắc Đảm bảo Tính Khoa học và Tái lập

- **Cùng điều kiện phần cứng & JVM**: Cùng máy chủ, cùng phiên bản JDK, cùng giới hạn bộ nhớ `-Xms512m -Xmx1024m`.
- **Cô lập dữ liệu hoàn toàn**: Mỗi phiên bản khởi tạo một cơ sở dữ liệu mới tinh và nạp lại đúng `1.000` sản phẩm + `40` đơn hàng trước khi đo; các kịch bản có ghi dữ liệu (`BM07`, `BM08`, `BM09`, `BM10`, `BM11`) tạo mặt hàng riêng biệt để không làm sai lệch nhau.
- **Tách biệt lỗi hệ thống và từ chối nghiệp vụ hợp lệ**: Trong `BM08` (tồn kho = 10, 100 người mua cùng lúc), mã HTTP `409 Conflict` của 90 yêu cầu hết hàng được ghi nhận là **từ chối hợp lệ (`valid_rejections_409`)**, không gộp chung với lỗi hệ thống (`5xx`).
- **Đo trực tiếp từ Runtime Telemetry**: Số câu lệnh SQL thực thi (`X-Sql-Queries`), thời gian SQL (`X-Sql-Time-Us`), trạng thái HikariCP (`X-Pool-Total`) và tỷ lệ trúng Cache (`X-Cache-Hit-Rate`) trên phiên bản C được đọc trực tiếp từ bộ đếm nội bộ của ứng dụng.
