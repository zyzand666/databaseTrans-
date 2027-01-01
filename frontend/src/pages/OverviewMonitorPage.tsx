import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Button,
  Empty,
  Input,
  Result,
  Segmented,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  Activity,
  ArrowRight,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  ChevronsDownUp,
  ChevronsUpDown,
  FolderKanban,
  Layers,
  LayoutGrid,
  List,
  Monitor,
  RefreshCw,
  Search,
  Settings2,
  Wrench,
  X,
} from 'lucide-react';
import { api } from '../api/client';
import type { BatchProgressItem, OverviewModuleMeta, OverviewProgressPayload } from '../types/migrator';
import { StatusPill, type PillTone } from '../components/ui/GeistUI';
import { getModuleColorMeta } from '../components/modules/moduleColors';
import '../styles/overview-v5.css';

const UNGROUPED_KEY = 'UNGROUPED';
const VIEW_MODE_STORAGE_KEY = 'dbm.overview.viewMode';

type OverviewViewMode = 'grouped' | 'cards' | 'table';
type StatusBucket = 'CLEAN_DONE' | 'DONE_WITH_DIRTY' | 'RUNNING' | 'BLOCKED' | 'NOT_STARTED';
type StageKey = 'coverage' | 'review' | 'exec' | 'dirty' | 'verify';
type TileLens = 'status' | 'complexity' | 'risk';

const STATUS_META: Record<string, { label: string; tone: PillTone; pulse?: boolean }> = {
  RUNNING: { label: '执行中', tone: 'blue', pulse: true },
  PENDING: { label: '排队中', tone: 'blue', pulse: true },
  SUCCESS: { label: '已完成', tone: 'green' },
  PAUSED: { label: '已暂停', tone: 'amber' },
  PARTIAL_FAIL: { label: '部分失败', tone: 'red' },
  FAILED: { label: '执行失败', tone: 'red' },
  FUSED: { label: '异常熔断', tone: 'red' },
  CANCELLED: { label: '已取消', tone: 'neutral' },
  NOT_STARTED: { label: '未开始', tone: 'neutral' },
};

const BUCKET_LABELS: Record<StatusBucket, string> = {
  CLEAN_DONE: '洁净完成',
  DONE_WITH_DIRTY: '完成待修',
  RUNNING: '执行中',
  BLOCKED: '失败/阻塞',
  NOT_STARTED: '未开始',
};

function normalizeId(val?: string | number | null): string | null {
  if (val === undefined || val === null) return null;
  const str = String(val).trim();
  return str.length > 0 ? str : null;
}

function classifyBucket(item: BatchProgressItem): StatusBucket {
  const s = (item.status || '').trim().toUpperCase();
  if (!s || s === 'NOT_STARTED' || s === 'CANCELLED') return 'NOT_STARTED';
  if (s === 'RUNNING' || s === 'PENDING') return 'RUNNING';
  if (s === 'SUCCESS') return (item.pendingDirtyRows ?? 0) > 0 ? 'DONE_WITH_DIRTY' : 'CLEAN_DONE';
  return 'BLOCKED';
}

function getEffectiveTaskCounts(item: BatchProgressItem): { total: number; done: number } {
  const enabled = Math.max(0, item.enabledJobs ?? 0);
  const runTotal = Math.max(0, item.runTotalJobs ?? 0);
  const total = enabled > 0 ? enabled : runTotal || Math.max(0, item.totalJobs ?? 0);
  const s = (item.status || '').trim().toUpperCase();
  if (s === 'SUCCESS') {
    const effectiveDone =
      runTotal > 0 && enabled > 0 && runTotal < enabled ? Math.min(total, runTotal) : total;
    return { total, done: effectiveDone };
  }
  if (!s || s === 'NOT_STARTED' || s === 'CANCELLED') {
    return { total, done: 0 };
  }
  const done = Math.min(total, Math.max(0, item.runFinishedJobs ?? 0));
  return { total, done };
}

function computeTaskWeightedSegments(items: BatchProgressItem[]) {
  const counts = items.map((it) => ({ it, ...getEffectiveTaskCounts(it) }));
  const totalJobs = counts.reduce((acc, c) => acc + c.total, 0);
  const doneJobs = counts.reduce((acc, c) => acc + c.done, 0);
  const hasAnyJobs = totalJobs > 0;

  let tClean = 0;
  let tDirtyDone = 0;
  let tRunDone = 0;
  let tRunRem = 0;
  let tBlocked = 0;
  let tNotStarted = 0;

  for (const { it, total, done } of counts) {
    const bk = classifyBucket(it);
    const weight = hasAnyJobs ? total : 1;
    if (weight <= 0) continue;

    if (bk === 'CLEAN_DONE') {
      const doneW = hasAnyJobs ? Math.min(weight, done) : weight;
      tClean += doneW;
      tNotStarted += Math.max(0, weight - doneW);
    } else if (bk === 'DONE_WITH_DIRTY') {
      const doneW = hasAnyJobs ? Math.min(weight, done) : weight;
      tDirtyDone += doneW;
      tNotStarted += Math.max(0, weight - doneW);
    } else if (bk === 'RUNNING') {
      const doneW = hasAnyJobs ? Math.min(weight, done) : 0;
      tRunDone += doneW;
      tRunRem += Math.max(0, weight - doneW);
    } else if (bk === 'BLOCKED') {
      const doneW = hasAnyJobs ? Math.min(weight, done) : 0;
      if (doneW > 0) {
        if ((it.pendingDirtyRows ?? 0) > 0) tDirtyDone += doneW;
        else tClean += doneW;
      }
      tBlocked += Math.max(0, weight - doneW);
    } else {
      tNotStarted += weight;
    }
  }

  const denom = Math.max(1, tClean + tDirtyDone + tRunDone + tRunRem + tBlocked + tNotStarted);
  const pct =
    totalJobs > 0
      ? doneJobs >= totalJobs
        ? 100
        : Math.min(99, Math.round((doneJobs * 100) / totalJobs))
      : items.length > 0 && items.every((i) => (i.status || '').trim().toUpperCase() === 'SUCCESS')
        ? 100
        : 0;

  return {
    totalJobs,
    doneJobs,
    pct,
    pClean: (tClean / denom) * 100,
    pDirtyDone: (tDirtyDone / denom) * 100,
    pRunDone: (tRunDone / denom) * 100,
    pRunRem: (tRunRem / denom) * 100,
    pBlocked: (tBlocked / denom) * 100,
  };
}

function isBatchConfigured(item: BatchProgressItem): boolean {
  return (item.enabledJobs ?? 0) > 0 && (item.mappedSourceTables ?? 0) > 0;
}

function matchesStageFilter(item: BatchProgressItem, stage: StageKey | null): boolean {
  if (!stage) return true;
  if (stage === 'coverage') return !isBatchConfigured(item);
  if (stage === 'review') return (item.pendingReviewFields ?? 0) > 0;
  if (stage === 'exec') return (item.status || '').trim().toUpperCase() !== 'SUCCESS';
  if (stage === 'dirty') return (item.pendingDirtyRows ?? 0) > 0;
  if (stage === 'verify') return (item.verifyStatus || 'UNVERIFIED').trim().toUpperCase() !== 'PASSED';
  return true;
}

function matchesKeyword(
  item: BatchProgressItem,
  rawKeyword: string,
  moduleMetaById: Map<string, OverviewModuleMeta>
): boolean {
  const kw = rawKeyword.trim().toLowerCase();
  if (!kw) return true;
  const modId = normalizeId(item.moduleId);
  const mod = modId ? moduleMetaById.get(modId) : null;
  return (
    (item.projectName || '').toLowerCase().includes(kw) ||
    (item.projectCode || '').toLowerCase().includes(kw) ||
    (item.sourceSchema || '').toLowerCase().includes(kw) ||
    (item.targetSchema || '').toLowerCase().includes(kw) ||
    (item.moduleName || mod?.name || '').toLowerCase().includes(kw) ||
    (item.moduleOwner || mod?.owner || '').toLowerCase().includes(kw) ||
    (item.patterns || []).join(' ').toLowerCase().includes(kw)
  );
}

function compareBatchOrder(a: BatchProgressItem, b: BatchProgressItem): number {
  const ao = a.sortOrder ?? 0;
  const bo = b.sortOrder ?? 0;
  if (ao !== bo) return ao - bo;
  return String(a.projectCode || '').localeCompare(String(b.projectCode || ''));
}

function handleActivateKey(callback: () => void, selfOnly = false) {
  return (e: React.KeyboardEvent<HTMLElement>) => {
    if (selfOnly && e.target !== e.currentTarget) return;
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      callback();
    }
  };
}

function renderBatchStatus(item: BatchProgressItem) {
  const s = (item.status || '').trim().toUpperCase();
  const dirty = item.pendingDirtyRows ?? 0;
  if (s === 'SUCCESS' && dirty > 0) {
    return (
      <StatusPill tone="amber" dot>
        已完成 · <span className="mono">{dirty}</span>脏行
      </StatusPill>
    );
  }
  const cfg = STATUS_META[s] || { tone: 'neutral' as PillTone, label: item.status || '未开始' };
  return (
    <StatusPill tone={cfg.tone} dot pulse={cfg.pulse}>
      {cfg.label}
      {(s === 'RUNNING' || s === 'PENDING') && dirty > 0 ? (
        <>
          {' · '}
          <span className="mono">{dirty}</span>脏
        </>
      ) : null}
    </StatusPill>
  );
}

function parseTsMs(ts?: string): number | null {
  if (!ts) return null;
  const normalized = ts.includes('T') ? ts : ts.replace(' ', 'T');
  const ms = Date.parse(normalized);
  return Number.isNaN(ms) ? null : ms;
}

function formatDuration(startTime?: string, endTime?: string, running = false, nowMs?: number): string {
  const s = parseTsMs(startTime);
  if (s === null) return '-';
  if (!endTime && !running) return '-';
  const e = endTime ? parseTsMs(endTime) : (nowMs ?? Date.now());
  if (e === null) return '-';
  const sec = Math.max(0, Math.floor((e - s) / 1000));
  if (sec < 60) return `${sec}s`;
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const r = sec % 60;
  if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m`;
  return `${m}m ${String(r).padStart(2, '0')}s`;
}

function formatRows(n?: number): string {
  return (n ?? 0).toLocaleString('zh-CN');
}

function formatCompactShortCode(code?: string): string {
  const raw = (code || '').trim();
  if (!raw) return 'BATCH';
  if (raw.length <= 10) return raw;
  const parts = raw.split(/[_-]+/).filter(Boolean);
  if (parts.length >= 2) {
    const tail = parts.slice(-2).join('_');
    if (tail.length >= 3 && tail.length <= 10) return tail;
    const last = parts[parts.length - 1];
    if (last.length >= 3 && last.length <= 10) return last;
  }
  return `${raw.slice(0, 9)}…`;
}

function readInitialViewMode(): OverviewViewMode {
  try {
    const saved = window.localStorage.getItem(VIEW_MODE_STORAGE_KEY);
    if (saved === 'table' || saved === 'cards' || saved === 'grouped') {
      return saved;
    }
  } catch {
    // ignore storage errors
  }
  return 'grouped';
}

// Shared 1-second clock so all running batch rows share ONE single setInterval
const overviewClockListeners = new Set<() => void>();
let overviewClockTimer: number | null = null;
let overviewSharedNow = Date.now();

function subscribeOverviewClock(cb: () => void): () => void {
  overviewClockListeners.add(cb);
  if (overviewClockTimer === null) {
    overviewSharedNow = Date.now();
    overviewClockTimer = window.setInterval(() => {
      if (!document.hidden) {
        overviewSharedNow = Date.now();
        overviewClockListeners.forEach((fn) => fn());
      }
    }, 1000);
  }
  return () => {
    overviewClockListeners.delete(cb);
    if (overviewClockListeners.size === 0 && overviewClockTimer !== null) {
      window.clearInterval(overviewClockTimer);
      overviewClockTimer = null;
    }
  };
}

const LiveElapsed = React.memo(function LiveElapsed({
  startTime,
  endTime,
  running,
  clockOffsetMs = 0,
}: {
  startTime?: string;
  endTime?: string;
  running: boolean;
  clockOffsetMs?: number;
}) {
  const [nowMs, setNowMs] = useState<number>(() => overviewSharedNow);
  useEffect(() => {
    if (!running) return;
    setNowMs(Date.now());
    return subscribeOverviewClock(() => setNowMs(overviewSharedNow));
  }, [running]);
  const adjustedNow = running ? nowMs + clockOffsetMs : undefined;
  return <span className="mono">{formatDuration(startTime, endTime, running, adjustedNow)}</span>;
});

function RatioPill({ read, write, compact = false }: { read?: number; write?: number; compact?: boolean }) {
  const rVal = read ?? 0;
  const wVal = write ?? 0;
  if (rVal <= 0 || wVal <= 0) return null;
  const ratio = wVal / rVal;
  if (ratio >= 1.05) {
    return (
      <Tooltip title="包含 1:N 纵拆 / M:N 列转多行，单条源记录按业务规则合法拆分为多条目标记录，并非重复写入。">
        <span className="ov5-ratio-pill is-expand mono">
          ×{ratio.toFixed(2)}
          {compact ? '' : ' 拆表扩展'}
        </span>
      </Tooltip>
    );
  }
  if (ratio <= 0.92) {
    return (
      <Tooltip title="包含 N:1 合表、聚合汇总或过滤清洗归并，目标落盘行数少于源端读取行数。">
        <span className="ov5-ratio-pill is-merge mono">
          ×{ratio.toFixed(2)}
          {compact ? '' : ' 合表归并'}
        </span>
      </Tooltip>
    );
  }
  return null;
}

interface DomainBucket {
  key: string;
  mod: OverviewModuleMeta | null;
  name: string;
  owner: string;
  accentColor: string;
  isUngrouped: boolean;
  items: BatchProgressItem[];
  totalJobs: number;
  doneJobs: number;
  pct: number;
  readRows: number;
  writeRows: number;
  pendingDirty: number;
  pendingReviews: number;
  blockedCount: number;
  srcTables: number;
  tgtTables: number;
  patterns: string[];
  segClean: number;
  segDirtyDone: number;
  segRunDone: number;
  segRunRem: number;
  segBlocked: number;
}

function getTileToneClass(item: BatchProgressItem, lens: TileLens): string {
  const bk = classifyBucket(item);
  if (lens === 'status') {
    if (bk === 'CLEAN_DONE') return 'tone-clean';
    if (bk === 'DONE_WITH_DIRTY') return 'tone-dirty';
    if (bk === 'RUNNING') return 'tone-running';
    if (bk === 'BLOCKED') return 'tone-blocked';
    return 'tone-idle';
  }
  if (lens === 'complexity') {
    const lv = (item.complexityLevel || 'LOW').toUpperCase();
    if (lv === 'HIGH') return 'tone-violet';
    if (lv === 'MEDIUM') return 'tone-medium';
    return 'tone-idle';
  }
  // risk lens
  if (bk === 'BLOCKED') return 'tone-blocked';
  const vStatus = (item.verifyStatus || '').trim().toUpperCase();
  if ((item.pendingDirtyRows ?? 0) > 0 || (item.pendingReviewFields ?? 0) > 0 || vStatus === 'DIFF') {
    return 'tone-dirty';
  }
  return 'tone-safe';
}

export default function OverviewMonitorPage() {
  const navigate = useNavigate();
  const [data, setData] = useState<OverviewProgressPayload | null>(null);
  const [loading, setLoading] = useState<boolean>(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [refreshing, setRefreshing] = useState<boolean>(false);
  const [autoRefresh, setAutoRefresh] = useState<boolean>(true);
  const [lastRefreshedAt, setLastRefreshedAt] = useState<string>('');
  const [serverClockOffsetMs, setServerClockOffsetMs] = useState<number>(0);
  const [presentationMode, setPresentationMode] = useState<boolean>(false);

  // Interactive Cross-Filtering State
  const [stageFilter, setStageFilter] = useState<StageKey | null>(null);
  const [moduleFilter, setModuleFilter] = useState<string>('ALL');
  const [batchFocusId, setBatchFocusId] = useState<string | null>(null);
  const [bucketFilter, setBucketFilter] = useState<'ALL' | StatusBucket>('ALL');
  const [tileLens, setTileLens] = useState<TileLens>('status');
  const [keyword, setKeyword] = useState<string>('');
  const [viewMode, setViewMode] = useState<OverviewViewMode>(readInitialViewMode);
  const [collapsedGroups, setCollapsedGroups] = useState<Set<string>>(() => new Set());

  const inFlightRef = useRef(false);
  const pendingForceRefreshRef = useRef(false);
  const mountedRef = useRef(true);
  const abortControllerRef = useRef<AbortController | null>(null);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      abortControllerRef.current?.abort();
    };
  }, []);

  const fetchOverview = useCallback(async (silent = false) => {
    if (inFlightRef.current) {
      if (!silent) {
        pendingForceRefreshRef.current = true;
        if (mountedRef.current) setRefreshing(true);
      }
      return;
    }
    inFlightRef.current = true;
    const controller = new AbortController();
    abortControllerRef.current = controller;
    if (!silent && mountedRef.current) setRefreshing(true);
    try {
      const res = await api.getOverviewBatchesProgress(!silent);
      if (!mountedRef.current || controller.signal.aborted) return;
      setData(res);
      setLoadError(null);
      const serverMs = parseTsMs(res?.summary?.serverTime);
      if (serverMs !== null) {
        setServerClockOffsetMs(serverMs - Date.now());
      }
      const now = new Date();
      setLastRefreshedAt(
        `${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(2, '0')}:${String(
          now.getSeconds()
        ).padStart(2, '0')}`
      );
    } catch (e: unknown) {
      if (!mountedRef.current || controller.signal.aborted) return;
      const errMsg = e instanceof Error ? e.message : '加载迁移总览监控失败';
      setLoadError(errMsg);
      if (!silent) {
        message.error(errMsg);
      }
    } finally {
      inFlightRef.current = false;
      if (mountedRef.current) {
        setLoading(false);
      }
      if (pendingForceRefreshRef.current && mountedRef.current && !controller.signal.aborted) {
        pendingForceRefreshRef.current = false;
        void fetchOverview(false);
      } else if (!silent && mountedRef.current) {
        setRefreshing(false);
      }
    }
  }, []);

  useEffect(() => {
    void fetchOverview(false);
  }, [fetchOverview]);

  const hasRunning = Boolean(data?.summary?.hasRunning);

  useEffect(() => {
    if (!autoRefresh) return;
    const intervalMs = hasRunning ? 4000 : 15000;
    const timer = window.setInterval(() => {
      if (!document.hidden) {
        void fetchOverview(true);
      }
    }, intervalMs);
    const onVisibilityChange = () => {
      if (!document.hidden) {
        void fetchOverview(true);
      }
    };
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  }, [autoRefresh, hasRunning, fetchOverview]);

  // Lock body scroll in Presentation Mode and restore on exit/unmount
  useEffect(() => {
    if (!presentationMode) return;
    const prevOverflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    return () => {
      document.body.style.overflow = prevOverflow;
    };
  }, [presentationMode]);

  // Keyboard shortcuts: 1-3 switch tile lenses, Esc exits Presentation Mode
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.ctrlKey || e.metaKey || e.altKey) return;
      const target = e.target as HTMLElement | null;
      if (
        target &&
        (target.tagName === 'INPUT' ||
          target.tagName === 'TEXTAREA' ||
          target.tagName === 'SELECT' ||
          target.isContentEditable)
      ) {
        return;
      }
      if (e.key === '1') setTileLens('status');
      else if (e.key === '2') setTileLens('complexity');
      else if (e.key === '3') setTileLens('risk');
      else if (e.key === 'Escape' && presentationMode) setPresentationMode(false);
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [presentationMode]);

  const handleViewChange = (mode: OverviewViewMode) => {
    setViewMode(mode);
    try {
      window.localStorage.setItem(VIEW_MODE_STORAGE_KEY, mode);
    } catch {
      // ignore
    }
  };

  const summary = data?.summary;
  const allItems = data?.items ?? [];

  // Sorted module catalog with safe string ID coercion
  const sortedModules = useMemo<OverviewModuleMeta[]>(() => {
    const map = new Map<string, OverviewModuleMeta>();
    for (const mod of data?.modules ?? []) {
      const id = normalizeId(mod?.id);
      if (id) map.set(id, { ...mod, id });
    }
    for (const item of allItems) {
      const modId = normalizeId(item.moduleId);
      if (modId && !map.has(modId)) {
        map.set(modId, {
          id: modId,
          moduleCode: item.moduleCode || '',
          name: item.moduleName || '未命名模块',
          owner: item.moduleOwner,
          colorTone: item.moduleColorTone,
          sortOrder: item.moduleSortOrder ?? 999,
        });
      }
    }
    return Array.from(map.values()).sort((a, b) => {
      const ao = a.sortOrder ?? 0;
      const bo = b.sortOrder ?? 0;
      if (ao !== bo) return ao - bo;
      return String(a.id ?? '').localeCompare(String(b.id ?? ''));
    });
  }, [data?.modules, allItems]);

  const moduleMetaById = useMemo(() => {
    const map = new Map<string, OverviewModuleMeta>();
    for (const m of sortedModules) map.set(String(m.id), m);
    return map;
  }, [sortedModules]);

  const hasUngrouped = useMemo(
    () => allItems.some((i) => normalizeId(i.moduleId) === null),
    [allItems]
  );

  // Reset stale module filter or ungrouped filter when no longer applicable
  useEffect(() => {
    if (moduleFilter === UNGROUPED_KEY && !hasUngrouped) {
      setModuleFilter('ALL');
    } else if (
      moduleFilter !== 'ALL' &&
      moduleFilter !== UNGROUPED_KEY &&
      !moduleMetaById.has(moduleFilter)
    ) {
      setModuleFilter('ALL');
    }
  }, [moduleFilter, hasUngrouped, moduleMetaById]);

  // Auto-clear stale batchFocusId when missing from allItems
  useEffect(() => {
    if (batchFocusId && !allItems.some((i) => String(i.projectId) === batchFocusId)) {
      setBatchFocusId(null);
    }
  }, [batchFocusId, allItems]);

  // Strictly mutually exclusive 5-bucket task-weighted & batch-count aggregates
  const metrics = useMemo(() => {
    let bClean = 0;
    let bDirtyDone = 0;
    let bRunning = 0;
    let bBlocked = 0;
    let bNotStarted = 0;

    let configuredBatches = 0;
    let verifiedBatches = 0;
    let diffVerifyBatches = 0;

    for (const item of allItems) {
      const bk = classifyBucket(item);
      if (isBatchConfigured(item)) configuredBatches++;
      const vStatus = (item.verifyStatus || '').trim().toUpperCase();
      if (vStatus === 'PASSED') verifiedBatches++;
      else if (vStatus === 'DIFF') diffVerifyBatches++;

      if (bk === 'CLEAN_DONE') bClean++;
      else if (bk === 'DONE_WITH_DIRTY') bDirtyDone++;
      else if (bk === 'RUNNING') bRunning++;
      else if (bk === 'BLOCKED') bBlocked++;
      else bNotStarted++;
    }

    const segs = computeTaskWeightedSegments(allItems);

    return {
      bClean,
      bDirtyDone,
      bRunning,
      bBlocked,
      bNotStarted,
      pClean: segs.pClean,
      pDirtyDone: segs.pDirtyDone,
      pRunDone: segs.pRunDone,
      pRunRem: segs.pRunRem,
      pBlocked: segs.pBlocked,
      configuredBatches,
      verifiedBatches: Math.max(verifiedBatches, summary?.verifiedBatches ?? 0),
      diffVerifyBatches: Math.max(diffVerifyBatches, summary?.diffVerifyBatches ?? 0),
    };
  }, [allItems, summary?.verifiedBatches, summary?.diffVerifyBatches]);

  // Build Business Domain Observatory buckets in O(M + B) via pre-grouped Map
  const domainBuckets = useMemo<DomainBucket[]>(() => {
    const itemsByModule = new Map<string, BatchProgressItem[]>();
    const ungrouped: BatchProgressItem[] = [];
    for (const item of allItems) {
      const modId = normalizeId(item.moduleId);
      if (modId) {
        const bucket = itemsByModule.get(modId);
        if (bucket) bucket.push(item);
        else itemsByModule.set(modId, [item]);
      } else {
        ungrouped.push(item);
      }
    }

    const buildBucket = (
      key: string,
      mod: OverviewModuleMeta | null,
      name: string,
      owner: string,
      isUngrouped: boolean,
      items: BatchProgressItem[]
    ): DomainBucket => {
      const colorMeta = getModuleColorMeta(mod?.colorTone);
      const ordered = [...items].sort(compareBatchOrder);
      let readRows = 0;
      let writeRows = 0;
      let pendingDirty = 0;
      let pendingReviews = 0;
      let blockedCount = 0;
      let localSrcTables = 0;
      let localTgtTables = 0;
      const patternSet = new Set<string>();

      for (const it of ordered) {
        readRows += it.readRows ?? 0;
        writeRows += it.writeRows ?? 0;
        pendingDirty += it.pendingDirtyRows ?? 0;
        pendingReviews += it.pendingReviewFields ?? 0;
        localSrcTables += it.mappedSourceTables ?? 0;
        localTgtTables += it.mappedTargetTables ?? 0;
        for (const p of it.patterns ?? []) patternSet.add(p);
        if (classifyBucket(it) === 'BLOCKED') {
          blockedCount++;
        }
      }

      const segs = computeTaskWeightedSegments(ordered);
      const srcTables =
        mod && typeof mod.mappedSourceTables === 'number' ? mod.mappedSourceTables : localSrcTables;
      const tgtTables =
        mod && typeof mod.mappedTargetTables === 'number' ? mod.mappedTargetTables : localTgtTables;

      return {
        key,
        mod,
        name,
        owner,
        accentColor: isUngrouped ? 'var(--text-subtle)' : colorMeta.hex,
        isUngrouped,
        items: ordered,
        totalJobs: segs.totalJobs,
        doneJobs: segs.doneJobs,
        pct: segs.pct,
        readRows,
        writeRows,
        pendingDirty,
        pendingReviews,
        blockedCount,
        srcTables,
        tgtTables,
        patterns: Array.from(patternSet).slice(0, 4),
        segClean: segs.pClean,
        segDirtyDone: segs.pDirtyDone,
        segRunDone: segs.pRunDone,
        segRunRem: segs.pRunRem,
        segBlocked: segs.pBlocked,
      };
    };

    const list: DomainBucket[] = sortedModules.map((mod) =>
      buildBucket(
        String(mod.id),
        mod,
        mod.name,
        mod.owner || '未指定负责人',
        false,
        itemsByModule.get(String(mod.id)) ?? []
      )
    );
    if (ungrouped.length > 0) {
      list.push(buildBucket(UNGROUPED_KEY, null, '未分组批次', '独立批次', true, ungrouped));
    }
    return list;
  }, [sortedModules, allItems]);

  const domainOrderIndex = useMemo(() => {
    const map = new Map<string, number>();
    domainBuckets.forEach((dom, idx) => map.set(dom.key, idx));
    return map;
  }, [domainBuckets]);

  // 5 Lifecycle Governance Stages
  const governanceStages = useMemo(() => {
    const totalBatches = allItems.length;
    const totalSrcTables = summary?.totalMappedSourceTables ?? 0;
    const totalTgtTables = summary?.totalMappedTargetTables ?? 0;
    const covPct =
      totalBatches > 0
        ? metrics.configuredBatches >= totalBatches
          ? 100
          : Math.min(99, Math.round((metrics.configuredBatches * 100) / totalBatches))
        : 0;

    // Stage 02: Review (never false 100% when 0 fields or pendingRev > 0)
    const totalFields = summary?.totalFieldMappings ?? 0;
    const pendingRev = summary?.pendingReviewFields ?? 0;
    const confirmedFields = Math.max(0, totalFields - pendingRev);
    const revPct =
      totalFields === 0
        ? 0
        : pendingRev > 0
          ? Math.min(99, Math.floor((confirmedFields * 100) / totalFields))
          : 100;
    const revSub =
      totalFields === 0
        ? '暂未配置字段'
        : pendingRev > 0
          ? `${pendingRev} 列待人工确认`
          : '全部字段已确认';
    const revColor =
      totalFields === 0
        ? 'var(--border-strong)'
        : pendingRev === 0
          ? 'var(--status-green)'
          : 'var(--status-amber)';
    const revTextColor =
      totalFields === 0
        ? 'var(--text-subtle)'
        : pendingRev === 0
          ? 'var(--status-green-text)'
          : 'var(--status-amber-text)';

    const execPct = summary?.overallProgressPct ?? 0;

    // Stage 04: Dirty rows (never false 100% / 100.00% when unread or pendingDirty > 0)
    const totalRead = summary?.totalReadRows ?? 0;
    const pendingDirty = summary?.totalPendingDirtyRows ?? 0;
    let dirtyPct = 0;
    let dirtySub = '待执行';
    let dirtyColor = 'var(--border-strong)';
    let dirtyTextColor = 'var(--text-subtle)';
    if (totalRead === 0 && pendingDirty === 0) {
      dirtyPct = 0;
      dirtySub = '待执行';
      dirtyColor = 'var(--border-strong)';
      dirtyTextColor = 'var(--text-subtle)';
    } else if (totalRead === 0 && pendingDirty > 0) {
      dirtyPct = 0;
      dirtySub = '净入库率 0.00%';
      dirtyColor = 'var(--status-amber)';
      dirtyTextColor = 'var(--status-amber-text)';
    } else if (pendingDirty > 0) {
      const rawCleanRate = Math.max(0, ((totalRead - pendingDirty) / totalRead) * 100);
      dirtyPct = Math.min(99, Math.floor(rawCleanRate));
      const cleanRateText = rawCleanRate >= 99.995 ? '99.99%' : `${rawCleanRate.toFixed(2)}%`;
      dirtySub = `净入库率 ${cleanRateText}`;
      dirtyColor = 'var(--status-amber)';
      dirtyTextColor = 'var(--status-amber-text)';
    } else {
      dirtyPct = 100;
      dirtySub = '净入库率 100.00%';
      dirtyColor = 'var(--status-green)';
      dirtyTextColor = 'var(--status-green-text)';
    }

    const verifyPct =
      totalBatches > 0
        ? metrics.verifiedBatches >= totalBatches
          ? 100
          : Math.min(99, Math.round((metrics.verifiedBatches * 100) / totalBatches))
        : 0;

    return [
      {
        key: 'coverage' as StageKey,
        step: '01',
        title: '源表覆盖与建批',
        pct: covPct,
        metric: `${totalSrcTables}→${totalTgtTables} 表`,
        sub: `${metrics.configuredBatches}/${totalBatches} 批次已配任务`,
        color: covPct === 100 && totalBatches > 0 ? 'var(--status-green)' : 'var(--brand-primary)',
        textColor: covPct === 100 && totalBatches > 0 ? 'var(--status-green-text)' : 'var(--brand-text)',
      },
      {
        key: 'review' as StageKey,
        step: '02',
        title: '映射配置与审阅',
        pct: revPct,
        metric: totalFields > 0 ? `${confirmedFields}/${totalFields} 列` : '0 字段',
        sub: revSub,
        color: revColor,
        textColor: revTextColor,
      },
      {
        key: 'exec' as StageKey,
        step: '03',
        title: '批次迁移执行',
        pct: execPct,
        metric: `${summary?.completedJobs ?? 0}/${summary?.totalEnabledJobs ?? 0} 任务`,
        sub:
          metrics.bBlocked > 0
            ? `${metrics.bBlocked} 批阻塞 · ${metrics.bRunning} 运行`
            : metrics.bRunning > 0
              ? `${metrics.bRunning} 批次实时运行`
              : `${metrics.bClean + metrics.bDirtyDone}/${totalBatches} 批次已完结`,
        color:
          metrics.bBlocked > 0
            ? 'var(--status-red)'
            : metrics.bRunning > 0
              ? 'var(--status-blue)'
              : execPct === 100 && totalBatches > 0
                ? 'var(--status-green)'
                : 'var(--brand-primary)',
        textColor:
          metrics.bBlocked > 0
            ? 'var(--status-red-text)'
            : metrics.bRunning > 0
              ? 'var(--status-blue-text)'
              : execPct === 100 && totalBatches > 0
                ? 'var(--status-green-text)'
                : 'var(--brand-text)',
      },
      {
        key: 'dirty' as StageKey,
        step: '04',
        title: '脏数据二分清零',
        pct: dirtyPct,
        metric: pendingDirty === 0 ? '0 条脏行' : `${formatRows(pendingDirty)} 条待修`,
        sub: dirtySub,
        color: dirtyColor,
        textColor: dirtyTextColor,
      },
      {
        key: 'verify' as StageKey,
        step: '05',
        title: '一致性核验验收',
        pct: verifyPct,
        metric: `${metrics.verifiedBatches}/${totalBatches} 批次`,
        sub:
          metrics.diffVerifyBatches > 0
            ? `${metrics.diffVerifyBatches} 批次存在差异`
            : verifyPct === 100 && totalBatches > 0
              ? '全部批次核验通过'
              : `${Math.max(0, totalBatches - metrics.verifiedBatches)} 批次待核验`,
        color:
          metrics.diffVerifyBatches > 0
            ? 'var(--status-amber)'
            : verifyPct === 100 && totalBatches > 0
              ? 'var(--status-green)'
              : 'var(--brand-primary)',
        textColor:
          metrics.diffVerifyBatches > 0
            ? 'var(--status-amber-text)'
            : verifyPct === 100 && totalBatches > 0
              ? 'var(--status-green-text)'
              : 'var(--brand-text)',
      },
    ];
  }, [allItems.length, summary, metrics]);

  // Clicking a batch tile always guarantees the batch appears in Row 4 (auto-clears conflicting filters)
  const handleFocusBatchTile = useCallback(
    (item: BatchProgressItem) => {
      const itemId = String(item.projectId);
      const nextId = batchFocusId === itemId ? null : itemId;
      setBatchFocusId(nextId);
      if (nextId === null) return;

      const itemModId = normalizeId(item.moduleId);
      if (moduleFilter === UNGROUPED_KEY && itemModId !== null) {
        setModuleFilter('ALL');
      } else if (
        moduleFilter !== 'ALL' &&
        moduleFilter !== UNGROUPED_KEY &&
        itemModId !== moduleFilter
      ) {
        setModuleFilter('ALL');
      }
      if (stageFilter !== null && !matchesStageFilter(item, stageFilter)) {
        setStageFilter(null);
      }
      if (bucketFilter !== 'ALL' && classifyBucket(item) !== bucketFilter) {
        setBucketFilter('ALL');
      }
      if (keyword.trim() && !matchesKeyword(item, keyword, moduleMetaById)) {
        setKeyword('');
      }
    },
    [batchFocusId, moduleFilter, stageFilter, bucketFilter, keyword, moduleMetaById]
  );

  // Filtered & consistently sorted items for Row 4 workspace (matches Row 3 domain & batch order)
  const filteredItems = useMemo(() => {
    const matched = allItems.filter((item) => {
      if (batchFocusId && String(item.projectId) !== batchFocusId) return false;
      const itemModId = normalizeId(item.moduleId);
      if (moduleFilter === UNGROUPED_KEY && itemModId !== null) return false;
      if (moduleFilter !== 'ALL' && moduleFilter !== UNGROUPED_KEY && itemModId !== moduleFilter) return false;
      if (bucketFilter !== 'ALL' && classifyBucket(item) !== bucketFilter) return false;
      if (stageFilter && !matchesStageFilter(item, stageFilter)) return false;
      return matchesKeyword(item, keyword, moduleMetaById);
    });
    return matched.sort((a, b) => {
      const aKey = normalizeId(a.moduleId) ?? UNGROUPED_KEY;
      const bKey = normalizeId(b.moduleId) ?? UNGROUPED_KEY;
      const aDomIdx = domainOrderIndex.get(aKey) ?? Number.MAX_SAFE_INTEGER;
      const bDomIdx = domainOrderIndex.get(bKey) ?? Number.MAX_SAFE_INTEGER;
      if (aDomIdx !== bDomIdx) return aDomIdx - bDomIdx;
      return compareBatchOrder(a, b);
    });
  }, [allItems, batchFocusId, moduleFilter, bucketFilter, stageFilter, keyword, moduleMetaById, domainOrderIndex]);

  // Grouped buckets for Row 4 grouped accordion view in O(M + B)
  const filteredGroups = useMemo(() => {
    const subsetByKey = new Map<string, BatchProgressItem[]>();
    for (const item of filteredItems) {
      const key = normalizeId(item.moduleId) ?? UNGROUPED_KEY;
      const arr = subsetByKey.get(key);
      if (arr) arr.push(item);
      else subsetByKey.set(key, [item]);
    }

    const list: Array<{
      key: string;
      title: string;
      owner: string;
      accentColor: string;
      isUngrouped: boolean;
      items: BatchProgressItem[];
      pct: number;
      writeRows: number;
      pendingDirty: number;
    }> = [];
    for (const dom of domainBuckets) {
      const subset = subsetByKey.get(dom.key);
      if (!subset || subset.length === 0) continue;
      let wSum = 0;
      let dSum = 0;
      for (const it of subset) {
        wSum += it.writeRows ?? 0;
        dSum += it.pendingDirtyRows ?? 0;
      }
      const segs = computeTaskWeightedSegments(subset);
      list.push({
        key: dom.key,
        title: dom.name,
        owner: dom.owner,
        accentColor: dom.accentColor,
        isUngrouped: dom.isUngrouped,
        items: subset,
        pct: segs.pct,
        writeRows: wSum,
        pendingDirty: dSum,
      });
    }
    return list;
  }, [domainBuckets, filteredItems]);

  const allGroupsExpanded = useMemo(
    () => filteredGroups.length > 0 && filteredGroups.every((g) => !collapsedGroups.has(g.key)),
    [filteredGroups, collapsedGroups]
  );

  const toggleGroupCollapse = useCallback((groupKey: string) => {
    setCollapsedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(groupKey)) next.delete(groupKey);
      else next.add(groupKey);
      return next;
    });
  }, []);

  const toggleExpandAllGroups = useCallback(() => {
    if (allGroupsExpanded) {
      setCollapsedGroups(new Set(filteredGroups.map((g) => g.key)));
    } else {
      setCollapsedGroups(new Set());
    }
  }, [allGroupsExpanded, filteredGroups]);

  const resetAllFilters = useCallback(() => {
    setStageFilter(null);
    setModuleFilter('ALL');
    setBatchFocusId(null);
    setBucketFilter('ALL');
    setKeyword('');
  }, []);

  // Direct Navigation Helpers
  const goMonitor = useCallback(
    (item: BatchProgressItem) => {
      setPresentationMode(false);
      const runId = normalizeId(item.latestRunId);
      const query = runId ? `?tab=monitor&batchId=${encodeURIComponent(runId)}` : '?tab=monitor';
      navigate(`/projects/${encodeURIComponent(String(item.projectId))}/workspace${query}`);
    },
    [navigate]
  );

  const goVerify = useCallback(
    (item: BatchProgressItem) => {
      setPresentationMode(false);
      const runId = normalizeId(item.latestRunId);
      const query = runId ? `?tab=verify&batchId=${encodeURIComponent(runId)}` : '?tab=verify';
      navigate(`/projects/${encodeURIComponent(String(item.projectId))}/workspace${query}`);
    },
    [navigate]
  );

  const goConfig = useCallback(
    (item: BatchProgressItem) => {
      setPresentationMode(false);
      navigate(`/projects/${encodeURIComponent(String(item.projectId))}/workspace?tab=dag`);
    },
    [navigate]
  );

  // Active Filter Chips
  const activeChips = useMemo(() => {
    const chips: Array<{ key: string; label: string; onClear: () => void }> = [];
    if (stageFilter) {
      const st = governanceStages.find((s) => s.key === stageFilter);
      if (st) {
        chips.push({ key: 'stage', label: `关卡：${st.step} ${st.title}`, onClear: () => setStageFilter(null) });
      }
    }
    if (moduleFilter !== 'ALL') {
      const dom = domainBuckets.find((d) => d.key === moduleFilter);
      const modLabel = dom ? dom.name : moduleFilter === UNGROUPED_KEY ? '未分组批次' : moduleFilter;
      chips.push({
        key: 'mod',
        label: `业务域：${modLabel}`,
        onClear: () => setModuleFilter('ALL'),
      });
    }
    if (batchFocusId) {
      const b = allItems.find((i) => String(i.projectId) === batchFocusId);
      chips.push({
        key: 'batch',
        label: `聚焦批次：${b?.projectCode || batchFocusId}`,
        onClear: () => setBatchFocusId(null),
      });
    }
    if (bucketFilter !== 'ALL') {
      chips.push({
        key: 'bucket',
        label: `状态：${BUCKET_LABELS[bucketFilter]}`,
        onClear: () => setBucketFilter('ALL'),
      });
    }
    if (keyword.trim()) {
      chips.push({
        key: 'kw',
        label: `搜索：“${keyword.trim()}”`,
        onClear: () => setKeyword(''),
      });
    }
    return chips;
  }, [stageFilter, governanceStages, moduleFilter, domainBuckets, batchFocusId, allItems, bucketFilter, keyword]);

  // Sortable High-Density Table Columns
  const tableColumns = useMemo<ColumnsType<BatchProgressItem>>(() => {
    const nowrapHeader = () => ({ style: { whiteSpace: 'nowrap' as const } });
    const cols: ColumnsType<BatchProgressItem> = [
      {
        title: '业务域 / 批次名称',
        key: 'name',
        width: 280,
        onHeaderCell: nowrapHeader,
        render: (_, r) => {
          const openBatch = () => (r.latestRunId ? goMonitor(r) : goConfig(r));
          return (
            <div style={{ minWidth: 0 }}>
              <div
                role="button"
                tabIndex={0}
                title={r.projectName}
                style={{
                  fontWeight: 600,
                  color: 'var(--text-primary)',
                  fontSize: 'var(--fs-sm)',
                  cursor: 'pointer',
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                }}
                onClick={openBatch}
                onKeyDown={handleActivateKey(openBatch)}
              >
                {r.projectName}
              </div>
              <div
                className="mono"
                style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', marginTop: 2 }}
              >
                {r.moduleName || '未分组'} · {r.projectCode}
              </div>
            </div>
          );
        },
      },
      {
        title: '表重构 / 形态',
        key: 'assets',
        width: 170,
        onHeaderCell: nowrapHeader,
        render: (_, r) => (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
              {r.mappedSourceTables ?? 0}→{r.mappedTargetTables ?? 0} 表
            </span>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
              {(r.patterns ?? []).slice(0, 3).map((pt) => (
                <span key={pt} className="ov5-pattern-chip mono">
                  {pt}
                </span>
              ))}
            </div>
          </div>
        ),
      },
      {
        title: '迁移进度',
        key: 'progress',
        width: 185,
        onHeaderCell: nowrapHeader,
        sorter: (a, b) => (a.progressPct ?? 0) - (b.progressPct ?? 0),
        render: (_, r) => {
          const bk = classifyBucket(r);
          const { total, done } = getEffectiveTaskCounts(r);
          const barColor =
            bk === 'BLOCKED'
              ? 'var(--status-red)'
              : bk === 'RUNNING'
                ? 'var(--status-blue)'
                : bk === 'DONE_WITH_DIRTY'
                  ? 'var(--status-amber)'
                  : bk === 'CLEAN_DONE'
                    ? 'var(--status-green)'
                    : 'var(--border-strong)';
          return (
            <div>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <div
                  style={{
                    flex: 1,
                    height: 6,
                    borderRadius: 999,
                    background: 'var(--bg-subtle)',
                    overflow: 'hidden',
                  }}
                >
                  <div style={{ width: `${r.progressPct ?? 0}%`, height: '100%', background: barColor }} />
                </div>
                <span className="ov5-progress-pct mono" style={{ fontWeight: 700, fontSize: 'var(--fs-xs)' }}>
                  {r.progressPct ?? 0}%
                </span>
              </div>
              <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', marginTop: 3 }}>
                {done}/{total} 任务 ·{' '}
                <LiveElapsed
                  startTime={r.latestStartTime}
                  endTime={r.latestEndTime}
                  running={bk === 'RUNNING'}
                  clockOffsetMs={serverClockOffsetMs}
                />
              </div>
            </div>
          );
        },
      },
      {
        title: '写入 / 读取行数',
        key: 'rows',
        align: 'right',
        width: 175,
        onHeaderCell: nowrapHeader,
        sorter: (a, b) => (a.writeRows ?? 0) - (b.writeRows ?? 0),
        render: (_, r) => (
          <div className="mono" style={{ textAlign: 'right' }}>
            <div style={{ display: 'inline-flex', alignItems: 'center', gap: 5, justifyContent: 'flex-end' }}>
              <strong style={{ color: 'var(--text-primary)', fontSize: 'var(--fs-xs)' }}>
                {formatRows(r.writeRows)}
              </strong>
              <RatioPill read={r.readRows} write={r.writeRows} compact />
            </div>
            <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>读 {formatRows(r.readRows)}</div>
          </div>
        ),
      },
      {
        title: '脏行 / 待审',
        key: 'risk',
        align: 'right',
        width: 115,
        onHeaderCell: nowrapHeader,
        sorter: (a, b) => (a.pendingDirtyRows ?? 0) - (b.pendingDirtyRows ?? 0),
        render: (_, r) => (
          <div className="mono" style={{ fontSize: 'var(--fs-xs)', whiteSpace: 'nowrap' }}>
            <span
              style={{
                fontWeight: 700,
                color: (r.pendingDirtyRows ?? 0) > 0 ? 'var(--status-amber-text)' : 'var(--text-subtle)',
              }}
            >
              {r.pendingDirtyRows ?? 0}脏
            </span>
            <span style={{ color: 'var(--border-strong)', margin: '0 4px' }}>/</span>
            <span
              style={{
                fontWeight: (r.pendingReviewFields ?? 0) > 0 ? 600 : 400,
                color: (r.pendingReviewFields ?? 0) > 0 ? 'var(--brand-text)' : 'var(--text-subtle)',
              }}
            >
              {r.pendingReviewFields ?? 0}审
            </span>
          </div>
        ),
      },
      {
        title: '状态 / 核验',
        key: 'status',
        width: 185,
        onHeaderCell: nowrapHeader,
        render: (_, r) => {
          const vStatus = (r.verifyStatus || '').trim().toUpperCase();
          return (
            <Space size={6} wrap>
              {renderBatchStatus(r)}
              {vStatus === 'PASSED' && (
                <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--status-green-text)', fontWeight: 600 }}>
                  已核验
                </span>
              )}
              {vStatus === 'DIFF' && (
                <Tooltip title="一致性核验存在差异，请前往核验页排查">
                  <span className="ov5-verify-diff-pill">核验差异</span>
                </Tooltip>
              )}
            </Space>
          );
        },
      },
    ];

    if (!presentationMode) {
      cols.push({
        title: '操作',
        key: 'actions',
        align: 'right',
        fixed: 'right',
        width: 260,
        onHeaderCell: nowrapHeader,
        render: (_, r) => (
          <Space size={4}>
            {(r.pendingDirtyRows ?? 0) > 0 && (
              <Button
                size="small"
                danger
                type="text"
                icon={<Wrench size={13} strokeWidth={1.85} />}
                onClick={() => goVerify(r)}
              >
                修异常
              </Button>
            )}
            <Button
              size="small"
              type="text"
              icon={<Activity size={13} strokeWidth={1.85} />}
              onClick={() => goMonitor(r)}
            >
              监控
            </Button>
            <Button
              size="small"
              type="text"
              icon={<Settings2 size={13} strokeWidth={1.85} />}
              onClick={() => goConfig(r)}
            >
              配置
            </Button>
          </Space>
        ),
      });
    }

    return cols;
  }, [goConfig, goMonitor, goVerify, presentationMode, serverClockOffsetMs]);

  if (loading && !data) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', minHeight: 360 }}>
        <Spin size="large" tip="正在加载迁移总览..." />
      </div>
    );
  }

  if (!data && loadError) {
    return (
      <div className="ov5-root">
        <div className="ov5-inner">
          <div className="ov5-card" style={{ padding: '28px 24px' }}>
            <Result
              status="error"
              title="迁移总览数据加载失败"
              subTitle={loadError}
              extra={
                <Button type="primary" loading={refreshing} onClick={() => void fetchOverview(false)}>
                  重新加载
                </Button>
              }
            />
          </div>
        </div>
      </div>
    );
  }

  const totalBatches = summary?.totalBatches ?? allItems.length;
  const completedModules = summary?.completedModules ?? 0;
  const totalModules = summary?.totalModules ?? sortedModules.length;
  const overallPct = summary?.overallProgressPct ?? 0;
  const totalRead = summary?.totalReadRows ?? 0;
  const totalWrite = summary?.totalWriteRows ?? 0;
  const totalPendingDirty = summary?.totalPendingDirtyRows ?? 0;
  const totalPendingReviews = summary?.pendingReviewFields ?? 0;
  const totalTps = summary?.totalCurrentTps ?? 0;

  const domainGridClass =
    domainBuckets.length <= 1
      ? 'ov5-domain-grid is-cols-1'
      : domainBuckets.length === 2
        ? 'ov5-domain-grid is-cols-2'
        : 'ov5-domain-grid';

  return (
    <div className={`ov5-root${presentationMode ? ' is-presentation' : ''}`}>
      <div className="ov5-inner">
        {/* ================================================================
            COMPACT HEADER + INLINE 1-TO-1 ARCHITECTURE CREST
            ================================================================ */}
        <div className="ov5-header">
          <div className="ov5-header-left">
            <h1 className="ov5-title">迁移总览监控</h1>

            {summary?.primarySourceDbType && summary?.primaryTargetDbType && (
              <Tooltip
                title={`主迁移链路：${summary.primarySourceDsName || summary.primarySourceDbType} (${
                  summary.primarySourceSchema || '-'
                }) → ${summary.primaryTargetDsName || summary.primaryTargetDbType} (${
                  summary.primaryTargetSchema || '-'
                })`}
              >
                <div className="ov5-arch-crest">
                  <span className="ov5-arch-tag is-src mono">{summary.primarySourceDbType}</span>
                  <span className="ov5-arch-schema mono">{summary.primarySourceSchema || '-'}</span>
                  {(summary.distinctSourceSchemaCount ?? 0) > 1 && (
                    <span className="mono" style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-2xs)' }}>
                      +{(summary.distinctSourceSchemaCount ?? 1) - 1}
                    </span>
                  )}
                  <ArrowRight size={13} strokeWidth={2} style={{ color: 'var(--brand-primary)', flexShrink: 0 }} />
                  <span className="ov5-arch-tag is-tgt mono">{summary.primaryTargetDbType}</span>
                  <span className="ov5-arch-schema mono">{summary.primaryTargetSchema || '-'}</span>
                  {(summary.distinctTargetSchemaCount ?? 0) > 1 && (
                    <span className="mono" style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-2xs)' }}>
                      +{(summary.distinctTargetSchemaCount ?? 1) - 1}
                    </span>
                  )}
                </div>
              </Tooltip>
            )}

            {metrics.bRunning > 0 ? (
              <StatusPill tone="blue" dot pulse>
                <span className="mono">{metrics.bRunning}</span> 批运行 ·{' '}
                <span className="mono">{Math.round(totalTps).toLocaleString('zh-CN')} 行/s</span>
              </StatusPill>
            ) : metrics.bBlocked > 0 ? (
              <StatusPill tone="red" dot>
                <span className="mono">{metrics.bBlocked}</span> 批次存在阻塞
              </StatusPill>
            ) : totalBatches > 0 && (metrics.bDirtyDone > 0 || metrics.diffVerifyBatches > 0) ? (
              <StatusPill tone="amber" dot>
                含异常待修 · <span className="mono">{overallPct}%</span>
              </StatusPill>
            ) : totalBatches > 0 ? (
              <StatusPill tone="green" dot>
                全盘平稳 · <span className="mono">{overallPct}%</span>
              </StatusPill>
            ) : null}
          </div>

          <div className="ov5-header-right">
            {!presentationMode ? (
              <>
                <div className="ov5-refresh-pill">
                  <Switch size="small" checked={autoRefresh} onChange={setAutoRefresh} />
                  <span>
                    自动刷新{' '}
                    {autoRefresh ? (
                      <span className="mono">{hasRunning ? '4s' : '15s'}</span>
                    ) : (
                      '已停'
                    )}
                  </span>
                  {lastRefreshedAt && (
                    <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                      {lastRefreshedAt}
                    </span>
                  )}
                </div>
                <Button
                  size="small"
                  icon={<RefreshCw size={13} strokeWidth={1.85} />}
                  loading={refreshing}
                  onClick={() => void fetchOverview(false)}
                >
                  刷新
                </Button>
                <Button
                  size="small"
                  type="primary"
                  icon={<Monitor size={13} strokeWidth={1.85} />}
                  onClick={() => setPresentationMode(true)}
                >
                  汇报模式
                </Button>
                <Button
                  size="small"
                  icon={<FolderKanban size={13} strokeWidth={1.85} />}
                  onClick={() => navigate('/projects')}
                >
                  批次管理
                </Button>
              </>
            ) : (
              <>
                <StatusPill tone="blue" mono>
                  汇报演示态 · 1-3 切透镜 · Esc 退出
                </StatusPill>
                <Button
                  size="small"
                  icon={<RefreshCw size={13} strokeWidth={1.85} />}
                  loading={refreshing}
                  onClick={() => void fetchOverview(false)}
                >
                  刷新数据
                </Button>
                <Button
                  size="small"
                  type="primary"
                  icon={<X size={13} strokeWidth={2} />}
                  onClick={() => setPresentationMode(false)}
                >
                  退出汇报
                </Button>
              </>
            )}
          </div>
        </div>

        {totalBatches === 0 && (
          <div className="ov5-card" style={{ padding: '40px 24px', textAlign: 'center' }}>
            <Empty
              description={
                <span style={{ color: 'var(--text-muted)', fontSize: 'var(--fs-sm)' }}>
                  {domainBuckets.length > 0
                    ? `已规划 ${domainBuckets.length} 个业务域，尚未创建迁移批次，可在下方业务域卡片或「迁移批次管理」中新建批次`
                    : '尚未创建迁移批次，前往「迁移批次管理」新建首个迁移项目后即可在此查看全流程治理总览'}
                </span>
              }
            >
              <Button type="primary" onClick={() => navigate('/projects')}>
                前往创建迁移批次
              </Button>
            </Empty>
          </div>
        )}

        {totalBatches > 0 && (
          <>
            {/* ================================================================
                ROW 1: STRICT 5-BUCKET TASK-WEIGHTED PROGRESS HERO
                ================================================================ */}
            <div className="ov5-card">
              <div className="ov5-hero-grid">
                <div className="ov5-hero-progress">
                  <div className="ov5-hero-top">
                    <div style={{ display: 'flex', alignItems: 'baseline', gap: 10, flexWrap: 'wrap' }}>
                      <span className="ov5-hero-pct mono">{overallPct}%</span>
                      <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 600, color: 'var(--text-secondary)' }}>
                        项目整体迁移进度
                      </span>
                      <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                        ({summary?.completedJobs ?? 0}/{summary?.totalEnabledJobs ?? 0} 任务 · {totalBatches} 批次)
                      </span>
                    </div>
                    <Tooltip title="进度条严格按 5 种互斥状态所占启用任务数加权统计，总和恒为 100%">
                      <span
                        className="mono"
                        style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', cursor: 'help' }}
                      >
                        按任务数加权 · 5态互斥
                      </span>
                    </Tooltip>
                  </div>

                  <div className="ov5-seg-bar">
                    <div className="ov5-seg-part is-clean" style={{ width: `${metrics.pClean}%` }} />
                    <div className="ov5-seg-part is-dirty-done" style={{ width: `${metrics.pDirtyDone}%` }} />
                    <div className="ov5-seg-part is-run-done" style={{ width: `${metrics.pRunDone}%` }} />
                    <div className="ov5-seg-part is-run-rem" style={{ width: `${metrics.pRunRem}%` }} />
                    <div className="ov5-seg-part is-blocked" style={{ width: `${metrics.pBlocked}%` }} />
                  </div>

                  <div className="ov5-bucket-pills">
                    {(
                      [
                        { k: 'CLEAN_DONE' as StatusBucket, dot: 'var(--status-green)', cnt: metrics.bClean },
                        { k: 'DONE_WITH_DIRTY' as StatusBucket, dot: 'var(--status-amber)', cnt: metrics.bDirtyDone },
                        { k: 'RUNNING' as StatusBucket, dot: 'var(--status-blue)', cnt: metrics.bRunning },
                        { k: 'BLOCKED' as StatusBucket, dot: 'var(--status-red)', cnt: metrics.bBlocked },
                        { k: 'NOT_STARTED' as StatusBucket, dot: 'var(--border-strong)', cnt: metrics.bNotStarted },
                      ] as const
                    ).map((item) => {
                      const active = bucketFilter === item.k;
                      return (
                        <button
                          key={item.k}
                          type="button"
                          className={`ov5-bucket-btn${active ? ' is-active' : ''}`}
                          onClick={() => {
                            setBatchFocusId(null);
                            setBucketFilter(active ? 'ALL' : item.k);
                          }}
                        >
                          <span className="ov5-dot-sq" style={{ background: item.dot }} />
                          <span>{BUCKET_LABELS[item.k]}</span>
                          <strong className="mono" style={{ color: 'var(--text-primary)' }}>
                            {item.cnt}
                          </strong>
                        </button>
                      );
                    })}
                  </div>
                </div>

                <div className="ov5-hero-kpis">
                  <div className="ov5-mini-kpi">
                    <div className="ov5-mini-kpi-head">
                      <span className="ov5-mini-kpi-label">业务域完结</span>
                    </div>
                    <div className="ov5-mini-kpi-val mono">
                      {completedModules}
                      <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 400, color: 'var(--text-subtle)' }}>
                        {' '}
                        / {totalModules}
                      </span>
                    </div>
                    <div
                      className="ov5-mini-kpi-sub mono"
                      title={`${summary?.totalMappedSourceTables ?? 0}老表 → ${summary?.totalMappedTargetTables ?? 0}新表`}
                    >
                      {summary?.totalMappedSourceTables ?? 0}老表 → {summary?.totalMappedTargetTables ?? 0}新表
                    </div>
                  </div>

                  <div className="ov5-mini-kpi">
                    <div className="ov5-mini-kpi-head">
                      <span className="ov5-mini-kpi-label">执行完结</span>
                    </div>
                    <div className="ov5-mini-kpi-val mono" style={{ color: 'var(--status-green-text)' }}>
                      {metrics.bClean + metrics.bDirtyDone}
                      <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 400, color: 'var(--text-subtle)' }}>
                        {' '}
                        / {totalBatches}
                      </span>
                    </div>
                    <div className="ov5-mini-kpi-sub" title={`核验通过 ${metrics.verifiedBatches} 批`}>
                      核验通过 <span className="mono">{metrics.verifiedBatches}</span> 批
                    </div>
                  </div>

                  <div className="ov5-mini-kpi">
                    <div className="ov5-mini-kpi-head">
                      <span className="ov5-mini-kpi-label">累计写入规模</span>
                    </div>
                    <div className="ov5-mini-kpi-val-row">
                      <div className="ov5-mini-kpi-val mono" style={{ color: 'var(--brand-text)' }}>
                        {formatRows(totalWrite)}
                      </div>
                      <RatioPill read={totalRead} write={totalWrite} compact />
                    </div>
                    <div className="ov5-mini-kpi-sub mono" title={`源读 ${formatRows(totalRead)}`}>
                      源读 {formatRows(totalRead)}
                    </div>
                  </div>

                  <div
                    className={`ov5-mini-kpi${
                      metrics.bBlocked > 0 ? ' is-danger' : totalPendingDirty > 0 ? ' is-warn' : ''
                    }`}
                  >
                    <div className="ov5-mini-kpi-head">
                      <span
                        className="ov5-mini-kpi-label"
                        style={{
                          color:
                            metrics.bBlocked > 0
                              ? 'var(--status-red-text)'
                              : totalPendingDirty > 0
                                ? 'var(--status-amber-text)'
                                : undefined,
                        }}
                      >
                        待清零卡点
                      </span>
                    </div>
                    <div
                      className="ov5-mini-kpi-val mono"
                      style={{
                        color:
                          metrics.bBlocked > 0
                            ? 'var(--status-red-text)'
                            : totalPendingDirty > 0
                              ? 'var(--status-amber-text)'
                              : 'var(--status-green-text)',
                      }}
                    >
                      {metrics.bBlocked > 0 ? `${metrics.bBlocked}阻 · ` : ''}
                      {formatRows(totalPendingDirty)}脏
                    </div>
                    <div className="ov5-mini-kpi-sub" title={`待审阅 ${totalPendingReviews} 列`}>
                      待审阅 <span className="mono">{totalPendingReviews}</span> 列
                    </div>
                  </div>
                </div>
              </div>
            </div>

            {/* ================================================================
                ROW 2: 5-STAGE LIFECYCLE GOVERNANCE PIPELINE HORIZON
                ================================================================ */}
            <div className="ov5-card">
              <div className="ov5-section-head">
                <div className="ov5-section-title-group">
                  <span className="ov5-accent-bar" />
                  <span className="ov5-section-title">全项目五关交付治理推进带</span>
                  <span className="ov5-section-hint">点击任意关卡，联动高亮下方灯阵并筛出对应待办批次</span>
                </div>
                {stageFilter ? (
                  <Button size="small" type="link" style={{ padding: 0 }} onClick={() => setStageFilter(null)}>
                    取消关卡聚焦
                  </Button>
                ) : (
                  <span className="ov5-section-hint">端到端交付闭环</span>
                )}
              </div>

              <div className="ov5-stages-grid">
                {governanceStages.map((st) => {
                  const active = stageFilter === st.key;
                  return (
                    <button
                      key={st.key}
                      type="button"
                      className={`ov5-stage-card${active ? ' is-active' : ''}`}
                      onClick={() => {
                        setBatchFocusId(null);
                        setStageFilter(active ? null : st.key);
                      }}
                    >
                      <div className="ov5-stage-top">
                        <div style={{ display: 'flex', alignItems: 'center', gap: 6, minWidth: 0 }}>
                          <span className="ov5-stage-step mono">{st.step}</span>
                          <span className="ov5-stage-name" title={st.title}>
                            {st.title}
                          </span>
                        </div>
                        <span className="ov5-stage-pct mono" style={{ color: st.textColor }}>
                          {st.pct}%
                        </span>
                      </div>
                      <div className="ov5-stage-track">
                        <div className="ov5-stage-fill" style={{ width: `${st.pct}%`, background: st.color }} />
                      </div>
                      <div className="ov5-stage-foot">
                        <span className="ov5-stage-metric mono">{st.metric}</span>
                        <span className="ov5-stage-sub" title={st.sub}>
                          {st.sub}
                        </span>
                      </div>
                    </button>
                  );
                })}
              </div>
            </div>
          </>
        )}

        {/* ================================================================
            ROW 3: BUSINESS DOMAIN OBSERVATORY + INTERACTIVE BATCH MICRO-TILES
            (Always rendered when modules or batches exist so planned modules stay visible)
            ================================================================ */}
        {(totalBatches > 0 || domainBuckets.length > 0) && (
          <div className="ov5-card">
            <div className="ov5-section-head">
              <div className="ov5-section-title-group">
                <span className="ov5-accent-bar" />
                <span className="ov5-section-title">业务域全景矩阵 &amp; 批次状态灯阵</span>
                <span className="ov5-section-hint">每个色块对应 1 个迁移批次，悬停透视明细、点击精准聚焦</span>
              </div>

              <div className="ov5-lens-bar">
                {(
                  [
                    ['status', '1', '按交付状态'],
                    ['complexity', '2', '按重构复杂度'],
                    ['risk', '3', '按风险卡点'],
                  ] as Array<[TileLens, string, string]>
                ).map(([k, num, lbl]) => (
                  <button
                    key={k}
                    type="button"
                    className={`ov5-lens-btn${tileLens === k ? ' is-active' : ''}`}
                    onClick={() => setTileLens(k)}
                  >
                    <span className="mono" style={{ opacity: 0.72 }}>
                      {num}
                    </span>
                    <span>{lbl}</span>
                  </button>
                ))}
              </div>
            </div>

            {/* Lens Legend */}
            <div className="ov5-lens-legend">
              <div className="ov5-legend-items">
                {tileLens === 'status' ? (
                  <>
                    <span className="ov5-legend-item">
                      <span className="ov5-legend-swatch" style={{ background: 'var(--status-green-text)' }} />
                      洁净完成
                    </span>
                    <span className="ov5-legend-item">
                      <span className="ov5-legend-swatch" style={{ background: 'var(--status-amber)' }} />
                      完成含脏行
                    </span>
                    <span className="ov5-legend-item">
                      <span className="ov5-legend-swatch" style={{ background: 'var(--status-blue)' }} />
                      实时执行中
                    </span>
                    <span className="ov5-legend-item">
                      <span className="ov5-legend-swatch" style={{ background: 'var(--status-red)' }} />
                      失败 / 阻塞
                    </span>
                    <span className="ov5-legend-item">
                      <span
                        className="ov5-legend-swatch"
                        style={{ background: 'var(--bg-subtle)', border: '1px solid var(--border-strong)' }}
                      />
                      未开始
                    </span>
                  </>
                ) : tileLens === 'complexity' ? (
                  <>
                    <span className="ov5-legend-item">
                      <span className="ov5-legend-swatch" style={{ background: 'var(--status-violet)' }} />
                      高难异构（1:N 纵拆 / M:N / 多层 DAG）
                    </span>
                    <span className="ov5-legend-item">
                      <span className="ov5-legend-swatch" style={{ background: 'var(--status-blue)' }} />
                      中度重构（N:1 合表 / 自定义 SQL）
                    </span>
                    <span className="ov5-legend-item">
                      <span
                        className="ov5-legend-swatch"
                        style={{ background: 'var(--bg-subtle)', border: '1px solid var(--border-strong)' }}
                      />
                      标准 1:1 清洗平迁
                    </span>
                  </>
                ) : (
                  <>
                    <span className="ov5-legend-item">
                      <span className="ov5-legend-swatch" style={{ background: 'var(--status-red)' }} />
                      执行失败 / 暂停阻塞
                    </span>
                    <span className="ov5-legend-item">
                      <span className="ov5-legend-swatch" style={{ background: 'var(--status-amber)' }} />
                      含待修脏行 / 待审阅字段 / 核验差异
                    </span>
                    <span className="ov5-legend-item">
                      <span
                        className="ov5-legend-swatch"
                        style={{
                          background: 'var(--status-green-soft)',
                          border: '1px solid var(--status-green-border)',
                        }}
                      />
                      零风险绿灯
                    </span>
                  </>
                )}
              </div>
              <span className="mono">
                共 {domainBuckets.length} 个业务域 · {totalBatches} 枚批次块
              </span>
            </div>

            {/* Domain Observatory Cards */}
            <div className={domainGridClass}>
              {domainBuckets.map((dom) => {
                const isPlanned = dom.items.length === 0;
                const isSelected = moduleFilter === dom.key;

                if (isPlanned) {
                  return (
                    <div
                      key={dom.key}
                      className={`ov5-domain-card is-dashed${isSelected ? ' is-selected' : ''}`}
                    >
                      <div className="ov5-domain-head-top">
                        <div style={{ minWidth: 0 }}>
                          <div className="ov5-domain-name-row">
                            <span
                              style={{
                                width: 8,
                                height: 8,
                                borderRadius: 999,
                                background: dom.accentColor,
                                flexShrink: 0,
                              }}
                            />
                            <span className="ov5-domain-name" title={dom.name}>
                              {dom.name}
                            </span>
                          </div>
                          <div className="ov5-domain-sub" title={`负责人：${dom.owner}`}>
                            负责人：{dom.owner}
                          </div>
                        </div>
                        <StatusPill tone="neutral">暂未排期</StatusPill>
                      </div>
                      <div className="ov5-planned-empty">
                        尚未新建迁移批次
                        {!presentationMode && dom.mod && (
                          <>
                            {' · '}
                            <button
                              type="button"
                              className="ov5-link-btn"
                              onClick={() => navigate(`/projects?moduleId=${encodeURIComponent(String(dom.mod!.id))}`)}
                            >
                              去建批次
                            </button>
                          </>
                        )}
                      </div>
                    </div>
                  );
                }

                const toggleSelectDomain = () => {
                  setBatchFocusId(null);
                  setModuleFilter(isSelected ? 'ALL' : dom.key);
                };

                return (
                  <div
                    key={dom.key}
                    className={`ov5-domain-card${dom.isUngrouped ? ' is-dashed' : ''}${
                      isSelected ? ' is-selected' : ''
                    }`}
                  >
                    <div
                      role="button"
                      tabIndex={0}
                      aria-pressed={isSelected}
                      className="ov5-domain-head"
                      onClick={toggleSelectDomain}
                      onKeyDown={handleActivateKey(toggleSelectDomain)}
                    >
                      <div className="ov5-domain-head-top">
                        <div style={{ minWidth: 0 }}>
                          <div className="ov5-domain-name-row">
                            <span
                              style={{
                                width: 8,
                                height: 8,
                                borderRadius: 999,
                                background: dom.accentColor,
                                flexShrink: 0,
                              }}
                            />
                            <span className="ov5-domain-name" title={dom.name}>
                              {dom.name}
                            </span>
                          </div>
                          <div className="ov5-domain-sub">
                            <span title={dom.owner}>{dom.owner}</span>
                            <span>·</span>
                            <span className="mono">
                              {dom.items.length} 批次 / {dom.doneJobs}/{dom.totalJobs} 任务
                            </span>
                          </div>
                        </div>
                        <span
                          className="ov5-domain-pct mono"
                          style={{
                            color:
                              dom.blockedCount > 0
                                ? 'var(--status-red-text)'
                                : dom.pct === 100 && dom.pendingDirty === 0
                                  ? 'var(--status-green-text)'
                                  : 'var(--brand-text)',
                          }}
                        >
                          {dom.pct}%
                        </span>
                      </div>

                      <div className="ov5-domain-track">
                        <div className="ov5-seg-part is-clean" style={{ width: `${dom.segClean}%` }} />
                        <div className="ov5-seg-part is-dirty-done" style={{ width: `${dom.segDirtyDone}%` }} />
                        <div className="ov5-seg-part is-run-done" style={{ width: `${dom.segRunDone}%` }} />
                        <div className="ov5-seg-part is-run-rem" style={{ width: `${dom.segRunRem}%` }} />
                        <div className="ov5-seg-part is-blocked" style={{ width: `${dom.segBlocked}%` }} />
                      </div>
                    </div>

                    {/* Interactive Batch Micro-Tiles */}
                    <div className="ov5-tiles-tray">
                      {dom.items.map((item) => {
                        const toneCls = getTileToneClass(item, tileLens);
                        const itemId = String(item.projectId);
                        const focused = batchFocusId === itemId;
                        const dimmed =
                          (stageFilter !== null && !matchesStageFilter(item, stageFilter)) ||
                          (bucketFilter !== 'ALL' && classifyBucket(item) !== bucketFilter);
                        const { total, done } = getEffectiveTaskCounts(item);
                        const vStatus = (item.verifyStatus || '').trim().toUpperCase();
                        return (
                          <Tooltip
                            key={itemId}
                            mouseEnterDelay={0.08}
                            color="var(--bg-surface)"
                            overlayInnerStyle={{
                              color: 'var(--text-primary)',
                              border: '1px solid var(--border-default)',
                              borderRadius: 10,
                              padding: '10px 12px',
                              boxShadow: 'var(--shadow-md)',
                            }}
                            title={
                              <div className="ov5-tile-tip">
                                <div
                                  style={{
                                    display: 'flex',
                                    alignItems: 'center',
                                    justifyContent: 'space-between',
                                    gap: 8,
                                    marginBottom: 4,
                                  }}
                                >
                                  <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                                    {item.projectCode}
                                  </span>
                                  {renderBatchStatus(item)}
                                </div>
                                <div style={{ fontWeight: 700, color: 'var(--text-primary)', marginBottom: 6 }}>
                                  {item.projectName}
                                </div>
                                <div
                                  style={{
                                    borderTop: '1px solid var(--border-muted)',
                                    paddingTop: 6,
                                    display: 'flex',
                                    flexDirection: 'column',
                                    gap: 3,
                                  }}
                                >
                                  <div className="ov5-tile-tip-row">
                                    <span style={{ color: 'var(--text-muted)' }}>任务进度</span>
                                    <strong className="mono">
                                      {item.progressPct ?? 0}% ({done}/{total})
                                    </strong>
                                  </div>
                                  <div className="ov5-tile-tip-row">
                                    <span style={{ color: 'var(--text-muted)' }}>表重构</span>
                                    <strong className="mono">
                                      {item.mappedSourceTables ?? 0}→{item.mappedTargetTables ?? 0} 表
                                      {(item.patterns ?? []).length > 0 ? ` (${item.patterns!.join('/')})` : ''}
                                    </strong>
                                  </div>
                                  <div className="ov5-tile-tip-row">
                                    <span style={{ color: 'var(--text-muted)' }}>读写规模</span>
                                    <strong className="mono">
                                      {formatRows(item.readRows)} → {formatRows(item.writeRows)}
                                    </strong>
                                  </div>
                                  <div className="ov5-tile-tip-row">
                                    <span style={{ color: 'var(--text-muted)' }}>治理项</span>
                                    <strong className="mono">
                                      {item.pendingDirtyRows ?? 0}脏 · {item.pendingReviewFields ?? 0}待审 ·{' '}
                                      {vStatus === 'PASSED'
                                        ? '已核验'
                                        : vStatus === 'DIFF'
                                          ? '核验差异'
                                          : '待核验'}
                                    </strong>
                                  </div>
                                </div>
                              </div>
                            }
                          >
                            <button
                              type="button"
                              className={`ov5-tile mono ${toneCls}${dom.items.length >= 6 ? ' is-dense' : ''}${
                                dimmed ? ' is-dimmed' : ''
                              }${focused ? ' is-focused' : ''}`}
                              onClick={() => handleFocusBatchTile(item)}
                            >
                              {formatCompactShortCode(item.projectCode)}
                            </button>
                          </Tooltip>
                        );
                      })}
                    </div>

                    <div className="ov5-domain-foot">
                      <div style={{ display: 'flex', alignItems: 'center', gap: 5, flexWrap: 'wrap' }}>
                        <span className="mono" style={{ fontWeight: 600, color: 'var(--text-secondary)' }}>
                          {dom.srcTables}→{dom.tgtTables}表
                        </span>
                        {dom.patterns.map((pt) => (
                          <span key={pt} className="ov5-pattern-chip mono">
                            {pt}
                          </span>
                        ))}
                      </div>
                      <div className="mono" style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                        <span>
                          写 <strong style={{ color: 'var(--text-primary)' }}>{formatRows(dom.writeRows)}</strong>
                        </span>
                        <RatioPill read={dom.readRows} write={dom.writeRows} compact />
                        {dom.pendingDirty > 0 && (
                          <strong style={{ color: 'var(--status-amber-text)' }}>{dom.pendingDirty}脏</strong>
                        )}
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          </div>
        )}

        {/* ================================================================
            ROW 4: FULL PROJECT BATCH WORKSPACE (GROUPED / CARDS / TABLE)
            ================================================================ */}
        {totalBatches > 0 && (
          <div className="ov5-card">
            <div className="ov5-section-head">
              <div className="ov5-section-title-group">
                <span className="ov5-accent-bar" />
                <span className="ov5-section-title">迁移批次进度明细</span>
                <StatusPill tone="neutral" mono>
                  {filteredItems.length} / {allItems.length}
                </StatusPill>
                {viewMode === 'grouped' && !presentationMode && filteredGroups.length > 1 && (
                  <Button
                    size="small"
                    type="text"
                    icon={
                      allGroupsExpanded ? (
                        <ChevronsDownUp size={13} strokeWidth={1.85} />
                      ) : (
                        <ChevronsUpDown size={13} strokeWidth={1.85} />
                      )
                    }
                    onClick={toggleExpandAllGroups}
                  >
                    {allGroupsExpanded ? '全部折叠' : '全部展开'}
                  </Button>
                )}
              </div>

              {!presentationMode && (
                <Space size={8} wrap>
                  <Input
                    size="small"
                    allowClear
                    style={{ width: 240, maxWidth: '100%' }}
                    prefix={<Search size={13} strokeWidth={1.85} style={{ color: 'var(--text-subtle)' }} />}
                    placeholder="搜索批次 / 编码 / Schema / 形态..."
                    value={keyword}
                    onChange={(e) => setKeyword(e.target.value)}
                  />
                  <Segmented
                    size="small"
                    value={viewMode}
                    onChange={(v) => handleViewChange(v as OverviewViewMode)}
                    options={[
                      {
                        value: 'grouped',
                        label: (
                          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                            <Layers size={13} strokeWidth={1.85} />
                            按域分组
                          </span>
                        ),
                      },
                      {
                        value: 'cards',
                        label: (
                          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                            <LayoutGrid size={13} strokeWidth={1.85} />
                            卡片
                          </span>
                        ),
                      },
                      {
                        value: 'table',
                        label: (
                          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                            <List size={13} strokeWidth={1.85} />
                            表格
                          </span>
                        ),
                      },
                    ]}
                  />
                </Space>
              )}
            </div>

            {/* Active Filter Chips */}
            {activeChips.length > 0 && (
              <div className="ov5-filter-chips">
                <span style={{ color: 'var(--text-subtle)' }}>当前筛选：</span>
                {activeChips.map((chip) => (
                  <span key={chip.key} className="ov5-chip">
                    <span>{chip.label}</span>
                    <button type="button" className="ov5-chip-x" onClick={chip.onClear} aria-label="移除筛选">
                      <X size={12} strokeWidth={2} />
                    </button>
                  </span>
                ))}
                <Button size="small" type="link" style={{ padding: '0 4px', height: 'auto' }} onClick={resetAllFilters}>
                  重置全部
                </Button>
              </div>
            )}

            {filteredItems.length === 0 ? (
              <div
                style={{
                  padding: '32px 16px',
                  textAlign: 'center',
                  background: 'var(--bg-group)',
                  borderRadius: 10,
                  border: '1px solid var(--border-muted)',
                }}
              >
                <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)', marginBottom: 10 }}>
                  当前筛选条件下没有匹配的迁移批次
                </div>
                <Button size="small" type="primary" onClick={resetAllFilters}>
                  一键清除筛选
                </Button>
              </div>
            ) : viewMode === 'grouped' ? (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                {filteredGroups.map((g) => {
                  const collapsed = collapsedGroups.has(g.key);
                  return (
                    <div key={g.key} className="ov5-group-box">
                      <div
                        role="button"
                        tabIndex={0}
                        aria-expanded={!collapsed}
                        className={`ov5-group-head${collapsed ? ' is-collapsed' : ''}`}
                        onClick={() => toggleGroupCollapse(g.key)}
                        onKeyDown={handleActivateKey(() => toggleGroupCollapse(g.key), true)}
                      >
                        <div style={{ display: 'flex', alignItems: 'center', gap: 8, minWidth: 0, flexWrap: 'wrap' }}>
                          {collapsed ? (
                            <ChevronRight size={15} strokeWidth={2} style={{ color: 'var(--text-subtle)' }} />
                          ) : (
                            <ChevronDown size={15} strokeWidth={2} style={{ color: 'var(--text-subtle)' }} />
                          )}
                          <span
                            style={{
                              width: 8,
                              height: 8,
                              borderRadius: 999,
                              background: g.accentColor,
                              flexShrink: 0,
                            }}
                          />
                          <strong style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>{g.title}</strong>
                          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>· {g.owner}</span>
                          <StatusPill tone="neutral" mono>
                            {g.items.length} 批次
                          </StatusPill>
                          {g.pendingDirty > 0 && (
                            <StatusPill tone="amber" mono>
                              {g.pendingDirty} 脏行
                            </StatusPill>
                          )}
                        </div>

                        <div style={{ display: 'flex', alignItems: 'center', gap: 12, flexWrap: 'wrap' }}>
                          <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                            写 {formatRows(g.writeRows)} 行
                          </span>
                          <div
                            style={{
                              width: 92,
                              height: 6,
                              borderRadius: 999,
                              background: 'var(--bg-surface)',
                              border: '1px solid var(--border-muted)',
                              overflow: 'hidden',
                            }}
                          >
                            <div
                              style={{
                                width: `${g.pct}%`,
                                height: '100%',
                                background:
                                  g.pct === 100 && g.pendingDirty === 0
                                    ? 'var(--status-green)'
                                    : g.pct === 100
                                      ? 'var(--status-amber)'
                                      : 'var(--brand-primary)',
                              }}
                            />
                          </div>
                          <strong className="ov5-progress-pct mono" style={{ fontSize: 'var(--fs-xs)' }}>
                            {g.pct}%
                          </strong>
                          {!presentationMode && !g.isUngrouped && (
                            <Button
                              size="small"
                              type="link"
                              style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                              onClick={(e) => {
                                e.stopPropagation();
                                navigate(`/projects?moduleId=${encodeURIComponent(String(g.key))}`);
                              }}
                            >
                              管理本域
                            </Button>
                          )}
                        </div>
                      </div>

                      {!collapsed && (
                        <div>
                          {g.items.map((r) => {
                            const bk = classifyBucket(r);
                            const { total, done } = getEffectiveTaskCounts(r);
                            const vStatus = (r.verifyStatus || '').trim().toUpperCase();
                            const barColor =
                              bk === 'BLOCKED'
                                ? 'var(--status-red)'
                                : bk === 'RUNNING'
                                  ? 'var(--status-blue)'
                                  : bk === 'DONE_WITH_DIRTY'
                                    ? 'var(--status-amber)'
                                    : bk === 'CLEAN_DONE'
                                      ? 'var(--status-green)'
                                      : 'var(--border-strong)';
                            const openBatch = () => (r.latestRunId ? goMonitor(r) : goConfig(r));
                            return (
                              <div
                                key={String(r.projectId)}
                                className={`ov5-batch-row${presentationMode ? ' is-presentation' : ''}`}
                              >
                                <div style={{ minWidth: 0 }}>
                                  <div
                                    role="button"
                                    tabIndex={0}
                                    style={{
                                      fontWeight: 600,
                                      fontSize: 'var(--fs-sm)',
                                      color: 'var(--text-primary)',
                                      cursor: 'pointer',
                                      overflow: 'hidden',
                                      textOverflow: 'ellipsis',
                                      whiteSpace: 'nowrap',
                                    }}
                                    title={r.projectName}
                                    onClick={openBatch}
                                    onKeyDown={handleActivateKey(openBatch)}
                                  >
                                    {r.projectName}
                                  </div>
                                  <div
                                    className="mono"
                                    style={{
                                      marginTop: 4,
                                      fontSize: 'var(--fs-2xs)',
                                      color: 'var(--text-subtle)',
                                      display: 'flex',
                                      alignItems: 'center',
                                      gap: 6,
                                      flexWrap: 'wrap',
                                    }}
                                  >
                                    <span>{r.projectCode}</span>
                                    <span>·</span>
                                    <span>
                                      {r.mappedSourceTables ?? 0}→{r.mappedTargetTables ?? 0}表
                                    </span>
                                    {(r.patterns ?? []).slice(0, 3).map((pt) => (
                                      <span key={pt} className="ov5-pattern-chip">
                                        {pt}
                                      </span>
                                    ))}
                                    {(r.pendingReviewFields ?? 0) > 0 && (
                                      <span
                                        style={{
                                          padding: '0 5px',
                                          borderRadius: 4,
                                          background: 'var(--status-amber-soft)',
                                          border: '1px solid var(--status-amber-border)',
                                          color: 'var(--status-amber-text)',
                                        }}
                                      >
                                        待审 {r.pendingReviewFields}
                                      </span>
                                    )}
                                  </div>
                                </div>

                                <div>
                                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                    <div
                                      style={{
                                        flex: 1,
                                        height: 7,
                                        borderRadius: 999,
                                        background: 'var(--bg-subtle)',
                                        overflow: 'hidden',
                                      }}
                                    >
                                      <div
                                        style={{
                                          width: `${r.progressPct ?? 0}%`,
                                          height: '100%',
                                          background: barColor,
                                          borderRadius: 999,
                                        }}
                                      />
                                    </div>
                                    <strong className="ov5-progress-pct mono" style={{ fontSize: 'var(--fs-xs)' }}>
                                      {r.progressPct ?? 0}%
                                    </strong>
                                    <span
                                      className="mono"
                                      style={{
                                        fontSize: 'var(--fs-2xs)',
                                        color: 'var(--text-subtle)',
                                        whiteSpace: 'nowrap',
                                      }}
                                    >
                                      {done}/{total}
                                    </span>
                                  </div>
                                </div>

                                <div
                                  style={{
                                    display: 'flex',
                                    alignItems: 'center',
                                    gap: 8,
                                    flexWrap: 'wrap',
                                    fontSize: 'var(--fs-xs)',
                                  }}
                                >
                                  <span
                                    className="mono"
                                    style={{ color: 'var(--text-secondary)', whiteSpace: 'nowrap' }}
                                  >
                                    写 <strong style={{ color: 'var(--text-primary)' }}>{formatRows(r.writeRows)}</strong>
                                  </span>
                                  <RatioPill read={r.readRows} write={r.writeRows} compact />
                                  {renderBatchStatus(r)}
                                  {vStatus === 'PASSED' && (
                                    <Tooltip title="一致性核验已通过">
                                      <CheckCircle2 size={14} strokeWidth={2} style={{ color: 'var(--status-green)' }} />
                                    </Tooltip>
                                  )}
                                  {vStatus === 'DIFF' && (
                                    <Tooltip title="一致性核验存在差异，请前往核验页排查">
                                      <span className="ov5-verify-diff-pill">核验差异</span>
                                    </Tooltip>
                                  )}
                                  <span
                                    style={{
                                      fontSize: 'var(--fs-2xs)',
                                      color: 'var(--text-subtle)',
                                      whiteSpace: 'nowrap',
                                    }}
                                  >
                                    <LiveElapsed
                                      startTime={r.latestStartTime}
                                      endTime={r.latestEndTime}
                                      running={bk === 'RUNNING'}
                                      clockOffsetMs={serverClockOffsetMs}
                                    />
                                  </span>
                                </div>

                                {!presentationMode && (
                                  <Space size={4} style={{ justifyContent: 'flex-end' }}>
                                    {(r.pendingDirtyRows ?? 0) > 0 && (
                                      <Button
                                        size="small"
                                        danger
                                        icon={<Wrench size={12} strokeWidth={1.85} />}
                                        onClick={() => goVerify(r)}
                                      >
                                        修异常
                                      </Button>
                                    )}
                                    <Button
                                      size="small"
                                      icon={<Activity size={12} strokeWidth={1.85} />}
                                      onClick={() => goMonitor(r)}
                                    >
                                      监控
                                    </Button>
                                    <Button
                                      size="small"
                                      icon={<Settings2 size={12} strokeWidth={1.85} />}
                                      onClick={() => goConfig(r)}
                                    >
                                      配置
                                    </Button>
                                  </Space>
                                )}
                              </div>
                            );
                          })}
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            ) : viewMode === 'cards' ? (
              <div className="ov5-batch-cards-grid">
                {filteredItems.map((r) => {
                  const bk = classifyBucket(r);
                  const { total, done } = getEffectiveTaskCounts(r);
                  const vStatus = (r.verifyStatus || '').trim().toUpperCase();
                  const barColor =
                    bk === 'BLOCKED'
                      ? 'var(--status-red)'
                      : bk === 'RUNNING'
                        ? 'var(--status-blue)'
                        : bk === 'DONE_WITH_DIRTY'
                          ? 'var(--status-amber)'
                          : bk === 'CLEAN_DONE'
                            ? 'var(--status-green)'
                            : 'var(--border-strong)';
                  const openBatch = () => (r.latestRunId ? goMonitor(r) : goConfig(r));
                  return (
                    <div key={String(r.projectId)} className="ov5-batch-card">
                      <div>
                        <div style={{ display: 'flex', alignItems: 'flex-start', justifyContent: 'space-between', gap: 8 }}>
                          <div style={{ minWidth: 0 }}>
                            <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                              <span
                                style={{
                                  padding: '1px 6px',
                                  borderRadius: 4,
                                  fontSize: 'var(--fs-2xs)',
                                  fontWeight: 600,
                                  background: 'var(--brand-soft)',
                                  color: 'var(--brand-text)',
                                  border: '1px solid var(--brand-border)',
                                }}
                              >
                                {r.moduleName || '未分组'}
                              </span>
                              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                                {r.projectCode}
                              </span>
                            </div>
                            <div
                              role="button"
                              tabIndex={0}
                              className="ov5-card-title"
                              title={r.projectName}
                              style={{
                                marginTop: 6,
                                fontWeight: 700,
                                fontSize: 'var(--fs-sm)',
                                color: 'var(--text-primary)',
                                cursor: 'pointer',
                              }}
                              onClick={openBatch}
                              onKeyDown={handleActivateKey(openBatch)}
                            >
                              {r.projectName}
                            </div>
                          </div>
                          <div
                            style={{
                              flexShrink: 0,
                              display: 'flex',
                              flexDirection: 'column',
                              alignItems: 'flex-end',
                              gap: 4,
                            }}
                          >
                            {renderBatchStatus(r)}
                            {vStatus === 'DIFF' && (
                              <Tooltip title="一致性核验存在差异，请前往核验页排查">
                                <span className="ov5-verify-diff-pill">核验差异</span>
                              </Tooltip>
                            )}
                            {vStatus === 'PASSED' && (
                              <Tooltip title="一致性核验已通过">
                                <span
                                  style={{
                                    display: 'inline-flex',
                                    alignItems: 'center',
                                    gap: 3,
                                    fontSize: 'var(--fs-2xs)',
                                    color: 'var(--status-green-text)',
                                    fontWeight: 600,
                                  }}
                                >
                                  <CheckCircle2 size={12} strokeWidth={2} />
                                  已核验
                                </span>
                              </Tooltip>
                            )}
                          </div>
                        </div>

                        <div style={{ marginTop: 10, display: 'flex', alignItems: 'center', gap: 8 }}>
                          <div
                            style={{
                              flex: 1,
                              height: 7,
                              borderRadius: 999,
                              background: 'var(--bg-subtle)',
                              overflow: 'hidden',
                            }}
                          >
                            <div
                              style={{
                                width: `${r.progressPct ?? 0}%`,
                                height: '100%',
                                background: barColor,
                                borderRadius: 999,
                              }}
                            />
                          </div>
                          <strong className="ov5-progress-pct mono" style={{ fontSize: 'var(--fs-sm)' }}>
                            {r.progressPct ?? 0}%
                          </strong>
                        </div>
                      </div>

                      <div
                        style={{
                          paddingTop: 8,
                          borderTop: '1px solid var(--border-muted)',
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'space-between',
                          gap: 8,
                          fontSize: 'var(--fs-2xs)',
                          color: 'var(--text-muted)',
                        }}
                      >
                        <span
                          className="mono"
                          style={{ display: 'inline-flex', alignItems: 'center', gap: 5, flexWrap: 'wrap' }}
                        >
                          <span>
                            {done}/{total}任务
                          </span>
                          <span>·</span>
                          <span>
                            写 <strong style={{ color: 'var(--text-primary)' }}>{formatRows(r.writeRows)}</strong>
                          </span>
                          <RatioPill read={r.readRows} write={r.writeRows} compact />
                        </span>
                        {!presentationMode && (
                          <Space size={4}>
                            {(r.pendingDirtyRows ?? 0) > 0 && (
                              <Button size="small" type="link" danger style={{ padding: 0 }} onClick={() => goVerify(r)}>
                                修异常
                              </Button>
                            )}
                            <Button size="small" type="link" style={{ padding: 0 }} onClick={openBatch}>
                              进入
                            </Button>
                          </Space>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            ) : (
              <Table<BatchProgressItem>
                size="small"
                rowKey={(r) => String(r.projectId)}
                dataSource={filteredItems}
                columns={tableColumns}
                pagination={filteredItems.length > 20 ? { pageSize: 20, showSizeChanger: false } : false}
                scroll={{ x: 1284 }}
              />
            )}
          </div>
        )}
      </div>
    </div>
  );
}
