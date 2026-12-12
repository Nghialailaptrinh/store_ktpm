/* eslint-disable @next/next/no-img-element */
'use client';

import { useEffect, useState } from 'react';
import { useParams, useRouter } from 'next/navigation';
import { useAuth } from '@/features/auth/context/auth';
import { getProductById, getProductImages } from '@/features/catalog/api/catalogApi';
import { addItemToCart } from '@/features/cart/api/cartApi';
import { formatVND } from '@/lib/format';
import type { Product, ProductImageItem } from '@/lib/types/models';

export default function ProductDetailPage() {
  const { id } = useParams();
  const router = useRouter();
  const { isAuthenticated } = useAuth();

  const [product, setProduct] = useState<Product | null>(null);
  const [images, setImages] = useState<ProductImageItem[]>([]);
  const [activeImageUrl, setActiveImageUrl] = useState<string | null>(null);
  const [quantity, setQuantity] = useState(1);
  const [adding, setAdding] = useState(false);
  const [error, setError] = useState('');
  const [success, setSuccess] = useState('');
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    if (typeof id !== 'string') return;
    let active = true;
    setLoading(true);
    setError('');
    const productId = Number(id);
    Promise.all([
      getProductById(productId),
      getProductImages(productId).catch(() => [] as ProductImageItem[]),
    ])
      .then(([data, gallery]) => {
        if (!active) return;
        setProduct(data);
        setImages(gallery);
        const primary = gallery.find((img) => img.primary)?.url ?? gallery[0]?.url ?? data.primaryImageUrl ?? null;
        setActiveImageUrl(primary);
        setQuantity(data.stockQuantity > 0 ? 1 : 0);
      })
      .catch((e: Error) => {
        if (active) setError(e.message || 'Không tải được thông tin sản phẩm.');
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
    };
  }, [id]);

  async function handleAddToCart() {
    if (!product) return;
    if (!isAuthenticated) {
      router.push(`/login?next=/products/${product.id}`);
      return;
    }

    const isActive = product.status === 'ACTIVE';
    if (!isActive || product.stockQuantity <= 0) {
      setError('Sản phẩm hiện không khả dụng hoặc đã hết hàng.');
      return;
    }

    if (!Number.isFinite(quantity) || quantity < 1 || quantity > product.stockQuantity) {
      setError(`Số lượng phải từ 1 đến ${product.stockQuantity}.`);
      return;
    }

    setAdding(true);
    setError('');
    setSuccess('');
    try {
      await addItemToCart(product.id, quantity);
      setSuccess(`Đã thêm ${quantity} sản phẩm vào giỏ hàng.`);
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Không thể thêm vào giỏ hàng.');
    } finally {
      setAdding(false);
    }
  }

  if (loading) return <p className="muted">Đang tải…</p>;
  if (!product) return <p className="error">{error || 'Không tìm thấy sản phẩm.'}</p>;

  const isActive = product.status === 'ACTIVE';
  const available = isActive && product.stockQuantity > 0;

  return (
    <section className="product-detail">
      {(activeImageUrl || images.length > 0) && (
        <div
          className="product-gallery"
          data-testid="product-image-gallery"
          style={{ marginBottom: '18px' }}
        >
          {activeImageUrl && (
            <img
              src={activeImageUrl}
              alt={product.name}
              data-testid="product-detail-main-image"
              style={{
                width: '100%',
                maxWidth: '420px',
                height: '280px',
                objectFit: 'cover',
                borderRadius: '10px',
                border: '1px solid #e2e8f0',
              }}
            />
          )}
          {images.length > 1 && (
            <div style={{ display: 'flex', gap: '8px', marginTop: '10px', flexWrap: 'wrap' }}>
              {images.map((img) => (
                <button
                  key={img.imageId}
                  type="button"
                  onClick={() => setActiveImageUrl(img.url)}
                  style={{
                    padding: '2px',
                    border: activeImageUrl === img.url ? '2px solid #2563eb' : '1px solid #cbd5e1',
                    borderRadius: '6px',
                    background: 'transparent',
                    cursor: 'pointer',
                  }}
                >
                  <img
                    src={img.url}
                    alt={product.name}
                    style={{ width: '56px', height: '56px', objectFit: 'cover', borderRadius: '4px' }}
                  />
                </button>
              ))}
            </div>
          )}
        </div>
      )}
      <div className="product-detail-info">
        <span className="muted">{product.sku}</span>
        <h1>{product.name}</h1>
        <p>{product.description || 'Không có mô tả.'}</p>
        <div className="price big">{formatVND(product.price)}</div>
        <span className={`badge ${available ? 'badge-ok' : 'badge-off'}`}>
          {!isActive
            ? 'Ngừng kinh doanh'
            : product.stockQuantity > 0
              ? `Còn ${product.stockQuantity} sản phẩm`
              : 'Hết hàng'}
        </span>
      </div>

      <div className="cart-total add-to-cart">
        <label>
          Số lượng
          <input
            className="input qty"
            type="number"
            min={1}
            max={available ? product.stockQuantity : 1}
            disabled={!available || adding}
            value={quantity}
            onChange={(e) => {
              const raw = Number(e.target.value);
              if (Number.isNaN(raw)) {
                setQuantity(1);
                return;
              }
              const clamped = Math.max(1, Math.min(raw, Math.max(1, product.stockQuantity)));
              setQuantity(clamped);
            }}
          />
        </label>
        <button
          className="btn btn-primary"
          disabled={!available || adding}
          onClick={handleAddToCart}
        >
          {adding ? 'Đang thêm…' : 'Thêm vào giỏ'}
        </button>
      </div>
      {success ? <p className="success">{success}</p> : null}
      {error ? <p className="error">{error}</p> : null}
    </section>
  );
}
