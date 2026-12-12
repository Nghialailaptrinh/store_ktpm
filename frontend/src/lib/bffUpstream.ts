import { NextRequest, NextResponse } from 'next/server';

const DEFAULT_TIMEOUT_MS = 5_000;
const SAFE_CORR_ID = /^[A-Za-z0-9._-]{1,64}$/;

export function resolveInternalApiBaseUrl(): string {
  const raw =
    process.env.INTERNAL_API_BASE_URL ||
    process.env.NEXT_PUBLIC_API_BASE_URL ||
    'http://localhost:18080';
  return raw.trim().replace(/\/+$/, '');
}

export function resolveCorrelationId(request: NextRequest): string {
  const incoming = request.headers.get('x-request-id');
  if (incoming && SAFE_CORR_ID.test(incoming)) {
    return incoming;
  }
  return crypto.randomUUID();
}

export type UpstreamResult<T> =
  | { ok: true; status: number; data: T }
  | {
      ok: false;
      status: number;
      code: string;
      message: string;
      isTimeout: boolean;
    };

export async function fetchBackendJson<T>(
  path: string,
  options: {
    authorization?: string | null;
    correlationId?: string;
    timeoutMs?: number;
  } = {},
): Promise<UpstreamResult<T>> {
  const timeoutMs = options.timeoutMs ?? Number(process.env.BFF_UPSTREAM_TIMEOUT_MS || DEFAULT_TIMEOUT_MS);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), Math.max(250, timeoutMs));

  const headers: Record<string, string> = {
    Accept: 'application/json',
  };
  if (options.authorization) {
    headers.Authorization = options.authorization;
  }
  if (options.correlationId) {
    headers['X-Request-Id'] = options.correlationId;
  }

  try {
    const res = await fetch(`${resolveInternalApiBaseUrl()}${path}`, {
      method: 'GET',
      headers,
      cache: 'no-store',
      signal: controller.signal,
    });

    const text = await res.text();
    let parsed: unknown = null;
    if (text) {
      try {
        parsed = JSON.parse(text);
      } catch {
        return {
          ok: false,
          status: res.ok ? 502 : res.status,
          code: 'BFF_INVALID_UPSTREAM_RESPONSE',
          message: 'Phản hồi từ dịch vụ nội bộ không đúng định dạng JSON.',
          isTimeout: false,
        };
      }
    }

    if (!res.ok) {
      const obj = typeof parsed === 'object' && parsed !== null ? (parsed as Record<string, unknown>) : null;
      const code = typeof obj?.code === 'string' ? obj.code : mapStatusToCode(res.status);
      const message =
        typeof obj?.message === 'string' && res.status < 500
          ? obj.message
          : defaultClientSafeMessage(res.status);
      return {
        ok: false,
        status: res.status,
        code,
        message,
        isTimeout: false,
      };
    }

    return { ok: true, status: res.status, data: parsed as T };
  } catch (err) {
    const aborted =
      controller.signal.aborted ||
      (err instanceof Error && (err.name === 'AbortError' || err.name === 'TimeoutError'));
    return {
      ok: false,
      status: aborted ? 504 : 502,
      code: aborted ? 'BFF_UPSTREAM_TIMEOUT' : 'BFF_UPSTREAM_UNAVAILABLE',
      message: aborted
        ? 'Yêu cầu tới dịch vụ backend vượt quá thời gian chờ.'
        : 'Dịch vụ backend tạm thời không khả dụng.',
      isTimeout: aborted,
    };
  } finally {
    clearTimeout(timer);
  }
}

function mapStatusToCode(status: number): string {
  switch (status) {
    case 401:
      return 'UNAUTHORIZED';
    case 403:
      return 'FORBIDDEN';
    case 404:
      return 'NOT_FOUND';
    case 409:
      return 'CONFLICT';
    case 429:
      return 'RATE_LIMITED';
    default:
      return 'BFF_UPSTREAM_ERROR';
  }
}

function defaultClientSafeMessage(status: number): string {
  switch (status) {
    case 401:
      return 'Phiên đăng nhập không hợp lệ hoặc đã hết hạn.';
    case 403:
      return 'Bạn không có quyền truy cập tài nguyên này.';
    case 429:
      return 'Quá nhiều yêu cầu. Vui lòng thử lại sau.';
    default:
      return 'Không thể xử lý yêu cầu từ dịch vụ nội bộ.';
  }
}

export function buildBffJsonResponse(body: unknown, status: number, correlationId: string): NextResponse {
  return NextResponse.json(body, {
    status,
    headers: {
      'Cache-Control': 'no-store, no-cache, must-revalidate, private',
      'X-Request-Id': correlationId,
    },
  });
}

export function forwardUpstreamFailure(
  failure: Extract<UpstreamResult<never>, { ok: false }>,
  path: string,
  correlationId: string,
): NextResponse {
  return buildBffJsonResponse(
    {
      timestamp: new Date().toISOString(),
      status: failure.status,
      code: failure.code,
      message: failure.message,
      path,
      fields: null,
    },
    failure.status,
    correlationId,
  );
}
