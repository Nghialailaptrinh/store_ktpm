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

/** Cộng dồn số lượng sản phẩm vào giỏ hàng hiện tại thay vì ghi đè về 1. */
export async function addItemToCart(productId: number, incrementBy = 1): Promise<CartLine[]> {
  const step = Math.max(1, Math.floor(incrementBy));
  const currentCart = await getCart();
  const existing = currentCart.find((item) => item.productId === productId);
  const nextQuantity = (existing?.quantity ?? 0) + step;
  return setCartItemQuantity(productId, nextQuantity);
}

/** Xóa một dòng hàng khỏi giỏ. */
export async function removeCartItem(productId: number): Promise<void> {
  return http.delete(`/api/cart/items/${productId}`);
}

/** Xóa toàn bộ giỏ hàng. */
export async function clearCart(): Promise<void> {
  return http.delete('/api/cart');
}
