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
  Clock,
  FolderKanban,
  LayoutGrid,
  List,
  RefreshCw,
  Search,
  Settings2,
  Wrench,
  Zap,
} from 'lucide-react';
import { api } from '../api/client';
import type { BatchProgressItem, OverviewProgressPayload } from '../types/migrator';
import { KpiCard, PageHeader, StatusPill, type PillTone } from '../components/ui/GeistUI';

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

export default function OverviewMonitorPage() {
  const navigate = useNavigate();
  const [data, setData] = useState<OverviewProgressPayload | null>(null);
  const [loading, setLoading] = useState<boolean>(true);
  const [refreshing, setRefreshing] = useState<boolean>(false);
  const [autoRefresh, setAutoRefresh] = useState<boolean>(true);
  const [lastRefreshedAt, setLastRefreshedAt] = useState<string>('');
  const [statusFilter, setStatusFilter] = useState<'ALL' | 'RUNNING' | 'SUCCESS' | 'WARNING' | 'NOT_STARTED'>('ALL');
  const [keyword, setKeyword] = useState<string>('');
  const [viewMode, setViewMode] = useState<'table' | 'cards'>(() => {
    try {
      return window.localStorage.getItem('dbm.overview.viewMode') === 'cards' ? 'cards' : 'table';
    } catch {
      return 'table';
    }
  });

  const inFlightRef = useRef(false);

  const fetchOverview = useCallback(async (silent = false) => {
    if (inFlightRef.current) return;
    inFlightRef.current = true;
    if (!silent) setRefreshing(true);
    try {
      const res = await api.getOverviewBatchesProgress();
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

  const handleViewChange = (mode: 'table' | 'cards') => {
    setViewMode(mode);
    try {
      window.localStorage.setItem('dbm.overview.viewMode', mode);
    } catch {
      // ignore
    }
  };

  const summary = data?.summary;
  const allItems = data?.items ?? [];

  const statusCounts = useMemo(() => {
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

  const warningBatchCount = Math.max(statusCounts.warning, summary?.warningBatches ?? 0);

  const filteredItems = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    return allItems.filter((item) => {
      if (statusFilter === 'RUNNING' && !isRunningStatus(item.status)) return false;
      if (statusFilter === 'SUCCESS' && item.status !== 'SUCCESS') return false;
      if (statusFilter === 'WARNING' && !isWarningItem(item)) return false;
      if (statusFilter === 'NOT_STARTED' && item.status !== 'NOT_STARTED' && item.status !== 'CANCELLED') return false;
      if (!kw) return true;
      return (
        (item.projectName || '').toLowerCase().includes(kw) ||
        (item.projectCode || '').toLowerCase().includes(kw) ||
        (item.sourceSchema || '').toLowerCase().includes(kw) ||
        (item.targetSchema || '').toLowerCase().includes(kw) ||
        (item.sourceDsName || '').toLowerCase().includes(kw) ||
        (item.targetDsName || '').toLowerCase().includes(kw) ||
        (item.remark || '').toLowerCase().includes(kw)
      );
    });
  }, [allItems, statusFilter, keyword]);

  const goMonitor = (item: BatchProgressItem) => {
    const query = item.latestRunId ? `?tab=monitor&batchId=${item.latestRunId}` : '?tab=monitor';
    navigate(`/projects/${item.projectId}/workspace${query}`);
  };

  const goVerify = (item: BatchProgressItem) => {
    const query = item.latestRunId ? `?tab=verify&batchId=${item.latestRunId}` : '?tab=verify';
    navigate(`/projects/${item.projectId}/workspace${query}`);
  };

  const goConfig = (item: BatchProgressItem) => {
    navigate(`/projects/${item.projectId}/workspace?tab=dag`);
  };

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

  const columns = [
    {
      title: '迁移批次',
      key: 'batch',
      width: 240,
      render: (_: unknown, r: BatchProgressItem) => (
        <div style={{ minWidth: 0 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
            <a
              onClick={() => (r.latestRunId ? goMonitor(r) : goConfig(r))}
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
      width: 186,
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
  ];

  return (
    <div>
      <PageHeader
        title="迁移总览监控"
        subtitle="按各迁移批次「最新一轮执行记录」实时汇总全盘推进进度、数据吞吐与异常告警；点击任意批次可下钻查看实时详情"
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
            正在汇总各迁移批次进度...
          </span>
        </div>
      ) : (
        <>
          {/* 4-Card KPI Summary */}
          <div className="geist-kpi-grid" style={{ marginBottom: 16 }}>
            <KpiCard
              label="迁移批次推进"
              value={`${summary?.completedBatches ?? 0} / ${summary?.totalBatches ?? 0}`}
              sub={
                <Tooltip
                  title={`执行中 ${statusCounts.running} · 有异常 ${statusCounts.warning} · 未开始 ${statusCounts.notStarted}`}
                >
                  <span style={kpiSubEllipsisStyle}>
                    执行中 {statusCounts.running} · 异常 {statusCounts.warning} · 未开始 {statusCounts.notStarted}
                  </span>
                </Tooltip>
              }
              valueTone={
                statusCounts.running > 0
                  ? 'blue'
                  : warningBatchCount > 0
                    ? 'amber'
                    : (summary?.completedBatches ?? 0) > 0 && summary?.completedBatches === summary?.totalBatches
                      ? 'green'
                      : 'default'
              }
              icon={<FolderKanban size={14} strokeWidth={1.8} />}
            />
            <KpiCard
              label="映射任务总进度"
              value={`${summary?.completedJobs ?? 0} / ${summary?.totalEnabledJobs ?? 0}`}
              sub={
                <Tooltip
                  title={`总体任务完成率 ${summary?.overallProgressPct ?? 0}%（已启用 ${summary?.totalEnabledJobs ?? 0} / 共配置 ${summary?.totalJobs ?? 0} 个任务）`}
                >
                  <span style={kpiSubEllipsisStyle}>
                    完成率 {summary?.overallProgressPct ?? 0}% · 共 {summary?.totalJobs ?? 0} 个任务
                  </span>
                </Tooltip>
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
            <KpiCard
              label="最新一轮写入行数"
              value={formatRows(summary?.totalWriteRows)}
              sub={
                summary?.hasRunning && (summary?.totalCurrentTps ?? 0) > 0 ? (
                  <Tooltip
                    title={`实时总速率 ${Math.round(summary.totalCurrentTps).toLocaleString()} rows/s · 读 ${formatRows(summary.totalReadRows)} 行`}
                  >
                    <span style={kpiSubEllipsisStyle}>
                      {Math.round(summary.totalCurrentTps).toLocaleString()}/s · 读 {formatRows(summary.totalReadRows)}
                    </span>
                  </Tooltip>
                ) : (
                  <Tooltip
                    title={`累计读出 ${formatRows(summary?.totalReadRows)} 行 · 活跃批次历史共执行 ${summary?.totalRunCount ?? 0} 轮`}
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
            <KpiCard
              label="待修复异常记录"
              value={formatRows(summary?.totalPendingDirtyRows)}
              sub={
                warningBatchCount > 0 || (summary?.totalPendingDirtyRows ?? 0) > 0 ? (
                  <Tooltip
                    title={`涉及 ${warningBatchCount} 个异常/待修复批次 · 最新一轮累计异常 ${formatRows(summary?.totalDirtyRows)} 条`}
                  >
                    <span style={kpiSubEllipsisStyle}>
                      {warningBatchCount} 个异常批 · 累计异常 {formatRows(summary?.totalDirtyRows)}
                    </span>
                  </Tooltip>
                ) : (
                  <Tooltip title="各批次最新一轮均无待修复脏数据">
                    <span style={kpiSubEllipsisStyle}>各批次最新一轮无待修复异常</span>
                  </Tooltip>
                )
              }
              valueTone={(summary?.totalPendingDirtyRows ?? 0) > 0 || warningBatchCount > 0 ? 'red' : 'green'}
              icon={<AlertTriangle size={14} strokeWidth={1.8} />}
            />
          </div>

          {/* Global Progress Bar Card */}
          <Card
            size="small"
            style={{ marginBottom: 16 }}
            styles={{ body: { padding: '14px 18px' } }}
          >
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 12,
                flexWrap: 'wrap',
                marginBottom: 8,
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                  项目整体迁移进度
                </span>
                {summary?.hasRunning ? (
                  <StatusPill tone="blue" dot pulse>
                    {statusCounts.running} 个批次正在迁移
                  </StatusPill>
                ) : warningBatchCount > 0 ? (
                  <StatusPill tone="amber" dot>
                    {warningBatchCount} 个批次需关注
                  </StatusPill>
                ) : (summary?.totalBatches ?? 0) > 0 && summary?.completedBatches === summary?.totalBatches ? (
                  <StatusPill tone="green" dot>
                    全部批次已完成
                  </StatusPill>
                ) : (
                  <StatusPill tone="neutral" dot>
                    当前空闲
                  </StatusPill>
                )}
              </div>
              <div className="mono" style={{ fontSize: 'var(--fs-sm)', fontWeight: 600, color: 'var(--text-primary)' }}>
                {summary?.overallProgressPct ?? 0}%
                <span style={{ fontWeight: 400, color: 'var(--text-muted)', marginLeft: 8, fontSize: 'var(--fs-xs)' }}>
                  ({summary?.completedJobs ?? 0} / {summary?.totalEnabledJobs ?? 0} 启用任务)
                </span>
              </div>
            </div>
            <Progress
              percent={summary?.overallProgressPct ?? 0}
              showInfo={false}
              strokeColor={overallStrokeColor}
              trailColor={GEIST_PROGRESS_TOKENS.trail}
              strokeWidth={8}
              status={summary?.hasRunning ? 'active' : 'normal'}
            />
          </Card>

          {/* Filter Toolbar + Batch Progress List / Cards */}
          <Card
            size="small"
            title={
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <span>各迁移批次进度明细</span>
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 400 }}>
                  共 {filteredItems.length} / {allItems.length} 批
                </span>
              </div>
            }
            extra={
              <Space size={8} wrap>
                <Segmented
                  size="small"
                  value={statusFilter}
                  onChange={(v) => setStatusFilter(v as typeof statusFilter)}
                  options={[
                    { label: `全部 (${allItems.length})`, value: 'ALL' },
                    { label: `执行中 (${statusCounts.running})`, value: 'RUNNING' },
                    { label: `已完成 (${statusCounts.success})`, value: 'SUCCESS' },
                    { label: `有异常 (${statusCounts.warning})`, value: 'WARNING' },
                    { label: `未开始 (${statusCounts.notStarted})`, value: 'NOT_STARTED' },
                  ]}
                />
                <Input
                  size="small"
                  allowClear
                  style={{ width: 210 }}
                  placeholder="搜索批次名称 / 编码 / Schema..."
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  value={keyword}
                  onChange={(e) => setKeyword(e.target.value)}
                />
                <Segmented
                  size="small"
                  value={viewMode}
                  onChange={(v) => handleViewChange(v as 'table' | 'cards')}
                  options={[
                    { value: 'table', icon: <List size={13} style={{ verticalAlign: '-2px' }} /> },
                    { value: 'cards', icon: <LayoutGrid size={13} style={{ verticalAlign: '-2px' }} /> },
                  ]}
                />
              </Space>
            }
          >
            {filteredItems.length === 0 ? (
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description={
                  allItems.length === 0 ? '尚未创建任何迁移批次，请先前往「迁移批次管理」新建' : '当前筛选条件下暂无迁移批次'
                }
              >
                {allItems.length === 0 && (
                  <Button type="primary" onClick={() => navigate('/projects')}>
                    前往迁移批次管理
                  </Button>
                )}
              </Empty>
            ) : viewMode === 'table' ? (
              <Table
                rowKey="projectId"
                size="small"
                columns={columns}
                dataSource={filteredItems}
                pagination={{ pageSize: 15, showSizeChanger: true, showTotal: (t) => `共 ${t} 个迁移批次` }}
                scroll={{ x: 1064 }}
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
                    <Col xs={24} lg={12} key={item.projectId}>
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
                            <a
                              onClick={() => (item.latestRunId ? goMonitor(item) : goConfig(item))}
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
