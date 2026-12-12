"use client";

import { useEffect, useState } from "react";
import http, { getStoredToken } from "@/lib/http/client";
import type { OrderResponse, ProductResponse } from "@/lib/types/api";
import type {
    AdminOperationsOverviewBffResponse,
    AdminOverviewBffResponse,
} from "@/lib/types/bff";
import type {
    DashboardAnalyticsView,
    ProjectionRebuildReport,
} from "@/lib/types/models";

interface DashboardStatistics {
    totalActiveProducts: number;
    totalOrders: number;
    revenue: number;
    pendingOrders: number;
}

const initialStatistics: DashboardStatistics = {
    totalActiveProducts: 0,
    totalOrders: 0,
    revenue: 0,
    pendingOrders: 0,
};

function formatCurrency(amount: number): string {
    return amount.toLocaleString("vi-VN", {
        style: "currency",
        currency: "VND",
        maximumFractionDigits: 0,
    });
}

export default function AdminDashboard() {
    const [orders, setOrders] = useState<OrderResponse[]>([]);
    const [lowStockProducts, setLowStockProducts] = useState<ProductResponse[] | null>([]);
    const [warnings, setWarnings] = useState<string[]>([]);
    const [operations, setOperations] = useState<AdminOperationsOverviewBffResponse | null>(null);
    const [projection, setProjection] = useState<DashboardAnalyticsView | null>(null);
    const [isRebuildingProjection, setIsRebuildingProjection] = useState(false);
    const [rebuildMessage, setRebuildMessage] = useState<string | null>(null);
    const [statistics, setStatistics] =
        useState<DashboardStatistics>(initialStatistics);
    const [isLoading, setIsLoading] = useState(true);
    const [error, setError] = useState<string | null>(null);

    useEffect(() => {
        let isMounted = true;

        async function fetchDashboardData() {
            try {
                setIsLoading(true);
                setError(null);

                const token = getStoredToken();
                const authHeaders: Record<string, string> = token
                    ? { Authorization: `Bearer ${token}` }
                    : {};
                const [res, opsRes, projPayload] = await Promise.all([
                    fetch("/bff/admin/overview", {
                        headers: authHeaders,
                        cache: "no-store",
                    }),
                    fetch("/bff/admin/operations-overview", {
                        headers: authHeaders,
                        cache: "no-store",
                    }).catch(() => null),
                    http
                        .get<DashboardAnalyticsView>(
                            "/api/admin/dashboard/projection-summary?days=7&topProducts=5"
                        )
                        .catch(() => null),
                ]);
                const body = await res.json();
                if (!res.ok) {
                    throw new Error(body?.message || "Không thể tải dữ liệu Admin BFF");
                }
                const overview = body as AdminOverviewBffResponse;
                let opsPayload: AdminOperationsOverviewBffResponse | null = null;
                if (opsRes && opsRes.ok) {
                    try {
                        opsPayload = (await opsRes.json()) as AdminOperationsOverviewBffResponse;
                    } catch {
                        opsPayload = null;
                    }
                }

                if (!isMounted) {
                    return;
                }

                setOrders(overview.recentOrders);
                setLowStockProducts(overview.lowStockProducts);
                setWarnings(overview.warnings ?? []);
                setOperations(opsPayload);
                setProjection(projPayload);

                setStatistics({
                    totalActiveProducts: overview.summary.totalActiveProducts,
                    totalOrders: overview.summary.totalOrders,
                    revenue: overview.summary.completedRevenue,
                    pendingOrders: overview.summary.pendingOrders,
                });
            } catch (err) {
                if (!isMounted) {
                    return;
                }

                setError(
                    err instanceof Error
                        ? err.message
                        : "Không thể tải dữ liệu Dashboard"
                );
            } finally {
                if (isMounted) {
                    setIsLoading(false);
                }
            }
        }

        void fetchDashboardData();

        return () => {
            isMounted = false;
        };
    }, []);

    function renderStatistics() {
        return (
            <section className="dashboardSection">
                <h2 className="sectionTitle">Thống kê</h2>

                <div className="statisticsGrid">
                    <div className="statisticsCard">
                        <h3>Sản phẩm đang hoạt động</h3>
                        <p>
                            {isLoading
                                ? "Đang tải..."
                                : error
                                    ? "--"
                                    : statistics.totalActiveProducts.toLocaleString(
                                        "vi-VN"
                                    )}
                        </p>
                    </div>

                    <div className="statisticsCard">
                        <h3>Tổng đơn hàng</h3>
                        <p>
                            {isLoading
                                ? "Đang tải..."
                                : error
                                    ? "--"
                                    : statistics.totalOrders.toLocaleString(
                                        "vi-VN"
                                    )}
                        </p>
                    </div>

                    <div className="statisticsCard">
                        <h3>Doanh thu (đơn hoàn thành)</h3>
                        <p>
                            {isLoading
                                ? "Đang tải..."
                                : error
                                    ? "--"
                                    : formatCurrency(statistics.revenue)}
                        </p>
                    </div>

                    <div className="statisticsCard">
                        <h3>Đơn chờ xử lý</h3>
                        <p>
                            {isLoading
                                ? "Đang tải..."
                                : error
                                    ? "--"
                                    : statistics.pendingOrders.toLocaleString(
                                        "vi-VN"
                                    )}
                        </p>
                    </div>
                </div>

                {error && (
                    <p role="alert">
                        Không thể tải thống kê: {error}
                    </p>
                )}
            </section>
        );
    }

    function renderRecentOrders() {
        return (
            <section className="dashboardSection">
                <h2 className="sectionTitle">Đơn hàng gần đây</h2>

                <div className="recentOrdersTable">
                    <table>
                        <thead>
                        <tr>
                            <th>Mã đơn hàng</th>
                            <th>Người nhận</th>
                            <th>Ngày đặt</th>
                            <th>Tổng tiền</th>
                            <th>Trạng thái</th>
                        </tr>
                        </thead>

                        <tbody>
                        {isLoading ? (
                            <tr>
                                <td colSpan={5}>Đang tải dữ liệu...</td>
                            </tr>
                        ) : error ? (
                            <tr>
                                <td colSpan={5}>{error}</td>
                            </tr>
                        ) : orders.length === 0 ? (
                            <tr>
                                <td colSpan={5}>
                                    Chưa có dữ liệu đơn hàng
                                </td>
                            </tr>
                        ) : (
                            orders.map((order) => (
                                <tr key={order.id}>
                                    <td>{order.orderCode}</td>
                                    <td>{order.recipientName}</td>
                                    <td>
                                        {new Date(
                                            order.createdAt
                                        ).toLocaleString("vi-VN")}
                                    </td>
                                    <td>
                                        {formatCurrency(order.totalAmount)}
                                    </td>
                                    <td>{order.status}</td>
                                </tr>
                            ))
                        )}
                        </tbody>
                    </table>
                </div>
            </section>
        );
    }

    function renderLowStockAlerts() {
        if (isLoading || error) {
            return null;
        }
        if (lowStockProducts === null) {
            return (
                <section className="dashboardSection">
                    <h2 className="sectionTitle">Cảnh báo sắp hết hàng (≤ 5)</h2>
                    <p role="alert">
                        {warnings[0] ?? "Không thể tải dữ liệu cảnh báo tồn kho thấp (trạng thái suy giảm)."}
                    </p>
                </section>
            );
        }
        if (lowStockProducts.length === 0) {
            return null;
        }
        return (
            <section className="dashboardSection">
                <h2 className="sectionTitle">Cảnh báo sắp hết hàng (≤ 5)</h2>
                <div className="recentOrdersTable">
                    <table>
                        <thead>
                        <tr>
                            <th>SKU</th>
                            <th>Tên sản phẩm</th>
                            <th>Tồn kho còn lại</th>
                        </tr>
                        </thead>
                        <tbody>
                        {lowStockProducts.map((p) => (
                            <tr key={p.id}>
                                <td>{p.sku}</td>
                                <td>{p.name}</td>
                                <td>{p.stockQuantity}</td>
                            </tr>
                        ))}
                        </tbody>
                    </table>
                </div>
            </section>
        );
    }

    function renderOperationsOverview() {
        if (isLoading || error || !operations) {
            return null;
        }
        const msg = operations.messaging;
        const jq = operations.jobQueues;
        const res = operations.resilience;
        const providers = res ? Object.values(res.providers) : [];

        return (
            <section className="dashboardSection" data-testid="admin-operations-overview">
                <h2 className="sectionTitle">Giám sát vận hành kiến trúc (Outbox · Workers · Resilience)</h2>
                {operations.degraded && operations.warnings.length > 0 && (
                    <p role="alert" style={{ color: "#92400e", marginBottom: "0.75rem" }}>
                        Trạng thái suy giảm một phần: {operations.warnings.join(" · ")}
                    </p>
                )}
                <div className="statisticsGrid">
                    <div className="statisticsCard">
                        <h3>Event Backbone &amp; Outbox</h3>
                        <p style={{ fontSize: "0.95rem" }}>
                            {msg
                                ? `RabbitMQ: ${msg.brokerEnabled ? (msg.brokerReachable ? "UP" : "DOWN") : "OFF"} · Outbox chờ: ${msg.outboxPending} · DLQ: ${msg.totalDlqDepth ?? msg.dlqRoutedCount}`
                                : "Không khả dụng"}
                        </p>
                    </div>
                    <div className="statisticsCard">
                        <h3>Background Job Workers</h3>
                        <p style={{ fontSize: "0.95rem" }}>
                            {jq
                                ? `Đang chờ/chạy: ${jq.activeJobsInDb} · Hoàn tất: ${jq.jobsCompletedCount} · Lỗi: ${jq.jobsFailedCount}`
                                : "Không khả dụng"}
                        </p>
                    </div>
                    <div className="statisticsCard">
                        <h3>External Provider Resilience</h3>
                        <p style={{ fontSize: "0.95rem" }}>
                            {res
                                ? `Chế độ ${res.resilienceMode} · CB OPEN/HALF_OPEN: ${providers.filter((p) => p.degraded).length}/${providers.length}`
                                : "Không khả dụng"}
                        </p>
                    </div>
                </div>
            </section>
        );
    }

    async function handleRebuildProjection() {
        try {
            setIsRebuildingProjection(true);
            setRebuildMessage(null);
            const report = await http.post<ProjectionRebuildReport>(
                "/api/admin/dashboard/projections/rebuild",
                null
            );
            const refreshed = await http.get<DashboardAnalyticsView>(
                "/api/admin/dashboard/projection-summary?days=7&topProducts=5"
            );
            setProjection(refreshed);
            setRebuildMessage(
                `Đã đối soát ${report.projectedOrdersCount.toLocaleString("vi-VN")} đơn trong ${report.durationMs} ms.`
            );
        } catch (err) {
            setRebuildMessage(
                err instanceof Error
                    ? `Không thể tái lập Read Model: ${err.message}`
                    : "Không thể tái lập Read Model"
            );
        } finally {
            setIsRebuildingProjection(false);
        }
    }

    function renderCqrsProjectionPanel() {
        if (isLoading || error || !projection) {
            return null;
        }
        return (
            <section className="dashboardSection" data-testid="cqrs-projection-panel">
                <div
                    style={{
                        display: "flex",
                        flexWrap: "wrap",
                        justifyContent: "space-between",
                        alignItems: "center",
                        gap: "0.75rem",
                        marginBottom: "0.75rem",
                    }}
                >
                    <h2 className="sectionTitle" style={{ marginBottom: 0 }}>
                        Phân tích doanh thu CQRS Read Model
                    </h2>
                    <button
                        type="button"
                        data-testid="rebuild-projection-btn"
                        disabled={isRebuildingProjection}
                        onClick={() => void handleRebuildProjection()}
                        style={{
                            padding: "0.4rem 0.85rem",
                            borderRadius: "6px",
                            border: "1px solid #cbd5e1",
                            background: "#f8fafc",
                            cursor: isRebuildingProjection ? "not-allowed" : "pointer",
                            fontWeight: 600,
                        }}
                    >
                        {isRebuildingProjection ? "Đang đối soát..." : "Đối soát / Tái lập Projection"}
                    </button>
                </div>

                <p
                    data-testid="cqrs-freshness-notice"
                    style={{ fontSize: "0.88rem", color: "#475569", marginBottom: "0.75rem" }}
                >
                    Dữ liệu thống kê CQRS được cập nhật bất đồng bộ từ luồng sự kiện (Eventual Consistency, có thể trễ ngắn so với giao dịch tức thời). Cập nhật lúc:{" "}
                    <strong>{new Date(projection.lastUpdatedAt).toLocaleString("vi-VN")}</strong>
                    {projection.lastRebuiltAt && (
                        <>
                            {" · "}Đối soát gần nhất:{" "}
                            <strong>{new Date(projection.lastRebuiltAt).toLocaleString("vi-VN")}</strong>
                        </>
                    )}
                </p>

                {rebuildMessage && (
                    <p
                        role="status"
                        data-testid="cqrs-rebuild-status"
                        style={{ fontSize: "0.88rem", color: "#0f766e", marginBottom: "0.75rem" }}
                    >
                        {rebuildMessage}
                    </p>
                )}

                <div className="statisticsGrid" style={{ marginBottom: "1rem" }}>
                    {projection.statusBreakdown.map((item) => (
                        <div key={item.status} className="statisticsCard">
                            <h3>Trạng thái {item.status}</h3>
                            <p style={{ fontSize: "1rem" }}>
                                {item.orderCount.toLocaleString("vi-VN")} đơn · {formatCurrency(item.totalAmount)}
                            </p>
                        </div>
                    ))}
                </div>

                {projection.topProducts.length > 0 && (
                    <div className="recentOrdersTable">
                        <table>
                            <thead>
                                <tr>
                                    <th>Top sản phẩm</th>
                                    <th>SL đặt</th>
                                    <th>SL hoàn tất</th>
                                    <th>SL đã hủy</th>
                                    <th>Doanh thu hoàn tất</th>
                                </tr>
                            </thead>
                            <tbody>
                                {projection.topProducts.map((tp) => (
                                    <tr key={tp.productId}>
                                        <td>{tp.productName}</td>
                                        <td>{tp.unitsOrdered.toLocaleString("vi-VN")}</td>
                                        <td>{tp.unitsCompleted.toLocaleString("vi-VN")}</td>
                                        <td>{tp.unitsCancelled.toLocaleString("vi-VN")}</td>
                                        <td>{formatCurrency(tp.completedRevenue)}</td>
                                    </tr>
                                ))}
                            </tbody>
                        </table>
                    </div>
                )}
            </section>
        );
    }

    return (
        <main className="adminDashboard">
            <h1 className="dashboardTitle">Admin Dashboard</h1>

            {renderStatistics()}
            {renderCqrsProjectionPanel()}
            {renderOperationsOverview()}
            {renderLowStockAlerts()}
            {renderRecentOrders()}
        </main>
    );
}