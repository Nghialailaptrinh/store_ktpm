# 05 — Hướng Dẫn Nghiên Cứu Hệ Thống, Thuyết Trình & Diễn Tập (`Thành Viên 3`)

Tài liệu này giúp **Thành viên 3 (`Presenter & Demo Operator`)** nắm chắc bản chất kỹ thuật của toàn bộ hệ thống để **tự tin thuyết trình độc lập, dẫn dắt mạch demo và trả lời phản biện trôi chảy**, tuyệt đối không chỉ học thuộc chữ trên slide.

---

## 1. Lộ Trình Nghiên Cứu 15 Chủ Đề Từ Gốc Tới Ngọn (Khoảng 4–6 Giờ Tự Học Có Trọng Tâm)

Hãy đi theo đúng thứ tự từ `1` đến `15` dưới đây. Ở mỗi bước, mở đúng file mã nguồn và sơ đồ được chỉ định để thấy tận mắt hệ thống chạy thế nào:

| TT | Chủ đề | Tài liệu & Sơ đồ cần xem | Mã nguồn thực tế cần mở xem | Demo thực hành | Câu hỏi tự kiểm tra (Phải trả lời trôi chảy) |
|---:|---|---|---|---|---|
| **1** | **Nghiệp vụ cốt lõi Store KTPM** | [`00_TONG_QUAN_VA_TIEN_DO.md`](00_TONG_QUAN_VA_TIEN_DO.md) · Sơ đồ `D01` | [`Order.java`](../../src/main/java/vn/edu/sales/domain/model/Order.java), [`Product.java`](../../src/main/java/vn/edu/sales/domain/model/Product.java) | Duyệt web `http://localhost:8080` | Một đơn hàng đi qua những trạng thái nào? Giá và tồn kho do Frontend hay Backend quyết định? |
| **2** | **Vấn đề của kiến trúc ban đầu** | [`../phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md) · Sơ đồ `D02` | [`AdminDashboardController.java`](../../src/main/java/vn/edu/sales/api/order/AdminDashboardController.java) | Xem `/admin` Dashboard | Vì sao cộng doanh thu bằng vòng lặp các trang ở Frontend và không khóa giỏ hàng lại nguy hiểm khi tải lớn? |
| **3** | **Clean Architecture & Modular Monolith** | [`../phase3/architecture.md`](../phase3/architecture.md) Mục 2 · Sơ đồ `D05` | [`ArchitectureTest.java`](../../src/test/java/vn/edu/sales/ArchitectureTest.java) | Không cần demo UI | Vì sao nhóm chọn Modular Monolith thay vì Microservices? `ArchitectureTest` chặn những vi phạm gì? |
| **4** | **Concurrency, Locking & Idempotency** | [`09_KIEN_TRUC_VA_DESIGN_PATTERNS.md`](09_KIEN_TRUC_VA_DESIGN_PATTERNS.md) · Sơ đồ `D10` | [`OrderCommandService.java`](../../src/main/java/vn/edu/sales/application/service/OrderCommandService.java), [`OrderService.java`](../../src/main/java/vn/edu/sales/application/service/OrderService.java), [`CartService.java`](../../src/main/java/vn/edu/sales/application/service/CartService.java) | **Demo 1** (`demo-oversell`) | Tại sao phải khóa `CustomerCommandLock` trước rồi mới khóa `products` theo ID tăng dần? `Idempotency-Key` khác `PESSIMISTIC_WRITE` ở điểm nào? |
| **5** | **Cache-Aside & Tối ưu SQL (`V4`)** | [`../phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md) Mục 2.3 | [`InMemoryProductCache.java`](../../src/main/java/vn/edu/sales/infrastructure/cache/InMemoryProductCache.java), [`V4__query_indexes.sql`](../../src/main/resources/db/migration/V4__query_indexes.sql) | Xem tốc độ tải danh mục | Làm sao tránh Cache Stampede và tại sao chỉ được xóa cache **sau khi** transaction DB đã commit? |
| **6** | **Gatekeeper, API Gateway & BFF** | Sơ đồ `D06` | [`gatekeeper.conf`](../../deploy/nginx/gatekeeper.conf), [`storefront/route.ts`](../../frontend/src/app/bff/customer/storefront/route.ts), [`operations-overview/route.ts`](../../frontend/src/app/bff/admin/operations-overview/route.ts) | Gọi thử `/h2-console` nhận `403 JSON` | Gatekeeper khác API Gateway thế nào? Tại sao BFF tuyệt đối không được tính giá hay trừ kho? |
| **7** | **MySQL Primary–Replica & Sidecar** | Sơ đồ `D07`, `D15` | [`ReadWriteRoutingDataSource.java`](../../src/main/java/vn/edu/sales/infrastructure/persistence/ReadWriteRoutingDataSource.java), [`ReplicaHealthMonitor.java`](../../src/main/java/vn/edu/sales/infrastructure/persistence/ReplicaHealthMonitor.java), [`telemetry_collector.py`](../../deploy/sidecar/telemetry_collector.py) | **Demo 2** (Dừng Replica SQL Thread) | Vì sao vừa đặt hàng xong phải đọc trên Primary (`STRONG`) mà không đọc trên Replica (`EVENTUAL`)? Khi Primary chết, Replica có tự lên thay ghi không? |
| **8** | **Transactional Outbox & Pub/Sub** | Sơ đồ `D11` | [`JdbcOutboxEventStore.java`](../../src/main/java/vn/edu/sales/infrastructure/persistence/messaging/JdbcOutboxEventStore.java), [`RabbitMessagingCoordinator.java`](../../src/main/java/vn/edu/sales/infrastructure/messaging/RabbitMessagingCoordinator.java) | **Demo 4** (Pause RabbitMQ rồi đặt hàng) | Nếu gọi `rabbitTemplate.send` trực tiếp sau khi commit DB mà không có bảng `outbox_events` thì mất dữ liệu khi nào? |
| **9** | **Load Leveling, Priority Queue & Leased Workers (`V11`)** | [`../phase3/architecture.md`](../phase3/architecture.md) Mục 4.4 · Sơ đồ `D13` | [`BackgroundJobService.java`](../../src/main/java/vn/edu/sales/application/service/BackgroundJobService.java), [`JdbcBackgroundJobStore.java`](../../src/main/java/vn/edu/sales/infrastructure/persistence/job/JdbcBackgroundJobStore.java), [`RabbitJobWorkerCoordinator.java`](../../src/main/java/vn/edu/sales/infrastructure/messaging/RabbitJobWorkerCoordinator.java) | **Demo 5** (Import CSV & 2 Workers) | Làm sao chặn 2 worker chạy trùng 1 job? Nếu worker A đang chạy bị sập hoặc treo GC rồi tỉnh dậy muộn thì `claim_token` bảo vệ thế nào? |
| **10** | **Valet Key, Claim Check & CSV Pipeline** | Sơ đồ `D12` | [`ProductImageService.java`](../../src/main/java/vn/edu/sales/application/service/ProductImageService.java), [`S3SigV4Signer.java`](../../src/main/java/vn/edu/sales/infrastructure/storage/S3SigV4Signer.java), [`ProductImportPipeline.java`](../../src/main/java/vn/edu/sales/application/pipeline/ProductImportPipeline.java) | **Demo 3** (Mở DevTools Network upload ảnh) | Valet Key tiết kiệm `92.9%` lưu lượng API bằng cách nào? Claim Check giữ message RabbitMQ dưới `350 bytes` ra sao? |
| **11** | **ACL, Ambassador & Resilience4j** | Sơ đồ `D14` | [`OrderIntegrationService.java`](../../src/main/java/vn/edu/sales/application/service/OrderIntegrationService.java), [`ProviderResilienceCoordinator.java`](../../src/main/java/vn/edu/sales/infrastructure/integration/ProviderResilienceCoordinator.java), [`ambassador.conf.template`](../../deploy/nginx/ambassador.conf.template) | **Demo 6** (Circuit Breaker & Payment `UNKNOWN`) | Tại sao Retry đơn độc (`R1`) làm đối tác đang lỗi tệ hơn gấp 3 lần? Tại sao thanh toán timeout phải ghi `UNKNOWN` chứ không tự retry mã giao dịch mới? |
| **12** | **Throttling & Outbound Rate Limiting** | [`../phase3/pattern-traceability.md`](../phase3/pattern-traceability.md) | [`LoadAwareThrottlingFilter.java`](../../src/main/java/vn/edu/sales/infrastructure/security/LoadAwareThrottlingFilter.java) | Xem kết quả `BM-P3-10` & `BM-P3-11` | Server Throttling (Hysteresis hai ngưỡng) khác gì với Outbound Rate Limiting chia quota `18/N req/s`? |
| **13** | **Stateless Horizontal Scaling** | Sơ đồ `D09` | [`compose.scale.yaml`](../../compose.scale.yaml), [`gatekeeper-scale.conf`](../../deploy/nginx/gatekeeper-scale.conf) | **Demo 7** (3 API instances) | Vì sao 3 API chia ngân sách `7+7+6=20` kết nối DB và xóa cache cục bộ qua RabbitMQ mà không cần sticky session? |
| **14** | **CQRS Read Model Projection** | [`../phase3/benchmark-results.md`](../phase3/benchmark-results.md) (`BM-P3-13`) | [`JdbcSalesProjectionAdapter.java`](../../src/main/java/vn/edu/sales/infrastructure/persistence/order/JdbcSalesProjectionAdapter.java) | **Demo 7** (`/admin` CQRS Panel & Rebuild) | Vì sao CQRS giúp tăng `15.18x` RPS Dashboard trên 15.000 đơn nhưng tuyệt đối cấm dùng bảng CQRS để kiểm tra tồn kho? |
| **15** | **Đánh đổi & Giới hạn trung thực** | [`../phase3/architecture.md`](../phase3/architecture.md) Mục 5–6 | [`10_BO_CAU_HOI_PHAN_BIEN.md`](10_BO_CAU_HOI_PHAN_BIEN.md) | Tổng kết cuối bài nói | Nêu rành mạch 4 giới hạn trung thực của dự án và lý do vì sao Geode chỉ dừng ở mức `DESIGN_ONLY`. |

---

## 2. Cấu Trúc Bài Thuyết Trình Chuẩn & Phân Bổ Thời Gian (Mẫu 18 Phút)

- **Phút `00:00 – 02:30` (Mở đầu — Đặt vấn đề sắc bén, Slides 1–5)**:
  - Đừng mở đầu bằng cách đọc danh sách công nghệ. Hãy mở ngay bằng câu hỏi thực tế: *"Điều gì xảy ra với một website bán hàng thông thường khi 40 khách cùng bấm mua 10 chiếc bàn phím Flash Sale cuối cùng, khách bấm đúp nút thanh toán khi mạng chập chờn, trong khi Admin đang tải tệp CSV 10.000 sản phẩm và hãng vận chuyển bị treo?"*
  - Khẳng định kim chỉ nam xuyên suốt của nhóm: **Tính đúng đắn dữ liệu (Correctness) đặt lên hàng đầu**, sau đó mới tối ưu hiệu năng và mở rộng.
- **Phút `02:30 – 07:30` (Nền tảng Pha 2 — Clean Architecture, Concurrency, Cache, Biên & Cụm DB, Slides 6–12)**:
  - Đi nhanh qua lõi Clean Architecture (ArchUnit 6 luật) → xoáy sâu vào **cặp đôi Pessimistic Lock theo thứ tự ID + Idempotency-Key** → Cache-Aside xóa sau commit → Biên bảo mật Nginx Gatekeeper + BFF → Cụm MySQL Primary–Replica định tuyến `STRONG` vs `EVENTUAL`.
- **Phút `07:30 – 12:30` (Mở rộng Pha 3 — Bất đồng bộ, Tệp lớn, Chịu lỗi & Mở rộng ngang, Slides 13–16)**:
  - Nhấn mạnh 4 bước tiến kiến trúc: (1) **Transactional Outbox + Pub/Sub & Priority Queues**; (2) **Valet Key + Claim Check + Leased Competing Workers (`V11`) + 5-Stage CSV Pipeline**; (3) **ACL + Ambassador + Resilience4j (`R3`) + Đối soát `UNKNOWN`**; (4) **Stateless Load Balancing 3 APIs + CQRS Dashboard (`15.18x`)**.
  - Ở mỗi ý luôn nêu kèm **con số định lượng trung vị** và **chi phí đánh đổi** (không bao giờ tuyên bố mọi pattern đều làm tăng RPS).
- **Phút `12:30 – 16:30` (Live Demo Trực tiếp — Slide 17)**:
  - Trình diễn gọn, dứt khoát 3–4 kịch bản thuộc nhóm `DEMO_BAT_BUOC` đã dựng sẵn theo [`06_HUONG_DAN_DEMO.md`](06_HUONG_DAN_DEMO.md) (luôn có tab trình duyệt và terminal mở sẵn ở đúng vị trí).
- **Phút `16:30 – 18:00` (Đánh đổi, Giới hạn trung thực & Kết luận — Slide 18)**:
  - Chủ động nêu rõ những gì hệ thống đã kiểm chứng (`CI 7/7`, MySQL/RabbitMQ/S3 thật) và những giới hạn trung thực (chưa có auto-write failover khi Primary sập, multi-container trên 1 host, Geode ở mức thiết kế). Sự trung thực kỹ thuật luôn tạo thiện cảm rất lớn với hội đồng.

---

## 3. Quy Trình Diễn Tập & Phương Án Ứng Phó Sự Cố Khi Bảo Vệ (`Mốc M4`)

### 3.1. Chuẩn bị máy tính trước buổi bảo vệ 24 giờ và trước giờ vào phòng 30 phút
1. **Trước 24 giờ**:
   - Build và giữ ấm toàn bộ Docker images trên máy mang đi bảo vệ.
   - Quay màn hình chất lượng 1080p toàn bộ các Demo bắt buộc, đặt tên rõ ràng (`demo1_oversell_idempotency.mp4`, `demo3_5_valet_key_csv_jobs.mp4`, `demo4_6_outbox_resilience.mp4`, `demo2_7_replica_cqrs.mp4`) lưu sẵn trên Desktop VÀ trên 1 USB dự phòng.
   - Xuất thêm 1 bản Slide dạng `.pdf` lưu cạnh bản `.pptx`.
2. **Trước 30 phút vào phòng bảo vệ**:
   - Cắm sạc nguồn laptop, tắt chế độ Sleep/Battery Saver, tắt thông báo chat/pop-up.
   - Khởi động sẵn Docker stack của **Full Stack Pha 3 (`D08`)**, chạy `python scripts/prepare_demo_dataset.py seed`, đăng nhập sẵn 1 cửa sổ trình duyệt thường (tài khoản **Admin**) và 1 cửa sổ Incognito (tài khoản **Customer Demo 01**), phóng cỡ chữ trình duyệt và terminal lên `125%–150%` để hàng ghế cuối nhìn rõ.

### 3.2. Nguyên tắc xử lý sự cố "Quy tắc 15 giây"
- Nếu trong lúc Live Demo trên bục giảng gặp sự cố khách quan (máy chiếu giật, Docker Desktop trên máy treo, mất Wi-Fi khi cần kết nối ngoài): **tuyệt đối không loay hoay debug quá 15 giây trên sân khấu**.
- Bình tĩnh thông báo với giảng viên: *"Để đảm bảo thời lượng bảo vệ của hội đồng, em xin phép chuyển ngay sang bản ghi thực thi trực tiếp trên cùng môi trường Docker này đã chuẩn bị sẵn, và em có thể mở lại container ngay ở phần hỏi đáp"*, rồi mở ngay video `.mp4` tương ứng và tiếp tục thuyết minh trôi chảy.

---

## 4. Phối Hợp Trả Lời Phản Biện Cùng Trưởng Nhóm

1. **Nghe hết câu hỏi, xác nhận đúng trọng tâm, trả lời kết luận ngắn trong 1–2 câu đầu tiên** ("Dạ có / Dạ không, vì..."), sau đó mới giải thích cơ chế và nêu tên class / bài test chứng minh.
2. **Không bao giờ đoán mò hoặc nhận vơ tính năng chưa làm**: Nếu giảng viên hỏi *"Khi MySQL Primary chết thì hệ thống của nhóm tự chuyển ghi sang Replica đúng không?"*, trả lời dứt khoát: *"Dạ không ạ. Replica được bật cứng `super_read_only=ON` và chỉ phục vụ phân tải đọc Eventual Consistency. Khi Primary gặp sự cố, hệ thống fail-closed từ chối giao dịch ghi an toàn để tuyệt đối không xảy ra split-brain mất đơn hàng; nhóm đã ghi rõ giới hạn này trong tài liệu kiến trúc."*
3. **Phân vai hỗ trợ**:
   - **Thành viên 3**: Trả lời chính về luồng kiến trúc, lựa chọn pattern, kịch bản demo và ý nghĩa thực nghiệm.
   - **Thành viên 2**: Hỗ trợ khi hội đồng hỏi sâu về thông số cấu hình Kaggle, độ lệch chuẩn giữa các lần lặp hoặc chi tiết biểu đồ.
   - **Trưởng nhóm (Nguyễn Trung Nghĩa)**: Hỗ trợ mở nhanh đúng dòng code Java/SQL/Nginx và giải thích các chi tiết sâu về khóa giao dịch, fencing token `V11` và cấu hình CI.

---

## 5. Checklist Sản Phẩm Bàn Giao Của Thành Viên 3 (`Mốc M4`)

- [ ] Đã đọc hiểu và tự trả lời được 15 câu hỏi kiểm tra ở Mục 1 cùng tối thiểu 40/56 câu trong [`10_BO_CAU_HOI_PHAN_BIEN.md`](10_BO_CAU_HOI_PHAN_BIEN.md).
- [ ] Đã tự tay chạy thành công toàn bộ các kịch bản `DEMO_BAT_BUOC` và `DEMO_BO_SUNG` trên máy laptop thuyết trình.
- [ ] Đã xuất xong bộ video `.mp4` dự phòng rõ nét cho các kịch bản demo.
- [ ] Đã diễn tập bấm giờ trọn bài nói cùng cả nhóm khớp khung 15–20 phút.
- [ ] Đã chốt danh sách 5–10 câu hỏi hóc búa nhất cần Trưởng nhóm hỗ trợ mở code minh họa khi phản biện.
