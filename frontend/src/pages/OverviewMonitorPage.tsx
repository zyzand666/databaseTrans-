import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Button,
  Card,
  Col,
  Empty,
  Input,
  Progress,
  Row,
  Segmented,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  ChevronRight,
  ChevronsDownUp,
  ChevronsUpDown,
  Clock,
  ExternalLink,
  FolderKanban,
  Layers,
  LayoutGrid,
  List,
  RefreshCw,
  Search,
  Settings2,
  Wrench,
  Zap,
} from 'lucide-react';
import { api } from '../api/client';
import type { BatchProgressItem, OverviewModuleMeta, OverviewProgressPayload } from '../types/migrator';
import { KpiCard, PageHeader, StatusPill, type PillTone } from '../components/ui/GeistUI';
import { getModuleColorMeta } from '../components/modules/moduleColors';
import '../styles/modules.css';

const GEIST_PROGRESS_TOKENS = {
  amber: 'var(--status-amber)',
  blue: 'var(--status-blue)',
  green: 'var(--status-green)',
  red: 'var(--status-red)',
  primary: 'var(--brand-primary)',
  muted: 'var(--text-subtle)',
  trail: 'var(--bg-subtle)',
  blueBorder: 'var(--status-blue-border)',
  redBorder: 'var(--status-red-border)',
} as const;

const UNGROUPED_KEY = 'UNGROUPED';
const VIEW_MODE_STORAGE_KEY = 'dbm.overview.viewMode';

type OverviewViewMode = 'grouped' | 'table' | 'cards';

const STATUS_META: Record<string, { label: string; tone: PillTone; pulse?: boolean }> = {
  RUNNING: { label: '执行中', tone: 'blue', pulse: true },
  PENDING: { label: '排队中', tone: 'blue', pulse: true },
  SUCCESS: { label: '已完成', tone: 'green' },
  PAUSED: { label: '已暂停', tone: 'amber' },
  PARTIAL_FAIL: { label: '部分失败', tone: 'amber' },
  FAILED: { label: '执行失败', tone: 'red' },
  FUSED: { label: '异常熔断', tone: 'red' },
  CANCELLED: { label: '已取消', tone: 'neutral' },
  NOT_STARTED: { label: '未开始', tone: 'neutral' },
};

function renderBatchStatus(status?: string) {
  const cfg = STATUS_META[(status || '').toUpperCase()] || { tone: 'neutral' as PillTone, label: status || '未开始' };
  return (
    <StatusPill tone={cfg.tone} dot pulse={cfg.pulse}>
      {cfg.label}
    </StatusPill>
  );
}

function parseTsMs(ts?: string): number | null {
  if (!ts) return null;
  const normalized = ts.includes('T') ? ts : ts.replace(' ', 'T');
  const ms = Date.parse(normalized);
  return Number.isNaN(ms) ? null : ms;
}

function formatDuration(startTime?: string, endTime?: string, nowMs?: number): string {
  const s = parseTsMs(startTime);
  if (s === null) return '-';
  const e = endTime ? parseTsMs(endTime) : (nowMs ?? Date.now());
  if (e === null) return '-';
  const sec = Math.max(0, Math.floor((e - s) / 1000));
  if (sec < 60) return `${sec}s`;
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const r = sec % 60;
  if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m ${String(r).padStart(2, '0')}s`;
  return `${m}m ${String(r).padStart(2, '0')}s`;
}

function formatShortTime(ts?: string): string {
  if (!ts) return '-';
  return ts.replace('T', ' ').slice(0, 19);
}

function formatRows(n?: number): string {
  return (n ?? 0).toLocaleString();
}

function isWarningStatus(status?: string): boolean {
  const s = (status || '').toUpperCase();
  return s === 'FAILED' || s === 'FUSED' || s === 'PARTIAL_FAIL' || s === 'PAUSED';
}

function isRunningStatus(status?: string): boolean {
  const s = (status || '').toUpperCase();
  return s === 'RUNNING' || s === 'PENDING';
}

function isWarningItem(item: BatchProgressItem): boolean {
  return isWarningStatus(item.status) || (item.pendingDirtyRows ?? 0) > 0;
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
}: {
  startTime?: string;
  endTime?: string;
  running: boolean;
}) {
  const [nowMs, setNowMs] = useState<number>(() => overviewSharedNow);
  useEffect(() => {
    if (!running) return;
    setNowMs(Date.now());
    return subscribeOverviewClock(() => setNowMs(overviewSharedNow));
  }, [running]);
  return <span className="mono">{formatDuration(startTime, endTime, running ? nowMs : undefined)}</span>;
});

interface ModuleGroupBucket {
  key: string;
  mod: OverviewModuleMeta | null;
  sortOrder: number;
  items: BatchProgressItem[];
  completedBatches: number;
  runningBatches: number;
  warningBatches: number;
  totalJobs: number;
  finishedJobs: number;
  writeRows: number;
  readRows: number;
  pendingDirtyRows: number;
  progressPct: number;
}

export default function OverviewMonitorPage() {
  const navigate = useNavigate();
  const [data, setData] = useState<OverviewProgressPayload | null>(null);
  const [loading, setLoading] = useState<boolean>(true);
  const [refreshing, setRefreshing] = useState<boolean>(false);
  const [autoRefresh, setAutoRefresh] = useState<boolean>(true);
  const [lastRefreshedAt, setLastRefreshedAt] = useState<string>('');
  const [moduleFilter, setModuleFilter] = useState<string>('ALL');
  const [statusFilter, setStatusFilter] = useState<'ALL' | 'RUNNING' | 'SUCCESS' | 'WARNING' | 'NOT_STARTED'>('ALL');
  const [keyword, setKeyword] = useState<string>('');
  const [viewMode, setViewMode] = useState<OverviewViewMode>(readInitialViewMode);
  const [collapsedGroups, setCollapsedGroups] = useState<Set<string>>(() => new Set());

  const inFlightRef = useRef(false);

  const fetchOverview = useCallback(async (silent = false) => {
    if (inFlightRef.current) return;
    inFlightRef.current = true;
    if (!silent) setRefreshing(true);
    try {
      const res = await api.getOverviewBatchesProgress(!silent);
      setData(res);
      const now = new Date();
      setLastRefreshedAt(
        `${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(2, '0')}:${String(
          now.getSeconds()
        ).padStart(2, '0')}`
      );
    } catch (e: unknown) {
      if (!silent) {
        message.error(e instanceof Error ? e.message : '加载迁移总览监控失败');
      }
    } finally {
      inFlightRef.current = false;
      setLoading(false);
      if (!silent) setRefreshing(false);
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

  // Build sorted module catalog from payload.modules + fallback from item fields
  const sortedModules = useMemo<OverviewModuleMeta[]>(() => {
    const map = new Map<string, OverviewModuleMeta>();
    for (const mod of data?.modules ?? []) {
      if (mod?.id) {
        map.set(mod.id, mod);
      }
    }
    for (const item of allItems) {
      if (item.moduleId && !map.has(item.moduleId)) {
        map.set(item.moduleId, {
          id: item.moduleId,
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
      return (a.id || '').localeCompare(b.id || '');
    });
  }, [data?.modules, allItems]);

  const moduleMetaById = useMemo(() => {
    const map = new Map<string, OverviewModuleMeta>();
    for (const m of sortedModules) {
      map.set(m.id, m);
    }
    return map;
  }, [sortedModules]);

  const moduleBatchCountMap = useMemo(() => {
    const counts = new Map<string, number>();
    let ungrouped = 0;
    for (const item of allItems) {
      if (item.moduleId) {
        counts.set(item.moduleId, (counts.get(item.moduleId) ?? 0) + 1);
      } else {
        ungrouped += 1;
      }
    }
    counts.set(UNGROUPED_KEY, ungrouped);
    return counts;
  }, [allItems]);

  const moduleProgressStats = useMemo(() => {
    const totalModules = summary?.totalModules ?? sortedModules.length;
    if (typeof summary?.completedModules === 'number') {
      return { totalModules, completedModules: summary.completedModules };
    }
    let completed = 0;
    for (const m of sortedModules) {
      const list = allItems.filter((i) => i.moduleId === m.id);
      if (list.length > 0 && list.every((i) => i.status === 'SUCCESS')) {
        completed += 1;
      }
    }
    return { totalModules, completedModules: completed };
  }, [summary?.totalModules, summary?.completedModules, sortedModules, allItems]);

  // Reset module filter if selected module was deleted
  useEffect(() => {
    if (moduleFilter !== 'ALL' && moduleFilter !== UNGROUPED_KEY && !moduleMetaById.has(moduleFilter)) {
      setModuleFilter('ALL');
    }
  }, [moduleFilter, moduleMetaById]);

  const globalStatusCounts = useMemo(() => {
    let running = 0;
    let success = 0;
    let warning = 0;
    let notStarted = 0;
    for (const item of allItems) {
      if (isRunningStatus(item.status)) running += 1;
      if (item.status === 'SUCCESS') success += 1;
      if (isWarningItem(item)) warning += 1;
      if (item.status === 'NOT_STARTED' || item.status === 'CANCELLED') notStarted += 1;
    }
    return { running, success, warning, notStarted };
  }, [allItems]);

  const warningBatchCount = Math.max(globalStatusCounts.warning, summary?.warningBatches ?? 0);

  const moduleScopedItems = useMemo(() => {
    if (moduleFilter === 'ALL') return allItems;
    if (moduleFilter === UNGROUPED_KEY) return allItems.filter((item) => !item.moduleId);
    return allItems.filter((item) => item.moduleId === moduleFilter);
  }, [allItems, moduleFilter]);

  const statusCounts = useMemo(() => {
    let running = 0;
    let success = 0;
    let warning = 0;
    let notStarted = 0;
    for (const item of moduleScopedItems) {
      if (isRunningStatus(item.status)) running += 1;
      if (item.status === 'SUCCESS') success += 1;
      if (isWarningItem(item)) warning += 1;
      if (item.status === 'NOT_STARTED' || item.status === 'CANCELLED') notStarted += 1;
    }
    return { running, success, warning, notStarted };
  }, [moduleScopedItems]);

  const filteredItems = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    return moduleScopedItems.filter((item) => {
      if (statusFilter === 'RUNNING' && !isRunningStatus(item.status)) return false;
      if (statusFilter === 'SUCCESS' && item.status !== 'SUCCESS') return false;
      if (statusFilter === 'WARNING' && !isWarningItem(item)) return false;
      if (statusFilter === 'NOT_STARTED' && item.status !== 'NOT_STARTED' && item.status !== 'CANCELLED') return false;
      if (!kw) return true;
      const mod = item.moduleId ? moduleMetaById.get(item.moduleId) : null;
      return (
        (item.projectName || '').toLowerCase().includes(kw) ||
        (item.projectCode || '').toLowerCase().includes(kw) ||
        (item.sourceSchema || '').toLowerCase().includes(kw) ||
        (item.targetSchema || '').toLowerCase().includes(kw) ||
        (item.sourceDsName || '').toLowerCase().includes(kw) ||
        (item.targetDsName || '').toLowerCase().includes(kw) ||
        (item.remark || '').toLowerCase().includes(kw) ||
        (item.moduleName || mod?.name || '').toLowerCase().includes(kw) ||
        (item.moduleCode || mod?.moduleCode || '').toLowerCase().includes(kw) ||
        (item.moduleOwner || mod?.owner || '').toLowerCase().includes(kw)
      );
    });
  }, [moduleScopedItems, statusFilter, keyword, moduleMetaById]);

  const moduleGroups = useMemo<ModuleGroupBucket[]>(() => {
    const buckets = new Map<string, BatchProgressItem[]>();
    for (const item of filteredItems) {
      const key = item.moduleId || UNGROUPED_KEY;
      const arr = buckets.get(key);
      if (arr) {
        arr.push(item);
      } else {
        buckets.set(key, [item]);
      }
    }

    const result: ModuleGroupBucket[] = [];
    buckets.forEach((items, key) => {
      const mod = key === UNGROUPED_KEY ? null : moduleMetaById.get(key) || null;
      const sorted = [...items].sort((a, b) => {
        const ao = a.sortOrder ?? 0;
        const bo = b.sortOrder ?? 0;
        if (ao !== bo) return ao - bo;
        return (a.projectName || '').localeCompare(b.projectName || '');
      });
      const completedBatches = sorted.filter((b) => b.status === 'SUCCESS').length;
      const runningBatches = sorted.filter((b) => isRunningStatus(b.status)).length;
      const warningBatches = sorted.filter((b) => isWarningItem(b)).length;
      let totalJobs = 0;
      let finishedJobsSum = 0;
      for (const b of sorted) {
        const batchTotal = b.enabledJobs > 0 ? b.enabledJobs : (b.runTotalJobs || 0);
        totalJobs += batchTotal;
        if (b.latestRunId || b.status !== 'NOT_STARTED') {
          const batchDone =
            b.status === 'SUCCESS'
              ? Math.min(batchTotal, b.runTotalJobs || batchTotal)
              : Math.min(b.runFinishedJobs || 0, batchTotal);
          finishedJobsSum += batchDone;
        }
      }
      const finishedJobs = totalJobs > 0 ? Math.min(finishedJobsSum, totalJobs) : finishedJobsSum;
      const writeRows = sorted.reduce((acc, b) => acc + (b.writeRows || 0), 0);
      const readRows = sorted.reduce((acc, b) => acc + (b.readRows || 0), 0);
      const pendingDirtyRows = sorted.reduce((acc, b) => acc + (b.pendingDirtyRows || 0), 0);
      const progressPct =
        totalJobs > 0
          ? Math.min(100, Math.round((finishedJobs / totalJobs) * 100))
          : sorted.length > 0
            ? Math.min(100, Math.round((completedBatches / sorted.length) * 100))
            : 0;
      const groupSortOrder =
        key === UNGROUPED_KEY
          ? Number.MAX_SAFE_INTEGER
          : (mod?.sortOrder ?? sorted[0]?.moduleSortOrder ?? 9999);
      result.push({
        key,
        mod,
        sortOrder: groupSortOrder,
        items: sorted,
        completedBatches,
        runningBatches,
        warningBatches,
        totalJobs,
        finishedJobs,
        writeRows,
        readRows,
        pendingDirtyRows,
        progressPct,
      });
    });

    result.sort((a, b) => {
      if (a.sortOrder !== b.sortOrder) return a.sortOrder - b.sortOrder;
      return a.key.localeCompare(b.key);
    });
    return result;
  }, [filteredItems, moduleMetaById]);

  const allGroupsExpanded = useMemo(
    () => moduleGroups.length > 0 && moduleGroups.every((g) => !collapsedGroups.has(g.key)),
    [moduleGroups, collapsedGroups]
  );

  const toggleGroupExpand = useCallback((groupKey: string) => {
    setCollapsedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(groupKey)) {
        next.delete(groupKey);
      } else {
        next.add(groupKey);
      }
      return next;
    });
  }, []);

  const toggleExpandAllGroups = useCallback(() => {
    if (allGroupsExpanded) {
      setCollapsedGroups(new Set(moduleGroups.map((g) => g.key)));
    } else {
      setCollapsedGroups(new Set());
    }
  }, [allGroupsExpanded, moduleGroups]);

  const goMonitor = useCallback(
    (item: BatchProgressItem) => {
      const query = item.latestRunId ? `?tab=monitor&batchId=${item.latestRunId}` : '?tab=monitor';
      navigate(`/projects/${item.projectId}/workspace${query}`);
    },
    [navigate]
  );

  const goVerify = useCallback(
    (item: BatchProgressItem) => {
      const query = item.latestRunId ? `?tab=verify&batchId=${item.latestRunId}` : '?tab=verify';
      navigate(`/projects/${item.projectId}/workspace${query}`);
    },
    [navigate]
  );

  const goConfig = useCallback(
    (item: BatchProgressItem) => {
      navigate(`/projects/${item.projectId}/workspace?tab=dag`);
    },
    [navigate]
  );

  const getBatchHref = useCallback((item: BatchProgressItem) => {
    if (item.latestRunId) {
      return `/projects/${item.projectId}/workspace?tab=monitor&batchId=${encodeURIComponent(item.latestRunId)}`;
    }
    return `/projects/${item.projectId}/workspace?tab=dag`;
  }, []);

  const toggleKpiStatusFilter = useCallback((target: 'ALL' | 'RUNNING' | 'SUCCESS' | 'WARNING') => {
    setStatusFilter((prev) => {
      if (target === 'ALL') return 'ALL';
      return prev === target ? 'ALL' : target;
    });
  }, []);

  const renderModuleBadge = useCallback(
    (r: BatchProgressItem) => {
      const mod = r.moduleId ? moduleMetaById.get(r.moduleId) : null;
      const modName = mod?.name || r.moduleName;
      if (!r.moduleId || !modName) {
        return (
          <Tooltip title="点击筛选全部未分组批次">
            <button
              type="button"
              className="module-badge-pill is-clickable"
              onClick={() => setModuleFilter(UNGROUPED_KEY)}
            >
              <span>未分组</span>
            </button>
          </Tooltip>
        );
      }
      const color = getModuleColorMeta(mod?.colorTone || r.moduleColorTone);
      const orderNum = r.sortOrder && r.sortOrder > 0 ? r.sortOrder : null;
      return (
        <Tooltip title={`点击按「${modName}」筛选`}>
          <button
            type="button"
            className="module-badge-pill is-clickable"
            style={{
              background: color.soft,
              color: color.text,
              borderColor: color.border,
            }}
            onClick={() => setModuleFilter(r.moduleId!)}
          >
            <span className="mod-color-dot" style={{ background: color.hex }} />
            <span className="module-badge-pill-name">{modName}</span>
            {orderNum !== null && <span className="module-badge-pill-order mono">#{orderNum}</span>}
          </button>
        </Tooltip>
      );
    },
    [moduleMetaById]
  );

  const overallStrokeColor =
    warningBatchCount > 0
      ? GEIST_PROGRESS_TOKENS.amber
      : summary?.hasRunning
        ? GEIST_PROGRESS_TOKENS.blue
        : (summary?.overallProgressPct ?? 0) >= 100 && (summary?.totalBatches ?? 0) > 0
          ? GEIST_PROGRESS_TOKENS.green
          : GEIST_PROGRESS_TOKENS.primary;

  const kpiSubEllipsisStyle: React.CSSProperties = {
    display: 'block',
    overflow: 'hidden',
    textOverflow: 'ellipsis',
    whiteSpace: 'nowrap',
  };

  const sharedBatchColumns = useMemo(
    () => [
      {
        title: '迁移批次',
        key: 'batch',
        width: 240,
        render: (_: unknown, r: BatchProgressItem) => (
          <div style={{ minWidth: 0 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
              <a
                href={getBatchHref(r)}
                onClick={(e) => {
                  if (!e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey && e.button === 0) {
                    e.preventDefault();
                    if (r.latestRunId) goMonitor(r);
                    else goConfig(r);
                  }
                }}
                style={{
                  fontWeight: 600,
                  color: 'var(--text-primary)',
                  fontSize: 'var(--fs-sm)',
                }}
              >
                {r.projectName}
              </a>
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 6, marginTop: 3, flexWrap: 'wrap' }}>
              <span className="code-inline">{r.projectCode}</span>
              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                {r.sourceDbType || 'SRC'}({r.sourceSchema || '-'})
              </span>
              <ArrowRight size={11} color="var(--text-subtle)" />
              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                {r.targetDbType || 'TGT'}({r.targetSchema || '-'})
              </span>
            </div>
          </div>
        ),
      },
      {
        title: '最新状态',
        dataIndex: 'status',
        width: 102,
        render: (status: string, r: BatchProgressItem) => (
          <Space direction="vertical" size={2}>
            {renderBatchStatus(status)}
            {r.runCount > 0 && (
              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                共执行 {r.runCount} 次
              </span>
            )}
          </Space>
        ),
      },
      {
        title: '任务完成进度',
        key: 'progress',
        width: 176,
        render: (_: unknown, r: BatchProgressItem) => {
          const running = isRunningStatus(r.status);
          const warn = isWarningStatus(r.status);
          const stroke = warn
            ? GEIST_PROGRESS_TOKENS.red
            : running
              ? GEIST_PROGRESS_TOKENS.blue
              : r.status === 'SUCCESS'
                ? GEIST_PROGRESS_TOKENS.green
                : GEIST_PROGRESS_TOKENS.muted;
          return (
            <div>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', marginBottom: 4 }}>
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-primary)', fontWeight: 500 }}>
                  {r.runFinishedJobs} / {r.runTotalJobs} 任务
                </span>
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', fontWeight: 600 }}>
                  {r.progressPct}%
                </span>
              </div>
              <Progress
                percent={r.progressPct}
                size="small"
                showInfo={false}
                strokeColor={stroke}
                trailColor={GEIST_PROGRESS_TOKENS.trail}
                status={running ? 'active' : 'normal'}
              />
              {r.totalJobs !== r.enabledJobs && (
                <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', marginTop: 2 }}>
                  已启用 {r.enabledJobs} / 共配 {r.totalJobs} 个任务
                </div>
              )}
            </div>
          );
        },
      },
      {
        title: '最新一轮数据量 / 异常',
        key: 'rows',
        width: 188,
        render: (_: unknown, r: BatchProgressItem) => {
          const running = isRunningStatus(r.status);
          return (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
              <div className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
                写入 <strong>{formatRows(r.writeRows)}</strong>
                <span style={{ color: 'var(--text-muted)', marginLeft: 6 }}>
                  / 读 {formatRows(r.readRows)}
                </span>
              </div>
              <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                {running && r.currentTps > 0 && (
                  <StatusPill tone="blue" mono>
                    {Math.round(r.currentTps).toLocaleString()} rows/s
                  </StatusPill>
                )}
                {r.pendingDirtyRows > 0 ? (
                  <Tooltip title="点击前往异常修复">
                    <span style={{ cursor: 'pointer' }} onClick={() => goVerify(r)}>
                      <StatusPill tone="red" dot mono>
                        待修异常 {r.pendingDirtyRows}
                      </StatusPill>
                    </span>
                  </Tooltip>
                ) : r.dirtyRows > 0 ? (
                  <StatusPill tone="amber" mono>
                    累计异常 {r.dirtyRows} (已处理)
                  </StatusPill>
                ) : r.latestRunId ? (
                  <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>0 异常</span>
                ) : (
                  <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>尚未发起执行</span>
                )}
              </div>
            </div>
          );
        },
      },
      {
        title: '最近执行记录',
        key: 'latestRun',
        width: 172,
        render: (_: unknown, r: BatchProgressItem) =>
          r.latestRunNo ? (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
              <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
                {r.latestRunNo}
              </span>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                <span className="mono">{formatShortTime(r.latestStartTime)}</span>
              </div>
              <div style={{ display: 'inline-flex', alignItems: 'center', gap: 4, fontSize: 'var(--fs-2xs)', color: 'var(--text-secondary)' }}>
                <Clock size={11} />
                耗时 <LiveElapsed startTime={r.latestStartTime} endTime={r.latestEndTime} running={isRunningStatus(r.status)} />
              </div>
            </div>
          ) : (
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>-</span>
          ),
      },
      {
        title: '下钻查看',
        key: 'actions',
        width: 204,
        fixed: 'right' as const,
        align: 'right' as const,
        render: (_: unknown, r: BatchProgressItem) => (
          <Space size={4}>
            {r.latestRunId ? (
              <>
                <Button size="small" type={isRunningStatus(r.status) ? 'primary' : 'default'} onClick={() => goMonitor(r)}>
                  实时监控
                </Button>
                {r.pendingDirtyRows > 0 && (
                  <Button size="small" danger onClick={() => goVerify(r)}>
                    修异常
                  </Button>
                )}
                <Tooltip title="进入该批次表映射配置">
                  <Button
                    size="small"
                    icon={<Settings2 size={13} strokeWidth={1.75} />}
                    onClick={() => goConfig(r)}
                  />
                </Tooltip>
              </>
            ) : (
              <Button
                size="small"
                type="primary"
                icon={<Settings2 size={13} strokeWidth={1.75} />}
                onClick={() => goConfig(r)}
              >
                去配置
              </Button>
            )}
          </Space>
        ),
      },
    ],
    [getBatchHref, goConfig, goMonitor, goVerify]
  );

  const flatTableColumns = useMemo(
    () => [
      {
        title: '所属业务模块',
        key: 'module',
        width: 164,
        render: (_: unknown, r: BatchProgressItem) => renderModuleBadge(r),
      },
      ...sharedBatchColumns,
    ],
    [renderModuleBadge, sharedBatchColumns]
  );

  const groupedBatchColumns = useMemo(
    () => [
      {
        title: '批次序',
        key: 'sortOrder',
        width: 74,
        render: (_: unknown, r: BatchProgressItem, idx: number) => {
          const order = r.sortOrder && r.sortOrder > 0 ? r.sortOrder : idx + 1;
          return <span className="workspace-batch-order-pill mono">#{order}</span>;
        },
      },
      ...sharedBatchColumns,
    ],
    [sharedBatchColumns]
  );

  const moduleSelectOptions = useMemo(() => {
    const opts: Array<{ value: string; label: React.ReactNode }> = [
      {
        value: 'ALL',
        label: (
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
            <span>全部业务模块</span>
            <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
              ({allItems.length})
            </span>
          </span>
        ),
      },
    ];
    for (const m of sortedModules) {
      const color = getModuleColorMeta(m.colorTone);
      const cnt = moduleBatchCountMap.get(m.id) ?? 0;
      opts.push({
        value: m.id,
        label: (
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
            <span className="mod-color-dot" style={{ background: color.hex }} />
            <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', maxWidth: 140 }}>
              {m.name}
            </span>
            <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
              ({cnt})
            </span>
          </span>
        ),
      });
    }
    const ungroupedCnt = moduleBatchCountMap.get(UNGROUPED_KEY) ?? 0;
    opts.push({
      value: UNGROUPED_KEY,
      label: (
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
          <span className="mod-color-dot" style={{ background: 'var(--text-subtle)' }} />
          <span>未分组</span>
          <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
            ({ungroupedCnt})
          </span>
        </span>
      ),
    });
    return opts;
  }, [allItems.length, moduleBatchCountMap, sortedModules]);

  return (
    <div>
      <PageHeader
        title="迁移总览监控"
        subtitle="支持按业务模块聚合汇报各波次迁移推进，也可随时切换平铺视图快速定位异常批次；点击任意批次可下钻实时详情"
        extra={
          <Space size={10} wrap>
            <span
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: 6,
                padding: '4px 10px',
                borderRadius: 999,
                background: 'var(--bg-surface)',
                border: '1px solid var(--border-default)',
                fontSize: 'var(--fs-xs)',
                color: 'var(--text-secondary)',
              }}
            >
              <span
                className={`geist-pill-dot${autoRefresh && hasRunning ? ' is-pulse' : ''}`}
                style={{ color: autoRefresh ? (hasRunning ? 'var(--status-blue)' : 'var(--status-green)') : 'var(--text-subtle)' }}
              />
              <span>{hasRunning ? '自动刷新 4s' : '自动巡检 15s'}</span>
              <Switch size="small" checked={autoRefresh} onChange={setAutoRefresh} />
              {lastRefreshedAt && (
                <span className="mono" style={{ color: 'var(--text-muted)', marginLeft: 2 }}>
                  {lastRefreshedAt}
                </span>
              )}
            </span>
            <Button
              icon={<RefreshCw size={14} strokeWidth={1.8} className={refreshing ? 'spin' : undefined} />}
              onClick={() => void fetchOverview(false)}
              loading={refreshing}
            >
              刷新
            </Button>
            <Button
              type="primary"
              icon={<FolderKanban size={14} strokeWidth={1.8} />}
              onClick={() => navigate('/projects')}
            >
              迁移批次管理
            </Button>
          </Space>
        }
      />

      {loading && !data ? (
        <div
          style={{
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            justifyContent: 'center',
            gap: 12,
            padding: 96,
          }}
        >
          <Spin size="large" />
          <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
            正在汇总各业务模块与迁移批次进度...
          </span>
        </div>
      ) : (
        <>
          {/* 4-Card KPI Summary (compact + clickable quick status filter + embedded 6px progress bar) */}
          <div className="geist-kpi-grid is-compact">
            <div
              role="button"
              tabIndex={0}
              className={`overview-kpi-clickable${statusFilter === 'ALL' ? '' : ''}`}
              aria-label="点击查看全部迁移批次"
              onClick={() => toggleKpiStatusFilter('ALL')}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  toggleKpiStatusFilter('ALL');
                }
              }}
            >
              <KpiCard
                label="迁移批次推进"
                value={`${summary?.completedBatches ?? 0} / ${summary?.totalBatches ?? 0}`}
                sub={
                  moduleProgressStats.totalModules > 0 ? (
                    <Tooltip
                      title={`共 ${moduleProgressStats.totalModules} 个业务模块（${moduleProgressStats.completedModules} 个已全完成）· 批次：执行中 ${globalStatusCounts.running} · 有异常 ${globalStatusCounts.warning} · 未开始 ${globalStatusCounts.notStarted}（点击重置状态筛选查看全部）`}
                    >
                      <span style={kpiSubEllipsisStyle}>
                        共 {moduleProgressStats.totalModules} 模块 · {moduleProgressStats.completedModules} 已全完成
                      </span>
                    </Tooltip>
                  ) : (
                    <Tooltip
                      title={`执行中 ${globalStatusCounts.running} · 有异常 ${globalStatusCounts.warning} · 未开始 ${globalStatusCounts.notStarted}（点击重置状态筛选查看全部）`}
                    >
                      <span style={kpiSubEllipsisStyle}>
                        执行中 {globalStatusCounts.running} · 异常 {globalStatusCounts.warning} · 未开始 {globalStatusCounts.notStarted}
                      </span>
                    </Tooltip>
                  )
                }
                valueTone={
                  globalStatusCounts.running > 0
                    ? 'blue'
                    : warningBatchCount > 0
                      ? 'amber'
                      : (summary?.completedBatches ?? 0) > 0 && summary?.completedBatches === summary?.totalBatches
                        ? 'green'
                        : 'default'
                }
                icon={<FolderKanban size={14} strokeWidth={1.8} />}
              />
            </div>

            <div
              role="button"
              tabIndex={0}
              className={`overview-kpi-clickable${statusFilter === 'SUCCESS' ? ' is-filter-active' : ''}`}
              aria-label="点击快捷筛选已完成批次"
              onClick={() => toggleKpiStatusFilter('SUCCESS')}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  toggleKpiStatusFilter('SUCCESS');
                }
              }}
            >
              <KpiCard
                label="映射任务总进度"
                value={`${summary?.completedJobs ?? 0} / ${summary?.totalEnabledJobs ?? 0}`}
                sub={
                  <div>
                    <Tooltip
                      title={`总体任务完成率 ${summary?.overallProgressPct ?? 0}%（已启用 ${summary?.totalEnabledJobs ?? 0} / 共配置 ${summary?.totalJobs ?? 0} 个任务）· 点击快捷筛选已完成批次`}
                    >
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6 }}>
                        <span style={kpiSubEllipsisStyle}>
                          完成率 {summary?.overallProgressPct ?? 0}% · 共 {summary?.totalJobs ?? 0} 任务
                        </span>
                        {summary?.hasRunning ? (
                          <span className="mono" style={{ color: 'var(--status-blue-text)', fontWeight: 600, flexShrink: 0 }}>
                            {globalStatusCounts.running} 批运行
                          </span>
                        ) : (summary?.totalBatches ?? 0) > 0 && summary?.completedBatches === summary?.totalBatches ? (
                          <span style={{ color: 'var(--status-green-text)', fontWeight: 600, flexShrink: 0 }}>
                            全部完成
                          </span>
                        ) : null}
                      </div>
                    </Tooltip>
                    <div
                      className="overview-kpi-progress-track"
                      aria-label={`项目整体迁移进度 ${summary?.overallProgressPct ?? 0}%`}
                    >
                      <div
                        className="overview-kpi-progress-fill"
                        style={{
                          width: `${Math.min(100, Math.max(0, summary?.overallProgressPct ?? 0))}%`,
                          background: overallStrokeColor,
                        }}
                      />
                    </div>
                  </div>
                }
                valueTone={
                  (summary?.overallProgressPct ?? 0) >= 100 && (summary?.totalEnabledJobs ?? 0) > 0
                    ? 'green'
                    : summary?.hasRunning
                      ? 'blue'
                      : 'default'
                }
                icon={<Activity size={14} strokeWidth={1.8} />}
              />
            </div>

            <div
              role="button"
              tabIndex={0}
              className={`overview-kpi-clickable${statusFilter === 'RUNNING' ? ' is-filter-active' : ''}`}
              aria-label="点击快捷筛选执行中批次"
              onClick={() => toggleKpiStatusFilter('RUNNING')}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  toggleKpiStatusFilter('RUNNING');
                }
              }}
            >
              <KpiCard
                label="最新一轮写入行数"
                value={formatRows(summary?.totalWriteRows)}
                sub={
                  summary?.hasRunning && (summary?.totalCurrentTps ?? 0) > 0 ? (
                    <Tooltip
                      title={`实时总速率 ${Math.round(summary.totalCurrentTps).toLocaleString()} rows/s · 读 ${formatRows(summary.totalReadRows)} 行（点击快捷筛选执行中批次）`}
                    >
                      <span style={kpiSubEllipsisStyle}>
                        {Math.round(summary.totalCurrentTps).toLocaleString()}/s · 读 {formatRows(summary.totalReadRows)}
                      </span>
                    </Tooltip>
                  ) : (
                    <Tooltip
                      title={`累计读出 ${formatRows(summary?.totalReadRows)} 行 · 活跃批次历史共执行 ${summary?.totalRunCount ?? 0} 轮（点击快捷筛选执行中批次）`}
                    >
                      <span style={kpiSubEllipsisStyle}>
                        读 {formatRows(summary?.totalReadRows)} 行 · 共 {summary?.totalRunCount ?? 0} 轮
                      </span>
                    </Tooltip>
                  )
                }
                valueTone={summary?.hasRunning ? 'blue' : 'default'}
                icon={<Zap size={14} strokeWidth={1.8} />}
              />
            </div>

            <div
              role="button"
              tabIndex={0}
              className={`overview-kpi-clickable${statusFilter === 'WARNING' ? ' is-filter-active' : ''}`}
              aria-label="点击快捷筛选有异常批次"
              onClick={() => toggleKpiStatusFilter('WARNING')}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  toggleKpiStatusFilter('WARNING');
                }
              }}
            >
              <KpiCard
                label="待修复异常记录"
                value={formatRows(summary?.totalPendingDirtyRows)}
                sub={
                  warningBatchCount > 0 || (summary?.totalPendingDirtyRows ?? 0) > 0 ? (
                    <Tooltip
                      title={`涉及 ${warningBatchCount} 个异常/待修复批次 · 最新一轮累计异常 ${formatRows(summary?.totalDirtyRows)} 条（点击快捷筛选有异常批次）`}
                    >
                      <span style={kpiSubEllipsisStyle}>
                        {warningBatchCount} 个异常批 · 累计异常 {formatRows(summary?.totalDirtyRows)}
                      </span>
                    </Tooltip>
                  ) : (
                    <Tooltip title="各批次最新一轮均无待修复脏数据（点击快捷筛选异常批次）">
                      <span style={kpiSubEllipsisStyle}>各批次最新一轮无待修复异常</span>
                    </Tooltip>
                  )
                }
                valueTone={(summary?.totalPendingDirtyRows ?? 0) > 0 || warningBatchCount > 0 ? 'red' : 'green'}
                icon={<AlertTriangle size={14} strokeWidth={1.8} />}
              />
            </div>
          </div>

          {/* Merged Single-Line Filter + View Switcher Card */}
          <Card size="small" styles={{ body: { padding: '12px 14px' } }}>
            <div className="overview-merged-toolbar">
              <div className="overview-merged-toolbar-left">
                <Select
                  size="small"
                  value={moduleFilter}
                  onChange={setModuleFilter}
                  style={{ minWidth: 168 }}
                  popupMatchSelectWidth={false}
                  options={moduleSelectOptions}
                />
                <Segmented
                  size="small"
                  value={statusFilter}
                  onChange={(v) => setStatusFilter(v as typeof statusFilter)}
                  options={[
                    { label: `全部 (${moduleScopedItems.length})`, value: 'ALL' },
                    { label: `执行中 (${statusCounts.running})`, value: 'RUNNING' },
                    { label: `已完成 (${statusCounts.success})`, value: 'SUCCESS' },
                    { label: `有异常 (${statusCounts.warning})`, value: 'WARNING' },
                    { label: `未开始 (${statusCounts.notStarted})`, value: 'NOT_STARTED' },
                  ]}
                />
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  {viewMode === 'grouped'
                    ? `${moduleGroups.length} 组 · ${filteredItems.length}/${allItems.length} 批`
                    : `${filteredItems.length}/${allItems.length} 批`}
                </span>
              </div>

              <div className="overview-merged-toolbar-right">
                <Input
                  size="small"
                  allowClear
                  style={{ width: 204 }}
                  placeholder="搜索模块 / 批次 / Schema..."
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  value={keyword}
                  onChange={(e) => setKeyword(e.target.value)}
                />
                {(moduleFilter !== 'ALL' || statusFilter !== 'ALL' || keyword.trim() !== '') && (
                  <Button
                    size="small"
                    onClick={() => {
                      setModuleFilter('ALL');
                      setStatusFilter('ALL');
                      setKeyword('');
                    }}
                  >
                    重置
                  </Button>
                )}
                <Segmented
                  size="small"
                  value={viewMode}
                  onChange={(v) => handleViewChange(v as OverviewViewMode)}
                  options={[
                    {
                      value: 'grouped',
                      label: '分组',
                      icon: <Layers size={13} style={{ verticalAlign: '-2px' }} />,
                    },
                    {
                      value: 'table',
                      label: '表格',
                      icon: <List size={13} style={{ verticalAlign: '-2px' }} />,
                    },
                    {
                      value: 'cards',
                      label: '卡片',
                      icon: <LayoutGrid size={13} style={{ verticalAlign: '-2px' }} />,
                    },
                  ]}
                />
                {viewMode === 'grouped' && moduleGroups.length > 0 && (
                  <Tooltip title={allGroupsExpanded ? '全部收起模块分组' : '全部展开模块分组'}>
                    <Button
                      size="small"
                      icon={
                        allGroupsExpanded ? (
                          <ChevronsDownUp size={13} strokeWidth={1.8} />
                        ) : (
                          <ChevronsUpDown size={13} strokeWidth={1.8} />
                        )
                      }
                      onClick={toggleExpandAllGroups}
                    >
                      {allGroupsExpanded ? '收起' : '展开'}
                    </Button>
                  </Tooltip>
                )}
              </div>
            </div>

            {filteredItems.length === 0 ? (
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description={
                  allItems.length === 0
                    ? '尚未创建任何迁移批次，请先前往「迁移批次管理」新建'
                    : '当前筛选条件下暂无迁移批次'
                }
              >
                {allItems.length === 0 && (
                  <Button type="primary" onClick={() => navigate('/projects')}>
                    前往迁移批次管理
                  </Button>
                )}
              </Empty>
            ) : viewMode === 'grouped' ? (
              <div className="overview-module-groups">
                {moduleGroups.map((g) => {
                  const isExpanded = !collapsedGroups.has(g.key);
                  const colorMeta = g.mod ? getModuleColorMeta(g.mod.colorTone) : null;
                  const accentHex = colorMeta ? colorMeta.hex : 'var(--text-subtle)';
                  const manageUrl = g.mod
                    ? `/projects?moduleId=${encodeURIComponent(g.mod.id)}`
                    : '/projects?moduleId=UNGROUPED';

                  return (
                    <div key={g.key} className="overview-module-card">
                      {/* Group Summary Header */}
                      <div
                        className="overview-module-header"
                        style={{ borderLeftColor: accentHex }}
                        role="button"
                        tabIndex={0}
                        aria-expanded={isExpanded}
                        onClick={() => toggleGroupExpand(g.key)}
                        onKeyDown={(e) => {
                          if (e.target !== e.currentTarget) return;
                          if (e.key === 'Enter' || e.key === ' ') {
                            e.preventDefault();
                            toggleGroupExpand(g.key);
                          }
                        }}
                      >
                        <div className="overview-module-header-left">
                          <ChevronRight
                            size={15}
                            strokeWidth={2.2}
                            className={`overview-module-chevron${isExpanded ? ' is-expanded' : ''}`}
                          />
                          <div style={{ minWidth: 0, flex: 1 }}>
                            <div className="overview-module-title-row">
                              <span className="overview-module-name">
                                {g.mod ? g.mod.name : '未分组批次'}
                              </span>
                              {g.mod?.moduleCode && (
                                <span className="overview-module-code mono">{g.mod.moduleCode}</span>
                              )}
                              {g.mod?.owner && <StatusPill tone="neutral">{g.mod.owner}</StatusPill>}
                              {g.runningBatches > 0 && (
                                <StatusPill tone="blue" dot pulse>
                                  {g.runningBatches} 批执行中
                                </StatusPill>
                              )}
                              {g.pendingDirtyRows > 0 ? (
                                <StatusPill tone="red" dot mono>
                                  待修异常 {formatRows(g.pendingDirtyRows)}
                                </StatusPill>
                              ) : g.warningBatches > 0 ? (
                                <StatusPill tone="amber" dot>
                                  {g.warningBatches} 批需关注
                                </StatusPill>
                              ) : null}
                            </div>
                          </div>
                        </div>

                        <div className="overview-module-metrics">
                          <div className="overview-module-metric">
                            <div className="overview-module-metric-label">批次完成</div>
                            <div className="overview-module-metric-val mono">
                              {g.completedBatches} / {g.items.length}
                            </div>
                          </div>
                          <div className="overview-module-metric">
                            <div className="overview-module-metric-label">任务进度</div>
                            <div className="overview-module-metric-val mono">
                              {g.finishedJobs} / {g.totalJobs}
                            </div>
                          </div>
                          <div className="overview-module-metric">
                            <div className="overview-module-metric-label">累计写入</div>
                            <div className="overview-module-metric-val mono">{formatRows(g.writeRows)}</div>
                          </div>
                          <div className="overview-module-progress">
                            <div className="overview-module-progress-head">
                              <span>模块总进度</span>
                              <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                                {g.progressPct}%
                              </span>
                            </div>
                            <div className="overview-module-progress-track">
                              <div
                                className="overview-module-progress-bar"
                                style={{
                                  width: `${g.progressPct}%`,
                                  background: accentHex,
                                }}
                              />
                            </div>
                          </div>
                          <Tooltip title={`前往「${g.mod ? g.mod.name : '未分组'}」批次管理`}>
                            <Button
                              size="small"
                              icon={<ExternalLink size={12} strokeWidth={1.9} />}
                              onClick={(e) => {
                                e.stopPropagation();
                                navigate(manageUrl);
                              }}
                            >
                              管理批次
                            </Button>
                          </Tooltip>
                        </div>
                      </div>

                      {/* Expanded Batch Rows */}
                      {isExpanded && (
                        <div className="overview-module-body">
                          <Table
                            rowKey="projectId"
                            size="small"
                            columns={groupedBatchColumns}
                            dataSource={g.items}
                            pagination={false}
                            scroll={{ x: 1138 }}
                          />
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            ) : viewMode === 'table' ? (
              <Table
                rowKey="projectId"
                size="small"
                columns={flatTableColumns}
                dataSource={filteredItems}
                pagination={{ pageSize: 15, showSizeChanger: true, showTotal: (t) => `共 ${t} 个迁移批次` }}
                scroll={{ x: 1246 }}
              />
            ) : (
              <Row gutter={[14, 14]}>
                {filteredItems.map((item) => {
                  const running = isRunningStatus(item.status);
                  const warn = isWarningStatus(item.status);
                  const stroke = warn
                    ? GEIST_PROGRESS_TOKENS.red
                    : running
                      ? GEIST_PROGRESS_TOKENS.blue
                      : item.status === 'SUCCESS'
                        ? GEIST_PROGRESS_TOKENS.green
                        : GEIST_PROGRESS_TOKENS.muted;
                  return (
                    <Col xs={24} lg={12} xl={8} key={item.projectId}>
                      <div
                        style={{
                          background: 'var(--bg-surface)',
                          border: `1px solid ${
                            running
                              ? GEIST_PROGRESS_TOKENS.blueBorder
                              : warn
                                ? GEIST_PROGRESS_TOKENS.redBorder
                                : 'var(--border-default)'
                          }`,
                          borderRadius: 10,
                          padding: 16,
                          display: 'flex',
                          flexDirection: 'column',
                          gap: 12,
                          height: '100%',
                        }}
                      >
                        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 10 }}>
                          <div style={{ minWidth: 0 }}>
                            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap', marginBottom: 4 }}>
                              {renderModuleBadge(item)}
                            </div>
                            <a
                              href={getBatchHref(item)}
                              onClick={(e) => {
                                if (!e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey && e.button === 0) {
                                  e.preventDefault();
                                  if (item.latestRunId) goMonitor(item);
                                  else goConfig(item);
                                }
                              }}
                              style={{
                                fontWeight: 600,
                                fontSize: 'var(--fs-md)',
                                color: 'var(--text-primary)',
                                cursor: 'pointer',
                                display: 'inline-block',
                              }}
                            >
                              {item.projectName}
                            </a>
                            <div style={{ display: 'flex', alignItems: 'center', gap: 6, marginTop: 4, flexWrap: 'wrap' }}>
                              <span className="code-inline">{item.projectCode}</span>
                              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                                {item.sourceDbType || 'SRC'}({item.sourceSchema || '-'}) → {item.targetDbType || 'TGT'}(
                                {item.targetSchema || '-'})
                              </span>
                            </div>
                          </div>
                          {renderBatchStatus(item.status)}
                        </div>

                        <div>
                          <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 4 }}>
                            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                              任务进度：{item.runFinishedJobs} / {item.runTotalJobs}
                            </span>
                            <span className="mono" style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>
                              {item.progressPct}%
                            </span>
                          </div>
                          <Progress
                            percent={item.progressPct}
                            size="small"
                            showInfo={false}
                            strokeColor={stroke}
                            trailColor={GEIST_PROGRESS_TOKENS.trail}
                            status={running ? 'active' : 'normal'}
                          />
                        </div>

                        <div
                          style={{
                            display: 'grid',
                            gridTemplateColumns: 'repeat(3, minmax(0, 1fr))',
                            gap: 8,
                            padding: '8px 10px',
                            borderRadius: 8,
                            background: 'var(--bg-canvas)',
                            border: '1px solid var(--border-default)',
                          }}
                        >
                          <div>
                            <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>最新写入行数</div>
                            <div className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', marginTop: 2 }}>
                              {formatRows(item.writeRows)}
                            </div>
                          </div>
                          <div>
                            <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                              {running ? '实时速率' : '最近耗时'}
                            </div>
                            <div className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', marginTop: 2 }}>
                              {running && item.currentTps > 0 ? (
                                `${Math.round(item.currentTps).toLocaleString()}/s`
                              ) : (
                                <LiveElapsed
                                  startTime={item.latestStartTime}
                                  endTime={item.latestEndTime}
                                  running={running}
                                />
                              )}
                            </div>
                          </div>
                          <div>
                            <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>待修异常</div>
                            <div
                              className="mono"
                              style={{
                                fontWeight: 600,
                                fontSize: 'var(--fs-sm)',
                                marginTop: 2,
                                color: item.pendingDirtyRows > 0 ? 'var(--status-red)' : 'var(--text-primary)',
                              }}
                            >
                              {formatRows(item.pendingDirtyRows)}
                            </div>
                          </div>
                        </div>

                        <div
                          style={{
                            display: 'flex',
                            justifyContent: 'space-between',
                            alignItems: 'center',
                            gap: 8,
                            marginTop: 'auto',
                            paddingTop: 8,
                            borderTop: '1px solid var(--border-default)',
                          }}
                        >
                          <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                            {item.latestRunNo ? `最近执行：${item.latestRunNo}` : '尚未发起执行'}
                          </span>
                          <Space size={6}>
                            {item.latestRunId ? (
                              <>
                                <Button
                                  size="small"
                                  type={running ? 'primary' : 'default'}
                                  onClick={() => goMonitor(item)}
                                >
                                  实时监控
                                </Button>
                                {item.pendingDirtyRows > 0 && (
                                  <Button size="small" danger icon={<Wrench size={12} />} onClick={() => goVerify(item)}>
                                    修异常
                                  </Button>
                                )}
                                <Tooltip title="进入该批次表映射配置">
                                  <Button
                                    size="small"
                                    icon={<Settings2 size={13} strokeWidth={1.75} />}
                                    onClick={() => goConfig(item)}
                                  >
                                    配置
                                  </Button>
                                </Tooltip>
                              </>
                            ) : (
                              <Button
                                size="small"
                                type="primary"
                                icon={<Settings2 size={13} strokeWidth={1.75} />}
                                onClick={() => goConfig(item)}
                              >
                                去配置
                              </Button>
                            )}
                          </Space>
                        </div>
                      </div>
                    </Col>
                  );
                })}
              </Row>
            )}
          </Card>
        </>
      )}
    </div>
  );
}
