import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Button, Modal, Popover, Select, Space, Tooltip, message } from 'antd';
import {
  AlignLeft,
  Check,
  Copy,
  Database,
  Eye,
  Maximize2,
  Sparkles,
  Terminal,
} from 'lucide-react';
import { EditorState } from '@codemirror/state';
import {
  EditorView,
  highlightActiveLine,
  highlightActiveLineGutter,
  keymap,
  lineNumbers,
  placeholder as cmPlaceholder,
  tooltips,
} from '@codemirror/view';
import { defaultKeymap, history, historyKeymap, indentWithTab } from '@codemirror/commands';
import {
  HighlightStyle,
  StreamLanguage,
  bracketMatching,
  syntaxHighlighting,
} from '@codemirror/language';
import {
  acceptCompletion,
  autocompletion,
  closeBrackets,
  closeBracketsKeymap,
  closeCompletion,
  completionKeymap,
  completionStatus,
  pickedCompletion,
  startCompletion,
  type Completion,
  type CompletionContext,
  type CompletionResult,
  type CompletionSource,
} from '@codemirror/autocomplete';
import { tags as t } from '@lezer/highlight';
import type { TableSummary } from '../../types/migrator';
import { copyTextToClipboard } from '../../utils/clipboard';
import {
  buildTableSelectOptions,
  filterDualOption,
  formatColumnType,
  renderDualOption,
} from '../ui/MetaSelectOptions';
import {
  computeWordEndTo,
  detectSqlCursorContext,
  extractSqlTableRefs,
  isInsideSqlLiteralOrComment,
  type SqlTableRef,
} from './expressionCompletions';

const SQL_KEYWORDS = new Set([
  'SELECT', 'FROM', 'WHERE', 'LEFT', 'RIGHT', 'INNER', 'OUTER', 'FULL', 'CROSS', 'JOIN',
  'ON', 'AS', 'AND', 'OR', 'NOT', 'IN', 'IS', 'NULL', 'BETWEEN', 'LIKE', 'ILIKE', 'EXISTS',
  'CASE', 'WHEN', 'THEN', 'ELSE', 'END', 'GROUP', 'BY', 'HAVING', 'ORDER', 'ASC', 'DESC',
  'LIMIT', 'OFFSET', 'FETCH', 'FIRST', 'NEXT', 'ROWS', 'ONLY', 'UNION', 'ALL', 'DISTINCT',
  'WITH', 'RECURSIVE', 'OVER', 'PARTITION', 'CAST', 'TRUE', 'FALSE', 'USING', 'TOP',
  'ROWNUM', 'DUAL', 'PRIOR', 'CONNECT', 'START', 'NULLS', 'LAST', 'FILTER', 'WINDOW',
  // DML keywords
  'UPDATE', 'SET', 'DELETE', 'MERGE', 'INTO', 'VALUES', 'INSERT', 'ANALYZE', 'MATCHED', 'TABLE',
]);

const DML_KEYWORDS = new Set([
  'UPDATE', 'SET', 'DELETE', 'MERGE', 'INTO', 'VALUES', 'INSERT', 'ANALYZE', 'USING', 'MATCHED',
]);

const SQL_FUNCTIONS = new Set([
  'COUNT', 'SUM', 'AVG', 'MIN', 'MAX', 'COALESCE', 'NVL', 'NVL2', 'DECODE', 'NULLIF',
  'IFNULL', 'SUBSTR', 'SUBSTRING', 'TRIM', 'LTRIM', 'RTRIM', 'UPPER', 'LOWER', 'LENGTH',
  'LEN', 'CHAR_LENGTH', 'CONCAT', 'CONCAT_WS', 'REPLACE', 'REGEXP_REPLACE', 'REGEXP_SUBSTR',
  'TO_CHAR', 'TO_DATE', 'TO_NUMBER', 'TO_TIMESTAMP', 'SYSDATE', 'SYSTIMESTAMP',
  'CURRENT_DATE', 'CURRENT_TIMESTAMP', 'NOW', 'ROUND', 'FLOOR', 'CEIL', 'CEILING', 'ABS',
  'MOD', 'ROW_NUMBER', 'RANK', 'DENSE_RANK', 'LAG', 'LEAD', 'FIRST_VALUE', 'LAST_VALUE',
  'LISTAGG', 'STRING_AGG', 'GROUP_CONCAT', 'GREATEST', 'LEAST', 'INSTR', 'LPAD', 'RPAD',
  'EXTRACT', 'TRUNC', 'DATE_TRUNC', 'DATE_FORMAT', 'STR_TO_DATE', 'CONVERT', 'WM_CONCAT',
]);

interface SqlParserState {
  inBlockComment: boolean;
}

const sqlStreamLanguage = StreamLanguage.define<SqlParserState>({
  startState: () => ({ inBlockComment: false }),
  token(stream, state) {
    if (state.inBlockComment) {
      if (stream.match(/.*?\*\//)) {
        state.inBlockComment = false;
      } else {
        stream.skipToEnd();
      }
      return 'comment';
    }

    if (stream.eatSpace()) return null;

    // Single-line comment --
    if (stream.match(/^--.*/)) {
      return 'comment';
    }

    // Block comment /* ... */
    if (stream.match(/^\/\*/)) {
      if (!stream.match(/.*?\*\//)) {
        state.inBlockComment = true;
        stream.skipToEnd();
      }
      return 'comment';
    }

    const ch = stream.peek();

    // Single-quoted string literal (supports SQL '' escape)
    if (ch === "'") {
      stream.next();
      while (!stream.eol()) {
        const c = stream.next();
        if (c === "'") {
          if (stream.peek() === "'") {
            stream.next();
          } else {
            break;
          }
        }
      }
      return 'string';
    }

    // Double-quoted or backtick identifier
    if (ch === '"' || ch === '`') {
      const q = stream.next();
      while (!stream.eol()) {
        if (stream.next() === q) break;
      }
      return 'attributeName';
    }

    // Numbers
    if (stream.match(/^\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/)) {
      return 'number';
    }

    // Operators
    if (stream.match(/^(?:<>|!=|<=|>=|\|\||::|[=<>+\-*/%])/)) {
      return 'operator';
    }

    // Punctuation
    if (stream.match(/^[(),.;]/)) {
      return 'punctuation';
    }

    // Words (keywords / functions / identifiers)
    if (stream.match(/^[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*/)) {
      const upper = stream.current().toUpperCase();
      if (SQL_KEYWORDS.has(upper)) {
        return 'keyword';
      }
      if (SQL_FUNCTIONS.has(upper) || stream.match(/^\s*(?=\()/, false)) {
        return 'function';
      }
      return 'variableName';
    }

    stream.next();
    return null;
  },
  tokenTable: {
    function: t.function(t.variableName),
    attributeName: t.attributeName,
  },
});

const darkSqlHighlightStyle = HighlightStyle.define([
  { tag: t.keyword, color: '#c084fc', fontWeight: '600' },
  { tag: t.function(t.variableName), color: '#38bdf8', fontWeight: '500' },
  { tag: t.string, color: '#34d399' },
  { tag: t.number, color: '#fbbf24' },
  { tag: t.attributeName, color: '#fde68a' },
  { tag: t.comment, color: '#71717a', fontStyle: 'italic' },
  { tag: t.operator, color: '#a1a1aa', fontWeight: '500' },
  { tag: t.punctuation, color: '#71717a' },
  { tag: t.variableName, color: '#f4f4f5' },
]);

function buildDarkSqlTheme(minHeight: number, maxHeight?: number) {
  return EditorView.theme(
    {
      '&.cm-editor': {
        backgroundColor: '#09090b',
        color: '#e4e4e7',
        fontFamily: 'var(--font-mono)',
        fontSize: '12.5px',
        lineHeight: '1.6',
        height: '100%',
      },
      '.cm-scroller': {
        minHeight: `${minHeight}px`,
        ...(maxHeight ? { maxHeight: `${maxHeight}px` } : {}),
        height: '100%',
        overflow: 'auto',
        fontFamily: 'var(--font-mono)',
      },
      '.cm-content': {
        padding: '10px 8px',
        caretColor: '#60a5fa',
      },
      '.cm-gutters': {
        backgroundColor: '#09090b',
        color: '#52525b',
        borderRight: '1px solid #27272a',
        paddingRight: '4px',
        userSelect: 'none',
      },
      '.cm-activeLineGutter': {
        backgroundColor: '#18181b',
        color: '#a1a1aa',
      },
      '.cm-activeLine': {
        backgroundColor: 'rgba(39, 39, 42, 0.45)',
      },
      '.cm-cursor, .cm-dropCursor': {
        borderLeftColor: '#60a5fa',
        borderLeftWidth: '1.8px',
      },
      '&.cm-focused .cm-selectionBackground, .cm-selectionBackground, .cm-content ::selection': {
        backgroundColor: 'rgba(37, 99, 235, 0.35)',
      },
      '.cm-matchingBracket': {
        backgroundColor: 'rgba(56, 189, 248, 0.2)',
        outline: '1px solid rgba(56, 189, 248, 0.5)',
        borderRadius: '2px',
      },
      '.cm-placeholder': {
        color: '#52525b',
        fontStyle: 'normal',
      },
    },
    { dark: true }
  );
}

/** Lightweight, safe SQL formatter that preserves string literals and comments. */
function formatSqlReadable(raw: string): string {
  const trimmed = (raw || '').trim();
  if (!trimmed) return trimmed;
  // Tokenize preserving strings and comments
  const tokens: Array<{ type: 'code' | 'literal'; text: string }> = [];
  const regex = /('(?:''|[^'])*'|"(?:""|[^"])*"|--[^\n]*|\/\*[\s\S]*?\*\/)/g;
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  while ((match = regex.exec(trimmed)) !== null) {
    if (match.index > lastIndex) {
      tokens.push({ type: 'code', text: trimmed.slice(lastIndex, match.index) });
    }
    tokens.push({ type: 'literal', text: match[0] });
    lastIndex = regex.lastIndex;
  }
  if (lastIndex < trimmed.length) {
    tokens.push({ type: 'code', text: trimmed.slice(lastIndex) });
  }

  const formatted = tokens
    .map((tok) => {
      if (tok.type === 'literal') return tok.text;
      let s = tok.text.replace(/[ \t\r\n]+/g, ' ');
      s = s.replace(
        /\b(SELECT|MERGE\s+INTO|INSERT\s+INTO|DELETE\s+FROM|WHEN\s+NOT\s+MATCHED(?:\s+THEN)?|WHEN\s+MATCHED(?:\s+THEN)?|ANALYZE\s+TABLE|UPDATE|SET|DELETE|MERGE|INSERT|VALUES|USING|ANALYZE|INTO|MATCHED|FROM|WHERE|LEFT\s+(?:OUTER\s+)?JOIN|RIGHT\s+(?:OUTER\s+)?JOIN|INNER\s+JOIN|FULL\s+(?:OUTER\s+)?JOIN|CROSS\s+JOIN|JOIN|GROUP\s+BY|ORDER\s+BY|HAVING|UNION\s+ALL|UNION|LIMIT|OFFSET|FETCH\s+FIRST)\b/gi,
        (kw) => `\n${kw.replace(/\s+/g, ' ').toUpperCase()}`
      );
      s = s.replace(/\b(AND|OR)\b/gi, (kw) => `\n  ${kw.toUpperCase()}`);
      return s;
    })
    .join('')
    .replace(/^\n+/, '')
    .replace(/\n[ \t]+\n/g, '\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim();

  return formatted;
}

export interface SqlTableColumnOption {
  name: string;
  comment?: string;
  nativeType?: string;
  canonicalType?: string;
  length?: number;
  charLength?: number;
  charUsed?: string;
  precision?: number;
  scale?: number;
  nullable?: boolean;
  primaryKey?: boolean;
}

type SqlColumnLoader = (tableName: string, schema?: string) => Promise<SqlTableColumnOption[]>;

interface SqlColCacheStore {
  entries: Map<string, { cols: SqlTableColumnOption[]; expiresAt: number }>;
  inFlight: Map<string, Promise<SqlTableColumnOption[]>>;
}

const sqlColCacheMap = new WeakMap<SqlColumnLoader, SqlColCacheStore>();
const SQL_COL_CACHE_TTL_MS = 60_000;
const SQL_COL_ERROR_TTL_MS = 5_000;
const SQL_COL_CACHE_MAX = 120;

function getSqlColStore(loader: SqlColumnLoader): SqlColCacheStore {
  let store = sqlColCacheMap.get(loader);
  if (!store) {
    store = { entries: new Map(), inFlight: new Map() };
    sqlColCacheMap.set(loader, store);
  }
  return store;
}

async function loadSqlTableColumnsCached(
  loader: SqlColumnLoader | undefined,
  tableName: string,
  schema: string | undefined,
  defaultSchema: string | undefined
): Promise<SqlTableColumnOption[]> {
  if (!loader || !tableName.trim()) return [];
  const effSchema = schema || defaultSchema;
  const key = `${(effSchema || '').trim().toLowerCase()}::${tableName.trim().toLowerCase()}`;
  const store = getSqlColStore(loader);
  const hit = store.entries.get(key);
  if (hit) {
    if (Date.now() <= hit.expiresAt) {
      return hit.cols;
    }
    store.entries.delete(key);
  }
  const existing = store.inFlight.get(key);
  if (existing) return existing;

  const putEntry = (cols: SqlTableColumnOption[], ttlMs: number) => {
    if (store.entries.size >= SQL_COL_CACHE_MAX) {
      const firstKey = store.entries.keys().next().value;
      if (firstKey !== undefined) store.entries.delete(firstKey);
    }
    store.entries.set(key, { cols, expiresAt: Date.now() + ttlMs });
  };

  const p = Promise.resolve()
    .then(() => loader(tableName, effSchema))
    .then((cols) => {
      const list = Array.isArray(cols) ? cols : [];
      putEntry(list, list.length > 0 ? SQL_COL_CACHE_TTL_MS : SQL_COL_ERROR_TTL_MS);
      return list;
    })
    .catch(() => {
      putEntry([], SQL_COL_ERROR_TTL_MS);
      return [];
    })
    .finally(() => {
      store.inFlight.delete(key);
    });
  store.inFlight.set(key, p);
  return p;
}

function sqlMatchScore(query: string, primary: string, secondary?: string, extra?: string): number | null {
  const q = query.trim().toLowerCase();
  if (!q) return 0;
  const p = primary.toLowerCase();
  if (p === q) return 100;
  if (p.startsWith(q)) return 80;
  if (p.includes(q)) return 55;
  const qCompact = q.replace(/[_\s-]+/g, '');
  const pCompact = p.replace(/[_\s-]+/g, '');
  if (qCompact) {
    if (pCompact === qCompact) return 75;
    if (pCompact.startsWith(qCompact)) return 65;
    if (pCompact.includes(qCompact)) return 48;
  }
  if (secondary) {
    const s = secondary.toLowerCase();
    if (s.includes(q) || (qCompact && s.replace(/[_\s-]+/g, '').includes(qCompact))) return 40;
  }
  if (extra) {
    const e = extra.toLowerCase();
    if (e.includes(q) || (qCompact && e.replace(/[_\s-]+/g, '').includes(qCompact))) return 32;
  }
  return null;
}

function getSqlColMatchExtra(col: SqlTableColumnOption): string {
  const typeText = formatColumnType(col) || col.nativeType || '';
  return col.primaryKey ? `${typeText} pk 主键`.trim() : typeText;
}

function formatSqlColDetail(col: SqlTableColumnOption, tableLabel?: string): string {
  const typeText = formatColumnType(col) || col.nativeType || '';
  const parts: string[] = [];
  if (typeText) parts.push(typeText);
  if (col.primaryKey) parts.push('PK');
  if (col.comment) parts.push(col.comment);
  if (tableLabel) parts.push(tableLabel);
  return parts.join(' · ') || '列';
}

const DML_PLACEHOLDER_OPTIONS: Array<{ token: string; name: string; detail: string }> = [
  { token: '${targetTable}', name: 'targetTable', detail: '当前目标表名占位符' },
  { token: '${targetSchema}', name: 'targetSchema', detail: '目标 Schema 名占位符' },
  { token: '${batchNo}', name: 'batchNo', detail: '当前批次号占位符' },
];

function isTargetTablePlaceholderRef(ref: SqlTableRef): boolean {
  return /^\$\{targetTable\}$/i.test(ref.tableName.trim());
}

function resolveCanonicalSqlTable(
  rawTable: string,
  explicitSchema: string | undefined,
  tables: TableSummary[],
  defaultSchema?: string
): { tableName: string; schema?: string } | null {
  const cleanTable = rawTable.trim();
  if (!cleanTable) return null;
  if (tables.length > 0) {
    const lower = cleanTable.toLowerCase();
    const matched = tables.find((tbl) => {
      const tLower = tbl.tableName.toLowerCase();
      if (tLower === lower) return true;
      const dotIdx = tLower.indexOf('.');
      return dotIdx >= 0 && tLower.slice(dotIdx + 1) === lower;
    });
    if (matched) {
      return { tableName: matched.tableName, schema: explicitSchema || matched.schema || defaultSchema };
    }
    if (explicitSchema && (!defaultSchema || explicitSchema.toLowerCase() !== defaultSchema.toLowerCase())) {
      if (/^[A-Za-z_][A-Za-z0-9_$]*$/.test(cleanTable)) {
        return { tableName: cleanTable, schema: explicitSchema };
      }
    }
    return null;
  }
  if (/^[A-Za-z_][A-Za-z0-9_$]*$/.test(cleanTable) && cleanTable.length >= 2) {
    return { tableName: cleanTable, schema: explicitSchema || defaultSchema };
  }
  return null;
}

interface InnerCodeMirrorProps {
  value: string;
  onChange: (next: string) => void;
  placeholder?: string;
  mode: 'query' | 'dml';
  tableRoleLabel?: string;
  minHeight: number;
  maxHeight?: number;
  tables: TableSummary[];
  sourceColumns: SqlTableColumnOption[];
  defaultSchema?: string;
  loadTableColumns?: SqlColumnLoader;
  keywordAndFuncCompletions: Completion[];
  viewRefOut?: React.MutableRefObject<EditorView | null>;
}

function InnerSqlCodeMirror({
  value,
  onChange,
  placeholder,
  mode,
  tableRoleLabel,
  minHeight,
  maxHeight,
  tables,
  sourceColumns,
  defaultSchema,
  loadTableColumns,
  keywordAndFuncCompletions,
  viewRefOut,
}: InnerCodeMirrorProps) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const onChangeRef = useRef(onChange);
  onChangeRef.current = onChange;
  const metaRef = useRef({
    mode,
    tableRoleLabel,
    tables,
    sourceColumns,
    defaultSchema,
    loadTableColumns,
    keywordAndFuncCompletions,
  });
  metaRef.current = {
    mode,
    tableRoleLabel,
    tables,
    sourceColumns,
    defaultSchema,
    loadTableColumns,
    keywordAndFuncCompletions,
  };

  useEffect(() => {
    if (!hostRef.current) return;

    const loadRefsCols = async (refs: SqlTableRef[]) => {
      const { tables: tbls, defaultSchema: defSchema, loadTableColumns: loader } = metaRef.current;
      if (!loader || refs.length === 0) return [];
      const resolved = refs
        .filter((ref) => !isTargetTablePlaceholderRef(ref))
        .map((ref) => {
          const normSchema =
            ref.schema && /^\$\{targetSchema\}$/i.test(ref.schema.trim()) ? undefined : ref.schema;
          return {
            ref,
            canonical: resolveCanonicalSqlTable(ref.tableName, normSchema, tbls, defSchema),
          };
        })
        .filter((x): x is { ref: SqlTableRef; canonical: { tableName: string; schema?: string } } => x.canonical !== null);
      if (resolved.length === 0) return [];
      return Promise.all(
        resolved.map(async ({ ref, canonical }) => {
          const cols = await loadSqlTableColumnsCached(loader, canonical.tableName, canonical.schema, defSchema);
          return { ref, tableName: canonical.tableName, cols };
        })
      );
    };

    const completionSource: CompletionSource = async (ctx: CompletionContext): Promise<CompletionResult | null> => {
      const {
        mode: curMode,
        tableRoleLabel: customTableRoleLabel,
        tables: curTables,
        sourceColumns: curSourceCols,
        defaultSchema: curDefSchema,
        keywordAndFuncCompletions: kwAndFn,
      } = metaRef.current;
      const tableRoleLabel = customTableRoleLabel || (curMode === 'dml' ? '目标库表' : '老库表');
      const fullSql = ctx.state.doc.toString();
      const sqlBefore = ctx.state.doc.sliceString(0, ctx.pos);

      // 0. Post-SQL ${...} placeholder completion (DML mode)
      if (curMode === 'dml') {
        const phMatch = ctx.matchBefore(/\$\{[A-Za-z0-9_]*$/);
        if (phMatch) {
          const q = phMatch.text.slice(2);
          const ahead = ctx.state.doc.sliceString(ctx.pos, Math.min(ctx.state.doc.length, ctx.pos + 64));
          const tailMatch = ahead.match(/^[A-Za-z0-9_]*\}?/);
          const replaceTo = ctx.pos + (tailMatch ? tailMatch[0].length : 0);
          const scoredPh: Array<{ comp: Completion; score: number }> = [];
          for (const ph of DML_PLACEHOLDER_OPTIONS) {
            const sc = sqlMatchScore(q, ph.name, ph.detail);
            if (sc === null) continue;
            scoredPh.push({
              score: sc + 150,
              comp: {
                label: ph.token,
                type: 'variable',
                detail: ph.detail,
                apply: ph.token,
              },
            });
          }
          if (scoredPh.length > 0) {
            scoredPh.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
            return {
              from: phMatch.from,
              to: replaceTo,
              options: scoredPh.map((s) => s.comp),
              filter: false,
            };
          }
        }
      }

      const tableRefs = extractSqlTableRefs(fullSql);
      const referencesPlaceholderTarget =
        tableRefs.some(isTargetTablePlaceholderRef) || /\$\{targetTable\}/i.test(fullSql);
      const wordEndTo = computeWordEndTo(ctx.state.doc, ctx.pos);

      // Suppress completions (including '@' trigger like 'a@b.com') inside SQL string literals or comments
      if (isInsideSqlLiteralOrComment(sqlBefore)) {
        return null;
      }

      // 1. '@' / '＠' quick trigger (searches tables, dynamically loaded columns, static columns, functions, keywords)
      const atWord = ctx.matchBefore(/[@＠][A-Za-z0-9_$\u4e00-\u9fa5]*/);
      if (atWord) {
        const q = atWord.text.slice(1);
        const loaded = await loadRefsCols(tableRefs);
        if (ctx.aborted) return null;

        const scored: Array<{ comp: Completion; score: number }> = [];
        const seen = new Set<string>();

        for (const { ref, tableName, cols } of loaded) {
          const tLabel = ref.alias ? `${tableName} (${ref.alias})` : tableName;
          for (const col of cols) {
            const k = `col::${col.name.toLowerCase()}`;
            if (seen.has(k)) continue;
            const sc = sqlMatchScore(q, col.name, col.comment, getSqlColMatchExtra(col));
            if (sc === null) continue;
            seen.add(k);
            scored.push({
              score: sc + 95 + (col.primaryKey ? 5 : 0),
              comp: {
                label: col.name,
                type: 'property',
                detail: formatSqlColDetail(col, tLabel),
              },
            });
          }
        }
        if (curMode !== 'dml' || loaded.length === 0 || referencesPlaceholderTarget) {
          const curTargetLabel = curMode === 'dml' ? '当前目标表' : undefined;
          for (const col of curSourceCols) {
            const k = `col::${col.name.toLowerCase()}`;
            if (seen.has(k)) continue;
            const sc = sqlMatchScore(q, col.name, col.comment, getSqlColMatchExtra(col));
            if (sc === null) continue;
            seen.add(k);
            scored.push({
              score: sc + 90 + (col.primaryKey ? 5 : 0),
              comp: {
                label: col.name,
                type: 'property',
                detail: formatSqlColDetail(col, curTargetLabel),
              },
            });
          }
        }
        for (const tbl of curTables) {
          const sc = sqlMatchScore(q, tbl.tableName, tbl.comment);
          if (sc === null) continue;
          scored.push({
            score: sc + 85,
            comp: {
              label: tbl.tableName,
              type: 'class',
              detail: tbl.comment ? `${tbl.comment} · ${tableRoleLabel}` : tableRoleLabel,
            },
          });
        }
        for (const item of kwAndFn) {
          const sc = sqlMatchScore(q, item.label, typeof item.detail === 'string' ? item.detail : undefined);
          if (sc === null) continue;
          scored.push({ score: sc + 30, comp: item });
        }
        if (scored.length === 0) return null;
        scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
        return {
          from: atWord.from,
          to: wordEndTo,
          options: scored.slice(0, 60).map((s) => s.comp),
          filter: false,
        };
      }

      // 2. Context-aware SQL completion
      const sqlCtx = detectSqlCursorContext(sqlBefore, tableRefs, {
        allowDml: true,
        defaultSchema: curDefSchema,
        knownTables: curTables,
      });
      if (!sqlCtx) return null;

      const from = sqlCtx.fromOffset;
      const query = sqlCtx.query;

      // 2a. Table name context: UPDATE / DELETE [FROM] / MERGE INTO / INSERT INTO / FROM / JOIN / USING / ANALYZE / SCHEMA.
      if (sqlCtx.kind === 'table') {
        if (!query && !ctx.explicit && !sqlCtx.afterSpace && !sqlCtx.schemaPrefix) {
          return null;
        }
        const scored: Array<{ comp: Completion; score: number }> = [];
        for (const tbl of curTables) {
          const sc = sqlMatchScore(query, tbl.tableName, tbl.comment);
          if (sc === null) continue;
          scored.push({
            score: sc + 120,
            comp: {
              label: tbl.tableName,
              type: 'class',
              detail: tbl.comment ? `${tbl.comment} · ${tableRoleLabel}` : tableRoleLabel,
            },
          });
        }
        if (scored.length === 0) return null;
        scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
        return {
          from,
          to: wordEndTo,
          options: scored.slice(0, 60).map((s) => s.comp),
          filter: false,
        };
      }

      // 2b. Alias or table dot column context: alias. | table. | schema.table.
      if (sqlCtx.kind === 'alias_column') {
        const prefixLower = sqlCtx.prefix.toLowerCase();
        const explicitSchemaLower = sqlCtx.explicitSchema?.toLowerCase();
        let matchingRefs = tableRefs.filter((r) => {
          if (explicitSchemaLower) {
            const schemaMatches =
              !r.schema ||
              /^\$\{targetSchema\}$/i.test(r.schema.trim()) ||
              r.schema.toLowerCase() === explicitSchemaLower;
            return schemaMatches && r.tableName.toLowerCase() === prefixLower;
          }
          return (
            (r.alias && r.alias.toLowerCase() === prefixLower) ||
            r.tableName.toLowerCase() === prefixLower
          );
        });
        const matchedPlaceholderRef = matchingRefs.find(isTargetTablePlaceholderRef);
        const physicalMatchingRefs = matchingRefs.filter((r) => !isTargetTablePlaceholderRef(r));

        if (physicalMatchingRefs.length === 0 && !matchedPlaceholderRef) {
          const direct = resolveCanonicalSqlTable(
            sqlCtx.prefix,
            sqlCtx.explicitSchema,
            curTables,
            curDefSchema
          );
          if (direct) {
            matchingRefs = [{ tableName: direct.tableName, schema: direct.schema }];
          }
        } else if (sqlCtx.explicitSchema) {
          matchingRefs = matchingRefs.map((r) => ({ ...r, schema: r.schema || sqlCtx.explicitSchema }));
        }

        const loaded = await loadRefsCols(matchingRefs);
        if (ctx.aborted) return null;

        const scored: Array<{ comp: Completion; score: number }> = [];
        const seen = new Set<string>();
        for (const { ref, tableName, cols } of loaded) {
          const tLabel = ref.alias ? `${tableName} (${ref.alias})` : tableName;
          for (const col of cols) {
            const k = col.name.toLowerCase();
            if (seen.has(k)) continue;
            const sc = sqlMatchScore(query, col.name, col.comment, getSqlColMatchExtra(col));
            if (sc === null) continue;
            seen.add(k);
            scored.push({
              score: sc + 120 + (col.primaryKey ? 5 : 0),
              comp: {
                label: col.name,
                type: 'property',
                detail: formatSqlColDetail(col, tLabel),
              },
            });
          }
        }
        // Only fall back to current target table columns when alias resolves to ${targetTable}
        // (or no physical table was resolved AND SQL references ${targetTable}); never pollute other tables like `biz_order o`.
        const canFallbackCurrentTarget =
          Boolean(matchedPlaceholderRef) ||
          (matchingRefs.length === 0 && referencesPlaceholderTarget);
        if (scored.length === 0 && curSourceCols.length > 0 && canFallbackCurrentTarget) {
          const fallbackLabel = matchedPlaceholderRef?.alias
            ? `当前目标表 (${matchedPlaceholderRef.alias})`
            : '当前目标表';
          for (const col of curSourceCols) {
            const sc = sqlMatchScore(query, col.name, col.comment, getSqlColMatchExtra(col));
            if (sc === null) continue;
            scored.push({
              score: sc + 100 + (col.primaryKey ? 5 : 0),
              comp: {
                label: col.name,
                type: 'property',
                detail: formatSqlColDetail(col, fallbackLabel),
              },
            });
          }
        }
        if (scored.length === 0) return null;
        scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
        return {
          from,
          to: wordEndTo,
          options: scored.slice(0, 60).map((s) => s.comp),
          filter: false,
        };
      }

      // 2c. Column context or general SQL context
      const isColCtx = sqlCtx.kind === 'column';
      if (
        !query &&
        !ctx.explicit &&
        !(isColCtx && sqlCtx.afterTrigger && (tableRefs.length > 0 || curSourceCols.length > 0))
      ) {
        return null;
      }

      const loaded = await loadRefsCols(tableRefs);
      if (ctx.aborted) return null;

      const scored: Array<{ comp: Completion; score: number }> = [];
      const seenCols = new Set<string>();

      // Table aliases (e.g. t -> t.)
      for (const ref of tableRefs) {
        if (!ref.alias) continue;
        const displayTable = isTargetTablePlaceholderRef(ref) ? '当前目标表' : ref.tableName;
        const sc = sqlMatchScore(query, ref.alias, displayTable);
        if (sc === null) continue;
        const aliasText = ref.alias;
        scored.push({
          score: sc + (isColCtx ? 118 : 70),
          comp: {
            label: aliasText,
            type: 'namespace',
            detail: `${displayTable} 别名（输入 . 选列）`,
            apply: (view, completion, f, tPos) => {
              const insert = `${aliasText}.`;
              view.dispatch({
                changes: { from: f, to: tPos, insert },
                selection: { anchor: f + insert.length },
                annotations: pickedCompletion.of(completion),
              });
              window.setTimeout(() => {
                if (view.hasFocus) startCompletion(view);
              }, 20);
            },
          },
        });
      }

      // Dynamically loaded columns of referenced tables
      for (const { ref, tableName, cols } of loaded) {
        const tLabel = ref.alias ? `${tableName} (${ref.alias})` : tableName;
        for (const col of cols) {
          const k = `${(ref.alias || tableName).toLowerCase()}::${col.name.toLowerCase()}`;
          if (seenCols.has(k)) continue;
          const sc = sqlMatchScore(query, col.name, col.comment, getSqlColMatchExtra(col));
          if (sc === null) continue;
          seenCols.add(k);
          scored.push({
            score: sc + (isColCtx ? 110 : 65) + (col.primaryKey ? 5 : 0),
            comp: {
              label: col.name,
              type: 'property',
              detail: formatSqlColDetail(col, tLabel),
            },
          });
        }
      }

      // Static sourceColumns (in DML mode, only append when no physical table was loaded or SQL references ${targetTable})
      const shouldAppendCurrentCols =
        curMode !== 'dml' || loaded.length === 0 || referencesPlaceholderTarget;
      if (shouldAppendCurrentCols) {
        const loadedColNames = new Set(
          loaded.flatMap((l) => l.cols.map((c) => c.name.toLowerCase()))
        );
        const placeholderRef = tableRefs.find(isTargetTablePlaceholderRef);
        const curTargetLabel =
          curMode === 'dml'
            ? placeholderRef?.alias
              ? `当前目标表 (${placeholderRef.alias})`
              : '当前目标表'
            : undefined;
        for (const col of curSourceCols) {
          const low = col.name.toLowerCase();
          if (loadedColNames.has(low)) continue;
          const sc = sqlMatchScore(query, col.name, col.comment, getSqlColMatchExtra(col));
          if (sc === null) continue;
          scored.push({
            score: sc + (isColCtx ? 105 : 60) + (col.primaryKey ? 5 : 0),
            comp: {
              label: col.name,
              type: 'property',
              detail: formatSqlColDetail(col, curTargetLabel),
            },
          });
        }
      }

      // Tables (lower priority than columns in column/general context, still searchable)
      for (const tbl of curTables) {
        const sc = sqlMatchScore(query, tbl.tableName, tbl.comment);
        if (sc === null) continue;
        scored.push({
          score: sc + (isColCtx ? 45 : 55),
          comp: {
            label: tbl.tableName,
            type: 'class',
            detail: tbl.comment ? `${tbl.comment} · ${tableRoleLabel}` : tableRoleLabel,
          },
        });
      }

      // SQL functions & keywords
      for (const item of kwAndFn) {
        const sc = sqlMatchScore(query, item.label, typeof item.detail === 'string' ? item.detail : undefined);
        if (sc === null) continue;
        const kwBoost = item.type === 'keyword' && curMode === 'dml' && DML_KEYWORDS.has(item.label) ? 10 : 0;
        scored.push({
          score: sc + (isColCtx ? 35 : 62) + kwBoost,
          comp: item,
        });
      }

      if (scored.length === 0) return null;
      scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
      return {
        from,
        to: wordEndTo,
        options: scored.slice(0, 60).map((s) => s.comp),
        filter: false,
      };
    };

    const defaultPlaceholder =
      mode === 'dml'
        ? '输入单条迁后清洗 SQL（UPDATE / DELETE / MERGE / INSERT / ANALYZE）...'
        : '输入只读 SELECT SQL...';

    const state = EditorState.create({
      doc: value || '',
      extensions: [
        lineNumbers(),
        highlightActiveLineGutter(),
        highlightActiveLine(),
        history(),
        bracketMatching(),
        closeBrackets(),
        sqlStreamLanguage,
        syntaxHighlighting(darkSqlHighlightStyle),
        buildDarkSqlTheme(minHeight, maxHeight),
        EditorView.lineWrapping,
        cmPlaceholder(placeholder || defaultPlaceholder),
        tooltips({ position: 'fixed', parent: document.body }),
        autocompletion({
          override: [completionSource],
          activateOnTyping: true,
          activateOnTypingDelay: 60,
          maxRenderedOptions: 80,
          icons: true,
        }),
        keymap.of([
          {
            key: 'Tab',
            run: (view) => (completionStatus(view.state) === 'active' ? acceptCompletion(view) : false),
          },
          { key: 'Ctrl-Space', run: startCompletion },
          { key: 'Alt-/', run: startCompletion },
          { key: 'Mod-i', run: startCompletion },
          ...closeBracketsKeymap,
          ...completionKeymap,
          ...defaultKeymap,
          ...historyKeymap,
          indentWithTab,
        ]),
        EditorView.updateListener.of((update) => {
          if (update.docChanged) {
            onChangeRef.current(update.state.doc.toString());
          }
        }),
      ],
    });

    const view = new EditorView({ state, parent: hostRef.current });
    viewRef.current = view;
    if (viewRefOut) viewRefOut.current = view;

    const handleCaptureScroll = (ev: Event) => {
      if (completionStatus(view.state) === null) return;
      const target = ev.target as Node | null;
      if (target && target instanceof Element) {
        if (target.closest('.cm-tooltip')) return;
        if (view.dom.contains(target)) {
          const rect = view.dom.getBoundingClientRect();
          if (rect.bottom > 0 && rect.top < window.innerHeight) return;
        }
      }
      closeCompletion(view);
    };
    window.addEventListener('scroll', handleCaptureScroll, true);

    return () => {
      window.removeEventListener('scroll', handleCaptureScroll, true);
      if (viewRefOut && viewRefOut.current === view) {
        viewRefOut.current = null;
      }
      view.destroy();
      viewRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [minHeight, maxHeight, placeholder, mode]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    const currentDoc = view.state.doc.toString();
    if (currentDoc !== (value || '')) {
      view.dispatch({
        changes: { from: 0, to: currentDoc.length, insert: value || '' },
      });
    }
  }, [value]);

  return <div ref={hostRef} className="sql-dark-cm-host" style={{ minHeight: '100%', height: '100%' }} />;
}

export interface SqlCodeEditorProps {
  value?: string;
  onChange?: (val: string) => void;
  placeholder?: string;
  mode?: 'query' | 'dml';
  tableRoleLabel?: string;
  /** Optional alias for sourceTables (e.g. targetTables in DML mode) */
  tables?: TableSummary[];
  sourceTables?: TableSummary[];
  sourceColumns?: Array<SqlTableColumnOption>;
  defaultSchema?: string;
  loadTableColumns?: (tableName: string, schema?: string) => Promise<SqlTableColumnOption[]>;
  height?: number | string;
  minHeight?: number;
  maxHeight?: number;
  onDetectColumns?: () => Promise<void> | void;
  detectingColumns?: boolean;
  onPreviewSource?: () => Promise<void> | void;
  previewLoading?: boolean;
}

export default function SqlCodeEditor({
  value = '',
  onChange,
  placeholder,
  mode = 'query',
  tableRoleLabel,
  tables,
  sourceTables = [],
  sourceColumns = [],
  defaultSchema,
  loadTableColumns,
  height,
  minHeight = 560,
  maxHeight = 1200,
  onDetectColumns,
  detectingColumns,
  onPreviewSource,
  previewLoading,
}: SqlCodeEditorProps) {
  const safeOnChange = onChange || (() => {});
  const effectiveTables = tables ?? sourceTables;
  const isDml = mode === 'dml';
  const tableRoleText = tableRoleLabel || (isDml ? '目标库表' : '老库表');
  const inlineViewRef = useRef<EditorView | null>(null);
  const modalViewRef = useRef<EditorView | null>(null);
  const [expanded, setExpanded] = useState(false);
  const [copied, setCopied] = useState(false);
  const [insertOpen, setInsertOpen] = useState(false);
  const [modalInsertOpen, setModalInsertOpen] = useState(false);

  const tableOptions = useMemo(() => buildTableSelectOptions(effectiveTables), [effectiveTables]);

  const keywordAndFuncCompletions = useMemo<Completion[]>(() => {
    const list: Completion[] = [];
    SQL_KEYWORDS.forEach((kw) => {
      if (!isDml && DML_KEYWORDS.has(kw) && kw !== 'USING') return;
      list.push({
        label: kw,
        type: 'keyword',
        detail: DML_KEYWORDS.has(kw) ? 'DML' : 'SQL',
      });
    });
    SQL_FUNCTIONS.forEach((fn) => {
      list.push({
        label: fn,
        type: 'function',
        detail: '函数',
        apply: (view, completion, from, to) => {
          const insert = `${fn}()`;
          view.dispatch({
            changes: { from, to, insert },
            selection: { anchor: from + fn.length + 1 },
            annotations: pickedCompletion.of(completion),
          });
        },
      });
    });
    return list;
  }, [isDml]);

  const lineCount = useMemo(() => {
    if (!value) return 1;
    return value.split('\n').length;
  }, [value]);

  const insertSnippetAtCursor = (snippet: string, isModal: boolean) => {
    const view = isModal ? modalViewRef.current : inlineViewRef.current;
    if (view) {
      const sel = view.state.selection.main;
      view.dispatch({
        changes: { from: sel.from, to: sel.to, insert: snippet },
        selection: { anchor: sel.from + snippet.length },
      });
      view.focus();
    } else {
      safeOnChange(value ? `${value} ${snippet}` : snippet);
    }
  };

  const handleTriggerSuggest = (isModal: boolean) => {
    const view = isModal ? modalViewRef.current : inlineViewRef.current;
    if (!view) return;
    const st = completionStatus(view.state);
    if (st === 'active') {
      closeCompletion(view);
      view.focus();
      return;
    }
    if (st === 'pending') {
      view.focus();
      return;
    }
    view.focus();
    window.setTimeout(() => {
      const cur = isModal ? modalViewRef.current : inlineViewRef.current;
      if (cur) {
        cur.focus();
        startCompletion(cur);
      }
    }, 0);
  };

  const handleFormat = () => {
    if (!value?.trim()) {
      message.info('当前 SQL 为空，无需格式化');
      return;
    }
    const next = formatSqlReadable(value);
    safeOnChange(next);
    message.success('已格式化 SQL 语句');
  };

  const handleCopy = async () => {
    if (!value?.trim()) {
      message.info('当前 SQL 为空');
      return;
    }
    const ok = await copyTextToClipboard(value);
    if (ok) {
      setCopied(true);
      message.success(isDml ? '已复制清洗 SQL' : '已复制自定义 SQL');
      window.setTimeout(() => setCopied(false), 1800);
    } else {
      message.error('复制失败，请手动选中复制');
    }
  };

  const renderToolbar = (isModal: boolean) => (
    <div className="sql-dark-toolbar">
      <div className="sql-dark-toolbar-left">
        <Terminal size={12} strokeWidth={2} color="#a1a1aa" />
        <span className="mono" style={{ fontWeight: 600, color: '#e4e4e7' }}>
          {isDml ? 'DML SQL' : 'SQL'}
        </span>
        <span className="mono" style={{ color: '#71717a' }}>
          {lineCount} 行
        </span>
      </div>
      <div className="sql-dark-toolbar-actions">
        <Tooltip title="唤起关键字、表名与字段自动补全（也可直接输入 @）">
          <button
            type="button"
            className="sql-dark-btn"
            onMouseDown={(e) => e.preventDefault()}
            onClick={() => handleTriggerSuggest(isModal)}
          >
            <Sparkles size={11} strokeWidth={2} />
            <span>提示</span>
          </button>
        </Tooltip>
        {effectiveTables.length > 0 && (
          <Popover
            open={isModal ? modalInsertOpen : insertOpen}
            onOpenChange={(o) => (isModal ? setModalInsertOpen(o) : setInsertOpen(o))}
            trigger="click"
            placement="bottomRight"
            content={
              <div style={{ width: 320 }}>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                  选择{tableRoleText}名插入至光标处（支持搜表名或中文注释）
                </div>
                <Select
                  size="small"
                  showSearch
                  autoFocus
                  style={{ width: '100%' }}
                  placeholder={`搜索${tableRoleText}名或注释...`}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  options={tableOptions}
                  onChange={(tbl: string) => {
                    insertSnippetAtCursor(tbl, isModal);
                    if (isModal) setModalInsertOpen(false);
                    else setInsertOpen(false);
                  }}
                />
              </div>
            }
          >
            <Tooltip title={`快速搜索并插入${tableRoleText}名到光标处`}>
              <button type="button" className="sql-dark-btn">
                <Database size={11} strokeWidth={2} />
                <span>插表名</span>
              </button>
            </Tooltip>
          </Popover>
        )}
        <Tooltip title="自动整理 SQL 换行与关键字大小写">
          <button type="button" className="sql-dark-btn" onClick={handleFormat}>
            <AlignLeft size={11} strokeWidth={2} />
            <span>格式化</span>
          </button>
        </Tooltip>
        <Tooltip title="复制 SQL 到剪贴板">
          <button type="button" className="sql-dark-btn" onClick={() => void handleCopy()}>
            {copied ? <Check size={11} strokeWidth={2.2} color="#34d399" /> : <Copy size={11} strokeWidth={2} />}
            <span>{copied ? '已复制' : '复制'}</span>
          </button>
        </Tooltip>
        {!isModal && (
          <Tooltip title="大窗口全屏编辑（适合多表复杂 SQL）">
            <button type="button" className="sql-dark-btn" onClick={() => setExpanded(true)}>
              <Maximize2 size={11} strokeWidth={2} />
              <span>放大</span>
            </button>
          </Tooltip>
        )}
      </div>
    </div>
  );

  return (
    <>
      <div className="sql-dark-shell">
        {renderToolbar(false)}
        <div
          className="sql-dark-resizable"
          style={{
            height: height ?? minHeight,
            minHeight: Math.min(260, minHeight),
            maxHeight: maxHeight || 1200,
          }}
        >
          <InnerSqlCodeMirror
            value={value}
            onChange={safeOnChange}
            placeholder={placeholder}
            mode={mode}
            tableRoleLabel={tableRoleText}
            minHeight={minHeight}
            tables={effectiveTables}
            sourceColumns={sourceColumns}
            defaultSchema={defaultSchema}
            loadTableColumns={loadTableColumns}
            keywordAndFuncCompletions={keywordAndFuncCompletions}
            viewRefOut={inlineViewRef}
          />
        </div>
      </div>

      <Modal
        open={expanded}
        centered
        onCancel={() => setExpanded(false)}
        width="min(980px, 94vw)"
        destroyOnHidden
        styles={{ body: { maxHeight: 'calc(100vh - 180px)', overflowY: 'auto' } }}
        title={
          <Space size={8}>
            <Terminal size={15} strokeWidth={1.9} />
            <span>{isDml ? '迁后清洗 SQL 编辑器 (DML)' : '自定义只读 SELECT SQL 编辑器'}</span>
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 400 }}>
              {isDml
                ? '支持输入 @、表别名. 或点「提示」自动补全表名、字段与 DML 关键字'
                : '支持输入 @ 或点「提示」自动补全关键字/表名，禁止含分号及写操作关键字'}
            </span>
          </Space>
        }
        footer={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
            <Space size={8} wrap>
              {onDetectColumns && (
                <Button
                  size="small"
                  loading={detectingColumns}
                  icon={<Sparkles size={13} strokeWidth={1.8} />}
                  onClick={() => void onDetectColumns()}
                >
                  从 SQL 自动识别源列
                </Button>
              )}
              {onPreviewSource && (
                <Button
                  size="small"
                  loading={previewLoading}
                  icon={<Eye size={13} strokeWidth={1.8} />}
                  onClick={() => void onPreviewSource()}
                >
                  预览前 10 行源数据
                </Button>
              )}
            </Space>
            <Button type="primary" size="small" onClick={() => setExpanded(false)}>
              完成编辑
            </Button>
          </div>
        }
      >
        <div className="sql-dark-shell">
          {renderToolbar(true)}
          <InnerSqlCodeMirror
            value={value}
            onChange={safeOnChange}
            placeholder={placeholder}
            mode={mode}
            tableRoleLabel={tableRoleText}
            minHeight={420}
            maxHeight={620}
            tables={effectiveTables}
            sourceColumns={sourceColumns}
            defaultSchema={defaultSchema}
            loadTableColumns={loadTableColumns}
            keywordAndFuncCompletions={keywordAndFuncCompletions}
            viewRefOut={modalViewRef}
          />
        </div>
      </Modal>
    </>
  );
}
