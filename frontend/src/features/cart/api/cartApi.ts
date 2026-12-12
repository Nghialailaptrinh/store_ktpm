import http from '@/lib/http/client';
import type { CartLine } from '@/lib/types/models';

/** Lấy toàn bộ giỏ hàng của khách đang đăng nhập. */
export async function getCart(): Promise<CartLine[]> {
  return http.get<CartLine[]>('/api/cart');
}

/** Đặt số lượng cụ thể cho một sản phẩm trong giỏ; trả về giỏ mới. */
export async function setCartItemQuantity(productId: number, quantity: number): Promise<CartLine[]> {
  return http.put<CartLine[]>(`/api/cart/items/${productId}`, { quantity });
}

/** Cộng dồn số lượng sản phẩm nguyên tử tại backend (tránh lost update khi mở nhiều tab). */
export async function addItemToCart(productId: number, incrementBy = 1): Promise<CartLine[]> {
  const step = Math.max(1, Math.floor(incrementBy));
  return http.post<CartLine[]>(`/api/cart/items/${productId}/increment`, { quantity: step });
}

/** Xóa một dòng hàng khỏi giỏ. */
export async function removeCartItem(productId: number): Promise<void> {
  return http.delete(`/api/cart/items/${productId}`);
}

/** Xóa toàn bộ giỏ hàng. */
export async function clearCart(): Promise<void> {
  return http.delete('/api/cart');
}
