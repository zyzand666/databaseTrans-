import { HEAVY_TIMEOUT, http, invalidateApiCache, unwrap } from './client';

export type ChaosScanMode = 'FAST_SAMPLE' | 'FULL_SCAN';

export type ChaosRiskType =
  | 'BYTE_LENGTH_OVERFLOW'
  | 'CHAR_LENGTH_OVERFLOW'
  | 'NUL_BYTE_DETECTED'
  | 'NOT_NULL_VIOLATION'
  | 'TRAILING_SPACE_RISK'
  | 'NUMERIC_PRECISION_OVERFLOW';

export type ChaosQuickFixAction =
  | 'ADD_STRIP_NUL'
  | 'ADD_TRIM'
  | 'SET_TRUNCATE'
  | 'ADD_NULL_DEFAULT';

export interface ChaosScanReq {
  mode?: ChaosScanMode;
  sampleLimit?: number;
  jobIds?: string[];
}

export interface ChaosRiskItem {
  riskId: string;
  riskType: ChaosRiskType;
  severity: 'HIGH' | 'MEDIUM';
  jobId: string;
  jobCode?: string;
  jobName: string;
  sourceSchema?: string;
  sourceTable: string;
  sourceColumn: string;
  targetSchema?: string;
  targetTable: string;
  targetColumn: string;
  canonicalType?: string;
  charUsed?: string;
  sampledRows: number;
  affectedRows: number;
  measuredValue: string;
  targetLimit: string;
  measuredLength?: number;
  targetCapacity?: number;
  recommendedLength?: number;
  recommendedPrecision?: number;
  recommendedScale?: number;
  canWidenDdl: boolean;
  suggestedAction?: ChaosQuickFixAction;
  message: string;
}

export interface ChaosScanWarning {
  target: string;
  message: string;
}

export interface ChaosScanReport {
  projectId: string;
  projectName: string;
  sourceDbType: string;
  targetDbType: string;
  scanMode: ChaosScanMode;
  sampleLimit: number;
  scannedJobs: number;
  scannedTables: number;
  scannedColumns: number;
  scannedRows: number;
  executedSqlBatches: number;
  totalRisks: number;
  highRiskCount: number;
  mediumRiskCount: number;
  elapsedMs: number;
  riskTypeCounts: Record<string, number>;
  risks: ChaosRiskItem[];
  warnings: ChaosScanWarning[];
}

export interface WidenDdlItemReq {
  targetTable: string;
  targetColumn: string;
  targetSchema?: string;
  recommendedLength?: number;
  measuredLength?: number;
  recommendedPrecision?: number;
  recommendedScale?: number;
  canonicalType?: string;
  charUsed?: string;
}

export interface WidenDdlReq {
  items: WidenDdlItemReq[];
}

export interface WidenDdlStatement {
  targetSchema?: string;
  targetTable: string;
  targetColumn: string;
  currentType?: string;
  targetType: string;
  recommendedLength: number;
  alterSql: string;
}

export interface WidenDdlReport {
  projectId: string;
  targetDialect: string;
  statementCount: number;
  statements: WidenDdlStatement[];
  combinedSql: string;
}

export interface QuickFixItem {
  jobId: string;
  targetTable: string;
  targetColumn: string;
  action: ChaosQuickFixAction;
}

export interface ApplyFixesReq {
  fixes: QuickFixItem[];
}

export interface JobFixOutcome {
  jobId: string;
  jobCode?: string;
  jobName: string;
  newVersion?: number;
  appliedCount: number;
  skippedCount: number;
}

export interface ApplyFixesResult {
  projectId: string;
  updatedJobs: number;
  appliedFixes: number;
  skippedFixes: number;
  jobOutcomes: JobFixOutcome[];
  errors: string[];
}

export const chaosScanApi = {
  runChaosScan: (projectId: string, req?: ChaosScanReq) =>
    unwrap<ChaosScanReport>(
      http.post(`/projects/${projectId}/chaos-scan`, req || {}, HEAVY_TIMEOUT)
    ),

  generateWidenDdl: (projectId: string, req: WidenDdlReq) =>
    unwrap<WidenDdlReport>(
      http.post(`/projects/${projectId}/chaos-scan/generate-ddl`, req)
    ),

  applyFixes: async (projectId: string, req: ApplyFixesReq) => {
    const res = await unwrap<ApplyFixesResult>(
      http.post(`/projects/${projectId}/chaos-scan/apply-fixes`, req, HEAVY_TIMEOUT)
    );
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
};
