import type { ColumnMeta, FieldMappingSpec } from '../../types/migrator';
import { applySingleTransform, lookupRowValue } from './inlineSampleEval.ts';

export interface FlashFillRowPreview {
  rowIdx: number;
  label?: string;
  isCustom?: boolean;
  srcText: string;
  outText: string;
  matchesExample?: boolean;
}

export interface FlashFillCandidate {
  id: string;
  label: string;
  description: string;
  badge: string;
  previewFormula: string;
  patch: Partial<FieldMappingSpec>;
  /** Predicted outputs on sample & custom rows for instant multi-row verification */
  rowPreviews?: FlashFillRowPreview[];
  /** Number of user-provided examples satisfied by this candidate */
  matchedExamples?: number;
  totalExamples?: number;
  /** Normalized confidence score (0-100) for ranking transparency */
  confidence?: number;
}

export interface FlashFillExampleInput {
  id?: string;
  rowIdx?: number;
  label?: string;
  isCustom?: boolean;
  sourceRow?: Record<string, unknown>;
  rawSourceVal: unknown;
  desiredText: string;
}

export interface FlashFill2Result {
  candidates: FlashFillCandidate[];
  /** Non-empty when user provided >=2 distinct source->desired pairs that look like an enum dictionary */
  dictSeedItems: Array<{ sourceVal: string; targetVal: string }>;
  /** Actionable tip when top candidates are tied and can be disambiguated by another example */
  disambiguationHint?: string;
  /** Actual inference runtime in milliseconds */
  elapsedMs?: number;
}

export interface DiverseSampleSelection {
  rows: Array<{ row: Record<string, unknown>; idx: number; srcText: string }>;
  /** True when all available real rows have the exact same value on this column */
  hasHomogeneousSamples: boolean;
}

const SINGLE_TRANSFORMS_TO_TEST: Array<{ rule: string; label: string; desc: string; kind: 'str' | 'num' | 'date' | 'null' }> = [
  { rule: 'TRIM', label: '去首尾空格 (TRIM)', desc: '自动去除字段首尾多余空格', kind: 'str' },
  { rule: 'UPPER', label: '转大写 (UPPER)', desc: '字母全部转为大写', kind: 'str' },
  { rule: 'LOWER', label: '转小写 (LOWER)', desc: '字母全部转为小写', kind: 'str' },
  { rule: 'REMOVE_NEWLINE', label: '去除换行符', desc: '将回车换行清空', kind: 'str' },
  { rule: 'STRIP_TRAILING_ZERO', label: '去除数值尾零', desc: '去掉小数末尾无意义的 0', kind: 'num' },
  { rule: 'TO_INT', label: '转为整数 (TO_INT)', desc: '截断小数保留整数部分', kind: 'num' },
  { rule: 'TO_DECIMAL(0)', label: '四舍五入取整', desc: '按 HALF_UP 四舍五入为整数', kind: 'num' },
  { rule: 'TO_DECIMAL(2)', label: '保留 2 位小数', desc: '统一格式化为 2 位小数', kind: 'num' },
  { rule: 'TO_DECIMAL(4)', label: '保留 4 位小数', desc: '统一格式化为 4 位小数', kind: 'num' },
  { rule: 'YUAN_TO_FEN', label: '金额元转分', desc: '金额乘以 100 并截断取整', kind: 'num' },
  { rule: 'FEN_TO_YUAN', label: '金额分转元', desc: '金额除以 100 保留 2 位小数', kind: 'num' },
  { rule: 'MASK_PHONE', label: '手机号脱敏', desc: '11 位手机号中间 4 位打星号', kind: 'str' },
  { rule: 'MASK_IDCARD', label: '身份证脱敏', desc: '保留前 6 后 4 位，中间 8 个星号', kind: 'str' },
  { rule: 'FORMAT_DATE(yyyy-MM-dd)', label: '日期转 yyyy-MM-dd', desc: '格式化为 10 位标准日期', kind: 'date' },
  { rule: 'FORMAT_DATE(yyyyMMdd)', label: '日期转 yyyyMMdd', desc: '格式化为 8 位紧凑日期', kind: 'date' },
  { rule: 'FORMAT_DATE(yyyy-MM-dd HH:mm:ss)', label: '日期转 19 位时间', desc: '格式化为完整日期时间', kind: 'date' },
  { rule: 'FORMAT_DATE(yyyyMMddHHmmss)', label: '日期转 14 位时间', desc: '格式化为 14 位紧凑时间', kind: 'date' },
  { rule: 'FORMAT_DATE(yyyy/MM/dd)', label: '日期转 yyyy/MM/dd', desc: '斜杠分隔日期格式', kind: 'date' },
  { rule: 'FORMAT_DATE(yyyy-MM)', label: '日期转年月 yyyy-MM', desc: '提取年月归档格式', kind: 'date' },
  { rule: 'FORMAT_DATE(yyyy年MM月dd日)', label: '日期转中文年月日', desc: '格式化为中文日期', kind: 'date' },
  { rule: 'FORMAT_DATE(HH:mm:ss)', label: '提取时间 HH:mm:ss', desc: '仅保留时分秒部分', kind: 'date' },
  { rule: 'NULL_TO_ZERO', label: '空值转数字 0', desc: 'NULL 或空串时兜底为 0', kind: 'null' },
  { rule: 'NULL_TO_SPACE', label: '空值转空格', desc: '适配达梦/Oracle 非空约束', kind: 'null' },
  { rule: 'NULL_TO_EMPTY', label: '空值转空串', desc: 'NULL 时兜底为空字符串', kind: 'null' },
  { rule: 'NULL_TO_DEFAULT', label: '空值按类型兜底', desc: '按目标列类型自动兜底', kind: 'null' },
  { rule: 'EMPTY_TO_NULL', label: '空白串转 NULL', desc: '空串或纯空格转为 NULL', kind: 'null' },
  { rule: 'ZERO_TO_NULL', label: '数字 0 转 NULL', desc: '源值为 0 时写入 NULL', kind: 'num' },
];

const COMMON_SEPS = ['-', '/', '_', '.', ' ', ',', ';', ':', '|', '@', '#'];
const MAX_TIME_BUDGET_MS = 12;
const MAX_TEXT_LEN_FOR_HEAVY_OPS = 512;
const MAX_JSON_PARSE_LEN = 4096;
const MAX_JSON_DEPTH = 4;
const MAX_JSON_NODES = 100;
const MAX_XCOL_CANDIDATES = 10;
const MAX_XCOL_CHECKS = 400;

type LocalRowEvaluator = (row: Record<string, unknown> | undefined, rawSrcVal: unknown) => unknown;

type CandidateKind = 'str' | 'num' | 'date' | 'null' | 'any';

interface InternalCandidate extends FlashFillCandidate {
  _eval: LocalRowEvaluator;
  _baseScore: number;
  _kind: CandidateKind;
  _isConst?: boolean;
  _isFragileIndex?: boolean;
  _allowNullOutput?: boolean;
}

interface NormalizedExample {
  key: string;
  rowIdx: number;
  label: string;
  isCustom: boolean;
  isPrimary: boolean;
  sourceRow?: Record<string, unknown>;
  rawSourceVal: unknown;
  rawIsNull: boolean;
  rawStr: string;
  desired: string | null;
  desiredRaw: string;
  changed: boolean;
}

function nowMs(): number {
  return typeof performance !== 'undefined' && typeof performance.now === 'function'
    ? performance.now()
    : Date.now();
}

function escapeSingleQuote(s: string): string {
  return s.replace(/\\/g, '\\\\').replace(/'/g, "\\'");
}

function escapeRegexLiteral(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function formatColRefForExpr(sourceCol: string, isJoinMode: boolean): string {
  if (!isJoinMode && sourceCol.includes('.')) {
    return sourceCol.slice(sourceCol.indexOf('.') + 1);
  }
  return sourceCol;
}

function valueShapeSignature(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  const s = String(val);
  if (s === '') return 'EMPTY';
  if (s.trim() === '') return 'BLANK';
  const lenBucket = s.length <= 3 ? 'S' : s.length <= 8 ? 'M' : s.length <= 16 ? 'L' : 'XL';
  const hasLeadTrailSpace = s !== s.trim() ? 'W' : '';
  const pattern = s
    .trim()
    .slice(0, 24)
    .replace(/\d+/g, '9')
    .replace(/[A-Za-z]+/g, 'A')
    .replace(/[\u4e00-\u9fa5]+/g, 'C');
  return `${lenBucket}:${hasLeadTrailSpace}:${pattern}`;
}

/**
 * Selects up to `maxCount` real sample rows with maximum value & structural diversity
 * relative to `primaryRow` so multi-row disambiguation avoids homogeneous duplicates.
 */
export function selectDiverseSampleRows(
  allSampleRows: Record<string, unknown>[] | undefined,
  primaryRow: Record<string, unknown> | undefined,
  sourceCol: string | undefined,
  maxCount = 3
): DiverseSampleSelection {
  if (!allSampleRows || allSampleRows.length === 0) {
    return { rows: [], hasHomogeneousSamples: true };
  }
  const primaryHit = sourceCol && primaryRow ? lookupRowValue(primaryRow, sourceCol) : { found: false, value: undefined };
  const primaryTxt =
    primaryHit.value === null || primaryHit.value === undefined ? 'NULL' : String(primaryHit.value);
  const primaryShape = valueShapeSignature(primaryHit.value);

  const pool = allSampleRows
    .map((row, idx) => {
      const hit = sourceCol ? lookupRowValue(row, sourceCol) : { found: false, value: undefined };
      const srcText = hit.value === null || hit.value === undefined ? 'NULL' : String(hit.value);
      return {
        row,
        idx,
        rawVal: hit.value,
        srcText,
        shape: valueShapeSignature(hit.value),
      };
    })
    .filter((item) => item.row !== primaryRow);

  if (pool.length === 0) {
    return { rows: [], hasHomogeneousSamples: true };
  }

  const distinctValues = new Set<string>([primaryTxt]);
  pool.forEach((p) => distinctValues.add(p.srcText));
  const hasHomogeneousSamples = distinctValues.size <= 1;

  const chosen: typeof pool = [];
  const usedIdx = new Set<number>();
  const seenVal = new Set<string>([primaryTxt]);
  const seenShape = new Set<string>([primaryShape]);

  // Pass 1: different value AND different structural shape (best for disambiguation)
  for (const item of pool) {
    if (chosen.length >= maxCount) break;
    if (!seenVal.has(item.srcText) && !seenShape.has(item.shape)) {
      chosen.push(item);
      usedIdx.add(item.idx);
      seenVal.add(item.srcText);
      seenShape.add(item.shape);
    }
  }
  // Pass 2: different value (same shape is still useful for enum/separator verification)
  for (const item of pool) {
    if (chosen.length >= maxCount) break;
    if (usedIdx.has(item.idx)) continue;
    if (!seenVal.has(item.srcText)) {
      chosen.push(item);
      usedIdx.add(item.idx);
      seenVal.add(item.srcText);
    }
  }
  // Pass 3: fill remaining slots if needed
  for (const item of pool) {
    if (chosen.length >= maxCount) break;
    if (usedIdx.has(item.idx)) continue;
    chosen.push(item);
    usedIdx.add(item.idx);
  }

  return {
    rows: chosen.map(({ row, idx, srcText }) => ({ row, idx, srcText })),
    hasHomogeneousSamples,
  };
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n);
}

function formatDateObj(d: Date, fmt: string): string {
  return fmt
    .replace(/yyyy/g, String(d.getFullYear()).padStart(4, '0'))
    .replace(/MM/g, pad2(d.getMonth() + 1))
    .replace(/dd/g, pad2(d.getDate()))
    .replace(/HH/g, pad2(d.getHours()))
    .replace(/mm/g, pad2(d.getMinutes()))
    .replace(/ss/g, pad2(d.getSeconds()));
}

function parseDateSafe(raw: unknown): Date | null {
  if (raw === null || raw === undefined) return null;
  const s = String(raw).trim();
  if (!s) return null;
  if (/^\d{8}$/.test(s)) {
    const y = parseInt(s.slice(0, 4), 10);
    const m = parseInt(s.slice(4, 6), 10);
    const d = parseInt(s.slice(6, 8), 10);
    if (m >= 1 && m <= 12 && d >= 1 && d <= 31) {
      return new Date(y, m - 1, d, 0, 0, 0, 0);
    }
    return null;
  }
  if (/^\d{14}$/.test(s)) {
    const y = parseInt(s.slice(0, 4), 10);
    const m = parseInt(s.slice(4, 6), 10);
    const d = parseInt(s.slice(6, 8), 10);
    const H = parseInt(s.slice(8, 10), 10);
    const M = parseInt(s.slice(10, 12), 10);
    const S = parseInt(s.slice(12, 14), 10);
    if (m >= 1 && m <= 12 && d >= 1 && d <= 31) {
      return new Date(y, m - 1, d, H, M, S, 0);
    }
    return null;
  }
  const iso = s.match(
    /^(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})日?(?:[T\s]+(\d{1,2}):(\d{1,2})(?::(\d{1,2}))?(?:\.\d+)?)?$/
  );
  if (iso) {
    const y = parseInt(iso[1], 10);
    const m = parseInt(iso[2], 10);
    const d = parseInt(iso[3], 10);
    const H = iso[4] ? parseInt(iso[4], 10) : 0;
    const M = iso[5] ? parseInt(iso[5], 10) : 0;
    const S = iso[6] ? parseInt(iso[6], 10) : 0;
    if (m >= 1 && m <= 12 && d >= 1 && d <= 31) {
      return new Date(y, m - 1, d, H, M, S, 0);
    }
  }
  return null;
}

function formatEpochDate(raw: unknown, fmt: string): string | null {
  const s = raw === null || raw === undefined ? '' : String(raw).trim();
  if (!/^-?\d{10}$/.test(s) && !/^-?\d{13}$/.test(s)) return null;
  const rawNum = Number(s);
  if (!Number.isFinite(rawNum)) return null;
  const ms = Math.abs(rawNum) < 100_000_000_000 ? rawNum * 1000 : rawNum;
  const d = new Date(ms);
  if (Number.isNaN(d.getTime())) return null;
  return formatDateObj(d, fmt);
}

function evalSplitGet(v: unknown, sep: string, idx: number, trimResult = false): unknown {
  if (v === null || v === undefined) return null;
  const s = String(v);
  if (s === '') return null;
  const parts = s.split(sep);
  const realIdx = idx < 0 ? parts.length + idx : idx;
  if (realIdx < 0 || realIdx >= parts.length) return null;
  return trimResult ? parts[realIdx].trim() : parts[realIdx];
}

function evalMask(v: unknown, head: number, tail: number, mc = '*'): unknown {
  if (v === null || v === undefined) return null;
  const s = String(v);
  const len = s.length;
  if (len === 0) return '';
  if (head + tail >= len) {
    if (len <= 1) return mc;
    return s[0] + mc.repeat(len - 1);
  }
  return s.slice(0, head) + mc.repeat(len - head - tail) + (tail > 0 ? s.slice(len - tail) : '');
}

function evalPad(v: unknown, targetLen: number, padChar: string, isLeft: boolean): unknown {
  if (v === null || v === undefined) return null;
  const s = String(v);
  if (s.length >= targetLen) return s;
  const needed = targetLen - s.length;
  const pad = padChar.repeat(Math.ceil(needed / Math.max(1, padChar.length))).slice(0, needed);
  return isLeft ? pad + s : s + pad;
}

function evalJsonPath(v: unknown, path: string): unknown {
  if (v === null || v === undefined) return null;
  const s = String(v).trim();
  if (!s || (s[0] !== '{' && s[0] !== '[')) return null;
  try {
    let cur: unknown = JSON.parse(s);
    let i = 0;
    const len = path.length;
    while (i < len && cur !== null && cur !== undefined) {
      if (path[i] === '.') {
        i++;
        continue;
      }
      if (path[i] === '[') {
        const close = path.indexOf(']', i + 1);
        if (close < 0) return null;
        const inner = path.slice(i + 1, close).trim();
        if (Array.isArray(cur)) {
          const arrIdx = parseInt(inner, 10);
          cur = Number.isFinite(arrIdx) ? cur[arrIdx] : null;
        } else if (typeof cur === 'object') {
          const key = inner.replace(/^['"]|['"]$/g, '');
          cur = (cur as Record<string, unknown>)[key];
        } else {
          return null;
        }
        i = close + 1;
        continue;
      }
      const start = i;
      while (i < len && path[i] !== '.' && path[i] !== '[') i++;
      const seg = path.slice(start, i);
      if (Array.isArray(cur)) {
        const arrIdx = parseInt(seg, 10);
        cur = Number.isFinite(arrIdx) ? cur[arrIdx] : null;
      } else if (typeof cur === 'object') {
        cur = (cur as Record<string, unknown>)[seg];
      } else {
        return null;
      }
    }
    return cur === undefined ? null : cur;
  } catch {
    return null;
  }
}

function findJsonMatchingPaths(jsonStr: string, desired: string): string[] {
  const trimmed = jsonStr.trim();
  if (!trimmed || trimmed.length > MAX_JSON_PARSE_LEN || (trimmed[0] !== '{' && trimmed[0] !== '[')) {
    return [];
  }
  let root: unknown;
  try {
    root = JSON.parse(trimmed);
  } catch {
    return [];
  }
  const matches: string[] = [];
  let visited = 0;
  const queue: Array<{ node: unknown; path: string; depth: number }> = [{ node: root, path: '', depth: 0 }];
  while (queue.length > 0 && visited < MAX_JSON_NODES && matches.length < 3) {
    const cur = queue.shift()!;
    visited++;
    if (cur.node === null || cur.node === undefined) continue;
    if (typeof cur.node !== 'object') {
      if (cur.path && String(cur.node) === desired) {
        matches.push(cur.path);
      }
      continue;
    }
    if (cur.depth >= MAX_JSON_DEPTH) continue;
    if (Array.isArray(cur.node)) {
      const lim = Math.min(cur.node.length, 8);
      for (let i = 0; i < lim; i++) {
        queue.push({
          node: cur.node[i],
          path: cur.path ? `${cur.path}[${i}]` : `[${i}]`,
          depth: cur.depth + 1,
        });
      }
    } else {
      for (const [k, val] of Object.entries(cur.node as Record<string, unknown>)) {
        const safeSeg = /^[A-Za-z0-9_$-]+$/.test(k) ? (cur.path ? `${cur.path}.${k}` : k) : `${cur.path}['${escapeSingleQuote(k)}']`;
        queue.push({ node: val, path: safeSeg, depth: cur.depth + 1 });
      }
    }
  }
  return matches;
}

function parseCleanNumber(v: unknown): number | null {
  if (v === null || v === undefined) return null;
  if (typeof v === 'number') return Number.isFinite(v) ? v : null;
  const s = String(v).trim().replace(/,/g, '');
  if (!s || !/^[+-]?\d+(?:\.\d+)?$/.test(s)) return null;
  const n = Number(s);
  return Number.isFinite(n) ? n : null;
}

function roundHalfUpNumeric(v: unknown, scale: number): string | null {
  const n = parseCleanNumber(v);
  if (n === null) return null;
  const factor = Math.pow(10, scale);
  const rounded = Math.sign(n) * Math.floor(Math.abs(n) * factor + 0.5 + 1e-12) / factor;
  if (scale <= 0) return String(Object.is(rounded, -0) ? 0 : rounded);
  return (Object.is(rounded, -0) ? 0 : rounded).toFixed(scale);
}

function formatCleanDecimalLiteral(n: number): string {
  const rounded = Math.round(n * 1e6) / 1e6;
  return `${rounded}M`;
}

function valuesMatch(pred: unknown, desired: string | null): boolean {
  if (desired === null) {
    return pred === null || pred === undefined;
  }
  if (pred === null || pred === undefined) {
    return false;
  }
  return String(pred) === desired;
}

function parseDesiredToken(text: string): string | null {
  return text.trim().toUpperCase() === 'NULL' ? null : text;
}

function resolveTargetKind(targetMeta?: ColumnMeta): CandidateKind {
  if (!targetMeta) return 'any';
  const ct = (targetMeta.canonicalType || targetMeta.nativeType || '').toUpperCase();
  if (ct.includes('DATE') || ct.includes('TIME')) return 'date';
  if (
    ct.includes('INT') ||
    ct.includes('DEC') ||
    ct.includes('NUM') ||
    ct.includes('DOUBLE') ||
    ct.includes('FLOAT') ||
    ct.includes('MONEY') ||
    ct.includes('LONG')
  ) {
    return 'num';
  }
  if (ct.includes('CHAR') || ct.includes('STR') || ct.includes('TEXT') || ct.includes('CLOB')) {
    return 'str';
  }
  return 'any';
}

function formatNumExprVal(n: number): string {
  const clean = Math.round(n * 1e8) / 1e8;
  return String(Object.is(clean, -0) ? 0 : clean);
}

/**
 * Programming-by-Example (Flash Fill 3.0) offline multi-example synthesis engine (< 3ms, zero LLM dependency).
 *
 * Key upgrades over 2.0:
 * - True multi-example joint synthesis (lpad/rpad, splitGet forward/reverse, left/right, strip prefix/suffix,
 *   leading-zero strip, generic mask(head, tail), jsonGet, dateAdd/year/month/day/timestamp, round, linear ax+b,
 *   3-column & single-char cross-column concat, cross-column coalesce/arithmetic, inline decode).
 * - Editable & synthetic (source -> desired) example pairs participate directly in candidate generation,
 *   not merely post-hoc filtering.
 * - Null-safe Aviator expressions using backend TransformEngine native functions.
 * - MDL / Occam's Razor confidence scoring + target column type affinity + real-sample sanity check +
 *   active disambiguation hints + strict 12ms runtime budget guardrails.
 */
export function inferFlashFillRulesV2(params: {
  fm: FieldMappingSpec;
  rawSourceVal: unknown;
  sourceRow?: Record<string, unknown>;
  desiredText: string;
  extraExamples?: FlashFillExampleInput[];
  allSampleRows?: Record<string, unknown>[];
  targetMeta?: ColumnMeta;
  isJoinMode: boolean;
}): FlashFill2Result {
  const startMs = nowMs();
  const hasBudget = () => nowMs() - startMs < MAX_TIME_BUDGET_MS;

  const {
    fm,
    rawSourceVal,
    sourceRow,
    desiredText,
    extraExamples = [],
    allSampleRows = [],
    targetMeta,
    isJoinMode,
  } = params;

  const sourceCol = (fm.sourceCol || '').trim();
  const colRef = sourceCol ? formatColRefForExpr(sourceCol, isJoinMode) : '';
  const existingTransforms = Array.isArray(fm.transforms) ? fm.transforms : [];
  const targetKind = resolveTargetKind(targetMeta);

  const mergeTransforms = (rules: string[]): string[] => {
    const out = [...existingTransforms];
    for (const r of rules) {
      if (!out.some((x) => x.toUpperCase() === r.toUpperCase())) {
        out.push(r);
      }
    }
    return out;
  };

  // 0. Normalize ALL active examples (primary + extra real/custom pairs)
  // An example is active when desiredText is non-empty (spaces like " " count as non-empty; type "NULL" for null).
  const examples: NormalizedExample[] = [];
  const primaryRawIsNull = rawSourceVal === null || rawSourceVal === undefined;
  const primaryRawStr = primaryRawIsNull ? '' : String(rawSourceVal);
  const primaryDesired = parseDesiredToken(desiredText);
  const primaryHasDesired = desiredText !== '';
  if (primaryHasDesired) {
    examples.push({
      key: 'primary',
      rowIdx: -1,
      label: '主样例',
      isCustom: !sourceRow,
      isPrimary: true,
      sourceRow,
      rawSourceVal,
      rawIsNull: primaryRawIsNull,
      rawStr: primaryRawStr,
      desired: primaryDesired,
      desiredRaw: desiredText,
      changed:
        (primaryDesired === null && !primaryRawIsNull) ||
        (primaryDesired !== null && (primaryRawIsNull || primaryRawStr !== primaryDesired)),
    });
  }

  extraExamples.forEach((ex, i) => {
    if (ex.desiredText === '') return;
    const rawIsNull = ex.rawSourceVal === null || ex.rawSourceVal === undefined;
    const rawStr = rawIsNull ? '' : String(ex.rawSourceVal);
    const des = parseDesiredToken(ex.desiredText);
    examples.push({
      key: ex.id || `extra_${i}`,
      rowIdx: typeof ex.rowIdx === 'number' ? ex.rowIdx : -(i + 2),
      label: ex.label || (ex.isCustom ? `自建${i + 1}` : typeof ex.rowIdx === 'number' && ex.rowIdx >= 0 ? `#${ex.rowIdx + 1}` : `样例${i + 2}`),
      isCustom: Boolean(ex.isCustom),
      isPrimary: false,
      sourceRow: ex.isCustom ? undefined : ex.sourceRow,
      rawSourceVal: ex.rawSourceVal,
      rawIsNull,
      rawStr,
      desired: des,
      desiredRaw: ex.desiredText,
      changed: (des === null && !rawIsNull) || (des !== null && (rawIsNull || rawStr !== des)),
    });
  });

  if (examples.length === 0) {
    return { candidates: [], dictSeedItems: [], elapsedMs: Number((nowMs() - startMs).toFixed(2)) };
  }

  const changedExamples = examples.filter((e) => e.changed);
  const seedExamples = changedExamples.length > 0 ? changedExamples : examples;
  const nonNullChangedSeeds = seedExamples.filter((e) => !e.rawIsNull && e.desired !== null);
  const nonNullExamples = examples.filter((e) => !e.rawIsNull && e.desired !== null);
  const nullExamples = examples.filter((e) => e.rawIsNull || e.rawStr === '');

  const candidates: InternalCandidate[] = [];
  const seen = new Set<string>();
  const add = (
    c: FlashFillCandidate,
    evaluator: LocalRowEvaluator,
    opts: {
      baseScore: number;
      kind?: CandidateKind;
      isConst?: boolean;
      isFragileIndex?: boolean;
      allowNullOutput?: boolean;
    }
  ) => {
    if (seen.has(c.id)) return;
    seen.add(c.id);
    candidates.push({
      ...c,
      _eval: evaluator,
      _baseScore: opts.baseScore,
      _kind: opts.kind ?? 'any',
      _isConst: opts.isConst,
      _isFragileIndex: opts.isFragileIndex,
      _allowNullOutput: opts.allowNullOutput,
    });
  };

  // =========================================================================
  // 1. NULL / Empty Fallback Rules (triggered by ANY null/empty example)
  // =========================================================================
  for (const ex of nullExamples) {
    if (ex.desired === '0') {
      add(
        {
          id: 'tr:NULL_TO_ZERO',
          label: '加清洗规则：空值转数字 0',
          description: '源值为 NULL 或空串时自动写 0',
          badge: '内置清洗',
          previewFormula: 'NULL_TO_ZERO',
          patch: { mode: 'DIRECT', transforms: mergeTransforms(['NULL_TO_ZERO']) },
        },
        (_r, v) => applySingleTransform(v, 'NULL_TO_ZERO', targetMeta),
        { baseScore: 95, kind: 'num' }
      );
    } else if (ex.desired === ' ') {
      add(
        {
          id: 'tr:NULL_TO_SPACE',
          label: '加清洗规则：空值转空格',
          description: '适配 Oracle/达梦 NOT NULL 约束',
          badge: '内置清洗',
          previewFormula: 'NULL_TO_SPACE',
          patch: { mode: 'DIRECT', transforms: mergeTransforms(['NULL_TO_SPACE']) },
        },
        (_r, v) => applySingleTransform(v, 'NULL_TO_SPACE', targetMeta),
        { baseScore: 95, kind: 'str' }
      );
    } else if (ex.desired === '') {
      add(
        {
          id: 'tr:NULL_TO_EMPTY',
          label: '加清洗规则：空值转空串',
          description: '源值为 NULL 时转为空字符串',
          badge: '内置清洗',
          previewFormula: 'NULL_TO_EMPTY',
          patch: { mode: 'DIRECT', transforms: mergeTransforms(['NULL_TO_EMPTY']) },
        },
        (_r, v) => applySingleTransform(v, 'NULL_TO_EMPTY', targetMeta),
        { baseScore: 94, kind: 'str' }
      );
    }

    if (colRef && ex.desired !== null && ex.desired !== '') {
      const expr = `coalesce(${colRef}, '${escapeSingleQuote(ex.desired)}')`;
      add(
        {
          id: `expr:coalesce:${ex.desired}`,
          label: `空值兜底公式 coalesce(..., '${ex.desired}')`,
          description: '仅在源字段为空或空串时使用该默认值，有值时保留原值',
          badge: '语义公式',
          previewFormula: expr,
          patch: { mode: 'EXPR', expr },
        },
        (_r, v) => (v === null || v === undefined || String(v) === '' ? ex.desired : v),
        { baseScore: 84, kind: 'null' }
      );

      // Cross-column fallback: coalesce(colA, colB)
      if (ex.sourceRow) {
        for (const [k, v] of Object.entries(ex.sourceRow)) {
          if (v === null || v === undefined) continue;
          const refB = formatColRefForExpr(k, isJoinMode);
          if (refB.toLowerCase() === colRef.toLowerCase()) continue;
          if (String(v) === ex.desired) {
            const xExpr = `coalesce(${colRef}, ${refB})`;
            add(
              {
                id: `expr:xcoalesce:${refB}`,
                label: `跨列空值回退 coalesce(${colRef}, ${refB})`,
                description: `当前字段为空时自动取 ${refB} 列作为兜底值`,
                badge: '跨列公式',
                previewFormula: xExpr,
                patch: { mode: 'EXPR', expr: xExpr },
              },
              (r, val) => {
                if (val !== null && val !== undefined && String(val) !== '') return val;
                const b = lookupRowValue(r, k).value;
                return b ?? null;
              },
              { baseScore: 86, kind: 'any' }
            );
            break;
          }
        }
      }
    }
  }

  // =========================================================================
  // 2. Single Built-in Transforms (seeded from ALL active changed examples)
  // =========================================================================
  const matchedSingleBuiltins: Array<{ rule: string; label: string; desc: string; kind: CandidateKind }> = [];
  for (const t of SINGLE_TRANSFORMS_TO_TEST) {
    const hitsAnySeed = seedExamples.some((ex) => {
      const res = applySingleTransform(ex.rawSourceVal, t.rule, targetMeta);
      return valuesMatch(res, ex.desired);
    });
    if (hitsAnySeed) {
      matchedSingleBuiltins.push(t);
      add(
        {
          id: `tr:${t.rule}`,
          label: `加清洗规则：${t.label}`,
          description: t.desc,
          badge: '内置清洗',
          previewFormula: t.rule,
          patch: { mode: 'DIRECT', transforms: mergeTransforms([t.rule]) },
        },
        (_r, v) => applySingleTransform(v, t.rule, targetMeta),
        {
          baseScore: 95,
          kind: t.kind,
          allowNullOutput: t.rule === 'ZERO_TO_NULL' || t.rule === 'EMPTY_TO_NULL',
        }
      );
    }
  }

  // =========================================================================
  // 3. Composite Built-in Transforms:
  //    (a) TRIM / REMOVE_NEWLINE + second built-in transform
  //    (b) Normal built-in + NULL fallback (multi-example synergy!)
  // =========================================================================
  const hasWhitespaceSeed = nonNullChangedSeeds.some((ex) => ex.rawStr !== ex.rawStr.trim());
  if (hasWhitespaceSeed) {
    for (const t of SINGLE_TRANSFORMS_TO_TEST) {
      if (t.rule === 'TRIM' || t.kind === 'null') continue;
      const hits = nonNullChangedSeeds.some((ex) => {
        if (ex.rawStr === ex.rawStr.trim()) return false;
        const res = applySingleTransform(ex.rawStr.trim(), t.rule, targetMeta);
        return valuesMatch(res, ex.desired);
      });
      if (hits) {
        add(
          {
            id: `tr:TRIM+${t.rule}`,
            label: `组合清洗：去空格 + ${t.label}`,
            description: `先去首尾空格，再执行 ${t.desc}`,
            badge: '组合清洗',
            previewFormula: `TRIM → ${t.rule}`,
            patch: { mode: 'DIRECT', transforms: mergeTransforms(['TRIM', t.rule]) },
          },
          (_r, v) => applySingleTransform(applySingleTransform(v, 'TRIM', targetMeta), t.rule, targetMeta),
          { baseScore: 91, kind: t.kind }
        );
      }
    }
  }

  const hasNewlineSeed = nonNullChangedSeeds.some((ex) => /[\r\n]/.test(ex.rawStr));
  if (hasNewlineSeed) {
    for (const t of SINGLE_TRANSFORMS_TO_TEST) {
      if (t.rule === 'REMOVE_NEWLINE' || t.kind === 'null') continue;
      const hits = nonNullChangedSeeds.some((ex) => {
        if (!/[\r\n]/.test(ex.rawStr)) return false;
        const cleaned = ex.rawStr.replace(/\r\n|\n|\r/g, '');
        const res = applySingleTransform(cleaned, t.rule, targetMeta);
        return valuesMatch(res, ex.desired);
      });
      if (hits) {
        add(
          {
            id: `tr:REMOVE_NEWLINE+${t.rule}`,
            label: `组合清洗：去换行 + ${t.label}`,
            description: `先清除回车换行，再执行 ${t.desc}`,
            badge: '组合清洗',
            previewFormula: `REMOVE_NEWLINE → ${t.rule}`,
            patch: { mode: 'DIRECT', transforms: mergeTransforms(['REMOVE_NEWLINE', t.rule]) },
          },
          (_r, v) =>
            applySingleTransform(applySingleTransform(v, 'REMOVE_NEWLINE', targetMeta), t.rule, targetMeta),
          { baseScore: 90, kind: t.kind }
        );
      }
    }
  }

  // Normal built-in + NULL fallback (e.g. row 1: " 12.50 " -> "12.5", row 2: NULL -> "0")
  if (nullExamples.length > 0 && nonNullChangedSeeds.length > 0) {
    const nullFallbackRules = ['NULL_TO_ZERO', 'NULL_TO_SPACE', 'NULL_TO_EMPTY', 'NULL_TO_DEFAULT'].filter((fb) =>
      nullExamples.some((nx) => valuesMatch(applySingleTransform(nx.rawSourceVal, fb, targetMeta), nx.desired))
    );
    for (const fb of nullFallbackRules) {
      for (const norm of matchedSingleBuiltins) {
        if (norm.kind === 'null') continue;
        add(
          {
            id: `tr:${norm.rule}+${fb}`,
            label: `组合清洗：${norm.label} + ${fb}`,
            description: `非空值执行 ${norm.desc}，空值自动按 ${fb} 兜底`,
            badge: '组合清洗',
            previewFormula: `${norm.rule} → ${fb}`,
            patch: { mode: 'DIRECT', transforms: mergeTransforms([norm.rule, fb]) },
          },
          (_r, v) => applySingleTransform(applySingleTransform(v, norm.rule, targetMeta), fb, targetMeta),
          { baseScore: 92, kind: norm.kind }
        );
      }
    }
  }

  // =========================================================================
  // 4. Multi-Example Joint Synthesizers (LPAD/RPAD, Linear ax+b, Mask, etc.)
  // =========================================================================
  if (colRef && nonNullExamples.length > 0) {
    // 4.1 Fixed-width LPAD / RPAD (e.g. "7" -> "0007", "42" -> "0042")
    const desiredLens = new Set(nonNullExamples.map((e) => e.desired!.length));
    if (desiredLens.size === 1) {
      const targetLen = nonNullExamples[0].desired!.length;
      if (targetLen >= 2 && targetLen <= 64) {
        // Check LPAD
        let lpadChar: string | null = null;
        let lpadOk = true;
        let hasShorter = false;
        for (const ex of nonNullExamples) {
          const s = ex.rawStr.trim();
          const d = ex.desired!;
          if (s.length > targetLen) {
            lpadOk = false;
            break;
          }
          if (s.length === targetLen) {
            if (s !== d) {
              lpadOk = false;
              break;
            }
            continue;
          }
          hasShorter = true;
          if (!d.endsWith(s)) {
            lpadOk = false;
            break;
          }
          const padPart = d.slice(0, targetLen - s.length);
          const ch = padPart[0];
          if (!ch || padPart !== ch.repeat(padPart.length)) {
            lpadOk = false;
            break;
          }
          if (lpadChar === null) lpadChar = ch;
          else if (lpadChar !== ch) {
            lpadOk = false;
            break;
          }
        }
        if (lpadOk && hasShorter && lpadChar !== null) {
          const needsTrim = nonNullExamples.some((e) => e.rawStr !== e.rawStr.trim());
          const innerRef = needsTrim ? `trim(${colRef})` : colRef;
          const expr = `lpad(${innerRef}, ${targetLen}, '${escapeSingleQuote(lpadChar)}')`;
          const distinctSrcLens = new Set(nonNullExamples.map((e) => e.rawStr.trim().length)).size;
          add(
            {
              id: `expr:lpad:${targetLen}:${lpadChar}:${needsTrim}`,
              label: `定长左侧补「${lpadChar === ' ' ? '空格' : lpadChar}」至 ${targetLen} 位`,
              description: `使用空安全 lpad() 自动补齐至固定 ${targetLen} 位宽度`,
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              if (v === null || v === undefined) return null;
              const sv = needsTrim ? String(v).trim() : String(v);
              return evalPad(sv, targetLen, lpadChar!, true);
            },
            { baseScore: distinctSrcLens >= 2 ? 91 : 85, kind: 'str' }
          );
        }

        // Check RPAD
        let rpadChar: string | null = null;
        let rpadOk = true;
        let hasShorterR = false;
        for (const ex of nonNullExamples) {
          const s = ex.rawStr.trim();
          const d = ex.desired!;
          if (s.length > targetLen) {
            rpadOk = false;
            break;
          }
          if (s.length === targetLen) {
            if (s !== d) {
              rpadOk = false;
              break;
            }
            continue;
          }
          hasShorterR = true;
          if (!d.startsWith(s)) {
            rpadOk = false;
            break;
          }
          const padPart = d.slice(s.length);
          const ch = padPart[0];
          if (!ch || padPart !== ch.repeat(padPart.length)) {
            rpadOk = false;
            break;
          }
          if (rpadChar === null) rpadChar = ch;
          else if (rpadChar !== ch) {
            rpadOk = false;
            break;
          }
        }
        if (rpadOk && hasShorterR && rpadChar !== null) {
          const needsTrim = nonNullExamples.some((e) => e.rawStr !== e.rawStr.trim());
          const innerRef = needsTrim ? `trim(${colRef})` : colRef;
          const expr = `rpad(${innerRef}, ${targetLen}, '${escapeSingleQuote(rpadChar)}')`;
          const distinctSrcLens = new Set(nonNullExamples.map((e) => e.rawStr.trim().length)).size;
          add(
            {
              id: `expr:rpad:${targetLen}:${rpadChar}:${needsTrim}`,
              label: `定长右侧补「${rpadChar === ' ' ? '空格' : rpadChar}」至 ${targetLen} 位`,
              description: `使用空安全 rpad() 自动右补齐至固定 ${targetLen} 位宽度`,
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              if (v === null || v === undefined) return null;
              const sv = needsTrim ? String(v).trim() : String(v);
              return evalPad(sv, targetLen, rpadChar!, false);
            },
            { baseScore: distinctSrcLens >= 2 ? 91 : 85, kind: 'str' }
          );
        }
      }
    }

    // 4.2 Multi-example Linear / Offset / Ratio Numeric Solver: y = a * x + b
    const numPairs = nonNullExamples
      .map((e) => ({ x: parseCleanNumber(e.rawSourceVal), y: parseCleanNumber(e.desired) }))
      .filter((p): p is { x: number; y: number } => p.x !== null && p.y !== null);

    if (numPairs.length >= 2) {
      const p1 = numPairs[0];
      const p2 = numPairs.find((p) => p.x !== p1.x);
      if (p2) {
        const aRaw = (p2.y - p1.y) / (p2.x - p1.x);
        const bRaw = p1.y - aRaw * p1.x;
        const a = Math.round(aRaw * 1e6) / 1e6;
        const b = Math.round(bRaw * 1e6) / 1e6;
        const isCleanA = Number.isFinite(a) && Math.abs(a * 100 - Math.round(a * 100)) < 1e-4;
        const isCleanB = Number.isFinite(b) && Math.abs(b * 100 - Math.round(b * 100)) < 1e-4;
        const allNumMatch =
          isCleanA &&
          isCleanB &&
          numPairs.every((p) => Math.abs(a * p.x + b - p.y) < 1e-5);

        if (allNumMatch && !(a === 1 && b === 0)) {
          if (a === 1 && b !== 0) {
            const sign = b > 0 ? '+' : '-';
            const absB = formatCleanDecimalLiteral(Math.abs(b));
            const expr = `${colRef} != nil ? toDecimal(${colRef}) ${sign} ${absB} : nil`;
            add(
              {
                id: `expr:num_offset:${b}`,
                label: `数值统一${b > 0 ? '加上' : '减去'} ${Math.abs(b)}`,
                description: '根据多组样本精准推导出的高精度加减偏移公式',
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => {
                const n = parseCleanNumber(v);
                return n === null ? null : formatNumExprVal(n + b);
              },
              { baseScore: 88, kind: 'num' }
            );
          } else if (a === -1 && b === 0) {
            const expr = `${colRef} != nil ? -toDecimal(${colRef}) : nil`;
            add(
              {
                id: 'expr:num_neg',
                label: '数值正负取反',
                description: '将源数值符号取反（正变负、负变正）',
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => {
                const n = parseCleanNumber(v);
                return n === null ? null : formatNumExprVal(-n);
              },
              { baseScore: 88, kind: 'num' }
            );
          } else if (b === 0 && a !== 0) {
            const expr = `${colRef} != nil ? toDecimal(${colRef}) * ${formatCleanDecimalLiteral(a)} : nil`;
            add(
              {
                id: `expr:num_scale:${a}`,
                label: `高精度数值乘以 ${a}`,
                description: '根据多组样本反解出的通用比例缩放公式（BigDecimal 空安全）',
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => {
                const n = parseCleanNumber(v);
                return n === null ? null : formatNumExprVal(n * a);
              },
              { baseScore: 87, kind: 'num' }
            );
          } else if (a !== 0 && b !== 0) {
            const sign = b > 0 ? '+' : '-';
            const expr = `${colRef} != nil ? toDecimal(${colRef}) * ${formatCleanDecimalLiteral(a)} ${sign} ${formatCleanDecimalLiteral(Math.abs(b))} : nil`;
            add(
              {
                id: `expr:num_linear:${a}:${b}`,
                label: `线性数值公式 y = ${a}x ${sign} ${Math.abs(b)}`,
                description: '由多组不同起始值联合求解出的线性换算公式',
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => {
                const n = parseCleanNumber(v);
                return n === null ? null : formatNumExprVal(n * a + b);
              },
              { baseScore: 84, kind: 'num' }
            );
          }
        }
      }
    }
  }

  // =========================================================================
  // 5. Single-Column Rich Pattern Generators (seeded from ALL non-null changed examples)
  // =========================================================================
  if (colRef && nonNullChangedSeeds.length > 0) {
    // Limit seed iterations to top 3 distinct seeds for performance
    const distinctSeeds: NormalizedExample[] = [];
    const seenSeedKeys = new Set<string>();
    for (const ex of nonNullChangedSeeds) {
      const k = `${ex.rawStr}\u0000${ex.desired}`;
      if (!seenSeedKeys.has(k)) {
        seenSeedKeys.add(k);
        distinctSeeds.push(ex);
        if (distinctSeeds.length >= 3) break;
      }
    }

    for (const seed of distinctSeeds) {
      if (!hasBudget()) break;
      const rawStr = seed.rawStr;
      const trimmedRaw = rawStr.trim();
      const desired = seed.desired!;
      const isShortEnough = rawStr.length <= MAX_TEXT_LEN_FOR_HEAVY_OPS && desired.length <= MAX_TEXT_LEN_FOR_HEAVY_OPS;

      // 5.1 JSON Property Extraction: jsonGet(col, 'a.b')
      if (trimmedRaw.startsWith('{') || trimmedRaw.startsWith('[')) {
        const jsonPaths = findJsonMatchingPaths(trimmedRaw, desired);
        for (const jPath of jsonPaths) {
          const expr = `jsonGet(${colRef}, '${escapeSingleQuote(jPath)}')`;
          add(
            {
              id: `expr:json:${jPath}`,
              label: `提取 JSON 属性 '${jPath}'`,
              description: `解析 JSON 字符串并空安全提取路径 ${jPath}`,
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => evalJsonPath(v, jPath),
            { baseScore: 92, kind: 'any' }
          );
        }
      }

      // 5.2 Unix Timestamp (10-digit sec / 13-digit ms) -> Date String (null-safe fromTimestamp!)
      if (/^-?\d{10}$/.test(trimmedRaw) || /^-?\d{13}$/.test(trimmedRaw)) {
        const isSec = trimmedRaw.replace('-', '').length === 10;
        for (const fmt of ['yyyy-MM-dd', 'yyyy-MM-dd HH:mm:ss', 'yyyy/MM/dd', 'yyyyMMdd', 'yyyy-MM', 'HH:mm:ss']) {
          const formatted = formatEpochDate(trimmedRaw, fmt);
          if (formatted === desired) {
            const expr = `formatDate(fromTimestamp(${colRef}), '${fmt}')`;
            add(
              {
                id: `expr:epoch:${fmt}`,
                label: `时间戳转日期 (${fmt})`,
                description: `使用空安全 fromTimestamp() 将${isSec ? '秒级' : '毫秒级'}时间戳转为标准日期`,
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => formatEpochDate(v, fmt),
              { baseScore: 91, kind: 'date' }
            );
          }
        }
      }

      // 5.3 Date / Time Components, Reverse Timestamp & Timezone / Date Offset (dateAdd)
      const parsedSrcDate = parseDateSafe(trimmedRaw);
      if (parsedSrcDate) {
        if (String(parsedSrcDate.getFullYear()) === desired) {
          const expr = `year(${colRef})`;
          add(
            {
              id: 'expr:date_year',
              label: '提取年份 year()',
              description: '从日期/时间字段中提取 4 位年份数字',
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              const d = parseDateSafe(v);
              return d ? d.getFullYear() : null;
            },
            { baseScore: 89, kind: 'num' }
          );
        }
        if (String(parsedSrcDate.getMonth() + 1) === desired) {
          const expr = `month(${colRef})`;
          add(
            {
              id: 'expr:date_month',
              label: '提取月份 month()',
              description: '从日期/时间字段中提取月份（1~12）',
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              const d = parseDateSafe(v);
              return d ? d.getMonth() + 1 : null;
            },
            { baseScore: 88, kind: 'num' }
          );
        }
        if (String(parsedSrcDate.getDate()) === desired) {
          const expr = `day(${colRef})`;
          add(
            {
              id: 'expr:date_day',
              label: '提取日号 day()',
              description: '从日期/时间字段中提取当月日期（1~31）',
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              const d = parseDateSafe(v);
              return d ? d.getDate() : null;
            },
            { baseScore: 88, kind: 'num' }
          );
        }

        // Date -> 13-digit ms or 10-digit sec timestamp
        const epochMs = parsedSrcDate.getTime();
        if (desired === String(epochMs)) {
          const expr = `timestamp(${colRef})`;
          add(
            {
              id: 'expr:to_ts_ms',
              label: '日期转 13 位毫秒时间戳',
              description: '将日期时间转为 Unix 毫秒时间戳',
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              const d = parseDateSafe(v);
              return d ? d.getTime() : null;
            },
            { baseScore: 90, kind: 'num' }
          );
        } else if (desired === String(Math.trunc(epochMs / 1000))) {
          const expr = `${colRef} != nil ? long(timestamp(${colRef}) / 1000) : nil`;
          add(
            {
              id: 'expr:to_ts_sec',
              label: '日期转 10 位秒级时间戳',
              description: '将日期时间转为 Unix 秒级时间戳',
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              const d = parseDateSafe(v);
              return d ? Math.trunc(d.getTime() / 1000) : null;
            },
            { baseScore: 89, kind: 'num' }
          );
        }

        // Date offset (timezone ±8h or ±N days)
        const parsedDesDate = parseDateSafe(desired.trim());
        if (parsedDesDate && parsedDesDate.getTime() !== parsedSrcDate.getTime()) {
          const diffMs = parsedDesDate.getTime() - parsedSrcDate.getTime();
          const outFmt =
            /^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}$/.test(desired.trim())
              ? 'yyyy-MM-dd HH:mm:ss'
              : /^\d{4}-\d{2}-\d{2}$/.test(desired.trim())
                ? 'yyyy-MM-dd'
                : /^\d{4}\/\d{2}\/\d{2}$/.test(desired.trim())
                  ? 'yyyy/MM/dd'
                  : 'yyyy-MM-dd HH:mm:ss';
          if (diffMs % 86_400_000 === 0) {
            const diffDays = diffMs / 86_400_000;
            if (Math.abs(diffDays) <= 3660) {
              const expr = `formatDate(dateAdd(${colRef}, ${diffDays}, 'DAYS'), '${outFmt}')`;
              add(
                {
                  id: `expr:dateadd:D:${diffDays}:${outFmt}`,
                  label: `日期偏移 ${diffDays > 0 ? `+${diffDays}` : diffDays} 天`,
                  description: `使用 dateAdd() 对日期加减 ${Math.abs(diffDays)} 天并格式化`,
                  badge: '语义公式',
                  previewFormula: expr,
                  patch: { mode: 'EXPR', expr },
                },
                (_r, v) => {
                  const d = parseDateSafe(v);
                  return d ? formatDateObj(new Date(d.getTime() + diffDays * 86_400_000), outFmt) : null;
                },
                { baseScore: 88, kind: 'date' }
              );
            }
          } else if (diffMs % 3_600_000 === 0) {
            const diffHours = diffMs / 3_600_000;
            if (Math.abs(diffHours) <= 48) {
              const expr = `formatDate(dateAdd(${colRef}, ${diffHours}, 'HOURS'), '${outFmt}')`;
              add(
                {
                  id: `expr:dateadd:H:${diffHours}:${outFmt}`,
                  label: `时间偏移 ${diffHours > 0 ? `+${diffHours}` : diffHours} 小时${Math.abs(diffHours) === 8 ? '（时区校正）' : ''}`,
                  description: '使用 dateAdd() 进行小时/时区偏移换算',
                  badge: '语义公式',
                  previewFormula: expr,
                  patch: { mode: 'EXPR', expr },
                },
                (_r, v) => {
                  const d = parseDateSafe(v);
                  return d ? formatDateObj(new Date(d.getTime() + diffHours * 3_600_000), outFmt) : null;
                },
                { baseScore: 90, kind: 'date' }
              );
            }
          }
        }
      }

      // 5.4 Delimiter Split Extraction: splitGet(col, sep, idx) (both forward & negative index!)
      if (isShortEnough && desired.length >= 1 && desired.length < rawStr.length) {
        for (const sep of COMMON_SEPS) {
          if (!rawStr.includes(sep)) continue;
          const parts = rawStr.split(sep);
          if (parts.length < 2) continue;
          for (let pIdx = 0; pIdx < parts.length; pIdx++) {
            const exact = parts[pIdx] === desired;
            const trimmedHit = !exact && parts[pIdx].trim() === desired;
            if (!exact && !trimmedHit) continue;
            const wrapTrim = (e: string) => (trimmedHit ? `trim(${e})` : e);
            const sepLabel = sep === ' ' ? '空格' : sep;

            // Forward index: 0, 1, 2...
            const fwdExpr = wrapTrim(`splitGet(${colRef}, '${escapeSingleQuote(sep)}', ${pIdx})`);
            add(
              {
                id: `expr:split:${sep}:${pIdx}:${trimmedHit}`,
                label: `按「${sepLabel}」拆分取第 ${pIdx + 1} 段`,
                description: `使用空安全 splitGet() 按分隔符动态提取第 ${pIdx + 1} 段，不受长度变化影响`,
                badge: '语义公式',
                previewFormula: fwdExpr,
                patch: { mode: 'EXPR', expr: fwdExpr },
              },
              (_r, v) => evalSplitGet(v, sep, pIdx, trimmedHit),
              { baseScore: 87, kind: 'str' }
            );

            // Reverse index: -1 (last), -2 (second to last)
            const revIdx = pIdx - parts.length;
            if (pIdx > 0) {
              const revExpr = wrapTrim(`splitGet(${colRef}, '${escapeSingleQuote(sep)}', ${revIdx})`);
              add(
                {
                  id: `expr:split:${sep}:${revIdx}:${trimmedHit}`,
                  label: `按「${sepLabel}」拆分取倒数第 ${-revIdx} 段`,
                  description: `无论分隔段数多少，始终取末尾倒数第 ${-revIdx} 段`,
                  badge: '语义公式',
                  previewFormula: revExpr,
                  patch: { mode: 'EXPR', expr: revExpr },
                },
                (_r, v) => evalSplitGet(v, sep, revIdx, trimmedHit),
                { baseScore: revIdx === -1 ? 88 : 85, kind: 'str' }
              );
            }
          }
        }
      }

      // 5.5 Generic Masking: mask(col, head, tail, [maskChar])
      if (isShortEnough && desired.length === trimmedRaw.length && trimmedRaw.length >= 2 && desired !== trimmedRaw) {
        let head = 0;
        while (head < trimmedRaw.length && trimmedRaw[head] === desired[head]) head++;
        let tail = 0;
        while (
          tail < trimmedRaw.length - head &&
          trimmedRaw[trimmedRaw.length - 1 - tail] === desired[desired.length - 1 - tail]
        ) {
          tail++;
        }
        const maskedLen = trimmedRaw.length - head - tail;
        if (maskedLen >= 1 && (head >= 1 || tail >= 1)) {
          const mid = desired.slice(head, desired.length - tail);
          const mc = mid[0];
          if ((mc === '*' || mc === '#' || mc === 'X' || mc === 'x') && mid === mc.repeat(mid.length)) {
            const needsTrim = rawStr !== trimmedRaw;
            const innerRef = needsTrim ? `trim(${colRef})` : colRef;
            const expr =
              mc === '*'
                ? `mask(${innerRef}, ${head}, ${tail})`
                : `mask(${innerRef}, ${head}, ${tail}, '${escapeSingleQuote(mc)}')`;
            add(
              {
                id: `expr:mask:${head}:${tail}:${mc}:${needsTrim}`,
                label: `通用脱敏：保留前 ${head} 位后 ${tail} 位`,
                description: `中间字符统一替换为「${mc}」，自动适配不同长度字段`,
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => {
                if (v === null || v === undefined) return null;
                const sv = needsTrim ? String(v).trim() : String(v);
                return evalMask(sv, head, tail, mc);
              },
              { baseScore: 89, kind: 'str' }
            );
          }
        }
      }

      // 5.6 Strip Leading Zeros ("000123" -> "123", "0000" -> "0", "00A12" -> "A12")
      if (/^0+[A-Za-z0-9]+$/.test(trimmedRaw)) {
        const isPureDigits = /^\d+$/.test(trimmedRaw);
        const reStr = isPureDigits ? '^0+(?=\\d)' : '^0+(?=[A-Za-z0-9])';
        const re = isPureDigits ? /^0+(?=\d)/ : /^0+(?=[A-Za-z0-9])/;
        if (trimmedRaw.replace(re, '') === desired) {
          const needsTrim = rawStr !== trimmedRaw;
          const innerRef = needsTrim ? `trim(${colRef})` : colRef;
          const expr = `regexReplace(${innerRef}, '${escapeSingleQuote(reStr)}', '')`;
          add(
            {
              id: `expr:strip_lead_zero:${isPureDigits}:${needsTrim}`,
              label: '去除前导零',
              description: '去掉编码/数字字符串开头的 0（全零时保留单个 0）',
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              if (v === null || v === undefined) return null;
              const sv = needsTrim ? String(v).trim() : String(v);
              return sv.replace(re, '');
            },
            { baseScore: 89, kind: 'str' }
          );
        }
      }

      // 5.7 Strip Fixed Prefix / Suffix (e.g. "ORD_1001" -> "1001", "100.5元" -> "100.5")
      if (isShortEnough && desired.length >= 1 && desired.length < rawStr.length) {
        if (rawStr.endsWith(desired)) {
          const pre = rawStr.slice(0, rawStr.length - desired.length);
          if (pre.length >= 1 && pre.length <= 16) {
            const preRegex = `^${escapeRegexLiteral(pre)}`;
            const expr = `regexReplace(${colRef}, '${escapeSingleQuote(preRegex)}', '')`;
            const re = new RegExp(preRegex);
            add(
              {
                id: `expr:strip_pre:${pre}`,
                label: `去除固定前缀 '${pre}'`,
                description: '仅剥离字符串开头的固定前缀，支持任意内容长度',
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => (v === null || v === undefined ? null : String(v).replace(re, '')),
              { baseScore: 83, kind: 'str' }
            );
          }
        }
        if (rawStr.startsWith(desired)) {
          const suf = rawStr.slice(desired.length);
          if (suf.length >= 1 && suf.length <= 16) {
            const sufRegex = `${escapeRegexLiteral(suf)}$`;
            const expr = `regexReplace(${colRef}, '${escapeSingleQuote(sufRegex)}', '')`;
            const re = new RegExp(sufRegex);
            add(
              {
                id: `expr:strip_suf:${suf}`,
                label: `去除固定后缀 '${suf}'`,
                description: '仅剥离字符串末尾的固定单位或后缀，支持任意内容长度',
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => (v === null || v === undefined ? null : String(v).replace(re, '')),
              { baseScore: 83, kind: 'str' }
            );
          }
        }
      }

      // 5.8 Whitespace cleanup: remove all spaces / collapse consecutive spaces
      if (/\s/.test(rawStr)) {
        const noSpace = rawStr.replace(/\s+/g, '');
        if (noSpace === desired && noSpace !== trimmedRaw) {
          const expr = `regexReplace(${colRef}, '\\\\s+', '')`;
          add(
            {
              id: 'expr:rm_all_ws',
              label: '移除所有空白字符',
              description: '清除字符串内部及首尾全部空格、制表符与换行',
              badge: 'Aviator 公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => (v === null || v === undefined ? null : String(v).replace(/\s+/g, '')),
            { baseScore: 84, kind: 'str' }
          );
        }
        const collapsed = rawStr.trim().replace(/\s+/g, ' ');
        if (collapsed === desired && collapsed !== trimmedRaw) {
          const expr = `trim(regexReplace(${colRef}, '\\\\s+', ' '))`;
          add(
            {
              id: 'expr:collapse_ws',
              label: '合并连续空格并去首尾空格',
              description: '将中间多个连续空白折叠为单个空格',
              badge: 'Aviator 公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => (v === null || v === undefined ? null : String(v).trim().replace(/\s+/g, ' ')),
            { baseScore: 84, kind: 'str' }
          );
        }
      }

      // 5.9 Currency & Thousand-Separator Cleanup ("¥1,234.50" -> "1234.50")
      if (/[¥￥$€£,]/.test(rawStr)) {
        const cleanedMoney = rawStr.replace(/[^0-9.\-]/g, '');
        if (cleanedMoney.length >= 1 && cleanedMoney === desired && cleanedMoney !== rawStr) {
          const onlyCommas = /^[+\-\d,\s.]+$/.test(rawStr);
          const expr = onlyCommas ? `replace(${colRef}, ',', '')` : `regexReplace(${colRef}, '[^0-9.\\\\-]', '')`;
          add(
            {
              id: onlyCommas ? 'expr:rm_comma' : 'expr:clean_currency',
              label: onlyCommas ? '清除千分位逗号' : '清除货币符号与千分位',
              description: onlyCommas ? '去掉数字中的千分位逗号' : '仅保留数字、小数点与负号',
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) =>
              v === null || v === undefined
                ? null
                : onlyCommas
                  ? String(v).split(',').join('')
                  : String(v).replace(/[^0-9.\-]/g, ''),
            { baseScore: 86, kind: 'num' }
          );
        }
      }

      // 5.10 Digits-only extraction
      const digitsOnly = rawStr.replace(/[^0-9]/g, '');
      if (digitsOnly.length >= 3 && digitsOnly === desired && digitsOnly !== rawStr) {
        const expr = `regexReplace(${colRef}, '[^0-9]', '')`;
        add(
          {
            id: 'expr:digits_only',
            label: '提取纯数字（移除所有非数字字符）',
            description: '用正则移除横杠、空格、符号等所有非数字字符',
            badge: 'Aviator 公式',
            previewFormula: expr,
            patch: { mode: 'EXPR', expr },
          },
          (_r, v) => (v === null || v === undefined ? null : String(v).replace(/[^0-9]/g, '')),
          { baseScore: 80, kind: 'str' }
        );
      }

      // 5.11 Remove single repeated separator (null-safe replace())
      for (const sep of ['-', '/', ' ', '_', ',', '.']) {
        if (rawStr.includes(sep) && rawStr.split(sep).join('') === desired) {
          const expr = `replace(${colRef}, '${escapeSingleQuote(sep)}', '')`;
          add(
            {
              id: `expr:rmsep:${sep}`,
              label: `移除所有「${sep === ' ' ? '空格' : sep}」字符`,
              description: `使用空安全 replace() 清除全部「${sep === ' ' ? '空格' : sep}」`,
              badge: 'Aviator 公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => (v === null || v === undefined ? null : String(v).split(sep).join('')),
            { baseScore: 82, kind: 'str' }
          );
        }
      }

      // 5.12 Replace separator (null-safe replace())
      const seps = ['-', '/', '_', '.', ' ', ',', ';'];
      for (const sFrom of seps) {
        if (!rawStr.includes(sFrom)) continue;
        for (const sTo of seps) {
          if (sFrom === sTo) continue;
          if (rawStr.split(sFrom).join(sTo) === desired) {
            const expr = `replace(${colRef}, '${escapeSingleQuote(sFrom)}', '${escapeSingleQuote(sTo)}')`;
            add(
              {
                id: `expr:repsep:${sFrom}:${sTo}`,
                label: `将「${sFrom}」替换为「${sTo}」`,
                description: '使用空安全 replace() 批量替换分隔符',
                badge: 'Aviator 公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => (v === null || v === undefined ? null : String(v).split(sFrom).join(sTo)),
              { baseScore: 83, kind: 'str' }
            );
          }
        }
      }

      // 5.13 Prefix and/or Suffix concat (supports raw or trimmed source!)
      const useTrimForConcat = !desired.includes(rawStr) && Boolean(trimmedRaw) && desired.includes(trimmedRaw);
      const baseStr = desired.includes(rawStr) ? rawStr : useTrimForConcat ? trimmedRaw : '';
      if (baseStr && baseStr.length >= 1 && desired.length > baseStr.length) {
        const idx = desired.indexOf(baseStr);
        const prefix = desired.slice(0, idx);
        const suffix = desired.slice(idx + baseStr.length);
        const innerRef = useTrimForConcat ? `trim(${colRef})` : colRef;
        const parts: string[] = [];
        if (prefix) parts.push(`'${escapeSingleQuote(prefix)}'`);
        parts.push(innerRef);
        if (suffix) parts.push(`'${escapeSingleQuote(suffix)}'`);
        const expr = `concat(${parts.join(', ')})`;
        add(
          {
            id: `expr:concat:${prefix}:${suffix}:${useTrimForConcat}`,
            label:
              prefix && suffix
                ? `拼接前后缀 '${prefix}' + 字段 + '${suffix}'`
                : prefix
                  ? `拼接固定前缀 '${prefix}'`
                  : `拼接固定后缀 '${suffix}'`,
            description: '用 concat() 保留源字段动态值并附加固定文本',
            badge: 'Aviator 公式',
            previewFormula: expr,
            patch: { mode: 'EXPR', expr },
          },
          (_r, v) => {
            const sv = v === null || v === undefined ? '' : useTrimForConcat ? String(v).trim() : String(v);
            return `${prefix}${sv}${suffix}`;
          },
          { baseScore: 76, kind: 'str' }
        );
      }

      // 5.14 Null-safe Slicing: left(col, n), right(col, n), substr(col, start, len)
      if (isShortEnough && desired.length >= 1 && desired.length < rawStr.length) {
        if (rawStr.startsWith(desired)) {
          const n = desired.length;
          const expr = `left(${colRef}, ${n})`;
          add(
            {
              id: `expr:left:${n}`,
              label: `截取左侧前 ${n} 位 left(..., ${n})`,
              description: `使用空安全 left() 保留开头前 ${n} 个字符`,
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => (v === null || v === undefined ? null : String(v).slice(0, n)),
            { baseScore: 76, kind: 'str', isFragileIndex: true }
          );
        }
        if (rawStr.endsWith(desired)) {
          const n = desired.length;
          const expr = `right(${colRef}, ${n})`;
          add(
            {
              id: `expr:right:${n}`,
              label: `截取右侧后 ${n} 位 right(..., ${n})`,
              description: `使用空安全 right() 保留末尾后 ${n} 个字符，不受总长度变化影响`,
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => (v === null || v === undefined ? null : String(v).slice(-n)),
            { baseScore: 78, kind: 'str' }
          );
        }
        const subIdx = rawStr.indexOf(desired);
        if (subIdx > 0 && subIdx + desired.length < rawStr.length && desired.length >= 2) {
          const len = desired.length;
          const expr = `substr(${colRef}, ${subIdx}, ${len})`;
          add(
            {
              id: `expr:substr:${subIdx}:${len}`,
              label: `按位置截取第 ${subIdx + 1}~${subIdx + len} 位`,
              description: `使用空安全 substr(${subIdx}, ${len}) 按固定偏移截取子串`,
              badge: 'Aviator 公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => (v === null || v === undefined ? null : String(v).slice(subIdx, subIdx + len)),
            { baseScore: 66, kind: 'str', isFragileIndex: true }
          );
        }
      }

      // 5.15 Numeric Scaling, Rounding & Abs/Negate (null-safe BigDecimal)
      const rawNum = parseCleanNumber(trimmedRaw);
      const desNum = parseCleanNumber(desired.trim());
      if (rawNum !== null && desNum !== null && desNum !== rawNum) {
        // Rounding check: round(col, scale)
        for (const scale of [0, 1, 2, 3, 4]) {
          const rounded = roundHalfUpNumeric(rawNum, scale);
          if (rounded === desired.trim()) {
            const expr = scale === 0 ? `round(${colRef}, 0)` : `round(${colRef}, ${scale})`;
            add(
              {
                id: `expr:round:${scale}`,
                label: scale === 0 ? '四舍五入取整 round(..., 0)' : `四舍五入保留 ${scale} 位小数`,
                description: '使用空安全 BigDecimal HALF_UP 精确四舍五入',
                badge: '语义公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (_r, v) => roundHalfUpNumeric(v, scale),
              { baseScore: 87, kind: 'num' }
            );
          }
        }

        // Abs / Negate
        if (rawNum < 0 && desNum === Math.abs(rawNum)) {
          const expr = `${colRef} != nil ? math.abs(toDecimal(${colRef})) : nil`;
          add(
            {
              id: 'expr:num_abs',
              label: '取绝对值 math.abs()',
              description: '将负数转为正数，正数保持不变',
              badge: '语义公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (_r, v) => {
              const n = parseCleanNumber(v);
              return n === null ? null : formatNumExprVal(Math.abs(n));
            },
            { baseScore: 86, kind: 'num' }
          );
        }

        // Power-of-10 scaling
        if (rawNum !== 0) {
          const ratio = desNum / rawNum;
          for (const factor of [10, 100, 1000, 10000]) {
            if (Math.abs(ratio - factor) < 1e-6) {
              const expr = `${colRef} != nil ? toDecimal(${colRef}) * ${factor}M : nil`;
              add(
                {
                  id: `expr:mul:${factor}`,
                  label: `高精度数值放大 ${factor} 倍`,
                  description: '使用空安全 BigDecimal 乘法避免浮点精度丢失',
                  badge: 'Aviator 公式',
                  previewFormula: expr,
                  patch: { mode: 'EXPR', expr },
                },
                (_r, v) => {
                  const n = parseCleanNumber(v);
                  return n === null ? null : formatNumExprVal(n * factor);
                },
                { baseScore: 81, kind: 'num' }
              );
            } else if (Math.abs(ratio - 1 / factor) < 1e-6) {
              const expr = `${colRef} != nil ? toDecimal(${colRef}) / ${factor}M : nil`;
              add(
                {
                  id: `expr:div:${factor}`,
                  label: `高精度数值缩小 ${factor} 倍`,
                  description: '使用空安全 BigDecimal 精确除法',
                  badge: 'Aviator 公式',
                  previewFormula: expr,
                  patch: { mode: 'EXPR', expr },
                },
                (_r, v) => {
                  const n = parseCleanNumber(v);
                  return n === null ? null : formatNumExprVal(n / factor);
                },
                { baseScore: 81, kind: 'num' }
              );
            }
          }
        }
      }
    }
  }

  // =========================================================================
  // 6. Cross-Column Inference (2-col & 3-col concat + single-char cols + arithmetic)
  // =========================================================================
  const realRowSeeds = seedExamples.filter((e) => e.sourceRow && e.desired !== null && e.desired.length >= 2 && e.desired.length <= MAX_TEXT_LEN_FOR_HEAVY_OPS);
  if (realRowSeeds.length > 0 && hasBudget()) {
    const seed = realRowSeeds[0];
    const row = seed.sourceRow!;
    const desired = seed.desired!;

    // 6a. Cross-column concat (supports >=1 char columns, up to 3 columns, strict check budget)
    const matchingCols: Array<{ key: string; ref: string; val: string }> = [];
    for (const [k, v] of Object.entries(row)) {
      if (v === null || v === undefined) continue;
      const sv = String(v).trim();
      if (sv.length >= 1 && sv.length < desired.length && desired.includes(sv)) {
        matchingCols.push({ key: k, ref: formatColRefForExpr(k, isJoinMode), val: sv });
      }
    }
    matchingCols.sort((a, b) => b.val.length - a.val.length);
    const topCols = matchingCols.slice(0, MAX_XCOL_CANDIDATES);

    let checks = 0;
    let found3Col = false;
    let found2Col = 0;

    if (topCols.length >= 2) {
      // Try 3-column concat first when >=3 candidate columns exist
      if (topCols.length >= 3 && hasBudget()) {
        for (let i = 0; i < topCols.length && !found3Col && checks < MAX_XCOL_CHECKS; i++) {
          const c1 = topCols[i];
          const p1 = desired.indexOf(c1.val);
          if (p1 < 0 || p1 > 6) continue;
          for (let j = 0; j < topCols.length && !found3Col && checks < MAX_XCOL_CHECKS; j++) {
            if (i === j) continue;
            const c2 = topCols[j];
            const p2 = desired.indexOf(c2.val, p1 + c1.val.length);
            if (p2 < 0 || p2 - (p1 + c1.val.length) > 4) continue;
            for (let m = 0; m < topCols.length && !found3Col && checks < MAX_XCOL_CHECKS; m++) {
              if (m === i || m === j) continue;
              checks++;
              const c3 = topCols[m];
              const p3 = desired.indexOf(c3.val, p2 + c2.val.length);
              if (p3 < 0) continue;
              const pre = desired.slice(0, p1);
              const sep1 = desired.slice(p1 + c1.val.length, p2);
              const sep2 = desired.slice(p2 + c2.val.length, p3);
              const suf = desired.slice(p3 + c3.val.length);
              if (sep1.length <= 4 && sep2.length <= 4 && pre.length <= 6 && suf.length <= 6) {
                const parts: string[] = [];
                if (pre) parts.push(`'${escapeSingleQuote(pre)}'`);
                parts.push(c1.ref);
                if (sep1) parts.push(`'${escapeSingleQuote(sep1)}'`);
                parts.push(c2.ref);
                if (sep2) parts.push(`'${escapeSingleQuote(sep2)}'`);
                parts.push(c3.ref);
                if (suf) parts.push(`'${escapeSingleQuote(suf)}'`);
                const expr = `concat(${parts.join(', ')})`;
                add(
                  {
                    id: `expr:xcol3:${c1.ref}:${c2.ref}:${c3.ref}`,
                    label: `跨列拼接 ${c1.ref} + ${c2.ref} + ${c3.ref}`,
                    description: `自动识别出由 3 列字段拼接而成（${pre}${c1.ref}${sep1}${c2.ref}${sep2}${c3.ref}${suf}）`,
                    badge: '跨列公式',
                    previewFormula: expr,
                    patch: { mode: 'EXPR', expr },
                  },
                  (r) => {
                    const v1 = lookupRowValue(r, c1.key).value;
                    const v2 = lookupRowValue(r, c2.key).value;
                    const v3 = lookupRowValue(r, c3.key).value;
                    return `${pre}${v1 ?? ''}${sep1}${v2 ?? ''}${sep2}${v3 ?? ''}${suf}`;
                  },
                  { baseScore: 88, kind: 'str' }
                );
                found3Col = true;
              }
            }
          }
        }
      }

      // Try 2-column concat
      for (let i = 0; i < topCols.length && found2Col < 2 && checks < MAX_XCOL_CHECKS; i++) {
        const c1 = topCols[i];
        const pos1 = desired.indexOf(c1.val);
        if (pos1 < 0) continue;
        for (let j = 0; j < topCols.length && found2Col < 2 && checks < MAX_XCOL_CHECKS; j++) {
          if (i === j) continue;
          checks++;
          const c2 = topCols[j];
          const pos2 = desired.indexOf(c2.val, pos1 + c1.val.length);
          if (pos2 < 0) continue;
          const midSep = desired.slice(pos1 + c1.val.length, pos2);
          const pre = desired.slice(0, pos1);
          const suf = desired.slice(pos2 + c2.val.length);
          if (midSep.length <= 6 && pre.length <= 8 && suf.length <= 8) {
            // Avoid spurious 1-char + 1-char coincidences if total column coverage is too tiny
            if (c1.val.length + c2.val.length < desired.length * 0.45 && c1.val.length === 1 && c2.val.length === 1) {
              continue;
            }
            const parts: string[] = [];
            if (pre) parts.push(`'${escapeSingleQuote(pre)}'`);
            parts.push(c1.ref);
            if (midSep) parts.push(`'${escapeSingleQuote(midSep)}'`);
            parts.push(c2.ref);
            if (suf) parts.push(`'${escapeSingleQuote(suf)}'`);
            const expr = `concat(${parts.join(', ')})`;
            add(
              {
                id: `expr:xcol:${c1.ref}:${c2.ref}:${midSep}`,
                label: `跨列拼接 ${c1.ref} + ${c2.ref}`,
                description: `自动识别出由两列字段拼接而成（${pre}${c1.ref}${midSep}${c2.ref}${suf}）`,
                badge: '跨列公式',
                previewFormula: expr,
                patch: { mode: 'EXPR', expr },
              },
              (r) => {
                const v1 = lookupRowValue(r, c1.key).value;
                const v2 = lookupRowValue(r, c2.key).value;
                return `${pre}${v1 ?? ''}${midSep}${v2 ?? ''}${suf}`;
              },
              { baseScore: 86, kind: 'str' }
            );
            found2Col++;
          }
        }
      }
    }

    // 6b. Cross-column arithmetic (colA + colB, colA - colB, colA * colB)
    const desNum = parseCleanNumber(desired.trim());
    const primaryNum = parseCleanNumber(seed.rawSourceVal);
    if (desNum !== null && primaryNum !== null && colRef && hasBudget()) {
      for (const [k, v] of Object.entries(row)) {
        const refB = formatColRefForExpr(k, isJoinMode);
        if (refB.toLowerCase() === colRef.toLowerCase()) continue;
        const numB = parseCleanNumber(v);
        if (numB === null || numB === 0) continue;

        if (Math.abs(primaryNum + numB - desNum) < 1e-6) {
          const expr = `(${colRef} != nil && ${refB} != nil) ? toDecimal(${colRef}) + toDecimal(${refB}) : nil`;
          add(
            {
              id: `expr:xadd:${refB}`,
              label: `跨列相加 ${colRef} + ${refB}`,
              description: '两列高精度数值求和',
              badge: '跨列公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (r, val) => {
              const a = parseCleanNumber(val);
              const b = parseCleanNumber(lookupRowValue(r, k).value);
              return a !== null && b !== null ? formatNumExprVal(a + b) : null;
            },
            { baseScore: 82, kind: 'num' }
          );
          break;
        }
        if (Math.abs(primaryNum - numB - desNum) < 1e-6) {
          const expr = `(${colRef} != nil && ${refB} != nil) ? toDecimal(${colRef}) - toDecimal(${refB}) : nil`;
          add(
            {
              id: `expr:xsub:${refB}`,
              label: `跨列相减 ${colRef} - ${refB}`,
              description: '两列高精度数值做差',
              badge: '跨列公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (r, val) => {
              const a = parseCleanNumber(val);
              const b = parseCleanNumber(lookupRowValue(r, k).value);
              return a !== null && b !== null ? formatNumExprVal(a - b) : null;
            },
            { baseScore: 82, kind: 'num' }
          );
          break;
        }
        if (numB !== 1 && Math.abs(primaryNum * numB - desNum) < 1e-6) {
          const expr = `(${colRef} != nil && ${refB} != nil) ? toDecimal(${colRef}) * toDecimal(${refB}) : nil`;
          add(
            {
              id: `expr:xmul:${refB}`,
              label: `跨列相乘 ${colRef} × ${refB}`,
              description: '两列高精度数值相乘（如单价 × 数量）',
              badge: '跨列公式',
              previewFormula: expr,
              patch: { mode: 'EXPR', expr },
            },
            (r, val) => {
              const a = parseCleanNumber(val);
              const b = parseCleanNumber(lookupRowValue(r, k).value);
              return a !== null && b !== null ? formatNumExprVal(a * b) : null;
            },
            { baseScore: 84, kind: 'num' }
          );
          break;
        }
      }
    }
  }

  // =========================================================================
  // 7. Reverse Enum Dictionary Mining & Inline decode() Formula
  // =========================================================================
  const dictMap = new Map<string, string>();
  examples.forEach((ex) => {
    const s = ex.rawIsNull ? '' : ex.rawStr.trim();
    const t = ex.desired === null ? '' : ex.desired.trim();
    if (s && t) {
      dictMap.set(s, t);
    }
  });
  const dictSeedItems =
    dictMap.size >= 2
      ? Array.from(dictMap.entries()).map(([sourceVal, targetVal]) => ({ sourceVal, targetVal }))
      : [];

  if (colRef && dictSeedItems.length >= 2 && dictSeedItems.length <= 6) {
    const decodeArgs = dictSeedItems
      .flatMap((it) => [`'${escapeSingleQuote(it.sourceVal)}'`, `'${escapeSingleQuote(it.targetVal)}'`])
      .join(', ');
    const expr = `decode(${colRef}, ${decodeArgs}, ${colRef})`;
    add(
      {
        id: `expr:decode:${dictSeedItems.length}`,
        label: `轻量枚举映射 decode()（${dictSeedItems.length} 组）`,
        description: '直接用 Aviator decode() 做小规模码值转换，未命中时保留原值（也可点击上方生成项目字典）',
        badge: '枚举公式',
        previewFormula: expr,
        patch: { mode: 'EXPR', expr },
      },
      (_r, v) => {
        if (v === null || v === undefined) return null;
        const sv = String(v).trim();
        return dictMap.has(sv) ? dictMap.get(sv)! : v;
      },
      { baseScore: 60, kind: 'any' }
    );
  }

  // =========================================================================
  // 8. Fallback: Constant Value Assignment
  // =========================================================================
  const constTarget = seedExamples[0]?.desired ?? examples[0]?.desired;
  if (constTarget !== null && constTarget !== undefined) {
    add(
      {
        id: `const:${constTarget}`,
        label: `设为固定常量 "${constTarget}"`,
        description: '忽略源表原值，统一写入该固定值',
        badge: '固定常量',
        previewFormula: `CONST = '${constTarget}'`,
        patch: { mode: 'CONST', constVal: constTarget, transforms: [] },
      },
      () => constTarget,
      { baseScore: 20, kind: 'any', isConst: true }
    );
  }

  // =========================================================================
  // 9. Multi-Example Cross-Validation, MDL Confidence Scoring & Sanity Check
  // =========================================================================
  const totalExamples = examples.length;
  const exampleByRowIdx = new Map<number, NormalizedExample>();
  examples.forEach((ex) => {
    if (!ex.isCustom && ex.rowIdx >= 0) exampleByRowIdx.set(ex.rowIdx, ex);
  });

  const distinctSrcLensInExamples = new Set(nonNullExamples.map((e) => e.rawStr.length)).size;

  const evaluated = candidates.map((cand) => {
    let matchedExamples = 0;
    const customPreviews: FlashFillRowPreview[] = [];

    for (const ex of examples) {
      let pred: unknown;
      try {
        pred = cand._eval(ex.sourceRow, ex.rawSourceVal);
      } catch {
        pred = undefined;
      }
      const ok = valuesMatch(pred, ex.desired);
      if (ok) matchedExamples += 1;

      if (ex.isCustom || ex.rowIdx < 0) {
        customPreviews.push({
          rowIdx: ex.rowIdx,
          label: ex.label,
          isCustom: ex.isCustom,
          srcText: ex.rawIsNull ? 'NULL' : ex.rawStr,
          outText: pred === null || pred === undefined ? 'NULL' : String(pred),
          matchesExample: ok,
        });
      }
    }

    // Preview & sanity check on unlabeled real sample rows
    const realPreviews: FlashFillRowPreview[] = [];
    let sanityPenalty = 0;
    if (allSampleRows.length > 0) {
      allSampleRows.slice(0, 4).forEach((r, idx) => {
        const hit = sourceCol ? lookupRowValue(r, sourceCol) : { found: false, value: undefined };
        let pred: unknown;
        try {
          pred = cand._eval(r, hit.value);
        } catch {
          pred = undefined;
          sanityPenalty += 12;
        }
        const ex = exampleByRowIdx.get(idx);
        let matchesExample: boolean | undefined;
        if (ex) {
          matchesExample = valuesMatch(pred, ex.desired);
        } else {
          // Unlabeled real row sanity check: penalize turning non-null source into null unexpectedly
          if (
            !cand._allowNullOutput &&
            hit.value !== null &&
            hit.value !== undefined &&
            String(hit.value).trim() !== '' &&
            (pred === null || pred === undefined)
          ) {
            sanityPenalty += 10;
          }
          // Penalize exceeding target column length if known
          if (
            targetMeta?.length &&
            targetMeta.length > 0 &&
            typeof pred === 'string' &&
            pred.length > targetMeta.length
          ) {
            sanityPenalty += 6;
          }
        }
        realPreviews.push({
          rowIdx: idx,
          label: `#${idx + 1}`,
          srcText: hit.value === null || hit.value === undefined ? 'NULL' : String(hit.value),
          outText: pred === null || pred === undefined ? 'NULL' : String(pred),
          matchesExample,
        });
      });
    }

    const rowPreviews = [...customPreviews.slice(0, 2), ...realPreviews].slice(0, 4);

    // Compute structured confidence score
    const matchRatio = totalExamples > 0 ? matchedExamples / totalExamples : 0;
    let score = cand._baseScore;

    // Target column type affinity
    if (targetKind !== 'any' && cand._kind === targetKind) {
      score += 8;
    }

    // Multi-example generalization bonus (reward non-fragile rules when diverse examples all match)
    if (matchedExamples === totalExamples && totalExamples >= 2) {
      score += 8;
      if (distinctSrcLensInExamples >= 2 && !cand._isFragileIndex && !cand._isConst) {
        score += 6;
      }
    }

    // Penalize mismatches heavily
    const misses = totalExamples - matchedExamples;
    if (misses > 0) {
      score -= misses * 28;
    }

    // Unlabeled sanity penalty (capped)
    score -= Math.min(20, sanityPenalty);

    const confidence = Math.max(5, Math.min(99, Math.round(score * (0.45 + 0.55 * matchRatio))));

    return {
      cand,
      matchedExamples,
      score,
      confidence,
      rowPreviews,
    };
  });

  // Boost inline decode() if >=2 distinct pairs exist and no structural (non-const, non-decode) candidate matches all
  const hasFullStructuralMatch = evaluated.some(
    (e) => e.matchedExamples === totalExamples && !e.cand._isConst && !e.cand.id.startsWith('expr:decode:')
  );
  if (!hasFullStructuralMatch) {
    for (const item of evaluated) {
      if (item.cand.id.startsWith('expr:decode:') && item.matchedExamples === totalExamples) {
        item.score += 24;
        item.confidence = Math.min(96, item.confidence + 22);
      }
    }
  }

  // Sort: (1) full match before partial match, (2) higher matchedExamples, (3) higher MDL score, (4) non-CONST first
  evaluated.sort((a, b) => {
    const aFull = a.matchedExamples === totalExamples ? 1 : 0;
    const bFull = b.matchedExamples === totalExamples ? 1 : 0;
    if (bFull !== aFull) return bFull - aFull;
    if (b.matchedExamples !== a.matchedExamples) return b.matchedExamples - a.matchedExamples;
    if (b.score !== a.score) return b.score - a.score;
    if (Boolean(a.cand._isConst) !== Boolean(b.cand._isConst)) return a.cand._isConst ? 1 : -1;
    return 0;
  });

  // Filter out 0-match noise if we already have valid matching candidates
  const hasMatches = evaluated.some((e) => e.matchedExamples > 0);
  const filtered = hasMatches ? evaluated.filter((e) => e.matchedExamples > 0) : evaluated;
  const topList = filtered.slice(0, 6);

  // =========================================================================
  // 10. Active Disambiguation Hint when top 2 non-const rules are tied
  // =========================================================================
  let disambiguationHint: string | undefined;
  const nonConstTop = topList.filter((x) => !x.cand._isConst && x.matchedExamples === totalExamples);
  if (nonConstTop.length >= 2 && Math.abs(nonConstTop[0].score - nonConstTop[1].score) <= 10) {
    const a = nonConstTop[0].cand;
    const b = nonConstTop[1].cand;
    // Check if they differ on any real sample row
    const diffRow = allSampleRows.find((r) => {
      const hit = sourceCol ? lookupRowValue(r, sourceCol) : { found: false, value: undefined };
      try {
        const va = a._eval(r, hit.value);
        const vb = b._eval(r, hit.value);
        return String(va ?? '') !== String(vb ?? '');
      } catch {
        return false;
      }
    });
    if (diffRow && sourceCol) {
      const val = lookupRowValue(diffRow, sourceCol).value;
      const valStr = val === null || val === undefined ? 'NULL' : String(val);
      disambiguationHint = `「${a.label}」与「${b.label}」均命中当前样例；补充「${valStr.slice(0, 18)}」的期望值即可唯一区分`;
    } else if (totalExamples === 1) {
      disambiguationHint = `「${a.label}」与「${b.label}」均符合当前样例；在多行纠偏中补充 1 组不同长度或格式的「起始值 → 期望值」即可精准锁定`;
    }
  }

  const finalCandidates: FlashFillCandidate[] = topList.map(({ cand, matchedExamples, rowPreviews, confidence }) => {
    const {
      _eval: _e,
      _baseScore: _b,
      _kind: _k,
      _isConst: _c,
      _isFragileIndex: _f,
      _allowNullOutput: _n,
      ...clean
    } = cand;
    return {
      ...clean,
      rowPreviews,
      matchedExamples,
      totalExamples,
      confidence,
    };
  });

  return {
    candidates: finalCandidates,
    dictSeedItems,
    disambiguationHint,
    elapsedMs: Number((nowMs() - startMs).toFixed(2)),
  };
}

/** Backwards-compatible single-example wrapper */
export function inferFlashFillRules(params: {
  fm: FieldMappingSpec;
  rawSourceVal: unknown;
  desiredText: string;
  targetMeta?: ColumnMeta;
  isJoinMode: boolean;
}): FlashFillCandidate[] {
  return inferFlashFillRulesV2(params).candidates;
}
