import React, { Suspense, lazy, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  AutoComplete,
  Button,
  Checkbox,
  Col,
  Empty,
  Input,
  Modal,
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
import type { ExpressionCompletionContextData, ExprSourceColumn } from './expressionCompletions';
import {
  decodeFieldIntent,
  discoverReusableLookups,
  type ApplyFieldIntentOptions,
  type IdGenType,
  type LookupCondition,
  type SourceIntent,
} from './sourceIntentCodec';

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

const GEN_MODE_CARDS: Array<{ id: IdGenType; title: string; desc: string }> = [
  { id: 'TABLE_SEQ', title: '业务序列表', desc: '带前缀补零，迁完自动更新' },
  { id: 'SEQ_NEXT', title: '纯数字自增', desc: '按表连续递增' },
  { id: 'SNOWFLAKE', title: '雪花 ID', desc: '全局唯一长数字' },
  { id: 'UUID32', title: 'UUID', desc: '32位随机字符' },
];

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

  const initialIntent = useMemo(
    () => decodeFieldIntent(dsl, targetIdx, fieldIdx, field, idMapProviders),
    [dsl, targetIdx, fieldIdx, field, idMapProviders]
  );

  // Detect whether current task is 1:N and primary target has a PK generator we can share
  const primarySplitPkInfo = useMemo(() => {
    if (targetIdx <= 0 || !dsl.targets?.[0]) return null;
    const primary = dsl.targets[0];
    for (let i = 0; i < (primary.fieldMappings || []).length; i++) {
      const dec = decodeFieldIntent(dsl, 0, i, primary.fieldMappings[i], idMapProviders);
      if (dec.kind === 'ID_GEN') {
        return {
          primaryTable: primary.table,
          primaryTargetCol: primary.fieldMappings[i].targetCol,
          ctxVarName: dec.backedByCtxVar,
          genType: dec.genType,
          seqCode: dec.seqCode,
        };
      }
    }
    return null;
  }, [dsl, targetIdx, idMapProviders]);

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
    () => discoverReusableLookups(dsl, 'TARGET_LOOKUP', targetIdx, fieldIdx),
    [dsl, targetIdx, fieldIdx]
  );
  const reusableSourceLookups = useMemo(
    () => discoverReusableLookups(dsl, 'SOURCE_LOOKUP', targetIdx, fieldIdx),
    [dsl, targetIdx, fieldIdx]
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
  const [parentAutoDep, setParentAutoDep] = useState(true);
  const [enablingParent, setEnablingParent] = useState(false);
  const [enableOldKeyOverride, setEnableOldKeyOverride] = useState('');
  const [parentSrcCols, setParentSrcCols] = useState<ExprSourceColumn[]>([]);
  const [parentSrcColsLoading, setParentSrcColsLoading] = useState(false);

  // LOOKUP (target & source) state
  const [lkpVisualOrSql, setLkpVisualOrSql] = useState<'VISUAL' | 'SQL'>('VISUAL');
  const [lkpTable, setLkpTable] = useState('');
  const [lkpSchema, setLkpSchema] = useState('');
  const [lkpConditions, setLkpConditions] = useState<LookupCondition[]>([
    { col: '', valType: 'SOURCE_COL', val: '' },
  ]);
  const [lkpOrderByCol, setLkpOrderByCol] = useState('');
  const [lkpOrderDir, setLkpOrderDir] = useState<'ASC' | 'DESC'>('DESC');
  const [lkpReturnCol, setLkpReturnCol] = useState('');
  const [lkpDefaultVal, setLkpDefaultVal] = useState('');
  const [lkpAutoDep, setLkpAutoDep] = useState(true);
  const [lkpSqlText, setLkpSqlText] = useState('');
  const [lkpSqlArgs, setLkpSqlArgs] = useState<string[]>([]);
  const [lkpSqlIsRow, setLkpSqlIsRow] = useState(true);
  const [lkpCols, setLkpCols] = useState<ExprSourceColumn[]>([]);
  const [lkpColsLoading, setLkpColsLoading] = useState(false);
  const [sqlTableCols, setSqlTableCols] = useState<ExprSourceColumn[]>([]);
  const [sharedEditScope, setSharedEditScope] = useState<'SELF_ONLY' | 'ALL_SHARED'>('SELF_ONLY');

  // ID_GEN state
  const [genType, setGenType] = useState<IdGenType>('TABLE_SEQ');
  const [genSeqCode, setGenSeqCode] = useState('');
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

  // Re-initialize form whenever modal opens for a field
  useEffect(() => {
    if (!open) return;
    setColSearch('');
    setSharedEditScope('SELF_ONLY');
    setParentAutoDep(true);
    setLkpAutoDep(true);

    const it = initialIntent;
    const fallbackSrcCol =
      (it.kind === 'DIRECT' && it.sourceCol) ||
      field.sourceCol ||
      srcColumns.find((c) => c.name.toLowerCase() === (field.targetCol || '').toLowerCase())?.name ||
      srcColumns[0]?.name ||
      '';

    // Default tab
    if (it.kind === 'UNMAPPED' || it.kind === 'DIRECT') setTab('DIRECT');
    else if (it.kind === 'PARENT_PK' || it.kind === 'SHARED_SPLIT_PK') setTab('PARENT_PK');
    else if (it.kind === 'TARGET_LOOKUP' || it.kind === 'TARGET_LOOKUP_SQL') setTab('TARGET_LOOKUP');
    else if (it.kind === 'SOURCE_LOOKUP' || it.kind === 'SOURCE_LOOKUP_SQL') setTab('SOURCE_LOOKUP');
    else if (it.kind === 'ID_GEN') setTab('ID_GEN');
    else setTab('CONST_EXPR');

    // Init PARENT_PK
    if (it.kind === 'PARENT_PK') {
      setParentJobId(it.parentJobId || otherProviders[0]?.provider.jobId || '');
      setParentDomainManual(it.domain || '');
      setParentLocalCol(it.localCol || fallbackSrcCol);
      setParentTrimKey(Boolean(it.trimKey));
      setParentDefaultVal(it.defaultVal || '');
    } else {
      setParentJobId(otherProviders[0]?.provider.jobId || '');
      setParentDomainManual('');
      setParentLocalCol(fallbackSrcCol);
      setParentTrimKey(false);
      setParentDefaultVal('');
    }
    setEnableOldKeyOverride('');

    // Init LOOKUP
    if (it.kind === 'TARGET_LOOKUP' || it.kind === 'SOURCE_LOOKUP') {
      setLkpVisualOrSql('VISUAL');
      setLkpTable(it.table || '');
      setLkpSchema(it.schema || '');
      setLkpConditions(
        it.conditions.length > 0
          ? it.conditions.map((c) => ({ ...c }))
          : [{ col: '', valType: 'SOURCE_COL', val: fallbackSrcCol }]
      );
      setLkpOrderByCol(it.orderByCol || '');
      setLkpOrderDir(it.orderDir || 'DESC');
      setLkpReturnCol(it.returnCol || '');
      setLkpDefaultVal(it.defaultVal || '');
      setLkpSqlText('');
      setLkpSqlArgs([]);
      setLkpSqlIsRow(true);
    } else if (it.kind === 'TARGET_LOOKUP_SQL' || it.kind === 'SOURCE_LOOKUP_SQL') {
      setLkpVisualOrSql('SQL');
      setLkpTable(it.tableHint || '');
      setLkpSchema('');
      setLkpSqlText(it.sql || '');
      setLkpSqlArgs((it.args || []).map((a) => a.trim()).filter(Boolean));
      setLkpSqlIsRow(it.isRowMode);
      setLkpReturnCol(it.returnCol || '');
      setLkpDefaultVal(it.defaultVal || '');
      setLkpConditions([{ col: '', valType: 'SOURCE_COL', val: fallbackSrcCol }]);
      setLkpOrderByCol('');
      setLkpOrderDir('DESC');
    } else {
      setLkpVisualOrSql('VISUAL');
      setLkpTable('');
      setLkpSchema('');
      setLkpConditions([{ col: '', valType: 'SOURCE_COL', val: fallbackSrcCol }]);
      setLkpOrderByCol('');
      setLkpOrderDir('DESC');
      setLkpReturnCol('');
      setLkpDefaultVal('');
      setLkpSqlText('');
      setLkpSqlArgs([]);
      setLkpSqlIsRow(true);
    }

    // Init ID_GEN
    const bestSeq = sortedSeqEntries[0]?.code || '';
    if (it.kind === 'ID_GEN') {
      setGenType(it.genType);
      setGenSeqCode(it.seqCode || bestSeq);
      setGenSeqTargetTable(it.seqTargetTable || targetTableName);
      setGenExpose(it.exposeForChildren);
      setGenOldKeyCol(it.oldKeyCol || defaultSourcePk);
      setGenTrimOldKey(Boolean(it.trimOldKey));
      setGenDomain(it.domain || dsl.idMappingOutput?.domain || '');
    } else {
      setGenType(tableSeqEnabled ? 'TABLE_SEQ' : 'SEQ_NEXT');
      setGenSeqCode(bestSeq);
      setGenSeqTargetTable(targetTableName);
      setGenExpose(false);
      setGenOldKeyCol(defaultSourcePk);
      setGenTrimOldKey(false);
      setGenDomain(dsl.idMappingOutput?.domain || '');
    }

    // Init CONST / EXPR
    if (it.kind === 'CONST') {
      setConstOrExpr('CONST');
      setConstVal(it.constVal ?? '');
      setRawExpr('');
    } else {
      setConstOrExpr('EXPR');
      setConstVal(field.constVal ?? '');
      setRawExpr(field.mode === 'EXPR' ? field.expr ?? '' : '');
    }

    window.setTimeout(() => {
      searchInputRef.current?.focus();
    }, 60);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, targetIdx, fieldIdx]);

  // Sync genSeqCode if user configures TableSequenceModal while picker is open
  useEffect(() => {
    if (open && tableSeqEnabled && !genSeqCode && sortedSeqEntries.length > 0) {
      setGenSeqCode(sortedSeqEntries[0].code);
    }
  }, [open, tableSeqEnabled, genSeqCode, sortedSeqEntries]);

  // Load lookup table columns lazily whenever lkpTable or tab changes
  useEffect(() => {
    if (!open) return;
    if (tab !== 'TARGET_LOOKUP' && tab !== 'SOURCE_LOOKUP') return;
    if (!lkpTable.trim()) {
      setLkpCols([]);
      return;
    }
    const loader = tab === 'TARGET_LOOKUP' ? loadTargetTableColumns : loadSourceTableColumns;
    if (!loader) return;
    let cancelled = false;
    setLkpColsLoading(true);
    loader(lkpTable.trim(), lkpSchema.trim() || undefined)
      .then((cols) => {
        if (!cancelled) setLkpCols(cols || []);
      })
      .catch(() => {
        if (!cancelled) setLkpCols([]);
      })
      .finally(() => {
        if (!cancelled) setLkpColsLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [open, tab, lkpTable, lkpSchema, loadTargetTableColumns, loadSourceTableColumns]);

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

  // Lazily load columns of table referenced in SQL mode's FROM clause for "取结果中的哪一列" autocomplete
  useEffect(() => {
    if (!open || (tab !== 'TARGET_LOOKUP' && tab !== 'SOURCE_LOOKUP') || lkpVisualOrSql !== 'SQL') {
      return;
    }
    const m = /\bFROM\s+([`"\[\]A-Za-z0-9_.$]+)/i.exec(lkpSqlText || '');
    if (!m) {
      setSqlTableCols([]);
      return;
    }
    const cleaned = m[1].replace(/[`"\[\]]/g, '');
    const parts = cleaned.split('.');
    const tbl = parts[parts.length - 1];
    const sch = parts.length >= 2 ? parts[0] : undefined;
    const loader = tab === 'TARGET_LOOKUP' ? loadTargetTableColumns : loadSourceTableColumns;
    if (!tbl || !loader) return;
    let cancelled = false;
    const timer = window.setTimeout(() => {
      loader(tbl, sch)
        .then((cols) => {
          if (!cancelled) setSqlTableCols(cols || []);
        })
        .catch(() => {
          if (!cancelled) setSqlTableCols([]);
        });
    }, 260);
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [open, tab, lkpVisualOrSql, lkpSqlText, loadTargetTableColumns, loadSourceTableColumns]);

  const detectedUpstreamTargetJob = useMemo(() => {
    if (tab !== 'TARGET_LOOKUP' || !lkpTable.trim()) return null;
    const tLower = lkpTable.trim().toLowerCase();
    return (
      idMapProviders.find(
        (p) =>
          (!currentJobCode || p.jobCode.toLowerCase() !== currentJobCode.toLowerCase()) &&
          (p.targetTables || []).some((t) => t.trim().toLowerCase() === tLower)
      ) || null
    );
  }, [tab, lkpTable, idMapProviders, currentJobCode]);

  const sharedPeerCount = useMemo(() => {
    if (
      (tab === 'TARGET_LOOKUP' && (initialIntent.kind === 'TARGET_LOOKUP' || initialIntent.kind === 'TARGET_LOOKUP_SQL')) ||
      (tab === 'SOURCE_LOOKUP' && (initialIntent.kind === 'SOURCE_LOOKUP' || initialIntent.kind === 'SOURCE_LOOKUP_SQL'))
    ) {
      return initialIntent.sharedPeerCount || 0;
    }
    return 0;
  }, [tab, initialIntent]);

  const filteredSrcCols = useMemo(() => {
    const q = colSearch.trim();
    if (!q) return srcColumns;
    return srcColumns.filter((c) =>
      matchesFuzzyFields([c.name, c.comment, formatColumnType(c)], q)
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

  const lkpColDualOptions = useMemo<DualSelectOption[]>(
    () =>
      buildColumnSelectOptions(
        lkpCols.map((c) => ({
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
    [lkpCols]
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
    lkpCols.forEach((c) => {
      if (c.name && c.comment) map[c.name.toLowerCase()] = c.comment;
    });
    return createTableLabelRender(map);
  }, [lkpCols]);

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
    sqlTableCols.forEach((c) => colMetaByLower.set(c.name.toLowerCase(), c));

    const orderedNames: string[] = [];
    const seen = new Set<string>();
    const addName = (raw: string) => {
      const cleaned = raw.trim().replace(/[`"\[\]]/g, '');
      if (!cleaned || cleaned === '*' || !/^[A-Za-z_][A-Za-z0-9_]*$/.test(cleaned)) return;
      if (seen.has(cleaned.toLowerCase())) return;
      seen.add(cleaned.toLowerCase());
      orderedNames.push(cleaned);
    };

    // 1. Parse aliases / column names directly from SELECT ... FROM
    const selMatch = /^\s*SELECT\s+(?:DISTINCT\s+)?([\s\S]+?)\s+FROM\b/i.exec(lkpSqlText || '');
    if (selMatch) {
      selMatch[1].split(',').forEach((seg) => {
        const s = seg.trim();
        const asMatch = /\bAS\s+([`"\[\]A-Za-z0-9_]+)\s*$/i.exec(s);
        if (asMatch) {
          addName(asMatch[1]);
        } else {
          const tail = s.split(/\s+/).pop() || '';
          const colOnly = tail.includes('.') ? tail.slice(tail.lastIndexOf('.') + 1) : tail;
          addName(colOnly);
        }
      });
    }
    // 2. Append loaded table columns
    sqlTableCols.forEach((c) => addName(c.name));

    return orderedNames.map((name) => {
      const meta = colMetaByLower.get(name.toLowerCase());
      const fullType = formatColumnType(meta);
      return {
        value: name,
        searchText: `${name} ${meta?.comment || ''} ${fullType}`.toLowerCase(),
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
  }, [lkpSqlText, sqlTableCols]);

  const currentDirectSrcCol =
    initialIntent.kind === 'DIRECT' ? initialIntent.sourceCol : field.sourceCol?.trim() || '';

  const handleApplyLookupReuse = (
    reuseKind: 'TARGET_LOOKUP' | 'SOURCE_LOOKUP',
    item: ReturnType<typeof discoverReusableLookups>[number]
  ) => {
    setLkpVisualOrSql('VISUAL');
    setLkpTable(item.table);
    setLkpSchema(item.schema || '');
    setLkpConditions(item.conditions.map((c) => ({ ...c })));
    setLkpOrderByCol(item.orderByCol || '');
    setLkpOrderDir(item.orderDir || 'DESC');
    // Suggest returnCol matching current target column name if present
    const loader = reuseKind === 'TARGET_LOOKUP' ? loadTargetTableColumns : loadSourceTableColumns;
    if (loader) {
      loader(item.table, item.schema)
        .then((cols) => {
          setLkpCols(cols || []);
          const exact = (cols || []).find(
            (c) => c.name.toLowerCase() === (field.targetCol || '').toLowerCase()
          );
          if (exact) setLkpReturnCol(exact.name);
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

  const handleSwitchToFormulaEscape = () => {
    setConstOrExpr('EXPR');
    setRawExpr(field.mode === 'EXPR' && field.expr ? field.expr : currentDirectSrcCol);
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
      if (lkpVisualOrSql === 'SQL') {
        if (!lkpSqlText.trim()) {
          message.warning('请输入查询 SQL');
          return;
        }
        if (lkpSqlIsRow && !lkpReturnCol.trim()) {
          message.warning('请填写要取结果中的哪一列');
          return;
        }
        const args = lkpSqlArgs.map((s) => s.trim()).filter(Boolean);
        onApply(
          {
            kind: isTgt ? 'TARGET_LOOKUP_SQL' : 'SOURCE_LOOKUP_SQL',
            sql: lkpSqlText.trim(),
            args,
            returnCol: lkpSqlIsRow ? lkpReturnCol.trim() : undefined,
            defaultVal: lkpDefaultVal.trim() || undefined,
            tableHint: lkpTable.trim() || undefined,
            isRowMode: lkpSqlIsRow,
          },
          {
            currentJobCode,
            targetSchema,
            sourceSchema,
            sharedEditScope,
            addDependsOnJobCode: isTgt && lkpAutoDep ? detectedUpstreamTargetJob?.jobCode : undefined,
          }
        );
        onClose();
        return;
      }

      if (!lkpTable.trim()) {
        message.warning(`请选择要查的${isTgt ? '新库' : '老库'}表`);
        return;
      }
      const validConds = lkpConditions.filter((c) => c.col.trim() && c.val.trim());
      if (validConds.length === 0) {
        message.warning('请至少填写 1 条匹配条件');
        return;
      }
      if (!lkpReturnCol.trim()) {
        message.warning('请选择要取哪一列的值');
        return;
      }
      onApply(
        {
          kind: isTgt ? 'TARGET_LOOKUP' : 'SOURCE_LOOKUP',
          table: lkpTable.trim(),
          schema: lkpSchema.trim() || undefined,
          conditions: validConds,
          orderByCol: lkpOrderByCol.trim() || undefined,
          orderDir: lkpOrderByCol.trim() ? lkpOrderDir : undefined,
          returnCol: lkpReturnCol.trim(),
          defaultVal: lkpDefaultVal.trim() || undefined,
        },
        {
          currentJobCode,
          targetSchema,
          sourceSchema,
          sharedEditScope,
          addDependsOnJobCode: isTgt && lkpAutoDep ? detectedUpstreamTargetJob?.jobCode : undefined,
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
      onApply(
        {
          kind: 'ID_GEN',
          genType,
          seqCode: genType === 'TABLE_SEQ' ? genSeqCode.trim() : undefined,
          seqTargetTable: genType === 'SEQ_NEXT' ? (genSeqTargetTable.trim() || targetTableName) : undefined,
          exposeForChildren: genExpose,
          oldKeyCol: genExpose ? (genOldKeyCol.trim() || defaultSourcePk) : undefined,
          trimOldKey: genExpose ? genTrimOldKey : false,
          domain: genExpose ? (genDomain.trim() || undefined) : undefined,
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
      onApply({ kind: 'RAW_EXPR', expr: rawExpr }, { currentJobCode });
    }
    onClose();
  };

  const renderLookupForm = (isTgt: boolean) => {
    const tableDualOptions = isTgt ? targetTableDualOptions : sourceTableDualOptions;
    const tableLabelRender = isTgt ? targetTableLabelRender : sourceTableLabelRender;
    const reusables = isTgt ? reusableTargetLookups : reusableSourceLookups;
    const dbLabel = isTgt ? '新库' : '老库';

    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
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

        {reusables.length > 0 && lkpVisualOrSql === 'VISUAL' && (
          <div className="ssp-reuse-banner">
            <div className="ssp-reuse-banner-title">
              <Zap size={13} strokeWidth={2.1} />
              <span>本表已查过这些表，点一下直接复用（只查一次库）：</span>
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
          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', fontWeight: 550 }}>
            查{dbLabel}方式
          </span>
          <Segmented
            size="small"
            value={lkpVisualOrSql}
            onChange={(v) => setLkpVisualOrSql(v as 'VISUAL' | 'SQL')}
            options={[
              { label: '表单选表', value: 'VISUAL' },
              { label: '手写 SQL', value: 'SQL' },
            ]}
          />
        </div>

        {lkpVisualOrSql === 'VISUAL' ? (
          <>
            <Row gutter={12}>
              <Col span={13}>
                <div className="ssp-field-label">1. 查{dbLabel}哪张表 *</div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder={`搜索${dbLabel}表名或注释`}
                  value={lkpTable || undefined}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  labelRender={tableLabelRender}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                  options={tableDualOptions}
                  onChange={(v) => {
                    const nextTbl = v || '';
                    setLkpTable(nextTbl);
                    setLkpReturnCol('');
                    setLkpOrderByCol('');
                    if (nextTbl) {
                      setLkpConditions((prev) =>
                        prev.map((c, idx) => (idx === 0 ? { ...c, col: '' } : c))
                      );
                    }
                  }}
                />
              </Col>
              <Col span={11}>
                <div className="ssp-field-label">
                  2. 取哪一列的值 * {lkpColsLoading && <Spin size="small" style={{ marginLeft: 4 }} />}
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder={lkpTable ? '按列名/注释/类型搜索' : '请先选表'}
                  value={lkpReturnCol || undefined}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  labelRender={lkpColLabelRender}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                  options={lkpColDualOptions}
                  onChange={(v) => setLkpReturnCol(v || '')}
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
                  3. 匹配条件 *
                </span>
                <Button
                  type="link"
                  size="small"
                  style={{ padding: 0, height: 'auto' }}
                  icon={<Plus size={12} />}
                  onClick={() =>
                    setLkpConditions((prev) => [...prev, { col: '', valType: 'CONST', val: '' }])
                  }
                >
                  添加条件
                </Button>
              </div>
              <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                {lkpConditions.map((cond, idx) => (
                  <div key={idx} className="ssp-cond-row">
                    <Select
                      size="small"
                      showSearch
                      style={{ flex: 1, minWidth: 130 }}
                      placeholder="被查表的列（列名/注释/类型）"
                      value={cond.col || undefined}
                      filterOption={filterDualOption}
                      optionRender={renderDualOption}
                      labelRender={lkpColLabelRender}
                      popupMatchSelectWidth={false}
                      styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                      options={lkpColDualOptions}
                      onChange={(v) =>
                        setLkpConditions((prev) =>
                          prev.map((item, i) => (i === idx ? { ...item, col: v || '' } : item))
                        )
                      }
                    />
                    <span className="mono" style={{ fontWeight: 700, color: 'var(--text-muted)' }}>
                      =
                    </span>
                    <Select
                      size="small"
                      style={{ width: 96 }}
                      value={cond.valType}
                      options={[
                        { value: 'SOURCE_COL', label: '老表字段' },
                        { value: 'CONST', label: '固定值' },
                      ]}
                      onChange={(v) =>
                        setLkpConditions((prev) =>
                          prev.map((item, i) =>
                            i === idx
                              ? {
                                  ...item,
                                  valType: v as 'SOURCE_COL' | 'CONST',
                                  val: v === 'SOURCE_COL' ? srcColumns[0]?.name || '' : '',
                                }
                              : item
                          )
                        )
                      }
                    />
                    {cond.valType === 'SOURCE_COL' ? (
                      <Select
                        size="small"
                        showSearch
                        style={{ flex: 1, minWidth: 130 }}
                        placeholder="选老表字段（列名/注释/类型）"
                        value={cond.val || undefined}
                        filterOption={filterDualOption}
                        optionRender={renderDualOption}
                        labelRender={srcColLabelRender}
                        popupMatchSelectWidth={false}
                        styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                        options={srcColDualOptions}
                        onChange={(v) =>
                          setLkpConditions((prev) =>
                            prev.map((item, i) => (i === idx ? { ...item, val: v || '' } : item))
                          )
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
                          setLkpConditions((prev) =>
                            prev.map((item, i) => (i === idx ? { ...item, val: e.target.value } : item))
                          )
                        }
                      />
                    )}
                    {lkpConditions.length > 1 && (
                      <Button
                        size="small"
                        type="text"
                        danger
                        icon={<Trash2 size={13} />}
                        onClick={() =>
                          setLkpConditions((prev) => prev.filter((_, i) => i !== idx))
                        }
                      />
                    )}
                  </div>
                ))}
              </div>
            </div>

            <Row gutter={12}>
              <Col span={9}>
                <div className="ssp-field-label">4. 多条时按哪列排（选填）</div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder="默认取第 1 条"
                  value={lkpOrderByCol || undefined}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  labelRender={lkpColLabelRender}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                  options={lkpColDualOptions}
                  onChange={(v) => setLkpOrderByCol(v || '')}
                />
              </Col>
              <Col span={7}>
                <div className="ssp-field-label">排序方式</div>
                <Select
                  style={{ width: '100%' }}
                  disabled={!lkpOrderByCol}
                  value={lkpOrderDir}
                  options={[
                    { value: 'DESC', label: '倒序（取最新/最大）' },
                    { value: 'ASC', label: '升序（取最早/最小）' },
                  ]}
                  onChange={(v) => setLkpOrderDir(v)}
                />
              </Col>
              <Col span={8}>
                <div className="ssp-field-label">5. 查不到默认值（选填）</div>
                <Input
                  className="mono"
                  placeholder="留空为 NULL"
                  value={lkpDefaultVal}
                  onChange={(e) => setLkpDefaultVal(e.target.value)}
                />
              </Col>
            </Row>

            {isTgt && detectedUpstreamTargetJob && (
              <Alert
                type="info"
                showIcon
                message={
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      表 <span className="mono">{lkpTable}</span> 由「{detectedUpstreamTargetJob.jobName}」迁入
                    </span>
                    <Checkbox checked={lkpAutoDep} onChange={(e) => setLkpAutoDep(e.target.checked)}>
                      <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 550 }}>自动先跑它再跑本表</span>
                    </Checkbox>
                  </div>
                }
              />
            )}
          </>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              复杂查询（如多表 JOIN、LIKE）可直接写 SELECT，支持表名/字段自动补全，用 ? 表示参数。
            </div>
            <div>
              <div className="ssp-field-label">查询 SQL *</div>
              <Suspense fallback={<Input.TextArea rows={4} disabled placeholder="加载 SQL 编辑器..." />}>
                <SqlCodeEditor
                  mode="query"
                  value={lkpSqlText}
                  onChange={setLkpSqlText}
                  tables={isTgt ? targetTables : sourceTables}
                  defaultSchema={isTgt ? targetSchema : sourceSchema}
                  loadTableColumns={isTgt ? loadTargetTableColumns : loadSourceTableColumns}
                  minHeight={132}
                  maxHeight={200}
                  placeholder={`SELECT COL_A, COL_B FROM ${isTgt ? targetSchema || 'SCHEMA' : sourceSchema || 'SCHEMA'}.表名 WHERE KEY_COL = ?`}
                />
              </Suspense>
            </div>
            <Row gutter={12}>
              <Col span={12}>
                <div className="ssp-field-label">? 对应的参数（可搜老表字段或直接输入常量）</div>
                <Select
                  mode="tags"
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder="搜老表列，或输 '常量' 后回车"
                  value={lkpSqlArgs}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 460 } } }}
                  options={srcColDualOptions}
                  onChange={(vals) => setLkpSqlArgs(vals.map((v) => v.trim()).filter(Boolean))}
                />
              </Col>
              <Col span={6}>
                <div className="ssp-field-label">查回方式</div>
                <Select
                  style={{ width: '100%' }}
                  value={lkpSqlIsRow ? 'ROW' : 'SCALAR'}
                  options={[
                    { value: 'ROW', label: '查整行多列' },
                    { value: 'SCALAR', label: '只查单个值' },
                  ]}
                  onChange={(v) => setLkpSqlIsRow(v === 'ROW')}
                />
              </Col>
              <Col span={6}>
                <div className="ssp-field-label">查不到默认值</div>
                <Input
                  className="mono"
                  placeholder="留空为 NULL"
                  value={lkpDefaultVal}
                  onChange={(e) => setLkpDefaultVal(e.target.value)}
                />
              </Col>
            </Row>
            {lkpSqlIsRow && (
              <div>
                <div className="ssp-field-label">取结果中的哪一列 *</div>
                <AutoComplete
                  style={{ width: '100%' }}
                  className="mono"
                  value={lkpReturnCol}
                  options={sqlReturnColOptions}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 320, maxWidth: 460 } } }}
                  filterOption={(input, opt) =>
                    matchesFuzzyFields([String(opt?.value || ''), (opt as { searchText?: string })?.searchText], input)
                  }
                  placeholder="搜索 SELECT 里的列名/注释，或直接输入别名"
                  onChange={(v) => setLkpReturnCol(v)}
                />
              </div>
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
      }
      footer={
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
          <Button
            type="link"
            size="small"
            style={{ padding: 0, color: 'var(--text-muted)' }}
            icon={<Code2 size={13} strokeWidth={1.9} />}
            onClick={handleSwitchToFormulaEscape}
          >
            切换为手写公式
          </Button>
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
            return (
              <button
                key={item.id}
                type="button"
                className={`ssp-nav-item${active ? ' is-active' : ''}`}
                onClick={() => setTab(item.id)}
              >
                <span className="ssp-nav-icon">{item.icon}</span>
                <span className="ssp-nav-text">
                  <span className="ssp-nav-label">{item.label}</span>
                  <span className="ssp-nav-desc">{item.desc}</span>
                </span>
              </button>
            );
          })}
        </div>

        {/* Right Form Panel */}
        <div className="ssp-body">
          {tab === 'DIRECT' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {currentDirectSrcCol && (
                <div className="ssp-upgrade-bar">
                  <div className="ssp-upgrade-title">
                    <Zap size={13} strokeWidth={2.1} />
                    <span>
                      用 <span className="mono">{currentDirectSrcCol}</span> 做进一步转换：
                    </span>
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
                        setLkpVisualOrSql('VISUAL');
                        setLkpConditions([{ col: '', valType: 'SOURCE_COL', val: currentDirectSrcCol }]);
                        setTab('TARGET_LOOKUP');
                      }}
                    >
                      去新库查值
                    </Button>
                    <Button
                      size="small"
                      icon={<Database size={12} />}
                      onClick={() => {
                        setLkpVisualOrSql('VISUAL');
                        setLkpConditions([{ col: '', valType: 'SOURCE_COL', val: currentDirectSrcCol }]);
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
                placeholder="搜索老表列名或注释，点击即选中..."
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
              {primarySplitPkInfo && (
                <div className="ssp-split-pk-card">
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <div style={{ fontWeight: 600, display: 'flex', alignItems: 'center', gap: 6 }}>
                      <Link2 size={14} strokeWidth={2.1} />
                      <span>同一张老表拆出的子表，可直接共用主表新主键</span>
                    </div>
                    <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', marginTop: 3 }}>
                      与主表 <span className="mono">{primarySplitPkInfo.primaryTable}.{primarySplitPkInfo.primaryTargetCol}</span> 使用同一个新ID，不会错位
                    </div>
                  </div>
                  <Button
                    type="primary"
                    size="small"
                    onClick={() => {
                      onApply(
                        {
                          kind: 'SHARED_SPLIT_PK',
                          ctxVarName: primarySplitPkInfo.ctxVarName,
                          primaryTable: primarySplitPkInfo.primaryTable,
                          primaryTargetCol: primarySplitPkInfo.primaryTargetCol,
                        },
                        { currentJobCode, isTargetPkCol: Boolean(targetColMeta?.primaryKey) }
                      );
                      onClose();
                    }}
                  >
                    直接共用主表主键
                  </Button>
                </div>
              )}

              <div className="form-section-title" style={{ marginBottom: 0 }}>
                按老外键找到主表的新主键
              </div>

              <div>
                <div className="ssp-field-label">1. 关联哪张主表 *</div>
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
                    setParentJobId(v || '');
                    const hit = otherProviders.find((x) => x.provider.jobId === v)?.provider;
                    if (hit?.idMappingEnabled && hit.domain) {
                      setParentDomainManual(hit.domain);
                    }
                    setEnableOldKeyOverride(hit?.sourcePkCols?.[0] || '');
                  }}
                />
              </div>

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
                  <div className="ssp-field-label">2. 本表对应的老外键列 *</div>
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
                  <div className="ssp-field-label">3. 找不到时的默认值（选填）</div>
                  <Input
                    className="mono"
                    placeholder="留空为 NULL"
                    value={parentDefaultVal}
                    onChange={(e) => setParentDefaultVal(e.target.value)}
                  />
                </Col>
              </Row>

              <Space size={16} wrap>
                <Checkbox checked={parentTrimKey} onChange={(e) => setParentTrimKey(e.target.checked)}>
                  <span style={{ fontSize: 'var(--fs-xs)' }}>匹配前去首尾空格</span>
                </Checkbox>
                {selectedParentProvider && (
                  <Checkbox checked={parentAutoDep} onChange={(e) => setParentAutoDep(e.target.checked)}>
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      自动先跑主表「{selectedParentProvider.jobName}」，再跑本表
                    </span>
                  </Checkbox>
                )}
              </Space>
            </div>
          )}

          {tab === 'TARGET_LOOKUP' && renderLookupForm(true)}
          {tab === 'SOURCE_LOOKUP' && renderLookupForm(false)}

          {tab === 'ID_GEN' && (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
              <div className="ssp-gen-grid">
                {GEN_MODE_CARDS.map((card) => (
                  <button
                    key={card.id}
                    type="button"
                    className={`ssp-gen-card${genType === card.id ? ' is-selected' : ''}`}
                    onClick={() => setGenType(card.id)}
                  >
                    <div className="ssp-gen-card-title">{card.title}</div>
                    <div className="ssp-gen-card-desc">{card.desc}</div>
                  </button>
                ))}
              </div>

              {genType === 'TABLE_SEQ' ? (
                tableSeqEnabled ? (
                  <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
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
                    {(() => {
                      const entry = sortedSeqEntries.find((e) => e.code === genSeqCode);
                      if (!entry) return null;
                      return (
                        <div style={{ marginTop: 8, display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap', fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                          <span>下一个号：</span>
                          <StatusPill tone="violet" mono>
                            {entry.formattedNextPreview || String(entry.nextPreview)}
                          </StatusPill>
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
              ) : (
                <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0, fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                  {genType === 'SNOWFLAKE'
                    ? '每行自动生成唯一的 64 位长数字 ID。'
                    : '每行自动生成 32 位随机字符 ID。'}
                </div>
              )}

              <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                <Checkbox checked={genExpose} onChange={(e) => setGenExpose(e.target.checked)}>
                  <span style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
                    让其他子表能关联这个新主键
                  </span>
                </Checkbox>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', paddingLeft: 24, marginTop: 3 }}>
                  勾选后，子表可以直接按老主键找到这里生成的新主键。
                </div>
                {genExpose && (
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
                        关联标识（留空自动生成）
                        <Tooltip title="已配置过的标识会自动保留，不影响现有子表">
                          <span style={{ marginLeft: 4, color: 'var(--text-subtle)' }}>ⓘ</span>
                        </Tooltip>
                      </div>
                      <Input
                        className="mono"
                        placeholder={`MAP_${targetTableName.toUpperCase()}`}
                        value={genDomain}
                        onChange={(e) => setGenDomain(e.target.value)}
                      />
                    </Col>
                    <Col span={24} style={{ marginTop: 8 }}>
                      <Checkbox checked={genTrimOldKey} onChange={(e) => setGenTrimOldKey(e.target.checked)}>
                        <span style={{ fontSize: 'var(--fs-xs)' }}>老主键去首尾空格</span>
                      </Checkbox>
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
                  <div className="ssp-field-label">固定值（每行写入相同内容）</div>
                  <Input
                    className="mono"
                    placeholder="如 0、MIGRATION、CNY"
                    value={constVal}
                    onChange={(e) => setConstVal(e.target.value)}
                  />
                </div>
              ) : (
                <div>
                  <div className="ssp-field-label">自定义公式（支持自动补全与沙盒试算）</div>
                  <Suspense fallback={<Input.TextArea rows={3} disabled placeholder="加载公式编辑器..." />}>
                    <ExpressionEditor
                      value={rawExpr}
                      contextData={exprContextData}
                      sampleRows={exprSampleRows}
                      projectId={projectId}
                      allowClear
                      showInlineMessage
                      placeholder="输入函数或字段，如 concat(A, '-', B)、now()"
                      onChange={setRawExpr}
                    />
                  </Suspense>
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </Modal>
  );
}
