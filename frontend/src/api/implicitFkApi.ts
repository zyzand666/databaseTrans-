import { HEAVY_TIMEOUT, http, invalidateApiCache, unwrap } from './client';

export interface ImplicitFkDiscoverReq {
  sampleSize?: number;
  minConfidence?: number;
  onlyMappedTables?: boolean;
  forceRefresh?: boolean;
}

export interface ImplicitFkRelation {
  relationKey: string;
  childTable: string;
  childTableComment?: string;
  childColumn: string;
  childColumnComment?: string;
  childCanonicalType?: string;
  parentTable: string;
  parentTableComment?: string;
  parentColumn: string;
  parentColumnComment?: string;
  parentCanonicalType?: string;
  parentPrimaryKey: boolean;
  physicalFk: boolean;
  selfReference: boolean;
  namingScore: number;
  inclusionRatio: number;
  orphanRatio: number;
  confidence: number;
  sampleChildDistinct: number;
  sampleParentDistinct: number;
  matchedSampleCount: number;
  orphanSampleCount: number;
  sampleOrphanValues: string[];
  matchReason?: string;
  childJobId?: string;
  childJobCode?: string;
  childJobName?: string;
  parentJobId?: string;
  parentJobCode?: string;
  parentJobName?: string;
  alreadyInDag: boolean;
  wouldCreateCycle: boolean;
  canApplyDep: boolean;
  recommendedIdLookupExpr: string;
}

export interface ImplicitFkDiscoverResp {
  projectId: string;
  sourceSchema?: string;
  sourceDbType?: string;
  onlyMappedTables: boolean;
  sampleSize: number;
  minConfidence: number;
  fromCache: boolean;
  tableListTruncated: boolean;
  totalTablesScanned: number;
  phase1CandidateCount: number;
  tablesSampledCount: number;
  samplingQueryCount: number;
  inVerificationQueryCount: number;
  discoveredCount: number;
  actionableDepCount: number;
  alreadyInDagCount: number;
  orphanRiskCount: number;
  physicalFkCount: number;
  elapsedMs: number;
  relations: ImplicitFkRelation[];
}

export interface ImplicitFkDepEdge {
  childJobCode: string;
  parentJobCode: string;
}

export interface ImplicitFkAppliedEdgeResult {
  childJobCode?: string;
  parentJobCode?: string;
  childJobName?: string;
  parentJobName?: string;
  status: 'APPLIED' | 'SKIPPED' | 'REJECTED';
  reason: string;
}

export interface ImplicitFkApplyDepsResp {
  appliedCount: number;
  skippedCount: number;
  rejectedCount: number;
  applied: ImplicitFkAppliedEdgeResult[];
  skipped: ImplicitFkAppliedEdgeResult[];
  rejected: ImplicitFkAppliedEdgeResult[];
}

export interface OrphanScanReq {
  childTable: string;
  childColumn: string;
  parentTable: string;
  parentColumn: string;
  sampleLimit?: number;
}

export interface OrphanSampleRow {
  fkValue: string;
  primaryKeys: Record<string, string>;
}

export interface OrphanScanResp {
  childTable: string;
  childColumn: string;
  parentTable: string;
  parentColumn: string;
  sampleLimit: number;
  orphanRowCount: number;
  distinctOrphanKeyCount: number;
  countExact: boolean;
  countCapped: boolean;
  estimatedChildRows?: number;
  primaryKeyColumns: string[];
  samples: OrphanSampleRow[];
  sampleSql: string;
  elapsedMs: number;
}

export const implicitFkApi = {
  discover: (projectId: string, req: ImplicitFkDiscoverReq = {}) =>
    unwrap<ImplicitFkDiscoverResp>(
      http.post(`/projects/${projectId}/implicit-fk/discover`, req, HEAVY_TIMEOUT)
    ),

  applyDeps: async (projectId: string, edges: ImplicitFkDepEdge[]) => {
    const res = await unwrap<ImplicitFkApplyDepsResp>(
      http.post(`/projects/${projectId}/implicit-fk/apply-deps`, { edges })
    );
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },

  scanOrphans: (projectId: string, req: OrphanScanReq) =>
    unwrap<OrphanScanResp>(
      http.post(`/projects/${projectId}/implicit-fk/orphans`, req, HEAVY_TIMEOUT)
    ),
};
