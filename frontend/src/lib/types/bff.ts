import type {
  AdminDashboardSummary,
  JobQueueTelemetry,
  NotificationItem,
  Order,
  OrderFulfillmentView,
  Product,
  ResilienceOverview,
} from '@/lib/types/models';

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

export interface CustomerOrderDetailBffResponse {
  order: Order;
  /** null when fulfillment service failed (degraded=true), never disguised as missing payment/shipment. */
  fulfillment: OrderFulfillmentView | null;
  /** Concise timeline notifications scoped strictly to this orderId; null when notifications upstream failed. */
  orderNotifications: Pick<NotificationItem, 'id' | 'category' | 'title' | 'message' | 'createdAt' | 'read'>[] | null;
  degraded: boolean;
  warnings: string[];
}

export interface AdminMessagingSummaryView {
  brokerEnabled: boolean;
  brokerReachable: boolean | null;
  outboxPending: number;
  outboxPublished: number;
  outboxFailed: number;
  consumerProcessedCount: number;
  consumerFailureCount: number;
  dlqRoutedCount: number;
  totalQueueDepth: number | null;
  totalDlqDepth: number | null;
}

export interface AdminOperationsOverviewBffResponse {
  messaging: AdminMessagingSummaryView | null;
  jobQueues: JobQueueTelemetry | null;
  resilience: ResilienceOverview | null;
  degraded: boolean;
  warnings: string[];
}
