import React, { Suspense, lazy, useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  AutoComplete,
  Button,
  Card,
  Col,
  Divider,
  Empty,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Row,
  Segmented,
  Select,
  Space,
  Table,
  Tooltip,
  Typography,
  message,
} from 'antd';
import type { InputRef } from 'antd';
import {
  AlertTriangle,
  ArrowDownToLine,
  ArrowRight,
  Check,
  ChevronDown,
  ChevronUp,
  CloudUpload,
  Copy,
  Database,
  Flame,
  Maximize2,
  RefreshCw,
  Search,
  ShieldCheck,
  Square,
  Trash2,
  Wrench,
} from 'lucide-react';
import { api } from '../../api/client';
import {
  chaosScanApi,
  type ChaosRiskItem,
  type ChaosRiskType,
  type ChaosScanMode,
  type ChaosScanReport,
} from '../../api/chaosScanApi';
import type {
  MigDatasource,
  MigPreimportJob,
  MigProject,
  PrecheckReport,
  RiskItem,
} from '../../types/migrator';
import { KpiCard, StatusPill } from '../ui/GeistUI';
import '../../styles/workspace-ux.css';

const DdlMigrationModal = lazy(() => import('./DdlMigrationModal'));
const ChaosScannerDrawer = lazy(() => import('./ChaosScannerDrawer'));

const { Text } = Typography;

interface Props {
  project: MigProject;
  sourceDs: MigDatasource | null;
  active?: boolean;
  onGoToDag?: () => void;
}

interface IndexedRiskItem extends RiskItem {
  _rowKey: string;
}

const MAX_STREAM_LOG_LINES = 2000;
const PENDING_BATCH_GEN_KEY = 'db_migrator_pending_batch_gen';
const OPEN_BATCH_GEN_EVENT = 'dbm:open-batch-gen';

function parseIgnoredTablesFromConfig(globalConfigJson?: string): string[] {
  if (!globalConfigJson) return [];
  try {
    const parsed = JSON.parse(globalConfigJson) as Record<string, unknown>;
    const raw = parsed?.ignoredTables;
    if (!raw) return [];
    if (Array.isArray(raw)) {
      return raw.map((x) => String(x || '').trim()).filter((x) => x.length > 0);
    }
    if (typeof raw === 'object') {
      return Object.keys(raw as Record<string, unknown>)
        .map((k) => k.trim())
        .filter((k) => k.length > 0);
    }
  } catch {
    // ignore invalid json
  }
  return [];
}

function getPrecheckStorageKey(projectId: string) {
  return `db_migrator_precheck_${projectId}`;
}

function readPersistedPrecheck(projectId: string): PrecheckReport | null {
  try {
    const raw = sessionStorage.getItem(getPrecheckStorageKey(projectId));
    if (!raw) return null;
    const parsed = JSON.parse(raw) as PrecheckReport;
    if (
      parsed &&
      typeof parsed.sourceTableCount === 'number' &&
      typeof parsed.targetTableCount === 'number' &&
      Array.isArray(parsed.risks)
    ) {
      return parsed;
    }
  } catch {
    // ignore storage errors
  }
  return null;
}

function writePersistedPrecheck(projectId: string, report: PrecheckReport) {
  try {
    sessionStorage.setItem(getPrecheckStorageKey(projectId), JSON.stringify(report));
  } catch {
    // ignore quota errors
  }
}

function getChaosStorageKey(projectId: string) {
  return `db_migrator_chaos_scan_${projectId}`;
}

function readPersistedChaos(projectId: string): ChaosScanReport | null {
  try {
    const raw = sessionStorage.getItem(getChaosStorageKey(projectId));
    if (!raw) return null;
    const parsed = JSON.parse(raw) as ChaosScanReport;
    if (parsed && typeof parsed.scannedTables === 'number' && Array.isArray(parsed.risks)) {
      return parsed;
    }
  } catch {
    // ignore storage errors
  }
  return null;
}

function writePersistedChaos(projectId: string, report: ChaosScanReport) {
  try {
    sessionStorage.setItem(getChaosStorageKey(projectId), JSON.stringify(report));
  } catch {
    // ignore quota errors
  }
}

const CHAOS_RISK_LABELS: Record<ChaosRiskType, { label: string; tone: 'red' | 'amber' }> = {
  BYTE_LENGTH_OVERFLOW: { label: '字节超长', tone: 'red' },
  CHAR_LENGTH_OVERFLOW: { label: '字符超长', tone: 'red' },
  NUL_BYTE_DETECTED: { label: 'NUL 字符', tone: 'red' },
  NOT_NULL_VIOLATION: { label: '非空违规', tone: 'red' },
  NUMERIC_PRECISION_OVERFLOW: { label: '数值溢出', tone: 'red' },
  TRAILING_SPACE_RISK: { label: '首尾空格', tone: 'amber' },
};

export default function PreImportTab({ project, sourceDs, active = true, onGoToDag }: Props) {
  const [form] = Form.useForm();
  const [importType, setImportType] = useState<'BYPASS' | 'ORACLE_IMPDP_LOCAL' | 'ORACLE_IMPDP_SSH'>(
    'BYPASS'
  );
  const [importConfigExpanded, setImportConfigExpanded] = useState(false);
  const [schemas, setSchemas] = useState<string[]>([]);
  const [schemasLoading, setSchemasLoading] = useState(false);
  const schemasLoadedDsIdRef = useRef<string | null>(null);
  const [jobs, setJobs] = useState<MigPreimportJob[]>([]);
  const [loadingJobs, setLoadingJobs] = useState(false);
  const [showAllJobs, setShowAllJobs] = useState(false);
  const [activeLogJobId, setActiveLogJobId] = useState<string | null>(null);
  const [logLines, setLogLines] = useState<string[]>([]);
  const [loadingLogs, setLoadingLogs] = useState(false);
  const [autoScroll, setAutoScroll] = useState(true);
  const [logKeyword, setLogKeyword] = useState('');
  const [copiedLogs, setCopiedLogs] = useState(false);
  const [cancellingId, setCancellingId] = useState<string | null>(null);
  const [starting, setStarting] = useState(false);

  const [precheck, setPrecheck] = useState<PrecheckReport | null>(() => readPersistedPrecheck(project.id));
  const [chaosReport, setChaosReport] = useState<ChaosScanReport | null>(() => readPersistedChaos(project.id));
  const [chaosError, setChaosError] = useState<string | null>(null);
  const [prechecking, setPrechecking] = useState(false);
  const [chaosRescanning, setChaosRescanning] = useState(false);
  const [precheckViewTab, setPrecheckViewTab] = useState<'structure' | 'chaos'>('structure');
  const [riskSeverityFilter, setRiskSeverityFilter] = useState<'ALL' | 'ERROR' | 'WARN' | 'INFO'>('ALL');
  const [riskKeyword, setRiskKeyword] = useState('');
  const [ddlOpen, setDdlOpen] = useState(false);
  const [ignoredSourceTables, setIgnoredSourceTables] = useState<string[]>(() =>
    parseIgnoredTablesFromConfig(project.globalConfigJson)
  );
  const [chaosOpen, setChaosOpen] = useState(false);

  // Cleanup preimport staging tables modal state
  const [cleanupTargetJob, setCleanupTargetJob] = useState<MigPreimportJob | null>(null);
  const [cleanupSchemaTables, setCleanupSchemaTables] = useState<string[]>([]);
  const [cleanupSchemaLoading, setCleanupSchemaLoading] = useState(false);
  const [cleanupSelectedTables, setCleanupSelectedTables] = useState<string[]>([]);
  const [cleanupDropConfirmText, setCleanupDropConfirmText] = useState('');
  const cleanupDropInputRef = useRef<InputRef>(null);
  const [cleaningTables, setCleaningTables] = useState(false);

  const activeLogJobIdRef = useRef<string | null>(null);
  activeLogJobIdRef.current = activeLogJobId;
  const logBodyRef = useRef<HTMLDivElement | null>(null);

  const isNonOracle = Boolean(sourceDs?.dbType && sourceDs.dbType.toUpperCase() !== 'ORACLE');

  useEffect(() => {
    if (isNonOracle && importType !== 'BYPASS') {
      setImportType('BYPASS');
      form.setFieldValue('importType', 'BYPASS');
    }
  }, [isNonOracle, importType, form]);

  const loadJobLogs = useCallback(async (jobId: string) => {
    setLoadingLogs(true);
    try {
      const lines = await api.getPreimportLogs(jobId);
      setLogLines(lines.length > MAX_STREAM_LOG_LINES ? lines.slice(-MAX_STREAM_LOG_LINES) : lines);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载前置导入日志失败');
    } finally {
      setLoadingLogs(false);
    }
  }, []);

  const ensureSchemasLoaded = useCallback(() => {
    if (!project.sourceDsId || schemasLoadedDsIdRef.current === project.sourceDsId) return;
    schemasLoadedDsIdRef.current = project.sourceDsId;
    setSchemasLoading(true);
    api
      .listSchemas(project.sourceDsId)
      .then((list) => {
        if (schemasLoadedDsIdRef.current === project.sourceDsId) {
          setSchemas(list);
        }
      })
      .catch(() => {
        if (schemasLoadedDsIdRef.current === project.sourceDsId) {
          schemasLoadedDsIdRef.current = null;
        }
      })
      .finally(() => {
        setSchemasLoading(false);
      });
  }, [project.sourceDsId]);

  const loadJobs = useCallback(async () => {
    setLoadingJobs(true);
    try {
      const list = await api.listPreimports(project.id);
      setJobs(list);
      if (!activeLogJobIdRef.current && list.length > 0) {
        const firstId = list[0].id;
        setActiveLogJobId(firstId);
        await loadJobLogs(firstId);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载前置导入记录失败');
    } finally {
      setLoadingJobs(false);
    }
  }, [project.id, loadJobLogs]);

  useEffect(() => {
    setActiveLogJobId(null);
    setLogLines([]);
    setShowAllJobs(false);
    setImportType('BYPASS');
    setImportConfigExpanded(false);
    setSchemas([]);
    setPrecheck(readPersistedPrecheck(project.id));
    setChaosReport(readPersistedChaos(project.id));
    setChaosError(null);
    setPrecheckViewTab('structure');
    setRiskSeverityFilter('ALL');
    setRiskKeyword('');
    setIgnoredSourceTables(parseIgnoredTablesFromConfig(project.globalConfigJson));
    setCleanupTargetJob(null);
    setCleanupSelectedTables([]);
    setCleanupDropConfirmText('');
    schemasLoadedDsIdRef.current = null;
    form.setFieldsValue({
      importType: 'BYPASS',
      targetSchema: project.sourceSchema,
      tableExistsAction: 'REPLACE',
      parallel: 4,
      sshPort: 22,
    });
    loadJobs();
  }, [project.id, project.sourceDsId, project.sourceSchema, form, loadJobs]);

  useEffect(() => {
    if (!ddlOpen) return;
    let cancelled = false;
    api
      .getProject(project.id)
      .then((latest) => {
        if (!cancelled) {
          setIgnoredSourceTables(parseIgnoredTablesFromConfig(latest.globalConfigJson));
        }
      })
      .catch(() => {
        // fallback to current project.globalConfigJson
      });
    return () => {
      cancelled = true;
    };
  }, [ddlOpen, project.id]);

  const activeJob = useMemo(
    () => jobs.find((j) => j.id === activeLogJobId) || null,
    [jobs, activeLogJobId]
  );
  const activeJobStatus = activeJob?.status;

  // SSE stream when viewing a running/pending preimport job (paused when tab is hidden)
  useEffect(() => {
    if (!active || !activeLogJobId) return;
    if (activeJobStatus !== 'RUNNING' && activeJobStatus !== 'PENDING') return;

    const es = new EventSource(`/api/preimport/${activeLogJobId}/logs/stream`);
    // Backend SSE always begins streaming from line index 0 and sends subsequent deltas.
    // Cap in-memory buffer to last MAX_STREAM_LOG_LINES while tracking totalReceived for dedup.
    const streamLines: string[] = [];
    let totalReceived = 0;
    let rafId: number | null = null;

    const scheduleFlush = () => {
      if (rafId !== null) return;
      rafId = requestAnimationFrame(() => {
        rafId = null;
        if (document.hidden) return;
        setLogLines((prev) => (totalReceived >= prev.length ? [...streamLines] : prev));
      });
    };

    es.addEventListener('log', (ev) => {
      try {
        const data = JSON.parse((ev as MessageEvent).data);
        if (Array.isArray(data.lines) && data.lines.length > 0) {
          totalReceived += data.lines.length;
          streamLines.push(...data.lines);
          if (streamLines.length > MAX_STREAM_LOG_LINES) {
            streamLines.splice(0, streamLines.length - MAX_STREAM_LOG_LINES);
          }
          scheduleFlush();
        }
      } catch {
        // ignore malformed chunk
      }
    });
    es.addEventListener('done', () => {
      es.close();
      loadJobs();
    });
    es.onerror = () => es.close();
    return () => {
      if (rafId !== null) cancelAnimationFrame(rafId);
      es.close();
    };
  }, [active, activeLogJobId, activeJobStatus, loadJobs]);

  const deferredLogKeyword = useDeferredValue(logKeyword);
  const filteredLogLines = useMemo(() => {
    const kw = deferredLogKeyword.trim().toLowerCase();
    if (!kw) return logLines;
    return logLines.filter((line) => line.toLowerCase().includes(kw));
  }, [logLines, deferredLogKeyword]);

  useEffect(() => {
    if (!autoScroll || !logBodyRef.current) return;
    logBodyRef.current.scrollTop = logBodyRef.current.scrollHeight;
  }, [filteredLogLines, autoScroll]);

  const handleCopyLogs = async () => {
    const text = filteredLogLines.join('\n');
    if (!text) {
      message.info('当前没有可复制的日志内容');
      return;
    }
    try {
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(text);
      } else {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        document.body.removeChild(ta);
      }
      setCopiedLogs(true);
      message.success(`已复制 ${filteredLogLines.length.toLocaleString()} 行日志`);
      setTimeout(() => setCopiedLogs(false), 1800);
    } catch {
      message.error('复制日志失败，请手动选中复制');
    }
  };

  const handleCancelPreimport = async (jobId: string) => {
    setCancellingId(jobId);
    try {
      await api.cancelPreimport(jobId);
      message.success('已强杀该前置导入任务');
      await loadJobs();
      if (activeLogJobIdRef.current === jobId) {
        await loadJobLogs(jobId);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '强杀任务失败');
    } finally {
      setCancellingId(null);
    }
  };

  const handleOpenCleanupModal = async (job: MigPreimportJob) => {
    setCleanupTargetJob(job);
    setCleanupSelectedTables([]);
    setCleanupDropConfirmText('');
    setCleanupSchemaTables([]);
    setCleanupSchemaLoading(true);
    try {
      const list = await api.listTables(job.datasourceId || project.sourceDsId, job.targetSchema, true);
      setCleanupSchemaTables(list.map((t) => t.tableName));
    } catch {
      // allow manual entry via tags mode
    } finally {
      setCleanupSchemaLoading(false);
    }
  };

  const handleConfirmCleanupTables = async () => {
    if (!cleanupTargetJob || cleanupSelectedTables.length === 0) {
      message.warning('请至少选择或输入一张需要清理的临时表');
      return;
    }
    if (cleanupDropConfirmText.trim().toUpperCase() !== 'DROP') {
      message.warning('请输入确认词 DROP 后再执行清理');
      return;
    }
    setCleaningTables(true);
    try {
      const res = await api.cleanupPreimportTables(cleanupTargetJob.id, cleanupSelectedTables);
      const droppedCount = res.dropped?.length || 0;
      const failedCount = res.failed?.length || 0;
      if (failedCount === 0) {
        message.success(`已清理 ${droppedCount} 张前置导入临时表`);
      } else {
        message.warning(`临时表清理完成：成功 ${droppedCount} 张，失败 ${failedCount} 张（${res.failed.slice(0, 3).join('、')}）`);
      }
      setCleanupTargetJob(null);
      setCleanupSelectedTables([]);
      setCleanupDropConfirmText('');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '清理前置导入临时表失败');
    } finally {
      setCleaningTables(false);
    }
  };

  const executeStartPreimport = async (vals: Record<string, unknown>) => {
    setStarting(true);
    try {
      const created = await api.startPreimport(project.id, {
        ...vals,
        importType,
        datasourceId: project.sourceDsId,
      });
      message.success(
        created.importType === 'BYPASS'
          ? `已确认直接读取老库模式: ${created.targetSchema}`
          : '备份文件导入任务已启动，正在实时显示进度日志'
      );
      setActiveLogJobId(created.id);
      await loadJobLogs(created.id);
      await loadJobs();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '启动前置导入失败');
    } finally {
      setStarting(false);
    }
  };

  const handleStartPreimport = async () => {
    const vals = await form.validateFields();
    if (importType !== 'BYPASS' && (vals.tableExistsAction === 'REPLACE' || vals.tableExistsAction === 'TRUNCATE')) {
      const actionDesc = vals.tableExistsAction === 'REPLACE' ? '删除并重建同名表 (REPLACE)' : '清空同名表数据 (TRUNCATE)';
      Modal.confirm({
        title: `高危确认：impdp 将${actionDesc}`,
        content: `即将向老库模式「${vals.targetSchema}」执行 impdp 备份导入，同名表策略为 ${vals.tableExistsAction}，已存在的同名表数据将被覆盖清空且不可恢复，确认继续吗？`,
        okText: '确认并启动导入',
        cancelText: '取消',
        okButtonProps: { danger: true },
        onOk: () => executeStartPreimport(vals),
      });
      return;
    }
    await executeStartPreimport(vals);
  };

  const handleRunPrecheck = async () => {
    setPrechecking(true);
    setChaosError(null);
    try {
      const [preRes, chaosRes] = await Promise.allSettled([
        api.runPrecheck(project.id),
        chaosScanApi.runChaosScan(project.id, { mode: 'FAST_SAMPLE', sampleLimit: 5000 }),
      ]);

      let nextPrecheck: PrecheckReport | null = null;
      if (preRes.status === 'fulfilled') {
        nextPrecheck = preRes.value;
        setPrecheck(nextPrecheck);
        writePersistedPrecheck(project.id, nextPrecheck);
        setRiskSeverityFilter('ALL');
        setRiskKeyword('');
      } else {
        message.error(preRes.reason instanceof Error ? preRes.reason.message : '表结构预检失败');
      }

      let nextChaos: ChaosScanReport | null = null;
      if (chaosRes.status === 'fulfilled') {
        nextChaos = chaosRes.value;
        setChaosError(null);
        setChaosReport(nextChaos);
        writePersistedChaos(project.id, nextChaos);
      } else {
        const chaosErrMsg =
          chaosRes.reason instanceof Error
            ? chaosRes.reason.message
            : typeof chaosRes.reason === 'string'
              ? chaosRes.reason
              : '数据极值雷区扫描失败';
        setChaosError(chaosErrMsg);
        message.warning(`数据极值雷区扫描失败：${chaosErrMsg}`);
      }

      if (nextPrecheck) {
        const chaosSummary =
          nextChaos && nextChaos.scannedTables > 0
            ? `，数据极值雷区 ${nextChaos.totalRisks} 条（高危 ${nextChaos.highRiskCount} 条，${nextChaos.elapsedMs}ms）`
            : '';
        message.success(
          `迁前检查完成：结构风险 ${nextPrecheck.risks.length} 条${chaosSummary}`
        );
        if (nextPrecheck.risks.length === 0 && nextChaos && nextChaos.totalRisks > 0) {
          setPrecheckViewTab('chaos');
        }
      }
    } finally {
      setPrechecking(false);
    }
  };

  const handleRefreshPrecheckStructureOnly = useCallback(async () => {
    try {
      const nextPrecheck = await api.runPrecheck(project.id);
      setPrecheck(nextPrecheck);
      writePersistedPrecheck(project.id, nextPrecheck);
    } catch {
      // non-blocking structure refresh after chaos fixes
    }
  }, [project.id]);

  const handleRunChaosOnly = async (mode: ChaosScanMode) => {
    setChaosRescanning(true);
    setChaosError(null);
    try {
      const rep = await chaosScanApi.runChaosScan(project.id, {
        mode,
        sampleLimit: mode === 'FAST_SAMPLE' ? 5000 : undefined,
      });
      setChaosError(null);
      setChaosReport(rep);
      writePersistedChaos(project.id, rep);
      message.success(
        `${mode === 'FULL_SCAN' ? '全表极值深扫' : '极速采样扫描'}完成：扫描 ${rep.scannedTables} 表 / ${rep.scannedColumns} 列，发现 ${rep.totalRisks} 条雷区（${rep.elapsedMs}ms）`
      );
    } catch (e: unknown) {
      const errMsg = e instanceof Error ? e.message : '数据极值扫描失败';
      setChaosError(errMsg);
      message.error(errMsg);
    } finally {
      setChaosRescanning(false);
    }
  };

  const indexedRisks = useMemo<IndexedRiskItem[]>(() => {
    const risks = precheck?.risks || [];
    const seenCounts = new Map<string, number>();
    return risks.map((item) => {
      const sig = `${item.level}|${item.tableName}|${item.columnName || ''}|${item.message}`;
      const count = seenCounts.get(sig) || 0;
      seenCounts.set(sig, count + 1);
      return {
        ...item,
        _rowKey: count === 0 ? sig : `${sig}#${count}`,
      };
    });
  }, [precheck?.risks]);

  const riskCounts = useMemo(() => {
    let error = 0;
    let warn = 0;
    let info = 0;
    for (const r of indexedRisks) {
      if (r.level === 'ERROR') error += 1;
      else if (r.level === 'WARN') warn += 1;
      else info += 1;
    }
    return { all: indexedRisks.length, error, warn, info };
  }, [indexedRisks]);

  const deferredRiskKeyword = useDeferredValue(riskKeyword);

  const filteredRisks = useMemo(() => {
    const kw = deferredRiskKeyword.trim().toLowerCase();
    return indexedRisks.filter((r) => {
      if (riskSeverityFilter !== 'ALL' && r.level !== riskSeverityFilter) return false;
      if (kw) {
        const hay = `${r.tableName} ${r.columnName || ''} ${r.message}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [indexedRisks, riskSeverityFilter, deferredRiskKeyword]);

  const displayedJobs = showAllJobs ? jobs : jobs.slice(0, 5);
  const isLiveStreaming = activeJobStatus === 'RUNNING' || activeJobStatus === 'PENDING';
  const isCompactBypass =
    importType === 'BYPASS' && jobs.length === 0 && !loadingJobs && !importConfigExpanded;

  const normalizedDropConfirm = cleanupDropConfirmText.trim().toUpperCase();
  const dropConfirmed = normalizedDropConfirm === 'DROP';
  const dropMismatch =
    normalizedDropConfirm.length > 0 && !'DROP'.startsWith(normalizedDropConfirm);

  return (
    <div>
      {isCompactBypass && (
        <div className="ws-preimport-bypass-bar">
          <Form form={form} layout="inline" size="small" className="ws-preimport-bypass-left">
            <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
              1. 老库接入
            </span>
            <StatusPill tone="neutral" mono>
              {sourceDs?.dbType || 'ORACLE'}
            </StatusPill>
            <StatusPill tone="green" dot>
              直连已有库表
            </StatusPill>
            <Form.Item
              name="targetSchema"
              label="老库模式"
              style={{ marginBottom: 0 }}
              rules={[{ required: true, whitespace: true, message: '请选择或输入模式名' }]}
            >
              <AutoComplete
                allowClear
                style={{ width: 220 }}
                options={schemas.map((s) => ({ value: s }))}
                filterOption={(inputValue, option) =>
                  String(option?.value || '')
                    .toUpperCase()
                    .includes(inputValue.trim().toUpperCase())
                }
                onFocus={ensureSchemasLoaded}
              >
                <Input
                  className="mono"
                  placeholder={schemasLoading ? '加载 Schema...' : '老库 Schema 名称'}
                />
              </AutoComplete>
            </Form.Item>
            <Button
              size="small"
              icon={<CloudUpload size={13} strokeWidth={1.8} />}
              loading={starting}
              onClick={handleStartPreimport}
            >
              确认绑定已有 Schema
            </Button>
          </Form>
          <div className="ws-preimport-bypass-right">
            <Button
              size="small"
              icon={<ChevronDown size={13} strokeWidth={1.9} />}
              onClick={() => {
                setImportConfigExpanded(true);
                ensureSchemasLoaded();
              }}
            >
              {isNonOracle ? '展开老库接入配置' : '导入 .dmp 备份 / 展开配置'}
            </Button>
          </div>
        </div>
      )}

      <Row gutter={16}>
      {!isCompactBypass && (
      <Col xs={24} lg={importType === 'BYPASS' ? 8 : 10}>
        <Card
          title="1. 准备老库数据（直连或导入 Oracle 备份文件）"
          size="small"
          style={{ marginBottom: 16 }}
          extra={
            <Space size={6}>
              <StatusPill tone="neutral" mono>
                {sourceDs?.dbType || 'ORACLE'}
              </StatusPill>
              {importType === 'BYPASS' && jobs.length === 0 && (
                <Button
                  size="small"
                  icon={<ChevronUp size={12} strokeWidth={2} />}
                  onClick={() => setImportConfigExpanded(false)}
                >
                  收起
                </Button>
              )}
            </Space>
          }
        >
          <Alert
            type="info"
            showIcon
            style={{ marginBottom: 14 }}
            message="若老库数据已在数据库中，保持默认「直接使用已有库表」即可，无需执行导入；若手里只有 Oracle 导出的 .dmp 备份文件，可切换右侧导入方式先还原到中转库。"
          />
          <Form form={form} layout="vertical" size="small">
            <div className="form-section-group">
              <div className="form-section-title">老库接入方式与目标模式</div>
              <Form.Item
                name="importType"
                label="老库接入方式"
              extra={
                isNonOracle ? (
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    当前源库类型为 <span className="mono">{sourceDs?.dbType}</span>，Oracle impdp 导入仅支持 ORACLE 源库。
                  </span>
                ) : undefined
              }
            >
              <Segmented
                block
                value={importType}
                onChange={(val) => {
                  const next = val as 'BYPASS' | 'ORACLE_IMPDP_LOCAL' | 'ORACLE_IMPDP_SSH';
                  if (isNonOracle && next !== 'BYPASS') return;
                  setImportType(next);
                  form.setFieldValue('importType', next);
                  if (next !== 'BYPASS') {
                    ensureSchemasLoaded();
                  }
                }}
                options={[
                  { value: 'BYPASS', label: '直接使用已有库表' },
                  {
                    value: 'ORACLE_IMPDP_LOCAL',
                    disabled: isNonOracle,
                    label: isNonOracle ? (
                      <Tooltip title={`当前源库为 ${sourceDs?.dbType}，仅 ORACLE 源库支持本机 impdp 导入`}>
                        <span>本机导入 .dmp 备份</span>
                      </Tooltip>
                    ) : (
                      '本机导入 .dmp 备份'
                    ),
                  },
                  {
                    value: 'ORACLE_IMPDP_SSH',
                    disabled: isNonOracle,
                    label: isNonOracle ? (
                      <Tooltip title={`当前源库为 ${sourceDs?.dbType}，仅 ORACLE 源库支持远程 SSH impdp 导入`}>
                        <span>远程 SSH 导入 .dmp</span>
                      </Tooltip>
                    ) : (
                      '远程 SSH 导入 .dmp'
                    ),
                  },
                ]}
              />
            </Form.Item>

            <Row gutter={16}>
              <Col span={importType === 'BYPASS' ? 24 : 12}>
                <Form.Item
                  name="targetSchema"
                  label="老库所在模式"
                  tooltip="选择老库中已经存在的模式名（Schema），也可直接输入，不需要管理员 (DBA) 建库权限"
                  rules={[{ required: true, whitespace: true, message: '请选择或输入模式名' }]}
                >
                  <AutoComplete
                    allowClear
                    options={schemas.map((s) => ({ value: s }))}
                    filterOption={(inputValue, option) =>
                      String(option?.value || '')
                        .toUpperCase()
                        .includes(inputValue.trim().toUpperCase())
                    }
                    onFocus={ensureSchemasLoaded}
                  >
                    <Input
                      className="mono"
                      placeholder={schemasLoading ? '正在加载 Schema 列表...' : '选择或输入老库 Schema 名称'}
                    />
                  </AutoComplete>
                </Form.Item>
              </Col>
              {importType !== 'BYPASS' && (
                <Col span={12}>
                  <Form.Item
                    name="sourceDmpSchema"
                    label="备份文件原模式名"
                    tooltip="导出 .dmp 文件时的原用户/模式名，用于还原时自动重映射"
                    style={{ marginBottom: 0 }}
                  >
                    <Input className="mono" placeholder="如 PROD_OLD（可选）" />
                  </Form.Item>
                </Col>
              )}
            </Row>
            </div>

            {importType !== 'BYPASS' && (
              <div className="form-section-group">
                <div className="form-section-title">Oracle Data Pump 还原参数</div>
                <Row gutter={16}>
                  <Col span={12}>
                    <Form.Item
                      name="directoryObj"
                      label="Oracle 目录对象"
                      tooltip="Oracle 数据库内预创建的 DIRECTORY 对象名，如 DATA_PUMP_DIR"
                      rules={[{ required: true, whitespace: true, message: '请输入 Oracle 目录对象' }]}
                    >
                      <Input className="mono" placeholder="DATA_PUMP_DIR" />
                    </Form.Item>
                  </Col>
                  <Col span={12}>
                    <Form.Item
                      name="filePath"
                      label="备份文件名"
                      tooltip="位于目录对象下的 Oracle .dmp 导出文件名"
                      rules={[{ required: true, whitespace: true, message: '请输入 .dmp 备份文件名' }]}
                    >
                      <Input className="mono" placeholder="prod_backup_2026.dmp" />
                    </Form.Item>
                  </Col>
                </Row>
                <Row gutter={16}>
                  <Col span={8}>
                    <Form.Item name="tableExistsAction" label="同名表处理方式">
                      <Select
                        options={[
                          { value: 'REPLACE', label: '覆盖重建 (REPLACE)' },
                          { value: 'TRUNCATE', label: '清空重导 (TRUNCATE)' },
                          { value: 'SKIP', label: '跳过已存在 (SKIP)' },
                          { value: 'APPEND', label: '追加写入 (APPEND)' },
                        ]}
                      />
                    </Form.Item>
                  </Col>
                  <Col span={8}>
                    <Form.Item
                      name="remapTablespace"
                      label="表空间转换"
                      tooltip="可选，将 .dmp 原表空间映射到目标表空间，格式 OLD_TS:NEW_TS"
                    >
                      <Input className="mono" placeholder="OLD_TS:NEW_TS（可选）" />
                    </Form.Item>
                  </Col>
                  <Col span={8}>
                    <Form.Item name="parallel" label="导入并发数" style={{ marginBottom: 0 }}>
                      <InputNumber min={1} max={16} className="mono" style={{ width: '100%' }} />
                    </Form.Item>
                  </Col>
                </Row>
              </div>
            )}

            {importType === 'ORACLE_IMPDP_SSH' && (
              <div className="form-section-group">
                <div className="form-section-title">远程 SSH 主机与认证凭据</div>
                <Row gutter={16}>
                  <Col span={16}>
                    <Form.Item
                      name="sshHost"
                      label="SSH 主机"
                      rules={[{ required: true, whitespace: true, message: '请输入 SSH 主机地址' }]}
                    >
                      <Input className="mono" placeholder="10.0.0.12" />
                    </Form.Item>
                  </Col>
                  <Col span={8}>
                    <Form.Item name="sshPort" label="SSH 端口">
                      <InputNumber min={1} max={65535} className="mono" style={{ width: '100%' }} />
                    </Form.Item>
                  </Col>
                </Row>
                <Row gutter={16}>
                  <Col span={12}>
                    <Form.Item
                      name="sshUser"
                      label="SSH 账号"
                      rules={[{ required: true, whitespace: true, message: '请输入 SSH 账号' }]}
                    >
                      <Input className="mono" placeholder="oracle" />
                    </Form.Item>
                  </Col>
                  <Col span={12}>
                    <Form.Item name="sshPassword" label="SSH 密码" style={{ marginBottom: 0 }}>
                      <Input.Password placeholder="输入 SSH 登录密码" />
                    </Form.Item>
                  </Col>
                </Row>
              </div>
            )}

            <Button
              type="primary"
              size="small"
              icon={<CloudUpload size={14} strokeWidth={1.8} />}
              loading={starting}
              onClick={handleStartPreimport}
            >
              {importType === 'BYPASS' ? '确认绑定已有 Schema' : '启动 impdp 前置导入'}
            </Button>
          </Form>

          {(jobs.length > 0 || loadingJobs) && (
            <>
              <Divider style={{ margin: '16px 0 12px' }} />
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  marginBottom: 8,
                }}
              >
                <Space size={8}>
                  <Text strong style={{ fontSize: 'var(--fs-sm)' }}>
                    导入记录与实时日志
                  </Text>
                  <StatusPill tone="neutral" mono>
                    {jobs.length.toLocaleString()} 条
                  </StatusPill>
                </Space>
                {jobs.length > 5 && (
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, height: 'auto' }}
                    icon={showAllJobs ? <ChevronUp size={13} /> : <ChevronDown size={13} />}
                    onClick={() => setShowAllJobs((v) => !v)}
                  >
                    {showAllJobs ? '收起至最近 5 条' : `展开全部 (共 ${jobs.length.toLocaleString()} 条)`}
                  </Button>
                )}
              </div>
              <Table
                size="small"
                rowKey="id"
                loading={loadingJobs}
                pagination={showAllJobs && jobs.length > 10 ? { pageSize: 10, size: 'small' } : false}
                scroll={{ x: 'max-content' }}
                style={{ marginBottom: 12 }}
                dataSource={displayedJobs}
                rowClassName={(r) => (activeLogJobId === r.id ? 'geist-row-selected' : '')}
                onRow={(r) => ({
                  onClick: () => {
                    setActiveLogJobId(r.id);
                    loadJobLogs(r.id);
                  },
                  style: { cursor: 'pointer' },
                })}
                columns={[
                  {
                    title: '模式',
                    dataIndex: 'importType',
                    width: 180,
                    render: (v: string) => (
                      <StatusPill tone="neutral" mono>
                        {v}
                      </StatusPill>
                    ),
                  },
                  {
                    title: '目标 Schema',
                    dataIndex: 'targetSchema',
                    width: 135,
                    render: (v: string) => <span className="mono">{v}</span>,
                  },
                  {
                    title: '状态',
                    dataIndex: 'status',
                    width: 118,
                    render: (s: string) => (
                      <StatusPill
                        tone={s === 'SUCCESS' ? 'green' : s === 'FAILED' ? 'red' : s === 'CANCELLED' ? 'neutral' : 'blue'}
                        dot
                        pulse={s === 'RUNNING'}
                      >
                        {s}
                      </StatusPill>
                    ),
                  },
                  {
                    title: '操作',
                    width: 120,
                    render: (_: unknown, r: MigPreimportJob) =>
                      r.status === 'RUNNING' ? (
                        <Popconfirm
                          title="确认强杀该前置导入进程？"
                          description="强制终止可能导致目标 Schema 处于部分还原状态。"
                          okText="确认强杀"
                          cancelText="取消"
                          okButtonProps={{ danger: true }}
                          onConfirm={(e) => {
                            e?.stopPropagation();
                            return handleCancelPreimport(r.id);
                          }}
                          onCancel={(e) => e?.stopPropagation()}
                        >
                          <Button
                            size="small"
                            danger
                            loading={cancellingId === r.id}
                            icon={<Square size={12} strokeWidth={2} />}
                            onClick={(e) => e.stopPropagation()}
                          >
                            强杀
                          </Button>
                        </Popconfirm>
                      ) : r.importType !== 'BYPASS' ? (
                        <Tooltip title={`清理中转 Schema (${r.targetSchema}) 中由本次前置导入产生的临时表`}>
                          <Button
                            size="small"
                            icon={<Trash2 size={12} strokeWidth={1.8} />}
                            onClick={(e) => {
                              e.stopPropagation();
                              void handleOpenCleanupModal(r);
                            }}
                          >
                            清理临时表
                          </Button>
                        </Tooltip>
                      ) : null,
                  },
                ]}
              />
              <div
                className="terminal-box"
                style={{
                  padding: 0,
                  maxHeight: 360,
                  overflow: 'hidden',
                  display: 'flex',
                  flexDirection: 'column',
                }}
              >
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    flexWrap: 'wrap',
                    gap: 8,
                    padding: '8px 12px',
                    borderBottom: '1px solid var(--terminal-border)',
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-subtle)',
                  }}
                >
                  <div style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                    <span
                      style={{
                        color: isLiveStreaming
                          ? 'var(--status-green)'
                          : activeJobStatus === 'FAILED'
                            ? 'var(--status-red)'
                            : 'var(--text-subtle)',
                      }}
                    >
                      ●
                    </span>
                    <span style={{ color: 'var(--terminal-fg)', fontWeight: 550 }}>
                      {isLiveStreaming
                        ? 'PRE-IMPORT LIVE LOG STREAM'
                        : `PRE-IMPORT LOG · ${activeJobStatus || 'IDLE'}`}
                    </span>
                    {loadingLogs && <span style={{ color: 'var(--text-subtle)' }}>加载中...</span>}
                    {logKeyword.trim() && (
                      <span style={{ color: 'var(--text-subtle)' }}>
                        ({filteredLogLines.length}/{logLines.length} 行)
                      </span>
                    )}
                  </div>
                  <div style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                    <div
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 4,
                        padding: '2px 7px',
                        borderRadius: 5,
                        border: '1px solid var(--terminal-border)',
                        background: 'var(--terminal-bg)',
                      }}
                    >
                      <Search size={12} color="var(--text-subtle)" />
                      <input
                        type="text"
                        value={logKeyword}
                        onChange={(e) => setLogKeyword(e.target.value)}
                        placeholder="过滤日志..."
                        aria-label="过滤前置导入日志"
                        style={{
                          width: 112,
                          border: 'none',
                          outline: 'none',
                          background: 'transparent',
                          color: 'var(--terminal-fg)',
                          fontFamily: 'var(--font-mono)',
                          fontSize: 'var(--fs-xs)',
                        }}
                      />
                    </div>
                    <Tooltip title={autoScroll ? '新日志到达时自动滚到底部（点击暂停）' : '已暂停自动滚底（点击恢复）'}>
                      <button
                        type="button"
                        onClick={() => setAutoScroll((v) => !v)}
                        style={{
                          display: 'inline-flex',
                          alignItems: 'center',
                          gap: 4,
                          padding: '2px 8px',
                          borderRadius: 5,
                          border: `1px solid ${autoScroll ? 'var(--status-green-border)' : 'var(--terminal-border)'}`,
                          background: 'transparent',
                          color: autoScroll ? 'var(--status-green)' : 'var(--text-subtle)',
                          fontSize: 'var(--fs-xs)',
                          cursor: 'pointer',
                        }}
                      >
                        <ArrowDownToLine size={12} />
                        <span>自动滚底</span>
                      </button>
                    </Tooltip>
                    <button
                      type="button"
                      onClick={handleCopyLogs}
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 4,
                        padding: '2px 8px',
                        borderRadius: 5,
                        border: '1px solid var(--terminal-border)',
                        background: 'transparent',
                        color: copiedLogs ? 'var(--status-green)' : 'var(--terminal-fg)',
                        fontSize: 'var(--fs-xs)',
                        cursor: 'pointer',
                      }}
                    >
                      {copiedLogs ? <Check size={12} /> : <Copy size={12} />}
                      <span>{copiedLogs ? '已复制' : '复制日志'}</span>
                    </button>
                  </div>
                </div>
                <div
                  ref={logBodyRef}
                  style={{
                    padding: '10px 14px',
                    maxHeight: 280,
                    overflowY: 'auto',
                    whiteSpace: 'pre-wrap',
                    wordBreak: 'break-all',
                  }}
                >
                  {loadingLogs && logLines.length === 0
                    ? '正在加载日志...'
                    : filteredLogLines.length > 0
                      ? filteredLogLines.join('\n')
                      : logKeyword.trim()
                        ? '未匹配到包含该关键词的日志行'
                        : '等待日志输出...'}
                </div>
              </div>
            </>
          )}
        </Card>
      </Col>
      )}

      <Col xs={24} lg={isCompactBypass ? 24 : importType === 'BYPASS' ? 16 : 14}>
        <Card
          title="2. 迁移前风险检查（表结构差异 + 数据极值雷区）"
          size="small"
          extra={
            <div style={{ display: 'inline-flex', gap: 6, flexWrap: 'wrap' }}>
              <Button
                size="small"
                icon={<Database size={13} strokeWidth={1.8} />}
                onClick={() => setDdlOpen(true)}
              >
                结构迁移 DDL
              </Button>
              <Button
                type="primary"
                size="small"
                icon={<ShieldCheck size={14} strokeWidth={1.8} />}
                loading={prechecking}
                onClick={handleRunPrecheck}
              >
                一键执行迁前检查
              </Button>
            </div>
          }
        >
          {precheck ? (
            <>
              <div className="geist-kpi-grid is-compact">
                <KpiCard
                  label="来源库表数"
                  value={precheck.sourceTableCount.toLocaleString()}
                  dotTone="neutral"
                />
                <KpiCard
                  label="目标已建表"
                  value={precheck.targetTableCount.toLocaleString()}
                  dotTone="green"
                />
                <div
                  role="button"
                  tabIndex={0}
                  style={{ cursor: 'pointer' }}
                  onClick={() => setPrecheckViewTab('structure')}
                  onKeyDown={(e) => e.key === 'Enter' && setPrecheckViewTab('structure')}
                >
                  <KpiCard
                    label="表结构风险"
                    value={precheck.risks.length.toLocaleString()}
                    dotTone={riskCounts.error > 0 ? 'red' : precheck.risks.length > 0 ? 'amber' : 'green'}
                    valueTone={riskCounts.error > 0 ? 'red' : precheck.risks.length > 0 ? 'amber' : 'green'}
                  />
                </div>
                <div
                  role="button"
                  tabIndex={0}
                  style={{ cursor: 'pointer' }}
                  onClick={() => setPrecheckViewTab('chaos')}
                  onKeyDown={(e) => e.key === 'Enter' && setPrecheckViewTab('chaos')}
                >
                  <KpiCard
                    label="数据极值雷区"
                    value={
                      chaosReport
                        ? chaosReport.scannedTables === 0
                          ? '待建任务'
                          : chaosReport.totalRisks.toLocaleString()
                        : '-'
                    }
                    dotTone={
                      !chaosReport || chaosReport.scannedTables === 0
                        ? 'neutral'
                        : chaosReport.highRiskCount > 0
                          ? 'red'
                          : chaosReport.totalRisks > 0
                            ? 'amber'
                            : 'green'
                    }
                    valueTone={
                      !chaosReport || chaosReport.scannedTables === 0
                        ? 'default'
                        : chaosReport.highRiskCount > 0
                          ? 'red'
                          : chaosReport.totalRisks > 0
                            ? 'amber'
                            : 'green'
                    }
                  />
                </div>
              </div>

              <div
                style={{
                  display: 'flex',
                  flexWrap: 'wrap',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  marginBottom: 12,
                }}
              >
                <Segmented
                  size="small"
                  value={precheckViewTab}
                  onChange={(v) => setPrecheckViewTab(v as 'structure' | 'chaos')}
                  options={[
                    {
                      value: 'structure',
                      label: `表结构差异 (${precheck.risks.length})`,
                    },
                    {
                      value: 'chaos',
                      label: chaosError
                        ? '数据极值雷区 (扫描失败)'
                        : `数据极值雷区 (${chaosReport?.totalRisks ?? 0})`,
                    },
                  ]}
                />
                {precheckViewTab === 'chaos' && chaosReport && chaosReport.scannedTables > 0 && (
                  <Space size={6} wrap>
                    <Tooltip title="库内全表聚合扫描所有行极值（O(1) 内存），捕获抽样漏网的长尾超长/NUL 数据">
                      <Button
                        size="small"
                        loading={chaosRescanning}
                        icon={<RefreshCw size={12} strokeWidth={1.8} />}
                        onClick={() =>
                          void handleRunChaosOnly(
                            chaosReport.scanMode === 'FULL_SCAN' ? 'FAST_SAMPLE' : 'FULL_SCAN'
                          )
                        }
                      >
                        {chaosReport.scanMode === 'FULL_SCAN' ? '切回极速采样' : '全表深扫'}
                      </Button>
                    </Tooltip>
                    <Button
                      size="small"
                      type={chaosReport.totalRisks > 0 ? 'primary' : 'default'}
                      icon={
                        chaosReport.totalRisks > 0 ? (
                          <Wrench size={12} strokeWidth={1.9} />
                        ) : (
                          <Maximize2 size={12} strokeWidth={1.8} />
                        )
                      }
                      onClick={() => setChaosOpen(true)}
                    >
                      {chaosReport.totalRisks > 0 ? '一键加固 / 生成扩容 DDL' : '展开详情'}
                    </Button>
                  </Space>
                )}
              </div>

              {precheckViewTab === 'structure' ? (
                precheck.risks.length === 0 ? (
                  <Alert
                    type="success"
                    showIcon
                    message="未发现高危表结构风险！老库与新库表结构均已通过检查，可进入下一步「配置表映射 & 执行顺序」。"
                    action={
                      onGoToDag ? (
                        <Button
                          size="small"
                          type="primary"
                          icon={<ArrowRight size={13} strokeWidth={2} />}
                          onClick={onGoToDag}
                        >
                          进入步骤 02：配置表映射
                        </Button>
                      ) : undefined
                    }
                  />
                ) : (
                  <>
                    {onGoToDag && (
                      <Alert
                        type={riskCounts.error > 0 ? 'warning' : 'info'}
                        showIcon
                        style={{ marginBottom: 12 }}
                        message={`检测到 ${precheck.risks.length} 条表结构风险（${riskCounts.error} 条 ERROR / ${riskCounts.warn} 条 WARN），可在建表或后续映射编辑器中逐项处理。`}
                        action={
                          <Button
                            size="small"
                            type="primary"
                            icon={<ArrowRight size={13} strokeWidth={2} />}
                            onClick={onGoToDag}
                          >
                            进入步骤 02：配置表映射
                          </Button>
                        }
                      />
                    )}
                    <div
                      style={{
                        display: 'flex',
                        flexWrap: 'wrap',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 8,
                        marginBottom: 10,
                      }}
                    >
                      <Segmented
                        size="small"
                        value={riskSeverityFilter}
                        onChange={(v) => setRiskSeverityFilter(v as 'ALL' | 'ERROR' | 'WARN' | 'INFO')}
                        options={[
                          { value: 'ALL', label: `全部 (${riskCounts.all})` },
                          { value: 'ERROR', label: `ERROR (${riskCounts.error})` },
                          { value: 'WARN', label: `WARN (${riskCounts.warn})` },
                          { value: 'INFO', label: `INFO (${riskCounts.info})` },
                        ]}
                      />
                      <Input
                        size="small"
                        allowClear
                        style={{ width: 200 }}
                        prefix={<Search size={12} color="var(--text-subtle)" />}
                        placeholder="搜索表名 / 列名 / 说明..."
                        value={riskKeyword}
                        onChange={(e) => setRiskKeyword(e.target.value)}
                      />
                    </div>

                    <Table
                      size="small"
                      rowKey="_rowKey"
                      scroll={{ x: 540 }}
                      pagination={{ pageSize: 8, showTotal: (t) => `共 ${t.toLocaleString()} 条` }}
                      locale={{
                        emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="当前筛选条件下无匹配风险项" />,
                      }}
                      dataSource={filteredRisks}
                      columns={[
                        {
                          title: '级别',
                          dataIndex: 'level',
                          width: 86,
                          render: (lvl: string) => (
                            <StatusPill
                              tone={lvl === 'ERROR' ? 'red' : lvl === 'WARN' ? 'amber' : 'blue'}
                              dot
                              mono
                            >
                              {lvl}
                            </StatusPill>
                          ),
                        },
                        {
                          title: '表名',
                          dataIndex: 'tableName',
                          width: 140,
                          render: (v: string) => (
                            <span
                              className="mono"
                              style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', wordBreak: 'break-word' }}
                            >
                              {v}
                            </span>
                          ),
                        },
                        {
                          title: '列名',
                          dataIndex: 'columnName',
                          width: 112,
                          render: (v?: string) => (
                            <span className="mono" style={{ wordBreak: 'break-word' }}>
                              {v || '-'}
                            </span>
                          ),
                        },
                        {
                          title: '风险说明与处理建议',
                          dataIndex: 'message',
                          width: 220,
                          render: (v?: string) => (
                            <span style={{ whiteSpace: 'normal', wordBreak: 'break-word', fontSize: 'var(--fs-xs)' }}>
                              {v}
                            </span>
                          ),
                        },
                      ]}
                    />
                  </>
                )
              ) : chaosError ? (
                <Alert
                  type="error"
                  showIcon
                  message="数据极值雷区扫描失败"
                  description={chaosError}
                  action={
                    <Button
                      size="small"
                      type="primary"
                      loading={chaosRescanning}
                      icon={<RefreshCw size={12} strokeWidth={1.8} />}
                      onClick={() => void handleRunChaosOnly(chaosReport?.scanMode || 'FAST_SAMPLE')}
                    >
                      重试扫描
                    </Button>
                  }
                />
              ) : !chaosReport || chaosReport.scannedTables === 0 ? (
                <Alert
                  type="info"
                  showIcon
                  message="尚未配置启用的表映射任务，暂无法执行字段级数据极值雷区体检"
                  description="请先在步骤 02 配置或批量生成映射任务，之后再次点击「一键执行迁前检查」，系统将自动对全部映射列执行单 SQL 聚合扫描（捕获 UTF-8 字节膨胀超长、NUL 空字符、非空冲突、首尾空格与数值精度溢出）。"
                  action={
                    onGoToDag ? (
                      <Button
                        size="small"
                        type="primary"
                        icon={<ArrowRight size={13} strokeWidth={2} />}
                        onClick={onGoToDag}
                      >
                        去配置映射任务
                      </Button>
                    ) : undefined
                  }
                />
              ) : chaosReport.totalRisks === 0 ? (
                <Alert
                  type="success"
                  showIcon
                  message={`数据极值体检全部通过！已扫描 ${chaosReport.scannedTables} 张源表 / ${chaosReport.scannedColumns} 个映射列（${chaosReport.scanMode === 'FULL_SCAN' ? '全表深扫' : `采样 ${chaosReport.sampleLimit.toLocaleString()} 行/表`}，耗时 ${chaosReport.elapsedMs}ms），未发现字节超长、NUL 字符或非空冲突雷区。`}
                />
              ) : (
                <>
                  <Alert
                    type={chaosReport.highRiskCount > 0 ? 'warning' : 'info'}
                    showIcon
                    style={{ marginBottom: 10 }}
                    icon={<Flame size={15} strokeWidth={2} />}
                    message={`已扫描 ${chaosReport.scannedTables} 表 / ${chaosReport.scannedColumns} 列（${chaosReport.scanMode === 'FULL_SCAN' ? '全表深扫' : `极速采样 ${chaosReport.sampleLimit.toLocaleString()} 行/表`}，${chaosReport.elapsedMs}ms），检出 ${chaosReport.highRiskCount} 条高危 / ${chaosReport.mediumRiskCount} 条中危数据雷区。`}
                  />
                  <Table<ChaosRiskItem>
                    size="small"
                    rowKey="riskId"
                    scroll={{ x: 560 }}
                    pagination={{ pageSize: 8, showTotal: (t) => `共 ${t.toLocaleString()} 条` }}
                    dataSource={chaosReport.risks}
                    columns={[
                      {
                        title: '雷区类型',
                        dataIndex: 'riskType',
                        width: 96,
                        render: (rt: ChaosRiskType) => {
                          const meta = CHAOS_RISK_LABELS[rt] || { label: rt, tone: 'amber' as const };
                          return (
                            <StatusPill tone={meta.tone} dot>
                              {meta.label}
                            </StatusPill>
                          );
                        },
                      },
                      {
                        title: '目标表.列',
                        width: 165,
                        render: (_: unknown, r: ChaosRiskItem) => (
                          <div style={{ minWidth: 0, wordBreak: 'break-all' }}>
                            <div className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-xs)' }}>
                              {r.targetTable}.{r.targetColumn}
                            </div>
                            <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                              源：{r.sourceTable}.{r.sourceColumn}
                            </div>
                          </div>
                        ),
                      },
                      {
                        title: '实测极值 / 容量',
                        width: 130,
                        render: (_: unknown, r: ChaosRiskItem) => (
                          <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                            <span style={{ color: r.severity === 'HIGH' ? 'var(--status-red-text)' : 'var(--status-amber-text)', fontWeight: 600 }}>
                              {r.measuredValue}
                            </span>
                            <span style={{ color: 'var(--text-subtle)' }}> / {r.targetLimit}</span>
                          </span>
                        ),
                      },
                      {
                        title: '风险说明',
                        dataIndex: 'message',
                        width: 210,
                        render: (v?: string) => (
                          <span style={{ whiteSpace: 'normal', wordBreak: 'break-word', fontSize: 'var(--fs-xs)' }}>
                            {v}
                          </span>
                        ),
                      },
                    ]}
                  />
                </>
              )}
            </>
          ) : (
            <Alert
              type="info"
              showIcon
              message="点击右上角「一键执行迁前检查」，自动并发完成老/新库表结构差异检查与全库数据极值雷区体检（UTF-8 字节膨胀超长、NUL 空字符、非空冲突、大字段与数值溢出），并支持一键生成扩容 DDL 与加固清洗规则。"
              action={
                onGoToDag ? (
                  <Button
                    size="small"
                    icon={<ArrowRight size={13} strokeWidth={2} />}
                    onClick={onGoToDag}
                  >
                    进入步骤 02：配置表映射
                  </Button>
                ) : undefined
              }
            />
          )}
        </Card>
      </Col>
      {chaosOpen && (
        <Suspense fallback={null}>
          <ChaosScannerDrawer
            open={chaosOpen}
            projectId={project.id}
            initialReport={chaosReport}
            onReportUpdated={(rep) => {
              setChaosError(null);
              setChaosReport(rep);
              writePersistedChaos(project.id, rep);
            }}
            onClose={() => setChaosOpen(false)}
            onFixesApplied={() => {
              void handleRefreshPrecheckStructureOnly();
            }}
          />
        </Suspense>
      )}

      <Suspense fallback={null}>
        <DdlMigrationModal
          open={ddlOpen}
          project={project}
          excludedTables={ignoredSourceTables}
          onClose={() => setDdlOpen(false)}
          onExecuted={() => {
            if (precheck) {
              void handleRunPrecheck();
            }
          }}
          onAfterCreateGenerateMappings={
            onGoToDag
              ? (createdTables) => {
                  setDdlOpen(false);
                  try {
                    sessionStorage.setItem(
                      PENDING_BATCH_GEN_KEY,
                      JSON.stringify({ projectId: project.id, createdTables, ts: Date.now() })
                    );
                  } catch {
                    // ignore storage quota errors
                  }
                  window.dispatchEvent(
                    new CustomEvent(OPEN_BATCH_GEN_EVENT, {
                      detail: { projectId: project.id, createdTables },
                    })
                  );
                  onGoToDag();
                }
              : undefined
          }
        />
      </Suspense>

      <Modal
        open={!!cleanupTargetJob}
        centered
        destroyOnHidden
        maskClosable={false}
        closable={!cleaningTables}
        keyboard={!cleaningTables}
        styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
        onCancel={() => {
          if (!cleaningTables) {
            setCleanupTargetJob(null);
            setCleanupSelectedTables([]);
            setCleanupDropConfirmText('');
          }
        }}
        onOk={() => void handleConfirmCleanupTables()}
        confirmLoading={cleaningTables}
        okText={`确认 DROP 清理${cleanupSelectedTables.length > 0 ? ` (${cleanupSelectedTables.length} 张表)` : ''}`}
        okButtonProps={{
          danger: true,
          disabled: cleanupSelectedTables.length === 0 || !dropConfirmed,
        }}
        cancelText="取消"
        width="min(560px, 94vw)"
        title={
          <Space size={8} style={{ color: 'var(--status-red-text)' }}>
            <AlertTriangle size={17} strokeWidth={2} />
            <span>高危操作确认：清理前置导入临时表 (DROP TABLE)</span>
          </Space>
        }
      >
        {cleanupTargetJob && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <Alert
              type="error"
              showIcon
              message={`高危操作：将在模式「${cleanupTargetJob.targetSchema}」中对所选表执行 DROP TABLE，表结构与数据删除后不可回滚，请仅勾选确认不再需要的中转临时表。`}
            />
            <div className="form-section-group" style={{ marginBottom: 0 }}>
              <div className="form-section-title">1. 待清理临时表清单</div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                选择要清理的表（支持下拉检索或直接输入表名回车添加）：
              </div>
              <Select
                mode="tags"
                allowClear
                showSearch
                loading={cleanupSchemaLoading}
                style={{ width: '100%' }}
                placeholder={
                  cleanupSchemaLoading
                    ? `正在读取 ${cleanupTargetJob.targetSchema} 表清单...`
                    : '选择或输入待 DROP 的临时表名'
                }
                value={cleanupSelectedTables}
                onChange={(vals) => setCleanupSelectedTables(vals)}
                options={cleanupSchemaTables.map((t) => ({ value: t, label: t }))}
              />
            </div>
            <div>
              <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-secondary)', marginBottom: 6 }}>
                2. 请输入确认词 <span className="code-inline">DROP</span> 以解锁清理按钮：
              </div>
              <Input
                ref={cleanupDropInputRef}
                className="mono"
                value={cleanupDropConfirmText}
                disabled={cleaningTables}
                status={dropMismatch ? 'error' : undefined}
                placeholder="输入 DROP 确认执行 DROP TABLE"
                onChange={(e) => setCleanupDropConfirmText(e.target.value)}
                onPressEnter={() => {
                  if (cleanupSelectedTables.length > 0 && dropConfirmed && !cleaningTables) {
                    void handleConfirmCleanupTables();
                  }
                }}
              />
              {dropMismatch && (
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)', marginTop: 4 }}>
                  确认词不匹配，请准确输入 DROP（不区分大小写）
                </div>
              )}
            </div>
          </Space>
        )}
      </Modal>
      </Row>
    </div>
  );
}
