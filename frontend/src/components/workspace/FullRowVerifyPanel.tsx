import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Card,
  Col,
  Drawer,
  Empty,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Progress,
  Row,
  Segmented,
  Select,
  Space,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  ChevronDown,
  ChevronUp,
  Clock,
  Download,
  FileSearch,
  Gauge,
  PauseCircle,
  Play,
  RefreshCw,
  ScanSearch,
  Search,
  ShieldAlert,
  ShieldCheck,
  SlidersHorizontal,
  Square,
  User,
  Wrench,
} from 'lucide-react';
import {
  fullRowVerifyApi,
  type ActiveFullVerifySummary,
  type FullVerifyCandidate,
  type FullVerifyDiffField,
  type FullVerifyDiffItem,
  type FullVerifyDiffPage,
  type FullVerifyDiffType,
  type FullVerifyRunDetail,
  type FullVerifyRunSummary,
  type FullVerifyStatus,
  type FullVerifyStrategy,
  type FullVerifyTableDetail,
  type FullVerifyTableStatus,
  type StartFullVerifyReq,
  type YieldOnMigrationMode,
} from '../../api/fullRowVerifyApi';
import { StatusPill, type PillTone } from '../ui/GeistUI';

export interface FullRowVerifyPanelProps {
  batchId?: string;
  batchNo?: string;
  startModalOpen: boolean;
  onOpenStartModal: () => void;
  onCloseStartModal: () => void;
  onActiveSummaryChange?: (active: ActiveFullVerifySummary | null) => void;
  onOpenRowXRay?: (targetTable?: string, pkValue?: string, lookupBy?: 'SOURCE_PK' | 'TARGET_PK') => void;
}

interface NormalizedDiffField {
  col: string;
  expected: string | null;
  actual: string | null;
}

interface StartConfigFormValues {
  yieldOnMigration: YieldOnMigrationMode;
  parallelTables: number;
  shardsPerTable: number;
  maxDiffPerTable: number;
  numericTolerance: number;
  ignoreNonDeterministic: boolean;
  ignoreTimestampTrailingZeros: boolean;
}

const ACTIVE_STATUS_SET = new Set<string>(['PENDING', 'RUNNING', 'PAUSED_FOR_MIGRATION']);
const UNREPAIRABLE_STRATEGIES = new Set<string>(['IDMAP_LOOKUP', 'MULTISET_HASH']);
const UNREPAIRABLE_STRATEGY_TIP = '当前比对策略暂不支持自动回写修复，请导出差异 CSV 核查';

export function isFullVerifyActiveStatus(status?: string | null): boolean {
  return Boolean(status && ACTIVE_STATUS_SET.has(status));
}

function isPassedStatus(status?: string | null): boolean {
  return status === 'PASSED' || status === 'PASS' || status === 'SUCCESS';
}

function isDiffStatus(status?: string | null): boolean {
  return status === 'DIFF' || status === 'PARTIAL_DIFF';
}

function isSelectedScopeMode(scopeMode?: string | null): boolean {
  return scopeMode === 'SELECTED' || scopeMode === 'SELECTED_TABLES';
}

function getCandidateRowKey(c: FullVerifyCandidate): string {
  return `${c.jobCode}::${c.targetTable}`;
}

function formatDuration(ms?: number | null): string {
  if (ms === null || ms === undefined || ms < 0) return '-';
  if (ms < 1000) return `${Math.round(ms)} ms`;
  const totalSec = Math.floor(ms / 1000);
  if (totalSec < 60) return `${(ms / 1000).toFixed(1)} 秒`;
  const mins = Math.floor(totalSec / 60);
  const secs = totalSec % 60;
  if (mins < 60) return `${mins} 分 ${secs} 秒`;
  const hrs = Math.floor(mins / 60);
  const remMins = mins % 60;
  return `${hrs} 小时 ${remMins} 分`;
}

function formatEta(etaSeconds?: number | null): string {
  if (etaSeconds === null || etaSeconds === undefined || etaSeconds < 0) return '-';
  if (etaSeconds === 0) return '即将完成';
  return formatDuration(etaSeconds * 1000);
}

function formatTimeShort(ts?: string | null): string {
  if (!ts) return '-';
  return ts.replace('T', ' ').slice(0, 19);
}

function formatOperator(name?: string | null, ip?: string | null): string {
  const n = name?.trim();
  const i = ip?.trim();
  if (n && i) return `${n} · ${i}`;
  if (n) return n;
  if (i) return i;
  return '本机终端';
}

function formatValueCell(val: string | null | undefined): string {
  if (val === null || val === undefined) return 'NULL';
  if (val === '') return '""';
  return val.length > 72 ? `${val.slice(0, 72)}…` : val;
}

function calcPercent(checked?: number, total?: number, status?: string): number {
  if (isPassedStatus(status) || isDiffStatus(status)) return 100;
  const c = checked ?? 0;
  const t = total ?? 0;
  if (t <= 0) return status === 'RUNNING' ? 5 : 0;
  return Math.min(100, Math.max(0, Math.round((c / t) * 1000) / 10));
}

function getRunStatusMeta(status?: FullVerifyStatus | string): {
  label: string;
  tone: PillTone;
  dot: boolean;
  pulse: boolean;
} {
  switch (status) {
    case 'PENDING':
      return { label: '启动排队中', tone: 'blue', dot: true, pulse: true };
    case 'RUNNING':
      return { label: '全量精校中', tone: 'blue', dot: true, pulse: true };
    case 'PAUSED_FOR_MIGRATION':
      return { label: '礼让迁移 · 已自动暂停', tone: 'amber', dot: true, pulse: true };
    case 'PASSED':
    case 'PASS':
    case 'SUCCESS':
      return { label: '全部一致', tone: 'green', dot: true, pulse: false };
    case 'DIFF':
    case 'PARTIAL_DIFF':
      return { label: '存在差异', tone: 'red', dot: true, pulse: false };
    case 'FAILED':
      return { label: '精校失败', tone: 'red', dot: true, pulse: false };
    case 'CANCELLED':
      return { label: '已取消', tone: 'neutral', dot: true, pulse: false };
    case 'INTERRUPTED':
      return { label: '服务重启中断', tone: 'amber', dot: true, pulse: false };
    default:
      return { label: status || '未知状态', tone: 'neutral', dot: false, pulse: false };
  }
}

function getTableStatusMeta(status?: FullVerifyTableStatus | string): {
  label: string;
  tone: PillTone;
  dot: boolean;
  pulse: boolean;
} {
  switch (status) {
    case 'PENDING':
      return { label: '等待调度', tone: 'neutral', dot: true, pulse: false };
    case 'RUNNING':
      return { label: '流式精校中', tone: 'blue', dot: true, pulse: true };
    case 'PAUSED_FOR_MIGRATION':
      return { label: '礼让暂停中', tone: 'amber', dot: true, pulse: true };
    case 'PASSED':
    case 'PASS':
    case 'SUCCESS':
      return { label: '全部一致', tone: 'green', dot: true, pulse: false };
    case 'DIFF':
    case 'PARTIAL_DIFF':
      return { label: '存在差异', tone: 'red', dot: true, pulse: false };
    case 'FAILED':
      return { label: '执行失败', tone: 'red', dot: true, pulse: false };
    case 'CANCELLED':
      return { label: '已取消', tone: 'neutral', dot: false, pulse: false };
    case 'INTERRUPTED':
      return { label: '已中断', tone: 'amber', dot: false, pulse: false };
    case 'SKIPPED':
      return { label: '已跳过', tone: 'neutral', dot: false, pulse: false };
    default:
      return { label: status || '-', tone: 'neutral', dot: false, pulse: false };
  }
}

function getStrategyMeta(
  strategy?: FullVerifyStrategy,
  strategyLabel?: string
): { label: string; tone: PillTone } {
  switch (strategy) {
    case 'SORT_MERGE_PK':
      return { label: strategyLabel || '单主键双指针归并', tone: 'blue' };
    case 'SORT_MERGE_COMPOSITE_PK':
      return { label: strategyLabel || '联合主键归并', tone: 'violet' };
    case 'IDMAP_LOOKUP':
      return { label: strategyLabel || 'IdMap 点查', tone: 'green' };
    case 'MULTISET_HASH':
      return { label: strategyLabel || '哈希频次', tone: 'amber' };
    default:
      return { label: strategyLabel || strategy || '未知策略', tone: 'neutral' };
  }
}

const DIFF_TYPE_META: Record<FullVerifyDiffType, { label: string; tone: PillTone }> = {
  MISSING_IN_TARGET: { label: '目标缺失', tone: 'red' },
  VALUE_MISMATCH: { label: '字段值不等', tone: 'amber' },
  EXTRA_IN_TARGET: { label: '目标多余', tone: 'violet' },
};

function parseSkippedCols(table: FullVerifyTableDetail): string[] {
  if (Array.isArray(table.skippedCols) && table.skippedCols.length > 0) {
    return table.skippedCols;
  }
  if (!table.skippedColsJson) return [];
  try {
    const parsed = JSON.parse(table.skippedColsJson);
    return Array.isArray(parsed) ? parsed.map(String) : [];
  } catch {
    return [];
  }
}

function stringifyMaybe(v: unknown): string | null {
  if (v === null || v === undefined) return null;
  if (typeof v === 'string') return v;
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
}

function normalizeDiffFieldObject(item: FullVerifyDiffField): NormalizedDiffField {
  const col = item.col || item.column || item.columnName || '-';
  const expected =
    item.expected !== undefined ? stringifyMaybe(item.expected) : stringifyMaybe(item.sourceVal);
  const actual =
    item.actual !== undefined ? stringifyMaybe(item.actual) : stringifyMaybe(item.targetVal);
  return { col, expected, actual };
}

function parseDiffFields(row: FullVerifyDiffItem): NormalizedDiffField[] {
  if (Array.isArray(row.diffFields) && row.diffFields.length > 0) {
    return row.diffFields.map(normalizeDiffFieldObject);
  }
  if (!row.diffFieldsJson) return [];
  try {
    const parsed: unknown = JSON.parse(row.diffFieldsJson);
    if (Array.isArray(parsed)) {
      return parsed.map((entry) =>
        entry && typeof entry === 'object'
          ? normalizeDiffFieldObject(entry as FullVerifyDiffField)
          : { col: '-', expected: stringifyMaybe(entry), actual: null }
      );
    }
    if (parsed && typeof parsed === 'object') {
      const obj = parsed as Record<string, unknown>;
      // Handle { expected: {...}, actual: {...} } snapshot format
      if (
        (obj.expected && typeof obj.expected === 'object') ||
        (obj.actual && typeof obj.actual === 'object')
      ) {
        const expObj = (obj.expected as Record<string, unknown> | null) || {};
        const actObj = (obj.actual as Record<string, unknown> | null) || {};
        const keys = Array.from(new Set([...Object.keys(expObj), ...Object.keys(actObj)]));
        return keys.map((k) => ({
          col: k,
          expected: stringifyMaybe(expObj[k]),
          actual: stringifyMaybe(actObj[k]),
        }));
      }
      // Handle map { colName: { expected, actual } } or flat row map { colName: val }
      return Object.entries(obj).map(([col, val]) => {
        if (val && typeof val === 'object' && ('expected' in val || 'actual' in val || 'sourceVal' in val || 'targetVal' in val)) {
          const nested = val as FullVerifyDiffField;
          return {
            col,
            expected:
              nested.expected !== undefined
                ? stringifyMaybe(nested.expected)
                : stringifyMaybe(nested.sourceVal),
            actual:
              nested.actual !== undefined
                ? stringifyMaybe(nested.actual)
                : stringifyMaybe(nested.targetVal),
          };
        }
        return row.diffType === 'EXTRA_IN_TARGET'
          ? { col, expected: null, actual: stringifyMaybe(val) }
          : { col, expected: stringifyMaybe(val), actual: null };
      });
    }
    return [];
  } catch {
    return [];
  }
}

export default function FullRowVerifyPanel({
  batchId,
  batchNo,
  startModalOpen,
  onOpenStartModal,
  onCloseStartModal,
  onActiveSummaryChange,
  onOpenRowXRay,
}: FullRowVerifyPanelProps) {
  const [activeRun, setActiveRun] = useState<ActiveFullVerifySummary | null>(null);
  const [runs, setRuns] = useState<FullVerifyRunSummary[]>([]);
  const [selectedRunId, setSelectedRunId] = useState<string | undefined>(undefined);
  const [runDetail, setRunDetail] = useState<FullVerifyRunDetail | null>(null);
  const [loadingRuns, setLoadingRuns] = useState(false);
  const [loadingDetail, setLoadingDetail] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [tableSearch, setTableSearch] = useState('');
  const [onlyDiffTables, setOnlyDiffTables] = useState(false);

  // Start Config Modal state
  const [candidates, setCandidates] = useState<FullVerifyCandidate[]>([]);
  const [loadingCandidates, setLoadingCandidates] = useState(false);
  const [scopeMode, setScopeMode] = useState<'FULL' | 'SELECTED'>('FULL');
  const [selectedCandidateKeys, setSelectedCandidateKeys] = useState<string[]>([]);
  const [candidateSearch, setCandidateSearch] = useState('');
  const [candidateSort, setCandidateSort] = useState<'ROWS_DESC' | 'NAME_ASC'>('ROWS_DESC');
  const [paramsExpanded, setParamsExpanded] = useState(true);
  const [starting, setStarting] = useState(false);
  const [startForm] = Form.useForm<StartConfigFormValues>();

  // Diff Details Drawer state
  const [diffDrawerTable, setDiffDrawerTable] = useState<FullVerifyTableDetail | null>(null);
  const [diffPage, setDiffPage] = useState<FullVerifyDiffPage | null>(null);
  const [loadingDiffs, setLoadingDiffs] = useState(false);
  const [diffTypeFilter, setDiffTypeFilter] = useState<FullVerifyDiffType | ''>('');
  const [diffKeyword, setDiffKeyword] = useState('');
  const [diffKeywordInput, setDiffKeywordInput] = useState('');
  const [diffCurrentPage, setDiffCurrentPage] = useState(1);
  const [diffPageSize, setDiffPageSize] = useState(20);
  const [selectedDiffIds, setSelectedDiffIds] = useState<string[]>([]);
  const [repairing, setRepairing] = useState(false);
  const [exportingCsv, setExportingCsv] = useState(false);

  const onActiveSummaryChangeRef = useRef(onActiveSummaryChange);
  onActiveSummaryChangeRef.current = onActiveSummaryChange;
  const wasActiveRef = useRef(false);
  const batchIdRef = useRef(batchId);
  batchIdRef.current = batchId;
  const selectedRunIdRef = useRef(selectedRunId);
  selectedRunIdRef.current = selectedRunId;
  const diffReqSeqRef = useRef(0);
  const activeDrawerTableIdRef = useRef<string | null>(null);
  const pollInFlightRef = useRef(false);

  const updateActiveRun = useCallback((next: ActiveFullVerifySummary | null) => {
    setActiveRun(next);
    onActiveSummaryChangeRef.current?.(next);
  }, []);

  const fetchActive = useCallback(async (): Promise<ActiveFullVerifySummary | null> => {
    try {
      const res = await fullRowVerifyApi.getActiveFullVerify();
      updateActiveRun(res || null);
      return res || null;
    } catch {
      return null;
    }
  }, [updateActiveRun]);

  const fetchRunDetail = useCallback(async (bid: string, rid: string, silent = false) => {
    if (!silent) setLoadingDetail(true);
    try {
      const detail = await fullRowVerifyApi.getRunDetail(bid, rid);
      if (batchIdRef.current === bid && selectedRunIdRef.current === rid) {
        setRunDetail(detail);
      }
      return detail;
    } catch (e: unknown) {
      if (!silent) {
        message.error(e instanceof Error ? e.message : '加载全量精校详情失败');
      }
      return null;
    } finally {
      if (!silent) setLoadingDetail(false);
    }
  }, []);

  const fetchRunsForBatch = useCallback(
    async (bid: string, preferredRunId?: string, silent = false) => {
      if (!silent) setLoadingRuns(true);
      try {
        const list = (await fullRowVerifyApi.listRuns(bid)) || [];
        if (batchIdRef.current !== bid) return;
        setRuns(list);
        if (list.length === 0) {
          setSelectedRunId(undefined);
          setRunDetail(null);
          return;
        }
        const activeInBatch = list.find((r) => isFullVerifyActiveStatus(r.status));
        const keepCurrent =
          preferredRunId && list.some((r) => String(r.id) === String(preferredRunId))
            ? preferredRunId
            : selectedRunIdRef.current && list.some((r) => String(r.id) === String(selectedRunIdRef.current))
              ? selectedRunIdRef.current
              : undefined;
        const pickId = preferredRunId
          ? keepCurrent || list[0].id
          : activeInBatch?.id || keepCurrent || list[0].id;
        setSelectedRunId(pickId);
        selectedRunIdRef.current = pickId;
        await fetchRunDetail(bid, pickId, silent);
      } catch (e: unknown) {
        if (!silent) {
          message.error(e instanceof Error ? e.message : '加载全量精校历史记录失败');
        }
      } finally {
        if (!silent) setLoadingRuns(false);
      }
    },
    [fetchRunDetail]
  );

  // Initial load & batch switch
  useEffect(() => {
    diffReqSeqRef.current += 1;
    activeDrawerTableIdRef.current = null;
    setDiffDrawerTable(null);
    setDiffPage(null);
    setLoadingDiffs(false);
    setSelectedDiffIds([]);
    setSelectedRunId(undefined);
    selectedRunIdRef.current = undefined;
    setRunDetail(null);
    setRuns([]);
    setCandidates([]);
    setSelectedCandidateKeys([]);
    setLoadingCandidates(false);

    void fetchActive();
    if (batchId) {
      void fetchRunsForBatch(batchId);
    }
  }, [batchId, fetchActive, fetchRunsForBatch]);

  // 2.5s polling strictly while a run is active globally or on the currently viewed run
  const shouldPoll =
    isFullVerifyActiveStatus(activeRun?.status) || isFullVerifyActiveStatus(runDetail?.status);

  useEffect(() => {
    if (!shouldPoll) {
      if (wasActiveRef.current && batchId) {
        wasActiveRef.current = false;
        void fetchRunsForBatch(batchId, selectedRunIdRef.current, true);
      }
      return;
    }
    wasActiveRef.current = true;
    const timer = window.setInterval(async () => {
      if (pollInFlightRef.current) return;
      pollInFlightRef.current = true;
      try {
        const latestActive = await fetchActive();
        const curBatch = batchIdRef.current;
        const curRunId = selectedRunIdRef.current;
        if (curBatch) {
          if (curRunId) {
            const det = await fetchRunDetail(curBatch, curRunId, true);
            if (det && !isFullVerifyActiveStatus(det.status)) {
              await fetchRunsForBatch(curBatch, curRunId, true);
            }
          } else if (latestActive && String(latestActive.batchId) === String(curBatch)) {
            await fetchRunsForBatch(curBatch, latestActive.runId, true);
          }
        }
      } finally {
        pollInFlightRef.current = false;
      }
    }, 2500);

    return () => window.clearInterval(timer);
  }, [shouldPoll, batchId, fetchActive, fetchRunDetail, fetchRunsForBatch]);

  // Load candidates when Start Modal opens
  useEffect(() => {
    if (!startModalOpen || !batchId) {
      setLoadingCandidates(false);
      return;
    }
    let cancelled = false;
    setScopeMode('FULL');
    setSelectedCandidateKeys([]);
    setCandidateSearch('');
    setCandidateSort('ROWS_DESC');
    setParamsExpanded(true);
    startForm.setFieldsValue({
      yieldOnMigration: 'PAUSE',
      parallelTables: 2,
      shardsPerTable: 8,
      maxDiffPerTable: 10000,
      numericTolerance: 0.0001,
      ignoreNonDeterministic: true,
      ignoreTimestampTrailingZeros: true,
    });
    void fetchActive();
    setCandidates([]);
    setLoadingCandidates(true);
    fullRowVerifyApi
      .listCandidates(batchId)
      .then((list) => {
        if (cancelled) return;
        setCandidates(Array.isArray(list) ? list : []);
      })
      .catch((e: unknown) => {
        if (cancelled) return;
        setCandidates([]);
        message.error(e instanceof Error ? e.message : '加载可精校表清单失败');
      })
      .finally(() => {
        if (!cancelled) {
          setLoadingCandidates(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [startModalOpen, batchId, startForm, fetchActive]);

  const filteredCandidates = useMemo(() => {
    const kw = candidateSearch.trim().toLowerCase();
    const list = kw
      ? candidates.filter(
          (c) =>
            c.targetTable.toLowerCase().includes(kw) ||
            (c.jobCode || '').toLowerCase().includes(kw) ||
            (c.jobName || '').toLowerCase().includes(kw)
        )
      : candidates;
    return [...list].sort((a, b) => {
      if (candidateSort === 'NAME_ASC') {
        return a.targetTable.localeCompare(b.targetTable);
      }
      return (b.estimatedRows || 0) - (a.estimatedRows || 0);
    });
  }, [candidates, candidateSearch, candidateSort]);

  const totalCandidateRows = useMemo(
    () => candidates.reduce((acc, c) => acc + (c.estimatedRows || 0), 0),
    [candidates]
  );

  const selectedCandidateRows = useMemo(() => {
    const sel = new Set(selectedCandidateKeys);
    return candidates
      .filter((c) => sel.has(getCandidateRowKey(c)))
      .reduce((acc, c) => acc + (c.estimatedRows || 0), 0);
  }, [candidates, selectedCandidateKeys]);

  const selectedTargetTables = useMemo(() => {
    const sel = new Set(selectedCandidateKeys);
    return Array.from(
      new Set(candidates.filter((c) => sel.has(getCandidateRowKey(c))).map((c) => c.targetTable))
    );
  }, [candidates, selectedCandidateKeys]);

  const candidateStrategySummary = useMemo(() => {
    const counts: Record<string, number> = {};
    candidates.forEach((c) => {
      const k = c.strategy || 'UNKNOWN';
      counts[k] = (counts[k] || 0) + 1;
    });
    return Object.entries(counts);
  }, [candidates]);

  const globalActiveBlocked = Boolean(activeRun && isFullVerifyActiveStatus(activeRun.status));

  const handleStartSubmit = async () => {
    if (!batchId) return;
    if (scopeMode === 'SELECTED' && selectedTargetTables.length === 0) {
      message.warning('请至少勾选 1 张需要精校的目标表，或切换为「整批次全表精校」');
      return;
    }
    const vals = await startForm.validateFields();
    const req: StartFullVerifyReq = {
      ...(scopeMode === 'SELECTED' ? { targetTables: selectedTargetTables } : {}),
      yieldOnMigration: vals.yieldOnMigration,
      parallelTables: vals.parallelTables,
      shardsPerTable: vals.shardsPerTable,
      maxDiffPerTable: vals.maxDiffPerTable,
      numericTolerance: vals.numericTolerance,
      ignoreNonDeterministic: vals.ignoreNonDeterministic,
      ignoreTimestampTrailingZeros: vals.ignoreTimestampTrailingZeros,
    };
    setStarting(true);
    try {
      const detail = await fullRowVerifyApi.startFullVerify(batchId, req);
      message.success(
        scopeMode === 'SELECTED'
          ? `已启动所选 ${selectedTargetTables.length} 张表的全量逐行精校任务`
          : `已启动整批次全量逐行精校任务（共 ${detail.tableTotal} 张表）`
      );
      onCloseStartModal();
      setSelectedRunId(detail.id);
      selectedRunIdRef.current = detail.id;
      setRunDetail(detail);
      await Promise.all([fetchActive(), fetchRunsForBatch(batchId, detail.id, true)]);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '启动全量逐行精校失败');
      void fetchActive();
    } finally {
      setStarting(false);
    }
  };

  const handleCancelRun = async () => {
    if (!batchId || !runDetail) return;
    setCancelling(true);
    try {
      const updated = await fullRowVerifyApi.cancelRun(batchId, runDetail.id);
      setRunDetail(updated);
      message.success('已发送取消指令，精校任务已停止并释放数据库连接');
      await Promise.all([fetchActive(), fetchRunsForBatch(batchId, updated.id, true)]);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '取消全量精校任务失败');
    } finally {
      setCancelling(false);
    }
  };

  // Load diffs for Drawer
  const loadTableDiffs = useCallback(
    async (
      table: FullVerifyTableDetail,
      opts?: {
        diffType?: FullVerifyDiffType | '';
        keyword?: string;
        page?: number;
        pageSize?: number;
      }
    ) => {
      if (!batchId || !runDetail) return;
      const nextDiffType = opts && 'diffType' in opts ? opts.diffType ?? '' : diffTypeFilter;
      const nextKeyword = opts && 'keyword' in opts ? opts.keyword ?? '' : diffKeyword;
      const nextPage = opts?.page ?? diffCurrentPage;
      const nextPageSize = opts?.pageSize ?? diffPageSize;
      const reqSeq = ++diffReqSeqRef.current;
      const targetTableId = String(table.id);

      setLoadingDiffs(true);
      try {
        const res = await fullRowVerifyApi.pageTableDiffs(batchId, runDetail.id, table.id, {
          diffType: nextDiffType || undefined,
          keyword: nextKeyword || undefined,
          page: nextPage,
          pageSize: nextPageSize,
        });
        if (
          reqSeq !== diffReqSeqRef.current ||
          activeDrawerTableIdRef.current !== targetTableId
        ) {
          return;
        }
        setDiffPage(res);
        setDiffCurrentPage(res.page || nextPage);
        setDiffPageSize(res.pageSize || nextPageSize);
      } catch (e: unknown) {
        if (
          reqSeq === diffReqSeqRef.current &&
          activeDrawerTableIdRef.current === targetTableId
        ) {
          message.error(e instanceof Error ? e.message : '加载差异明细失败');
        }
      } finally {
        if (reqSeq === diffReqSeqRef.current) {
          setLoadingDiffs(false);
        }
      }
    },
    [batchId, runDetail, diffTypeFilter, diffKeyword, diffCurrentPage, diffPageSize]
  );

  const openDiffDrawer = useCallback(
    (table: FullVerifyTableDetail) => {
      activeDrawerTableIdRef.current = String(table.id);
      setDiffDrawerTable(table);
      setDiffPage(null);
      setDiffTypeFilter('');
      setDiffKeyword('');
      setDiffKeywordInput('');
      setDiffCurrentPage(1);
      setSelectedDiffIds([]);
      void loadTableDiffs(table, { diffType: '', keyword: '', page: 1, pageSize: diffPageSize });
    },
    [loadTableDiffs, diffPageSize]
  );

  const handleRepairDiffs = useCallback(
    async (payload: { diffIds?: string[]; repairAllFixable?: boolean }) => {
      if (!batchId || !runDetail || !diffDrawerTable) return;
      setRepairing(true);
      try {
        const res = await fullRowVerifyApi.repairTableDiffs(
          batchId,
          runDetail.id,
          diffDrawerTable.id,
          payload
        );
        const skippedHint =
          res.skippedExtraCount > 0 ? `，安全跳过目标多余行 ${res.skippedExtraCount} 行` : '';
        if (res.failedCount === 0) {
          message.success(
            `表 ${res.targetTable} 定向修复完成：成功修复 ${res.repairedCount} 行${skippedHint}`
          );
        } else {
          const errHint = res.errors?.[0] ? `（示例错误：${res.errors[0]}）` : '';
          message.warning(
            `表 ${res.targetTable} 修复完成：成功 ${res.repairedCount} 行，失败 ${res.failedCount} 行${skippedHint}${errHint}`
          );
        }
        setSelectedDiffIds([]);
        const [, refreshedRun] = await Promise.all([
          loadTableDiffs(diffDrawerTable, { page: diffCurrentPage, pageSize: diffPageSize }),
          fetchRunDetail(batchId, runDetail.id, true),
        ]);
        if (refreshedRun?.tables) {
          const updatedTbl = refreshedRun.tables.find((t) => String(t.id) === String(diffDrawerTable.id));
          if (updatedTbl) setDiffDrawerTable(updatedTbl);
        }
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '差异定向修复失败');
      } finally {
        setRepairing(false);
      }
    },
    [batchId, runDetail, diffDrawerTable, loadTableDiffs, diffCurrentPage, diffPageSize, fetchRunDetail]
  );

  const handleExportCsv = async (tableRunId?: string, targetTable?: string) => {
    if (!batchId || !runDetail) return;
    setExportingCsv(true);
    try {
      const fallback = targetTable
        ? `full_verify_${targetTable}_${runDetail.id}.csv`
        : `full_verify_${batchNo || batchId}_${runDetail.id}.csv`;
      const fileName = await fullRowVerifyApi.exportCsv(batchId, runDetail.id, tableRunId, fallback);
      message.success(`已导出差异文件：${fileName}`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导出差异 CSV 失败');
    } finally {
      setExportingCsv(false);
    }
  };

  // Derived summaries for current runDetail
  const runDiffBreakdown = useMemo(() => {
    const tables = runDetail?.tables || [];
    let missing = 0;
    let extra = 0;
    let mismatch = 0;
    for (const t of tables) {
      missing += t.missingRows || 0;
      extra += t.extraRows || 0;
      mismatch += t.mismatchRows || 0;
    }
    return { missing, extra, mismatch };
  }, [runDetail]);

  const filteredTables = useMemo(() => {
    const list = runDetail?.tables || [];
    const kw = tableSearch.trim().toLowerCase();
    return list.filter((t) => {
      if (onlyDiffTables) {
        const hasIssue =
          (t.missingRows || 0) + (t.extraRows || 0) + (t.mismatchRows || 0) > 0 ||
          isDiffStatus(t.status) ||
          t.status === 'FAILED';
        if (!hasIssue) return false;
      }
      if (kw) {
        const hay = `${t.targetTable} ${t.jobCode || ''}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [runDetail, tableSearch, onlyDiffTables]);

  const isCrossBatchActive = Boolean(
    activeRun &&
      isFullVerifyActiveStatus(activeRun.status) &&
      String(activeRun.batchId) !== String(batchId || '')
  );

  const currentRunIsActive = Boolean(runDetail && isFullVerifyActiveStatus(runDetail.status));
  const currentRunIsPausedForMigration = runDetail?.status === 'PAUSED_FOR_MIGRATION';
  const currentStatusMeta = runDetail ? getRunStatusMeta(runDetail.status) : null;

  const overallPercent = useMemo(() => {
    if (!runDetail) return 0;
    if (isPassedStatus(runDetail.status) || isDiffStatus(runDetail.status)) return 100;
    const baseTotal =
      runDetail.totalSourceRows > 0
        ? runDetail.totalSourceRows
        : (runDetail.totalEstimatedRows ?? 0) > 0
          ? (runDetail.totalEstimatedRows ?? 0)
          : (runDetail.tables || []).reduce((acc, t) => acc + (t.sourceRows || 0), 0);
    if (baseTotal > 0) {
      return calcPercent(runDetail.checkedRows, baseTotal, runDetail.status);
    }
    if (runDetail.tableTotal > 0) {
      return calcPercent(runDetail.tableDone, runDetail.tableTotal, runDetail.status);
    }
    return 0;
  }, [runDetail]);

  const activeCrossBatchPercent = useMemo(() => {
    if (!activeRun) return 0;
    if (activeRun.totalEstimatedRows > 0) {
      return calcPercent(activeRun.checkedRows, activeRun.totalEstimatedRows, activeRun.status);
    }
    return calcPercent(activeRun.tableDone, activeRun.tableTotal, activeRun.status);
  }, [activeRun]);

  const tableColumns: ColumnsType<FullVerifyTableDetail> = useMemo(
    () => [
      {
        title: '目标表',
        dataIndex: 'targetTable',
        key: 'targetTable',
        width: 220,
        render: (name: string, row: FullVerifyTableDetail) => {
          const skipped = parseSkippedCols(row);
          return (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
              <span className="code-inline mono">{name}</span>
              <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                {row.jobCode && (
                  <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                    {row.jobCode}
                  </span>
                )}
                {skipped.length > 0 && (
                  <Tooltip title={`已自动忽略 ${skipped.length} 个非确定性列：${skipped.join(', ')}`}>
                    <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--status-amber-text)', cursor: 'help' }}>
                      跳过 {skipped.length} 动态列
                    </span>
                  </Tooltip>
                )}
              </div>
            </div>
          );
        },
      },
      {
        title: '比对策略',
        dataIndex: 'strategy',
        key: 'strategy',
        width: 158,
        render: (strategy: FullVerifyStrategy, row: FullVerifyTableDetail) => {
          const meta = getStrategyMeta(strategy, row.strategyLabel);
          return <StatusPill tone={meta.tone}>{meta.label}</StatusPill>;
        },
      },
      {
        title: '状态',
        dataIndex: 'status',
        key: 'status',
        width: 142,
        render: (st: FullVerifyTableStatus, row: FullVerifyTableDetail) => {
          const meta = getTableStatusMeta(st);
          return (
            <Tooltip title={row.errorMsg || (st === 'PAUSED_FOR_MIGRATION' ? '正在礼让迁移任务，已释放数据库连接，迁移完成后自动续跑' : undefined)}>
              <span style={{ display: 'inline-flex' }}>
                <StatusPill tone={meta.tone} dot={meta.dot} pulse={meta.pulse}>
                  {meta.label}
                </StatusPill>
              </span>
            </Tooltip>
          );
        },
      },
      {
        title: '实时进度与分片',
        key: 'progress',
        width: 240,
        render: (_: unknown, row: FullVerifyTableDetail) => {
          const pct = calcPercent(row.checkedRows, row.sourceRows, row.status);
          const isPaused = row.status === 'PAUSED_FOR_MIGRATION';
          const strokeColor = isPaused
            ? 'var(--status-amber)'
            : isPassedStatus(row.status)
              ? 'var(--status-green)'
              : row.status === 'FAILED' || isDiffStatus(row.status)
                ? 'var(--status-red)'
                : 'var(--brand-primary)';
          return (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
              <Progress
                percent={pct}
                size="small"
                strokeColor={strokeColor}
                status={
                  row.status === 'RUNNING'
                    ? 'active'
                    : row.status === 'FAILED'
                      ? 'exception'
                      : 'normal'
                }
                format={(p) => <span className="mono">{p}%</span>}
              />
              <div
                className="mono"
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  gap: 8,
                  fontSize: 'var(--fs-2xs)',
                  color: isPaused ? 'var(--status-amber-text)' : 'var(--text-muted)',
                }}
              >
                <span>
                  {(row.checkedRows || 0).toLocaleString()} / {(row.sourceRows || 0).toLocaleString()} 行
                </span>
                <span>
                  {isPaused
                    ? `礼让暂停 · 分片 ${row.shardDone || 0}/${row.shardTotal || 0}`
                    : `分片 ${row.shardDone || 0}/${row.shardTotal || 0}`}
                </span>
              </div>
            </div>
          );
        },
      },
      {
        title: '缺失 / 多余 / 值不等',
        key: 'diffs',
        width: 205,
        render: (_: unknown, row: FullVerifyTableDetail) => {
          const m = row.missingRows || 0;
          const e = row.extraRows || 0;
          const v = row.mismatchRows || 0;
          const total = m + e + v;
          return (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
              <div className="mono" style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 'var(--fs-xs)' }}>
                <Tooltip title="目标缺失行数（可安全补录）">
                  <span style={{ color: m > 0 ? 'var(--status-red-text)' : 'var(--text-subtle)', fontWeight: m > 0 ? 650 : 400 }}>
                    缺 {m.toLocaleString()}
                  </span>
                </Tooltip>
                <span style={{ color: 'var(--border-strong)' }}>/</span>
                <Tooltip title="目标多余行数（不自动删除）">
                  <span style={{ color: e > 0 ? 'var(--status-violet-text)' : 'var(--text-subtle)', fontWeight: e > 0 ? 650 : 400 }}>
                    多 {e.toLocaleString()}
                  </span>
                </Tooltip>
                <span style={{ color: 'var(--border-strong)' }}>/</span>
                <Tooltip title="字段值不等行数（可安全覆写）">
                  <span style={{ color: v > 0 ? 'var(--status-amber-text)' : 'var(--text-subtle)', fontWeight: v > 0 ? 650 : 400 }}>
                    异 {v.toLocaleString()}
                  </span>
                </Tooltip>
              </div>
              {row.diffTruncated && (
                <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--status-amber-text)' }}>
                  明细达上限，已截断落库（总数精确）
                </span>
              )}
              {total === 0 && isPassedStatus(row.status) && (
                <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--status-green-text)' }}>
                  0 差异 · 全字段匹配
                </span>
              )}
            </div>
          );
        },
      },
      {
        title: '耗时',
        dataIndex: 'elapsedMs',
        key: 'elapsedMs',
        width: 105,
        render: (ms?: number) => (
          <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
            {formatDuration(ms)}
          </span>
        ),
      },
      {
        title: '操作',
        key: 'action',
        width: 138,
        fixed: 'right',
        align: 'right',
        render: (_: unknown, row: FullVerifyTableDetail) => {
          const totalDiffs = (row.missingRows || 0) + (row.extraRows || 0) + (row.mismatchRows || 0);
          const hasStored = (row.storedDiffCount ?? totalDiffs) > 0;
          return (
            <Button
              size="small"
              type={totalDiffs > 0 ? 'primary' : 'default'}
              danger={totalDiffs > 0}
              disabled={!hasStored && totalDiffs === 0}
              icon={<FileSearch size={12} strokeWidth={1.9} />}
              onClick={() => openDiffDrawer(row)}
            >
              {totalDiffs > 0 ? '查看差异明细' : '无差异'}
            </Button>
          );
        },
      },
    ],
    [openDiffDrawer]
  );

  const candidateColumns: ColumnsType<FullVerifyCandidate> = useMemo(
    () => [
      {
        title: '目标表 / 任务',
        dataIndex: 'targetTable',
        key: 'targetTable',
        render: (tbl: string, c: FullVerifyCandidate) => (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
            <span className="code-inline mono">{tbl}</span>
            <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
              <span className="mono">{c.jobCode}</span>
              {c.jobName ? ` · ${c.jobName}` : ''}
            </span>
          </div>
        ),
      },
      {
        title: '比对策略',
        dataIndex: 'strategy',
        key: 'strategy',
        width: 158,
        render: (s: FullVerifyStrategy, c: FullVerifyCandidate) => {
          const meta = getStrategyMeta(s, c.strategyLabel);
          return <StatusPill tone={meta.tone}>{meta.label}</StatusPill>;
        },
      },
      {
        title: '主键 / 键列',
        dataIndex: 'pkColumns',
        key: 'pkColumns',
        width: 150,
        render: (cols?: string[]) =>
          cols && cols.length > 0 ? (
            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
              {cols.join(', ')}
            </span>
          ) : (
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>无主键</span>
          ),
      },
      {
        title: '估算行数',
        dataIndex: 'estimatedRows',
        key: 'estimatedRows',
        width: 120,
        align: 'right',
        render: (n?: number) => (
          <span className="mono" style={{ fontWeight: 600 }}>
            {(n || 0).toLocaleString()}
          </span>
        ),
      },
      {
        title: '非确定性列',
        dataIndex: 'nonDeterministicCols',
        key: 'nonDeterministicCols',
        width: 132,
        render: (cols?: string[]) =>
          cols && cols.length > 0 ? (
            <Tooltip title={`动态列（勾选忽略非确定性列时自动跳过）：${cols.join(', ')}`}>
              <span style={{ display: 'inline-flex', cursor: 'help' }}>
                <StatusPill tone="amber" mono>
                  {cols.length} 列动态
                </StatusPill>
              </span>
            </Tooltip>
          ) : (
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>全确定</span>
          ),
      },
    ],
    []
  );

  const diffDrawerColumns: ColumnsType<FullVerifyDiffItem> = useMemo(
    () => [
      {
        title: '主键值',
        dataIndex: 'pkValue',
        key: 'pkValue',
        width: 156,
        render: (pk: string) => (
          <Tooltip title={pk} placement="topLeft">
            <span className="code-inline mono">{pk || '-'}</span>
          </Tooltip>
        ),
      },
      {
        title: '差异类型',
        dataIndex: 'diffType',
        key: 'diffType',
        width: 118,
        render: (dt: FullVerifyDiffType) => {
          const meta = DIFF_TYPE_META[dt] || { label: dt, tone: 'neutral' as PillTone };
          return (
            <StatusPill tone={meta.tone} dot>
              {meta.label}
            </StatusPill>
          );
        },
      },
      {
        title: '差异字段并排对比（期望值 [源端转换后] vs 目标库实际值）',
        key: 'diffFields',
        render: (_: unknown, row: FullVerifyDiffItem) => {
          const fields = parseDiffFields(row);
          if (fields.length === 0) {
            return (
              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                {row.diffType === 'MISSING_IN_TARGET'
                  ? '目标库缺失该主键行，可安全从源库重算补录'
                  : row.diffType === 'EXTRA_IN_TARGET'
                    ? '目标库存在源库无对应的多余行（出于安全保护不会自动删除）'
                    : '行级哈希或字段值存在差异'}
              </span>
            );
          }
          return (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 5 }}>
              {fields.map((f, idx) => (
                <div
                  key={`${f.col}-${idx}`}
                  style={{
                    display: 'grid',
                    gridTemplateColumns: 'minmax(110px, 150px) 1fr auto 1fr',
                    alignItems: 'center',
                    gap: 8,
                    padding: '4px 8px',
                    borderRadius: 6,
                    background: 'var(--bg-group)',
                    border: '1px solid var(--border-muted)',
                    fontSize: 'var(--fs-xs)',
                  }}
                >
                  <span
                    className="mono"
                    style={{ fontWeight: 600, color: 'var(--text-primary)', overflow: 'hidden', textOverflow: 'ellipsis' }}
                    title={f.col}
                  >
                    {f.col}
                  </span>
                  <div
                    className="mono"
                    style={{
                      padding: '2px 6px',
                      borderRadius: 4,
                      background: 'var(--status-green-soft)',
                      border: '1px solid var(--status-green-border)',
                      color: 'var(--status-green-text)',
                      wordBreak: 'break-all',
                    }}
                    title={f.expected ?? 'NULL'}
                  >
                    <span style={{ opacity: 0.72, marginRight: 4 }}>期望:</span>
                    {formatValueCell(f.expected)}
                  </div>
                  <ArrowRight size={12} style={{ color: 'var(--text-subtle)', flexShrink: 0 }} />
                  <div
                    className="mono"
                    style={{
                      padding: '2px 6px',
                      borderRadius: 4,
                      background: 'var(--status-red-soft)',
                      border: '1px solid var(--status-red-border)',
                      color: 'var(--status-red-text)',
                      wordBreak: 'break-all',
                    }}
                    title={f.actual ?? 'NULL'}
                  >
                    <span style={{ opacity: 0.72, marginRight: 4 }}>实际:</span>
                    {formatValueCell(f.actual)}
                  </div>
                </div>
              ))}
            </div>
          );
        },
      },
      {
        title: '处置状态',
        dataIndex: 'fixStatus',
        key: 'fixStatus',
        width: 108,
        render: (st: string | undefined, row: FullVerifyDiffItem) => {
          if (st === 'FIXED') {
            return (
              <StatusPill tone="green" dot>
                已修复
              </StatusPill>
            );
          }
          if (row.diffType === 'EXTRA_IN_TARGET') {
            return <StatusPill tone="neutral">不自动删除</StatusPill>;
          }
          return <StatusPill tone="amber">待修复</StatusPill>;
        },
      },
      {
        title: '操作',
        key: 'actions',
        width: 145,
        fixed: 'right',
        align: 'right',
        render: (_: unknown, row: FullVerifyDiffItem) => {
          const canRepair = row.diffType !== 'EXTRA_IN_TARGET' && row.fixStatus !== 'FIXED';
          const isUnrepairableStrategy = Boolean(
            diffDrawerTable && UNREPAIRABLE_STRATEGIES.has(diffDrawerTable.strategy)
          );
          const canOpenXRay = Boolean(
            onOpenRowXRay &&
              diffDrawerTable &&
              row.pkValue &&
              diffDrawerTable.strategy !== 'MULTISET_HASH' &&
              !/^hash:/i.test(row.pkValue)
          );
          return (
            <Space size={4}>
              {canOpenXRay && onOpenRowXRay && diffDrawerTable && (
                <Tooltip title="联动打开单条数据 X 光穿透追踪">
                  <Button
                    size="small"
                    icon={<ScanSearch size={12} />}
                    onClick={() => onOpenRowXRay(diffDrawerTable.targetTable, row.pkValue, 'TARGET_PK')}
                  />
                </Tooltip>
              )}
              {canRepair ? (
                isUnrepairableStrategy ? (
                  <Tooltip title={UNREPAIRABLE_STRATEGY_TIP}>
                    <span style={{ display: 'inline-flex' }}>
                      <Button
                        size="small"
                        type="primary"
                        disabled
                        icon={<Wrench size={12} />}
                      >
                        修复
                      </Button>
                    </span>
                  </Tooltip>
                ) : (
                  <Popconfirm
                    title={`确认安全修复主键 ${row.pkValue}？`}
                    description="将从源库重新读取并经转换规则重算后补录/覆写目标库，绝不删除多余行。"
                    okText="确认修复"
                    cancelText="取消"
                    onConfirm={() => void handleRepairDiffs({ diffIds: [row.id] })}
                  >
                    <Button
                      size="small"
                      type="primary"
                      loading={repairing}
                      icon={<Wrench size={12} />}
                    >
                      修复
                    </Button>
                  </Popconfirm>
                )
              ) : (
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                  {row.fixStatus === 'FIXED' ? '已处理' : '受保护'}
                </span>
              )}
            </Space>
          );
        },
      },
    ],
    [diffDrawerTable, onOpenRowXRay, repairing, handleRepairDiffs]
  );

  const drawerFixableCount = diffDrawerTable
    ? (diffDrawerTable.missingRows || 0) + (diffDrawerTable.mismatchRows || 0)
    : 0;
  const isDrawerStrategyUnrepairable = Boolean(
    diffDrawerTable && UNREPAIRABLE_STRATEGIES.has(diffDrawerTable.strategy)
  );

  return (
    <>
      <Card
        size="small"
        id="full-row-verify-panel"
        title={
          <Space size={8} wrap>
            <span>全量逐行精校（4000万级异步）</span>
            {currentStatusMeta && (
              <StatusPill
                tone={currentStatusMeta.tone}
                dot={currentStatusMeta.dot}
                pulse={currentStatusMeta.pulse}
              >
                {currentStatusMeta.label}
              </StatusPill>
            )}
            {runDetail && (runDetail.pauseCount ?? 0) > 0 && !currentRunIsPausedForMigration && (
              <Tooltip
                title={`本轮精校期间累计礼让迁移任务 ${runDetail.pauseCount} 次，累计让路耗时 ${formatDuration(runDetail.pausedDurationMs)}`}
              >
                <span style={{ display: 'inline-flex', cursor: 'help' }}>
                  <StatusPill tone="amber" mono>
                    曾礼让迁移 {runDetail.pauseCount} 次
                  </StatusPill>
                </span>
              </Tooltip>
            )}
          </Space>
        }
        extra={
          <Space size={6} wrap>
            {runs.length > 0 && (
              <Select
                size="small"
                style={{ width: 340 }}
                popupMatchSelectWidth={false}
                value={selectedRunId}
                loading={loadingRuns}
                placeholder="切换历史精校记录"
                onChange={(rid) => {
                  setSelectedRunId(rid);
                  selectedRunIdRef.current = rid;
                  if (batchId) void fetchRunDetail(batchId, rid);
                }}
                options={runs.map((r) => {
                  const st = getRunStatusMeta(r.status);
                  const scopeText = isSelectedScopeMode(r.scopeMode) ? '勾选指定表' : '整批次全表';
                  return {
                    value: r.id,
                    label: (
                      <span
                        style={{
                          display: 'inline-flex',
                          alignItems: 'center',
                          gap: 6,
                          maxWidth: '100%',
                        }}
                      >
                        <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                          {formatTimeShort(r.startTime || r.createdAt)}
                        </span>
                        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>· {scopeText}</span>
                        <StatusPill tone={st.tone} dot={st.dot} pulse={st.pulse}>
                          {st.label}
                          {r.diffRows > 0 ? ` (${r.diffRows.toLocaleString()}异)` : ''}
                        </StatusPill>
                      </span>
                    ),
                  };
                })}
              />
            )}
            <Button
              size="small"
              loading={loadingRuns || loadingDetail}
              icon={<RefreshCw size={12} strokeWidth={1.8} />}
              onClick={() => {
                void fetchActive();
                if (batchId) void fetchRunsForBatch(batchId, selectedRunId);
              }}
            >
              刷新
            </Button>
            {batchId && runDetail && (
              <Button
                size="small"
                loading={exportingCsv}
                icon={<Download size={12} strokeWidth={1.8} />}
                onClick={() => void handleExportCsv()}
              >
                导出差异 CSV
              </Button>
            )}
            {currentRunIsActive && runDetail && (
              <Popconfirm
                title="确认取消当前全量逐行精校任务？"
                description="取消后将立即中断扫描并释放所有源/目标库连接，已检出的差异明细将保留供查看。"
                okText="确认取消"
                cancelText="继续运行"
                okButtonProps={{ danger: true }}
                onConfirm={() => void handleCancelRun()}
              >
                <Button
                  size="small"
                  danger
                  loading={cancelling}
                  icon={<Square size={12} strokeWidth={1.9} />}
                >
                  取消精校
                </Button>
              </Popconfirm>
            )}
            <Button
              size="small"
              type="primary"
              disabled={!batchId}
              icon={<Play size={12} strokeWidth={2} />}
              onClick={onOpenStartModal}
            >
              发起全量精校
            </Button>
          </Space>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={12}>
          {/* 1. Cross-batch Global Active Banner */}
          {isCrossBatchActive && activeRun && (
            <Alert
              type={activeRun.status === 'PAUSED_FOR_MIGRATION' ? 'warning' : 'info'}
              showIcon
              icon={
                activeRun.status === 'PAUSED_FOR_MIGRATION' ? (
                  <PauseCircle size={16} />
                ) : (
                  <Activity size={16} />
                )
              }
              message={
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    flexWrap: 'wrap',
                    gap: 8,
                  }}
                >
                  <Space size={8} wrap>
                    <StatusPill
                      tone={activeRun.status === 'PAUSED_FOR_MIGRATION' ? 'amber' : 'blue'}
                      dot
                      pulse
                    >
                      {activeRun.status === 'PAUSED_FOR_MIGRATION'
                        ? '礼让迁移 · 已自动暂停'
                        : '全平台精校任务运行中'}
                    </StatusPill>
                    <span style={{ fontWeight: 600 }}>
                      其他批次正在执行全量逐行精校（全平台同时仅允许 1 个精校任务运行）
                    </span>
                  </Space>
                  <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                    进度 {activeCrossBatchPercent}% · 已耗时 {formatDuration(activeRun.elapsedMs)}
                  </span>
                </div>
              }
              description={
                <div style={{ display: 'flex', flexDirection: 'column', gap: 4, marginTop: 4 }}>
                  <div
                    style={{
                      display: 'flex',
                      flexWrap: 'wrap',
                      gap: 14,
                      fontSize: 'var(--fs-xs)',
                      color: 'var(--text-secondary)',
                    }}
                  >
                    <span>
                      发起人：
                      <strong className="mono">
                        {formatOperator(activeRun.operatorName, activeRun.clientIp)}
                      </strong>
                    </span>
                    <span>
                      所属项目 / 批次：
                      <strong className="mono">
                        {activeRun.projectName ? `${activeRun.projectName} · ` : ''}
                        {activeRun.batchNo || activeRun.batchId}
                      </strong>
                    </span>
                    <span>
                      进度表数：
                      <strong className="mono">
                        {activeRun.tableDone} / {activeRun.tableTotal}
                      </strong>
                    </span>
                    <span>
                      已比对：
                      <strong className="mono">
                        {(activeRun.checkedRows || 0).toLocaleString()} /{' '}
                        {(activeRun.totalEstimatedRows || 0).toLocaleString()} 行
                      </strong>
                    </span>
                  </div>
                  {activeRun.status === 'PAUSED_FOR_MIGRATION' && activeRun.pauseReason && (
                    <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-amber-text)' }}>
                      让路原因：{activeRun.pauseReason}
                    </div>
                  )}
                </div>
              }
            />
          )}

          {/* 2. Same-batch PAUSED_FOR_MIGRATION Spotlight Banner */}
          {currentRunIsPausedForMigration && runDetail && (
            <Alert
              type="warning"
              showIcon
              icon={<PauseCircle size={18} strokeWidth={2} />}
              message={
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    flexWrap: 'wrap',
                    gap: 8,
                  }}
                >
                  <Space size={8} wrap>
                    <StatusPill tone="amber" dot pulse>
                      礼让迁移 · 已自动暂停
                    </StatusPill>
                    <span style={{ fontWeight: 650, color: 'var(--status-amber-text)' }}>
                      精校任务未卡死，正在主动礼让线上迁移任务并释放数据库连接
                    </span>
                  </Space>
                  <Space size={8} wrap>
                    <StatusPill tone="amber" mono>
                      累计让路 {runDetail.pauseCount ?? 1} 次
                    </StatusPill>
                    <StatusPill tone="amber" mono>
                      累计让路耗时 {formatDuration(runDetail.pausedDurationMs)}
                    </StatusPill>
                  </Space>
                </div>
              }
              description={
                <div style={{ display: 'flex', flexDirection: 'column', gap: 4, marginTop: 4 }}>
                  <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-primary)', fontWeight: 500 }}>
                    {runDetail.pauseReason ||
                      '检测到迁移批次正在运行，已自动暂停让路并释放数据库连接，迁移完成后自动续跑'}
                  </div>
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                    当前所有游标与 JDBC 连接均已安全释放，已完成的表与主键断点均已持久化；待迁移任务结束后，精校将在 1.5 秒内自动从断点无重复续跑。
                  </div>
                </div>
              }
            />
          )}

          {/* 3. Main Dashboard Body */}
          {!runDetail ? (
            <div
              style={{
                padding: '18px 16px',
                borderRadius: 8,
                background: 'var(--bg-group)',
                border: '1px dashed var(--border-default)',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                flexWrap: 'wrap',
                gap: 12,
              }}
            >
              <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                <div style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                  本批次尚未发起 4000 万级全量逐行全字段精校
                </div>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  支持有主键表与无主键表的全量逐行比对；默认开启「迁移优先自动暂停让路」，绝不阻塞同事的迁移任务。
                </div>
              </div>
              <Button
                type="primary"
                disabled={!batchId}
                icon={<Play size={13} strokeWidth={2} />}
                onClick={onOpenStartModal}
              >
                配置并启动全量精校
              </Button>
            </div>
          ) : (
            <>
              {runDetail.errorMsg && (
                <Alert
                  type="error"
                  showIcon
                  message="精校任务执行异常"
                  description={<span className="mono">{runDetail.errorMsg}</span>}
                />
              )}

              {/* Run Metadata & Overall Progress Bar */}
              <div
                style={{
                  padding: '12px 14px',
                  borderRadius: 8,
                  background: currentRunIsPausedForMigration
                    ? 'var(--status-amber-soft)'
                    : 'var(--bg-group)',
                  border: `1px solid ${
                    currentRunIsPausedForMigration
                      ? 'var(--status-amber-border)'
                      : 'var(--border-default)'
                  }`,
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 10,
                }}
              >
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    flexWrap: 'wrap',
                    gap: 10,
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                  }}
                >
                  <Space size={14} wrap>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                      <User size={13} strokeWidth={1.8} />
                      <span>发起人：</span>
                      <strong className="mono" style={{ color: 'var(--text-primary)' }}>
                        {formatOperator(runDetail.operatorName, runDetail.clientIp)}
                      </strong>
                    </span>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                      <Gauge size={13} strokeWidth={1.8} />
                      <span>速率：</span>
                      <strong className="mono" style={{ color: 'var(--text-primary)' }}>
                        {currentRunIsPausedForMigration
                          ? '0 行/秒 (礼让暂停)'
                          : `${Math.round(runDetail.rowsPerSecond || 0).toLocaleString()} 行/秒`}
                      </strong>
                    </span>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                      <Clock size={13} strokeWidth={1.8} />
                      <span>预计剩余 (ETA)：</span>
                      <strong className="mono" style={{ color: 'var(--text-primary)' }}>
                        {currentRunIsPausedForMigration
                          ? '等待迁移完成'
                          : currentRunIsActive
                            ? formatEta(runDetail.etaSeconds)
                            : '已结束'}
                      </strong>
                    </span>
                    <span>
                      耗时：
                      <strong className="mono" style={{ color: 'var(--text-primary)' }}>
                        {formatDuration(runDetail.elapsedMs)}
                      </strong>
                    </span>
                  </Space>
                  <Space size={6} wrap>
                    <StatusPill tone={runDetail.yieldOnMigration === 'THROTTLE' ? 'blue' : 'amber'}>
                      {runDetail.yieldOnMigration === 'THROTTLE'
                        ? '迁移礼让：自动降速 ≤2 分片'
                        : '迁移礼让：自动暂停释放连接'}
                    </StatusPill>
                    <StatusPill tone="neutral" mono>
                      {isSelectedScopeMode(runDetail.scopeMode) ? '指定表精校' : '整批次全表'}
                    </StatusPill>
                  </Space>
                </div>

                <Progress
                  percent={overallPercent}
                  strokeColor={
                    currentRunIsPausedForMigration
                      ? 'var(--status-amber)'
                      : isPassedStatus(runDetail.status)
                        ? 'var(--status-green)'
                        : runDetail.status === 'FAILED' || isDiffStatus(runDetail.status)
                          ? 'var(--status-red)'
                          : 'var(--brand-primary)'
                  }
                  status={
                    runDetail.status === 'RUNNING'
                      ? 'active'
                      : runDetail.status === 'FAILED'
                        ? 'exception'
                        : 'normal'
                  }
                  format={(p) => <span className="mono" style={{ fontWeight: 600 }}>{p}%</span>}
                />

                {/* Compact Metrics Strip */}
                <Row gutter={[12, 8]}>
                  <Col xs={12} sm={6}>
                    <div
                      style={{
                        background: 'var(--bg-surface)',
                        border: '1px solid var(--border-muted)',
                        borderRadius: 7,
                        padding: '8px 10px',
                      }}
                    >
                      <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>已精校表数</div>
                      <div className="mono" style={{ fontSize: 'var(--fs-md)', fontWeight: 700, marginTop: 2 }}>
                        {runDetail.tableDone} / {runDetail.tableTotal}
                      </div>
                      <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                        一致 {runDetail.tablePassed} · 差异 {runDetail.tableDiff} · 失败 {runDetail.tableFailed}
                      </div>
                    </div>
                  </Col>
                  <Col xs={12} sm={6}>
                    <div
                      style={{
                        background: 'var(--bg-surface)',
                        border: '1px solid var(--border-muted)',
                        borderRadius: 7,
                        padding: '8px 10px',
                      }}
                    >
                      <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>已比对总行数</div>
                      <div className="mono" style={{ fontSize: 'var(--fs-md)', fontWeight: 700, marginTop: 2 }}>
                        {(runDetail.checkedRows || 0).toLocaleString()}
                      </div>
                      <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                        源 {(runDetail.totalSourceRows || 0).toLocaleString()} / 目{' '}
                        {(runDetail.totalTargetRows || 0).toLocaleString()}
                      </div>
                    </div>
                  </Col>
                  <Col xs={12} sm={6}>
                    <div
                      style={{
                        background: 'var(--bg-surface)',
                        border: '1px solid var(--border-muted)',
                        borderRadius: 7,
                        padding: '8px 10px',
                      }}
                    >
                      <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>差异总行数</div>
                      <div
                        className="mono"
                        style={{
                          fontSize: 'var(--fs-md)',
                          fontWeight: 700,
                          marginTop: 2,
                          color:
                            (runDetail.diffRows || 0) > 0
                              ? 'var(--status-red-text)'
                              : 'var(--status-green-text)',
                        }}
                      >
                        {(runDetail.diffRows || 0).toLocaleString()}
                      </div>
                      <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                        缺 {runDiffBreakdown.missing.toLocaleString()} · 多{' '}
                        {runDiffBreakdown.extra.toLocaleString()} · 异{' '}
                        {runDiffBreakdown.mismatch.toLocaleString()}
                      </div>
                    </div>
                  </Col>
                  <Col xs={12} sm={6}>
                    <div
                      style={{
                        background: 'var(--bg-surface)',
                        border: '1px solid var(--border-muted)',
                        borderRadius: 7,
                        padding: '8px 10px',
                      }}
                    >
                      <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>礼让迁移记录</div>
                      <div
                        className="mono"
                        style={{
                          fontSize: 'var(--fs-md)',
                          fontWeight: 700,
                          marginTop: 2,
                          color:
                            (runDetail.pauseCount || 0) > 0
                              ? 'var(--status-amber-text)'
                              : 'var(--text-primary)',
                        }}
                      >
                        {runDetail.pauseCount || 0} 次
                      </div>
                      <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                        累计让路 {formatDuration(runDetail.pausedDurationMs || 0)}
                      </div>
                    </div>
                  </Col>
                </Row>
              </div>

              {/* Filter toolbar for table breakdown */}
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  flexWrap: 'wrap',
                  gap: 8,
                }}
              >
                <Space size={8} wrap>
                  <Input
                    size="small"
                    allowClear
                    style={{ width: 220 }}
                    prefix={<Search size={12} color="var(--text-subtle)" />}
                    placeholder="按表名或任务编码筛选"
                    value={tableSearch}
                    onChange={(e) => setTableSearch(e.target.value)}
                  />
                  <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                    <Switch
                      size="small"
                      checked={onlyDiffTables}
                      onChange={setOnlyDiffTables}
                    />
                    仅看存在差异/失败表
                  </span>
                </Space>
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  启动时间：{formatTimeShort(runDetail.startTime || runDetail.createdAt)}
                  {runDetail.endTime ? ` · 结束：${formatTimeShort(runDetail.endTime)}` : ''}
                </span>
              </div>

              {/* Per-Table Breakdown Table */}
              <Table
                size="small"
                rowKey="id"
                loading={loadingDetail}
                columns={tableColumns}
                dataSource={filteredTables}
                scroll={{ x: 1020 }}
                pagination={{
                  pageSize: 10,
                  showSizeChanger: true,
                  pageSizeOptions: [10, 20, 50],
                  showTotal: (t) => `共 ${t} 张表`,
                }}
                onRow={(r) => ({
                  style:
                    r.status === 'PAUSED_FOR_MIGRATION'
                      ? { backgroundColor: 'var(--status-amber-soft)' }
                      : isDiffStatus(r.status) || r.status === 'FAILED'
                        ? { backgroundColor: 'var(--status-red-soft)' }
                        : undefined,
                })}
                locale={{
                  emptyText: (
                    <Empty
                      image={Empty.PRESENTED_IMAGE_SIMPLE}
                      description="当前筛选条件下无精校表记录"
                    />
                  ),
                }}
              />
            </>
          )}
        </Space>
      </Card>

      {/* Start Full-Row Verify Configuration Modal */}
      <Modal
        open={startModalOpen}
        centered
        destroyOnHidden
        onCancel={onCloseStartModal}
        width="min(940px, 94vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
        title={
          <Space size={8} wrap>
            <ShieldCheck size={17} color="var(--brand-primary)" strokeWidth={2} />
            <span>启动全量逐行全字段精校</span>
            {batchNo && (
              <StatusPill tone="neutral" mono>
                {batchNo}
              </StatusPill>
            )}
          </Space>
        }
        footer={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              {scopeMode === 'FULL'
                ? `即将精校整批次全部 ${candidates.length} 张表（预估 ${totalCandidateRows.toLocaleString()} 行）`
                : `已勾选 ${selectedTargetTables.length} / ${candidates.length} 张表（预估 ${selectedCandidateRows.toLocaleString()} 行）`}
            </span>
            <Space size={8}>
              <Button onClick={onCloseStartModal}>取消</Button>
              <Button
                type="primary"
                loading={starting}
                disabled={
                  !batchId ||
                  globalActiveBlocked ||
                  candidates.length === 0 ||
                  (scopeMode === 'SELECTED' && selectedTargetTables.length === 0)
                }
                icon={<Play size={13} strokeWidth={2} />}
                onClick={() => void handleStartSubmit()}
              >
                {scopeMode === 'FULL'
                  ? `一键启动整批次全表精校 (${candidates.length} 表)`
                  : `启动所选表精校 (${selectedTargetTables.length} 表)`}
              </Button>
            </Space>
          </div>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={12}>
          {globalActiveBlocked && activeRun && (
            <Alert
              type="warning"
              showIcon
              icon={<ShieldAlert size={16} />}
              message="当前全平台已有 1 个全量逐行精校任务正在运行，暂不可并发启动"
              description={
                <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                  发起人：{formatOperator(activeRun.operatorName, activeRun.clientIp)} · 批次：
                  {activeRun.batchNo || activeRun.batchId} · 状态：
                  {getRunStatusMeta(activeRun.status).label} · 进度：{activeCrossBatchPercent}% ·
                  已耗时：{formatDuration(activeRun.elapsedMs)}
                </span>
              }
            />
          )}

          {/* Section 1: Table Scope Selection */}
          <div className="form-section-group">
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                flexWrap: 'wrap',
                gap: 8,
                marginBottom: 10,
              }}
            >
              <div className="form-section-title" style={{ marginBottom: 0 }}>
                精校范围与表策略预览
              </div>
              <Segmented
                size="small"
                value={scopeMode}
                onChange={(v) => setScopeMode(v as 'FULL' | 'SELECTED')}
                options={[
                  { value: 'FULL', label: `整批次全表精校 (${candidates.length} 表)` },
                  {
                    value: 'SELECTED',
                    label: `仅精校勾选的指定表${selectedTargetTables.length > 0 ? ` (${selectedTargetTables.length})` : ''}`,
                  },
                ]}
              />
            </div>

            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                flexWrap: 'wrap',
                gap: 8,
                marginBottom: 10,
              }}
            >
              <Space size={8} wrap>
                <Input
                  size="small"
                  allowClear
                  style={{ width: 220 }}
                  prefix={<Search size={12} color="var(--text-subtle)" />}
                  placeholder="搜索目标表名或任务编码"
                  value={candidateSearch}
                  onChange={(e) => setCandidateSearch(e.target.value)}
                />
                <Select
                  size="small"
                  style={{ width: 152 }}
                  value={candidateSort}
                  onChange={(v) => setCandidateSort(v)}
                  options={[
                    { value: 'ROWS_DESC', label: '按估算行数降序' },
                    { value: 'NAME_ASC', label: '按表名 A→Z 升序' },
                  ]}
                />
                {scopeMode === 'SELECTED' && (
                  <>
                    <Button
                      size="small"
                      onClick={() =>
                        setSelectedCandidateKeys(filteredCandidates.map(getCandidateRowKey))
                      }
                    >
                      全选当前
                    </Button>
                    <Button
                      size="small"
                      disabled={selectedCandidateKeys.length === 0}
                      onClick={() => setSelectedCandidateKeys([])}
                    >
                      清空勾选
                    </Button>
                  </>
                )}
              </Space>

              <Space size={6} wrap>
                {candidateStrategySummary.map(([strategy, cnt]) => {
                  const meta = getStrategyMeta(strategy);
                  return (
                    <StatusPill key={strategy} tone={meta.tone} mono>
                      {meta.label} × {cnt}
                    </StatusPill>
                  );
                })}
              </Space>
            </div>

            <Table
              size="small"
              rowKey={(r) => `${r.jobCode}::${r.targetTable}`}
              loading={loadingCandidates}
              columns={candidateColumns}
              dataSource={filteredCandidates}
              pagination={false}
              scroll={{ y: 240, x: 760 }}
              rowSelection={
                scopeMode === 'SELECTED'
                  ? {
                      selectedRowKeys: selectedCandidateKeys,
                      onChange: (keys) => setSelectedCandidateKeys(keys.map(String)),
                    }
                  : undefined
              }
              locale={{
                emptyText: (
                  <Empty
                    image={Empty.PRESENTED_IMAGE_SIMPLE}
                    description="该执行批次暂无可精校的目标表"
                  />
                ),
              }}
            />
          </div>

          {/* Section 2: Execution & Migration-Yield Parameters */}
          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                marginBottom: paramsExpanded ? 10 : 0,
                cursor: 'pointer',
              }}
              onClick={() => setParamsExpanded((v) => !v)}
            >
              <div className="form-section-title" style={{ marginBottom: 0 }}>
                <span>执行与迁移礼让参数</span>
              </div>
              <Space size={8}>
                <StatusPill tone="amber">默认：迁移优先 · 自动暂停让路</StatusPill>
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  <SlidersHorizontal size={12} />
                  {paramsExpanded ? '收起参数' : '展开配置'}
                  {paramsExpanded ? <ChevronUp size={13} /> : <ChevronDown size={13} />}
                </span>
              </Space>
            </div>

            <div style={{ display: paramsExpanded ? 'block' : 'none' }}>
              <Form form={startForm} layout="vertical" size="middle">
                <Row gutter={16}>
                  <Col xs={24} md={16}>
                    <Form.Item
                      name="yieldOnMigration"
                      label="并发迁移礼让策略"
                      tooltip="当检测到其他同事或本机启动迁移批次时，精校引擎自动让路以保障迁移业务优先"
                      rules={[{ required: true }]}
                    >
                      <Select
                        options={[
                          {
                            value: 'PAUSE',
                            label: '自动暂停让路（推荐：释放全部 DB 连接，迁移完自动续跑）',
                          },
                          {
                            value: 'THROTTLE',
                            label: '自动降速（迁移期间收紧至 ≤2 分片并发）',
                          },
                        ]}
                      />
                    </Form.Item>
                  </Col>
                  <Col xs={24} md={8}>
                    <Form.Item
                      name="numericTolerance"
                      label="数值精度容差"
                      tooltip="小数/浮点列允许的绝对差值阈值，设为 0 则使用 BigDecimal 精确相等比对"
                      rules={[{ required: true }]}
                    >
                      <Select
                        options={[
                          { value: 0.0001, label: '0.0001（默认容差）' },
                          { value: 0, label: '0（精确相等）' },
                          { value: 0.01, label: '0.01（宽松容差）' },
                        ]}
                      />
                    </Form.Item>
                  </Col>
                </Row>

                <Row gutter={16}>
                  <Col xs={24} sm={8}>
                    <Form.Item
                      name="parallelTables"
                      label="并行表数"
                      tooltip="同时执行流式精校的最大表数量（建议 1~4，默认 2）"
                      rules={[{ required: true }]}
                    >
                      <InputNumber min={1} max={8} style={{ width: '100%' }} />
                    </Form.Item>
                  </Col>
                  <Col xs={24} sm={8}>
                    <Form.Item
                      name="shardsPerTable"
                      label="单表分片数"
                      tooltip="单表按主键区间拆分的并行分片数，同时受数据源连接池 25% 配额保护"
                      rules={[{ required: true }]}
                    >
                      <InputNumber min={1} max={16} style={{ width: '100%' }} />
                    </Form.Item>
                  </Col>
                  <Col xs={24} sm={8}>
                    <Form.Item
                      name="maxDiffPerTable"
                      label="单表差异上限"
                      tooltip="单表落库保存的差异明细上限；超出后停止落库明细但继续精确统计总差异数"
                      rules={[{ required: true }]}
                    >
                      <InputNumber min={100} max={100000} step={1000} style={{ width: '100%' }} />
                    </Form.Item>
                  </Col>
                </Row>

                <Row gutter={16}>
                  <Col xs={12} sm={8}>
                    <Form.Item
                      name="ignoreNonDeterministic"
                      label="忽略非确定性列"
                      tooltip="自动跳过 now() / uuid() / sysdate / seqNext() / snowflake() 等动态生成列"
                      valuePropName="checked"
                      style={{ marginBottom: 0 }}
                    >
                      <Switch checkedChildren="开启" unCheckedChildren="关闭" />
                    </Form.Item>
                  </Col>
                  <Col xs={12} sm={8}>
                    <Form.Item
                      name="ignoreTimestampTrailingZeros"
                      label="忽略时间毫秒尾零"
                      tooltip="忽略时间戳小数位尾部的 0 差异（如 2026-01-01 12:00:00.100 与 .1 视为相等）"
                      valuePropName="checked"
                      style={{ marginBottom: 0 }}
                    >
                      <Switch checkedChildren="开启" unCheckedChildren="关闭" />
                    </Form.Item>
                  </Col>
                </Row>
              </Form>
            </div>
          </div>
        </Space>
      </Modal>

      {/* Diff Details Side Drawer */}
      <Drawer
        open={Boolean(diffDrawerTable)}
        onClose={() => {
          diffReqSeqRef.current += 1;
          activeDrawerTableIdRef.current = null;
          setDiffDrawerTable(null);
          setDiffPage(null);
          setLoadingDiffs(false);
          setSelectedDiffIds([]);
        }}
        width="min(1080px, 94vw)"
        destroyOnHidden
        title={
          diffDrawerTable && (
            <Space size={8} wrap>
              <FileSearch size={17} color="var(--brand-primary)" />
              <span>全量精校差异明细</span>
              <span className="code-inline mono">{diffDrawerTable.targetTable}</span>
              <StatusPill tone={getStrategyMeta(diffDrawerTable.strategy, diffDrawerTable.strategyLabel).tone}>
                {getStrategyMeta(diffDrawerTable.strategy, diffDrawerTable.strategyLabel).label}
              </StatusPill>
            </Space>
          )
        }
        extra={
          diffDrawerTable &&
          batchId &&
          runDetail && (
            <Space size={8} wrap>
              <Button
                size="small"
                loading={exportingCsv}
                icon={<Download size={12} strokeWidth={1.8} />}
                onClick={() => void handleExportCsv(diffDrawerTable.id, diffDrawerTable.targetTable)}
              >
                导出当前表 CSV
              </Button>
              {selectedDiffIds.length > 0 &&
                (isDrawerStrategyUnrepairable ? (
                  <Tooltip title={UNREPAIRABLE_STRATEGY_TIP}>
                    <span style={{ display: 'inline-flex' }}>
                      <Button
                        size="small"
                        type="primary"
                        disabled
                        icon={<Wrench size={12} />}
                      >
                        修复已勾选 ({selectedDiffIds.length})
                      </Button>
                    </span>
                  </Tooltip>
                ) : (
                  <Popconfirm
                    title={`确认安全修复已勾选的 ${selectedDiffIds.length} 条差异行？`}
                    description="安全保护：仅补录目标缺失行与覆写字段值不等行，绝不自动删除目标库多余行。"
                    okText="开始修复"
                    cancelText="取消"
                    onConfirm={() => void handleRepairDiffs({ diffIds: selectedDiffIds })}
                  >
                    <Button
                      size="small"
                      type="primary"
                      loading={repairing}
                      icon={<Wrench size={12} />}
                    >
                      修复已勾选 ({selectedDiffIds.length})
                    </Button>
                  </Popconfirm>
                ))}
              {isDrawerStrategyUnrepairable ? (
                <Tooltip title={UNREPAIRABLE_STRATEGY_TIP}>
                  <span style={{ display: 'inline-flex' }}>
                    <Button
                      size="small"
                      type="primary"
                      disabled
                      icon={<Wrench size={12} />}
                    >
                      一键修复当前表全部缺失/值不等行
                    </Button>
                  </span>
                </Tooltip>
              ) : (
                <Popconfirm
                  title={`一键修复表 ${diffDrawerTable.targetTable} 全部缺失与值不等行？`}
                  description="安全保护：仅补录「目标缺失」与覆写「字段值不等」行，绝不自动删除目标库多余行（EXTRA_IN_TARGET 将自动跳过）。"
                  okText="确认一键修复"
                  cancelText="取消"
                  onConfirm={() => void handleRepairDiffs({ repairAllFixable: true })}
                >
                  <Button
                    size="small"
                    type="primary"
                    disabled={drawerFixableCount === 0}
                    loading={repairing}
                    icon={<Wrench size={12} />}
                  >
                    一键修复当前表全部缺失/值不等行
                  </Button>
                </Popconfirm>
              )}
            </Space>
          )
        }
        styles={{ body: { background: 'var(--bg-canvas)', padding: '16px 20px' } }}
      >
        {diffDrawerTable && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <Alert
              type="info"
              showIcon
              icon={<ShieldCheck size={16} />}
              message="安全修复保护：仅补录缺失与覆写值不等行，绝不自动删除目标库多余行"
              description={
                <span style={{ fontSize: 'var(--fs-xs)' }}>
                  当前表共检出：
                  <strong className="mono" style={{ color: 'var(--status-red-text)', margin: '0 4px' }}>
                    目标缺失 {(diffDrawerTable.missingRows || 0).toLocaleString()} 行
                  </strong>
                  ·
                  <strong className="mono" style={{ color: 'var(--status-amber-text)', margin: '0 4px' }}>
                    字段值不等 {(diffDrawerTable.mismatchRows || 0).toLocaleString()} 行
                  </strong>
                  ·
                  <strong className="mono" style={{ color: 'var(--status-violet-text)', margin: '0 4px' }}>
                    目标多余 {(diffDrawerTable.extraRows || 0).toLocaleString()} 行（受保护不删）
                  </strong>
                </span>
              }
            />

            {(diffDrawerTable.diffTruncated || diffPage?.diffTruncated) && (
              <Alert
                type="warning"
                showIcon
                icon={<AlertTriangle size={15} />}
                message="差异明细已触发单表落库上限保护"
                description="为保障管控库存储性能，仅保留前若干条差异明细供排查与修复，上方汇总的差异总行数保持 100% 精确。"
              />
            )}

            <div
              className="geist-card"
              style={{
                padding: '10px 14px',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                flexWrap: 'wrap',
                gap: 10,
              }}
            >
              <Segmented
                size="small"
                value={diffTypeFilter}
                onChange={(v) => {
                  const next = v as FullVerifyDiffType | '';
                  setDiffTypeFilter(next);
                  setDiffCurrentPage(1);
                  setSelectedDiffIds([]);
                  void loadTableDiffs(diffDrawerTable, {
                    diffType: next,
                    keyword: diffKeyword,
                    page: 1,
                    pageSize: diffPageSize,
                  });
                }}
                options={[
                  { value: '', label: '全部差异' },
                  {
                    value: 'MISSING_IN_TARGET',
                    label: `目标缺失 (${(diffDrawerTable.missingRows || 0).toLocaleString()})`,
                  },
                  {
                    value: 'VALUE_MISMATCH',
                    label: `字段值不等 (${(diffDrawerTable.mismatchRows || 0).toLocaleString()})`,
                  },
                  {
                    value: 'EXTRA_IN_TARGET',
                    label: `目标多余 (${(diffDrawerTable.extraRows || 0).toLocaleString()})`,
                  },
                ]}
              />

              <Space size={8} wrap>
                <Input.Search
                  size="small"
                  allowClear
                  style={{ width: 240 }}
                  placeholder="搜索主键值或差异字段内容"
                  value={diffKeywordInput}
                  onChange={(e) => {
                    setDiffKeywordInput(e.target.value);
                    if (e.target.value === '' && diffKeyword !== '') {
                      setDiffKeyword('');
                      setDiffCurrentPage(1);
                      void loadTableDiffs(diffDrawerTable, {
                        diffType: diffTypeFilter,
                        keyword: '',
                        page: 1,
                        pageSize: diffPageSize,
                      });
                    }
                  }}
                  onSearch={(val) => {
                    const trimmed = val.trim();
                    setDiffKeyword(trimmed);
                    setDiffCurrentPage(1);
                    setSelectedDiffIds([]);
                    void loadTableDiffs(diffDrawerTable, {
                      diffType: diffTypeFilter,
                      keyword: trimmed,
                      page: 1,
                      pageSize: diffPageSize,
                    });
                  }}
                />
                <Button
                  size="small"
                  loading={loadingDiffs}
                  icon={<RefreshCw size={12} />}
                  onClick={() =>
                    void loadTableDiffs(diffDrawerTable, {
                      page: diffCurrentPage,
                      pageSize: diffPageSize,
                    })
                  }
                >
                  刷新
                </Button>
              </Space>
            </div>

            <div className="geist-card" style={{ padding: 0, overflow: 'hidden' }}>
              <Table
                size="small"
                rowKey="id"
                loading={loadingDiffs}
                columns={diffDrawerColumns}
                dataSource={diffPage?.records || []}
                scroll={{ x: 960 }}
                rowSelection={{
                  selectedRowKeys: selectedDiffIds,
                  onChange: (keys) => setSelectedDiffIds(keys.map(String)),
                  getCheckboxProps: (row: FullVerifyDiffItem) => ({
                    disabled:
                      isDrawerStrategyUnrepairable ||
                      row.diffType === 'EXTRA_IN_TARGET' ||
                      row.fixStatus === 'FIXED',
                  }),
                }}
                pagination={{
                  current: diffCurrentPage,
                  pageSize: diffPageSize,
                  total: diffPage?.total || 0,
                  showSizeChanger: true,
                  pageSizeOptions: [10, 20, 50, 100],
                  showTotal: (t) => `共 ${t.toLocaleString()} 条差异明细`,
                  onChange: (p, ps) => {
                    setSelectedDiffIds([]);
                    void loadTableDiffs(diffDrawerTable, { page: p, pageSize: ps });
                  },
                }}
                locale={{
                  emptyText: (
                    <Empty
                      image={Empty.PRESENTED_IMAGE_SIMPLE}
                      description="当前筛选条件下无差异记录"
                    />
                  ),
                }}
              />
            </div>
          </Space>
        )}
      </Drawer>
    </>
  );
}
