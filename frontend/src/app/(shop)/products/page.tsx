'use client';

import { Suspense, useCallback, useEffect, useState } from 'react';
import { useRouter, useSearchParams } from 'next/navigation';
import { useAuth } from '@/features/auth/context/auth';
import { listProducts, searchProducts } from '@/features/catalog/api/catalogApi';
import { addItemToCart } from '@/features/cart/api/cartApi';
import ProductGrid from '@/features/catalog/components/ProductGrid';
import ProductsSearchBar from '@/features/catalog/components/ProductsSearchBar';
import type { Product } from '@/lib/types/models';

const PAGE_SIZE = 12;

function ProductsView() {
  const searchParams = useSearchParams();
  const router = useRouter();
  const { isAuthenticated } = useAuth();

  const [query, setQuery] = useState(searchParams.get('q') ?? '');
  const [results, setResults] = useState<Product[]>([]);
  const [totalPages, setTotalPages] = useState(0);
  const [page, setPage] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');

  useEffect(() => {
    let active = true;
    setLoading(true);
    setError('');
    const trimmed = query.trim();
    const request = trimmed
      ? searchProducts(trimmed, page, PAGE_SIZE)
      : listProducts(page, PAGE_SIZE);

    request
      .then((data) => {
        if (!active) return;
        setResults(data.items);
        setTotalPages(data.totalPages);
      })
      .catch((e: Error) => {
        if (!active) return;
        setResults([]);
        setTotalPages(0);
        setError(e.message || 'Không tải được danh sách sản phẩm.');
      })
      .finally(() => {
        if (active) setLoading(false);
      });

    return () => {
      active = false;
    };
  }, [query, page]);

  function handleSearch(keyword: string) {
    setQuery(keyword);
    setPage(0);
    setNotice('');
  }

  function handlePageChange(nextPage: number) {
    setPage(nextPage);
    setNotice('');
  }

  const handleAddToCart = useCallback(
    async (productId: number) => {
      if (!isAuthenticated) {
        router.push('/login?next=/products');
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

  function renderProducts() {
    if (loading) {
      return <p className="muted">Đang tải…</p>;
    }
    return (
      <>
        <ProductGrid products={results} onAddToCart={handleAddToCart} />
        {totalPages > 1 ? (
          <div className="pagination">
            <button
              className="btn btn-outline"
              disabled={page === 0}
              onClick={() => handlePageChange(page - 1)}
            >
              Trước
            </button>
            <span className="muted">
              Trang {page + 1}/{totalPages}
            </span>
            <button
              className="btn btn-outline"
              disabled={page >= totalPages - 1}
              onClick={() => handlePageChange(page + 1)}
            >
              Sau
            </button>
          </div>
        ) : null}
      </>
    );
  }

  return (
    <section>
      <h1>Sản phẩm</h1>
      <ProductsSearchBar defaultValue={query} onSearch={handleSearch} />
      {notice ? <p className="success">{notice}</p> : null}
      {error ? <p className="error">{error}</p> : null}
      {renderProducts()}
    </section>
  );
}

export default function ProductsPage() {
  return (
    <Suspense fallback={<p className="muted">Đang tải…</p>}>
      <ProductsView />
    </Suspense>
  );
}
