'use client';

import { useCallback, useEffect, useState } from 'react';
import { useRouter } from 'next/navigation';
import RequireAuth from '@/components/RequireAuth';
import { cancelMyOrder, listMyOrders, searchMyOrders } from '@/features/orders/api/orderApi';
import OrderCard from '@/features/orders/components/OrderCard';
import { ORDER_STATUS_LABEL } from '@/lib/order';
import type { Order, OrderStatus } from '@/lib/types/models';

const PAGE_SIZE = 10;

function OrdersInner() {
  const [orders, setOrders] = useState<Order[]>([]);
  const [filter, setFilter] = useState<OrderStatus | 'ALL'>('ALL');
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const router = useRouter();

  useEffect(() => {
    let active = true;
    setLoading(true);
    setError('');
    const request =
      filter === 'ALL'
        ? listMyOrders(page, PAGE_SIZE)
        : searchMyOrders({ status: filter, page, size: PAGE_SIZE });

    request
      .then((data) => {
        if (!active) return;
        setOrders(data.items);
        setTotalPages(data.totalPages);
      })
      .catch((e: Error) => {
        if (!active) return;
        setOrders([]);
        setTotalPages(0);
        setError(e.message || 'Không tải được danh sách đơn hàng.');
      })
      .finally(() => {
        if (active) setLoading(false);
      });

    return () => {
      active = false;
    };
  }, [filter, page]);

  const handleFilterStatus = useCallback((status: OrderStatus | 'ALL') => {
    setFilter(status);
    setPage(0);
  }, []);

  const handlePageChange = useCallback((nextPage: number) => {
    setPage(nextPage);
  }, []);

  const handleViewDetails = useCallback((id: number) => router.push(`/orders/${id}`), [router]);

  const handleCancel = useCallback(async (id: number) => {
    if (!window.confirm('Bạn có chắc muốn hủy đơn này?')) return;
    setError('');
    try {
      const updated = await cancelMyOrder(id);
      setOrders((prev) => prev.map((o) => (o.id === id ? updated : o)));
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Hủy đơn thất bại.');
    }
  }, []);

  function renderOrders() {
    if (loading) {
      return <p className="muted">Đang tải…</p>;
    }
    if (orders.length === 0) {
      return <p className="empty">Chưa có đơn hàng nào.</p>;
    }
    return (
      <>
        {orders.map((order) => (
          <OrderCard
            key={order.id}
            order={order}
            onViewDetails={() => handleViewDetails(order.id)}
            onCancel={() => handleCancel(order.id)}
          />
        ))}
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
      <h1>Đơn hàng của tôi</h1>

      <div className="row">
        <select
          className="input"
          value={filter}
          onChange={(e) => handleFilterStatus(e.target.value as OrderStatus | 'ALL')}
        >
          <option value="ALL">Tất cả trạng thái</option>
          {(Object.keys(ORDER_STATUS_LABEL) as OrderStatus[]).map((s) => (
            <option key={s} value={s}>
              {ORDER_STATUS_LABEL[s]}
            </option>
          ))}
        </select>
      </div>

      {error ? <p className="error">{error}</p> : null}
      {renderOrders()}
    </section>
  );
}

export default function OrdersPage() {
  return (
    <RequireAuth>
      <OrdersInner />
    </RequireAuth>
  );
}
