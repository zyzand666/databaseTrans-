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
} from '@codemirror/view';
import { defaultKeymap, history, historyKeymap, indentWithTab } from '@codemirror/commands';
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
import type { TableSummary } from '../../types/migrator';
import { copyTextToClipboard } from '../../utils/clipboard';
import {
  buildTableSelectOptions,
  filterDualOption,
  renderDualOption,
} from '../ui/MetaSelectOptions';

const SQL_KEYWORDS = new Set([
  'SELECT', 'FROM', 'WHERE', 'LEFT', 'RIGHT', 'INNER', 'OUTER', 'FULL', 'CROSS', 'JOIN',
  'ON', 'AS', 'AND', 'OR', 'NOT', 'IN', 'IS', 'NULL', 'BETWEEN', 'LIKE', 'ILIKE', 'EXISTS',
  'CASE', 'WHEN', 'THEN', 'ELSE', 'END', 'GROUP', 'BY', 'HAVING', 'ORDER', 'ASC', 'DESC',
  'LIMIT', 'OFFSET', 'FETCH', 'FIRST', 'NEXT', 'ROWS', 'ONLY', 'UNION', 'ALL', 'DISTINCT',
  'WITH', 'RECURSIVE', 'OVER', 'PARTITION', 'CAST', 'TRUE', 'FALSE', 'USING', 'TOP',
  'ROWNUM', 'DUAL', 'PRIOR', 'CONNECT', 'START', 'NULLS', 'LAST', 'FILTER', 'WINDOW',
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
      '&': {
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
      '.cm-tooltip.cm-tooltip-autocomplete': {
        backgroundColor: '#18181b',
        border: '1px solid #3f3f46',
        borderRadius: '8px',
        boxShadow: '0 10px 28px rgba(0, 0, 0, 0.45)',
        overflow: 'hidden',
      },
      '.cm-tooltip-autocomplete > ul': {
        fontFamily: 'var(--font-mono)',
        fontSize: '12px',
        maxHeight: '220px',
      },
      '.cm-tooltip-autocomplete > ul > li': {
        padding: '4px 10px',
        color: '#e4e4e7',
      },
      '.cm-tooltip-autocomplete > ul > li[aria-selected]': {
        backgroundColor: '#27272a',
        color: '#ffffff',
      },
      '.cm-completionDetail': {
        color: '#a1a1aa',
        marginLeft: '10px',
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
        /\b(SELECT|FROM|WHERE|LEFT\s+(?:OUTER\s+)?JOIN|RIGHT\s+(?:OUTER\s+)?JOIN|INNER\s+JOIN|FULL\s+(?:OUTER\s+)?JOIN|CROSS\s+JOIN|JOIN|GROUP\s+BY|ORDER\s+BY|HAVING|UNION\s+ALL|UNION|LIMIT|OFFSET|FETCH\s+FIRST)\b/gi,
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

interface InnerCodeMirrorProps {
  value: string;
  onChange: (next: string) => void;
  placeholder?: string;
  minHeight: number;
  maxHeight?: number;
  completions: Completion[];
  viewRefOut?: React.MutableRefObject<EditorView | null>;
}

function InnerSqlCodeMirror({
  value,
  onChange,
  placeholder,
  minHeight,
  maxHeight,
  completions,
  viewRefOut,
}: InnerCodeMirrorProps) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const onChangeRef = useRef(onChange);
  onChangeRef.current = onChange;
  const completionsRef = useRef(completions);
  completionsRef.current = completions;

  useEffect(() => {
    if (!hostRef.current) return;

    const completionSource = (ctx: CompletionContext) => {
      const atWord = ctx.matchBefore(/[@＠][A-Za-z0-9_$]*/);
      if (atWord) {
        const q = atWord.text.slice(1).toLowerCase();
        const filtered = q
          ? completionsRef.current.filter(
              (c) =>
                c.label.toLowerCase().includes(q) ||
                (typeof c.detail === 'string' && c.detail.toLowerCase().includes(q))
            )
          : completionsRef.current;
        return filtered.length > 0
          ? {
              from: atWord.from,
              options: filtered,
              filter: false,
            }
          : null;
      }
      const word = ctx.matchBefore(/[A-Za-z0-9_$]+/);
      if (!word || (word.from === word.to && !ctx.explicit)) return null;
      return {
        from: word.from,
        options: completionsRef.current,
        validFor: /^[A-Za-z0-9_$]*$/,
      };
    };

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
        cmPlaceholder(placeholder || '输入只读 SELECT SQL...'),
        autocompletion({
          override: [completionSource],
          activateOnTyping: true,
        }),
        keymap.of([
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

    return () => {
      if (viewRefOut && viewRefOut.current === view) {
        viewRefOut.current = null;
      }
      view.destroy();
      viewRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [minHeight, maxHeight, placeholder]);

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
  sourceTables?: TableSummary[];
  sourceColumns?: Array<{ name: string; comment?: string }>;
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
  sourceTables = [],
  sourceColumns = [],
  height,
  minHeight = 560,
  maxHeight = 1200,
  onDetectColumns,
  detectingColumns,
  onPreviewSource,
  previewLoading,
}: SqlCodeEditorProps) {
  const safeOnChange = onChange || (() => {});
  const inlineViewRef = useRef<EditorView | null>(null);
  const modalViewRef = useRef<EditorView | null>(null);
  const [expanded, setExpanded] = useState(false);
  const [copied, setCopied] = useState(false);
  const [insertOpen, setInsertOpen] = useState(false);
  const [modalInsertOpen, setModalInsertOpen] = useState(false);

  const tableOptions = useMemo(() => buildTableSelectOptions(sourceTables), [sourceTables]);

  const completions = useMemo<Completion[]>(() => {
    const list: Completion[] = [];
    SQL_KEYWORDS.forEach((kw) => {
      list.push({ label: kw, type: 'keyword', detail: 'SQL' });
    });
    SQL_FUNCTIONS.forEach((fn) => {
      list.push({ label: fn, type: 'function', apply: `${fn}()`, detail: '函数' });
    });
    sourceTables.forEach((tbl) => {
      list.push({
        label: tbl.tableName,
        type: 'class',
        detail: tbl.comment ? tbl.comment : '老库表',
        boost: 2,
      });
    });
    sourceColumns.forEach((col) => {
      list.push({
        label: col.name,
        type: 'property',
        detail: col.comment ? col.comment : '列',
        boost: 1,
      });
    });
    return list;
  }, [sourceTables, sourceColumns]);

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
    if (completionStatus(view.state) === 'active') {
      closeCompletion(view);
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
      message.success('已复制自定义 SQL');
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
          SQL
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
        {sourceTables.length > 0 && (
          <Popover
            open={isModal ? modalInsertOpen : insertOpen}
            onOpenChange={(o) => (isModal ? setModalInsertOpen(o) : setInsertOpen(o))}
            trigger="click"
            placement="bottomRight"
            content={
              <div style={{ width: 320 }}>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                  选择老库表名插入至光标处（支持搜表名或中文注释）
                </div>
                <Select
                  size="small"
                  showSearch
                  autoFocus
                  style={{ width: '100%' }}
                  placeholder="搜索老库表名或注释..."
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
            <Tooltip title="快速搜索并插入老库表名到光标处">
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
            minHeight={minHeight}
            completions={completions}
            viewRefOut={inlineViewRef}
          />
        </div>
      </div>

      <Modal
        open={expanded}
        onCancel={() => setExpanded(false)}
        width="min(980px, 94vw)"
        destroyOnClose
        title={
          <Space size={8}>
            <Terminal size={15} strokeWidth={1.9} />
            <span>自定义只读 SELECT SQL 编辑器</span>
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 400 }}>
              支持输入 @ 或点「提示」自动补全关键字/表名，禁止含分号及写操作关键字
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
            minHeight={560}
            maxHeight={760}
            completions={completions}
            viewRefOut={modalViewRef}
          />
        </div>
      </Modal>
    </>
  );
}
