import type {
  ColumnMeta,
  FieldMappingSpec,
  IdMapProviderVo,
  MappingJobDsl,
} from '../../types/migrator';

export interface LookupCondition {
  col: string;
  valType: 'SOURCE_COL' | 'TARGET_COL' | 'CONST';
  val: string;
}

export type IdGenType = 'TABLE_SEQ' | 'SEQ_NEXT' | 'SNOWFLAKE' | 'UUID7_32' | 'UUID7' | 'UUID32' | 'UUID';

export type DeriveConditionOp =
  | 'EQ'
  | 'NEQ'
  | 'IN'
  | 'GT'
  | 'GTE'
  | 'LT'
  | 'LTE'
  | 'CONTAINS'
  | 'STARTS_WITH'
  | 'ENDS_WITH'
  | 'IS_BLANK'
  | 'IS_NOT_BLANK';

export type DeriveOutputKind = 'CONST' | 'NULL' | 'SELF_TGT' | 'SOURCE_COL' | 'TARGET_COL' | 'EXPR';

export interface DeriveOutputSpec {
  kind: DeriveOutputKind;
  value?: string;
  isNumeric?: boolean;
}

export interface DeriveRuleBranch {
  id: string;
  op: DeriveConditionOp;
  matchValues: string[];
  matchIsNumeric?: boolean;
  output: DeriveOutputSpec;
}

export interface TargetDeriveIntent {
  kind: 'TARGET_DERIVE';
  targetCol: string;
  deriveMode: 'RULES' | 'DICT' | 'DIRECT' | 'EXPR';
  rules?: DeriveRuleBranch[];
  elseOutput?: DeriveOutputSpec;
  dictCode?: string;
  dictDefaultVal?: string;
  dictDefaultIsNumeric?: boolean;
  expr?: string;
}

export interface DerivableTargetField {
  fieldIdx: number;
  targetCol: string;
  comment?: string;
  nativeType?: string;
  canonicalType?: string;
  length?: number;
  precision?: number;
  scale?: number;
  primaryKey?: boolean;
  sourceSummary: string;
  wouldCycle: boolean;
  cycleReason?: string;
}

export type SourceIntent =
  | { kind: 'UNMAPPED' }
  | { kind: 'DIRECT'; sourceCol: string }
  | { kind: 'CONST'; constVal: string }
  | {
      kind: 'PARENT_PK';
      domain: string;
      localCol: string;
      trimKey: boolean;
      defaultVal?: string;
      defaultValIsNumeric?: boolean;
      parentJobId?: string;
      parentJobCode?: string;
      parentJobName?: string;
      parentTargetTable?: string;
    }
  | {
      kind: 'SHARED_SPLIT_PK';
      ctxVarName?: string;
      primaryTable?: string;
      primaryTargetIdx?: number;
      primaryTargetCol?: string;
      primaryFieldIdx?: number;
      genSummary?: string;
      sourceKind?: 'ID_GEN' | 'FORMULA' | 'CTX_VAR';
      isPkShare?: boolean;
      routeGuarded?: boolean;
    }
  | {
      kind: 'TARGET_LOOKUP';
      table: string;
      schema?: string;
      conditions: LookupCondition[];
      orderByCol?: string;
      orderDir?: 'ASC' | 'DESC';
      returnCol: string;
      defaultVal?: string;
      defaultValIsNumeric?: boolean;
      backedByCtxVar?: string;
      sharedPeerCount?: number;
    }
  | {
      kind: 'TARGET_LOOKUP_SQL';
      sql: string;
      args: string[];
      returnCol?: string;
      defaultVal?: string;
      defaultValIsNumeric?: boolean;
      tableHint?: string;
      backedByCtxVar?: string;
      sharedPeerCount?: number;
      isRowMode: boolean;
    }
  | {
      kind: 'SOURCE_LOOKUP';
      table: string;
      schema?: string;
      conditions: LookupCondition[];
      orderByCol?: string;
      orderDir?: 'ASC' | 'DESC';
      returnCol: string;
      defaultVal?: string;
      defaultValIsNumeric?: boolean;
      backedByCtxVar?: string;
      sharedPeerCount?: number;
    }
  | {
      kind: 'SOURCE_LOOKUP_SQL';
      sql: string;
      args: string[];
      returnCol?: string;
      defaultVal?: string;
      defaultValIsNumeric?: boolean;
      tableHint?: string;
      backedByCtxVar?: string;
      sharedPeerCount?: number;
      isRowMode: boolean;
    }
  | {
      kind: 'ID_GEN';
      genType: IdGenType;
      seqCode?: string;
      padWidth?: number;
      seqTargetTable?: string;
      exposeForChildren: boolean;
      oldKeyCol?: string;
      trimOldKey?: boolean;
      domain?: string;
      backedByCtxVar?: string;
      routeGuarded?: boolean;
    }
  | TargetDeriveIntent
  | {
      kind: 'RAW_EXPR';
      expr: string;
      backedByCtxVar?: string;
      sharedPeerCount?: number;
      routeGuarded?: boolean;
    };

export interface ClassifiedContextVar {
  index: number;
  name: string;
  expr: string;
  category:
    | 'MANAGED_GEN'
    | 'MANAGED_SHARED_FIELD'
    | 'MANAGED_TARGET_LOOKUP'
    | 'MANAGED_SOURCE_LOOKUP'
    | 'CUSTOM';
  summary: string;
  consumers: string[];
}

export interface ShareableSplitField {
  targetIdx: number;
  fieldIdx: number;
  table: string;
  targetCol: string;
  targetColComment?: string;
  isTargetPk: boolean;
  category: 'ID_GEN' | 'FORMULA' | 'CTX_VAR';
  summary: string;
  rawExpr: string;
  ctxVarName?: string;
  hasRouteCondition: boolean;
  routeCondition?: string;
  /** True only when sharing this field will actually apply a route guard (strictly aligned with applyFieldIntent) */
  willRouteGuard?: boolean;
  priority: number;
}

export interface CtxFieldRef {
  targetIdx: number;
  fieldIdx: number;
  table: string;
  targetCol: string;
}

export interface DslCtxIndex {
  dsl: MappingJobDsl | null | undefined;
  parsedCtxMap: Map<string, ParsedCtxDef>;
  refsByVarLower: Map<string, CtxFieldRef[]>;
  ownerByVarLower: Map<string, CtxFieldRef | undefined>;
}

export interface ShareableSplitDiscovery {
  candidates: ShareableSplitField[];
  excludedExplodeTables: Array<{ targetIdx: number; table: string }>;
}

export interface ReusableLookupCandidate {
  kind: 'TARGET_LOOKUP' | 'SOURCE_LOOKUP';
  table: string;
  schema?: string;
  conditions: LookupCondition[];
  orderByCol?: string;
  orderDir?: 'ASC' | 'DESC';
  ctxVarName?: string;
  sampleFieldLabel: string;
}

export interface ApplyFieldIntentOptions {
  targetSchema?: string;
  sourceSchema?: string;
  isTargetPkCol?: boolean;
  sharedEditScope?: 'SELF_ONLY' | 'ALL_SHARED';
  addDependsOnJobCode?: string;
  currentJobCode?: string;
  defaultSourcePkCol?: string;
}

export interface ApplyFieldIntentOutcome {
  addedDependsOn?: string;
  autoSyncedPkStrategy?: boolean;
  mergedIntoCtxVar?: string;
  splitFromSharedCtx?: boolean;
  routeGuarded?: boolean;
  sharedFormulaUpdatedAll?: boolean;
}

export interface DetachFieldModeOutcome {
  detachedFromRichIntent: boolean;
  gcClearedCtxVar?: string;
  disabledIdMappingOutput?: boolean;
}

/**
 * Returns true when a decoded SourceIntent renders as a rich visual pill
 * (查新库 / 查老库 / 关联主表 / 共用主键 / 生成ID / 联动本表 / 共享公式) rather than a plain field/const/raw formula.
 */
export function isRichSourceIntent(intent: SourceIntent): boolean {
  return (
    intent.kind === 'PARENT_PK' ||
    intent.kind === 'SHARED_SPLIT_PK' ||
    intent.kind === 'TARGET_LOOKUP' ||
    intent.kind === 'TARGET_LOOKUP_SQL' ||
    intent.kind === 'SOURCE_LOOKUP' ||
    intent.kind === 'SOURCE_LOOKUP_SQL' ||
    intent.kind === 'ID_GEN' ||
    intent.kind === 'TARGET_DERIVE' ||
    (intent.kind === 'RAW_EXPR' && Boolean(intent.backedByCtxVar))
  );
}

// =========================================================================
// Low-level expression & SQL parsing helpers
// =========================================================================

function isQuotedString(raw: string): boolean {
  const s = raw.trim();
  if (s.length < 2) return false;
  const q = s[0];
  if ((q !== "'" && q !== '"') || s[s.length - 1] !== q) return false;
  let escaped = false;
  for (let i = 1; i < s.length - 1; i++) {
    const ch = s[i];
    if (escaped) {
      escaped = false;
      continue;
    }
    if (ch === '\\') {
      escaped = true;
      continue;
    }
    if (ch === q) return false;
  }
  return !escaped;
}

const IDENT_SIMPLE_RE = /^[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*$/;
const IDENT_PATH_RE = /^[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_.\u4e00-\u9fa5]*$/;

function unquoteString(raw: string): string {
  const s = raw.trim();
  if (!isQuotedString(s)) return s;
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

function escapeAviatorString(val: string, quote: "'" | '"'): string {
  let out = '';
  for (let i = 0; i < val.length; i++) {
    const ch = val[i];
    if (ch === '\\') out += '\\\\';
    else if (ch === quote) out += `\\${quote}`;
    else if (ch === '\n') out += '\\n';
    else if (ch === '\r') out += '\\r';
    else if (ch === '\t') out += '\\t';
    else if (ch === '#' && val[i + 1] === '{') {
      out += '\\#{';
      i++;
    } else {
      out += ch;
    }
  }
  return out;
}

function quoteSingle(val: string): string {
  return `'${escapeAviatorString(val, "'")}'`;
}

function quoteDouble(val: string): string {
  return `"${escapeAviatorString(val, '"')}"`;
}

function splitTopLevelArgs(argText: string): string[] {
  const out: string[] = [];
  let cur = '';
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let escaped = false;

  for (let i = 0; i < argText.length; i++) {
    const ch = argText[i];
    if (quote) {
      cur += ch;
      if (escaped) {
        escaped = false;
      } else if (ch === '\\') {
        escaped = true;
      } else if (ch === quote) {
        quote = null;
      }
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
      out.push(cur.trim());
      cur = '';
      continue;
    }
    cur += ch;
  }
  if (cur.trim().length > 0 || out.length > 0) {
    out.push(cur.trim());
  }
  return out;
}

function parseTopLevelCall(raw: string): { fn: string; args: string[] } | null {
  const s = raw.trim();
  const m = /^([A-Za-z_][A-Za-z0-9_.]*)\s*\(/.exec(s);
  if (!m || !s.endsWith(')')) return null;
  const openIdx = s.indexOf('(');
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let escaped = false;
  for (let i = openIdx; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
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
      if (depth === 0 && i !== s.length - 1) {
        return null; // trailing tokens after closing paren
      }
    }
  }
  if (depth !== 0) return null;
  const inner = s.slice(openIdx + 1, -1).trim();
  return {
    fn: m[1],
    args: inner ? splitTopLevelArgs(inner) : [],
  };
}

function isRegexStartPosition(s: string, slashIdx: number): boolean {
  let j = slashIdx - 1;
  while (j >= 0 && /\s/.test(s[j])) j--;
  if (j < 0) return true;
  const prev = s[j];
  return prev === '~' || prev === '(' || prev === ',' || prev === '?' || prev === ':' || prev === '=' || prev === '!' || prev === '&' || prev === '|' || prev === '{' || prev === ';';
}

function skipRegexLiteral(s: string, startSlashIdx: number): number {
  let escaped = false;
  let inCharClass = false;
  for (let i = startSlashIdx + 1; i < s.length; i++) {
    const ch = s[i];
    if (escaped) {
      escaped = false;
      continue;
    }
    if (ch === '\\') {
      escaped = true;
      continue;
    }
    if (ch === '[') {
      inCharClass = true;
      continue;
    }
    if (ch === ']' && inCharClass) {
      inCharClass = false;
      continue;
    }
    if (ch === '/' && !inCharClass) {
      return i;
    }
    if (ch === '\n' || ch === '\r') {
      return -1;
    }
  }
  return -1;
}

/** Split top-level ternary `cond ? trueExpr : falseExpr` (respecting strings, brackets & Aviator regex literals) */
function splitTopLevelTernary(raw: string): { cond: string; whenTrue: string; whenFalse: string } | null {
  const s = raw.trim();
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let escaped = false;
  let qIdx = -1;
  let ternaryDepth = 0;
  let colonIdx = -1;

  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      continue;
    }
    if (ch === '/' && isRegexStartPosition(s, i)) {
      const endSlash = skipRegexLiteral(s, i);
      if (endSlash > i) {
        i = endSlash;
        continue;
      }
    }
    if (ch === '(' || ch === '[' || ch === '{') {
      depth++;
      continue;
    }
    if (ch === ')' || ch === ']' || ch === '}') {
      depth = Math.max(0, depth - 1);
      continue;
    }
    if (depth === 0) {
      if (ch === '?') {
        if (qIdx === -1) qIdx = i;
        else ternaryDepth++;
      } else if (ch === ':' && qIdx !== -1) {
        if (ternaryDepth === 0) {
          colonIdx = i;
          break;
        }
        ternaryDepth--;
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

function unwrapNilGuard(raw: string): { expr: string; guardedCols?: Set<string> } {
  const trimmed = raw.trim();
  const tern = splitTopLevelTernary(trimmed);
  if (!tern) return { expr: trimmed };
  if (tern.whenFalse.trim() !== 'nil') return { expr: trimmed };

  const parts = tern.cond.split('&&');
  if (parts.length === 0) return { expr: trimmed };
  const guardedCols = new Set<string>();
  for (const part of parts) {
    const clause = part.trim();
    const mLeft = /^(\$?[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_.\u4e00-\u9fa5]*)\s*!=\s*nil$/.exec(clause);
    if (mLeft) {
      guardedCols.add(mLeft[1].toLowerCase());
      continue;
    }
    const mRight = /^nil\s*!=\s*(\$?[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_.\u4e00-\u9fa5]*)$/.exec(clause);
    if (mRight) {
      guardedCols.add(mRight[1].toLowerCase());
      continue;
    }
    return { expr: trimmed };
  }
  if (guardedCols.size === 0) return { expr: trimmed };
  return { expr: tern.whenTrue.trim(), guardedCols };
}

function parseGeneratorCall(raw: string): {
  genType: IdGenType;
  seqCode?: string;
  padWidth?: number;
  seqTargetTable?: string;
} | null {
  const call = parseTopLevelCall(raw);
  if (!call) return null;
  const fn = call.fn;
  if (fn === 'tableSeq' && call.args.length >= 1 && call.args.length <= 2 && isQuotedString(call.args[0])) {
    const pad = call.args[1] && /^\d+$/.test(call.args[1]) ? Number(call.args[1]) : undefined;
    return { genType: 'TABLE_SEQ', seqCode: unquoteString(call.args[0]), padWidth: pad };
  }
  if (fn === 'seqNext' && call.args.length === 1 && isQuotedString(call.args[0])) {
    return { genType: 'SEQ_NEXT', seqTargetTable: unquoteString(call.args[0]) };
  }
  if (fn === 'snowflake' && call.args.length === 0) {
    return { genType: 'SNOWFLAKE' };
  }
  if (fn === 'uuid7_32' && call.args.length === 0) {
    return { genType: 'UUID7_32' };
  }
  if (fn === 'uuid7' && call.args.length === 0) {
    return { genType: 'UUID7' };
  }
  if (fn === 'uuid32' && call.args.length === 0) {
    return { genType: 'UUID32' };
  }
  if (fn === 'uuid' && call.args.length === 0) {
    return { genType: 'UUID' };
  }
  return null;
}

interface ParsedSimpleSql {
  selectCols: string[];
  schema?: string;
  table: string;
  conditions: LookupCondition[];
  orderByCol?: string;
  orderDir?: 'ASC' | 'DESC';
}

function hasSqlCommentOutsideStrings(sql: string): boolean {
  let inSingle = false;
  for (let i = 0; i < sql.length; i++) {
    const ch = sql[i];
    if (inSingle) {
      if (ch === "'") {
        if (sql[i + 1] === "'") i++;
        else inSingle = false;
      }
      continue;
    }
    if (ch === "'") {
      inSingle = true;
      continue;
    }
    if (ch === '-' && sql[i + 1] === '-') return true;
    if (ch === '/' && sql[i + 1] === '*') return true;
  }
  return false;
}

function extractTableHintFromSql(sql: string): string | undefined {
  const m = /\bFROM\s+([`"\[\]A-Za-z0-9_.$\u4e00-\u9fa5]+)/i.exec(sql);
  if (!m) return undefined;
  const cleaned = m[1].replace(/[`"\[\]]/g, '');
  const parts = cleaned.split('.');
  return parts[parts.length - 1] || cleaned;
}

function parseSimpleLookupSql(sql: string, boundArgs: string[]): ParsedSimpleSql | null {
  if (hasSqlCommentOutsideStrings(sql)) return null;
  const clean = sql.replace(/\s+/g, ' ').trim().replace(/;+\s*$/, '');
  // Reject complex SQL constructs so they fall back cleanly to *_LOOKUP_SQL mode
  if (/\b(JOIN|UNION|GROUP\s+BY|HAVING|OR|LIKE|ILIKE|BETWEEN|EXISTS|DISTINCT|CASE|LIMIT|FETCH|OFFSET)\b/i.test(clean)) {
    return null;
  }
  const m = /^SELECT\s+(.+?)\s+FROM\s+([`"\[\]A-Za-z0-9_.$\u4e00-\u9fa5]+)(?:\s+WHERE\s+(.+?))?(?:\s+ORDER\s+BY\s+([`"\[\]A-Za-z0-9_.\u4e00-\u9fa5]+)(?:\s+(ASC|DESC))?)?$/i.exec(clean);
  if (!m) return null;

  const selectPart = m[1].trim();
  // Reject expressions / aliases / functions inside SELECT list (only allow * or simple column names)
  const selectCols = selectPart === '*'
    ? ['*']
    : selectPart.split(',').map((c) => c.trim().replace(/[`"\[\]]/g, ''));
  if (selectCols.some((c) => c !== '*' && !IDENT_SIMPLE_RE.test(c))) {
    return null;
  }

  const rawFrom = m[2].replace(/[`"\[\]]/g, '');
  const fromParts = rawFrom.split('.');
  const schema = fromParts.length >= 2 ? fromParts[0] : undefined;
  const table = fromParts[fromParts.length - 1];

  const wherePart = m[3]?.trim();
  const conditions: LookupCondition[] = [];
  let argIdx = 0;

  if (wherePart) {
    if (/[()]/.test(wherePart)) return null; // avoid subqueries or function calls in WHERE
    const clauses = wherePart.split(/\s+AND\s+/i);
    for (const clause of clauses) {
      const cm = /^([`"\[\]A-Za-z0-9_\u4e00-\u9fa5]+)\s*=\s*(.+)$/.exec(clause.trim());
      if (!cm) return null;
      const col = cm[1].replace(/[`"\[\]]/g, '');
      const rhs = cm[2].trim();
      if (rhs === '?') {
        if (argIdx >= boundArgs.length) return null;
        const arg = boundArgs[argIdx++].trim();
        const tgtArgMatch = /^\$tgt\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)$/i.exec(arg);
        if (tgtArgMatch) {
          conditions.push({ col, valType: 'TARGET_COL', val: tgtArgMatch[1] });
        } else if (isQuotedString(arg)) {
          conditions.push({ col, valType: 'CONST', val: unquoteString(arg) });
        } else if (IDENT_PATH_RE.test(arg)) {
          conditions.push({ col, valType: 'SOURCE_COL', val: arg });
        } else {
          return null;
        }
      } else if (isQuotedString(rhs)) {
        conditions.push({ col, valType: 'CONST', val: unquoteString(rhs) });
      } else if (/^-?\d+(?:\.\d+)?$/.test(rhs)) {
        conditions.push({ col, valType: 'CONST', val: rhs });
      } else {
        return null;
      }
    }
  }
  if (argIdx !== boundArgs.length) return null;

  const orderByCol = m[4] ? m[4].replace(/[`"\[\]]/g, '').split('.').pop() : undefined;
  const orderDir = m[5] ? (m[5].toUpperCase() as 'ASC' | 'DESC') : (orderByCol ? 'ASC' : undefined);

  return { selectCols, schema, table, conditions, orderByCol, orderDir };
}

interface ParsedLookupCall {
  dbSide: 'TARGET' | 'SOURCE';
  isRowMode: boolean;
  sql: string;
  args: string[];
  simple: ParsedSimpleSql | null;
  tableHint?: string;
}

function parseLookupCall(raw: string): ParsedLookupCall | null {
  const { expr: unwrapped, guardedCols } = unwrapNilGuard(raw);
  const call = parseTopLevelCall(unwrapped);
  if (!call || call.args.length < 1 || !isQuotedString(call.args[0])) return null;
  const fn = call.fn;
  let dbSide: 'TARGET' | 'SOURCE';
  let isRowMode: boolean;
  if (fn === 'targetRow') {
    dbSide = 'TARGET';
    isRowMode = true;
  } else if (fn === 'targetSql') {
    dbSide = 'TARGET';
    isRowMode = false;
  } else if (fn === 'sourceRow') {
    dbSide = 'SOURCE';
    isRowMode = true;
  } else if (fn === 'sourceSql') {
    dbSide = 'SOURCE';
    isRowMode = false;
  } else {
    return null;
  }
  const sql = unquoteString(call.args[0]);
  const args = call.args.slice(1);
  const simple = parseSimpleLookupSql(sql, args);

  // If a nil-guard ternary was unwrapped, verify the guarded variable set matches the lookup's SOURCE_COL / TARGET_COL params EXACTLY
  if (guardedCols) {
    if (!simple) return null;
    const boundVarCols = new Set(
      simple.conditions
        .filter((c) => c.valType === 'SOURCE_COL' || c.valType === 'TARGET_COL')
        .map((c) => (c.valType === 'TARGET_COL' ? `$tgt.${c.val.trim()}` : c.val.trim()).toLowerCase())
    );
    if (
      boundVarCols.size === 0 ||
      boundVarCols.size !== guardedCols.size ||
      !Array.from(guardedCols).every((col) => boundVarCols.has(col))
    ) {
      return null;
    }
  }

  return {
    dbSide,
    isRowMode,
    sql,
    args,
    simple,
    tableHint: simple?.table || extractTableHintFromSql(sql),
  };
}

function stripOuterParens(raw: string): string {
  let s = raw.trim();
  while (s.length >= 2 && s[0] === '(' && s[s.length - 1] === ')') {
    let depth = 0;
    let quote: "'" | '"' | null = null;
    let escaped = false;
    let wrapsWhole = true;
    for (let i = 0; i < s.length; i++) {
      const ch = s[i];
      if (quote) {
        if (escaped) escaped = false;
        else if (ch === '\\') escaped = true;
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
          wrapsWhole = false;
          break;
        }
      }
    }
    if (wrapsWhole && depth === 0) {
      s = s.slice(1, -1).trim();
    } else {
      break;
    }
  }
  return s;
}

function hasActiveRouteCondition(rc?: string): boolean {
  const s = (rc || '').trim();
  return Boolean(s && s.toLowerCase() !== 'true');
}

/**
 * Checks whether all single/double quotes and (), [], {} brackets in an expression are properly closed & paired.
 */
export function isExpressionBalanced(expr: string): boolean {
  if (!expr) return true;
  const stack: string[] = [];
  let quote: "'" | '"' | null = null;
  let escaped = false;
  for (let i = 0; i < expr.length; i++) {
    const ch = expr[i];
    if (quote) {
      if (escaped) {
        escaped = false;
      } else if (ch === '\\') {
        escaped = true;
      } else if (ch === quote) {
        quote = null;
      }
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      continue;
    }
    if (ch === '(' || ch === '[' || ch === '{') {
      stack.push(ch);
    } else if (ch === ')' || ch === ']' || ch === '}') {
      const open = stack.pop();
      if (
        (ch === ')' && open !== '(') ||
        (ch === ']' && open !== '[') ||
        (ch === '}' && open !== '{')
      ) {
        return false;
      }
    }
  }
  return quote === null && stack.length === 0;
}

/**
 * Strips single- and double-quoted string literals (preserving backslash escapes) so regex checks
 * do not false-positive on text inside string constants (e.g. `'demo tableSeq('`).
 */
function stripStringLiterals(expr: string): string {
  if (!expr) return '';
  let out = '';
  let quote: "'" | '"' | null = null;
  let escaped = false;
  for (let i = 0; i < expr.length; i++) {
    const ch = expr[i];
    if (quote) {
      if (escaped) {
        escaped = false;
      } else if (ch === '\\') {
        escaped = true;
      } else if (ch === quote) {
        quote = null;
        out += ' ';
      }
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      out += ' ';
      continue;
    }
    out += ch;
  }
  return out;
}

function isSeqConsumingExpr(expr: string): boolean {
  if (!expr) return false;
  return /\b(tableSeq|seqNext)\s*\(/i.test(stripStringLiterals(expr));
}

/**
 * Detects Aviator multi-statement / block formulas (top-level `;` or `let`/`if`/`for`/`while`/`return`)
 * which cannot be placed inside a ternary `(cond) ? (...) : nil` expression.
 */
function isMultiStatementExpr(expr: string): boolean {
  const s = (expr || '').trim();
  if (!s) return false;
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let escaped = false;
  let topLevel = '';

  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      if (depth === 0) topLevel += ' ';
      continue;
    }
    if (ch === '(' || ch === '[' || ch === '{') {
      if (depth === 0) topLevel += ' ';
      depth++;
      continue;
    }
    if (ch === ')' || ch === ']' || ch === '}') {
      depth = Math.max(0, depth - 1);
      if (depth === 0) topLevel += ' ';
      continue;
    }
    if (depth === 0) {
      if (ch === ';') return true;
      topLevel += ch;
    }
  }
  return /(?:^|[^.\w$])(?:let|if|for|while|return)\b/.test(topLevel);
}

export function wrapRouteGuard(routeCondition: string, innerExpr: string): string {
  const condRaw = stripOuterParens(routeCondition.trim());
  const condCall = parseTopLevelCall(condRaw);
  const truthyCond =
    condCall && condCall.fn === 'isTruthy' && condCall.args.length === 1
      ? condRaw
      : `isTruthy(${condRaw})`;
  const trimmedInner = innerExpr.trim();
  if (isMultiStatementExpr(trimmedInner)) {
    return `if (${truthyCond}) { ${trimmedInner} } else { nil }`;
  }
  const inner = stripOuterParens(trimmedInner);
  return `${truthyCond} ? (${inner}) : nil`;
}

export interface UnwrappedRouteGuard {
  cond: string;
  expr: string;
  /** True when condition uses system `isTruthy(...)` wrapper */
  isSystemGuard: boolean;
}

function unwrapTruthyWrapper(condRaw: string): { cond: string; isSystemGuard: boolean } {
  const cleaned = stripOuterParens(condRaw.trim());
  const call = parseTopLevelCall(cleaned);
  if (call && call.fn === 'isTruthy' && call.args.length === 1) {
    return { cond: stripOuterParens(call.args[0].trim()), isSystemGuard: true };
  }
  return { cond: cleaned, isSystemGuard: false };
}

function findMatchingCloser(s: string, openIdx: number, openChar: string, closeChar: string): number {
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let escaped = false;
  for (let i = openIdx; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      continue;
    }
    if (ch === openChar) {
      depth++;
    } else if (ch === closeChar) {
      depth--;
      if (depth === 0) return i;
    }
  }
  return -1;
}

export function unwrapRouteGuard(raw: string): UnwrappedRouteGuard | null {
  const s = (raw || '').trim();
  if (!s || !isExpressionBalanced(s)) return null;

  // 1. Block form: if (isTruthy(cond)) { inner } else { nil }  or  if (cond) { inner } else { nil }
  const ifMatch = /^if\s*\(/.exec(s);
  if (ifMatch) {
    const openParenIdx = s.indexOf('(');
    const closeParenIdx = findMatchingCloser(s, openParenIdx, '(', ')');
    if (closeParenIdx > openParenIdx) {
      let pos = closeParenIdx + 1;
      while (pos < s.length && /\s/.test(s[pos])) pos++;
      if (s[pos] === '{') {
        const closeBraceIdx = findMatchingCloser(s, pos, '{', '}');
        if (closeBraceIdx > pos) {
          const tail = s.slice(closeBraceIdx + 1);
          if (/^\s*else\s*(?:\{\s*nil\s*\}|nil)\s*$/.test(tail)) {
            const condRaw = s.slice(openParenIdx + 1, closeParenIdx);
            const inner = s.slice(pos + 1, closeBraceIdx).trim();
            const { cond, isSystemGuard } = unwrapTruthyWrapper(condRaw);
            if (cond && inner) {
              return { cond, expr: inner, isSystemGuard };
            }
          }
        }
      }
    }
  }

  // 2. Ternary form: isTruthy(cond) ? (inner) : nil  or  (cond) ? (inner) : nil
  const tern = splitTopLevelTernary(s);
  if (!tern || tern.whenFalse.trim() !== 'nil') return null;
  const { cond, isSystemGuard } = unwrapTruthyWrapper(tern.cond);
  const expr = stripOuterParens(tern.whenTrue);
  if (!cond || !expr) return null;
  return { cond, expr, isSystemGuard };
}

function normalizeConditionForCompare(cond?: string): string {
  if (!cond) return '';
  return stripOuterParens(cond.trim()).replace(/\s+/g, '');
}

function conditionsMatch(a?: string, b?: string): boolean {
  const na = normalizeConditionForCompare(a);
  const nb = normalizeConditionForCompare(b);
  return Boolean(na && nb && na === nb);
}

/**
 * Computes the effective route guard condition across all targets consuming a $ctx variable.
 * - If ANY consuming target has no active routeCondition, returns undefined (never guard, prevents NULL writes).
 * - If all consuming targets have identical conditions, returns that single condition.
 * - If consuming targets have distinct conditions, returns deduplicated union `(c1) || (c2)`.
 */
function computeEffectiveGuardCondition(
  dsl: MappingJobDsl | null | undefined,
  consumerTargetIndices: number[],
  overrideTargetIdx?: number,
  overrideRouteCondition?: string
): { cond?: string; hasUnbalanced: boolean } {
  const uniqueTargetIndices = Array.from(new Set(consumerTargetIndices)).filter(
    (idx) => idx >= 0 && idx < (dsl?.targets?.length || 0)
  );
  if (uniqueTargetIndices.length === 0) return { cond: undefined, hasUnbalanced: false };

  const uniqueConds: string[] = [];
  const seenNorm = new Set<string>();
  for (const tIdx of uniqueTargetIndices) {
    const rawRc =
      tIdx === overrideTargetIdx
        ? overrideRouteCondition
        : dsl?.targets?.[tIdx]?.routeCondition;
    if (!hasActiveRouteCondition(rawRc)) {
      return { cond: undefined, hasUnbalanced: false };
    }
    if (!isExpressionBalanced(rawRc!)) {
      return { cond: undefined, hasUnbalanced: true };
    }
    const clean = stripOuterParens(rawRc!.trim());
    const norm = clean.replace(/\s+/g, '');
    if (!seenNorm.has(norm)) {
      seenNorm.add(norm);
      uniqueConds.push(clean);
    }
  }
  if (uniqueConds.length === 0) return { cond: undefined, hasUnbalanced: false };
  if (uniqueConds.length === 1) return { cond: uniqueConds[0], hasUnbalanced: false };
  return {
    cond: uniqueConds.map((c) => `(${c})`).join(' || '),
    hasUnbalanced: false,
  };
}

const CTX_VAR_REF_GLOBAL_RE = /\$ctx\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)/gi;
const TGT_COL_REF_GLOBAL_RE = /\$tgt\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)/gi;
const DIRECT_TGT_COL_RE = /^\$tgt\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)$/i;
const NUMERIC_LITERAL_RE = /^-?\d+(?:\.\d+)?$/;

/**
 * Extracts all `$tgt.<COL>` target column names referenced in an expression (ignoring string literals).
 * Preserves first-seen order and deduplicates case-insensitively.
 */
export function extractTargetColRefs(expr?: string): string[] {
  if (!expr || !/\$tgt\./i.test(expr)) return [];
  const stripped = stripStringLiterals(expr);
  const out: string[] = [];
  const seen = new Set<string>();
  TGT_COL_REF_GLOBAL_RE.lastIndex = 0;
  let m: RegExpExecArray | null;
  while ((m = TGT_COL_REF_GLOBAL_RE.exec(stripped)) !== null) {
    const idx = m.index;
    if (idx > 0 && /[A-Za-z0-9_$]/.test(stripped[idx - 1])) {
      continue;
    }
    const col = m[1];
    const low = col.toLowerCase();
    if (!seen.has(low)) {
      seen.add(low);
      out.push(col);
    }
  }
  return out;
}

function formatDeriveMatchLiteral(val: string, isNumeric?: boolean): string {
  const trimmed = (val ?? '').trim();
  if (isNumeric && NUMERIC_LITERAL_RE.test(trimmed)) {
    return trimmed;
  }
  return quoteSingle(val ?? '');
}

function formatDeriveOutputExpr(spec: DeriveOutputSpec | undefined, selfTgtCol: string): string {
  if (!spec || spec.kind === 'NULL') return 'nil';
  if (spec.kind === 'SELF_TGT') return `$tgt.${selfTgtCol}`;
  if (spec.kind === 'SOURCE_COL') {
    const col = (spec.value || '').trim();
    return col || 'nil';
  }
  if (spec.kind === 'TARGET_COL') {
    const col = (spec.value || '').trim();
    return col ? `$tgt.${col}` : 'nil';
  }
  if (spec.kind === 'EXPR') {
    const raw = (spec.value || '').trim();
    return raw ? `(${raw})` : 'nil';
  }
  const v = spec.value ?? '';
  if (spec.isNumeric && NUMERIC_LITERAL_RE.test(v.trim())) {
    return v.trim();
  }
  return quoteSingle(v);
}

function buildDeriveRuleCondExpr(colRef: string, rule: DeriveRuleBranch): string {
  const op = rule.op;
  const firstVal = rule.matchValues?.[0] ?? '';
  const firstTrimmed = firstVal.trim();

  if (op === 'IS_BLANK') return `isBlank(${colRef})`;
  if (op === 'IS_NOT_BLANK') return `isNotBlank(${colRef})`;

  if (op === 'IN') {
    const vals = (rule.matchValues || []).filter((v) => v !== undefined && v !== null && v !== '');
    if (vals.length === 0) return 'false';
    const litArgs = vals.map((v) => formatDeriveMatchLiteral(v, rule.matchIsNumeric)).join(', ');
    return `inList(${colRef}, ${litArgs})`;
  }

  if (op === 'EQ') {
    if (rule.matchIsNumeric && NUMERIC_LITERAL_RE.test(firstTrimmed)) {
      return `(toDecimal(${colRef}) != nil && toDecimal(${colRef}) == ${firstTrimmed})`;
    }
    return `(${colRef} != nil && str(${colRef}) == ${quoteSingle(firstVal)})`;
  }

  if (op === 'NEQ') {
    if (rule.matchIsNumeric && NUMERIC_LITERAL_RE.test(firstTrimmed)) {
      return `(toDecimal(${colRef}) == nil || toDecimal(${colRef}) != ${firstTrimmed})`;
    }
    return `(${colRef} == nil || str(${colRef}) != ${quoteSingle(firstVal)})`;
  }

  if (op === 'GT' || op === 'GTE' || op === 'LT' || op === 'LTE') {
    const sym = op === 'GT' ? '>' : op === 'GTE' ? '>=' : op === 'LT' ? '<' : '<=';
    const numLit = NUMERIC_LITERAL_RE.test(firstTrimmed) ? firstTrimmed : '0';
    return `(toDecimal(${colRef}) != nil && toDecimal(${colRef}) ${sym} ${numLit})`;
  }

  if (op === 'CONTAINS') {
    return `(${colRef} != nil && string.contains(str(${colRef}), ${quoteSingle(firstVal)}))`;
  }
  if (op === 'STARTS_WITH') {
    return `(${colRef} != nil && string.startsWith(str(${colRef}), ${quoteSingle(firstVal)}))`;
  }
  if (op === 'ENDS_WITH') {
    return `(${colRef} != nil && string.endsWith(str(${colRef}), ${quoteSingle(firstVal)}))`;
  }

  return `(${colRef} != nil && str(${colRef}) == ${quoteSingle(firstVal)})`;
}

/**
 * Generates the canonical Aviator expression for a `TargetDeriveIntent`.
 * - `DIRECT` -> `$tgt.<A>`
 * - `DICT`   -> `dict('<dictCode>', $tgt.<A>[, <fallback>])`
 * - `RULES`  -> `decode($tgt.<A>, k1, v1, ...[, elseOut])` when all rules are single-value non-empty EQ;
 *               otherwise clean nested ternary chain with zero-Aviator fast-path compatible predicates.
 * - `EXPR`   -> `intent.expr?.trim() || '$tgt.' + intent.targetCol`
 */
export function buildTargetDeriveExpr(intent: TargetDeriveIntent): string {
  const targetCol = (intent.targetCol || '').trim();
  const colRef = targetCol ? `$tgt.${targetCol}` : '$tgt.COL';

  if (intent.deriveMode === 'DIRECT') {
    return colRef;
  }

  if (intent.deriveMode === 'DICT') {
    const code = (intent.dictCode || '').trim();
    const hasDef = intent.dictDefaultVal !== undefined && intent.dictDefaultVal !== '';
    const fb = hasDef ? formatFallbackLiteral(intent.dictDefaultVal, intent.dictDefaultIsNumeric) : undefined;
    return fb !== undefined
      ? `dict(${quoteSingle(code)}, ${colRef}, ${fb})`
      : `dict(${quoteSingle(code)}, ${colRef})`;
  }

  if (intent.deriveMode === 'EXPR') {
    return intent.expr?.trim() || colRef;
  }

  // deriveMode === 'RULES'
  const rules = intent.rules || [];
  if (rules.length === 0) {
    if (intent.elseOutput && intent.elseOutput.kind !== 'NULL') {
      return formatDeriveOutputExpr(intent.elseOutput, targetCol);
    }
    return colRef;
  }

  const canUseDecode = rules.every(
    (r) =>
      r.op === 'EQ' &&
      Array.isArray(r.matchValues) &&
      r.matchValues.length === 1 &&
      (r.matchValues[0] || '').trim() !== ''
  );

  if (canUseDecode) {
    const args: string[] = [colRef];
    for (const r of rules) {
      args.push(formatDeriveMatchLiteral(r.matchValues[0], r.matchIsNumeric));
      args.push(formatDeriveOutputExpr(r.output, targetCol));
    }
    if (intent.elseOutput && intent.elseOutput.kind !== 'NULL') {
      args.push(formatDeriveOutputExpr(intent.elseOutput, targetCol));
    }
    return `decode(${args.join(', ')})`;
  }

  let acc = formatDeriveOutputExpr(intent.elseOutput, targetCol);
  for (let i = rules.length - 1; i >= 0; i--) {
    const condExpr = buildDeriveRuleCondExpr(colRef, rules[i]);
    const outExpr = formatDeriveOutputExpr(rules[i].output, targetCol);
    acc = i === rules.length - 1 ? `${condExpr} ? ${outExpr} : ${acc}` : `${condExpr} ? ${outExpr} : (${acc})`;
  }
  return acc;
}

function splitTopLevelBinaryOp(raw: string, op: '&&' | '||'): string[] {
  const s = raw.trim();
  const out: string[] = [];
  let cur = '';
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let escaped = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      cur += ch;
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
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
      out.push(cur.trim());
      cur = '';
      i++;
      continue;
    }
    cur += ch;
  }
  if (cur.trim() || out.length > 0) {
    out.push(cur.trim());
  }
  return out;
}

function splitTopLevelCompare(
  raw: string
): { lhs: string; op: '==' | '!=' | '>=' | '<=' | '>' | '<'; rhs: string } | null {
  const s = raw.trim();
  let depth = 0;
  let quote: "'" | '"' | null = null;
  let escaped = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      continue;
    }
    if (ch === '(' || ch === '[' || ch === '{') {
      depth++;
      continue;
    }
    if (ch === ')' || ch === ']' || ch === '}') {
      depth = Math.max(0, depth - 1);
      continue;
    }
    if (depth === 0) {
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

function parseDirectTgtCol(raw: string): string | null {
  const m = DIRECT_TGT_COL_RE.exec(raw.trim());
  return m ? m[1] : null;
}

function parseWrappedTgtArg(raw: string, allowedWrappers: string[]): { col: string; wrapper?: string } | null {
  const s = raw.trim();
  const direct = parseDirectTgtCol(s);
  if (direct) return { col: direct };
  const call = parseTopLevelCall(s);
  if (call && call.args.length === 1 && allowedWrappers.includes(call.fn)) {
    const inner = parseDirectTgtCol(call.args[0]);
    if (inner) return { col: inner, wrapper: call.fn };
  }
  return null;
}

function parseDeriveOutputSpec(raw: string, selfTgtCol: string): DeriveOutputSpec {
  const s = raw.trim();
  if (!s || s === 'nil' || s === 'null') {
    return { kind: 'NULL' };
  }
  if (isQuotedString(s)) {
    return { kind: 'CONST', value: unquoteString(s) };
  }
  if (NUMERIC_LITERAL_RE.test(s)) {
    return { kind: 'CONST', value: s, isNumeric: true };
  }
  const tgtCol = parseDirectTgtCol(s);
  if (tgtCol) {
    if (tgtCol.toLowerCase() === selfTgtCol.toLowerCase()) {
      return { kind: 'SELF_TGT' };
    }
    return { kind: 'TARGET_COL', value: tgtCol };
  }
  if (IDENT_PATH_RE.test(s) && s !== 'true' && s !== 'false') {
    return { kind: 'SOURCE_COL', value: s };
  }
  return { kind: 'EXPR', value: stripOuterParens(s) };
}

function parseDeriveConditionClause(
  condRaw: string
): { targetCol: string; op: DeriveConditionOp; matchValues: string[]; matchIsNumeric?: boolean } | null {
  const cleaned = stripOuterParens(condRaw.trim());
  if (!cleaned) return null;

  // 1. Direct function predicates: isBlank / isNotBlank / inList / string.contains|startsWith|endsWith
  const directCall = parseTopLevelCall(cleaned);
  if (directCall) {
    if (directCall.fn === 'isBlank' && directCall.args.length === 1) {
      const col = parseDirectTgtCol(directCall.args[0]);
      if (col) return { targetCol: col, op: 'IS_BLANK', matchValues: [] };
    }
    if (directCall.fn === 'isNotBlank' && directCall.args.length === 1) {
      const col = parseDirectTgtCol(directCall.args[0]);
      if (col) return { targetCol: col, op: 'IS_NOT_BLANK', matchValues: [] };
    }
    if (directCall.fn === 'inList' && directCall.args.length >= 2) {
      const col = parseDirectTgtCol(directCall.args[0]);
      if (col) {
        const vals: string[] = [];
        let allNumeric = true;
        for (let i = 1; i < directCall.args.length; i++) {
          const arg = directCall.args[i].trim();
          if (isQuotedString(arg)) {
            vals.push(unquoteString(arg));
            allNumeric = false;
          } else if (NUMERIC_LITERAL_RE.test(arg)) {
            vals.push(arg);
          } else {
            return null;
          }
        }
        return {
          targetCol: col,
          op: 'IN',
          matchValues: vals,
          ...(allNumeric && vals.length > 0 ? { matchIsNumeric: true } : {}),
        };
      }
    }
    if (
      (directCall.fn === 'string.contains' ||
        directCall.fn === 'string.startsWith' ||
        directCall.fn === 'string.endsWith') &&
      directCall.args.length === 2 &&
      isQuotedString(directCall.args[1])
    ) {
      const wrapped = parseWrappedTgtArg(directCall.args[0], ['str']);
      if (wrapped) {
        const op: DeriveConditionOp =
          directCall.fn === 'string.contains'
            ? 'CONTAINS'
            : directCall.fn === 'string.startsWith'
              ? 'STARTS_WITH'
              : 'ENDS_WITH';
        return { targetCol: wrapped.col, op, matchValues: [unquoteString(directCall.args[1])] };
      }
    }
  }

  // Helper to parse comparison on $tgt.A (wrapped in str/toDecimal or bare)
  const parseCompareOnCol = (
    cmpRaw: string,
    expectedColLower?: string
  ): { targetCol: string; op: DeriveConditionOp; matchValues: string[]; matchIsNumeric?: boolean } | null => {
    const cmp = splitTopLevelCompare(stripOuterParens(cmpRaw));
    if (!cmp) return null;
    const lhsWrapped = parseWrappedTgtArg(cmp.lhs, ['str', 'toDecimal', 'decimal']);
    if (!lhsWrapped) return null;
    if (expectedColLower && lhsWrapped.col.toLowerCase() !== expectedColLower) return null;

    const rhs = cmp.rhs.trim();
    if (cmp.op === '==' || cmp.op === '!=') {
      const op: DeriveConditionOp = cmp.op === '==' ? 'EQ' : 'NEQ';
      if (isQuotedString(rhs) && lhsWrapped.wrapper !== 'toDecimal' && lhsWrapped.wrapper !== 'decimal') {
        return { targetCol: lhsWrapped.col, op, matchValues: [unquoteString(rhs)] };
      }
      if (NUMERIC_LITERAL_RE.test(rhs)) {
        return { targetCol: lhsWrapped.col, op, matchValues: [rhs], matchIsNumeric: true };
      }
      return null;
    }

    if (NUMERIC_LITERAL_RE.test(rhs)) {
      const op: DeriveConditionOp =
        cmp.op === '>' ? 'GT' : cmp.op === '>=' ? 'GTE' : cmp.op === '<' ? 'LT' : 'LTE';
      return { targetCol: lhsWrapped.col, op, matchValues: [rhs], matchIsNumeric: true };
    }
    return null;
  };

  // 2. Guarded `&&` form: `$tgt.A != nil && <predicate>` or `toDecimal($tgt.A) != nil && <numeric predicate>`
  const andParts = splitTopLevelBinaryOp(cleaned, '&&');
  if (andParts.length === 2) {
    const guardCmp = splitTopLevelCompare(stripOuterParens(andParts[0]));
    const guardSubject =
      guardCmp && guardCmp.op === '!='
        ? guardCmp.rhs.trim() === 'nil'
          ? guardCmp.lhs
          : guardCmp.lhs.trim() === 'nil'
            ? guardCmp.rhs
            : null
        : null;
    const guardWrapped = guardSubject
      ? parseWrappedTgtArg(guardSubject, ['toDecimal', 'decimal'])
      : null;
    if (guardWrapped) {
      const guardCol = guardWrapped.col;
      const rhsCleaned = stripOuterParens(andParts[1]);
      if (!guardWrapped.wrapper) {
        const strCall = parseTopLevelCall(rhsCleaned);
        if (
          strCall &&
          (strCall.fn === 'string.contains' ||
            strCall.fn === 'string.startsWith' ||
            strCall.fn === 'string.endsWith') &&
          strCall.args.length === 2 &&
          isQuotedString(strCall.args[1])
        ) {
          const wrapped = parseWrappedTgtArg(strCall.args[0], ['str']);
          if (wrapped && wrapped.col.toLowerCase() === guardCol.toLowerCase()) {
            const op: DeriveConditionOp =
              strCall.fn === 'string.contains'
                ? 'CONTAINS'
                : strCall.fn === 'string.startsWith'
                  ? 'STARTS_WITH'
                  : 'ENDS_WITH';
            return { targetCol: guardCol, op, matchValues: [unquoteString(strCall.args[1])] };
          }
        }
      }
      const cmpRes = parseCompareOnCol(rhsCleaned, guardCol.toLowerCase());
      if (cmpRes && cmpRes.op !== 'NEQ' && (!guardWrapped.wrapper || cmpRes.matchIsNumeric)) {
        return cmpRes;
      }
    }
  }

  // 3. Guarded `||` form for NEQ: `$tgt.A == nil || str($tgt.A) != 'v'` or `toDecimal($tgt.A) == nil || toDecimal($tgt.A) != num`
  const orParts = splitTopLevelBinaryOp(cleaned, '||');
  if (orParts.length === 2) {
    const guardCmp = splitTopLevelCompare(stripOuterParens(orParts[0]));
    const guardSubject =
      guardCmp && guardCmp.op === '=='
        ? guardCmp.rhs.trim() === 'nil'
          ? guardCmp.lhs
          : guardCmp.lhs.trim() === 'nil'
            ? guardCmp.rhs
            : null
        : null;
    const guardWrapped = guardSubject
      ? parseWrappedTgtArg(guardSubject, ['toDecimal', 'decimal'])
      : null;
    if (guardWrapped) {
      const cmpRes = parseCompareOnCol(orParts[1], guardWrapped.col.toLowerCase());
      if (cmpRes && cmpRes.op === 'NEQ' && (!guardWrapped.wrapper || cmpRes.matchIsNumeric)) {
        return cmpRes;
      }
    }
  }

  // 4. Unguarded comparison fallback: $tgt.A == '1', $tgt.A >= 100, etc.
  return parseCompareOnCol(cleaned);
}

function decodeTargetDeriveExpr(rawExpr: string): TargetDeriveIntent | null {
  const expr = rawExpr.trim();
  const refs = extractTargetColRefs(expr);
  if (refs.length === 0) return null;

  // F1. DIRECT: $tgt.<COL>
  const directCol = parseDirectTgtCol(expr);
  if (directCol) {
    return { kind: 'TARGET_DERIVE', targetCol: directCol, deriveMode: 'DIRECT' };
  }

  // F2. DICT: dict('CODE', $tgt.<COL>[, fallbackLiteral])
  const topCall = parseTopLevelCall(expr);
  if (
    topCall &&
    topCall.fn === 'dict' &&
    (topCall.args.length === 2 || topCall.args.length === 3) &&
    isQuotedString(topCall.args[0])
  ) {
    const col = parseDirectTgtCol(topCall.args[1]);
    if (col) {
      const dictCode = unquoteString(topCall.args[0]);
      if (topCall.args.length === 2) {
        return { kind: 'TARGET_DERIVE', targetCol: col, deriveMode: 'DICT', dictCode };
      }
      const rawDef = topCall.args[2].trim();
      if (rawDef === 'nil' || rawDef === 'null') {
        return { kind: 'TARGET_DERIVE', targetCol: col, deriveMode: 'DICT', dictCode };
      }
      const fb = parseFallbackLiteralInfo(rawDef);
      if (fb !== undefined) {
        return {
          kind: 'TARGET_DERIVE',
          targetCol: col,
          deriveMode: 'DICT',
          dictCode,
          dictDefaultVal: fb.value,
          ...(fb.isNumeric ? { dictDefaultIsNumeric: true } : {}),
        };
      }
    }
  }

  // F3. RULES via decode($tgt.<COL>, k1, v1, k2, v2[, elseOut])
  if (topCall && topCall.fn === 'decode' && topCall.args.length >= 3) {
    const col = parseDirectTgtCol(topCall.args[0]);
    if (col) {
      const rest = topCall.args.slice(1);
      const pairCount = Math.floor(rest.length / 2);
      const hasElse = rest.length % 2 === 1;
      const rules: DeriveRuleBranch[] = [];
      let allValid = pairCount > 0;
      for (let i = 0; i < pairCount; i++) {
        const kRaw = rest[i * 2].trim();
        const vRaw = rest[i * 2 + 1].trim();
        let matchVal: string;
        let matchIsNumeric = false;
        if (isQuotedString(kRaw)) {
          matchVal = unquoteString(kRaw);
        } else if (NUMERIC_LITERAL_RE.test(kRaw)) {
          matchVal = kRaw;
          matchIsNumeric = true;
        } else {
          allValid = false;
          break;
        }
        rules.push({
          id: `rule_${i + 1}`,
          op: 'EQ',
          matchValues: [matchVal],
          ...(matchIsNumeric ? { matchIsNumeric: true } : {}),
          output: parseDeriveOutputSpec(vRaw, col),
        });
      }
      if (allValid) {
        const elseOutput: DeriveOutputSpec = hasElse
          ? parseDeriveOutputSpec(rest[rest.length - 1], col)
          : { kind: 'NULL' };
        return {
          kind: 'TARGET_DERIVE',
          targetCol: col,
          deriveMode: 'RULES',
          rules,
          elseOutput,
        };
      }
    }
  }

  // F4. RULES via nested ternary chain testing the same $tgt.<COL>
  const firstTern = splitTopLevelTernary(stripOuterParens(expr));
  if (firstTern) {
    const rules: DeriveRuleBranch[] = [];
    let primaryCol: string | null = null;
    let cur: string = expr;
    let validChain = true;

    while (true) {
      const tern = splitTopLevelTernary(stripOuterParens(cur));
      if (!tern) break;
      const parsedCond = parseDeriveConditionClause(tern.cond);
      if (!parsedCond) {
        validChain = false;
        break;
      }
      if (!primaryCol) {
        primaryCol = parsedCond.targetCol;
      } else if (parsedCond.targetCol.toLowerCase() !== primaryCol.toLowerCase()) {
        validChain = false;
        break;
      }
      rules.push({
        id: `rule_${rules.length + 1}`,
        op: parsedCond.op,
        matchValues: parsedCond.matchValues,
        ...(parsedCond.matchIsNumeric ? { matchIsNumeric: true } : {}),
        output: parseDeriveOutputSpec(tern.whenTrue, primaryCol),
      });
      cur = tern.whenFalse.trim();
    }

    if (validChain && primaryCol && rules.length > 0 && !splitTopLevelTernary(stripOuterParens(cur))) {
      return {
        kind: 'TARGET_DERIVE',
        targetCol: primaryCol,
        deriveMode: 'RULES',
        rules,
        elseOutput: parseDeriveOutputSpec(cur, primaryCol),
      };
    }
  }

  // F5. EXPR fallback (any other expression referencing $tgt.*)
  return {
    kind: 'TARGET_DERIVE',
    targetCol: refs[0],
    deriveMode: 'EXPR',
    expr,
  };
}

function extractCtxVarRefsFromExpr(expr: string): string[] {
  if (!expr || !expr.includes('$ctx.')) return [];
  const stripped = stripStringLiterals(expr);
  const out: string[] = [];
  const seen = new Set<string>();
  CTX_VAR_REF_GLOBAL_RE.lastIndex = 0;
  let m: RegExpExecArray | null;
  while ((m = CTX_VAR_REF_GLOBAL_RE.exec(stripped)) !== null) {
    const name = m[1];
    const low = name.toLowerCase();
    if (!seen.has(low)) {
      seen.add(low);
      out.push(name);
    }
  }
  return out;
}

/**
 * Validates acyclicity of `contextVars` and minimally reorders them in-place (stable Kahn sort)
 * whenever a variable references another `$ctx` variable defined later in the array.
 * Returns `false` if a circular dependency (or self-reference) exists without mutating the array.
 */
function reorderContextVarsTopologically(
  contextVars: Array<{ name: string; expr: string }>
): boolean {
  const n = contextVars.length;
  if (n === 0) return true;
  const idxByLower = new Map<string, number>();
  for (let i = 0; i < n; i++) {
    const low = (contextVars[i].name || '').trim().toLowerCase();
    if (low && !idxByLower.has(low)) idxByLower.set(low, i);
  }

  const deps: Array<Set<number>> = Array.from({ length: n }, () => new Set<number>());
  let hasOrderViolation = false;

  for (let i = 0; i < n; i++) {
    const refs = extractCtxVarRefsFromExpr(contextVars[i].expr || '');
    for (const refName of refs) {
      const depIdx = idxByLower.get(refName.toLowerCase());
      if (depIdx === undefined) continue;
      if (depIdx === i) return false; // self-reference cycle
      deps[i].add(depIdx);
      if (depIdx > i) hasOrderViolation = true;
    }
  }

  if (!hasOrderViolation) return true;

  const inDegree = new Array<number>(n).fill(0);
  const dependents: number[][] = Array.from({ length: n }, () => []);
  for (let i = 0; i < n; i++) {
    inDegree[i] = deps[i].size;
    deps[i].forEach((depIdx) => {
      dependents[depIdx].push(i);
    });
  }

  const ready: number[] = [];
  for (let i = 0; i < n; i++) {
    if (inDegree[i] === 0) ready.push(i);
  }

  const ordered: Array<{ name: string; expr: string }> = [];
  while (ready.length > 0) {
    // Stable: always pick ready node with smallest original index
    const u = ready.shift()!;
    ordered.push(contextVars[u]);
    for (const v of dependents[u]) {
      inDegree[v]--;
      if (inDegree[v] === 0) {
        // Insert v keeping ready sorted ascending
        let pos = ready.length;
        while (pos > 0 && ready[pos - 1] > v) pos--;
        ready.splice(pos, 0, v);
      }
    }
  }

  if (ordered.length !== n) {
    return false; // cycle detected
  }
  contextVars.splice(0, n, ...ordered);
  return true;
}

function summarizeFormulaExpr(expr: string): string {
  const compact = (expr || '').replace(/\s+/g, ' ').trim();
  if (!compact) return '公式';
  return compact.length > 36 ? `${compact.slice(0, 36)}…` : compact;
}

interface ParsedCtxDef {
  name: string;
  expr: string;
  index: number;
  kind: 'GEN' | 'SHARED_FORMULA' | 'LOOKUP' | 'CUSTOM';
  gen?: ReturnType<typeof parseGeneratorCall>;
  lookup?: ParsedLookupCall;
  rawFormula?: string;
  routeGuard?: string;
}

function collectConsumerTargetIndices(
  dsl: MappingJobDsl | null | undefined,
  varLower: string,
  refs: CtxFieldRef[]
): number[] {
  const targetIndices: number[] = [];
  const seen = new Set<number>();
  for (const r of refs) {
    if (!seen.has(r.targetIdx)) {
      seen.add(r.targetIdx);
      targetIndices.push(r.targetIdx);
    }
  }
  if (
    targetIndices.length === 0 &&
    dsl?.idMappingOutput?.enabled &&
    dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${varLower}` &&
    (dsl.targets?.length || 0) > 0
  ) {
    targetIndices.push(0);
  }
  return targetIndices;
}

function isGuardedExprValidForConsumers(
  dsl: MappingJobDsl | null | undefined,
  guarded: UnwrappedRouteGuard,
  consumerTargetIndices: number[]
): boolean {
  const activeRcs: string[] = [];
  for (const tIdx of consumerTargetIndices) {
    const rc = dsl?.targets?.[tIdx]?.routeCondition;
    if (hasActiveRouteCondition(rc)) activeRcs.push(rc!.trim());
  }
  if (activeRcs.length === 0) return false;
  if (guarded.isSystemGuard) return true;
  if (activeRcs.some((rc) => conditionsMatch(guarded.cond, rc))) return true;
  const { cond: unionCond } = computeEffectiveGuardCondition(dsl, consumerTargetIndices);
  if (unionCond && conditionsMatch(guarded.cond, unionCond)) return true;
  return false;
}

function buildRefsByVarLower(dsl: MappingJobDsl | null | undefined): Map<string, CtxFieldRef[]> {
  const refsByVarLower = new Map<string, CtxFieldRef[]>();
  if (!dsl?.targets) return refsByVarLower;
  const targets = dsl.targets;
  for (let tIdx = 0; tIdx < targets.length; tIdx++) {
    const t = targets[tIdx];
    const fms = t.fieldMappings;
    if (!fms) continue;
    for (let fIdx = 0; fIdx < fms.length; fIdx++) {
      const fm = fms[fIdx];
      if (fm.mode !== 'EXPR' || !fm.expr || !fm.expr.includes('$ctx.')) continue;
      const expr = fm.expr;
      CTX_VAR_REF_GLOBAL_RE.lastIndex = 0;
      let m: RegExpExecArray | null;
      let firstVar: string | null = null;
      let multiSeen: Set<string> | null = null;
      while ((m = CTX_VAR_REF_GLOBAL_RE.exec(expr)) !== null) {
        const varLower = m[1].toLowerCase();
        if (firstVar === null) {
          firstVar = varLower;
        } else if (varLower === firstVar) {
          continue;
        } else {
          if (!multiSeen) {
            multiSeen = new Set<string>([firstVar]);
          }
          if (multiSeen.has(varLower)) continue;
          multiSeen.add(varLower);
        }
        let list = refsByVarLower.get(varLower);
        if (!list) {
          list = [];
          refsByVarLower.set(varLower, list);
        }
        list.push({ targetIdx: tIdx, fieldIdx: fIdx, table: t.table, targetCol: fm.targetCol });
      }
    }
  }
  return refsByVarLower;
}

function parseSingleContextVar(
  dsl: MappingJobDsl | null | undefined,
  cv: { name?: string; expr?: string },
  index: number,
  getRefsForVar: (varLower: string) => CtxFieldRef[]
): ParsedCtxDef | null {
  const name = (cv.name || '').trim();
  const expr = (cv.expr || '').trim();
  if (!name) return null;
  const nameLower = name.toLowerCase();
  const gen = parseGeneratorCall(expr);
  if (gen) {
    return { name, expr, index, kind: 'GEN', gen };
  }
  const lookup = parseLookupCall(expr);
  if (lookup) {
    return { name, expr, index, kind: 'LOOKUP', lookup };
  }
  const guarded = unwrapRouteGuard(expr);
  if (guarded) {
    const refs = getRefsForVar(nameLower);
    const consumerTargetIndices = collectConsumerTargetIndices(dsl, nameLower, refs);
    const guardValidForConsumers = isGuardedExprValidForConsumers(dsl, guarded, consumerTargetIndices);
    const guardedGen = parseGeneratorCall(guarded.expr);
    if (
      guardedGen &&
      (guardValidForConsumers ||
        (consumerTargetIndices.length === 0 && (guarded.isSystemGuard || /^_pk_/i.test(name))))
    ) {
      return {
        name,
        expr,
        index,
        kind: 'GEN',
        gen: guardedGen,
        routeGuard: guarded.cond,
      };
    }
    if (guardValidForConsumers && /^_share_/i.test(name) && isSeqConsumingExpr(guarded.expr)) {
      return {
        name,
        expr,
        index,
        kind: 'SHARED_FORMULA',
        rawFormula: guarded.expr,
        routeGuard: guarded.cond,
      };
    }
  }
  if (/^_share_/i.test(name)) {
    return {
      name,
      expr,
      index,
      kind: 'SHARED_FORMULA',
      rawFormula: expr,
    };
  }
  return { name, expr, index, kind: 'CUSTOM' };
}

function parseAllContextVars(
  dsl: MappingJobDsl | null | undefined,
  refsByVarLower?: Map<string, CtxFieldRef[]>
): Map<string, ParsedCtxDef> {
  const map = new Map<string, ParsedCtxDef>();
  const ctxVars = dsl?.contextVars;
  if (!ctxVars || ctxVars.length === 0) return map;
  let lazyRefsMap = refsByVarLower;
  const getRefsForVar = (varLower: string): CtxFieldRef[] => {
    if (!lazyRefsMap) lazyRefsMap = buildRefsByVarLower(dsl);
    return lazyRefsMap.get(varLower) || [];
  };

  ctxVars.forEach((cv, index) => {
    const def = parseSingleContextVar(dsl, cv, index, getRefsForVar);
    if (def) {
      map.set(def.name.toLowerCase(), def);
    }
  });
  return map;
}

/**
 * Prebuilds an O(C + N) index of all contextVars, their field references, and resolved owners
 * so bulk calls to decodeFieldIntent / discoverShareableSplitFields / discoverReusableLookups /
 * classifyContextVars / syncRouteGuardForTarget execute in O(N) instead of O(N²).
 */
export function buildDslCtxIndex(dsl: MappingJobDsl | null | undefined): DslCtxIndex {
  const refsByVarLower = buildRefsByVarLower(dsl);
  const parsedCtxMap = parseAllContextVars(dsl, refsByVarLower);
  const ownerByVarLower = new Map<string, CtxFieldRef | undefined>();
  parsedCtxMap.forEach((def, varLower) => {
    const refs = refsByVarLower.get(varLower) || [];
    ownerByVarLower.set(varLower, findCtxOwnerRef(dsl, def.name, refs, def.routeGuard));
  });
  return {
    dsl,
    parsedCtxMap,
    refsByVarLower,
    ownerByVarLower,
  };
}

interface ParsedCtxAccess {
  varName: string;
  propCol?: string;
  defaultVal?: string;
  defaultValIsNumeric?: boolean;
}

interface ParsedFallbackLiteral {
  value: string;
  isNumeric: boolean;
}

function parseFallbackLiteralInfo(raw: string): ParsedFallbackLiteral | undefined {
  const s = raw.trim();
  if (s === 'nil' || s === 'null') return undefined;
  if (isQuotedString(s)) return { value: unquoteString(s), isNumeric: false };
  if (/^-?\d+(?:\.\d+)?$/.test(s)) return { value: s, isNumeric: true };
  return undefined;
}

function formatFallbackLiteral(defaultVal: string | undefined, isNumeric?: boolean): string | undefined {
  if (defaultVal === undefined) return undefined;
  if (isNumeric && /^-?\d+(?:\.\d+)?$/.test(defaultVal.trim())) {
    return defaultVal.trim();
  }
  return quoteSingle(defaultVal);
}

function parseDirectCtxAccess(raw: string): { varName: string; propCol?: string } | null {
  const s = raw.trim();
  const m = /^\$ctx\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)(?:\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*))?$/.exec(s);
  if (!m) return null;
  return { varName: m[1], propCol: m[2] };
}

function parseFieldCtxAccess(raw: string): ParsedCtxAccess | null {
  const s = raw.trim();
  // 1. Direct $ctx.var or $ctx.var.COL
  const direct = parseDirectCtxAccess(s);
  if (direct) return direct;

  // 2. Ternary: $ctx.var != nil ? $ctx.var.COL : fallback
  const tern = splitTopLevelTernary(s);
  if (tern) {
    const condNotNil = /^\$ctx\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)\s*!=\s*nil$/.exec(tern.cond);
    if (condNotNil) {
      const inner = parseDirectCtxAccess(tern.whenTrue);
      if (inner && inner.varName.toLowerCase() === condNotNil[1].toLowerCase()) {
        const fb = parseFallbackLiteralInfo(tern.whenFalse);
        if (tern.whenFalse.trim() === 'nil' || fb !== undefined) {
          return {
            varName: inner.varName,
            propCol: inner.propCol,
            defaultVal: fb?.value,
            ...(fb?.isNumeric ? { defaultValIsNumeric: true } : {}),
          };
        }
      }
    }
    const condIsNil = /^\$ctx\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)\s*==\s*nil$/.exec(tern.cond);
    if (condIsNil) {
      const inner = parseDirectCtxAccess(tern.whenFalse);
      if (inner && inner.varName.toLowerCase() === condIsNil[1].toLowerCase()) {
        const fb = parseFallbackLiteralInfo(tern.whenTrue);
        if (tern.whenTrue.trim() === 'nil' || fb !== undefined) {
          return {
            varName: inner.varName,
            propCol: inner.propCol,
            defaultVal: fb?.value,
            ...(fb?.isNumeric ? { defaultValIsNumeric: true } : {}),
          };
        }
      }
    }
  }

  // 3. coalesce / ifNull / ifBlank wrapping a ctx access
  const call = parseTopLevelCall(s);
  if (call && /^(coalesce|ifNull|ifBlank)$/i.test(call.fn) && call.args.length === 2) {
    const inner = parseFieldCtxAccess(call.args[0]);
    const fb = parseFallbackLiteralInfo(call.args[1]);
    if (inner && (fb !== undefined || call.args[1].trim() === 'nil')) {
      const defaultVal = fb !== undefined ? fb.value : inner.defaultVal;
      const isNum = fb !== undefined ? fb.isNumeric : inner.defaultValIsNumeric;
      return {
        varName: inner.varName,
        propCol: inner.propCol,
        defaultVal,
        ...(isNum ? { defaultValIsNumeric: true } : {}),
      };
    }
  }
  return null;
}

function unwrapTrimArg(raw: string): { col: string; trimmed: boolean } | null {
  const s = raw.trim();
  const call = parseTopLevelCall(s);
  if (call && call.fn.toLowerCase() === 'trim' && call.args.length === 1) {
    const inner = call.args[0].trim();
    if (IDENT_PATH_RE.test(inner)) {
      return { col: inner, trimmed: true };
    }
  }
  if (IDENT_PATH_RE.test(s)) {
    return { col: s, trimmed: false };
  }
  return null;
}

function collectCtxPropRefsFromExpr(expr: string, varName: string, outCols: Set<string>): void {
  const escaped = varName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const regex = new RegExp(`\\$ctx\\.${escaped}\\.([A-Za-z_\\u4e00-\\u9fa5][A-Za-z0-9_\\u4e00-\\u9fa5]*)`, 'gi');
  let m: RegExpExecArray | null;
  while ((m = regex.exec(expr)) !== null) {
    if (m[1]) outCols.add(m[1]);
  }
}

function countCtxFieldRefs(
  dsl: MappingJobDsl,
  varNameLower: string,
  excludeTargetIdx?: number,
  excludeFieldIdx?: number
): Array<{ targetIdx: number; fieldIdx: number; table: string; targetCol: string }> {
  const hits: Array<{ targetIdx: number; fieldIdx: number; table: string; targetCol: string }> = [];
  const regex = new RegExp(`\\$ctx\\.${varNameLower.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}(?![A-Za-z0-9_\\u4e00-\\u9fa5])`, 'i');
  (dsl.targets || []).forEach((t, tIdx) => {
    (t.fieldMappings || []).forEach((fm, fIdx) => {
      if (tIdx === excludeTargetIdx && fIdx === excludeFieldIdx) return;
      if (fm.mode === 'EXPR' && fm.expr && regex.test(fm.expr)) {
        hits.push({ targetIdx: tIdx, fieldIdx: fIdx, table: t.table, targetCol: fm.targetCol });
      }
    });
  });
  return hits;
}

function isCtxVarReferencedAnywhere(dsl: MappingJobDsl, varName: string): boolean {
  const escaped = varName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const regex = new RegExp(`\\$ctx\\.${escaped}(?![A-Za-z0-9_\\u4e00-\\u9fa5])`, 'i');
  for (const t of dsl.targets || []) {
    if (t.routeCondition && regex.test(t.routeCondition)) return true;
    for (const fm of t.fieldMappings || []) {
      if (fm.mode === 'EXPR' && fm.expr && regex.test(fm.expr)) return true;
    }
  }
  if (dsl.idMappingOutput?.enabled) {
    if (dsl.idMappingOutput.oldKeyExpr && regex.test(dsl.idMappingOutput.oldKeyExpr)) return true;
    if (dsl.idMappingOutput.newKeyExpr && regex.test(dsl.idMappingOutput.newKeyExpr)) return true;
  }
  for (const cv of dsl.contextVars || []) {
    if (cv.name.trim().toLowerCase() === varName.trim().toLowerCase()) continue;
    if (cv.expr && regex.test(cv.expr)) return true;
  }
  return false;
}

export function lookupSignature(
  kind: 'TARGET_LOOKUP' | 'SOURCE_LOOKUP',
  table: string,
  conditions: LookupCondition[],
  orderByCol?: string,
  orderDir?: 'ASC' | 'DESC',
  schema?: string
): string {
  const condSig = (conditions || [])
    .filter((c) => c.col && c.val !== undefined && c.val !== '')
    .map((c) => `${c.col.trim().toUpperCase()}=${c.valType}:${c.val.trim()}`)
    .sort()
    .join('&');
  const normSchema = (schema || '').trim().toUpperCase();
  const normOrderCol = (orderByCol || '').trim().toUpperCase();
  const orderSig = normOrderCol ? `${normOrderCol}|${(orderDir || 'DESC').toUpperCase()}` : '';
  return `${kind}|${normSchema}|${(table || '').trim().toUpperCase()}|${condSig}|${orderSig}`;
}

export function summarizeGenExpr(genType: IdGenType, seqCode?: string, seqTargetTable?: string): string {
  if (genType === 'TABLE_SEQ') return `业务序号 ${seqCode || ''}`.trim();
  if (genType === 'SEQ_NEXT') return `自增 ${seqTargetTable || ''}`.trim();
  if (genType === 'SNOWFLAKE') return '雪花 ID';
  if (genType === 'UUID7_32') return '32位有序 UUIDv7';
  if (genType === 'UUID7') return '有序 UUIDv7';
  if (genType === 'UUID32') return '32位 UUID';
  return 'UUID';
}

function sanitizeVarPartFull(raw: string): string {
  return (
    (raw || 'tbl')
      .trim()
      .replace(/[^A-Za-z0-9_]/g, '_')
      .replace(/_+/g, '_')
      .replace(/^_+|_+$/g, '')
      .toLowerCase() || 'tbl'
  );
}

function sanitizeVarPart(raw: string): string {
  return sanitizeVarPartFull(raw).slice(0, 48);
}

function sanitizeVarPartLegacy26(raw: string): string {
  return sanitizeVarPartFull(raw).slice(0, 26);
}

function scoreOwnerCandidate(
  dsl: MappingJobDsl | null | undefined,
  r: CtxFieldRef,
  isPkLike: boolean,
  routeGuard?: string
): number {
  let score = 0;
  const tgt = dsl?.targets?.[r.targetIdx];
  const colLow = (r.targetCol || '').trim().toLowerCase();
  const tblLow = sanitizeVarPartFull(r.table);
  if (isPkLike) {
    if (tgt?.pkStrategy?.mode === 'EXPR') score += 5;
    if (colLow === 'id') score += 4;
    else if (colLow === 'pk' || colLow === `${tblLow}_id`) score += 3;
    else if (colLow.endsWith('_id') && !tblLow.includes(colLow.slice(0, -3))) score -= 3;
  }
  if (r.fieldIdx === 0) score += 1;
  if (routeGuard && tgt?.routeCondition && conditionsMatch(routeGuard, tgt.routeCondition)) {
    score += 3;
  }
  return score;
}

function pickBestOwnerCandidate(
  dsl: MappingJobDsl | null | undefined,
  candidates: CtxFieldRef[],
  isPkLike: boolean,
  routeGuard?: string
): CtxFieldRef | undefined {
  if (candidates.length === 0) return undefined;
  if (candidates.length === 1) return candidates[0];
  let best = candidates[0];
  let bestScore = scoreOwnerCandidate(dsl, best, isPkLike, routeGuard);
  for (let i = 1; i < candidates.length; i++) {
    const s = scoreOwnerCandidate(dsl, candidates[i], isPkLike, routeGuard);
    if (s > bestScore) {
      best = candidates[i];
      bestScore = s;
    }
  }
  return best;
}

function commonPrefixLen(a: string, b: string): number {
  const len = Math.min(a.length, b.length);
  let i = 0;
  while (i < len && a[i] === b[i]) i++;
  return i;
}

function findCtxOwnerRef(
  dsl: MappingJobDsl | null | undefined,
  varName: string,
  allRefs: CtxFieldRef[],
  routeGuard?: string
): CtxFieldRef | undefined {
  if (allRefs.length === 0) return undefined;
  const varLower = varName.trim().toLowerCase();
  const isIdMapBacked = Boolean(
    dsl?.idMappingOutput?.enabled &&
      dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${varLower}`
  );

  // 1. `_share_` prefix: unstripped exact table+col match first (48-char & legacy 26-char),
  //    then stripped `_(\d+)` fallback, then column-name + table-prefix rename fallback.
  if (varLower.startsWith('_share_')) {
    const rawStem = varLower.slice('_share_'.length);
    const matchShareStem = (stem: string): CtxFieldRef[] => {
      const exact48 = allRefs.filter(
        (r) => `${sanitizeVarPart(r.table)}_${sanitizeVarPart(r.targetCol)}` === stem
      );
      if (exact48.length > 0) return exact48;
      return allRefs.filter(
        (r) => `${sanitizeVarPartLegacy26(r.table)}_${sanitizeVarPartLegacy26(r.targetCol)}` === stem
      );
    };

    const exactMatches = matchShareStem(rawStem);
    if (exactMatches.length > 0) {
      return pickBestOwnerCandidate(dsl, exactMatches, false, routeGuard);
    }

    const strippedStem = rawStem.replace(/_\d+$/, '');
    if (strippedStem !== rawStem) {
      const strippedMatches = matchShareStem(strippedStem);
      if (strippedMatches.length > 0) {
        return pickBestOwnerCandidate(dsl, strippedMatches, false, routeGuard);
      }
    }

    // Table rename fallback: stem ends with `_<col>` and table shares prefix with stem's table part
    const candidateStems = strippedStem !== rawStem ? [rawStem, strippedStem] : [rawStem];
    for (const stem of candidateStems) {
      const colMatches = allRefs.filter((r) => {
        const colPart = sanitizeVarPart(r.targetCol);
        const colPart26 = sanitizeVarPartLegacy26(r.targetCol);
        return stem.endsWith(`_${colPart}`) || stem.endsWith(`_${colPart26}`);
      });
      if (colMatches.length === 1) return colMatches[0];
      if (colMatches.length > 1) {
        let best = colMatches[0];
        let bestScore = -999;
        for (const r of colMatches) {
          const colPart = sanitizeVarPart(r.targetCol);
          const stemTbl = stem.endsWith(`_${colPart}`)
            ? stem.slice(0, stem.length - colPart.length - 1)
            : stem;
          const tblPart = sanitizeVarPart(r.table);
          const pref = commonPrefixLen(tblPart, stemTbl);
          const s = (pref >= 4 ? pref * 2 : 0) + scoreOwnerCandidate(dsl, r, false, routeGuard);
          if (s > bestScore) {
            best = r;
            bestScore = s;
          }
        }
        return best;
      }
    }
  }

  // 2. `_pk_` prefix: unstripped exact table match first (fixes `t_order_2025`!),
  //    then stripped `_(\d+)` fallback, then table-rename prefix match + PK heuristics.
  if (varLower.startsWith('_pk_')) {
    const rawStem = varLower.slice('_pk_'.length);
    const matchPkStem = (stem: string): CtxFieldRef[] => {
      const exact48 = allRefs.filter((r) => sanitizeVarPart(r.table) === stem);
      if (exact48.length > 0) return exact48;
      return allRefs.filter((r) => sanitizeVarPartLegacy26(r.table) === stem);
    };

    const exactMatches = matchPkStem(rawStem);
    if (exactMatches.length > 0) {
      return pickBestOwnerCandidate(dsl, exactMatches, true, routeGuard);
    }

    const strippedStem = rawStem.replace(/_\d+$/, '');
    if (strippedStem !== rawStem) {
      const strippedMatches = matchPkStem(strippedStem);
      if (strippedMatches.length > 0) {
        return pickBestOwnerCandidate(dsl, strippedMatches, true, routeGuard);
      }
    }

    // Table rename fallback (e.g. `t_parent` -> `t_parent_v2`)
    const prefixMatches = allRefs.filter((r) => {
      const tblPart = sanitizeVarPart(r.table);
      return (
        (tblPart.length >= 4 && rawStem.length >= 4 && (tblPart.startsWith(rawStem) || rawStem.startsWith(tblPart))) ||
        (strippedStem.length >= 4 &&
          tblPart.length >= 4 &&
          (tblPart.startsWith(strippedStem) || strippedStem.startsWith(tblPart)))
      );
    });
    if (prefixMatches.length > 0) {
      return pickBestOwnerCandidate(dsl, prefixMatches, true, routeGuard);
    }

    if (isIdMapBacked) {
      const t0Ref = allRefs.find((r) => r.targetIdx === 0);
      if (t0Ref) return t0Ref;
    }

    // Final PK heuristic before falling back to allRefs[0] (handles complete rename to unrelated name)
    return pickBestOwnerCandidate(dsl, allRefs, true, routeGuard);
  }

  if (isIdMapBacked) {
    const t0Ref = allRefs.find((r) => r.targetIdx === 0);
    if (t0Ref) return t0Ref;
  }

  // For custom/legacy vars (e.g. newUid, newUserId), prefer PK-like owner when clear
  const bestScored = pickBestOwnerCandidate(dsl, allRefs, true, routeGuard);
  if (bestScored && scoreOwnerCandidate(dsl, bestScored, true, routeGuard) > scoreOwnerCandidate(dsl, allRefs[0], true, routeGuard)) {
    return bestScored;
  }
  return allRefs[0];
}

function isSharedFormulaPkOwner(
  dsl: MappingJobDsl | null | undefined,
  varNameLower: string,
  ownerRef: CtxFieldRef
): boolean {
  if (
    dsl?.idMappingOutput?.enabled &&
    dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${varNameLower}`
  ) {
    return true;
  }
  const ownerTgt = dsl?.targets?.[ownerRef.targetIdx];
  if (!ownerTgt) return false;
  const colLow = (ownerRef.targetCol || '').trim().toLowerCase();
  if (ownerTgt.pkStrategy?.mode === 'EXPR') {
    if (colLow === 'id' || colLow === 'pk') return true;
    if (/(?:_id|_pk|_key)$/i.test(colLow)) {
      const hasLiteralIdCol = (ownerTgt.fieldMappings || []).some(
        (f) => (f.targetCol || '').trim().toLowerCase() === 'id'
      );
      if (!hasLiteralIdCol) return true;
    }
  }
  return false;
}

// =========================================================================
// 1. Reverse Decoder: Standard DSL -> Visual SourceIntent (100% legacy compat)
// =========================================================================

export function decodeFieldIntent(
  dsl: MappingJobDsl | null | undefined,
  targetIdx: number,
  fieldIdx: number,
  fm: FieldMappingSpec,
  providers: IdMapProviderVo[] = [],
  ctxIndex?: DslCtxIndex
): SourceIntent {
  const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : fm.mode || 'DIRECT';

  if (mode === 'CONST') {
    return { kind: 'CONST', constVal: fm.constVal ?? '' };
  }
  if (mode === 'DIRECT' || mode === 'DICT') {
    if (!fm.sourceCol?.trim()) return { kind: 'UNMAPPED' };
    return { kind: 'DIRECT', sourceCol: fm.sourceCol.trim() };
  }

  // mode === 'EXPR'
  const expr = (fm.expr || '').trim();
  if (!expr) return { kind: 'UNMAPPED' };

  // A. Check if expression references a $ctx variable (fast-path skips ctx parsing when no `$ctx.`)
  if (expr.includes('$ctx.')) {
    const ctxRef = parseFieldCtxAccess(expr);
    if (ctxRef) {
      const idx = ctxIndex && ctxIndex.dsl === dsl ? ctxIndex : undefined;
      const varLower = ctxRef.varName.toLowerCase();
      let cachedLocalRefs: CtxFieldRef[] | undefined;

      const getRefs = (nameLow: string): CtxFieldRef[] => {
        if (idx) return idx.refsByVarLower.get(nameLow) || [];
        if (nameLow === varLower) {
          if (!cachedLocalRefs) {
            cachedLocalRefs = dsl ? countCtxFieldRefs(dsl, nameLow) : [];
          }
          return cachedLocalRefs;
        }
        return dsl ? countCtxFieldRefs(dsl, nameLow) : [];
      };

      let def: ParsedCtxDef | undefined;
      if (idx) {
        def = idx.parsedCtxMap.get(varLower);
      } else {
        const ctxVars = dsl?.contextVars || [];
        for (let i = 0; i < ctxVars.length; i++) {
          if ((ctxVars[i].name || '').trim().toLowerCase() === varLower) {
            def = parseSingleContextVar(dsl, ctxVars[i], i, getRefs) || undefined;
            break;
          }
        }
      }
      const getPeerCount = (nameLow: string): number => {
        const refs = getRefs(nameLow);
        let cnt = 0;
        for (let i = 0; i < refs.length; i++) {
          if (refs[i].targetIdx === targetIdx && refs[i].fieldIdx === fieldIdx) continue;
          cnt++;
        }
        return cnt;
      };
      const getOwner = (name: string, nameLow: string, routeGuard?: string): CtxFieldRef | undefined => {
        if (idx && idx.ownerByVarLower.has(nameLow)) {
          return idx.ownerByVarLower.get(nameLow);
        }
        return findCtxOwnerRef(dsl, name, getRefs(nameLow), routeGuard);
      };

      if (def && def.kind === 'GEN' && def.gen && !ctxRef.propCol && ctxRef.defaultVal === undefined) {
        const defLower = def.name.toLowerCase();
        const ownerRef = getOwner(def.name, defLower, def.routeGuard);
        const isConsumer = Boolean(
          ownerRef && (ownerRef.targetIdx !== targetIdx || ownerRef.fieldIdx !== fieldIdx)
        );

        if (isConsumer && ownerRef) {
          return {
            kind: 'SHARED_SPLIT_PK',
            ctxVarName: def.name,
            primaryTable: ownerRef.table,
            primaryTargetIdx: ownerRef.targetIdx,
            primaryTargetCol: ownerRef.targetCol,
            primaryFieldIdx: ownerRef.fieldIdx,
            genSummary: summarizeGenExpr(def.gen.genType, def.gen.seqCode, def.gen.seqTargetTable),
            sourceKind: 'ID_GEN',
            isPkShare: true,
            routeGuarded: Boolean(def.routeGuard),
          };
        }

        const idOut = dsl?.idMappingOutput;
        const exposes = Boolean(
          idOut?.enabled &&
            idOut.newKeyExpr &&
            idOut.newKeyExpr.trim().toLowerCase() === `$ctx.${defLower}`
        );
        const oldUnwrapped = exposes && idOut?.oldKeyExpr ? unwrapTrimArg(idOut.oldKeyExpr) : null;
        return {
          kind: 'ID_GEN',
          genType: def.gen.genType,
          seqCode: def.gen.seqCode,
          padWidth: def.gen.padWidth,
          seqTargetTable: def.gen.seqTargetTable,
          exposeForChildren: exposes,
          oldKeyCol: oldUnwrapped?.col ?? (exposes ? idOut?.oldKeyExpr?.trim() : undefined),
          trimOldKey: Boolean(oldUnwrapped?.trimmed),
          domain: exposes ? idOut?.domain?.trim() : undefined,
          backedByCtxVar: def.name,
          routeGuarded: Boolean(def.routeGuard),
        };
      }

      if (def && def.kind === 'SHARED_FORMULA' && !ctxRef.propCol && ctxRef.defaultVal === undefined) {
        const defLower = def.name.toLowerCase();
        const ownerRef = getOwner(def.name, defLower, def.routeGuard);
        const isConsumer = Boolean(
          ownerRef && (ownerRef.targetIdx !== targetIdx || ownerRef.fieldIdx !== fieldIdx)
        );
        const formulaBody = def.rawFormula ?? def.expr;
        if (isConsumer && ownerRef) {
          return {
            kind: 'SHARED_SPLIT_PK',
            ctxVarName: def.name,
            primaryTable: ownerRef.table,
            primaryTargetIdx: ownerRef.targetIdx,
            primaryTargetCol: ownerRef.targetCol,
            primaryFieldIdx: ownerRef.fieldIdx,
            genSummary: summarizeFormulaExpr(formulaBody),
            sourceKind: 'FORMULA',
            isPkShare: isSharedFormulaPkOwner(dsl, defLower, ownerRef),
            routeGuarded: Boolean(def.routeGuard),
          };
        }
        const peerCount = getPeerCount(defLower);
        return {
          kind: 'RAW_EXPR',
          expr: formulaBody,
          backedByCtxVar: def.name,
          sharedPeerCount: peerCount,
          routeGuarded: Boolean(def.routeGuard),
        };
      }

      if (def && def.kind === 'CUSTOM' && !ctxRef.propCol && ctxRef.defaultVal === undefined) {
        const defLower = def.name.toLowerCase();
        const ownerRef = getOwner(def.name, defLower, def.routeGuard);
        // Only decode as split share when another target table references the same custom $ctx var
        if (ownerRef && ownerRef.targetIdx !== targetIdx) {
          return {
            kind: 'SHARED_SPLIT_PK',
            ctxVarName: def.name,
            primaryTable: ownerRef.table,
            primaryTargetIdx: ownerRef.targetIdx,
            primaryTargetCol: ownerRef.targetCol,
            primaryFieldIdx: ownerRef.fieldIdx,
            genSummary: `$ctx.${def.name}`,
            sourceKind: 'CTX_VAR',
            isPkShare: isSharedFormulaPkOwner(dsl, defLower, ownerRef),
          };
        }
      }

      if (def && def.kind === 'LOOKUP' && def.lookup) {
        const peerCount = getPeerCount(def.name.toLowerCase());
        const lkp = def.lookup;
        if (lkp.simple) {
          const retCol = ctxRef.propCol || (lkp.simple.selectCols[0] !== '*' ? lkp.simple.selectCols[0] : '');
          if (retCol) {
            return {
              kind: lkp.dbSide === 'TARGET' ? 'TARGET_LOOKUP' : 'SOURCE_LOOKUP',
              table: lkp.simple.table,
              schema: lkp.simple.schema,
              conditions: lkp.simple.conditions,
              orderByCol: lkp.simple.orderByCol,
              orderDir: lkp.simple.orderDir,
              returnCol: retCol,
              defaultVal: ctxRef.defaultVal,
              ...(ctxRef.defaultValIsNumeric ? { defaultValIsNumeric: true } : {}),
              backedByCtxVar: def.name,
              sharedPeerCount: peerCount,
            };
          }
        }
        return {
          kind: lkp.dbSide === 'TARGET' ? 'TARGET_LOOKUP_SQL' : 'SOURCE_LOOKUP_SQL',
          sql: lkp.sql,
          args: lkp.args,
          returnCol: ctxRef.propCol,
          defaultVal: ctxRef.defaultVal,
          ...(ctxRef.defaultValIsNumeric ? { defaultValIsNumeric: true } : {}),
          tableHint: lkp.tableHint,
          backedByCtxVar: def.name,
          sharedPeerCount: peerCount,
          isRowMode: lkp.isRowMode,
        };
      }
    }
  }

  // B. Direct idLookup('DOMAIN', key) or coalesce(idLookup(...), 'def')
  const decodeIdLookup = (rawExpr: string): { domain: string; localCol: string; trimKey: boolean; defaultVal?: string; defaultValIsNumeric?: boolean } | null => {
    const outer = parseTopLevelCall(rawExpr);
    if (!outer) return null;
    if (/^(coalesce|ifNull|ifBlank)$/i.test(outer.fn) && outer.args.length === 2) {
      const inner = decodeIdLookup(outer.args[0]);
      const fb = parseFallbackLiteralInfo(outer.args[1]);
      if (inner && fb !== undefined) {
        return {
          ...inner,
          defaultVal: fb.value,
          ...(fb.isNumeric ? { defaultValIsNumeric: true } : {}),
        };
      }
      return null;
    }
    if (outer.fn === 'idLookup' && outer.args.length === 2 && isQuotedString(outer.args[0])) {
      const keyUnwrapped = unwrapTrimArg(outer.args[1]);
      if (keyUnwrapped) {
        return {
          domain: unquoteString(outer.args[0]),
          localCol: keyUnwrapped.col,
          trimKey: keyUnwrapped.trimmed,
        };
      }
    }
    return null;
  };
  const idLkp = decodeIdLookup(expr);
  if (idLkp) {
    const matchedProvider = providers.find(
      (p) => p.idMappingEnabled && p.domain && p.domain.trim().toLowerCase() === idLkp.domain.toLowerCase()
    );
    return {
      kind: 'PARENT_PK',
      domain: idLkp.domain,
      localCol: idLkp.localCol,
      trimKey: idLkp.trimKey,
      defaultVal: idLkp.defaultVal,
      ...(idLkp.defaultValIsNumeric ? { defaultValIsNumeric: true } : {}),
      parentJobId: matchedProvider?.jobId,
      parentJobCode: matchedProvider?.jobCode,
      parentJobName: matchedProvider?.jobName,
      parentTargetTable: matchedProvider?.primaryTargetTable,
    };
  }

  // C. Direct dbLookup('TABLE', 'MATCH_COL', srcExpr, 'RET_COL'[, 'DEFAULT'])
  const dbLkpCall = parseTopLevelCall(expr);
  if (
    dbLkpCall &&
    dbLkpCall.fn === 'dbLookup' &&
    (dbLkpCall.args.length === 4 || dbLkpCall.args.length === 5) &&
    isQuotedString(dbLkpCall.args[0]) &&
    isQuotedString(dbLkpCall.args[1]) &&
    isQuotedString(dbLkpCall.args[3])
  ) {
    const rawTable = unquoteString(dbLkpCall.args[0]);
    const parts = rawTable.split('.');
    const schema = parts.length >= 2 ? parts[0] : undefined;
    const table = parts[parts.length - 1];
    const matchCol = unquoteString(dbLkpCall.args[1]);
    const keyArg = dbLkpCall.args[2].trim();
    const retCol = unquoteString(dbLkpCall.args[3]);
    const defInfo = dbLkpCall.args[4] ? parseFallbackLiteralInfo(dbLkpCall.args[4]) : undefined;
    const tgtArgMatch = DIRECT_TGT_COL_RE.exec(keyArg);
    const isConstVal = isQuotedString(keyArg);
    if (tgtArgMatch || isConstVal || IDENT_PATH_RE.test(keyArg)) {
      return {
        kind: 'TARGET_LOOKUP',
        table,
        schema,
        conditions: [
          {
            col: matchCol,
            valType: tgtArgMatch ? 'TARGET_COL' : isConstVal ? 'CONST' : 'SOURCE_COL',
            val: tgtArgMatch ? tgtArgMatch[1] : isConstVal ? unquoteString(keyArg) : keyArg,
          },
        ],
        returnCol: retCol,
        defaultVal: defInfo?.value,
        ...(defInfo?.isNumeric ? { defaultValIsNumeric: true } : {}),
      };
    }
  }

  // D. Direct targetSql / sourceSql (with optional coalesce fallback)
  const decodeDirectSql = (rawExpr: string): { lkp: ParsedLookupCall; defaultVal?: string; defaultValIsNumeric?: boolean } | null => {
    const outer = parseTopLevelCall(rawExpr);
    if (outer && /^(coalesce|ifNull|ifBlank)$/i.test(outer.fn) && outer.args.length === 2) {
      const inner = parseLookupCall(outer.args[0]);
      const fb = parseFallbackLiteralInfo(outer.args[1]);
      if (inner && !inner.isRowMode && fb !== undefined) {
        return {
          lkp: inner,
          defaultVal: fb.value,
          ...(fb.isNumeric ? { defaultValIsNumeric: true } : {}),
        };
      }
    }
    const direct = parseLookupCall(rawExpr);
    if (direct && !direct.isRowMode) {
      return { lkp: direct };
    }
    return null;
  };
  const directSql = decodeDirectSql(expr);
  if (directSql) {
    const { lkp, defaultVal, defaultValIsNumeric } = directSql;
    if (lkp.simple && lkp.simple.selectCols.length === 1 && lkp.simple.selectCols[0] !== '*') {
      return {
        kind: lkp.dbSide === 'TARGET' ? 'TARGET_LOOKUP' : 'SOURCE_LOOKUP',
        table: lkp.simple.table,
        schema: lkp.simple.schema,
        conditions: lkp.simple.conditions,
        orderByCol: lkp.simple.orderByCol,
        orderDir: lkp.simple.orderDir,
        returnCol: lkp.simple.selectCols[0],
        defaultVal,
        ...(defaultValIsNumeric ? { defaultValIsNumeric: true } : {}),
      };
    }
    return {
      kind: lkp.dbSide === 'TARGET' ? 'TARGET_LOOKUP_SQL' : 'SOURCE_LOOKUP_SQL',
      sql: lkp.sql,
      args: lkp.args,
      defaultVal,
      ...(defaultValIsNumeric ? { defaultValIsNumeric: true } : {}),
      tableHint: lkp.tableHint,
      isRowMode: false,
    };
  }

  // E. Direct generator call (tableSeq / seqNext / snowflake / uuid7 / uuid7_32 / uuid / uuid32)
  const directGen = parseGeneratorCall(expr);
  if (directGen) {
    return {
      kind: 'ID_GEN',
      genType: directGen.genType,
      seqCode: directGen.seqCode,
      padWidth: directGen.padWidth,
      seqTargetTable: directGen.seqTargetTable,
      exposeForChildren: false,
    };
  }

  // F. Same-table target field derivation ($tgt.<COL> — DIRECT / DICT / RULES / EXPR)
  const targetDerive = decodeTargetDeriveExpr(expr);
  if (targetDerive) {
    return targetDerive;
  }

  return { kind: 'RAW_EXPR', expr };
}

// =========================================================================
// 2. ContextVar Classification & Reusable Lookup Discovery
// =========================================================================

export function classifyContextVars(
  dsl: MappingJobDsl | null | undefined,
  ctxIndex?: DslCtxIndex
): ClassifiedContextVar[] {
  if (!dsl) return [];
  const idx = ctxIndex && ctxIndex.dsl === dsl ? ctxIndex : buildDslCtxIndex(dsl);
  const parsed = idx.parsedCtxMap;
  const out: ClassifiedContextVar[] = [];
  (dsl.contextVars || []).forEach((cv, index) => {
    const name = (cv.name || '').trim();
    const expr = (cv.expr || '').trim();
    const nameLower = name.toLowerCase();
    const def = parsed.get(nameLower);
    const refs = name ? idx.refsByVarLower.get(nameLower) || [] : [];
    const consumers = refs.map((r) => `${r.table}.${r.targetCol}`);
    if (
      dsl.idMappingOutput?.enabled &&
      dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${nameLower}`
    ) {
      consumers.push(`跨任务对照(${dsl.idMappingOutput.domain || 'ID_MAP'})`);
    }

    if (def?.kind === 'GEN' && def.gen) {
      out.push({
        index,
        name,
        expr,
        category: 'MANAGED_GEN',
        summary: `共用主键 · ${summarizeGenExpr(def.gen.genType, def.gen.seqCode, def.gen.seqTargetTable)}${def.routeGuard ? '（分流守卫）' : ''}`,
        consumers,
      });
    } else if (def?.kind === 'SHARED_FORMULA') {
      out.push({
        index,
        name,
        expr,
        category: 'MANAGED_SHARED_FIELD',
        summary: `拆表共用公式 · ${summarizeFormulaExpr(def.rawFormula ?? expr)}${def.routeGuard ? '（分流守卫）' : ''}`,
        consumers,
      });
    } else if (def?.kind === 'LOOKUP' && def.lookup) {
      const isTgt = def.lookup.dbSide === 'TARGET';
      out.push({
        index,
        name,
        expr,
        category: isTgt ? 'MANAGED_TARGET_LOOKUP' : 'MANAGED_SOURCE_LOOKUP',
        summary: `${isTgt ? '查新库复用' : '查老库复用'} · ${def.lookup.tableHint || '自定义 SQL'}`,
        consumers,
      });
    } else {
      out.push({
        index,
        name,
        expr,
        category: 'CUSTOM',
        summary: '自定义临时变量',
        consumers,
      });
    }
  });
  return out;
}

export function discoverReusableLookups(
  dsl: MappingJobDsl | null | undefined,
  kind: 'TARGET_LOOKUP' | 'SOURCE_LOOKUP',
  excludeTargetIdx?: number,
  excludeFieldIdx?: number,
  ctxIndex?: DslCtxIndex
): ReusableLookupCandidate[] {
  if (!dsl) return [];
  const idx = ctxIndex && ctxIndex.dsl === dsl ? ctxIndex : buildDslCtxIndex(dsl);
  const seen = new Map<string, ReusableLookupCandidate>();

  (dsl.targets || []).forEach((t, tIdx) => {
    (t.fieldMappings || []).forEach((fm, fIdx) => {
      if (tIdx === excludeTargetIdx && fIdx === excludeFieldIdx) return;
      if (fm.mode !== 'EXPR' || !fm.expr) return;
      const intent = decodeFieldIntent(dsl, tIdx, fIdx, fm, [], idx);
      if (intent.kind === kind && intent.table) {
        // Lookups referencing $tgt. cannot be hoisted/shared via $ctx
        if (intent.conditions.some((c) => c.valType === 'TARGET_COL')) return;
        const sig = lookupSignature(kind, intent.table, intent.conditions, intent.orderByCol, intent.orderDir, intent.schema);
        if (!seen.has(sig)) {
          seen.set(sig, {
            kind,
            table: intent.table,
            schema: intent.schema,
            conditions: intent.conditions,
            orderByCol: intent.orderByCol,
            orderDir: intent.orderDir,
            ctxVarName: intent.backedByCtxVar,
            sampleFieldLabel: `${fm.targetCol || '字段'}`,
          });
        }
      }
    });
  });

  return Array.from(seen.values());
}

function summarizeDerivableFieldSource(
  dsl: MappingJobDsl,
  targetIdx: number,
  fieldIdx: number,
  fm: FieldMappingSpec,
  providers: IdMapProviderVo[],
  idx: DslCtxIndex
): string {
  const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT');
  if (mode === 'DICT') {
    return fm.dictCode?.trim() ? `字典: ${fm.dictCode.trim()}` : '字典翻译';
  }
  if (mode === 'CONST') {
    const cv = fm.constVal ?? '';
    return cv !== '' ? `固定值: ${cv.length > 18 ? `${cv.slice(0, 18)}…` : cv}` : '固定值';
  }
  if (mode === 'DIRECT') {
    return fm.sourceCol?.trim() ? `老表: ${fm.sourceCol.trim()}` : '未映射';
  }
  const dec = decodeFieldIntent(dsl, targetIdx, fieldIdx, fm, providers, idx);
  if (dec.kind === 'PARENT_PK') {
    return `关联主表: ${dec.parentTargetTable || dec.domain}`;
  }
  if (dec.kind === 'SHARED_SPLIT_PK') {
    return dec.primaryTable
      ? `共用拆表: ${dec.primaryTable}.${dec.primaryTargetCol || 'ID'}`
      : '共用主键';
  }
  if (dec.kind === 'TARGET_LOOKUP') {
    return `查新库: ${dec.table}.${dec.returnCol}`;
  }
  if (dec.kind === 'TARGET_LOOKUP_SQL') {
    return `查新库(SQL)${dec.tableHint ? `: ${dec.tableHint}` : ''}`;
  }
  if (dec.kind === 'SOURCE_LOOKUP') {
    return `查老库: ${dec.table}.${dec.returnCol}`;
  }
  if (dec.kind === 'SOURCE_LOOKUP_SQL') {
    return `查老库(SQL)${dec.tableHint ? `: ${dec.tableHint}` : ''}`;
  }
  if (dec.kind === 'ID_GEN') {
    return `生成ID: ${summarizeGenExpr(dec.genType, dec.seqCode, dec.seqTargetTable)}`;
  }
  if (dec.kind === 'TARGET_DERIVE') {
    return `联动本表: ${dec.targetCol}`;
  }
  if (dec.kind === 'RAW_EXPR' && dec.expr?.trim()) {
    return `公式: ${summarizeFormulaExpr(dec.expr)}`;
  }
  return '未映射';
}

/**
 * Lists all other effective mapped target columns in `dsl.targets[targetIdx]` (excluding `fieldIdx` itself
 * and blank `targetCol`), computing transitive `$tgt.` dependencies to mark `wouldCycle: true` (with exact
 * `cycleReason`) for any column that directly or transitively depends on the current column.
 */
export function discoverDerivableTargetFields(
  dsl: MappingJobDsl | null | undefined,
  targetIdx: number,
  fieldIdx: number,
  targetColsMap?: Record<string, ColumnMeta[]>,
  providers: IdMapProviderVo[] = [],
  ctxIndex?: DslCtxIndex
): DerivableTargetField[] {
  const target = dsl?.targets?.[targetIdx];
  if (!dsl || !target || !Array.isArray(target.fieldMappings)) return [];

  const idx = ctxIndex && ctxIndex.dsl === dsl ? ctxIndex : buildDslCtxIndex(dsl);
  const fms = target.fieldMappings;
  const colMetas = (target.table && targetColsMap?.[target.table]) || [];
  const colMetaMap = new Map<string, ColumnMeta>();
  colMetas.forEach((c) => colMetaMap.set(c.name.toLowerCase(), c));

  const curFm = fms[fieldIdx];
  const curColRaw = (curFm?.targetCol || '').trim();
  const curColLower = curColRaw.toLowerCase();

  // Map canonical column names & direct $tgt. dependency edges: colLower -> referenced target colLower list
  const canonicalNameByLower = new Map<string, string>();
  const depsByLower = new Map<string, string[]>();

  fms.forEach((fm) => {
    const tc = (fm.targetCol || '').trim();
    if (!tc) return;
    const low = tc.toLowerCase();
    if (!canonicalNameByLower.has(low)) {
      canonicalNameByLower.set(low, tc);
    }
    if (fm.mode === 'EXPR' && fm.expr?.trim()) {
      const refs = extractTargetColRefs(fm.expr);
      if (refs.length > 0) {
        const existing = depsByLower.get(low) || [];
        refs.forEach((r) => {
          const rLow = r.toLowerCase();
          if (!existing.includes(rLow)) existing.push(rLow);
        });
        depsByLower.set(low, existing);
      }
    }
  });

  // BFS from candidateLow to curColLower: if reachable, making curCol depend on candidate creates a cycle
  const findPathToCurrent = (startLow: string): string[] | null => {
    if (!curColLower) return null;
    const visited = new Set<string>([startLow]);
    const queue: Array<{ node: string; path: string[] }> = [
      { node: startLow, path: [canonicalNameByLower.get(startLow) || startLow] },
    ];
    while (queue.length > 0) {
      const { node, path } = queue.shift()!;
      const nexts = depsByLower.get(node) || [];
      for (const nxt of nexts) {
        if (nxt === curColLower) {
          return [...path, curColRaw];
        }
        if (!visited.has(nxt)) {
          visited.add(nxt);
          queue.push({ node: nxt, path: [...path, canonicalNameByLower.get(nxt) || nxt] });
        }
      }
    }
    return null;
  };

  const results: DerivableTargetField[] = [];
  const seenCols = new Set<string>();

  fms.forEach((fm, fIdx) => {
    if (fIdx === fieldIdx) return;
    const colRaw = (fm.targetCol || '').trim();
    if (!colRaw) return;
    const colLow = colRaw.toLowerCase();
    if (curColLower && colLow === curColLower) return;
    if (seenCols.has(colLow)) return;
    seenCols.add(colLow);

    const meta = colMetaMap.get(colLow);
    const cyclePath = findPathToCurrent(colLow);
    const wouldCycle = Boolean(cyclePath);
    const cycleReason = cyclePath
      ? `会造成循环依赖：${[curColRaw, ...cyclePath].join(' → ')}`
      : undefined;

    results.push({
      fieldIdx: fIdx,
      targetCol: colRaw,
      comment: meta?.comment,
      nativeType: meta?.nativeType,
      canonicalType: meta?.canonicalType,
      length: meta?.length,
      precision: meta?.precision,
      scale: meta?.scale,
      primaryKey: meta?.primaryKey,
      sourceSummary: summarizeDerivableFieldSource(dsl, targetIdx, fIdx, fm, providers, idx),
      wouldCycle,
      cycleReason,
    });
  });

  return results;
}

/**
 * Discovers all shareable fields from sibling target tables in a 1:N split task.
 * - Supports any target table (not only targets[0]), including 1:3+ chained splits.
 * - Supports both ID_GEN fields (PK or business numbers) and RAW_EXPR / custom $ctx formulas.
 * - Automatically excludes targets with rowExplode enabled (cannot hoist 1-to-many rows to row-level $ctx).
 * - Deduplicates penetrating shares and prevents self/circular references.
 */
export function discoverShareableSplitFields(
  dsl: MappingJobDsl | null | undefined,
  currentTargetIdx: number,
  currentFieldIdx: number,
  targetColsMap?: Record<string, ColumnMeta[]>,
  providers: IdMapProviderVo[] = [],
  currentTargetColHint?: string,
  ctxIndex?: DslCtxIndex
): ShareableSplitDiscovery {
  const empty: ShareableSplitDiscovery = { candidates: [], excludedExplodeTables: [] };
  if (!dsl || !dsl.targets || dsl.targets.length <= 1) return empty;

  const idx = ctxIndex && ctxIndex.dsl === dsl ? ctxIndex : buildDslCtxIndex(dsl);
  const ctxMap = idx.parsedCtxMap;
  // Check if current field itself owns a $ctx var so we never suggest circular references back to itself
  const curFm = dsl.targets[currentTargetIdx]?.fieldMappings?.[currentFieldIdx];
  const curIntent = curFm ? decodeFieldIntent(dsl, currentTargetIdx, currentFieldIdx, curFm, providers, idx) : null;
  const currentOwnedCtxLower =
    curIntent && 'backedByCtxVar' in curIntent && curIntent.backedByCtxVar
      ? curIntent.backedByCtxVar.toLowerCase()
      : undefined;

  const candidates: ShareableSplitField[] = [];
  const excludedExplodeTables: Array<{ targetIdx: number; table: string }> = [];
  const seenCtxVars = new Set<string>();
  const hintLower = (currentTargetColHint || curFm?.targetCol || '').trim().toLowerCase();

  const computeWillGuard = (
    srcTIdx: number,
    existingCtxLower: string | undefined,
    needsGuardByExpr: boolean
  ): { willGuard: boolean; effectiveCond?: string } => {
    if (!needsGuardByExpr) return { willGuard: false };
    const consumerIndices = [srcTIdx, currentTargetIdx];
    if (existingCtxLower) {
      const existingRefs = idx.refsByVarLower.get(existingCtxLower) || [];
      existingRefs.forEach((r) => consumerIndices.push(r.targetIdx));
    }
    const { cond, hasUnbalanced } = computeEffectiveGuardCondition(dsl, consumerIndices);
    if (hasUnbalanced || !cond) return { willGuard: false };
    return { willGuard: true, effectiveCond: cond };
  };

  dsl.targets.forEach((tgt, tIdx) => {
    if (tIdx === currentTargetIdx) return;
    if (tgt.rowExplode?.enabled) {
      excludedExplodeTables.push({ targetIdx: tIdx, table: tgt.table || `目标表 ${tIdx + 1}` });
      return;
    }

    const colMetas = (tgt.table && targetColsMap?.[tgt.table]) || [];
    const colMetaMap = new Map<string, ColumnMeta>();
    colMetas.forEach((c) => colMetaMap.set(c.name.toLowerCase(), c));

    const hasRc = hasActiveRouteCondition(tgt.routeCondition);
    const isEarlier = tIdx < currentTargetIdx;

    (tgt.fieldMappings || []).forEach((fm, fIdx) => {
      if (fm.mode !== 'EXPR' || !fm.expr) return;
      const colName = (fm.targetCol || '').trim();
      if (!colName) return;
      const meta = colMetaMap.get(colName.toLowerCase());
      const isTargetPk = Boolean(meta?.primaryKey);
      const dec = decodeFieldIntent(dsl, tIdx, fIdx, fm, providers, idx);

      // Skip consumers that already point to another table's $ctx (root owner is listed directly)
      if (dec.kind === 'SHARED_SPLIT_PK') {
        return;
      }

      if (dec.kind === 'ID_GEN') {
        const ctxLower = dec.backedByCtxVar?.toLowerCase();
        if (ctxLower && ctxLower === currentOwnedCtxLower) return;
        if (ctxLower) {
          if (seenCtxVars.has(ctxLower)) return;
          seenCtxVars.add(ctxLower);
        }
        const nameBonus =
          hintLower && (hintLower === colName.toLowerCase() || hintLower.endsWith('_id') || hintLower === 'id')
            ? 15
            : 0;
        const isSeqOrExposed =
          dec.genType === 'TABLE_SEQ' ||
          dec.genType === 'SEQ_NEXT' ||
          Boolean(dec.exposeForChildren);
        const guardInfo = computeWillGuard(tIdx, ctxLower, isSeqOrExposed);
        candidates.push({
          targetIdx: tIdx,
          fieldIdx: fIdx,
          table: tgt.table || `目标表 ${tIdx + 1}`,
          targetCol: colName,
          targetColComment: meta?.comment,
          isTargetPk,
          category: 'ID_GEN',
          summary: summarizeGenExpr(dec.genType, dec.seqCode, dec.seqTargetTable),
          rawExpr: fm.expr || '',
          ctxVarName: dec.backedByCtxVar,
          hasRouteCondition: hasRc,
          routeCondition: guardInfo.effectiveCond || (hasRc ? tgt.routeCondition : undefined),
          willRouteGuard: guardInfo.willGuard,
          priority: (isEarlier ? 120 : 70) + (isTargetPk ? 45 : 20) + nameBonus,
        });
        return;
      }

      if (dec.kind === 'RAW_EXPR') {
        const formulaText = (dec.expr || '').trim();
        if (!formulaText) return;
        // Skip expressions referencing explode-only or target-row-only ($tgt.) runtime variables
        if (/(\$explodeIdx|\$explodeCol)\b/.test(formulaText) || extractTargetColRefs(formulaText).length > 0) return;

        // Check if it's a direct custom $ctx var reference
        const directCtx = parseDirectCtxAccess(formulaText);
        if (directCtx && !directCtx.propCol) {
          const ctxDef = ctxMap.get(directCtx.varName.toLowerCase());
          if (!ctxDef || ctxDef.kind === 'LOOKUP') return;
          const ctxLower = ctxDef.name.toLowerCase();
          if (ctxLower === currentOwnedCtxLower) return;
          if (seenCtxVars.has(ctxLower)) return;
          seenCtxVars.add(ctxLower);
          const guardInfo = computeWillGuard(tIdx, ctxLower, isSeqConsumingExpr(ctxDef.expr));
          candidates.push({
            targetIdx: tIdx,
            fieldIdx: fIdx,
            table: tgt.table || `目标表 ${tIdx + 1}`,
            targetCol: colName,
            targetColComment: meta?.comment,
            isTargetPk,
            category: 'CTX_VAR',
            summary: `$ctx.${ctxDef.name}`,
            rawExpr: ctxDef.expr,
            ctxVarName: ctxDef.name,
            hasRouteCondition: hasRc,
            routeCondition: guardInfo.effectiveCond || (hasRc ? tgt.routeCondition : undefined),
            willRouteGuard: guardInfo.willGuard,
            priority: (isEarlier ? 55 : 25) + (isTargetPk ? 25 : 0),
          });
          return;
        }

        const ctxLower = dec.backedByCtxVar?.toLowerCase();
        if (ctxLower && ctxLower === currentOwnedCtxLower) return;
        if (ctxLower) {
          if (seenCtxVars.has(ctxLower)) return;
          seenCtxVars.add(ctxLower);
        }
        const seqConsuming = isSeqConsumingExpr(formulaText);
        const seqBonus = seqConsuming ? 20 : 0;
        const guardInfo = computeWillGuard(tIdx, ctxLower, seqConsuming);
        candidates.push({
          targetIdx: tIdx,
          fieldIdx: fIdx,
          table: tgt.table || `目标表 ${tIdx + 1}`,
          targetCol: colName,
          targetColComment: meta?.comment,
          isTargetPk,
          category: 'FORMULA',
          summary: summarizeFormulaExpr(formulaText),
          rawExpr: formulaText,
          ctxVarName: dec.backedByCtxVar,
          hasRouteCondition: hasRc,
          routeCondition: guardInfo.effectiveCond || (hasRc ? tgt.routeCondition : undefined),
          willRouteGuard: guardInfo.willGuard,
          priority: (isEarlier ? 45 : 20) + (isTargetPk ? 25 : 0) + seqBonus,
        });
      }
    });
  });

  candidates.sort(
    (a, b) => b.priority - a.priority || a.targetIdx - b.targetIdx || a.fieldIdx - b.fieldIdx
  );
  return { candidates, excludedExplodeTables };
}

function shouldGuardCtxVarExpr(
  dsl: MappingJobDsl,
  varNameLower: string,
  innerExpr: string,
  genType?: IdGenType
): boolean {
  if (isSeqConsumingExpr(innerExpr)) return true;
  const resolvedGenType = genType || parseGeneratorCall(innerExpr)?.genType;
  if (
    resolvedGenType &&
    dsl.idMappingOutput?.enabled &&
    dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${varNameLower}`
  ) {
    return true;
  }
  return false;
}

/**
 * Resolves the unwrapped inner expression of a contextVar safely during route-guard syncing.
 * Preserves user hand-written ternaries when they are NOT system-generated guards.
 */
function resolveInnerExprForSync(
  dsl: MappingJobDsl,
  cvName: string,
  cvExpr: string,
  consumerTargetIndices: number[],
  prevRouteCondition?: string
): { innerExpr: string; wasGuarded: boolean; gen?: ReturnType<typeof parseGeneratorCall> } {
  const directGen = parseGeneratorCall(cvExpr);
  if (directGen) {
    return { innerExpr: cvExpr, wasGuarded: false, gen: directGen };
  }
  const rawGuarded = unwrapRouteGuard(cvExpr);
  if (!rawGuarded) {
    return { innerExpr: cvExpr, wasGuarded: false };
  }
  const guardedGen = parseGeneratorCall(rawGuarded.expr);
  const matchesPrev = Boolean(prevRouteCondition && conditionsMatch(rawGuarded.cond, prevRouteCondition));
  const matchesConsumer = isGuardedExprValidForConsumers(dsl, rawGuarded, consumerTargetIndices);
  const isLegacyManagedPk = Boolean(/^_pk_/i.test(cvName) && guardedGen);

  if (rawGuarded.isSystemGuard || matchesPrev || matchesConsumer || isLegacyManagedPk) {
    return {
      innerExpr: rawGuarded.expr,
      wasGuarded: true,
      gen: guardedGen || undefined,
    };
  }
  // Not a system route guard (e.g. user hand-written ternary `AMT > 100 ? ... : nil`) — keep intact!
  return { innerExpr: cvExpr, wasGuarded: false };
}

/**
 * Synchronizes route guard for a single contextVar across all targets consuming it.
 * Returns `{ changed, guarded }`.
 */
function syncSingleCtxVarRouteGuard(
  dsl: MappingJobDsl,
  cv: { name: string; expr: string },
  refsByVarLower?: Map<string, CtxFieldRef[]>,
  overrideTargetIdx?: number,
  overrideRouteCondition?: string,
  prevRouteCondition?: string
): { changed: boolean; guarded: boolean } {
  const name = (cv.name || '').trim();
  if (!name) return { changed: false, guarded: false };
  const nameLower = name.toLowerCase();
  const refs = refsByVarLower ? refsByVarLower.get(nameLower) || [] : countCtxFieldRefs(dsl, nameLower);
  const consumerTargetIndices = collectConsumerTargetIndices(dsl, nameLower, refs);
  if (consumerTargetIndices.length === 0) return { changed: false, guarded: false };

  // Never touch lookup variables
  if (parseLookupCall(cv.expr)) return { changed: false, guarded: false };

  const { innerExpr, gen } = resolveInnerExprForSync(
    dsl,
    name,
    (cv.expr || '').trim(),
    consumerTargetIndices,
    prevRouteCondition
  );
  if (!shouldGuardCtxVarExpr(dsl, nameLower, innerExpr, gen?.genType)) {
    return { changed: false, guarded: false };
  }

  const { cond: effectiveGuard, hasUnbalanced } = computeEffectiveGuardCondition(
    dsl,
    consumerTargetIndices,
    overrideTargetIdx,
    overrideRouteCondition
  );
  if (hasUnbalanced) {
    // Route condition is currently being edited with unbalanced quotes/brackets — skip safely!
    return { changed: false, guarded: Boolean(unwrapRouteGuard(cv.expr)) };
  }

  const prevExpr = cv.expr;
  const candidateExpr = effectiveGuard ? wrapRouteGuard(effectiveGuard, innerExpr) : innerExpr;
  if (candidateExpr === prevExpr) {
    return { changed: false, guarded: Boolean(effectiveGuard) };
  }

  cv.expr = candidateExpr;
  if (effectiveGuard && dsl.contextVars) {
    const topoOk = reorderContextVarsTopologically(dsl.contextVars);
    if (!topoOk) {
      // Circular dependency detected — safely revert to previous valid expression without guard cycle
      cv.expr = prevExpr;
      return { changed: false, guarded: false };
    }
  }
  return { changed: true, guarded: Boolean(effectiveGuard) };
}

/**
 * Keeps route-condition guards on managed and legacy sequence/ID-map contextVars consumed by `targetIdx`
 * synchronized whenever the user edits that target's `routeCondition`.
 * - Skips safely when `nextRouteCondition` has unbalanced quotes/brackets (prevents keystroke corruption).
 * - Computes multi-consumer union `(c1) || (c2)` or removes guard when any consumer is unconditional.
 * - Topologically reorders `contextVars` if the guard references a later `$ctx` var; skips on cycle.
 */
export function syncRouteGuardForTarget(
  dsl: MappingJobDsl,
  targetIdx: number,
  nextRouteCondition?: string,
  prevRouteCondition?: string,
  ctxIndex?: DslCtxIndex
): boolean {
  if (!dsl.contextVars || dsl.contextVars.length === 0) return false;
  if (hasActiveRouteCondition(nextRouteCondition) && !isExpressionBalanced(nextRouteCondition!)) {
    return false;
  }

  const refsMap =
    ctxIndex && ctxIndex.dsl === dsl ? ctxIndex.refsByVarLower : buildRefsByVarLower(dsl);

  // Snapshot list so topological reordering during iteration never skips an element
  const varsSnapshot = [...dsl.contextVars];
  let anyChanged = false;

  for (const cv of varsSnapshot) {
    const name = (cv.name || '').trim();
    if (!name) continue;
    const nameLower = name.toLowerCase();
    const refs = refsMap.get(nameLower) || [];
    const consumerTargetIndices = collectConsumerTargetIndices(dsl, nameLower, refs);
    if (!consumerTargetIndices.includes(targetIdx)) continue;

    // Eligible: managed `_pk_*` / `_share_*`, OR legacy/custom vars that consume sequence / exposed ID_GEN
    const isManagedPrefix = /^_(pk|share)_/i.test(name);
    if (!isManagedPrefix) {
      const { innerExpr, gen } = resolveInnerExprForSync(
        dsl,
        name,
        (cv.expr || '').trim(),
        consumerTargetIndices,
        prevRouteCondition
      );
      if (!shouldGuardCtxVarExpr(dsl, nameLower, innerExpr, gen?.genType)) continue;
    }

    const res = syncSingleCtxVarRouteGuard(
      dsl,
      cv,
      refsMap,
      targetIdx,
      nextRouteCondition,
      prevRouteCondition
    );
    if (res.changed) anyChanged = true;
  }

  return anyChanged;
}

/**
 * Cleans up orphaned managed $ctx variables and dangling idMappingOutput pointers after deleting a target table or field row,
 * and re-synchronizes route guards for surviving $ctx variables whose consumer set shrank.
 */
export function cleanupManagedContextVarsAfterTargetRemoval(dsl: MappingJobDsl): void {
  if (!dsl.contextVars) return;
  gcUnusedManagedContextVars(dsl, []);
  if (dsl.idMappingOutput?.enabled && dsl.idMappingOutput.newKeyExpr) {
    const direct = parseDirectCtxAccess(dsl.idMappingOutput.newKeyExpr);
    if (direct && /^_(pk|share)_/i.test(direct.varName)) {
      const refs = countCtxFieldRefs(dsl, direct.varName.toLowerCase());
      if (refs.length === 0) {
        dsl.idMappingOutput.enabled = false;
        gcUnusedManagedContextVars(dsl, [direct.varName]);
      }
    }
  }
  if (dsl.contextVars.length > 0) {
    const refsMap = buildRefsByVarLower(dsl);
    for (const cv of [...dsl.contextVars]) {
      const nameLower = (cv.name || '').trim().toLowerCase();
      if (!nameLower) continue;
      const refs = refsMap.get(nameLower);
      if (!refs || refs.length === 0) continue;
      syncSingleCtxVarRouteGuard(dsl, cv, refsMap);
    }
  }
}

// =========================================================================
// 3. Forward Compiler: SourceIntent -> Mutated Standard MappingJobDsl
// =========================================================================

function allocateUniqueCtxName(dsl: MappingJobDsl, base: string): string {
  const used = new Set((dsl.contextVars || []).map((c) => (c.name || '').trim().toLowerCase()));
  let candidate = base;
  let seq = 2;
  while (used.has(candidate.toLowerCase())) {
    candidate = `${base}_${seq++}`;
  }
  return candidate;
}

function buildGenExpr(intent: Extract<SourceIntent, { kind: 'ID_GEN' }>, fallbackTable: string): string {
  if (intent.genType === 'TABLE_SEQ') {
    const code = (intent.seqCode || '').trim();
    if (intent.padWidth && intent.padWidth > 0) {
      return `tableSeq(${quoteSingle(code)}, ${intent.padWidth})`;
    }
    return `tableSeq(${quoteSingle(code)})`;
  }
  if (intent.genType === 'SEQ_NEXT') {
    return `seqNext(${quoteSingle((intent.seqTargetTable || fallbackTable || 'TARGET_TABLE').trim())})`;
  }
  if (intent.genType === 'SNOWFLAKE') return 'snowflake()';
  if (intent.genType === 'UUID7_32') return 'uuid7_32()';
  if (intent.genType === 'UUID7') return 'uuid7()';
  if (intent.genType === 'UUID32') return 'uuid32()';
  return 'uuid()';
}

function buildLookupRowCtxExpr(
  dbSide: 'TARGET' | 'SOURCE',
  table: string,
  schema: string | undefined,
  selectCols: string[],
  conditions: LookupCondition[],
  orderByCol?: string,
  orderDir?: 'ASC' | 'DESC'
): string {
  const fn = dbSide === 'TARGET' ? 'targetRow' : 'sourceRow';
  const cleanCols = Array.from(new Set(selectCols.filter(Boolean)));
  const selectPart = cleanCols.includes('*') ? '*' : cleanCols.join(', ');
  const fullTable = schema?.trim() ? `${schema.trim()}.${table.trim()}` : table.trim();
  const validConds = conditions.filter((c) => c.col?.trim() && c.val !== undefined && c.val !== '');
  const whereParts = validConds.map((c) => `${c.col.trim()} = ?`);
  const args = validConds.map((c) =>
    c.valType === 'SOURCE_COL' ? c.val.trim() : quoteSingle(c.val)
  );
  const guards = Array.from(
    new Set(
      validConds
        .filter((c) => c.valType === 'SOURCE_COL')
        .map((c) => `${c.val.trim()} != nil`)
    )
  );
  const orderSql = orderByCol?.trim() ? ` ORDER BY ${orderByCol.trim()} ${orderDir || 'DESC'}` : '';
  const sql = `SELECT ${selectPart} FROM ${fullTable}${whereParts.length ? ` WHERE ${whereParts.join(' AND ')}` : ''}${orderSql}`;
  const call = `${fn}(${quoteDouble(sql)}${args.length ? `, ${args.join(', ')}` : ''})`;
  return guards.length > 0 ? `${guards.join(' && ')} ? ${call} : nil` : call;
}

function buildCtxColAccessExpr(
  varName: string,
  propCol: string | undefined,
  defaultVal?: string,
  defaultValIsNumeric?: boolean
): string {
  const fb = formatFallbackLiteral(defaultVal, defaultValIsNumeric) ?? 'nil';
  if (!propCol) {
    return fb === 'nil' ? `$ctx.${varName}` : `coalesce($ctx.${varName}, ${fb})`;
  }
  return `$ctx.${varName} != nil ? $ctx.${varName}.${propCol} : ${fb}`;
}

function gcUnusedManagedContextVars(dsl: MappingJobDsl, candidateVarNames: string[]): void {
  if (!dsl.contextVars || dsl.contextVars.length === 0) return;
  const parsed = parseAllContextVars(dsl);
  const candidateSet = new Set(candidateVarNames.map((n) => n.toLowerCase()));
  dsl.contextVars = dsl.contextVars.filter((cv) => {
    const name = (cv.name || '').trim();
    if (!name) return true;
    const def = parsed.get(name.toLowerCase());
    // Never auto-delete user custom variables
    if (!def || def.kind === 'CUSTOM') return true;
    // Only GC variables that were touched OR follow managed naming convention and have zero refs
    const isManaged = candidateSet.has(name.toLowerCase()) || /^_(pk|lkp|src|share)_/i.test(name);
    if (!isManaged) return true;
    return isCtxVarReferencedAnywhere(dsl, name);
  });
}

/**
 * Switches a field mapping row's mode while safely detaching from any rich visual intent
 * (查新库 / 查老库 / 关联主表 / 共用主键 / 生成ID / 共享公式), cleaning up stale `expr`,
 * dangling `idMappingOutput` pointers, and orphaned managed `$ctx` variables (and re-syncing
 * route guards for surviving shared consumers).
 *
 * Non-rich transitions (`DIRECT <-> DICT <-> EXPR <-> CONST`) preserve user-typed values cleanly,
 * except clearing any dormant legacy rich lookup/id-gen/shared `expr` when entering `EXPR`.
 */
export function detachFieldFromRichIntent(
  dsl: MappingJobDsl,
  targetIdx: number,
  fieldIdx: number,
  nextMode: FieldMappingSpec['mode']
): DetachFieldModeOutcome {
  const target = dsl.targets?.[targetIdx];
  const fm = target?.fieldMappings?.[fieldIdx];
  if (!target || !fm) {
    return { detachedFromRichIntent: false };
  }

  const normalizedNext = nextMode === 'TRANSFORM' ? 'DIRECT' : nextMode || 'DIRECT';
  const prevIntent = decodeFieldIntent(dsl, targetIdx, fieldIdx, fm);
  const wasRich = isRichSourceIntent(prevIntent);

  if (!wasRich) {
    fm.mode = normalizedNext;
    if (normalizedNext === 'CONST') {
      fm.transforms = [];
    }
    if (normalizedNext === 'EXPR' && fm.expr?.trim()) {
      const dormantIntent = decodeFieldIntent(dsl, targetIdx, fieldIdx, fm);
      if (isRichSourceIntent(dormantIntent)) {
        const dormantCtx =
          'backedByCtxVar' in dormantIntent && dormantIntent.backedByCtxVar
            ? dormantIntent.backedByCtxVar
            : dormantIntent.kind === 'SHARED_SPLIT_PK' && dormantIntent.ctxVarName
              ? dormantIntent.ctxVarName
              : undefined;
        fm.expr = '';
        let disabledIdMappingOutput = false;
        if (
          dormantCtx &&
          (dormantIntent.kind === 'ID_GEN' || /^_(pk|share)_/i.test(dormantCtx)) &&
          countCtxFieldRefs(dsl, dormantCtx.toLowerCase()).length === 0 &&
          dsl.idMappingOutput?.enabled &&
          dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${dormantCtx.toLowerCase()}`
        ) {
          dsl.idMappingOutput.enabled = false;
          disabledIdMappingOutput = true;
        }
        const hadCtxBefore = Boolean(
          dormantCtx &&
            dsl.contextVars?.some((c) => c.name.trim().toLowerCase() === dormantCtx.toLowerCase())
        );
        gcUnusedManagedContextVars(dsl, dormantCtx ? [dormantCtx] : []);
        const stillHasCtxAfter = Boolean(
          dormantCtx &&
            dsl.contextVars?.some((c) => c.name.trim().toLowerCase() === dormantCtx.toLowerCase())
        );
        if (dormantCtx && stillHasCtxAfter && dsl.contextVars) {
          const survivingCv = dsl.contextVars.find(
            (c) => c.name.trim().toLowerCase() === dormantCtx.toLowerCase()
          );
          if (survivingCv) {
            syncSingleCtxVarRouteGuard(dsl, survivingCv);
          }
        }
        return {
          detachedFromRichIntent: true,
          gcClearedCtxVar: hadCtxBefore && !stillHasCtxAfter ? dormantCtx : undefined,
          disabledIdMappingOutput,
        };
      }
    }
    return { detachedFromRichIntent: false };
  }

  const prevBackedCtx =
    'backedByCtxVar' in prevIntent && prevIntent.backedByCtxVar
      ? prevIntent.backedByCtxVar
      : prevIntent.kind === 'SHARED_SPLIT_PK' && prevIntent.ctxVarName
        ? prevIntent.ctxVarName
        : undefined;

  fm.mode = normalizedNext;
  if (normalizedNext === 'EXPR') {
    fm.expr = '';
    fm.sourceCol = undefined;
    fm.constVal = undefined;
  } else if (normalizedNext === 'CONST') {
    fm.expr = undefined;
    fm.transforms = [];
  } else {
    // DIRECT / DICT: clear stale rich expr, keep sourceCol if any
    fm.expr = undefined;
  }

  let disabledIdMappingOutput = false;
  if (
    prevBackedCtx &&
    (prevIntent.kind === 'ID_GEN' || /^_(pk|share)_/i.test(prevBackedCtx)) &&
    countCtxFieldRefs(dsl, prevBackedCtx.toLowerCase()).length === 0 &&
    dsl.idMappingOutput?.enabled &&
    dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${prevBackedCtx.toLowerCase()}`
  ) {
    dsl.idMappingOutput.enabled = false;
    disabledIdMappingOutput = true;
  }

  const hadCtxBefore = Boolean(
    prevBackedCtx &&
      dsl.contextVars?.some((c) => c.name.trim().toLowerCase() === prevBackedCtx.toLowerCase())
  );
  gcUnusedManagedContextVars(dsl, prevBackedCtx ? [prevBackedCtx] : []);
  const stillHasCtxAfter = Boolean(
    prevBackedCtx &&
      dsl.contextVars?.some((c) => c.name.trim().toLowerCase() === prevBackedCtx.toLowerCase())
  );

  if (prevBackedCtx && stillHasCtxAfter && dsl.contextVars) {
    const survivingCv = dsl.contextVars.find(
      (c) => c.name.trim().toLowerCase() === prevBackedCtx.toLowerCase()
    );
    if (survivingCv) {
      syncSingleCtxVarRouteGuard(dsl, survivingCv);
    }
  }

  return {
    detachedFromRichIntent: true,
    gcClearedCtxVar: hadCtxBefore && !stillHasCtxAfter ? prevBackedCtx : undefined,
    disabledIdMappingOutput,
  };
}

/**
 * Compiles a visual SourceIntent into the target FieldMappingSpec and updates
 * managed contextVars / idMappingOutput / pkStrategy / dependsOn in-place on `dsl`.
 */
export function applyFieldIntent(
  dsl: MappingJobDsl,
  targetIdx: number,
  fieldIdx: number,
  intent: SourceIntent,
  opts: ApplyFieldIntentOptions = {}
): ApplyFieldIntentOutcome {
  const target = dsl.targets?.[targetIdx];
  const fm = target?.fieldMappings?.[fieldIdx];
  if (!target || !fm) return {};
  if (!dsl.contextVars) dsl.contextVars = [];

  const outcome: ApplyFieldIntentOutcome = {};
  const prevIntent = decodeFieldIntent(dsl, targetIdx, fieldIdx, fm);
  const prevBackedCtx =
    'backedByCtxVar' in prevIntent && prevIntent.backedByCtxVar
      ? prevIntent.backedByCtxVar
      : prevIntent.kind === 'SHARED_SPLIT_PK' && prevIntent.ctxVarName
        ? prevIntent.ctxVarName
        : undefined;
  const gcCandidates: string[] = prevBackedCtx ? [prevBackedCtx] : [];

  const finalizeCleanupAndGuardSync = () => {
    if (
      prevIntent.kind === 'ID_GEN' &&
      prevBackedCtx &&
      intent.kind !== 'ID_GEN' &&
      countCtxFieldRefs(dsl, prevBackedCtx.toLowerCase()).length === 0 &&
      dsl.idMappingOutput?.enabled &&
      dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${prevBackedCtx.toLowerCase()}`
    ) {
      dsl.idMappingOutput.enabled = false;
    }

    gcUnusedManagedContextVars(dsl, gcCandidates);

    // If this field unbound from a shared $ctx var that still has surviving consumers,
    // re-sync its route guard (e.g. restoring a single-table guard after an unconditional consumer left).
    if (
      prevBackedCtx &&
      outcome.mergedIntoCtxVar?.toLowerCase() !== prevBackedCtx.toLowerCase() &&
      dsl.contextVars
    ) {
      const survivingPrevCv = dsl.contextVars.find(
        (c) => c.name.trim().toLowerCase() === prevBackedCtx.toLowerCase()
      );
      if (survivingPrevCv) {
        syncSingleCtxVarRouteGuard(dsl, survivingPrevCv);
      }
    }
  };

  const maybeAddDependsOn = () => {
    const depCode = opts.addDependsOnJobCode?.trim();
    if (!depCode) return;
    if (opts.currentJobCode && depCode.toLowerCase() === opts.currentJobCode.trim().toLowerCase()) return;
    if (!dsl.dependsOn) dsl.dependsOn = [];
    if (!dsl.dependsOn.some((c) => c.trim().toLowerCase() === depCode.toLowerCase())) {
      dsl.dependsOn.push(depCode);
      outcome.addedDependsOn = depCode;
    }
  };

  if (intent.kind === 'UNMAPPED') {
    fm.mode = 'DIRECT';
    fm.sourceCol = undefined;
    fm.expr = undefined;
    fm.constVal = undefined;
    fm.dictCode = undefined;
  } else if (intent.kind === 'DIRECT') {
    if (fm.mode === 'DICT') {
      fm.sourceCol = intent.sourceCol || undefined;
      fm.expr = undefined;
      fm.constVal = undefined;
    } else {
      fm.mode = 'DIRECT';
      fm.sourceCol = intent.sourceCol || undefined;
      fm.expr = undefined;
      fm.constVal = undefined;
    }
  } else if (intent.kind === 'CONST') {
    fm.mode = 'CONST';
    fm.constVal = intent.constVal;
    fm.sourceCol = undefined;
    fm.expr = undefined;
    fm.dictCode = undefined;
    fm.transforms = [];
  } else if (intent.kind === 'TARGET_DERIVE') {
    fm.mode = 'EXPR';
    fm.expr = buildTargetDeriveExpr(intent);
    fm.sourceCol = undefined;
    fm.constVal = undefined;
    fm.dictCode = undefined;
  } else if (intent.kind === 'RAW_EXPR') {
    const prevSharedFormulaCtx =
      prevIntent.kind === 'RAW_EXPR' && prevIntent.backedByCtxVar ? prevIntent.backedByCtxVar : undefined;
    const prevPeers = prevSharedFormulaCtx
      ? countCtxFieldRefs(dsl, prevSharedFormulaCtx.toLowerCase(), targetIdx, fieldIdx)
      : [];
    const scope = opts.sharedEditScope || 'SELF_ONLY';

    if (prevSharedFormulaCtx && prevPeers.length > 0 && scope === 'ALL_SHARED' && intent.expr.trim()) {
      const existingCv = dsl.contextVars.find(
        (c) => c.name.trim().toLowerCase() === prevSharedFormulaCtx.toLowerCase()
      );
      const canonicalName = existingCv ? existingCv.name.trim() : prevSharedFormulaCtx;
      fm.mode = 'EXPR';
      fm.expr = `$ctx.${canonicalName}`;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
      if (existingCv) {
        const nextRaw = intent.expr.trim();
        existingCv.expr = nextRaw;
        const guardRes = syncSingleCtxVarRouteGuard(dsl, existingCv);
        if (guardRes.guarded) outcome.routeGuarded = true;
      }
      outcome.mergedIntoCtxVar = canonicalName;
      outcome.sharedFormulaUpdatedAll = true;
    } else {
      if (prevSharedFormulaCtx && prevPeers.length > 0 && scope === 'SELF_ONLY') {
        outcome.splitFromSharedCtx = true;
      }
      fm.mode = 'EXPR';
      fm.expr = intent.expr;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
    }
  } else if (intent.kind === 'PARENT_PK') {
    const keyExpr = intent.trimKey ? `trim(${intent.localCol.trim()})` : intent.localCol.trim();
    const call = `idLookup(${quoteSingle(intent.domain.trim())}, ${keyExpr})`;
    const fb = formatFallbackLiteral(intent.defaultVal, intent.defaultValIsNumeric);
    fm.mode = 'EXPR';
    fm.expr = fb !== undefined ? `coalesce(${call}, ${fb})` : call;
    fm.sourceCol = undefined;
    fm.constVal = undefined;
    fm.dictCode = undefined;
    maybeAddDependsOn();
  } else if (intent.kind === 'SHARED_SPLIT_PK') {
    // Reuse ANY sibling non-exploded target's ID_GEN / RAW_EXPR / $ctx field via row-level $ctx
    const resolveCanonicalCtxName = (rawName?: string): string | undefined => {
      const trimmed = rawName?.trim();
      if (!trimmed) return undefined;
      const hit = dsl.contextVars.find(
        (c) => c.name.trim().toLowerCase() === trimmed.toLowerCase()
      );
      return hit ? hit.name.trim() : undefined;
    };

    let varName = resolveCanonicalCtxName(intent.ctxVarName);
    const hasExistingCtx = Boolean(varName);

    if (!hasExistingCtx) {
      const srcTIdx =
        typeof intent.primaryTargetIdx === 'number' &&
        intent.primaryTargetIdx >= 0 &&
        intent.primaryTargetIdx < dsl.targets.length
          ? intent.primaryTargetIdx
          : 0;
      const srcTarget = dsl.targets[srcTIdx];
      if (srcTarget && !srcTarget.rowExplode?.enabled) {
        let srcFIdx =
          typeof intent.primaryFieldIdx === 'number' &&
          intent.primaryFieldIdx >= 0 &&
          intent.primaryFieldIdx < srcTarget.fieldMappings.length
            ? intent.primaryFieldIdx
            : -1;
        if (srcFIdx < 0 && intent.primaryTargetCol) {
          srcFIdx = srcTarget.fieldMappings.findIndex(
            (f) => f.targetCol?.toLowerCase() === intent.primaryTargetCol!.toLowerCase()
          );
        }
        if (srcFIdx < 0) {
          srcFIdx = srcTarget.fieldMappings.findIndex((f, i) => {
            const dec = decodeFieldIntent(dsl, srcTIdx, i, f);
            return dec.kind === 'ID_GEN';
          });
        }

        if (srcFIdx >= 0) {
          const srcFm = srcTarget.fieldMappings[srcFIdx];
          const srcDec = decodeFieldIntent(dsl, srcTIdx, srcFIdx, srcFm);

          if (srcDec.kind === 'ID_GEN') {
            if (srcDec.backedByCtxVar) {
              varName = resolveCanonicalCtxName(srcDec.backedByCtxVar) || srcDec.backedByCtxVar;
            } else {
              varName = allocateUniqueCtxName(dsl, `_pk_${sanitizeVarPart(srcTarget.table)}`);
              const rawGen = buildGenExpr(srcDec, srcTarget.table);
              dsl.contextVars.push({ name: varName, expr: rawGen });
              srcFm.mode = 'EXPR';
              srcFm.expr = `$ctx.${varName}`;
              if (srcTarget.pkStrategy?.mode === 'KEEP_SOURCE') {
                srcTarget.pkStrategy.mode = 'EXPR';
              }
            }
          } else if (srcDec.kind === 'SHARED_SPLIT_PK' && srcDec.ctxVarName) {
            // Penetrating share: reuse the underlying root $ctx var directly (with canonical case)
            varName = resolveCanonicalCtxName(srcDec.ctxVarName) || srcDec.ctxVarName;
          } else if (srcDec.kind === 'RAW_EXPR' && srcDec.expr.trim()) {
            const directCtx = parseDirectCtxAccess(srcDec.expr.trim());
            if (directCtx && !directCtx.propCol) {
              varName = resolveCanonicalCtxName(directCtx.varName) || directCtx.varName;
            } else if (srcDec.backedByCtxVar) {
              varName = resolveCanonicalCtxName(srcDec.backedByCtxVar) || srcDec.backedByCtxVar;
            } else {
              varName = allocateUniqueCtxName(
                dsl,
                `_share_${sanitizeVarPart(srcTarget.table)}_${sanitizeVarPart(srcFm.targetCol)}`
              );
              const rawFormula = srcDec.expr.trim();
              dsl.contextVars.push({ name: varName, expr: rawFormula });
              srcFm.mode = 'EXPR';
              srcFm.expr = `$ctx.${varName}`;
              if (
                srcTarget.pkStrategy?.mode === 'KEEP_SOURCE' &&
                (intent.isPkShare || (srcFm.targetCol || '').trim().toLowerCase() === 'id')
              ) {
                srcTarget.pkStrategy.mode = 'EXPR';
              }
            }
          }
        }
      }
    }

    varName = varName || '_pk_primary';
    fm.mode = 'EXPR';
    fm.expr = `$ctx.${varName}`;
    fm.sourceCol = undefined;
    fm.constVal = undefined;
    fm.dictCode = undefined;
    outcome.mergedIntoCtxVar = varName;

    // Synchronize route guard across ALL consumers (handles newly hoisted & legacy existing $ctx vars,
    // multi-consumer union/unconditional rules, and topological ordering)
    const targetCv = dsl.contextVars.find(
      (c) => c.name.trim().toLowerCase() === varName!.toLowerCase()
    );
    if (targetCv) {
      const guardRes = syncSingleCtxVarRouteGuard(dsl, targetCv);
      if (guardRes.guarded) {
        outcome.routeGuarded = true;
      }
    }

    if (opts.isTargetPkCol && target.pkStrategy?.mode === 'KEEP_SOURCE') {
      target.pkStrategy.mode = 'EXPR';
      outcome.autoSyncedPkStrategy = true;
    }
  } else if (intent.kind === 'ID_GEN') {
    const rawGenExpr = buildGenExpr(intent, target.table);
    const keepCtxVar = prevBackedCtx;
    const isRowExplodeTarget = Boolean(target.rowExplode?.enabled);
    const effectiveExpose = isRowExplodeTarget ? false : intent.exposeForChildren;
    const otherRefsOnPrev = keepCtxVar ? countCtxFieldRefs(dsl, keepCtxVar.toLowerCase(), targetIdx, fieldIdx) : [];
    const needHoist = !isRowExplodeTarget && (effectiveExpose || otherRefsOnPrev.length > 0);

    if (needHoist) {
      let varName = keepCtxVar;
      let targetCv: { name: string; expr: string } | undefined;
      if (varName) {
        const existingCv = dsl.contextVars.find((c) => c.name.trim().toLowerCase() === varName!.toLowerCase());
        if (existingCv) {
          varName = existingCv.name.trim();
          existingCv.expr = rawGenExpr;
          targetCv = existingCv;
        } else {
          targetCv = { name: varName, expr: rawGenExpr };
          dsl.contextVars.push(targetCv);
        }
      } else {
        varName = allocateUniqueCtxName(dsl, `_pk_${sanitizeVarPart(target.table)}`);
        targetCv = { name: varName, expr: rawGenExpr };
        dsl.contextVars.push(targetCv);
      }
      fm.mode = 'EXPR';
      fm.expr = `$ctx.${varName}`;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
      outcome.mergedIntoCtxVar = varName;

      if (effectiveExpose) {
        const rawOld = (intent.oldKeyCol || opts.defaultSourcePkCol || 'ID').trim();
        const oldExpr = intent.trimOldKey && !rawOld.toLowerCase().startsWith('trim(') ? `trim(${rawOld})` : rawOld;
        const domain =
          intent.domain?.trim() ||
          dsl.idMappingOutput?.domain?.trim() ||
          `MAP_${sanitizeVarPart(target.table).toUpperCase()}`;
        dsl.idMappingOutput = {
          enabled: true,
          domain,
          oldKeyExpr: oldExpr,
          newKeyExpr: `$ctx.${varName}`,
        };
      } else if (
        dsl.idMappingOutput?.enabled &&
        dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${varName.toLowerCase()}`
      ) {
        dsl.idMappingOutput.enabled = false;
      }

      // Sync route guard AFTER idMappingOutput is updated so SNOWFLAKE/UUID7/UUID7_32/UUID/UUID32 with idMappingOutput also get guarded
      const guardRes = syncSingleCtxVarRouteGuard(dsl, targetCv);
      if (guardRes.guarded) {
        outcome.routeGuarded = true;
      }
    } else {
      // No sharing and no idMappingOutput needed (or rowExplode target) -> direct per-row field expression
      if (
        keepCtxVar &&
        dsl.idMappingOutput?.enabled &&
        dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${keepCtxVar.toLowerCase()}`
      ) {
        dsl.idMappingOutput.enabled = false;
      }
      fm.mode = 'EXPR';
      fm.expr = rawGenExpr;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
    }

    if (opts.isTargetPkCol && target.pkStrategy?.mode === 'KEEP_SOURCE') {
      target.pkStrategy.mode = 'EXPR';
      outcome.autoSyncedPkStrategy = true;
    }
  } else if (intent.kind === 'TARGET_LOOKUP' || intent.kind === 'SOURCE_LOOKUP') {
    const isTarget = intent.kind === 'TARGET_LOOKUP';
    const dbSide: 'TARGET' | 'SOURCE' = isTarget ? 'TARGET' : 'SOURCE';
    const defaultSideSchema = isTarget ? opts.targetSchema?.trim() : opts.sourceSchema?.trim();
    const effSchema = intent.schema?.trim() || defaultSideSchema;
    const validConds = (intent.conditions || []).filter((c) => c.col?.trim() && c.val !== undefined && c.val !== '');
    const sig = lookupSignature(intent.kind, intent.table, validConds, intent.orderByCol, intent.orderDir, effSchema);

    const scope = opts.sharedEditScope || 'SELF_ONLY';
    const prevPeers = prevBackedCtx ? countCtxFieldRefs(dsl, prevBackedCtx.toLowerCase(), targetIdx, fieldIdx) : [];

    // CRITICAL: Lookups whose conditions reference `$tgt.<COL>` MUST NEVER be hoisted into `$ctx`
    // (because `$ctx` evaluates before target columns). Always emit direct `targetSql` / `sourceSql` on `fm.expr`!
    const hasTargetColCond = validConds.some((c) => c.valType === 'TARGET_COL');
    if (hasTargetColCond) {
      if (prevBackedCtx && prevPeers.length > 0) {
        outcome.splitFromSharedCtx = true;
      }
      const fn = isTarget ? 'targetSql' : 'sourceSql';
      const fullTable = effSchema ? `${effSchema}.${intent.table.trim()}` : intent.table.trim();
      const whereParts = validConds.map((c) => `${c.col.trim()} = ?`);
      const args = validConds.map((c) =>
        c.valType === 'TARGET_COL'
          ? `$tgt.${c.val.trim()}`
          : c.valType === 'SOURCE_COL'
            ? c.val.trim()
            : quoteSingle(c.val)
      );
      const orderSql = intent.orderByCol?.trim()
        ? ` ORDER BY ${intent.orderByCol.trim()} ${intent.orderDir || 'DESC'}`
        : '';
      const sql = `SELECT ${intent.returnCol.trim()} FROM ${fullTable}${whereParts.length ? ` WHERE ${whereParts.join(' AND ')}` : ''}${orderSql}`;
      const call = `${fn}(${quoteDouble(sql)}${args.length ? `, ${args.join(', ')}` : ''})`;
      const guards = Array.from(
        new Set(
          validConds
            .filter((c) => c.valType === 'SOURCE_COL' || c.valType === 'TARGET_COL')
            .map((c) => `${c.valType === 'TARGET_COL' ? `$tgt.${c.val.trim()}` : c.val.trim()} != nil`)
        )
      );
      const guarded = guards.length > 0 ? `${guards.join(' && ')} ? ${call} : nil` : call;
      const fb = formatFallbackLiteral(intent.defaultVal, intent.defaultValIsNumeric);
      fm.mode = 'EXPR';
      fm.expr = fb !== undefined ? `coalesce(${guarded}, ${fb})` : guarded;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
      if (isTarget) maybeAddDependsOn();
      finalizeCleanupAndGuardSync();
      return outcome;
    }

    // Case 1: User explicitly chose ALL_SHARED when editing a shared $ctx lookup -> update existing $ctx in place!
    if (prevBackedCtx && prevPeers.length > 0 && scope === 'ALL_SHARED') {
      const existingCv = dsl.contextVars.find((c) => c.name.trim().toLowerCase() === prevBackedCtx.toLowerCase());
      const existingParsed = existingCv ? parseLookupCall(existingCv.expr) : null;
      const keepWildcard = Boolean(existingParsed?.simple?.selectCols.includes('*'));
      const peerCols = new Set<string>(keepWildcard ? ['*'] : [intent.returnCol]);
      if (!keepWildcard) {
        prevPeers.forEach((p) => {
          const peerFm = dsl.targets[p.targetIdx]?.fieldMappings[p.fieldIdx];
          if (peerFm?.expr) {
            const acc = parseFieldCtxAccess(peerFm.expr);
            if (acc?.propCol) peerCols.add(acc.propCol);
            collectCtxPropRefsFromExpr(peerFm.expr, prevBackedCtx, peerCols);
          }
        });
        for (const t of dsl.targets || []) {
          if (t.routeCondition) {
            collectCtxPropRefsFromExpr(t.routeCondition, prevBackedCtx, peerCols);
          }
        }
        if (dsl.idMappingOutput?.enabled) {
          if (dsl.idMappingOutput.oldKeyExpr) {
            collectCtxPropRefsFromExpr(dsl.idMappingOutput.oldKeyExpr, prevBackedCtx, peerCols);
          }
          if (dsl.idMappingOutput.newKeyExpr) {
            collectCtxPropRefsFromExpr(dsl.idMappingOutput.newKeyExpr, prevBackedCtx, peerCols);
          }
        }
        for (const cv of dsl.contextVars || []) {
          if (cv.name.trim().toLowerCase() === prevBackedCtx.toLowerCase()) continue;
          if (cv.expr) {
            collectCtxPropRefsFromExpr(cv.expr, prevBackedCtx, peerCols);
          }
        }
      }
      if (existingCv) {
        existingCv.expr = buildLookupRowCtxExpr(
          dbSide,
          intent.table,
          effSchema,
          Array.from(peerCols),
          validConds,
          intent.orderByCol,
          intent.orderDir
        );
      }
      fm.mode = 'EXPR';
      fm.expr = buildCtxColAccessExpr(prevBackedCtx, intent.returnCol, intent.defaultVal, intent.defaultValIsNumeric);
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
      outcome.mergedIntoCtxVar = prevBackedCtx;
      if (isTarget) maybeAddDependsOn();
      finalizeCleanupAndGuardSync();
      return outcome;
    }

    if (prevBackedCtx && prevPeers.length > 0 && scope === 'SELF_ONLY') {
      outcome.splitFromSharedCtx = true;
    }

    // Case 2: Check if another $ctx lookup in the task already has the EXACT same signature -> merge into it!
    const parsedCtx = parseAllContextVars(dsl);
    let matchedCtxDef: ParsedCtxDef | null = null;
    for (const def of parsedCtx.values()) {
      if (def.kind !== 'LOOKUP' || !def.lookup?.simple || !def.lookup.isRowMode) continue;
      if (def.lookup.dbSide !== dbSide) continue;
      const defSig = lookupSignature(
        intent.kind,
        def.lookup.simple.table,
        def.lookup.simple.conditions,
        def.lookup.simple.orderByCol,
        def.lookup.simple.orderDir,
        def.lookup.simple.schema || defaultSideSchema
      );
      if (defSig === sig) {
        matchedCtxDef = def;
        break;
      }
    }

    if (matchedCtxDef && matchedCtxDef.lookup?.simple) {
      const cols = new Set<string>(matchedCtxDef.lookup.simple.selectCols);
      if (!cols.has('*')) cols.add(intent.returnCol);
      const targetCv = dsl.contextVars[matchedCtxDef.index];
      if (targetCv) {
        targetCv.expr = buildLookupRowCtxExpr(
          dbSide,
          intent.table,
          matchedCtxDef.lookup.simple.schema || effSchema,
          Array.from(cols),
          validConds,
          intent.orderByCol,
          intent.orderDir
        );
      }
      fm.mode = 'EXPR';
      fm.expr = buildCtxColAccessExpr(matchedCtxDef.name, intent.returnCol, intent.defaultVal, intent.defaultValIsNumeric);
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
      if (prevBackedCtx && matchedCtxDef.name.toLowerCase() === prevBackedCtx.toLowerCase()) {
        outcome.splitFromSharedCtx = undefined;
      }
      outcome.mergedIntoCtxVar = matchedCtxDef.name;
      if (isTarget) maybeAddDependsOn();
      finalizeCleanupAndGuardSync();
      return outcome;
    }

    // Case 3: Check if another direct field (dbLookup / sourceSql) has the EXACT same signature -> promote both into 1 shared $ctx!
    let matchingDirectPeer: { targetIdx: number; fieldIdx: number; intent: Extract<SourceIntent, { kind: 'TARGET_LOOKUP' | 'SOURCE_LOOKUP' }> } | null = null;
    for (let tIdx = 0; tIdx < dsl.targets.length; tIdx++) {
      const t = dsl.targets[tIdx];
      for (let fIdx = 0; fIdx < t.fieldMappings.length; fIdx++) {
        if (tIdx === targetIdx && fIdx === fieldIdx) continue;
        const dec = decodeFieldIntent(dsl, tIdx, fIdx, t.fieldMappings[fIdx]);
        if (dec.kind === intent.kind && !dec.backedByCtxVar) {
          const peerSig = lookupSignature(
            dec.kind,
            dec.table,
            dec.conditions,
            dec.orderByCol,
            dec.orderDir,
            dec.schema || defaultSideSchema
          );
          if (peerSig === sig) {
            matchingDirectPeer = { targetIdx: tIdx, fieldIdx: fIdx, intent: dec };
            break;
          }
        }
      }
      if (matchingDirectPeer) break;
    }

    if (matchingDirectPeer) {
      const prefix = isTarget ? '_lkp_' : '_src_';
      const varName = allocateUniqueCtxName(dsl, `${prefix}${sanitizeVarPart(intent.table)}`);
      const cols = Array.from(new Set([matchingDirectPeer.intent.returnCol, intent.returnCol]));
      dsl.contextVars.push({
        name: varName,
        expr: buildLookupRowCtxExpr(dbSide, intent.table, effSchema, cols, validConds, intent.orderByCol, intent.orderDir),
      });
      const peerFm = dsl.targets[matchingDirectPeer.targetIdx].fieldMappings[matchingDirectPeer.fieldIdx];
      peerFm.mode = 'EXPR';
      peerFm.expr = buildCtxColAccessExpr(
        varName,
        matchingDirectPeer.intent.returnCol,
        matchingDirectPeer.intent.defaultVal,
        matchingDirectPeer.intent.defaultValIsNumeric
      );
      fm.mode = 'EXPR';
      fm.expr = buildCtxColAccessExpr(varName, intent.returnCol, intent.defaultVal, intent.defaultValIsNumeric);
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
      outcome.mergedIntoCtxVar = varName;
      if (isTarget) maybeAddDependsOn();
      finalizeCleanupAndGuardSync();
      return outcome;
    }

    // Case 4: Single-column standalone query
    const canUseDbLookup =
      isTarget &&
      validConds.length === 1 &&
      !intent.orderByCol?.trim();
    const canUseDirectSourceSql = !isTarget;

    if (canUseDbLookup) {
      const c0 = validConds[0];
      const keyArg = c0.valType === 'SOURCE_COL' ? c0.val.trim() : quoteSingle(c0.val);
      const tableArg = intent.schema?.trim()
        ? `${intent.schema.trim()}.${intent.table.trim()}`
        : intent.table.trim();
      const args = [quoteSingle(tableArg), quoteSingle(c0.col.trim()), keyArg, quoteSingle(intent.returnCol.trim())];
      const fb = formatFallbackLiteral(intent.defaultVal, intent.defaultValIsNumeric);
      if (fb !== undefined) {
        args.push(fb);
      }
      fm.mode = 'EXPR';
      fm.expr = `dbLookup(${args.join(', ')})`;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
    } else if (canUseDirectSourceSql && (!prevBackedCtx || prevPeers.length > 0)) {
      const fullTable = effSchema ? `${effSchema}.${intent.table.trim()}` : intent.table.trim();
      const whereParts = validConds.map((c) => `${c.col.trim()} = ?`);
      const args = validConds.map((c) => (c.valType === 'SOURCE_COL' ? c.val.trim() : quoteSingle(c.val)));
      const orderSql = intent.orderByCol?.trim() ? ` ORDER BY ${intent.orderByCol.trim()} ${intent.orderDir || 'DESC'}` : '';
      const sql = `SELECT ${intent.returnCol.trim()} FROM ${fullTable}${whereParts.length ? ` WHERE ${whereParts.join(' AND ')}` : ''}${orderSql}`;
      const call = `sourceSql(${quoteDouble(sql)}${args.length ? `, ${args.join(', ')}` : ''})`;
      const guards = Array.from(
        new Set(validConds.filter((c) => c.valType === 'SOURCE_COL').map((c) => `${c.val.trim()} != nil`))
      );
      const guarded = guards.length > 0 ? `${guards.join(' && ')} ? ${call} : nil` : call;
      const fb = formatFallbackLiteral(intent.defaultVal, intent.defaultValIsNumeric);
      fm.mode = 'EXPR';
      fm.expr = fb !== undefined ? `coalesce(${guarded}, ${fb})` : guarded;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
    } else {
      // Use $ctx targetRow/sourceRow (reuse old varName if this field was its sole owner!)
      const reuseOldVar = prevBackedCtx && prevPeers.length === 0 ? prevBackedCtx : undefined;
      const varName =
        reuseOldVar || allocateUniqueCtxName(dsl, `${isTarget ? '_lkp_' : '_src_'}${sanitizeVarPart(intent.table)}`);
      const rowExpr = buildLookupRowCtxExpr(
        dbSide,
        intent.table,
        effSchema,
        [intent.returnCol],
        validConds,
        intent.orderByCol,
        intent.orderDir
      );
      const existingCv = dsl.contextVars.find((c) => c.name.trim().toLowerCase() === varName.toLowerCase());
      if (existingCv) {
        existingCv.expr = rowExpr;
      } else {
        dsl.contextVars.push({ name: varName, expr: rowExpr });
      }
      fm.mode = 'EXPR';
      fm.expr = buildCtxColAccessExpr(varName, intent.returnCol, intent.defaultVal, intent.defaultValIsNumeric);
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
      outcome.mergedIntoCtxVar = varName;
    }
    if (isTarget) maybeAddDependsOn();
  } else if (intent.kind === 'TARGET_LOOKUP_SQL' || intent.kind === 'SOURCE_LOOKUP_SQL') {
    const isTarget = intent.kind === 'TARGET_LOOKUP_SQL';
    const args = (intent.args || []).map((a) => a.trim()).filter(Boolean);
    const hasTargetColRef =
      args.some((a) => extractTargetColRefs(a).length > 0) ||
      extractTargetColRefs(intent.sql).length > 0;
    const scope = opts.sharedEditScope || 'SELF_ONLY';
    const prevPeers = prevBackedCtx ? countCtxFieldRefs(dsl, prevBackedCtx.toLowerCase(), targetIdx, fieldIdx) : [];

    if (!hasTargetColRef && (intent.isRowMode || prevBackedCtx)) {
      const fn = isTarget
        ? (intent.isRowMode ? 'targetRow' : 'targetSql')
        : (intent.isRowMode ? 'sourceRow' : 'sourceSql');
      const call = `${fn}(${quoteDouble(intent.sql.trim())}${args.length ? `, ${args.join(', ')}` : ''})`;
      const canUpdateInPlace = prevBackedCtx && (prevPeers.length === 0 || scope === 'ALL_SHARED');
      const varName = canUpdateInPlace
        ? prevBackedCtx
        : allocateUniqueCtxName(dsl, `${isTarget ? '_lkp_' : '_src_'}${sanitizeVarPart(intent.tableHint || 'sql')}`);
      if (prevBackedCtx && prevPeers.length > 0 && scope === 'SELF_ONLY') {
        outcome.splitFromSharedCtx = true;
      }
      const existingCv = dsl.contextVars.find((c) => c.name.trim().toLowerCase() === varName.toLowerCase());
      if (existingCv) {
        existingCv.expr = call;
      } else {
        dsl.contextVars.push({ name: varName, expr: call });
      }
      fm.mode = 'EXPR';
      fm.expr = buildCtxColAccessExpr(
        varName,
        intent.isRowMode ? intent.returnCol : undefined,
        intent.defaultVal,
        intent.defaultValIsNumeric
      );
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
      outcome.mergedIntoCtxVar = varName;
    } else {
      if (hasTargetColRef && prevBackedCtx && prevPeers.length > 0) {
        outcome.splitFromSharedCtx = true;
      }
      const fn = isTarget ? 'targetSql' : 'sourceSql';
      const call = `${fn}(${quoteDouble(intent.sql.trim())}${args.length ? `, ${args.join(', ')}` : ''})`;
      const fb = formatFallbackLiteral(intent.defaultVal, intent.defaultValIsNumeric);
      fm.mode = 'EXPR';
      fm.expr = fb !== undefined ? `coalesce(${call}, ${fb})` : call;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      fm.dictCode = undefined;
    }
    if (isTarget) maybeAddDependsOn();
  }

  finalizeCleanupAndGuardSync();
  return outcome;
}
