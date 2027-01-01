import React, { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Alert,
  AutoComplete,
  Button,
  Card,
  Col,
  Divider,
  Drawer,
  Empty,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Row,
  Segmented,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  Typography,
  message,
} from 'antd';
import {
  ArrowRight,
  Ban,
  Check,
  ChevronDown,
  ChevronUp,
  Copy,
  Download,
  ExternalLink,
  FileCheck2,
  FileSpreadsheet,
  FileText,
  GitBranch,
  HelpCircle,
  Pencil,
  RefreshCw,
  RotateCcw,
  RotateCw,
  ScanSearch,
  Search,
  ShieldCheck,
  Sparkles,
  Wrench,
  X,
} from 'lucide-react';
import { api } from '../../api/client';
import {
  bucketVerifyApi,
  type BucketVerifyBatchResult,
  type TableBucketVerifyResult,
} from '../../api/bucketVerifyApi';
import type { ActiveFullVerifySummary } from '../../api/fullRowVerifyApi';
import FullRowVerifyPanel, { isFullVerifyActiveStatus } from './FullRowVerifyPanel';
import type {
  BatchPatchReplayRequest,
  DirtyErrorSummaryItem,
  MigDirtyRecord,
  MigExecBatch,
  MigProject,
  MigVerifyReport,
} from '../../types/migrator';
import { KpiCard, StatusPill } from '../ui/GeistUI';
import '../../styles/workspace-ux.css';

const { Text } = Typography;
const BucketVerifyDrawer = lazy(() => import('./BucketVerifyDrawer'));

interface ParsedDirtyError {
  locationLabel?: string;
  targetCol?: string;
  locationKind?: 'field' | 'ctx' | 'route' | 'idmap';
  body: string;
  formula?: string;
  extraNote?: string;
}

const JUMPABLE_MAPPING_ERROR_TYPES = new Set([
  'LEN_OVERFLOW',
  'LENGTH_EXCEED',
  'TRANSFORM_ERR',
  'NOT_NULL',
]);

function parseDirtyErrorMsg(raw?: string | null): ParsedDirtyError {
  const text = (raw || '').trim();
  if (!text) {
    return { body: '' };
  }

  let rest = text;
  let extraNote: string | undefined;
  const extraMatch = rest.match(/（(本行另有\s*\d+\s*个字段同时报错)）$/);
  if (extraMatch) {
    extraNote = extraMatch[1];
    rest = rest.slice(0, rest.length - extraMatch[0].length).trim();
  }

  let formula: string | undefined;
  const formulaSepIdx = rest.indexOf('｜公式：');
  if (formulaSepIdx >= 0) {
    formula = rest.slice(formulaSepIdx + '｜公式：'.length).trim() || undefined;
    rest = rest.slice(0, formulaSepIdx).trim();
  }

  let locationLabel: string | undefined;
  let targetCol: string | undefined;
  let locationKind: ParsedDirtyError['locationKind'];

  const fieldMatch = rest.match(/^\[字段\s+(.+?)(?:\s*->\s*([^\]]+))?\]\s*/);
  if (fieldMatch) {
    targetCol = fieldMatch[1].trim();
    const colType = fieldMatch[2]?.trim();
    locationLabel = colType ? `字段 ${targetCol} → ${colType}` : `字段 ${targetCol}`;
    locationKind = 'field';
    rest = rest.slice(fieldMatch[0].length).trim();
  } else {
    const ctxMatch = rest.match(/^\[上下文变量\s+([^\]]+)\]\s*/);
    if (ctxMatch) {
      locationLabel = ctxMatch[1].trim();
      locationKind = 'ctx';
      rest = rest.slice(ctxMatch[0].length).trim();
    } else {
      const routeMatch = rest.match(/^\[表\s+[^\]]+\s+路由条件\]\s*/);
      if (routeMatch) {
        locationLabel = '路由条件';
        locationKind = 'route';
        rest = rest.slice(routeMatch[0].length).trim();
      } else {
        const idMapMatch = rest.match(/^\[(ID映射键\s+[^\]]+)\]\s*/);
        if (idMapMatch) {
          locationLabel = idMapMatch[1].trim();
          locationKind = 'idmap';
          rest = rest.slice(idMapMatch[0].length).trim();
        }
      }
    }
  }

  return {
    locationLabel,
    targetCol,
    locationKind,
    body: rest || (locationLabel || formula ? '' : text),
    formula,
    extraNote,
  };
}

interface Props {
  project: MigProject;
  selectedBatchId?: string;
  onSelectBatch: (batchId: string) => void;
  initialTableFilter?: string;
  openDirtyNonce?: number;
  onConsumeInitialTableFilter?: () => void;
  onOpenRowXRay?: (targetTable?: string, pkValue?: string, lookupBy?: 'SOURCE_PK' | 'TARGET_PK') => void;
}

const BATCH_STATUS_LABEL: Record<string, string> = {
  SUCCESS: '已完成',
  RUNNING: '执行中',
  PENDING: '待执行',
  PAUSED: '已暂停',
  PARTIAL_FAIL: '部分失败',
  FAILED: '失败',
  FUSED: '异常过多已停',
  CANCELLED: '已取消',
};

const COMMON_ERROR_TYPES = [
  'TRANSFORM_ERR',
  'LENGTH_EXCEED',
  'LEN_OVERFLOW',
  'NOT_NULL',
  'TYPE_MISMATCH',
  'NULL_CONSTRAINT',
  'UNIQUE_CONFLICT',
  'FK_VIOLATION',
  'TRANSFORM_ERROR',
  'EXPR_ERROR',
  'DB_WRITE_ERROR',
];

function isNonZeroDiffVal(v?: string): boolean {
  if (!v) return false;
  const trimmed = v.trim();
  if (!trimmed || trimmed === '-' || trimmed === '一致' || trimmed === 'PASS') return false;
  if (/^0(\.0+)?$/.test(trimmed)) return false;
  if (/^0\s*处/.test(trimmed)) return false;
  return true;
}

function getVerifyLevelGroup(verifyType: string): 'L1' | 'L2' | 'L3' {
  if (verifyType === 'COUNT') return 'L1';
  if (verifyType === 'SAMPLE') return 'L3';
  return 'L2';
}

function mergeBucketVerifyResult(
  prev: BucketVerifyBatchResult | null,
  incoming: BucketVerifyBatchResult,
  isSubset: boolean
): BucketVerifyBatchResult {
  if (!isSubset || !prev || String(prev.batchId) !== String(incoming.batchId)) {
    return incoming;
  }
  const incomingByKey = new Map<string, TableBucketVerifyResult>();
  const incomingTablesLower = new Set<string>();
  for (const t of incoming.tables || []) {
    const key = `${t.jobCode}::${(t.targetTable || '').toLowerCase()}`;
    incomingByKey.set(key, t);
    if (t.targetTable) {
      incomingTablesLower.add(t.targetTable.toLowerCase());
    }
  }
  const mergedTables: TableBucketVerifyResult[] = [];
  const consumedKeys = new Set<string>();
  for (const oldT of prev.tables || []) {
    const key = `${oldT.jobCode}::${(oldT.targetTable || '').toLowerCase()}`;
    const exactHit = incomingByKey.get(key);
    if (exactHit) {
      mergedTables.push(exactHit);
      consumedKeys.add(key);
    } else if (oldT.targetTable && incomingTablesLower.has(oldT.targetTable.toLowerCase())) {
      continue;
    } else {
      mergedTables.push(oldT);
    }
  }
  for (const t of incoming.tables || []) {
    const key = `${t.jobCode}::${(t.targetTable || '').toLowerCase()}`;
    if (!consumedKeys.has(key)) {
      mergedTables.push(t);
      consumedKeys.add(key);
    }
  }
  const verified = mergedTables.filter((t) => t.status !== 'SKIPPED');
  const skipped = mergedTables.filter((t) => t.status === 'SKIPPED');
  const passed = verified.filter((t) => t.status === 'PASS');
  const mismatch = verified.filter((t) => t.status === 'MISMATCH' || t.status === 'ERROR');
  const totalBucketCount = verified.reduce((acc, t) => acc + (t.buckets?.length || 0), 0);
  const mismatchBucketCount = verified.reduce((acc, t) => acc + (t.mismatchBucketCount || 0), 0);
  const totalSourceRows = verified.reduce((acc, t) => acc + (t.sourceTotalRows || 0), 0);
  const totalTargetRows = verified.reduce((acc, t) => acc + (t.targetTotalRows || 0), 0);
  return {
    ...incoming,
    tables: mergedTables,
    verifiedTableCount: verified.length,
    passedTableCount: passed.length,
    mismatchTableCount: mismatch.length,
    skippedTableCount: skipped.length,
    totalBucketCount,
    mismatchBucketCount,
    totalSourceRows,
    totalTargetRows,
    allPassed: verified.length > 0 && mismatch.length === 0 && mismatchBucketCount === 0,
  };
}

function formatPrettyJson(raw?: string): string {
  if (!raw) return '{}';
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

function buildPayloadFromRow(
  editFields: Record<string, string>,
  nullFlags: Record<string, boolean>,
  originalRow: Record<string, unknown>
): Record<string, unknown> {
  const payload: Record<string, unknown> = {};
  for (const [k, rawStr] of Object.entries(editFields)) {
    if (nullFlags[k]) {
      payload[k] = null;
      continue;
    }
    const origVal = originalRow[k];
    if (typeof origVal === 'number') {
      if (rawStr === String(origVal)) {
        payload[k] = origVal;
      } else {
        const trimmed = rawStr.trim();
        const num = Number(trimmed);
        if (trimmed !== '' && Number.isFinite(num) && String(num) === trimmed) {
          payload[k] = num;
        } else {
          payload[k] = rawStr;
        }
      }
    } else if (typeof origVal === 'boolean') {
      if (rawStr === 'true') payload[k] = true;
      else if (rawStr === 'false') payload[k] = false;
      else payload[k] = rawStr;
    } else if (typeof origVal === 'object' && origVal !== null) {
      const origStr = JSON.stringify(origVal);
      if (rawStr === origStr) {
        payload[k] = origVal;
      } else {
        try {
          payload[k] = JSON.parse(rawStr);
        } catch {
          payload[k] = rawStr;
        }
      }
    } else {
      // Preserve empty string "" strictly as "" (never silently coerce to null)
      payload[k] = rawStr;
    }
  }
  return payload;
}

export default function DirtyAndVerifyTab({
  project,
  selectedBatchId,
  onSelectBatch,
  initialTableFilter,
  openDirtyNonce = 0,
  onConsumeInitialTableFilter,
  onOpenRowXRay,
}: Props) {
  const navigate = useNavigate();
  const [activeSection, setActiveSection] = useState<'dirty' | 'verify' | 'fullVerify'>(() =>
    initialTableFilter || openDirtyNonce > 0 ? 'dirty' : 'verify'
  );
  const userSelectedSectionRef = useRef(false);
  const lastDirtyOpenNonceRef = useRef(openDirtyNonce);
  const [bucketVerifyOpen, setBucketVerifyOpen] = useState(false);
  const [bucketVerifyResult, setBucketVerifyResult] = useState<BucketVerifyBatchResult | null>(null);
  const [bucketDrawerTableKey, setBucketDrawerTableKey] = useState<string | undefined>(undefined);
  const [fullVerifyStartOpen, setFullVerifyStartOpen] = useState(false);
  const [activeFullVerify, setActiveFullVerify] = useState<ActiveFullVerifySummary | null>(null);
  const [batches, setBatches] = useState<MigExecBatch[]>([]);
  const [batchId, setBatchId] = useState<string | undefined>(selectedBatchId);
  const [dirtyRecords, setDirtyRecords] = useState<MigDirtyRecord[]>([]);
  const [dirtyTotal, setDirtyTotal] = useState<number>(0);
  const [unfilteredDirtyTotal, setUnfilteredDirtyTotal] = useState<number | null>(null);
  const [dirtyPage, setDirtyPage] = useState<number>(1);
  const [dirtyPageSize, setDirtyPageSize] = useState<number>(10);
  const [verifyReports, setVerifyReports] = useState<MigVerifyReport[]>([]);
  const [dirtySummary, setDirtySummary] = useState<DirtyErrorSummaryItem[]>([]);
  const [summaryExpanded, setSummaryExpanded] = useState(false);

  // Mapping job resolution for jumping directly to Mapping Editor (e.g. on LEN_OVERFLOW)
  const [jobRunToJobId, setJobRunToJobId] = useState<Record<string, string>>({});
  const [tableToJobId, setTableToJobId] = useState<Record<string, string>>({});

  // Guard refs to prevent redundant double-fetch on batch switch
  const loadedProjectIdRef = useRef<string | undefined>(undefined);
  const loadedBatchIdRef = useRef<string | undefined>(undefined);

  // Verification report triage filters & selective table verify
  const [onlyFailedVerify, setOnlyFailedVerify] = useState(false);
  const [verifyLevelFilter, setVerifyLevelFilter] = useState<'ALL' | 'L1' | 'L2' | 'L3' | 'BUCKET'>('ALL');
  const [verifyTableKeyword, setVerifyTableKeyword] = useState('');
  const [selectedVerifyRowIds, setSelectedVerifyRowIds] = useState<string[]>([]);

  // Dirty record server-side filters
  const [statusFilter, setStatusFilter] = useState<string | undefined>(undefined);
  const [targetTableFilter, setTargetTableFilter] = useState<string | undefined>(undefined);
  const [targetTableSearch, setTargetTableSearch] = useState('');
  const [errorTypeFilter, setErrorTypeFilter] = useState<string | undefined>(undefined);
  const [errorTypeSearch, setErrorTypeSearch] = useState('');
  const [knownTables, setKnownTables] = useState<string[]>([]);
  const [knownErrorTypes, setKnownErrorTypes] = useState<string[]>([]);

  // Bulk selection & loading states
  const [selectedDirtyIds, setSelectedDirtyIds] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const [verifying, setVerifying] = useState(false);
  const [retryingAll, setRetryingAll] = useState(false);
  const [retransforming, setRetransforming] = useState(false);
  const [ignoringId, setIgnoringId] = useState<string | null>(null);
  const [batchDirtyOpLoading, setBatchDirtyOpLoading] = useState<'ignore' | 'retry' | 'retransform' | null>(null);

  // Batch column patch replay modal
  const [patchModalOpen, setPatchModalOpen] = useState(false);
  const [patchSubmitting, setPatchSubmitting] = useState(false);
  const [patchForm] = Form.useForm<{
    targetColumn: string;
    operation: BatchPatchReplayRequest['operation'];
    value?: string;
    maxLength?: number;
    limit?: number;
  }>();
  const watchedPatchOp = Form.useWatch('operation', patchForm) as BatchPatchReplayRequest['operation'] | undefined;

  // Online Fix & Retry Modal state
  const [fixingRecord, setFixingRecord] = useState<MigDirtyRecord | null>(null);
  const [fixModalLoading, setFixModalLoading] = useState(false);
  const fixModalSeqRef = useRef(0);
  const [originalRow, setOriginalRow] = useState<Record<string, unknown>>({});
  const [editFields, setEditFields] = useState<Record<string, string>>({});
  const [nullFlags, setNullFlags] = useState<Record<string, boolean>>({});
  const [fieldSearch, setFieldSearch] = useState('');
  const [sourceJsonExpanded, setSourceJsonExpanded] = useState(false);
  const [copiedSourceJson, setCopiedSourceJson] = useState(false);
  const [retrying, setRetrying] = useState(false);

  // Load targetTable -> jobId fallback map once per project
  useEffect(() => {
    let active = true;
    api
      .listJobs(project.id)
      .then((jobs) => {
        if (!active) return;
        const map: Record<string, string> = {};
        jobs.forEach((j) => {
          (j.targetTables || []).forEach((t) => {
            if (t && !map[t.toLowerCase()]) map[t.toLowerCase()] = j.id;
          });
          if ((!j.targetTables || j.targetTables.length === 0) && j.jobName) {
            const m = j.jobName.match(/^.+?\s*(?:->|→)\s*(.+)$/);
            if (m) {
              m[1]
                .split(/[,，/]/)
                .map((s) => s.trim())
                .filter(Boolean)
                .forEach((t) => {
                  if (!map[t.toLowerCase()]) map[t.toLowerCase()] = j.id;
                });
            }
          }
        });
        setTableToJobId(map);
      })
      .catch(() => {
        if (active) setTableToJobId({});
      });
    return () => {
      active = false;
    };
  }, [project.id]);

  // Load jobRunId -> jobId map for active batch
  useEffect(() => {
    if (!batchId) {
      setJobRunToJobId({});
      return;
    }
    let active = true;
    api
      .getBatchDetail(batchId)
      .then((det) => {
        if (!active) return;
        const map: Record<string, string> = {};
        (det.jobRuns || []).forEach((jr) => {
          if (jr.id && jr.jobId) map[jr.id] = jr.jobId;
        });
        setJobRunToJobId(map);
      })
      .catch(() => {
        if (active) setJobRunToJobId({});
      });
    return () => {
      active = false;
    };
  }, [batchId]);

  const resolveJobIdForDirty = useCallback(
    (rec?: MigDirtyRecord | null): string | undefined => {
      if (!rec) return undefined;
      if (rec.jobRunId && jobRunToJobId[rec.jobRunId]) return jobRunToJobId[rec.jobRunId];
      if (rec.targetTable && tableToJobId[rec.targetTable.toLowerCase()]) {
        return tableToJobId[rec.targetTable.toLowerCase()];
      }
      return undefined;
    },
    [jobRunToJobId, tableToJobId]
  );

  const loadDirtySummary = useCallback(async (bid: string) => {
    try {
      const list = await api.getDirtySummary(bid);
      setDirtySummary(list || []);
      setKnownTables((prev) =>
        Array.from(new Set([...prev, ...(list || []).map((x) => x.targetTable).filter(Boolean)]))
      );
      setKnownErrorTypes((prev) =>
        Array.from(new Set([...prev, ...(list || []).map((x) => x.errorType).filter(Boolean)]))
      );
    } catch {
      setDirtySummary([]);
    }
  }, []);

  const loadForBatch = useCallback(
    async (
      bid: string,
      opts?: {
        fixStatus?: string;
        targetTable?: string;
        errorType?: string;
        page?: number;
        pageSize?: number;
        skipVerify?: boolean;
        refreshSummary?: boolean;
      }
    ) => {
      const nextFixStatus = opts && 'fixStatus' in opts ? opts.fixStatus : statusFilter;
      const nextTargetTable = opts && 'targetTable' in opts ? opts.targetTable : targetTableFilter;
      const nextErrorType = opts && 'errorType' in opts ? opts.errorType : errorTypeFilter;
      const nextPage = opts?.page ?? 1;
      const nextPageSize = opts?.pageSize ?? dirtyPageSize;

      setLoading(true);
      try {
        const dirtyPromise = api.pageDirtyRecords(bid, {
          ...(nextFixStatus ? { fixStatus: nextFixStatus } : {}),
          ...(nextTargetTable ? { targetTable: nextTargetTable } : {}),
          ...(nextErrorType ? { errorType: nextErrorType } : {}),
          page: nextPage,
          pageSize: nextPageSize,
        });

        const isUnfiltered = !nextFixStatus && !nextTargetTable && !nextErrorType;

        if (opts?.skipVerify) {
          const dPage = await dirtyPromise;
          if (opts.refreshSummary) {
            void loadDirtySummary(bid);
          }
          const recs = dPage.records || [];
          setDirtyRecords(recs);
          setDirtyTotal(dPage.total || 0);
          if (isUnfiltered) setUnfilteredDirtyTotal(dPage.total || 0);
          setDirtyPage(dPage.page || nextPage);
          setDirtyPageSize(dPage.pageSize || nextPageSize);
          setKnownTables((prev) =>
            Array.from(new Set([...prev, ...recs.map((r) => r.targetTable).filter(Boolean)]))
          );
          setKnownErrorTypes((prev) =>
            Array.from(new Set([...prev, ...recs.map((r) => r.errorType).filter(Boolean)]))
          );
          return recs;
        }

        const [dPage, vList, summaryList] = await Promise.all([
          dirtyPromise,
          api.getVerifyReport(bid),
          api.getDirtySummary(bid).catch(() => [] as DirtyErrorSummaryItem[]),
        ]);
        const recs = dPage.records || [];
        setDirtyRecords(recs);
        setDirtyTotal(dPage.total || 0);
        if (isUnfiltered) setUnfilteredDirtyTotal(dPage.total || 0);
        setDirtyPage(dPage.page || nextPage);
        setDirtyPageSize(dPage.pageSize || nextPageSize);
        setVerifyReports(vList);
        setSelectedVerifyRowIds([]);
        setDirtySummary(summaryList || []);
        setKnownTables((prev) =>
          Array.from(
            new Set([
              ...prev,
              ...recs.map((r) => r.targetTable).filter(Boolean),
              ...vList.map((v) => v.targetTable).filter(Boolean),
              ...(summaryList || []).map((s) => s.targetTable).filter(Boolean),
            ])
          )
        );
        setKnownErrorTypes((prev) =>
          Array.from(
            new Set([
              ...prev,
              ...recs.map((r) => r.errorType).filter(Boolean),
              ...(summaryList || []).map((s) => s.errorType).filter(Boolean),
            ])
          )
        );
        return recs;
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '加载脏数据与对账报告失败');
        return [];
      } finally {
        setLoading(false);
      }
    },
    [statusFilter, targetTableFilter, errorTypeFilter, dirtyPageSize, loadDirtySummary]
  );

  useEffect(() => {
    if (openDirtyNonce > 0 && openDirtyNonce !== lastDirtyOpenNonceRef.current) {
      lastDirtyOpenNonceRef.current = openDirtyNonce;
      setActiveSection('dirty');
    }
  }, [openDirtyNonce]);

  useEffect(() => {
    const projectChanged = loadedProjectIdRef.current !== project.id;
    if (
      !projectChanged &&
      !initialTableFilter &&
      selectedBatchId &&
      selectedBatchId === loadedBatchIdRef.current
    ) {
      return;
    }

    if (projectChanged) {
      loadedProjectIdRef.current = project.id;
      loadedBatchIdRef.current = undefined;
      userSelectedSectionRef.current = false;
      setKnownTables([]);
      setKnownErrorTypes([]);
      setSelectedDirtyIds([]);
      setStatusFilter(undefined);
      setTargetTableFilter(initialTableFilter);
      setErrorTypeFilter(undefined);
      setVerifyLevelFilter('ALL');
      setVerifyTableKeyword('');
      setOnlyFailedVerify(false);
      setBucketVerifyResult(null);
      setBucketDrawerTableKey(undefined);
      if (initialTableFilter) {
        setActiveSection('dirty');
        onConsumeInitialTableFilter?.();
      }
      api
        .listBatches(project.id)
        .then((list) => {
          setBatches(list);
          const target = selectedBatchId || list[0]?.id;
          const targetMeta = list.find((b) => b.id === target);
          if (!userSelectedSectionRef.current) {
            if (initialTableFilter || (targetMeta && targetMeta.totalDirty > 0)) {
              setActiveSection('dirty');
            } else {
              setActiveSection('verify');
            }
          }
          if (target) {
            loadedBatchIdRef.current = target;
            setBatchId(target);
            onSelectBatch(target);
            loadForBatch(target, {
              fixStatus: undefined,
              targetTable: initialTableFilter,
              errorType: undefined,
              page: 1,
              pageSize: dirtyPageSize,
            });
          } else {
            setBatchId(undefined);
            setDirtyRecords([]);
            setDirtyTotal(0);
            setUnfilteredDirtyTotal(null);
            setVerifyReports([]);
          }
        })
        .catch((e: unknown) => {
          message.error(e instanceof Error ? e.message : '加载执行记录列表失败');
        });
      return;
    }

    if (selectedBatchId && selectedBatchId !== loadedBatchIdRef.current) {
      loadedBatchIdRef.current = selectedBatchId;
      setBatchId(selectedBatchId);
      setSelectedDirtyIds([]);
      setKnownTables([]);
      setKnownErrorTypes([]);
      const effectiveTableFilter = initialTableFilter || targetTableFilter;
      if (initialTableFilter) {
        setTargetTableFilter(initialTableFilter);
        setActiveSection('dirty');
        onConsumeInitialTableFilter?.();
      }
      if (!batches.some((b) => b.id === selectedBatchId)) {
        api
          .listBatches(project.id)
          .then(setBatches)
          .catch((e: unknown) => {
            message.error(e instanceof Error ? e.message : '刷新执行记录列表失败');
          });
      }
      loadForBatch(selectedBatchId, {
        fixStatus: statusFilter,
        targetTable: effectiveTableFilter,
        errorType: errorTypeFilter,
        page: 1,
        pageSize: dirtyPageSize,
      });
      return;
    }

    if (initialTableFilter && batchId) {
      setTargetTableFilter(initialTableFilter);
      setActiveSection('dirty');
      setDirtyPage(1);
      setSelectedDirtyIds([]);
      onConsumeInitialTableFilter?.();
      loadForBatch(batchId, {
        targetTable: initialTableFilter,
        page: 1,
        pageSize: dirtyPageSize,
        skipVerify: true,
      });
    }
  }, [
    project.id,
    selectedBatchId,
    batches,
    onSelectBatch,
    loadForBatch,
    statusFilter,
    targetTableFilter,
    errorTypeFilter,
    dirtyPageSize,
  ]);

  const handleBatchChange = (bid: string) => {
    if (bid === batchId) return;
    loadedBatchIdRef.current = bid;
    setBatchId(bid);
    onSelectBatch(bid);
    setDirtyPage(1);
    setSelectedDirtyIds([]);
    setKnownTables([]);
    setKnownErrorTypes([]);
    setTargetTableFilter(undefined);
    setErrorTypeFilter(undefined);
    setBucketVerifyResult(null);
    setBucketDrawerTableKey(undefined);
    if (verifyLevelFilter === 'BUCKET') {
      setVerifyLevelFilter('ALL');
    }
    loadForBatch(bid, {
      fixStatus: statusFilter,
      targetTable: undefined,
      errorType: undefined,
      page: 1,
      pageSize: dirtyPageSize,
    });
  };

  const hydrateFixFields = useCallback((rec: MigDirtyRecord) => {
    try {
      const parsed = JSON.parse(
        rec.fixedRowJson || rec.transformedRowJson || rec.sourceRowJson || '{}'
      ) as Record<string, unknown>;
      const flat: Record<string, string> = {};
      const nulls: Record<string, boolean> = {};
      Object.entries(parsed).forEach(([k, v]) => {
        if (v === null || v === undefined) {
          flat[k] = '';
          nulls[k] = true;
        } else if (typeof v === 'object') {
          flat[k] = JSON.stringify(v);
          nulls[k] = false;
        } else {
          flat[k] = String(v);
          nulls[k] = false;
        }
      });
      setOriginalRow(parsed);
      setEditFields(flat);
      setNullFlags(nulls);
    } catch {
      setOriginalRow({});
      setEditFields({});
      setNullFlags({});
    }
  }, []);

  const closeFixModal = useCallback(() => {
    fixModalSeqRef.current += 1;
    setFixModalLoading(false);
    setFixingRecord(null);
  }, []);

  const openFixModal = useCallback(
    async (rec: MigDirtyRecord) => {
      const seq = ++fixModalSeqRef.current;
      setFixingRecord(rec);
      setFieldSearch('');
      setSourceJsonExpanded(false);
      setCopiedSourceJson(false);
      setOriginalRow({});
      setEditFields({});
      setNullFlags({});
      setFixModalLoading(true);
      try {
        const full = await api.getDirtyRecordDetail(rec.id);
        if (seq !== fixModalSeqRef.current) return;
        setFixingRecord(full);
        hydrateFixFields(full);
      } catch (e: unknown) {
        if (seq !== fixModalSeqRef.current) return;
        message.error(e instanceof Error ? e.message : '加载失败记录完整字段详情失败');
        setFixingRecord(null);
      } finally {
        if (seq === fixModalSeqRef.current) {
          setFixModalLoading(false);
        }
      }
    },
    [hydrateFixFields]
  );

  const submitFixInternal = async (advanceNext: boolean) => {
    if (!fixingRecord || !batchId) return;
    const hasFieldDiff = Object.keys(editFields).some((col) => {
      const origRaw = originalRow[col];
      const origIsNull = origRaw === null || origRaw === undefined;
      const isNull = Boolean(nullFlags[col]);
      return origIsNull !== isNull || (!origIsNull && String(origRaw) !== editFields[col]);
    });
    if (!hasFieldDiff) {
      message.info('当前未修改任何字段，将按现有字段快照直接重试入库');
    }
    setRetrying(true);
    try {
      const payload = buildPayloadFromRow(editFields, nullFlags, originalRow);
      await api.fixRetryDirty(fixingRecord.id, payload);
      message.success(
        hasFieldDiff ? '异常记录已修改并重新写入目标库！' : '已按原值快照重试并成功写入目标库！'
      );
      setSelectedDirtyIds((prev) => prev.filter((id) => id !== fixingRecord.id));

      const currentIdx = dirtyRecords.findIndex((r) => r.id === fixingRecord.id);
      const localNext =
        dirtyRecords.slice(currentIdx + 1).find((r) => r.fixStatus === 'UNFIXED') ||
        dirtyRecords.find((r) => r.id !== fixingRecord.id && r.fixStatus === 'UNFIXED');

      const refreshed = await loadForBatch(batchId, {
        page: dirtyPage,
        pageSize: dirtyPageSize,
        skipVerify: true,
        refreshSummary: true,
      });

      if (!advanceNext) {
        setFixingRecord(null);
        return;
      }

      const nextFromRefreshed = refreshed.find(
        (r) => r.id !== fixingRecord.id && r.fixStatus === 'UNFIXED'
      );
      if (localNext && refreshed.some((r) => r.id === localNext.id && r.fixStatus === 'UNFIXED')) {
        openFixModal(localNext);
        return;
      }
      if (nextFromRefreshed) {
        openFixModal(nextFromRefreshed);
        return;
      }

      // Check if another page has remaining UNFIXED records under current table/errorType filters
      try {
        const probe = await api.pageDirtyRecords(batchId, {
          fixStatus: 'UNFIXED',
          ...(targetTableFilter ? { targetTable: targetTableFilter } : {}),
          ...(errorTypeFilter ? { errorType: errorTypeFilter } : {}),
          page: 1,
          pageSize: 5,
        });
        const nextRec = (probe.records || []).find((r) => r.id !== fixingRecord.id);
        if (nextRec) {
          openFixModal(nextRec);
          return;
        }
      } catch {
        // fallback to closing modal
      }
      setFixingRecord(null);
      message.success('当前条件下所有待修复记录已处理完毕！');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '重跑写入失败');
    } finally {
      setRetrying(false);
    }
  };

  const handleIgnoreDirty = async (dirtyId: string) => {
    if (!batchId) return;
    setIgnoringId(dirtyId);
    try {
      await api.ignoreDirty(dirtyId);
      message.success('已标记忽略');
      setSelectedDirtyIds((prev) => prev.filter((id) => id !== dirtyId));
      await loadForBatch(batchId, {
        page: dirtyPage,
        pageSize: dirtyPageSize,
        skipVerify: true,
        refreshSummary: true,
      });
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '标记忽略失败');
    } finally {
      setIgnoringId(null);
    }
  };

  const handleRetryAllDirty = async () => {
    if (!batchId) return;
    setRetryingAll(true);
    try {
      const s = await api.retryAllDirty(batchId);
      message.info(
        `批量重跑完成：成功 ${s.success.toLocaleString()} / 失败 ${s.failed.toLocaleString()} (共 ${s.total.toLocaleString()})`
      );
      setSelectedDirtyIds([]);
      await loadForBatch(batchId, {
        page: 1,
        pageSize: dirtyPageSize,
        skipVerify: true,
        refreshSummary: true,
      });
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '重跑全部未修复记录失败');
    } finally {
      setRetryingAll(false);
    }
  };

  const handleRetransformReplay = async (useSelection: boolean) => {
    if (!batchId) return;
    const isSel = useSelection && selectedDirtyIds.length > 0;
    if (isSel) setBatchDirtyOpLoading('retransform');
    else setRetransforming(true);
    try {
      const res = await api.retransformReplayDirty(
        batchId,
        isSel
          ? { dirtyIds: selectedDirtyIds }
          : {
              ...(targetTableFilter ? { targetTable: targetTableFilter } : {}),
              ...(errorTypeFilter ? { errorType: errorTypeFilter } : {}),
              limit: 2000,
            }
      );
      setSelectedDirtyIds([]);
      await loadForBatch(batchId, {
        page: 1,
        pageSize: dirtyPageSize,
        skipVerify: true,
        refreshSummary: true,
      });
      if (res.failed === 0) {
        message.success(
          `按最新规则重算重放成功：尝试 ${res.attempted.toLocaleString()} 条，全部写入 ${res.succeeded.toLocaleString()} 条`
        );
      } else {
        const firstErr = res.errors?.[0] ? `（示例错误：${res.errors[0]}）` : '';
        message.warning(
          `重算重放完成：尝试 ${res.attempted.toLocaleString()} 条，成功 ${res.succeeded.toLocaleString()} 条，仍失败 ${res.failed.toLocaleString()} 条${firstErr}`
        );
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '按最新规则重算重放失败');
    } finally {
      setRetransforming(false);
      setBatchDirtyOpLoading(null);
    }
  };

  const openPatchModal = () => {
    patchForm.resetFields();
    patchForm.setFieldsValue({
      operation: errorTypeFilter === 'LEN_OVERFLOW' ? 'TRUNCATE' : 'TRIM',
      limit: 2000,
    });
    setPatchModalOpen(true);
  };

  const handleSubmitBatchPatch = async () => {
    if (!batchId) return;
    const vals = await patchForm.validateFields();
    setPatchSubmitting(true);
    try {
      const body: BatchPatchReplayRequest = {
        ...(selectedDirtyIds.length > 0
          ? { dirtyIds: selectedDirtyIds }
          : {
              ...(targetTableFilter ? { targetTable: targetTableFilter } : {}),
              ...(errorTypeFilter ? { errorType: errorTypeFilter } : {}),
              limit: vals.limit || 2000,
            }),
        targetColumn: vals.targetColumn.trim(),
        operation: vals.operation,
        ...(vals.operation === 'SET_VALUE' ? { value: vals.value ?? '' } : {}),
        ...(vals.operation === 'TRUNCATE' ? { maxLength: vals.maxLength } : {}),
      };
      const res = await api.batchPatchReplayDirty(batchId, body);
      setPatchModalOpen(false);
      setSelectedDirtyIds([]);
      await loadForBatch(batchId, {
        page: 1,
        pageSize: dirtyPageSize,
        skipVerify: true,
        refreshSummary: true,
      });
      if (res.failed === 0) {
        message.success(
          `批量列补丁重放成功：尝试 ${res.attempted.toLocaleString()} 条，成功写入 ${res.succeeded.toLocaleString()} 条`
        );
      } else {
        const firstErr = res.errors?.[0] ? `（示例错误：${res.errors[0]}）` : '';
        message.warning(
          `批量列补丁重放完成：成功 ${res.succeeded.toLocaleString()} 条，失败 ${res.failed.toLocaleString()} 条${firstErr}`
        );
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量列补丁重放失败');
    } finally {
      setPatchSubmitting(false);
    }
  };

  const handleBatchIgnoreSelected = async () => {
    if (!batchId || selectedDirtyIds.length === 0) return;
    setBatchDirtyOpLoading('ignore');
    try {
      const res = await api.batchIgnoreDirty(batchId, selectedDirtyIds);
      setSelectedDirtyIds([]);
      await loadForBatch(batchId, {
        page: dirtyPage,
        pageSize: dirtyPageSize,
        skipVerify: true,
        refreshSummary: true,
      });
      message.success(`已批量忽略 ${res.ignoredCount} 条失败记录`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量忽略失败记录失败');
    } finally {
      setBatchDirtyOpLoading(null);
    }
  };

  const handleBatchRetrySelected = async () => {
    if (!batchId || selectedDirtyIds.length === 0) return;
    const byId = new Map(dirtyRecords.map((r) => [r.id, r]));
    const targetIds = selectedDirtyIds.filter((id) => byId.get(id)?.fixStatus === 'UNFIXED');
    if (targetIds.length === 0) {
      message.info('当前页勾选的待修复记录为空');
      return;
    }
    setBatchDirtyOpLoading('retry');
    try {
      const res = await api.batchRetryDirty(batchId, targetIds);
      setSelectedDirtyIds([]);
      await loadForBatch(batchId, {
        page: dirtyPage,
        pageSize: dirtyPageSize,
        skipVerify: true,
        refreshSummary: true,
      });
      if (res.failed === 0) {
        message.success(`已批量重试并成功写入 ${res.success} 条记录`);
      } else {
        message.warning(`批量重试完成：成功 ${res.success} 条，失败 ${res.failed} 条`);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量重试失败记录失败');
    } finally {
      setBatchDirtyOpLoading(null);
    }
  };

  const handleRunVerify = async (targetTables?: string[]) => {
    if (!batchId) return;
    setVerifying(true);
    try {
      const hasSubset = Array.isArray(targetTables) && targetTables.length > 0;
      const [verifyRes, bucketRes] = await Promise.allSettled([
        api.runVerify(batchId, hasSubset ? targetTables : undefined),
        hasSubset && targetTables.length === 1
          ? bucketVerifyApi.runBucketVerify(batchId, { targetTable: targetTables[0], bucketCount: 16 })
          : bucketVerifyApi.runBucketVerify(batchId, { bucketCount: 16 }),
      ]);

      let reps: MigVerifyReport[] | null = null;
      if (verifyRes.status === 'fulfilled') {
        reps = verifyRes.value;
        setVerifyReports(reps);
        setSelectedVerifyRowIds([]);
        setKnownTables((prev) =>
          Array.from(new Set([...prev, ...reps!.map((v) => v.targetTable).filter(Boolean)]))
        );
      } else {
        message.error(verifyRes.reason instanceof Error ? verifyRes.reason.message : '执行数据核验失败');
      }

      let nextBucket: BucketVerifyBatchResult | null = null;
      if (bucketRes.status === 'fulfilled') {
        nextBucket = bucketRes.value;
        setBucketVerifyResult((prev) => mergeBucketVerifyResult(prev, bucketRes.value, hasSubset));
      } else {
        const bucketErrMsg =
          bucketRes.reason instanceof Error
            ? bucketRes.reason.message
            : typeof bucketRes.reason === 'string'
              ? bucketRes.reason
              : '分桶指纹核对执行失败';
        message.warning(`分桶指纹核对失败（常规核验结果已保留）：${bucketErrMsg}`);
      }

      if (reps) {
        const passedCount = reps.filter((r) => r.passed === 1).length;
        const bucketHint =
          nextBucket && nextBucket.verifiedTableCount > 0
            ? nextBucket.mismatchBucketCount > 0
              ? `，分桶指纹检出 ${nextBucket.mismatchBucketCount} 个差异桶（可二分定位修复）`
              : `，分桶指纹 ${nextBucket.verifiedTableCount} 表全部一致（${nextBucket.elapsedMs}ms）`
            : '';
        message.success(
          hasSubset
            ? `局部复核完成（${targetTables.length} 张表）：${passedCount}/${reps.length} 项通过${bucketHint}`
            : `深度核验完成：${passedCount}/${reps.length} 项通过${bucketHint}`
        );
      }
    } finally {
      setVerifying(false);
    }
  };

  const handleCopySourceJson = async (raw: string) => {
    const pretty = formatPrettyJson(raw);
    try {
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(pretty);
      } else {
        const ta = document.createElement('textarea');
        ta.value = pretty;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        document.body.removeChild(ta);
      }
      setCopiedSourceJson(true);
      message.success('已复制原始源行 JSON');
      window.setTimeout(() => setCopiedSourceJson(false), 1800);
    } catch {
      message.error('复制失败，请手动选中复制');
    }
  };

  const triggerDownloadUrl = (url: string) => {
    window.open(url, '_blank', 'noopener,noreferrer');
  };

  const allPassed = verifyReports.length > 0 && verifyReports.every((r) => r.passed === 1);
  const failedVerifyCount = useMemo(
    () => verifyReports.filter((r) => r.passed !== 1).length,
    [verifyReports]
  );

  const failedVerifyTables = useMemo(
    () => Array.from(new Set(verifyReports.filter((r) => r.passed !== 1).map((r) => r.targetTable).filter(Boolean))),
    [verifyReports]
  );

  const selectedVerifyTables = useMemo(() => {
    if (selectedVerifyRowIds.length === 0) return [] as string[];
    const idSet = new Set(selectedVerifyRowIds);
    return Array.from(
      new Set(
        verifyReports
          .filter((r) => idSet.has(r.id))
          .map((r) => r.targetTable)
          .filter(Boolean)
      )
    );
  }, [verifyReports, selectedVerifyRowIds]);

  const suggestedPatchColumns = useMemo(() => {
    const colSet = new Set<string>();
    dirtyRecords.slice(0, 15).forEach((rec) => {
      const raw = rec.transformedRowJson || rec.sourceRowJson;
      if (!raw) return;
      try {
        const parsed = JSON.parse(raw) as Record<string, unknown>;
        Object.keys(parsed).forEach((k) => colSet.add(k));
      } catch {
        // ignore invalid json
      }
    });
    return Array.from(colSet)
      .sort()
      .map((c) => ({ value: c, label: c }));
  }, [dirtyRecords]);

  const filteredVerifyReports = useMemo(() => {
    const kw = verifyTableKeyword.trim().toLowerCase();
    return verifyReports.filter((r) => {
      if (onlyFailedVerify && r.passed === 1) return false;
      if (
        verifyLevelFilter !== 'ALL' &&
        verifyLevelFilter !== 'BUCKET' &&
        getVerifyLevelGroup(r.verifyType) !== verifyLevelFilter
      ) {
        return false;
      }
      if (kw) {
        const hay = `${r.targetTable} ${r.columnName || ''}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [verifyReports, onlyFailedVerify, verifyLevelFilter, verifyTableKeyword]);

  const targetTableOptions = useMemo(() => {
    const set = new Set<string>(knownTables);
    if (targetTableFilter) set.add(targetTableFilter);
    const trimmed = targetTableSearch.trim();
    if (trimmed) set.add(trimmed);
    return Array.from(set)
      .sort()
      .map((t) => ({ value: t, label: t }));
  }, [knownTables, targetTableFilter, targetTableSearch]);

  const errorTypeOptions = useMemo(() => {
    const set = new Set<string>([...COMMON_ERROR_TYPES, ...knownErrorTypes]);
    if (errorTypeFilter) set.add(errorTypeFilter);
    const trimmed = errorTypeSearch.trim().toUpperCase();
    if (trimmed) set.add(trimmed);
    return Array.from(set)
      .sort()
      .map((t) => ({ value: t, label: t }));
  }, [knownErrorTypes, errorTypeFilter, errorTypeSearch]);

  const offendingColSet = useMemo(() => {
    const set = new Set<string>();
    const rawMsg = fixingRecord?.errorMsg || '';
    if (!rawMsg) return set;
    const parsed = parseDirtyErrorMsg(rawMsg);
    if (parsed.targetCol) {
      const exactUpper = parsed.targetCol.toUpperCase();
      for (const col of Object.keys(editFields)) {
        if (col.toUpperCase() === exactUpper) {
          set.add(col);
        }
      }
      if (set.size > 0) {
        return set;
      }
    }
    const msg = rawMsg.toUpperCase();
    for (const col of Object.keys(editFields)) {
      const upper = col.toUpperCase();
      if (upper.length >= 2 && msg.includes(upper)) {
        set.add(col);
      }
    }
    return set;
  }, [fixingRecord?.errorMsg, editFields]);

  const buildEditorJumpUrl = useCallback(
    (jobId: string, targetTable?: string, targetCol?: string) => {
      const params = new URLSearchParams();
      if (targetTable) params.set('targetTable', targetTable);
      if (targetCol) params.set('targetCol', targetCol);
      const qs = params.toString();
      return `/projects/${project.id}/jobs/${jobId}/editor${qs ? `?${qs}` : ''}`;
    },
    [project.id]
  );

  const filteredModalEntries = useMemo(() => {
    const entries = Object.entries(editFields);
    const kw = fieldSearch.trim().toLowerCase();
    const filtered = kw
      ? entries.filter(([col, val]) => col.toLowerCase().includes(kw) || val.toLowerCase().includes(kw))
      : entries;
    return [...filtered].sort(([a], [b]) => {
      const aHit = offendingColSet.has(a) ? 0 : 1;
      const bHit = offendingColSet.has(b) ? 0 : 1;
      return aHit - bHit;
    });
  }, [editFields, fieldSearch, offendingColSet]);

  const modifiedFields = useMemo(() => {
    const diffs: Array<{ col: string; oldVal: string; newVal: string }> = [];
    for (const [col, curStr] of Object.entries(editFields)) {
      const origRaw = originalRow[col];
      const origIsNull = origRaw === null || origRaw === undefined;
      const curIsNull = Boolean(nullFlags[col]);
      const origStr = origIsNull ? '<NULL>' : String(origRaw);
      const nextStr = curIsNull ? '<NULL>' : curStr;
      if (origIsNull !== curIsNull || (!origIsNull && origStr !== curStr)) {
        diffs.push({ col, oldVal: origStr, newVal: nextStr });
      }
    }
    return diffs;
  }, [editFields, nullFlags, originalRow]);

  const hasAnotherUnfixed = useMemo(() => {
    if (!fixingRecord) return false;
    if (dirtyRecords.some((r) => r.id !== fixingRecord.id && r.fixStatus === 'UNFIXED')) {
      return true;
    }
    return statusFilter === 'UNFIXED' && dirtyTotal > 1;
  }, [fixingRecord, dirtyRecords, dirtyTotal, statusFilter]);

  useEffect(() => {
    if (!fixingRecord) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key === 'Enter' && !retrying && !fixModalLoading) {
        e.preventDefault();
        void submitFixInternal(hasAnotherUnfixed);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [fixingRecord, retrying, fixModalLoading, hasAnotherUnfixed]);

  const activeBatchMeta = useMemo(
    () => batches.find((b) => b.id === batchId) || null,
    [batches, batchId]
  );

  const passedVerifyCount = useMemo(
    () => verifyReports.filter((r) => r.passed === 1).length,
    [verifyReports]
  );

  const csvExportUrl = useMemo(() => {
    if (!batchId) return '';
    const params = new URLSearchParams();
    if (statusFilter) params.set('fixStatus', statusFilter);
    if (targetTableFilter) params.set('targetTable', targetTableFilter);
    if (errorTypeFilter) params.set('errorType', errorTypeFilter);
    const qs = params.toString();
    return `/api/batches/${batchId}/dirty-records/export${qs ? `?${qs}` : ''}`;
  }, [batchId, statusFilter, targetTableFilter, errorTypeFilter]);

  const totalDirtyCount = Math.max(activeBatchMeta?.totalDirty ?? 0, unfilteredDirtyTotal ?? dirtyTotal);

  return (
    <div className={selectedDirtyIds.length > 0 && activeSection === 'dirty' ? 'ws-has-floating-bar' : undefined}>
      <div
        className="geist-card"
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          marginBottom: 12,
          padding: '10px 14px',
          flexWrap: 'wrap',
          gap: 10,
        }}
      >
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            gap: 8,
            flexWrap: 'wrap',
            flex: '1 1 380px',
            minWidth: 0,
          }}
        >
          <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 600, flexShrink: 0 }}>核验执行记录</span>
          <Select
            showSearch
            optionFilterProp="label"
            className="mono"
            style={{ minWidth: 320, maxWidth: 480, flex: '1 1 340px' }}
            value={batchId}
            onChange={handleBatchChange}
            placeholder="搜索并选择已执行的迁移记录"
            options={batches.map((b) => {
              const statusText = BATCH_STATUS_LABEL[b.status] || b.status;
              return {
                value: b.id,
                label: `${b.batchNo} [${b.triggerType === 'SELECTED' ? `自选·${b.totalJobs}任务` : '全量'}] (${statusText} · 写${b.totalWrite.toLocaleString()}/脏${b.totalDirty.toLocaleString()})`,
              };
            })}
          />
          <Button
            loading={loading}
            icon={<RefreshCw size={13} strokeWidth={1.8} />}
            onClick={() => batchId && loadForBatch(batchId, { page: dirtyPage, pageSize: dirtyPageSize })}
          >
            刷新
          </Button>
        </div>

        <Space size={8} wrap>
          <Tooltip
            title={
              !batchId
                ? '请先选择一条执行记录'
                : verifyReports.length === 0
                  ? '当前执行记录尚未生成深度核验报告，请先执行「一键深度核验」'
                  : '导出结构化 CSV 对账结果，便于 Excel 复核与归档'
            }
          >
            <span>
              <Button
                icon={<FileSpreadsheet size={14} strokeWidth={1.8} />}
                disabled={!batchId || verifyReports.length === 0}
                onClick={() =>
                  batchId && triggerDownloadUrl(api.getVerifyCsvExportUrl(batchId))
                }
              >
                导出核验 CSV
              </Button>
            </span>
          </Tooltip>
          <Tooltip
            title={
              !batchId
                ? '请先选择一条执行记录'
                : verifyReports.length === 0
                  ? '当前执行记录尚未生成深度核验报告，请先执行「一键深度核验」'
                  : '导出可打印的 HTML 深度核验验收报告'
            }
          >
            <span>
              <Button
                icon={<FileText size={14} strokeWidth={1.8} />}
                disabled={!batchId || verifyReports.length === 0}
                onClick={() =>
                  batchId && triggerDownloadUrl(`/api/batches/${batchId}/verify-report/export`)
                }
              >
                导出 HTML 验收报告
              </Button>
            </span>
          </Tooltip>
          {(selectedVerifyTables.length > 0 || failedVerifyTables.length > 0) && (
            <Button
              loading={verifying}
              disabled={!batchId}
              icon={<RefreshCw size={13} strokeWidth={1.8} />}
              onClick={() =>
                void handleRunVerify(
                  selectedVerifyTables.length > 0 ? selectedVerifyTables : failedVerifyTables
                )
              }
            >
              {selectedVerifyTables.length > 0 ? (
                <>
                  仅复核选定表 <span className="mono">({selectedVerifyTables.length})</span>
                </>
              ) : (
                <>
                  仅复核异常表 <span className="mono">({failedVerifyTables.length})</span>
                </>
              )}
            </Button>
          )}
          <Tooltip
            title={
              activeFullVerify && isFullVerifyActiveStatus(activeFullVerify.status)
                ? activeFullVerify.status === 'PAUSED_FOR_MIGRATION'
                  ? `全平台精校任务正礼让迁移自动暂停（发起人：${activeFullVerify.operatorName || activeFullVerify.clientIp || '未知'} · 批次 ${activeFullVerify.batchNo || activeFullVerify.batchId}）`
                  : `全平台精校任务运行中（发起人：${activeFullVerify.operatorName || activeFullVerify.clientIp || '未知'} · 批次 ${activeFullVerify.batchNo || activeFullVerify.batchId}）`
                : '发起 4000 万级异步流式逐行全字段精校（支持整批次或勾选指定表，默认迁移优先自动暂停让路）'
            }
          >
            <Button
              disabled={!batchId}
              icon={<FileCheck2 size={14} strokeWidth={1.8} />}
              onClick={() => {
                userSelectedSectionRef.current = true;
                setActiveSection('fullVerify');
                setFullVerifyStartOpen(true);
              }}
            >
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                <span>全量逐行精校</span>
                {activeFullVerify && isFullVerifyActiveStatus(activeFullVerify.status) && (
                  <StatusPill
                    tone={activeFullVerify.status === 'PAUSED_FOR_MIGRATION' ? 'amber' : 'blue'}
                    dot
                    pulse
                    style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)', lineHeight: '18px' }}
                  >
                    {activeFullVerify.status === 'PAUSED_FOR_MIGRATION' ? '礼让暂停' : '运行中'}
                  </StatusPill>
                )}
              </span>
            </Button>
          </Tooltip>
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
            <Button
              type="primary"
              icon={<ShieldCheck size={14} strokeWidth={1.8} />}
              loading={verifying}
              disabled={!batchId}
              onClick={() => {
                userSelectedSectionRef.current = true;
                setActiveSection('verify');
                void handleRunVerify();
              }}
            >
              一键深度核验
            </Button>
            <Tooltip
              placement="bottomRight"
              title={
                <div style={{ fontSize: 'var(--fs-xs)', lineHeight: 1.65 }}>
                  <div style={{ fontWeight: 600, marginBottom: 4 }}>一键深度核验包含以下 4 项全面体检：</div>
                  <div>• <b>行数核对</b>：比对源表与目标表总迁入行数（自动扣除已重放修复的脏数据）</div>
                  <div>• <b>数值汇总</b>：比对金额/数量等数值列的合计值（SUM）、极值与空值数</div>
                  <div>• <b>抽样比对</b>：抽取主键记录逐行逐字段比对转换结果精度</div>
                  <div>• <b>分桶指纹</b>：按主键切分分桶在库内并行算指纹，发现差异桶可一键二分定位具体差异行并精准修复</div>
                </div>
              }
            >
              <span
                role="img"
                aria-label="查看深度核验具体项目"
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  width: 24,
                  height: 24,
                  borderRadius: '50%',
                  color: 'var(--text-muted)',
                  cursor: 'help',
                }}
              >
                <HelpCircle size={15} strokeWidth={1.9} />
              </span>
            </Tooltip>
          </span>
        </Space>
      </div>

      {!batchId ? (
        <Card>
          <Empty description="请先在「配置表映射 & 执行顺序」中启动一次迁移" />
        </Card>
      ) : (
        <Space direction="vertical" style={{ width: '100%' }} size={12}>
          <div className="geist-kpi-grid is-compact" style={{ marginBottom: 0 }}>
            <KpiCard
              label="深度核验通过项"
              value={verifyReports.length > 0 ? `${passedVerifyCount}/${verifyReports.length}` : '未核验'}
              sub={
                verifyReports.length > 0
                  ? allPassed && !(bucketVerifyResult && bucketVerifyResult.mismatchBucketCount > 0)
                    ? bucketVerifyResult
                      ? '行数、汇总、抽样与分桶指纹均一致'
                      : '行数、汇总与抽样均一致（未执行分桶指纹）'
                    : `${failedVerifyCount} 项常规差异${
                        bucketVerifyResult && bucketVerifyResult.mismatchBucketCount > 0
                          ? ` · ${bucketVerifyResult.mismatchBucketCount} 个差异桶`
                          : ''
                      }`
                  : '点击右上角执行深度核验'
              }
              dotTone={
                verifyReports.length === 0
                  ? 'neutral'
                  : allPassed && !(bucketVerifyResult && bucketVerifyResult.mismatchBucketCount > 0)
                    ? 'green'
                    : 'amber'
              }
              valueTone={
                verifyReports.length === 0
                  ? 'default'
                  : allPassed && !(bucketVerifyResult && bucketVerifyResult.mismatchBucketCount > 0)
                    ? 'green'
                    : 'amber'
              }
            />
            <KpiCard
              label="核验差异项"
              value={failedVerifyCount.toLocaleString()}
              sub={
                bucketVerifyResult && bucketVerifyResult.verifiedTableCount > 0
                  ? `分桶指纹：${bucketVerifyResult.passedTableCount}/${bucketVerifyResult.verifiedTableCount} 表一致（${bucketVerifyResult.mismatchBucketCount} 差异桶）`
                  : '含行数偏差、数值汇总差异及抽样字段不一致'
              }
              dotTone={
                failedVerifyCount > 0 || (bucketVerifyResult?.mismatchBucketCount ?? 0) > 0 ? 'red' : 'green'
              }
              valueTone={
                failedVerifyCount > 0 || (bucketVerifyResult?.mismatchBucketCount ?? 0) > 0 ? 'red' : 'green'
              }
            />
            <KpiCard
              label="本次执行失败记录总数"
              value={totalDirtyCount.toLocaleString()}
              sub={`当前筛选命中 ${dirtyTotal.toLocaleString()} 条`}
              dotTone={totalDirtyCount > 0 ? 'red' : 'green'}
              valueTone={totalDirtyCount > 0 ? 'red' : 'green'}
            />
            <KpiCard
              label="本次执行成功写入行数"
              value={(activeBatchMeta?.totalWrite ?? 0).toLocaleString()}
              sub={`执行状态：${BATCH_STATUS_LABEL[activeBatchMeta?.status || ''] || activeBatchMeta?.status || '-'}`}
              dotTone="blue"
            />
          </div>

          <div className="ws-verify-segment-bar">
            <Segmented
              value={activeSection}
              onChange={(val) => {
                userSelectedSectionRef.current = true;
                setActiveSection(val as 'dirty' | 'verify' | 'fullVerify');
              }}
              options={[
                {
                  value: 'dirty',
                  label: (
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                      <span>失败记录修复</span>
                      <span
                        className="mono"
                        style={{
                          fontSize: 'var(--fs-xs)',
                          fontWeight: 600,
                          color: totalDirtyCount > 0 ? 'var(--status-red-text)' : 'var(--text-subtle)',
                        }}
                      >
                        ({totalDirtyCount.toLocaleString()})
                      </span>
                    </span>
                  ),
                },
                {
                  value: 'verify',
                  label: (
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                      <span>深度核验与分桶指纹</span>
                      {verifyReports.length > 0 && (
                        <span
                          className="mono"
                          style={{
                            fontSize: 'var(--fs-xs)',
                            fontWeight: 600,
                            color: failedVerifyCount > 0 ? 'var(--status-amber-text)' : 'var(--status-green-text)',
                          }}
                        >
                          ({passedVerifyCount}/{verifyReports.length})
                        </span>
                      )}
                    </span>
                  ),
                },
                {
                  value: 'fullVerify',
                  label: (
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                      <span>全量逐行精校</span>
                      {activeFullVerify && isFullVerifyActiveStatus(activeFullVerify.status) && (
                        <StatusPill
                          tone={activeFullVerify.status === 'PAUSED_FOR_MIGRATION' ? 'amber' : 'blue'}
                          dot
                          pulse
                          style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)', lineHeight: '16px' }}
                        >
                          {activeFullVerify.status === 'PAUSED_FOR_MIGRATION' ? '礼让中' : '运行中'}
                        </StatusPill>
                      )}
                    </span>
                  ),
                },
              ]}
            />
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              {activeSection === 'dirty'
                ? '在线修改单条字段并重试，或批量下发列补丁 / 按最新规则重算重放'
                : activeSection === 'verify'
                  ? 'L1 行数 · L2 数值汇总 · L3 主键抽样 · 分桶指纹二分定位差异行'
                  : '4000 万级异步流式逐行全字段精校，支持迁移优先自动暂停礼让'}
            </span>
          </div>

          {activeSection === 'verify' && (
          <Card
            size="small"
            title="深度数据核验报告与分桶指纹"
            extra={
              (verifyReports.length > 0 || bucketVerifyResult) && (
                <Space size={6} wrap>
                  {bucketVerifyResult && bucketVerifyResult.verifiedTableCount > 0 && (() => {
                    const errorTableCount = bucketVerifyResult.tables.filter((t) => t.status === 'ERROR').length;
                    const hasIssue = bucketVerifyResult.mismatchBucketCount > 0 || errorTableCount > 0;
                    return (
                      <StatusPill
                        tone={hasIssue ? 'red' : 'green'}
                        dot
                        mono
                      >
                        {errorTableCount > 0
                          ? `分桶 ${errorTableCount} 表执行失败`
                          : bucketVerifyResult.mismatchBucketCount > 0
                            ? `分桶 ${bucketVerifyResult.mismatchBucketCount} 桶差异`
                            : `分桶 ${bucketVerifyResult.passedTableCount} 表一致`}
                      </StatusPill>
                    );
                  })()}
                  {verifyReports.length > 0 && (
                    <StatusPill tone={allPassed ? 'green' : 'red'} dot>
                      {allPassed
                        ? `全部 ${verifyReports.length.toLocaleString()} 项核验通过`
                        : `${failedVerifyCount.toLocaleString()} 项存在差异，请排查`}
                    </StatusPill>
                  )}
                </Space>
              )
            }
          >
            {verifyReports.length === 0 && !bucketVerifyResult ? (
              <Alert
                type="info"
                showIcon
                message="尚未执行深度核验，点击右上角「一键深度核验」将同步执行行数核对、数值汇总对账、抽样逐字段比对与全表分桶指纹校验，并支持二分定位差异行修复及导出 HTML 验收报告。"
              />
            ) : (
              <>
                {bucketVerifyResult && bucketVerifyResult.mismatchBucketCount > 0 && verifyLevelFilter !== 'BUCKET' && (
                  <Alert
                    type="warning"
                    showIcon
                    style={{ marginBottom: 10 }}
                    message={`分桶指纹校验发现 ${bucketVerifyResult.mismatchTableCount} 张表存在 ${bucketVerifyResult.mismatchBucketCount} 个差异分片桶（耗时 ${bucketVerifyResult.elapsedMs}ms），可快速二分定位具体差异行并一键补写修复。`}
                    action={
                      <Button
                        size="small"
                        type="primary"
                        icon={<GitBranch size={12} strokeWidth={1.9} />}
                        onClick={() => setVerifyLevelFilter('BUCKET')}
                      >
                        查看差异分桶
                      </Button>
                    }
                  />
                )}
                <div
                  style={{
                    display: 'flex',
                    flexWrap: 'wrap',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    marginBottom: 10,
                  }}
                >
                  <Space size={10} wrap>
                    <Segmented
                      size="small"
                      value={verifyLevelFilter}
                      onChange={(v) => setVerifyLevelFilter(v as 'ALL' | 'L1' | 'L2' | 'L3' | 'BUCKET')}
                      options={[
                        { value: 'ALL', label: `全部项目 (${verifyReports.length})` },
                        { value: 'L1', label: '行数核对' },
                        { value: 'L2', label: '数值汇总' },
                        { value: 'L3', label: '抽样比对' },
                        {
                          value: 'BUCKET',
                          label: bucketVerifyResult
                            ? `分桶指纹 (${bucketVerifyResult.mismatchBucketCount > 0 ? `${bucketVerifyResult.mismatchBucketCount} 差异` : `${bucketVerifyResult.verifiedTableCount} 表`})`
                            : '分桶指纹',
                        },
                      ]}
                    />
                    {verifyLevelFilter !== 'BUCKET' && (
                      <Input
                        size="small"
                        allowClear
                        style={{ width: 200 }}
                        prefix={<Search size={12} color="var(--text-subtle)" />}
                        placeholder="搜索目标表 / 核验列..."
                        value={verifyTableKeyword}
                        onChange={(e) => setVerifyTableKeyword(e.target.value)}
                      />
                    )}
                  </Space>
                  {verifyLevelFilter === 'BUCKET' ? (
                    <Button
                      size="small"
                      type="primary"
                      icon={<GitBranch size={13} strokeWidth={1.9} />}
                      disabled={!batchId}
                      onClick={() => {
                        setBucketDrawerTableKey(undefined);
                        setBucketVerifyOpen(true);
                      }}
                    >
                      打开二分定位 & 一键修复工作台
                    </Button>
                  ) : (
                    <label
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 6,
                        fontSize: 'var(--fs-xs)',
                        color: failedVerifyCount > 0 ? 'var(--status-red-text)' : 'var(--text-muted)',
                        cursor: 'pointer',
                      }}
                    >
                      <Switch
                        size="small"
                        checked={onlyFailedVerify}
                        onChange={setOnlyFailedVerify}
                      />
                      <span>仅看未通过 (不一致)</span>
                    </label>
                  )}
                </div>

                {verifyLevelFilter === 'BUCKET' ? (
                  !bucketVerifyResult ? (
                    <Alert
                      type="info"
                      showIcon
                      message="点击右上角「一键深度核验」将自动执行分桶指纹核对；也可以直接点击右侧按钮进入分桶二分工作台按自定义桶数（8/16/32/64 桶）扫描。"
                    />
                  ) : bucketVerifyResult.tables.length === 0 ? (
                    <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="当前批次暂无可分桶核对的表" />
                  ) : (
                    <Space direction="vertical" style={{ width: '100%' }} size={10}>
                      {bucketVerifyResult.tables.map((tbl: TableBucketVerifyResult) => {
                        const tblKey = `${tbl.jobCode}::${tbl.targetTable}`;
                        const isSkipped = tbl.status === 'SKIPPED';
                        const isError = tbl.status === 'ERROR';
                        const isMismatch = tbl.status === 'MISMATCH';
                        const isAlert = isMismatch || isError;
                        return (
                          <div
                            key={tblKey}
                            style={{
                              border: `1px solid ${isAlert ? 'var(--status-red-border)' : 'var(--border-default)'}`,
                              borderRadius: 8,
                              padding: '10px 12px',
                              background: isAlert ? 'var(--status-red-soft)' : 'var(--bg-surface)',
                            }}
                          >
                            <div
                              style={{
                                display: 'flex',
                                alignItems: 'center',
                                justifyContent: 'space-between',
                                flexWrap: 'wrap',
                                gap: 8,
                                marginBottom: isSkipped ? 0 : 8,
                              }}
                            >
                              <Space size={8} wrap>
                                <span className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>
                                  {tbl.targetTable}
                                </span>
                                {tbl.pkColumn && (
                                  <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                                    PK: {tbl.pkColumn}
                                  </span>
                                )}
                                <StatusPill
                                  tone={isSkipped ? 'neutral' : isAlert ? 'red' : 'green'}
                                  dot
                                  mono
                                >
                                  {isSkipped
                                    ? '已跳过'
                                    : isError
                                      ? '核验失败'
                                      : isMismatch
                                        ? `${tbl.mismatchBucketCount}/${tbl.buckets.length} 桶有差异`
                                        : `${tbl.buckets.length} 桶全部一致`}
                                </StatusPill>
                                {!isSkipped && !isError && (
                                  <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                    源 {tbl.sourceTotalRows.toLocaleString()} / 目 {tbl.targetTotalRows.toLocaleString()} · {tbl.elapsedMs}ms
                                  </span>
                                )}
                              </Space>
                              {isSkipped ? (
                                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                  {tbl.skipReason || '暂不支持分桶'}
                                </span>
                              ) : isError ? (
                                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)' }}>
                                  {tbl.errorMessage || '分桶指纹执行失败'}
                                </span>
                              ) : (
                                <Button
                                  size="small"
                                  type={isMismatch ? 'primary' : 'default'}
                                  danger={isMismatch}
                                  icon={<GitBranch size={12} strokeWidth={1.9} />}
                                  onClick={() => {
                                    setBucketDrawerTableKey(tblKey);
                                    setBucketVerifyOpen(true);
                                  }}
                                >
                                  {isMismatch ? '二分定位差异行 / 修复' : '查看分桶详情'}
                                </Button>
                              )}
                            </div>
                            {!isSkipped && tbl.buckets.length > 0 && (
                              <div className="shard-matrix">
                                {tbl.buckets.map((b) => {
                                  const isEmpty = b.status === 'EMPTY';
                                  const isMatch = b.status === 'MATCH';
                                  const cellTone = isEmpty
                                    ? 'shard-PENDING'
                                    : isMatch
                                      ? 'shard-SUCCESS'
                                      : 'shard-FAILED';
                                  return (
                                    <Tooltip
                                      key={b.bucketIndex}
                                      title={
                                        <div className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                                          <div>分桶 #{b.bucketIndex + 1}（{isEmpty ? '空桶' : isMatch ? '指纹一致' : '存在差异'}）</div>
                                          <div>区间：{b.rangeLabel || `${b.minPk} ~ ${b.maxPk}`}</div>
                                          <div>行数：源 {b.sourceCount.toLocaleString()} / 目 {b.targetCount.toLocaleString()}</div>
                                          {!isMatch && !isEmpty && b.mismatchSummary && <div>差异：{b.mismatchSummary}</div>}
                                        </div>
                                      }
                                    >
                                      <button
                                        type="button"
                                        className={`shard-cell ${cellTone} mono`}
                                        onClick={() => {
                                          setBucketDrawerTableKey(tblKey);
                                          setBucketVerifyOpen(true);
                                        }}
                                      >
                                        #{b.bucketIndex + 1}
                                      </button>
                                    </Tooltip>
                                  );
                                })}
                              </div>
                            )}
                          </div>
                        );
                      })}
                    </Space>
                  )
                ) : (
                <Table
                  size="small"
                  rowKey="id"
                  rowSelection={{
                    selectedRowKeys: selectedVerifyRowIds,
                    onChange: (keys) => setSelectedVerifyRowIds(keys.map(String)),
                  }}
                  pagination={{
                    pageSize: 20,
                    showSizeChanger: true,
                    pageSizeOptions: [20, 50, 100],
                    showTotal: (t) => `共 ${t.toLocaleString()} 项`,
                  }}
                  scroll={{ x: 'max-content' }}
                  dataSource={filteredVerifyReports}
                  onRow={(r) => ({
                    style:
                      r.passed !== 1 ? { backgroundColor: 'var(--status-red-soft)' } : undefined,
                  })}
                  locale={{
                    emptyText: (
                      <Empty
                        image={Empty.PRESENTED_IMAGE_SIMPLE}
                        description="当前筛选条件下无核验项"
                      />
                    ),
                  }}
                  expandable={{
                    rowExpandable: (r: MigVerifyReport) => !!r.detailJson,
                    expandedRowRender: (r: MigVerifyReport) => {
                      try {
                        const det = JSON.parse(r.detailJson || '{}') as {
                          sampledRows?: number;
                          matchedRows?: number;
                          missingInSource?: number;
                          fieldDiffCount?: number;
                          checkedColumns?: number;
                          diffs?: Array<{
                            pk: string;
                            column: string;
                            sourceVal: string;
                            targetVal: string;
                          }>;
                        };
                        const diffs = det.diffs || [];
                        const missingInSource = det.missingInSource ?? 0;
                        return (
                          <div style={{ padding: '4px 8px' }}>
                            <div
                              style={{
                                fontSize: 'var(--fs-xs)',
                                color: 'var(--text-secondary)',
                                marginBottom: 6,
                                display: 'flex',
                                flexWrap: 'wrap',
                                gap: 10,
                              }}
                            >
                              <span>
                                抽样 <b className="mono">{(det.sampledRows ?? 0).toLocaleString()}</b> 行 ×{' '}
                                <b className="mono">{(det.checkedColumns ?? 0).toLocaleString()}</b> 列
                              </span>
                              <span>
                                · 完全一致{' '}
                                <b className="mono" style={{ color: 'var(--status-green-text)' }}>
                                  {(det.matchedRows ?? 0).toLocaleString()}
                                </b>{' '}
                                行
                              </span>
                              <span>
                                · 源端缺失{' '}
                                <b
                                  className="mono"
                                  style={{
                                    color:
                                      missingInSource > 0
                                        ? 'var(--status-red-text)'
                                        : 'var(--text-primary)',
                                  }}
                                >
                                  {missingInSource.toLocaleString()}
                                </b>{' '}
                                行
                              </span>
                              <span>
                                · 字段差异{' '}
                                <b
                                  className="mono"
                                  style={{
                                    color:
                                      (det.fieldDiffCount ?? 0) > 0
                                        ? 'var(--status-red-text)'
                                        : 'var(--text-primary)',
                                  }}
                                >
                                  {(det.fieldDiffCount ?? 0).toLocaleString()}
                                </b>{' '}
                                处
                              </span>
                            </div>
                            {diffs.length === 0 && missingInSource === 0 ? (
                              <Alert
                                type="success"
                                showIcon
                                message="抽样数据逐行逐字段比对 100% 完全一致，无任何精度或字符偏差。"
                              />
                            ) : diffs.length === 0 && missingInSource > 0 ? (
                              <Alert
                                type="warning"
                                showIcon
                                message={`目标表中存在 ${missingInSource.toLocaleString()} 条抽样主键在源端未查到，请确认源端是否已删除或目标表未清空历史数据。`}
                              />
                            ) : (
                              <Table
                                size="small"
                                rowKey={(row, i) => `${row.pk}-${row.column}-${i}`}
                                scroll={{ x: 'max-content' }}
                                pagination={{
                                  pageSize: 10,
                                  size: 'small',
                                  hideOnSinglePage: true,
                                  showTotal: (t) => `共 ${t.toLocaleString()} 处差异`,
                                }}
                                dataSource={diffs}
                                columns={[
                                  {
                                    title: '主键值',
                                    dataIndex: 'pk',
                                    width: 140,
                                    render: (v: string) => <span className="mono">{v}</span>,
                                  },
                                  {
                                    title: '差异字段',
                                    dataIndex: 'column',
                                    width: 160,
                                    render: (v: string) => <span className="code-inline">{v}</span>,
                                  },
                                  {
                                    title: '源端值',
                                    dataIndex: 'sourceVal',
                                    render: (v: string) => <span className="mono">{v ?? 'NULL'}</span>,
                                  },
                                  {
                                    title: '目标端值',
                                    dataIndex: 'targetVal',
                                    render: (v: string) => (
                                      <span
                                        className="mono"
                                        style={{ color: 'var(--status-red-text)' }}
                                      >
                                        {v ?? 'NULL'}
                                      </span>
                                    ),
                                  },
                                ]}
                              />
                            )}
                          </div>
                        );
                      } catch {
                        return <pre className="mono">{r.detailJson}</pre>;
                      }
                    },
                  }}
                  columns={[
                    {
                      title: '目标表',
                      dataIndex: 'targetTable',
                      render: (v: string) => <span className="code-inline">{v}</span>,
                    },
                    {
                      title: '核验项目',
                      dataIndex: 'verifyType',
                      width: 120,
                      render: (v: string) => {
                        const map: Record<
                          string,
                          { label: string; tone: 'neutral' | 'blue' | 'violet' | 'green' }
                        > = {
                          COUNT: { label: '行数核对', tone: 'neutral' },
                          SUM: { label: '数值求和', tone: 'blue' },
                          MIN_MAX: { label: '极值/空值', tone: 'violet' },
                          SAMPLE: { label: '抽样比对', tone: 'green' },
                        };
                        const cfg = map[v] || { label: v, tone: 'neutral' as const };
                        return (
                          <StatusPill tone={cfg.tone}>
                            {cfg.label}
                          </StatusPill>
                        );
                      },
                    },
                    {
                      title: '核验列 / 范围',
                      dataIndex: 'columnName',
                      width: 150,
                      render: (v?: string) => <span className="mono">{v || '*'}</span>,
                    },
                    {
                      title: '源端基准值',
                      dataIndex: 'sourceVal',
                      width: 160,
                      ellipsis: true,
                      render: (v: string) => (
                        <Tooltip title={v} placement="topLeft">
                          <span className="mono">{v}</span>
                        </Tooltip>
                      ),
                    },
                    {
                      title: '目标端实测值',
                      dataIndex: 'targetVal',
                      width: 170,
                      ellipsis: true,
                      render: (v: string) => (
                        <Tooltip title={v} placement="topLeft">
                          <span className="mono" style={{ fontWeight: 650 }}>
                            {v}
                          </span>
                        </Tooltip>
                      ),
                    },
                    {
                      title: '差值',
                      dataIndex: 'diffVal',
                      width: 140,
                      ellipsis: true,
                      render: (v: string, r: MigVerifyReport) => {
                        const nonZero = isNonZeroDiffVal(v) || r.passed !== 1;
                        return (
                          <Tooltip title={v} placement="topLeft">
                            <span
                              className="mono"
                              style={{
                                fontWeight: nonZero ? 650 : 400,
                                color:
                                  r.passed !== 1
                                    ? 'var(--status-red-text)'
                                    : nonZero
                                      ? 'var(--status-amber-text)'
                                      : 'var(--text-secondary)',
                              }}
                            >
                              {v}
                            </span>
                          </Tooltip>
                        );
                      },
                    },
                    {
                      title: '核验时间',
                      dataIndex: 'verifiedAt',
                      width: 168,
                      render: (v?: string) => (
                        <span
                          className="mono"
                          style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}
                        >
                          {v || '-'}
                        </span>
                      ),
                    },
                    {
                      title: '核对结果',
                      dataIndex: 'passed',
                      width: 112,
                      fixed: 'right',
                      align: 'right',
                      render: (p: number) =>
                        p === 1 ? (
                          <StatusPill tone="green" dot>
                            通过
                          </StatusPill>
                        ) : (
                          <StatusPill tone="red" dot>
                            不一致
                          </StatusPill>
                        ),
                    },
                  ]}
                />
                )}
              </>
            )}
          </Card>
          )}

          <div style={{ display: activeSection === 'fullVerify' ? 'block' : 'none' }}>
            <FullRowVerifyPanel
              batchId={batchId}
              batchNo={activeBatchMeta?.batchNo}
              startModalOpen={fullVerifyStartOpen}
              onOpenStartModal={() => setFullVerifyStartOpen(true)}
              onCloseStartModal={() => setFullVerifyStartOpen(false)}
              onActiveSummaryChange={setActiveFullVerify}
              onOpenRowXRay={onOpenRowXRay}
            />
          </div>

          {activeSection === 'dirty' && (
          <Card
            size="small"
            styles={{ body: { padding: 0 } }}
            title={
              <Space size={8} wrap>
                <span>迁移失败记录处理（可在线修改并重试）</span>
                <StatusPill tone={dirtyTotal > 0 ? 'amber' : 'neutral'} mono>
                  {dirtyTotal.toLocaleString()} 条
                </StatusPill>
                {selectedDirtyIds.length > 0 && (
                  <StatusPill tone="blue" mono>
                    已选 {selectedDirtyIds.length} 条
                  </StatusPill>
                )}
              </Space>
            }
            extra={
              <Space size={6} wrap>
                <Popconfirm
                  title={
                    selectedDirtyIds.length > 0
                      ? `确认按最新映射规则重算并重放已选 ${selectedDirtyIds.length} 条记录？`
                      : '确认按最新映射规则重算并重放当前筛选范围的待修复记录？'
                  }
                  description="适用于已在映射编辑器或字典中修正规则后，基于原始源行快照 (sourceRowJson) 重新转换并入库（单次上限 2,000 条）。"
                  okText="开始重算重放"
                  cancelText="取消"
                  onConfirm={() => handleRetransformReplay(selectedDirtyIds.length > 0)}
                >
                  <Button
                    size="small"
                    type="primary"
                    loading={retransforming || batchDirtyOpLoading === 'retransform'}
                    disabled={(activeBatchMeta?.totalDirty ?? dirtyTotal) === 0 && dirtyTotal === 0}
                    icon={<Sparkles size={12} strokeWidth={1.8} />}
                  >
                    按最新规则重算重放
                  </Button>
                </Popconfirm>
                <Tooltip title="对同类批量脏数据（如 5,000+ 条字符超长、首尾空格、空值缺失）按列统一下发 TRUNCATE / TRIM / 赋值补丁并重放">
                  <Button
                    size="small"
                    disabled={(activeBatchMeta?.totalDirty ?? dirtyTotal) === 0 && dirtyTotal === 0}
                    icon={<Wrench size={12} strokeWidth={1.8} />}
                    onClick={openPatchModal}
                  >
                    批量列补丁重放
                  </Button>
                </Tooltip>
                <Popconfirm
                  title="确认重跑本次执行全部待修复记录？"
                  description="将重新尝试写入当前执行记录下所有「待修复」状态的失败记录（不受筛选框限制）。"
                  okText="确认重跑"
                  cancelText="取消"
                  onConfirm={handleRetryAllDirty}
                >
                  <Button
                    size="small"
                    loading={retryingAll}
                    disabled={(activeBatchMeta?.totalDirty ?? dirtyTotal) === 0 && dirtyTotal === 0}
                    icon={<RotateCw size={12} strokeWidth={1.8} />}
                  >
                    重跑全部未修复
                  </Button>
                </Popconfirm>
                <Tooltip
                  title={
                    dirtyTotal === 0
                      ? '当前筛选条件下无失败记录可导出'
                      : '导出当前筛选结果下的失败记录为 CSV 文件'
                  }
                >
                  <span>
                    <Button
                      size="small"
                      disabled={!batchId || dirtyTotal === 0}
                      icon={<Download size={12} strokeWidth={1.8} />}
                      onClick={() => csvExportUrl && triggerDownloadUrl(csvExportUrl)}
                    >
                      导出失败记录 CSV
                    </Button>
                  </span>
                </Tooltip>
              </Space>
            }
          >
            <div
              style={{
                padding: '10px 14px',
                borderBottom: '1px solid var(--border-default)',
                background: 'var(--bg-canvas)',
                display: 'flex',
                flexWrap: 'wrap',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 8,
              }}
            >
              <Space size={8} wrap>
                <Select
                  allowClear
                  showSearch
                  size="small"
                  style={{ width: 184 }}
                  placeholder="筛选目标表"
                  value={targetTableFilter}
                  onSearch={setTargetTableSearch}
                  onChange={(v) => {
                    setTargetTableFilter(v);
                    setTargetTableSearch('');
                    setDirtyPage(1);
                    setSelectedDirtyIds([]);
                    loadForBatch(batchId, {
                      targetTable: v,
                      page: 1,
                      pageSize: dirtyPageSize,
                      skipVerify: true,
                    });
                  }}
                  options={targetTableOptions}
                />
                <Select
                  allowClear
                  showSearch
                  size="small"
                  style={{ width: 164 }}
                  placeholder="筛选错误类型"
                  value={errorTypeFilter}
                  onSearch={setErrorTypeSearch}
                  onChange={(v) => {
                    setErrorTypeFilter(v);
                    setErrorTypeSearch('');
                    setDirtyPage(1);
                    setSelectedDirtyIds([]);
                    loadForBatch(batchId, {
                      errorType: v,
                      page: 1,
                      pageSize: dirtyPageSize,
                      skipVerify: true,
                    });
                  }}
                  options={errorTypeOptions}
                />
                <Select
                  allowClear
                  size="small"
                  style={{ width: 138 }}
                  placeholder="筛选修复状态"
                  value={statusFilter}
                  onChange={(v) => {
                    setStatusFilter(v);
                    setDirtyPage(1);
                    setSelectedDirtyIds([]);
                    loadForBatch(batchId, {
                      fixStatus: v,
                      page: 1,
                      pageSize: dirtyPageSize,
                      skipVerify: true,
                    });
                  }}
                  options={[
                    { value: 'UNFIXED', label: '待修复' },
                    { value: 'FIXED_RETRY_OK', label: '已修复重跑' },
                    { value: 'IGNORED', label: '已忽略' },
                  ]}
                />
                {(targetTableFilter || errorTypeFilter || statusFilter) && (
                  <Button
                    size="small"
                    type="link"
                    onClick={() => {
                      setTargetTableFilter(undefined);
                      setErrorTypeFilter(undefined);
                      setStatusFilter(undefined);
                      setDirtyPage(1);
                      setSelectedDirtyIds([]);
                      loadForBatch(batchId, {
                        targetTable: undefined,
                        errorType: undefined,
                        fixStatus: undefined,
                        page: 1,
                        pageSize: dirtyPageSize,
                        skipVerify: true,
                      });
                    }}
                  >
                    清空筛选
                  </Button>
                )}
              </Space>
              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                点击「修复」打开右侧闪电修复抽屉；勾选待修复项可在底部悬浮条批量操作
              </span>
            </div>
            {dirtySummary.length > 0 && (
              <div
                style={{
                  padding: '8px 14px',
                  borderBottom: '1px solid var(--border-default)',
                  background: 'var(--bg-surface)',
                  display: 'flex',
                  flexWrap: 'wrap',
                  alignItems: 'center',
                  gap: 6,
                }}
              >
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginRight: 2 }}>
                  高频报错聚类：
                </span>
                {(summaryExpanded ? dirtySummary : dirtySummary.slice(0, 10)).map((item) => {
                  const isActive =
                    targetTableFilter === item.targetTable && errorTypeFilter === item.errorType;
                  return (
                    <button
                      key={`${item.targetTable}::${item.errorType}`}
                      type="button"
                      onClick={() => {
                        const nextTable = isActive ? undefined : item.targetTable;
                        const nextErr = isActive ? undefined : item.errorType;
                        setTargetTableFilter(nextTable);
                        setErrorTypeFilter(nextErr);
                        setDirtyPage(1);
                        setSelectedDirtyIds([]);
                        void loadForBatch(batchId, {
                          targetTable: nextTable,
                          errorType: nextErr,
                          page: 1,
                          pageSize: dirtyPageSize,
                          skipVerify: true,
                        });
                      }}
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 5,
                        padding: '2px 8px',
                        borderRadius: 999,
                        cursor: 'pointer',
                        fontSize: 'var(--fs-xs)',
                        border: `1px solid ${
                          isActive
                            ? 'var(--accent-blue)'
                            : item.pendingCount > 0
                              ? 'var(--status-red-border)'
                              : 'var(--border-default)'
                        }`,
                        background: isActive
                          ? 'var(--accent-blue-soft)'
                          : item.pendingCount > 0
                            ? 'var(--status-red-soft)'
                            : 'var(--bg-subtle)',
                        color: isActive
                          ? 'var(--accent-blue-text)'
                          : item.pendingCount > 0
                            ? 'var(--status-red-text)'
                            : 'var(--text-secondary)',
                      }}
                      title={`点击${isActive ? '取消' : '筛选'}：表 ${item.targetTable} · ${item.errorType}（待修 ${item.pendingCount} / 已修 ${item.fixedCount} / 已忽略 ${item.ignoredCount}）`}
                    >
                      <span className="mono" style={{ fontWeight: 600 }}>
                        {item.targetTable}
                      </span>
                      <span style={{ opacity: 0.6 }}>·</span>
                      <span className="mono">{item.errorType}</span>
                      <span style={{ opacity: 0.6 }}>·</span>
                      <span className="mono" style={{ fontWeight: 700 }}>
                        {item.pendingCount > 0
                          ? `${item.pendingCount.toLocaleString()}/${item.totalCount.toLocaleString()}`
                          : item.totalCount.toLocaleString()}
                      </span>
                    </button>
                  );
                })}
                {dirtySummary.length > 10 && (
                  <Button
                    size="small"
                    type="link"
                    style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                    onClick={() => setSummaryExpanded((v) => !v)}
                  >
                    {summaryExpanded ? '收起' : `展开全部 (${dirtySummary.length})`}
                  </Button>
                )}
              </div>
            )}
            <Table
              size="small"
              rowKey="id"
              loading={loading}
              scroll={{ x: 1260 }}
              dataSource={dirtyRecords}
              rowSelection={{
                selectedRowKeys: selectedDirtyIds,
                onChange: (keys) => setSelectedDirtyIds(keys.map(String)),
                getCheckboxProps: (r: MigDirtyRecord) => ({
                  disabled: r.fixStatus !== 'UNFIXED',
                }),
              }}
              pagination={{
                current: dirtyPage,
                pageSize: dirtyPageSize,
                total: dirtyTotal,
                showSizeChanger: true,
                pageSizeOptions: [10, 20, 50],
                showTotal: (t) => `共 ${t.toLocaleString()} 条`,
                onChange: (p, ps) => {
                  setSelectedDirtyIds([]);
                  loadForBatch(batchId, { page: p, pageSize: ps, skipVerify: true });
                },
              }}
              columns={[
                {
                  title: '目标表',
                  dataIndex: 'targetTable',
                  width: 172,
                  ellipsis: true,
                  render: (v: string) => (
                    <Tooltip title={v} placement="topLeft">
                      <span className="code-inline">{v}</span>
                    </Tooltip>
                  ),
                },
                {
                  title: '源主键',
                  dataIndex: 'sourcePk',
                  width: 106,
                  ellipsis: true,
                  render: (v?: string) => {
                    const text = v?.trim();
                    return text ? (
                      <Tooltip title={text} placement="topLeft">
                        <span className="mono">{text}</span>
                      </Tooltip>
                    ) : (
                      <span className="mono" style={{ color: 'var(--text-muted)' }}>
                        无主键
                      </span>
                    );
                  },
                },
                {
                  title: '阶段',
                  dataIndex: 'stage',
                  width: 96,
                  render: (v: string) => (
                    <StatusPill tone="neutral" mono>
                      {v}
                    </StatusPill>
                  ),
                },
                {
                  title: '错误类型',
                  dataIndex: 'errorType',
                  width: 184,
                  render: (v: string, r: MigDirtyRecord) => {
                    const errUpper = (v || '').toUpperCase();
                    const canJump = JUMPABLE_MAPPING_ERROR_TYPES.has(errUpper);
                    const jobId = canJump ? resolveJobIdForDirty(r) : undefined;
                    const parsed = canJump ? parseDirtyErrorMsg(r.errorMsg) : undefined;
                    const jumpTip =
                      errUpper === 'LEN_OVERFLOW' || errUpper === 'LENGTH_EXCEED'
                        ? parsed?.targetCol
                          ? `直达映射编辑器定位到字段 ${parsed.targetCol}，调整超长截断策略或生成扩列 DDL`
                          : '直达该任务映射编辑器调整超长截断策略或生成扩列 DDL'
                        : parsed?.targetCol
                          ? `直达映射编辑器并高亮定位到报错字段 ${parsed.targetCol}`
                          : '直达该任务映射编辑器检查并修改字段映射规则';
                    return (
                      <Space size={4} wrap>
                        <StatusPill tone="red" mono>
                          {v}
                        </StatusPill>
                        {jobId && (
                          <Tooltip title={jumpTip}>
                            <Button
                              size="small"
                              type="link"
                              style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                              icon={<ExternalLink size={11} strokeWidth={2} />}
                              onClick={() =>
                                navigate(buildEditorJumpUrl(jobId, r.targetTable, parsed?.targetCol))
                              }
                            >
                              改映射
                            </Button>
                          </Tooltip>
                        )}
                      </Space>
                    );
                  },
                },
                {
                  title: '精确报错原因',
                  dataIndex: 'errorMsg',
                  width: 340,
                  render: (v: string) => {
                    const parsed = parseDirtyErrorMsg(v);
                    const locTone =
                      parsed.locationKind === 'field'
                        ? 'amber'
                        : parsed.locationKind
                          ? 'violet'
                          : 'neutral';
                    const tooltipContent = (
                      <div style={{ maxWidth: 460, display: 'flex', flexDirection: 'column', gap: 6 }}>
                        {parsed.locationLabel && (
                          <div style={{ fontWeight: 600 }} className="mono">
                            定位：{parsed.locationLabel}
                          </div>
                        )}
                        {parsed.body && (
                          <div style={{ wordBreak: 'break-word', lineHeight: 1.5 }}>{parsed.body}</div>
                        )}
                        {parsed.formula && (
                          <div
                            className="mono"
                            style={{
                              padding: '4px 8px',
                              borderRadius: 4,
                              background: 'var(--terminal-border)',
                              fontSize: 'var(--fs-xs)',
                              wordBreak: 'break-all',
                              whiteSpace: 'pre-wrap',
                            }}
                          >
                            公式：{parsed.formula}
                          </div>
                        )}
                        {parsed.extraNote && (
                          <div style={{ opacity: 0.85, fontSize: 'var(--fs-xs)' }}>{parsed.extraNote}</div>
                        )}
                      </div>
                    );
                    return (
                      <Tooltip title={tooltipContent} placement="topLeft" styles={{ root: { maxWidth: 500 } }}>
                        <div
                          style={{
                            display: 'flex',
                            flexDirection: 'column',
                            gap: 3,
                            minWidth: 0,
                            maxWidth: 320,
                            overflow: 'hidden',
                          }}
                        >
                          <div
                            style={{
                              display: 'flex',
                              alignItems: 'center',
                              gap: 6,
                              minWidth: 0,
                              overflow: 'hidden',
                            }}
                          >
                            {parsed.locationLabel && (
                              <StatusPill
                                tone={locTone}
                                mono
                                style={{
                                  maxWidth: 180,
                                  overflow: 'hidden',
                                  textOverflow: 'ellipsis',
                                  display: 'inline-block',
                                  flexShrink: 0,
                                  verticalAlign: 'middle',
                                }}
                              >
                                {parsed.locationLabel}
                              </StatusPill>
                            )}
                            {parsed.body && (
                              <span
                                style={{
                                  overflow: 'hidden',
                                  textOverflow: 'ellipsis',
                                  whiteSpace: 'nowrap',
                                  minWidth: 0,
                                  flex: 1,
                                }}
                              >
                                {parsed.body}
                              </span>
                            )}
                          </div>
                          {parsed.formula && (
                            <span
                              className="mono"
                              style={{
                                fontSize: 'var(--fs-xs)',
                                color: 'var(--text-muted)',
                                overflow: 'hidden',
                                textOverflow: 'ellipsis',
                                whiteSpace: 'nowrap',
                              }}
                            >
                              公式: {parsed.formula}
                            </span>
                          )}
                        </div>
                      </Tooltip>
                    );
                  },
                },
                {
                  title: '修复状态',
                  dataIndex: 'fixStatus',
                  width: 120,
                  render: (st: string) =>
                    st === 'FIXED_RETRY_OK' ? (
                      <StatusPill tone="green" dot>
                        已修复重跑
                      </StatusPill>
                    ) : st === 'IGNORED' ? (
                      <StatusPill tone="neutral" dot>
                        已忽略
                      </StatusPill>
                    ) : (
                      <StatusPill tone="amber" dot>
                        待修复
                      </StatusPill>
                    ),
                },
                {
                  title: '操作',
                  width: 174,
                  fixed: 'right',
                  align: 'right',
                  render: (_: unknown, r: MigDirtyRecord) => (
                    <Space size={4}>
                      {onOpenRowXRay && r.sourcePk?.trim() && (
                        <Tooltip title="单条数据 X 光穿透：查看老库原始值与逐字段清洗/字典/公式变换轨迹">
                          <Button
                            size="small"
                            icon={<ScanSearch size={12} strokeWidth={1.9} />}
                            onClick={() =>
                              onOpenRowXRay(r.targetTable, r.sourcePk?.trim(), 'SOURCE_PK')
                            }
                          >
                            X光
                          </Button>
                        </Tooltip>
                      )}
                      <Tooltip
                        title={
                          r.fixStatus === 'FIXED_RETRY_OK'
                            ? '该记录已修复重跑成功，无需再次修改'
                            : '在线修改字段值并重新写入目标表'
                        }
                      >
                        <span>
                          <Button
                            size="small"
                            icon={<Pencil size={12} strokeWidth={1.8} />}
                            disabled={r.fixStatus === 'FIXED_RETRY_OK'}
                            onClick={() => openFixModal(r)}
                          >
                            修复
                          </Button>
                        </span>
                      </Tooltip>
                      {r.fixStatus === 'UNFIXED' ? (
                        <Popconfirm
                          title="确认忽略该条失败记录？"
                          description="忽略后将标记为「已忽略」，不再参与批量重跑。"
                          okText="确认忽略"
                          cancelText="取消"
                          onConfirm={() => handleIgnoreDirty(r.id)}
                        >
                          <Button
                            size="small"
                            loading={ignoringId === r.id}
                            icon={<Ban size={12} strokeWidth={1.8} />}
                          >
                            忽略
                          </Button>
                        </Popconfirm>
                      ) : (
                        <Tooltip title="仅「待修复」状态的记录可执行忽略">
                          <span>
                            <Button
                              size="small"
                              disabled
                              icon={<Ban size={12} strokeWidth={1.8} />}
                            >
                              忽略
                            </Button>
                          </span>
                        </Tooltip>
                      )}
                    </Space>
                  ),
                },
              ]}
            />
          </Card>
          )}
        </Space>
      )}

      {selectedDirtyIds.length > 0 && activeSection === 'dirty' && (
        <div className="floating-batch-bar" role="region" aria-label="脏数据批量操作栏">
          <span className="mono" style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>
            已选 {selectedDirtyIds.length} 条待修复记录
          </span>
          <span className="floating-batch-sep" />
          <Popconfirm
            title={`确认批量重试已选的 ${selectedDirtyIds.length} 条待修复记录？`}
            description="将按当前保存的字段快照重新尝试写入目标库。"
            okText="确认重试"
            cancelText="取消"
            onConfirm={handleBatchRetrySelected}
          >
            <button
              type="button"
              className="floating-batch-btn is-primary"
              disabled={batchDirtyOpLoading !== null}
            >
              <RotateCw size={12} strokeWidth={2} />
              批量重试 (<span className="mono">{selectedDirtyIds.length}</span>)
            </button>
          </Popconfirm>
          <Popconfirm
            title={`确认按最新映射规则重算并重放已选的 ${selectedDirtyIds.length} 条记录？`}
            description="基于原始源行快照 (sourceRowJson) 重新应用当前最新映射与字典规则写入目标库。"
            okText="重算重放"
            cancelText="取消"
            onConfirm={() => handleRetransformReplay(true)}
          >
            <button
              type="button"
              className="floating-batch-btn"
              disabled={batchDirtyOpLoading !== null}
            >
              <Sparkles size={12} strokeWidth={2} />
              按最新规则重算 (<span className="mono">{selectedDirtyIds.length}</span>)
            </button>
          </Popconfirm>
          <button
            type="button"
            className="floating-batch-btn"
            disabled={batchDirtyOpLoading !== null}
            onClick={openPatchModal}
          >
            <Wrench size={12} strokeWidth={1.9} />
            批量列补丁
          </button>
          <Popconfirm
            title={`确认批量忽略已选的 ${selectedDirtyIds.length} 条待修复记录？`}
            description="忽略后这些记录将不再参与批量重跑。"
            okText="确认忽略"
            cancelText="取消"
            okButtonProps={{ danger: true }}
            onConfirm={handleBatchIgnoreSelected}
          >
            <button
              type="button"
              className="floating-batch-btn is-danger"
              disabled={batchDirtyOpLoading !== null}
            >
              <Ban size={12} strokeWidth={1.9} />
              批量忽略 (<span className="mono">{selectedDirtyIds.length}</span>)
            </button>
          </Popconfirm>
          <button
            type="button"
            className="floating-batch-btn"
            onClick={() => setSelectedDirtyIds([])}
          >
            <X size={13} strokeWidth={2} />
            取消
          </button>
        </div>
      )}

      <Drawer
        title={
          fixingRecord ? (
            <Space size={8} wrap>
              <span>脏数据闪电修复台</span>
              <span className="code-inline">{fixingRecord.targetTable}</span>
              <StatusPill tone="neutral" mono>
                主键: {fixingRecord.sourcePk?.trim() || '无主键'}
              </StatusPill>
            </Space>
          ) : (
            '在线修改记录'
          )
        }
        open={!!fixingRecord}
        destroyOnHidden
        onClose={closeFixModal}
        width="min(920px, 94vw)"
        extra={
          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
            快捷键 <span className="code-inline">Ctrl+Enter</span>{' '}
            {hasAnotherUnfixed ? '提交并修复下一条' : '提交修正并入库'}
          </span>
        }
        footer={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              {modifiedFields.length > 0 ? (
                <>
                  已修改 <span className="mono">{modifiedFields.length}</span> 个字段
                </>
              ) : (
                '尚未修改任何字段（直接提交将按当前快照重试入库）'
              )}
            </span>
            <Space size={8} wrap>
              <Button onClick={closeFixModal} disabled={retrying}>
                取消
              </Button>
              {hasAnotherUnfixed && (
                <Button
                  loading={retrying}
                  disabled={fixModalLoading}
                  icon={<ArrowRight size={13} strokeWidth={2} />}
                  onClick={() => submitFixInternal(true)}
                >
                  提交并修复下一条
                </Button>
              )}
              <Button
                type="primary"
                loading={retrying}
                disabled={fixModalLoading}
                onClick={() => submitFixInternal(false)}
              >
                提交修正并重新入库
              </Button>
            </Space>
          </div>
        }
      >
        {fixingRecord && (() => {
          const parsedFixErr = parseDirtyErrorMsg(fixingRecord.errorMsg);
          const fixErrUpper = (fixingRecord.errorType || '').toUpperCase();
          const fixJobId = JUMPABLE_MAPPING_ERROR_TYPES.has(fixErrUpper)
            ? resolveJobIdForDirty(fixingRecord)
            : undefined;
          const fixJumpLabel =
            fixErrUpper === 'LEN_OVERFLOW' || fixErrUpper === 'LENGTH_EXCEED'
              ? '去映射编辑器改超长策略'
              : parsedFixErr.targetCol
                ? fixErrUpper === 'NOT_NULL'
                  ? `定位字段 ${parsedFixErr.targetCol} 改映射`
                  : `定位字段 ${parsedFixErr.targetCol} 改公式`
                : '去映射编辑器改映射';
          return (
          <Spin spinning={fixModalLoading} tip="正在加载失败记录完整字段快照...">
            <div>
              <Alert
                type="error"
                showIcon
                style={{ marginBottom: 14 }}
                message={
                  <Space size={6} wrap align="center">
                    <StatusPill tone="red" mono>
                      {fixingRecord.errorType}
                    </StatusPill>
                    {parsedFixErr.locationLabel && (
                      <StatusPill
                        tone={parsedFixErr.locationKind === 'field' ? 'amber' : 'violet'}
                        mono
                      >
                        {parsedFixErr.locationLabel}
                      </StatusPill>
                    )}
                    <span style={{ wordBreak: 'break-word' }}>{parsedFixErr.body}</span>
                  </Space>
                }
                description={
                  parsedFixErr.formula || parsedFixErr.extraNote ? (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 4, marginTop: 4 }}>
                      {parsedFixErr.formula && (
                        <div
                          className="mono"
                          style={{
                            padding: '6px 8px',
                            borderRadius: 6,
                            background: 'var(--bg-surface)',
                            border: '1px solid var(--border-default)',
                            color: 'var(--text-primary)',
                            fontSize: 'var(--fs-xs)',
                            wordBreak: 'break-all',
                          }}
                        >
                          报错公式：{parsedFixErr.formula}
                        </div>
                      )}
                      {parsedFixErr.extraNote && (
                        <Text type="secondary" style={{ fontSize: 'var(--fs-xs)' }}>
                          {parsedFixErr.extraNote}
                        </Text>
                      )}
                    </div>
                  ) : undefined
                }
                action={
                  fixJobId ? (
                    <Button
                      size="small"
                      icon={<ExternalLink size={12} strokeWidth={1.8} />}
                      onClick={() => {
                        closeFixModal();
                        navigate(
                          buildEditorJumpUrl(fixJobId, fixingRecord.targetTable, parsedFixErr.targetCol)
                        );
                      }}
                    >
                      {fixJumpLabel}
                    </Button>
                  ) : undefined
                }
              />

              {modifiedFields.length > 0 && (
                <div className="triage-diff-box" style={{ marginBottom: 14 }}>
                  <div
                    style={{
                      display: 'flex',
                      justifyContent: 'space-between',
                      alignItems: 'center',
                      marginBottom: 6,
                      fontSize: 'var(--fs-xs)',
                      fontWeight: 600,
                      color: 'var(--text-primary)',
                    }}
                  >
                    <span>修改前后 Diff 预览（共 {modifiedFields.length} 处）</span>
                    <Button
                      size="small"
                      type="link"
                      style={{ padding: 0, height: 'auto' }}
                      icon={<RotateCcw size={12} />}
                      onClick={() => {
                        const restored: Record<string, string> = {};
                        const restoredNulls: Record<string, boolean> = {};
                        for (const [k, v] of Object.entries(originalRow)) {
                          if (v === null || v === undefined) {
                            restored[k] = '';
                            restoredNulls[k] = true;
                          } else {
                            restored[k] = String(v);
                            restoredNulls[k] = false;
                          }
                        }
                        setEditFields(restored);
                        setNullFlags(restoredNulls);
                      }}
                    >
                      全部还原原值
                    </Button>
                  </div>
                  <Space direction="vertical" size={4} style={{ width: '100%' }}>
                    {modifiedFields.map((d) => (
                      <div
                        key={d.col}
                        className="mono"
                        style={{
                          display: 'flex',
                          alignItems: 'center',
                          gap: 6,
                          flexWrap: 'wrap',
                          fontSize: 'var(--fs-xs)',
                        }}
                      >
                        <span className="code-inline" style={{ fontWeight: 600 }}>{d.col}</span>
                        <span
                          style={{
                            padding: '1px 6px',
                            borderRadius: 4,
                            background: 'var(--status-red-soft)',
                            color: 'var(--status-red-text)',
                            textDecoration: 'line-through',
                            maxWidth: 260,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                          title={d.oldVal}
                        >
                          {d.oldVal}
                        </span>
                        <ArrowRight size={11} color="var(--text-subtle)" />
                        <span
                          style={{
                            padding: '1px 6px',
                            borderRadius: 4,
                            background: 'var(--status-green-soft)',
                            color: 'var(--status-green-text)',
                            maxWidth: 260,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                          title={d.newVal}
                        >
                          {d.newVal}
                        </span>
                      </div>
                    ))}
                  </Space>
                </div>
              )}

            <div className="form-section-group" style={{ marginBottom: 0 }}>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  flexWrap: 'wrap',
                  gap: 8,
                  marginBottom: 12,
                }}
              >
                <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
                  <div className="form-section-title" style={{ marginBottom: 0 }}>
                    修改目标字段值
                  </div>
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    疑似报错字段已自动置顶标红；点右侧 NULL 胶囊切换空值
                  </span>
                </div>
                <Input
                  size="small"
                  allowClear
                  style={{ width: 220 }}
                  prefix={<Search size={12} color="var(--text-subtle)" />}
                  placeholder={`搜索列名 (${Object.keys(editFields).length} 列)...`}
                  value={fieldSearch}
                  onChange={(e) => setFieldSearch(e.target.value)}
                />
              </div>

              {filteredModalEntries.length === 0 ? (
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description="未匹配到相关字段"
                  style={{ margin: '18px 0' }}
                />
              ) : (
                <Row gutter={[16, 12]}>
                {filteredModalEntries.map(([col, val]) => {
                  const isNull = Boolean(nullFlags[col]);
                  const isOffending = offendingColSet.has(col);
                  const origRaw = originalRow[col];
                  const origIsNull = origRaw === null || origRaw === undefined;
                  const isModified =
                    origIsNull !== isNull || (!origIsNull && String(origRaw) !== val);
                  return (
                    <Col xs={24} md={isOffending ? 24 : 12} key={col}>
                      <div className={isOffending ? 'triage-offending-card' : undefined}>
                        <div
                          style={{
                            display: 'flex',
                            justifyContent: 'space-between',
                            alignItems: 'center',
                            gap: 8,
                            minHeight: 24,
                            fontSize: 'var(--fs-sm)',
                            color: 'var(--text-muted)',
                            marginBottom: 4,
                          }}
                        >
                          <Space size={6} style={{ minWidth: 0 }}>
                            <span
                              className="code-inline"
                              title={col}
                              style={{
                                overflow: 'hidden',
                                textOverflow: 'ellipsis',
                                whiteSpace: 'nowrap',
                                fontWeight: isOffending || isModified ? 650 : 500,
                                color: isOffending ? 'var(--status-red-text)' : undefined,
                              }}
                            >
                              {col}
                            </span>
                            {isOffending && (
                              <StatusPill tone="red">疑似报错字段</StatusPill>
                            )}
                            {isModified && !isOffending && (
                              <StatusPill tone="blue">已修改</StatusPill>
                            )}
                          </Space>
                          <Space size={6} style={{ flexShrink: 0 }}>
                            {isModified && (
                              <Tooltip title="还原为原始值">
                                <button
                                  type="button"
                                  className="dirty-null-btn"
                                  onClick={() => {
                                    setNullFlags((prev) => ({ ...prev, [col]: origIsNull }));
                                    setEditFields((prev) => ({
                                      ...prev,
                                      [col]: origIsNull ? '' : String(origRaw),
                                    }));
                                  }}
                                  style={{
                                    padding: '0 6px',
                                    height: 20,
                                    borderRadius: 999,
                                    fontSize: 'var(--fs-xs)',
                                    cursor: 'pointer',
                                    border: '1px solid var(--border-default)',
                                    background: 'var(--bg-surface)',
                                    color: 'var(--text-muted)',
                                  }}
                                >
                                  还原
                                </button>
                              </Tooltip>
                            )}
                            <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                              {isNull ? 'NULL' : `len=${val.length}`}
                            </span>
                            <Tooltip
                              title={
                                isNull
                                  ? '当前提交为 SQL NULL，点击切换为非空值（支持空串 ""）'
                                  : '点击将该字段设为 SQL NULL'
                              }
                            >
                              <button
                                type="button"
                                aria-pressed={isNull}
                                onClick={() =>
                                  setNullFlags((prev) => ({ ...prev, [col]: !prev[col] }))
                                }
                                className="mono dirty-null-btn"
                                style={{
                                  padding: '0 6px',
                                  height: 20,
                                  lineHeight: '18px',
                                  borderRadius: 999,
                                  fontSize: 'var(--fs-xs)',
                                  fontWeight: 600,
                                  cursor: 'pointer',
                                  border: `1px solid ${isNull ? 'var(--status-amber-border)' : 'var(--border-default)'}`,
                                  background: isNull ? 'var(--status-amber-soft)' : 'var(--bg-subtle)',
                                  color: isNull ? 'var(--status-amber-text)' : 'var(--text-muted)',
                                }}
                              >
                                NULL
                              </button>
                            </Tooltip>
                          </Space>
                        </div>
                        {val.length > 100 || val.includes('\n') ? (
                          <Input.TextArea
                            className="mono"
                            rows={2}
                            value={isNull ? '' : val}
                            disabled={isNull}
                            placeholder={isNull ? '<NULL>' : '空字符串 ""'}
                            onChange={(e) =>
                              setEditFields((prev) => ({ ...prev, [col]: e.target.value }))
                            }
                          />
                        ) : (
                          <Input
                            className="mono"
                            value={isNull ? '' : val}
                            disabled={isNull}
                            placeholder={isNull ? '<NULL>' : '空字符串 ""'}
                            onChange={(e) =>
                              setEditFields((prev) => ({ ...prev, [col]: e.target.value }))
                            }
                          />
                        )}
                      </div>
                    </Col>
                  );
                })}
                </Row>
              )}
            </div>

            <Divider style={{ margin: '14px 0 10px' }} />
            <div>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                }}
              >
                <Button
                  type="link"
                  size="small"
                  style={{ padding: 0, height: 'auto' }}
                  icon={sourceJsonExpanded ? <ChevronUp size={13} /> : <ChevronDown size={13} />}
                  onClick={() => setSourceJsonExpanded((v) => !v)}
                >
                  {sourceJsonExpanded ? '收起原始源行快照 (sourceRowJson)' : '展开原始源行快照 (sourceRowJson)'}
                </Button>
                <Button
                  size="small"
                  icon={copiedSourceJson ? <Check size={12} /> : <Copy size={12} />}
                  onClick={() => handleCopySourceJson(fixingRecord.sourceRowJson)}
                >
                  {copiedSourceJson ? '已复制 JSON' : '复制源行 JSON'}
                </Button>
              </div>
              {sourceJsonExpanded && (
                <div className="terminal-box" style={{ marginTop: 8, maxHeight: 200 }}>
                  {formatPrettyJson(fixingRecord.sourceRowJson)}
                </div>
              )}
            </div>
            </div>
          </Spin>
          );
        })()}
      </Drawer>

      {/* Batch Column Patch & Replay Modal */}
      <Modal
        open={patchModalOpen}
        centered
        destroyOnHidden
        onCancel={() => !patchSubmitting && setPatchModalOpen(false)}
        onOk={() => void handleSubmitBatchPatch()}
        confirmLoading={patchSubmitting}
        okText="执行列补丁并重放入库"
        cancelText="取消"
        width="min(560px, 94vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
        title={
          <Space size={8}>
            <Wrench size={15} strokeWidth={1.9} />
            <span>批量列补丁重放（同类脏数据一键修复）</span>
          </Space>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={12}>
          <Alert
            type="info"
            showIcon
            message={
              selectedDirtyIds.length > 0
                ? `生效范围：当前已勾选的 ${selectedDirtyIds.length} 条待修复记录`
                : `生效范围：当前筛选条件（目标表：${targetTableFilter || '全部'} · 错误类型：${errorTypeFilter || '全部'}）下的待修复记录`
            }
          />
          <Form form={patchForm} layout="vertical">
            <div className="form-section-group" style={{ marginBottom: 0 }}>
              <div className="form-section-title">补丁目标列与执行规则</div>
              {(() => {
                const hasSecondRow =
                  watchedPatchOp === 'TRUNCATE' ||
                  watchedPatchOp === 'SET_VALUE' ||
                  selectedDirtyIds.length === 0;
                return (
                  <>
                    <Row gutter={16}>
                      <Col span={12}>
                        <Form.Item
                          name="targetColumn"
                          label="目标列名"
                          tooltip="需要批量修改的目标表字段名（区分大小写取决于目标库方言，支持从下拉建议选择或手填）"
                          rules={[{ required: true, whitespace: true, message: '请输入或选择目标列名' }]}
                          style={hasSecondRow ? undefined : { marginBottom: 0 }}
                        >
                          <AutoComplete
                            options={suggestedPatchColumns}
                            filterOption={(input, opt) =>
                              String(opt?.value || '')
                                .toLowerCase()
                                .includes(input.trim().toLowerCase())
                            }
                          >
                            <Input className="mono" placeholder="如 REMARK / ADDRESS" />
                          </AutoComplete>
                        </Form.Item>
                      </Col>
                      <Col span={12}>
                        <Form.Item
                          name="operation"
                          label="补丁操作"
                          rules={[{ required: true, message: '请选择补丁操作' }]}
                          style={hasSecondRow ? undefined : { marginBottom: 0 }}
                        >
                          <Select
                            options={[
                              { value: 'TRUNCATE', label: '截断超长 (TRUNCATE)' },
                              { value: 'TRIM', label: '去除首尾空白 (TRIM)' },
                              { value: 'SET_VALUE', label: '统一赋固定值 (SET_VALUE)' },
                              { value: 'SET_NULL', label: '统一置空 (SET_NULL)' },
                            ]}
                          />
                        </Form.Item>
                      </Col>
                    </Row>

                    {hasSecondRow && (
                      <Row gutter={16}>
                        {watchedPatchOp === 'TRUNCATE' && (
                          <Col span={selectedDirtyIds.length === 0 ? 12 : 24}>
                            <Form.Item
                              name="maxLength"
                              label="最大保留长度"
                              tooltip="按字符数截断目标列的值（例如目标列为 VARCHAR(64) 可填 64）"
                              rules={[{ required: true, message: '请输入截断长度' }]}
                              style={{ marginBottom: 0 }}
                            >
                              <InputNumber min={1} max={65535} className="mono" style={{ width: '100%' }} placeholder="如 64" />
                            </Form.Item>
                          </Col>
                        )}
                        {watchedPatchOp === 'SET_VALUE' && (
                          <Col span={selectedDirtyIds.length === 0 ? 12 : 24}>
                            <Form.Item
                              name="value"
                              label="替换目标值"
                              tooltip="将目标列统一赋值为该字符串（留空表示空字符串）"
                              style={{ marginBottom: 0 }}
                            >
                              <Input className="mono" placeholder="如 UNKNOWN 或 0" />
                            </Form.Item>
                          </Col>
                        )}
                        {selectedDirtyIds.length === 0 && (
                          <Col span={watchedPatchOp === 'TRUNCATE' || watchedPatchOp === 'SET_VALUE' ? 12 : 24}>
                            <Form.Item
                              name="limit"
                              label="单次处理上限"
                              tooltip="按筛选范围执行时单次最多处理的待修复记录条数"
                              style={{ marginBottom: 0 }}
                            >
                              <InputNumber min={1} max={20000} step={500} className="mono" style={{ width: '100%' }} />
                            </Form.Item>
                          </Col>
                        )}
                      </Row>
                    )}
                  </>
                );
              })()}
            </div>
          </Form>
        </Space>
      </Modal>

      {bucketVerifyOpen && (
        <Suspense fallback={null}>
          <BucketVerifyDrawer
            open={bucketVerifyOpen}
            batchId={batchId || null}
            batchNo={batches.find((b) => b.id === batchId)?.batchNo}
            initialResult={bucketVerifyResult}
            initialTableKey={bucketDrawerTableKey}
            onResultUpdated={(nextRes) => setBucketVerifyResult(nextRes)}
            onClose={() => setBucketVerifyOpen(false)}
            onOpenRowXRay={
              onOpenRowXRay
                ? (targetTable, pkValue) => onOpenRowXRay(targetTable, pkValue, 'SOURCE_PK')
                : undefined
            }
          />
        </Suspense>
      )}
    </div>
  );
}
