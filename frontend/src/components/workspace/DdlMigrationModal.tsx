import React, { useEffect, useMemo, useRef, useState } from 'react';
import '../../styles/workspace-overlays.css';
import {
  Alert,
  Button,
  Checkbox,
  Col,
  Collapse,
  Drawer,
  Dropdown,
  Input,
  InputNumber,
  Modal,
  Pagination,
  Row,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Tooltip,
  message,
} from 'antd';
import {
  AlertTriangle,
  ChevronDown,
  Code2,
  Copy,
  Database,
  Download,
  Layers,
  Play,
  RefreshCw,
  RotateCcw,
  Search,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  DdlExecEntry,
  DdlExecuteResult,
  DdlSequencePreview,
  DdlSequenceSummary,
  DdlTablePreview,
  MigDdlHistory,
  MigProject,
  TableSummary,
} from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import { buildTableSelectOptions, filterDualOption, renderDualOption } from '../ui/MetaSelectOptions';

interface Props {
  open: boolean;
  project: MigProject;
  excludedTables?: string[];
  onClose: () => void;
  onExecuted?: () => void;
  onAfterCreateGenerateMappings?: (createdTables: string[]) => void;
}

interface ExecDetailRow extends DdlExecEntry {
  _rowKey: string;
}

interface PendingDropConfirm {
  title: string;
  alertMessage: string;
  seqTargets: string[];
  tableTargets: string[];
  okText: string;
  onConfirm: () => void;
}

type SqlExportMode = 'full' | 'tables' | 'indexes' | 'sequences';
type DdlExecType = 'ALL' | 'CREATE_TABLE' | 'CREATE_INDEX' | 'CREATE_SEQUENCE' | 'COMMENT' | 'ALTER_TABLE';

function stripLeadingSqlCommentsAndWhitespace(sql: string): string {
  let i = 0;
  const n = sql.length;
  while (i < n) {
    while (i < n && /\s/.test(sql[i])) i += 1;
    if (i + 1 < n && sql[i] === '-' && sql[i + 1] === '-') {
      i += 2;
      while (i < n && sql[i] !== '\n' && sql[i] !== '\r') i += 1;
      continue;
    }
    if (i + 1 < n && sql[i] === '/' && sql[i + 1] === '*') {
      i += 2;
      let depth = 1;
      while (i < n && depth > 0) {
        if (i + 1 < n && sql[i] === '/' && sql[i + 1] === '*') {
          depth += 1;
          i += 2;
        } else if (i + 1 < n && sql[i] === '*' && sql[i + 1] === '/') {
          depth -= 1;
          i += 2;
        } else {
          i += 1;
        }
      }
      continue;
    }
    break;
  }
  return sql.slice(i);
}

function readSqlIdentifier(s: string, start: number): { value: string; nextPos: number } | null {
  let i = start;
  const n = s.length;
  while (i < n && /\s/.test(s[i])) i += 1;
  if (i >= n) return null;
  const ch = s[i];
  if (ch === '"' || ch === '`') {
    let val = '';
    i += 1;
    while (i < n) {
      if (s[i] === ch) {
        if (i + 1 < n && s[i + 1] === ch) {
          val += ch;
          i += 2;
          continue;
        }
        return val.trim() ? { value: val, nextPos: i + 1 } : null;
      }
      val += s[i];
      i += 1;
    }
    return null;
  }
  if (ch === '[') {
    const closeIdx = s.indexOf(']', i + 1);
    if (closeIdx < 0) return null;
    const val = s.slice(i + 1, closeIdx);
    return val.trim() ? { value: val, nextPos: closeIdx + 1 } : null;
  }
  const rest = s.slice(i);
  const m = /^[^\s("`[\].,;]+/.exec(rest);
  if (!m || !m[0]) return null;
  return { value: m[0], nextPos: i + m[0].length };
}

function parseDdlTargetObjectName(sql: string, kind: 'TABLE' | 'SEQUENCE'): string | null {
  const s = stripLeadingSqlCommentsAndWhitespace(sql || '');
  if (!s) return null;
  const prefixRe =
    kind === 'TABLE'
      ? /^CREATE\s+(?:(?:GLOBAL\s+)?TEMPORARY\s+|TEMP\s+|UNLOGGED\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?/i
      : /^CREATE\s+(?:TEMPORARY\s+|TEMP\s+)?SEQUENCE\s+(?:IF\s+NOT\s+EXISTS\s+)?/i;
  const match = prefixRe.exec(s);
  if (!match) return null;
  const first = readSqlIdentifier(s, match[0].length);
  if (!first) return null;
  let p = first.nextPos;
  while (p < s.length && /\s/.test(s[p])) p += 1;
  if (p < s.length && s[p] === '.') {
    const second = readSqlIdentifier(s, p + 1);
    return second ? second.value : null;
  }
  return first.value;
}

function ensureSemicolon(sql: string): string {
  const trimmed = sql.trim();
  if (!trimmed) return '';
  return trimmed.endsWith(';') ? trimmed : `${trimmed};`;
}

function buildTableFullSql(
  p: DdlTablePreview,
  editedDdl: Record<string, string>,
  includeComments: boolean,
  includeIndexes: boolean
): string {
  const parts: string[] = [];
  const createSql = ensureSemicolon(editedDdl[p.sourceTable] ?? p.createTableDdl ?? '');
  if (createSql) {
    parts.push(createSql);
  }
  if (includeComments && p.commentDdls && p.commentDdls.length > 0) {
    p.commentDdls.forEach((s) => {
      const stmt = ensureSemicolon(s);
      if (stmt) parts.push(stmt);
    });
  }
  if (includeIndexes && p.createIndexDdls && p.createIndexDdls.length > 0) {
    p.createIndexDdls.forEach((s) => {
      const stmt = ensureSemicolon(s);
      if (stmt) parts.push(stmt);
    });
  }
  return parts.join('\n');
}

async function copyText(text: string, okMsg: string) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
    } else {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.focus();
      ta.select();
      const ok = document.execCommand('copy');
      document.body.removeChild(ta);
      if (!ok) throw new Error('copy failed');
    }
    message.success(okMsg);
  } catch {
    message.error('复制失败，请检查浏览器剪贴板权限或手动复制');
  }
}

export default function DdlMigrationModal({
  open,
  project,
  excludedTables,
  onClose,
  onExecuted,
  onAfterCreateGenerateMappings,
}: Props) {
  const [activeTab, setActiveTab] = useState<'preview' | 'result' | 'history'>('preview');
  const [srcTables, setSrcTables] = useState<TableSummary[]>([]);
  const [tgtTables, setTgtTables] = useState<TableSummary[]>([]);
  const [srcSequences, setSrcSequences] = useState<DdlSequenceSummary[]>([]);
  const [sequencesLoaded, setSequencesLoaded] = useState(false);
  const [sequencesLoading, setSequencesLoading] = useState(false);
  const [sourceTablesError, setSourceTablesError] = useState<string | null>(null);
  const [targetTablesLoadFailed, setTargetTablesLoadFailed] = useState(false);
  const [targetTablesError, setTargetTablesError] = useState<string | null>(null);
  const [sequencesError, setSequencesError] = useState<string | null>(null);
  const [tablesLoading, setTablesLoading] = useState(false);
  const [checkingMissingSeqs, setCheckingMissingSeqs] = useState(false);
  const [refreshingMeta, setRefreshingMeta] = useState(false);

  const [selectedTables, setSelectedTables] = useState<string[]>([]);
  const [selectedSequences, setSelectedSequences] = useState<string[]>([]);
  const [seqStartOffset, setSeqStartOffset] = useState<number | null>(0);
  const [varcharScale, setVarcharScale] = useState<number | null>(1.5);
  const [targetTablePrefix, setTargetTablePrefix] = useState<string>('');
  const [casePolicy, setCasePolicy] = useState<string | undefined>(undefined);
  const [includeComments, setIncludeComments] = useState<boolean>(true);
  const [includeIndexes, setIncludeIndexes] = useState<boolean>(true);
  const [dropIfExists, setDropIfExists] = useState<boolean>(false);
  const [dropConfirmState, setDropConfirmState] = useState<PendingDropConfirm | null>(null);
  const [dropConfirmInput, setDropConfirmInput] = useState<string>('');

  const [previewing, setPreviewing] = useState(false);
  const [previews, setPreviews] = useState<DdlTablePreview[]>([]);
  const [seqPreviews, setSeqPreviews] = useState<DdlSequencePreview[]>([]);
  const [previewDirty, setPreviewDirty] = useState(false);
  const [previewKeyword, setPreviewKeyword] = useState('');
  const [previewPage, setPreviewPage] = useState(1);
  const [previewPageSize, setPreviewPageSize] = useState(20);
  const [seqPreviewPage, setSeqPreviewPage] = useState(1);
  const [seqPreviewPageSize, setSeqPreviewPageSize] = useState(20);
  const [expandedKeys, setExpandedKeys] = useState<string[]>([]);
  const [seqExpandedKeys, setSeqExpandedKeys] = useState<string[]>([]);
  const [editedTableDdl, setEditedTableDdl] = useState<Record<string, string>>({});
  const [editedSeqDdl, setEditedSeqDdl] = useState<Record<string, string>>({});

  const [executing, setExecuting] = useState(false);
  const [execResult, setExecResult] = useState<DdlExecuteResult | null>(null);
  const [onlyFailed, setOnlyFailed] = useState(false);

  const [history, setHistory] = useState<MigDdlHistory[]>([]);
  const [historyLoading, setHistoryLoading] = useState(false);
  const [historyLoaded, setHistoryLoaded] = useState(false);
  const [historyError, setHistoryError] = useState<string | null>(null);
  const historyLoadedRef = useRef(false);
  const sequencesLoadedRef = useRef(false);
  const metaReqSeqRef = useRef(0);
  const seqReqSeqRef = useRef(0);
  const previewReqSeqRef = useRef(0);
  const historyReqSeqRef = useRef(0);
  const missingSeqReqSeqRef = useRef(0);
  const prevProjectIdRef = useRef<string | null>(null);
  const loadedProjectIdRef = useRef<string | null>(null);

  const srcTableOptions = useMemo(() => buildTableSelectOptions(srcTables), [srcTables]);
  const srcSequenceOptions = useMemo(
    () =>
      srcSequences.map((s) => ({
        value: s.sequenceName,
        label: s.sequenceName,
        meta: s,
      })),
    [srcSequences]
  );

  const loadMetadata = async (forceRefresh = false) => {
    const reqSeq = ++metaReqSeqRef.current;
    setTablesLoading(true);
    try {
      const srcPromise = api
        .listTables(project.sourceDsId, project.sourceSchema, forceRefresh)
        .then((res) => ({ ok: true as const, data: res, error: null as string | null }))
        .catch((e: unknown) => ({
          ok: false as const,
          data: [] as TableSummary[],
          error: e instanceof Error ? e.message : '加载源库表列表失败',
        }));
      const tgtPromise = api
        .listTables(project.targetDsId, project.targetSchema, forceRefresh)
        .then((res) => ({ ok: true as const, data: res, error: null as string | null }))
        .catch((e: unknown) => ({
          ok: false as const,
          data: [] as TableSummary[],
          error: e instanceof Error ? e.message : '加载目标库表清单失败',
        }));

      const [srcRes, tgtRes] = await Promise.all([srcPromise, tgtPromise]);
      if (reqSeq !== metaReqSeqRef.current) return;

      if (srcRes.ok) {
        setSrcTables(srcRes.data);
        setSourceTablesError(null);
      } else {
        setSourceTablesError(srcRes.error || '加载源库表列表失败');
      }

      if (tgtRes.ok) {
        setTgtTables(tgtRes.data);
        setTargetTablesLoadFailed(false);
        setTargetTablesError(null);
      } else {
        setTargetTablesLoadFailed(true);
        setTargetTablesError(tgtRes.error || '加载目标库表清单失败');
      }
    } finally {
      if (reqSeq === metaReqSeqRef.current) {
        setTablesLoading(false);
      }
    }
  };

  const loadSequences = async (forceRefresh = false): Promise<DdlSequenceSummary[] | null> => {
    const reqSeq = ++seqReqSeqRef.current;
    setSequencesLoading(true);
    try {
      const res = await api.listDdlSequences(project.id, forceRefresh);
      if (reqSeq !== seqReqSeqRef.current) return null;
      setSrcSequences(res);
      setSequencesError(null);
      sequencesLoadedRef.current = true;
      setSequencesLoaded(true);
      return res;
    } catch (e: unknown) {
      if (reqSeq !== seqReqSeqRef.current) return null;
      setSequencesError(e instanceof Error ? e.message : '加载源库序列清单失败');
      return null;
    } finally {
      if (reqSeq === seqReqSeqRef.current) {
        setSequencesLoading(false);
      }
    }
  };

  const loadHistory = async () => {
    const reqSeq = ++historyReqSeqRef.current;
    setHistoryLoading(true);
    try {
      const list = await api.listDdlHistory(project.id);
      if (reqSeq !== historyReqSeqRef.current) return;
      setHistory(list);
      setHistoryError(null);
      historyLoadedRef.current = true;
      setHistoryLoaded(true);
    } catch (e: unknown) {
      if (reqSeq !== historyReqSeqRef.current) return;
      setHistoryError(e instanceof Error ? e.message : '加载 DDL 执行历史失败');
    } finally {
      if (reqSeq === historyReqSeqRef.current) {
        setHistoryLoading(false);
      }
    }
  };

  useEffect(() => {
    const projectChanged = prevProjectIdRef.current !== null && prevProjectIdRef.current !== project.id;
    prevProjectIdRef.current = project.id;

    if (projectChanged) {
      metaReqSeqRef.current += 1;
      seqReqSeqRef.current += 1;
      previewReqSeqRef.current += 1;
      historyReqSeqRef.current += 1;
      missingSeqReqSeqRef.current += 1;
      loadedProjectIdRef.current = null;
      historyLoadedRef.current = false;
      sequencesLoadedRef.current = false;

      setActiveTab('preview');
      setSrcTables([]);
      setTgtTables([]);
      setSrcSequences([]);
      setSequencesLoaded(false);
      setSequencesLoading(false);
      setSourceTablesError(null);
      setTargetTablesLoadFailed(false);
      setTargetTablesError(null);
      setSequencesError(null);
      setSelectedTables([]);
      setSelectedSequences([]);
      setSeqStartOffset(0);
      setVarcharScale(1.5);
      setTargetTablePrefix('');
      setCasePolicy(undefined);
      setIncludeComments(true);
      setIncludeIndexes(true);
      setDropIfExists(false);
      setPreviews([]);
      setSeqPreviews([]);
      setPreviewDirty(false);
      setPreviewKeyword('');
      setPreviewPage(1);
      setSeqPreviewPage(1);
      setExpandedKeys([]);
      setSeqExpandedKeys([]);
      setEditedTableDdl({});
      setEditedSeqDdl({});
      setExecResult(null);
      setOnlyFailed(false);
      setHistory([]);
      setHistoryLoaded(false);
      setHistoryError(null);
    }

    if (open) {
      if (loadedProjectIdRef.current !== project.id) {
        loadedProjectIdRef.current = project.id;
        void loadMetadata(false);
      } else if (sourceTablesError || targetTablesLoadFailed) {
        void loadMetadata(false);
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, project.id]);

  // Lazy-load DDL execution history only when the user actually switches to the history tab
  useEffect(() => {
    if (open && activeTab === 'history' && !historyLoadedRef.current) {
      loadHistory();
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, activeTab, project.id]);

  const markDirtyIfPreviewExists = () => {
    if (previews.length > 0 || seqPreviews.length > 0) {
      setPreviewDirty(true);
    }
  };

  const handleSelectMissing = () => {
    if (sourceTablesError) {
      message.warning('源库表清单加载失败，请先点击重试后再操作');
      return;
    }
    if (targetTablesLoadFailed) {
      message.warning('目标库表清单加载失败，无法可靠判断缺失表，请检查目标库连接后点击重试或手动勾选源表');
      return;
    }
    const existingSet = new Set(tgtTables.map((t) => t.tableName.toLowerCase()));
    const excludedSet = new Set((excludedTables || []).map((t) => t.toLowerCase()));
    let skippedExcluded = 0;
    const missing = srcTables
      .filter((s) => {
        if (excludedSet.has(s.tableName.toLowerCase())) {
          skippedExcluded += 1;
          return false;
        }
        return !existingSet.has((targetTablePrefix + s.tableName).toLowerCase());
      })
      .map((s) => s.tableName);
    setSelectedTables(missing);
    markDirtyIfPreviewExists();
    message.info(
      skippedExcluded > 0
        ? `已自动勾选目标库尚不存在的 ${missing.length} 张表（已自动跳过 ${skippedExcluded} 张无需迁移表）`
        : `已自动勾选目标库尚不存在的 ${missing.length} 张表`
    );
  };

  const handleSelectMissingSequences = async () => {
    let availableSeqs = srcSequences;
    if (!sequencesLoadedRef.current || sequencesError) {
      setCheckingMissingSeqs(true);
      const loaded = await loadSequences(false);
      setCheckingMissingSeqs(false);
      if (!loaded) {
        message.warning('序列清单加载失败，无法可靠判断缺失序列，请点击重试后再操作');
        return;
      }
      availableSeqs = loaded;
    }
    if (availableSeqs.length === 0) {
      message.info('当前源库 Schema 暂无可迁移的序列');
      return;
    }
    const trimmedPrefix = targetTablePrefix.trim();
    if (!trimmedPrefix) {
      const missing = availableSeqs.filter((s) => !s.targetExists).map((s) => s.sequenceName);
      setSelectedSequences(missing);
      markDirtyIfPreviewExists();
      message.info(`已自动勾选目标库尚不存在的 ${missing.length} 个序列`);
      return;
    }

    const reqSeq = ++missingSeqReqSeqRef.current;
    setCheckingMissingSeqs(true);
    try {
      let missing: string[] | null = null;
      try {
        const previewList = await api.previewDdlSequences(project.id, {
          sourceSequences: availableSeqs.map((s) => s.sequenceName),
          targetTablePrefix: trimmedPrefix,
          casePolicy,
          startOffset: 0,
          forceRefresh: false,
        });
        if (reqSeq !== missingSeqReqSeqRef.current) return;
        if (Array.isArray(previewList) && previewList.length > 0) {
          missing = previewList.filter((p) => !p.targetExists).map((p) => p.sourceSequence);
        }
      } catch {
        // Fallback to prefix-aware local match against known existing target sequence names
      }
      if (reqSeq !== missingSeqReqSeqRef.current) return;
      if (missing === null) {
        const knownExistingLower = new Set(
          availableSeqs.filter((s) => s.targetExists).map((s) => s.sequenceName.toLowerCase())
        );
        missing = availableSeqs
          .filter((s) => !knownExistingLower.has((trimmedPrefix + s.sequenceName).toLowerCase()))
          .map((s) => s.sequenceName);
      }
      setSelectedSequences(missing);
      markDirtyIfPreviewExists();
      message.info(`已按前缀「${trimmedPrefix}」自动勾选目标库尚不存在的 ${missing.length} 个序列`);
    } finally {
      if (reqSeq === missingSeqReqSeqRef.current) {
        setCheckingMissingSeqs(false);
      }
    }
  };

  const handleSelectAllSequences = async () => {
    let availableSeqs = srcSequences;
    if (!sequencesLoadedRef.current || sequencesError) {
      const loaded = await loadSequences(false);
      if (!loaded) return;
      availableSeqs = loaded;
    }
    setSelectedSequences(availableSeqs.map((s) => s.sequenceName));
    markDirtyIfPreviewExists();
  };

  const handlePreview = async (forceRefresh = false) => {
    if (selectedTables.length === 0 && selectedSequences.length === 0) {
      message.warning('请先选择至少一张源表或一个源序列');
      return;
    }
    const effectiveVarcharScale =
      varcharScale !== null && Number.isFinite(varcharScale) ? Math.min(4, Math.max(1, varcharScale)) : 1.5;
    const effectiveSeqStartOffset =
      seqStartOffset !== null && Number.isFinite(seqStartOffset) && seqStartOffset > 0
        ? Math.floor(seqStartOffset)
        : 0;
    if (varcharScale !== effectiveVarcharScale) {
      setVarcharScale(effectiveVarcharScale);
    }
    if (seqStartOffset !== effectiveSeqStartOffset) {
      setSeqStartOffset(effectiveSeqStartOffset);
    }

    const reqSeq = ++previewReqSeqRef.current;
    setPreviewing(true);
    setExecResult(null);
    setOnlyFailed(false);
    try {
      const tablePromise =
        selectedTables.length > 0
          ? api.previewDdl(project.id, {
              sourceTables: selectedTables,
              varcharScale: effectiveVarcharScale,
              targetTablePrefix,
              casePolicy,
              includeComments,
              forceRefresh,
            })
          : Promise.resolve([] as DdlTablePreview[]);
      const seqPromise =
        selectedSequences.length > 0
          ? api.previewDdlSequences(project.id, {
              sourceSequences: selectedSequences,
              targetTablePrefix,
              casePolicy,
              startOffset: effectiveSeqStartOffset,
              forceRefresh,
            })
          : Promise.resolve([] as DdlSequencePreview[]);

      const [tableList, seqList] = await Promise.all([tablePromise, seqPromise]);
      if (reqSeq !== previewReqSeqRef.current) return;
      setPreviews(tableList);
      setSeqPreviews(seqList);
      setPreviewDirty(false);
      setPreviewKeyword('');
      setPreviewPage(1);
      setSeqPreviewPage(1);
      setExpandedKeys(tableList.slice(0, 2).map((p) => p.sourceTable));
      setSeqExpandedKeys(seqList.slice(0, 3).map((s) => s.sourceSequence));
      const map: Record<string, string> = {};
      tableList.forEach((p) => {
        map[p.sourceTable] = p.createTableDdl;
      });
      setEditedTableDdl(map);
      const seqMap: Record<string, string> = {};
      seqList.forEach((s) => {
        seqMap[s.sourceSequence] = s.createSequenceDdl;
      });
      setEditedSeqDdl(seqMap);
      const parts: string[] = [];
      if (tableList.length > 0) parts.push(`${tableList.length} 张表`);
      if (seqList.length > 0) parts.push(`${seqList.length} 个序列`);
      message.success(`${forceRefresh ? '已强制拉取最新库结构并生成' : '已生成'} ${parts.join('、')} 的 DDL 预览`);
    } catch (e: unknown) {
      if (reqSeq !== previewReqSeqRef.current) return;
      message.error(e instanceof Error ? e.message : '生成 DDL 预览失败');
    } finally {
      if (reqSeq === previewReqSeqRef.current) {
        setPreviewing(false);
      }
    }
  };

  const handleForceRefreshMetadata = async () => {
    setRefreshingMeta(true);
    try {
      await Promise.all([loadMetadata(true), loadSequences(true)]);
      if (previews.length > 0 || seqPreviews.length > 0) {
        await handlePreview(true);
      } else {
        message.success('已强制刷新源/目标库最新表与序列清单');
      }
    } finally {
      setRefreshingMeta(false);
    }
  };

  const totalIndexes = useMemo(() => previews.reduce((acc, p) => acc + p.indexCount, 0), [previews]);
  const totalComments = useMemo(
    () => previews.reduce((acc, p) => acc + (p.commentDdls?.length || 0), 0),
    [previews]
  );
  const totalWarnings = useMemo(
    () => previews.reduce((acc, p) => acc + (p.warnings?.length || 0), 0),
    [previews]
  );
  const existingTargetPreviews = useMemo(
    () => previews.filter((p) => p.targetExists),
    [previews]
  );
  const existingTargetSeqPreviews = useMemo(
    () => seqPreviews.filter((s) => s.targetExists),
    [seqPreviews]
  );
  const hasAnyPreview = previews.length > 0 || seqPreviews.length > 0;

  const filteredSeqPreviews = useMemo(() => {
    const kw = previewKeyword.trim().toLowerCase();
    if (!kw) return seqPreviews;
    return seqPreviews.filter(
      (s) =>
        s.sourceSequence.toLowerCase().includes(kw) ||
        s.targetSequence.toLowerCase().includes(kw)
    );
  }, [seqPreviews, previewKeyword]);

  const pagedSeqPreviews = useMemo(
    () =>
      filteredSeqPreviews.slice(
        (seqPreviewPage - 1) * seqPreviewPageSize,
        seqPreviewPage * seqPreviewPageSize
      ),
    [filteredSeqPreviews, seqPreviewPage, seqPreviewPageSize]
  );

  const filteredPreviews = useMemo(() => {
    const kw = previewKeyword.trim().toLowerCase();
    if (!kw) return previews;
    return previews.filter(
      (p) =>
        p.sourceTable.toLowerCase().includes(kw) ||
        p.targetTable.toLowerCase().includes(kw)
    );
  }, [previews, previewKeyword]);

  const pagedPreviews = useMemo(
    () =>
      filteredPreviews.slice(
        (previewPage - 1) * previewPageSize,
        previewPage * previewPageSize
      ),
    [filteredPreviews, previewPage, previewPageSize]
  );

  const runExecuteItems = async (
    items: Array<{ sourceTable: string; targetTable: string; sqls: string[] }>,
    ddlType: DdlExecType,
    useDrop: boolean,
    labelPrefix: string
  ) => {
    setExecuting(true);
    try {
      const res = await api.executeDdl(project.id, {
        ddlType,
        dropIfExists: useDrop,
        items,
      });
      setExecResult(res);
      setOnlyFailed(res.failed > 0);
      setActiveTab('result');
      if (res.failed === 0) {
        message.success(`${labelPrefix}全部成功（共 ${res.succeeded} 条语句）`);
      } else {
        message.warning(`执行完成：成功 ${res.succeeded} 条，失败 ${res.failed} 条，已切换到执行结果页`);
      }
      historyLoadedRef.current = false;
      setHistoryLoaded(false);
      try {
        const shouldRefreshSeqs = sequencesLoadedRef.current || seqPreviews.length > 0;
        const [latestTgt, latestSeqs] = await Promise.all([
          api.listTables(project.targetDsId, project.targetSchema, true),
          shouldRefreshSeqs
            ? api.listDdlSequences(project.id, true).catch(() => null)
            : Promise.resolve(null),
        ]);
        setTgtTables(latestTgt);
        setTargetTablesLoadFailed(false);
        setTargetTablesError(null);
        if (latestSeqs !== null) {
          setSrcSequences(latestSeqs);
          setSequencesError(null);
          sequencesLoadedRef.current = true;
          setSequencesLoaded(true);
        }
      } catch {
        // non-blocking target metadata refresh
      }
      onExecuted?.();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '执行 DDL 失败');
    } finally {
      setExecuting(false);
    }
  };

  const handleExecuteAll = () => {
    if (!hasAnyPreview) {
      message.warning('请先生成 DDL 预览');
      return;
    }
    if (previewDirty) {
      message.warning('参数或所选对象已变更，请先点击「重新生成预览」后再执行');
      return;
    }
    // 1. Guard against edited DDL textareas that were cleared completely empty
    const emptyEditedNames: string[] = [];
    seqPreviews.forEach((s) => {
      const raw = editedSeqDdl[s.sourceSequence] ?? s.createSequenceDdl ?? '';
      if ((s.createSequenceDdl || '').trim().length > 0 && raw.trim().length === 0) {
        emptyEditedNames.push(`序列 ${s.targetSequence}`);
      }
    });
    previews.forEach((p) => {
      const raw = editedTableDdl[p.sourceTable] ?? p.createTableDdl ?? '';
      if ((p.createTableDdl || '').trim().length > 0 && raw.trim().length === 0) {
        emptyEditedNames.push(`表 ${p.targetTable}`);
      }
    });
    if (emptyEditedNames.length > 0) {
      Modal.warning({
        title: '存在已清空的 DDL 语句',
        width: 'min(520px, 92vw)',
        okText: '返回检查',
        content: (
          <Space direction="vertical" style={{ width: '100%', marginTop: 8 }} size={8}>
            <div>以下对象的建表/建序列 DDL 已被清空，为避免误跳过或执行不完整语句，请点击「重置修改」恢复或补充完整后再执行：</div>
            <div
              style={{
                maxHeight: 160,
                overflowY: 'auto',
                border: '1px solid var(--border-default)',
                borderRadius: 8,
                padding: '8px 10px',
                background: 'var(--bg-canvas)',
              }}
            >
              <Space size={6} wrap>
                {emptyEditedNames.map((name) => (
                  <StatusPill key={name} tone="amber" mono>
                    {name}
                  </StatusPill>
                ))}
              </Space>
            </div>
          </Space>
        ),
      });
      return;
    }

    // 2. Parse edited SQL target names to prevent targetTable / dropIfExists desync
    const renamedObjects: Array<{ kind: '表' | '序列'; original: string; parsed: string }> = [];
    const unparseableEdits: string[] = [];

    // Put CREATE SEQUENCE items ahead of CREATE TABLE items so DEFAULT nextval('seq') resolves cleanly
    const seqItems = seqPreviews
      .map((s) => {
        const seqSql = (editedSeqDdl[s.sourceSequence] ?? s.createSequenceDdl ?? '').trim();
        const isEdited =
          editedSeqDdl[s.sourceSequence] !== undefined && editedSeqDdl[s.sourceSequence] !== s.createSequenceDdl;
        let effectiveTarget = s.targetSequence;
        if (isEdited && seqSql) {
          const parsedName = parseDdlTargetObjectName(seqSql, 'SEQUENCE');
          if (!parsedName) {
            unparseableEdits.push(`序列 ${s.targetSequence}`);
          } else if (parsedName.toLowerCase() !== s.targetSequence.toLowerCase()) {
            effectiveTarget = parsedName;
            renamedObjects.push({ kind: '序列', original: s.targetSequence, parsed: parsedName });
          }
        }
        return {
          sourceTable: s.sourceSequence,
          targetTable: effectiveTarget,
          sqls: seqSql ? [seqSql] : [],
        };
      })
      .filter((x) => x.sqls.length > 0);

    const tableItems = previews
      .map((p) => {
        const tableSql = (editedTableDdl[p.sourceTable] ?? p.createTableDdl ?? '').trim();
        const isEdited =
          editedTableDdl[p.sourceTable] !== undefined && editedTableDdl[p.sourceTable] !== p.createTableDdl;
        let effectiveTarget = p.targetTable;
        if (isEdited && tableSql) {
          const parsedName = parseDdlTargetObjectName(tableSql, 'TABLE');
          if (!parsedName) {
            unparseableEdits.push(`表 ${p.targetTable}`);
          } else if (parsedName.toLowerCase() !== p.targetTable.toLowerCase()) {
            effectiveTarget = parsedName;
            renamedObjects.push({ kind: '表', original: p.targetTable, parsed: parsedName });
          }
        }
        const sqls: string[] = [
          tableSql,
          ...(includeComments ? p.commentDdls : []),
          ...(includeIndexes ? p.createIndexDdls : []),
        ].filter((s) => !!s && s.trim().length > 0);
        return {
          sourceTable: p.sourceTable,
          targetTable: effectiveTarget,
          sqls,
        };
      })
      .filter((x) => x.sqls.length > 0);

    if (dropIfExists && (renamedObjects.length > 0 || unparseableEdits.length > 0)) {
      Modal.warning({
        title: (
          <Space size={8} style={{ color: 'var(--status-red-text)' }}>
            <AlertTriangle size={16} strokeWidth={2} />
            <span>安全拦截：手工修改了 SQL 目标名，已阻止「存在则先 DROP」</span>
          </Space>
        ),
        icon: null,
        width: 'min(580px, 92vw)',
        okText: '返回调整',
        content: (
          <Space direction="vertical" style={{ width: '100%', marginTop: 8 }} size={10}>
            <Alert
              type="error"
              showIcon
              message="为防止「存在则先 DROP」误删非预期表/序列，不允许在手工修改 SQL 对象名（或无法解析目标对象名）的同时开启 DROP。"
            />
            {renamedObjects.length > 0 && (
              <div
                style={{
                  maxHeight: 160,
                  overflowY: 'auto',
                  border: '1px solid var(--border-default)',
                  borderRadius: 8,
                  padding: '8px 10px',
                  background: 'var(--bg-canvas)',
                }}
              >
                <Space size={6} wrap>
                  {renamedObjects.map((r, idx) => (
                    <StatusPill key={idx} tone="amber" mono>
                      {r.kind}: {r.original} → {r.parsed}
                    </StatusPill>
                  ))}
                </Space>
              </div>
            )}
            {unparseableEdits.length > 0 && (
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                未能识别 CREATE 目标名：{unparseableEdits.join('、')}
              </div>
            )}
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
              请先关闭「存在则先 DROP」，或点击「重置修改」并通过上方「目标表前缀 / 命名大小写」安全改名。
            </div>
          </Space>
        ),
      });
      return;
    }

    const items = [...seqItems, ...tableItems];
    if (items.length === 0) {
      message.info('没有可执行的 DDL');
      return;
    }

    const withIndexes = includeIndexes && totalIndexes > 0;
    const withSeqs = seqItems.length > 0;
    const ddlType: DdlExecType =
      tableItems.length === 0 && withSeqs
        ? 'CREATE_SEQUENCE'
        : withIndexes || withSeqs
          ? 'ALL'
          : 'CREATE_TABLE';
    const labelPrefix =
      tableItems.length === 0
        ? '一键创建序列'
        : withIndexes && withSeqs
          ? '一键创建序列、建表与重建索引'
          : withSeqs
            ? '一键创建序列与建表'
            : withIndexes
              ? '一键建表与重建二级索引'
              : '一键建表';

    if (dropIfExists) {
      const existingCount = existingTargetPreviews.length + existingTargetSeqPreviews.length;
      const existDescParts: string[] = [];
      if (existingTargetPreviews.length > 0) existDescParts.push(`${existingTargetPreviews.length} 张已存在表`);
      if (existingTargetSeqPreviews.length > 0) existDescParts.push(`${existingTargetSeqPreviews.length} 条已存在序列`);
      setDropConfirmInput('');
      setDropConfirmState({
        title: '高危操作确认：将先 DROP 目标对象再重建',
        alertMessage:
          existingCount > 0
            ? `已开启「存在则先 DROP」，目标 Schema（${project.targetSchema}）中以下 ${existDescParts.join('、')} 将被删除并重建（不可回滚）！`
            : `已开启「存在则先 DROP」，若目标 Schema（${project.targetSchema}）中存在同名表或序列将被直接删除并重建（不可回滚），请确认无误！`,
        seqTargets: existingTargetSeqPreviews.map((s) => s.targetSequence),
        tableTargets: existingTargetPreviews.map((p) => p.targetTable),
        okText: '确认 DROP 并重建',
        onConfirm: () => void runExecuteItems(items, ddlType, true, 'DROP 并重建'),
      });
      return;
    }

    runExecuteItems(items, ddlType, false, labelPrefix);
  };

  const handleRetryFailed = () => {
    if (!execResult) return;
    const failedRows = execResult.details.filter((d) => d.status !== 'SUCCESS');
    if (failedRows.length === 0) {
      message.info('当前没有失败项需要重试');
      return;
    }

    const grouped = new Map<string, { sourceTable: string; targetTable: string; sqls: string[] }>();
    failedRows.forEach((row) => {
      const key = `${row.sourceTable}::${row.targetTable}`;
      const existing = grouped.get(key);
      if (existing) {
        existing.sqls.push(row.sql);
      } else {
        grouped.set(key, {
          sourceTable: row.sourceTable,
          targetTable: row.targetTable,
          sqls: [row.sql],
        });
      }
    });
    const retryItems = Array.from(grouped.values());
    const failedTypes = Array.from(
      new Set(
        failedRows
          .map((r) => (r.ddlType || '').trim().toUpperCase())
          .filter((t) => t.length > 0)
      )
    );
    const knownExecTypes: DdlExecType[] = [
      'CREATE_TABLE',
      'CREATE_INDEX',
      'CREATE_SEQUENCE',
      'COMMENT',
      'ALTER_TABLE',
    ];
    const ddlType: DdlExecType =
      failedTypes.length === 1 && knownExecTypes.includes(failedTypes[0] as DdlExecType)
        ? (failedTypes[0] as DdlExecType)
        : 'ALL';
    const hasCreateTable = failedRows.some((r) => r.ddlType === 'CREATE_TABLE');
    const hasCreateSeq = failedRows.some((r) => r.ddlType === 'CREATE_SEQUENCE');

    if (dropIfExists && (hasCreateTable || hasCreateSeq)) {
      const tableTargets = Array.from(
        new Set(failedRows.filter((r) => r.ddlType === 'CREATE_TABLE').map((r) => r.targetTable))
      );
      const seqTargets = Array.from(
        new Set(failedRows.filter((r) => r.ddlType === 'CREATE_SEQUENCE').map((r) => r.targetTable))
      );
      const targetDescParts: string[] = [];
      if (tableTargets.length > 0) targetDescParts.push(`${tableTargets.length} 张表`);
      if (seqTargets.length > 0) targetDescParts.push(`${seqTargets.length} 条序列`);
      const retryActionText =
        tableTargets.length > 0 && seqTargets.length > 0
          ? '重建'
          : seqTargets.length > 0
            ? '创建序列'
            : '建表';
      setDropConfirmInput('');
      setDropConfirmState({
        title: '重试失败项（当前已开启存在则先 DROP）',
        alertMessage: `将对以下 ${targetDescParts.join('、')} 执行 DROP 后重试${retryActionText}（不可回滚），请确认无误：`,
        seqTargets,
        tableTargets,
        okText: '确认 DROP 并重试',
        onConfirm: () => void runExecuteItems(retryItems, ddlType, true, '重试失败 DDL'),
      });
      return;
    }

    runExecuteItems(retryItems, ddlType, false, '重试失败 DDL');
  };

  const buildAllSqlScript = (mode: SqlExportMode = 'full') => {
    const withSequences = (mode === 'full' || mode === 'sequences') && seqPreviews.length > 0;
    const withTables = (mode === 'full' || mode === 'tables') && previews.length > 0;
    const withComments = withTables && includeComments && totalComments > 0;
    const withIndexesSection = (mode === 'full' || mode === 'indexes') && totalIndexes > 0;

    const modeLabel =
      mode === 'full'
        ? 'Full Script (CREATE SEQUENCE + CREATE TABLE + COMMENT + CREATE INDEX)'
        : mode === 'tables'
          ? 'Tables & Comments Only (Pre-Migration)'
          : mode === 'sequences'
            ? 'Sequences Only'
            : 'Secondary Indexes Only (Post-Migration)';

    const sections: string[] = [
      [
        `-- DB Migrator DDL Script`,
        `-- Mode: ${modeLabel}`,
        `-- Source Schema: ${project.sourceSchema} -> Target Schema: ${project.targetSchema}`,
        `-- Sequences: ${withSequences ? seqPreviews.length : 0}, Tables: ${withTables ? previews.length : 0}, Comments: ${withComments ? totalComments : 0}, Secondary Indexes: ${withIndexesSection ? totalIndexes : 0}`,
      ].join('\n'),
    ];

    let partIdx = 1;
    // Sequences come FIRST so column DEFAULT nextval('seq') / seq.NEXTVAL resolves cleanly on a single-pass run
    if (withSequences) {
      const seqBlocks = seqPreviews
        .map((s) => {
          const stmt = ensureSemicolon(editedSeqDdl[s.sourceSequence] ?? s.createSequenceDdl ?? '');
          if (!stmt) return '';
          return `-- [SEQ ${s.sourceSequence} -> ${s.targetSequence}] (LAST_NUMBER=${s.lastNumber})\n${stmt}`;
        })
        .filter(Boolean);
      if (seqBlocks.length > 0) {
        sections.push(
          [
            `-- ============================================================`,
            `-- ${mode === 'sequences' ? '序列语句' : `PART ${partIdx++}: 序列语句`} (CREATE SEQUENCE) — 共 ${seqBlocks.length} 个序列`,
            `-- ============================================================`,
            seqBlocks.join('\n\n'),
          ].join('\n')
        );
      }
    }

    if (withTables) {
      const tableBlocks = previews
        .map((p) => {
          const stmt = ensureSemicolon(editedTableDdl[p.sourceTable] ?? p.createTableDdl ?? '');
          if (!stmt) return '';
          return `-- [${p.sourceTable} -> ${p.targetTable}]\n${stmt}`;
        })
        .filter(Boolean);
      if (tableBlocks.length > 0) {
        sections.push(
          [
            `-- ============================================================`,
            `-- PART ${partIdx++}: 建表语句 (CREATE TABLE，含列 DEFAULT 与主键) — 共 ${tableBlocks.length} 张表`,
            `-- ============================================================`,
            tableBlocks.join('\n\n'),
          ].join('\n')
        );
      }
    }

    if (withComments) {
      const commentBlocks = previews
        .map((p) => {
          const stmts = (p.commentDdls || []).map(ensureSemicolon).filter(Boolean);
          if (stmts.length === 0) return '';
          return `-- [${p.sourceTable} -> ${p.targetTable}] (${stmts.length} 条注释)\n${stmts.join('\n')}`;
        })
        .filter(Boolean);
      if (commentBlocks.length > 0) {
        sections.push(
          [
            `-- ============================================================`,
            `-- PART ${partIdx++}: 表与列注释 (COMMENT ON) — 共 ${totalComments} 条`,
            `-- ============================================================`,
            commentBlocks.join('\n\n'),
          ].join('\n')
        );
      }
    }

    if (withIndexesSection) {
      const indexBlocks = previews
        .map((p) => {
          const stmts = (p.createIndexDdls || []).map(ensureSemicolon).filter(Boolean);
          if (stmts.length === 0) return '';
          return `-- [${p.sourceTable} -> ${p.targetTable}] (${stmts.length} 个二级索引)\n${stmts.join('\n')}`;
        })
        .filter(Boolean);
      if (indexBlocks.length > 0) {
        sections.push(
          [
            `-- ============================================================`,
            `-- ${mode === 'indexes' ? '二级索引语句' : `PART ${partIdx++}: 二级索引语句`} (CREATE INDEX) — 共 ${totalIndexes} 个索引（大表建议灌数完成后执行）`,
            `-- ============================================================`,
            indexBlocks.join('\n\n'),
          ].join('\n')
        );
      }
    }

    return `${sections.join('\n\n')}\n`;
  };

  const describeScriptSummary = (mode: SqlExportMode) => {
    if (mode === 'indexes') {
      return `${totalIndexes} 条二级索引 DDL`;
    }
    if (mode === 'sequences') {
      return `${seqPreviews.length} 个序列 DDL`;
    }
    const parts: string[] = [];
    if (mode === 'full' && seqPreviews.length > 0) {
      parts.push(`${seqPreviews.length} 个序列`);
    }
    if (previews.length > 0) {
      parts.push(`${previews.length} 张建表`);
    }
    if (includeComments && totalComments > 0 && previews.length > 0) {
      parts.push(`${totalComments} 条注释`);
    }
    if (mode === 'full' && totalIndexes > 0) {
      parts.push(`${totalIndexes} 个二级索引`);
    }
    return parts.join('、') || '0 条语句';
  };

  const handleCopyAllSql = (mode: SqlExportMode = 'full') => {
    if (!hasAnyPreview) return;
    if (mode === 'indexes' && totalIndexes === 0) {
      message.info('当前预览结果不包含二级索引语句');
      return;
    }
    if (mode === 'sequences' && seqPreviews.length === 0) {
      message.info('当前预览结果不包含序列语句');
      return;
    }
    if (mode === 'tables' && previews.length === 0) {
      message.info('当前预览结果不包含建表语句');
      return;
    }
    const label =
      mode === 'full'
        ? '完整 DDL 脚本'
        : mode === 'tables'
          ? '建表与注释脚本'
          : mode === 'sequences'
            ? '序列脚本'
            : '二级索引脚本';
    copyText(buildAllSqlScript(mode), `已复制${label}（${describeScriptSummary(mode)}）`);
  };

  const handleDownloadSql = (mode: SqlExportMode = 'full') => {
    if (!hasAnyPreview) return;
    if (mode === 'indexes' && totalIndexes === 0) {
      message.info('当前预览结果不包含二级索引语句');
      return;
    }
    if (mode === 'sequences' && seqPreviews.length === 0) {
      message.info('当前预览结果不包含序列语句');
      return;
    }
    if (mode === 'tables' && previews.length === 0) {
      message.info('当前预览结果不包含建表语句');
      return;
    }
    const content = buildAllSqlScript(mode);
    const suffix =
      mode === 'tables'
        ? '_tables'
        : mode === 'indexes'
          ? '_indexes'
          : mode === 'sequences'
            ? '_sequences'
            : '';
    const blob = new Blob([content], { type: 'application/sql;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `ddl_${project.sourceSchema}_to_${project.targetSchema}${suffix}.sql`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
    const label =
      mode === 'full'
        ? '完整脚本'
        : mode === 'tables'
          ? '建表脚本'
          : mode === 'sequences'
            ? '序列脚本'
            : '二级索引脚本';
    message.success(`已开始下载${label}（含 ${describeScriptSummary(mode)}）`);
  };

  const execDetailRows = useMemo<ExecDetailRow[]>(() => {
    if (!execResult) return [];
    return execResult.details.map((d, idx) => ({
      ...d,
      _rowKey: `${d.targetTable || 'tbl'}-${d.ddlType || 'ddl'}-${idx}`,
    }));
  }, [execResult]);

  const filteredExecRows = useMemo(
    () => (onlyFailed ? execDetailRows.filter((r) => r.status !== 'SUCCESS') : execDetailRows),
    [execDetailRows, onlyFailed]
  );

  const createdTableNames = useMemo(() => {
    if (!execResult) return [];
    const set = new Set<string>();
    execResult.details.forEach((d) => {
      if (d.status === 'SUCCESS' && d.ddlType === 'CREATE_TABLE' && d.targetTable) {
        set.add(d.targetTable);
      }
    });
    return Array.from(set);
  }, [execResult]);

  const withIndexes = includeIndexes && totalIndexes > 0;
  const execSummaryParts: string[] = [];
  if (seqPreviews.length > 0) execSummaryParts.push(`${seqPreviews.length} 序列`);
  if (previews.length > 0) execSummaryParts.push(`${previews.length} 表`);
  if (withIndexes) execSummaryParts.push(`${totalIndexes} 索引`);
  const execSummaryText = execSummaryParts.join(' / ');
  const executeButtonLabel = dropIfExists
    ? `DROP 并重建 (${execSummaryText})`
    : `一键执行 (${execSummaryText})`;

  const tabItems = [
    {
      key: 'preview',
      label: '1. DDL 生成与执行',
      children: (
        <Space direction="vertical" style={{ width: '100%' }} size={12}>
          <Alert
            type="info"
            showIcon
            message="支持自动转换列默认值 (DEFAULT)、建表（主键与注释）、二级索引（含 DESC 排序）与独立序列 (SEQUENCE)；源库刚变更结构时可点右上角「刷新库结构」立即拉取最新元数据。"
          />

          {sourceTablesError && (
            <Alert
              type="error"
              showIcon
              message={`源库表清单加载失败：${sourceTablesError}`}
              action={
                <Button size="small" onClick={() => loadMetadata(true)} loading={tablesLoading}>
                  重试
                </Button>
              }
            />
          )}

          {targetTablesLoadFailed && (
            <Alert
              type="warning"
              showIcon
              message={`目标库表清单拉取失败${targetTablesError ? `（${targetTablesError}）` : ''}，暂时无法自动识别目标库缺失表；请检查目标库连接后点击重试，或手动选择源表。`}
              action={
                <Button size="small" onClick={() => loadMetadata(true)} loading={tablesLoading}>
                  重试
                </Button>
              }
            />
          )}

          {sequencesError && (
            <Alert
              type="error"
              showIcon
              message={`源库序列清单加载失败：${sequencesError}`}
              action={
                <Button size="small" onClick={() => void loadSequences(true)} loading={sequencesLoading}>
                  重试
                </Button>
              }
            />
          )}

          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div className="form-section-title">迁移对象与命名规则</div>
            <Space direction="vertical" style={{ width: '100%' }} size={12}>
              <Row gutter={16}>
            <Col span={16}>
              <div
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                  minHeight: 22,
                  lineHeight: '22px',
                  marginBottom: 6,
                  gap: 8,
                  flexWrap: 'wrap',
                }}
              >
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  选择源库表（可多选，共 {srcTables.length} 张）
                </span>
                <Space size={8}>
                  <Button
                    size="small"
                    type="link"
                    style={{ padding: 0, height: 22, lineHeight: '22px' }}
                    onClick={handleSelectMissing}
                  >
                    勾选目标缺失表
                  </Button>
                  <Button
                    size="small"
                    type="link"
                    style={{ padding: 0, height: 22, lineHeight: '22px' }}
                    onClick={() => {
                      setSelectedTables(srcTables.map((s) => s.tableName));
                      markDirtyIfPreviewExists();
                    }}
                  >
                    全选
                  </Button>
                  <Button
                    size="small"
                    type="link"
                    style={{ padding: 0, height: 22, lineHeight: '22px' }}
                    onClick={() => {
                      setSelectedTables([]);
                      markDirtyIfPreviewExists();
                    }}
                  >
                    清空
                  </Button>
                </Space>
              </div>
              <Select
                mode="multiple"
                maxTagCount={6}
                showSearch
                loading={tablesLoading}
                style={{ width: '100%' }}
                placeholder="请选择需要结构迁移的源表"
                value={selectedTables}
                onChange={(vals) => {
                  setSelectedTables(vals);
                  markDirtyIfPreviewExists();
                }}
                filterOption={filterDualOption}
                optionRender={renderDualOption}
                options={srcTableOptions}
              />
            </Col>
            <Col span={8}>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  minHeight: 22,
                  lineHeight: '22px',
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-muted)',
                  marginBottom: 6,
                }}
              >
                目标表前缀（可选）
              </div>
              <Input
                className="mono"
                placeholder="如 NEW_ 或留空保持同名"
                value={targetTablePrefix}
                onChange={(e) => {
                  setTargetTablePrefix(e.target.value);
                  markDirtyIfPreviewExists();
                }}
              />
            </Col>
          </Row>

          {(!sequencesLoaded || srcSequences.length > 0 || Boolean(sequencesError)) && (
            <Row gutter={16}>
              <Col span={16}>
                <div
                  style={{
                    display: 'flex',
                    justifyContent: 'space-between',
                    alignItems: 'center',
                    minHeight: 22,
                    lineHeight: '22px',
                    marginBottom: 6,
                    gap: 8,
                    flexWrap: 'wrap',
                  }}
                >
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    {sequencesLoaded
                      ? `选择源库序列 SEQUENCE（可选，共 ${srcSequences.length} 个）`
                      : '选择源库序列 SEQUENCE（可选，展开下拉框时按需加载）'}
                  </span>
                  <Space size={8}>
                    <Button
                      size="small"
                      type="link"
                      loading={checkingMissingSeqs}
                      style={{ padding: 0, height: 22, lineHeight: '22px' }}
                      onClick={() => void handleSelectMissingSequences()}
                    >
                      选缺失序列
                    </Button>
                    <Button
                      size="small"
                      type="link"
                      loading={sequencesLoading && !checkingMissingSeqs}
                      style={{ padding: 0, height: 22, lineHeight: '22px' }}
                      onClick={() => void handleSelectAllSequences()}
                    >
                      全选
                    </Button>
                    <Button
                      size="small"
                      type="link"
                      style={{ padding: 0, height: 22, lineHeight: '22px' }}
                      onClick={() => {
                        setSelectedSequences([]);
                        markDirtyIfPreviewExists();
                      }}
                    >
                      清空
                    </Button>
                  </Space>
                </div>
                <Select
                  mode="multiple"
                  maxTagCount={6}
                  showSearch
                  loading={sequencesLoading}
                  style={{ width: '100%' }}
                  placeholder="可选：展开下拉框按需加载源库序列（自动衔接 LAST_NUMBER）"
                  notFoundContent={
                    sequencesLoading
                      ? '正在加载源库序列...'
                      : sequencesLoaded
                        ? '当前源 Schema 暂无可用序列'
                        : '点击展开按需加载源库序列'
                  }
                  value={selectedSequences}
                  onOpenChange={(isOpen) => {
                    if (isOpen && (!sequencesLoadedRef.current || sequencesError) && !sequencesLoading) {
                      void loadSequences(false);
                    }
                  }}
                  onChange={(vals) => {
                    setSelectedSequences(vals);
                    markDirtyIfPreviewExists();
                  }}
                  filterOption={(input, option) =>
                    String(option?.value || '')
                      .toLowerCase()
                      .includes(input.trim().toLowerCase())
                  }
                  optionRender={(opt) => {
                    const meta = (opt.data as { meta?: DdlSequenceSummary }).meta;
                    const hasPrefix = targetTablePrefix.trim().length > 0;
                    return (
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                        <span className="mono">{opt.label}</span>
                        {meta && (
                          <Space size={6}>
                            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                              NEXT={meta.lastNumber}
                            </span>
                            {!hasPrefix && meta.targetExists && <StatusPill tone="amber">已存在</StatusPill>}
                          </Space>
                        )}
                      </div>
                    );
                  }}
                  options={srcSequenceOptions}
                />
              </Col>
              <Col span={8}>
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    minHeight: 22,
                    lineHeight: '22px',
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-muted)',
                    marginBottom: 6,
                  }}
                >
                  <Tooltip title="在源库 LAST_NUMBER 基础上追加的安全余量，例如填 1000 可防止切库前并发发号冲突；填 0 直接衔接 LAST_NUMBER">
                    <span>序列起始安全偏移量（可选）</span>
                  </Tooltip>
                </div>
                <InputNumber
                  min={0}
                  step={100}
                  style={{ width: '100%' }}
                  value={seqStartOffset}
                  onChange={(v) => {
                    setSeqStartOffset(v === null ? null : Math.max(0, Math.floor(v)));
                    markDirtyIfPreviewExists();
                  }}
                  onBlur={() => {
                    if (seqStartOffset === null || !Number.isFinite(seqStartOffset) || seqStartOffset < 0) {
                      setSeqStartOffset(0);
                    }
                  }}
                />
              </Col>
            </Row>
          )}
            </Space>
          </div>

          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div className="form-section-title">字段转换策略与生成选项</div>
            <Row gutter={16} align="bottom">
              <Col xs={12} sm={6}>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4, whiteSpace: 'nowrap' }}>
                  VARCHAR 扩容倍数
                </div>
                <InputNumber
                  min={1}
                  max={4}
                  step={0.5}
                  style={{ width: '100%' }}
                  value={varcharScale}
                  onChange={(v) => {
                    setVarcharScale(v === null ? null : v);
                    markDirtyIfPreviewExists();
                  }}
                  onBlur={() => {
                    if (varcharScale === null || !Number.isFinite(varcharScale)) {
                      setVarcharScale(1.5);
                    } else {
                      const clamped = Math.min(4, Math.max(1, varcharScale));
                      if (clamped !== varcharScale) {
                        setVarcharScale(clamped);
                      }
                    }
                  }}
                />
              </Col>
              <Col xs={12} sm={10}>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4, whiteSpace: 'nowrap' }}>
                  命名大小写
                </div>
                <Select
                  allowClear
                  style={{ width: '100%' }}
                  placeholder="按目标库默认"
                  value={casePolicy}
                  onChange={(v) => {
                    setCasePolicy(v);
                    markDirtyIfPreviewExists();
                  }}
                  options={[
                    { value: 'UPPER', label: '全大写（达梦推荐）' },
                    { value: 'LOWER', label: '全小写（openGauss 推荐）' },
                    { value: 'KEEP', label: '保持源库原样' },
                  ]}
                />
              </Col>
              <Col xs={24} sm={8} style={{ textAlign: 'right' }}>
                <Button
                  type={!hasAnyPreview || previewDirty ? 'primary' : 'default'}
                  loading={previewing}
                  icon={<Code2 size={14} strokeWidth={1.8} />}
                  onClick={() => handlePreview(false)}
                >
                  {hasAnyPreview && previewDirty ? '重新生成预览' : '生成 DDL 预览'}
                </Button>
              </Col>
            </Row>

            <div className="wo-ddl-toggle-bar">
              <div className="wo-ddl-toggle-group">
                <Checkbox
                  checked={includeComments}
                  onChange={(e) => {
                    setIncludeComments(e.target.checked);
                    markDirtyIfPreviewExists();
                  }}
                >
                  同步表/列注释
                </Checkbox>
                <Tooltip title="仅控制点击「一键执行」时是否在线创建二级索引；复制/下载完整 SQL 脚本默认始终包含全部二级索引">
                  <Checkbox checked={includeIndexes} onChange={(e) => setIncludeIndexes(e.target.checked)}>
                    同步重建二级索引
                  </Checkbox>
                </Tooltip>
              </div>
              <div className={`wo-ddl-drop-toggle${dropIfExists ? ' is-danger' : ''}`}>
                <Switch size="small" checked={dropIfExists} onChange={setDropIfExists} />
                <span
                  style={{
                    fontSize: 'var(--fs-xs)',
                    fontWeight: dropIfExists ? 600 : 500,
                    color: dropIfExists ? 'var(--status-red-text)' : 'var(--text-secondary)',
                  }}
                >
                  存在则先 DROP（高危 · 执行前需输入 DROP 确认）
                </span>
              </div>
            </div>
          </div>

          {previewDirty && hasAnyPreview && (
            <Alert
              type="warning"
              showIcon
              message="参数或所选对象已变更，当前预览可能已过期，请重新生成预览"
              action={
                <Button size="small" type="primary" loading={previewing} onClick={() => handlePreview(false)}>
                  重新生成预览
                </Button>
              }
            />
          )}

          {execResult && (
            <Alert
              type={execResult.failed === 0 ? 'success' : 'warning'}
              showIcon
              message={`最近一次执行：成功 ${execResult.succeeded} 条，失败 ${execResult.failed} 条`}
              action={
                <Space size={6}>
                  {createdTableNames.length > 0 && onAfterCreateGenerateMappings && (
                    <Button
                      size="small"
                      type="primary"
                      icon={<Layers size={12} strokeWidth={1.8} />}
                      onClick={() => {
                        onClose();
                        onAfterCreateGenerateMappings(createdTableNames);
                      }}
                    >
                      立即为刚建表批量生成 1:1 映射 ({createdTableNames.length})
                    </Button>
                  )}
                  <Button size="small" onClick={() => setActiveTab('result')}>
                    查看执行明细
                  </Button>
                </Space>
              }
            />
          )}

          {hasAnyPreview && (
            <>
              <div
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                  padding: '8px 12px',
                  background: 'var(--bg-group, #f7f8fb)',
                  border: '1px solid var(--border-default)',
                  borderRadius: 8,
                  flexWrap: 'wrap',
                  gap: 8,
                }}
              >
                <Space size={8} wrap>
                  {seqPreviews.length > 0 && (
                    <StatusPill tone="green" mono>
                      {seqPreviews.length} 个序列 DDL
                    </StatusPill>
                  )}
                  {previews.length > 0 && (
                    <StatusPill tone="blue" mono>
                      {previews.length} 张建表 DDL
                    </StatusPill>
                  )}
                  {totalComments > 0 && (
                    <StatusPill tone="neutral" mono>
                      {totalComments} 条注释{!includeComments ? ' (已跳过)' : ''}
                    </StatusPill>
                  )}
                  {previews.length > 0 && (
                    <StatusPill tone={withIndexes ? 'violet' : 'neutral'} mono>
                      {totalIndexes} 个二级索引{!includeIndexes && totalIndexes > 0 ? ' (已跳过)' : ''}
                    </StatusPill>
                  )}
                  {totalWarnings > 0 && (
                    <StatusPill tone="amber" dot>
                      {totalWarnings} 条默认值提醒
                    </StatusPill>
                  )}
                  {(existingTargetPreviews.length > 0 || existingTargetSeqPreviews.length > 0) && (
                    <StatusPill tone={dropIfExists ? 'red' : 'amber'} dot>
                      {existingTargetPreviews.length + existingTargetSeqPreviews.length} 个目标对象已存在
                    </StatusPill>
                  )}
                </Space>
                <Space size={8} wrap>
                  <Dropdown.Button
                    size="small"
                    icon={<ChevronDown size={12} strokeWidth={2} />}
                    onClick={() => handleCopyAllSql('full')}
                    menu={{
                      items: [
                        {
                          key: 'full',
                          label: `复制完整 SQL（${describeScriptSummary('full')}）`,
                        },
                        {
                          key: 'tables',
                          label: `仅复制建表与注释（灌数前执行）`,
                          disabled: previews.length === 0,
                        },
                        {
                          key: 'indexes',
                          label: `仅复制二级索引（${totalIndexes} 个，灌数后执行）`,
                          disabled: totalIndexes === 0,
                        },
                        {
                          key: 'sequences',
                          label: `仅复制序列 DDL（${seqPreviews.length} 个）`,
                          disabled: seqPreviews.length === 0,
                        },
                      ],
                      onClick: ({ key }) => handleCopyAllSql(key as SqlExportMode),
                    }}
                  >
                    <Space size={5}>
                      <Copy size={12} strokeWidth={1.8} />
                      <span>复制全部 SQL</span>
                    </Space>
                  </Dropdown.Button>
                  <Dropdown.Button
                    size="small"
                    icon={<ChevronDown size={12} strokeWidth={2} />}
                    onClick={() => handleDownloadSql('full')}
                    menu={{
                      items: [
                        {
                          key: 'full',
                          label: `下载完整 .sql（${describeScriptSummary('full')}）`,
                        },
                        {
                          key: 'tables',
                          label: `仅下载建表与注释 _tables.sql`,
                          disabled: previews.length === 0,
                        },
                        {
                          key: 'indexes',
                          label: `仅下载二级索引 _indexes.sql（${totalIndexes} 个）`,
                          disabled: totalIndexes === 0,
                        },
                        {
                          key: 'sequences',
                          label: `仅下载序列 _sequences.sql（${seqPreviews.length} 个）`,
                          disabled: seqPreviews.length === 0,
                        },
                      ],
                      onClick: ({ key }) => handleDownloadSql(key as SqlExportMode),
                    }}
                  >
                    <Space size={5}>
                      <Download size={12} strokeWidth={1.8} />
                      <span>下载 .sql 脚本</span>
                    </Space>
                  </Dropdown.Button>
                  <Tooltip title={previewDirty ? '参数或所选对象已变更，请先点击「重新生成预览」' : undefined}>
                    <Button
                      type="primary"
                      danger={dropIfExists}
                      size="small"
                      disabled={previewDirty}
                      loading={executing}
                      icon={
                        dropIfExists ? (
                          <AlertTriangle size={12} strokeWidth={2} />
                        ) : (
                          <Play size={12} strokeWidth={2} />
                        )
                      }
                      onClick={handleExecuteAll}
                    >
                      {executeButtonLabel}
                    </Button>
                  </Tooltip>
                </Space>
              </div>

              <div
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                  gap: 8,
                  flexWrap: 'wrap',
                }}
              >
                <Input
                  size="small"
                  allowClear
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  placeholder="筛选预览表或序列（源名 / 目标名）..."
                  style={{ width: 280, maxWidth: '100%' }}
                  value={previewKeyword}
                  onChange={(e) => {
                    setPreviewKeyword(e.target.value);
                    setPreviewPage(1);
                    setSeqPreviewPage(1);
                  }}
                />
                <Space size={8}>
                  <Button
                    size="small"
                    type="link"
                    style={{ padding: 0, height: 'auto' }}
                    onClick={() => {
                      setExpandedKeys(pagedPreviews.map((p) => p.sourceTable));
                      setSeqExpandedKeys(pagedSeqPreviews.map((s) => s.sourceSequence));
                    }}
                  >
                    展开当前页 ({pagedPreviews.length + pagedSeqPreviews.length})
                  </Button>
                  <Button
                    size="small"
                    type="link"
                    style={{ padding: 0, height: 'auto' }}
                    onClick={() => {
                      setExpandedKeys([]);
                      setSeqExpandedKeys([]);
                    }}
                  >
                    全部收起
                  </Button>
                </Space>
              </div>

              {filteredSeqPreviews.length > 0 && (
                <div>
                  <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-secondary)', marginBottom: 6 }}>
                    序列 DDL 预览（执行与完整脚本中自动排在建表之前，共 {filteredSeqPreviews.length} 个）
                  </div>
                  <Collapse
                    size="small"
                    activeKey={seqExpandedKeys}
                    onChange={(keys) => setSeqExpandedKeys(Array.isArray(keys) ? keys.map(String) : [String(keys)])}
                    items={pagedSeqPreviews.map((s) => {
                      const currentSql = editedSeqDdl[s.sourceSequence] ?? s.createSequenceDdl;
                      const isEdited = currentSql !== s.createSequenceDdl;
                      const isSqlEmpty = isEdited && currentSql.trim().length === 0;
                      const parsedSeqTarget = isEdited && !isSqlEmpty ? parseDdlTargetObjectName(currentSql, 'SEQUENCE') : null;
                      const isSeqRenamed =
                        isEdited &&
                        !isSqlEmpty &&
                        parsedSeqTarget !== null &&
                        parsedSeqTarget.toLowerCase() !== s.targetSequence.toLowerCase();
                      return {
                        key: s.sourceSequence,
                        label: (
                          <Space size={8} wrap>
                            <StatusPill tone="green" mono>
                              SEQ
                            </StatusPill>
                            <span className="mono" style={{ fontWeight: 600 }}>
                              {s.sourceSequence} → {s.targetSequence}
                            </span>
                            <StatusPill tone="neutral" mono>
                              NEXT={s.lastNumber}
                            </StatusPill>
                            {s.targetExists && (
                              <StatusPill tone={dropIfExists ? 'red' : 'amber'} dot>
                                {dropIfExists ? '目标序列已存在 · 将 DROP' : '目标序列已存在'}
                              </StatusPill>
                            )}
                            {isEdited && <StatusPill tone="blue">已手工微调</StatusPill>}
                            {isSqlEmpty && <StatusPill tone="red" dot>DDL 已清空</StatusPill>}
                            {isSeqRenamed && (
                              <StatusPill tone="amber" dot mono>
                                已改名 → {parsedSeqTarget}
                              </StatusPill>
                            )}
                          </Space>
                        ),
                        extra: (
                          <Space size={6} onClick={(e) => e.stopPropagation()}>
                            <Tooltip title="复制该序列 CREATE SEQUENCE 语句">
                              <Button
                                size="small"
                                type="text"
                                icon={<Copy size={12} strokeWidth={1.8} />}
                                onClick={() =>
                                  copyText(ensureSemicolon(currentSql), `已复制序列 ${parsedSeqTarget || s.targetSequence} 的 DDL`)
                                }
                              >
                                复制 SQL
                              </Button>
                            </Tooltip>
                            {isEdited && (
                              <Tooltip title="还原为自动生成的序列语句">
                                <Button
                                  size="small"
                                  type="text"
                                  icon={<RotateCcw size={12} strokeWidth={1.8} />}
                                  onClick={() =>
                                    setEditedSeqDdl((prev) => ({
                                      ...prev,
                                      [s.sourceSequence]: s.createSequenceDdl,
                                    }))
                                  }
                                >
                                  重置修改
                                </Button>
                              </Tooltip>
                            )}
                          </Space>
                        ),
                        children: (
                          <Space direction="vertical" style={{ width: '100%' }} size={8}>
                            {isSeqRenamed && (
                              <Alert
                                type="warning"
                                showIcon
                                message={`检测到手工修改了目标序列名（${s.targetSequence} → ${parsedSeqTarget}）；执行时将按新名提交，且开启「存在则先 DROP」时会被拦截以防误删。`}
                              />
                            )}
                            <Input.TextArea
                              className="mono"
                              autoSize={{ minRows: 2, maxRows: 5 }}
                              value={currentSql}
                              onChange={(e) =>
                                setEditedSeqDdl((prev) => ({
                                  ...prev,
                                  [s.sourceSequence]: e.target.value,
                                }))
                              }
                            />
                          </Space>
                        ),
                      };
                    })}
                  />
                  {filteredSeqPreviews.length > seqPreviewPageSize && (
                    <div style={{ display: 'flex', justifyContent: 'flex-end', marginTop: 8 }}>
                      <Pagination
                        size="small"
                        current={seqPreviewPage}
                        pageSize={seqPreviewPageSize}
                        total={filteredSeqPreviews.length}
                        showSizeChanger
                        pageSizeOptions={[10, 20, 50]}
                        showTotal={(t) => `共 ${t} 个序列`}
                        onChange={(p, ps) => {
                          setSeqPreviewPage(p);
                          setSeqPreviewPageSize(ps);
                        }}
                      />
                    </div>
                  )}
                </div>
              )}

              {pagedPreviews.length > 0 && (
              <Collapse
                size="small"
                activeKey={expandedKeys}
                onChange={(keys) => setExpandedKeys(Array.isArray(keys) ? keys.map(String) : [String(keys)])}
                items={pagedPreviews.map((p) => {
                  const currentDdl = editedTableDdl[p.sourceTable] ?? p.createTableDdl;
                  const isEdited = currentDdl !== p.createTableDdl;
                  const isSqlEmpty = isEdited && currentDdl.trim().length === 0;
                  const parsedTableTarget = isEdited && !isSqlEmpty ? parseDdlTargetObjectName(currentDdl, 'TABLE') : null;
                  const isTableRenamed =
                    isEdited &&
                    !isSqlEmpty &&
                    parsedTableTarget !== null &&
                    parsedTableTarget.toLowerCase() !== p.targetTable.toLowerCase();
                  const commentCount = p.commentDdls?.length || 0;
                  const copyParts: string[] = ['建表'];
                  if (includeComments && commentCount > 0) copyParts.push(`${commentCount} 注释`);
                  if (includeIndexes && p.indexCount > 0) copyParts.push(`${p.indexCount} 索引`);
                  const copySummary = copyParts.join(' + ');
                  return {
                    key: p.sourceTable,
                    label: (
                      <Space size={8} wrap>
                        <span className="mono" style={{ fontWeight: 600 }}>
                          {p.sourceTable} → {p.targetTable}
                        </span>
                        <StatusPill tone="neutral" mono>
                          {p.columnCount} 列
                        </StatusPill>
                        {commentCount > 0 && (
                          <StatusPill tone="neutral" mono>
                            {commentCount} 注释
                          </StatusPill>
                        )}
                        <StatusPill tone={p.indexCount > 0 ? 'violet' : 'neutral'} mono>
                          {p.indexCount} 索引
                        </StatusPill>
                        {p.warnings && p.warnings.length > 0 && (
                          <StatusPill tone="amber" dot>
                            {p.warnings.length} 提醒
                          </StatusPill>
                        )}
                        {p.targetExists && (
                          <StatusPill tone={dropIfExists ? 'red' : 'amber'} dot>
                            {dropIfExists ? '目标表已存在 · 将 DROP' : '目标表已存在'}
                          </StatusPill>
                        )}
                        {isEdited && (
                          <StatusPill tone="blue">已手工微调</StatusPill>
                        )}
                        {isSqlEmpty && (
                          <StatusPill tone="red" dot>DDL 已清空</StatusPill>
                        )}
                        {isTableRenamed && (
                          <StatusPill tone="amber" dot mono>
                            已改名 → {parsedTableTarget}
                          </StatusPill>
                        )}
                      </Space>
                    ),
                    extra: (
                      <Space
                        size={6}
                        onClick={(e) => e.stopPropagation()}
                      >
                        <Tooltip title={`复制该表当前勾选的 SQL（${copySummary}）`}>
                          <Button
                            size="small"
                            type="text"
                            icon={<Copy size={12} strokeWidth={1.8} />}
                            onClick={() =>
                              copyText(
                                buildTableFullSql(p, editedTableDdl, includeComments, includeIndexes),
                                `已复制 ${parsedTableTarget || p.targetTable} 的 DDL（${copySummary}）`
                              )
                            }
                          >
                            复制 SQL
                          </Button>
                        </Tooltip>
                        {isEdited && (
                          <Tooltip title="还原为自动生成的建表语句">
                            <Button
                              size="small"
                              type="text"
                              icon={<RotateCcw size={12} strokeWidth={1.8} />}
                              onClick={() =>
                                setEditedTableDdl((prev) => ({
                                  ...prev,
                                  [p.sourceTable]: p.createTableDdl,
                                }))
                              }
                            >
                              重置修改
                            </Button>
                          </Tooltip>
                        )}
                      </Space>
                    ),
                    children: (
                      <Space direction="vertical" style={{ width: '100%' }} size={10}>
                        {isTableRenamed && (
                          <Alert
                            type="warning"
                            showIcon
                            message={`检测到手工修改了目标表名（${p.targetTable} → ${parsedTableTarget}）；执行时将按新表名提交，下方自动生成的注释/索引语句仍指向原表名，且开启「存在则先 DROP」时将被拦截保护。`}
                          />
                        )}
                        {p.warnings && p.warnings.length > 0 && (
                          <Alert
                            type="warning"
                            showIcon
                            message="转换提醒（部分源库专有默认表达式已跳过，请按需在下方建表语句中手工补充）"
                            description={
                              <ul style={{ margin: '4px 0 0', paddingLeft: 18 }}>
                                {p.warnings.map((w, wi) => (
                                  <li key={wi} style={{ fontSize: 'var(--fs-xs)' }}>
                                    {w}
                                  </li>
                                ))}
                              </ul>
                            }
                          />
                        )}
                        <div>
                          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                            建表语句（可微调后再执行）
                          </div>
                          <Input.TextArea
                            className="mono"
                            autoSize={{ minRows: 4, maxRows: 10 }}
                            value={currentDdl}
                            onChange={(e) =>
                              setEditedTableDdl((prev) => ({
                                ...prev,
                                [p.sourceTable]: e.target.value,
                              }))
                            }
                          />
                        </div>
                        {p.commentDdls && p.commentDdls.length > 0 && (
                          <div>
                            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                              {includeComments
                                ? `将同步执行的表/列注释语句 (${p.commentDdls.length})`
                                : `表/列注释预览 (${p.commentDdls.length} · 已取消勾选，本次不执行)`}
                            </div>
                            <div
                              className="terminal-box"
                              style={{ maxHeight: 140, padding: '8px 10px', opacity: includeComments ? 1 : 0.6 }}
                            >
                              {p.commentDdls.join(';\n')};
                            </div>
                          </div>
                        )}
                        {p.createIndexDdls.length > 0 && (
                          <div>
                            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                              {includeIndexes
                                ? `将同步重建的二级索引 (${p.createIndexDdls.length})`
                                : `二级索引预览 (${p.createIndexDdls.length} · 已取消勾选，本次不执行)`}
                            </div>
                            <div
                              className="terminal-box"
                              style={{ maxHeight: 140, padding: '8px 10px', opacity: includeIndexes ? 1 : 0.6 }}
                            >
                              {p.createIndexDdls.join(';\n')};
                            </div>
                          </div>
                        )}
                      </Space>
                    ),
                  };
                })}
              />
              )}

              {filteredPreviews.length > previewPageSize && (
                <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
                  <Pagination
                    size="small"
                    current={previewPage}
                    pageSize={previewPageSize}
                    total={filteredPreviews.length}
                    showSizeChanger
                    pageSizeOptions={[20, 50, 100]}
                    showTotal={(t) => `共 ${t} 张表`}
                    onChange={(p, ps) => {
                      setPreviewPage(p);
                      setPreviewPageSize(ps);
                    }}
                  />
                </div>
              )}
            </>
          )}
        </Space>
      ),
    },
    ...(execResult
      ? [
          {
            key: 'result',
            label: (
              <Space size={6}>
                <span>2. 本次执行结果</span>
                <StatusPill tone={execResult.failed === 0 ? 'green' : 'red'} mono>
                  {execResult.succeeded} 成功 / {execResult.failed} 失败
                </StatusPill>
              </Space>
            ),
            children: (
              <Space direction="vertical" style={{ width: '100%' }} size={10}>
                <div
                  style={{
                    display: 'flex',
                    justifyContent: 'space-between',
                    alignItems: 'center',
                    flexWrap: 'wrap',
                    gap: 8,
                    padding: '8px 12px',
                    borderRadius: 8,
                    background: 'var(--bg-canvas)',
                    border: '1px solid var(--border-default)',
                  }}
                >
                  <Space size={10} wrap>
                    <StatusPill tone="green" dot mono>
                      成功 {execResult.succeeded}
                    </StatusPill>
                    <StatusPill tone={execResult.failed > 0 ? 'red' : 'neutral'} dot mono>
                      失败 {execResult.failed}
                    </StatusPill>
                    <Space size={6}>
                      <Switch
                        size="small"
                        checked={onlyFailed}
                        disabled={execResult.failed === 0}
                        onChange={setOnlyFailed}
                      />
                      <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                        仅看失败
                      </span>
                    </Space>
                  </Space>
                  <Space size={8} wrap>
                    {createdTableNames.length > 0 && onAfterCreateGenerateMappings && (
                      <Button
                        size="small"
                        type="primary"
                        icon={<Layers size={12} strokeWidth={1.8} />}
                        onClick={() => {
                          onClose();
                          onAfterCreateGenerateMappings(createdTableNames);
                        }}
                      >
                        立即为刚建表批量生成 1:1 映射 ({createdTableNames.length})
                      </Button>
                    )}
                    {execResult.failed > 0 && (
                      <Button
                        size="small"
                        type={createdTableNames.length > 0 && onAfterCreateGenerateMappings ? 'default' : 'primary'}
                        danger={dropIfExists}
                        loading={executing}
                        icon={<RotateCcw size={12} strokeWidth={1.8} />}
                        onClick={handleRetryFailed}
                      >
                        重试失败项 ({execResult.failed})
                      </Button>
                    )}
                    <Button size="small" onClick={() => setActiveTab('preview')}>
                      返回 DDL 预览
                    </Button>
                  </Space>
                </div>

                <Table<ExecDetailRow>
                  size="small"
                  rowKey="_rowKey"
                  tableLayout="fixed"
                  pagination={{
                    pageSize: 20,
                    showSizeChanger: true,
                    pageSizeOptions: [20, 50, 100],
                    showTotal: (t) => `共 ${t} 条`,
                  }}
                  scroll={{ x: 960 }}
                  dataSource={filteredExecRows}
                  expandable={{
                    expandedRowRender: (r) => (
                      <Space direction="vertical" style={{ width: '100%', maxWidth: '100%' }} size={8}>
                        <div>
                          <div
                            style={{
                              display: 'flex',
                              justifyContent: 'space-between',
                              alignItems: 'center',
                              marginBottom: 4,
                            }}
                          >
                            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                              完整 SQL 语句
                            </span>
                            <Button
                              size="small"
                              type="link"
                              style={{ padding: 0, height: 'auto' }}
                              icon={<Copy size={12} strokeWidth={1.8} />}
                              onClick={() => copyText(r.sql, '已复制 SQL 语句')}
                            >
                              复制 SQL
                            </Button>
                          </div>
                          <div className="terminal-box" style={{ maxHeight: 180, padding: '8px 10px' }}>
                            {r.sql}
                          </div>
                        </div>
                        {r.errorMsg && (
                          <div>
                            <div
                              style={{
                                display: 'flex',
                                justifyContent: 'space-between',
                                alignItems: 'center',
                                marginBottom: 4,
                              }}
                            >
                              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)', fontWeight: 600 }}>
                                完整报错信息
                              </span>
                              <Button
                                size="small"
                                type="link"
                                style={{ padding: 0, height: 'auto' }}
                                icon={<Copy size={12} strokeWidth={1.8} />}
                                onClick={() => copyText(r.errorMsg || '', '已复制报错信息')}
                              >
                                复制报错
                              </Button>
                            </div>
                            <div
                              className="mono"
                              style={{
                                fontSize: 'var(--fs-xs)',
                                color: 'var(--status-red-text)',
                                background: 'var(--status-red-soft)',
                                border: '1px solid var(--status-red-border)',
                                borderRadius: 6,
                                padding: '8px 10px',
                                whiteSpace: 'pre-wrap',
                                wordBreak: 'break-word',
                              }}
                            >
                              {r.errorMsg}
                            </div>
                          </div>
                        )}
                      </Space>
                    ),
                  }}
                  columns={[
                    {
                      title: '类型',
                      dataIndex: 'ddlType',
                      width: 136,
                      render: (v: string) => (
                        <StatusPill
                          tone={
                            v === 'CREATE_INDEX'
                              ? 'violet'
                              : v === 'CREATE_SEQUENCE'
                                ? 'green'
                                : v === 'COMMENT'
                                  ? 'neutral'
                                  : 'blue'
                          }
                          mono
                        >
                          {v}
                        </StatusPill>
                      ),
                    },
                    {
                      title: '目标对象',
                      dataIndex: 'targetTable',
                      width: 156,
                      ellipsis: true,
                      render: (v: string) => (
                        <span className="code-inline" title={v}>
                          {v}
                        </span>
                      ),
                    },
                    {
                      title: 'SQL 语句',
                      dataIndex: 'sql',
                      width: 310,
                      ellipsis: true,
                      render: (v: string) => (
                        <span className="mono" style={{ fontSize: 'var(--fs-xs)' }} title={v}>
                          {v}
                        </span>
                      ),
                    },
                    {
                      title: '结果',
                      dataIndex: 'status',
                      width: 84,
                      render: (st: string) => (
                        <StatusPill tone={st === 'SUCCESS' ? 'green' : 'red'} dot>
                          {st === 'SUCCESS' ? '成功' : '失败'}
                        </StatusPill>
                      ),
                    },
                    {
                      title: '报错信息',
                      dataIndex: 'errorMsg',
                      width: 226,
                      ellipsis: true,
                      render: (v?: string) => (
                        <span style={{ color: 'var(--status-red-text)', fontSize: 'var(--fs-xs)' }} title={v}>
                          {v || '-'}
                        </span>
                      ),
                    },
                  ]}
                />
              </Space>
            ),
          },
        ]
      : []),
    {
      key: 'history',
      label: `${execResult ? '3' : '2'}. DDL 执行历史${historyLoaded ? ` (${history.length})` : ''}`,
      children: (
        <Space direction="vertical" style={{ width: '100%' }} size={8}>
          {historyError && (
            <Alert
              type="error"
              showIcon
              message={`DDL 执行历史加载失败：${historyError}`}
              action={
                <Button size="small" onClick={loadHistory} loading={historyLoading}>
                  重试
                </Button>
              }
            />
          )}
          <div style={{ textAlign: 'right' }}>
            <Button
              size="small"
              loading={historyLoading}
              icon={<RefreshCw size={12} strokeWidth={1.8} />}
              onClick={loadHistory}
            >
              刷新历史
            </Button>
          </div>
          <Table<MigDdlHistory>
            size="small"
            rowKey="id"
            tableLayout="fixed"
            loading={historyLoading}
            pagination={{
              pageSize: 10,
              showSizeChanger: true,
              pageSizeOptions: [10, 20, 50],
              showTotal: (t) => `共 ${t} 条`,
            }}
            scroll={{ x: 980 }}
            dataSource={history}
            expandable={{
              expandedRowRender: (r) => (
                <Space direction="vertical" style={{ width: '100%', maxWidth: '100%' }} size={8}>
                  <div>
                    <div
                      style={{
                        display: 'flex',
                        justifyContent: 'space-between',
                        alignItems: 'center',
                        marginBottom: 4,
                      }}
                    >
                      <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                        DDL 语句
                      </span>
                      <Button
                        size="small"
                        type="link"
                        style={{ padding: 0, height: 'auto' }}
                        icon={<Copy size={12} strokeWidth={1.8} />}
                        onClick={() => copyText(r.ddlSql || '', '已复制历史 DDL 语句')}
                      >
                        复制 SQL
                      </Button>
                    </div>
                    <div className="terminal-box" style={{ maxHeight: 180, padding: '8px 10px' }}>
                      {r.ddlSql || '-'}
                    </div>
                  </div>
                  {r.errorMsg && (
                    <div>
                      <div
                        style={{
                          display: 'flex',
                          justifyContent: 'space-between',
                          alignItems: 'center',
                          marginBottom: 4,
                        }}
                      >
                        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)', fontWeight: 600 }}>
                          报错信息
                        </span>
                        <Button
                          size="small"
                          type="link"
                          style={{ padding: 0, height: 'auto' }}
                          icon={<Copy size={12} strokeWidth={1.8} />}
                          onClick={() => copyText(r.errorMsg || '', '已复制报错信息')}
                        >
                          复制报错
                        </Button>
                      </div>
                      <div
                        className="mono"
                        style={{
                          fontSize: 'var(--fs-xs)',
                          color: 'var(--status-red-text)',
                          background: 'var(--status-red-soft)',
                          border: '1px solid var(--status-red-border)',
                          borderRadius: 6,
                          padding: '8px 10px',
                          whiteSpace: 'pre-wrap',
                          wordBreak: 'break-word',
                        }}
                      >
                        {r.errorMsg}
                      </div>
                    </div>
                  )}
                </Space>
              ),
            }}
            columns={[
              {
                title: '时间',
                dataIndex: 'executedAt',
                width: 176,
                render: (v?: string) => (
                  <span className="mono" style={{ fontSize: 'var(--fs-xs)', whiteSpace: 'nowrap' }}>
                    {v ? v.replace('T', ' ').slice(0, 19) : '-'}
                  </span>
                ),
              },
              {
                title: '终端 IP',
                dataIndex: 'clientIp',
                width: 116,
                ellipsis: true,
                render: (v?: string) => (
                  <span className="mono" title={v}>
                    {v || '-'}
                  </span>
                ),
              },
              {
                title: '类型',
                dataIndex: 'ddlType',
                width: 136,
                render: (v: string) => (
                  <StatusPill
                    tone={
                      v === 'CREATE_INDEX'
                        ? 'violet'
                        : v === 'CREATE_SEQUENCE'
                          ? 'green'
                          : v === 'COMMENT'
                            ? 'neutral'
                            : 'blue'
                    }
                    mono
                  >
                    {v}
                  </StatusPill>
                ),
              },
              {
                title: '目标对象',
                dataIndex: 'targetTable',
                width: 152,
                ellipsis: true,
                render: (v?: string) => (
                  <span className="code-inline" title={v}>
                    {v || '-'}
                  </span>
                ),
              },
              {
                title: '状态',
                dataIndex: 'status',
                width: 82,
                render: (st: string) => (
                  <StatusPill tone={st === 'SUCCESS' ? 'green' : 'red'} dot>
                    {st === 'SUCCESS' ? '成功' : '失败'}
                  </StatusPill>
                ),
              },
              {
                title: 'DDL 语句 / 报错',
                dataIndex: 'ddlSql',
                width: 270,
                ellipsis: true,
                render: (v: string, r: MigDdlHistory) => (
                  <span className="mono" style={{ fontSize: 'var(--fs-xs)' }} title={r.errorMsg || v}>
                    {r.errorMsg ? `[ERR] ${r.errorMsg}` : v}
                  </span>
                ),
              },
            ]}
          />
        </Space>
      ),
    },
  ];

  const handleConfirmDropAction = () => {
    if (!dropConfirmState || dropConfirmInput.trim() !== 'DROP') return;
    const action = dropConfirmState.onConfirm;
    setDropConfirmState(null);
    setDropConfirmInput('');
    action();
  };

  return (
    <>
      <Drawer
        title={
          <Space size={8} wrap>
            <Database size={16} strokeWidth={1.8} />
            <span>结构迁移（建表、默认值、二级索引与序列）</span>
            <StatusPill tone="neutral" mono>
              {project.sourceSchema} → {project.targetSchema}
            </StatusPill>
          </Space>
        }
        open={open}
        onClose={onClose}
        width="min(1120px, 94vw)"
        destroyOnHidden={false}
        extra={
          <Space size={8}>
            <Tooltip title="强制穿透 15 分钟缓存，立即从源库与目标库重新拉取最新表结构、默认值、索引与序列">
              <Button
                size="small"
                icon={<RefreshCw size={12} strokeWidth={1.8} />}
                loading={refreshingMeta}
                onClick={handleForceRefreshMetadata}
              >
                刷新表与序列
              </Button>
            </Tooltip>
            <Button size="small" onClick={onClose}>
              关闭
            </Button>
          </Space>
        }
      >
        <Tabs
          activeKey={activeTab}
          onChange={(k) => setActiveTab(k as 'preview' | 'result' | 'history')}
          items={tabItems}
        />
      </Drawer>

      <Modal
        open={Boolean(dropConfirmState)}
        centered
        destroyOnHidden
        width="min(580px, 92vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 190px)', overflowY: 'auto', paddingRight: 4 } }}
        title={
          <Space size={8} style={{ color: 'var(--status-red-text)' }}>
            <AlertTriangle size={16} strokeWidth={2} />
            <span>{dropConfirmState?.title}</span>
          </Space>
        }
        okText={dropConfirmState?.okText || '确认 DROP 并执行'}
        okButtonProps={{
          danger: true,
          disabled: dropConfirmInput.trim() !== 'DROP',
        }}
        cancelText="取消"
        onCancel={() => {
          setDropConfirmState(null);
          setDropConfirmInput('');
        }}
        onOk={handleConfirmDropAction}
      >
        {dropConfirmState && (
          <Space direction="vertical" style={{ width: '100%', marginTop: 8 }} size={12}>
            <Alert type="error" showIcon message={dropConfirmState.alertMessage} />
            {(dropConfirmState.seqTargets.length > 0 || dropConfirmState.tableTargets.length > 0) && (
              <div
                style={{
                  maxHeight: 180,
                  overflowY: 'auto',
                  border: '1px solid var(--border-default)',
                  borderRadius: 8,
                  padding: '8px 10px',
                  background: 'var(--bg-canvas)',
                }}
              >
                <Space size={6} wrap>
                  {dropConfirmState.seqTargets.map((s) => (
                    <StatusPill key={`seq-${s}`} tone="red" mono>
                      DROP SEQUENCE {project.targetSchema}.{s}
                    </StatusPill>
                  ))}
                  {dropConfirmState.tableTargets.map((t) => (
                    <StatusPill key={`tbl-${t}`} tone="red" mono>
                      DROP TABLE {project.targetSchema}.{t}
                    </StatusPill>
                  ))}
                </Space>
              </div>
            )}
            <div className="wo-drop-confirm-box">
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', marginBottom: 8 }}>
                为防止误删目标库已有数据，请输入大写确认词 <span className="code-inline">DROP</span> 以解锁执行按钮：
              </div>
              <Input
                className="mono"
                autoFocus
                placeholder="输入 DROP 后按回车或点击确认按钮"
                value={dropConfirmInput}
                status={
                  dropConfirmInput.length > 0 && dropConfirmInput.trim() !== 'DROP'
                    ? 'error'
                    : undefined
                }
                onChange={(e) => setDropConfirmInput(e.target.value)}
                onPressEnter={handleConfirmDropAction}
              />
            </div>
          </Space>
        )}
      </Modal>
    </>
  );
}
