import React, { Suspense, lazy, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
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
  { id: 'DIRECT', label: '老表字段', desc: '直接取老列', icon: <Columns3 size={14} strokeWidth={1.9} /> },
  { id: 'PARENT_PK', label: '主表新ID', desc: '主外键关联', icon: <KeyRound size={14} strokeWidth={1.9} /> },
  { id: 'TARGET_LOOKUP', label: '查新库表', desc: '跨库查目标表', icon: <Search size={14} strokeWidth={1.9} /> },
  { id: 'SOURCE_LOOKUP', label: '查老库表', desc: '老库独立表', icon: <Database size={14} strokeWidth={1.9} /> },
  { id: 'ID_GEN', label: '自动发号', desc: '业务序号 / ID', icon: <Hash size={14} strokeWidth={1.9} /> },
  { id: 'CONST_EXPR', label: '常量 / 公式', desc: '固定值与源码', icon: <Code2 size={14} strokeWidth={1.9} /> },
];

const GEN_MODE_CARDS: Array<{ id: IdGenType; title: string; desc: string }> = [
  { id: 'TABLE_SEQ', title: '业务序列表', desc: '前缀 + 补零 + 自动回写' },
  { id: 'SEQ_NEXT', title: '目标表自增', desc: '纯数字高速递增' },
  { id: 'SNOWFLAKE', title: '雪花 ID', desc: '64位全局唯一' },
  { id: 'UUID32', title: 'UUID (32位)', desc: '无横杠随机串' },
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
  const [lkpSqlArgsText, setLkpSqlArgsText] = useState('');
  const [lkpSqlIsRow, setLkpSqlIsRow] = useState(true);
  const [lkpCols, setLkpCols] = useState<ExprSourceColumn[]>([]);
  const [lkpColsLoading, setLkpColsLoading] = useState(false);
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
      setLkpSqlArgsText('');
      setLkpSqlIsRow(true);
    } else if (it.kind === 'TARGET_LOOKUP_SQL' || it.kind === 'SOURCE_LOOKUP_SQL') {
      setLkpVisualOrSql('SQL');
      setLkpTable(it.tableHint || '');
      setLkpSchema('');
      setLkpSqlText(it.sql || '');
      setLkpSqlArgsText((it.args || []).join(', '));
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
      setLkpSqlArgsText('');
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
    const q = colSearch.trim().toLowerCase();
    if (!q) return srcColumns;
    return srcColumns.filter(
      (c) =>
        c.name.toLowerCase().includes(q) ||
        (c.comment || '').toLowerCase().includes(q) ||
        (c.nativeType || c.canonicalType || '').toLowerCase().includes(q)
    );
  }, [srcColumns, colSearch]);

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
    message.success(`已复用 ${item.table} 的查询条件，请选择本列要取回的字段后点击应用`);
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
        message.success(`已自动为主表「${updated.jobName}」开启 ID 对照（分组 ${updated.domain}）`);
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
        message.warning('请先为主表开启 ID 对照（点上方「一键为主表开启 ID 对照」），或选择已开对照的主表');
        return;
      }
      if (!parentLocalCol.trim()) {
        message.warning('请选择本表用于关联主表的老表列');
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
          message.warning('单行查库模式请指定要取回的列名');
          return;
        }
        const args = lkpSqlArgsText
          .split(',')
          .map((s) => s.trim())
          .filter(Boolean);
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
        message.warning(`请选择要查询的${isTgt ? '新库' : '老库'}表`);
        return;
      }
      const validConds = lkpConditions.filter((c) => c.col.trim() && c.val.trim());
      if (validConds.length === 0) {
        message.warning('请至少填写 1 条完整的匹配条件');
        return;
      }
      if (!lkpReturnCol.trim()) {
        message.warning('请选择要取回的目标列名');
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
          message.warning('请先点击上方按钮关联新库业务序列表');
          return;
        }
        if (!genSeqCode.trim()) {
          message.warning('请选择一个业务序列编码');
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
    const tables = isTgt ? targetTables : sourceTables;
    const reusables = isTgt ? reusableTargetLookups : reusableSourceLookups;
    const dbLabel = isTgt ? '新库（目标库）' : '老库（源库）';

    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
        {sharedPeerCount > 0 && (
          <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
            <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)', marginBottom: 6 }}>
              当前查询正与本任务其他 {sharedPeerCount} 个字段共享（合并为 1 次查库）
            </div>
            <Radio.Group
              value={sharedEditScope}
              onChange={(e) => setSharedEditScope(e.target.value)}
            >
              <Space direction="vertical" size={4}>
                <Radio value="SELF_ONLY">
                  <span style={{ fontSize: 'var(--fs-xs)' }}>
                    <strong>仅修改当前列</strong>（若改动条件/排序将自动拆出独立查询，不影响其他列）
                  </span>
                </Radio>
                <Radio value="ALL_SHARED">
                  <span style={{ fontSize: 'var(--fs-xs)' }}>
                    <strong>同步更新全部共享此查询的 {sharedPeerCount + 1} 列</strong>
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
              <span>复用本任务已建查询（自动合并为 1 次查库，共享 5 万条缓存）：</span>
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
                    (已在 {item.sampleFieldLabel} 使用)
                  </span>
                </Button>
              ))}
            </div>
          </div>
        )}

        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', fontWeight: 550 }}>
            {dbLabel}查询方式
          </span>
          <Segmented
            size="small"
            value={lkpVisualOrSql}
            onChange={(v) => setLkpVisualOrSql(v as 'VISUAL' | 'SQL')}
            options={[
              { label: '可视化选表（推荐）', value: 'VISUAL' },
              { label: 'SQL 专家视图', value: 'SQL' },
            ]}
          />
        </div>

        {lkpVisualOrSql === 'VISUAL' ? (
          <>
            <Row gutter={12}>
              <Col span={13}>
                <div className="ssp-field-label">1. 查询哪张{dbLabel}表 *</div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder={`搜索${dbLabel}表名或中文注释`}
                  value={lkpTable || undefined}
                  optionFilterProp="label"
                  options={tables.map((t) => ({
                    value: t.tableName,
                    label: t.comment ? `${t.tableName} (${t.comment})` : t.tableName,
                  }))}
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
                  4. 返回哪一列 * {lkpColsLoading && <Spin size="small" style={{ marginLeft: 4 }} />}
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder={lkpTable ? '选择要取回的列' : '请先选表'}
                  value={lkpReturnCol || undefined}
                  optionFilterProp="label"
                  options={lkpCols.map((c) => ({
                    value: c.name,
                    label: c.comment ? `${c.name} (${c.comment})` : c.name,
                  }))}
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
                  2. 匹配条件（自动参数化防注入 + 5 万条 LRU 缓存） *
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
                      placeholder="该表匹配列"
                      value={cond.col || undefined}
                      optionFilterProp="label"
                      options={lkpCols.map((c) => ({
                        value: c.name,
                        label: c.comment ? `${c.name} (${c.comment})` : c.name,
                      }))}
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
                      style={{ width: 112 }}
                      value={cond.valType}
                      options={[
                        { value: 'SOURCE_COL', label: '当前行老列' },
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
                        placeholder="选择当前行老表列"
                        value={cond.val || undefined}
                        optionFilterProp="label"
                        options={srcColumns.map((c) => ({
                          value: c.name,
                          label: c.comment ? `${c.name} (${c.comment})` : c.name,
                        }))}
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
                        placeholder="输入固定值，如 1 或 DEFAULT_CODE"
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
                <div className="ssp-field-label">3. 多条时按哪列排序（选填）</div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder="不排序（默认第1条）"
                  value={lkpOrderByCol || undefined}
                  optionFilterProp="label"
                  options={lkpCols.map((c) => ({
                    value: c.name,
                    label: c.comment ? `${c.name} (${c.comment})` : c.name,
                  }))}
                  onChange={(v) => setLkpOrderByCol(v || '')}
                />
              </Col>
              <Col span={7}>
                <div className="ssp-field-label">排序方向</div>
                <Select
                  style={{ width: '100%' }}
                  disabled={!lkpOrderByCol}
                  value={lkpOrderDir}
                  options={[
                    { value: 'DESC', label: '倒序（最新/最大）' },
                    { value: 'ASC', label: '升序（最早/最小）' },
                  ]}
                  onChange={(v) => setLkpOrderDir(v)}
                />
              </Col>
              <Col span={8}>
                <div className="ssp-field-label">5. 查不到兜底（选填）</div>
                <Input
                  className="mono"
                  placeholder="留空返回 NULL"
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
                      检测到新库表 <span className="mono">{lkpTable}</span> 由任务「{detectedUpstreamTargetJob.jobName}」迁入
                    </span>
                    <Checkbox checked={lkpAutoDep} onChange={(e) => setLkpAutoDep(e.target.checked)}>
                      <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 550 }}>自动设为前置依赖</span>
                    </Checkbox>
                  </div>
                }
              />
            )}
          </>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              适用于含 JOIN / LIKE / 子查询的复杂只读 SELECT 语句（历史复杂查库配置自动以此视图无损回显）。
            </div>
            <div>
              <div className="ssp-field-label">只读查询 SQL（支持 ? 参数占位符） *</div>
              <Input.TextArea
                rows={3}
                className="mono"
                placeholder={`SELECT COL_A, COL_B FROM ${isTgt ? targetSchema || 'SCHEMA' : sourceSchema || 'SCHEMA'}.表名 WHERE KEY_COL = ?`}
                value={lkpSqlText}
                onChange={(e) => setLkpSqlText(e.target.value)}
              />
            </div>
            <Row gutter={12}>
              <Col span={12}>
                <div className="ssp-field-label">绑定参数（多个用逗号分隔，对应 ?）</div>
                <Input
                  className="mono"
                  placeholder="如 CLTNO, '1'"
                  value={lkpSqlArgsText}
                  onChange={(e) => setLkpSqlArgsText(e.target.value)}
                />
              </Col>
              <Col span={6}>
                <div className="ssp-field-label">返回模式</div>
                <Select
                  style={{ width: '100%' }}
                  value={lkpSqlIsRow ? 'ROW' : 'SCALAR'}
                  options={[
                    { value: 'ROW', label: '多列行 (Row)' },
                    { value: 'SCALAR', label: '单列值 (Sql)' },
                  ]}
                  onChange={(v) => setLkpSqlIsRow(v === 'ROW')}
                />
              </Col>
              <Col span={6}>
                <div className="ssp-field-label">兜底值（选填）</div>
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
                <div className="ssp-field-label">本字段取返回行的哪一列 *</div>
                <Input
                  className="mono"
                  placeholder="输入 SELECT 中的列名，如 RATING_NBR"
                  value={lkpReturnCol}
                  onChange={(e) => setLkpReturnCol(e.target.value)}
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
          <span>配置字段数据来源</span>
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
            查看 / 转为自定义公式源码
          </Button>
          <Space size={8}>
            <Button onClick={onClose}>取消</Button>
            {tab !== 'DIRECT' && (
              <Button type="primary" onClick={handleSubmit}>
                应用到该字段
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
                      拿当前已选列 <span className="mono">{currentDirectSrcCol}</span> 快速加工（自动预填为关联键）：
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
                      换算为主表新ID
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
                      去新库查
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
                      去老库查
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
                placeholder="搜索老表字段（按列名、中文注释或数据类型，点选即生效）..."
                value={colSearch}
                onChange={(e) => setColSearch(e.target.value)}
              />

              <div className="ssp-col-list">
                {filteredSrcCols.length === 0 ? (
                  <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="无匹配的老表字段" style={{ margin: '24px 0' }} />
                ) : (
                  filteredSrcCols.map((col) => {
                    const isSelected = currentDirectSrcCol.toLowerCase() === col.name.toLowerCase();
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
                        <div style={{ minWidth: 0, flex: 1 }}>
                          <span className="mono" style={{ fontWeight: 600 }}>
                            {col.name}
                          </span>
                          {col.comment && (
                            <span style={{ color: 'var(--text-muted)', marginLeft: 8 }}>{col.comment}</span>
                          )}
                        </div>
                        <Space size={6} style={{ flexShrink: 0 }}>
                          {col.primaryKey && <StatusPill tone="amber" mono>PK</StatusPill>}
                          <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                            {col.nativeType || col.canonicalType || ''}
                          </span>
                        </Space>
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
                      <span>检测到 1:N 拆表子表，推荐直接复用主表新主键</span>
                    </div>
                    <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', marginTop: 3 }}>
                      与主表 <span className="mono">{primarySplitPkInfo.primaryTable}.{primarySplitPkInfo.primaryTargetCol}</span> 共享同一个新发号（系统自动托管变量，绝不错位）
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
                    一键复用主表新主键
                  </Button>
                </div>
              )}

              <div className="form-section-title" style={{ marginBottom: 0 }}>
                跨任务主外键换算（老外键 → 主表新主键）
              </div>

              <div>
                <div className="ssp-field-label">1. 选择关联的父表（主表任务） *</div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  placeholder="搜索主表任务名、源表或目标表"
                  value={parentJobId || undefined}
                  optionFilterProp="label"
                  options={otherProviders.map(({ provider, score }) => {
                    const badge = provider.idMappingEnabled ? '已开ID对照' : '未开对照(可一键补开)';
                    const rec = score >= 50 ? '【推荐】' : '';
                    return {
                      value: provider.jobId,
                      label: `${rec}${provider.jobName} (${provider.sourceTable || '-'} → ${provider.primaryTargetTable || '-'}) · ${badge}`,
                    };
                  })}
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
                  message={`主表「${selectedParentProvider.jobName}」尚未开启跨任务 ID 对照`}
                  description={
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 8, marginTop: 4 }}>
                      <div style={{ fontSize: 'var(--fs-xs)' }}>
                        不用退出当前页面切回主表：点下方按钮将自动托管主表发号变量、开启新旧主键对照并保存一条可回滚的版本快照。
                      </div>
                      <Space size={8} wrap>
                        <Input
                          size="small"
                          className="mono"
                          style={{ width: 210 }}
                          addonBefore="主表老键"
                          placeholder={selectedParentProvider.sourcePkCols?.[0] || '自动探测老主键'}
                          value={enableOldKeyOverride}
                          onChange={(e) => setEnableOldKeyOverride(e.target.value)}
                        />
                        <Button
                          type="primary"
                          size="small"
                          loading={enablingParent}
                          icon={<Zap size={12} />}
                          onClick={handleOneClickEnableParent}
                        >
                          一键为主表开启 ID 对照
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
                      主表对照已就绪：按老键 <span className="mono">{selectedParentProvider.oldKeyExpr}</span> → 新主键（分组 <span className="mono">{selectedParentProvider.domain}</span>）
                    </span>
                  }
                />
              )}

              <Row gutter={12}>
                <Col span={14}>
                  <div className="ssp-field-label">2. 本表用哪一列去匹配老主表？ *</div>
                  <Select
                    showSearch
                    style={{ width: '100%' }}
                    placeholder="选择本表外键列"
                    value={parentLocalCol || undefined}
                    optionFilterProp="label"
                    options={srcColumns.map((c) => ({
                      value: c.name,
                      label: c.comment ? `${c.name} (${c.comment})` : c.name,
                    }))}
                    onChange={(v) => setParentLocalCol(v || '')}
                  />
                </Col>
                <Col span={10}>
                  <div className="ssp-field-label">3. 查不到兜底值（选填）</div>
                  <Input
                    className="mono"
                    placeholder="留空返回 NULL"
                    value={parentDefaultVal}
                    onChange={(e) => setParentDefaultVal(e.target.value)}
                  />
                </Col>
              </Row>

              <Space size={16} wrap>
                <Checkbox checked={parentTrimKey} onChange={(e) => setParentTrimKey(e.target.checked)}>
                  <span style={{ fontSize: 'var(--fs-xs)' }}>
                    匹配前自动去首尾空格（<span className="mono">trim</span>）
                  </span>
                </Checkbox>
                {selectedParentProvider && (
                  <Checkbox checked={parentAutoDep} onChange={(e) => setParentAutoDep(e.target.checked)}>
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      自动将主表「{selectedParentProvider.jobName}」设为前置依赖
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
                        选择业务序列编码（自动按表名置顶推荐） *
                      </span>
                      <Button type="link" size="small" style={{ padding: 0, height: 'auto' }} onClick={onOpenTableSeqModal}>
                        管理序列表
                      </Button>
                    </div>
                    <Select
                      showSearch
                      style={{ width: '100%' }}
                      placeholder="搜索或选择序列表编码"
                      value={genSeqCode || undefined}
                      optionFilterProp="label"
                      options={sortedSeqEntries.map((e, idx) => {
                        const isRec = idx === 0 && scoreNameSimilarity(targetTableName, e.code) >= 30;
                        return {
                          value: e.code,
                          label: `${isRec ? '【推荐】' : ''}${e.code} · 当前 ${e.currentValue} → 下一号预览：${e.formattedNextPreview || e.nextPreview}`,
                        };
                      })}
                      onChange={(v) => setGenSeqCode(v || '')}
                    />
                    {(() => {
                      const entry = sortedSeqEntries.find((e) => e.code === genSeqCode);
                      if (!entry) return null;
                      return (
                        <div style={{ marginTop: 8, display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap', fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                          <span>下一号预览：</span>
                          <StatusPill tone="violet" mono>
                            {entry.formattedNextPreview || String(entry.nextPreview)}
                          </StatusPill>
                          <span>（迁完自动回写最新数字序号，Dry-Run 试跑绝不回写）</span>
                        </div>
                      );
                    })()}
                  </div>
                ) : (
                  <Alert
                    type="warning"
                    showIcon
                    message="当前项目尚未关联新库业务序列表"
                    description={
                      <div style={{ display: 'flex', flexDirection: 'column', gap: 8, marginTop: 4 }}>
                        <span style={{ fontSize: 'var(--fs-xs)' }}>
                          无需退出当前映射编辑器，点击下方按钮原地配置新库公共序列表，保存后立即可选编码：
                        </span>
                        <div>
                          <Button type="primary" size="small" icon={<Hash size={12} />} onClick={onOpenTableSeqModal}>
                            30 秒关联新库业务序列表
                          </Button>
                        </div>
                      </div>
                    }
                  />
                )
              ) : genType === 'SEQ_NEXT' ? (
                <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                  <div className="ssp-field-label">自增归属目标表名</div>
                  <Input
                    className="mono"
                    value={genSeqTargetTable}
                    placeholder={targetTableName}
                    onChange={(e) => setGenSeqTargetTable(e.target.value)}
                  />
                </div>
              ) : (
                <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0, fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                  {genType === 'SNOWFLAKE'
                    ? '每行自动生成 1 个全局唯一的 64 位长整型雪花分布式主键，不依赖数据库序列。'
                    : '每行自动生成 1 个 32 位无连字符 UUID 字符串主键。'}
                </div>
              )}

              <div className="form-section-group" style={{ padding: '10px 12px', marginBottom: 0 }}>
                <Checkbox checked={genExpose} onChange={(e) => setGenExpose(e.target.checked)}>
                  <span style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
                    允许其他子表通过老主键关联此新主键（自动托管共享变量 + 跨任务对照）
                  </span>
                </Checkbox>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', paddingLeft: 24, marginTop: 3 }}>
                  勾选后，下游子表在「主表新ID」下拉里可直接选到本表，且保证落库新主键与对照表 100% 一致。
                </div>
                {genExpose && (
                  <Row gutter={12} style={{ marginTop: 10, paddingLeft: 24 }}>
                    <Col span={13}>
                      <div className="ssp-field-label">老表唯一识别列（供子表按此键反查）</div>
                      <Select
                        showSearch
                        style={{ width: '100%' }}
                        value={genOldKeyCol || undefined}
                        optionFilterProp="label"
                        options={srcColumns.map((c) => ({
                          value: c.name,
                          label: c.comment ? `${c.name} (${c.comment})` : c.name,
                        }))}
                        onChange={(v) => setGenOldKeyCol(v || '')}
                      />
                    </Col>
                    <Col span={11}>
                      <div className="ssp-field-label">
                        对照分组名（留空自动生成）
                        <Tooltip title="历史已有分组名会自动保留，以免影响已配置好的下游子表">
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
                        <span style={{ fontSize: 'var(--fs-xs)' }}>
                          老键自动去首尾空格（<span className="mono">trim</span>，适合 CHAR 定长老键）
                        </span>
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
                  { label: '固定常量', value: 'CONST' },
                  { label: '自定义 Aviator 公式（专家模式）', value: 'EXPR' },
                ]}
              />
              {constOrExpr === 'CONST' ? (
                <div>
                  <div className="ssp-field-label">固定常量值（每行写入相同值）</div>
                  <Input
                    className="mono"
                    placeholder="如 0、MIGRATION、CNY"
                    value={constVal}
                    onChange={(e) => setConstVal(e.target.value)}
                  />
                </div>
              ) : (
                <div>
                  <div className="ssp-field-label">Aviator 公式源码（支持函数、源列、$ctx 自动补全与多行沙盒）</div>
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
