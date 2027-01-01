import React, {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import {
  getCollabMe,
  getOrCreateCollabTabId,
  sendCollabHeartbeat,
  sendCollabLeave,
  sendCollabNudge,
  subscribeCollabStream,
  type ClientPresence,
  type CollabHeartbeatPayload,
  type CollabJobUpdatedEvent,
  type CollabNudgeEvent,
  type CollabNudgeRequest,
  type OperatorIdentity,
} from '../api/collabApi';

export type CollabConnectionState = 'connecting' | 'connected' | 'reconnecting' | 'offline';

export type PresencePatch = Partial<Omit<CollabHeartbeatPayload, 'tabId'>>;

export interface ReceivedJobUpdateEvent extends CollabJobUpdatedEvent {
  receivedAtMs: number;
}

export interface ReceivedNudgeEvent extends CollabNudgeEvent {
  receivedAtMs: number;
}

export type YieldEditHandler = (nudge: CollabNudgeEvent) => Promise<void> | void;

export interface CollabContextValue {
  tabId: string;
  me: OperatorIdentity | null;
  onlineUsers: ClientPresence[];
  hasSyncedPresence: boolean;
  connectionState: CollabConnectionState;
  latestJobUpdate: ReceivedJobUpdateEvent | null;
  lastNudge: ReceivedNudgeEvent | null;
  setPresencePatch: (patch: PresencePatch, options?: { immediate?: boolean }) => void;
  sendNudge: (req: Omit<CollabNudgeRequest, 'fromTabId'>) => Promise<{ deliveredCount: number }>;
  registerYieldEditHandler: (jobId: string, handler: YieldEditHandler) => () => void;
  invokeYieldEditForJob: (jobId: string | undefined, nudge: CollabNudgeEvent) => Promise<void>;
}

const CollabContext = createContext<CollabContextValue | null>(null);

const FOREGROUND_HEARTBEAT_MS = 10000;
const BACKGROUND_HEARTBEAT_MS = 25000;
const PATCH_THROTTLE_MS = 350;

export function CollabProvider({ children }: { children: React.ReactNode }) {
  const tabId = useMemo(() => getOrCreateCollabTabId(), []);
  const [me, setMe] = useState<OperatorIdentity | null>(null);
  const [onlineUsers, setOnlineUsers] = useState<ClientPresence[]>([]);
  const [hasSyncedPresence, setHasSyncedPresence] = useState(false);
  const [connectionState, setConnectionState] = useState<CollabConnectionState>('connecting');
  const [latestJobUpdate, setLatestJobUpdate] = useState<ReceivedJobUpdateEvent | null>(null);
  const [lastNudge, setLastNudge] = useState<ReceivedNudgeEvent | null>(null);

  const presenceStateRef = useRef<Omit<CollabHeartbeatPayload, 'tabId'>>({
    routePath: typeof window !== 'undefined' ? window.location.pathname : '/',
    pageLabel: '迁移总览监控',
    mode: 'VIEW',
  });
  const patchTimerRef = useRef<number | null>(null);
  const heartbeatIntervalRef = useRef<number | null>(null);
  const leaveSentRef = useRef(false);
  const yieldHandlersRef = useRef<Map<string, YieldEditHandler>>(new Map());

  const flushHeartbeat = useCallback(() => {
    const payload: CollabHeartbeatPayload = {
      tabId,
      ...presenceStateRef.current,
    };
    void sendCollabHeartbeat(payload).catch(() => {
      // Heartbeat failures are non-fatal; SSE reconnect / next interval will recover
    });
  }, [tabId]);

  const setPresencePatch = useCallback(
    (patch: PresencePatch, options?: { immediate?: boolean }) => {
      const prev = presenceStateRef.current;
      const next: Omit<CollabHeartbeatPayload, 'tabId'> = { ...prev, ...patch };

      const changed =
        prev.routePath !== next.routePath ||
        prev.pageLabel !== next.pageLabel ||
        prev.projectId !== next.projectId ||
        prev.projectName !== next.projectName ||
        prev.jobId !== next.jobId ||
        prev.jobCode !== next.jobCode ||
        prev.targetTable !== next.targetTable ||
        prev.focusCol !== next.focusCol ||
        prev.mode !== next.mode;

      if (!changed) return;

      const structuralChange =
        prev.routePath !== next.routePath ||
        prev.jobId !== next.jobId ||
        prev.mode !== next.mode ||
        prev.targetTable !== next.targetTable;

      presenceStateRef.current = next;

      if (patchTimerRef.current !== null) {
        window.clearTimeout(patchTimerRef.current);
        patchTimerRef.current = null;
      }

      if (options?.immediate || structuralChange) {
        flushHeartbeat();
      } else {
        patchTimerRef.current = window.setTimeout(() => {
          patchTimerRef.current = null;
          flushHeartbeat();
        }, PATCH_THROTTLE_MS);
      }
    },
    [flushHeartbeat]
  );

  const sendNudge = useCallback(
    (req: Omit<CollabNudgeRequest, 'fromTabId'>) => {
      return sendCollabNudge({
        ...req,
        fromTabId: tabId,
      });
    },
    [tabId]
  );

  const registerYieldEditHandler = useCallback((jobId: string, handler: YieldEditHandler) => {
    if (!jobId) return () => {};
    yieldHandlersRef.current.set(jobId, handler);
    return () => {
      if (yieldHandlersRef.current.get(jobId) === handler) {
        yieldHandlersRef.current.delete(jobId);
      }
    };
  }, []);

  const invokeYieldEditForJob = useCallback(
    async (jobId: string | undefined, nudge: CollabNudgeEvent) => {
      if (jobId) {
        const handler = yieldHandlersRef.current.get(jobId);
        if (handler) {
          await handler(nudge);
          return;
        }
      }
      // Fallback if this tab is no longer editing that job: still grant takeover cleanly
      await sendNudge({
        type: 'TAKEOVER_GRANTED',
        targetTabId: nudge.fromTabId,
        targetIp: nudge.fromIp,
        projectId: nudge.projectId,
        jobId: nudge.jobId,
        jobCode: nudge.jobCode,
        targetTable: nudge.targetTable,
        message: '对方已让出编辑权',
      });
    },
    [sendNudge]
  );

  // Initial identity fetch + global SSE stream subscription
  useEffect(() => {
    let active = true;
    getCollabMe()
      .then((identity) => {
        if (active && identity) {
          setMe((prev) => prev || identity);
        }
      })
      .catch(() => {});

    const unsubscribe = subscribeCollabStream(tabId, {
      onStateChange: (state) => {
        if (!active) return;
        setConnectionState(state);
        if (state === 'connected') {
          // Immediately re-assert current presence after (re)connect
          flushHeartbeat();
        }
      },
      onInit: (payload) => {
        if (!active) return;
        if (payload.me) setMe(payload.me);
        if (Array.isArray(payload.onlineUsers)) {
          setOnlineUsers(payload.onlineUsers);
          setHasSyncedPresence(true);
        }
      },
      onPresence: (payload) => {
        if (!active) return;
        if (Array.isArray(payload.onlineUsers)) {
          setOnlineUsers(payload.onlineUsers);
          setHasSyncedPresence(true);
        }
      },
      onJobUpdated: (payload) => {
        if (!active) return;
        setLatestJobUpdate({ ...payload, receivedAtMs: Date.now() });
      },
      onNudge: (payload) => {
        if (!active) return;
        // Ignore echoes sent by this exact tab
        if (payload.fromTabId && payload.fromTabId === tabId) return;
        setLastNudge({ ...payload, receivedAtMs: Date.now() });
      },
    });

    // Send initial heartbeat right away so our session appears even before first interval
    flushHeartbeat();

    return () => {
      active = false;
      unsubscribe();
      if (patchTimerRef.current !== null) {
        window.clearTimeout(patchTimerRef.current);
        patchTimerRef.current = null;
      }
    };
  }, [tabId, flushHeartbeat]);

  // Adaptive visibility-based heartbeat (10s foreground / 25s background) + sendBeacon leave
  useEffect(() => {
    const startHeartbeatTimer = () => {
      if (heartbeatIntervalRef.current !== null) {
        window.clearInterval(heartbeatIntervalRef.current);
      }
      const intervalMs =
        typeof document !== 'undefined' && document.visibilityState === 'hidden'
          ? BACKGROUND_HEARTBEAT_MS
          : FOREGROUND_HEARTBEAT_MS;
      heartbeatIntervalRef.current = window.setInterval(flushHeartbeat, intervalMs);
    };

    startHeartbeatTimer();

    const handleVisibilityChange = () => {
      startHeartbeatTimer();
      if (document.visibilityState === 'visible') {
        flushHeartbeat();
      }
    };

    const handleLeave = () => {
      if (leaveSentRef.current) return;
      leaveSentRef.current = true;
      sendCollabLeave(tabId);
    };

    const handlePageShow = () => {
      if (leaveSentRef.current) {
        leaveSentRef.current = false;
        flushHeartbeat();
      }
    };

    document.addEventListener('visibilitychange', handleVisibilityChange);
    window.addEventListener('pagehide', handleLeave);
    window.addEventListener('beforeunload', handleLeave);
    window.addEventListener('pageshow', handlePageShow);

    return () => {
      if (heartbeatIntervalRef.current !== null) {
        window.clearInterval(heartbeatIntervalRef.current);
        heartbeatIntervalRef.current = null;
      }
      document.removeEventListener('visibilitychange', handleVisibilityChange);
      window.removeEventListener('pagehide', handleLeave);
      window.removeEventListener('beforeunload', handleLeave);
      window.removeEventListener('pageshow', handlePageShow);
    };
  }, [tabId, flushHeartbeat]);

  const value = useMemo<CollabContextValue>(
    () => ({
      tabId,
      me,
      onlineUsers,
      hasSyncedPresence,
      connectionState,
      latestJobUpdate,
      lastNudge,
      setPresencePatch,
      sendNudge,
      registerYieldEditHandler,
      invokeYieldEditForJob,
    }),
    [
      tabId,
      me,
      onlineUsers,
      hasSyncedPresence,
      connectionState,
      latestJobUpdate,
      lastNudge,
      setPresencePatch,
      sendNudge,
      registerYieldEditHandler,
      invokeYieldEditForJob,
    ]
  );

  return <CollabContext.Provider value={value}>{children}</CollabContext.Provider>;
}

export function useCollab(): CollabContextValue {
  const ctx = useContext(CollabContext);
  if (!ctx) {
    throw new Error('useCollab must be used within a CollabProvider');
  }
  return ctx;
}
