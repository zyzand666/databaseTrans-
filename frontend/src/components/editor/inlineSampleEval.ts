import type { ColumnMeta, DictGroupVo, FieldMappingSpec } from '../../types/migrator';
import { extractTargetColRefs } from './sourceIntentCodec';

export interface FormattedSampleVal {
  text: string;
  fullText: string;
  isNull: boolean;
  isEmpty: boolean;
}

export interface InlineSampleCell {
  hasSource: boolean;
  rawSourceValue?: unknown;
  rawOutputValue?: unknown;
  source?: FormattedSampleVal;
  output?: FormattedSampleVal;
  transformed: boolean;
  dictMissed?: boolean;
  dictMissedValue?: string;
  dictMissHint?: string;
  dictCaseWarning?: string;
  byteTruncated?: boolean;
  errorMessage?: string;
  pendingTarget?: boolean;
  origin: 'instant' | 'server' | 'pending' | 'error';
}

const UTF8_ENCODER = typeof TextEncoder !== 'undefined' ? new TextEncoder() : null;

export function utf8ByteLength(s: string): number {
  if (UTF8_ENCODER) {
    return UTF8_ENCODER.encode(s).length;
  }
  let bytes = 0;
  for (let i = 0; i < s.length; i++) {
    const code = s.charCodeAt(i);
    if (code <= 0x7f) bytes += 1;
    else if (code <= 0x7ff) bytes += 2;
    else if (code >= 0xd800 && code <= 0xdbff) {
      bytes += 4;
      i++;
    } else bytes += 3;
  }
  return bytes;
}

export function truncateByUtf8Bytes(s: string, maxBytes: number): { value: string; truncated: boolean } {
  if (maxBytes <= 0) return { value: '', truncated: s.length > 0 };
  if (utf8ByteLength(s) <= maxBytes) return { value: s, truncated: false };
  let used = 0;
  let out = '';
  for (const ch of s) {
    const chBytes = utf8ByteLength(ch);
    if (used + chBytes > maxBytes) {
      break;
    }
    out += ch;
    used += chBytes;
  }
  return { value: out, truncated: true };
}

const DICT_CI_PREFIX = '__CI__:';
const DICT_CI_NAME_PREFIX = '__CI_NAME__:';
const dictCanonicalCodeMap = new WeakMap<Map<string, string>, string>();

export function buildDictLookupMap(dicts: DictGroupVo[]): Map<string, Map<string, string>> {
  const out = new Map<string, Map<string, string>>();
  for (const g of dicts) {
    const kv = new Map<string, string>();
    for (const item of g.items || []) {
      if (item && item.sourceVal !== undefined && item.sourceVal !== null) {
        kv.set(String(item.sourceVal), item.targetVal ?? '');
      }
    }
    const exactCode = g.dictCode?.trim();
    if (exactCode) {
      dictCanonicalCodeMap.set(kv, exactCode);
      // Exact case-sensitive entry (matches backend DictService)
      out.set(exactCode, kv);
      // Case-insensitive fallback sentinel for diagnostic warning
      const ciKey = `${DICT_CI_PREFIX}${exactCode.toUpperCase()}`;
      if (!out.has(ciKey)) {
        out.set(ciKey, kv);
      }
    }
    const exactName = g.dictName?.trim();
    if (exactName) {
      const ciNameKey = `${DICT_CI_NAME_PREFIX}${exactName.toUpperCase()}`;
      if (!out.has(ciNameKey)) {
        out.set(ciNameKey, kv);
      }
    }
  }
  return out;
}

const rowKeyIndexCache = new WeakMap<
  Record<string, unknown>,
  { exactLower: Map<string, string>; bareLower: Map<string, string> }
>();

function getRowKeyIndex(row: Record<string, unknown>) {
  let idx = rowKeyIndexCache.get(row);
  if (!idx) {
    const exactLower = new Map<string, string>();
    const bareLower = new Map<string, string>();
    for (const k of Object.keys(row)) {
      const kl = k.toLowerCase();
      if (!exactLower.has(kl)) exactLower.set(kl, k);
      const dot = kl.indexOf('.');
      if (dot >= 0) {
        const bare = kl.slice(dot + 1);
        if (!bareLower.has(bare)) bareLower.set(bare, k);
      }
    }
    idx = { exactLower, bareLower };
    rowKeyIndexCache.set(row, idx);
  }
  return idx;
}

export function lookupRowValue(
  row: Record<string, unknown> | undefined | null,
  colName?: string
): { found: boolean; value: unknown } {
  if (!row || !colName?.trim()) {
    return { found: false, value: undefined };
  }
  const key = colName.trim();
  if (key in row) {
    return { found: true, value: row[key] };
  }
  const idx = getRowKeyIndex(row);
  const lower = key.toLowerCase();
  const exactHit = idx.exactLower.get(lower);
  if (exactHit !== undefined) {
    return { found: true, value: row[exactHit] };
  }
  // Fallback for alias-prefixed (t0.COL) vs bare (COL)
  const dot = lower.indexOf('.');
  if (dot >= 0) {
    const bare = lower.slice(dot + 1);
    const bareHit = idx.exactLower.get(bare) ?? idx.bareLower.get(bare);
    if (bareHit !== undefined) {
      return { found: true, value: row[bareHit] };
    }
  } else {
    const aliasHit = idx.bareLower.get(lower);
    if (aliasHit !== undefined) {
      return { found: true, value: row[aliasHit] };
    }
  }
  return { found: false, value: undefined };
}

export function formatSampleValue(val: unknown, maxLen = 28): FormattedSampleVal {
  if (val === null || val === undefined) {
    return { text: 'NULL', fullText: 'NULL', isNull: true, isEmpty: false };
  }
  const fullText = typeof val === 'object' ? JSON.stringify(val) : String(val);
  if (fullText === '') {
    return { text: '""', fullText: '(空字符串)', isNull: false, isEmpty: true };
  }
  const singleLine = fullText.replace(/\r?\n/g, '↵');
  const text = singleLine.length > maxLen ? `${singleLine.slice(0, maxLen)}…` : singleLine;
  return { text, fullText, isNull: false, isEmpty: false };
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n);
}

interface ParsedDateParts {
  y: number;
  m: number;
  d: number;
  H: number;
  M: number;
  S: number;
}

function parseDateParts(raw: unknown): ParsedDateParts | null {
  if (raw === null || raw === undefined) return null;
  const s = String(raw).trim();
  if (!s) return null;
  // Pure 8-digit YYYYMMDD
  if (/^\d{8}$/.test(s)) {
    return {
      y: parseInt(s.slice(0, 4), 10),
      m: parseInt(s.slice(4, 6), 10),
      d: parseInt(s.slice(6, 8), 10),
      H: 0,
      M: 0,
      S: 0,
    };
  }
  // Pure 14-digit YYYYMMDDHHmmss
  if (/^\d{14}$/.test(s)) {
    return {
      y: parseInt(s.slice(0, 4), 10),
      m: parseInt(s.slice(4, 6), 10),
      d: parseInt(s.slice(6, 8), 10),
      H: parseInt(s.slice(8, 10), 10),
      M: parseInt(s.slice(10, 12), 10),
      S: parseInt(s.slice(12, 14), 10),
    };
  }
  // ISO / SQL date-time string without timezone drift: YYYY-MM-DD[ T]HH:mm[:ss[.SSS]]
  const isoMatch = s.match(
    /^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})(?:[T\s]+(\d{1,2}):(\d{1,2})(?::(\d{1,2}))?(?:\.\d+)?)?/
  );
  if (isoMatch) {
    return {
      y: parseInt(isoMatch[1], 10),
      m: parseInt(isoMatch[2], 10),
      d: parseInt(isoMatch[3], 10),
      H: isoMatch[4] ? parseInt(isoMatch[4], 10) : 0,
      M: isoMatch[5] ? parseInt(isoMatch[5], 10) : 0,
      S: isoMatch[6] ? parseInt(isoMatch[6], 10) : 0,
    };
  }
  // Pure time HH:mm[:ss]
  const timeMatch = s.match(/^(\d{1,2}):(\d{1,2})(?::(\d{1,2}))?/);
  if (timeMatch) {
    return {
      y: 1970,
      m: 1,
      d: 1,
      H: parseInt(timeMatch[1], 10),
      M: parseInt(timeMatch[2], 10),
      S: timeMatch[3] ? parseInt(timeMatch[3], 10) : 0,
    };
  }
  const fallback = new Date(s);
  if (!Number.isNaN(fallback.getTime())) {
    return {
      y: fallback.getFullYear(),
      m: fallback.getMonth() + 1,
      d: fallback.getDate(),
      H: fallback.getHours(),
      M: fallback.getMinutes(),
      S: fallback.getSeconds(),
    };
  }
  return null;
}

function formatDateByPattern(raw: unknown, pattern: string): string {
  if (raw === null || raw === undefined) return '';
  const s = String(raw).trim();
  if (!s) return '';
  const parts = parseDateParts(s);
  if (!parts) return s;
  const effectivePattern = pattern && pattern.trim() ? pattern.trim() : 'yyyy-MM-dd HH:mm:ss';
  return effectivePattern
    .replace(/yyyy/g, String(parts.y).padStart(4, '0'))
    .replace(/MM/g, pad2(parts.m))
    .replace(/dd/g, pad2(parts.d))
    .replace(/HH/g, pad2(parts.H))
    .replace(/mm/g, pad2(parts.M))
    .replace(/ss/g, pad2(parts.S));
}

function parseNumeric(val: unknown): number | null {
  if (val === null || val === undefined) return null;
  if (typeof val === 'number') return Number.isFinite(val) ? val : null;
  const s = String(val).trim().replace(/,/g, '');
  if (!s) return null;
  const n = Number(s);
  return Number.isFinite(n) ? n : null;
}

function normalizeDecimalString(val: unknown): string | null {
  if (val === null || val === undefined) return null;
  const s = String(val).trim().replace(/,/g, '');
  if (!s) return null;
  if (/^[+-]?\d+(?:\.\d+)?$/.test(s)) {
    return s;
  }
  const n = Number(s);
  if (!Number.isFinite(n)) return null;
  return String(n);
}

/**
 * Exact decimal HALF_UP rounding matching Java BigDecimal.setScale(scale, RoundingMode.HALF_UP)
 */
function roundHalfUpDecimalString(raw: string, scale: number): string {
  const s = raw.trim();
  const neg = s.startsWith('-');
  const unsigned = s.replace(/^[+-]/, '');
  const [intPartRaw, fracPartRaw = ''] = unsigned.split('.');
  const intDigits = intPartRaw.replace(/^0+(?=\d)/, '') || '0';
  if (scale <= 0) {
    const firstFrac = fracPartRaw.length > 0 ? parseInt(fracPartRaw[0], 10) : 0;
    let carry = firstFrac >= 5 ? 1 : 0;
    const digits = intDigits.split('').map((c) => parseInt(c, 10));
    for (let i = digits.length - 1; i >= 0 && carry > 0; i--) {
      const sum = digits[i] + carry;
      digits[i] = sum % 10;
      carry = Math.floor(sum / 10);
    }
    if (carry > 0) digits.unshift(carry);
    const joined = digits.join('');
    return neg && joined !== '0' ? `-${joined}` : joined;
  }
  const paddedFrac = fracPartRaw.padEnd(scale + 1, '0');
  const roundDigit = parseInt(paddedFrac[scale], 10);
  const kept = `${intDigits}${paddedFrac.slice(0, scale)}`.split('').map((c) => parseInt(c, 10));
  let carry = roundDigit >= 5 ? 1 : 0;
  for (let i = kept.length - 1; i >= 0 && carry > 0; i--) {
    const sum = kept[i] + carry;
    kept[i] = sum % 10;
    carry = Math.floor(sum / 10);
  }
  if (carry > 0) kept.unshift(carry);
  const totalStr = kept.join('').padStart(scale + 1, '0');
  const outInt = totalStr.slice(0, totalStr.length - scale).replace(/^0+(?=\d)/, '') || '0';
  const outFrac = totalStr.slice(totalStr.length - scale);
  const isZero = /^0+$/.test(outInt) && /^0+$/.test(outFrac);
  return `${neg && !isZero ? '-' : ''}${outInt}.${outFrac}`;
}

/**
 * Exact decimal YUAN_TO_FEN matching Java BigDecimal.multiply(100).longValue() (truncate toward zero)
 */
function yuanToFenTrunc(val: unknown): number | null {
  const s = normalizeDecimalString(val);
  if (s === null) return null;
  const neg = s.startsWith('-');
  const unsigned = s.replace(/^[+-]/, '');
  const [intPart, fracPart = ''] = unsigned.split('.');
  const frac2 = `${fracPart}00`.slice(0, 2);
  const combined = `${intPart}${frac2}`.replace(/^0+(?=\d)/, '') || '0';
  const num = Number(combined);
  if (!Number.isFinite(num)) return null;
  return neg && num !== 0 ? -num : num;
}

/**
 * Exact decimal FEN_TO_YUAN matching Java BigDecimal.divide(100, 2, RoundingMode.HALF_UP)
 */
function fenToYuanHalfUp(val: unknown): string | null {
  const s = normalizeDecimalString(val);
  if (s === null) return null;
  const neg = s.startsWith('-');
  const unsigned = s.replace(/^[+-]/, '');
  const [intPart, fracPart = ''] = unsigned.split('.');
  const paddedInt = intPart.padStart(3, '0');
  const shifted = `${paddedInt.slice(0, paddedInt.length - 2)}.${paddedInt.slice(paddedInt.length - 2)}${fracPart}`;
  return roundHalfUpDecimalString(`${neg ? '-' : ''}${shifted}`, 2);
}

function stripTrailingZeroStr(raw: string): string {
  const s = raw.trim();
  if (!/^[+-]?\d+\.\d+$/.test(s)) return raw;
  const cleaned = s.replace(/(\.\d*?[1-9])0+$/, '$1').replace(/\.0+$/, '');
  return cleaned === '-0' ? '0' : cleaned;
}

function resolveCanonicalType(targetMeta?: ColumnMeta): string {
  if (!targetMeta) return 'STRING';
  if (targetMeta.canonicalType) {
    return targetMeta.canonicalType.toUpperCase();
  }
  const nt = (targetMeta.nativeType || '').toUpperCase();
  if (nt.includes('TIMESTAMP') || nt === 'DATETIME') return 'TIMESTAMP';
  if (nt === 'DATE') return 'DATE';
  if (nt === 'TIME') return 'TIME';
  if (nt.includes('BOOL') || nt === 'BIT') return 'BOOLEAN';
  if (nt.includes('BIGINT') || nt === 'INT8') return 'BIGINT';
  if (nt.includes('TINYINT')) return 'TINYINT';
  if (nt.includes('SMALLINT')) return 'SMALLINT';
  if (nt.includes('INT')) return 'INT';
  if (nt.includes('DEC') || nt.includes('NUM') || nt.includes('MONEY')) return 'DECIMAL';
  if (nt.includes('DOUBLE') || nt.includes('FLOAT') || nt.includes('REAL')) return 'DOUBLE';
  if (nt.includes('BLOB') || nt.includes('BYTEA') || nt.includes('BINARY') || nt.includes('RAW')) return 'BLOB';
  if (nt.includes('CLOB') || nt.includes('TEXT')) return 'TEXT';
  return 'STRING';
}

function isFallbackTransformRule(ruleRaw: string): boolean {
  const upper = ruleRaw.trim().toUpperCase();
  return (
    upper === 'NULL_TO_EMPTY' ||
    upper === 'NULL_TO_SPACE' ||
    upper === 'NULL_TO_ZERO' ||
    upper === 'NULL_TO_DEFAULT'
  );
}

export function applySingleTransform(
  val: unknown,
  ruleRaw: string,
  targetMeta?: ColumnMeta
): unknown {
  const rule = ruleRaw.trim();
  const upper = rule.toUpperCase();

  // Stage 2 fallback ops (handle null/empty)
  if (upper === 'NULL_TO_EMPTY') {
    return val === null || val === undefined ? '' : val;
  }
  if (upper === 'NULL_TO_SPACE') {
    return val === null || val === undefined || (typeof val === 'string' && val === '') ? ' ' : val;
  }
  if (upper === 'NULL_TO_ZERO') {
    return val === null || val === undefined || (typeof val === 'string' && val.trim() === '') ? 0 : val;
  }
  if (upper === 'NULL_TO_DEFAULT') {
    const ct = resolveCanonicalType(targetMeta);
    const isStringLike = ct === 'STRING' || ct === 'TEXT';
    const isEmpty =
      val === null ||
      val === undefined ||
      (typeof val === 'string' && (isStringLike ? val.length === 0 : val.trim().length === 0));
    if (!isEmpty) {
      return val;
    }
    if (
      ct === 'TINYINT' ||
      ct === 'SMALLINT' ||
      ct === 'INT' ||
      ct === 'BIGINT' ||
      ct === 'LONG' ||
      ct === 'NUMBER' ||
      ct === 'DECIMAL' ||
      ct === 'FLOAT' ||
      ct === 'DOUBLE'
    ) {
      return 0;
    }
    if (ct === 'BOOLEAN') {
      return false;
    }
    if (ct === 'DATE') {
      return '1970-01-01';
    }
    if (ct === 'TIME') {
      return '00:00:00';
    }
    if (ct === 'TIMESTAMP' || ct === 'DATETIME' || ct === 'TIMESTAMPTZ') {
      return '1970-01-01 00:00:00';
    }
    if (ct === 'BYTES' || ct === 'BLOB') {
      return '';
    }
    return ' ';
  }

  // All remaining normal ops return null if val is null/undefined (matches TransformEngine.java:1119)
  if (val === null || val === undefined) {
    return null;
  }

  if (upper === 'TRIM') {
    return String(val).trim();
  }
  if (upper === 'UPPER') {
    return String(val).toUpperCase();
  }
  if (upper === 'LOWER') {
    return String(val).toLowerCase();
  }
  if (upper === 'STRIP_NUL') {
    return String(val).replace(/\u0000/g, '');
  }
  if (upper === 'REMOVE_NEWLINE') {
    // Matches TransformEngine.java:1128 -> remove to empty string ""
    return String(val).replace(/\r\n|\n|\r/g, '');
  }
  if (upper === 'EMPTY_TO_NULL') {
    return String(val).trim() === '' ? null : val;
  }
  if (upper === 'TO_INT' || upper === 'TO_LONG') {
    const n = parseNumeric(val);
    if (n === null) return null;
    return Math.trunc(n);
  }
  const decMatch = upper.match(/^TO_DECIMAL(?:\((\d+)\))?$/);
  if (decMatch) {
    const decStr = normalizeDecimalString(val);
    if (decStr === null) return null;
    if (decMatch[1] !== undefined) {
      const scale = Math.min(10, Math.max(0, parseInt(decMatch[1], 10)));
      return roundHalfUpDecimalString(decStr, scale);
    }
    // No scale arg: preserve original scale (matches TransformEngine.java:1143)
    return decStr;
  }
  if (upper === 'STRIP_TRAILING_ZERO') {
    const s = String(val).trim();
    if (!s) return val;
    const decStr = normalizeDecimalString(s);
    if (decStr !== null) {
      return stripTrailingZeroStr(decStr);
    }
    return val;
  }
  if (upper === 'ZERO_TO_NULL') {
    const n = parseNumeric(val);
    if (n !== null && n === 0) return null;
    return val;
  }
  if (upper === 'YUAN_TO_FEN') {
    // Matches TransformEngine.java:1147 -> BigDecimal * 100 truncate toward zero
    const res = yuanToFenTrunc(val);
    return res !== null ? res : null;
  }
  if (upper === 'FEN_TO_YUAN') {
    // Matches TransformEngine.java:1151 -> BigDecimal / 100 scale 2 HALF_UP
    const res = fenToYuanHalfUp(val);
    return res !== null ? res : null;
  }
  if (upper === 'MASK_PHONE') {
    // Matches TransformEngine.java:1333 -> only mask exact 11-char phone
    const s = String(val).trim();
    if (s.length === 11) {
      return `${s.slice(0, 3)}****${s.slice(7)}`;
    }
    return s;
  }
  if (upper === 'MASK_IDCARD') {
    // Matches TransformEngine.java:1341 -> mask >=15-char ID card with fixed 8 stars
    const s = String(val).trim();
    if (s.length >= 15) {
      return `${s.slice(0, 6)}********${s.slice(-4)}`;
    }
    return s;
  }
  if (upper === 'FORMAT_DATE') {
    if (typeof val === 'string' && val.trim() === '') return null;
    return formatDateByPattern(val, 'yyyy-MM-dd HH:mm:ss');
  }
  const fmtMatch = rule.match(/^FORMAT_DATE\((.+)\)$/i);
  if (fmtMatch) {
    if (typeof val === 'string' && val.trim() === '') return null;
    return formatDateByPattern(val, fmtMatch[1].trim());
  }
  return val;
}

function applyTransformPipeline(
  initialVal: unknown,
  fm: FieldMappingSpec,
  targetMeta: ColumnMeta | undefined,
  stripNul: boolean
): { value: unknown; byteTruncated: boolean } {
  let val: unknown = initialVal;
  // 1. defaultVal fallback (matches TransformEngine.java:1084)
  if ((val === null || val === undefined) && fm.defaultVal !== undefined && fm.defaultVal !== '') {
    val = fm.defaultVal;
  }
  // 2. global stripNul (matches TransformEngine.java:1087)
  if (stripNul && typeof val === 'string' && val.indexOf('\u0000') >= 0) {
    val = val.replace(/\u0000/g, '');
  }
  // 3. Two-stage transform execution: normalOps first, then fallbackOps (matches TransformEngine.java:1093-1102)
  const transforms = Array.isArray(fm.transforms) ? fm.transforms.filter((t) => t && t.trim()) : [];
  if (transforms.length > 0) {
    const normalOps: string[] = [];
    const fallbackOps: string[] = [];
    for (const tr of transforms) {
      if (isFallbackTransformRule(tr)) {
        fallbackOps.push(tr);
      } else {
        normalOps.push(tr);
      }
    }
    for (const op of normalOps) {
      val = applySingleTransform(val, op, targetMeta);
    }
    for (const op of fallbackOps) {
      val = applySingleTransform(val, op, targetMeta);
    }
  }
  // 4. Target length truncation (respecting Oracle/DM8 BYTE semantics charUsed === 'B')
  let byteTruncated = false;
  if (
    fm.onExceedLen === 'TRUNCATE' &&
    typeof val === 'string' &&
    targetMeta?.length &&
    targetMeta.length > 0
  ) {
    if ((targetMeta.charUsed || '').toUpperCase() === 'B') {
      const res = truncateByUtf8Bytes(val, targetMeta.length);
      val = res.value;
      byteTruncated = res.truncated;
    } else if (val.length > targetMeta.length) {
      val = val.slice(0, targetMeta.length);
    }
  }
  return { value: val, byteTruncated };
}

// =========================================================================
// Instant client-side evaluator for `$tgt.<COL>` derivation expressions
// =========================================================================

const EVAL_DIRECT_TGT_RE = /^\$tgt\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)$/i;
const EVAL_IDENT_PATH_RE = /^[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_.\u4e00-\u9fa5]*$/;
const EVAL_STRICT_NUM_RE = /^[+-]?\d+(?:\.\d+)?$/;

function evalIsQuotedString(s: string): boolean {
  if (s.length < 2) return false;
  const q = s[0];
  if ((q !== "'" && q !== '"') || s[s.length - 1] !== q) return false;
  let esc = false;
  for (let i = 1; i < s.length - 1; i++) {
    const ch = s[i];
    if (esc) esc = false;
    else if (ch === '\\') esc = true;
    else if (ch === q) return false;
  }
  return !esc;
}

function evalUnquoteString(s: string): string {
  const inner = s.slice(1, -1);
  let out = '';
  for (let i = 0; i < inner.length; i++) {
    const ch = inner[i];
    if (ch === '\\' && i + 1 < inner.length) {
      const next = inner[i + 1];
      if (next === 'n') {
        out += '\n';
        i++;
      } else if (next === 'r') {
        out += '\r';
        i++;
      } else if (next === 't') {
        out += '\t';
        i++;
      } else if (next === '\\') {
        out += '\\';
        i++;
      } else if (next === "'") {
        out += "'";
        i++;
      } else if (next === '"') {
        out += '"';
        i++;
      } else if (next === '#' && inner[i + 2] === '{') {
        out += '#{';
        i += 2;
      } else {
        out += `\\${next}`;
        i++;
      }
    } else {
      out += ch;
    }
  }
  return out;
}

function evalStripOuterParens(raw: string): string {
  let s = raw.trim();
  while (s.length >= 2 && s[0] === '(' && s[s.length - 1] === ')') {
    let depth = 0;
    let quote: "'" | '"' | null = null;
    let esc = false;
    let wrapsAll = true;
    for (let i = 0; i < s.length; i++) {
      const ch = s[i];
      if (quote) {
        if (esc) esc = false;
        else if (ch === '\\') esc = true;
        else if (ch === quote) quote = null;
        continue;
      }
      if (ch === "'" || ch === '"') {
        quote = ch;
        continue;
      }
      if (ch === '(') depth++;
      else if (ch === ')') {
        depth--;
        if (depth === 0 && i < s.length - 1) {
          wrapsAll = false;
          break;
        }
      }
    }
    if (wrapsAll && depth === 0) s = s.slice(1, -1).trim();
    else break;
  }
  return s;
}

function evalSplitTopLevelTernary(s: string): { cond: string; whenTrue: string; whenFalse: string } | null {
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let esc = false;
  let qIdx = -1;
  let ternDepth = 0;
  let colonIdx = -1;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (esc) esc = false;
      else if (ch === '\\') esc = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      continue;
    }
    if (ch === '(' || ch === '[' || ch === '{') depth++;
    else if (ch === ')' || ch === ']' || ch === '}') depth = Math.max(0, depth - 1);
    else if (depth === 0) {
      if (ch === '?') {
        if (qIdx === -1) qIdx = i;
        else ternDepth++;
      } else if (ch === ':' && qIdx !== -1) {
        if (ternDepth === 0) {
          colonIdx = i;
          break;
        }
        ternDepth--;
      }
    }
  }
  if (qIdx === -1 || colonIdx === -1) return null;
  return {
    cond: s.slice(0, qIdx).trim(),
    whenTrue: s.slice(qIdx + 1, colonIdx).trim(),
    whenFalse: s.slice(colonIdx + 1).trim(),
  };
}

function evalSplitTopLevelLogical(s: string, op: '||' | '&&'): string[] {
  const parts: string[] = [];
  let cur = '';
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let esc = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      cur += ch;
      if (esc) esc = false;
      else if (ch === '\\') esc = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      cur += ch;
      continue;
    }
    if (ch === '(' || ch === '[' || ch === '{') {
      depth++;
      cur += ch;
      continue;
    }
    if (ch === ')' || ch === ']' || ch === '}') {
      depth = Math.max(0, depth - 1);
      cur += ch;
      continue;
    }
    if (depth === 0 && s.slice(i, i + 2) === op) {
      parts.push(cur.trim());
      cur = '';
      i++;
      continue;
    }
    cur += ch;
  }
  if (cur.trim() || parts.length > 0) parts.push(cur.trim());
  return parts;
}

function evalSplitTopLevelComparison(
  s: string
): { lhs: string; op: '==' | '!=' | '>=' | '<=' | '>' | '<'; rhs: string } | null {
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let esc = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (esc) esc = false;
      else if (ch === '\\') esc = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      continue;
    }
    if (ch === '(' || ch === '[' || ch === '{') depth++;
    else if (ch === ')' || ch === ']' || ch === '}') depth = Math.max(0, depth - 1);
    else if (depth === 0) {
      const two = s.slice(i, i + 2);
      if (two === '==' || two === '!=' || two === '>=' || two === '<=') {
        return { lhs: s.slice(0, i).trim(), op: two, rhs: s.slice(i + 2).trim() };
      }
      if ((ch === '>' || ch === '<') && s[i + 1] !== '=') {
        return { lhs: s.slice(0, i).trim(), op: ch, rhs: s.slice(i + 1).trim() };
      }
    }
  }
  return null;
}

function evalParseCall(s: string): { fn: string; args: string[] } | null {
  const m = /^([A-Za-z_][A-Za-z0-9_.]*)\s*\(/.exec(s);
  if (!m || !s.endsWith(')')) return null;
  const openIdx = s.indexOf('(');
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let esc = false;
  for (let i = openIdx; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (esc) esc = false;
      else if (ch === '\\') esc = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      continue;
    }
    if (ch === '(') depth++;
    else if (ch === ')') {
      depth--;
      if (depth === 0 && i !== s.length - 1) return null;
    }
  }
  if (depth !== 0) return null;
  const inner = s.slice(openIdx + 1, -1).trim();
  if (!inner) return { fn: m[1], args: [] };

  const args: string[] = [];
  let cur = '';
  depth = 0;
  quote = null;
  esc = false;
  for (let i = 0; i < inner.length; i++) {
    const ch = inner[i];
    if (quote) {
      cur += ch;
      if (esc) esc = false;
      else if (ch === '\\') esc = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      cur += ch;
      continue;
    }
    if (ch === '(' || ch === '[' || ch === '{') {
      depth++;
      cur += ch;
      continue;
    }
    if (ch === ')' || ch === ']' || ch === '}') {
      depth = Math.max(0, depth - 1);
      cur += ch;
      continue;
    }
    if (ch === ',' && depth === 0) {
      args.push(cur.trim());
      cur = '';
      continue;
    }
    cur += ch;
  }
  if (cur.trim() || args.length > 0) args.push(cur.trim());
  return { fn: m[1], args };
}

function valuesEqualTolerantJs(a: unknown, b: unknown): boolean {
  if (a === b) return true;
  const aNil = a === null || a === undefined;
  const bNil = b === null || b === undefined;
  if (aNil && bNil) return true;
  if (aNil || bNil) return false;
  if (typeof a === 'number' && typeof b === 'number') {
    return a === b;
  }
  if (typeof a === 'number' || typeof b === 'number') {
    const na = toStrictFiniteNumber(a);
    const nb = toStrictFiniteNumber(b);
    if (na !== null && nb !== null) {
      return na === nb;
    }
  }
  return String(a) === String(b);
}

function toStrictFiniteNumber(val: unknown): number | null {
  if (val === null || val === undefined || typeof val === 'boolean') return null;
  if (typeof val === 'number') return Number.isFinite(val) ? val : null;
  const s = String(val).trim().replace(/,/g, '');
  if (!s || !EVAL_STRICT_NUM_RE.test(s)) return null;
  const n = Number(s);
  return Number.isFinite(n) ? n : null;
}

function isAviatorTruthyJs(val: unknown): boolean {
  if (val === null || val === undefined || val === false) return false;
  if (val === true) return true;
  if (typeof val === 'number') return val !== 0 && !Number.isNaN(val);
  if (typeof val === 'string') {
    const low = val.trim().toLowerCase();
    return low !== '' && low !== 'false' && low !== '0';
  }
  return true;
}

function lookupDictMapForEval(
  rawDictCode: string,
  dictLookupMap: Map<string, Map<string, string>>
): Map<string, string> | undefined {
  const code = rawDictCode.trim();
  if (!code) return undefined;
  const exact = dictLookupMap.get(code);
  if (exact) return exact;
  const upper = code.toUpperCase();
  return (
    dictLookupMap.get(`${DICT_CI_PREFIX}${upper}`) ??
    dictLookupMap.get(upper) ??
    dictLookupMap.get(`${DICT_CI_NAME_PREFIX}${upper}`)
  );
}

/**
 * Instant client-side evaluator for common `$tgt.<COL>` derivation expressions:
 * supports `$tgt.A`, `dict(..., $tgt.A[, def])`, `decode($tgt.A, ...)`, `inList(...)`,
 * `isBlank`, `isNotBlank`, `string.contains/startsWith/endsWith`, `toDecimal` / numeric
 * comparisons, `str`/`trim`/`upper`/`lower`/`concat`/`coalesce`/`ifNull`/`ifBlank`/`ifElse`,
 * and nested ternary chains. Returns `{ ok: false, value: undefined }` cleanly for
 * server-only or unsupported expressions so callers fall back to Dry-Run / sandbox.
 */
export function evalSimpleTargetDeriveExpr(
  expr: string | undefined,
  sourceRow: Record<string, unknown> | undefined,
  computedTargetRow: Record<string, unknown> | undefined,
  dictLookupMap: Map<string, Map<string, string>>
): { ok: boolean; value: unknown } {
  const root = (expr || '').trim();
  if (!root) return { ok: false, value: undefined };

  const evalNode = (raw: string, depth: number): { ok: boolean; value: unknown } => {
    if (depth > 48) return { ok: false, value: undefined };
    const s = evalStripOuterParens(raw);
    if (!s) return { ok: false, value: undefined };

    // 1. Ternary: cond ? whenTrue : whenFalse
    const tern = evalSplitTopLevelTernary(s);
    if (tern) {
      const cRes = evalNode(tern.cond, depth + 1);
      if (!cRes.ok) return { ok: false, value: undefined };
      return isAviatorTruthyJs(cRes.value)
        ? evalNode(tern.whenTrue, depth + 1)
        : evalNode(tern.whenFalse, depth + 1);
    }

    // 2. Logical OR (||)
    const orParts = evalSplitTopLevelLogical(s, '||');
    if (orParts.length > 1) {
      for (const part of orParts) {
        const res = evalNode(part, depth + 1);
        if (!res.ok) return { ok: false, value: undefined };
        if (isAviatorTruthyJs(res.value)) return { ok: true, value: true };
      }
      return { ok: true, value: false };
    }

    // 3. Logical AND (&&)
    const andParts = evalSplitTopLevelLogical(s, '&&');
    if (andParts.length > 1) {
      for (const part of andParts) {
        const res = evalNode(part, depth + 1);
        if (!res.ok) return { ok: false, value: undefined };
        if (!isAviatorTruthyJs(res.value)) return { ok: true, value: false };
      }
      return { ok: true, value: true };
    }

    // 4. Comparisons: ==, !=, >=, <=, >, <
    const cmp = evalSplitTopLevelComparison(s);
    if (cmp) {
      const lRes = evalNode(cmp.lhs, depth + 1);
      if (!lRes.ok) return { ok: false, value: undefined };
      const rRes = evalNode(cmp.rhs, depth + 1);
      if (!rRes.ok) return { ok: false, value: undefined };
      const lv = lRes.value;
      const rv = rRes.value;
      if (cmp.op === '==') return { ok: true, value: valuesEqualTolerantJs(lv, rv) };
      if (cmp.op === '!=') return { ok: true, value: !valuesEqualTolerantJs(lv, rv) };
      if (lv === null || lv === undefined || rv === null || rv === undefined) {
        return { ok: true, value: false };
      }
      const ln = toStrictFiniteNumber(lv);
      const rn = toStrictFiniteNumber(rv);
      if (ln !== null && rn !== null) {
        if (cmp.op === '>') return { ok: true, value: ln > rn };
        if (cmp.op === '>=') return { ok: true, value: ln >= rn };
        if (cmp.op === '<') return { ok: true, value: ln < rn };
        return { ok: true, value: ln <= rn };
      }
      const ls = String(lv);
      const rs = String(rv);
      if (cmp.op === '>') return { ok: true, value: ls > rs };
      if (cmp.op === '>=') return { ok: true, value: ls >= rs };
      if (cmp.op === '<') return { ok: true, value: ls < rs };
      return { ok: true, value: ls <= rs };
    }

    // 5. Unary !
    if (s.startsWith('!') && !s.startsWith('!=')) {
      const inner = evalNode(s.slice(1), depth + 1);
      if (!inner.ok) return { ok: false, value: undefined };
      return { ok: true, value: !isAviatorTruthyJs(inner.value) };
    }

    // 6. Literals
    if (s === 'nil' || s === 'null') return { ok: true, value: null };
    if (s === 'true') return { ok: true, value: true };
    if (s === 'false') return { ok: true, value: false };
    if (evalIsQuotedString(s)) return { ok: true, value: evalUnquoteString(s) };
    if (/^[+-]?\d+(?:\.\d+)?[MN]?$/.test(s)) {
      const n = Number(s.replace(/[MN]$/, ''));
      if (Number.isFinite(n)) return { ok: true, value: n };
    }

    // 7. Target column ref: $tgt.<COL>
    const tgtMatch = EVAL_DIRECT_TGT_RE.exec(s);
    if (tgtMatch) {
      const hit = lookupRowValue(computedTargetRow, tgtMatch[1]);
      if (!hit.found) return { ok: false, value: undefined };
      return { ok: true, value: hit.value };
    }

    // 8. Built-in functions
    const call = evalParseCall(s);
    if (call) {
      const { fn, args } = call;

      if (fn === 'isBlank' && args.length === 1) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        return {
          ok: true,
          value: v.value === null || v.value === undefined || String(v.value).trim() === '',
        };
      }
      if (fn === 'isNotBlank' && args.length === 1) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        return {
          ok: true,
          value: v.value !== null && v.value !== undefined && String(v.value).trim() !== '',
        };
      }
      if (fn === 'inList') {
        if (args.length < 2) return { ok: true, value: false };
        const targetRes = evalNode(args[0], depth + 1);
        if (!targetRes.ok) return { ok: false, value: undefined };
        const targetVal = targetRes.value;
        const targetNil = targetVal === null || targetVal === undefined;
        for (let i = 1; i < args.length; i++) {
          const candRes = evalNode(args[i], depth + 1);
          if (!candRes.ok) return { ok: false, value: undefined };
          const candNil = candRes.value === null || candRes.value === undefined;
          if (targetNil) {
            if (candNil) return { ok: true, value: true };
          } else if (!candNil && valuesEqualTolerantJs(targetVal, candRes.value)) {
            return { ok: true, value: true };
          }
        }
        return { ok: true, value: false };
      }
      if (fn === 'decode' && args.length >= 3) {
        const targetRes = evalNode(args[0], depth + 1);
        if (!targetRes.ok) return { ok: false, value: undefined };
        const tv = targetRes.value;
        for (let i = 1; i + 1 < args.length; i += 2) {
          const kRes = evalNode(args[i], depth + 1);
          if (!kRes.ok) return { ok: false, value: undefined };
          if (valuesEqualTolerantJs(tv, kRes.value)) {
            return evalNode(args[i + 1], depth + 1);
          }
        }
        if (args.length % 2 === 0) {
          return evalNode(args[args.length - 1], depth + 1);
        }
        return { ok: true, value: null };
      }
      if (fn === 'dict' && (args.length === 2 || args.length === 3)) {
        const codeRes = evalNode(args[0], depth + 1);
        const valRes = evalNode(args[1], depth + 1);
        if (!codeRes.ok || !valRes.ok) return { ok: false, value: undefined };
        const dictItems =
          codeRes.value !== null && codeRes.value !== undefined
            ? lookupDictMapForEval(String(codeRes.value), dictLookupMap)
            : undefined;
        const rv = valRes.value;
        if (dictItems && rv !== null && rv !== undefined && String(rv).trim() !== '') {
          const strKey = String(rv);
          const hit = dictItems.get(strKey) ?? dictItems.get(strKey.trim());
          if (hit !== undefined) {
            return { ok: true, value: hit };
          }
        }
        if (args.length === 3) {
          return evalNode(args[2], depth + 1);
        }
        return { ok: true, value: null };
      }
      if (fn === 'str' && args.length === 1) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        return { ok: true, value: v.value === null || v.value === undefined ? 'null' : String(v.value) };
      }
      if ((fn === 'toDecimal' || fn === 'decimal') && (args.length === 1 || args.length === 2)) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        const n = toStrictFiniteNumber(v.value);
        if (n !== null) return { ok: true, value: n };
        if (args.length === 2) return evalNode(args[1], depth + 1);
        return { ok: true, value: null };
      }
      if ((fn === 'toInt' || fn === 'toLong' || fn === 'long') && (args.length === 1 || args.length === 2)) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        const n = toStrictFiniteNumber(v.value);
        if (n !== null) return { ok: true, value: Math.trunc(n) };
        if (args.length === 2) return evalNode(args[1], depth + 1);
        return { ok: true, value: null };
      }
      if (fn === 'string.contains' && args.length === 2) {
        const a = evalNode(args[0], depth + 1);
        const b = evalNode(args[1], depth + 1);
        if (!a.ok || !b.ok) return { ok: false, value: undefined };
        if (a.value === null || a.value === undefined || b.value === null || b.value === undefined) {
          return { ok: true, value: false };
        }
        return { ok: true, value: String(a.value).includes(String(b.value)) };
      }
      if (fn === 'string.startsWith' && args.length === 2) {
        const a = evalNode(args[0], depth + 1);
        const b = evalNode(args[1], depth + 1);
        if (!a.ok || !b.ok) return { ok: false, value: undefined };
        if (a.value === null || a.value === undefined || b.value === null || b.value === undefined) {
          return { ok: true, value: false };
        }
        return { ok: true, value: String(a.value).startsWith(String(b.value)) };
      }
      if (fn === 'string.endsWith' && args.length === 2) {
        const a = evalNode(args[0], depth + 1);
        const b = evalNode(args[1], depth + 1);
        if (!a.ok || !b.ok) return { ok: false, value: undefined };
        if (a.value === null || a.value === undefined || b.value === null || b.value === undefined) {
          return { ok: true, value: false };
        }
        return { ok: true, value: String(a.value).endsWith(String(b.value)) };
      }
      if (fn === 'trim' && args.length === 1) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        return { ok: true, value: v.value === null || v.value === undefined ? null : String(v.value).trim() };
      }
      if (fn === 'upper' && args.length === 1) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        return { ok: true, value: v.value === null || v.value === undefined ? null : String(v.value).toUpperCase() };
      }
      if (fn === 'lower' && args.length === 1) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        return { ok: true, value: v.value === null || v.value === undefined ? null : String(v.value).toLowerCase() };
      }
      if ((fn === 'length' || fn === 'string.length') && args.length === 1) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        return { ok: true, value: v.value === null || v.value === undefined ? 0 : String(v.value).length };
      }
      if (fn === 'coalesce') {
        for (const a of args) {
          const r = evalNode(a, depth + 1);
          if (!r.ok) return { ok: false, value: undefined };
          if (r.value !== null && r.value !== undefined && r.value !== '') {
            return { ok: true, value: r.value };
          }
        }
        return { ok: true, value: null };
      }
      if (fn === 'ifNull' && args.length === 2) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        return v.value !== null && v.value !== undefined ? v : evalNode(args[1], depth + 1);
      }
      if (fn === 'ifBlank' && args.length === 2) {
        const v = evalNode(args[0], depth + 1);
        if (!v.ok) return { ok: false, value: undefined };
        const blank = v.value === null || v.value === undefined || String(v.value).trim() === '';
        return blank ? evalNode(args[1], depth + 1) : v;
      }
      if (fn === 'ifElse' && args.length === 3) {
        const c = evalNode(args[0], depth + 1);
        if (!c.ok) return { ok: false, value: undefined };
        return isAviatorTruthyJs(c.value) ? evalNode(args[1], depth + 1) : evalNode(args[2], depth + 1);
      }
      if (fn === 'concat') {
        let joined = '';
        for (const a of args) {
          const r = evalNode(a, depth + 1);
          if (!r.ok) return { ok: false, value: undefined };
          if (r.value !== null && r.value !== undefined) joined += String(r.value);
        }
        return { ok: true, value: joined };
      }
      if ((fn === 'left' || fn === 'right') && args.length === 2) {
        const a = evalNode(args[0], depth + 1);
        const n = evalNode(args[1], depth + 1);
        if (!a.ok || !n.ok) return { ok: false, value: undefined };
        if (a.value === null || a.value === undefined) return { ok: true, value: null };
        const count = Math.max(0, Math.trunc(toStrictFiniteNumber(n.value) ?? 0));
        const text = String(a.value);
        return { ok: true, value: fn === 'left' ? text.slice(0, count) : count === 0 ? '' : text.slice(-count) };
      }
      if (fn === 'replace' && args.length === 3) {
        const a = evalNode(args[0], depth + 1);
        const o = evalNode(args[1], depth + 1);
        const r = evalNode(args[2], depth + 1);
        if (!a.ok || !o.ok || !r.ok) return { ok: false, value: undefined };
        if (a.value === null || a.value === undefined) return { ok: true, value: null };
        const oldStr = o.value === null || o.value === undefined ? '' : String(o.value);
        const newStr = r.value === null || r.value === undefined ? '' : String(r.value);
        return { ok: true, value: oldStr ? String(a.value).split(oldStr).join(newStr) : String(a.value) };
      }

      return { ok: false, value: undefined };
    }

    // 9. Source column reference
    if (EVAL_IDENT_PATH_RE.test(s) && !s.startsWith('$')) {
      const hit = lookupRowValue(sourceRow, s);
      if (!hit.found) return { ok: false, value: undefined };
      return { ok: true, value: hit.value };
    }

    return { ok: false, value: undefined };
  };

  return evalNode(root, 0);
}

export function evaluateInlineSampleRow(
  fm: FieldMappingSpec,
  sourceRow: Record<string, unknown> | undefined,
  serverTargetRow: Record<string, unknown> | undefined,
  serverColError: string | undefined,
  targetMeta: ColumnMeta | undefined,
  dictLookupMap: Map<string, Map<string, string>>,
  stripNul = true,
  computedTargetRow?: Record<string, unknown>
): InlineSampleCell {
  const isPendingTarget = !fm.targetCol?.trim();

  if (serverColError && !isPendingTarget) {
    const srcHit =
      fm.mode !== 'CONST' && fm.mode !== 'EXPR'
        ? lookupRowValue(sourceRow, fm.sourceCol)
        : { found: false, value: undefined };
    return {
      hasSource: srcHit.found,
      rawSourceValue: srcHit.value,
      source: srcHit.found ? formatSampleValue(srcHit.value, 18) : undefined,
      transformed: true,
      errorMessage: serverColError,
      origin: 'error',
    };
  }

  const mode = (fm.mode || 'DIRECT').toUpperCase();

  if (mode === 'CONST') {
    const baseConst = fm.constVal ?? '';
    const piped = applyTransformPipeline(baseConst, fm, targetMeta, stripNul);
    const out = formatSampleValue(piped.value, 26);
    return {
      hasSource: false,
      rawOutputValue: piped.value,
      output: out,
      transformed: piped.value !== baseConst,
      byteTruncated: piped.byteTruncated,
      pendingTarget: isPendingTarget || undefined,
      origin: 'instant',
    };
  }

  if (mode === 'EXPR') {
    const exprStr = (fm.expr || '').trim();
    const effectiveTargetRow = computedTargetRow ?? serverTargetRow;
    if (exprStr && /\$tgt\./i.test(exprStr) && effectiveTargetRow) {
      const derived = evalSimpleTargetDeriveExpr(exprStr, sourceRow, effectiveTargetRow, dictLookupMap);
      if (derived.ok) {
        const piped = applyTransformPipeline(derived.value, fm, targetMeta, stripNul);
        return {
          hasSource: false,
          rawOutputValue: piped.value,
          output: formatSampleValue(piped.value, 26),
          transformed: true,
          byteTruncated: piped.byteTruncated,
          pendingTarget: isPendingTarget || undefined,
          origin: 'instant',
        };
      }
    }
    if (isPendingTarget) {
      return {
        hasSource: false,
        transformed: false,
        pendingTarget: true,
        origin: 'pending',
      };
    }
    const serverHit = lookupRowValue(serverTargetRow, fm.targetCol);
    if (serverHit.found) {
      return {
        hasSource: false,
        rawOutputValue: serverHit.value,
        output: formatSampleValue(serverHit.value, 26),
        transformed: true,
        origin: 'server',
      };
    }
    return {
      hasSource: false,
      transformed: false,
      origin: 'pending',
    };
  }

  // DIRECT / TRANSFORM / DICT
  const srcHit = lookupRowValue(sourceRow, fm.sourceCol);
  if (!srcHit.found) {
    if (!isPendingTarget) {
      const serverHit = lookupRowValue(serverTargetRow, fm.targetCol);
      if (serverHit.found) {
        return {
          hasSource: false,
          rawOutputValue: serverHit.value,
          output: formatSampleValue(serverHit.value, 26),
          transformed: false,
          origin: 'server',
        };
      }
    }
    return {
      hasSource: false,
      transformed: false,
      pendingTarget: isPendingTarget || undefined,
      origin: 'pending',
    };
  }

  const rawVal = srcHit.value;
  const srcFmt = formatSampleValue(rawVal, 16);

  if (mode === 'DICT') {
    const hasDefaultVal = fm.defaultVal !== undefined && fm.defaultVal !== '';
    let mappedVal: unknown = null;
    let dictMissed = false;
    let dictMissedValue: string | undefined;
    let dictMissHint: string | undefined;
    let dictCaseWarning: string | undefined;

    const rawDictCode = (fm.dictCode || '').trim();
    let dictItems = rawDictCode ? dictLookupMap.get(rawDictCode) : undefined;
    if (!dictItems && rawDictCode) {
      const upperCode = rawDictCode.toUpperCase();
      const ciHit =
        dictLookupMap.get(`${DICT_CI_PREFIX}${upperCode}`) ??
        dictLookupMap.get(upperCode) ??
        dictLookupMap.get(`${DICT_CI_NAME_PREFIX}${upperCode}`);
      if (ciHit) {
        dictItems = ciHit;
        const canonicalCode = dictCanonicalCodeMap.get(ciHit);
        if (canonicalCode && canonicalCode !== rawDictCode) {
          dictCaseWarning = `字典编码大小写不一致（当前「${rawDictCode}」，实际为「${canonicalCode}」），后端严格区分大小写可能导致运行时未命中`;
        } else {
          dictCaseWarning = `字典「${rawDictCode}」仅通过忽略大小写或名称匹配，请改用精确的字典编码`;
        }
      }
    }

    if (dictItems && rawVal !== null && rawVal !== undefined && String(rawVal).trim() !== '') {
      const strKey = String(rawVal);
      const hit = dictItems.get(strKey) ?? dictItems.get(strKey.trim());
      if (hit !== undefined) {
        mappedVal = hit;
      } else {
        dictMissed = true;
        dictMissedValue = strKey.trim();
        if (hasDefaultVal) {
          mappedVal = fm.defaultVal;
          dictMissHint = `字典未命中「${dictMissedValue}」→ 回落默认值「${fm.defaultVal}」`;
        } else {
          // Matches backend TransformEngine.lookupDict: miss without defaultVal returns null
          mappedVal = null;
          dictMissHint = '字典未命中且无默认值 → 落库 NULL';
        }
      }
    } else if (rawVal === null || rawVal === undefined || String(rawVal).trim() === '') {
      mappedVal = hasDefaultVal ? fm.defaultVal : null;
    } else {
      // dictCode unresolved in map: backend lookupDict returns defaultVal or null
      mappedVal = hasDefaultVal ? fm.defaultVal : null;
      if (!hasDefaultVal) {
        dictMissHint = '未找到匹配字典且无默认值 → 落库 NULL';
      }
    }
    // Backend also runs transforms & truncation on DICT results (TransformEngine.java:1084-1102)
    const piped = applyTransformPipeline(mappedVal, fm, targetMeta, stripNul);
    const outFmt = formatSampleValue(piped.value, 18);
    return {
      hasSource: true,
      rawSourceValue: rawVal,
      rawOutputValue: piped.value,
      source: srcFmt,
      output: outFmt,
      transformed: srcFmt.fullText !== outFmt.fullText || srcFmt.isNull !== outFmt.isNull,
      dictMissed,
      dictMissedValue,
      dictMissHint,
      dictCaseWarning,
      byteTruncated: piped.byteTruncated,
      pendingTarget: isPendingTarget || undefined,
      origin: 'instant',
    };
  }

  // DIRECT / TRANSFORM: run full backend-parity pipeline
  const piped = applyTransformPipeline(rawVal, fm, targetMeta, stripNul);
  const outFmt = formatSampleValue(piped.value, 18);
  const changed = srcFmt.fullText !== outFmt.fullText || srcFmt.isNull !== outFmt.isNull;
  return {
    hasSource: true,
    rawSourceValue: rawVal,
    rawOutputValue: piped.value,
    source: srcFmt,
    output: outFmt,
    transformed: changed,
    byteTruncated: piped.byteTruncated,
    pendingTarget: isPendingTarget || undefined,
    origin: 'instant',
  };
}

/** Alias preserving both `evaluateInlineSampleRow` and `evalFieldInlineSample` names */
export const evalFieldInlineSample = evaluateInlineSampleRow;

export interface ComputeTargetTableInlineSamplesOptions {
  sourceRow?: Record<string, unknown>;
  serverTargetRow?: Record<string, unknown>;
  serverColErrorMap?: Map<string, string>;
  targetColMetaMap?: Map<string, ColumnMeta>;
  targetCols?: ColumnMeta[];
  dictLookupMap: Map<string, Map<string, string>>;
  stripNul?: boolean;
}

export interface TargetTableInlineSamplesResult {
  cellByOrigIdx: Map<number, InlineSampleCell>;
  targetValueMap: Record<string, unknown>;
}

/**
 * Evaluates all field mappings of a target table for one sample row in topological order
 * (respecting `$tgt.<COL>` chains such as `A -> B -> C` regardless of visual row order).
 * Returns both per-row `InlineSampleCell` results and the computed `targetValueMap`.
 */
export function computeTargetTableInlineSamples(
  fieldMappings: FieldMappingSpec[],
  opts: ComputeTargetTableInlineSamplesOptions
): TargetTableInlineSamplesResult {
  const cellByOrigIdx = new Map<number, InlineSampleCell>();
  const targetValueMap: Record<string, unknown> = {};
  if (!Array.isArray(fieldMappings) || fieldMappings.length === 0) {
    return { cellByOrigIdx, targetValueMap };
  }

  let metaMap = opts.targetColMetaMap;
  if (!metaMap && opts.targetCols && opts.targetCols.length > 0) {
    metaMap = new Map<string, ColumnMeta>();
    for (const c of opts.targetCols) {
      metaMap.set(c.name.toLowerCase(), c);
    }
  }

  const n = fieldMappings.length;
  const idxByTargetLower = new Map<string, number>();
  for (let i = 0; i < n; i++) {
    const tc = (fieldMappings[i]?.targetCol || '').trim().toLowerCase();
    if (tc && !idxByTargetLower.has(tc)) {
      idxByTargetLower.set(tc, i);
    }
  }

  // Build Kahn topological evaluation order (smallest origIdx tie-breaker)
  const inDegree = new Array<number>(n).fill(0);
  const dependents: number[][] = Array.from({ length: n }, () => []);
  let hasAnyDeps = false;

  for (let i = 0; i < n; i++) {
    const fm = fieldMappings[i];
    if (!fm || (fm.mode || '').toUpperCase() !== 'EXPR' || !fm.expr?.trim()) continue;
    const refs = extractTargetColRefs(fm.expr);
    if (refs.length === 0) continue;
    const seenDeps = new Set<number>();
    for (const refCol of refs) {
      const depIdx = idxByTargetLower.get(refCol.toLowerCase());
      if (depIdx === undefined || depIdx === i || seenDeps.has(depIdx)) continue;
      seenDeps.add(depIdx);
      dependents[depIdx].push(i);
      inDegree[i]++;
      hasAnyDeps = true;
    }
  }

  const evalOrder: number[] = [];
  if (!hasAnyDeps) {
    for (let i = 0; i < n; i++) evalOrder.push(i);
  } else {
    const ready: number[] = [];
    for (let i = 0; i < n; i++) {
      if (inDegree[i] === 0) ready.push(i);
    }
    while (ready.length > 0) {
      const u = ready.shift()!;
      evalOrder.push(u);
      for (const v of dependents[u]) {
        inDegree[v]--;
        if (inDegree[v] === 0) {
          let pos = ready.length;
          while (pos > 0 && ready[pos - 1] > v) pos--;
          ready.splice(pos, 0, v);
        }
      }
    }
    // Append any remaining cyclic rows in original order so they still produce clean fallback cells
    if (evalOrder.length < n) {
      const visited = new Set<number>(evalOrder);
      for (let i = 0; i < n; i++) {
        if (!visited.has(i)) evalOrder.push(i);
      }
    }
  }

  const stripNul = opts.stripNul ?? true;
  for (const origIdx of evalOrder) {
    const fm = fieldMappings[origIdx];
    const tcRaw = (fm.targetCol || '').trim();
    const tcLower = tcRaw.toLowerCase();
    const targetMeta = tcLower ? metaMap?.get(tcLower) : undefined;
    const serverColError = tcRaw
      ? opts.serverColErrorMap?.get(tcRaw) ?? opts.serverColErrorMap?.get(tcLower)
      : undefined;

    const cell = evaluateInlineSampleRow(
      fm,
      opts.sourceRow,
      opts.serverTargetRow,
      serverColError,
      targetMeta,
      opts.dictLookupMap,
      stripNul,
      targetValueMap
    );
    cellByOrigIdx.set(origIdx, cell);
    if (tcRaw && (cell.origin === 'instant' || cell.origin === 'server')) {
      targetValueMap[tcRaw] = cell.rawOutputValue;
    }
  }

  return { cellByOrigIdx, targetValueMap };
}
