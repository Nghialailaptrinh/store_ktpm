import http from '@/lib/http/client';
import type { PagedNotifications } from '@/lib/types/models';

export async function listMyNotifications(page = 0, size = 10): Promise<PagedNotifications> {
  const qs = new URLSearchParams({ page: String(page), size: String(size) });
  return http.get<PagedNotifications>(`/api/users/me/notifications?${qs.toString()}`);
}

export async function getUnreadNotificationCount(): Promise<number> {
  const res = await http.get<{ unreadCount: number }>('/api/users/me/notifications/unread-count');
  return res.unreadCount;
}

export async function markNotificationRead(id: number): Promise<void> {
  return http.patch<void>(`/api/users/me/notifications/${id}/read`);
}

export async function markAllNotificationsRead(): Promise<number> {
  const res = await http.post<{ markedCount: number }>('/api/users/me/notifications/read-all', null);
  return res.markedCount;
}
