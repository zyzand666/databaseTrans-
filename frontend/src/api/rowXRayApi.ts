import { http, unwrap } from './client';

export type RowXRayLookupBy = 'SOURCE_PK' | 'TARGET_PK';

export type RowXRayFieldStatus =
  | 'MATCH'
  | 'MISMATCH'
  | 'TARGET_MISSING'
  | 'SOURCE_MISSING'
  | 'DYNAMIC_SEQ';

export type RowXRayOverallStatus =
  | 'MATCH'
  | 'MISMATCH'
  | 'TARGET_MISSING'
  | 'SOURCE_MISSING'
  | 'BOTH_MISSING'
  | 'ROUTE_SKIPPED';

export interface RowXRayTraceRequest {
  jobId?: string;
  targetTable?: string;
  lookupBy: RowXRayLookupBy;
  pkValue: string;
  pkColumn?: string;
}

export interface RowXRayTargetOption {
  jobId: string;
  jobCode: string;
  jobName: string;
  enabled: boolean;
  sourceMode: string;
  sourceSchema?: string | null;
  sourceTable?: string | null;
  sourceAlias?: string | null;
  sourcePkColumns: string[];
  targetId: string;
  targetSchema?: string | null;
  targetTable: string;
  targetPkColumn?: string | null;
  pkStrategyMode: string;
  idMappingEnabled: boolean;
  idMappingDomain?: string | null;
  hasRouteCondition: boolean;
  routeCondition?: string | null;
  rowExplodeEnabled: boolean;
  fieldCount: number;
}

export interface RowXRayBatchSummary {
  batchId: string;
  batchNo: string;
  status: string;
  totalRead?: number | null;
  totalWrite?: number | null;
  totalDirty?: number | null;
  startTime?: string | null;
  endTime?: string | null;
}

export interface RowXRayTargetsResult {
  projectId: string;
  projectName: string;
  sourceSchema?: string | null;
  targetSchema?: string | null;
  idMapAvailable: boolean;
  idMapDomains: string[];
  targets: RowXRayTargetOption[];
  recentBatches: RowXRayBatchSummary[];
}

export interface RowXRayIdMappingTrace {
  enabled: boolean;
  storeAvailable: boolean;
  domain?: string | null;
  oldKey?: string | null;
  newKey?: string | null;
  hit: boolean;
}

export interface RowXRayTraceSummary {
  totalFields: number;
  matchCount: number;
  mismatchCount: number;
  dynamicCount: number;
  missingCount: number;
  truncatedCount: number;
  dirtyHistoryCount: number;
}

export interface RowXRayTransformStep {
  op: string;
  detail?: string | null;
  before?: string | null;
  after?: string | null;
  changed: boolean;
}

export interface RowXRayFieldTraceItem {
  targetCol: string;
  targetType?: string | null;
  mode: string;
  sourceCol?: string | null;
  dictCode?: string | null;
  dictHit?: boolean | null;
  dictDefaultUsed: boolean;
  expr?: string | null;
  constVal?: string | null;
  defaultVal?: string | null;
  rawValue?: string | null;
  transformSteps: RowXRayTransformStep[];
  expectedValue?: string | null;
  actualValue?: string | null;
  truncated: boolean;
  dynamicKind?: string | null;
  evalError?: string | null;
  status: RowXRayFieldStatus;
  diffNote?: string | null;
}

export interface RowXRayDirtyHistoryItem {
  id: string;
  batchId: string;
  batchNo?: string | null;
  targetTable?: string | null;
  sourcePk?: string | null;
  stage?: string | null;
  errorType?: string | null;
  errorMsg?: string | null;
  fixStatus?: string | null;
  fixedRowJson?: string | null;
  createdAt?: string | null;
}

export interface RowXRayResult {
  projectId: string;
  jobId: string;
  jobCode: string;
  jobName: string;
  lookupBy: RowXRayLookupBy;
  lookupPkValue: string;
  sourceMode: string;
  sourceSchema?: string | null;
  sourceTable?: string | null;
  sourcePkCol?: string | null;
  sourcePkValue?: string | null;
  sourceFound: boolean;
  sourceWhereClause?: string | null;
  sourceWhereFiltered: boolean;
  targetId: string;
  targetSchema?: string | null;
  targetTable: string;
  targetPkCol?: string | null;
  targetPkValue?: string | null;
  targetFound: boolean;
  pkStrategyMode: string;
  pkResolutionMode?: string | null;
  routeCondition?: string | null;
  routeMatched: boolean;
  explodedCount?: number | null;
  extraTargetRowsCount: number;
  idMapping?: RowXRayIdMappingTrace | null;
  contextVars?: Record<string, unknown> | null;
  overallStatus: RowXRayOverallStatus;
  summary: RowXRayTraceSummary;
  fields: RowXRayFieldTraceItem[];
  sourceRow?: Record<string, unknown> | null;
  targetRow?: Record<string, unknown> | null;
  dirtyRecords: RowXRayDirtyHistoryItem[];
  warnings: string[];
  elapsedMs: number;
}

export const rowXRayApi = {
  listTargets: (projectId: string) =>
    unwrap<RowXRayTargetsResult>(http.get(`/projects/${projectId}/row-xray/targets`)),

  trace: (projectId: string, req: RowXRayTraceRequest) =>
    unwrap<RowXRayResult>(http.post(`/projects/${projectId}/row-xray/trace`, req)),
};
