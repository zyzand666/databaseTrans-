import type { DictGroupVo, MappingJobDsl } from '../types/migrator';

export interface ParsedImportJobPreview {
  index: number;
  jobCode: string;
  jobName: string;
  mappingType: string;
  enabled: number;
  sourceLabel: string;
  targetLabels: string[];
  fieldCount: number;
  dependsOn: string[];
  dsl: MappingJobDsl | null;
  dslJson: string;
  rawJob: Record<string, unknown>;
}

export interface ParsedJobBundle {
  exportScope: string;
  sourceProjectName?: string;
  sourceSchema?: string;
  targetSchema?: string;
  exportedAt?: string;
  jobs: ParsedImportJobPreview[];
  dicts: DictGroupVo[];
  rawPayload: Record<string, unknown>;
}

export function sanitizeDownloadFileName(raw: string, fallback = 'mapping_job'): string {
  const cleaned = (raw || '')
    .trim()
    .replace(/[\\/:*?"<>|\r\n]+/g, '_')
    .replace(/\s+/g, '_')
    .slice(0, 80);
  return cleaned || fallback;
}

export function downloadJsonFile(data: unknown, fileName: string): void {
  const blob = new Blob([JSON.stringify(data, null, 2)], {
    type: 'application/json;charset=utf-8',
  });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = fileName.endsWith('.json') ? fileName : `${fileName}.json`;
  a.click();
  URL.revokeObjectURL(url);
}

function inferMappingTypeFromDsl(dsl: MappingJobDsl | null, fallback?: string): string {
  if (!dsl) return fallback || 'ONE_TO_ONE';
  let srcCount = 1;
  const mode = (dsl.source?.mode || 'SINGLE').toUpperCase();
  if (mode === 'JOIN' && Array.isArray(dsl.source?.joins)) {
    srcCount += dsl.source.joins.length;
  } else if (mode === 'UNION' && Array.isArray(dsl.source?.unionSources)) {
    srcCount = Math.max(1, dsl.source.unionSources.length);
  } else if (mode === 'CUSTOM_SQL' && typeof dsl.source?.customSql === 'string') {
    const upper = dsl.source.customSql.toUpperCase();
    if (upper.includes(' JOIN ') || upper.includes(' UNION ')) {
      srcCount = 2;
    }
  }
  const tgtCount = Array.isArray(dsl.targets) ? dsl.targets.length : 1;
  if (srcCount === 1 && tgtCount === 1) return 'ONE_TO_ONE';
  if (srcCount > 1 && tgtCount === 1) return 'N_TO_ONE';
  if (srcCount === 1 && tgtCount > 1) return 'ONE_TO_N';
  return 'M_TO_N';
}

function summarizeDsl(dsl: MappingJobDsl | null): {
  sourceLabel: string;
  targetLabels: string[];
  fieldCount: number;
} {
  if (!dsl) {
    return { sourceLabel: '', targetLabels: [], fieldCount: 0 };
  }
  let sourceLabel = '';
  const mode = (dsl.source?.mode || 'SINGLE').toUpperCase();
  if (mode === 'JOIN' && dsl.source?.baseTable?.table) {
    const joins = (dsl.source.joins || []).map((j) => j.table).filter(Boolean);
    sourceLabel = [dsl.source.baseTable.table, ...joins].join(' ⋈ ');
  } else if (mode === 'UNION') {
    const unions = (dsl.source?.unionSources || []).map((u) => u.table).filter(Boolean);
    sourceLabel = unions.length > 0 ? unions.join(' ∪ ') : '多表 UNION';
  } else if (mode === 'CUSTOM_SQL') {
    sourceLabel = '自定义 SQL';
  } else if (dsl.source?.baseTable?.table) {
    sourceLabel = dsl.source.baseTable.table;
  }
  const targets = Array.isArray(dsl.targets) ? dsl.targets : [];
  const targetLabels = targets.map((t) => t.table).filter(Boolean);
  const fieldCount = targets.reduce(
    (sum, t) => sum + (Array.isArray(t.fieldMappings) ? t.fieldMappings.length : 0),
    0
  );
  return { sourceLabel, targetLabels, fieldCount };
}

function parseSingleJobEntry(raw: Record<string, unknown>, index: number): ParsedImportJobPreview {
  let dslJson = '';
  let dsl: MappingJobDsl | null = null;

  if (typeof raw.dslJson === 'string' && raw.dslJson.trim()) {
    dslJson = raw.dslJson.trim();
    try {
      dsl = JSON.parse(dslJson) as MappingJobDsl;
    } catch {
      dsl = null;
    }
  } else if (raw.dslJson && typeof raw.dslJson === 'object') {
    dsl = raw.dslJson as MappingJobDsl;
    dslJson = JSON.stringify(dsl);
  } else if (raw.dsl && typeof raw.dsl === 'object') {
    dsl = raw.dsl as MappingJobDsl;
    dslJson = JSON.stringify(dsl);
  } else if (typeof raw.dsl === 'string' && raw.dsl.trim()) {
    dslJson = raw.dsl.trim();
    try {
      dsl = JSON.parse(dslJson) as MappingJobDsl;
    } catch {
      dsl = null;
    }
  }

  const jobCode =
    (typeof raw.jobCode === 'string' && raw.jobCode.trim()) ||
    (dsl?.jobCode && dsl.jobCode.trim()) ||
    '';
  const jobName =
    (typeof raw.jobName === 'string' && raw.jobName.trim()) ||
    (dsl?.jobName && dsl.jobName.trim()) ||
    jobCode ||
    `导入任务 #${index + 1}`;

  let dependsOn: string[] = [];
  if (typeof raw.dependsOnJson === 'string' && raw.dependsOnJson.trim()) {
    try {
      const parsed = JSON.parse(raw.dependsOnJson);
      if (Array.isArray(parsed)) {
        dependsOn = parsed.filter((x): x is string => typeof x === 'string' && x.trim().length > 0);
      }
    } catch {
      // ignore invalid dependsOnJson
    }
  } else if (Array.isArray(raw.dependsOn)) {
    dependsOn = raw.dependsOn.filter((x): x is string => typeof x === 'string' && x.trim().length > 0);
  } else if (Array.isArray(dsl?.dependsOn)) {
    dependsOn = dsl!.dependsOn.filter(Boolean);
  }

  const enabled = raw.enabled === 0 || raw.enabled === false ? 0 : 1;
  const { sourceLabel, targetLabels, fieldCount } = summarizeDsl(dsl);
  const mappingType = inferMappingTypeFromDsl(
    dsl,
    typeof raw.mappingType === 'string' ? raw.mappingType : undefined
  );

  return {
    index,
    jobCode,
    jobName,
    mappingType,
    enabled,
    sourceLabel,
    targetLabels,
    fieldCount,
    dependsOn,
    dsl,
    dslJson,
    rawJob: raw,
  };
}

export function parseImportedJobPayload(input: unknown): ParsedJobBundle {
  if (!input || typeof input !== 'object' || Array.isArray(input)) {
    throw new Error('JSON 根节点必须为对象，请上传由本平台导出的映射任务或批次模板 JSON 文件');
  }
  const obj = input as Record<string, unknown>;
  let rawJobList: Record<string, unknown>[] = [];
  let exportScope = typeof obj.exportScope === 'string' ? obj.exportScope : '';

  if (Array.isArray(obj.jobs)) {
    rawJobList = obj.jobs.filter(
      (x): x is Record<string, unknown> => Boolean(x && typeof x === 'object' && !Array.isArray(x))
    );
    if (!exportScope) {
      exportScope = rawJobList.length === 1 ? 'SINGLE_JOB' : 'PROJECT_TEMPLATE';
    }
  } else if (obj.job && typeof obj.job === 'object' && !Array.isArray(obj.job)) {
    rawJobList = [obj.job as Record<string, unknown>];
    if (!exportScope) exportScope = 'SINGLE_JOB';
  } else if ('dslJson' in obj || 'dsl' in obj) {
    rawJobList = [obj];
    if (!exportScope) exportScope = 'SINGLE_JOB';
  } else if ('source' in obj && 'targets' in obj) {
    rawJobList = [
      {
        jobCode: obj.jobCode,
        jobName: obj.jobName,
        enabled: 1,
        dsl: obj,
        dependsOn: obj.dependsOn,
      },
    ];
    if (!exportScope) exportScope = 'BARE_DSL';
  } else {
    throw new Error('无法识别的 JSON 格式：未找到 jobs / job / dslJson / source+targets 定义');
  }

  if (rawJobList.length === 0) {
    throw new Error('该 JSON 文件中不包含任何映射任务');
  }

  const jobs = rawJobList.map((raw, idx) => parseSingleJobEntry(raw, idx));
  const invalidIdx = jobs.findIndex((j) => !j.dsl || !Array.isArray(j.dsl.targets) || j.dsl.targets.length === 0);
  if (invalidIdx >= 0) {
    throw new Error(`第 ${invalidIdx + 1} 条任务「${jobs[invalidIdx].jobName}」缺少有效的映射规则或目标表配置`);
  }

  const dicts: DictGroupVo[] = Array.isArray(obj.dicts)
    ? (obj.dicts.filter(
        (d): d is DictGroupVo =>
          Boolean(d && typeof d === 'object' && typeof (d as DictGroupVo).dictCode === 'string')
      ) as DictGroupVo[])
    : [];

  return {
    exportScope,
    sourceProjectName: typeof obj.projectName === 'string' ? obj.projectName : undefined,
    sourceSchema: typeof obj.sourceSchema === 'string' ? obj.sourceSchema : undefined,
    targetSchema: typeof obj.targetSchema === 'string' ? obj.targetSchema : undefined,
    exportedAt: typeof obj.exportedAt === 'string' ? obj.exportedAt : undefined,
    jobs,
    dicts,
    rawPayload: obj,
  };
}
