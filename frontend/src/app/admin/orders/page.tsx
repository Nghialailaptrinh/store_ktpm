"use client";

import { useEffect, useState } from "react";
import {ORDER_STATUS_LABEL, } from "@/lib/order"
import { Order, OrderStatus } from "@/lib/types/models";
import adminApi from "@/features/admin/api/adminApi";
import OrderStatusSelect from "@/features/admin/components/OrderStatusSelect";
import { ApiRequestError } from "@/lib/http/client";

const PAGE_SIZE = 5;

export default function AdminOrdersPage() {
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

    // Load orders
    const loadOrders = async (
        status: OrderStatus | "" = selectedStatus,
        code: string = searchCode,
        page: number = 0,
    ) => {
        setIsLoadingOrders(true);
        setOrderError(null);

        try {
            const result = await adminApi.getOrders({
                status: status || undefined,
                keyword: code.trim() || undefined,
                page: page,
                size: PAGE_SIZE
            });

            setOrders(result.items);
            setCurrentPage(result.page);
            setTotalPages(result.totalPages);
            setPageInput(String(result.page + 1));



        } catch (error) {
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
            setIsLoadingOrders(false);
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
