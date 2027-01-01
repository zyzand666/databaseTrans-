import axios from 'axios';
import type {
  ApiResult,
  AuditOperatorDirectoryView,
  AuditOperatorImportResult,
  AuditPageResult,
  AutoMatchPairResult,
  BatchDetailPayload,
  BatchGenerateResult,
  BatchLintResult,
  BatchPatchReplayRequest,
  BatchPreviewResult,
  BatchUpdateJobConfigRequest,
  BatchUpdateJobConfigResult,
  BrandBadgeTone,
  BusinessModuleSummaryPayload,
  CloneProjectRequest,
  ColumnCoverageDetail,
  ColumnMeta,
  ConnectionPoolsSnapshot,
  DatasourceCacheRefreshResult,
  DdlExecuteResult,
  DdlSequencePreview,
  DdlSequenceSummary,
  DdlTablePreview,
  DeletedProjectVo,
  DictGroupVo,
  DictImportResult,
  DictPageResult,
  DictReferenceResult,
  DirtyBatchReplayResult,
  DirtyErrorSummaryItem,
  DirtyPageResult,
  DriverListPayload,
  DryRunResult,
  EnableIdMappingReq,
  EngineTuningConfig,
  EngineTuningUpdateResult,
  EngineTuningView,
  ExcelAiPromptKitReq,
  ExcelAiPromptKitResult,
  ExcelImportCommitReq,
  ExcelImportCommitResult,
  ExcelImportPreviewResult,
  FieldReviewResolveItemReq,
  FieldReviewResolveResult,
  IdMapProviderVo,
  ImportJobsReq,
  ImportJobsResult,
  JobExportBundle,
  JobPageResult,
  MappingJobDsl,
  McpOverviewPayload,
  McpPolicyView,
  MetaBackupConfig,
  MetaBackupDetail,
  MetaBackupOverview,
  MetaBackupRecord,
  MetaBackupRestoreReq,
  MetaBackupRestoreResult,
  MetaBackupTriggerResult,
  MetaStoreDdlVo,
  MetaStoreStatus,
  MetaStoreSwitchReq,
  MetaStoreSwitchResult,
  MigBusinessModule,
  MigDatasource,
  MigDdlHistory,
  MigDirtyRecord,
  MigExecBatch,
  MigExecShard,
  MigJobWatermark,
  MigMappingJob,
  MigMappingSnapshot,
  MigPreimportJob,
  MigProject,
  MigVerifyReport,
  OverviewProgressPayload,
  PostSqlRunResult,
  PostSqlValidateResult,
  PrecheckReport,
  ProjectFieldReviewResponse,
  ProjectLineageGraph,
  ProjectMappingMemoryVo,
  ProjectPageResult,
  RecentDirtySamplesVo,
  RetransformReplayRequest,
  ServerLintResult,
  SourceProfileResult,
  SystemBranding,
  SystemInfo,
  TableCoverageReport,
  TableMeta,
  TableSequenceConfig,
  TableSequencePreviewRes,
  TableSummary,
  TestConnectionResult,
  TruncateTargetHit,
  UnionAlignRequest,
  UnionAlignResult,
  WidenDdlResult,
} from '../types/migrator';

export const http = axios.create({
  baseURL: '/api',
  timeout: 60000,
});

http.interceptors.response.use(
  (response) => response,
  async (error) => {
    if (
      axios.isCancel(error) ||
      (axios.isAxiosError(error) &&
        (error.code === 'ERR_CANCELED' || error.name === 'CanceledError' || error.name === 'AbortError'))
    ) {
      return Promise.reject(error);
    }
    if (axios.isAxiosError(error)) {
      const rawData = error.response?.data;
      if (typeof Blob !== 'undefined' && rawData instanceof Blob) {
        try {
          const text = await rawData.text();
          if (text) {
            const parsed = JSON.parse(text) as { message?: string; error?: string };
            const backendMsg = parsed?.message || parsed?.error;
            if (backendMsg) {
              return Promise.reject(new Error(String(backendMsg)));
            }
          }
        } catch {
          // fall through to status hint
        }
      }
      const data = rawData as { code?: number; message?: string; error?: string; data?: unknown } | undefined;
      if (data && typeof data === 'object') {
        const backendMsg = data.message || data.error;
        if (typeof data.code === 'number' && data.code !== 0) {
          return Promise.reject(new ApiBizError(data.code, String(backendMsg || '请求失败'), data.data));
        }
        if (backendMsg) {
          return Promise.reject(new Error(String(backendMsg)));
        }
      }
      if (error.code === 'ECONNABORTED' || String(error.message || '').includes('timeout')) {
        return Promise.reject(new Error('请求超时，服务端处理耗时较长，请稍后刷新查看状态'));
      }
      if (!error.response) {
        return Promise.reject(new Error('无法连接到后端服务，请检查服务是否已启动或网络连接'));
      }
      const status = error.response.status;
      const statusHints: Record<number, string> = {
        400: '请求参数有误 (400)',
        401: '未授权访问 (401)',
        403: '无权限执行此操作 (403)',
        404: '请求的资源或接口不存在 (404)',
        409: '操作冲突，请刷新后重试 (409)',
        500: '服务端内部错误 (500)',
        502: '网关错误，后端服务不可用 (502)',
        503: '服务暂时不可用 (503)',
        504: '服务响应超时 (504)',
      };
      return Promise.reject(new Error(statusHints[status] || `请求失败 (HTTP ${status})`));
    }
    return Promise.reject(error);
  }
);

export const HEAVY_TIMEOUT = { timeout: 300000 };

/**
 * In-flight GET coalescing + short-TTL memory cache to eliminate duplicate burst requests across workspace/modals.
 */
interface ApiCacheEntry<T = unknown> {
  value: T;
  expiresAt: number;
}
const apiReadCache = new Map<string, ApiCacheEntry>();
const apiInFlight = new Map<string, Promise<unknown>>();

const META_CACHE_BUST_KEY = 'db_migrator_meta_cache_bust';

export function invalidateApiCache(prefix?: string) {
  if (!prefix) {
    apiReadCache.clear();
    return;
  }
  for (const key of apiReadCache.keys()) {
    if (key.startsWith(prefix)) {
      apiReadCache.delete(key);
    }
  }
}

export function peekApiCache<T>(key: string): T | undefined {
  const hit = apiReadCache.get(key);
  if (hit && hit.expiresAt > Date.now()) {
    return hit.value as T;
  }
  return undefined;
}

export function buildProjectsPageCacheKey(params?: {
  keyword?: string;
  status?: string;
  statusGroup?: string;
  moduleId?: string;
  ungrouped?: boolean;
  page?: number;
  pageSize?: number;
}): string {
  const p = params || {};
  return `projects:page:${p.moduleId || ''}|${p.ungrouped ? '1' : '0'}|${p.statusGroup || ''}|${p.status || ''}|${(p.keyword || '').trim().toLowerCase()}|${p.page || 1}|${p.pageSize || 10}`;
}

export function invalidateMetadataReadCache(dsId?: string) {
  if (dsId && dsId !== '*') {
    invalidateApiCache(`meta:${dsId}:`);
  } else {
    invalidateApiCache('meta:');
  }
  for (const key of apiReadCache.keys()) {
    if (
      key.startsWith('project:') &&
      (key.endsWith(':batch-preview') || key.includes(':coverage:'))
    ) {
      apiReadCache.delete(key);
    }
  }
}

function invalidateModuleProjectCaches() {
  invalidateApiCache('modules:');
  invalidateApiCache('projects:');
  invalidateApiCache('project:');
  invalidateApiCache('overview:');
  invalidateApiCache('system:info:');
}

function broadcastMetadataCacheBust(dsId?: string) {
  if (typeof window === 'undefined') return;
  try {
    window.localStorage.setItem(
      META_CACHE_BUST_KEY,
      JSON.stringify({ dsId: dsId ?? '*', ts: Date.now() })
    );
  } catch {
    // ignore storage errors
  }
}

if (typeof window !== 'undefined') {
  window.addEventListener('storage', (e: StorageEvent) => {
    if (e.key !== META_CACHE_BUST_KEY || !e.newValue) return;
    try {
      const parsed = JSON.parse(e.newValue) as { dsId?: string };
      invalidateMetadataReadCache(parsed?.dsId);
    } catch {
      invalidateMetadataReadCache();
    }
  });
}

function dedupedGet<T>(key: string, ttlMs: number, fetcher: () => Promise<T>, forceRefresh = false): Promise<T> {
  const now = Date.now();
  if (!forceRefresh && ttlMs > 0) {
    const hit = apiReadCache.get(key);
    if (hit && hit.expiresAt > now) {
      return Promise.resolve(hit.value as T);
    }
  }
  if (!forceRefresh) {
    const existing = apiInFlight.get(key);
    if (existing) {
      return existing as Promise<T>;
    }
  }
  const p = fetcher()
    .then((val) => {
      if (ttlMs > 0) {
        if (apiReadCache.size > 300) {
          apiReadCache.clear();
        }
        apiReadCache.set(key, { value: val, expiresAt: Date.now() + ttlMs });
      }
      return val;
    })
    .finally(() => {
      if (apiInFlight.get(key) === p) {
        apiInFlight.delete(key);
      }
    });
  apiInFlight.set(key, p);
  return p;
}

export const VERSION_CONFLICT_CODE = 40901;

export class ApiBizError extends Error {
  readonly code: number;
  readonly data?: unknown;

  constructor(code: number, message: string, data?: unknown) {
    super(message || '请求失败');
    this.name = 'ApiBizError';
    this.code = code;
    this.data = data;
    Object.setPrototypeOf(this, ApiBizError.prototype);
  }
}

export function isVersionConflictError(err: unknown): err is ApiBizError {
  return err instanceof ApiBizError && err.code === VERSION_CONFLICT_CODE;
}

export async function unwrap<T>(promise: Promise<{ data: ApiResult<T> }>): Promise<T> {
  const res = await promise;
  if (res.data.code !== 0) {
    throw new ApiBizError(res.data.code, res.data.message || '请求失败', res.data.data);
  }
  return res.data.data;
}

function extractFilenameFromDisposition(disposition: string | undefined, fallback: string): string {
  if (!disposition) return fallback;
  // RFC 5987: filename*=charset'language'value-chars (e.g. UTF-8''xxx or UTF-8'en'xxx)
  const starMatch = disposition.match(/filename\*\s*=\s*"?[^';\s]+'[^';\r\n]*'([^";\r\n]+)"?/i);
  if (starMatch && starMatch[1]) {
    try {
      const decoded = decodeURIComponent(starMatch[1].trim());
      if (decoded) return decoded;
    } catch {
      // ignore decode error and try plain filename
    }
  }
  const plainMatch = disposition.match(/filename\s*=\s*"?([^";\r\n]+)"?/i);
  if (plainMatch && plainMatch[1]) {
    const cleaned = plainMatch[1].trim();
    if (cleaned) return cleaned;
  }
  return fallback;
}

function parseErrorTextFromBlob(text: string, contentType: string, defaultErrorMsg: string): string {
  const trimmed = (text || '').trim();
  if (!trimmed) return defaultErrorMsg;
  if (contentType.includes('json') || trimmed.startsWith('{')) {
    try {
      const parsed = JSON.parse(trimmed) as { message?: string; error?: string; detail?: string; title?: string };
      const msg = parsed?.message || parsed?.detail || parsed?.error || parsed?.title;
      if (msg && String(msg).trim()) return String(msg).trim();
    } catch {
      // fall through to plain text extraction
    }
  }
  if (contentType.includes('text/html') || /<html[\s>]|<!doctype\s+html/i.test(trimmed)) {
    const titleMatch = trimmed.match(/<title[^>]*>([^<]+)<\/title>/i);
    if (titleMatch && titleMatch[1].trim()) {
      return `${defaultErrorMsg}：${titleMatch[1].trim()}`;
    }
    const stripped = trimmed.replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ').trim();
    if (stripped) {
      return `${defaultErrorMsg}：${stripped.slice(0, 160)}`;
    }
    return `${defaultErrorMsg}（服务端返回了异常网页响应）`;
  }
  return trimmed.slice(0, 200);
}

async function downloadBinaryResponse(
  promise: Promise<{ data: Blob; headers?: Record<string, unknown> }>,
  fallbackFileName: string,
  defaultErrorMsg = '导出文件失败'
): Promise<string> {
  const res = await promise;
  const blob = res.data;
  const contentType = String(res.headers?.['content-type'] || blob?.type || '').toLowerCase();
  const isErrorContentType =
    contentType.includes('json') ||
    contentType.includes('text/html') ||
    contentType.includes('text/plain');
  if (isErrorContentType) {
    const text = blob ? await blob.text() : '';
    throw new Error(parseErrorTextFromBlob(text, contentType, defaultErrorMsg));
  }
  if (!blob || blob.size === 0) {
    throw new Error(`${defaultErrorMsg}（服务端返回空文件）`);
  }
  const disposition = String(res.headers?.['content-disposition'] || '');
  const fileName = extractFilenameFromDisposition(disposition, fallbackFileName);
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = fileName;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  return fileName;
}

export const api = {
  // System & Overview
  getSystemInfo: (includeCounts = true, forceRefresh = false) => {
    const fullKey = 'system:info:full';
    const key = includeCounts ? fullKey : 'system:info:lite';
    if (!includeCounts && !forceRefresh) {
      const fullHit = apiReadCache.get(fullKey);
      if (fullHit && fullHit.expiresAt > Date.now()) {
        return Promise.resolve(fullHit.value as SystemInfo);
      }
      const fullInFlight = apiInFlight.get(fullKey);
      if (fullInFlight) {
        return fullInFlight as Promise<SystemInfo>;
      }
    }
    return dedupedGet(
      key,
      5000,
      () =>
        unwrap<SystemInfo>(
          http.get('/system/info', { params: includeCounts ? {} : { includeCounts: false } })
        ),
      forceRefresh
    );
  },
  getConnectionPools: () => unwrap<ConnectionPoolsSnapshot>(http.get('/system/pools')),
  evictConnectionPool: (dsId: string) =>
    unwrap<ConnectionPoolsSnapshot>(http.post(`/system/pools/${dsId}/evict`)),
  getSystemBranding: () => unwrap<SystemBranding>(http.get('/system/branding')),
  updateSystemBranding: (payload: {
    projectName?: string;
    subtitle?: string;
    logoMark?: string;
    badgeTone?: BrandBadgeTone;
  }) => unwrap<SystemBranding>(http.put('/system/branding', payload)),
  resetSystemBranding: () => unwrap<SystemBranding>(http.post('/system/branding/reset')),
  getOverviewBatchesProgress: (forceRefresh = false) =>
    dedupedGet(
      'overview:batches-progress',
      2000,
      () =>
        unwrap<OverviewProgressPayload>(
          http.get('/overview/batches-progress', {
            params: forceRefresh ? { refresh: true } : undefined,
          })
        ),
      forceRefresh
    ),
  getEngineTuning: () => unwrap<EngineTuningView>(http.get('/system/tuning')),
  updateEngineTuning: (payload: EngineTuningConfig) =>
    unwrap<EngineTuningUpdateResult>(http.put('/system/tuning', payload)),
  resetEngineTuning: () => unwrap<EngineTuningUpdateResult>(http.post('/system/tuning/reset')),
  initDemoSandbox: async () => {
    const res = await unwrap<{ projectId: string; projectName: string; sourceDsId: string; targetDsId: string; message: string }>(
      http.post('/demo/init')
    );
    invalidateApiCache('modules:');
    invalidateApiCache('datasources:');
    invalidateApiCache('overview:');
    invalidateApiCache('projects:');
    invalidateApiCache('system:info:');
    return res;
  },

  // Drivers
  listDrivers: () => unwrap<DriverListPayload>(http.get('/drivers')),
  reloadDrivers: () => unwrap<DriverListPayload>(http.post('/drivers/reload')),

  // Datasources & Metadata
  invalidateCache: invalidateApiCache,
  listDatasources: (forceRefresh = false) =>
    dedupedGet('datasources:list', 15000, () => unwrap<MigDatasource[]>(http.get('/datasources')), forceRefresh),
  createDatasource: async (payload: Partial<MigDatasource>) => {
    const res = await unwrap<MigDatasource>(http.post('/datasources', payload));
    invalidateApiCache('datasources:');
    return res;
  },
  updateDatasource: async (id: string, payload: Partial<MigDatasource>) => {
    const res = await unwrap<MigDatasource>(http.put(`/datasources/${id}`, payload));
    invalidateApiCache('datasources:');
    invalidateApiCache(`meta:${id}:`);
    return res;
  },
  deleteDatasource: async (id: string) => {
    await unwrap<void>(http.delete(`/datasources/${id}`));
    invalidateApiCache('datasources:');
    invalidateApiCache(`meta:${id}:`);
  },
  testDatasource: async (payload: Partial<MigDatasource>) => {
    const res = await unwrap<TestConnectionResult>(http.post('/datasources/test', payload));
    invalidateApiCache('datasources:');
    return res;
  },
  refreshDatasourceCache: async (id: string) => {
    const res = await unwrap<DatasourceCacheRefreshResult>(
      http.post(`/datasources/${encodeURIComponent(id)}/refresh-cache`)
    );
    invalidateMetadataReadCache(id);
    broadcastMetadataCacheBust(id);
    return res;
  },
  refreshAllDatasourceCaches: async () => {
    const res = await unwrap<DatasourceCacheRefreshResult>(
      http.post('/datasources/refresh-cache-all')
    );
    invalidateMetadataReadCache();
    broadcastMetadataCacheBust('*');
    return res;
  },
  listSchemas: (dsId: string, refresh = false, signal?: AbortSignal) =>
    dedupedGet(
      `meta:${dsId}:schemas`,
      30000,
      () =>
        unwrap<string[]>(
          http.get(`/datasources/${dsId}/schemas`, {
            params: refresh ? { refresh: true } : {},
            signal,
          })
        ),
      refresh
    ),
  listTables: (dsId: string, schema?: string, refresh = false, signal?: AbortSignal) =>
    dedupedGet(
      `meta:${dsId}:tables:${(schema || '').toUpperCase()}`,
      30000,
      () =>
        unwrap<TableSummary[]>(
          http.get(`/datasources/${dsId}/tables`, {
            params: { ...(schema ? { schema } : {}), ...(refresh ? { refresh: true } : {}) },
            signal,
          })
        ),
      refresh
    ),
  inspectTable: (dsId: string, table: string, schema?: string, refresh = false, signal?: AbortSignal) =>
    dedupedGet(
      `meta:${dsId}:table:${(schema || '').toUpperCase()}:${table.toUpperCase()}`,
      30000,
      () =>
        unwrap<TableMeta>(
          http.get(`/datasources/${dsId}/tables/${encodeURIComponent(table)}`, {
            params: { ...(schema ? { schema } : {}), ...(refresh ? { refresh: true } : {}) },
            signal,
          })
        ),
      refresh
    ),
  inspectTablesBatch: (
    dsId: string,
    payload: { schema?: string; tables: string[]; refresh?: boolean }
  ) =>
    unwrap<Record<string, TableMeta>>(
      http.post(`/datasources/${dsId}/tables/inspect-batch`, payload, HEAVY_TIMEOUT)
    ),

  // Business Modules
  listModules: (forceRefresh = false) =>
    dedupedGet(
      'modules:list',
      10000,
      () => unwrap<MigBusinessModule[]>(http.get('/modules')),
      forceRefresh
    ),
  listModulesSummary: (forceRefresh = false) =>
    dedupedGet(
      'modules:summary',
      10000,
      async () => {
        const res = await unwrap<BusinessModuleSummaryPayload>(http.get('/modules/summary'));
        if (Array.isArray(res?.modules)) {
          apiReadCache.set('modules:list', { value: res.modules, expiresAt: Date.now() + 10000 });
        }
        return res;
      },
      forceRefresh
    ),
  getModule: (id: string) =>
    unwrap<MigBusinessModule>(http.get(`/modules/${encodeURIComponent(id)}`)),
  createModule: async (payload: Partial<MigBusinessModule>) => {
    const res = await unwrap<MigBusinessModule>(http.post('/modules', payload));
    invalidateModuleProjectCaches();
    return res;
  },
  updateModule: async (id: string, payload: Partial<MigBusinessModule>) => {
    const res = await unwrap<MigBusinessModule>(
      http.put(`/modules/${encodeURIComponent(id)}`, payload)
    );
    invalidateModuleProjectCaches();
    return res;
  },
  deleteModule: async (id: string) => {
    await unwrap<void>(http.delete(`/modules/${encodeURIComponent(id)}`));
    invalidateModuleProjectCaches();
  },
  reorderModules: async (orderedIds: string[]) => {
    await unwrap<void>(http.post('/modules/reorder', { orderedIds }));
    invalidateModuleProjectCaches();
  },

  // Projects
  listProjects: () => unwrap<MigProject[]>(http.get('/projects')),
  peekProjectsPageCache: (params?: {
    keyword?: string;
    status?: string;
    statusGroup?: string;
    moduleId?: string;
    ungrouped?: boolean;
    page?: number;
    pageSize?: number;
  }): ProjectPageResult | undefined => peekApiCache<ProjectPageResult>(buildProjectsPageCacheKey(params)),
  pageProjects: (
    params?: {
      keyword?: string;
      status?: string;
      statusGroup?: string;
      moduleId?: string;
      ungrouped?: boolean;
      page?: number;
      pageSize?: number;
    },
    signal?: AbortSignal,
    forceRefresh = false
  ) => {
    const cacheKey = buildProjectsPageCacheKey(params);
    if (!forceRefresh) {
      const hit = peekApiCache<ProjectPageResult>(cacheKey);
      if (hit) {
        return Promise.resolve(hit);
      }
    }
    return unwrap<ProjectPageResult>(http.get('/projects/page', { params, signal })).then((res) => {
      if (apiReadCache.size > 300) {
        apiReadCache.clear();
      }
      apiReadCache.set(cacheKey, { value: res, expiresAt: Date.now() + 8000 });
      return res;
    });
  },
  getProject: (id: string) =>
    dedupedGet(`project:${id}:detail`, 15000, () => unwrap<MigProject>(http.get(`/projects/${id}`))),
  createProject: async (payload: Partial<MigProject>) => {
    const res = await unwrap<MigProject>(http.post('/projects', payload));
    invalidateModuleProjectCaches();
    return res;
  },
  updateProject: async (id: string, payload: Partial<MigProject> & { clearModule?: boolean }) => {
    const res = await unwrap<MigProject>(http.put(`/projects/${id}`, payload));
    invalidateApiCache(`project:${id}:`);
    invalidateApiCache('modules:');
    invalidateApiCache('projects:');
    invalidateApiCache('overview:');
    return res;
  },
  deleteProject: async (id: string) => {
    await unwrap<void>(http.delete(`/projects/${id}`));
    invalidateApiCache(`project:${id}:`);
    invalidateModuleProjectCaches();
  },
  cloneProject: async (projectId: string, body: CloneProjectRequest) => {
    const res = await unwrap<MigProject>(http.post(`/projects/${projectId}/clone`, body, HEAVY_TIMEOUT));
    invalidateModuleProjectCaches();
    return res;
  },
  batchMoveProjectsModule: async (projectIds: string[], targetModuleId: string | null) => {
    const res = await unwrap<{ movedCount: number }>(
      http.post('/projects/batch-move-module', { projectIds, targetModuleId })
    );
    invalidateModuleProjectCaches();
    return res;
  },
  reorderProjects: async (moduleId: string | null, orderedProjectIds: string[]) => {
    await unwrap<void>(
      http.post('/projects/reorder', { moduleId, orderedProjectIds })
    );
    invalidateModuleProjectCaches();
  },
  listDeletedProjects: () => unwrap<DeletedProjectVo[]>(http.get('/projects/recycle-bin')),
  restoreProject: async (id: string) => {
    const res = await unwrap<MigProject>(http.post(`/projects/${id}/restore`));
    invalidateModuleProjectCaches();
    return res;
  },
  purgeRecycledProject: async (id: string) => {
    await unwrap<void>(http.delete(`/projects/recycle-bin/${encodeURIComponent(id)}`));
    invalidateModuleProjectCaches();
  },
  clearRecycleBin: async () => {
    const res = await unwrap<{ deletedCount?: number; purgedCount?: number } | void>(
      http.delete('/projects/recycle-bin')
    );
    invalidateModuleProjectCaches();
    return res;
  },
  runPrecheck: (projectId: string) => unwrap<PrecheckReport>(http.post(`/projects/${projectId}/precheck`, undefined, HEAVY_TIMEOUT)),
  exportTemplate: (projectId: string) => unwrap<Record<string, unknown>>(http.get(`/projects/${projectId}/template/export`, HEAVY_TIMEOUT)),
  importTemplate: (projectId: string, tpl: Record<string, unknown>) =>
    unwrap<{ importedJobs: number }>(http.post(`/projects/${projectId}/template/import`, tpl, HEAVY_TIMEOUT)),

  // Dicts
  listDicts: (projectId?: string, forceRefresh = false) =>
    dedupedGet(
      `dicts:list:${projectId || 'all'}`,
      30000,
      () => unwrap<DictGroupVo[]>(http.get('/dicts', { params: projectId ? { projectId } : {} })),
      forceRefresh
    ),
  pageDicts: (params?: { projectId?: string; keyword?: string; scope?: string; page?: number; pageSize?: number }) =>
    unwrap<DictPageResult>(http.get('/dicts/page', { params })),
  createDict: async (payload: DictGroupVo) => {
    const res = await unwrap<DictGroupVo>(http.post('/dicts', payload));
    invalidateApiCache('dicts:');
    return res;
  },
  updateDict: async (id: string, payload: DictGroupVo) => {
    const res = await unwrap<DictGroupVo>(http.put(`/dicts/${id}`, payload));
    invalidateApiCache('dicts:');
    return res;
  },
  deleteDict: async (id: string) => {
    await unwrap<void>(http.delete(`/dicts/${id}`));
    invalidateApiCache('dicts:');
  },
  getDictReferences: (id: string) =>
    unwrap<DictReferenceResult>(http.get(`/dicts/${id}/references`)),
  exportDicts: (projectId?: string) =>
    unwrap<any>(http.get('/dicts/export', { params: projectId ? { projectId } : {} })),
  importDicts: async (bundle: any, overwrite?: boolean) => {
    const dicts = Array.isArray(bundle) ? bundle : (bundle?.dicts ?? []);
    const payload = {
      ...(bundle && !Array.isArray(bundle) && typeof bundle === 'object' ? bundle : {}),
      dicts,
      ...(overwrite !== undefined ? { overwrite } : {}),
    };
    const res = await unwrap<DictImportResult>(http.post('/dicts/import', payload, HEAVY_TIMEOUT));
    invalidateApiCache('dicts:');
    return res;
  },

  // Pre-Import
  listPreimports: (projectId: string) => unwrap<MigPreimportJob[]>(http.get(`/projects/${projectId}/preimport`)),
  startPreimport: (projectId: string, payload: Record<string, unknown>) =>
    unwrap<MigPreimportJob>(http.post(`/projects/${projectId}/preimport`, payload)),
  getPreimportLogs: (jobId: string) => unwrap<string[]>(http.get(`/preimport/${jobId}/logs`)),
  cancelPreimport: (jobId: string) => unwrap<void>(http.post(`/preimport/${jobId}/cancel`)),
  cleanupPreimportTables: (jobId: string, tables: string[]) =>
    unwrap<{ dropped: string[]; failed: string[] }>(http.post(`/preimport/${jobId}/cleanup-tables`, { tables })),

  // Mapping Jobs
  listJobs: (projectId: string, includeDsl = false, forceRefresh = false) =>
    dedupedGet(
      `project:${projectId}:jobs:${includeDsl ? 'full' : 'lite'}`,
      8000,
      () =>
        unwrap<MigMappingJob[]>(
          http.get(`/projects/${projectId}/jobs`, { params: includeDsl ? { includeDsl: true } : {} })
        ),
      forceRefresh
    ),
  pageJobs: (
    projectId: string,
    params?: { keyword?: string; mappingType?: string; enabled?: number; page?: number; pageSize?: number }
  ) => unwrap<JobPageResult>(http.get(`/projects/${projectId}/jobs/page`, { params })),
  listIdMappingDomains: (projectId: string) =>
    unwrap<string[]>(http.get(`/projects/${projectId}/jobs/id-domains`)),
  listIdMapProviders: (projectId: string, forceRefresh = false) =>
    dedupedGet(
      `project:${projectId}:id-map-providers`,
      10000,
      () => unwrap<IdMapProviderVo[]>(http.get(`/projects/${projectId}/jobs/id-map-providers`)),
      forceRefresh
    ),
  enableJobIdMapping: (jobId: string, req?: EnableIdMappingReq) =>
    unwrap<IdMapProviderVo>(http.post(`/jobs/${jobId}/enable-id-mapping`, req || {})),
  checkTruncateTargets: (projectId: string, jobIds?: string[]) =>
    unwrap<TruncateTargetHit[]>(
      http.post(`/projects/${projectId}/jobs/truncate-check`, jobIds ? { jobIds } : {})
    ),
  getJob: (jobId: string) => unwrap<MigMappingJob>(http.get(`/jobs/${jobId}`)),
  exportJob: (jobId: string) =>
    unwrap<JobExportBundle>(http.get(`/jobs/${jobId}/export`, HEAVY_TIMEOUT)),
  exportJobs: (projectId: string, jobIds: string[], includeDicts = true) =>
    unwrap<JobExportBundle>(
      http.post(`/projects/${projectId}/jobs/export`, { jobIds, includeDicts }, HEAVY_TIMEOUT)
    ),
  importJobs: async (projectId: string, payload: ImportJobsReq) => {
    const res = await unwrap<ImportJobsResult>(
      http.post(`/projects/${projectId}/jobs/import`, payload, HEAVY_TIMEOUT)
    );
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  downloadExcelMappingTemplate: (projectId: string, includeSamples = true) =>
    downloadBinaryResponse(
      http.get(`/projects/${encodeURIComponent(projectId)}/jobs/excel/template`, {
        ...HEAVY_TIMEOUT,
        params: { includeSamples },
        responseType: 'blob',
      }),
      includeSamples ? 'mapping_template_with_samples.xlsx' : 'mapping_template_blank.xlsx',
      '下载 Excel 映射模板失败'
    ),
  exportJobExcel: (jobId: string, fallbackFileName?: string) =>
    downloadBinaryResponse(
      http.get(`/jobs/${encodeURIComponent(jobId)}/export-excel`, {
        ...HEAVY_TIMEOUT,
        responseType: 'blob',
      }),
      fallbackFileName || 'mapping_job.xlsx',
      '导出映射任务 Excel 失败'
    ),
  exportJobsExcel: (
    projectId: string,
    jobIds?: string[],
    includeDicts = true,
    fallbackFileName?: string
  ) =>
    downloadBinaryResponse(
      http.post(
        `/projects/${encodeURIComponent(projectId)}/jobs/export-excel`,
        { ...(jobIds ? { jobIds } : {}), includeDicts },
        {
          ...HEAVY_TIMEOUT,
          responseType: 'blob',
        }
      ),
      fallbackFileName || 'mapping_jobs.xlsx',
      '批量导出映射任务 Excel 失败'
    ),
  generateExcelAiPromptKit: (projectId: string, payload: ExcelAiPromptKitReq) =>
    unwrap<ExcelAiPromptKitResult>(
      http.post(`/projects/${encodeURIComponent(projectId)}/jobs/excel/ai-prompt-kit`, payload, HEAVY_TIMEOUT)
    ),
  previewExcelMappingImport: (projectId: string, file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    return unwrap<ExcelImportPreviewResult>(
      http.post(`/projects/${encodeURIComponent(projectId)}/jobs/excel/preview`, fd, {
        headers: { 'Content-Type': 'multipart/form-data' },
        timeout: HEAVY_TIMEOUT.timeout,
      })
    );
  },
  commitExcelMappingImport: async (projectId: string, payload: ExcelImportCommitReq) => {
    const res = await unwrap<ExcelImportCommitResult>(
      http.post(`/projects/${encodeURIComponent(projectId)}/jobs/excel/commit`, payload, HEAVY_TIMEOUT)
    );
    invalidateApiCache(`project:${projectId}:`);
    invalidateApiCache('dicts:');
    invalidateApiCache('system:info:');
    return res;
  },
  listProjectFieldReviews: (projectId: string, scope: 'all' | 'pending' | 'ai_draft' | 'remarked' = 'all') =>
    unwrap<ProjectFieldReviewResponse>(
      http.get(`/projects/${encodeURIComponent(projectId)}/field-reviews`, {
        params: { scope },
      })
    ),
  resolveJobFieldReviews: async (
    jobId: string,
    items: FieldReviewResolveItemReq[],
    projectId?: string,
    expectedVersion?: number
  ) => {
    const res = await unwrap<FieldReviewResolveResult>(
      http.put(`/jobs/${encodeURIComponent(jobId)}/field-reviews/resolve`, {
        items,
        ...(projectId ? { projectId } : {}),
        ...(expectedVersion !== undefined ? { expectedVersion } : {}),
      })
    );
    if (projectId) invalidateApiCache(`project:${projectId}:`);
    else invalidateApiCache('project:');
    return res;
  },
  exportProjectFieldReviewsExcel: (
    projectId: string,
    scope: 'all' | 'pending' | 'ai_draft' | 'remarked' = 'all',
    fallbackFileName?: string,
    filters?: { jobId?: string; keyword?: string }
  ) =>
    downloadBinaryResponse(
      http.get(`/projects/${encodeURIComponent(projectId)}/field-reviews/export`, {
        ...HEAVY_TIMEOUT,
        params: {
          scope,
          ...(filters?.jobId ? { jobId: filters.jobId } : {}),
          ...(filters?.keyword && filters.keyword.trim() ? { keyword: filters.keyword.trim() } : {}),
        },
        responseType: 'blob',
      }),
      fallbackFileName || 'field_review_checklist.xlsx',
      '导出待确认字段清单失败'
    ),
  createJob: async (payload: Partial<MigMappingJob>, changeNote?: string) => {
    const res = await unwrap<MigMappingJob>(http.post('/jobs', payload, { params: changeNote ? { changeNote } : {} }));
    if (payload.projectId) invalidateApiCache(`project:${payload.projectId}:`);
    return res;
  },
  updateJob: async (
    jobId: string,
    payload: Partial<MigMappingJob>,
    changeNote?: string,
    autoSave = false,
    forceSave = false,
    expectedVersion?: number
  ) => {
    const res = await unwrap<MigMappingJob>(
      http.put(`/jobs/${jobId}`, payload, {
        params: {
          ...(changeNote ? { changeNote } : {}),
          ...(autoSave ? { autoSave: true } : {}),
          ...(forceSave ? { forceSave: true } : {}),
          ...(expectedVersion !== undefined && expectedVersion !== null ? { expectedVersion } : {}),
        },
      })
    );
    const pid = payload.projectId || res?.projectId;
    invalidateApiCache(pid ? `project:${pid}:` : 'project:');
    return res;
  },
  deleteJob: async (jobId: string, projectId?: string) => {
    await unwrap<void>(http.delete(`/jobs/${jobId}`));
    invalidateApiCache(projectId ? `project:${projectId}:` : 'project:');
  },
  cloneJob: async (jobId: string, body?: { jobCode?: string; jobName?: string }) => {
    const res = await unwrap<MigMappingJob>(http.post(`/jobs/${jobId}/clone`, body || {}));
    invalidateApiCache(res?.projectId ? `project:${res.projectId}:` : 'project:');
    return res;
  },
  batchUpdateJobConfig: async (projectId: string, body: BatchUpdateJobConfigRequest) => {
    const res = await unwrap<BatchUpdateJobConfigResult>(
      http.post(`/projects/${projectId}/jobs/batch-update-config`, body, HEAVY_TIMEOUT)
    );
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  batchLintJobs: (projectId: string, jobIds?: string[]) =>
    unwrap<BatchLintResult>(
      http.post(`/projects/${projectId}/jobs/batch-lint`, jobIds ? { jobIds } : {}, HEAVY_TIMEOUT)
    ),
  batchDeleteJobs: async (projectId: string, jobIds: string[]) => {
    const res = await unwrap<{ deletedCount: number }>(
      http.post(`/projects/${projectId}/jobs/batch-delete`, { jobIds }, HEAVY_TIMEOUT)
    );
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  listDeletedJobs: (projectId: string) =>
    unwrap<MigMappingJob[]>(http.get(`/projects/${projectId}/jobs/recycle-bin`)),
  restoreJob: async (jobId: string) => {
    const res = await unwrap<MigMappingJob>(http.post(`/jobs/${jobId}/restore`));
    invalidateApiCache(res?.projectId ? `project:${res.projectId}:` : 'project:');
    return res;
  },
  batchRestoreJobs: async (projectId: string, jobIds: string[]) => {
    const res = await unwrap<{ restoredCount: number }>(
      http.post(`/projects/${projectId}/jobs/batch-restore`, { jobIds }, HEAVY_TIMEOUT)
    );
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  batchSetJobsEnabled: async (projectId: string, jobIds: string[], enabled: 0 | 1) => {
    const res = await unwrap<{ updatedCount: number }>(
      http.post(`/projects/${projectId}/jobs/batch-enabled`, { jobIds, enabled }, HEAVY_TIMEOUT)
    );
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  batchUpdateJobLayouts: (
    projectId: string,
    items: Array<{ id: string; uiLayoutJson: string }>
  ) =>
    unwrap<{ updatedCount: number }>(
      http.post(`/projects/${projectId}/jobs/batch-layout`, { items })
    ),
  autoMatch: (
    sourceCols: Array<{ name: string; comment?: string; canonicalType?: string }>,
    targetCols: Array<{ name: string; comment?: string; canonicalType?: string }>,
    context?: { sourceTable?: string; targetTable?: string; projectId?: string; excludeJobId?: string }
  ) =>
    unwrap<AutoMatchPairResult[]>(
      http.post('/jobs/auto-match', { sourceCols, targetCols, ...(context || {}) })
    ),
  getProjectMappingMemory: (projectId: string, excludeJobId?: string) =>
    unwrap<ProjectMappingMemoryVo>(
      http.get(`/projects/${projectId}/mapping-memory`, {
        params: excludeJobId ? { excludeJobId } : {},
      })
    ),
  profileSource: (projectId: string, source: MappingJobDsl['source'], sampleSize = 500) =>
    unwrap<SourceProfileResult>(
      http.post('/jobs/profile-source', { projectId, source, sampleSize }, HEAVY_TIMEOUT)
    ),
  evalExprSandbox: (payload: {
    expr: string;
    mode?: 'condition' | 'expr';
    projectId?: string;
    rows?: Record<string, unknown>[];
    contextVars?: Array<{ name: string; expr: string }>;
    targetRows?: Record<string, unknown>[];
  }) =>
    unwrap<{ results: Array<{ ok: boolean; value?: string; error?: string; ctxValues?: Record<string, string | null>; ctxErrors?: Record<string, string> }> }>(
      http.post('/jobs/eval-expr', payload)
    ),
  probeSqlColumns: (projectId: string, source: MappingJobDsl['source']) =>
    unwrap<ColumnMeta[]>(http.post('/jobs/probe-sql-columns', { projectId, source })),
  lintJobDsl: (projectId: string, dslJson: string) =>
    unwrap<ServerLintResult>(http.post('/jobs/lint', { projectId, dslJson })),
  suggestWidenDdl: (
    projectId: string,
    items: Array<{
      targetTable: string;
      targetSchema?: string;
      targetCol: string;
      measuredLen: number;
      currentCap: number;
    }>
  ) => unwrap<WidenDdlResult>(http.post('/jobs/suggest-widen-ddl', { projectId, items })),
  getRecentDirtySamples: (jobId: string, limit = 10) =>
    unwrap<RecentDirtySamplesVo>(http.get(`/jobs/${jobId}/recent-dirty-samples`, { params: { limit } })),
  unionAlign: (payload: UnionAlignRequest) =>
    unwrap<UnionAlignResult>(http.post('/jobs/union-align', payload)),
  validateExpr: (expr: string, mode: 'condition' | 'expr' = 'expr') =>
    unwrap<{ valid: boolean; severity: 'ok' | 'warning' | 'error'; message: string; variables: string[] }>(
      http.post('/jobs/validate-expr', { expr, mode })
    ),
  validatePostSql: (payload: {
    projectId: string;
    targetSchema?: string;
    targetTable?: string;
    phase?: 'PRE' | 'POST';
    sql: string;
  }) => unwrap<PostSqlValidateResult>(http.post('/jobs/post-sql/validate', payload)),
  executePostSqlOnce: (payload: {
    projectId: string;
    targetSchema?: string;
    targetTable?: string;
    phase?: 'PRE' | 'POST';
    name?: string;
    sql: string;
    timeoutSec?: number;
  }) => unwrap<PostSqlRunResult>(http.post('/jobs/post-sql/execute', payload, HEAVY_TIMEOUT)),
  validateExprBatch: (items: Array<{ key: string; expr: string; mode?: 'condition' | 'expr' }>) => {
    const inflightKey = `post:validate-expr-batch:${JSON.stringify(items)}`;
    const existing = apiInFlight.get(inflightKey);
    if (existing) {
      return existing as Promise<
        Record<string, { valid: boolean; severity: 'ok' | 'warning' | 'error'; message: string; variables: string[] }>
      >;
    }
    const p = unwrap<
      Record<string, { valid: boolean; severity: 'ok' | 'warning' | 'error'; message: string; variables: string[] }>
    >(http.post('/jobs/validate-expr/batch', { items })).finally(() => {
      if (apiInFlight.get(inflightKey) === p) {
        apiInFlight.delete(inflightKey);
      }
    });
    apiInFlight.set(inflightKey, p);
    return p;
  },
  dryRunJob: (
    jobId: string,
    dslJson?: string,
    sampleSize = 20,
    sandboxWrite = false,
    extra?: { sampleWhere?: string; customSourceRows?: Record<string, unknown>[] }
  ) =>
    unwrap<DryRunResult>(
      http.post(
        `/jobs/${jobId}/dry-run`,
        {
          dslJson,
          sampleSize,
          sandboxWrite,
          ...(extra || {}),
        },
        { timeout: 120000 }
      )
    ),
  previewSource: (projectId: string, source: MappingJobDsl['source'], limit = 10) =>
    unwrap<{ sql: string; columns: string[]; rows: Record<string, unknown>[]; disambiguatedColumns?: string[] }>(
      http.post('/jobs/preview-source', { projectId, source, limit })
    ),
  listSnapshots: (jobId: string) => unwrap<MigMappingSnapshot[]>(http.get(`/jobs/${jobId}/snapshots`)),
  rollbackSnapshot: (jobId: string, snapshotId: string) =>
    unwrap<MigMappingJob>(http.post(`/jobs/${jobId}/snapshots/${snapshotId}/rollback`)),

  // Batches
  listBatches: (projectId: string, forceRefresh = false, limit?: number) =>
    dedupedGet(
      `project:${projectId}:batches:${limit ?? 'all'}`,
      5000,
      () =>
        unwrap<MigExecBatch[]>(
          http.get(`/projects/${projectId}/batches`, {
            params: limit && limit > 0 ? { limit } : undefined,
          })
        ),
      forceRefresh
    ),
  startBatch: async (projectId: string, selectedJobIds?: string[]) => {
    const res = await unwrap<MigExecBatch>(http.post(`/projects/${projectId}/batches`, selectedJobIds ? { selectedJobIds } : {}));
    invalidateApiCache(`project:${projectId}:batches`);
    return res;
  },
  getBatchDetail: (batchId: string) => unwrap<BatchDetailPayload>(http.get(`/batches/${batchId}`)),
  getShardDetail: (shardId: string) => unwrap<MigExecShard>(http.get(`/shards/${shardId}`)),
  pauseBatch: (batchId: string) => unwrap<void>(http.post(`/batches/${batchId}/pause`)),
  resumeBatch: (batchId: string) => unwrap<MigExecBatch>(http.post(`/batches/${batchId}/resume`)),
  cancelBatch: (batchId: string) => unwrap<void>(http.post(`/batches/${batchId}/cancel`)),

  // Dirty Records & Verification
  listDirtyRecords: (batchId: string, params?: { targetTable?: string; fixStatus?: string; errorType?: string }) =>
    unwrap<MigDirtyRecord[]>(http.get(`/batches/${batchId}/dirty-records`, { params })),
  pageDirtyRecords: (
    batchId: string,
    params?: { targetTable?: string; fixStatus?: string; errorType?: string; page?: number; pageSize?: number }
  ) => unwrap<DirtyPageResult>(http.get(`/batches/${batchId}/dirty-records/page`, { params })),
  getDirtyRecordDetail: (dirtyId: string) =>
    unwrap<MigDirtyRecord>(http.get(`/dirty-records/${dirtyId}`)),
  fixRetryDirty: (dirtyId: string, fixedFields: Record<string, unknown>) =>
    unwrap<MigDirtyRecord>(http.post(`/dirty-records/${dirtyId}/fix-retry`, fixedFields)),
  ignoreDirty: (dirtyId: string) => unwrap<MigDirtyRecord>(http.post(`/dirty-records/${dirtyId}/ignore`)),
  batchIgnoreDirty: (batchId: string, ids: string[]) =>
    unwrap<{ ignoredCount: number }>(
      http.post(`/batches/${batchId}/dirty-records/batch-ignore`, { ids }, HEAVY_TIMEOUT)
    ),
  batchRetryDirty: (batchId: string, ids: string[]) =>
    unwrap<{ total: number; success: number; failed: number }>(
      http.post(`/batches/${batchId}/dirty-records/batch-retry`, { ids }, HEAVY_TIMEOUT)
    ),
  retryAllDirty: (batchId: string) =>
    unwrap<{ total: number; success: number; failed: number }>(http.post(`/batches/${batchId}/dirty-records/retry-all`, undefined, HEAVY_TIMEOUT)),
  getDirtySummary: (batchId: string) =>
    unwrap<DirtyErrorSummaryItem[]>(http.get(`/batches/${batchId}/dirty-records/summary`)),
  retransformReplayDirty: (batchId: string, body: RetransformReplayRequest) =>
    unwrap<DirtyBatchReplayResult>(
      http.post(`/batches/${batchId}/dirty-records/retransform-replay`, body, HEAVY_TIMEOUT)
    ),
  batchPatchReplayDirty: (batchId: string, body: BatchPatchReplayRequest) =>
    unwrap<DirtyBatchReplayResult>(
      http.post(`/batches/${batchId}/dirty-records/batch-patch-replay`, body, HEAVY_TIMEOUT)
    ),
  runVerify: (batchId: string, targetTables?: string[]) =>
    unwrap<MigVerifyReport[]>(
      http.post(
        `/batches/${batchId}/verify`,
        targetTables && targetTables.length > 0 ? { targetTables } : {},
        HEAVY_TIMEOUT
      )
    ),
  getVerifyReport: (batchId: string) => unwrap<MigVerifyReport[]>(http.get(`/batches/${batchId}/verify-report`)),
  getVerifyCsvExportUrl: (batchId: string) => `/api/batches/${encodeURIComponent(batchId)}/verify/export-csv`,

  // Batch 1:1 Job Generator & Watermarks
  batchPreviewJobs: (projectId: string, forceRefresh = false) =>
    dedupedGet(
      `project:${projectId}:batch-preview`,
      20000,
      () =>
        unwrap<BatchPreviewResult>(
          http.get(
            `/projects/${projectId}/jobs/batch-preview`,
            forceRefresh ? { ...HEAVY_TIMEOUT, params: { refresh: true } } : HEAVY_TIMEOUT
          )
        ),
      forceRefresh
    ),
  batchGenerateJobs: async (
    projectId: string,
    payload: {
      items: Array<{ sourceTable: string; targetTable?: string; jobName?: string }>;
      writeMode?: string;
      preCleanMode?: string;
      batchSize?: number;
      defaultNullFallback?: boolean;
    }
  ) => {
    const res = await unwrap<BatchGenerateResult>(
      http.post(`/projects/${projectId}/jobs/batch-generate`, payload, HEAVY_TIMEOUT)
    );
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  listWatermarks: (projectId: string) =>
    unwrap<MigJobWatermark[]>(http.get(`/projects/${projectId}/watermarks`)),
  resetWatermark: (projectId: string, jobId: string) =>
    unwrap<void>(http.delete(`/projects/${projectId}/jobs/${jobId}/watermark`)),

  getTableSequenceConfig: (projectId: string) =>
    unwrap<TableSequenceConfig>(http.get(`/projects/${projectId}/table-sequence`)),
  saveTableSequenceConfig: async (projectId: string, payload: TableSequenceConfig) => {
    const res = await unwrap<TableSequenceConfig>(http.put(`/projects/${projectId}/table-sequence`, payload));
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  previewTableSequence: (projectId: string, draftConfig?: TableSequenceConfig) => {
    const fetcher = () =>
      unwrap<TableSequencePreviewRes>(
        http.post(`/projects/${projectId}/table-sequence/preview`, draftConfig ?? {})
      );
    if (!draftConfig) {
      return dedupedGet(`project:${projectId}:table-seq-preview`, 30000, fetcher);
    }
    return fetcher();
  },

  // DDL Structure Migration
  previewDdl: (
    projectId: string,
    payload: {
      sourceTables: string[];
      varcharScale?: number;
      targetTablePrefix?: string;
      casePolicy?: string;
      includeComments?: boolean;
      forceRefresh?: boolean;
    }
  ) => unwrap<DdlTablePreview[]>(http.post(`/projects/${projectId}/ddl/preview`, payload, HEAVY_TIMEOUT)),
  listDdlSequences: (projectId: string, refresh = false) =>
    unwrap<DdlSequenceSummary[]>(
      http.get(`/projects/${projectId}/ddl/sequences`, {
        params: refresh ? { refresh: true } : undefined,
      })
    ),
  previewDdlSequences: (
    projectId: string,
    payload: {
      sourceSequences?: string[];
      targetTablePrefix?: string;
      casePolicy?: string;
      startOffset?: number;
      forceRefresh?: boolean;
    }
  ) =>
    unwrap<DdlSequencePreview[]>(
      http.post(`/projects/${projectId}/ddl/preview-sequences`, payload, HEAVY_TIMEOUT)
    ),
  executeDdl: async (
    projectId: string,
    payload: {
      ddlType: 'ALL' | 'CREATE_TABLE' | 'CREATE_INDEX' | 'CREATE_SEQUENCE' | 'COMMENT' | 'ALTER_TABLE';
      dropIfExists?: boolean;
      items: Array<{ sourceTable: string; targetTable: string; sqls: string[] }>;
    }
  ) => {
    const res = await unwrap<DdlExecuteResult>(http.post(`/projects/${projectId}/ddl/execute`, payload, HEAVY_TIMEOUT));
    invalidateApiCache('meta:');
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  listDdlHistory: (projectId: string) =>
    unwrap<MigDdlHistory[]>(http.get(`/projects/${projectId}/ddl/history`)),

  // Intranet IP Operation Audit Logs
  pageAuditLogs: (
    params?: {
      clientIp?: string;
      module?: string;
      action?: string;
      status?: string;
      keyword?: string;
      startTime?: string;
      endTime?: string;
      page?: number;
      pageSize?: number;
    },
    signal?: AbortSignal
  ) => unwrap<AuditPageResult>(http.get('/audit-logs/page', { params, signal })),
  listAuditActions: (module?: string) =>
    unwrap<string[]>(http.get('/audit-logs/actions', { params: module ? { module } : undefined })),
  getClientIp: () =>
    unwrap<{ clientIp: string; operatorName?: string }>(http.get('/audit-logs/client-ip')),
  listAuditOperators: () =>
    unwrap<AuditOperatorDirectoryView>(http.get('/audit-logs/operators')),
  upsertAuditOperator: (payload: { ip: string; name: string }) =>
    unwrap<AuditOperatorDirectoryView>(http.post('/audit-logs/operators', payload)),
  deleteAuditOperator: (ip: string) =>
    unwrap<AuditOperatorDirectoryView>(http.delete('/audit-logs/operators', { params: { ip } })),
  importAuditOperatorsText: (payload: { text: string; mode: 'MERGE' | 'REPLACE' }) =>
    unwrap<AuditOperatorImportResult>(http.post('/audit-logs/operators/import-text', payload)),
  resetAuditOperators: () =>
    unwrap<AuditOperatorDirectoryView>(http.post('/audit-logs/operators/reset')),

  // Migration Coverage Audit (Table & Column Lineage)
  getTableCoverage: (projectId: string, refresh = false, summaryOnly = false, cacheOnly = false) =>
    dedupedGet(
      `project:${projectId}:coverage:${summaryOnly ? 'summary' : 'full'}${cacheOnly ? ':cacheOnly' : ''}`,
      15000,
      () =>
        unwrap<TableCoverageReport>(
          http.get(`/projects/${projectId}/coverage`, {
            ...HEAVY_TIMEOUT,
            params: {
              ...(refresh ? { refresh: true } : {}),
              ...(summaryOnly ? { summaryOnly: true } : {}),
              ...(cacheOnly ? { cacheOnly: true } : {}),
            },
          })
        ),
      refresh
    ),
  updateIgnoredTables: async (
    projectId: string,
    payload: { tables: string[]; ignored: boolean; reason?: string }
  ) => {
    const res = await unwrap<{ updated: number }>(http.put(`/projects/${projectId}/coverage/ignore`, payload));
    invalidateApiCache(`project:${projectId}:`);
    return res;
  },
  getColumnCoverage: (projectId: string, tableName: string, refresh = false) =>
    unwrap<ColumnCoverageDetail>(
      http.get(`/projects/${projectId}/coverage/tables/${encodeURIComponent(tableName)}/columns`, {
        ...HEAVY_TIMEOUT,
        params: refresh ? { refresh: true } : {},
      })
    ),
  exportCoverageCsv: async (projectId: string): Promise<Blob> => {
    const res = await http.get(`/projects/${projectId}/coverage/export`, {
      ...HEAVY_TIMEOUT,
      responseType: 'blob',
    });
    const contentType = String(res.headers?.['content-type'] || '');
    if (contentType.includes('application/json')) {
      const text = await (res.data as Blob).text();
      let msg = '导出盘点 CSV 失败';
      try {
        const parsed = JSON.parse(text);
        if (parsed?.message) msg = parsed.message;
      } catch {
        // fallback message
      }
      throw new Error(msg);
    }
    return res.data as Blob;
  },

  // Project Full-Chain Lineage (X-Ray)
  getProjectLineage: (projectId: string, refresh = false) =>
    unwrap<ProjectLineageGraph>(
      http.get(`/projects/${projectId}/lineage`, {
        ...HEAVY_TIMEOUT,
        params: refresh ? { refresh: true } : {},
      })
    ),

  // System MetaStore (Control-Plane Storage)
  getMetaStoreStatus: () => unwrap<MetaStoreStatus>(http.get('/system/meta-store')),
  testMetaStoreTarget: (payload: MetaStoreSwitchReq) =>
    unwrap<TestConnectionResult>(http.post('/system/meta-store/test', payload)),
  switchMetaStore: (payload: MetaStoreSwitchReq) =>
    unwrap<MetaStoreSwitchResult>(http.post('/system/meta-store/switch', payload, HEAVY_TIMEOUT)),
  getMetaStoreDdl: (dbType: string, schema?: string) =>
    unwrap<MetaStoreDdlVo>(
      http.get('/system/meta-store/ddl', { params: { dbType, ...(schema ? { schema } : {}) } })
    ),
  getMetaBackups: () => unwrap<MetaBackupOverview>(http.get('/system/meta-store/backups')),
  updateMetaBackupConfig: (payload: MetaBackupConfig) =>
    unwrap<MetaBackupConfig>(http.put('/system/meta-store/backups/config', payload)),
  triggerMetaBackup: (reason?: string, force = true) =>
    unwrap<MetaBackupTriggerResult>(
      http.post('/system/meta-store/backups/trigger', null, {
        params: { ...(reason ? { reason } : {}), force },
        timeout: HEAVY_TIMEOUT.timeout,
      })
    ),
  inspectMetaBackup: (backupId: string) =>
    unwrap<MetaBackupDetail>(http.get(`/system/meta-store/backups/${encodeURIComponent(backupId)}`)),
  uploadMetaBackup: (file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    return unwrap<MetaBackupRecord>(
      http.post('/system/meta-store/backups/upload', fd, {
        headers: { 'Content-Type': 'multipart/form-data' },
        timeout: HEAVY_TIMEOUT.timeout,
      })
    );
  },
  restoreMetaBackup: (backupId: string, payload: MetaBackupRestoreReq) =>
    unwrap<MetaBackupRestoreResult>(
      http.post(`/system/meta-store/backups/${encodeURIComponent(backupId)}/restore`, payload, HEAVY_TIMEOUT)
    ),
  deleteMetaBackup: (backupId: string) =>
    unwrap<void>(http.delete(`/system/meta-store/backups/${encodeURIComponent(backupId)}`)),
  getMetaBackupDownloadUrl: (backupId: string, format: 'json' | 'gz' = 'json') =>
    `/api/system/meta-store/backups/${encodeURIComponent(backupId)}/download?format=${format}`,

  // AI / MCP Access Hub
  getMcpOverview: () => unwrap<McpOverviewPayload>(http.get('/mcp/overview')),
  updateMcpConfig: (payload: { enabled?: boolean; token?: string; clearToken?: boolean }) =>
    unwrap<McpPolicyView>(http.put('/mcp/config', payload)),
  testMcpTool: (toolName: string, args: Record<string, unknown>, profile: 'default' | 'readonly' = 'default') =>
    unwrap<Record<string, unknown>>(
      http.post(`/mcp/tools/${encodeURIComponent(toolName)}/test`, args, {
        ...HEAVY_TIMEOUT,
        params: { profile },
      })
    ),
};
