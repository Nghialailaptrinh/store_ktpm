import { NextResponse } from 'next/server';

export function resolveInternalApiBaseUrl(): string {
  const raw =
    process.env.INTERNAL_API_BASE_URL ||
    process.env.NEXT_PUBLIC_API_BASE_URL ||
    'http://localhost:18080';
  return raw.replace(/\/+$/, '');
}

export async function fetchBackendJson<T>(
  path: string,
  authorization: string | null,
): Promise<{ ok: true; status: number; data: T } | { ok: false; status: number; errorBody: unknown }> {
  const headers: Record<string, string> = {
    Accept: 'application/json',
  };
  if (authorization) {
    headers.Authorization = authorization;
  }

  try {
    const res = await fetch(`${resolveInternalApiBaseUrl()}${path}`, {
      method: 'GET',
      headers,
      cache: 'no-store',
    });
    const text = await res.text();
    const parsed = text ? JSON.parse(text) : null;
    if (!res.ok) {
      return { ok: false, status: res.status, errorBody: parsed };
    }
    return { ok: true, status: res.status, data: parsed as T };
  } catch (err) {
    return {
      ok: false,
      status: 502,
      errorBody: {
        status: 502,
        code: 'BFF_UPSTREAM_UNAVAILABLE',
        message: err instanceof Error ? err.message : 'Backend API không phản hồi',
      },
    };
  }
}

export function forwardUpstreamError(status: number, errorBody: unknown): NextResponse {
  return NextResponse.json(
    errorBody ?? { status, code: 'BFF_ERROR', message: 'Lỗi từ dịch vụ backend' },
    { status },
  );
}
