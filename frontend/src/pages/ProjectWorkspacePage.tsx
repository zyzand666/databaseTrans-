import React, { Suspense, lazy, useCallback, useEffect, useRef, useState } from 'react';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { Alert, Button, Drawer, Empty, Input, Popconfirm, Result, Space, Spin, Table, Tooltip, message } from 'antd';
import { ArrowLeft, ArrowRight, Check, Gauge, Hash, Pencil, RefreshCw, RotateCcw, ScanSearch, X } from 'lucide-react';
import { api } from '../api/client';
import type { MigDatasource, MigExecBatch, MigJobWatermark, MigMappingJob, MigProject, TableSequenceConfig } from '../types/migrator';
import { StatusPill, type PillTone } from '../components/ui/GeistUI';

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
  onProjectLoaded?: (project: MigProject | null) => void;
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
  const [sourceDs, setSourceDs] = useState<MigDatasource | null>(null);
  const [targetDs, setTargetDs] = useState<MigDatasource | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [renamingProject, setRenamingProject] = useState(false);
  const [projectNameDraft, setProjectNameDraft] = useState('');
  const [savingProjectName, setSavingProjectName] = useState(false);
  const [dirtyTargetTableHint, setDirtyTargetTableHint] = useState<string | undefined>(undefined);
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
      setRowXRayInit({ targetTable, pkValue, lookupBy });
      setRowXRayOpen(true);
    },
    []
  );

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
    try {
      const [jobs, batches] = await Promise.all([
        api.listJobs(id, false).catch(() => [] as MigMappingJob[]),
        api.listBatches(id).catch(() => [] as MigExecBatch[]),
      ]);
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
    setLoading(true);
    setLoadError(null);
    // Start telemetry prefetch in parallel with project+datasources (coalesced with child tab calls via client dedup)
    void refreshTelemetry(projectId);
    try {
      const [p, dsList] = await Promise.all([api.getProject(projectId), api.listDatasources()]);
      setProject(p);
      setSourceDs(dsList.find((d) => d.id === p.sourceDsId) || null);
      setTargetDs(dsList.find((d) => d.id === p.targetDsId) || null);
      onProjectLoaded?.(p);
    } catch (e: unknown) {
      const msg = e instanceof Error ? e.message : '加载迁移批次失败';
      setLoadError(msg);
      setProject(null);
      onProjectLoaded?.(null);
      message.error(msg);
    } finally {
      setLoading(false);
    }
  }, [projectId, onProjectLoaded, refreshTelemetry]);

  useEffect(() => {
    setGuideDismissed(false);
    setWatermarkOpen(false);
    setWatermarks([]);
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
        sourceDsId: project.sourceDsId,
        sourceSchema: project.sourceSchema,
        targetDsId: project.targetDsId,
        targetSchema: project.targetSchema,
        remark: project.remark,
      });
      setProject(updated);
      onProjectLoaded?.(updated);
      setRenamingProject(false);
      message.success(`批次名称已修改为「${updated.name}」`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '修改批次名称失败');
    } finally {
      setSavingProjectName(false);
    }
  }, [onProjectLoaded, project, projectNameDraft, savingProjectName]);

  const handleSelectVerifyBatch = useCallback(
    (bid: string) => {
      setActiveBatchId(bid);
      setSearchParams({ tab: 'verify', batchId: bid }, { replace: true });
    },
    [setSearchParams]
  );

  if (loading) {
    return (
      <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 12, padding: 96 }}>
        <Spin size="large" />
        <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>加载批次工作台...</span>
      </div>
    );
  }

  if (loadError || !project) {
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

  const srcMetaLabel = `${sourceDs?.name || project.sourceDsId}${sourceDs?.dbType ? ` (${sourceDs.dbType})` : ''} · ${project.sourceSchema}`;
  const tgtMetaLabel = `${targetDs?.name || project.targetDsId}${targetDs?.dbType ? ` (${targetDs.dbType})` : ''} · ${project.targetSchema}`;

  return (
    <div>
      {/* Workspace Header */}
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          marginBottom: 16,
          flexWrap: 'wrap',
          gap: 12,
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <Button
            size="small"
            icon={<ArrowLeft size={14} strokeWidth={1.8} />}
            onClick={() => navigate('/projects')}
          >
            批次列表
          </Button>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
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
                  {project.name}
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
            {project.projectCode && (
              <StatusPill tone="neutral" mono>
                {project.projectCode}
              </StatusPill>
            )}
          </div>
        </div>

        <Space size={6} wrap>
          <StatusPill tone="neutral" mono>
            来源库 · {srcMetaLabel}
          </StatusPill>
          <ArrowRight size={13} color="var(--text-subtle)" />
          <StatusPill tone="green" mono>
            目标库 · {tgtMetaLabel}
          </StatusPill>
          <Tooltip title="输入任意老表或新表主键，毫秒级点查全链路清洗/字典/公式变换轨迹与理论值/实际值 Diff">
            <Button
              size="small"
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
          <Tooltip
            title={
              tableSeqEnabled
                ? `已启用业务序列表「${tableSeqTableName}」，可在映射表达式中直接使用 tableSeq('CODE', 8)，迁完自动回写`
                : '配置新库公共序列表，支持在主键公式中用 tableSeq(\'CODE\', 8) 前后拼接并在迁完后自动回写序列表'
            }
          >
            <Button
              size="small"
              icon={<Hash size={13} strokeWidth={1.9} />}
              onClick={() => setTableSeqOpen(true)}
              style={
                tableSeqEnabled
                  ? {
                      borderColor: 'var(--status-green-border, #a7f3d0)',
                      background: 'var(--status-green-soft, #ecfdf5)',
                      color: 'var(--status-green-text, #047857)',
                      fontWeight: 550,
                    }
                  : undefined
              }
            >
              {tableSeqEnabled ? (
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                  <span>业务序列表 ·</span>
                  <span
                    className="mono"
                    style={{
                      maxWidth: 140,
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                      display: 'inline-block',
                      verticalAlign: 'bottom',
                    }}
                  >
                    {tableSeqTableName}
                  </span>
                </span>
              ) : (
                '业务序列表'
              )}
            </Button>
          </Tooltip>
          <Tooltip title="查看并管理当前批次下所有任务的增量同步水位线，支持一键重置重跑">
            <Button
              size="small"
              icon={<Gauge size={13} strokeWidth={1.8} />}
              onClick={handleOpenWatermarks}
            >
              增量水位线
            </Button>
          </Tooltip>
        </Space>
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
          {visitedTabs.prepare && (
            <div style={{ display: activeTab === 'prepare' ? 'block' : 'none' }}>
              <PreImportTab
                project={project}
                sourceDs={sourceDs}
                active={activeTab === 'prepare'}
                onGoToDag={() => switchTab('dag')}
              />
            </div>
          )}
          {visitedTabs.dag && (
            <div style={{ display: activeTab === 'dag' ? 'block' : 'none' }}>
              <DagOrchestrationTab
                project={project}
                targetDsName={targetDs?.name}
                onBatchStarted={handleBatchStarted}
                onJobsChanged={() => void refreshTelemetry()}
              />
            </div>
          )}
          {activeTab === 'monitor' && (
            <ExecutionMonitorTab
              project={project}
              targetDsName={targetDs?.name}
              selectedBatchId={activeBatchId}
              onSelectBatch={handleSelectMonitorBatch}
              onOpenDirtyAndVerify={handleOpenDirtyAndVerify}
            />
          )}
          {activeTab === 'verify' && (
            <DirtyAndVerifyTab
              project={project}
              selectedBatchId={activeBatchId}
              onSelectBatch={handleSelectVerifyBatch}
              initialTableFilter={dirtyTargetTableHint}
              onConsumeInitialTableFilter={() => setDirtyTargetTableHint(undefined)}
              onOpenRowXRay={handleOpenRowXRay}
            />
          )}
        </Suspense>
      </div>

      {rowXRayOpen && (
        <Suspense fallback={null}>
          <RowXRayDrawer
            open={rowXRayOpen}
            projectId={project.id}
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

      <Suspense fallback={null}>
        <TableSequenceModal
          open={tableSeqOpen}
          project={project}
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
    </div>
  );
}
