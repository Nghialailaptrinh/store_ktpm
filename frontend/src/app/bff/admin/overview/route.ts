import { NextRequest, NextResponse } from 'next/server';
import { fetchBackendJson, forwardUpstreamError } from '@/lib/bffUpstream';
import type {
  AdminDashboardSummary,
  Order,
  PagedOrders,
  PagedProducts,
  Product,
} from '@/lib/types/models';

export interface AdminOverviewBffResponse {
  summary: AdminDashboardSummary;
  recentOrders: Order[];
  lowStockProducts: Product[];
}

const LOW_STOCK_THRESHOLD = 5;

export async function GET(request: NextRequest) {
  const auth = request.headers.get('authorization');
  if (!auth) {
    return NextResponse.json(
      { status: 401, code: 'UNAUTHORIZED', message: 'Yêu cầu đăng nhập quản trị' },
      { status: 401 },
    );
  }

  const [summaryRes, ordersRes, productsRes] = await Promise.all([
    fetchBackendJson<AdminDashboardSummary>('/api/admin/dashboard/summary', auth),
    fetchBackendJson<PagedOrders>('/api/admin/orders/search?page=0&size=5', auth),
    fetchBackendJson<PagedProducts>('/api/products?page=0&size=50', auth),
  ]);

  if (!summaryRes.ok) {
    return forwardUpstreamError(summaryRes.status, summaryRes.errorBody);
  }
  if (!ordersRes.ok) {
    return forwardUpstreamError(ordersRes.status, ordersRes.errorBody);
  }

  const lowStockProducts = productsRes.ok
    ? productsRes.data.items
        .filter((p) => p.stockQuantity <= LOW_STOCK_THRESHOLD)
        .sort((a, b) => a.stockQuantity - b.stockQuantity)
        .slice(0, 5)
    : [];

  const payload: AdminOverviewBffResponse = {
    summary: summaryRes.data,
    recentOrders: ordersRes.data.items,
    lowStockProducts,
  };

  return NextResponse.json(payload, { status: 200 });
}
