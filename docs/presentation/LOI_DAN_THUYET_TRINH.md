# Lời Dẫn Thuyết Trình Bảo Vệ Đồ Án — Store KTPM (`Slide 1` → `18`)

- **Khớp chính xác 1–1 khung `18` trang** tại [`../phan-cong/TV1_README_NOI_DUNG_SLIDE.md`](../phan-cong/TV1_README_NOI_DUNG_SLIDE.md) (Mục 5.2).
- **Khớp 100% với Speaker Notes** nhúng sẵn trong [`Store_KTPM_Bao_Ve_Kien_Truc.pptx`](Store_KTPM_Bao_Ve_Kien_Truc.pptx) và bản xuất [`Store_KTPM_Bao_Ve_Kien_Truc.pdf`](Store_KTPM_Bao_Ve_Kien_Truc.pdf).
- **Thời lượng mục tiêu**: `15–17 phút` (`~45–60 giây/slide`) + `4–5 phút` cho `4` Demo bắt buộc (`Demo 1, 3, 4, 5`).
- **Quy tắc 7 bước bắt buộc cho Slide 7–15**:
  ```text
  1. Vấn đề thực tế → 2. Hạn chế cách cũ → 3. Giải pháp lựa chọn → 4. Cơ chế hoạt động
  → 5. Implementation thực tế → 6. Kết quả thực nghiệm → 7. Chi phí đánh đổi
  ```

---

## Slide 1 — Store KTPM — Kiến trúc TMĐT Chịu tải & Chịu lỗi *(~45s)*
- **Thông điệp chính**: Modular Monolith · Clean Architecture · Distributed Patterns

[Mở đầu] Kính chào thầy Trần Mạnh Cường và hội đồng. Hôm nay nhóm trình bày đồ án môn Kiến trúc phần mềm: Store KTPM — hệ thống thương mại điện tử chịu tải và chịu lỗi.

[Định vị] Thay vì giới thiệu chức năng CRUD hay lý thuyết sách giáo khoa, bài trình bày kể câu chuyện tiến hóa kiến trúc qua 3 pha trên nền Modular Monolith tuân thủ Clean Architecture.

[Bằng chứng] Hệ thống gồm 77 REST APIs, 4 BFF, 24 mẫu kiến trúc thực thi và 7/7 CI jobs PASS trên hạ tầng Docker thật. Trước hết, mời thầy xem nhanh phạm vi bài toán làm nền cho các thách thức kiến trúc.

---

## Slide 2 — Tổng quan bài toán Store KTPM (Customer & Admin) *(~45s)*
- **Thông điệp chính**: Phạm vi nghiệp vụ đầy đủ làm nền cho bài toán tương tranh & chịu lỗi (77 REST + 4 BFF, V1–V11).

[Bối cảnh] Để bài toán kiến trúc sát thực tế, Store KTPM bao phủ trọn vòng đời một cửa hàng trực tuyến.

[Chỉ sơ đồ D01] Bên trái là Khách hàng và Quản trị viên đi qua một cổng :8080 duy nhất. Ở giữa là nền tảng gồm 77 REST APIs kiểm chứng OpenAPI tự động, 4 BFF và 11 migrations V1–V11. Bên phải là 4 dịch vụ đối tác ngoài: Thanh toán, Vận chuyển, Email giới hạn 20 req/s và hệ thống đơn cũ LEG-*.

[Chuyển ý] Chính sự kết hợp giữa mua hàng đồng thời và phụ thuộc 4 đối tác ngoài tạo ra 5 thách thức ở slide tiếp theo.

---

## Slide 3 — Vấn đề thực tế & Yêu cầu phi chức năng *(~50s)*
- **Thông điệp chính**: Ưu tiên bất biến: Correctness → Consistency → Security → Reliability → Maintainability → Performance.

[Vấn đề] Một web CRUD đơn giản sẽ vỡ ngay trước 5 tình huống bên trái: tranh mua Flash Sale gây oversell, mạng lag gây trùng đơn hoặc trừ tiền hai lần, truy vấn N+1 làm đơ DB, upload ảnh/CSV chiếm luồng HTTP, và đối tác thanh toán treo kéo sập cả cửa hàng.

[Yêu cầu NFR] Vì vậy nhóm đặt thước đo định lượng ở bảng bên phải theo đúng 6 bậc ưu tiên: Correctness đứng đầu (0 oversell, 0 trừ tiền trùng), sau đó đến Consistency, Security, Reliability, Maintainability rồi mới tới Performance.

[Chuyển ý] Hãy nhìn kiến trúc ban đầu để thấy rõ vì sao nó không đáp ứng được các yêu cầu này.

---

## Slide 4 — Kiến trúc ban đầu & Các điểm nghẽn *(~45s)*
- **Thông điệp chính**: Baseline A/B (CRUD thuần) vỡ toàn vẹn dữ liệu và độ trễ khi có tương tranh đồng thời.

[Bối cảnh] Sơ đồ D02 mô tả kiến trúc ban đầu tại mốc Baseline B (commit 01c069b1).

[Chỉ sơ đồ] Trình duyệt gọi thẳng tới cả cổng 3000 lẫn cổng 18080 mà không qua Gatekeeper. Admin Dashboard phải gọi lặp O(N) trang đơn hàng để cộng doanh thu bằng JavaScript. Ở tầng backend, mọi lượt đọc và ghi dồn vào một MySQL duy nhất, thiếu khóa giỏ hàng, thiếu Index V4 và chưa có Cache.

[Chuyển ý] Nhóm giữ nguyên mốc này làm Before đối chứng, rồi tiến hóa kiến trúc theo lộ trình 3 pha rõ ràng.

---

## Slide 5 — Lộ trình tiến hóa kiến trúc qua 3 pha *(~55s)*
- **Thông điệp chính**: Mỗi pha giải quyết dứt điểm một lớp vấn đề và ghim Commit SHA để đo lường công bằng.

[Lộ trình 3 pha] Quá trình nâng cấp được chia 3 pha ghim bằng Commit SHA bất biến.

[Chỉ sơ đồ D03 — Pha 2] Sơ đồ D03 minh họa kiến trúc sau Pha 2 (Candidate C, commit f0ee1065): nhóm đóng cửa bằng Nginx Gatekeeper :8080, thêm 2 BFF, khóa tồn kho Pessimistic, Idempotency, Cache-Aside, cụm MySQL GTID Primary–Replica và Telemetry Sidecar — đạt 191/191 tests PASS.

[Pha 3] Đóng băng Candidate C giúp Thành viên 2 đo đối chứng Kaggle công bằng, trước khi Pha 3 mở rộng sang bất đồng bộ và chịu lỗi. Tiếp theo là kiến trúc tổng thể cuối cùng D04.

---

## Slide 6 — Kiến trúc tổng thể cuối cùng *(~55s)*
- **Thông điệp chính**: Modular Monolith giữ ACID ở lõi; tách riêng biên, S3 nhị phân, RabbitMQ và proxy đối tác ngoài.

[Toàn cảnh D04] Đây là kiến trúc logic cuối cùng của Store KTPM sau Pha 3.

[Chỉ sơ đồ] Mọi metadata đi qua cổng 8080 duy nhất vào Next.js BFF và 1 đến N Spring Boot APIs phi trạng thái; riêng tệp nhị phân ảnh và CSV đi vòng thẳng tới S3 cổng 19000. Bên phải là 3 mặt phẳng chuyên biệt: cụm MySQL Primary–Replica, RabbitMQ cùng Competing Workers, và Nginx Ambassador gọi 4 đối tác ngoài.

[Quyết định] Giữ Modular Monolith ở lõi giúp bảo toàn giao dịch ACID mà không dính bẫy Microservices quá sớm. Từ Slide 7 đến 15, nhóm phân tích sâu từng lớp theo đúng 7 bước.

---

## Slide 7 — Clean Architecture & Modular Monolith *(~55s)*
- **Thông điệp chính**: Tách tuyệt đối Domain thuần Java khỏi hạ tầng và cưỡng chế tự động bằng 6/6 luật ArchUnit.

[1. Vấn đề] Thêm MySQL Replica, S3, RabbitMQ và Resilience4j dễ làm lõi nghiệp vụ dính chặt vào framework.

[2. Hạn chế cách cũ] Monolith không ranh giới dễ để Controller gọi SQL hoặc trộn DTO ngoài vào Entity.

[3. Giải pháp] Modular Monolith theo Clean Architecture.

[4. Cơ chế] Theo D05, Domain thuần Java ở lõi; Application mở Outbound Ports; Infrastructure triển khai Port.

[5. Implementation] vn.edu.sales.{domain, application, infrastructure, api, config}, nối dây DI tại config, kiểm tra bằng ArchitectureTest.java.

[6. Thực nghiệm] 6/6 luật ArchUnit PASS trên CI, 0 chu trình persistence.*, đổi H2/MySQL không sửa Domain.

[7. Đánh đổi] Thêm mã chuyển đổi Port/Adapter và chưa deploy độc lập từng module.

---

## Slide 8 — Concurrency & Chống bán vượt tồn kho (Oversell) *(~60s)*
- **Thông điệp chính**: 54 lượt đo MySQL 8.4: Pessimistic Lock (sorted IDs) đạt 0 oversell, 0 deadlock, P95 ổn định và đủ sổ cái.

[1. Vấn đề] Khi Flash Sale, hàng chục khách cùng mua một sản phẩm tồn ít hoặc nhiều sản phẩm giao nhau.

[2. Hạn chế cách cũ] Trừ không khóa gây oversell; khóa sai thứ tự (A,B) và (B,A) gây deadlock InnoDB.

[3. Giải pháp] Đo đối chứng 3 chiến lược khóa (Pessimistic, Atomic, Optimistic) trên MySQL 8.4.

[4. Cơ chế] Khóa độc quyền dòng sản phẩm theo thứ tự productId tăng dần để cắt vòng chờ deadlock.

[5. Implementation] OrderService.java, ProductRepository.findAllByIdsForUpdate(...) và compare_stock_locking.py.

[6. Thực nghiệm] 54 lượt đo: Optimistic vỡ bão retry (1.737 xung đột, 135 đơn hủy ở High, P95 113.5 ms ở Multi); Atomic không khóa đọc stock_before/after cho sổ cái; Pessimistic đạt 0 oversell, 0 deadlock.

[7. Đánh đổi] Đơn cùng mua 1 SKU nóng phải chờ tuần tự tại InnoDB (P95 42.8 ms).

---

## Slide 9 — Quản lý Transaction & Idempotency *(~55s)*
- **Thông điệp chính**: Tuần tự hóa theo userId (CustomerCommandLock) + Idempotency-Key SHA-256 triệt tiêu đơn trùng khi retry.

[1. Vấn đề] Khách bấm đặt hàng 2 lần khi mạng lag, hoặc mở 2 tab vừa sửa giỏ vừa checkout.

[2. Hạn chế cách cũ] Khóa sản phẩm đơn thuần không chặn được tạo 2 đơn trùng hoặc lệch giỏ.

[3. Giải pháp] Kết hợp CustomerCommandLock theo userId với bảng order_idempotency.

[4. Cơ chế] Theo D10, 1 TX khóa userId trước, kiểm tra khóa K1 kèm SHA-256: trùng payload trả đơn cũ, đổi payload trả 409; K1 mới mới trừ kho và xóa giỏ.

[5. Implementation] OrderCommandService.java, CartService.java, bảng order_idempotency và checkoutKey.test.mjs.

[6. Thực nghiệm] 7/7 MySQL Concurrency IT PASS, 0 đơn trùng, rollback 100%; số Kaggle K06–K08 ghép từ TV2.

[7. Đánh đổi] Thêm 1 dòng DB mỗi đơn và tuần tự hóa lệnh ghi theo từng user.

---

## Slide 10 — Tối ưu Truy vấn SQL & In-Memory Cache-Aside *(~55s)*
- **Thông điệp chính**: Composite Index V4 + batch khử N+1 + Single-Flight Cache (xóa sau commit) giảm mạnh tải đọc MySQL.

[1. Vấn đề] Hơn 80% lưu lượng là đọc danh mục, lịch sử đơn và lịch sử kho.

[2. Hạn chế cách cũ] Baseline B bị N+1 order_items, filesort và cộng tiền O(N) trang ở JS.

[3. Giải pháp] Flyway V4 composite index, batch IN, SQL aggregate O(1) và Cache-Aside Single-Flight.

[4. Cơ chế] Đơn hàng dùng backward index scan + batch IN; cache khóa per-key chống stampede và xóa ở afterCommit.

[5. Implementation] V4__query_indexes.sql, JdbcOrderStore.java, AdminDashboardQueryService.java và InMemoryProductCache.java.

[6. Thực nghiệm] EXPLAIN MySQL 8.4: lịch sử kho ~0.16–0.19 ms; đo local BM01 +67.9%, BM05 P95 -61.4%; chờ bảng Kaggle K01–K05, K10 từ TV2.

[7. Đánh đổi] LIMIT/OFFSET sâu vẫn tuyến tính theo offset; cache tốn RAM JVM.

---

## Slide 11 — Biên bảo mật: Gatekeeper, API Gateway & BFF *(~55s)*
- **Thông điệp chính**: Một cổng công khai :8080 duy nhất chặn mọi đường nội bộ; 4 BFF gom song song phi nghiệp vụ.

[1. Vấn đề] Mở thẳng backend và DB dễ lộ endpoint nội bộ và buộc UI gọi tuần tự nhiều API.

[2. Hạn chế cách cũ] Baseline B thiếu cổng biên tập trung và trả lỗi HTML thiếu nhất quán.

[3. Giải pháp] Nginx Gatekeeper/Gateway :8080 duy nhất (tùy chọn WAF) kèm Next.js BFF.

[4. Cơ chế] Theo D06, cổng :8080 lọc WAF, chặn 403 JSON đường dẫn nội bộ rồi định tuyến qua mạng kín edge_net.

[5. Implementation] deploy/nginx/gatekeeper.conf, compose.waf.yaml và 4 route frontend/src/app/bff/*.

[6. Thực nghiệm] BM-P3-14: WAF chặn 7/7 tấn công, 0/450 false positive tiếng Việt, chỉ +0.79 ms P50; 7/7 Node BFF PASS.

[7. Đánh đổi] Thêm ~1 ms hop proxy và ~177 MiB RAM Next.js; không thay JWT/IDOR ở Spring Security.

---

## Slide 12 — MySQL Primary–Replica GTID & Sidecar *(~55s)*
- **Thông điệp chính**: Tách chặt STRONG (Primary) và EVENTUAL (Replica) với 5 điều kiện sức khỏe + fail-safe tức thì.

[1. Vấn đề] Tải đọc danh mục lớn tranh chấp kết nối và I/O với giao dịch đặt hàng trên MySQL Primary.

[2. Hạn chế cách cũ] Đẩy bừa mọi đọc sang Replica làm khách vừa đặt xong không thấy đơn do trễ nhân bản.

[3. Giải pháp] Cụm MySQL 8.4 Primary–Replica GTID, Consistency Routing (D15) và Telemetry Sidecar.

[4. Cơ chế] Theo D07, Write/STRONG về Primary; đọc EVENTUAL sang Replica khi đủ 5 đ/k sức khỏe, lỗi tự fail-safe về Primary.

[5. Implementation] ReadWriteRoutingDataSource.java, ReplicaHealthMonitor.java và scripts/telemetry_collector.py.

[6. Thực nghiệm] ARCH-4 chuyển 100% W2 sang Replica (CPU Pri còn 25%); ARCH-5 (180s) đạt 1.128,7 RPS, 134.012 SQL Replica, 0 oversell, Sidecar 0.02% CPU.

[7. Đánh đổi] Thêm ~575 MiB RAM Replica và chưa có auto-write failover khi Primary chết.

---

## Slide 13 — Transactional Outbox, Pub/Sub & Background Jobs *(~60s)*
- **Thông điệp chính**: 1 MySQL TX xóa dual-write; Competing Workers dùng khóa thuê bao claim_token fencing V11.

[1. Vấn đề] Gửi thông báo hay xuất báo cáo trong HTTP checkout làm chậm đặt hàng và mất tin khi broker sập.

[2. Hạn chế cách cũ] Commit DB rồi mới gọi RabbitMQ dính dual-write; FIFO chung làm việc HIGH kẹt sau LOW.

[3. Giải pháp] Transactional Outbox dùng chung cho Events & Jobs, Priority Queues và Competing Workers V11.

[4. Cơ chế] Theo D11 và dải D13: ghi nghiệp vụ + outbox trong 1 TX; publisher quét SKIP LOCKED; worker giữ claim_token 30s, crash có Sweeper phục hồi.

[5. Implementation] JdbcOutboxEventStore.java, RabbitMessagingCoordinator.java, BackgroundJobService.java và V11.

[6. Thực nghiệm] Checkout +29.7% RPS, API P95 -77.5%, 4 workers 3.00x, HIGH chờ -60.4%, F12 0 chạy trùng.

[7. Đánh đổi] Thêm 1 INSERT outbox trong TX và trễ hội tụ ~200–550 ms.

---

## Slide 14 — Valet Key, Claim Check & CSV Pipeline 5 Trạm *(~60s)*
- **Thông điệp chính**: Tách luồng nhị phân ảnh/CSV sang S3 khỏi API và RabbitMQ; nhập 10.000 dòng theo lô Savepoint.

[1. Vấn đề] Tải ảnh MB và nhập CSV 10k dòng qua API và RabbitMQ làm cạn băng thông và nghẽn checkout.

[2. Hạn chế cách cũ] Multipart truyền 2 chặng qua API; CSV chèn từng dòng tạo 93.310 SQL mất 85 giây.

[3. Giải pháp] Valet Key cho ảnh, Claim Check qua RabbitMQ cho CSV và Pipes & Filters 5 trạm.

[4. Cơ chế] Theo D12, trình duyệt xin SigV4 rồi PUT thẳng S3 :19000; RabbitMQ chỉ chuyển Claim Check <300B; Worker stream qua 5 trạm chèn lô 100 dòng + Savepoint.

[5. Implementation] S3SigV4Signer.java, ProductImageService.java và ProductImportPipeline.java.

[6. Thực nghiệm] BM-P3-01 giảm -92.9% NetIO API; BM-P3-06 nhanh 26.5x (3.22s) và giảm -98.4% SQL.

[7. Đánh đổi] File nhỏ 256 KB thêm 1 round-trip xin URL; magic bytes chưa thay re-encode ảnh.

---

## Slide 15 — ACL, Ambassador, Resilience4j & Throttling *(~60s)*
- **Thông điệp chính**: Không giữ DB TX qua mạng; cô lập đối tác lỗi và đối soát trạng thái UNKNOWN chống trừ tiền 2 lần.

[1. Vấn đề] Cổng thanh toán timeout, vận chuyển lỗi 500 hay email trần 20 req/s dễ kéo sập shop nếu gọi giữ DB TX.

[2. Hạn chế cách cũ] Retry mù khuếch đại lỗi 3x (84 gọi) và dễ trừ tiền 2 lần khi timeout sau gửi.

[3. Giải pháp] 4 ACL, Nginx Ambassador, Resilience4j (CB + Bulkhead), Email Limiter và Hysteresis Throttling.

[4. Cơ chế] Theo D14, commit PENDING rồi nhả DB conn; gọi mạng qua Ambassador giữ API key; timeout chuyển UNKNOWN chờ đối soát khóa gốc.

[5. Implementation] OrderIntegrationService.java, ProviderResilienceCoordinator.java, LoadAwareThrottlingFilter.java và ambassador.conf.

[6. Thực nghiệm] CB cắt -95.2% lỗi; Bulkhead cứu Core +67.7%; Email 48/48 không 429; Throttling -61.7% P50.

[7. Đánh đổi] Tính năng phụ bị trả 503 nhanh khi quá tải để cứu luồng mua hàng.

---

## Slide 16 — Tổng hợp Thực nghiệm, Scaling & CQRS *(~55s)*
- **Thông điệp chính**: Mở rộng ngang chỉ hiệu quả khi cấp đủ tài nguyên theo node; CQRS tăng tốc đọc tổng hợp 15.18x.

[Bối cảnh] Slide 16 tổng hợp bức tranh định lượng về mở rộng ngang và tối ưu đọc dữ liệu lớn.

[Giải thích BM-P3-12] Lưu ý mốc 1 API của Nhóm A (112.4 RPS) cao hơn Nhóm B (50.7) vì Nhóm A cấp sẵn trọn 3 CPU cho 1 node duy nhất; khi chia chung 3 CPU đó cho 3 JVM, RPS tụt còn 76.9 do context-switch. Ngược lại ở Nhóm B, cấp thêm 1.5 CPU và 10 DB conns mỗi node giúp scale 2.12 lần (107.6 RPS), xóa cache liên node ~202 ms.

[CQRS & Kaggle] Trên 15.001 đơn hàng, CQRS Read Model tăng tốc 15.18x và giảm 99.97% dòng InnoDB quét. Khung bên phải giữ chỗ để ghép biểu đồ Kaggle K01–K10 từ Thành viên 2.

---

## Slide 17 — Kiểm thử Tự động (CI 7/7) & Kịch bản Demo *(~50s)*
- **Thông điệp chính**: Mọi cam kết kiến trúc được bảo vệ bằng kiểm thử hạ tầng thật (0 failed, 0 skipped).

[Kiểm thử CI 7/7] Mọi cam kết kiến trúc đều được khóa bằng 7/7 GitHub Actions CI jobs PASS trên commit đóng băng 3195d49d (Core CI run 49104032125 và Release run 49104032111).

[Số liệu không cộng trùng] Tổng cộng 253 Java tests (163 Unit + 90 Integration trên MySQL 8.4, RabbitMQ 4 và Silo S3 thật), 79 Python tests, 7 Frontend Node tests và 4 Playwright E2E — tất cả 0 failed, 0 skipped.

[Demo] Bên phải là 4 kịch bản Live Demo bắt buộc (#1, #3, #4, #5) cùng 3 kịch bản mở rộng (#2, #6, #7) sẵn sàng trình diễn ngay sau phần kết luận.

---

## Slide 18 — Đánh đổi, Hạn chế trung thực & Kết luận *(~55s)*
- **Thông điệp chính**: Không có kiến trúc miễn phí — nắm rõ đánh đổi và giới hạn kỹ thuật là giá trị cốt lõi của đồ án.

[Đánh đổi] Mọi giải pháp đều có chi phí: bảng trên tổng kết rõ lợi ích và đánh đổi của Lock, Valet Key, Outbox/CQRS và Load Balancing.

[4 giới hạn] Nhóm công bố thẳng: GTID chỉ phân tải đọc chưa auto-write failover; 3 APIs đo trên 1 host và Geode ở mức thiết kế; messaging at-least-once + idempotent; đối tác dùng simulator và magic bytes.

[Kết luận] Modular Monolith kỷ luật kết hợp đúng mẫu phân tán giúp đạt 0 oversell, 0 trùng đơn và chịu lỗi cao. Cảm ơn thầy và hội đồng, nhóm xin chuyển sang phần Live Demo.

---
