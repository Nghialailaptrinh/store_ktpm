
"use client";

import { useEffect, useRef, useState } from "react";

import adminApi from "@/features/admin/api/adminApi";
import StockAdjustmentForm from "@/features/admin/components/StockAdjustmentForm";

import { AdjustmentRequest } from "@/lib/types/api";
import { Product, InventoryMovement } from "@/lib/types/models";
import {ApiRequestError} from "@/lib/http/client";

const HISTORY_SIZE = 20;

const MOVEMENT_TYPE_OPTIONS: Array<{ value: string; label: string }> = [
    { value: "", label: "Tất cả loại giao dịch" },
    { value: "OPENING_BALANCE", label: "OPENING_BALANCE (Tồn đầu kỳ)" },
    { value: "PURCHASE", label: "PURCHASE (Nhập hàng)" },
    { value: "SALE", label: "SALE (Xuất bán)" },
    { value: "SALE_REVERSAL", label: "SALE_REVERSAL (Hoàn kho hủy đơn)" },
    { value: "ADJUSTMENT_IN", label: "ADJUSTMENT_IN (Điều chỉnh tăng)" },
    { value: "ADJUSTMENT_OUT", label: "ADJUSTMENT_OUT (Điều chỉnh giảm)" },
];

export default function InventoryPage() {
    const productRequest = useRef(0);
    const movementRequest = useRef(0);
    const [pageSize, setPageSize] = useState(20);
    const [historyPage, setHistoryPage] = useState(0);
    const [historyPages, setHistoryPages] = useState(0);
    const [movementTypeFilter, setMovementTypeFilter] = useState<string>("");
    const [historyRefresh, setHistoryRefresh] = useState(0);

    // Danh sách sản phẩm
    const [products, setProducts] = useState<Product[]>([]);
    const [isLoadingProducts, setIsLoadingProducts] = useState<boolean>(true);

    const [productError, setProductError] = useState<string | null>(null);

    const [searchKeyword, setSearchKeyword] = useState<string>("");
    const [searchedKeyword, setSearchedKeyword] = useState<string>("");

    // Sản phẩm đang được chọn
    const [selectedProductId, setSelectedProductId] = useState<string>("");
    const [editingProduct, setEditingProduct] = useState<Product | null>(null);

    // Phân trang
    const [currentPage, setCurrentPage] = useState<number>(0);
    const [totalPages, setTotalPages] = useState<number>(0);
    const [pageInput, setPageInput] = useState<string>("1");

    // Lịch sử tồn kho
    const [movements, setMovements] = useState<InventoryMovement[]>([]);
    const [isLoadingMovements, setIsLoadingMovements] = useState<boolean>(false);
    const [movementError, setMovementError] = useState<string | null>(null);

    const loadProducts = async (
        keyword: string = searchKeyword,
        page: number = 0, size = pageSize
    ) => {
        const request = ++productRequest.current;
        setIsLoadingProducts(true);
        setProductError(null);

        try {
            const result = await adminApi.getProducts(
                page,
                size,
                keyword
            );

            if (request !== productRequest.current) return;
            setProducts(result.items);
            setCurrentPage(result.page);
            setTotalPages(result.totalPages);
            setPageInput(String(result.page + 1));

        } catch (error) {
            if (request !== productRequest.current) return;
            console.error("Lỗi tải danh sách sản phẩm:", error);

            if (error instanceof ApiRequestError) {
                setProductError(error.message);
            } else {
                setProductError("Đã xảy ra lỗi không xác định.");
            }

            setProducts([]);
            setCurrentPage(0);
            setTotalPages(0);
            setPageInput("1");

        } finally {
            if (request === productRequest.current) setIsLoadingProducts(false);
        }
    };

    useEffect(() => {
        loadProducts();
    }, []);

    const handleSearch = (e: React.FormEvent<HTMLFormElement>) => {
        e.preventDefault();

        setSearchedKeyword(searchKeyword);
        loadProducts(searchKeyword, 0);
    };

    const handlePageChange = (page: number) => {
        if (
            isLoadingProducts ||
            page < 0 ||
            page >= totalPages ||
            page === currentPage
        ) {
            return;
        }

        loadProducts(searchedKeyword, page);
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

    // Tìm sản phẩm đang được chọn
    const selectedProduct = selectedProductId
        ? products.find(
            (product) => product.id === Number(selectedProductId)
        ) : undefined;

    // Tải lịch sử tồn kho khi thay đổi sản phẩm
    useEffect(() => {
        if (!selectedProductId) {
            setMovements([]);
            setMovementError(null);
            return;
        }

        let active = true;
        const reqSeq = ++movementRequest.current;
        const fetchMovementHistory = async () => {
            try {
                setIsLoadingMovements(true);
                setMovementError(null);

                const response = await adminApi.getInventoryMovements(
                    Number(selectedProductId), historyPage, HISTORY_SIZE, movementTypeFilter || undefined
                );

                if (!active || reqSeq !== movementRequest.current) return;
                setHistoryPages(response.totalPages);
                setMovements(response.items);

            } catch (error) {
                if (!active || reqSeq !== movementRequest.current) return;
                console.error("Lỗi khi tải lịch sử tồn kho:", error);

                if (error instanceof ApiRequestError) {
                    setMovementError(error.message);
                } else {
                    setMovementError("Đã xảy ra lỗi không xác định.");
                }

                setMovements([]);
            } finally {
                if (active && reqSeq === movementRequest.current) setIsLoadingMovements(false);
            }
        };

        fetchMovementHistory();
        return () => { active = false; };
    }, [selectedProductId, historyPage, movementTypeFilter, historyRefresh]);

    // Xử lý điều chỉnh tồn kho
    const handleAdjustment = async (data: AdjustmentRequest) => {
        if (!editingProduct) {
            alert("Vui lòng chọn sản phẩm cần chỉnh sửa!");
            return;
        }

        try {
            const productId = editingProduct.id;

            const newMovement = await adminApi.adjustInventory(
                productId,
                data
            );

            // Cập nhật số lượng tồn kho của sản phẩm
            setProducts((prevProducts) =>
                prevProducts.map((product) =>
                    product.id === productId
                        ? {
                            ...product,
                            stockQuantity: newMovement.stockAfter
                        }
                        : product
                )
            );

            // Cập nhật lịch sử tồn kho
            if (selectedProductId === String(productId)) {
                setHistoryPage(0);
                setHistoryRefresh(value => value + 1);
            }

            alert("Điều chỉnh tồn kho thành công!");
            setEditingProduct(null);

        } catch (error) {
            console.error("Lỗi khi điều chỉnh tồn kho:", error);

            if (error instanceof ApiRequestError) {
                alert(error.message);
            } else {
                alert("Đã xảy ra lỗi không xác định.");
            }
        }
    };

    // Hiển thị danh sách sản phẩm
    const renderInventory = () => {
        if (isLoadingProducts) {
            return <p>Đang tải danh sách sản phẩm...</p>;
        }

        if (productError && products.length === 0) {
            return <p>{productError}</p>;
        }

        return (
            <>
                <div className="inventory-product-select">

                    <form onSubmit={handleSearch}>
                        <input
                            type="text"
                            value={searchKeyword}
                            onChange={(e) => setSearchKeyword(e.target.value)}
                            placeholder="Tìm theo tên hoặc SKU..."
                        />

                        <button type="submit" disabled={isLoadingProducts}>
                            Tìm kiếm
                        </button>
                    </form>

                    <label>Sản phẩm mỗi trang
                        <select value={pageSize} onChange={e => {
                            const size = Number(e.target.value);
                            setPageSize(size);
                            void loadProducts(searchedKeyword, 0, size);
                        }}>
                            {[10, 20, 50].map(size => <option key={size}>{size}</option>)}
                        </select>
                    </label>
                    <div className="inventory-product-list">
                        {products.map((product) => (
                            <div className="inventory-product-card" key={product.id}>
                                <h3>{product.name}</h3>
                                <p>SKU: {product.sku}</p>
                                <p>Tồn kho: {product.stockQuantity}</p>

                                <button
                                    type="button"
                                    onClick={() => {
                                        setHistoryPage(0);
                                        setMovementTypeFilter("");
                                        setSelectedProductId(
                                            selectedProductId === String(product.id)
                                                ? ""
                                                : String(product.id)
                                        );
                                    }}
                                >
                                    {selectedProductId === String(product.id)
                                        ? "Ẩn lịch sử"
                                        : "Xem lịch sử"}
                                </button>

                                <button
                                    type="button"
                                    onClick={() => setEditingProduct(product)}
                                >
                                    Chỉnh sửa
                                </button>
                            </div>
                        ))}
                    </div>

                    <div className="products-pagination">
                        <button
                            onClick={() => handlePageChange(currentPage - 1)}
                            disabled={currentPage === 0 || isLoadingProducts}
                        >
                            Trước
                        </button>

                        <div className="products-pagination-info">
                            <span>Trang</span>

                            <input
                                type="number"
                                min="1"
                                max={totalPages}
                                value={pageInput}
                                onChange={(e) => setPageInput(e.target.value)}
                                onKeyDown={(e) => {
                                    if (e.key === "Enter") {
                                        handleGoToPage();
                                    }
                                }}
                            />

                            <span>/ {totalPages}</span>
                        </div>

                        <button
                            onClick={() => handlePageChange(currentPage + 1)}
                            disabled={
                                currentPage >= totalPages - 1 ||
                                isLoadingProducts
                            }
                        >
                            Sau
                        </button>
                    </div>

                </div>

                {productError && (
                    <p>{productError}</p>
                )}

                {products.length === 0 && (
                    <p>Chưa có sản phẩm nào.</p>
                )}
            </>
        );
    };

    // Hiển thị lịch sử nhập/xuất/điều chỉnh
    const renderMovementHistory = () => {
        if (!selectedProductId) {
            return <p>Vui lòng chọn sản phẩm để xem lịch sử tồn kho.</p>;
        }

        if (isLoadingMovements) {
            return <p>Đang tải lịch sử tồn kho...</p>;
        }

        if (movementError) {
            return <p>{movementError}</p>;
        }

        if (movements.length === 0) {
            return <p>Sản phẩm chưa có lịch sử tồn kho.</p>;
        }

        return (
            <div className="inventory-history">
                <table>
                    <thead>
                    <tr>
                        <th>Thời gian</th>
                        <th>Loại giao dịch</th>
                        <th>Thay đổi</th>
                        <th>Tồn trước</th>
                        <th>Tồn sau</th>
                        <th>Ghi chú</th>
                    </tr>
                    </thead>

                    <tbody>
                    {movements.map((movement) => (
                        <tr key={movement.id}>
                            <td>
                                {movement.createdAt.replace("T", " ")}
                            </td>

                            <td>{movement.type}</td>

                            <td>
                                {movement.quantityChange > 0
                                    ? `+${movement.quantityChange}`
                                    : movement.quantityChange}
                            </td>

                            <td>{movement.stockBefore}</td>

                            <td>{movement.stockAfter}</td>

                            <td>{movement.note || "Không có"}</td>
                        </tr>
                    ))}
                    </tbody>
                </table>
                <button disabled={historyPage === 0} onClick={() => setHistoryPage(historyPage - 1)}>Trước</button>
                <span> Trang {historyPage + 1} / {historyPages} </span>
                <button disabled={historyPage + 1 >= historyPages} onClick={() => setHistoryPage(historyPage + 1)}>Sau</button>
            </div>
        );
    };

    return (
        <div className="admin-inventory-page">
            <h1>Quản lý tồn kho</h1>

            {renderInventory()}

            {selectedProduct && (
                <section className="inventory-movement-history">
                    <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", flexWrap: "wrap", gap: "0.75rem", marginBottom: "0.75rem" }}>
                        <h2 style={{ margin: 0 }}>Lịch sử tồn kho – {selectedProduct.name}</h2>
                        <label style={{ display: "inline-flex", alignItems: "center", gap: "0.5rem" }}>
                            <span>Lọc loại giao dịch:</span>
                            <select
                                data-testid="inventory-movement-type-filter"
                                value={movementTypeFilter}
                                onChange={(e) => {
                                    setHistoryPage(0);
                                    setMovementTypeFilter(e.target.value);
                                }}
                            >
                                {MOVEMENT_TYPE_OPTIONS.map((opt) => (
                                    <option key={opt.value} value={opt.value}>
                                        {opt.label}
                                    </option>
                                ))}
                            </select>
                        </label>
                    </div>
                    {renderMovementHistory()}
                </section>
            )}

            {editingProduct && (
                <StockAdjustmentForm
                    key={editingProduct.id}
                    product={editingProduct}
                    onSubmit={handleAdjustment}
                    onClose={() => setEditingProduct(null)}
                />
            )}
        </div>
    );
}
