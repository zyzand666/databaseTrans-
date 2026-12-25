import type { ColumnMeta, DictGroupVo, MappingJobDsl, TableSummary } from '../../types/migrator';
import type { ExprSourceColumn } from './expressionCompletions';
import { utf8ByteLength } from './inlineSampleEval';
import { analyzePostSqlStatic } from './postSqlValidator';
import { extractTargetColRefs } from './sourceIntentCodec';

export type ValidationSeverity = 'error' | 'warning';

export type IssueLocation =
  | { area: 'source'; field?: string; index?: number }
  | { area: 'source_advanced'; field: 'contextVars' | 'idMappingOutput' | 'dependsOn'; index?: number }
  | { area: 'target'; targetIdx: number; field?: 'table' | 'pkStrategy' | 'writeStrategy' | 'routeCondition' | 'rowExplode' | 'postSqls'; cleanPhase?: 'PRE' | 'POST' }
  | { area: 'field_mapping'; targetIdx: number; rowIdx: number; colField: 'targetCol' | 'source' | 'clean' | 'exceed' }
  | { area: 'target_missing_not_null'; targetIdx: number; missingCols: string[] };

export interface MappingValidationIssue {
  id: string;
  severity: ValidationSeverity;
  code: string;
  scopeLabel: string;
  title: string;
  detail: string;
  location: IssueLocation;
}

export interface MappingValidationSummary {
  issues: MappingValidationIssue[];
  errors: MappingValidationIssue[];
  warnings: MappingValidationIssue[];
  fieldIssuesByKey: Map<string, MappingValidationIssue[]>;
  targetIssuesByIdx: Map<number, MappingValidationIssue[]>;
  missingNotNullByTarget: Map<number, ColumnMeta[]>;
}

export interface ValidateMappingInput {
  dsl: MappingJobDsl;
  srcColumns: ExprSourceColumn[];
  targetColsMap: Record<string, ColumnMeta[]>;
  unionTableColsMap: Record<string, ColumnMeta[]>;
  tgtTables: TableSummary[];
  dicts: DictGroupVo[];
}

const IDENTIFIER_RE = /^[A-Za-z_][A-Za-z0-9_]*$/;
const FORBIDDEN_SQL_RE = /\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|GRANT|REVOKE|MERGE|EXEC)\b/i;
const SELECT_OR_WITH_RE = /^\s*(?:--[^\n]*\n|\/\*[\s\S]*?\*\/\s*)*(SELECT|WITH)\b/i;

const KNOWN_SIMPLE_TRANSFORMS = new Set([
  'TRIM',
  'UPPER',
  'LOWER',
  'STRIP_NUL',
  'REMOVE_NEWLINE',
  'EMPTY_TO_NULL',
  'NULL_TO_EMPTY',
  'NULL_TO_SPACE',
  'NULL_TO_ZERO',
  'NULL_TO_DEFAULT',
  'MASK_PHONE',
  'MASK_IDCARD',
  'TO_INT',
  'TO_LONG',
  'TO_DECIMAL',
  'YUAN_TO_FEN',
  'FEN_TO_YUAN',
  'STRIP_TRAILING_ZERO',
  'ZERO_TO_NULL',
  'FORMAT_DATE',
]);

function isKnownTransformOp(rawOp: string): boolean {
  const trimmed = (rawOp || '').trim();
  if (!trimmed) return false;
  const upper = trimmed.toUpperCase();
  if (KNOWN_SIMPLE_TRANSFORMS.has(upper)) return true;
  if (/^TO_DECIMAL\(\s*\d+\s*\)$/.test(upper)) return true;
  if (/^FORMAT_DATE\(\s*\S[\s\S]*\)$/.test(trimmed)) return true;
  return false;
}

/**
 * Strip SQL single-line comments (--...), block comments (/*...*\/), and single/double-quoted string literals
 * so keyword / semicolon checks do not trigger false positives on valid SQL like `WHERE action = 'UPDATE'`.
 */
function stripSqlCommentsAndLiterals(sql: string): string {
  let out = '';
  let i = 0;
  const n = sql.length;
  while (i < n) {
    const ch = sql[i];
    const next = i + 1 < n ? sql[i + 1] : '';
    // Single-line comment --...
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n') i++;
      out += ' ';
      continue;
    }
    // Block comment /*...*/
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(sql[i] === '*' && i + 1 < n && sql[i + 1] === '/')) {
        i++;
      }
      if (i < n) i += 2;
      out += ' ';
      continue;
    }
    // Single or double-quoted literal
    if (ch === "'" || ch === '"') {
      const quote = ch;
      i++;
      while (i < n) {
        if (sql[i] === '\\' && i + 1 < n) {
          i += 2;
          continue;
        }
        if (sql[i] === quote) {
          if (i + 1 < n && sql[i + 1] === quote) {
            i += 2;
            continue;
          }
          i++;
          break;
        }
        i++;
      }
      out += ' ';
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

const CONFLICTING_TRANSFORM_PAIRS: Array<[string, string, string]> = [
  ['UPPER', 'LOWER', '同时勾选了转大写(UPPER)与转小写(LOWER)'],
  ['YUAN_TO_FEN', 'FEN_TO_YUAN', '同时勾选了元转分与分转元'],
  ['EMPTY_TO_NULL', 'NULL_TO_EMPTY', '同时勾选了空串转 NULL 与 NULL 转空串'],
  ['EMPTY_TO_NULL', 'NULL_TO_DEFAULT', '同时勾选了空串转 NULL 与空值按类型兜底'],
  ['EMPTY_TO_NULL', 'NULL_TO_SPACE', '同时勾选了空串转 NULL 与空值/空串转空格'],
  ['EMPTY_TO_NULL', 'NULL_TO_ZERO', '同时勾选了空串转 NULL 与空值/空串转数字 0'],
];

function stripQuotedStrings(s: string): string {
  let out = '';
  let quote = '';
  let escaped = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) {
      if (escaped) {
        escaped = false;
      } else if (ch === '\\') {
        escaped = true;
      } else if (ch === quote) {
        quote = '';
        out += "''";
      }
    } else if (ch === "'" || ch === '"') {
      quote = ch;
    } else {
      out += ch;
    }
  }
  return out;
}

function extractCtxVarRefs(expr: string): string[] {
  const scrubbed = stripQuotedStrings(expr || '');
  const re = /(?:^|[^A-Za-z0-9_$])\$ctx\.([A-Za-z_][A-Za-z0-9_]*)/g;
  const refs: string[] = [];
  const seen = new Set<string>();
  let m: RegExpExecArray | null;
  while ((m = re.exec(scrubbed)) !== null) {
    const varName = m[1];
    const low = varName.toLowerCase();
    if (!seen.has(low)) {
      seen.add(low);
      refs.push(varName);
    }
  }
  return refs;
}

function quickCheckAviatorSyntax(expr: string, mode: 'condition' | 'expr'): string | null {
  const trimmed = expr.trim();
  if (!trimmed) return null;

  // Check balanced quotes and parentheses
  let quote = '';
  let escaped = false;
  let parenDepth = 0;
  let bracketDepth = 0;
  for (let i = 0; i < trimmed.length; i++) {
    const ch = trimmed[i];
    if (quote) {
      if (escaped) {
        escaped = false;
      } else if (ch === '\\') {
        escaped = true;
      } else if (ch === quote) {
        quote = '';
      }
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
    } else if (ch === '(') {
      parenDepth += 1;
    } else if (ch === ')') {
      parenDepth -= 1;
      if (parenDepth < 0) return '存在多余的右括号 )';
    } else if (ch === '[') {
      bracketDepth += 1;
    } else if (ch === ']') {
      bracketDepth -= 1;
      if (bracketDepth < 0) return '存在多余的右中括号 ]';
    }
  }
  if (quote) return `字符串引号 ${quote} 未闭合`;
  if (parenDepth !== 0) return '圆括号 () 未闭合';
  if (bracketDepth !== 0) return '中括号 [] 未闭合';

  const scrubbed = stripQuotedStrings(trimmed);
  if (/\bIS\s+(NOT\s+)?NULL\b/i.test(scrubbed)) {
    return 'Aviator 表达式不支持 SQL 的 IS [NOT] NULL，请改用 != nil 或 == nil';
  }
  if (/\b(AND|OR)\b/i.test(scrubbed)) {
    return '逻辑运算请使用 &&（且）和 ||（或），而非 SQL 的 AND / OR';
  }
  if (mode === 'condition' && /(?<![=!<>])=(?![=~])/.test(scrubbed)) {
    return '条件判断相等请使用 ==（双等号），单个 = 为赋值会导致条件恒为 false';
  }
  return null;
}

function normalizeTypeGroup(canonicalType?: string, nativeType?: string): 'STRING' | 'NUMBER' | 'DATE' | 'BOOLEAN' | 'BINARY' | 'OTHER' {
  const c = (canonicalType || nativeType || '').toUpperCase();
  if (!c) return 'OTHER';
  if (/(CHAR|TEXT|CLOB|STRING|NVARCHAR|VARCHAR|JSON|UUID)/.test(c)) return 'STRING';
  if (/(INT|BIGINT|SMALLINT|TINYINT|DECIMAL|NUMERIC|NUMBER|DOUBLE|FLOAT|REAL|MONEY)/.test(c)) return 'NUMBER';
  if (/(DATE|TIME|TIMESTAMP)/.test(c)) return 'DATE';
  if (/(BOOL|BIT)/.test(c)) return 'BOOLEAN';
  if (/(BLOB|BYTEA|BINARY|RAW)/.test(c)) return 'BINARY';
  return 'OTHER';
}

export function validateMappingDsl(input: ValidateMappingInput): MappingValidationSummary {
  const { dsl, srcColumns, targetColsMap, unionTableColsMap, tgtTables, dicts } = input;
  const issues: MappingValidationIssue[] = [];
  const fieldIssuesByKey = new Map<string, MappingValidationIssue[]>();
  const targetIssuesByIdx = new Map<number, MappingValidationIssue[]>();
  const missingNotNullByTarget = new Map<number, ColumnMeta[]>();

  let seq = 0;
  const push = (
    severity: ValidationSeverity,
    code: string,
    scopeLabel: string,
    title: string,
    detail: string,
    location: IssueLocation
  ) => {
    const issue: MappingValidationIssue = {
      id: `${code}_${++seq}`,
      severity,
      code,
      scopeLabel,
      title,
      detail,
      location,
    };
    issues.push(issue);
    if (location.area === 'field_mapping') {
      const key = `${location.targetIdx}:${location.rowIdx}`;
      const arr = fieldIssuesByKey.get(key) || [];
      arr.push(issue);
      fieldIssuesByKey.set(key, arr);
    }
    if ('targetIdx' in location) {
      const arr = targetIssuesByIdx.get(location.targetIdx) || [];
      arr.push(issue);
      targetIssuesByIdx.set(location.targetIdx, arr);
    }
  };

  // Build quick lookup maps
  const srcColMap = new Map<string, ExprSourceColumn>();
  for (const sc of srcColumns) {
    srcColMap.set(sc.name.toLowerCase(), sc);
    const dot = sc.name.indexOf('.');
    if (dot > 0) {
      const bare = sc.name.slice(dot + 1).toLowerCase();
      if (!srcColMap.has(bare)) srcColMap.set(bare, sc);
    }
  }
  const dictCodeSet = new Set(dicts.map((d) => d.dictCode));
  const dictByCode = new Map<string, DictGroupVo>();
  const dictByCodeLower = new Map<string, DictGroupVo>();
  for (const d of dicts) {
    if (d.dictCode?.trim()) {
      dictByCode.set(d.dictCode.trim(), d);
      const low = d.dictCode.trim().toLowerCase();
      if (!dictByCodeLower.has(low)) dictByCodeLower.set(low, d);
    }
  }
  const tgtTableSet = new Set(tgtTables.map((t) => t.tableName.toLowerCase()));

  // =========================================================
  // 1. Source Validation
  // =========================================================
  const srcMode = (dsl.source?.mode || 'SINGLE').toUpperCase();
  const sourceAliases = new Set<string>();

  if (srcMode === 'SINGLE' || srcMode === 'JOIN') {
    const baseTable = dsl.source?.baseTable?.table?.trim() || '';
    if (!baseTable) {
      push('error', 'SRC_BASE_TABLE_EMPTY', '老表来源', '未选择老表主源表', '请在左侧「老表数据来源」中选择要迁移的源表。', {
        area: 'source',
        field: 'baseTable',
      });
    }
    const baseAlias = (dsl.source?.baseTable?.alias || 't0').trim();
    if (srcMode === 'JOIN') {
      if (!baseAlias || !IDENTIFIER_RE.test(baseAlias)) {
        push('error', 'SRC_ALIAS_INVALID', '老表来源', `主源表别名「${baseAlias || '空'}」不合法`, '表别名仅支持字母、数字、下划线，且不能以数字开头。', {
          area: 'source',
          field: 'baseAlias',
        });
      } else {
        sourceAliases.add(baseAlias.toLowerCase());
      }

      const joins = dsl.source?.joins || [];
      if (joins.length === 0) {
        push('warning', 'SRC_JOIN_EMPTY', '老表来源', '多表关联模式尚未添加关联表', '如无需关联其他表，建议切换回「单表迁移」模式。', {
          area: 'source',
          field: 'joins',
        });
      }
      joins.forEach((j, idx) => {
        const jNum = idx + 1;
        if (!j.table?.trim()) {
          push('error', 'SRC_JOIN_TABLE_EMPTY', `关联表 #${jNum}`, `第 ${jNum} 张关联表未选择表名`, '请为关联表选择具体的老库表名。', {
            area: 'source',
            field: 'joins',
            index: idx,
          });
        }
        const jAlias = (j.alias || '').trim();
        if (!jAlias || !IDENTIFIER_RE.test(jAlias)) {
          push('error', 'SRC_ALIAS_INVALID', `关联表 #${jNum}`, `第 ${jNum} 张关联表别名「${jAlias || '空'}」不合法`, '表别名仅支持字母、数字、下划线，且不能以数字开头。', {
            area: 'source',
            field: 'joins',
            index: idx,
          });
        } else if (sourceAliases.has(jAlias.toLowerCase())) {
          push('error', 'SRC_ALIAS_DUPLICATE', `关联表 #${jNum}`, `表别名「${jAlias}」重复`, '主源表与各关联表不能使用相同别名，请修改为唯一别名。', {
            area: 'source',
            field: 'joins',
            index: idx,
          });
        } else {
          sourceAliases.add(jAlias.toLowerCase());
        }
        if (!j.on?.trim()) {
          push('error', 'SRC_JOIN_ON_EMPTY', `关联表 #${jNum}`, `第 ${jNum} 张关联表缺少 ON 关联条件`, '请填写关联条件，例如 t0.ID = j1.USER_ID。', {
            area: 'source',
            field: 'joins',
            index: idx,
          });
        }
      });
    }
  } else if (srcMode === 'UNION') {
    const unions = dsl.source?.unionSources || [];
    if (unions.length < 2) {
      push('error', 'SRC_UNION_TOO_FEW', '老表来源', '纵向合并模式至少需要 2 张源表', '请点击「添加源表」或切回单表模式。', {
        area: 'source',
        field: 'unionSources',
      });
    }
    unions.forEach((u, idx) => {
      const uNum = idx + 1;
      if (!u.table?.trim()) {
        push('error', 'SRC_UNION_TABLE_EMPTY', `合并源表 #${uNum}`, `第 ${uNum} 张待合并源表未选择表名`, '请选择老库表名。', {
          area: 'source',
          field: 'unionSources',
          index: idx,
        });
      }
    });

    const unionCols = dsl.source?.unionColumns || [];
    if (unionCols.length > 0) {
      const seenOutAliases = new Set<string>();
      unionCols.forEach((uc, cIdx) => {
        const alias = (uc.outputAlias || '').trim();
        const colScope = alias ? `合并输出列 ${alias}` : `合并输出列 #${cIdx + 1}`;
        if (!alias || !IDENTIFIER_RE.test(alias)) {
          push(
            'error',
            'SRC_UNION_ALIAS_INVALID',
            colScope,
            `纵向合并输出列名「${alias || '空'}」不合法`,
            '请打开「字段对齐工作台」，使用字母、数字和下划线命名输出列。',
            { area: 'source', field: 'unionColumns', index: cIdx }
          );
        } else if (seenOutAliases.has(alias.toLowerCase())) {
          push(
            'error',
            'SRC_UNION_ALIAS_DUP',
            colScope,
            `纵向合并输出列名「${alias}」重复`,
            '请打开「字段对齐工作台」修改重复的输出列名。',
            { area: 'source', field: 'unionColumns', index: cIdx }
          );
        } else {
          seenOutAliases.add(alias.toLowerCase());
        }

        const cells = uc.cells || [];
        if (cells.length !== unions.length) {
          push(
            'error',
            'SRC_UNION_CELL_MISMATCH',
            colScope,
            `输出列「${alias || cIdx + 1}」绑定数（${cells.length}）与源表数（${unions.length}）不一致`,
            '可能增删了源表，请打开「字段对齐工作台」重新确认对齐方案。',
            { area: 'source', field: 'unionColumns', index: cIdx }
          );
        } else {
          const observedGroups = new Set<string>();
          cells.forEach((cell, tIdx) => {
            const tblName = unions[tIdx]?.table;
            if (cell?.kind === 'COLUMN' && cell.value?.trim() && tblName) {
              const tblCols = unionTableColsMap[tblName] || [];
              if (tblCols.length > 0) {
                const found = tblCols.find((m) => m.name.toLowerCase() === cell.value!.trim().toLowerCase());
                if (!found) {
                  push(
                    'error',
                    'SRC_UNION_COL_NOT_FOUND',
                    colScope,
                    `源表 ${tblName} 中不存在列「${cell.value}」`,
                    '请打开「字段对齐工作台」重新绑定源列或改为补 NULL。',
                    { area: 'source', field: 'unionColumns', index: cIdx }
                  );
                } else {
                  observedGroups.add(normalizeTypeGroup(found.canonicalType, found.nativeType));
                }
              }
            }
          });
          if (observedGroups.size > 1 && !uc.autoCast) {
            push(
              'warning',
              'SRC_UNION_TYPE_CONFLICT',
              colScope,
              `输出列「${alias}」存在跨表数据类型不一致且未开启自动 CAST`,
              '不同数据库类型执行 UNION ALL 可能报错，建议在「字段对齐工作台」勾选自动 CAST。',
              { area: 'source', field: 'unionColumns', index: cIdx }
            );
          }
        }
      });
    } else {
      let expectedCount: number | null = null;
      unions.forEach((u, idx) => {
        const uNum = idx + 1;
        if (!u.table?.trim()) return;
        const effectiveCount =
          u.selectColumns && u.selectColumns.length > 0
            ? u.selectColumns.length
            : unionTableColsMap[u.table]?.length || 0;
        if (effectiveCount > 0) {
          if (expectedCount === null) {
            expectedCount = effectiveCount;
          } else if (effectiveCount !== expectedCount) {
            push(
              'error',
              'SRC_UNION_COL_COUNT_MISMATCH',
              `合并源表 #${uNum}`,
              `第 ${uNum} 张源表列数（${effectiveCount}）与第 1 张表（${expectedCount}）不一致`,
              'UNION ALL 要求各源表输出列数量一致，请点击「字段对齐工作台」自动对齐或补 NULL。',
              { area: 'source', field: 'unionColumns', index: idx }
            );
          }
        }
      });
    }
  } else if (srcMode === 'CUSTOM_SQL') {
    const sql = dsl.source?.customSql?.trim() || '';
    const scrubbedSql = sql ? stripSqlCommentsAndLiterals(sql) : '';
    if (!sql) {
      push('error', 'SRC_CUSTOM_SQL_EMPTY', '自定义 SQL', '自定义 SQL 不能为空', '请输入只读 SELECT 查询语句。', {
        area: 'source',
        field: 'customSql',
      });
    } else if (scrubbedSql.includes(';') || FORBIDDEN_SQL_RE.test(scrubbedSql)) {
      push('error', 'SRC_CUSTOM_SQL_INVALID', '自定义 SQL', '自定义 SQL 包含非法分号或写操作关键字', '仅允许单条只读 SELECT 语句，禁止含分号及 INSERT/UPDATE/DELETE/DROP 等关键字。', {
        area: 'source',
        field: 'customSql',
      });
    } else if (!SELECT_OR_WITH_RE.test(sql) && !/^\s*(SELECT|WITH)\b/i.test(scrubbedSql)) {
      push('error', 'SRC_CUSTOM_SQL_INVALID', '自定义 SQL', '自定义 SQL 必须以 SELECT 或 WITH 开头', '请检查 SQL 语法。', {
        area: 'source',
        field: 'customSql',
      });
    } else if (srcColumns.length === 0) {
      push('warning', 'CUSTOM_SQL_NO_COLS', '自定义 SQL', '尚未从 SQL 识别源端输出列', '建议点击「从 SQL 自动识别源列」，以便右侧下拉映射和自动补全识别列名。', {
        area: 'source',
        field: 'customSql',
      });
    }
  }

  // =========================================================
  // 2. Source Advanced (ContextVars & ID Mapping Output)
  // =========================================================
  const contextVars = dsl.contextVars || [];
  const ctxVarIndexByLower = new Map<string, { idx: number; name: string }>();
  contextVars.forEach((cv, idx) => {
    const nm = (cv.name || '').trim();
    if (nm && IDENTIFIER_RE.test(nm) && !ctxVarIndexByLower.has(nm.toLowerCase())) {
      ctxVarIndexByLower.set(nm.toLowerCase(), { idx, name: nm });
    }
  });

  const seenCtxVars = new Set<string>();
  contextVars.forEach((cv, idx) => {
    const name = (cv.name || '').trim();
    const label = `公共临时变量 #${idx + 1}`;
    if (!name || !IDENTIFIER_RE.test(name)) {
      push('error', 'CTX_VAR_NAME_INVALID', label, `变量名「${name || '空'}」不合法`, '仅支持字母、数字、下划线且不能以数字开头。', {
        area: 'source_advanced',
        field: 'contextVars',
        index: idx,
      });
    } else if (seenCtxVars.has(name.toLowerCase())) {
      push('error', 'CTX_VAR_NAME_DUP', label, `变量名「$ctx.${name}」重复`, '请修改为唯一的变量名。', {
        area: 'source_advanced',
        field: 'contextVars',
        index: idx,
      });
    } else {
      seenCtxVars.add(name.toLowerCase());
    }
    if (!cv.expr?.trim()) {
      push('error', 'CTX_VAR_EXPR_EMPTY', label, `变量「$ctx.${name || idx + 1}」未填写计算公式`, '请填写 Aviator 表达式，例如 seqNext(\'表名\')。', {
        area: 'source_advanced',
        field: 'contextVars',
        index: idx,
      });
    } else {
      const synErr = quickCheckAviatorSyntax(cv.expr, 'expr');
      if (synErr) {
        push('error', 'CTX_VAR_EXPR_SYNTAX', label, `变量「$ctx.${name || idx + 1}」公式语法错误`, synErr, {
          area: 'source_advanced',
          field: 'contextVars',
          index: idx,
        });
      }
      const ctxRefs = extractCtxVarRefs(cv.expr);
      for (const refName of ctxRefs) {
        const refLower = refName.toLowerCase();
        if (name && refLower === name.toLowerCase()) {
          push(
            'error',
            'CTX_VAR_SELF_REF',
            label,
            `变量「$ctx.${name}」禁止自引用`,
            `计算公式中引用了自身 $ctx.${refName}，运行时会导致循环或空值引用，请修改公式。`,
            { area: 'source_advanced', field: 'contextVars', index: idx }
          );
        } else {
          const decl = ctxVarIndexByLower.get(refLower);
          if (!decl) {
            push(
              'error',
              'CTX_VAR_UNDECLARED_REF',
              label,
              `变量「$ctx.${name || idx + 1}」引用了未声明的临时变量「$ctx.${refName}」`,
              `请先在「公共临时变量」中声明 ${refName}，或检查变量名拼写是否正确。`,
              { area: 'source_advanced', field: 'contextVars', index: idx }
            );
          } else if (decl.idx > idx) {
            push(
              'error',
              'CTX_VAR_ORDER_REF',
              label,
              `变量「$ctx.${name || idx + 1}」引用了后续声明的临时变量「$ctx.${refName}」`,
              `公共临时变量按从上到下顺序求值，$ctx.${decl.name} 位于第 ${decl.idx + 1} 项，请将其移至第 ${idx + 1} 项之前。`,
              { area: 'source_advanced', field: 'contextVars', index: idx }
            );
          }
        }
      }
      const cvTgtRefs = extractTargetColRefs(cv.expr);
      if (cvTgtRefs.length > 0) {
        push(
          'error',
          'TARGET_REF_INVALID_SCOPE',
          label,
          `变量「$ctx.${name || idx + 1}」禁止引用本表目标列「$tgt.${cvTgtRefs[0]}」`,
          `$tgt. 仅可在目标表字段映射公式中引用同表目标字段，公共临时变量在目标字段计算前求值，不能引用 $tgt.。`,
          { area: 'source_advanced', field: 'contextVars', index: idx }
        );
      }
    }
  });

  if (dsl.idMappingOutput?.enabled) {
    const idOut = dsl.idMappingOutput;
    if (!idOut.domain?.trim() || !idOut.oldKeyExpr?.trim() || !idOut.newKeyExpr?.trim()) {
      push('error', 'ID_MAP_INCOMPLETE', '新旧主键对照', '新旧主键对照配置不完整', '启用后「分组名」「老主键」「新主键」三项均必须填写。', {
        area: 'source_advanced',
        field: 'idMappingOutput',
      });
    } else {
      const oldErr = quickCheckAviatorSyntax(idOut.oldKeyExpr, 'expr');
      if (oldErr) {
        push('error', 'ID_MAP_EXPR_SYNTAX', '新旧主键对照', '「老主键」表达式语法错误', oldErr, {
          area: 'source_advanced',
          field: 'idMappingOutput',
        });
      }
      const newErr = quickCheckAviatorSyntax(idOut.newKeyExpr, 'expr');
      if (newErr) {
        push('error', 'ID_MAP_EXPR_SYNTAX', '新旧主键对照', '「新主键」表达式语法错误', newErr, {
          area: 'source_advanced',
          field: 'idMappingOutput',
        });
      }
      for (const [fieldTitle, exprText] of [
        ['老主键', idOut.oldKeyExpr],
        ['新主键', idOut.newKeyExpr],
      ] as const) {
        for (const refName of extractCtxVarRefs(exprText)) {
          if (!ctxVarIndexByLower.has(refName.toLowerCase())) {
            push(
              'error',
              'CTX_VAR_UNDECLARED_REF',
              '新旧主键对照',
              `「${fieldTitle}」引用了未声明的临时变量「$ctx.${refName}」`,
              `请先在左侧「公共临时变量」中声明 ${refName}，或检查变量名拼写。`,
              { area: 'source_advanced', field: 'idMappingOutput' }
            );
          }
        }
        const idTgtRefs = extractTargetColRefs(exprText);
        if (idTgtRefs.length > 0) {
          push(
            'error',
            'TARGET_REF_INVALID_SCOPE',
            '新旧主键对照',
            `「${fieldTitle}」禁止引用本表目标列「$tgt.${idTgtRefs[0]}」`,
            `$tgt. 仅可在目标表字段映射公式中引用同表目标字段，新旧主键对照不支持引用 $tgt.。`,
            { area: 'source_advanced', field: 'idMappingOutput' }
          );
        }
      }
    }
  }

  // =========================================================
  // 3. Target Tables & Field Mappings Validation
  // =========================================================
  const targets = dsl.targets || [];
  if (targets.length === 0) {
    push('error', 'NO_TARGETS', '目标表配置', '至少需要配置 1 张目标表', '请点击「添加目标表」进行配置。', {
      area: 'target',
      targetIdx: 0,
      field: 'table',
    });
  }

  const seenPhysicalTables = new Map<string, number>();

  targets.forEach((t, tIdx) => {
    const tName = (t.table || '').trim();
    const tScope = tName ? `目标表 ${tName}` : `目标表 #${tIdx + 1}`;
    const tCols = tName ? targetColsMap[tName] || [] : [];
    const tColMap = new Map<string, ColumnMeta>();
    tCols.forEach((c) => tColMap.set(c.name.toLowerCase(), c));

    if (!tName) {
      push('error', 'TARGET_TABLE_EMPTY', tScope, `第 ${tIdx + 1} 张目标表未选择表名`, '请在新库目标表下拉框中选择表名。', {
        area: 'target',
        targetIdx: tIdx,
        field: 'table',
      });
    } else {
      if (tgtTableSet.size > 0 && !tgtTableSet.has(tName.toLowerCase())) {
        push('error', 'TARGET_TABLE_NOT_FOUND', tScope, `目标表「${tName}」在目标库中不存在`, '请确认目标库是否已建表，或点击顶部「刷新表结构」。', {
          area: 'target',
          targetIdx: tIdx,
          field: 'table',
        });
      }
      const tblLower = tName.toLowerCase();
      const firstIdx = seenPhysicalTables.get(tblLower);
      if (firstIdx !== undefined) {
        const firstTarget = targets[firstIdx];
        if (t.writeStrategy?.preCleanMode === 'TRUNCATE') {
          push(
            'error',
            'TARGET_DUP_TABLE_TRUNCATE',
            tScope,
            `重复目标表「${tName}」勾选了「先清空目标表」`,
            `第 ${firstIdx + 1} 与第 ${tIdx + 1} 个页签指向同一张表，后续页签清空会把前序写入的数据删光，请改为「保留原数据并追加」。`,
            { area: 'target', targetIdx: tIdx, field: 'writeStrategy' }
          );
        } else {
          const cond1 = (firstTarget.routeCondition || 'true').trim().toLowerCase();
          const cond2 = (t.routeCondition || 'true').trim().toLowerCase();
          if ((!cond1 || cond1 === 'true') && (!cond2 || cond2 === 'true')) {
            push(
              'warning',
              'TARGET_DUP_TABLE_NO_COND',
              tScope,
              `多个页签指向同一目标表「${tName}」且均未配置条件写入`,
              '同一源记录将被重复写入该表两次，建议在「进阶规则」中配置互斥的条件写入表达式。',
              { area: 'target', targetIdx: tIdx, field: 'routeCondition' }
            );
          }
        }
      } else {
        seenPhysicalTables.set(tblLower, tIdx);
      }
    }

    // Route condition check
    const rc = (t.routeCondition || '').trim();
    if (rc && rc.toLowerCase() !== 'true') {
      const rcErr = quickCheckAviatorSyntax(rc, 'condition');
      if (rcErr) {
        push('error', 'ROUTE_COND_SYNTAX', tScope, '条件写入表达式语法错误', rcErr, {
          area: 'target',
          targetIdx: tIdx,
          field: 'routeCondition',
        });
      }
      for (const refName of extractCtxVarRefs(rc)) {
        if (!ctxVarIndexByLower.has(refName.toLowerCase())) {
          push(
            'error',
            'CTX_VAR_UNDECLARED_REF',
            tScope,
            `条件写入引用了未声明的临时变量「$ctx.${refName}」`,
            `请先在左侧「公共临时变量」中声明 ${refName}，或检查变量名拼写。`,
            { area: 'target', targetIdx: tIdx, field: 'routeCondition' }
          );
        }
      }
      const rcTgtRefs = extractTargetColRefs(rc);
      if (rcTgtRefs.length > 0) {
        push(
          'error',
          'TARGET_REF_INVALID_SCOPE',
          tScope,
          `条件写入禁止引用本表目标列「$tgt.${rcTgtRefs[0]}」`,
          `条件写入（routeCondition）在目标字段计算之前执行，不能引用 $tgt. 目标列，请改用老表字段或 $ctx 变量。`,
          { area: 'target', targetIdx: tIdx, field: 'routeCondition' }
        );
      }
    }

    // Row explode check
    const explodeAlias = t.rowExplode?.enabled ? (t.rowExplode.itemAlias || '').trim() : '';
    if (t.rowExplode?.enabled) {
      if (!t.rowExplode.sourceCols?.[0]?.trim()) {
        push('error', 'EXPLODE_COL_EMPTY', tScope, '启用拆行后未选择要拆分的列', '请在「进阶规则 -> 一列多值拆成多行」中选择源列。', {
          area: 'target',
          targetIdx: tIdx,
          field: 'rowExplode',
        });
      }
      if ((t.rowExplode.mode || 'SPLIT_STR').toUpperCase() === 'SPLIT_STR' && !t.rowExplode.delimiter) {
        push('error', 'EXPLODE_DELIM_EMPTY', tScope, '启用拆行后分隔符不能为空', '请填写用于切分的分隔符（如 , 或 ;）。', {
          area: 'target',
          targetIdx: tIdx,
          field: 'rowExplode',
        });
      }
      if (!explodeAlias || !IDENTIFIER_RE.test(explodeAlias)) {
        push('error', 'EXPLODE_ALIAS_INVALID', tScope, `拆行别名「${explodeAlias || '空'}」不合法`, '别名仅支持字母、数字、下划线且不能以数字开头。', {
          area: 'target',
          targetIdx: tIdx,
          field: 'rowExplode',
        });
      } else if (sourceAliases.has(explodeAlias.toLowerCase())) {
        push('error', 'EXPLODE_ALIAS_CONFLICT', tScope, `拆行别名「${explodeAlias}」与源表别名冲突`, '请换一个不同的别名，避免覆盖源表字段访问。', {
          area: 'target',
          targetIdx: tIdx,
          field: 'rowExplode',
        });
      }
    }

    // Pre/Post Clean SQL static validation (only for enabled steps)
    const postSqls = t.postSqls || [];
    postSqls.forEach((ps, psIdx) => {
      if (ps.enabled === false) return;
      const cleanPhase: 'PRE' | 'POST' = ps.phase === 'PRE' ? 'PRE' : 'POST';
      const phaseTitle = cleanPhase === 'PRE' ? '迁前清洗' : '迁后清洗';
      const psLabel = ps.name?.trim() ? `步骤「${ps.name.trim()}」` : `第 ${psIdx + 1} 条清洗 SQL`;
      const analysis = analyzePostSqlStatic(ps.sql, ps.timeoutSec);
      if (analysis.isEmpty) {
        push(
          'error',
          'POST_SQL_EMPTY',
          tScope,
          `${phaseTitle} ${psLabel} 的 SQL 不能为空`,
          `请在「进阶规则 -> 目标表清洗 SQL -> ${phaseTitle}」中填写有效的清洗 DML 语句，或关闭/删除该步骤。`,
          { area: 'target', targetIdx: tIdx, field: 'postSqls', cleanPhase }
        );
      }
      for (const errMsg of analysis.errors) {
        const code = errMsg.includes('超时时间')
          ? 'POST_SQL_TIMEOUT_INVALID'
          : errMsg.includes('分号')
            ? 'POST_SQL_MULTI_STMT'
            : errMsg.includes('受限') || errMsg.includes('不允许') || errMsg.includes('禁止执行')
              ? 'POST_SQL_FORBIDDEN'
              : 'POST_SQL_UNSUPPORTED_TYPE';
        push(
          'error',
          code,
          tScope,
          `${phaseTitle} ${psLabel} 静态校验不通过`,
          errMsg,
          { area: 'target', targetIdx: tIdx, field: 'postSqls', cleanPhase }
        );
      }
      for (const warnMsg of analysis.warnings) {
        push(
          'warning',
          'POST_SQL_NO_WHERE',
          tScope,
          `${phaseTitle} ${psLabel} 未包含 WHERE 条件（可能影响整表）`,
          warnMsg,
          { area: 'target', targetIdx: tIdx, field: 'postSqls', cleanPhase }
        );
      }
    });

    // Field mappings check
    const fms = t.fieldMappings || [];
    if (fms.length === 0) {
      push('error', 'TARGET_NO_MAPPINGS', tScope, '尚未配置任何字段映射', '请点击「智能自动匹配字段」或「添加字段映射」。', {
        area: 'target',
        targetIdx: tIdx,
        field: 'table',
      });
      return;
    }

    // Detect duplicate target columns & duplicate source columns across all rows first
    const rowsByTargetCol = new Map<string, number[]>();
    const rowsBySourceCol = new Map<string, number[]>();
    const normalizeSourceKey = (col: string) => {
      const trimmed = col.trim().toLowerCase();
      if (srcMode === 'SINGLE' && trimmed.includes('.')) {
        return trimmed.slice(trimmed.indexOf('.') + 1);
      }
      return trimmed;
    };
    fms.forEach((fm, rIdx) => {
      const tc = (fm.targetCol || '').trim().toLowerCase();
      if (tc) {
        const list = rowsByTargetCol.get(tc) || [];
        list.push(rIdx);
        rowsByTargetCol.set(tc, list);
      }
      const fmMode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT').toUpperCase();
      if ((fmMode === 'DIRECT' || fmMode === 'DICT') && fm.sourceCol?.trim()) {
        const scKey = normalizeSourceKey(fm.sourceCol);
        const sList = rowsBySourceCol.get(scKey) || [];
        sList.push(rIdx);
        rowsBySourceCol.set(scKey, sList);
      }
    });

    const mappedTargetCols = new Set<string>();
    const targetColDisplayByLower = new Map<string, string>();
    const tgtDepsByColLower = new Map<string, { rowIdx: number; targetCol: string; deps: string[] }>();
    fms.forEach((fm) => {
      const tc = (fm.targetCol || '').trim();
      if (tc) {
        const low = tc.toLowerCase();
        if (!targetColDisplayByLower.has(low)) {
          targetColDisplayByLower.set(low, tc);
        }
      }
    });
    const validTargetRowCount = fms.filter((fm) => Boolean((fm.targetCol || '').trim())).length;
    if (validTargetRowCount === 0) {
      push(
        'error',
        'TARGET_NO_VALID_MAPPINGS',
        tScope,
        '当前目标表没有已指定目标列的有效映射行',
        '当前目标表没有已指定目标列的有效映射行，至少需要配置 1 条有效目标列映射。',
        {
          area: 'target',
          targetIdx: tIdx,
          field: 'table',
        }
      );
    }

    let explodeAliasUsed = false;
    const explodeAliasWordRe = explodeAlias ? new RegExp(`\\b${explodeAlias.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`) : null;

    fms.forEach((fm, rIdx) => {
      const rowNum = rIdx + 1;
      const rowScope = `${tScope} · 第 ${rowNum} 行`;
      const tcRaw = (fm.targetCol || '').trim();
      const tcLower = tcRaw.toLowerCase();
      const tgtMeta = tcLower ? tColMap.get(tcLower) : undefined;
      const isPendingTarget = !tcRaw;
      const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT').toUpperCase();
      const hasRowPayload = Boolean(
        fm.sourceCol?.trim() ||
          fm.expr?.trim() ||
          fm.dictCode?.trim() ||
          (mode === 'CONST' && fm.constVal !== undefined && fm.constVal !== '') ||
          fm.remark?.trim()
      );
      const rowLabel = tcRaw ? `目标列「${tcRaw}」` : `第 ${rowNum} 行（待评估）`;
      const rowSeverity: 'error' | 'warning' = isPendingTarget ? 'warning' : 'error';

      // 3a. Target column checks
      if (isPendingTarget) {
        if (hasRowPayload) {
          push(
            'warning',
            'FIELD_TARGET_COL_PENDING',
            rowScope,
            '目标列暂空（待评估占位）',
            '试跑与正式迁移时将自动跳过此行，不写入目标表；评估确认后可补选目标列或删除该行。',
            {
              area: 'field_mapping',
              targetIdx: tIdx,
              rowIdx: rIdx,
              colField: 'targetCol',
            }
          );
        } else {
          push(
            'warning',
            'FIELD_TARGET_COL_EMPTY',
            rowScope,
            '未选择目标列（空行）',
            '试跑与迁移时将自动跳过此空行，建议补全或删除。',
            {
              area: 'field_mapping',
              targetIdx: tIdx,
              rowIdx: rIdx,
              colField: 'targetCol',
            }
          );
        }
      } else {
        mappedTargetCols.add(tcLower);
        const dupRows = rowsByTargetCol.get(tcLower);
        if (dupRows && dupRows.length > 1) {
          const rowLabels = dupRows.map((i) => `第 ${i + 1} 行`).join('、');
          push(
            'error',
            'FIELD_TARGET_COL_DUPLICATE',
            rowScope,
            `目标列「${tcRaw}」重复映射`,
            `同一目标列不可配置多行（重复位置：${rowLabels}），写入时会触发 SQL 列名重复错误。`,
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'targetCol' }
          );
        }
        if (tCols.length > 0 && !tgtMeta) {
          push(
            'error',
            'FIELD_TARGET_COL_NOT_FOUND',
            rowScope,
            `目标列「${tcRaw}」在表 ${tName} 中已不存在`,
            '可能目标表结构已变更，请重新选择目标列或删除该行。',
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'targetCol' }
          );
        }
      }

      // 3b. Mode & source/formula/dict checks
      const srcMeta = fm.sourceCol ? srcColMap.get(fm.sourceCol.trim().toLowerCase()) : undefined;

      if (mode === 'DIRECT') {
        if (!fm.sourceCol?.trim()) {
          if (!isPendingTarget || hasRowPayload) {
            push(
              rowSeverity,
              'FIELD_DIRECT_SOURCE_EMPTY',
              rowScope,
              `${rowLabel}未选择老表来源列`,
              '请选择源表列，或切换取值方式为固定常量 / 自定义公式。',
              {
                area: 'field_mapping',
                targetIdx: tIdx,
                rowIdx: rIdx,
                colField: 'source',
              }
            );
          }
        } else if (srcColumns.length > 0 && !srcMeta) {
          push(
            rowSeverity,
            'FIELD_SOURCE_COL_NOT_FOUND',
            rowScope,
            `来源列「${fm.sourceCol}」在当前源表中不存在`,
            '可能是更换了源表或修改了表别名，请重新选择老表列。',
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
          );
        }
      } else if (mode === 'DICT') {
        if (!fm.sourceCol?.trim()) {
          push(rowSeverity, 'FIELD_DICT_SOURCE_EMPTY', rowScope, `${rowLabel}字典翻译未选择来源列`, '请选择需要按码表翻译的老表列。', {
            area: 'field_mapping',
            targetIdx: tIdx,
            rowIdx: rIdx,
            colField: 'source',
          });
        } else if (srcColumns.length > 0 && !srcMeta) {
          push(rowSeverity, 'FIELD_SOURCE_COL_NOT_FOUND', rowScope, `来源列「${fm.sourceCol}」在当前源表中不存在`, '请重新选择老表列。', {
            area: 'field_mapping',
            targetIdx: tIdx,
            rowIdx: rIdx,
            colField: 'source',
          });
        }
        if (!fm.dictCode?.trim()) {
          push(rowSeverity, 'FIELD_DICT_CODE_EMPTY', rowScope, `${rowLabel}未选择字典码表`, '请在「数据清洗 / 字典」列中选择项目字典。', {
            area: 'field_mapping',
            targetIdx: tIdx,
            rowIdx: rIdx,
            colField: 'clean',
          });
        } else if (dicts.length > 0 && !dictCodeSet.has(fm.dictCode.trim())) {
          const ciMatch = dictByCodeLower.get(fm.dictCode.trim().toLowerCase());
          push(
            rowSeverity,
            'FIELD_DICT_NOT_FOUND',
            rowScope,
            ciMatch
              ? `所选字典「${fm.dictCode}」大小写不匹配（应为「${ciMatch.dictCode}」）`
              : `所选字典「${fm.dictCode}」不存在`,
            ciMatch
              ? `后端字典编码严格区分大小写，请将「${fm.dictCode}」修改为精确编码「${ciMatch.dictCode}」。`
              : '该字典可能已被删除，请重新选择有效字典。',
            {
              area: 'field_mapping',
              targetIdx: tIdx,
              rowIdx: rIdx,
              colField: 'clean',
            }
          );
        }
      } else if (mode === 'EXPR') {
        const exprStr = (fm.expr || '').trim();
        if (!exprStr) {
          push(rowSeverity, 'FIELD_EXPR_EMPTY', rowScope, `${rowLabel}自定义公式为空`, '请填写 Aviator 公式，或切换其他取值方式。', {
            area: 'field_mapping',
            targetIdx: tIdx,
            rowIdx: rIdx,
            colField: 'source',
          });
        } else {
          const synErr = quickCheckAviatorSyntax(exprStr, 'expr');
          if (synErr) {
            push(rowSeverity, 'FIELD_EXPR_SYNTAX', rowScope, `${rowLabel}公式语法错误`, synErr, {
              area: 'field_mapping',
              targetIdx: tIdx,
              rowIdx: rIdx,
              colField: 'source',
            });
          }
          for (const refName of extractCtxVarRefs(exprStr)) {
            if (!ctxVarIndexByLower.has(refName.toLowerCase())) {
              push(
                rowSeverity,
                'CTX_VAR_UNDECLARED_REF',
                rowScope,
                `${rowLabel}公式引用了未声明的临时变量「$ctx.${refName}」`,
                `请先在左侧「公共临时变量」中声明 ${refName}，或检查变量名拼写。`,
                { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
              );
            }
          }
          const tgtRefs = extractTargetColRefs(exprStr);
          if (tgtRefs.length > 0) {
            const validDeps: string[] = [];
            for (const refCol of tgtRefs) {
              const refLow = refCol.toLowerCase();
              if (tcLower && refLow === tcLower) {
                push(
                  'error',
                  'TARGET_DERIVE_SELF_REF',
                  rowScope,
                  `目标列「${tcRaw}」禁止引用自身「$tgt.${refCol}」`,
                  `字段公式中引用了自身 $tgt.${refCol}，会导致自循环依赖，请改选本表其他目标列或老表字段。`,
                  { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
                );
              } else if (!rowsByTargetCol.has(refLow)) {
                push(
                  rowSeverity,
                  'TARGET_DERIVE_MISSING_COL',
                  rowScope,
                  `${rowLabel}引用了未映射的本表目标列「$tgt.${refCol}」`,
                  `本表当前字段映射中不存在目标列「${refCol}」，请先为该列配置映射或修改 $tgt. 引用。`,
                  { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
                );
              } else if (tcLower && !validDeps.includes(refLow)) {
                validDeps.push(refLow);
              }
            }
            if (tcLower && validDeps.length > 0 && !tgtDepsByColLower.has(tcLower)) {
              tgtDepsByColLower.set(tcLower, { rowIdx: rIdx, targetCol: tcRaw, deps: validDeps });
            }
          }
          if (explodeAliasWordRe && explodeAliasWordRe.test(exprStr)) {
            explodeAliasUsed = true;
          }
        }
      } else if (mode === 'CONST') {
        if (tgtMeta && tgtMeta.nullable === false && (fm.constVal === undefined || fm.constVal === '')) {
          push(
            'warning',
            'FIELD_CONST_EMPTY_ON_NOT_NULL',
            rowScope,
            `必填列「${tcRaw}」的固定常量为空`,
            'Oracle / 达梦中空字符串等价于 NULL，写入非空列可能触发 NOT NULL 约束错误。',
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
          );
        }
      }

      // 3b-dup. Duplicate source column warning (allowed for intentional 1->N reuse, but warn against accidental duplicates)
      if ((mode === 'DIRECT' || mode === 'DICT') && fm.sourceCol?.trim()) {
        const scKey = normalizeSourceKey(fm.sourceCol);
        const dupSrcRows = rowsBySourceCol.get(scKey);
        if (dupSrcRows && dupSrcRows.length > 1) {
          const displaySrc =
            srcMode === 'SINGLE' && fm.sourceCol.includes('.')
              ? fm.sourceCol.slice(fm.sourceCol.indexOf('.') + 1)
              : fm.sourceCol;
          const rowLabels = dupSrcRows.map((i) => `第 ${i + 1} 行`).join('、');
          push(
            'warning',
            'FIELD_SOURCE_COL_DUPLICATE',
            rowScope,
            `来源列「${displaySrc}」在多行重复使用（${rowLabels}）`,
            '请确认是否是有意将同一老表列写入多个目标列，若为手滑选重请修改。',
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
          );
        }
      }

      // 3c. Transforms whitelist & conflict check
      const trs = fm.transforms || [];
      const unknownTransforms = trs.filter((x) => x && x.trim() && !isKnownTransformOp(x));
      if (unknownTransforms.length > 0) {
        push(
          rowSeverity,
          'FIELD_TRANSFORM_UNKNOWN',
          rowScope,
          `${rowLabel}包含未知清洗算子：${unknownTransforms.join('、')}`,
          '请检查是否存在拼写错误（例如 TRM 应为 TRIM），仅支持内置清洗算子及 TO_DECIMAL(n) / FORMAT_DATE(pattern)。',
          { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'clean' }
        );
      }
      const trSet = new Set(trs.map((x) => x.trim().toUpperCase()));
      for (const [a, b, msg] of CONFLICTING_TRANSFORM_PAIRS) {
        if (trSet.has(a) && trSet.has(b)) {
          push('warning', 'FIELD_TRANSFORM_CONFLICT', rowScope, `${rowLabel}清洗规则互相冲突`, msg, {
            area: 'field_mapping',
            targetIdx: tIdx,
            rowIdx: rIdx,
            colField: 'clean',
          });
        }
      }
      if (tgtMeta && tgtMeta.nullable === false && trSet.has('EMPTY_TO_NULL')) {
        push(
          'warning',
          'FIELD_TRANSFORM_CONFLICT',
          rowScope,
          `必填列「${tcRaw}」勾选了「空串转 NULL」`,
          '目标列为 NOT NULL，空字符串转为 NULL 后写入将触发非空约束异常。',
          { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'clean' }
        );
      }

      // 3d. Length & Type compatibility risk checks (DIRECT / DICT mode)
      if ((mode === 'DIRECT' || mode === 'DICT') && srcMeta && tgtMeta) {
        const srcGrp = normalizeTypeGroup(srcMeta.canonicalType, srcMeta.nativeType);
        const tgtGrp = normalizeTypeGroup(tgtMeta.canonicalType, tgtMeta.nativeType);
        const srcNative = (srcMeta.nativeType || '').toUpperCase();
        const tgtNative = (tgtMeta.nativeType || '').toUpperCase();
        const srcIsLob = srcMeta.canonicalType === 'TEXT' || /(CLOB|TEXT)/.test(srcNative);
        const tgtIsLob = tgtMeta.canonicalType === 'TEXT' || /(CLOB|TEXT)/.test(tgtNative);
        const hasNumTransform =
          trSet.has('TO_INT') ||
          trSet.has('TO_LONG') ||
          trSet.has('TO_DECIMAL') ||
          Array.from(trSet).some((x) => x.startsWith('TO_DECIMAL(')) ||
          trSet.has('YUAN_TO_FEN') ||
          trSet.has('FEN_TO_YUAN');
        const hasDateTransform = Array.from(trSet).some((x) => x.startsWith('FORMAT_DATE'));

        if (mode === 'DIRECT') {
          if (srcIsLob && tgtGrp === 'STRING' && !tgtIsLob && tgtMeta.length && fm.onExceedLen !== 'TRUNCATE') {
            push(
              'warning',
              'FIELD_LENGTH_EXCEED_RISK',
              rowScope,
              `列「${tcRaw}」大文本(${srcMeta.nativeType || 'CLOB/TEXT'})直连定长文本(${tgtMeta.length})`,
              `大字段内容极易超出目标列最大长度(${tgtMeta.length})，若允许截断可将超长处理改为「自动截断」。`,
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'exceed' }
            );
          } else if (
            srcGrp === 'STRING' &&
            tgtGrp === 'STRING' &&
            !tgtIsLob &&
            srcMeta.length &&
            tgtMeta.length &&
            srcMeta.length > tgtMeta.length &&
            fm.onExceedLen !== 'TRUNCATE'
          ) {
            push(
              'warning',
              'FIELD_LENGTH_EXCEED_RISK',
              rowScope,
              `列「${tcRaw}」源长度(${srcMeta.length}) > 目标长度(${tgtMeta.length})`,
              '当前超长处理为「报错留存」，存在超长进入脏数据区的风险；若允许截断可改为「自动截断」。',
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'exceed' }
            );
          } else if (
            srcGrp === 'STRING' &&
            tgtGrp === 'STRING' &&
            !tgtIsLob &&
            srcMeta.charUsed === 'C' &&
            tgtMeta.charUsed === 'B' &&
            srcMeta.length &&
            tgtMeta.length &&
            srcMeta.length >= tgtMeta.length &&
            fm.onExceedLen !== 'TRUNCATE'
          ) {
            push(
              'warning',
              'FIELD_LENGTH_EXCEED_RISK',
              rowScope,
              `列「${tcRaw}」字符语义(${srcMeta.length} CHAR)写入字节语义(${tgtMeta.length} BYTE)`,
              'UTF-8 下每个汉字占 3 字节，含中文时可能超长；建议扩容目标列、改用 CHAR 语义或设为「自动截断」。',
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'exceed' }
            );
          }

          if (srcGrp === 'DATE' && tgtGrp === 'STRING' && !tgtIsLob && tgtMeta.length && tgtMeta.length < 19 && !hasDateTransform && fm.onExceedLen !== 'TRUNCATE') {
            push(
              'warning',
              'FIELD_DATE_TO_SHORT_STRING_RISK',
              rowScope,
              `列「${tcRaw}」日期直连短文本(${tgtMeta.length})可能超长`,
              `日期/时间默认格式化为 19 位 yyyy-MM-dd HH:mm:ss，超出目标列长度(${tgtMeta.length})；建议在数据清洗中勾选 FORMAT_DATE(yyyy-MM-dd) / FORMAT_DATE(yyyyMMdd)，或将超长处理改为「自动截断」。`,
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'clean' }
            );
          } else if (
            srcGrp === 'NUMBER' &&
            tgtGrp === 'STRING' &&
            !tgtIsLob &&
            srcMeta.precision &&
            tgtMeta.length &&
            srcMeta.precision > tgtMeta.length &&
            fm.onExceedLen !== 'TRUNCATE'
          ) {
            push(
              'warning',
              'FIELD_LENGTH_EXCEED_RISK',
              rowScope,
              `列「${tcRaw}」数值精度(${srcMeta.precision}) > 目标文本长度(${tgtMeta.length})`,
              `数值转为字符串后可能超出目标列长度(${tgtMeta.length})，建议确认数值范围、勾选去尾零或设为「自动截断」。`,
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'exceed' }
            );
          } else if (srcGrp === 'STRING' && tgtGrp === 'NUMBER' && !hasNumTransform) {
            push(
              'warning',
              'FIELD_TYPE_MISMATCH_RISK',
              rowScope,
              `列「${tcRaw}」由文本直连数值列`,
              `源列(${srcMeta.nativeType || srcMeta.canonicalType})到目标列(${tgtMeta.nativeType || tgtMeta.canonicalType})，若含非数字/空格易报错，建议加清洗规则或公式转换。`,
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'clean' }
            );
          } else if (srcGrp === 'STRING' && tgtGrp === 'DATE' && !hasDateTransform) {
            push(
              'warning',
              'FIELD_TYPE_MISMATCH_RISK',
              rowScope,
              `列「${tcRaw}」由文本直连日期/时间列`,
              '引擎已自动兼容 yyyy-MM-dd、yyyyMMdd、yyyy/MM/dd、yyyyMMddHHmmss 等常见格式；若为非常规格式可改用自定义公式 parseDate(字段, \'模板\') 转换。',
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
            );
          } else if (srcGrp === 'DATE' && tgtGrp === 'NUMBER') {
            push(
              'warning',
              'FIELD_TYPE_MISMATCH_RISK',
              rowScope,
              `列「${tcRaw}」由日期直连数值列`,
              '日期与数值类型不兼容，建议检查映射关系或改用自定义公式。',
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
            );
          } else if (srcGrp === 'NUMBER' && tgtGrp === 'NUMBER') {
            const srcCanon = (srcMeta.canonicalType || '').toUpperCase();
            const tgtCanon = (tgtMeta.canonicalType || '').toUpperCase();
            if (srcCanon === 'BIGINT' && (tgtCanon === 'INT' || tgtCanon === 'SMALLINT' || tgtCanon === 'TINYINT')) {
              push(
                'warning',
                'FIELD_PRECISION_SHRINK_RISK',
                rowScope,
                `列「${tcRaw}」大整数(${srcCanon})写入更窄整数(${tgtCanon})`,
                '若源数据超出目标整数范围，运行时将触发溢出拦截并进入脏数据区，请确认实际数值区间。',
                { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
              );
            } else if (
              srcMeta.precision &&
              tgtMeta.precision &&
              (srcMeta.precision > tgtMeta.precision || (srcMeta.scale || 0) > (tgtMeta.scale || 0))
            ) {
              push(
                'warning',
                'FIELD_PRECISION_SHRINK_RISK',
                rowScope,
                `列「${tcRaw}」数值精度(${srcMeta.precision},${srcMeta.scale || 0}) > 目标(${tgtMeta.precision},${tgtMeta.scale || 0})`,
                '目标列精度或小数位小于源列，写入时可能报错或被数据库截断，建议确认或加 TO_DECIMAL 清洗。',
                { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'clean' }
              );
            }
          }
        }

        if (
          (srcNative === 'CHAR' || srcNative === 'CHARACTER' || srcNative === 'NCHAR') &&
          !trSet.has('TRIM') &&
          ((mode === 'DIRECT' && tgtGrp === 'STRING' && tgtMeta.length && srcMeta.length && srcMeta.length > tgtMeta.length) ||
            mode === 'DICT')
        ) {
          push(
            'warning',
            'FIELD_CHAR_PADDING_RISK',
            rowScope,
            `列「${tcRaw}」来源为定长 ${srcNative}(${srcMeta.length || ''})`,
            '定长 CHAR 字段通常带有尾部补齐空格，建议在清洗规则中勾选「去首尾空格 (TRIM)」以避免超长或比对偏差。',
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'clean' }
          );
        }
      }

      // 3d-const. CONST length/capacity & type compatibility checks
      if (mode === 'CONST' && tgtMeta && fm.constVal !== undefined && fm.constVal !== '') {
        const constVal = String(fm.constVal);
        const tgtGrp = normalizeTypeGroup(tgtMeta.canonicalType, tgtMeta.nativeType);
        const tgtNative = (tgtMeta.nativeType || '').toUpperCase();
        const tgtIsLob = tgtMeta.canonicalType === 'TEXT' || /(CLOB|TEXT)/.test(tgtNative);
        const isByteSemantic = (tgtMeta.charUsed || '').toUpperCase() === 'B';

        if (tgtGrp === 'STRING' && !tgtIsLob && tgtMeta.length && tgtMeta.length > 0 && fm.onExceedLen !== 'TRUNCATE') {
          const measured = isByteSemantic ? utf8ByteLength(constVal) : constVal.length;
          if (measured > tgtMeta.length) {
            push(
              'warning',
              'FIELD_LENGTH_EXCEED_RISK',
              rowScope,
              `列「${tcRaw}」固定常量长度(${measured} ${isByteSemantic ? 'BYTE' : '字符'}) > 目标容量(${tgtMeta.length})`,
              `当前固定常量「${constVal.slice(0, 24)}${constVal.length > 24 ? '…' : ''}」超出目标列定义长度，请缩短常量值、扩容目标列或将超长处理设为「自动截断」。`,
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
            );
          }
        } else if (tgtGrp === 'NUMBER') {
          const numCandidate = constVal.trim().replace(/,/g, '');
          if (numCandidate && Number.isNaN(Number(numCandidate))) {
            push(
              'warning',
              'FIELD_TYPE_MISMATCH_RISK',
              rowScope,
              `列「${tcRaw}」固定常量「${constVal.slice(0, 20)}」不是有效数值`,
              `目标列类型为 ${tgtMeta.nativeType || tgtMeta.canonicalType}，写入非数字常量将在运行时报错。`,
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
            );
          }
        } else if (tgtGrp === 'BOOLEAN') {
          const low = constVal.trim().toLowerCase();
          if (low && !['true', 'false', '0', '1', 'y', 'n', 'yes', 'no', 't', 'f'].includes(low)) {
            push(
              'warning',
              'FIELD_TYPE_MISMATCH_RISK',
              rowScope,
              `列「${tcRaw}」固定常量「${constVal.slice(0, 20)}」不是合法布尔值`,
              '布尔目标列建议使用 true / false / 1 / 0。',
              { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
            );
          }
        }
      }

      // 3d-dict. DICT target values capacity & type compatibility checks
      if (mode === 'DICT' && tgtMeta && fm.dictCode?.trim()) {
        const dictGroup = dictByCode.get(fm.dictCode.trim());
        if (dictGroup) {
          const tgtGrp = normalizeTypeGroup(tgtMeta.canonicalType, tgtMeta.nativeType);
          const tgtNative = (tgtMeta.nativeType || '').toUpperCase();
          const tgtIsLob = tgtMeta.canonicalType === 'TEXT' || /(CLOB|TEXT)/.test(tgtNative);
          const isByteSemantic = (tgtMeta.charUsed || '').toUpperCase() === 'B';
          const candidateVals: string[] = [];
          for (const item of dictGroup.items || []) {
            if (item && item.targetVal !== undefined && item.targetVal !== null && item.targetVal !== '') {
              candidateVals.push(String(item.targetVal));
            }
          }
          if (fm.defaultVal !== undefined && fm.defaultVal !== '') {
            candidateVals.push(String(fm.defaultVal));
          }

          if (tgtGrp === 'STRING' && !tgtIsLob && tgtMeta.length && tgtMeta.length > 0 && fm.onExceedLen !== 'TRUNCATE') {
            let maxMeasured = 0;
            let maxSample = '';
            for (const cv of candidateVals) {
              const m = isByteSemantic ? utf8ByteLength(cv) : cv.length;
              if (m > maxMeasured) {
                maxMeasured = m;
                maxSample = cv;
              }
            }
            if (maxMeasured > tgtMeta.length) {
              push(
                'warning',
                'FIELD_LENGTH_EXCEED_RISK',
                rowScope,
                `列「${tcRaw}」字典「${dictGroup.dictCode}」目标值最大长度(${maxMeasured} ${isByteSemantic ? 'BYTE' : '字符'}) > 目标容量(${tgtMeta.length})`,
                `字典目标值示例「${maxSample.slice(0, 24)}${maxSample.length > 24 ? '…' : ''}」超出目标列定义长度，建议调整字典码值、扩容目标列或设为「自动截断」。`,
                { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'exceed' }
              );
            }
          } else if (tgtGrp === 'NUMBER') {
            const hasNumTransform =
              trSet.has('TO_INT') ||
              trSet.has('TO_LONG') ||
              trSet.has('TO_DECIMAL') ||
              Array.from(trSet).some((x) => x.startsWith('TO_DECIMAL(')) ||
              trSet.has('YUAN_TO_FEN') ||
              trSet.has('FEN_TO_YUAN');
            if (!hasNumTransform) {
              const badVals = candidateVals.filter((cv) => {
                const s = cv.trim().replace(/,/g, '');
                return s !== '' && Number.isNaN(Number(s));
              });
              if (badVals.length > 0) {
                push(
                  'warning',
                  'FIELD_TYPE_MISMATCH_RISK',
                  rowScope,
                  `列「${tcRaw}」字典「${dictGroup.dictCode}」含非数值目标码值`,
                  `目标列为数值类型 (${tgtMeta.nativeType || tgtMeta.canonicalType})，但字典中存在非数字目标值：${badVals.slice(0, 3).join('、')}${badVals.length > 3 ? ' 等' : ''}。`,
                  { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'clean' }
                );
              }
            }
          }
        }
      }

      // 3e. Primary key strategy consistency check
      const isRowPkCol = Boolean(tgtMeta?.primaryKey || (tCols.length === 0 && tcLower === 'id'));
      if (t.rowExplode?.enabled && isRowPkCol && mode === 'EXPR' && fm.expr?.trim()) {
        const pkExpr = fm.expr.trim();
        const pkCtxRefs = extractCtxVarRefs(pkExpr);
        const usesPerExplodeRowVariance = Boolean(
          (explodeAliasWordRe && explodeAliasWordRe.test(pkExpr)) ||
            /\$(explodeIdx|explodeCol)\b/.test(pkExpr) ||
            /\b(tableSeq|seqNext|snowflake|uuid7_32|uuid7|uuid32|uuid)\s*\(/i.test(pkExpr)
        );
        if (pkCtxRefs.length > 0 && !usesPerExplodeRowVariance) {
          push(
            'error',
            'ROW_EXPLODE_PK_CTX_REF',
            rowScope,
            `行炸裂表主键列「${tcRaw}」引用了行级变量「$ctx.${pkCtxRefs[0]}」`,
            `已开启「一列多值拆成多行（行炸裂）」的目标表每条源记录会拆出多行，主键直接引用行级 $ctx 变量会导致所有拆出行产出完全相同的主键，必然触发数据库唯一主键冲突（UNIQUE_CONFLICT）。请改为字段级独立生成（如 seqNext('${tName}') / tableSeq(...) / snowflake() / uuid7_32() / uuid32()），或在公式中拼接 $explodeIdx / 拆行别名${explodeAlias ? ` ${explodeAlias}` : ''}。`,
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
          );
        }
      }
      if (tgtMeta?.primaryKey) {
        const pkMode = t.pkStrategy?.mode || 'KEEP_SOURCE';
        if (pkMode === 'ALLOC_AUTO_INC' && mode === 'DIRECT') {
          push(
            'warning',
            'PK_STRATEGY_MISMATCH',
            rowScope,
            `主键列「${tcRaw}」策略为重新生成自增，但映射仍直连老表字段`,
            '若需使用系统分配的新递增 ID，请将该列改为「自定义公式」并填 seqNext(\'' + tName + '\') 或 $ctx 变量；若沿用老表 ID，请将上方主键处理改为「沿用老表 ID」。',
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
          );
        } else if (pkMode === 'EXPR' && mode !== 'EXPR') {
          push(
            'warning',
            'PK_STRATEGY_MISMATCH',
            rowScope,
            `主键处理选了「按公式自定义」，但主键列「${tcRaw}」未使用自定义公式`,
            '建议将主键列取值方式切换为「自定义公式」。',
            { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' }
          );
        }
      }
    });

    // 3e-2. Same-table $tgt. dependency cycle detection (Kahn + shortest-cycle DFS path)
    if (tgtDepsByColLower.size > 0) {
      const inDegree = new Map<string, number>();
      const dependents = new Map<string, string[]>();
      const allNodes = new Set<string>();
      tgtDepsByColLower.forEach((entry, colLow) => {
        allNodes.add(colLow);
        entry.deps.forEach((d) => allNodes.add(d));
      });
      allNodes.forEach((n) => {
        inDegree.set(n, tgtDepsByColLower.get(n)?.deps.length || 0);
        dependents.set(n, []);
      });
      tgtDepsByColLower.forEach((entry, colLow) => {
        entry.deps.forEach((depLow) => {
          dependents.get(depLow)!.push(colLow);
        });
      });

      const queue: string[] = [];
      inDegree.forEach((deg, n) => {
        if (deg === 0) queue.push(n);
      });
      while (queue.length > 0) {
        const u = queue.shift()!;
        for (const v of dependents.get(u) || []) {
          const nextDeg = (inDegree.get(v) || 0) - 1;
          inDegree.set(v, nextDeg);
          if (nextDeg === 0) queue.push(v);
        }
      }

      const findCyclePath = (startLow: string): string[] | null => {
        const startName = targetColDisplayByLower.get(startLow) || startLow;
        const visited = new Set<string>();
        const q: Array<{ node: string; path: string[] }> = [];
        for (const d of tgtDepsByColLower.get(startLow)?.deps || []) {
          if (d === startLow) return [startName, startName];
          if (!visited.has(d)) {
            visited.add(d);
            q.push({ node: d, path: [startName, targetColDisplayByLower.get(d) || d] });
          }
        }
        while (q.length > 0) {
          const { node, path } = q.shift()!;
          for (const nxt of tgtDepsByColLower.get(node)?.deps || []) {
            if (nxt === startLow) {
              return [...path, startName];
            }
            if (!visited.has(nxt)) {
              visited.add(nxt);
              q.push({ node: nxt, path: [...path, targetColDisplayByLower.get(nxt) || nxt] });
            }
          }
        }
        return null;
      };

      tgtDepsByColLower.forEach((entry, colLow) => {
        if ((inDegree.get(colLow) || 0) <= 0) return;
        const cyclePath = findCyclePath(colLow);
        if (!cyclePath) return;
        const pathText = cyclePath.join(' → ');
        push(
          'error',
          'TARGET_DERIVE_CYCLE',
          `${tScope} · 第 ${entry.rowIdx + 1} 行`,
          `目标列「${entry.targetCol}」存在本表循环依赖（${pathText}）`,
          `同表目标字段联动构成闭环：${pathText}，运行时无法确定计算先后顺序，请断开环中任意一列的 $tgt. 引用。`,
          { area: 'field_mapping', targetIdx: tIdx, rowIdx: entry.rowIdx, colField: 'source' }
        );
      });
    }

    // 3f. Unused explode alias check
    if (t.rowExplode?.enabled && explodeAlias && IDENTIFIER_RE.test(explodeAlias) && !explodeAliasUsed) {
      push(
        'warning',
        'EXPLODE_ALIAS_UNUSED',
        tScope,
        `拆行别名「${explodeAlias}」尚未在任何字段公式中引用`,
        `启用一列拆多行后，至少应有一列使用「自定义公式」引用 ${explodeAlias}，否则拆出的多行数据内容将完全相同。`,
        { area: 'target', targetIdx: tIdx, field: 'rowExplode' }
      );
    }

    // 3g. Missing NOT NULL columns in target table
    if (tCols.length > 0) {
      const pkMode = t.pkStrategy?.mode || 'KEEP_SOURCE';
      const missingNotNull = tCols.filter((c) => {
        if (c.nullable !== false) return false;
        if (mappedTargetCols.has(c.name.toLowerCase())) return false;
        if (c.autoIncrement) return false;
        if (c.defaultValue !== undefined && c.defaultValue !== null && String(c.defaultValue).trim() !== '') return false;
        // If ALLOC_AUTO_INC and it's PK, omitting it lets DB auto-increment take over
        if (c.primaryKey && pkMode === 'ALLOC_AUTO_INC') return false;
        return true;
      });
      if (missingNotNull.length > 0) {
        missingNotNullByTarget.set(tIdx, missingNotNull);
        const namesPreview = missingNotNull
          .slice(0, 5)
          .map((c) => c.name)
          .join('、');
        push(
          'warning',
          'TARGET_MISSING_NOT_NULL',
          tScope,
          `有 ${missingNotNull.length} 个目标表必填列（NOT NULL）未映射`,
          `缺失列：${namesPreview}${missingNotNull.length > 5 ? ' 等' : ''}。若目标库无默认值，写入时会触发非空约束失败。`,
          { area: 'target_missing_not_null', targetIdx: tIdx, missingCols: missingNotNull.map((c) => c.name) }
        );
      }
    }
  });

  const errors = issues.filter((i) => i.severity === 'error');
  const warnings = issues.filter((i) => i.severity === 'warning');

  return {
    issues,
    errors,
    warnings,
    fieldIssuesByKey,
    targetIssuesByIdx,
    missingNotNullByTarget,
  };
}
