import type { AdminDashboardSummary, Order, Product } from '@/lib/types/models';

export interface AdminOverviewBffResponse {
  summary: AdminDashboardSummary;
  recentOrders: Order[];
  /** null when upstream low-stock service failed (degraded=true) so UI never mistakes failure for "no alerts". */
  lowStockProducts: Product[] | null;
  degraded: boolean;
  warnings: string[];
}

export type CustomerBffAuthStatus = 'ANONYMOUS' | 'AUTHENTICATED' | 'TOKEN_INVALID';

export interface CustomerStorefrontBffResponse {
  featuredProducts: Product[];
  totalCatalogCount: number;
  cartSummary: {
    itemCount: number;
    totalQuantity: number;
    estimatedSubtotal: number;
  } | null;
  authStatus: CustomerBffAuthStatus;
  degraded: boolean;
  warnings: string[];
}
