'use client';

import { useCallback, useEffect, useState } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useAuth } from '@/features/auth/context/auth';
import { addItemToCart } from '@/features/cart/api/cartApi';
import ProductGrid from '@/features/catalog/components/ProductGrid';
import { formatVND } from '@/lib/format';
import { getStoredToken, setStoredToken } from '@/lib/http/client';
import type { Product } from '@/lib/types/models';
import type { CustomerStorefrontBffResponse } from '@/lib/types/bff';

export default function HomePage() {
  const [featured, setFeatured] = useState<Product[]>([]);
  const [cartSummary, setCartSummary] = useState<CustomerStorefrontBffResponse['cartSummary']>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const { isAuthenticated } = useAuth();
  const router = useRouter();

  const loadStorefront = useCallback(async () => {
    const token = getStoredToken();
    const res = await fetch('/bff/customer/storefront', {
      headers: token ? { Authorization: `Bearer ${token}` } : {},
      cache: 'no-store',
    });
    const body = await res.json();
    if (!res.ok) {
      throw new Error(body?.message || 'Không tải được dữ liệu cửa hàng.');
    }
    const data = body as CustomerStorefrontBffResponse;
    setFeatured(data.featuredProducts);
    setCartSummary(data.cartSummary);
    if (data.authStatus === 'TOKEN_INVALID') {
      setStoredToken(null);
      setNotice(data.warnings[0] ?? 'Phiên đăng nhập đã hết hạn, vui lòng đăng nhập lại.');
    } else if (data.degraded && data.warnings.length > 0) {
      setNotice(data.warnings[0]);
    }
  }, []);

  useEffect(() => {
    loadStorefront()
      .catch((e: Error) => {
        setFeatured([]);
        setError(e.message || 'Không tải được danh sách sản phẩm.');
      })
      .finally(() => setLoading(false));
  }, [isAuthenticated, loadStorefront]);

  const handleAddToCart = useCallback(
    async (productId: number) => {
      if (!isAuthenticated) {
        router.push('/login');
        return;
      }
      setError('');
      setNotice('');
      try {
        await addItemToCart(productId, 1);
        await loadStorefront();
        setNotice('Đã thêm sản phẩm vào giỏ hàng.');
      } catch (e) {
        setError(e instanceof Error ? e.message : 'Không thể thêm vào giỏ hàng.');
      }
    },
    [isAuthenticated, loadStorefront, router],
  );

  function renderBanners() {
    return (
      <div className="hero">
        <h1>Chào mừng đến Single Store</h1>
        <p>Sản phẩm chất lượng, giao nhanh tận nơi.</p>
        {cartSummary && cartSummary.totalQuantity > 0 ? (
          <p className="muted">
            Giỏ hàng hiện có <strong>{cartSummary.totalQuantity}</strong> sản phẩm ({formatVND(cartSummary.estimatedSubtotal)}) —{' '}
            <Link href="/cart">Xem giỏ hàng</Link>
          </p>
        ) : null}
        <Link className="btn btn-primary" href="/products">
          Xem sản phẩm
        </Link>
      </div>
    );
  }

  function renderFeaturedProducts() {
    if (loading) {
      return <p className="muted">Đang tải…</p>;
    }
    return <ProductGrid products={featured} onAddToCart={handleAddToCart} />;
  }

  return (
    <section>
      {renderBanners()}
      <h2>Sản phẩm nổi bật</h2>
      {notice ? <p className="success">{notice}</p> : null}
      {error ? <p className="error">{error}</p> : null}
      {renderFeaturedProducts()}
    </section>
  );
}
