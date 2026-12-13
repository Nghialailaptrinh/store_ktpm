# Sơ Đồ Triển Khai Hạ Tầng Theo Từng Topology (`D06` → `D09`)

Mỗi sơ đồ dưới đây biểu diễn **đúng một tổ hợp Docker Compose thực tế đã được kiểm chứng**, tách biệt rõ các vùng mạng (`edge_net`, `db_net`, `broker_net`, `storage_net`, `storage_public_net`, `integration_net`) và các cổng được phép mở ra máy chủ (`127.0.0.1`).

---

## D06 — Single Database Deployment (`compose.yaml`)

Lệnh khởi chạy:
```powershell
docker compose -f compose.yaml up --build -d --wait --wait-timeout 300
```
Đặc điểm bảo mật biên: **Chỉ duy nhất** container `gatekeeper` mở cổng `127.0.0.1:8080:8080` ra host. `frontend`, `api` và `mysql` không mở bất kỳ cổng host nào; `db_net` được cấu hình `internal: true`.

```mermaid
flowchart LR
    HostBrowser["Host Browser / Client\nhttp://localhost:8080"]

    subgraph HostBoundary["Docker Host (Single Database Profile)"]
        subgraph EdgeNet["Network: edge_net (bridge 172.29.240.0/28)"]
            Gate["Container: gatekeeper\n(nginx:1.27-alpine)\nIP: 172.29.240.10\nPort: 127.0.0.1:8080->8080"]
            UI["Container: frontend\n(Next.js 16 Standalone :3000)\nUI + Customer/Admin BFF"]
            API["Container: api\n(Spring Boot 3.5 / Java 21 :8080)\nSPRING_PROFILES_ACTIVE=mysql\nHikariCP Pool=20"]
        end

        subgraph DbNet["Network: db_net (internal: true - No Host/Internet Access)"]
            MySQL[("Container: mysql\n(mysql:8.4 :3306)\nserver-id=1, GTID=ON\nVolume: mysql_data")]
        end
    end

    HostBrowser -->|"HTTP :8080"| Gate
    Gate -->|"/* và /bff/*"| UI
    Gate -->|"/api/* (Trust /32)"| API
    UI -->|"http://api:8080/api/*"| API
    API -->|"JDBC :3306 (Flyway V1..V11)"| MySQL
```

---

## D07 — Primary–Replica Deployment (`compose.yaml` + `compose.cluster.yaml`)

Lệnh khởi chạy:
```powershell
docker compose -f compose.yaml -f compose.cluster.yaml up --build -d --wait --wait-timeout 300
```
Đặc điểm: `mysql-replica` đồng bộ snapshot MVCC + `GTID_PURGED` qua `provision-cluster.sh`, bật cứng `read_only=ON` & `super_read_only=ON`. `telemetry-sidecar` chia sẻ network namespace với `api` (`network_mode: "service:api"`) để đọc `127.0.0.1:8080/api/internal/telemetry` trong khi `gatekeeper` chặn `403` mọi truy cập `/api/internal/*` từ bên ngoài.

```mermaid
flowchart LR
    HostBrowser["Host Browser\nhttp://localhost:8080"]

    subgraph ClusterTopology["Docker Host (Primary–Replica + Sidecar Profile)"]
        subgraph EdgeNet["Network: edge_net"]
            Gate["Container: gatekeeper\n(nginx:1.27-alpine :8080)\nBlocks /api/internal/* -> 403"]
            UI["Container: frontend\n(Next.js UI + BFF :3000)"]
            subgraph PodNamespace["Shared Network Namespace (service:api)"]
                API["Container: api (:8080)\nReadWriteRoutingDataSource\n+ ReplicaHealthMonitor"]
                Sidecar["Container: telemetry-sidecar\n(python:3.12-alpine)\ntelemetry_collector.py"]
            end
        end

        subgraph DbNet["Network: db_net (internal: true)"]
            Primary[("Container: mysql (:3306)\nPrimary RW (server-id=1)\nVolume: mysql_data")]
            Replica[("Container: mysql-replica (:3306)\nGTID Replica RO (server-id=2)\nsuper_read_only=ON\nAccounts: replicator, replica_monitor\nVolume: mysql_replica_data")]
        end
    end

    HostBrowser -->|"HTTP :8080"| Gate
    Gate -->|"/*, /bff/*"| UI
    Gate -->|"/api/*"| API
    UI -->|"http://api:8080"| API
    Sidecar -.->|"Loopback Poll 10s\n127.0.0.1:8080/api/internal/telemetry"| API

    API -->|"Write TX + STRONG Reads\n(Primary Hikari Pool)"| Primary
    API -->|"EVENTUAL Reads + Lag/Thread Probe\n(Replica Hikari Pool - Fail-safe -> Primary)"| Replica
    Primary -.->|"Async GTID Binlog Stream\n(Auto_Position=1)"| Replica
```

---

## D08 — Advanced Stack Deployment (`Full Phase 3`)

Lệnh khởi chạy:
```powershell
docker compose `
  -f compose.yaml `
  -f compose.storage.yaml `
  -f compose.async.yaml `
  -f compose.workers.yaml `
  -f compose.integration.yaml `
  up --build -d --scale job-worker=2 --wait --wait-timeout 300
```
Đặc điểm phân vùng mạng (`5` bridge networks):
- `127.0.0.1:8080` (`gatekeeper`): luồng UI, BFF và REST API metadata.
- `127.0.0.1:19000` (`object-storage` trên `storage_public_net` cô lập): **chỉ** phục vụ tải file nhị phân trực tiếp bằng Presigned URL (Valet Key); cổng quản trị `:9001`, RabbitMQ `:5672/:15672`, Ambassador `:8095` và Simulator `:8090` hoàn toàn không mở ra host.

```mermaid
flowchart TB
    Browser["Customer / Admin Browser"]

    subgraph PublicPorts["Controlled Host Loopback Entrypoints"]
        Gate["Container: gatekeeper (:8080)\n(edge_net)"]
        S3["Container: object-storage\n(pgsty/silo :9000 -> 127.0.0.1:19000)\n(storage_public_net + storage_net)"]
    end

    subgraph AppTier["Application & Presentation Containers"]
        UI["Container: frontend (:3000)\n(edge_net - 4 BFF Routes)"]
        API["Container: api (:8080)\n(edge_net + db_net + storage_net +\nbroker_net + integration_net)\nAPP_JOBS_WORKER_ENABLED=false\nHikariCP Pool=20"]
    end

    subgraph WorkerTier["Competing Background Workers (db_net + broker_net + storage_net)"]
        W1["Container: job-worker #1\nAPP_JOBS_WORKER_ENABLED=true\nHikariCP Pool=4, prefetch=1"]
        W2["Container: job-worker #2\nAPP_JOBS_WORKER_ENABLED=true\nHikariCP Pool=4, prefetch=1"]
    end

    subgraph InternalInfra["Strictly Internal Networks (Zero Host Ports)"]
        MySQL[("Container: mysql (:3306)\n(db_net - internal)")]
        RMQ[["Container: rabbitmq (:5672)\n(broker_net - internal)\nstore.events + store.jobs.exchange"]]
        Amb["Container: ambassador (:8095)\n(nginx:1.27-alpine on integration_net)\nInjects X-Provider-Api-Key"]
        Sim["Container: provider-simulator (:8090)\n(python:3.12-alpine on integration_net)\nPayment / Shipping / Email / Legacy"]
    end

    Browser -->|"HTTP Metadata :8080"| Gate
    Browser -->|"Direct Binary PUT/GET :19000\n(SigV4 Presigned Valet Key)"| S3
    Gate -->|"/*, /bff/*"| UI
    Gate -->|"/api/*"| API
    UI -->|"http://api:8080"| API

    API -->|"SQL + Outbox + CQRS"| MySQL
    API -->|"Verify Magic Bytes & Presign"| S3
    API -.->|"Confirmed Outbox Publish\n& Event Subscribers"| RMQ
    API -->|"HTTP Outbound\n(0 Secrets in API)"| Amb
    Amb -->|"Allowlisted HTTP\n+ X-Provider-Api-Key"| Sim

    RMQ -.->|"store.jobs.{high,normal,low}"| W1
    RMQ -.->|"store.jobs.{high,normal,low}"| W2
    W1 -->|"Leased Claim + Batch Import"| MySQL
    W2 -->|"Leased Claim + Batch Import"| MySQL
    W1 -->|"Stream CSV / Put Report"| S3
    W2 -->|"Stream CSV / Put Report"| S3
```

---

## D09 — Horizontal Scaling Deployment (`compose.scale.yaml`)

Lệnh khởi chạy:
```powershell
$env:GATEKEEPER_CONF_FILE = "./deploy/nginx/gatekeeper-scale.conf"
docker compose -f compose.yaml -f compose.async.yaml -f compose.scale.yaml up --build -d --wait --wait-timeout 300
```
Đặc điểm mở rộng ngang phi trạng thái:
- Nginx cân bằng tải **round-robin không sticky session** qua `api` (`api-1`), `api-2`, `api-3` với passive failover an toàn (`proxy_next_upstream error;`).
- **Ngân sách kết nối MySQL có kiểm soát**: `7 + 7 + 6 = 20` kết nối tổng cộng, bằng đúng ngân sách 1 node để không làm sập MySQL khi nhân bản API.
- **Đồng bộ xóa cache liên instance**: Mỗi API tạo queue riêng `store.cache.invalidate.<instanceId>.<token>` (`x-expires=180000`) bind `product.#` trên `store.events`.

```mermaid
flowchart LR
    Client["Concurrent Browsers / Load Generator\nhttp://localhost:8080"]

    subgraph ScaleStack["Stateless Horizontal Scaling Topology (compose.scale.yaml)"]
        LB["Container: gatekeeper\n(gatekeeper-scale.conf)\nRound-Robin LB (No Sticky Session)\nproxy_next_upstream error"]
        UI["Container: frontend (:3000)\nINTERNAL_API_BASE_URL=http://gatekeeper:8080"]

        subgraph Node1["Stateless Node 1 (Flyway Leader)"]
            API1["Container: api (APP_INSTANCE_ID=api-1)\nSPRING_FLYWAY_ENABLED=true\nHikariCP Pool=7"]
            SC1["Container: telemetry-sidecar\n(service:api)"]
        end

        subgraph Node2["Stateless Node 2"]
            API2["Container: api-2 (APP_INSTANCE_ID=api-2)\nSPRING_FLYWAY_ENABLED=false\nHikariCP Pool=7"]
            SC2["Container: telemetry-sidecar-2\n(service:api-2)"]
        end

        subgraph Node3["Stateless Node 3"]
            API3["Container: api-3 (APP_INSTANCE_ID=api-3)\nSPRING_FLYWAY_ENABLED=false\nHikariCP Pool=6"]
            SC3["Container: telemetry-sidecar-3\n(service:api-3)"]
        end

        MySQL[("Container: mysql (:3306)\nShared Authoritative State\n(Total Budget = 7+7+6 = 20 Conns)")]
        RMQ[["Container: rabbitmq (:5672)\nTopic Exchange: store.events\nFan-out Cache Invalidation"]]
    end

    Client -->|"HTTP :8080"| LB
    LB -->|"/*, /bff/*"| UI
    UI -->|"http://gatekeeper:8080/api/*"| LB
    LB -->|"/api/* (1/3)"| API1
    LB -->|"/api/* (1/3)"| API2
    LB -->|"/api/* (1/3)"| API3

    SC1 -.-> API1
    SC2 -.-> API2
    SC3 -.-> API3

    API1 -->|"JDBC (<=7)"| MySQL
    API2 -->|"JDBC (<=7)"| MySQL
    API3 -->|"JDBC (<=6)"| MySQL

    API1 -.->|"ProductUpdated + store.cache.invalidate.api-1.*"| RMQ
    API2 -.->|"store.cache.invalidate.api-2.*"| RMQ
    API3 -.->|"store.cache.invalidate.api-3.*"| RMQ
```
