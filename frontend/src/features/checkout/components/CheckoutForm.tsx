'use client';

import { useState } from 'react';
import type { FormEvent } from 'react';
import { quoteShippingFee } from '@/features/orders/api/orderApi';
import { formatVND } from '@/lib/format';
import { ApiRequestError } from '@/lib/http/client';
import type { ShippingQuote } from '@/lib/types/models';

export interface CheckoutFormValue {
  recipientName: string;
  recipientPhone: string;
  shippingAddress: string;
}

export default function CheckoutForm({
  onSubmit,
  submitting,
  itemCount = 1,
}: {
  onSubmit: (data: CheckoutFormValue) => void;
  submitting?: boolean;
  itemCount?: number;
}) {
  const [recipientName, setRecipientName] = useState('');
  const [recipientPhone, setRecipientPhone] = useState('');
  const [shippingAddress, setShippingAddress] = useState('');
  const [error, setError] = useState('');

  const [quoting, setQuoting] = useState(false);
  const [quote, setQuote] = useState<ShippingQuote | null>(null);
  const [quoteWarning, setQuoteWarning] = useState<string | null>(null);

  function handleSubmit(e: FormEvent) {
    e.preventDefault();
    if (!recipientName.trim() || !recipientPhone.trim() || !shippingAddress.trim()) {
      setError('Vui lòng điền đầy đủ thông tin người nhận.');
      return;
    }
    setError('');
    onSubmit({ recipientName, recipientPhone, shippingAddress });
  }

  async function handleQuoteShipping() {
    if (!shippingAddress.trim()) {
      setQuoteWarning('Vui lòng nhập địa chỉ giao hàng trước khi tính phí vận chuyển.');
      return;
    }
    setQuoting(true);
    setQuote(null);
    setQuoteWarning(null);
    try {
      const res = await quoteShippingFee(shippingAddress.trim(), Math.max(1, itemCount));
      setQuote(res);
    } catch (e) {
      // Honest degraded fallback: NEVER display 0 VND when shipping provider is unavailable!
      const detail = e instanceof ApiRequestError ? e.message : 'Không kết nối được hãng vận chuyển.';
      setQuoteWarning(
        `Chưa xác định được phí vận chuyển (${detail}). Bạn vẫn có thể đặt đơn hàng COD bình thường.`
      );
    } finally {
      setQuoting(false);
    }
  }

  return (
    <form className="form" onSubmit={handleSubmit}>
      <label>
        Họ tên người nhận
        <input
          className="input"
          value={recipientName}
          onChange={(e) => setRecipientName(e.target.value)}
          placeholder="Nguyễn Văn A"
        />
      </label>
      <label>
        Số điện thoại
        <input
          className="input"
          value={recipientPhone}
          onChange={(e) => setRecipientPhone(e.target.value)}
          placeholder="0901234567"
        />
      </label>
      <label>
        Địa chỉ giao hàng
        <textarea
          className="input"
          value={shippingAddress}
          onChange={(e) => {
            setShippingAddress(e.target.value);
            setQuote(null);
          }}
          placeholder="Số nhà, đường, phường, quận, thành phố"
        />
      </label>

      <div style={{ display: 'flex', alignItems: 'center', gap: '0.6rem', flexWrap: 'wrap' }}>
        <button
          type="button"
          className="btn secondary"
          disabled={quoting || submitting}
          data-testid="quote-shipping-btn"
          onClick={() => void handleQuoteShipping()}
        >
          {quoting ? 'Đang hỏi hãng vận chuyển…' : 'Tính phí vận chuyển dự kiến'}
        </button>
        {quote && (
          <span data-testid="shipping-quote-result" style={{ fontSize: '0.88rem', fontWeight: 600 }}>
            Phí dự kiến: {formatVND(quote.feeVnd)} · Giao khoảng {quote.estimatedDays} ngày ({quote.quoteId})
          </span>
        )}
      </div>
      {quoteWarning && (
        <div
          role="status"
          data-testid="shipping-provider-warning"
          style={{
            background: '#fffbeb',
            border: '1px solid #f59e0b',
            color: '#92400e',
            padding: '0.55rem 0.75rem',
            borderRadius: '6px',
            fontSize: '0.84rem',
          }}
        >
          {quoteWarning}
        </div>
      )}

      {error ? <p className="error">{error}</p> : null}
      <button className="btn btn-primary" type="submit" disabled={submitting}>
        {submitting ? 'Đang đặt hàng…' : 'Xác nhận đặt hàng'}
      </button>
    </form>
  );
}
