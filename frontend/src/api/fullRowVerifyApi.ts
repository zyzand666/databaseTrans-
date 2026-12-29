import { HEAVY_TIMEOUT, http, unwrap } from './client';

export type FullVerifyStatus =
  | 'PENDING'
  | 'RUNNING'
  | 'PAUSED_FOR_MIGRATION'
  | 'PASSED'
  | 'DIFF'
  | 'SUCCESS'
  | 'PARTIAL_DIFF'
  | 'FAILED'
  | 'CANCELLED'
  | 'INTERRUPTED';

export type FullVerifyTableStatus = FullVerifyStatus | 'PASS' | 'PASSED' | 'DIFF' | 'SKIPPED';

export type YieldOnMigrationMode = 'PAUSE' | 'THROTTLE';

export type FullVerifyStrategy =
  | 'SORT_MERGE_PK'
  | 'SORT_MERGE_COMPOSITE_PK'
  | 'IDMAP_LOOKUP'
  | 'MULTISET_HASH'
  | string;

export type FullVerifyDiffType =
  | 'MISSING_IN_TARGET'
  | 'EXTRA_IN_TARGET'
  | 'VALUE_MISMATCH';

export interface ActiveFullVerifySummary {
  runId: string;
  projectId: string;
  projectName?: string;
  batchId: string;
  batchNo?: string;
  scopeMode?: string;
  status: FullVerifyStatus;
  yieldOnMigration?: YieldOnMigrationMode;
  pauseReason?: string | null;
  pauseCount?: number;
  pausedDurationMs?: number;
  clientIp?: string | null;
  operatorName?: string | null;
  tableTotal: number;
  tableDone: number;
  checkedRows: number;
  totalEstimatedRows: number;
  diffRows: number;
  rowsPerSecond?: number;
  etaSeconds?: number | null;
  elapsedMs?: number;
  startTime?: string | null;
}

export interface FullVerifyCandidate {
  jobRunId?: string;
  jobCode: string;
  jobName?: string;
  targetTable: string;
  estimatedRows: number;
  strategy: FullVerifyStrategy;
  strategyLabel?: string;
  pkColumns?: string[];
  mappingMode?: string;
  nonDeterministicCols?: string[];
}

export interface StartFullVerifyReq {
  targetTables?: string[];
  parallelTables?: number;
  shardsPerTable?: number;
  maxDiffPerTable?: number;
  ignoreNonDeterministic?: boolean;
  numericTolerance?: number;
  ignoreTimestampTrailingZeros?: boolean;
  yieldOnMigration?: YieldOnMigrationMode;
}

export interface FullVerifyRunSummary {
  id: string;
  projectId?: string;
  batchId: string;
  batchNo?: string;
  scopeMode?: string;
  status: FullVerifyStatus;
  yieldOnMigration?: YieldOnMigrationMode;
  pauseReason?: string | null;
  pauseCount?: number;
  pausedDurationMs?: number;
  clientIp?: string | null;
  operatorName?: string | null;
  tableTotal: number;
  tableDone: number;
  tablePassed: number;
  tableDiff: number;
  tableFailed: number;
  totalSourceRows: number;
  totalTargetRows: number;
  totalEstimatedRows?: number;
  checkedRows: number;
  diffRows: number;
  rowsPerSecond?: number;
  etaSeconds?: number | null;
  elapsedMs?: number;
  configJson?: string | null;
  errorMsg?: string | null;
  startTime?: string | null;
  endTime?: string | null;
  createdAt?: string | null;
}

export interface FullVerifyTableDetail {
  id: string;
  runId?: string;
  batchId?: string;
  jobRunId?: string;
  jobCode?: string;
  targetTable: string;
  strategy: FullVerifyStrategy;
  strategyLabel?: string;
  status: FullVerifyTableStatus;
  shardTotal: number;
  shardDone: number;
  sourceRows: number;
  targetRows: number;
  checkedRows: number;
  missingRows: number;
  extraRows: number;
  mismatchRows: number;
  storedDiffCount?: number;
  diffTruncated?: boolean;
  skippedCols?: string[];
  skippedColsJson?: string | null;
  elapsedMs?: number;
  errorMsg?: string | null;
  startTime?: string | null;
  endTime?: string | null;
}

export interface FullVerifyRunDetail extends FullVerifyRunSummary {
  tables: FullVerifyTableDetail[];
}

export interface FullVerifyDiffField {
  col?: string;
  column?: string;
  columnName?: string;
  expected?: string | null;
  sourceVal?: string | null;
  actual?: string | null;
  targetVal?: string | null;
}

export interface FullVerifyDiffItem {
  id: string;
  runId?: string;
  tableRunId?: string;
  batchId?: string;
  targetTable: string;
  pkValue: string;
  diffType: FullVerifyDiffType;
  diffColsCount?: number;
  diffFieldsJson?: string | null;
  diffFields?: FullVerifyDiffField[];
  fixStatus?: string;
  createdAt?: string | null;
}

export interface FullVerifyDiffPage {
  records: FullVerifyDiffItem[];
  total: number;
  page: number;
  pageSize: number;
  tableRunId?: string;
  targetTable?: string;
  storedDiffCount?: number;
  diffTruncated?: boolean;
}

export interface FullVerifyDiffPageParams {
  diffType?: FullVerifyDiffType | '';
  keyword?: string;
  page?: number;
  pageSize?: number;
}

export interface FullVerifyRepairReq {
  diffIds?: string[];
  repairAllFixable?: boolean;
}

export interface FullVerifyRepairResult {
  targetTable: string;
  requestedCount: number;
  repairedCount: number;
  failedCount: number;
  skippedExtraCount: number;
  errors?: string[];
}

export const fullRowVerifyApi = {
  getActiveFullVerify: () =>
    unwrap<ActiveFullVerifySummary | null>(http.get('/full-verify/active')),

  listCandidates: (batchId: string) =>
    unwrap<FullVerifyCandidate[]>(
      http.get(`/batches/${encodeURIComponent(batchId)}/full-verify/candidates`)
    ),

  startFullVerify: (batchId: string, req: StartFullVerifyReq) =>
    unwrap<FullVerifyRunDetail>(
      http.post(`/batches/${encodeURIComponent(batchId)}/full-verify/start`, req)
    ),

  listRuns: (batchId: string) =>
    unwrap<FullVerifyRunSummary[]>(
      http.get(`/batches/${encodeURIComponent(batchId)}/full-verify/runs`)
    ),

  getRunDetail: (batchId: string, runId: string) =>
    unwrap<FullVerifyRunDetail>(
      http.get(`/batches/${encodeURIComponent(batchId)}/full-verify/runs/${encodeURIComponent(runId)}`)
    ),

  cancelRun: (batchId: string, runId: string) =>
    unwrap<FullVerifyRunDetail>(
      http.post(`/batches/${encodeURIComponent(batchId)}/full-verify/runs/${encodeURIComponent(runId)}/cancel`)
    ),

  pageTableDiffs: (
    batchId: string,
    runId: string,
    tableRunId: string,
    params?: FullVerifyDiffPageParams
  ) =>
    unwrap<FullVerifyDiffPage>(
      http.get(
        `/batches/${encodeURIComponent(batchId)}/full-verify/runs/${encodeURIComponent(runId)}/tables/${encodeURIComponent(tableRunId)}/diffs`,
        {
          params: {
            ...(params?.diffType ? { diffType: params.diffType } : {}),
            ...(params?.keyword?.trim() ? { keyword: params.keyword.trim() } : {}),
            page: params?.page ?? 1,
            pageSize: params?.pageSize ?? 20,
          },
        }
      )
    ),

  repairTableDiffs: (
    batchId: string,
    runId: string,
    tableRunId: string,
    payload: FullVerifyRepairReq
  ) =>
    unwrap<FullVerifyRepairResult>(
      http.post(
        `/batches/${encodeURIComponent(batchId)}/full-verify/runs/${encodeURIComponent(runId)}/tables/${encodeURIComponent(tableRunId)}/repair`,
        payload,
        HEAVY_TIMEOUT
      )
    ),

  exportCsvUrl: (batchId: string, runId: string, tableRunId?: string) => {
    const base = `/api/batches/${encodeURIComponent(batchId)}/full-verify/runs/${encodeURIComponent(runId)}/export-csv`;
    return tableRunId ? `${base}?tableRunId=${encodeURIComponent(tableRunId)}` : base;
  },

  exportCsv: async (
    batchId: string,
    runId: string,
    tableRunId?: string,
    fallbackFileName?: string
  ): Promise<string> => {
    const resp = await http.get(
      `/batches/${encodeURIComponent(batchId)}/full-verify/runs/${encodeURIComponent(runId)}/export-csv`,
      {
        ...HEAVY_TIMEOUT,
        params: tableRunId ? { tableRunId } : undefined,
        responseType: 'blob',
      }
    );
    const contentType = String(resp.headers?.['content-type'] || '').toLowerCase();
    const blob = resp.data instanceof Blob ? resp.data : new Blob([resp.data]);
    if (contentType.includes('application/json')) {
      const text = await blob.text();
      let msg = '导出差异 CSV 失败';
      try {
        const parsed = JSON.parse(text) as { message?: string; error?: string };
        msg = parsed.message || parsed.error || msg;
      } catch {
        // ignore JSON parse errors
      }
      throw new Error(msg);
    }
    const disposition = String(resp.headers?.['content-disposition'] || '');
    let fileName =
      fallbackFileName ||
      (tableRunId ? `full_verify_${runId}_${tableRunId}.csv` : `full_verify_${runId}.csv`);
    const utf8Match = disposition.match(/filename\*\s*=\s*UTF-8''([^;]+)/i);
    const plainMatch = disposition.match(/filename\s*=\s*"?([^";]+)"?/i);
    if (utf8Match?.[1]) {
      try {
        fileName = decodeURIComponent(utf8Match[1].trim());
      } catch {
        fileName = utf8Match[1].trim();
      }
    } else if (plainMatch?.[1]) {
      fileName = plainMatch[1].trim();
    }
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = fileName;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    return fileName;
  },
};
