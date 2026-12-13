# Biên bản Nghiệm thu Tổng hợp & Hardening Phát hành — STORE_KTPM (13/12/2026)

> **Điểm điều hướng bàn giao nhóm & bảo vệ đồ án**:
> - Tổng quan dự án & tiến độ bàn giao: [`docs/handover/00_TONG_QUAN_VA_TIEN_DO.md`](../handover/00_TONG_QUAN_VA_TIEN_DO.md)
> - Phân công công việc 4 vai trò: [`docs/handover/01_PHAN_CONG_CONG_VIEC.md`](../handover/01_PHAN_CONG_CONG_VIEC.md)
> - Checklist nghiệm thu tổng thể: [`docs/handover/11_CHECKLIST_NGHIEM_THU.md`](../handover/11_CHECKLIST_NGHIEM_THU.md)
> - Bộ 15 sơ đồ kiến trúc & sequence chuẩn hóa (`D01`–`D15`): [`docs/diagrams/README.md`](../diagrams/README.md)

Tài liệu này tổng hợp trung thực trạng thái mã nguồn, kiểm thử, thực nghiệm và các cổng nghiệm thu cuối cùng trên nhánh `feature/phase3-advanced-architecture`, phân biệt rạch ròi giữa **`CODE_COMPLETE`**, **`RELEASE_VERIFIED`** và **`ACADEMIC_ACCEPTANCE_COMPLETE`**, cũng như giữa kết quả đã xác nhận trên GitHub Actions từ xa (**`PASS_CI`** tại commit đóng băng mã nguồn `3195d49d819aecfe6e57582644181daa1324afcc`), kết quả kiểm chứng cục bộ (**`PASS_LOCAL`** cho các commit tài liệu/công cụ bàn giao mới chưa push) và máy chủ Kaggle CPU (**`KAGGLE_NOT_VERIFIED`**, bàn giao cho Thành viên 2).

---

## 1. Mốc Kiểm toán & Kết luận Tổng quát

- **Nhánh phát triển**: `feature/phase3-advanced-architecture`
- **Commit tham chiếu đầu đợt kiểm toán**: `c553dac0a04a1c248ec59d5b4b29161963195f66` (GitHub Actions 5 job cơ bản `PASS_CI` tại run `49065418011`; `main` ở `a5225eed9a8e73f411c5922ac5562b3eaafa9bb7`).
- **Baseline Pha 2 đóng băng (`Candidate C`)**: `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` — đã kiểm chứng độc lập bằng `git worktree` tách rời với MySQL 8.4 thật (`191/191` Java tests, `61/61` Python tests, `5/5` Node BFF/checkout tests, `tsc` & `eslint` PASS, kèm `EXPLAIN ANALYZE` thực tế), ghi nhận chi tiết tại [`docs/phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md).
- **Commit đóng băng mã nguồn sản xuất đã đạt GitHub Actions `7/7 PASS_CI`**: `3195d49d819aecfe6e57582644181daa1324afcc`
  - **Core CI (`5/5 PASS`)**: [https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032125) (*Backend Quality, Frontend Quality, Single DB Integration, Gateway/BFF/E2E, Database Cluster Integration*)
  - **Release Integration (`2/2 PASS`)**: [https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111](https://github.com/Nghialailaptrinh/store_ktpm/actions/runs/49104032111) (*Release Dependency Integration & Full Phase 3 Browser Integration* — `163/163` Surefire, `90/90` Failsafe, `11/11` mandatory IT suites `0` skipped, `4/4` Playwright E2E)
- **Phân loại kết luận bàn giao**:
  - **`CODE_COMPLETE`: ĐẠT (`YES`)** — Toàn bộ lỗi P0/P1 (`F01`..`F04`, `F08`..`F11`) và ổn định CI/RabbitMQ/Playwright đã hoàn tất, đóng băng nghiệp vụ & mẫu kiến trúc.
  - **`RELEASE_VERIFIED`: ĐẠT `7/7 PASS_CI` TẠI COMMIT ĐÓNG BĂNG CODE `3195d49d819aecfe6e57582644181daa1324afcc` (`PASS_LOCAL` TRÊN COMMIT BÀN GIAO MỚI CHỜ PUSH)** — Không tự động gán `PASS_CI` của `3195d49d819aecfe6e57582644181daa1324afcc` sang các commit bổ sung bộ tài liệu `docs/handover/`, `docs/diagrams/` và công cụ `.env`/demo; Trưởng nhóm cần `git push` để ghi nhận Run ID 7/7 trên SHA bàn giao cuối cùng.
  - **`BENCHMARK_RUNNER_READY`: ĐẠT (`YES`)** & **`TEAM_HANDOVER_READY`: ĐẠT (`YES`)** — Toàn bộ runner (`kaggle_run.py --compare-ab`, `run_phase2_benchmarks.py`, `compare_stock_locking.py`, `run_architecture_benchmarks.py`, `run_phase3_benchmarks.py`, `run_release_postfix_verification.py`), 15 sơ đồ `D01`–`D15`, công cụ dữ liệu demo và 12 tài liệu phân công/hướng dẫn độc lập đã hoàn thiện.
  - **`ACADEMIC_ACCEPTANCE_COMPLETE`: CHƯA ĐẠT TRỌN VẸN (`NO — PENDING_TEAM_EXECUTION`)** — Chờ **Thành viên 2** chạy thực tế [`performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb) trên phiên Kaggle CPU (`KAGGLE_NOT_VERIFIED`) và vẽ biểu đồ, **Thành viên 1** biên tập README trình bày & slide bảo vệ, và **Thành viên 3** diễn tập thuyết trình/demo/phản biện.

---

## 2. Bảng Nghiệm thu Đợt Hardening Cuối (`F00` → `F13`)

| ID | Hạng mục | Nguyên nhân gốc | Giải pháp đã triển khai | Regression Test | Bằng chứng | Trạng thái |
|---|---|---|---|---|---|---|
| **F00** | Kiểm toán baseline | Cần đối chiếu implementation thực tế tại `c553dac0...` trước khi sửa | Kiểm tra toàn bộ mã nguồn, workflows, migrations `V1`..`V10`, tài liệu và lịch sử benchmark | Baseline test inventory | Biên bản này | `PASS_LOCAL` |
| **F01** | Background Job ownership, lease & fencing | `tryClaimForExecution` không chặn `RUNNING`; khóa ngắn không bảo vệ suốt thời gian xử lý file/mạng | Thêm `V11__background_job_leases_and_recovery.sql` (`claim_token`, `lease_expires_at`, `last_heartbeat_at`, `max_attempts`, `next_attempt_at`), gia hạn heartbeat định kỳ, rào chắn `claim_token` trên mọi cập nhật (`LostJobOwnershipException`), `Savepoint` + `replaceRowErrorsInLineRange` cho CSV và khóa S3 ứng viên riêng cho báo cáo | `BackgroundJobOwnershipAndFencingIT` (`7` tests), `MySqlBackgroundJobConcurrencyIT` (`1` real MySQL 2-pool test) | Commit `23496b1`, `verify_release_dependencies.ps1` | `PASS_LOCAL` |
| **F02** | Durable job dispatch & broker recovery | Ghi `background_jobs` commit xong nhưng gọi broker trực tiếp có thể mất thông điệp khi crash/broker sập | Tái sử dụng `outbox_events` (`aggregate_type='BACKGROUND_JOB'`, `event_type='JobDispatchRequested'`) trong cùng giao dịch tạo/phục hồi job; phát qua `ConfirmedPublisher` (mandatory + confirms); thêm trần admission `429 + Retry-After` khi backlog outbox quá ngưỡng | `DurableJobDispatchOutboxIT` (`3` tests), `RealRabbitMqJobsAndPipelineIT` (`4` tests) | Commit `e38441b`, `verify_release_dependencies.ps1` | `PASS_LOCAL` |
| **F03** | Release Integration CI & thực thi phụ thuộc thật | Cần cổng tích hợp không skip MySQL/RabbitMQ/S3/Playwright đầy đủ, chạy đúng `bash mvnw` trên Ubuntu PowerShell, cô lập vòng đời RabbitMQ worker và kích hoạt cả trên nhánh `main` | Cấp cổng loopback động ổn định qua restart container, kiểm tra readiness TCP SQL/AMQP/S3 thật, truyền mật khẩu qua env vars, thực thi `bash mvnw ... clean verify` + xác thực `11/11` mandatory IT suites (`0` skipped), kích hoạt `E2E_PHASE3_FULL=true` và bổ sung trigger `main` trong `release-integration.yml` | `verify_release_dependencies.ps1`, `verify_release_gateway.ps1`, `test_release_ci_scripts.py` | GitHub Actions **`7/7 PASS_CI`** trên `3195d49d819aecfe6e57582644181daa1324afcc` (Core CI `49104032125` + Release Integration `49104032111`) | `PASS_CI` (`3195d49`) |
| **F04** | Crash recovery cho Payment, Shipping & Email | `PENDING` payment hết hạn cần đối soát trước khi gửi lại đúng intent gốc; `shipment_requests` kẹt khi carrier sập; đánh dấu `processed_events` cần sau khi gửi email thành công | Đối soát trước khi retry `PENDING` payment với bất biến `amount`/`currency`, thứ tự khóa `orders -> payments`, kiểm tra payload fingerprint + `SIMULATOR_STATE_FILE` trên simulator, API `POST .../shipment/reconcile` chỉ xóa giữ chỗ khi carrier trả `404`, và đánh dấu `processed_events` sau khi `sendTransactionalEmail` thành công | `ExternalIntegrationResilienceApiIT` (`9` tests), `EmailDeliveryCrashAndRecoveryIT` (`4` tests), `verify_two_instance_payment.mjs` | Commit `4588ad5`, `docs/openapi.json` (`77` operations) | `PASS_LOCAL` |
| **F05** | Bộ đối chứng Kaggle CPU Pha 2 (`K01`–`K10`) | Thiếu chế độ chạy đối chứng tự động Before (`01c069b...`) vs After (`f0ee106...`) trên cùng phiên Kaggle CPU + MySQL 8 | Nâng cấp `performance/kaggle_run.py --compare-ab`, `hotspot_locustfile.py` (`K01`..`K10`, tách `201` vs `409` ở `K07`, `K10_COLD`/`K10_WARM`, giữ `JWT_SECRET` xuyên restart, reset DB sạch giữa 2 mốc, ghi `NOT_AVAILABLE`/`null` khi mốc B thiếu telemetry) và `kaggle_load_test.ipynb` | `performance/test_kaggle_runner.py` (`3/3` PASS) | Commit `14d4610` (`KAGGLE_RUNNER_READY`) | `NOT_VERIFIED` (`KAGGLE_NOT_VERIFIED`) |
| **F06** | Nghiệm thu độc lập Baseline Pha 2 | Cần tách bạch bằng chứng Pha 2 tại đúng `f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4` và đối chiếu đủ 16 yêu cầu gốc | Kiểm thử độc lập qua `git worktree` với MySQL 8.4 thật (`191/191` Java, `61/61` Python, `5/5` Node, `tsc`/`eslint` PASS), trích xuất `EXPLAIN ANALYZE` MySQL 8.4.8 và lập ma trận 16 yêu cầu | `191` Java tests + `61` Python tests tại `f0ee1065...` | [`docs/phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md) | `PASS_LOCAL` |
| **F07** | Quản lý & lưu trữ bằng chứng benchmark | Rule `.gitignore` `/performance/results/**` chặn cả thư mục release/Kaggle mới; cần manifest kiểm tra SHA-256 & liên kết | Whitelist `!/performance/results/release/**` và `!/performance/results/kaggle_phase2/**` trong `.gitignore`; tạo `docs/phase3/evidence-manifest.json` dùng full 40-char SHA & LF SHA-256; kiểm tra tự động mọi liên kết Markdown | `scripts/test_docs_and_evidence_links.py` | [`docs/phase3/evidence-manifest.json`](evidence-manifest.json) | `PASS_LOCAL` |
| **F08** | Final code quality review | `ProductImageService` còn setter `setOutbox`; frontend `jobs/page.tsx` còn catch-all fallback khi upload S3 lỗi | Chuyển `DomainEventOutboxPort` sang constructor injection bất biến trong `ProductImageService` & `BackgroundJobService`; chỉ cho phép inline fallback khi URL là `/in-memory-object-storage/`; rà soát sạch dependencies trong `pom.xml` & `frontend/package.json` | `ArchitectureTest` (`6/6`), `ProductionProfileSecurityAndCrossPatternIT` | Commit `a6b370e` | `PASS_LOCAL` |
| **F09** | Tương tác giữa các mẫu kiến trúc | Nhiều instance competing consumers cùng gửi email có thể nhân bội quota `18 req/s` vượt trần `20 req/s` của provider | Bổ sung phân bổ hạn ngạch `emailRateLimitRps / emailConsumerInstances` trong `ProviderResilienceCoordinator` (`APP_INTEGRATION_EMAIL_CONSUMER_INSTANCES=3` ở `compose.scale.yaml`); kiểm chứng `completeProductUpload` đồng thời xóa sạch bản sao ứng viên thua cuộc | `ProductionProfileSecurityAndCrossPatternIT` (4 workers <= 20 req/s & concurrent Valet Key complete) | Commit `a6b370e` | `PASS_LOCAL` |
| **F10** | Hoàn thiện tính chuyên nghiệp Frontend | Trang lịch sử kho thiếu dropdown lọc `type`; một số trang quản trị/chuông thông báo thiếu guard chống response cũ đè state mới; thiếu kiểm thử responsive viewports | Thêm bộ lọc loại biến động kho trên `/admin/inventory`, hộp hướng dẫn đối soát `UNKNOWN` cố định & khóa bấm kép hủy đơn trên `/orders/[id]`, phân trang & sequence guard trên `/admin/jobs`, `/admin/orders`, `/admin/products`, `NotificationBellControl`, cùng E2E 3 cỡ màn hình | `frontend/e2e/store.spec.ts` (`2/2`), `phase3-advanced.spec.ts` (`2/2`), `bff.test.mjs` & `checkoutKey.test.mjs` (`7/7`) | Commit `a6b370e`, `verify_release_gateway.ps1` | `PASS_LOCAL` |
| **F11** | Bảo mật & cấu hình Production | Cần regression test khóa cứng cả 4 controller benchmark ở cấu hình mặc định và rà soát không log thông tin nhạy cảm | Xác nhận 0 câu log JWT/password/API key/presigned URL trong `src/main/java`; bổ sung regression test kiểm chứng cả 4 benchmark endpoints bị từ chối ở default profile ngay cả với `ADMIN`, kèm kiểm tra RBAC & quyền sở hữu upload/order | `ProductionProfileSecurityAndCrossPatternIT`, `AdminAuthorizationApiIT`, `AuthAndOrderValidationApiIT` | Commit `a6b370e` | `PASS_LOCAL` |
| **F12** | Kiểm chứng hiệu năng hậu kỳ | Cần xác nhận các bản sửa `F01`–`F04` không gây hồi quy nghiêm trọng và tách riêng thông lượng nhận job `202` với thông lượng hoàn tất job | Xây dựng & chạy `performance/run_release_postfix_verification.py` trên MySQL 8.4.13 + RabbitMQ 4 + Silo S3 thật với `1` API JVM + `2` Worker JVMs (`3` lần lặp, tiêm `4` duplicate deliveries/lượt): Catalog `735.15 RPS`, Checkout `165.04 RPS`, Accepted `88.51 jobs/s` vs Completed `20.61 jobs/s`, `0` thực thi trùng | Kiểm tra bảo toàn 7 bảng MySQL tự động sau mỗi lượt đo | [`POSTFIX_REGRESSION_REPORT.md`](../../performance/results/release/POSTFIX_REGRESSION_REPORT.md), [`postfix-regression.json`](../../performance/results/release/postfix-regression.json) | `PASS_LOCAL` |
| **F13** | Đồng bộ tài liệu & kịch bản Demo | `README.md` còn ghi 33 endpoints của Pha 2; thiếu mô tả giao thức `V11`, thứ tự nâng cấp worker và kịch bản Demo 1/Demo 2 | Cập nhật đồng bộ `README.md` (`77` REST operations + `4` BFF, Demo 1 & Demo 2), `architecture.md` (`V1`..`V11` & state machine job), `deployment-guide.md` (thứ tự nâng cấp `V11`), `pattern-traceability.md`, `integration-and-failure-tests.md`, `benchmark-results.md` và biên bản này | `scripts/test_openapi.py`, `scripts/test_docs_and_evidence_links.py` | Toàn bộ thư mục `docs/` & `README.md` | `PASS_LOCAL` |

---

## 3. Tóm tắt Kiểm thử Không Cộng Trùng (`Non-Overlapping Test Summary`)

Tất cả các con số dưới đây được đếm tách biệt theo từng bộ runner, **không cộng trùng** các nhóm con (MySQL, RabbitMQ, S3, Failure Injection) vào tổng số bài kiểm thử Java:

- **Java Maven Suite (đã xác nhận `PASS_CI` tại `3195d49d819aecfe6e57582644181daa1324afcc` — run `49104032111` với MySQL 8.4 + RabbitMQ 4 + Silo S3 thật)**:
  - Tổng số test Java thực thi: **`253`** (`163` Surefire `*Test` + `90` Failsafe `*IT`, bao gồm **`11/11` mandatory integration suites**), **Thất bại: `0`**, **Skip: `0`**.
  - *Phân rã các nhóm chuyên biệt nằm bên trong `253` test Java trên (không cộng thêm vào tổng)*:
    - MySQL 8.4 concurrency & persistence ITs: `8` (`MySqlCheckoutConcurrencyIT`: 2, `MySqlConcurrencyIT`: 5, `MySqlBackgroundJobConcurrencyIT`: 1)
    - Real RabbitMQ broker, Outbox, Competing Workers & crash recovery ITs: `9` (`RealRabbitMqPubSubOutboxIT`: 2, `RealRabbitMqJobsAndPipelineIT`: 4, `DurableJobDispatchOutboxIT`: 3)
    - Real S3 Object Storage Valet Key ITs: `1` chuyên biệt (`RealS3ValetKeyIT`: 1, cùng `4` bài kết hợp S3 + RabbitMQ trong `RealRabbitMqJobsAndPipelineIT`)
    - External provider failure-injection, payment/shipping/email crash recovery & resilience ITs: `13` (`ExternalIntegrationResilienceApiIT`: 9, `EmailDeliveryCrashAndRecoveryIT`: 4)
    - Multi-instance coordination, security & ArchUnit rules: `12` (`MultiInstanceCoordinationAndCacheIT`: 3, `ProductionProfileSecurityAndCrossPatternIT`: 3, `ArchitectureTest`: 6)
- **Python Verification & Benchmark Unit Tests (`scripts/` + `performance/`)**:
  - Tổng số test Python thực thi: **`79`** (`65` trong `scripts/` — gồm `60` test tại `3195d49` + `5` test công cụ `.env`/demo mới trong `test_init_and_demo_tools.py` — và `14` trong `performance/`), **Thất bại: `0`**, **Skip: `0`**.
- **Frontend Node Unit Tests (`frontend/tests/*.test.mjs`)**:
  - Tổng số test Node thực thi: **`7`** (`bff.test.mjs` + `checkoutKey.test.mjs`), **Thất bại: `0`**, **Skip: `0`**.
- **Multi-Process 2-Instance Concurrent Payment & SQL Plan Verification (`scripts/verify_two_instance_payment.mjs`)**:
  - Thực thi **`1`** kịch bản kiểm chứng 2 tiến trình API song song chung MySQL 8.4 (`20` request thanh toán đồng thời → đúng `1` giao dịch `CONFIRMED`, `1` biên nhận `SETTLED` trên simulator, kèm `EXPLAIN ANALYZE` `idx_inventory_product_time`), **Thất bại: `0`**.
- **Playwright End-to-End Browser Tests qua Nginx Gatekeeper (`E2E_PHASE3_FULL=true` trong `verify_release_gateway.ps1`)**:
  - Tổng số kịch bản trình duyệt thực thi: **`4`** (`store.spec.ts`: 2, `phase3-advanced.spec.ts`: 2), **Thất bại: `0`**, **Skip: `0`**.

---

## 4. Tổng hợp Ma trận 16 Yêu cầu Gốc Pha 2 (Không Cộng Trùng)

Chi tiết từng yêu cầu xem tại [`docs/phase2/phase2-acceptance.md`](../phase2/phase2-acceptance.md#4-ma-trận-nghiệm-thu-16-yêu-cầu-gốc-pha-2-docscong_viec_can_lammd):

- **Implemented**: `16/16`
- **Phân nhóm trạng thái nghiệm thu (`13 + 2 + 1 + 0 = 16/16`)**:
  - **Fully verified locally (`PASS_LOCAL`)**: **`13/16`** (Yêu cầu `1, 2, 3, 5, 6, 7, 8, 9, 10, 11, 12, 13, 15`)
  - **Partially verified (`PARTIALLY_VERIFIED`)**: **`2/16`** (Yêu cầu `4` và `16` — đã có đầy đủ thực nghiệm Docker/MySQL sustained-load, CPU/RAM, tài liệu và kịch bản demo; chỉ còn chờ bổ sung bảng số đo thực tế từ máy chủ Kaggle CPU của Yêu cầu 14)
  - **Not verified (`NOT_VERIFIED` — `KAGGLE_NOT_VERIFIED`)**: **`1/16`** (Yêu cầu `14` — runner `kaggle_run.py --compare-ab` và `kaggle_load_test.ipynb` đã sẵn sàng, chờ chạy trực tiếp trên Kaggle CPU)
  - **Failed (`FAIL`)**: **`0/16`**

---

## 5. Đánh giá Nghiệm thu Kiến trúc Pha 3

| Trụ cột | Trạng thái | Căn cứ kỹ thuật & Giới hạn |
|---|---|---|
| **Correctness** | `PASS_LOCAL` | Không oversell, không đơn trùng, không thu tiền trùng qua 2 API instances, không hủy đơn trái chính sách thanh toán/vận đơn, bảo toàn tuyệt đối tổng biến động kho trên MySQL 8.4. |
| **Reliability & Crash Recovery** | `PASS_LOCAL` | Background Job có `claim_token` + `lease_expires_at` + heartbeat + sweeper phục hồi; Payment `PENDING`/`UNKNOWN` đối soát an toàn intent gốc; Email chỉ ghi `processed_events` sau khi gửi thành công kèm khóa `NOTIF-EMAIL-{eventId}`; Circuit Breaker + Bulkhead + Hysteresis Throttling bảo vệ luồng cốt lõi. |
| **Security** | `PASS_LOCAL` | Nginx Gatekeeper chặn internal paths & chuẩn hóa lỗi JSON; JWT + RBAC + chống IDOR trên Order/Upload/Job; Outbound Ambassador giữ bí mật `X-Provider-Api-Key`; cả 4 benchmark controllers bị tắt ở cấu hình mặc định; không log dữ liệu nhạy cảm. |
| **Messaging** | `PASS_LOCAL` | Transactional Outbox dùng chung cho Domain Events, `EmailDeliveryRequested` và `JobDispatchRequested`; `ConfirmedPublisher` bật mandatory + publisher confirms; fencing `claim_token` + `FOR UPDATE SKIP LOCKED`; DLQ handoff & redrive an toàn. |
| **Storage** | `PASS_LOCAL` | Valet Key Presigned `PUT`/`GET` (AWS SigV4), kiểm tra kích thước & magic bytes trên bản sao bất biến, khử đua `complete` đồng thời, Claim Check tách tệp CSV/báo cáo khỏi RabbitMQ. |
| **External Integration** | `PASS_LOCAL` | 4 ACL Adapters dịch thuật sạch mô hình ngoài, không gọi mạng trong DB transaction, phân bổ hạn ngạch email theo `emailConsumerInstances`, đối soát vận đơn an toàn khi carrier xác nhận `404`. |
| **Scaling** | `PASS_LOCAL` | 3 API instances phi trạng thái sau Nginx LB (`BM-P3-12` tăng `2.12x` ở Nhóm B), xóa cache liên instance qua RabbitMQ (~`202 ms`), Competing Job Workers mở rộng tuyến tính (`3.00x` với 4 workers). *Giới hạn*: đo đa container trên một máy chủ; Geode ở mức `DESIGN_ONLY`. |
| **Maintainability** | `PASS_LOCAL` | Constructor injection bất biến, 6 luật ArchUnit xanh, 0 lỗi ESLint/TypeScript, OpenAPI đồng bộ `77` operations. |
| **Benchmark & Evidence** | `PASS_LOCAL` | Bảo toàn nguyên vẹn lịch sử A/B/C, `ARCH-0..5`, 54 lượt khóa MySQL (`locking-db17a42.json`), `BM-P3-01..14` và bổ sung phép đo hậu kỳ `BM-RELEASE-POSTFIX-F12` (`postfix-regression.json`) kèm `evidence-manifest.json`. |
| **Remote CI & Kaggle Gate** | `PASS_CI` (`3195d49`) / `PENDING_KAGGLE` | GitHub Actions đã xác nhận **`7/7 PASS_CI`** trên commit đóng băng mã nguồn `3195d49d819aecfe6e57582644181daa1324afcc` (`49104032125` & `49104032111`). Các commit tài liệu bàn giao mới cần `git push` để chạy lại CI trên SHA bàn giao cuối; bài đo Kaggle CPU (`K01`–`K10`) được bàn giao cho Thành viên 2 thực thi. |

---

## 6. Công việc Bàn giao Cuối cho Nhóm Đồ án

Toàn bộ hướng dẫn chi tiết theo từng vai trò nằm trong [`docs/handover/01_PHAN_CONG_CONG_VIEC.md`](../handover/01_PHAN_CONG_CONG_VIEC.md):

1. **Trưởng nhóm (`Nguyễn Trung Nghĩa` — [`docs/handover/02_HUONG_DAN_TRUONG_NHOM.md`](../handover/02_HUONG_DAN_TRUONG_NHOM.md))**:
   - Đẩy các commit bàn giao cuối lên GitHub và xác nhận `7/7` jobs trên SHA mới nhất:
     ```powershell
     git push -u origin feature/phase3-advanced-architecture
     ```
   - Điền tên 3 thành viên vào [`docs/handover/01_PHAN_CONG_CONG_VIEC.md`](../handover/01_PHAN_CONG_CONG_VIEC.md), phê duyệt sản phẩm đo lường/slide/demo và mở Pull Request hợp nhất vào `main`.
2. **Thành viên 1 — Documentation & Presentation Designer ([`docs/handover/03_HUONG_DAN_README_SLIDE.md`](../handover/03_HUONG_DAN_README_SLIDE.md))**:
   - Biên tập bản `README.md` phục vụ bảo vệ, thiết kế bộ slide 18 trang và sơ đồ từ [`docs/diagrams/README.md`](../diagrams/README.md).
3. **Thành viên 2 — Performance & Evaluation Engineer ([`docs/handover/04_HUONG_DAN_DO_LUONG.md`](../handover/04_HUONG_DAN_DO_LUONG.md))**:
   - Mở [`performance/kaggle_load_test.ipynb`](../../performance/kaggle_load_test.ipynb) trên Kaggle CPU Notebook (Internet ON), chạy `python performance/kaggle_run.py --compare-ab`, lưu `ab_comparison_raw.json` & `AB_COMPARISON_REPORT.md` vào `performance/results/kaggle_phase2/`, và xuất bộ 8 biểu đồ so sánh.
4. **Thành viên 3 — Presenter & Demo Operator ([`docs/handover/05_HUONG_DAN_THUYET_TRINH.md`](../handover/05_HUONG_DAN_THUYET_TRINH.md), [`docs/handover/06_HUONG_DAN_DEMO.md`](../handover/06_HUONG_DAN_DEMO.md))**:
   - Nghiên cứu lộ trình 15 chủ đề, thực hành các demo trực tiếp + quay video dự phòng và ôn tập 56 câu hỏi phản biện tại [`docs/handover/10_BO_CAU_HOI_PHAN_BIEN.md`](../handover/10_BO_CAU_HOI_PHAN_BIEN.md).
