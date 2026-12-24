import type {
  ColumnMeta,
  FieldMappingSpec,
  IdMapProviderVo,
  MappingJobDsl,
} from '../../types/migrator';

export interface LookupCondition {
  col: string;
  valType: 'SOURCE_COL' | 'CONST';
  val: string;
}

export type IdGenType = 'TABLE_SEQ' | 'SEQ_NEXT' | 'SNOWFLAKE' | 'UUID32' | 'UUID';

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
  priority: number;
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

/** Split top-level ternary `cond ? trueExpr : falseExpr` */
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
    const mLeft = /^([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_.\u4e00-\u9fa5]*)\s*!=\s*nil$/.exec(clause);
    if (mLeft) {
      guardedCols.add(mLeft[1].toLowerCase());
      continue;
    }
    const mRight = /^nil\s*!=\s*([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_.\u4e00-\u9fa5]*)$/.exec(clause);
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
        if (isQuotedString(arg)) {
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

  // If a nil-guard ternary was unwrapped, verify the guarded variable set matches the lookup's SOURCE_COL params EXACTLY
  if (guardedCols) {
    if (!simple) return null;
    const boundSourceCols = new Set(
      simple.conditions
        .filter((c) => c.valType === 'SOURCE_COL')
        .map((c) => c.val.trim().toLowerCase())
    );
    if (
      boundSourceCols.size === 0 ||
      boundSourceCols.size !== guardedCols.size ||
      !Array.from(guardedCols).every((col) => boundSourceCols.has(col))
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

function isSeqConsumingExpr(expr: string): boolean {
  return /\b(tableSeq|seqNext)\s*\(/i.test(expr || '');
}

function wrapRouteGuard(routeCondition: string, innerExpr: string): string {
  const cond = stripOuterParens(routeCondition.trim());
  const inner = stripOuterParens(innerExpr.trim());
  return `(${cond}) ? (${inner}) : nil`;
}

function unwrapRouteGuard(raw: string): { cond: string; expr: string } | null {
  const tern = splitTopLevelTernary(raw.trim());
  if (!tern || tern.whenFalse.trim() !== 'nil') return null;
  const cond = stripOuterParens(tern.cond);
  const expr = stripOuterParens(tern.whenTrue);
  if (!cond || !expr) return null;
  return { cond, expr };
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

function parseAllContextVars(dsl: MappingJobDsl | null | undefined): Map<string, ParsedCtxDef> {
  const map = new Map<string, ParsedCtxDef>();
  (dsl?.contextVars || []).forEach((cv, index) => {
    const name = (cv.name || '').trim();
    const expr = (cv.expr || '').trim();
    if (!name) return;
    const gen = parseGeneratorCall(expr);
    if (gen) {
      map.set(name.toLowerCase(), { name, expr, index, kind: 'GEN', gen });
      return;
    }
    const guarded = unwrapRouteGuard(expr);
    if (guarded) {
      const guardedGen = parseGeneratorCall(guarded.expr);
      if (guardedGen) {
        map.set(name.toLowerCase(), {
          name,
          expr,
          index,
          kind: 'GEN',
          gen: guardedGen,
          routeGuard: guarded.cond,
        });
        return;
      }
    }
    const lookup = parseLookupCall(expr);
    if (lookup) {
      map.set(name.toLowerCase(), { name, expr, index, kind: 'LOOKUP', lookup });
      return;
    }
    if (/^_share_/i.test(name)) {
      const formulaGuarded = guarded && isSeqConsumingExpr(guarded.expr) ? guarded : null;
      map.set(name.toLowerCase(), {
        name,
        expr,
        index,
        kind: 'SHARED_FORMULA',
        rawFormula: formulaGuarded ? formulaGuarded.expr : expr,
        routeGuard: formulaGuarded ? formulaGuarded.cond : undefined,
      });
      return;
    }
    map.set(name.toLowerCase(), { name, expr, index, kind: 'CUSTOM' });
  });
  return map;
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
  if (genType === 'UUID32') return '32位 UUID';
  return 'UUID';
}

function findCtxOwnerRef(
  dsl: MappingJobDsl | null | undefined,
  varName: string,
  allRefs: Array<{ targetIdx: number; fieldIdx: number; table: string; targetCol: string }>
): { targetIdx: number; fieldIdx: number; table: string; targetCol: string } | undefined {
  if (allRefs.length === 0) return undefined;
  const varLower = varName.trim().toLowerCase();
  if (
    dsl?.idMappingOutput?.enabled &&
    dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${varLower}`
  ) {
    const t0Ref = allRefs.find((r) => r.targetIdx === 0);
    if (t0Ref) return t0Ref;
  }
  if (varLower.startsWith('_share_')) {
    const stem = varLower.slice('_share_'.length).replace(/_\d+$/, '');
    const exactMatch = allRefs.find(
      (r) => `${sanitizeVarPart(r.table)}_${sanitizeVarPart(r.targetCol)}` === stem
    );
    if (exactMatch) return exactMatch;
  }
  if (varLower.startsWith('_pk_')) {
    const stem = varLower.slice('_pk_'.length).replace(/_\d+$/, '');
    const tblMatch = allRefs.find((r) => sanitizeVarPart(r.table) === stem);
    if (tblMatch) return tblMatch;
  }
  return allRefs[0];
}

// =========================================================================
// 1. Reverse Decoder: Standard DSL -> Visual SourceIntent (100% legacy compat)
// =========================================================================

export function decodeFieldIntent(
  dsl: MappingJobDsl | null | undefined,
  targetIdx: number,
  fieldIdx: number,
  fm: FieldMappingSpec,
  providers: IdMapProviderVo[] = []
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

  const ctxMap = parseAllContextVars(dsl);

  // A. Check if expression references a $ctx variable (legacy or managed — regardless of name!)
  const ctxRef = parseFieldCtxAccess(expr);
  if (ctxRef) {
    const def = ctxMap.get(ctxRef.varName.toLowerCase());
    if (def && def.kind === 'GEN' && def.gen && !ctxRef.propCol && ctxRef.defaultVal === undefined) {
      // Determine whether this field is the owner or a split-table consumer (supports ANY target index!)
      const allRefs = dsl ? countCtxFieldRefs(dsl, def.name.toLowerCase()) : [];
      const ownerRef = findCtxOwnerRef(dsl, def.name, allRefs);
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
          idOut.newKeyExpr.trim().toLowerCase() === `$ctx.${def.name.toLowerCase()}`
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
      const allRefs = dsl ? countCtxFieldRefs(dsl, def.name.toLowerCase()) : [];
      const ownerRef = findCtxOwnerRef(dsl, def.name, allRefs);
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
          isPkShare: false,
          routeGuarded: Boolean(def.routeGuard),
        };
      }
      const peers = dsl ? countCtxFieldRefs(dsl, def.name.toLowerCase(), targetIdx, fieldIdx) : [];
      return {
        kind: 'RAW_EXPR',
        expr: formulaBody,
        backedByCtxVar: def.name,
        sharedPeerCount: peers.length,
        routeGuarded: Boolean(def.routeGuard),
      };
    }

    if (def && def.kind === 'CUSTOM' && !ctxRef.propCol && ctxRef.defaultVal === undefined) {
      const allRefs = dsl ? countCtxFieldRefs(dsl, def.name.toLowerCase()) : [];
      const ownerRef = findCtxOwnerRef(dsl, def.name, allRefs);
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
          isPkShare: false,
        };
      }
    }

    if (def && def.kind === 'LOOKUP' && def.lookup) {
      const peers = dsl ? countCtxFieldRefs(dsl, def.name.toLowerCase(), targetIdx, fieldIdx) : [];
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
            sharedPeerCount: peers.length,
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
        sharedPeerCount: peers.length,
        isRowMode: lkp.isRowMode,
      };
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
    const isConstVal = isQuotedString(keyArg);
    if (isConstVal || IDENT_PATH_RE.test(keyArg)) {
      return {
        kind: 'TARGET_LOOKUP',
        table,
        schema,
        conditions: [{ col: matchCol, valType: isConstVal ? 'CONST' : 'SOURCE_COL', val: isConstVal ? unquoteString(keyArg) : keyArg }],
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

  // E. Direct generator call (tableSeq / seqNext / snowflake / uuid / uuid32)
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

  return { kind: 'RAW_EXPR', expr };
}

// =========================================================================
// 2. ContextVar Classification & Reusable Lookup Discovery
// =========================================================================

export function classifyContextVars(dsl: MappingJobDsl | null | undefined): ClassifiedContextVar[] {
  if (!dsl) return [];
  const parsed = parseAllContextVars(dsl);
  const out: ClassifiedContextVar[] = [];
  (dsl.contextVars || []).forEach((cv, index) => {
    const name = (cv.name || '').trim();
    const expr = (cv.expr || '').trim();
    const def = parsed.get(name.toLowerCase());
    const refs = name ? countCtxFieldRefs(dsl, name.toLowerCase()) : [];
    const consumers = refs.map((r) => `${r.table}.${r.targetCol}`);
    if (
      dsl.idMappingOutput?.enabled &&
      dsl.idMappingOutput.newKeyExpr?.trim().toLowerCase() === `$ctx.${name.toLowerCase()}`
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
  excludeFieldIdx?: number
): ReusableLookupCandidate[] {
  if (!dsl) return [];
  const seen = new Map<string, ReusableLookupCandidate>();

  (dsl.targets || []).forEach((t, tIdx) => {
    (t.fieldMappings || []).forEach((fm, fIdx) => {
      if (tIdx === excludeTargetIdx && fIdx === excludeFieldIdx) return;
      const intent = decodeFieldIntent(dsl, tIdx, fIdx, fm);
      if (intent.kind === kind && intent.table) {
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
  currentTargetColHint?: string
): ShareableSplitDiscovery {
  const empty: ShareableSplitDiscovery = { candidates: [], excludedExplodeTables: [] };
  if (!dsl || !dsl.targets || dsl.targets.length <= 1) return empty;

  const ctxMap = parseAllContextVars(dsl);
  // Check if current field itself owns a $ctx var so we never suggest circular references back to itself
  const curFm = dsl.targets[currentTargetIdx]?.fieldMappings?.[currentFieldIdx];
  const curIntent = curFm ? decodeFieldIntent(dsl, currentTargetIdx, currentFieldIdx, curFm, providers) : null;
  const currentOwnedCtxLower =
    curIntent && 'backedByCtxVar' in curIntent && curIntent.backedByCtxVar
      ? curIntent.backedByCtxVar.toLowerCase()
      : undefined;

  const candidates: ShareableSplitField[] = [];
  const excludedExplodeTables: Array<{ targetIdx: number; table: string }> = [];
  const seenCtxVars = new Set<string>();
  const hintLower = (currentTargetColHint || curFm?.targetCol || '').trim().toLowerCase();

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
      const colName = (fm.targetCol || '').trim();
      if (!colName) return;
      const meta = colMetaMap.get(colName.toLowerCase());
      const isTargetPk = Boolean(meta?.primaryKey);
      const dec = decodeFieldIntent(dsl, tIdx, fIdx, fm, providers);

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
          routeCondition: hasRc ? tgt.routeCondition : undefined,
          priority: (isEarlier ? 120 : 70) + (isTargetPk ? 45 : 20) + nameBonus,
        });
        return;
      }

      if (dec.kind === 'RAW_EXPR') {
        const formulaText = (dec.expr || '').trim();
        if (!formulaText) return;
        // Skip expressions referencing explode-only runtime variables
        if (/(\$explodeIdx|\$explodeCol)\b/.test(formulaText)) return;

        // Check if it's a direct custom $ctx var reference
        const directCtx = parseDirectCtxAccess(formulaText);
        if (directCtx && !directCtx.propCol) {
          const ctxDef = ctxMap.get(directCtx.varName.toLowerCase());
          if (!ctxDef || ctxDef.kind === 'LOOKUP') return;
          const ctxLower = ctxDef.name.toLowerCase();
          if (ctxLower === currentOwnedCtxLower) return;
          if (seenCtxVars.has(ctxLower)) return;
          seenCtxVars.add(ctxLower);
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
            routeCondition: hasRc ? tgt.routeCondition : undefined,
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
        const seqBonus = isSeqConsumingExpr(formulaText) ? 20 : 0;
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
          routeCondition: hasRc ? tgt.routeCondition : undefined,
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

/**
 * Keeps route-condition guards on managed sequence-consuming contextVars owned by `targetIdx`
 * synchronized whenever the user edits that target's `routeCondition`.
 */
export function syncRouteGuardForTarget(
  dsl: MappingJobDsl,
  targetIdx: number,
  nextRouteCondition?: string
): void {
  if (!dsl.contextVars || dsl.contextVars.length === 0) return;
  const parsed = parseAllContextVars(dsl);
  const activeRc = hasActiveRouteCondition(nextRouteCondition);

  dsl.contextVars.forEach((cv) => {
    const name = (cv.name || '').trim();
    if (!name || !/^_(pk|share)_/i.test(name)) return;
    const def = parsed.get(name.toLowerCase());
    if (!def || (def.kind !== 'GEN' && def.kind !== 'SHARED_FORMULA')) return;

    const refs = countCtxFieldRefs(dsl, name.toLowerCase());
    const owner = findCtxOwnerRef(dsl, name, refs);
    if (!owner || owner.targetIdx !== targetIdx) return;

    const innerExpr =
      def.kind === 'GEN' && def.gen
        ? buildGenExpr(
            {
              kind: 'ID_GEN',
              genType: def.gen.genType,
              seqCode: def.gen.seqCode,
              padWidth: def.gen.padWidth,
              seqTargetTable: def.gen.seqTargetTable,
              exposeForChildren: false,
            },
            owner.table
          )
        : (def.rawFormula ?? def.expr);

    if (!isSeqConsumingExpr(innerExpr)) return;

    cv.expr = activeRc ? wrapRouteGuard(nextRouteCondition!.trim(), innerExpr) : innerExpr;
  });
}

/**
 * Cleans up orphaned managed $ctx variables and dangling idMappingOutput pointers after deleting a target table.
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
}

// =========================================================================
// 3. Forward Compiler: SourceIntent -> Mutated Standard MappingJobDsl
// =========================================================================

function sanitizeVarPart(raw: string): string {
  const s = (raw || 'tbl')
    .trim()
    .replace(/[^A-Za-z0-9_]/g, '_')
    .replace(/_+/g, '_')
    .replace(/^_+|_+$/g, '')
    .toLowerCase();
  return (s || 'tbl').slice(0, 26);
}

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
  } else if (intent.kind === 'RAW_EXPR') {
    const prevSharedFormulaCtx =
      prevIntent.kind === 'RAW_EXPR' && prevIntent.backedByCtxVar ? prevIntent.backedByCtxVar : undefined;
    const prevPeers = prevSharedFormulaCtx
      ? countCtxFieldRefs(dsl, prevSharedFormulaCtx.toLowerCase(), targetIdx, fieldIdx)
      : [];
    const scope = opts.sharedEditScope || 'SELF_ONLY';

    if (prevSharedFormulaCtx && prevPeers.length > 0 && scope === 'ALL_SHARED') {
      const existingCv = dsl.contextVars.find(
        (c) => c.name.trim().toLowerCase() === prevSharedFormulaCtx.toLowerCase()
      );
      if (existingCv) {
        const nextRaw = intent.expr.trim();
        const useGuard = hasActiveRouteCondition(target.routeCondition) && isSeqConsumingExpr(nextRaw);
        existingCv.expr = useGuard ? wrapRouteGuard(target.routeCondition!, nextRaw) : nextRaw;
        if (useGuard) outcome.routeGuarded = true;
      }
      fm.mode = 'EXPR';
      fm.expr = `$ctx.${prevSharedFormulaCtx}`;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      outcome.mergedIntoCtxVar = prevSharedFormulaCtx;
      outcome.sharedFormulaUpdatedAll = true;
    } else {
      if (prevSharedFormulaCtx && prevPeers.length > 0 && scope === 'SELF_ONLY') {
        outcome.splitFromSharedCtx = true;
      }
      fm.mode = 'EXPR';
      fm.expr = intent.expr;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
    }
  } else if (intent.kind === 'PARENT_PK') {
    const keyExpr = intent.trimKey ? `trim(${intent.localCol.trim()})` : intent.localCol.trim();
    const call = `idLookup(${quoteSingle(intent.domain.trim())}, ${keyExpr})`;
    const fb = formatFallbackLiteral(intent.defaultVal, intent.defaultValIsNumeric);
    fm.mode = 'EXPR';
    fm.expr = fb !== undefined ? `coalesce(${call}, ${fb})` : call;
    fm.sourceCol = undefined;
    fm.constVal = undefined;
    maybeAddDependsOn();
  } else if (intent.kind === 'SHARED_SPLIT_PK') {
    // Reuse ANY sibling non-exploded target's ID_GEN / RAW_EXPR / $ctx field via row-level $ctx
    let varName = intent.ctxVarName?.trim();
    const hasExistingCtx = Boolean(
      varName &&
        dsl.contextVars.some((c) => c.name.trim().toLowerCase() === varName!.toLowerCase())
    );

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
          const hasRc = hasActiveRouteCondition(srcTarget.routeCondition);

          if (srcDec.kind === 'ID_GEN') {
            if (srcDec.backedByCtxVar) {
              varName = srcDec.backedByCtxVar;
            } else {
              varName = allocateUniqueCtxName(dsl, `_pk_${sanitizeVarPart(srcTarget.table)}`);
              const rawGen = buildGenExpr(srcDec, srcTarget.table);
              const needsGuard = hasRc && (srcDec.genType === 'TABLE_SEQ' || srcDec.genType === 'SEQ_NEXT');
              const finalCtxExpr = needsGuard ? wrapRouteGuard(srcTarget.routeCondition!, rawGen) : rawGen;
              if (needsGuard) outcome.routeGuarded = true;
              dsl.contextVars.push({ name: varName, expr: finalCtxExpr });
              srcFm.mode = 'EXPR';
              srcFm.expr = `$ctx.${varName}`;
              if (srcTarget.pkStrategy?.mode === 'KEEP_SOURCE') {
                srcTarget.pkStrategy.mode = 'EXPR';
              }
            }
          } else if (srcDec.kind === 'SHARED_SPLIT_PK' && srcDec.ctxVarName) {
            // Penetrating share: reuse the underlying root $ctx var directly
            varName = srcDec.ctxVarName;
          } else if (srcDec.kind === 'RAW_EXPR' && srcDec.expr.trim()) {
            const directCtx = parseDirectCtxAccess(srcDec.expr.trim());
            if (directCtx && !directCtx.propCol) {
              varName = directCtx.varName;
            } else if (srcDec.backedByCtxVar) {
              varName = srcDec.backedByCtxVar;
            } else {
              varName = allocateUniqueCtxName(
                dsl,
                `_share_${sanitizeVarPart(srcTarget.table)}_${sanitizeVarPart(srcFm.targetCol)}`
              );
              const rawFormula = srcDec.expr.trim();
              const needsGuard = hasRc && isSeqConsumingExpr(rawFormula);
              const finalCtxExpr = needsGuard
                ? wrapRouteGuard(srcTarget.routeCondition!, rawFormula)
                : rawFormula;
              if (needsGuard) outcome.routeGuarded = true;
              dsl.contextVars.push({ name: varName, expr: finalCtxExpr });
              srcFm.mode = 'EXPR';
              srcFm.expr = `$ctx.${varName}`;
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
    outcome.mergedIntoCtxVar = varName;
    if (opts.isTargetPkCol && target.pkStrategy?.mode === 'KEEP_SOURCE') {
      target.pkStrategy.mode = 'EXPR';
      outcome.autoSyncedPkStrategy = true;
    }
  } else if (intent.kind === 'ID_GEN') {
    const rawGenExpr = buildGenExpr(intent, target.table);
    const keepCtxVar = prevBackedCtx;
    const otherRefsOnPrev = keepCtxVar ? countCtxFieldRefs(dsl, keepCtxVar.toLowerCase(), targetIdx, fieldIdx) : [];
    const needHoist = intent.exposeForChildren || otherRefsOnPrev.length > 0;

    if (needHoist) {
      const needsGuard =
        hasActiveRouteCondition(target.routeCondition) &&
        (intent.genType === 'TABLE_SEQ' || intent.genType === 'SEQ_NEXT');
      const hoistedExpr = needsGuard ? wrapRouteGuard(target.routeCondition!, rawGenExpr) : rawGenExpr;
      if (needsGuard) outcome.routeGuarded = true;

      let varName = keepCtxVar;
      if (varName) {
        const existingCv = dsl.contextVars.find((c) => c.name.trim().toLowerCase() === varName!.toLowerCase());
        if (existingCv) {
          existingCv.expr = hoistedExpr;
        } else {
          dsl.contextVars.push({ name: varName, expr: hoistedExpr });
        }
      } else {
        varName = allocateUniqueCtxName(dsl, `_pk_${sanitizeVarPart(target.table)}`);
        dsl.contextVars.push({ name: varName, expr: hoistedExpr });
      }
      fm.mode = 'EXPR';
      fm.expr = `$ctx.${varName}`;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
      outcome.mergedIntoCtxVar = varName;

      if (intent.exposeForChildren) {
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
    } else {
      // No sharing and no idMappingOutput needed -> direct clean expression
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
      outcome.mergedIntoCtxVar = prevBackedCtx;
      if (isTarget) maybeAddDependsOn();
      gcUnusedManagedContextVars(dsl, gcCandidates);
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
      outcome.mergedIntoCtxVar = matchedCtxDef.name;
      if (isTarget) maybeAddDependsOn();
      gcUnusedManagedContextVars(dsl, gcCandidates);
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
      outcome.mergedIntoCtxVar = varName;
      if (isTarget) maybeAddDependsOn();
      gcUnusedManagedContextVars(dsl, gcCandidates);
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
      outcome.mergedIntoCtxVar = varName;
    }
    if (isTarget) maybeAddDependsOn();
  } else if (intent.kind === 'TARGET_LOOKUP_SQL' || intent.kind === 'SOURCE_LOOKUP_SQL') {
    const isTarget = intent.kind === 'TARGET_LOOKUP_SQL';
    const fn = isTarget
      ? (intent.isRowMode ? 'targetRow' : 'targetSql')
      : (intent.isRowMode ? 'sourceRow' : 'sourceSql');
    const args = (intent.args || []).map((a) => a.trim()).filter(Boolean);
    const call = `${fn}(${quoteDouble(intent.sql.trim())}${args.length ? `, ${args.join(', ')}` : ''})`;
    const scope = opts.sharedEditScope || 'SELF_ONLY';
    const prevPeers = prevBackedCtx ? countCtxFieldRefs(dsl, prevBackedCtx.toLowerCase(), targetIdx, fieldIdx) : [];

    if (intent.isRowMode || prevBackedCtx) {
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
      outcome.mergedIntoCtxVar = varName;
    } else {
      const fb = formatFallbackLiteral(intent.defaultVal, intent.defaultValIsNumeric);
      fm.mode = 'EXPR';
      fm.expr = fb !== undefined ? `coalesce(${call}, ${fb})` : call;
      fm.sourceCol = undefined;
      fm.constVal = undefined;
    }
    if (isTarget) maybeAddDependsOn();
  }

  // If this field previously owned a $ctx PK generator and was switched away from ID_GEN (e.g. DIRECT / UNMAPPED / LOOKUP),
  // disable stale idMappingOutput pointing to that orphaned $ctx var once no target field references it anymore.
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
  return outcome;
}
