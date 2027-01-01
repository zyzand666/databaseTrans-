import { http, unwrap } from './client';
import type { MigMappingJob } from '../types/migrator';

export type CollabAvatarTone = 'indigo' | 'blue' | 'green' | 'amber' | 'purple' | 'slate';

export type CollabPresenceMode = 'VIEW' | 'EDIT' | 'READONLY_WATCH';

export type CollabNudgeType = 'TAKEOVER_REQUEST' | 'TAKEOVER_GRANTED' | 'PING';

export interface OperatorIdentity {
  ip: string;
  operatorName: string;
  knownOperator: boolean;
  avatarText: string;
  avatarTone: CollabAvatarTone | string;
}

export interface ClientPresence {
  tabId: string;
  clientIp: string;
  operatorName: string;
  knownOperator: boolean;
  avatarText: string;
  avatarTone: CollabAvatarTone | string;
  routePath?: string;
  pageLabel?: string;
  projectId?: string;
  projectName?: string;
  jobId?: string;
  jobCode?: string;
  targetTable?: string;
  focusCol?: string;
  mode?: CollabPresenceMode | string;
  lastSeenMs: number;
  connectedAtMs: number;
}

export interface CollabHeartbeatPayload {
  tabId: string;
  routePath?: string;
  pageLabel?: string;
  projectId?: string;
  projectName?: string;
  jobId?: string;
  jobCode?: string;
  targetTable?: string;
  focusCol?: string;
  mode?: CollabPresenceMode;
}

export interface CollabHeartbeatResult {
  onlineCount: number;
  serverTimeMs: number;
}

export interface CollabJobUpdatedEvent {
  jobId: string;
  projectId?: string;
  jobCode?: string;
  version: number;
  updatedByName: string;
  updatedByIp?: string;
  updatedAt?: string;
  changeNote?: string;
}

export interface CollabNudgeRequest {
  type: CollabNudgeType;
  fromTabId?: string;
  targetTabId?: string;
  targetIp?: string;
  projectId?: string;
  jobId?: string;
  jobCode?: string;
  targetTable?: string;
  routePath?: string;
  message?: string;
}

export interface CollabNudgeEvent {
  id: string;
  type: CollabNudgeType | string;
  fromIp?: string;
  fromName: string;
  fromTabId?: string;
  targetTabId?: string;
  targetIp?: string;
  projectId?: string;
  jobId?: string;
  jobCode?: string;
  targetTable?: string;
  routePath?: string;
  message?: string;
  sentAtMs: number;
}

export interface VersionConflictPayload {
  latestJob: MigMappingJob;
  latestVersion: number;
  expectedVersion: number;
  updatedByName: string;
  updatedByIp?: string;
  updatedAt?: string;
}

export interface CollabInitStreamPayload {
  me?: OperatorIdentity;
  onlineUsers?: ClientPresence[];
  serverTimeMs?: number;
}

export interface CollabPresenceStreamPayload {
  onlineUsers?: ClientPresence[];
  serverTimeMs?: number;
}

const COLLAB_TAB_ID_STORAGE_KEY = 'db_migrator_collab_tab_id_v1';

let fallbackTabId: string | null = null;

export function getOrCreateCollabTabId(): string {
  if (typeof window === 'undefined') {
    if (!fallbackTabId) {
      fallbackTabId = `tab_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 10)}`;
    }
    return fallbackTabId;
  }
  try {
    const existing = window.sessionStorage.getItem(COLLAB_TAB_ID_STORAGE_KEY);
    if (existing && existing.trim()) {
      return existing.trim();
    }
    const generated =
      typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
        ? `tab_${crypto.randomUUID().replace(/-/g, '').slice(0, 16)}`
        : `tab_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 10)}`;
    window.sessionStorage.setItem(COLLAB_TAB_ID_STORAGE_KEY, generated);
    return generated;
  } catch {
    if (!fallbackTabId) {
      fallbackTabId = `tab_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 10)}`;
    }
    return fallbackTabId;
  }
}

export function getCollabMe(): Promise<OperatorIdentity> {
  return unwrap<OperatorIdentity>(http.get('/collab/me'));
}

export function sendCollabHeartbeat(payload: CollabHeartbeatPayload): Promise<CollabHeartbeatResult> {
  return unwrap<CollabHeartbeatResult>(http.post('/collab/heartbeat', payload));
}

export function sendCollabLeave(tabId: string): void {
  if (!tabId || typeof window === 'undefined') return;
  const url = `/api/collab/leave?tabId=${encodeURIComponent(tabId)}`;
  const body = JSON.stringify({ tabId });
  try {
    if (typeof navigator !== 'undefined' && typeof navigator.sendBeacon === 'function') {
      const blob = new Blob([body], { type: 'text/plain;charset=UTF-8' });
      const sent = navigator.sendBeacon(url, blob);
      if (sent) return;
    }
  } catch {
    // fallback to keepalive fetch
  }
  try {
    void fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'text/plain;charset=UTF-8' },
      body,
      keepalive: true,
    }).catch(() => {});
  } catch {
    // ignore unload network errors
  }
}

export function sendCollabNudge(req: CollabNudgeRequest): Promise<{ deliveredCount: number }> {
  return unwrap<{ deliveredCount: number }>(http.post('/collab/nudge', req));
}

export interface CollabStreamHandlers {
  onInit?: (payload: CollabInitStreamPayload) => void;
  onPresence?: (payload: CollabPresenceStreamPayload) => void;
  onJobUpdated?: (payload: CollabJobUpdatedEvent) => void;
  onNudge?: (payload: CollabNudgeEvent) => void;
  onStateChange?: (state: 'connecting' | 'connected' | 'reconnecting' | 'offline') => void;
}

export function subscribeCollabStream(tabId: string, handlers: CollabStreamHandlers): () => void {
  if (typeof window === 'undefined' || typeof EventSource === 'undefined') {
    handlers.onStateChange?.('offline');
    return () => {};
  }

  let closed = false;
  let es: EventSource | null = null;
  let reconnectTimer: number | null = null;
  let attempt = 0;

  const clearTimer = () => {
    if (reconnectTimer !== null) {
      window.clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
  };

  const closeCurrent = () => {
    if (es) {
      es.close();
      es = null;
    }
  };

  const parseJson = <T,>(raw: string): T | null => {
    if (!raw) return null;
    try {
      return JSON.parse(raw) as T;
    } catch {
      return null;
    }
  };

  const connect = () => {
    if (closed) return;
    clearTimer();
    closeCurrent();
    handlers.onStateChange?.(attempt === 0 ? 'connecting' : 'reconnecting');

    const url = `/api/collab/stream?tabId=${encodeURIComponent(tabId)}`;
    const source = new EventSource(url);
    es = source;

    source.onopen = () => {
      if (closed) return;
      attempt = 0;
      handlers.onStateChange?.('connected');
    };

    source.addEventListener('init', (ev: Event) => {
      if (closed) return;
      attempt = 0;
      handlers.onStateChange?.('connected');
      const data = parseJson<CollabInitStreamPayload>((ev as MessageEvent).data);
      if (data) handlers.onInit?.(data);
    });

    source.addEventListener('presence', (ev: Event) => {
      if (closed) return;
      const data = parseJson<CollabPresenceStreamPayload>((ev as MessageEvent).data);
      if (data) handlers.onPresence?.(data);
    });

    source.addEventListener('job_updated', (ev: Event) => {
      if (closed) return;
      const data = parseJson<CollabJobUpdatedEvent>((ev as MessageEvent).data);
      if (data) handlers.onJobUpdated?.(data);
    });

    source.addEventListener('nudge', (ev: Event) => {
      if (closed) return;
      const data = parseJson<CollabNudgeEvent>((ev as MessageEvent).data);
      if (data) handlers.onNudge?.(data);
    });

    source.onerror = () => {
      if (closed) return;
      closeCurrent();
      attempt += 1;
      handlers.onStateChange?.('reconnecting');
      const baseDelay = Math.min(20000, Math.round(1500 * Math.pow(1.8, Math.min(attempt - 1, 5))));
      const jitter = Math.round(Math.random() * 600);
      reconnectTimer = window.setTimeout(connect, baseDelay + jitter);
    };
  };

  connect();

  return () => {
    closed = true;
    clearTimer();
    closeCurrent();
  };
}

export interface AvatarToneStyle {
  bg: string;
  soft: string;
  border: string;
  text: string;
  ring: string;
}

const AVATAR_TONE_MAP: Record<string, AvatarToneStyle> = {
  indigo: {
    bg: '#4f46e5',
    soft: '#eef2ff',
    border: '#c7d2fe',
    text: '#4338ca',
    ring: 'rgba(79, 70, 229, 0.28)',
  },
  blue: {
    bg: '#2563eb',
    soft: '#eff6ff',
    border: '#bfdbfe',
    text: '#1d4ed8',
    ring: 'rgba(37, 99, 235, 0.28)',
  },
  green: {
    bg: '#10b981',
    soft: '#ecfdf5',
    border: '#a7f3d0',
    text: '#047857',
    ring: 'rgba(16, 185, 129, 0.28)',
  },
  amber: {
    bg: '#f59e0b',
    soft: '#fffbeb',
    border: '#fde68a',
    text: '#b45309',
    ring: 'rgba(245, 158, 11, 0.28)',
  },
  purple: {
    bg: '#7c3aed',
    soft: '#f5f3ff',
    border: '#ddd6fe',
    text: '#6d28d9',
    ring: 'rgba(124, 58, 237, 0.28)',
  },
  slate: {
    bg: '#475569',
    soft: '#f1f5f9',
    border: '#cbd5e1',
    text: '#334155',
    ring: 'rgba(71, 85, 105, 0.24)',
  },
};

export function getCollabToneStyle(tone?: string): AvatarToneStyle {
  return AVATAR_TONE_MAP[(tone || '').toLowerCase()] || AVATAR_TONE_MAP.indigo;
}
