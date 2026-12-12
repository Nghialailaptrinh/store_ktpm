export type Role = 'ADMIN' | 'CUSTOMER';

export type ProductStatus = 'ACTIVE' | 'INACTIVE';

export interface Product {
  id: number;
  sku: string;
  name: string;
  description: string;
  price: number;
  stockQuantity: number;
  status: ProductStatus;
  version: number;
  primaryImageUrl?: string | null;
}

export type UploadSessionStatus = 'PENDING' | 'UPLOADED' | 'VERIFIED' | 'FAILED' | 'EXPIRED';

export interface UploadIntent {
  imageId: string;
  uploadUrl: string;
  objectKey: string;
  expiresInSeconds: number;
  requiredHeaders: Record<string, string>;
  status: UploadSessionStatus;
}

export interface ProductImageItem {
  imageId: string;
  productId: number;
  objectKey: string;
  url: string;
  contentType: string;
  sizeBytes: number;
  displayOrder: number;
  primary: boolean;
  createdAt: string;
}

export interface UploadSessionItem {
  imageId: string;
  originalFilename: string;
  contentType: string;
  declaredSizeBytes: number;
  actualSizeBytes: number | null;
  status: UploadSessionStatus;
  failureReason: string | null;
  expiresAt: string;
  createdAt: string;
  completedAt: string | null;
}

export interface AdminProductImagesOverview {
  images: ProductImageItem[];
  uploadSessions: UploadSessionItem[];
}

export interface UserAvatar {
  userId: number;
  objectKey: string | null;
  url: string | null;
  sizeBytes: number;
  updatedAt: string | null;
}

export interface NotificationItem {
  id: number;
  category: string;
  title: string;
  message: string;
  referenceType: string | null;
  referenceId: string | null;
  read: boolean;
  createdAt: string;
  readAt: string | null;
}

export interface PagedNotifications {
  items: NotificationItem[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
  unreadCount: number;
}

export interface Paged<T> {
  items: T[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export type PagedProducts = Paged<Product>;
export type PagedOrders = Paged<Order>;

export interface CartLine {
  productId: number;
  sku: string;
  name: string;
  unitPrice: number;
  stockQuantity: number;
  productStatus: ProductStatus;
  quantity: number;
}

export type OrderStatus = 'PENDING' | 'CONFIRMED' | 'SHIPPING' | 'COMPLETED' | 'CANCELLED';

export interface OrderItem {
  id: number;
  productId: number;
  productName: string;
  unitPrice: number;
  quantity: number;
  lineTotal: number;
}

export interface Order {
  id: number;
  orderCode: string;
  userId: number;
  recipientName: string;
  recipientPhone: string;
  shippingAddress: string;
  status: OrderStatus;
  totalAmount: number;
  createdAt: string;
  updatedAt: string;
  items: OrderItem[];
}

export type TokenType = 'Bearer';

export interface AuthResult {
  accessToken: string;
  tokenType: TokenType | string;
  email: string;
  role: Role;
}

export interface CurrentUser {
  id: number;
  email: string;
  fullName: string;
  roles: string[];
}

/** Dữ liệu gửi khi thanh toán từ giỏ hàng (POST /api/cart/checkout). */
export interface CartCheckoutPayload {
  recipientName: string;
  recipientPhone: string;
  shippingAddress: string;
}

/** Dữ liệu gửi khi đặt hàng trực tiếp (POST /api/orders). */
export interface CheckoutPayload extends CartCheckoutPayload {
  items: { productId: number; quantity: number }[];
}

export type InventoryMovementType =
  | 'OPENING_BALANCE'
  | 'PURCHASE'
  | 'SALE'
  | 'SALE_REVERSAL'
  | 'ADJUSTMENT_IN'
  | 'ADJUSTMENT_OUT';

export interface InventoryMovement {
  id: number;
  productId: number;
  orderId: number | null;
  type: InventoryMovementType;
  quantityChange: number;
  stockBefore: number;
  stockAfter: number;
  referenceCode: string | null;
  note: string | null;
  actorUserId: number | null;
  createdAt: string;
}

export interface AdminDashboardSummary {
  totalActiveProducts: number;
  totalOrders: number;
  pendingOrders: number;
  completedRevenue: number;
}

export type BackgroundJobStatus = 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
export type BackgroundJobType =
  | 'IMPORT_PRODUCTS'
  | 'EXPORT_SALES_REPORT'
  | 'GENERATE_ORDER_INVOICE'
  | 'SEND_NOTIFICATION'
  | 'PROCESS_PRODUCT_IMAGE';
export type JobPriority = 'HIGH' | 'NORMAL' | 'LOW';
export type ReportExportType = 'REVENUE' | 'ORDERS' | 'INVENTORY' | 'TOP_PRODUCTS';

export interface CsvUploadIntent {
  uploadId: string;
  objectKey: string;
  uploadUrl: string;
  expiresInSeconds: number;
  requiredHeaders: Record<string, string>;
}

export interface AcceptedJob {
  jobId: string;
  status: BackgroundJobStatus;
  statusUrl: string;
}

export interface BackgroundJobItem {
  jobId: string;
  jobType: BackgroundJobType;
  priority: JobPriority;
  ownerUserId: number;
  status: BackgroundJobStatus;
  policy: string;
  parameters: string | null;
  totalItems: number;
  processedItems: number;
  succeededItems: number;
  failedItems: number;
  errorSummary: string | null;
  resultObjectKey: string | null;
  downloadUrl: string | null;
  workerId: string | null;
  attemptCount: number;
  createdAt: string;
  startedAt: string | null;
  completedAt: string | null;
}

export interface ImportRowErrorItem {
  id: number;
  jobId: string;
  lineNumber: number;
  rawSku: string | null;
  errorCode: string;
  errorMessage: string;
  createdAt: string;
}

export interface JobQueueTelemetry {
  workerBrokerEnabled: boolean;
  activeWorkers: number;
  activeJobsInDb: number;
  oldestQueuedJobAgeMs: number | null;
  queueDepths: Record<string, number> | null;
  dlqDepths: Record<string, number> | null;
  jobsCompletedCount: number;
  jobsFailedCount: number;
}

export type PaymentStatus = 'PENDING' | 'CONFIRMED' | 'FAILED' | 'UNKNOWN' | 'REFUNDED';
export type ShipmentStatus = 'PENDING' | 'SHIPPING' | 'DELIVERED' | 'RETURNED';

export interface ShippingQuote {
  quoteId: string;
  feeVnd: number;
  currency: string;
  estimatedDays: number;
}

export interface PaymentRecordItem {
  paymentId: string;
  orderId: number;
  userId: number;
  amount: number;
  currency: string;
  status: PaymentStatus;
  providerTransactionId: string | null;
  idempotencyKey: string;
  failureReason: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface ShipmentItem {
  shipmentId: string;
  orderId: number;
  orderCode: string;
  waybillCode: string;
  shippingFee: number;
  currency: string;
  status: ShipmentStatus;
  address: {
    recipientName: string;
    recipientPhone: string;
    addressLine: string;
  };
  createdAt: string;
  updatedAt: string;
}

export interface OrderFulfillmentView {
  orderId: number;
  orderCode: string;
  orderStatus: OrderStatus;
  orderTotalAmount: number;
  payment: PaymentRecordItem | null;
  shipment: ShipmentItem | null;
  shippingProviderDegraded: boolean;
  paymentProviderDegraded: boolean;
}

export interface LegacyOrderSnapshotItem {
  sourceSystem: string;
  orderReference: string;
  customerName: string;
  customerPhone: string;
  totalAmountVnd: number;
  mappedStatus: OrderStatus;
  importedAt: string;
}

export interface ProviderResilienceSnapshot {
  providerKey: string;
  circuitBreakerState: string;
  failureRatePct: number | null;
  bufferedCalls: number;
  failedCalls: number;
  notPermittedCalls: number;
  bulkheadAvailableConcurrentCalls: number;
  bulkheadMaxAllowedConcurrentCalls: number;
  bulkheadRejectedCount: number;
  retryAttemptsCount: number;
  lastCallLatencyMs: number | null;
  degraded: boolean;
}

export interface ResilienceOverview {
  resilienceMode: string;
  providers: Record<string, ProviderResilienceSnapshot>;
}

export interface ProjectionStatusMetric {
  status: string;
  orderCount: number;
  totalAmount: number;
}

export interface DailySalesMetric {
  salesDate: string;
  ordersCount: number;
  completedCount: number;
  cancelledCount: number;
  grossOrderedAmount: number;
  completedRevenue: number;
}

export interface TopProductMetric {
  productId: number;
  productName: string;
  unitsOrdered: number;
  unitsCompleted: number;
  unitsCancelled: number;
  completedRevenue: number;
}

export interface DashboardAnalyticsView {
  sourceModel: string;
  totalActiveProducts: number;
  totalOrders: number;
  pendingOrders: number;
  completedOrders: number;
  cancelledOrders: number;
  completedRevenue: number;
  statusBreakdown: ProjectionStatusMetric[];
  recentDailySales: DailySalesMetric[];
  topProducts: TopProductMetric[];
  lastUpdatedAt: string;
  lastRebuiltAt: string | null;
  eventualConsistencyNotice: boolean;
}

export interface ProjectionRebuildReport {
  projectedOrdersCount: number;
  projectedDaysCount: number;
  projectedProductsCount: number;
  reconciledCompletedRevenue: number;
  durationMs: number;
  rebuiltAt: string;
}


