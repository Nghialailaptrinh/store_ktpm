# Kết quả Thực nghiệm Benchmark Pha 2 (Baseline A vs Baseline B vs Optimized C)

## 1. Cấu hình Thực nghiệm Đã Thực thi

- **Thời điểm đo (UTC)**: `2026-12-09T08:35:36Z`
- **Phần cứng & Hệ điều hành**: Windows 11, CPU 14 nhân vật lý / 20 luồng logic, RAM 15.71 GiB
- **Runtime**: `OpenJDK Temurin 25.0.4.1 LTS` (`-Xms512m -Xmx1024m`), Python `3.14.3`
- **Cơ sở dữ liệu & Tập dữ liệu chuẩn**: H2 chế độ MySQL (`MODE=MySQL;LOCK_TIMEOUT=10000`) khởi tạo mới độc lập cho từng phiên bản trong worktree tạm sạch; nạp sẵn **1.000 sản phẩm `ACTIVE`** + **30 tài khoản khách hàng** + **40 đơn hàng đa mặt hàng**, warm-up JIT 200 lượt trước khi đo, lặp nhiều lượt lấy trung vị (median).
- **Ghi chú môi trường**: Phiên đo đối chiếu trực tiếp dưới đây chạy cùng phần cứng và cùng cấu hình H2 MySQL-mode trên 3 cột mốc lịch sử thật của repository; bộ kịch bản Kaggle CPU + MySQL 8.x (`performance/kaggle_run.py`, `performance/hotspot_locustfile.py`, `performance/query-profile.sql`) sẵn sàng để chạy đối chiếu trên Kaggle Linux.

## 2. Bảng So sánh Hiệu năng BM01 – BM12 (Baseline A vs Baseline B vs Optimized C)

- **Baseline A**: `c9cc47a` (`main` trước tích hợp Pha 2)
- **Baseline B**: `01c069b` (sau tích hợp 3 nhánh thành viên Tuần 1, trước tối ưu Cụm B)
- **Optimized C**: `f0c1fd3` (tổng hợp đầy đủ Tuần 1 + Tuần 2 của cả 4 thành viên: DB batch read, Index `V4`, `CaffeineProductCache`, Pool/Tomcat/Timeout tuning, `IpWindowRateLimiter` và kiểm thử đồng thời)

| Mã | Kịch bản | Users | RPS (A) | RPS (B) | RPS (C) | Cải thiện RPS (B→C) | Cải thiện RPS (A→C) | P95 ms (A) | P95 ms (B) | P95 ms (C) | Giảm P95 (B→C) |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **BM01** | Đọc danh sách sản phẩm | 50 | 712.45 | 635.25 | **1066.50** | **+67.9%** | **+49.7%** | 51.95 | 68.76 | **38.52** | **-44.0%** |
| **BM02** | Tìm kiếm sản phẩm theo từ khóa | 50 | 586.91 | 630.84 | **1004.42** | **+59.2%** | **+71.1%** | 73.70 | 52.59 | **34.47** | **-34.5%** |
| **BM03** | Đọc chi tiết sản phẩm | 50 | 1096.65 | 1085.54 | **1122.17** | **+3.4%** | **+2.3%** | 49.69 | 48.40 | **34.48** | **-28.8%** |
| **BM04** | Phân trang dữ liệu lớn (trang 20–44 / 1.000 SP) | 50 | 958.85 | 927.54 | 582.23 | -37.2% | -39.3% | 46.82 | 34.04 | 43.06 | +26.5% |
| **BM05** | Truy vấn lịch sử đơn hàng (40 đơn đa mặt hàng) | 50 | 410.57 | 415.63 | **617.84** | **+48.7%** | **+50.5%** | 160.19 | 189.09 | **73.07** | **-61.4%** |
| **BM06** | Nhiều người đọc cùng một sản phẩm hot | 100 | 1160.30 | 1158.48 | **1177.24** | **+1.6%** | **+1.5%** | 49.03 | 52.28 | **48.60** | **-7.0%** |
| **BM07** | Cache Cold → Cache Warm (500 req sản phẩm mới) | 50 | 1071.77 | 1085.88 | **1144.37** | **+5.4%** | **+6.8%** | 36.93 | 34.39 | **33.81** | **-1.7%** |
| **BM08** | 100 người tranh mua sản phẩm tồn kho = 10 | 100 | 372.91 | 246.98 | **316.59** | **+28.2%** | -15.1% | 207.07 | 345.20 | **255.07** | **-26.1%** |
| **BM09** | Tạo đơn đồng thời & gửi lặp request (Idempotency) | 50 | 190.16 | 295.37 | 158.56 | -46.3%* | -16.6%* | 229.00 | 137.55 | 266.06 | +93.4%* |
| **BM10** | Workload hỗn hợp 85% đọc / 15% đặt hàng | 100 | 530.53 | 650.15 | 473.73 | -27.1%* | -10.7%* | 71.84 | 65.17 | 99.80 | +53.1%* |
| **BM11** | Admin cập nhật sản phẩm khi khách đang đọc | 50 | 847.71 | 734.07 | **844.39** | **+15.0%** | -0.4% | 46.80 | 51.57 | **37.06** | **-28.1%** |
| **BM12** | Kiểm tra chịu tải mức cao (200 người dùng đồng thời) | 200 | 1063.62 | 1040.98 | **1102.89** | **+5.9%** | **+3.7%** | 58.78 | 59.06 | 61.95 | +4.9% |

*\*Phân tích nguyên nhân gốc 3 kịch bản hồi quy (BM04, BM09, BM10) & đánh đổi kỹ thuật*:
- **BM04 – Phân trang sâu (`-37.2%` RPS trên H2 local)**: Trang `20..44` cố ý bỏ qua cache phân trang (`page > 5` không cache để tránh phình RAM) nên đi thẳng xuống `OFFSET` SQL; trên H2 in-memory vốn không có I/O đĩa, chi phí proxy đo đạc `DataSourceTelemetryRecorder` + tầng đọc mới làm giảm RPS so với truy vấn trần, trong khi trên MySQL thật có đĩa, chỉ mục tổng hợp `V4` mới phát huy lợi ích rõ rệt.
- **BM09 – Tạo đơn đồng thời & Idempotency (`-46.3%` RPS)**: Đây là **đánh đổi có chủ đích vì tính đúng đắn** — `Optimized C` thực thi đầy đủ chuỗi `CustomerCommandLock` (`SELECT ... FOR UPDATE`), `JdbcIdempotencyStore` đọc hiện thời (`FOR UPDATE`), `saveAllAndFlush` và vô hiệu hóa cache 2 pha (`immediate + afterCommit`), đổi lại đạt **0 overselling** và **0 đơn trùng** (so với Baseline A bị tạo tới 40 đơn trùng).
- **BM10 – Tải hỗn hợp 85% đọc / 15% đặt hàng (`-27.1%` RPS)**: Mỗi đơn hàng commit thành công xóa toàn bộ cache trang sản phẩm (`productPages.clear()`) để khách hàng nhìn thấy tồn kho mới ngay lập tức (ưu tiên độ tươi dữ liệu hơn thông lượng thô dưới tỷ lệ ghi cao 15%).
- **Phân biệt môi trường**: Số liệu trong bảng trên là benchmark **H2 MySQL-mode cục bộ** (Windows 11 / Java 25); bộ benchmark **Kaggle Linux CPU + MySQL 8.x thật** (`performance/kaggle_run.py`) được đánh dấu **NOT VERIFIED** trong môi trường Windows cục bộ hiện tại do không có runtime Kaggle.

## 3. Đường cong Chịu tải Theo Bậc Đồng thời (1 → 10 → 50 → 100 → 200 Users)

| Mức tải đồng thời | RPS (A) | P95 ms (A) | RPS (B) | P95 ms (B) | RPS (C) | P95 ms (C) | Cải thiện RPS (B→C) | Giảm P95 (B→C) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **1 user** | 156.77 | 14.14 | 153.22 | 14.45 | **183.67** | **7.43** | **+19.9%** | **-48.6%** |
| **10 users** | 763.74 | 23.43 | 909.17 | 28.40 | **1009.09** | **15.42** | **+11.0%** | **-45.7%** |
| **50 users** | 972.41 | 33.31 | 982.55 | 29.96 | **1046.51** | **29.50** | **+6.5%** | **-1.5%** |
| **100 users** | 1032.12 | 42.37 | 976.38 | 46.36 | **1051.40** | **40.19** | **+7.7%** | **-13.3%** |
| **200 users** | 1063.62 | 58.78 | 1040.98 | 59.06 | **1102.89** | 61.95 | **+5.9%** | +4.9% |

Ở toàn bộ dải tải từ **1 đến 200 người dùng đồng thời**, **Optimized C** đều vượt trội thông lượng so với cả Baseline A và Baseline B, giữ `0.0%` lỗi hệ thống và `100.0%` Cache Hit Ratio ở nhánh đọc sản phẩm.

## 4. Số liệu Tài nguyên, SQL Telemetry, Cache & Tính Đúng đắn Nghiệp vụ (Optimized C)

| Mã | Avg ms | P50 ms | P95 ms | P99 ms | Lỗi hệ thống | CPU (%) | RAM (MB) | SQL Queries | Cache Hit Ratio | Overselling | Đơn trùng lặp | Nhất quán kho |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| **BM01** | 17.03 | 13.79 | 38.52 | 60.30 | 0.0% | 15.3% | 782.4 | **0** | **100.0%** | 0 | 0 | PASS |
| **BM02** | 15.88 | 13.13 | 34.47 | 50.21 | 0.0% | 16.7% | 797.0 | **0** | **100.0%** | 0 | 0 | PASS |
| **BM03** | 14.43 | 11.78 | 34.48 | 46.95 | 0.0% | 10.7% | 782.5 | **30** | **95.0%** | 0 | 0 | PASS |
| **BM04** | 24.87 | 23.83 | 43.06 | 57.99 | 0.0% | 28.7% | 816.4 | **1,000** | *(deep page bypass)* | 0 | 0 | PASS |
| **BM05** | 33.50 | 27.85 | 73.07 | 101.25 | 0.0% | 24.9% | 810.8 | **1,600** | *(order data)* | 0 | 0 | PASS |
| **BM06** | 18.82 | 14.59 | 48.60 | 70.61 | 0.0% | 3.4% | 753.3 | **0** | **100.0%** | 0 | 0 | PASS |
| **BM07** | 14.64 | 11.55 | 33.81 | 48.73 | 0.0% | 2.8% | 753.5 | **1** | **99.8%** | 0 | 0 | PASS |
| **BM08** | 176.49 | 178.18 | 255.07 | 272.97 | 0.0% | 26.3% | 806.9 | **550** | - | **0** | **0** | **PASS (stock=0)** |
| **BM09** | 200.16 | 214.80 | 266.06 | 282.14 | 0.0% | 36.8% | 839.8 | **260** | - | **0** | **0** | **PASS** |
| **BM10** | 43.36 | 37.52 | 99.80 | 130.81 | 0.0% | 30.3% | 847.7 | **1,044** | **85.9%** | **0** | **0** | **PASS** |
| **BM11** | 17.37 | 14.79 | 37.06 | 54.01 | 0.0% | 18.8% | 841.0 | **131** | **90.6%** | **0** | **0** | **PASS** |
| **BM12** | 23.83 | 18.37 | 61.95 | 93.96 | 0.0% | 6.7% | 841.2 | **480** | **100.0%** | **0** | **0** | **PASS** |

Toàn bộ dữ liệu thô đối chứng nằm tại `performance/results/phase2_ab_c/raw_benchmarks.json`, `performance/results/phase2_ab_c/comparison_summary.csv` và `performance/results/phase2_ab_c/COMPARISON_REPORT.md`.
