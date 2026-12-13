# Biên bản nghiệm thu STORE_KTPM · 13/12/2026

**Chưa đề nghị phát hành hoặc merge các sửa đổi mới.** Kết quả dưới đây phân biệt kiểm thử cục bộ, CI và dữ liệu lịch sử.

## Mốc kiểm toán

- Nhánh `feature/phase3-advanced-architecture`. Batch 0 trước commit storage b41a2d3 là `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4`. Xuất riêng src và pom.xml bằng git archive, chạy Maven test offline đạt 152 test. Chưa tìm thấy run push hoặc pull_request 5/5 theo SHA này. Cần xác nhận CI, Primary–Replica, Sidecar, giao diện và Kaggle tại đúng mốc trước khi đóng băng baseline Pha 2.
- Mốc Pha 3 đầu đợt `0e561fe1704da9d38170f2e40a6c502664410c94`. GitHub Actions 48990004278 có 5 job đạt (PASS_CI chỉ cho mốc này). PR #9 đã được merge lúc 22:34 ngày 12/12/2026 giờ Việt Nam vào main, merge SHA `a5225eed9a8e73f411c5922ac5562b3eaafa9bb7`. Cần review riêng diff mới.
- SHA mã nguồn kiểm thử `cf8697e1486079438042e11d05db8fd6a30927ac`. Tra commit chứa chính biên bản bằng `git log -1 --format=%H -- docs/phase3/release-acceptance.md`. Các thay đổi sau SHA mã nguồn chỉ gồm tài liệu và kết quả đo.

## Đối chiếu lỗi và bằng chứng

PASS_LOCAL chỉ xác nhận các tình huống đã nêu. NOT_VERIFIED bao gồm yêu cầu mới kiểm tra được một phần.

| ID | Vấn đề | File liên quan | Nguyên nhân gốc | Giải pháp | Test tái hiện | Kết quả |
|---|---|---|---|---|---|---|
| Q00 | Baseline | pom.xml, workflows | PR gộp hai pha | Tách SHA và kết quả | 152 test Batch 0, thiếu CI cùng SHA | NOT_VERIFIED |
| Q01 | Thu tiền trùng | OrderIntegrationService, JdbcFulfillmentIntegrationStore | Các bước kiểm tra và ghi xen kẽ | Khóa order khi tạo attempt, giữ cùng khóa provider, gọi ngoài giao dịch | concurrentCustomersRetriesShareOneCharge và verify_two_instance_payment.mjs, thiếu thử giết tiến trình ở từng điểm | NOT_VERIFIED |
| Q02 | Hủy đồng thời với trả tiền hoặc giao | OrderService, OrderIntegrationService, V10 | Thiếu điểm đồng bộ | Khóa order, chặn hủy khi đã đặt giao hoặc tiền chưa rõ/đã thu, báo giá trước giữ chỗ | MySqlConcurrencyIT và ExternalIntegrationResilienceApiIT, thiếu ma trận đua ba chiều | NOT_VERIFIED |
| Q03 | Đối soát ghi đè kết quả | PaymentAclAdapter, JdbcFulfillmentIntegrationStore | Phản hồi muộn, suy diễn từ 404/422 | Chỉ cập nhật trạng thái đang hoạt động, đọc lại attempt, kiểm tra tiền và biên nhận | pendingAttemptSurvivesRetryAndMissingProviderRecord, timeout rồi đối soát, AntiCorruptionLayerTranslationTest. Thiếu crash tại mỗi điểm commit | NOT_VERIFIED |
| Q04 | Mất email | NotificationEventSubscriber | Đánh dấu xử lý trước khi gửi ngoài | Ghi yêu cầu email vào outbox, gửi với khóa NOTIF-EMAIL theo ID | Fan-out và redelivery, thiếu crash ngay sau khi provider nhận email | NOT_VERIFIED |
| Q05 | DLQ và outbox | RabbitMessagingCoordinator, JdbcOutboxEventStore, ConfirmedPublisher | ACK quá sớm hoặc chủ cũ ghi đè | Mandatory, confirm, kiểm tra return, token từng claim và SKIP LOCKED | RealRabbitMqPubSubOutboxIT, expiredOwnerCannotOverwriteReclaimedEvent. Thiếu ngắt mạng đúng lúc chuyển DLQ | NOT_VERIFIED |
| Q06 | CI bỏ qua tích hợp | release-integration.yml | Dịch vụ thật cần bật riêng | Workflow và stack tạm | Chưa có run cho SHA mới | NOT_VERIFIED |
| Q07 | Constructor và N+1 | OrderService, ProductService, ProductQueryService | Khởi tạo thiếu port tạo đường xử lý khác | Constructor đầy đủ và truy vấn theo lô | OrderServiceTest, ProductServiceTest, ProductCacheTest. Chưa đo số SQL mọi luồng | NOT_VERIFIED |
| Q08 | Phụ thuộc module | ArchitectureTest | Luật tầng chưa bao quát chu trình tính năng | Thêm luật persistence và port | 6 luật ArchUnit, chưa phủ toàn bộ module nghiệp vụ | NOT_VERIFIED |
| Q09 | Quá nhiều trách nhiệm | RabbitMessagingCoordinator | Topology, consumer, publisher và telemetry chung | Tách ACK và xác nhận phát, còn nhiều trách nhiệm chung | RabbitMQ IT kiểm tra hành vi, cần tiếp tục tách theo vòng đời | NOT_VERIFIED |
| Q10 | Tiêm lỗi | DeliveryAcknowledgement, RealRabbitMqPubSubOutboxIT | Logic crash/poison trong runtime | Spy ở test đóng channel thật, dữ liệu lỗi thật, endpoint benchmark tắt mặc định | Pre-ACK và poison. Chưa xác minh mọi cấu hình khi bật nhầm benchmark | NOT_VERIFIED |
| Q11 | Lịch sử kho không giới hạn | JdbcInventoryStore, InventoryController, adminApi.ts, page.tsx | Tải cả danh sách | LIMIT/OFFSET, lọc loại, sắp created_at và id giảm dần, cập nhật OpenAPI và benchmark | InventoryPersistenceTest với 10.000 dòng H2, SingleStoreApiTest | PASS_LOCAL |
| Q12 | Đo Kaggle | performance/kaggle_run.py | Thiếu cặp raw Pha 2 | Tách dữ liệu local | Run 20261021T023505Z thuộc Pha 1, SHA 941ec24a8158a5bf072d823a129abff5415d0c30 | NOT_VERIFIED |
| Q13 | Khóa và hồi quy | compare_stock_locking.py, performance/results | Chưa cô lập chi phí từng thay đổi | Đối chứng MySQL riêng | 54 lượt, cần thêm đo end-to-end từng yếu tố | NOT_VERIFIED |
| Q14 | Tuyên bố vượt bằng chứng | README, integration-and-failure-tests.md | Lẫn local với CI | Gắn trạng thái theo mốc | Đối chiếu log và diff, chưa rà hết tài liệu lịch sử | NOT_VERIFIED |
| Q15 | Ký URL, thay nội dung upload | ProductImageService, S3SigV4SignerTest | Nguồn có thể đổi giữa kiểm tra và copy | Copy sang key riêng, kiểm tra đích trước liên kết, khóa trạng thái và bù khi lỗi | Vector AWS, ValetKeyProductImageApiIT, RealS3ValetKeyIT. Thiếu mọi đua cleanup và AWS thật | NOT_VERIFIED |
| Q16 | Tương tác pattern | LoadAwareThrottlingFilter, OrderIntegrationService | Từ chối cả truy vấn tiến độ, kết quả ngoài bất định | Giữ truy vấn tiến độ, bảo toàn trạng thái chưa rõ | ExternalIntegrationResilienceApiIT, MultiInstanceCoordinationAndCacheIT, thiếu lỗi kết hợp toàn stack | NOT_VERIFIED |

## Kết quả kiểm thử và cách chạy lại

Đã chạy trong PowerShell từ thư mục gốc, bật Docker Desktop Linux containers. Lệnh cuối tạo file mới, khi lặp lại cần dùng đường dẫn kết quả khác để giữ bản gốc.

```powershell
git status -sb
git log -10 --oneline
git diff --check 0e561fe HEAD
# Trong thư mục tạm đã xuất riêng Batch 0
mvn -o "-Dmaven.repo.local=$env:USERPROFILE/.m2/repository" -f "$dir/pom.xml" test
# Trên nhánh sửa
./scripts/verify_release_dependencies.ps1 -Offline
./scripts/verify_release_gateway.ps1 -LocalImages
python -m unittest discover -s scripts -p 'test_*.py'
python -m unittest discover -s performance -p 'test_*.py'
python performance/compare_stock_locking.py --output target/locking-release.json
```

- Surefire **163/163**, Failsafe **70/70**, bỏ qua 0, Maven verify BUILD SUCCESS. Trong đó MySqlCheckoutConcurrencyIT 2, MySqlConcurrencyIT 5, RealRabbitMqPubSubOutboxIT 2, RealRabbitMqJobsAndPipelineIT 3, RealS3ValetKeyIT 1, ExternalIntegrationResilienceApiIT 5, ArchitectureTest 6. Số này nằm trong tổng 233. Python scripts 54/54 và performance 10/10.
- MySQL 8.4 riêng kiểm tra 100 người tranh 10 sản phẩm, 2 người tranh đơn vị cuối, 25 người đủ tồn, replay, checkout cùng giỏ và hủy đồng thời. RabbitMQ thật kiểm tra cả broker restart, poison, ngắt channel trước ACK, competing consumers, mandatory return với routing key không có queue. Dùng máy chủ tương thích S3 trong Docker. Các tình huống provider sử dụng simulator.
- Lần chạy trước có lỗi chờ 5 message offline. Scheduler đã khởi động lại listener vừa tạm dừng. Sau khi đồng bộ trạng thái pause, test này qua lại trong hai lượt verify. Một lần trình duyệt chỉ qua 2/3. Trace cho thấy API trả 200 và 1 item nhiều lần nhưng test đóng dropdown ngay sau click. Bản mới đợi badge rồi kiểm tra mã ORD- trong mục hiển thị.
- Log cục bộ trong target/verified-backend.log, target/verified-browser.log, target/release-python-scripts.log và target/release-python-perf.log. Không đưa log môi trường, token hoặc trace phiên đăng nhập vào Git.
- Script xác minh dùng tên Compose riêng, tài khoản ngẫu nhiên và dọn stack tạm sau khi chạy. Chế độ -LocalImages cần image cục bộ khai báo trong scripts/compose.acceptance-local.yaml, JAR vừa đóng gói và Edge. Máy mới dùng hai script không có cờ, cài Maven, Java 21, Python, Node, Docker Compose, npm ci trong frontend và Chromium Playwright theo workflow. Chạy riêng vì script đặt biến môi trường cho phiên PowerShell.

## Kết quả đo và giới hạn

### Ba cách trừ tồn

Raw JSON tại `performance/results/release/locking-db17a42.json` (trích từ commit bàn giao bằng `git archive -o locking-evidence.zip 1cd50f04b5e0f4c4dcfe5bd7883b424deffede30 performance/results/release/locking-db17a42.json`) chuẩn hóa xuống dòng LF, SHA-256 1bebd46be1e7f1147c910007fe8fa9156db472c1f599ffefbe2d203958e6bbc4. Bản gốc target/locking-release.json giữ CRLF, SHA-256 `F242CE96791D45BB5355781B7806DCC00EC8FC9A10C54DE4212979FD36EB5A0B`. SHA sạch `db17a42e8b819dfcef27bf4785c1469b8410da10`. Runner không đổi sau mốc này. Windows 11, Docker 20 CPU và 8171188224 byte, MySQL 8.4.13 REPEATABLE READ, 8 client, 192 thao tác/lượt, warm-up 40, 3 lần lặp. Bảng dùng trung vị của ba lần cho tốc độ, P95/P99, CPU và tổng thời gian chờ khóa mỗi lượt. Năm cột cuối cộng ba lượt. Xung đột đếm từng lần retry. Độ trễ chỉ tính đơn thành công, mỗi lượt last chỉ có một đơn thành công.

| Tải | Cách khóa | Đơn/s | P95 ms | P99 ms | Lõi CPU | Chờ ms | Đơn | Xung đột | Hết retry | Deadlock | Timeout |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| low | pessimistic | 1129.95 | 9.62 | 11.24 | 1.07 | 21.00 | 576 | 0 | 0 | 0 | 0 |
| low | atomic | 1292.49 | 7.81 | 10.13 | 1.06 | 19.00 | 576 | 0 | 0 | 0 | 0 |
| low | optimistic | 961.26 | 11.27 | 15.15 | 1.07 | 32.00 | 576 | 25 | 0 | 0 | 0 |
| medium | pessimistic | 952.58 | 14.06 | 21.84 | 0.94 | 260.00 | 576 | 0 | 0 | 0 | 0 |
| medium | atomic | 1031.14 | 13.66 | 18.04 | 0.97 | 243.00 | 576 | 0 | 0 | 0 | 0 |
| medium | optimistic | 790.53 | 20.71 | 32.08 | 0.97 | 241.00 | 576 | 213 | 0 | 0 | 0 |
| high | pessimistic | 230.73 | 42.83 | 47.20 | 0.33 | 5535.00 | 576 | 0 | 0 | 0 | 0 |
| high | atomic | 252.51 | 40.49 | 49.79 | 0.34 | 5037.00 | 576 | 0 | 0 | 0 | 0 |
| high | optimistic | 155.34 | 10.36 | 57.23 | 0.46 | 3162.00 | 441 | 1737 | 135 | 0 | 0 |
| last | pessimistic | 7.81 | 6.32 | 6.32 | 0.52 | 754.00 | 3 | 0 | 0 | 0 | 0 |
| last | atomic | 7.63 | 5.37 | 5.37 | 0.57 | 766.00 | 3 | 0 | 0 | 0 | 0 |
| last | optimistic | 21.13 | 6.46 | 6.46 | 1.35 | 44.00 | 3 | 21 | 0 | 0 | 0 |
| multi | pessimistic | 283.69 | 63.42 | 74.20 | 0.45 | 3311.00 | 576 | 0 | 0 | 0 | 0 |
| multi | atomic | 300.78 | 55.24 | 81.37 | 0.42 | 3243.00 | 576 | 0 | 0 | 0 | 0 |
| multi | optimistic | 209.77 | 113.52 | 159.83 | 0.65 | 3280.00 | 557 | 1214 | 19 | 0 | 0 |
| mixed | pessimistic | 408.75 | 77.68 | 97.67 | 0.59 | 332.00 | 384 | 0 | 0 | 0 | 0 |
| mixed | atomic | 544.44 | 23.25 | 25.72 | 0.61 | 305.00 | 384 | 0 | 0 | 0 | 0 |
| mixed | optimistic | 555.23 | 27.76 | 39.98 | 0.74 | 209.00 | 384 | 116 | 0 | 0 | 0 |

Cả 54 lượt đều đạt kiểm tra tồn không âm, số đơn khớp, không có dòng kho mồ côi và lượng giảm đúng bằng tổng số dòng hàng. Tải cao cho 576/576 đơn với khóa bi quan và cập nhật có điều kiện. Khóa lạc quan chỉ hoàn tất 441, có 1.737 xung đột và 135 lần hết giới hạn 12 lần thử. P95 thấp của nhóm này loại các yêu cầu thất bại. Với hai sản phẩm, cập nhật có điều kiện đạt 300,78 đơn/s so với 283,69 khi khóa bi quan nhưng P99 tăng từ 74,20 lên 81,37 ms.

Giữ PESSIMISTIC_WRITE trong OrderService với danh sách ID đã sắp xếp vì checkout còn cần trạng thái, giá, tồn trước/sau, bút toán, đơn hàng và outbox trong cùng giao dịch. Cập nhật có điều kiện đáng thử cho thao tác đơn hàng một SKU nếu vẫn lưu đúng lịch sử. Mẫu nhỏ chỉ đo giao dịch SQL giản lược, có chi phí client và đo tài nguyên. Chưa thể suy ra năng lực chịu tải dài hạn của API.

### SQL, kiến trúc và Kaggle

- EXPLAIN ANALYZE trong verify_two_instance_payment.mjs trên db17a42 cho truy vấn lịch sử theo product_id, ORDER BY created_at DESC,id DESC LIMIT 20 OFFSET 0. MySQL dùng idx_inventory_product_time theo chiều ngược, 2 dòng, 1 vòng, Limit 0,163–0,185 ms. Chưa suy rộng sang lịch sử lớn có lọc loại. COUNT và OFFSET sâu vẫn có chi phí, nên so sánh theo phân bố thật trước khi thêm index hoặc đổi sang cursor.
- [Đo Windows A/B/C](../../performance/results/phase2_ab_c/COMPARISON_REPORT.md) dùng A `c9cc47a4ff007b099134cfe83c9bdab0b96f4ae8`, B `01c069b13fcbe9352041571d82d69dc78b6e47a6`. Báo cáo cũ ghi C là HEAD. Không gán lại số của C cho Batch 0. B→C tăng catalog 635,25→1066,50 RPS nhưng giảm phân trang sâu 927,54→582,23, replay 295,37→158,56 và mixed 650,15→473,73. Cần cố định dữ liệu, tách cache lạnh/ấm, kiểm tra plan và đo riêng thời gian đợi pool, khóa idempotency và SQL mỗi request để phân biệt nguyên nhân.
- [So sánh nhanh](../../performance/results/arch_models/ARCH_COMPARISON.md) và [đo dài](../../performance/results/arch_models/ARCH_SUSTAINED_FULL.md) khác phạm vi. Bảng dài chỉ có ARCH-5, SHA a4a55fe57629aadd232ed3da87e8acd420d49cca có thay đổi chưa commit. Gateway thêm một chặng nhưng tập trung kiểm soát, BFF giảm số request trình duyệt và cần so sánh theo nghiệp vụ/s, replica giảm đọc primary nhưng có độ trễ, sidecar cần CPU/RAM. Phải giữ cùng tổng pool 20 và so từng cặp trên MySQL để quy chi phí riêng. Không gộp H2 với MySQL.
- Chưa có artifact Pha 2 trên Kaggle CPU. Cặp đề xuất là B và Batch 0 sau khi xác minh đủ điều kiện C. Cố định Java, heap, MySQL, tổng pool, dataset, users, tốc độ tăng tải, think time, warm-up và các lần lặp. Chạy Locust cho catalog, search, detail, trang sâu, lịch sử, checkout, tranh sản phẩm nóng, replay, mixed và cache lạnh/ấm. Lưu SHA sạch, cấu hình, raw từng lượt, RPS, nghiệp vụ thành công/s, P50/95/99, lỗi hệ thống và từ chối nghiệp vụ riêng, CPU/RAM, SQL, pool, cache, trùng đơn, bán quá tồn và đối soát tồn. Loại dịch vụ riêng Pha 3 khỏi cả hai bên.

## Kiến trúc, rủi ro và review triển khai

- Có ranh giới Clean Architecture ở mức tầng. Domain độc lập với tầng ngoài, application dùng port, adapter đảm nhiệm SQL và dịch vụ ngoài. ArchUnit mới kiểm tra chu trình giữa các gói persistence. Chưa chứng minh monolith cô lập hoàn toàn theo nghiệp vụ. RabbitMessagingCoordinator vẫn quản lý topology, vòng đời consumer, outbox và telemetry. Nên tách theo các điểm lỗi đã có test.
- Cùng order phải đi qua khóa primary khi quyết định thanh toán/giao/hủy. PENDING quá hạn 2 phút chỉ cho gửi lại khi có yêu cầu với cùng khóa. UNKNOWN cần đối soát. Kết quả chưa thấy từ provider giữ trạng thái chưa rõ. Chặn hủy có thể kéo dài nếu nhà cung cấp mất dữ liệu hoặc không trả lời sau khi đã ghi yêu cầu giao. Cần quy trình tra cứu thủ công trước khi giải phóng. Chưa có hoàn tiền tự động.
- Giao message theo cơ chế ít nhất một lần. Confirm kèm mandatory return kiểm tra đường tới queue. Crash sau gửi trước ACK vẫn có thể lặp. Hiệu lực chống lặp phụ thuộc thời hạn lưu khóa của nhà cung cấp. Simulator lưu trong RAM nên chưa chứng minh qua restart của provider. Ý định gửi email được ghi bền vững, chưa đồng nghĩa email đã tới. Cần thử worker chết giữa lúc xử lý và tranh claim RUNNING. CSV nhập dùng đúng byte đã kiểm tra, không mở lại nguồn sau checksum.
- Upload dùng key riêng và kiểm tra kích thước, chữ ký tệp, chủ sở hữu và trạng thái trước khi công bố. Kiểm tra magic bytes chưa bảo đảm ảnh giải mã an toàn. Cần thêm thử PUT lặp, dọn object mồ côi khi tiến trình chết và đối chiếu chữ ký trên dịch vụ đích. Không đưa presigned URL hoặc khóa vào log. [Vector chữ ký AWS](https://docs.aws.amazon.com/AmazonS3/latest/developerguide/sigv4-query-string-auth.html) dùng cho kiểm thử xác định.
- Khi triển khai cần sao lưu, áp dụng Flyway V10 theo thứ tự, cập nhật đồng bộ API, UI và công cụ đọc lịch sử kho từ mảng sang trang, mặc định 20 tối đa 100. Không chạy lẫn phiên bản cũ có thể bỏ qua chặn hủy. Nếu cần rollback, dừng nhận ghi, dừng worker, chốt danh sách khoản chưa rõ, yêu cầu giao và outbox, đối soát trước khi mở lại. Giữ bảng V10 và dữ liệu, không chạy migration ngược xóa bản ghi. Giữ API và UI tương thích cùng phiên bản.
- Demo từ cấu hình README mục 3, chạy qua gateway, đăng ký email mới, tìm sản phẩm, thêm giỏ, đặt, kiểm tra lịch sử và hủy trước khi thanh toán. Dùng đơn khác cho thanh toán và đồng bộ giao hàng trên stack đầy đủ. Với admin kiểm tra lịch sử kho, thông báo và báo cáo. Không bật fault control hoặc endpoint benchmark ở môi trường phục vụ người dùng.

## Ma trận Pha 2

**8/16 nhóm đạt trong phạm vi kiểm tra local trên mã nguồn hiện tại** (1, 2, 6, 7, 9, 10, 13, 15). Không chuyển kết luận này sang SHA Batch 0 chỉ dựa trên 152 test.

| # | Hạng mục | Kết quả | Căn cứ hoặc phần còn thiếu |
|---|---|---|---|
| 1 | Tồn kho | PASS_LOCAL | 7 IT MySQL và đối chứng ba chiến lược ở trên |
| 2 | Đơn đồng thời | PASS_LOCAL | MySQL checkout/replay và OrderIdempotencyApiIT trả 409 khi cùng khóa đổi nội dung |
| 3 | CSDL | NOT_VERIFIED | Có plan, phân trang, search, thiếu ngân sách SQL tất cả luồng chính |
| 4 | Chịu tải | NOT_VERIFIED | Bản đo dài lịch sử khác SHA |
| 5 | Cache | NOT_VERIFIED | ProductCacheTest có concurrent loader và invalidation, thiếu tình huống cạn pool với nhiều tiến trình |
| 6 | Giao dịch | PASS_LOCAL | Rollback khi ghi audit/xóa giỏ lỗi, hủy đồng thời hoàn kho một lần. Chưa bơm mọi kiểu lỗi mạng |
| 7 | Bảo mật | PASS_LOCAL | JWT, RBAC, IDOR, validation, rate limit, proxy và gateway trong suite cục bộ |
| 8 | Kiến trúc | NOT_VERIFIED | Đã kiểm tra tầng, còn Q08–09 |
| 9 | Giao diện khách | PASS_LOCAL | Playwright đăng ký, đăng nhập, vào trang sau đăng ký, tìm theo SKU, chi tiết và ảnh |
| 10 | Mua hàng | PASS_LOCAL | Giỏ, checkout, xác nhận, danh sách đơn, hủy và replay |
| 11 | Quản trị | NOT_VERIFIED | Chưa tự động hóa chuyển trang lịch sử kho và thay đổi bộ lọc trên browser |
| 12 | Tích hợp | NOT_VERIFIED | Gateway và API đã chạy, thiếu ma trận viewport và contract độc lập |
| 13 | Test | PASS_LOCAL | 233 Java, 64 Python và 3 browser |
| 14 | Kaggle | NOT_VERIFIED | Chưa có cặp cùng CPU |
| 15 | So sánh kiến trúc | PASS_LOCAL | Phân tích lợi ích, chi phí, hồi quy và quyết định ở trên, không suy diễn nhân quả |
| 16 | Tài liệu và demo | NOT_VERIFIED | Có hướng dẫn và ma trận, thiếu số đo chính thức Pha 2 |

## Ma trận Pha 3 và quyết định review

| Nhóm | Trạng thái | Kết quả thực tế |
|---|---|---|
| Nghiệp vụ | NOT_VERIFIED | Ca hai tiến trình đạt. Còn Q01–03 về crash, đua hủy và phản hồi muộn |
| Messaging | NOT_VERIFIED | 5 IT RabbitMQ đạt, còn lỗi kết hợp khi provider đã ghi nhận, worker chết, broker mất kết nối |
| Storage | NOT_VERIFIED | S3 tương thích và upload thực qua trình duyệt đạt, còn giới hạn Q15 |
| Kiến trúc | NOT_VERIFIED | Còn Q07–10, chưa chứng nhận cô lập module và benchmark ở mọi cấu hình |
| RabbitMQ, S3, provider | PASS_LOCAL | 5 Rabbit, 1 S3 và 5 IT resilience, không cộng trùng vào tổng Java |
| Hai API chung MySQL | PASS_LOCAL | 20 POST xen kẽ gateway và API thứ hai qua loopback, một paymentId, một dòng CONFIRMED 190.000 VND, đối soát cùng mã và thêm đúng một biên nhận SETTLED trong simulator |
| Playwright đầy đủ | PASS_LOCAL | 3/3 trong 29,8 giây với E2E_PHASE3_FULL, có CQRS, upload, thông báo, nhập/xuất, thanh toán, giao hàng, lỗi carrier và hành trình khách/admin |
| CI phiên bản mới | NOT_VERIFIED | Workflow đã thêm, chưa có run ID cho commit mới |

**Chưa nghiệm thu Pha 3.** Ưu tiên thử dừng tiến trình quanh commit và provider, đối soát/hủy/giao đồng thời, xác nhận chống lặp email và phục hồi worker, sau đó chạy CI trên SHA đề nghị merge. Chưa push, không thay lịch sử hay merge. Việc đăng ký thành công qua API và giao diện trên stack sạch chưa xác định nguyên nhân lỗi ban đầu ở môi trường của người dùng.

## Phụ lục Git

13 commit mã nguồn và một commit bàn giao. So với 0e561fe, tổng cộng 56 file, thêm 13, sửa 43, xóa 0. Danh sách dưới gồm cả ba file bàn giao cuối.

~~~text
dc4ce8dd2735608106e223554c6296ac2bf54a2a Coordinate order cancellation, shipment requests and payment outcomes
db4ef21206025024d82ac4b9cb0d041ee16e0154 Recover stalled payment submissions using their original provider key
c6fa615f5f0b12bf74c2bb00976a4663c5814d3f Persist email intent, fence outbox claims and confirm DLQ handoff
6caa14e9d1b83a1ad023c2feb7a82e834e4cd5f5 Page inventory history in SQL and update admin and benchmark consumers
72e2a03b876790b1a5dc6a4be30de88014bda06a Validate immutable upload candidates and guard terminal upload states
5064a7b86529b4129cf9d316da4fdffcb904b055 Check dependency boundaries and preserve job status access during load shedding
d99edde260ac56376ff1fa92c533ca84d2494453 Add release dependency, two-process payment and browser acceptance workflows
44f1741acac11dbbecd1b52757c8092f3e3c3e9e Compare three stock reservation strategies on identical MySQL transactions
440e5863fa23f289e4d6ea82d9838368f177bd1f Pin local browser acceptance to current frontend and simulator source
dd7db9a15cae13ddd1037348b67daf9374882adb Respect explicit subscriber pauses during scheduled broker recovery
db17a42e8b819dfcef27bf4785c1469b8410da10 Validate decline receipts, quote before reserving shipment and verify provider settlement count
2dcead4f69f8164082a785ff051571c1c3afca76 Require product query, cache and outbox dependencies in every constructor
cf8697e1486079438042e11d05db8fd6a30927ac Confirm worker dead letters, import checked bytes and await rendered notifications
HEAD Record release evidence and acceptance gaps
~~~

~~~text
A	.github/workflows/release-integration.yml
M	deploy/simulator/provider_simulator.py
M	docs/openapi.json
M	docs/phase3/integration-and-failure-tests.md
M	frontend/e2e/phase3-advanced.spec.ts
M	frontend/src/app/admin/inventory/page.tsx
M	frontend/src/features/admin/api/adminApi.ts
A	performance/compare_stock_locking.py
M	performance/run_architecture_benchmarks.py
A	scripts/compose.acceptance-local.yaml
A	scripts/verify_release_dependencies.ps1
A	scripts/verify_release_gateway.ps1
A	scripts/verify_two_instance_payment.mjs
M	src/main/java/vn/edu/sales/api/product/InventoryController.java
M	src/main/java/vn/edu/sales/application/port/out/FulfillmentIntegrationStore.java
A	src/main/java/vn/edu/sales/application/port/out/InventoryHistory.java
M	src/main/java/vn/edu/sales/application/service/BackgroundJobService.java
M	src/main/java/vn/edu/sales/application/service/InventoryService.java
M	src/main/java/vn/edu/sales/application/service/OrderIntegrationService.java
M	src/main/java/vn/edu/sales/application/service/OrderService.java
M	src/main/java/vn/edu/sales/application/service/ProductImageService.java
M	src/main/java/vn/edu/sales/application/service/ProductQueryService.java
M	src/main/java/vn/edu/sales/application/service/ProductService.java
M	src/main/java/vn/edu/sales/config/ApplicationBeanConfig.java
M	src/main/java/vn/edu/sales/config/ExternalIntegrationConfig.java
M	src/main/java/vn/edu/sales/config/RabbitMessagingConfig.java
M	src/main/java/vn/edu/sales/domain/model/ShipmentStatus.java
M	src/main/java/vn/edu/sales/infrastructure/integration/PaymentAclAdapter.java
A	src/main/java/vn/edu/sales/infrastructure/messaging/ConfirmedPublisher.java
A	src/main/java/vn/edu/sales/infrastructure/messaging/DeliveryAcknowledgement.java
M	src/main/java/vn/edu/sales/infrastructure/messaging/NotificationEventSubscriber.java
M	src/main/java/vn/edu/sales/infrastructure/messaging/RabbitJobWorkerCoordinator.java
M	src/main/java/vn/edu/sales/infrastructure/messaging/RabbitMessagingCoordinator.java
M	src/main/java/vn/edu/sales/infrastructure/persistence/integration/JdbcFulfillmentIntegrationStore.java
M	src/main/java/vn/edu/sales/infrastructure/persistence/messaging/JdbcOutboxEventStore.java
M	src/main/java/vn/edu/sales/infrastructure/persistence/product/JdbcInventoryStore.java
M	src/main/java/vn/edu/sales/infrastructure/security/LoadAwareThrottlingFilter.java
A	src/main/resources/db/migration/V10__shipment_requests.sql
M	src/main/resources/schema-h2.sql
M	src/test/java/vn/edu/sales/ArchitectureTest.java
M	src/test/java/vn/edu/sales/api/ExternalIntegrationResilienceApiIT.java
M	src/test/java/vn/edu/sales/api/SingleStoreApiTest.java
M	src/test/java/vn/edu/sales/api/ValetKeyProductImageApiIT.java
M	src/test/java/vn/edu/sales/api/system/MultiInstanceCoordinationAndCacheIT.java
M	src/test/java/vn/edu/sales/application/service/OrderCommandServiceTest.java
M	src/test/java/vn/edu/sales/application/service/OrderServiceTest.java
M	src/test/java/vn/edu/sales/application/service/ProductCacheTest.java
M	src/test/java/vn/edu/sales/application/service/ProductServiceTest.java
M	src/test/java/vn/edu/sales/infrastructure/integration/AntiCorruptionLayerTranslationTest.java
M	src/test/java/vn/edu/sales/infrastructure/messaging/RealRabbitMqJobsAndPipelineIT.java
M	src/test/java/vn/edu/sales/infrastructure/messaging/RealRabbitMqPubSubOutboxIT.java
M	src/test/java/vn/edu/sales/infrastructure/persistence/InventoryPersistenceTest.java
A	src/test/java/vn/edu/sales/infrastructure/storage/S3SigV4SignerTest.java
M	README.md
A	docs/phase3/release-acceptance.md
A	performance/results/release/locking-db17a42.json
~~~
