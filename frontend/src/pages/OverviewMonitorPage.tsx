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
  ChevronUp,
  FolderKanban,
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
const MAX_VISIBLE_DOMAINS = 8;
const MAX_VISIBLE_DOMAIN_BATCHES = 5;

type DetailScope = 'all' | 'attention';
type StatusBucket = 'CLEAN_DONE' | 'DONE_WITH_DIRTY' | 'RUNNING' | 'BLOCKED' | 'NOT_STARTED';
type StageKey = 'coverage' | 'review' | 'exec' | 'dirty' | 'verify';

const STATUS_META: Record<string, { label: string; tone: PillTone; pulse?: boolean }> = {
  RUNNING: { label: '运行中', tone: 'blue', pulse: true },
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
  CLEAN_DONE: '已完成',
  DONE_WITH_DIRTY: '含脏行',
  RUNNING: '运行中',
  BLOCKED: '失败阻塞',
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

function isAttentionBatch(item: BatchProgressItem): boolean {
  const bk = classifyBucket(item);
  const vStatus = (item.verifyStatus || '').trim().toUpperCase();
  return (
    bk === 'BLOCKED' ||
    bk === 'RUNNING' ||
    bk === 'DONE_WITH_DIRTY' ||
    (item.pendingDirtyRows ?? 0) > 0 ||
    vStatus === 'DIFF'
  );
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
        完成 · <span className="mono">{dirty}</span>脏行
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

function formatCompactRows(n?: number): string {
  const val = n ?? 0;
  if (val >= 100000000) {
    return `${(val / 100000000).toFixed(val >= 1000000000 ? 1 : 2)}亿`;
  }
  if (val >= 10000) {
    return `${(val / 10000).toFixed(val >= 1000000 ? 0 : 1)}万`;
  }
  return val.toLocaleString('zh-CN');
}

function getRowRatioTooltip(read?: number, write?: number): string {
  const rVal = read ?? 0;
  const wVal = write ?? 0;
  const base = `源端读取 ${formatRows(rVal)} 行，目标写入 ${formatRows(wVal)} 行`;
  if (rVal <= 0 || wVal <= 0) return base;
  const ratio = wVal / rVal;
  if (ratio >= 1.05) {
    return `${base}（×${ratio.toFixed(2)}，含 1:N 纵拆或列转多行扩展）`;
  }
  if (ratio <= 0.92) {
    return `${base}（×${ratio.toFixed(2)}，含 N:1 合表或过滤清洗归并）`;
  }
  return base;
}

function getBatchShortBadge(item: BatchProgressItem, bucket: StatusBucket): { text: string; toneCls: string } {
  if (bucket === 'BLOCKED') return { text: '失败', toneCls: 'is-blocked' };
  if (bucket === 'DONE_WITH_DIRTY') return { text: `${item.pendingDirtyRows ?? 0}脏`, toneCls: 'is-dirty' };
  if (bucket === 'RUNNING') return { text: `${item.progressPct ?? 0}%`, toneCls: 'is-running' };
  if (bucket === 'CLEAN_DONE') return { text: '100%', toneCls: 'is-clean' };
  return { text: '未开始', toneCls: 'is-idle' };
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

interface DomainBucket {
  key: string;
  mod: OverviewModuleMeta | null;
  name: string;
  owner: string;
  accentColor: string;
  isUngrouped: boolean;
  items: BatchProgressItem[];
  doneBatches: number;
  totalJobs: number;
  doneJobs: number;
  pct: number;
  readRows: number;
  writeRows: number;
  pendingDirty: number;
  blockedCount: number;
  runningCount: number;
  segClean: number;
  segDirtyDone: number;
  segRunDone: number;
  segRunRem: number;
  segBlocked: number;
}

interface CachedOverviewSnapshot {
  data: OverviewProgressPayload;
  refreshedAt: string;
  clockOffsetMs: number;
}

// Module-level SWR snapshot so revisiting OverviewMonitorPage renders instantaneously with zero spinner flash
let lastOverviewSnapshot: CachedOverviewSnapshot | null = null;

export default function OverviewMonitorPage() {
  const navigate = useNavigate();
  const [data, setData] = useState<OverviewProgressPayload | null>(() => lastOverviewSnapshot?.data ?? null);
  const [loading, setLoading] = useState<boolean>(() => lastOverviewSnapshot === null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [refreshing, setRefreshing] = useState<boolean>(false);
  const [autoRefresh, setAutoRefresh] = useState<boolean>(true);
  const [lastRefreshedAt, setLastRefreshedAt] = useState<string>(() => lastOverviewSnapshot?.refreshedAt ?? '');
  const [serverClockOffsetMs, setServerClockOffsetMs] = useState<number>(() => lastOverviewSnapshot?.clockOffsetMs ?? 0);
  const [presentationMode, setPresentationMode] = useState<boolean>(false);

  // Interactive Cross-Filtering State
  const [stageFilter, setStageFilter] = useState<StageKey | null>(null);
  const [moduleFilter, setModuleFilter] = useState<string>('ALL');
  const [batchFocusId, setBatchFocusId] = useState<string | null>(null);
  const [bucketFilter, setBucketFilter] = useState<'ALL' | StatusBucket>('ALL');
  const [detailScope, setDetailScope] = useState<DetailScope>('all');
  const [keyword, setKeyword] = useState<string>('');
  const [expandedDomains, setExpandedDomains] = useState<Set<string>>(() => new Set());
  const [showAllDomains, setShowAllDomains] = useState<boolean>(false);

  const detailSectionRef = useRef<HTMLDivElement | null>(null);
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

  const fetchOverview = useCallback(async (opts?: { silent?: boolean; forceRefresh?: boolean }) => {
    const silent = Boolean(opts?.silent);
    const forceRefresh = Boolean(opts?.forceRefresh);
    if (inFlightRef.current) {
      if (forceRefresh) {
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
      const res = await api.getOverviewBatchesProgress(forceRefresh);
      if (!mountedRef.current || controller.signal.aborted) return;
      const serverMs = parseTsMs(res?.summary?.serverTime);
      const nextOffset = serverMs !== null ? serverMs - Date.now() : (lastOverviewSnapshot?.clockOffsetMs ?? 0);
      const now = new Date();
      const refreshedAt = `${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(
        2,
        '0'
      )}:${String(now.getSeconds()).padStart(2, '0')}`;
      lastOverviewSnapshot = {
        data: res,
        refreshedAt,
        clockOffsetMs: nextOffset,
      };
      setData(res);
      setLoadError(null);
      if (serverMs !== null) {
        setServerClockOffsetMs(nextOffset);
      }
      setLastRefreshedAt(refreshedAt);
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
        void fetchOverview({ silent: false, forceRefresh: true });
      } else if (!silent && mountedRef.current) {
        setRefreshing(false);
      }
    }
  }, []);

  useEffect(() => {
    void fetchOverview({ silent: lastOverviewSnapshot !== null, forceRefresh: false });
  }, [fetchOverview]);

  const hasRunning = Boolean(data?.summary?.hasRunning);

  useEffect(() => {
    if (!autoRefresh) return;
    const intervalMs = hasRunning ? 4000 : 15000;
    const timer = window.setInterval(() => {
      if (!document.hidden) {
        void fetchOverview({ silent: true, forceRefresh: false });
      }
    }, intervalMs);
    const onVisibilityChange = () => {
      if (!document.hidden) {
        void fetchOverview({ silent: true, forceRefresh: false });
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

  // Esc exits Presentation Mode
  useEffect(() => {
    if (!presentationMode) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setPresentationMode(false);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [presentationMode]);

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

  // Reset stale module filter when no longer applicable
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

  // Mutually exclusive 5-bucket task-weighted & batch-count aggregates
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

  // Build Business Domain Buckets in O(M + B)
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
      let blockedCount = 0;
      let runningCount = 0;
      let doneBatches = 0;

      for (const it of ordered) {
        readRows += it.readRows ?? 0;
        writeRows += it.writeRows ?? 0;
        pendingDirty += it.pendingDirtyRows ?? 0;
        const bk = classifyBucket(it);
        if (bk === 'BLOCKED') blockedCount++;
        if (bk === 'RUNNING') runningCount++;
        if (bk === 'CLEAN_DONE' || bk === 'DONE_WITH_DIRTY') doneBatches++;
      }

      const segs = computeTaskWeightedSegments(ordered);

      return {
        key,
        mod,
        name,
        owner,
        accentColor: isUngrouped ? 'var(--text-subtle)' : colorMeta.hex,
        isUngrouped,
        items: ordered,
        doneBatches,
        totalJobs: segs.totalJobs,
        doneJobs: segs.doneJobs,
        pct: segs.pct,
        readRows,
        writeRows,
        pendingDirty,
        blockedCount,
        runningCount,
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

  const domainColorById = useMemo(() => {
    const map = new Map<string, string>();
    for (const dom of domainBuckets) map.set(dom.key, dom.accentColor);
    return map;
  }, [domainBuckets]);

  // Compact 5-Stage Governance Strip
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

    const totalFields = summary?.totalFieldMappings ?? 0;
    const pendingRev = summary?.pendingReviewFields ?? 0;
    const confirmedFields = Math.max(0, totalFields - pendingRev);
    const revPct =
      totalFields === 0
        ? 0
        : pendingRev > 0
          ? Math.min(99, Math.floor((confirmedFields * 100) / totalFields))
          : 100;

    const execPct = summary?.overallProgressPct ?? 0;

    const totalRead = summary?.totalReadRows ?? 0;
    const pendingDirty = summary?.totalPendingDirtyRows ?? 0;
    let dirtyPct = 0;
    let dirtyTip = '待执行';
    let dirtyTone: 'green' | 'amber' | 'neutral' = 'neutral';
    if (totalRead === 0 && pendingDirty === 0) {
      dirtyPct = 0;
      dirtyTip = '尚无读取数据';
      dirtyTone = 'neutral';
    } else if (totalRead === 0 && pendingDirty > 0) {
      dirtyPct = 0;
      dirtyTip = `${formatRows(pendingDirty)} 条脏行待修复`;
      dirtyTone = 'amber';
    } else if (pendingDirty > 0) {
      const rawCleanRate = Math.max(0, ((totalRead - pendingDirty) / totalRead) * 100);
      dirtyPct = Math.min(99, Math.floor(rawCleanRate));
      dirtyTip = `${formatRows(pendingDirty)} 条脏行待二分修复（净入库率 ${
        rawCleanRate >= 99.995 ? '99.99%' : `${rawCleanRate.toFixed(2)}%`
      }）`;
      dirtyTone = 'amber';
    } else {
      dirtyPct = 100;
      dirtyTip = '0 条脏行，净入库率 100%';
      dirtyTone = 'green';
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
        title: '建批覆盖',
        pct: covPct,
        tip: `${metrics.configuredBatches}/${totalBatches} 批次已配任务（${totalSrcTables}→${totalTgtTables} 表）`,
        tone: covPct === 100 && totalBatches > 0 ? 'green' : 'brand',
      },
      {
        key: 'review' as StageKey,
        step: '02',
        title: '字段审阅',
        pct: revPct,
        tip:
          totalFields === 0
            ? '暂未配置字段映射'
            : pendingRev > 0
              ? `${pendingRev} 列待人工确认（共 ${totalFields} 列）`
              : `全部 ${totalFields} 列映射已确认`,
        tone: totalFields === 0 ? 'neutral' : pendingRev === 0 ? 'green' : 'amber',
      },
      {
        key: 'exec' as StageKey,
        step: '03',
        title: '迁移执行',
        pct: execPct,
        tip:
          metrics.bBlocked > 0
            ? `${metrics.bClean + metrics.bDirtyDone}/${totalBatches} 批完结 · ${metrics.bBlocked} 批阻塞 · ${metrics.bRunning} 运行中`
            : `${metrics.bClean + metrics.bDirtyDone}/${totalBatches} 批完结（${summary?.completedJobs ?? 0}/${
                summary?.totalEnabledJobs ?? 0
              } 任务）`,
        tone:
          metrics.bBlocked > 0
            ? 'red'
            : metrics.bRunning > 0
              ? 'blue'
              : execPct === 100 && totalBatches > 0
                ? 'green'
                : 'brand',
      },
      {
        key: 'dirty' as StageKey,
        step: '04',
        title: '脏行清零',
        pct: dirtyPct,
        tip: dirtyTip,
        tone: dirtyTone,
      },
      {
        key: 'verify' as StageKey,
        step: '05',
        title: '核验验收',
        pct: verifyPct,
        tip:
          metrics.diffVerifyBatches > 0
            ? `${metrics.verifiedBatches}/${totalBatches} 批通过，${metrics.diffVerifyBatches} 批存在核验差异`
            : `${metrics.verifiedBatches}/${totalBatches} 批次一致性核验通过`,
        tone:
          metrics.diffVerifyBatches > 0
            ? 'amber'
            : verifyPct === 100 && totalBatches > 0
              ? 'green'
              : 'brand',
      },
    ];
  }, [allItems.length, summary, metrics]);

  const scrollToDetail = useCallback(() => {
    detailSectionRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  }, []);

  // Clicking a batch item focuses it in the detail table (auto-clears conflicting filters)
  const handleFocusBatchItem = useCallback(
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
      if (detailScope === 'attention' && !isAttentionBatch(item)) {
        setDetailScope('all');
      }
      if (keyword.trim() && !matchesKeyword(item, keyword, moduleMetaById)) {
        setKeyword('');
      }
      scrollToDetail();
    },
    [batchFocusId, moduleFilter, stageFilter, bucketFilter, detailScope, keyword, moduleMetaById, scrollToDetail]
  );

  const toggleDomainExpand = useCallback((domainKey: string) => {
    setExpandedDomains((prev) => {
      const next = new Set(prev);
      if (next.has(domainKey)) next.delete(domainKey);
      else next.add(domainKey);
      return next;
    });
  }, []);

  const handleQuickFilterIssues = useCallback(() => {
    setBatchFocusId(null);
    setModuleFilter('ALL');
    setBucketFilter('ALL');
    if (metrics.bBlocked > 0 || (summary?.totalPendingDirtyRows ?? 0) > 0 || metrics.diffVerifyBatches > 0) {
      setStageFilter(null);
      setDetailScope('attention');
    } else if ((summary?.pendingReviewFields ?? 0) > 0) {
      setDetailScope('all');
      setStageFilter('review');
    } else {
      return;
    }
    scrollToDetail();
  }, [metrics.bBlocked, metrics.diffVerifyBatches, summary?.totalPendingDirtyRows, summary?.pendingReviewFields, scrollToDetail]);

  const resetAllFilters = useCallback(() => {
    setStageFilter(null);
    setModuleFilter('ALL');
    setBatchFocusId(null);
    setBucketFilter('ALL');
    setDetailScope('all');
    setKeyword('');
  }, []);

  // Filtered & consistently sorted items for Detail Table
  const filteredItems = useMemo(() => {
    const matched = allItems.filter((item) => {
      if (batchFocusId && String(item.projectId) !== batchFocusId) return false;
      const itemModId = normalizeId(item.moduleId);
      if (moduleFilter === UNGROUPED_KEY && itemModId !== null) return false;
      if (moduleFilter !== 'ALL' && moduleFilter !== UNGROUPED_KEY && itemModId !== moduleFilter) return false;
      if (bucketFilter !== 'ALL' && classifyBucket(item) !== bucketFilter) return false;
      if (stageFilter && !matchesStageFilter(item, stageFilter)) return false;
      if (detailScope === 'attention' && !isAttentionBatch(item)) return false;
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
  }, [allItems, batchFocusId, moduleFilter, bucketFilter, stageFilter, detailScope, keyword, moduleMetaById, domainOrderIndex]);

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
        label: `聚焦批次：${b?.projectName || b?.projectCode || batchFocusId}`,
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
    if (detailScope === 'attention') {
      chips.push({
        key: 'scope',
        label: '范围：仅看异常与运行',
        onClear: () => setDetailScope('all'),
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
  }, [stageFilter, governanceStages, moduleFilter, domainBuckets, batchFocusId, allItems, bucketFilter, detailScope, keyword]);

  // Clean 5-Column Detail Table
  const tableColumns = useMemo<ColumnsType<BatchProgressItem>>(() => {
    const nowrapHeader = () => ({ style: { whiteSpace: 'nowrap' as const } });
    const cols: ColumnsType<BatchProgressItem> = [
      {
        title: '批次名称 / 所属业务域',
        key: 'name',
        width: 310,
        onHeaderCell: nowrapHeader,
        render: (_, r) => {
          const openBatch = () => (r.latestRunId ? goMonitor(r) : goConfig(r));
          const domKey = normalizeId(r.moduleId) ?? UNGROUPED_KEY;
          const dotColor = domainColorById.get(domKey) || 'var(--text-subtle)';
          return (
            <div style={{ minWidth: 0 }}>
              <div
                role="button"
                tabIndex={0}
                title={`${r.projectName}${r.projectCode ? ` (${r.projectCode})` : ''}`}
                className="ov5-table-name"
                onClick={openBatch}
                onKeyDown={handleActivateKey(openBatch)}
              >
                {r.projectName}
              </div>
              <div className="ov5-table-sub">
                <span className="ov5-mini-dot" style={{ background: dotColor }} />
                <span className="ov5-table-domain">{r.moduleName || '未分组批次'}</span>
                <span>·</span>
                <span className="mono">
                  {r.mappedSourceTables ?? 0}→{r.mappedTargetTables ?? 0}表
                </span>
                {(r.pendingReviewFields ?? 0) > 0 && (
                  <span className="ov5-review-tag mono">待审 {r.pendingReviewFields}</span>
                )}
              </div>
            </div>
          );
        },
      },
      {
        title: '执行进度',
        key: 'progress',
        width: 210,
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
                <div className="ov5-table-bar-track">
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
        title: '写入行数',
        key: 'rows',
        align: 'right',
        width: 155,
        onHeaderCell: nowrapHeader,
        sorter: (a, b) => (a.writeRows ?? 0) - (b.writeRows ?? 0),
        render: (_, r) => (
          <Tooltip title={getRowRatioTooltip(r.readRows, r.writeRows)}>
            <div className="mono" style={{ textAlign: 'right', cursor: 'help' }}>
              <div style={{ fontWeight: 600, color: 'var(--text-primary)', fontSize: 'var(--fs-xs)' }}>
                {formatRows(r.writeRows)}
              </div>
              <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                读 {formatCompactRows(r.readRows)}
              </div>
            </div>
          </Tooltip>
        ),
      },
      {
        title: '状态 / 核验',
        key: 'status',
        width: 205,
        onHeaderCell: nowrapHeader,
        render: (_, r) => {
          const vStatus = (r.verifyStatus || '').trim().toUpperCase();
          return (
            <Space size={6} wrap>
              {renderBatchStatus(r)}
              {vStatus === 'PASSED' && (
                <span className="ov5-verify-passed">
                  <CheckCircle2 size={12} strokeWidth={2.2} />
                  已核验
                </span>
              )}
              {vStatus === 'DIFF' && (
                <Tooltip title="一致性核验存在差异，请前往核验页排查">
                  <span className="ov5-verify-diff-pill">核验差异</span>
                </Tooltip>
              )}
              {vStatus !== 'PASSED' && vStatus !== 'DIFF' && (
                <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>待核验</span>
              )}
            </Space>
          );
        },
      },
    ];

    if (!presentationMode) {
      cols.push({
        title: '快捷操作',
        key: 'actions',
        align: 'right',
        fixed: 'right',
        width: 210,
        onHeaderCell: nowrapHeader,
        render: (_, r) => {
          const bk = classifyBucket(r);
          const hasIssue = (r.pendingDirtyRows ?? 0) > 0 || bk === 'BLOCKED';
          return (
            <Space size={2}>
              {hasIssue && (
                <Button
                  size="small"
                  danger
                  type="text"
                  icon={<Wrench size={13} strokeWidth={1.85} />}
                  onClick={() => ((r.pendingDirtyRows ?? 0) > 0 ? goVerify(r) : goMonitor(r))}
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
          );
        },
      });
    }

    return cols;
  }, [domainColorById, goConfig, goMonitor, goVerify, presentationMode, serverClockOffsetMs]);

  const focusedDomainKey = useMemo(() => {
    if (batchFocusId) {
      const target = allItems.find((i) => String(i.projectId) === batchFocusId);
      if (target) return normalizeId(target.moduleId) ?? UNGROUPED_KEY;
    }
    if (moduleFilter !== 'ALL') return moduleFilter;
    return null;
  }, [batchFocusId, allItems, moduleFilter]);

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
                <Button
                  type="primary"
                  loading={refreshing}
                  onClick={() => void fetchOverview({ silent: false, forceRefresh: true })}
                >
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
  const hasAnyBlockerOrIssue =
    metrics.bBlocked > 0 || totalPendingDirty > 0 || metrics.diffVerifyBatches > 0 || totalPendingReviews > 0;

  const hasOverflowDomains = domainBuckets.length > MAX_VISIBLE_DOMAINS;
  const focusedDomainInOverflow =
    hasOverflowDomains &&
    focusedDomainKey !== null &&
    (domainOrderIndex.get(focusedDomainKey) ?? -1) >= MAX_VISIBLE_DOMAINS;

  const isDomainsExpanded = !hasOverflowDomains || showAllDomains || focusedDomainInOverflow;
  const visibleDomainBuckets = isDomainsExpanded
    ? domainBuckets
    : domainBuckets.slice(0, MAX_VISIBLE_DOMAINS);
  const hiddenDomainBuckets = isDomainsExpanded
    ? []
    : domainBuckets.slice(MAX_VISIBLE_DOMAINS);
  const hiddenIssueDomainCount = hiddenDomainBuckets.filter(
    (d) => d.blockedCount > 0 || d.pendingDirty > 0
  ).length;
  const hiddenRunningDomainCount = hiddenDomainBuckets.filter((d) => d.runningCount > 0).length;

  const handleToggleAllDomains = () => {
    if (isDomainsExpanded) {
      setShowAllDomains(false);
      if (focusedDomainInOverflow) {
        setBatchFocusId(null);
        setModuleFilter('ALL');
      }
    } else {
      setShowAllDomains(true);
    }
  };

  const domainGridClass =
    visibleDomainBuckets.length <= 1
      ? 'ov5-domain-grid is-cols-1'
      : visibleDomainBuckets.length === 2
        ? 'ov5-domain-grid is-cols-2'
        : visibleDomainBuckets.length === 3
          ? 'ov5-domain-grid is-cols-3'
          : 'ov5-domain-grid';

  return (
    <div className={`ov5-root${presentationMode ? ' is-presentation' : ''}`}>
      <div className="ov5-inner">
        {/* ================================================================
            COMPACT HEADER
            ================================================================ */}
        <div className="ov5-header">
          <div className="ov5-header-left">
            <h1 className="ov5-title">迁移总览监控</h1>

            {summary?.primarySourceDbType && summary?.primaryTargetDbType && (
              <Tooltip
                title={`主迁移链路：${summary.primarySourceDsName || summary.primarySourceDbType} (${
                  summary.primarySourceSchema || '-'
                }${
                  (summary.distinctSourceSchemaCount ?? 0) > 1
                    ? ` +${(summary.distinctSourceSchemaCount ?? 1) - 1}`
                    : ''
                }) → ${summary.primaryTargetDsName || summary.primaryTargetDbType} (${
                  summary.primaryTargetSchema || '-'
                }${
                  (summary.distinctTargetSchemaCount ?? 0) > 1
                    ? ` +${(summary.distinctTargetSchemaCount ?? 1) - 1}`
                    : ''
                })`}
              >
                <div className="ov5-arch-crest">
                  <span className="ov5-arch-tag is-src mono">{summary.primarySourceDbType}</span>
                  <ArrowRight size={13} strokeWidth={2} style={{ color: 'var(--brand-primary)', flexShrink: 0 }} />
                  <span className="ov5-arch-tag is-tgt mono">{summary.primaryTargetDbType}</span>
                </div>
              </Tooltip>
            )}

            {metrics.bRunning > 0 ? (
              <StatusPill tone="blue" dot pulse>
                <span className="mono">{metrics.bRunning}</span> 批运行中 ·{' '}
                <span className="mono">{Math.round(totalTps).toLocaleString('zh-CN')}</span> 行/s
              </StatusPill>
            ) : metrics.bBlocked > 0 ? (
              <StatusPill tone="red" dot>
                <span className="mono">{metrics.bBlocked}</span> 批次阻塞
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
                  <span>自动刷新</span>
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
                  onClick={() => void fetchOverview({ silent: false, forceRefresh: true })}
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
                  汇报演示态 · Esc 退出
                </StatusPill>
                <Button
                  size="small"
                  icon={<RefreshCw size={13} strokeWidth={1.85} />}
                  loading={refreshing}
                  onClick={() => void fetchOverview({ silent: false, forceRefresh: true })}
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
                    : '尚未创建迁移批次，前往「迁移批次管理」新建首个迁移项目后即可在此查看全流程总览'}
                </span>
              }
            >
              <Button type="primary" onClick={() => navigate('/projects')}>
                前往创建迁移批次
              </Button>
            </Empty>
          </div>
        )}

        {/* ================================================================
            LAYER 1: UNIFIED OVERVIEW HERO + COMPACT SINGLE-LINE 5-STAGE STRIP
            ================================================================ */}
        {totalBatches > 0 && (
          <div className="ov5-card is-flush">
            <div className="ov5-hero-wrap">
              <div className="ov5-hero-grid">
                <div className="ov5-hero-progress">
                  <div className="ov5-hero-top">
                    <span className="ov5-hero-pct mono">{overallPct}%</span>
                    <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 600, color: 'var(--text-secondary)' }}>
                      整体迁移进度
                    </span>
                    <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                      {summary?.completedJobs ?? 0} / {summary?.totalEnabledJobs ?? 0} 任务
                    </span>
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
                    <div className="ov5-mini-kpi-label">批次完成</div>
                    <div className="ov5-mini-kpi-val mono">
                      {metrics.bClean + metrics.bDirtyDone}
                      <span className="ov5-mini-kpi-denom"> / {totalBatches}</span>
                    </div>
                    <div className="ov5-mini-kpi-sub">
                      {totalModules > 0 ? (
                        <>
                          <span className="mono">{totalModules}</span> 个业务域 ·{' '}
                          <span className="mono">{completedModules}</span> 个完结
                        </>
                      ) : (
                        '独立迁移批次'
                      )}
                    </div>
                  </div>

                  <div className="ov5-mini-kpi">
                    <div className="ov5-mini-kpi-label">表迁移规模</div>
                    <div className="ov5-mini-kpi-val mono">
                      {summary?.totalMappedSourceTables ?? 0} → {summary?.totalMappedTargetTables ?? 0}
                    </div>
                    <div className="ov5-mini-kpi-sub">
                      一致性已核验 <span className="mono">{metrics.verifiedBatches}</span> 批
                    </div>
                  </div>

                  <Tooltip title={getRowRatioTooltip(totalRead, totalWrite)}>
                    <div className="ov5-mini-kpi" style={{ cursor: 'help' }}>
                      <div className="ov5-mini-kpi-label">累计写入行数</div>
                      <div className="ov5-mini-kpi-val mono" style={{ color: 'var(--brand-text)' }}>
                        {formatCompactRows(totalWrite)}
                      </div>
                      <div className="ov5-mini-kpi-sub mono">源读 {formatCompactRows(totalRead)}</div>
                    </div>
                  </Tooltip>

                  <button
                    type="button"
                    className={`ov5-mini-kpi is-action${
                      metrics.bBlocked > 0
                        ? ' is-danger'
                        : totalPendingDirty > 0 || metrics.diffVerifyBatches > 0
                          ? ' is-warn'
                          : ''
                    }`}
                    disabled={!hasAnyBlockerOrIssue}
                    onClick={handleQuickFilterIssues}
                  >
                    <div className="ov5-mini-kpi-head">
                      <span
                        className="ov5-mini-kpi-label"
                        style={{
                          color:
                            metrics.bBlocked > 0
                              ? 'var(--status-red-text)'
                              : totalPendingDirty > 0 || metrics.diffVerifyBatches > 0
                                ? 'var(--status-amber-text)'
                                : undefined,
                        }}
                      >
                        待处理卡点
                      </span>
                      {hasAnyBlockerOrIssue && <span className="ov5-mini-kpi-cta">点击筛选</span>}
                    </div>
                    <div
                      className="ov5-mini-kpi-val mono"
                      style={{
                        color:
                          metrics.bBlocked > 0
                            ? 'var(--status-red-text)'
                            : totalPendingDirty > 0 || metrics.diffVerifyBatches > 0
                              ? 'var(--status-amber-text)'
                              : totalPendingReviews > 0
                                ? 'var(--brand-text)'
                                : 'var(--status-green-text)',
                      }}
                    >
                      {metrics.bBlocked > 0 && totalPendingDirty > 0
                        ? `${metrics.bBlocked}阻 · ${formatCompactRows(totalPendingDirty)}脏`
                        : metrics.bBlocked > 0
                          ? `${metrics.bBlocked} 批次阻塞`
                          : totalPendingDirty > 0
                            ? `${formatRows(totalPendingDirty)} 脏行`
                            : metrics.diffVerifyBatches > 0
                              ? `${metrics.diffVerifyBatches} 批核验差异`
                              : totalPendingReviews > 0
                                ? `${totalPendingReviews} 列待审`
                                : '全部正常'}
                    </div>
                    <div className="ov5-mini-kpi-sub">
                      {hasAnyBlockerOrIssue ? (
                        <>
                          待人工审阅 <span className="mono">{totalPendingReviews}</span> 字段
                        </>
                      ) : (
                        '0 阻塞 · 0 脏行 · 0 待审'
                      )}
                    </div>
                  </button>
                </div>
              </div>
            </div>

            {/* Compact Single-Line 5-Stage Governance Strip (Plan A) */}
            <div className="ov5-stage-strip">
              <span className="ov5-stage-strip-label">交付五关</span>
              <div className="ov5-stage-strip-items">
                {governanceStages.map((st, idx) => {
                  const active = stageFilter === st.key;
                  return (
                    <React.Fragment key={st.key}>
                      <Tooltip title={`${st.tip}（点击筛出对应待办批次）`}>
                        <button
                          type="button"
                          className={`ov5-stage-pill${active ? ' is-active' : ''}`}
                          onClick={() => {
                            setBatchFocusId(null);
                            setStageFilter(active ? null : st.key);
                          }}
                        >
                          <span className="ov5-stage-pill-step mono">{st.step}</span>
                          <span className="ov5-stage-pill-name">{st.title}</span>
                          <span className={`ov5-stage-pill-pct mono is-${st.tone}`}>{st.pct}%</span>
                        </button>
                      </Tooltip>
                      {idx < governanceStages.length - 1 && (
                        <span className="ov5-stage-arrow" aria-hidden="true">
                          →
                        </span>
                      )}
                    </React.Fragment>
                  );
                })}
              </div>
              {stageFilter && (
                <button
                  type="button"
                  className="ov5-link-btn ov5-stage-clear"
                  onClick={() => setStageFilter(null)}
                >
                  取消关卡筛选
                </button>
              )}
            </div>
          </div>
        )}

        {/* ================================================================
            LAYER 2: BUSINESS DOMAIN OVERVIEW (CHINESE BATCH LIST ITEMS)
            ================================================================ */}
        {(totalBatches > 0 || domainBuckets.length > 0) && (
          <div className="ov5-card">
            <div className="ov5-section-head">
              <div className="ov5-section-title-group">
                <span className="ov5-accent-bar" />
                <span className="ov5-section-title">业务域进度总览</span>
                {hasOverflowDomains && (
                  <StatusPill tone="neutral" mono>
                    {isDomainsExpanded
                      ? `共 ${domainBuckets.length} 个`
                      : `已显 ${MAX_VISIBLE_DOMAINS} / ${domainBuckets.length}`}
                  </StatusPill>
                )}
                <span className="ov5-section-hint">悬停批次查看编码与读写详情，点击批次定位下方明细</span>
              </div>

              <div className="ov5-legend-items">
                <span className="ov5-legend-item">
                  <span className="ov5-legend-dot" style={{ background: 'var(--status-green)' }} />
                  已完成
                </span>
                <span className="ov5-legend-item">
                  <span className="ov5-legend-dot" style={{ background: 'var(--status-blue)' }} />
                  运行中
                </span>
                <span className="ov5-legend-item">
                  <span className="ov5-legend-dot" style={{ background: 'var(--status-amber)' }} />
                  含脏行
                </span>
                <span className="ov5-legend-item">
                  <span className="ov5-legend-dot" style={{ background: 'var(--status-red)' }} />
                  失败阻塞
                </span>
                <span className="ov5-legend-item">
                  <span className="ov5-legend-dot" style={{ background: 'var(--border-strong)' }} />
                  未开始
                </span>
              </div>
            </div>

            <div className={domainGridClass}>
              {visibleDomainBuckets.map((dom) => {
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
                            <span className="ov5-domain-dot" style={{ background: dom.accentColor }} />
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

                const hasFocusedInside =
                  batchFocusId !== null && dom.items.some((it) => String(it.projectId) === batchFocusId);
                const isExpanded = expandedDomains.has(dom.key) || hasFocusedInside;
                const visibleItems = isExpanded ? dom.items : dom.items.slice(0, MAX_VISIBLE_DOMAIN_BATCHES);
                const hiddenCount = Math.max(0, dom.items.length - MAX_VISIBLE_DOMAIN_BATCHES);

                return (
                  <div
                    key={dom.key}
                    className={`ov5-domain-card${dom.isUngrouped ? ' is-dashed' : ''}${
                      isSelected ? ' is-selected' : ''
                    }`}
                  >
                    <div>
                      <div
                        role="button"
                        tabIndex={0}
                        aria-pressed={isSelected}
                        title="点击筛选本业务域"
                        className="ov5-domain-head"
                        onClick={toggleSelectDomain}
                        onKeyDown={handleActivateKey(toggleSelectDomain)}
                      >
                        <div className="ov5-domain-head-top">
                          <div style={{ minWidth: 0 }}>
                            <div className="ov5-domain-name-row">
                              <span className="ov5-domain-dot" style={{ background: dom.accentColor }} />
                              <span className="ov5-domain-name" title={dom.name}>
                                {dom.name}
                              </span>
                            </div>
                            <div className="ov5-domain-sub">
                              <span title={dom.owner}>{dom.owner}</span>
                              <span>·</span>
                              <span className="mono">
                                {dom.doneBatches}/{dom.items.length} 批次完结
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

                      {/* Chinese Batch Items List */}
                      <div className="ov5-batch-list">
                        {visibleItems.map((item) => {
                          const bk = classifyBucket(item);
                          const badge = getBatchShortBadge(item, bk);
                          const itemId = String(item.projectId);
                          const focused = batchFocusId === itemId;
                          const dimmed =
                            (stageFilter !== null && !matchesStageFilter(item, stageFilter)) ||
                            (bucketFilter !== 'ALL' && bk !== bucketFilter);
                          const { total, done } = getEffectiveTaskCounts(item);
                          const vStatus = (item.verifyStatus || '').trim().toUpperCase();
                          const dotColor =
                            bk === 'CLEAN_DONE'
                              ? 'var(--status-green)'
                              : bk === 'DONE_WITH_DIRTY'
                                ? 'var(--status-amber)'
                                : bk === 'RUNNING'
                                  ? 'var(--status-blue)'
                                  : bk === 'BLOCKED'
                                    ? 'var(--status-red)'
                                    : 'var(--border-strong)';

                          return (
                            <Tooltip
                              key={itemId}
                              mouseEnterDelay={0.12}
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
                                  <div className="ov5-tile-tip-head">
                                    <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                                      {item.projectCode}
                                    </span>
                                    {renderBatchStatus(item)}
                                  </div>
                                  <div style={{ fontWeight: 700, color: 'var(--text-primary)', marginBottom: 6 }}>
                                    {item.projectName}
                                  </div>
                                  <div className="ov5-tile-tip-body">
                                    <div className="ov5-tile-tip-row">
                                      <span style={{ color: 'var(--text-muted)' }}>任务进度</span>
                                      <strong className="mono">
                                        {item.progressPct ?? 0}% ({done}/{total})
                                      </strong>
                                    </div>
                                    <div className="ov5-tile-tip-row">
                                      <span style={{ color: 'var(--text-muted)' }}>表重构形态</span>
                                      <strong className="mono">
                                        {item.mappedSourceTables ?? 0}→{item.mappedTargetTables ?? 0} 表
                                        {(item.patterns ?? []).length > 0 ? ` · ${item.patterns!.join('/')}` : ''}
                                      </strong>
                                    </div>
                                    <div className="ov5-tile-tip-row">
                                      <span style={{ color: 'var(--text-muted)' }}>读写规模</span>
                                      <strong className="mono">
                                        {formatCompactRows(item.readRows)} → {formatCompactRows(item.writeRows)}
                                      </strong>
                                    </div>
                                    <div className="ov5-tile-tip-row">
                                      <span style={{ color: 'var(--text-muted)' }}>质量与核验</span>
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
                                className={`ov5-batch-item${
                                  bk === 'BLOCKED'
                                    ? ' is-blocked'
                                    : bk === 'DONE_WITH_DIRTY'
                                      ? ' is-dirty'
                                      : ''
                                }${focused ? ' is-focused' : ''}${dimmed ? ' is-dimmed' : ''}`}
                                onClick={() => handleFocusBatchItem(item)}
                              >
                                <span className="ov5-batch-item-left">
                                  <span
                                    className={`ov5-batch-item-dot${bk === 'RUNNING' ? ' is-pulse' : ''}`}
                                    style={{ background: dotColor }}
                                  />
                                  <span className="ov5-batch-item-name">{item.projectName}</span>
                                </span>
                                <span className={`ov5-batch-item-badge mono ${badge.toneCls}`}>
                                  {badge.text}
                                </span>
                              </button>
                            </Tooltip>
                          );
                        })}

                        {hiddenCount > 0 && (
                          <button
                            type="button"
                            className="ov5-domain-more-btn"
                            onClick={() => toggleDomainExpand(dom.key)}
                          >
                            {isExpanded ? '收起部分批次' : `展开其余 ${hiddenCount} 个批次`}
                          </button>
                        )}
                      </div>
                    </div>

                    <div className="ov5-domain-foot">
                      <span className="mono">
                        写 <strong style={{ color: 'var(--text-secondary)' }}>{formatCompactRows(dom.writeRows)}</strong> 行
                      </span>
                      <div className="ov5-domain-foot-status">
                        {dom.blockedCount > 0 && (
                          <span className="ov5-foot-badge is-danger mono">{dom.blockedCount} 阻塞</span>
                        )}
                        {dom.pendingDirty > 0 && (
                          <span className="ov5-foot-badge is-warn mono">{dom.pendingDirty} 脏行</span>
                        )}
                        {dom.blockedCount === 0 && dom.pendingDirty === 0 && (
                          <span style={{ color: 'var(--status-green-text)' }}>运行正常</span>
                        )}
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>

            {hasOverflowDomains && (
              <div className="ov5-domain-collapse-bar">
                <button
                  type="button"
                  className="ov5-domain-collapse-btn"
                  onClick={handleToggleAllDomains}
                >
                  {isDomainsExpanded ? (
                    <>
                      <ChevronUp size={14} strokeWidth={2} />
                      <span>收起业务域，仅看前 {MAX_VISIBLE_DOMAINS} 个</span>
                    </>
                  ) : (
                    <>
                      <ChevronDown size={14} strokeWidth={2} />
                      <span>展开其余 {hiddenDomainBuckets.length} 个业务域</span>
                      {hiddenIssueDomainCount > 0 && (
                        <span className="ov5-foot-badge is-danger mono">
                          含 {hiddenIssueDomainCount} 个异常域
                        </span>
                      )}
                      {hiddenRunningDomainCount > 0 && (
                        <span className="ov5-foot-badge is-info mono">
                          {hiddenRunningDomainCount} 个运行中
                        </span>
                      )}
                    </>
                  )}
                </button>
              </div>
            )}
          </div>
        )}

        {/* ================================================================
            LAYER 3: CLEAN 5-COLUMN BATCH DETAIL TABLE
            ================================================================ */}
        {totalBatches > 0 && (
          <div ref={detailSectionRef} className="ov5-card">
            <div className="ov5-section-head">
              <div className="ov5-section-title-group">
                <span className="ov5-accent-bar" />
                <span className="ov5-section-title">批次迁移明细</span>
                <StatusPill tone="neutral" mono>
                  {filteredItems.length} / {allItems.length}
                </StatusPill>
              </div>

              {!presentationMode && (
                <Space size={8} wrap>
                  <Segmented
                    size="small"
                    value={detailScope}
                    onChange={(v) => {
                      setBatchFocusId(null);
                      setDetailScope(v as DetailScope);
                    }}
                    options={[
                      { value: 'all', label: '全部批次' },
                      { value: 'attention', label: '仅看异常与运行' },
                    ]}
                  />
                  <Input
                    size="small"
                    allowClear
                    style={{ width: 230, maxWidth: '100%' }}
                    prefix={<Search size={13} strokeWidth={1.85} style={{ color: 'var(--text-subtle)' }} />}
                    placeholder="搜索批次名称或编码..."
                    value={keyword}
                    onChange={(e) => setKeyword(e.target.value)}
                  />
                </Space>
              )}
            </div>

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
              <div className="ov5-empty-filter">
                <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)', marginBottom: 10 }}>
                  当前筛选条件下没有匹配的迁移批次
                </div>
                <Button size="small" type="primary" onClick={resetAllFilters}>
                  一键清除筛选
                </Button>
              </div>
            ) : (
              <Table<BatchProgressItem>
                size="small"
                rowKey={(r) => String(r.projectId)}
                rowClassName={(r) => (batchFocusId === String(r.projectId) ? 'ov5-table-row-focused' : '')}
                dataSource={filteredItems}
                columns={tableColumns}
                pagination={filteredItems.length > 20 ? { pageSize: 20, showSizeChanger: false } : false}
                scroll={{ x: 960 }}
              />
            )}
          </div>
        )}
      </div>
    </div>
  );
}
