export interface ApiResult<T> {
  code: number;
  message: string;
  data: T;
  timestamp: number;
}

export interface DialectDescriptor {
  dbType: string;
  displayName: string;
  defaultPort: number;
  defaultDriverClass: string;
  jdbcUrlTemplate: string;
  builtInDriver: boolean;
}

export interface ExternalDriverInfo {
  jarName: string;
  driverClasses: string[];
}

export interface DriverListPayload {
  dialects: DialectDescriptor[];
  externalDrivers: ExternalDriverInfo[];
  driversDir: string;
}

export interface MigDatasource {
  id: string;
  name: string;
  role: 'SOURCE' | 'TARGET' | 'BOTH';
  dbType: string;
  host?: string;
  port?: number;
  databaseName?: string;
  defaultSchema?: string;
  jdbcUrl: string;
  driverClass?: string;
  driverJar?: string;
  username: string;
  passwordEnc?: string;
  password?: string;
  extParamsJson?: string;
  lastTestStatus?: 'SUCCESS' | 'FAILED';
  lastTestTime?: string;
  remark?: string;
  createdAt?: string;
  updatedAt?: string;
}

export interface TestConnectionResult {
  success: boolean;
  databaseProduct?: string;
  databaseVersion?: string;
  dbProduct?: string;
  dbVersion?: string;
  elapsedMs: number;
  message: string;
}

export interface TableSummary {
  schema: string;
  tableName: string;
  comment?: string;
  estimatedRows?: number;
}

export interface ColumnMeta {
  name: string;
  nativeType: string;
  canonicalType: string;
  length: number;
  precision: number;
  scale: number;
  nullable: boolean;
  primaryKey: boolean;
  autoIncrement: boolean;
  defaultValue?: string;
  comment?: string;
  charUsed?: string;
}

export interface TableMeta {
  schema: string;
  tableName: string;
  comment?: string;
  columns: ColumnMeta[];
  primaryKeys: string[];
}

export interface RiskItem {
  level: 'WARN' | 'INFO' | 'ERROR';
  tableName: string;
  columnName: string;
  message: string;
}

export interface PrecheckReport {
  sourceTableCount: number;
  targetTableCount: number;
  risks: RiskItem[];
}

export type ModuleColorTone = 'indigo' | 'blue' | 'green' | 'amber' | 'violet' | 'rose';

export interface MigBusinessModule {
  id: string;
  moduleCode: string;
  name: string;
  owner?: string;
  colorTone?: ModuleColorTone | string;
  sortOrder?: number;
  defaultSourceDsId?: string | null;
  defaultSourceSchema?: string | null;
  defaultTargetDsId?: string | null;
  defaultTargetSchema?: string | null;
  remark?: string;
  createdAt?: string;
  updatedAt?: string;
  // aggregated stats from GET /api/modules
  batchCount?: number;
  completedBatchCount?: number;
  runningBatchCount?: number;
  warningBatchCount?: number;
  totalJobs?: number;
  enabledJobs?: number;
  completedJobs?: number;
  progressPct?: number;
  maxSortOrder?: number;
  defaultSourceDsName?: string;
  defaultSourceDbType?: string;
  defaultTargetDsName?: string;
  defaultTargetDbType?: string;
}

export interface BusinessModuleSummaryPayload {
  modules: MigBusinessModule[];
  ungroupedCount: number;
}

export interface OverviewModuleMeta {
  id: string;
  moduleCode: string;
  name: string;
  owner?: string;
  colorTone?: string;
  sortOrder?: number;
  remark?: string;
  mappedSourceTables?: number;
  mappedTargetTables?: number;
}

export interface MigProject {
  id: string;
  projectCode: string;
  name: string;
  moduleId?: string | null;
  sortOrder?: number;
  sourceDsId: string;
  sourceSchema: string;
  targetDsId: string;
  targetSchema: string;
  globalConfigJson?: string;
  status: string;
  remark?: string;
  createdAt?: string;
  updatedAt?: string;
}

export type MigrationProject = MigProject;

export interface DeletedProjectVo {
  id: string;
  projectCode: string;
  name: string;
  sourceDsId?: string;
  sourceSchema?: string;
  targetDsId?: string;
  targetSchema?: string;
  status?: string;
  remark?: string;
  deletedAt?: string;
  jobCount: number;
}

export interface MigDictItem {
  id?: string;
  groupId?: string;
  sourceVal: string;
  targetVal: string;
  sortOrder?: number;
  remark?: string;
}

export interface DictGroupVo {
  id?: string;
  projectId?: string | null;
  dictCode?: string;
  dictName: string;
  remark?: string;
  items: MigDictItem[];
}

export interface DictPageResult {
  records: DictGroupVo[];
  total: number;
  page: number;
  pageSize: number;
}

export interface MigPreimportJob {
  id: string;
  projectId: string;
  datasourceId: string;
  importType: 'BYPASS' | 'ORACLE_IMPDP_LOCAL' | 'ORACLE_IMPDP_SSH';
  filePath?: string;
  targetSchema: string;
  paramsJson?: string;
  renderedCmd?: string;
  status: string;
  logFilePath?: string;
  errorMsg?: string;
  startTime?: string;
  endTime?: string;
  createdAt?: string;
}

export interface MappingJobDsl {
  jobCode?: string;
  jobName?: string;
  dependsOn: string[];
  source: {
    mode: 'SINGLE' | 'JOIN' | 'UNION' | 'CUSTOM_SQL';
    baseTable?: {
      alias: string;
      schema?: string;
      table: string;
      pkColumns?: string[];
    };
    joins?: Array<{
      type: 'LEFT_JOIN' | 'INNER_JOIN' | 'RIGHT_JOIN';
      alias: string;
      schema?: string;
      table: string;
      on: string;
    }>;
    unionSources?: Array<{
      schema?: string;
      table: string;
      selectColumns?: string[];
      whereClause?: string;
    }>;
    unionColumns?: UnionColumnSpec[];
    customSql?: string;
    whereClause?: string;
    splitConfig: {
      strategy: 'AUTO' | 'ORACLE_ROWID' | 'PK_RANGE' | 'SINGLE_STREAM';
      splitTableAlias?: string;
      splitColumn?: string;
      shardCount: number;
    };
    incremental?: {
      enabled: boolean;
      watermarkColumn?: string;
      watermarkType?: 'TIMESTAMP' | 'NUMBER' | 'STRING';
      initialValue?: string;
    };
  };
  contextVars: Array<{
    name: string;
    expr: string;
  }>;
  idMappingOutput?: {
    enabled: boolean;
    domain: string;
    oldKeyExpr: string;
    newKeyExpr: string;
  };
  targets: TargetTableSpec[];
  runtimePolicy: {
    maxDirtyRows: number;
    maxDirtyRatio: number;
    stripNul: boolean;
    parallelShards: number;
    fetchSize: number;
  };
}

export interface UnionCellSpec {
  kind: 'COLUMN' | 'NULL' | 'CONST';
  value?: string;
}

export interface UnionColumnSpec {
  outputAlias: string;
  canonicalType?: string;
  autoCast?: boolean;
  cells: UnionCellSpec[];
}

export interface UnionAlignTableInput {
  tableName: string;
  columns: ColumnMeta[];
}

export interface UnionAlignRequest {
  tables: UnionAlignTableInput[];
  targetTableName?: string;
  targetColumns?: ColumnMeta[];
}

export interface UnionAlignRow {
  outputAlias: string;
  included: boolean;
  matchKind: 'exact' | 'fuzzy' | 'partial' | 'conflict';
  confidence?: number | null;
  reason?: string;
  confirmed: boolean;
  canonicalType?: string;
  hasTypeConflict: boolean;
  autoCast: boolean;
  targetCol?: string | null;
  targetRequired: boolean;
  cells: UnionCellSpec[];
}

export interface UnionAlignResult {
  rows: UnionAlignRow[];
  missingRequiredTargetCols: string[];
  missingOptionalTargetCols: string[];
  suggestedOriginCol?: string | null;
}

export type CleanSqlPhase = 'PRE' | 'POST';

export interface PostSqlSpec {
  id: string;
  name: string;
  phase?: CleanSqlPhase;
  enabled: boolean;
  sql: string;
  onError: 'FAIL_JOB' | 'WARN_CONTINUE';
  runWhenZeroRows: boolean;
  timeoutSec: number;
}

export interface PostSqlExecItem {
  id?: string;
  name: string;
  phase?: CleanSqlPhase;
  targetTable: string;
  statementType?: string;
  status: 'SUCCESS' | 'FAILED' | 'WARN_FAILED' | 'SKIPPED';
  affectedRows: number;
  elapsedMs: number;
  message?: string;
  sqlPreview?: string;
}

export interface PostSqlValidateResult {
  valid: boolean;
  statementType?: string;
  error?: string;
  warnings: string[];
  renderedSql?: string;
  explainChecked?: boolean;
  explainError?: string;
}

export interface PostSqlRunResult {
  success: boolean;
  statementType?: string;
  affectedRows: number;
  elapsedMs: number;
  renderedSql?: string;
  error?: string;
  warnings: string[];
}

export interface TargetTableSpec {
  targetId: string;
  schema?: string;
  table: string;
  pkStrategy: {
    mode: 'KEEP_SOURCE' | 'ALLOC_AUTO_INC' | 'EXPR';
    pkColumn?: string;
    sequenceName?: string;
    autoSyncSeq: boolean;
  };
  writeStrategy: {
    writeMode: 'AUTO' | 'COPY' | 'JDBC_BATCH' | 'UPSERT' | 'SKIP_DUPLICATE';
    preCleanMode: 'NONE' | 'TRUNCATE';
    batchSize: number;
  };
  routeCondition?: string;
  rowExplode?: {
    enabled: boolean;
    mode: 'COLUMNS' | 'SPLIT_STR';
    sourceCols: string[];
    delimiter: string;
    itemAlias: string;
    skipEmpty: boolean;
  };
  fieldMappings: FieldMappingSpec[];
  postSqls?: PostSqlSpec[];
}

export type FieldReviewStatus = 'CONFIRMED' | 'PENDING' | 'AI_DRAFT';

export interface FieldMappingSpec {
  targetCol: string;
  mode: 'DIRECT' | 'CONST' | 'DICT' | 'TRANSFORM' | 'EXPR';
  sourceCol?: string;
  constVal?: string;
  dictCode?: string;
  transforms?: string[];
  expr?: string;
  defaultVal?: string;
  onExceedLen?: 'ERROR' | 'TRUNCATE';
  reviewStatus?: FieldReviewStatus;
  remark?: string;
  remarkUpdatedAt?: string;
}

export interface MigMappingJob {
  id: string;
  projectId: string;
  jobCode: string;
  jobName: string;
  mappingType: 'ONE_TO_ONE' | 'N_TO_ONE' | 'ONE_TO_N' | 'M_TO_N';
  enabled: number;
  dslJson?: string;
  dependsOnJson?: string;
  uiLayoutJson?: string;
  version: number;
  createdAt?: string;
  updatedAt?: string;
  sourceSummary?: string;
  targetTables?: string[];
  writeModeSummary?: string;
  preCleanModeSummary?: string;
  incrementalEnabled?: boolean;
  lastRunStatus?: string;
  lastWriteRows?: number;
  mappedFieldCount?: number;
  configStatus?: 'READY' | 'NEED_FIELDS' | 'NEED_TARGET';
  pendingReviewFieldCount?: number;
  remarkedFieldCount?: number;
  preSqlCount?: number;
  postSqlCount?: number;
}

export type MappingJob = MigMappingJob;

export interface ProjectPageResult {
  records: MigProject[];
  total: number;
  page: number;
  pageSize: number;
}

export interface JobPageResult {
  records: MigMappingJob[];
  total: number;
  page: number;
  pageSize: number;
  totalAll: number;
  enabledAll: number;
}

export interface TruncateTargetHit {
  jobName: string;
  tableName: string;
}

export interface MigMappingSnapshot {
  id: string;
  jobId: string;
  version: number;
  dslJson: string;
  changeNote?: string;
  createdBy?: string;
  createdAt?: string;
}

export interface LookupDiagnosticsItem {
  side: 'TARGET' | 'SOURCE';
  totalRequests: number;
  cacheHits: number;
  preloadHits: number;
  offHeapPreloadHits?: number;
  batchSqlCount: number;
  batchPrefetchedKeys: number;
  pointSqlCount: number;
  preloadedTables: string[];
  offHeapPreloadedTables?: string[];
  avgQueryMs: number;
  maxQueryMs: number;
  totalQueryMs: number;
  slowQueryCount: number;
  errorCount: number;
  warnings: string[];
}

export interface DryRunResult {
  sampleSql: string;
  sourceColumns: string[];
  sourceRows: Record<string, unknown>[];
  targets: Record<
    string,
    {
      targetId: string;
      tableName: string;
      columns: string[];
      previewRows: Record<string, unknown>[];
      previewRowsBySourceRow?: Record<string, Record<string, unknown>[]>;
      skippedSourceRows?: number[];
      skippedCount: number;
    }
  >;
  errors: Array<{
    rowIndex: number;
    targetId?: string;
    columnName?: string;
    source?: string;
    message: string;
  }>;
  sandboxWriteExecuted?: boolean;
  sandboxRolledBack?: boolean;
  sandboxWriteOkCount?: number;
  sandboxWriteFailCount?: number;
  sandboxSkippedDuplicateCount?: number;
  sandboxErrors?: Array<{
    rowIndex: number;
    targetId?: string;
    columnName?: string;
    source?: string;
    message: string;
  }>;
  lookupDiagnostics?: LookupDiagnosticsItem[];
}

export interface SourceProfileValueFreq {
  value: string;
  count: number;
  ratio: number;
}

export interface SourceColumnProfile {
  colName: string;
  totalRows: number;
  nonNullCount: number;
  nullCount: number;
  nullRatio: number;
  emptyStringCount: number;
  maxCharLen: number;
  maxUtf8Bytes: number;
  hasNulChar: boolean;
  hasNewline: boolean;
  hasLeadingOrTrailingSpace: boolean;
  hasMixedDateFormats: boolean;
  distinctCount: number;
  distinctCapped: boolean;
  dictCandidate: boolean;
  topValues: SourceProfileValueFreq[];
  suggestedTransforms: string[];
  sensitivePatterns?: Array<{
    kind: string;
    label: string;
    matchCount: number;
    ratio: number;
    suggestedTransform?: string;
  }>;
}

export interface ServerLintIssue {
  severity: 'ERROR' | 'WARN' | string;
  code: string;
  targetTable?: string;
  targetCol?: string;
  sourceCol?: string;
  message: string;
  suggestion?: string;
  missingDomain?: string;
  missingDependsOnJobId?: string;
}

export interface ServerLintResult {
  passed: boolean;
  errorCount: number;
  warnCount: number;
  totalIssueCount?: number;
  truncated?: boolean;
  issues: ServerLintIssue[];
}

export interface WidenDdlSuggestionItem {
  targetTable: string;
  targetCol: string;
  currentType: string;
  suggestedType: string;
  measuredLen: number;
  currentCap: number;
  charUsed?: string;
  alterSql: string;
}

export interface WidenDdlResult {
  dialect: string;
  items: WidenDdlSuggestionItem[];
  combinedSql: string;
}

export interface SourceProfileResult {
  sampleSql: string;
  sampledRows: number;
  elapsedMs: number;
  columns: Record<string, SourceColumnProfile>;
  columnList: SourceColumnProfile[];
}

export interface AutoMatchPairResult {
  sourceCol: string;
  targetCol: string;
  reason: string;
  score?: number;
  detail?: string;
  memoryHits?: number;
  suggestedMode?: FieldMappingSpec['mode'];
  suggestedDictCode?: string;
  suggestedTransforms?: string[];
  suggestedExpr?: string;
  suggestedConstVal?: string;
  suggestedDefaultVal?: string;
  suggestedOnExceedLen?: 'ERROR' | 'TRUNCATE';
}

export interface MemoryRecipeVo {
  targetCol: string;
  sourceCol?: string;
  mode: FieldMappingSpec['mode'];
  dictCode?: string;
  expr?: string;
  constVal?: string;
  defaultVal?: string;
  transforms: string[];
  onExceedLen?: 'ERROR' | 'TRUNCATE';
  hits: number;
}

export interface ProjectMappingMemoryVo {
  analyzedJobs: number;
  templates: MemoryRecipeVo[];
}

export interface RecentDirtySampleItem {
  id: string;
  targetTable?: string;
  stage?: string;
  errorType?: string;
  errorMsg?: string;
  sourceRow?: Record<string, unknown>;
}

export interface RecentDirtySamplesVo {
  batchId?: string;
  jobRunId?: string;
  totalDirtyRows: number;
  errorTypeCounts: Record<string, number>;
  samples: RecentDirtySampleItem[];
}

export interface MigExecBatch {
  id: string;
  projectId: string;
  batchNo: string;
  triggerType: string;
  status: string;
  totalJobs: number;
  finishedJobs: number;
  totalRead: number;
  totalWrite: number;
  totalDirty: number;
  idmapDir?: string;
  startTime?: string;
  endTime?: string;
  createdAt?: string;
}

export interface MigExecJobRun {
  id: string;
  batchId: string;
  jobId: string;
  jobCode: string;
  status: string;
  totalShards: number;
  finishedShards: number;
  readRows: number;
  writeRows: number;
  dirtyRows: number;
  avgTps: number;
  seqSyncStatus?: string;
  postSqlStatus?: string;
  postSqlReportJson?: string;
  profileJson?: string | null;
  errorMsg?: string;
  startTime?: string;
  endTime?: string;
}

export interface MigExecShard {
  id: string;
  batchId: string;
  jobRunId: string;
  shardIndex: number;
  splitStrategy: string;
  splitRangeJson: string;
  status: string;
  readRows: number;
  writeRows: number;
  dirtyRows: number;
  retryCount: number;
  profileJson?: string | null;
  errorMsg?: string;
  startTime?: string;
  endTime?: string;
}

export interface LiveBatchMetrics {
  batchId: string;
  batchNo: string;
  status: string;
  totalJobs: number;
  finishedJobs: number;
  totalRead: number;
  totalWrite: number;
  totalDirty: number;
  currentTps: number;
  heapUsedMb: number;
  heapMaxMb: number;
  jobRunProfiles?: Record<string, unknown>;
}

export interface BatchDetailPayload {
  batch: MigExecBatch;
  jobRuns: MigExecJobRun[];
  shardsByJobRun: Record<string, MigExecShard[]>;
  liveMetrics: LiveBatchMetrics;
}

export interface MigDirtyRecord {
  id: string;
  batchId: string;
  jobRunId: string;
  shardId: string;
  targetTable: string;
  sourcePk?: string;
  sourceRowJson: string;
  transformedRowJson?: string;
  stage: string;
  errorType: string;
  errorMsg: string;
  fixStatus: 'UNFIXED' | 'FIXED_RETRY_OK' | 'IGNORED';
  fixedRowJson?: string;
  createdAt?: string;
}

export interface DirtyPageResult {
  records: MigDirtyRecord[];
  total: number;
  page: number;
  pageSize: number;
}

export interface MigVerifyReport {
  id: string;
  batchId: string;
  jobRunId: string;
  targetTable: string;
  verifyType: string;
  columnName?: string;
  sourceVal: string;
  targetVal: string;
  diffVal: string;
  passed: number;
  detailJson?: string;
  verifiedAt?: string;
}

export interface MigAuditLog {
  id: string;
  clientIp: string;
  operatorName?: string;
  module: string;
  action: string;
  resourceName?: string;
  projectId?: string;
  detailText?: string;
  status: string;
  errorMsg?: string;
  createdAt?: string;
}

export interface AuditPageResult {
  records: MigAuditLog[];
  total: number;
  page: number;
  pageSize: number;
}

export interface AuditOperatorEntry {
  ip: string;
  name: string;
  builtIn: boolean;
}

export interface AuditOperatorDirectoryView {
  entries: AuditOperatorEntry[];
  totalCount: number;
  builtInCount: number;
  customized: boolean;
}

export interface AuditOperatorImportResult {
  parsedCount: number;
  addedCount: number;
  updatedCount: number;
  skippedLines: string[];
  directory: AuditOperatorDirectoryView;
}

export interface MigJobWatermark {
  id: string;
  projectId: string;
  jobId: string;
  jobCode: string;
  watermarkCol: string;
  watermarkType: string;
  watermarkVal?: string;
  lastBatchId?: string;
  updatedAt?: string;
}

export interface TableCandidate {
  tableName: string;
  comment?: string;
  score: number;
  reason: string;
  detail?: string;
}

export interface BatchPreviewItem {
  sourceTable: string;
  sourceComment?: string;
  estimatedRows?: number;
  matchedTargetTable?: string;
  matchReason:
    | 'EXACT'
    | 'PREFIX_NORM'
    | 'COMMENT_EXACT'
    | 'COMBINED'
    | 'COMMENT_FUZZY'
    | 'NAME_FUZZY'
    | 'UNMATCHED';
  matchScore?: number;
  matchDetail?: string;
  candidates?: TableCandidate[];
  alreadyMapped: boolean;
  ignored?: boolean;
}

export interface BatchPreviewResult {
  items: BatchPreviewItem[];
  targetTables: TableSummary[];
}

export interface BatchGenerateResult {
  createdCount: number;
  skippedCount: number;
  failedCount: number;
  emptyFieldCount?: number;
  noTargetCount?: number;
  createdJobCodes: string[];
  errors: string[];
  warnings?: string[];
}

export interface DatasourceCacheRefreshResult {
  datasourceId?: string;
  datasourceName: string;
  evictedMetadataCount: number;
  evictedDerivedProjects: number;
  refreshedAt: string;
}

export interface DdlTablePreview {
  sourceTable: string;
  targetTable: string;
  targetExists: boolean;
  columnCount: number;
  indexCount: number;
  createTableDdl: string;
  commentDdls: string[];
  createIndexDdls: string[];
  warnings?: string[];
}

export interface DdlSequenceSummary {
  sequenceName: string;
  lastNumber: string;
  incrementBy: string;
  targetExists: boolean;
}

export interface DdlSequencePreview {
  sourceSequence: string;
  targetSequence: string;
  targetExists: boolean;
  incrementBy: string;
  lastNumber: string;
  minValue?: string;
  maxValue?: string;
  cacheSize: number;
  cycle: boolean;
  createSequenceDdl: string;
}

export interface DdlExecEntry {
  sourceTable: string;
  targetTable: string;
  ddlType: string;
  sql: string;
  status: 'SUCCESS' | 'FAILED';
  errorMsg?: string;
}

export interface DdlExecuteResult {
  succeeded: number;
  failed: number;
  details: DdlExecEntry[];
}

export interface MigDdlHistory {
  id: string;
  projectId: string;
  sourceTable?: string;
  targetTable?: string;
  ddlType: string;
  ddlSql: string;
  status: string;
  errorMsg?: string;
  clientIp?: string;
  executedAt?: string;
}

export type TableSequenceValueMode = 'LAST_USED' | 'NEXT_VALUE';

export interface TableSequenceConfig {
  enabled: boolean;
  schema?: string;
  tableName?: string;
  codeColumn?: string;
  valueColumn?: string;
  prefixColumn?: string;
  lengthColumn?: string;
  valueMode: TableSequenceValueMode;
  autoSync: boolean;
}

export interface TableSequenceEntry {
  code: string;
  currentValue: number | string | null;
  nextPreview: number | string;
  currentValueNull?: boolean;
  prefix?: string;
  codeLength?: number | null;
  formattedNextPreview?: string;
}

export interface TableSequencePreviewRes {
  valid: boolean;
  message: string;
  resolvedSchema?: string;
  tableName?: string;
  codeColumn?: string;
  valueColumn?: string;
  prefixColumn?: string;
  lengthColumn?: string;
  valueMode?: TableSequenceValueMode;
  totalCount: number;
  invalidRowCount?: number;
  truncated: boolean;
  entries: TableSequenceEntry[];
}

export type BrandBadgeTone = 'indigo' | 'zinc' | 'blue' | 'green' | 'amber' | 'red' | 'purple';

export interface SystemBranding {
  projectName: string;
  subtitle: string;
  logoMark: string;
  badgeTone: BrandBadgeTone;
  displayProjectName: string;
  displaySubtitle: string;
  displayLogoMark: string;
  customized: boolean;
}

export interface PoolSummary {
  poolCount: number;
  dynamicPoolCount: number;
  configuredDatasourceCount?: number;
  activeConnections: number;
  idleConnections: number;
  totalConnections: number;
  maxPoolSize: number;
  threadsAwaitingConnection: number;
}

export interface ConnectionPoolItem {
  kind: 'CONTROL_PLANE' | 'DATASOURCE';
  datasourceId?: string;
  name: string;
  role?: string;
  dbType: string;
  host?: string;
  port?: number;
  schema?: string;
  storageType?: string;
  initialized: boolean;
  poolName?: string;
  activeConnections: number;
  idleConnections: number;
  totalConnections: number;
  maxPoolSize: number;
  minIdle: number;
  threadsAwaitingConnection: number;
  connectionTimeoutMs?: number;
  idleTimeoutMs?: number;
  maxLifetimeMs?: number;
  sshEnabled?: boolean;
  sshAlive?: boolean;
}

export interface ConnectionPoolsSnapshot {
  capturedAt: number;
  summary: PoolSummary;
  controlPlane: ConnectionPoolItem;
  datasources: ConnectionPoolItem[];
}

export interface SystemInfo {
  appName: string;
  version: string;
  javaVersion: string;
  workDir: string;
  driversDir: string;
  dialectCount: number;
  datasourceCount: number;
  projectCount: number;
  jobCount: number;
  batchCount: number;
  heapUsedMb: number;
  heapMaxMb: number;
  metaStoreType?: string;
  metaStoreDbType?: string;
  metaStoreSchema?: string;
  metaStoreTablePrefix?: string;
  branding?: SystemBranding;
  poolSummary?: PoolSummary;
}

export interface MetaStoreConfig {
  storageType: 'EMBEDDED_H2' | 'EXTERNAL_DB';
  dbType: string;
  host?: string;
  port?: number;
  databaseName?: string;
  schema?: string;
  jdbcUrl?: string;
  driverClass?: string;
  driverJar?: string;
  username?: string;
  password?: string;
  extParamsJson?: string;
  tablePrefix?: string;
  updatedAt?: string;
}

export interface MetaStoreTableStat {
  tableName: string;
  label: string;
  rowCount: number;
  exists: boolean;
}

export interface MetaStoreStatus {
  currentConfig: MetaStoreConfig;
  configFilePath: string;
  tablePrefix: string;
  tables: MetaStoreTableStat[];
  totalRows: number;
}

export interface MetaStoreSwitchReq {
  storageType: 'EMBEDDED_H2' | 'EXTERNAL_DB';
  copyFromDatasourceId?: string;
  dbType?: string;
  host?: string;
  port?: number;
  databaseName?: string;
  schema?: string;
  jdbcUrl?: string;
  driverClass?: string;
  driverJar?: string;
  username?: string;
  password?: string;
  extParamsJson?: string;
  migrateData?: boolean;
  overwriteTarget?: boolean;
  switchImmediately?: boolean;
}

export interface MetaStoreSwitchResult {
  switched: boolean;
  targetDbType: string;
  targetSchema?: string;
  targetJdbcUrl: string;
  createdTables: number;
  totalMigratedRows: number;
  tableDetails: Array<{
    tableName: string;
    label: string;
    sourceRows: number;
    migratedRows: number;
    targetRows: number;
  }>;
}

export interface MetaStoreDdlVo {
  dbType: string;
  schema?: string;
  tablePrefix: string;
  tableCount: number;
  fileName: string;
  sql: string;
}

export interface MetaBackupConfig {
  enabled: boolean;
  intervalMinutes: number;
  maxRetainCount: number;
  backupOnChange: boolean;
  changeDebounceSeconds: number;
  backupDir: string;
  updatedAt?: string;
}

export interface MetaBackupSummary {
  datasourceCount: number;
  businessModuleCount?: number;
  projectCount: number;
  dictGroupCount: number;
  dictItemCount: number;
  mappingJobCount: number;
  snapshotCount: number;
  watermarkCount: number;
  batchCount: number;
  jobRunCount: number;
  totalRows: number;
}

export interface MetaBackupRecord {
  backupId: string;
  fileName: string;
  fileSizeBytes: number;
  createdAt?: string;
  trigger: 'SCHEDULED' | 'MANUAL' | 'CHANGE' | 'STARTUP' | 'PRE_RESTORE' | 'IMPORTED' | string;
  reason?: string;
  sourceDbType?: string;
  sourceSchema?: string;
  secretKeyFingerprint?: string;
  contentSha256?: string;
  summary: MetaBackupSummary;
}

export interface MetaBackupOverview {
  config: MetaBackupConfig;
  effectiveBackupDir: string;
  secretKeyFingerprint?: string;
  backupCount: number;
  totalSizeBytes: number;
  lastRunTime?: string;
  lastRunStatus?: string;
  lastRunMessage?: string;
  lastBackupId?: string;
  coreTables: Array<{ tableName: string; label: string }>;
  backups: MetaBackupRecord[];
}

export interface MetaBackupTriggerResult {
  created: boolean;
  skipped: boolean;
  backupId?: string;
  fileName?: string;
  fileSizeBytes: number;
  contentSha256?: string;
  prunedCount: number;
  message: string;
  summary?: MetaBackupSummary;
  record?: MetaBackupRecord;
}

export interface MetaBackupJobItem {
  id: string;
  projectId: string;
  jobCode: string;
  name: string;
  sourceMode?: string;
  version: number;
  snapshotCount: number;
  updatedAt?: string;
  deleted: boolean;
}

export interface MetaBackupProjectItem {
  id: string;
  projectCode: string;
  name: string;
  sourceSchema?: string;
  targetSchema?: string;
  sourceDsName?: string;
  targetDsName?: string;
  jobCount: number;
  dictGroupCount: number;
  batchCount: number;
  deleted: boolean;
  jobs: MetaBackupJobItem[];
}

export interface MetaBackupDetail {
  record: MetaBackupRecord;
  currentSecretKeyFingerprint?: string;
  secretKeyMatched: boolean;
  globalDictGroupCount: number;
  datasources: Array<{
    id: string;
    name: string;
    role: string;
    dbType: string;
    defaultSchema?: string;
    deleted: boolean;
  }>;
  projects: MetaBackupProjectItem[];
}

export interface MetaBackupRestoreReq {
  mode: 'FULL' | 'SELECTIVE';
  projectIds?: string[];
  jobIds?: string[];
  includeDatasources?: boolean;
  includeDicts?: boolean;
  includeSnapshots?: boolean;
  includeBatches?: boolean;
  reviveDeleted?: boolean;
  createPreRestoreBackup?: boolean;
}

export interface MetaBackupRestoreResult {
  backupId: string;
  mode: string;
  preRestoreBackupId?: string;
  secretKeyMatched: boolean;
  totalRestoredRows: number;
  message: string;
  tableCounts: Record<string, number>;
}

export interface TableJobRef {
  jobId: string;
  jobCode: string;
  jobName: string;
  mappingType: string;
  enabled: boolean;
  sourceRole: string;
  targetTables: string[];
  lastRunStatus?: string;
  lastWriteRows?: number;
  lastRunTime?: string;
}

export interface SourceTableCoverageItem {
  tableName: string;
  comment?: string;
  estimatedRows?: number;
  status: 'MAPPED' | 'DISABLED_ONLY' | 'UNMAPPED' | 'IGNORED';
  ignoreReason?: string;
  jobs: TableJobRef[];
}

export interface MissingSourceTableAlert {
  tableName: string;
  jobs: TableJobRef[];
}

export interface TableCoverageReport {
  projectId: string;
  sourceSchema: string;
  targetSchema: string;
  totalSourceTables: number;
  mappedCount: number;
  disabledOnlyCount: number;
  unmappedCount: number;
  unmappedNonEmptyCount: number;
  ignoredCount: number;
  executedSuccessCount: number;
  effectiveCoveragePct: number;
  cached?: boolean;
  tables: SourceTableCoverageItem[];
  missingSourceTables?: MissingSourceTableAlert[];
}

export interface ColumnUsageRef {
  jobId: string;
  jobName: string;
  jobEnabled: boolean;
  targetTable: string;
  targetCol: string;
  usageType: 'DIRECT' | 'TRANSFORM' | 'DICT' | 'EXPR' | 'CTX' | 'EXPLODE' | 'ID_MAP' | 'CONDITION';
  detail: string;
}

export interface SourceColumnCoverageItem {
  columnName: string;
  nativeType?: string;
  canonicalType?: string;
  primaryKey: boolean;
  nullable: boolean;
  comment?: string;
  status: 'MAPPED' | 'CONDITION_ONLY' | 'DISABLED_ONLY' | 'UNMAPPED';
  usages: ColumnUsageRef[];
}

export interface TargetRequiredGap {
  jobId: string;
  jobName: string;
  targetTable: string;
  columnName: string;
  nativeType?: string;
  comment?: string;
  primaryKey: boolean;
}

export interface MissingTargetTableAlert {
  jobId: string;
  jobName: string;
  targetTable: string;
  reason: string;
}

export interface MissingSourceColumnAlert {
  jobId: string;
  jobName: string;
  columnName: string;
  targetTable: string;
  targetCol: string;
}

export interface ColumnCoverageDetail {
  sourceTable: string;
  sourceComment?: string;
  matchedJobCount: number;
  totalColumns: number;
  mappedColumns: number;
  conditionOnlyColumns: number;
  disabledOnlyColumns?: number;
  unmappedColumns: number;
  unmappedPkOrNotNullCount: number;
  coveragePct: number;
  columns: SourceColumnCoverageItem[];
  targetGaps: TargetRequiredGap[];
  missingTargets?: MissingTargetTableAlert[];
  missingSourceColumns?: MissingSourceColumnAlert[];
}

export interface EngineTuningConfig {
  maxConcurrentJobs: number;
  maxConcurrentShards: number;
  sshMaxConcurrentShards: number;
  maxAutoShards: number;
  defaultParallelShards: number;
  defaultFetchSize: number;
  defaultBatchSize: number;
  defaultCommitBatchCount: number;
  defaultQueueCapacity: number;
  enableAsyncWriter: boolean;
  enableColumnPruning: boolean;
  opengaussAsyncCommit: boolean;
  enableStagingUpsert: boolean;
  enableClientNotNullPrecheck: boolean;
  defaultMaxDirtyRows: number;
  defaultMaxDirtyRatio: number;
  maxPoolSize: number;
  connectionTimeoutMs: number;
  sshConnectionTimeoutMs: number;
  sshMinimumIdle: number;
  oracleReadTimeoutMs: number;
  lookupSmallTablePreloadThreshold?: number;
  lookupOffHeapPreloadThreshold?: number;
  lookupCacheMaxEntries?: number;
  lookupBatchSize?: number;
  lookupCompositeBatchSize?: number;
  lookupPreloadMaxTimeMs?: number;
  enableSourceLookupJoinPushdown?: boolean;
}

export interface EngineTuningPreset {
  code: string;
  name: string;
  tag: string;
  description: string;
  config: EngineTuningConfig;
}

export interface EngineTuningView {
  current: EngineTuningConfig;
  defaults: EngineTuningConfig;
  presets: EngineTuningPreset[];
  activeBatchRunning: boolean;
  configFilePath: string;
  customized: boolean;
  detectedCpuCores?: number;
  detectedJvmMaxHeapMb?: number;
  detectedOsName?: string;
  recommended8c32gJvmArgs?: string;
  recommendedWindowsJvmArgs?: string;
}

export interface EngineTuningUpdateResult {
  current: EngineTuningConfig;
  poolsRecreated: boolean;
  activeBatchRunning: boolean;
  message: string;
}

export interface McpPolicyView {
  enabled: boolean;
  tokenRequired: boolean;
  tokenPreview: string;
}

export interface McpToolItem {
  name: string;
  title: string;
  category: string;
  categoryLabel: string;
  accessMode: 'READ' | 'CONTROLLED_WRITE';
  description: string;
  safetyConstraint: string;
  inputSchema: Record<string, unknown>;
  exampleArguments: Record<string, unknown>;
}

export interface McpResourceItem {
  uri: string;
  name: string;
  description: string;
  mimeType: string;
}

export interface McpResourceTemplateItem {
  uriTemplate: string;
  name: string;
  description: string;
  mimeType?: string;
}

export interface McpPromptItem {
  name: string;
  title: string;
  description: string;
  arguments: Array<{ name: string; description: string; required?: boolean }>;
}

export interface McpOverviewPayload {
  serverName: string;
  serverVersion: string;
  serverPort: number;
  protocolVersions: string[];
  streamableHttpPath: string;
  ssePath: string;
  maxResponseChars: number;
  activeSseSessions: number;
  policy: McpPolicyView;
  toolCount: number;
  readToolCount: number;
  writeToolCount: number;
  safetyBoundaries: string[];
  tools: McpToolItem[];
  resources: McpResourceItem[];
  resourceTemplates?: McpResourceTemplateItem[];
  prompts: McpPromptItem[];
  recentAudits: MigAuditLog[];
}

export interface LineageColumnNode {
  name: string;
  comment?: string;
  nativeType?: string;
  canonicalType?: string;
  primaryKey: boolean;
  nullable: boolean;
  autoIncrement: boolean;
  defaultValue?: string;
  mappedCount: number;
}

export interface LineageTableNode {
  tableName: string;
  comment?: string;
  jobIds: string[];
  columns: LineageColumnNode[];
  mappedColumnCount: number;
  totalColumnCount: number;
  unmappedRequiredCount: number;
}

export interface LineageJobNode {
  jobId: string;
  jobCode: string;
  jobName: string;
  mappingType: string;
  sourceMode: string;
  enabled: boolean;
  dependsOn: string[];
  sourceTables: string[];
  targetTables: string[];
  idMapDomain?: string;
  dictCodes: string[];
  fieldCount: number;
  hasRouteCondition: boolean;
  hasRowExplode: boolean;
  hasCustomSql: boolean;
}

export interface LineageFieldEdge {
  id: string;
  jobId: string;
  jobCode: string;
  jobName: string;
  enabled: boolean;
  targetId?: string;
  sourceTable: string;
  sourceCol: string;
  targetTable: string;
  targetCol: string;
  mode: string;
  referenceKind: 'DIRECT' | 'TRANSFORM' | 'DICT' | 'EXPR' | 'CONST' | 'EXPLODE' | 'CTX_VAR' | 'ID_LOOKUP' | 'TARGET_LOOKUP' | string;
  expr?: string;
  dictCode?: string;
  constVal?: string;
  defaultVal?: string;
  onExceedLen?: string;
  transforms?: string[];
  routeCondition?: string;
  explodeEnabled: boolean;
  idMapDomain?: string;
}

export interface LineageCrossJobLink {
  fromJobId: string;
  fromJobCode: string;
  fromJobName: string;
  toJobId: string;
  toJobCode: string;
  toJobName: string;
  kind: 'DEPENDS_ON' | 'ID_MAP' | 'TARGET_LOOKUP' | string;
  detail?: string;
}

export interface LineageSummary {
  sourceTableCount: number;
  targetTableCount: number;
  jobCount: number;
  enabledJobCount: number;
  fieldEdgeCount: number;
  crossJobLinkCount: number;
  dictUsageCount: number;
  exprCount: number;
  idMapDomainCount: number;
  unmappedRequiredTargetCols: number;
}

export interface ProjectLineageGraph {
  projectId: string;
  projectName: string;
  sourceSchema: string;
  targetSchema: string;
  summary: LineageSummary;
  sourceTables: LineageTableNode[];
  targetTables: LineageTableNode[];
  jobs: LineageJobNode[];
  fieldEdges: LineageFieldEdge[];
  crossJobLinks: LineageCrossJobLink[];
  metadataDegraded?: boolean;
  metadataNotice?: string;
  fromCache?: boolean;
  elapsedMs?: number;
}

export interface OverviewSummary {
  totalModules?: number;
  completedModules?: number;
  totalBatches: number;
  runningBatches: number;
  completedBatches: number;
  cleanCompletedBatches?: number;
  dirtyCompletedBatches?: number;
  blockedBatches?: number;
  warningBatches: number;
  notStartedBatches: number;
  totalJobs: number;
  totalEnabledJobs: number;
  completedJobs: number;
  overallProgressPct: number;
  totalMappedSourceTables?: number;
  totalMappedTargetTables?: number;
  totalFieldMappings?: number;
  pendingReviewFields?: number;
  verifiedBatches?: number;
  diffVerifyBatches?: number;
  primarySourceDbType?: string;
  primarySourceSchema?: string;
  primarySourceDsName?: string;
  primaryTargetDbType?: string;
  primaryTargetSchema?: string;
  primaryTargetDsName?: string;
  distinctSourceSchemaCount?: number;
  distinctTargetSchemaCount?: number;
  totalReadRows: number;
  totalWriteRows: number;
  totalDirtyRows: number;
  totalPendingDirtyRows: number;
  totalCurrentTps: number;
  totalRunCount: number;
  hasRunning: boolean;
  serverTime?: string;
}

export interface BatchProgressItem {
  projectId: string;
  projectCode: string;
  projectName: string;
  moduleId?: string | null;
  moduleCode?: string;
  moduleName?: string;
  moduleOwner?: string;
  moduleColorTone?: string;
  moduleSortOrder?: number;
  sortOrder?: number;
  remark?: string;
  sourceDsName?: string;
  sourceDbType?: string;
  sourceSchema?: string;
  targetDsName?: string;
  targetDbType?: string;
  targetSchema?: string;
  totalJobs: number;
  enabledJobs: number;
  mappedSourceTables?: number;
  mappedTargetTables?: number;
  totalFields?: number;
  pendingReviewFields?: number;
  patterns?: string[];
  complexityLevel?: 'HIGH' | 'MEDIUM' | 'LOW' | string;
  verifyStatus?: 'PASSED' | 'DIFF' | 'UNVERIFIED' | string;
  runCount: number;
  status: string;
  latestRunId?: string;
  latestRunNo?: string;
  latestTriggerType?: string;
  latestStartTime?: string;
  latestEndTime?: string;
  runTotalJobs: number;
  runFinishedJobs: number;
  progressPct: number;
  readRows: number;
  writeRows: number;
  dirtyRows: number;
  pendingDirtyRows: number;
  currentTps: number;
  updatedAt?: string;
}

export interface OverviewProgressPayload {
  summary: OverviewSummary;
  modules?: OverviewModuleMeta[];
  items: BatchProgressItem[];
}

export type JobImportConflictStrategy = 'RENAME' | 'OVERWRITE' | 'SKIP';

export interface JobExportBundle {
  templateVersion?: string;
  exportScope?: 'SINGLE_JOB' | 'SELECTED_JOBS' | string;
  exportedAt?: string;
  projectName?: string;
  projectCode?: string;
  sourceSchema?: string;
  targetSchema?: string;
  jobs: Array<Partial<MigMappingJob> & { dsl?: MappingJobDsl; dependsOn?: string[] }>;
  dicts?: DictGroupVo[];
}

export interface ImportJobsReq {
  payload: Record<string, unknown>;
  conflictStrategy?: JobImportConflictStrategy;
  rewriteSchema?: boolean;
  importDicts?: boolean;
  selectedIndices?: number[];
}

export interface ImportJobItemResult {
  sourceJobCode?: string;
  sourceJobName?: string;
  finalJobId?: string;
  finalJobCode?: string;
  finalJobName?: string;
  action: 'CREATED' | 'OVERWRITTEN' | 'SKIPPED';
  message?: string;
}

export interface ImportJobsResult {
  totalInFile: number;
  createdCount: number;
  overwrittenCount: number;
  skippedCount: number;
  importedDictsCount: number;
  items: ImportJobItemResult[];
}

export interface BatchUpdateJobConfigRequest {
  jobIds: string[];
  writeMode?: string;
  preCleanMode?: string;
  batchSize?: number;
  fetchSize?: number;
  parallelShards?: number;
  maxDirtyRows?: number;
  maxDirtyRatio?: number;
  whereClause?: string;
  clearWhereClause?: boolean;
  onExceedLen?: string;
}

export interface BatchUpdateJobConfigResult {
  updatedCount: number;
  skippedCount: number;
  errors: string[];
}

export interface BatchLintJobItem {
  jobId: string;
  jobCode: string;
  jobName: string;
  passed: boolean;
  errorCount: number;
  warningCount: number;
  issues: ServerLintIssue[];
}

export interface BatchLintResult {
  totalJobs: number;
  passedJobs: number;
  errorJobs: number;
  warningJobs: number;
  results: BatchLintJobItem[];
}

export interface CloneProjectRequest {
  projectCode: string;
  projectName: string;
  moduleId?: string | null;
  clearModule?: boolean;
  sourceDsId?: string;
  targetDsId?: string;
  sourceSchema?: string;
  targetSchema?: string;
  includeDisabled?: boolean;
}

export interface DirtyErrorSummaryItem {
  targetTable: string;
  errorType: string;
  totalCount: number;
  pendingCount: number;
  fixedCount: number;
  ignoredCount: number;
}

export interface RetransformReplayRequest {
  dirtyIds?: string[];
  targetTable?: string;
  errorType?: string;
  limit?: number;
}

export interface BatchPatchReplayRequest {
  dirtyIds?: string[];
  targetTable?: string;
  errorType?: string;
  targetColumn: string;
  operation: 'SET_VALUE' | 'SET_NULL' | 'TRUNCATE' | 'TRIM';
  value?: string;
  maxLength?: number;
  limit?: number;
}

export interface DirtyBatchReplayResult {
  attempted: number;
  succeeded: number;
  failed: number;
  errors: string[];
}

export interface DictReferenceJobItem {
  jobId: string;
  projectId: string;
  projectName?: string;
  jobCode: string;
  jobName: string;
}

export interface DictReferenceResult {
  dictCode: string;
  count: number;
  jobs: DictReferenceJobItem[];
}

export interface DictImportResult {
  imported: number;
  updated: number;
  skipped: number;
}

export interface ExcelImportIssue {
  severity: 'ERROR' | 'WARN' | 'INFO';
  sheet: string;
  row?: number;
  column?: string;
  message: string;
}

export interface ExcelPreviewJobItem {
  index: number;
  jobCode: string;
  jobName: string;
  mappingType: 'ONE_TO_ONE' | 'N_TO_ONE' | 'ONE_TO_N' | 'M_TO_N';
  sourceMode: string;
  sourceSummary: string;
  targetTables: string[];
  fieldCount: number;
  skippedFieldCount: number;
  contextVarCount: number;
  status: 'READY' | 'WARNING' | 'ERROR';
  conflict: boolean;
  conflictReason?: string;
  autoFixes: string[];
  issues: ExcelImportIssue[];
  dsl: MappingJobDsl;
  dependsOn: string[];
}

export interface ExcelImportPreviewResult {
  fileName: string;
  totalJobs: number;
  readyJobs: number;
  warningJobs: number;
  errorJobs: number;
  parsedDictCount: number;
  globalIssues: ExcelImportIssue[];
  jobs: ExcelPreviewJobItem[];
  dicts: DictGroupVo[];
}

export interface ExcelImportCommitJobReq {
  jobCode: string;
  jobName: string;
  dependsOn: string[];
  dsl: MappingJobDsl;
  hasErrors?: boolean;
}

export interface ExcelImportCommitReq {
  jobs: ExcelImportCommitJobReq[];
  dicts?: DictGroupVo[];
  conflictStrategy: JobImportConflictStrategy;
  importDicts: boolean;
  allowDraftOnError: boolean;
}

export interface ExcelImportCommitResult {
  createdCount: number;
  overwrittenCount: number;
  skippedCount: number;
  draftCount: number;
  failedCount: number;
  importedDictsCount: number;
  createdJobCodes: string[];
  draftJobCodes: string[];
  errors: string[];
}

export type ExcelMappingScenario =
  | 'AUTO'
  | 'ONE_TO_ONE'
  | 'N_TO_ONE_JOIN'
  | 'N_TO_ONE_UNION'
  | 'ONE_TO_N'
  | 'M_TO_N';

export interface ExcelAiPromptKitReq {
  sourceTables: string[];
  targetTables: string[];
  mappingScenario?: ExcelMappingScenario;
  includeDicts?: boolean;
  extraNotes?: string;
}

export interface ExcelAiPromptKitResult {
  promptMarkdown: string;
  schemaSummaryMarkdown: string;
  sourceTableCount: number;
  targetTableCount: number;
  dictCount: number;
  suggestedFileName: string;
}

export interface ProjectFieldReviewItem {
  jobId: string;
  jobCode: string;
  jobName: string;
  enabled: number;
  targetIdx: number;
  targetTable: string;
  rowIdx: number;
  targetCol: string;
  mode: string;
  sourceSummary: string;
  reviewStatus: FieldReviewStatus;
  remark?: string;
  remarkUpdatedAt?: string;
}

export interface ProjectFieldReviewResponse {
  totalPendingCount: number;
  totalAiDraftCount: number;
  totalRemarkedCount: number;
  totalJobCount: number;
  items: ProjectFieldReviewItem[];
}

export type FieldReviewScope = 'all' | 'pending' | 'ai_draft' | 'remarked';

export interface FieldReviewResolveItemReq {
  targetIdx?: number;
  targetTable?: string;
  rowIdx?: number;
  targetCol?: string;
  reviewStatus: FieldReviewStatus;
  remark?: string;
  keepExistingRemark?: boolean;
}

export interface FieldReviewResolveResult {
  jobId: string;
  updatedCount: number;
  pendingReviewFieldCount: number;
  remarkedFieldCount: number;
  version: number;
}

export interface IdMapProviderVo {
  jobId: string;
  jobCode: string;
  jobName: string;
  enabled: number;
  sourceTable?: string;
  sourceMode?: string;
  sourceBaseAlias?: string;
  sourcePkCols: string[];
  targetTables: string[];
  primaryTargetTable?: string;
  targetPkCol?: string;
  pkGenExpr?: string;
  idMappingEnabled: boolean;
  domain?: string;
  oldKeyExpr?: string;
  newKeyExpr?: string;
  canAutoEnable: boolean;
}

export interface EnableIdMappingReq {
  projectId?: string;
  expectedVersion?: number;
  oldKeyExpr?: string;
  domain?: string;
  trimOldKey?: boolean;
  targetTable?: string;
  triggeredByJobName?: string;
}
