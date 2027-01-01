import React, { forwardRef, useEffect, useImperativeHandle, useRef, useState } from 'react';
import { Button, Input, Modal, Segmented, Space, Tooltip } from 'antd';
import { AlertCircle, AlertTriangle, CheckCircle2, Maximize2, Play, RotateCcw, X } from 'lucide-react';
import {
  acceptCompletion,
  autocompletion,
  closeBrackets,
  closeBracketsKeymap,
  closeCompletion,
  completionKeymap,
  completionStatus,
  startCompletion,
} from '@codemirror/autocomplete';
import { defaultKeymap, history, historyKeymap } from '@codemirror/commands';
import { bracketMatching } from '@codemirror/language';
import { Annotation, Compartment, EditorState } from '@codemirror/state';
import {
  EditorView,
  highlightActiveLine,
  highlightActiveLineGutter,
  keymap,
  lineNumbers,
  placeholder as cmPlaceholder,
  tooltips,
} from '@codemirror/view';
import { api } from '../../api/client';
import { aviatorHighlightExtensions } from './aviatorHighlight';
import {
  createAviatorCompletionSource,
  findUnknownVariables,
  formatUnknownVariablesWarning,
  type ExpressionCompletionContextData,
} from './expressionCompletions';
import { lookupRowValue, utf8ByteLength } from './inlineSampleEval';

const externalSyncAnnotation = Annotation.define<boolean>();

function startCompletionSafely(view: EditorView): boolean {
  const head = view.state.selection.main.head;
  view.dispatch({
    effects: EditorView.scrollIntoView(head),
  });
  return startCompletion(view);
}

interface CachedValidation {
  valid: boolean;
  severity: 'ok' | 'warning' | 'error';
  message: string;
  variables: string[];
}

export interface ExpressionValidationReport {
  valid: boolean;
  severity: 'ok' | 'warning' | 'error';
  message: string;
}

export interface ExpressionEditorHandle {
  focus: () => void;
  insertAtCursor: (text: string) => void;
}

const validationCache = new Map<string, CachedValidation>();
const MAX_CACHE_SIZE = 300;

function cacheValidation(key: string, val: CachedValidation) {
  if (validationCache.size >= MAX_CACHE_SIZE) {
    const firstKey = validationCache.keys().next().value;
    if (firstKey !== undefined) validationCache.delete(firstKey);
  }
  validationCache.set(key, val);
}

/** Prime the module-level Aviator validation cache from a batch API response */
export function primeExprValidationCache(
  mode: 'expr' | 'condition',
  entries: Array<{ expr: string; result: CachedValidation }>
) {
  entries.forEach(({ expr, result }) => {
    const trimmed = (expr || '').trim();
    if (!trimmed) return;
    cacheValidation(`${mode}::${trimmed}`, result);
  });
}

export function getCachedExprValidation(mode: 'expr' | 'condition', expr: string): CachedValidation | undefined {
  const trimmed = (expr || '').trim();
  if (!trimmed) return undefined;
  return validationCache.get(`${mode}::${trimmed}`);
}

export interface ExpressionEditorProps {
  value?: string;
  onChange: (next: string) => void;
  placeholder?: string;
  contextData: ExpressionCompletionContextData;
  /** Optional real sample rows for interactive sandbox testing in multiline modal */
  sampleRows?: Record<string, unknown>[];
  /** Optional computed target-table sample rows for $tgt.<COL> sandbox testing */
  sampleTargetRows?: Record<string, unknown>[];
  projectId?: string;
  /** Optional target column metadata for sandbox output type & byte-length overflow diagnostics */
  targetColMeta?: { name: string; dataType?: string; length?: number; maxByteLen?: number } | null;
  /** Optional row-explode item alias to pre-populate in sandbox testing */
  explodeItemAlias?: string | null;
  /** Optional post-expression transforms configured on the current mapping row */
  rowTransforms?: string[];
  allowClear?: boolean;
  addonBefore?: string;
  /** Render compact single-line error/warning text directly below the input (ideal for standalone fields) */
  showInlineMessage?: boolean;
  /** Validate immediately on mount if initial value is non-empty (default true, cached) */
  validateOnMount?: boolean;
  /** Focus the editor immediately on mount (for click-to-edit grid cells) */
  autoFocus?: boolean;
  /** Open multiline modal immediately on mount */
  defaultModalOpen?: boolean;
  /** Called when the single-line editor blurs (and modal is closed) */
  onBlur?: () => void;
  /** Report resolved validation status (or null when empty/unmounted) to parent */
  onValidationChange?: (res: ExpressionValidationReport | null) => void;
  className?: string;
  style?: React.CSSProperties;
}

type ValidationState = {
  status: 'idle' | 'ok' | 'warning' | 'error';
  message: string;
  variables: string[];
};

const singleLineFilter = EditorState.transactionFilter.of((tr) => {
  if (!tr.docChanged || tr.annotation(externalSyncAnnotation)) return tr;
  let hasNewline = false;
  tr.changes.iterChanges((_fromA, _toA, _fromB, _toB, inserted) => {
    if (inserted.lines > 1) hasNewline = true;
  });
  if (!hasNewline) return tr;
  const newText = tr.newDoc.toString().replace(/[\r\n]+/g, ' ');
  return {
    changes: { from: 0, to: tr.startState.doc.length, insert: newText },
    selection: { anchor: Math.min(tr.newSelection.main.head, newText.length) },
  };
});

interface MultilineCmProps {
  value: string;
  onChange: (next: string) => void;
  placeholder?: string;
  contextDataRef: React.MutableRefObject<ExpressionCompletionContextData>;
  onCtrlEnter: () => void;
  editorViewOut: React.MutableRefObject<EditorView | null>;
  status?: 'error' | 'warning';
}

function MultilineAviatorCm({
  value,
  onChange,
  placeholder = '',
  contextDataRef,
  onCtrlEnter,
  editorViewOut,
  status,
}: MultilineCmProps) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const onChangeRef = useRef(onChange);
  const onCtrlEnterRef = useRef(onCtrlEnter);
  const emptySuggestTimerRef = useRef<number | null>(null);
  onChangeRef.current = onChange;
  onCtrlEnterRef.current = onCtrlEnter;

  useEffect(() => {
    if (!hostRef.current) return;
    const completionSource = createAviatorCompletionSource(() => contextDataRef.current);

    const multiTheme = EditorView.theme({
      '&.cm-editor': {
        backgroundColor: 'var(--bg-surface)',
        fontSize: 'var(--fs-sm)',
        fontFamily: 'var(--font-mono)',
        color: 'var(--text-primary)',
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
        minHeight: '160px',
        maxHeight: '240px',
        overflow: 'auto',
        fontFamily: 'var(--font-mono)',
        lineHeight: '1.65',
      },
      '.cm-content': {
        padding: '8px 10px',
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
      '.cm-placeholder': {
        color: 'var(--text-subtle)',
        fontFamily: 'var(--font-sans)',
        fontSize: 'var(--fs-xs)',
      },
    });

    const multiKeymap = keymap.of([
      {
        key: 'Escape',
        run: (view) => {
          if (completionStatus(view.state) === 'active') {
            return closeCompletion(view);
          }
          return false;
        },
      },
      {
        key: 'Mod-Enter',
        run: () => {
          onCtrlEnterRef.current();
          return true;
        },
      },
      {
        key: 'Tab',
        run: (view) => {
          if (completionStatus(view.state) === 'active') {
            return acceptCompletion(view);
          }
          return false;
        },
      },
      {
        key: 'Ctrl-Space',
        run: startCompletionSafely,
      },
      {
        key: 'Alt-/',
        run: startCompletionSafely,
      },
      {
        key: 'Mod-i',
        run: startCompletionSafely,
      },
    ]);

    const state = EditorState.create({
      doc: value ?? '',
      extensions: [
        lineNumbers(),
        highlightActiveLineGutter(),
        highlightActiveLine(),
        multiTheme,
        history(),
        bracketMatching(),
        closeBrackets(),
        ...aviatorHighlightExtensions,
        EditorView.lineWrapping,
        cmPlaceholder(placeholder),
        tooltips({ position: 'fixed', parent: document.body }),
        autocompletion({
          override: [completionSource],
          activateOnTyping: true,
          activateOnTypingDelay: 60,
          maxRenderedOptions: 100,
          icons: true,
          optionClass: () => 'cm-expr-opt',
        }),
        multiKeymap,
        keymap.of([...completionKeymap, ...closeBracketsKeymap, ...defaultKeymap, ...historyKeymap]),
        EditorView.updateListener.of((update) => {
          if (update.focusChanged) {
            if (update.view.hasFocus && update.state.doc.toString().trim().length === 0) {
              if (emptySuggestTimerRef.current !== null) {
                window.clearTimeout(emptySuggestTimerRef.current);
              }
              emptySuggestTimerRef.current = window.setTimeout(() => {
                emptySuggestTimerRef.current = null;
                const v = editorViewOut.current;
                if (
                  v &&
                  v.hasFocus &&
                  v.state.doc.toString().trim().length === 0 &&
                  completionStatus(v.state) === null
                ) {
                  startCompletionSafely(v);
                }
              }, 50);
            } else if (!update.view.hasFocus && emptySuggestTimerRef.current !== null) {
              window.clearTimeout(emptySuggestTimerRef.current);
              emptySuggestTimerRef.current = null;
            }
          }
          if (update.docChanged) {
            onChangeRef.current(update.state.doc.toString());
          }
        }),
      ],
    });

    const view = new EditorView({ state, parent: hostRef.current });
    editorViewOut.current = view;
    window.setTimeout(() => view.focus(), 30);

    return () => {
      if (emptySuggestTimerRef.current !== null) {
        window.clearTimeout(emptySuggestTimerRef.current);
        emptySuggestTimerRef.current = null;
      }
      if (editorViewOut.current === view) editorViewOut.current = null;
      view.destroy();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    const view = editorViewOut.current;
    if (!view) return;
    const cur = view.state.doc.toString();
    if (cur !== (value ?? '')) {
      view.dispatch({ changes: { from: 0, to: cur.length, insert: value ?? '' } });
    }
  }, [value, editorViewOut]);

  return (
    <div
      ref={hostRef}
      onKeyDownCapture={(e) => {
        if (
          e.key === 'Escape' &&
          editorViewOut.current &&
          completionStatus(editorViewOut.current.state) === 'active'
        ) {
          e.preventDefault();
          e.stopPropagation();
          closeCompletion(editorViewOut.current);
        }
      }}
      style={
        status === 'error'
          ? { borderRadius: 8, boxShadow: '0 0 0 1.5px var(--status-red)' }
          : status === 'warning'
            ? { borderRadius: 8, boxShadow: '0 0 0 1.5px var(--status-amber)' }
            : undefined
      }
    />
  );
}

const ExpressionEditorInner = forwardRef<ExpressionEditorHandle, ExpressionEditorProps>(function ExpressionEditor(
  {
    value = '',
    onChange,
    placeholder = '',
    contextData,
    sampleRows,
    sampleTargetRows,
    projectId,
    targetColMeta,
    explodeItemAlias,
    rowTransforms,
    allowClear = false,
    addonBefore,
    showInlineMessage = false,
    validateOnMount = true,
    autoFocus = false,
    defaultModalOpen = false,
    onBlur,
    onValidationChange,
    className,
    style,
  },
  ref
) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const modalCmViewRef = useRef<EditorView | null>(null);
  const placeholderCompRef = useRef<Compartment>(new Compartment());
  const onChangeRef = useRef(onChange);
  const onBlurRef = useRef(onBlur);
  onBlurRef.current = onBlur;
  const onValidationChangeRef = useRef(onValidationChange);
  const contextDataRef = useRef(contextData);
  const reqSeqRef = useRef(0);
  const hasEditedRef = useRef(false);
  const lastReportedKeyRef = useRef<string>('__INIT__');
  const modalReqSeqRef = useRef(0);
  const modalOpenRef = useRef(defaultModalOpen);
  const emptySuggestTimerRef = useRef<number | null>(null);

  const [focused, setFocused] = useState(false);
  const [hovered, setHovered] = useState(false);
  const [validation, setValidation] = useState<ValidationState>({
    status: 'idle',
    message: '',
    variables: [],
  });

  // Expandable multiline modal state (CodeMirror 6 + Live Sandbox)
  const [modalOpen, setModalOpen] = useState(defaultModalOpen);
  modalOpenRef.current = modalOpen;
  const [modalDraft, setModalDraft] = useState(defaultModalOpen ? value ?? '' : '');
  const [modalValidation, setModalValidation] = useState<ValidationState>({
    status: 'idle',
    message: '',
    variables: [],
  });
  const [sandboxLoading, setSandboxLoading] = useState(false);
  const [sandboxResults, setSandboxResults] = useState<
    Array<{ ok: boolean; value?: string; type?: string; error?: string; ctxValues?: Record<string, string | null>; ctxErrors?: Record<string, string> }>
  >([]);
  const [sandboxOverrides, setSandboxOverrides] = useState<Record<string, string>>({});
  const [sandboxRowIdx, setSandboxRowIdx] = useState(0);

  onChangeRef.current = onChange;
  onValidationChangeRef.current = onValidationChange;
  contextDataRef.current = contextData;

  const reportToParent = (next: ValidationState) => {
    const cb = onValidationChangeRef.current;
    if (!cb) return;
    if (next.status === 'idle') {
      if (lastReportedKeyRef.current !== 'idle') {
        lastReportedKeyRef.current = 'idle';
        cb(null);
      }
      return;
    }
    const key = `${next.status}::${next.message}`;
    if (lastReportedKeyRef.current === key) return;
    lastReportedKeyRef.current = key;
    cb({
      valid: next.status !== 'error',
      severity: next.status,
      message: next.message,
    });
  };

  const applyValidation = (next: ValidationState) => {
    setValidation(next);
    reportToParent(next);
  };

  useImperativeHandle(ref, () => ({
    focus: () => {
      viewRef.current?.focus();
    },
    insertAtCursor: (text: string) => {
      const view = viewRef.current;
      if (!view) {
        const cur = value ?? '';
        const needsSpace = cur.length > 0 && !/[\s(\[,]$/.test(cur);
        hasEditedRef.current = true;
        onChangeRef.current(needsSpace ? `${cur} ${text}` : `${cur}${text}`);
        return;
      }
      const { from, to } = view.state.selection.main;
      const beforeChar = from > 0 ? view.state.doc.sliceString(from - 1, from) : '';
      const afterChar = to < view.state.doc.length ? view.state.doc.sliceString(to, to + 1) : '';
      const padLeft = beforeChar && /[A-Za-z0-9_.)'"]/.test(beforeChar) ? ' ' : '';
      const padRight = afterChar && /[A-Za-z0-9_('"]/.test(afterChar) ? ' ' : '';
      const insertText = `${padLeft}${text}${padRight}`;
      hasEditedRef.current = true;
      view.dispatch({
        changes: { from, to, insert: insertText },
        selection: { anchor: from + insertText.length },
      });
      view.focus();
    },
  }));

  const evaluateResultWithContext = (res: CachedValidation): ValidationState => {
    if (!res.valid || res.severity === 'error') {
      return { status: 'error', message: res.message || '表达式语法错误', variables: res.variables || [] };
    }
    const unknown = findUnknownVariables(res.variables || [], contextDataRef.current);
    if (unknown.length > 0) {
      return {
        status: 'warning',
        message: formatUnknownVariablesWarning(unknown),
        variables: res.variables || [],
      };
    }
    return { status: 'ok', message: '公式语法校验通过', variables: res.variables || [] };
  };

  // Preserve existing validation report across unmount (cell blur in FieldMappingGrid should not wipe out errors)

  // Mount CodeMirror 6 once
  useEffect(() => {
    if (!hostRef.current) return;

    const completionSource = createAviatorCompletionSource(() => contextDataRef.current);

    const cmTheme = EditorView.theme({
      '&.cm-editor': {
        backgroundColor: 'transparent',
        fontSize: 'var(--fs-sm)',
        fontFamily: 'var(--font-mono)',
        color: 'var(--text-primary)',
        width: '100%',
      },
      '&.cm-focused': {
        outline: 'none',
      },
      '.cm-scroller': {
        overflowX: 'auto',
        overflowY: 'hidden',
        fontFamily: 'var(--font-mono)',
        lineHeight: 'calc(var(--ctrl-h-sm) - 4px)',
        scrollbarWidth: 'none',
      },
      '.cm-scroller::-webkit-scrollbar': {
        display: 'none',
      },
      '.cm-content': {
        padding: '0 4px 0 8px',
        minHeight: 'calc(var(--ctrl-h-sm) - 4px)',
        caretColor: 'var(--text-primary)',
      },
      '.cm-line': {
        padding: 0,
      },
      '.cm-placeholder': {
        color: 'var(--text-subtle)',
        fontFamily: 'var(--font-sans)',
        fontSize: 'var(--fs-xs)',
      },
    });

    const exprKeymap = keymap.of([
      {
        key: 'Tab',
        run: (view) => {
          if (completionStatus(view.state) === 'active') {
            return acceptCompletion(view);
          }
          return false;
        },
      },
      {
        key: 'Enter',
        run: (view) => {
          if (completionStatus(view.state) === 'active') {
            return acceptCompletion(view);
          }
          return true;
        },
      },
      {
        key: 'Ctrl-Space',
        run: startCompletionSafely,
      },
      {
        key: 'Alt-/',
        run: startCompletionSafely,
      },
      {
        key: 'Mod-i',
        run: startCompletionSafely,
      },
    ]);

    const state = EditorState.create({
      doc: value ?? '',
      extensions: [
        cmTheme,
        history(),
        bracketMatching(),
        closeBrackets(),
        ...aviatorHighlightExtensions,
        singleLineFilter,
        placeholderCompRef.current.of(cmPlaceholder(placeholder)),
        tooltips({
          position: 'fixed',
          parent: document.body,
        }),
        autocompletion({
          override: [completionSource],
          activateOnTyping: true,
          activateOnTypingDelay: 60,
          maxRenderedOptions: 100,
          icons: true,
          optionClass: () => 'cm-expr-opt',
        }),
        exprKeymap,
        keymap.of([...completionKeymap, ...closeBracketsKeymap, ...defaultKeymap, ...historyKeymap]),
        EditorView.updateListener.of((update) => {
          if (update.focusChanged) {
            setFocused(update.view.hasFocus);
            if (update.view.hasFocus) {
              if (update.state.doc.toString().trim().length === 0) {
                if (emptySuggestTimerRef.current !== null) {
                  window.clearTimeout(emptySuggestTimerRef.current);
                }
                emptySuggestTimerRef.current = window.setTimeout(() => {
                  emptySuggestTimerRef.current = null;
                  const v = viewRef.current;
                  if (
                    v &&
                    v.hasFocus &&
                    !modalOpenRef.current &&
                    v.state.doc.toString().trim().length === 0 &&
                    completionStatus(v.state) === null
                  ) {
                    startCompletionSafely(v);
                  }
                }, 40);
              }
            } else {
              if (emptySuggestTimerRef.current !== null) {
                window.clearTimeout(emptySuggestTimerRef.current);
                emptySuggestTimerRef.current = null;
              }
              // Defer blur callback slightly so suffix button clicks (fx/clear/expand) don't unmount prematurely
              window.setTimeout(() => {
                if (!modalOpenRef.current && !viewRef.current?.hasFocus) {
                  onBlurRef.current?.();
                }
              }, 140);
            }
          }
          if (update.docChanged && !update.transactions.every((tr) => tr.annotation(externalSyncAnnotation))) {
            hasEditedRef.current = true;
            const nextVal = update.state.doc.toString();
            onChangeRef.current(nextVal);
          }
        }),
      ],
    });

    const view = new EditorView({
      state,
      parent: hostRef.current,
    });
    viewRef.current = view;

    const handleCaptureScroll = (ev: Event) => {
      if (completionStatus(view.state) === null) return;
      const target = ev.target as Node | null;
      if (target && target instanceof Element) {
        if (target.closest('.cm-tooltip')) return;
        if (view.dom.contains(target)) return;
      }
      closeCompletion(view);
    };
    window.addEventListener('scroll', handleCaptureScroll, true);

    if (autoFocus && !defaultModalOpen) {
      window.setTimeout(() => {
        if (viewRef.current) {
          const end = viewRef.current.state.doc.length;
          viewRef.current.dispatch({ selection: { anchor: end } });
          viewRef.current.focus();
        }
      }, 0);
    }

    return () => {
      window.removeEventListener('scroll', handleCaptureScroll, true);
      if (emptySuggestTimerRef.current !== null) {
        window.clearTimeout(emptySuggestTimerRef.current);
        emptySuggestTimerRef.current = null;
      }
      view.destroy();
      viewRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Sync external value changes into CodeMirror without remounting
  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    const current = view.state.doc.toString();
    const target = value ?? '';
    if (current !== target) {
      view.dispatch({
        changes: { from: 0, to: current.length, insert: target },
        annotations: externalSyncAnnotation.of(true),
      });
    }
  }, [value]);

  // Update dynamic placeholder without remounting
  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    view.dispatch({
      effects: placeholderCompRef.current.reconfigure(cmPlaceholder(placeholder)),
    });
  }, [placeholder]);

  // Debounced backend Aviator syntax validation
  useEffect(() => {
    const trimmed = (value ?? '').trim();
    if (!trimmed || (contextData.mode === 'condition' && trimmed.toLowerCase() === 'true')) {
      applyValidation({ status: 'idle', message: '', variables: [] });
      return;
    }

    if (!validateOnMount && !hasEditedRef.current) {
      return;
    }

    const cacheKey = `${contextData.mode}::${trimmed}`;
    const cached = validationCache.get(cacheKey);
    if (cached) {
      applyValidation(evaluateResultWithContext(cached));
      return;
    }

    const seq = ++reqSeqRef.current;
    const delayMs = hasEditedRef.current ? 320 : 180 + Math.floor(Math.random() * 140);
    const timer = window.setTimeout(async () => {
      try {
        const res = await api.validateExpr(trimmed, contextData.mode);
        cacheValidation(cacheKey, res);
        if (seq !== reqSeqRef.current) return;
        applyValidation(evaluateResultWithContext(res));
      } catch {
        if (seq !== reqSeqRef.current) return;
        applyValidation({
          status: 'warning',
          message: '表达式在线语法校验暂时不可用（网络或服务异常）',
          variables: [],
        });
      }
    }, delayMs);

    return () => window.clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [value, contextData.mode, validateOnMount]);

  // Re-run local unknown-variable check when source columns / contextVars / targetColumns update
  useEffect(() => {
    const trimmed = (value ?? '').trim();
    if (!trimmed || (contextData.mode === 'condition' && trimmed.toLowerCase() === 'true')) return;
    const cached = validationCache.get(`${contextData.mode}::${trimmed}`);
    if (cached) {
      applyValidation(evaluateResultWithContext(cached));
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [contextData.sourceColumns, contextData.contextVars, contextData.explodeItemAlias, contextData.targetColumns]);

  // Live validation inside expandable multiline modal
  useEffect(() => {
    if (!modalOpen) return;
    const trimmed = modalDraft.trim();
    if (!trimmed || (contextData.mode === 'condition' && trimmed.toLowerCase() === 'true')) {
      setModalValidation({ status: 'idle', message: '', variables: [] });
      return;
    }
    const cacheKey = `${contextData.mode}::${trimmed}`;
    const cached = validationCache.get(cacheKey);
    if (cached) {
      setModalValidation(evaluateResultWithContext(cached));
      return;
    }
    const seq = ++modalReqSeqRef.current;
    const timer = window.setTimeout(async () => {
      try {
        const res = await api.validateExpr(trimmed, contextData.mode);
        cacheValidation(cacheKey, res);
        if (seq !== modalReqSeqRef.current) return;
        setModalValidation(evaluateResultWithContext(res));
      } catch {
        if (seq !== modalReqSeqRef.current) return;
        setModalValidation({
          status: 'warning',
          message: '在线语法校验暂时不可用（网络或服务异常）',
          variables: [],
        });
      }
    }, 300);
    return () => window.clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [modalOpen, modalDraft, contextData.mode]);

  const handleTriggerSuggest = (e: React.MouseEvent) => {
    e.stopPropagation();
    const view = viewRef.current;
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
      if (viewRef.current) {
        viewRef.current.focus();
        startCompletionSafely(viewRef.current);
      }
    }, 0);
  };

  const handleModalTriggerSuggest = (e: React.MouseEvent) => {
    e.stopPropagation();
    const view = modalCmViewRef.current;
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
      if (modalCmViewRef.current) {
        modalCmViewRef.current.focus();
        startCompletionSafely(modalCmViewRef.current);
      }
    }, 0);
  };

  const handleClear = (e: React.MouseEvent) => {
    e.stopPropagation();
    hasEditedRef.current = true;
    onChange('');
    viewRef.current?.focus();
  };

  const handleOpenModal = (e: React.MouseEvent) => {
    e.stopPropagation();
    setModalDraft(value ?? '');
    setModalValidation(validation);
    setSandboxResults([]);
    setSandboxOverrides({});
    setSandboxRowIdx(0);
    setModalOpen(true);
  };

  const handleModalInsert = (snippet: string) => {
    const view = modalCmViewRef.current;
    if (!view) {
      setModalDraft((prev) => (prev ? `${prev} ${snippet}` : snippet));
      return;
    }
    const { from, to } = view.state.selection.main;
    const beforeChar = from > 0 ? view.state.doc.sliceString(from - 1, from) : '';
    const afterChar = to < view.state.doc.length ? view.state.doc.sliceString(to, to + 1) : '';
    const padLeft = beforeChar && /[A-Za-z0-9_.)'"]/.test(beforeChar) ? ' ' : '';
    const padRight = afterChar && /[A-Za-z0-9_('"]/.test(afterChar) ? ' ' : '';
    const insertText = `${padLeft}${snippet}${padRight}`;
    view.dispatch({
      changes: { from, to, insert: insertText },
      selection: { anchor: from + insertText.length },
    });
    view.focus();
  };

  const effectiveExplodeAlias = (explodeItemAlias || contextData.explodeItemAlias || '').trim();

  const handleRunSandboxEval = async () => {
    const trimmed = modalDraft.trim();
    if (!trimmed) return;
    const rowCount = Math.max(
      1,
      Math.min(5, Math.max(sampleRows?.length || 0, sampleTargetRows?.length || 0))
    );
    const baseRows = Array.from({ length: rowCount }, (_, idx) => {
      const merged: Record<string, unknown> = { ...(sampleRows?.[idx] || {}) };
      if (effectiveExplodeAlias && !lookupRowValue(merged, effectiveExplodeAlias).found) {
        merged[effectiveExplodeAlias] = `sample_item_${idx + 1}`;
      }
      if (idx === sandboxRowIdx) {
        const existingKeys = Object.keys(merged);
        Object.entries(sandboxOverrides).forEach(([k, v]) => {
          if (k.toLowerCase().startsWith('$tgt.')) return;
          const resolvedVal = v === '__NULL__' ? null : v;
          merged[k] = resolvedVal;
          const kLow = k.toLowerCase();
          const kBare = kLow.includes('.') ? kLow.slice(kLow.indexOf('.') + 1) : kLow;
          for (const ek of existingKeys) {
            const ekLow = ek.toLowerCase();
            const ekBare = ekLow.includes('.') ? ekLow.slice(ekLow.indexOf('.') + 1) : ekLow;
            if (ekLow === kLow || ekBare === kBare) {
              merged[ek] = resolvedVal;
            }
          }
        });
      }
      return merged;
    });

    const hasTgtOverrides = Object.keys(sandboxOverrides).some((k) =>
      k.toLowerCase().startsWith('$tgt.')
    );
    const baseTargetRows =
      (sampleTargetRows && sampleTargetRows.length > 0) || hasTgtOverrides
        ? Array.from({ length: rowCount }, (_, idx) => {
            const mergedTgt: Record<string, unknown> = { ...(sampleTargetRows?.[idx] || {}) };
            if (idx === sandboxRowIdx) {
              const existingKeys = Object.keys(mergedTgt);
              Object.entries(sandboxOverrides).forEach(([k, v]) => {
                if (!k.toLowerCase().startsWith('$tgt.')) return;
                const colKey = k.slice(5).trim();
                if (!colKey) return;
                const resolvedVal = v === '__NULL__' ? null : v;
                mergedTgt[colKey] = resolvedVal;
                const colLow = colKey.toLowerCase();
                for (const ek of existingKeys) {
                  if (ek.toLowerCase() === colLow) {
                    mergedTgt[ek] = resolvedVal;
                  }
                }
              });
            }
            return mergedTgt;
          })
        : undefined;

    setSandboxLoading(true);
    try {
      const payload: Parameters<typeof api.evalExprSandbox>[0] & {
        targetRows?: Record<string, unknown>[];
      } = {
        expr: trimmed,
        mode: contextData.mode,
        projectId,
        rows: baseRows,
        contextVars: contextData.contextVars?.filter((cv) => cv.name?.trim() && cv.expr?.trim()),
        ...(baseTargetRows ? { targetRows: baseTargetRows } : {}),
      };
      const res = await api.evalExprSandbox(payload);
      setSandboxResults(res.results || []);
    } catch (e: unknown) {
      setSandboxResults([{ ok: false, error: e instanceof Error ? e.message : '试算失败' }]);
    } finally {
      setSandboxLoading(false);
    }
  };

  const handleModalClose = () => {
    setModalOpen(false);
    if (defaultModalOpen) {
      window.setTimeout(() => {
        if (!viewRef.current?.hasFocus) {
          onBlurRef.current?.();
        }
      }, 0);
    }
  };

  const handleModalApply = () => {
    const trimmed = modalDraft.trim();
    hasEditedRef.current = true;
    onChange(trimmed);
    setModalOpen(false);
    if (defaultModalOpen) {
      window.setTimeout(() => {
        if (!viewRef.current?.hasFocus) {
          onBlurRef.current?.();
        }
      }, 0);
    } else {
      window.setTimeout(() => viewRef.current?.focus(), 0);
    }
  };

  const hasText = Boolean(value && value.length > 0);
  const showExpandBtn = hasText || focused || hovered;
  const statusClass =
    validation.status === 'error'
      ? 'is-error'
      : validation.status === 'warning'
        ? 'is-warning'
        : '';

  const isJoinMode = contextData.sourceMode === 'JOIN';
  const [modalColSearch, setModalColSearch] = useState('');
  const [modalChipsTab, setModalChipsTab] = useState<'fn' | 'src' | 'ctx'>('fn');
  const allColChips = modalOpen
    ? (contextData.sourceColumns || []).map((c) => {
        const refName = !isJoinMode && c.name.includes('.') ? c.name.slice(c.name.indexOf('.') + 1) : c.name;
        return { key: c.name, refName, comment: c.comment };
      })
    : [];
  const quickColChips = modalOpen
    ? modalColSearch.trim()
      ? allColChips.filter(
          (c) =>
            c.refName.toLowerCase().includes(modalColSearch.trim().toLowerCase()) ||
            (c.comment || '').toLowerCase().includes(modalColSearch.trim().toLowerCase())
        )
      : allColChips
    : [];

  const sandboxSampleCount = Math.min(
    5,
    Math.max(sampleRows?.length || 0, sampleTargetRows?.length || 0)
  );
  const activeSandboxRow = sampleRows?.[sandboxRowIdx];
  const activeSandboxTargetRow = sampleTargetRows?.[sandboxRowIdx];
  const referencedVars = modalValidation.variables.filter((v) => !v.startsWith('$') && !['string', 'math', 'seq'].includes(v));
  const referencedTgtVars = (() => {
    const out: string[] = [];
    const seen = new Set<string>();
    const addTgt = (raw: string) => {
      const low = raw.toLowerCase();
      if (!low.startsWith('$tgt.') || low.length <= 5 || seen.has(low)) return;
      seen.add(low);
      out.push(raw);
    };
    modalValidation.variables.forEach(addTgt);
    const re = /\$tgt\.([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_\u4e00-\u9fa5]*)/g;
    let m: RegExpExecArray | null;
    while ((m = re.exec(modalDraft)) !== null) {
      addTgt(`$tgt.${m[1]}`);
    }
    return out;
  })();
  const sandboxEditableKeys = (() => {
    const base =
      referencedTgtVars.length > 0 || referencedVars.length > 0
        ? [...referencedTgtVars, ...referencedVars].slice(0, 6)
        : activeSandboxRow
          ? Object.keys(activeSandboxRow).slice(0, 4)
          : [];
    if (effectiveExplodeAlias && !base.some((k) => k.toLowerCase() === effectiveExplodeAlias.toLowerCase())) {
      return [effectiveExplodeAlias, ...base].slice(0, 6);
    }
    return base;
  })();

  const shell = (
    <div
      className={`expr-editor-box ${focused ? 'is-focused' : ''} ${statusClass} ${addonBefore ? 'has-addon' : ''} ${className || ''}`}
      style={style}
      onClick={() => viewRef.current?.focus()}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => setHovered(false)}
    >
      <div ref={hostRef} className="expr-editor-cm-host" />
      <div className="expr-editor-suffix" onClick={(e) => e.stopPropagation()}>
        <Tooltip title="唤起公式与字段提示（也可直接输入 @）">
          <button
            type="button"
            className="expr-editor-fx-btn"
            aria-label="唤起公式与字段提示"
            onMouseDown={(e) => {
              e.preventDefault();
              e.stopPropagation();
            }}
            onClick={handleTriggerSuggest}
          >
            fx
          </button>
        </Tooltip>
        {allowClear && hasText && (
          <button
            type="button"
            className="expr-editor-clear"
            title="清空"
            aria-label="清空表达式"
            onClick={handleClear}
          >
            <X size={12} strokeWidth={2} />
          </button>
        )}
        {showExpandBtn && (
          <Tooltip title="展开多行 IDE 编辑器与沙盒试算">
            <button
              type="button"
              className="expr-editor-clear"
              aria-label="展开多行表达式编辑器"
              onClick={handleOpenModal}
            >
              <Maximize2 size={11} strokeWidth={2} />
            </button>
          </Tooltip>
        )}
        {validation.status === 'error' && (
          <Tooltip title={validation.message} placement="topRight">
            <span className="expr-editor-status-icon is-error">
              <AlertCircle size={13} strokeWidth={2} />
            </span>
          </Tooltip>
        )}
        {validation.status === 'warning' && (
          <Tooltip title={validation.message} placement="topRight">
            <span className="expr-editor-status-icon is-warning">
              <AlertTriangle size={13} strokeWidth={2} />
            </span>
          </Tooltip>
        )}
        {validation.status === 'ok' && (
          <Tooltip title={validation.message} placement="topRight">
            <span className="expr-editor-status-icon is-ok">
              <CheckCircle2 size={13} strokeWidth={2} />
            </span>
          </Tooltip>
        )}
      </div>
    </div>
  );

  return (
    <div className="expr-editor-root">
      {addonBefore ? (
        <div className="expr-editor-group">
          <span className="expr-editor-addon">{addonBefore}</span>
          {shell}
        </div>
      ) : (
        shell
      )}
      {showInlineMessage && (validation.status === 'error' || validation.status === 'warning') && (
        <div className={`expr-editor-inline-msg is-${validation.status}`}>
          {validation.message}
        </div>
      )}

      {modalOpen && (
      <Modal
        open={modalOpen}
        centered
        zIndex={1120}
        title={
          <Space size={8}>
            <span>
              {contextData.mode === 'condition'
                ? '条件写入表达式 · 多行编辑与试算'
                : '自定义公式 · 多行编辑与试算'}
            </span>
            <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 400, color: 'var(--text-muted)' }}>
              （支持语法高亮、输入 @ 或点 fx 补全与真实样本沙盒试算）
            </span>
          </Space>
        }
        width="min(960px, 94vw)"
        destroyOnHidden
        styles={{ body: { maxHeight: 'calc(100vh - 170px)', overflowY: 'auto', padding: '12px 16px' } }}
        onCancel={handleModalClose}
        footer={
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, flexWrap: 'wrap' }}>
            <div style={{ fontSize: 'var(--fs-xs)', display: 'flex', alignItems: 'center', gap: 6 }}>
              {modalValidation.status === 'error' && (
                <span style={{ color: 'var(--status-red-text)', display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                  <AlertCircle size={13} strokeWidth={2} />
                  {modalValidation.message}
                </span>
              )}
              {modalValidation.status === 'warning' && (
                <span style={{ color: 'var(--status-amber-text)', display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                  <AlertTriangle size={13} strokeWidth={2} />
                  {modalValidation.message}
                </span>
              )}
              {modalValidation.status === 'ok' && (
                <span style={{ color: 'var(--status-green-text)', display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                  <CheckCircle2 size={13} strokeWidth={2} />
                  {modalValidation.message}
                </span>
              )}
              {modalValidation.status === 'idle' && (
                <span style={{ color: 'var(--text-muted)' }}>
                  支持多行脚本排版与缩进，应用时将完整保留换行格式
                </span>
              )}
            </div>
            <Space size={8}>
              <Button onClick={handleModalClose}>取消</Button>
              <Button type="primary" onClick={handleModalApply}>
                应用表达式 (Ctrl+Enter)
              </Button>
            </Space>
          </div>
        }
      >
        <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          {modalOpen && (
            <div style={{ position: 'relative' }}>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  marginBottom: 6,
                  gap: 8,
                }}
              >
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  提示：直接输入字母、中文注释或 <span className="code-inline">@</span> 即可实时联想函数与字段
                </span>
                <button
                  type="button"
                  className="expr-editor-modal-fx-btn"
                  onMouseDown={(e) => {
                    e.preventDefault();
                    e.stopPropagation();
                  }}
                  onClick={handleModalTriggerSuggest}
                >
                  <span className="expr-editor-fx-glyph">fx</span>
                  <span>唤起公式提示</span>
                </button>
              </div>
              <MultilineAviatorCm
                value={modalDraft}
                onChange={setModalDraft}
                placeholder={placeholder}
                contextDataRef={contextDataRef}
                onCtrlEnter={handleModalApply}
                editorViewOut={modalCmViewRef}
                status={
                  modalValidation.status === 'error'
                    ? 'error'
                    : modalValidation.status === 'warning'
                      ? 'warning'
                      : undefined
                }
              />
            </div>
          )}

          {/* Interactive Sample Sandbox Evaluation Strip */}
          <div
            style={{
              border: '1px solid var(--border-default)',
              borderRadius: 8,
              background: 'var(--bg-subtle)',
              padding: '8px 10px',
              display: 'flex',
              flexDirection: 'column',
              gap: 8,
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
              <Space size={8}>
                <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)' }}>
                  实时公式试算预览
                </span>
                {sandboxSampleCount > 1 && (
                  <Space size={4}>
                    {Array.from({ length: sandboxSampleCount }, (_, idx) => (
                      <button
                        key={idx}
                        type="button"
                        className={`route-cond-col-chip mono${sandboxRowIdx === idx ? ' is-selected' : ''}`}
                        style={
                          sandboxRowIdx === idx
                            ? {
                                background: 'var(--text-primary)',
                                color: 'var(--bg-surface)',
                                borderColor: 'var(--text-primary)',
                              }
                            : undefined
                        }
                        onClick={() => {
                          setSandboxRowIdx(idx);
                          setSandboxOverrides({});
                        }}
                      >
                        样本#{idx + 1}
                      </button>
                    ))}
                  </Space>
                )}
              </Space>
              <Space size={6}>
                {Object.keys(sandboxOverrides).length > 0 && (
                  <Button
                    size="small"
                    icon={<RotateCcw size={11} strokeWidth={2} />}
                    onClick={() => setSandboxOverrides({})}
                  >
                    还原样本值
                  </Button>
                )}
                <Button
                  size="small"
                  type="primary"
                  loading={sandboxLoading}
                  disabled={!modalDraft.trim() || modalValidation.status === 'error'}
                  icon={<Play size={11} strokeWidth={2} />}
                  onClick={() => void handleRunSandboxEval()}
                >
                  试算当前公式
                </Button>
              </Space>
            </div>

            {/* Target column capacity & post-transforms context strip */}
            {(targetColMeta || (rowTransforms && rowTransforms.length > 0)) && (
              <div
                style={{
                  display: 'flex',
                  flexWrap: 'wrap',
                  alignItems: 'center',
                  gap: 8,
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-muted)',
                }}
              >
                {targetColMeta && (
                  <span className="mono">
                    目标列：<strong style={{ color: 'var(--text-primary)' }}>{targetColMeta.name}</strong>
                    {targetColMeta.dataType ? ` (${targetColMeta.dataType})` : ''}
                    {targetColMeta.maxByteLen
                      ? ` · 上限 ${targetColMeta.maxByteLen} BYTE`
                      : targetColMeta.length
                        ? ` · 长度 ${targetColMeta.length}`
                        : ''}
                  </span>
                )}
                {rowTransforms && rowTransforms.length > 0 && (
                  <span className="mono" style={{ color: 'var(--accent-blue-text)' }}>
                    后置清洗：{rowTransforms.join(' → ')}
                  </span>
                )}
              </div>
            )}

            {/* Variable Watch Strip: displays referenced source vars, $tgt vars & resolved $ctx values on active sample row */}
            {(referencedVars.length > 0 ||
              referencedTgtVars.length > 0 ||
              effectiveExplodeAlias ||
              (sandboxResults[sandboxRowIdx]?.ctxValues && Object.keys(sandboxResults[sandboxRowIdx].ctxValues!).length > 0) ||
              (sandboxResults[sandboxRowIdx]?.ctxErrors && Object.keys(sandboxResults[sandboxRowIdx].ctxErrors!).length > 0)) && (
              <div
                style={{
                  display: 'flex',
                  flexWrap: 'wrap',
                  gap: 6,
                  padding: '6px 8px',
                  borderRadius: 6,
                  background: 'var(--bg-surface)',
                  border: '1px solid var(--border-default)',
                  fontSize: 'var(--fs-xs)',
                }}
              >
                <span style={{ color: 'var(--text-muted)', fontWeight: 600 }}>变量监视 (样本 #{sandboxRowIdx + 1})：</span>
                {referencedTgtVars.slice(0, 8).map((vName) => {
                  const colName = vName.slice(5);
                  const tgtHit = lookupRowValue(activeSandboxTargetRow, colName);
                  const val =
                    vName in sandboxOverrides
                      ? sandboxOverrides[vName] === '__NULL__'
                        ? null
                        : sandboxOverrides[vName]
                      : tgtHit.found
                        ? tgtHit.value
                        : undefined;
                  const typeTag = val === null || val === undefined ? 'nil' : typeof val;
                  const display = val === null || val === undefined ? 'NULL' : String(val);
                  return (
                    <span
                      key={vName}
                      className="mono"
                      style={{
                        padding: '1px 6px',
                        borderRadius: 4,
                        background: 'var(--brand-soft)',
                        border: '1px solid var(--brand-border)',
                        color: 'var(--brand-text)',
                      }}
                    >
                      <span style={{ fontWeight: 600 }}>{vName}</span>=
                      <span>{display.length > 20 ? `${display.slice(0, 20)}…` : display}</span>
                      <span style={{ opacity: 0.72, marginLeft: 3 }}>({typeTag})</span>
                    </span>
                  );
                })}
                {referencedVars.slice(0, 8).map((vName) => {
                  const rowHit = lookupRowValue(activeSandboxRow, vName);
                  const val =
                    vName in sandboxOverrides
                      ? sandboxOverrides[vName] === '__NULL__'
                        ? null
                        : sandboxOverrides[vName]
                      : rowHit.found
                        ? rowHit.value
                        : effectiveExplodeAlias && vName.toLowerCase() === effectiveExplodeAlias.toLowerCase()
                          ? `sample_item_${sandboxRowIdx + 1}`
                          : undefined;
                  const typeTag = val === null || val === undefined ? 'nil' : typeof val;
                  const display = val === null || val === undefined ? 'NULL' : String(val);
                  return (
                    <span
                      key={vName}
                      className="mono"
                      style={{
                        padding: '1px 6px',
                        borderRadius: 4,
                        background: val === null || val === undefined ? 'var(--status-amber-soft)' : 'var(--bg-subtle)',
                        border: '1px solid var(--border-default)',
                        color: 'var(--text-primary)',
                      }}
                    >
                      <span style={{ color: 'var(--text-muted)' }}>{vName}</span>=
                      <span>{display.length > 20 ? `${display.slice(0, 20)}…` : display}</span>
                      <span style={{ color: 'var(--text-subtle)', marginLeft: 3 }}>({typeTag})</span>
                    </span>
                  );
                })}
                {effectiveExplodeAlias &&
                  !referencedVars.some((v) => v.toLowerCase() === effectiveExplodeAlias.toLowerCase()) && (() => {
                    const exVal =
                      effectiveExplodeAlias in sandboxOverrides
                        ? sandboxOverrides[effectiveExplodeAlias] === '__NULL__'
                          ? null
                          : sandboxOverrides[effectiveExplodeAlias]
                        : `sample_item_${sandboxRowIdx + 1}`;
                    return (
                      <span
                        key={`explode_${effectiveExplodeAlias}`}
                        className="mono"
                        style={{
                          padding: '1px 6px',
                          borderRadius: 4,
                          background: 'var(--status-violet-soft)',
                          border: '1px solid var(--status-violet-border)',
                          color: 'var(--status-violet-text)',
                        }}
                      >
                        {effectiveExplodeAlias}={exVal === null ? 'NULL' : String(exVal)} (拆行项)
                      </span>
                    );
                  })()}
                {Object.entries(sandboxResults[sandboxRowIdx]?.ctxValues || {}).map(([k, v]) => {
                  const ctxErr = sandboxResults[sandboxRowIdx]?.ctxErrors?.[k];
                  return (
                    <Tooltip key={`ctx_${k}`} title={ctxErr ? `上下文变量 $ctx.${k} 求值失败：${ctxErr}` : undefined}>
                      <span
                        className="mono"
                        style={
                          ctxErr
                            ? {
                                padding: '1px 6px',
                                borderRadius: 4,
                                background: 'var(--status-red-soft)',
                                border: '1px solid var(--status-red-border)',
                                color: 'var(--status-red-text)',
                              }
                            : {
                                padding: '1px 6px',
                                borderRadius: 4,
                                background: 'var(--status-violet-soft)',
                                border: '1px solid var(--status-violet-border)',
                                color: 'var(--status-violet-text)',
                              }
                        }
                      >
                        $ctx.{k}={ctxErr ? `ERR(${ctxErr.slice(0, 28)})` : v === null || v === undefined ? 'NULL' : v}
                      </span>
                    </Tooltip>
                  );
                })}
                {Object.entries(sandboxResults[sandboxRowIdx]?.ctxErrors || {})
                  .filter(([k]) => !(sandboxResults[sandboxRowIdx]?.ctxValues && k in sandboxResults[sandboxRowIdx].ctxValues!))
                  .map(([k, err]) => (
                    <Tooltip key={`ctx_err_${k}`} title={`上下文变量 $ctx.${k} 求值失败：${err}`}>
                      <span
                        className="mono"
                        style={{
                          padding: '1px 6px',
                          borderRadius: 4,
                          background: 'var(--status-red-soft)',
                          border: '1px solid var(--status-red-border)',
                          color: 'var(--status-red-text)',
                        }}
                      >
                        $ctx.{k}=ERR({err.slice(0, 28)})
                      </span>
                    </Tooltip>
                  ))}
              </div>
            )}

            {sandboxEditableKeys.length > 0 && (
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, alignItems: 'center' }}>
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  边界值微调（输入 <span className="mono">__NULL__</span> 测空值）：
                </span>
                {sandboxEditableKeys.map((colKey) => {
                  const isTgtKey = colKey.toLowerCase().startsWith('$tgt.');
                  const rowHit = isTgtKey
                    ? lookupRowValue(activeSandboxTargetRow, colKey.slice(5))
                    : lookupRowValue(activeSandboxRow, colKey);
                  const rawOrig = rowHit.found
                    ? rowHit.value
                    : !isTgtKey && effectiveExplodeAlias && colKey.toLowerCase() === effectiveExplodeAlias.toLowerCase()
                      ? `sample_item_${sandboxRowIdx + 1}`
                      : undefined;
                  const origText = rawOrig === null || rawOrig === undefined ? '__NULL__' : String(rawOrig);
                  const curVal = colKey in sandboxOverrides ? sandboxOverrides[colKey] : origText;
                  return (
                    <Input
                      key={colKey}
                      size="small"
                      className="mono"
                      addonBefore={<span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>{colKey}</span>}
                      style={{ width: 205 }}
                      value={curVal}
                      onChange={(e) =>
                        setSandboxOverrides((prev) => ({
                          ...prev,
                          [colKey]: e.target.value,
                        }))
                      }
                    />
                  );
                })}
              </div>
            )}

            {sandboxResults.length > 0 && (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                {sandboxResults.map((res, idx) => {
                  const isNullVal = res.value === null || res.value === undefined;
                  const valStr = isNullVal ? '' : String(res.value);
                  const byteLen = isNullVal ? 0 : utf8ByteLength(valStr);
                  const charLen = valStr.length;
                  const inferredType =
                    res.type ||
                    (isNullVal
                      ? 'NULL'
                      : valStr === 'true' || valStr === 'false'
                        ? 'boolean'
                        : /^[+-]?\d+(?:\.\d+)?$/.test(valStr)
                          ? 'number'
                          : 'string');
                  const capBytes = targetColMeta?.maxByteLen;
                  const capChars = targetColMeta?.length;
                  const byteOverflow = Boolean(!isNullVal && capBytes && capBytes > 0 && byteLen > capBytes);
                  const charOverflow = Boolean(!isNullVal && !capBytes && capChars && capChars > 0 && charLen > capChars);
                  const isOverflow = res.ok && (byteOverflow || charOverflow);

                  return (
                    <div
                      key={idx}
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 8,
                        flexWrap: 'wrap',
                        fontSize: 'var(--fs-xs)',
                        padding: '4px 8px',
                        borderRadius: 6,
                        background: isOverflow ? 'var(--status-red-soft)' : 'var(--bg-surface)',
                        border: `1px solid ${!res.ok || isOverflow ? 'var(--status-red-border)' : 'var(--border-default)'}`,
                      }}
                    >
                      <div style={{ display: 'flex', alignItems: 'center', gap: 8, minWidth: 0, flex: 1 }}>
                        <span className="mono" style={{ color: 'var(--text-muted)', flexShrink: 0 }}>
                          样本 #{idx + 1}
                        </span>
                        {res.ok ? (
                          <span
                            className="mono"
                            style={{
                              color: isOverflow ? 'var(--status-red-text)' : 'var(--status-green-text)',
                              wordBreak: 'break-all',
                            }}
                          >
                            ⇒ {isNullVal ? 'NULL' : valStr}
                          </span>
                        ) : (
                          <span className="mono" style={{ color: 'var(--status-red-text)', wordBreak: 'break-all' }}>
                            ✗ {res.error}
                          </span>
                        )}
                      </div>
                      {res.ok && (
                        <Space size={4} style={{ flexShrink: 0 }}>
                          <span
                            className="mono"
                            style={{
                              padding: '0 5px',
                              borderRadius: 4,
                              background: 'var(--bg-subtle)',
                              border: '1px solid var(--border-default)',
                              color: 'var(--text-muted)',
                            }}
                          >
                            {inferredType}
                          </span>
                          {!isNullVal && (
                            <span
                              className="mono"
                              style={{
                                padding: '0 5px',
                                borderRadius: 4,
                                background: isOverflow ? 'var(--status-red-soft)' : 'var(--bg-subtle)',
                                border: `1px solid ${isOverflow ? 'var(--status-red-border)' : 'var(--border-default)'}`,
                                color: isOverflow ? 'var(--status-red-text)' : 'var(--text-muted)',
                                fontWeight: isOverflow ? 600 : 400,
                              }}
                            >
                              {capBytes
                                ? `${byteLen}/${capBytes} B`
                                : capChars
                                  ? `${byteLen}B · ${charLen}/${capChars}字`
                                  : `${byteLen}B / ${charLen}字`}
                              {isOverflow ? ' 超长!' : ''}
                            </span>
                          )}
                        </Space>
                      )}
                    </div>
                  );
                })}
              </div>
            )}
          </div>

          <div className="expr-modal-chips-box">
            {(() => {
              const tgtColChips = (contextData.targetColumns || []).filter((tc) => tc.name?.trim());
              const ctxVarChips = (contextData.contextVars || []).filter((cv) => cv.name?.trim());
              const hasCtxOrTgt = tgtColChips.length > 0 || ctxVarChips.length > 0;
              const activeTab =
                modalChipsTab === 'src' && allColChips.length === 0
                  ? 'fn'
                  : modalChipsTab === 'ctx' && !hasCtxOrTgt
                    ? 'fn'
                    : modalChipsTab;
              return (
                <>
                  <div className="expr-modal-chips-bar">
                    <Segmented
                      size="small"
                      value={activeTab}
                      onChange={(v) => setModalChipsTab(v as 'fn' | 'src' | 'ctx')}
                      options={[
                        {
                          value: 'fn',
                          label: contextData.mode === 'condition' ? '常用条件片段' : '常用函数',
                        },
                        ...(allColChips.length > 0
                          ? [{ value: 'src', label: `源表字段 (${allColChips.length})` }]
                          : []),
                        ...(hasCtxOrTgt
                          ? [{ value: 'ctx', label: `$tgt & $ctx (${tgtColChips.length + ctxVarChips.length})` }]
                          : []),
                      ]}
                    />
                    {activeTab === 'src' && allColChips.length > 0 && (
                      <Input
                        size="small"
                        allowClear
                        style={{ width: 200 }}
                        placeholder="搜索源表列名或注释..."
                        value={modalColSearch}
                        onChange={(e) => setModalColSearch(e.target.value)}
                      />
                    )}
                    {activeTab !== 'src' && (
                      <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                        点击芯片在光标处插入
                      </span>
                    )}
                  </div>
                  <div className="expr-modal-chips-body">
                    {activeTab === 'fn' &&
                      (contextData.mode === 'condition'
                        ? [
                            'col != nil',
                            "col != nil && col != ''",
                            "status == '1'",
                            "include(seq.list('A', 'B'), type_col)",
                            "string.contains(name_col, 'keyword')",
                            'amount > 0',
                          ]
                        : [
                            'concat(col1, col2)',
                            "coalesce(col, 'default')",
                            "decode(col, '1', '启用', '0', '停用', '未知')",
                            "inList(col, 'A', 'B')",
                            "ifBlank(col, 'default')",
                            'substr(col, 0, 6)',
                            'round(col, 2)',
                            "formatDate(col, 'yyyy-MM-dd')",
                            "jsonGet(col, 'key')",
                            'now()',
                            "seqNext('target_table')",
                            "tableSeq('BIZ_ORDER', 8)",
                            "dict('dict_code', col, 'default')",
                            "idLookup('domain_name', old_id)",
                            "dbLookup('target_table', 'match_col', src_col, 'ret_col', 'default')",
                            "targetSql('SELECT col FROM tgt_tbl WHERE k = ?', src_col)",
                            "targetRow('SELECT c1, c2 FROM tgt_tbl WHERE k = ?', src_col)",
                            "sourceSql('SELECT col FROM old_tbl WHERE k = ?', src_col)",
                            "sourceRow('SELECT c1, c2 FROM old_tbl WHERE k = ?', src_col)",
                          ]
                      ).map((fn) => (
                        <button
                          key={fn}
                          type="button"
                          className="route-cond-col-chip mono"
                          onClick={() => handleModalInsert(fn)}
                        >
                          {fn}
                        </button>
                      ))}

                    {activeTab === 'src' &&
                      quickColChips.map((c) => (
                        <Tooltip key={c.key} title={c.comment ? `${c.refName}：${c.comment}` : c.refName}>
                          <button
                            type="button"
                            className="route-cond-col-chip mono"
                            onClick={() => handleModalInsert(c.refName)}
                          >
                            {c.refName}
                          </button>
                        </Tooltip>
                      ))}

                    {activeTab === 'ctx' && (
                      <>
                        {tgtColChips.map((tc) => (
                          <Tooltip
                            key={`tgt_${tc.name}`}
                            title={tc.comment ? `$tgt.${tc.name}：${tc.comment}` : `$tgt.${tc.name}`}
                          >
                            <button
                              type="button"
                              className="route-cond-col-chip mono"
                              style={{
                                background: 'var(--brand-soft)',
                                borderColor: 'var(--brand-border)',
                                color: 'var(--brand-text)',
                              }}
                              onClick={() => handleModalInsert(`$tgt.${tc.name}`)}
                            >
                              $tgt.{tc.name}
                            </button>
                          </Tooltip>
                        ))}
                        {ctxVarChips.map((cv) => (
                          <button
                            key={cv.name}
                            type="button"
                            className="route-cond-col-chip mono"
                            onClick={() => handleModalInsert(`$ctx.${cv.name}`)}
                          >
                            $ctx.{cv.name}
                          </button>
                        ))}
                      </>
                    )}
                  </div>
                </>
              );
            })()}
          </div>
        </div>
      </Modal>
      )}
    </div>
  );
});

const ExpressionEditor = React.memo(ExpressionEditorInner);

export default ExpressionEditor;
