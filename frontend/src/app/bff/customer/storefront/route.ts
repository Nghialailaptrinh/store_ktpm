import { NextRequest } from 'next/server';
import {
  buildBffJsonResponse,
  fetchBackendJson,
  forwardUpstreamFailure,
  resolveCorrelationId,
} from '@/lib/bffUpstream';
import type { CustomerBffAuthStatus, CustomerStorefrontBffResponse } from '@/lib/types/bff';
import type { CartLine, PagedProducts } from '@/lib/types/models';

export async function GET(request: NextRequest) {
  const correlationId = resolveCorrelationId(request);
  const auth = request.headers.get('authorization');

  const catalogPromise = fetchBackendJson<PagedProducts>('/api/products?page=0&size=8', {
    correlationId,
  });
  const cartPromise = auth
    ? fetchBackendJson<CartLine[]>('/api/cart', {
        authorization: auth,
        correlationId,
      })
    : Promise.resolve(null);

  const [catalogRes, cartRes] = await Promise.all([catalogPromise, cartPromise]);
  if (!catalogRes.ok) {
    return forwardUpstreamFailure(catalogRes, '/bff/customer/storefront', correlationId);
  }

  let authStatus: CustomerBffAuthStatus = auth ? 'AUTHENTICATED' : 'ANONYMOUS';
  let cartSummary: CustomerStorefrontBffResponse['cartSummary'] = null;
  let degraded = false;
  const warnings: string[] = [];

  if (cartRes) {
    if (cartRes.ok) {
      const lines = cartRes.data;
      cartSummary = {
        itemCount: lines.length,
        totalQuantity: lines.reduce((sum, item) => sum + item.quantity, 0),
        estimatedSubtotal: lines.reduce((sum, item) => sum + item.unitPrice * item.quantity, 0),
      };
    } else if (cartRes.status === 401 || cartRes.status === 403) {
      // Never silently disguise an expired/invalid JWT as an empty cart (F06.6).
      authStatus = 'TOKEN_INVALID';
      warnings.push('Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại để đồng bộ giỏ hàng.');
    } else {
      degraded = true;
      warnings.push('Tạm thời không tải được tóm tắt giỏ hàng.');
    }
  }

  const payload: CustomerStorefrontBffResponse = {
    featuredProducts: catalogRes.data.items,
    totalCatalogCount: catalogRes.data.totalElements,
    cartSummary,
    authStatus,
    degraded,
    warnings,
  };

  return buildBffJsonResponse(payload, 200, correlationId);
}
