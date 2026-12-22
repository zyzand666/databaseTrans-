import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Col,
  Input,
  Modal,
  Row,
  Segmented,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tabs,
  Tooltip,
  message,
  type TableProps,
} from 'antd';
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Copy,
  Download,
  FileSpreadsheet,
  FileText,
  Info,
  RefreshCw,
  Search,
  Sparkles,
  Upload as UploadIcon,
  XCircle,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  ExcelAiPromptKitResult,
  ExcelImportCommitResult,
  ExcelImportIssue,
  ExcelImportPreviewResult,
  ExcelMappingScenario,
  ExcelPreviewJobItem,
  JobImportConflictStrategy,
  MigProject,
  TableSummary,
} from '../../types/migrator';
import { copyTextToClipboard } from '../../utils/clipboard';
import { sanitizeDownloadFileName } from '../../utils/jobPortability';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import {
  buildTableSelectOptions,
  filterDualOption,
  renderDualOption,
} from '../ui/MetaSelectOptions';

interface Props {
  open: boolean;
  initialTab?: 'import' | 'template';
  project: MigProject;
  onClose: () => void;
  onImported: (result: ExcelImportCommitResult) => void;
}

const MAPPING_TONE: Record<string, PillTone> = {
  ONE_TO_ONE: 'neutral',
  N_TO_ONE: 'violet',
  ONE_TO_N: 'blue',
  M_TO_N: 'amber',
};

const SCENARIO_OPTIONS: Array<{ value: ExcelMappingScenario; label: string }> = [
  { value: 'AUTO', label: '自动推断（按所选表数量自动适配）' },
  { value: 'ONE_TO_ONE', label: '1:1 单表迁移（逐表对应）' },
  { value: 'N_TO_ONE_JOIN', label: 'N:1 多表合并（主副表 JOIN）' },
  { value: 'N_TO_ONE_UNION', label: 'N:1 多表合并（同构表 UNION）' },
  { value: 'ONE_TO_N', label: '1:N 一表拆分（条件分流 / 拆子表）' },
  { value: 'M_TO_N', label: 'M:N 多表合并并拆分' },
];

const SHEET_GUIDE_CARDS = [
  {
    index: 'Sheet 1',
    name: '任务概览',
    badge: '必填 · 1:1 起步',
    tone: 'blue' as PillTone,
    desc: '定义任务编码/名称、源模式 (SINGLE/JOIN/UNION/CUSTOM_SQL)、源主表、目标表、写策略与前置依赖。',
  },
  {
    index: 'Sheet 2',
    name: '字段映射明细',
    badge: '必填 · 1:1 起步',
    tone: 'green' as PillTone,
    desc: '逐列配置目标列、来源列、模式 (DIRECT/EXPR/DICT/CONST/SKIP)、清洗规则、默认值与超长策略。',
  },
  {
    index: 'Sheet 3',
    name: '多源表配置',
    badge: 'N:1 / M:N 选填',
    tone: 'violet' as PillTone,
    desc: '配置多表 JOIN 关联条件 (JOIN)、同构表纵向合并 (UNION_TABLE) 及各源表列对齐规则 (UNION_COL)。',
  },
  {
    index: 'Sheet 4',
    name: '高级规则与变量',
    badge: '1:N / M:N 选填',
    tone: 'amber' as PillTone,
    desc: '配置上下文共享变量 (CTX_VAR)、目标表条件分流与行炸裂 (TARGET_RULE) 及跨任务 ID 映射输出 (ID_MAP_OUT)。',
  },
  {
    index: 'Sheet 5',
    name: '字典码表',
    badge: '选填',
    tone: 'neutral' as PillTone,
    desc: '随任务附带码值对照分组，导入时自动补齐项目缺失的字典码表，无需重复手工录入。',
  },
  {
    index: 'Sheet 6',
    name: '填写说明与函数速查',
    badge: '只读参考',
    tone: 'neutral' as PillTone,
    desc: '内置全部字段枚举规范、Aviator 常用函数清单与高频踩坑提示，方便离线评审核对。',
  },
];

function formatMappingShort(mt?: string | null): string {
  if (!mt) return '-';
  return mt
    .replace('ONE_TO_ONE', '1:1')
    .replace('N_TO_ONE', 'N:1')
    .replace('ONE_TO_N', '1:N')
    .replace('M_TO_N', 'M:N');
}

function formatIssueLocation(issue: ExcelImportIssue): string {
  const parts: string[] = [];
  if (issue.sheet) parts.push(issue.sheet);
  if (typeof issue.row === 'number' && issue.row > 0) parts.push(`第 ${issue.row} 行`);
  if (issue.column) parts.push(`列 ${issue.column}`);
  return parts.join(' · ') || '全局';
}

function issueTone(severity: ExcelImportIssue['severity']): PillTone {
  if (severity === 'ERROR') return 'red';
  if (severity === 'WARN') return 'amber';
  return 'blue';
}

function issueLabel(severity: ExcelImportIssue['severity']): string {
  if (severity === 'ERROR') return '错误';
  if (severity === 'WARN') return '告警';
  return '提示';
}

const MAX_EXCEL_FILE_BYTES = 20 * 1024 * 1024;
const ISSUE_RENDER_LIMIT = 50;
const SELECT_POPUP_STYLES = { popup: { root: { minWidth: 360, maxWidth: 520 } } };

function estimatePromptStats(text: string): { chars: number; tokens: number } {
  if (!text) return { chars: 0, tokens: 0 };
  const chars = text.length;
  let cjk = 0;
  for (let i = 0; i < chars; i++) {
    const code = text.charCodeAt(i);
    if (code >= 0x4e00 && code <= 0x9fff) cjk++;
  }
  const other = chars - cjk;
  const tokens = Math.max(1, Math.round(cjk * 0.7 + other / 4));
  return { chars, tokens };
}

const PromptMarkdownPreview = React.memo(function PromptMarkdownPreview({
  content,
}: {
  content: string;
}) {
  return (
    <div className="terminal-box" style={{ maxHeight: 280, fontSize: 'var(--fs-xs)' }}>
      {content}
    </div>
  );
});

const ExpandedJobIssuesPanel = React.memo(function ExpandedJobIssuesPanel({
  autoFixes,
  issues,
}: {
  autoFixes?: string[];
  issues?: ExcelImportIssue[];
}) {
  const [showAllFixes, setShowAllFixes] = useState(false);
  const [showAllIssues, setShowAllIssues] = useState(false);
  const safeFixes = Array.isArray(autoFixes) ? autoFixes : [];
  const safeIssues = Array.isArray(issues) ? issues : [];
  const visibleFixes = showAllFixes ? safeFixes : safeFixes.slice(0, ISSUE_RENDER_LIMIT);
  const visibleIssues = showAllIssues ? safeIssues : safeIssues.slice(0, ISSUE_RENDER_LIMIT);

  return (
    <div
      style={{
        padding: '8px 12px',
        borderRadius: 8,
        background: 'var(--bg-canvas)',
        border: '1px solid var(--border-default)',
        display: 'flex',
        flexDirection: 'column',
        gap: 8,
      }}
    >
      {safeFixes.length > 0 && (
        <div>
          <div
            style={{
              fontSize: 'var(--fs-xs)',
              fontWeight: 600,
              color: 'var(--accent-blue-text)',
              marginBottom: 4,
              display: 'flex',
              alignItems: 'center',
              gap: 5,
            }}
          >
            <CheckCircle2 size={13} strokeWidth={2} />
            <span>
              系统已自动修正 (<span className="mono">{safeFixes.length}</span>)
            </span>
          </div>
          <div
            style={{
              display: 'flex',
              flexDirection: 'column',
              gap: 3,
              maxHeight: 180,
              overflowY: 'auto',
              paddingRight: 4,
            }}
          >
            {visibleFixes.map((fix, idx) => (
              <div
                key={idx}
                style={{
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-secondary)',
                  paddingLeft: 18,
                }}
              >
                • {fix}
              </div>
            ))}
          </div>
          {safeFixes.length > ISSUE_RENDER_LIMIT && (
            <div style={{ marginTop: 4, paddingLeft: 18, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              {showAllFixes ? (
                <>
                  已展示全部 <span className="mono">{safeFixes.length}</span> 条 ·{' '}
                </>
              ) : (
                <>
                  仅展示前 <span className="mono">{ISSUE_RENDER_LIMIT}</span> 条，共{' '}
                  <span className="mono">{safeFixes.length}</span> 条 ·{' '}
                </>
              )}
              <Button
                type="link"
                size="small"
                style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                onClick={() => setShowAllFixes((v) => !v)}
              >
                {showAllFixes ? '收起' : '点击展开全部'}
              </Button>
            </div>
          )}
        </div>
      )}

      {safeIssues.length > 0 && (
        <div>
          <div
            style={{
              fontSize: 'var(--fs-xs)',
              fontWeight: 600,
              color: 'var(--text-primary)',
              marginBottom: 4,
              display: 'flex',
              alignItems: 'center',
              gap: 5,
            }}
          >
            <AlertTriangle size={13} strokeWidth={2} color="var(--status-amber-text)" />
            <span>
              体检明细 (<span className="mono">{safeIssues.length}</span>)
            </span>
          </div>
          <div
            style={{
              display: 'flex',
              flexDirection: 'column',
              gap: 5,
              maxHeight: 240,
              overflowY: 'auto',
              paddingRight: 4,
            }}
          >
            {visibleIssues.map((issue, idx) => (
              <div
                key={idx}
                style={{
                  display: 'flex',
                  alignItems: 'baseline',
                  gap: 8,
                  flexWrap: 'wrap',
                  fontSize: 'var(--fs-xs)',
                  padding: '4px 8px',
                  borderRadius: 6,
                  background: 'var(--bg-surface)',
                  border: '1px solid var(--border-muted)',
                }}
              >
                <StatusPill tone={issueTone(issue.severity)} style={{ padding: '0 6px' }}>
                  {issueLabel(issue.severity)}
                </StatusPill>
                <span className="mono" style={{ color: 'var(--text-muted)', fontWeight: 550 }}>
                  {formatIssueLocation(issue)}
                </span>
                <span style={{ color: 'var(--text-primary)' }}>{issue.message}</span>
              </div>
            ))}
          </div>
          {safeIssues.length > ISSUE_RENDER_LIMIT && (
            <div style={{ marginTop: 6, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              {showAllIssues ? (
                <>
                  已展示全部 <span className="mono">{safeIssues.length}</span> 条 ·{' '}
                </>
              ) : (
                <>
                  仅展示前 <span className="mono">{ISSUE_RENDER_LIMIT}</span> 条，共{' '}
                  <span className="mono">{safeIssues.length}</span> 条 ·{' '}
                </>
              )}
              <Button
                type="link"
                size="small"
                style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                onClick={() => setShowAllIssues((v) => !v)}
              >
                {showAllIssues ? '收起' : '点击展开全部'}
              </Button>
            </div>
          )}
        </div>
      )}
    </div>
  );
});

function isAbortLikeError(err: unknown): boolean {
  if (!err || typeof err !== 'object') return false;
  const e = err as { name?: string; code?: string };
  return e.name === 'AbortError' || e.name === 'CanceledError' || e.code === 'ERR_CANCELED';
}

function downloadMarkdownFile(content: string, fileName: string): void {
  const safeName = fileName.endsWith('.md') ? fileName : `${fileName}.md`;
  const blob = new Blob([content], { type: 'text/markdown;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = safeName;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export default function ExcelMappingModal({
  open,
  initialTab = 'import',
  project,
  onClose,
  onImported,
}: Props) {
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const [activeTab, setActiveTab] = useState<'import' | 'template'>(initialTab);

  // Tab 1: Excel preview & commit state
  const [dragActive, setDragActive] = useState(false);
  const [previewing, setPreviewing] = useState(false);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const [preview, setPreview] = useState<ExcelImportPreviewResult | null>(null);
  const [selectedIndices, setSelectedIndices] = useState<number[]>([]);
  const [expandedRowKeys, setExpandedRowKeys] = useState<React.Key[]>([]);
  const [keyword, setKeyword] = useState('');
  const [debouncedKeyword, setDebouncedKeyword] = useState('');
  const [showAllGlobalIssues, setShowAllGlobalIssues] = useState(false);
  const [conflictStrategy, setConflictStrategy] = useState<JobImportConflictStrategy>('RENAME');
  const [allowDraftOnError, setAllowDraftOnError] = useState(true);
  const [importDicts, setImportDicts] = useState(true);
  const [committing, setCommitting] = useState(false);

  // Tab 2: Template download & AI prompt kit state
  const [downloadingTpl, setDownloadingTpl] = useState<'samples' | 'blank' | null>(null);
  const [tablesAttempted, setTablesAttempted] = useState(false);
  const [loadingSourceTables, setLoadingSourceTables] = useState(false);
  const [loadingTargetTables, setLoadingTargetTables] = useState(false);
  const [sourceTablesError, setSourceTablesError] = useState<string | null>(null);
  const [targetTablesError, setTargetTablesError] = useState<string | null>(null);
  const [sourceTableList, setSourceTableList] = useState<TableSummary[]>([]);
  const [targetTableList, setTargetTableList] = useState<TableSummary[]>([]);
  const [selectedSourceTables, setSelectedSourceTables] = useState<string[]>([]);
  const [selectedTargetTables, setSelectedTargetTables] = useState<string[]>([]);
  const [mappingScenario, setMappingScenario] = useState<ExcelMappingScenario>('AUTO');
  const [includeDictsInPrompt, setIncludeDictsInPrompt] = useState(true);
  const [extraNotes, setExtraNotes] = useState('');
  const [generatingPrompt, setGeneratingPrompt] = useState(false);
  const [promptKit, setPromptKit] = useState<ExcelAiPromptKitResult | null>(null);
  const [promptViewMode, setPromptViewMode] = useState<'prompt' | 'schema'>('prompt');
  const [copiedPrompt, setCopiedPrompt] = useState(false);

  // Lifecycle, cancellation & async race guards
  const mountedRef = useRef(true);
  const openRef = useRef(open);
  openRef.current = open;
  const allowDraftOnErrorRef = useRef(allowDraftOnError);
  allowDraftOnErrorRef.current = allowDraftOnError;
  const uploadSeqRef = useRef(0);
  const promptSeqRef = useRef(0);
  const tablesSeqRef = useRef(0);
  const tablesAbortRef = useRef<AbortController | null>(null);
  const copiedTimerRef = useRef<number | null>(null);

  const loadingTables = loadingSourceTables || loadingTargetTables;

  const resetImportState = useCallback(() => {
    setDragActive(false);
    setPreviewing(false);
    setPreviewError(null);
    setPreview(null);
    setSelectedIndices([]);
    setExpandedRowKeys([]);
    setKeyword('');
    setDebouncedKeyword('');
    setShowAllGlobalIssues(false);
    setConflictStrategy('RENAME');
    setAllowDraftOnError(true);
    setImportDicts(true);
  }, []);

  useEffect(() => {
    const timer = window.setTimeout(() => {
      setDebouncedKeyword(keyword);
    }, 250);
    return () => window.clearTimeout(timer);
  }, [keyword]);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      tablesAbortRef.current?.abort();
      tablesAbortRef.current = null;
      if (copiedTimerRef.current !== null) {
        window.clearTimeout(copiedTimerRef.current);
        copiedTimerRef.current = null;
      }
    };
  }, []);

  useEffect(() => {
    if (open) {
      setActiveTab(initialTab);
    } else {
      // Abort in-flight table fetches and invalidate pending async responses when modal closes
      const hadInFlightTables = tablesAbortRef.current !== null;
      tablesAbortRef.current?.abort();
      tablesAbortRef.current = null;
      if (hadInFlightTables) {
        setTablesAttempted(false);
      }
      uploadSeqRef.current += 1;
      promptSeqRef.current += 1;
      tablesSeqRef.current += 1;
      setLoadingSourceTables(false);
      setLoadingTargetTables(false);
      setPreviewing(false);
      setGeneratingPrompt(false);
      resetImportState();
      if (copiedTimerRef.current !== null) {
        window.clearTimeout(copiedTimerRef.current);
        copiedTimerRef.current = null;
      }
      setCopiedPrompt(false);
    }
  }, [open, initialTab, resetImportState]);

  // Reset per-project import & prompt state when switching project
  useEffect(() => {
    tablesAbortRef.current?.abort();
    tablesAbortRef.current = null;
    uploadSeqRef.current += 1;
    promptSeqRef.current += 1;
    tablesSeqRef.current += 1;
    resetImportState();
    setTablesAttempted(false);
    setLoadingSourceTables(false);
    setLoadingTargetTables(false);
    setSourceTablesError(null);
    setTargetTablesError(null);
    setSourceTableList([]);
    setTargetTableList([]);
    setSelectedSourceTables([]);
    setSelectedTargetTables([]);
    setMappingScenario('AUTO');
    setIncludeDictsInPrompt(true);
    setExtraNotes('');
    setGeneratingPrompt(false);
    setPromptKit(null);
    setPromptViewMode('prompt');
    if (copiedTimerRef.current !== null) {
      window.clearTimeout(copiedTimerRef.current);
      copiedTimerRef.current = null;
    }
    setCopiedPrompt(false);
  }, [project.id, resetImportState]);

  // Lazy load source & target tables independently when Tab 2 is active (healthy side populates immediately)
  const loadProjectTables = async (refresh = false) => {
    tablesAbortRef.current?.abort();
    const ctrl = new AbortController();
    tablesAbortRef.current = ctrl;
    const seq = ++tablesSeqRef.current;
    let aborted = false;

    setTablesAttempted(true);
    setSourceTablesError(null);
    setTargetTablesError(null);

    const hasSource = Boolean(project.sourceDsId);
    const hasTarget = Boolean(project.targetDsId);
    setLoadingSourceTables(hasSource);
    setLoadingTargetTables(hasTarget);

    const isActive = () =>
      mountedRef.current && openRef.current && seq === tablesSeqRef.current && !ctrl.signal.aborted;

    const srcPromise = hasSource
      ? api
          .listTables(project.sourceDsId, project.sourceSchema, refresh, ctrl.signal)
          .then((list) => {
            if (!isActive()) return;
            setSourceTableList(Array.isArray(list) ? list : []);
            setSourceTablesError(null);
          })
          .catch((e: unknown) => {
            if (isAbortLikeError(e) || ctrl.signal.aborted) {
              aborted = true;
              return;
            }
            if (!isActive()) return;
            setSourceTablesError(e instanceof Error ? e.message : '加载老库源表清单失败');
          })
          .finally(() => {
            if (mountedRef.current && seq === tablesSeqRef.current) {
              setLoadingSourceTables(false);
            }
          })
      : Promise.resolve();

    const tgtPromise = hasTarget
      ? api
          .listTables(project.targetDsId, project.targetSchema, refresh, ctrl.signal)
          .then((list) => {
            if (!isActive()) return;
            setTargetTableList(Array.isArray(list) ? list : []);
            setTargetTablesError(null);
          })
          .catch((e: unknown) => {
            if (isAbortLikeError(e) || ctrl.signal.aborted) {
              aborted = true;
              return;
            }
            if (!isActive()) return;
            setTargetTablesError(e instanceof Error ? e.message : '加载新库目标表清单失败');
          })
          .finally(() => {
            if (mountedRef.current && seq === tablesSeqRef.current) {
              setLoadingTargetTables(false);
            }
          })
      : Promise.resolve();

    await Promise.allSettled([srcPromise, tgtPromise]);
    if (tablesAbortRef.current === ctrl) {
      tablesAbortRef.current = null;
    }
    if (mountedRef.current && (aborted || ctrl.signal.aborted) && seq === tablesSeqRef.current) {
      setTablesAttempted(false);
    }
  };

  useEffect(() => {
    if (open && activeTab === 'template' && !tablesAttempted) {
      void loadProjectTables(false);
    }
  }, [open, activeTab, tablesAttempted]);

  const sourceTableOptions = useMemo(
    () => buildTableSelectOptions(sourceTableList),
    [sourceTableList]
  );
  const targetTableOptions = useMemo(
    () => buildTableSelectOptions(targetTableList),
    [targetTableList]
  );

  const handleClose = () => {
    if (committing || previewing) return;
    resetImportState();
    onClose();
  };

  const handleUploadFile = async (file: File) => {
    if (committing) return;
    const lowerName = (file.name || '').toLowerCase();
    if (!lowerName.endsWith('.xlsx')) {
      setPreview(null);
      setSelectedIndices([]);
      setPreviewError('请上传标准 .xlsx 格式的 Excel 映射文件（不支持旧版 .xls、.xlsm 或 CSV）');
      return;
    }
    if (file.size > MAX_EXCEL_FILE_BYTES) {
      setPreview(null);
      setSelectedIndices([]);
      setPreviewError(
        `文件体积超过 20 MB 限制（当前 ${(file.size / (1024 * 1024)).toFixed(1)} MB），请拆分后重新上传`
      );
      return;
    }
    const seq = ++uploadSeqRef.current;
    setPreviewError(null);
    setShowAllGlobalIssues(false);
    setPreviewing(true);
    try {
      const res = await api.previewExcelMappingImport(project.id, file);
      if (!mountedRef.current || !openRef.current || seq !== uploadSeqRef.current) return;
      setPreview(res);
      const jobs = Array.isArray(res.jobs) ? res.jobs : [];
      const defaultSelected = allowDraftOnErrorRef.current
        ? jobs.map((j) => j.index)
        : jobs.filter((j) => j.status !== 'ERROR').map((j) => j.index);
      setSelectedIndices(defaultSelected);
      const autoExpandKeys = jobs
        .filter((j) => j.status === 'ERROR' || (j.issues && j.issues.length > 0))
        .slice(0, 5)
        .map((j) => j.index);
      setExpandedRowKeys(autoExpandKeys);
      setImportDicts((res.parsedDictCount || 0) > 0);
      setKeyword('');
      setDebouncedKeyword('');
    } catch (e: unknown) {
      if (!mountedRef.current || !openRef.current || seq !== uploadSeqRef.current) return;
      setPreview(null);
      setSelectedIndices([]);
      setExpandedRowKeys([]);
      setPreviewError(e instanceof Error ? e.message : '解析 Excel 映射文件失败，请检查模板结构');
    } finally {
      if (mountedRef.current && seq === uploadSeqRef.current) {
        setPreviewing(false);
      }
    }
  };

  const previewJobs = useMemo(
    () => (Array.isArray(preview?.jobs) ? preview.jobs : []),
    [preview]
  );

  const globalIssues = useMemo(
    () => (Array.isArray(preview?.globalIssues) ? preview.globalIssues : []),
    [preview]
  );

  const handleToggleAllowDraft = (checked: boolean) => {
    if (committing) return;
    setAllowDraftOnError(checked);
    if (!preview) return;
    if (!checked) {
      const errorIndexSet = new Set(
        previewJobs.filter((j) => j.status === 'ERROR').map((j) => j.index)
      );
      setSelectedIndices((prev) => prev.filter((idx) => !errorIndexSet.has(idx)));
    }
  };

  const filteredJobs = useMemo(() => {
    if (previewJobs.length === 0) return [];
    const q = debouncedKeyword.trim().toLowerCase();
    if (!q) return previewJobs;
    return previewJobs.filter((j) => {
      const hay = [
        j.jobName,
        j.jobCode,
        j.sourceSummary,
        j.sourceMode,
        ...(j.targetTables || []),
      ]
        .join(' ')
        .toLowerCase();
      return hay.includes(q);
    });
  }, [previewJobs, debouncedKeyword]);

  const effectiveSelectedJobs = useMemo(() => {
    if (previewJobs.length === 0) return [];
    const selSet = new Set(selectedIndices);
    return previewJobs.filter((j) => {
      if (!selSet.has(j.index)) return false;
      if (!allowDraftOnError && j.status === 'ERROR') return false;
      return true;
    });
  }, [previewJobs, selectedIndices, allowDraftOnError]);

  const selectedConflictCount = useMemo(
    () => effectiveSelectedJobs.filter((j) => j.conflict).length,
    [effectiveSelectedJobs]
  );

  const selectedDraftCount = useMemo(
    () => (allowDraftOnError ? effectiveSelectedJobs.filter((j) => j.status === 'ERROR').length : 0),
    [effectiveSelectedJobs, allowDraftOnError]
  );

  const handleCommitImport = async () => {
    if (!preview || effectiveSelectedJobs.length === 0) return;
    setCommitting(true);
    try {
      const shouldImportDicts = importDicts && (preview.parsedDictCount || 0) > 0;
      const res = await api.commitExcelMappingImport(project.id, {
        jobs: effectiveSelectedJobs.map((j) => ({
          jobCode: j.jobCode,
          jobName: j.jobName,
          dependsOn: j.dependsOn || [],
          dsl: j.dsl,
          hasErrors: j.status === 'ERROR',
        })),
        dicts: shouldImportDicts ? preview.dicts || [] : [],
        conflictStrategy,
        importDicts: shouldImportDicts,
        allowDraftOnError,
      });

      const createdCount = res.createdCount || 0;
      const overwrittenCount = res.overwrittenCount || 0;
      const draftCount = res.draftCount || 0;
      const skippedCount = res.skippedCount || 0;
      const importedDictsCount = res.importedDictsCount || 0;
      const failedCount = res.failedCount || 0;
      const persistedCount = createdCount + overwrittenCount + draftCount + importedDictsCount;

      const parts: string[] = [];
      if (createdCount > 0) parts.push(`新建 ${createdCount} 个`);
      if (overwrittenCount > 0) parts.push(`覆盖 ${overwrittenCount} 个`);
      if (draftCount > 0) parts.push(`停用草稿 ${draftCount} 个`);
      if (skippedCount > 0) parts.push(`跳过 ${skippedCount} 个`);
      if (importedDictsCount > 0) parts.push(`补齐字典 ${importedDictsCount} 组`);
      if (failedCount > 0) parts.push(`失败 ${failedCount} 个`);
      const summary = parts.length > 0 ? parts.join('，') : '无任务变更';

      if (res.errors && res.errors.length > 0) {
        Modal.warning({
          title:
            persistedCount === 0
              ? '本次导入未写入任何任务（全部失败或被安全拦截）'
              : 'Excel 映射导入完成（部分条目存在异常）',
          width: 560,
          content: (
            <div style={{ marginTop: 8 }}>
              <div style={{ marginBottom: 8, color: 'var(--text-secondary)' }}>{summary}</div>
              <div
                className="mono"
                style={{
                  maxHeight: 200,
                  overflowY: 'auto',
                  padding: '8px 10px',
                  borderRadius: 6,
                  background: 'var(--status-red-soft)',
                  border: '1px solid var(--status-red-border)',
                  color: 'var(--status-red-text)',
                  fontSize: 'var(--fs-xs)',
                  lineHeight: 1.6,
                }}
              >
                {res.errors.map((err, idx) => (
                  <div key={idx}>• {err}</div>
                ))}
              </div>
            </div>
          ),
        });
      } else if (persistedCount === 0) {
        if (failedCount > 0) {
          message.warning(`本次导入未写入任何任务（全部失败或被安全拦截）：${summary}`);
        } else if (skippedCount > 0) {
          message.info(
            `本次导入未写入新任务（已选任务均因重名冲突被跳过：${summary}），可调整冲突策略或勾选后重新提交`
          );
        } else {
          message.info(`本次导入未产生任务变更：${summary}`);
        }
      } else if (failedCount > 0) {
        message.warning(`Excel 映射导入完成：${summary}`);
      } else if (createdCount + overwrittenCount > 0) {
        message.success(`Excel 映射导入完成：${summary}`);
      } else if (draftCount > 0) {
        message.warning(`Excel 映射导入完成：${summary}（请在映射编辑器修复后启用）`);
      } else {
        message.info(`Excel 映射导入完成：${summary}`);
      }

      if (persistedCount > 0) {
        resetImportState();
        onImported(res);
        onClose();
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '提交 Excel 映射导入失败');
    } finally {
      setCommitting(false);
    }
  };

  const handleDownloadTemplate = async (includeSamples: boolean) => {
    setDownloadingTpl(includeSamples ? 'samples' : 'blank');
    try {
      const fileName = await api.downloadExcelMappingTemplate(project.id, includeSamples);
      message.success(`已下载模板文件：${fileName}`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '下载 Excel 模板失败');
    } finally {
      setDownloadingTpl(null);
    }
  };

  const handleGeneratePromptKit = async () => {
    if (selectedSourceTables.length === 0 && selectedTargetTables.length === 0) {
      message.warning('请至少选择 1 张老库源表或新库目标表');
      return;
    }
    const seq = ++promptSeqRef.current;
    setGeneratingPrompt(true);
    setCopiedPrompt(false);
    try {
      const res = await api.generateExcelAiPromptKit(project.id, {
        sourceTables: selectedSourceTables,
        targetTables: selectedTargetTables,
        mappingScenario,
        includeDicts: includeDictsInPrompt,
        extraNotes: extraNotes.trim() || undefined,
      });
      if (!mountedRef.current || !openRef.current || seq !== promptSeqRef.current) return;
      setPromptKit(res);
      setPromptViewMode('prompt');
      message.success(
        `已生成外网 AI 专用 Prompt（${res.sourceTableCount} 张源表 / ${res.targetTableCount} 张目标表${
          res.dictCount > 0 ? ` / ${res.dictCount} 组字典` : ''
        }）`
      );
    } catch (e: unknown) {
      if (!mountedRef.current || !openRef.current || seq !== promptSeqRef.current) return;
      message.error(e instanceof Error ? e.message : '生成外网 AI Prompt 失败');
    } finally {
      if (mountedRef.current && seq === promptSeqRef.current) {
        setGeneratingPrompt(false);
      }
    }
  };

  const handleCopyPrompt = async () => {
    if (!promptKit) return;
    const isSchemaMode = promptViewMode === 'schema';
    const text = isSchemaMode
      ? promptKit.schemaSummaryMarkdown || promptKit.promptMarkdown
      : promptKit.promptMarkdown;
    const ok = await copyTextToClipboard(text);
    if (ok) {
      setCopiedPrompt(true);
      message.success(isSchemaMode ? '已复制脱敏表结构摘要到剪贴板' : '已复制完整 AI Prompt 到剪贴板');
      if (copiedTimerRef.current !== null) {
        window.clearTimeout(copiedTimerRef.current);
      }
      copiedTimerRef.current = window.setTimeout(() => {
        copiedTimerRef.current = null;
        if (mountedRef.current) setCopiedPrompt(false);
      }, 2000);
    } else {
      message.error('复制失败，请手动选中文本框内容复制');
    }
  };

  const handleDownloadPromptMd = () => {
    if (!promptKit) return;
    const isSchemaMode = promptViewMode === 'schema';
    const rawBase =
      promptKit.suggestedFileName?.replace(/\.md$/i, '') || `${project.name || 'project'}_ai_prompt`;
    const base = sanitizeDownloadFileName(
      isSchemaMode ? `schema_summary_${rawBase.replace(/^ai_mapping_prompt_/i, '')}` : rawBase
    );
    const content = isSchemaMode
      ? promptKit.schemaSummaryMarkdown || promptKit.promptMarkdown
      : promptKit.promptMarkdown;
    downloadMarkdownFile(content, `${base}.md`);
    message.success(`已下载 ${base}.md`);
  };

  const activePromptText = useMemo(() => {
    if (!promptKit) return '';
    return promptViewMode === 'schema'
      ? promptKit.schemaSummaryMarkdown || promptKit.promptMarkdown
      : promptKit.promptMarkdown;
  }, [promptKit, promptViewMode]);

  const promptStats = useMemo(() => estimatePromptStats(activePromptText), [activePromptText]);

  const previewRowSelection = useMemo<TableProps<ExcelPreviewJobItem>['rowSelection']>(
    () => ({
      preserveSelectedRowKeys: true,
      selectedRowKeys: selectedIndices,
      onChange: (keys) => {
        if (committing) return;
        setSelectedIndices(keys.map((k) => Number(k)));
      },
      getCheckboxProps: (r) => ({
        disabled: committing || (!allowDraftOnError && r.status === 'ERROR'),
      }),
    }),
    [selectedIndices, allowDraftOnError, committing]
  );

  const previewExpandable = useMemo<TableProps<ExcelPreviewJobItem>['expandable']>(
    () => ({
      expandedRowKeys,
      onExpandedRowsChange: (keys) => setExpandedRowKeys([...keys]),
      rowExpandable: (r) =>
        (Array.isArray(r.autoFixes) && r.autoFixes.length > 0) ||
        (Array.isArray(r.issues) && r.issues.length > 0),
      expandedRowRender: (r) => (
        <ExpandedJobIssuesPanel autoFixes={r.autoFixes} issues={r.issues} />
      ),
    }),
    [expandedRowKeys]
  );

  const previewColumns = useMemo<TableProps<ExcelPreviewJobItem>['columns']>(
    () => [
      {
        title: '任务名称 / 编号',
        dataIndex: 'jobName',
        width: 176,
        render: (_: unknown, r) => (
          <div style={{ minWidth: 0 }}>
            <div
              title={r.jobName}
              style={{
                fontWeight: 600,
                color: 'var(--text-primary)',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
            >
              {r.jobName}
            </div>
            <div
              className="mono"
              style={{
                fontSize: 'var(--fs-xs)',
                color: 'var(--text-muted)',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
            >
              {r.jobCode || '（自动生成编号）'}
            </div>
          </div>
        ),
      },
      {
        title: '映射模式',
        dataIndex: 'mappingType',
        width: 100,
        render: (mt: string, r) => (
          <Space size={4} wrap>
            <StatusPill tone={MAPPING_TONE[mt] || 'neutral'} mono>
              {formatMappingShort(mt)}
            </StatusPill>
            {r.sourceMode && (
              <span
                className="mono"
                style={{
                  fontSize: 'var(--fs-2xs)',
                  color: 'var(--text-muted)',
                  whiteSpace: 'nowrap',
                }}
              >
                {r.sourceMode}
              </span>
            )}
          </Space>
        ),
      },
      {
        title: '来源 → 目标',
        key: 'sourceTarget',
        width: 196,
        render: (_: unknown, r) => {
          const sourceText = r.sourceSummary || '-';
          const targetText = (r.targetTables || []).join(', ') || '-';
          return (
            <Tooltip title={`${sourceText} → ${targetText}`}>
              <div style={{ fontSize: 'var(--fs-xs)', lineHeight: 1.45, minWidth: 0 }}>
                <div
                  className="mono"
                  style={{
                    color: 'var(--text-primary)',
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                  }}
                >
                  {sourceText}
                </div>
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    gap: 4,
                    minWidth: 0,
                  }}
                >
                  <span style={{ color: 'var(--text-subtle)', flexShrink: 0 }}>→</span>
                  <span
                    className="mono"
                    style={{
                      color: 'var(--status-green-text)',
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                    }}
                  >
                    {targetText}
                  </span>
                </div>
              </div>
            </Tooltip>
          );
        },
      },
      {
        title: '字段 / 变量',
        key: 'counts',
        width: 124,
        render: (_: unknown, r) => (
          <div className="mono" style={{ fontSize: 'var(--fs-xs)', lineHeight: 1.5 }}>
            <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: '0 4px' }}>
              <span style={{ color: 'var(--text-primary)', fontWeight: 550, whiteSpace: 'nowrap' }}>
                {r.fieldCount} 字段
              </span>
              {r.skippedFieldCount > 0 && (
                <span style={{ color: 'var(--text-muted)', fontWeight: 400, whiteSpace: 'nowrap' }}>
                  / 跳过 {r.skippedFieldCount}
                </span>
              )}
            </div>
            {r.contextVarCount > 0 && (
              <div style={{ color: 'var(--status-violet-text)', whiteSpace: 'nowrap' }}>
                {r.contextVarCount} 变量
              </div>
            )}
          </div>
        ),
      },
      {
        title: '体检状态',
        key: 'status',
        width: 186,
        align: 'right',
        render: (_: unknown, r) => {
          const issueCount = Array.isArray(r.issues) ? r.issues.length : 0;
          const isPureConflictWarning = r.status === 'WARNING' && issueCount === 0 && Boolean(r.conflict);
          return (
            <Space size={4} wrap style={{ justifyContent: 'flex-end' }}>
              {r.status === 'READY' && (
                <StatusPill tone="green" dot>
                  就绪
                </StatusPill>
              )}
              {r.status === 'WARNING' && issueCount > 0 && (
                <StatusPill tone="amber" dot>
                  含提醒 (<span className="mono">{issueCount}</span>)
                </StatusPill>
              )}
              {r.status === 'WARNING' && issueCount === 0 && !r.conflict && (
                <StatusPill tone="amber" dot>
                  待确认
                </StatusPill>
              )}
              {r.status === 'ERROR' && (
                <StatusPill tone="red" dot>
                  {allowDraftOnError ? '含错误(将存停用草稿)' : '含错误(不可启用)'}
                </StatusPill>
              )}
              {r.conflict && (
                <Tooltip title={r.conflictReason || '本批次已存在同名或同编码任务'}>
                  <span>
                    <StatusPill tone="amber" dot={isPureConflictWarning}>
                      已有重名
                    </StatusPill>
                  </span>
                </Tooltip>
              )}
            </Space>
          );
        },
      },
    ],
    [allowDraftOnError]
  );

  const visibleGlobalIssues = showAllGlobalIssues
    ? globalIssues
    : globalIssues.slice(0, ISSUE_RENDER_LIMIT);

  const bothTablesFailed = Boolean(sourceTablesError && targetTablesError);

  const renderImportTab = () => (
    <Space direction="vertical" size={14} style={{ width: '100%' }}>
      <input
        ref={fileInputRef}
        type="file"
        accept=".xlsx,application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        style={{ display: 'none' }}
        onChange={(e) => {
          const f = e.target.files?.[0];
          if (f) void handleUploadFile(f);
          e.target.value = '';
        }}
      />

      {previewing ? (
        <div
          style={{
            padding: '52px 24px',
            borderRadius: 10,
            border: '1px solid var(--border-default)',
            background: 'var(--bg-canvas)',
            textAlign: 'center',
          }}
        >
          <Spin size="default" />
          <div style={{ marginTop: 12, fontSize: 'var(--fs-sm)', fontWeight: 550, color: 'var(--text-primary)' }}>
            正在解析 Excel 映射工作簿并执行字段体检...
          </div>
          <div style={{ marginTop: 4, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
            将自动识别 1:1 / N:1 / 1:N / M:N 规则、校正表名大小写并核验源目标列是否存在
          </div>
        </div>
      ) : !preview ? (
        <div
          role="button"
          tabIndex={0}
          onClick={() => fileInputRef.current?.click()}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault();
              fileInputRef.current?.click();
            }
          }}
          onDragOver={(e) => {
            e.preventDefault();
            setDragActive(true);
          }}
          onDragLeave={() => setDragActive(false)}
          onDrop={(e) => {
            e.preventDefault();
            setDragActive(false);
            const f = e.dataTransfer.files?.[0];
            if (f) void handleUploadFile(f);
          }}
          style={{
            padding: '40px 24px',
            borderRadius: 10,
            border: `1.5px dashed ${dragActive ? 'var(--brand-primary)' : 'var(--border-strong)'}`,
            background: dragActive ? 'var(--bg-subtle)' : 'var(--bg-canvas)',
            textAlign: 'center',
            cursor: 'pointer',
            transition: 'border-color 0.15s ease, background 0.15s ease',
          }}
        >
          <div
            style={{
              width: 44,
              height: 44,
              borderRadius: 10,
              background: 'var(--bg-surface)',
              border: '1px solid var(--border-default)',
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              marginBottom: 12,
              color: 'var(--text-primary)',
            }}
          >
            <FileSpreadsheet size={20} strokeWidth={1.75} />
          </div>
          <div style={{ fontSize: 'var(--fs-md)', fontWeight: 600, color: 'var(--text-primary)' }}>
            点击选择或拖拽 Excel 映射表 (.xlsx) 到此处
          </div>
          <div
            style={{
              fontSize: 'var(--fs-xs)',
              color: 'var(--text-muted)',
              marginTop: 6,
              lineHeight: 1.65,
            }}
          >
            支持平台导出的标准 Excel 或由外网 AI 按模板生成的 .xlsx 文件；上传后先做无损预检与问题定位，确认后再写入项目
          </div>
          <div style={{ marginTop: 14 }} onClick={(e) => e.stopPropagation()}>
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>还没有模板？</span>
            <Button
              type="link"
              size="small"
              style={{ padding: '0 4px', fontSize: 'var(--fs-xs)' }}
              onClick={() => setActiveTab('template')}
            >
              去「模板与 AI 提示词」下载标准模板
            </Button>
          </div>
        </div>
      ) : (
        <>
          {/* Parsed summary KPI bar */}
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              alignItems: 'center',
              gap: 10,
              flexWrap: 'wrap',
              padding: '10px 12px',
              borderRadius: 8,
              background: 'var(--bg-canvas)',
              border: '1px solid var(--border-default)',
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, minWidth: 0, flexWrap: 'wrap' }}>
              <FileSpreadsheet size={15} strokeWidth={1.9} color="var(--text-secondary)" />
              <span
                className="mono"
                title={preview.fileName}
                style={{
                  fontWeight: 600,
                  fontSize: 'var(--fs-sm)',
                  color: 'var(--text-primary)',
                  maxWidth: 240,
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                }}
              >
                {preview.fileName}
              </span>
              <StatusPill tone="blue" mono>
                识别任务 {preview.totalJobs}
              </StatusPill>
              <StatusPill tone="green" mono>
                就绪 {preview.readyJobs}
              </StatusPill>
              <StatusPill tone="amber" mono>
                告警 {preview.warningJobs}
              </StatusPill>
              <StatusPill tone={preview.errorJobs > 0 ? 'red' : 'neutral'} mono>
                待修 {preview.errorJobs}
              </StatusPill>
              {preview.parsedDictCount > 0 && (
                <StatusPill tone="violet" mono>
                  附带字典 {preview.parsedDictCount}
                </StatusPill>
              )}
            </div>
            <Button
              size="small"
              icon={<RefreshCw size={12} strokeWidth={1.9} />}
              disabled={committing || previewing}
              onClick={() => fileInputRef.current?.click()}
            >
              重新上传 .xlsx
            </Button>
          </div>

          {/* Global workbook issues */}
          {globalIssues.length > 0 && (
            <Alert
              type={globalIssues.some((i) => i.severity === 'ERROR') ? 'error' : 'warning'}
              showIcon
              style={{ borderRadius: 8 }}
              message={
                <span>
                  工作簿全局提示 (<span className="mono">{globalIssues.length}</span>)
                </span>
              }
              description={
                <div>
                  <div
                    style={{
                      display: 'flex',
                      flexDirection: 'column',
                      gap: 4,
                      marginTop: 4,
                      maxHeight: 200,
                      overflowY: 'auto',
                      paddingRight: 4,
                    }}
                  >
                    {visibleGlobalIssues.map((issue, idx) => (
                      <div
                        key={idx}
                        style={{
                          display: 'flex',
                          alignItems: 'center',
                          gap: 8,
                          flexWrap: 'wrap',
                          fontSize: 'var(--fs-xs)',
                        }}
                      >
                        <StatusPill tone={issueTone(issue.severity)}>{issueLabel(issue.severity)}</StatusPill>
                        <span className="mono" style={{ color: 'var(--text-muted)' }}>
                          [{formatIssueLocation(issue)}]
                        </span>
                        <span style={{ color: 'var(--text-primary)' }}>{issue.message}</span>
                      </div>
                    ))}
                  </div>
                  {globalIssues.length > ISSUE_RENDER_LIMIT && (
                    <div style={{ marginTop: 6, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                      {showAllGlobalIssues ? (
                        <>
                          已展示全部 <span className="mono">{globalIssues.length}</span> 条 ·{' '}
                        </>
                      ) : (
                        <>
                          仅展示前 <span className="mono">{ISSUE_RENDER_LIMIT}</span> 条，共{' '}
                          <span className="mono">{globalIssues.length}</span> 条 ·{' '}
                        </>
                      )}
                      <Button
                        type="link"
                        size="small"
                        style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                        onClick={() => setShowAllGlobalIssues((v) => !v)}
                      >
                        {showAllGlobalIssues ? '收起' : '点击展开全部'}
                      </Button>
                    </div>
                  )}
                </div>
              }
            />
          )}

          {/* Optional search filter */}
          {previewJobs.length > 5 && (
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
              <Input
                size="small"
                allowClear
                disabled={committing}
                style={{ width: 290 }}
                prefix={<Search size={13} color="var(--text-subtle)" />}
                placeholder="筛选任务名、编号、源表或目标表..."
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
              />
              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                点击行首展开图标可查看系统自动修正项与逐行校验定位
              </span>
            </div>
          )}

          {/* Parsed jobs preview table */}
          <Table<ExcelPreviewJobItem>
            size="small"
            rowKey="index"
            dataSource={filteredJobs}
            scroll={{ x: 840, y: 310 }}
            pagination={
              filteredJobs.length > 50
                ? { pageSize: 50, showSizeChanger: false, showTotal: (t) => `共 ${t} 条` }
                : false
            }
            rowSelection={previewRowSelection}
            expandable={previewExpandable}
            columns={previewColumns}
          />

          {/* Bottom import options bar (AntD 24-grid) */}
          <div
            style={{
              padding: '12px 14px',
              borderRadius: 8,
              background: 'var(--bg-surface)',
              border: '1px solid var(--border-default)',
            }}
          >
            <Row gutter={16} align="top">
              <Col span={preview.parsedDictCount > 0 ? 10 : 12}>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                  冲突策略
                </div>
                <Select<JobImportConflictStrategy>
                  size="small"
                  disabled={committing}
                  style={{ width: '100%' }}
                  value={conflictStrategy}
                  onChange={setConflictStrategy}
                  options={[
                    { value: 'RENAME', label: '自动重命名新建（默认，保留已有）' },
                    { value: 'OVERWRITE', label: '覆盖同名任务（自动留存历史快照）' },
                    { value: 'SKIP', label: '跳过已有同名/同编码任务' },
                  ]}
                />
              </Col>
              <Col span={preview.parsedDictCount > 0 ? 8 : 12}>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                  异常容错模式
                </div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 8, minHeight: 'var(--ctrl-h-sm)' }}>
                  <Switch
                    size="small"
                    disabled={committing}
                    checked={allowDraftOnError}
                    onChange={handleToggleAllowDraft}
                  />
                  <Tooltip title="开启后，含校验错误的任务也会导入为停用草稿 (enabled=0)，便于稍后在可视化映射编辑器中逐项微调">
                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                      含校验错误时存为停用草稿
                    </span>
                  </Tooltip>
                </div>
              </Col>
              {preview.parsedDictCount > 0 && (
                <Col span={6}>
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                    附带字典码表
                  </div>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, minHeight: 'var(--ctrl-h-sm)' }}>
                    <Switch
                      size="small"
                      disabled={committing}
                      checked={importDicts}
                      onChange={setImportDicts}
                    />
                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                      同步导入 <span className="mono">({preview.parsedDictCount} 组)</span>
                    </span>
                  </div>
                </Col>
              )}
            </Row>
          </div>

          {conflictStrategy === 'OVERWRITE' && selectedConflictCount > 0 && (
            <Alert
              type="warning"
              showIcon
              style={{ borderRadius: 8, fontSize: 'var(--fs-xs)' }}
              message={
                <span>
                  覆盖模式提示：当前有 <strong className="mono">{selectedConflictCount}</strong>{' '}
                  个已选任务将覆盖本批次中的同名/同编码任务；原有配置会自动留存为历史版本快照，随时可一键回滚。
                </span>
              }
            />
          )}
        </>
      )}

      {previewError && (
        <Alert
          type="error"
          showIcon
          icon={<XCircle size={15} strokeWidth={2} />}
          style={{ borderRadius: 8 }}
          message="解析 Excel 映射文件失败"
          description={previewError}
        />
      )}
    </Space>
  );

  const renderTemplateTab = () => (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      {/* Section 1: Standard Excel template download + 6-Sheet guide */}
      <div
        style={{
          padding: '14px 16px',
          borderRadius: 10,
          background: 'var(--bg-canvas)',
          border: '1px solid var(--border-default)',
        }}
      >
        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            gap: 12,
            flexWrap: 'wrap',
            marginBottom: 12,
          }}
        >
          <div>
            <div
              style={{
                fontSize: 'var(--fs-sm)',
                fontWeight: 650,
                color: 'var(--text-primary)',
                display: 'flex',
                alignItems: 'center',
                gap: 6,
              }}
            >
              <FileSpreadsheet size={15} strokeWidth={1.9} />
              <span>1. 标准 Excel 映射模板 (.xlsx)</span>
            </div>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
              内置 6 张标准化工作表（5 张数据表 + 1 张说明表；1:1 仅需填前 2 张，复杂 N:1/1:N/M:N 按需填写 Sheet 3~5），支持手工评审或外网 AI 自动填充后直接导入
            </div>
          </div>
          <Space size={8} wrap>
            <Button
              type="primary"
              size="small"
              icon={<Download size={13} strokeWidth={2} />}
              loading={downloadingTpl === 'samples'}
              disabled={downloadingTpl !== null && downloadingTpl !== 'samples'}
              onClick={() => void handleDownloadTemplate(true)}
            >
              下载标准模板（含 1:1 / N:1 / 1:N 示例）
            </Button>
            <Button
              size="small"
              icon={<Download size={13} strokeWidth={1.9} />}
              loading={downloadingTpl === 'blank'}
              disabled={downloadingTpl !== null && downloadingTpl !== 'blank'}
              onClick={() => void handleDownloadTemplate(false)}
            >
              下载空白标准模板
            </Button>
          </Space>
        </div>

        <Row gutter={[12, 12]}>
          {SHEET_GUIDE_CARDS.map((card) => (
            <Col span={8} key={card.index}>
              <div
                style={{
                  height: '100%',
                  padding: '10px 12px',
                  borderRadius: 8,
                  background: 'var(--bg-surface)',
                  border: '1px solid var(--border-default)',
                }}
              >
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 6,
                    marginBottom: 6,
                  }}
                >
                  <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                    {card.index}
                  </span>
                  <StatusPill tone={card.tone} style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
                    {card.badge}
                  </StatusPill>
                </div>
                <div
                  style={{
                    fontSize: 'var(--fs-xs)',
                    fontWeight: 600,
                    color: 'var(--text-primary)',
                    marginBottom: 4,
                  }}
                >
                  {card.name}
                </div>
                <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', lineHeight: 1.55 }}>
                  {card.desc}
                </div>
              </div>
            </Col>
          ))}
        </Row>
      </div>

      {/* Section 2: External AI Prompt & Desensitized Schema Generator */}
      <div
        style={{
          padding: '14px 16px',
          borderRadius: 10,
          background: 'var(--bg-surface)',
          border: '1px solid var(--border-default)',
        }}
      >
        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            gap: 10,
            marginBottom: 12,
          }}
        >
          <div>
            <div
              style={{
                fontSize: 'var(--fs-sm)',
                fontWeight: 650,
                color: 'var(--text-primary)',
                display: 'flex',
                alignItems: 'center',
                gap: 6,
              }}
            >
              <Sparkles size={15} strokeWidth={1.9} />
              <span>2. 外网 AI 提示词与脱敏表结构生成器</span>
            </div>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
              仅提取表名、列名、类型与中文注释（绝不含业务数据），一键生成可直接发给外网大模型的 Excel 映射 Prompt
            </div>
          </div>
          <Tooltip title="重新拉取老库/新库最新表清单">
            <Button
              size="small"
              icon={<RefreshCw size={12} strokeWidth={1.9} />}
              loading={loadingTables}
              onClick={() => void loadProjectTables(true)}
            >
              刷新表清单
            </Button>
          </Tooltip>
        </div>

        {(sourceTablesError || targetTablesError) && (
          <Alert
            type={bothTablesFailed ? 'error' : 'warning'}
            showIcon
            style={{ borderRadius: 8, marginBottom: 12, fontSize: 'var(--fs-xs)' }}
            message={
              bothTablesFailed
                ? '老库与新库数据源表清单均加载失败，请检查数据源连接配置后重试'
                : '部分数据源表清单加载失败（另一侧可正常选择与生成 Prompt）'
            }
            description={
              <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
                {sourceTablesError && (
                  <div>
                    <strong className="mono">老库源表 ({project.sourceSchema || '默认'}):</strong>{' '}
                    {sourceTablesError}
                  </div>
                )}
                {targetTablesError && (
                  <div>
                    <strong className="mono">新库目标表 ({project.targetSchema || '默认'}):</strong>{' '}
                    {targetTablesError}
                  </div>
                )}
              </div>
            }
            action={
              <Button
                size="small"
                loading={loadingTables}
                onClick={() => void loadProjectTables(true)}
              >
                重试加载
              </Button>
            }
          />
        )}

        <Row gutter={[16, 12]}>
          <Col span={12}>
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                fontWeight: 550,
                color: 'var(--text-secondary)',
                marginBottom: 4,
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
              }}
            >
              <span>老库源表</span>
              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                {project.sourceSchema || '默认 Schema'} ·{' '}
                {loadingSourceTables ? '加载中...' : `共 ${sourceTableList.length} 张`}
              </span>
            </div>
            <Select
              mode="multiple"
              allowClear
              showSearch
              popupMatchSelectWidth={false}
              styles={SELECT_POPUP_STYLES}
              loading={loadingSourceTables}
              style={{ width: '100%' }}
              maxTagCount="responsive"
              placeholder={
                sourceTablesError
                  ? '源库暂不可达，可仅选右侧目标表或点击重试'
                  : '选择需要参与映射的源表（支持搜表名/中文注释）'
              }
              value={selectedSourceTables}
              onChange={setSelectedSourceTables}
              options={sourceTableOptions}
              filterOption={filterDualOption}
              optionRender={renderDualOption}
            />
          </Col>

          <Col span={12}>
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                fontWeight: 550,
                color: 'var(--text-secondary)',
                marginBottom: 4,
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
              }}
            >
              <span>新库目标表</span>
              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                {project.targetSchema || '默认 Schema'} ·{' '}
                {loadingTargetTables ? '加载中...' : `共 ${targetTableList.length} 张`}
              </span>
            </div>
            <Select
              mode="multiple"
              allowClear
              showSearch
              popupMatchSelectWidth={false}
              styles={SELECT_POPUP_STYLES}
              loading={loadingTargetTables}
              style={{ width: '100%' }}
              maxTagCount="responsive"
              placeholder={
                targetTablesError
                  ? '目标库暂不可达，可仅选左侧源表或点击重试'
                  : '选择需要写入的目标表（支持搜表名/中文注释）'
              }
              value={selectedTargetTables}
              onChange={setSelectedTargetTables}
              options={targetTableOptions}
              filterOption={filterDualOption}
              optionRender={renderDualOption}
            />
          </Col>

          <Col span={10}>
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                fontWeight: 550,
                color: 'var(--text-secondary)',
                marginBottom: 4,
              }}
            >
              期望映射模式
            </div>
            <Select<ExcelMappingScenario>
              style={{ width: '100%' }}
              value={mappingScenario}
              onChange={setMappingScenario}
              options={SCENARIO_OPTIONS}
            />
          </Col>

          <Col span={6}>
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                fontWeight: 550,
                color: 'var(--text-secondary)',
                marginBottom: 4,
              }}
            >
              附带项目字典码表
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, minHeight: 'var(--ctrl-h)' }}>
              <Switch checked={includeDictsInPrompt} onChange={setIncludeDictsInPrompt} />
              <Tooltip title="开启后将把本项目的字典编码与码值说明一并写入 Prompt，便于 AI 自动填充 DICT 映射">
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  自动附带码表清单
                </span>
              </Tooltip>
            </div>
          </Col>

          <Col span={8} style={{ display: 'flex', alignItems: 'flex-end', justifyContent: 'flex-end' }}>
            <Button
              type="primary"
              icon={<Sparkles size={14} strokeWidth={1.9} />}
              loading={generatingPrompt}
              disabled={selectedSourceTables.length === 0 && selectedTargetTables.length === 0}
              onClick={() => void handleGeneratePromptKit()}
              style={{ width: '100%' }}
            >
              生成外网 AI 专用 Prompt
            </Button>
          </Col>

          <Col span={24}>
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                fontWeight: 550,
                color: 'var(--text-secondary)',
                marginBottom: 4,
              }}
            >
              补充业务口径（选填）
            </div>
            <Input.TextArea
              rows={2}
              value={extraNotes}
              onChange={(e) => setExtraNotes(e.target.value)}
              placeholder="例如：仅迁移 STATUS=1 的有效记录；老表 USER_SEX 按性别字典转换；主表按 TYPE=A/B 分别写入两张目标表..."
            />
          </Col>
        </Row>

        {/* Generated Prompt Markdown preview */}
        {promptKit && (
          <div style={{ marginTop: 14 }}>
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                gap: 8,
                flexWrap: 'wrap',
                marginBottom: 8,
              }}
            >
              <Space size={6} wrap>
                <StatusPill tone="blue" mono>
                  源表 {promptKit.sourceTableCount}
                </StatusPill>
                <StatusPill tone="green" mono>
                  目标表 {promptKit.targetTableCount}
                </StatusPill>
                {promptKit.dictCount > 0 && (
                  <StatusPill tone="violet" mono>
                    字典 {promptKit.dictCount}
                  </StatusPill>
                )}
                <StatusPill tone="neutral" mono>
                  {promptStats.chars.toLocaleString()} 字符 · 约 {promptStats.tokens.toLocaleString()} Tokens
                </StatusPill>
                {promptKit.suggestedFileName && (
                  <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    {promptKit.suggestedFileName}
                  </span>
                )}
              </Space>

              <Space size={8} wrap>
                {promptKit.schemaSummaryMarkdown && (
                  <Segmented
                    size="small"
                    value={promptViewMode}
                    onChange={(v) => {
                      setPromptViewMode(v as 'prompt' | 'schema');
                      setCopiedPrompt(false);
                    }}
                    options={[
                      { value: 'prompt', label: '完整 Prompt' },
                      { value: 'schema', label: '仅表结构摘要' },
                    ]}
                  />
                )}
                <Button
                  size="small"
                  type="primary"
                  icon={copiedPrompt ? <Check size={13} strokeWidth={2.2} /> : <Copy size={13} strokeWidth={1.9} />}
                  onClick={() => void handleCopyPrompt()}
                >
                  {copiedPrompt
                    ? '已复制'
                    : promptViewMode === 'schema'
                      ? '复制表结构摘要'
                      : '复制完整 Prompt'}
                </Button>
                <Button
                  size="small"
                  icon={<FileText size={13} strokeWidth={1.9} />}
                  onClick={handleDownloadPromptMd}
                >
                  下载 .md 文件
                </Button>
              </Space>
            </div>

            <PromptMarkdownPreview content={activePromptText} />
          </div>
        )}
      </div>
    </Space>
  );

  return (
    <Modal
      open={open}
      onCancel={handleClose}
      width="min(980px, 94vw)"
      destroyOnHidden
      maskClosable={!committing && !previewing}
      closable={!committing && !previewing}
      keyboard={!committing && !previewing}
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <FileSpreadsheet size={17} strokeWidth={1.9} />
          <span>Excel 映射导入与外网 AI 模板</span>
          <StatusPill tone="neutral" mono>
            {project.sourceSchema || '-'} → {project.targetSchema || '-'}
          </StatusPill>
        </div>
      }
      footer={
        activeTab === 'import' ? (
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              alignItems: 'center',
              gap: 12,
              flexWrap: 'wrap',
            }}
          >
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              {preview ? (
                <span>
                  已选 <strong className="mono">{effectiveSelectedJobs.length}</strong> /{' '}
                  <span className="mono">{preview.totalJobs}</span> 个任务
                  {selectedDraftCount > 0 && (
                    <span style={{ color: 'var(--status-red-text)', marginLeft: 8 }}>
                      （其中 <span className="mono">{selectedDraftCount}</span> 个将存为停用草稿）
                    </span>
                  )}
                  {selectedConflictCount > 0 && (
                    <span style={{ color: 'var(--status-amber-text)', marginLeft: 8 }}>
                      （含 <span className="mono">{selectedConflictCount}</span> 个重名冲突）
                    </span>
                  )}
                </span>
              ) : (
                <span>上传 .xlsx 后先预检字段与规则，确认无误再批量落库</span>
              )}
            </div>
            <Space size={8}>
              <Button onClick={handleClose} disabled={committing || previewing}>
                取消
              </Button>
              <Button
                type="primary"
                icon={<UploadIcon size={13} strokeWidth={2} />}
                loading={committing}
                disabled={!preview || effectiveSelectedJobs.length === 0}
                onClick={() => void handleCommitImport()}
              >
                导入已选 <span className="mono">{effectiveSelectedJobs.length}</span> 个任务
              </Button>
            </Space>
          </div>
        ) : (
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              alignItems: 'center',
              gap: 12,
              flexWrap: 'wrap',
            }}
          >
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                color: 'var(--text-muted)',
                display: 'inline-flex',
                alignItems: 'center',
                gap: 6,
              }}
            >
              <Info size={13} strokeWidth={1.9} />
              <span>脱敏 Prompt 不含任何业务数据，AI 生成 .xlsx 后可切回左侧标签直接导入</span>
            </div>
            <Space size={8}>
              <Button disabled={committing} onClick={() => setActiveTab('import')}>
                去导入 Excel
              </Button>
              <Button type="primary" disabled={committing || previewing} onClick={handleClose}>
                完成
              </Button>
            </Space>
          </div>
        )
      }
    >
      <Tabs
        activeKey={activeTab}
        onChange={(k) => {
          if (committing) return;
          setActiveTab(k as 'import' | 'template');
        }}
        items={[
          {
            key: 'import',
            disabled: committing && activeTab !== 'import',
            label: (
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                <UploadIcon size={14} strokeWidth={1.9} />
                <span>导入 Excel 映射 (.xlsx)</span>
              </span>
            ),
            children: renderImportTab(),
          },
          {
            key: 'template',
            disabled: committing && activeTab !== 'template',
            label: (
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                <Sparkles size={14} strokeWidth={1.9} />
                <span>下载 Excel 模板 &amp; 外网 AI 提示词</span>
              </span>
            ),
            children: renderTemplateTab(),
          },
        ]}
      />
    </Modal>
  );
}
