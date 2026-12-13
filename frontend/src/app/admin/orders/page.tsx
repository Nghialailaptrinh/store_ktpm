"use client";

import { useEffect, useRef, useState } from "react";
import {ORDER_STATUS_LABEL, } from "@/lib/order"
import { LegacyOrderSnapshotItem, Order, OrderFulfillmentView, OrderStatus } from "@/lib/types/models";
import adminApi from "@/features/admin/api/adminApi";
import OrderStatusSelect from "@/features/admin/components/OrderStatusSelect";
import { ApiRequestError } from "@/lib/http/client";

const PAGE_SIZE = 5;

export default function AdminOrdersPage() {
    const orderRequestSeq = useRef(0);
    const [orders, setOrders] = useState<Order[]>([]);

    // Filter
    const [selectedStatus, setSelectedStatus] = useState<OrderStatus | "">("");
    const [searchCode, setSearchCode] = useState<string>("");
    const [isStatusOpen, setIsStatusOpen] = useState(false);

    // phân trang
    const [currentPage, setCurrentPage] = useState<number>(0);
    const [totalPages, setTotalPages] = useState<number>(0);
    const [pageInput, setPageInput] = useState("1");

    // Loading and error
    const [isLoadingOrders, setIsLoadingOrders] = useState<boolean>(true);

    const [orderError, setOrderError] = useState<string | null>(null);

    // Updating status
    const [updatingOrderId, setUpdatingOrderId] = useState<number | null>(
        null
    );
    const [fulfillmentMap, setFulfillmentMap] = useState<Record<number, OrderFulfillmentView>>({});
    const [legacyCodeInput, setLegacyCodeInput] = useState<string>("LEG-2025-0001");
    const [legacyResult, setLegacyResult] = useState<LegacyOrderSnapshotItem | null>(null);
    const [legacyError, setLegacyError] = useState<string | null>(null);

    const handleInspectFulfillment = async (orderId: number) => {
        try {
            const view = await adminApi.getOrderFulfillment(orderId);
            setFulfillmentMap((prev) => ({ ...prev, [orderId]: view }));
        } catch (err) {
            alert(err instanceof ApiRequestError ? err.message : "Không tải được trạng thái tích hợp.");
        }
    };

    const handleAdminSyncShipment = async (orderId: number) => {
        try {
            await adminApi.createOrSyncOrderShipment(orderId);
            await handleInspectFulfillment(orderId);
        } catch (err) {
            alert(err instanceof ApiRequestError ? err.message : "Đồng bộ vận đơn thất bại.");
        }
    };

    const handleAdminReconcilePayment = async (orderId: number) => {
        try {
            await adminApi.reconcileOrderPayment(orderId);
            await handleInspectFulfillment(orderId);
        } catch (err) {
            alert(err instanceof ApiRequestError ? err.message : "Đối soát thanh toán thất bại.");
        }
    };

    const handleImportLegacy = async (e: React.FormEvent) => {
        e.preventDefault();
        setLegacyError(null);
        setLegacyResult(null);
        try {
            const imported = await adminApi.importLegacyOrder(legacyCodeInput);
            setLegacyResult(imported);
        } catch (err) {
            setLegacyError(err instanceof ApiRequestError ? err.message : "Tra cứu hệ thống cũ thất bại.");
        }
    };

    // Load orders
    const loadOrders = async (
        status: OrderStatus | "" = selectedStatus,
        code: string = searchCode,
        page: number = 0,
    ) => {
        const reqSeq = ++orderRequestSeq.current;
        setIsLoadingOrders(true);
        setOrderError(null);

        try {
            const result = await adminApi.getOrders({
                status: status || undefined,
                keyword: code.trim() || undefined,
                page: page,
                size: PAGE_SIZE
            });

            if (reqSeq !== orderRequestSeq.current) return;
            setOrders(result.items);
            setCurrentPage(result.page);
            setTotalPages(result.totalPages);
            setPageInput(String(result.page + 1));

        } catch (error) {
            if (reqSeq !== orderRequestSeq.current) return;
            console.error("Lỗi tải danh sách đơn hàng:", error);

            if (error instanceof ApiRequestError) {
                setOrderError(error.message);
            } else {
                setOrderError("Đã xảy ra lỗi không xác định.");
            }

            setOrders([]);
            setTotalPages(0);
            setCurrentPage(0);

        } finally {
            if (reqSeq === orderRequestSeq.current) setIsLoadingOrders(false);
        }
    };

    // Initial load
    useEffect(() => {
        loadOrders();
    }, []);

    // Filter by status
    const handleFilter = (status: OrderStatus | "") => {
        setSelectedStatus(status);
        loadOrders(status, searchCode);
    };

    // Search by order code
    const handleSearch = (e: React.FormEvent<HTMLFormElement>) => {
        e.preventDefault();
        loadOrders(selectedStatus, searchCode);
    };

    // Change page
    const handlePageChange = (page: number) => {
        if (
            isLoadingOrders || page < 0 ||
            page >= totalPages || page === currentPage
        ) {
            return;
        }

        loadOrders(selectedStatus, searchCode, page);
    };

    const handleGoToPage = () => {
        const page = Number(pageInput);

        if (
            !Number.isInteger(page) ||
            page < 1 ||
            page > totalPages
        ) {
            alert(`Vui lòng nhập trang từ 1 đến ${totalPages}`);
            return;
        }

        handlePageChange(page - 1);
    };

    // Update order status
    const handleUpdateStatus = async (
        orderId: number,
        status: OrderStatus
    ) => {
        const confirmed = confirm(
            `Bạn có chắc muốn chuyển trạng thái đơn hàng sang "${ORDER_STATUS_LABEL[status]}" không?`
        );

        if (!confirmed) {
            return;
        }

        setUpdatingOrderId(orderId);

        try {
            const updatedOrder = await adminApi.updateOrderStatus(
                orderId,
                status
            );

            setOrders((prev) =>
                prev.map((order) =>
                    order.id === orderId
                        ? { ...order, ...updatedOrder }
                        : order
                )
            );

        } catch (error) {
            console.error("Lỗi cập nhật trạng thái đơn hàng:", error);

            if (error instanceof ApiRequestError) {
                alert(error.message);
            } else {
                alert("Đã xảy ra lỗi không xác định.");
            }

        } finally {
            setUpdatingOrderId(null);
        }
    };

    // Format currency
    const formatCurrency = (amount: number) => {
        return new Intl.NumberFormat("vi-VN", {
            style: "currency",
            currency: "VND"
        }).format(amount);
    };

    // Format date
    const formatDate = (date: string) => {
        return new Date(date).toLocaleString("vi-VN");
    };

    return (
        <div className="admin-orders-page">
            <h1>Quản lý đơn hàng</h1>

            <form
                onSubmit={handleImportLegacy}
                className="card"
                data-testid="legacy-order-import-form"
                style={{ marginBottom: "1rem", padding: "0.85rem 1rem" }}
            >
                <div style={{ display: "flex", alignItems: "center", gap: "0.6rem", flexWrap: "wrap" }}>
                    <strong>Đối chiếu đơn Hệ thống cũ (ACL Legacy Shop):</strong>
                    <input
                        type="text"
                        value={legacyCodeInput}
                        onChange={(ev) => setLegacyCodeInput(ev.target.value)}
                        placeholder="Ví dụ: LEG-2025-0001"
                        style={{ padding: "0.35rem 0.6rem" }}
                    />
                    <button type="submit" className="btn secondary">
                        Tra cứu &amp; Nhập qua ACL
                    </button>
                </div>
                {legacyResult && (
                    <p style={{ margin: "0.5rem 0 0", fontSize: "0.86rem", color: "#065f46" }}>
                        Đã dịch qua ACL ({legacyResult.sourceSystem}): Mã <strong>{legacyResult.orderReference}</strong> · Khách:{" "}
                        {legacyResult.customerName} · Tổng: {formatCurrency(legacyResult.totalAmountVnd)} · Trạng thái Store:{" "}
                        {ORDER_STATUS_LABEL[legacyResult.mappedStatus]}
                    </p>
                )}
                {legacyError && (
                    <p style={{ margin: "0.5rem 0 0", fontSize: "0.86rem", color: "#b91c1c" }}>
                        {legacyError}
                    </p>
                )}
            </form>

            {/* Search and filter */}
            <form
                className="orders-filter"
                onSubmit={handleSearch}
            >
                <div className="orders-search">
                    <input
                        type="text"
                        value={searchCode}
                        onChange={(e) => setSearchCode(e.target.value)}
                        placeholder="Nhập mã đơn hàng..."
                        maxLength={32}
                    />

                    <button type="submit">
                        Tìm kiếm
                    </button>
                </div>

                <div className="orders-status-filter">
                    <label htmlFor="orderStatusFilter">
                        Lọc theo trạng thái
                    </label>

                    <div className="status-dropdown">
                        <button
                            type="button"
                            className="status-dropdown-button"
                            onClick={() => setIsStatusOpen(!isStatusOpen)}
                            aria-expanded={isStatusOpen}
                        >
                            {selectedStatus
                                ? ORDER_STATUS_LABEL[selectedStatus]
                                : "Tất cả trạng thái"}
                            <span className="status-dropdown-arrow"></span>
                        </button >

                        {isStatusOpen && (
                            <div className="status-dropdown-menu">
                                <button
                                    type="button"
                                    onClick={() => {
                                        handleFilter("");
                                        setIsStatusOpen(false);
                                    }}
                                >
                                    Tất cả trạng thái
                                </button>

                                {Object.entries(ORDER_STATUS_LABEL).map(
                                    ([status, label]) => (
                                        <button
                                            key={status}
                                            type="button"
                                            onClick={() => {
                                                handleFilter(status as OrderStatus);
                                                setIsStatusOpen(false);
                                            }}
                                        >
                                            {label}
                                        </button>
                                    )
                                )}
                            </div>
                        )}
                    </div>
                </div>
            </form>

            {/* Order list */}
            {isLoadingOrders ? (
                <p className="orders-loading">
                    Đang tải danh sách đơn hàng...
                </p>
            ) : orderError && orders.length === 0 ? (
                <p className="orders-error">
                    {orderError}
                </p>
            ) : orders.length === 0 ? (
                <p className="orders-empty">
                    Không tìm thấy đơn hàng nào.
                </p>
            ) : (
                <>
                    <div className="orders-list">
                        {orders.map((order) => (
                            <div
                                className="order-card"
                                key={order.id}
                            >
                                <div className="order-card-header">
                                    <div>
                                        <h3>{order.orderCode}</h3>
                                        <p>
                                            Ngày đặt: {formatDate(order.createdAt)}
                                        </p>
                                    </div>

                                    <span
                                        className={`order-status order-status-${order.status.toLowerCase()}`}
                                    >
                                        {ORDER_STATUS_LABEL[order.status]}
                                    </span>
                                </div>

                                <div className="order-information">
                                    <p>
                                        <strong>Người nhận:</strong>{" "}
                                        {order.recipientName}
                                    </p>

                                    <p>
                                        <strong>Số điện thoại:</strong>{" "}
                                        {order.recipientPhone}
                                    </p>

                                    <p>
                                        <strong>Địa chỉ:</strong>{" "}
                                        {order.shippingAddress}
                                    </p>

                                    <p>
                                        <strong>Tổng tiền:</strong>{" "}

                                            {formatCurrency(order.totalAmount)}

                                    </p>
                                </div>

                                <div className="order-items">
                                    <h4>Sản phẩm trong đơn</h4>

                                    {order.items.map((item) => (
                                        <div
                                            className="order-item"
                                            key={item.id}
                                        >
                                            <span>{item.productName}</span>

                                            <span>
                                                {item.quantity} x{" "}
                                                {formatCurrency(item.unitPrice)}
                                            </span>

                                            <strong>
                                                {formatCurrency(item.lineTotal)}
                                            </strong>
                                        </div>
                                    ))}
                                </div>

                                <div className="order-card-footer">
                                    <div className="order-status-control">
                                        <label>
                                            Cập nhật trạng thái
                                        </label>

                                        <OrderStatusSelect
                                            currentStatus={order.status}
                                            onChange={(status) =>
                                                handleUpdateStatus(
                                                    order.id,
                                                    status
                                                )
                                            }
                                        />
                                    </div>

                                    {updatingOrderId === order.id && (
                                        <span className="order-updating">
                                            Đang cập nhật...
                                        </span>
                                    )}
                                    <div style={{ display: "flex", gap: "0.45rem", flexWrap: "wrap", marginTop: "0.5rem" }}>
                                        <button
                                            type="button"
                                            className="btn secondary"
                                            onClick={() => void handleInspectFulfillment(order.id)}
                                        >
                                            Thanh toán &amp; Vận đơn
                                        </button>
                                        {order.status !== "CANCELLED" && (
                                            <button
                                                type="button"
                                                className="btn secondary"
                                                onClick={() => void handleAdminSyncShipment(order.id)}
                                            >
                                                Đồng bộ vận đơn
                                            </button>
                                        )}
                                        {fulfillmentMap[order.id]?.payment?.status === "UNKNOWN" && (
                                            <button
                                                type="button"
                                                className="btn secondary"
                                                onClick={() => void handleAdminReconcilePayment(order.id)}
                                            >
                                                Đối soát UNKNOWN
                                            </button>
                                        )}
                                    </div>
                                    {fulfillmentMap[order.id] && (
                                        <div style={{ fontSize: "0.83rem", marginTop: "0.45rem", color: "#374151" }}>
                                            TT: <strong>{fulfillmentMap[order.id].payment?.status ?? "COD"}</strong> · Vận đơn:{" "}
                                            <strong>
                                                {fulfillmentMap[order.id].shipment
                                                    ? `${fulfillmentMap[order.id].shipment?.waybillCode} (${fulfillmentMap[order.id].shipment?.status})`
                                                    : "Chưa tạo"}
                                            </strong>
                                        </div>
                                    )}
                                </div>
                            </div>
                        ))}
                    </div>

                    {orderError && (
                        <p className="orders-error">
                            {orderError}
                        </p>
                    )}

                </>
            )}
            <div className="orders-pagination">
                <button
                    onClick={() => handlePageChange(currentPage - 1)}
                    disabled={currentPage === 0 || isLoadingOrders}
                >
                    Trước
                </button>

                <span className="order-page-info">
                    Trang
                <input
                    type="number"
                    min={1}
                    max={totalPages}
                    value={pageInput}
                    disabled={totalPages === 0 || isLoadingOrders}
                    onChange={(e) => setPageInput(e.target.value)}
                    onKeyDown={(e) => {
                        if (e.key === "Enter") {
                            handleGoToPage();
                        }
                    }}
                />
                    / {totalPages}
                </span>

                <button
                    onClick={() => handlePageChange(currentPage + 1)}
                    disabled={
                        currentPage >= totalPages - 1 || isLoadingOrders
                    }
                >
                    Sau
                </button>
            </div>
        </div>
    );
}
