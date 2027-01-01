import React, {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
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

export interface CollabActionsValue {
  tabId: string;
  setPresencePatch: (patch: PresencePatch, options?: { immediate?: boolean }) => void;
  sendNudge: (req: Omit<CollabNudgeRequest, 'fromTabId'>) => Promise<{ deliveredCount: number }>;
  registerYieldEditHandler: (jobId: string, handler: YieldEditHandler) => () => void;
  invokeYieldEditForJob: (jobId: string | undefined, nudge: CollabNudgeEvent) => Promise<void>;
}

export interface CollabContextValue extends CollabActionsValue {
  me: OperatorIdentity | null;
  onlineUsers: ClientPresence[];
  hasSyncedPresence: boolean;
  connectionState: CollabConnectionState;
  latestJobUpdate: ReceivedJobUpdateEvent | null;
  lastNudge: ReceivedNudgeEvent | null;
}

interface CollabStoreState {
  tabId: string;
  me: OperatorIdentity | null;
  onlineUsers: ClientPresence[];
  hasSyncedPresence: boolean;
  connectionState: CollabConnectionState;
  latestJobUpdate: ReceivedJobUpdateEvent | null;
  lastNudge: ReceivedNudgeEvent | null;
}

interface CollabExternalStore {
  getSnapshot: () => CollabStoreState;
  subscribe: (listener: () => void) => () => void;
}

const CollabContext = createContext<CollabContextValue | null>(null);
const CollabActionsContext = createContext<CollabActionsValue | null>(null);
const CollabStoreContext = createContext<CollabExternalStore | null>(null);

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

  const storeStateRef = useRef<CollabStoreState>({
    tabId,
    me: null,
    onlineUsers: [],
    hasSyncedPresence: false,
    connectionState: 'connecting',
    latestJobUpdate: null,
    lastNudge: null,
  });
  const storeListenersRef = useRef<Set<() => void>>(new Set());

  const notifyStore = useCallback((partial: Partial<CollabStoreState>) => {
    storeStateRef.current = { ...storeStateRef.current, ...partial };
    storeListenersRef.current.forEach((fn) => fn());
  }, []);

  const externalStore = useMemo<CollabExternalStore>(
    () => ({
      getSnapshot: () => storeStateRef.current,
      subscribe: (listener) => {
        storeListenersRef.current.add(listener);
        return () => {
          storeListenersRef.current.delete(listener);
        };
      },
    }),
    []
  );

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
    const normalizedJobId = String(jobId || '');
    if (!normalizedJobId) return () => {};
    yieldHandlersRef.current.set(normalizedJobId, handler);
    return () => {
      if (yieldHandlersRef.current.get(normalizedJobId) === handler) {
        yieldHandlersRef.current.delete(normalizedJobId);
      }
    };
  }, []);

  const invokeYieldEditForJob = useCallback(
    async (jobId: string | undefined, nudge: CollabNudgeEvent) => {
      const normalizedJobId = jobId ? String(jobId) : '';
      if (normalizedJobId) {
        const handler = yieldHandlersRef.current.get(normalizedJobId);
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
          if (!storeStateRef.current.me) {
            notifyStore({ me: identity });
          }
        }
      })
      .catch(() => {});

    const unsubscribe = subscribeCollabStream(tabId, {
      onStateChange: (state) => {
        if (!active) return;
        setConnectionState(state);
        notifyStore({ connectionState: state });
        if (state === 'connected') {
          // Immediately re-assert current presence after (re)connect
          flushHeartbeat();
        }
      },
      onInit: (payload) => {
        if (!active) return;
        const partial: Partial<CollabStoreState> = {};
        if (payload.me) {
          setMe(payload.me);
          partial.me = payload.me;
        }
        if (Array.isArray(payload.onlineUsers)) {
          setOnlineUsers(payload.onlineUsers);
          setHasSyncedPresence(true);
          partial.onlineUsers = payload.onlineUsers;
          partial.hasSyncedPresence = true;
        }
        if (Object.keys(partial).length > 0) {
          notifyStore(partial);
        }
      },
      onPresence: (payload) => {
        if (!active) return;
        if (Array.isArray(payload.onlineUsers)) {
          setOnlineUsers(payload.onlineUsers);
          setHasSyncedPresence(true);
          notifyStore({ onlineUsers: payload.onlineUsers, hasSyncedPresence: true });
        }
      },
      onJobUpdated: (payload) => {
        if (!active) return;
        const evt: ReceivedJobUpdateEvent = { ...payload, receivedAtMs: Date.now() };
        setLatestJobUpdate(evt);
        notifyStore({ latestJobUpdate: evt });
      },
      onNudge: (payload) => {
        if (!active) return;
        // Ignore echoes sent by this exact tab
        if (payload.fromTabId && payload.fromTabId === tabId) return;
        const evt: ReceivedNudgeEvent = { ...payload, receivedAtMs: Date.now() };
        setLastNudge(evt);
        notifyStore({ lastNudge: evt });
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
  }, [tabId, flushHeartbeat, notifyStore]);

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

  const actionsValue = useMemo<CollabActionsValue>(
    () => ({
      tabId,
      setPresencePatch,
      sendNudge,
      registerYieldEditHandler,
      invokeYieldEditForJob,
    }),
    [tabId, setPresencePatch, sendNudge, registerYieldEditHandler, invokeYieldEditForJob]
  );

  const value = useMemo<CollabContextValue>(
    () => ({
      ...actionsValue,
      me,
      onlineUsers,
      hasSyncedPresence,
      connectionState,
      latestJobUpdate,
      lastNudge,
    }),
    [actionsValue, me, onlineUsers, hasSyncedPresence, connectionState, latestJobUpdate, lastNudge]
  );

  return (
    <CollabStoreContext.Provider value={externalStore}>
      <CollabActionsContext.Provider value={actionsValue}>
        <CollabContext.Provider value={value}>{children}</CollabContext.Provider>
      </CollabActionsContext.Provider>
    </CollabStoreContext.Provider>
  );
}

export function useCollab(): CollabContextValue {
  const ctx = useContext(CollabContext);
  if (!ctx) {
    throw new Error('useCollab must be used within a CollabProvider');
  }
  return ctx;
}

/**
 * Stable actions-only hook: consumers (like AppShell) NEVER re-render on SSE presence ticks.
 */
export function useCollabActions(): CollabActionsValue {
  const ctx = useContext(CollabActionsContext);
  if (!ctx) {
    throw new Error('useCollabActions must be used within a CollabProvider');
  }
  return ctx;
}

export interface JobCollabSnapshot {
  me: OperatorIdentity | null;
  hasSyncedPresence: boolean;
  sameJobPeers: ClientPresence[];
  latestJobUpdate: ReceivedJobUpdateEvent | null;
  lastNudge: ReceivedNudgeEvent | null;
}

function sameJobPeersEqual(a: ClientPresence[], b: ClientPresence[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    const x = a[i];
    const y = b[i];
    if (
      x.tabId !== y.tabId ||
      x.clientIp !== y.clientIp ||
      x.operatorName !== y.operatorName ||
      x.avatarTone !== y.avatarTone ||
      x.mode !== y.mode ||
      x.focusCol !== y.focusCol ||
      x.targetTable !== y.targetTable
    ) {
      return false;
    }
  }
  return true;
}

/**
 * Scoped selector hook for MappingEditorPage: only triggers re-render when peers on the SAME job,
 * job updates for THIS job, or TAKEOVER_GRANTED nudges for THIS job actually change.
 */
export function useJobCollabSnapshot(jobId?: string | number | null): JobCollabSnapshot {
  const store = useContext(CollabStoreContext);
  if (!store) {
    throw new Error('useJobCollabSnapshot must be used within a CollabProvider');
  }
  const normalizedJobId = jobId != null && String(jobId) !== '' ? String(jobId) : '';
  const cacheRef = useRef<JobCollabSnapshot | null>(null);

  const getSelected = useCallback((): JobCollabSnapshot => {
    const state = store.getSnapshot();
    const peers = normalizedJobId
      ? state.onlineUsers.filter(
          (u) => u.tabId !== state.tabId && String(u.jobId ?? '') === normalizedJobId
        )
      : [];
    const jobUpdate =
      normalizedJobId &&
      state.latestJobUpdate &&
      String(state.latestJobUpdate.jobId ?? '') === normalizedJobId
        ? state.latestJobUpdate
        : null;
    const relevantNudge =
      normalizedJobId &&
      state.lastNudge &&
      (!state.lastNudge.jobId || String(state.lastNudge.jobId) === normalizedJobId)
        ? state.lastNudge
        : null;

    const prev = cacheRef.current;
    if (
      prev &&
      prev.me === state.me &&
      prev.hasSyncedPresence === state.hasSyncedPresence &&
      prev.latestJobUpdate === jobUpdate &&
      prev.lastNudge === relevantNudge &&
      sameJobPeersEqual(prev.sameJobPeers, peers)
    ) {
      return prev;
    }
    const next: JobCollabSnapshot = {
      me: state.me,
      hasSyncedPresence: state.hasSyncedPresence,
      sameJobPeers: peers,
      latestJobUpdate: jobUpdate,
      lastNudge: relevantNudge,
    };
    cacheRef.current = next;
    return next;
  }, [store, normalizedJobId]);

  return useSyncExternalStore(store.subscribe, getSelected, getSelected);
}
