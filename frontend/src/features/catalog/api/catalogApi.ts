import http from '@/lib/http/client';
import type { PagedProducts, Product, ProductImageItem } from '@/lib/types/models';

/** Lấy danh sách sản phẩm ACTIVE có phân trang. */
export async function listProducts(page = 0, size = 12): Promise<PagedProducts> {
  const qs = new URLSearchParams({ page: String(page), size: String(size) });
  return http.get<PagedProducts>(`/api/products?${qs.toString()}`);
}

/** Tìm kiếm sản phẩm theo từ khóa kết hợp phân trang. */
export async function searchProducts(q: string, page = 0, size = 12): Promise<PagedProducts> {
  const qs = new URLSearchParams({
    q: q.trim(),
    page: String(page),
    size: String(size),
  });
  return http.get<PagedProducts>(`/api/products/search?${qs.toString()}`);
}

/** Chi tiết một sản phẩm. */
export async function getProductById(id: number): Promise<Product> {
  return http.get<Product>(`/api/products/${id}`);
}

/** Danh sách ảnh đã xác minh của sản phẩm (public). */
export async function getProductImages(productId: number): Promise<ProductImageItem[]> {
  return http.get<ProductImageItem[]>(`/api/products/${productId}/images`);
}
