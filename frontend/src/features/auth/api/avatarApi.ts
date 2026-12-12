import http from '@/lib/http/client';
import type { UploadIntent, UserAvatar } from '@/lib/types/models';
import { uploadDirectWithValetKey } from '@/lib/valetUpload';

export async function getMyAvatar(): Promise<UserAvatar> {
  return http.get<UserAvatar>('/api/users/me/avatar');
}

export async function uploadMyAvatarWithValetKey(file: File): Promise<UserAvatar> {
  const intent = await http.post<UploadIntent>('/api/users/me/avatar/upload-intents', {
    fileName: file.name,
    contentType: file.type || 'image/png',
    sizeBytes: file.size,
  });
  await uploadDirectWithValetKey(intent.uploadUrl, intent.requiredHeaders, file);
  return http.post<UserAvatar>(
    `/api/users/me/avatar/${encodeURIComponent(intent.imageId)}/complete`,
    null
  );
}

export async function deleteMyAvatar(): Promise<void> {
  return http.delete('/api/users/me/avatar');
}
