import type {
  AdminDashboardSummary,
  AuthResult,
  Order,
  OrderStatus,
  PagedOrders,
  PagedProducts,
  Product,
  TokenType,
} from '@/lib/types/models';

export type {
  AdminDashboardSummary,
  AuthResult,
  PagedOrders,
  PagedProducts,
  TokenType,
};

export type ProductResponse = Product;
export type OrderResponse = Order;

export interface ApiError {
  timestamp: string;
  status: number;
  code: string;
  message: string;
  path: string;
  fields?: Record<string, string> | null;
}

export interface CreateProductRequest {
  sku: string;
  name: string;
  description?: string | null;
  price: number;
  stockQuantity: number;
}

export interface UpdateProductRequest {
  name: string;
  description?: string | null;
  price: number;
  stockQuantity: number;
}

export interface UpdateOrderStatusRequest {
  status: OrderStatus;
}

export interface AdjustmentRequest {
  quantityChange: number;
  note?: string | null;
}

export interface UpdateStockRequest {
  stockQuantity: number;
}

export interface LoginRequest {
  email: string;
  password: string;
}

export interface RegisterRequest {
  fullName: string;
  email: string;
  password: string;
}
