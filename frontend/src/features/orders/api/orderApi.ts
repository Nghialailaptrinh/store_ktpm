import http from '@/lib/http/client';
import type { CartCheckoutPayload, CheckoutPayload, Order, OrderStatus, PagedOrders } from '@/lib/types/models';

/** Thanh toán toàn bộ giỏ hàng (POST /api/cart/checkout) kèm Idempotency-Key chống đặt trùng. */
export async function checkoutCart(payload: CartCheckoutPayload, idempotencyKey?: string): Promise<Order> {
  return http.post<Order>('/api/cart/checkout', payload, {
    headers: idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : undefined,
  });
}

/** Đặt hàng trực tiếp (POST /api/orders) kèm Idempotency-Key nếu có. */
export async function createDirectOrder(payload: CheckoutPayload, idempotencyKey?: string): Promise<Order> {
  return http.post<Order>('/api/orders', payload, {
    headers: idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : undefined,
  });
}

/** Lấy danh sách đơn hàng của khách hàng hiện tại (phân trang). */
export async function listMyOrders(page = 0, size = 10): Promise<PagedOrders> {
  const qs = new URLSearchParams({ page: String(page), size: String(size) });
  return http.get<PagedOrders>(`/api/orders/me?${qs.toString()}`);
}

/** Tìm kiếm / lọc đơn hàng của khách hàng theo trạng thái và phân trang. */
export async function searchMyOrders(params: {
  status?: OrderStatus;
  page?: number;
  size?: number;
}): Promise<PagedOrders> {
  const qs = new URLSearchParams({
    page: String(params.page ?? 0),
    size: String(params.size ?? 10),
  });
  if (params.status) {
    qs.set('status', params.status);
  }
  return http.get<PagedOrders>(`/api/orders/me/search?${qs.toString()}`);
}

/** Chi tiết một đơn hàng của khách hàng. */
export async function getMyOrderById(id: number): Promise<Order> {
  return http.get<Order>(`/api/orders/${id}`);
}

/** Hủy đơn hàng còn ở trạng thái PENDING. */
export async function cancelMyOrder(id: number): Promise<Order> {
  return http.patch<Order>(`/api/orders/${id}/cancel`);
}
