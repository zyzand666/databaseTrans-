import React, { useEffect, useMemo, useState } from 'react';
import { Button, Input, Popconfirm, Popover, Space, Tooltip, message } from 'antd';
import { AlertTriangle, ArrowRight, BookPlus, Check, Plus, RotateCcw, Sparkles, Wand2, X } from 'lucide-react';
import { api } from '../../api/client';
import type { ColumnMeta, DictGroupVo, FieldMappingSpec } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import {
  inferFlashFillRulesV2,
  selectDiverseSampleRows,
  type FlashFillExampleInput,
} from './flashFillEngine';
import { evaluateInlineSampleRow, lookupRowValue } from './inlineSampleEval';

import type { QuickDictSeedItem } from './QuickDictCreateModal';

interface CustomExampleRow {
  id: string;
  srcText: string;
  desiredText: string;
}

interface FlashDraftSnapshot {
  primarySrcText: string;
  primarySrcEdited: boolean;
  desiredInput: string;
  extraSrcByRow: Record<number, string>;
  extraDesiredByRow: Record<number, string>;
  customExamples: CustomExampleRow[];
}

function parseEditableSourceToken(text: string): unknown {
  if (text.trim().toUpperCase() === 'NULL') return null;
  return text;
}

interface InlineSampleCellProps {
  fm: FieldMappingSpec;
  loading: boolean;
  hasSampleRows: boolean;
  sourceRow?: Record<string, unknown>;
  allSampleSourceRows?: Record<string, unknown>[];
  serverTargetRow?: Record<string, unknown>;
  explodedRows?: Record<string, unknown>[];
  skippedByRoute?: boolean;
  sampleVersion?: number;
  serverColError?: string;
  targetMeta?: ColumnMeta;
  dictLookupMap: Map<string, Map<string, string>>;
  dicts: DictGroupVo[];
  isJoinMode: boolean;
  stripNul?: boolean;
  onApplyPatch: (patch: Partial<FieldMappingSpec>, summaryLabel: string) => void;
  onCreateDictFromFlashFill?: (seedItems: QuickDictSeedItem[]) => void;
  onDictUpdated: (updated: DictGroupVo) => void;
}

const InlineSampleCell = React.memo(function InlineSampleCell({
  fm,
  loading,
  hasSampleRows,
  sourceRow,
  allSampleSourceRows: _allSampleSourceRows,
  serverTargetRow,
  explodedRows,
  skippedByRoute = false,
  sampleVersion = 0,
  serverColError,
  targetMeta,
  dictLookupMap,
  dicts,
  isJoinMode,
  stripNul = true,
  onApplyPatch,
  onCreateDictFromFlashFill: _onCreateDictFromFlashFill,
  onDictUpdated,
}: InlineSampleCellProps) {
  const [flashOpen, setFlashOpen] = useState(false);
  const [primarySrcText, setPrimarySrcText] = useState('');
  const [primarySrcEdited, setPrimarySrcEdited] = useState(false);
  const [desiredInput, setDesiredInput] = useState('');
  const [extraSrcByRow, setExtraSrcByRow] = useState<Record<number, string>>({});
  const [extraDesiredByRow, setExtraDesiredByRow] = useState<Record<number, string>>({});
  const [customExamples, setCustomExamples] = useState<CustomExampleRow[]>([]);
  const [showMultiRowDisambig, setShowMultiRowDisambig] = useState(false);
  const [debouncedDraft, setDebouncedDraft] = useState<FlashDraftSnapshot>({
    primarySrcText: '',
    primarySrcEdited: false,
    desiredInput: '',
    extraSrcByRow: {},
    extraDesiredByRow: {},
    customExamples: [],
  });
  const [missOpen, setMissOpen] = useState(false);
  const [missTargetVal, setMissTargetVal] = useState('');
  const [missSaving, setMissSaving] = useState(false);

  const ev = useMemo(
    () =>
      evaluateInlineSampleRow(
        fm,
        sourceRow,
        serverTargetRow,
        serverColError,
        targetMeta,
        dictLookupMap,
        stripNul
      ),
    [fm, sourceRow, serverTargetRow, serverColError, targetMeta, dictLookupMap, stripNul]
  );

  // Pick diverse real sample rows (deduped & shape-varied) for multi-row disambiguation
  const diverseSelection = useMemo(() => {
    if (!flashOpen) return { rows: [], hasHomogeneousSamples: false };
    return selectDiverseSampleRows(_allSampleSourceRows, sourceRow, fm.sourceCol, 3);
  }, [flashOpen, _allSampleSourceRows, sourceRow, fm.sourceCol]);

  // 110ms debounce so rapid keystrokes never block UI rendering
  useEffect(() => {
    if (!flashOpen) return;
    const timer = window.setTimeout(() => {
      setDebouncedDraft({
        primarySrcText,
        primarySrcEdited,
        desiredInput,
        extraSrcByRow,
        extraDesiredByRow,
        customExamples,
      });
    }, 110);
    return () => window.clearTimeout(timer);
  }, [flashOpen, primarySrcText, primarySrcEdited, desiredInput, extraSrcByRow, extraDesiredByRow, customExamples]);

  const flashV2 = useMemo(() => {
    if (!flashOpen) return { candidates: [], dictSeedItems: [] };
    const extraExamples: FlashFillExampleInput[] = [];

    if (_allSampleSourceRows && _allSampleSourceRows.length > 1) {
      Object.entries(debouncedDraft.extraDesiredByRow).forEach(([idxStr, text]) => {
        if (text === '') return;
        const idx = Number(idxStr);
        const r = _allSampleSourceRows[idx];
        if (!r) return;
        const hasSrcOverride = Object.prototype.hasOwnProperty.call(debouncedDraft.extraSrcByRow, idx);
        if (hasSrcOverride) {
          extraExamples.push({
            id: `row_override_${idx}`,
            rowIdx: idx,
            label: `#${idx + 1}改`,
            isCustom: true,
            rawSourceVal: parseEditableSourceToken(debouncedDraft.extraSrcByRow[idx]),
            desiredText: text,
          });
        } else {
          const hit = fm.sourceCol ? lookupRowValue(r, fm.sourceCol) : { found: false, value: undefined };
          extraExamples.push({
            id: `row_${idx}`,
            rowIdx: idx,
            label: `#${idx + 1}`,
            isCustom: false,
            sourceRow: r,
            rawSourceVal: hit.value,
            desiredText: text,
          });
        }
      });
    }

    debouncedDraft.customExamples.forEach((cex, i) => {
      if (cex.desiredText === '') return;
      extraExamples.push({
        id: cex.id,
        rowIdx: -(i + 10),
        label: `自建${i + 1}`,
        isCustom: true,
        rawSourceVal: parseEditableSourceToken(cex.srcText),
        desiredText: cex.desiredText,
      });
    });

    const effectivePrimaryRawVal = debouncedDraft.primarySrcEdited
      ? parseEditableSourceToken(debouncedDraft.primarySrcText)
      : ev.rawSourceValue;
    const effectivePrimaryRow = debouncedDraft.primarySrcEdited ? undefined : sourceRow;

    return inferFlashFillRulesV2({
      fm,
      rawSourceVal: effectivePrimaryRawVal,
      sourceRow: effectivePrimaryRow,
      desiredText: debouncedDraft.desiredInput,
      extraExamples,
      allSampleRows: _allSampleSourceRows,
      targetMeta,
      isJoinMode,
    });
  }, [flashOpen, fm, ev.rawSourceValue, sourceRow, debouncedDraft, _allSampleSourceRows, targetMeta, isJoinMode]);

  const flashCandidates = flashV2.candidates;

  if (loading && !hasSampleRows) {
    return (
      <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
        加载中…
      </span>
    );
  }
  if (!hasSampleRows) {
    return (
      <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
        —
      </span>
    );
  }

  const canFlashFill = Boolean(
    fm.mode !== 'CONST' &&
      (ev.hasSource || fm.sourceCol?.trim()) &&
      ev.origin !== 'error'
  );

  const openFlashFill = () => {
    if (!canFlashFill) return;
    const initSrc =
      ev.rawSourceValue === null || ev.rawSourceValue === undefined
        ? 'NULL'
        : String(ev.rawSourceValue);
    const initDesired =
      ev.rawOutputValue === null || ev.rawOutputValue === undefined
        ? ''
        : String(ev.rawOutputValue);
    const initialDraft: FlashDraftSnapshot = {
      primarySrcText: initSrc,
      primarySrcEdited: false,
      desiredInput: initDesired,
      extraSrcByRow: {},
      extraDesiredByRow: {},
      customExamples: [],
    };
    setPrimarySrcText(initSrc);
    setPrimarySrcEdited(false);
    setDesiredInput(initDesired);
    setExtraSrcByRow({});
    setExtraDesiredByRow({});
    setCustomExamples([]);
    setShowMultiRowDisambig(false);
    setDebouncedDraft(initialDraft);
    setFlashOpen(true);
  };

  const addCustomExampleRow = () => {
    setShowMultiRowDisambig(true);
    setCustomExamples((prev) => {
      if (prev.length >= 4) return prev;
      return [
        ...prev,
        {
          id: `custom_${Date.now()}_${prev.length}`,
          srcText: '',
          desiredText: '',
        },
      ];
    });
  };

  const handleQuickAppendMiss = async () => {
    if (!ev.dictMissedValue || !fm.dictCode) return;
    const rawCode = fm.dictCode.trim();
    const low = rawCode.toLowerCase();
    const grp =
      dicts.find((d) => (d.dictCode || '').trim() === rawCode) ||
      dicts.find((d) => (d.dictCode || '').toLowerCase() === low || (d.dictName || '').toLowerCase() === low);
    if (!grp || !grp.id) {
      message.warning('未找到对应的字典分组');
      return;
    }
    const existingItems = grp.items || [];
    const nextItems = [
      ...existingItems.filter((it) => String(it.sourceVal) !== ev.dictMissedValue),
      {
        sourceVal: ev.dictMissedValue,
        targetVal: missTargetVal.trim(),
        sortOrder: existingItems.length + 1,
      },
    ];
    setMissSaving(true);
    try {
      const updated = await api.updateDict(grp.id, { ...grp, items: nextItems });
      onDictUpdated(updated);
      setMissOpen(false);
      setMissTargetVal('');
      message.success(`已原地补录字典码值：${ev.dictMissedValue} → ${missTargetVal.trim()}`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '补录字典码值失败');
    } finally {
      setMissSaving(false);
    }
  };

  const renderFlashPopoverContent = () => {
    const otherRows = diverseSelection.rows;
    const activeExtraCount =
      Object.values(extraDesiredByRow).filter((v) => v !== '').length +
      customExamples.filter((c) => c.desiredText !== '').length;

    const realPrimarySrc =
      ev.rawSourceValue === null || ev.rawSourceValue === undefined
        ? 'NULL'
        : String(ev.rawSourceValue);

    return (
      <div
        className="fm-flash-popover-body"
        style={{
          width: 448,
          maxHeight: 'min(540px, calc(100vh - 120px))',
          overflowY: 'auto',
          display: 'flex',
          flexDirection: 'column',
          gap: 10,
        }}
      >
        {/* Header */}
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
          <Space size={6}>
            <Wand2 size={14} color="var(--status-violet)" strokeWidth={2} />
            <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>
              魔术填充 · 多样例对比反推
            </span>
          </Space>
          <Space size={6}>
            {flashV2.elapsedMs !== undefined && flashCandidates.length > 0 && (
              <span
                className="mono"
                style={{ fontSize: 'calc(var(--fs-xs) - 1px)', color: 'var(--text-subtle)' }}
                title="纯前端离线多样本推导耗时"
              >
                {flashV2.elapsedMs}ms
              </span>
            )}
            <button
              type="button"
              className="expr-editor-clear"
              onClick={() => setFlashOpen(false)}
              aria-label="关闭魔术填充"
            >
              <X size={13} />
            </button>
          </Space>
        </div>

        {/* Editable Source -> Desired Examples Card */}
        <div
          style={{
            fontSize: 'var(--fs-xs)',
            padding: '8px 9px',
            borderRadius: 6,
            background: 'var(--bg-subtle)',
            border: '1px solid var(--border-default)',
            display: 'flex',
            flexDirection: 'column',
            gap: 6,
          }}
        >
          {/* Column headers + toggle */}
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 500 }}>
              起始值（可改写，NULL 表空）→ 期望输出值
            </span>
            <button
              type="button"
              style={{
                border: 'none',
                background: 'transparent',
                color: 'var(--accent-blue-text)',
                fontSize: 'var(--fs-xs)',
                cursor: 'pointer',
                padding: 0,
                fontWeight: 500,
              }}
              onClick={() => setShowMultiRowDisambig((v) => !v)}
            >
              {showMultiRowDisambig
                ? '收起多行对比'
                : `+ 多行对比 / 消歧${activeExtraCount > 0 ? ` (${activeExtraCount})` : otherRows.length > 0 ? ` (${otherRows.length})` : ''}`}
            </button>
          </div>

          {/* Primary editable pair */}
          <div style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
            <span
              className="mono"
              style={{
                width: 34,
                flexShrink: 0,
                fontSize: 'calc(var(--fs-xs) - 1px)',
                textAlign: 'center',
                padding: '2px 0',
                borderRadius: 4,
                background: primarySrcEdited ? 'var(--accent-blue-soft)' : 'var(--bg-surface)',
                border: `1px solid ${primarySrcEdited ? 'var(--accent-blue-border)' : 'var(--border-default)'}`,
                color: primarySrcEdited ? 'var(--accent-blue-text)' : 'var(--text-muted)',
              }}
              title={primarySrcEdited ? `已改写起始值（原抽样：${realPrimarySrc}）` : '当前主抽样行'}
            >
              {primarySrcEdited ? '改写' : '主行'}
            </span>
            <Input
              size="small"
              className="mono"
              style={{ width: 158, flexShrink: 0 }}
              value={primarySrcText}
              placeholder="起始值 (NULL 表空)"
              suffix={
                primarySrcEdited ? (
                  <Tooltip title={`还原为真实抽样值：${realPrimarySrc}`}>
                    <RotateCcw
                      size={11}
                      style={{ cursor: 'pointer', color: 'var(--text-subtle)' }}
                      onClick={() => {
                        setPrimarySrcText(realPrimarySrc);
                        setPrimarySrcEdited(false);
                      }}
                    />
                  </Tooltip>
                ) : undefined
              }
              onChange={(e) => {
                setPrimarySrcText(e.target.value);
                setPrimarySrcEdited(e.target.value !== realPrimarySrc);
              }}
            />
            <ArrowRight size={11} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
            <Input
              size="small"
              className="mono"
              autoFocus
              value={desiredInput}
              placeholder="输入期望输出（支持跨列/JSON/脱敏/补零等）"
              onChange={(e) => setDesiredInput(e.target.value)}
            />
          </div>

          {/* Multi-row comparison & custom synthetic pairs */}
          {showMultiRowDisambig && (
            <div
              style={{
                display: 'flex',
                flexDirection: 'column',
                gap: 5,
                paddingTop: 6,
                borderTop: '1px dashed var(--border-default)',
              }}
            >
              {diverseSelection.hasHomogeneousSamples && (
                <div
                  style={{
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--status-amber-text)',
                    background: 'var(--status-amber-soft)',
                    border: '1px solid var(--status-amber-border)',
                    borderRadius: 5,
                    padding: '3px 7px',
                  }}
                >
                  当前抽样行该列值较单一，建议直接改写起始值或点下方添加不同长度/形态的对比样例
                </div>
              )}

              {/* Diverse real sample rows (both source and desired editable!) */}
              {otherRows.map(({ idx, srcText }) => {
                const isEdited = Object.prototype.hasOwnProperty.call(extraSrcByRow, idx);
                const curSrcVal = isEdited ? extraSrcByRow[idx] : srcText;
                return (
                  <div key={idx} style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
                    <span
                      className="mono"
                      style={{
                        width: 34,
                        flexShrink: 0,
                        fontSize: 'calc(var(--fs-xs) - 1px)',
                        textAlign: 'center',
                        padding: '2px 0',
                        borderRadius: 4,
                        background: isEdited ? 'var(--accent-blue-soft)' : 'var(--bg-surface)',
                        border: `1px solid ${isEdited ? 'var(--accent-blue-border)' : 'var(--border-default)'}`,
                        color: isEdited ? 'var(--accent-blue-text)' : 'var(--text-muted)',
                      }}
                      title={isEdited ? `已改写（原 #${idx + 1}：${srcText}）` : `真实抽样行 #${idx + 1}`}
                    >
                      {isEdited ? '改写' : `#${idx + 1}`}
                    </span>
                    <Input
                      size="small"
                      className="mono"
                      style={{ width: 158, flexShrink: 0 }}
                      value={curSrcVal}
                      placeholder="起始值..."
                      suffix={
                        isEdited ? (
                          <Tooltip title={`还原为 #${idx + 1} 真实值：${srcText}`}>
                            <RotateCcw
                              size={11}
                              style={{ cursor: 'pointer', color: 'var(--text-subtle)' }}
                              onClick={() =>
                                setExtraSrcByRow((prev) => {
                                  const next = { ...prev };
                                  delete next[idx];
                                  return next;
                                })
                              }
                            />
                          </Tooltip>
                        ) : undefined
                      }
                      onChange={(e) => {
                        const val = e.target.value;
                        setExtraSrcByRow((prev) => {
                          if (val === srcText) {
                            const next = { ...prev };
                            delete next[idx];
                            return next;
                          }
                          return { ...prev, [idx]: val };
                        });
                      }}
                    />
                    <ArrowRight size={11} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                    <Input
                      size="small"
                      className="mono"
                      placeholder="选填期望值..."
                      value={extraDesiredByRow[idx] || ''}
                      onChange={(e) =>
                        setExtraDesiredByRow((prev) => ({
                          ...prev,
                          [idx]: e.target.value,
                        }))
                      }
                    />
                  </div>
                );
              })}

              {/* Custom synthetic (source -> desired) comparison rows */}
              {customExamples.map((cex, i) => (
                <div key={cex.id} style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
                  <span
                    className="mono"
                    style={{
                      width: 34,
                      flexShrink: 0,
                      fontSize: 'calc(var(--fs-xs) - 1px)',
                      textAlign: 'center',
                      padding: '2px 0',
                      borderRadius: 4,
                      background: 'var(--status-violet-soft)',
                      border: '1px solid var(--status-violet-border)',
                      color: 'var(--status-violet-text)',
                    }}
                    title="自定义对比样例（用于边界值消歧）"
                  >
                    自{i + 1}
                  </span>
                  <Input
                    size="small"
                    className="mono"
                    style={{ width: 158, flexShrink: 0 }}
                    placeholder="自填起始值 (如 DEPT-22)"
                    value={cex.srcText}
                    onChange={(e) =>
                      setCustomExamples((prev) =>
                        prev.map((item) =>
                          item.id === cex.id ? { ...item, srcText: e.target.value } : item
                        )
                      )
                    }
                  />
                  <ArrowRight size={11} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                  <Input
                    size="small"
                    className="mono"
                    placeholder="对应期望值 (如 22)"
                    value={cex.desiredText}
                    onChange={(e) =>
                      setCustomExamples((prev) =>
                        prev.map((item) =>
                          item.id === cex.id ? { ...item, desiredText: e.target.value } : item
                        )
                      )
                    }
                  />
                  <Popconfirm
                    title="确认删除该条自定义对比样例？"
                    okText="确认删除"
                    cancelText="取消"
                    okButtonProps={{ danger: true }}
                    placement="topRight"
                    onConfirm={() =>
                      setCustomExamples((prev) => prev.filter((item) => item.id !== cex.id))
                    }
                  >
                    <button
                      type="button"
                      className="expr-editor-clear"
                      aria-label="删除自定义对比行"
                    >
                      <X size={11} />
                    </button>
                  </Popconfirm>
                </div>
              ))}

              {/* Footer toolbar inside multi-row panel */}
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginTop: 2 }}>
                <Button
                  size="small"
                  type="dashed"
                  disabled={customExamples.length >= 4}
                  icon={<Plus size={11} strokeWidth={2} />}
                  style={{ fontSize: 'var(--fs-xs)', height: 24, padding: '0 8px' }}
                  onClick={addCustomExampleRow}
                >
                  添加自定义对比样例{customExamples.length > 0 ? ` (${customExamples.length}/4)` : ''}
                </Button>
                <span style={{ fontSize: 'calc(var(--fs-xs) - 1px)', color: 'var(--text-subtle)' }}>
                  不同长度/边界值可精准锁定规律
                </span>
              </div>
            </div>
          )}
        </div>

        {/* Active Disambiguation Hint when top candidates tie */}
        {flashV2.disambiguationHint && (
          <div
            style={{
              display: 'flex',
              alignItems: 'flex-start',
              justifyContent: 'space-between',
              gap: 8,
              padding: '6px 8px',
              borderRadius: 6,
              background: 'var(--accent-blue-soft)',
              border: '1px solid var(--accent-blue-border)',
              color: 'var(--accent-blue-text)',
              fontSize: 'var(--fs-xs)',
              lineHeight: 1.45,
            }}
          >
            <div style={{ display: 'flex', alignItems: 'flex-start', gap: 5 }}>
              <Sparkles size={12} style={{ flexShrink: 0, marginTop: 2 }} />
              <span>{flashV2.disambiguationHint}</span>
            </div>
            {!showMultiRowDisambig && (
              <button
                type="button"
                style={{
                  border: 'none',
                  background: 'transparent',
                  color: 'var(--accent-blue-text)',
                  textDecoration: 'underline',
                  fontSize: 'var(--fs-xs)',
                  cursor: 'pointer',
                  flexShrink: 0,
                  padding: 0,
                }}
                onClick={() => {
                  setShowMultiRowDisambig(true);
                  if (otherRows.length === 0 && customExamples.length === 0) {
                    addCustomExampleRow();
                  }
                }}
              >
                去消歧
              </button>
            )}
          </div>
        )}

        {/* Reverse Enum Dict Mining CTA */}
        {flashV2.dictSeedItems.length >= 2 && _onCreateDictFromFlashFill && (
          <Button
            size="small"
            style={{
              background: 'var(--accent-blue-soft)',
              borderColor: 'var(--accent-blue-border)',
              color: 'var(--accent-blue-text)',
            }}
            icon={<BookPlus size={12} strokeWidth={2} />}
            onClick={() => {
              _onCreateDictFromFlashFill(
                flashV2.dictSeedItems.map((it) => ({ sourceVal: it.sourceVal, targetVal: it.targetVal }))
              );
              setFlashOpen(false);
            }}
          >
            识别到 {flashV2.dictSeedItems.length} 组枚举映射 · 一键生成项目字典
          </Button>
        )}

        {/* Candidate List */}
        <div style={{ display: 'flex', flexDirection: 'column', gap: 6, maxHeight: 280, overflowY: 'auto' }}>
          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
            实时反推候选规则（点击一键套用，支持 Ctrl+Z 撤销）：
          </div>
          {flashCandidates.length === 0 ? (
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)', padding: '6px 0' }}>
              改写上方期望结果（或补充一组对比样例）即可自动推断清洗规则、分隔提取、补零脱敏、JSON 提取或自定义公式…
            </div>
          ) : (
            flashCandidates.map((cand) => {
              const badgeTone = cand.badge.includes('常量')
                ? 'amber'
                : cand.badge.includes('枚举')
                  ? 'green'
                  : cand.badge.includes('公式')
                    ? 'violet'
                    : 'blue';
              return (
                <button
                  key={cand.id}
                  type="button"
                  className="route-cond-example-item"
                  onClick={() => {
                    onApplyPatch(cand.patch, cand.label);
                    setFlashOpen(false);
                  }}
                >
                  <div className="route-cond-example-top">
                    <span className="route-cond-example-title">{cand.label}</span>
                    <Space size={4}>
                      {cand.totalExamples && cand.totalExamples > 1 && (
                        <StatusPill
                          tone={cand.matchedExamples === cand.totalExamples ? 'green' : 'amber'}
                          mono
                          style={{ fontSize: 'calc(var(--fs-xs) - 2px)' }}
                        >
                          {cand.matchedExamples}/{cand.totalExamples} 命中
                        </StatusPill>
                      )}
                      <StatusPill tone={badgeTone}>{cand.badge}</StatusPill>
                    </Space>
                  </div>
                  <div className="route-cond-example-code mono">{cand.previewFormula}</div>
                  <div className="route-cond-example-desc">{cand.description}</div>
                  {cand.rowPreviews && cand.rowPreviews.length > 0 && (
                    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4, marginTop: 4 }}>
                      {cand.rowPreviews.slice(0, 4).map((rp, rpIdx) => (
                        <span
                          key={`${rp.label || rp.rowIdx}_${rpIdx}`}
                          className="mono"
                          title={`${rp.srcText} → ${rp.outText}`}
                          style={{
                            fontSize: 'calc(var(--fs-xs) - 1px)',
                            padding: '1px 5px',
                            borderRadius: 4,
                            background:
                              rp.matchesExample === true
                                ? 'var(--status-green-soft)'
                                : rp.matchesExample === false
                                  ? 'var(--status-red-soft)'
                                  : 'var(--bg-subtle)',
                            color:
                              rp.matchesExample === false
                                ? 'var(--status-red-text)'
                                : 'var(--text-secondary)',
                          }}
                        >
                          {rp.label || `#${rp.rowIdx + 1}`}:{' '}
                          {rp.outText.length > 16 ? `${rp.outText.slice(0, 16)}…` : rp.outText}
                        </span>
                      ))}
                    </div>
                  )}
                </button>
              );
            })
          )}
        </div>
      </div>
    );
  };

  if (skippedByRoute) {
    return (
      <Tooltip title="当前抽样记录未满足当前新表的条件写入表达式（routeCondition），正式迁移时将跳过写入此表">
        <div key={`skip_${sampleVersion}`} className="fm-sample-cell fm-sample-pulse">
          <StatusPill tone="amber" style={{ padding: '0 6px', fontSize: 'var(--fs-xs)' }}>
            条件跳过
          </StatusPill>
        </div>
      </Tooltip>
    );
  }

  if (ev.origin === 'error' && ev.errorMessage) {
    return (
      <Tooltip title={`转换异常：${ev.errorMessage}`}>
        <span key={`err_${sampleVersion}`} className="fm-sample-cell fm-sample-pulse">
          <span className="fm-sample-chip is-error">
            异常：{ev.errorMessage.slice(0, 14)}
          </span>
        </span>
      </Tooltip>
    );
  }

  const explodedValues =
    explodedRows && explodedRows.length > 1 && fm.targetCol?.trim()
      ? explodedRows.map((r) => {
          const hit = lookupRowValue(r, fm.targetCol);
          return hit.found ? (hit.value === null || hit.value === undefined ? 'NULL' : String(hit.value)) : '—';
        })
      : null;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
      <div key={`val_${sampleVersion}`} className="fm-sample-cell-wrap fm-sample-pulse">
        {ev.transformed && ev.hasSource && ev.source && ev.output ? (
          <Tooltip
            title={
              <div className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                <div>源值：{ev.source.fullText}</div>
                <div>新值：{ev.output.fullText}</div>
                {ev.dictMissHint && (
                  <div style={{ marginTop: 2, color: 'var(--status-amber-border)' }}>{ev.dictMissHint}</div>
                )}
                {ev.dictCaseWarning && (
                  <div style={{ marginTop: 2, color: 'var(--status-amber-border)' }}>{ev.dictCaseWarning}</div>
                )}
                {ev.byteTruncated && (
                  <div style={{ marginTop: 2, color: 'var(--status-amber-border)' }}>已按 UTF-8 字节语义安全截断（BYTE 列）</div>
                )}
                {canFlashFill && (
                  <div style={{ marginTop: 4, color: 'var(--accent-blue-border)' }}>双击或点右侧魔棒可按多组起止值反推规则</div>
                )}
              </div>
            }
          >
            <div
              className="fm-sample-cell"
              onDoubleClick={openFlashFill}
              style={{ cursor: canFlashFill ? 'pointer' : 'default' }}
            >
              <span
                className={`fm-sample-chip${ev.source.isNull ? ' is-null' : ''}`}
                style={{ maxWidth: 68 }}
              >
                {ev.source.text}
              </span>
              <ArrowRight size={11} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
              <span
                className={`fm-sample-chip is-transformed${ev.output.isNull ? ' is-null' : ''}`}
                style={{ maxWidth: 84 }}
              >
                {ev.output.text}
              </span>
            </div>
          </Tooltip>
        ) : ev.output ? (
          <Tooltip
            title={
              <div className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                <div>
                  {ev.origin === 'server' ? '公式实测值：' : '样例值：'}
                  {ev.output.fullText}
                </div>
                {ev.dictMissHint && (
                  <div style={{ marginTop: 2, color: 'var(--status-amber-border)' }}>{ev.dictMissHint}</div>
                )}
                {ev.dictCaseWarning && (
                  <div style={{ marginTop: 2, color: 'var(--status-amber-border)' }}>{ev.dictCaseWarning}</div>
                )}
                {explodedValues && (
                  <div style={{ marginTop: 4, color: 'var(--status-violet-border)' }}>
                    本条源记录拆出 {explodedValues.length} 行：{explodedValues.join(' | ')}
                  </div>
                )}
                {canFlashFill && (
                  <div style={{ marginTop: 4, color: 'var(--accent-blue-border)' }}>双击或点右侧魔棒可按多组起止值反推规则</div>
                )}
              </div>
            }
          >
            <div
              className="fm-sample-cell"
              onDoubleClick={openFlashFill}
              style={{ cursor: canFlashFill ? 'pointer' : 'default' }}
            >
              <span
                className={`fm-sample-chip${ev.output.isNull ? ' is-null' : ev.origin === 'server' ? ' is-server' : ''}`}
                style={explodedValues ? { maxWidth: 112 } : undefined}
              >
                {ev.output.text}
              </span>
              {explodedValues && (
                <span className="fm-explode-badge mono">+{explodedValues.length - 1}拆行</span>
              )}
            </div>
          </Tooltip>
        ) : ev.pendingTarget ? (
          <Tooltip title="该行尚未指定新表目标列，试跑与正式迁移时将自动跳过，不写入目标表">
            <div className="fm-sample-cell">
              <StatusPill tone="amber" style={{ padding: '0 6px', fontSize: 'var(--fs-xs)' }}>
                暂不落库（待评估）
              </StatusPill>
            </div>
          </Tooltip>
        ) : (
          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
            {loading ? '计算中…' : '—'}
          </span>
        )}

        {canFlashFill && (
          <Popover
            open={flashOpen}
            onOpenChange={(o) => {
              if (o) openFlashFill();
              else setFlashOpen(false);
            }}
            trigger="click"
            placement="left"
            destroyOnHidden
            content={flashOpen ? renderFlashPopoverContent() : <span />}
          >
            <Tooltip
              open={flashOpen ? false : undefined}
              title="魔术填充：自定义多组「起始值 → 期望值」，自动反推清洗规则或公式"
            >
              <button
                type="button"
                className="fm-flash-btn"
                aria-label="魔术填充反推规则"
              >
                <Wand2 size={11} strokeWidth={2} />
              </button>
            </Tooltip>
          </Popover>
        )}
      </div>

      {/* Pending target column badge when local preview is shown alongside */}
      {ev.pendingTarget && ev.output && (
        <Tooltip title="该行尚未指定新表目标列，当前仅本地预览来源值，试跑与正式迁移时将自动跳过，不写入目标表">
          <StatusPill
            tone="amber"
            style={{ padding: '0 5px', fontSize: 'calc(var(--fs-xs) - 1px)', width: 'fit-content' }}
          >
            暂不落库（待评估）
          </StatusPill>
        </Tooltip>
      )}

      {/* Diagnostic warning when dictCode only matched case-insensitively */}
      {ev.dictCaseWarning && (
        <Tooltip title={ev.dictCaseWarning}>
          <span
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: 3,
              fontSize: 'calc(var(--fs-xs) - 1px)',
              color: 'var(--status-amber-text)',
              background: 'var(--status-amber-soft)',
              border: '1px solid var(--status-amber-border)',
              borderRadius: 4,
              padding: '0 5px',
              width: 'fit-content',
            }}
          >
            <AlertTriangle size={10} strokeWidth={2} />
            <span>字典大小写不匹配</span>
          </span>
        </Tooltip>
      )}

      {/* Inline quick-append when DICT missed current real sample value */}
      {ev.dictMissed && ev.dictMissedValue && (
        <Popover
          open={missOpen}
          onOpenChange={(o) => {
            setMissOpen(o);
            if (o) setMissTargetVal('');
          }}
          trigger="click"
          placement="bottomRight"
          destroyOnHidden
          content={
            missOpen ? (
              <div style={{ width: 280, display: 'flex', flexDirection: 'column', gap: 8 }}>
                <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>
                  字典未命中样例值 <span className="code-inline">{ev.dictMissedValue}</span>
                </div>
                <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
                  <Input
                    size="small"
                    className="mono"
                    autoFocus
                    placeholder="输入对应的新库目标码值..."
                    value={missTargetVal}
                    onChange={(e) => setMissTargetVal(e.target.value)}
                    onPressEnter={() => void handleQuickAppendMiss()}
                  />
                  <Button
                    size="small"
                    type="primary"
                    loading={missSaving}
                    icon={<Check size={12} strokeWidth={2.2} />}
                    onClick={() => void handleQuickAppendMiss()}
                  >
                    补码
                  </Button>
                </div>
              </div>
            ) : (
              <span />
            )
          }
        >
          <button type="button" className="fm-dict-miss-pill">
            <Plus size={10} strokeWidth={2.2} />
            <span>未命中「{ev.dictMissedValue.slice(0, 10)}」· 补码</span>
          </button>
        </Popover>
      )}
    </div>
  );
});

export default InlineSampleCell;
