import React, { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { Alert, Button, Drawer, Dropdown, Empty, Input, Popconfirm, Result, Space, Spin, Table, Tooltip, message } from 'antd';
import { ArrowLeft, ArrowRight, Check, ChevronDown, ChevronLeft, ChevronRight, Gauge, Hash, Pencil, RefreshCw, RotateCcw, ScanSearch, Wrench, X } from 'lucide-react';
import { api } from '../api/client';
import type {
  MigBusinessModule,
  MigDatasource,
  MigExecBatch,
  MigJobWatermark,
  MigMappingJob,
  MigProject,
  TableSequenceConfig,
} from '../types/migrator';
import { StatusPill, type PillTone } from '../components/ui/GeistUI';
import { getModuleColorMeta } from '../components/modules/moduleColors';
import '../styles/modules.css';
import '../styles/workspace-ux.css';

const PreImportTab = lazy(() => import('../components/workspace/PreImportTab'));
const DagOrchestrationTab = lazy(() => import('../components/workspace/DagOrchestrationTab'));
const ExecutionMonitorTab = lazy(() => import('../components/workspace/ExecutionMonitorTab'));
const DirtyAndVerifyTab = lazy(() => import('../components/workspace/DirtyAndVerifyTab'));
const RowXRayDrawer = lazy(() => import('../components/workspace/RowXRayDrawer'));
const TableSequenceModal = lazy(() => import('../components/workspace/TableSequenceModal'));

function TabLoadingFallback() {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 10, padding: 64 }}>
      <Spin />
      <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>加载工作台模块...</span>
    </div>
  );
}

const TAB_KEYS = ['prepare', 'dag', 'monitor', 'verify'] as const;
type TabKey = (typeof TAB_KEYS)[number];

const PIPELINE_STEPS: Array<{ key: TabKey; num: string; title: string; desc: string }> = [
  { key: 'prepare', num: '01', title: '准备老库 & 迁前检查', desc: '选择来源库或导入备份 / 扫描表结构风险' },
  { key: 'dag', num: '02', title: '配置表映射 & 执行顺序', desc: '单表 / 合表 / 拆表与字段转换规则' },
  { key: 'monitor', num: '03', title: '迁移进度监控', desc: '实时速度 / 分段进度 / 暂停与续跑' },
  { key: 'verify', num: '04', title: '异常修复 & 数量核对', desc: '失败记录在线修改重试 / 核对迁入行数' },
];

interface Props {
  onProjectLoaded?: (project: MigProject | null, module?: MigBusinessModule | null) => void;
}

function sortSiblingBatches(list: MigProject[]): MigProject[] {
  return [...list].sort((a, b) => {
    const ao = a.sortOrder ?? 0;
    const bo = b.sortOrder ?? 0;
    if (ao !== bo) return ao - bo;
    const at = a.createdAt || '';
    const bt = b.createdAt || '';
    if (at !== bt) return at.localeCompare(bt);
    return (a.id || '').localeCompare(b.id || '');
  });
}

export default function ProjectWorkspacePage({ onProjectLoaded }: Props) {
  const { projectId } = useParams<{ projectId: string }>();
  const [searchParams, setSearchParams] = useSearchParams();
  const navigate = useNavigate();

  const rawUrlTab = searchParams.get('tab');
  const urlTab = (rawUrlTab === 'dirty' ? 'verify' : rawUrlTab) as TabKey | null;
  const resolvedTab: TabKey = urlTab && TAB_KEYS.includes(urlTab) ? urlTab : 'dag';
  const urlBatchId = searchParams.get('batchId') || undefined;

  const [activeTab, setActiveTab] = useState<TabKey>(resolvedTab);
  const [activeBatchId, setActiveBatchId] = useState<string | undefined>(urlBatchId);
  const [visitedTabs, setVisitedTabs] = useState<Record<TabKey, boolean>>({
    prepare: resolvedTab === 'prepare',
    dag: resolvedTab === 'dag',
    monitor: resolvedTab === 'monitor',
    verify: resolvedTab === 'verify',
  });
  const [project, setProject] = useState<MigProject | null>(null);
  const [currentModule, setCurrentModule] = useState<MigBusinessModule | null>(null);
  const [siblings, setSiblings] = useState<MigProject[]>([]);
  const [sourceDs, setSourceDs] = useState<MigDatasource | null>(null);
  const [targetDs, setTargetDs] = useState<MigDatasource | null>(null);
  const loadSeqRef = useRef(0);
  const telemetrySeqRef = useRef(0);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [renamingProject, setRenamingProject] = useState(false);
  const [projectNameDraft, setProjectNameDraft] = useState('');
  const [savingProjectName, setSavingProjectName] = useState(false);
  const [dirtyTargetTableHint, setDirtyTargetTableHint] = useState<string | undefined>(undefined);
  const [dirtyOpenNonce, setDirtyOpenNonce] = useState(0);
  const [telemetry, setTelemetry] = useState<{
    loaded: boolean;
    totalJobs: number;
    enabledJobs: number;
    latestBatch: MigExecBatch | null;
    jobNameByCode: Record<string, string>;
  }>({ loaded: false, totalJobs: 0, enabledJobs: 0, latestBatch: null, jobNameByCode: {} });
  const [guideDismissed, setGuideDismissed] = useState(false);

  // Workspace-level incremental watermark quick drawer
  const [watermarkOpen, setWatermarkOpen] = useState(false);
  const [watermarks, setWatermarks] = useState<MigJobWatermark[]>([]);
  const [watermarksLoading, setWatermarksLoading] = useState(false);
  const [resettingWatermarkId, setResettingWatermarkId] = useState<string | null>(null);

  // Workspace-level Row-Level X-Ray Tracer drawer
  const [rowXRayOpen, setRowXRayOpen] = useState(false);
  const [tableSeqOpen, setTableSeqOpen] = useState(false);
  const [tableSeqEnabled, setTableSeqEnabled] = useState(false);
  const [tableSeqTableName, setTableSeqTableName] = useState('');

  useEffect(() => {
    if (!project?.globalConfigJson) {
      setTableSeqEnabled(false);
      setTableSeqTableName('');
      return;
    }
    try {
      const parsed = JSON.parse(project.globalConfigJson) as { tableSequence?: TableSequenceConfig };
      setTableSeqEnabled(Boolean(parsed?.tableSequence?.enabled));
      setTableSeqTableName(parsed?.tableSequence?.tableName || '');
    } catch {
      setTableSeqEnabled(false);
      setTableSeqTableName('');
    }
  }, [project?.globalConfigJson]);
  const [rowXRayInit, setRowXRayInit] = useState<{
    targetTable?: string;
    pkValue?: string;
    lookupBy?: 'SOURCE_PK' | 'TARGET_PK';
  }>({});

  const handleOpenRowXRay = useCallback(
    (targetTable?: string, pkValue?: string, lookupBy?: 'SOURCE_PK' | 'TARGET_PK') => {
      setWatermarkOpen(false);
      setRowXRayInit({ targetTable, pkValue, lookupBy });
      setRowXRayOpen(true);
    },
    []
  );

  // Add stepped elevation class when RowXRayDrawer opens above another active drawer (e.g., DirtyAndVerifyTab fix/bucket/diff drawers)
  useEffect(() => {
    if (!rowXRayOpen) {
      document.body.classList.remove('ws-xray-stacked');
      return;
    }
    const checkStacked = () => {
      const openDrawers = document.querySelectorAll('.ant-drawer-open');
      if (openDrawers.length > 1) {
        document.body.classList.add('ws-xray-stacked');
      } else {
        document.body.classList.remove('ws-xray-stacked');
      }
    };
    const timer = window.setTimeout(checkStacked, 40);
    return () => {
      window.clearTimeout(timer);
      document.body.classList.remove('ws-xray-stacked');
    };
  }, [rowXRayOpen]);

  const loadWatermarks = useCallback(async () => {
    if (!projectId) return;
    setWatermarksLoading(true);
    try {
      const list = await api.listWatermarks(projectId);
      setWatermarks(list || []);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载增量水位线失败');
    } finally {
      setWatermarksLoading(false);
    }
  }, [projectId]);

  const handleOpenWatermarks = useCallback(() => {
    setWatermarkOpen(true);
    void loadWatermarks();
  }, [loadWatermarks]);

  const handleResetWatermark = useCallback(
    async (wm: MigJobWatermark) => {
      if (!projectId) return;
      setResettingWatermarkId(wm.jobId);
      try {
        await api.resetWatermark(projectId, wm.jobId);
        message.success(`已重置任务「${telemetry.jobNameByCode[wm.jobCode] || wm.jobCode}」的增量水位线，下次执行将重新全量同步`);
        await loadWatermarks();
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '重置水位线失败');
      } finally {
        setResettingWatermarkId(null);
      }
    },
    [projectId, loadWatermarks, telemetry.jobNameByCode]
  );

  const refreshTelemetry = useCallback(async (pid?: string) => {
    const id = pid || projectId;
    if (!id) return;
    const seq = ++telemetrySeqRef.current;
    try {
      const [jobs, batches] = await Promise.all([
        api.listJobs(id, false).catch(() => [] as MigMappingJob[]),
        api.listBatches(id, false, 1).catch(() => [] as MigExecBatch[]),
      ]);
      if (seq !== telemetrySeqRef.current) return;
      const enabledJobs = jobs.filter((j) => j.enabled === 1).length;
      const jobNameByCode: Record<string, string> = {};
      jobs.forEach((j) => {
        jobNameByCode[j.jobCode] = j.jobName;
      });
      setTelemetry({
        loaded: true,
        totalJobs: jobs.length,
        enabledJobs,
        latestBatch: batches.length > 0 ? batches[0] : null,
        jobNameByCode,
      });
    } catch {
      // non-blocking telemetry
    }
  }, [projectId]);

  const loadWorkspace = useCallback(async () => {
    if (!projectId) return;
    const seq = ++loadSeqRef.current;
    setLoading(true);
    setLoadError(null);
    // Start telemetry prefetch in parallel with project+datasources+modules (coalesced with child tab calls via client dedup)
    void refreshTelemetry(projectId);
    try {
      const [p, dsList, modList] = await Promise.all([
        api.getProject(projectId),
        api.listDatasources(),
        api.listModules().catch(() => [] as MigBusinessModule[]),
      ]);
      if (seq !== loadSeqRef.current) return;
      const matchedModule = p.moduleId
        ? modList.find((m) => m.id === p.moduleId) || null
        : null;
      setProject(p);
      setCurrentModule(matchedModule);
      setSourceDs(dsList.find((d) => d.id === p.sourceDsId) || null);
      setTargetDs(dsList.find((d) => d.id === p.targetDsId) || null);
      onProjectLoaded?.(p, matchedModule);

      // Load sibling batches under the same module (or ungrouped) for quick switching
      const siblingPromise = p.moduleId
        ? api.pageProjects({ moduleId: p.moduleId, page: 1, pageSize: 100 })
        : api.pageProjects({ ungrouped: true, page: 1, pageSize: 100 });
      siblingPromise
        .then((pageRes) => {
          if (seq !== loadSeqRef.current) return;
          const recs = pageRes?.records || [];
          const hasCurrent = recs.some((item) => item.id === p.id);
          const merged = hasCurrent ? recs : [...recs, p];
          setSiblings(sortSiblingBatches(merged));
        })
        .catch(() => {
          if (seq !== loadSeqRef.current) return;
          setSiblings([p]);
        });
    } catch (e: unknown) {
      if (seq !== loadSeqRef.current) return;
      const msg = e instanceof Error ? e.message : '加载迁移批次失败';
      setLoadError(msg);
      setProject(null);
      setCurrentModule(null);
      setSiblings([]);
      onProjectLoaded?.(null, null);
      message.error(msg);
    } finally {
      if (seq === loadSeqRef.current) {
        setLoading(false);
      }
    }
  }, [projectId, onProjectLoaded, refreshTelemetry]);

  useEffect(() => {
    telemetrySeqRef.current += 1;
    setProject(null);
    setCurrentModule(null);
    setSiblings([]);
    setSourceDs(null);
    setTargetDs(null);
    setTelemetry({ loaded: false, totalJobs: 0, enabledJobs: 0, latestBatch: null, jobNameByCode: {} });
    setGuideDismissed(false);
    setWatermarkOpen(false);
    setWatermarks([]);
    setRenamingProject(false);
    setDirtyTargetTableHint(undefined);
    setDirtyOpenNonce(0);
    setActiveBatchId(urlBatchId);
    setVisitedTabs({
      prepare: resolvedTab === 'prepare',
      dag: resolvedTab === 'dag',
      monitor: resolvedTab === 'monitor',
      verify: resolvedTab === 'verify',
    });
    loadWorkspace();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [projectId]);

  // Keep local tab / batchId synced with browser Back/Forward URL changes
  useEffect(() => {
    setActiveTab(resolvedTab);
    setVisitedTabs((prev) => (prev[resolvedTab] ? prev : { ...prev, [resolvedTab]: true }));
    if (urlBatchId !== undefined) {
      setActiveBatchId(urlBatchId);
    }
  }, [resolvedTab, urlBatchId]);

  const activeBatchIdRef = useRef(activeBatchId);
  activeBatchIdRef.current = activeBatchId;

  const switchTab = useCallback(
    (key: TabKey, batchId?: string) => {
      setActiveTab(key);
      setVisitedTabs((prev) => (prev[key] ? prev : { ...prev, [key]: true }));
      const nextBatch = batchId ?? activeBatchIdRef.current;
      if (batchId) setActiveBatchId(batchId);
      const params: Record<string, string> = { tab: key };
      if (nextBatch) {
        params.batchId = nextBatch;
      }
      setSearchParams(params);
    },
    [setSearchParams]
  );

  const handleBatchStarted = useCallback(
    (batchId: string) => {
      switchTab('monitor', batchId);
      void refreshTelemetry();
    },
    [switchTab, refreshTelemetry]
  );

  const handleSelectMonitorBatch = useCallback(
    (bid: string) => {
      setActiveBatchId(bid);
      setSearchParams({ tab: 'monitor', batchId: bid }, { replace: true });
    },
    [setSearchParams]
  );

  const handleOpenDirtyAndVerify = useCallback(
    (bid: string, targetTable?: string) => {
      setDirtyTargetTableHint(targetTable);
      setDirtyOpenNonce((n) => n + 1);
      switchTab('verify', bid);
    },
    [switchTab]
  );

  const handleStartRenameProject = useCallback(() => {
    if (!project) return;
    setProjectNameDraft(project.name || '');
    setRenamingProject(true);
  }, [project]);

  const handleSaveProjectName = useCallback(async () => {
    if (!project || savingProjectName) return;
    const trimmed = projectNameDraft.trim();
    if (!trimmed) {
      message.warning('批次名称不能为空');
      return;
    }
    if (trimmed === (project.name || '').trim()) {
      setRenamingProject(false);
      return;
    }
    setSavingProjectName(true);
    try {
      const updated = await api.updateProject(project.id, {
        name: trimmed,
        projectCode: project.projectCode,
        moduleId: project.moduleId,
        sortOrder: project.sortOrder,
        sourceDsId: project.sourceDsId,
        sourceSchema: project.sourceSchema,
        targetDsId: project.targetDsId,
        targetSchema: project.targetSchema,
        remark: project.remark,
      });
      setProject(updated);
      setSiblings((prev) => prev.map((item) => (item.id === updated.id ? { ...item, name: updated.name } : item)));
      onProjectLoaded?.(updated, currentModule);
      setRenamingProject(false);
      message.success(`批次名称已修改为「${updated.name}」`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '修改批次名称失败');
    } finally {
      setSavingProjectName(false);
    }
  }, [currentModule, onProjectLoaded, project, projectNameDraft, savingProjectName]);

  const handleSwitchSibling = useCallback(
    (targetProjectId: string) => {
      if (!targetProjectId || targetProjectId === projectId) return;
      navigate(`/projects/${targetProjectId}/workspace?tab=${activeTab}`);
    },
    [activeTab, navigate, projectId]
  );

  const siblingMenuItems = useMemo(
    () =>
      siblings.map((s, idx) => {
        const order = s.sortOrder && s.sortOrder > 0 ? s.sortOrder : idx + 1;
        const isCurrent = s.id === project?.id;
        return {
          key: s.id,
          label: (
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 12,
                minWidth: 230,
                maxWidth: 340,
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 7, minWidth: 0 }}>
                <span
                  className="mono"
                  style={{
                    fontSize: 'var(--fs-2xs)',
                    fontWeight: 600,
                    color: isCurrent ? 'var(--brand-text)' : 'var(--text-subtle)',
                    flexShrink: 0,
                  }}
                >
                  #{order}
                </span>
                <span
                  style={{
                    fontWeight: isCurrent ? 600 : 500,
                    color: isCurrent ? 'var(--brand-text)' : 'var(--text-primary)',
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                  }}
                >
                  {s.name}
                </span>
              </div>
              {isCurrent && <Check size={13} strokeWidth={2.3} color="var(--brand-primary)" style={{ flexShrink: 0 }} />}
            </div>
          ),
          onClick: () => handleSwitchSibling(s.id),
        };
      }),
    [handleSwitchSibling, project?.id, siblings]
  );

  const handleSelectVerifyBatch = useCallback(
    (bid: string) => {
      setActiveBatchId(bid);
      setSearchParams({ tab: 'verify', batchId: bid }, { replace: true });
    },
    [setSearchParams]
  );

  const activeProject = project && project.id === projectId ? project : null;

  if (!projectId || loadError || (!loading && !activeProject)) {
    return (
      <Result
        status="error"
        title="无法加载批次工作台"
        subTitle={loadError || '该迁移批次可能已被删除或暂不可访问。'}
        extra={
          <Space>
            <Button onClick={() => navigate('/projects')}>返回批次列表</Button>
            <Button type="primary" icon={<RefreshCw size={14} strokeWidth={1.8} />} onClick={loadWorkspace}>
              重新加载
            </Button>
          </Space>
        }
      />
    );
  }

  if (loading && !activeProject && activeTab !== 'dag') {
    return (
      <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 12, padding: 96 }}>
        <Spin size="large" />
        <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>加载批次工作台...</span>
      </div>
    );
  }

  const srcMetaLabel = activeProject
    ? `${sourceDs?.name || activeProject.sourceDsId}${sourceDs?.dbType ? ` (${sourceDs.dbType})` : ''} · ${activeProject.sourceSchema}`
    : '';
  const tgtMetaLabel = activeProject
    ? `${targetDs?.name || activeProject.targetDsId}${targetDs?.dbType ? ` (${targetDs.dbType})` : ''} · ${activeProject.targetSchema}`
    : '';
  const moduleColor = currentModule ? getModuleColorMeta(currentModule.colorTone) : null;
  const moduleBackUrl = currentModule
    ? `/projects?moduleId=${encodeURIComponent(currentModule.id)}`
    : '/projects?moduleId=UNGROUPED';
  const currentSiblingIdx = activeProject ? siblings.findIndex((s) => s.id === activeProject.id) : -1;
  const prevSibling = currentSiblingIdx > 0 ? siblings[currentSiblingIdx - 1] : null;
  const nextSibling =
    currentSiblingIdx >= 0 && currentSiblingIdx < siblings.length - 1
      ? siblings[currentSiblingIdx + 1]
      : null;
  const currentBatchOrder =
    activeProject && activeProject.sortOrder && activeProject.sortOrder > 0
      ? activeProject.sortOrder
      : currentSiblingIdx >= 0
        ? currentSiblingIdx + 1
        : null;

  const batchToolMenuItems = [
    {
      key: 'table-seq',
      icon: <Hash size={14} strokeWidth={1.9} />,
      disabled: !activeProject,
      label: (
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, minWidth: 210 }}>
          <span>业务序列表配置</span>
          {tableSeqEnabled ? (
            <StatusPill tone="green" mono>
              {tableSeqTableName || '已启用'}
            </StatusPill>
          ) : (
            <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>未启用</span>
          )}
        </div>
      ),
      onClick: () => {
        if (activeProject) setTableSeqOpen(true);
      },
    },
    {
      key: 'watermarks',
      icon: <Gauge size={14} strokeWidth={1.8} />,
      label: '增量同步水位线管理',
      onClick: handleOpenWatermarks,
    },
  ];

  return (
    <div>
      {/* Workspace Header */}
      <div className="ws-header-bar">
        <div className="ws-header-left">
          <Button
            size="small"
            icon={<ArrowLeft size={14} strokeWidth={1.8} />}
            onClick={() => navigate(currentModule ? moduleBackUrl : '/projects')}
          >
            批次列表
          </Button>
          {activeProject ? (
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              {currentModule && moduleColor ? (
                <Tooltip
                  title={`所属业务模块：${currentModule.name}${
                    currentModule.owner ? ` · 负责人：${currentModule.owner}` : ''
                  }（点击查看该模块全部批次）`}
                >
                  <button
                    type="button"
                    className="module-badge-pill is-clickable"
                    style={{
                      background: moduleColor.soft,
                      color: moduleColor.text,
                      borderColor: moduleColor.border,
                    }}
                    onClick={() => navigate(moduleBackUrl)}
                  >
                    <span className="mod-color-dot" style={{ background: moduleColor.hex }} />
                    <span className="module-badge-pill-name" style={{ maxWidth: 160 }}>
                      {currentModule.name}
                    </span>
                  </button>
                </Tooltip>
              ) : (
                <Tooltip title="该批次尚未归入业务模块（点击查看未分组批次）">
                  <button
                    type="button"
                    className="module-badge-pill is-clickable"
                    onClick={() => navigate('/projects?moduleId=UNGROUPED')}
                  >
                    未分组
                  </button>
                </Tooltip>
              )}
              {Boolean(currentModule && currentBatchOrder !== null) && (
                <span className="workspace-batch-order-pill mono">第 {currentBatchOrder} 批</span>
              )}
              {renamingProject ? (
                <Space size={6}>
                  <Input
                    size="small"
                    autoFocus
                    style={{ width: 260, fontWeight: 600 }}
                    value={projectNameDraft}
                    disabled={savingProjectName}
                    maxLength={128}
                    placeholder="输入新的批次名称"
                    onChange={(e) => setProjectNameDraft(e.target.value)}
                    onPressEnter={() => void handleSaveProjectName()}
                    onKeyDown={(e) => {
                      if (e.key === 'Escape') {
                        setRenamingProject(false);
                      }
                    }}
                  />
                  <Tooltip title="保存批次名称 (Enter)">
                    <Button
                      size="small"
                      type="primary"
                      loading={savingProjectName}
                      aria-label="保存批次名称"
                      icon={<Check size={13} strokeWidth={2.2} />}
                      onClick={() => void handleSaveProjectName()}
                    />
                  </Tooltip>
                  <Tooltip title="取消 (Esc)">
                    <Button
                      size="small"
                      disabled={savingProjectName}
                      aria-label="取消重命名"
                      icon={<X size={13} strokeWidth={2} />}
                      onClick={() => setRenamingProject(false)}
                    />
                  </Tooltip>
                </Space>
              ) : (
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                  <span
                    style={{ fontSize: 'var(--fs-lg)', fontWeight: 650, letterSpacing: '-0.02em', cursor: 'text' }}
                    title="双击或点击右侧铅笔图标修改批次名称"
                    onDoubleClick={handleStartRenameProject}
                  >
                    {activeProject.name}
                  </span>
                  <Tooltip title="修改批次名称">
                    <button
                      type="button"
                      className="inline-rename-btn"
                      aria-label="修改批次名称"
                      onClick={handleStartRenameProject}
                    >
                      <Pencil size={13} strokeWidth={1.9} />
                    </button>
                  </Tooltip>
                </span>
              )}
              {activeProject.projectCode && (
                <StatusPill tone="neutral" mono>
                  {activeProject.projectCode}
                </StatusPill>
              )}
              {siblings.length > 1 && (
                <div className="ws-batch-switcher" role="group" aria-label="同模块批次快切">
                  <Tooltip
                    title={
                      prevSibling
                        ? `上一批：${prevSibling.name}`
                        : '已是当前分组第一批'
                    }
                  >
                    <button
                      type="button"
                      className="ws-batch-switcher-nav"
                      aria-label="切换至上一批"
                      disabled={!prevSibling}
                      onClick={() => prevSibling && handleSwitchSibling(prevSibling.id)}
                    >
                      <ChevronLeft size={14} strokeWidth={2} />
                    </button>
                  </Tooltip>
                  <Dropdown trigger={['click']} menu={{ items: siblingMenuItems }}>
                    <button
                      type="button"
                      className="ws-batch-switcher-trigger"
                      title={`当前为同模块第 ${currentSiblingIdx + 1} / ${siblings.length} 批，点击展开切换`}
                    >
                      <span className="ws-batch-switcher-idx mono">
                        #{currentBatchOrder ?? currentSiblingIdx + 1}/{siblings.length}
                      </span>
                      <span className="ws-batch-switcher-name">切换批次</span>
                      <ChevronDown size={12} strokeWidth={2} style={{ flexShrink: 0, color: 'var(--text-subtle)' }} />
                    </button>
                  </Dropdown>
                  <Tooltip
                    title={
                      nextSibling
                        ? `下一批：${nextSibling.name}`
                        : '已是当前分组最后一批'
                    }
                  >
                    <button
                      type="button"
                      className="ws-batch-switcher-nav"
                      aria-label="切换至下一批"
                      disabled={!nextSibling}
                      onClick={() => nextSibling && handleSwitchSibling(nextSibling.id)}
                    >
                      <ChevronRight size={14} strokeWidth={2} />
                    </button>
                  </Tooltip>
                </div>
              )}
            </div>
          ) : (
            <div style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
              <Spin size="small" />
              <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
                正在加载批次信息...
              </span>
            </div>
          )}
        </div>

        <div className="ws-header-right">
          {activeProject ? (
            <>
              <Tooltip title={`来源库：${srcMetaLabel}`}>
                <span style={{ display: 'inline-flex' }}>
                  <StatusPill tone="neutral" mono className="ws-ds-pill">
                    <span className="ws-ds-pill-text">源 · {srcMetaLabel}</span>
                  </StatusPill>
                </span>
              </Tooltip>
              <ArrowRight size={13} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
              <Tooltip title={`目标库：${tgtMetaLabel}`}>
                <span style={{ display: 'inline-flex' }}>
                  <StatusPill tone="green" mono className="ws-ds-pill">
                    <span className="ws-ds-pill-text">目 · {tgtMetaLabel}</span>
                  </StatusPill>
                </span>
              </Tooltip>
            </>
          ) : (
            <StatusPill tone="neutral" mono>
              正在加载数据源...
            </StatusPill>
          )}
          <Tooltip title="输入任意老表或新表主键，毫秒级点查全链路清洗/字典/公式变换轨迹与理论值/实际值 Diff">
            <Button
              size="small"
              disabled={!activeProject}
              icon={<ScanSearch size={13} strokeWidth={1.9} />}
              onClick={() => handleOpenRowXRay()}
              style={{
                borderColor: 'var(--brand-border, #c7d2fe)',
                background: 'var(--brand-soft, #eef2ff)',
                color: 'var(--brand-text, #4338ca)',
                fontWeight: 550,
              }}
            >
              单条数据 X 光
            </Button>
          </Tooltip>
          <Dropdown trigger={['click']} placement="bottomRight" disabled={!activeProject} menu={{ items: batchToolMenuItems }}>
            <Tooltip
              title={
                tableSeqEnabled
                  ? `批次工具（已启用业务序列表：${tableSeqTableName}；含增量水位线管理）`
                  : '批次工具：配置业务序列表与管理增量同步水位线'
              }
            >
              <Button size="small" disabled={!activeProject} icon={<Wrench size={13} strokeWidth={1.8} />}>
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                  <span>批次工具</span>
                  {tableSeqEnabled && (
                    <span
                      style={{
                        width: 6,
                        height: 6,
                        borderRadius: '50%',
                        background: 'var(--status-green)',
                        display: 'inline-block',
                      }}
                    />
                  )}
                  <ChevronDown size={12} strokeWidth={2} />
                </span>
              </Button>
            </Tooltip>
          </Dropdown>
        </div>
      </div>

      {/* Unified 4-Stage Pipeline Stepper with Live Telemetry Badges */}
      <div className="geist-stepper" role="tablist" aria-label="迁移工作台阶段导航">
        {PIPELINE_STEPS.map((st) => {
          const isActive = st.key === activeTab;
          let badge: { label: string; tone: PillTone; pulse?: boolean } | null = null;
          if (st.key === 'dag' && telemetry.totalJobs > 0) {
            badge = {
              label: `${telemetry.enabledJobs}/${telemetry.totalJobs} 启用`,
              tone: telemetry.enabledJobs > 0 ? 'neutral' : 'amber',
            };
          } else if (st.key === 'monitor' && telemetry.latestBatch) {
            const bst = (telemetry.latestBatch.status || '').toUpperCase();
            if (bst === 'RUNNING') {
              badge = { label: '运行中', tone: 'blue', pulse: true };
            } else if (bst === 'PAUSED') {
              badge = { label: '已暂停', tone: 'amber' };
            } else if (bst === 'SUCCESS' || bst === 'COMPLETED') {
              badge = { label: '最近成功', tone: 'green' };
            } else if (bst === 'FAILED' || bst === 'PARTIAL_FAILED' || bst === 'FUSED') {
              badge = { label: '含异常', tone: 'red' };
            }
          } else if (st.key === 'verify' && telemetry.latestBatch) {
            const dirty = Number(telemetry.latestBatch.totalDirty || 0);
            if (dirty > 0) {
              badge = { label: `${dirty.toLocaleString()} 条异常`, tone: 'red' };
            } else if (telemetry.latestBatch.status === 'SUCCESS' || telemetry.latestBatch.status === 'COMPLETED') {
              badge = { label: '0 异常', tone: 'green' };
            }
          }
          return (
            <button
              key={st.key}
              type="button"
              role="tab"
              aria-selected={isActive}
              className={`geist-step-item${isActive ? ' is-active' : ''}`}
              onClick={() => switchTab(st.key)}
            >
              <span className="geist-step-num">{st.num}</span>
              <div style={{ minWidth: 0, flex: 1 }}>
                <div className="geist-step-head">
                  <div className="geist-step-title">{st.title}</div>
                  {badge && (
                    <StatusPill tone={badge.tone} mono dot={badge.pulse} pulse={badge.pulse}>
                      {badge.label}
                    </StatusPill>
                  )}
                </div>
                <div className="geist-step-desc">{st.desc}</div>
              </div>
            </button>
          );
        })}
      </div>

      {/* Initial guidance banner when a brand-new project has 0 mapping jobs */}
      {telemetry.loaded && telemetry.totalJobs === 0 && !rawUrlTab && !guideDismissed && activeTab === 'dag' && (
        <Alert
          type="info"
          showIcon
          closable
          onClose={() => setGuideDismissed(true)}
          style={{ marginBottom: 14, borderRadius: 8 }}
          message="新批次上手引导：当前尚未配置映射任务"
          description="若目标库尚未建表或需要提前排查中文超长/大字段风险，建议先进入「步骤 01」执行迁前检查与结构迁移 DDL；若目标表已就绪，也可直接在下方一键「批量建任务」。"
          action={
            <Button
              size="small"
              type="primary"
              icon={<ArrowRight size={13} strokeWidth={2} />}
              onClick={() => switchTab('prepare')}
            >
              前往步骤 01：迁前检查
            </Button>
          }
        />
      )}

      {/* Active Workspace Surface (keep prepare & dag alive after first visit to preserve precheck/filter state) */}
      <div style={{ width: '100%' }}>
        <Suspense fallback={<TabLoadingFallback />}>
          {visitedTabs.prepare && activeProject && (
            <div style={{ display: activeTab === 'prepare' ? 'block' : 'none' }}>
              <PreImportTab
                project={activeProject}
                sourceDs={sourceDs}
                active={activeTab === 'prepare'}
                onGoToDag={() => switchTab('dag')}
              />
            </div>
          )}
          {activeTab === 'prepare' && !activeProject && <TabLoadingFallback />}
          {visitedTabs.dag && (
            <div style={{ display: activeTab === 'dag' ? 'block' : 'none' }}>
              <DagOrchestrationTab
                projectId={projectId}
                project={activeProject}
                targetDsName={targetDs?.name}
                onBatchStarted={handleBatchStarted}
                onJobsChanged={() => void refreshTelemetry()}
              />
            </div>
          )}
          {activeTab === 'monitor' &&
            (activeProject ? (
              <ExecutionMonitorTab
                project={activeProject}
                targetDsName={targetDs?.name}
                selectedBatchId={activeBatchId}
                onSelectBatch={handleSelectMonitorBatch}
                onOpenDirtyAndVerify={handleOpenDirtyAndVerify}
              />
            ) : (
              <TabLoadingFallback />
            ))}
          {visitedTabs.verify && activeProject && (
            <div style={{ display: activeTab === 'verify' ? 'block' : 'none' }}>
              <DirtyAndVerifyTab
                project={activeProject}
                selectedBatchId={activeBatchId}
                onSelectBatch={handleSelectVerifyBatch}
                initialTableFilter={dirtyTargetTableHint}
                openDirtyNonce={dirtyOpenNonce}
                onConsumeInitialTableFilter={() => setDirtyTargetTableHint(undefined)}
                onOpenRowXRay={handleOpenRowXRay}
              />
            </div>
          )}
          {activeTab === 'verify' && !activeProject && <TabLoadingFallback />}
        </Suspense>
      </div>

      {rowXRayOpen && activeProject && (
        <Suspense fallback={null}>
          <RowXRayDrawer
            open={rowXRayOpen}
            projectId={activeProject.id}
            initialTargetTable={rowXRayInit.targetTable}
            initialPkValue={rowXRayInit.pkValue}
            initialLookupBy={rowXRayInit.lookupBy}
            onClose={() => setRowXRayOpen(false)}
          />
        </Suspense>
      )}

      {/* Workspace-level Incremental Watermark Quick Drawer */}
      <Drawer
        open={watermarkOpen}
        onClose={() => setWatermarkOpen(false)}
        width="min(840px, 92vw)"
        destroyOnHidden
        title={
          <Space size={8} wrap>
            <Gauge size={16} strokeWidth={1.8} />
            <span>增量同步水位线管理</span>
            <StatusPill tone="neutral" mono>
              {watermarks.length} 条记录
            </StatusPill>
          </Space>
        }
        extra={
          <Button
            size="small"
            icon={<RefreshCw size={13} strokeWidth={1.8} />}
            loading={watermarksLoading}
            onClick={() => void loadWatermarks()}
          >
            刷新
          </Button>
        }
      >
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 14, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
          message="开启「增量同步」的映射任务每次成功运行后会自动记录最新水位线（时间戳 / 自增 ID / 字符位点）。如需重跑全量数据，可点击右侧「重置水位线」清空断点。"
        />
        {watermarks.length === 0 && !watermarksLoading ? (
          <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description="当前迁移批次尚未产生增量水位线记录（可在任意任务的映射编辑器中开启增量同步）"
          />
        ) : (
          <Table<MigJobWatermark>
            size="small"
            rowKey="id"
            loading={watermarksLoading}
            dataSource={watermarks}
            scroll={{ x: 'max-content' }}
            pagination={{ pageSize: 15, showTotal: (t) => `共 ${t} 条水位线` }}
            columns={[
              {
                title: '任务名称 / 编码',
                dataIndex: 'jobCode',
                width: 210,
                render: (code: string) => (
                  <div>
                    <div style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                      {telemetry.jobNameByCode[code] || code}
                    </div>
                    <div className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                      {code}
                    </div>
                  </div>
                ),
              },
              {
                title: '水位字段 / 类型',
                key: 'col',
                width: 170,
                render: (_: unknown, r: MigJobWatermark) => (
                  <Space size={6} wrap>
                    <span className="code-inline">{r.watermarkCol}</span>
                    <StatusPill tone="blue" mono>
                      {r.watermarkType}
                    </StatusPill>
                  </Space>
                ),
              },
              {
                title: '当前水位值',
                dataIndex: 'watermarkVal',
                width: 190,
                render: (v?: string) => (
                  <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                    {v || '-'}
                  </span>
                ),
              },
              {
                title: '更新时间',
                dataIndex: 'updatedAt',
                width: 162,
                render: (v?: string) => (
                  <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    {v ? v.replace('T', ' ').slice(0, 19) : '-'}
                  </span>
                ),
              },
              {
                title: '操作',
                key: 'action',
                width: 112,
                fixed: 'right',
                align: 'right',
                render: (_: unknown, r: MigJobWatermark) => (
                  <Popconfirm
                    title={`确认重置「${telemetry.jobNameByCode[r.jobCode] || r.jobCode}」的增量水位线？`}
                    description="重置后将清空当前已记录的增量位点，下次执行该任务时会重新按初始水位或全量拉取。"
                    okText="确认重置"
                    cancelText="取消"
                    okButtonProps={{ danger: true }}
                    onConfirm={() => handleResetWatermark(r)}
                  >
                    <Button
                      size="small"
                      danger
                      loading={resettingWatermarkId === r.jobId}
                      icon={<RotateCcw size={12} strokeWidth={1.8} />}
                    >
                      重置
                    </Button>
                  </Popconfirm>
                ),
              },
            ]}
          />
        )}
      </Drawer>

      {tableSeqOpen && activeProject && (
        <Suspense fallback={null}>
          <TableSequenceModal
            open={tableSeqOpen}
            project={activeProject}
            onClose={() => setTableSeqOpen(false)}
            onSaved={(saved) => {
              setTableSeqEnabled(Boolean(saved.enabled));
              setTableSeqTableName(saved.tableName || '');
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
    </div>
  );
}
