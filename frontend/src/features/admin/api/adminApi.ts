import {
    AdjustmentRequest,
    CreateProductRequest,
    PagedOrders, PagedProducts, ProductResponse,
    UpdateProductRequest,
    UpdateStockRequest
} from "@/lib/types/api";
import http from "@/lib/http/client";
import {
    AdminProductImagesOverview,
    InventoryMovement,
    Order,
    OrderStatus,
    Paged,
    ProductImageItem,
    UploadIntent,
} from "@/lib/types/models";

class AdminApi {
    getDashboardSummary(): Promise<{
        totalActiveProducts: number;
        totalOrders: number;
        pendingOrders: number;
        completedRevenue: number;
    }> {
        return http.get("/api/admin/dashboard/summary");
    }

    createProduct(data: CreateProductRequest) {
        return  http.post<ProductResponse>("/api/products", data);
    }

    updateProduct(id:number, data: UpdateProductRequest) {
         return  http.put<ProductResponse>("/api/products/" + id, data);
    }

    updateProductStock(id:number, data: UpdateStockRequest) {
        return  http.patch<ProductResponse>("/api/products/" + id + "/stock", data);
    }

    deleteProduct(id:number) {
         return  http.delete("/api/products/" + id);
    }

    getProducts(page: number = 0, size: number = 10, keyword?: string): Promise<PagedProducts> {
         const params = new URLSearchParams();
         const trimmedKeyword = keyword?.trim();
         if (trimmedKeyword) {
            params.set("q", trimmedKeyword);
         }
         params.set("page", String(page));
         params.set("size", String(size));

         return http.get<PagedProducts>(
             "/api/admin/products?" + params.toString()
         );
    }

    adjustInventory(productId: number, payload: AdjustmentRequest): Promise<InventoryMovement> {
        return http.post<InventoryMovement>("/api/admin/products/"+ productId +"/inventory/adjustments", payload);
    }

    getOrders(params: { status?: OrderStatus; keyword?: string; page?: number; size?: number }): Promise<PagedOrders> {
        const query = new URLSearchParams();

        if (params.status) {
            query.set("status", params.status);
        }

        if (params.keyword?.trim()) {
            query.set("code", params.keyword.trim());
        }

        if (params.page !== undefined) {
            query.set("page", String(params.page));
        }

        if (params.size !== undefined) {
            query.set("size", String(params.size));
        }

        const queryString = query.toString();

        return http.get<PagedOrders>(
            "/api/admin/orders/search" + (queryString ? "?" + queryString : "")
        );
    }

    updateOrderStatus(id: number, status: OrderStatus): Promise<Order> {
        return  http.patch<Order>("/api/admin/orders/" + id + "/status", {status});
    }

    async getInventoryMovements(productId: number, page?: number, size?: number): Promise<Paged<InventoryMovement>> {
        const movements = await http.get<InventoryMovement[]>(
            "/api/admin/products/"+productId+"/inventory");

        if (page === undefined && size === undefined) {
            return {
                items: movements,
                page: 0,
                size: movements.length,
                totalElements: movements.length,
                totalPages: 1,
            };
        }

        if (page === undefined) {
            page = 0;
        }

        if (size === undefined) {
            size = 10;
        }

        const start = (page) * (size);
        const end = start + (size);

        const items = movements.slice(start, end);
        return {
            items: items,
            page: page,
            size: size,
            totalElements: movements.length,
            totalPages: Math.ceil(movements.length / size),
        };
    }

    getProductImagesOverview(productId: number): Promise<AdminProductImagesOverview> {
        return http.get<AdminProductImagesOverview>(`/api/admin/products/${productId}/images`);
    }

    createProductImageUploadIntent(
        productId: number,
        payload: { fileName: string; contentType: string; sizeBytes: number }
    ): Promise<UploadIntent> {
        return http.post<UploadIntent>(`/api/admin/products/${productId}/images/upload-intents`, payload);
    }

    completeProductImageUpload(
        productId: number,
        imageId: string,
        payload: { primary?: boolean; displayOrder?: number } = {}
    ): Promise<ProductImageItem> {
        return http.post<ProductImageItem>(
            `/api/admin/products/${productId}/images/${encodeURIComponent(imageId)}/complete`,
            payload
        );
    }

    updateProductImage(
        productId: number,
        imageId: string,
        payload: { primary?: boolean; displayOrder?: number }
    ): Promise<ProductImageItem> {
        return http.patch<ProductImageItem>(
            `/api/admin/products/${productId}/images/${encodeURIComponent(imageId)}`,
            payload
        );
    }

    deleteProductImage(productId: number, imageId: string): Promise<void> {
        return http.delete(`/api/admin/products/${productId}/images/${encodeURIComponent(imageId)}`);
    }
}
const adminApi = new AdminApi();

export default adminApi;