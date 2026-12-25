import React, { Suspense, lazy, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  AutoComplete,
  Button,
  Checkbox,
  Col,
  Empty,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Radio,
  Row,
  Segmented,
  Select,
  Space,
  Spin,
  Tooltip,
  message,
} from 'antd';
import {
  AlertTriangle,
  ArrowDown,
  ArrowUp,
  BookOpen,
  CheckCircle2,
  Code2,
  Columns3,
  Database,
  Hash,
  KeyRound,
  Link2,
  Plus,
  Search,
  Sparkles,
  Trash2,
  Zap,
} from 'lucide-react';
import type {
  ColumnMeta,
  EnableIdMappingReq,
  FieldMappingSpec,
  IdMapProviderVo,
  MappingJobDsl,
  TableSequenceEntry,
  TableSummary,
} from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import {
  buildColumnSelectOptions,
  buildTableSelectOptions,
  createTableLabelRender,
  filterDualOption,
  formatColumnType,
  matchesFuzzyFields,
  renderDualOption,
  type DualSelectOption,
} from '../ui/MetaSelectOptions';
import {
  extractSelectProjections,
  extractSqlTableRefs,
  type ExpressionCompletionContextData,
  type ExprSourceColumn,
} from './expressionCompletions';
import {
  buildDslCtxIndex,
  decodeFieldIntent,
  discoverReusableLookups,
  discoverShareableSplitFields,
  type ApplyFieldIntentOptions,
  type IdGenType,
  type LookupCondition,
  type ShareableSplitField,
  type SourceIntent,
} from './sourceIntentCodec';
import {
  PickerHelpIcon,
  PickerSelectionGuideTrigger,
  getGenCardHelpKey,
  getTabHelpKey,
} from './SmartSourcePickerHelp';

const ExpressionEditor = lazy(() => import('./ExpressionEditor'));
const SqlCodeEditor = lazy(() => import('./SqlCodeEditor'));

type PickerTab = 'DIRECT' | 'PARENT_PK' | 'TARGET_LOOKUP' | 'SOURCE_LOOKUP' | 'ID_GEN' | 'CONST_EXPR';

export interface SmartSourcePickerProps {
  open: boolean;
  dsl: MappingJobDsl;
  targetIdx: number;
  fieldIdx: number;
  field: FieldMappingSpec;
  currentJobCode?: string;
  currentJobName?: string;
  targetSchema?: string;
  sourceSchema?: string;
  targetTableName: string;
  targetColMeta?: ColumnMeta;
  srcColumns: ExprSourceColumn[];
  targetTables: TableSummary[];
  sourceTables: TableSummary[];
  targetColsMap?: Record<string, ColumnMeta[]>;
  idMapProviders: IdMapProviderVo[];
  tableSeqEnabled: boolean;
  tableSeqEntries: TableSequenceEntry[];
  exprContextData: ExpressionCompletionContextData;
  exprSampleRows?: Record<string, unknown>[];
  projectId?: string;
  loadTargetTableColumns?: (tableName: string, schema?: string) => Promise<ExprSourceColumn[]>;
  loadSourceTableColumns?: (tableName: string, schema?: string) => Promise<ExprSourceColumn[]>;
  onOpenTableSeqModal: () => void;
  onEnableParentIdMapping: (parentJobId: string, req: EnableIdMappingReq) => Promise<IdMapProviderVo | null>;
  onSwitchToDict: (sourceCol?: string) => void;
  onApply: (intent: SourceIntent, opts: ApplyFieldIntentOptions) => void;
  onClose: () => void;
}

const TAB_ITEMS: Array<{ id: PickerTab; label: string; desc: string; icon: React.ReactNode }> = [
  { id: 'DIRECT', label: '老表字段', desc: '直接取老表列', icon: <Columns3 size={14} strokeWidth={1.9} /> },
  { id: 'PARENT_PK', label: '关联主表ID', desc: '取主表新主键', icon: <KeyRound size={14} strokeWidth={1.9} /> },
  { id: 'TARGET_LOOKUP', label: '查新库表', desc: '从新库查值', icon: <Search size={14} strokeWidth={1.9} /> },
  { id: 'SOURCE_LOOKUP', label: '查老库表', desc: '从老库查值', icon: <Database size={14} strokeWidth={1.9} /> },
  { id: 'ID_GEN', label: '自动生成ID', desc: '序列表 / 自增', icon: <Hash size={14} strokeWidth={1.9} /> },
  { id: 'CONST_EXPR', label: '固定值 / 公式', desc: '常量与自定义', icon: <Code2 size={14} strokeWidth={1.9} /> },
];

const GEN_MODE_CARDS: Array<{ id: IdGenType; title: string; desc: string; badge?: string }> = [
  { id: 'TABLE_SEQ', title: '业务序列表', desc: '带前缀补零，迁完自动更新' },
  { id: 'SEQ_NEXT', title: '纯数字自增', desc: '按表连续递增' },
  { id: 'SNOWFLAKE', title: '雪花 ID', desc: '全局唯一长数字' },
  { id: 'UUID7_32', title: '32位有序 UUIDv7', desc: '按时间递增，百万行写主键不裂页', badge: '推荐' },
  { id: 'UUID32', title: '32位 UUID', desc: '无连字符紧凑随机ID' },
  { id: 'UUID', title: '36位 UUID', desc: '标准带连字符随机ID' },
];

interface LookupDraftState {
  visualOrSql: 'VISUAL' | 'SQL';
  table: string;
  schema: string;
  conditions: LookupCondition[];
  orderByCol: string;
  orderDir: 'ASC' | 'DESC';
  returnCol: string;
  defaultVal: string;
  defaultValIsNumeric?: boolean;
  autoDep: boolean;
  sqlText: string;
  sqlArgs: string[];
  sqlIsRow: boolean;
}

function createEmptyLookupDraft(fallbackSrcCol: string): LookupDraftState {
  return {
    visualOrSql: 'VISUAL',
    table: '',
    schema: '',
    conditions: [{ col: '', valType: 'SOURCE_COL', val: fallbackSrcCol }],
    orderByCol: '',
    orderDir: 'DESC',
    returnCol: '',
    defaultVal: '',
    defaultValIsNumeric: undefined,
    autoDep: true,
    sqlText: '',
    sqlArgs: [],
    sqlIsRow: true,
  };
}

/** Count unquoted `?` parameter placeholders in SQL (ignores string literals and -- / /* *\/ comments). */
function countSqlPlaceholders(sql: string): number {
  if (!sql) return 0;
  let count = 0;
  let i = 0;
  const len = sql.length;
  while (i < len) {
    const ch = sql[i];
    const next = i + 1 < len ? sql[i + 1] : '';
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < len && sql[i] !== '\n') i++;
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < len && !(sql[i] === '*' && sql[i + 1] === '/')) i++;
      i += 2;
      continue;
    }
    if (ch === "'") {
      i++;
      while (i < len) {
        if (sql[i] === "'") {
          if (sql[i + 1] === "'") i += 2;
          else {
            i++;
            break;
          }
        } else {
          i++;
        }
      }
      continue;
    }
    if (ch === '?') count++;
    i++;
  }
  return count;
}

function scoreNameSimilarity(a?: string, b?: string): number {
  if (!a || !b) return 0;
  const na = a.toLowerCase().replace(/[^a-z0-9]/g, '');
  const nb = b.toLowerCase().replace(/[^a-z0-9]/g, '');
  if (!na || !nb) return 0;
  if (na === nb) return 100;
  if (na.includes(nb) || nb.includes(na)) return 70;
  const tokA = a.toLowerCase().split(/[_\-\s]+/).filter((t) => t.length >= 2 && !['t', 'tb', 'tbl', 'old', 'new', 'id', 'no', 'code', 'biz'].includes(t));
  const tokB = b.toLowerCase().split(/[_\-\s]+/).filter((t) => t.length >= 2 && !['t', 'tb', 'tbl', 'old', 'new', 'id', 'no', 'code', 'biz'].includes(t));
  let hits = 0;
  tokA.forEach((t) => {
    if (tokB.some((tb) => tb === t || tb.includes(t) || t.includes(tb))) hits++;
  });
  return hits * 30;
}

type CanonicalTypeFamily = 'STRING' | 'NUMBER' | 'DATETIME' | 'BOOLEAN' | 'BINARY' | 'OTHER';

function classifyCanonicalTypeFamily(
  col?: Pick<ExprSourceColumn, 'canonicalType' | 'nativeType'>
): CanonicalTypeFamily | null {
  if (!col) return null;
  const raw = (col.canonicalType || col.nativeType || '').trim().toUpperCase();
  if (!raw) return null;
  if (
    raw === 'STRING' ||
    raw === 'TEXT' ||
    raw === 'CLOB' ||
    raw === 'CHAR' ||
    raw === 'VARCHAR' ||
    raw === 'NVARCHAR' ||
    raw === 'JSON' ||
    raw === 'UUID' ||
    /CHAR|TEXT|CLOB|STRING/.test(raw)
  ) {
    return 'STRING';
  }
  if (
    raw === 'INT' ||
    raw === 'INTEGER' ||
    raw === 'BIGINT' ||
    raw === 'SMALLINT' ||
    raw === 'TINYINT' ||
    raw === 'LONG' ||
    raw === 'DECIMAL' ||
    raw === 'NUMERIC' ||
    raw === 'NUMBER' ||
    raw === 'DOUBLE' ||
    raw === 'FLOAT' ||
    /INT|DEC|NUM|FLOAT|DOUBLE|LONG|SHORT|REAL|MONEY/.test(raw)
  ) {
    return 'NUMBER';
  }
  if (raw === 'DATE' || raw === 'TIME' || raw === 'TIMESTAMP' || raw === 'DATETIME' || /DATE|TIME/.test(raw)) {
    return 'DATETIME';
  }
  if (raw === 'BOOLEAN' || raw === 'BOOL' || raw === 'BIT') {
    return 'BOOLEAN';
  }
  if (raw === 'BINARY' || raw === 'BLOB' || raw === 'BYTES' || /BLOB|BIN|BYTEA|RAW/.test(raw)) {
    return 'BINARY';
  }
  return 'OTHER';
}

function getDefaultSourcePk(dsl: MappingJobDsl, srcColumns: ExprSourceColumn[]): string {
  const isJoin = dsl.source?.mode === 'JOIN';
  const alias = dsl.source?.baseTable?.alias || 't0';
  const basePks = dsl.source?.baseTable?.pkColumns || [];
  if (basePks.length > 0 && basePks[0]) {
    return isJoin && !basePks[0].includes('.') ? `${alias}.${basePks[0]}` : basePks[0];
  }
  const pkMeta = srcColumns.find((c) => c.primaryKey);
  if (pkMeta) return pkMeta.name;
  return srcColumns[0]?.name || 'ID';
}

export default function SmartSourcePicker({
  open,
  dsl,
  targetIdx,
  fieldIdx,
  field,
  currentJobCode,
  currentJobName,
  targetSchema,
  sourceSchema,
  targetTableName,
  targetColMeta,
  srcColumns,
  targetTables,
  sourceTables,
  targetColsMap,
  idMapProviders,
  tableSeqEnabled,
  tableSeqEntries,
  exprContextData,
  exprSampleRows,
  projectId,
  loadTargetTableColumns,
  loadSourceTableColumns,
  onOpenTableSeqModal,
  onEnableParentIdMapping,
  onSwitchToDict,
  onApply,
  onClose,
}: SmartSourcePickerProps) {
  const searchInputRef = useRef<HTMLInputElement | null>(null);
  const userClearedParentRef = useRef(false);

  const dslCtxIndex = useMemo(() => (open ? buildDslCtxIndex(dsl) : undefined), [open, dsl]);

  const initialIntent = useMemo(
    () => decodeFieldIntent(dsl, targetIdx, fieldIdx, field, idMapProviders, dslCtxIndex),
    [dsl, targetIdx, fieldIdx, field, idMapProviders, dslCtxIndex]
  );

  const isSplitJob = (dsl.targets?.length || 0) > 1;
  const isCurrentTargetRowExplode = Boolean(dsl.targets?.[targetIdx]?.rowExplode?.enabled);

  // Discover all shareable fields across sibling non-exploded target tables (supports 1:2, 1:3+, ID_GEN & formulas)
  const splitDiscovery = useMemo(
    () =>
      open
        ? discoverShareableSplitFields(
            dsl,
            targetIdx,
            fieldIdx,
            targetColsMap,
            idMapProviders,
            field.targetCol,
            dslCtxIndex
          )
        : { candidates: [], excludedExplodeTables: [] },
    [open, dsl, targetIdx, fieldIdx, targetColsMap, idMapProviders, field.targetCol, dslCtxIndex]
  );

  const shareableSplitFields = splitDiscovery.candidates;
  const excludedExplodeTables = splitDiscovery.excludedExplodeTables;

  const genShareCandidates = useMemo(
    () => shareableSplitFields.filter((c) => c.category === 'ID_GEN'),
    [shareableSplitFields]
  );
  const formulaShareCandidates = useMemo(
    () => shareableSplitFields.filter((c) => c.category !== 'ID_GEN'),
    [shareableSplitFields]
  );
  const quickShareCandidates = useMemo(
    () => (genShareCandidates.length > 0 ? genShareCandidates : shareableSplitFields).slice(0, 3),
    [genShareCandidates, shareableSplitFields]
  );

  const [showFormulaSplitCandidates, setShowFormulaSplitCandidates] = useState(false);

  const otherProviders = useMemo(() => {
    const colHint = field.sourceCol || field.targetCol || '';
    return idMapProviders
      .filter((p) => !currentJobCode || p.jobCode.toLowerCase() !== currentJobCode.toLowerCase())
      .map((p) => {
        const score =
          Math.max(
            scoreNameSimilarity(colHint, p.primaryTargetTable),
            scoreNameSimilarity(colHint, p.sourceTable),
            scoreNameSimilarity(colHint, p.jobName)
          ) + (p.idMappingEnabled ? 25 : 0);
        return { provider: p, score };
      })
      .sort((a, b) => b.score - a.score || Number(b.provider.idMappingEnabled) - Number(a.provider.idMappingEnabled));
  }, [idMapProviders, currentJobCode, field.sourceCol, field.targetCol]);

  const sortedSeqEntries = useMemo(() => {
    return [...tableSeqEntries].sort(
      (a, b) => scoreNameSimilarity(targetTableName, b.code) - scoreNameSimilarity(targetTableName, a.code)
    );
  }, [tableSeqEntries, targetTableName]);

  const reusableTargetLookups = useMemo(
    () => (open ? discoverReusableLookups(dsl, 'TARGET_LOOKUP', targetIdx, fieldIdx, dslCtxIndex) : []),
    [open, dsl, targetIdx, fieldIdx, dslCtxIndex]
  );
  const reusableSourceLookups = useMemo(
    () => (open ? discoverReusableLookups(dsl, 'SOURCE_LOOKUP', targetIdx, fieldIdx, dslCtxIndex) : []),
    [open, dsl, targetIdx, fieldIdx, dslCtxIndex]
  );

  // Picker local form state
  const [tab, setTab] = useState<PickerTab>('DIRECT');
  const [colSearch, setColSearch] = useState('');

  // PARENT_PK state
  const [parentJobId, setParentJobId] = useState<string>('');
  const [parentDomainManual, setParentDomainManual] = useState<string>('');
  const [parentLocalCol, setParentLocalCol] = useState<string>('');
  const [parentTrimKey, setParentTrimKey] = useState(false);
  const [parentDefaultVal, setParentDefaultVal] = useState('');
  const [parentDefaultValIsNumeric, setParentDefaultValIsNumeric] = useState<boolean | undefined>(undefined);
  const [parentAutoDep, setParentAutoDep] = useState(true);
  const [enablingParent, setEnablingParent] = useState(false);
  const [enableOldKeyOverride, setEnableOldKeyOverride] = useState('');
  const [parentSrcCols, setParentSrcCols] = useState<ExprSourceColumn[]>([]);
  const [parentSrcColsLoading, setParentSrcColsLoading] = useState(false);

  // LOOKUP state — strictly isolated between TARGET_LOOKUP and SOURCE_LOOKUP
  const [targetLkp, setTargetLkp] = useState<LookupDraftState>(() => createEmptyLookupDraft(''));
  const [sourceLkp, setSourceLkp] = useState<LookupDraftState>(() => createEmptyLookupDraft(''));
  const [targetLkpCols, setTargetLkpCols] = useState<ExprSourceColumn[]>([]);
  const [targetLkpColsLoading, setTargetLkpColsLoading] = useState(false);
  const [sourceLkpCols, setSourceLkpCols] = useState<ExprSourceColumn[]>([]);
  const [sourceLkpColsLoading, setSourceLkpColsLoading] = useState(false);
  const [targetSqlTableCols, setTargetSqlTableCols] = useState<ExprSourceColumn[]>([]);
  const [sourceSqlTableCols, setSourceSqlTableCols] = useState<ExprSourceColumn[]>([]);
  const [sharedEditScope, setSharedEditScope] = useState<'SELF_ONLY' | 'ALL_SHARED'>('SELF_ONLY');

  // ID_GEN state
  const [genType, setGenType] = useState<IdGenType>('TABLE_SEQ');
  const [genSeqCode, setGenSeqCode] = useState('');
  const [genPadWidth, setGenPadWidth] = useState<number | null>(null);
  const [genSeqTargetTable, setGenSeqTargetTable] = useState('');
  const [genExpose, setGenExpose] = useState(false);
  const [genOldKeyCol, setGenOldKeyCol] = useState('');
  const [genTrimOldKey, setGenTrimOldKey] = useState(false);
  const [genDomain, setGenDomain] = useState('');

  // CONST / EXPR state
  const [constOrExpr, setConstOrExpr] = useState<'CONST' | 'EXPR'>('EXPR');
  const [constVal, setConstVal] = useState('');
  const [rawExpr, setRawExpr] = useState('');

  const defaultSourcePk = useMemo(() => getDefaultSourcePk(dsl, srcColumns), [dsl, srcColumns]);

  const exprTargetColMeta = useMemo(
    () =>
      targetColMeta
        ? {
            name: targetColMeta.name,
            dataType: targetColMeta.nativeType || targetColMeta.canonicalType,
            length: targetColMeta.length,
            maxByteLen:
              targetColMeta.length && targetColMeta.length > 0 && targetColMeta.charUsed === 'B'
                ? targetColMeta.length
                : undefined,
          }
        : null,
    [targetColMeta]
  );

  // Re-initialize form whenever modal opens for a field
  useEffect(() => {
    if (!open) return;
    setColSearch('');
    setSharedEditScope('SELF_ONLY');
    setParentAutoDep(true);
    userClearedParentRef.current = false;
    setShowFormulaSplitCandidates(
      genShareCandidates.length === 0 ||
        (initialIntent.kind === 'SHARED_SPLIT_PK' && initialIntent.sourceKind !== 'ID_GEN')
    );

    const it = initialIntent;
    const fallbackSrcCol =
      (it.kind === 'DIRECT' && it.sourceCol) ||
      field.sourceCol ||
      srcColumns.find((c) => c.name.toLowerCase() === (field.targetCol || '').toLowerCase())?.name ||
      srcColumns[0]?.name ||
      '';

    // Default tab
    let nextTab: PickerTab = 'DIRECT';
    if (it.kind === 'UNMAPPED') {
      if (field.mode === 'EXPR' || field.mode === 'CONST') {
        nextTab = 'CONST_EXPR';
      } else {
        nextTab = 'DIRECT';
      }
    } else if (it.kind === 'DIRECT') {
      nextTab = 'DIRECT';
    } else if (it.kind === 'PARENT_PK' || it.kind === 'SHARED_SPLIT_PK') {
      nextTab = 'PARENT_PK';
    } else if (it.kind === 'TARGET_LOOKUP' || it.kind === 'TARGET_LOOKUP_SQL') {
      nextTab = 'TARGET_LOOKUP';
    } else if (it.kind === 'SOURCE_LOOKUP' || it.kind === 'SOURCE_LOOKUP_SQL') {
      nextTab = 'SOURCE_LOOKUP';
    } else if (it.kind === 'ID_GEN') {
      nextTab = 'ID_GEN';
    } else {
      nextTab = 'CONST_EXPR';
    }
    setTab(nextTab);

    // Init PARENT_PK — NEVER overwrite unmatched manual domain or SHARED_SPLIT_PK with otherProviders[0]
    if (it.kind === 'PARENT_PK') {
      const domLower = (it.domain || '').trim().toLowerCase();
      const matchedEnabled = domLower
        ? otherProviders.find(
            (x) =>
              x.provider.idMappingEnabled &&
              x.provider.domain &&
              x.provider.domain.trim().toLowerCase() === domLower
          )
        : undefined;
      setParentJobId(it.parentJobId || matchedEnabled?.provider.jobId || '');
      setParentDomainManual(it.domain || '');
      setParentLocalCol(it.localCol || fallbackSrcCol);
      setParentTrimKey(Boolean(it.trimKey));
      setParentDefaultVal(it.defaultVal ?? '');
      setParentDefaultValIsNumeric(it.defaultValIsNumeric);
    } else if (it.kind === 'SHARED_SPLIT_PK') {
      setParentJobId('');
      setParentDomainManual('');
      setParentLocalCol(fallbackSrcCol);
      setParentTrimKey(false);
      setParentDefaultVal('');
      setParentDefaultValIsNumeric(undefined);
    } else {
      setParentJobId(otherProviders[0]?.provider.jobId || '');
      setParentDomainManual('');
      setParentLocalCol(fallbackSrcCol);
      setParentTrimKey(false);
      setParentDefaultVal('');
      setParentDefaultValIsNumeric(undefined);
    }
    setEnableOldKeyOverride('');

    // Init LOOKUP (isolated per DB side)
    const emptyLkp = createEmptyLookupDraft(fallbackSrcCol);
    setTargetLkpCols([]);
    setSourceLkpCols([]);
    setTargetSqlTableCols([]);
    setSourceSqlTableCols([]);

    if (it.kind === 'TARGET_LOOKUP') {
      setTargetLkp({
        visualOrSql: 'VISUAL',
        table: it.table || '',
        schema: it.schema || '',
        conditions:
          it.conditions.length > 0
            ? it.conditions.map((c) => ({ ...c }))
            : [{ col: '', valType: 'SOURCE_COL', val: fallbackSrcCol }],
        orderByCol: it.orderByCol || '',
        orderDir: it.orderDir || 'DESC',
        returnCol: it.returnCol || '',
        defaultVal: it.defaultVal ?? '',
        defaultValIsNumeric: it.defaultValIsNumeric,
        autoDep: true,
        sqlText: '',
        sqlArgs: [],
        sqlIsRow: true,
      });
      setSourceLkp(emptyLkp);
    } else if (it.kind === 'TARGET_LOOKUP_SQL') {
      setTargetLkp({
        visualOrSql: 'SQL',
        table: it.tableHint || '',
        schema: '',
        conditions: [{ col: '', valType: 'SOURCE_COL', val: fallbackSrcCol }],
        orderByCol: '',
        orderDir: 'DESC',
        returnCol: it.returnCol || '',
        defaultVal: it.defaultVal ?? '',
        defaultValIsNumeric: it.defaultValIsNumeric,
        autoDep: true,
        sqlText: it.sql || '',
        sqlArgs: (it.args || []).map((a) => a.trim()),
        sqlIsRow: it.isRowMode,
      });
      setSourceLkp(emptyLkp);
    } else if (it.kind === 'SOURCE_LOOKUP') {
      setTargetLkp(emptyLkp);
      setSourceLkp({
        visualOrSql: 'VISUAL',
        table: it.table || '',
        schema: it.schema || '',
        conditions:
          it.conditions.length > 0
            ? it.conditions.map((c) => ({ ...c }))
            : [{ col: '', valType: 'SOURCE_COL', val: fallbackSrcCol }],
        orderByCol: it.orderByCol || '',
        orderDir: it.orderDir || 'DESC',
        returnCol: it.returnCol || '',
        defaultVal: it.defaultVal ?? '',
        defaultValIsNumeric: it.defaultValIsNumeric,
        autoDep: true,
        sqlText: '',
        sqlArgs: [],
        sqlIsRow: true,
      });
    } else if (it.kind === 'SOURCE_LOOKUP_SQL') {
      setTargetLkp(emptyLkp);
      setSourceLkp({
        visualOrSql: 'SQL',
        table: it.tableHint || '',
        schema: '',
        conditions: [{ col: '', valType: 'SOURCE_COL', val: fallbackSrcCol }],
        orderByCol: '',
        orderDir: 'DESC',
        returnCol: it.returnCol || '',
        defaultVal: it.defaultVal ?? '',
        defaultValIsNumeric: it.defaultValIsNumeric,
        autoDep: true,
        sqlText: it.sql || '',
        sqlArgs: (it.args || []).map((a) => a.trim()),
        sqlIsRow: it.isRowMode,
      });
    } else {
      setTargetLkp(emptyLkp);
      setSourceLkp(createEmptyLookupDraft(fallbackSrcCol));
    }

    // Init ID_GEN
    const bestSeq = sortedSeqEntries[0]?.code || '';
    if (it.kind === 'ID_GEN') {
      setGenType(it.genType);
      setGenSeqCode(it.seqCode || bestSeq);
      setGenPadWidth(it.padWidth && it.padWidth > 0 ? it.padWidth : null);
      setGenSeqTargetTable(it.seqTargetTable || targetTableName);
      setGenExpose(isCurrentTargetRowExplode ? false : it.exposeForChildren);
      setGenOldKeyCol(it.oldKeyCol || defaultSourcePk);
      setGenTrimOldKey(Boolean(it.trimOldKey));
      setGenDomain(it.domain || dsl.idMappingOutput?.domain || '');
    } else {
      setGenType(tableSeqEnabled ? 'TABLE_SEQ' : 'SEQ_NEXT');
      setGenSeqCode(bestSeq);
      setGenPadWidth(null);
      setGenSeqTargetTable(targetTableName);
      setGenExpose(false);
      setGenOldKeyCol(defaultSourcePk);
      setGenTrimOldKey(false);
      setGenDomain(dsl.idMappingOutput?.domain || '');
    }

    // Init CONST / EXPR
    if (it.kind === 'CONST' || (it.kind === 'UNMAPPED' && field.mode === 'CONST')) {
      setConstOrExpr('CONST');
      setConstVal(it.kind === 'CONST' ? (it.constVal ?? '') : (field.constVal ?? ''));
      setRawExpr('');
    } else if (it.kind === 'RAW_EXPR' || (it.kind === 'UNMAPPED' && field.mode === 'EXPR')) {
      setConstOrExpr('EXPR');
      setConstVal(field.constVal ?? '');
      setRawExpr(it.kind === 'RAW_EXPR' ? (it.expr ?? '') : (field.expr ?? ''));
    } else {
      setConstOrExpr('EXPR');
      setConstVal(field.constVal ?? '');
      setRawExpr(field.mode === 'EXPR' ? field.expr ?? '' : '');
    }

    if (nextTab === 'DIRECT') {
      window.setTimeout(() => {
        searchInputRef.current?.focus();
      }, 60);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, targetIdx, fieldIdx]);

  // Auto-sync parentJobId when idMapProviders finishes async loading and matches preserved domain
  useEffect(() => {
    if (!open || tab !== 'PARENT_PK') return;
    if (parentJobId || userClearedParentRef.current || !parentDomainManual.trim()) return;
    const domLower = parentDomainManual.trim().toLowerCase();
    const matched = otherProviders.find(
      (x) => x.provider.idMappingEnabled && x.provider.domain?.trim().toLowerCase() === domLower
    );
    if (matched) {
      setParentJobId(matched.provider.jobId);
    }
  }, [open, tab, parentJobId, parentDomainManual, otherProviders]);

  // Sync genSeqCode if user configures TableSequenceModal while picker is open
  useEffect(() => {
    if (open && tableSeqEnabled && !genSeqCode && sortedSeqEntries.length > 0) {
      setGenSeqCode(sortedSeqEntries[0].code);
    }
  }, [open, tableSeqEnabled, genSeqCode, sortedSeqEntries]);

  // Load TARGET lookup table columns lazily (strictly scoped to targetLkp)
  useEffect(() => {
    if (!open || tab !== 'TARGET_LOOKUP') return;
    const tbl = targetLkp.table.trim();
    if (!tbl) {
      setTargetLkpCols([]);
      return;
    }
    if (!loadTargetTableColumns) return;
    let cancelled = false;
    setTargetLkpColsLoading(true);
    loadTargetTableColumns(tbl, targetLkp.schema.trim() || undefined)
      .then((cols) => {
        if (!cancelled) setTargetLkpCols(cols || []);
      })
      .catch(() => {
        if (!cancelled) setTargetLkpCols([]);
      })
      .finally(() => {
        if (!cancelled) setTargetLkpColsLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [open, tab, targetLkp.table, targetLkp.schema, loadTargetTableColumns]);

  // Load SOURCE lookup table columns lazily (strictly scoped to sourceLkp)
  useEffect(() => {
    if (!open || tab !== 'SOURCE_LOOKUP') return;
    const tbl = sourceLkp.table.trim();
    if (!tbl) {
      setSourceLkpCols([]);
      return;
    }
    if (!loadSourceTableColumns) return;
    let cancelled = false;
    setSourceLkpColsLoading(true);
    loadSourceTableColumns(tbl, sourceLkp.schema.trim() || undefined)
      .then((cols) => {
        if (!cancelled) setSourceLkpCols(cols || []);
      })
      .catch(() => {
        if (!cancelled) setSourceLkpCols([]);
      })
      .finally(() => {
        if (!cancelled) setSourceLkpColsLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [open, tab, sourceLkp.table, sourceLkp.schema, loadSourceTableColumns]);

  const selectedParentProvider = useMemo(
    () => otherProviders.find((x) => x.provider.jobId === parentJobId)?.provider || null,
    [otherProviders, parentJobId]
  );

  // Lazily load columns of selected parent job's source table so "主表老主键" has full fuzzy dropdown
  useEffect(() => {
    if (!open || tab !== 'PARENT_PK') return;
    const tbl = selectedParentProvider?.sourceTable?.trim();
    if (!tbl || selectedParentProvider?.idMappingEnabled || !loadSourceTableColumns) {
      setParentSrcCols([]);
      return;
    }
    let cancelled = false;
    setParentSrcColsLoading(true);
    loadSourceTableColumns(tbl, sourceSchema)
      .then((cols) => {
        if (!cancelled) setParentSrcCols(cols || []);
      })
      .catch(() => {
        if (!cancelled) setParentSrcCols([]);
      })
      .finally(() => {
        if (!cancelled) setParentSrcColsLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [open, tab, selectedParentProvider, sourceSchema, loadSourceTableColumns]);

  // Lazily preload columns for tables referenced in SQL mode — validates against loaded targetTables/sourceTables first!
  useEffect(() => {
    if (!open || (tab !== 'TARGET_LOOKUP' && tab !== 'SOURCE_LOOKUP')) return;
    const isTgt = tab === 'TARGET_LOOKUP';
    const draft = isTgt ? targetLkp : sourceLkp;
    const setCols = isTgt ? setTargetSqlTableCols : setSourceSqlTableCols;
    if (draft.visualOrSql !== 'SQL') return;

    const loader = isTgt ? loadTargetTableColumns : loadSourceTableColumns;
    const knownTables = isTgt ? targetTables : sourceTables;
    const defaultSideSchema = isTgt ? targetSchema : sourceSchema;
    const refs = extractSqlTableRefs(draft.sqlText || '');

    const resolvedRefs = refs
      .map((r) => {
        const rawTbl = r.tableName?.trim();
        if (!rawTbl) return null;
        if (knownTables.length > 0) {
          const low = rawTbl.toLowerCase();
          const hit = knownTables.find((t) => {
            const tLow = t.tableName.toLowerCase();
            if (tLow === low) return true;
            const dotIdx = tLow.indexOf('.');
            return dotIdx >= 0 && tLow.slice(dotIdx + 1) === low;
          });
          if (!hit) return null;
          return { tableName: hit.tableName, schema: r.schema || hit.schema || defaultSideSchema };
        }
        if (rawTbl.length < 2) return null;
        return { tableName: rawTbl, schema: r.schema || defaultSideSchema };
      })
      .filter((x): x is { tableName: string; schema: string | undefined } => x !== null);

    if (resolvedRefs.length === 0 || !loader) {
      setCols([]);
      return;
    }

    let cancelled = false;
    const timer = window.setTimeout(() => {
      Promise.all(
        resolvedRefs.map((ref) =>
          loader(ref.tableName, ref.schema).catch(() => [] as ExprSourceColumn[])
        )
      )
        .then((lists) => {
          if (cancelled) return;
          const merged: ExprSourceColumn[] = [];
          const seen = new Set<string>();
          lists.forEach((cols) => {
            (cols || []).forEach((c) => {
              const key = c.name.toLowerCase();
              if (!seen.has(key)) {
                seen.add(key);
                merged.push(c);
              }
            });
          });
          setCols(merged);
        })
        .catch(() => {
          if (!cancelled) setCols([]);
        });
    }, 260);
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [
    open,
    tab,
    targetLkp.visualOrSql,
    targetLkp.sqlText,
    sourceLkp.visualOrSql,
    sourceLkp.sqlText,
    targetTables,
    sourceTables,
    targetSchema,
    sourceSchema,
    loadTargetTableColumns,
    loadSourceTableColumns,
  ]);

  const detectedUpstreamTargetJob = useMemo(() => {
    if (tab !== 'TARGET_LOOKUP') return null;
    const candidates: string[] = [];
    if (targetLkp.visualOrSql === 'VISUAL') {
      if (targetLkp.table.trim()) candidates.push(targetLkp.table.trim());
    } else {
      extractSqlTableRefs(targetLkp.sqlText || '').forEach((r) => {
        if (r.tableName?.trim()) candidates.push(r.tableName.trim());
      });
      if (candidates.length === 0 && targetLkp.table.trim()) {
        candidates.push(targetLkp.table.trim());
      }
    }
    if (candidates.length === 0) return null;
    const candidateLower = new Set(candidates.map((t) => t.toLowerCase()));
    return (
      idMapProviders.find(
        (p) =>
          (!currentJobCode || p.jobCode.toLowerCase() !== currentJobCode.toLowerCase()) &&
          (p.targetTables || []).some((t) => candidateLower.has(t.trim().toLowerCase()))
      ) || null
    );
  }, [tab, targetLkp.visualOrSql, targetLkp.table, targetLkp.sqlText, idMapProviders, currentJobCode]);

  const sharedPeerCount = useMemo(() => {
    if (
      (tab === 'TARGET_LOOKUP' && (initialIntent.kind === 'TARGET_LOOKUP' || initialIntent.kind === 'TARGET_LOOKUP_SQL')) ||
      (tab === 'SOURCE_LOOKUP' && (initialIntent.kind === 'SOURCE_LOOKUP' || initialIntent.kind === 'SOURCE_LOOKUP_SQL')) ||
      (tab === 'CONST_EXPR' && initialIntent.kind === 'RAW_EXPR')
    ) {
      return initialIntent.sharedPeerCount || 0;
    }
    return 0;
  }, [tab, initialIntent]);

  const filteredSrcCols = useMemo(() => {
    const q = colSearch.trim();
    if (!q) return srcColumns;
    return srcColumns.filter((c) =>
      matchesFuzzyFields(
        [c.name, c.comment, formatColumnType(c), c.primaryKey ? 'pk 主键' : undefined],
        q
      )
    );
  }, [srcColumns, colSearch]);

  const srcColDualOptions = useMemo<DualSelectOption[]>(
    () =>
      buildColumnSelectOptions(
        srcColumns.map((c) => ({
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
        }))
      ),
    [srcColumns]
  );

  const srcColAutoCompleteOptions = useMemo(
    () =>
      srcColumns.map((c) => {
        const fullType = formatColumnType(c);
        return {
          value: c.name,
          searchText: `${c.name} ${c.comment || ''} ${fullType}${c.primaryKey ? ' pk 主键' : ''}`.toLowerCase(),
          label: (
            <div className="dual-option">
              <div className="dual-option-top">
                <span className="dual-option-primary">{c.name}</span>
                <span className="dual-option-meta">
                  {c.primaryKey && <span className="dual-option-badge-pk">PK</span>}
                  {c.nullable === false && <span className="dual-option-badge-req">*</span>}
                  {fullType && <span>{fullType}</span>}
                </span>
              </div>
              {c.comment && <div className="dual-option-secondary">{c.comment}</div>}
            </div>
          ),
        };
      }),
    [srcColumns]
  );

  const activeLkpCols = tab === 'TARGET_LOOKUP' ? targetLkpCols : sourceLkpCols;
  const activeLkpColsLoading = tab === 'TARGET_LOOKUP' ? targetLkpColsLoading : sourceLkpColsLoading;
  const activeSqlTableCols = tab === 'TARGET_LOOKUP' ? targetSqlTableCols : sourceSqlTableCols;
  const activeLkpDraft = tab === 'TARGET_LOOKUP' ? targetLkp : sourceLkp;

  const lkpColDualOptions = useMemo<DualSelectOption[]>(
    () =>
      buildColumnSelectOptions(
        activeLkpCols.map((c) => ({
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
        }))
      ),
    [activeLkpCols]
  );

  const targetTableDualOptions = useMemo(
    () => buildTableSelectOptions(targetTables),
    [targetTables]
  );
  const sourceTableDualOptions = useMemo(
    () => buildTableSelectOptions(sourceTables),
    [sourceTables]
  );

  const targetTableLabelRender = useMemo(() => {
    const map: Record<string, string> = {};
    targetTables.forEach((t) => {
      if (t.tableName && t.comment) map[t.tableName.toLowerCase()] = t.comment;
    });
    return createTableLabelRender(map);
  }, [targetTables]);

  const sourceTableLabelRender = useMemo(() => {
    const map: Record<string, string> = {};
    sourceTables.forEach((t) => {
      if (t.tableName && t.comment) map[t.tableName.toLowerCase()] = t.comment;
    });
    return createTableLabelRender(map);
  }, [sourceTables]);

  const srcColLabelRender = useMemo(() => {
    const map: Record<string, string> = {};
    srcColumns.forEach((c) => {
      if (c.name && c.comment) map[c.name.toLowerCase()] = c.comment;
    });
    return createTableLabelRender(map);
  }, [srcColumns]);

  const lkpColLabelRender = useMemo(() => {
    const map: Record<string, string> = {};
    activeLkpCols.forEach((c) => {
      if (c.name && c.comment) map[c.name.toLowerCase()] = c.comment;
    });
    return createTableLabelRender(map);
  }, [activeLkpCols]);

  const parentProviderDualOptions = useMemo<DualSelectOption[]>(
    () =>
      otherProviders.map(({ provider, score }) => {
        const badge = provider.idMappingEnabled ? '已就绪' : '未开启(可一键开启)';
        const recPrefix = score >= 50 ? '★ 推荐 · ' : '';
        return {
          value: provider.jobId,
          label: provider.jobName,
          plainFont: true,
          metaType: `${recPrefix}${badge}`,
          comment: `${provider.sourceTable || '-'} → ${provider.primaryTargetTable || '-'}`,
          searchText: `${provider.jobName} ${provider.jobCode} ${provider.sourceTable || ''} ${provider.primaryTargetTable || ''}`.toLowerCase(),
        };
      }),
    [otherProviders]
  );

  const parentSrcColDualOptions = useMemo<DualSelectOption[]>(
    () => {
      const base = buildColumnSelectOptions(
        parentSrcCols.map((c) => ({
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
        }))
      );
      const pkFallback = selectedParentProvider?.sourcePkCols?.[0];
      if (pkFallback && !base.some((o) => o.value.toLowerCase() === pkFallback.toLowerCase())) {
        base.unshift({
          value: pkFallback,
          label: pkFallback,
          primaryKey: true,
          searchText: pkFallback.toLowerCase(),
        });
      }
      return base;
    },
    [parentSrcCols, selectedParentProvider]
  );

  const parentSrcColLabelRender = useMemo(() => {
    const map: Record<string, string> = {};
    parentSrcCols.forEach((c) => {
      if (c.name && c.comment) map[c.name.toLowerCase()] = c.comment;
    });
    return createTableLabelRender(map);
  }, [parentSrcCols]);

  const seqDualOptions = useMemo<DualSelectOption[]>(
    () =>
      sortedSeqEntries.map((e, idx) => {
        const isRec = idx === 0 && scoreNameSimilarity(targetTableName, e.code) >= 30;
        const preview = e.formattedNextPreview || String(e.nextPreview ?? '');
        return {
          value: e.code,
          label: e.code,
          metaType: `${isRec ? '★ 推荐 · ' : ''}下号 ${preview}`,
          comment: `当前值 ${e.currentValue}${e.prefix ? ` · 前缀 ${e.prefix}` : ''}${e.codeLength ? ` · ${e.codeLength}位补零` : ''}`,
          searchText: `${e.code} ${preview} ${e.prefix || ''}`.toLowerCase(),
        };
      }),
    [sortedSeqEntries, targetTableName]
  );

  const sqlReturnColOptions = useMemo(() => {
    const colMetaByLower = new Map<string, ExprSourceColumn>();
    activeSqlTableCols.forEach((c) => colMetaByLower.set(c.name.toLowerCase(), c));

    const orderedEntries: Array<{ name: string; meta?: ExprSourceColumn }> = [];
    const seen = new Set<string>();
    const addName = (raw: string, sourceColHint?: string) => {
      const cleaned = raw.trim().replace(/[`"\[\]]/g, '');
      if (!cleaned || cleaned === '*' || !/^[A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*$/.test(cleaned)) return;
      if (seen.has(cleaned.toLowerCase())) return;
      seen.add(cleaned.toLowerCase());
      const meta =
        colMetaByLower.get(cleaned.toLowerCase()) ||
        (sourceColHint ? colMetaByLower.get(sourceColHint.toLowerCase()) : undefined);
      orderedEntries.push({ name: cleaned, meta });
    };

    // 1. Parse outer SELECT projections (handles WITH CTEs, line/block comments, AS aliases)
    const projections = extractSelectProjections(activeLkpDraft.sqlText || '');
    projections.forEach((proj) => {
      if (proj.outputName) {
        addName(proj.outputName, proj.sourceCol);
      }
    });
    // 2. Append loaded table columns
    activeSqlTableCols.forEach((c) => addName(c.name));

    return orderedEntries.map(({ name, meta }) => {
      const fullType = formatColumnType(meta);
      return {
        value: name,
        searchText: `${name} ${meta?.comment || ''} ${fullType}${meta?.primaryKey ? ' pk 主键' : ''}`.toLowerCase(),
        label: (
          <div className="dual-option">
            <div className="dual-option-top">
              <span className="dual-option-primary">{name}</span>
              <span className="dual-option-meta">
                {meta?.primaryKey && <span className="dual-option-badge-pk">PK</span>}
                {fullType && <span>{fullType}</span>}
              </span>
            </div>
            {meta?.comment && <div className="dual-option-secondary">{meta.comment}</div>}
          </div>
        ),
      };
    });
  }, [activeLkpDraft.sqlText, activeSqlTableCols]);

  const currentDirectSrcCol =
    initialIntent.kind === 'DIRECT' ? initialIntent.sourceCol : field.sourceCol?.trim() || '';

  const handleApplyLookupReuse = (
    reuseKind: 'TARGET_LOOKUP' | 'SOURCE_LOOKUP',
    item: ReturnType<typeof discoverReusableLookups>[number]
  ) => {
    const isTgt = reuseKind === 'TARGET_LOOKUP';
    const setDraft = isTgt ? setTargetLkp : setSourceLkp;
    const setCols = isTgt ? setTargetLkpCols : setSourceLkpCols;
    setDraft((prev) => ({
      ...prev,
      visualOrSql: 'VISUAL',
      table: item.table,
      schema: item.schema || '',
      conditions: item.conditions.map((c) => ({ ...c })),
      orderByCol: item.orderByCol || '',
      orderDir: item.orderDir || 'DESC',
      returnCol: '',
    }));
    // Suggest returnCol matching current target column name if present
    const loader = isTgt ? loadTargetTableColumns : loadSourceTableColumns;
    if (loader) {
      loader(item.table, item.schema)
        .then((cols) => {
          setCols(cols || []);
          const exact = (cols || []).find(
            (c) => c.name.toLowerCase() === (field.targetCol || '').toLowerCase()
          );
          if (exact) {
            setDraft((prev) =>
              prev.table.toLowerCase() === item.table.toLowerCase() && !prev.returnCol
                ? { ...prev, returnCol: exact.name }
                : prev
            );
          }
        })
        .catch(() => {});
    }
    message.success(`已填入 ${item.table} 的查表条件，选好要取的列后点确定即可`);
  };

  const handleOneClickEnableParent = async () => {
    if (!selectedParentProvider) return;
    setEnablingParent(true);
    try {
      const updated = await onEnableParentIdMapping(selectedParentProvider.jobId, {
        oldKeyExpr: enableOldKeyOverride.trim() || selectedParentProvider.sourcePkCols?.[0] || undefined,
        triggeredByJobName: currentJobName,
      });
      if (updated?.domain) {
        setParentDomainManual(updated.domain);
        message.success(`已帮主表「${updated.jobName}」开启主键关联`);
      }
    } finally {
      setEnablingParent(false);
    }
  };

  const handleApplySplitShare = (candidate: ShareableSplitField) => {
    onApply(
      {
        kind: 'SHARED_SPLIT_PK',
        ctxVarName: candidate.ctxVarName,
        primaryTable: candidate.table,
        primaryTargetIdx: candidate.targetIdx,
        primaryTargetCol: candidate.targetCol,
        primaryFieldIdx: candidate.fieldIdx,
        genSummary: candidate.summary,
        sourceKind: candidate.category,
        isPkShare: candidate.category === 'ID_GEN' || candidate.isTargetPk,
      },
      { currentJobCode, isTargetPkCol: Boolean(targetColMeta?.primaryKey) }
    );
    onClose();
  };

  const handleSwitchToFormulaEscape = () => {
    setConstOrExpr('EXPR');
    if (initialIntent.kind === 'RAW_EXPR') {
      setRawExpr(initialIntent.expr || '');
    } else if (initialIntent.kind === 'SHARED_SPLIT_PK' && initialIntent.ctxVarName) {
      setRawExpr(`$ctx.${initialIntent.ctxVarName}`);
    } else {
      setRawExpr(field.mode === 'EXPR' && field.expr ? field.expr : currentDirectSrcCol);
    }
    setTab('CONST_EXPR');
  };

  const handleSubmit = () => {
    const isTargetPkCol = Boolean(targetColMeta?.primaryKey);

    if (tab === 'DIRECT') {
      onApply(
        currentDirectSrcCol ? { kind: 'DIRECT', sourceCol: currentDirectSrcCol } : { kind: 'UNMAPPED' },
        { currentJobCode, targetSchema, sourceSchema }
      );
      onClose();
      return;
    }

    if (tab === 'PARENT_PK') {
      // Viewing an existing SHARED_SPLIT_PK without picking a cross-job parent -> keep original config & close cleanly
      if (
        initialIntent.kind === 'SHARED_SPLIT_PK' &&
        !selectedParentProvider &&
        !parentDomainManual.trim()
      ) {
        onClose();
        return;
      }
      if (selectedParentProvider && !selectedParentProvider.idMappingEnabled) {
        message.warning('所选主表尚未开启主键对照，请先点击「一键帮主表开启」，或清空主表选择以保留原自定义分组');
        return;
      }
      const resolvedDomain = selectedParentProvider?.idMappingEnabled
        ? selectedParentProvider.domain || ''
        : parentDomainManual.trim();
      if (!resolvedDomain) {
        message.warning('请先点上方「一键帮主表开启」，或换一张已就绪的主表');
        return;
      }
      if (!parentLocalCol.trim()) {
        message.warning('请选择本表对应的老外键列');
        return;
      }
      onApply(
        {
          kind: 'PARENT_PK',
          domain: resolvedDomain,
          localCol: parentLocalCol.trim(),
          trimKey: parentTrimKey,
          defaultVal: parentDefaultVal.trim() || undefined,
          ...(parentDefaultValIsNumeric && parentDefaultVal.trim() ? { defaultValIsNumeric: true } : {}),
          parentJobId: selectedParentProvider?.jobId,
          parentJobCode: selectedParentProvider?.jobCode,
          parentJobName: selectedParentProvider?.jobName,
          parentTargetTable: selectedParentProvider?.primaryTargetTable,
        },
        {
          currentJobCode,
          addDependsOnJobCode: parentAutoDep ? selectedParentProvider?.jobCode : undefined,
        }
      );
      onClose();
      return;
    }

    if (tab === 'TARGET_LOOKUP' || tab === 'SOURCE_LOOKUP') {
      const isTgt = tab === 'TARGET_LOOKUP';
      const draft = isTgt ? targetLkp : sourceLkp;
      const defaultValOut = draft.defaultVal.trim() || undefined;
      const defaultValNumProp =
        draft.defaultValIsNumeric && defaultValOut !== undefined ? { defaultValIsNumeric: true } : {};

      if (draft.visualOrSql === 'SQL') {
        if (!draft.sqlText.trim()) {
          message.warning('请输入查询 SQL');
          return;
        }
        if (draft.sqlIsRow && !draft.returnCol.trim()) {
          message.warning('请填写要取结果中的哪一列');
          return;
        }
        const placeholderCount = countSqlPlaceholders(draft.sqlText);
        const totalSlots = Math.max(placeholderCount, draft.sqlArgs.length);
        const normalizedArgs = Array.from({ length: totalSlots }, (_, idx) => (draft.sqlArgs[idx] || '').trim());
        while (normalizedArgs.length > placeholderCount && !normalizedArgs[normalizedArgs.length - 1]) {
          normalizedArgs.pop();
        }
        if (placeholderCount > 0 && normalizedArgs.slice(0, placeholderCount).some((a) => !a)) {
          message.warning(`SQL 中有 ${placeholderCount} 个 ? 占位符，请补齐全部绑定参数`);
          return;
        }
        const args = normalizedArgs.filter(Boolean);
        if (args.length > placeholderCount) {
          message.warning(`SQL 中仅检测到 ${placeholderCount} 个 ? 占位符，请移除多余的绑定参数（当前已填 ${args.length} 个）`);
          return;
        }
        const extractedFirstTable = extractSqlTableRefs(draft.sqlText)[0]?.tableName;
        onApply(
          {
            kind: isTgt ? 'TARGET_LOOKUP_SQL' : 'SOURCE_LOOKUP_SQL',
            sql: draft.sqlText.trim(),
            args,
            returnCol: draft.sqlIsRow ? draft.returnCol.trim() : undefined,
            defaultVal: defaultValOut,
            ...defaultValNumProp,
            tableHint: extractedFirstTable || draft.table.trim() || undefined,
            isRowMode: draft.sqlIsRow,
          },
          {
            currentJobCode,
            targetSchema,
            sourceSchema,
            sharedEditScope,
            addDependsOnJobCode: isTgt && draft.autoDep ? detectedUpstreamTargetJob?.jobCode : undefined,
          }
        );
        onClose();
        return;
      }

      if (!draft.table.trim()) {
        message.warning(`请选择要查的${isTgt ? '新库' : '老库'}表`);
        return;
      }
      const validConds = draft.conditions.filter((c) => c.col.trim() && c.val.trim());
      if (validConds.length === 0) {
        message.warning('请至少填写 1 条匹配条件');
        return;
      }
      if (!draft.returnCol.trim()) {
        message.warning('请选择要取哪一列的值');
        return;
      }
      onApply(
        {
          kind: isTgt ? 'TARGET_LOOKUP' : 'SOURCE_LOOKUP',
          table: draft.table.trim(),
          schema: draft.schema.trim() || undefined,
          conditions: validConds,
          orderByCol: draft.orderByCol.trim() || undefined,
          orderDir: draft.orderByCol.trim() ? draft.orderDir : undefined,
          returnCol: draft.returnCol.trim(),
          defaultVal: defaultValOut,
          ...defaultValNumProp,
        },
        {
          currentJobCode,
          targetSchema,
          sourceSchema,
          sharedEditScope,
          addDependsOnJobCode: isTgt && draft.autoDep ? detectedUpstreamTargetJob?.jobCode : undefined,
        }
      );
      onClose();
      return;
    }

    if (tab === 'ID_GEN') {
      if (genType === 'TABLE_SEQ') {
        if (!tableSeqEnabled) {
          message.warning('请先点上方按钮配置业务序列表');
          return;
        }
        if (!genSeqCode.trim()) {
          message.warning('请选择序列编码');
          return;
        }
      }
      const effectiveExpose = isCurrentTargetRowExplode ? false : genExpose;
      onApply(
        {
          kind: 'ID_GEN',
          genType,
          seqCode: genType === 'TABLE_SEQ' ? genSeqCode.trim() : undefined,
          padWidth:
            genType === 'TABLE_SEQ' && genPadWidth && genPadWidth > 0
              ? Math.floor(genPadWidth)
              : undefined,
          seqTargetTable: genType === 'SEQ_NEXT' ? (genSeqTargetTable.trim() || targetTableName) : undefined,
          exposeForChildren: effectiveExpose,
          oldKeyCol: effectiveExpose ? (genOldKeyCol.trim() || defaultSourcePk) : undefined,
          trimOldKey: effectiveExpose ? genTrimOldKey : false,
          domain: effectiveExpose ? (genDomain.trim() || undefined) : undefined,
        },
        {
          currentJobCode,
          isTargetPkCol,
          defaultSourcePkCol: defaultSourcePk,
        }
      );
      onClose();
      return;
    }

    // CONST_EXPR
    if (constOrExpr === 'CONST') {
      onApply({ kind: 'CONST', constVal }, { currentJobCode });
    } else {
      onApply(
        { kind: 'RAW_EXPR', expr: rawExpr },
        { currentJobCode, sharedEditScope }
      );
    }
    onClose();
  };

  const handleClearSource = () => {
    onApply(
      { kind: 'UNMAPPED' },
      { currentJobCode, targetSchema, sourceSchema }
    );
    onClose();
  };

  const renderLookupForm = (isTgt: boolean) => {
    const draft = isTgt ? targetLkp : sourceLkp;
    const setDraft = isTgt ? setTargetLkp : setSourceLkp;
    const tableDualOptions = isTgt ? targetTableDualOptions : sourceTableDualOptions;
    const tableLabelRender = isTgt ? targetTableLabelRender : sourceTableLabelRender;
    const knownSideTables = isTgt ? targetTables : sourceTables;
    const reusables = isTgt ? reusableTargetLookups : reusableSourceLookups;
    const dbLabel = isTgt ? '新库' : '老库';
    const placeholderCount = draft.visualOrSql === 'SQL' ? countSqlPlaceholders(draft.sqlText) : 0;
    const sqlSlotCount = Math.max(placeholderCount, draft.sqlArgs.length);

    const updateSqlArgAt = (idx: number, val: string) => {
      setDraft((prev) => {
        const next = [...prev.sqlArgs];
        while (next.length <= idx) next.push('');
        next[idx] = val;
        return { ...prev, sqlArgs: next };
      });
    };

    const moveSqlArg = (idx: number, delta: -1 | 1) => {
      setDraft((prev) => {
        const len = Math.max(placeholderCount, prev.sqlArgs.length);
        const next = Array.from({ length: len }, (_, i) => prev.sqlArgs[i] || '');
        const targetPos = idx + delta;
        if (targetPos < 0 || targetPos >= next.length) return prev;
        const tmp = next[idx];
        next[idx] = next[targetPos];
        next[targetPos] = tmp;
        return { ...prev, sqlArgs: next };
      });
    };

    const removeSqlArgAt = (idx: number) => {
      setDraft((prev) => {
        const next = [...prev.sqlArgs];
        next.splice(idx, 1);
        return { ...prev, sqlArgs: next };
      });
    };

    const sideCols = isTgt ? targetLkpCols : sourceLkpCols;
    const returnColMeta =
      draft.visualOrSql === 'VISUAL' && draft.returnCol.trim()
        ? sideCols.find((c) => c.name.toLowerCase() === draft.returnCol.trim().toLowerCase())
        : undefined;
    const suggestParentIdLookup = Boolean(
      isTgt &&
        draft.visualOrSql === 'VISUAL' &&
        detectedUpstreamTargetJob &&
        returnColMeta?.primaryKey
    );

    const visualConditionAdvice = (() => {
      if (draft.visualOrSql !== 'VISUAL' || !draft.table.trim() || sideCols.length === 0) {
        return null;
      }
      const lkpColMap = new Map<string, ExprSourceColumn>();
      sideCols.forEach((c) => lkpColMap.set(c.name.toLowerCase(), c));
      const srcColMap = new Map<string, ExprSourceColumn>();
      srcColumns.forEach((c) => srcColMap.set(c.name.toLowerCase(), c));

      const matchedLkpCols: ExprSourceColumn[] = [];
      const typeMismatches: Array<{
        lkpCol: string;
        lkpType: string;
        srcCol: string;
        srcType: string;
      }> = [];

      draft.conditions.forEach((cond) => {
        const colName = cond.col.trim();
        if (!colName) return;
        const lkpMeta = lkpColMap.get(colName.toLowerCase());
        if (!lkpMeta) return;
        matchedLkpCols.push(lkpMeta);
        if (cond.valType === 'SOURCE_COL' && cond.val.trim()) {
          const srcMeta = srcColMap.get(cond.val.trim().toLowerCase());
          const lkpFam = classifyCanonicalTypeFamily(lkpMeta);
          const srcFam = classifyCanonicalTypeFamily(srcMeta);
          if (
            srcMeta &&
            lkpFam &&
            srcFam &&
            lkpFam !== 'OTHER' &&
            srcFam !== 'OTHER' &&
            lkpFam !== srcFam
          ) {
            typeMismatches.push({
              lkpCol: lkpMeta.name,
              lkpType: formatColumnType(lkpMeta) || lkpMeta.canonicalType || lkpFam,
              srcCol: srcMeta.name,
              srcType: formatColumnType(srcMeta) || srcMeta.canonicalType || srcFam,
            });
          }
        }
      });

      if (matchedLkpCols.length === 0) return null;
      const nonPkCols = matchedLkpCols.some((c) => c.primaryKey)
        ? []
        : Array.from(new Set(matchedLkpCols.map((c) => c.name)));
      if (typeMismatches.length === 0 && nonPkCols.length === 0) return null;
      return { typeMismatches, nonPkCols };
    })();

    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
        <div
          style={{
            display: 'flex',
            alignItems: 'flex-start',
            gap: 8,
            padding: '7px 10px',
            borderRadius: 6,
            background: !isTgt && dsl.source?.mode === 'SINGLE' ? 'var(--brand-soft)' : 'var(--bg-group)',
            border: `1px solid ${!isTgt && dsl.source?.mode === 'SINGLE' ? 'var(--brand-border)' : 'var(--border-default)'}`,
            color: 'var(--text-secondary)',
            fontSize: 'var(--fs-xs)',
            lineHeight: 1.5,
          }}
        >
          <Zap
            size={13}
            strokeWidth={2.1}
            color="var(--brand-primary)"
            style={{ flexShrink: 0, marginTop: 2 }}
          />
          <span>
            <strong style={{ color: !isTgt && dsl.source?.mode === 'SINGLE' ? 'var(--brand-text)' : 'var(--text-primary)' }}>
              {isTgt ? '百万行查表加速：' : '百万行关联加速：'}
            </strong>
            {!isTgt && (
              <>
                按主键等值查老库表在正式批次中会自动下推为原生 <span className="mono">LEFT JOIN</span>（零额外查库）
                {dsl.source?.mode === 'SINGLE' ? '，非主键固定 1:1/N:1 关联也可在顶部用「多表合并 (JOIN)」；' : '；'}
              </>
            )}
            静态表 <span className="mono">≤5万行</span> 自动内存预热，<span className="mono">5万–150万行</span> 自动溢写本地堆外哈希索引，更大表或多列组合自动走元组批量 <span className="mono">IN</span> 预取。
          </span>
        </div>
        {sharedPeerCount > 0 && (
          <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
            <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)', marginBottom: 6 }}>
              还有 {sharedPeerCount} 个字段也在用这个查表条件
            </div>
            <Radio.Group
              value={sharedEditScope}
              onChange={(e) => setSharedEditScope(e.target.value)}
            >
              <Space direction="vertical" size={4}>
                <Radio value="SELF_ONLY">
                  <span style={{ fontSize: 'var(--fs-xs)' }}>
                    <strong>只改这一列</strong>（不影响其他字段）
                  </span>
                </Radio>
                <Radio value="ALL_SHARED">
                  <span style={{ fontSize: 'var(--fs-xs)' }}>
                    <strong>同时更新所有共用此查表的字段</strong>（共 {sharedPeerCount + 1} 列）
                  </span>
                </Radio>
              </Space>
            </Radio.Group>
          </div>
        )}

        {reusables.length > 0 && draft.visualOrSql === 'VISUAL' && (
          <div className="ssp-reuse-banner">
            <div className="ssp-reuse-banner-title">
              <Zap size={13} strokeWidth={2.1} />
              <span>本表已查过这些表，点一下直接复用（只查一次库）：</span>
              <PickerHelpIcon helpKey="LOOKUP_REUSE" size={12} placement="bottomLeft" />
            </div>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 6 }}>
              {reusables.map((item, idx) => (
                <Button
                  key={`${item.table}_${idx}`}
                  size="small"
                  onClick={() => handleApplyLookupReuse(isTgt ? 'TARGET_LOOKUP' : 'SOURCE_LOOKUP', item)}
                >
                  <span className="mono">{item.table}</span>
                  <span style={{ color: 'var(--text-muted)', marginLeft: 4 }}>
                    ({item.sampleFieldLabel} 在用)
                  </span>
                </Button>
              ))}
            </div>
          </div>
        )}

        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', fontWeight: 550, display: 'inline-flex', alignItems: 'center', gap: 4 }}>
            <span>查{dbLabel}方式</span>
            <PickerHelpIcon helpKey="LOOKUP_MODE_SWITCH" size={12} placement="bottomLeft" />
          </span>
          <Segmented
            size="small"
            value={draft.visualOrSql}
            onChange={(v) => {
              const nextMode = v as 'VISUAL' | 'SQL';
              setDraft((prev) => {
                if (nextMode === 'SQL' && !prev.sqlText.trim() && prev.table.trim()) {
                  const defaultSideSchema = isTgt ? targetSchema : sourceSchema;
                  const effSchema = prev.schema.trim() || defaultSideSchema?.trim();
                  const fullTbl = effSchema ? `${effSchema}.${prev.table.trim()}` : prev.table.trim();
                  const selCol = prev.returnCol.trim() || '*';
                  const validConds = prev.conditions.filter((c) => c.col.trim() && c.val.trim());
                  const whereSql = validConds.length
                    ? ` WHERE ${validConds.map((c) => `${c.col.trim()} = ?`).join(' AND ')}`
                    : '';
                  const orderSql = prev.orderByCol.trim()
                    ? ` ORDER BY ${prev.orderByCol.trim()} ${prev.orderDir || 'DESC'}`
                    : '';
                  const seedArgs = validConds.map((c) =>
                    c.valType === 'SOURCE_COL'
                      ? c.val.trim()
                      : `'${c.val.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`
                  );
                  return {
                    ...prev,
                    visualOrSql: nextMode,
                    sqlText: `SELECT ${selCol} FROM ${fullTbl}${whereSql}${orderSql}`,
                    sqlArgs: seedArgs,
                  };
                }
                return { ...prev, visualOrSql: nextMode };
              });
            }}
            options={[
              { label: '表单选表', value: 'VISUAL' },
              { label: '手写 SQL', value: 'SQL' },
            ]}
          />
        </div>

        {draft.visualOrSql === 'VISUAL' ? (
          <>
            <Row gutter={12}>
              <Col span={13}>
                <div className="ssp-field-label">
                  <span>1. 查{dbLabel}哪张表 *</span>
                  <PickerHelpIcon helpKey="LOOKUP_TABLE_AND_COL" size={12} placement="topLeft" />
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder={`搜索${dbLabel}表名或注释`}
                  value={draft.table || undefined}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  labelRender={tableLabelRender}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                  options={tableDualOptions}
                  onChange={(v) => {
                    const nextTbl = v || '';
                    const matchedTbl = knownSideTables.find(
                      (t) => t.tableName.toLowerCase() === nextTbl.toLowerCase()
                    );
                    setDraft((prev) => ({
                      ...prev,
                      table: nextTbl,
                      schema: matchedTbl?.schema || '',
                      returnCol: '',
                      orderByCol: '',
                      conditions: prev.conditions.map((c) => ({ ...c, col: '' })),
                    }));
                  }}
                />
              </Col>
              <Col span={11}>
                <div className="ssp-field-label">
                  2. 取哪一列的值 * {activeLkpColsLoading && <Spin size="small" style={{ marginLeft: 4 }} />}
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder={draft.table ? '按列名/注释/类型/PK搜索' : '请先选表'}
                  value={draft.returnCol || undefined}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  labelRender={lkpColLabelRender}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                  options={lkpColDualOptions}
                  onChange={(v) => setDraft((prev) => ({ ...prev, returnCol: v || '' }))}
                />
              </Col>
            </Row>

            <div>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  marginBottom: 6,
                }}
              >
                <span className="ssp-field-label" style={{ marginBottom: 0 }}>
                  <span>3. 匹配条件 *</span>
                  <PickerHelpIcon helpKey="LOOKUP_CONDITIONS" size={12} placement="topLeft" />
                </span>
                <Button
                  type="link"
                  size="small"
                  style={{ padding: 0, height: 'auto' }}
                  icon={<Plus size={12} />}
                  onClick={() =>
                    setDraft((prev) => ({
                      ...prev,
                      conditions: [...prev.conditions, { col: '', valType: 'CONST', val: '' }],
                    }))
                  }
                >
                  添加条件
                </Button>
              </div>
              <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                {draft.conditions.map((cond, idx) => (
                  <div key={idx} className="ssp-cond-row">
                    <Select
                      size="small"
                      showSearch
                      style={{ flex: 1, minWidth: 130 }}
                      placeholder="被查表的列（列名/注释/类型/PK）"
                      value={cond.col || undefined}
                      filterOption={filterDualOption}
                      optionRender={renderDualOption}
                      labelRender={lkpColLabelRender}
                      popupMatchSelectWidth={false}
                      styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                      options={lkpColDualOptions}
                      onChange={(v) =>
                        setDraft((prev) => ({
                          ...prev,
                          conditions: prev.conditions.map((item, i) =>
                            i === idx ? { ...item, col: v || '' } : item
                          ),
                        }))
                      }
                    />
                    <span className="mono" style={{ fontWeight: 700, color: 'var(--text-muted)' }}>
                      =
                    </span>
                    <Select
                      size="small"
                      style={{ width: 112 }}
                      value={cond.valType}
                      options={[
                        { value: 'SOURCE_COL', label: '老表字段' },
                        { value: 'CONST', label: '固定值' },
                      ]}
                      onChange={(v) =>
                        setDraft((prev) => ({
                          ...prev,
                          conditions: prev.conditions.map((item, i) =>
                            i === idx
                              ? {
                                  ...item,
                                  valType: v as 'SOURCE_COL' | 'CONST',
                                  val: v === 'SOURCE_COL' ? srcColumns[0]?.name || '' : '',
                                }
                              : item
                          ),
                        }))
                      }
                    />
                    {cond.valType === 'SOURCE_COL' ? (
                      <Select
                        size="small"
                        showSearch
                        style={{ flex: 1, minWidth: 130 }}
                        placeholder="选老表字段（列名/注释/类型/PK）"
                        value={cond.val || undefined}
                        filterOption={filterDualOption}
                        optionRender={renderDualOption}
                        labelRender={srcColLabelRender}
                        popupMatchSelectWidth={false}
                        styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                        options={srcColDualOptions}
                        onChange={(v) =>
                          setDraft((prev) => ({
                            ...prev,
                            conditions: prev.conditions.map((item, i) =>
                              i === idx ? { ...item, val: v || '' } : item
                            ),
                          }))
                        }
                      />
                    ) : (
                      <Input
                        size="small"
                        className="mono"
                        style={{ flex: 1, minWidth: 130 }}
                        placeholder="输入固定值，如 1"
                        value={cond.val}
                        onChange={(e) =>
                          setDraft((prev) => ({
                            ...prev,
                            conditions: prev.conditions.map((item, i) =>
                              i === idx ? { ...item, val: e.target.value } : item
                            ),
                          }))
                        }
                      />
                    )}
                    {draft.conditions.length > 1 && (
                      <Popconfirm
                        title="确认删除该条匹配条件？"
                        okText="确认删除"
                        cancelText="取消"
                        okButtonProps={{ danger: true }}
                        placement="topRight"
                        onConfirm={() =>
                          setDraft((prev) => ({
                            ...prev,
                            conditions: prev.conditions.filter((_, i) => i !== idx),
                          }))
                        }
                      >
                        <Tooltip title="删除匹配条件" placement="bottom">
                          <Button
                            size="small"
                            type="text"
                            danger
                            aria-label={`删除第 ${idx + 1} 条匹配条件`}
                            icon={<Trash2 size={13} />}
                          />
                        </Tooltip>
                      </Popconfirm>
                    )}
                  </div>
                ))}
              </div>
            </div>

            <Row gutter={12}>
              <Col span={9}>
                <div className="ssp-field-label">
                  <span>4. 多条时按哪列排（选填）</span>
                  <PickerHelpIcon helpKey="LOOKUP_ORDER" size={12} placement="topLeft" />
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder="默认取第 1 条"
                  value={draft.orderByCol || undefined}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  labelRender={lkpColLabelRender}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                  options={lkpColDualOptions}
                  onChange={(v) => setDraft((prev) => ({ ...prev, orderByCol: v || '' }))}
                />
              </Col>
              <Col span={7}>
                <div className="ssp-field-label">排序方式</div>
                <Select
                  style={{ width: '100%' }}
                  disabled={!draft.orderByCol}
                  value={draft.orderDir}
                  options={[
                    { value: 'DESC', label: '倒序（取最新/最大）' },
                    { value: 'ASC', label: '升序（取最早/最小）' },
                  ]}
                  onChange={(v) => setDraft((prev) => ({ ...prev, orderDir: v }))}
                />
              </Col>
              <Col span={8}>
                <div className="ssp-field-label">
                  <span>5. 查不到默认值（选填）</span>
                  <PickerHelpIcon helpKey="LOOKUP_DEFAULT" size={12} placement="topRight" />
                </div>
                <Input
                  className="mono"
                  placeholder="留空为 NULL"
                  value={draft.defaultVal}
                  onChange={(e) =>
                    setDraft((prev) => ({
                      ...prev,
                      defaultVal: e.target.value,
                      defaultValIsNumeric: undefined,
                    }))
                  }
                />
              </Col>
            </Row>

            {visualConditionAdvice && (
              <Alert
                type="warning"
                showIcon
                style={{ borderRadius: 6, padding: '6px 10px' }}
                message={
                  <span style={{ fontSize: 'var(--fs-xs)', lineHeight: 1.5 }}>
                    {visualConditionAdvice.nonPkCols.length > 0 && (
                      <>
                        匹配列{' '}
                        <span className="mono" style={{ fontWeight: 600 }}>
                          {visualConditionAdvice.nonPkCols.join(', ')}
                        </span>{' '}
                        非表主键，请确认在{dbLabel}表{' '}
                        <span className="mono">{draft.table}</span> 上已建索引以免全表扫描
                        {visualConditionAdvice.typeMismatches.length > 0 ? '；' : '。'}
                      </>
                    )}
                    {visualConditionAdvice.typeMismatches.length > 0 && (
                      <>
                        条件列类型族不一致（
                        {visualConditionAdvice.typeMismatches
                          .map((m) => `${m.srcCol}(${m.srcType}) ↔ ${m.lkpCol}(${m.lkpType})`)
                          .join('、')}
                        ），跨类型比较可能影响索引命中。
                      </>
                    )}
                    <span style={{ color: 'var(--text-muted)' }}>
                      {' '}
                      注：引擎会自动对齐参数类型，按表规模分层加速（≤5万行内存预热 / 5万–150万行堆外哈希索引 / 更大表与多列条件走元组批量 IN 预取）。
                    </span>
                  </span>
                }
              />
            )}

            {suggestParentIdLookup && detectedUpstreamTargetJob && (
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  flexWrap: 'wrap',
                  padding: '7px 10px',
                  borderRadius: 6,
                  background: 'var(--accent-blue-soft)',
                  border: '1px solid var(--accent-blue-border)',
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-secondary)',
                }}
              >
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, flex: 1, minWidth: 220 }}>
                  <KeyRound size={13} strokeWidth={2} color="var(--accent-blue-text)" style={{ flexShrink: 0 }} />
                  <span>
                    <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                      {draft.returnCol}
                    </span>{' '}
                    是「{detectedUpstreamTargetJob.jobName}」的新表主键，推荐改用「关联主表ID (
                    <span className="mono">idLookup</span>)」，走本地对照表零查库开销。
                  </span>
                </span>
                <Button
                  size="small"
                  type="link"
                  style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)', fontWeight: 600 }}
                  onClick={() => {
                    const firstSrcCond = draft.conditions.find(
                      (c) => c.valType === 'SOURCE_COL' && c.val.trim()
                    );
                    if (firstSrcCond?.val.trim()) {
                      setParentLocalCol(firstSrcCond.val.trim());
                    }
                    const matchedOpt = otherProviders.find(
                      (x) => x.provider.jobId === detectedUpstreamTargetJob.jobId
                    );
                    if (matchedOpt) {
                      userClearedParentRef.current = false;
                      setParentJobId(matchedOpt.provider.jobId);
                      if (matchedOpt.provider.idMappingEnabled && matchedOpt.provider.domain) {
                        setParentDomainManual(matchedOpt.provider.domain);
                      }
                    }
                    setTab('PARENT_PK');
                  }}
                >
                  切换至关联主表ID →
                </Button>
              </div>
            )}

            {isTgt && detectedUpstreamTargetJob && (
              <Alert
                type="info"
                showIcon
                message={
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      表 <span className="mono">{draft.table}</span> 由「{detectedUpstreamTargetJob.jobName}」迁入
                    </span>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                      <Checkbox
                        checked={draft.autoDep}
                        onChange={(e) => setDraft((prev) => ({ ...prev, autoDep: e.target.checked }))}
                      >
                        <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 550 }}>自动先跑它再跑本表</span>
                      </Checkbox>
                      <PickerHelpIcon helpKey="LOOKUP_AUTO_DEP" size={12} placement="topRight" />
                    </span>
                  </div>
                }
              />
            )}
          </>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              复杂查询（如多表 JOIN、LIKE、WITH CTE）可直接写 SELECT，支持表名/字段自动补全，用 ? 表示按顺序绑定的参数。
            </div>
            <div>
              <div className="ssp-field-label">
                <span>查询 SQL *</span>
                <PickerHelpIcon helpKey="LOOKUP_SQL_EDITOR" size={12} placement="topLeft" />
              </div>
              <Suspense fallback={<Input.TextArea rows={4} disabled placeholder="加载 SQL 编辑器..." />}>
                <SqlCodeEditor
                  mode="query"
                  tableRoleLabel={isTgt ? '新库表' : '老库表'}
                  value={draft.sqlText}
                  onChange={(nextSql) => setDraft((prev) => ({ ...prev, sqlText: nextSql }))}
                  tables={isTgt ? targetTables : sourceTables}
                  defaultSchema={isTgt ? targetSchema : sourceSchema}
                  loadTableColumns={isTgt ? loadTargetTableColumns : loadSourceTableColumns}
                  minHeight={132}
                  maxHeight={200}
                  placeholder={`SELECT COL_A, COL_B FROM ${isTgt ? targetSchema || 'SCHEMA' : sourceSchema || 'SCHEMA'}.表名 WHERE KEY_COL = ?`}
                />
              </Suspense>
            </div>

            <div>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  marginBottom: 6,
                }}
              >
                <span className="ssp-field-label" style={{ marginBottom: 0 }}>
                  <span>? 绑定参数（有序，支持同一老表字段绑定多个 ? · 检测到 {placeholderCount} 个 ?）</span>
                  <PickerHelpIcon helpKey="LOOKUP_SQL_ARGS" size={12} placement="topLeft" />
                </span>
                <Button
                  type="link"
                  size="small"
                  style={{ padding: 0, height: 'auto' }}
                  icon={<Plus size={12} />}
                  onClick={() =>
                    setDraft((prev) => {
                      const next = Array.from({ length: Math.max(placeholderCount, prev.sqlArgs.length) }, (_, i) => prev.sqlArgs[i] || '');
                      next.push('');
                      return { ...prev, sqlArgs: next };
                    })
                  }
                >
                  添加参数槽
                </Button>
              </div>
              {sqlSlotCount === 0 ? (
                <div
                  style={{
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-subtle)',
                    padding: '6px 10px',
                    borderRadius: 6,
                    background: 'var(--bg-subtle)',
                    border: '1px dashed var(--border-default)',
                  }}
                >
                  当前 SQL 未包含 ? 占位符（无参查询）；在 SQL 中输入 ? 将自动出现对应参数槽。
                </div>
              ) : (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                  {Array.from({ length: sqlSlotCount }, (_, idx) => {
                    const val = draft.sqlArgs[idx] || '';
                    const isExtra = idx >= placeholderCount;
                    return (
                      <div key={idx} className="ssp-cond-row">
                        <span
                          className="mono"
                          style={{
                            minWidth: 56,
                            fontSize: 'var(--fs-xs)',
                            fontWeight: 600,
                            color: isExtra ? 'var(--status-amber-text)' : 'var(--brand-text)',
                            flexShrink: 0,
                          }}
                        >
                          第 {idx + 1} 个 ?
                        </span>
                        <AutoComplete
                          size="small"
                          className="mono"
                          style={{ flex: 1, minWidth: 180 }}
                          value={val}
                          options={srcColAutoCompleteOptions}
                          popupMatchSelectWidth={false}
                          styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                          filterOption={(input, opt) =>
                            matchesFuzzyFields(
                              [String(opt?.value || ''), (opt as { searchText?: string })?.searchText],
                              input
                            )
                          }
                          placeholder="搜索老表字段，或直接输 '常量' / 表达式"
                          onChange={(nextVal) => updateSqlArgAt(idx, nextVal)}
                        />
                        {isExtra && (
                          <Tooltip title="超出当前 SQL 中 ? 个数，可删去此多余槽位">
                            <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--status-amber-text)', flexShrink: 0 }}>
                              多余
                            </span>
                          </Tooltip>
                        )}
                        {sqlSlotCount > 1 && (
                          <Space size={2}>
                            <Button
                              size="small"
                              type="text"
                              disabled={idx === 0}
                              icon={<ArrowUp size={12} />}
                              onClick={() => moveSqlArg(idx, -1)}
                            />
                            <Button
                              size="small"
                              type="text"
                              disabled={idx === sqlSlotCount - 1}
                              icon={<ArrowDown size={12} />}
                              onClick={() => moveSqlArg(idx, 1)}
                            />
                          </Space>
                        )}
                        {(isExtra || draft.sqlArgs.length > placeholderCount || val) && (
                          <Popconfirm
                            title={
                              isExtra
                                ? `确认删除多余的第 ${idx + 1} 个 ? 参数槽？`
                                : `确认清空第 ${idx + 1} 个 ? 的绑定参数？`
                            }
                            okText={isExtra ? '确认删除' : '确认清空'}
                            cancelText="取消"
                            okButtonProps={{ danger: true }}
                            placement="topRight"
                            onConfirm={() =>
                              isExtra ? removeSqlArgAt(idx) : updateSqlArgAt(idx, '')
                            }
                          >
                            <Tooltip title={isExtra ? '删除多余参数槽' : '清空绑定参数'} placement="bottom">
                              <Button
                                size="small"
                                type="text"
                                danger
                                aria-label={isExtra ? `删除第 ${idx + 1} 个多余参数槽` : `清空第 ${idx + 1} 个参数`}
                                icon={<Trash2 size={13} />}
                              />
                            </Tooltip>
                          </Popconfirm>
                        )}
                      </div>
                    );
                  })}
                </div>
              )}
            </div>

            <Row gutter={12}>
              <Col span={10}>
                <div className="ssp-field-label">
                  <span>查回方式</span>
                  <PickerHelpIcon helpKey="LOOKUP_SQL_RETURN_MODE" size={12} placement="topLeft" />
                </div>
                <Select
                  style={{ width: '100%' }}
                  value={draft.sqlIsRow ? 'ROW' : 'SCALAR'}
                  options={[
                    { value: 'ROW', label: '查整行多列' },
                    { value: 'SCALAR', label: '只查单个值' },
                  ]}
                  onChange={(v) => setDraft((prev) => ({ ...prev, sqlIsRow: v === 'ROW' }))}
                />
              </Col>
              <Col span={14}>
                <div className="ssp-field-label">
                  <span>查不到默认值（选填）</span>
                  <PickerHelpIcon helpKey="LOOKUP_DEFAULT" size={12} placement="topRight" />
                </div>
                <Input
                  className="mono"
                  placeholder="留空为 NULL"
                  value={draft.defaultVal}
                  onChange={(e) =>
                    setDraft((prev) => ({
                      ...prev,
                      defaultVal: e.target.value,
                      defaultValIsNumeric: undefined,
                    }))
                  }
                />
              </Col>
            </Row>
            {draft.sqlIsRow && (
              <div>
                <div className="ssp-field-label">
                  <span>取结果中的哪一列 *</span>
                  <PickerHelpIcon helpKey="LOOKUP_SQL_RETURN_MODE" size={12} placement="topLeft" />
                </div>
                <AutoComplete
                  style={{ width: '100%' }}
                  className="mono"
                  value={draft.returnCol}
                  options={sqlReturnColOptions}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 320, maxWidth: 460 } } }}
                  filterOption={(input, opt) =>
                    matchesFuzzyFields([String(opt?.value || ''), (opt as { searchText?: string })?.searchText], input)
                  }
                  placeholder="搜索 SELECT 里的列名/注释/PK，或直接输入别名"
                  onChange={(v) => setDraft((prev) => ({ ...prev, returnCol: v }))}
                />
              </div>
            )}

            {isTgt && detectedUpstreamTargetJob && (
              <Alert
                type="info"
                showIcon
                message={
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      SQL 引用的表由「{detectedUpstreamTargetJob.jobName}」迁入
                    </span>
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                      <Checkbox
                        checked={draft.autoDep}
                        onChange={(e) => setDraft((prev) => ({ ...prev, autoDep: e.target.checked }))}
                      >
                        <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 550 }}>自动先跑它再跑本表</span>
                      </Checkbox>
                      <PickerHelpIcon helpKey="LOOKUP_AUTO_DEP" size={12} placement="topRight" />
                    </span>
                  </div>
                }
              />
            )}
          </div>
        )}
      </div>
    );
  };

  return (
    <Modal
      open={open}
      onCancel={onClose}
      centered
      width="min(800px, 94vw)"
      destroyOnClose={false}
      title={
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, paddingRight: 26, flexWrap: 'wrap' }}>
          <Space size={8} wrap>
            <Sparkles size={15} strokeWidth={2} color="var(--brand-primary)" />
            <span>设置字段取值来源</span>
            {field.targetCol && (
              <StatusPill tone="green" mono>
                {targetTableName}.{field.targetCol}
                {targetColMeta?.comment ? ` (${targetColMeta.comment})` : ''}
              </StatusPill>
            )}
            {targetColMeta?.primaryKey && <StatusPill tone="blue" mono>PK</StatusPill>}
          </Space>
          <PickerSelectionGuideTrigger activeTab={tab} onPickTab={setTab} />
        </div>
      }
      footer={
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
          <Space size={12} wrap>
            <Popconfirm
              title="确认清空当前字段的取值来源？"
              description="将置空来源配置，并自动清理不再被引用的上下文变量。"
              okText="确认清空"
              cancelText="取消"
              okButtonProps={{ danger: true }}
              disabled={initialIntent.kind === 'UNMAPPED' && field.mode !== 'EXPR' && field.mode !== 'CONST'}
              onConfirm={handleClearSource}
            >
              <Button
                type="link"
                size="small"
                danger
                disabled={initialIntent.kind === 'UNMAPPED' && field.mode !== 'EXPR' && field.mode !== 'CONST'}
                style={{ padding: 0 }}
                icon={<Trash2 size={13} strokeWidth={1.9} />}
              >
                清空来源
              </Button>
            </Popconfirm>
            {!(tab === 'CONST_EXPR' && constOrExpr === 'EXPR') && (
              <Button
                type="link"
                size="small"
                style={{ padding: 0, color: 'var(--text-muted)' }}
                icon={<Code2 size={13} strokeWidth={1.9} />}
                onClick={handleSwitchToFormulaEscape}
              >
                切换为手写公式
              </Button>
            )}
          </Space>
          <Space size={8}>
            <Button onClick={onClose}>取消</Button>
            {tab !== 'DIRECT' && (
              <Button type="primary" onClick={handleSubmit}>
                确定
              </Button>
            )}
          </Space>
        </div>
      }
      styles={{ body: { padding: 0 } }}
    >
      <div className="ssp-layout">
        {/* Left Navigation */}
        <div className="ssp-sidebar">
          {TAB_ITEMS.map((item) => {
            const active = tab === item.id;
            const descText =
              item.id === 'PARENT_PK' && isSplitJob ? '拆表共用 / 跨表关联' : item.desc;
            return (
              <div key={item.id} className={`ssp-nav-item-wrap${active ? ' is-active' : ''}`}>
                <button
                  type="button"
                  className={`ssp-nav-item${active ? ' is-active' : ''}`}
                  onClick={() => setTab(item.id)}
                >
                  <span className="ssp-nav-icon">{item.icon}</span>
                  <span className="ssp-nav-text">
                    <span className="ssp-nav-label">{item.label}</span>
                    <span className="ssp-nav-desc">{descText}</span>
                  </span>
                </button>
                <span className="ssp-nav-help-slot">
                  <PickerHelpIcon helpKey={getTabHelpKey(item.id)} size={13} placement="rightTop" />
                </span>
              </div>
            );
          })}
        </div>

        {/* Right Form Panel */}
        <div className="ssp-body">
          {(() => {
            const activeTabItem = TAB_ITEMS.find((t) => t.id === tab);
            if (!activeTabItem) return null;
            return (
              <div className="ssp-mode-header">
                <div className="ssp-mode-header-left">
                  <span className="ssp-mode-header-icon">{activeTabItem.icon}</span>
                  <span className="ssp-mode-header-title">{activeTabItem.label}</span>
                  <span className="ssp-mode-header-desc">{activeTabItem.desc}</span>
                </div>
                <PickerHelpIcon
                  helpKey={getTabHelpKey(tab)}
                  size={12}
                  label="详细说明"
                  placement="bottomRight"
                />
              </div>
            );
          })()}

          {tab === 'DIRECT' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {isSplitJob && quickShareCandidates.length > 0 && (
                <div className="ssp-split-quick-bar">
                  <div className="ssp-split-quick-head">
                    <span className="ssp-split-quick-title">
                      <Link2 size={13} strokeWidth={2.1} />
                      <span>本任务 1 拆多表快捷共用（点一下直接复用）：</span>
                      <PickerHelpIcon helpKey="SPLIT_SHARED_PK" size={12} placement="bottomLeft" />
                    </span>
                    {shareableSplitFields.length > quickShareCandidates.length || formulaShareCandidates.length > 0 ? (
                      <Button
                        type="link"
                        size="small"
                        style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-2xs)' }}
                        onClick={() => {
                          if (formulaShareCandidates.length > 0 && shareableSplitFields.length > genShareCandidates.length) {
                            setShowFormulaSplitCandidates(true);
                          }
                          setTab('PARENT_PK');
                        }}
                      >
                        查看全部 ({shareableSplitFields.length})
                      </Button>
                    ) : null}
                  </div>
                  <div className="ssp-split-quick-chips">
                    {quickShareCandidates.map((cand) => (
                      <Button
                        key={`${cand.targetIdx}_${cand.fieldIdx}`}
                        size="small"
                        onClick={() => handleApplySplitShare(cand)}
                      >
                        <span style={{ fontWeight: 600 }}>表{cand.targetIdx + 1}</span>
                        <span className="mono" style={{ marginLeft: 4 }}>
                          {cand.table}.{cand.targetCol}
                        </span>
                        <span style={{ color: 'var(--text-muted)', marginLeft: 4, fontSize: 'var(--fs-2xs)' }}>
                          ({cand.category === 'ID_GEN' ? cand.summary : '公式'})
                        </span>
                      </Button>
                    ))}
                  </div>
                </div>
              )}

              {currentDirectSrcCol && (
                <div className="ssp-upgrade-bar">
                  <div className="ssp-upgrade-title">
                    <Zap size={13} strokeWidth={2.1} />
                    <span>
                      用 <span className="mono">{currentDirectSrcCol}</span> 做进一步转换：
                    </span>
                    <PickerHelpIcon helpKey="DIRECT_UPGRADE" size={12} placement="bottomLeft" />
                  </div>
                  <Space size={6} wrap style={{ marginTop: 6 }}>
                    <Button
                      size="small"
                      icon={<KeyRound size={12} />}
                      onClick={() => {
                        setParentLocalCol(currentDirectSrcCol);
                        setTab('PARENT_PK');
                      }}
                    >
                      转成主表新ID
                    </Button>
                    <Button
                      size="small"
                      icon={<Search size={12} />}
                      onClick={() => {
                        setTargetLkp((prev) => ({
                          ...prev,
                          visualOrSql: 'VISUAL',
                          conditions: [{ col: '', valType: 'SOURCE_COL', val: currentDirectSrcCol }],
                        }));
                        setTab('TARGET_LOOKUP');
                      }}
                    >
                      去新库查值
                    </Button>
                    <Button
                      size="small"
                      icon={<Database size={12} />}
                      onClick={() => {
                        setSourceLkp((prev) => ({
                          ...prev,
                          visualOrSql: 'VISUAL',
                          conditions: [{ col: '', valType: 'SOURCE_COL', val: currentDirectSrcCol }],
                        }));
                        setTab('SOURCE_LOOKUP');
                      }}
                    >
                      去老库查值
                    </Button>
                    <Button
                      size="small"
                      icon={<BookOpen size={12} />}
                      onClick={() => {
                        onSwitchToDict(currentDirectSrcCol);
                        onClose();
                      }}
                    >
                      字典翻译
                    </Button>
                  </Space>
                </div>
              )}

              <Input
                ref={(node) => {
                  searchInputRef.current = node?.input || null;
                }}
                allowClear
                placeholder="搜索老表列名、注释、类型或 PK，点击即选中..."
                value={colSearch}
                onChange={(e) => setColSearch(e.target.value)}
              />

              <div className="ssp-col-list">
                {filteredSrcCols.length === 0 ? (
                  <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="无匹配的老表字段" style={{ margin: '24px 0' }} />
                ) : (
                  filteredSrcCols.map((col) => {
                    const isSelected = currentDirectSrcCol.toLowerCase() === col.name.toLowerCase();
                    const fullType = formatColumnType(col);
                    return (
                      <button
                        key={col.name}
                        type="button"
                        className={`ssp-col-item${isSelected ? ' is-selected' : ''}`}
                        onClick={() => {
                          onApply({ kind: 'DIRECT', sourceCol: col.name }, { currentJobCode });
                          onClose();
                        }}
                      >
                        <div className="dual-option" style={{ width: '100%' }}>
                          <div className="dual-option-top">
                            <span className="dual-option-primary" title={col.name}>
                              {col.name}
                            </span>
                            <span className="dual-option-meta">
                              {col.primaryKey && <span className="dual-option-badge-pk">PK</span>}
                              {col.nullable === false && (
                                <span className="dual-option-badge-req" title="必填 (NOT NULL)">
                                  *
                                </span>
                              )}
                              {fullType && <span>{fullType}</span>}
                            </span>
                          </div>
                          {col.comment && <div className="dual-option-secondary">{col.comment}</div>}
                        </div>
                      </button>
                    );
                  })
                )}
              </div>
            </div>
          )}

          {tab === 'PARENT_PK' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
              {isSplitJob && (shareableSplitFields.length > 0 || excludedExplodeTables.length > 0) && (
                <div className="ssp-split-pk-card is-multi">
                  <div className="ssp-split-card-header">
                    <div style={{ fontWeight: 600, display: 'flex', alignItems: 'center', gap: 6 }}>
                      <Link2 size={14} strokeWidth={2.1} />
                      <span>复用本任务其他拆表字段（同源行共用，不会错位）</span>
                      <PickerHelpIcon helpKey="SPLIT_SHARED_PK" size={12} placement="bottomLeft" />
                    </div>
                    {formulaShareCandidates.length > 0 && (
                      <Checkbox
                        checked={showFormulaSplitCandidates}
                        onChange={(e) => setShowFormulaSplitCandidates(e.target.checked)}
                      >
                        <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-secondary)' }}>
                          含公式字段 ({formulaShareCandidates.length})
                        </span>
                      </Checkbox>
                    )}
                  </div>

                  {(() => {
                    const visibleList = showFormulaSplitCandidates
                      ? shareableSplitFields
                      : genShareCandidates;
                    if (visibleList.length === 0) {
                      return (
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                          其他拆表暂未配置「自动生成 ID」字段
                          {formulaShareCandidates.length > 0
                            ? '，可勾选右上角「含公式字段」复用手写公式列。'
                            : '（先在对应拆表配好新主键后即可在此一键共用）。'}
                        </div>
                      );
                    }
                    return (
                      <div className="ssp-split-candidate-list">
                        {visibleList.map((cand) => {
                          const isCurrentShare =
                            initialIntent.kind === 'SHARED_SPLIT_PK' &&
                            ((cand.ctxVarName &&
                              initialIntent.ctxVarName?.toLowerCase() === cand.ctxVarName.toLowerCase()) ||
                              (initialIntent.primaryTargetIdx === cand.targetIdx &&
                                initialIntent.primaryFieldIdx === cand.fieldIdx));
                          const showGuardTag = Boolean(cand.willRouteGuard);
                          return (
                            <div
                              key={`${cand.targetIdx}_${cand.fieldIdx}`}
                              className={`ssp-split-candidate-row${isCurrentShare ? ' is-current' : ''}`}
                            >
                              <div className="ssp-split-candidate-info">
                                <div className="ssp-split-candidate-top">
                                  <StatusPill tone="blue" style={{ fontSize: 'var(--fs-2xs)', padding: '0 5px', lineHeight: 1.5 }}>
                                    表{cand.targetIdx + 1}
                                  </StatusPill>
                                  <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                                    {cand.table}.{cand.targetCol}
                                  </span>
                                  {cand.isTargetPk && <span className="dual-option-badge-pk">PK</span>}
                                  <StatusPill
                                    tone={cand.category === 'ID_GEN' ? 'violet' : 'neutral'}
                                    style={{ fontSize: 'var(--fs-2xs)', padding: '0 5px', lineHeight: 1.5 }}
                                  >
                                    {cand.category === 'ID_GEN' ? '生成ID' : cand.category === 'CTX_VAR' ? '上下文变量' : '公式'}
                                  </StatusPill>
                                  {showGuardTag && (
                                    <Tooltip title={`源表配有分流条件，共用时自动加分流守卫避免跳号：${cand.routeCondition}`}>
                                      <span>
                                        <StatusPill tone="amber" style={{ fontSize: 'var(--fs-2xs)', padding: '0 5px', lineHeight: 1.5 }}>
                                          分流防跳号
                                        </StatusPill>
                                      </span>
                                    </Tooltip>
                                  )}
                                </div>
                                <div className="ssp-split-candidate-sub">
                                  {cand.targetColComment ? `${cand.targetColComment} · ` : ''}
                                  <span className="mono">{cand.summary}</span>
                                </div>
                              </div>
                              <Button
                                type={isCurrentShare ? 'default' : 'primary'}
                                size="small"
                                onClick={() => handleApplySplitShare(cand)}
                              >
                                {isCurrentShare ? '当前已用' : '直接共用'}
                              </Button>
                            </div>
                          );
                        })}
                      </div>
                    );
                  })()}

                  {excludedExplodeTables.length > 0 && (
                    <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                      注：已开启「行炸裂」的拆表（
                      {excludedExplodeTables.map((x) => `表${x.targetIdx + 1} ${x.table}`).join('、')}
                      ）每行产出多条记录，不能作为单值共享源头（但可引用非炸裂主表的主键）。
                    </div>
                  )}
                </div>
              )}

              <div className="form-section-title" style={{ marginBottom: 0 }}>
                {isSplitJob ? '跨任务关联其他主表（按老外键换主表新主键）' : '按老外键找到主表的新主键'}
              </div>

              <div>
                <div className="ssp-field-label">
                  <span>1. 关联哪张主表 *</span>
                  <PickerHelpIcon helpKey="PARENT_SELECT_JOB" size={12} placement="topLeft" />
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder="搜索主表任务名或表名"
                  value={parentJobId || undefined}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 360, maxWidth: 480 } } }}
                  options={parentProviderDualOptions}
                  onChange={(v) => {
                    if (!v) {
                      userClearedParentRef.current = true;
                      setParentJobId('');
                      setEnableOldKeyOverride('');
                      return;
                    }
                    userClearedParentRef.current = false;
                    setParentJobId(v);
                    const hit = otherProviders.find((x) => x.provider.jobId === v)?.provider;
                    if (hit?.idMappingEnabled && hit.domain) {
                      setParentDomainManual(hit.domain);
                    }
                    setEnableOldKeyOverride(hit?.sourcePkCols?.[0] || '');
                  }}
                />
              </div>

              {!selectedParentProvider && parentDomainManual.trim() && (
                <Alert
                  type="info"
                  showIcon
                  message={
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      当前保留自定义/未匹配关联分组：<span className="mono" style={{ fontWeight: 600 }}>{parentDomainManual}</span>（未选择上方主表时将原样保留，不覆写）
                    </span>
                  }
                />
              )}

              {selectedParentProvider && !selectedParentProvider.idMappingEnabled && (
                <Alert
                  type="warning"
                  showIcon
                  icon={<AlertTriangle size={15} />}
                  message={`主表「${selectedParentProvider.jobName}」还未开启主键关联记录`}
                  description={
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 8, marginTop: 4 }}>
                      <div style={{ fontSize: 'var(--fs-xs)' }}>
                        不用切回主表，点下方按钮直接帮它开启（会自动保存主表，可随时回滚）。
                      </div>
                      <Space size={8} wrap align="center">
                        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                          主表老主键：
                        </span>
                        <Select
                          size="small"
                          showSearch
                          allowClear
                          loading={parentSrcColsLoading}
                          style={{ width: 220 }}
                          placeholder={selectedParentProvider.sourcePkCols?.[0] || '自动识别（可搜主表列）'}
                          value={enableOldKeyOverride || undefined}
                          filterOption={filterDualOption}
                          optionRender={renderDualOption}
                          labelRender={parentSrcColLabelRender}
                          popupMatchSelectWidth={false}
                          styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                          options={parentSrcColDualOptions}
                          onChange={(v) => setEnableOldKeyOverride(v || '')}
                        />
                        <Button
                          type="primary"
                          size="small"
                          loading={enablingParent}
                          icon={<Zap size={12} />}
                          onClick={handleOneClickEnableParent}
                        >
                          一键帮主表开启
                        </Button>
                      </Space>
                    </div>
                  }
                />
              )}

              {selectedParentProvider && selectedParentProvider.idMappingEnabled && (
                <Alert
                  type="success"
                  showIcon
                  icon={<CheckCircle2 size={15} />}
                  message={
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      主表已就绪：按老表 <span className="mono">{selectedParentProvider.oldKeyExpr}</span> 自动换成新主键
                    </span>
                  }
                />
              )}

              <Row gutter={12}>
                <Col span={14}>
                  <div className="ssp-field-label">
                    <span>2. 本表对应的老外键列 *</span>
                    <PickerHelpIcon helpKey="PARENT_LOCAL_COL" size={12} placement="topLeft" />
                  </div>
                  <Select
                    showSearch
                    style={{ width: '100%' }}
                    placeholder="按列名/注释/类型搜索老表外键列"
                    value={parentLocalCol || undefined}
                    filterOption={filterDualOption}
                    optionRender={renderDualOption}
                    labelRender={srcColLabelRender}
                    popupMatchSelectWidth={false}
                    styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                    options={srcColDualOptions}
                    onChange={(v) => setParentLocalCol(v || '')}
                  />
                </Col>
                <Col span={10}>
                  <div className="ssp-field-label">
                    <span>3. 找不到时的默认值（选填）</span>
                    <PickerHelpIcon helpKey="PARENT_DEFAULT_VAL" size={12} placement="topRight" />
                  </div>
                  <Input
                    className="mono"
                    placeholder="留空为 NULL"
                    value={parentDefaultVal}
                    onChange={(e) => {
                      setParentDefaultVal(e.target.value);
                      setParentDefaultValIsNumeric(undefined);
                    }}
                  />
                </Col>
              </Row>

              <Space size={16} wrap>
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                  <Checkbox checked={parentTrimKey} onChange={(e) => setParentTrimKey(e.target.checked)}>
                    <span style={{ fontSize: 'var(--fs-xs)' }}>匹配前去首尾空格</span>
                  </Checkbox>
                  <PickerHelpIcon helpKey="PARENT_TRIM" size={12} placement="topLeft" />
                </span>
                {selectedParentProvider && (
                  <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                    <Checkbox checked={parentAutoDep} onChange={(e) => setParentAutoDep(e.target.checked)}>
                      <span style={{ fontSize: 'var(--fs-xs)' }}>
                        自动先跑主表「{selectedParentProvider.jobName}」，再跑本表
                      </span>
                    </Checkbox>
                    <PickerHelpIcon helpKey="PARENT_AUTO_DEP" size={12} placement="topRight" />
                  </span>
                )}
              </Space>
            </div>
          )}

          {tab === 'TARGET_LOOKUP' && renderLookupForm(true)}
          {tab === 'SOURCE_LOOKUP' && renderLookupForm(false)}

          {tab === 'ID_GEN' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
              {isSplitJob && genShareCandidates.length > 0 && initialIntent.kind !== 'ID_GEN' && (
                <Alert
                  type="info"
                  showIcon
                  message={
                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                      <span style={{ fontSize: 'var(--fs-xs)' }}>
                        本任务 <strong>表{genShareCandidates[0].targetIdx + 1}</strong>{' '}
                        <span className="mono">{genShareCandidates[0].table}.{genShareCandidates[0].targetCol}</span>{' '}
                        已配置「{genShareCandidates[0].summary}」。如本列需共用同一 ID，请直接复用，避免重复发号导致主子表错位。
                      </span>
                      <Space size={6}>
                        <Button
                          type="primary"
                          size="small"
                          icon={<Link2 size={12} />}
                          onClick={() => handleApplySplitShare(genShareCandidates[0])}
                        >
                          一键共用
                        </Button>
                        {genShareCandidates.length > 1 && (
                          <Button
                            size="small"
                            onClick={() => setTab('PARENT_PK')}
                          >
                            选其他拆表
                          </Button>
                        )}
                      </Space>
                    </div>
                  }
                />
              )}

              <div className="ssp-gen-grid">
                {GEN_MODE_CARDS.map((card) => {
                  const isUuid736 = card.id === 'UUID7_32' && genType === 'UUID7';
                  const isSelected = genType === card.id || isUuid736;
                  const displayTitle = isUuid736 ? '36位有序 UUIDv7' : card.title;
                  return (
                    <div key={card.id} className={`ssp-gen-card-wrap${isSelected ? ' is-selected' : ''}`}>
                      <button
                        type="button"
                        className={`ssp-gen-card${isSelected ? ' is-selected' : ''}`}
                        onClick={() => {
                          if (!isUuid736) {
                            setGenType(card.id);
                          }
                        }}
                      >
                        <div
                          className="ssp-gen-card-title"
                          style={{ display: 'inline-flex', alignItems: 'center', gap: 5, flexWrap: 'wrap' }}
                        >
                          <span>{displayTitle}</span>
                          {card.badge && (
                            <StatusPill
                              tone="violet"
                              style={{ fontSize: 10, padding: '0 5px', lineHeight: 1.45, fontWeight: 600 }}
                            >
                              {card.badge}
                            </StatusPill>
                          )}
                        </div>
                        <div className="ssp-gen-card-desc">{card.desc}</div>
                      </button>
                      <span className="ssp-gen-card-help">
                        <PickerHelpIcon
                          helpKey={getGenCardHelpKey(isUuid736 ? 'UUID7' : card.id)}
                          size={12}
                          placement="bottomRight"
                        />
                      </span>
                    </div>
                  );
                })}
              </div>

              {genType === 'TABLE_SEQ' ? (
                tableSeqEnabled ? (
                  <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                    <Row gutter={12}>
                      <Col span={16}>
                        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
                          <span className="ssp-field-label" style={{ marginBottom: 0 }}>
                            选择序列编码 *
                          </span>
                          <Button type="link" size="small" style={{ padding: 0, height: 'auto' }} onClick={onOpenTableSeqModal}>
                            管理序列表
                          </Button>
                        </div>
                        <Select
                          showSearch
                          style={{ width: '100%' }}
                          placeholder="搜索序列编码或前缀"
                          value={genSeqCode || undefined}
                          filterOption={filterDualOption}
                          optionRender={renderDualOption}
                          popupMatchSelectWidth={false}
                          styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                          options={seqDualOptions}
                          onChange={(v) => setGenSeqCode(v || '')}
                        />
                      </Col>
                      <Col span={8}>
                        <div className="ssp-field-label">
                          <span>覆盖补零位数（选填）</span>
                          <PickerHelpIcon helpKey="GEN_PAD_WIDTH" size={12} placement="topRight" />
                        </div>
                        <InputNumber
                          className="mono"
                          style={{ width: '100%' }}
                          min={1}
                          max={64}
                          precision={0}
                          placeholder="默认按表配置"
                          value={genPadWidth}
                          onChange={(v) => setGenPadWidth(typeof v === 'number' && v > 0 ? Math.floor(v) : null)}
                        />
                      </Col>
                    </Row>
                    {(() => {
                      const entry = sortedSeqEntries.find(
                        (e) => e.code.toLowerCase() === (genSeqCode || '').trim().toLowerCase()
                      );
                      if (!entry) return null;
                      const previewText =
                        genPadWidth && genPadWidth > 0 && entry.nextPreview !== undefined && entry.nextPreview !== null
                          ? `${entry.prefix || ''}${String(entry.nextPreview).padStart(genPadWidth, '0')}`
                          : entry.formattedNextPreview || String(entry.nextPreview);
                      return (
                        <div style={{ marginTop: 8, display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap', fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                          <span>下一个号：</span>
                          <StatusPill tone="violet" mono>
                            {previewText}
                          </StatusPill>
                          {genPadWidth && genPadWidth > 0 && (
                            <StatusPill tone="blue" mono>
                              覆盖补零 {genPadWidth} 位
                            </StatusPill>
                          )}
                          <span>（迁完自动更新序号，试跑不影响）</span>
                        </div>
                      );
                    })()}
                  </div>
                ) : (
                  <Alert
                    type="warning"
                    showIcon
                    message="还没配置业务序列表"
                    description={
                      <div style={{ display: 'flex', flexDirection: 'column', gap: 8, marginTop: 4 }}>
                        <span style={{ fontSize: 'var(--fs-xs)' }}>
                          点下方按钮直接选定新库序列表，配完马上就能选编码：
                        </span>
                        <div>
                          <Button type="primary" size="small" icon={<Hash size={12} />} onClick={onOpenTableSeqModal}>
                            去配置业务序列表
                          </Button>
                        </div>
                      </div>
                    }
                  />
                )
              ) : genType === 'SEQ_NEXT' ? (
                <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                  <div className="ssp-field-label">目标表名</div>
                  <Select
                    showSearch
                    allowClear
                    style={{ width: '100%' }}
                    placeholder={`搜索目标表名或注释（默认 ${targetTableName}）`}
                    value={genSeqTargetTable || undefined}
                    filterOption={filterDualOption}
                    optionRender={renderDualOption}
                    labelRender={targetTableLabelRender}
                    popupMatchSelectWidth={false}
                    styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                    options={targetTableDualOptions}
                    onChange={(v) => setGenSeqTargetTable(v || '')}
                  />
                </div>
              ) : genType === 'UUID7_32' || genType === 'UUID7' ? (
                <div
                  className="form-section-group"
                  style={{
                    padding: '10px 12px',
                    marginBottom: 0,
                    display: 'flex',
                    flexDirection: 'column',
                    gap: 8,
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                  }}
                >
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      gap: 8,
                      flexWrap: 'wrap',
                    }}
                  >
                    <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                      RFC-9562 毫秒级时间递增有序 UUIDv7
                    </span>
                    <Segmented
                      size="small"
                      value={genType}
                      onChange={(v) => setGenType(v as IdGenType)}
                      options={[
                        { label: <span className="mono">32位紧凑 uuid7_32()</span>, value: 'UUID7_32' },
                        { label: <span className="mono">36位标准 uuid7()</span>, value: 'UUID7' },
                      ]}
                    />
                  </div>
                  <div style={{ lineHeight: 1.55 }}>
                    前 48 位编码毫秒时间戳并在同毫秒内单调递增，百万行批量写入字符主键时保持顺序插入，大幅消除数据库 B-Tree 索引页分裂与写放大。
                    {genType === 'UUID7' ? (
                      <>
                        {' '}
                        当前输出 36 位带连字符标准格式（<span className="code-inline">uuid7()</span>）。
                      </>
                    ) : (
                      <>
                        {' '}
                        当前输出 32 位无连字符紧凑格式（<span className="code-inline">uuid7_32()</span>）。
                      </>
                    )}
                  </div>
                </div>
              ) : (
                <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0, fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                  {genType === 'SNOWFLAKE'
                    ? '每行自动生成唯一的 64 位长数字 ID。'
                    : genType === 'UUID'
                      ? '每行自动生成带连字符的 36 位标准 UUID 字符串。'
                      : '每行自动生成无连字符的 32 位紧凑 UUID 字符串。'}
                </div>
              )}

              <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                  <Checkbox
                    checked={isCurrentTargetRowExplode ? false : genExpose}
                    disabled={isCurrentTargetRowExplode}
                    onChange={(e) => setGenExpose(e.target.checked)}
                  >
                    <span style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
                      让其他子表能关联这个新主键
                    </span>
                  </Checkbox>
                  <PickerHelpIcon helpKey="GEN_EXPOSE_CHILD" size={12} placement="topLeft" />
                </div>
                <div style={{ fontSize: 'var(--fs-xs)', color: isCurrentTargetRowExplode ? 'var(--status-amber-text)' : 'var(--text-muted)', paddingLeft: 24, marginTop: 3 }}>
                  {isCurrentTargetRowExplode
                    ? '当前目标表已开启「行炸裂（一列拆多行）」，每条源记录会产出多行数据，主键必须每行独立生成，禁止提升为行级共享变量（避免多行主键重复冲突）。'
                    : '勾选后，子表可以直接按老主键找到这里生成的新主键。'}
                </div>
                {!isCurrentTargetRowExplode && genExpose && (
                  <Row gutter={12} style={{ marginTop: 10, paddingLeft: 24 }}>
                    <Col span={13}>
                      <div className="ssp-field-label">老表主键列（子表按此列匹配）</div>
                      <Select
                        showSearch
                        style={{ width: '100%' }}
                        value={genOldKeyCol || undefined}
                        filterOption={filterDualOption}
                        optionRender={renderDualOption}
                        labelRender={srcColLabelRender}
                        popupMatchSelectWidth={false}
                        styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                        options={srcColDualOptions}
                        onChange={(v) => setGenOldKeyCol(v || '')}
                      />
                    </Col>
                    <Col span={11}>
                      <div className="ssp-field-label">
                        <span>关联标识（留空自动生成）</span>
                        <PickerHelpIcon helpKey="GEN_DOMAIN" size={12} placement="topRight" />
                      </div>
                      <Input
                        className="mono"
                        placeholder={`MAP_${targetTableName.toUpperCase()}`}
                        value={genDomain}
                        onChange={(e) => setGenDomain(e.target.value)}
                      />
                    </Col>
                    <Col span={24} style={{ marginTop: 8 }}>
                      <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                        <Checkbox checked={genTrimOldKey} onChange={(e) => setGenTrimOldKey(e.target.checked)}>
                          <span style={{ fontSize: 'var(--fs-xs)' }}>老主键去首尾空格</span>
                        </Checkbox>
                        <PickerHelpIcon helpKey="PARENT_TRIM" size={12} placement="topLeft" />
                      </span>
                    </Col>
                  </Row>
                )}
              </div>
            </div>
          )}

          {tab === 'CONST_EXPR' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
              <Segmented
                value={constOrExpr}
                onChange={(v) => setConstOrExpr(v as 'CONST' | 'EXPR')}
                options={[
                  { label: '固定值', value: 'CONST' },
                  { label: '手写公式', value: 'EXPR' },
                ]}
              />
              {constOrExpr === 'CONST' ? (
                <div>
                  <div className="ssp-field-label">
                    <span>固定值（每行写入相同内容）</span>
                    <PickerHelpIcon helpKey="CONST_VALUE" size={12} placement="topLeft" />
                  </div>
                  <Input
                    autoFocus
                    className="mono"
                    placeholder="如 0、MIGRATION、CNY"
                    value={constVal}
                    onChange={(e) => setConstVal(e.target.value)}
                  />
                </div>
              ) : (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                  {sharedPeerCount > 0 && (
                    <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                      <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)', marginBottom: 6 }}>
                        还有 {sharedPeerCount} 个拆表字段正在共用这个公式
                      </div>
                      <Radio.Group
                        value={sharedEditScope}
                        onChange={(e) => setSharedEditScope(e.target.value)}
                      >
                        <Space direction="vertical" size={4}>
                          <Radio value="SELF_ONLY">
                            <span style={{ fontSize: 'var(--fs-xs)' }}>
                              <strong>只改这一列</strong>（断开共享，不影响其他拆表）
                            </span>
                          </Radio>
                          <Radio value="ALL_SHARED">
                            <span style={{ fontSize: 'var(--fs-xs)' }}>
                              <strong>同时更新所有共用此公式的列</strong>（共 {sharedPeerCount + 1} 列）
                            </span>
                          </Radio>
                        </Space>
                      </Radio.Group>
                    </div>
                  )}
                  <div>
                    <div className="ssp-field-label">
                      <span>自定义公式（支持自动补全与沙盒试算）</span>
                      <PickerHelpIcon helpKey="CUSTOM_EXPR" size={12} placement="topLeft" />
                    </div>
                    <Suspense fallback={<Input.TextArea rows={3} disabled placeholder="加载公式编辑器..." />}>
                      <ExpressionEditor
                        value={rawExpr}
                        contextData={exprContextData}
                        targetColMeta={exprTargetColMeta}
                        explodeItemAlias={exprContextData.explodeItemAlias ?? null}
                        rowTransforms={field.transforms}
                        sampleRows={exprSampleRows}
                        projectId={projectId}
                        allowClear
                        autoFocus
                        showInlineMessage
                        placeholder="输入函数或字段，如 concat(A, '-', B)、now()"
                        onChange={setRawExpr}
                      />
                    </Suspense>
                  </div>
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </Modal>
  );
}
