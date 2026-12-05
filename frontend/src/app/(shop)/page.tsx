'use client';

import { useCallback, useEffect, useState } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useAuth } from '@/features/auth/context/auth';
import { listProducts } from '@/features/catalog/api/catalogApi';
import { addItemToCart } from '@/features/cart/api/cartApi';
import ProductGrid from '@/features/catalog/components/ProductGrid';
import type { Product } from '@/lib/types/models';

export default function HomePage() {
  const [featured, setFeatured] = useState<Product[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const { isAuthenticated } = useAuth();
  const router = useRouter();

  useEffect(() => {
    listProducts(0, 8)
      .then((page) => setFeatured(page.items))
      .catch((e: Error) => {
        setFeatured([]);
        setError(e.message || 'Không tải được danh sách sản phẩm.');
      })
      .finally(() => setLoading(false));
  }, []);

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
        setNotice('Đã thêm sản phẩm vào giỏ hàng.');
      } catch (e) {
        setError(e instanceof Error ? e.message : 'Không thể thêm vào giỏ hàng.');
      }
    },
    [isAuthenticated, router],
  );

  function renderBanners() {
    return (
      <div className="hero">
        <h1>Chào mừng đến Single Store</h1>
        <p>Sản phẩm chất lượng, giao nhanh tận nơi.</p>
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
