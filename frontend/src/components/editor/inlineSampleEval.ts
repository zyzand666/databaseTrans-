import type { ColumnMeta, DictGroupVo, FieldMappingSpec } from '../../types/migrator';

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

export function evaluateInlineSampleRow(
  fm: FieldMappingSpec,
  sourceRow: Record<string, unknown> | undefined,
  serverTargetRow: Record<string, unknown> | undefined,
  serverColError: string | undefined,
  targetMeta: ColumnMeta | undefined,
  dictLookupMap: Map<string, Map<string, string>>,
  stripNul = true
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
