import React, { Suspense, lazy, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import {
  Alert,
  Button,
  Card,
  Drawer,
  Dropdown,
  Empty,
  Input,
  Modal,
  Popconfirm,
  Popover,
  Segmented,
  Space,
  Spin,
  Table,
  Tooltip,
  message,
} from 'antd';
import type { InputRef, MenuProps } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  AlertTriangle,
  ArrowRight,
  BarChart3,
  Check,
  ChevronDown,
  ChevronUp,
  Copy,
  Database,
  Download,
  FlaskConical,
  FolderInput,
  FolderKanban,
  GitBranch,
  Inbox,
  Info,
  Layers,
  LayoutGrid,
  List,
  MoreHorizontal,
  PanelLeftClose,
  PanelLeftOpen,
  Pencil,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  Trash2,
  Upload as UploadIcon,
  X,
} from 'lucide-react';
import { api } from '../api/client';
import type {
  DeletedProjectVo,
  MigBusinessModule,
  MigDatasource,
  MigMappingJob,
  MigProject,
  SystemInfo,
} from '../types/migrator';
import { PageHeader, StatusPill, type PillTone } from '../components/ui/GeistUI';
import { getModuleColorMeta } from '../components/modules/moduleColors';
import '../styles/modules.css';
import '../styles/workspace-ux.css';

const JobImportModal = lazy(() => import('../components/workspace/JobImportModal'));
const BusinessModuleModal = lazy(() => import('../components/modules/BusinessModuleModal'));
const MoveModuleModal = lazy(() => import('../components/modules/MoveModuleModal'));
const ProjectUpsertModal = lazy(() => import('../components/projects/ProjectUpsertModal'));
const ProjectCloneModal = lazy(() => import('../components/projects/ProjectCloneModal'));

let workspaceChunksPrefetched = false;
function prefetchWorkspaceChunks() {
  if (workspaceChunksPrefetched) return;
  workspaceChunksPrefetched = true;
  void import('./ProjectWorkspacePage');
  void import('../components/workspace/DagOrchestrationTab');
}

interface Props {
  onInitDemo: () => Promise<void>;
  demoLoading: boolean;
}

const PROJECT_STATUS_META: Record<string, { label: string; tone: PillTone; pulse?: boolean }> = {
  READY: { label: '就绪', tone: 'blue' },
  DRAFT: { label: '草稿', tone: 'neutral' },
  ACTIVE: { label: '进行中', tone: 'blue' },
  RUNNING: { label: '迁移中', tone: 'blue', pulse: true },
  COMPLETED: { label: '已完成', tone: 'green' },
  DONE: { label: '已完成', tone: 'green' },
  SUCCESS: { label: '已完成', tone: 'green' },
  ARCHIVED: { label: '已归档', tone: 'neutral' },
  FAILED: { label: '异常', tone: 'red' },
  ERROR: { label: '异常', tone: 'red' },
  PARTIAL_FAIL: { label: '部分异常', tone: 'amber' },
};

const SIDER_COLLAPSED_STORAGE_KEY = 'dbm.projects.moduleSiderCollapsed';

export default function ProjectsPage({ onInitDemo, demoLoading }: Props) {
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();

  // Business module state
  const [modules, setModules] = useState<MigBusinessModule[]>([]);
  const [modulesLoading, setModulesLoading] = useState(false);
  const [modulesLoaded, setModulesLoaded] = useState(false);
  const [modulesFetchOk, setModulesFetchOk] = useState(false);
  const [ungroupedCount, setUngroupedCount] = useState(0);
  const [siderCollapsed, setSiderCollapsed] = useState<boolean>(() => {
    try {
      return window.localStorage.getItem(SIDER_COLLAPSED_STORAGE_KEY) === 'true';
    } catch {
      return false;
    }
  });
  const [moduleModalOpen, setModuleModalOpen] = useState(false);
  const [editingModule, setEditingModule] = useState<MigBusinessModule | null>(null);
  const [moveModalOpen, setMoveModalOpen] = useState(false);
  const [moveModalProjects, setMoveModalProjects] = useState<MigProject[]>([]);
  const [reorderingModule, setReorderingModule] = useState(false);
  const [reorderingBatch, setReorderingBatch] = useState(false);

  // Batch table selection state
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [selectedProjects, setSelectedProjects] = useState<MigProject[]>([]);

  // Projects list state
  const [projects, setProjects] = useState<MigProject[]>([]);
  const [projectTotal, setProjectTotal] = useState(0);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(10);
  const [datasources, setDatasources] = useState<MigDatasource[]>([]);
  const [metaLoaded, setMetaLoaded] = useState(false);
  const [sysInfo, setSysInfo] = useState<SystemInfo | null>(null);
  const [loading, setLoading] = useState(false);
  const [exportingId, setExportingId] = useState<string | null>(null);
  const [importModalProject, setImportModalProject] = useState<MigProject | null>(null);
  const [importModalJobs, setImportModalJobs] = useState<MigMappingJob[]>([]);
  const [importModalJobsLoading, setImportModalJobsLoading] = useState(false);
  const importJobsReqSeqRef = useRef(0);

  // Clone modal state
  const [cloneSource, setCloneSource] = useState<MigProject | null>(null);

  // Filters & view mode
  const [keywordInput, setKeywordInput] = useState('');
  const [keyword, setKeyword] = useState('');
  const [statusFilter, setStatusFilter] = useState<'ALL' | 'ACTIVE' | 'DONE' | 'FAILED'>('ALL');
  const [viewMode, setViewMode] = useState<'table' | 'cards'>(() => {
    try {
      const saved = window.localStorage.getItem('dbm.projects.viewMode');
      return saved === 'cards' ? 'cards' : 'table';
    } catch {
      return 'table';
    }
  });

  // Create / Edit batch modal state
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<MigProject | null>(null);
  const projectsAbortRef = useRef<AbortController | null>(null);
  const projectsReqSeqRef = useRef(0);

  // Inline rename state
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [renameDraft, setRenameDraft] = useState('');
  const [renamingSaving, setRenamingSaving] = useState(false);

  // Recycle bin state
  const [recycleOpen, setRecycleOpen] = useState(false);
  const [deletedProjects, setDeletedProjects] = useState<DeletedProjectVo[]>([]);
  const [recycleLoading, setRecycleLoading] = useState(false);
  const [restoringProjectId, setRestoringProjectId] = useState<string | null>(null);
  const [purgingProjectId, setPurgingProjectId] = useState<string | null>(null);
  const [clearingRecycleBin, setClearingRecycleBin] = useState(false);
  const [clearRecycleModalOpen, setClearRecycleModalOpen] = useState(false);
  const [clearRecycleConfirmText, setClearRecycleConfirmText] = useState('');
  const clearRecycleInputRef = useRef<InputRef>(null);
  const [recycleKeyword, setRecycleKeyword] = useState('');
  const keywordDebounceInitRef = useRef(true);

  // Derive selectedModuleFilter from URL query ?moduleId=xxx | UNGROUPED
  const urlModuleParam = searchParams.get('moduleId');
  const selectedModuleFilter = useMemo(() => {
    if (!urlModuleParam || !urlModuleParam.trim()) return 'ALL';
    if (urlModuleParam.trim().toUpperCase() === 'UNGROUPED') return 'UNGROUPED';
    return urlModuleParam.trim();
  }, [urlModuleParam]);

  const moduleMap = useMemo(() => new Map(modules.map((m) => [String(m.id), m])), [modules]);

  const activeModule = useMemo(() => {
    if (selectedModuleFilter === 'ALL' || selectedModuleFilter === 'UNGROUPED') return null;
    return moduleMap.get(String(selectedModuleFilter)) ?? null;
  }, [selectedModuleFilter, moduleMap]);

  const isSingleModule = Boolean(activeModule);

  const moduleBatchesSum = useMemo(
    () => modules.reduce((sum, m) => sum + (m.batchCount ?? 0), 0),
    [modules]
  );

  const allBatchesCount = modulesLoaded
    ? moduleBatchesSum + ungroupedCount
    : sysInfo?.projectCount ?? projectTotal;

  const selectModuleFilter = (nextFilter: string) => {
    const normalizedFilter = String(nextFilter);
    const nextParams = new URLSearchParams(searchParams);
    if (normalizedFilter === 'ALL') {
      nextParams.delete('moduleId');
    } else {
      nextParams.set('moduleId', normalizedFilter);
    }
    setSearchParams(nextParams, { replace: true });
    setPage(1);
    setSelectedRowKeys([]);
    setSelectedProjects([]);
  };

  // Reset stale moduleId in URL if that module no longer exists after modules finish loading
  useEffect(() => {
    if (!modulesLoaded || !modulesFetchOk) return;
    if (
      selectedModuleFilter !== 'ALL' &&
      selectedModuleFilter !== 'UNGROUPED' &&
      !moduleMap.has(String(selectedModuleFilter))
    ) {
      const nextParams = new URLSearchParams(searchParams);
      nextParams.delete('moduleId');
      setSearchParams(nextParams, { replace: true });
    }
  }, [modulesLoaded, modulesFetchOk, selectedModuleFilter, moduleMap, searchParams, setSearchParams]);

  const toggleSiderCollapsed = () => {
    setSiderCollapsed((prev) => {
      const next = !prev;
      try {
        window.localStorage.setItem(SIDER_COLLAPSED_STORAGE_KEY, String(next));
      } catch {
        // ignore storage errors
      }
      return next;
    });
  };

  const loadModules = async (forceRefresh = false) => {
    setModulesLoading(true);
    try {
      const summary = await api.listModulesSummary(forceRefresh);
      setModules(summary.modules ?? []);
      setUngroupedCount(summary.ungroupedCount ?? 0);
      setModulesFetchOk(true);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载业务模块失败');
    } finally {
      setModulesLoading(false);
      setModulesLoaded(true);
    }
  };

  const loadProjectsPage = async (
    nextPage = page,
    nextSize = pageSize,
    nextKw = keyword,
    nextStatusGroup = statusFilter,
    nextModuleFilter = selectedModuleFilter,
    forceRefresh = false
  ) => {
    projectsAbortRef.current?.abort();
    const controller = new AbortController();
    projectsAbortRef.current = controller;
    const reqSeq = ++projectsReqSeqRef.current;

    const isUngrouped = nextModuleFilter === 'UNGROUPED';
    const modId =
      nextModuleFilter !== 'ALL' && nextModuleFilter !== 'UNGROUPED'
        ? nextModuleFilter
        : undefined;
    const queryParams = {
      keyword: nextKw.trim() || undefined,
      statusGroup: nextStatusGroup !== 'ALL' ? nextStatusGroup : undefined,
      moduleId: modId,
      ungrouped: isUngrouped ? true : undefined,
      page: nextPage,
      pageSize: nextSize,
    };

    const cached = !forceRefresh ? api.peekProjectsPageCache(queryParams) : undefined;
    if (cached) {
      setProjects(cached.records);
      setProjectTotal(cached.total);
      setLoading(false);
    } else {
      setLoading(true);
    }

    try {
      const res = await api.pageProjects(queryParams, controller.signal, forceRefresh);
      if (reqSeq !== projectsReqSeqRef.current || controller.signal.aborted) return;
      if (res.records.length === 0 && nextPage > 1 && res.total > 0) {
        const clampedPage = Math.max(1, Math.ceil(res.total / nextSize));
        setProjectTotal(res.total);
        if (clampedPage !== page) {
          setPage(clampedPage);
        } else {
          void loadProjectsPage(
            clampedPage,
            nextSize,
            nextKw,
            nextStatusGroup,
            nextModuleFilter,
            forceRefresh
          );
        }
        return;
      }
      if (res !== cached) {
        setProjects(res.records);
        setProjectTotal(res.total);
      }
    } catch (e: unknown) {
      const errObj = e as { name?: string; code?: string } | null;
      if (
        controller.signal.aborted ||
        reqSeq !== projectsReqSeqRef.current ||
        errObj?.name === 'AbortError' ||
        errObj?.name === 'CanceledError' ||
        errObj?.code === 'ERR_CANCELED'
      ) {
        return;
      }
      message.error(e instanceof Error ? e.message : '加载迁移批次失败');
    } finally {
      if (reqSeq === projectsReqSeqRef.current) {
        setLoading(false);
      }
    }
  };

  const loadMeta = async (forceRefresh = false) => {
    try {
      const [dss, info] = await Promise.all([
        api.listDatasources(forceRefresh),
        api.getSystemInfo(true, forceRefresh),
      ]);
      setDatasources(dss);
      setSysInfo(info);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载数据源与系统概览失败');
    } finally {
      setMetaLoaded(true);
    }
  };

  const refreshSystemInfoOnly = async () => {
    try {
      setSysInfo(await api.getSystemInfo(true, true));
    } catch {
      // non-blocking KPI refresh
    }
  };

  const refreshProjectsAndStats = async (overrideModuleFilter?: string) => {
    await Promise.all([
      loadProjectsPage(
        page,
        pageSize,
        keyword,
        statusFilter,
        overrideModuleFilter ?? selectedModuleFilter,
        true
      ),
      loadModules(true),
      refreshSystemInfoOnly(),
    ]);
  };

  const loadDeletedProjects = async (silent = false) => {
    if (!silent) setRecycleLoading(true);
    try {
      const list = await api.listDeletedProjects();
      setDeletedProjects(list);
    } catch (e: unknown) {
      if (!silent) {
        message.error(e instanceof Error ? e.message : '加载回收站失败');
      }
    } finally {
      if (!silent) setRecycleLoading(false);
    }
  };

  const loadAll = async () => {
    await Promise.all([
      loadProjectsPage(page, pageSize, keyword, statusFilter, selectedModuleFilter, true),
      loadModules(true),
      loadMeta(true),
    ]);
  };

  useEffect(() => {
    void loadMeta(false);
    void loadModules(false);
    return () => {
      projectsAbortRef.current?.abort();
    };
  }, []);

  useEffect(() => {
    if (keywordDebounceInitRef.current) {
      keywordDebounceInitRef.current = false;
      return;
    }
    const t = setTimeout(() => {
      setPage(1);
      setKeyword(keywordInput);
    }, 250);
    return () => clearTimeout(t);
  }, [keywordInput]);

  useEffect(() => {
    void loadProjectsPage(page, pageSize, keyword, statusFilter, selectedModuleFilter, false);
    setSelectedRowKeys([]);
    setSelectedProjects([]);
  }, [page, pageSize, keyword, statusFilter, selectedModuleFilter]);

  const dsMap = useMemo(() => new Map(datasources.map((d) => [d.id, d])), [datasources]);

  const openCreate = () => {
    setEditing(null);
    setModalOpen(true);
  };

  const openEdit = (p: MigProject) => {
    setEditing(p);
    setModalOpen(true);
  };

  const openClone = (p: MigProject) => {
    setCloneSource(p);
  };

  const startInlineRename = (p: MigProject) => {
    setRenamingId(p.id);
    setRenameDraft(p.name || '');
  };

  const cancelInlineRename = () => {
    if (renamingSaving) return;
    setRenamingId(null);
    setRenameDraft('');
  };

  const saveInlineRename = async (p: MigProject) => {
    if (renamingSaving) return;
    const trimmed = renameDraft.trim();
    if (!trimmed) {
      message.warning('批次名称不能为空');
      return;
    }
    if (trimmed === (p.name || '').trim()) {
      setRenamingId(null);
      return;
    }
    const dup = projects.some(
      (item) => item.id !== p.id && (item.name || '').trim().toLowerCase() === trimmed.toLowerCase()
    );
    if (dup) {
      message.warning('批次名称已存在，请更换其他名称');
      return;
    }
    setRenamingSaving(true);
    try {
      const updated = await api.updateProject(p.id, {
        name: trimmed,
        projectCode: p.projectCode,
        sourceDsId: p.sourceDsId,
        sourceSchema: p.sourceSchema,
        targetDsId: p.targetDsId,
        targetSchema: p.targetSchema,
        remark: p.remark,
      });
      setProjects((prev) =>
        prev.map((item) =>
          item.id === p.id ? { ...item, name: updated.name, updatedAt: updated.updatedAt } : item
        )
      );
      setRenamingId(null);
      message.success(`批次名称已修改为「${updated.name}」`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '修改批次名称失败');
    } finally {
      setRenamingSaving(false);
    }
  };

  // Module sidebar actions
  const handleMoveModule = async (modId: string, delta: -1 | 1, e: React.MouseEvent) => {
    e.stopPropagation();
    if (reorderingModule) return;
    const idx = modules.findIndex((m) => m.id === modId);
    const swapIdx = idx + delta;
    if (idx < 0 || swapIdx < 0 || swapIdx >= modules.length) return;
    const nextList = [...modules];
    const [moved] = nextList.splice(idx, 1);
    nextList.splice(swapIdx, 0, moved);
    setModules(nextList);
    setReorderingModule(true);
    try {
      await api.reorderModules(nextList.map((m) => m.id));
      await loadModules(true);
    } catch (err: unknown) {
      message.error(err instanceof Error ? err.message : '调整业务模块顺序失败');
      await loadModules(true);
    } finally {
      setReorderingModule(false);
    }
  };

  const handleDeleteModule = async (mod: MigBusinessModule) => {
    try {
      await api.deleteModule(mod.id);
      message.success(`已删除业务模块「${mod.name}」，其下属批次已归入未分组`);
      if (selectedModuleFilter === String(mod.id)) {
        selectModuleFilter('ALL');
        await Promise.all([loadModules(true), refreshSystemInfoOnly()]);
      } else {
        await Promise.all([
          loadModules(true),
          loadProjectsPage(page, pageSize, keyword, statusFilter, selectedModuleFilter, true),
          refreshSystemInfoOnly(),
        ]);
      }
    } catch (err: unknown) {
      message.error(err instanceof Error ? err.message : '删除业务模块失败');
    }
  };

  // Reorder batches inside a single business module
  const canReorderBatches =
    isSingleModule && !keyword.trim() && statusFilter === 'ALL' && !reorderingBatch;

  const handleMoveBatchOrder = async (project: MigProject, delta: -1 | 1) => {
    if (!activeModule || !canReorderBatches) return;
    setReorderingBatch(true);
    try {
      let fullList = projects;
      if (projectTotal > projects.length) {
        const res = await api.pageProjects({
          moduleId: activeModule.id,
          page: 1,
          pageSize: Math.min(100, projectTotal),
        });
        fullList = res.records;
      }
      const idx = fullList.findIndex((p) => p.id === project.id);
      const swapIdx = idx + delta;
      if (idx < 0 || swapIdx < 0 || swapIdx >= fullList.length) return;
      const reordered = [...fullList];
      const [moved] = reordered.splice(idx, 1);
      reordered.splice(swapIdx, 0, moved);
      await api.reorderProjects(
        activeModule.id,
        reordered.map((p) => p.id)
      );
      message.success(`已将「${project.name}」调整为第 ${swapIdx + 1} 批`);
      await loadProjectsPage(page, pageSize, keyword, statusFilter, selectedModuleFilter, true);
    } catch (err: unknown) {
      message.error(err instanceof Error ? err.message : '调整批次顺序失败');
    } finally {
      setReorderingBatch(false);
    }
  };

  const handleExportTemplate = async (p: MigProject) => {
    setExportingId(p.id);
    try {
      const tpl = await api.exportTemplate(p.id);
      const blob = new Blob([JSON.stringify(tpl, null, 2)], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `${p.name}_template.json`;
      a.click();
      URL.revokeObjectURL(url);
      message.success('迁移模板 JSON 已导出');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导出模板失败');
    } finally {
      setExportingId(null);
    }
  };

  const openImportModal = (p: MigProject) => {
    const reqSeq = ++importJobsReqSeqRef.current;
    setImportModalJobs([]);
    setImportModalJobsLoading(true);
    setImportModalProject(p);
    void api
      .listJobs(p.id, false, false)
      .then((jobs) => {
        if (reqSeq !== importJobsReqSeqRef.current) return;
        setImportModalJobs(jobs);
      })
      .catch(() => {
        if (reqSeq !== importJobsReqSeqRef.current) return;
        setImportModalJobs([]);
      })
      .finally(() => {
        if (reqSeq === importJobsReqSeqRef.current) {
          setImportModalJobsLoading(false);
        }
      });
  };

  const handleDeleteProject = async (r: MigProject) => {
    try {
      await api.deleteProject(r.id);
      message.success(`已将迁移批次「${r.name}」移入回收站，可随时一键恢复`);
      if (projects.length <= 1 && page > 1) {
        setPage(page - 1);
        void Promise.all([loadModules(true), refreshSystemInfoOnly()]);
      } else {
        void refreshProjectsAndStats();
      }
      void loadDeletedProjects(true);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '删除失败');
    }
  };

  const handleRestoreProject = async (r: DeletedProjectVo) => {
    setRestoringProjectId(r.id);
    try {
      const restored = await api.restoreProject(r.id);
      message.success(`已一键恢复迁移批次「${restored.name}」`);
      await Promise.all([loadDeletedProjects(false), refreshProjectsAndStats()]);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '恢复迁移批次失败');
    } finally {
      setRestoringProjectId(null);
    }
  };

  const handlePurgeProject = async (r: DeletedProjectVo) => {
    setPurgingProjectId(r.id);
    try {
      await api.purgeRecycledProject(r.id);
      message.success(`已永久删除迁移批次「${r.name}」`);
      await Promise.all([loadDeletedProjects(false), refreshSystemInfoOnly()]);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '永久删除迁移批次失败');
    } finally {
      setPurgingProjectId(null);
    }
  };

  const handleClearRecycleBin = async () => {
    setClearingRecycleBin(true);
    try {
      await api.clearRecycleBin();
      message.success('已清空回收站');
      setClearRecycleModalOpen(false);
      setClearRecycleConfirmText('');
      await Promise.all([loadDeletedProjects(false), refreshSystemInfoOnly()]);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '清空回收站失败');
    } finally {
      setClearingRecycleBin(false);
    }
  };

  const confirmDeleteProject = (r: MigProject) => {
    Modal.confirm({
      title: `确认将迁移批次「${r.name}」移入回收站？`,
      content:
        '移入回收站后该批次将从列表中隐藏，但其名下的映射任务、历史版本快照与执行记录均会完整保留，可随时在「回收站」一键恢复。',
      okText: '移入回收站',
      cancelText: '取消',
      okButtonProps: { danger: true },
      onOk: () => handleDeleteProject(r),
    });
  };

  const buildRowMoreMenu = (r: MigProject): MenuProps => ({
    items: [
      {
        key: 'edit',
        label: '编辑批次配置',
        icon: <Pencil size={13} strokeWidth={1.8} />,
        onClick: () => openEdit(r),
      },
      {
        key: 'move',
        label: '调整所属业务模块',
        icon: <FolderInput size={13} strokeWidth={1.8} />,
        onClick: () => {
          setMoveModalProjects([r]);
          setMoveModalOpen(true);
        },
      },
      {
        key: 'clone',
        label: '克隆批次',
        icon: <Copy size={13} strokeWidth={1.8} />,
        onClick: () => openClone(r),
      },
      {
        key: 'export',
        label: exportingId === r.id ? '正在导出模板...' : '导出迁移模板 JSON',
        icon: <Download size={13} strokeWidth={1.8} />,
        disabled: exportingId === r.id,
        onClick: () => handleExportTemplate(r),
      },
      {
        key: 'import',
        label: '导入迁移模板 JSON',
        icon: <UploadIcon size={13} strokeWidth={1.8} />,
        onClick: () => openImportModal(r),
      },
      { type: 'divider' },
      {
        key: 'delete',
        label: '删除批次',
        icon: <Trash2 size={13} strokeWidth={1.8} />,
        danger: true,
        onClick: () => confirmDeleteProject(r),
      },
    ],
  });

  const handleViewModeChange = (next: 'table' | 'cards') => {
    setViewMode(next);
    setSelectedRowKeys([]);
    setSelectedProjects([]);
    try {
      window.localStorage.setItem('dbm.projects.viewMode', next);
    } catch {
      // ignore storage errors
    }
  };

  const renderModuleContextBanner = (mod: MigBusinessModule) => {
    const color = getModuleColorMeta(mod.colorTone);
    const srcDs = mod.defaultSourceDsId ? dsMap.get(mod.defaultSourceDsId) : undefined;
    const tgtDs = mod.defaultTargetDsId ? dsMap.get(mod.defaultTargetDsId) : undefined;
    const srcDsLabel = mod.defaultSourceDsName || srcDs?.name;
    const tgtDsLabel = mod.defaultTargetDsName || tgtDs?.name;
    const hasTemplate = Boolean(mod.defaultSourceDsId || mod.defaultTargetDsId);
    const pct = mod.progressPct ?? 0;
    const doneBatches = mod.completedBatchCount ?? 0;
    const totalBatches = mod.batchCount ?? 0;

    return (
      <div className="module-context-banner" style={{ borderLeftColor: color.hex }}>
        <div className="module-context-main">
          <div className="module-context-header">
            <span className="module-context-title">{mod.name}</span>
            {mod.moduleCode && <span className="module-context-code mono">{mod.moduleCode}</span>}
            {mod.owner && <StatusPill tone="neutral">负责人：{mod.owner}</StatusPill>}
            <span
              className="module-context-progress-pill mono"
              style={{
                background: color.soft,
                color: color.text,
                borderColor: color.border,
              }}
            >
              进度 {pct}% · {doneBatches}/{totalBatches} 批
            </span>
            {(mod.runningBatchCount ?? 0) > 0 && (
              <StatusPill tone="blue" dot pulse mono>
                {mod.runningBatchCount} 运行中
              </StatusPill>
            )}
            {(mod.warningBatchCount ?? 0) > 0 && (
              <StatusPill tone="red" dot mono>
                {mod.warningBatchCount} 异常
              </StatusPill>
            )}
            {hasTemplate ? (
              <Tooltip
                title={`默认库模板：${
                  srcDsLabel
                    ? `${srcDsLabel}${mod.defaultSourceSchema ? ` (${mod.defaultSourceSchema})` : ''}`
                    : '未指定源库'
                } → ${
                  tgtDsLabel
                    ? `${tgtDsLabel}${mod.defaultTargetSchema ? ` (${mod.defaultTargetSchema})` : ''}`
                    : '未指定目标库'
                }`}
              >
                <span className="module-context-template-pill mono">
                  <span className="module-context-template-label">默认模板</span>
                  <span className="module-context-template-part">
                    {srcDsLabel
                      ? `${srcDsLabel}${mod.defaultSourceSchema ? ` (${mod.defaultSourceSchema})` : ''}`
                      : '未指定源库'}
                  </span>
                  <ArrowRight size={11} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                  <span className="module-context-template-part">
                    {tgtDsLabel
                      ? `${tgtDsLabel}${mod.defaultTargetSchema ? ` (${mod.defaultTargetSchema})` : ''}`
                      : '未指定目标库'}
                  </span>
                </span>
              </Tooltip>
            ) : (
              <span className="module-context-template-empty">未配置默认库模板</span>
            )}
          </div>
          {mod.remark && (
            <Tooltip title={mod.remark} placement="bottomLeft">
              <p className="module-context-remark">{mod.remark}</p>
            </Tooltip>
          )}
        </div>
        <div className="module-context-actions">
          <Button
            size="small"
            icon={<Pencil size={13} strokeWidth={1.85} />}
            onClick={() => {
              setEditingModule(mod);
              setModuleModalOpen(true);
            }}
          >
            编辑模块与模板
          </Button>
        </div>
      </div>
    );
  };

  const renderModuleBadgeForProject = (r: MigProject) => {
    if (!r.moduleId) {
      return (
        <button
          type="button"
          className="module-badge-pill is-clickable"
          onClick={(e) => {
            e.stopPropagation();
            selectModuleFilter('UNGROUPED');
          }}
          title="点击查看所有未分组批次"
        >
          <span>未分组</span>
        </button>
      );
    }
    const mod = moduleMap.get(String(r.moduleId));
    if (!mod) {
      return <StatusPill tone="neutral">未分组</StatusPill>;
    }
    const color = getModuleColorMeta(mod.colorTone);
    return (
      <Tooltip title={`点击切换到「${mod.name}」`}>
        <button
          type="button"
          className="module-badge-pill is-clickable"
          style={{
            background: color.soft,
            color: color.text,
            borderColor: color.border,
          }}
          onClick={(e) => {
            e.stopPropagation();
            selectModuleFilter(mod.id);
          }}
        >
          <span className="mod-color-dot" style={{ background: color.hex, width: 7, height: 7 }} />
          <span className="module-badge-pill-name">{mod.name}</span>
          {r.sortOrder && r.sortOrder > 0 && (
            <span className="module-badge-pill-order mono">#{r.sortOrder}</span>
          )}
        </button>
      </Tooltip>
    );
  };

  const tableActionsRef = useRef({
    handleMoveBatchOrder,
    renderModuleBadgeForProject,
    saveInlineRename,
    cancelInlineRename,
    startInlineRename,
    buildRowMoreMenu,
  });
  tableActionsRef.current = {
    handleMoveBatchOrder,
    renderModuleBadgeForProject,
    saveInlineRename,
    cancelInlineRename,
    startInlineRename,
    buildRowMoreMenu,
  };

  const tableColumns = useMemo<ColumnsType<MigProject>>(
    () => [
      ...(isSingleModule
        ? [
            {
              title: '批次顺序',
              key: 'sortOrder',
              width: 118,
              render: (_: unknown, r: MigProject, idx: number) => {
                const globalIdx = (page - 1) * pageSize + idx;
                const isFirst = globalIdx <= 0;
                const isLast = globalIdx >= projectTotal - 1;
                const orderDisplay = r.sortOrder && r.sortOrder > 0 ? r.sortOrder : globalIdx + 1;
                const disabledReason =
                  keyword.trim() || statusFilter !== 'ALL'
                    ? '清空搜索与状态筛选后可调整批次顺序'
                    : undefined;

                return (
                  <div className="batch-order-cell">
                    <span className="batch-order-badge mono">第 {orderDisplay} 批</span>
                    <div className="batch-order-arrows">
                      <Tooltip title={disabledReason || (isFirst ? '已是第一批' : '上移一批')}>
                        <button
                          type="button"
                          className="batch-order-arrow-btn"
                          disabled={!canReorderBatches || isFirst}
                          aria-label={`将 ${r.name} 上移一批`}
                          onClick={() => void tableActionsRef.current.handleMoveBatchOrder(r, -1)}
                        >
                          <ChevronUp size={12} strokeWidth={2.4} />
                        </button>
                      </Tooltip>
                      <Tooltip title={disabledReason || (isLast ? '已是最后一批' : '下移一批')}>
                        <button
                          type="button"
                          className="batch-order-arrow-btn"
                          disabled={!canReorderBatches || isLast}
                          aria-label={`将 ${r.name} 下移一批`}
                          onClick={() => void tableActionsRef.current.handleMoveBatchOrder(r, 1)}
                        >
                          <ChevronDown size={12} strokeWidth={2.4} />
                        </button>
                      </Tooltip>
                    </div>
                  </div>
                );
              },
            },
          ]
        : [
            {
              title: '所属业务模块',
              key: 'module',
              width: 176,
              render: (_: unknown, r: MigProject) =>
                tableActionsRef.current.renderModuleBadgeForProject(r),
            },
          ]),
      {
        title: '批次名称',
        dataIndex: 'name',
        width: 340,
        render: (v: string, r: MigProject) => {
          const workspaceUrl = `/projects/${r.id}/workspace`;
          return (
            <div style={{ minWidth: 0 }}>
              {renamingId === r.id ? (
                <div style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                  <Input
                    size="small"
                    autoFocus
                    style={{ flex: 1, minWidth: 180 }}
                    value={renameDraft}
                    disabled={renamingSaving}
                    maxLength={128}
                    placeholder="输入新批次名称"
                    onChange={(e) => setRenameDraft(e.target.value)}
                    onPressEnter={() => void tableActionsRef.current.saveInlineRename(r)}
                    onKeyDown={(e) => {
                      if (e.key === 'Escape') tableActionsRef.current.cancelInlineRename();
                    }}
                  />
                  <Tooltip title="保存 (Enter)">
                    <Button
                      size="small"
                      type="primary"
                      loading={renamingSaving}
                      aria-label="保存批次名称"
                      icon={<Check size={12} strokeWidth={2.2} />}
                      onClick={() => void tableActionsRef.current.saveInlineRename(r)}
                    />
                  </Tooltip>
                  <Tooltip title="取消 (Esc)">
                    <Button
                      size="small"
                      disabled={renamingSaving}
                      aria-label="取消重命名"
                      icon={<X size={12} strokeWidth={2} />}
                      onClick={() => tableActionsRef.current.cancelInlineRename()}
                    />
                  </Tooltip>
                </div>
              ) : (
                <div className="projects-batch-name-row">
                  <a
                    href={workspaceUrl}
                    onMouseEnter={prefetchWorkspaceChunks}
                    onFocus={prefetchWorkspaceChunks}
                    onClick={(e) => {
                      if (!e.metaKey && !e.ctrlKey && !e.shiftKey && e.button === 0) {
                        e.preventDefault();
                        navigate(workspaceUrl);
                      }
                    }}
                    className="projects-batch-name-link"
                  >
                    {v}
                  </a>
                  <Tooltip title="修改批次名称">
                    <button
                      type="button"
                      className="inline-rename-btn"
                      aria-label={`修改批次 ${v} 名称`}
                      onClick={(e) => {
                        e.stopPropagation();
                        tableActionsRef.current.startInlineRename(r);
                      }}
                    >
                      <Pencil size={12} strokeWidth={1.9} />
                    </button>
                  </Tooltip>
                  {r.projectCode && (
                    <span className="projects-batch-code mono">{r.projectCode}</span>
                  )}
                </div>
              )}
              {r.remark && (
                <Tooltip title={r.remark} placement="bottomLeft">
                  <div className="projects-batch-remark">{r.remark}</div>
                </Tooltip>
              )}
            </div>
          );
        },
      },
      {
        title: '迁移链路 (源库 → 目标库)',
        key: 'pipeline',
        render: (_: unknown, r: MigProject) => {
          const s = dsMap.get(r.sourceDsId);
          const t = dsMap.get(r.targetDsId);
          const srcLabel = `${s ? `${s.name} [${s.dbType}]` : `DS#${r.sourceDsId}`} · ${r.sourceSchema}`;
          const tgtLabel = `${t ? `${t.name} [${t.dbType}]` : `DS#${r.targetDsId}`} · ${r.targetSchema}`;
          const pillStyle: React.CSSProperties = {
            maxWidth: '100%',
            overflow: 'hidden',
            textOverflow: 'ellipsis',
            whiteSpace: 'nowrap',
            display: 'inline-block',
            verticalAlign: 'middle',
          };
          return (
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap', minWidth: 0 }}>
              <Tooltip title={srcLabel}>
                <StatusPill tone="neutral" mono style={pillStyle}>
                  {srcLabel}
                </StatusPill>
              </Tooltip>
              <ArrowRight size={13} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
              <Tooltip title={tgtLabel}>
                <StatusPill tone="green" mono style={pillStyle}>
                  {tgtLabel}
                </StatusPill>
              </Tooltip>
            </div>
          );
        },
      },
      {
        title: '状态',
        dataIndex: 'status',
        width: 104,
        render: (st: string) => {
          const meta = PROJECT_STATUS_META[(st || '').toUpperCase()] || {
            label: st || '未知',
            tone: 'neutral' as PillTone,
          };
          return (
            <StatusPill tone={meta.tone} dot pulse={meta.pulse}>
              {meta.label}
            </StatusPill>
          );
        },
      },
      {
        title: '操作',
        key: 'actions',
        width: 196,
        fixed: 'right',
        align: 'right',
        render: (_: unknown, r: MigProject) => (
          <Space size={6} wrap={false}>
            <Button
              type="primary"
              size="small"
              onMouseEnter={prefetchWorkspaceChunks}
              onFocus={prefetchWorkspaceChunks}
              onClick={(e) => {
                e.stopPropagation();
                navigate(`/projects/${r.id}/workspace`);
              }}
            >
              进入工作台
            </Button>
            <Tooltip title="调整所属业务模块">
              <Button
                size="small"
                aria-label={`调整 ${r.name} 所属业务模块`}
                icon={<FolderInput size={13} strokeWidth={1.9} />}
                onClick={(e) => {
                  e.stopPropagation();
                  setMoveModalProjects([r]);
                  setMoveModalOpen(true);
                }}
              />
            </Tooltip>
            <Dropdown
              menu={tableActionsRef.current.buildRowMoreMenu(r)}
              trigger={['click']}
              placement="bottomRight"
            >
              <Button
                size="small"
                aria-label="更多批次操作"
                loading={exportingId === r.id}
                icon={<MoreHorizontal size={14} strokeWidth={1.9} />}
                onClick={(e) => e.stopPropagation()}
              />
            </Dropdown>
          </Space>
        ),
      },
    ],
    [
      isSingleModule,
      page,
      pageSize,
      projectTotal,
      keyword,
      statusFilter,
      canReorderBatches,
      moduleMap,
      renamingId,
      renameDraft,
      renamingSaving,
      dsMap,
      exportingId,
      navigate,
    ]
  );

  const showFullEmptyHero =
    allBatchesCount === 0 &&
    modules.length === 0 &&
    !keyword.trim() &&
    statusFilter === 'ALL' &&
    selectedModuleFilter === 'ALL' &&
    !loading &&
    modulesLoaded;

  const listCardTitle = activeModule
    ? `${activeModule.name} · 迁移批次`
    : selectedModuleFilter === 'UNGROUPED'
      ? '未分组迁移批次'
      : '全部迁移批次';

  const groupedCount = Math.max(0, allBatchesCount - ungroupedCount);
  const totalBatchesStat = sysInfo?.projectCount ?? allBatchesCount;
  const totalDatasourcesStat = sysInfo?.datasourceCount ?? datasources.length;
  const totalJobsStat = sysInfo?.jobCount ?? 0;
  const totalExecBatchesStat = sysInfo?.batchCount ?? 0;

  const overviewPopoverContent = (
    <div className="projects-overview-popover">
      <div className="projects-overview-popover-head">
        <span className="projects-overview-popover-title">平台迁移资产概览</span>
        <span className="projects-overview-popover-sub">
          内置支持 <span className="mono">{sysInfo?.dialectCount ?? 0}</span> 类数据库
        </span>
      </div>
      <div className="projects-overview-grid">
        <div className="projects-overview-cell">
          <div className="projects-overview-cell-head">
            <span>迁移批次</span>
            <FolderKanban size={13} strokeWidth={1.8} color="var(--brand-primary)" />
          </div>
          <div className="projects-overview-cell-val mono">{totalBatchesStat.toLocaleString()}</div>
          <div className="projects-overview-cell-desc">
            {modules.length > 0
              ? `${modules.length} 个模块 · ${groupedCount} 批已归组${ungroupedCount > 0 ? `，${ungroupedCount} 批未分组` : ''}`
              : '支持模板导出与跨环境复用'}
          </div>
        </div>
        <div className="projects-overview-cell">
          <div className="projects-overview-cell-head">
            <span>已配置数据库</span>
            <Database size={13} strokeWidth={1.8} color="var(--text-subtle)" />
          </div>
          <div className="projects-overview-cell-val mono">{totalDatasourcesStat.toLocaleString()}</div>
          <div className="projects-overview-cell-desc">
            内置支持 {sysInfo?.dialectCount ?? 0} 类常见数据库
          </div>
        </div>
        <div className="projects-overview-cell">
          <div className="projects-overview-cell-head">
            <span>数据迁移任务</span>
            <GitBranch size={13} strokeWidth={1.8} color="var(--text-subtle)" />
          </div>
          <div className="projects-overview-cell-val mono">{totalJobsStat.toLocaleString()}</div>
          <div className="projects-overview-cell-desc">单表、合表、拆表与条件筛选</div>
        </div>
        <div className="projects-overview-cell">
          <div className="projects-overview-cell-head">
            <span>累计执行记录</span>
            <Play size={13} strokeWidth={1.8} color="var(--text-subtle)" />
          </div>
          <div className="projects-overview-cell-val mono">{totalExecBatchesStat.toLocaleString()}</div>
          <div className="projects-overview-cell-desc">支持断点续传与异常数据留存</div>
        </div>
      </div>
    </div>
  );

  return (
    <div className="projects-page-root">
      <PageHeader
        title="迁移批次管理"
        titleExtra={
          <div className="projects-header-stats">
            <Tooltip
              title={
                modules.length > 0
                  ? `已建 ${modules.length} 个业务模块 · ${groupedCount} 批已归组${ungroupedCount > 0 ? `，${ungroupedCount} 批未分组` : ''}`
                  : '平台已创建的迁移批次总数'
              }
            >
              <span className="projects-header-pill is-brand mono">
                {totalBatchesStat.toLocaleString()} 批次
              </span>
            </Tooltip>
            <span className="projects-header-pill mono">{modules.length.toLocaleString()} 模块</span>
            <Tooltip title={`内置支持 ${sysInfo?.dialectCount ?? 0} 类常见数据库 · 点击前往数据源管理`}>
              <button
                type="button"
                className="projects-header-pill is-clickable mono"
                onClick={() => navigate('/datasources')}
              >
                {totalDatasourcesStat.toLocaleString()} 数据源
              </button>
            </Tooltip>
            <Tooltip title="全平台累计配置的数据迁移任务数">
              <span className="projects-header-pill mono">{totalJobsStat.toLocaleString()} 任务</span>
            </Tooltip>
          </div>
        }
        subtitle="按业务模块分类组织各波次跨库迁移，支持模块默认源/目标库模板继承、批次顺序编排与批量归组"
        extra={
          <>
            <Popover
              content={overviewPopoverContent}
              trigger="click"
              placement="bottomRight"
            >
              <Button icon={<BarChart3 size={14} strokeWidth={1.8} />}>
                统计概览
              </Button>
            </Popover>
            <Button
              icon={<Trash2 size={14} strokeWidth={1.8} />}
              onClick={() => {
                setRecycleOpen(true);
                void loadDeletedProjects(false);
              }}
            >
              回收站{deletedProjects.length > 0 ? ` (${deletedProjects.length})` : ''}
            </Button>
            <Button icon={<RefreshCw size={14} strokeWidth={1.8} />} onClick={loadAll}>
              刷新
            </Button>
            <Button
              icon={<Layers size={14} strokeWidth={1.85} />}
              onClick={() => {
                setEditingModule(null);
                setModuleModalOpen(true);
              }}
            >
              新建业务模块
            </Button>
            <Button type="primary" icon={<Plus size={14} strokeWidth={2} />} onClick={openCreate}>
              新建迁移批次
            </Button>
          </>
        }
      />

      {showFullEmptyHero ? (
        <div className="geist-empty-hero">
          <div
            style={{
              width: 44,
              height: 44,
              borderRadius: 10,
              background: 'var(--bg-subtle)',
              border: '1px solid var(--border-default)',
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              marginBottom: 14,
              color: 'var(--text-primary)',
            }}
          >
            <FolderKanban size={20} strokeWidth={1.75} />
          </div>
          <div style={{ fontSize: 'var(--fs-md)', fontWeight: 600, color: 'var(--text-primary)' }}>
            暂无迁移批次
          </div>
          <p
            style={{
              fontSize: 'var(--fs-sm)',
              color: 'var(--text-muted)',
              maxWidth: 560,
              margin: '6px auto 20px',
              lineHeight: 1.65,
            }}
          >
            您可以先新建「业务模块」配置默认源/目标库模板，或点击下方按钮一键生成体验示例，直接上手体验合表拆表、进度监控与异常记录在线修改。
          </p>
          <Space size={10} wrap>
            <Button
              type="primary"
              size="large"
              icon={<FlaskConical size={15} strokeWidth={1.8} />}
              loading={demoLoading}
              onClick={onInitDemo}
            >
              一键生成体验示例
            </Button>
            <Button
              size="large"
              icon={<Layers size={15} strokeWidth={1.8} />}
              onClick={() => {
                setEditingModule(null);
                setModuleModalOpen(true);
              }}
            >
              新建业务模块
            </Button>
            <Button size="large" icon={<Plus size={15} strokeWidth={1.8} />} onClick={openCreate}>
              手动新建批次
            </Button>
          </Space>
        </div>
      ) : (
        <div className="modules-split-layout">
          {/* Left Business Modules Sidebar */}
          <aside className={`modules-sider${siderCollapsed ? ' is-collapsed' : ''}`}>
            {siderCollapsed ? (
              <div className="modules-sider-collapsed-rail">
                <Tooltip title="展开业务模块栏" placement="right">
                  <button
                    type="button"
                    className="mod-icon-btn"
                    aria-label="展开业务模块栏"
                    onClick={toggleSiderCollapsed}
                  >
                    <PanelLeftOpen size={15} strokeWidth={1.9} />
                  </button>
                </Tooltip>
                <div className="modules-collapsed-divider" />
                <Tooltip title={`全部批次 (${allBatchesCount})`} placement="right">
                  <button
                    type="button"
                    className={`modules-collapsed-item${selectedModuleFilter === 'ALL' ? ' is-active' : ''}`}
                    onClick={() => selectModuleFilter('ALL')}
                  >
                    全
                  </button>
                </Tooltip>
                <Tooltip title={`未分组 (${ungroupedCount})`} placement="right">
                  <button
                    type="button"
                    className={`modules-collapsed-item${selectedModuleFilter === 'UNGROUPED' ? ' is-active' : ''}`}
                    onClick={() => selectModuleFilter('UNGROUPED')}
                  >
                    <Inbox size={14} strokeWidth={1.9} />
                  </button>
                </Tooltip>
                {modules.length > 0 && <div className="modules-collapsed-divider" />}
                {modules.map((m) => {
                  const color = getModuleColorMeta(m.colorTone);
                  const isActive = selectedModuleFilter === String(m.id);
                  return (
                    <Tooltip
                      key={m.id}
                      title={`${m.name} (${m.batchCount ?? 0} 批 · ${m.progressPct ?? 0}%)`}
                      placement="right"
                    >
                      <button
                        type="button"
                        className={`modules-collapsed-item${isActive ? ' is-active' : ''}`}
                        onClick={() => selectModuleFilter(String(m.id))}
                      >
                        <span
                          className="mod-color-dot"
                          style={{ background: color.hex, width: 10, height: 10 }}
                        />
                      </button>
                    </Tooltip>
                  );
                })}
                <div className="modules-collapsed-divider" />
                <Tooltip title="新建业务模块" placement="right">
                  <button
                    type="button"
                    className="mod-icon-btn"
                    aria-label="新建业务模块"
                    onClick={() => {
                      setEditingModule(null);
                      setModuleModalOpen(true);
                    }}
                  >
                    <Plus size={14} strokeWidth={2} />
                  </button>
                </Tooltip>
              </div>
            ) : (
              <>
                <div className="modules-sider-header">
                  <div className="modules-sider-title">
                    <Layers size={14} strokeWidth={2} color="var(--brand-primary)" />
                    <span>业务模块</span>
                    <span className="modules-count-badge mono">{modules.length}</span>
                  </div>
                  <div className="modules-sider-actions">
                    <Tooltip title="新建业务模块">
                      <button
                        type="button"
                        className="mod-icon-btn"
                        aria-label="新建业务模块"
                        onClick={() => {
                          setEditingModule(null);
                          setModuleModalOpen(true);
                        }}
                      >
                        <Plus size={14} strokeWidth={2.1} />
                      </button>
                    </Tooltip>
                    <Tooltip title="收起模块栏">
                      <button
                        type="button"
                        className="mod-icon-btn"
                        aria-label="收起模块栏"
                        onClick={toggleSiderCollapsed}
                      >
                        <PanelLeftClose size={14} strokeWidth={1.9} />
                      </button>
                    </Tooltip>
                  </div>
                </div>

                <Spin spinning={modulesLoading && !modulesLoaded} size="small">
                  <div className="modules-sider-list">
                    {/* Built-in: ALL */}
                    <div
                      role="button"
                      tabIndex={0}
                      className={`mod-item${selectedModuleFilter === 'ALL' ? ' is-active' : ''}`}
                      onClick={() => selectModuleFilter('ALL')}
                      onKeyDown={(e) => {
                        if (e.target !== e.currentTarget) return;
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          selectModuleFilter('ALL');
                        }
                      }}
                    >
                      <div className="mod-item-row">
                        <span className="mod-item-name-wrap">
                          <LayoutGrid size={14} strokeWidth={1.9} />
                          <span className="mod-item-name">全部批次</span>
                        </span>
                        <span className="mod-item-count mono">{allBatchesCount}</span>
                      </div>
                    </div>

                    {/* Built-in: UNGROUPED */}
                    <div
                      role="button"
                      tabIndex={0}
                      className={`mod-item is-muted${selectedModuleFilter === 'UNGROUPED' ? ' is-active' : ''}`}
                      onClick={() => selectModuleFilter('UNGROUPED')}
                      onKeyDown={(e) => {
                        if (e.target !== e.currentTarget) return;
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          selectModuleFilter('UNGROUPED');
                        }
                      }}
                    >
                      <div className="mod-item-row">
                        <span className="mod-item-name-wrap">
                          <Inbox size={14} strokeWidth={1.85} />
                          <span className="mod-item-name">未分组</span>
                        </span>
                        <span className="mod-item-count mono">{ungroupedCount}</span>
                      </div>
                    </div>

                    <div className="modules-sider-divider" />

                    {modules.length === 0 ? (
                      <div className="modules-sider-empty">
                        <div>暂未创建业务模块</div>
                        <Button
                          size="small"
                          type="link"
                          icon={<Plus size={12} strokeWidth={2} />}
                          style={{ marginTop: 4 }}
                          onClick={() => {
                            setEditingModule(null);
                            setModuleModalOpen(true);
                          }}
                        >
                          新建第一个模块
                        </Button>
                      </div>
                    ) : (
                      modules.map((m, idx) => {
                        const color = getModuleColorMeta(m.colorTone);
                        const isActive = selectedModuleFilter === String(m.id);
                        const runningCnt = m.runningBatchCount ?? 0;
                        const warningCnt = m.warningBatchCount ?? 0;
                        const pct = m.progressPct ?? 0;

                        return (
                          <div
                            key={m.id}
                            role="button"
                            tabIndex={0}
                            className={`mod-item${isActive ? ' is-active' : ''}`}
                            onClick={() => selectModuleFilter(String(m.id))}
                            onKeyDown={(e) => {
                              if (e.target !== e.currentTarget) return;
                              if (e.key === 'Enter' || e.key === ' ') {
                                e.preventDefault();
                                selectModuleFilter(String(m.id));
                              }
                            }}
                          >
                            <div className="mod-item-row">
                              <span className="mod-item-name-wrap" title={m.name}>
                                <span
                                  className="mod-color-dot"
                                  style={{ background: color.hex }}
                                />
                                <span className="mod-item-name">{m.name}</span>
                              </span>
                              <span className="mod-item-badges">
                                {runningCnt > 0 && (
                                  <Tooltip title={`${runningCnt} 个批次正在运行`}>
                                    <span className="mod-status-dot is-running is-pulse" />
                                  </Tooltip>
                                )}
                                {warningCnt > 0 && (
                                  <Tooltip title={`${warningCnt} 个批次有异常待处理`}>
                                    <span className="mod-status-dot is-warning" />
                                  </Tooltip>
                                )}
                                <span className="mod-item-count mono">{m.batchCount ?? 0}</span>
                              </span>
                            </div>

                            <div className="mod-item-sub">
                              <span
                                className={`mod-item-sub-text${!m.owner ? ' mono' : ''}`}
                                title={m.owner || m.moduleCode}
                              >
                                {m.owner || m.moduleCode}
                              </span>
                              <span
                                className="mod-item-actions"
                                onClick={(e) => e.stopPropagation()}
                              >
                                <Tooltip title="上移模块">
                                  <button
                                    type="button"
                                    className="mod-icon-btn is-xs"
                                    disabled={idx === 0 || reorderingModule}
                                    aria-label={`上移模块 ${m.name}`}
                                    onClick={(e) => void handleMoveModule(m.id, -1, e)}
                                  >
                                    <ChevronUp size={12} strokeWidth={2.2} />
                                  </button>
                                </Tooltip>
                                <Tooltip title="下移模块">
                                  <button
                                    type="button"
                                    className="mod-icon-btn is-xs"
                                    disabled={idx === modules.length - 1 || reorderingModule}
                                    aria-label={`下移模块 ${m.name}`}
                                    onClick={(e) => void handleMoveModule(m.id, 1, e)}
                                  >
                                    <ChevronDown size={12} strokeWidth={2.2} />
                                  </button>
                                </Tooltip>
                                <Tooltip title="编辑模块与默认模板">
                                  <button
                                    type="button"
                                    className="mod-icon-btn is-xs"
                                    aria-label={`编辑模块 ${m.name}`}
                                    onClick={(e) => {
                                      e.stopPropagation();
                                      setEditingModule(m);
                                      setModuleModalOpen(true);
                                    }}
                                  >
                                    <Pencil size={11} strokeWidth={2.1} />
                                  </button>
                                </Tooltip>
                                <Popconfirm
                                  title={`确认删除业务模块「${m.name}」？`}
                                  description="删除模块不会删除批次，下属批次将自动归入未分组。"
                                  okText="确认删除"
                                  cancelText="取消"
                                  okButtonProps={{ danger: true }}
                                  onConfirm={() => void handleDeleteModule(m)}
                                  onCancel={(e) => e?.stopPropagation()}
                                >
                                  <Tooltip title="删除业务模块">
                                    <button
                                      type="button"
                                      className="mod-icon-btn is-xs is-danger"
                                      aria-label={`删除模块 ${m.name}`}
                                      onClick={(e) => e.stopPropagation()}
                                    >
                                      <Trash2 size={11} strokeWidth={2.1} />
                                    </button>
                                  </Tooltip>
                                </Popconfirm>
                              </span>
                            </div>

                            <div className="mod-item-progress">
                              <div
                                className="mod-item-progress-bar"
                                style={{ width: `${pct}%`, background: color.hex }}
                              />
                            </div>
                          </div>
                        );
                      })
                    )}
                  </div>
                </Spin>
              </>
            )}
          </aside>

          {/* Right Batches Main Area */}
          <div className="modules-main">
            {activeModule && renderModuleContextBanner(activeModule)}

            <Card
              className="projects-list-card"
              styles={{ body: { padding: 0 } }}
              title={
                <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                  <span>{listCardTitle}</span>
                  <StatusPill tone="neutral" mono>
                    {projectTotal.toLocaleString()}
                  </StatusPill>
                  {isSingleModule && viewMode === 'table' && !keyword.trim() && statusFilter === 'ALL' && (
                    <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', fontWeight: 400 }}>
                      按模块内批次顺序展示，可直接上下调序
                    </span>
                  )}
                </div>
              }
              extra={
                <Space size={8} wrap>
                  <Segmented
                    size="small"
                    value={statusFilter}
                    onChange={(v) => {
                      setPage(1);
                      setStatusFilter(v as 'ALL' | 'ACTIVE' | 'DONE' | 'FAILED');
                    }}
                    options={[
                      { value: 'ALL', label: '全部' },
                      { value: 'ACTIVE', label: '进行中' },
                      { value: 'DONE', label: '已完成' },
                      { value: 'FAILED', label: '异常' },
                    ]}
                  />
                  <Input
                    allowClear
                    size="small"
                    style={{ width: 210 }}
                    prefix={<Search size={13} color="var(--text-subtle)" />}
                    placeholder="搜索批次名称、Schema 或说明..."
                    value={keywordInput}
                    onChange={(e) => setKeywordInput(e.target.value)}
                    onPressEnter={() => {
                      setPage(1);
                      setKeyword(keywordInput);
                    }}
                  />
                  <Segmented
                    size="small"
                    value={viewMode}
                    onChange={(v) => handleViewModeChange(v as 'table' | 'cards')}
                    options={[
                      {
                        value: 'table',
                        label: (
                          <Tooltip title="精简工程表格视图">
                            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                              <List size={13} strokeWidth={1.9} />
                              <span>表格</span>
                            </span>
                          </Tooltip>
                        ),
                      },
                      {
                        value: 'cards',
                        label: (
                          <Tooltip title="拓扑卡片网格视图">
                            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                              <LayoutGrid size={13} strokeWidth={1.9} />
                              <span>卡片</span>
                            </span>
                          </Tooltip>
                        ),
                      },
                    ]}
                  />
                </Space>
              }
            >
              {selectedRowKeys.length > 0 && (
                <div className="batch-bulk-bar">
                  <div className="batch-bulk-bar-info">
                    <span>
                      已选 <strong className="mono">{selectedRowKeys.length}</strong> 个批次
                    </span>
                    <Button
                      size="small"
                      type="primary"
                      icon={<FolderInput size={13} strokeWidth={1.9} />}
                      onClick={() => {
                        setMoveModalProjects(selectedProjects);
                        setMoveModalOpen(true);
                      }}
                    >
                      批量调整所属模块
                    </Button>
                  </div>
                  <Button
                    size="small"
                    type="text"
                    onClick={() => {
                      setSelectedRowKeys([]);
                      setSelectedProjects([]);
                    }}
                  >
                    取消选择
                  </Button>
                </div>
              )}

              {viewMode === 'cards' ? (
                <Spin spinning={loading}>
                  {projects.length === 0 ? (
                    <div
                      style={{
                        padding: '44px 20px',
                        textAlign: 'center',
                        color: 'var(--text-muted)',
                        fontSize: 'var(--fs-sm)',
                      }}
                    >
                      当前筛选条件下暂无匹配批次
                    </div>
                  ) : (
                    <div className="project-card-grid">
                      {projects.map((r, idx) => {
                        const s = dsMap.get(r.sourceDsId);
                        const t = dsMap.get(r.targetDsId);
                        const srcLabel = `${s ? `${s.name} [${s.dbType}]` : `DS#${r.sourceDsId}`} · ${r.sourceSchema}`;
                        const tgtLabel = `${t ? `${t.name} [${t.dbType}]` : `DS#${r.targetDsId}`} · ${r.targetSchema}`;
                        const meta = PROJECT_STATUS_META[(r.status || '').toUpperCase()] || {
                          label: r.status || '未知',
                          tone: 'neutral' as PillTone,
                        };
                        const orderDisplay =
                          r.sortOrder && r.sortOrder > 0 ? r.sortOrder : (page - 1) * pageSize + idx + 1;

                        return (
                          <div key={r.id} className="project-card">
                            <div
                              style={{
                                display: 'flex',
                                justifyContent: 'space-between',
                                alignItems: 'center',
                                gap: 8,
                              }}
                            >
                              {isSingleModule ? (
                                <span className="batch-order-badge mono">第 {orderDisplay} 批</span>
                              ) : (
                                renderModuleBadgeForProject(r)
                              )}
                              <StatusPill tone={meta.tone} dot pulse={meta.pulse}>
                                {meta.label}
                              </StatusPill>
                            </div>

                            <div style={{ minWidth: 0 }}>
                              {renamingId === r.id ? (
                                <div style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                                  <Input
                                    size="small"
                                    autoFocus
                                    style={{ flex: 1, minWidth: 0 }}
                                    value={renameDraft}
                                    disabled={renamingSaving}
                                    maxLength={128}
                                    placeholder="输入新批次名称"
                                    onChange={(e) => setRenameDraft(e.target.value)}
                                    onPressEnter={() => void saveInlineRename(r)}
                                    onKeyDown={(e) => {
                                      if (e.key === 'Escape') cancelInlineRename();
                                    }}
                                  />
                                  <Button
                                    size="small"
                                    type="primary"
                                    loading={renamingSaving}
                                    aria-label="保存批次名称"
                                    icon={<Check size={12} strokeWidth={2.2} />}
                                    onClick={() => void saveInlineRename(r)}
                                  />
                                  <Button
                                    size="small"
                                    disabled={renamingSaving}
                                    aria-label="取消重命名"
                                    icon={<X size={12} strokeWidth={2} />}
                                    onClick={cancelInlineRename}
                                  />
                                </div>
                              ) : (
                                <div
                                  style={{
                                    display: 'inline-flex',
                                    alignItems: 'center',
                                    gap: 6,
                                    maxWidth: '100%',
                                  }}
                                >
                                  <a
                                    href={`/projects/${r.id}/workspace`}
                                    onMouseEnter={prefetchWorkspaceChunks}
                                    onFocus={prefetchWorkspaceChunks}
                                    onClick={(e) => {
                                      if (!e.metaKey && !e.ctrlKey && !e.shiftKey && e.button === 0) {
                                        e.preventDefault();
                                        navigate(`/projects/${r.id}/workspace`);
                                      }
                                    }}
                                    style={{
                                      fontWeight: 600,
                                      fontSize: 'var(--fs-md)',
                                      color: 'var(--text-primary)',
                                      wordBreak: 'break-word',
                                    }}
                                  >
                                    {r.name}
                                  </a>
                                  <Tooltip title="修改批次名称">
                                    <button
                                      type="button"
                                      className="inline-rename-btn"
                                      aria-label={`修改批次 ${r.name} 名称`}
                                      onClick={(e) => {
                                        e.stopPropagation();
                                        startInlineRename(r);
                                      }}
                                    >
                                      <Pencil size={12} strokeWidth={1.9} />
                                    </button>
                                  </Tooltip>
                                </div>
                              )}
                              {r.projectCode && (
                                <div
                                  className="mono"
                                  style={{
                                    fontSize: 'var(--fs-xs)',
                                    color: 'var(--text-subtle)',
                                    marginTop: 2,
                                  }}
                                >
                                  {r.projectCode}
                                </div>
                              )}
                            </div>

                            <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                              <Tooltip title={srcLabel}>
                                <StatusPill
                                  tone="neutral"
                                  mono
                                  style={{ maxWidth: '100%', overflow: 'hidden', textOverflow: 'ellipsis' }}
                                >
                                  {srcLabel}
                                </StatusPill>
                              </Tooltip>
                              <ArrowRight size={13} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                              <Tooltip title={tgtLabel}>
                                <StatusPill
                                  tone="green"
                                  mono
                                  style={{ maxWidth: '100%', overflow: 'hidden', textOverflow: 'ellipsis' }}
                                >
                                  {tgtLabel}
                                </StatusPill>
                              </Tooltip>
                            </div>

                            {r.remark && (
                              <div
                                style={{
                                  fontSize: 'var(--fs-xs)',
                                  color: 'var(--text-muted)',
                                  overflow: 'hidden',
                                  textOverflow: 'ellipsis',
                                  display: '-webkit-box',
                                  WebkitLineClamp: 2,
                                  WebkitBoxOrient: 'vertical',
                                }}
                                title={r.remark}
                              >
                                {r.remark}
                              </div>
                            )}

                            <div
                              style={{
                                display: 'flex',
                                justifyContent: 'flex-end',
                                alignItems: 'center',
                                gap: 6,
                                paddingTop: 8,
                                borderTop: '1px solid var(--border-muted)',
                              }}
                            >
                              <Tooltip title="调整所属业务模块">
                                <Button
                                  size="small"
                                  aria-label="调整所属业务模块"
                                  icon={<FolderInput size={13} strokeWidth={1.9} />}
                                  onClick={() => {
                                    setMoveModalProjects([r]);
                                    setMoveModalOpen(true);
                                  }}
                                />
                              </Tooltip>
                              <Dropdown menu={buildRowMoreMenu(r)} trigger={['click']} placement="bottomRight">
                                <Button
                                  size="small"
                                  aria-label="更多操作"
                                  loading={exportingId === r.id}
                                  icon={<MoreHorizontal size={14} strokeWidth={1.9} />}
                                />
                              </Dropdown>
                              <Button
                                type="primary"
                                size="small"
                                onMouseEnter={prefetchWorkspaceChunks}
                                onFocus={prefetchWorkspaceChunks}
                                onClick={() => navigate(`/projects/${r.id}/workspace`)}
                              >
                                进入工作台
                              </Button>
                            </div>
                          </div>
                        );
                      })}
                    </div>
                  )}
                </Spin>
              ) : (
                <Table
                  className="projects-batch-table"
                  rowKey="id"
                  loading={loading}
                  scroll={{ x: 1120 }}
                  dataSource={projects}
                  rowSelection={{
                    selectedRowKeys,
                    onChange: (keys, rows) => {
                      setSelectedRowKeys(keys);
                      setSelectedProjects(rows);
                    },
                  }}
                  pagination={{
                    current: page,
                    pageSize,
                    total: projectTotal,
                    showSizeChanger: true,
                    pageSizeOptions: ['10', '20', '50'],
                    showTotal: (t) => `共 ${t.toLocaleString()} 个迁移批次`,
                    onChange: (p, ps) => {
                      setPage(p);
                      setPageSize(ps);
                    },
                  }}
                  columns={tableColumns}
                />
              )}
            </Card>
          </div>
        </div>
      )}

      {/* Create / Edit Migration Batch Modal */}
      {modalOpen && (
        <Suspense fallback={null}>
          <ProjectUpsertModal
            open={modalOpen}
            editing={editing}
            activeModule={activeModule}
            modules={modules}
            datasources={datasources}
            metaLoaded={metaLoaded}
            existingProjects={projects}
            onCancel={() => setModalOpen(false)}
            onSaved={(saved, enterWorkspaceAfter) => {
              setModalOpen(false);
              void refreshProjectsAndStats();
              if (enterWorkspaceAfter && saved?.id) {
                navigate(`/projects/${saved.id}/workspace`);
              }
            }}
          />
        </Suspense>
      )}

      {/* Clone Migration Batch Modal */}
      {Boolean(cloneSource) && (
        <Suspense fallback={null}>
          <ProjectCloneModal
            open={Boolean(cloneSource)}
            cloneSource={cloneSource}
            modules={modules}
            datasources={datasources}
            metaLoaded={metaLoaded}
            existingProjects={projects}
            onCancel={() => setCloneSource(null)}
            onCloned={(created, enterWorkspaceAfter) => {
              setCloneSource(null);
              void refreshProjectsAndStats();
              if (enterWorkspaceAfter && created?.id) {
                navigate(`/projects/${created.id}/workspace`);
              }
            }}
          />
        </Suspense>
      )}

      {/* Business Module Create / Edit Modal */}
      {moduleModalOpen && (
        <Suspense fallback={null}>
          <BusinessModuleModal
            open={moduleModalOpen}
            editingModule={editingModule}
            datasources={datasources}
            onCancel={() => {
              setModuleModalOpen(false);
              setEditingModule(null);
            }}
            onSaved={(saved) => {
              const wasCreate = !editingModule;
              setModuleModalOpen(false);
              setEditingModule(null);
              if (wasCreate && saved?.id) {
                void loadModules(true).then(() => {
                  selectModuleFilter(saved.id);
                });
              } else {
                void refreshProjectsAndStats();
              }
            }}
          />
        </Suspense>
      )}

      {/* Move Batch(es) to Business Module Modal */}
      {moveModalOpen && (
        <Suspense fallback={null}>
          <MoveModuleModal
            open={moveModalOpen}
            projects={moveModalProjects}
            modules={modules}
            onCancel={() => setMoveModalOpen(false)}
            onMoved={() => {
              setMoveModalOpen(false);
              setSelectedRowKeys([]);
              setSelectedProjects([]);
              void refreshProjectsAndStats();
            }}
          />
        </Suspense>
      )}

      {importModalProject && (
        <Suspense fallback={null}>
          <JobImportModal
            open={Boolean(importModalProject)}
            project={importModalProject}
            existingJobs={importModalJobs}
            loadingJobs={importModalJobsLoading}
            onClose={() => {
              importJobsReqSeqRef.current += 1;
              setImportModalProject(null);
              setImportModalJobs([]);
              setImportModalJobsLoading(false);
            }}
            onImported={() => {
              void refreshProjectsAndStats();
            }}
          />
        </Suspense>
      )}

      {/* Recycle Bin Drawer */}
      <Drawer
        open={recycleOpen}
        destroyOnHidden
        onClose={() => setRecycleOpen(false)}
        width="min(780px, 92vw)"
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Trash2 size={16} strokeWidth={1.8} />
            <span>迁移批次回收站</span>
            <StatusPill tone="neutral" mono>
              {deletedProjects.length}
            </StatusPill>
          </div>
        }
        extra={
          <Space size={8}>
            <Input
              size="small"
              allowClear
              style={{ width: 200 }}
              placeholder="搜索批次名称 / 编码..."
              prefix={<Search size={13} color="var(--text-subtle)" />}
              value={recycleKeyword}
              onChange={(e) => setRecycleKeyword(e.target.value)}
            />
            <Button
              size="small"
              icon={<RefreshCw size={13} strokeWidth={1.8} />}
              loading={recycleLoading}
              onClick={() => void loadDeletedProjects(false)}
            >
              刷新
            </Button>
            <Button
              size="small"
              danger
              icon={<Trash2 size={13} strokeWidth={1.8} />}
              loading={clearingRecycleBin}
              disabled={deletedProjects.length === 0 || recycleLoading}
              onClick={() => {
                setClearRecycleConfirmText('');
                setClearRecycleModalOpen(true);
              }}
            >
              清空回收站
            </Button>
          </Space>
        }
      >
        <Alert
          type="info"
          showIcon
          icon={<Info size={14} strokeWidth={2} style={{ marginTop: 2 }} />}
          style={{ marginBottom: 14, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
          message="一键恢复后，该迁移批次及其名下未单独删除的所有映射任务、版本快照和历史执行记录将完整还原（若名称或编码与现有批次冲突，系统会自动追加后缀避免覆盖）。"
        />
        {deletedProjects.length === 0 && !recycleLoading ? (
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="回收站为空，暂无已删除的迁移批次" />
        ) : (
          <Table
            rowKey="id"
            size="small"
            loading={recycleLoading}
            pagination={{ pageSize: 10, showTotal: (t) => `共 ${t} 个已删除批次` }}
            dataSource={deletedProjects.filter((item) => {
              const kw = recycleKeyword.trim().toLowerCase();
              if (!kw) return true;
              return (
                (item.name || '').toLowerCase().includes(kw) ||
                (item.projectCode || '').toLowerCase().includes(kw) ||
                (item.sourceSchema || '').toLowerCase().includes(kw) ||
                (item.targetSchema || '').toLowerCase().includes(kw)
              );
            })}
            columns={[
              {
                title: '迁移批次',
                key: 'name',
                render: (_: unknown, r: DeletedProjectVo) => (
                  <div>
                    <div style={{ fontWeight: 600, color: 'var(--text-primary)' }}>{r.name}</div>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 6, marginTop: 2, flexWrap: 'wrap' }}>
                      <span className="code-inline">{r.projectCode}</span>
                      <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)' }}>
                        {r.sourceSchema || '-'} → {r.targetSchema || '-'}
                      </span>
                    </div>
                  </div>
                ),
              },
              {
                title: '保留任务数',
                dataIndex: 'jobCount',
                width: 100,
                render: (cnt: number) => (
                  <StatusPill tone={cnt > 0 ? 'blue' : 'neutral'} mono>
                    {cnt} 个任务
                  </StatusPill>
                ),
              },
              {
                title: '删除时间',
                dataIndex: 'deletedAt',
                width: 165,
                render: (v?: string) => (
                  <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    {v ? v.replace('T', ' ').slice(0, 19) : '-'}
                  </span>
                ),
              },
              {
                title: '操作',
                key: 'action',
                width: 196,
                align: 'right' as const,
                render: (_: unknown, r: DeletedProjectVo) => (
                  <Space size={6}>
                    <Button
                      size="small"
                      type="primary"
                      icon={<RotateCcw size={12} strokeWidth={1.9} />}
                      loading={restoringProjectId === r.id}
                      disabled={purgingProjectId === r.id || clearingRecycleBin}
                      onClick={() => void handleRestoreProject(r)}
                    >
                      一键恢复
                    </Button>
                    <Popconfirm
                      title={`确认永久删除批次「${r.name}」？`}
                      description="将彻底物理删除该批次及其名下的任务、版本快照与执行记录，操作不可恢复。"
                      okText="永久删除"
                      cancelText="取消"
                      okButtonProps={{ danger: true }}
                      onConfirm={() => void handlePurgeProject(r)}
                    >
                      <Button
                        size="small"
                        danger
                        icon={<Trash2 size={12} strokeWidth={1.8} />}
                        loading={purgingProjectId === r.id}
                        disabled={restoringProjectId === r.id || clearingRecycleBin}
                      >
                        永久删除
                      </Button>
                    </Popconfirm>
                  </Space>
                ),
              },
            ]}
          />
        )}
      </Drawer>

      {/* High-Risk Confirm Modal for Clearing Recycle Bin */}
      {(() => {
        const normalizedClear = clearRecycleConfirmText.trim().toUpperCase();
        const clearConfirmed = normalizedClear === 'CLEAR';
        const clearMismatch = normalizedClear.length > 0 && !'CLEAR'.startsWith(normalizedClear);
        return (
          <Modal
            open={clearRecycleModalOpen}
            centered
            destroyOnHidden
            zIndex={1120}
            width="min(540px, 94vw)"
            maskClosable={false}
            closable={!clearingRecycleBin}
            keyboard={!clearingRecycleBin}
            styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
            afterOpenChange={(opened) => {
              if (opened) {
                clearRecycleInputRef.current?.focus();
              }
            }}
            onCancel={() => {
              if (!clearingRecycleBin) {
                setClearRecycleModalOpen(false);
                setClearRecycleConfirmText('');
              }
            }}
            title={
              <Space size={8} style={{ color: 'var(--status-red-text)' }}>
                <AlertTriangle size={17} strokeWidth={2} />
                <span>高危操作二次确认：永久清空批次回收站</span>
              </Space>
            }
            footer={
              <Space size={8}>
                <Button
                  disabled={clearingRecycleBin}
                  onClick={() => {
                    setClearRecycleModalOpen(false);
                    setClearRecycleConfirmText('');
                  }}
                >
                  取消
                </Button>
                <Button
                  danger
                  type="primary"
                  disabled={!clearConfirmed || deletedProjects.length === 0}
                  loading={clearingRecycleBin}
                  onClick={() => void handleClearRecycleBin()}
                >
                  确认永久清除全部 {deletedProjects.length} 个批次
                </Button>
              </Space>
            }
          >
            <Space direction="vertical" style={{ width: '100%' }} size={12}>
              <Alert
                type="error"
                showIcon
                message={`即将永久物理删除回收站内全部 ${deletedProjects.length} 个迁移批次及其关联的映射任务、历史版本快照与执行记录，操作不可回滚！`}
              />

              {deletedProjects.length > 0 && (
                <div className="ws-confirm-preview-list">
                  <Space direction="vertical" size={6} style={{ width: '100%' }}>
                    {deletedProjects.slice(0, 12).map((item) => (
                      <div
                        key={item.id}
                        style={{
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'space-between',
                          gap: 8,
                          fontSize: 'var(--fs-xs)',
                        }}
                      >
                        <span
                          style={{
                            fontWeight: 550,
                            color: 'var(--text-primary)',
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                        >
                          {item.name}
                        </span>
                        <span className="mono" style={{ color: 'var(--text-muted)', flexShrink: 0 }}>
                          {item.projectCode} · {item.jobCount} 任务
                        </span>
                      </div>
                    ))}
                    {deletedProjects.length > 12 && (
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                        ... 以及其余 <span className="mono">{deletedProjects.length - 12}</span> 个已删除批次
                      </div>
                    )}
                  </Space>
                </div>
              )}

              <div>
                <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-secondary)', marginBottom: 6 }}>
                  请输入确认词 <span className="code-inline">CLEAR</span> 以解锁清空按钮：
                </div>
                <Input
                  ref={clearRecycleInputRef}
                  className="mono"
                  value={clearRecycleConfirmText}
                  disabled={clearingRecycleBin}
                  status={clearMismatch ? 'error' : undefined}
                  placeholder="输入 CLEAR 确认永久清空回收站"
                  onChange={(e) => setClearRecycleConfirmText(e.target.value)}
                  onPressEnter={() => {
                    if (clearConfirmed && deletedProjects.length > 0 && !clearingRecycleBin) {
                      void handleClearRecycleBin();
                    }
                  }}
                />
                {clearMismatch && (
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)', marginTop: 4 }}>
                    确认词不匹配，请准确输入 CLEAR（不区分大小写）
                  </div>
                )}
              </div>
            </Space>
          </Modal>
        );
      })()}
    </div>
  );
}
