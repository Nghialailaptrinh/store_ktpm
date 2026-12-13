'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import {
  getUnreadNotificationCount,
  listMyNotifications,
  markAllNotificationsRead,
  markNotificationRead,
} from '@/features/notifications/api/notificationApi';
import type { NotificationItem } from '@/lib/types/models';

export default function NotificationBellControl() {
  const unreadSeqRef = useRef(0);
  const pageSeqRef = useRef(0);
  const [unreadCount, setUnreadCount] = useState<number>(0);
  const [items, setItems] = useState<NotificationItem[]>([]);
  const [page, setPage] = useState<number>(0);
  const [totalPages, setTotalPages] = useState<number>(0);
  const [open, setOpen] = useState<boolean>(false);
  const [loading, setLoading] = useState<boolean>(false);

  const refreshUnread = useCallback(async () => {
    const seq = ++unreadSeqRef.current;
    try {
      const count = await getUnreadNotificationCount();
      if (seq === unreadSeqRef.current) {
        setUnreadCount(count);
      }
    } catch {
      // Ignore polling error if session expired
    }
  }, []);

  const loadPage = useCallback(async (targetPage: number) => {
    const seq = ++pageSeqRef.current;
    setLoading(true);
    try {
      const res = await listMyNotifications(targetPage, 8);
      if (seq !== pageSeqRef.current) return;
      setItems(res.items);
      setPage(res.page);
      setTotalPages(res.totalPages);
      setUnreadCount(res.unreadCount);
    } catch {
      // Ignore transient error
    } finally {
      if (seq === pageSeqRef.current) {
        setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    const initialTimer = setTimeout(() => {
      void refreshUnread();
    }, 50);
    const pollTimer = setInterval(() => {
      void refreshUnread();
    }, 8000);
    return () => {
      clearTimeout(initialTimer);
      clearInterval(pollTimer);
    };
  }, [refreshUnread]);

  const handleToggle = () => {
    const next = !open;
    setOpen(next);
    if (next) {
      void loadPage(0);
    }
  };

  const handleMarkOne = async (item: NotificationItem) => {
    if (item.read) return;
    await markNotificationRead(item.id);
    setItems((prev) =>
      prev.map((n) => (n.id === item.id ? { ...n, read: true } : n))
    );
    setUnreadCount((c) => Math.max(0, c - 1));
  };

  const handleMarkAll = async () => {
    await markAllNotificationsRead();
    setItems((prev) => prev.map((n) => ({ ...n, read: true })));
    setUnreadCount(0);
  };

  return (
    <span style={{ position: 'relative', display: 'inline-flex', alignItems: 'center' }}>
      <button
        type="button"
        data-testid="notification-bell-button"
        aria-label="Thông báo"
        onClick={handleToggle}
        style={{
          position: 'relative',
          background: 'transparent',
          border: '1px solid #cbd5e1',
          borderRadius: '8px',
          padding: '4px 10px',
          cursor: 'pointer',
          fontSize: '14px',
          display: 'inline-flex',
          alignItems: 'center',
          gap: '6px',
        }}
      >
        <span aria-hidden="true">🔔</span>
        {unreadCount > 0 && (
          <span
            data-testid="notification-unread-badge"
            style={{
              background: '#dc2626',
              color: '#fff',
              borderRadius: '999px',
              padding: '1px 6px',
              fontSize: '11px',
              fontWeight: 700,
            }}
          >
            {unreadCount}
          </span>
        )}
      </button>

      {open && (
        <div
          data-testid="notification-dropdown"
          style={{
            position: 'absolute',
            right: 0,
            top: '38px',
            width: '340px',
            maxHeight: '420px',
            overflowY: 'auto',
            background: '#fff',
            border: '1px solid #cbd5e1',
            borderRadius: '10px',
            padding: '12px',
            zIndex: 950,
            boxShadow: '0 8px 24px rgba(15, 23, 42, 0.16)',
          }}
        >
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '8px' }}>
            <strong style={{ fontSize: '14px' }}>Thông báo ({unreadCount} chưa đọc)</strong>
            {unreadCount > 0 && (
              <button
                type="button"
                data-testid="notification-mark-all-read"
                onClick={() => void handleMarkAll()}
                style={{ fontSize: '12px', color: '#2563eb', background: 'none', border: 'none', cursor: 'pointer' }}
              >
                Đọc tất cả
              </button>
            )}
          </div>

          {loading ? (
            <p style={{ fontSize: '13px', color: '#64748b' }}>Đang tải thông báo...</p>
          ) : items.length === 0 ? (
            <p style={{ fontSize: '13px', color: '#64748b', margin: '8px 0' }}>Chưa có thông báo nào.</p>
          ) : (
            <ul style={{ listStyle: 'none', margin: 0, padding: 0, display: 'flex', flexDirection: 'column', gap: '8px' }}>
              {items.map((item) => (
                <li
                  key={item.id}
                  data-testid="notification-item"
                  onClick={() => void handleMarkOne(item)}
                  style={{
                    padding: '8px',
                    borderRadius: '6px',
                    background: item.read ? '#f8fafc' : '#eff6ff',
                    border: item.read ? '1px solid #e2e8f0' : '1px solid #93c5fd',
                    cursor: item.read ? 'default' : 'pointer',
                  }}
                >
                  <div style={{ fontSize: '13px', fontWeight: item.read ? 500 : 700 }}>{item.title}</div>
                  <div style={{ fontSize: '12px', color: '#334155', marginTop: '3px' }}>{item.message}</div>
                </li>
              ))}
            </ul>
          )}

          {totalPages > 1 && (
            <div style={{ display: 'flex', justifyContent: 'space-between', marginTop: '10px', fontSize: '12px' }}>
              <button
                type="button"
                disabled={page === 0 || loading}
                onClick={() => void loadPage(page - 1)}
              >
                Trước
              </button>
              <span>Trang {page + 1} / {totalPages}</span>
              <button
                type="button"
                disabled={page >= totalPages - 1 || loading}
                onClick={() => void loadPage(page + 1)}
              >
                Sau
              </button>
            </div>
          )}
        </div>
      )}
    </span>
  );
}
