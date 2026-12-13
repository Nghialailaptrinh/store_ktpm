# Bộ Sơ Đồ Kiến Trúc Chuẩn Hóa (`D01` → `D15`) — Store KTPM

Thư mục này chứa trọn bộ **15 sơ đồ kiến trúc và luồng thực thi chuẩn hóa bằng Mermaid** (`D01`–`D15`), phản ánh chính xác tên class trong `src/main/java/vn/edu/sales/`, tên route BFF trong `frontend/src/app/bff/`, và tên service/network trong các tệp `compose*.yaml`.

## Quy ước Ký hiệu Thống nhất

- **Nét liền (`-->`, `->>`)**: Giao tiếp đồng bộ (HTTP/REST, BFF internal fetch, JDBC SQL transaction, S3 Presigned `PUT`/`GET`).
- **Nét đứt (`-.->`, `-->>`)**: Giao tiếp bất đồng bộ (Transactional Outbox sweep, RabbitMQ AMQP Pub/Sub, Priority Work Queue, MySQL GTID Replication, Sidecar polling).
- **Phân biệt luồng dữ liệu**: Luồng **Metadata / Lệnh nghiệp vụ** đi qua `gatekeeper` → `api`, tách biệt với luồng **File nhị phân (Ảnh / CSV / Báo cáo)** đi trực tiếp giữa Browser/Worker và `object-storage` qua Presigned URL.
- **Phân biệt tính nhất quán**: `[STRONG]` chỉ đọc/ghi trên `mysql` (Primary); `[EVENTUAL]` đọc qua `mysql-replica` (khi `ReplicaHealthMonitor` xác nhận hợp lệ) hoặc bảng CQRS Read Model (`V9`).

## Danh mục 15 Sơ đồ

| Mã | Tên sơ đồ | Tệp chứa sơ đồ | Mục đích sử dụng chính (README / Slide / Bảo vệ) |
|---|---|---|---|
| **D01** | System Context | [`01-context-and-evolution.md`](01-context-and-evolution.md#d01--system-context) | Tổng quan tác nhân (Customer, Admin) và các hệ thống đối tác bên ngoài |
| **D02** | Kiến trúc ban đầu (Baseline A/B) | [`01-context-and-evolution.md`](01-context-and-evolution.md#d02--kiến-trúc-ban-đầu-baseline-ab) | Minh họa điểm nghẽn và rủi ro race condition trước cải tiến (Slide 4) |
| **D03** | Kiến trúc Pha 2 (Candidate C) | [`01-context-and-evolution.md`](01-context-and-evolution.md#d03--kiến-trúc-pha-2-candidate-c) | Cô lập phạm vi tối ưu Pha 2 phục vụ đối chứng Kaggle `K01`–`K10` (Slide 6, 11, 12) |
| **D04** | Kiến trúc Pha 3 Tổng thể (Logical) | [`01-context-and-evolution.md`](01-context-and-evolution.md#d04--kiến-trúc-pha-3-tổng-thể-logical-view) | Bức tranh kiến trúc hoàn chỉnh cuối dự án (README, Slide 6) |
| **D05** | Clean Architecture & Business Modules | [`01-context-and-evolution.md`](01-context-and-evolution.md#d05--clean-architecture-và-business-modules) | Giải thích chiều phụ thuộc tầng và `ArchitectureTest` ArchUnit (Slide 7) |
| **D06** | Single Database Deployment | [`02-deployment-topologies.md`](02-deployment-topologies.md#d06--single-database-deployment-composeyaml) | Topology triển khai cơ bản `compose.yaml` chỉ mở cổng `:8080` |
| **D07** | Primary–Replica Deployment | [`02-deployment-topologies.md`](02-deployment-topologies.md#d07--primaryreplica-deployment-composeyaml--composeclusteryaml) | Topology cụm GTID MySQL + Observability Sidecar (Slide 12, Demo 2) |
| **D08** | Advanced Phase 3 Stack Deployment | [`02-deployment-topologies.md`](02-deployment-topologies.md#d08--advanced-stack-deployment-full-phase-3) | Topology đầy đủ RabbitMQ + Competing Workers + S3 + Ambassador + Simulator (Demo 3–6) |
| **D09** | Horizontal Scaling Deployment | [`02-deployment-topologies.md`](02-deployment-topologies.md#d09--horizontal-scaling-deployment-composescaleyaml) | Topology 3 Stateless API Instances + Per-Instance Sidecars + Cache Sync (Demo 7) |
| **D10** | Checkout & Idempotency Sequence | [`03-runtime-sequences-and-lifecycles.md`](03-runtime-sequences-and-lifecycles.md#d10--checkout-idempotency--pessimistic-locking-sequence) | Chứng minh chống oversell, chống đặt đơn trùng và thứ tự lấy khóa (Slide 8, 9) |
| **D11** | Pub/Sub & Transactional Outbox Sequence | [`03-runtime-sequences-and-lifecycles.md`](03-runtime-sequences-and-lifecycles.md#d11--pubsub-và-transactional-outbox-sequence) | Phân tách Domain Event (`store.events`) với giao dịch đặt hàng và phục hồi khi broker sập (Slide 13) |
| **D12** | Valet Key Sequence | [`03-runtime-sequences-and-lifecycles.md`](03-runtime-sequences-and-lifecycles.md#d12--valet-key-direct-object-storage-sequence) | Tách luồng byte ảnh/CSV trực tiếp lên S3 khỏi luồng metadata API (Slide 14) |
| **D13** | Background Job Lifecycle & Recovery | [`03-runtime-sequences-and-lifecycles.md`](03-runtime-sequences-and-lifecycles.md#d13--background-job-lifecycle-lease-fencing--recovery) | Máy trạng thái `V11`, `claim_token` fencing, heartbeat và sweeper crash recovery (Slide 13, 14) |
| **D14** | Payment, ACL, Ambassador & Resilience Sequence | [`03-runtime-sequences-and-lifecycles.md`](03-runtime-sequences-and-lifecycles.md#d14--payment-ambassador-acl--resilience-sequence) | Không giữ DB TX qua mạng, xử lý timeout `UNKNOWN` và đối soát an toàn (Slide 15) |
| **D15** | Read/Write Consistency Routing | [`03-runtime-sequences-and-lifecycles.md`](03-runtime-sequences-and-lifecycles.md#d15--readwrite-consistency-routing-strong-vs-eventual) | Quy tắc định tuyến `ReadWriteRoutingDataSource` + `ReplicaHealthMonitor` (Slide 12) |

## Cách Xuất Sơ Đồ sang PNG / SVG cho Slide Thuyết trình

1. **Trực tiếp trên GitHub / VS Code**: GitHub hiển thị sẵn toàn bộ khối `mermaid` trong các tệp `.md` trên.
2. **Xuất SVG/PNG độ phân giải cao cho PowerPoint / Google Slides**:
   - Sao chép nội dung bên trong khối ```` ```mermaid ... ``` ```` dán vào [Mermaid Live Editor](https://mermaid.live/) → chọn **Actions → Export SVG / PNG (2x–3x)**, hoặc dùng `@mermaid-js/mermaid-cli` (`npx @mermaid-js/mermaid-cli -i <input.mmd> -o <output.svg>`).
