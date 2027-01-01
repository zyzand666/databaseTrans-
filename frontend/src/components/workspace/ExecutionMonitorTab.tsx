import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Drawer,
  Dropdown,
  Empty,
  Input,
  Modal,
  Pagination,
  Popconfirm,
  Progress,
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
  ArrowUpDown,
  Bug,
  Check,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  Clock,
  Copy,
  ExternalLink,
  Flag,
  Gauge,
  PanelLeftClose,
  PanelLeftOpen,
  Pause,
  Play,
  RefreshCw,
  RotateCw,
  Search,
  Sparkles,
  Square,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  BatchDetailPayload,
  LiveBatchMetrics,
  MigExecBatch,
  MigExecJobRun,
  MigExecShard,
  MigMappingJob,
  MigProject,
  PostSqlExecItem,
  TruncateTargetHit,
} from '../../types/migrator';
import { KpiCard, StatusPill, type PillTone } from '../ui/GeistUI';
import { copyTextToClipboard } from '../../utils/clipboard';
import TruncateConfirmModal from './TruncateConfirmModal';
import PipelineFlameBar, { PipelineFlameMicroStrip } from './PipelineFlameBar';
import PipelineProbeModal from './PipelineProbeModal';
import {
  formatPipelineMs,
  parsePipelineProfile,
  type PipelineProfileSummary,
} from '../../types/pipelineXRay';
import '../../styles/workspace-ux.css';
import '../../styles/pipeline-xray.css';

interface Props {
  project: MigProject;
  targetDsName?: string;
  selectedBatchId?: string;
  onSelectBatch: (batchId: string) => void;
  onOpenDirtyAndVerify: (batchId: string, targetTable?: string) => void;
}

const SHARD_COLLAPSE_LIMIT = 16;
const MONITOR_SIDEBAR_COLLAPSED_KEY = 'db_migrator_monitor_sidebar_collapsed';

const renderStatusPill = (
  status?: string,
  metrics?: { readRows?: number; writeRows?: number; dirtyRows?: number }
) => {
  const dirtyRows = metrics?.dirtyRows ?? 0;
  if (status === 'SUCCESS' && dirtyRows > 0) {
    return (
      <StatusPill tone="amber" dot>
        含异常
      </StatusPill>
    );
  }
  const map: Record<string, { tone: PillTone; label: string; pulse?: boolean }> = {
    SUCCESS: { tone: 'green', label: '已完成' },
    RUNNING: { tone: 'blue', label: '执行中', pulse: true },
    PENDING: { tone: 'neutral', label: '待执行' },
    PAUSED: { tone: 'amber', label: '已暂停' },
    PARTIAL_FAIL: { tone: 'amber', label: '部分失败' },
    FAILED: { tone: 'red', label: '失败' },
    FUSED: { tone: 'red', label: '异常过多已停' },
    CANCELLED: { tone: 'neutral', label: '已取消' },
  };
  const cfg = map[status || ''] || { tone: 'neutral', label: status || '-' };
  return (
    <StatusPill tone={cfg.tone} dot pulse={cfg.pulse}>
      {cfg.label}
    </StatusPill>
  );
};

function formatTimestamp(ts?: string): string {
  if (!ts) return '-';
  return ts.replace('T', ' ').replace(/\.\d+(Z|[+-]\d{2}:?\d{2})?$/, '').slice(0, 19);
}

function parseTimestampMs(ts?: string): number | null {
  if (!ts) return null;
  const normalized = ts.includes('T') ? ts : ts.replace(' ', 'T');
  const ms = Date.parse(normalized);
  return Number.isNaN(ms) ? null : ms;
}

function formatDuration(startTime?: string, endTime?: string, nowMs?: number): string {
  const start = parseTimestampMs(startTime);
  if (start === null) return '-';
  const end = endTime ? parseTimestampMs(endTime) : (nowMs ?? Date.now());
  if (end === null) return '-';
  const diffSec = Math.max(0, Math.floor((end - start) / 1000));
  if (diffSec < 60) return `${diffSec}s`;
  const h = Math.floor(diffSec / 3600);
  const m = Math.floor((diffSec % 3600) / 60);
  const s = diffSec % 60;
  if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m ${String(s).padStart(2, '0')}s`;
  return `${m}m ${String(s).padStart(2, '0')}s`;
}

function formatPrettyJson(raw?: string): string {
  if (!raw) return '-';
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

function parsePostSqlReport(raw?: string): PostSqlExecItem[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    if (Array.isArray(parsed)) return parsed as PostSqlExecItem[];
    if (parsed && Array.isArray(parsed.items)) return parsed.items as PostSqlExecItem[];
  } catch {
    // ignore malformed report json
  }
  return [];
}

function formatPostSqlElapsed(ms?: number): string {
  if (typeof ms !== 'number' || Number.isNaN(ms)) return '-';
  if (ms < 1000) return `${ms}ms`;
  return `${(ms / 1000).toFixed(ms >= 10000 ? 1 : 2)}s`;
}

function getPostSqlStatusMeta(status?: string): { tone: PillTone; label: string } {
  const st = (status || '').toUpperCase();
  if (st === 'SUCCESS') return { tone: 'green', label: '成功' };
  if (st === 'PARTIAL_WARN' || st === 'WARN_FAILED') return { tone: 'amber', label: '含警告' };
  if (st === 'FAILED') return { tone: 'red', label: '失败' };
  if (st === 'SKIPPED') return { tone: 'neutral', label: '已跳过' };
  return { tone: 'blue', label: status || '-' };
}

function parseJobDependsOn(job: MigMappingJob): string[] {
  if (job.dependsOnJson) {
    try {
      const parsed = JSON.parse(job.dependsOnJson);
      if (Array.isArray(parsed)) {
        return parsed.filter((x): x is string => typeof x === 'string' && x.trim().length > 0);
      }
    } catch {
      // fallback
    }
  }
  return [];
}

function getPrimaryTargetTable(job?: MigMappingJob): string | undefined {
  if (!job) return undefined;
  if (Array.isArray(job.targetTables) && job.targetTables.length > 0) {
    return job.targetTables[0];
  }
  if (job.jobName) {
    const arrowMatch = job.jobName.match(/^.+?\s*(?:->|→)\s*(.+)$/);
    if (arrowMatch) {
      const first = arrowMatch[1]
        .split(/[,，/]/)
        .map((s) => s.trim())
        .filter(Boolean)[0];
      if (first) return first;
    }
  }
  return undefined;
}

function getJobRunDurationMs(jr: MigExecJobRun): number {
  const start = parseTimestampMs(jr.startTime);
  if (start === null) return -1;
  const end = jr.endTime ? parseTimestampMs(jr.endTime) : Date.now();
  if (end === null) return -1;
  return Math.max(0, end - start);
}

function getJobRunFailRank(status: string): number {
  if (status === 'FAILED' || status === 'FUSED') return 0;
  if (status === 'PARTIAL_FAIL' || status === 'CANCELLED') return 1;
  if (status === 'RUNNING' || status === 'PENDING') return 2;
  if (status === 'PAUSED') return 3;
  return 4;
}

// Shared 1-second clock so 20-100+ running job timers use ONE single setInterval instead of N timers
const secondClockListeners = new Set<() => void>();
let secondClockTimer: number | null = null;
let sharedNowMs = Date.now();

function subscribeSharedSecondClock(cb: () => void): () => void {
  secondClockListeners.add(cb);
  if (secondClockTimer === null) {
    sharedNowMs = Date.now();
    secondClockTimer = window.setInterval(() => {
      if (!document.hidden) {
        sharedNowMs = Date.now();
        secondClockListeners.forEach((fn) => fn());
      }
    }, 1000);
  }
  return () => {
    secondClockListeners.delete(cb);
    if (secondClockListeners.size === 0 && secondClockTimer !== null) {
      window.clearInterval(secondClockTimer);
      secondClockTimer = null;
    }
  };
}

const ElapsedTimer = React.memo(function ElapsedTimer({
  startTime,
  endTime,
  running,
}: {
  startTime?: string;
  endTime?: string;
  running: boolean;
}) {
  const [nowMs, setNowMs] = useState<number>(() => sharedNowMs);

  useEffect(() => {
    if (!running) return;
    setNowMs(Date.now());
    return subscribeSharedSecondClock(() => setNowMs(sharedNowMs));
  }, [running]);

  return <>{formatDuration(startTime, endTime, running ? nowMs : undefined)}</>;
});

export default function ExecutionMonitorTab({
  project,
  targetDsName,
  selectedBatchId,
  onSelectBatch,
  onOpenDirtyAndVerify,
}: Props) {
  const navigate = useNavigate();
  const [batches, setBatches] = useState<MigExecBatch[]>([]);
  const [projectJobs, setProjectJobs] = useState<MigMappingJob[]>([]);
  const [jobNameMap, setJobNameMap] = useState<Record<string, string>>({});
  const [truncateHits, setTruncateHits] = useState<TruncateTargetHit[]>([]);
  const [pendingStartJobIds, setPendingStartJobIds] = useState<string[] | undefined>(undefined);
  const [pendingRunConfirm, setPendingRunConfirm] = useState<{
    jobIds?: string[];
    execJobs: MigMappingJob[];
    affectedJobs: MigMappingJob[];
    totalPendingFields: number;
  } | null>(null);
  const [startingNew, setStartingNew] = useState(false);
  const [activeId, setActiveId] = useState<string | undefined>(selectedBatchId);
  const [detail, setDetail] = useState<BatchDetailPayload | null>(null);
  const [live, setLive] = useState<LiveBatchMetrics | null>(null);
  const [loading, setLoading] = useState(false);
  const [detailLoading, setDetailLoading] = useState(false);
  const [actionLoading, setActionLoading] = useState<'pause' | 'resume' | 'cancel' | null>(null);

  // Auto-refresh & SSE connection state
  const [autoRefresh, setAutoRefresh] = useState(true);
  const [sseConnected, setSseConnected] = useState(false);
  const pollingInFlightRef = useRef(false);
  const [sidebarCollapsed, setSidebarCollapsed] = useState<boolean>(() => {
    try {
      return localStorage.getItem(MONITOR_SIDEBAR_COLLAPSED_KEY) === '1';
    } catch {
      return false;
    }
  });

  const toggleSidebarCollapsed = useCallback(() => {
    setSidebarCollapsed((prev) => {
      const next = !prev;
      try {
        localStorage.setItem(MONITOR_SIDEBAR_COLLAPSED_KEY, next ? '1' : '0');
      } catch {
        // ignore storage errors
      }
      return next;
    });
  }, []);

  // Guard refs to prevent redundant double-fetch when clicking a batch in sidebar
  const loadedProjectIdRef = useRef<string | undefined>(undefined);
  const loadedBatchIdRef = useRef<string | undefined>(undefined);

  // JobRun filtering, sorting & pagination
  const [jobRunFilter, setJobRunFilter] = useState<'ALL' | 'RUNNING' | 'FAILED' | 'SUCCESS'>('ALL');
  const [jobRunSort, setJobRunSort] = useState<'DEFAULT' | 'FAILED_FIRST' | 'SLOWEST' | 'MOST_DIRTY'>('DEFAULT');
  const [jobRunKeyword, setJobRunKeyword] = useState('');
  const [jobRunPage, setJobRunPage] = useState(1);
  const [jobRunPageSize, setJobRunPageSize] = useState(20);

  // Shard matrix inspection & per-jobRun UI toggles
  const [inspectShard, setInspectShard] = useState<{
    shard: MigExecShard & { idBlockJson?: string };
    jobDisplayName: string;
    siblings: MigExecShard[];
    targetTable?: string;
  } | null>(null);
  const [shardDetailLoading, setShardDetailLoading] = useState(false);
  const shardReqSeqRef = useRef(0);
  const [copiedError, setCopiedError] = useState(false);
  const [failedShardsOnlyMap, setFailedShardsOnlyMap] = useState<Record<string, boolean>>({});
  const [expandedShardsMap, setExpandedShardsMap] = useState<Record<string, boolean>>({});
  const [inspectPostSql, setInspectPostSql] = useState<{
    jobDisplayName: string;
    jobCode: string;
    status?: string;
    items: PostSqlExecItem[];
  } | null>(null);
  const [xrayJobRunId, setXrayJobRunId] = useState<string | null>(null);
  const [probeTarget, setProbeTarget] = useState<{
    jobId: string;
    jobCode: string;
    jobName: string;
  } | null>(null);

  const getJobRunProfile = useCallback(
    (jr: MigExecJobRun): PipelineProfileSummary | null => {
      const liveProfiles = (
        live as
          | (LiveBatchMetrics & {
              jobRunProfiles?: Record<string, PipelineProfileSummary | string>;
            })
          | null
      )?.jobRunProfiles;
      const liveRaw = liveProfiles?.[jr.id] ?? liveProfiles?.[String(jr.id)];
      if (liveRaw) {
        const parsedLive = parsePipelineProfile(liveRaw);
        if (parsedLive) return parsedLive;
      }
      return parsePipelineProfile(
        (jr as MigExecJobRun & { profileJson?: string | PipelineProfileSummary }).profileJson
      );
    },
    [live]
  );

  // Cache projectJobs & jobNameMap once per project.id (avoid re-fetching listJobs on every batch refresh / SSE done)
  useEffect(() => {
    let active = true;
    api
      .listJobs(project.id)
      .then((jobsList) => {
        if (!active) return;
        setProjectJobs(jobsList);
        const nameMap: Record<string, string> = {};
        jobsList.forEach((j) => {
          nameMap[j.jobCode] = j.jobName;
        });
        setJobNameMap(nameMap);
      })
      .catch(() => {
        if (active) {
          setProjectJobs([]);
          setJobNameMap({});
        }
      });
    return () => {
      active = false;
    };
  }, [project.id]);

  const jobByIdOrCode = useMemo(() => {
    const byId = new Map<string, MigMappingJob>();
    const byCode = new Map<string, MigMappingJob>();
    projectJobs.forEach((j) => {
      byId.set(j.id, j);
      byCode.set(j.jobCode, j);
    });
    return { byId, byCode };
  }, [projectJobs]);

  const activeXrayContext = useMemo(() => {
    if (!xrayJobRunId || !detail) return null;
    const jr = detail.jobRuns.find((item) => item.id === xrayJobRunId);
    if (!jr) return null;
    const shards: MigExecShard[] = detail.shardsByJobRun[jr.id] || [];
    const matchedJob = jobByIdOrCode.byId.get(jr.jobId) || jobByIdOrCode.byCode.get(jr.jobCode);
    const jobDisplayName = matchedJob?.jobName || jobNameMap[jr.jobCode] || jr.jobCode;
    const primaryTargetTable = getPrimaryTargetTable(matchedJob);
    const aggregateProfile = getJobRunProfile(jr);
    const shardProfiles = shards.map((sh) =>
      parsePipelineProfile(
        (sh as MigExecShard & { profileJson?: string | PipelineProfileSummary }).profileJson
      )
    );
    const wallTimes = shardProfiles
      .map((p) => p?.wallClockMs ?? 0)
      .filter((ms) => ms > 0);
    const avgShardWallMs =
      wallTimes.length > 0
        ? wallTimes.reduce((acc, v) => acc + v, 0) / wallTimes.length
        : 0;
    return {
      jr,
      shards,
      jobDisplayName,
      primaryTargetTable,
      aggregateProfile,
      shardProfiles,
      avgShardWallMs,
    };
  }, [xrayJobRunId, detail, jobByIdOrCode, jobNameMap, getJobRunProfile]);

  const syncBatchRowFromDetail = useCallback((det: BatchDetailPayload) => {
    const b = det.batch;
    const lm = det.liveMetrics;
    setBatches((prev) =>
      prev.map((row) =>
        row.id === b.id
          ? {
              ...row,
              status: lm?.status || b.status,
              finishedJobs: lm?.finishedJobs ?? b.finishedJobs,
              totalRead: lm?.totalRead ?? b.totalRead,
              totalWrite: lm?.totalWrite ?? b.totalWrite,
              totalDirty: lm?.totalDirty ?? b.totalDirty,
              endTime: b.endTime,
            }
          : row
      )
    );
  }, []);

  const syncBatchRowFromLive = useCallback((lm: LiveBatchMetrics) => {
    setBatches((prev) =>
      prev.map((row) =>
        row.id === lm.batchId
          ? {
              ...row,
              status: lm.status || row.status,
              finishedJobs: lm.finishedJobs ?? row.finishedJobs,
              totalRead: lm.totalRead ?? row.totalRead,
              totalWrite: lm.totalWrite ?? row.totalWrite,
              totalDirty: lm.totalDirty ?? row.totalDirty,
            }
          : row
      )
    );
  }, []);

  const fetchBatchDetail = useCallback(
    async (bid: string, showSpinner = false) => {
      if (showSpinner) setDetailLoading(true);
      try {
        const det = await api.getBatchDetail(bid);
        setDetail(det);
        setLive(det.liveMetrics);
        syncBatchRowFromDetail(det);
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '查询执行记录详情失败');
      } finally {
        if (showSpinner) setDetailLoading(false);
      }
    },
    [syncBatchRowFromDetail]
  );

  const loadBatches = useCallback(
    async (preferredBatchId?: string) => {
      setLoading(true);
      try {
        const list = await api.listBatches(project.id);
        setBatches(list);
        loadedProjectIdRef.current = project.id;

        const targetId =
          preferredBatchId ||
          (loadedBatchIdRef.current && list.some((b) => b.id === loadedBatchIdRef.current)
            ? loadedBatchIdRef.current
            : undefined) ||
          list[0]?.id;

        if (targetId) {
          loadedBatchIdRef.current = targetId;
          setActiveId(targetId);
          onSelectBatch(targetId);
          const det = await api.getBatchDetail(targetId);
          setDetail(det);
          setLive(det.liveMetrics);
          syncBatchRowFromDetail(det);
        } else {
          loadedBatchIdRef.current = undefined;
          setActiveId(undefined);
          setDetail(null);
          setLive(null);
        }
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '加载执行记录失败');
      } finally {
        setLoading(false);
      }
    },
    [project.id, onSelectBatch, syncBatchRowFromDetail]
  );

  useEffect(() => {
    if (loadedProjectIdRef.current !== project.id) {
      loadedBatchIdRef.current = undefined;
      setPendingRunConfirm(null);
      setJobRunFilter('ALL');
      setJobRunSort('DEFAULT');
      setJobRunKeyword('');
      setFailedShardsOnlyMap({});
      setExpandedShardsMap({});
      loadBatches(selectedBatchId);
      return;
    }
    if (selectedBatchId && selectedBatchId !== loadedBatchIdRef.current) {
      loadedBatchIdRef.current = selectedBatchId;
      setActiveId(selectedBatchId);
      setJobRunPage(1);
      setJobRunFilter('ALL');
      setJobRunSort('DEFAULT');
      setJobRunKeyword('');
      setFailedShardsOnlyMap({});
      setExpandedShardsMap({});
      // If the newly selected batch isn't in sidebar list yet (e.g. just started from DAG tab), refresh list too
      if (!batches.some((b) => b.id === selectedBatchId)) {
        loadBatches(selectedBatchId);
      } else {
        fetchBatchDetail(selectedBatchId, true);
      }
    }
  }, [project.id, selectedBatchId, batches, loadBatches, fetchBatchDetail]);

  const batch = detail?.batch;
  const effectiveStatus = live?.status || batch?.status;
  const isRunning = effectiveStatus === 'RUNNING' || effectiveStatus === 'PENDING';

  // SSE subscription & guarded polling (3000ms, paused while tab is hidden)
  useEffect(() => {
    if (!activeId || !detail) {
      setSseConnected(false);
      return;
    }
    const st = detail.batch.status;
    if ((st !== 'RUNNING' && st !== 'PENDING') || !autoRefresh) {
      setSseConnected(false);
      return;
    }

    let sseHealthy = false;
    let pollTickCount = 0;
    const es = new EventSource(`/api/batches/${activeId}/metrics/stream`);
    es.onopen = () => {
      sseHealthy = true;
      setSseConnected(true);
    };
    es.addEventListener('metrics', (ev) => {
      sseHealthy = true;
      try {
        const parsed = JSON.parse((ev as MessageEvent).data) as LiveBatchMetrics;
        setLive(parsed);
        syncBatchRowFromLive(parsed);
      } catch {
        // ignore malformed payload
      }
    });
    es.addEventListener('done', () => {
      sseHealthy = false;
      setSseConnected(false);
      es.close();
      loadBatches(activeId);
    });
    es.onerror = () => {
      sseHealthy = false;
      setSseConnected(false);
      es.close();
    };

    const pollOnce = (force = false) => {
      if (document.hidden || pollingInFlightRef.current) return;
      // While SSE is streaming live metrics smoothly, only reconcile full shard/jobRun detail every 12s (4x less load);
      // immediately fall back to 3s polling if SSE is disconnected.
      pollTickCount += 1;
      if (!force && sseHealthy && pollTickCount % 4 !== 0) return;
      pollingInFlightRef.current = true;
      api
        .getBatchDetail(activeId)
        .then((det) => {
          setDetail(det);
          setLive(det.liveMetrics);
          syncBatchRowFromDetail(det);
        })
        .catch(() => {
          // non-blocking poll failure
        })
        .finally(() => {
          pollingInFlightRef.current = false;
        });
    };

    const poll = window.setInterval(() => pollOnce(false), 3000);
    const onVisibilityChange = () => {
      if (!document.hidden) {
        pollOnce(true);
      }
    };
    document.addEventListener('visibilitychange', onVisibilityChange);

    return () => {
      setSseConnected(false);
      es.close();
      window.clearInterval(poll);
      document.removeEventListener('visibilitychange', onVisibilityChange);
      pollingInFlightRef.current = false;
    };
  }, [activeId, detail?.batch.status, autoRefresh, loadBatches, syncBatchRowFromDetail, syncBatchRowFromLive]);

  const handleSelectBatch = async (bid: string) => {
    if (bid === activeId && detail?.batch.id === bid) return;
    loadedBatchIdRef.current = bid;
    setActiveId(bid);
    setJobRunPage(1);
    onSelectBatch(bid);
    await fetchBatchDetail(bid, true);
  };

  const handleAction = async (action: 'pause' | 'resume' | 'cancel') => {
    if (!activeId) return;
    setActionLoading(action);
    try {
      if (action === 'pause') await api.pauseBatch(activeId);
      else if (action === 'resume') await api.resumeBatch(activeId);
      else await api.cancelBatch(activeId);
      message.success(
        action === 'resume'
          ? '已从断点继续执行未完成分片'
          : action === 'pause'
            ? '暂停指令已下发'
            : '取消指令已下发'
      );
      await loadBatches(activeId);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '操作失败');
    } finally {
      setActionLoading(null);
    }
  };

  const launchNewBatchConfirmed = async (jobIds?: string[]) => {
    const targetIds = jobIds ?? pendingStartJobIds;
    setStartingNew(true);
    try {
      const isPartial = Array.isArray(targetIds) && targetIds.length > 0;
      const b = await api.startBatch(project.id, isPartial ? targetIds : undefined);
      message.success(
        isPartial
          ? `已按最新配置重跑 ${targetIds.length} 个任务（新批次 ${b.batchNo}）`
          : `执行记录 ${b.batchNo} 已启动`
      );
      setTruncateHits([]);
      setPendingStartJobIds(undefined);
      loadedBatchIdRef.current = b.id;
      setActiveId(b.id);
      onSelectBatch(b.id);
      await loadBatches(b.id);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '发起执行失败');
    } finally {
      setStartingNew(false);
    }
  };

  const handleStartWithJobs = async (jobIds?: string[], skipPendingReviewPrompt = false) => {
    const isPartial = Array.isArray(jobIds) && jobIds.length > 0;
    setStartingNew(true);

    if (!skipPendingReviewPrompt) {
      let latestJobs = projectJobs;
      try {
        latestJobs = await api.listJobs(project.id, false, true);
        setProjectJobs(latestJobs);
        const nameMap: Record<string, string> = {};
        latestJobs.forEach((j) => {
          nameMap[j.jobCode] = j.jobName;
        });
        setJobNameMap(nameMap);
      } catch {
        // Fallback to cached projectJobs so transient fetch errors never block execution
      }
      const idSet = isPartial ? new Set(jobIds) : null;
      const execJobs = latestJobs.filter(
        (j) => j.enabled === 1 && (!idSet || idSet.has(j.id))
      );
      const affectedJobs = execJobs.filter((j) => (j.pendingReviewFieldCount || 0) > 0);
      const totalPendingFields = affectedJobs.reduce(
        (acc, j) => acc + (j.pendingReviewFieldCount || 0),
        0
      );
      if (totalPendingFields > 0) {
        setPendingRunConfirm({
          jobIds: isPartial ? jobIds : undefined,
          execJobs,
          affectedJobs,
          totalPendingFields,
        });
        setStartingNew(false);
        return;
      }
    }

    try {
      const hits = await api.checkTruncateTargets(project.id, isPartial ? jobIds : undefined);
      if (hits.length > 0) {
        setPendingStartJobIds(isPartial ? jobIds : undefined);
        setTruncateHits(hits);
        setStartingNew(false);
        return;
      }
    } catch (e: unknown) {
      setStartingNew(false);
      message.error(
        `安全预检失败，已拦截本次启动以防止误清目标表：${e instanceof Error ? e.message : '请检查服务连接后重试'}`
      );
      return;
    }
    await launchNewBatchConfirmed(isPartial ? jobIds : undefined);
  };

  const handleStartNew = async () => {
    await handleStartWithJobs(undefined);
  };

  const { failedJobIds, failedWithDownstreamIds } = useMemo(() => {
    const runs = detail?.jobRuns || [];
    const failedRuns = runs.filter((jr) =>
      ['FAILED', 'PARTIAL_FAIL', 'FUSED', 'CANCELLED'].includes(jr.status)
    );
    const directIds = Array.from(new Set(failedRuns.map((jr) => jr.jobId).filter(Boolean)));
    if (directIds.length === 0) {
      return { failedJobIds: [] as string[], failedWithDownstreamIds: [] as string[] };
    }
    const dependentsByCode = new Map<string, MigMappingJob[]>();
    projectJobs.forEach((j) => {
      parseJobDependsOn(j).forEach((prereq) => {
        if (prereq === j.jobCode) return;
        const arr = dependentsByCode.get(prereq) || [];
        arr.push(j);
        dependentsByCode.set(prereq, arr);
      });
    });
    const allIds = new Set<string>(directIds);
    const visitedCodes = new Set<string>(failedRuns.map((jr) => jr.jobCode));
    const queue = [...visitedCodes];
    while (queue.length > 0) {
      const code = queue.shift()!;
      const deps = dependentsByCode.get(code) || [];
      for (const child of deps) {
        if (visitedCodes.has(child.jobCode)) continue;
        visitedCodes.add(child.jobCode);
        if (child.enabled === 1) {
          allIds.add(child.id);
        }
        queue.push(child.jobCode);
      }
    }
    return {
      failedJobIds: directIds,
      failedWithDownstreamIds: Array.from(allIds),
    };
  }, [detail?.jobRuns, projectJobs]);

  const jobRunCounts = useMemo(() => {
    const runs = detail?.jobRuns || [];
    let running = 0;
    let failed = 0;
    let success = 0;
    for (const jr of runs) {
      if (jr.status === 'RUNNING' || jr.status === 'PENDING') running += 1;
      else if (['FAILED', 'PARTIAL_FAIL', 'FUSED', 'CANCELLED'].includes(jr.status)) failed += 1;
      else if (jr.status === 'SUCCESS') success += 1;
    }
    return { all: runs.length, running, failed, success };
  }, [detail?.jobRuns]);

  const filteredJobRuns = useMemo(() => {
    const runs = detail?.jobRuns || [];
    const kw = jobRunKeyword.trim().toLowerCase();
    const list = runs.filter((jr) => {
      if (jobRunFilter === 'RUNNING' && jr.status !== 'RUNNING' && jr.status !== 'PENDING') return false;
      if (
        jobRunFilter === 'FAILED' &&
        !['FAILED', 'PARTIAL_FAIL', 'FUSED', 'CANCELLED'].includes(jr.status)
      ) {
        return false;
      }
      if (jobRunFilter === 'SUCCESS' && jr.status !== 'SUCCESS') return false;
      if (kw) {
        const display = (jobNameMap[jr.jobCode] || '').toLowerCase();
        if (!jr.jobCode.toLowerCase().includes(kw) && !display.includes(kw)) return false;
      }
      return true;
    });
    if (jobRunSort === 'DEFAULT') return list;
    return [...list].sort((a, b) => {
      if (jobRunSort === 'FAILED_FIRST') {
        const rankDiff = getJobRunFailRank(a.status) - getJobRunFailRank(b.status);
        if (rankDiff !== 0) return rankDiff;
        return (b.dirtyRows || 0) - (a.dirtyRows || 0);
      }
      if (jobRunSort === 'SLOWEST') {
        return getJobRunDurationMs(b) - getJobRunDurationMs(a);
      }
      if (jobRunSort === 'MOST_DIRTY') {
        const dirtyDiff = (b.dirtyRows || 0) - (a.dirtyRows || 0);
        if (dirtyDiff !== 0) return dirtyDiff;
        return getJobRunFailRank(a.status) - getJobRunFailRank(b.status);
      }
      return 0;
    });
  }, [detail?.jobRuns, jobNameMap, jobRunFilter, jobRunKeyword, jobRunSort]);

  const pagedJobRuns = useMemo(() => {
    const start = (jobRunPage - 1) * jobRunPageSize;
    return filteredJobRuns.slice(start, start + jobRunPageSize);
  }, [filteredJobRuns, jobRunPage, jobRunPageSize]);

  const handleCopyShardError = async (text: string) => {
    try {
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(text);
      } else {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        document.body.removeChild(ta);
      }
      setCopiedError(true);
      message.success('已复制错误信息');
      window.setTimeout(() => setCopiedError(false), 1800);
    } catch {
      message.error('复制失败，请手动选中复制');
    }
  };

  const openShardModal = useCallback(
    async (
      sh: MigExecShard,
      jobDisplayName: string,
      siblings: MigExecShard[],
      targetTable?: string
    ) => {
      const seq = ++shardReqSeqRef.current;
      setCopiedError(false);
      setInspectShard({ shard: sh, jobDisplayName, siblings, targetTable });
      setShardDetailLoading(true);
      try {
        const full = await api.getShardDetail(sh.id);
        if (seq !== shardReqSeqRef.current) return;
        setInspectShard((prev) =>
          prev && prev.shard.id === full.id ? { ...prev, shard: full } : prev
        );
      } catch (e: unknown) {
        if (seq === shardReqSeqRef.current) {
          message.error(e instanceof Error ? e.message : '加载分片详情失败');
        }
      } finally {
        if (seq === shardReqSeqRef.current) {
          setShardDetailLoading(false);
        }
      }
    },
    []
  );

  const stepInspectShard = useCallback(
    (delta: number) => {
      if (!inspectShard || inspectShard.siblings.length <= 1) return;
      const idx = inspectShard.siblings.findIndex((s) => s.id === inspectShard.shard.id);
      if (idx < 0) return;
      const nextIdx = (idx + delta + inspectShard.siblings.length) % inspectShard.siblings.length;
      const nextShard = inspectShard.siblings[nextIdx];
      void openShardModal(
        nextShard,
        inspectShard.jobDisplayName,
        inspectShard.siblings,
        inspectShard.targetTable
      );
    },
    [inspectShard, openShardModal]
  );

  const closeShardModal = useCallback(() => {
    shardReqSeqRef.current += 1;
    setShardDetailLoading(false);
    setInspectShard(null);
  }, []);

  const canResume =
    batch && ['PAUSED', 'FAILED', 'PARTIAL_FAIL', 'CANCELLED'].includes(batch.status);
  const heapPct =
    live && live.heapMaxMb > 0 ? Math.round((live.heapUsedMb / live.heapMaxMb) * 100) : 0;

  const totalRead = live?.totalRead ?? batch?.totalRead ?? 0;
  const totalWrite = live?.totalWrite ?? batch?.totalWrite ?? 0;
  const totalDirty = live?.totalDirty ?? batch?.totalDirty ?? 0;
  const currentTps = Math.round(live?.currentTps || 0);
  const finishedJobs = live?.finishedJobs ?? batch?.finishedJobs ?? 0;
  const totalJobs = batch?.totalJobs ?? 0;
  const batchProgressPct = totalJobs > 0 ? Math.round((finishedJobs / totalJobs) * 100) : 0;

  const batchProgressColor =
    effectiveStatus === 'FAILED' || effectiveStatus === 'FUSED'
      ? 'var(--status-red)'
      : effectiveStatus === 'PARTIAL_FAIL' ||
          effectiveStatus === 'PAUSED' ||
          (effectiveStatus === 'SUCCESS' && totalDirty > 0)
        ? 'var(--status-amber)'
        : effectiveStatus === 'SUCCESS'
          ? 'var(--status-green)'
          : 'var(--brand-primary)';

  return (
    <div className="monitor-split">
      <div className={`monitor-split-sidebar ws-monitor-sidebar${sidebarCollapsed ? ' is-collapsed' : ''}`}>
        {sidebarCollapsed ? (
          <div className="ws-monitor-collapsed-rail">
            <Tooltip title="展开执行记录历史栏" placement="right">
              <Button
                size="small"
                aria-label="展开执行记录历史栏"
                icon={<PanelLeftOpen size={14} strokeWidth={1.9} />}
                onClick={toggleSidebarCollapsed}
              />
            </Tooltip>
            <span className="ws-monitor-collapsed-label">执行历史</span>
            <StatusPill tone="neutral" mono style={{ padding: '0 6px' }}>
              {batches.length}
            </StatusPill>
            <Tooltip title="发起全量迁移执行" placement="right">
              <Button
                size="small"
                type="primary"
                loading={startingNew}
                aria-label="发起全量迁移执行"
                icon={<Play size={12} strokeWidth={2} />}
                onClick={handleStartNew}
              />
            </Tooltip>
          </div>
        ) : (
        <Card
          title={
            <Space size={6}>
              <span>执行记录历史</span>
              <StatusPill tone="neutral" mono>
                {batches.length}
              </StatusPill>
            </Space>
          }
          size="small"
          styles={{ body: { padding: 0 } }}
          extra={
            <Space size={6}>
              <Tooltip title="收起执行历史栏，展开右侧全宽视图">
                <Button
                  size="small"
                  aria-label="收起执行历史栏"
                  icon={<PanelLeftClose size={13} strokeWidth={1.8} />}
                  onClick={toggleSidebarCollapsed}
                />
              </Tooltip>
              <Tooltip title="刷新执行记录与详情">
                <Button
                  size="small"
                  loading={loading}
                  aria-label="刷新执行记录与详情"
                  icon={<RefreshCw size={12} strokeWidth={1.8} />}
                  onClick={() => loadBatches(activeId)}
                />
              </Tooltip>
              <Tooltip title="发起全量迁移执行（如需仅执行部分任务，请在「配置表映射」勾选后运行）">
                <Button
                  size="small"
                  type="primary"
                  loading={startingNew}
                  icon={<Play size={12} strokeWidth={2} />}
                  onClick={handleStartNew}
                >
                  发起执行
                </Button>
              </Tooltip>
            </Space>
          }
        >
          <Table
            size="small"
            rowKey="id"
            loading={loading}
            pagination={{ pageSize: 8 }}
            dataSource={batches}
            rowClassName={(r) => (r.id === activeId ? 'geist-row-selected' : '')}
            onRow={(r) => ({
              onClick: () => handleSelectBatch(r.id),
              style: { cursor: 'pointer' },
            })}
            columns={[
              {
                title: '执行编号',
                dataIndex: 'batchNo',
                render: (v: string, r: MigExecBatch) => {
                  const isActiveRow = r.id === activeId;
                  const rowRead = isActiveRow ? totalRead : r.totalRead;
                  const rowWrite = isActiveRow ? totalWrite : r.totalWrite;
                  const rowDirty = isActiveRow ? totalDirty : r.totalDirty;
                  const rowStatus = isActiveRow ? effectiveStatus : r.status;
                  return (
                    <div style={{ minWidth: 0 }}>
                      <div
                        style={{
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'space-between',
                          gap: 6,
                          flexWrap: 'wrap',
                        }}
                      >
                        <div style={{ display: 'flex', alignItems: 'center', gap: 4, flexWrap: 'wrap', minWidth: 0 }}>
                          <span className="code-inline" style={{ fontSize: 'var(--fs-2xs)' }}>
                            {v}
                          </span>
                          <StatusPill tone={r.triggerType === 'SELECTED' ? 'blue' : 'neutral'} style={{ fontSize: 'var(--fs-2xs)', padding: '0 6px' }}>
                            {r.triggerType === 'SELECTED' ? `自选·${r.totalJobs}` : '全量'}
                          </StatusPill>
                        </div>
                        {renderStatusPill(rowStatus, {
                          readRows: rowRead,
                          writeRows: rowWrite,
                          dirtyRows: rowDirty,
                        })}
                      </div>
                      <div
                        className="mono"
                        style={{
                          display: 'flex',
                          flexWrap: 'wrap',
                          gap: '2px 8px',
                          fontSize: 'var(--fs-2xs)',
                          color: 'var(--text-muted)',
                          marginTop: 4,
                          lineHeight: 1.4,
                        }}
                      >
                        <span>读 {rowRead.toLocaleString()}</span>
                        <span style={{ color: 'var(--status-green-text)' }}>
                          写 {rowWrite.toLocaleString()}
                        </span>
                        <span style={{ color: rowDirty > 0 ? 'var(--status-red-text)' : undefined }}>
                          失败 {rowDirty.toLocaleString()}
                        </span>
                      </div>
                    </div>
                  );
                },
              },
            ]}
          />
        </Card>
        )}
      </div>

      <div className="monitor-split-main">
        {!detail || !batch ? (
          <Card loading={detailLoading}>
            <Empty description="暂无执行记录，请先在「配置表映射 & 执行顺序」中点击「开始全量迁移」" />
          </Card>
        ) : (
          <Space direction="vertical" style={{ width: '100%' }} size={14}>
            <Card
              size="small"
              loading={detailLoading}
              className="monitor-wrap-header-card"
              title={
                <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                  <Space size={8} wrap>
                    <span className="mono" style={{ fontWeight: 650 }}>
                      {batch.batchNo}
                    </span>
                    <StatusPill tone={batch.triggerType === 'SELECTED' ? 'blue' : 'neutral'}>
                      {batch.triggerType === 'SELECTED' ? `自选 (${batch.totalJobs}个任务)` : '全量'}
                    </StatusPill>
                    {renderStatusPill(effectiveStatus, {
                      readRows: totalRead,
                      writeRows: totalWrite,
                      dirtyRows: totalDirty,
                    })}
                    {isRunning && (
                      <Tooltip
                        title={
                          autoRefresh
                            ? '仅控制当前页面画面实时刷新，不影响后台迁移任务运行；点击可冻结画面便于排查'
                            : '当前画面已冻结（后台任务仍在正常运行），点击恢复实时推送'
                        }
                      >
                        <button
                          type="button"
                          className={`live-stream-btn${autoRefresh ? '' : ' is-paused'}`}
                          onClick={() => setAutoRefresh((v) => !v)}
                        >
                          <span
                            className={`geist-pill-dot${autoRefresh ? ' is-pulse' : ''}`}
                            style={{
                              color: autoRefresh
                                ? sseConnected
                                  ? 'var(--status-green)'
                                  : 'var(--accent-blue)'
                                : 'var(--text-subtle)',
                            }}
                          />
                          <span>
                            {!autoRefresh
                              ? '画面已冻结 · 点击恢复'
                              : sseConnected
                                ? 'LIVE 实时推送 · 点击冻结'
                                : '自动轮询中 · 点击冻结'}
                          </span>
                        </button>
                      </Tooltip>
                    )}
                  </Space>
                  <div
                    style={{
                      display: 'flex',
                      flexWrap: 'wrap',
                      alignItems: 'center',
                      gap: '2px 14px',
                      fontSize: 'var(--fs-xs)',
                      fontWeight: 400,
                      color: 'var(--text-muted)',
                    }}
                  >
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                      <Clock size={12} />
                      起：
                      <span className="mono" style={{ color: 'var(--text-secondary)' }}>
                        {formatTimestamp(batch.startTime || batch.createdAt)}
                      </span>
                    </span>
                    {batch.endTime && (
                      <span>
                        止：
                        <span className="mono" style={{ color: 'var(--text-secondary)' }}>
                          {formatTimestamp(batch.endTime)}
                        </span>
                      </span>
                    )}
                    <span>
                      {isRunning ? '已耗时' : '总耗时'}：
                      <b className="mono" style={{ color: 'var(--text-primary)' }}>
                        <ElapsedTimer startTime={batch.startTime} endTime={batch.endTime} running={isRunning} />
                      </b>
                    </span>
                  </div>
                </div>
              }
              extra={
                <Space size={6} wrap>
                  {isRunning && (
                    <>
                      <Popconfirm
                        title="确认暂停正在运行的迁移任务？"
                        description="当前分片完成后将安全挂起，后续可随时从中断处继续迁移。"
                        okText="确认暂停"
                        cancelText="取消"
                        onConfirm={() => handleAction('pause')}
                      >
                        <Button
                          size="small"
                          loading={actionLoading === 'pause'}
                          disabled={actionLoading !== null && actionLoading !== 'pause'}
                          icon={<Pause size={12} strokeWidth={2} />}
                        >
                          暂停任务
                        </Button>
                      </Popconfirm>
                      <Popconfirm
                        title="确认取消当前迁移执行？"
                        description="取消后将中止所有运行中的任务分片，已写入目标库的数据不会自动回滚。"
                        okText="确认取消"
                        cancelText="暂不"
                        okButtonProps={{ danger: true }}
                        onConfirm={() => handleAction('cancel')}
                      >
                        <Button
                          size="small"
                          danger
                          loading={actionLoading === 'cancel'}
                          disabled={actionLoading !== null && actionLoading !== 'cancel'}
                          icon={<Square size={12} strokeWidth={2} />}
                        >
                          取消执行
                        </Button>
                      </Popconfirm>
                    </>
                  )}
                  {canResume && (
                    <Button
                      size="small"
                      type="primary"
                      loading={actionLoading === 'resume'}
                      disabled={actionLoading !== null && actionLoading !== 'resume'}
                      icon={<RotateCw size={12} strokeWidth={2} />}
                      onClick={() => handleAction('resume')}
                    >
                      从中断处继续迁移
                    </Button>
                  )}
                  {!isRunning && failedJobIds.length > 0 && (
                    failedWithDownstreamIds.length > failedJobIds.length ? (
                      <Dropdown.Button
                        size="small"
                        loading={startingNew}
                        icon={<ChevronDown size={12} strokeWidth={2} />}
                        onClick={() => void handleStartWithJobs(failedJobIds)}
                        menu={{
                          items: [
                            {
                              key: 'only_failed',
                              label: `仅按最新配置重跑失败任务 (${failedJobIds.length} 个)`,
                            },
                            {
                              key: 'with_downstream',
                              label: `按最新配置重跑失败任务 + 含下游子树 (${failedWithDownstreamIds.length} 个)`,
                            },
                          ],
                          onClick: ({ key }) => {
                            void handleStartWithJobs(
                              key === 'with_downstream' ? failedWithDownstreamIds : failedJobIds
                            );
                          },
                        }}
                      >
                        <Space size={4}>
                          <Play size={12} strokeWidth={2} />
                          <span>
                            按最新配置重跑失败任务{' '}
                            <span className="mono">({failedJobIds.length})</span>
                          </span>
                        </Space>
                      </Dropdown.Button>
                    ) : (
                      <Tooltip title="修改完映射规则后，使用最新配置发起新批次重跑本次失败/熔断的任务">
                        <Button
                          size="small"
                          loading={startingNew}
                          icon={<Play size={12} strokeWidth={2} />}
                          onClick={() => void handleStartWithJobs(failedJobIds)}
                        >
                          按最新配置重跑失败任务{' '}
                          <span className="mono">({failedJobIds.length})</span>
                        </Button>
                      </Tooltip>
                    )
                  )}
                  <Button
                    size="small"
                    icon={<Bug size={13} strokeWidth={1.8} />}
                    onClick={() => onOpenDirtyAndVerify(batch.id)}
                  >
                    失败记录 <span className="mono">({totalDirty.toLocaleString()})</span> & 核对
                  </Button>
                </Space>
              }
            >
              <div className="geist-kpi-grid monitor-kpi-grid is-compact" style={{ marginBottom: 12 }}>
                <KpiCard
                  label="已读取老库行数"
                  value={totalRead.toLocaleString()}
                  sub={`已完成任务 ${finishedJobs.toLocaleString()}/${totalJobs.toLocaleString()}`}
                  dotTone="neutral"
                />
                <KpiCard
                  label="成功写入新库行数"
                  value={totalWrite.toLocaleString()}
                  sub="已提交入库"
                  dotTone="green"
                  valueTone="green"
                />
                <KpiCard
                  label="失败待处理记录"
                  value={totalDirty.toLocaleString()}
                  sub={totalDirty > 0 ? '可前往下一步在线修改并重传' : '全部正常，无失败记录'}
                  dotTone={totalDirty > 0 ? 'red' : 'green'}
                  valueTone={totalDirty > 0 ? 'red' : 'green'}
                />
                <KpiCard
                  label="当前迁移速度"
                  value={
                    <>
                      {currentTps.toLocaleString()}{' '}
                      <span
                        style={{
                          fontSize: 'var(--fs-sm)',
                          fontWeight: 500,
                          color: 'var(--text-muted)',
                        }}
                      >
                        条/秒
                      </span>
                    </>
                  }
                  sub={
                    <>
                      {isRunning ? '已耗时' : '总耗时'}{' '}
                      <ElapsedTimer startTime={batch.startTime} endTime={batch.endTime} running={isRunning} />
                    </>
                  }
                  dotTone="blue"
                  valueTone="blue"
                />
              </div>

              {/* Overall Batch Progress + JVM Memory Gauges (non-redundant) */}
              <div
                style={{
                  display: 'grid',
                  gridTemplateColumns: 'repeat(auto-fit, minmax(260px, 1fr))',
                  gap: 10,
                }}
              >
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    gap: 12,
                    padding: '8px 12px',
                    background: 'var(--bg-canvas)',
                    border: '1px solid var(--border-default)',
                    borderRadius: 8,
                  }}
                >
                  <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)', flexShrink: 0 }}>
                    本次执行总进度
                  </span>
                  <div style={{ flex: 1 }}>
                    <Progress
                      percent={batchProgressPct}
                      size="small"
                      showInfo={false}
                      status={isRunning ? 'active' : undefined}
                      strokeColor={batchProgressColor}
                    />
                  </div>
                  <span className="mono" style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                    {finishedJobs}/{totalJobs} ({batchProgressPct}%)
                  </span>
                </div>

                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    gap: 12,
                    padding: '8px 12px',
                    background: 'var(--bg-canvas)',
                    border: '1px solid var(--border-default)',
                    borderRadius: 8,
                  }}
                >
                  <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)', flexShrink: 0 }}>
                    程序内存占用
                  </span>
                  <div style={{ flex: 1 }}>
                    <Progress
                      percent={heapPct}
                      size="small"
                      showInfo={false}
                      strokeColor={heapPct > 80 ? 'var(--status-red)' : 'var(--brand-primary)'}
                    />
                  </div>
                  <span className="mono" style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                    {(live?.heapUsedMb ?? 0).toLocaleString()} / {(live?.heapMaxMb ?? 0).toLocaleString()} MB ({heapPct}%)
                  </span>
                </div>
              </div>
            </Card>

            {detail.jobRuns.length > 0 && (
              <div
                className="geist-card"
                style={{
                  padding: '8px 12px',
                  display: 'flex',
                  flexWrap: 'wrap',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                }}
              >
                <Space size={8} wrap>
                  <Segmented
                    size="small"
                    value={jobRunFilter}
                    onChange={(v) => {
                      setJobRunFilter(v as 'ALL' | 'RUNNING' | 'FAILED' | 'SUCCESS');
                      setJobRunPage(1);
                    }}
                    options={[
                      { value: 'ALL', label: `全部 (${jobRunCounts.all})` },
                      { value: 'RUNNING', label: `进行中 (${jobRunCounts.running})` },
                      { value: 'FAILED', label: `异常 (${jobRunCounts.failed})` },
                      { value: 'SUCCESS', label: `已完成 (${jobRunCounts.success})` },
                    ]}
                  />
                  <Input
                    size="small"
                    allowClear
                    style={{ width: 200 }}
                    prefix={<Search size={12} color="var(--text-subtle)" />}
                    placeholder="搜索任务名 / 编码..."
                    value={jobRunKeyword}
                    onChange={(e) => {
                      setJobRunKeyword(e.target.value);
                      setJobRunPage(1);
                    }}
                  />
                  <Select
                    size="small"
                    style={{ width: 136 }}
                    value={jobRunSort}
                    onChange={(v) => {
                      setJobRunSort(v);
                      setJobRunPage(1);
                    }}
                    suffixIcon={<ArrowUpDown size={12} color="var(--text-subtle)" />}
                    options={[
                      { value: 'DEFAULT', label: '默认顺序' },
                      { value: 'FAILED_FIRST', label: '失败优先' },
                      { value: 'SLOWEST', label: '耗时最慢' },
                      { value: 'MOST_DIRTY', label: '脏数据最多' },
                    ]}
                  />
                </Space>
                <Space size={10} wrap>
                  <span
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      flexWrap: 'wrap',
                      gap: 10,
                      fontSize: 'var(--fs-xs)',
                      color: 'var(--text-muted)',
                    }}
                  >
                    {[
                      { label: '已完成', color: 'var(--status-green)' },
                      { label: '进行中', color: 'var(--accent-blue)' },
                      { label: '已暂停', color: 'var(--status-amber)' },
                      { label: '失败', color: 'var(--status-red)' },
                      { label: '等待中', color: 'var(--text-subtle)' },
                    ].map((item) => (
                      <span
                        key={item.label}
                        style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}
                      >
                        <span
                          style={{
                            width: 7,
                            height: 7,
                            borderRadius: '50%',
                            background: item.color,
                            display: 'inline-block',
                          }}
                        />
                        {item.label}
                      </span>
                    ))}
                  </span>
                  {filteredJobRuns.length > jobRunPageSize && (
                    <Pagination
                      size="small"
                      current={jobRunPage}
                      pageSize={jobRunPageSize}
                      total={filteredJobRuns.length}
                      showSizeChanger
                      pageSizeOptions={[10, 20, 50, 100]}
                      showTotal={(t) => `共 ${t.toLocaleString()} 个任务`}
                      onChange={(p, ps) => {
                        setJobRunPage(p);
                        setJobRunPageSize(ps);
                      }}
                    />
                  )}
                </Space>
              </div>
            )}

            {detail.jobRuns.length > 0 && filteredJobRuns.length === 0 && (
              <Card size="small">
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description="当前筛选条件下没有匹配的任务执行记录"
                >
                  <Button
                    size="small"
                    onClick={() => {
                      setJobRunFilter('ALL');
                      setJobRunKeyword('');
                      setJobRunPage(1);
                    }}
                  >
                    重置筛选条件
                  </Button>
                </Empty>
              </Card>
            )}

            {pagedJobRuns.map((jr: MigExecJobRun) => {
              const shards: MigExecShard[] = detail.shardsByJobRun[jr.id] || [];
              const pct =
                jr.totalShards > 0 ? Math.round((jr.finishedShards / jr.totalShards) * 100) : 0;
              const matchedJob = jobByIdOrCode.byId.get(jr.jobId) || jobByIdOrCode.byCode.get(jr.jobCode);
              const jobDisplayName = matchedJob?.jobName || jobNameMap[jr.jobCode] || jr.jobCode;
              const primaryTargetTable = getPrimaryTargetTable(matchedJob);
              const isJobRunning = jr.status === 'RUNNING' || jr.status === 'PENDING';
              const isSingleStreamRunning =
                jr.status === 'RUNNING' &&
                pct === 0 &&
                (shards.some((s) => s.splitStrategy === 'SINGLE_STREAM') || jr.totalShards <= 1);

              const failedShardCount = shards.filter((s) => s.status === 'FAILED').length;
              const onlyFailedShards = Boolean(failedShardsOnlyMap[jr.id]);
              const visibleShardPool = onlyFailedShards
                ? shards.filter((s) => s.status === 'FAILED')
                : shards;
              const isShardsExpanded = Boolean(expandedShardsMap[jr.id]);
              const displayedShards =
                isShardsExpanded || visibleShardPool.length <= SHARD_COLLAPSE_LIMIT
                  ? visibleShardPool
                  : visibleShardPool.slice(0, SHARD_COLLAPSE_LIMIT);

              const progressColor =
                jr.status === 'FAILED' || jr.status === 'FUSED'
                  ? 'var(--status-red)'
                  : jr.status === 'PARTIAL_FAIL' ||
                      jr.status === 'PAUSED' ||
                      (jr.status === 'SUCCESS' && jr.dirtyRows > 0)
                    ? 'var(--status-amber)'
                    : jr.status === 'SUCCESS'
                      ? 'var(--status-green)'
                      : isSingleStreamRunning
                        ? 'var(--accent-blue)'
                        : 'var(--brand-primary)';

              const progressStatus =
                jr.status === 'FAILED' || jr.status === 'FUSED'
                  ? 'exception'
                  : isJobRunning
                    ? 'active'
                    : undefined;
              const jobProfile = getJobRunProfile(jr);

              return (
                <Card
                  key={jr.id}
                  size="small"
                  className="monitor-wrap-header-card"
                  title={
                    <div
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        gap: 8,
                        flexWrap: 'wrap',
                        minWidth: 0,
                      }}
                    >
                      <Tooltip title={`${jobDisplayName} (${jr.jobCode})`}>
                        <span
                          style={{
                            fontWeight: 600,
                            maxWidth: 260,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                            display: 'inline-block',
                          }}
                        >
                          {jobDisplayName}
                        </span>
                      </Tooltip>
                      <span style={{ flexShrink: 0 }}>
                        {renderStatusPill(jr.status, {
                          readRows: jr.readRows,
                          writeRows: jr.writeRows,
                          dirtyRows: jr.dirtyRows,
                        })}
                      </span>
                      {isSingleStreamRunning && (
                        <StatusPill tone="blue" dot pulse style={{ flexShrink: 0 }}>
                          流式迁移中
                        </StatusPill>
                      )}
                      {jr.seqSyncStatus && (
                        <StatusPill
                          tone={jr.seqSyncStatus === 'SUCCESS' ? 'blue' : 'amber'}
                          mono
                          style={{ flexShrink: 0 }}
                        >
                          序列同步: {jr.seqSyncStatus}
                        </StatusPill>
                      )}
                      {(() => {
                        const postSqlItems = parsePostSqlReport(jr.postSqlReportJson);
                        if (!jr.postSqlStatus && postSqlItems.length === 0) return null;
                        const meta = getPostSqlStatusMeta(jr.postSqlStatus);
                        const preCount = postSqlItems.filter(
                          (it) => (it.phase || 'POST').toUpperCase() === 'PRE'
                        ).length;
                        const postCount = postSqlItems.length - preCount;
                        const okCount = postSqlItems.filter((it) => it.status === 'SUCCESS').length;
                        const warnCount = postSqlItems.filter((it) => it.status === 'WARN_FAILED').length;
                        const failCount = postSqlItems.filter((it) => it.status === 'FAILED').length;
                        const skipCount = postSqlItems.filter((it) => it.status === 'SKIPPED').length;
                        const totalCount = postSqlItems.length;
                        const totalAffected = postSqlItems.reduce(
                          (acc, it) => acc + (Number(it.affectedRows) || 0),
                          0
                        );
                        const labelPrefix =
                          preCount > 0 && postCount > 0
                            ? `清洗SQL(前${preCount}·后${postCount})`
                            : preCount > 0
                              ? '迁前清洗'
                              : '迁后清洗';
                        let summaryText: string;
                        if (totalCount > 0) {
                          if ((jr.postSqlStatus || '').toUpperCase() === 'SKIPPED' || skipCount === totalCount) {
                            summaryText = `${labelPrefix}: 已跳过 ${totalCount}`;
                          } else if (okCount === totalCount) {
                            summaryText = `${labelPrefix}: 成功 ${okCount}/${totalCount} · ${totalAffected.toLocaleString()}行`;
                          } else {
                            const parts: string[] = [];
                            if (okCount > 0) parts.push(`成功 ${okCount}`);
                            if (warnCount > 0) parts.push(`含警告 ${warnCount}`);
                            if (failCount > 0) parts.push(`失败 ${failCount}`);
                            if (skipCount > 0) parts.push(`已跳过 ${skipCount}`);
                            const breakdown = parts.length > 0 ? parts.join(' / ') : `${okCount}/${totalCount}`;
                            summaryText =
                              okCount > 0 || totalAffected > 0
                                ? `${labelPrefix}: ${breakdown} · ${totalAffected.toLocaleString()}行`
                                : `${labelPrefix}: ${breakdown}`;
                          }
                        } else {
                          summaryText = `${labelPrefix}: ${meta.label}`;
                        }
                        return (
                          <Tooltip title="点击查看每条迁前/迁后清洗 SQL 的执行明细与 SQL 预览">
                            <button
                              type="button"
                              className="postsql-pill-btn"
                              onClick={() =>
                                setInspectPostSql({
                                  jobDisplayName,
                                  jobCode: jr.jobCode,
                                  status: jr.postSqlStatus,
                                  items: postSqlItems,
                                })
                              }
                            >
                              <StatusPill tone={meta.tone} mono>
                                <Sparkles size={10} strokeWidth={2} />
                                <span>{summaryText}</span>
                                <ChevronRight size={11} strokeWidth={2.2} className="postsql-pill-chevron" />
                              </StatusPill>
                            </button>
                          </Tooltip>
                        );
                      })()}
                    </div>
                  }
                  extra={
                    <Space
                      size={10}
                      wrap
                      className="mono"
                      style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}
                    >
                      <span>
                        读 <b style={{ color: 'var(--text-primary)' }}>{jr.readRows.toLocaleString()}</b>
                      </span>
                      <span>
                        写{' '}
                        <b style={{ color: 'var(--status-green-text)' }}>
                          {jr.writeRows.toLocaleString()}
                        </b>
                      </span>
                      <span>
                        失败{' '}
                        {jr.dirtyRows > 0 ? (
                          <Tooltip
                            title={`点击直达第 4 步「异常修复 & 数量核对」${primaryTargetTable ? `（自动定位目标表 ${primaryTargetTable}）` : '排查本次执行失败记录'}`}
                          >
                            <button
                              type="button"
                              onClick={() => onOpenDirtyAndVerify(batch.id, primaryTargetTable)}
                              style={{
                                border: 'none',
                                background: 'var(--status-red-soft)',
                                color: 'var(--status-red-text)',
                                fontWeight: 700,
                                padding: '0 6px',
                                borderRadius: 999,
                                cursor: 'pointer',
                                fontFamily: 'inherit',
                                fontSize: 'inherit',
                              }}
                            >
                              {jr.dirtyRows.toLocaleString()} ↗
                            </button>
                          </Tooltip>
                        ) : (
                          <b style={{ color: 'var(--text-secondary)' }}>0</b>
                        )}
                      </span>
                      <span>
                        均速{' '}
                        <b style={{ color: 'var(--text-primary)' }}>
                          {Math.round(jr.avgTps || 0).toLocaleString()}/s
                        </b>
                      </span>
                      {jr.startTime && (
                        <Tooltip
                          title={`开始: ${formatTimestamp(jr.startTime)}${jr.endTime ? ` · 结束: ${formatTimestamp(jr.endTime)}` : ''}`}
                        >
                          <span>
                            {isJobRunning ? '已耗时' : '耗时'}{' '}
                            <b style={{ color: 'var(--text-primary)' }}>
                              <ElapsedTimer startTime={jr.startTime} endTime={jr.endTime} running={isJobRunning} />
                            </b>
                          </span>
                        </Tooltip>
                      )}
                      <Tooltip title="展开该任务 5 段流水线瓶颈 X 光与分片火焰对比抽屉">
                        <Button
                          size="small"
                          icon={<Activity size={12} strokeWidth={1.9} />}
                          onClick={() => setXrayJobRunId(jr.id)}
                        >
                          瓶颈 X 光
                        </Button>
                      </Tooltip>
                      {jr.jobId && (
                        <Tooltip title="发起 10 秒链路极限探针，定位源读 / 转换 / 目标写硬件短板（目标写强制回滚零落库）">
                          <Button
                            size="small"
                            icon={<Gauge size={12} strokeWidth={1.9} />}
                            onClick={() =>
                              setProbeTarget({
                                jobId: jr.jobId,
                                jobCode: jr.jobCode,
                                jobName: jobDisplayName,
                              })
                            }
                          >
                            链路探针
                          </Button>
                        </Tooltip>
                      )}
                      {jr.jobId && (
                        <Tooltip title="直达该任务的字段映射编辑器调整规则">
                          <Button
                            size="small"
                            icon={<ExternalLink size={12} strokeWidth={1.8} />}
                            onClick={() => navigate(`/projects/${project.id}/jobs/${jr.jobId}/editor`)}
                          >
                            映射编辑器
                          </Button>
                        </Tooltip>
                      )}
                    </Space>
                  }
                >
                  {isSingleStreamRunning ? (
                    <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                      <div className="stream-progress-track" style={{ flex: 1 }}>
                        <div className="stream-progress-runner" />
                      </div>
                      <span
                        className="mono"
                        style={{
                          fontSize: 'var(--fs-xs)',
                          color: 'var(--accent-blue-text)',
                          fontWeight: 550,
                          whiteSpace: 'nowrap',
                        }}
                      >
                        流式迁移中 · 已写 {jr.writeRows.toLocaleString()} 行
                      </span>
                    </div>
                  ) : (
                    <Progress
                      percent={pct}
                      size="small"
                      strokeColor={progressColor}
                      status={progressStatus}
                    />
                  )}
                  <div className="xray-jobrun-strip">
                    <div className="xray-jobrun-strip-left">
                      <span className="xray-jobrun-strip-label">
                        <Activity size={13} strokeWidth={2} color="var(--brand-primary)" />
                        <span>瓶颈 X 光</span>
                      </span>
                      <PipelineFlameBar
                        profile={jobProfile}
                        mode="compact"
                        onClick={() => setXrayJobRunId(jr.id)}
                      />
                      {jobProfile?.summary && (
                        <span
                          style={{
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-muted)',
                            maxWidth: 460,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                          title={jobProfile.summary}
                        >
                          {jobProfile.summary}
                        </span>
                      )}
                    </div>
                    <Button
                      type="link"
                      size="small"
                      style={{ padding: '0 4px', fontSize: 'var(--fs-xs)' }}
                      onClick={() => setXrayJobRunId(jr.id)}
                    >
                      分片 X 光对比 ({shards.length}) ›
                    </Button>
                  </div>
                  {jr.errorMsg && jr.status !== 'SUCCESS' && (
                    <Alert type="error" message={jr.errorMsg} style={{ marginTop: 10 }} showIcon />
                  )}
                  <div
                    style={{
                      display: 'flex',
                      justifyContent: 'space-between',
                      alignItems: 'center',
                      flexWrap: 'wrap',
                      gap: 8,
                      fontSize: 'var(--fs-sm)',
                      color: 'var(--text-muted)',
                      marginTop: 10,
                    }}
                  >
                    <Space size={10} wrap>
                      <span>
                        并行任务分段进度（共 <span className="mono">{shards.length.toLocaleString()}</span> 段，点击分段查看详情）
                      </span>
                      {failedShardCount > 0 && (
                        <label
                          style={{
                            display: 'inline-flex',
                            alignItems: 'center',
                            gap: 5,
                            fontSize: 'var(--fs-xs)',
                            cursor: 'pointer',
                            color: 'var(--status-red-text)',
                          }}
                        >
                          <Switch
                            size="small"
                            checked={onlyFailedShards}
                            onChange={(checked) =>
                              setFailedShardsOnlyMap((prev) => ({ ...prev, [jr.id]: checked }))
                            }
                          />
                          <span>仅看失败分片 ({failedShardCount})</span>
                        </label>
                      )}
                    </Space>
                  </div>
                  <div className="shard-matrix">
                    {displayedShards.map((sh) => {
                      const shardProfile = parsePipelineProfile(
                        (sh as MigExecShard & { profileJson?: string | PipelineProfileSummary })
                          .profileJson
                      );
                      return (
                        <Tooltip
                          key={sh.id}
                          title={`点击查看详情 · 拆分: ${sh.splitStrategy} | 读 ${sh.readRows.toLocaleString()} / 写 ${sh.writeRows.toLocaleString()} / 失败 ${sh.dirtyRows.toLocaleString()}${shardProfile ? ` | 瓶颈: ${shardProfile.bottleneckLabel} (${formatPipelineMs(shardProfile.wallClockMs)})` : ''}${sh.errorMsg ? ' | 错误: ' + sh.errorMsg : ''}`}
                        >
                          <div
                            role="button"
                            tabIndex={0}
                            className={`shard-cell shard-${sh.status}`}
                            style={{ cursor: 'pointer' }}
                            onClick={() => openShardModal(sh, jobDisplayName, visibleShardPool, primaryTargetTable)}
                            onKeyDown={(e) => {
                              if (e.key === 'Enter' || e.key === ' ') {
                                e.preventDefault();
                                openShardModal(sh, jobDisplayName, visibleShardPool, primaryTargetTable);
                              }
                            }}
                          >
                            <span>第{sh.shardIndex + 1}段</span>
                            <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 450, opacity: 0.9 }}>
                              {sh.writeRows.toLocaleString()}行
                              {sh.dirtyRows > 0 ? `/${sh.dirtyRows.toLocaleString()}失败` : ''}
                            </span>
                            {shardProfile && <PipelineFlameMicroStrip profile={shardProfile} />}
                          </div>
                        </Tooltip>
                      );
                    })}
                  </div>
                  {visibleShardPool.length > SHARD_COLLAPSE_LIMIT && (
                    <div style={{ marginTop: 8, textAlign: 'center' }}>
                      <Button
                        type="link"
                        size="small"
                        icon={isShardsExpanded ? <ChevronUp size={13} /> : <ChevronDown size={13} />}
                        onClick={() =>
                          setExpandedShardsMap((prev) => ({
                            ...prev,
                            [jr.id]: !isShardsExpanded,
                          }))
                        }
                      >
                        {isShardsExpanded
                          ? `收起至前 ${SHARD_COLLAPSE_LIMIT} 段`
                          : `展开全部 ${visibleShardPool.length.toLocaleString()} 段分片`}
                      </Button>
                    </div>
                  )}
                </Card>
              );
            })}

            {filteredJobRuns.length > jobRunPageSize && (
              <div style={{ display: 'flex', justifyContent: 'flex-end', paddingTop: 4 }}>
                <Pagination
                  size="small"
                  current={jobRunPage}
                  pageSize={jobRunPageSize}
                  total={filteredJobRuns.length}
                  showSizeChanger
                  pageSizeOptions={[10, 20, 50, 100]}
                  showTotal={(t) => `共 ${t.toLocaleString()} 个任务`}
                  onChange={(p, ps) => {
                    setJobRunPage(p);
                    setJobRunPageSize(ps);
                  }}
                />
              </div>
            )}
          </Space>
        )}
      </div>

      {/* Shard detail inspection modal */}
      <Modal
        open={!!inspectShard}
        onCancel={closeShardModal}
        footer={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
            <Space size={6}>
              {inspectShard && inspectShard.siblings.length > 1 && (
                <>
                  <Button
                    size="small"
                    icon={<ChevronLeft size={13} />}
                    onClick={() => stepInspectShard(-1)}
                  >
                    上一段
                  </Button>
                  <Button
                    size="small"
                    icon={<ChevronRight size={13} />}
                    onClick={() => stepInspectShard(1)}
                  >
                    下一段
                  </Button>
                </>
              )}
              {inspectShard && inspectShard.shard.dirtyRows > 0 && batch && (
                <Button
                  size="small"
                  danger
                  icon={<Bug size={13} />}
                  onClick={() => {
                    const tbl = inspectShard.targetTable;
                    closeShardModal();
                    onOpenDirtyAndVerify(batch.id, tbl);
                  }}
                >
                  查看失败记录 ({inspectShard.shard.dirtyRows})
                </Button>
              )}
            </Space>
            <Button type="primary" size="small" onClick={closeShardModal}>
              关闭
            </Button>
          </div>
        }
        width="min(640px, 94vw)"
        title={
          inspectShard ? (
            <Space size={8} wrap>
              <span>{inspectShard.jobDisplayName}</span>
              <span className="code-inline">第 {inspectShard.shard.shardIndex + 1} 段</span>
              {renderStatusPill(inspectShard.shard.status, {
                readRows: inspectShard.shard.readRows,
                writeRows: inspectShard.shard.writeRows,
                dirtyRows: inspectShard.shard.dirtyRows,
              })}
            </Space>
          ) : (
            '分片详情'
          )
        }
      >
        {inspectShard && (
          <Spin spinning={shardDetailLoading}>
            <Space direction="vertical" style={{ width: '100%' }} size={12}>
              <Descriptions size="small" bordered column={2} styles={{ label: { whiteSpace: 'nowrap' } }}>
                <Descriptions.Item label="拆分策略">
                  <span className="mono">{inspectShard.shard.splitStrategy || '-'}</span>
                </Descriptions.Item>
                <Descriptions.Item label="重试次数">
                  <span className="mono">{(inspectShard.shard.retryCount ?? 0).toLocaleString()}</span>
                </Descriptions.Item>
                <Descriptions.Item label="读 / 写 / 失败">
                  <span className="mono">
                    {inspectShard.shard.readRows.toLocaleString()} /{' '}
                    {inspectShard.shard.writeRows.toLocaleString()} /{' '}
                    <span
                      style={{
                        color:
                          inspectShard.shard.dirtyRows > 0
                            ? 'var(--status-red-text)'
                            : 'var(--text-secondary)',
                      }}
                    >
                      {inspectShard.shard.dirtyRows.toLocaleString()}
                    </span>
                  </span>
                </Descriptions.Item>
                <Descriptions.Item label="耗时">
                  <span className="mono">
                    <ElapsedTimer
                      startTime={inspectShard.shard.startTime}
                      endTime={inspectShard.shard.endTime}
                      running={inspectShard.shard.status === 'RUNNING'}
                    />
                  </span>
                </Descriptions.Item>
                <Descriptions.Item label="开始时间">
                  <span className="mono" style={{ whiteSpace: 'nowrap' }}>
                    {formatTimestamp(inspectShard.shard.startTime)}
                  </span>
                </Descriptions.Item>
                <Descriptions.Item label="结束时间">
                  <span className="mono" style={{ whiteSpace: 'nowrap' }}>
                    {formatTimestamp(inspectShard.shard.endTime)}
                  </span>
                </Descriptions.Item>
              </Descriptions>

              {(() => {
                const singleShardProfile = parsePipelineProfile(
                  (
                    inspectShard.shard as MigExecShard & {
                      profileJson?: string | PipelineProfileSummary;
                    }
                  ).profileJson
                );
                if (!singleShardProfile) return null;
                return <PipelineFlameBar profile={singleShardProfile} mode="detailed" />;
              })()}

              <div>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                  分片范围定义 (splitRangeJson)：
                </div>
                <pre
                  className="mono"
                  style={{
                    margin: 0,
                    padding: '8px 10px',
                    borderRadius: 6,
                    background: 'var(--bg-canvas)',
                    border: '1px solid var(--border-default)',
                    fontSize: 'var(--fs-xs)',
                    maxHeight: 160,
                    overflow: 'auto',
                    whiteSpace: 'pre-wrap',
                    wordBreak: 'break-all',
                  }}
                >
                  {formatPrettyJson(inspectShard.shard.splitRangeJson)}
                </pre>
              </div>

              {inspectShard.shard.idBlockJson && (
                <div>
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                    ID 号段分配 (idBlockJson)：
                  </div>
                  <pre
                    className="mono"
                    style={{
                      margin: 0,
                      padding: '8px 10px',
                      borderRadius: 6,
                      background: 'var(--bg-canvas)',
                      border: '1px solid var(--border-default)',
                      fontSize: 'var(--fs-xs)',
                      maxHeight: 140,
                      overflow: 'auto',
                      whiteSpace: 'pre-wrap',
                      wordBreak: 'break-all',
                    }}
                  >
                    {formatPrettyJson(inspectShard.shard.idBlockJson)}
                  </pre>
                </div>
              )}

              {inspectShard.shard.errorMsg && (
                <div>
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      marginBottom: 6,
                    }}
                  >
                    <span
                      style={{
                        fontSize: 'var(--fs-xs)',
                        fontWeight: 600,
                        color: 'var(--status-red-text)',
                      }}
                    >
                      分片异常堆栈 / 错误信息：
                    </span>
                    <Button
                      size="small"
                      icon={copiedError ? <Check size={12} /> : <Copy size={12} />}
                      onClick={() => handleCopyShardError(inspectShard.shard.errorMsg || '')}
                    >
                      {copiedError ? '已复制' : '复制错误信息'}
                    </Button>
                  </div>
                  <div className="terminal-box" style={{ maxHeight: 200 }}>
                    {inspectShard.shard.errorMsg}
                  </div>
                </div>
              )}
            </Space>
          </Spin>
        )}
      </Modal>

      {/* Post-SQL execution report modal */}
      <Modal
        open={!!inspectPostSql}
        onCancel={() => setInspectPostSql(null)}
        width="min(860px, 94vw)"
        footer={
          <Button type="primary" size="small" onClick={() => setInspectPostSql(null)}>
            关闭
          </Button>
        }
        title={
          inspectPostSql ? (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 3, minWidth: 0, paddingRight: 24 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                <Sparkles size={15} strokeWidth={2} color="var(--brand-primary)" style={{ flexShrink: 0 }} />
                <span>目标表清洗 SQL 执行明细</span>
                {inspectPostSql.status && (
                  <StatusPill tone={getPostSqlStatusMeta(inspectPostSql.status).tone}>
                    {getPostSqlStatusMeta(inspectPostSql.status).label}
                  </StatusPill>
                )}
              </div>
              <div
                title={`${inspectPostSql.jobDisplayName} (${inspectPostSql.jobCode})`}
                style={{
                  fontSize: 'var(--fs-xs)',
                  fontWeight: 400,
                  color: 'var(--text-muted)',
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                  display: 'flex',
                  alignItems: 'center',
                  gap: 6,
                  minWidth: 0,
                }}
              >
                <span
                  style={{
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                    minWidth: 0,
                  }}
                >
                  {inspectPostSql.jobDisplayName}
                </span>
                <span className="code-inline" style={{ flexShrink: 0 }}>
                  {inspectPostSql.jobCode}
                </span>
              </div>
            </div>
          ) : (
            '目标表清洗 SQL 执行明细'
          )
        }
      >
        {inspectPostSql && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            {inspectPostSql.items.length === 0 ? (
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description="暂无清洗 SQL 明细记录"
              />
            ) : (
              <>
                {(() => {
                  const okCount = inspectPostSql.items.filter((i) => i.status === 'SUCCESS').length;
                  const warnCount = inspectPostSql.items.filter((i) => i.status === 'WARN_FAILED').length;
                  const failCount = inspectPostSql.items.filter((i) => i.status === 'FAILED').length;
                  const skipCount = inspectPostSql.items.filter((i) => i.status === 'SKIPPED').length;
                  const totalAffected = inspectPostSql.items.reduce(
                    (acc, it) => acc + (Number(it.affectedRows) || 0),
                    0
                  );
                  const totalElapsed = inspectPostSql.items.reduce(
                    (acc, it) => acc + (Number(it.elapsedMs) || 0),
                    0
                  );
                  return (
                    <div
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        flexWrap: 'wrap',
                        gap: 8,
                        padding: '8px 12px',
                        borderRadius: 8,
                        background: 'var(--bg-canvas)',
                        border: '1px solid var(--border-default)',
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-muted)',
                      }}
                    >
                      <Space size={14} wrap className="mono">
                        <span>
                          总步骤:{' '}
                          <b style={{ color: 'var(--text-primary)' }}>
                            {inspectPostSql.items.length}
                          </b>
                        </span>
                        {okCount > 0 && (
                          <span>
                            成功:{' '}
                            <b style={{ color: 'var(--status-green-text)' }}>{okCount}</b>
                          </span>
                        )}
                        {warnCount > 0 && (
                          <span>
                            含警告:{' '}
                            <b style={{ color: 'var(--status-amber-text)' }}>{warnCount}</b>
                          </span>
                        )}
                        {failCount > 0 && (
                          <span>
                            失败:{' '}
                            <b style={{ color: 'var(--status-red-text)' }}>{failCount}</b>
                          </span>
                        )}
                        {skipCount > 0 && (
                          <span>
                            已跳过:{' '}
                            <b style={{ color: 'var(--text-secondary)' }}>{skipCount}</b>
                          </span>
                        )}
                        <span>
                          累计影响行数:{' '}
                          <b style={{ color: 'var(--text-primary)' }}>
                            {totalAffected.toLocaleString()}
                          </b>
                        </span>
                        <span>
                          总耗时:{' '}
                          <b style={{ color: 'var(--text-primary)' }}>
                            {formatPostSqlElapsed(totalElapsed)}
                          </b>
                        </span>
                      </Space>
                    </div>
                  );
                })()}

                <div style={{ display: 'flex', flexDirection: 'column', gap: 12, maxHeight: '62vh', overflowY: 'auto' }}>
                  {(() => {
                    const preGroup = inspectPostSql.items.filter(
                      (i) => (i.phase || 'POST').toUpperCase() === 'PRE'
                    );
                    const postGroup = inspectPostSql.items.filter(
                      (i) => (i.phase || 'POST').toUpperCase() !== 'PRE'
                    );
                    const groups = [
                      {
                        key: 'PRE' as const,
                        title: '迁前清洗（Pre-SQL · 写入前执行）',
                        items: preGroup,
                      },
                      {
                        key: 'POST' as const,
                        title: '迁后清洗（Post-SQL · 写入与序列同步后执行）',
                        items: postGroup,
                      },
                    ].filter((g) => g.items.length > 0);

                    return groups.map((group) => (
                      <div key={group.key} style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                        <div className="form-section-title" style={{ marginBottom: 0 }}>
                          {group.title}
                          <span
                            className="mono"
                            style={{
                              marginLeft: 6,
                              fontWeight: 500,
                              color: 'var(--text-muted)',
                            }}
                          >
                            ({group.items.length})
                          </span>
                        </div>
                        {group.items.map((item, idx) => {
                          const stMeta = getPostSqlStatusMeta(item.status);
                          const isPre = group.key === 'PRE';
                          return (
                            <div
                              key={item.id || `${group.key}_${item.name}_${idx}`}
                              className="form-section-group"
                              style={{
                                marginBottom: 0,
                                padding: '10px 12px',
                                borderColor:
                                  item.status === 'FAILED'
                                    ? 'var(--status-red-border)'
                                    : item.status === 'WARN_FAILED'
                                      ? 'var(--status-amber-border)'
                                      : undefined,
                              }}
                            >
                              <div
                                style={{
                                  display: 'flex',
                                  alignItems: 'center',
                                  justifyContent: 'space-between',
                                  flexWrap: 'wrap',
                                  gap: 8,
                                  marginBottom: 6,
                                }}
                              >
                                <Space size={6} wrap>
                                  <StatusPill tone={isPre ? 'amber' : 'violet'} mono>
                                    {isPre ? `前#${idx + 1}` : `后#${idx + 1}`}
                                  </StatusPill>
                                  <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                                    {item.name || `${isPre ? '迁前' : '迁后'}清洗 ${idx + 1}`}
                                  </span>
                                  {item.targetTable && (
                                    <span className="code-inline">{item.targetTable}</span>
                                  )}
                                  {item.statementType && (
                                    <StatusPill tone="neutral" mono>
                                      {item.statementType}
                                    </StatusPill>
                                  )}
                                  <StatusPill tone={stMeta.tone} dot>
                                    {stMeta.label}
                                  </StatusPill>
                                </Space>
                                <Space
                                  size={12}
                                  className="mono"
                                  style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}
                                >
                                  <span>
                                    影响{' '}
                                    <b style={{ color: 'var(--text-primary)' }}>
                                      {(item.affectedRows ?? 0).toLocaleString()}
                                    </b>{' '}
                                    行
                                  </span>
                                  <span>
                                    耗时{' '}
                                    <b style={{ color: 'var(--text-primary)' }}>
                                      {formatPostSqlElapsed(item.elapsedMs)}
                                    </b>
                                  </span>
                                </Space>
                              </div>

                              {item.message && (
                                <div
                                  style={{
                                    fontSize: 'var(--fs-xs)',
                                    marginBottom: item.sqlPreview ? 6 : 0,
                                    color:
                                      item.status === 'FAILED'
                                        ? 'var(--status-red-text)'
                                        : item.status === 'WARN_FAILED'
                                          ? 'var(--status-amber-text)'
                                          : 'var(--text-secondary)',
                                    lineHeight: 1.5,
                                    whiteSpace: 'pre-wrap',
                                    wordBreak: 'break-word',
                                  }}
                                >
                                  {item.message}
                                </div>
                              )}

                              {item.sqlPreview && (
                                <div>
                                  <div
                                    style={{
                                      display: 'flex',
                                      alignItems: 'center',
                                      justifyContent: 'space-between',
                                      marginBottom: 4,
                                    }}
                                  >
                                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                      执行 SQL 预览
                                    </span>
                                    <Button
                                      size="small"
                                      type="text"
                                      icon={<Copy size={12} strokeWidth={1.9} />}
                                      onClick={async () => {
                                        const ok = await copyTextToClipboard(item.sqlPreview || '');
                                        if (ok) {
                                          message.success('已复制 SQL');
                                        } else {
                                          message.error('复制失败，请手动选中复制');
                                        }
                                      }}
                                      style={{
                                        height: 22,
                                        padding: '0 6px',
                                        fontSize: 'var(--fs-xs)',
                                        color: 'var(--text-secondary)',
                                      }}
                                    >
                                      复制 SQL
                                    </Button>
                                  </div>
                                  <pre
                                    className="terminal-box"
                                    style={{
                                      margin: 0,
                                      padding: '7px 10px',
                                      maxHeight: 150,
                                      overflow: 'auto',
                                      fontSize: 'var(--fs-2xs)',
                                    }}
                                  >
                                    {item.sqlPreview}
                                  </pre>
                                </div>
                              )}
                            </div>
                          );
                        })}
                      </div>
                    ));
                  })()}
                </div>
              </>
            )}
          </Space>
        )}
      </Modal>

      <Modal
        open={!!pendingRunConfirm}
        onCancel={() => !startingNew && setPendingRunConfirm(null)}
        width="min(560px, 94vw)"
        centered
        title={
          <Space size={8}>
            <Flag size={16} strokeWidth={2} color="var(--status-amber)" />
            <span>执行前待确认字段提醒</span>
          </Space>
        }
        footer={
          pendingRunConfirm && (
            <Space size={8} style={{ justifyContent: 'flex-end', width: '100%' }}>
              <Button disabled={startingNew} onClick={() => setPendingRunConfirm(null)}>
                取消
              </Button>
              <Button
                type="primary"
                loading={startingNew}
                icon={<Play size={13} strokeWidth={2} />}
                onClick={() => {
                  const next = pendingRunConfirm;
                  setPendingRunConfirm(null);
                  void handleStartWithJobs(next.jobIds, true);
                }}
              >
                仍继续执行
              </Button>
            </Space>
          )
        }
      >
        {pendingRunConfirm && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <Alert
              type="warning"
              showIcon
              message={
                <>
                  本次执行的 <span className="mono">{pendingRunConfirm.execJobs.length}</span> 个任务中共有{' '}
                  <span className="mono">{pendingRunConfirm.totalPendingFields}</span> 个字段处于「待确认」状态，请确认是否继续启动迁移
                </>
              }
              description="「待确认」标旗仅用于映射核对提醒，绝不阻断迁移执行。您可以点击下方任务进入映射编辑器复核，或点击「仍继续执行」继续进入后续安全预检。"
            />
            <div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                涉及待确认字段的任务（<span className="mono">{pendingRunConfirm.affectedJobs.length}</span> 个，点击直达映射编辑器）：
              </div>
              <div
                style={{
                  display: 'flex',
                  flexWrap: 'wrap',
                  gap: 6,
                  maxHeight: 160,
                  overflowY: 'auto',
                  padding: '8px 10px',
                  borderRadius: 8,
                  background: 'var(--bg-canvas)',
                  border: '1px solid var(--border-default)',
                }}
              >
                {pendingRunConfirm.affectedJobs.map((j) => (
                  <Tooltip key={j.id} title={`点击前往「${j.jobName}」的字段映射编辑器复核待确认字段`}>
                    <button
                      type="button"
                      onClick={() => {
                        setPendingRunConfirm(null);
                        navigate(`/projects/${project.id}/jobs/${j.id}/editor`);
                      }}
                      style={{
                        border: 'none',
                        background: 'transparent',
                        padding: 0,
                        cursor: 'pointer',
                        display: 'inline-flex',
                        borderRadius: 999,
                      }}
                    >
                      <StatusPill tone="amber" mono>
                        {j.jobName} · {j.pendingReviewFieldCount} 列
                      </StatusPill>
                    </button>
                  </Tooltip>
                ))}
              </div>
            </div>
          </Space>
        )}
      </Modal>

      {/* Pipeline Bottleneck X-Ray & Shard Flame Comparison Drawer */}
      <Drawer
        open={!!activeXrayContext}
        onClose={() => setXrayJobRunId(null)}
        width="min(860px, 92vw)"
        title={
          activeXrayContext ? (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                <Activity size={16} strokeWidth={2} color="var(--brand-primary)" />
                <span>流水线瓶颈 X 光</span>
                <span className="code-inline">{activeXrayContext.jr.jobCode}</span>
                {renderStatusPill(activeXrayContext.jr.status, {
                  readRows: activeXrayContext.jr.readRows,
                  writeRows: activeXrayContext.jr.writeRows,
                  dirtyRows: activeXrayContext.jr.dirtyRows,
                })}
              </div>
              <span
                style={{
                  fontSize: 'var(--fs-xs)',
                  fontWeight: 400,
                  color: 'var(--text-muted)',
                }}
              >
                {activeXrayContext.jobDisplayName}
              </span>
            </div>
          ) : (
            '流水线瓶颈 X 光'
          )
        }
      >
        {activeXrayContext && (
          <Space direction="vertical" style={{ width: '100%' }} size={14}>
            {activeXrayContext.aggregateProfile ? (
              <PipelineFlameBar
                profile={activeXrayContext.aggregateProfile}
                mode="detailed"
                extraActions={
                  activeXrayContext.jr.jobId ? (
                    <Button
                      size="small"
                      type="primary"
                      icon={<Gauge size={13} strokeWidth={2} />}
                      onClick={() =>
                        setProbeTarget({
                          jobId: activeXrayContext.jr.jobId,
                          jobCode: activeXrayContext.jr.jobCode,
                          jobName: activeXrayContext.jobDisplayName,
                        })
                      }
                    >
                      10 秒链路探针
                    </Button>
                  ) : undefined
                }
              />
            ) : (
              <div className="xray-detailed-card">
                <div className="xray-detailed-head">
                  <div>
                    <div className="xray-detailed-title-row">
                      <Activity size={15} strokeWidth={2} color="var(--brand-primary)" />
                      <span style={{ fontWeight: 650 }}>5 段流水线瓶颈 X 光</span>
                      <StatusPill tone="neutral">暂无剖析数据</StatusPill>
                    </div>
                    <div className="xray-detailed-meta">
                      当前任务尚未产生 5 段剖析数据（可能是历史版本执行记录或刚启动尚未完成首个分片），您可直接发起 10 秒链路极限探针提前摸底。
                    </div>
                  </div>
                  {activeXrayContext.jr.jobId && (
                    <Button
                      size="small"
                      type="primary"
                      icon={<Gauge size={13} strokeWidth={2} />}
                      onClick={() =>
                        setProbeTarget({
                          jobId: activeXrayContext.jr.jobId,
                          jobCode: activeXrayContext.jr.jobCode,
                          jobName: activeXrayContext.jobDisplayName,
                        })
                      }
                    >
                      10 秒链路探针
                    </Button>
                  )}
                </div>
              </div>
            )}

            <div>
              <div
                className="form-section-title"
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  marginBottom: 8,
                }}
              >
                <span>
                  分片火焰对比列表（共{' '}
                  <span className="mono">{activeXrayContext.shards.length}</span> 段）
                </span>
                {activeXrayContext.avgShardWallMs > 0 && (
                  <span
                    className="mono"
                    style={{ fontSize: 'var(--fs-xs)', fontWeight: 450, color: 'var(--text-muted)' }}
                  >
                    分片平均耗时 {formatPipelineMs(activeXrayContext.avgShardWallMs)}
                  </span>
                )}
              </div>

              <Table
                size="small"
                rowKey="id"
                pagination={
                  activeXrayContext.shards.length > 20 ? { pageSize: 20, size: 'small' } : false
                }
                dataSource={activeXrayContext.shards}
                columns={[
                  {
                    title: '分片',
                    dataIndex: 'shardIndex',
                    width: 82,
                    render: (idx: number) => (
                      <span className="code-inline">第 {idx + 1} 段</span>
                    ),
                  },
                  {
                    title: '状态',
                    dataIndex: 'status',
                    width: 96,
                    render: (st: string, sh: MigExecShard) =>
                      renderStatusPill(st, {
                        readRows: sh.readRows,
                        writeRows: sh.writeRows,
                        dirtyRows: sh.dirtyRows,
                      }),
                  },
                  {
                    title: '读 / 写 / 失败',
                    key: 'rows',
                    width: 160,
                    render: (_: unknown, sh: MigExecShard) => (
                      <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                        {sh.readRows.toLocaleString()} /{' '}
                        <span style={{ color: 'var(--status-green-text)' }}>
                          {sh.writeRows.toLocaleString()}
                        </span>
                        {sh.dirtyRows > 0 ? (
                          <span style={{ color: 'var(--status-red-text)' }}>
                            {' '}
                            / {sh.dirtyRows.toLocaleString()}
                          </span>
                        ) : null}
                      </span>
                    ),
                  },
                  {
                    title: '挂钟耗时',
                    key: 'wallClock',
                    width: 128,
                    render: (_: unknown, sh: MigExecShard) => {
                      const sp = parsePipelineProfile(
                        (sh as MigExecShard & { profileJson?: string | PipelineProfileSummary })
                          .profileJson
                      );
                      const wallMs = sp?.wallClockMs ?? 0;
                      const isSlow =
                        activeXrayContext.avgShardWallMs > 0 &&
                        wallMs >= activeXrayContext.avgShardWallMs * 1.8 &&
                        wallMs >= 200;
                      return (
                        <Space size={4} wrap>
                          <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                            {sp ? (
                              formatPipelineMs(sp.wallClockMs)
                            ) : (
                              <ElapsedTimer
                                startTime={sh.startTime}
                                endTime={sh.endTime}
                                running={sh.status === 'RUNNING'}
                              />
                            )}
                          </span>
                          {isSlow && (
                            <StatusPill tone="amber" style={{ fontSize: 'var(--fs-2xs)', padding: '0 5px' }}>
                              慢分片
                            </StatusPill>
                          )}
                        </Space>
                      );
                    },
                  },
                  {
                    title: '5 段瓶颈 X 光',
                    key: 'profile',
                    width: 196,
                    render: (_: unknown, sh: MigExecShard) => (
                      <PipelineFlameBar
                        profile={
                          (sh as MigExecShard & { profileJson?: string | PipelineProfileSummary })
                            .profileJson
                        }
                        mode="compact"
                        onClick={() =>
                          openShardModal(
                            sh,
                            activeXrayContext.jobDisplayName,
                            activeXrayContext.shards,
                            activeXrayContext.primaryTargetTable
                          )
                        }
                      />
                    ),
                  },
                  {
                    title: '操作',
                    key: 'action',
                    width: 68,
                    render: (_: unknown, sh: MigExecShard) => (
                      <Button
                        type="link"
                        size="small"
                        style={{ padding: 0 }}
                        onClick={() =>
                          openShardModal(
                            sh,
                            activeXrayContext.jobDisplayName,
                            activeXrayContext.shards,
                            activeXrayContext.primaryTargetTable
                          )
                        }
                      >
                        详情
                      </Button>
                    ),
                  },
                ]}
              />
            </div>
          </Space>
        )}
      </Drawer>

      <PipelineProbeModal
        open={!!probeTarget}
        jobId={probeTarget?.jobId}
        jobCode={probeTarget?.jobCode}
        jobName={probeTarget?.jobName}
        onClose={() => setProbeTarget(null)}
      />

      <TruncateConfirmModal
        open={truncateHits.length > 0}
        hits={truncateHits}
        loading={startingNew}
        projectName={project.name}
        targetDsName={targetDsName}
        targetSchema={project.targetSchema}
        onCancel={() => {
          setTruncateHits([]);
          setPendingStartJobIds(undefined);
        }}
        onConfirm={() => void launchNewBatchConfirmed()}
      />
    </div>
  );
}
