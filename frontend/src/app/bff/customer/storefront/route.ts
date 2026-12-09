import { NextRequest, NextResponse } from 'next/server';
import { fetchBackendJson, forwardUpstreamError } from '@/lib/bffUpstream';
import type { CartLine, PagedProducts, Product } from '@/lib/types/models';

export interface CustomerStorefrontBffResponse {
  featuredProducts: Product[];
  totalCatalogCount: number;
  cartSummary: {
    itemCount: number;
    totalQuantity: number;
    estimatedSubtotal: number;
  } | null;
}

export async function GET(request: NextRequest) {
  const auth = request.headers.get('authorization');

  const catalogPromise = fetchBackendJson<PagedProducts>('/api/products?page=0&size=8', null);
  const cartPromise = auth
    ? fetchBackendJson<CartLine[]>('/api/cart', auth)
    : Promise.resolve(null);

  const [catalogRes, cartRes] = await Promise.all([catalogPromise, cartPromise]);
  if (!catalogRes.ok) {
    return forwardUpstreamError(catalogRes.status, catalogRes.errorBody);
  }

  let cartSummary: CustomerStorefrontBffResponse['cartSummary'] = null;
  if (cartRes && cartRes.ok) {
    const lines = cartRes.data;
    cartSummary = {
      itemCount: lines.length,
      totalQuantity: lines.reduce((sum, item) => sum + item.quantity, 0),
      estimatedSubtotal: lines.reduce((sum, item) => sum + item.unitPrice * item.quantity, 0),
    };
  }

  const payload: CustomerStorefrontBffResponse = {
    featuredProducts: catalogRes.data.items,
    totalCatalogCount: catalogRes.data.totalElements,
    cartSummary,
  };

  return NextResponse.json(payload, { status: 200 });
}
