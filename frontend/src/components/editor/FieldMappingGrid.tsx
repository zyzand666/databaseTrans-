import React, {
  Suspense,
  forwardRef,
  lazy,
  useCallback,
  useEffect,
  useImperativeHandle,
  useMemo,
  useRef,
  useState,
} from 'react';
import { useVirtualizer } from '@tanstack/react-virtual';
import { Button, Checkbox, Empty, Input, Popconfirm, Select, Tooltip, Typography, message } from 'antd';
import {
  AlertCircle,
  AlertTriangle,
  BookOpen,
  ChevronDown,
  ChevronRight,
  Code2,
  Copy,
  Flag,
  GripVertical,
  Maximize2,
  MessageSquarePlus,
  MessageSquareText,
  Pencil,
  Plus,
  Sparkles,
  Trash2,
  Wand2,
} from 'lucide-react';
import type {
  ColumnMeta,
  DictGroupVo,
  FieldMappingSpec,
  FieldReviewStatus,
  IdMapProviderVo,
  MappingJobDsl,
  SourceColumnProfile,
  TableSequenceEntry,
} from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import { getCollabToneStyle } from '../../api/collabApi';
import {
  filterDualOption,
  formatColumnType,
  renderDualOption,
  type DualSelectOption,
} from '../ui/MetaSelectOptions';
import type { ExpressionValidationReport } from './ExpressionEditor';
import type { ExpressionCompletionContextData } from './expressionCompletions';
import { buildDslCtxIndex, decodeFieldIntent, type SourceIntent } from './sourceIntentCodec';
import SourceIntentPill, {
  getSemanticBridgeDisplay,
  isRichVisualIntent,
} from './SourceIntentPill';

const ExpressionEditor = lazy(() => import('./ExpressionEditor'));
import FieldReviewPopover, {
  normalizeFieldReviewStatus,
} from './FieldReviewPopover';
import { formatReviewTimestamp } from '../../utils/reviewTime';
import InlineDictControl from './InlineDictControl';
import InlineSampleCell from './InlineSampleCell';
import { computeTargetTableInlineSamples } from './inlineSampleEval';
import type { MappingValidationIssue } from './mappingValidator';
import type { QuickDictSeedItem } from './QuickDictCreateModal';
import SourceProfileBadge from './SourceProfileBadge';

const { Text } = Typography;

export type GridEditCol = 'source' | 'mode' | 'target' | 'clean' | 'exceed';

const EDIT_COL_ORDER: GridEditCol[] = ['source', 'mode', 'target', 'clean', 'exceed'];

export interface FieldMappingGridRowItem {
  fm: FieldMappingSpec;
  origIdx: number;
  uid: string;
}

export interface GridSourceColMeta {
  name: string;
  comment?: string;
  nativeType?: string;
  canonicalType?: string;
  length?: number;
  precision?: number;
  scale?: number;
  nullable?: boolean;
  primaryKey?: boolean;
}

export interface FieldMappingGridHandle {
  scrollToRowByUid: (uid: string) => boolean;
  focusCell: (uid: string, col: GridEditCol) => boolean;
}

export interface FieldMappingGridProps {
  rows: FieldMappingGridRowItem[];
  totalCount: number;
  activeTargetIdx: number;
  dsl?: MappingJobDsl;
  idMapProviders?: IdMapProviderVo[];
  tableSeqEntries?: TableSequenceEntry[];
  onOpenSmartSourcePicker?: (uid: string) => void;
  sourceTableLabel?: string;
  targetTableLabel?: string;
  selectedUidSet: Set<string>;
  onToggleRowSelect: (uid: string, checked: boolean) => void;
  onBatchToggleRowSelect?: (uids: string[], checked: boolean) => void;
  onToggleAllSelect: (checked: boolean) => void;
  canDragReorder: boolean;
  onReorderRow: (dragUid: string, targetUid: string, pos: 'top' | 'bottom') => void;
  flashingRowKey: string | null;
  newlyMatchedUids: Set<string>;
  fieldIssuesByUid: Map<string, MappingValidationIssue[]>;
  srcColMetaMap: Map<string, GridSourceColMeta>;
  targetColMetaMap: Map<string, ColumnMeta>;
  sourceProfileByCol: Map<string, SourceColumnProfile>;
  srcColumnOptions: DualSelectOption[];
  targetColumnOptions: unknown[];
  transformOptions: Array<{ value: string; label: string; shortLabel: string }>;
  transformShortLabelMap: Map<string, string>;
  fieldModeOptions: DualSelectOption[];
  exceedLenOptions: DualSelectOption[];
  dicts: DictGroupVo[];
  dictSelectOptions: Array<{ value: string; label: string }>;
  dictLookupMap: Map<string, Map<string, string>>;
  targetExprContextData: ExpressionCompletionContextData;
  exprSampleRows?: Record<string, unknown>[];
  sampleTargetRows?: Record<string, unknown>[];
  projectId?: string;
  isJoinMode: boolean;
  stripNul: boolean;
  inlineSampleEnabled: boolean;
  inlineSampleLoading: boolean;
  hasSampleRows: boolean;
  activeSampleSourceRow?: Record<string, unknown>;
  activeSampleTargetRow?: Record<string, unknown>;
  activeSampleExplodedRows?: Record<string, unknown>[];
  activeSampleSkippedByRoute: boolean;
  sampleVersion: number;
  activeSampleColErrorMap: Map<string, string>;
  allSampleSourceRows?: Record<string, unknown>[];
  onChangeMode: (uid: string, mode: FieldMappingSpec['mode']) => void;
  onChangeSourceCol: (uid: string, val: string | undefined) => void;
  onChangeExpr: (uid: string, val: string) => void;
  onChangeConstVal: (uid: string, val: string) => void;
  onChangeTargetCol: (uid: string, val: string) => void;
  onChangeTransforms: (uid: string, val: string[]) => void;
  onChangeDictCode: (uid: string, val: string | undefined) => void;
  onChangeDefaultVal: (uid: string, val: string) => void;
  onChangeExceedLen: (uid: string, val: 'ERROR' | 'TRUNCATE') => void;
  onChangeFieldReview?: (
    uid: string,
    patch: { reviewStatus?: FieldReviewStatus; remark?: string; remarkUpdatedAt?: string }
  ) => void;
  onApplyFlashFillPatch: (uid: string, patch: Partial<FieldMappingSpec>, summaryLabel: string) => void;
  onApplyProfileTransforms: (uid: string, rules: string[]) => void;
  onOpenQuickDict: (
    uid: string,
    defaultName: string,
    defaultRemark: string,
    seedItems: QuickDictSeedItem[]
  ) => void;
  onSuggestWidenDdl?: (targetCol: string, measuredLen: number, currentCap: number) => void;
  onReportExprValidation: (
    uid: string,
    origIdx: number,
    targetCol: string | undefined,
    rep: ExpressionValidationReport | null
  ) => void;
  onDictUpdated: (dict: DictGroupVo) => void;
  onDuplicateRow?: (uid: string) => void;
  onDeleteRow: (uid: string) => void;
  onAutoMatch: () => void;
  onClearFilter: () => void;
  onQuickFixIssue?: (issue: MappingValidationIssue) => void;
  resolveQuickFixMeta?: (issue: MappingValidationIssue) => { label: string; description: string } | null;
  peerFocusMap?: Record<string, { name: string; tone: string }[]>;
  onFocusTargetCol?: (targetCol?: string) => void;
  readOnlyWatch?: boolean;
}

const EMPTY_ISSUES: MappingValidationIssue[] = [];
const EMPTY_PEERS: { name: string; tone: string }[] = [];
const UNMAPPED_INTENT: SourceIntent = { kind: 'UNMAPPED' };

function mergeTargetRowValues(
  serverRow: Record<string, unknown> | undefined,
  computedMap: Record<string, unknown>
): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  const computedLower = new Set(Object.keys(computedMap).map((k) => k.toLowerCase()));
  if (serverRow) {
    for (const [k, v] of Object.entries(serverRow)) {
      if (!computedLower.has(k.toLowerCase())) {
        out[k] = v;
      }
    }
  }
  for (const [k, v] of Object.entries(computedMap)) {
    out[k] = v;
  }
  return out;
}

function renderCompactCellMessages(
  issues: MappingValidationIssue[],
  onQuickFixIssue?: (issue: MappingValidationIssue) => void,
  resolveQuickFixMeta?: (issue: MappingValidationIssue) => { label: string; description: string } | null,
  narrow = false
) {
  if (!issues || issues.length === 0) return null;
  const sorted = [...issues].sort((a, b) =>
    a.severity === b.severity ? 0 : a.severity === 'error' ? -1 : 1
  );
  const first = sorted[0];
  const rest = sorted.length - 1;
  const isErr = first.severity === 'error';
  const fix = onQuickFixIssue && resolveQuickFixMeta ? resolveQuickFixMeta(first) : null;
  const fullTooltip = sorted.map((i) => `${i.severity === 'error' ? '错误' : '提醒'}：${i.detail}`).join('\n');
  const displayDetail = narrow && first.detail.length > 12 ? (isErr ? '配置异常' : '超长风险') : first.detail;
  const compactFixLabel =
    narrow && fix && fix.label === '改为自动截断' ? '自动截断' : fix?.label;
  return (
    <div
      className={`cell-validation-msg is-${isErr ? 'error' : 'warning'}${narrow ? ' is-narrow' : ''}`}
      style={
        narrow
          ? {
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'flex-start',
              gap: 3,
              maxWidth: '100%',
            }
          : undefined
      }
    >
      <Tooltip title={<div style={{ whiteSpace: 'pre-line' }}>{fullTooltip}</div>}>
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4, minWidth: 0, maxWidth: '100%', flex: 1 }}>
          {isErr ? (
            <AlertCircle size={11} strokeWidth={2.2} style={{ flexShrink: 0 }} />
          ) : (
            <AlertTriangle size={11} strokeWidth={2.2} style={{ flexShrink: 0 }} />
          )}
          <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            {displayDetail}
            {rest > 0 ? ` (+${rest})` : ''}
          </span>
        </span>
      </Tooltip>
      {fix && onQuickFixIssue && (
        <Tooltip title={fix.description}>
          <button
            type="button"
            className="cell-quickfix-btn"
            style={{ whiteSpace: 'nowrap', maxWidth: '100%' }}
            onClick={(e) => {
              e.stopPropagation();
              onQuickFixIssue(first);
            }}
          >
            <Wand2 size={10} strokeWidth={2} />
            <span>{compactFixLabel}</span>
          </button>
        </Tooltip>
      )}
    </div>
  );
}

interface FieldMappingRowProps {
  fm: FieldMappingSpec;
  origIdx: number;
  uid: string;
  decodedIntent: SourceIntent;
  tableSeqEntries?: TableSequenceEntry[];
  onOpenSmartSourcePicker?: (uid: string) => void;
  isSelected: boolean;
  isFlashing: boolean;
  isNewlyMatched: boolean;
  isDragging: boolean;
  dragOverPos: 'top' | 'bottom' | null;
  activeCol: GridEditCol | null;
  focusedCol: GridEditCol | null;
  activeOpenModal: boolean;
  canDragReorder: boolean;
  rowIssues: MappingValidationIssue[];
  srcMeta?: GridSourceColMeta;
  tgtMeta?: ColumnMeta;
  srcProfile?: SourceColumnProfile;
  srcColumnOptions: DualSelectOption[];
  targetColumnOptions: unknown[];
  transformOptions: Array<{ value: string; label: string; shortLabel: string }>;
  transformShortLabelMap: Map<string, string>;
  fieldModeOptions: DualSelectOption[];
  exceedLenOptions: DualSelectOption[];
  dicts: DictGroupVo[];
  dictSelectOptions: Array<{ value: string; label: string }>;
  dictLookupMap: Map<string, Map<string, string>>;
  targetExprContextData: ExpressionCompletionContextData;
  exprSampleRows?: Record<string, unknown>[];
  sampleTargetRows?: Record<string, unknown>[];
  projectId?: string;
  isJoinMode: boolean;
  stripNul: boolean;
  inlineSampleEnabled: boolean;
  inlineSampleLoading: boolean;
  hasSampleRows: boolean;
  activeSampleSourceRow?: Record<string, unknown>;
  activeSampleTargetRow?: Record<string, unknown>;
  activeSampleExplodedRows?: Record<string, unknown>[];
  activeSampleSkippedByRoute: boolean;
  sampleVersion: number;
  serverColError?: string;
  allSampleSourceRows?: Record<string, unknown>[];
  gridTemplateColumns: string;
  onActivateCell: (uid: string, col: GridEditCol, openModal?: boolean) => void;
  onDeactivateCell: () => void;
  onToggleRowSelect: (uid: string, checked: boolean, shiftKey: boolean) => void;
  onDragHandleDown: (uid: string) => void;
  onDragHandleUp: () => void;
  onRowDragStart: (uid: string, e: React.DragEvent<HTMLDivElement>) => void;
  onRowDragOver: (uid: string, e: React.DragEvent<HTMLDivElement>) => void;
  onRowDragLeave: (uid: string) => void;
  onRowDrop: (uid: string, e: React.DragEvent<HTMLDivElement>) => void;
  onRowDragEnd: () => void;
  onChangeMode: (uid: string, mode: FieldMappingSpec['mode']) => void;
  onChangeSourceCol: (uid: string, val: string | undefined) => void;
  onChangeExpr: (uid: string, val: string) => void;
  onChangeConstVal: (uid: string, val: string) => void;
  onChangeTargetCol: (uid: string, val: string) => void;
  onChangeTransforms: (uid: string, val: string[]) => void;
  onChangeDictCode: (uid: string, val: string | undefined) => void;
  onChangeDefaultVal: (uid: string, val: string) => void;
  onChangeExceedLen: (uid: string, val: 'ERROR' | 'TRUNCATE') => void;
  onChangeFieldReview?: (
    uid: string,
    patch: { reviewStatus?: FieldReviewStatus; remark?: string; remarkUpdatedAt?: string }
  ) => void;
  onApplyFlashFillPatch: (uid: string, patch: Partial<FieldMappingSpec>, summaryLabel: string) => void;
  onApplyProfileTransforms: (uid: string, rules: string[]) => void;
  onOpenQuickDict: (
    uid: string,
    defaultName: string,
    defaultRemark: string,
    seedItems: QuickDictSeedItem[]
  ) => void;
  onSuggestWidenDdl?: (targetCol: string, measuredLen: number, currentCap: number) => void;
  onReportExprValidation: (
    uid: string,
    origIdx: number,
    targetCol: string | undefined,
    rep: ExpressionValidationReport | null
  ) => void;
  onDictUpdated: (dict: DictGroupVo) => void;
  onDuplicateRow?: (uid: string) => void;
  onDeleteRow: (uid: string) => void;
  onQuickFixIssue?: (issue: MappingValidationIssue) => void;
  resolveQuickFixMeta?: (issue: MappingValidationIssue) => { label: string; description: string } | null;
  rowPeers?: { name: string; tone: string }[];
  readOnlyWatch?: boolean;
}

const FieldMappingRow = React.memo(function FieldMappingRow({
  fm,
  origIdx,
  uid,
  decodedIntent,
  tableSeqEntries,
  onOpenSmartSourcePicker,
  isSelected,
  isFlashing,
  isNewlyMatched,
  isDragging,
  dragOverPos,
  activeCol,
  focusedCol,
  activeOpenModal,
  canDragReorder,
  rowIssues,
  srcMeta,
  tgtMeta,
  srcProfile,
  srcColumnOptions,
  targetColumnOptions,
  transformOptions,
  transformShortLabelMap,
  fieldModeOptions,
  exceedLenOptions,
  dicts,
  dictSelectOptions,
  dictLookupMap,
  targetExprContextData,
  exprSampleRows,
  sampleTargetRows,
  projectId,
  isJoinMode,
  stripNul,
  inlineSampleEnabled,
  inlineSampleLoading,
  hasSampleRows,
  activeSampleSourceRow,
  activeSampleTargetRow,
  activeSampleExplodedRows,
  activeSampleSkippedByRoute,
  sampleVersion,
  serverColError,
  allSampleSourceRows,
  gridTemplateColumns,
  onActivateCell,
  onDeactivateCell,
  onToggleRowSelect,
  onDragHandleDown,
  onDragHandleUp,
  onRowDragStart,
  onRowDragOver,
  onRowDragLeave,
  onRowDrop,
  onRowDragEnd,
  onChangeMode,
  onChangeSourceCol,
  onChangeExpr,
  onChangeConstVal,
  onChangeTargetCol,
  onChangeTransforms,
  onChangeDictCode,
  onChangeDefaultVal,
  onChangeExceedLen,
  onChangeFieldReview,
  onApplyFlashFillPatch,
  onApplyProfileTransforms,
  onOpenQuickDict,
  onSuggestWidenDdl,
  onReportExprValidation,
  onDictUpdated,
  onDuplicateRow,
  onDeleteRow,
  onQuickFixIssue,
  resolveQuickFixMeta,
  rowPeers = EMPTY_PEERS,
  readOnlyWatch = false,
}: FieldMappingRowProps) {
  const normalizedMode = fm.mode === 'TRANSFORM' ? 'DIRECT' : fm.mode || 'DIRECT';
  const cleanCellRef = useRef<HTMLDivElement | null>(null);
  const shiftPressedRef = useRef(false);
  const onDeactivateCellRef = useRef(onDeactivateCell);
  onDeactivateCellRef.current = onDeactivateCell;

  // Outside-click handler for composite clean cell (transforms Select + inline defaultVal Input)
  const isCompositeCleanActive =
    activeCol === 'clean' && normalizedMode !== 'DICT' && normalizedMode !== 'CONST';
  useEffect(() => {
    if (!isCompositeCleanActive) return;
    const handleDocMouseDown = (e: MouseEvent) => {
      const target = e.target as HTMLElement | null;
      if (!target) return;
      if (cleanCellRef.current?.contains(target)) return;
      if (target.closest('.ant-select-dropdown, .ant-popover, .ant-modal-root')) return;
      onDeactivateCellRef.current();
    };
    document.addEventListener('mousedown', handleDocMouseDown, true);
    return () => document.removeEventListener('mousedown', handleDocMouseDown, true);
  }, [isCompositeCleanActive]);

  const exprTargetColMeta = useMemo(
    () =>
      tgtMeta
        ? {
            name: tgtMeta.name,
            dataType: tgtMeta.nativeType || tgtMeta.canonicalType,
            length: tgtMeta.length,
            maxByteLen:
              tgtMeta.length && tgtMeta.length > 0 && tgtMeta.charUsed === 'B'
                ? tgtMeta.length
                : undefined,
          }
        : null,
    [tgtMeta]
  );

  const focusedRingStyle = (col: GridEditCol): React.CSSProperties | undefined =>
    focusedCol === col ? { boxShadow: '0 0 0 3px rgba(79, 70, 229, 0.16)', borderColor: 'var(--brand-primary)' } : undefined;

  const { sourceIssues, targetIssues, cleanIssues, exceedIssues, hasErr, hasWarn } = useMemo(() => {
    const s: MappingValidationIssue[] = [];
    const t: MappingValidationIssue[] = [];
    const c: MappingValidationIssue[] = [];
    const e: MappingValidationIssue[] = [];
    let err = false;
    let warn = false;
    for (const iss of rowIssues) {
      if (iss.severity === 'error') err = true;
      else warn = true;
      if (iss.location.area === 'field_mapping') {
        if (iss.location.colField === 'source') s.push(iss);
        else if (iss.location.colField === 'targetCol') t.push(iss);
        else if (iss.location.colField === 'clean') c.push(iss);
        else if (iss.location.colField === 'exceed') e.push(iss);
      }
    }
    return { sourceIssues: s, targetIssues: t, cleanIssues: c, exceedIssues: e, hasErr: err, hasWarn: warn };
  }, [rowIssues]);

  const statusOf = (arr: MappingValidationIssue[]): 'error' | 'warning' | undefined =>
    arr.some((i) => i.severity === 'error')
      ? 'error'
      : arr.some((i) => i.severity === 'warning')
        ? 'warning'
        : undefined;

  const sourceStatus = statusOf(sourceIssues);
  const targetStatus = statusOf(targetIssues);
  const cleanStatus = statusOf(cleanIssues);
  const exceedStatus = statusOf(exceedIssues);

  const srcFormattedType = formatColumnType(srcMeta);
  const tgtFormattedType = formatColumnType(tgtMeta);
  const showRichVisualIntent = Boolean(onOpenSmartSourcePicker && isRichVisualIntent(decodedIntent));
  const modeDisplay = getSemanticBridgeDisplay(decodedIntent, normalizedMode);

  // Stable row-scoped callbacks for memoized children (InlineSampleCell, SourceProfileBadge, InlineDictControl, ExpressionEditor)
  const handleFlashFillApply = useCallback(
    (patch: Partial<FieldMappingSpec>, summaryLabel: string) => {
      onApplyFlashFillPatch(uid, patch, summaryLabel);
    },
    [onApplyFlashFillPatch, uid]
  );

  const handleProfileTransforms = useCallback(
    (rules: string[]) => {
      onApplyProfileTransforms(uid, rules);
    },
    [onApplyProfileTransforms, uid]
  );

  const handleProfileCreateDict = useCallback(
    (seedItems: QuickDictSeedItem[]) => {
      const baseLabel = tgtMeta?.comment || srcMeta?.comment || fm.targetCol || fm.sourceCol || '新字典';
      onOpenQuickDict(
        uid,
        `${baseLabel.slice(0, 16)}码表`,
        `基于源列 ${fm.sourceCol || ''} 采样画像自动发现的 ${seedItems.length} 个枚举值`,
        seedItems
      );
    },
    [onOpenQuickDict, uid, tgtMeta?.comment, srcMeta?.comment, fm.targetCol, fm.sourceCol]
  );

  const handleProfileSuggestWiden = useCallback(
    (measuredLen: number, currentCap: number) => {
      if (fm.targetCol && onSuggestWidenDdl) {
        onSuggestWidenDdl(fm.targetCol, measuredLen, currentCap);
      }
    },
    [onSuggestWidenDdl, fm.targetCol]
  );

  const handleInlineCreateDict = useCallback(
    (seedItems?: QuickDictSeedItem[]) => {
      const baseLabel = tgtMeta?.comment || fm.targetCol || '字段';
      onOpenQuickDict(
        uid,
        `${baseLabel.slice(0, 16)}码表`,
        seedItems && seedItems.length > 0 ? `基于魔术填充多样本反推生成的 ${seedItems.length} 项码表` : '',
        seedItems || []
      );
    },
    [onOpenQuickDict, uid, tgtMeta?.comment, fm.targetCol]
  );

  const handleExprValidation = useCallback(
    (rep: ExpressionValidationReport | null) => {
      onReportExprValidation(uid, origIdx, fm.targetCol, rep);
    },
    [onReportExprValidation, uid, origIdx, fm.targetCol]
  );

  const handleExprChange = useCallback(
    (val: string) => {
      onChangeExpr(uid, val);
    },
    [onChangeExpr, uid]
  );

  const handleDictCodeChange = useCallback(
    (v: string | undefined) => {
      onChangeDictCode(uid, v);
    },
    [onChangeDictCode, uid]
  );

  const handleDefaultValChange = useCallback(
    (val: string) => {
      onChangeDefaultVal(uid, val);
    },
    [onChangeDefaultVal, uid]
  );

  const handleFieldReviewChange = useCallback(
    (patch: { reviewStatus?: FieldReviewStatus; remark?: string; remarkUpdatedAt?: string }) => {
      onChangeFieldReview?.(uid, patch);
    },
    [onChangeFieldReview, uid]
  );

  const reviewStatus = normalizeFieldReviewStatus(fm.reviewStatus);
  const trimmedRemark = (fm.remark || '').trim();
  const hasRemark = trimmedRemark.length > 0;
  const showInlineReviewChip = reviewStatus === 'PENDING' || reviewStatus === 'AI_DRAFT' || hasRemark;
  const hasTargetCol = Boolean(fm.targetCol?.trim());
  const hasRowPayloadOrRemark = Boolean(
    fm.sourceCol?.trim() ||
      fm.expr?.trim() ||
      fm.dictCode?.trim() ||
      (normalizedMode === 'CONST' && fm.constVal !== undefined && fm.constVal !== '') ||
      hasRemark ||
      reviewStatus === 'PENDING'
  );
  const isPendingTargetPlaceholder = !hasTargetCol && hasRowPayloadOrRemark;

  const reviewTooltipTitle = (
    <div style={{ maxWidth: 280 }}>
      <div style={{ fontWeight: 600 }}>
        {reviewStatus === 'PENDING'
          ? '待确认审阅'
          : hasRemark
            ? '已确认 · 字段备注'
            : '添加审阅标旗或批注'}
      </div>
      {hasRemark && (
        <div
          style={{
            marginTop: 3,
            maxHeight: 220,
            overflowY: 'auto',
            whiteSpace: 'pre-wrap',
            wordBreak: 'break-word',
            opacity: 0.92,
          }}
        >
          {trimmedRemark}
        </div>
      )}
      {fm.remarkUpdatedAt && (
        <div className="mono" style={{ marginTop: 4, fontSize: 'var(--fs-2xs)', opacity: 0.72 }}>
          更新于 {formatReviewTimestamp(fm.remarkUpdatedAt, false)}
        </div>
      )}
    </div>
  );

  const rowClasses = [
    'fm-vrow',
    hasErr ? 'fm-row-error' : hasWarn ? 'fm-row-warning' : '',
    reviewStatus === 'PENDING' ? 'fm-row-review-pending' : '',
    isFlashClass(isFlashing),
    isDragging ? 'fm-row-dragging' : '',
    dragOverPos === 'top' ? 'fm-row-drag-over-top' : '',
    dragOverPos === 'bottom' ? 'fm-row-drag-over-bottom' : '',
    isSelected ? 'is-selected' : '',
    activeCol ? 'is-editing' : '',
  ]
    .filter(Boolean)
    .join(' ');

  const dictObj = useMemo(() => {
    if (normalizedMode !== 'DICT' || !fm.dictCode) return undefined;
    const key = fm.dictCode.trim().toUpperCase();
    return dicts.find((d) => (d.dictCode || '').trim().toUpperCase() === key);
  }, [normalizedMode, fm.dictCode, dicts]);

  return (
    <div
      className={rowClasses}
      style={{ gridTemplateColumns }}
      draggable={canDragReorder}
      onDragStart={(e) => onRowDragStart(uid, e)}
      onDragOver={(e) => onRowDragOver(uid, e)}
      onDragLeave={() => onRowDragLeave(uid)}
      onDrop={(e) => onRowDrop(uid, e)}
      onDragEnd={onRowDragEnd}
    >
      {/* 1. Checkbox (supports Shift+Click range selection) */}
      <div
        className="fm-vcell fm-vcell-center"
        onMouseDown={(e) => {
          shiftPressedRef.current = e.shiftKey;
        }}
      >
        <Checkbox
          checked={isSelected}
          onChange={(e) => {
            const isShift = Boolean((e.nativeEvent as MouseEvent)?.shiftKey || shiftPressedRef.current);
            shiftPressedRef.current = false;
            onToggleRowSelect(uid, e.target.checked, isShift);
          }}
        />
      </div>

      {/* 2. Row index + drag handle */}
      <div className="fm-vcell fm-vcell-center">
        <div style={{ display: 'inline-flex', alignItems: 'center', gap: 3 }}>
          <span
            title={canDragReorder ? '按住拖拽调整字段顺序' : '清空搜索与筛选后可拖拽排序'}
            className={`fm-drag-handle${canDragReorder ? '' : ' is-disabled'}`}
            onMouseDown={() => {
              if (canDragReorder) onDragHandleDown(uid);
            }}
            onMouseUp={onDragHandleUp}
          >
            <GripVertical size={13} strokeWidth={1.8} />
          </span>
          <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 2 }}>
            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
              {origIdx + 1}
            </span>
            {hasErr ? (
              <Tooltip title="本行存在阻塞错误">
                <span className="fm-row-status-dot is-error" aria-label="本行存在错误">
                  <AlertCircle size={10} strokeWidth={2.4} />
                </span>
              </Tooltip>
            ) : hasWarn ? (
              <Tooltip title="本行存在校验警告">
                <span className="fm-row-status-dot is-warning" aria-label="本行存在警告">
                  <AlertTriangle size={10} strokeWidth={2.4} />
                </span>
              </Tooltip>
            ) : null}
            {isNewlyMatched && (
              <StatusPill tone="blue" style={{ padding: '0 4px', fontSize: 'var(--fs-2xs)' }}>
                新
              </StatusPill>
            )}
          </div>
        </div>
      </div>

      {/* 3. Source / Expr / Const (Click-to-Edit · Neutral Slate Source Zone) */}
      <div className="fm-vcell fm-vcell-src">
        {showRichVisualIntent ? (
          <div style={{ width: '100%' }}>
            <SourceIntentPill
              intent={decodedIntent}
              rawExpr={fm.expr}
              tableSeqEntries={tableSeqEntries}
              status={sourceStatus}
              focusedStyle={focusedRingStyle('source')}
              onClick={() => onOpenSmartSourcePicker?.(uid)}
            />
            {renderCompactCellMessages(sourceIssues, onQuickFixIssue, resolveQuickFixMeta)}
          </div>
        ) : normalizedMode === 'EXPR' ? (
          <div style={{ width: '100%' }}>
            {activeCol === 'source' ? (
              <Suspense
                fallback={
                  <div className="fm-light-box fm-light-expr">
                    <Code2 size={12} strokeWidth={1.9} className="fm-light-icon" />
                    <span className="mono fm-light-text">{fm.expr || '加载公式编辑器...'}</span>
                  </div>
                }
              >
                <ExpressionEditor
                  value={fm.expr}
                  contextData={targetExprContextData}
                  targetColMeta={exprTargetColMeta}
                  explodeItemAlias={targetExprContextData.explodeItemAlias ?? null}
                  rowTransforms={fm.transforms}
                  sampleRows={exprSampleRows}
                  sampleTargetRows={sampleTargetRows}
                  projectId={projectId}
                  allowClear
                  autoFocus
                  defaultModalOpen={activeOpenModal}
                  validateOnMount={false}
                  showInlineMessage
                  placeholder="输入函数/字段、@ 或点右侧 fx 提示，如 concat(...)、now()"
                  onBlur={onDeactivateCell}
                  onValidationChange={handleExprValidation}
                  onChange={handleExprChange}
                />
              </Suspense>
            ) : (
              <div
                className={`fm-light-box fm-light-expr${sourceStatus ? ` is-${sourceStatus}` : ''}`}
                style={focusedRingStyle('source')}
                onClick={() => {
                  if (onOpenSmartSourcePicker) {
                    onOpenSmartSourcePicker(uid);
                  } else {
                    onActivateCell(uid, 'source');
                  }
                }}
                title={
                  onOpenSmartSourcePicker
                    ? fm.expr?.trim()
                      ? `${fm.expr}（点击打开取值来源配置弹窗，或点右侧图标行内编辑/展开 IDE）`
                      : '点击打开取值来源配置弹窗（编写公式、选老列、查表或生成ID）'
                    : fm.expr || '点击编辑自定义公式'
                }
              >
                <Code2 size={12} strokeWidth={1.9} className="fm-light-icon" />
                <span className={`mono fm-light-text${fm.expr?.trim() ? '' : ' is-placeholder'}`}>
                  {fm.expr?.trim() || '点击打开配置弹窗编写公式，或点右侧快速编辑'}
                </span>
                {onOpenSmartSourcePicker && (
                  <button
                    type="button"
                    className="fm-light-action"
                    title="行内快速编辑公式"
                    aria-label="行内快速编辑公式"
                    onClick={(e) => {
                      e.stopPropagation();
                      onActivateCell(uid, 'source');
                    }}
                  >
                    <Pencil size={11} strokeWidth={2} />
                  </button>
                )}
                <button
                  type="button"
                  className="fm-light-action"
                  title="直接展开多行 IDE 编辑器与沙盒试算"
                  aria-label="直接展开多行 IDE 编辑器与沙盒试算"
                  onClick={(e) => {
                    e.stopPropagation();
                    onActivateCell(uid, 'source', true);
                  }}
                >
                  <Maximize2 size={11} strokeWidth={2} />
                </button>
              </div>
            )}
            {renderCompactCellMessages(
              activeCol === 'source'
                ? sourceIssues.filter((i) => i.code !== 'FIELD_EXPR_SYNTAX' && i.code !== 'EXPR_LIVE_VALIDATION')
                : sourceIssues,
              onQuickFixIssue,
              resolveQuickFixMeta
            )}
          </div>
        ) : normalizedMode === 'CONST' ? (
          <div style={{ width: '100%' }}>
            {activeCol === 'source' ? (
              <Input
                size="small"
                autoFocus
                className="mono"
                status={sourceStatus}
                value={fm.constVal}
                placeholder="填写固定值"
                onBlur={onDeactivateCell}
                onPressEnter={onDeactivateCell}
                onChange={(e) => onChangeConstVal(uid, e.target.value)}
              />
            ) : (
              <div
                className={`fm-light-box fm-light-const${sourceStatus ? ` is-${sourceStatus}` : ''}`}
                style={focusedRingStyle('source')}
                onClick={() => {
                  if (onOpenSmartSourcePicker) {
                    onOpenSmartSourcePicker(uid);
                  } else {
                    onActivateCell(uid, 'source');
                  }
                }}
                title={
                  onOpenSmartSourcePicker
                    ? fm.constVal !== undefined && fm.constVal !== ''
                      ? `固定值：${fm.constVal}（点击打开取值来源配置弹窗，或点右侧铅笔行内编辑）`
                      : '点击打开取值来源配置弹窗（填写固定值、选老列、查表或公式）'
                    : '点击编辑固定常量值'
                }
              >
                <span
                  className={`mono fm-light-text${
                    fm.constVal !== undefined && fm.constVal !== '' ? '' : ' is-placeholder'
                  }`}
                >
                  {fm.constVal !== undefined && fm.constVal !== ''
                    ? fm.constVal
                    : '点击打开配置弹窗填写固定值'}
                </span>
                {onOpenSmartSourcePicker && (
                  <button
                    type="button"
                    className="fm-light-action"
                    title="行内快速编辑固定值"
                    aria-label="行内快速编辑固定值"
                    onClick={(e) => {
                      e.stopPropagation();
                      onActivateCell(uid, 'source');
                    }}
                  >
                    <Pencil size={11} strokeWidth={2} />
                  </button>
                )}
              </div>
            )}
            {renderCompactCellMessages(sourceIssues, onQuickFixIssue, resolveQuickFixMeta)}
          </div>
        ) : (
          <div style={{ width: '100%' }}>
            {activeCol === 'source' ? (
              <Select
                size="small"
                showSearch
                allowClear
                autoFocus
                defaultOpen
                status={sourceStatus}
                filterOption={filterDualOption}
                optionRender={renderDualOption}
                popupMatchSelectWidth={false}
                styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                style={{ width: '100%' }}
                value={fm.sourceCol}
                placeholder="选择老表列（支持按列名/注释/类型搜索）"
                options={srcColumnOptions}
                onBlur={onDeactivateCell}
                onChange={(v) => {
                  onChangeSourceCol(uid, v);
                  onDeactivateCell();
                }}
              />
            ) : (
              <div
                className={`fm-light-box${!sourceStatus ? ' fm-light-src' : ''}${sourceStatus ? ` is-${sourceStatus}` : ''}`}
                style={focusedRingStyle('source')}
                onClick={() => {
                  if (onOpenSmartSourcePicker) {
                    onOpenSmartSourcePicker(uid);
                  } else {
                    onActivateCell(uid, 'source');
                  }
                }}
                title={
                  fm.sourceCol
                    ? `老表列：${fm.sourceCol}${srcMeta?.comment ? ` · ${srcMeta.comment}` : ''}（点击更换，或转为主表ID / 查新库 / 查老库）`
                    : '点击选老列、关联主表、查表或生成ID'
                }
              >
                {!sourceStatus && <span className="fm-role-dot is-src" />}
                <span className={`mono fm-light-text${fm.sourceCol ? '' : ' is-placeholder'}`}>
                  {fm.sourceCol || '点击选老列 / 查表 / 生成ID...'}
                </span>
                {onOpenSmartSourcePicker && (
                  <>
                    <button
                      type="button"
                      className="fm-light-quickpick-btn"
                      title="行内快速下拉换列"
                      aria-label="行内快速下拉换列"
                      onClick={(e) => {
                        e.stopPropagation();
                        onActivateCell(uid, 'source');
                      }}
                    >
                      <ChevronDown size={12} strokeWidth={2} />
                    </button>
                    <span className="fm-light-spark-hint" aria-hidden="true">
                      <Sparkles size={11} strokeWidth={1.9} />
                    </span>
                  </>
                )}
              </div>
            )}
            {srcMeta && (srcMeta.comment || srcFormattedType || srcMeta.primaryKey) && (
              <div className="col-meta-subline">
                {srcMeta.comment && <span className="col-meta-subline-comment">{srcMeta.comment}</span>}
                {srcFormattedType && <span className="mono">{srcFormattedType}</span>}
                {srcMeta.primaryKey && <span className="dual-option-badge-pk">PK</span>}
                {srcMeta.nullable === false && <Text type="danger">*</Text>}
              </div>
            )}
            {srcProfile && (
              <div style={{ marginTop: 3 }}>
                <SourceProfileBadge
                  profile={srcProfile}
                  targetMeta={tgtMeta}
                  onApplySuggestedTransforms={handleProfileTransforms}
                  onCreateDictFromEnums={handleProfileCreateDict}
                  onSuggestWidenDdl={onSuggestWidenDdl && fm.targetCol ? handleProfileSuggestWiden : undefined}
                />
              </div>
            )}
            {renderCompactCellMessages(sourceIssues, onQuickFixIssue, resolveQuickFixMeta)}
          </div>
        )}
      </div>

      {/* 4. Center Mode Bridge (Click-to-Edit) */}
      <div className="fm-vcell fm-vcell-bridge">
        {activeCol === 'mode' ? (
          <Select
            size="small"
            autoFocus
            defaultOpen
            style={{ width: '100%' }}
            value={showRichVisualIntent ? undefined : normalizedMode}
            placeholder={showRichVisualIntent ? modeDisplay.label : undefined}
            optionRender={renderDualOption}
            popupMatchSelectWidth={false}
            styles={{ popup: { root: { minWidth: 340, maxWidth: 430 } } }}
            options={fieldModeOptions}
            onBlur={onDeactivateCell}
            onSelect={(v: FieldMappingSpec['mode']) => {
              if (showRichVisualIntent || v !== normalizedMode) {
                onChangeMode(uid, v);
              }
              onDeactivateCell();
            }}
          />
        ) : (
          <div className="fm-bridge">
            <span className={`fm-bridge-line is-${modeDisplay.tone}`} />
            <button
              type="button"
              className={`fm-bridge-chip is-${modeDisplay.tone}`}
              style={focusedRingStyle('mode')}
              onClick={() => onActivateCell(uid, 'mode')}
              title="点击切换映射方式（字段映射 / 字典翻译 / 公式计算 / 固定常量）"
            >
              <span>{modeDisplay.label}</span>
            </button>
            <span className={`fm-bridge-arrow is-${modeDisplay.tone}`}>
              <ChevronRight size={13} strokeWidth={2.4} />
            </span>
          </div>
        )}
      </div>

      {/* 5. Target Column (Click-to-Edit · Emerald Target Zone) */}
      <div className="fm-vcell fm-vcell-tgt">
        <div style={{ width: '100%' }}>
          {activeCol === 'target' ? (
            <Select
              size="small"
              showSearch
              allowClear
              autoFocus
              defaultOpen
              status={targetStatus}
              filterOption={filterDualOption}
              optionRender={renderDualOption}
              popupMatchSelectWidth={false}
              styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
              style={{ width: '100%' }}
              value={fm.targetCol || undefined}
              placeholder="选择新表目标列（可清空待评估）"
              options={targetColumnOptions as never}
              onBlur={onDeactivateCell}
              onChange={(v: string | undefined) => {
                onChangeTargetCol(uid, v ?? '');
                onDeactivateCell();
              }}
            />
          ) : (
            <div
              className={`fm-light-box${
                isPendingTargetPlaceholder
                  ? ' fm-light-tgt-pending'
                  : !targetStatus
                    ? ' fm-light-tgt'
                    : ` is-${targetStatus}`
              }`}
              style={focusedRingStyle('target')}
              onClick={() => onActivateCell(uid, 'target')}
              title={
                hasTargetCol
                  ? `新表列：${fm.targetCol}${tgtMeta?.comment ? ` · ${tgtMeta.comment}` : ''}`
                  : isPendingTargetPlaceholder
                    ? '暂未指定新表目标列（试跑与迁移时将自动跳过此行；点击可补选目标列）'
                    : '点击选择新表目标列'
              }
            >
              {rowPeers.length > 0 && (
                <Tooltip
                  title={`${rowPeers.map((p) => p.name).join('、')} 正在关注此列`}
                >
                  <span className="collab-col-dots" aria-label={`${rowPeers.map((p) => p.name).join('、')} 正在关注此列`}>
                    {rowPeers.slice(0, 3).map((peer, idx) => {
                      const tone = getCollabToneStyle(peer.tone);
                      return (
                        <span
                          key={`${peer.name}_${idx}`}
                          className="collab-col-dot"
                          style={{
                            background: tone.bg,
                            boxShadow: `0 0 0 2px ${tone.ring}`,
                          }}
                        />
                      );
                    })}
                  </span>
                </Tooltip>
              )}
              {isPendingTargetPlaceholder ? (
                <span className="fm-role-dot is-pending-tgt" />
              ) : (
                !targetStatus && <span className="fm-role-dot is-tgt" />
              )}
              <span
                className={`mono fm-light-text${
                  hasTargetCol
                    ? ''
                    : isPendingTargetPlaceholder
                      ? ' is-pending-placeholder'
                      : ' is-placeholder'
                }`}
              >
                {hasTargetCol
                  ? fm.targetCol
                  : isPendingTargetPlaceholder
                    ? '暂未指定（待评估）'
                    : '选择目标列...'}
              </span>
            </div>
          )}
          {tgtMeta && (
            <div className="col-meta-subline">
              {tgtMeta.comment && <span className="col-meta-subline-comment">{tgtMeta.comment}</span>}
              {tgtFormattedType && <span className="mono">{tgtFormattedType}</span>}
              {tgtMeta.primaryKey && <span className="dual-option-badge-pk">PK</span>}
              {!tgtMeta.nullable && <Text type="danger">*</Text>}
            </div>
          )}
          {showInlineReviewChip &&
            (onChangeFieldReview ? (
              <FieldReviewPopover
                fm={fm}
                targetColLabel={fm.targetCol}
                placement="bottomLeft"
                tooltip={reviewTooltipTitle}
                onChange={handleFieldReviewChange}
              >
                <button
                  type="button"
                  className={`fm-review-inline-chip ${
                    reviewStatus === 'PENDING' ? 'is-pending' : 'is-remarked'
                  }`}
                  onClick={(e) => e.stopPropagation()}
                >
                  {reviewStatus === 'PENDING' ? (
                    <Flag size={10} strokeWidth={2.2} style={{ flexShrink: 0 }} />
                  ) : (
                    <MessageSquareText size={10} strokeWidth={2} style={{ flexShrink: 0 }} />
                  )}
                  <span className="fm-review-inline-chip-text">
                    {reviewStatus === 'PENDING'
                      ? hasRemark
                        ? `待确认 · ${trimmedRemark}`
                        : '待确认'
                      : trimmedRemark}
                  </span>
                </button>
              </FieldReviewPopover>
            ) : (
              <Tooltip title={reviewTooltipTitle}>
                <span
                  className={`fm-review-inline-chip ${
                    reviewStatus === 'PENDING' ? 'is-pending' : 'is-remarked'
                  }`}
                >
                  {reviewStatus === 'PENDING' ? (
                    <Flag size={10} strokeWidth={2.2} style={{ flexShrink: 0 }} />
                  ) : (
                    <MessageSquareText size={10} strokeWidth={2} style={{ flexShrink: 0 }} />
                  )}
                  <span className="fm-review-inline-chip-text">
                    {reviewStatus === 'PENDING'
                      ? hasRemark
                        ? `待确认 · ${trimmedRemark}`
                        : '待确认'
                      : trimmedRemark}
                  </span>
                </span>
              </Tooltip>
            ))}
          {renderCompactCellMessages(targetIssues, onQuickFixIssue, resolveQuickFixMeta)}
        </div>
      </div>

      {/* 7. Clean / Dict / DefaultVal (Click-to-Edit) */}
      <div className="fm-vcell">
        {normalizedMode === 'DICT' ? (
          <div style={{ width: '100%' }}>
            {activeCol === 'clean' ? (
              <InlineDictControl
                dictCode={fm.dictCode}
                defaultVal={fm.defaultVal}
                dicts={dicts}
                dictSelectOptions={dictSelectOptions}
                status={cleanStatus}
                autoFocus
                onDeactivate={onDeactivateCell}
                onChangeDictCode={handleDictCodeChange}
                onChangeDefaultVal={handleDefaultValChange}
                onDictUpdated={onDictUpdated}
                onOpenCreateDict={() => handleInlineCreateDict()}
              />
            ) : (
              <div
                className={`fm-light-box${cleanStatus ? ` is-${cleanStatus}` : ''}`}
                style={focusedRingStyle('clean')}
                onClick={() => onActivateCell(uid, 'clean')}
                title="点击选择或维护字典码表"
              >
                <BookOpen size={12} strokeWidth={1.9} className="fm-light-icon" />
                <span className={`mono fm-light-text${fm.dictCode ? '' : ' is-placeholder'}`}>
                  {fm.dictCode
                    ? `${dictObj ? `${dictObj.dictName} (${fm.dictCode})` : fm.dictCode}${
                        fm.defaultVal ? ` · 兜底:${fm.defaultVal}` : ''
                      }`
                    : '点击选择字典码表...'}
                </span>
              </div>
            )}
            {renderCompactCellMessages(cleanIssues, onQuickFixIssue, resolveQuickFixMeta)}
          </div>
        ) : normalizedMode === 'CONST' ? (
          <span
            className="readonly-field-box"
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              minHeight: 'var(--ctrl-h-sm)',
              width: '100%',
              padding: '2px 8px',
              fontSize: 'var(--fs-xs)',
            }}
          >
            —（无需清洗）
          </span>
        ) : (
          <div style={{ width: '100%' }}>
            {activeCol === 'clean' ? (
              <div
                ref={cleanCellRef}
                style={{ display: 'flex', flexDirection: 'column', gap: 4, width: '100%' }}
                onBlur={(e) => {
                  const nextFocus = e.relatedTarget as HTMLElement | null;
                  if (
                    nextFocus &&
                    (cleanCellRef.current?.contains(nextFocus) ||
                      nextFocus.closest('.ant-select-dropdown, .ant-popover, .ant-modal-root'))
                  ) {
                    return;
                  }
                  window.setTimeout(() => {
                    const active = document.activeElement as HTMLElement | null;
                    if (
                      active &&
                      (cleanCellRef.current?.contains(active) ||
                        active.closest('.ant-select-dropdown, .ant-popover, .ant-modal-root'))
                    ) {
                      return;
                    }
                    onDeactivateCellRef.current();
                  }, 100);
                }}
              >
                <Select
                  size="small"
                  mode="tags"
                  autoFocus
                  defaultOpen
                  status={cleanStatus}
                  optionFilterProp="label"
                  optionLabelProp="shortLabel"
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 280 } } }}
                  style={{ width: '100%' }}
                  placeholder="选填：空值兜底 / 日期格式化 / 去空格等"
                  value={fm.transforms || []}
                  options={transformOptions}
                  onChange={(v) =>
                    onChangeTransforms(
                      uid,
                      v.map((x) => x.trim()).filter((x) => x.length > 0)
                    )
                  }
                />
                <Input
                  size="small"
                  className="mono"
                  addonBefore="默认"
                  placeholder="空值兜底默认值（选填）"
                  value={fm.defaultVal ?? ''}
                  onPressEnter={onDeactivateCell}
                  onChange={(e) => onChangeDefaultVal(uid, e.target.value)}
                />
              </div>
            ) : (
              <div
                className={`fm-light-box fm-light-tags${cleanStatus ? ` is-${cleanStatus}` : ''}`}
                style={focusedRingStyle('clean')}
                onClick={() => onActivateCell(uid, 'clean')}
                title="点击添加或编辑清洗规则与空值默认值"
              >
                {(fm.transforms && fm.transforms.length > 0) ||
                (fm.defaultVal !== undefined && fm.defaultVal !== '') ? (
                  <div className="fm-light-tag-list">
                    {(fm.transforms || []).map((tr) => (
                      <span key={tr} className="fm-light-tag">
                        {transformShortLabelMap.get(tr) || tr}
                      </span>
                    ))}
                    {fm.defaultVal !== undefined && fm.defaultVal !== '' && (
                      <Tooltip title={`空值兜底默认值：${fm.defaultVal}`}>
                        <span
                          className="fm-light-tag mono"
                          style={{
                            background: 'var(--bg-subtle)',
                            borderColor: 'var(--border-strong)',
                            color: 'var(--text-primary)',
                            maxWidth: 140,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                        >
                          默认:{fm.defaultVal}
                        </span>
                      </Tooltip>
                    )}
                  </div>
                ) : (
                  <span className="fm-light-text is-placeholder" style={{ display: 'inline-flex', alignItems: 'center', gap: 3 }}>
                    <Plus size={11} strokeWidth={2} /> 清洗 / 默认值（选填）
                  </span>
                )}
              </div>
            )}
            {renderCompactCellMessages(cleanIssues, onQuickFixIssue, resolveQuickFixMeta)}
          </div>
        )}
      </div>

      {/* 8. Exceed Len (Click-to-Edit) */}
      <div className="fm-vcell">
        <div style={{ width: '100%' }}>
          {activeCol === 'exceed' ? (
            <Select
              size="small"
              autoFocus
              defaultOpen
              status={exceedStatus}
              style={{ width: '100%' }}
              value={fm.onExceedLen || 'ERROR'}
              optionRender={renderDualOption}
              popupMatchSelectWidth={false}
              styles={{ popup: { root: { minWidth: 300, maxWidth: 380 } } }}
              options={exceedLenOptions}
              onBlur={onDeactivateCell}
              onChange={(v) => {
                onChangeExceedLen(uid, v);
                onDeactivateCell();
              }}
            />
          ) : (
            <button
              type="button"
              className="fm-cell-trigger"
              style={focusedRingStyle('exceed')}
              onClick={() => onActivateCell(uid, 'exceed')}
              title="点击切换超长处理策略"
            >
              <StatusPill
                tone={(fm.onExceedLen || 'ERROR') === 'TRUNCATE' ? 'amber' : 'neutral'}
                style={{ width: '100%', justifyContent: 'center' }}
              >
                {(fm.onExceedLen || 'ERROR') === 'TRUNCATE' ? '自动截断' : '报错留存'}
              </StatusPill>
            </button>
          )}
          {renderCompactCellMessages(exceedIssues, onQuickFixIssue, resolveQuickFixMeta, true)}
        </div>
      </div>

      {/* 9. Inline Live Sample (optional, memoized) */}
      {inlineSampleEnabled && (
        <div className="fm-vcell fm-vcell-sample">
          <InlineSampleCell
            fm={fm}
            loading={inlineSampleLoading}
            hasSampleRows={hasSampleRows}
            sourceRow={activeSampleSourceRow}
            allSampleSourceRows={allSampleSourceRows}
            serverTargetRow={activeSampleTargetRow}
            explodedRows={activeSampleExplodedRows}
            skippedByRoute={activeSampleSkippedByRoute}
            sampleVersion={sampleVersion}
            serverColError={serverColError}
            targetMeta={tgtMeta}
            dictLookupMap={dictLookupMap}
            dicts={dicts}
            isJoinMode={isJoinMode}
            stripNul={stripNul}
            onApplyPatch={handleFlashFillApply}
            onCreateDictFromFlashFill={handleInlineCreateDict}
            onDictUpdated={onDictUpdated}
          />
        </div>
      )}

      {/* 10. Review Flag + Quick Clone + Delete (Sticky right so actions stay accessible on horizontal scroll) */}
      <div className="fm-vcell fm-vcell-center fm-vcell-actions-sticky">
        <div style={{ display: 'inline-flex', alignItems: 'center', gap: 2 }}>
          {onChangeFieldReview && (
            <FieldReviewPopover
              fm={fm}
              targetColLabel={fm.targetCol}
              placement="leftTop"
              tooltip={reviewTooltipTitle}
              onChange={handleFieldReviewChange}
            >
              <button
                type="button"
                className={`fm-review-action-btn ${
                  reviewStatus === 'PENDING'
                    ? 'is-pending'
                    : hasRemark
                      ? 'is-remarked'
                      : 'is-empty'
                }`}
                aria-label={`审阅标旗与批注第 ${origIdx + 1} 行字段映射`}
                onClick={(e) => e.stopPropagation()}
              >
                {reviewStatus === 'PENDING' ? (
                  <Flag size={12} strokeWidth={2.1} />
                ) : hasRemark ? (
                  <MessageSquareText size={12} strokeWidth={1.9} />
                ) : (
                  <MessageSquarePlus size={12} strokeWidth={1.8} />
                )}
              </button>
            </FieldReviewPopover>
          )}
          {onDuplicateRow && !readOnlyWatch && (
            <Tooltip title="克隆此行规则">
              <Button
                size="small"
                type="text"
                style={{ width: 24, padding: 0, color: 'var(--text-muted)' }}
                aria-label={`克隆第 ${origIdx + 1} 行字段映射`}
                icon={<Copy size={12} strokeWidth={1.8} />}
                onClick={() => onDuplicateRow(uid)}
              />
            </Tooltip>
          )}
          {!readOnlyWatch && (
            <Popconfirm
              title={`确认删除「${fm.targetCol || `第 ${origIdx + 1} 行`}」字段映射？`}
              description="删除后可通过顶部「撤销」或 Ctrl+Z 恢复。"
              okText="确认删除"
              cancelText="取消"
              okButtonProps={{ danger: true }}
              placement="topRight"
              onConfirm={() => onDeleteRow(uid)}
            >
              <Tooltip title="删除此行" placement="bottom">
                <Button
                  size="small"
                  danger
                  type="text"
                  style={{ width: 24, padding: 0 }}
                  aria-label={`删除第 ${origIdx + 1} 行字段映射`}
                  icon={<Trash2 size={13} strokeWidth={1.8} />}
                />
              </Tooltip>
            </Popconfirm>
          )}
        </div>
      </div>
    </div>
  );
});

function isFlashClass(flashing: boolean): string {
  return flashing ? 'fm-row-flash' : '';
}

function isRowColEditable(row: FieldMappingGridRowItem, col: GridEditCol): boolean {
  if (col === 'clean' && (row.fm.mode || 'DIRECT').toUpperCase() === 'CONST') {
    return false;
  }
  return true;
}

const FieldMappingGrid = React.memo(
  forwardRef<FieldMappingGridHandle, FieldMappingGridProps>(function FieldMappingGrid(
  props,
  ref
) {
  const {
    rows,
    totalCount,
    activeTargetIdx,
    dsl,
    idMapProviders,
    tableSeqEntries,
    onOpenSmartSourcePicker,
    sourceTableLabel,
    targetTableLabel,
    selectedUidSet,
    onToggleRowSelect,
    onBatchToggleRowSelect,
    onToggleAllSelect,
    canDragReorder,
    onReorderRow,
    flashingRowKey,
    newlyMatchedUids,
    fieldIssuesByUid,
    srcColMetaMap,
    targetColMetaMap,
    sourceProfileByCol,
    srcColumnOptions,
    targetColumnOptions,
    transformOptions,
    transformShortLabelMap,
    fieldModeOptions,
    exceedLenOptions,
    dicts,
    dictSelectOptions,
    dictLookupMap,
    targetExprContextData,
    exprSampleRows,
    sampleTargetRows,
    projectId,
    isJoinMode,
    stripNul,
    inlineSampleEnabled,
    inlineSampleLoading,
    hasSampleRows,
    activeSampleSourceRow,
    activeSampleTargetRow,
    activeSampleExplodedRows,
    activeSampleSkippedByRoute,
    sampleVersion,
    activeSampleColErrorMap,
    allSampleSourceRows,
    onChangeMode,
    onChangeSourceCol,
    onChangeExpr,
    onChangeConstVal,
    onChangeTargetCol,
    onChangeTransforms,
    onChangeDictCode,
    onChangeDefaultVal,
    onChangeExceedLen,
    onChangeFieldReview,
    onApplyFlashFillPatch,
    onApplyProfileTransforms,
    onOpenQuickDict,
    onSuggestWidenDdl,
    onReportExprValidation,
    onDictUpdated,
    onDuplicateRow,
    onDeleteRow,
    onAutoMatch,
    onClearFilter,
    onQuickFixIssue,
    resolveQuickFixMeta,
    peerFocusMap,
    onFocusTargetCol,
    readOnlyWatch = false,
  } = props;

  const gridRootRef = useRef<HTMLDivElement | null>(null);
  const scrollContainerRef = useRef<HTMLDivElement | null>(null);
  const dragHandleUidRef = useRef<string | null>(null);
  const draggingUidRef = useRef<string | null>(null);
  const dragOverInfoRef = useRef<{ uid: string; pos: 'top' | 'bottom' } | null>(null);
  const lastCheckedRowUidRef = useRef<string | null>(null);
  const rowsRef = useRef(rows);
  rowsRef.current = rows;
  const intentCacheRef = useRef<
    Map<
      string,
      {
        fm: FieldMappingSpec;
        origIdx: number;
        depSig: string;
        intent: SourceIntent;
        jsonSig: string;
      }
    >
  >(new Map());

  const idMappingOutputSummary = useMemo(() => {
    const out = dsl?.idMappingOutput;
    if (!out?.enabled) return '0';
    return `1|${(out.domain || '').trim()}|${(out.oldKeyExpr || '').trim()}|${(out.newKeyExpr || '').trim()}`;
  }, [
    dsl?.idMappingOutput?.enabled,
    dsl?.idMappingOutput?.domain,
    dsl?.idMappingOutput?.oldKeyExpr,
    dsl?.idMappingOutput?.newKeyExpr,
  ]);

  const contextVarsSig = useMemo(() => {
    const cvs = dsl?.contextVars;
    if (!cvs || cvs.length === 0) return '';
    return cvs.map((cv) => `${(cv.name || '').trim()}=${(cv.expr || '').trim()}`).join('\u001f');
  }, [dsl?.contextVars]);

  // Lightweight signature of all $ctx references across targets (only scanned when contextVars exist).
  // Editing a regular non-$ctx row leaves this signature unchanged so sibling rows keep exact cached refs.
  const ctxUsageSig = useMemo(() => {
    if (!contextVarsSig || !dsl?.targets?.length) return '';
    const parts: string[] = [];
    dsl.targets.forEach((t, tIdx) => {
      (t.fieldMappings || []).forEach((fm, fIdx) => {
        if (fm.mode === 'EXPR' && fm.expr && fm.expr.includes('$ctx.')) {
          parts.push(`${tIdx}:${fIdx}:${t.table || ''}:${fm.targetCol || ''}:${fm.expr}`);
        }
      });
    });
    return parts.join('\u001e');
  }, [contextVarsSig, dsl?.targets]);

  const providersSig = useMemo(() => {
    if (!idMapProviders || idMapProviders.length === 0) return '';
    return idMapProviders
      .filter((p) => p.idMappingEnabled && p.domain)
      .map(
        (p) =>
          `${p.jobId}|${p.jobCode}|${p.jobName}|${p.primaryTargetTable || ''}|${(p.domain || '').trim()}`
      )
      .join('\u001f');
  }, [idMapProviders]);

  const globalCtxSig = `${contextVarsSig}\u001d${idMappingOutputSummary}\u001d${ctxUsageSig}`;

  const dslCtxIndex = useMemo(() => buildDslCtxIndex(dsl), [dsl]);

  // Topological inline sample computation across ALL field mappings of the active target table
  // so `$tgt.<COL>` chains (A -> B -> C) update instantaneously even when grid rows are filtered.
  const fullTargetFieldMappings = dsl?.targets?.[activeTargetIdx]?.fieldMappings;
  const computedTargetTableSamples = useMemo(() => {
    if (!inlineSampleEnabled || !hasSampleRows || !activeSampleSourceRow) return null;
    const fms = fullTargetFieldMappings ?? rows.map((r) => r.fm);
    if (fms.length === 0) return null;
    return computeTargetTableInlineSamples(fms, {
      sourceRow: activeSampleSourceRow,
      serverTargetRow: activeSampleTargetRow,
      serverColErrorMap: activeSampleColErrorMap,
      targetColMetaMap,
      dictLookupMap,
      stripNul,
    });
  }, [
    inlineSampleEnabled,
    hasSampleRows,
    activeSampleSourceRow,
    fullTargetFieldMappings,
    rows,
    activeSampleTargetRow,
    activeSampleColErrorMap,
    targetColMetaMap,
    dictLookupMap,
    stripNul,
  ]);

  const effectiveSampleTargetRow = useMemo(() => {
    if (!computedTargetTableSamples) return activeSampleTargetRow;
    return mergeTargetRowValues(activeSampleTargetRow, computedTargetTableSamples.targetValueMap);
  }, [activeSampleTargetRow, computedTargetTableSamples]);

  const rowExprSampleTargetRows = useMemo(() => {
    if (sampleTargetRows && sampleTargetRows.length > 0) return sampleTargetRows;
    return effectiveSampleTargetRow ? [effectiveSampleTargetRow] : undefined;
  }, [sampleTargetRows, effectiveSampleTargetRow]);

  const decodedIntentByUid = useMemo(() => {
    const cache = intentCacheRef.current;
    const nextMap = new Map<string, SourceIntent>();
    for (let i = 0; i < rows.length; i++) {
      const { fm, origIdx, uid } = rows[i];
      const expr = fm.mode === 'EXPR' ? fm.expr || '' : '';
      const needsGlobalCtx = expr.includes('$ctx.');
      const needsProviders = expr.includes('idLookup');
      const depSig =
        needsGlobalCtx || needsProviders
          ? `${needsGlobalCtx ? `${activeTargetIdx}|${globalCtxSig}` : ''}|${needsProviders ? providersSig : ''}`
          : '';
      const cached = cache.get(uid);
      if (cached && cached.fm === fm && cached.origIdx === origIdx && cached.depSig === depSig) {
        nextMap.set(uid, cached.intent);
        continue;
      }
      const decoded = decodeFieldIntent(dsl, activeTargetIdx, origIdx, fm, idMapProviders, dslCtxIndex);
      const jsonSig = JSON.stringify(decoded);
      if (cached && cached.jsonSig === jsonSig) {
        cached.fm = fm;
        cached.origIdx = origIdx;
        cached.depSig = depSig;
        nextMap.set(uid, cached.intent);
      } else {
        cache.set(uid, { fm, origIdx, depSig, intent: decoded, jsonSig });
        nextMap.set(uid, decoded);
      }
    }
    if (cache.size > rows.length * 2 + 64) {
      const liveUids = new Set(rows.map((r) => r.uid));
      for (const k of cache.keys()) {
        if (!liveUids.has(k)) cache.delete(k);
      }
    }
    return nextMap;
  }, [rows, dsl, activeTargetIdx, globalCtxSig, providersSig, idMapProviders, dslCtxIndex]);

  const [draggingUid, setDraggingUid] = useState<string | null>(null);
  const [dragOverInfo, setDragOverInfo] = useState<{ uid: string; pos: 'top' | 'bottom' } | null>(null);
  const [activeCell, setActiveCell] = useState<{ uid: string; col: GridEditCol; openModal?: boolean } | null>(null);
  const [focusedCell, setFocusedCell] = useState<{ uid: string; col: GridEditCol } | null>(null);

  // Reset Shift+Click anchor when switching targets
  useEffect(() => {
    lastCheckedRowUidRef.current = null;
  }, [activeTargetIdx]);

  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => scrollContainerRef.current,
    estimateSize: () => 68,
    overscan: 6,
    getItemKey: (index) => rows[index]?.uid ?? index,
  });

  useImperativeHandle(
    ref,
    () => ({
      scrollToRowByUid: (uid: string) => {
        const idx = rows.findIndex((r) => r.uid === uid);
        if (idx >= 0) {
          virtualizer.scrollToIndex(idx, { align: 'center', behavior: 'smooth' });
          return true;
        }
        return false;
      },
      focusCell: (uid: string, col: GridEditCol) => {
        const idx = rows.findIndex((r) => r.uid === uid);
        if (idx < 0) return false;
        virtualizer.scrollToIndex(idx, { align: 'center' });
        setFocusedCell({ uid, col });
        setActiveCell({ uid, col });
        return true;
      },
    }),
    [rows, virtualizer]
  );

  const normalizedPeerFocusMap = useMemo(() => {
    if (!peerFocusMap) return null;
    const map = new Map<string, { name: string; tone: string }[]>();
    for (const [colKey, list] of Object.entries(peerFocusMap)) {
      const normalized = colKey.trim().toLowerCase();
      if (normalized && list && list.length > 0) {
        map.set(normalized, list);
      }
    }
    return map.size > 0 ? map : null;
  }, [peerFocusMap]);

  const notifyReadOnlyWatch = useCallback(() => {
    message.info({
      key: 'collab-readonly-watch-guard',
      content: '当前处于只读围观模式，点击顶部协作条「请求接管」或「仍要并行编辑」后可编辑',
    });
  }, []);

  const handleActivateCell = useCallback(
    (uid: string, col: GridEditCol, openModal?: boolean) => {
      const row = rowsRef.current.find((r) => r.uid === uid);
      if (row && onFocusTargetCol) {
        onFocusTargetCol(row.fm.targetCol?.trim() || undefined);
      }
      if (readOnlyWatch) {
        notifyReadOnlyWatch();
        return;
      }
      setFocusedCell({ uid, col });
      setActiveCell({ uid, col, openModal });
    },
    [onFocusTargetCol, readOnlyWatch, notifyReadOnlyWatch]
  );

  const handleSmartSourcePickerClick = useCallback(
    (uid: string) => {
      const row = rowsRef.current.find((r) => r.uid === uid);
      if (row && onFocusTargetCol) {
        onFocusTargetCol(row.fm.targetCol?.trim() || undefined);
      }
      if (readOnlyWatch) {
        notifyReadOnlyWatch();
        return;
      }
      onOpenSmartSourcePicker?.(uid);
    },
    [onOpenSmartSourcePicker, onFocusTargetCol, readOnlyWatch, notifyReadOnlyWatch]
  );

  useEffect(() => {
    if (readOnlyWatch) {
      setActiveCell(null);
    }
  }, [readOnlyWatch]);

  const handleDeactivateCell = useCallback(() => {
    setActiveCell(null);
  }, []);

  const handleRowCheckboxToggle = useCallback(
    (uid: string, checked: boolean, shiftKey: boolean) => {
      const curRows = rowsRef.current;
      if (shiftKey && lastCheckedRowUidRef.current && lastCheckedRowUidRef.current !== uid) {
        const fromIdx = curRows.findIndex((r) => r.uid === lastCheckedRowUidRef.current);
        const toIdx = curRows.findIndex((r) => r.uid === uid);
        if (fromIdx >= 0 && toIdx >= 0) {
          const start = Math.min(fromIdx, toIdx);
          const end = Math.max(fromIdx, toIdx);
          const rangeUids = curRows.slice(start, end + 1).map((r) => r.uid);
          if (onBatchToggleRowSelect) {
            onBatchToggleRowSelect(rangeUids, checked);
          } else {
            rangeUids.forEach((u) => onToggleRowSelect(u, checked));
          }
          lastCheckedRowUidRef.current = uid;
          return;
        }
      }
      onToggleRowSelect(uid, checked);
      lastCheckedRowUidRef.current = uid;
    },
    [onBatchToggleRowSelect, onToggleRowSelect]
  );

  const handleDragHandleDown = useCallback((uid: string) => {
    dragHandleUidRef.current = uid;
  }, []);

  const handleDragHandleUp = useCallback(() => {
    if (!draggingUidRef.current) {
      dragHandleUidRef.current = null;
    }
  }, []);

  const handleRowDragStart = useCallback(
    (uid: string, e: React.DragEvent<HTMLDivElement>) => {
      if (!canDragReorder || dragHandleUidRef.current !== uid) {
        e.preventDefault();
        return;
      }
      draggingUidRef.current = uid;
      setDraggingUid(uid);
      e.dataTransfer.effectAllowed = 'move';
      e.dataTransfer.setData('text/plain', uid);
    },
    [canDragReorder]
  );

  const handleRowDragOver = useCallback(
    (uid: string, e: React.DragEvent<HTMLDivElement>) => {
      if (!canDragReorder || !draggingUidRef.current || draggingUidRef.current === uid) return;
      e.preventDefault();
      const rect = e.currentTarget.getBoundingClientRect();
      const pos: 'top' | 'bottom' = e.clientY - rect.top < rect.height / 2 ? 'top' : 'bottom';
      const cur = dragOverInfoRef.current;
      if (cur && cur.uid === uid && cur.pos === pos) return;
      const next = { uid, pos };
      dragOverInfoRef.current = next;
      setDragOverInfo(next);
    },
    [canDragReorder]
  );

  const handleRowDragLeave = useCallback((uid: string) => {
    if (dragOverInfoRef.current?.uid === uid) {
      dragOverInfoRef.current = null;
      setDragOverInfo(null);
    }
  }, []);

  const handleRowDrop = useCallback(
    (uid: string, e: React.DragEvent<HTMLDivElement>) => {
      e.preventDefault();
      const dragUid = draggingUidRef.current;
      if (!canDragReorder || !dragUid || dragUid === uid) return;
      const info = dragOverInfoRef.current;
      const pos = info?.uid === uid ? info.pos : 'bottom';
      onReorderRow(dragUid, uid, pos);
      draggingUidRef.current = null;
      dragHandleUidRef.current = null;
      dragOverInfoRef.current = null;
      setDraggingUid(null);
      setDragOverInfo(null);
    },
    [canDragReorder, onReorderRow]
  );

  const handleRowDragEnd = useCallback(() => {
    draggingUidRef.current = null;
    dragHandleUidRef.current = null;
    dragOverInfoRef.current = null;
    setDraggingUid(null);
    setDragOverInfo(null);
  }, []);

  // Keyboard navigation across active/focused cells:
  // - Escape closes edit mode & retains cell focus for Arrow/Enter stepping
  // - Tab / Shift+Tab steps across columns, skipping non-editable clean cells on CONST rows
  // - ArrowUp / ArrowDown steps rows (when no dropdown/autocomplete popup is open)
  // - Enter activates the focused cell
  const handleGridKeyDown = useCallback(
    (e: React.KeyboardEvent<HTMLDivElement>) => {
      if (e.defaultPrevented || document.querySelector('.cm-tooltip-autocomplete')) return;
      const targetEl = e.target as HTMLElement | null;
      if (targetEl?.closest('.ant-modal-root, .ant-popover')) return;

      if (e.key === 'Escape' && activeCell) {
        e.stopPropagation();
        setFocusedCell({ uid: activeCell.uid, col: activeCell.col });
        setActiveCell(null);
        window.setTimeout(() => gridRootRef.current?.focus({ preventScroll: true }), 0);
        return;
      }

      const anchor = activeCell || focusedCell;
      if (!anchor || rows.length === 0) return;

      if (e.key === 'Tab') {
        const curRowIdx = rows.findIndex((r) => r.uid === anchor.uid);
        const curColIdx = EDIT_COL_ORDER.indexOf(anchor.col);
        if (curRowIdx < 0 || curColIdx < 0) return;
        e.preventDefault();
        const dir = e.shiftKey ? -1 : 1;
        let nextRowIdx = curRowIdx;
        let nextColIdx = curColIdx;
        const maxSteps = rows.length * EDIT_COL_ORDER.length;
        for (let step = 0; step < maxSteps; step += 1) {
          nextColIdx += dir;
          if (nextColIdx >= EDIT_COL_ORDER.length) {
            if (nextRowIdx >= rows.length - 1) return;
            nextColIdx = 0;
            nextRowIdx += 1;
          } else if (nextColIdx < 0) {
            if (nextRowIdx <= 0) return;
            nextColIdx = EDIT_COL_ORDER.length - 1;
            nextRowIdx -= 1;
          }
          const candRow = rows[nextRowIdx];
          const candCol = EDIT_COL_ORDER[nextColIdx];
          if (candRow && isRowColEditable(candRow, candCol)) {
            virtualizer.scrollToIndex(nextRowIdx, { align: 'auto' });
            setFocusedCell({ uid: candRow.uid, col: candCol });
            setActiveCell({ uid: candRow.uid, col: candCol });
            return;
          }
        }
        return;
      }

      if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
        const hasOpenPopup = Boolean(
          document.querySelector(
            '.ant-select-dropdown:not(.ant-select-dropdown-hidden), .cm-tooltip-autocomplete'
          )
        );
        if (hasOpenPopup) return;
        if (targetEl && targetEl.tagName === 'TEXTAREA') return;

        const curRowIdx = rows.findIndex((r) => r.uid === anchor.uid);
        if (curRowIdx < 0) return;
        const nextRowIdx = Math.max(
          0,
          Math.min(rows.length - 1, curRowIdx + (e.key === 'ArrowDown' ? 1 : -1))
        );
        if (nextRowIdx === curRowIdx) return;
        const nextRow = rows[nextRowIdx];
        if (!nextRow) return;
        e.preventDefault();
        const nextCol: GridEditCol = isRowColEditable(nextRow, anchor.col) ? anchor.col : 'target';
        virtualizer.scrollToIndex(nextRowIdx, { align: 'auto' });
        setFocusedCell({ uid: nextRow.uid, col: nextCol });
        if (activeCell) {
          setActiveCell({ uid: nextRow.uid, col: nextCol });
        }
        return;
      }

      if (!activeCell && (e.key === 'ArrowLeft' || e.key === 'ArrowRight')) {
        const curRowIdx = rows.findIndex((r) => r.uid === anchor.uid);
        const curColIdx = EDIT_COL_ORDER.indexOf(anchor.col);
        if (curRowIdx < 0 || curColIdx < 0) return;
        const dir = e.key === 'ArrowRight' ? 1 : -1;
        let nextColIdx = curColIdx + dir;
        while (nextColIdx >= 0 && nextColIdx < EDIT_COL_ORDER.length) {
          const candCol = EDIT_COL_ORDER[nextColIdx];
          if (isRowColEditable(rows[curRowIdx], candCol)) {
            e.preventDefault();
            setFocusedCell({ uid: anchor.uid, col: candCol });
            return;
          }
          nextColIdx += dir;
        }
        return;
      }

      if (!activeCell && e.key === 'Enter') {
        const curRow = rows.find((r) => r.uid === anchor.uid);
        if (curRow && isRowColEditable(curRow, anchor.col)) {
          e.preventDefault();
          if (anchor.col === 'source' && onOpenSmartSourcePicker) {
            const intent = decodedIntentByUid.get(curRow.uid) || UNMAPPED_INTENT;
            if (isRichVisualIntent(intent)) {
              onOpenSmartSourcePicker(curRow.uid);
              return;
            }
          }
          setActiveCell({ uid: curRow.uid, col: anchor.col });
        }
      }
    },
    [activeCell, focusedCell, rows, virtualizer, onOpenSmartSourcePicker, decodedIntentByUid]
  );

  const allVisibleSelected = rows.length > 0 && rows.every((r) => selectedUidSet.has(r.uid));
  const someVisibleSelected = !allVisibleSelected && rows.some((r) => selectedUidSet.has(r.uid));

  const gridTemplateColumns = inlineSampleEnabled
    ? '32px 44px minmax(164px, 1.12fr) 86px minmax(164px, 1.08fr) minmax(144px, 0.9fr) 100px minmax(188px, 1.06fr) 82px'
    : '32px 44px minmax(190px, 1.25fr) 86px minmax(186px, 1.15fr) minmax(168px, 1fr) 100px 82px';

  const minGridWidth = inlineSampleEnabled ? 1004 : 888;

  const virtualItems = virtualizer.getVirtualItems();

  return (
    <div
      ref={gridRootRef}
      tabIndex={-1}
      className={`fm-vgrid-root${readOnlyWatch ? ' is-collab-readonly' : ''}`}
      style={{ outline: 'none', minWidth: 0 }}
      onKeyDown={handleGridKeyDown}
    >
      <div
        ref={scrollContainerRef}
        className="fm-vgrid-scroll"
        style={{ overflowX: 'auto', overflowY: 'auto' }}
      >
        <div style={{ minWidth: minGridWidth, width: '100%' }}>
          {/* Single-Tier Color-Coded Sticky Header (Plan A: merges group band + column labels) */}
          <div className="fm-vgrid-header-wrap">
            <div className="fm-vgrid-header fm-vgrid-header-unified" style={{ gridTemplateColumns }}>
              <div className="fm-vhcell fm-vcell-center">
                <Checkbox
                  checked={allVisibleSelected}
                  indeterminate={someVisibleSelected}
                  disabled={rows.length === 0}
                  onChange={(e) => onToggleAllSelect(e.target.checked)}
                />
              </div>
              <div className="fm-vhcell fm-vcell-center">#</div>
              <div className="fm-vhcell fm-vhcell-src fm-vh-band-src">
                <span className="fm-vg-title">
                  <span className="fm-role-dot is-src" />
                  <span>老表来源列</span>
                </span>
                {sourceTableLabel && (
                  <Tooltip title={`老表来源：${sourceTableLabel}`}>
                    <span className="fm-vg-table-badge is-src mono">{sourceTableLabel}</span>
                  </Tooltip>
                )}
              </div>
              <div className="fm-vhcell fm-vhcell-bridge fm-vh-band-mid">映射方式</div>
              <div className="fm-vhcell fm-vhcell-tgt fm-vh-band-tgt">
                <span className="fm-vg-title">
                  <span className="fm-role-dot is-tgt" />
                  <span>新表目标列</span>
                </span>
                {targetTableLabel && (
                  <Tooltip title={`新表目标：${targetTableLabel}`}>
                    <span className="fm-vg-table-badge is-tgt mono">{targetTableLabel}</span>
                  </Tooltip>
                )}
              </div>
              <div className="fm-vhcell">清洗 / 字典 / 默认值</div>
              <div className="fm-vhcell">超长处理</div>
              {inlineSampleEnabled && (
                <div className="fm-vhcell">
                  <Tooltip title="右侧常驻实时预览 · 双击输出值或点击魔棒可按期望结果反推清洗/公式">
                    <span>实时样例 · 魔术填充</span>
                  </Tooltip>
                </div>
              )}
              <div className="fm-vhcell fm-vcell-center fm-vhcell-actions-sticky">
                操作
              </div>
            </div>
          </div>

          {/* Empty state or Virtualized Rows */}
          {rows.length === 0 ? (
            <div style={{ padding: '44px 16px' }}>
              {totalCount === 0 ? (
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description="尚未配置字段对应关系，点击下方按钮即可按列名与注释一键自动匹配"
                >
                  <Button
                    type="primary"
                    size="small"
                    icon={<Sparkles size={13} strokeWidth={1.8} />}
                    onClick={onAutoMatch}
                  >
                    一键智能匹配字段
                  </Button>
                </Empty>
              ) : (
                <Empty
                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                  description="当前搜索或筛选条件下无字段映射行"
                >
                  <Button size="small" onClick={onClearFilter}>
                    清空筛选条件
                  </Button>
                </Empty>
              )}
            </div>
          ) : (
            <div
              style={{
                height: virtualizer.getTotalSize(),
                width: '100%',
                position: 'relative',
              }}
            >
              {virtualItems.map((vItem) => {
                const item = rows[vItem.index];
                if (!item) return null;
                const { fm, uid } = item;
                const rowIssues =
                  fieldIssuesByUid.get(`${activeTargetIdx}:${uid}`) || EMPTY_ISSUES;
                const srcMeta = fm.sourceCol
                  ? srcColMetaMap.get(fm.sourceCol.toLowerCase())
                  : undefined;
                const tgtMeta = fm.targetCol?.trim()
                  ? targetColMetaMap.get(fm.targetCol.trim().toLowerCase())
                  : undefined;
                const srcProfile = fm.sourceCol
                  ? sourceProfileByCol.get(fm.sourceCol.toLowerCase()) ||
                    sourceProfileByCol.get(
                      (fm.sourceCol.includes('.')
                        ? fm.sourceCol.slice(fm.sourceCol.indexOf('.') + 1)
                        : fm.sourceCol
                      ).toLowerCase()
                    )
                  : undefined;
                const serverColError = fm.targetCol?.trim()
                  ? activeSampleColErrorMap.get(fm.targetCol.trim().toLowerCase())
                  : undefined;
                const rowPeers =
                  normalizedPeerFocusMap && fm.targetCol?.trim()
                    ? normalizedPeerFocusMap.get(fm.targetCol.trim().toLowerCase()) || EMPTY_PEERS
                    : EMPTY_PEERS;

                return (
                  <div
                    key={uid}
                    data-index={vItem.index}
                    ref={virtualizer.measureElement}
                    style={{
                      position: 'absolute',
                      top: 0,
                      left: 0,
                      width: '100%',
                      transform: `translateY(${vItem.start}px)`,
                    }}
                  >
                    <FieldMappingRow
                      fm={item.fm}
                      origIdx={item.origIdx}
                      uid={item.uid}
                      decodedIntent={decodedIntentByUid.get(uid) || UNMAPPED_INTENT}
                      tableSeqEntries={tableSeqEntries}
                      onOpenSmartSourcePicker={onOpenSmartSourcePicker ? handleSmartSourcePickerClick : undefined}
                      isSelected={selectedUidSet.has(uid)}
                      isFlashing={flashingRowKey === `${activeTargetIdx}:${uid}`}
                      isNewlyMatched={newlyMatchedUids.has(uid)}
                      isDragging={draggingUid === uid}
                      dragOverPos={dragOverInfo?.uid === uid ? dragOverInfo.pos : null}
                      activeCol={activeCell?.uid === uid ? activeCell.col : null}
                      focusedCol={activeCell === null && focusedCell?.uid === uid ? focusedCell.col : null}
                      activeOpenModal={Boolean(activeCell?.uid === uid && activeCell.openModal)}
                      canDragReorder={canDragReorder && !readOnlyWatch}
                      rowIssues={rowIssues}
                      rowPeers={rowPeers}
                      readOnlyWatch={readOnlyWatch}
                      srcMeta={srcMeta}
                      tgtMeta={tgtMeta}
                      srcProfile={srcProfile}
                      srcColumnOptions={srcColumnOptions}
                      targetColumnOptions={targetColumnOptions}
                      transformOptions={transformOptions}
                      transformShortLabelMap={transformShortLabelMap}
                      fieldModeOptions={fieldModeOptions}
                      exceedLenOptions={exceedLenOptions}
                      dicts={dicts}
                      dictSelectOptions={dictSelectOptions}
                      dictLookupMap={dictLookupMap}
                      targetExprContextData={targetExprContextData}
                      exprSampleRows={exprSampleRows}
                      sampleTargetRows={rowExprSampleTargetRows}
                      projectId={projectId}
                      isJoinMode={isJoinMode}
                      stripNul={stripNul}
                      inlineSampleEnabled={inlineSampleEnabled}
                      inlineSampleLoading={inlineSampleLoading}
                      hasSampleRows={hasSampleRows}
                      activeSampleSourceRow={activeSampleSourceRow}
                      activeSampleTargetRow={effectiveSampleTargetRow}
                      activeSampleExplodedRows={activeSampleExplodedRows}
                      activeSampleSkippedByRoute={activeSampleSkippedByRoute}
                      sampleVersion={sampleVersion}
                      serverColError={serverColError}
                      allSampleSourceRows={allSampleSourceRows}
                      gridTemplateColumns={gridTemplateColumns}
                      onActivateCell={handleActivateCell}
                      onDeactivateCell={handleDeactivateCell}
                      onToggleRowSelect={handleRowCheckboxToggle}
                      onDragHandleDown={handleDragHandleDown}
                      onDragHandleUp={handleDragHandleUp}
                      onRowDragStart={handleRowDragStart}
                      onRowDragOver={handleRowDragOver}
                      onRowDragLeave={handleRowDragLeave}
                      onRowDrop={handleRowDrop}
                      onRowDragEnd={handleRowDragEnd}
                      onChangeMode={onChangeMode}
                      onChangeSourceCol={onChangeSourceCol}
                      onChangeExpr={onChangeExpr}
                      onChangeConstVal={onChangeConstVal}
                      onChangeTargetCol={onChangeTargetCol}
                      onChangeTransforms={onChangeTransforms}
                      onChangeDictCode={onChangeDictCode}
                      onChangeDefaultVal={onChangeDefaultVal}
                      onChangeExceedLen={onChangeExceedLen}
                      onChangeFieldReview={onChangeFieldReview}
                      onApplyFlashFillPatch={onApplyFlashFillPatch}
                      onApplyProfileTransforms={onApplyProfileTransforms}
                      onOpenQuickDict={onOpenQuickDict}
                      onSuggestWidenDdl={onSuggestWidenDdl}
                      onReportExprValidation={onReportExprValidation}
                      onDictUpdated={onDictUpdated}
                      onDuplicateRow={onDuplicateRow}
                      onDeleteRow={onDeleteRow}
                      onQuickFixIssue={onQuickFixIssue}
                      resolveQuickFixMeta={resolveQuickFixMeta}
                    />
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </div>
      {rows.length > 0 && (
        <div className="fm-vgrid-footer">
          <span className="mono">
            共 {rows.length.toLocaleString()} 行
            {rows.length !== totalCount ? `（筛选自 ${totalCount.toLocaleString()} 行）` : ''}
          </span>
          <span style={{ color: 'var(--text-subtle)' }}>
            虚拟滚动已启用 · <kbd className="mono">Tab</kbd> 切列 · <kbd className="mono">↑↓</kbd>+<kbd className="mono">Enter</kbd> 切行编辑 · <kbd className="mono">Shift</kbd>+点击区间勾选 · <kbd className="mono">Esc</kbd> 退出
          </span>
        </div>
      )}
    </div>
  );
})
);

export default FieldMappingGrid;
