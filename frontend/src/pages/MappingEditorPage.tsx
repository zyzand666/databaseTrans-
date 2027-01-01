import React, { Suspense, lazy, useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import type { InputRef } from 'antd';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import {
  Alert,
  Button,
  Card,
  Col,
  Drawer,
  Dropdown,
  Empty,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Popover,
  Row,
  Segmented,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  Typography,
  message,
  notification,
} from 'antd';
import '../styles/editor-ux.css';
import {
  Activity,
  AlertCircle,
  AlertTriangle,
  ArrowRight,
  ArrowUpDown,
  Bell,
  Brain,
  CheckCircle2,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  Copy,
  Database,
  Eraser,
  Eye,
  Filter,
  Flag,
  GitMerge,
  GripVertical,
  Hand,
  Hash,
  HelpCircle,
  Loader2,
  Lock,
  PanelLeftClose,
  PanelLeftOpen,
  Pin,
  Play,
  Plus,
  RefreshCw,
  Search,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Trash2,
  Undo2,
  Unlock,
  Users,
  Wrench,
  X,
  Zap,
} from 'lucide-react';
import { api, isVersionConflictError, peekApiCache } from '../api/client';
import type { CollabJobUpdatedEvent, VersionConflictPayload } from '../api/collabApi';
import { useCollabActions, useJobCollabSnapshot } from '../context/CollabContext';
import type {
  ColumnMeta,
  DictGroupVo,
  DryRunResult,
  FieldMappingSpec,
  FieldReviewStatus,
  MappingJobDsl,
  MigBusinessModule,
  MigJobWatermark,
  MigMappingJob,
  MigMappingSnapshot,
  MigProject,
  ProjectMappingMemoryVo,
  RecentDirtySamplesVo,
  ServerLintResult,
  SourceColumnProfile,
  CleanSqlPhase,
  SourceProfileResult,
  TableSequenceConfig,
  TableSequenceEntry,
  TableSummary,
  TargetTableSpec,
  TruncateTargetHit,
  UnionColumnSpec,
  WidenDdlResult,
  EnableIdMappingReq,
  IdMapProviderVo,
} from '../types/migrator';
import EditorTopBar from '../components/editor/EditorTopBar';
import type { ExpressionValidationReport } from '../components/editor/ExpressionEditor';
import FieldMappingGrid, { type FieldMappingGridHandle } from '../components/editor/FieldMappingGrid';
import {
  normalizeFieldReviewStatus,
  PENDING_TARGET_COL_DEFAULT_REMARK,
} from '../components/editor/FieldReviewPopover';
import { nowReviewTimestamp } from '../utils/reviewTime';
import type {
  ExpressionCompletionContextData,
  ExprSourceColumn,
} from '../components/editor/expressionCompletions';
import InlineDictControl from '../components/editor/InlineDictControl';
import InlineSampleCell from '../components/editor/InlineSampleCell';
import type { QuickDictSeedItem } from '../components/editor/QuickDictCreateModal';
import SourceProfileBadge from '../components/editor/SourceProfileBadge';
import SqlClauseInput, { type SqlClauseTableContext } from '../components/editor/SqlClauseInput';
import {
  applyFieldIntent,
  classifyContextVars,
  cleanupManagedContextVarsAfterTargetRemoval,
  detachFieldFromRichIntent,
  syncRouteGuardForTarget,
  type ApplyFieldIntentOptions,
  type SourceIntent,
} from '../components/editor/sourceIntentCodec';

const CollabConflictMergeModal = lazy(() => import('../components/collab/CollabConflictMergeModal'));
const DryRunDrawer = lazy(() => import('../components/editor/DryRunDrawer'));
const EditorImportJobModal = lazy(() => import('../components/editor/EditorImportJobModal'));
const ExpressionEditor = lazy(() => import('../components/editor/ExpressionEditor'));
const FieldRuleTemplatesPopover = lazy(() => import('../components/editor/FieldRuleTemplatesPopover'));
const JsonCodeEditor = lazy(() => import('../components/editor/JsonCodeEditor'));
const PostSqlSection = lazy(() => import('../components/editor/PostSqlSection'));
const QuickDictCreateModal = lazy(() => import('../components/editor/QuickDictCreateModal'));
const RouteConditionInput = lazy(() => import('../components/editor/RouteConditionInput'));
const SmartSourcePicker = lazy(() => import('../components/editor/SmartSourcePicker'));
const SnapshotHistoryDrawer = lazy(() => import('../components/editor/SnapshotHistoryDrawer'));
const SqlCodeEditor = lazy(() => import('../components/editor/SqlCodeEditor'));
const TableSequenceModal = lazy(() => import('../components/workspace/TableSequenceModal'));
const TruncateConfirmModal = lazy(() => import('../components/workspace/TruncateConfirmModal'));
const UnionAlignModal = lazy(() => import('../components/editor/UnionAlignModal'));
const UnmappedSourceDrawer = lazy(() => import('../components/editor/UnmappedSourceDrawer'));
const VisualFieldMapper = lazy(() => import('../components/editor/VisualFieldMapper'));

const EXPR_BUILTIN_IDENTIFIERS = new Set([
  'nil',
  'true',
  'false',
  'string',
  'math',
  'seq',
  '$ctx',
  '$tgt',
]);

interface CachedBatchExprValidation {
  valid: boolean;
  severity: 'ok' | 'warning' | 'error';
  message: string;
  variables: string[];
}

const exprBatchValidationCache = new Map<string, CachedBatchExprValidation>();
const MAX_BATCH_EXPR_CACHE_SIZE = 300;

function getLocalExprValidationCache(
  mode: 'expr' | 'condition',
  expr: string
): CachedBatchExprValidation | undefined {
  const trimmed = (expr || '').trim();
  if (!trimmed) return undefined;
  return exprBatchValidationCache.get(`${mode}::${trimmed}`);
}

function setLocalExprValidationCache(
  mode: 'expr' | 'condition',
  entries: Array<{ expr: string; result: CachedBatchExprValidation }>
) {
  entries.forEach(({ expr, result }) => {
    const trimmed = (expr || '').trim();
    if (!trimmed) return;
    if (exprBatchValidationCache.size >= MAX_BATCH_EXPR_CACHE_SIZE) {
      const firstKey = exprBatchValidationCache.keys().next().value;
      if (firstKey !== undefined) exprBatchValidationCache.delete(firstKey);
    }
    exprBatchValidationCache.set(`${mode}::${trimmed}`, result);
  });
}

function findUnknownExprVariables(
  variables: string[],
  data: ExpressionCompletionContextData
): string[] {
  if (!variables || variables.length === 0) return [];
  if (data.sourceColumns.length === 0) return [];

  const known = new Set<string>();
  EXPR_BUILTIN_IDENTIFIERS.forEach((b) => known.add(b.toLowerCase()));

  for (const col of data.sourceColumns) {
    known.add(col.name.toLowerCase());
    const dotIdx = col.name.indexOf('.');
    if (dotIdx > 0) {
      known.add(col.name.slice(0, dotIdx).toLowerCase());
      known.add(col.name.slice(dotIdx + 1).toLowerCase());
    }
  }
  if (data.explodeItemAlias) {
    known.add(data.explodeItemAlias.toLowerCase());
  }
  const declaredCtxPrefixes: string[] = [];
  for (const cv of data.contextVars || []) {
    if (cv.name) {
      const base = `$ctx.${cv.name}`.toLowerCase();
      known.add(base);
      declaredCtxPrefixes.push(`${base}.`);
    }
  }
  for (const tc of data.targetColumns || []) {
    if (tc.name) {
      known.add(`$tgt.${tc.name}`.toLowerCase());
    }
  }

  const unknown: string[] = [];
  for (const v of variables) {
    const low = v.toLowerCase();
    if (known.has(low)) continue;
    if (declaredCtxPrefixes.some((p) => low.startsWith(p))) continue;
    if (low === '$tgt' || low.startsWith('$tgt.')) continue;
    if (low.startsWith('string.') || low.startsWith('math.') || low.startsWith('seq.')) continue;
    unknown.push(v);
  }
  return unknown;
}

const DRY_RUN_SAMPLE_OPTIONS = [20, 50, 100, 200] as const;
const DRY_RUN_SAMPLE_SIZE_STORAGE_KEY = 'db_migrator_dryrun_sample_size';

function buildSourceMetaSig(src?: MappingJobDsl['source']): string {
  if (!src) return '';
  return JSON.stringify({
    mode: src.mode || 'SINGLE',
    base: src.baseTable ? [src.baseTable.schema || '', src.baseTable.table || '', src.baseTable.alias || ''] : null,
    joins: (src.joins || []).map((j) => [j.schema || '', j.table || '', j.alias || '']),
    unions: (src.unionSources || []).map((u) => [u.schema || '', u.table || '']),
    unionCols: (src.unionColumns || []).map((c) => [c.outputAlias || '', c.canonicalType || '']),
    sql: src.mode === 'CUSTOM_SQL' ? src.customSql || '' : '',
  });
}

function buildTargetsMetaSig(targets?: TargetTableSpec[]): string {
  if (!targets) return '';
  return JSON.stringify(targets.map((t) => [t.schema || '', t.table || '']));
}
import {
  buildDictLookupMap,
  computeTargetTableInlineSamples,
} from '../components/editor/inlineSampleEval';
import { applyAllSafeQuickFixes, getQuickFixForIssue } from '../components/editor/quickFixEngine';
import {
  validateMappingDsl,
  type IssueLocation,
  type MappingValidationIssue,
  type MappingValidationSummary,
} from '../components/editor/mappingValidator';
import { StatusPill, type PillTone } from '../components/ui/GeistUI';
import { ModeSelectionGuideModalTrigger } from '../components/ui/ModeSelectionGuide';
import { ContextVarGuideModalTrigger } from '../components/ui/ContextVarGuide';
import {
  buildColumnSelectOptions,
  buildGroupedTargetColumnOptions,
  buildTableSelectOptions,
  createTableLabelRender,
  filterDualOption,
  formatColumnType,
  renderDualOption,
  type DualSelectOption,
} from '../components/ui/MetaSelectOptions';
import { copyTextToClipboard } from '../utils/clipboard';
import type { ParsedJobBundle } from '../utils/jobPortability';

function tableSummariesEqual(a: TableSummary[], b: TableSummary[]) {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    if (
      a[i].tableName !== b[i].tableName ||
      a[i].comment !== b[i].comment ||
      a[i].estimatedRows !== b[i].estimatedRows
    ) {
      return false;
    }
  }
  return true;
}

interface SourceColItem {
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

function mergeSrcColumnsWithExisting(
  columnNames: string[],
  existing: SourceColItem[]
): SourceColItem[] {
  const existingByLower = new Map<string, SourceColItem>();
  for (const col of existing) {
    const key = (col.name || '').trim().toLowerCase();
    if (key && !existingByLower.has(key)) {
      existingByLower.set(key, col);
    }
  }
  return columnNames.map((cn) => {
    const prev = existingByLower.get(cn.trim().toLowerCase());
    return prev ? { ...prev, name: cn } : { name: cn };
  });
}

interface LocalDraftRecord {
  dslText: string;
  savedAt: number;
  baseVersion?: number;
}

const AUTOSAVE_PREF_KEY = 'db_migrator_autosave_enabled';
const SOURCE_PANEL_COLLAPSED_KEY = 'db_migrator_editor_source_panel_collapsed';
const AUTOSAVE_DEBOUNCE_MS = 3000;
const AUTOSAVE_MAX_WAIT_MS = 30000;
const MAX_UNDO_HISTORY = 30;
const ROW_UID_SYM = Symbol('fieldMappingRowUid');

let globalRowUidSeq = 1;

function getRowUid(fm: FieldMappingSpec): string {
  const rec = fm as unknown as Record<symbol, string | undefined>;
  if (!rec[ROW_UID_SYM]) {
    rec[ROW_UID_SYM] = `fm_${globalRowUidSeq++}`;
  }
  return rec[ROW_UID_SYM]!;
}

function attachRowUid<T extends object>(obj: T, uid: string): T {
  (obj as unknown as Record<symbol, string>)[ROW_UID_SYM] = uid;
  return obj;
}

/** Deep-clone plain DSL objects/arrays while preserving non-enumerable Symbol row UIDs (invisible to JSON.stringify). */
function clonePreservingUids<T>(val: T): T {
  if (val === null || typeof val !== 'object') return val;
  if (Array.isArray(val)) {
    return val.map((item) => clonePreservingUids(item)) as unknown as T;
  }
  const out: Record<string, unknown> = {};
  const src = val as Record<string, unknown>;
  for (const key of Object.keys(src)) {
    out[key] = clonePreservingUids(src[key]);
  }
  const symUid = (val as unknown as Record<symbol, string | undefined>)[ROW_UID_SYM];
  if (symUid) {
    (out as unknown as Record<symbol, string>)[ROW_UID_SYM] = symUid;
  }
  return out as T;
}

function computeLiveMappingTopology(dsl: MappingJobDsl | null): { label: string; tone: PillTone } {
  if (!dsl) return { label: '单表迁移', tone: 'neutral' };
  const mode = dsl.source?.mode || 'SINGLE';
  const multiSource =
    (mode === 'JOIN' && (dsl.source.joins?.length || 0) > 0) ||
    (mode === 'UNION' && (dsl.source.unionSources?.length || 0) > 1);
  const multiTarget = (dsl.targets?.length || 0) > 1;
  if (multiSource && multiTarget) return { label: '合表并拆分 (M:N)', tone: 'amber' };
  if (multiSource) return { label: '多表合并 (N:1)', tone: 'violet' };
  if (multiTarget) return { label: '一表拆分 (1:N)', tone: 'blue' };
  return { label: '单表迁移 (1:1)', tone: 'neutral' };
}

function buildAutoChangeNote(dsl: MappingJobDsl): string {
  const tgtCount = dsl.targets?.length || 0;
  const fieldCount = (dsl.targets || []).reduce((acc, t) => acc + (t.fieldMappings?.length || 0), 0);
  const mode = dsl.source?.mode || 'SINGLE';
  return `更新映射配置（${mode} · ${tgtCount} 目标表 / ${fieldCount} 字段）`;
}

interface ExprValidationEntry {
  severity: 'error' | 'warning';
  message: string;
  scopeLabel: string;
  title: string;
  location: IssueLocation;
}

type FieldFilterStatus = 'all' | 'issues' | 'unmapped' | 'formula_dict' | 'pending' | 'remarked';
type FieldSortMode = 'default' | 'issues_first' | 'unmapped_first' | 'pending_first' | 'target_asc';

function normalizeJsonForCompare(text: string): string {
  try {
    return JSON.stringify(JSON.parse(text));
  } catch {
    return text.trim();
  }
}

const DRAFT_STORAGE_PREFIX = 'db_migrator_mapping_draft_';
const MAX_LOCAL_DRAFTS = 10;

function draftStorageKey(id: string) {
  return `${DRAFT_STORAGE_PREFIX}${id}`;
}

function pruneOldLocalDrafts(keepKey: string) {
  try {
    const entries: Array<{ key: string; savedAt: number }> = [];
    for (let i = 0; i < window.localStorage.length; i++) {
      const k = window.localStorage.key(i);
      if (!k || !k.startsWith(DRAFT_STORAGE_PREFIX)) continue;
      if (k === keepKey) continue;
      let ts = 0;
      try {
        const parsed = JSON.parse(window.localStorage.getItem(k) || '{}') as Partial<LocalDraftRecord>;
        ts = typeof parsed.savedAt === 'number' ? parsed.savedAt : 0;
      } catch {
        ts = 0;
      }
      entries.push({ key: k, savedAt: ts });
    }
    if (entries.length >= MAX_LOCAL_DRAFTS) {
      entries.sort((a, b) => a.savedAt - b.savedAt);
      const dropCount = entries.length - MAX_LOCAL_DRAFTS + 1;
      for (let i = 0; i < dropCount; i++) {
        window.localStorage.removeItem(entries[i].key);
      }
    }
  } catch {
    // ignore
  }
}

function readLocalDraft(id: string): LocalDraftRecord | null {
  try {
    const raw = window.localStorage.getItem(draftStorageKey(id));
    if (!raw) return null;
    const parsed = JSON.parse(raw) as LocalDraftRecord;
    return parsed && typeof parsed.dslText === 'string' ? parsed : null;
  } catch {
    return null;
  }
}

function writeLocalDraft(id: string, dslText: string, baseVersion?: number) {
  try {
    const key = draftStorageKey(id);
    // Compact JSON string for storage efficiency (~45% smaller than indent=2)
    let compactText = dslText;
    try {
      compactText = JSON.stringify(JSON.parse(dslText));
    } catch {
      // keep raw text if invalid JSON while user is typing in JSON tab
    }
    const rec: LocalDraftRecord = { dslText: compactText, savedAt: Date.now(), baseVersion };
    try {
      window.localStorage.setItem(key, JSON.stringify(rec));
    } catch {
      pruneOldLocalDrafts(key);
      window.localStorage.setItem(key, JSON.stringify(rec));
    }
    pruneOldLocalDrafts(key);
  } catch {
    // ignore quota errors
  }
}

function clearLocalDraft(id: string) {
  try {
    window.localStorage.removeItem(draftStorageKey(id));
  } catch {
    // ignore
  }
}

function formatClockTime(ts?: number): string {
  const d = ts ? new Date(ts) : new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/**
 * Safely cascade-renames a source table alias (`oldAlias.COL` -> `newAlias.COL`) across all DSL references.
 * Returns number of updated references.
 */
function cascadeRenameSourceAlias(dsl: MappingJobDsl, oldAliasRaw: string, newAliasRaw: string): number {
  const oldAlias = oldAliasRaw.trim();
  const newAlias = newAliasRaw.trim();
  if (!oldAlias || !newAlias || oldAlias === newAlias || !/^[A-Za-z_][A-Za-z0-9_]*$/.test(newAlias)) {
    return 0;
  }
  const escapedOld = oldAlias.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const dotPrefixRe = new RegExp(`(?<![A-Za-z0-9_$])${escapedOld}\\.`, 'g');
  let hits = 0;

  const rewriteText = (s?: string): string | undefined => {
    if (!s || !s.includes('.')) return s;
    let count = 0;
    const next = s.replace(dotPrefixRe, () => {
      count += 1;
      return `${newAlias}.`;
    });
    hits += count;
    return next;
  };

  if (dsl.source.whereClause) {
    dsl.source.whereClause = rewriteText(dsl.source.whereClause);
  }
  (dsl.source.joins || []).forEach((j) => {
    if (j.on) j.on = rewriteText(j.on) || j.on;
  });
  (dsl.contextVars || []).forEach((cv) => {
    if (cv.expr) cv.expr = rewriteText(cv.expr) || cv.expr;
  });
  if (dsl.idMappingOutput?.enabled) {
    dsl.idMappingOutput.oldKeyExpr = rewriteText(dsl.idMappingOutput.oldKeyExpr) || '';
    dsl.idMappingOutput.newKeyExpr = rewriteText(dsl.idMappingOutput.newKeyExpr) || '';
  }
  (dsl.targets || []).forEach((t) => {
    if (t.routeCondition) t.routeCondition = rewriteText(t.routeCondition);
    if (t.rowExplode?.sourceCols?.length) {
      t.rowExplode.sourceCols = t.rowExplode.sourceCols.map((sc) => rewriteText(sc) || sc);
    }
    (t.fieldMappings || []).forEach((fm) => {
      if (fm.sourceCol) fm.sourceCol = rewriteText(fm.sourceCol);
      if (fm.expr) fm.expr = rewriteText(fm.expr);
    });
  });
  return hits;
}

/** Suggests 1-3 likely JOIN ON conditions between earlier aliases and the target join alias */
function suggestJoinOnConditions(
  dsl: MappingJobDsl,
  joinIdx: number,
  srcColumns: SourceColItem[]
): string[] {
  const joinSpec = dsl.source.joins?.[joinIdx];
  const joinAlias = (joinSpec?.alias || '').trim();
  if (!joinAlias || !joinSpec?.table) return [];

  const leftAliases = [
    (dsl.source.baseTable?.alias || 't0').trim(),
    ...(dsl.source.joins || [])
      .slice(0, joinIdx)
      .map((j) => (j.alias || '').trim()),
  ].filter(Boolean);

  const rightCols = srcColumns
    .filter((c) => c.name.toLowerCase().startsWith(`${joinAlias.toLowerCase()}.`))
    .map((c) => ({ ...c, bare: c.name.slice(joinAlias.length + 1) }));
  if (rightCols.length === 0) return [];

  const leftCols = srcColumns
    .filter((c) => leftAliases.some((a) => c.name.toLowerCase().startsWith(`${a.toLowerCase()}.`)))
    .map((c) => {
      const dot = c.name.indexOf('.');
      return { ...c, alias: c.name.slice(0, dot), bare: c.name.slice(dot + 1) };
    });
  if (leftCols.length === 0) return [];

  const rightByBare = new Map<string, typeof rightCols[number]>();
  rightCols.forEach((rc) => rightByBare.set(rc.bare.toLowerCase(), rc));
  const rightPk = rightCols.find((rc) => rc.primaryKey) || rightByBare.get('id');

  const scored: Array<{ expr: string; score: number }> = [];
  const seen = new Set<string>();
  const addCandidate = (expr: string, score: number) => {
    const k = expr.toLowerCase();
    if (seen.has(k)) return;
    seen.add(k);
    scored.push({ expr, score });
  };

  const joinTableStem = joinSpec.table
    .replace(/^(t_|tb_|tbl_|sys_|biz_|ods_|dwd_)/i, '')
    .toLowerCase();

  for (const lc of leftCols) {
    const lBare = lc.bare.toLowerCase();
    // 1. Exact same ID / CODE / NO / KEY column name
    const exactRight = rightByBare.get(lBare);
    if (exactRight && (/(^|_)id$|code$|_no$|_key$|uuid$/i.test(lBare) || exactRight.primaryKey || lc.primaryKey)) {
      addCandidate(
        `${lc.alias}.${lc.bare} = ${joinAlias}.${exactRight.bare}`,
        (exactRight.primaryKey ? 95 : 85) + (lBare === 'id' ? -15 : 5)
      );
    }
    // 2. FK pattern: left.<table>_id = right.id
    if (rightPk && joinTableStem && (lBare === `${joinTableStem}_id` || lBare === `${joinTableStem}id`)) {
      addCandidate(`${lc.alias}.${lc.bare} = ${joinAlias}.${rightPk.bare}`, 100);
    }
    // 3. Reverse FK: left.id = right.<baseTable>_id
    if (lc.primaryKey && dsl.source.baseTable?.table) {
      const baseStem = dsl.source.baseTable.table
        .replace(/^(t_|tb_|tbl_|sys_|biz_|ods_|dwd_)/i, '')
        .toLowerCase();
      const fkRight = rightByBare.get(`${baseStem}_id`) || rightByBare.get(`${baseStem}id`);
      if (fkRight) {
        addCandidate(`${lc.alias}.${lc.bare} = ${joinAlias}.${fkRight.bare}`, 98);
      }
    }
  }

  return scored
    .sort((a, b) => b.score - a.score)
    .slice(0, 3)
    .map((s) => s.expr);
}

function recommendAutoShardCount(estimatedRows: number | null | undefined, maxCap: number): number {
  const cap = Math.max(1, maxCap || 6);
  if (estimatedRows == null || estimatedRows < 0) return Math.min(4, cap);
  if (estimatedRows < 10_000) return 1;
  if (estimatedRows < 50_000) return Math.min(2, cap);
  if (estimatedRows < 200_000) return Math.min(4, cap);
  if (estimatedRows < 1_000_000) return Math.min(8, cap);
  if (estimatedRows < 5_000_000) return Math.min(12, cap);
  return Math.min(16, cap);
}

function normalizeJobDsl(raw: MappingJobDsl): MappingJobDsl {
  const next = { ...raw };
  if (!next.contextVars) next.contextVars = [];
  if (!next.dependsOn) next.dependsOn = [];
  if (!next.source.splitConfig) next.source.splitConfig = { strategy: 'AUTO', shardCount: 0 };
  if (!next.runtimePolicy) {
    next.runtimePolicy = { maxDirtyRows: 10000, maxDirtyRatio: 0.05, stripNul: true, parallelShards: 0, fetchSize: 0 };
  }
  if (Array.isArray(next.targets)) {
    next.targets = next.targets.map((t) => ({
      ...t,
      postSqls: Array.isArray(t.postSqls) ? t.postSqls : [],
      fieldMappings: Array.isArray(t.fieldMappings)
        ? t.fieldMappings.map((fm) => ({
            ...fm,
            targetCol: fm.targetCol ?? '',
          }))
        : [],
    }));
  }
  return next;
}

function stripAliasPrefix(col?: string): string | undefined {
  if (!col) return col;
  const trimmed = col.trim();
  const dot = trimmed.indexOf('.');
  if (dot > 0 && dot < trimmed.length - 1) {
    return trimmed.slice(dot + 1);
  }
  return trimmed;
}

function stripAliasesFromExpr(expr: string, aliases: string[]): string {
  if (!expr || aliases.length === 0) return expr;
  const uniqueAliases = Array.from(
    new Set(aliases.map((a) => a.trim()).filter((a) => /^[A-Za-z_][A-Za-z0-9_]*$/.test(a)))
  );
  if (uniqueAliases.length === 0) return expr;
  const escaped = uniqueAliases.map((a) => a.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|');
  const re = new RegExp(`(?<![A-Za-z0-9_$.])(?:${escaped})\\.`, 'gi');

  // Preserve single- and double-quoted string literals untouched
  let out = '';
  let i = 0;
  let chunkStart = 0;
  while (i < expr.length) {
    const ch = expr[i];
    if (ch === "'" || ch === '"') {
      if (i > chunkStart) {
        out += expr.slice(chunkStart, i).replace(re, '');
      }
      const quote = ch;
      let j = i + 1;
      while (j < expr.length) {
        if (expr[j] === '\\' && j + 1 < expr.length) {
          j += 2;
          continue;
        }
        if (expr[j] === quote) {
          j += 1;
          break;
        }
        j += 1;
      }
      out += expr.slice(i, j);
      i = j;
      chunkStart = j;
    } else {
      i += 1;
    }
  }
  if (chunkStart < expr.length) {
    out += expr.slice(chunkStart).replace(re, '');
  }
  return out;
}

function collectSourceAliases(source?: MappingJobDsl['source']): string[] {
  const list: string[] = ['t0', 's'];
  if (source?.baseTable?.alias?.trim()) {
    list.push(source.baseTable.alias.trim());
  }
  (source?.joins || []).forEach((j) => {
    if (j.alias?.trim()) list.push(j.alias.trim());
  });
  return list;
}

/**
 * Strip table alias prefixes (e.g. t0.COL -> COL) for flat-output modes (UNION / CUSTOM_SQL).
 * Returns the number of rewritten source column / expression references.
 */
function normalizeFlatSourceRefs(d: MappingJobDsl, prevAliases: string[]): number {
  let count = 0;
  (d.targets || []).forEach((tgt) => {
    (tgt.fieldMappings || []).forEach((fm) => {
      if (fm.sourceCol && fm.sourceCol.includes('.')) {
        const stripped = stripAliasPrefix(fm.sourceCol);
        if (stripped && stripped !== fm.sourceCol) {
          fm.sourceCol = stripped;
          count += 1;
        }
      }
      if (fm.mode === 'EXPR' && fm.expr) {
        const nextExpr = stripAliasesFromExpr(fm.expr, prevAliases);
        if (nextExpr !== fm.expr) {
          fm.expr = nextExpr;
          count += 1;
        }
      }
    });
    if (tgt.rowExplode?.sourceCols?.length) {
      tgt.rowExplode.sourceCols = tgt.rowExplode.sourceCols.map((sc) => {
        if (sc && sc.includes('.')) {
          const stripped = stripAliasPrefix(sc);
          if (stripped && stripped !== sc) {
            count += 1;
            return stripped;
          }
        }
        return sc;
      });
    }
    if (tgt.routeCondition) {
      const nextRc = stripAliasesFromExpr(tgt.routeCondition, prevAliases);
      if (nextRc !== tgt.routeCondition) {
        tgt.routeCondition = nextRc;
        count += 1;
      }
    }
  });
  (d.contextVars || []).forEach((cv) => {
    if (cv.expr) {
      const nextExpr = stripAliasesFromExpr(cv.expr, prevAliases);
      if (nextExpr !== cv.expr) {
        cv.expr = nextExpr;
        count += 1;
      }
    }
  });
  return count;
}

/**
 * Prefix bare source column names (e.g. COL -> t0.COL) when switching from UNION / CUSTOM_SQL back to SINGLE / JOIN.
 */
function prefixAliasedSourceRefs(d: MappingJobDsl, baseAlias: string): number {
  const safeAlias = baseAlias.trim() || 't0';
  let count = 0;
  (d.targets || []).forEach((tgt) => {
    (tgt.fieldMappings || []).forEach((fm) => {
      const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT').toUpperCase();
      if ((mode === 'DIRECT' || mode === 'DICT') && fm.sourceCol?.trim() && !fm.sourceCol.includes('.')) {
        fm.sourceCol = `${safeAlias}.${fm.sourceCol.trim()}`;
        count += 1;
      }
    });
    if (tgt.rowExplode?.sourceCols?.length) {
      tgt.rowExplode.sourceCols = tgt.rowExplode.sourceCols.map((sc) => {
        if (sc?.trim() && !sc.includes('.')) {
          count += 1;
          return `${safeAlias}.${sc.trim()}`;
        }
        return sc;
      });
    }
  });
  return count;
}

const { Text } = Typography;

const TRANSFORM_OPTIONS: Array<{ value: string; label: string; shortLabel: string }> = [
  { value: 'NULL_TO_DEFAULT', label: '空值按类型兜底 (空格/0/日期)', shortLabel: '空值兜底' },
  { value: 'NULL_TO_SPACE', label: '空值/空串转空格 (适配Oracle/达梦)', shortLabel: '空值转空格' },
  { value: 'NULL_TO_ZERO', label: '空值/空串转数字 0', shortLabel: '空值转0' },
  { value: 'NULL_TO_EMPTY', label: 'NULL 转空串', shortLabel: 'NULL转空串' },
  { value: 'EMPTY_TO_NULL', label: '空串转 NULL', shortLabel: '空串转NULL' },
  { value: 'FORMAT_DATE(yyyy-MM-dd)', label: '日期转 yyyy-MM-dd (10位)', shortLabel: 'yyyy-MM-dd' },
  { value: 'FORMAT_DATE(yyyyMMdd)', label: '日期转 yyyyMMdd (8位)', shortLabel: 'yyyyMMdd' },
  { value: 'FORMAT_DATE(yyyy-MM-dd HH:mm:ss)', label: '日期转 yyyy-MM-dd HH:mm:ss (19位)', shortLabel: 'yyyy-MM-dd HH:mm:ss' },
  { value: 'FORMAT_DATE(yyyyMMddHHmmss)', label: '日期转 yyyyMMddHHmmss (14位)', shortLabel: 'yyyyMMddHHmmss' },
  { value: 'FORMAT_DATE(yyyy/MM/dd)', label: '日期转 yyyy/MM/dd (10位)', shortLabel: 'yyyy/MM/dd' },
  { value: 'FORMAT_DATE(HH:mm:ss)', label: '时间转 HH:mm:ss (8位)', shortLabel: 'HH:mm:ss' },
  { value: 'TRIM', label: '去首尾空格 (TRIM)', shortLabel: 'TRIM' },
  { value: 'UPPER', label: '转大写 (UPPER)', shortLabel: 'UPPER' },
  { value: 'LOWER', label: '转小写 (LOWER)', shortLabel: 'LOWER' },
  { value: 'STRIP_NUL', label: '去空字符 (STRIP_NUL)', shortLabel: '去NUL' },
  { value: 'REMOVE_NEWLINE', label: '去除换行符 (REMOVE_NEWLINE)', shortLabel: '去换行' },
  { value: 'TO_INT', label: '转为整数 (TO_INT)', shortLabel: '转整数' },
  { value: 'TO_LONG', label: '转为长整数 (TO_LONG)', shortLabel: '转长整' },
  { value: 'TO_DECIMAL(2)', label: '保留 2 位小数 (TO_DECIMAL(2))', shortLabel: '2位小数' },
  { value: 'TO_DECIMAL(4)', label: '保留 4 位小数 (TO_DECIMAL(4))', shortLabel: '4位小数' },
  { value: 'STRIP_TRAILING_ZERO', label: '去除数值尾零 (100.00→100)', shortLabel: '去尾零' },
  { value: 'ZERO_TO_NULL', label: '数字 0 转 NULL', shortLabel: '0转NULL' },
  { value: 'YUAN_TO_FEN', label: '金额元转分', shortLabel: '元转分' },
  { value: 'FEN_TO_YUAN', label: '金额分转元', shortLabel: '分转元' },
  { value: 'MASK_PHONE', label: '手机号脱敏', shortLabel: '手机脱敏' },
  { value: 'MASK_IDCARD', label: '身份证脱敏', shortLabel: '身份证脱敏' },
];

const NULL_FALLBACK_TRANSFORMS = new Set([
  'NULL_TO_DEFAULT',
  'NULL_TO_SPACE',
  'NULL_TO_ZERO',
  'NULL_TO_EMPTY',
]);

function defaultTransformsForTargetCol(col?: ColumnMeta): string[] {
  if (col && col.nullable === false && !col.primaryKey) {
    return ['NULL_TO_DEFAULT'];
  }
  return [];
}

const TRANSFORM_LABEL_MAP = new Map(TRANSFORM_OPTIONS.map((t) => [t.value, t.label]));
const TRANSFORM_SHORT_LABEL_MAP = new Map(TRANSFORM_OPTIONS.map((t) => [t.value, t.shortLabel]));

const FIELD_MODE_LABELS: Record<string, string> = {
  DIRECT: '字段映射',
  TRANSFORM: '字段映射',
  DICT: '字典翻译',
  EXPR: '公式计算',
  CONST: '固定常量',
};

const FIELD_MODE_OPTIONS: DualSelectOption[] = [
  {
    value: 'DIRECT',
    label: '字段映射',
    comment: '直接取老表某列的值；右侧留空即原样写入，选了清洗规则自动清洗',
    plainFont: true,
    searchText: 'direct 字段映射 源字段 清洗 原样写入 原样复制',
  },
  {
    value: 'DICT',
    label: '字典翻译',
    comment: '取老表某列的值，按「字典码表」翻译成新编码（如 0/1 转 Y/N）',
    plainFont: true,
    searchText: 'dict 字典翻译 码表 编码映射',
  },
  {
    value: 'EXPR',
    label: '公式计算',
    comment: '用公式拼接字段、计算或取当前时间（如 concat()、now()）',
    plainFont: true,
    searchText: 'expr 公式计算 自定义公式 表达式 拼接 计算',
  },
  {
    value: 'CONST',
    label: '固定常量',
    comment: '不读老表，所有迁入记录统一写入指定的固定值',
    plainFont: true,
    searchText: 'const 固定常量 默认值',
  },
];

const PK_STRATEGY_OPTIONS: DualSelectOption[] = [
  {
    value: 'KEEP_SOURCE',
    label: '沿用老表 ID',
    comment: '直接保留老表主键值，迁完后自动同步新库自增序号',
    plainFont: true,
    searchText: 'keep_source 沿用老表 id 同步自增',
  },
  {
    value: 'ALLOC_AUTO_INC',
    label: '重新生成自增 ID',
    comment: '由系统为每条记录分配全新递增主键，避免主键冲突',
    plainFont: true,
    searchText: 'alloc_auto_inc 重新生成 自增',
  },
  {
    value: 'EXPR',
    label: '按公式自定义',
    comment: '由下方主键列的自定义公式或临时变量决定新主键值',
    plainFont: true,
    searchText: 'expr 公式 自定义 主键',
  },
];

const PRE_CLEAN_OPTIONS: DualSelectOption[] = [
  {
    value: 'NONE',
    label: '保留原数据并追加',
    comment: '不删除新表已有记录，直接将本次数据追加写入',
    plainFont: true,
    searchText: 'none 保留原数据 追加',
  },
  {
    value: 'TRUNCATE',
    label: '先清空目标表',
    comment: '每次执行前先清空（TRUNCATE）新表，执行前需二次强确认',
    plainFont: true,
    searchText: 'truncate 先清空 目标表 重跑',
  },
];

const WRITE_MODE_OPTIONS: DualSelectOption[] = [
  {
    value: 'AUTO',
    label: '自动最优写入',
    comment: 'openGauss 走原生 COPY 通道，达梦/其他走批量 JDBC INSERT',
    plainFont: true,
    searchText: 'auto 自动最优 copy jdbc',
  },
  {
    value: 'UPSERT',
    label: '主键冲突覆盖 (UPSERT)',
    comment: '达梦 MERGE INTO / openGauss ON CONFLICT DO UPDATE，适合增量追平与幂等重跑',
    plainFont: true,
    searchText: 'upsert merge on conflict 主键冲突 覆盖 更新 增量',
  },
  {
    value: 'SKIP_DUPLICATE',
    label: '主键冲突跳过 (SKIP)',
    comment: '主键已存在时静默跳过且不计入脏数据，仅插入新记录',
    plainFont: true,
    searchText: 'skip_duplicate 跳过 重复 去重 幂等',
  },
  {
    value: 'COPY',
    label: '原生高速通道 (COPY)',
    comment: '强制使用 openGauss COPY FROM STDIN（含二分脏数据隔离）',
    plainFont: true,
    searchText: 'copy 高速 原生 通道 opengauss',
  },
  {
    value: 'JDBC_BATCH',
    label: '标准 JDBC 批量写入',
    comment: '使用 PreparedStatement 批量 INSERT + SAVEPOINT 单行隔离',
    plainFont: true,
    searchText: 'jdbc_batch 批量 insert',
  },
];

const PK_STRATEGY_SHORT_LABELS: Record<string, string> = {
  KEEP_SOURCE: '沿用老ID',
  ALLOC_AUTO_INC: '重生成自增',
  EXPR: '公式自定义',
};

const WRITE_MODE_SHORT_LABELS: Record<string, string> = {
  AUTO: '自动最优',
  UPSERT: '冲突覆盖',
  SKIP_DUPLICATE: '冲突跳过',
  COPY: '高速COPY',
  JDBC_BATCH: 'JDBC批量',
};

const EXCEED_LEN_OPTIONS: DualSelectOption[] = [
  {
    value: 'ERROR',
    label: '报错留存',
    comment: '值超出新表列长度时单条归入异常区，可在线修改后重传',
    plainFont: true,
    searchText: 'error 报错留存 异常',
  },
  {
    value: 'TRUNCATE',
    label: '自动截断',
    comment: '自动裁去超出新表最大长度的部分，保证记录顺利写入',
    plainFont: true,
    searchText: 'truncate 自动截断 裁剪',
  },
];

export default function MappingEditorPage() {
  const { projectId, jobId } = useParams<{ projectId: string; jobId: string }>();
  const [searchParams, setSearchParams] = useSearchParams();
  const deepLinkConsumedRef = useRef(false);
  const navigate = useNavigate();

  const {
    setPresencePatch,
    sendNudge,
    registerYieldEditHandler,
  } = useCollabActions();
  const [collabMode, setCollabMode] = useState<'EDIT' | 'READONLY_WATCH'>('EDIT');
  const collabModeRef = useRef<'EDIT' | 'READONLY_WATCH'>('EDIT');
  collabModeRef.current = collabMode;
  const userOverrideParallelRef = useRef(false);
  const initialCollabLockCheckedJobRef = useRef<string | null>(null);
  const [focusCol, setFocusCol] = useState<string>('');
  const [versionConflict, setVersionConflict] = useState<VersionConflictPayload | null>(null);
  const versionConflictRef = useRef<VersionConflictPayload | null>(null);
  versionConflictRef.current = versionConflict;
  const [conflictModalOpen, setConflictModalOpen] = useState(false);
  const [conflictMerging, setConflictMerging] = useState(false);
  const [pendingRemoteUpdate, setPendingRemoteUpdate] = useState<CollabJobUpdatedEvent | null>(null);
  const [takeoverRequesting, setTakeoverRequesting] = useState(false);
  const [takeoverSentToName, setTakeoverSentToName] = useState<string | null>(null);
  const handledCollabUpdateKeyRef = useRef<string>('');
  const handledCollabGrantKeyRef = useRef<string>('');

  const [project, setProject] = useState<MigProject | null>(null);
  const [businessModule, setBusinessModule] = useState<MigBusinessModule | null>(null);
  const [job, setJob] = useState<MigMappingJob | null>(null);
  const {
    me: collabMe,
    hasSyncedPresence,
    sameJobPeers,
    latestJobUpdate,
    lastNudge,
  } = useJobCollabSnapshot(job?.id ?? jobId);
  const [allJobs, setAllJobs] = useState<MigMappingJob[]>([]);
  const [projectIdDomains, setProjectIdDomains] = useState<string[]>([]);
  const [idMapProviders, setIdMapProviders] = useState<IdMapProviderVo[]>([]);
  const [smartPickerUid, setSmartPickerUid] = useState<string | null>(null);
  const [managedCtxExpanded, setManagedCtxExpanded] = useState(false);
  const [managedCtxEditMode, setManagedCtxEditMode] = useState(false);
  const [tableSeqOpen, setTableSeqOpen] = useState(false);
  const [tableSeqEnabled, setTableSeqEnabled] = useState(false);
  const [tableSeqEntries, setTableSeqEntries] = useState<TableSequenceEntry[]>([]);
  const [dsl, setDsl] = useState<MappingJobDsl | null>(null);
  const [rawDslText, setRawDslText] = useState('');
  const [dicts, setDicts] = useState<DictGroupVo[]>([]);

  const [srcTables, setSrcTables] = useState<TableSummary[]>([]);
  const [tgtTables, setTgtTables] = useState<TableSummary[]>([]);
  const [engineMaxAutoShards, setEngineMaxAutoShards] = useState<number>(6);
  const [srcTablesLoading, setSrcTablesLoading] = useState(false);
  const [tgtTablesLoading, setTgtTablesLoading] = useState(false);
  const [metaRefreshing, setMetaRefreshing] = useState(false);
  const lastSrcFetchRef = useRef(0);
  const lastTgtFetchRef = useRef(0);
  const [srcColumns, setSrcColumns] = useState<SourceColItem[]>([]);
  const srcColumnsRef = useRef<SourceColItem[]>(srcColumns);
  srcColumnsRef.current = srcColumns;
  const [srcColumnsMetaSig, setSrcColumnsMetaSig] = useState<string>('');
  const srcColumnsReqSeqRef = useRef<number>(0);
  const commitSrcColumns = useCallback((cols: SourceColItem[], source?: MappingJobDsl['source']) => {
    setSrcColumns(cols);
    setSrcColumnsMetaSig(buildSourceMetaSig(source));
  }, []);
  const [unionTableColsMap, setUnionTableColsMap] = useState<Record<string, ColumnMeta[]>>({});
  const [targetColsMap, setTargetColsMap] = useState<Record<string, ColumnMeta[]>>({});
  const targetColsMapRef = useRef<Record<string, ColumnMeta[]>>({});
  const targetTableColsCacheRef = useRef<Map<string, ColumnMeta[]>>(new Map());
  const targetTableColsInFlightRef = useRef<Map<string, Promise<ColumnMeta[]>>>(new Map());
  const sourceTableColsCacheRef = useRef<Map<string, ColumnMeta[]>>(new Map());
  const sourceTableColsInFlightRef = useRef<Map<string, Promise<ColumnMeta[]>>>(new Map());
  const [metaRefreshVersion, setMetaRefreshVersion] = useState(0);
  const [activeTargetIdx, setActiveTargetIdx] = useState(0);
  const [mappingViewMode, setMappingViewMode] = useState<'table' | 'visual' | 'json'>('table');
  const [sourcePanelCollapsed, setSourcePanelCollapsed] = useState<boolean>(() => {
    try {
      const saved = window.localStorage.getItem(SOURCE_PANEL_COLLAPSED_KEY);
      if (saved === 'true') return true;
      if (saved === 'false') return false;
    } catch {
      // ignore storage errors
    }
    return typeof window !== 'undefined' && window.innerWidth < 1440;
  });
  const [showSourceAdvanced, setShowSourceAdvanced] = useState(false);
  const [targetAdvancedOpenMap, setTargetAdvancedOpenMap] = useState<Record<string, boolean>>({});
  const [cleanSqlPhaseMap, setCleanSqlPhaseMap] = useState<Record<string, CleanSqlPhase>>({});
  const [openStrategyPopover, setOpenStrategyPopover] = useState<'target' | 'strategy' | null>(null);
  const [toolboxOpen, setToolboxOpen] = useState(false);
  const [deleteTargetPopOpen, setDeleteTargetPopOpen] = useState(false);
  const [extraFilterOpen, setExtraFilterOpen] = useState(false);
  const [ruleTemplatesOpen, setRuleTemplatesOpen] = useState(false);
  const [ruleTemplatesMounted, setRuleTemplatesMounted] = useState(false);
  const [sampleControlOpen, setSampleControlOpen] = useState(false);
  const [noticeQueueOpen, setNoticeQueueOpen] = useState(false);
  const [recentDirtyDismissed, setRecentDirtyDismissed] = useState(false);

  useEffect(() => {
    if (!openStrategyPopover) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setOpenStrategyPopover(null);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [openStrategyPopover]);

  useEffect(() => {
    if (!toolboxOpen) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setToolboxOpen(false);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [toolboxOpen]);
  const projectRef = useRef<MigProject | null>(null);
  projectRef.current = project;

  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [validationOpen, setValidationOpen] = useState(false);
  const [flashingRowKey, setFlashingRowKey] = useState<string | null>(null);
  const [flashingSection, setFlashingSection] = useState<string | null>(null);
  const flashTimerRef = useRef<number | null>(null);
  const scrollRetryTimersRef = useRef<number[]>([]);
  const sectionFlashTimerRef = useRef<number | null>(null);
  const sectionScrollTimerRef = useRef<number | null>(null);

  // Field mapping virtualized grid search & filter
  const [fieldSearch, setFieldSearch] = useState('');
  const deferredFieldSearch = useDeferredValue(fieldSearch);
  const [fieldFilterStatus, setFieldFilterStatus] = useState<FieldFilterStatus>('all');
  const [fieldSortMode, setFieldSortMode] = useState<FieldSortMode>('default');
  const [, setFieldTablePage] = useState(1);
  const fieldGridRef = useRef<FieldMappingGridHandle | null>(null);
  const fieldSearchInputRef = useRef<InputRef | null>(null);
  const visualSearchInputRef = useRef<InputRef | null>(null);
  const batchValidateSeqRef = useRef(0);
  const lastValidatedExprSigRef = useRef<string>('');
  const [newlyMatchedUids, setNewlyMatchedUids] = useState<Set<string>>(() => new Set());
  const newlyMatchedTimerRef = useRef<number | null>(null);

  // Source Data Profiler (Black Tech #2)
  const [sourceProfile, setSourceProfile] = useState<SourceProfileResult | null>(null);
  const [profilingSource, setProfilingSource] = useState(false);

  // Project Mapping Memory (Black Tech #4)
  const [projectMemory, setProjectMemory] = useState<ProjectMappingMemoryVo | null>(null);
  const [loadingMemory, setLoadingMemory] = useState(false);

  // Recent Dirty Samples Feedback Loop
  const [recentDirty, setRecentDirty] = useState<RecentDirtySamplesVo | null>(null);
  const [dirtySampleMode, setDirtySampleMode] = useState(false);
  const [dirtySampleIdx, setDirtySampleIdx] = useState(0);

  // Quick Dict Create Modal (shared by InlineDictControl, SourceProfileBadge & SmartSourcePicker)
  const [quickDictModal, setQuickDictModal] = useState<{
    open: boolean;
    rowUid?: string;
    targetIdx?: number;
    defaultName: string;
    defaultRemark: string;
    seedItems: QuickDictSeedItem[];
    onCreatedCallback?: (created: DictGroupVo) => void;
  }>({ open: false, defaultName: '', defaultRemark: '', seedItems: [] });

  // Confirmation modal when switching base source table or target table while mappings exist
  const [tableSwitchConfirm, setTableSwitchConfirm] = useState<{
    kind: 'source_base' | 'target';
    nextTable: string;
    prevTable: string;
    mappingCount: number;
  } | null>(null);
  const [tableSwitchBusy, setTableSwitchBusy] = useState(false);
  const pendingAutoMatchAfterSwitchRef = useRef(false);

  // Pending navigation destination when leaving / switching jobs with unsaved changes
  const pendingNavDestRef = useRef<string | null>(null);

  // Save with optional custom change note
  const [saveNotePopoverOpen, setSaveNotePopoverOpen] = useState(false);
  const [customChangeNote, setCustomChangeNote] = useState('');

  // Single-job JSON export / import inside editor
  const editorImportInputRef = useRef<HTMLInputElement | null>(null);
  const [exportingCurrentJob, setExportingCurrentJob] = useState(false);
  const [editorImportBundle, setEditorImportBundle] = useState<ParsedJobBundle | null>(null);
  const [editorImportFileName, setEditorImportFileName] = useState('');
  const [editorImportJobIndex, setEditorImportJobIndex] = useState(0);
  const [editorImportRewriteSchema, setEditorImportRewriteSchema] = useState(true);
  const [editorImportDicts, setEditorImportDicts] = useState(true);
  const [applyingEditorImport, setApplyingEditorImport] = useState(false);
  const [detectingSqlCols, setDetectingSqlCols] = useState(false);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [customSqlError, setCustomSqlError] = useState<{ title: string; detail: string } | null>(null);

  useEffect(() => {
    if (dsl?.source.mode !== 'CUSTOM_SQL') {
      setCustomSqlError(null);
    }
  }, [dsl?.source.mode]);

  // Inline live sample preview (auto-fetched on editor entry, default ON)
  const [inlineSampleEnabled, setInlineSampleEnabled] = useState(true);
  const [inlineSampleLoading, setInlineSampleLoading] = useState(false);
  const [inlineSampleError, setInlineSampleError] = useState<string | null>(null);
  const [inlineSampleResult, setInlineSampleResult] = useState<DryRunResult | null>(null);
  const [inlineSampleIdx, setInlineSampleIdx] = useState(0);
  const inlineSampleSeqRef = useRef(0);
  const inlineSampleInitRef = useRef(false);
  const lastInlineSampleSigRef = useRef<string>('');

  // Phase 2 UX states: Unmapped source drawer, Server semantic lint, Inline enable toggle, Batch power tools
  const [unmappedSourceOpen, setUnmappedSourceOpen] = useState(false);
  const [serverLintResult, setServerLintResult] = useState<ServerLintResult | null>(null);
  const [serverLintLoading, setServerLintLoading] = useState(false);
  const [togglingJobEnabled, setTogglingJobEnabled] = useState(false);
  const [batchWrapExprOpen, setBatchWrapExprOpen] = useState(false);
  const [batchWrapExprTemplate, setBatchWrapExprTemplate] = useState('trim({{src}})');
  const [batchReplaceOpen, setBatchReplaceOpen] = useState(false);
  const [batchFindText, setBatchFindText] = useState('');
  const [batchReplaceText, setBatchReplaceText] = useState('');
  const [batchDictOpen, setBatchDictOpen] = useState(false);
  const [batchDictCodeDraft, setBatchDictCodeDraft] = useState<string | undefined>(undefined);
  const [batchMoveTargetOpen, setBatchMoveTargetOpen] = useState(false);
  const [batchMoveTargetIdx, setBatchMoveTargetIdx] = useState<number>(0);
  const [batchMoveCopyOnly, setBatchMoveCopyOnly] = useState(true);
  const editingAliasPrevRef = useRef<string>('');

  // Phase 3 Black-Tech states: Sample Sniper (WHERE + Pin), Dirty-Row Real Eval, Safe Widen DDL Modal
  const [sampleSniperDraft, setSampleSniperDraft] = useState('');
  const [sampleSniperWhere, setSampleSniperWhere] = useState('');
  const [pinnedSampleRows, setPinnedSampleRows] = useState<Array<{ id: string; label: string; row: Record<string, unknown> }>>([]);
  const [dirtyEvalResult, setDirtyEvalResult] = useState<DryRunResult | null>(null);
  const dirtyEvalSeqRef = useRef(0);
  const [widenDdlModal, setWidenDdlModal] = useState<{
    open: boolean;
    loading: boolean;
    result: WidenDdlResult | null;
  }>({ open: false, loading: false, result: null });
  const [schemaDriftDismissed, setSchemaDriftDismissed] = useState(false);

  // Multi-select batch editing & drag-and-drop row reordering
  const [selectedFieldUids, setSelectedFieldUids] = useState<string[]>([]);
  const visibleRowUidSetRef = useRef<Set<string>>(new Set());
  const [batchTransformOpen, setBatchTransformOpen] = useState(false);
  const [batchTransformsDraft, setBatchTransformsDraft] = useState<string[]>([]);
  const [batchDefaultValOpen, setBatchDefaultValOpen] = useState(false);
  const [batchDefaultValDraft, setBatchDefaultValDraft] = useState('');
  const dragHandleUidRef = useRef<string | null>(null);
  const [draggingUid, setDraggingUid] = useState<string | null>(null);
  const [dragOverInfo, setDragOverInfo] = useState<{ uid: string; pos: 'top' | 'bottom' } | null>(null);

  // Safe exit confirmation modal state
  const [leaveConfirmOpen, setLeaveConfirmOpen] = useState(false);
  const [leaveConfirmMode, setLeaveConfirmMode] = useState<'unsaved' | 'autosave_failed'>('unsaved');
  const [leaveSaving, setLeaveSaving] = useState(false);
  const [navigatingGuard, setNavigatingGuard] = useState(false);
  const dirtyGuardPushedRef = useRef(false);
  const allowPopstateBypassRef = useRef(false);

  // Undo / Redo history stack (max 30 steps)
  const undoStackRef = useRef<MappingJobDsl[]>([]);
  const redoStackRef = useRef<MappingJobDsl[]>([]);
  const lastEditGroupRef = useRef<{ key: string; ts: number } | null>(null);
  const [historyMeta, setHistoryMeta] = useState({ canUndo: false, canRedo: false, undoCount: 0, redoCount: 0 });

  // Backend Aviator expression validation sync + live JSON syntax error
  const [exprValidations, setExprValidations] = useState<Record<string, ExprValidationEntry>>({});
  const [jsonSyntaxError, setJsonSyntaxError] = useState<string | null>(null);

  // Debounced DSL for heavy validation & serialization
  const [debouncedDsl, setDebouncedDsl] = useState<MappingJobDsl | null>(null);
  const [serializedPayload, setSerializedPayload] = useState<string>('');
  const [dslVersionSeq, setDslVersionSeq] = useState(0);

  // Auto-save & Local Draft state
  const [autoSaveEnabled, setAutoSaveEnabled] = useState<boolean>(() => {
    try {
      const saved = window.localStorage.getItem(AUTOSAVE_PREF_KEY);
      return saved === null ? true : saved !== 'false';
    } catch {
      return true;
    }
  });
  const [autoSaveStatus, setAutoSaveStatus] = useState<'saved' | 'dirty' | 'saving' | 'draft_only'>('saved');
  const [lastSavedAt, setLastSavedAt] = useState<string | null>(null);
  const [lastSaveKind, setLastSaveKind] = useState<'auto' | 'manual' | null>(null);
  const [autoSaveReason, setAutoSaveReason] = useState<string>('');
  const [pendingDraft, setPendingDraft] = useState<LocalDraftRecord | null>(null);
  const [schemaMismatchDismissed, setSchemaMismatchDismissed] = useState(false);

  const lastSavedPayloadRef = useRef<string>('');
  const currentPayloadRef = useRef<string>('');
  const dslRef = useRef<MappingJobDsl | null>(null);
  const jobRef = useRef<MigMappingJob | null>(null);
  const viewModeRef = useRef<'table' | 'visual' | 'json'>('table');
  const rawDslTextRef = useRef<string>('');
  const autoSaveEnabledRef = useRef<boolean>(autoSaveEnabled);
  const firstDirtyAtRef = useRef<number | null>(null);
  const debounceTimerRef = useRef<number | null>(null);
  const localDraftTimerRef = useRef<number | null>(null);
  const inFlightSaveRef = useRef<boolean>(false);
  const pendingAutoSaveRef = useRef<boolean>(false);
  const pendingManualSaveRef = useRef<boolean>(false);
  const userTouchedRef = useRef<boolean>(false);
  const anyOverlayOpenRef = useRef<boolean>(false);

  // Dry-Run Drawer (with Black Tech #6 Zero-Commit Sandbox Write option, default ON)
  const [dryRunOpen, setDryRunOpen] = useState(false);
  const [dryRunLoading, setDryRunLoading] = useState(false);
  const [dryRunResult, setDryRunResult] = useState<DryRunResult | null>(null);
  const [dryRunSandboxWrite, setDryRunSandboxWrite] = useState(true);
  const [dryRunSampleSize, setDryRunSampleSize] = useState<number>(() => {
    try {
      const saved = Number(window.localStorage.getItem(DRY_RUN_SAMPLE_SIZE_STORAGE_KEY));
      if (saved === 20 || saved === 50 || saved === 100 || saved === 200) {
        return saved;
      }
    } catch {
      // ignore storage errors
    }
    return 20;
  });
  const handleChangeDryRunSampleSize = useCallback((nextSize: number) => {
    setDryRunSampleSize(nextSize);
    try {
      window.localStorage.setItem(DRY_RUN_SAMPLE_SIZE_STORAGE_KEY, String(nextSize));
    } catch {
      // ignore storage errors
    }
  }, []);

  // Source SQL Preview Modal
  const [previewOpen, setPreviewOpen] = useState(false);
  const [previewData, setPreviewData] = useState<{
    sql: string;
    columns: string[];
    rows: Record<string, unknown>[];
    disambiguatedColumns?: string[];
  } | null>(null);

  // Snapshots Drawer
  const [snapOpen, setSnapOpen] = useState(false);
  const [snapshotsLoading, setSnapshotsLoading] = useState(false);
  const [snapshots, setSnapshots] = useState<MigMappingSnapshot[]>([]);

  // Vertical Merge (UNION) Smart Field Alignment Modal
  const [unionAlignOpen, setUnionAlignOpen] = useState(false);
  const [sourceDbType, setSourceDbType] = useState<string>('');
  const [targetDsName, setTargetDsName] = useState<string | undefined>(undefined);
  const [metaLoading, setMetaLoading] = useState(false);
  const [metaError, setMetaError] = useState<{ source?: string; target?: string }>({});
  const [jobWatermark, setJobWatermark] = useState<MigJobWatermark | null>(null);
  const loadSeqRef = useRef(0);

  // Direct Run Current Job state
  const [runningCurrentJob, setRunningCurrentJob] = useState(false);
  const [runDepConfirm, setRunDepConfirm] = useState<{
    currentJob: MigMappingJob;
    missingEnabled: MigMappingJob[];
    missingDisabled: MigMappingJob[];
  } | null>(null);
  const [truncateGuard, setTruncateGuard] = useState<{
    jobIds: string[];
    hits: TruncateTargetHit[];
  } | null>(null);

  anyOverlayOpenRef.current = Boolean(
    unionAlignOpen ||
      dryRunOpen ||
      snapOpen ||
      previewOpen ||
      leaveConfirmOpen ||
      runDepConfirm ||
      truncateGuard ||
      quickDictModal.open ||
      editorImportBundle ||
      widenDdlModal.open ||
      unmappedSourceOpen ||
      tableSwitchConfirm ||
      smartPickerUid ||
      tableSeqOpen ||
      conflictModalOpen
  );

  const inspectTablesGrouped = async (
    dsId: string,
    items: Array<{ schema: string; table: string }>,
    forceRefresh: boolean,
    errFallback: string
  ): Promise<{ colsByKey: Map<string, ColumnMeta[]>; firstErr: string | null }> => {
    const colsByKey = new Map<string, ColumnMeta[]>();
    let firstErr: string | null = null;
    const bySchema = new Map<string, string[]>();
    const seenBySchema = new Map<string, Set<string>>();

    for (const item of items) {
      if (!item.table) continue;
      const sc = item.schema || '';
      let seen = seenBySchema.get(sc);
      if (!seen) {
        seen = new Set<string>();
        seenBySchema.set(sc, seen);
      }
      const low = item.table.toLowerCase();
      if (seen.has(low)) continue;
      seen.add(low);
      const list = bySchema.get(sc) || [];
      list.push(item.table);
      bySchema.set(sc, list);
    }

    await Promise.all(
      Array.from(bySchema.entries()).map(async ([schema, tables]) => {
        if (tables.length >= 2) {
          try {
            const batchMap = await api.inspectTablesBatch(dsId, {
              schema: schema || undefined,
              tables,
              refresh: forceRefresh,
            });
            const lowerEntries = new Map<string, ColumnMeta[]>();
            Object.entries(batchMap || {}).forEach(([tblName, meta]) => {
              if (meta?.columns) {
                lowerEntries.set(tblName.toLowerCase(), meta.columns);
              }
            });
            tables.forEach((tbl) => {
              colsByKey.set(`${schema}::${tbl.toLowerCase()}`, lowerEntries.get(tbl.toLowerCase()) || []);
            });
          } catch (e: unknown) {
            if (!firstErr) firstErr = e instanceof Error ? e.message : errFallback;
            tables.forEach((tbl) => {
              colsByKey.set(`${schema}::${tbl.toLowerCase()}`, []);
            });
          }
        } else if (tables.length === 1) {
          const tbl = tables[0];
          try {
            const meta = await api.inspectTable(dsId, tbl, schema || undefined, forceRefresh);
            colsByKey.set(`${schema}::${tbl.toLowerCase()}`, meta.columns || []);
          } catch (e: unknown) {
            if (!firstErr) firstErr = e instanceof Error ? e.message : errFallback;
            colsByKey.set(`${schema}::${tbl.toLowerCase()}`, []);
          }
        }
      })
    );

    return { colsByKey, firstErr };
  };

  const refreshSourceColumns = async (
    p: MigProject,
    currentDsl: MappingJobDsl,
    forceRefresh = false
  ): Promise<string | null> => {
    const reqSeq = ++srcColumnsReqSeqRef.current;
    const cols: SourceColItem[] = [];
    const mode = currentDsl.source.mode || 'SINGLE';
    let firstErr: string | null = null;

    const pushColMeta = (fullName: string, c?: ColumnMeta) => {
      cols.push({
        name: fullName,
        comment: c?.comment,
        nativeType: c?.nativeType,
        canonicalType: c?.canonicalType,
        length: c?.length,
        precision: c?.precision,
        scale: c?.scale,
        nullable: c?.nullable,
        primaryKey: c?.primaryKey,
      });
    };

    if (mode === 'UNION') {
      const unions = currentDsl.source.unionSources || [];
      const nextUnionMap: Record<string, ColumnMeta[]> = {};
      const unionItems = unions
        .filter((u) => !!u.table)
        .map((u) => ({ schema: u.schema || p.sourceSchema, table: u.table }));
      const { colsByKey, firstErr: err } = await inspectTablesGrouped(
        p.sourceDsId,
        unionItems,
        forceRefresh,
        '读取源表结构失败'
      );
      firstErr = err;
      unions.forEach((u) => {
        if (!u.table) return;
        const sc = u.schema || p.sourceSchema;
        nextUnionMap[u.table] = colsByKey.get(`${sc}::${u.table.toLowerCase()}`) || [];
      });
      if (reqSeq !== srcColumnsReqSeqRef.current) return firstErr;
      setUnionTableColsMap(nextUnionMap);
      const unionCols = currentDsl.source.unionColumns || [];
      if (unionCols.length > 0) {
        unionCols.forEach((uc) => {
          let foundMeta: ColumnMeta | undefined;
          let allConst = true;
          (uc.cells || []).forEach((cell, cIdx) => {
            if (cell?.kind !== 'CONST') allConst = false;
            if (!foundMeta && cell?.kind === 'COLUMN' && cell.value) {
              const tblName = unions[cIdx]?.table;
              if (tblName) {
                foundMeta = (nextUnionMap[tblName] || []).find(
                  (x) => x.name.toLowerCase() === cell.value!.toLowerCase()
                );
              }
            }
          });
          if (uc.autoCast) {
            cols.push({
              name: uc.outputAlias,
              comment: foundMeta?.comment,
              nativeType: uc.canonicalType || 'STRING',
              canonicalType: uc.canonicalType || 'STRING',
              nullable: true,
            });
          } else if (foundMeta) {
            pushColMeta(uc.outputAlias, foundMeta);
          } else if (allConst) {
            cols.push({
              name: uc.outputAlias,
              comment: '来源标识 / 常量列',
              nativeType: 'VARCHAR',
              canonicalType: 'STRING',
              nullable: false,
            });
          } else {
            cols.push({
              name: uc.outputAlias,
              nativeType: uc.canonicalType || 'STRING',
              canonicalType: uc.canonicalType || 'STRING',
              nullable: true,
            });
          }
        });
      } else {
        const first = unions[0];
        if (first?.table) {
          const firstMetas = nextUnionMap[first.table] || [];
          if (first.selectColumns && first.selectColumns.length > 0) {
            first.selectColumns.forEach((cn) => {
              const m = firstMetas.find((x) => x.name.toLowerCase() === cn.toLowerCase());
              pushColMeta(cn, m);
            });
          } else {
            firstMetas.forEach((c) => pushColMeta(c.name, c));
          }
        }
      }
      if (reqSeq !== srcColumnsReqSeqRef.current) return firstErr;
      commitSrcColumns(cols, currentDsl.source);
      return firstErr;
    }

    if (mode === 'CUSTOM_SQL') {
      if (currentDsl.source.customSql?.trim()) {
        try {
          const metas = await api.probeSqlColumns(p.id, currentDsl.source);
          if (metas && metas.length > 0) {
            metas.forEach((m) => pushColMeta(m.name, m));
          } else {
            const res = await api.previewSource(p.id, currentDsl.source, 1);
            res.columns.forEach((cn) => cols.push({ name: cn }));
          }
        } catch (e: unknown) {
          try {
            const res = await api.previewSource(p.id, currentDsl.source, 1);
            res.columns.forEach((cn) => cols.push({ name: cn }));
          } catch (e2: unknown) {
            firstErr = e2 instanceof Error ? e2.message : e instanceof Error ? e.message : '预览自定义 SQL 失败';
          }
        }
      }
      if (reqSeq !== srcColumnsReqSeqRef.current) return firstErr;
      commitSrcColumns(cols, currentDsl.source);
      return firstErr;
    }

    const tableTasks: Array<{ alias: string; schema: string; table: string }> = [];
    if (currentDsl.source.baseTable?.table) {
      tableTasks.push({
        alias: currentDsl.source.baseTable.alias || 't0',
        schema: currentDsl.source.baseTable.schema || p.sourceSchema,
        table: currentDsl.source.baseTable.table,
      });
    }
    if (mode === 'JOIN' && currentDsl.source.joins) {
      for (const j of currentDsl.source.joins) {
        if (!j.table) continue;
        tableTasks.push({
          alias: j.alias || 'j',
          schema: j.schema || p.sourceSchema,
          table: j.table,
        });
      }
    }
    const { colsByKey, firstErr: err } = await inspectTablesGrouped(
      p.sourceDsId,
      tableTasks.map((t) => ({ schema: t.schema, table: t.table })),
      forceRefresh,
      '读取源表结构失败'
    );
    firstErr = err;
    tableTasks.forEach((t) => {
      const columns = colsByKey.get(`${t.schema}::${t.table.toLowerCase()}`) || [];
      columns.forEach((c) => pushColMeta(`${t.alias}.${c.name}`, c));
    });
    if (reqSeq !== srcColumnsReqSeqRef.current) return firstErr;
    commitSrcColumns(cols, currentDsl.source);
    return firstErr;
  };

  const refreshTargetColumns = async (
    p: MigProject,
    targets: TargetTableSpec[],
    forceRefresh = false
  ): Promise<string | null> => {
    const nextMap: Record<string, ColumnMeta[]> = {};
    const validTargets = targets.filter((t) => !!t.table);
    const { colsByKey, firstErr } = await inspectTablesGrouped(
      p.targetDsId,
      validTargets.map((t) => ({ schema: t.schema || p.targetSchema, table: t.table })),
      forceRefresh,
      '读取目标表结构失败'
    );
    validTargets.forEach((t) => {
      const sc = t.schema || p.targetSchema;
      nextMap[t.table] = colsByKey.get(`${sc}::${t.table.toLowerCase()}`) || [];
    });
    targetColsMapRef.current = nextMap;
    setTargetColsMap(nextMap);
    return firstErr;
  };

  const loadAllMetadata = async (
    p: MigProject,
    currentDsl: MappingJobDsl,
    forceRefresh = false
  ) => {
    if (forceRefresh) {
      targetTableColsCacheRef.current.clear();
      targetTableColsInFlightRef.current.clear();
      sourceTableColsCacheRef.current.clear();
      sourceTableColsInFlightRef.current.clear();
      setMetaRefreshVersion((v) => v + 1);
    }
    const seq = ++loadSeqRef.current;
    setMetaLoading(true);
    setMetaError({});
    let srcErr: string | undefined;
    let tgtErr: string | undefined;

    // High-priority L2: immediately inspect only current job's source & target columns to unblock validateExprBatch & inline dry-run ASAP
    await Promise.all([
      refreshSourceColumns(p, currentDsl, forceRefresh).then((err) => {
        if (err && !srcErr) srcErr = err;
      }),
      refreshTargetColumns(p, currentDsl.targets, forceRefresh).then((err) => {
        if (err && !tgtErr) tgtErr = err;
      }),
    ]);

    if (loadSeqRef.current === seq) {
      setMetaError({ source: srcErr, target: tgtErr });
      setMetaLoading(false);
    }

    // Low-priority L2: only re-fetch full-schema table lists on explicit forceRefresh (initial warmup runs once per projectId)
    if (forceRefresh) {
      lastSrcFetchRef.current = Date.now();
      lastTgtFetchRef.current = Date.now();
      void Promise.all([
        api
          .listTables(p.sourceDsId, p.sourceSchema, true)
          .then((list) => {
            if (loadSeqRef.current === seq) {
              setSrcTables((prev) => (tableSummariesEqual(prev, list) ? prev : list));
            }
          })
          .catch(() => {}),
        api
          .listTables(p.targetDsId, p.targetSchema, true)
          .then((list) => {
            if (loadSeqRef.current === seq) {
              setTgtTables((prev) => (tableSummariesEqual(prev, list) ? prev : list));
            }
          })
          .catch(() => {}),
      ]);
    }
  };

  // L1: Project-level shared data & low-priority full-schema table warmup (reused with 0 duplicate requests when switching jobs in the same project)
  useEffect(() => {
    if (!projectId) return;
    let cancelled = false;
    let tablesWarmupTimer: number | null = null;

    targetTableColsCacheRef.current.clear();
    targetTableColsInFlightRef.current.clear();
    sourceTableColsCacheRef.current.clear();
    sourceTableColsInFlightRef.current.clear();
    setMetaRefreshVersion((v) => v + 1);
    setBusinessModule(null);
    setAllJobs([]);
    setDicts([]);
    setProjectIdDomains([]);
    setIdMapProviders([]);
    setSrcTables([]);
    setTgtTables([]);
    setSourceDbType('');
    setTargetDsName(undefined);
    setTableSeqEnabled(false);
    setTableSeqEntries([]);
    lastSrcFetchRef.current = 0;
    lastTgtFetchRef.current = 0;

    api
      .listJobs(projectId)
      .then((jobsList) => {
        if (!cancelled) setAllJobs(jobsList);
      })
      .catch(() => {});

    api
      .listDicts(projectId)
      .then((dList) => {
        if (!cancelled) setDicts(dList);
      })
      .catch(() => {});

    api
      .getEngineTuning()
      .then((tuning) => {
        const cap = tuning?.current?.maxAutoShards;
        if (!cancelled && typeof cap === 'number' && cap > 0) {
          setEngineMaxAutoShards(cap);
        }
      })
      .catch(() => {});

    api
      .listIdMapProviders(projectId)
      .then((providerList) => {
        if (cancelled) return;
        const domainList = Array.from(
          new Set(
            providerList
              .filter((item) => item.idMappingEnabled && item.domain?.trim())
              .map((item) => item.domain!.trim())
          )
        );
        setIdMapProviders(providerList);
        setProjectIdDomains(domainList);
      })
      .catch(() => {});

    const datasourcesPromise = api.listDatasources().catch(() => []);

    // Coalesces in-flight with L0 api.getProject(projectId) via dedupedGet (0 extra HTTP requests)
    api
      .getProject(projectId)
      .then((p) => {
        if (cancelled) return;

        // Module name on-demand: hit modules:list memory cache first, else single lightweight getModule(id) (avoid 8-SQL listModules)
        if (p.moduleId) {
          const cachedModules = peekApiCache<MigBusinessModule[]>('modules:list');
          const cachedHit = cachedModules?.find((m) => m.id === p.moduleId);
          if (cachedHit) {
            setBusinessModule(cachedHit);
          } else {
            api
              .getModule(p.moduleId)
              .then((mod) => {
                if (!cancelled) setBusinessModule(mod || null);
              })
              .catch(() => {});
          }
        } else {
          setBusinessModule(null);
        }

        try {
          const gCfg = p.globalConfigJson
            ? (JSON.parse(p.globalConfigJson) as { tableSequence?: TableSequenceConfig })
            : null;
          const tsEnabled = Boolean(gCfg?.tableSequence?.enabled);
          setTableSeqEnabled(tsEnabled);
          if (tsEnabled) {
            api
              .previewTableSequence(p.id)
              .then((res) => {
                if (!cancelled && res?.valid) setTableSeqEntries(res.entries || []);
              })
              .catch(() => {});
          } else {
            setTableSeqEntries([]);
          }
        } catch {
          setTableSeqEnabled(false);
          setTableSeqEntries([]);
        }

        datasourcesPromise.then((dsList) => {
          if (cancelled) return;
          const srcDs = dsList.find((ds) => ds.id === p.sourceDsId);
          if (srcDs?.dbType) setSourceDbType(srcDs.dbType);
          const tgtDs = dsList.find((ds) => ds.id === p.targetDsId);
          setTargetDsName(tgtDs?.name);
        });

        // Low-priority L2 background warmup for full-schema table lists (cached across job switches, never blocks metaLoading)
        tablesWarmupTimer = window.setTimeout(() => {
          if (cancelled) return;
          lastSrcFetchRef.current = Date.now();
          lastTgtFetchRef.current = Date.now();
          api
            .listTables(p.sourceDsId, p.sourceSchema, false)
            .then((list) => {
              if (!cancelled) {
                setSrcTables((prev) => (tableSummariesEqual(prev, list) ? prev : list));
              }
            })
            .catch(() => {});
          api
            .listTables(p.targetDsId, p.targetSchema, false)
            .then((list) => {
              if (!cancelled) {
                setTgtTables((prev) => (tableSummariesEqual(prev, list) ? prev : list));
              }
            })
            .catch(() => {});
        }, 180);
      })
      .catch(() => {});

    return () => {
      cancelled = true;
      if (tablesWarmupTimer !== null) {
        window.clearTimeout(tablesWarmupTimer);
      }
    };
  }, [projectId]);

  // L0 critical path (2 core APIs -> instant render) + L1b non-blocking job secondary data
  useEffect(() => {
    if (!projectId || !jobId) return;
    let cancelled = false;

    pendingAutoMatchAfterSwitchRef.current = false;
    deepLinkConsumedRef.current = false;
    userOverrideParallelRef.current = false;
    initialCollabLockCheckedJobRef.current = null;
    setCollabMode('EDIT');
    setFocusCol('');
    setVersionConflict(null);
    setConflictModalOpen(false);
    setPendingRemoteUpdate(null);
    setTakeoverSentToName(null);
    setSourceProfile(null);
    setProjectMemory(null);
    setServerLintResult(null);
    setServerLintLoading(false);
    setDirtySampleMode(false);
    setDirtySampleIdx(0);
    setRecentDirty(null);
    setCustomSqlError(null);
    setJobWatermark(null);
    setLoading(true);

    Promise.all([api.getProject(projectId), api.getJob(jobId)])
      .then(([p, j]) => {
        if (cancelled) return;
        setProject(p);
        jobRef.current = j;
        setJob(j);

        const parsed = normalizeJobDsl(JSON.parse(j.dslJson || '{}'));
        const originalCanonicalJson = JSON.stringify(parsed, null, 2);
        let healedUnionAliases = 0;
        if (parsed.source.mode === 'UNION') {
          healedUnionAliases = normalizeFlatSourceRefs(parsed, collectSourceAliases(parsed.source));
        }
        const canonicalJson = JSON.stringify(parsed, null, 2);
        setDsl(parsed);
        setDebouncedDsl(parsed);
        setRawDslText(canonicalJson);
        setSerializedPayload(canonicalJson);
        dslRef.current = parsed;
        lastSavedPayloadRef.current = originalCanonicalJson;
        currentPayloadRef.current = canonicalJson;
        if (healedUnionAliases > 0) {
          userTouchedRef.current = true;
          message.info(
            `已自动清理纵向 UNION 模式下残留的 ${healedUnionAliases} 处原表别名（如 t0.），可直接保存或继续配置`
          );
        } else {
          userTouchedRef.current = false;
        }
        firstDirtyAtRef.current = null;
        undoStackRef.current = [];
        redoStackRef.current = [];
        lastEditGroupRef.current = null;
        setHistoryMeta({ canUndo: false, canRedo: false, undoCount: 0, redoCount: 0 });
        lastValidatedExprSigRef.current = '';
        setExprValidations({});
        setJsonSyntaxError(null);
        setFieldSearch('');
        setFieldFilterStatus('all');
        setFieldSortMode('default');
        setFieldTablePage(1);
        setActiveTargetIdx(0);
        setNewlyMatchedUids(new Set());
        setRecentDirtyDismissed(false);
        setNoticeQueueOpen(false);
        setAutoSaveStatus('saved');
        setLastSavedAt(null);
        setLastSaveKind(null);
        setAutoSaveReason('');

        const existingDraft = readLocalDraft(j.id);
        const canonicalCompact = JSON.stringify(parsed);
        if (
          existingDraft &&
          existingDraft.dslText &&
          normalizeJsonForCompare(existingDraft.dslText) !== canonicalCompact
        ) {
          setPendingDraft(existingDraft);
        } else {
          if (existingDraft) clearLocalDraft(j.id);
          setPendingDraft(null);
        }

        // Open editor immediately once L0 (project + job) is ready, then load L2 column metadata & L1b secondary data asynchronously
        setSchemaMismatchDismissed(false);
        setLoading(false);
        void loadAllMetadata(p, parsed, false);

        // L1b: Watermarks fetched ONLY when incremental mode is enabled on this job
        if (parsed.source?.incremental?.enabled) {
          api
            .listWatermarks(projectId)
            .then((list) => {
              if (cancelled) return;
              const hit = list.find((w) => w.jobId === jobId);
              setJobWatermark(hit || null);
            })
            .catch(() => {});
        }

        // L1b: Recent dirty samples fetched asynchronously without blocking initial render
        api
          .getRecentDirtySamples(jobId, 10)
          .then((res) => {
            if (cancelled) return;
            if (res && res.totalDirtyRows > 0 && res.samples && res.samples.length > 0) {
              setRecentDirty(res);
            }
          })
          .catch(() => {});
      })
      .catch((e) => {
        if (cancelled) return;
        message.error(e instanceof Error ? e.message : '加载映射任务失败');
        setLoading(false);
      });

    return () => {
      cancelled = true;
    };
  }, [projectId, jobId]);

  const syncHistoryMeta = useCallback(() => {
    setHistoryMeta({
      canUndo: undoStackRef.current.length > 0,
      canRedo: redoStackRef.current.length > 0,
      undoCount: undoStackRef.current.length,
      redoCount: redoStackRef.current.length,
    });
  }, []);

  const updateDsl = useCallback(
    (
      updater: (prev: MappingJobDsl) => MappingJobDsl,
      options?: { groupKey?: string; recordHistory?: boolean }
    ): MappingJobDsl | null => {
      if (collabModeRef.current === 'READONLY_WATCH') {
        message.info({
          key: 'collab-readonly-watch-guard',
          content: '当前处于只读围观模式，点击顶部协作条「请求接管」或「仍要并行编辑」后可编辑',
        });
        return null;
      }
      const prev = dslRef.current;
      if (!prev) return null;
      userTouchedRef.current = true;
      const shouldRecord = options?.recordHistory !== false;
      if (shouldRecord) {
        const now = Date.now();
        const groupKey = options?.groupKey;
        const canCoalesce =
          Boolean(groupKey) &&
          lastEditGroupRef.current !== null &&
          lastEditGroupRef.current.key === groupKey &&
          now - lastEditGroupRef.current.ts < 800;
        if (!canCoalesce) {
          // Structural-sharing snapshot: prev is immutable after update, no redundant deep clone needed
          undoStackRef.current.push(prev);
          if (undoStackRef.current.length > MAX_UNDO_HISTORY) {
            undoStackRef.current.shift();
          }
          redoStackRef.current = [];
        }
        lastEditGroupRef.current = groupKey ? { key: groupKey, ts: now } : null;
        syncHistoryMeta();
      }
      const next = updater(clonePreservingUids(prev));
      dslRef.current = next;
      setDsl(next);
      setDslVersionSeq((v) => v + 1);
      setServerLintResult((prevLint) => (prevLint ? null : prevLint));
      return next;
    },
    [syncHistoryMeta]
  );

  /**
   * Path-level structural sharing updater for a single field mapping row by stable UID.
   * Only clones the mutated target & single row object — all other targets and N-1 rows keep
   * identical object references so React.memo skips re-rendering them (O(1) row update).
   */
  const updateFieldByUid = useCallback(
    (
      targetIdx: number,
      rowUid: string,
      mutator: (row: FieldMappingSpec, rowIdx: number, target: TargetTableSpec) => FieldMappingSpec | null,
      options?: { groupKey?: string; recordHistory?: boolean }
    ): MappingJobDsl | null => {
      if (collabModeRef.current === 'READONLY_WATCH') {
        message.info({
          key: 'collab-readonly-watch-guard',
          content: '当前处于只读围观模式，点击顶部协作条「请求接管」或「仍要并行编辑」后可编辑',
        });
        return null;
      }
      const prev = dslRef.current;
      if (!prev) return null;
      const tgt = prev.targets[targetIdx];
      if (!tgt) return null;
      const rowIdx = (tgt.fieldMappings || []).findIndex((fm) => getRowUid(fm) === rowUid);
      if (rowIdx < 0) return null;

      userTouchedRef.current = true;
      const shouldRecord = options?.recordHistory !== false;
      if (shouldRecord) {
        const now = Date.now();
        const groupKey = options?.groupKey;
        const canCoalesce =
          Boolean(groupKey) &&
          lastEditGroupRef.current !== null &&
          lastEditGroupRef.current.key === groupKey &&
          now - lastEditGroupRef.current.ts < 800;
        if (!canCoalesce) {
          undoStackRef.current.push(prev);
          if (undoStackRef.current.length > MAX_UNDO_HISTORY) {
            undoStackRef.current.shift();
          }
          redoStackRef.current = [];
        }
        lastEditGroupRef.current = groupKey ? { key: groupKey, ts: now } : null;
        syncHistoryMeta();
      }

      const oldRow = tgt.fieldMappings[rowIdx];
      const nextRowDraft = attachRowUid({ ...oldRow }, rowUid);
      const resultRow = mutator(nextRowDraft, rowIdx, tgt);
      const nextMappings =
        resultRow === null
          ? [...tgt.fieldMappings.slice(0, rowIdx), ...tgt.fieldMappings.slice(rowIdx + 1)]
          : [
              ...tgt.fieldMappings.slice(0, rowIdx),
              attachRowUid(resultRow, rowUid),
              ...tgt.fieldMappings.slice(rowIdx + 1),
            ];
      const nextTargets = [...prev.targets];
      nextTargets[targetIdx] = { ...tgt, fieldMappings: nextMappings };
      const next: MappingJobDsl = { ...prev, targets: nextTargets };

      dslRef.current = next;
      setDsl(next);
      setDslVersionSeq((v) => v + 1);
      setServerLintResult((prevLint) => (prevLint ? null : prevLint));
      return next;
    },
    [syncHistoryMeta]
  );

  const refreshSourceColumnsRef = useRef(refreshSourceColumns);
  refreshSourceColumnsRef.current = refreshSourceColumns;
  const refreshTargetColumnsRef = useRef(refreshTargetColumns);
  refreshTargetColumnsRef.current = refreshTargetColumns;

  const handleUndo = useCallback(() => {
    const cur = dslRef.current;
    if (!cur || undoStackRef.current.length === 0) return;
    const prevSnapshot = undoStackRef.current.pop()!;
    redoStackRef.current.push(clonePreservingUids(cur));
    if (redoStackRef.current.length > MAX_UNDO_HISTORY) {
      redoStackRef.current.shift();
    }
    lastEditGroupRef.current = null;
    userTouchedRef.current = true;
    dslRef.current = prevSnapshot;
    setDsl(prevSnapshot);
    setDslVersionSeq((v) => v + 1);
    setServerLintResult((prevLint) => (prevLint ? null : prevLint));
    setActiveTargetIdx((idx) => Math.min(idx, Math.max(0, prevSnapshot.targets.length - 1)));
    setNewlyMatchedUids(new Set());
    if (viewModeRef.current === 'json') {
      setRawDslText(JSON.stringify(prevSnapshot, null, 2));
    }
    const curProj = projectRef.current;
    if (curProj) {
      if (buildSourceMetaSig(cur.source) !== buildSourceMetaSig(prevSnapshot.source)) {
        void refreshSourceColumnsRef.current(curProj, prevSnapshot);
      }
      if (buildTargetsMetaSig(cur.targets) !== buildTargetsMetaSig(prevSnapshot.targets)) {
        void refreshTargetColumnsRef.current(curProj, prevSnapshot.targets);
      }
    }
    syncHistoryMeta();
    message.info('已撤销上一步映射修改');
  }, [syncHistoryMeta]);

  const handleRedo = useCallback(() => {
    const cur = dslRef.current;
    if (!cur || redoStackRef.current.length === 0) return;
    const nextSnapshot = redoStackRef.current.pop()!;
    undoStackRef.current.push(clonePreservingUids(cur));
    if (undoStackRef.current.length > MAX_UNDO_HISTORY) {
      undoStackRef.current.shift();
    }
    lastEditGroupRef.current = null;
    userTouchedRef.current = true;
    dslRef.current = nextSnapshot;
    setDsl(nextSnapshot);
    setDslVersionSeq((v) => v + 1);
    setServerLintResult((prevLint) => (prevLint ? null : prevLint));
    setActiveTargetIdx((idx) => Math.min(idx, Math.max(0, nextSnapshot.targets.length - 1)));
    if (viewModeRef.current === 'json') {
      setRawDslText(JSON.stringify(nextSnapshot, null, 2));
    }
    const curProj = projectRef.current;
    if (curProj) {
      if (buildSourceMetaSig(cur.source) !== buildSourceMetaSig(nextSnapshot.source)) {
        void refreshSourceColumnsRef.current(curProj, nextSnapshot);
      }
      if (buildTargetsMetaSig(cur.targets) !== buildTargetsMetaSig(nextSnapshot.targets)) {
        void refreshTargetColumnsRef.current(curProj, nextSnapshot.targets);
      }
    }
    syncHistoryMeta();
    message.info('已重做映射修改');
  }, [syncHistoryMeta]);

  const handleReportExprValidation = useCallback(
    (
      key: string,
      meta: { scopeLabel: string; title: string; location: IssueLocation },
      report: ExpressionValidationReport | null
    ) => {
      // Do NOT clear cached validation when ExpressionEditor unmounts on cell blur / panel collapse
      // while the underlying DSL expression is still active and non-empty.
      if (report === null) {
        const liveDsl = dslRef.current;
        if (liveDsl) {
          if (key.startsWith('fm:')) {
            const [, tIdxStr, rowUid] = key.split(':');
            const tgt = liveDsl.targets?.[Number(tIdxStr)];
            const liveRow = tgt?.fieldMappings?.find((f) => getRowUid(f) === rowUid);
            if (liveRow && (liveRow.mode || '').toUpperCase() === 'EXPR' && Boolean(liveRow.expr?.trim())) {
              return;
            }
          } else if (key.startsWith('rc:')) {
            const tgt = liveDsl.targets?.[Number(key.slice(3))];
            const rc = (tgt?.routeCondition || '').trim();
            if (rc && rc.toLowerCase() !== 'true') {
              return;
            }
          } else if (key.startsWith('ctx:')) {
            const cv = liveDsl.contextVars?.[Number(key.slice(4))];
            if (cv && Boolean(cv.expr?.trim())) {
              return;
            }
          } else if (key === 'idmap:old') {
            if (liveDsl.idMappingOutput?.enabled && Boolean(liveDsl.idMappingOutput.oldKeyExpr?.trim())) {
              return;
            }
          } else if (key === 'idmap:new') {
            if (liveDsl.idMappingOutput?.enabled && Boolean(liveDsl.idMappingOutput.newKeyExpr?.trim())) {
              return;
            }
          }
        }
      }

      setExprValidations((prev) => {
        if (!report || report.severity === 'ok') {
          if (!(key in prev)) return prev;
          const next = { ...prev };
          delete next[key];
          return next;
        }
        const existing = prev[key];
        if (
          existing &&
          existing.severity === report.severity &&
          existing.message === report.message &&
          existing.scopeLabel === meta.scopeLabel &&
          existing.title === meta.title
        ) {
          return prev;
        }
        return {
          ...prev,
          [key]: {
            severity: report.severity,
            message: report.message,
            scopeLabel: meta.scopeLabel,
            title: meta.title,
            location: meta.location,
          },
        };
      });
    },
    []
  );

  // Debounce heavy DSL validation & JSON serialization so typing stays snappy
  useEffect(() => {
    if (!dsl) return;
    const timer = window.setTimeout(() => {
      setDebouncedDsl(dsl);
      const nextJson = JSON.stringify(dsl, null, 2);
      setSerializedPayload(nextJson);
      if (viewModeRef.current !== 'json') {
        currentPayloadRef.current = nextJson;
      }
    }, 220);
    return () => window.clearTimeout(timer);
  }, [dsl, dslVersionSeq]);

  // Live debounced JSON syntax validation when editing in JSON mode
  useEffect(() => {
    if (mappingViewMode !== 'json') {
      setJsonSyntaxError(null);
      return;
    }
    const timer = window.setTimeout(() => {
      try {
        JSON.parse(rawDslText);
        setJsonSyntaxError(null);
      } catch (e: unknown) {
        setJsonSyntaxError(e instanceof Error ? e.message : 'JSON 语法格式不正确');
      }
    }, 220);
    return () => window.clearTimeout(timer);
  }, [mappingViewMode, rawDslText]);

  const handleViewModeChange = (nextMode: 'table' | 'visual' | 'json') => {
    if (nextMode === 'json' && dslRef.current) {
      const formatted = JSON.stringify(dslRef.current, null, 2);
      setRawDslText(formatted);
      rawDslTextRef.current = formatted;
    } else if (mappingViewMode === 'json' && nextMode !== 'json') {
      try {
        const parsed = normalizeJobDsl(JSON.parse(rawDslTextRef.current));
        dslRef.current = parsed;
        setDsl(parsed);
        setDebouncedDsl(parsed);
        setJsonSyntaxError(null);
      } catch {
        message.error('当前 JSON 源码存在语法错误，请修正后再切换回可视化视图');
        return;
      }
    }
    setMappingViewMode(nextMode);
  };

  const currentTarget = dsl?.targets[activeTargetIdx] || dsl?.targets[0];
  const currentTargetTable = currentTarget?.table;
  const currentTargetColMetas = useMemo(
    () => (currentTargetTable ? targetColsMap[currentTargetTable] || [] : []),
    [currentTargetTable, targetColsMap]
  );

  const currentTargetColMetaMap = useMemo(() => {
    const m = new Map<string, ColumnMeta>();
    currentTargetColMetas.forEach((c) => m.set(c.name.toLowerCase(), c));
    return m;
  }, [currentTargetColMetas]);

  const dictSelectOptions = useMemo(
    () =>
      dicts.map((d) => ({
        value: d.dictCode || d.dictName,
        label: d.dictName,
      })),
    [dicts]
  );

  const liveMappingTopology = useMemo(() => computeLiveMappingTopology(dsl), [dsl]);

  const srcTableOptions = useMemo(() => buildTableSelectOptions(srcTables), [srcTables]);

  const tgtTableOptions = useMemo(() => buildTableSelectOptions(tgtTables), [tgtTables]);

  const srcTableCommentMap = useMemo(() => {
    const m: Record<string, string> = {};
    srcTables.forEach((t) => {
      if (t.comment) m[t.tableName.toLowerCase()] = t.comment;
    });
    return m;
  }, [srcTables]);

  const tgtTableCommentMap = useMemo(() => {
    const m: Record<string, string> = {};
    tgtTables.forEach((t) => {
      if (t.comment) m[t.tableName.toLowerCase()] = t.comment;
    });
    return m;
  }, [tgtTables]);

  const renderSrcTableLabel = useMemo(
    () => createTableLabelRender(srcTableCommentMap),
    [srcTableCommentMap]
  );

  const renderTgtTableLabel = useMemo(
    () => createTableLabelRender(tgtTableCommentMap),
    [tgtTableCommentMap]
  );

  const dictLookupMap = useMemo(() => buildDictLookupMap(dicts), [dicts]);

  const canFetchInlineSample = useCallback((d: MappingJobDsl | null): boolean => {
    if (!d || !d.source || !Array.isArray(d.targets) || d.targets.length === 0) return false;
    const mode = (d.source.mode || 'SINGLE').toUpperCase();
    if (mode === 'SINGLE' || mode === 'JOIN') {
      return Boolean(d.source.baseTable?.table?.trim());
    }
    if (mode === 'UNION') {
      return (d.source.unionSources || []).filter((u) => Boolean(u.table?.trim())).length >= 2;
    }
    if (mode === 'CUSTOM_SQL') {
      return Boolean(d.source.customSql?.trim());
    }
    return false;
  }, []);

  const fetchInlineSample = useCallback(
    async (
      targetJobId: string,
      dslSnap: MappingJobDsl,
      notify = false,
      overrideWhere?: string
    ) => {
      if (!canFetchInlineSample(dslSnap)) return;
      inlineSampleInitRef.current = true;
      const effectiveWhere = overrideWhere !== undefined ? overrideWhere : sampleSniperWhere;
      const reqSeq = ++inlineSampleSeqRef.current;
      setInlineSampleLoading(true);
      setInlineSampleError(null);
      try {
        const res = await api.dryRunJob(
          targetJobId,
          JSON.stringify(dslSnap),
          5,
          false,
          effectiveWhere.trim() ? { sampleWhere: effectiveWhere.trim() } : undefined
        );
        if (reqSeq !== inlineSampleSeqRef.current) return;
        setInlineSampleResult(res);
        // Automatically pick the most complete row (most non-null, non-empty columns)
        let bestIdx = 0;
        let bestScore = -1;
        res.sourceRows.forEach((row, idx) => {
          const score = Object.values(row || {}).reduce<number>((acc, val) => {
            if (val === null || val === undefined) return acc;
            if (typeof val === 'string' && val.trim() === '') return acc;
            return acc + 1;
          }, 0);
          if (score > bestScore) {
            bestScore = score;
            bestIdx = idx;
          }
        });
        setInlineSampleIdx(bestIdx);
        if (notify) {
          message.success(
            res.sourceRows.length > 0
              ? effectiveWhere.trim()
                ? `已按定向条件抓回 ${res.sourceRows.length} 条真实样本`
                : '已刷新实时样例'
              : effectiveWhere.trim()
                ? '当前定向 WHERE 条件未命中源表记录，请放宽条件'
                : '源表当前无样例数据'
          );
        }
      } catch (e: unknown) {
        if (reqSeq !== inlineSampleSeqRef.current) return;
        const msg = e instanceof Error ? e.message : '拉取实时样例失败';
        setInlineSampleError(msg);
        if (notify) {
          message.warning(`拉取样例失败：${msg}`);
        }
      } finally {
        if (reqSeq === inlineSampleSeqRef.current) {
          setInlineSampleLoading(false);
        }
      }
    },
    [canFetchInlineSample, sampleSniperWhere]
  );

  // Batch-validate all uncached EXPR formulas across targets in 1 HTTP call (eliminates N-request mount storm)
  // Waits for initial metadata readiness + 150ms debounce + payload signature dedup to prevent duplicate first-paint requests.
  useEffect(() => {
    if (!debouncedDsl || metaLoading) return;
    if (srcColumnsMetaSig && srcColumnsMetaSig !== buildSourceMetaSig(debouncedDsl.source)) {
      return;
    }
    const evaluateBatchResult = (
      res: { valid: boolean; severity: 'ok' | 'warning' | 'error'; message: string; variables?: string[] },
      ctx: ExpressionCompletionContextData
    ): { severity: 'error' | 'warning'; message: string } | null => {
      if (!res.valid || res.severity === 'error') {
        return { severity: 'error', message: res.message || '表达式语法错误' };
      }
      const unknown = findUnknownExprVariables(res.variables || [], ctx);
      if (unknown.length > 0) {
        return {
          severity: 'warning',
          message: `未在当前源表找到字段或别名：${unknown.slice(0, 3).join('、')}${unknown.length > 3 ? ' 等' : ''}`,
        };
      }
      if (res.severity === 'warning') {
        return { severity: 'warning', message: res.message };
      }
      return null;
    };

    const baseCtx: ExpressionCompletionContextData = {
      mode: 'expr',
      sourceMode: debouncedDsl.source?.mode || 'SINGLE',
      sourceColumns: srcColumns,
      contextVars: debouncedDsl.contextVars || [],
    };

    const activeFmKeys = new Set<string>();
    const toBatch: Array<{
      key: string;
      expr: string;
      mode: 'expr' | 'condition';
      ctx: ExpressionCompletionContextData;
      meta: { scopeLabel: string; title: string; location: IssueLocation };
    }> = [];
    const immediateUpdates: Record<string, ExprValidationEntry | null> = {};

    (debouncedDsl.targets || []).forEach((tgt, tIdx) => {
      const tScope = tgt.table?.trim() ? `目标表 ${tgt.table.trim()}` : `目标表 #${tIdx + 1}`;
      const tgtMetaList = tgt.table ? targetColsMap[tgt.table] || [] : [];
      const tgtMetaByLow = new Map<string, ColumnMeta>();
      tgtMetaList.forEach((c) => tgtMetaByLow.set(c.name.toLowerCase(), c));
      const seenTgt = new Set<string>();
      const tgtMappedCols: ExprSourceColumn[] = [];
      (tgt.fieldMappings || []).forEach((m) => {
        const cn = (m.targetCol || '').trim();
        if (!cn) return;
        const low = cn.toLowerCase();
        if (seenTgt.has(low)) return;
        seenTgt.add(low);
        const meta = tgtMetaByLow.get(low);
        tgtMappedCols.push({
          name: cn,
          comment: meta?.comment,
          nativeType: meta?.nativeType,
          canonicalType: meta?.canonicalType,
          length: meta?.length,
          charUsed: meta?.charUsed,
          precision: meta?.precision,
          scale: meta?.scale,
          nullable: meta?.nullable,
          primaryKey: meta?.primaryKey,
        });
      });
      const tgtCtx: ExpressionCompletionContextData = {
        ...baseCtx,
        targetColumns: tgtMappedCols,
        explodeItemAlias: tgt.rowExplode?.enabled ? tgt.rowExplode.itemAlias || 'item' : undefined,
      };
      (tgt.fieldMappings || []).forEach((fm, rIdx) => {
        if ((fm.mode || '').toUpperCase() !== 'EXPR' || !fm.expr?.trim()) return;
        const uid = getRowUid(fm);
        const key = `fm:${tIdx}:${uid}`;
        activeFmKeys.add(key);
        const expr = fm.expr.trim();
        const meta = {
          scopeLabel: `${tScope} · 第 ${rIdx + 1} 行`,
          title: `目标列「${fm.targetCol || rIdx + 1}」Aviator 表达式校验`,
          location: { area: 'field_mapping' as const, targetIdx: tIdx, rowIdx: rIdx, colField: 'source' as const },
        };
        const cached = getLocalExprValidationCache('expr', expr);
        if (cached) {
          const evaluated = evaluateBatchResult(cached, tgtCtx);
          immediateUpdates[key] = evaluated ? { ...evaluated, ...meta } : null;
        } else {
          toBatch.push({ key, expr, mode: 'expr', ctx: tgtCtx, meta });
        }
      });
    });

    setExprValidations((prev) => {
      let changed = false;
      const next = { ...prev };
      // Prune fm: validation entries whose row is no longer EXPR or has empty expr
      Object.keys(next).forEach((k) => {
        if (k.startsWith('fm:') && !activeFmKeys.has(k)) {
          delete next[k];
          changed = true;
        }
      });
      Object.entries(immediateUpdates).forEach(([k, val]) => {
        if (val === null) {
          if (k in next) {
            delete next[k];
            changed = true;
          }
        } else {
          const old = next[k];
          if (!old || old.severity !== val.severity || old.message !== val.message) {
            next[k] = val;
            changed = true;
          }
        }
      });
      return changed ? next : prev;
    });

    if (toBatch.length === 0) {
      batchValidateSeqRef.current += 1;
      lastValidatedExprSigRef.current = '';
      return;
    }
    const batchSig = toBatch.map((b) => `${b.key}\u0000${b.mode}\u0000${b.expr}`).join('\u0001');
    if (batchSig === lastValidatedExprSigRef.current) return;

    const timer = window.setTimeout(() => {
      if (batchSig === lastValidatedExprSigRef.current) return;
      lastValidatedExprSigRef.current = batchSig;
      const seq = ++batchValidateSeqRef.current;
      api
        .validateExprBatch(toBatch.map((b) => ({ key: b.key, expr: b.expr, mode: b.mode })))
        .then((resMap) => {
          if (seq !== batchValidateSeqRef.current || !resMap) return;
          const cacheEntries: Array<{ expr: string; result: CachedBatchExprValidation }> = [];
          const latestCols = srcColumnsRef.current;
          const latestDsl = dslRef.current;
          setExprValidations((prev) => {
            let changed = false;
            const next = { ...prev };
            toBatch.forEach((item) => {
              const r = resMap[item.key];
              if (!r) return;
              cacheEntries.push({ expr: item.expr, result: r });
              // Guard against applying stale async validation after row mode/expr already changed
              if (item.key.startsWith('fm:') && latestDsl) {
                const [, tIdxStr, rowUid] = item.key.split(':');
                const liveTgt = latestDsl.targets?.[Number(tIdxStr)];
                const liveFm = liveTgt?.fieldMappings?.find((f) => getRowUid(f) === rowUid);
                if (!liveFm || (liveFm.mode || '').toUpperCase() !== 'EXPR' || (liveFm.expr || '').trim() !== item.expr) {
                  if (item.key in next) {
                    delete next[item.key];
                    changed = true;
                  }
                  return;
                }
              }
              const evaluated = evaluateBatchResult(r, { ...item.ctx, sourceColumns: latestCols });
              if (!evaluated) {
                if (item.key in next) {
                  delete next[item.key];
                  changed = true;
                }
              } else {
                const old = next[item.key];
                if (!old || old.severity !== evaluated.severity || old.message !== evaluated.message) {
                  next[item.key] = {
                    severity: evaluated.severity,
                    message: evaluated.message,
                    scopeLabel: item.meta.scopeLabel,
                    title: item.meta.title,
                    location: item.meta.location,
                  };
                  changed = true;
                }
              }
            });
            return changed ? next : prev;
          });
          if (cacheEntries.length > 0) {
            setLocalExprValidationCache('expr', cacheEntries);
          }
        })
        .catch(() => {
          if (lastValidatedExprSigRef.current === batchSig) {
            lastValidatedExprSigRef.current = '';
          }
          // non-blocking
        });
    }, 150);

    return () => window.clearTimeout(timer);
  }, [debouncedDsl, srcColumns, srcColumnsMetaSig, metaLoading]);

  // Signature for server-side DryRun refresh: only depends on server-evaluated fields (avoids JSON.stringify on every DIRECT/CONST keystroke)
  const inlineSampleServerSig = useMemo(() => {
    if (!debouncedDsl) return '';
    return JSON.stringify({
      source: debouncedDsl.source,
      contextVars: debouncedDsl.contextVars,
      idMappingOutput: debouncedDsl.idMappingOutput,
      targets: (debouncedDsl.targets || []).map((t) => ({
        targetId: t.targetId,
        table: t.table,
        routeCondition: t.routeCondition,
        rowExplode: t.rowExplode,
        exprs: (t.fieldMappings || [])
          .filter((fm) => (fm.mode || '').toUpperCase() === 'EXPR')
          .map((fm) => `${fm.targetCol}:${fm.expr || ''}`),
      })),
    });
  }, [debouncedDsl]);

  useEffect(() => {
    inlineSampleInitRef.current = false;
    lastInlineSampleSigRef.current = '';
    setInlineSampleResult(null);
    setInlineSampleError(null);
    setInlineSampleIdx(0);
    setSampleSniperWhere('');
    setSampleSniperDraft('');
    setPinnedSampleRows([]);
    setDirtyEvalResult(null);
    setSchemaDriftDismissed(false);
  }, [job?.id]);

  // Black-Tech 1: Real backend TransformEngine evaluation loop on failing Dirty Samples
  useEffect(() => {
    if (!dirtySampleMode || !job?.id || !debouncedDsl || !recentDirty?.samples?.length) {
      return;
    }
    const dirtySourceRows = recentDirty.samples
      .map((s) => s.sourceRow)
      .filter((r): r is Record<string, unknown> => Boolean(r));
    if (dirtySourceRows.length === 0) return;
    const seq = ++dirtyEvalSeqRef.current;
    const timer = window.setTimeout(async () => {
      try {
        const res = await api.dryRunJob(
          job.id,
          JSON.stringify(debouncedDsl),
          dirtySourceRows.length,
          false,
          { customSourceRows: dirtySourceRows }
        );
        if (seq === dirtyEvalSeqRef.current) {
          setDirtyEvalResult(res);
        }
      } catch {
        // non-blocking fallback to instant client eval
      }
    }, 550);
    return () => window.clearTimeout(timer);
  }, [dirtySampleMode, job?.id, debouncedDsl, recentDirty]);

  useEffect(() => {
    if (loading || !inlineSampleEnabled || !job?.id || !dsl || !inlineSampleServerSig) return;
    if (!canFetchInlineSample(dsl)) return;
    if (!inlineSampleInitRef.current) {
      // Stagger initial auto dry-run: wait for high-priority source/target column metadata first, then +250ms to avoid DB connection pool contention
      if (metaLoading) return;
      const initTimer = window.setTimeout(() => {
        if (dslRef.current && jobRef.current?.id === job.id) {
          inlineSampleInitRef.current = true;
          lastInlineSampleSigRef.current = inlineSampleServerSig;
          void fetchInlineSample(job.id, dslRef.current, false);
        }
      }, 250);
      return () => window.clearTimeout(initTimer);
    }
    if (lastInlineSampleSigRef.current === inlineSampleServerSig) return;
    const timer = window.setTimeout(() => {
      if (dslRef.current && jobRef.current?.id === job.id) {
        lastInlineSampleSigRef.current = inlineSampleServerSig;
        void fetchInlineSample(job.id, dslRef.current, false);
      }
    }, 1100);
    return () => window.clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [loading, inlineSampleEnabled, job?.id, inlineSampleServerSig, metaLoading, canFetchInlineSample, fetchInlineSample]);

  const activeSampleSourceRow = dirtySampleMode
    ? recentDirty?.samples?.[dirtySampleIdx]?.sourceRow
    : inlineSampleResult?.sourceRows?.[inlineSampleIdx];

  const activeDirtySampleItem = dirtySampleMode
    ? recentDirty?.samples?.[dirtySampleIdx]
    : undefined;

  const {
    activeSampleTargetRow,
    activeSampleExplodedRows,
    activeSampleSkippedByRoute,
    activeSampleMatchedTarget,
    activeSampleColErrorMap,
  } = useMemo(() => {
    const errMap = new Map<string, string>();
    const activeResult = dirtySampleMode ? dirtyEvalResult : inlineSampleResult;
    const activeRowIdx = dirtySampleMode ? dirtySampleIdx : inlineSampleIdx;
    if (!activeResult || !currentTarget) {
      return {
        activeSampleTargetRow: undefined,
        activeSampleExplodedRows: undefined,
        activeSampleSkippedByRoute: false,
        activeSampleMatchedTarget: undefined,
        activeSampleColErrorMap: errMap,
      };
    }
    const targetEntries = Object.values(activeResult.targets || {});
    const matchedTarget =
      (currentTarget.targetId && activeResult.targets?.[currentTarget.targetId]) ||
      targetEntries.find(
        (t) =>
          (t.tableName || '').toLowerCase() === (currentTarget.table || '').toLowerCase()
      );
    const matchedId = matchedTarget?.targetId || currentTarget.targetId;
    const targetOneBasedRow = activeRowIdx + 1;
    (activeResult.errors || []).forEach((err) => {
      if (err.rowIndex !== targetOneBasedRow) return;
      if (matchedId && err.targetId && err.targetId !== matchedId) return;
      if (err.columnName) {
        const key = err.columnName.toLowerCase();
        if (!errMap.has(key)) {
          errMap.set(key, err.message);
        }
      }
    });

    const bySource = matchedTarget?.previewRowsBySourceRow;
    const skippedList = matchedTarget?.skippedSourceRows || [];
    const explicitlySkipped = skippedList.includes(activeRowIdx);
    if (explicitlySkipped) {
      return {
        activeSampleTargetRow: undefined,
        activeSampleExplodedRows: undefined,
        activeSampleSkippedByRoute: true,
        activeSampleMatchedTarget: matchedTarget,
        activeSampleColErrorMap: errMap,
      };
    }
    if (bySource && typeof bySource === 'object') {
      const bucket = bySource[String(activeRowIdx)];
      if (bucket && bucket.length > 0) {
        return {
          activeSampleTargetRow: bucket[0],
          activeSampleExplodedRows: bucket.length > 1 ? bucket : undefined,
          activeSampleSkippedByRoute: false,
          activeSampleMatchedTarget: matchedTarget,
          activeSampleColErrorMap: errMap,
        };
      }
      return {
        activeSampleTargetRow: undefined,
        activeSampleExplodedRows: undefined,
        activeSampleSkippedByRoute: false,
        activeSampleMatchedTarget: matchedTarget,
        activeSampleColErrorMap: errMap,
      };
    }

    return {
      activeSampleTargetRow: matchedTarget?.previewRows?.[activeRowIdx],
      activeSampleExplodedRows: undefined,
      activeSampleSkippedByRoute: false,
      activeSampleMatchedTarget: matchedTarget,
      activeSampleColErrorMap: errMap,
    };
  }, [inlineSampleResult, currentTarget, inlineSampleIdx, dirtySampleMode, dirtyEvalResult, dirtySampleIdx]);

  const sourceProfileByCol = useMemo(() => {
    const map = new Map<string, SourceColumnProfile>();
    if (!sourceProfile?.columns) return map;
    Object.entries(sourceProfile.columns).forEach(([k, v]) => {
      map.set(k.toLowerCase(), v);
      const dot = k.indexOf('.');
      if (dot > 0) {
        const bare = k.slice(dot + 1).toLowerCase();
        if (!map.has(bare)) map.set(bare, v);
      }
    });
    return map;
  }, [sourceProfile]);

  const handleProfileSource = async () => {
    if (!project || !dsl) return;
    if (!canFetchInlineSample(dsl)) {
      message.warning('请先配置老表来源后再执行采样画像');
      return;
    }
    setProfilingSource(true);
    try {
      const res = await api.profileSource(project.id, dsl.source, 500);
      setSourceProfile(res);
      const dictCands = res.columnList.filter((c) => c.dictCandidate).length;
      const dirtyCols = res.columnList.filter(
        (c) => c.hasNulChar || c.hasLeadingOrTrailingSpace || c.hasNewline || c.hasMixedDateFormats
      ).length;
      message.success(
        `源表采样画像完成：共分析 ${res.sampledRows} 行（${res.elapsedMs}ms），发现 ${dictCands} 个字典候选列、${dirtyCols} 个异常字符列`
      );
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '源表采样画像失败');
    } finally {
      setProfilingSource(false);
    }
  };

  const handleLoadProjectMemory = useCallback(async () => {
    if (!projectId || loadingMemory) return;
    if (projectMemory) return;
    setLoadingMemory(true);
    try {
      const res = await api.getProjectMappingMemory(projectId, jobId);
      setProjectMemory(res);
    } catch {
      // ignore quietly
    } finally {
      setLoadingMemory(false);
    }
  }, [projectId, jobId, loadingMemory, projectMemory]);

  const handleApplyRuleTemplates = useCallback(
    (specs: FieldMappingSpec[], label: string) => {
      if (!specs.length) return;
      updateDsl((draft) => {
        const tgt = draft.targets[activeTargetIdx];
        if (!tgt) return draft;
        const byCol = new Map(tgt.fieldMappings.map((f, i) => [f.targetCol.toLowerCase(), i]));
        specs.forEach((spec) => {
          const idx = byCol.get(spec.targetCol.toLowerCase());
          if (idx !== undefined) {
            const existing = tgt.fieldMappings[idx];
            tgt.fieldMappings[idx] = attachRowUid({ ...existing, ...spec }, getRowUid(existing));
          } else {
            tgt.fieldMappings.push({ ...spec });
          }
        });
        return draft;
      });
      message.success(`${label}（可按 Ctrl+Z 撤销）`);
    },
    [activeTargetIdx, updateDsl]
  );

  const handleDictUpdated = useCallback((updated: DictGroupVo) => {
    setDicts((prev) => {
      const idx = prev.findIndex((d) => d.id === updated.id);
      if (idx >= 0) {
        const next = [...prev];
        next[idx] = updated;
        return next;
      }
      return [updated, ...prev];
    });
  }, []);

  // Reset / prune multi-selected field UIDs on target switch or row deletions
  useEffect(() => {
    setSelectedFieldUids([]);
  }, [activeTargetIdx, job?.id]);

  useEffect(() => {
    if (!currentTarget || selectedFieldUids.length === 0) return;
    const validSet = new Set((currentTarget.fieldMappings || []).map((fm) => getRowUid(fm)));
    setSelectedFieldUids((prev) => {
      const next = prev.filter((id) => validSet.has(id));
      return next.length === prev.length ? prev : next;
    });
  }, [currentTarget?.fieldMappings, selectedFieldUids.length]);

  const canDragReorder = !fieldSearch.trim() && fieldFilterStatus === 'all' && fieldSortMode === 'default';

  const handleReorderFieldRow = useCallback(
    (fromUid: string, toUid: string, position: 'top' | 'bottom') => {
      if (!fromUid || !toUid || fromUid === toUid) return;
      updateDsl((d) => {
        const list = d.targets[activeTargetIdx]?.fieldMappings;
        if (!list) return d;
        const fromIdx = list.findIndex((fm) => getRowUid(fm) === fromUid);
        const toIdx = list.findIndex((fm) => getRowUid(fm) === toUid);
        if (fromIdx < 0 || toIdx < 0 || fromIdx === toIdx) return d;
        const [moved] = list.splice(fromIdx, 1);
        let insertIdx = toIdx > fromIdx ? toIdx - 1 : toIdx;
        if (position === 'bottom') insertIdx += 1;
        list.splice(insertIdx, 0, moved);
        return d;
      });
    },
    [activeTargetIdx, updateDsl]
  );

  const handleSortByPhysicalOrder = useCallback(() => {
    if (!currentTarget || currentTarget.fieldMappings.length <= 1) {
      message.info('当前映射行数量不足，无需重排');
      return;
    }
    if (currentTargetColMetas.length === 0) {
      message.warning('尚未加载目标表物理列元数据，请先点击「刷新表结构」');
      return;
    }
    const orderMap = new Map<string, number>();
    currentTargetColMetas.forEach((c, idx) => {
      orderMap.set(c.name.toLowerCase(), idx);
    });
    const currentOrder = currentTarget.fieldMappings.map((fm) => getRowUid(fm));
    let movedCount = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings;
      if (!list) return d;
      const indexed = list.map((fm, origIdx) => ({
        fm,
        origIdx,
        rank: fm.targetCol ? (orderMap.get(fm.targetCol.toLowerCase()) ?? Number.MAX_SAFE_INTEGER) : Number.MAX_SAFE_INTEGER,
      }));
      indexed.sort((a, b) => (a.rank !== b.rank ? a.rank - b.rank : a.origIdx - b.origIdx));
      const nextList = indexed.map((x) => x.fm);
      nextList.forEach((fm, i) => {
        if (getRowUid(fm) !== currentOrder[i]) movedCount += 1;
      });
      d.targets[activeTargetIdx].fieldMappings = nextList;
      return d;
    });
    if (movedCount === 0) {
      message.info('当前字段映射已与目标表物理列顺序一致');
    } else {
      message.success(`已按目标表物理列顺序重排（可按 Ctrl+Z 撤销）`);
    }
  }, [activeTargetIdx, currentTarget, currentTargetColMetas, updateDsl]);

  const handleBatchAddTransforms = (rules: string[]) => {
    const cleanRules = rules.map((r) => r.trim()).filter(Boolean);
    const selSet = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (cleanRules.length === 0 || selSet.size === 0) {
      message.warning('请先选择至少 1 条清洗规则');
      return;
    }
    let updated = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!selSet.has(getRowUid(row))) return;
        const mode = (row.mode || 'DIRECT').toUpperCase();
        if (mode === 'CONST' || mode === 'DICT') return;
        const existing = Array.isArray(row.transforms) ? [...row.transforms] : [];
        const existingUpper = new Set(existing.map((x) => x.toUpperCase()));
        let rowChanged = false;
        cleanRules.forEach((r) => {
          if (!existingUpper.has(r.toUpperCase())) {
            existing.push(r);
            existingUpper.add(r.toUpperCase());
            rowChanged = true;
          }
        });
        if (rowChanged) {
          row.transforms = existing;
          updated += 1;
        }
      });
      return d;
    });
    setBatchTransformOpen(false);
    setBatchTransformsDraft([]);
    message.success(
      updated > 0
        ? `已为 ${updated} 个所选字段追加清洗规则（可按 Ctrl+Z 撤销）`
        : '所选字段均已包含这些规则（或为常量/字典行已跳过）'
    );
  };

  const handleBatchClearTransforms = () => {
    const selSet = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (selSet.size === 0) return;
    let cleared = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!selSet.has(getRowUid(row))) return;
        if (row.transforms && row.transforms.length > 0) {
          row.transforms = [];
          cleared += 1;
        }
      });
      return d;
    });
    setBatchTransformOpen(false);
    message.info(
      cleared > 0
        ? `已清空 ${cleared} 个所选字段的清洗规则（可按 Ctrl+Z 撤销）`
        : '所选字段当前均无清洗规则'
    );
  };

  const handleBatchSetDefaultVal = () => {
    const selSet = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (selSet.size === 0) return;
    let updated = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!selSet.has(getRowUid(row))) return;
        const mode = (row.mode || 'DIRECT').toUpperCase();
        if (mode === 'CONST') {
          row.constVal = batchDefaultValDraft;
          updated += 1;
        } else {
          row.defaultVal = batchDefaultValDraft;
          updated += 1;
        }
      });
      return d;
    });
    setBatchDefaultValOpen(false);
    setBatchDefaultValDraft('');
    message.success(`已为 ${updated} 个所选字段设置默认值（可按 Ctrl+Z 撤销）`);
  };

  const handleBatchSetExceedLen = (policy: 'TRUNCATE' | 'ERROR') => {
    const selSet = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (selSet.size === 0) return;
    let changed = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!selSet.has(getRowUid(row))) return;
        if ((row.onExceedLen || 'ERROR') !== policy) {
          row.onExceedLen = policy;
          changed += 1;
        }
      });
      return d;
    });
    message.success(
      changed > 0
        ? `已将 ${changed} 个所选字段设为「${policy === 'TRUNCATE' ? '超长自动截断' : '超长按报错拦截'}」`
        : '所选字段均已处于该超长策略'
    );
  };

  const handleBatchSetReviewStatus = (status: 'PENDING' | 'CONFIRMED') => {
    const selSet = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (selSet.size === 0) return;
    const curList = dslRef.current?.targets[activeTargetIdx]?.fieldMappings || [];
    const targetCount = curList.filter(
      (row) => selSet.has(getRowUid(row)) && normalizeFieldReviewStatus(row.reviewStatus) !== status
    ).length;
    if (targetCount === 0) {
      message.info(
        status === 'PENDING' ? '所选字段均已处于「待确认」状态' : '所选字段均已处于「已确认」状态'
      );
      return;
    }
    const nowTs = nowReviewTimestamp();
    let changed = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!selSet.has(getRowUid(row))) return;
        const curStatus = normalizeFieldReviewStatus(row.reviewStatus);
        if (curStatus !== status) {
          row.reviewStatus = status;
          const hasRem = Boolean((row.remark || '').trim());
          row.remarkUpdatedAt = status !== 'CONFIRMED' || hasRem ? nowTs : undefined;
          changed += 1;
        }
      });
      return d;
    });
    message.success(
      status === 'PENDING'
        ? `已将 ${changed} 个所选字段标为「待确认」（可按 Ctrl+Z 撤销）`
        : `已将 ${changed} 个所选字段标为「已确认」（保留原有批注，可按 Ctrl+Z 撤销）`
    );
  };

  const handleBatchClearReviewRemarks = () => {
    const selSet = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (selSet.size === 0) return;
    const curList = dslRef.current?.targets[activeTargetIdx]?.fieldMappings || [];
    const targetCount = curList.filter(
      (row) =>
        selSet.has(getRowUid(row)) &&
        (Boolean(row.remark?.trim()) ||
          normalizeFieldReviewStatus(row.reviewStatus) !== 'CONFIRMED' ||
          Boolean(row.remarkUpdatedAt))
    ).length;
    if (targetCount === 0) {
      message.info('所选字段当前均已确认且无批注');
      return;
    }
    let cleared = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!selSet.has(getRowUid(row))) return;
        const hasSomething =
          Boolean(row.remark?.trim()) ||
          normalizeFieldReviewStatus(row.reviewStatus) !== 'CONFIRMED' ||
          Boolean(row.remarkUpdatedAt);
        if (hasSomething) {
          row.reviewStatus = 'CONFIRMED';
          delete row.remark;
          delete row.remarkUpdatedAt;
          cleared += 1;
        }
      });
      return d;
    });
    message.success(`已清空 ${cleared} 个所选字段的批注并重置为「已确认」（可按 Ctrl+Z 撤销）`);
  };

  const handleBatchDeleteSelected = () => {
    const selSet = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (selSet.size === 0) return;
    let removed = 0;
    const next = updateDsl((d) => {
      const before = d.targets[activeTargetIdx]?.fieldMappings || [];
      const kept = before.filter((row) => {
        if (selSet.has(getRowUid(row))) {
          removed += 1;
          return false;
        }
        return true;
      });
      d.targets[activeTargetIdx].fieldMappings = kept;
      if (removed > 0) {
        cleanupManagedContextVarsAfterTargetRemoval(d);
      }
      return d;
    });
    if (next && removed > 0) {
      setDebouncedDsl(next);
      setExprValidations((prev) => {
        let changed = false;
        const copy = { ...prev };
        selSet.forEach((u) => {
          const k = `fm:${activeTargetIdx}:${u}`;
          if (k in copy) {
            delete copy[k];
            changed = true;
          }
        });
        return changed ? copy : prev;
      });
    }
    setSelectedFieldUids((prev) => prev.filter((u) => !selSet.has(u)));
    if (removed > 0) {
      message.success(`已删除 ${removed} 行字段映射（可按 Ctrl+Z 立即撤销）`);
    }
  };

  const srcColMetaMap = useMemo(() => {
    const m = new Map<string, SourceColItem>();
    srcColumns.forEach((c) => {
      m.set(c.name.toLowerCase(), c);
      const dotIdx = c.name.indexOf('.');
      if (dotIdx >= 0) {
        const bare = c.name.slice(dotIdx + 1).toLowerCase();
        if (!m.has(bare)) m.set(bare, c);
      }
    });
    return m;
  }, [srcColumns]);

  const sourceColCommentsRecord = useMemo(() => {
    const rec: Record<string, string> = {};
    srcColumns.forEach((c) => {
      if (!c.comment) return;
      rec[c.name.toLowerCase()] = c.comment;
      const dotIdx = c.name.indexOf('.');
      if (dotIdx >= 0) {
        const bare = c.name.slice(dotIdx + 1).toLowerCase();
        if (!rec[bare]) rec[bare] = c.comment;
      }
    });
    return rec;
  }, [srcColumns]);

  const targetColCommentsRecord = useMemo(() => {
    const rec: Record<string, Record<string, string>> = {};
    Object.entries(targetColsMap).forEach(([tbl, cols]) => {
      const inner: Record<string, string> = {};
      cols.forEach((c) => {
        if (c.comment) inner[c.name.toLowerCase()] = c.comment;
      });
      rec[tbl.toLowerCase()] = inner;
    });
    return rec;
  }, [targetColsMap]);

  // Stabilize column-usage sets by signature string so editing expr/constVal/defaultVal/transforms never rebuilds 300+ Select options
  const usedSourceColSig = useMemo(() => {
    const parts: string[] = [];
    const isSingle = dsl?.source.mode === 'SINGLE';
    (currentTarget?.fieldMappings || []).forEach((fm) => {
      const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT').toUpperCase();
      if ((mode === 'DIRECT' || mode === 'DICT') && fm.sourceCol?.trim()) {
        const low = fm.sourceCol.trim().toLowerCase();
        parts.push(low);
        if (isSingle && low.includes('.')) {
          parts.push(low.slice(low.indexOf('.') + 1));
        }
      }
    });
    return parts.join('\u0001');
  }, [currentTarget?.fieldMappings, dsl?.source.mode]);

  const usedSourceColSet = useMemo(
    () => new Set(usedSourceColSig ? usedSourceColSig.split('\u0001') : []),
    [usedSourceColSig]
  );

  const srcColumnOptions = useMemo(() => {
    const isSingle = dsl?.source.mode === 'SINGLE';
    return buildColumnSelectOptions(
      srcColumns.map((c) => {
        const bare = c.name.includes('.') ? c.name.slice(c.name.indexOf('.') + 1) : c.name;
        const isUsed =
          usedSourceColSet.has(c.name.toLowerCase()) ||
          (isSingle && usedSourceColSet.has(bare.toLowerCase()));
        return {
          value: c.name,
          displayName: isSingle ? bare : c.name,
          nativeType: c.nativeType,
          canonicalType: c.canonicalType,
          length: c.length,
          precision: c.precision,
          scale: c.scale,
          nullable: c.nullable,
          primaryKey: c.primaryKey,
          comment: isUsed ? (c.comment ? `[已使用] ${c.comment}` : '已使用') : c.comment,
        };
      })
    );
  }, [srcColumns, dsl?.source.mode, usedSourceColSet]);

  const mappedTargetColSig = useMemo(() => {
    const parts: string[] = [];
    (currentTarget?.fieldMappings || []).forEach((fm) => {
      if (fm.targetCol?.trim()) parts.push(fm.targetCol.trim().toLowerCase());
    });
    return parts.join('\u0001');
  }, [currentTarget?.fieldMappings]);

  const mappedTargetColSet = useMemo(
    () => new Set(mappedTargetColSig ? mappedTargetColSig.split('\u0001') : []),
    [mappedTargetColSig]
  );

  const targetColumnOptions = useMemo(
    () =>
      buildGroupedTargetColumnOptions(
        currentTargetColMetas.map((c) => ({
          value: c.name,
          displayName: c.name,
          nativeType: c.nativeType,
          canonicalType: c.canonicalType,
          length: c.length,
          precision: c.precision,
          scale: c.scale,
          nullable: c.nullable,
          primaryKey: c.primaryKey,
          comment: c.comment,
        })),
        mappedTargetColSet
      ),
    [currentTargetColMetas, mappedTargetColSet]
  );

  const mappingProgress = useMemo(() => {
    const total = currentTargetColMetas.length;
    if (total === 0) {
      return { mapped: 0, total: 0, missingRequired: 0, percent: 0 };
    }
    const pkMode = currentTarget?.pkStrategy?.mode || 'KEEP_SOURCE';
    let mapped = 0;
    let missingReq = 0;
    currentTargetColMetas.forEach((c) => {
      if (mappedTargetColSet.has(c.name.toLowerCase())) {
        mapped += 1;
      } else if (c.nullable === false && !(c.primaryKey && pkMode === 'ALLOC_AUTO_INC')) {
        missingReq += 1;
      }
    });
    return {
      mapped,
      total,
      missingRequired: missingReq,
      percent: Math.round((mapped / total) * 100),
    };
  }, [currentTargetColMetas, mappedTargetColSet, currentTarget?.pkStrategy?.mode]);

  const validationSummary: MappingValidationSummary = useMemo(() => {
    const baseDsl = debouncedDsl;
    if (!baseDsl) {
      return {
        issues: [],
        errors: [],
        warnings: [],
        fieldIssuesByKey: new Map(),
        targetIssuesByIdx: new Map(),
        missingNotNullByTarget: new Map(),
      };
    }
    const isSrcColumnsAligned =
      !srcColumnsMetaSig || srcColumnsMetaSig === buildSourceMetaSig(baseDsl.source);
    const base = validateMappingDsl({
      dsl: baseDsl,
      srcColumns: isSrcColumnsAligned ? srcColumns : [],
      targetColsMap,
      unionTableColsMap,
      tgtTables,
      dicts,
    });

    // Clone maps so we can safely merge backend Aviator validation + live JSON syntax errors
    const issues = [...base.issues];
    const errors = [...base.errors];
    const warnings = [...base.warnings];
    const fieldIssuesByKey = new Map<string, MappingValidationIssue[]>();
    base.fieldIssuesByKey.forEach((v, k) => fieldIssuesByKey.set(k, [...v]));
    const targetIssuesByIdx = new Map<number, MappingValidationIssue[]>();
    base.targetIssuesByIdx.forEach((v, k) => targetIssuesByIdx.set(k, [...v]));

    const pushMerged = (iss: MappingValidationIssue) => {
      issues.push(iss);
      if (iss.severity === 'error') errors.push(iss);
      else warnings.push(iss);
      if (iss.location.area === 'field_mapping') {
        const k = `${iss.location.targetIdx}:${iss.location.rowIdx}`;
        const arr = fieldIssuesByKey.get(k) || [];
        arr.push(iss);
        fieldIssuesByKey.set(k, arr);
      }
      if ('targetIdx' in iss.location) {
        const arr = targetIssuesByIdx.get(iss.location.targetIdx) || [];
        arr.push(iss);
        targetIssuesByIdx.set(iss.location.targetIdx, arr);
      }
    };

    // Merge live JSON syntax error when in JSON view mode
    if (mappingViewMode === 'json' && jsonSyntaxError) {
      pushMerged({
        id: 'JSON_SYNTAX_ERROR',
        severity: 'error',
        code: 'JSON_SYNTAX_ERROR',
        scopeLabel: 'JSON 源码',
        title: 'JSON DSL 语法错误',
        detail: jsonSyntaxError,
        location: { area: 'source', field: 'json' },
      });
    }

    // Build active keys set to prevent stale expression reports from deleted rows/targets
    const liveTargets = baseDsl.targets || [];
    Object.entries(exprValidations).forEach(([key, entry]) => {
      let resolvedLoc: IssueLocation | null = null;
      let scopeLabel = entry.scopeLabel;
      let title = entry.title;
      let effectiveSeverity = entry.severity;

      if (key.startsWith('fm:')) {
        const [, tIdxStr, rowUid] = key.split(':');
        const tIdx = Number(tIdxStr);
        const tgt = liveTargets[tIdx];
        if (!tgt) return;
        const rIdx = (tgt.fieldMappings || []).findIndex((fm) => getRowUid(fm) === rowUid);
        if (rIdx < 0) return;
        const fm = tgt.fieldMappings[rIdx];
        if (fm.mode !== 'EXPR' || !fm.expr?.trim()) return;
        const isPendingTarget = !fm.targetCol?.trim();
        if (isPendingTarget && effectiveSeverity === 'error') {
          effectiveSeverity = 'warning';
        }
        const tScope = tgt.table?.trim() ? `目标表 ${tgt.table.trim()}` : `目标表 #${tIdx + 1}`;
        scopeLabel = `${tScope} · 第 ${rIdx + 1} 行`;
        title = isPendingTarget
          ? `第 ${rIdx + 1} 行（待评估）Aviator 表达式风险提醒`
          : `目标列「${fm.targetCol}」Aviator 表达式${effectiveSeverity === 'error' ? '语法错误' : '风险提醒'}`;
        resolvedLoc = { area: 'field_mapping', targetIdx: tIdx, rowIdx: rIdx, colField: 'source' };
        // Deduplicate if static checker already raised FIELD_EXPR_SYNTAX on this row
        const existingRowIssues = fieldIssuesByKey.get(`${tIdx}:${rIdx}`) || [];
        if (
          entry.severity === 'error' &&
          existingRowIssues.some((x) => x.code === 'FIELD_EXPR_SYNTAX')
        ) {
          return;
        }
      } else if (key.startsWith('rc:')) {
        const tIdx = Number(key.slice(3));
        const tgt = liveTargets[tIdx];
        if (!tgt || !tgt.routeCondition?.trim() || tgt.routeCondition.trim().toLowerCase() === 'true') return;
        const existingTgtIssues = targetIssuesByIdx.get(tIdx) || [];
        if (
          entry.severity === 'error' &&
          existingTgtIssues.some((x) => x.code === 'ROUTE_COND_SYNTAX' && x.severity === 'error')
        ) {
          return;
        }
        resolvedLoc = { area: 'target', targetIdx: tIdx, field: 'routeCondition' };
      } else if (key.startsWith('ctx:')) {
        const cIdx = Number(key.slice(4));
        const cv = (baseDsl.contextVars || [])[cIdx];
        if (!cv || !cv.expr?.trim()) return;
        if (
          entry.severity === 'error' &&
          base.errors.some(
            (x) =>
              x.code === 'CTX_VAR_EXPR_SYNTAX' &&
              x.location.area === 'source_advanced' &&
              x.location.index === cIdx
          )
        ) {
          return;
        }
        resolvedLoc = { area: 'source_advanced', field: 'contextVars', index: cIdx };
      } else if (key === 'idmap:old' || key === 'idmap:new') {
        if (!baseDsl.idMappingOutput?.enabled) return;
        const val = key === 'idmap:old' ? baseDsl.idMappingOutput.oldKeyExpr : baseDsl.idMappingOutput.newKeyExpr;
        if (!val?.trim()) return;
        resolvedLoc = { area: 'source_advanced', field: 'idMappingOutput' };
      }

      if (resolvedLoc) {
        pushMerged({
          id: `EXPR_LIVE_${key}`,
          severity: effectiveSeverity,
          code: 'EXPR_LIVE_VALIDATION',
          scopeLabel,
          title,
          detail: entry.message,
          location: resolvedLoc,
        });
      }
    });

    return {
      issues,
      errors,
      warnings,
      fieldIssuesByKey,
      targetIssuesByIdx,
      missingNotNullByTarget: base.missingNotNullByTarget,
    };
  }, [
    debouncedDsl,
    srcColumns,
    srcColumnsMetaSig,
    targetColsMap,
    unionTableColsMap,
    tgtTables,
    dicts,
    exprValidations,
    mappingViewMode,
    jsonSyntaxError,
  ]);

  const validationSummaryRef = useRef<MappingValidationSummary>(validationSummary);
  validationSummaryRef.current = validationSummary;

  // Map field issues by stable row UID (`${targetIdx}:${uid}`) to eliminate 220ms index drift after delete/reorder
  const fieldIssuesByUid = useMemo(() => {
    const out = new Map<string, MappingValidationIssue[]>();
    const baseDsl = debouncedDsl;
    if (!baseDsl) return out;
    validationSummary.fieldIssuesByKey.forEach((arr, key) => {
      const [tIdxStr, rIdxStr] = key.split(':');
      const tIdx = Number(tIdxStr);
      const rIdx = Number(rIdxStr);
      const fm = baseDsl.targets?.[tIdx]?.fieldMappings?.[rIdx];
      if (!fm) return;
      const uidKey = `${tIdx}:${getRowUid(fm)}`;
      const existing = out.get(uidKey);
      if (existing) {
        out.set(uidKey, [...existing, ...arr]);
      } else {
        out.set(uidKey, arr);
      }
    });
    return out;
  }, [validationSummary.fieldIssuesByKey, debouncedDsl]);

  const currentMissingNotNullCols = useMemo(
    () => validationSummary.missingNotNullByTarget.get(activeTargetIdx) || [],
    [validationSummary, activeTargetIdx]
  );

  const flashSectionById = (
    sectionId: string,
    options?: { scrollTargetId?: string; block?: ScrollLogicalPosition; waitForTargetMs?: number }
  ) => {
    setFlashingSection(sectionId);
    if (sectionFlashTimerRef.current) window.clearTimeout(sectionFlashTimerRef.current);
    sectionFlashTimerRef.current = window.setTimeout(() => setFlashingSection(null), 2000);
    if (sectionScrollTimerRef.current) {
      window.clearTimeout(sectionScrollTimerRef.current);
      sectionScrollTimerRef.current = null;
    }

    const targetId = options?.scrollTargetId || sectionId;
    const block: ScrollLogicalPosition = options?.block || 'center';
    const maxWait = options?.waitForTargetMs ?? (options?.scrollTargetId ? 1500 : 300);
    const deadline = Date.now() + maxWait;

    const tryScroll = () => {
      const targetEl = document.getElementById(targetId);
      if (targetEl) {
        window.requestAnimationFrame(() => {
          targetEl.scrollIntoView({ behavior: 'smooth', block });
        });
        sectionScrollTimerRef.current = null;
        return;
      }
      if (Date.now() < deadline) {
        sectionScrollTimerRef.current = window.setTimeout(tryScroll, 50);
      } else {
        const fallbackEl = document.getElementById(sectionId);
        fallbackEl?.scrollIntoView({ behavior: 'smooth', block });
        sectionScrollTimerRef.current = null;
      }
    };

    sectionScrollTimerRef.current = window.setTimeout(tryScroll, 50);
  };

  const scrollAndFlashFieldRow = (targetIdx: number, rowIdx: number) => {
    const tgt = dslRef.current?.targets[targetIdx];
    const fm = tgt?.fieldMappings[rowIdx];
    const rowUid = fm ? getRowUid(fm) : String(rowIdx);
    setActiveTargetIdx(targetIdx);
    setFieldSearch('');
    setFieldFilterStatus('all');
    const rowKey = `${targetIdx}:${rowUid}`;
    setFlashingRowKey(rowKey);
    if (flashTimerRef.current) window.clearTimeout(flashTimerRef.current);
    flashTimerRef.current = window.setTimeout(() => setFlashingRowKey(null), 2200);
    scrollRetryTimersRef.current.forEach((t) => window.clearTimeout(t));
    scrollRetryTimersRef.current = [];
    // Use rAF + short retries so virtualized grid finishes mounting/switching targets/clearing filters before scrolling
    const attemptScroll = (retryDelays: number[]) => {
      const ok = fieldGridRef.current?.scrollToRowByUid(rowUid) ?? false;
      if (ok) {
        // One extra gentle settle after virtualizer measures rows
        if (retryDelays.length > 0) {
          const settleTimer = window.setTimeout(() => {
            fieldGridRef.current?.scrollToRowByUid(rowUid);
          }, 120);
          scrollRetryTimersRef.current.push(settleTimer);
        }
        return;
      }
      if (retryDelays.length === 0) return;
      const [delay, ...rest] = retryDelays;
      const timer = window.setTimeout(() => attemptScroll(rest), delay);
      scrollRetryTimersRef.current.push(timer);
    };
    window.requestAnimationFrame(() => {
      window.requestAnimationFrame(() => {
        attemptScroll([60, 140, 260]);
      });
    });
  };

  const handleLocateIssue = (issue: MappingValidationIssue) => {
    const loc = issue.location;
    if (loc.area === 'source' && loc.field === 'json') {
      setMappingViewMode('json');
      return;
    }
    if (mappingViewMode !== 'table') {
      handleViewModeChange('table');
    }
    if (loc.area === 'source') {
      setSourcePanelCollapsed(false);
      if (loc.field === 'unionColumns') {
        setUnionAlignOpen(true);
      } else {
        flashSectionById('editor-panel-source');
      }
    } else if (loc.area === 'source_advanced') {
      setSourcePanelCollapsed(false);
      setShowSourceAdvanced(true);
      flashSectionById('editor-panel-source-adv');
    } else if (loc.area === 'target') {
      setActiveTargetIdx(loc.targetIdx);
      const targetKey = dslRef.current?.targets?.[loc.targetIdx]?.targetId || String(loc.targetIdx);
      if (loc.field === 'routeCondition') {
        setTargetAdvancedOpenMap((prev) => ({ ...prev, [targetKey]: true }));
        flashSectionById('editor-target-route-cond');
      } else if (loc.field === 'rowExplode') {
        setTargetAdvancedOpenMap((prev) => ({ ...prev, [targetKey]: true }));
        flashSectionById('editor-target-explode');
      } else if (loc.field === 'postSqls') {
        setTargetAdvancedOpenMap((prev) => ({ ...prev, [targetKey]: true }));
        if (loc.cleanPhase) {
          setCleanSqlPhaseMap((prev) => ({ ...prev, [targetKey]: loc.cleanPhase! }));
        }
        flashSectionById('editor-target-post-sql-wrap', {
          scrollTargetId: 'editor-target-post-sql',
          block: 'start',
        });
      } else {
        flashSectionById('editor-target-strategy-bar');
      }
    } else if (loc.area === 'target_missing_not_null') {
      setActiveTargetIdx(loc.targetIdx);
      flashSectionById('editor-target-strategy-bar');
    } else if (loc.area === 'field_mapping') {
      scrollAndFlashFieldRow(loc.targetIdx, loc.rowIdx);
    }
  };

  const handleJumpToDryRunColumn = (targetTable: string, targetCol: string) => {
    const curDsl = dslRef.current;
    if (!curDsl) return;
    let targetIdx = curDsl.targets.findIndex(
      (t) =>
        t.table?.toLowerCase() === targetTable.toLowerCase() ||
        t.targetId?.toLowerCase() === targetTable.toLowerCase()
    );
    if (targetIdx < 0) targetIdx = activeTargetIdx;
    if (mappingViewMode !== 'table') {
      handleViewModeChange('table');
    }
    const tgt = curDsl.targets[targetIdx];
    if (!tgt) return;
    if (targetCol) {
      const rowIdx = tgt.fieldMappings.findIndex(
        (fm) => fm.targetCol?.toLowerCase() === targetCol.toLowerCase()
      );
      if (rowIdx >= 0) {
        scrollAndFlashFieldRow(targetIdx, rowIdx);
        return;
      }
    }
    setActiveTargetIdx(targetIdx);
    flashSectionById('editor-target-strategy-bar');
  };

  // Support deep links from Project Lineage X-Ray (?targetTable=...&targetCol=...&view=visual)
  // and Workspace Pending-Review Drawer (?targetIdx=...&targetCol=...&rowIdx=...)
  useEffect(() => {
    if (deepLinkConsumedRef.current || !dsl || loading || (jobId && job?.id !== jobId)) return;
    const targetIdxParam = searchParams.get('targetIdx');
    const targetTable = searchParams.get('targetTable');
    const targetCol = searchParams.get('targetCol');
    const rowIdxParam = searchParams.get('rowIdx');
    const viewParam = searchParams.get('view');
    if (targetIdxParam === null && !targetTable && !targetCol && rowIdxParam === null && !viewParam) return;

    deepLinkConsumedRef.current = true;
    const hasRowJump =
      targetIdxParam !== null || Boolean(targetTable) || Boolean(targetCol) || rowIdxParam !== null;

    if (viewParam === 'visual' || viewParam === 'table' || viewParam === 'json') {
      handleViewModeChange(viewParam);
    } else if (hasRowJump && mappingViewMode !== 'table') {
      handleViewModeChange('table');
    }

    if (hasRowJump) {
      window.requestAnimationFrame(() => {
        const curDsl = dslRef.current;
        if (!curDsl || curDsl.targets.length === 0) return;

        let resolvedTargetIdx = -1;
        const parsedIdx =
          targetIdxParam !== null && targetIdxParam.trim() !== '' ? Number(targetIdxParam) : -1;
        const hasValidParsedIdx =
          Number.isInteger(parsedIdx) && parsedIdx >= 0 && parsedIdx < curDsl.targets.length;

        if (hasValidParsedIdx) {
          const cand = curDsl.targets[parsedIdx];
          const tableMatches =
            !targetTable ||
            cand.table?.toLowerCase() === targetTable.toLowerCase() ||
            cand.targetId?.toLowerCase() === targetTable.toLowerCase();
          if (tableMatches) {
            resolvedTargetIdx = parsedIdx;
          }
        }
        if (resolvedTargetIdx < 0 && targetTable) {
          resolvedTargetIdx = curDsl.targets.findIndex(
            (t) =>
              t.table?.toLowerCase() === targetTable.toLowerCase() ||
              t.targetId?.toLowerCase() === targetTable.toLowerCase()
          );
        }
        if (resolvedTargetIdx < 0 && hasValidParsedIdx) {
          resolvedTargetIdx = parsedIdx;
        }
        if (resolvedTargetIdx < 0 && targetCol) {
          const colLower = targetCol.toLowerCase();
          resolvedTargetIdx = curDsl.targets.findIndex((t) =>
            (t.fieldMappings || []).some((fm) => fm.targetCol?.toLowerCase() === colLower)
          );
        }
        if (resolvedTargetIdx < 0) {
          resolvedTargetIdx = Math.min(activeTargetIdx, curDsl.targets.length - 1);
        }

        const tgt = curDsl.targets[resolvedTargetIdx];
        if (!tgt) return;

        if (viewParam === 'visual') {
          setActiveTargetIdx(resolvedTargetIdx);
          return;
        }

        const parsedRowIdx =
          rowIdxParam !== null && rowIdxParam.trim() !== '' ? Number(rowIdxParam) : -1;
        const hasValidRowIdx =
          Number.isInteger(parsedRowIdx) &&
          parsedRowIdx >= 0 &&
          parsedRowIdx < (tgt.fieldMappings || []).length;

        if (targetCol && targetCol.trim()) {
          const colLower = targetCol.trim().toLowerCase();
          const rowIdx = (tgt.fieldMappings || []).findIndex(
            (fm) => (fm.targetCol || '').trim().toLowerCase() === colLower
          );
          if (rowIdx >= 0) {
            scrollAndFlashFieldRow(resolvedTargetIdx, rowIdx);
            return;
          }
          // Fallback scan across targets if targetIdx shifted and targetCol lives in another target
          for (let ti = 0; ti < curDsl.targets.length; ti++) {
            const altIdx = (curDsl.targets[ti].fieldMappings || []).findIndex(
              (fm) => (fm.targetCol || '').trim().toLowerCase() === colLower
            );
            if (altIdx >= 0) {
              scrollAndFlashFieldRow(ti, altIdx);
              return;
            }
          }
        }

        if (hasValidRowIdx) {
          scrollAndFlashFieldRow(resolvedTargetIdx, parsedRowIdx);
          return;
        }

        setActiveTargetIdx(resolvedTargetIdx);
        setFieldSearch('');
        setFieldFilterStatus('all');
        flashSectionById('editor-target-strategy-bar');
      });
    }

    const nextParams = new URLSearchParams(searchParams);
    nextParams.delete('targetIdx');
    nextParams.delete('targetTable');
    nextParams.delete('targetCol');
    nextParams.delete('rowIdx');
    nextParams.delete('view');
    setSearchParams(nextParams, { replace: true });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [dsl, loading, job?.id, jobId]);

  const handleVisualConnectField = useCallback(
    (sourceCol: string, targetIdx: number, targetCol: string) => {
      let clearedUid: string | null = null;
      const next = updateDsl((draft) => {
        const tgt = draft.targets[targetIdx];
        if (!tgt) return draft;
        const existIdx = tgt.fieldMappings.findIndex(
          (f) => (f.targetCol || '').toLowerCase() === targetCol.toLowerCase()
        );
        const colMeta = (targetColsMap[tgt.table] || []).find(
          (c) => c.name.toLowerCase() === targetCol.toLowerCase()
        );
        if (existIdx >= 0) {
          const cur = tgt.fieldMappings[existIdx];
          clearedUid = getRowUid(cur);
          const nextMode: FieldMappingSpec['mode'] = cur.mode === 'DICT' ? 'DICT' : 'DIRECT';
          detachFieldFromRichIntent(draft, targetIdx, existIdx, nextMode);
          tgt.fieldMappings[existIdx].sourceCol = sourceCol;
        } else {
          tgt.fieldMappings.push({
            targetCol,
            mode: 'DIRECT',
            sourceCol,
            transforms: defaultTransformsForTargetCol(colMeta),
            onExceedLen: 'ERROR',
          });
        }
        return draft;
      });
      if (next) {
        setDebouncedDsl(next);
      }
      if (clearedUid) {
        const key = `fm:${targetIdx}:${clearedUid}`;
        setExprValidations((prev) => {
          if (!(key in prev)) return prev;
          const copy = { ...prev };
          delete copy[key];
          return copy;
        });
      }
      setActiveTargetIdx(targetIdx);
      message.success(`已连线：${sourceCol} → ${targetCol}`);
    },
    [updateDsl, targetColsMap]
  );

  const handleVisualUpdateField = useCallback(
    (
      targetIdx: number,
      rowIdx: number,
      patch: Partial<FieldMappingSpec>,
      options?: { groupKey?: string }
    ) => {
      let changedUid: string | null = null;
      let shouldClearExprVal = false;
      const next = updateDsl(
        (draft) => {
          const tgt = draft.targets[targetIdx];
          if (!tgt || !tgt.fieldMappings[rowIdx]) return draft;
          changedUid = getRowUid(tgt.fieldMappings[rowIdx]);
          if ('mode' in patch && patch.mode) {
            const res = detachFieldFromRichIntent(draft, targetIdx, rowIdx, patch.mode);
            if (patch.mode !== 'EXPR' || res.detachedFromRichIntent) {
              shouldClearExprVal = true;
            }
          }
          const { mode: _modeHandled, ...restPatch } = patch;
          const nextRow: FieldMappingSpec = { ...tgt.fieldMappings[rowIdx], ...restPatch };
          if ('remark' in restPatch) {
            const trimmed = restPatch.remark?.trim();
            nextRow.remark = trimmed ? trimmed : undefined;
          }
          if ('remarkUpdatedAt' in restPatch) {
            nextRow.remarkUpdatedAt = restPatch.remarkUpdatedAt || undefined;
          }
          tgt.fieldMappings[rowIdx] = nextRow;
          return draft;
        },
        options
      );
      if (next && !options?.groupKey) {
        setDebouncedDsl(next);
      }
      if (shouldClearExprVal && changedUid) {
        const key = `fm:${targetIdx}:${changedUid}`;
        setExprValidations((prev) => {
          if (!(key in prev)) return prev;
          const copy = { ...prev };
          delete copy[key];
          return copy;
        });
      }
    },
    [updateDsl]
  );

  const handleVisualDeleteField = useCallback(
    (targetIdx: number, rowIdx: number) => {
      let removedUid: string | null = null;
      const next = updateDsl((draft) => {
        const tgt = draft.targets[targetIdx];
        if (!tgt || !tgt.fieldMappings[rowIdx]) return draft;
        removedUid = getRowUid(tgt.fieldMappings[rowIdx]);
        tgt.fieldMappings.splice(rowIdx, 1);
        cleanupManagedContextVarsAfterTargetRemoval(draft);
        return draft;
      });
      if (next) {
        setDebouncedDsl(next);
      }
      if (removedUid) {
        const key = `fm:${targetIdx}:${removedUid}`;
        setExprValidations((prev) => {
          if (!(key in prev)) return prev;
          const copy = { ...prev };
          delete copy[key];
          return copy;
        });
      }
      message.info('已断开该字段连线（可按 Ctrl+Z 撤销）');
    },
    [updateDsl]
  );

  const handleFillMissingNotNull = (targetIdx: number) => {
    const missing = validationSummary.missingNotNullByTarget.get(targetIdx) || [];
    if (missing.length === 0) return;
    setActiveTargetIdx(targetIdx);
    const norm = (s: string) => s.replace(/[_\-\s]/g, '').toLowerCase();
    const srcByNorm = new Map<string, string>();
    srcColumns.forEach((sc) => {
      const bare = sc.name.includes('.') ? sc.name.slice(sc.name.indexOf('.') + 1) : sc.name;
      if (!srcByNorm.has(norm(bare))) srcByNorm.set(norm(bare), sc.name);
    });
    updateDsl((draft) => {
      const tgt = draft.targets[targetIdx];
      if (!tgt) return draft;
      const existing = new Set(tgt.fieldMappings.map((f) => (f.targetCol || '').toLowerCase()));
      missing.forEach((col) => {
        if (existing.has(col.name.toLowerCase())) return;
        const matchedSrc = srcByNorm.get(norm(col.name));
        tgt.fieldMappings.push({
          targetCol: col.name,
          mode: 'DIRECT',
          sourceCol: matchedSrc || undefined,
          transforms: defaultTransformsForTargetCol(col),
          onExceedLen: 'ERROR',
        });
      });
      return draft;
    });
    message.success(`已补齐 ${missing.length} 个目标表必填列，请核对来源列配置`);
  };

  const getCellIssues = (rowIdx: number, colField: 'targetCol' | 'source' | 'clean' | 'exceed') => {
    const all = validationSummary.fieldIssuesByKey.get(`${activeTargetIdx}:${rowIdx}`) || [];
    return all.filter((i) => i.location.area === 'field_mapping' && i.location.colField === colField);
  };

  const renderCellMessages = (issues: MappingValidationIssue[]) => {
    if (issues.length === 0) return null;
    return issues.map((iss) => {
      const fix = getQuickFixForIssue(iss, dsl, targetColsMap);
      return (
        <div key={iss.id} className={`fm-cell-msg is-${iss.severity}`}>
          {iss.severity === 'error' ? (
            <AlertCircle size={12} strokeWidth={2} style={{ flexShrink: 0, marginTop: 2 }} />
          ) : (
            <AlertTriangle size={12} strokeWidth={2} style={{ flexShrink: 0, marginTop: 2 }} />
          )}
          <span>
            {iss.title}
            {fix && (
              <Tooltip title={fix.description}>
                <button
                  type="button"
                  className="fm-inline-fix-btn"
                  onClick={(e) => {
                    e.stopPropagation();
                    handleQuickFixIssue(iss);
                  }}
                >
                  修复：{fix.label}
                </button>
              </Tooltip>
            )}
          </span>
        </div>
      );
    });
  };

  const sourceAdvancedCount = useMemo(() => {
    if (!dsl) return 0;
    let cnt = 0;
    if (dsl.source.whereClause?.trim()) cnt += 1;
    if (dsl.source.incremental?.enabled) cnt += 1;
    if (dsl.dependsOn && dsl.dependsOn.length > 0) cnt += 1;
    if (dsl.contextVars && dsl.contextVars.length > 0) cnt += 1;
    if (dsl.idMappingOutput?.enabled) cnt += 1;
    return cnt;
  }, [dsl]);

  const currentTargetEnabledPreSqlCount = useMemo(
    () =>
      (currentTarget?.postSqls || []).filter(
        (ps) => ps && ps.enabled !== false && (ps.phase || 'POST').toUpperCase() === 'PRE'
      ).length,
    [currentTarget?.postSqls]
  );

  const currentTargetEnabledPostSqlCount = useMemo(
    () =>
      (currentTarget?.postSqls || []).filter(
        (ps) => ps && ps.enabled !== false && (ps.phase || 'POST').toUpperCase() !== 'PRE'
      ).length,
    [currentTarget?.postSqls]
  );

  const currentTargetEnabledCleanSqlTotal =
    currentTargetEnabledPreSqlCount + currentTargetEnabledPostSqlCount;

  const currentTargetAdvancedCount = useMemo(() => {
    if (!currentTarget) return 0;
    let cnt = 0;
    const rc = (currentTarget.routeCondition || '').trim();
    if (rc && rc.toLowerCase() !== 'true') cnt += 1;
    if (currentTarget.rowExplode?.enabled) cnt += 1;
    if (currentTarget.pkStrategy?.autoSyncSeq !== false && currentTarget.pkStrategy?.sequenceName?.trim()) {
      cnt += 1;
    }
    cnt += currentTargetEnabledCleanSqlTotal;
    return cnt;
  }, [currentTarget, currentTargetEnabledCleanSqlTotal]);

  const hasCurrentTargetAdvanced = currentTargetAdvancedCount > 0;

  const idMappingDomains = useMemo(() => {
    const set = new Set<string>(projectIdDomains);
    if (dsl?.idMappingOutput?.enabled && dsl.idMappingOutput.domain?.trim()) {
      set.add(dsl.idMappingOutput.domain.trim());
    }
    return Array.from(set);
  }, [projectIdDomains, dsl?.idMappingOutput]);

  const dictOptionsForExpr = useMemo(
    () => dicts.map((d) => ({ dictCode: d.dictCode || d.dictName, dictName: d.dictName })),
    [dicts]
  );

  const targetTableOptionsForExpr = useMemo(
    () => tgtTables.map((t) => ({ tableName: t.tableName, comment: t.comment })),
    [tgtTables]
  );

  const sourceTableOptionsForExpr = useMemo(
    () => srcTables.map((t) => ({ tableName: t.tableName, comment: t.comment })),
    [srcTables]
  );

  const loadTargetTableColumns = useCallback(
    async (tableName: string, schema?: string): Promise<ColumnMeta[]> => {
      void metaRefreshVersion;
      const curProj = projectRef.current;
      const cleanTable = (tableName || '').trim().replace(/^["'`]|["'`]$/g, '');
      if (!curProj?.targetDsId || !cleanTable) return [];
      const resolvedSchema = (schema || curProj.targetSchema || '').trim();
      const cacheKey = `${resolvedSchema.toLowerCase()}::${cleanTable.toLowerCase()}`;

      const cached = targetTableColsCacheRef.current.get(cacheKey);
      if (cached) return cached;

      if (!schema || resolvedSchema.toLowerCase() === (curProj.targetSchema || '').trim().toLowerCase()) {
        const mapRef = targetColsMapRef.current;
        if (mapRef[cleanTable] && mapRef[cleanTable].length > 0) {
          targetTableColsCacheRef.current.set(cacheKey, mapRef[cleanTable]);
          return mapRef[cleanTable];
        }
        const lowerTarget = cleanTable.toLowerCase();
        const ciEntry = Object.entries(mapRef).find(
          ([k, cols]) => k.toLowerCase() === lowerTarget && cols.length > 0
        );
        if (ciEntry) {
          targetTableColsCacheRef.current.set(cacheKey, ciEntry[1]);
          return ciEntry[1];
        }
      }

      const inFlight = targetTableColsInFlightRef.current.get(cacheKey);
      if (inFlight) return inFlight;

      const req = api
        .inspectTable(curProj.targetDsId, cleanTable, resolvedSchema || undefined, false)
        .then((meta) => {
          const cols = meta?.columns || [];
          if (cols.length > 0) {
            targetTableColsCacheRef.current.set(cacheKey, cols);
          }
          return cols;
        })
        .finally(() => {
          targetTableColsInFlightRef.current.delete(cacheKey);
        });

      targetTableColsInFlightRef.current.set(cacheKey, req);
      return req;
    },
    [metaRefreshVersion, project?.id, project?.targetDsId, project?.targetSchema]
  );

  const loadSourceTableColumns = useCallback(
    async (tableName: string, schema?: string): Promise<ColumnMeta[]> => {
      void metaRefreshVersion;
      const curProj = projectRef.current;
      const cleanTable = (tableName || '').trim().replace(/^["'`]|["'`]$/g, '');
      if (!curProj?.sourceDsId || !cleanTable) return [];
      const resolvedSchema = (schema || curProj.sourceSchema || '').trim();
      const cacheKey = `${resolvedSchema.toLowerCase()}::${cleanTable.toLowerCase()}`;

      const cached = sourceTableColsCacheRef.current.get(cacheKey);
      if (cached) return cached;

      const inFlight = sourceTableColsInFlightRef.current.get(cacheKey);
      if (inFlight) return inFlight;

      const req = api
        .inspectTable(curProj.sourceDsId, cleanTable, resolvedSchema || undefined, false)
        .then((meta) => {
          const cols = meta?.columns || [];
          if (cols.length > 0) {
            sourceTableColsCacheRef.current.set(cacheKey, cols);
          }
          return cols;
        })
        .finally(() => {
          sourceTableColsInFlightRef.current.delete(cacheKey);
        });

      sourceTableColsInFlightRef.current.set(cacheKey, req);
      return req;
    },
    [metaRefreshVersion, project?.id, project?.sourceDsId, project?.sourceSchema]
  );

  const tableSeqCompletionCodes = useMemo(
    () =>
      tableSeqEntries.map((e) => {
        const curNum =
          typeof e.currentValue === 'number'
            ? e.currentValue
            : e.currentValue !== null &&
                e.currentValue !== undefined &&
                Number.isSafeInteger(Number(e.currentValue))
              ? Number(e.currentValue)
              : undefined;
        const nextNum =
          typeof e.nextPreview === 'number'
            ? e.nextPreview
            : e.nextPreview !== null &&
                e.nextPreview !== undefined &&
                Number.isSafeInteger(Number(e.nextPreview))
              ? Number(e.nextPreview)
              : undefined;
        return {
          code: e.code,
          currentValue: curNum,
          nextPreview: nextNum,
          prefix: e.prefix,
          codeLength: e.codeLength,
          formattedNextPreview:
            e.formattedNextPreview ||
            (e.nextPreview !== null && e.nextPreview !== undefined ? String(e.nextPreview) : undefined),
        };
      }),
    [tableSeqEntries]
  );

  const sourceExprContextData: ExpressionCompletionContextData = useMemo(
    () => ({
      mode: 'expr',
      sourceMode: dsl?.source.mode || 'SINGLE',
      sourceColumns: srcColumns,
      contextVars: dsl?.contextVars || [],
      dicts: dictOptionsForExpr,
      targetTables: targetTableOptionsForExpr,
      sourceTables: sourceTableOptionsForExpr,
      targetSchema: project?.targetSchema,
      sourceSchema: project?.sourceSchema,
      loadTargetTableColumns,
      loadSourceTableColumns,
      idDomains: idMappingDomains,
      tableSequenceCodes: tableSeqCompletionCodes,
    }),
    [
      dsl?.source.mode,
      dsl?.contextVars,
      srcColumns,
      dictOptionsForExpr,
      targetTableOptionsForExpr,
      sourceTableOptionsForExpr,
      project?.targetSchema,
      project?.sourceSchema,
      loadTargetTableColumns,
      loadSourceTableColumns,
      idMappingDomains,
      tableSeqCompletionCodes,
    ]
  );

  const ctxVarExprContextDataList = useMemo(
    () =>
      (dsl?.contextVars || []).map((_, idx, arr) => ({
        ...sourceExprContextData,
        contextVars: arr.slice(0, idx),
      })),
    [sourceExprContextData, dsl?.contextVars]
  );

  const currentTargetMappedExprColumns = useMemo<ExprSourceColumn[]>(() => {
    if (!currentTarget) return [];
    const seen = new Set<string>();
    const out: ExprSourceColumn[] = [];
    for (const fm of currentTarget.fieldMappings || []) {
      const colName = (fm.targetCol || '').trim();
      if (!colName) continue;
      const low = colName.toLowerCase();
      if (seen.has(low)) continue;
      seen.add(low);
      const meta = currentTargetColMetaMap.get(low);
      out.push({
        name: colName,
        comment: meta?.comment,
        nativeType: meta?.nativeType,
        canonicalType: meta?.canonicalType,
        length: meta?.length,
        charUsed: meta?.charUsed,
        precision: meta?.precision,
        scale: meta?.scale,
        nullable: meta?.nullable,
        primaryKey: meta?.primaryKey,
      });
    }
    return out;
  }, [currentTarget, currentTargetColMetaMap]);

  const targetExprContextData: ExpressionCompletionContextData = useMemo(
    () => ({
      ...sourceExprContextData,
      targetColumns: currentTargetMappedExprColumns,
      explodeItemAlias: currentTarget?.rowExplode?.enabled
        ? currentTarget.rowExplode.itemAlias || 'item'
        : undefined,
    }),
    [
      sourceExprContextData,
      currentTargetMappedExprColumns,
      currentTarget?.rowExplode?.enabled,
      currentTarget?.rowExplode?.itemAlias,
    ]
  );

  const currentPayload = useMemo(() => {
    if (!dsl) return '';
    return mappingViewMode === 'json' ? rawDslText : serializedPayload;
  }, [dsl, mappingViewMode, rawDslText, serializedPayload]);

  const isDirty = Boolean(dsl && lastSavedPayloadRef.current && currentPayload !== lastSavedPayloadRef.current);

  const getLatestPayloadText = (): string => {
    if (viewModeRef.current === 'json') return rawDslTextRef.current;
    return dslRef.current ? JSON.stringify(dslRef.current, null, 2) : currentPayloadRef.current;
  };

  dslRef.current = dsl;
  jobRef.current = job;
  viewModeRef.current = mappingViewMode;
  rawDslTextRef.current = rawDslText;
  currentPayloadRef.current = currentPayload;
  autoSaveEnabledRef.current = autoSaveEnabled;

  const syncJobStateWithDslReviewCounts = useCallback(
    (updatedJob: MigMappingJob, latestDsl: MappingJobDsl) => {
      let livePendingCount = 0;
      let liveRemarkedCount = 0;
      (latestDsl.targets || []).forEach((t) => {
        (t.fieldMappings || []).forEach((fm) => {
          if (fm.reviewStatus === 'PENDING' || fm.reviewStatus === 'AI_DRAFT') {
            livePendingCount += 1;
          }
          if (fm.remark && fm.remark.trim().length > 0) {
            liveRemarkedCount += 1;
          }
        });
      });
      const syncedJob: MigMappingJob = {
        ...updatedJob,
        pendingReviewFieldCount: livePendingCount,
        remarkedFieldCount: liveRemarkedCount,
      };
      jobRef.current = syncedJob;
      setJob(syncedJob);
      setAllJobs((prev) =>
        prev.map((j) =>
          j.id === syncedJob.id
            ? {
                ...j,
                jobName: syncedJob.jobName,
                version: syncedJob.version,
                enabled: syncedJob.enabled,
                pendingReviewFieldCount: livePendingCount,
                remarkedFieldCount: liveRemarkedCount,
              }
            : j
        )
      );
      return syncedJob;
    },
    []
  );

  const performSave = async (
    isAuto: boolean,
    options?: {
      force?: boolean;
      changeNote?: string;
      expectedVersionOverride?: number;
      dslOverride?: MappingJobDsl;
      bypassReadonlyCheck?: boolean;
    }
  ): Promise<boolean> => {
    const curJob = jobRef.current;
    const curDsl = options?.dslOverride || dslRef.current;
    if (!curJob || !curDsl) return false;

    if (collabModeRef.current === 'READONLY_WATCH' && !options?.bypassReadonlyCheck) {
      if (!isAuto) {
        message.info({
          key: 'collab-readonly-watch-guard',
          content: '当前处于只读围观模式，请先点击顶部协作条「请求接管」或「仍要并行编辑」',
        });
      }
      return false;
    }

    if (inFlightSaveRef.current) {
      if (isAuto) {
        pendingAutoSaveRef.current = true;
      } else {
        pendingManualSaveRef.current = true;
      }
      return false;
    }

    let finalDsl = curDsl;
    if (!options?.dslOverride && viewModeRef.current === 'json') {
      try {
        finalDsl = normalizeJobDsl(JSON.parse(rawDslTextRef.current));
        dslRef.current = finalDsl;
        setDsl(finalDsl);
        setDebouncedDsl(finalDsl);
        setJsonSyntaxError(null);
      } catch {
        writeLocalDraft(curJob.id, rawDslTextRef.current, curJob.version);
        if (isAuto) {
          setAutoSaveStatus('draft_only');
          setAutoSaveReason('JSON 源码语法尚未完整，已自动暂存本地草稿');
        } else {
          message.error('JSON DSL 语法错误，请先修正');
        }
        return false;
      }
    }

    if (!isAuto && !options?.force && viewModeRef.current !== 'json') {
      const blockingErrors = validationSummaryRef.current.errors;
      if (blockingErrors.length > 0) {
        const previewItems = blockingErrors.slice(0, 3);
        return new Promise<boolean>((resolve) => {
          Modal.confirm({
            title: `检测到 ${blockingErrors.length} 项校验错误，确认仍要保存版本吗？`,
            width: 520,
            content: (
              <div style={{ marginTop: 8 }}>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                  建议先定位并修正以下错误，避免执行或试跑失败：
                </div>
                <ul style={{ margin: 0, paddingLeft: 18, fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)' }}>
                  {previewItems.map((err) => (
                    <li key={err.id} style={{ marginBottom: 4 }}>
                      <span className="mono">[{err.scopeLabel}]</span> {err.title}
                    </li>
                  ))}
                  {blockingErrors.length > 3 && (
                    <li style={{ color: 'var(--text-muted)' }}>另有 {blockingErrors.length - 3} 项错误…</li>
                  )}
                </ul>
              </div>
            ),
            okText: '仍然强制保存',
            okButtonProps: { danger: true },
            cancelText: '去定位修正',
            onOk: async () => {
              const ok = await performSaveRef.current(false, { ...options, force: true });
              resolve(ok);
            },
            onCancel: () => {
              setValidationOpen(true);
              handleLocateIssue(blockingErrors[0]);
              resolve(false);
            },
          });
        });
      }
    }

    const payloadText = JSON.stringify(finalDsl, null, 2);
    if (isAuto && payloadText === lastSavedPayloadRef.current) {
      firstDirtyAtRef.current = null;
      clearLocalDraft(curJob.id);
      setAutoSaveStatus('saved');
      setAutoSaveReason('');
      return true;
    }

    inFlightSaveRef.current = true;
    if (debounceTimerRef.current) {
      window.clearTimeout(debounceTimerRef.current);
      debounceTimerRef.current = null;
    }
    if (isAuto) {
      setAutoSaveStatus('saving');
    } else {
      setSaving(true);
    }

    const finalChangeNote = isAuto
      ? undefined
      : (options?.changeNote ?? customChangeNote).trim() || buildAutoChangeNote(finalDsl);

    let backendRejectMsgForForcePrompt: string | null = null;
    let encounteredVersionConflict = false;
    const expectedVersion =
      options?.expectedVersionOverride !== undefined
        ? options.expectedVersionOverride
        : curJob.version;
    try {
      const updated = await api.updateJob(
        curJob.id,
        {
          ...curJob,
          jobName: finalDsl.jobName || curJob.jobName,
          dslJson: payloadText,
          dependsOnJson: JSON.stringify(finalDsl.dependsOn || []),
        },
        finalChangeNote,
        isAuto,
        Boolean(options?.force),
        expectedVersion
      );
      const syncedUpdated = syncJobStateWithDslReviewCounts(updated, finalDsl);
      setVersionConflict(null);
      setPendingRemoteUpdate(null);
      setConflictModalOpen(false);
      lastSavedPayloadRef.current = payloadText;
      setSerializedPayload(payloadText);
      currentPayloadRef.current = payloadText;
      firstDirtyAtRef.current = null;
      setLastSavedAt(formatClockTime());
      setLastSaveKind(isAuto ? 'auto' : 'manual');
      setAutoSaveReason('');
      if (!isAuto) {
        setCustomChangeNote('');
        setSaveNotePopoverOpen(false);
      }

      if (getLatestPayloadText() === payloadText) {
        clearLocalDraft(curJob.id);
        setPendingDraft(null);
        setAutoSaveStatus('saved');
      } else {
        firstDirtyAtRef.current = Date.now();
        setAutoSaveStatus('dirty');
        if (autoSaveEnabledRef.current) {
          pendingAutoSaveRef.current = true;
        }
      }

      if (!isAuto) {
        const warnCount = validationSummaryRef.current.warnings.length;
        const errCount = validationSummaryRef.current.errors.length;
        const hasValidTargetsAndFields =
          Array.isArray(finalDsl.targets) &&
          finalDsl.targets.length > 0 &&
          finalDsl.targets.every((t) => Boolean(t.table?.trim())) &&
          finalDsl.targets.every((t) => (t.fieldMappings?.length || 0) > 0);
        if (errCount > 0) {
          message.warning(`已强制保存版本快照 v${syncedUpdated.version}（仍存在 ${errCount} 项错误，执行前请修正）`);
        } else if (options?.force) {
          message.warning(`已强制保存版本快照 v${syncedUpdated.version}（跳过服务端严格校验，执行前请修正）`);
        } else if (syncedUpdated.enabled !== 1 && hasValidTargetsAndFields && projectRef.current) {
          const projId = projectRef.current.id;
          const toastKey = `enable-skeleton-${updated.id}-${Date.now()}`;
          message.open({
            key: toastKey,
            type: warnCount > 0 ? 'warning' : 'success',
            duration: 8,
            content: (
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
                <span>
                  映射配置已保存（快照 v{updated.version}
                  {warnCount > 0 ? `，另有 ${warnCount} 条风险提醒` : ''}），当前任务仍为停用状态
                </span>
                <Button
                  type="primary"
                  size="small"
                  style={{ height: 22, padding: '0 8px', fontSize: 'var(--fs-xs)' }}
                  onClick={async () => {
                    message.destroy(toastKey);
                    try {
                      await api.batchSetJobsEnabled(projId, [updated.id], 1);
                      setJob((prev) => (prev && prev.id === updated.id ? { ...prev, enabled: 1 } : prev));
                      if (jobRef.current && jobRef.current.id === updated.id) {
                        jobRef.current = { ...jobRef.current, enabled: 1 };
                      }
                      setAllJobs((prev) =>
                        prev.map((j) => (j.id === updated.id ? { ...j, enabled: 1 } : j))
                      );
                      message.success('已启用当前映射任务，现在可参与批量迁移执行');
                    } catch (err: unknown) {
                      message.error(err instanceof Error ? err.message : '启用任务失败');
                    }
                  }}
                >
                  立即启用
                </Button>
              </span>
            ),
          });
        } else if (warnCount > 0) {
          message.warning(`已保存版本快照 v${updated.version}（另有 ${warnCount} 条风险提醒，可点顶栏查看）`);
        } else {
          message.success(`映射配置已保存（生成快照 v${updated.version}）`);
        }
      }
      return true;
    } catch (e: unknown) {
      if (isVersionConflictError(e)) {
        encounteredVersionConflict = true;
        pendingAutoSaveRef.current = false;
        const conflictData = (e.data as VersionConflictPayload | undefined) || null;
        writeLocalDraft(curJob.id, getLatestPayloadText() || payloadText, curJob.version);
        if (conflictData) {
          setVersionConflict(conflictData);
        }
        setAutoSaveStatus('draft_only');
        setAutoSaveReason(
          `${conflictData?.updatedByName || '其他同事'} 已将本表保存为 v${conflictData?.latestVersion ?? ''}，自动保存已暂停，请点击合并`
        );
        if (isAuto) {
          message.warning({
            key: 'collab-autosave-conflict',
            duration: 6,
            content: `${conflictData?.updatedByName || '其他同事'} 刚刚保存了 v${conflictData?.latestVersion ?? ''}，自动保存已暂停，请点击顶部「版本已过时 · 点击合并」`,
          });
        } else if (conflictData?.latestJob) {
          setConflictModalOpen(true);
        } else {
          message.error(e.message || '版本冲突，请刷新后合并保存');
        }
      } else {
        const errMsg = e instanceof Error ? e.message : '保存失败';
        writeLocalDraft(curJob.id, getLatestPayloadText() || payloadText, curJob.version);
        if (isAuto) {
          setAutoSaveStatus('draft_only');
          setAutoSaveReason(`自动保存暂未成功（${errMsg}），已暂存本地草稿`);
        } else if (!options?.force && !/网络|超时|timeout|Network Error|500|502|503|504/i.test(errMsg)) {
          backendRejectMsgForForcePrompt = errMsg;
        } else {
          message.error(errMsg);
        }
      }
    } finally {
      inFlightSaveRef.current = false;
      if (!isAuto) {
        setSaving(false);
      }
      if (!backendRejectMsgForForcePrompt && !encounteredVersionConflict) {
        if (pendingManualSaveRef.current) {
          pendingManualSaveRef.current = false;
          window.setTimeout(() => void performSave(false), 0);
        } else if (
          pendingAutoSaveRef.current &&
          autoSaveEnabledRef.current &&
          collabModeRef.current !== 'READONLY_WATCH' &&
          !versionConflictRef.current
        ) {
          pendingAutoSaveRef.current = false;
          debounceTimerRef.current = window.setTimeout(() => void performSave(true), AUTOSAVE_DEBOUNCE_MS);
        }
      }
    }

    if (backendRejectMsgForForcePrompt) {
      const rejectReason = backendRejectMsgForForcePrompt;
      return new Promise<boolean>((resolve) => {
        Modal.confirm({
          title: '服务端校验未通过，确认仍要强制保存版本吗？',
          width: 520,
          content: (
            <div style={{ marginTop: 8 }}>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)', marginBottom: 8 }}>
                {rejectReason}
              </div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                你可以先强制保存当前配置快照（暂不丢改动），但在正式启动迁移批次前仍需修正上述问题。
              </div>
            </div>
          ),
          okText: '仍然强制保存',
          okButtonProps: { danger: true },
          cancelText: '留在此页修正',
          onOk: async () => {
            const ok = await performSave(false, { force: true, changeNote: options?.changeNote });
            resolve(ok);
          },
          onCancel: () => {
            resolve(false);
          },
        });
      });
    }
    return false;
  };

  const performSaveRef = useRef(performSave);
  performSaveRef.current = performSave;

  const handleSwitchSourceMode = (
    nextMode: MappingJobDsl['source']['mode'],
    tipMessage?: string
  ) => {
    if (!project || !dslRef.current) return;
    const prevDsl = dslRef.current;
    const prevMode = prevDsl.source.mode || 'SINGLE';
    if (prevMode === nextMode) {
      if (tipMessage) message.info(tipMessage);
      return;
    }

    let rewrittenCount = 0;
    let appliedAlias = 't0';
    const next = updateDsl((d) => {
      const prevAliases = collectSourceAliases(d.source);
      d.source.mode = nextMode;
      if (nextMode === 'UNION') {
        if (!d.source.unionSources || d.source.unionSources.length === 0) {
          const seedTable = d.source.baseTable?.table || srcTables[0]?.tableName || '';
          d.source.unionSources = [
            { schema: project.sourceSchema, table: seedTable, selectColumns: [], whereClause: '' },
          ];
        }
        d.source.splitConfig = { strategy: 'SINGLE_STREAM', shardCount: 1 };
        rewrittenCount = normalizeFlatSourceRefs(d, prevAliases);
      } else if (nextMode === 'CUSTOM_SQL') {
        d.source.splitConfig = { strategy: 'SINGLE_STREAM', shardCount: 1 };
        rewrittenCount = normalizeFlatSourceRefs(d, prevAliases);
      } else {
        d.source.splitConfig = { strategy: 'AUTO', shardCount: 0 };
        if (!d.source.baseTable?.table) {
          const fallbackTbl =
            d.source.unionSources?.[0]?.table || srcTables[0]?.tableName || '';
          d.source.baseTable = {
            alias: d.source.baseTable?.alias || 't0',
            schema: project.sourceSchema,
            table: fallbackTbl,
          };
        } else if (!d.source.baseTable.alias?.trim()) {
          d.source.baseTable.alias = 't0';
        }
        appliedAlias = d.source.baseTable.alias || 't0';
        if (nextMode === 'JOIN' && !d.source.joins) {
          d.source.joins = [];
        }
        if (prevMode === 'UNION' || prevMode === 'CUSTOM_SQL') {
          rewrittenCount = prefixAliasedSourceRefs(d, appliedAlias);
        }
      }
      return d;
    });

    if (next) {
      // Flush debouncedDsl immediately on discrete mode switch so validation never runs against stale prefix refs
      setDebouncedDsl(next);
      // Optimistically project srcColumns when switching between SINGLE and UNION on the same seed table to avoid any frame flicker
      if (
        prevMode === 'SINGLE' &&
        nextMode === 'UNION' &&
        !(next.source.unionColumns && next.source.unionColumns.length > 0) &&
        next.source.unionSources?.[0]?.table &&
        next.source.unionSources[0].table.toLowerCase() === (prevDsl.source.baseTable?.table || '').toLowerCase() &&
        srcColumns.length > 0
      ) {
        commitSrcColumns(
          srcColumns.map((c) => ({ ...c, name: stripAliasPrefix(c.name) || c.name })),
          next.source
        );
      } else if (
        prevMode === 'UNION' &&
        nextMode === 'SINGLE' &&
        !(prevDsl.source.unionColumns && prevDsl.source.unionColumns.length > 0) &&
        next.source.baseTable?.table &&
        next.source.baseTable.table.toLowerCase() === (prevDsl.source.unionSources?.[0]?.table || '').toLowerCase() &&
        srcColumns.length > 0
      ) {
        const aliasPrefix = `${appliedAlias}.`;
        commitSrcColumns(
          srcColumns.map((c) => ({
            ...c,
            name: c.name.includes('.') ? c.name : `${aliasPrefix}${c.name}`,
          })),
          next.source
        );
      }
      void refreshSourceColumns(project, next);
    }

    if (rewrittenCount > 0) {
      if (nextMode === 'UNION' || nextMode === 'CUSTOM_SQL') {
        message.info({
          key: 'source-mode-rewrite-tip',
          content: `已自动移除 ${rewrittenCount} 处原表别名前缀（${nextMode === 'UNION' ? '纵向 UNION 合并结果为统一列名，无需 t0. 别名' : '自定义 SQL 直接按输出列名引用'}）`,
        });
      } else {
        message.info({
          key: 'source-mode-rewrite-tip',
          content: `已自动为 ${rewrittenCount} 个来源列补充主表别名 ${appliedAlias}. 前缀`,
        });
      }
    } else if (tipMessage) {
      message.info({
        key: 'source-mode-rewrite-tip',
        content: tipMessage,
      });
    }
  };

  const handleSave = (noteOverride?: string) => {
    void performSave(false, { changeNote: noteOverride });
  };

  const runCurrentBatchConfirmed = async (jobIds: string[]) => {
    if (!project) return;
    setRunningCurrentJob(true);
    try {
      const batch = await api.startBatch(project.id, jobIds);
      message.success(
        jobIds.length > 1
          ? `已发起自选执行 ${batch.batchNo}（含前置依赖共 ${jobIds.length} 个任务），正在跳转监控页...`
          : `已发起当前任务执行 ${batch.batchNo}，正在跳转监控页...`
      );
      setRunDepConfirm(null);
      setTruncateGuard(null);
      navigate(`/projects/${project.id}/workspace?tab=monitor&batchId=${batch.id}`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '启动当前任务失败');
    } finally {
      setRunningCurrentJob(false);
    }
  };

  const executeCurrentBatch = async (jobIds: string[]) => {
    if (!project) return;
    setRunningCurrentJob(true);
    try {
      const hits = await api.checkTruncateTargets(project.id, jobIds);
      if (hits.length > 0) {
        setRunDepConfirm(null);
        setTruncateGuard({ jobIds, hits });
        setRunningCurrentJob(false);
        return;
      }
    } catch {
      // fallback: proceed to batch start if truncate check fails
    }
    await runCurrentBatchConfirmed(jobIds);
  };

  const collectMissingDependenciesForCurrent = (
    curJob: MigMappingJob,
    curDependsOn: string[],
    jobsList: MigMappingJob[]
  ): { missingEnabled: MigMappingJob[]; missingDisabled: MigMappingJob[] } => {
    const byCode = new Map(jobsList.map((j) => [j.jobCode, j]));
    const visited = new Set<string>([curJob.jobCode]);
    const queue = [...curDependsOn];
    const missingEnabled: MigMappingJob[] = [];
    const missingDisabled: MigMappingJob[] = [];

    const parseDeps = (item: MigMappingJob): string[] => {
      if (!item.dependsOnJson) return [];
      try {
        const parsed = JSON.parse(item.dependsOnJson);
        if (Array.isArray(parsed)) {
          return parsed.filter((x): x is string => typeof x === 'string' && x.trim().length > 0);
        }
      } catch {
        // ignore invalid dependsOnJson
      }
      return [];
    };

    while (queue.length > 0) {
      const depCode = queue.shift()!;
      if (!depCode || visited.has(depCode)) continue;
      visited.add(depCode);
      const depJob = byCode.get(depCode);
      if (!depJob) continue;
      if (depJob.enabled === 1) missingEnabled.push(depJob);
      else missingDisabled.push(depJob);
      for (const nextDep of parseDeps(depJob)) {
        if (!visited.has(nextDep)) queue.push(nextDep);
      }
    }
    return { missingEnabled, missingDisabled };
  };

  const handleRunCurrentJob = async () => {
    if (!project || !jobRef.current || !dslRef.current || runningCurrentJob) return;

    // Wait briefly if a background auto-save is currently in flight
    if (inFlightSaveRef.current) {
      const deadline = Date.now() + 4000;
      while (inFlightSaveRef.current && Date.now() < deadline) {
        await new Promise((r) => window.setTimeout(r, 80));
      }
      if (inFlightSaveRef.current) {
        message.info('当前正在保存配置，请稍后再点击执行');
        return;
      }
    }

    if (viewModeRef.current === 'json') {
      try {
        JSON.parse(rawDslTextRef.current);
      } catch {
        message.error('JSON 源码存在语法错误，请先修正后再执行');
        return;
      }
    } else {
      const blockingErrors = validationSummaryRef.current.errors;
      if (blockingErrors.length > 0) {
        message.error(`当前配置存在 ${blockingErrors.length} 项校验错误，请先修正后再执行`);
        setValidationOpen(true);
        handleLocateIssue(blockingErrors[0]);
        return;
      }
    }

    // Gentle non-blocking reminder if any field across targets is still marked PENDING / AI_DRAFT
    let pendingReviewCount = 0;
    try {
      const inspectDsl: MappingJobDsl | null =
        viewModeRef.current === 'json'
          ? (JSON.parse(rawDslTextRef.current) as MappingJobDsl)
          : dslRef.current;
      (inspectDsl?.targets || []).forEach((t) => {
        (t.fieldMappings || []).forEach((fm) => {
          if (fm.reviewStatus === 'PENDING' || fm.reviewStatus === 'AI_DRAFT') {
            pendingReviewCount += 1;
          }
        });
      });
    } catch {
      // JSON syntax already validated above
    }
    if (pendingReviewCount > 0) {
      const proceedConfirmed = await new Promise<boolean>((resolve) => {
        Modal.confirm({
          title: '存在待确认字段映射',
          icon: (
            <AlertTriangle
              size={18}
              strokeWidth={2}
              style={{ color: 'var(--status-amber)', marginRight: 8, flexShrink: 0, marginTop: 2 }}
            />
          ),
          content: (
            <div
              style={{
                marginTop: 8,
                padding: '10px 12px',
                borderRadius: 8,
                background: 'var(--status-amber-soft)',
                border: '1px solid var(--status-amber-border)',
                color: 'var(--status-amber-text)',
                fontSize: 'var(--fs-sm)',
                lineHeight: 1.6,
              }}
            >
              当前任务尚有 <strong className="mono">{pendingReviewCount}</strong> 个字段标记为「待确认」，不影响执行，是否确认继续启动迁移？
            </div>
          ),
          okText: '继续启动迁移',
          cancelText: '返回核对',
          onOk: () => resolve(true),
          onCancel: () => resolve(false),
        });
      });
      if (!proceedConfirmed) return;
    }

    // Save automatically if there are unsaved changes before running
    const latestPayload = getLatestPayloadText();
    const reallyDirty = Boolean(
      dslRef.current && lastSavedPayloadRef.current && latestPayload !== lastSavedPayloadRef.current
    );
    if (reallyDirty) {
      const savedOk = await performSave(false);
      if (!savedOk) return;
    }

    const curJob = jobRef.current;
    if (!curJob) return;

    // If current task is disabled, ask to enable and run in one click
    if (curJob.enabled !== 1) {
      const enableConfirmed = await new Promise<boolean>((resolve) => {
        Modal.confirm({
          title: '当前任务处于停用状态',
          content: '停用状态的任务无法直接执行，是否立即启用本任务并开始迁移？',
          okText: '启用并执行',
          cancelText: '取消',
          onOk: () => resolve(true),
          onCancel: () => resolve(false),
        });
      });
      if (!enableConfirmed) return;
      setRunningCurrentJob(true);
      try {
        await api.batchSetJobsEnabled(project.id, [curJob.id], 1);
        const enabledJob = { ...curJob, enabled: 1 };
        jobRef.current = enabledJob;
        setJob(enabledJob);
        setAllJobs((prev) => prev.map((x) => (x.id === curJob.id ? { ...x, enabled: 1 } : x)));
      } catch (e: unknown) {
        setRunningCurrentJob(false);
        message.error(e instanceof Error ? e.message : '启用任务失败');
        return;
      }
      setRunningCurrentJob(false);
    }

    const latestJob = jobRef.current || curJob;
    const { missingEnabled, missingDisabled } = collectMissingDependenciesForCurrent(
      latestJob,
      dslRef.current?.dependsOn || [],
      allJobs
    );
    if (missingEnabled.length > 0 || missingDisabled.length > 0) {
      setRunDepConfirm({ currentJob: latestJob, missingEnabled, missingDisabled });
      return;
    }

    await executeCurrentBatch([latestJob.id]);
  };

  const handleToggleAutoSave = (checked: boolean) => {
    setAutoSaveEnabled(checked);
    try {
      window.localStorage.setItem(AUTOSAVE_PREF_KEY, String(checked));
    } catch {
      // ignore
    }
    if (!checked && debounceTimerRef.current) {
      window.clearTimeout(debounceTimerRef.current);
      debounceTimerRef.current = null;
    }
  };

  const handleRestoreDraft = () => {
    if (!pendingDraft || !project) return;
    try {
      const parsed = normalizeJobDsl(JSON.parse(pendingDraft.dslText));
      const canonical = JSON.stringify(parsed, null, 2);
      userTouchedRef.current = true;
      dslRef.current = parsed;
      setDsl(parsed);
      setDebouncedDsl(parsed);
      setRawDslText(canonical);
      setSerializedPayload(canonical);
      setPendingDraft(null);
      refreshSourceColumns(project, parsed);
      refreshTargetColumns(project, parsed.targets);
      message.success('已恢复本地草稿内容');
    } catch {
      userTouchedRef.current = true;
      setMappingViewMode('json');
      setRawDslText(pendingDraft.dslText);
      setPendingDraft(null);
      message.info('已恢复本地草稿至 JSON 源码视图，请修正语法后保存');
    }
  };

  const handleDiscardDraft = () => {
    if (job) clearLocalDraft(job.id);
    setPendingDraft(null);
    message.info('已丢弃本地草稿');
  };

  const handleQuickFixIssue = useCallback(
    (issue: MappingValidationIssue) => {
      if (!dslRef.current) return;
      const fix = getQuickFixForIssue(issue, dslRef.current, targetColsMap);
      if (!fix) return;
      let applied = false;
      updateDsl((draft) => {
        applied = fix.apply(draft);
        return draft;
      });
      if (applied) {
        message.success(`已一键修复：${fix.label}（可按 Ctrl+Z 撤销）`);
      }
    },
    [targetColsMap, updateDsl]
  );

  const handleQuickFixAllSafe = useCallback(() => {
    if (!dslRef.current) return;
    let count = 0;
    updateDsl((draft) => {
      count = applyAllSafeQuickFixes(validationSummary.issues, draft, targetColsMap);
      return draft;
    });
    if (count > 0) {
      message.success(`已一键安全修复 ${count} 项体检问题（可按 Ctrl+Z 撤销）`);
    } else {
      message.info('当前没有可自动批量修复的安全项');
    }
  }, [validationSummary.issues, targetColsMap, updateDsl]);

  const executeLeaveNavigation = (dest: string) => {
    if (dest === '__HISTORY_BACK__') {
      allowPopstateBypassRef.current = true;
      dirtyGuardPushedRef.current = false;
      window.history.back();
      return;
    }
    dirtyGuardPushedRef.current = false;
    navigate(dest);
  };

  const navigateWithUnsavedGuard = async (dest: string) => {
    if (navigatingGuard) return;
    const latestPayload = getLatestPayloadText();
    const reallyDirty = Boolean(dslRef.current && lastSavedPayloadRef.current && latestPayload !== lastSavedPayloadRef.current);
    if (!reallyDirty) {
      executeLeaveNavigation(dest);
      return;
    }
    pendingNavDestRef.current = dest;
    if (autoSaveEnabled) {
      setNavigatingGuard(true);
      try {
        const ok = await performSave(true);
        if (ok) {
          pendingNavDestRef.current = null;
          executeLeaveNavigation(dest);
          return;
        }
      } finally {
        setNavigatingGuard(false);
      }
      setLeaveConfirmMode('autosave_failed');
      setLeaveConfirmOpen(true);
      return;
    }
    setLeaveConfirmMode('unsaved');
    setLeaveConfirmOpen(true);
  };

  const handleBackToWorkspace = async () => {
    if (!project) return;
    await navigateWithUnsavedGuard(`/projects/${project.id}/workspace?tab=dag`);
  };

  const handleNavigateModule = async (moduleId: string) => {
    if (!moduleId) return;
    await navigateWithUnsavedGuard(`/projects?moduleId=${encodeURIComponent(moduleId)}`);
  };

  const handleSwitchJob = async (targetJobId: string) => {
    if (!project || !targetJobId || targetJobId === job?.id) return;
    await navigateWithUnsavedGuard(`/projects/${project.id}/jobs/${targetJobId}/editor`);
  };

  const handleLeaveDirect = () => {
    if (!project) return;
    const latestPayload = getLatestPayloadText();
    if (jobRef.current && latestPayload && latestPayload !== lastSavedPayloadRef.current) {
      writeLocalDraft(jobRef.current.id, latestPayload, jobRef.current.version);
    }
    const dest = pendingNavDestRef.current || `/projects/${project.id}/workspace?tab=dag`;
    pendingNavDestRef.current = null;
    setLeaveConfirmOpen(false);
    executeLeaveNavigation(dest);
  };

  const handleSaveAndLeave = async () => {
    if (!project) return;
    setLeaveSaving(true);
    try {
      const ok = await performSave(false);
      if (ok) {
        const dest = pendingNavDestRef.current || `/projects/${project.id}/workspace?tab=dag`;
        pendingNavDestRef.current = null;
        setLeaveConfirmOpen(false);
        executeLeaveNavigation(dest);
      }
    } finally {
      setLeaveSaving(false);
    }
  };

  // Auto-save scheduling: 3s idle debounce + 30s max-wait guarantee + 1s localStorage backup
  useEffect(() => {
    if (loading || !job || !dsl) return;

    if (!isDirty) {
      if (debounceTimerRef.current) {
        window.clearTimeout(debounceTimerRef.current);
        debounceTimerRef.current = null;
      }
      firstDirtyAtRef.current = null;
      if (autoSaveStatus === 'dirty' || autoSaveStatus === 'draft_only') {
        setAutoSaveStatus('saved');
        setAutoSaveReason('');
      }
      return;
    }

    if (firstDirtyAtRef.current === null) {
      firstDirtyAtRef.current = Date.now();
    }

    // 1s debounced localStorage draft backup
    if (userTouchedRef.current) {
      if (localDraftTimerRef.current) window.clearTimeout(localDraftTimerRef.current);
      localDraftTimerRef.current = window.setTimeout(() => {
        const latest = getLatestPayloadText();
        if (jobRef.current && latest && latest !== lastSavedPayloadRef.current) {
          writeLocalDraft(jobRef.current.id, latest, jobRef.current.version);
        }
      }, 1000);
    }

    if (!inFlightSaveRef.current && autoSaveStatus !== 'draft_only') {
      setAutoSaveStatus('dirty');
    }

    if (!autoSaveEnabled || collabMode === 'READONLY_WATCH' || Boolean(versionConflict)) return;

    if (debounceTimerRef.current) {
      window.clearTimeout(debounceTimerRef.current);
    }
    const elapsed = Date.now() - firstDirtyAtRef.current;
    const delay = elapsed >= AUTOSAVE_MAX_WAIT_MS ? 0 : Math.min(AUTOSAVE_DEBOUNCE_MS, AUTOSAVE_MAX_WAIT_MS - elapsed);
    debounceTimerRef.current = window.setTimeout(() => {
      void performSave(true);
    }, delay);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [currentPayload, isDirty, autoSaveEnabled, loading, collabMode, versionConflict]);

  // Cleanup timers + flush localStorage draft immediately on unmount if dirty
  useEffect(() => {
    return () => {
      if (debounceTimerRef.current) window.clearTimeout(debounceTimerRef.current);
      if (localDraftTimerRef.current) window.clearTimeout(localDraftTimerRef.current);
      if (flashTimerRef.current) window.clearTimeout(flashTimerRef.current);
      if (sectionFlashTimerRef.current) window.clearTimeout(sectionFlashTimerRef.current);
      if (sectionScrollTimerRef.current) window.clearTimeout(sectionScrollTimerRef.current);
      if (newlyMatchedTimerRef.current) window.clearTimeout(newlyMatchedTimerRef.current);

      if (jobRef.current && lastSavedPayloadRef.current) {
        const latest =
          viewModeRef.current === 'json'
            ? rawDslTextRef.current
            : dslRef.current
              ? JSON.stringify(dslRef.current, null, 2)
              : currentPayloadRef.current;
        if (latest && latest !== lastSavedPayloadRef.current) {
          writeLocalDraft(jobRef.current.id, latest, jobRef.current.version);
        }
      }
    };
  }, []);

  const handleAddFieldRow = useCallback(() => {
    const tIdx = activeTargetIdx;
    const curTgt = dslRef.current?.targets?.[tIdx];
    if (!curTgt) return;
    const existingTargetsLower = new Set(
      (curTgt.fieldMappings || [])
        .map((fm) => (fm.targetCol || '').trim().toLowerCase())
        .filter(Boolean)
    );
    const nextUnmapped = currentTargetColMetas.find(
      (c) => !existingTargetsLower.has(c.name.toLowerCase())
    );
    const isAllMappedPlaceholder = !nextUnmapped && currentTargetColMetas.length > 0;
    const newRow: FieldMappingSpec = nextUnmapped
      ? {
          targetCol: nextUnmapped.name,
          mode: 'DIRECT',
          transforms: defaultTransformsForTargetCol(nextUnmapped),
          onExceedLen: 'ERROR',
        }
      : {
          targetCol: '',
          mode: 'DIRECT',
          transforms: [],
          onExceedLen: 'ERROR',
          ...(isAllMappedPlaceholder
            ? {
                reviewStatus: 'PENDING' as FieldReviewStatus,
                remark: PENDING_TARGET_COL_DEFAULT_REMARK,
                remarkUpdatedAt: nowReviewTimestamp(),
              }
            : {}),
        };
    const newUid = getRowUid(newRow);
    setFieldSearch('');
    setFieldFilterStatus('all');
    updateDsl((d) => {
      d.targets[tIdx]?.fieldMappings.push(newRow);
      return d;
    });
    let attempts = 0;
    const tryFocusAddedRow = () => {
      attempts += 1;
      const focused = fieldGridRef.current?.focusCell(newUid, 'source');
      if (!focused && attempts < 10) {
        window.requestAnimationFrame(tryFocusAddedRow);
      }
    };
    window.requestAnimationFrame(tryFocusAddedRow);
  }, [activeTargetIdx, currentTargetColMetas, updateDsl]);

  // Keep latest shortcut handlers/state in ref so keydown listener never suffers stale closures (fixes Alt+[ / Alt+])
  const shortcutCtxRef = useRef({
    allJobs,
    activeTargetIdx,
    handleSwitchJob: (_id: string) => {},
    performSave: (_auto: boolean) => {},
    addFieldRow: () => {},
  });
  shortcutCtxRef.current.allJobs = allJobs;
  shortcutCtxRef.current.activeTargetIdx = activeTargetIdx;
  shortcutCtxRef.current.handleSwitchJob = (id: string) => {
    void handleSwitchJob(id);
  };
  shortcutCtxRef.current.performSave = (auto: boolean) => {
    void performSave(auto);
  };
  shortcutCtxRef.current.addFieldRow = handleAddFieldRow;

  // Keyboard shortcuts: Ctrl+S (save), Ctrl+F (focus field search), Alt+N (add row), Ctrl+Z/Y (Undo/Redo), Alt+[/] (prev/next job)
  useEffect(() => {
    const hasOpenDomOverlay = () =>
      Boolean(
        document.querySelector(
          '.ant-modal-wrap:not([style*="display: none"]), .ant-drawer-open'
        )
      );

    const onKeyDown = (e: KeyboardEvent) => {
      const eventTarget = e.target as HTMLElement | null;
      if (eventTarget?.closest('.ant-popover')) return;
      const overlayBlocked = anyOverlayOpenRef.current || hasOpenDomOverlay();

      if (e.altKey && !e.ctrlKey && !e.metaKey && (e.key === '[' || e.key === ']')) {
        const jobs = shortcutCtxRef.current.allJobs;
        if (overlayBlocked || jobs.length <= 1 || !jobRef.current) return;
        const idx = jobs.findIndex((j) => j.id === jobRef.current?.id);
        if (idx < 0) return;
        const nextIdx = e.key === '[' ? idx - 1 : idx + 1;
        if (nextIdx >= 0 && nextIdx < jobs.length) {
          e.preventDefault();
          shortcutCtxRef.current.handleSwitchJob(jobs[nextIdx].id);
        }
        return;
      }

      if (e.altKey && !e.ctrlKey && !e.metaKey && e.key.toLowerCase() === 'n') {
        if (overlayBlocked || viewModeRef.current !== 'table') return;
        e.preventDefault();
        shortcutCtxRef.current.addFieldRow();
        return;
      }

      if (!(e.ctrlKey || e.metaKey)) return;
      const key = e.key.toLowerCase();

      if (key === 'f' && !e.shiftKey) {
        if (overlayBlocked) return;
        if (viewModeRef.current === 'table' && fieldSearchInputRef.current) {
          e.preventDefault();
          fieldSearchInputRef.current.focus();
          fieldSearchInputRef.current.select();
        } else if (viewModeRef.current === 'visual' && visualSearchInputRef.current) {
          e.preventDefault();
          visualSearchInputRef.current.focus();
          visualSearchInputRef.current.select();
        }
        return;
      }

      if (key === 's') {
        if (overlayBlocked) return;
        e.preventDefault();
        shortcutCtxRef.current.performSave(false);
        return;
      }

      if (key === 'z' || key === 'y') {
        if (overlayBlocked || viewModeRef.current === 'json') return;
        const target = e.target as HTMLElement | null;
        if (
          target &&
          (target.tagName === 'INPUT' ||
            target.tagName === 'TEXTAREA' ||
            target.isContentEditable ||
            target.closest('.cm-editor'))
        ) {
          return;
        }
        if (key === 'z' && !e.shiftKey) {
          if (undoStackRef.current.length > 0) {
            e.preventDefault();
            handleUndo();
          }
        } else if ((key === 'z' && e.shiftKey) || key === 'y') {
          if (redoStackRef.current.length > 0) {
            e.preventDefault();
            handleRedo();
          }
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [handleUndo, handleRedo]);

  // Browser back-button (popstate) unsaved changes guard
  useEffect(() => {
    if (isDirty && !dirtyGuardPushedRef.current) {
      window.history.pushState({ ...(window.history.state || {}), __editorDirtyGuard: true }, '', window.location.href);
      dirtyGuardPushedRef.current = true;
    }
  }, [isDirty]);

  useEffect(() => {
    const onPopState = () => {
      if (allowPopstateBypassRef.current) {
        allowPopstateBypassRef.current = false;
        return;
      }
      const latest =
        viewModeRef.current === 'json'
          ? rawDslTextRef.current
          : dslRef.current
            ? JSON.stringify(dslRef.current, null, 2)
            : currentPayloadRef.current;
      const reallyDirty = Boolean(
        jobRef.current &&
          dslRef.current &&
          lastSavedPayloadRef.current &&
          latest &&
          latest !== lastSavedPayloadRef.current
      );
      if (reallyDirty) {
        window.history.pushState({ ...(window.history.state || {}), __editorDirtyGuard: true }, '', window.location.href);
        dirtyGuardPushedRef.current = true;
        pendingNavDestRef.current = '__HISTORY_BACK__';
        setLeaveConfirmMode('unsaved');
        setLeaveConfirmOpen(true);
      } else if (dirtyGuardPushedRef.current) {
        dirtyGuardPushedRef.current = false;
        allowPopstateBypassRef.current = true;
        window.history.back();
      }
    };
    window.addEventListener('popstate', onPopState);
    return () => window.removeEventListener('popstate', onPopState);
  }, []);

  // Browser close / reload guard + synchronous localStorage backup
  useEffect(() => {
    const onBeforeUnload = (e: BeforeUnloadEvent) => {
      if (jobRef.current && lastSavedPayloadRef.current) {
        const latest =
          viewModeRef.current === 'json'
            ? rawDslTextRef.current
            : dslRef.current
              ? JSON.stringify(dslRef.current, null, 2)
              : currentPayloadRef.current;
        if (latest && latest !== lastSavedPayloadRef.current) {
          writeLocalDraft(jobRef.current.id, latest, jobRef.current.version);
          e.preventDefault();
          e.returnValue = '';
        }
      }
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => window.removeEventListener('beforeunload', onBeforeUnload);
  }, []);

  const executeDryRun = async (overrideSandbox?: boolean, overrideSampleSize?: number) => {
    const curJob = jobRef.current;
    const curDsl = dslRef.current;
    if (!curJob || !curDsl) return;
    const useSandbox = overrideSandbox !== undefined ? overrideSandbox : dryRunSandboxWrite;
    const effectiveSampleSize = overrideSampleSize !== undefined ? overrideSampleSize : dryRunSampleSize;
    setDryRunOpen(true);
    setDryRunLoading(true);
    try {
      const jsonStr = viewModeRef.current === 'json' ? rawDslTextRef.current : JSON.stringify(curDsl);
      const res = await api.dryRunJob(curJob.id, jsonStr, effectiveSampleSize, useSandbox);
      setDryRunResult(res);
    } catch (e: unknown) {
      const errText = e instanceof Error ? e.message : '抽样试跑失败';
      message.error(errText);
      setDryRunResult({
        sampleSql: '',
        sourceColumns: [],
        sourceRows: [],
        targets: {},
        errors: [{ rowIndex: -1, message: errText }],
      });
    } finally {
      setDryRunLoading(false);
    }
  };

  const handleDryRun = async (overrideSandbox?: boolean, overrideSampleSize?: number) => {
    if (!job || !dsl) return;
    if (mappingViewMode === 'json' && jsonSyntaxError) {
      message.error(`JSON DSL 语法错误：${jsonSyntaxError}`);
      return;
    }
    const blockingErrors = validationSummary.errors;
    if (mappingViewMode !== 'json' && blockingErrors.length > 0) {
      Modal.confirm({
        title: `检测到 ${blockingErrors.length} 项校验错误，仍要尝试抽样试跑吗？`,
        width: 520,
        content: (
          <div style={{ marginTop: 8 }}>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
              以下错误可能导致试跑报错或结果异常：
            </div>
            <ul style={{ margin: 0, paddingLeft: 18, fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)' }}>
              {blockingErrors.slice(0, 3).map((err) => (
                <li key={err.id} style={{ marginBottom: 4 }}>
                  <span className="mono">[{err.scopeLabel}]</span> {err.title}
                </li>
              ))}
              {blockingErrors.length > 3 && (
                <li style={{ color: 'var(--text-muted)' }}>另有 {blockingErrors.length - 3} 项错误…</li>
              )}
            </ul>
          </div>
        ),
        okText: '仍然试跑',
        cancelText: '去定位修正',
        onOk: () => void executeDryRun(overrideSandbox, overrideSampleSize),
        onCancel: () => {
          setValidationOpen(true);
          handleLocateIssue(blockingErrors[0]);
        },
      });
      return;
    }
    await executeDryRun(overrideSandbox, overrideSampleSize);
  };

  const handlePreviewSource = async () => {
    if (!project || !dsl) return;
    setPreviewLoading(true);
    try {
      const res = await api.previewSource(project.id, dsl.source, 10);
      if (dsl.source.mode === 'CUSTOM_SQL') {
        setCustomSqlError(null);
        if (res.columns.length > 0) {
          commitSrcColumns(
            mergeSrcColumnsWithExisting(res.columns, srcColumnsRef.current),
            dsl.source
          );
        }
      }
      setPreviewData(res);
      setPreviewOpen(true);
    } catch (e: unknown) {
      const errMsg = e instanceof Error ? e.message : '预览源 SQL 失败';
      if (dsl.source.mode === 'CUSTOM_SQL') {
        setCustomSqlError({ title: '自定义 SQL 预览失败', detail: errMsg });
      }
      message.error(errMsg);
    } finally {
      setPreviewLoading(false);
    }
  };

  const handleAutoMatch = async () => {
    if (!currentTarget) return;
    const tCols = currentTargetColMetas.map((c) => ({
      name: c.name,
      comment: c.comment,
      canonicalType: c.canonicalType,
    }));
    if (srcColumns.length === 0 || tCols.length === 0) {
      message.warning('请确保源表与目标表元数据已加载');
      return;
    }

    const isEffectivelyMapped = (f: FieldMappingSpec): boolean => {
      const m = (f.mode || 'DIRECT').toUpperCase();
      if (m === 'CONST') return f.constVal !== undefined && f.constVal !== null;
      if (m === 'EXPR') return !!(f.expr && f.expr.trim());
      if (m === 'DICT') return !!(f.sourceCol && f.sourceCol.trim() && f.dictCode && f.dictCode.trim());
      return !!(f.sourceCol && f.sourceCol.trim());
    };

    const alreadyBoundTargetCols = new Set<string>();
    const alreadyUsedSrcCols = new Set<string>();
    const isSingleMode = dsl?.source.mode === 'SINGLE';
    const stripAliasLower = (col: string) => {
      const low = col.trim().toLowerCase();
      const dot = low.indexOf('.');
      return dot >= 0 ? low.slice(dot + 1) : low;
    };
    currentTarget.fieldMappings.forEach((f) => {
      if (isEffectivelyMapped(f)) {
        const tKey = (f.targetCol || '').trim().toLowerCase();
        if (tKey) alreadyBoundTargetCols.add(tKey);
        if (f.sourceCol && f.sourceCol.trim()) {
          const low = f.sourceCol.trim().toLowerCase();
          alreadyUsedSrcCols.add(low);
          if (isSingleMode) {
            alreadyUsedSrcCols.add(stripAliasLower(low));
          }
        }
      }
    });

    // Only ask backend to match remaining unmapped target columns so already-mapped columns never steal source columns
    const unmappedTargetCols = tCols.filter((tc) => !alreadyBoundTargetCols.has(tc.name.toLowerCase()));
    const availableSrcCols = srcColumns
      .filter((sc) => {
        const low = sc.name.toLowerCase();
        if (alreadyUsedSrcCols.has(low)) return false;
        if (isSingleMode && alreadyUsedSrcCols.has(stripAliasLower(low))) return false;
        return true;
      })
      .map((c) => ({ name: c.name, comment: c.comment, canonicalType: c.canonicalType }));

    const sourceTableContext =
      dsl?.source.mode === 'SINGLE' ? dsl.source.baseTable?.table : undefined;
    const targetTableContext = currentTarget.table || undefined;

    try {
      const pairs =
        unmappedTargetCols.length > 0 && availableSrcCols.length > 0
          ? await api.autoMatch(availableSrcCols, unmappedTargetCols, {
              sourceTable: sourceTableContext,
              targetTable: targetTableContext,
              projectId: project?.id,
              excludeJobId: job?.id,
            })
          : [];
      const hadNoRows = currentTarget.fieldMappings.length === 0;
      if (pairs.length === 0 && !hadNoRows) {
        message.info(
          unmappedTargetCols.length === 0
            ? '目标表所有字段均已配置映射'
            : '未发现可新增自动匹配的字段，请手动选择或使用表达式配置'
        );
        return;
      }
      const pairObjMap = new Map(pairs.map((p) => [p.targetCol.toLowerCase(), p]));
      const targetMetaKeySet = new Set(tCols.map((tc) => tc.name.toLowerCase()));
      const targetMetaByName = new Map(currentTargetColMetas.map((c) => [c.name.toLowerCase(), c]));
      const matchedUids = new Set<string>();

      updateDsl((draft) => {
        const tgt = draft.targets[activeTargetIdx];
        const curByCol = new Map<string, FieldMappingSpec>();
        tgt.fieldMappings.forEach((f) => {
          const k = (f.targetCol || '').trim().toLowerCase();
          if (k && !curByCol.has(k)) {
            curByCol.set(k, f);
          }
        });
        const hadNoRows = tgt.fieldMappings.length === 0;
        const merged: FieldMappingSpec[] = [];

        tCols.forEach((tc) => {
          const key = tc.name.toLowerCase();
          const ex = curByCol.get(key);
          const pair = pairObjMap.get(key);
          const matched = pair?.sourceCol;
          const memPatch: Partial<FieldMappingSpec> =
            pair && pair.memoryHits && pair.memoryHits > 0
              ? {
                  ...(pair.suggestedMode ? { mode: pair.suggestedMode } : {}),
                  ...(pair.suggestedDictCode ? { dictCode: pair.suggestedDictCode } : {}),
                  ...(pair.suggestedExpr !== undefined && pair.suggestedExpr !== ''
                    ? { expr: pair.suggestedExpr }
                    : {}),
                  ...(pair.suggestedConstVal !== undefined
                    ? { constVal: pair.suggestedConstVal }
                    : {}),
                  ...(pair.suggestedDefaultVal !== undefined ? { defaultVal: pair.suggestedDefaultVal } : {}),
                  ...(pair.suggestedTransforms && pair.suggestedTransforms.length > 0
                    ? { transforms: pair.suggestedTransforms }
                    : {}),
                  ...(pair.suggestedOnExceedLen ? { onExceedLen: pair.suggestedOnExceedLen } : {}),
                }
              : {};
          const hasMemoryValue = Boolean(
            pair &&
              pair.memoryHits &&
              pair.memoryHits > 0 &&
              ((pair.suggestedMode === 'EXPR' && pair.suggestedExpr) ||
                (pair.suggestedMode === 'CONST' && pair.suggestedConstVal !== undefined))
          );
          const hasMatch = Boolean(matched || hasMemoryValue);

          if (ex) {
            if (!isEffectivelyMapped(ex) && hasMatch) {
              const updatedRow = attachRowUid(
                { ...ex, ...(matched ? { sourceCol: matched } : {}), ...memPatch },
                getRowUid(ex)
              );
              matchedUids.add(getRowUid(updatedRow));
              merged.push(updatedRow);
            } else {
              merged.push(ex);
            }
          } else if (hasMatch || hadNoRows) {
            const newRow: FieldMappingSpec = {
              targetCol: tc.name,
              mode: 'DIRECT',
              sourceCol: matched || undefined,
              transforms:
                memPatch.mode === 'CONST' ? [] : defaultTransformsForTargetCol(targetMetaByName.get(key)),
              onExceedLen: 'ERROR',
              ...memPatch,
            };
            if (hasMatch) matchedUids.add(getRowUid(newRow));
            merged.push(newRow);
          }
        });

        // Preserve any custom/extra or pending-target column rows that aren't in currentTargetColMetas
        tgt.fieldMappings.forEach((ex) => {
          const key = (ex.targetCol || '').trim().toLowerCase();
          if (!key || !targetMetaKeySet.has(key)) {
            merged.push(ex);
          }
        });

        tgt.fieldMappings = merged;
        return draft;
      });

      if (pairs.length === 0) {
        message.info(
          unmappedTargetCols.length === 0
            ? '目标表所有字段均已配置映射'
            : '未发现可新增自动匹配的字段，请手动选择或使用表达式配置'
        );
      } else {
        const exactOrNorm = pairs.filter((p) => p.reason === 'EXACT' || p.reason === 'NORM').length;
        const memoryUsed = pairs.filter((p) => (p.memoryHits || 0) > 0).length;
        const smartFuzzy = pairs.length - exactOrNorm;
        setNewlyMatchedUids(matchedUids);
        if (newlyMatchedTimerRef.current) window.clearTimeout(newlyMatchedTimerRef.current);
        newlyMatchedTimerRef.current = window.setTimeout(() => setNewlyMatchedUids(new Set()), 8000);
        const notifKey = 'editor-auto-match-toast';
        notification.success({
          key: notifKey,
          placement: 'bottomRight',
          duration: 7,
          message: `智能匹配已新关联 ${pairs.length} 个字段`,
          description: (
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
              精准/规范 <strong className="mono">{exactOrNorm}</strong> 个
              {smartFuzzy > 0 ? (
                <>
                  ，注释/模糊推荐 <strong className="mono">{smartFuzzy}</strong> 个
                </>
              ) : null}
              {memoryUsed > 0 ? (
                <>
                  ，项目记忆复用 <strong className="mono">{memoryUsed}</strong> 个
                </>
              ) : null}
              ，已在下方高亮新增行。
            </span>
          ),
          btn: (
            <Button
              size="small"
              icon={<Undo2 size={12} strokeWidth={2} />}
              onClick={() => {
                notification.destroy(notifKey);
                handleUndo();
              }}
            >
              撤销自动匹配
            </Button>
          ),
        });
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '智能匹配失败');
    }
  };

  const handleApplyUnionColumns = async (
    unionColumns: UnionColumnSpec[],
    options: { autoMatchTarget: boolean }
  ) => {
    if (!dsl) return;
    const unions = dsl.source.unionSources || [];
    const nextSrcCols: SourceColItem[] = unionColumns.map((uc) => {
      let foundMeta: ColumnMeta | undefined;
      let allConst = true;
      (uc.cells || []).forEach((cell, cIdx) => {
        if (cell?.kind !== 'CONST') allConst = false;
        if (!foundMeta && cell?.kind === 'COLUMN' && cell.value) {
          const tblName = unions[cIdx]?.table;
          if (tblName) {
            foundMeta = (unionTableColsMap[tblName] || []).find(
              (x) => x.name.toLowerCase() === cell.value!.toLowerCase()
            );
          }
        }
      });
      if (uc.autoCast) {
        return {
          name: uc.outputAlias,
          comment: foundMeta?.comment,
          nativeType: uc.canonicalType || 'STRING',
          canonicalType: uc.canonicalType || 'STRING',
          nullable: true,
        };
      }
      if (foundMeta) {
        return {
          name: uc.outputAlias,
          comment: foundMeta.comment,
          nativeType: foundMeta.nativeType,
          canonicalType: foundMeta.canonicalType,
          length: foundMeta.length,
          precision: foundMeta.precision,
          scale: foundMeta.scale,
          nullable: true,
        };
      }
      if (allConst) {
        return {
          name: uc.outputAlias,
          comment: '来源标识 / 常量列',
          nativeType: 'VARCHAR',
          canonicalType: 'STRING',
          nullable: false,
        };
      }
      return {
        name: uc.outputAlias,
        nativeType: uc.canonicalType || 'STRING',
        canonicalType: uc.canonicalType || 'STRING',
        nullable: true,
      };
    });

    const newSrcSet = new Set(nextSrcCols.map((c) => c.name.toLowerCase()));
    let autoMatchedCount = 0;

    let updatedAfterAlign: MappingJobDsl | null = null;
    if (options.autoMatchTarget && currentTarget && currentTargetColMetas.length > 0) {
      try {
        const tCols = currentTargetColMetas.map((c) => ({
          name: c.name,
          comment: c.comment,
          canonicalType: c.canonicalType,
        }));
        const pairs = await api.autoMatch(
          nextSrcCols.map((c) => ({ name: c.name, comment: c.comment, canonicalType: c.canonicalType })),
          tCols,
          { targetTable: currentTarget.table || undefined }
        );
        const pairMap = new Map(pairs.map((p) => [p.targetCol.toLowerCase(), p.sourceCol]));
        autoMatchedCount = pairs.length;

        updatedAfterAlign = updateDsl((draft) => {
          draft.source.unionColumns = unionColumns;
          (draft.source.unionSources || []).forEach((u) => {
            u.selectColumns = [];
          });
          const tgt = draft.targets[activeTargetIdx];
          if (tgt) {
            const targetMetaByName = new Map(currentTargetColMetas.map((c) => [c.name.toLowerCase(), c]));
            const existingByCol = new Map(tgt.fieldMappings.map((f) => [f.targetCol.toLowerCase(), f]));
            tgt.fieldMappings = tCols.map((tc) => {
              const ex = existingByCol.get(tc.name.toLowerCase());
              const matched = pairMap.get(tc.name.toLowerCase());
              if (ex) {
                const mode = ex.mode === 'TRANSFORM' ? 'DIRECT' : ex.mode || 'DIRECT';
                if (mode === 'CONST' || mode === 'EXPR') return ex;
                if (ex.sourceCol && newSrcSet.has(ex.sourceCol.toLowerCase())) return ex;
                return attachRowUid({ ...ex, sourceCol: matched || ex.sourceCol }, getRowUid(ex));
              }
              return {
                targetCol: tc.name,
                mode: 'DIRECT',
                sourceCol: matched || undefined,
                transforms: defaultTransformsForTargetCol(targetMetaByName.get(tc.name.toLowerCase())),
                onExceedLen: 'ERROR',
              };
            });
          }
          return draft;
        });
      } catch {
        updatedAfterAlign = updateDsl((draft) => {
          draft.source.unionColumns = unionColumns;
          (draft.source.unionSources || []).forEach((u) => {
            u.selectColumns = [];
          });
          return draft;
        });
      }
    } else {
      updatedAfterAlign = updateDsl((draft) => {
        draft.source.unionColumns = unionColumns;
        (draft.source.unionSources || []).forEach((u) => {
          u.selectColumns = [];
        });
        return draft;
      });
    }

    if (updatedAfterAlign) {
      setDebouncedDsl(updatedAfterAlign);
    }
    commitSrcColumns(nextSrcCols, updatedAfterAlign?.source || dslRef.current?.source);
    setUnionAlignOpen(false);
    if (options.autoMatchTarget && autoMatchedCount > 0) {
      message.success(`已应用 ${unionColumns.length} 个合并对齐列，并自动关联 ${autoMatchedCount} 个目标表字段`);
    } else {
      message.success(`已应用 ${unionColumns.length} 个合并对齐列`);
    }
  };

  const refreshSrcTables = async (force = false, bypassCache = false) => {
    if (!project) return;
    const now = Date.now();
    if (!force && now - lastSrcFetchRef.current < 1500) return;
    lastSrcFetchRef.current = now;
    setSrcTablesLoading(true);
    try {
      const list = await api.listTables(project.sourceDsId, project.sourceSchema, bypassCache);
      setSrcTables((prev) => (tableSummariesEqual(prev, list) ? prev : list));
    } catch {
      // ignore
    } finally {
      setSrcTablesLoading(false);
    }
  };

  const refreshTgtTables = async (force = false, bypassCache = false) => {
    if (!project) return;
    const now = Date.now();
    if (!force && now - lastTgtFetchRef.current < 1500) return;
    lastTgtFetchRef.current = now;
    setTgtTablesLoading(true);
    try {
      const list = await api.listTables(project.targetDsId, project.targetSchema, bypassCache);
      setTgtTables((prev) => (tableSummariesEqual(prev, list) ? prev : list));
    } catch {
      // ignore
    } finally {
      setTgtTablesLoading(false);
    }
  };

  const schemaMismatchInfo = useMemo(() => {
    const projSrc = (project?.sourceSchema || '').trim();
    const projTgt = (project?.targetSchema || '').trim();
    if (!dsl || (!projSrc && !projTgt)) {
      return { hasMismatch: false, srcMismatches: [] as string[], tgtMismatches: [] as string[] };
    }
    const srcSet = new Set<string>();
    const tgtSet = new Set<string>();
    const srcMode = (dsl.source?.mode || 'SINGLE').toUpperCase();
    if (projSrc && srcMode !== 'CUSTOM_SQL') {
      if (srcMode === 'SINGLE' || srcMode === 'JOIN') {
        const baseSchema = (dsl.source?.baseTable?.schema || '').trim();
        if (dsl.source?.baseTable?.table && baseSchema !== projSrc) {
          srcSet.add(baseSchema || '(空)');
        }
      }
      if (srcMode === 'JOIN') {
        (dsl.source?.joins || []).forEach((j) => {
          const s = (j.schema || '').trim();
          if (j.table && s !== projSrc) {
            srcSet.add(s || '(空)');
          }
        });
      }
      if (srcMode === 'UNION') {
        (dsl.source?.unionSources || []).forEach((u) => {
          const s = (u.schema || '').trim();
          if (u.table && s !== projSrc) {
            srcSet.add(s || '(空)');
          }
        });
      }
    }
    if (projTgt) {
      (dsl.targets || []).forEach((t) => {
        const s = (t.schema || '').trim();
        if (t.table && s !== projTgt) {
          tgtSet.add(s || '(空)');
        }
      });
    }
    const srcMismatches = Array.from(srcSet);
    const tgtMismatches = Array.from(tgtSet);
    return {
      hasMismatch: srcMismatches.length > 0 || tgtMismatches.length > 0,
      srcMismatches,
      tgtMismatches,
    };
  }, [dsl, project?.sourceSchema, project?.targetSchema]);

  const handleSyncProjectSchemas = async () => {
    if (!project || !dsl) return;
    const projSrc = (project.sourceSchema || '').trim();
    const projTgt = (project.targetSchema || '').trim();
    const next = updateDsl((d) => {
      if (projSrc) {
        if (d.source?.baseTable) {
          d.source.baseTable.schema = projSrc;
        }
        (d.source?.joins || []).forEach((j) => {
          j.schema = projSrc;
        });
        (d.source?.unionSources || []).forEach((u) => {
          u.schema = projSrc;
        });
      }
      if (projTgt) {
        (d.targets || []).forEach((t) => {
          t.schema = projTgt;
        });
      }
      return d;
    });
    if (!next) return;
    setSchemaMismatchDismissed(false);
    message.success('已同步为当前迁移批次最新 Schema，请点击「保存版本」生效（或等待自动保存）');
    setMetaRefreshing(true);
    try {
      await Promise.all([
        refreshSourceColumns(project, next, true),
        refreshTargetColumns(project, next.targets, true),
      ]);
    } catch {
      // Errors are surfaced via metaError banner
    } finally {
      setMetaRefreshing(false);
    }
  };

  const handleRefreshMetadata = async () => {
    if (!project || !dsl) return;
    targetTableColsCacheRef.current.clear();
    targetTableColsInFlightRef.current.clear();
    sourceTableColsCacheRef.current.clear();
    sourceTableColsInFlightRef.current.clear();
    setMetaRefreshVersion((v) => v + 1);
    setMetaRefreshing(true);
    try {
      await Promise.all([
        refreshSrcTables(true, true),
        refreshTgtTables(true, true),
        refreshSourceColumns(project, dsl, true),
        refreshTargetColumns(project, dsl.targets, true),
      ]);
      message.success('已同步来源库与目标库最新表名及字段结构（当前未保存配置已保留）');
    } catch {
      message.error('刷新表结构失败');
    } finally {
      setMetaRefreshing(false);
    }
  };

  const openSnapshots = async () => {
    if (!job) return;
    setSnapOpen(true);
    setSnapshotsLoading(true);
    try {
      const list = await api.listSnapshots(job.id);
      setSnapshots(list);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载历史版本快照失败');
    } finally {
      setSnapshotsLoading(false);
    }
  };

  const handleExportCurrentJob = async () => {
    if (!job || !dsl) return;
    setExportingCurrentJob(true);
    try {
      const bundle = await api.exportJob(job.id);
      const hasLiveEdits = autoSaveStatus === 'dirty' || autoSaveStatus === 'draft_only';
      if (bundle.jobs && bundle.jobs.length > 0 && hasLiveEdits) {
        bundle.jobs[0] = {
          ...bundle.jobs[0],
          jobCode: dsl.jobCode || job.jobCode,
          jobName: dsl.jobName || job.jobName,
          dslJson: JSON.stringify(dsl),
          dependsOnJson: JSON.stringify(dsl.dependsOn || []),
        };
      }
      const { downloadJsonFile, sanitizeDownloadFileName } = await import('../utils/jobPortability');
      const baseName = sanitizeDownloadFileName(dsl.jobName || job.jobName || job.jobCode || 'mapping_job');
      downloadJsonFile(bundle, `${baseName}_job.json`);
      const dictCount = bundle.dicts?.length || 0;
      message.success(
        hasLiveEdits
          ? `已导出当前编辑态任务 JSON${dictCount > 0 ? `（含 ${dictCount} 个关联字典）` : ''}`
          : `已导出当前映射任务 JSON${dictCount > 0 ? `（含 ${dictCount} 个关联字典）` : ''}`
      );
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导出当前映射任务失败');
    } finally {
      setExportingCurrentJob(false);
    }
  };

  const handlePickEditorImportFile = async (file: File) => {
    try {
      const text = await file.text();
      const json = JSON.parse(text);
      const { parseImportedJobPayload } = await import('../utils/jobPortability');
      const parsed = parseImportedJobPayload(json);
      setEditorImportFileName(file.name);
      setEditorImportBundle(parsed);
      setEditorImportJobIndex(0);
      setEditorImportRewriteSchema(true);
      setEditorImportDicts(parsed.dicts.length > 0);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '解析任务 JSON 失败，请检查文件格式');
    }
  };

  const handleApplyEditorImport = async () => {
    if (!editorImportBundle || !job || !project) return;
    const picked = editorImportBundle.jobs[editorImportJobIndex];
    if (!picked || !picked.dsl) {
      message.error('所选任务缺少有效的映射规则定义');
      return;
    }
    setApplyingEditorImport(true);
    try {
      const cloned: MappingJobDsl = JSON.parse(JSON.stringify(picked.dsl));
      cloned.jobCode = job.jobCode;
      cloned.jobName = dsl?.jobName || job.jobName;
      if (editorImportRewriteSchema) {
        if (project.sourceSchema && cloned.source) {
          if (cloned.source.baseTable) {
            cloned.source.baseTable.schema = project.sourceSchema;
          }
          if (Array.isArray(cloned.source.joins)) {
            cloned.source.joins.forEach((jn) => {
              jn.schema = project.sourceSchema;
            });
          }
          if (Array.isArray(cloned.source.unionSources)) {
            cloned.source.unionSources.forEach((un) => {
              un.schema = project.sourceSchema;
            });
          }
        }
        if (project.targetSchema && Array.isArray(cloned.targets)) {
          cloned.targets.forEach((t) => {
            t.schema = project.targetSchema;
          });
        }
      }
      const normalized = normalizeJobDsl(cloned);
      updateDsl(() => normalized);
      setActiveTargetIdx(0);
      if (viewModeRef.current === 'json') {
        setRawDslText(JSON.stringify(normalized, null, 2));
      }

      let importedDictCount = 0;
      if (editorImportDicts && editorImportBundle.dicts.length > 0) {
        const existingCodes = new Set(
          dicts.map((d) => (d.dictCode || '').trim().toUpperCase()).filter(Boolean)
        );
        const existingNames = new Set(
          dicts.map((d) => (d.dictName || '').trim().toLowerCase()).filter(Boolean)
        );
        const toCreate: Array<{
          projectId: string;
          dictCode: string;
          dictName: string;
          remark?: string;
          items: typeof editorImportBundle.dicts[number]['items'];
        }> = [];
        for (const d of editorImportBundle.dicts) {
          const dCode = (d.dictCode || '').trim();
          const dName = (d.dictName || '').trim();
          if (!dCode || !dName) continue;
          if (existingCodes.has(dCode.toUpperCase()) || existingNames.has(dName.toLowerCase())) {
            continue;
          }
          existingCodes.add(dCode.toUpperCase());
          existingNames.add(dName.toLowerCase());
          toCreate.push({
            projectId: project.id,
            dictCode: dCode,
            dictName: dName,
            remark: d.remark,
            items: d.items || [],
          });
        }
        if (toCreate.length > 0) {
          const results = await Promise.allSettled(toCreate.map((item) => api.createDict(item)));
          importedDictCount = results.filter((r) => r.status === 'fulfilled').length;
        }
        if (importedDictCount > 0) {
          try {
            setDicts(await api.listDicts(project.id));
          } catch {
            // non-blocking dict refresh
          }
        }
      }

      await Promise.all([
        refreshSourceColumns(project, normalized),
        refreshTargetColumns(project, normalized.targets),
      ]);
      setEditorImportBundle(null);
      message.success(
        `已套用「${picked.jobName}」的映射配置${importedDictCount > 0 ? `（并补齐 ${importedDictCount} 个关联字典）` : ''}，可按 Ctrl+Z 撤销，确认无误后点击「保存版本」落库`
      );
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '套用导入配置失败');
    } finally {
      setApplyingEditorImport(false);
    }
  };

  const fieldFilterCounts = useMemo(() => {
    const list = currentTarget?.fieldMappings || [];
    let issues = 0;
    let unmapped = 0;
    let formulaDict = 0;
    let pending = 0;
    let remarked = 0;
    list.forEach((fm) => {
      const uid = getRowUid(fm);
      const rowIssues = fieldIssuesByUid.get(`${activeTargetIdx}:${uid}`) || [];
      const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT').toUpperCase();
      const isUnmapped =
        (mode === 'DIRECT' && !fm.sourceCol?.trim()) ||
        (mode === 'DICT' && (!fm.sourceCol?.trim() || !fm.dictCode?.trim())) ||
        (mode === 'EXPR' && !fm.expr?.trim()) ||
        (mode === 'CONST' && (fm.constVal === undefined || fm.constVal === '')) ||
        !fm.targetCol?.trim();
      if (rowIssues.length > 0) issues += 1;
      if (isUnmapped) unmapped += 1;
      if (mode === 'EXPR' || mode === 'DICT') formulaDict += 1;
      if (fm.reviewStatus === 'PENDING' || fm.reviewStatus === 'AI_DRAFT') pending += 1;
      if (Boolean(fm.remark?.trim())) remarked += 1;
    });
    return { all: list.length, issues, unmapped, formulaDict, pending, remarked };
  }, [currentTarget?.fieldMappings, fieldIssuesByUid, activeTargetIdx]);

  // Indexed + filtered + sorted field rows for current target (always preserves original row index `origIdx` & stable `uid`)
  const filteredFieldRows = useMemo(() => {
    const list = currentTarget?.fieldMappings || [];
    const q = deferredFieldSearch.trim().toLowerCase();
    const out: Array<{
      fm: FieldMappingSpec;
      origIdx: number;
      uid: string;
      issueRank: number;
      isUnmapped: boolean;
      reviewRank: number;
    }> = [];

    list.forEach((fm, origIdx) => {
      const uid = getRowUid(fm);
      const rowIssues = fieldIssuesByUid.get(`${activeTargetIdx}:${uid}`) || [];
      const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT').toUpperCase();
      const isUnmapped =
        (mode === 'DIRECT' && !fm.sourceCol?.trim()) ||
        (mode === 'DICT' && (!fm.sourceCol?.trim() || !fm.dictCode?.trim())) ||
        (mode === 'EXPR' && !fm.expr?.trim()) ||
        (mode === 'CONST' && (fm.constVal === undefined || fm.constVal === '')) ||
        !fm.targetCol?.trim();
      const isPendingReview = fm.reviewStatus === 'PENDING' || fm.reviewStatus === 'AI_DRAFT';
      const hasRemark = Boolean(fm.remark?.trim());

      if (fieldFilterStatus === 'issues' && rowIssues.length === 0) return;
      if (fieldFilterStatus === 'unmapped' && !isUnmapped) return;
      if (fieldFilterStatus === 'formula_dict' && mode !== 'EXPR' && mode !== 'DICT') return;
      if (fieldFilterStatus === 'pending' && !isPendingReview) return;
      if (fieldFilterStatus === 'remarked' && !hasRemark) return;

      if (q) {
        const tgtMeta = fm.targetCol ? currentTargetColMetaMap.get(fm.targetCol.toLowerCase()) : undefined;
        const srcMeta = fm.sourceCol ? srcColMetaMap.get(fm.sourceCol.toLowerCase()) : undefined;
        const haystack = [
          fm.targetCol || '',
          tgtMeta?.comment || '',
          fm.sourceCol || '',
          srcMeta?.comment || '',
          fm.expr || '',
          fm.constVal || '',
          fm.dictCode || '',
          fm.defaultVal || '',
          fm.remark || '',
        ]
          .join(' ')
          .toLowerCase();
        if (!haystack.includes(q)) return;
      }
      const hasErr = rowIssues.some((i) => i.severity === 'error');
      const hasWarn = rowIssues.length > 0;
      const issueRank = hasErr ? 0 : hasWarn ? 1 : 2;
      const reviewRank =
        fm.reviewStatus === 'PENDING'
          ? 0
          : fm.reviewStatus === 'AI_DRAFT'
            ? 1
            : hasRemark
              ? 2
              : 3;
      out.push({ fm, origIdx, uid, issueRank, isUnmapped, reviewRank });
    });

    if (fieldSortMode === 'issues_first') {
      out.sort((a, b) => (a.issueRank !== b.issueRank ? a.issueRank - b.issueRank : a.origIdx - b.origIdx));
    } else if (fieldSortMode === 'unmapped_first') {
      out.sort((a, b) =>
        a.isUnmapped !== b.isUnmapped ? (a.isUnmapped ? -1 : 1) : a.origIdx - b.origIdx
      );
    } else if (fieldSortMode === 'pending_first') {
      out.sort((a, b) => (a.reviewRank !== b.reviewRank ? a.reviewRank - b.reviewRank : a.origIdx - b.origIdx));
    } else if (fieldSortMode === 'target_asc') {
      out.sort((a, b) => {
        const ta = (a.fm.targetCol || '').trim();
        const tb = (b.fm.targetCol || '').trim();
        if (!ta && tb) return 1;
        if (ta && !tb) return -1;
        const cmp = ta.localeCompare(tb, undefined, { sensitivity: 'base' });
        return cmp !== 0 ? cmp : a.origIdx - b.origIdx;
      });
    }

    return out.map(({ fm, origIdx, uid }) => ({ fm, origIdx, uid }));
  }, [
    currentTarget?.fieldMappings,
    deferredFieldSearch,
    fieldFilterStatus,
    fieldSortMode,
    fieldIssuesByUid,
    activeTargetIdx,
    currentTargetColMetaMap,
    srcColMetaMap,
  ]);

  // P0-1: Always constrain selectedFieldUids to currently visible rows so search/filter switches never silently mutate hidden rows
  const visibleRowUidSet = useMemo(
    () => new Set(filteredFieldRows.map((r) => r.uid)),
    [filteredFieldRows]
  );
  visibleRowUidSetRef.current = visibleRowUidSet;

  useEffect(() => {
    setSelectedFieldUids((prev) => {
      if (prev.length === 0) return prev;
      const next = prev.filter((id) => visibleRowUidSet.has(id));
      return next.length === prev.length ? prev : next;
    });
  }, [visibleRowUidSet]);

  const visibleSelectedFieldUids = useMemo(
    () => selectedFieldUids.filter((u) => visibleRowUidSet.has(u)),
    [selectedFieldUids, visibleRowUidSet]
  );
  const selectedUidSet = useMemo(() => new Set(visibleSelectedFieldUids), [visibleSelectedFieldUids]);

  const exprSampleRowsMemo = useMemo(
    () =>
      dirtySampleMode
        ? recentDirty?.samples
            ?.map((s) => s.sourceRow)
            .filter((r): r is Record<string, unknown> => Boolean(r))
        : inlineSampleResult?.sourceRows,
    [dirtySampleMode, recentDirty?.samples, inlineSampleResult?.sourceRows]
  );

  // Computed target column sample rows for `$tgt.<COL>` live preview in SmartSourcePicker & ExpressionEditor sandbox
  const exprSampleTargetRowsMemo = useMemo(() => {
    if (!currentTarget) return undefined;
    const srcRows = exprSampleRowsMemo;
    if (!srcRows || srcRows.length === 0) {
      return activeSampleTargetRow ? [activeSampleTargetRow] : undefined;
    }
    const fms = currentTarget.fieldMappings || [];
    const stripNulFlag = dsl?.runtimePolicy?.stripNul !== false;
    const activeIdx = dirtySampleMode ? dirtySampleIdx : inlineSampleIdx;
    const bySource = activeSampleMatchedTarget?.previewRowsBySourceRow;
    const previewRows = activeSampleMatchedTarget?.previewRows;
    const limit = Math.min(srcRows.length, 20);
    const result: Record<string, unknown>[] = [];
    for (let i = 0; i < limit; i++) {
      const serverRow =
        (bySource && bySource[String(i)]?.[0]) ||
        previewRows?.[i] ||
        (i === activeIdx ? activeSampleTargetRow : undefined);
      const computed = computeTargetTableInlineSamples(fms, {
        sourceRow: srcRows[i],
        serverTargetRow: serverRow,
        targetColMetaMap: currentTargetColMetaMap,
        dictLookupMap,
        stripNul: stripNulFlag,
      });
      const merged: Record<string, unknown> = {};
      const computedLower = new Set(
        Object.keys(computed.targetValueMap).map((k) => k.toLowerCase())
      );
      if (serverRow) {
        for (const [k, v] of Object.entries(serverRow)) {
          if (!computedLower.has(k.toLowerCase())) {
            merged[k] = v;
          }
        }
      }
      for (const [k, v] of Object.entries(computed.targetValueMap)) {
        merged[k] = v;
      }
      result.push(merged);
    }
    return result;
  }, [
    currentTarget,
    exprSampleRowsMemo,
    activeSampleTargetRow,
    activeSampleMatchedTarget,
    dirtySampleMode,
    dirtySampleIdx,
    inlineSampleIdx,
    currentTargetColMetaMap,
    dictLookupMap,
    dsl?.runtimePolicy?.stripNul,
  ]);

  // Stable UID-keyed handlers for memoized virtualized FieldMappingGrid rows
  const handleGridToggleRowSelect = useCallback((uid: string, checked: boolean) => {
    setSelectedFieldUids((prev) =>
      checked ? (prev.includes(uid) ? prev : [...prev, uid]) : prev.filter((x) => x !== uid)
    );
  }, []);

  const handleGridBatchToggleRowSelect = useCallback((uids: string[], checked: boolean) => {
    if (uids.length === 0) return;
    setSelectedFieldUids((prev) => {
      if (checked) {
        const s = new Set(prev);
        uids.forEach((u) => s.add(u));
        return Array.from(s);
      }
      const drop = new Set(uids);
      return prev.filter((u) => !drop.has(u));
    });
  }, []);

  const handleGridToggleAllSelect = useCallback(
    (checked: boolean) => {
      if (checked) {
        setSelectedFieldUids(filteredFieldRows.map((r) => r.uid));
      } else {
        setSelectedFieldUids([]);
      }
    },
    [filteredFieldRows]
  );

  const handleGridChangeMode = useCallback(
    (uid: string, mode: FieldMappingSpec['mode']) => {
      let detached = false;
      const next = updateDsl((d) => {
        const tgt = d.targets?.[activeTargetIdx];
        if (!tgt) return d;
        const fIdx = tgt.fieldMappings.findIndex((f) => getRowUid(f) === uid);
        if (fIdx < 0) return d;
        const res = detachFieldFromRichIntent(d, activeTargetIdx, fIdx, mode);
        detached = res.detachedFromRichIntent;
        return d;
      });
      if (next) {
        // Flush immediately so row validation status updates on the same frame (no 220ms stale error flash)
        setDebouncedDsl(next);
      }
      if (mode !== 'EXPR' || detached) {
        const key = `fm:${activeTargetIdx}:${uid}`;
        setExprValidations((prev) => {
          if (!(key in prev)) return prev;
          const copy = { ...prev };
          delete copy[key];
          return copy;
        });
      }
    },
    [activeTargetIdx, updateDsl]
  );

  const handleGridChangeSourceCol = useCallback(
    (uid: string, val: string | undefined) => {
      const next = updateFieldByUid(activeTargetIdx, uid, (row) => ({ ...row, sourceCol: val }));
      if (next) setDebouncedDsl(next);
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleOpenSmartSourcePicker = useCallback((uid: string) => {
    setOpenStrategyPopover(null);
    setDeleteTargetPopOpen(false);
    setSmartPickerUid(uid);
  }, []);

  const handleEnableParentIdMapping = useCallback(
    async (parentJobId: string, req: EnableIdMappingReq): Promise<IdMapProviderVo | null> => {
      try {
        const updated = await api.enableJobIdMapping(parentJobId, req);
        setIdMapProviders((prev) => {
          const hit = prev.some((p) => p.jobId === updated.jobId);
          return hit ? prev.map((p) => (p.jobId === updated.jobId ? updated : p)) : [...prev, updated];
        });
        if (updated.domain) {
          setProjectIdDomains((prev) =>
            prev.some((d) => d.toLowerCase() === updated.domain!.toLowerCase())
              ? prev
              : [...prev, updated.domain!]
          );
        }
        return updated;
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '开启主表 ID 对照失败');
        return null;
      }
    },
    []
  );

  const handleApplyFieldIntent = useCallback(
    (intent: SourceIntent, opts: ApplyFieldIntentOptions) => {
      if (!smartPickerUid) return;
      const targetUid = smartPickerUid;
      let outcome: ReturnType<typeof applyFieldIntent> = {};
      const next = updateDsl((d) => {
        const tgt = d.targets?.[activeTargetIdx];
        if (!tgt) return d;
        const fIdx = tgt.fieldMappings.findIndex((f) => getRowUid(f) === targetUid);
        if (fIdx < 0) return d;
        outcome = applyFieldIntent(d, activeTargetIdx, fIdx, intent, opts);
        return d;
      });
      if (next) {
        // Flush debouncedDsl immediately so stale FIELD_EXPR_EMPTY / source errors clear on the same frame
        setDebouncedDsl(next);
      }
      const key = `fm:${activeTargetIdx}:${targetUid}`;
      setExprValidations((prev) => {
        if (!(key in prev)) return prev;
        const copy = { ...prev };
        delete copy[key];
        return copy;
      });
      const notes: string[] = [];
      if (outcome.addedDependsOn) {
        const depJob = allJobs.find((j) => j.jobCode.toLowerCase() === outcome.addedDependsOn!.toLowerCase());
        notes.push(`已自动设置先跑「${depJob?.jobName || outcome.addedDependsOn}」再跑当前任务`);
      }
      if (outcome.autoSyncedPkStrategy) {
        notes.push('已自动同步主键策略为公式生成');
      }
      if (outcome.splitFromSharedCtx) {
        notes.push('已单独修改这一列，不影响其他字段');
      }
      if (outcome.sharedFormulaUpdatedAll) {
        notes.push('已同步更新所有共用此公式的拆表字段');
      }
      if (outcome.routeGuarded) {
        notes.push('已按分流条件自动加守卫，未命中分流时不消耗序号');
      }
      if (notes.length > 0) {
        message.success(notes.join('；'));
      }
    },
    [smartPickerUid, activeTargetIdx, updateDsl, allJobs]
  );

  const handleSwitchToDictFromPicker = useCallback(
    (sourceCol?: string) => {
      if (!smartPickerUid) return;
      const uid = smartPickerUid;
      const next = updateDsl((d) => {
        const tgt = d.targets?.[activeTargetIdx];
        if (!tgt) return d;
        const fIdx = tgt.fieldMappings.findIndex((f) => getRowUid(f) === uid);
        if (fIdx < 0) return d;
        detachFieldFromRichIntent(d, activeTargetIdx, fIdx, 'DICT');
        if (sourceCol) {
          tgt.fieldMappings[fIdx].sourceCol = sourceCol;
        }
        return d;
      });
      if (next) {
        setDebouncedDsl(next);
      }
      const key = `fm:${activeTargetIdx}:${uid}`;
      setExprValidations((prev) => {
        if (!(key in prev)) return prev;
        const copy = { ...prev };
        delete copy[key];
        return copy;
      });
      window.setTimeout(() => {
        fieldGridRef.current?.focusCell(uid, 'clean');
      }, 60);
    },
    [smartPickerUid, activeTargetIdx, updateDsl]
  );

  const handleGridChangeExpr = useCallback(
    (uid: string, val: string) => {
      updateFieldByUid(activeTargetIdx, uid, (row) => ({ ...row, expr: val }), {
        groupKey: `fmExpr_${activeTargetIdx}_${uid}`,
      });
      if (!val.trim()) {
        const key = `fm:${activeTargetIdx}:${uid}`;
        setExprValidations((prev) => {
          if (!(key in prev)) return prev;
          const next = { ...prev };
          delete next[key];
          return next;
        });
      }
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleGridChangeConstVal = useCallback(
    (uid: string, val: string) => {
      updateFieldByUid(activeTargetIdx, uid, (row) => ({ ...row, constVal: val }), {
        groupKey: `fmConst_${activeTargetIdx}_${uid}`,
      });
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const currentTargetColMetasRef = useRef<ColumnMeta[]>(currentTargetColMetas);
  currentTargetColMetasRef.current = currentTargetColMetas;

  const handleGridChangeTargetCol = useCallback(
    (uid: string, val: string) => {
      const next = updateFieldByUid(activeTargetIdx, uid, (row) => {
        const trimmedVal = (val || '').trim();
        if (!trimmedVal) {
          const nextRow: FieldMappingSpec = {
            ...row,
            targetCol: '',
            reviewStatus: 'PENDING',
            remarkUpdatedAt: nowReviewTimestamp(),
          };
          if (!(row.remark || '').trim()) {
            nextRow.remark = PENDING_TARGET_COL_DEFAULT_REMARK;
          }
          return nextRow;
        }
        const wasPendingTarget = !(row.targetCol || '').trim();
        const nextRow: FieldMappingSpec = { ...row, targetCol: trimmedVal };
        if (wasPendingTarget && (row.remark || '').trim() === PENDING_TARGET_COL_DEFAULT_REMARK) {
          nextRow.remark = '';
          nextRow.remarkUpdatedAt = undefined;
          nextRow.reviewStatus = 'CONFIRMED';
        }
        const nextMeta = currentTargetColMetasRef.current.find(
          (c) => c.name.toLowerCase() === trimmedVal.toLowerCase()
        );
        if ((!nextRow.transforms || nextRow.transforms.length === 0) && nextRow.mode !== 'CONST' && nextRow.mode !== 'DICT') {
          const defs = defaultTransformsForTargetCol(nextMeta);
          if (defs.length > 0) {
            nextRow.transforms = defs;
          }
        }
        return nextRow;
      });
      if (next) setDebouncedDsl(next);
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleGridChangeTransforms = useCallback(
    (uid: string, val: string[]) => {
      const next = updateFieldByUid(activeTargetIdx, uid, (row) => ({ ...row, transforms: val }));
      if (next) setDebouncedDsl(next);
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleGridChangeDictCode = useCallback(
    (uid: string, val: string | undefined) => {
      const next = updateFieldByUid(activeTargetIdx, uid, (row) => ({ ...row, dictCode: val }));
      if (next) setDebouncedDsl(next);
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleGridChangeDefaultVal = useCallback(
    (uid: string, val: string) => {
      updateFieldByUid(activeTargetIdx, uid, (row) => ({ ...row, defaultVal: val }), {
        groupKey: `fmDefVal_${activeTargetIdx}_${uid}`,
      });
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleGridChangeExceedLen = useCallback(
    (uid: string, val: 'ERROR' | 'TRUNCATE') => {
      const next = updateFieldByUid(activeTargetIdx, uid, (row) => ({ ...row, onExceedLen: val }));
      if (next) setDebouncedDsl(next);
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleChangeFieldReview = useCallback(
    (
      uid: string,
      patch: { reviewStatus?: FieldReviewStatus; remark?: string; remarkUpdatedAt?: string }
    ) => {
      updateFieldByUid(activeTargetIdx, uid, (row) => {
        const nextRow: FieldMappingSpec = { ...row };
        if ('reviewStatus' in patch) {
          nextRow.reviewStatus = patch.reviewStatus;
        }
        if ('remark' in patch) {
          const trimmed = patch.remark?.trim();
          nextRow.remark = trimmed ? trimmed : undefined;
        }
        if ('remarkUpdatedAt' in patch) {
          nextRow.remarkUpdatedAt = patch.remarkUpdatedAt || undefined;
        } else {
          const effectiveStatus = normalizeFieldReviewStatus(nextRow.reviewStatus);
          const hasRem = Boolean((nextRow.remark || '').trim());
          nextRow.remarkUpdatedAt =
            hasRem || effectiveStatus !== 'CONFIRMED' ? nowReviewTimestamp() : undefined;
        }
        return nextRow;
      });
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleGridApplyFlashFill = useCallback(
    (uid: string, patch: Partial<FieldMappingSpec>, summaryLabel: string) => {
      const next = updateFieldByUid(activeTargetIdx, uid, (row) => ({ ...row, ...patch }));
      if (next) setDebouncedDsl(next);
      const key = `fm:${activeTargetIdx}:${uid}`;
      setExprValidations((prev) => {
        if (!(key in prev)) return prev;
        const copy = { ...prev };
        delete copy[key];
        return copy;
      });
      message.success(`魔术填充已应用：${summaryLabel}（可按 Ctrl+Z 撤销）`);
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleGridApplyProfileTransforms = useCallback(
    (uid: string, rules: string[]) => {
      const next = updateFieldByUid(activeTargetIdx, uid, (row) => {
        const cur = Array.isArray(row.transforms) ? [...row.transforms] : [];
        rules.forEach((r) => {
          if (!cur.some((x) => x.toUpperCase() === r.toUpperCase())) {
            cur.push(r);
          }
        });
        return { ...row, transforms: cur };
      });
      if (next) setDebouncedDsl(next);
      message.success(`已追加画像推荐清洗：${rules.join(' + ')}`);
    },
    [activeTargetIdx, updateFieldByUid]
  );

  const handleGridOpenQuickDict = useCallback(
    (uid: string, defaultName: string, defaultRemark: string, seedItems: QuickDictSeedItem[]) => {
      setQuickDictModal({
        open: true,
        rowUid: uid,
        targetIdx: activeTargetIdx,
        defaultName,
        defaultRemark,
        seedItems,
        onCreatedCallback: undefined,
      });
    },
    [activeTargetIdx]
  );

  const handlePickerOpenQuickDict = useCallback(
    (
      defaultName: string,
      defaultRemark: string,
      seedItems: QuickDictSeedItem[],
      onCreated?: (created: DictGroupVo) => void
    ) => {
      setQuickDictModal({
        open: true,
        rowUid: undefined,
        targetIdx: activeTargetIdx,
        defaultName,
        defaultRemark,
        seedItems,
        onCreatedCallback: onCreated,
      });
    },
    [activeTargetIdx]
  );

  const handleGridReportExprValidation = useCallback(
    (uid: string, origIdx: number, targetCol: string | undefined, rep: ExpressionValidationReport | null) => {
      const tName = dslRef.current?.targets[activeTargetIdx]?.table;
      const tScope = tName ? `目标表 ${tName}` : `目标表 #${activeTargetIdx + 1}`;
      handleReportExprValidation(
        `fm:${activeTargetIdx}:${uid}`,
        {
          scopeLabel: `${tScope} · 第 ${origIdx + 1} 行`,
          title: `目标列「${targetCol || origIdx + 1}」公式校验异常`,
          location: {
            area: 'field_mapping',
            targetIdx: activeTargetIdx,
            rowIdx: origIdx,
            colField: 'source',
          },
        },
        rep
      );
    },
    [activeTargetIdx, handleReportExprValidation]
  );

  const handleGridDuplicateRow = useCallback(
    (uid: string) => {
      let clonedUid: string | null = null;
      let clonedPos = -1;
      updateDsl((d) => {
        const list = d.targets[activeTargetIdx]?.fieldMappings;
        if (!list) return d;
        const idx = list.findIndex((fm) => getRowUid(fm) === uid);
        if (idx < 0) return d;
        const copied: FieldMappingSpec = JSON.parse(JSON.stringify(list[idx]));
        copied.targetCol = '';
        delete copied.reviewStatus;
        delete copied.remark;
        delete copied.remarkUpdatedAt;
        clonedUid = getRowUid(copied);
        clonedPos = idx + 1;
        list.splice(clonedPos, 0, copied);
        return d;
      });
      if (clonedUid) {
        const focusUid = clonedUid;
        message.success(`已克隆第 ${clonedPos} 行映射规则，请选择新目标列（可按 Ctrl+Z 撤销）`);
        window.setTimeout(() => {
          fieldGridRef.current?.focusCell(focusUid, 'target');
        }, 60);
      }
    },
    [activeTargetIdx, updateDsl]
  );

  const handleGridDeleteRow = useCallback(
    (uid: string) => {
      const next = updateDsl((d) => {
        const list = d.targets[activeTargetIdx]?.fieldMappings;
        if (!list) return d;
        const idx = list.findIndex((fm) => getRowUid(fm) === uid);
        if (idx < 0) return d;
        list.splice(idx, 1);
        cleanupManagedContextVarsAfterTargetRemoval(d);
        return d;
      });
      if (next) {
        setDebouncedDsl(next);
      }
      const key = `fm:${activeTargetIdx}:${uid}`;
      setExprValidations((prev) => {
        if (!(key in prev)) return prev;
        const copy = { ...prev };
        delete copy[key];
        return copy;
      });
      setSelectedFieldUids((prev) => (prev.includes(uid) ? prev.filter((x) => x !== uid) : prev));
    },
    [activeTargetIdx, updateDsl]
  );

  const routeCondDirtyRef = useRef(false);
  const classifiedContextVars = useMemo(() => classifyContextVars(dsl), [dsl]);

  const handleAutoMatchRef = useRef(handleAutoMatch);
  handleAutoMatchRef.current = handleAutoMatch;
  const handleGridAutoMatch = useCallback(() => {
    void handleAutoMatchRef.current();
  }, []);
  const handleGridClearFilter = useCallback(() => {
    setFieldSearch('');
    setFieldFilterStatus('all');
    setFieldSortMode('default');
  }, []);

  // All source columns consumed across EVERY target (debounced to avoid full-DSL regex scan on every keystroke)
  const allTargetsUsedSourceColsLower = useMemo(() => {
    const used = new Set<string>();
    if (!debouncedDsl) return used;
    const addName = (raw?: string) => {
      if (!raw?.trim()) return;
      const low = raw.trim().toLowerCase();
      used.add(low);
      const dot = low.indexOf('.');
      if (dot >= 0) used.add(low.slice(dot + 1));
    };
    const scanExprText = (expr?: string) => {
      if (!expr?.trim()) return;
      const stripped = expr.replace(/'([^'\\]|\\.|'')*'|"([^"\\]|\\.|"")*"/g, ' ');
      const qualRe = /([A-Za-z_][A-Za-z0-9_]*\.[A-Za-z_][A-Za-z0-9_]*)/g;
      let m: RegExpExecArray | null;
      while ((m = qualRe.exec(stripped)) !== null) addName(m[1]);
      const bareRe = /(?<![.$A-Za-z0-9_])([A-Za-z_][A-Za-z0-9_]*)(?!\s*\()/g;
      while ((m = bareRe.exec(stripped)) !== null) used.add(m[1].toLowerCase());
    };
    (debouncedDsl.contextVars || []).forEach((cv) => scanExprText(cv.expr));
    if (debouncedDsl.idMappingOutput?.enabled) {
      scanExprText(debouncedDsl.idMappingOutput.oldKeyExpr);
      scanExprText(debouncedDsl.idMappingOutput.newKeyExpr);
    }
    (debouncedDsl.targets || []).forEach((t) => {
      scanExprText(t.routeCondition);
      (t.rowExplode?.sourceCols || []).forEach(addName);
      (t.fieldMappings || []).forEach((fm) => {
        const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT').toUpperCase();
        if (mode === 'DIRECT' || mode === 'DICT') addName(fm.sourceCol);
        else if (mode === 'EXPR') scanExprText(fm.expr);
      });
    });
    return used;
  }, [debouncedDsl]);

  const unmappedSourceCount = useMemo(() => {
    const isSingle = dsl?.source.mode === 'SINGLE';
    let cnt = 0;
    srcColumns.forEach((c) => {
      const fullLower = c.name.toLowerCase();
      const bareLower = (c.name.includes('.') ? c.name.slice(c.name.indexOf('.') + 1) : c.name).toLowerCase();
      if (allTargetsUsedSourceColsLower.has(fullLower)) return;
      if (isSingle && allTargetsUsedSourceColsLower.has(bareLower)) return;
      cnt += 1;
    });
    return cnt;
  }, [srcColumns, allTargetsUsedSourceColsLower, dsl?.source.mode]);

  const handleMapUnmappedSourceCol = useCallback(
    (sourceColName: string) => {
      const isSingle = dslRef.current?.source.mode === 'SINGLE';
      const baseAlias = (dslRef.current?.source.baseTable?.alias || 't0').trim() || 't0';
      const bare = sourceColName.includes('.') ? sourceColName.slice(sourceColName.indexOf('.') + 1) : sourceColName;
      const effectiveSource = isSingle ? `${baseAlias}.${bare}` : sourceColName;
      const curTargets = dslRef.current?.targets || [];
      const curTgt = curTargets[activeTargetIdx];
      const existingTargetsLower = new Set(
        (curTgt?.fieldMappings || []).map((fm) => (fm.targetCol || '').trim().toLowerCase())
      );
      const matchedTgt = currentTargetColMetasRef.current.find(
        (c) => c.name.toLowerCase() === bare.toLowerCase() && !existingTargetsLower.has(c.name.toLowerCase())
      );
      const newRow: FieldMappingSpec = {
        mode: 'DIRECT',
        sourceCol: effectiveSource,
        targetCol: matchedTgt?.name || '',
        transforms: defaultTransformsForTargetCol(matchedTgt),
        onExceedLen: 'ERROR',
        ...(!matchedTgt
          ? {
              reviewStatus: 'PENDING' as FieldReviewStatus,
              remark: PENDING_TARGET_COL_DEFAULT_REMARK,
              remarkUpdatedAt: nowReviewTimestamp(),
            }
          : {}),
      };
      const newUid = getRowUid(newRow);
      updateDsl((d) => {
        d.targets[activeTargetIdx]?.fieldMappings.push(newRow);
        return d;
      });
      message.success(
        matchedTgt
          ? `已自动映射 ${effectiveSource} → ${matchedTgt.name}`
          : `已添加源列 ${effectiveSource}（暂缺目标列，已标记待评估）`
      );
      window.setTimeout(() => {
        fieldGridRef.current?.focusCell(newUid, matchedTgt ? 'clean' : 'target');
      }, 60);
    },
    [activeTargetIdx, updateDsl]
  );

  const handleMapAllUnmappedSourceCols = useCallback(
    (sourceColNames: string[]) => {
      if (sourceColNames.length === 0) return;
      const isSingle = dslRef.current?.source.mode === 'SINGLE';
      const baseAlias = (dslRef.current?.source.baseTable?.alias || 't0').trim() || 't0';
      const curTgt = dslRef.current?.targets[activeTargetIdx];
      const existingTargetsLower = new Set(
        (curTgt?.fieldMappings || []).map((fm) => (fm.targetCol || '').trim().toLowerCase())
      );
      let autoMatched = 0;
      const pendingTs = nowReviewTimestamp();
      updateDsl((d) => {
        const list = d.targets[activeTargetIdx]?.fieldMappings;
        if (!list) return d;
        sourceColNames.forEach((sc) => {
          const bare = sc.includes('.') ? sc.slice(sc.indexOf('.') + 1) : sc;
          const effectiveSource = isSingle ? `${baseAlias}.${bare}` : sc;
          const matchedTgt = currentTargetColMetasRef.current.find(
            (c) => c.name.toLowerCase() === bare.toLowerCase() && !existingTargetsLower.has(c.name.toLowerCase())
          );
          if (matchedTgt) {
            existingTargetsLower.add(matchedTgt.name.toLowerCase());
            autoMatched += 1;
          }
          list.push({
            mode: 'DIRECT',
            sourceCol: effectiveSource,
            targetCol: matchedTgt?.name || '',
            transforms: defaultTransformsForTargetCol(matchedTgt),
            onExceedLen: 'ERROR',
            ...(!matchedTgt
              ? {
                  reviewStatus: 'PENDING' as FieldReviewStatus,
                  remark: PENDING_TARGET_COL_DEFAULT_REMARK,
                  remarkUpdatedAt: pendingTs,
                }
              : {}),
          });
        });
        return d;
      });
      const pendingCount = sourceColNames.length - autoMatched;
      message.success(
        pendingCount > 0
          ? `已追加 ${sourceColNames.length} 个未用源列（${autoMatched} 列自动匹配，${pendingCount} 列已标记待评估）`
          : `已追加 ${sourceColNames.length} 个未用源列（全部自动匹配同名目标列）`
      );
    },
    [activeTargetIdx, updateDsl]
  );

  const handleRunServerLint = useCallback(async () => {
    if (!project || !dslRef.current) return;
    setServerLintLoading(true);
    try {
      const res = await api.lintJobDsl(project.id, JSON.stringify(dslRef.current));
      setServerLintResult(res);
      if (res.passed) {
        message.success('服务端深度语义联检全部通过（字典/ID域/前置依赖/实时表结构均合规）');
      } else {
        message.warning(`服务端深度联检发现 ${res.errorCount} 项错误、${res.warnCount} 项提醒`);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '服务端深度联检失败');
    } finally {
      setServerLintLoading(false);
    }
  }, [project]);

  const handleRenameJobInline = useCallback(
    (nextName: string) => {
      const trimmed = nextName.trim();
      if (!trimmed) {
        message.warning('映射任务名称不能为空');
        return;
      }
      const dup = allJobs.some(
        (j) => j.id !== jobRef.current?.id && (j.jobName || '').trim().toLowerCase() === trimmed.toLowerCase()
      );
      if (dup) {
        message.warning('当前批次下已存在同名映射任务，请更换其他名称');
        return;
      }
      updateDsl((d) => {
        d.jobName = trimmed;
        return d;
      });
      setJob((prev) => (prev ? { ...prev, jobName: trimmed } : prev));
      setAllJobs((prev) => prev.map((j) => (j.id === jobRef.current?.id ? { ...j, jobName: trimmed } : j)));
      message.success(
        autoSaveEnabledRef.current
          ? `任务名称已修改为「${trimmed}」（3 秒后自动保存，也可按 Ctrl+S 立即保存）`
          : `任务名称已修改为「${trimmed}」（请点击保存版本或按 Ctrl+S 入库）`
      );
    },
    [allJobs, updateDsl]
  );

  const handleToggleJobEnabled = useCallback(async () => {
    const curJob = jobRef.current;
    if (!curJob || !project) return;
    const nextEnabled = curJob.enabled === 1 ? 0 : 1;
    setTogglingJobEnabled(true);
    try {
      await api.batchSetJobsEnabled(project.id, [curJob.id], nextEnabled);
      setJob((prev) => (prev ? { ...prev, enabled: nextEnabled } : prev));
      setAllJobs((prev) => prev.map((j) => (j.id === curJob.id ? { ...j, enabled: nextEnabled } : j)));
      message.success(nextEnabled === 1 ? '已启用当前映射任务' : '已停用当前映射任务');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '切换启用状态失败');
    } finally {
      setTogglingJobEnabled(false);
    }
  }, [project]);

  const handleCloneCurrentTarget = useCallback(() => {
    if (!dslRef.current || !project) return;
    const srcTarget = dslRef.current.targets[activeTargetIdx];
    if (!srcTarget) return;
    const next = updateDsl((d) => {
      const cloned: TargetTableSpec = JSON.parse(JSON.stringify(srcTarget));
      cloned.targetId = `t_${d.targets.length + 1}_${Date.now().toString(36).slice(-3)}`;
      (cloned.fieldMappings || []).forEach((fm) => {
        delete fm.reviewStatus;
        delete fm.remark;
        delete fm.remarkUpdatedAt;
      });
      d.targets.push(cloned);
      return d;
    });
    if (next) {
      setActiveTargetIdx(next.targets.length - 1);
      message.success(`已克隆目标表配置（共 ${srcTarget.fieldMappings.length} 条字段规则），请按需调整目标表名或路由条件`);
    }
  }, [activeTargetIdx, project, updateDsl]);

  const handleBatchWrapExpr = useCallback(() => {
    const tpl = batchWrapExprTemplate.trim();
    const sel = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (!tpl || sel.size === 0) return;
    let affected = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!sel.has(getRowUid(row))) return;
        let srcExpr = '';
        if (row.mode === 'EXPR') {
          srcExpr = (row.expr || '').trim();
        } else if (row.mode === 'CONST') {
          srcExpr = `'${(row.constVal || '').replace(/'/g, "\\'")}'`;
        } else if (row.mode === 'DICT') {
          const srcCol = (row.sourceCol || '').trim();
          const code = (row.dictCode || '').trim();
          if (srcCol && code) {
            const escCode = code.replace(/'/g, "\\'");
            srcExpr =
              row.defaultVal !== undefined && row.defaultVal !== ''
                ? `dict('${escCode}', ${srcCol}, '${row.defaultVal.replace(/'/g, "\\'")}')`
                : `dict('${escCode}', ${srcCol})`;
          } else {
            srcExpr = srcCol;
          }
        } else {
          srcExpr = (row.sourceCol || '').trim();
        }
        if (!srcExpr) return;
        row.mode = 'EXPR';
        row.expr = tpl.replace(/\{\{\s*src\s*\}\}/gi, srcExpr);
        affected += 1;
      });
      return d;
    });
    setBatchWrapExprOpen(false);
    message.success(`已将 ${affected} 行批量包装为 Aviator 公式（可 Ctrl+Z 撤销）`);
  }, [activeTargetIdx, batchWrapExprTemplate, selectedFieldUids, updateDsl]);

  const handleBatchFindReplace = useCallback(() => {
    const sel = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (!batchFindText || sel.size === 0) return;
    let affected = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!sel.has(getRowUid(row))) return;
        let touched = false;
        if (row.sourceCol && row.sourceCol.includes(batchFindText)) {
          row.sourceCol = row.sourceCol.split(batchFindText).join(batchReplaceText);
          touched = true;
        }
        if (row.expr && row.expr.includes(batchFindText)) {
          row.expr = row.expr.split(batchFindText).join(batchReplaceText);
          touched = true;
        }
        if (touched) affected += 1;
      });
      return d;
    });
    setBatchReplaceOpen(false);
    message.success(`已在所选行中替换 ${affected} 处匹配（可 Ctrl+Z 撤销）`);
  }, [activeTargetIdx, batchFindText, batchReplaceText, selectedFieldUids, updateDsl]);

  const handleBatchBindDict = useCallback(() => {
    const sel = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (!batchDictCodeDraft || sel.size === 0) return;
    let affected = 0;
    let skippedNoSrc = 0;
    updateDsl((d) => {
      const list = d.targets[activeTargetIdx]?.fieldMappings || [];
      list.forEach((row) => {
        if (!sel.has(getRowUid(row))) return;
        if (!row.sourceCol || !row.sourceCol.trim()) {
          skippedNoSrc += 1;
          return;
        }
        row.mode = 'DICT';
        row.dictCode = batchDictCodeDraft;
        affected += 1;
      });
      return d;
    });
    setBatchDictOpen(false);
    if (affected === 0) {
      message.warning('所选行均未配置老表源列（如常量/公式/空白行），请先选择源列后再绑定字典');
    } else if (skippedNoSrc > 0) {
      message.warning(
        `已为 ${affected} 行批量绑定字典「${batchDictCodeDraft}」，已跳过 ${skippedNoSrc} 行未配置源列的记录`
      );
    } else {
      message.success(`已为 ${affected} 行批量绑定字典「${batchDictCodeDraft}」`);
    }
  }, [activeTargetIdx, batchDictCodeDraft, selectedFieldUids, updateDsl]);

  const handleBatchTransferToTarget = useCallback(() => {
    const sel = new Set(selectedFieldUids.filter((u) => visibleRowUidSetRef.current.has(u)));
    if (sel.size === 0 || !dslRef.current) return;
    if (batchMoveTargetIdx === activeTargetIdx || !dslRef.current.targets[batchMoveTargetIdx]) {
      message.warning('请选择其他目标表');
      return;
    }
    let moved = 0;
    let skippedDup = 0;
    const transferredUids = new Set<string>();
    updateDsl((d) => {
      const srcList = d.targets[activeTargetIdx]?.fieldMappings || [];
      const destList = d.targets[batchMoveTargetIdx]?.fieldMappings;
      if (!destList) return d;
      const destExistingTargets = new Set(
        destList.map((r) => (r.targetCol || '').trim().toLowerCase()).filter(Boolean)
      );
      const toCopy = srcList.filter((r) => sel.has(getRowUid(r)));
      toCopy.forEach((r) => {
        const tKey = (r.targetCol || '').trim().toLowerCase();
        if (tKey && destExistingTargets.has(tKey)) {
          skippedDup += 1;
          return;
        }
        if (tKey) destExistingTargets.add(tKey);
        const copiedRow: FieldMappingSpec = JSON.parse(JSON.stringify(r));
        if (batchMoveCopyOnly) {
          delete copiedRow.reviewStatus;
          delete copiedRow.remark;
          delete copiedRow.remarkUpdatedAt;
        }
        destList.push(copiedRow);
        transferredUids.add(getRowUid(r));
        moved += 1;
      });
      if (!batchMoveCopyOnly && transferredUids.size > 0) {
        d.targets[activeTargetIdx].fieldMappings = srcList.filter(
          (r) => !transferredUids.has(getRowUid(r))
        );
      }
      return d;
    });
    if (!batchMoveCopyOnly && transferredUids.size > 0) {
      setSelectedFieldUids((prev) => prev.filter((u) => !transferredUids.has(u)));
    }
    setBatchMoveTargetOpen(false);
    const destName = dslRef.current.targets[batchMoveTargetIdx]?.table || `目标表 #${batchMoveTargetIdx + 1}`;
    if (moved === 0 && skippedDup > 0) {
      message.warning(`所选 ${skippedDup} 行的目标列在「${destName}」中均已存在，已自动去重跳过`);
    } else if (skippedDup > 0) {
      message.success(
        `已${batchMoveCopyOnly ? '复制' : '移动'} ${moved} 行到「${destName}」（自动跳过 ${skippedDup} 行同名目标列，可 Ctrl+Z 撤销）`
      );
    } else {
      message.success(`已${batchMoveCopyOnly ? '复制' : '移动'} ${moved} 行到「${destName}」（可 Ctrl+Z 撤销）`);
    }
  }, [activeTargetIdx, batchMoveCopyOnly, batchMoveTargetIdx, selectedFieldUids, updateDsl]);

  // Black-Tech 3: Suggest dialect-accurate target column widen ALTER DDL (single col or batch over-capacity)
  const currentTargetTableName = currentTarget?.table;
  const currentTargetSchemaName = currentTarget?.schema;
  const handleSuggestWidenDdl = useCallback(
    async (targetCol: string, measuredLen: number, currentCap: number) => {
      if (!project || !currentTargetTableName) return;
      setWidenDdlModal({ open: true, loading: true, result: null });
      try {
        const res = await api.suggestWidenDdl(project.id, [
          {
            targetTable: currentTargetTableName,
            targetSchema: currentTargetSchemaName || project.targetSchema,
            targetCol,
            measuredLen,
            currentCap,
          },
        ]);
        setWidenDdlModal({ open: true, loading: false, result: res });
      } catch (e: unknown) {
        setWidenDdlModal({ open: false, loading: false, result: null });
        message.error(e instanceof Error ? e.message : '生成扩容 DDL 失败');
      }
    },
    [project, currentTargetTableName, currentTargetSchemaName]
  );

  // Target & Source Schema Drift + Profiler Over-Capacity summary across ALL targets (zero extra DB calls)
  const targetSchemaDriftInfo = useMemo(() => {
    const droppedTargetCols: string[] = [];
    const droppedOtherTargetCols: string[] = [];
    const droppedSourceCols: string[] = [];
    const overCapItems: Array<{ targetCol: string; measuredLen: number; currentCap: number }> = [];
    const seenOver = new Set<string>();
    const seenSrcDrop = new Set<string>();
    const allTargets = dsl?.targets || [];
    const hasSrcMeta = srcColumns.length > 0;
    const isSingleSrc = dsl?.source?.mode === 'SINGLE';

    allTargets.forEach((tgt, tIdx) => {
      const isActive = tIdx === activeTargetIdx;
      const tCols = tgt.table ? targetColsMap[tgt.table] || [] : [];
      const tMetaMap =
        isActive && currentTargetColMetaMap.size > 0
          ? currentTargetColMetaMap
          : new Map(tCols.map((c) => [c.name.toLowerCase(), c]));
      const hasTgtMeta = tCols.length > 0;

      (tgt.fieldMappings || []).forEach((fm) => {
        const tCol = (fm.targetCol || '').trim();
        const mode = fm.mode === 'TRANSFORM' ? 'DIRECT' : (fm.mode || 'DIRECT').toUpperCase();

        // Check dropped source column when source metadata is loaded
        if (hasSrcMeta && (mode === 'DIRECT' || mode === 'DICT') && fm.sourceCol?.trim()) {
          const sRaw = fm.sourceCol.trim();
          const sLow = sRaw.toLowerCase();
          const bareLow = sLow.includes('.') ? sLow.slice(sLow.indexOf('.') + 1) : sLow;
          const foundSrc = srcColMetaMap.has(sLow) || (isSingleSrc && srcColMetaMap.has(bareLow));
          if (!foundSrc && !seenSrcDrop.has(sLow)) {
            seenSrcDrop.add(sLow);
            droppedSourceCols.push(sRaw);
          }
        }

        if (!tCol || !hasTgtMeta) return;
        const tMeta = tMetaMap.get(tCol.toLowerCase());
        if (!tMeta) {
          if (isActive) {
            if (!droppedTargetCols.includes(tCol)) droppedTargetCols.push(tCol);
          } else {
            const label = `${tgt.table || `目标表#${tIdx + 1}`}.${tCol}`;
            if (!droppedOtherTargetCols.includes(label)) droppedOtherTargetCols.push(label);
          }
          return;
        }
        if (isActive && fm.sourceCol && sourceProfile) {
          const sLow = fm.sourceCol.toLowerCase();
          const bareLow = sLow.includes('.') ? sLow.slice(sLow.indexOf('.') + 1) : sLow;
          const prof = sourceProfileByCol.get(sLow) || sourceProfileByCol.get(bareLow);
          if (
            prof &&
            tMeta.length &&
            tMeta.length > 0 &&
            (tMeta.canonicalType === 'STRING' || /CHAR|VARCHAR/i.test(tMeta.nativeType || '')) &&
            !/CLOB|TEXT/i.test(tMeta.nativeType || '')
          ) {
            const measured = tMeta.charUsed === 'B' ? prof.maxUtf8Bytes : prof.maxCharLen;
            if (measured > tMeta.length && !seenOver.has(tCol.toLowerCase())) {
              seenOver.add(tCol.toLowerCase());
              overCapItems.push({ targetCol: tCol, measuredLen: measured, currentCap: tMeta.length });
            }
          }
        }
      });
    });

    return { droppedTargetCols, droppedOtherTargetCols, droppedSourceCols, overCapItems };
  }, [
    dsl?.targets,
    dsl?.source?.mode,
    activeTargetIdx,
    targetColsMap,
    currentTargetColMetaMap,
    srcColumns.length,
    srcColMetaMap,
    sourceProfile,
    sourceProfileByCol,
  ]);

  const handleBatchSuggestWidenDdl = useCallback(async () => {
    if (!project || !currentTargetTableName || targetSchemaDriftInfo.overCapItems.length === 0) return;
    setWidenDdlModal({ open: true, loading: true, result: null });
    try {
      const res = await api.suggestWidenDdl(
        project.id,
        targetSchemaDriftInfo.overCapItems.map((it) => ({
          targetTable: currentTargetTableName,
          targetSchema: currentTargetSchemaName || project.targetSchema,
          targetCol: it.targetCol,
          measuredLen: it.measuredLen,
          currentCap: it.currentCap,
        }))
      );
      setWidenDdlModal({ open: true, loading: false, result: res });
    } catch (e: unknown) {
      setWidenDdlModal({ open: false, loading: false, result: null });
      message.error(e instanceof Error ? e.message : '批量生成扩容 DDL 失败');
    }
  }, [project, currentTargetTableName, currentTargetSchemaName, targetSchemaDriftInfo.overCapItems]);

  // Field mapping lookup by targetId / tableName for DryRunDrawer
  const fieldMappingsByTarget = useMemo(() => {
    const out: Record<string, Array<{ targetCol: string; sourceCol?: string; mode?: string }>> = {};
    (dsl?.targets || []).forEach((t) => {
      const items = (t.fieldMappings || []).map((fm) => ({
        targetCol: fm.targetCol,
        sourceCol: fm.sourceCol,
        mode: fm.mode,
      }));
      if (t.targetId) out[t.targetId] = items;
      if (t.table) out[t.table] = items;
    });
    return out;
  }, [dsl?.targets]);

  // Safe table switch flow (baseTable or currentTarget) with optional clear + auto-match
  const executeTableSwitch = useCallback(
    async (kind: 'source_base' | 'target', nextTable: string, clearAndAutoMatch: boolean) => {
      const curProj = projectRef.current;
      if (!curProj) return;
      setTableSwitchBusy(true);
      let syncedJobName: string | null = null;
      try {
        const next = updateDsl((d) => {
          if (kind === 'source_base') {
            if (!d.source.baseTable) {
              d.source.baseTable = {
                alias: d.source.mode === 'JOIN' ? 't0' : 's',
                schema: curProj.sourceSchema,
                table: nextTable,
              };
            } else {
              d.source.baseTable.table = nextTable;
            }
            if (clearAndAutoMatch) {
              d.targets.forEach((t) => {
                t.fieldMappings = [];
              });
            }
          } else {
            if (d.targets[activeTargetIdx]) {
              d.targets[activeTargetIdx].table = nextTable;
              if (clearAndAutoMatch) {
                d.targets[activeTargetIdx].fieldMappings = [];
              }
            }
            const curName = (d.jobName || jobRef.current?.jobName || '').trim();
            const needTargetSuffixRe = /（待选目标表）(?:\s*\(\d+\))?$/;
            if (nextTable && needTargetSuffixRe.test(curName)) {
              const srcPart = curName.replace(needTargetSuffixRe, '').trim();
              if (srcPart) {
                const baseCandidate = `${srcPart} → ${nextTable}`;
                const dup = allJobs.some(
                  (j) =>
                    j.id !== jobRef.current?.id &&
                    (j.jobName || '').trim().toLowerCase() === baseCandidate.toLowerCase()
                );
                syncedJobName =
                  dup && jobRef.current?.jobCode
                    ? `${baseCandidate} (${jobRef.current.jobCode})`
                    : baseCandidate;
                d.jobName = syncedJobName;
              }
            }
          }
          return d;
        });
        setTableSwitchConfirm(null);
        if (syncedJobName) {
          const finalSynced = syncedJobName;
          const curId = jobRef.current?.id;
          setJob((prev) => (prev ? { ...prev, jobName: finalSynced } : prev));
          if (jobRef.current) {
            jobRef.current = { ...jobRef.current, jobName: finalSynced };
          }
          if (curId) {
            setAllJobs((prev) => prev.map((j) => (j.id === curId ? { ...j, jobName: finalSynced } : j)));
          }
          message.success(`已选定目标表「${nextTable}」，任务名已同步为「${finalSynced}」`);
        }
        if (next) {
          if (clearAndAutoMatch) {
            pendingAutoMatchAfterSwitchRef.current = true;
          }
          if (kind === 'source_base') {
            const err = await refreshSourceColumnsRef.current(curProj, next);
            if (err) {
              pendingAutoMatchAfterSwitchRef.current = false;
            }
          } else {
            const err = await refreshTargetColumnsRef.current(curProj, next.targets);
            if (err || (targetColsMapRef.current[nextTable]?.length || 0) === 0) {
              pendingAutoMatchAfterSwitchRef.current = false;
            }
          }
        }
      } finally {
        setTableSwitchBusy(false);
      }
    },
    [activeTargetIdx, allJobs, updateDsl]
  );

  // Trigger auto-match after table switch metadata has finished loading into React state
  useEffect(() => {
    if (!pendingAutoMatchAfterSwitchRef.current) return;
    if (srcColumns.length === 0 || currentTargetColMetas.length === 0) return;
    pendingAutoMatchAfterSwitchRef.current = false;
    void handleAutoMatchRef.current();
  }, [srcColumns, currentTargetColMetas]);

  const requestTableSwitch = useCallback(
    (kind: 'source_base' | 'target', nextTable: string) => {
      const curDsl = dslRef.current;
      if (!curDsl || !nextTable) return;
      const prevTable =
        kind === 'source_base'
          ? curDsl.source.baseTable?.table || ''
          : curDsl.targets[activeTargetIdx]?.table || '';
      if (nextTable === prevTable) return;
      const mappingCount =
        kind === 'source_base'
          ? curDsl.targets.reduce((acc, t) => acc + (t.fieldMappings?.length || 0), 0)
          : curDsl.targets[activeTargetIdx]?.fieldMappings?.length || 0;
      if (prevTable && mappingCount > 0) {
        setTableSwitchConfirm({ kind, nextTable, prevTable, mappingCount });
        return;
      }
      const autoMatchForFreshSkeleton = kind === 'target' && !prevTable && mappingCount === 0;
      void executeTableSwitch(kind, nextTable, autoMatchForFreshSkeleton);
    },
    [activeTargetIdx, executeTableSwitch]
  );

  // Stable callbacks for EditorTopBar (prevents React.memo invalidation on every render)
  const topBarRef = useRef({
    handleBackToWorkspace,
    handleNavigateModule,
    handleSwitchJob,
    handleRefreshMetadata,
    handleLocateIssue,
    handleFillMissingNotNull,
    openSnapshots,
    handleExportCurrentJob,
    handleDryRun,
    handleToggleAutoSave,
    handleSave,
    handleRunCurrentJob,
    handleToggleJobEnabled,
    handleRunServerLint,
    handleJumpToDryRunColumn,
    scrollAndFlashFieldRow,
    handleViewModeChange,
    allJobs,
  });
  topBarRef.current = {
    handleBackToWorkspace,
    handleNavigateModule,
    handleSwitchJob,
    handleRefreshMetadata,
    handleLocateIssue,
    handleFillMissingNotNull,
    openSnapshots,
    handleExportCurrentJob,
    handleDryRun,
    handleToggleAutoSave,
    handleSave,
    handleRunCurrentJob,
    handleToggleJobEnabled,
    handleRunServerLint,
    handleJumpToDryRunColumn,
    scrollAndFlashFieldRow,
    handleViewModeChange,
    allJobs,
  };

  const handleTopBarBack = useCallback(() => {
    void topBarRef.current.handleBackToWorkspace();
  }, []);
  const handleTopBarNavigateModule = useCallback((moduleId: string) => {
    void topBarRef.current.handleNavigateModule(moduleId);
  }, []);
  const handleTopBarSwitchJob = useCallback((tid: string) => {
    void topBarRef.current.handleSwitchJob(tid);
  }, []);
  const handleTopBarToggleSourcePanel = useCallback(() => {
    setSourcePanelCollapsed((v) => {
      const next = !v;
      try {
        window.localStorage.setItem(SOURCE_PANEL_COLLAPSED_KEY, String(next));
      } catch {
        // ignore storage errors
      }
      return next;
    });
  }, []);
  const handleTopBarRefreshMetadata = useCallback(() => {
    void topBarRef.current.handleRefreshMetadata();
  }, []);
  const handleTopBarLocateIssue = useCallback((issue: MappingValidationIssue) => {
    topBarRef.current.handleLocateIssue(issue);
  }, []);
  const handleTopBarFillMissingNotNull = useCallback((tIdx: number) => {
    topBarRef.current.handleFillMissingNotNull(tIdx);
  }, []);
  const handleTopBarOpenSnapshots = useCallback(() => {
    topBarRef.current.openSnapshots();
  }, []);
  const handleTopBarExportCurrentJob = useCallback(() => {
    void topBarRef.current.handleExportCurrentJob();
  }, []);
  const handleTopBarTriggerImportFile = useCallback(() => {
    editorImportInputRef.current?.click();
  }, []);
  const handleTopBarDryRun = useCallback((overrideSize?: number) => {
    void topBarRef.current.handleDryRun(undefined, overrideSize);
  }, []);
  const handleTopBarToggleAutoSave = useCallback((checked: boolean) => {
    topBarRef.current.handleToggleAutoSave(checked);
  }, []);
  const handleTopBarSave = useCallback((note?: string) => {
    topBarRef.current.handleSave(note);
  }, []);
  const handleTopBarRunCurrentJob = useCallback(() => {
    void topBarRef.current.handleRunCurrentJob();
  }, []);
  const handleTopBarToggleJobEnabled = useCallback(() => {
    void topBarRef.current.handleToggleJobEnabled();
  }, []);
  const handleTopBarRunServerLint = useCallback(() => {
    void topBarRef.current.handleRunServerLint();
  }, []);
  const handleTopBarJumpToTargetCol = useCallback((targetTable?: string, targetCol?: string) => {
    topBarRef.current.handleJumpToDryRunColumn(targetTable || '', targetCol || '');
  }, []);
  const handleTopBarLocatePendingField = useCallback((targetIdx: number, rowIdx: number) => {
    if (viewModeRef.current !== 'table') {
      topBarRef.current.handleViewModeChange('table');
    }
    topBarRef.current.scrollAndFlashFieldRow(targetIdx, rowIdx);
  }, []);
  const handleTopBarAddDependsOn = useCallback(
    (jobCodeOrId: string) => {
      const trimmed = (jobCodeOrId || '').trim();
      if (!trimmed) return;
      const matched = topBarRef.current.allJobs.find(
        (j) => j.id === trimmed || j.jobCode === trimmed || j.jobCode.toLowerCase() === trimmed.toLowerCase()
      );
      const depCode = matched?.jobCode || trimmed;
      let added = false;
      updateDsl((d) => {
        const cur = Array.isArray(d.dependsOn) ? [...d.dependsOn] : [];
        if (!cur.some((x) => x.toLowerCase() === depCode.toLowerCase())) {
          cur.push(depCode);
          d.dependsOn = cur;
          added = true;
        }
        return d;
      });
      if (added) {
        message.success(`已自动添加前置依赖任务「${matched?.jobName || depCode}」（可按 Ctrl+Z 撤销）`);
      } else {
        message.info(`前置依赖「${matched?.jobName || depCode}」已在依赖列表中`);
      }
    },
    [updateDsl]
  );

  const handlePinCurrentSample = useCallback(() => {
    if (!activeSampleSourceRow) return;
    const entries = Object.entries(activeSampleSourceRow)
      .filter(([, v]) => v !== null && v !== undefined && String(v).trim() !== '')
      .slice(0, 2)
      .map(([k, v]) => `${k.includes('.') ? k.slice(k.indexOf('.') + 1) : k}=${String(v).slice(0, 12)}`);
    const label = `${dirtySampleMode ? '脏样' : sampleSniperWhere ? '狙击' : '样本'} · ${entries.join(', ') || '空行'}`;
    setPinnedSampleRows((prev) => {
      if (prev.length >= 6) {
        message.info('最多固定 6 条边界样本，请先移除旧样本');
        return prev;
      }
      return [...prev, { id: `pin_${Date.now()}`, label, row: activeSampleSourceRow }];
    });
    message.success('已固定当前样本行（可在狙击镜浮层随时回放对比）');
  }, [activeSampleSourceRow, dirtySampleMode, sampleSniperWhere]);

  const handleReplayPinnedRow = useCallback(
    async (pinned: { id: string; label: string; row: Record<string, unknown> }) => {
      if (!job?.id || !dslRef.current) return;
      setDirtySampleMode(false);
      setInlineSampleLoading(true);
      try {
        const res = await api.dryRunJob(job.id, JSON.stringify(dslRef.current), 1, false, {
          customSourceRows: [pinned.row],
        });
        setInlineSampleResult(res);
        setInlineSampleIdx(0);
        setSampleControlOpen(false);
        message.success(`已切换回放固定样本：${pinned.label}`);
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '回放固定样本失败');
      } finally {
        setInlineSampleLoading(false);
      }
    },
    [job?.id]
  );

  const resolveGridQuickFixMeta = useCallback(
    (issue: MappingValidationIssue) => {
      if (!dslRef.current) return null;
      const fix = getQuickFixForIssue(issue, dslRef.current, targetColsMap);
      return fix ? { label: fix.label, description: fix.description } : null;
    },
    [targetColsMap]
  );

  // =========================================================================
  // Real-time Collaboration: Presence, Soft Lock (Option 1 Readonly Watch),
  // Takeover Handshake, Peer Focus Dots & Semantic Conflict Merge
  // =========================================================================
  const activeTargetIdxRef = useRef(activeTargetIdx);
  activeTargetIdxRef.current = activeTargetIdx;

  const sameJobEditPeers = useMemo(
    () => sameJobPeers.filter((u) => (u.mode || '').toUpperCase() === 'EDIT'),
    [sameJobPeers]
  );

  const primaryEditPeer = sameJobEditPeers[0] || null;

  const peerFocusMap = useMemo(() => {
    const map: Record<string, { name: string; tone: string }[]> = {};
    for (const peer of sameJobPeers) {
      const col = (peer.focusCol || '').trim();
      if (!col) continue;
      const key = col.toUpperCase();
      if (!map[key]) map[key] = [];
      map[key].push({
        name:
          collabMe?.ip && peer.clientIp === collabMe.ip
            ? `${peer.operatorName} (另一标签页)`
            : peer.operatorName,
        tone: peer.avatarTone || 'indigo',
      });
    }
    return map;
  }, [sameJobPeers, collabMe?.ip]);

  const baseDslForConflict = useMemo<MappingJobDsl | null>(() => {
    if (!conflictModalOpen || !lastSavedPayloadRef.current) return null;
    try {
      return normalizeJobDsl(JSON.parse(lastSavedPayloadRef.current));
    } catch {
      return null;
    }
  }, [conflictModalOpen]);

  const syncLatestJobFromServer = useCallback(
    async (successToast?: string) => {
      const curJob = jobRef.current;
      const curProj = projectRef.current;
      if (!curJob || !curProj) return;
      try {
        const latest = await api.getJob(curJob.id);
        const parsed = normalizeJobDsl(JSON.parse(latest.dslJson || '{}'));
        const canonical = JSON.stringify(parsed, null, 2);
        syncJobStateWithDslReviewCounts(latest, parsed);
        dslRef.current = parsed;
        setDsl(parsed);
        setDebouncedDsl(parsed);
        setRawDslText(canonical);
        setSerializedPayload(canonical);
        lastSavedPayloadRef.current = canonical;
        currentPayloadRef.current = canonical;
        userTouchedRef.current = false;
        firstDirtyAtRef.current = null;
        clearLocalDraft(curJob.id);
        setPendingDraft(null);
        setPendingRemoteUpdate(null);
        setVersionConflict(null);
        setConflictModalOpen(false);
        setAutoSaveStatus('saved');
        setAutoSaveReason('');
        setActiveTargetIdx((idx) => Math.min(idx, Math.max(0, parsed.targets.length - 1)));
        void refreshSourceColumnsRef.current(curProj, parsed);
        void refreshTargetColumnsRef.current(curProj, parsed.targets);
        if (successToast) {
          message.info({ key: 'collab-remote-sync', content: successToast });
        }
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '同步最新版本失败');
      }
    },
    [syncJobStateWithDslReviewCounts]
  );

  // Default to READONLY_WATCH when opening a job that another session is already EDITing
  useEffect(() => {
    if (loading || !job?.id || !hasSyncedPresence) return;
    const normJobId = String(job.id);
    if (initialCollabLockCheckedJobRef.current === normJobId) return;
    initialCollabLockCheckedJobRef.current = normJobId;

    if (sameJobEditPeers.length > 0 && !userOverrideParallelRef.current && !userTouchedRef.current) {
      const firstPeer = sameJobEditPeers[0];
      const isSameIp = Boolean(collabMe?.ip && firstPeer.clientIp === collabMe.ip);
      setCollabMode('READONLY_WATCH');
      message.info({
        key: 'collab-auto-readonly',
        duration: 5,
        content: isSameIp
          ? '检测到你的另一个浏览器标签页正在编辑本表，当前页已自动进入只读围观模式'
          : `${firstPeer.operatorName} (${firstPeer.clientIp}) 正在编辑本表，当前页已自动进入只读围观模式`,
      });
    }
  }, [loading, job?.id, hasSyncedPresence, sameJobEditPeers, collabMe?.ip]);

  // Continuously report current editor presence (job / targetTable / focusCol / mode)
  // Report VIEW until initial presence sync completes so cold loads never flash a false parallel-edit alert
  const collabTargetTableName = currentTargetTableName || '';
  const reportedCollabMode: 'EDIT' | 'READONLY_WATCH' | 'VIEW' = hasSyncedPresence ? collabMode : 'VIEW';
  useEffect(() => {
    if (loading || !project?.id || !job?.id) return;
    setPresencePatch({
      routePath: `/projects/${project.id}/jobs/${job.id}/editor`,
      pageLabel: dsl?.jobName || job.jobName || '映射编辑器',
      projectId: String(project.id),
      projectName: project.name,
      jobId: String(job.id),
      jobCode: job.jobCode,
      targetTable: collabTargetTableName,
      focusCol: focusCol || '',
      mode: reportedCollabMode,
    });
  }, [
    loading,
    project?.id,
    project?.name,
    job?.id,
    job?.jobCode,
    job?.jobName,
    dsl?.jobName,
    collabTargetTableName,
    focusCol,
    reportedCollabMode,
    setPresencePatch,
  ]);

  // Clear job-level presence when leaving the editor
  useEffect(() => {
    return () => {
      setPresencePatch(
        {
          jobId: '',
          jobCode: '',
          targetTable: '',
          focusCol: '',
          mode: 'VIEW',
        },
        { immediate: true }
      );
    };
  }, [setPresencePatch]);

  // Auto-sync when a peer saves a newer version of this job
  useEffect(() => {
    if (!latestJobUpdate || !job?.id || String(latestJobUpdate.jobId ?? '') !== String(job.id)) return;
    const key = `${latestJobUpdate.jobId}:${latestJobUpdate.version}:${latestJobUpdate.receivedAtMs}`;
    if (handledCollabUpdateKeyRef.current === key) return;
    handledCollabUpdateKeyRef.current = key;

    const currentVersion = jobRef.current?.version ?? 0;
    if (latestJobUpdate.version <= currentVersion) return;

    const latestPayload = getLatestPayloadText();
    const currentlyDirty = Boolean(
      dslRef.current && lastSavedPayloadRef.current && latestPayload !== lastSavedPayloadRef.current
    );

    if (!currentlyDirty) {
      void syncLatestJobFromServer(
        `${latestJobUpdate.updatedByName || '同事'} 刚刚保存了 v${latestJobUpdate.version}，已自动同步`
      );
    } else {
      setPendingRemoteUpdate(latestJobUpdate);
      message.warning({
        key: 'collab-remote-updated-dirty',
        duration: 5,
        content: `${latestJobUpdate.updatedByName || '同事'} 刚刚保存了 v${latestJobUpdate.version}，当前保留了你的未保存草稿，可点击顶部状态条合并或刷新`,
      });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [latestJobUpdate, job?.id, syncLatestJobFromServer]);

  // Handle TAKEOVER_GRANTED: auto-unlock from READONLY_WATCH to EDIT and silently sync latest version
  useEffect(() => {
    if (!lastNudge || !job?.id) return;
    if ((lastNudge.type || '').toUpperCase() !== 'TAKEOVER_GRANTED') return;
    if (lastNudge.jobId && String(lastNudge.jobId) !== String(job.id)) return;

    const key = lastNudge.id || `grant_${lastNudge.receivedAtMs}`;
    if (handledCollabGrantKeyRef.current === key) return;
    handledCollabGrantKeyRef.current = key;

    userOverrideParallelRef.current = true;
    setTakeoverSentToName(null);
    setCollabMode('EDIT');
    setPresencePatch({ mode: 'EDIT' }, { immediate: true });

    const latestPayload = getLatestPayloadText();
    const currentlyDirty = Boolean(
      dslRef.current && lastSavedPayloadRef.current && latestPayload !== lastSavedPayloadRef.current
    );

    if (!currentlyDirty) {
      void syncLatestJobFromServer(
        `${lastNudge.fromName || '对方'} 已同意让出编辑权，已为你解锁并同步最新版本`
      );
    } else {
      message.success(`${lastNudge.fromName || '对方'} 已同意让出编辑权，当前已解锁为编辑模式`);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [lastNudge, job?.id, setPresencePatch, syncLatestJobFromServer]);

  // Register handler so clicking "同意让出" in global notification yields our edit lock cleanly
  useEffect(() => {
    if (!job?.id) return;
    return registerYieldEditHandler(String(job.id), async (nudge) => {
      const latestPayload = getLatestPayloadText();
      const currentlyDirty = Boolean(
        dslRef.current && lastSavedPayloadRef.current && latestPayload !== lastSavedPayloadRef.current
      );
      if (currentlyDirty && !versionConflictRef.current && collabModeRef.current === 'EDIT') {
        const saved = await performSaveRef.current(false, {
          force: true,
          changeNote: '让出编辑权自动保存',
          bypassReadonlyCheck: true,
        });
        if (!saved) {
          message.warning('当前草稿自动保存未成功，已取消让出编辑权，请先手动保存或处理冲突');
          return;
        }
      }
      userOverrideParallelRef.current = false;
      setCollabMode('READONLY_WATCH');
      setPresencePatch({ mode: 'READONLY_WATCH' }, { immediate: true });
      await sendNudge({
        type: 'TAKEOVER_GRANTED',
        targetTabId: nudge.fromTabId,
        targetIp: nudge.fromIp,
        projectId: projectRef.current?.id != null ? String(projectRef.current.id) : undefined,
        jobId: jobRef.current?.id != null ? String(jobRef.current.id) : undefined,
        jobCode: jobRef.current?.jobCode,
        targetTable: dslRef.current?.targets?.[activeTargetIdxRef.current]?.table || '',
        message: '已同意让出编辑权',
      });
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [job?.id, registerYieldEditHandler, setPresencePatch, sendNudge]);

  const handleRequestTakeover = useCallback(async () => {
    if (!primaryEditPeer || !job || !project) return;
    setTakeoverRequesting(true);
    try {
      const res = await sendNudge({
        type: 'TAKEOVER_REQUEST',
        targetTabId: primaryEditPeer.tabId,
        targetIp: primaryEditPeer.clientIp,
        projectId: project.id,
        jobId: job.id,
        jobCode: job.jobCode,
        targetTable: collabTargetTableName || job.jobName,
        routePath: `/projects/${project.id}/jobs/${job.id}/editor`,
        message: '申请接管当前表的编辑权',
      });
      if (res.deliveredCount > 0) {
        setTakeoverSentToName(primaryEditPeer.operatorName);
        message.success(`已向 ${primaryEditPeer.operatorName} 发送接管请求，等待对方确认`);
      } else {
        message.info('对方当前会话已断开，已为你直接切换为编辑模式');
        userOverrideParallelRef.current = true;
        setCollabMode('EDIT');
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '发送接管请求失败');
    } finally {
      setTakeoverRequesting(false);
    }
  }, [primaryEditPeer, job, project, collabTargetTableName, sendNudge]);

  const handleForceParallelEdit = useCallback(() => {
    userOverrideParallelRef.current = true;
    setCollabMode('EDIT');
    setPresencePatch({ mode: 'EDIT' }, { immediate: true });
    message.info('已切换为并行编辑模式，保存时自动启用乐观锁与语义防覆盖合并');
  }, [setPresencePatch]);

  const handleSwitchToReadOnlyWatch = useCallback(() => {
    userOverrideParallelRef.current = false;
    setCollabMode('READONLY_WATCH');
    setPresencePatch({ mode: 'READONLY_WATCH' }, { immediate: true });
    message.info('已切换为只读围观模式');
  }, [setPresencePatch]);

  const handleEnterEditModeAfterPeerLeft = useCallback(() => {
    userOverrideParallelRef.current = true;
    setCollabMode('EDIT');
    setTakeoverSentToName(null);
    setPresencePatch({ mode: 'EDIT' }, { immediate: true });
    const latestPayload = getLatestPayloadText();
    const currentlyDirty = Boolean(
      dslRef.current && lastSavedPayloadRef.current && latestPayload !== lastSavedPayloadRef.current
    );
    if (!currentlyDirty) {
      void syncLatestJobFromServer('已进入编辑模式并同步至最新版本');
    } else {
      message.success('已进入编辑模式');
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [setPresencePatch, syncLatestJobFromServer]);

  const handleOpenMergeForPendingRemote = useCallback(async () => {
    if (!job?.id) return;
    try {
      const latest = await api.getJob(job.id);
      setVersionConflict({
        latestJob: latest,
        latestVersion: latest.version,
        expectedVersion: job.version,
        updatedByName: pendingRemoteUpdate?.updatedByName || '其他同事',
        updatedByIp: pendingRemoteUpdate?.updatedByIp,
        updatedAt: pendingRemoteUpdate?.updatedAt || latest.updatedAt,
      });
      setConflictModalOpen(true);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '拉取最新版本失败');
    }
  }, [job?.id, job?.version, pendingRemoteUpdate]);

  const handleConfirmConflictMerge = useCallback(
    async (mergedDsl: MappingJobDsl, latestVersion: number) => {
      const normalized = normalizeJobDsl(mergedDsl);
      const canonical = JSON.stringify(normalized, null, 2);
      setConflictMerging(true);
      try {
        const ok = await performSaveRef.current(false, {
          dslOverride: normalized,
          expectedVersionOverride: latestVersion,
          changeNote: `语义合并冲突（基于 v${latestVersion}）`,
          bypassReadonlyCheck: true,
        });
        if (ok) {
          dslRef.current = normalized;
          setDsl(normalized);
          setDebouncedDsl(normalized);
          setRawDslText(canonical);
          setSerializedPayload(canonical);
          setConflictModalOpen(false);
          setVersionConflict(null);
          setPendingRemoteUpdate(null);
        }
      } finally {
        setConflictMerging(false);
      }
    },
    []
  );

  const handleFocusTargetCol = useCallback((col?: string) => {
    setFocusCol((prev) => {
      const next = (col || '').trim();
      return prev === next ? prev : next;
    });
  }, []);

  const handleOpenConflictMerge = useCallback(() => {
    if (versionConflict?.latestJob) {
      setConflictModalOpen(true);
    } else if (pendingRemoteUpdate) {
      void handleOpenMergeForPendingRemote();
    }
  }, [versionConflict, pendingRemoteUpdate, handleOpenMergeForPendingRemote]);

  if (loading || !project || !job || !dsl) {
    return (
      <div
        style={{
          display: 'flex',
          flexDirection: 'column',
          alignItems: 'center',
          justifyContent: 'center',
          gap: 10,
          padding: 100,
        }}
      >
        <Spin size="large" />
        <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
          正在加载字段映射编辑器...
        </span>
      </div>
    );
  }

  return (
    <div className="editor-shell">
      {/* Streamlined Modular Top Toolbar with Job Switcher & 2px Progress Hairline */}
      <EditorTopBar
        project={project}
        businessModule={businessModule}
        job={job}
        allJobs={allJobs}
        dsl={dsl}
        liveMappingTopology={liveMappingTopology}
        autoSaveStatus={autoSaveStatus}
        autoSaveEnabled={autoSaveEnabled}
        autoSaveReason={autoSaveReason}
        lastSavedAt={lastSavedAt}
        lastSaveKind={lastSaveKind}
        historyMeta={historyMeta}
        metaRefreshing={metaRefreshing}
        metaLoading={metaLoading && !metaError.source && !metaError.target}
        validationOpen={validationOpen}
        validationSummary={validationSummary}
        targetColsMap={targetColsMap}
        exportingCurrentJob={exportingCurrentJob}
        saving={saving}
        saveNotePopoverOpen={saveNotePopoverOpen}
        customChangeNote={customChangeNote}
        runningCurrentJob={runningCurrentJob}
        isDirty={isDirty}
        mappingProgress={mappingProgress}
        buildAutoChangeNote={buildAutoChangeNote}
        onBack={handleTopBarBack}
        onNavigateModule={handleTopBarNavigateModule}
        onSwitchJob={handleTopBarSwitchJob}
        onUndo={handleUndo}
        onRedo={handleRedo}
        onRefreshMetadata={handleTopBarRefreshMetadata}
        onValidationOpenChange={setValidationOpen}
        onLocateIssue={handleTopBarLocateIssue}
        onFillMissingNotNull={handleTopBarFillMissingNotNull}
        onQuickFixIssue={handleQuickFixIssue}
        onQuickFixAllSafe={handleQuickFixAllSafe}
        onOpenSnapshots={handleTopBarOpenSnapshots}
        onExportCurrentJob={handleTopBarExportCurrentJob}
        onTriggerImportFile={handleTopBarTriggerImportFile}
        dryRunSampleSize={dryRunSampleSize}
        dryRunSampleOptions={DRY_RUN_SAMPLE_OPTIONS}
        onChangeDryRunSampleSize={handleChangeDryRunSampleSize}
        onDryRun={handleTopBarDryRun}
        onToggleAutoSave={handleTopBarToggleAutoSave}
        onSave={handleTopBarSave}
        onSaveNotePopoverChange={setSaveNotePopoverOpen}
        onChangeCustomNote={setCustomChangeNote}
        onRunCurrentJob={handleTopBarRunCurrentJob}
        onRenameJob={handleRenameJobInline}
        onToggleJobEnabled={handleTopBarToggleJobEnabled}
        togglingEnabled={togglingJobEnabled}
        navigating={navigatingGuard}
        onDraftBadgeClick={() => {
          setValidationOpen(true);
          if (autoSaveReason) {
            message.info(`本地草稿说明：${autoSaveReason}（修复或点击右上角「保存版本」即可同步）`);
          }
        }}
        serverLintResult={serverLintResult}
        serverLintLoading={serverLintLoading}
        onRunServerLint={handleTopBarRunServerLint}
        onJumpToTargetCol={handleTopBarJumpToTargetCol}
        onLocatePendingField={handleTopBarLocatePendingField}
        onAddDependsOn={handleTopBarAddDependsOn}
        collabMode={collabMode}
        versionConflict={versionConflict}
        onOpenConflictMerge={handleOpenConflictMerge}
        currentTargetTable={collabTargetTableName}
      />

      {/* Unified Single-Row Notification Queue (0px when idle, ALWAYS max 1 line = 34px when active) */}
      {(() => {
        interface UnifiedNoticeItem {
          id: string;
          tone: 'red' | 'amber' | 'blue' | 'green';
          icon: React.ReactNode;
          tag: string;
          summary: React.ReactNode;
          detail?: React.ReactNode;
          actions: React.ReactNode;
          extraInline?: React.ReactNode;
        }

        const notices: UnifiedNoticeItem[] = [];
        const peer = primaryEditPeer;
        const isSameIpPeer = Boolean(peer && collabMe?.ip && peer.clientIp === collabMe.ip);
        const peerDisplay = peer
          ? isSameIpPeer
            ? '你的另一个浏览器标签页'
            : `${peer.operatorName} (${peer.clientIp})`
          : '';
        const extraPeerCount = Math.max(0, sameJobEditPeers.length - 1);

        // P1: Remote colleague just saved a newer version while we have unsaved edits
        if (pendingRemoteUpdate) {
          notices.push({
            id: 'pending-remote-update',
            tone: 'red',
            icon: <AlertTriangle size={13} strokeWidth={2.1} />,
            tag: '版本更新',
            summary: (
              <>
                <strong>{pendingRemoteUpdate.updatedByName || '同事'}</strong> 刚刚保存了{' '}
                <span className="mono">v{pendingRemoteUpdate.version}</span>（当前保留你的本地草稿）
              </>
            ),
            actions: (
              <>
                <Button
                  size="small"
                  type="primary"
                  icon={<GitMerge size={12} strokeWidth={2} />}
                  onClick={() => {
                    setNoticeQueueOpen(false);
                    void handleOpenMergeForPendingRemote();
                  }}
                >
                  语义对比合并
                </Button>
                <Popconfirm
                  title="放弃本地未保存草稿并刷新至最新版？"
                  okText="确认刷新"
                  cancelText="取消"
                  onConfirm={() => {
                    setNoticeQueueOpen(false);
                    void syncLatestJobFromServer(`已刷新同步至 v${pendingRemoteUpdate.version}`);
                  }}
                >
                  <Button size="small" icon={<RefreshCw size={12} strokeWidth={2} />}>
                    刷新同步
                  </Button>
                </Popconfirm>
              </>
            ),
          });
        }

        // P2: Read-only watch mode (peer editing or peer left)
        if (collabMode === 'READONLY_WATCH') {
          if (peer) {
            notices.push({
              id: 'collab-readonly',
              tone: 'amber',
              icon: <Lock size={13} strokeWidth={2.1} />,
              tag: '只读围观',
              summary: (
                <>
                  <strong>{peerDisplay}</strong>
                  {extraPeerCount > 0 ? ` 等 ${sameJobEditPeers.length} 个会话` : ''} 正在编辑本表，当前处于只读围观模式
                </>
              ),
              extraInline: (
                <>
                  {peer.focusCol && (
                    <Tooltip title={`点击立即定位到 ${peer.focusCol} 字段行`}>
                      <button
                        type="button"
                        className="collab-focus-jump-btn mono"
                        onClick={() =>
                          handleJumpToDryRunColumn(peer.targetTable || collabTargetTableName, peer.focusCol || '')
                        }
                      >
                        聚焦 {peer.focusCol}
                      </button>
                    </Tooltip>
                  )}
                  {takeoverSentToName && (
                    <StatusPill tone="blue">已向 {takeoverSentToName} 发请求…</StatusPill>
                  )}
                </>
              ),
              actions: (
                <>
                  <Button
                    size="small"
                    type="primary"
                    loading={takeoverRequesting}
                    icon={<Hand size={12} strokeWidth={2} />}
                    onClick={() => void handleRequestTakeover()}
                  >
                    请求接管
                  </Button>
                  <Button size="small" onClick={handleForceParallelEdit}>
                    仍要并行编辑
                  </Button>
                </>
              ),
            });
          } else {
            notices.push({
              id: 'collab-unlocked',
              tone: 'green',
              icon: <Unlock size={13} strokeWidth={2.1} />,
              tag: '可进入编辑',
              summary: '原编辑者已离开或让出编辑权，当前可切换为编辑模式',
              actions: (
                <Button
                  size="small"
                  type="primary"
                  icon={<Unlock size={12} strokeWidth={2} />}
                  onClick={handleEnterEditModeAfterPeerLeft}
                >
                  进入编辑
                </Button>
              ),
            });
          }
        }

        // P3: Active dirty sample debugging mode
        if (dirtySampleMode && recentDirty && recentDirty.samples.length > 0) {
          notices.push({
            id: 'dirty-debug-active',
            tone: 'red',
            icon: <AlertTriangle size={13} strokeWidth={2.1} />,
            tag: `脏数据调试 ${dirtySampleIdx + 1}/${recentDirty.samples.length}`,
            summary: (
              <>
                {activeDirtySampleItem?.errorType ? `[${activeDirtySampleItem.errorType}] ` : ''}
                {activeDirtySampleItem?.errorMsg?.slice(0, 100) || '历史失败记录'}
              </>
            ),
            actions: (
              <>
                <Space.Compact size="small">
                  <Button
                    size="small"
                    disabled={dirtySampleIdx <= 0}
                    aria-label="上一条脏数据样本"
                    icon={<ChevronLeft size={12} strokeWidth={2} />}
                    onClick={() => setDirtySampleIdx((i) => Math.max(0, i - 1))}
                  />
                  <Button
                    size="small"
                    disabled={dirtySampleIdx >= recentDirty.samples.length - 1}
                    aria-label="下一条脏数据样本"
                    icon={<ChevronRight size={12} strokeWidth={2} />}
                    onClick={() => setDirtySampleIdx((i) => Math.min(recentDirty.samples.length - 1, i + 1))}
                  />
                </Space.Compact>
                <Button size="small" onClick={() => setDirtySampleMode(false)}>
                  切回正常抽样
                </Button>
              </>
            ),
          });
        }

        // P4: Pending local unsynced draft
        if (pendingDraft) {
          notices.push({
            id: 'pending-draft',
            tone: 'amber',
            icon: <AlertTriangle size={13} strokeWidth={2} />,
            tag: '本地草稿',
            summary: (
              <>
                检测到上次未同步到服务端的本地草稿（备份于{' '}
                <span className="mono">{formatClockTime(pendingDraft.savedAt)}</span>），是否恢复？
              </>
            ),
            actions: (
              <>
                <Button
                  size="small"
                  type="primary"
                  onClick={() => {
                    setNoticeQueueOpen(false);
                    handleRestoreDraft();
                  }}
                >
                  恢复草稿
                </Button>
                <Button size="small" onClick={handleDiscardDraft}>
                  丢弃
                </Button>
              </>
            ),
          });
        }

        // P5: Metadata loading error
        if (metaError.source || metaError.target) {
          notices.push({
            id: 'meta-error',
            tone: 'amber',
            icon: <AlertTriangle size={13} strokeWidth={2} />,
            tag: '表结构异常',
            summary: (
              <>
                {metaError.source ? `来源库：${metaError.source}` : ''}
                {metaError.source && metaError.target ? '；' : ''}
                {metaError.target ? `目标库：${metaError.target}` : ''}
              </>
            ),
            detail: '当前仍可正常查看和编辑已有字段映射；网络恢复后点击重新拉取即可。',
            actions: (
              <Button
                size="small"
                loading={metaLoading}
                onClick={() => project && dsl && loadAllMetadata(project, dsl, true)}
              >
                重新加载表结构
              </Button>
            ),
          });
        }

        // P6: Schema mismatch vs project latest schema
        if (schemaMismatchInfo.hasMismatch && !schemaMismatchDismissed && project) {
          notices.push({
            id: 'schema-mismatch',
            tone: 'amber',
            icon: <AlertTriangle size={13} strokeWidth={2} />,
            tag: 'Schema 不一致',
            summary: (
              <>
                {schemaMismatchInfo.srcMismatches.length > 0 && (
                  <span>
                    来源表用 <span className="code-inline">{schemaMismatchInfo.srcMismatches.join(', ')}</span>
                    （批次为 <span className="code-inline">{project.sourceSchema}</span>）
                  </span>
                )}
                {schemaMismatchInfo.srcMismatches.length > 0 && schemaMismatchInfo.tgtMismatches.length > 0 && '；'}
                {schemaMismatchInfo.tgtMismatches.length > 0 && (
                  <span>
                    目标表用 <span className="code-inline">{schemaMismatchInfo.tgtMismatches.join(', ')}</span>
                    （批次为 <span className="code-inline">{project.targetSchema}</span>）
                  </span>
                )}
              </>
            ),
            detail: '若并非刻意跨 Schema 迁移，请一键同步以避免执行时出现表或视图不存在报错。',
            actions: (
              <>
                <Button
                  size="small"
                  type="primary"
                  loading={metaRefreshing}
                  onClick={() => {
                    setNoticeQueueOpen(false);
                    void handleSyncProjectSchemas();
                  }}
                >
                  一键同步 Schema
                </Button>
                <Button size="small" type="text" onClick={() => setSchemaMismatchDismissed(true)}>
                  暂不修改
                </Button>
              </>
            ),
          });
        }

        // P7: Schema drift & over-capacity defense
        if (
          !schemaDriftDismissed &&
          (targetSchemaDriftInfo.droppedTargetCols.length > 0 ||
            targetSchemaDriftInfo.droppedOtherTargetCols.length > 0 ||
            targetSchemaDriftInfo.droppedSourceCols.length > 0 ||
            targetSchemaDriftInfo.overCapItems.length > 0)
        ) {
          const driftParts: React.ReactNode[] = [];
          if (targetSchemaDriftInfo.droppedSourceCols.length > 0) {
            driftParts.push(
              <span key="src-drop">
                源表缺 <span className="mono">{targetSchemaDriftInfo.droppedSourceCols.length}</span> 列（
                <span className="mono">{targetSchemaDriftInfo.droppedSourceCols.slice(0, 3).join(', ')}</span>
                {targetSchemaDriftInfo.droppedSourceCols.length > 3 ? '…' : ''}）
              </span>
            );
          }
          if (targetSchemaDriftInfo.droppedTargetCols.length > 0) {
            driftParts.push(
              <span key="tgt-drop">
                目标表缺 <span className="mono">{targetSchemaDriftInfo.droppedTargetCols.length}</span> 列（
                <span className="mono">{targetSchemaDriftInfo.droppedTargetCols.slice(0, 3).join(', ')}</span>
                {targetSchemaDriftInfo.droppedTargetCols.length > 3 ? '…' : ''}）
              </span>
            );
          }
          if (targetSchemaDriftInfo.droppedOtherTargetCols.length > 0) {
            driftParts.push(
              <span key="other-tgt-drop">
                其他目标表缺 <span className="mono">{targetSchemaDriftInfo.droppedOtherTargetCols.length}</span> 列
              </span>
            );
          }
          if (targetSchemaDriftInfo.overCapItems.length > 0) {
            driftParts.push(
              <span key="over-cap">
                画像实测 <span className="mono">{targetSchemaDriftInfo.overCapItems.length}</span> 列容量不足（存在截断/爆库风险）
              </span>
            );
          }
          notices.push({
            id: 'schema-drift',
            tone: 'amber',
            icon: <AlertTriangle size={13} strokeWidth={2} />,
            tag: '结构与容量',
            summary: driftParts.reduce<React.ReactNode[]>((acc, node, idx) => {
              if (idx > 0) acc.push(<span key={`sep-${idx}`}>；</span>);
              acc.push(node);
              return acc;
            }, []),
            actions: (
              <>
                {targetSchemaDriftInfo.overCapItems.length > 0 && (
                  <Button
                    size="small"
                    type="primary"
                    icon={<Wrench size={11} strokeWidth={2} />}
                    onClick={() => {
                      setNoticeQueueOpen(false);
                      void handleBatchSuggestWidenDdl();
                    }}
                  >
                    生成无损扩容 DDL ({targetSchemaDriftInfo.overCapItems.length}列)
                  </Button>
                )}
                <Button size="small" type="text" onClick={() => setSchemaDriftDismissed(true)}>
                  忽略
                </Button>
              </>
            ),
          });
        }

        // P8: Passive recent dirty data hint
        if (!dirtySampleMode && !recentDirtyDismissed && recentDirty && recentDirty.totalDirtyRows > 0) {
          notices.push({
            id: 'recent-dirty',
            tone: 'amber',
            icon: <AlertTriangle size={13} strokeWidth={2} />,
            tag: '历史脏数据',
            summary: (
              <>
                最近一次执行产生 <strong className="mono">{recentDirty.totalDirtyRows}</strong> 条脏数据（
                {Object.entries(recentDirty.errorTypeCounts || {})
                  .slice(0, 3)
                  .map(([k, v]) => `${k}×${v}`)
                  .join('、')}
                ），可载入失败行调试规则
              </>
            ),
            actions: (
              <>
                <Button
                  size="small"
                  type="primary"
                  onClick={() => {
                    setNoticeQueueOpen(false);
                    setInlineSampleEnabled(true);
                    setDirtySampleMode(true);
                    setDirtySampleIdx(0);
                  }}
                >
                  载入脏数据调试
                </Button>
                <Button size="small" type="text" onClick={() => setRecentDirtyDismissed(true)}>
                  忽略
                </Button>
              </>
            ),
          });
        }

        // P9: Parallel edit notice
        if (collabMode === 'EDIT' && peer) {
          notices.push({
            id: 'collab-parallel',
            tone: 'blue',
            icon: <Users size={13} strokeWidth={2.1} />,
            tag: '并行协作',
            summary: (
              <>
                <strong>{peerDisplay}</strong>
                {extraPeerCount > 0 ? ` 等 ${sameJobEditPeers.length} 个会话` : ''} 也在编辑本表（保存时自动冲突检测并支持语义合并）
              </>
            ),
            extraInline: peer.focusCol ? (
              <Tooltip title={`点击立即定位到 ${peer.focusCol} 字段行`}>
                <button
                  type="button"
                  className="collab-focus-jump-btn mono"
                  onClick={() =>
                    handleJumpToDryRunColumn(peer.targetTable || collabTargetTableName, peer.focusCol || '')
                  }
                >
                  聚焦 {peer.focusCol}
                </button>
              </Tooltip>
            ) : undefined,
            actions: (
              <Button
                size="small"
                icon={<Eye size={12} strokeWidth={2} />}
                onClick={handleSwitchToReadOnlyWatch}
              >
                切为只读围观
              </Button>
            ),
          });
        }

        if (notices.length === 0) return null;

        const top = notices[0];
        const restCount = notices.length - 1;

        return (
          <div className={`editor-unified-notice-bar is-${top.tone}`} role="status">
            <div className="editor-unified-notice-left">
              <span className="editor-unified-notice-icon">{top.icon}</span>
              <span className="editor-unified-notice-tag">[{top.tag}]</span>
              <span className="editor-unified-notice-text">{top.summary}</span>
              {top.extraInline}
            </div>

            <div className="editor-unified-notice-right">
              {top.actions}
              {restCount > 0 && (
                <>
                  <span className="editor-strip-sep" />
                  <Popover
                    open={noticeQueueOpen}
                    onOpenChange={setNoticeQueueOpen}
                    trigger="click"
                    placement="bottomRight"
                    content={
                      <div className="editor-notice-queue-pop">
                        <div className="editor-notice-queue-head">
                          <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                            全部待处理提醒（<span className="mono">{notices.length}</span> 项）
                          </span>
                          <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                            按紧急程度排序，顶部仅占单行
                          </span>
                        </div>
                        <div className="editor-notice-queue-list">
                          {notices.map((item) => (
                            <div key={item.id} className="editor-notice-queue-card">
                              <div className="editor-notice-queue-card-body">
                                <div className="editor-notice-queue-card-head">
                                  <StatusPill
                                    tone={
                                      item.tone === 'red'
                                        ? 'red'
                                        : item.tone === 'blue'
                                          ? 'blue'
                                          : item.tone === 'green'
                                            ? 'green'
                                            : 'amber'
                                    }
                                  >
                                    {item.tag}
                                  </StatusPill>
                                  {item.extraInline}
                                </div>
                                <div className="editor-notice-queue-card-summary">{item.summary}</div>
                                {item.detail && (
                                  <div className="editor-notice-queue-card-detail">{item.detail}</div>
                                )}
                              </div>
                              <div className="editor-notice-queue-card-actions">{item.actions}</div>
                            </div>
                          ))}
                        </div>
                      </div>
                    }
                  >
                    <Button size="small" icon={<Bell size={12} strokeWidth={2} />}>
                      <span>
                        还有 <span className="mono" style={{ fontWeight: 600 }}>{restCount}</span> 项
                      </span>
                      <ChevronDown size={11} style={{ marginLeft: 2 }} />
                    </Button>
                  </Popover>
                </>
              )}
            </div>
          </div>
        );
      })()}

      {/* Main 3-Panel Body */}
      <div className="editor-body">
        <div className="editor-split">
          {/* Panel 1: Source Dataset (or slim vertical rail when collapsed) */}
          {sourcePanelCollapsed ? (
            <Tooltip placement="right" title="展开左侧老表数据来源配置栏">
              <button
                type="button"
                className="editor-collapsed-left-rail"
                aria-label="展开左侧老表数据来源配置栏"
                onClick={handleTopBarToggleSourcePanel}
              >
                <PanelLeftOpen size={14} strokeWidth={2} color="var(--brand-primary)" />
                <span className="editor-collapsed-left-label">老表来源</span>
              </button>
            </Tooltip>
          ) : (
          <div className={`editor-split-left${dsl.source.mode === 'CUSTOM_SQL' ? ' is-sql-wide' : ''}`}>
            <Card
              id="editor-panel-source"
              size="small"
              title="① 老表数据来源"
              style={{
                marginBottom: 14,
                transition: 'box-shadow 0.25s ease',
                boxShadow:
                  flashingSection === 'editor-panel-source'
                    ? '0 0 0 2px var(--brand-primary)'
                    : undefined,
              }}
              extra={
                <Space size={4}>
                  <Button
                    size="small"
                    icon={<Eye size={13} strokeWidth={1.8} />}
                    onClick={handlePreviewSource}
                  >
                    预览前 10 行
                  </Button>
                  <Tooltip title="收起左侧配置栏，最大化右侧字段映射视野">
                    <Button
                      size="small"
                      type="text"
                      aria-label="收起老表配置栏"
                      icon={<PanelLeftClose size={14} strokeWidth={1.9} />}
                      onClick={handleTopBarToggleSourcePanel}
                    />
                  </Tooltip>
                </Space>
              }
            >
              <Space direction="vertical" style={{ width: '100%' }} size={10}>
                <div>
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      marginBottom: 4,
                    }}
                  >
                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>源读取模式</span>
                    <ModeSelectionGuideModalTrigger
                      currentMode={dsl.source.mode}
                      targetCount={dsl.targets.length}
                      context="editor"
                      label="选型速查"
                      onPickMode={(nextMode, row) => handleSwitchSourceMode(nextMode, row.editorTip || row.selectTip)}
                    />
                  </div>
                  <Segmented
                    block
                    size="small"
                    value={dsl.source.mode}
                    onChange={(v) =>
                      handleSwitchSourceMode(v as MappingJobDsl['source']['mode'])
                    }
                    options={[
                      { value: 'SINGLE', label: '单表' },
                      { value: 'JOIN', label: '关联 JOIN' },
                      { value: 'UNION', label: '合并 UNION' },
                      { value: 'CUSTOM_SQL', label: '自定义 SQL' },
                    ]}
                  />
                </div>

                {(dsl.source.mode === 'SINGLE' || dsl.source.mode === 'JOIN') && (
                  <>
                    {dsl.source.mode === 'SINGLE' ? (
                      <div>
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>老表表名</div>
                        <Select
                          size="small"
                          showSearch
                          filterOption={filterDualOption}
                          optionRender={renderDualOption}
                          labelRender={renderSrcTableLabel}
                          popupMatchSelectWidth={false}
                          styles={{ popup: { root: { minWidth: 320, maxWidth: 440 } } }}
                          loading={srcTablesLoading}
                          onOpenChange={(open) => open && refreshSrcTables()}
                          style={{ width: '100%' }}
                          value={dsl.source.baseTable?.table}
                          options={srcTableOptions}
                          onChange={(tbl) => requestTableSwitch('source_base', tbl)}
                        />
                        {dsl.source.baseTable?.table &&
                          srcTableCommentMap[dsl.source.baseTable.table.toLowerCase()] && (
                            <div
                              style={{
                                fontSize: 'var(--fs-xs)',
                                color: 'var(--text-muted)',
                                marginTop: 4,
                                lineHeight: 1.45,
                              }}
                            >
                              表说明：{srcTableCommentMap[dsl.source.baseTable.table.toLowerCase()]}
                            </div>
                          )}
                      </div>
                    ) : (
                      <div>
                        <Row gutter={8} align="bottom">
                          <Col span={16}>
                            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4, whiteSpace: 'nowrap' }}>主源表</div>
                            <Select
                              size="small"
                              showSearch
                              filterOption={filterDualOption}
                              optionRender={renderDualOption}
                              labelRender={renderSrcTableLabel}
                              popupMatchSelectWidth={false}
                              styles={{ popup: { root: { minWidth: 320, maxWidth: 440 } } }}
                              loading={srcTablesLoading}
                              onOpenChange={(open) => open && refreshSrcTables()}
                              style={{ width: '100%' }}
                              value={dsl.source.baseTable?.table}
                              options={srcTableOptions}
                              onChange={(tbl) => requestTableSwitch('source_base', tbl)}
                            />
                          </Col>
                          <Col span={8}>
                            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4, whiteSpace: 'nowrap' }}>别名</div>
                            <Input
                              size="small"
                              className="mono"
                              value={dsl.source.baseTable?.alias || 't0'}
                              onFocus={() => {
                                editingAliasPrevRef.current = dsl.source.baseTable?.alias || 't0';
                              }}
                              onChange={(e) =>
                                updateDsl(
                                  (d) => {
                                    if (d.source.baseTable) d.source.baseTable.alias = e.target.value;
                                    return d;
                                  },
                                  { groupKey: 'baseAlias' }
                                )
                              }
                              onBlur={() => {
                                const oldA = editingAliasPrevRef.current;
                                const newA = (dslRef.current?.source.baseTable?.alias || '').trim();
                                if (oldA && newA && oldA !== newA) {
                                  let hits = 0;
                                  const next = updateDsl((d) => {
                                    hits = cascadeRenameSourceAlias(d, oldA, newA);
                                    return d;
                                  });
                                  if (hits > 0) {
                                    message.success(`别名 ${oldA} → ${newA} 已自动级联同步 ${hits} 处字段/公式/ON 引用`);
                                  }
                                  if (next) void refreshSourceColumns(project, next);
                                } else if (dslRef.current) {
                                  void refreshSourceColumns(project, dslRef.current);
                                }
                              }}
                            />
                          </Col>
                        </Row>
                        {dsl.source.baseTable?.table &&
                          srcTableCommentMap[dsl.source.baseTable.table.toLowerCase()] && (
                            <div
                              style={{
                                fontSize: 'var(--fs-xs)',
                                color: 'var(--text-muted)',
                                marginTop: 4,
                                lineHeight: 1.45,
                              }}
                            >
                              主表说明：{srcTableCommentMap[dsl.source.baseTable.table.toLowerCase()]}
                            </div>
                          )}
                      </div>
                    )}

                    {dsl.source.mode === 'JOIN' && (
                      <div
                        className="editor-sub-panel form-section-group"
                        style={{
                          padding: '10px 12px',
                          marginBottom: 0,
                        }}
                      >
                        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
                          <div className="form-section-title" style={{ marginBottom: 0 }}>
                            关联表 (JOIN)
                          </div>
                          <Button
                            size="small"
                            type="link"
                            style={{ padding: 0 }}
                            icon={<Plus size={12} strokeWidth={2} />}
                            onClick={() => {
                              updateDsl((d) => {
                                d.source.joins = d.source.joins || [];
                                d.source.joins.push({
                                  type: 'LEFT_JOIN',
                                  alias: `j${d.source.joins.length + 1}`,
                                  schema: project.sourceSchema,
                                  table: '',
                                  on: '',
                                });
                                return d;
                              });
                            }}
                          >
                            添加关联表
                          </Button>
                        </div>
                        {(dsl.source.joins || []).map((j, idx) => (
                          <div key={idx} style={{ marginBottom: 8, paddingBottom: 8, borderBottom: '1px dashed var(--border-default)' }}>
                            <Row gutter={6} align="middle" style={{ marginBottom: 6 }}>
                              <Col span={8}>
                                <Select
                                  size="small"
                                  style={{ width: '100%' }}
                                  value={j.type}
                                  options={[
                                    { value: 'LEFT_JOIN', label: 'LEFT' },
                                    { value: 'INNER_JOIN', label: 'INNER' },
                                    { value: 'RIGHT_JOIN', label: 'RIGHT' },
                                  ]}
                                  onChange={(v) =>
                                    updateDsl((d) => {
                                      d.source.joins![idx].type = v;
                                      return d;
                                    })
                                  }
                                />
                              </Col>
                              <Col span={10}>
                                <Select
                                  size="small"
                                  showSearch
                                  filterOption={filterDualOption}
                                  optionRender={renderDualOption}
                                  labelRender={renderSrcTableLabel}
                                  popupMatchSelectWidth={false}
                                  styles={{ popup: { root: { minWidth: 320, maxWidth: 440 } } }}
                                  loading={srcTablesLoading}
                                  onOpenChange={(open) => open && refreshSrcTables()}
                                  style={{ width: '100%' }}
                                  value={j.table}
                                  options={srcTableOptions}
                                  onChange={(v) => {
                                    const next = updateDsl((d) => {
                                      d.source.joins![idx].table = v;
                                      return d;
                                    });
                                    if (next) void refreshSourceColumns(project, next);
                                  }}
                                />
                              </Col>
                              <Col span={4}>
                                <Input
                                  size="small"
                                  className="mono"
                                  value={j.alias}
                                  onFocus={() => {
                                    editingAliasPrevRef.current = j.alias || '';
                                  }}
                                  onChange={(e) =>
                                    updateDsl(
                                      (d) => {
                                        d.source.joins![idx].alias = e.target.value;
                                        return d;
                                      },
                                      { groupKey: `joinAlias_${idx}` }
                                    )
                                  }
                                  onBlur={() => {
                                    const oldA = editingAliasPrevRef.current;
                                    const newA = (dslRef.current?.source.joins?.[idx]?.alias || '').trim();
                                    if (oldA && newA && oldA !== newA) {
                                      let hits = 0;
                                      const next = updateDsl((d) => {
                                        hits = cascadeRenameSourceAlias(d, oldA, newA);
                                        return d;
                                      });
                                      if (hits > 0) {
                                        message.success(`别名 ${oldA} → ${newA} 已自动级联同步 ${hits} 处引用`);
                                      }
                                      if (next) void refreshSourceColumns(project, next);
                                    } else if (dslRef.current) {
                                      void refreshSourceColumns(project, dslRef.current);
                                    }
                                  }}
                                />
                              </Col>
                              <Col span={2}>
                                <Popconfirm
                                  title={`确认删除关联表「${j.table || j.alias || `关联表 #${idx + 1}`}」？`}
                                  description="将移除该 JOIN 配置（可通过顶部「撤销」或 Ctrl+Z 恢复）。"
                                  okText="确认删除"
                                  cancelText="取消"
                                  okButtonProps={{ danger: true }}
                                  onConfirm={() => {
                                    const next = updateDsl((d) => {
                                      d.source.joins!.splice(idx, 1);
                                      return d;
                                    });
                                    if (next) void refreshSourceColumns(project, next);
                                  }}
                                >
                                  <Tooltip title="删除关联表" placement="bottom">
                                    <Button
                                      size="small"
                                      danger
                                      type="text"
                                      aria-label={`删除关联表 ${j.table || idx + 1}`}
                                      icon={<Trash2 size={13} strokeWidth={1.8} />}
                                    />
                                  </Tooltip>
                                </Popconfirm>
                              </Col>
                            </Row>
                            {j.table && srcTableCommentMap[j.table.toLowerCase()] && (
                              <div
                                style={{
                                  fontSize: 'var(--fs-xs)',
                                  color: 'var(--text-muted)',
                                  marginBottom: 5,
                                  lineHeight: 1.4,
                                }}
                              >
                                表说明：{srcTableCommentMap[j.table.toLowerCase()]}
                              </div>
                            )}
                            {(() => {
                              const joinOnTables: SqlClauseTableContext[] = [];
                              const baseAlias = (dsl.source.baseTable?.alias || 't0').trim();
                              const baseTbl = (dsl.source.baseTable?.table || '').trim();
                              if (baseTbl && baseAlias) {
                                const bPrefix = `${baseAlias.toLowerCase()}.`;
                                joinOnTables.push({
                                  alias: baseAlias,
                                  tableName: baseTbl,
                                  comment: srcTableCommentMap[baseTbl.toLowerCase()],
                                  roleLabel: '主表',
                                  columns: srcColumns
                                    .filter((c) => c.name.toLowerCase().startsWith(bPrefix))
                                    .map((c) => ({
                                      name: c.name.slice(baseAlias.length + 1),
                                      comment: c.comment,
                                      nativeType: c.nativeType,
                                      primaryKey: c.primaryKey,
                                    })),
                                });
                              }
                              (dsl.source.joins || []).slice(0, idx + 1).forEach((js, ji) => {
                                const ja = (js.alias || '').trim();
                                const jt = (js.table || '').trim();
                                if (!ja || !jt) return;
                                const jPrefix = `${ja.toLowerCase()}.`;
                                joinOnTables.push({
                                  alias: ja,
                                  tableName: jt,
                                  comment: srcTableCommentMap[jt.toLowerCase()],
                                  roleLabel: `关联表#${ji + 1}`,
                                  columns: srcColumns
                                    .filter((c) => c.name.toLowerCase().startsWith(jPrefix))
                                    .map((c) => ({
                                      name: c.name.slice(ja.length + 1),
                                      comment: c.comment,
                                      nativeType: c.nativeType,
                                      primaryKey: c.primaryKey,
                                    })),
                                });
                              });
                              return (
                                <SqlClauseInput
                                  prefixLabel="ON"
                                  requireAlias
                                  tables={joinOnTables}
                                  value={j.on || ''}
                                  placeholder="支持多条件，如 t0.CUST_ID = j1.CUST_ID AND j1.STATUS = '1'"
                                  onChange={(nextVal) =>
                                    updateDsl(
                                      (d) => {
                                        d.source.joins![idx].on = nextVal;
                                        return d;
                                      },
                                      { groupKey: `joinOn_${idx}` }
                                    )
                                  }
                                />
                              );
                            })()}
                            {(() => {
                              const suggestions = !j.on?.trim() ? suggestJoinOnConditions(dsl, idx, srcColumns) : [];
                              if (suggestions.length === 0) return null;
                              return (
                                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4, marginTop: 5, alignItems: 'center' }}>
                                  <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>推荐关联：</span>
                                  {suggestions.map((sg) => (
                                    <button
                                      key={sg}
                                      type="button"
                                      className="route-cond-col-chip mono"
                                      style={{ fontSize: 'var(--fs-2xs)' }}
                                      onClick={() =>
                                        updateDsl((d) => {
                                          d.source.joins![idx].on = sg;
                                          return d;
                                        })
                                      }
                                    >
                                      {sg}
                                    </button>
                                  ))}
                                </div>
                              );
                            })()}
                          </div>
                        ))}
                      </div>
                    )}
                  </>
                )}

                {dsl.source.mode === 'UNION' && (() => {
                  const unions = dsl.source.unionSources || [];
                  const validUnions = unions.filter((u) => Boolean(u.table?.trim()));
                  const unionCols = dsl.source.unionColumns || [];
                  const hasAlignedSchema =
                    unionCols.length > 0 && unionCols.every((uc) => (uc.cells?.length || 0) === unions.length);
                  const colCounts = validUnions.map((u) => (unionTableColsMap[u.table] || []).length);
                  const nonZeroCounts = colCounts.filter((c) => c > 0);
                  const hasCountMismatch =
                    !hasAlignedSchema && nonZeroCounts.length >= 2 && new Set(nonZeroCounts).size > 1;
                  const hasNameDiff =
                    !hasAlignedSchema &&
                    validUnions.length >= 2 &&
                    (() => {
                      const baseSet = new Set((unionTableColsMap[validUnions[0].table] || []).map((c) => c.name.toLowerCase()));
                      if (baseSet.size === 0) return false;
                      return validUnions.slice(1).some((u) => {
                        const cols = unionTableColsMap[u.table] || [];
                        if (cols.length !== baseSet.size) return true;
                        return cols.some((c) => !baseSet.has(c.name.toLowerCase()));
                      });
                    })();
                  const nullPaddedRows = unionCols.filter((uc) => (uc.cells || []).some((c) => c.kind === 'NULL')).length;
                  const constRows = unionCols.filter((uc) => (uc.cells || []).some((c) => c.kind === 'CONST')).length;
                  const castRows = unionCols.filter((uc) => uc.autoCast).length;

                  return (
                    <div
                      className="editor-sub-panel form-section-group"
                      style={{
                        padding: '10px 12px',
                        marginBottom: 0,
                      }}
                    >
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
                        <div className="form-section-title" style={{ marginBottom: 0 }}>
                          纵向合并源表 (UNION ALL)
                        </div>
                        <Button
                          size="small"
                          type="link"
                          style={{ padding: 0 }}
                          icon={<Plus size={12} strokeWidth={2} />}
                          onClick={() => {
                            const next = updateDsl((d) => {
                              d.source.unionSources = d.source.unionSources || [];
                              const usedSet = new Set(d.source.unionSources.map((x) => (x.table || '').toLowerCase()));
                              const nextTbl =
                                srcTables.find((t) => !usedSet.has(t.tableName.toLowerCase()))?.tableName ||
                                srcTables[0]?.tableName ||
                                '';
                              d.source.unionSources.push({
                                schema: project.sourceSchema,
                                table: nextTbl,
                                selectColumns: [],
                                whereClause: '',
                              });
                              if (d.source.unionColumns && d.source.unionColumns.length > 0) {
                                d.source.unionColumns.forEach((uc) => {
                                  uc.cells = uc.cells || [];
                                  uc.cells.push({ kind: 'NULL', value: '' });
                                });
                              }
                              return d;
                            });
                            if (next) void refreshSourceColumns(project, next);
                          }}
                        >
                          添加源表
                        </Button>
                      </div>

                      {unions.map((u, idx) => {
                        const tblCols = unionTableColsMap[u.table] || [];
                        return (
                          <div
                            key={idx}
                            style={{
                              marginBottom: 8,
                              paddingBottom: 8,
                              borderBottom:
                                idx < unions.length - 1 ? '1px dashed var(--border-default)' : 'none',
                            }}
                          >
                            <Row gutter={6} align="middle" style={{ marginBottom: 6 }}>
                              <Col span={4}>
                                <StatusPill tone="violet" mono>
                                  #{idx + 1}
                                </StatusPill>
                              </Col>
                              <Col span={17}>
                                <Select
                                  size="small"
                                  showSearch
                                  filterOption={filterDualOption}
                                  optionRender={renderDualOption}
                                  labelRender={renderSrcTableLabel}
                                  popupMatchSelectWidth={false}
                                  styles={{ popup: { root: { minWidth: 320, maxWidth: 440 } } }}
                                  loading={srcTablesLoading}
                                  onOpenChange={(open) => open && refreshSrcTables()}
                                  style={{ width: '100%' }}
                                  placeholder="选择待合并老表"
                                  value={u.table}
                                  options={srcTableOptions}
                                  onChange={(tbl) => {
                                    const applyUnionTableChange = async () => {
                                      let newTableCols: ColumnMeta[] = unionTableColsMap[tbl] || [];
                                      if (newTableCols.length === 0 && tbl) {
                                        try {
                                          const meta = await api.inspectTable(
                                            project.sourceDsId,
                                            tbl,
                                            u.schema || project.sourceSchema,
                                            false
                                          );
                                          newTableCols = meta.columns;
                                        } catch {
                                          newTableCols = [];
                                        }
                                      }
                                      const newColMap = new Map(
                                        newTableCols.map((c) => [c.name.toLowerCase(), c.name])
                                      );
                                      const next = updateDsl((d) => {
                                        d.source.unionSources![idx].table = tbl;
                                        d.source.unionSources![idx].selectColumns = [];
                                        if (d.source.unionColumns && d.source.unionColumns.length > 0) {
                                          d.source.unionColumns = d.source.unionColumns.map((uc) => {
                                            const cells = [...(uc.cells || [])];
                                            const oldCell = cells[idx];
                                            if (oldCell?.kind === 'CONST') {
                                              cells[idx] = { ...oldCell };
                                            } else {
                                              const prevName = oldCell?.kind === 'COLUMN' ? oldCell.value : undefined;
                                              const matched =
                                                (prevName && newColMap.get(prevName.toLowerCase())) ||
                                                newColMap.get((uc.outputAlias || '').toLowerCase());
                                              cells[idx] = matched
                                                ? { kind: 'COLUMN', value: matched }
                                                : { kind: 'NULL', value: '' };
                                            }
                                            return { ...uc, cells };
                                          });
                                        }
                                        return d;
                                      });
                                      if (next) void refreshSourceColumns(project, next);
                                    };

                                    if (unionCols.length > 0 && tbl !== u.table) {
                                      Modal.confirm({
                                        title: `确认将合并源表 #${idx + 1} 切换为 ${tbl}？`,
                                        content:
                                          '已配置的字段对齐方案将保留其余源表的映射与常量列，并为新表自动按同名匹配字段（未匹配列自动补 NULL，可再进入对齐工作台微调）。',
                                        okText: '确认切换并保留对齐',
                                        cancelText: '取消',
                                        onOk: () => applyUnionTableChange(),
                                      });
                                    } else {
                                      void applyUnionTableChange();
                                    }
                                  }}
                                />
                              </Col>
                              <Col span={3} style={{ textAlign: 'right' }}>
                                {unions.length > 1 && (
                                  <Popconfirm
                                    title={`确认删除合并源表「${u.table || `源表 #${idx + 1}`}」？`}
                                    description="将同步移除该分支在字段对齐方案中的对应列（可按 Ctrl+Z 撤销）。"
                                    okText="确认删除"
                                    cancelText="取消"
                                    okButtonProps={{ danger: true }}
                                    onConfirm={() => {
                                      const next = updateDsl((d) => {
                                        d.source.unionSources!.splice(idx, 1);
                                        if (d.source.unionColumns && d.source.unionColumns.length > 0) {
                                          d.source.unionColumns = d.source.unionColumns
                                            .map((uc) => ({
                                              ...uc,
                                              cells: (uc.cells || []).filter((_, ci) => ci !== idx),
                                            }))
                                            .filter((uc) => uc.cells.some((c) => c.kind !== 'NULL'));
                                        }
                                        return d;
                                      });
                                      if (next) void refreshSourceColumns(project, next);
                                    }}
                                  >
                                    <Tooltip title="删除合并源表" placement="bottom">
                                      <Button
                                        size="small"
                                        danger
                                        type="text"
                                        aria-label={`删除合并源表 ${u.table || idx + 1}`}
                                        icon={<Trash2 size={13} strokeWidth={1.8} />}
                                      />
                                    </Tooltip>
                                  </Popconfirm>
                                )}
                              </Col>
                            </Row>
                            {u.table && srcTableCommentMap[u.table.toLowerCase()] && (
                              <div
                                style={{
                                  fontSize: 'var(--fs-xs)',
                                  color: 'var(--text-muted)',
                                  marginBottom: 5,
                                  lineHeight: 1.4,
                                }}
                              >
                                表说明：{srcTableCommentMap[u.table.toLowerCase()]}
                              </div>
                            )}
                            <div
                              style={{
                                display: 'flex',
                                alignItems: 'flex-start',
                                justifyContent: 'space-between',
                                gap: 6,
                                marginBottom: 6,
                              }}
                            >
                              <div style={{ flex: 1, minWidth: 0 }}>
                                <SqlClauseInput
                                  prefixLabel="WHERE"
                                  requireAlias={false}
                                  tables={
                                    u.table
                                      ? [
                                          {
                                            tableName: u.table,
                                            comment: srcTableCommentMap[u.table.toLowerCase()],
                                            roleLabel: `源表#${idx + 1}`,
                                            columns: tblCols.map((c) => ({
                                              name: c.name,
                                              comment: c.comment,
                                              nativeType: c.nativeType,
                                              primaryKey: c.primaryKey,
                                            })),
                                          },
                                        ]
                                      : []
                                  }
                                  value={u.whereClause || ''}
                                  placeholder="可选过滤条件，如 STATUS = '1' AND DEL_FLAG = '0'"
                                  onChange={(nextVal) =>
                                    updateDsl(
                                      (d) => {
                                        d.source.unionSources![idx].whereClause = nextVal;
                                        return d;
                                      },
                                      { groupKey: `unionWhere_${idx}` }
                                    )
                                  }
                                />
                              </div>
                              {tblCols.length > 0 && (
                                <span
                                  className="mono"
                                  style={{
                                    fontSize: 'var(--fs-xs)',
                                    color: 'var(--text-subtle)',
                                    whiteSpace: 'nowrap',
                                    flexShrink: 0,
                                    marginTop: 5,
                                  }}
                                >
                                  {tblCols.length}列
                                </span>
                              )}
                            </div>
                          </div>
                        );
                      })}

                      {/* Smart Alignment Summary & Launcher Card */}
                      <div
                        style={{
                          marginTop: 6,
                          padding: '9px 10px',
                          borderRadius: 7,
                          border: hasCountMismatch
                            ? '1px solid var(--status-red-border)'
                            : hasNameDiff
                              ? '1px solid var(--status-amber-border)'
                              : hasAlignedSchema
                                ? '1px solid var(--status-green-border)'
                                : '1px solid var(--border-default)',
                          background: hasCountMismatch
                            ? 'var(--status-red-soft)'
                            : hasNameDiff
                              ? 'var(--status-amber-soft)'
                              : hasAlignedSchema
                                ? 'var(--status-green-soft)'
                                : 'var(--bg-surface)',
                          display: 'flex',
                          flexDirection: 'column',
                          gap: 7,
                        }}
                      >
                        <div style={{ fontSize: 'var(--fs-xs)', lineHeight: 1.45 }}>
                          {validUnions.length < 2 ? (
                            <span style={{ color: 'var(--text-muted)' }}>
                              请至少选择 2 张源表后，点击打开智能字段对齐工作台。
                            </span>
                          ) : hasAlignedSchema ? (
                            <div style={{ color: 'var(--status-green-text)' }}>
                              <strong>已对齐 {unionCols.length} 个输出列</strong>
                              <span style={{ color: 'var(--text-secondary)', marginLeft: 6 }}>
                                {[
                                  nullPaddedRows > 0 ? `${nullPaddedRows} 列补 NULL` : null,
                                  constRows > 0 ? `${constRows} 常量列` : null,
                                  castRows > 0 ? `${castRows} 自动 CAST` : null,
                                ]
                                  .filter(Boolean)
                                  .join(' · ') || '各源表严格对齐'}
                              </span>
                            </div>
                          ) : hasCountMismatch ? (
                            <div style={{ color: 'var(--status-red-text)' }}>
                              <strong>检测到源表列数不一致（{colCounts.join(' vs ')}）</strong>
                              <div style={{ color: 'var(--text-secondary)', marginTop: 2 }}>
                                直接执行 UNION ALL 将报错，请打开工作台自动识别相似列并补齐缺列。
                              </div>
                            </div>
                          ) : hasNameDiff ? (
                            <div style={{ color: 'var(--status-amber-text)' }}>
                              <strong>检测到源表字段名存在差异</strong>
                              <div style={{ color: 'var(--text-secondary)', marginTop: 2 }}>
                                建议打开工作台按语义对齐字段，或添加来源标识列区分数据来源。
                              </div>
                            </div>
                          ) : (
                            <div style={{ color: 'var(--text-secondary)' }}>
                              当前各表结构一致（{colCounts[0] || 0} 列），也可打开工作台筛选目标所需列或添加来源标识列。
                            </div>
                          )}
                        </div>

                        <Button
                          size="small"
                          block
                          type={hasCountMismatch || hasNameDiff ? 'primary' : 'default'}
                          disabled={validUnions.length < 2}
                          icon={<GitMerge size={13} strokeWidth={2} style={{ verticalAlign: '-2px' }} />}
                          onClick={() => setUnionAlignOpen(true)}
                        >
                          {hasAlignedSchema
                            ? '打开字段对齐工作台（修改对齐）'
                            : hasCountMismatch || hasNameDiff
                              ? '智能识别并对齐字段'
                              : '打开字段对齐工作台'}
                        </Button>
                      </div>
                    </div>
                  );
                })()}

                {dsl.source.mode === 'CUSTOM_SQL' && (() => {
                  const handleDetectSqlColumns = async () => {
                    if (!dsl.source.customSql?.trim()) {
                      message.warning('请先输入只读 SELECT SQL');
                      return;
                    }
                    setDetectingSqlCols(true);
                    try {
                      const metas = await api.probeSqlColumns(project.id, dsl.source);
                      if (metas && metas.length > 0) {
                        commitSrcColumns(
                          metas.map((c) => ({
                            name: c.name,
                            comment: c.comment,
                            nativeType: c.nativeType,
                            canonicalType: c.canonicalType,
                            length: c.length,
                            precision: c.precision,
                            scale: c.scale,
                            nullable: c.nullable,
                            primaryKey: c.primaryKey,
                          })),
                          dsl.source
                        );
                        setCustomSqlError(null);
                        message.success(`已精准探测出 ${metas.length} 个 SQL 源列（含完整数据类型与长度）`);
                      } else {
                        const res = await api.previewSource(project.id, dsl.source, 1);
                        commitSrcColumns(
                          mergeSrcColumnsWithExisting(res.columns, srcColumnsRef.current),
                          dsl.source
                        );
                        setCustomSqlError(null);
                        message.success(`已从 SQL 自动识别出 ${res.columns.length} 个源端输出列`);
                      }
                    } catch (e: unknown) {
                      const errMsg = e instanceof Error ? e.message : '解析 SQL 源列失败';
                      setCustomSqlError({ title: '识别 SQL 源列失败', detail: errMsg });
                      message.error(errMsg);
                    } finally {
                      setDetectingSqlCols(false);
                    }
                  };
                  return (
                    <Space direction="vertical" style={{ width: '100%' }} size={8}>
                      <Suspense
                        fallback={
                          <div style={{ padding: 24, display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 8 }}>
                            <Spin size="small" />
                            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>加载 SQL 编辑器...</span>
                          </div>
                        }
                      >
                        <SqlCodeEditor
                          value={dsl.source.customSql || ''}
                          onChange={(nextSql) => {
                            if (customSqlError) setCustomSqlError(null);
                            updateDsl(
                              (d) => {
                                d.source.customSql = nextSql;
                                return d;
                              },
                              { groupKey: 'customSql' }
                            );
                          }}
                          placeholder="输入只读 SELECT SQL（支持多表 JOIN / UNION / GROUP BY / CTE 聚合，禁止含分号及写关键字）"
                          sourceTables={srcTables}
                          sourceColumns={srcColumns}
                          height="max(470px, calc(100vh - 430px))"
                          minHeight={470}
                          maxHeight={1200}
                          onDetectColumns={handleDetectSqlColumns}
                          detectingColumns={detectingSqlCols}
                          onPreviewSource={handlePreviewSource}
                          previewLoading={previewLoading}
                        />
                      </Suspense>
                      <Row gutter={8}>
                        <Col span={14}>
                          <Button
                            size="small"
                            block
                            loading={detectingSqlCols}
                            icon={<Sparkles size={13} strokeWidth={1.8} style={{ verticalAlign: '-2px' }} />}
                            onClick={() => void handleDetectSqlColumns()}
                          >
                            识别 SQL 源列
                          </Button>
                        </Col>
                        <Col span={10}>
                          <Button
                            size="small"
                            block
                            loading={previewLoading}
                            icon={<Eye size={13} strokeWidth={1.8} style={{ verticalAlign: '-2px' }} />}
                            onClick={() => void handlePreviewSource()}
                          >
                            预览数据
                          </Button>
                        </Col>
                      </Row>
                      {customSqlError && (
                        <Alert
                          type="error"
                          showIcon
                          closable
                          onClose={() => setCustomSqlError(null)}
                          message={
                            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                              <span style={{ fontWeight: 600, fontSize: 'var(--fs-xs)' }}>{customSqlError.title}</span>
                              <Button
                                size="small"
                                type="text"
                                style={{ height: 22, padding: '0 6px', fontSize: 'var(--fs-2xs)', color: 'var(--status-red-text)' }}
                                icon={<Copy size={11} strokeWidth={2} />}
                                onClick={() => {
                                  void copyTextToClipboard(customSqlError.detail).then((ok) => {
                                    if (ok) message.success('已复制错误诊断详情');
                                    else message.warning('复制失败，请手动选中复制');
                                  });
                                }}
                              >
                                复制详情
                              </Button>
                            </div>
                          }
                          description={
                            <div
                              className="mono"
                              style={{
                                whiteSpace: 'pre-wrap',
                                wordBreak: 'break-word',
                                maxHeight: 180,
                                overflowY: 'auto',
                                fontSize: 'var(--fs-2xs)',
                                lineHeight: 1.55,
                              }}
                            >
                              {customSqlError.detail}
                            </div>
                          }
                        />
                      )}
                    </Space>
                  );
                })()}

                <div
                  className="readonly-field-box"
                  style={{
                    display: 'flex',
                    alignItems: 'flex-start',
                    gap: 8,
                    padding: '8px 10px',
                    fontSize: 'var(--fs-xs)',
                    lineHeight: 1.55,
                  }}
                >
                  <Zap size={14} strokeWidth={1.9} color="var(--brand-primary)" style={{ flexShrink: 0, marginTop: 2 }} />
                  <span>
                    {dsl.source.mode === 'UNION' || dsl.source.mode === 'CUSTOM_SQL'
                      ? '当前模式自动采用单路顺序安全读取，无需手动设置并发参数。'
                      : '并发度与分段策略由系统按老表数据量自动调节（小表单线程直读，大表自动并发、封顶 8 路），无需手动配置。'}
                  </span>
                </div>
              </Space>
            </Card>

            {/* Collapsible Optional Advanced Settings (Filter / Dependencies / Context Vars / ID Map) */}
            <Card
              id="editor-panel-source-adv"
              size="small"
              style={{
                transition: 'box-shadow 0.25s ease',
                boxShadow:
                  flashingSection === 'editor-panel-source-adv'
                    ? '0 0 0 2px var(--brand-primary)'
                    : undefined,
              }}
              styles={{ body: { padding: showSourceAdvanced ? 12 : 0 } }}
              title={
                <div
                  role="button"
                  tabIndex={0}
                  onClick={() => setShowSourceAdvanced((v) => !v)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      setShowSourceAdvanced((v) => !v);
                    }
                  }}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    width: '100%',
                    minWidth: 0,
                    cursor: 'pointer',
                    userSelect: 'none',
                  }}
                >
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      gap: 6,
                      minWidth: 0,
                      flex: 1,
                      overflow: 'hidden',
                    }}
                  >
                    {showSourceAdvanced ? (
                      <ChevronDown size={14} strokeWidth={2} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                    ) : (
                      <ChevronRight size={14} strokeWidth={2} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                    )}
                    <span style={{ flexShrink: 0 }}>更多选填设置</span>
                    <span
                      title="数据过滤 / 依赖 / 高级变量"
                      style={{
                        fontSize: 'var(--fs-xs)',
                        fontWeight: 400,
                        color: 'var(--text-muted)',
                        minWidth: 0,
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                      }}
                    >
                      （数据过滤 / 依赖 / 高级变量）
                    </span>
                  </div>
                  {sourceAdvancedCount > 0 && (
                    <StatusPill tone="blue" mono style={{ flexShrink: 0 }}>
                      已配 {sourceAdvancedCount} 项
                    </StatusPill>
                  )}
                </div>
              }
            >
              {showSourceAdvanced && (
                <Space direction="vertical" style={{ width: '100%' }} size={12}>
                  {(dsl.source.mode === 'SINGLE' || dsl.source.mode === 'JOIN') && (() => {
                    const isJoinMode = dsl.source.mode === 'JOIN';
                    const whereTables: SqlClauseTableContext[] = [];
                    const baseAlias = (dsl.source.baseTable?.alias || 't0').trim();
                    const baseTbl = (dsl.source.baseTable?.table || '').trim();
                    if (baseTbl) {
                      const bPrefix = `${baseAlias.toLowerCase()}.`;
                      const baseCols = srcColumns
                        .filter((c) =>
                          isJoinMode ? c.name.toLowerCase().startsWith(bPrefix) : true
                        )
                        .map((c) => ({
                          name: c.name.includes('.') ? c.name.slice(c.name.indexOf('.') + 1) : c.name,
                          comment: c.comment,
                          nativeType: c.nativeType,
                          primaryKey: c.primaryKey,
                        }));
                      whereTables.push({
                        alias: isJoinMode ? baseAlias : undefined,
                        tableName: baseTbl,
                        comment: srcTableCommentMap[baseTbl.toLowerCase()],
                        roleLabel: '主表',
                        columns: baseCols,
                      });
                    }
                    if (isJoinMode) {
                      (dsl.source.joins || []).forEach((js, ji) => {
                        const ja = (js.alias || '').trim();
                        const jt = (js.table || '').trim();
                        if (!ja || !jt) return;
                        const jPrefix = `${ja.toLowerCase()}.`;
                        whereTables.push({
                          alias: ja,
                          tableName: jt,
                          comment: srcTableCommentMap[jt.toLowerCase()],
                          roleLabel: `关联表#${ji + 1}`,
                          columns: srcColumns
                            .filter((c) => c.name.toLowerCase().startsWith(jPrefix))
                            .map((c) => ({
                              name: c.name.slice(ja.length + 1),
                              comment: c.comment,
                              nativeType: c.nativeType,
                              primaryKey: c.primaryKey,
                            })),
                        });
                      });
                    }
                    return (
                      <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                        <div className="form-section-title" style={{ marginBottom: 6 }}>
                          数据过滤条件 (WHERE)
                        </div>
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                          支持多条件与字段补全，留空则迁移全表
                        </div>
                        <SqlClauseInput
                          prefixLabel="WHERE"
                          requireAlias={isJoinMode}
                          tables={whereTables}
                          value={dsl.source.whereClause || ''}
                          placeholder={
                            isJoinMode
                              ? `如 ${baseAlias}.STATUS = '1' AND ...（输入别名. 或列名自动补全）`
                              : "如 STATUS = '1' AND DEL_FLAG = '0'（输入列名或注释自动补全）"
                          }
                          onChange={(nextVal) =>
                            updateDsl(
                              (d) => {
                                d.source.whereClause = nextVal;
                                return d;
                              },
                              { groupKey: 'sourceWhere' }
                            )
                          }
                        />
                      </div>
                    );
                  })()}

                  {(dsl.source.mode === 'SINGLE' || dsl.source.mode === 'JOIN') && (
                    <div
                      className="form-section-group"
                      style={{
                        padding: '10px 12px',
                        marginBottom: 0,
                      }}
                    >
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: dsl.source.incremental?.enabled ? 8 : 0 }}>
                        <Space size={5}>
                          <div className="form-section-title" style={{ marginBottom: 0 }}>
                            增量水位线同步
                          </div>
                          <Popover
                            trigger={['hover', 'click']}
                            placement="rightTop"
                            title={
                              <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 600 }}>
                                什么是「增量水位线同步」？
                              </span>
                            }
                            content={
                              <div
                                style={{
                                  width: 340,
                                  fontSize: 'var(--fs-xs)',
                                  lineHeight: 1.65,
                                  color: 'var(--text-secondary)',
                                  display: 'flex',
                                  flexDirection: 'column',
                                  gap: 8,
                                }}
                              >
                                <div>
                                  <strong style={{ color: 'var(--text-primary)' }}>一句话说明：</strong>
                                  用于<strong>「只同步上次之后新增/修改的数据」</strong>，避免重复迁移整张大表。
                                  <span style={{ color: 'var(--text-muted)' }}>
                                    （普通一次性全量迁表保持关闭即可）
                                  </span>
                                </div>
                                <div>
                                  <strong style={{ color: 'var(--text-primary)' }}>典型场景：</strong>
                                  大表提前几天跑完历史全量后，正式割接停机前再跑一次，几秒钟即可把期间新增或改动的记录追平。
                                </div>
                                <div
                                  style={{
                                    padding: '6px 8px',
                                    borderRadius: 6,
                                    background: 'var(--bg-canvas)',
                                    border: '1px solid var(--border-default)',
                                  }}
                                >
                                  <div style={{ fontWeight: 600, color: 'var(--text-primary)', marginBottom: 3 }}>
                                    工作原理（3 步）：
                                  </div>
                                  <div>
                                    1. 选一个会随新增/修改不断增大的列（如 <span className="code-inline">UPDATE_TIME</span> 或自增 <span className="code-inline">ID</span>）；
                                  </div>
                                  <div>
                                    2. 每次跑完后，系统自动记住该列读到的最大值（即「当前水位」）；
                                  </div>
                                  <div>
                                    3. 下次再执行时，自动只拉取 <strong>大于上次水位</strong> 的记录。
                                  </div>
                                </div>
                                <div style={{ color: 'var(--text-muted)' }}>
                                  💡 若按更新时间增量（含旧记录更新），建议目标表写入方式配合选「主键冲突覆盖 (UPSERT)」；如需重跑全量，点「重置水位线」即可。
                                </div>
                              </div>
                            }
                          >
                            <button
                              type="button"
                              aria-label="查看增量水位线同步说明"
                              style={{
                                border: 'none',
                                background: 'transparent',
                                padding: 0,
                                display: 'inline-flex',
                                alignItems: 'center',
                                color: 'var(--text-muted)',
                                cursor: 'pointer',
                                lineHeight: 1,
                              }}
                            >
                              <HelpCircle size={13} strokeWidth={1.9} />
                            </button>
                          </Popover>
                          <StatusPill tone={dsl.source.incremental?.enabled ? 'blue' : 'neutral'}>
                            {dsl.source.incremental?.enabled ? '已开启增量' : '全量模式'}
                          </StatusPill>
                        </Space>
                        <Switch
                          size="small"
                          checked={!!dsl.source.incremental?.enabled}
                          onChange={(checked) => {
                            updateDsl((d) => {
                              d.source.incremental = {
                                enabled: checked,
                                watermarkColumn: d.source.incremental?.watermarkColumn || '',
                                watermarkType: d.source.incremental?.watermarkType || 'TIMESTAMP',
                                initialValue: d.source.incremental?.initialValue || '',
                              };
                              return d;
                            });
                            if (checked && project && job) {
                              api.listWatermarks(project.id).then((list) => {
                                const hit = list.find((w) => w.jobId === job.id);
                                setJobWatermark(hit || null);
                              }).catch(() => {});
                            }
                          }}
                        />
                      </div>

                      {dsl.source.incremental?.enabled && (
                        <Space direction="vertical" style={{ width: '100%' }} size={8}>
                          <Row gutter={8}>
                            <Col span={14}>
                              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 3 }}>
                                水位线列（如 UPDATE_TIME / ID）
                              </div>
                              <Select
                                size="small"
                                showSearch
                                allowClear
                                style={{ width: '100%' }}
                                placeholder="选择单调递增时间或数值列"
                                value={dsl.source.incremental.watermarkColumn || undefined}
                                options={srcColumns.map((c) => ({
                                  value: c.name.includes('.') ? c.name.slice(c.name.indexOf('.') + 1) : c.name,
                                  label: c.name,
                                }))}
                                onChange={(val) =>
                                  updateDsl((d) => {
                                    d.source.incremental = {
                                      ...(d.source.incremental || { enabled: true }),
                                      enabled: true,
                                      watermarkColumn: val || '',
                                    };
                                    return d;
                                  })
                                }
                              />
                            </Col>
                            <Col span={10}>
                              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 3 }}>
                                水位线类型
                              </div>
                              <Select
                                size="small"
                                style={{ width: '100%' }}
                                value={dsl.source.incremental.watermarkType || 'TIMESTAMP'}
                                options={[
                                  { value: 'TIMESTAMP', label: '时间 (TIMESTAMP)' },
                                  { value: 'NUMBER', label: '数值 (NUMBER)' },
                                  { value: 'STRING', label: '字符串 (STRING)' },
                                ]}
                                onChange={(val) =>
                                  updateDsl((d) => {
                                    d.source.incremental = {
                                      ...(d.source.incremental || { enabled: true }),
                                      enabled: true,
                                      watermarkType: val,
                                    };
                                    return d;
                                  })
                                }
                              />
                            </Col>
                          </Row>
                          <div>
                            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 3 }}>
                              初始水位值（选填，留空则首次拉全量并自动记录最大水位）
                            </div>
                            <Input
                              size="small"
                              className="mono"
                              placeholder="如 2026-01-01 00:00:00 或 10000"
                              value={dsl.source.incremental.initialValue || ''}
                              onChange={(e) =>
                                updateDsl((d) => {
                                  d.source.incremental = {
                                    ...(d.source.incremental || { enabled: true }),
                                    enabled: true,
                                    initialValue: e.target.value,
                                  };
                                  return d;
                                })
                              }
                            />
                          </div>
                          {jobWatermark && (
                            <div
                              className="readonly-field-box"
                              style={{
                                display: 'flex',
                                justifyContent: 'space-between',
                                alignItems: 'center',
                                gap: 6,
                                padding: '5px 8px',
                                fontSize: 'var(--fs-xs)',
                              }}
                            >
                              <span className="mono" style={{ color: 'var(--text-secondary)' }}>
                                当前水位: <b>{jobWatermark.watermarkVal}</b>
                              </span>
                              <Popconfirm
                                title="确认重置增量水位线？"
                                description="重置后下次执行将重新全量同步（或从上方初始水位值重新开始）。"
                                okText="确认重置"
                                okButtonProps={{ danger: true }}
                                cancelText="取消"
                                onConfirm={async () => {
                                  if (!project || !job) return;
                                  try {
                                    await api.resetWatermark(project.id, job.id);
                                    setJobWatermark(null);
                                    message.success('已重置增量水位线，下次将重新同步');
                                  } catch (e: unknown) {
                                    message.error(e instanceof Error ? e.message : '重置水位线失败');
                                  }
                                }}
                              >
                                <Button
                                  size="small"
                                  type="link"
                                  danger
                                  style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                                >
                                  重置水位线
                                </Button>
                              </Popconfirm>
                            </div>
                          )}
                        </Space>
                      )}
                    </div>
                  )}

                  {allJobs.length > 1 && (
                    <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                      <div className="form-section-title" style={{ marginBottom: 6 }}>
                        前置依赖任务
                      </div>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                        等所选任务跑完后再执行本任务
                      </div>
                      <Select
                        size="small"
                        mode="multiple"
                        allowClear
                        placeholder="留空则无先后依赖"
                        style={{ width: '100%' }}
                        value={dsl.dependsOn}
                        options={allJobs
                          .filter((j) => j.jobCode !== job.jobCode)
                          .map((j) => ({ value: j.jobCode, label: j.jobName }))}
                        onChange={(v) =>
                          updateDsl((d) => {
                            d.dependsOn = v;
                            return d;
                          })
                        }
                      />
                    </div>
                  )}

                  <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6, gap: 6, flexWrap: 'wrap' }}>
                      <div style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                        <div className="form-section-title" style={{ marginBottom: 0 }}>
                          公共临时变量
                        </div>
                        {dsl.contextVars.length > 0 && (
                          <StatusPill tone="neutral" mono>
                            {dsl.contextVars.length}
                          </StatusPill>
                        )}
                        <ContextVarGuideModalTrigger
                          primaryTargetTable={dsl.targets[0]?.table}
                          targetSchema={project?.targetSchema}
                          sourceSchema={project?.sourceSchema}
                          sourceMode={dsl.source?.mode}
                          baseAlias={dsl.source?.baseTable?.alias}
                          onApplyTemplate={(varName, expr, usageExample) => {
                            updateDsl((d) => {
                              const existingIdx = d.contextVars.findIndex((x) => x.name === varName);
                              if (existingIdx >= 0) {
                                d.contextVars[existingIdx].expr = expr;
                              } else {
                                d.contextVars.push({ name: varName, expr });
                              }
                              return d;
                            });
                            message.success(`已添加变量 $ctx.${varName}（${usageExample}）`);
                          }}
                        />
                      </div>
                      <Space size={8}>
                        <Tooltip
                          title={
                            tableSeqEnabled
                              ? '已启用新库业务序列表，点击查看/修改配置与可用序列编码'
                              : '配置新库公共序列表（支持前缀列与编码位数列自动补零），迁完自动回写'
                          }
                        >
                          <Button
                            size="small"
                            type="link"
                            style={{
                              padding: 0,
                              color: tableSeqEnabled ? 'var(--status-green-text, #047857)' : undefined,
                            }}
                            icon={<Hash size={12} strokeWidth={2} style={{ verticalAlign: '-1px' }} />}
                            onClick={() => setTableSeqOpen(true)}
                          >
                            {tableSeqEnabled ? '业务序列表(已启用)' : '配置业务序列表'}
                          </Button>
                        </Tooltip>
                        <Button
                          size="small"
                          type="link"
                          style={{ padding: 0 }}
                          icon={<Plus size={12} strokeWidth={2} style={{ verticalAlign: '-1px' }} />}
                          onClick={() =>
                            updateDsl((d) => {
                              const tbl = d.targets[0]?.table || '目标表名';
                              d.contextVars.push({ name: 'newId', expr: `seqNext('${tbl}')` });
                              return d;
                            })
                          }
                        >
                          添加变量
                        </Button>
                      </Space>
                    </div>
                    {dsl.contextVars.length === 0 ? (
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                        常规的查表、主外键、序列表直接点来源列配置即可，无需在此填写
                      </div>
                    ) : (() => {
                      const classifiedVars = classifiedContextVars;
                      const managedVars = classifiedVars.filter((v) => v.category !== 'CUSTOM');
                      const visibleEditIndices = new Set<number>(
                        (managedCtxEditMode ? classifiedVars : classifiedVars.filter((v) => v.category === 'CUSTOM')).map((v) => v.index)
                      );
                      return (
                        <div>
                          {managedVars.length > 0 && (
                            <div className="ctx-managed-summary">
                              <div
                                className="ctx-managed-summary-head"
                                role="button"
                                tabIndex={0}
                                onClick={() => setManagedCtxExpanded((prev) => !prev)}
                                onKeyDown={(e) => {
                                  if (e.key === 'Enter' || e.key === ' ') {
                                    e.preventDefault();
                                    setManagedCtxExpanded((prev) => !prev);
                                  }
                                }}
                              >
                                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                                  {managedCtxExpanded ? <ChevronDown size={13} /> : <ChevronRight size={13} />}
                                  <Sparkles size={12} strokeWidth={2} />
                                  <span>系统自动生成的共享变量 ({managedVars.length})</span>
                                </span>
                                <Button
                                  size="small"
                                  type="link"
                                  style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-2xs)' }}
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    setManagedCtxEditMode((prev) => !prev);
                                    if (!managedCtxEditMode) setManagedCtxExpanded(true);
                                  }}
                                >
                                  {managedCtxEditMode ? '收起编辑' : '手动编辑'}
                                </Button>
                              </div>
                              {managedCtxExpanded && !managedCtxEditMode && (
                                <div>
                                  {managedVars.map((mv) => (
                                    <div key={mv.index} className="ctx-managed-item">
                                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                                        <span className="code-inline">$ctx.{mv.name}</span>
                                        <span style={{ color: 'var(--text-muted)' }}>{mv.summary}</span>
                                      </div>
                                      {mv.consumers.length > 0 && (
                                        <div style={{ marginTop: 3, fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                                          引用：<span className="mono">{mv.consumers.join('、')}</span>
                                        </div>
                                      )}
                                      <div className="mono" style={{ marginTop: 3, fontSize: 'var(--fs-2xs)', color: 'var(--text-secondary)', wordBreak: 'break-all' }}>
                                        {mv.expr}
                                      </div>
                                    </div>
                                  ))}
                                </div>
                              )}
                            </div>
                          )}
                          <div className="ctx-var-list">
                            {dsl.contextVars.map((cv, idx) => {
                              if (!visibleEditIndices.has(idx)) return null;
                        const trimmedName = (cv.name || '').trim();
                        let nameError: string | null = null;
                        if (!trimmedName) {
                          nameError = '变量名不能为空';
                        } else if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(trimmedName)) {
                          nameError = `变量名「${trimmedName}」不合法（仅支持字母、数字、下划线且不能以数字开头）`;
                        } else {
                          const isDup = dsl.contextVars.some(
                            (other, oIdx) => oIdx !== idx && (other.name || '').trim().toLowerCase() === trimmedName.toLowerCase()
                          );
                          if (isDup) {
                            nameError = `变量名「$ctx.${trimmedName}」重复，请修改为唯一名称`;
                          }
                        }

                        const exprTrimmed = (cv.expr || '').trim();
                        const exprVal = exprTrimmed ? exprValidations[`ctx:${idx}`] : undefined;
                        const rowErrors: string[] = [];
                        const rowWarnings: string[] = [];
                        if (nameError) rowErrors.push(nameError);
                        if (!exprTrimmed) {
                          rowErrors.push('计算公式不能为空');
                        } else if (exprVal) {
                          if (exprVal.severity === 'error') {
                            rowErrors.push(exprVal.message);
                          } else if (exprVal.severity === 'warning') {
                            rowWarnings.push(exprVal.message);
                          }
                        }

                        return (
                          <div key={idx} className={`ctx-var-row-item${rowErrors.length > 0 ? ' has-error' : ''}`}>
                            <div className="ctx-var-card-head">
                              <Input
                                size="small"
                                className="mono ctx-var-name-input"
                                prefix="$ctx."
                                placeholder="变量名，如 newId"
                                status={nameError ? 'error' : undefined}
                                value={cv.name}
                                onChange={(e) =>
                                  updateDsl(
                                    (d) => {
                                      d.contextVars[idx].name = e.target.value;
                                      return d;
                                    },
                                    { groupKey: `ctxName_${idx}` }
                                  )
                                }
                              />
                              <div className="ctx-var-card-actions">
                                <span className="ctx-var-index-badge mono" title={`公共临时变量 #${idx + 1}`}>
                                  #{idx + 1}
                                </span>
                                <Popconfirm
                                  title={`确认删除公共临时变量「${cv.name ? `$ctx.${cv.name}` : `#${idx + 1}`}」？`}
                                  description="若字段映射或写入条件仍引用此变量，删除后会导致校验报错（可按 Ctrl+Z 撤销）。"
                                  okText="确认删除"
                                  cancelText="取消"
                                  okButtonProps={{ danger: true }}
                                  placement="topRight"
                                  onConfirm={() => {
                                    updateDsl((d) => {
                                      d.contextVars.splice(idx, 1);
                                      return d;
                                    });
                                    setExprValidations((prev) => {
                                      const next: Record<string, ExprValidationEntry> = {};
                                      Object.entries(prev).forEach(([k, v]) => {
                                        if (!k.startsWith('ctx:')) {
                                          next[k] = v;
                                        } else {
                                          const cIdx = Number(k.slice(4));
                                          if (cIdx < idx) {
                                            next[k] = v;
                                          } else if (cIdx > idx) {
                                            next[`ctx:${cIdx - 1}`] = {
                                              ...v,
                                              scopeLabel: `公共临时变量 #${cIdx}`,
                                              location: { area: 'source_advanced', field: 'contextVars', index: cIdx - 1 },
                                            };
                                          }
                                        }
                                      });
                                      return next;
                                    });
                                  }}
                                >
                                  <Tooltip title="删除变量" placement="bottom">
                                    <Button
                                      size="small"
                                      danger
                                      type="text"
                                      className="ctx-var-delete-btn"
                                      aria-label={`删除变量 ${cv.name || idx + 1}`}
                                      icon={<Trash2 size={13} strokeWidth={1.8} />}
                                    />
                                  </Tooltip>
                                </Popconfirm>
                              </div>
                            </div>
                            <div className="ctx-var-card-expr">
                              <Suspense fallback={<Input size="small" disabled placeholder="加载表达式编辑器..." />}>
                                <ExpressionEditor
                                  value={cv.expr}
                                  contextData={ctxVarExprContextDataList[idx] || sourceExprContextData}
                                  sampleRows={exprSampleRowsMemo}
                                  projectId={project?.id}
                                  allowClear
                                  showInlineMessage={false}
                                  placeholder="计算公式，如 tableSeq('BIZ_ORDER')、seqNext('目标表名')、targetRow('SELECT ...') 或 sourceRow('SELECT ...')"
                                  onValidationChange={(rep) =>
                                    handleReportExprValidation(
                                      `ctx:${idx}`,
                                      {
                                        scopeLabel: `公共临时变量 #${idx + 1}`,
                                        title: `变量「$ctx.${cv.name || idx + 1}」表达式校验异常`,
                                        location: { area: 'source_advanced', field: 'contextVars', index: idx },
                                      },
                                      rep
                                    )
                                  }
                                  onChange={(val) =>
                                    updateDsl(
                                      (d) => {
                                        d.contextVars[idx].expr = val;
                                        return d;
                                      },
                                      { groupKey: `ctxExpr_${idx}` }
                                    )
                                  }
                                />
                              </Suspense>
                            </div>
                            {(rowErrors.length > 0 || rowWarnings.length > 0) && (
                              <div className="ctx-var-card-msgs">
                                {rowErrors.length > 0 && (
                                  <div className="ctx-var-row-msg is-error">
                                    <AlertCircle size={12} strokeWidth={2} />
                                    <span>{rowErrors.join('；')}</span>
                                  </div>
                                )}
                                {rowWarnings.length > 0 && (
                                  <div className="ctx-var-row-msg is-warning">
                                    <AlertTriangle size={12} strokeWidth={2} />
                                    <span>{rowWarnings.join('；')}</span>
                                  </div>
                                )}
                              </div>
                            )}
                          </div>
                        );
                      })}
                          </div>
                        </div>
                      );
                    })()}
                  </div>

                  <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6, marginBottom: dsl.idMappingOutput?.enabled ? 8 : 0 }}>
                      <Space size={6}>
                        <div className="form-section-title" style={{ marginBottom: 0 }}>
                          记录跨任务键值对照
                        </div>
                        <Popover
                        trigger={['hover', 'click']}
                        placement="rightTop"
                        title={
                          <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 600 }}>
                            什么是「记录跨任务键值对照」？
                          </span>
                        }
                        content={
                          <div
                            style={{
                              width: 390,
                              fontSize: 'var(--fs-xs)',
                              lineHeight: 1.65,
                              color: 'var(--text-secondary)',
                              display: 'flex',
                              flexDirection: 'column',
                              gap: 8,
                            }}
                          >
                            <div>
                              <strong style={{ color: 'var(--text-primary)' }}>一句话说明：</strong>
                              底层是持久化落盘的<strong>「老键 → 新值」一对一映射表</strong>（支持千万级记录毫秒级反查）。<strong>不限于物理主键</strong>——只要是能唯一标识一条记录的字段（老主键、业务编码如 <span className="code-inline">CUST_NO</span>、甚至多列组合键 <span className="code-inline">concat(ORG, &apos;#&apos;, NO)</span>），都可以映射到新主表 ID 或任意目标值，供后续从属表免查库直接反查。
                            </div>
                            <div>
                              <strong style={{ color: 'var(--text-primary)' }}>常见场景：</strong>
                              <div>
                                ① <strong>新旧主键换算</strong>：主表用 <span className="code-inline">seqNext()</span> / 雪花 ID 生成新主键，子表把老外键自动换算为新主键；
                              </div>
                              <div>
                                ② <strong>按关联字段反查主表 ID</strong>：主表迁完后记录 <span className="code-inline">老业务唯一码 → 新主表 ID</span>，后续从属表直接拿关联字段通过 <span className="code-inline">idLookup()</span> 取到主表 ID。
                              </div>
                            </div>
                            <div
                              style={{
                                padding: '6px 8px',
                                borderRadius: 6,
                                background: 'var(--bg-canvas)',
                                border: '1px solid var(--border-default)',
                              }}
                            >
                              <div style={{ fontWeight: 600, color: 'var(--text-primary)', marginBottom: 3 }}>
                                使用步骤（3 步）：
                              </div>
                              <div>
                                1. 在<strong>本主表任务</strong>开启此开关，填好分组名（如 <span className="code-inline">CUST_ID_MAP</span>）、老键/查值键（如 <span className="code-inline">ID</span> 或 <span className="code-inline">trim(CUST_NO)</span>）与新值/返回值（如 <span className="code-inline">$ctx.newUid</span>）；
                              </div>
                              <div>
                                2. 在<strong>从属表任务</strong>的「前置依赖任务」中勾选本主表，确保主表先跑完；
                              </div>
                              <div>
                                3. 在<strong>从属表目标列</strong>选「自定义公式」，填写 <span className="code-inline">idLookup(&apos;CUST_ID_MAP&apos;, 关联字段)</span> 即可毫秒级取到主表新值。
                              </div>
                            </div>
                            <div style={{ color: 'var(--text-muted)' }}>
                              💡 同分组下老键需一对一唯一（重复则后者覆盖前者）；若源列有定长空格建议两侧均包 <span className="code-inline">trim(...)</span>。同一任务内 1:N 拆表直接复用上方「公共临时变量」<span className="code-inline">$ctx.newId</span> 即可。
                            </div>
                          </div>
                        }
                      >
                        <button
                          type="button"
                          aria-label="查看记录跨任务键值对照说明"
                          style={{
                            border: 'none',
                            background: 'transparent',
                            padding: 0,
                            display: 'inline-flex',
                            alignItems: 'center',
                            color: 'var(--text-muted)',
                            cursor: 'pointer',
                            lineHeight: 1,
                          }}
                        >
                          <HelpCircle size={13} strokeWidth={1.9} />
                        </button>
                      </Popover>
                      </Space>
                      <Switch
                        size="small"
                        checked={!!dsl.idMappingOutput?.enabled}
                        onChange={(checked) =>
                          updateDsl((d) => {
                            d.idMappingOutput = d.idMappingOutput || {
                              enabled: checked,
                              domain: 'ENTITY_ID_MAP',
                              oldKeyExpr: '',
                              newKeyExpr: '$ctx.newUid',
                            };
                            d.idMappingOutput.enabled = checked;
                            return d;
                          })
                        }
                      />
                    </div>
                    {dsl.idMappingOutput?.enabled && (
                      <Space direction="vertical" style={{ width: '100%' }} size={6}>
                        <Input
                          size="small"
                          className="mono"
                          addonBefore="分组名"
                          value={dsl.idMappingOutput.domain}
                          onChange={(e) =>
                            updateDsl(
                              (d) => {
                                d.idMappingOutput!.domain = e.target.value;
                                return d;
                              },
                              { groupKey: 'idMapDomain' }
                            )
                          }
                        />
                        <Row gutter={[6, 6]}>
                          <Col span={24}>
                            <Suspense fallback={<Input size="small" addonBefore="老键(查值键)" disabled placeholder="加载表达式编辑器..." />}>
                              <ExpressionEditor
                                addonBefore="老键(查值键)"
                                value={dsl.idMappingOutput.oldKeyExpr}
                                contextData={sourceExprContextData}
                                projectId={project?.id}
                                sampleRows={exprSampleRowsMemo}
                                showInlineMessage
                                placeholder="任意一对一唯一字段或组合键，如 ID、trim(CUST_NO) 或 concat(ORG, '#', NO)"
                                onValidationChange={(rep) =>
                                  handleReportExprValidation(
                                    'idmap:old',
                                    {
                                      scopeLabel: '跨任务键值对照',
                                      title: '「老键(查值键)」表达式校验异常',
                                      location: { area: 'source_advanced', field: 'idMappingOutput' },
                                    },
                                    rep
                                  )
                                }
                                onChange={(val) =>
                                  updateDsl(
                                    (d) => {
                                      d.idMappingOutput!.oldKeyExpr = val;
                                      return d;
                                    },
                                    { groupKey: 'idMapOld' }
                                  )
                                }
                              />
                            </Suspense>
                          </Col>
                          <Col span={24}>
                            <Suspense fallback={<Input size="small" addonBefore="新值(返回值)" disabled placeholder="加载表达式编辑器..." />}>
                              <ExpressionEditor
                                addonBefore="新值(返回值)"
                                value={dsl.idMappingOutput.newKeyExpr}
                                contextData={sourceExprContextData}
                                projectId={project?.id}
                                sampleRows={exprSampleRowsMemo}
                                showInlineMessage
                                placeholder="供下游反查的新 ID 或目标值，如 $ctx.newUid"
                                onValidationChange={(rep) =>
                                  handleReportExprValidation(
                                    'idmap:new',
                                    {
                                      scopeLabel: '跨任务键值对照',
                                      title: '「新值(返回值)」表达式校验异常',
                                      location: { area: 'source_advanced', field: 'idMappingOutput' },
                                    },
                                    rep
                                  )
                                }
                                onChange={(val) =>
                                  updateDsl(
                                    (d) => {
                                      d.idMappingOutput!.newKeyExpr = val;
                                      return d;
                                    },
                                    { groupKey: 'idMapNew' }
                                  )
                                }
                              />
                            </Suspense>
                          </Col>
                        </Row>
                      </Space>
                    )}
                  </div>

                  {/* Task-level Runtime Policy & Custom Split Column */}
                  <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                    <div className="form-section-title" style={{ marginBottom: 8 }}>
                      单表容错与分片策略（默认按数据量自动）
                    </div>
                    {(() => {
                      const srcMode = (dsl.source.mode || 'SINGLE').toUpperCase();
                      const isSingleStream = srcMode === 'UNION' || srcMode === 'CUSTOM_SQL';
                      const baseTblName = dsl.source.baseTable?.table || '';
                      const matchedSrcMeta = baseTblName
                        ? srcTables.find((t) => t.tableName.toLowerCase() === baseTblName.toLowerCase())
                        : undefined;
                      const estRows =
                        typeof matchedSrcMeta?.estimatedRows === 'number' ? matchedSrcMeta.estimatedRows : null;
                      const recShards = isSingleStream
                        ? 1
                        : recommendAutoShardCount(estRows, engineMaxAutoShards);
                      const configuredShardCount = dsl.source.splitConfig?.shardCount ?? 0;
                      const configuredParallel = dsl.runtimePolicy?.parallelShards ?? 0;
                      const isAutoShard = !isSingleStream && configuredShardCount <= 0;
                      const legacyParallelCapped =
                        isAutoShard && configuredParallel > 0 && configuredParallel < recShards;

                      return (
                        <Row gutter={[8, 8]}>
                          <Col span={24}>
                            <div
                              style={{
                                display: 'flex',
                                alignItems: 'center',
                                justifyContent: 'space-between',
                                gap: 6,
                                marginBottom: 4,
                              }}
                            >
                              <Tooltip
                                title={`默认按源表实时行数自动计算分片数（<1万→1 / 1~5万→2 / 5~20万→4 / 20~100万→8 / 100~500万→12 / ≥500万→16，受全局引擎上限 ${engineMaxAutoShards} 保护），运行前实时决策。`}
                              >
                                <span
                                  style={{
                                    fontSize: 'var(--fs-2xs)',
                                    color: 'var(--text-muted)',
                                    cursor: 'help',
                                  }}
                                >
                                  分片并发策略
                                </span>
                              </Tooltip>
                              {isSingleStream ? (
                                <StatusPill tone="neutral" mono>
                                  单流固定 1 分片
                                </StatusPill>
                              ) : (
                                <Segmented
                                  size="small"
                                  value={isAutoShard ? 'auto' : 'manual'}
                                  options={[
                                    { value: 'auto', label: '按数据量自动' },
                                    { value: 'manual', label: '手动指定' },
                                  ]}
                                  onChange={(modeVal) => {
                                    updateDsl((d) => {
                                      const prevSc = d.source.splitConfig || { strategy: 'AUTO', shardCount: 0 };
                                      if (modeVal === 'auto') {
                                        d.source.splitConfig = {
                                          ...prevSc,
                                          strategy: prevSc.strategy === 'SINGLE_STREAM' ? 'AUTO' : prevSc.strategy || 'AUTO',
                                          shardCount: 0,
                                        };
                                        d.runtimePolicy = {
                                          ...(d.runtimePolicy || {}),
                                          parallelShards: 0,
                                        };
                                      } else {
                                        const seed = Math.max(1, recShards);
                                        d.source.splitConfig = {
                                          ...prevSc,
                                          strategy: prevSc.strategy === 'SINGLE_STREAM' ? 'AUTO' : prevSc.strategy || 'AUTO',
                                          shardCount: seed,
                                        };
                                        d.runtimePolicy = {
                                          ...(d.runtimePolicy || {}),
                                          parallelShards: seed,
                                        };
                                      }
                                      return d;
                                    });
                                  }}
                                />
                              )}
                            </div>

                            {!isSingleStream && isAutoShard ? (
                              <div
                                style={{
                                  display: 'flex',
                                  alignItems: 'center',
                                  justifyContent: 'space-between',
                                  flexWrap: 'wrap',
                                  gap: 6,
                                  padding: '6px 8px',
                                  borderRadius: 6,
                                  background: 'var(--brand-soft)',
                                  border: '1px solid var(--brand-border)',
                                  fontSize: 'var(--fs-2xs)',
                                  color: 'var(--brand-text)',
                                }}
                              >
                                <span className="mono">
                                  {estRows != null
                                    ? `约 ${estRows.toLocaleString()} 行 → 自动 ${recShards} 分片（上限 ${engineMaxAutoShards}）`
                                    : `运行时按实时行数自动分片（1~${engineMaxAutoShards}）`}
                                </span>
                                {legacyParallelCapped && (
                                  <button
                                    type="button"
                                    onClick={() =>
                                      updateDsl((d) => {
                                        d.runtimePolicy = { ...(d.runtimePolicy || {}), parallelShards: 0 };
                                        return d;
                                      })
                                    }
                                    style={{
                                      border: 'none',
                                      background: 'transparent',
                                      color: 'var(--status-amber-text)',
                                      fontSize: 'var(--fs-2xs)',
                                      cursor: 'pointer',
                                      padding: 0,
                                      textDecoration: 'underline',
                                    }}
                                  >
                                    解除旧并发上限({configuredParallel})
                                  </button>
                                )}
                              </div>
                            ) : !isSingleStream ? (
                              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                <InputNumber
                                  size="small"
                                  className="mono"
                                  min={1}
                                  max={32}
                                  step={1}
                                  style={{ width: 92 }}
                                  value={configuredShardCount}
                                  onChange={(v) => {
                                    const n = Math.max(1, Math.min(32, Math.round(Number(v) || 1)));
                                    updateDsl((d) => {
                                      d.source.splitConfig = {
                                        ...(d.source.splitConfig || { strategy: 'AUTO', shardCount: n }),
                                        shardCount: n,
                                      };
                                      d.runtimePolicy = {
                                        ...(d.runtimePolicy || {}),
                                        parallelShards: n,
                                      };
                                      return d;
                                    });
                                  }}
                                />
                                <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                                  {estRows != null
                                    ? `当前约 ${estRows.toLocaleString()} 行，推荐自动 ${recShards} 分片`
                                    : `全局自动上限 ${engineMaxAutoShards} 分片`}
                                </span>
                              </div>
                            ) : null}
                          </Col>
                          <Col span={12}>
                            <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginBottom: 3 }}>
                              最大脏数据行数
                            </div>
                            <InputNumber
                              size="small"
                              className="mono"
                              min={0}
                              max={1000000}
                              step={1000}
                              style={{ width: '100%' }}
                              value={dsl.runtimePolicy?.maxDirtyRows ?? 10000}
                              onChange={(v) =>
                                updateDsl((d) => {
                                  d.runtimePolicy = { ...(d.runtimePolicy || {}), maxDirtyRows: Number(v) ?? 10000 };
                                  return d;
                                })
                              }
                            />
                          </Col>
                          <Col span={12}>
                            <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginBottom: 3 }}>
                              最大脏数据比例 (%)
                            </div>
                            <InputNumber
                              size="small"
                              className="mono"
                              min={0}
                              max={100}
                              step={1}
                              style={{ width: '100%' }}
                              value={Math.round(((dsl.runtimePolicy?.maxDirtyRatio ?? 0.05) * 100) * 10) / 10}
                              onChange={(v) =>
                                updateDsl((d) => {
                                  d.runtimePolicy = {
                                    ...(d.runtimePolicy || {}),
                                    maxDirtyRatio: Math.max(0, Math.min(1, (Number(v) || 0) / 100)),
                                  };
                                  return d;
                                })
                              }
                            />
                          </Col>
                          <Col span={14}>
                            <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginBottom: 3 }}>
                              自定义分片列（留空自动探测）
                            </div>
                            <Select
                              size="small"
                              showSearch
                              allowClear
                              style={{ width: '100%' }}
                              placeholder="自动选择主键/数值列分片"
                              value={dsl.source.splitConfig?.splitColumn || undefined}
                              options={srcColumns.map((c) => {
                                const bare = c.name.includes('.') ? c.name.slice(c.name.indexOf('.') + 1) : c.name;
                                return { value: bare, label: c.comment ? `${bare} (${c.comment})` : bare };
                              })}
                              onChange={(v) =>
                                updateDsl((d) => {
                                  d.source.splitConfig = {
                                    ...(d.source.splitConfig || { strategy: 'AUTO', shardCount: 0 }),
                                    splitColumn: v || undefined,
                                  };
                                  return d;
                                })
                              }
                            />
                          </Col>
                          <Col span={10} style={{ display: 'flex', flexDirection: 'column', justifyContent: 'flex-end' }}>
                            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', height: 24 }}>
                              <Tooltip title="自动过滤字符串中的 \\u0000 空字节，防止 PostgreSQL / openGauss UTF-8 写入报错">
                                <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-secondary)', cursor: 'help' }}>
                                  自动剔除 NUL 字节
                                </span>
                              </Tooltip>
                              <Switch
                                size="small"
                                checked={dsl.runtimePolicy?.stripNul !== false}
                                onChange={(checked) =>
                                  updateDsl((d) => {
                                    d.runtimePolicy = { ...(d.runtimePolicy || {}), stripNul: checked };
                                    return d;
                                  })
                                }
                              />
                            </div>
                          </Col>
                        </Row>
                      );
                    })()}
                  </div>
                </Space>
              )}
            </Card>
          </div>
          )}

          {/* Panel 2 & 3: Plan A Unified Target & Strategy Surface + Field Mapping Editor */}
          <div className="editor-split-main">
            <div className="editor-main-surface">
              {mappingViewMode === 'json' ? (
                <>
                  <div className="editor-pill-strip">
                    <div className="editor-pill-strip-left">
                      <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                        高级源码 (JSON)
                      </span>
                      <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                        直接编辑映射任务 DSL，切回表格或保存时自动校验同步
                      </span>
                    </div>
                    <div className="editor-pill-strip-right">
                      <Segmented
                        size="small"
                        value={mappingViewMode}
                        onChange={(v) => handleViewModeChange(v as 'table' | 'visual' | 'json')}
                        options={[
                          { value: 'table', label: '表格' },
                          { value: 'visual', label: '连线' },
                          { value: 'json', label: 'JSON' },
                        ]}
                      />
                    </div>
                  </div>
                  <div style={{ flex: 1, minHeight: 0, overflow: 'auto', padding: 10 }}>
                    <Suspense
                      fallback={
                        <div style={{ padding: 48, display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 8 }}>
                          <Spin />
                          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>加载 JSON 代码编辑器...</span>
                        </div>
                      }
                    >
                      <JsonCodeEditor
                        value={rawDslText}
                        syntaxError={jsonSyntaxError}
                        onChange={(nextVal) => {
                          userTouchedRef.current = true;
                          setRawDslText(nextVal);
                        }}
                      />
                    </Suspense>
                  </div>
                </>
              ) : (
                <>
                  {currentTarget && (
                    <div className="editor-target-workspace">
                      {/* Row 1: Unified Target Table + Strategy Pill Strip */}
                      <div
                        id="editor-target-strategy-bar"
                        className="editor-pill-strip"
                        style={{
                          transition: 'box-shadow 0.25s ease',
                          boxShadow:
                            flashingSection === 'editor-target-strategy-bar'
                              ? 'inset 0 0 0 2px var(--brand-primary)'
                              : undefined,
                        }}
                      >
                        <div className="editor-pill-strip-left">
                          {/* Target Table Tabs / Selector Pill */}
                          <div className="editor-target-tabs-wrap">
                            <div className="editor-target-tabs-inline">
                            {dsl.targets.map((t, idx) => {
                              const tComment = t.table ? tgtTableCommentMap[t.table.toLowerCase()] : undefined;
                              const tabIssues = validationSummary.targetIssuesByIdx.get(idx) || [];
                              const tabErrCount = tabIssues.filter((x) => x.severity === 'error').length;
                              const isActiveTab = idx === activeTargetIdx;
                              const tCols = t.table ? targetColsMap[t.table] || [] : [];
                              const tMappedSet = new Set(
                                (t.fieldMappings || [])
                                  .map((fm) => (fm.targetCol || '').trim().toLowerCase())
                                  .filter(Boolean)
                              );
                              const tMappedCount =
                                tCols.length > 0
                                  ? tCols.filter((c) => tMappedSet.has(c.name.toLowerCase())).length
                                  : (t.fieldMappings || []).length;
                              const tMissingReq = (validationSummary.missingNotNullByTarget.get(idx) || []).length;
                              const tabPendingCount = (t.fieldMappings || []).filter(
                                (fm) => fm.reviewStatus === 'PENDING' || fm.reviewStatus === 'AI_DRAFT'
                              ).length;

                              if (!isActiveTab) {
                                const progressLabel =
                                  tCols.length > 0 ? `${tMappedCount}/${tCols.length}` : `${tMappedCount}列`;
                                return (
                                  <Tooltip
                                    key={idx}
                                    placement="bottom"
                                    title={`${t.table || `目标表 ${idx + 1}`}${tComment ? `：${tComment}` : ''} · 覆盖 ${progressLabel}${
                                      tMissingReq > 0 ? ` · 缺 ${tMissingReq} 个必填列` : ''
                                    }${tabErrCount > 0 ? ` · ${tabErrCount} 项错误` : ''}${
                                      tabPendingCount > 0 ? ` · ${tabPendingCount} 列待确认` : ''
                                    }`}
                                  >
                                    <button
                                      type="button"
                                      className="editor-target-tab-pill"
                                      onClick={() => {
                                        setActiveTargetIdx(idx);
                                        setFieldTablePage(1);
                                        setOpenStrategyPopover(null);
                                      }}
                                    >
                                      <span
                                        className="editor-target-dot"
                                        style={{
                                          background:
                                            tabErrCount > 0
                                              ? 'var(--status-red)'
                                              : tMissingReq > 0
                                                ? 'var(--status-amber)'
                                                : tCols.length > 0 && tMappedCount > 0
                                                  ? 'var(--status-green)'
                                                  : 'var(--border-strong)',
                                        }}
                                      />
                                      <span className="mono">{t.table || `目标表 ${idx + 1}`}</span>
                                      <span
                                        className="mono"
                                        style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginLeft: 1 }}
                                      >
                                        {progressLabel}
                                      </span>
                                      {tabErrCount > 0 && (
                                        <span className="editor-micro-badge is-red mono">{tabErrCount}错</span>
                                      )}
                                      {tMissingReq > 0 && (
                                        <span className="editor-micro-badge is-amber mono">缺{tMissingReq}必填</span>
                                      )}
                                      {tabPendingCount > 0 && (
                                        <span
                                          className="editor-micro-badge is-amber mono"
                                          style={{ gap: 2 }}
                                          title={`${tabPendingCount} 列待确认审阅`}
                                        >
                                          <Flag size={9} strokeWidth={2.3} />
                                          {tabPendingCount}
                                        </span>
                                      )}
                                      {t.rowExplode?.enabled && (
                                        <span className="editor-micro-badge is-violet">拆行</span>
                                      )}
                                      {t.routeCondition?.trim() && t.routeCondition.trim().toLowerCase() !== 'true' && (
                                        <span className="editor-micro-badge is-amber">条件</span>
                                      )}
                                    </button>
                                  </Tooltip>
                                );
                              }

                              return (
                                <Popover
                                  key={idx}
                                  open={openStrategyPopover === 'target'}
                                  onOpenChange={(o) => {
                                    setOpenStrategyPopover(o ? 'target' : null);
                                    if (o) refreshTgtTables();
                                  }}
                                  trigger="click"
                                  placement="bottomLeft"
                                  content={
                                    <div style={{ width: 380, display: 'flex', flexDirection: 'column', gap: 10 }}>
                                      <div>
                                        <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)', marginBottom: 6 }}>
                                          切换目标表（{project.targetSchema}）
                                        </div>
                                        <Select
                                          size="small"
                                          showSearch
                                          filterOption={filterDualOption}
                                          optionRender={renderDualOption}
                                          labelRender={renderTgtTableLabel}
                                          popupMatchSelectWidth={false}
                                          styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                                          loading={tgtTablesLoading}
                                          onOpenChange={(open) => open && refreshTgtTables()}
                                          style={{ width: '100%' }}
                                          value={currentTarget.table}
                                          options={tgtTableOptions}
                                          onChange={(tbl) => {
                                            setOpenStrategyPopover(null);
                                            requestTableSwitch('target', tbl);
                                          }}
                                        />
                                      </div>
                                      <div
                                        style={{
                                          display: 'flex',
                                          alignItems: 'center',
                                          justifyContent: 'space-between',
                                          paddingTop: 8,
                                          borderTop: '1px solid var(--border-default)',
                                          gap: 8,
                                        }}
                                      >
                                        <Button
                                          size="small"
                                          icon={<Copy size={12} strokeWidth={1.9} />}
                                          onClick={() => {
                                            setOpenStrategyPopover(null);
                                            handleCloneCurrentTarget();
                                          }}
                                        >
                                          克隆为新目标表
                                        </Button>
                                        {dsl.targets.length > 1 && (
                                          <Popconfirm
                                            open={deleteTargetPopOpen}
                                            onOpenChange={setDeleteTargetPopOpen}
                                            placement="bottomRight"
                                            title={`确认删除目标表「${currentTarget.table || `目标表 ${activeTargetIdx + 1}`}」？`}
                                            description={`将移除该页签及其下 ${currentTarget.fieldMappings.length} 条字段映射（可通过顶部「撤销」恢复）。`}
                                            okText="确认删除"
                                            okButtonProps={{ danger: true }}
                                            cancelText="取消"
                                            onConfirm={() => {
                                              setDeleteTargetPopOpen(false);
                                              setOpenStrategyPopover(null);
                                              const removedIdx = activeTargetIdx;
                                              const next = updateDsl((d) => {
                                                d.targets.splice(removedIdx, 1);
                                                cleanupManagedContextVarsAfterTargetRemoval(d);
                                                return d;
                                              });
                                              if (next) {
                                                setDebouncedDsl(next);
                                                setExprValidations((prev) => {
                                                  const remapped: Record<string, ExprValidationEntry> = {};
                                                  Object.entries(prev).forEach(([k, val]) => {
                                                    if (k.startsWith('fm:')) {
                                                      const parts = k.split(':');
                                                      const tIdx = Number(parts[1]);
                                                      if (tIdx === removedIdx) return;
                                                      const nextTIdx = tIdx > removedIdx ? tIdx - 1 : tIdx;
                                                      remapped[`fm:${nextTIdx}:${parts.slice(2).join(':')}`] = val;
                                                    } else if (k.startsWith('rc:')) {
                                                      const tIdx = Number(k.slice(3));
                                                      if (tIdx === removedIdx) return;
                                                      const nextTIdx = tIdx > removedIdx ? tIdx - 1 : tIdx;
                                                      remapped[`rc:${nextTIdx}`] = val;
                                                    } else {
                                                      remapped[k] = val;
                                                    }
                                                  });
                                                  return remapped;
                                                });
                                                setActiveTargetIdx(Math.max(0, Math.min(removedIdx, next.targets.length - 1)));
                                                void refreshTargetColumns(project, next.targets);
                                              }
                                            }}
                                          >
                                            <Button
                                              size="small"
                                              danger
                                              icon={<Trash2 size={12} strokeWidth={1.8} />}
                                            >
                                              删除目标表
                                            </Button>
                                          </Popconfirm>
                                        )}
                                      </div>
                                    </div>
                                  }
                                >
                                  <Tooltip
                                    open={openStrategyPopover === 'target' ? false : undefined}
                                    placement="bottom"
                                    title={
                                      tComment
                                        ? `新库目标表：${t.table}（${tComment}）${tabPendingCount > 0 ? ` · ${tabPendingCount} 列待确认` : ''} · 点击切换或克隆目标表`
                                        : `新库目标表：${t.table || '未选择'}${tabPendingCount > 0 ? ` · ${tabPendingCount} 列待确认` : ''} · 点击切换或克隆目标表`
                                    }
                                  >
                                    <button
                                      type="button"
                                      className={`editor-target-tab-pill is-active${openStrategyPopover === 'target' ? ' is-open' : ''}`}
                                    >
                                      <span
                                        className="editor-target-dot"
                                        style={{
                                          background: tabErrCount > 0 ? 'var(--status-red)' : 'var(--status-green)',
                                        }}
                                      />
                                      <span
                                        className="mono"
                                        style={{
                                          fontWeight: 600,
                                          overflow: 'hidden',
                                          textOverflow: 'ellipsis',
                                          whiteSpace: 'nowrap',
                                          minWidth: 0,
                                        }}
                                      >
                                        {t.table || `选择目标表`}
                                      </span>
                                      {tComment && (
                                        <span className="editor-target-tab-comment">{tComment}</span>
                                      )}
                                      {tabErrCount > 0 && (
                                        <span className="editor-micro-badge is-red mono">{tabErrCount}错</span>
                                      )}
                                      {tabPendingCount > 0 && (
                                        <span
                                          className="editor-micro-badge is-amber mono"
                                          style={{ gap: 2 }}
                                          title={`${tabPendingCount} 列待确认审阅`}
                                        >
                                          <Flag size={9} strokeWidth={2.3} />
                                          {tabPendingCount}
                                        </span>
                                      )}
                                      {t.rowExplode?.enabled && (
                                        <span className="editor-micro-badge is-violet">拆行</span>
                                      )}
                                      {t.routeCondition?.trim() && t.routeCondition.trim().toLowerCase() !== 'true' && (
                                        <span className="editor-micro-badge is-amber">条件</span>
                                      )}
                                      <ChevronDown size={12} strokeWidth={2} style={{ opacity: 0.7, flexShrink: 0 }} />
                                    </button>
                                  </Tooltip>
                                </Popover>
                              );
                            })}
                            </div>

                            <Tooltip title="添加目标表（支持 1:N 一表拆多表）">
                              <Button
                                size="small"
                                style={{ width: 26, minWidth: 26, padding: 0, flexShrink: 0 }}
                                aria-label="添加目标表"
                                icon={<Plus size={13} strokeWidth={2} />}
                                onClick={() => {
                                  const next = updateDsl((d) => {
                                    const newTgt: TargetTableSpec = {
                                      targetId: `t_${d.targets.length + 1}`,
                                      schema: project.targetSchema,
                                      table: '',
                                      pkStrategy: { mode: 'KEEP_SOURCE', autoSyncSeq: true },
                                      writeStrategy: { writeMode: 'AUTO', preCleanMode: 'NONE', batchSize: 5000 },
                                      routeCondition: 'true',
                                      postSqls: [],
                                      fieldMappings: [],
                                    };
                                    d.targets.push(newTgt);
                                    return d;
                                  });
                                  if (next) {
                                    setActiveTargetIdx(next.targets.length - 1);
                                    setOpenStrategyPopover('target');
                                    refreshTgtTables();
                                  }
                                }}
                              />
                            </Tooltip>
                          </div>

                          <span className="editor-strip-sep" />

                          {/* Consolidated Target Strategy Summary Chip (PK + Write + PreClean + Advanced Rules) */}
                          {(() => {
                            const pkOpt =
                              PK_STRATEGY_OPTIONS.find((o) => o.value === currentTarget.pkStrategy.mode) ||
                              PK_STRATEGY_OPTIONS[0];
                            const writeOpt =
                              WRITE_MODE_OPTIONS.find((o) => o.value === (currentTarget.writeStrategy.writeMode || 'AUTO')) ||
                              WRITE_MODE_OPTIONS[0];
                            const isTruncate = currentTarget.writeStrategy.preCleanMode === 'TRUNCATE';
                            const curTargetAdvKey = currentTarget.targetId || String(activeTargetIdx);
                            const isCurTargetAdvOpen = Boolean(targetAdvancedOpenMap[curTargetAdvKey]);

                            const pkShort = PK_STRATEGY_SHORT_LABELS[String(pkOpt.value)] || pkOpt.label;
                            const writeShort = WRITE_MODE_SHORT_LABELS[String(writeOpt.value)] || writeOpt.label;

                            return (
                              <>
                                <Popover
                                  open={openStrategyPopover === 'strategy'}
                                  onOpenChange={(o) => setOpenStrategyPopover(o ? 'strategy' : null)}
                                  trigger="click"
                                  placement="bottomLeft"
                                  content={
                                    <div className="editor-unified-strategy-popover">
                                      <div className="editor-unified-strategy-head">
                                        <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                                          表写入策略
                                          {currentTarget.table ? (
                                            <span className="mono" style={{ marginLeft: 6, color: 'var(--text-muted)', fontWeight: 500 }}>
                                              {currentTarget.table}
                                            </span>
                                          ) : null}
                                        </span>
                                        <Button
                                          size="small"
                                          type="link"
                                          style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                                          onClick={() => {
                                            setOpenStrategyPopover(null);
                                            setTargetAdvancedOpenMap((prev) => ({
                                              ...prev,
                                              [curTargetAdvKey]: true,
                                            }));
                                          }}
                                        >
                                          进阶规则{hasCurrentTargetAdvanced ? ` (${currentTargetAdvancedCount})` : ''} →
                                        </Button>
                                      </div>

                                      <div className="editor-unified-strategy-sec">
                                        <div className="editor-unified-strategy-label">主键处理策略</div>
                                        <div className="editor-unified-strategy-grid">
                                          {PK_STRATEGY_OPTIONS.map((opt) => {
                                            const selected = opt.value === currentTarget.pkStrategy.mode;
                                            return (
                                              <Tooltip key={opt.value} title={opt.comment || opt.label}>
                                                <button
                                                  type="button"
                                                  className={`editor-strategy-pill-opt${selected ? ' is-selected' : ''}`}
                                                  onClick={() => {
                                                    updateDsl((d) => {
                                                      d.targets[activeTargetIdx].pkStrategy.mode =
                                                        opt.value as TargetTableSpec['pkStrategy']['mode'];
                                                      return d;
                                                    });
                                                  }}
                                                >
                                                  {opt.label}
                                                </button>
                                              </Tooltip>
                                            );
                                          })}
                                        </div>
                                      </div>

                                      <div className="editor-unified-strategy-sec">
                                        <div className="editor-unified-strategy-label">目标表写入模式</div>
                                        <div className="editor-unified-strategy-grid">
                                          {WRITE_MODE_OPTIONS.map((opt) => {
                                            const selected =
                                              opt.value === (currentTarget.writeStrategy.writeMode || 'AUTO');
                                            return (
                                              <Tooltip key={opt.value} title={opt.comment || opt.label}>
                                                <button
                                                  type="button"
                                                  className={`editor-strategy-pill-opt${selected ? ' is-selected' : ''}`}
                                                  onClick={() => {
                                                    updateDsl((d) => {
                                                      d.targets[activeTargetIdx].writeStrategy.writeMode =
                                                        opt.value as TargetTableSpec['writeStrategy']['writeMode'];
                                                      return d;
                                                    });
                                                  }}
                                                >
                                                  {opt.label}
                                                </button>
                                              </Tooltip>
                                            );
                                          })}
                                        </div>
                                      </div>

                                      <div className="editor-unified-strategy-sec">
                                        <div className="editor-unified-strategy-label">写入前处理</div>
                                        <div className="editor-unified-strategy-grid is-two-col">
                                          {PRE_CLEAN_OPTIONS.map((opt) => {
                                            const selected = opt.value === currentTarget.writeStrategy.preCleanMode;
                                            const isWarnOpt = opt.value === 'TRUNCATE';
                                            return (
                                              <Tooltip key={opt.value} title={opt.comment || opt.label}>
                                                <button
                                                  type="button"
                                                  className={`editor-strategy-pill-opt${selected ? (isWarnOpt ? ' is-selected-warn' : ' is-selected') : ''}`}
                                                  onClick={() => {
                                                    updateDsl((d) => {
                                                      d.targets[activeTargetIdx].writeStrategy.preCleanMode =
                                                        opt.value as TargetTableSpec['writeStrategy']['preCleanMode'];
                                                      return d;
                                                    });
                                                  }}
                                                >
                                                  {opt.label}
                                                </button>
                                              </Tooltip>
                                            );
                                          })}
                                        </div>
                                      </div>

                                      <div className="editor-unified-strategy-foot">
                                        <span style={{ color: 'var(--text-muted)' }}>
                                          条件写入 / 拆行 / 迁前迁后清洗 SQL
                                        </span>
                                        <Button
                                          size="small"
                                          type="link"
                                          style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                                          onClick={() => {
                                            setOpenStrategyPopover(null);
                                            setTargetAdvancedOpenMap((prev) => ({
                                              ...prev,
                                              [curTargetAdvKey]: true,
                                            }));
                                            setCleanSqlPhaseMap((prev) => ({
                                              ...prev,
                                              [curTargetAdvKey]: 'PRE',
                                            }));
                                            flashSectionById('editor-target-post-sql-wrap', {
                                              scrollTargetId: 'editor-target-post-sql',
                                              block: 'start',
                                            });
                                          }}
                                        >
                                          去配清洗 SQL →
                                        </Button>
                                      </div>
                                    </div>
                                  }
                                >
                                  <Tooltip
                                    open={openStrategyPopover === 'strategy' ? false : undefined}
                                    title={`主键：${pkOpt.label} · 写入：${writeOpt.label} · 前处理：${isTruncate ? '先清空 TRUNCATE' : '保留追加'} · 点击修改或打开进阶规则`}
                                  >
                                    <button
                                      type="button"
                                      className={`editor-strategy-chip${openStrategyPopover === 'strategy' ? ' is-open' : ''}`}
                                    >
                                      <SlidersHorizontal size={12} strokeWidth={1.85} color="var(--brand-primary)" />
                                      <span className="editor-strategy-chip-key">策略</span>
                                      <span className="editor-strategy-chip-val">
                                        {pkShort} · {writeShort}
                                      </span>
                                      <ChevronDown size={11} strokeWidth={2} className="editor-strategy-chip-caret" />
                                    </button>
                                  </Tooltip>
                                </Popover>

                                {isTruncate && (
                                  <Tooltip title="写入前将清空目标表（TRUNCATE），点击调整策略">
                                    <button
                                      type="button"
                                      className="editor-strategy-chip is-warn"
                                      onClick={() => setOpenStrategyPopover('strategy')}
                                    >
                                      <AlertTriangle size={11} strokeWidth={2.1} />
                                      <span className="editor-strategy-chip-val">先清空 TRUNCATE</span>
                                    </button>
                                  </Tooltip>
                                )}

                                {hasCurrentTargetAdvanced && (
                                  <Tooltip title="已启用目标表进阶规则（条件写入 / 一列拆多行 / 逻辑主键 / 清洗 SQL / 序列），点击打开配置抽屉">
                                    <button
                                      type="button"
                                      className={`editor-strategy-chip is-accent${isCurTargetAdvOpen ? ' is-open' : ''}`}
                                      onClick={() =>
                                        setTargetAdvancedOpenMap((prev) => ({
                                          ...prev,
                                          [curTargetAdvKey]: !prev[curTargetAdvKey],
                                        }))
                                      }
                                    >
                                      <span className="editor-strategy-chip-val">进阶规则</span>
                                      <span className="editor-micro-badge is-blue mono">{currentTargetAdvancedCount}</span>
                                    </button>
                                  </Tooltip>
                                )}

                                {currentTargetEnabledCleanSqlTotal > 0 && (
                                  <Tooltip
                                    title={
                                      currentTargetEnabledPreSqlCount > 0 && currentTargetEnabledPostSqlCount > 0
                                        ? `已启用迁前清洗 ${currentTargetEnabledPreSqlCount} 条、迁后清洗 ${currentTargetEnabledPostSqlCount} 条，点击展开并定位`
                                        : currentTargetEnabledPreSqlCount > 0
                                          ? `已启用迁前清洗 SQL ${currentTargetEnabledPreSqlCount} 条（写入前执行），点击展开并定位`
                                          : `已启用迁后清洗 SQL ${currentTargetEnabledPostSqlCount} 条（写入后执行），点击展开并定位`
                                    }
                                  >
                                    <button
                                      type="button"
                                      className={`editor-strategy-chip ${
                                        currentTargetEnabledPreSqlCount > 0 && currentTargetEnabledPostSqlCount === 0
                                          ? 'is-warn'
                                          : 'is-postsql'
                                      }`}
                                      onClick={() => {
                                        setTargetAdvancedOpenMap((prev) => ({
                                          ...prev,
                                          [curTargetAdvKey]: true,
                                        }));
                                        setCleanSqlPhaseMap((prev) => ({
                                          ...prev,
                                          [curTargetAdvKey]:
                                            currentTargetEnabledPreSqlCount > 0 &&
                                            currentTargetEnabledPostSqlCount === 0
                                              ? 'PRE'
                                              : currentTargetEnabledPostSqlCount > 0 &&
                                                  currentTargetEnabledPreSqlCount === 0
                                                ? 'POST'
                                                : prev[curTargetAdvKey] || 'PRE',
                                        }));
                                        flashSectionById('editor-target-post-sql-wrap', {
                                          scrollTargetId: 'editor-target-post-sql',
                                          block: 'start',
                                        });
                                      }}
                                    >
                                      <Sparkles size={11} strokeWidth={1.9} />
                                      <span className="editor-strategy-chip-val">
                                        {currentTargetEnabledPreSqlCount > 0 && currentTargetEnabledPostSqlCount > 0
                                          ? '清洗SQL'
                                          : currentTargetEnabledPreSqlCount > 0
                                            ? '迁前清洗'
                                            : '迁后清洗'}
                                      </span>
                                      <span
                                        className={`editor-micro-badge ${
                                          currentTargetEnabledPreSqlCount > 0 && currentTargetEnabledPostSqlCount === 0
                                            ? 'is-amber'
                                            : 'is-violet'
                                        } mono`}
                                      >
                                        {currentTargetEnabledPreSqlCount > 0 && currentTargetEnabledPostSqlCount > 0
                                          ? `前${currentTargetEnabledPreSqlCount}·后${currentTargetEnabledPostSqlCount}`
                                          : currentTargetEnabledCleanSqlTotal}
                                      </span>
                                    </button>
                                  </Tooltip>
                                )}
                              </>
                            );
                          })()}
                        </div>

                        <div className="editor-pill-strip-right">
                          <Segmented
                            size="small"
                            value={mappingViewMode}
                            onChange={(v) => handleViewModeChange(v as 'table' | 'visual' | 'json')}
                            options={[
                              { value: 'table', label: '表格' },
                              { value: 'visual', label: '连线' },
                              { value: 'json', label: 'JSON' },
                            ]}
                          />
                        </div>
                      </div>

                      {/* Target Advanced Rules Right Drawer (releases full vertical height for FieldMappingGrid) */}
                      <Drawer
                        open={Boolean(targetAdvancedOpenMap[currentTarget.targetId || String(activeTargetIdx)])}
                        onClose={() =>
                          setTargetAdvancedOpenMap((prev) => ({
                            ...prev,
                            [currentTarget.targetId || String(activeTargetIdx)]: false,
                          }))
                        }
                        width="min(760px, 90vw)"
                        destroyOnHidden={false}
                        title={
                          <Space size={8} wrap>
                            <SlidersHorizontal size={15} strokeWidth={2} color="var(--brand-primary)" />
                            <span>目标表进阶规则</span>
                            <StatusPill tone="green" mono>
                              {currentTarget.table || `目标表 #${activeTargetIdx + 1}`}
                            </StatusPill>
                            {currentTargetAdvancedCount > 0 && (
                              <StatusPill tone="blue" mono>
                                已启用 {currentTargetAdvancedCount} 项
                              </StatusPill>
                            )}
                          </Space>
                        }
                        styles={{ body: { padding: '14px 16px', background: 'var(--bg-canvas)' } }}
                      >
                        <div className="editor-advanced-right-drawer-body">
                          <div className="editor-advanced-panel" style={{ marginTop: 0, paddingTop: 0, borderTop: 'none' }}>
                            {/* Row 1: Full-width Route Condition Card */}
                            <div
                              id="editor-target-route-cond"
                              className="editor-advanced-card"
                              style={{
                                boxShadow:
                                  flashingSection === 'editor-target-route-cond'
                                    ? '0 0 0 2px var(--brand-primary)'
                                    : undefined,
                              }}
                            >
                              <Suspense fallback={<Input size="small" disabled placeholder="加载条件编辑器..." />}>
                                <RouteConditionInput
                                  value={currentTarget.routeCondition}
                                  sourceColumns={srcColumns}
                                  sourceMode={dsl.source.mode}
                                  contextVars={dsl.contextVars}
                                  dicts={dictOptionsForExpr}
                                  targetTables={targetTableOptionsForExpr}
                                  sourceTables={sourceTableOptionsForExpr}
                                  targetSchema={project?.targetSchema}
                                  sourceSchema={project?.sourceSchema}
                                  loadTargetTableColumns={loadTargetTableColumns}
                                  loadSourceTableColumns={loadSourceTableColumns}
                                  idDomains={idMappingDomains}
                                  projectId={project?.id}
                                  sampleRows={exprSampleRowsMemo}
                                  onValidationChange={(rep) =>
                                    handleReportExprValidation(
                                      `rc:${activeTargetIdx}`,
                                      {
                                        scopeLabel: currentTarget.table
                                          ? `目标表 ${currentTarget.table}`
                                          : `目标表 #${activeTargetIdx + 1}`,
                                        title: '条件写入表达式校验异常',
                                        location: {
                                          area: 'target',
                                          targetIdx: activeTargetIdx,
                                          field: 'routeCondition',
                                        },
                                      },
                                      rep
                                    )
                                  }
                                  onChange={(nextVal) => {
                                    routeCondDirtyRef.current = true;
                                    updateDsl(
                                      (d) => {
                                        const prevRc = d.targets[activeTargetIdx].routeCondition;
                                        d.targets[activeTargetIdx].routeCondition = nextVal;
                                        syncRouteGuardForTarget(d, activeTargetIdx, nextVal, prevRc);
                                        return d;
                                      },
                                      { groupKey: `routeCond_${activeTargetIdx}` }
                                    );
                                  }}
                                  onBlur={() => {
                                    if (!routeCondDirtyRef.current) return;
                                    routeCondDirtyRef.current = false;
                                    updateDsl(
                                      (d) => {
                                        const curRc = d.targets[activeTargetIdx]?.routeCondition;
                                        syncRouteGuardForTarget(d, activeTargetIdx, curRc);
                                        return d;
                                      },
                                      { groupKey: `routeCond_${activeTargetIdx}`, recordHistory: false }
                                    );
                                  }}
                                />
                              </Suspense>
                            </div>

                            {/* Row 2: Balanced 2-Column Equal-Height Cards */}
                            <Row gutter={[10, 10]} align="stretch">
                              {/* Left Card: Row Explode */}
                              <Col xs={24} lg={12}>
                                <div
                                  id="editor-target-explode"
                                  className="editor-advanced-card"
                                  style={{
                                    boxShadow:
                                      flashingSection === 'editor-target-explode'
                                        ? '0 0 0 2px var(--brand-primary)'
                                        : undefined,
                                  }}
                                >
                                  <div className="editor-advanced-card-head">
                                    <div className="editor-advanced-card-title">
                                      <span>一列多值拆成多行</span>
                                      <Tooltip title="将源表某一列按分隔符（如逗号 'A,B,C'）拆分成多条独立记录写入目标表，下方字段映射公式中可通过别名（如 item）引用拆分后的单个值">
                                        <HelpCircle
                                          size={13}
                                          strokeWidth={1.9}
                                          style={{ color: 'var(--text-muted)', cursor: 'help', flexShrink: 0 }}
                                        />
                                      </Tooltip>
                                      <StatusPill tone={currentTarget.rowExplode?.enabled ? 'violet' : 'neutral'}>
                                        {currentTarget.rowExplode?.enabled ? '已开启' : '未启用'}
                                      </StatusPill>
                                    </div>
                                    <Switch
                                      size="small"
                                      checked={!!currentTarget.rowExplode?.enabled}
                                      onChange={(checked) =>
                                        updateDsl((d) => {
                                          const tgt = d.targets[activeTargetIdx];
                                          tgt.rowExplode = tgt.rowExplode || {
                                            enabled: checked,
                                            mode: 'SPLIT_STR',
                                            sourceCols: [],
                                            delimiter: ',',
                                            itemAlias: 'item',
                                            skipEmpty: true,
                                          };
                                          tgt.rowExplode.enabled = checked;
                                          return d;
                                        })
                                      }
                                    />
                                  </div>
                                  {currentTarget.rowExplode?.enabled ? (
                                    <Space direction="vertical" style={{ width: '100%' }} size={8}>
                                      <Row gutter={[8, 8]} align="middle">
                                        <Col xs={24} sm={14}>
                                          <Segmented
                                            size="small"
                                            value={currentTarget.rowExplode.mode || 'SPLIT_STR'}
                                            onChange={(v) =>
                                              updateDsl((d) => {
                                                const ex = d.targets[activeTargetIdx].rowExplode!;
                                                ex.mode = v as 'SPLIT_STR' | 'COLUMNS';
                                                return d;
                                              })
                                            }
                                            options={[
                                              { value: 'SPLIT_STR', label: '按分隔符拆分 (单列)' },
                                              { value: 'COLUMNS', label: '多列转多行 (Unpivot)' },
                                            ]}
                                          />
                                        </Col>
                                        <Col xs={24} sm={10} style={{ textAlign: 'right' }}>
                                          <Space size={6}>
                                            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>跳过空值</span>
                                            <Switch
                                              size="small"
                                              checked={currentTarget.rowExplode.skipEmpty !== false}
                                              onChange={(checked) =>
                                                updateDsl((d) => {
                                                  d.targets[activeTargetIdx].rowExplode!.skipEmpty = checked;
                                                  return d;
                                                })
                                              }
                                            />
                                          </Space>
                                        </Col>
                                      </Row>
                                      <Row gutter={[8, 8]} align="bottom">
                                        <Col xs={24} sm={(currentTarget.rowExplode.mode || 'SPLIT_STR') === 'COLUMNS' ? 18 : 12}>
                                          <div className="editor-advanced-field-label">
                                            {(currentTarget.rowExplode.mode || 'SPLIT_STR') === 'COLUMNS'
                                              ? '要展开的多个源列（每列值拆成 1 行）'
                                              : '要拆分的源列'}
                                          </div>
                                          {(currentTarget.rowExplode.mode || 'SPLIT_STR') === 'COLUMNS' ? (
                                            <Select
                                              size="small"
                                              mode="multiple"
                                              showSearch
                                              filterOption={filterDualOption}
                                              optionRender={renderDualOption}
                                              popupMatchSelectWidth={false}
                                              styles={{ popup: { root: { minWidth: 320, maxWidth: 440 } } }}
                                              style={{ width: '100%' }}
                                              value={currentTarget.rowExplode.sourceCols || []}
                                              placeholder="选择多个源列（如 TEL1, TEL2, TEL3）"
                                              options={srcColumnOptions}
                                              onChange={(v) =>
                                                updateDsl((d) => {
                                                  d.targets[activeTargetIdx].rowExplode!.sourceCols = v;
                                                  return d;
                                                })
                                              }
                                            />
                                          ) : (
                                            <Select
                                              size="small"
                                              showSearch
                                              filterOption={filterDualOption}
                                              optionRender={renderDualOption}
                                              popupMatchSelectWidth={false}
                                              styles={{ popup: { root: { minWidth: 320, maxWidth: 440 } } }}
                                              style={{ width: '100%' }}
                                              value={currentTarget.rowExplode.sourceCols[0]}
                                              placeholder="选择源字段"
                                              options={srcColumnOptions}
                                              onChange={(v) =>
                                                updateDsl((d) => {
                                                  d.targets[activeTargetIdx].rowExplode!.sourceCols = [v];
                                                  return d;
                                                })
                                              }
                                            />
                                          )}
                                        </Col>
                                        {(currentTarget.rowExplode.mode || 'SPLIT_STR') !== 'COLUMNS' && (
                                          <Col xs={12} sm={6}>
                                            <div className="editor-advanced-field-label">分隔符</div>
                                            <Input
                                              size="small"
                                              className="mono"
                                              placeholder=","
                                              value={currentTarget.rowExplode.delimiter}
                                              onChange={(e) =>
                                                updateDsl(
                                                  (d) => {
                                                    d.targets[activeTargetIdx].rowExplode!.delimiter = e.target.value;
                                                    return d;
                                                  },
                                                  { groupKey: `explodeDelim_${activeTargetIdx}` }
                                                )
                                              }
                                            />
                                          </Col>
                                        )}
                                        <Col xs={12} sm={6}>
                                          <div className="editor-advanced-field-label">拆分项别名</div>
                                          <Input
                                            size="small"
                                            className="mono"
                                            placeholder="item"
                                            value={currentTarget.rowExplode.itemAlias}
                                            onChange={(e) =>
                                              updateDsl(
                                                (d) => {
                                                  d.targets[activeTargetIdx].rowExplode!.itemAlias = e.target.value;
                                                  return d;
                                                },
                                                { groupKey: `explodeAlias_${activeTargetIdx}` }
                                              )
                                            }
                                          />
                                        </Col>
                                      </Row>
                                    </Space>
                                  ) : (
                                    <div className="editor-advanced-card-desc">
                                      支持单列分隔符拆分（如逗号分隔标签）或多列横转纵（如 PHONE1/PHONE2/PHONE3 拆子表），普通迁移保持关闭即可。
                                    </div>
                                  )}
                                </div>
                              </Col>

                              {/* Right Card: Auto Sync Sequence + Logical PK & Batch Size Override */}
                              <Col xs={24} lg={12}>
                                <div className="editor-advanced-card">
                                  <div className="editor-advanced-card-head">
                                    <div className="editor-advanced-card-title">
                                      <span>迁完后同步自增序列</span>
                                      <Tooltip title="迁完老数据（保留原主键 ID）后，自动将目标表自增列或 Sequence 推进到 MAX(主键)+1，防止新系统后续新增记录时报主键冲突">
                                        <HelpCircle
                                          size={13}
                                          strokeWidth={1.9}
                                          style={{ color: 'var(--text-muted)', cursor: 'help', flexShrink: 0 }}
                                        />
                                      </Tooltip>
                                      <StatusPill
                                        tone={currentTarget.pkStrategy?.autoSyncSeq !== false ? 'green' : 'neutral'}
                                      >
                                        {currentTarget.pkStrategy?.autoSyncSeq !== false ? '自动推进' : '已关闭'}
                                      </StatusPill>
                                    </div>
                                    <Switch
                                      size="small"
                                      checked={currentTarget.pkStrategy?.autoSyncSeq !== false}
                                      onChange={(checked) =>
                                        updateDsl((d) => {
                                          d.targets[activeTargetIdx].pkStrategy.autoSyncSeq = checked;
                                          return d;
                                        })
                                      }
                                    />
                                  </div>
                                  <Row gutter={[8, 8]} style={{ marginTop: 6 }}>
                                    <Col xs={24} sm={12}>
                                      <div className="editor-advanced-field-label">
                                        逻辑主键列（UPSERT/去重覆写，选填）
                                      </div>
                                      <Select
                                        size="small"
                                        showSearch
                                        allowClear
                                        style={{ width: '100%' }}
                                        placeholder="默认使用物理主键"
                                        value={currentTarget.pkStrategy?.pkColumn || undefined}
                                        options={currentTargetColMetas.map((c) => ({
                                          value: c.name,
                                          label: c.comment ? `${c.name} (${c.comment})` : c.name,
                                        }))}
                                        onChange={(v) =>
                                          updateDsl((d) => {
                                            d.targets[activeTargetIdx].pkStrategy.pkColumn = v || undefined;
                                            return d;
                                          })
                                        }
                                      />
                                    </Col>
                                    <Col xs={24} sm={12}>
                                      <div className="editor-advanced-field-label">
                                        单表写入批大小（batchSize）
                                      </div>
                                      <InputNumber
                                        size="small"
                                        className="mono"
                                        min={100}
                                        max={50000}
                                        step={500}
                                        style={{ width: '100%' }}
                                        value={currentTarget.writeStrategy?.batchSize || 5000}
                                        onChange={(v) =>
                                          updateDsl((d) => {
                                            d.targets[activeTargetIdx].writeStrategy.batchSize = Number(v) || 5000;
                                            return d;
                                          })
                                        }
                                      />
                                    </Col>
                                    {currentTarget.pkStrategy?.autoSyncSeq !== false && (
                                      <Col span={24}>
                                        <div className="editor-advanced-field-label">
                                          独立序列名（选填，留空自动识别 IDENTITY / SERIAL / DEFAULT 序列）
                                        </div>
                                        <Input
                                          size="small"
                                          allowClear
                                          className="mono"
                                          value={currentTarget.pkStrategy?.sequenceName || ''}
                                          placeholder="如 SEQ_USER_ID（表自带自增列可留空）"
                                          onChange={(e) =>
                                            updateDsl(
                                              (d) => {
                                                d.targets[activeTargetIdx].pkStrategy.sequenceName = e.target.value;
                                                return d;
                                              },
                                              { groupKey: `seqName_${activeTargetIdx}` }
                                            )
                                          }
                                        />
                                      </Col>
                                    )}
                                  </Row>
                                </div>
                              </Col>

                              {/* Row 3: Full-width Post-SQL (迁后清洗 SQL) Card */}
                              <Col span={24}>
                                <div
                                  id="editor-target-post-sql-wrap"
                                  className="post-sql-section-anchor"
                                  style={{
                                    boxShadow:
                                      flashingSection === 'editor-target-post-sql-wrap'
                                        ? '0 0 0 2px var(--brand-primary)'
                                        : undefined,
                                  }}
                                >
                                  <Suspense
                                    fallback={
                                      <div className="editor-advanced-card" style={{ padding: '12px 14px' }}>
                                        <Space size={8}>
                                          <Spin size="small" />
                                          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                            加载迁后清洗 SQL 配置...
                                          </span>
                                        </Space>
                                      </div>
                                    }
                                  >
                                    <PostSqlSection
                                      projectId={project.id}
                                      targetSchema={currentTarget.schema || project.targetSchema}
                                      targetTable={currentTarget.table || ''}
                                      targetTables={tgtTables}
                                      targetColumns={currentTargetColMetas}
                                      postSqls={currentTarget.postSqls || []}
                                      loadTargetTableColumns={loadTargetTableColumns}
                                      activePhase={
                                        cleanSqlPhaseMap[currentTarget.targetId || String(activeTargetIdx)] ||
                                        (currentTargetEnabledPreSqlCount > 0 && currentTargetEnabledPostSqlCount === 0
                                          ? 'PRE'
                                          : 'POST')
                                      }
                                      onActivePhaseChange={(phase) => {
                                        const key = currentTarget.targetId || String(activeTargetIdx);
                                        setCleanSqlPhaseMap((prev) => ({ ...prev, [key]: phase }));
                                      }}
                                      onChange={(nextPostSqls) =>
                                        updateDsl(
                                          (d) => {
                                            d.targets[activeTargetIdx].postSqls = nextPostSqls;
                                            return d;
                                          },
                                          { groupKey: `postSql_${activeTargetIdx}` }
                                        )
                                      }
                                    />
                                  </Suspense>
                                </div>
                              </Col>
                            </Row>
                          </div>
                        </div>
                      </Drawer>

                      {/* Row 2: Plan A Streamlined Single-Line Command Bar — replaced in-place by Batch Action Bar when rows are selected */}
                      {mappingViewMode === 'table' && visibleSelectedFieldUids.length === 0 && (
                        <div className="editor-cmd-bar">
                          <div className="editor-cmd-bar-left">
                            {currentTarget.fieldMappings.length > 0 ? (
                              <>
                                <Input
                                  ref={fieldSearchInputRef}
                                  size="small"
                                  allowClear
                                  className="editor-cmd-search"
                                  value={fieldSearch}
                                  onChange={(e) => {
                                    setFieldSearch(e.target.value);
                                  }}
                                  prefix={<Search size={13} strokeWidth={1.8} color="var(--text-subtle)" />}
                                  placeholder="搜列名/注释/公式 (Ctrl+F)"
                                />
                                <Segmented
                                  size="small"
                                  value={
                                    fieldFilterStatus === 'all' ||
                                    fieldFilterStatus === 'issues' ||
                                    fieldFilterStatus === 'unmapped'
                                      ? fieldFilterStatus
                                      : ''
                                  }
                                  onChange={(v) => {
                                    if (!v) return;
                                    setFieldFilterStatus(v as FieldFilterStatus);
                                    setFieldTablePage(1);
                                  }}
                                  options={[
                                    {
                                      value: 'all',
                                      label: (
                                        <span>
                                          全部 <span className="mono">{fieldFilterCounts.all}</span>
                                        </span>
                                      ),
                                    },
                                    {
                                      value: 'issues',
                                      label:
                                        fieldFilterCounts.issues > 0 ? (
                                          <span>
                                            异常 <span className="mono">{fieldFilterCounts.issues}</span>
                                          </span>
                                        ) : (
                                          '异常'
                                        ),
                                    },
                                    {
                                      value: 'unmapped',
                                      label:
                                        fieldFilterCounts.unmapped > 0 ? (
                                          <span>
                                            未映射 <span className="mono">{fieldFilterCounts.unmapped}</span>
                                          </span>
                                        ) : (
                                          '未映射'
                                        ),
                                    },
                                  ]}
                                />
                                {/* Secondary Filter Popover (Formula/Dict, Pending Review, Remarked) */}
                                {(() => {
                                  const isExtraActive =
                                    fieldFilterStatus === 'formula_dict' ||
                                    fieldFilterStatus === 'pending' ||
                                    fieldFilterStatus === 'remarked';
                                  const activeExtraLabel =
                                    fieldFilterStatus === 'formula_dict'
                                      ? `公式/字典 ${fieldFilterCounts.formulaDict}`
                                      : fieldFilterStatus === 'pending'
                                        ? `待确认 ${fieldFilterCounts.pending}`
                                        : fieldFilterStatus === 'remarked'
                                          ? `批注 ${fieldFilterCounts.remarked}`
                                          : '筛选';
                                  return (
                                    <Popover
                                      open={extraFilterOpen}
                                      onOpenChange={setExtraFilterOpen}
                                      trigger="click"
                                      placement="bottomLeft"
                                      content={
                                        <div className="editor-cmd-filter-pop">
                                          <div className="editor-cmd-filter-pop-title">更多筛选维度</div>
                                          {[
                                            {
                                              key: 'formula_dict' as FieldFilterStatus,
                                              label: '公式 / 字典列',
                                              count: fieldFilterCounts.formulaDict,
                                              tone: 'neutral' as const,
                                            },
                                            {
                                              key: 'pending' as FieldFilterStatus,
                                              label: '待确认审阅列',
                                              count: fieldFilterCounts.pending,
                                              tone: fieldFilterCounts.pending > 0 ? ('amber' as const) : ('neutral' as const),
                                            },
                                            {
                                              key: 'remarked' as FieldFilterStatus,
                                              label: '含批注备注列',
                                              count: fieldFilterCounts.remarked,
                                              tone: 'neutral' as const,
                                            },
                                          ].map((item) => {
                                            const selected = fieldFilterStatus === item.key;
                                            return (
                                              <button
                                                key={item.key}
                                                type="button"
                                                className={`editor-cmd-filter-opt${selected ? ' is-selected' : ''}`}
                                                onClick={() => {
                                                  setFieldFilterStatus(selected ? 'all' : item.key);
                                                  setFieldTablePage(1);
                                                  setExtraFilterOpen(false);
                                                }}
                                              >
                                                <span>{item.label}</span>
                                                <StatusPill tone={item.tone} mono>
                                                  {item.count}
                                                </StatusPill>
                                              </button>
                                            );
                                          })}
                                          {isExtraActive && (
                                            <Button
                                              size="small"
                                              type="link"
                                              style={{ padding: '4px 0 0', height: 'auto', fontSize: 'var(--fs-xs)', textAlign: 'left' }}
                                              onClick={() => {
                                                setFieldFilterStatus('all');
                                                setFieldTablePage(1);
                                                setExtraFilterOpen(false);
                                              }}
                                            >
                                              恢复显示全部列
                                            </Button>
                                          )}
                                        </div>
                                      }
                                    >
                                      <Tooltip
                                        open={extraFilterOpen ? false : undefined}
                                        title={
                                          fieldFilterCounts.pending > 0
                                            ? `按公式/字典、待确认（${fieldFilterCounts.pending} 列）、批注筛选`
                                            : '按公式/字典、待确认、批注筛选'
                                        }
                                      >
                                        <Button
                                          size="small"
                                          className={isExtraActive ? 'editor-cmd-btn-active' : undefined}
                                          icon={<Filter size={12} strokeWidth={1.9} />}
                                        >
                                          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                                            <span>{activeExtraLabel}</span>
                                            {!isExtraActive && fieldFilterCounts.pending > 0 && (
                                              <span className="editor-amber-dot" title={`${fieldFilterCounts.pending} 列待确认`} />
                                            )}
                                            <ChevronDown size={11} />
                                          </span>
                                        </Button>
                                      </Tooltip>
                                    </Popover>
                                  );
                                })()}

                                {/* Compact Icon Sort Dropdown */}
                                {(() => {
                                  const sortLabels: Record<FieldSortMode, string> = {
                                    default: '默认物理序（可拖拽）',
                                    issues_first: '异常优先',
                                    unmapped_first: '未映射优先',
                                    pending_first: '待确认优先',
                                    target_asc: '目标列名排序',
                                  };
                                  return (
                                    <Dropdown
                                      trigger={['click']}
                                      placement="bottomLeft"
                                      menu={{
                                        selectedKeys: [fieldSortMode],
                                        items: (Object.entries(sortLabels) as Array<[FieldSortMode, string]>).map(
                                          ([val, label]) => ({
                                            key: val,
                                            label,
                                            onClick: () => setFieldSortMode(val),
                                          })
                                        ),
                                      }}
                                    >
                                      <Tooltip title={`视图排序：${sortLabels[fieldSortMode]}`}>
                                        <Button
                                          size="small"
                                          aria-label="切换字段排序方式"
                                          className={fieldSortMode !== 'default' ? 'editor-cmd-btn-active' : undefined}
                                          icon={<ArrowUpDown size={13} strokeWidth={1.9} />}
                                        />
                                      </Tooltip>
                                    </Dropdown>
                                  );
                                })()}

                                {(fieldSearch.trim() || fieldFilterStatus !== 'all' || fieldSortMode !== 'default') && (
                                  <Space size={4}>
                                    <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                      {filteredFieldRows.length}/{currentTarget.fieldMappings.length}
                                    </span>
                                    <Button
                                      size="small"
                                      type="link"
                                      style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                                      onClick={() => {
                                        setFieldSearch('');
                                        setFieldFilterStatus('all');
                                        setFieldSortMode('default');
                                      }}
                                    >
                                      清空
                                    </Button>
                                  </Space>
                                )}
                              </>
                            ) : (
                              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                已配置 <span className="mono">{currentTarget.fieldMappings.length}</span> / 目标表共{' '}
                                <span className="mono">{currentTargetColMetas.length}</span> 列
                              </span>
                            )}
                          </div>

                          <div className="editor-cmd-bar-right">
                            {/* Split Auto-Match Button + Lazy-Loaded Rule Templates Popover */}
                            {(() => {
                              const splitAutoMatchTrigger = (
                                <span style={{ display: 'inline-flex' }}>
                                  <Space.Compact size="small">
                                    <Button
                                      size="small"
                                      type={currentTarget.fieldMappings.length === 0 ? 'primary' : 'default'}
                                      icon={<Sparkles size={13} strokeWidth={1.8} />}
                                      onClick={(e) => {
                                        e.stopPropagation();
                                        setRuleTemplatesOpen(false);
                                        void handleAutoMatch();
                                      }}
                                    >
                                      智能匹配
                                    </Button>
                                    <Dropdown
                                      trigger={['click']}
                                      placement="bottomRight"
                                      menu={{
                                        items: [
                                          ...(currentMissingNotNullCols.length > 0
                                            ? [
                                                {
                                                  key: 'fill-missing-required',
                                                  icon: <AlertTriangle size={13} strokeWidth={2} color="var(--status-amber-text)" />,
                                                  label: (
                                                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12 }}>
                                                      <span style={{ color: 'var(--status-amber-text)', fontWeight: 550 }}>
                                                        补齐缺失必填列
                                                      </span>
                                                      <StatusPill tone="amber" mono>
                                                        缺 {currentMissingNotNullCols.length}
                                                      </StatusPill>
                                                    </div>
                                                  ),
                                                  onClick: () => handleFillMissingNotNull(activeTargetIdx),
                                                },
                                                { type: 'divider' as const },
                                              ]
                                            : []),
                                          {
                                            key: 'open-rule-templates',
                                            icon: <Brain size={13} strokeWidth={1.8} color="var(--brand-primary)" />,
                                            label: '记忆与规则模板（审计列 / 历史高频）',
                                            onClick: () => {
                                              void handleLoadProjectMemory();
                                              setRuleTemplatesMounted(true);
                                              setRuleTemplatesOpen(true);
                                            },
                                          },
                                        ],
                                      }}
                                    >
                                      <Tooltip
                                        title={
                                          currentMissingNotNullCols.length > 0
                                            ? `缺失 ${currentMissingNotNullCols.length} 个必填列（${currentMissingNotNullCols.map((c) => c.name).join('、')}）· 点击一键补齐或打开规则模板`
                                            : '打开项目映射记忆与通用审计列规则模板'
                                        }
                                      >
                                        <Button
                                          size="small"
                                          type={currentTarget.fieldMappings.length === 0 ? 'primary' : 'default'}
                                          aria-label="更多智能匹配与模板选项"
                                          style={{ paddingInline: 6, position: 'relative' }}
                                          onClick={(e) => e.stopPropagation()}
                                          icon={<ChevronDown size={12} strokeWidth={2} />}
                                        >
                                          {currentMissingNotNullCols.length > 0 && (
                                            <span className="editor-btn-corner-dot" />
                                          )}
                                        </Button>
                                      </Tooltip>
                                    </Dropdown>
                                  </Space.Compact>
                                </span>
                              );

                              if (!ruleTemplatesMounted && !ruleTemplatesOpen) {
                                return splitAutoMatchTrigger;
                              }

                              return (
                                <Suspense fallback={splitAutoMatchTrigger}>
                                  <FieldRuleTemplatesPopover
                                    open={ruleTemplatesOpen}
                                    onOpenChange={setRuleTemplatesOpen}
                                    memory={projectMemory}
                                    loadingMemory={loadingMemory}
                                    targetCols={currentTargetColMetas}
                                    existingTargetCols={mappedTargetColSet}
                                    onOpenLoadMemory={() => void handleLoadProjectMemory()}
                                    onApplyTemplates={handleApplyRuleTemplates}
                                  >
                                    {splitAutoMatchTrigger}
                                  </FieldRuleTemplatesPopover>
                                </Suspense>
                              );
                            })()}

                            <Button
                              size="small"
                              icon={<Plus size={13} strokeWidth={2} />}
                              onClick={handleAddFieldRow}
                            >
                              新增
                            </Button>

                            {/* Consolidated Toolbox Menu (Batch Ops + Profiling + Unmapped Source + Clone) */}
                            <Dropdown
                              open={toolboxOpen}
                              onOpenChange={setToolboxOpen}
                              trigger={['click']}
                              placement="bottomRight"
                              menu={{
                                style: {
                                  maxHeight: 'min(360px, calc(100vh - 180px))',
                                  overflowY: 'auto',
                                },
                                items: [
                                  ...(srcColumns.length > 0
                                    ? [
                                        {
                                          key: 'unmapped-source',
                                          label: (
                                            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12 }}>
                                              <span>检查未用老表源列</span>
                                              <StatusPill tone={unmappedSourceCount > 0 ? 'amber' : 'green'} mono>
                                                {unmappedSourceCount > 0 ? `${unmappedSourceCount} 列未用` : '已全覆盖'}
                                              </StatusPill>
                                            </div>
                                          ),
                                        },
                                      ]
                                    : []),
                                  {
                                    key: 'profile-source',
                                    icon: <Activity size={13} strokeWidth={1.9} />,
                                    label: sourceProfile
                                      ? `重新采样体检源表（已画像 ${sourceProfile.sampledRows} 行）`
                                      : '源表采样画像（体检长度 / 空值 / 枚举）',
                                    disabled: profilingSource,
                                  },
                                  {
                                    key: 'clone-target',
                                    icon: <Copy size={13} strokeWidth={1.8} />,
                                    label: '克隆当前目标表页签',
                                  },
                                  { type: 'divider' },
                                  {
                                    key: 'sort-physical',
                                    icon: <ArrowUpDown size={13} strokeWidth={1.8} />,
                                    label: '按目标表物理列顺序重排',
                                    disabled: currentTarget.fieldMappings.length <= 1,
                                  },
                                  {
                                    key: 'append-unmapped',
                                    label: '一键补齐当前表全部未映射目标列',
                                  },
                                  { type: 'divider' },
                                  {
                                    key: 'notnull',
                                    label: '为所有非空列补充「空值按类型兜底」',
                                    disabled: currentTarget.fieldMappings.length === 0,
                                  },
                                  {
                                    key: 'all',
                                    label: '为全部列（非主键）补充「空值按类型兜底」',
                                    disabled: currentTarget.fieldMappings.length === 0,
                                  },
                                  {
                                    key: 'clear',
                                    label: '清除当前表全部「空值按类型兜底」',
                                    disabled: currentTarget.fieldMappings.length === 0,
                                  },
                                  { type: 'divider' },
                                  {
                                    key: 'exceed-truncate',
                                    label: '批量将字符串列设为「超长自动截断」',
                                    disabled: currentTarget.fieldMappings.length === 0,
                                  },
                                  {
                                    key: 'exceed-error',
                                    label: '批量恢复全部列为「超长按报错拦截」',
                                    disabled: currentTarget.fieldMappings.length === 0,
                                  },
                                  { type: 'divider' },
                                  {
                                    key: 'prune-empty',
                                    label: '清理未配置来源的空白映射行',
                                    danger: true,
                                    disabled: currentTarget.fieldMappings.length === 0,
                                  },
                                ],
                                onClick: ({ key }) => {
                                  setToolboxOpen(false);
                                  if (key === 'unmapped-source') {
                                    setUnmappedSourceOpen(true);
                                    return;
                                  }
                                  if (key === 'profile-source') {
                                    void handleProfileSource();
                                    return;
                                  }
                                  if (key === 'clone-target') {
                                    handleCloneCurrentTarget();
                                    return;
                                  }
                                  if (key === 'sort-physical') {
                                    handleSortByPhysicalOrder();
                                    return;
                                  }
                                  const metaMap = new Map(
                                    currentTargetColMetas.map((c) => [c.name.toLowerCase(), c])
                                  );
                                  if (key === 'append-unmapped') {
                                    const missingCols = currentTargetColMetas.filter(
                                      (c) => !mappedTargetColSet.has(c.name.toLowerCase())
                                    );
                                    if (missingCols.length === 0) {
                                      message.info('当前目标表的所有列均已在映射清单中');
                                      return;
                                    }
                                    updateDsl((d) => {
                                      missingCols.forEach((cm) => {
                                        d.targets[activeTargetIdx].fieldMappings.push({
                                          targetCol: cm.name,
                                          mode: 'DIRECT',
                                          transforms: defaultTransformsForTargetCol(cm),
                                          onExceedLen: 'ERROR',
                                        });
                                      });
                                      return d;
                                    });
                                    setFieldSearch('');
                                    setFieldFilterStatus('all');
                                    message.success(`已一键追加 ${missingCols.length} 个未映射目标列（可点顶部「撤销」恢复）`);
                                    return;
                                  }
                                  if (key === 'prune-empty') {
                                    const isRowEmpty = (row: FieldMappingSpec) => {
                                      const mode = (row.mode || 'DIRECT').toUpperCase();
                                      const hasRemark = Boolean(row.remark?.trim());
                                      const hasEffectiveSource =
                                        ((mode === 'DIRECT' || mode === 'TRANSFORM') && Boolean(row.sourceCol?.trim())) ||
                                        (mode === 'DICT' && (Boolean(row.sourceCol?.trim()) || Boolean(row.dictCode?.trim()))) ||
                                        (mode === 'EXPR' && Boolean(row.expr?.trim())) ||
                                        (mode === 'CONST' && row.constVal !== undefined && row.constVal !== '');
                                      return !hasRemark && !hasEffectiveSource;
                                    };
                                    const emptyCount = (currentTarget.fieldMappings || []).filter(isRowEmpty).length;
                                    if (emptyCount === 0) {
                                      message.info('当前表没有空白未配置的映射行');
                                      return;
                                    }
                                    Modal.confirm({
                                      title: `确认清理 ${emptyCount} 条空白映射行？`,
                                      content: '将删除未配置来源且无备注的映射行（已保留带来源或备注的待评估行，可按 Ctrl+Z 撤销）。',
                                      okText: '确认清理',
                                      cancelText: '取消',
                                      okButtonProps: { danger: true },
                                      onOk: () => {
                                        let removed = 0;
                                        updateDsl((d) => {
                                          const before = d.targets[activeTargetIdx]?.fieldMappings || [];
                                          const kept = before.filter((row) => {
                                            const empty = isRowEmpty(row);
                                            if (empty) removed += 1;
                                            return !empty;
                                          });
                                          d.targets[activeTargetIdx].fieldMappings = kept;
                                          return d;
                                        });
                                        message.info(
                                          removed > 0
                                            ? `已清理 ${removed} 条空白映射行（已保留带来源或备注的待评估行，可按 Ctrl+Z 撤销）`
                                            : '当前表没有空白未配置的映射行'
                                        );
                                      },
                                    });
                                    return;
                                  }
                                  if (key === 'exceed-truncate' || key === 'exceed-error') {
                                    let changed = 0;
                                    const nextPolicy = key === 'exceed-truncate' ? 'TRUNCATE' : 'ERROR';
                                    updateDsl((d) => {
                                      const fms = d.targets[activeTargetIdx]?.fieldMappings || [];
                                      fms.forEach((row) => {
                                        const cm = metaMap.get((row.targetCol || '').toLowerCase());
                                        if (key === 'exceed-truncate' && cm) {
                                          const ct = (cm.canonicalType || '').toUpperCase();
                                          if (ct && ct !== 'STRING' && ct !== 'TEXT') return;
                                        }
                                        if ((row.onExceedLen || 'ERROR') !== nextPolicy) {
                                          row.onExceedLen = nextPolicy;
                                          changed += 1;
                                        }
                                      });
                                      return d;
                                    });
                                    message.success(
                                      changed > 0
                                        ? `已将 ${changed} 个字段的超长策略更新为「${nextPolicy === 'TRUNCATE' ? '自动截断' : '报错拦截'}」`
                                        : '所有符合条件的字段均已处于该策略'
                                    );
                                    return;
                                  }
                                  if (key === 'clear') {
                                    const clearableCount = (currentTarget.fieldMappings || []).filter((row) => {
                                      const mode = (row.mode || 'DIRECT').toUpperCase();
                                      if (mode === 'CONST' || mode === 'DICT') return false;
                                      return Array.isArray(row.transforms) && row.transforms.some((t) => t.toUpperCase() === 'NULL_TO_DEFAULT');
                                    }).length;
                                    if (clearableCount === 0) {
                                      message.info('当前表没有需要清除的空值兜底规则');
                                      return;
                                    }
                                    Modal.confirm({
                                      title: `确认清除 ${clearableCount} 个字段的「空值按类型兜底」规则？`,
                                      content: '将从这些字段的清洗规则中移除 NULL_TO_DEFAULT（可点顶部「撤销」或 Ctrl+Z 恢复）。',
                                      okText: '确认清除',
                                      cancelText: '取消',
                                      okButtonProps: { danger: true },
                                      onOk: () => {
                                        let removedCount = 0;
                                        updateDsl((d) => {
                                          const fms = d.targets[activeTargetIdx]?.fieldMappings || [];
                                          fms.forEach((row) => {
                                            const mode = (row.mode || 'DIRECT').toUpperCase();
                                            if (mode === 'CONST' || mode === 'DICT') return;
                                            const trs = Array.isArray(row.transforms) ? [...row.transforms] : [];
                                            const next = trs.filter((t) => t.toUpperCase() !== 'NULL_TO_DEFAULT');
                                            if (next.length !== trs.length) {
                                              row.transforms = next;
                                              removedCount += 1;
                                            }
                                          });
                                          return d;
                                        });
                                        message.info(
                                          removedCount > 0
                                            ? `已清除 ${removedCount} 个字段的空值兜底规则（可点顶部「撤销」恢复）`
                                            : '当前表没有需要清除的空值兜底规则'
                                        );
                                      },
                                    });
                                    return;
                                  }
                                  let changed = 0;
                                  updateDsl((d) => {
                                    const fms = d.targets[activeTargetIdx]?.fieldMappings || [];
                                    fms.forEach((row) => {
                                      const mode = (row.mode || 'DIRECT').toUpperCase();
                                      if (mode === 'CONST' || mode === 'DICT') return;
                                      const cm = metaMap.get((row.targetCol || '').toLowerCase());
                                      const trs = Array.isArray(row.transforms) ? [...row.transforms] : [];
                                      if (cm?.primaryKey) return;
                                      if (key === 'notnull' && cm && cm.nullable !== false) return;
                                      const hasFallback = trs.some((t) =>
                                        NULL_FALLBACK_TRANSFORMS.has(t.trim().toUpperCase())
                                      );
                                      if (!hasFallback) {
                                        row.transforms = [...trs, 'NULL_TO_DEFAULT'];
                                        changed += 1;
                                      }
                                    });
                                    return d;
                                  });
                                  message.success(
                                    changed > 0
                                      ? `已为 ${changed} 个字段补充「空值按类型兜底」（文本→空格、数值→0、日期→1970-01-01）`
                                      : '所有符合条件的字段均已配置空值兜底规则'
                                  );
                                },
                              }}
                            >
                              <Button
                                size="small"
                                loading={profilingSource}
                                icon={<ShieldCheck size={13} strokeWidth={1.8} />}
                              >
                                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                                  <span>工具箱</span>
                                  {unmappedSourceCount > 0 && srcColumns.length > 0 && (
                                    <span className="editor-micro-badge is-neutral mono" title={`尚有 ${unmappedSourceCount} 个老表列未映射`}>
                                      {unmappedSourceCount}
                                    </span>
                                  )}
                                  <ChevronDown size={11} />
                                </span>
                              </Button>
                            </Dropdown>

                            {/* Consolidated Inline Live Sample Capsule (replaces 6 separate controls) */}
                            {currentTarget.fieldMappings.length > 0 && (
                              <>
                                <span className="editor-strip-sep" />
                                <Popover
                                  open={sampleControlOpen}
                                  onOpenChange={(o) => {
                                    setSampleControlOpen(o);
                                    if (o) setSampleSniperDraft(sampleSniperWhere);
                                  }}
                                  trigger="click"
                                  placement="bottomRight"
                                  content={
                                    <div style={{ width: 368, display: 'flex', flexDirection: 'column', gap: 10 }}>
                                      <div
                                        style={{
                                          display: 'flex',
                                          alignItems: 'center',
                                          justifyContent: 'space-between',
                                          paddingBottom: 8,
                                          borderBottom: '1px solid var(--border-muted)',
                                        }}
                                      >
                                        <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)' }}>
                                          行内实时样例预览
                                        </span>
                                        <Space size={8}>
                                          <Button
                                            size="small"
                                            type="text"
                                            loading={inlineSampleLoading}
                                            icon={<RefreshCw size={12} strokeWidth={1.9} />}
                                            onClick={() => {
                                              setDirtySampleMode(false);
                                              if (job?.id && dsl) {
                                                void fetchInlineSample(job.id, dsl, true);
                                              }
                                            }}
                                          >
                                            刷新样本
                                          </Button>
                                          <Switch
                                            size="small"
                                            checked={inlineSampleEnabled}
                                            onChange={(checked) => {
                                              setInlineSampleEnabled(checked);
                                              if (checked && !inlineSampleResult && job?.id && dsl) {
                                                void fetchInlineSample(job.id, dsl, false);
                                              }
                                            }}
                                          />
                                        </Space>
                                      </div>

                                      {inlineSampleEnabled ? (
                                        <>
                                          {dirtySampleMode && recentDirty && recentDirty.samples.length > 0 ? (
                                            <div
                                              style={{
                                                display: 'flex',
                                                alignItems: 'center',
                                                justifyContent: 'space-between',
                                                gap: 8,
                                                padding: '6px 8px',
                                                borderRadius: 6,
                                                background: 'var(--status-red-soft)',
                                                border: '1px solid var(--status-red-border)',
                                              }}
                                            >
                                              <Space size={6}>
                                                <StatusPill tone="red" mono>
                                                  脏样 {dirtySampleIdx + 1}/{recentDirty.samples.length}
                                                </StatusPill>
                                                <Space.Compact size="small">
                                                  <Button
                                                    size="small"
                                                    disabled={dirtySampleIdx <= 0}
                                                    icon={<ChevronLeft size={12} strokeWidth={2} />}
                                                    onClick={() => setDirtySampleIdx((i) => Math.max(0, i - 1))}
                                                  />
                                                  <Button
                                                    size="small"
                                                    disabled={dirtySampleIdx >= recentDirty.samples.length - 1}
                                                    icon={<ChevronRight size={12} strokeWidth={2} />}
                                                    onClick={() =>
                                                      setDirtySampleIdx((i) =>
                                                        Math.min(recentDirty.samples.length - 1, i + 1)
                                                      )
                                                    }
                                                  />
                                                </Space.Compact>
                                              </Space>
                                              <Button size="small" onClick={() => setDirtySampleMode(false)}>
                                                切回正常抽样
                                              </Button>
                                            </div>
                                          ) : inlineSampleLoading && !inlineSampleResult ? (
                                            <div style={{ display: 'flex', alignItems: 'center', gap: 6, padding: '8px 0', fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                              <Loader2 size={13} className="geist-spin" />
                                              <span>正在从源库拉取真实样本...</span>
                                            </div>
                                          ) : inlineSampleError ? (
                                            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-amber-text)' }}>
                                              实时样例拉取失败：{inlineSampleError}
                                            </div>
                                          ) : inlineSampleResult && inlineSampleResult.sourceRows.length === 0 ? (
                                            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                              当前查询条件下源表暂无可预览样本数据。
                                            </div>
                                          ) : inlineSampleResult && inlineSampleResult.sourceRows.length > 0 ? (
                                            <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                                              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                                                <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                                                  选择真实抽样记录（共 {inlineSampleResult.sourceRows.length} 条）
                                                </span>
                                                <Space.Compact size="small">
                                                  <Button
                                                    size="small"
                                                    disabled={inlineSampleIdx <= 0}
                                                    aria-label="上一条样例"
                                                    icon={<ChevronLeft size={12} strokeWidth={2} />}
                                                    onClick={() => setInlineSampleIdx((i) => Math.max(0, i - 1))}
                                                  />
                                                  <Button
                                                    size="small"
                                                    disabled={inlineSampleIdx >= inlineSampleResult.sourceRows.length - 1}
                                                    aria-label="下一条样例"
                                                    icon={<ChevronRight size={12} strokeWidth={2} />}
                                                    onClick={() =>
                                                      setInlineSampleIdx((i) =>
                                                        Math.min(inlineSampleResult.sourceRows.length - 1, i + 1)
                                                      )
                                                    }
                                                  />
                                                </Space.Compact>
                                              </div>
                                              <div style={{ maxHeight: 200, overflowY: 'auto', display: 'flex', flexDirection: 'column', gap: 4 }}>
                                                {inlineSampleResult.sourceRows.map((row, idx) => {
                                                  const entries = Object.entries(row || {})
                                                    .filter(([, v]) => v !== null && v !== undefined && String(v).trim() !== '')
                                                    .slice(0, 3);
                                                  const previewText = entries
                                                    .map(([k, v]) => {
                                                      const bare = k.includes('.') ? k.slice(k.indexOf('.') + 1) : k;
                                                      const sv = String(v).replace(/[\u0000\r\n]/g, ' ');
                                                      return `${bare}=${sv.length > 14 ? `${sv.slice(0, 14)}…` : sv}`;
                                                    })
                                                    .join(' · ');
                                                  const bySource = activeSampleMatchedTarget?.previewRowsBySourceRow;
                                                  const bucket = bySource ? bySource[String(idx)] : undefined;
                                                  const isSkipped = Boolean(
                                                    activeSampleMatchedTarget?.skippedSourceRows?.includes(idx)
                                                  );
                                                  const rowErr = (inlineSampleResult.errors || []).find(
                                                    (e) => e.rowIndex === idx + 1
                                                  );
                                                  const explodeCnt = bucket && bucket.length > 1 ? bucket.length : 0;
                                                  const isCur = idx === inlineSampleIdx;
                                                  return (
                                                    <button
                                                      key={idx}
                                                      type="button"
                                                      className={`job-switcher-item${isCur ? ' is-active' : ''}`}
                                                      onClick={() => {
                                                        setInlineSampleIdx(idx);
                                                      }}
                                                    >
                                                      <div style={{ minWidth: 0, flex: 1 }}>
                                                        <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                                                          <span className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-xs)' }}>
                                                            样本 #{idx + 1}
                                                          </span>
                                                          {isSkipped && (
                                                            <StatusPill tone="amber" style={{ padding: '0 5px', fontSize: 'var(--fs-2xs)' }}>
                                                              条件跳过
                                                            </StatusPill>
                                                          )}
                                                          {!isSkipped && rowErr && (
                                                            <Tooltip title={rowErr.message}>
                                                              <span>
                                                                <StatusPill tone="red" style={{ padding: '0 5px', fontSize: 'var(--fs-2xs)' }}>
                                                                  转换异常
                                                                </StatusPill>
                                                              </span>
                                                            </Tooltip>
                                                          )}
                                                          {explodeCnt > 1 && (
                                                            <StatusPill tone="violet" style={{ padding: '0 5px', fontSize: 'var(--fs-2xs)' }}>
                                                              拆出 {explodeCnt} 行
                                                            </StatusPill>
                                                          )}
                                                        </div>
                                                        <div
                                                          className="mono"
                                                          style={{
                                                            fontSize: 'var(--fs-2xs)',
                                                            color: 'var(--text-muted)',
                                                            overflow: 'hidden',
                                                            textOverflow: 'ellipsis',
                                                            whiteSpace: 'nowrap',
                                                            marginTop: 2,
                                                          }}
                                                        >
                                                          {previewText || '(空行)'}
                                                        </div>
                                                      </div>
                                                      {isCur && <StatusPill tone="blue">当前</StatusPill>}
                                                    </button>
                                                  );
                                                })}
                                              </div>
                                            </div>
                                          ) : null}

                                          {/* Embedded Sample Sniper WHERE & Pinned Rows */}
                                          <div style={{ borderTop: '1px solid var(--border-muted)', paddingTop: 8 }}>
                                            <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                                              样本狙击镜（只读 WHERE 定向抓样，无需写 WHERE）：
                                            </div>
                                            <Input
                                              size="small"
                                              className="mono"
                                              allowClear
                                              placeholder="如 ORDER_NO = '2024001' 或 AMOUNT < 0"
                                              value={sampleSniperDraft}
                                              onChange={(e) => setSampleSniperDraft(e.target.value)}
                                              onPressEnter={() => {
                                                const nextW = sampleSniperDraft.trim();
                                                setSampleSniperWhere(nextW);
                                                setDirtySampleMode(false);
                                                if (job?.id && dsl) void fetchInlineSample(job.id, dsl, true, nextW);
                                              }}
                                            />
                                            <div style={{ display: 'flex', justifyContent: 'space-between', marginTop: 6 }}>
                                              <Button
                                                size="small"
                                                disabled={!activeSampleSourceRow}
                                                icon={<Pin size={11} strokeWidth={2} />}
                                                onClick={handlePinCurrentSample}
                                              >
                                                固定当前行
                                              </Button>
                                              <Space size={6}>
                                                {sampleSniperWhere && (
                                                  <Button
                                                    size="small"
                                                    onClick={() => {
                                                      setSampleSniperDraft('');
                                                      setSampleSniperWhere('');
                                                      if (job?.id && dsl) void fetchInlineSample(job.id, dsl, true, '');
                                                    }}
                                                  >
                                                    清除条件
                                                  </Button>
                                                )}
                                                <Button
                                                  size="small"
                                                  type="primary"
                                                  onClick={() => {
                                                    const nextW = sampleSniperDraft.trim();
                                                    setSampleSniperWhere(nextW);
                                                    setDirtySampleMode(false);
                                                    if (job?.id && dsl) void fetchInlineSample(job.id, dsl, true, nextW);
                                                  }}
                                                >
                                                  定向抓样
                                                </Button>
                                              </Space>
                                            </div>
                                          </div>

                                          {pinnedSampleRows.length > 0 && (
                                            <div style={{ borderTop: '1px dashed var(--border-default)', paddingTop: 8 }}>
                                              <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                                                已固定的边界测试样本 ({pinnedSampleRows.length}) · 点击回放：
                                              </div>
                                              <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                                                {pinnedSampleRows.map((p) => (
                                                  <div
                                                    key={p.id}
                                                    style={{
                                                      display: 'flex',
                                                      alignItems: 'center',
                                                      justifyContent: 'space-between',
                                                      gap: 6,
                                                      padding: '4px 8px',
                                                      borderRadius: 6,
                                                      background: 'var(--bg-subtle)',
                                                      border: '1px solid var(--border-default)',
                                                    }}
                                                  >
                                                    <button
                                                      type="button"
                                                      className="mono"
                                                      style={{
                                                        border: 'none',
                                                        background: 'transparent',
                                                        padding: 0,
                                                        fontSize: 'var(--fs-2xs)',
                                                        color: 'var(--text-primary)',
                                                        cursor: 'pointer',
                                                        textAlign: 'left',
                                                        overflow: 'hidden',
                                                        textOverflow: 'ellipsis',
                                                        whiteSpace: 'nowrap',
                                                        flex: 1,
                                                      }}
                                                      onClick={() => void handleReplayPinnedRow(p)}
                                                    >
                                                      {p.label}
                                                    </button>
                                                    <button
                                                      type="button"
                                                      style={{ border: 'none', background: 'transparent', cursor: 'pointer', color: 'var(--text-subtle)', padding: 0 }}
                                                      onClick={() => setPinnedSampleRows((prev) => prev.filter((x) => x.id !== p.id))}
                                                    >
                                                      <X size={11} />
                                                    </button>
                                                  </div>
                                                ))}
                                              </div>
                                            </div>
                                          )}
                                        </>
                                      ) : (
                                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                          开启后将自动抽取老库真实样本并在表格右侧实时预览清洗/字典/公式转换前后结果。
                                        </div>
                                      )}
                                    </div>
                                  }
                                >
                                  <Tooltip
                                    open={sampleControlOpen ? false : undefined}
                                    title={
                                      !inlineSampleEnabled
                                        ? '行内实时样例已关闭，点击开启或配置定向抓样'
                                        : dirtySampleMode && recentDirty
                                          ? `脏数据回灌调试中（第 ${dirtySampleIdx + 1}/${recentDirty.samples.length} 条）· 点击切换或退出`
                                          : sampleSniperWhere
                                            ? `定向抓样生效中：${sampleSniperWhere} · 点击管理样本`
                                            : '行内实时样例预览 · 点击切换样本、定向抓样或开关'
                                    }
                                  >
                                    <Button
                                      size="small"
                                      className={
                                        dirtySampleMode
                                          ? 'editor-sample-capsule is-dirty'
                                          : sampleSniperWhere
                                            ? 'editor-sample-capsule is-sniper'
                                            : inlineSampleEnabled
                                              ? 'editor-sample-capsule is-on'
                                              : 'editor-sample-capsule'
                                      }
                                    >
                                      <span
                                        className="editor-sample-capsule-dot"
                                        style={{
                                          background: !inlineSampleEnabled
                                            ? 'var(--text-subtle)'
                                            : dirtySampleMode
                                              ? 'var(--status-red)'
                                              : inlineSampleError
                                                ? 'var(--status-amber)'
                                                : sampleSniperWhere
                                                  ? 'var(--accent-blue)'
                                                  : 'var(--status-green)',
                                        }}
                                      />
                                      {inlineSampleLoading && inlineSampleEnabled && !inlineSampleResult ? (
                                        <Loader2 size={11} className="geist-spin" />
                                      ) : null}
                                      <span>
                                        {!inlineSampleEnabled
                                          ? '样例'
                                          : dirtySampleMode && recentDirty
                                            ? '脏样'
                                            : sampleSniperWhere
                                              ? '狙击'
                                              : '样例'}
                                      </span>
                                      {inlineSampleEnabled && (
                                        <span className="mono" style={{ fontWeight: 600 }}>
                                          {dirtySampleMode && recentDirty
                                            ? `${dirtySampleIdx + 1}/${recentDirty.samples.length}`
                                            : inlineSampleResult && inlineSampleResult.sourceRows.length > 0
                                              ? `${inlineSampleIdx + 1}/${inlineSampleResult.sourceRows.length}`
                                              : inlineSampleError
                                                ? '!'
                                                : ''}
                                        </span>
                                      )}
                                      <ChevronDown size={11} strokeWidth={2} />
                                    </Button>
                                  </Tooltip>
                                </Popover>
                              </>
                            )}
                          </div>
                        </div>
                      )}

                      {/* (Auto-match uses floating toast; schema drift & dirty sample alerts are consolidated into the unified single-row notice bar above) */}

                      {/* (Search, filter & inline sample controls merged into Row 2 command bar above) */}

                      {/* Multi-select Batch Action Bar (in-place replacement of command bar to prevent vertical layout shift) */}
                      {mappingViewMode === 'table' && visibleSelectedFieldUids.length > 0 && (
                        <div className="fm-batch-bar is-inplace" role="region" aria-label="已选字段批量操作栏">
                          <div className="fm-batch-bar-actions">
                            <StatusPill tone="blue" mono>
                              已选 {visibleSelectedFieldUids.length} 行
                            </StatusPill>
                            <Popover
                              open={batchTransformOpen}
                              onOpenChange={(o) => {
                                setBatchTransformOpen(o);
                                if (!o) setBatchTransformsDraft([]);
                              }}
                              trigger="click"
                              placement="bottomLeft"
                              autoAdjustOverflow
                              title={<span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>为已选 {visibleSelectedFieldUids.length} 行批量追加 / 清空清洗规则</span>}
                              content={
                                <div style={{ width: 320, display: 'flex', flexDirection: 'column', gap: 10 }}>
                                  <Select
                                    size="small"
                                    mode="multiple"
                                    style={{ width: '100%' }}
                                    placeholder="选择要追加的清洗规则（如去空格/空值兜底）..."
                                    value={batchTransformsDraft}
                                    onChange={setBatchTransformsDraft}
                                    options={TRANSFORM_OPTIONS}
                                  />
                                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
                                    <Popconfirm
                                      title={`确认清空已选 ${visibleSelectedFieldUids.length} 行的清洗规则？`}
                                      okText="确认清空"
                                      cancelText="取消"
                                      okButtonProps={{ danger: true }}
                                      onConfirm={handleBatchClearTransforms}
                                    >
                                      <Button size="small" type="text" danger>
                                        清空已有清洗
                                      </Button>
                                    </Popconfirm>
                                    <Space size={6}>
                                      <Button size="small" onClick={() => setBatchTransformOpen(false)}>
                                        取消
                                      </Button>
                                      <Button
                                        size="small"
                                        type="primary"
                                        disabled={batchTransformsDraft.length === 0}
                                        onClick={() => handleBatchAddTransforms(batchTransformsDraft)}
                                      >
                                        追加到所选行
                                      </Button>
                                    </Space>
                                  </div>
                                </div>
                              }
                            >
                              <Button size="small">清洗规则</Button>
                            </Popover>

                            <Popover
                              open={batchDefaultValOpen}
                              onOpenChange={(o) => {
                                setBatchDefaultValOpen(o);
                                if (!o) setBatchDefaultValDraft('');
                              }}
                              trigger="click"
                              placement="bottomLeft"
                              autoAdjustOverflow
                              title={<span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>为已选 {visibleSelectedFieldUids.length} 行批量设置默认值 / 常量值</span>}
                              content={
                                <div style={{ width: 280, display: 'flex', flexDirection: 'column', gap: 10 }}>
                                  <Input
                                    size="small"
                                    className="mono"
                                    placeholder="输入默认值（留空则清除默认值）"
                                    value={batchDefaultValDraft}
                                    onChange={(e) => setBatchDefaultValDraft(e.target.value)}
                                    onPressEnter={handleBatchSetDefaultVal}
                                  />
                                  <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                                    提示：固定常量行将写入常量值，字典/普通行将写入默认值。
                                  </div>
                                  <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 6 }}>
                                    <Button size="small" onClick={() => setBatchDefaultValOpen(false)}>
                                      取消
                                    </Button>
                                    <Button size="small" type="primary" onClick={handleBatchSetDefaultVal}>
                                      应用到所选行
                                    </Button>
                                  </div>
                                </div>
                              }
                            >
                              <Button size="small">设默认值</Button>
                            </Popover>

                            <Dropdown
                              trigger={['click']}
                              menu={{
                                items: [
                                  {
                                    key: 'TRUNCATE',
                                    label: '设为「超长自动截断」',
                                    onClick: () => handleBatchSetExceedLen('TRUNCATE'),
                                  },
                                  {
                                    key: 'ERROR',
                                    label: '设为「超长按报错拦截」',
                                    onClick: () => handleBatchSetExceedLen('ERROR'),
                                  },
                                ],
                              }}
                            >
                              <Button size="small">
                                超长策略 <ChevronDown size={11} style={{ marginLeft: 2 }} />
                              </Button>
                            </Dropdown>

                            <Popover
                              open={batchWrapExprOpen}
                              onOpenChange={setBatchWrapExprOpen}
                              trigger="click"
                              placement="bottomLeft"
                              autoAdjustOverflow
                              title={<span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>将已选 {visibleSelectedFieldUids.length} 行批量包装为公式</span>}
                              content={
                                <div style={{ width: 320, display: 'flex', flexDirection: 'column', gap: 8 }}>
                                  <Input
                                    size="small"
                                    className="mono"
                                    value={batchWrapExprTemplate}
                                    onChange={(e) => setBatchWrapExprTemplate(e.target.value)}
                                    placeholder="使用 {{src}} 表示当前源字段或原公式"
                                    onPressEnter={handleBatchWrapExpr}
                                  />
                                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
                                    {[
                                      'trim({{src}})',
                                      "coalesce({{src}}, '')",
                                      'upper(trim({{src}}))',
                                      "string.length(str({{src}})) > 0 ? {{src}} : nil",
                                    ].map((preset) => (
                                      <button
                                        key={preset}
                                        type="button"
                                        className="route-cond-col-chip mono"
                                        style={{ fontSize: 'var(--fs-2xs)' }}
                                        onClick={() => setBatchWrapExprTemplate(preset)}
                                      >
                                        {preset}
                                      </button>
                                    ))}
                                  </div>
                                  <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 6 }}>
                                    <Button size="small" onClick={() => setBatchWrapExprOpen(false)}>取消</Button>
                                    <Button size="small" type="primary" onClick={handleBatchWrapExpr}>应用包装</Button>
                                  </div>
                                </div>
                              }
                            >
                              <Button size="small">包装公式</Button>
                            </Popover>

                            <Popover
                              open={batchReplaceOpen}
                              onOpenChange={setBatchReplaceOpen}
                              trigger="click"
                              placement="bottomLeft"
                              autoAdjustOverflow
                              title={<span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>所选行源列 / 公式批量查找替换</span>}
                              content={
                                <div style={{ width: 290, display: 'flex', flexDirection: 'column', gap: 8 }}>
                                  <Input
                                    size="small"
                                    className="mono"
                                    placeholder="查找内容（如 t0.）"
                                    value={batchFindText}
                                    onChange={(e) => setBatchFindText(e.target.value)}
                                  />
                                  <Input
                                    size="small"
                                    className="mono"
                                    placeholder="替换为（如 j1.）"
                                    value={batchReplaceText}
                                    onChange={(e) => setBatchReplaceText(e.target.value)}
                                    onPressEnter={handleBatchFindReplace}
                                  />
                                  <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 6 }}>
                                    <Button size="small" onClick={() => setBatchReplaceOpen(false)}>取消</Button>
                                    <Button size="small" type="primary" disabled={!batchFindText} onClick={handleBatchFindReplace}>执行替换</Button>
                                  </div>
                                </div>
                              }
                            >
                              <Button size="small">查找替换</Button>
                            </Popover>

                            <Popover
                              open={batchDictOpen}
                              onOpenChange={setBatchDictOpen}
                              trigger="click"
                              placement="bottomLeft"
                              autoAdjustOverflow
                              title={<span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>为所选 {visibleSelectedFieldUids.length} 行批量绑定字典</span>}
                              content={
                                <div style={{ width: 280, display: 'flex', flexDirection: 'column', gap: 8 }}>
                                  <Select
                                    size="small"
                                    showSearch
                                    style={{ width: '100%' }}
                                    placeholder="选择项目字典码表..."
                                    value={batchDictCodeDraft}
                                    onChange={setBatchDictCodeDraft}
                                    options={dictSelectOptions}
                                  />
                                  <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 6 }}>
                                    <Button size="small" onClick={() => setBatchDictOpen(false)}>取消</Button>
                                    <Button size="small" type="primary" disabled={!batchDictCodeDraft} onClick={handleBatchBindDict}>绑定字典</Button>
                                  </div>
                                </div>
                              }
                            >
                              <Button size="small">绑字典</Button>
                            </Popover>

                            {dsl.targets.length > 1 && (
                              <Popover
                                open={batchMoveTargetOpen}
                                onOpenChange={(o) => {
                                  setBatchMoveTargetOpen(o);
                                  if (o) {
                                    const otherIdx = dsl.targets.findIndex((_, i) => i !== activeTargetIdx);
                                    setBatchMoveTargetIdx(otherIdx >= 0 ? otherIdx : 0);
                                  }
                                }}
                                trigger="click"
                                placement="bottomLeft"
                                autoAdjustOverflow
                                title={<span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>复制 / 移动所选 {visibleSelectedFieldUids.length} 行到其他目标表</span>}
                                content={
                                  <div style={{ width: 290, display: 'flex', flexDirection: 'column', gap: 8 }}>
                                    <Select
                                      size="small"
                                      style={{ width: '100%' }}
                                      value={batchMoveTargetIdx}
                                      onChange={setBatchMoveTargetIdx}
                                      options={dsl.targets
                                        .map((t, i) => ({
                                          value: i,
                                          label: `${t.table || `目标表 #${i + 1}`} (${t.fieldMappings.length} 列)`,
                                          disabled: i === activeTargetIdx,
                                        }))}
                                    />
                                    <Segmented
                                      size="small"
                                      block
                                      value={batchMoveCopyOnly ? 'copy' : 'move'}
                                      onChange={(v) => setBatchMoveCopyOnly(v === 'copy')}
                                      options={[
                                        { value: 'copy', label: '复制过去（保留当前）' },
                                        { value: 'move', label: '移动过去（当前移除）' },
                                      ]}
                                    />
                                    <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 6 }}>
                                      <Button size="small" onClick={() => setBatchMoveTargetOpen(false)}>取消</Button>
                                      <Button size="small" type="primary" onClick={handleBatchTransferToTarget}>确认</Button>
                                    </div>
                                  </div>
                                }
                              >
                                <Button size="small">跨表移动</Button>
                              </Popover>
                            )}

                            <span className="fm-batch-bar-sep" aria-hidden="true" />

                            <Space.Compact size="small">
                              <Button
                                size="small"
                                icon={<Flag size={12} strokeWidth={1.9} style={{ color: 'var(--status-amber-text)' }} />}
                                onClick={() => handleBatchSetReviewStatus('PENDING')}
                              >
                                待确认
                              </Button>
                              <Button
                                size="small"
                                icon={<CheckCircle2 size={12} strokeWidth={1.9} style={{ color: 'var(--status-green-text)' }} />}
                                onClick={() => handleBatchSetReviewStatus('CONFIRMED')}
                              >
                                已确认
                              </Button>
                              <Popconfirm
                                title={`确认清空已选 ${visibleSelectedFieldUids.length} 行的字段批注？`}
                                description="将清空批注并重置为「已确认」状态（可按 Ctrl+Z 撤销）。"
                                okText="确认清空"
                                cancelText="取消"
                                okButtonProps={{ danger: true }}
                                onConfirm={handleBatchClearReviewRemarks}
                              >
                                <Tooltip title="清空所选可见行的字段批注并重置为已确认" placement="bottom">
                                  <Button
                                    size="small"
                                    icon={<Eraser size={12} strokeWidth={1.8} style={{ color: 'var(--text-muted)' }} />}
                                  >
                                    清空批注
                                  </Button>
                                </Tooltip>
                              </Popconfirm>
                            </Space.Compact>

                            <Popconfirm
                              title={`确认删除已选的 ${visibleSelectedFieldUids.length} 行字段映射？`}
                              description="删除后可通过顶部「撤销」或 Ctrl+Z 恢复。"
                              okText="确认删除"
                              cancelText="取消"
                              okButtonProps={{ danger: true }}
                              onConfirm={handleBatchDeleteSelected}
                            >
                              <Button
                                size="small"
                                danger
                                icon={<Trash2 size={12} strokeWidth={1.8} />}
                              >
                                删除
                              </Button>
                            </Popconfirm>
                          </div>

                          <Button
                            size="small"
                            type="text"
                            style={{ marginLeft: 'auto', flexShrink: 0 }}
                            icon={<X size={13} strokeWidth={2} />}
                            onClick={() => setSelectedFieldUids([])}
                          >
                            取消选择
                          </Button>
                        </div>
                      )}

                      {!currentTarget.table?.trim() && (
                        <div
                          style={{
                            margin: '10px 12px',
                            padding: '14px 18px',
                            borderRadius: 10,
                            background: 'var(--bg-surface)',
                            border: '1px solid var(--status-amber-border)',
                            boxShadow: 'var(--shadow-xs)',
                            display: 'flex',
                            alignItems: 'center',
                            justifyContent: 'space-between',
                            flexWrap: 'wrap',
                            gap: 14,
                          }}
                        >
                          <div
                            style={{
                              display: 'flex',
                              alignItems: 'flex-start',
                              gap: 12,
                              minWidth: 260,
                              flex: '1 1 320px',
                            }}
                          >
                            <div
                              style={{
                                width: 34,
                                height: 34,
                                borderRadius: 8,
                                background: 'var(--status-amber-soft)',
                                border: '1px solid var(--status-amber-border)',
                                color: 'var(--status-amber-text)',
                                display: 'inline-flex',
                                alignItems: 'center',
                                justifyContent: 'center',
                                flexShrink: 0,
                                marginTop: 1,
                              }}
                            >
                              <Database size={16} strokeWidth={1.8} />
                            </div>
                            <div style={{ minWidth: 0 }}>
                              <div
                                style={{
                                  display: 'flex',
                                  alignItems: 'center',
                                  gap: 8,
                                  flexWrap: 'wrap',
                                  marginBottom: 4,
                                }}
                              >
                                <span
                                  style={{
                                    fontWeight: 600,
                                    fontSize: 'var(--fs-sm)',
                                    color: 'var(--text-primary)',
                                  }}
                                >
                                  当前任务尚未指定目标表
                                </span>
                                <StatusPill tone="amber">待选目标表</StatusPill>
                              </div>
                              <div
                                style={{
                                  fontSize: 'var(--fs-xs)',
                                  color: 'var(--text-muted)',
                                  lineHeight: 1.55,
                                }}
                              >
                                请直接从右侧选择新库（<span className="mono">{project.targetSchema}</span>）目标表；选定后将自动加载列结构并尝试智能字段配对。
                              </div>
                            </div>
                          </div>
                          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                            <Select
                              showSearch
                              filterOption={filterDualOption}
                              optionRender={renderDualOption}
                              labelRender={renderTgtTableLabel}
                              popupMatchSelectWidth={false}
                              styles={{ popup: { root: { minWidth: 360, maxWidth: 480 } } }}
                              loading={tgtTablesLoading}
                              onOpenChange={(open) => open && refreshTgtTables()}
                              style={{ width: 340, maxWidth: '100%' }}
                              placeholder={`搜索并选择目标表（${project.targetSchema}）...`}
                              value={currentTarget.table || undefined}
                              options={tgtTableOptions}
                              onChange={(tbl) => {
                                if (tbl) {
                                  requestTableSwitch('target', tbl);
                                }
                              }}
                            />
                            <Tooltip title="强制刷新目标库表清单">
                              <Button
                                icon={<RefreshCw size={13} strokeWidth={1.8} />}
                                loading={tgtTablesLoading}
                                onClick={() => void refreshTgtTables(true, true)}
                              >
                                刷新表
                              </Button>
                            </Tooltip>
                          </div>
                        </div>
                      )}

                      {mappingViewMode === 'visual' ? (
                        <div className="vfm-shell">
                          <Suspense
                            fallback={
                              <div style={{ padding: 48, display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 8 }}>
                                <Spin />
                                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>加载可视化连线画布...</span>
                              </div>
                            }
                          >
                            <VisualFieldMapper
                              dsl={dsl}
                              activeTargetIdx={activeTargetIdx}
                              srcColumns={srcColumns}
                              targetColsMap={targetColsMap}
                              srcTableCommentMap={srcTableCommentMap}
                              tgtTableCommentMap={tgtTableCommentMap}
                              dicts={dicts}
                              validationSummary={validationSummary}
                              searchInputRef={visualSearchInputRef}
                              onSelectTargetIdx={setActiveTargetIdx}
                              onConnectField={handleVisualConnectField}
                              onUpdateFieldMapping={handleVisualUpdateField}
                              onDeleteFieldMapping={handleVisualDeleteField}
                              onJumpToTableRow={(tIdx, rIdx) => {
                                handleViewModeChange('table');
                                scrollAndFlashFieldRow(tIdx, rIdx);
                              }}
                              onOpenSmartSourcePicker={(tIdx, rIdx) => {
                                const fm = dsl.targets[tIdx]?.fieldMappings?.[rIdx];
                                if (!fm) return;
                                if (tIdx !== activeTargetIdx) {
                                  setActiveTargetIdx(tIdx);
                                }
                                handleOpenSmartSourcePicker(getRowUid(fm));
                              }}
                              onAutoMatchCurrentTarget={() => void handleAutoMatch()}
                            />
                          </Suspense>
                        </div>
                      ) : (
                        <FieldMappingGrid
                          ref={fieldGridRef}
                          rows={filteredFieldRows}
                          totalCount={currentTarget.fieldMappings.length}
                          activeTargetIdx={activeTargetIdx}
                          dsl={dsl}
                          idMapProviders={idMapProviders}
                          tableSeqEntries={tableSeqEntries}
                          onOpenSmartSourcePicker={handleOpenSmartSourcePicker}
                          sourceTableLabel={
                            dsl.source.mode === 'CUSTOM_SQL'
                              ? '自定义 SQL'
                              : dsl.source.mode === 'UNION'
                                ? `${(dsl.source.unionSources || []).length} 张合并老表`
                                : dsl.source.mode === 'JOIN'
                                  ? dsl.source.baseTable?.table
                                    ? `${dsl.source.baseTable.table} + ${(dsl.source.joins || []).length} 关联表`
                                    : '多表关联'
                                  : dsl.source.baseTable?.table || '未选老表'
                          }
                          targetTableLabel={currentTarget.table || '未选新表'}
                          selectedUidSet={selectedUidSet}
                          onToggleRowSelect={handleGridToggleRowSelect}
                          onBatchToggleRowSelect={handleGridBatchToggleRowSelect}
                          onToggleAllSelect={handleGridToggleAllSelect}
                          canDragReorder={canDragReorder}
                          onReorderRow={handleReorderFieldRow}
                          flashingRowKey={flashingRowKey}
                          newlyMatchedUids={newlyMatchedUids}
                          fieldIssuesByUid={fieldIssuesByUid}
                          srcColMetaMap={srcColMetaMap}
                          targetColMetaMap={currentTargetColMetaMap}
                          sourceProfileByCol={sourceProfileByCol}
                          srcColumnOptions={srcColumnOptions}
                          targetColumnOptions={targetColumnOptions}
                          transformOptions={TRANSFORM_OPTIONS}
                          transformShortLabelMap={TRANSFORM_SHORT_LABEL_MAP}
                          fieldModeOptions={FIELD_MODE_OPTIONS}
                          exceedLenOptions={EXCEED_LEN_OPTIONS}
                          dicts={dicts}
                          dictSelectOptions={dictSelectOptions}
                          dictLookupMap={dictLookupMap}
                          targetExprContextData={targetExprContextData}
                          exprSampleRows={exprSampleRowsMemo}
                          sampleTargetRows={exprSampleTargetRowsMemo}
                          projectId={project?.id}
                          isJoinMode={dsl.source.mode === 'JOIN'}
                          stripNul={dsl.runtimePolicy?.stripNul !== false}
                          inlineSampleEnabled={inlineSampleEnabled}
                          inlineSampleLoading={inlineSampleLoading}
                          hasSampleRows={
                            dirtySampleMode
                              ? Boolean(recentDirty && recentDirty.samples.length > 0)
                              : Boolean(inlineSampleResult && inlineSampleResult.sourceRows.length > 0)
                          }
                          activeSampleSourceRow={activeSampleSourceRow}
                          activeSampleTargetRow={activeSampleTargetRow}
                          activeSampleExplodedRows={activeSampleExplodedRows}
                          activeSampleSkippedByRoute={activeSampleSkippedByRoute}
                          sampleVersion={dirtySampleMode ? dirtySampleIdx + 1000 : inlineSampleIdx}
                          activeSampleColErrorMap={activeSampleColErrorMap}
                          allSampleSourceRows={exprSampleRowsMemo}
                          onChangeMode={handleGridChangeMode}
                          onChangeSourceCol={handleGridChangeSourceCol}
                          onChangeExpr={handleGridChangeExpr}
                          onChangeConstVal={handleGridChangeConstVal}
                          onChangeTargetCol={handleGridChangeTargetCol}
                          onChangeTransforms={handleGridChangeTransforms}
                          onChangeDictCode={handleGridChangeDictCode}
                          onChangeDefaultVal={handleGridChangeDefaultVal}
                          onChangeExceedLen={handleGridChangeExceedLen}
                          onChangeFieldReview={handleChangeFieldReview}
                          onApplyFlashFillPatch={handleGridApplyFlashFill}
                          onApplyProfileTransforms={handleGridApplyProfileTransforms}
                          onOpenQuickDict={handleGridOpenQuickDict}
                          onSuggestWidenDdl={handleSuggestWidenDdl}
                          onReportExprValidation={handleGridReportExprValidation}
                          onDictUpdated={handleDictUpdated}
                          onDuplicateRow={handleGridDuplicateRow}
                          onDeleteRow={handleGridDeleteRow}
                          onAutoMatch={handleGridAutoMatch}
                          onClearFilter={handleGridClearFilter}
                          onQuickFixIssue={handleQuickFixIssue}
                          resolveQuickFixMeta={resolveGridQuickFixMeta}
                          peerFocusMap={peerFocusMap}
                          onFocusTargetCol={handleFocusTargetCol}
                          readOnlyWatch={collabMode === 'READONLY_WATCH'}
                        />
                      )}
                    </div>
                  )}
                </>
              )}
            </div>
          </div>
        </div>
      </div>

      {/* Safe Unsaved-Changes Exit Confirmation Modal (× / mask / ESC always keeps user in editor) */}
      <Modal
        open={leaveConfirmOpen}
        title={
          leaveConfirmMode === 'autosave_failed'
            ? '当前存在未同步到服务端的修改'
            : '有未保存的映射修改'
        }
        onCancel={() => setLeaveConfirmOpen(false)}
        footer={
          <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8, flexWrap: 'wrap' }}>
            <Button onClick={() => setLeaveConfirmOpen(false)}>取消留在本页</Button>
            <Button danger onClick={handleLeaveDirect}>
              {leaveConfirmMode === 'autosave_failed' ? '仍然离开（保留本地草稿）' : '直接离开'}
            </Button>
            <Button type="primary" loading={leaveSaving} onClick={handleSaveAndLeave}>
              保存并离开
            </Button>
          </div>
        }
      >
        <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-secondary)', lineHeight: 1.6 }}>
          {leaveConfirmMode === 'autosave_failed'
            ? '刚才的自动保存暂未成功（已自动备份到浏览器本地草稿）。您可以留在本页继续排查，或点击「保存并离开」再次尝试同步，或直接离开。'
            : '离开当前编辑器前是否先将最新映射配置保存为服务端版本？直接离开也会为您暂存浏览器本地草稿。'}
        </div>
      </Modal>

      {/* Dry-Run Drawer (with Zero-Commit Sandbox Write option) */}
      {dryRunOpen && (
        <Suspense fallback={null}>
          <DryRunDrawer
            open={dryRunOpen}
            loading={dryRunLoading}
            rerunning={dryRunLoading}
            result={dryRunResult}
            sampleSize={dryRunSampleSize}
            sampleSizeOptions={DRY_RUN_SAMPLE_OPTIONS}
            onChangeSampleSize={handleChangeDryRunSampleSize}
            sandboxWrite={dryRunSandboxWrite}
            onToggleSandboxWrite={setDryRunSandboxWrite}
            sourceColComments={sourceColCommentsRecord}
            targetColComments={targetColCommentsRecord}
            targetTableComments={tgtTableCommentMap}
            fieldMappingsByTarget={fieldMappingsByTarget}
            onClose={() => setDryRunOpen(false)}
            onRerun={(overrideSandbox, overrideSize) => void handleDryRun(overrideSandbox, overrideSize)}
            onJumpToColumn={handleJumpToDryRunColumn}
          />
        </Suspense>
      )}

      {/* Quick Inline Dict Create Modal (from Data Profiler Enums or DICT row) */}
      {quickDictModal.open && (
        <Suspense fallback={null}>
          <QuickDictCreateModal
            open={quickDictModal.open}
            projectId={project.id}
            defaultDictName={quickDictModal.defaultName}
            defaultRemark={quickDictModal.defaultRemark}
            seedItems={quickDictModal.seedItems}
            onCancel={() => setQuickDictModal((prev) => ({ ...prev, open: false }))}
            onCreated={(created) => {
              handleDictUpdated(created);
              if (quickDictModal.onCreatedCallback) {
                quickDictModal.onCreatedCallback(created);
              } else {
                const rUid = quickDictModal.rowUid;
                const tIdx = quickDictModal.targetIdx ?? activeTargetIdx;
                if (rUid && created.dictCode) {
                  updateFieldByUid(tIdx, rUid, (row) => ({
                    ...row,
                    mode: 'DICT',
                    dictCode: created.dictCode,
                  }));
                }
              }
              setQuickDictModal((prev) => ({ ...prev, open: false, onCreatedCallback: undefined }));
            }}
          />
        </Suspense>
      )}

      {/* Source SQL Preview Modal */}
      <Modal
        title="源端编译 SQL 与前 10 行真实数据预览"
        open={previewOpen}
        onCancel={() => setPreviewOpen(false)}
        footer={null}
        width="min(960px, 94vw)"
      >
        {previewData && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            {previewData.disambiguatedColumns && previewData.disambiguatedColumns.length > 0 && (
              <Alert
                type="success"
                showIcon
                style={{ borderRadius: 8, fontSize: 'var(--fs-xs)' }}
                message={
                  <span>
                    已自动为{' '}
                    <strong className="mono">{previewData.disambiguatedColumns.length}</strong>{' '}
                    个多表同名字段追加表别名区分（
                    <span className="mono">
                      {previewData.disambiguatedColumns.slice(0, 6).join('、')}
                      {previewData.disambiguatedColumns.length > 6
                        ? ` 等 ${previewData.disambiguatedColumns.length} 列`
                        : ''}
                    </span>
                    ），无需手改 SELECT *
                  </span>
                }
              />
            )}
            <div>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 500 }}>
                  生成的源端查询 SQL
                </span>
                <Button
                  size="small"
                  icon={<Copy size={12} strokeWidth={1.8} />}
                  onClick={async () => {
                    const ok = await copyTextToClipboard(previewData.sql);
                    if (ok) {
                      message.success('已复制源端查询 SQL');
                    } else {
                      message.error('复制失败，请手动选中复制');
                    }
                  }}
                >
                  复制 SQL
                </Button>
              </div>
              <div className="terminal-box" style={{ maxHeight: 120, padding: '10px 14px' }}>
                {previewData.sql}
              </div>
            </div>
            <Table
              size="small"
              rowKey={(_, idx) => String(idx)}
              scroll={{ x: 'max-content', y: 340 }}
              pagination={false}
              dataSource={previewData.rows}
              columns={previewData.columns.map((c) => {
                const colMeta = srcColMetaMap.get(c.toLowerCase());
                return {
                  title: colMeta?.comment ? (
                    <Tooltip title={`${c}：${colMeta.comment}`}>
                      <div style={{ lineHeight: 1.3 }}>
                        <div className="mono">{c}</div>
                        <div
                          style={{
                            fontSize: 'var(--fs-xs)',
                            fontWeight: 400,
                            color: 'var(--text-muted)',
                            maxWidth: 150,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                        >
                          {colMeta.comment}
                        </div>
                      </div>
                    </Tooltip>
                  ) : (
                    <span className="mono">{c}</span>
                  ),
                  dataIndex: c,
                  width: 160,
                  ellipsis: true,
                  render: (v: unknown) =>
                    v === null || v === undefined ? (
                      <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                        NULL
                      </span>
                    ) : (
                      <span className="mono" style={{ fontSize: 'var(--fs-sm)' }}>
                        {String(v)}
                      </span>
                    ),
                };
              })}
            />
          </Space>
        )}
      </Modal>

      <input
        ref={editorImportInputRef}
        type="file"
        accept=".json,application/json"
        style={{ display: 'none' }}
        onChange={(e) => {
          const f = e.target.files?.[0];
          if (f) void handlePickEditorImportFile(f);
          e.target.value = '';
        }}
      />

      {Boolean(editorImportBundle) && (
        <Suspense fallback={null}>
          <EditorImportJobModal
            open={Boolean(editorImportBundle)}
            bundle={editorImportBundle!}
            fileName={editorImportFileName}
            jobIndex={editorImportJobIndex}
            onChangeJobIndex={setEditorImportJobIndex}
            rewriteSchema={editorImportRewriteSchema}
            onChangeRewriteSchema={setEditorImportRewriteSchema}
            importDicts={editorImportDicts}
            onChangeImportDicts={setEditorImportDicts}
            applying={applyingEditorImport}
            sourceSchema={project.sourceSchema}
            targetSchema={project.targetSchema}
            onCancel={() => !applyingEditorImport && setEditorImportBundle(null)}
            onOk={() => void handleApplyEditorImport()}
          />
        </Suspense>
      )}

      {/* Version Snapshot Drawer */}
      {snapOpen && (
        <Suspense fallback={null}>
          <SnapshotHistoryDrawer
            open={snapOpen}
            loading={snapshotsLoading}
            snapshots={snapshots}
            currentVersion={job.version}
            currentDsl={dsl}
            onClose={() => setSnapOpen(false)}
            onCherryPickPatch={(updater, summaryMsg) => {
              updateDsl((draft) => updater(draft));
              message.success(`${summaryMsg}（可按 Ctrl+Z 撤销）`);
            }}
            onRollback={async (s) => {
              const rolled = await api.rollbackSnapshot(job.id, s.id);
              const parsed = normalizeJobDsl(JSON.parse(rolled.dslJson || '{}'));
              syncJobStateWithDslReviewCounts(rolled, parsed);
              const canonicalJson = JSON.stringify(parsed, null, 2);
              dslRef.current = parsed;
              setDsl(parsed);
              setDebouncedDsl(parsed);
              setRawDslText(canonicalJson);
              setSerializedPayload(canonicalJson);
              lastSavedPayloadRef.current = canonicalJson;
              currentPayloadRef.current = canonicalJson;
              firstDirtyAtRef.current = null;
              undoStackRef.current = [];
              redoStackRef.current = [];
              lastEditGroupRef.current = null;
              syncHistoryMeta();
              clearLocalDraft(rolled.id);
              setPendingDraft(null);
              setAutoSaveStatus('saved');
              setLastSavedAt(formatClockTime());
              setLastSaveKind('manual');
              await Promise.all([refreshSourceColumns(project, parsed), refreshTargetColumns(project, parsed.targets)]);
              message.success(`已回滚至 v${s.version}（新版本 v${rolled.version}）`);
              setSnapOpen(false);
            }}
          />
        </Suspense>
      )}

      {/* Upstream Dependency Confirmation Modal when Running Current Job */}
      <Modal
        title="检测到当前任务配置了前置依赖任务"
        open={!!runDepConfirm}
        onCancel={() => setRunDepConfirm(null)}
        width={560}
        footer={
          runDepConfirm && (
            <Space size={8} wrap style={{ justifyContent: 'flex-end', width: '100%' }}>
              <Button onClick={() => setRunDepConfirm(null)}>取消</Button>
              <Button
                loading={runningCurrentJob}
                onClick={() => void executeCurrentBatch([runDepConfirm.currentJob.id])}
              >
                仅执行当前任务
              </Button>
              {runDepConfirm.missingEnabled.length > 0 && (
                <Button
                  type="primary"
                  loading={runningCurrentJob}
                  icon={<Play size={13} strokeWidth={2} />}
                  onClick={() =>
                    void executeCurrentBatch([
                      runDepConfirm.currentJob.id,
                      ...runDepConfirm.missingEnabled.map((j) => j.id),
                    ])
                  }
                >
                  自动带上前置依赖一起执行 ({1 + runDepConfirm.missingEnabled.length})
                </Button>
              )}
            </Space>
          )
        }
      >
        {runDepConfirm && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <Alert
              type="info"
              showIcon
              message="当前任务配置了前置依赖（下游任务需等前置任务完成后执行，如使用 idLookup 跨表关联新旧 ID 时建议同批执行）。"
            />
            <div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                当前准备执行：
              </div>
              <StatusPill tone="blue">{runDepConfirm.currentJob.jobName}</StatusPill>
            </div>
            {runDepConfirm.missingEnabled.length > 0 && (
              <div>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                  关联前置依赖任务（将优先执行，共 {runDepConfirm.missingEnabled.length} 个）：
                </div>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                  {runDepConfirm.missingEnabled.map((j) => (
                    <StatusPill key={j.id} tone="amber">
                      {j.jobName}
                    </StatusPill>
                  ))}
                </div>
              </div>
            )}
            {runDepConfirm.missingDisabled.length > 0 && (
              <Alert
                type="warning"
                showIcon
                message={`注意：前置依赖「${runDepConfirm.missingDisabled.map((j) => j.jobName).join('、')}」当前处于停用状态，不会自动带入；若需一并执行请先启用。`}
              />
            )}
          </Space>
        )}
      </Modal>

      {/* High-risk TRUNCATE confirmation modal */}
      {Boolean(truncateGuard) && (
        <Suspense fallback={null}>
          <TruncateConfirmModal
            open={Boolean(truncateGuard)}
            hits={truncateGuard?.hits || []}
            loading={runningCurrentJob}
            projectName={project.name}
            targetDsName={targetDsName}
            targetSchema={project.targetSchema}
            onCancel={() => setTruncateGuard(null)}
            onConfirm={() => {
              if (truncateGuard) {
                void runCurrentBatchConfirmed(truncateGuard.jobIds);
              }
            }}
          />
        </Suspense>
      )}

      {/* Target Column Safe Widen ALTER DDL Modal (Black-Tech 3) */}
      <Modal
        open={widenDdlModal.open}
        onCancel={() => setWidenDdlModal((prev) => ({ ...prev, open: false }))}
        width={720}
        title={
          <Space size={8}>
            <Wrench size={15} strokeWidth={2} />
            <span>目标列无损扩容 ALTER DDL 建议</span>
            {widenDdlModal.result?.dialect && (
              <StatusPill tone="blue" mono>
                {widenDdlModal.result.dialect}
              </StatusPill>
            )}
          </Space>
        }
        footer={
          <Space size={8}>
            <Button onClick={() => setWidenDdlModal((prev) => ({ ...prev, open: false }))}>关闭</Button>
            {widenDdlModal.result?.combinedSql && (
              <Button
                type="primary"
                icon={<Copy size={12} strokeWidth={2} />}
                onClick={async () => {
                  const ok = await copyTextToClipboard(widenDdlModal.result!.combinedSql);
                  if (ok) message.success('已复制目标库无损扩容 ALTER DDL，可交由 DBA 或在 DDL 工具执行');
                }}
              >
                复制全部扩容 SQL
              </Button>
            )}
          </Space>
        }
      >
        {widenDdlModal.loading ? (
          <div style={{ padding: 40, display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 8 }}>
            <Spin />
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              正在根据目标库方言与画像实测长度生成安全扩容 DDL...
            </span>
          </div>
        ) : widenDdlModal.result ? (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <Alert
              type="info"
              showIcon
              style={{ borderRadius: 8, fontSize: 'var(--fs-xs)' }}
              message="相比静默截断（TRUNCATE）丢失业务内容，建议在目标库执行下方无损扩容语句后再迁移（系统已按实测最大长度 ×1.35 向上取整留出安全余量）。"
            />
            <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
              {widenDdlModal.result.items.map((it) => (
                <div
                  key={`${it.targetTable}.${it.targetCol}`}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    padding: '6px 10px',
                    borderRadius: 6,
                    background: 'var(--bg-subtle)',
                    border: '1px solid var(--border-default)',
                    fontSize: 'var(--fs-xs)',
                  }}
                >
                  <span className="mono" style={{ fontWeight: 600 }}>
                    {it.targetTable}.{it.targetCol}
                  </span>
                  <Space size={6}>
                    <StatusPill tone="red" mono>
                      {it.currentType} (实测 {it.measuredLen})
                    </StatusPill>
                    <ArrowRight size={11} color="var(--text-subtle)" />
                    <StatusPill tone="green" mono>
                      {it.suggestedType}
                    </StatusPill>
                  </Space>
                </div>
              ))}
            </div>
            <div className="terminal-box" style={{ maxHeight: 260, padding: '12px 14px', whiteSpace: 'pre-wrap' }}>
              {widenDdlModal.result.combinedSql}
            </div>
          </Space>
        ) : null}
      </Modal>

      {/* Unmapped Source Columns Leak-Prevention Drawer */}
      {unmappedSourceOpen && (
        <Suspense fallback={null}>
          <UnmappedSourceDrawer
            open={unmappedSourceOpen}
            onClose={() => setUnmappedSourceOpen(false)}
            targetTableName={currentTarget?.table}
            allSourceCols={srcColumns}
            usedSourceColsLower={allTargetsUsedSourceColsLower}
            sourceProfileByCol={sourceProfileByCol}
            isSingleMode={dsl.source.mode === 'SINGLE'}
            onMapSourceCol={handleMapUnmappedSourceCol}
            onMapAllUnmapped={handleMapAllUnmappedSourceCols}
          />
        </Suspense>
      )}

      {/* Vertical Merge (UNION ALL) Smart Field Alignment Modal */}
      {unionAlignOpen && (
        <Suspense fallback={null}>
          <UnionAlignModal
            open={unionAlignOpen}
            onClose={() => setUnionAlignOpen(false)}
            unionSources={dsl.source.unionSources || []}
            unionTableColsMap={unionTableColsMap}
            existingUnionColumns={dsl.source.unionColumns}
            targetTableName={currentTarget?.table}
            targetColumns={currentTargetColMetas}
            sourceDbType={sourceDbType}
            onApply={handleApplyUnionColumns}
          />
        </Suspense>
      )}

      {/* Table Switch Safety Confirmation Modal (Source Base Table or Target Table) */}
      <Modal
        open={Boolean(tableSwitchConfirm)}
        title={
          tableSwitchConfirm?.kind === 'source_base'
            ? '切换老表来源表确认'
            : '切换新表目标表确认'
        }
        onCancel={() => !tableSwitchBusy && setTableSwitchConfirm(null)}
        width={520}
        footer={
          tableSwitchConfirm && (
            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8, flexWrap: 'wrap' }}>
              <Button disabled={tableSwitchBusy} onClick={() => setTableSwitchConfirm(null)}>
                取消
              </Button>
              <Button
                loading={tableSwitchBusy}
                onClick={() =>
                  void executeTableSwitch(tableSwitchConfirm.kind, tableSwitchConfirm.nextTable, false)
                }
              >
                仅切换表
              </Button>
              <Button
                type="primary"
                loading={tableSwitchBusy}
                icon={<Sparkles size={13} strokeWidth={1.9} />}
                onClick={() =>
                  void executeTableSwitch(tableSwitchConfirm.kind, tableSwitchConfirm.nextTable, true)
                }
              >
                清空并重新智能匹配
              </Button>
            </div>
          )
        }
      >
        {tableSwitchConfirm && (
          <Space direction="vertical" size={10} style={{ width: '100%' }}>
            <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-secondary)', lineHeight: 1.6 }}>
              即将将{tableSwitchConfirm.kind === 'source_base' ? '老表主来源表' : '当前目标表'}从{' '}
              <span className="code-inline">{tableSwitchConfirm.prevTable}</span> 切换为{' '}
              <span className="code-inline">{tableSwitchConfirm.nextTable}</span>。
            </div>
            <Alert
              type="warning"
              showIcon
              style={{ borderRadius: 8, fontSize: 'var(--fs-xs)' }}
              message={`当前已存在 ${tableSwitchConfirm.mappingCount} 条字段映射规则。选择「仅切换表」将保留原有映射行供手工调整；选择「清空并重新智能匹配」将按新表结构重新生成映射（均支持 Ctrl+Z 撤销）。`}
            />
          </Space>
        )}
      </Modal>
      {smartPickerUid && dsl && currentTarget && (() => {
        const pickerFieldIdx = currentTarget.fieldMappings.findIndex(
          (f) => getRowUid(f) === smartPickerUid
        );
        if (pickerFieldIdx < 0) return null;
        const pickerField = currentTarget.fieldMappings[pickerFieldIdx];
        const pickerTgtMeta = pickerField.targetCol?.trim()
          ? currentTargetColMetaMap.get(pickerField.targetCol.trim().toLowerCase())
          : undefined;
        return (
          <Suspense fallback={null}>
            <SmartSourcePicker
              open
              dsl={dsl}
              targetIdx={activeTargetIdx}
              fieldIdx={pickerFieldIdx}
              field={pickerField}
              currentJobCode={job?.jobCode}
              currentJobName={job?.jobName}
              targetSchema={currentTarget.schema || project?.targetSchema}
              sourceSchema={dsl.source?.baseTable?.schema || project?.sourceSchema}
              targetTableName={currentTarget.table || ''}
              targetColMeta={pickerTgtMeta}
              srcColumns={srcColumns}
              targetTables={tgtTables}
              sourceTables={srcTables}
              targetColsMap={targetColsMap}
              idMapProviders={idMapProviders}
              tableSeqEnabled={tableSeqEnabled}
              tableSeqEntries={tableSeqEntries}
              exprContextData={targetExprContextData}
              exprSampleRows={exprSampleRowsMemo}
              dicts={dicts}
              dictLookupMap={dictLookupMap}
              sampleTargetRows={exprSampleTargetRowsMemo}
              projectId={project?.id}
              loadTargetTableColumns={loadTargetTableColumns}
              loadSourceTableColumns={loadSourceTableColumns}
              onOpenTableSeqModal={() => setTableSeqOpen(true)}
              onEnableParentIdMapping={handleEnableParentIdMapping}
              onSwitchToDict={handleSwitchToDictFromPicker}
              onOpenQuickDict={handlePickerOpenQuickDict}
              onApply={handleApplyFieldIntent}
              onClose={() => setSmartPickerUid(null)}
            />
          </Suspense>
        );
      })()}
      {tableSeqOpen && (
        <Suspense fallback={null}>
          <TableSequenceModal
            open={tableSeqOpen}
            project={project}
            onClose={() => setTableSeqOpen(false)}
            onSaved={(saved, entries) => {
              setTableSeqEnabled(Boolean(saved.enabled));
              setTableSeqEntries(saved.enabled ? entries : []);
              setProject((prev) => {
                if (!prev) return prev;
                try {
                  const parsed = prev.globalConfigJson ? JSON.parse(prev.globalConfigJson) : {};
                  parsed.tableSequence = saved;
                  return { ...prev, globalConfigJson: JSON.stringify(parsed) };
                } catch {
                  return prev;
                }
              });
            }}
          />
        </Suspense>
      )}
      {conflictModalOpen && (
        <Suspense fallback={null}>
          <CollabConflictMergeModal
            open={conflictModalOpen}
            conflict={versionConflict}
            localDsl={dsl}
            baseDsl={baseDslForConflict}
            merging={conflictMerging}
            onCancel={() => setConflictModalOpen(false)}
            onConfirmMerge={handleConfirmConflictMerge}
          />
        </Suspense>
      )}
    </div>
  );
}
