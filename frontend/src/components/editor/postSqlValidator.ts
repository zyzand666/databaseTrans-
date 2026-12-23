export const POST_SQL_MIN_TIMEOUT_SEC = 1;
export const POST_SQL_MAX_TIMEOUT_SEC = 86400;

export interface PostSqlStaticAnalysis {
  isEmpty: boolean;
  statementType: string | null;
  errors: string[];
  warnings: string[];
}

interface SqlToken {
  text: string;
  upper: string;
  depth: number;
  symbol: boolean;
  quoted: boolean;
}

const ALLOWED_TOP_VERBS = new Set(['UPDATE', 'DELETE', 'MERGE', 'INSERT', 'WITH', 'ANALYZE']);
const ALLOWED_WITH_MAIN_VERBS = new Set(['UPDATE', 'DELETE', 'MERGE', 'INSERT']);
const FORBIDDEN_PROC_VERBS = new Set(['CALL', 'EXEC', 'EXECUTE', 'BEGIN', 'DECLARE', 'DO']);
const FORBIDDEN_DDL_DCL_TCL_VERBS = new Set([
  'DROP',
  'TRUNCATE',
  'ALTER',
  'CREATE',
  'GRANT',
  'REVOKE',
  'SHUTDOWN',
  'COMMIT',
  'ROLLBACK',
  'SAVEPOINT',
  'RENAME',
  'LOCK',
  'UNLOCK',
  'PREPARE',
  'DEALLOCATE',
  'COPY',
  'LOAD',
  'IMPORT',
]);
const FORBIDDEN_INNER_KEYWORDS = new Set([
  'DROP',
  'TRUNCATE',
  'ALTER',
  'CREATE',
  'GRANT',
  'REVOKE',
  'SHUTDOWN',
  'COMMIT',
  'ROLLBACK',
  'CALL',
  'EXEC',
  'EXECUTE',
]);

function isIdentPart(ch: string): boolean {
  return /[A-Za-z0-9_$]/.test(ch);
}

function isDollarTagStart(ch: string): boolean {
  return /[A-Za-z_]/.test(ch);
}

function isDollarTagPart(ch: string): boolean {
  return /[A-Za-z0-9_]/.test(ch);
}

/**
 * Single-pass lexical scanner that recognizes string/quoted literals BEFORE comments,
 * so strings like `'a--b'` or `'a/*b'` never swallow following SQL clauses (e.g. WHERE).
 * Also rejects cross-dialect parser differential constructs aligned with backend PostSqlExecutor.
 */
function stripSqlLiteralsAndCommentsStrict(sql: string): { stripped: string; error?: string } {
  const len = sql.length;
  let out = '';
  let i = 0;

  while (i < len) {
    const ch = sql[i];
    const next = i + 1 < len ? sql[i + 1] : '';

    // 1. Oracle alternative quote syntax: q'...' / Q'...' / nq'...' / NQ'...'
    if (
      (ch === 'q' || ch === 'Q') &&
      next === "'" &&
      (i === 0 || !isIdentPart(sql[i - 1]))
    ) {
      return {
        stripped: '',
        error: "不允许使用 Oracle 替代引号语法（q'...' / nq'...'）。",
      };
    }
    if (
      (ch === 'n' || ch === 'N') &&
      (next === 'q' || next === 'Q') &&
      i + 2 < len &&
      sql[i + 2] === "'" &&
      (i === 0 || !isIdentPart(sql[i - 1]))
    ) {
      return {
        stripped: '',
        error: "不允许使用 Oracle 替代引号语法（q'...' / nq'...'）。",
      };
    }

    // 2. Double-quoted or backtick-quoted identifier
    if (ch === '"' || ch === '`') {
      const q = ch;
      i++;
      let closed = false;
      while (i < len) {
        if (sql[i] === q) {
          if (i + 1 < len && sql[i + 1] === q) {
            i += 2;
            continue;
          }
          closed = true;
          i++;
          break;
        }
        i++;
      }
      if (!closed) {
        return { stripped: '', error: `存在未闭合的引号标识符（${q}）。` };
      }
      out += ' "" ';
      continue;
    }

    // 3. Single-quoted string literal (recognised BEFORE comments so 'a--b' stays a literal)
    if (ch === "'") {
      i++;
      let closed = false;
      while (i < len) {
        const cur = sql[i];
        if (cur === '\\') {
          if (i + 1 < len && sql[i + 1] === '\\') {
            i += 2;
            continue;
          }
          if (i + 1 < len && sql[i + 1] === "'") {
            return {
              stripped: '',
              error: "SQL 字符串字面量不允许使用反斜杠转义单引号（\\'），请改用标准双单引号（''）。",
            };
          }
          i++;
          continue;
        }
        if (cur === "'") {
          if (i + 1 < len && sql[i + 1] === "'") {
            i += 2;
            continue;
          }
          closed = true;
          i++;
          break;
        }
        i++;
      }
      if (!closed) {
        return { stripped: '', error: '存在未闭合的单引号字符串字面量。' };
      }
      out += " '' ";
      continue;
    }

    // 4. Reject MySQL '#' line comment
    if (ch === '#') {
      return {
        stripped: '',
        error: "不允许使用 '#' 行注释语法，请使用标准 '--' 注释。",
      };
    }

    // 5. Reject PostgreSQL dollar-quoted strings ($$ / $tag$), while allowing ${placeholder}
    if (ch === '$') {
      if (next === '$') {
        return {
          stripped: '',
          error: '不允许使用 PostgreSQL 美元引号语法（$$）。',
        };
      }
      const prevIsIdent = i > 0 && isIdentPart(sql[i - 1]);
      if (!prevIsIdent && next && isDollarTagStart(next)) {
        let p = i + 2;
        while (p < len && isDollarTagPart(sql[p])) p++;
        if (p < len && sql[p] === '$') {
          return {
            stripped: '',
            error: '不允许使用 PostgreSQL 美元引号语法（$tag$）。',
          };
        }
      }
    }

    // 6. Standard single-line comment -- ...
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < len && sql[i] !== '\n') i++;
      out += ' ';
      continue;
    }

    // 7. Block comment /* ... */ (reject /*! / /*M! conditional comments & nested /*)
    if (ch === '/' && next === '*') {
      const third = i + 2 < len ? sql[i + 2] : '';
      const fourth = i + 3 < len ? sql[i + 3] : '';
      if (third === '!' || ((third === 'M' || third === 'm') && fourth === '!')) {
        return {
          stripped: '',
          error: '不允许使用 MySQL/MariaDB 条件注释（/*! ... */ 或 /*M! ... */）。',
        };
      }
      i += 2;
      let closed = false;
      while (i < len) {
        if (sql[i] === '/' && i + 1 < len && sql[i + 1] === '*') {
          return {
            stripped: '',
            error: '不允许使用嵌套块注释（/* ... /* ... */）。',
          };
        }
        if (sql[i] === '*' && i + 1 < len && sql[i + 1] === '/') {
          closed = true;
          i += 2;
          break;
        }
        i++;
      }
      if (!closed) {
        return { stripped: '', error: '存在未闭合的块注释（/* ... */）。' };
      }
      out += ' ';
      continue;
    }

    out += ch;
    i++;
  }

  return { stripped: out };
}

function tokenizeStripped(strippedSql: string): SqlToken[] {
  const out: SqlToken[] = [];
  const len = strippedSql.length;
  let i = 0;
  let depth = 0;

  while (i < len) {
    const ch = strippedSql[i];
    if (/\s/.test(ch)) {
      i++;
      continue;
    }
    if (ch === "'" && i + 1 < len && strippedSql[i + 1] === "'") {
      out.push({ text: "''", upper: "''", depth, symbol: false, quoted: true });
      i += 2;
      continue;
    }
    if (ch === '"' && i + 1 < len && strippedSql[i + 1] === '"') {
      out.push({ text: '""', upper: '""', depth, symbol: false, quoted: true });
      i += 2;
      continue;
    }
    // Preserve ${placeholder} as a single identifier token
    if (ch === '$' && i + 1 < len && strippedSql[i + 1] === '{') {
      const close = strippedSql.indexOf('}', i + 2);
      if (close > i) {
        const text = strippedSql.slice(i, close + 1);
        out.push({ text, upper: text.toUpperCase(), depth, symbol: false, quoted: false });
        i = close + 1;
        continue;
      }
    }
    if (ch === '(') {
      out.push({ text: '(', upper: '(', depth, symbol: true, quoted: false });
      depth++;
      i++;
      continue;
    }
    if (ch === ')') {
      depth = Math.max(0, depth - 1);
      out.push({ text: ')', upper: ')', depth, symbol: true, quoted: false });
      i++;
      continue;
    }
    if (/[A-Za-z0-9_$]/.test(ch)) {
      const start = i++;
      while (i < len && /[A-Za-z0-9_$]/.test(strippedSql[i])) i++;
      const text = strippedSql.slice(start, i);
      out.push({ text, upper: text.toUpperCase(), depth, symbol: false, quoted: false });
      continue;
    }
    out.push({ text: ch, upper: ch, depth, symbol: true, quoted: false });
    i++;
  }

  return out;
}

function skipBalancedParens(tokens: SqlToken[], openIdx: number): number {
  const targetDepth = tokens[openIdx].depth;
  let i = openIdx + 1;
  while (i < tokens.length) {
    const tk = tokens[i];
    if (tk.symbol && tk.text === ')' && tk.depth === targetDepth) {
      return i + 1;
    }
    i++;
  }
  return -1;
}

function locateWithMainVerbIndex(tokens: SqlToken[]): number {
  const n = tokens.length;
  let i = 1; // skip WITH
  if (i < n && !tokens[i].symbol && !tokens[i].quoted && tokens[i].upper === 'RECURSIVE') {
    i++;
  }
  let cteCount = 0;
  while (i < n) {
    // CTE name
    if (tokens[i].symbol) return -1;
    i++;
    // Optional column list: (col1, col2)
    if (i < n && tokens[i].symbol && tokens[i].text === '(' && tokens[i].depth === 0) {
      i = skipBalancedParens(tokens, i);
      if (i < 0) return -1;
    }
    // Required AS keyword
    if (i >= n || tokens[i].symbol || tokens[i].quoted || tokens[i].upper !== 'AS') {
      return -1;
    }
    i++;
    // Optional [NOT] MATERIALIZED
    if (i < n && !tokens[i].symbol && !tokens[i].quoted && tokens[i].upper === 'NOT') {
      i++;
      if (i < n && !tokens[i].symbol && !tokens[i].quoted && tokens[i].upper === 'MATERIALIZED') {
        i++;
      } else {
        return -1;
      }
    } else if (i < n && !tokens[i].symbol && !tokens[i].quoted && tokens[i].upper === 'MATERIALIZED') {
      i++;
    }
    // Required CTE body (...)
    if (i >= n || !tokens[i].symbol || tokens[i].text !== '(' || tokens[i].depth !== 0) {
      return -1;
    }
    i = skipBalancedParens(tokens, i);
    if (i < 0) return -1;
    cteCount++;
    if (i < n && tokens[i].symbol && tokens[i].text === ',' && tokens[i].depth === 0) {
      i++;
      continue;
    }
    break;
  }
  return cteCount > 0 && i < n ? i : -1;
}

export function analyzePostSqlStatic(
  sql: string | undefined | null,
  timeoutSec?: number | null
): PostSqlStaticAnalysis {
  const errors: string[] = [];
  const warnings: string[] = [];

  if (timeoutSec !== undefined && timeoutSec !== null) {
    if (
      typeof timeoutSec !== 'number' ||
      !Number.isFinite(timeoutSec) ||
      !Number.isInteger(timeoutSec) ||
      timeoutSec < POST_SQL_MIN_TIMEOUT_SEC ||
      timeoutSec > POST_SQL_MAX_TIMEOUT_SEC
    ) {
      errors.push(
        `超时时间必须为 ${POST_SQL_MIN_TIMEOUT_SEC} ~ ${POST_SQL_MAX_TIMEOUT_SEC} 秒之间的整数（当前值：${timeoutSec}）。`
      );
    }
  }

  const rawSql = (sql ?? '').trim();
  if (!rawSql) {
    return {
      isEmpty: true,
      statementType: null,
      errors,
      warnings,
    };
  }

  const scan = stripSqlLiteralsAndCommentsStrict(rawSql);
  if (scan.error) {
    errors.push(scan.error);
    return {
      isEmpty: false,
      statementType: null,
      errors,
      warnings,
    };
  }

  let core = scan.stripped.trim();
  if (!core) {
    errors.push('后置清洗 SQL 仅包含注释或空白，缺少有效 SQL 语句。');
    return {
      isEmpty: false,
      statementType: null,
      errors,
      warnings,
    };
  }

  // Allow at most ONE trailing semicolon
  if (core.endsWith(';')) {
    core = core.slice(0, -1).trim();
  }
  if (!core) {
    errors.push('后置清洗 SQL 缺少有效 SQL 语句。');
    return {
      isEmpty: false,
      statementType: null,
      errors,
      warnings,
    };
  }
  if (core.includes(';')) {
    errors.push('每个步骤仅允许配置单条清洗 SQL，禁止使用分号分隔多条语句（请拆分为多个步骤）。');
    return {
      isEmpty: false,
      statementType: null,
      errors,
      warnings,
    };
  }

  const tokens = tokenizeStripped(core);
  if (tokens.length === 0) {
    errors.push('后置清洗 SQL 缺少有效 SQL 语句。');
    return {
      isEmpty: false,
      statementType: null,
      errors,
      warnings,
    };
  }

  const first = tokens[0];
  if (first.symbol || first.quoted) {
    errors.push('后置清洗 SQL 必须以合法 DML 关键字开头（UPDATE / DELETE / MERGE / INSERT / WITH / ANALYZE）。');
    return {
      isEmpty: false,
      statementType: null,
      errors,
      warnings,
    };
  }

  const topVerb = first.upper;
  let statementType: string | null = topVerb;

  if (FORBIDDEN_PROC_VERBS.has(topVerb)) {
    errors.push(
      `暂不支持存储过程或匿名块（${topVerb}），仅支持单条 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE 语句。`
    );
    return { isEmpty: false, statementType, errors, warnings };
  }
  if (topVerb === 'SELECT') {
    errors.push('禁止纯 SELECT 查询语句（无清洗写入意义），仅允许 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE。');
    return { isEmpty: false, statementType, errors, warnings };
  }
  if (FORBIDDEN_DDL_DCL_TCL_VERBS.has(topVerb)) {
    errors.push(
      `出于安全管控要求，禁止执行 ${topVerb} 语句，仅允许单条 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE。`
    );
    return { isEmpty: false, statementType, errors, warnings };
  }
  if (!ALLOWED_TOP_VERBS.has(topVerb)) {
    errors.push(`不支持以「${topVerb}」开头的语句，仅允许 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE。`);
    return { isEmpty: false, statementType, errors, warnings };
  }

  let effectiveMainVerb = topVerb;
  let mainVerbIdx = 0;

  if (topVerb === 'WITH') {
    const resolvedIdx = locateWithMainVerbIndex(tokens);
    if (resolvedIdx < 0 || resolvedIdx >= tokens.length) {
      errors.push('WITH 公用表表达式（CTE）语法不完整，后方必须紧跟 UPDATE / DELETE / INSERT / MERGE 语句。');
      return { isEmpty: false, statementType, errors, warnings };
    }
    const mainTok = tokens[resolvedIdx];
    if (mainTok.symbol || mainTok.quoted) {
      errors.push('WITH 后必须紧跟 UPDATE / DELETE / INSERT / MERGE 语句。');
      return { isEmpty: false, statementType, errors, warnings };
    }
    const mainVerb = mainTok.upper;
    if (mainVerb === 'SELECT') {
      errors.push('禁止纯 WITH ... SELECT 查询语句（无清洗意义），WITH 后仅允许 UPDATE / DELETE / INSERT / MERGE。');
      return { isEmpty: false, statementType: 'WITH_SELECT', errors, warnings };
    }
    if (!ALLOWED_WITH_MAIN_VERBS.has(mainVerb)) {
      errors.push(`WITH 后不支持「${mainVerb}」语句，仅允许 UPDATE / DELETE / INSERT / MERGE。`);
      return { isEmpty: false, statementType: `WITH_${mainVerb}`, errors, warnings };
    }
    statementType = `WITH_${mainVerb}`;
    effectiveMainVerb = mainVerb;
    mainVerbIdx = resolvedIdx;
  }

  // Secondary scan for embedded forbidden DDL/DCL/TCL/proc/file-export keywords
  for (let i = 0; i < tokens.length; i++) {
    const tk = tokens[i];
    if (tk.quoted || tk.symbol) continue;

    // Allow qualified column/member names like t.create / t.drop / t.call / t.truncate
    const prevTok = i > 0 ? tokens[i - 1] : null;
    const isQualifiedMember = Boolean(prevTok && prevTok.symbol && prevTok.text === '.');

    if (!isQualifiedMember && FORBIDDEN_INNER_KEYWORDS.has(tk.upper)) {
      // Allow numeric TRUNCATE(x, d) function call
      const nextTok = i + 1 < tokens.length ? tokens[i + 1] : null;
      if (tk.upper === 'TRUNCATE' && nextTok && nextTok.symbol && nextTok.text === '(') {
        continue;
      }
      errors.push(`检测到受限关键字「${tk.upper}」，后置清洗 SQL 禁止包含 DDL / 权限 / 事务控制 / 存储过程调用。`);
      return { isEmpty: false, statementType, errors, warnings };
    }

    if (tk.upper === 'INTO' && i + 1 < tokens.length && !tokens[i + 1].quoted) {
      const nextUp = tokens[i + 1].upper;
      if (nextUp === 'OUTFILE' || nextUp === 'DUMPFILE') {
        errors.push(`检测到受限子句 INTO ${nextUp}，已拒绝执行。`);
        return { isEmpty: false, statementType, errors, warnings };
      }
    }
  }

  // Top-level (depth === 0) WHERE check for UPDATE / DELETE / WITH_UPDATE / WITH_DELETE
  if (effectiveMainVerb === 'UPDATE' || effectiveMainVerb === 'DELETE') {
    let hasTopLevelWhere = false;
    for (let i = mainVerbIdx + 1; i < tokens.length; i++) {
      const tk = tokens[i];
      if (tk.depth === 0 && !tk.quoted && !tk.symbol && tk.upper === 'WHERE') {
        hasTopLevelWhere = true;
        break;
      }
    }
    if (!hasTopLevelWhere) {
      warnings.push('检测到无 WHERE 条件的整表更新/删除，执行时将作用于整张目标表，请确认是否符合预期。');
    }
  }

  return {
    isEmpty: false,
    statementType,
    errors,
    warnings,
  };
}
