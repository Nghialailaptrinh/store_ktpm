import { NextRequest } from 'next/server';
import {
  buildBffJsonResponse,
  fetchBackendJson,
  forwardUpstreamFailure,
  resolveCorrelationId,
} from '@/lib/bffUpstream';
import type { CustomerOrderDetailBffResponse } from '@/lib/types/bff';
import type { Order, OrderFulfillmentView, PagedNotifications } from '@/lib/types/models';

export async function GET(request: NextRequest) {
  const correlationId = resolveCorrelationId(request);
  const auth = request.headers.get('authorization');
  if (!auth) {
    return buildBffJsonResponse(
      {
        timestamp: new Date().toISOString(),
        status: 401,
        code: 'UNAUTHORIZED',
        message: 'Yêu cầu đăng nhập khách hàng',
        path: '/bff/customer/order-detail',
        fields: null,
      },
      401,
      correlationId,
    );
  }

  const rawId = request.nextUrl.searchParams.get('id') ?? '';
  const orderId = Number(rawId);
  if (!Number.isInteger(orderId) || orderId <= 0) {
    return buildBffJsonResponse(
      {
        timestamp: new Date().toISOString(),
        status: 400,
        code: 'INVALID_ORDER_ID',
        message: 'Mã đơn hàng không hợp lệ.',
        path: '/bff/customer/order-detail',
        fields: null,
      },
      400,
      correlationId,
    );
  }

  const [orderRes, fulfillmentRes, notificationsRes] = await Promise.all([
    fetchBackendJson<Order>(`/api/orders/${orderId}`, {
      authorization: auth,
      correlationId,
    }),
    fetchBackendJson<OrderFulfillmentView>(`/api/orders/${orderId}/fulfillment`, {
      authorization: auth,
      correlationId,
    }),
    fetchBackendJson<PagedNotifications>('/api/users/me/notifications?page=0&size=20', {
      authorization: auth,
      correlationId,
    }),
  ]);

  // Core order resource is authoritative (enforces JWT authentication & IDOR ownership at backend)
  if (!orderRes.ok) {
    return forwardUpstreamFailure(orderRes, '/bff/customer/order-detail', correlationId);
  }

  const warnings: string[] = [];
  let degraded = false;
  let fulfillment: OrderFulfillmentView | null = null;
  let orderNotifications: CustomerOrderDetailBffResponse['orderNotifications'] = null;

  if (fulfillmentRes.ok) {
    fulfillment = fulfillmentRes.data;
  } else if (fulfillmentRes.status === 401 || fulfillmentRes.status === 403) {
    return forwardUpstreamFailure(fulfillmentRes, '/bff/customer/order-detail', correlationId);
  } else {
    degraded = true;
    warnings.push('Tạm thời không tải được thông tin thanh toán và vận đơn đối tác.');
  }

  if (notificationsRes.ok) {
    const orderIdStr = String(orderId);
    orderNotifications = notificationsRes.data.items
      .filter((n) => n.referenceType === 'ORDER' && n.referenceId === orderIdStr)
      .slice(0, 8)
      .map((n) => ({
        id: n.id,
        category: n.category,
        title: n.title,
        message: n.message,
        createdAt: n.createdAt,
        read: n.read,
      }));
  } else if (notificationsRes.status !== 401 && notificationsRes.status !== 403) {
    degraded = true;
    warnings.push('Tạm thời không tải được lịch sử thông báo sự kiện đơn hàng.');
  }

  const payload: CustomerOrderDetailBffResponse = {
    order: orderRes.data,
    fulfillment,
    orderNotifications,
    degraded,
    warnings,
  };

  return buildBffJsonResponse(payload, 200, correlationId);
}
