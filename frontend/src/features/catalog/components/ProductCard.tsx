/* eslint-disable @next/next/no-img-element */
'use client';

import Link from 'next/link';
import type { Product } from '@/lib/types/models';
import { formatVND } from '@/lib/format';

export default function ProductCard({
  product,
  onAddToCart,
}: {
  product: Product;
  onAddToCart?: (productId: number) => void;
}) {
  const available = product.status === 'ACTIVE' && product.stockQuantity > 0;
  return (
    <div className="card product-card">
      {product.primaryImageUrl ? (
        <Link href={`/products/${product.id}`}>
          <img
            src={product.primaryImageUrl}
            alt={product.name}
            data-testid="catalog-product-image"
            style={{
              width: '100%',
              height: '160px',
              objectFit: 'cover',
              borderRadius: '6px',
              marginBottom: '8px',
            }}
          />
        </Link>
      ) : null}
      <Link className="product-card-title" href={`/products/${product.id}`}>
        {product.name}
      </Link>
      <span className="product-card-sku">{product.sku}</span>
      <p className="product-card-desc">{product.description || 'Không có mô tả.'}</p>
      <div className="card-footer">
        <span className="price">{formatVND(product.price)}</span>
        <span className={`badge ${available ? 'badge-ok' : 'badge-off'}`}>
          {available ? `Còn ${product.stockQuantity}` : 'Hết hàng'}
        </span>
      </div>
      {onAddToCart ? (
        <button className="btn btn-primary" disabled={!available} onClick={() => onAddToCart(product.id)}>
          Thêm vào giỏ
        </button>
      ) : null}
    </div>
  );
}