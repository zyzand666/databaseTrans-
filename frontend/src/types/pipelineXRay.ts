export type BottleneckType =
  | 'SOURCE_READ'
  | 'LOOKUP'
  | 'TRANSFORM'
  | 'TARGET_WRITE'
  | 'TARGET_COMMIT'
  | 'BALANCED';

export interface PipelineProfileSummary {
  readMs: number;
  lookupMs: number;
  transformMs: number;
  writeMs: number;
  commitMs: number;
  wallClockMs: number;
  readStarveMs: number;
  writeBackpressureMs: number;
  readerBackpressureMs: number;
  readPct: number;
  lookupPct: number;
  transformPct: number;
  writePct: number;
  commitPct: number;
  primaryBottleneck: BottleneckType;
  bottleneckLabel: string;
  summary: string;
  prescriptions: string[];
  shardCount: number;
  skewRatio?: number | null;
}

export interface PipelineProbeRequest {
  sampleRows?: number;
  testTargetWrite?: boolean;
  targetWriteRows?: number;
}

export type ProbeStageStatus = 'OK' | 'SKIPPED' | 'FAILED' | 'FALLBACK' | string;

export type ProbeBottleneckPhase =
  | 'SOURCE_READ'
  | 'TRANSFORM'
  | 'TARGET_WRITE'
  | 'BALANCED'
  | string;

export interface PipelineProbeSourceRead {
  status: ProbeStageStatus;
  sampleRows: number;
  ttfbMs: number;
  elapsedMs: number;
  rowsPerSec: number;
  estimatedMbPerSec: number;
  message?: string | null;
}

export interface PipelineProbeTransform {
  status: ProbeStageStatus;
  sampleRows: number;
  elapsedMs: number;
  rowsPerSec: number;
  zeroAviatorFastPath: boolean;
  hasLookups: boolean;
  message?: string | null;
}

export interface PipelineProbeTargetWrite {
  status: ProbeStageStatus;
  sampleRows: number;
  elapsedMs: number;
  rttMs: number;
  rowsPerSec: number;
  rolledBack: boolean;
  writeModeTested?: string | null;
  message?: string | null;
}

export interface PipelineProbeResult {
  jobId: string;
  jobCode: string;
  jobName: string;
  sourceTable?: string | null;
  targetTable?: string | null;
  probedAt: string;
  totalElapsedMs: number;
  sourceRead: PipelineProbeSourceRead;
  transform: PipelineProbeTransform;
  targetWrite: PipelineProbeTargetWrite;
  bottleneckPhase: ProbeBottleneckPhase;
  bottleneckLabel: string;
  diagnosis: string;
  prescriptions: string[];
  estimatedSourceTotalRows?: number | null;
  estimatedMinEtaSeconds?: number | null;
  recommendedShards?: number | null;
}

export interface PipelineStageMeta {
  key: 'read' | 'lookup' | 'transform' | 'write' | 'commit';
  bottleneckKey: Exclude<BottleneckType, 'BALANCED'>;
  label: string;
  shortLabel: string;
  color: string;
  msField: 'readMs' | 'lookupMs' | 'transformMs' | 'writeMs' | 'commitMs';
  pctField: 'readPct' | 'lookupPct' | 'transformPct' | 'writePct' | 'commitPct';
}

export const PIPELINE_STAGES: PipelineStageMeta[] = [
  {
    key: 'read',
    bottleneckKey: 'SOURCE_READ',
    label: '源库读取',
    shortLabel: '源库瓶颈',
    color: '#2563eb',
    msField: 'readMs',
    pctField: 'readPct',
  },
  {
    key: 'lookup',
    bottleneckKey: 'LOOKUP',
    label: '跨库反查',
    shortLabel: '反查瓶颈',
    color: '#7c3aed',
    msField: 'lookupMs',
    pctField: 'lookupPct',
  },
  {
    key: 'transform',
    bottleneckKey: 'TRANSFORM',
    label: '规则转换',
    shortLabel: '转换瓶颈',
    color: '#f59e0b',
    msField: 'transformMs',
    pctField: 'transformPct',
  },
  {
    key: 'write',
    bottleneckKey: 'TARGET_WRITE',
    label: '目标写入',
    shortLabel: '写入瓶颈',
    color: '#10b981',
    msField: 'writeMs',
    pctField: 'writePct',
  },
  {
    key: 'commit',
    bottleneckKey: 'TARGET_COMMIT',
    label: '事务提交',
    shortLabel: '提交瓶颈',
    color: '#4f46e5',
    msField: 'commitMs',
    pctField: 'commitPct',
  },
];

const VALID_BOTTLENECKS = new Set<BottleneckType>([
  'SOURCE_READ',
  'LOOKUP',
  'TRANSFORM',
  'TARGET_WRITE',
  'TARGET_COMMIT',
  'BALANCED',
]);

function toFiniteNumber(val: unknown, fallback = 0): number {
  if (typeof val === 'number' && Number.isFinite(val)) return val;
  if (typeof val === 'string' && val.trim() !== '') {
    const n = Number(val);
    if (Number.isFinite(n)) return n;
  }
  return fallback;
}

const PARSED_PROFILE_CACHE = new Map<string, PipelineProfileSummary | null>();
const MAX_PARSED_PROFILE_CACHE = 400;

export function parsePipelineProfile(
  raw?: string | PipelineProfileSummary | null
): PipelineProfileSummary | null {
  if (!raw) return null;
  let cacheKey: string | null = null;
  let obj: unknown = raw;
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    if (!trimmed) return null;
    if (PARSED_PROFILE_CACHE.has(trimmed)) {
      return PARSED_PROFILE_CACHE.get(trimmed) ?? null;
    }
    cacheKey = trimmed;
    try {
      obj = JSON.parse(trimmed);
    } catch {
      return null;
    }
  }
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) {
    return null;
  }
  const rec = obj as Record<string, unknown>;
  const hasCoreMetric =
    'primaryBottleneck' in rec ||
    'readMs' in rec ||
    'writeMs' in rec ||
    'wallClockMs' in rec ||
    'readPct' in rec;
  if (!hasCoreMetric) {
    return null;
  }

  const rawBottleneck = typeof rec.primaryBottleneck === 'string' ? rec.primaryBottleneck : 'BALANCED';
  const primaryBottleneck: BottleneckType = VALID_BOTTLENECKS.has(rawBottleneck as BottleneckType)
    ? (rawBottleneck as BottleneckType)
    : 'BALANCED';

  const readMs = Math.max(0, toFiniteNumber(rec.readMs));
  const lookupMs = Math.max(0, toFiniteNumber(rec.lookupMs));
  const transformMs = Math.max(0, toFiniteNumber(rec.transformMs));
  const writeMs = Math.max(0, toFiniteNumber(rec.writeMs));
  const commitMs = Math.max(0, toFiniteNumber(rec.commitMs));
  const totalStageMs = readMs + lookupMs + transformMs + writeMs + commitMs;

  const pctFrom = (pctVal: unknown, msVal: number): number => {
    if (pctVal !== undefined && pctVal !== null) {
      return Math.max(0, toFiniteNumber(pctVal));
    }
    return totalStageMs > 0 ? Number(((msVal / totalStageMs) * 100).toFixed(1)) : 0;
  };

  const prescriptions = Array.isArray(rec.prescriptions)
    ? rec.prescriptions.filter((item): item is string => typeof item === 'string' && item.trim().length > 0)
    : [];

  const rawSkew = rec.skewRatio;
  const skewRatio =
    rawSkew === null || rawSkew === undefined
      ? null
      : Number.isFinite(Number(rawSkew))
        ? Number(rawSkew)
        : null;

  const result: PipelineProfileSummary = {
    readMs,
    lookupMs,
    transformMs,
    writeMs,
    commitMs,
    wallClockMs: Math.max(0, toFiniteNumber(rec.wallClockMs)),
    readStarveMs: Math.max(0, toFiniteNumber(rec.readStarveMs)),
    writeBackpressureMs: Math.max(0, toFiniteNumber(rec.writeBackpressureMs)),
    readerBackpressureMs: Math.max(0, toFiniteNumber(rec.readerBackpressureMs)),
    readPct: pctFrom(rec.readPct, readMs),
    lookupPct: pctFrom(rec.lookupPct, lookupMs),
    transformPct: pctFrom(rec.transformPct, transformMs),
    writePct: pctFrom(rec.writePct, writeMs),
    commitPct: pctFrom(rec.commitPct, commitMs),
    primaryBottleneck,
    bottleneckLabel:
      typeof rec.bottleneckLabel === 'string' && rec.bottleneckLabel.trim()
        ? rec.bottleneckLabel
        : primaryBottleneck === 'BALANCED'
          ? '流水线均衡'
          : (PIPELINE_STAGES.find((s) => s.bottleneckKey === primaryBottleneck)?.label ?? '流水线均衡'),
    summary: typeof rec.summary === 'string' ? rec.summary : '',
    prescriptions,
    shardCount: Math.max(0, Math.round(toFiniteNumber(rec.shardCount, 1))),
    skewRatio,
  };
  if (cacheKey) {
    if (PARSED_PROFILE_CACHE.size >= MAX_PARSED_PROFILE_CACHE) {
      PARSED_PROFILE_CACHE.clear();
    }
    PARSED_PROFILE_CACHE.set(cacheKey, result);
  }
  return result;
}

export function formatPipelineMs(ms?: number | null): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms)) return '-';
  const safe = Math.max(0, ms);
  if (safe < 1000) return `${Math.round(safe)}ms`;
  if (safe < 60_000) return `${(safe / 1000).toFixed(safe >= 10_000 ? 1 : 2)}s`;
  const totalSec = Math.floor(safe / 1000);
  const h = Math.floor(totalSec / 3600);
  const m = Math.floor((totalSec % 3600) / 60);
  const s = totalSec % 60;
  if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m`;
  return `${m}m ${String(s).padStart(2, '0')}s`;
}

export function formatEtaSeconds(seconds?: number | null): string {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds) || seconds < 0) {
    return '-';
  }
  if (seconds > 0 && seconds < 1) {
    return seconds < 0.1 ? '< 0.1s' : `${seconds.toFixed(1)}s`;
  }
  const total = Math.round(seconds);
  if (total < 60) return `${total}s`;
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h > 0) return `${h}h ${String(m).padStart(2, '0')}m`;
  return `${m}m ${String(s).padStart(2, '0')}s`;
}
