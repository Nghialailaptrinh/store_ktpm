'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import RequireAuth from '@/components/RequireAuth';
import { getCart } from '@/features/cart/api/cartApi';
import { checkoutCart } from '@/features/orders/api/orderApi';
import CheckoutForm from '@/features/checkout/components/CheckoutForm';
import type { CheckoutFormValue } from '@/features/checkout/components/CheckoutForm';
import { formatVND } from '@/lib/format';
import { ApiRequestError } from '@/lib/http/client';
import type { CartLine } from '@/lib/types/models';

import {
  createCheckoutKey,
  isAmbiguousNetworkError,
  resolveAttemptKey,
  serializeCheckoutPayload,
  type CheckoutAttemptState,
} from '@/lib/checkoutKey';

function CheckoutInner() {
  const [items, setItems] = useState<CartLine[]>([]);
  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState('');
  const submittingRef = useRef(false);
  const attemptRef = useRef<CheckoutAttemptState>({
    key: createCheckoutKey(),
    payloadSignature: null,
  });
  const router = useRouter();

  useEffect(() => {
    let active = true;
    getCart()
      .then((data) => {
        if (active) setItems(data);
      })
      .catch((e) => {
        if (active) setError(e instanceof Error ? e.message : 'Không tải được giỏ hàng.');
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
    };
  }, []);

  const handleSubmitOrder = useCallback(
    async (data: CheckoutFormValue) => {
      if (submittingRef.current || submitting) return;
      if (items.length === 0) {
        setError('Giỏ hàng trống.');
        return;
      }
      submittingRef.current = true;
      setSubmitting(true);
      setError('');

      const normalized = {
        recipientName: data.recipientName.trim(),
        recipientPhone: data.recipientPhone.trim(),
        shippingAddress: data.shippingAddress.trim(),
      };
      const signature = serializeCheckoutPayload(normalized);
      attemptRef.current = resolveAttemptKey(attemptRef.current, signature);

      try {
        const order = await checkoutCart(normalized, attemptRef.current.key);
        attemptRef.current = { key: createCheckoutKey(), payloadSignature: null };
        router.push(`/orders/${order.id}`);
      } catch (e) {
        if (e instanceof ApiRequestError) {
          if (isAmbiguousNetworkError(e, e.status)) {
            setError(
              'Kết nối bị gián đoạn hoặc quá thời gian chờ. Hệ thống chưa rõ đơn đã được tạo hay chưa — hãy bấm Đặt hàng lại (tự dùng lại cùng khóa chống trùng đơn) hoặc kiểm tra Lịch sử đơn hàng.',
            );
          } else if (e.status === 409) {
            if (e.code === 'IDEMPOTENCY_CONFLICT') {
              attemptRef.current = { key: createCheckoutKey(), payloadSignature: null };
            }
            setError(
              e.message ||
                'Sản phẩm trong giỏ không đủ tồn kho hoặc yêu cầu bị xung đột. Vui lòng kiểm tra lại giỏ hàng.',
            );
          } else {
            setError(e.message || 'Không thể đặt hàng.');
          }
        } else {
          setError(
            'Không nhận được phản hồi từ máy chủ (lỗi mạng hoặc timeout). Hãy bấm Đặt hàng lại (cùng khóa chống trùng đơn) hoặc kiểm tra Lịch sử đơn hàng.',
          );
        }
        submittingRef.current = false;
        setSubmitting(false);
      }
    },
    [items.length, router, submitting],
  );

  const total = items.reduce((sum, i) => sum + i.unitPrice * i.quantity, 0);

  if (loading) return <p className="muted">Đang tải…</p>;

  if (items.length === 0) {
    return (
      <section>
        <h1>Thanh toán</h1>
        {error ? <p className="error">{error}</p> : null}
        <p className="empty">
          Giỏ hàng của bạn đang trống. <Link href="/products">Tiếp tục mua sắm</Link>
        </p>
      </section>
    );
  }

  return (
    <section>
      <h1>Thanh toán</h1>
      {error ? <p className="error">{error}</p> : null}
      <div className="checkout-grid">
        <CheckoutForm onSubmit={handleSubmitOrder} submitting={submitting} itemCount={items.length} />
        <aside className="summary">
          <h3>Đơn hàng ({items.length})</h3>
          {items.map((it) => (
            <div className="line" key={it.productId}>
              <span>
                {it.name} × {it.quantity}
              </span>
              <span>{formatVND(it.unitPrice * it.quantity)}</span>
            </div>
          ))}
          <div className="summary-total">Tổng: {formatVND(total)}</div>
        </aside>
      </div>
    </section>
  );
}

export default function CheckoutPage() {
  return (
    <RequireAuth>
      <CheckoutInner />
    </RequireAuth>
  );
}
