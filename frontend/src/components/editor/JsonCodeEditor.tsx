import React, { useEffect, useMemo, useRef } from 'react';
import { Button, Space, Tooltip, message } from 'antd';
import { AlignLeft, CheckCircle2, Copy, AlertCircle } from 'lucide-react';
import { EditorState } from '@codemirror/state';
import {
  EditorView,
  highlightActiveLine,
  highlightActiveLineGutter,
  keymap,
  lineNumbers,
} from '@codemirror/view';
import { defaultKeymap, history, historyKeymap, indentWithTab } from '@codemirror/commands';
import {
  HighlightStyle,
  StreamLanguage,
  bracketMatching,
  foldGutter,
  foldKeymap,
  foldService,
  syntaxHighlighting,
} from '@codemirror/language';
import { closeBrackets, closeBracketsKeymap } from '@codemirror/autocomplete';
import { tags as t } from '@lezer/highlight';
import { copyTextToClipboard } from '../../utils/clipboard';

interface JsonStreamState {
  expectKey: boolean;
}

const jsonStreamLanguage = StreamLanguage.define<JsonStreamState>({
  startState: () => ({ expectKey: false }),
  token(stream) {
    if (stream.eatSpace()) return null;
    const ch = stream.peek();
    if (ch === '"') {
      stream.next();
      let escaped = false;
      while (!stream.eol()) {
        const c = stream.next();
        if (escaped) {
          escaped = false;
        } else if (c === '\\') {
          escaped = true;
        } else if (c === '"') {
          break;
        }
      }
      // Look ahead for ':' to distinguish property key vs string value
      if (stream.match(/^\s*(?=:)/, false)) {
        return 'propertyName';
      }
      return 'string';
    }
    if (stream.match(/^-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/)) {
      return 'number';
    }
    if (stream.match(/^(?:true|false)\b/)) {
      return 'bool';
    }
    if (stream.match(/^null\b/)) {
      return 'null';
    }
    if (stream.match(/^[{}\[\]:,]/)) {
      return 'punctuation';
    }
    stream.next();
    return null;
  },
});

const geistJsonHighlightStyle = HighlightStyle.define([
  { tag: t.propertyName, color: '#1d4ed8', fontWeight: '500' },
  { tag: t.string, color: '#047857' },
  { tag: t.number, color: '#b45309' },
  { tag: t.bool, color: '#7c3aed', fontWeight: '600' },
  { tag: t.null, color: '#dc2626', fontStyle: 'italic' },
  { tag: t.punctuation, color: '#64748b' },
]);

/** Simple bounded brace/bracket fold service for indented JSON (caps lookahead to prevent O(L^2) stalls on huge DSLs) */
const MAX_FOLD_LOOKAHEAD_LINES = 600;
const jsonBraceFoldService = foldService.of((state, lineStart, lineEnd) => {
  const lineText = state.doc.sliceString(lineStart, lineEnd);
  const openMatch = lineText.match(/([{\[])\s*$/);
  if (!openMatch) return null;
  const openChar = openMatch[1];
  const closeChar = openChar === '{' ? '}' : ']';
  const startPos = lineEnd;
  let depth = 1;
  const totalLines = state.doc.lines;
  const startLineNo = state.doc.lineAt(lineStart).number;
  const maxLineNo = Math.min(totalLines, startLineNo + MAX_FOLD_LOOKAHEAD_LINES);
  for (let ln = startLineNo + 1; ln <= maxLineNo; ln++) {
    const l = state.doc.line(ln);
    const txt = l.text;
    let inStr = false;
    let esc = false;
    for (let i = 0; i < txt.length; i++) {
      const c = txt[i];
      if (inStr) {
        if (esc) esc = false;
        else if (c === '\\') esc = true;
        else if (c === '"') inStr = false;
        continue;
      }
      if (c === '"') inStr = true;
      else if (c === openChar) depth++;
      else if (c === closeChar) {
        depth--;
        if (depth === 0) {
          return { from: startPos, to: l.from + i };
        }
      }
    }
  }
  return null;
});

const geistJsonTheme = EditorView.theme({
  '&.cm-editor': {
    backgroundColor: 'var(--bg-surface)',
    color: 'var(--text-primary)',
    fontFamily: 'var(--font-mono)',
    fontSize: '12.5px',
    lineHeight: '1.6',
    border: '1px solid var(--border-strong)',
    borderRadius: '8px',
    boxShadow: '0 1px 2px rgba(15, 23, 42, 0.05)',
    overflow: 'hidden',
    transition: 'border-color 0.15s ease, box-shadow 0.15s ease',
  },
  '&.cm-focused': {
    outline: 'none',
    borderColor: 'var(--brand-primary)',
    boxShadow: '0 0 0 3.5px rgba(79, 70, 229, 0.16)',
  },
  '.cm-scroller': {
    minHeight: '460px',
    maxHeight: 'max(480px, calc(100vh - 340px))',
    overflow: 'auto',
    fontFamily: 'var(--font-mono)',
  },
  '.cm-content': {
    padding: '10px 8px',
    caretColor: 'var(--brand-primary)',
  },
  '.cm-gutters': {
    backgroundColor: 'var(--bg-subtle)',
    color: 'var(--text-subtle)',
    borderRight: '1px solid var(--border-default)',
    userSelect: 'none',
  },
  '.cm-activeLineGutter': {
    backgroundColor: 'var(--brand-soft, #eef2ff)',
    color: 'var(--brand-text, #4338ca)',
  },
  '.cm-activeLine': {
    backgroundColor: 'rgba(79, 70, 229, 0.045)',
  },
  '.cm-matchingBracket': {
    backgroundColor: 'rgba(79, 70, 229, 0.14)',
    outline: '1px solid rgba(79, 70, 229, 0.45)',
    borderRadius: '2px',
  },
  '.cm-foldPlaceholder': {
    backgroundColor: 'var(--brand-soft, #eef2ff)',
    border: '1px solid var(--brand-border, #c7d2fe)',
    color: 'var(--brand-text, #4338ca)',
    borderRadius: '4px',
    padding: '0 6px',
    margin: '0 4px',
    fontSize: '11px',
  },
});

export interface JsonCodeEditorProps {
  value: string;
  onChange: (next: string) => void;
  syntaxError?: string | null;
}

const JsonCodeEditor = React.memo(function JsonCodeEditor({
  value,
  onChange,
  syntaxError,
}: JsonCodeEditorProps) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const onChangeRef = useRef(onChange);
  onChangeRef.current = onChange;

  const lineCount = useMemo(() => (value ? value.split('\n').length : 0), [value]);

  useEffect(() => {
    if (!hostRef.current) return;
    const state = EditorState.create({
      doc: value || '',
      extensions: [
        lineNumbers(),
        foldGutter(),
        jsonBraceFoldService,
        highlightActiveLineGutter(),
        highlightActiveLine(),
        history(),
        bracketMatching(),
        closeBrackets(),
        jsonStreamLanguage,
        syntaxHighlighting(geistJsonHighlightStyle),
        geistJsonTheme,
        EditorView.lineWrapping,
        keymap.of([
          ...closeBracketsKeymap,
          ...foldKeymap,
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
    return () => {
      view.destroy();
      viewRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    const cur = view.state.doc.toString();
    if (cur !== (value || '')) {
      view.dispatch({ changes: { from: 0, to: cur.length, insert: value || '' } });
    }
  }, [value]);

  const handleFormat = () => {
    try {
      const parsed = JSON.parse(value);
      onChange(JSON.stringify(parsed, null, 2));
      message.success('JSON 已格式化');
    } catch (e: unknown) {
      message.error(`JSON 语法有误，无法格式化：${e instanceof Error ? e.message : ''}`);
    }
  };

  const handleCopy = async () => {
    const ok = await copyTextToClipboard(value);
    if (ok) message.success('已复制 DSL JSON 源码');
    else message.error('复制失败');
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
      <div
        style={{
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          flexWrap: 'wrap',
          gap: 8,
          padding: '6px 10px',
          borderRadius: 8,
          background: 'var(--bg-group, #f7f8fb)',
          border: '1px solid var(--border-default)',
        }}
      >
        <Space size={8}>
          {syntaxError ? (
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5, fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)', fontWeight: 550 }}>
              <AlertCircle size={13} strokeWidth={2} />
              <span>JSON 语法错误：{syntaxError}</span>
            </span>
          ) : (
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5, fontSize: 'var(--fs-xs)', color: 'var(--status-green-text)', fontWeight: 550 }}>
              <CheckCircle2 size={13} strokeWidth={2} />
              <span>JSON 语法有效 · 共 <span className="mono">{lineCount}</span> 行（支持行号、括号匹配与代码折叠）</span>
            </span>
          )}
        </Space>
        <Space size={6}>
          <Tooltip title="一键美化缩进（2 空格）">
            <Button size="small" icon={<AlignLeft size={12} strokeWidth={1.9} />} onClick={handleFormat}>
              格式化
            </Button>
          </Tooltip>
          <Button size="small" icon={<Copy size={12} strokeWidth={1.9} />} onClick={() => void handleCopy()}>
            复制 JSON
          </Button>
        </Space>
      </div>
      <div
        ref={hostRef}
        style={syntaxError ? { borderRadius: 8, boxShadow: '0 0 0 1.5px var(--status-red)' } : undefined}
      />
    </div>
  );
});

export default JsonCodeEditor;
