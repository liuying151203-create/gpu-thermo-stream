export class ApiError extends Error {
  status: number;
  code: string;
  data: Record<string, unknown>;

  constructor(status: number, code: string, message: string, data: Record<string, unknown> = {}) {
    super(message);
    this.status = status;
    this.code = code;
    this.data = data;
  }
}

let csrfTokenCache: string | null = null;
let unauthorizedHandler: (() => void) | null = null;

function readCookie(name: string): string | null {
  if (typeof document === 'undefined') return null;
  const m = document.cookie.match(new RegExp(`(?:^|; )${name}=([^;]*)`));
  return m ? decodeURIComponent(m[1]) : null;
}

export function onUnauthorized(handler: (() => void) | null): () => void {
  unauthorizedHandler = handler;
  return () => {
    if (unauthorizedHandler === handler) {
      unauthorizedHandler = null;
    }
  };
}

export async function ensureCsrfToken(signal?: AbortSignal): Promise<string> {
  const fromCookie = readCookie('TS_CSRF');
  if (fromCookie) {
    csrfTokenCache = fromCookie;
    return fromCookie;
  }
  const res = await fetch('/api/v1/auth/csrf', { credentials: 'include', signal });
  if (!res.ok) {
    throw new ApiError(res.status, 'CSRF_FETCH_FAILED', `获取 CSRF 令牌失败 (${res.status})`);
  }
  const data = (await res.json()) as { token: string };
  csrfTokenCache = data.token;
  return data.token;
}

export function setCsrfToken(token: string | null) {
  csrfTokenCache = token;
}

export interface ApiRequestOptions {
  signal?: AbortSignal;
  headers?: HeadersInit;
}

export async function apiRequest<T>(path: string, options: RequestInit = {}): Promise<T> {
  const method = (options.method ?? 'GET').toUpperCase();
  const headers = new Headers(options.headers);

  if (options.body && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json');
  }
  if (!['GET', 'HEAD', 'OPTIONS'].includes(method)) {
    const isAuthBoundary = path.startsWith('/api/v1/auth/login') || path.startsWith('/api/v1/auth/logout');
    const token = isAuthBoundary
      ? readCookie('TS_CSRF') || (await ensureCsrfToken(options.signal ?? undefined))
      : readCookie('TS_CSRF') || csrfTokenCache || (await ensureCsrfToken(options.signal ?? undefined));
    headers.set('X-CSRF-TOKEN', token);
  }

  const res = await fetch(path, {
    ...options,
    method,
    headers,
    credentials: 'include',
  });

  if (res.status === 401) {
    csrfTokenCache = null;
    if (!path.startsWith('/api/v1/auth/login')) {
      unauthorizedHandler?.();
    }
  }

  if (res.status === 204) return undefined as T;

  const text = await res.text();
  let payload: Record<string, unknown> = {};
  if (text) {
    try {
      payload = JSON.parse(text);
    } catch {
      payload = { message: text };
    }
  }

  if (!res.ok) {
    throw new ApiError(
      res.status,
      String(payload.code ?? 'HTTP_ERROR'),
      String(payload.message ?? `请求失败 (${res.status})`),
      payload,
    );
  }

  return payload as T;
}

export const api = {
  get: <T>(path: string, opts?: ApiRequestOptions) =>
    apiRequest<T>(path, { signal: opts?.signal, headers: opts?.headers }),
  post: <T>(path: string, body?: unknown, opts?: ApiRequestOptions) =>
    apiRequest<T>(path, {
      method: 'POST',
      body: body !== undefined ? JSON.stringify(body) : undefined,
      signal: opts?.signal,
      headers: opts?.headers,
    }),
  put: <T>(path: string, body?: unknown, opts?: ApiRequestOptions) =>
    apiRequest<T>(path, {
      method: 'PUT',
      body: body !== undefined ? JSON.stringify(body) : undefined,
      signal: opts?.signal,
      headers: opts?.headers,
    }),
  patch: <T>(path: string, body?: unknown, opts?: ApiRequestOptions) =>
    apiRequest<T>(path, {
      method: 'PATCH',
      body: body !== undefined ? JSON.stringify(body) : undefined,
      signal: opts?.signal,
      headers: opts?.headers,
    }),
  del: <T>(path: string, opts?: ApiRequestOptions) =>
    apiRequest<T>(path, { method: 'DELETE', signal: opts?.signal, headers: opts?.headers }),
};

export function formatTime(ts: number | null | undefined): string {
  if (ts === null || ts === undefined) return '--';
  const d = new Date(ts);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

export function formatDateTime(ts: number | null | undefined): string {
  if (ts === null || ts === undefined) return '--';
  const d = new Date(ts);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

export function formatRelative(ts: number | null | undefined): string {
  if (ts === null || ts === undefined) return '暂无上报';
  const diff = Math.max(0, Math.floor((Date.now() - ts) / 1000));
  if (diff < 5) return '刚刚';
  if (diff < 60) return `${diff} 秒前`;
  if (diff < 3600) return `${Math.floor(diff / 60)} 分钟前`;
  if (diff < 86400) return `${Math.floor(diff / 3600)} 小时前`;
  return `${Math.floor(diff / 86400)} 天前`;
}

export function formatDuration(fromTs: number, toTs: number): string {
  const sec = Math.max(0, Math.floor((toTs - fromTs) / 1000));
  if (sec < 60) return `${sec} 秒`;
  if (sec < 3600) return `${Math.floor(sec / 60)} 分 ${sec % 60} 秒`;
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  return `${h} 小时 ${m} 分`;
}
