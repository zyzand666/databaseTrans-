import { HEAVY_TIMEOUT, http, unwrap } from './client';

export interface BucketVerifyReq {
  jobCode?: string;
  targetTable?: string;
  bucketCount?: number;
  compareColumns?: string[];
}

export interface BucketFingerprintItem {
  bucketIndex: number;
  minPk: string;
  maxPk: string;
  minInclusive: boolean;
  maxInclusive: boolean;
  rangeLabel: string;
  sourceCount: number;
  targetCount: number;
  countDiff: number;
  sourceFingerprint: string;
  targetFingerprint: string;
  status: 'MATCH' | 'MISMATCH' | 'EMPTY';
  mismatchSummary?: string | null;
  mismatchColumns: string[];
  collationNote?: string | null;
}

export interface TableBucketVerifyResult {
  jobRunId?: string | number;
  jobCode: string;
  jobName: string;
  targetSchema?: string;
  targetTable: string;
  pkColumn?: string;
  sourcePkAlias?: string;
  pkIsNumeric: boolean;
  globalMinPk?: string;
  globalMaxPk?: string;
  sourceTotalRows: number;
  targetTotalRows: number;
  status: 'PASS' | 'MISMATCH' | 'SKIPPED' | 'ERROR';
  passed: boolean;
  skipReason?: string | null;
  errorMessage?: string | null;
  executionMode?: string;
  matchedBucketCount: number;
  mismatchBucketCount: number;
  emptyBucketCount: number;
  elapsedMs: number;
  compareColumns: string[];
  skippedTransformColumns: string[];
  warnings?: string[];
  buckets: BucketFingerprintItem[];
}

export interface BucketVerifyBatchResult {
  batchId: string | number;
  batchNo: string;
  sourceDbType?: string;
  targetDbType?: string;
  bucketCount: number;
  verifiedTableCount: number;
  passedTableCount: number;
  mismatchTableCount: number;
  skippedTableCount: number;
  totalBucketCount: number;
  mismatchBucketCount: number;
  totalSourceRows: number;
  totalTargetRows: number;
  allPassed: boolean;
  elapsedMs: number;
  tables: TableBucketVerifyResult[];
}

export interface BisectReq {
  jobCode?: string;
  targetTable: string;
  minPk: string;
  maxPk: string;
  pkIsNumeric?: boolean;
  minInclusive?: boolean;
  maxInclusive?: boolean;
  maxDiffRows?: number;
}

export interface BisectStep {
  stepIndex: number;
  depth: number;
  minPk: string;
  maxPk: string;
  rangeLabel: string;
  sourceCount: number;
  targetCount: number;
  action: 'SPLIT' | 'PRUNED_MATCH' | 'LEAF_INSPECT' | 'EMPTY';
  mismatchSummary?: string | null;
  foundDiffs: number;
  elapsedMs: number;
}

export interface ColumnDiffItem {
  col: string;
  expected: string | null;
  actual: string | null;
  mappingMode?: string;
}

export interface DiffRowItem {
  pkValue: string;
  diffType: 'MISSING_IN_TARGET' | 'EXTRA_IN_TARGET' | 'VALUE_MISMATCH';
  summary?: string;
  sourceExpected?: Record<string, string | null> | null;
  targetActual?: Record<string, string | null> | null;
  diffColumns: ColumnDiffItem[];
}

export interface BisectResult {
  batchId: string | number;
  jobCode: string;
  targetTable: string;
  pkColumn: string;
  pkIsNumeric: boolean;
  minPk: string;
  maxPk: string;
  totalSteps: number;
  prunedSteps: number;
  leafInspections: number;
  maxDepthReached: number;
  totalDiffRows: number;
  missingCount: number;
  extraCount: number;
  valueMismatchCount: number;
  truncated: boolean;
  leafTruncated?: boolean;
  warnings?: string[];
  elapsedMs: number;
  bisectPath: BisectStep[];
  diffRows: DiffRowItem[];
}

export interface BucketRepairReq {
  jobCode?: string;
  targetTable: string;
  pkValues: string[];
}

export interface BucketRepairResult {
  batchId: string | number;
  jobCode: string;
  targetTable: string;
  requestedCount: number;
  sourceFoundCount: number;
  repairedCount: number;
  failedCount: number;
  writeModeUsed: string;
  elapsedMs: number;
  notFoundPks: string[];
  failedDetails: string[];
}

export const bucketVerifyApi = {
  runBucketVerify: (batchId: string, payload?: BucketVerifyReq) =>
    unwrap<BucketVerifyBatchResult>(
      http.post(`/batches/${encodeURIComponent(batchId)}/bucket-verify`, payload || {}, HEAVY_TIMEOUT)
    ),

  bisectBucket: (batchId: string, payload: BisectReq) =>
    unwrap<BisectResult>(
      http.post(`/batches/${encodeURIComponent(batchId)}/bucket-verify/bisect`, payload, HEAVY_TIMEOUT)
    ),

  repairDiffRows: (batchId: string, payload: BucketRepairReq) =>
    unwrap<BucketRepairResult>(
      http.post(`/batches/${encodeURIComponent(batchId)}/bucket-verify/repair`, payload, HEAVY_TIMEOUT)
    ),
};
