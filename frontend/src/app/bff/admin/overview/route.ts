import { NextRequest } from 'next/server';
import {
  buildBffJsonResponse,
  fetchBackendJson,
  forwardUpstreamFailure,
  resolveCorrelationId,
} from '@/lib/bffUpstream';
import type { AdminOverviewBffResponse } from '@/lib/types/bff';
import type { AdminDashboardSummary, PagedOrders, Product } from '@/lib/types/models';

const LOW_STOCK_THRESHOLD = 5;
const LOW_STOCK_LIMIT = 5;

export async function GET(request: NextRequest) {
  const correlationId = resolveCorrelationId(request);
  const auth = request.headers.get('authorization');
  if (!auth) {
    return buildBffJsonResponse(
      {
        timestamp: new Date().toISOString(),
        status: 401,
        code: 'UNAUTHORIZED',
        message: 'Yêu cầu đăng nhập quản trị',
        path: '/bff/admin/overview',
        fields: null,
      },
      401,
      correlationId,
    );
  }

  const [summaryRes, ordersRes, lowStockRes] = await Promise.all([
    fetchBackendJson<AdminDashboardSummary>('/api/admin/dashboard/summary', {
      authorization: auth,
      correlationId,
    }),
    fetchBackendJson<PagedOrders>('/api/admin/orders/search?page=0&size=5', {
      authorization: auth,
      correlationId,
    }),
    fetchBackendJson<Product[]>(
      `/api/admin/products/low-stock?threshold=${LOW_STOCK_THRESHOLD}&limit=${LOW_STOCK_LIMIT}`,
      {
        authorization: auth,
        correlationId,
      },
    ),
  ]);

  if (!summaryRes.ok) {
    return forwardUpstreamFailure(summaryRes, '/bff/admin/overview', correlationId);
  }
  if (!ordersRes.ok) {
    return forwardUpstreamFailure(ordersRes, '/bff/admin/overview', correlationId);
  }

  const warnings: string[] = [];
  let lowStockProducts: Product[] | null = null;
  let degraded = false;

  if (lowStockRes.ok) {
    lowStockProducts = lowStockRes.data;
  } else if (lowStockRes.status === 401 || lowStockRes.status === 403) {
    return forwardUpstreamFailure(lowStockRes, '/bff/admin/overview', correlationId);
  } else {
    // Never mask a failed low-stock upstream as an empty [] alert list (F06.5).
    degraded = true;
    warnings.push('Không thể tải danh sách cảnh báo sản phẩm sắp hết hàng.');
  }

  const payload: AdminOverviewBffResponse = {
    summary: summaryRes.data,
    recentOrders: ordersRes.data.items,
    lowStockProducts,
    degraded,
    warnings,
  };

  return buildBffJsonResponse(payload, 200, correlationId);
}
