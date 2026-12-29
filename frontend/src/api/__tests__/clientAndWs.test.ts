import '@testing-library/jest-dom/vitest';
import React from 'react';
import { act, cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  ApiError,
  api,
  ensureCsrfToken,
  formatDateTime,
  formatRelative,
  formatTime,
  onUnauthorized,
  setCsrfToken,
} from '../client';
import { StreamWsClient } from '../ws';
import { AuthProvider, useAuth } from '../../context/AuthContext';

describe('API client CSRF, AbortSignal, and 401 handling', () => {
  beforeEach(() => {
    setCsrfToken(null);
    document.cookie = 'TS_CSRF=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
  });

  afterEach(() => {
    vi.restoreAllMocks();
    onUnauthorized(null);
  });

  it('ensureCsrfToken reads TS_CSRF cookie without calling fetch', async () => {
    document.cookie = 'TS_CSRF=cookie-csrf-123; path=/';
    const fetchSpy = vi.spyOn(globalThis, 'fetch');

    const token = await ensureCsrfToken();

    expect(token).toBe('cookie-csrf-123');
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it('attaches X-CSRF-TOKEN on /api/v1/auth/login and /api/v1/auth/logout via ensureCsrfToken', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/v1/auth/csrf') {
        return new Response(JSON.stringify({ token: 'fresh-csrf-token' }), { status: 200 });
      }
      return new Response(JSON.stringify({ ok: true }), { status: 200 });
    });

    await api.post('/api/v1/auth/login', { username: 'admin', password: 'secret' });
    await api.post('/api/v1/auth/logout');

    const loginCall = fetchSpy.mock.calls.find(([url]) => url === '/api/v1/auth/login');
    const logoutCall = fetchSpy.mock.calls.find(([url]) => url === '/api/v1/auth/logout');
    expect(loginCall).toBeDefined();
    expect(logoutCall).toBeDefined();

    const loginHeaders = new Headers(loginCall?.[1]?.headers);
    const logoutHeaders = new Headers(logoutCall?.[1]?.headers);
    expect(loginHeaders.get('X-CSRF-TOKEN')).toBe('fresh-csrf-token');
    expect(logoutHeaders.get('X-CSRF-TOKEN')).toBe('fresh-csrf-token');
  });

  it('forwards AbortSignal to fetch', async () => {
    const ctrl = new AbortController();
    const fetchSpy = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValue(new Response(JSON.stringify({ ok: true }), { status: 200 }));

    await api.get('/api/v1/dashboard/summary', { signal: ctrl.signal });

    expect(fetchSpy).toHaveBeenCalledWith(
      '/api/v1/dashboard/summary',
      expect.objectContaining({ signal: ctrl.signal, credentials: 'include' }),
    );
  });

  it('fires onUnauthorized on non-login 401 and suppresses it on /api/v1/auth/login 401', async () => {
    const unauthSpy = vi.fn();
    onUnauthorized(unauthSpy);
    document.cookie = 'TS_CSRF=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';

    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/v1/auth/csrf') {
        document.cookie = 'TS_CSRF=csrf-123; path=/';
        return new Response(JSON.stringify({ token: 'csrf-123' }), { status: 200 });
      }
      if (url === '/api/v1/auth/login') {
        return new Response(JSON.stringify({ code: 'UNAUTHORIZED', message: 'bad creds' }), { status: 401 });
      }
      if (url === '/api/v1/devices') {
        return new Response(JSON.stringify({ code: 'UNAUTHORIZED', message: 'expired' }), { status: 401 });
      }
      throw new Error(`Unexpected fetch URL: ${url}`);
    });

    await expect(api.post('/api/v1/auth/login', { username: 'u', password: 'p' })).rejects.toMatchObject({
      status: 401,
      code: 'UNAUTHORIZED',
    });
    const loginCall = fetchSpy.mock.calls.find(([url]) => url === '/api/v1/auth/login');
    expect(loginCall).toBeDefined();
    expect(new Headers(loginCall?.[1]?.headers).get('X-CSRF-TOKEN')).toBe('csrf-123');
    expect(unauthSpy).not.toHaveBeenCalled();

    await expect(api.get('/api/v1/devices')).rejects.toMatchObject({ status: 401, code: 'UNAUTHORIZED' });
    expect(unauthSpy).toHaveBeenCalledTimes(1);
  });

  it('AuthContext logout keeps authenticated user and exposes logoutError when server returns 500', async () => {
    document.cookie = 'TS_CSRF=csrf-logout; path=/';
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/v1/auth/me') {
        return new Response(
          JSON.stringify({ id: 'u1', username: 'admin', displayName: '管理员', role: 'ADMIN' }),
          { status: 200 },
        );
      }
      if (url === '/api/v1/auth/logout') {
        return new Response(JSON.stringify({ code: 'INTERNAL_ERROR', message: 'logout failed' }), { status: 500 });
      }
      return new Response(JSON.stringify({ ok: true }), { status: 200 });
    });

    const authRef: { current: ReturnType<typeof useAuth> | null } = { current: null };
    const Probe: React.FC = () => {
      authRef.current = useAuth();
      return null;
    };

    render(React.createElement(AuthProvider, null, React.createElement(Probe)));
    await waitFor(() => expect(authRef.current?.user?.username).toBe('admin'));

    await act(async () => {
      await expect(authRef.current!.logout()).rejects.toBeInstanceOf(ApiError);
    });

    expect(authRef.current?.user?.username).toBe('admin');
    expect(authRef.current?.logoutError).toBe('logout failed');
    cleanup();
  });

  it('honestly formats missing timestamps as -- / 暂无上报', () => {
    expect(formatTime(null)).toBe('--');
    expect(formatDateTime(undefined)).toBe('--');
    expect(formatRelative(null)).toBe('暂无上报');
  });
});

class MockWebSocket {
  static CONNECTING = 0;
  static OPEN = 1;
  static CLOSING = 2;
  static CLOSED = 3;
  static instances: MockWebSocket[] = [];

  url: string;
  readyState = MockWebSocket.CONNECTING;
  sent: string[] = [];
  onopen: ((ev: Event) => void) | null = null;
  onmessage: ((ev: MessageEvent) => void) | null = null;
  onclose: ((ev: CloseEvent) => void) | null = null;
  onerror: ((ev: Event) => void) | null = null;

  constructor(url: string) {
    this.url = url;
    MockWebSocket.instances.push(this);
  }

  send(data: string) {
    this.sent.push(data);
  }

  close() {
    this.readyState = MockWebSocket.CLOSED;
  }

  triggerOpen() {
    this.readyState = MockWebSocket.OPEN;
    this.onopen?.(new Event('open'));
  }

  triggerMessage(data: string) {
    this.onmessage?.(new MessageEvent('message', { data }));
  }

  triggerClose(code: number) {
    this.readyState = MockWebSocket.CLOSED;
    this.onclose?.({ code } as CloseEvent);
  }
}

describe('StreamWsClient lifecycle, auth close codes, and backoff', () => {
  const OriginalWebSocket = globalThis.WebSocket;

  beforeEach(() => {
    MockWebSocket.instances = [];
    vi.useFakeTimers();
    globalThis.WebSocket = MockWebSocket as unknown as typeof WebSocket;
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
    globalThis.WebSocket = OriginalWebSocket;
  });

  it('subscribes on open, dispatches parsed events, and ignores malformed JSON', () => {
    const client = new StreamWsClient();
    const msgs: unknown[] = [];
    const connStates: boolean[] = [];

    client.onMessage((m) => msgs.push(m));
    client.onConnectionChange((c) => connStates.push(c));
    client.subscribe('sub-1', 'ALARMS');
    client.start();

    const ws = MockWebSocket.instances[0];
    expect(ws.url).toMatch(/\/ws\/v1\/stream$/);
    ws.triggerOpen();

    expect(connStates).toEqual([false, true]);
    expect(ws.sent.map((s) => JSON.parse(s))).toEqual([
      { type: 'SUBSCRIBE', subscriptionId: 'sub-1', channel: 'ALARMS' },
    ]);

    ws.triggerMessage('{not-valid-json');
    ws.triggerMessage(JSON.stringify({ type: 'ALARM_CREATED', data: { id: 'a1' } }));
    expect(msgs).toEqual([{ type: 'ALARM_CREATED', data: { id: 'a1' } }]);

    client.unsubscribe('sub-1');
    expect(JSON.parse(ws.sent[1])).toEqual({ type: 'UNSUBSCRIBE', subscriptionId: 'sub-1' });
    client.stop();
  });

  it.each([1008, 4001, 4401])('stops reconnecting and triggers onAuthError on close code %i', (code) => {
    const client = new StreamWsClient();
    const authErr = vi.fn();
    client.onAuthError(authErr);

    client.start();
    const ws = MockWebSocket.instances[0];
    ws.triggerClose(code);

    expect(authErr).toHaveBeenCalledTimes(1);
    vi.advanceTimersByTime(60_000);
    expect(MockWebSocket.instances).toHaveLength(1);
  });

  it('reconnects with bounded exponential backoff on transient close', () => {
    const client = new StreamWsClient();
    expect(client.computeNextDelayMs(0)).toBeGreaterThanOrEqual(1000);
    expect(client.computeNextDelayMs(0)).toBeLessThanOrEqual(1250);
    expect(client.computeNextDelayMs(10)).toBeLessThanOrEqual(30_000);

    client.start();
    expect(MockWebSocket.instances).toHaveLength(1);
    MockWebSocket.instances[0].triggerClose(1006);

    vi.advanceTimersByTime(1500);
    expect(MockWebSocket.instances).toHaveLength(2);
    client.stop();
  });
});
