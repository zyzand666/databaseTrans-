import React, { useEffect, useMemo, useRef } from 'react';
import { Tooltip } from 'antd';
import { AlertTriangle, Sparkles } from 'lucide-react';
import { Compartment, EditorState } from '@codemirror/state';
import {
  EditorView,
  keymap,
  placeholder as cmPlaceholder,
  tooltips,
} from '@codemirror/view';
import { defaultKeymap, history, historyKeymap } from '@codemirror/commands';
import {
  HighlightStyle,
  StreamLanguage,
  bracketMatching,
  syntaxHighlighting,
} from '@codemirror/language';
import {
  autocompletion,
  closeBrackets,
  closeBracketsKeymap,
  closeCompletion,
  completionKeymap,
  completionStatus,
  startCompletion,
  type Completion,
  type CompletionContext,
} from '@codemirror/autocomplete';
import { tags as t } from '@lezer/highlight';

export interface SqlClauseColumnItem {
  name: string;
  comment?: string;
  nativeType?: string;
  primaryKey?: boolean;
}

export interface SqlClauseTableContext {
  alias?: string;
  tableName: string;
  comment?: string;
  roleLabel?: string;
  columns: SqlClauseColumnItem[];
}

export interface SqlClauseInputProps {
  value?: string;
  onChange: (next: string) => void;
  prefixLabel?: 'ON' | 'WHERE';
  placeholder?: string;
  tables: SqlClauseTableContext[];
  requireAlias?: boolean;
  disabled?: boolean;
}

const SQL_CLAUSE_KEYWORDS = new Set([
  'AND', 'OR', 'NOT', 'IN', 'IS', 'NULL', 'BETWEEN', 'LIKE', 'ILIKE', 'EXISTS',
  'CASE', 'WHEN', 'THEN', 'ELSE', 'END', 'TRUE', 'FALSE', 'ESCAPE', 'CAST', 'AS',
  'ON', 'WHERE', 'SYSDATE', 'SYSTIMESTAMP', 'CURRENT_DATE', 'CURRENT_TIMESTAMP', 'ROWNUM',
]);

const SQL_CLAUSE_SNIPPETS: Array<{ label: string; apply: string; detail: string; type: 'keyword' | 'function' }> = [
  { label: 'AND', apply: 'AND ', detail: '并且（多条件）', type: 'keyword' },
  { label: 'OR', apply: 'OR ', detail: '或者（多条件）', type: 'keyword' },
  { label: 'IS NULL', apply: 'IS NULL', detail: '为空', type: 'keyword' },
  { label: 'IS NOT NULL', apply: 'IS NOT NULL', detail: '非空', type: 'keyword' },
  { label: 'IN (...)', apply: "IN ('', '')", detail: '枚举集合匹配', type: 'keyword' },
  { label: 'NOT IN (...)', apply: "NOT IN ('', '')", detail: '排除集合', type: 'keyword' },
  { label: 'LIKE', apply: "LIKE '%%'", detail: '模糊匹配', type: 'keyword' },
  { label: 'BETWEEN', apply: 'BETWEEN  AND ', detail: '区间范围', type: 'keyword' },
  { label: 'NVL', apply: 'NVL(, )', detail: '空值替换函数', type: 'function' },
  { label: 'COALESCE', apply: 'COALESCE(, )', detail: '首个非空值', type: 'function' },
  { label: 'TRIM', apply: 'TRIM()', detail: '去首尾空格', type: 'function' },
  { label: 'UPPER', apply: 'UPPER()', detail: '转大写', type: 'function' },
  { label: 'TO_CHAR', apply: "TO_CHAR(, 'YYYY-MM-DD')", detail: '格式化转字符串', type: 'function' },
  { label: 'TO_DATE', apply: "TO_DATE('', 'YYYY-MM-DD')", detail: '字符串转日期', type: 'function' },
];

const sqlClauseStreamLang = StreamLanguage.define({
  startState: () => ({}),
  token(stream) {
    if (stream.eatSpace()) return null;
    if (stream.match(/^--.*/)) return 'comment';
    const ch = stream.peek();
    if (ch === "'") {
      stream.next();
      while (!stream.eol()) {
        const c = stream.next();
        if (c === "'") {
          if (stream.peek() === "'") stream.next();
          else break;
        }
      }
      return 'string';
    }
    if (ch === '"' || ch === '`') {
      const q = stream.next();
      while (!stream.eol()) {
        if (stream.next() === q) break;
      }
      return 'attributeName';
    }
    if (stream.match(/^\d+(?:\.\d+)?/)) return 'number';
    if (stream.match(/^(?:<>|!=|<=|>=|\|\||::|[=<>+\-*/%])/)) return 'operator';
    if (stream.match(/^[(),.;]/)) return 'punctuation';
    if (stream.match(/^[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*/)) {
      const upper = stream.current().toUpperCase();
      if (SQL_CLAUSE_KEYWORDS.has(upper)) return 'keyword';
      if (stream.match(/^\s*(?=\()/, false)) return 'function';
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

const lightClauseHighlight = HighlightStyle.define([
  { tag: t.keyword, color: '#4f46e5', fontWeight: '600' },
  { tag: t.function(t.variableName), color: '#2563eb', fontWeight: '500' },
  { tag: t.string, color: '#059669' },
  { tag: t.number, color: '#d97706' },
  { tag: t.attributeName, color: '#0f172a' },
  { tag: t.comment, color: '#94a3b8', fontStyle: 'italic' },
  { tag: t.operator, color: '#475569', fontWeight: '500' },
  { tag: t.punctuation, color: '#64748b' },
  { tag: t.variableName, color: '#0f172a' },
]);

const lightClauseTheme = EditorView.theme({
  '&.cm-editor': {
    backgroundColor: 'transparent',
    color: 'var(--text-primary)',
    fontFamily: 'var(--font-mono)',
    fontSize: '12px',
    lineHeight: '1.5',
    width: '100%',
  },
  '&.cm-focused': {
    outline: 'none',
  },
  '.cm-scroller': {
    fontFamily: 'var(--font-mono)',
    overflow: 'auto',
    maxHeight: '110px',
  },
  '.cm-content': {
    padding: '4px 6px',
    minHeight: '26px',
    caretColor: 'var(--brand-primary)',
  },
  '.cm-line': {
    padding: '0 2px',
  },
  '.cm-placeholder': {
    color: 'var(--text-subtle)',
    fontStyle: 'normal',
  },
  '.cm-matchingBracket': {
    backgroundColor: 'rgba(79, 70, 229, 0.14)',
    outline: '1px solid rgba(79, 70, 229, 0.38)',
    borderRadius: '2px',
  },
});

interface AmbiguousColHit {
  colName: string;
  start: number;
  end: number;
  aliases: string[];
}

/**
 * Scans a JOIN ON/WHERE clause for bare (unqualified) column identifiers that exist in 2+ tables,
 * which would trigger ORA-00918 / ambiguous column errors at query time.
 */
function findAmbiguousBareColumns(
  text: string,
  tables: SqlClauseTableContext[]
): AmbiguousColHit[] {
  if (!text?.trim() || tables.length < 2) return [];
  const colToAliases = new Map<string, string[]>();
  tables.forEach((tbl) => {
    const alias = (tbl.alias || '').trim();
    if (!alias) return;
    tbl.columns.forEach((c) => {
      const k = c.name.toLowerCase();
      const arr = colToAliases.get(k) || [];
      if (!arr.includes(alias)) arr.push(alias);
      colToAliases.set(k, arr);
    });
  });

  const hits: AmbiguousColHit[] = [];
  const seenKey = new Set<string>();
  const len = text.length;
  let i = 0;
  while (i < len) {
    const ch = text[i];
    // Skip single-quoted literals and double-quoted/backtick identifiers
    if (ch === "'" || ch === '"' || ch === '`') {
      const q = ch;
      i++;
      while (i < len) {
        if (text[i] === q) {
          if (i + 1 < len && text[i + 1] === q) {
            i += 2;
            continue;
          }
          i++;
          break;
        }
        i++;
      }
      continue;
    }
    // Skip line comments
    if (ch === '-' && i + 1 < len && text[i + 1] === '-') {
      while (i < len && text[i] !== '\n') i++;
      continue;
    }
    // Skip block comments
    if (ch === '/' && i + 1 < len && text[i + 1] === '*') {
      i += 2;
      while (i + 1 < len && !(text[i] === '*' && text[i + 1] === '/')) i++;
      i += 2;
      continue;
    }
    if (/[A-Za-z_]/.test(ch)) {
      const start = i;
      i++;
      while (i < len && /[A-Za-z0-9_$]/.test(text[i])) i++;
      const end = i;
      const word = text.slice(start, end);
      const upper = word.toUpperCase();
      if (SQL_CLAUSE_KEYWORDS.has(upper)) continue;

      // Skip if preceded by "." (already qualified like t0.STATUS) or followed by "." (it's a table alias)
      let prevIdx = start - 1;
      while (prevIdx >= 0 && /\s/.test(text[prevIdx])) prevIdx--;
      const prevChar = prevIdx >= 0 ? text[prevIdx] : '';

      let nextIdx = end;
      while (nextIdx < len && /\s/.test(text[nextIdx])) nextIdx++;
      const nextChar = nextIdx < len ? text[nextIdx] : '';

      if (prevChar === '.' || nextChar === '.' || nextChar === '(') continue;

      const aliases = colToAliases.get(word.toLowerCase());
      if (aliases && aliases.length >= 2) {
        const dedupKey = `${word.toLowerCase()}@${start}`;
        if (!seenKey.has(dedupKey)) {
          seenKey.add(dedupKey);
          hits.push({ colName: word, start, end, aliases });
        }
      }
      continue;
    }
    i++;
  }
  return hits;
}

function buildColumnDetail(col: SqlClauseColumnItem, tableHint?: string): string {
  const parts: string[] = [];
  if (col.primaryKey) parts.push('PK');
  if (col.comment) parts.push(col.comment);
  if (col.nativeType) parts.push(col.nativeType);
  if (tableHint) parts.push(tableHint);
  return parts.join(' · ') || '列';
}

export default function SqlClauseInput({
  value = '',
  onChange,
  prefixLabel,
  placeholder,
  tables,
  requireAlias = false,
  disabled = false,
}: SqlClauseInputProps) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const placeholderCompRef = useRef<Compartment>(new Compartment());
  const readOnlyCompRef = useRef<Compartment>(new Compartment());
  const lastEmittedRef = useRef<string>(value || '');
  const onChangeRef = useRef(onChange);
  onChangeRef.current = onChange;
  const tablesRef = useRef(tables);
  tablesRef.current = tables;
  const requireAliasRef = useRef(requireAlias);
  requireAliasRef.current = requireAlias;

  const ambiguousHits = useMemo(
    () => (requireAlias ? findAmbiguousBareColumns(value || '', tables) : []),
    [requireAlias, value, tables]
  );

  // Deduplicate by column name for compact inline quick-fix chips
  const uniqueAmbiguousCols = useMemo(() => {
    const map = new Map<string, { colName: string; aliases: string[]; count: number }>();
    ambiguousHits.forEach((h) => {
      const k = h.colName.toLowerCase();
      const prev = map.get(k);
      if (prev) {
        prev.count += 1;
      } else {
        map.set(k, { colName: h.colName, aliases: h.aliases, count: 1 });
      }
    });
    return Array.from(map.values());
  }, [ambiguousHits]);

  const handleQualifyAmbiguousColumn = (colName: string, alias: string) => {
    const hits = findAmbiguousBareColumns(value || '', tables).filter(
      (h) => h.colName.toLowerCase() === colName.toLowerCase()
    );
    if (hits.length === 0) return;
    let next = value || '';
    for (let idx = hits.length - 1; idx >= 0; idx--) {
      const h = hits[idx];
      next = `${next.slice(0, h.start)}${alias}.${h.colName}${next.slice(h.end)}`;
    }
    onChange(next);
    window.setTimeout(() => viewRef.current?.focus(), 0);
  };

  useEffect(() => {
    if (!hostRef.current) return;

    const completionSource = (ctx: CompletionContext) => {
      const curTables = tablesRef.current || [];
      const useAlias = requireAliasRef.current;

      // 1. After "alias." -> show ONLY columns of that table alias
      if (useAlias) {
        const dotMatch = ctx.matchBefore(/([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z0-9_$\u4e00-\u9fa5]*)/);
        if (dotMatch) {
          const dotIdx = dotMatch.text.indexOf('.');
          const aliasPart = dotMatch.text.slice(0, dotIdx);
          const colQuery = dotMatch.text.slice(dotIdx + 1).toLowerCase();
          const matchedTable = curTables.find(
            (tb) => (tb.alias || '').trim().toLowerCase() === aliasPart.toLowerCase()
          );
          if (matchedTable) {
            const opts: Completion[] = matchedTable.columns
              .filter((c) => {
                if (!colQuery) return true;
                return (
                  c.name.toLowerCase().includes(colQuery) ||
                  (c.comment || '').toLowerCase().includes(colQuery)
                );
              })
              .map((c) => ({
                label: c.name,
                type: 'property',
                section: { name: `${matchedTable.alias}（${matchedTable.tableName}）字段`, rank: 1 },
                detail: buildColumnDetail(c),
                boost: c.primaryKey ? 90 : 60,
              }));
            return opts.length > 0
              ? {
                  from: dotMatch.from + dotIdx + 1,
                  options: opts,
                  filter: false,
                }
              : null;
          }
        }
      }

      // 2. Explicit "@query" or normal identifier/Chinese typing
      const atMatch = ctx.matchBefore(/[@＠][A-Za-z0-9_.$\u4e00-\u9fa5]*/);
      const wordMatch = !atMatch ? ctx.matchBefore(/[A-Za-z0-9_$\u4e00-\u9fa5]+/) : null;
      if (!atMatch && !wordMatch && !ctx.explicit) return null;

      const replaceFrom = atMatch ? atMatch.from : wordMatch ? wordMatch.from : ctx.pos;
      const rawQuery = atMatch ? atMatch.text.slice(1) : wordMatch ? wordMatch.text : '';
      const q = rawQuery.trim().toLowerCase();

      const options: Completion[] = [];

      if (useAlias) {
        // Table aliases first — choosing an alias inserts "alias." and auto-opens column completion
        curTables.forEach((tb, tIdx) => {
          const alias = (tb.alias || '').trim();
          if (!alias) return;
          const haystack = `${alias} ${tb.tableName} ${tb.comment || ''} ${tb.roleLabel || ''}`.toLowerCase();
          if (!q || haystack.includes(q)) {
            options.push({
              label: `${alias}.`,
              displayLabel: alias,
              type: 'class',
              section: { name: '可用表别名（选中后自动补全该表字段）', rank: 1 },
              detail: `${tb.roleLabel || '表'} ${tb.tableName}${tb.comment ? ` (${tb.comment})` : ''} · ${tb.columns.length}列`,
              boost: 95 - tIdx,
              apply: (view, _completion, from, to) => {
                const insert = `${alias}.`;
                view.dispatch({
                  changes: { from, to, insert },
                  selection: { anchor: from + insert.length },
                });
                window.setTimeout(() => {
                  if (viewRef.current === view) {
                    startCompletion(view);
                  }
                }, 0);
              },
            });
          }
        });

        // Qualified columns across all available tables (searchable by column name or Chinese comment)
        curTables.forEach((tb, tIdx) => {
          const alias = (tb.alias || '').trim();
          if (!alias) return;
          tb.columns.forEach((c) => {
            const fullName = `${alias}.${c.name}`;
            const haystack = `${fullName} ${c.name} ${c.comment || ''} ${tb.tableName}`.toLowerCase();
            if (!q || haystack.includes(q)) {
              options.push({
                label: fullName,
                type: 'property',
                section: { name: `${alias} · ${tb.tableName}`, rank: 2 + tIdx },
                detail: buildColumnDetail(c),
                boost: c.primaryKey ? 70 : 50,
              });
            }
          });
        });
      } else {
        // Single table or specific UNION branch table -> insert bare column names
        const seenCols = new Set<string>();
        curTables.forEach((tb) => {
          tb.columns.forEach((c) => {
            const low = c.name.toLowerCase();
            if (seenCols.has(low)) return;
            seenCols.add(low);
            const haystack = `${c.name} ${c.comment || ''}`.toLowerCase();
            if (!q || haystack.includes(q)) {
              options.push({
                label: c.name,
                type: 'property',
                section: { name: `${tb.tableName} 字段`, rank: 1 },
                detail: buildColumnDetail(c),
                boost: c.primaryKey ? 85 : 65,
              });
            }
          });
        });
      }

      // SQL clause keywords & snippets
      SQL_CLAUSE_SNIPPETS.forEach((sn) => {
        if (!q || sn.label.toLowerCase().includes(q) || sn.detail.toLowerCase().includes(q)) {
          options.push({
            label: sn.label,
            apply: sn.apply,
            type: sn.type,
            section: { name: 'SQL 条件与函数', rank: 99 },
            detail: sn.detail,
            boost: 20,
          });
        }
      });

      if (options.length === 0) return null;

      return {
        from: replaceFrom,
        options,
        filter: false,
      };
    };

    const state = EditorState.create({
      doc: value || '',
      extensions: [
        history(),
        bracketMatching(),
        closeBrackets(),
        sqlClauseStreamLang,
        syntaxHighlighting(lightClauseHighlight),
        lightClauseTheme,
        EditorView.lineWrapping,
        readOnlyCompRef.current.of(EditorState.readOnly.of(disabled)),
        placeholderCompRef.current.of(cmPlaceholder(placeholder || '')),
        tooltips({ position: 'fixed', parent: document.body }),
        autocompletion({
          override: [completionSource],
          activateOnTyping: true,
          maxRenderedOptions: 60,
        }),
        keymap.of([
          { key: 'Alt-/', run: startCompletion },
          { key: 'Mod-i', run: startCompletion },
          { key: 'Ctrl-Space', run: startCompletion },
          ...closeBracketsKeymap,
          ...completionKeymap,
          ...defaultKeymap,
          ...historyKeymap,
        ]),
        EditorView.updateListener.of((update) => {
          if (update.docChanged) {
            const nextStr = update.state.doc.toString();
            lastEmittedRef.current = nextStr;
            onChangeRef.current(nextStr);
          }
        }),
      ],
    });

    const view = new EditorView({ state, parent: hostRef.current });
    viewRef.current = view;

    return () => {
      view.destroy();
      viewRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    view.dispatch({
      effects: [
        placeholderCompRef.current.reconfigure(cmPlaceholder(placeholder || '')),
        readOnlyCompRef.current.reconfigure(EditorState.readOnly.of(disabled)),
      ],
    });
  }, [placeholder, disabled]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view || view.composing) return;
    const incoming = value || '';
    if (incoming === lastEmittedRef.current) return;
    const currentDoc = view.state.doc.toString();
    if (currentDoc !== incoming) {
      lastEmittedRef.current = incoming;
      view.dispatch({
        changes: { from: 0, to: currentDoc.length, insert: incoming },
      });
    }
  }, [value]);

  const handleToggleSuggest = () => {
    const view = viewRef.current;
    if (!view || disabled) return;
    if (completionStatus(view.state) === 'active') {
      closeCompletion(view);
      view.focus();
      return;
    }
    view.focus();
    window.setTimeout(() => {
      if (viewRef.current) {
        viewRef.current.focus();
        startCompletion(viewRef.current);
      }
    }, 0);
  };

  return (
    <div style={{ width: '100%' }}>
      <div className={`sql-clause-shell${disabled ? ' is-disabled' : ''}`}>
        {prefixLabel && (
          <span className="sql-clause-prefix mono">{prefixLabel}</span>
        )}
        <div ref={hostRef} className="sql-clause-cm-host" />
        {!disabled && (
          <Tooltip
            title={
              requireAlias
                ? '智能补全表别名与字段（输入 别名. / 列名 / 中文注释 / @ 均可自动提示，支持 AND / OR 多条件）'
                : '智能补全当前表字段与条件关键字（输入列名 / 中文注释 / @ 均可自动提示）'
            }
          >
            <button
              type="button"
              className="sql-clause-trigger-btn"
              onMouseDown={(e) => e.preventDefault()}
              onClick={handleToggleSuggest}
              aria-label="唤起字段自动补全"
            >
              <Sparkles size={11} strokeWidth={2} />
            </button>
          </Tooltip>
        )}
      </div>

      {uniqueAmbiguousCols.length > 0 && (
        <div className="sql-clause-ambig-bar">
          <div className="sql-clause-ambig-head">
            <AlertTriangle size={12} strokeWidth={2} style={{ flexShrink: 0, color: 'var(--status-amber)' }} />
            <span>
              存在未加表别名的同名列，预览会报「未明确定义列」，点选快速指定归属表：
            </span>
          </div>
          <div className="sql-clause-ambig-chips">
            {uniqueAmbiguousCols.map((item) => (
              <span key={item.colName.toLowerCase()} className="sql-clause-ambig-group">
                <span className="mono" style={{ color: 'var(--status-amber-text)', fontWeight: 600 }}>
                  {item.colName}
                </span>
                <span style={{ color: 'var(--status-amber-text)' }}>→</span>
                {item.aliases.map((al) => (
                  <button
                    key={`${item.colName}_${al}`}
                    type="button"
                    className="route-cond-col-chip mono"
                    style={{ fontSize: 'var(--fs-2xs)' }}
                    onClick={() => handleQualifyAmbiguousColumn(item.colName, al)}
                  >
                    {al}.{item.colName}
                  </button>
                ))}
              </span>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}
