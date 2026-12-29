export interface WsEventMessage {
  type: string;
  subscriptionId?: string;
  eventId?: string;
  serverTime?: number;
  data?: unknown;
}

type WsListener = (msg: WsEventMessage) => void;

const BASE_BACKOFF_MS = 1000;
const MAX_BACKOFF_MS = 30000;
const AUTH_CLOSE_CODES = new Set([1008, 4001, 4401]);

export class StreamWsClient {
  private ws: WebSocket | null = null;
  private listeners = new Set<WsListener>();
  private stateListeners = new Set<(connected: boolean) => void>();
  private authErrorListeners = new Set<() => void>();
  private subs = new Map<string, { channel: string; deviceId?: string }>();
  private connected = false;
  private active = false;
  private attempt = 0;
  private reconnectTimer: number | null = null;

  start() {
    this.active = true;
    if (this.ws && (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)) {
      return;
    }
    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const url = `${proto}//${window.location.host}/ws/v1/stream`;
    const ws = new WebSocket(url);
    this.ws = ws;

    ws.onopen = () => {
      if (this.ws !== ws) return;
      this.attempt = 0;
      this.setConnected(true);
      for (const [subscriptionId, cfg] of this.subs.entries()) {
        this.send({ type: 'SUBSCRIBE', subscriptionId, ...cfg });
      }
    };

    ws.onmessage = (e) => {
      try {
        const msg = JSON.parse(e.data) as WsEventMessage;
        this.listeners.forEach((fn) => fn(msg));
      } catch {
        // ignore malformed frames
      }
    };

    ws.onclose = (ev) => {
      if (this.ws !== ws) return;
      this.setConnected(false);
      this.ws = null;
      if (AUTH_CLOSE_CODES.has(ev.code)) {
        this.active = false;
        this.attempt = 0;
        this.authErrorListeners.forEach((fn) => fn());
        return;
      }
      if (this.active) {
        const delay = this.computeNextDelayMs();
        this.attempt += 1;
        this.reconnectTimer = window.setTimeout(() => {
          this.reconnectTimer = null;
          if (this.active) this.start();
        }, delay);
      }
    };

    ws.onerror = () => {
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) {
        ws.close();
      }
    };
  }

  stop() {
    this.active = false;
    this.attempt = 0;
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.ws) {
      const current = this.ws;
      this.ws = null;
      current.onopen = null;
      current.onmessage = null;
      current.onerror = null;
      current.onclose = null;
      current.close();
    }
    this.setConnected(false);
  }

  subscribe(subscriptionId: string, channel: string, deviceId?: string) {
    this.subs.set(subscriptionId, { channel, deviceId });
    if (this.connected) {
      this.send({ type: 'SUBSCRIBE', subscriptionId, channel, deviceId });
    }
  }

  unsubscribe(subscriptionId: string) {
    this.subs.delete(subscriptionId);
    if (this.connected) {
      this.send({ type: 'UNSUBSCRIBE', subscriptionId });
    }
  }

  onMessage(fn: WsListener): () => void {
    this.listeners.add(fn);
    return () => this.listeners.delete(fn);
  }

  onConnectionChange(fn: (connected: boolean) => void): () => void {
    this.stateListeners.add(fn);
    fn(this.connected);
    return () => this.stateListeners.delete(fn);
  }

  onAuthError(fn: () => void): () => void {
    this.authErrorListeners.add(fn);
    return () => this.authErrorListeners.delete(fn);
  }

  computeNextDelayMs(attemptIndex = this.attempt): number {
    const exp = Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * Math.pow(2, attemptIndex));
    const jitter = Math.floor(Math.random() * Math.min(1000, exp * 0.25));
    return Math.min(MAX_BACKOFF_MS, exp + jitter);
  }

  private setConnected(val: boolean) {
    this.connected = val;
    this.stateListeners.forEach((fn) => fn(val));
  }

  private send(obj: unknown) {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify(obj));
    }
  }
}

export const streamWs = new StreamWsClient();
