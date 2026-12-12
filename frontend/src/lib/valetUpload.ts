/**
 * Direct browser-to-Object-Storage PUT transfer using a short-lived Valet Key presigned URL.
 * Intentionally omits JWT Authorization headers because S3 SigV4 query-string authentication
 * forbids mixing Bearer Authorization headers on the same request.
 */
export async function uploadDirectWithValetKey(
  uploadUrl: string,
  requiredHeaders: Record<string, string>,
  payload: Blob
): Promise<void> {
  const headers = new Headers();
  for (const [key, value] of Object.entries(requiredHeaders ?? {})) {
    headers.set(key, value);
  }
  const response = await fetch(uploadUrl, {
    method: 'PUT',
    headers,
    body: payload,
  });
  if (!response.ok) {
    throw new Error(`Tải tệp trực tiếp lên Object Storage thất bại (HTTP ${response.status})`);
  }
}
