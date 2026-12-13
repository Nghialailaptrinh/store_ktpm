'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import { useParams } from 'next/navigation';
import RequireAuth from '@/components/RequireAuth';
import {
  cancelMyOrder,
  createOrSyncMyOrderShipment,
  getMyOrderFulfillment,
  initiateMyOrderPayment,
  reconcileMyOrderPayment,
} from '@/features/orders/api/orderApi';
import { ORDER_STATUS_LABEL } from '@/lib/order';
import { formatDateTime, formatVND } from '@/lib/format';
import { ApiRequestError, getStoredToken } from '@/lib/http/client';
import type { CustomerOrderDetailBffResponse } from '@/lib/types/bff';
import type { Order, OrderFulfillmentView } from '@/lib/types/models';

const PAYMENT_STATUS_LABELS: Record<string, string> = {
  PENDING: 'Đang chờ xử lý',
  CONFIRMED: 'Đã xác nhận thanh toán',
  FAILED: 'Thanh toán thất bại / bị từ chối',
  UNKNOWN: 'Chưa xác định (timeout mạng — cần đối soát)',
  REFUNDED: 'Đã hoàn tiền',
};

const SHIPMENT_STATUS_LABELS: Record<string, string> = {
  PENDING: 'Chờ hãng vận chuyển lấy hàng',
  SHIPPING: 'Đang vận chuyển',
  DELIVERED: 'Đã giao thành công',
  RETURNED: 'Hoàn trả',
};

function OrderDetailInner() {
  const { id } = useParams();
  const [order, setOrder] = useState<Order | null>(null);
  const [fulfillment, setFulfillment] = useState<OrderFulfillmentView | null>(null);
  const [orderNotifications, setOrderNotifications] = useState<
    CustomerOrderDetailBffResponse['orderNotifications']
  >(null);
  const [bffWarnings, setBffWarnings] = useState<string[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [integrationBanner, setIntegrationBanner] = useState<string | null>(null);
  const [busyAction, setBusyAction] = useState<string | null>(null);
  const loadSeqRef = useRef(0);

  const loadOrderDetailViaBff = useCallback(async (numericId: number) => {
    const seq = ++loadSeqRef.current;
    const token = getStoredToken();
    const res = await fetch(`/bff/customer/order-detail?id=${numericId}`, {
      headers: token ? { Authorization: `Bearer ${token}` } : {},
      cache: 'no-store',
    });
    const body = await res.json();
    if (!res.ok) {
      throw new Error(body?.message || 'Không tải được đơn hàng.');
    }
    if (seq !== loadSeqRef.current) return;
    const aggregated = body as CustomerOrderDetailBffResponse;
    setOrder(aggregated.order);
    setFulfillment(aggregated.fulfillment);
    setOrderNotifications(aggregated.orderNotifications);
    setBffWarnings(aggregated.warnings ?? []);
  }, []);

  const loadFulfillment = useCallback(async (numericId: number) => {
    try {
      const f = await getMyOrderFulfillment(numericId);
      setFulfillment(f);
    } catch {
      // Fulfillment metadata is supplementary; order core view remains operational
    }
  }, []);

  useEffect(() => {
    if (typeof id !== 'string') return;
    let active = true;
    const numericId = Number(id);
    loadOrderDetailViaBff(numericId)
      .catch((e) => {
        if (active) setError(e instanceof Error ? e.message : 'Không tải được đơn hàng.');
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
    };
  }, [id, loadOrderDetailViaBff]);

  async function handleCancelOrder(orderId: number) {
    if (busyAction !== null) return;
    if (!window.confirm('Hủy đơn hàng này?')) return;
    setBusyAction('cancel');
    try {
      const updated = await cancelMyOrder(orderId);
      setOrder(updated);
      await loadFulfillment(orderId);
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Hủy đơn thất bại.');
    } finally {
      setBusyAction(null);
    }
  }

  async function handleTrialPay(orderId: number, token: string) {
    setIntegrationBanner(null);
    setBusyAction('pay');
    try {
      const rec = await initiateMyOrderPayment(orderId, token);
      await loadFulfillment(orderId);
      if (rec.status === 'UNKNOWN') {
        setIntegrationBanner(
          'Cổng thanh toán phản hồi quá thời gian chờ. Giao dịch được giữ ở trạng thái UNKNOWN để chống trừ tiền trùng — vui lòng bấm Đối soát trạng thái.'
        );
      } else if (rec.status === 'FAILED') {
        setIntegrationBanner(`Thanh toán không thành công: ${rec.failureReason ?? 'Bị từ chối'}`);
      }
    } catch (e) {
      setIntegrationBanner(
        e instanceof ApiRequestError
          ? e.message
          : 'Dịch vụ thanh toán trực tuyến tạm thời không khả dụng.'
      );
      await loadFulfillment(orderId);
    } finally {
      setBusyAction(null);
    }
  }

  async function handleReconcile(orderId: number) {
    setIntegrationBanner(null);
    setBusyAction('reconcile');
    try {
      await reconcileMyOrderPayment(orderId);
      await loadFulfillment(orderId);
    } catch (e) {
      setIntegrationBanner(
        e instanceof ApiRequestError ? e.message : 'Không thể đối soát với cổng thanh toán lúc này.'
      );
    } finally {
      setBusyAction(null);
    }
  }

  async function handleSyncShipment(orderId: number) {
    setIntegrationBanner(null);
    setBusyAction('shipment');
    try {
      await createOrSyncMyOrderShipment(orderId);
      await loadFulfillment(orderId);
    } catch (e) {
      setIntegrationBanner(
        e instanceof ApiRequestError
          ? e.message
          : 'Dịch vụ vận chuyển bên ngoài tạm thời không khả dụng.'
      );
      await loadFulfillment(orderId);
    } finally {
      setBusyAction(null);
    }
  }

  if (loading) return <p className="muted">Đang tải…</p>;
  if (error) return <p className="error">{error}</p>;
  if (!order) return <p className="error">Không tìm thấy đơn hàng.</p>;

  const payment = fulfillment?.payment ?? null;
  const shipment = fulfillment?.shipment ?? null;
  const anyProviderDegraded = Boolean(
    fulfillment?.shippingProviderDegraded || fulfillment?.paymentProviderDegraded
  );

  return (
    <section>
      <div className="row">
        <h1 style={{ marginBottom: 0 }}>Đơn hàng {order.orderCode}</h1>
        <span className="badge badge-status">{ORDER_STATUS_LABEL[order.status]}</span>
      </div>
      <p className="muted">{formatDateTime(order.createdAt)}</p>

      {anyProviderDegraded && (
        <div
          role="alert"
          data-testid="provider-degraded-banner"
          style={{
            background: '#fef3c7',
            border: '1px solid #f59e0b',
            color: '#92400e',
            padding: '0.65rem 0.9rem',
            borderRadius: '8px',
            marginBottom: '1rem',
            fontSize: '0.88rem',
          }}
        >
          Cảnh báo: Một số dịch vụ đối tác bên ngoài (
          {[
            fulfillment?.paymentProviderDegraded ? 'Cổng thanh toán' : null,
            fulfillment?.shippingProviderDegraded ? 'Hãng vận chuyển' : null,
          ]
            .filter(Boolean)
            .join(', ')}
          ) đang tạm ngắt mạch bảo vệ (Circuit Breaker). Đơn hàng của bạn vẫn an toàn.
        </div>
      )}

      {integrationBanner && (
        <div
          role="alert"
          data-testid="integration-status-banner"
          style={{
            background: '#fef2f2',
            border: '1px solid #ef4444',
            color: '#991b1b',
            padding: '0.65rem 0.9rem',
            borderRadius: '8px',
            marginBottom: '1rem',
            fontSize: '0.88rem',
          }}
        >
          {integrationBanner}
        </div>
      )}

      <div className="card">
        <h3>Thông tin giao hàng</h3>
        <p>
          {order.recipientName} · {order.recipientPhone}
        </p>
        <p>{order.shippingAddress}</p>
      </div>

      <div className="card">
        <h3>Sản phẩm</h3>
        {order.items.map((it) => (
          <div className="line" key={it.id}>
            <span>
              {it.productName} × {it.quantity}
            </span>
            <span>{formatVND(it.lineTotal)}</span>
          </div>
        ))}
        <div className="summary-total">Tổng: {formatVND(order.totalAmount)}</div>
      </div>

      <div className="card" data-testid="order-fulfillment-panel">
        <h3>Thanh toán trực tuyến thử nghiệm &amp; Vận chuyển</h3>
        <div style={{ display: 'grid', gap: '0.75rem' }}>
          <div>
            <strong>Thanh toán:</strong>{' '}
            <span data-testid="order-payment-status">
              {payment
                ? `${PAYMENT_STATUS_LABELS[payment.status] ?? payment.status} (${payment.status})`
                : 'Thanh toán khi nhận hàng (COD) / Chưa thanh toán trực tuyến'}
            </span>
            {payment?.providerTransactionId && (
              <span className="muted"> · Mã GD: {payment.providerTransactionId}</span>
            )}
            {payment?.failureReason && (
              <div style={{ color: '#b91c1c', fontSize: '0.84rem', marginTop: '0.2rem' }}>
                Chi tiết: {payment.failureReason}
              </div>
            )}
            {(payment?.status === 'UNKNOWN' || payment?.status === 'PENDING') && (
              <div
                data-testid="payment-unknown-guidance"
                style={{
                  background: '#eff6ff',
                  border: '1px solid #93c5fd',
                  color: '#1e3a8a',
                  padding: '0.5rem 0.75rem',
                  borderRadius: '6px',
                  fontSize: '0.83rem',
                  marginTop: '0.45rem',
                }}
              >
                Hướng dẫn đối soát: Kết quả giao dịch hiện chưa xác định chắc chắn. Hệ thống khóa tạo giao dịch thanh toán mới để tránh thu tiền hai lần — vui lòng bấm <strong>Đối soát trạng thái thanh toán</strong> bên dưới để truy vấn biên nhận gốc từ cổng thanh toán.
              </div>
            )}
          </div>

          {order.status !== 'CANCELLED' && (
            <div style={{ display: 'flex', gap: '0.5rem', flexWrap: 'wrap' }}>
              {(!payment || payment.status === 'FAILED') && (
                <>
                  <button
                    type="button"
                    className="btn btn-primary"
                    disabled={busyAction !== null}
                    data-testid="pay-online-btn"
                    onClick={() => void handleTrialPay(order.id, 'tok_ok')}
                  >
                    {busyAction === 'pay' ? 'Đang kết nối cổng TT…' : 'Thanh toán trực tuyến thử nghiệm'}
                  </button>
                  <button
                    type="button"
                    className="btn secondary"
                    disabled={busyAction !== null}
                    data-testid="pay-decline-btn"
                    onClick={() => void handleTrialPay(order.id, 'tok_decline')}
                  >
                    Mô phỏng thẻ bị từ chối
                  </button>
                </>
              )}
              {(payment?.status === 'UNKNOWN' || payment?.status === 'PENDING') && (
                <button
                  type="button"
                  className="btn secondary"
                  disabled={busyAction !== null}
                  data-testid="reconcile-payment-btn"
                  onClick={() => void handleReconcile(order.id)}
                >
                  {busyAction === 'reconcile' ? 'Đang đối soát…' : 'Đối soát trạng thái thanh toán'}
                </button>
              )}
            </div>
          )}

          <hr style={{ border: 'none', borderTop: '1px solid #e5e7eb', margin: '0.25rem 0' }} />

          <div>
            <strong>Vận đơn đối tác:</strong>{' '}
            <span data-testid="order-shipment-status">
              {shipment
                ? `${SHIPMENT_STATUS_LABELS[shipment.status] ?? shipment.status} (${shipment.status}) · Mã vận đơn: ${shipment.waybillCode} · Phí VC: ${formatVND(shipment.shippingFee)}`
                : 'Chưa khởi tạo vận đơn hãng vận chuyển'}
            </span>
          </div>

          {order.status !== 'CANCELLED' && (
            <div>
              <button
                type="button"
                className="btn secondary"
                disabled={busyAction !== null}
                data-testid="sync-shipment-btn"
                onClick={() => void handleSyncShipment(order.id)}
              >
                {busyAction === 'shipment'
                  ? 'Đang đồng bộ hãng vận chuyển…'
                  : shipment
                    ? 'Đồng bộ trạng thái vận đơn'
                    : 'Tạo vận đơn hãng vận chuyển'}
              </button>
            </div>
          )}
        </div>
      </div>

      {bffWarnings.length > 0 && (
        <div
          role="status"
          data-testid="bff-degraded-warnings"
          style={{
            background: '#fffbeb',
            border: '1px solid #fbbf24',
            color: '#92400e',
            padding: '0.55rem 0.85rem',
            borderRadius: '8px',
            marginBottom: '0.85rem',
            fontSize: '0.85rem',
          }}
        >
          {bffWarnings.join(' · ')}
        </div>
      )}

      {orderNotifications && orderNotifications.length > 0 && (
        <div className="card" data-testid="order-notification-timeline">
          <h3>Thông báo sự kiện đơn hàng</h3>
          <div style={{ display: 'grid', gap: '0.45rem', fontSize: '0.88rem' }}>
            {orderNotifications.map((item) => (
              <div key={item.id} style={{ display: 'flex', justifyContent: 'space-between', gap: '0.75rem' }}>
                <span>
                  <strong>{item.title}:</strong> {item.message}
                </span>
                <span className="muted" style={{ whiteSpace: 'nowrap' }}>
                  {formatDateTime(item.createdAt)}
                </span>
              </div>
            ))}
          </div>
        </div>
      )}

      {order.status === 'PENDING' ? (
        <button
          className="btn btn-danger"
          disabled={busyAction !== null}
          onClick={() => handleCancelOrder(order.id)}
        >
          {busyAction === 'cancel' ? 'Đang hủy đơn…' : 'Hủy đơn'}
        </button>
      ) : null}
    </section>
  );
}

export default function OrderDetailPage() {
  return (
    <RequireAuth>
      <OrderDetailInner />
    </RequireAuth>
  );
}
