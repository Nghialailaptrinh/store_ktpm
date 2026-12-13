
/* eslint-disable @next/next/no-img-element */
"use client";

import { Product } from "@/lib/types/models";
import ProductForm from "@/features/admin/components/ProductForm";
import ProductImageManagerModal from "@/features/admin/components/ProductImageManagerModal";
import { useEffect, useRef, useState } from "react";
import adminApi from "@/features/admin/api/adminApi";
import { ApiRequestError } from "@/lib/http/client";

export default function ProductsPage() {
    const productRequestSeq = useRef(0);
    const [selectedProduct, setSelectedProduct] = useState<Product | null>(null);
    const [isFormOpen, setIsFormOpen] = useState<boolean>(false);
    const [imageManagerProduct, setImageManagerProduct] = useState<Product | null>(null);

    const [products, setProducts] = useState<Product[]>([]);
    const [keyword, setKeyword] = useState<string>("");
    const [searchedKeyword, setSearchedKeyword] = useState<string>("");

    // Pagination
    const [currentPage, setCurrentPage] = useState<number>(0);
    const [totalPages, setTotalPages] = useState<number>(0);
    const [pageInput, setPageInput] = useState<string>("1");


    // Loading and error
    const [isLoadingProducts, setIsLoadingProducts] = useState<boolean>(true);

    const [productError, setProductError] = useState<string | null>(null);

    const PAGE_SIZE = 10;

    // Load first page
    const loadProducts = async (
        page: number = 0,
        searchKeyword: string = keyword
    ) => {
        const reqSeq = ++productRequestSeq.current;
        setIsLoadingProducts(true);
        setProductError(null);

        try {
            const result = await adminApi.getProducts(
                page,
                PAGE_SIZE,
                searchKeyword
            );

            if (reqSeq !== productRequestSeq.current) return;
            setProducts(result.items);
            setCurrentPage(result.page);
            setTotalPages(result.totalPages);
            setPageInput(String(result.page + 1));

        } catch (error) {
            if (reqSeq !== productRequestSeq.current) return;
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
            if (reqSeq === productRequestSeq.current) setIsLoadingProducts(false);
        }
    };

    // change page
    const handlePageChange = (page: number) => {
        if (
            page < 0 ||
            page >= totalPages ||
            isLoadingProducts
        ) {
            return;
        }

        loadProducts(page, searchedKeyword);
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

    useEffect(() => {
        loadProducts();
    }, []);

    const handleCreate = () => {
        setSelectedProduct(null);
        setIsFormOpen(true);
    };

    const handleEdit = (product: Product) => {
        setSelectedProduct(product);
        setIsFormOpen(true);
    };

    const handleDelete = async (product: Product) => {
        const confirmed = confirm(
            `Bạn có chắc muốn ngừng kinh doanh sản phẩm "${product.name}" không?`
        );

        if (!confirmed) return;

        try {
            await adminApi.deleteProduct(product.id);
            await loadProducts();
        } catch (error) {
            console.error("Lỗi ngừng kinh doanh sản phẩm:", error);

            if (error instanceof ApiRequestError) {
                alert(error.message);
            } else {
                alert("Đã xảy ra lỗi không xác định.");
            }
        }
    };

    const handleSearch = (e: React.FormEvent<HTMLFormElement>) => {
        e.preventDefault();
        setSearchedKeyword(keyword);
        loadProducts(0, keyword);
    };

    return (
        <div className="admin-products-page">
            <h1>Quản lý sản phẩm</h1>

            <form
                className="products-search"
                onSubmit={handleSearch}
            >
                <input
                    type="text"
                    placeholder="Tìm kiếm theo tên hoặc SKU..."
                    value={keyword}
                    onChange={(e) => setKeyword(e.target.value)}
                />

                <button type="submit">
                    Tìm kiếm
                </button>
            </form>

            <button
                className="products-create-button"
                onClick={handleCreate}
            >
                Thêm sản phẩm
            </button>

            {isLoadingProducts ? (
                <p>Đang tải danh sách sản phẩm...</p>
            ) : productError && products.length === 0 ? (
                <p>{productError}</p>
            ) : products.length === 0 ? (
                <p className="products-empty">
                    {searchedKeyword.trim()
                        ? "Không tìm thấy sản phẩm phù hợp."
                        : "Chưa có sản phẩm nào."}
                </p>
            ) : (
                <>
                    <div className="products-list">
                        {products.map((product) => (
                            <div
                                className="product-card"
                                key={product.id}
                            >
                                {product.primaryImageUrl && (
                                    <img
                                        src={product.primaryImageUrl}
                                        alt={product.name}
                                        style={{
                                            width: "100%",
                                            maxHeight: "140px",
                                            objectFit: "cover",
                                            borderRadius: "6px",
                                            marginBottom: "8px",
                                        }}
                                    />
                                )}
                                <h3>{product.name}</h3>

                                <p>SKU: {product.sku}</p>
                                <p>Giá: {product.price}</p>
                                <p>Tồn kho: {product.stockQuantity}</p>
                                <p>Trạng thái: {product.status}</p>

                                <div className="product-actions">
                                    <button
                                        className="product-edit-button"
                                        onClick={() => handleEdit(product)}
                                    >
                                        Sửa
                                    </button>

                                    <button
                                        type="button"
                                        data-testid={`manage-images-${product.sku}`}
                                        onClick={() => setImageManagerProduct(product)}
                                    >
                                        Quản lý ảnh
                                    </button>

                                    <button
                                        className="product-delete-button"
                                        onClick={() => handleDelete(product)}
                                    >
                                        Ngừng kinh doanh
                                    </button>
                                </div>
                            </div>
                        ))}
                    </div>

                    {productError && (
                        <p>{productError}</p>
                    )}
                </>
            )}


            {totalPages > 0 && (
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
            )}


            {isFormOpen && (
                <ProductForm
                    product={selectedProduct}
                    onClose={() => {
                        setIsFormOpen(false);
                        setSelectedProduct(null);
                    }}
                    onSubmit={async (data) => {
                        try {
                            if ("sku" in data) {
                                await adminApi.createProduct(data);
                            } else {
                                if (selectedProduct === null) {
                                    return;
                                }

                                await adminApi.updateProduct(
                                    selectedProduct.id,
                                    data
                                );
                            }

                            await loadProducts();
                            setIsFormOpen(false);
                            setSelectedProduct(null);

                        } catch (error) {
                            console.error("Lỗi lưu sản phẩm:", error);

                            if (error instanceof ApiRequestError) {
                                alert(error.message);
                            } else {
                                alert("Đã xảy ra lỗi không xác định.");
                            }
                        }
                    }}
                />
            )}

            {imageManagerProduct && (
                <ProductImageManagerModal
                    product={imageManagerProduct}
                    onClose={() => setImageManagerProduct(null)}
                    onChanged={() => {
                        void loadProducts(currentPage, searchedKeyword);
                    }}
                />
            )}
        </div>
    );
}
