import React, { useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import type { InputRef } from 'antd';
import { Button, Empty, Input, Popconfirm, Segmented, Select, Space, Tooltip } from 'antd';
import {
  AlertCircle,
  AlertTriangle,
  ArrowRight,
  Code2,
  Crosshair,
  ExternalLink,
  Flag,
  KeyRound,
  Link2,
  MessageSquarePlus,
  MessageSquareText,
  Search,
  Sparkles,
  Unlink,
  X,
} from 'lucide-react';
import type {
  ColumnMeta,
  DictGroupVo,
  FieldMappingSpec,
  FieldReviewStatus,
  MappingJobDsl,
  TargetTableSpec,
} from '../../types/migrator';
import type { MappingValidationSummary } from './mappingValidator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import FieldReviewPopover, { normalizeFieldReviewStatus } from './FieldReviewPopover';
import { formatReviewTimestamp, nowReviewTimestamp } from '../../utils/reviewTime';

export interface VisualSourceColumn {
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

interface VisualFieldMapperProps {
  dsl: MappingJobDsl;
  activeTargetIdx: number;
  srcColumns: VisualSourceColumn[];
  targetColsMap: Record<string, ColumnMeta[]>;
  srcTableCommentMap?: Record<string, string>;
  tgtTableCommentMap?: Record<string, string>;
  dicts: DictGroupVo[];
  validationSummary: MappingValidationSummary;
  onSelectTargetIdx: (idx: number) => void;
  onConnectField: (sourceCol: string, targetIdx: number, targetCol: string) => void;
  onUpdateFieldMapping: (
    targetIdx: number,
    rowIdx: number,
    patch: Partial<FieldMappingSpec>,
    options?: { groupKey?: string }
  ) => void;
  onDeleteFieldMapping: (targetIdx: number, rowIdx: number) => void;
  onJumpToTableRow: (targetIdx: number, rowIdx: number) => void;
  onOpenSmartSourcePicker?: (targetIdx: number, rowIdx: number) => void;
  searchInputRef?: React.Ref<InputRef>;
  onAutoMatchCurrentTarget?: () => void;
}

interface RenderedConnection {
  id: string;
  sourceNodeKey: string;
  targetNodeKey: string;
  sourceLabel: string;
  targetTable: string;
  targetCol: string;
  targetIdx: number;
  rowIdx: number;
  fm: FieldMappingSpec;
  kind: 'DIRECT' | 'DICT' | 'EXPR' | 'CONST';
  hasError: boolean;
  hasWarning: boolean;
  issueTip?: string;
  badgeText: string;
}

interface LineCoords {
  x1: number;
  y1: number;
  x2: number;
  y2: number;
  clipped: boolean;
}

const VIRTUAL_EXPR_KEY = '__virtual__:EXPR';
const VIRTUAL_CONST_KEY = '__virtual__:CONST';
const VIRTUAL_UNASSIGNED_KEY = '__virtual__:UNASSIGNED';

const MODE_LABELS: Record<string, string> = {
  DIRECT: '映射',
  TRANSFORM: '映射',
  DICT: '字典',
  EXPR: '公式',
  CONST: '常量',
};

function getStrokeColor(kind: RenderedConnection['kind'], hasError: boolean, highlighted: boolean): string {
  if (hasError) return 'var(--status-red)';
  if (kind === 'DICT') return highlighted ? 'var(--status-blue-text)' : 'var(--status-blue)';
  if (kind === 'EXPR') return highlighted ? 'var(--status-violet-text)' : 'var(--status-violet)';
  if (kind === 'CONST') return highlighted ? 'var(--status-amber-text)' : 'var(--status-amber)';
  return highlighted ? 'var(--brand-primary)' : 'var(--text-subtle)';
}

function getKindTone(kind: RenderedConnection['kind']): PillTone {
  if (kind === 'DICT') return 'blue';
  if (kind === 'EXPR') return 'violet';
  if (kind === 'CONST') return 'amber';
  return 'neutral';
}

function extractExprSourceKeys(
  expr: string | undefined,
  srcKeyByLower: Map<string, string>,
  bareToFullKey: Map<string, string>,
  ctxVarExprs: Map<string, string>,
  visited = new Set<string>()
): string[] {
  if (!expr || !expr.trim()) return [];
  const stripped = expr.replace(/'([^'\\]|\\.|'')*'|"([^"\\]|\\.|"")*"/g, ' ');
  const found = new Set<string>();

  // $ctx.var recursive trace
  const ctxRe = /\$ctx\.([A-Za-z_][A-Za-z0-9_]*)/g;
  let cm: RegExpExecArray | null;
  while ((cm = ctxRe.exec(stripped)) !== null) {
    const vn = cm[1].toLowerCase();
    if (!visited.has(vn)) {
      visited.add(vn);
      const subExpr = ctxVarExprs.get(vn);
      if (subExpr) {
        extractExprSourceKeys(subExpr, srcKeyByLower, bareToFullKey, ctxVarExprs, visited).forEach((k) =>
          found.add(k)
        );
      }
    }
  }

  // alias.col
  const qualRe = /(?<![A-Za-z0-9_$])([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z_][A-Za-z0-9_]*)/g;
  let qm: RegExpExecArray | null;
  while ((qm = qualRe.exec(stripped)) !== null) {
    const pair = `${qm[1]}.${qm[2]}`.toLowerCase();
    const hit = srcKeyByLower.get(pair) || bareToFullKey.get(qm[2].toLowerCase());
    if (hit) found.add(hit);
  }

  // bare identifiers
  const bareRe = /(?<![.$A-Za-z0-9_])([A-Za-z_][A-Za-z0-9_]*)(?!\s*\()/g;
  let bm: RegExpExecArray | null;
  while ((bm = bareRe.exec(stripped)) !== null) {
    const id = bm[1].toLowerCase();
    const hit = srcKeyByLower.get(id) || bareToFullKey.get(id);
    if (hit) found.add(hit);
  }

  return Array.from(found);
}

const VisualFieldMapper = React.memo(function VisualFieldMapper({
  dsl,
  activeTargetIdx,
  srcColumns,
  targetColsMap,
  srcTableCommentMap = {},
  tgtTableCommentMap = {},
  dicts,
  validationSummary,
  onSelectTargetIdx,
  onConnectField,
  onUpdateFieldMapping,
  onDeleteFieldMapping,
  onJumpToTableRow,
  onOpenSmartSourcePicker,
  searchInputRef,
  onAutoMatchCurrentTarget,
}: VisualFieldMapperProps) {
  const [scopeMode, setScopeMode] = useState<'current' | 'all'>(
    dsl.targets.length > 1 ? 'all' : 'current'
  );
  const [filterMode, setFilterMode] = useState<'all' | 'mapped' | 'unmapped' | 'transform' | 'issues' | 'pending'>('all');
  const [searchKeyword, setSearchKeyword] = useState('');
  const deferredSearchKeyword = useDeferredValue(searchKeyword);

  // X-Ray focus & hover state
  const [hoverFocus, setHoverFocus] = useState<{ kind: 'source' | 'target' | 'edge'; key: string } | null>(null);
  const [lockedFocus, setLockedFocus] = useState<{ kind: 'source' | 'target' | 'edge'; key: string } | null>(null);
  const [pendingSourcePick, setPendingSourcePick] = useState<string | null>(null);

  // Drag-to-connect state
  const [dragging, setDragging] = useState<{
    sourceCol: string;
    sourceNodeKey: string;
    startX: number;
    startY: number;
    curX: number;
    curY: number;
  } | null>(null);
  const [dragHoverTargetKey, setDragHoverTargetKey] = useState<string | null>(null);

  const stageRef = useRef<HTMLDivElement | null>(null);
  const leftScrollRef = useRef<HTMLDivElement | null>(null);
  const rightScrollRef = useRef<HTMLDivElement | null>(null);
  const sourceAnchorRefs = useRef<Map<string, HTMLDivElement>>(new Map());
  const targetAnchorRefs = useRef<Map<string, HTMLDivElement>>(new Map());
  const scrollRafRef = useRef<number | null>(null);
  const trailingScrollTimerRef = useRef<number | null>(null);
  const lastRecomputeTsRef = useRef<number>(0);
  const dragGhostPathRef = useRef<SVGPathElement | null>(null);
  const dragStartRef = useRef<{ startX: number; startY: number } | null>(null);

  const [coordsMap, setCoordsMap] = useState<Record<string, LineCoords>>({});
  const [stageSize, setStageSize] = useState<{ w: number; h: number }>({ w: 960, h: 520 });

  useEffect(() => {
    if (dsl.targets.length <= 1 && scopeMode === 'all') {
      setScopeMode('current');
    }
  }, [dsl.targets.length, scopeMode]);

  const effectiveTargetIndices = useMemo(() => {
    if (scopeMode === 'all') {
      return dsl.targets.map((_, idx) => idx);
    }
    const safeIdx = Math.min(activeTargetIdx, Math.max(0, dsl.targets.length - 1));
    return dsl.targets.length > 0 ? [safeIdx] : [];
  }, [dsl.targets, activeTargetIdx, scopeMode]);

  // Source column lookup indices
  const { srcKeyByLower, bareToFullKey, sourceGroups } = useMemo(() => {
    const fullMap = new Map<string, string>();
    const bareMap = new Map<string, string>();
    const groupMap = new Map<string, VisualSourceColumn[]>();

    const isSingle = dsl.source.mode === 'SINGLE';
    const baseTblName = dsl.source.baseTable?.table || '';
    const baseTblComment = baseTblName ? srcTableCommentMap[baseTblName.toLowerCase()] : undefined;
    const defaultGroup =
      dsl.source.mode === 'UNION'
        ? 'UNION 合并输出列'
        : dsl.source.mode === 'CUSTOM_SQL'
          ? '自定义 SQL 输出列'
          : baseTblName
            ? baseTblComment
              ? `${baseTblName} · ${baseTblComment}`
              : baseTblName
            : '源表字段';

    // Build alias -> table label for JOIN
    const aliasLabels = new Map<string, string>();
    if (baseTblName) {
      const a = (dsl.source.baseTable?.alias || 't0').toLowerCase();
      const displayAlias = dsl.source.baseTable?.alias || 't0';
      aliasLabels.set(
        a,
        baseTblComment ? `${baseTblName} (${displayAlias}) · ${baseTblComment}` : `${baseTblName} (${displayAlias})`
      );
    }
    (dsl.source.joins || []).forEach((j, idx) => {
      if (j.table) {
        const a = (j.alias || `t${idx + 1}`).toLowerCase();
        const displayAlias = j.alias || `t${idx + 1}`;
        const jc = srcTableCommentMap[j.table.toLowerCase()];
        aliasLabels.set(
          a,
          jc ? `${j.table} (${displayAlias}) · ${jc}` : `${j.table} (${displayAlias})`
        );
      }
    });

    srcColumns.forEach((col) => {
      const key = `src:${col.name}`;
      fullMap.set(col.name.toLowerCase(), key);
      const dotIdx = col.name.indexOf('.');
      const bare = dotIdx >= 0 ? col.name.slice(dotIdx + 1) : col.name;
      if (!bareMap.has(bare.toLowerCase())) {
        bareMap.set(bare.toLowerCase(), key);
      }

      let groupName = defaultGroup;
      if (!isSingle && dotIdx > 0) {
        const alias = col.name.slice(0, dotIdx).toLowerCase();
        groupName = aliasLabels.get(alias) || `表别名 ${alias}`;
      }
      const list = groupMap.get(groupName) || [];
      list.push(col);
      groupMap.set(groupName, list);
    });

    return {
      srcKeyByLower: fullMap,
      bareToFullKey: bareMap,
      sourceGroups: Array.from(groupMap.entries()).map(([groupLabel, cols]) => ({ groupLabel, cols })),
    };
  }, [srcColumns, dsl.source, srcTableCommentMap]);

  const ctxVarExprs = useMemo(() => {
    const map = new Map<string, string>();
    (dsl.contextVars || []).forEach((cv) => {
      if (cv.name && cv.expr) {
        map.set(cv.name.trim().toLowerCase(), cv.expr);
      }
    });
    return map;
  }, [dsl.contextVars]);

  // Build all field connections
  const allConnections = useMemo<RenderedConnection[]>(() => {
    const list: RenderedConnection[] = [];
    const kw = deferredSearchKeyword.trim().toLowerCase();

    effectiveTargetIndices.forEach((tIdx) => {
      const tgt: TargetTableSpec | undefined = dsl.targets[tIdx];
      if (!tgt) return;
      const targetTable = tgt.table || `目标表#${tIdx + 1}`;
      const explodeSrcKeys: string[] = [];
      if (tgt.rowExplode?.enabled && tgt.rowExplode.sourceCols?.length) {
        tgt.rowExplode.sourceCols.forEach((sc) => {
          const hit =
            srcKeyByLower.get(sc.toLowerCase()) ||
            bareToFullKey.get((sc.includes('.') ? sc.slice(sc.indexOf('.') + 1) : sc).toLowerCase());
          if (hit && !explodeSrcKeys.includes(hit)) explodeSrcKeys.push(hit);
        });
      }

      (tgt.fieldMappings || []).forEach((fm, rowIdx) => {
        if (!fm.targetCol?.trim()) return;
        const targetNodeKey = `tgt:${tIdx}:${fm.targetCol.trim().toLowerCase()}`;
        const rawMode = fm.mode === 'TRANSFORM' ? 'DIRECT' : fm.mode || 'DIRECT';
        const kind: RenderedConnection['kind'] =
          rawMode === 'DICT' || rawMode === 'EXPR' || rawMode === 'CONST' ? rawMode : 'DIRECT';

        const rowIssues = validationSummary.fieldIssuesByKey.get(`${tIdx}:${rowIdx}`) || [];
        const hasError = rowIssues.some((i) => i.severity === 'error');
        const hasWarning = !hasError && rowIssues.some((i) => i.severity === 'warning');
        const issueTip = rowIssues.map((i) => i.title).join('；') || undefined;

        let badgeText = MODE_LABELS[kind] || kind;
        if (kind === 'DICT') {
          badgeText = fm.dictCode ? `字典:${fm.dictCode}` : '字典(未选)';
        } else if (kind === 'EXPR') {
          const shortExpr = (fm.expr || '').trim();
          badgeText = shortExpr.length > 18 ? `公式 ${shortExpr.slice(0, 16)}…` : `公式 ${shortExpr || '(空)'}`;
        } else if (kind === 'CONST') {
          const cv = fm.constVal ?? '';
          badgeText = cv.length > 14 ? `常量:${cv.slice(0, 12)}…` : `常量:${cv || '""'}`;
        } else if (fm.transforms && fm.transforms.length > 0) {
          badgeText = `清洗(${fm.transforms.length})`;
        }

        // Resolve source node keys
        let sourceNodeKeys: string[] = [];
        let sourceLabel = fm.sourceCol || '';

        if (kind === 'CONST') {
          sourceNodeKeys = [VIRTUAL_CONST_KEY];
          sourceLabel = `常量 "${fm.constVal ?? ''}"`;
        } else if (kind === 'EXPR') {
          const traced = extractExprSourceKeys(fm.expr, srcKeyByLower, bareToFullKey, ctxVarExprs);
          if (
            tgt.rowExplode?.enabled &&
            explodeSrcKeys.length > 0 &&
            (fm.expr?.includes('$item') ||
              (tgt.rowExplode.itemAlias && fm.expr?.includes(tgt.rowExplode.itemAlias)))
          ) {
            explodeSrcKeys.forEach((k) => {
              if (!traced.includes(k)) traced.push(k);
            });
          }
          if (traced.length > 0) {
            sourceNodeKeys = traced;
            sourceLabel = traced.map((k) => k.replace(/^src:/, '')).join(', ');
          } else {
            sourceNodeKeys = [VIRTUAL_EXPR_KEY];
            sourceLabel = '公式计算';
          }
        } else {
          const sc = (fm.sourceCol || '').trim();
          if (sc) {
            const hit =
              srcKeyByLower.get(sc.toLowerCase()) ||
              bareToFullKey.get((sc.includes('.') ? sc.slice(sc.indexOf('.') + 1) : sc).toLowerCase());
            sourceNodeKeys = [hit || VIRTUAL_UNASSIGNED_KEY];
          } else {
            sourceNodeKeys = [VIRTUAL_UNASSIGNED_KEY];
            sourceLabel = '(未指定来源)';
          }
        }

        // Apply filterMode
        if (filterMode === 'transform' && kind === 'DIRECT' && (!fm.transforms || fm.transforms.length === 0)) {
          return;
        }
        if (filterMode === 'issues' && !hasError && !hasWarning) {
          return;
        }
        if (filterMode === 'pending' && fm.reviewStatus !== 'PENDING' && fm.reviewStatus !== 'AI_DRAFT') {
          return;
        }

        // Apply keyword filter
        if (kw) {
          const matchAny =
            fm.targetCol.toLowerCase().includes(kw) ||
            targetTable.toLowerCase().includes(kw) ||
            (fm.sourceCol || '').toLowerCase().includes(kw) ||
            (fm.expr || '').toLowerCase().includes(kw) ||
            (fm.dictCode || '').toLowerCase().includes(kw) ||
            (fm.remark || '').toLowerCase().includes(kw) ||
            sourceLabel.toLowerCase().includes(kw);
          if (!matchAny) return;
        }

        sourceNodeKeys.forEach((snk, subIdx) => {
          list.push({
            id: `edge:${tIdx}:${rowIdx}:${subIdx}`,
            sourceNodeKey: snk,
            targetNodeKey,
            sourceLabel: snk.startsWith('src:') ? snk.slice(4) : sourceLabel,
            targetTable,
            targetCol: fm.targetCol,
            targetIdx: tIdx,
            rowIdx,
            fm,
            kind,
            hasError,
            hasWarning,
            issueTip,
            badgeText,
          });
        });
      });
    });

    return list;
  }, [
    effectiveTargetIndices,
    dsl.targets,
    srcKeyByLower,
    bareToFullKey,
    ctxVarExprs,
    validationSummary.fieldIssuesByKey,
    filterMode,
    deferredSearchKeyword,
  ]);

  // Mapped degree counters
  const sourceOutDegree = useMemo(() => {
    const m = new Map<string, number>();
    allConnections.forEach((c) => {
      m.set(c.sourceNodeKey, (m.get(c.sourceNodeKey) || 0) + 1);
    });
    return m;
  }, [allConnections]);

  const targetInMap = useMemo(() => {
    const m = new Map<string, RenderedConnection[]>();
    allConnections.forEach((c) => {
      const arr = m.get(c.targetNodeKey) || [];
      arr.push(c);
      m.set(c.targetNodeKey, arr);
    });
    return m;
  }, [allConnections]);

  // Visible source columns & virtual nodes
  const visibleSourceGroups = useMemo(() => {
    const kw = deferredSearchKeyword.trim().toLowerCase();
    return sourceGroups
      .map((g) => ({
        groupLabel: g.groupLabel,
        cols: g.cols.filter((c) => {
          const key = `src:${c.name}`;
          const mapped = (sourceOutDegree.get(key) || 0) > 0;
          if (filterMode === 'mapped' && !mapped) return false;
          if (filterMode === 'unmapped' && mapped) return false;
          if ((filterMode === 'transform' || filterMode === 'issues' || filterMode === 'pending') && !mapped) return false;
          if (kw) {
            const matchSelf =
              c.name.toLowerCase().includes(kw) || (c.comment || '').toLowerCase().includes(kw);
            return matchSelf || mapped;
          }
          return true;
        }),
      }))
      .filter((g) => g.cols.length > 0);
  }, [sourceGroups, sourceOutDegree, filterMode, deferredSearchKeyword]);

  const showVirtualExpr = (sourceOutDegree.get(VIRTUAL_EXPR_KEY) || 0) > 0;
  const showVirtualConst = (sourceOutDegree.get(VIRTUAL_CONST_KEY) || 0) > 0;
  const showVirtualUnassigned = (sourceOutDegree.get(VIRTUAL_UNASSIGNED_KEY) || 0) > 0;

  // Visible target groups
  const visibleTargetGroups = useMemo(() => {
    const kw = deferredSearchKeyword.trim().toLowerCase();
    return effectiveTargetIndices.map((tIdx) => {
      const tgt = dsl.targets[tIdx];
      const physicalCols = targetColsMap[tgt.table] || [];
      const seen = new Set<string>();
      const rows: Array<{
        colName: string;
        meta?: ColumnMeta;
        targetNodeKey: string;
        mappedConns: RenderedConnection[];
        isRequiredUnmapped: boolean;
      }> = [];

      const pushCol = (colName: string, meta?: ColumnMeta) => {
        const lower = colName.toLowerCase();
        if (seen.has(lower)) return;
        seen.add(lower);
        const targetNodeKey = `tgt:${tIdx}:${lower}`;
        const mappedConns = targetInMap.get(targetNodeKey) || [];
        const isMapped = mappedConns.length > 0;
        const pkMode = tgt.pkStrategy?.mode || 'KEEP_SOURCE';
        const hasDbDefault =
          meta?.defaultValue !== undefined &&
          meta?.defaultValue !== null &&
          String(meta.defaultValue).trim() !== '';
        const isRequiredUnmapped = Boolean(
          !isMapped &&
            meta &&
            meta.nullable === false &&
            !meta.autoIncrement &&
            !hasDbDefault &&
            !(meta.primaryKey && pkMode === 'ALLOC_AUTO_INC')
        );

        if (filterMode === 'mapped' && !isMapped) return;
        if (filterMode === 'unmapped' && isMapped) return;
        if (filterMode === 'transform' && !isMapped) return;
        if (filterMode === 'issues' && !isRequiredUnmapped && !mappedConns.some((c) => c.hasError || c.hasWarning)) {
          return;
        }
        if (
          filterMode === 'pending' &&
          !mappedConns.some((c) => c.fm.reviewStatus === 'PENDING' || c.fm.reviewStatus === 'AI_DRAFT')
        ) {
          return;
        }
        if (kw) {
          const matchSelf =
            colName.toLowerCase().includes(kw) ||
            (meta?.comment || '').toLowerCase().includes(kw) ||
            (tgt.table || '').toLowerCase().includes(kw);
          if (!matchSelf && !isMapped) return;
        }

        rows.push({ colName, meta, targetNodeKey, mappedConns, isRequiredUnmapped });
      };

      physicalCols.forEach((cm) => pushCol(cm.name, cm));
      (tgt.fieldMappings || []).forEach((fm) => {
        if (fm.targetCol?.trim()) pushCol(fm.targetCol.trim(), undefined);
      });

      return { tIdx, tgt, rows };
    });
  }, [effectiveTargetIndices, dsl.targets, targetColsMap, targetInMap, filterMode, deferredSearchKeyword]);

  // Active X-Ray highlight set
  const activeFocus = hoverFocus || lockedFocus;
  const highlightedSets = useMemo(() => {
    if (!activeFocus) return null;
    const edges = new Set<string>();
    const sources = new Set<string>();
    const targets = new Set<string>();

    if (activeFocus.kind === 'source') {
      sources.add(activeFocus.key);
      allConnections.forEach((c) => {
        if (c.sourceNodeKey === activeFocus.key) {
          edges.add(c.id);
          targets.add(c.targetNodeKey);
        }
      });
    } else if (activeFocus.kind === 'target') {
      targets.add(activeFocus.key);
      allConnections.forEach((c) => {
        if (c.targetNodeKey === activeFocus.key) {
          edges.add(c.id);
          sources.add(c.sourceNodeKey);
        }
      });
    } else {
      const edge = allConnections.find((c) => c.id === activeFocus.key);
      if (edge) {
        edges.add(edge.id);
        sources.add(edge.sourceNodeKey);
        targets.add(edge.targetNodeKey);
      }
    }
    return { edges, sources, targets };
  }, [activeFocus, allConnections]);

  // Selected connection for quick inspector bar
  const selectedConnection = useMemo(() => {
    if (!lockedFocus) return null;
    if (lockedFocus.kind === 'edge') {
      return allConnections.find((c) => c.id === lockedFocus.key) || null;
    }
    if (lockedFocus.kind === 'target') {
      return allConnections.find((c) => c.targetNodeKey === lockedFocus.key) || null;
    }
    if (lockedFocus.kind === 'source') {
      return allConnections.find((c) => c.sourceNodeKey === lockedFocus.key) || null;
    }
    return null;
  }, [lockedFocus, allConnections]);

  // P1-FE-2: Auto-clear lockedFocus when the focused edge/node disappears from visible sets (e.g. resolved in pending filter)
  useEffect(() => {
    if (!lockedFocus) return;
    if (lockedFocus.kind === 'edge') {
      if (!allConnections.some((c) => c.id === lockedFocus.key)) {
        setLockedFocus(null);
      }
    } else if (lockedFocus.kind === 'target') {
      const visible = visibleTargetGroups.some((g) =>
        g.rows.some((r) => r.targetNodeKey === lockedFocus.key)
      );
      if (!visible) {
        setLockedFocus(null);
      }
    } else if (lockedFocus.kind === 'source') {
      const visible =
        visibleSourceGroups.some((g) => g.cols.some((c) => `src:${c.name}` === lockedFocus.key)) ||
        (lockedFocus.key === VIRTUAL_EXPR_KEY && showVirtualExpr) ||
        (lockedFocus.key === VIRTUAL_CONST_KEY && showVirtualConst) ||
        (lockedFocus.key === VIRTUAL_UNASSIGNED_KEY && showVirtualUnassigned);
      if (!visible) {
        setLockedFocus(null);
      }
    }
  }, [
    lockedFocus,
    allConnections,
    visibleTargetGroups,
    visibleSourceGroups,
    showVirtualExpr,
    showVirtualConst,
    showVirtualUnassigned,
  ]);

  useEffect(() => {
    setHoverFocus(null);
  }, [filterMode, scopeMode]);

  // P1-FE-1: Local controlled draft for bottom X-Ray remark Input (commits on blur/Enter/debounce with groupKey to avoid flooding 30-step Undo stack)
  const [remarkDraft, setRemarkDraft] = useState<string>('');
  const remarkDebounceRef = useRef<number | null>(null);
  const selectedConnKey = selectedConnection
    ? `${selectedConnection.targetIdx}:${selectedConnection.rowIdx}:${selectedConnection.targetCol}`
    : '';
  const selectedConnRemark = selectedConnection?.fm.remark ?? '';

  useEffect(() => {
    if (remarkDebounceRef.current !== null) {
      window.clearTimeout(remarkDebounceRef.current);
      remarkDebounceRef.current = null;
    }
    setRemarkDraft(selectedConnRemark);
  }, [selectedConnKey, selectedConnRemark]);

  useEffect(() => {
    return () => {
      if (remarkDebounceRef.current !== null) {
        window.clearTimeout(remarkDebounceRef.current);
      }
    };
  }, []);

  const commitRemarkDraft = useCallback(
    (conn: RenderedConnection, rawVal: string) => {
      if (remarkDebounceRef.current !== null) {
        window.clearTimeout(remarkDebounceRef.current);
        remarkDebounceRef.current = null;
      }
      const trimmed = rawVal.trim();
      const prevTrimmed = (conn.fm.remark || '').trim();
      if (trimmed === prevTrimmed) return;
      const curStatus = normalizeFieldReviewStatus(conn.fm.reviewStatus);
      onUpdateFieldMapping(
        conn.targetIdx,
        conn.rowIdx,
        {
          remark: trimmed || undefined,
          remarkUpdatedAt:
            trimmed || curStatus !== 'CONFIRMED' ? nowReviewTimestamp() : undefined,
        },
        { groupKey: `visual-remark:${conn.targetIdx}:${conn.rowIdx}:${conn.targetCol}` }
      );
    },
    [onUpdateFieldMapping]
  );

  // Compute SVG bezier coordinates from live DOM anchor positions
  const recomputeLines = useCallback(() => {
    const stageEl = stageRef.current;
    if (!stageEl) return;
    const stageRect = stageEl.getBoundingClientRect();
    setStageSize((prev) =>
      Math.abs(prev.w - stageRect.width) > 1 || Math.abs(prev.h - stageRect.height) > 1
        ? { w: stageRect.width, h: stageRect.height }
        : prev
    );

    const leftRect = leftScrollRef.current?.getBoundingClientRect();
    const rightRect = rightScrollRef.current?.getBoundingClientRect();
    const next: Record<string, LineCoords> = {};
    const srcRectCache = new Map<string, DOMRect>();
    const tgtRectCache = new Map<string, DOMRect>();
    const leftMinY = leftRect ? leftRect.top - stageRect.top + 6 : -Infinity;
    const leftMaxY = leftRect ? leftRect.bottom - stageRect.top - 6 : Infinity;
    const rightMinY = rightRect ? rightRect.top - stageRect.top + 6 : -Infinity;
    const rightMaxY = rightRect ? rightRect.bottom - stageRect.top - 6 : Infinity;

    allConnections.forEach((conn) => {
      let sr = srcRectCache.get(conn.sourceNodeKey);
      if (!sr) {
        const sEl = sourceAnchorRefs.current.get(conn.sourceNodeKey);
        if (!sEl) return;
        sr = sEl.getBoundingClientRect();
        srcRectCache.set(conn.sourceNodeKey, sr);
      }
      let tr = tgtRectCache.get(conn.targetNodeKey);
      if (!tr) {
        const tEl = targetAnchorRefs.current.get(conn.targetNodeKey);
        if (!tEl) return;
        tr = tEl.getBoundingClientRect();
        tgtRectCache.set(conn.targetNodeKey, tr);
      }

      let sy = sr.top + sr.height / 2 - stageRect.top;
      let ty = tr.top + tr.height / 2 - stageRect.top;
      let clipped = false;

      if (leftRect && (sy < leftMinY || sy > leftMaxY)) {
        sy = Math.max(leftMinY, Math.min(leftMaxY, sy));
        clipped = true;
      }
      if (rightRect && (ty < rightMinY || ty > rightMaxY)) {
        ty = Math.max(rightMinY, Math.min(rightMaxY, ty));
        clipped = true;
      }

      next[conn.id] = {
        x1: sr.left + sr.width / 2 - stageRect.left,
        y1: sy,
        x2: tr.left + tr.width / 2 - stageRect.left,
        y2: ty,
        clipped,
      };
    });

    setCoordsMap((prev) => {
      const prevKeys = Object.keys(prev);
      const nextKeys = Object.keys(next);
      if (prevKeys.length === nextKeys.length) {
        let same = true;
        for (const k of nextKeys) {
          const a = prev[k];
          const b = next[k];
          if (
            !a ||
            Math.abs(a.x1 - b.x1) > 0.5 ||
            Math.abs(a.y1 - b.y1) > 0.5 ||
            Math.abs(a.x2 - b.x2) > 0.5 ||
            Math.abs(a.y2 - b.y2) > 0.5 ||
            a.clipped !== b.clipped
          ) {
            same = false;
            break;
          }
        }
        if (same) return prev;
      }
      return next;
    });
  }, [allConnections]);

  const scheduleRecomputeLines = useCallback(() => {
    if (scrollRafRef.current !== null) return;
    scrollRafRef.current = requestAnimationFrame((now) => {
      scrollRafRef.current = null;
      const elapsed = now - lastRecomputeTsRef.current;
      // Throttle heavy getBoundingClientRect sweeps on wide tables (150+ cols) with a trailing rAF flush
      const minIntervalMs = allConnections.length > 80 ? 28 : 14;
      if (elapsed < minIntervalMs) {
        if (trailingScrollTimerRef.current !== null) {
          window.clearTimeout(trailingScrollTimerRef.current);
        }
        trailingScrollTimerRef.current = window.setTimeout(() => {
          trailingScrollTimerRef.current = null;
          if (scrollRafRef.current === null) {
            scrollRafRef.current = requestAnimationFrame((ts) => {
              scrollRafRef.current = null;
              lastRecomputeTsRef.current = ts;
              recomputeLines();
            });
          }
        }, minIntervalMs - elapsed + 2);
        return;
      }
      lastRecomputeTsRef.current = now;
      recomputeLines();
    });
  }, [recomputeLines, allConnections.length]);

  useEffect(() => {
    scheduleRecomputeLines();
    const stageEl = stageRef.current;
    let ro: ResizeObserver | null = null;
    if (stageEl && typeof ResizeObserver !== 'undefined') {
      ro = new ResizeObserver(scheduleRecomputeLines);
      ro.observe(stageEl);
    }
    window.addEventListener('resize', scheduleRecomputeLines);
    return () => {
      if (scrollRafRef.current !== null) {
        cancelAnimationFrame(scrollRafRef.current);
        scrollRafRef.current = null;
      }
      if (trailingScrollTimerRef.current !== null) {
        window.clearTimeout(trailingScrollTimerRef.current);
        trailingScrollTimerRef.current = null;
      }
      ro?.disconnect();
      window.removeEventListener('resize', scheduleRecomputeLines);
    };
  }, [scheduleRecomputeLines, visibleSourceGroups, visibleTargetGroups, scopeMode]);

  // Global mouse handlers during drag-to-connect (mutates SVG path directly -> 0 React re-renders per mousemove)
  const isDraggingActive = Boolean(dragging);
  useEffect(() => {
    if (!isDraggingActive) return;
    let moveRaf: number | null = null;
    let lastClientX = 0;
    let lastClientY = 0;
    const handleMove = (e: MouseEvent) => {
      lastClientX = e.clientX;
      lastClientY = e.clientY;
      if (moveRaf !== null) return;
      moveRaf = requestAnimationFrame(() => {
        moveRaf = null;
        const stageEl = stageRef.current;
        const pathEl = dragGhostPathRef.current;
        const start = dragStartRef.current;
        if (!stageEl || !pathEl || !start) return;
        const rect = stageEl.getBoundingClientRect();
        const curX = lastClientX - rect.left;
        const curY = lastClientY - rect.top;
        pathEl.setAttribute('d', buildBezierPath(start.startX, start.startY, curX, curY));
      });
    };
    const handleUp = () => {
      if (moveRaf !== null) cancelAnimationFrame(moveRaf);
      dragStartRef.current = null;
      setDragging(null);
      setDragHoverTargetKey(null);
    };
    window.addEventListener('mousemove', handleMove);
    window.addEventListener('mouseup', handleUp);
    return () => {
      if (moveRaf !== null) cancelAnimationFrame(moveRaf);
      window.removeEventListener('mousemove', handleMove);
      window.removeEventListener('mouseup', handleUp);
    };
  }, [isDraggingActive]);

  const startDragFromSource = (e: React.MouseEvent, sourceCol: string, sourceNodeKey: string) => {
    e.preventDefault();
    e.stopPropagation();
    const stageEl = stageRef.current;
    const anchorEl = sourceAnchorRefs.current.get(sourceNodeKey);
    if (!stageEl || !anchorEl) return;
    const sRect = stageEl.getBoundingClientRect();
    const aRect = anchorEl.getBoundingClientRect();
    const startX = aRect.left + aRect.width / 2 - sRect.left;
    const startY = aRect.top + aRect.height / 2 - sRect.top;
    dragStartRef.current = { startX, startY };
    setDragging({
      sourceCol,
      sourceNodeKey,
      startX,
      startY,
      curX: e.clientX - sRect.left,
      curY: e.clientY - sRect.top,
    });
  };

  const completeConnectionOnTarget = (targetIdx: number, targetCol: string) => {
    if (dragging) {
      onConnectField(dragging.sourceCol, targetIdx, targetCol);
      setDragging(null);
      setDragHoverTargetKey(null);
      setLockedFocus({ kind: 'target', key: `tgt:${targetIdx}:${targetCol.toLowerCase()}` });
      return;
    }
    if (pendingSourcePick) {
      onConnectField(pendingSourcePick, targetIdx, targetCol);
      setPendingSourcePick(null);
      setLockedFocus({ kind: 'target', key: `tgt:${targetIdx}:${targetCol.toLowerCase()}` });
    }
  };

  const dictOptions = useMemo(
    () =>
      dicts
        .filter((d) => d.dictCode)
        .map((d) => ({
          value: d.dictCode as string,
          label: `${d.dictName} (${d.dictCode})`,
        })),
    [dicts]
  );

  const pendingEmptyTargetInfo = useMemo(() => {
    let count = 0;
    let firstTargetIdx = -1;
    let firstRowIdx = -1;
    effectiveTargetIndices.forEach((tIdx) => {
      const tgt = dsl.targets[tIdx];
      if (!tgt) return;
      (tgt.fieldMappings || []).forEach((fm, rowIdx) => {
        if (!fm.targetCol?.trim()) {
          count += 1;
          if (firstTargetIdx < 0) {
            firstTargetIdx = tIdx;
            firstRowIdx = rowIdx;
          }
        }
      });
    });
    return { count, firstTargetIdx, firstRowIdx };
  }, [effectiveTargetIndices, dsl.targets]);

  const pendingReviewCount = useMemo(() => {
    let count = 0;
    effectiveTargetIndices.forEach((tIdx) => {
      const tgt = dsl.targets[tIdx];
      if (!tgt) return;
      (tgt.fieldMappings || []).forEach((fm) => {
        if (!fm.targetCol?.trim()) return;
        if (fm.reviewStatus === 'PENDING' || fm.reviewStatus === 'AI_DRAFT') {
          count++;
        }
      });
    });
    return count;
  }, [effectiveTargetIndices, dsl.targets]);

  const stats = useMemo(() => {
    let direct = 0;
    let dict = 0;
    let expr = 0;
    let constant = 0;
    let issues = 0;
    allConnections.forEach((c) => {
      if (c.kind === 'DICT') dict++;
      else if (c.kind === 'EXPR') expr++;
      else if (c.kind === 'CONST') constant++;
      else direct++;
      if (c.hasError || c.hasWarning) issues++;
    });
    return { total: allConnections.length, direct, dict, expr, constant, issues };
  }, [allConnections]);

  const buildBezierPath = (x1: number, y1: number, x2: number, y2: number) => {
    const dx = Math.max(56, Math.abs(x2 - x1) * 0.48);
    return `M ${x1} ${y1} C ${x1 + dx} ${y1}, ${x2 - dx} ${y2}, ${x2} ${y2}`;
  };

  return (
    <div className="vfm-root">
      {/* Top Canvas Control Bar */}
      <div className="vfm-toolbar">
        <Space size={8} wrap>
          <Input
            ref={searchInputRef}
            size="small"
            allowClear
            prefix={<Search size={13} color="var(--text-subtle)" />}
            placeholder="搜索源/目标字段、注释、公式或字典 (Ctrl+F)..."
            value={searchKeyword}
            onChange={(e) => setSearchKeyword(e.target.value)}
            style={{ width: 256 }}
          />
          {dsl.targets.length > 1 && (
            <Segmented
              size="small"
              value={scopeMode}
              onChange={(v) => setScopeMode(v as 'current' | 'all')}
              options={[
                { value: 'current', label: '当前目标表' },
                {
                  value: 'all',
                  label: (
                    <span>
                      全部目标表 (<span className="mono">{dsl.targets.length}</span>)
                    </span>
                  ),
                },
              ]}
            />
          )}
          <Segmented
            size="small"
            value={filterMode}
            onChange={(v) => setFilterMode(v as typeof filterMode)}
            options={[
              { value: 'all', label: '全部' },
              { value: 'mapped', label: '已连线' },
              { value: 'unmapped', label: '未连线' },
              { value: 'transform', label: '公式/字典' },
              {
                value: 'pending',
                label:
                  pendingReviewCount > 0 ? (
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 3 }}>
                      <span>待确认</span>
                      <span className="mono" style={{ color: 'var(--status-amber-text)', fontWeight: 600 }}>
                        {pendingReviewCount}
                      </span>
                    </span>
                  ) : (
                    '待确认'
                  ),
              },
              {
                value: 'issues',
                label:
                  stats.issues > 0 ? (
                    <span>
                      告警 (<span className="mono">{stats.issues}</span>)
                    </span>
                  ) : (
                    '告警'
                  ),
              },
            ]}
          />
        </Space>

        <Space size={6} wrap>
          {pendingEmptyTargetInfo.count > 0 && (
            <Tooltip title="连线视图仅展示已指定目标列的字段；点击切回表格视图并定位到空目标列待评估行">
              <button
                type="button"
                onClick={() =>
                  onJumpToTableRow(
                    pendingEmptyTargetInfo.firstTargetIdx,
                    pendingEmptyTargetInfo.firstRowIdx
                  )
                }
                style={{
                  padding: 0,
                  border: 'none',
                  background: 'transparent',
                  cursor: 'pointer',
                  display: 'inline-flex',
                }}
              >
                <StatusPill tone="amber" dot>
                  <span>
                    另有 <span className="mono">{pendingEmptyTargetInfo.count}</span> 条空目标列待评估（切表格处理）
                  </span>
                </StatusPill>
              </button>
            </Tooltip>
          )}
          <Tooltip title="从左侧源字段右侧圆点拖拽到右侧目标字段即可快速连线；或单击源字段「连线」再点目标字段">
            <StatusPill tone={pendingSourcePick ? 'blue' : 'neutral'}>
              <Link2 size={11} strokeWidth={2} />
              <span>
                {pendingSourcePick ? `请选择目标列承接 ${pendingSourcePick}` : '拖拽源锚点到目标列即可连线'}
              </span>
            </StatusPill>
          </Tooltip>
          {pendingSourcePick && (
            <Button size="small" onClick={() => setPendingSourcePick(null)}>
              取消点选
            </Button>
          )}
          {lockedFocus && (
            <Button
              size="small"
              icon={<X size={12} strokeWidth={2} />}
              onClick={() => setLockedFocus(null)}
            >
              退出 X-Ray 聚焦
            </Button>
          )}
          {onAutoMatchCurrentTarget && (
            <Button
              size="small"
              icon={<Sparkles size={12} strokeWidth={1.9} />}
              onClick={onAutoMatchCurrentTarget}
            >
              智能自动连线
            </Button>
          )}
        </Space>
      </div>

      {/* Legend & Live Telemetry Strip */}
      <div className="vfm-legend-bar">
        <Space size={10} wrap>
          <span className="vfm-legend-item">
            <span className="vfm-dot" style={{ background: 'var(--text-subtle)' }} />
            字段映射 <span className="mono">{stats.direct}</span>
          </span>
          <span className="vfm-legend-item">
            <span className="vfm-dot" style={{ background: 'var(--status-blue)' }} />
            字典 <span className="mono">{stats.dict}</span>
          </span>
          <span className="vfm-legend-item">
            <span className="vfm-dot" style={{ background: 'var(--status-violet)' }} />
            公式 <span className="mono">{stats.expr}</span>
          </span>
          <span className="vfm-legend-item">
            <span className="vfm-dot" style={{ background: 'var(--status-amber)' }} />
            常量 <span className="mono">{stats.constant}</span>
          </span>
        </Space>
        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
          悬停任意字段或连线可触发 X-Ray 链路透视 · 单击锁定并快速修改规则
        </span>
      </div>

      {/* Main Three-Column Interactive Visual Stage */}
      <div ref={stageRef} className="vfm-stage">
        {/* SVG Overlay Layer */}
        <svg className="vfm-svg-layer" width={stageSize.w} height={stageSize.h}>
          <defs>
            <marker id="vfm-arrow-neutral" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto">
              <path d="M 0 1.5 L 9 5 L 0 8.5 z" fill="var(--text-subtle)" />
            </marker>
            <marker id="vfm-arrow-dark" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto">
              <path d="M 0 1.5 L 9 5 L 0 8.5 z" fill="var(--brand-primary)" />
            </marker>
            <marker id="vfm-arrow-blue" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto">
              <path d="M 0 1.5 L 9 5 L 0 8.5 z" fill="var(--status-blue)" />
            </marker>
            <marker id="vfm-arrow-violet" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto">
              <path d="M 0 1.5 L 9 5 L 0 8.5 z" fill="var(--status-violet)" />
            </marker>
            <marker id="vfm-arrow-amber" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto">
              <path d="M 0 1.5 L 9 5 L 0 8.5 z" fill="var(--status-amber)" />
            </marker>
            <marker id="vfm-arrow-red" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto">
              <path d="M 0 1.5 L 9 5 L 0 8.5 z" fill="var(--status-red)" />
            </marker>
          </defs>

          {allConnections.map((conn) => {
            const c = coordsMap[conn.id];
            if (!c) return null;
            const isHighlighted = highlightedSets ? highlightedSets.edges.has(conn.id) : false;
            // Cull off-screen clipped paths on wide tables (>30 edges) unless highlighted to keep SVG ultra-fast
            if (allConnections.length > 30 && c.clipped && !isHighlighted) {
              return null;
            }
            const isDimmed = Boolean(highlightedSets && !isHighlighted);
            const stroke = getStrokeColor(conn.kind, conn.hasError, isHighlighted);
            const markerId = conn.hasError
              ? 'url(#vfm-arrow-red)'
              : conn.kind === 'DICT'
                ? 'url(#vfm-arrow-blue)'
                : conn.kind === 'EXPR'
                  ? 'url(#vfm-arrow-violet)'
                  : conn.kind === 'CONST'
                    ? 'url(#vfm-arrow-amber)'
                    : isHighlighted
                      ? 'url(#vfm-arrow-dark)'
                      : 'url(#vfm-arrow-neutral)';
            const d = buildBezierPath(c.x1, c.y1, c.x2, c.y2);

            return (
              <g key={conn.id} style={{ opacity: isDimmed ? 0.14 : c.clipped ? 0.35 : 0.92, transition: 'opacity 0.15s ease' }}>
                {/* Wide invisible hit target */}
                <path
                  d={d}
                  fill="none"
                  stroke="transparent"
                  strokeWidth={14}
                  style={{ cursor: 'pointer', pointerEvents: 'stroke' }}
                  onMouseEnter={() => setHoverFocus({ kind: 'edge', key: conn.id })}
                  onMouseLeave={() => setHoverFocus(null)}
                  onClick={(e) => {
                    e.stopPropagation();
                    setLockedFocus((prev) =>
                      prev?.kind === 'edge' && prev.key === conn.id ? null : { kind: 'edge', key: conn.id }
                    );
                    if (conn.targetIdx !== activeTargetIdx) {
                      onSelectTargetIdx(conn.targetIdx);
                    }
                  }}
                />
                {/* Main curve */}
                <path
                  d={d}
                  fill="none"
                  stroke={stroke}
                  strokeWidth={isHighlighted ? 2.6 : 1.65}
                  strokeDasharray={c.clipped ? '4 4' : undefined}
                  markerEnd={markerId}
                  style={{ pointerEvents: 'none', transition: 'stroke-width 0.15s ease' }}
                />
                {/* X-Ray animated energy pulse when highlighted */}
                {isHighlighted && !c.clipped && (
                  <path
                    d={d}
                    fill="none"
                    stroke="var(--bg-surface)"
                    strokeOpacity={0.65}
                    strokeWidth={1.6}
                    strokeDasharray="6 14"
                    className="vfm-flow-pulse"
                    style={{ pointerEvents: 'none' }}
                  />
                )}
              </g>
            );
          })}

          {/* Live Dragging Preview Curve (updated directly via ref on mousemove) */}
          {dragging && (
            <path
              ref={dragGhostPathRef}
              d={buildBezierPath(dragging.startX, dragging.startY, dragging.curX, dragging.curY)}
              fill="none"
              stroke="var(--status-blue)"
              strokeWidth={2.4}
              strokeDasharray="6 5"
              className="vfm-flow-pulse"
              markerEnd="url(#vfm-arrow-blue)"
            />
          )}
        </svg>

        {/* Interactive Midpoint Badges Layer */}
        <div className="vfm-badges-layer">
          {allConnections.map((conn) => {
            const c = coordsMap[conn.id];
            if (!c || c.clipped) return null;
            const isHighlighted = highlightedSets ? highlightedSets.edges.has(conn.id) : false;
            // Cull off-screen clipped paths on wide tables (>30 edges) unless highlighted to keep SVG ultra-fast
            if (allConnections.length > 30 && c.clipped && !isHighlighted) {
              return null;
            }
            const isDimmed = Boolean(highlightedSets && !isHighlighted);
            // Only show pill badge for non-direct transforms or when highlighted to avoid clutter on huge tables
            const showPill =
              isHighlighted ||
              conn.kind !== 'DIRECT' ||
              conn.hasError ||
              conn.hasWarning ||
              allConnections.length <= 14;
            if (!showPill) return null;

            const mx = (c.x1 + c.x2) / 2;
            const my = (c.y1 + c.y2) / 2;

            return (
              <button
                key={`pill:${conn.id}`}
                type="button"
                className={`vfm-edge-pill is-${conn.hasError ? 'red' : conn.kind.toLowerCase()} ${isHighlighted ? 'is-active' : ''}`}
                style={{
                  left: mx,
                  top: my,
                  opacity: isDimmed ? 0.12 : 1,
                }}
                title={`${conn.sourceLabel} → ${conn.targetTable}.${conn.targetCol}${conn.issueTip ? `（${conn.issueTip}）` : ''}`}
                onMouseEnter={() => setHoverFocus({ kind: 'edge', key: conn.id })}
                onMouseLeave={() => setHoverFocus(null)}
                onClick={(e) => {
                  e.stopPropagation();
                  setLockedFocus((prev) =>
                    prev?.kind === 'edge' && prev.key === conn.id ? null : { kind: 'edge', key: conn.id }
                  );
                  if (conn.targetIdx !== activeTargetIdx) {
                    onSelectTargetIdx(conn.targetIdx);
                  }
                }}
              >
                {conn.hasError && <AlertCircle size={10} strokeWidth={2.2} />}
                {!conn.hasError && conn.hasWarning && <AlertTriangle size={10} strokeWidth={2.2} />}
                <span className="mono">{conn.badgeText}</span>
              </button>
            );
          })}
        </div>

        {/* Left Column: Source Columns */}
        <div
          ref={leftScrollRef}
          className="vfm-pane vfm-pane-left"
          onScroll={scheduleRecomputeLines}
        >
          <div className="vfm-pane-header">
            <Space size={6}>
              <span className="vfm-pane-badge is-source">SRC</span>
              <span style={{ fontWeight: 600 }}>来源端字段</span>
            </Space>
            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
              {srcColumns.length} 列
            </span>
          </div>

          <div className="vfm-pane-body">
            {visibleSourceGroups.length === 0 && !showVirtualExpr && !showVirtualConst && !showVirtualUnassigned ? (
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无匹配的源字段" style={{ margin: '28px 0' }} />
            ) : (
              <>
                {visibleSourceGroups.map((grp) => (
                  <div key={grp.groupLabel} className="vfm-group">
                    <div className="vfm-group-title mono">{grp.groupLabel}</div>
                    {grp.cols.map((col) => {
                      const key = `src:${col.name}`;
                      const outDeg = sourceOutDegree.get(key) || 0;
                      const isHighlighted = highlightedSets ? highlightedSets.sources.has(key) : false;
                      const isDimmed = Boolean(highlightedSets && !isHighlighted);
                      const isPicking = pendingSourcePick === col.name;
                      const displayName =
                        dsl.source.mode === 'SINGLE' && col.name.includes('.')
                          ? col.name.slice(col.name.indexOf('.') + 1)
                          : col.name;

                      return (
                        <div
                          key={key}
                          className={`vfm-field-row is-source ${isHighlighted ? 'is-highlighted' : ''} ${isDimmed ? 'is-dimmed' : ''} ${isPicking ? 'is-picking' : ''}`}
                          onMouseEnter={() => !dragging && setHoverFocus({ kind: 'source', key })}
                          onMouseLeave={() => !dragging && setHoverFocus(null)}
                          onClick={() => {
                            setLockedFocus((prev) =>
                              prev?.kind === 'source' && prev.key === key ? null : { kind: 'source', key }
                            );
                          }}
                        >
                          <div className="vfm-field-main">
                            <div className="vfm-field-title-row">
                              {col.primaryKey && (
                                <Tooltip title="主键列">
                                  <KeyRound size={11} color="var(--status-amber-text)" strokeWidth={2.2} />
                                </Tooltip>
                              )}
                              <span className="mono vfm-field-name" title={col.name}>
                                {displayName}
                              </span>
                              {outDeg > 0 && (
                                <span className="vfm-deg-badge mono" title={`已映射到 ${outDeg} 个目标字段`}>
                                  ×{outDeg}
                                </span>
                              )}
                            </div>
                            {(col.comment || col.nativeType) && (
                              <div className="vfm-field-sub">
                                {col.nativeType && <span className="mono">{col.nativeType}</span>}
                                {col.comment && <span title={col.comment}>{col.comment}</span>}
                              </div>
                            )}
                          </div>

                          <div className="vfm-row-actions">
                            <Tooltip title="点击后选择右侧目标列建立连线">
                              <button
                                type="button"
                                className={`vfm-pick-btn ${isPicking ? 'is-active' : ''}`}
                                onClick={(e) => {
                                  e.stopPropagation();
                                  setPendingSourcePick((prev) => (prev === col.name ? null : col.name));
                                }}
                              >
                                <Link2 size={11} strokeWidth={2} />
                              </button>
                            </Tooltip>
                            <div
                              ref={(el) => {
                                if (el) sourceAnchorRefs.current.set(key, el);
                                else sourceAnchorRefs.current.delete(key);
                              }}
                              className={`vfm-anchor is-right ${outDeg > 0 ? 'is-connected' : ''}`}
                              title="按住拖拽到右侧目标字段即可创建连线"
                              onMouseDown={(e) => startDragFromSource(e, col.name, key)}
                            />
                          </div>
                        </div>
                      );
                    })}
                  </div>
                ))}

                {(showVirtualExpr || showVirtualConst || showVirtualUnassigned) && (
                  <div className="vfm-group">
                    <div className="vfm-group-title">规则 / 常量派生源</div>
                    {showVirtualExpr && (
                      <div
                        className={`vfm-field-row is-source is-virtual ${
                          highlightedSets?.sources.has(VIRTUAL_EXPR_KEY) ? 'is-highlighted' : highlightedSets ? 'is-dimmed' : ''
                        }`}
                        onMouseEnter={() => setHoverFocus({ kind: 'source', key: VIRTUAL_EXPR_KEY })}
                        onMouseLeave={() => setHoverFocus(null)}
                        onClick={() => setLockedFocus({ kind: 'source', key: VIRTUAL_EXPR_KEY })}
                      >
                        <div className="vfm-field-main">
                          <div className="vfm-field-title-row">
                            <StatusPill tone="violet">EXPR</StatusPill>
                            <span className="vfm-field-name">独立公式 / 函数派生</span>
                          </div>
                        </div>
                        <div
                          ref={(el) => {
                            if (el) sourceAnchorRefs.current.set(VIRTUAL_EXPR_KEY, el);
                            else sourceAnchorRefs.current.delete(VIRTUAL_EXPR_KEY);
                          }}
                          className="vfm-anchor is-right is-connected is-violet"
                        />
                      </div>
                    )}
                    {showVirtualConst && (
                      <div
                        className={`vfm-field-row is-source is-virtual ${
                          highlightedSets?.sources.has(VIRTUAL_CONST_KEY) ? 'is-highlighted' : highlightedSets ? 'is-dimmed' : ''
                        }`}
                        onMouseEnter={() => setHoverFocus({ kind: 'source', key: VIRTUAL_CONST_KEY })}
                        onMouseLeave={() => setHoverFocus(null)}
                        onClick={() => setLockedFocus({ kind: 'source', key: VIRTUAL_CONST_KEY })}
                      >
                        <div className="vfm-field-main">
                          <div className="vfm-field-title-row">
                            <StatusPill tone="amber">CONST</StatusPill>
                            <span className="vfm-field-name">固定常量赋值</span>
                          </div>
                        </div>
                        <div
                          ref={(el) => {
                            if (el) sourceAnchorRefs.current.set(VIRTUAL_CONST_KEY, el);
                            else sourceAnchorRefs.current.delete(VIRTUAL_CONST_KEY);
                          }}
                          className="vfm-anchor is-right is-connected is-amber"
                        />
                      </div>
                    )}
                    {showVirtualUnassigned && (
                      <div
                        className={`vfm-field-row is-source is-virtual ${
                          highlightedSets?.sources.has(VIRTUAL_UNASSIGNED_KEY) ? 'is-highlighted' : highlightedSets ? 'is-dimmed' : ''
                        }`}
                        onMouseEnter={() => setHoverFocus({ kind: 'source', key: VIRTUAL_UNASSIGNED_KEY })}
                        onMouseLeave={() => setHoverFocus(null)}
                        onClick={() => setLockedFocus({ kind: 'source', key: VIRTUAL_UNASSIGNED_KEY })}
                      >
                        <div className="vfm-field-main">
                          <div className="vfm-field-title-row">
                            <StatusPill tone="red">待配</StatusPill>
                            <span className="vfm-field-name">未指定来源列</span>
                          </div>
                        </div>
                        <div
                          ref={(el) => {
                            if (el) sourceAnchorRefs.current.set(VIRTUAL_UNASSIGNED_KEY, el);
                            else sourceAnchorRefs.current.delete(VIRTUAL_UNASSIGNED_KEY);
                          }}
                          className="vfm-anchor is-right is-connected is-red"
                        />
                      </div>
                    )}
                  </div>
                )}
              </>
            )}
          </div>
        </div>

        {/* Center Spacer (SVG canvas shows through) */}
        <div
          className="vfm-center-gutter"
          onClick={() => {
            setLockedFocus(null);
            setPendingSourcePick(null);
          }}
        />

        {/* Right Column: Target Table Columns */}
        <div
          ref={rightScrollRef}
          className="vfm-pane vfm-pane-right"
          onScroll={scheduleRecomputeLines}
        >
          <div className="vfm-pane-header">
            <Space size={6}>
              <span className="vfm-pane-badge is-target">TGT</span>
              <span style={{ fontWeight: 600 }}>目标端字段</span>
            </Space>
            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
              {effectiveTargetIndices.length} 张表
            </span>
          </div>

          <div className="vfm-pane-body">
            {visibleTargetGroups.every((g) => g.rows.length === 0) ? (
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无匹配的目标列" style={{ margin: '28px 0' }} />
            ) : (
              visibleTargetGroups.map(({ tIdx, tgt, rows }) => {
                const routeCond = (tgt.routeCondition || '').trim();
                const hasRoute = Boolean(routeCond && routeCond.toLowerCase() !== 'true');
                const tgtComment = tgt.table ? tgtTableCommentMap[tgt.table.toLowerCase()] : undefined;
                return (
                  <div key={`${tIdx}:${tgt.table}`} className="vfm-group">
                    <div
                      className={`vfm-group-title vfm-target-group-head ${tIdx === activeTargetIdx ? 'is-active-target' : ''}`}
                      onClick={() => onSelectTargetIdx(tIdx)}
                      title={tgtComment ? `${tgt.table} · ${tgtComment}` : tgt.table}
                    >
                      <span
                        style={{
                          display: 'inline-flex',
                          alignItems: 'baseline',
                          gap: 6,
                          minWidth: 0,
                          overflow: 'hidden',
                        }}
                      >
                        <span className="mono" style={{ fontWeight: 600, flexShrink: 0 }}>
                          {tgt.table || `目标表#${tIdx + 1}`}
                        </span>
                        {tgtComment && (
                          <span
                            style={{
                              fontSize: 'var(--fs-2xs)',
                              color: 'var(--text-muted)',
                              fontWeight: 400,
                              overflow: 'hidden',
                              textOverflow: 'ellipsis',
                              whiteSpace: 'nowrap',
                            }}
                          >
                            · {tgtComment}
                          </span>
                        )}
                      </span>
                      <Space size={4}>
                        {hasRoute && (
                          <Tooltip title={`条件写入：${routeCond}`}>
                            <StatusPill tone="amber" style={{ padding: '0 5px', fontSize: 'var(--fs-2xs)' }}>
                              路由
                            </StatusPill>
                          </Tooltip>
                        )}
                        {tgt.rowExplode?.enabled && (
                          <StatusPill tone="violet" style={{ padding: '0 5px', fontSize: 'var(--fs-2xs)' }}>
                            拆行
                          </StatusPill>
                        )}
                      </Space>
                    </div>

                    {rows.map(({ colName, meta, targetNodeKey, mappedConns, isRequiredUnmapped }) => {
                      const isHighlighted = highlightedSets ? highlightedSets.targets.has(targetNodeKey) : false;
                      const isDimmed = Boolean(highlightedSets && !isHighlighted);
                      const isDropHover = dragHoverTargetKey === targetNodeKey;
                      const isMapped = mappedConns.length > 0;
                      const primaryConn = mappedConns[0];

                      return (
                        <div
                          key={targetNodeKey}
                          className={`vfm-field-row is-target ${isHighlighted ? 'is-highlighted' : ''} ${isDimmed ? 'is-dimmed' : ''} ${isDropHover ? 'is-drop-hover' : ''} ${isRequiredUnmapped ? 'is-req-gap' : ''} ${pendingSourcePick ? 'is-pick-ready' : ''}`}
                          onMouseEnter={() => {
                            if (dragging) {
                              setDragHoverTargetKey(targetNodeKey);
                            } else {
                              setHoverFocus({ kind: 'target', key: targetNodeKey });
                            }
                          }}
                          onMouseLeave={() => {
                            if (dragging) {
                              setDragHoverTargetKey((prev) => (prev === targetNodeKey ? null : prev));
                            } else {
                              setHoverFocus(null);
                            }
                          }}
                          onMouseUp={() => {
                            if (dragging) {
                              completeConnectionOnTarget(tIdx, colName);
                            }
                          }}
                          onClick={() => {
                            if (pendingSourcePick) {
                              completeConnectionOnTarget(tIdx, colName);
                              return;
                            }
                            setLockedFocus((prev) =>
                              prev?.kind === 'target' && prev.key === targetNodeKey
                                ? null
                                : { kind: 'target', key: targetNodeKey }
                            );
                            if (tIdx !== activeTargetIdx) {
                              onSelectTargetIdx(tIdx);
                            }
                          }}
                        >
                          <div
                            ref={(el) => {
                              if (el) targetAnchorRefs.current.set(targetNodeKey, el);
                              else targetAnchorRefs.current.delete(targetNodeKey);
                            }}
                            className={`vfm-anchor is-left ${isMapped ? 'is-connected' : ''} ${isRequiredUnmapped ? 'is-red' : ''}`}
                          />

                          <div className="vfm-field-main">
                            <div className="vfm-field-title-row">
                              {meta?.primaryKey && (
                                <Tooltip title="目标主键">
                                  <KeyRound size={11} color="var(--status-amber-text)" strokeWidth={2.2} />
                                </Tooltip>
                              )}
                              <span className="mono vfm-field-name" title={colName}>
                                {colName}
                              </span>
                              {isRequiredUnmapped && (
                                <Tooltip title="目标表非空必填列，尚未配置映射">
                                  <StatusPill tone="red" style={{ padding: '0 5px', fontSize: 'var(--fs-2xs)' }}>
                                    必填未连
                                  </StatusPill>
                                </Tooltip>
                              )}
                              {isMapped && primaryConn && (
                                <StatusPill
                                  tone={primaryConn.hasError ? 'red' : getKindTone(primaryConn.kind)}
                                  style={{ padding: '0 5px', fontSize: 'var(--fs-2xs)' }}
                                >
                                  {MODE_LABELS[primaryConn.kind]}
                                </StatusPill>
                              )}
                              {isMapped && primaryConn && (() => {
                                const rev = normalizeFieldReviewStatus(primaryConn.fm.reviewStatus);
                                const rem = (primaryConn.fm.remark || '').trim();
                                if (rev === 'CONFIRMED' && !rem) return null;
                                const tipTitle = (
                                  <div style={{ maxWidth: 260 }}>
                                    <div style={{ fontWeight: 600 }}>
                                      {rev === 'PENDING'
                                        ? '待确认审阅'
                                        : rev === 'AI_DRAFT'
                                          ? 'AI 建议待核对'
                                          : '字段备注'}
                                    </div>
                                    {rem && (
                                      <div
                                        style={{
                                          marginTop: 3,
                                          maxHeight: 220,
                                          overflowY: 'auto',
                                          whiteSpace: 'pre-wrap',
                                          wordBreak: 'break-word',
                                        }}
                                      >
                                        {rem}
                                      </div>
                                    )}
                                    {primaryConn.fm.remarkUpdatedAt && (
                                      <div className="mono" style={{ marginTop: 4, fontSize: 'var(--fs-2xs)', opacity: 0.72 }}>
                                        更新于 {formatReviewTimestamp(primaryConn.fm.remarkUpdatedAt, false)}
                                      </div>
                                    )}
                                  </div>
                                );
                                return (
                                  <Tooltip title={tipTitle}>
                                    <span
                                      className={`fm-review-vfm-badge ${
                                        rev === 'PENDING'
                                          ? 'is-pending'
                                          : rev === 'AI_DRAFT'
                                            ? 'is-aidraft'
                                            : 'is-remarked'
                                      }`}
                                    >
                                      {rev === 'PENDING' ? (
                                        <>
                                          <Flag size={10} strokeWidth={2.2} />
                                          <span>待核</span>
                                        </>
                                      ) : rev === 'AI_DRAFT' ? (
                                        <>
                                          <Sparkles size={10} strokeWidth={2.2} />
                                          <span>AI</span>
                                        </>
                                      ) : (
                                        <MessageSquareText size={10} strokeWidth={2} />
                                      )}
                                    </span>
                                  </Tooltip>
                                );
                              })()}
                            </div>
                            {(meta?.comment || meta?.nativeType) && (
                              <div className="vfm-field-sub">
                                {meta?.nativeType && <span className="mono">{meta.nativeType}</span>}
                                {meta?.comment && <span title={meta.comment}>{meta.comment}</span>}
                              </div>
                            )}
                          </div>
                        </div>
                      );
                    })}
                  </div>
                );
              })
            )}
          </div>
        </div>
      </div>

      {/* Bottom X-Ray Rule Inspector & Quick Edit Bar */}
      {selectedConnection && (
        <div className="vfm-inspector-bar">
          <div className="vfm-inspector-summary">
            <Space size={6} wrap>
              <Crosshair size={14} color="var(--accent-blue)" strokeWidth={2} />
              <span style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                X-Ray 规则透视
              </span>
              <span className="code-inline">{selectedConnection.sourceLabel}</span>
              <ArrowRight size={13} color="var(--text-subtle)" />
              <StatusPill tone={getKindTone(selectedConnection.kind)}>
                {MODE_LABELS[selectedConnection.kind]}
              </StatusPill>
              <ArrowRight size={13} color="var(--text-subtle)" />
              <span className="code-inline" style={{ fontWeight: 600 }}>
                {selectedConnection.targetTable}.{selectedConnection.targetCol}
              </span>
              {selectedConnection.fm.mode === 'EXPR' && selectedConnection.fm.expr && (
                <span className="code-inline" style={{ color: 'var(--status-violet-text)', background: 'var(--status-violet-soft)' }}>
                  {selectedConnection.fm.expr}
                </span>
              )}
              {selectedConnection.issueTip && (
                <StatusPill tone={selectedConnection.hasError ? 'red' : 'amber'}>
                  {selectedConnection.issueTip}
                </StatusPill>
              )}
            </Space>

            <Space size={6} wrap>
              <Select
                size="small"
                style={{ width: 108 }}
                value={selectedConnection.fm.mode === 'TRANSFORM' ? 'DIRECT' : selectedConnection.fm.mode || 'DIRECT'}
                onChange={(val) =>
                  onUpdateFieldMapping(selectedConnection.targetIdx, selectedConnection.rowIdx, {
                    mode: val as FieldMappingSpec['mode'],
                  })
                }
                options={[
                  { value: 'DIRECT', label: '字段映射' },
                  { value: 'DICT', label: '字典翻译' },
                  { value: 'EXPR', label: '公式计算' },
                  { value: 'CONST', label: '固定常量' },
                ]}
              />

              {selectedConnection.fm.mode === 'DICT' && (
                <Select
                  size="small"
                  showSearch
                  allowClear
                  style={{ width: 170 }}
                  placeholder="选择代码字典"
                  value={selectedConnection.fm.dictCode}
                  onChange={(val) =>
                    onUpdateFieldMapping(selectedConnection.targetIdx, selectedConnection.rowIdx, {
                      dictCode: val,
                    })
                  }
                  options={dictOptions}
                />
              )}

              {selectedConnection.fm.mode === 'CONST' && (
                <Input
                  size="small"
                  style={{ width: 150 }}
                  placeholder="常量值"
                  value={selectedConnection.fm.constVal ?? ''}
                  onChange={(e) =>
                    onUpdateFieldMapping(
                      selectedConnection.targetIdx,
                      selectedConnection.rowIdx,
                      {
                        constVal: e.target.value,
                      },
                      { groupKey: `visual-const:${selectedConnection.targetIdx}:${selectedConnection.rowIdx}` }
                    )
                  }
                />
              )}

              <Select
                size="small"
                style={{ width: 102 }}
                value={selectedConnection.fm.onExceedLen || 'ERROR'}
                onChange={(val) =>
                  onUpdateFieldMapping(selectedConnection.targetIdx, selectedConnection.rowIdx, {
                    onExceedLen: val as 'ERROR' | 'TRUNCATE',
                  })
                }
                options={[
                  { value: 'ERROR', label: '超长报错' },
                  { value: 'TRUNCATE', label: '自动截断' },
                ]}
              />

              {onOpenSmartSourcePicker && (
                <Button
                  size="small"
                  type={selectedConnection.fm.mode === 'EXPR' ? 'primary' : 'default'}
                  ghost={selectedConnection.fm.mode === 'EXPR'}
                  icon={
                    selectedConnection.fm.mode === 'EXPR' ? (
                      <Code2 size={12} strokeWidth={1.9} />
                    ) : (
                      <Sparkles size={12} strokeWidth={1.9} />
                    )
                  }
                  onClick={() =>
                    onOpenSmartSourcePicker(selectedConnection.targetIdx, selectedConnection.rowIdx)
                  }
                >
                  {selectedConnection.fm.mode === 'EXPR' ? '编辑公式' : '配置来源'}
                </Button>
              )}

              <Button
                size="small"
                icon={<ExternalLink size={12} strokeWidth={1.9} />}
                onClick={() => onJumpToTableRow(selectedConnection.targetIdx, selectedConnection.rowIdx)}
              >
                表格精编
              </Button>

              <Popconfirm
                title={`断开 ${selectedConnection.targetCol} 的字段映射？`}
                okText="断开"
                cancelText="取消"
                onConfirm={() => {
                  onDeleteFieldMapping(selectedConnection.targetIdx, selectedConnection.rowIdx);
                  setLockedFocus(null);
                }}
              >
                <Button size="small" danger icon={<Unlink size={12} strokeWidth={1.9} />}>
                  断开连线
                </Button>
              </Popconfirm>
            </Space>
          </div>

          {/* Inline Field Review Status & Remark Editor */}
          <div className="fm-review-vfm-bar">
            <span className="fm-review-vfm-bar-label">
              {normalizeFieldReviewStatus(selectedConnection.fm.reviewStatus) === 'PENDING' ? (
                <Flag size={12} strokeWidth={2.1} color="var(--status-amber-text)" />
              ) : normalizeFieldReviewStatus(selectedConnection.fm.reviewStatus) === 'AI_DRAFT' ? (
                <Sparkles size={12} strokeWidth={2.1} color="var(--status-violet-text)" />
              ) : (
                <MessageSquareText size={12} strokeWidth={1.9} color="var(--text-muted)" />
              )}
              <span>审阅批注</span>
            </span>
            <Select
              size="small"
              style={{ width: 96 }}
              value={normalizeFieldReviewStatus(selectedConnection.fm.reviewStatus)}
              onChange={(val) => {
                const nextStatus = val as FieldReviewStatus;
                const trimmed = remarkDraft.trim();
                if (remarkDebounceRef.current !== null) {
                  window.clearTimeout(remarkDebounceRef.current);
                  remarkDebounceRef.current = null;
                }
                onUpdateFieldMapping(selectedConnection.targetIdx, selectedConnection.rowIdx, {
                  reviewStatus: nextStatus,
                  remark: trimmed || undefined,
                  remarkUpdatedAt:
                    trimmed || nextStatus !== 'CONFIRMED' ? nowReviewTimestamp() : undefined,
                });
              }}
              options={[
                ...(normalizeFieldReviewStatus(selectedConnection.fm.reviewStatus) === 'AI_DRAFT'
                  ? [{ value: 'AI_DRAFT', label: 'AI待核' }]
                  : []),
                { value: 'PENDING', label: '待确认' },
                { value: 'CONFIRMED', label: '已确认' },
              ]}
            />
            <Input
              size="small"
              allowClear
              maxLength={500}
              style={{ flex: 1, minWidth: 180, maxWidth: 420 }}
              placeholder="记录映射疑点、临时方案或业务口径说明（失焦或回车保存）..."
              value={remarkDraft}
              onChange={(e) => {
                const val = e.target.value;
                setRemarkDraft(val);
                if (remarkDebounceRef.current !== null) {
                  window.clearTimeout(remarkDebounceRef.current);
                }
                const connSnapshot = selectedConnection;
                remarkDebounceRef.current = window.setTimeout(() => {
                  remarkDebounceRef.current = null;
                  commitRemarkDraft(connSnapshot, val);
                }, 550);
              }}
              onBlur={() => commitRemarkDraft(selectedConnection, remarkDraft)}
              onPressEnter={() => commitRemarkDraft(selectedConnection, remarkDraft)}
            />
            <FieldReviewPopover
              key={`${selectedConnection.targetIdx}:${selectedConnection.rowIdx}:${selectedConnection.targetCol}:${selectedConnection.fm.reviewStatus || ''}:${selectedConnection.fm.remark || ''}`}
              fm={selectedConnection.fm}
              targetColLabel={`${selectedConnection.targetTable}.${selectedConnection.targetCol}`}
              placement="topRight"
              onChange={(patch) => {
                if (remarkDebounceRef.current !== null) {
                  window.clearTimeout(remarkDebounceRef.current);
                  remarkDebounceRef.current = null;
                }
                onUpdateFieldMapping(selectedConnection.targetIdx, selectedConnection.rowIdx, patch);
              }}
            >
              <Button size="small" icon={<MessageSquarePlus size={12} strokeWidth={1.9} />}>
                批注卡
              </Button>
            </FieldReviewPopover>
            {selectedConnection.fm.remarkUpdatedAt && (
              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', flexShrink: 0 }}>
                {formatReviewTimestamp(selectedConnection.fm.remarkUpdatedAt, false)}
              </span>
            )}
          </div>
        </div>
      )}
    </div>
  );
});

export default VisualFieldMapper;
