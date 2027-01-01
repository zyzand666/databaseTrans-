import React, { useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import {
  Alert,
  AutoComplete,
  Button,
  Card,
  Col,
  Drawer,
  Dropdown,
  Empty,
  Form,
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
  message,
} from 'antd';
import type { InputRef, MenuProps } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  AlertCircle,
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
import JobImportModal from '../components/workspace/JobImportModal';
import BusinessModuleModal from '../components/modules/BusinessModuleModal';
import MoveModuleModal from '../components/modules/MoveModuleModal';
import { getModuleColorMeta } from '../components/modules/moduleColors';
import '../styles/modules.css';
import '../styles/workspace-ux.css';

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

type NormalizedDsRole = 'SOURCE' | 'TARGET' | 'BOTH';

const DS_ROLE_META: Record<NormalizedDsRole, { label: string; tone: PillTone }> = {
  SOURCE: { label: '来源库', tone: 'amber' },
  TARGET: { label: '目标库', tone: 'green' },
  BOTH: { label: '通用库', tone: 'violet' },
};

function normalizeDsRole(role?: string): NormalizedDsRole {
  const upper = (role || 'BOTH').trim().toUpperCase();
  if (upper === 'SOURCE' || upper === 'TARGET' || upper === 'BOTH') {
    return upper;
  }
  return 'BOTH';
}

interface DsSelectOption {
  value: string;
  label: string;
  searchText: string;
  name: string;
  dbType: string;
  role: NormalizedDsRole;
  roleMismatch?: boolean;
  deleted?: boolean;
  disabled?: boolean;
}

interface ModuleSelectOption {
  value: string;
  label: string;
  searchText: string;
  module: MigBusinessModule;
}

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
  const [saving, setSaving] = useState(false);
  const [exportingId, setExportingId] = useState<string | null>(null);
  const [importLoadingId, setImportLoadingId] = useState<string | null>(null);
  const [importModalProject, setImportModalProject] = useState<MigProject | null>(null);
  const [importModalJobs, setImportModalJobs] = useState<MigMappingJob[]>([]);

  // Clone modal state
  const [cloneSource, setCloneSource] = useState<MigProject | null>(null);
  const [cloning, setCloning] = useState(false);
  const [cloneSrcSchemas, setCloneSrcSchemas] = useState<string[]>([]);
  const [cloneTgtSchemas, setCloneTgtSchemas] = useState<string[]>([]);
  const [cloneSrcSchemaLoading, setCloneSrcSchemaLoading] = useState(false);
  const [cloneTgtSchemaLoading, setCloneTgtSchemaLoading] = useState(false);
  const cloneSrcSeqRef = useRef(0);
  const cloneTgtSeqRef = useRef(0);
  const [cloneForm] = Form.useForm();
  const watchedCloneSourceDsId = Form.useWatch('sourceDsId', cloneForm);
  const watchedCloneSourceSchema = Form.useWatch('sourceSchema', cloneForm);
  const watchedCloneTargetDsId = Form.useWatch('targetDsId', cloneForm);
  const watchedCloneTargetSchema = Form.useWatch('targetSchema', cloneForm);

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
  const [inheritedTemplateModName, setInheritedTemplateModName] = useState<string | null>(null);
  const [skippedTemplateDsIssues, setSkippedTemplateDsIssues] = useState<string[]>([]);
  const lastSuggestedCodeRef = useRef<string>('');
  const lastSuggestedOrderRef = useRef<number | undefined>(undefined);
  const lastInheritedDsRef = useRef<{
    sourceDsId?: string;
    sourceSchema?: string;
    targetDsId?: string;
    targetSchema?: string;
  }>({});
  const nextOrderReqSeqRef = useRef(0);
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

  // Create / Edit modal schema options
  const [srcSchemas, setSrcSchemas] = useState<string[]>([]);
  const [tgtSchemas, setTgtSchemas] = useState<string[]>([]);
  const [srcSchemaLoading, setSrcSchemaLoading] = useState(false);
  const [tgtSchemaLoading, setTgtSchemaLoading] = useState(false);
  const srcSchemaSeqRef = useRef(0);
  const tgtSchemaSeqRef = useRef(0);
  const [form] = Form.useForm();
  const watchedSourceDsId = Form.useWatch('sourceDsId', form);
  const watchedSourceSchema = Form.useWatch('sourceSchema', form);
  const watchedTargetDsId = Form.useWatch('targetDsId', form);
  const watchedTargetSchema = Form.useWatch('targetSchema', form);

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
      const [list, ungroupedRes] = await Promise.all([
        api.listModules(forceRefresh),
        api.pageProjects({ ungrouped: true, page: 1, pageSize: 1 }),
      ]);
      setModules(list);
      setUngroupedCount(ungroupedRes.total);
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
    nextModuleFilter = selectedModuleFilter
  ) => {
    projectsAbortRef.current?.abort();
    const controller = new AbortController();
    projectsAbortRef.current = controller;
    const reqSeq = ++projectsReqSeqRef.current;

    setLoading(true);
    try {
      const isUngrouped = nextModuleFilter === 'UNGROUPED';
      const modId =
        nextModuleFilter !== 'ALL' && nextModuleFilter !== 'UNGROUPED'
          ? nextModuleFilter
          : undefined;
      const res = await api.pageProjects(
        {
          keyword: nextKw.trim() || undefined,
          statusGroup: nextStatusGroup !== 'ALL' ? nextStatusGroup : undefined,
          moduleId: modId,
          ungrouped: isUngrouped ? true : undefined,
          page: nextPage,
          pageSize: nextSize,
        },
        controller.signal
      );
      if (reqSeq !== projectsReqSeqRef.current || controller.signal.aborted) return;
      if (res.records.length === 0 && nextPage > 1 && res.total > 0) {
        const clampedPage = Math.max(1, Math.ceil(res.total / nextSize));
        setProjectTotal(res.total);
        if (clampedPage !== page) {
          setPage(clampedPage);
        } else {
          void loadProjectsPage(clampedPage, nextSize, nextKw, nextStatusGroup, nextModuleFilter);
        }
        return;
      }
      setProjects(res.records);
      setProjectTotal(res.total);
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
      loadProjectsPage(page, pageSize, keyword, statusFilter, overrideModuleFilter ?? selectedModuleFilter),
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
      loadProjectsPage(page, pageSize, keyword, statusFilter, selectedModuleFilter),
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
    void loadProjectsPage(page, pageSize, keyword, statusFilter, selectedModuleFilter);
    setSelectedRowKeys([]);
    setSelectedProjects([]);
  }, [page, pageSize, keyword, statusFilter, selectedModuleFilter]);

  const dsMap = useMemo(() => new Map(datasources.map((d) => [d.id, d])), [datasources]);

  const sourceDatasources = useMemo(
    () =>
      datasources
        .filter((d) => {
          const r = normalizeDsRole(d.role);
          return r === 'SOURCE' || r === 'BOTH';
        })
        .sort((a, b) => {
          const ra = normalizeDsRole(a.role) === 'SOURCE' ? 0 : 1;
          const rb = normalizeDsRole(b.role) === 'SOURCE' ? 0 : 1;
          return ra - rb;
        }),
    [datasources]
  );

  const targetDatasources = useMemo(
    () =>
      datasources
        .filter((d) => {
          const r = normalizeDsRole(d.role);
          return r === 'TARGET' || r === 'BOTH';
        })
        .sort((a, b) => {
          const ra = normalizeDsRole(a.role) === 'TARGET' ? 0 : 1;
          const rb = normalizeDsRole(b.role) === 'TARGET' ? 0 : 1;
          return ra - rb;
        }),
    [datasources]
  );

  const moduleSelectOptions = useMemo<ModuleSelectOption[]>(
    () =>
      modules.map((m) => ({
        value: m.id,
        label: m.name,
        searchText: `${m.name} ${m.moduleCode || ''} ${m.owner || ''}`.toLowerCase(),
        module: m,
      })),
    [modules]
  );

  const renderModuleOption = (oriOption: { data?: unknown }) => {
    const data = oriOption.data as ModuleSelectOption | undefined;
    if (!data?.module) return null;
    const mod = data.module;
    const color = getModuleColorMeta(mod.colorTone);
    return (
      <div
        style={{
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: 8,
          minWidth: 0,
        }}
      >
        <span
          style={{
            display: 'inline-flex',
            alignItems: 'center',
            gap: 8,
            minWidth: 0,
            flex: 1,
          }}
        >
          <span className="mod-color-dot" style={{ background: color.hex }} />
          <span
            style={{
              overflow: 'hidden',
              textOverflow: 'ellipsis',
              whiteSpace: 'nowrap',
              fontWeight: 500,
              color: 'var(--text-primary)',
            }}
          >
            {mod.name}
          </span>
          {mod.moduleCode && (
            <span
              className="mono"
              style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', flexShrink: 0 }}
            >
              {mod.moduleCode}
            </span>
          )}
        </span>
        <StatusPill tone="neutral" mono style={{ flexShrink: 0 }}>
          {mod.batchCount ?? 0} 批
        </StatusPill>
      </div>
    );
  };

  const buildDsOptions = (side: 'source' | 'target', preservedId?: string): DsSelectOption[] => {
    const eligible = side === 'source' ? sourceDatasources : targetDatasources;
    const opts: DsSelectOption[] = eligible.map((d) => {
      const role = normalizeDsRole(d.role);
      const meta = DS_ROLE_META[role];
      return {
        value: d.id,
        label: `${d.name} (${d.dbType})`,
        searchText: `${d.name} ${d.dbType} ${meta.label}`.toLowerCase(),
        name: d.name,
        dbType: d.dbType,
        role,
      };
    });
    if (preservedId && !eligible.some((d) => d.id === preservedId)) {
      const cur = dsMap.get(preservedId);
      if (cur) {
        const role = normalizeDsRole(cur.role);
        const meta = DS_ROLE_META[role];
        opts.unshift({
          value: cur.id,
          label: `${cur.name} (${cur.dbType})`,
          searchText: `${cur.name} ${cur.dbType} ${meta.label}`.toLowerCase(),
          name: cur.name,
          dbType: cur.dbType,
          role,
          roleMismatch: true,
          disabled: true,
        });
      } else if (metaLoaded) {
        const deletedLabel = `已删除数据源 (#${preservedId})`;
        opts.unshift({
          value: preservedId,
          label: deletedLabel,
          searchText: `${deletedLabel} 已删除`.toLowerCase(),
          name: deletedLabel,
          dbType: '',
          role: side === 'source' ? 'SOURCE' : 'TARGET',
          deleted: true,
          disabled: true,
        });
      }
    }
    return opts;
  };

  const modalSourceDsOptions = useMemo(
    () => buildDsOptions('source', editing?.sourceDsId),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [sourceDatasources, dsMap, metaLoaded, editing?.sourceDsId]
  );

  const modalTargetDsOptions = useMemo(
    () => buildDsOptions('target', editing?.targetDsId),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [targetDatasources, dsMap, metaLoaded, editing?.targetDsId]
  );

  const cloneSourceDsOptions = useMemo(
    () => buildDsOptions('source', cloneSource?.sourceDsId),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [sourceDatasources, dsMap, metaLoaded, cloneSource?.sourceDsId]
  );

  const cloneTargetDsOptions = useMemo(
    () => buildDsOptions('target', cloneSource?.targetDsId),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [targetDatasources, dsMap, metaLoaded, cloneSource?.targetDsId]
  );

  const checkDsCompat = (
    dsId: string | undefined,
    side: 'source' | 'target'
  ): { status: 'empty' | 'ok' | 'deleted' | 'mismatch'; ds?: MigDatasource; role?: NormalizedDsRole } => {
    if (!dsId) return { status: 'empty' };
    const ds = dsMap.get(dsId);
    if (!ds) {
      return metaLoaded ? { status: 'deleted' } : { status: 'ok' };
    }
    const role = normalizeDsRole(ds.role);
    const allowed =
      side === 'source' ? role === 'SOURCE' || role === 'BOTH' : role === 'TARGET' || role === 'BOTH';
    return allowed ? { status: 'ok', ds, role } : { status: 'mismatch', ds, role };
  };

  const describeDsCompatIssue = (dsId: string | undefined, side: 'source' | 'target'): string | null => {
    const res = checkDsCompat(dsId, side);
    const sideLabel = side === 'source' ? '来源库' : '目标库';
    if (res.status === 'deleted') {
      return `${sideLabel}（#${dsId}）已被删除`;
    }
    if (res.status === 'mismatch' && res.ds && res.role) {
      return `${sideLabel}「${res.ds.name}」用途已变更为「${DS_ROLE_META[res.role].label}」`;
    }
    return null;
  };

  const formatPreviewDsName = (dsId?: string) => {
    if (!dsId) return '';
    const ds = dsMap.get(dsId);
    if (ds) return ds.name;
    return metaLoaded ? `已删除数据源 (#${dsId})` : dsId;
  };

  const activeEditSourceDsId = editing ? watchedSourceDsId ?? editing.sourceDsId : watchedSourceDsId;
  const activeEditTargetDsId = editing ? watchedTargetDsId ?? editing.targetDsId : watchedTargetDsId;
  const editSrcCompat = checkDsCompat(activeEditSourceDsId, 'source');
  const editTgtCompat = checkDsCompat(activeEditTargetDsId, 'target');
  const editCompatIssues = editing
    ? [
        describeDsCompatIssue(activeEditSourceDsId, 'source'),
        describeDsCompatIssue(activeEditTargetDsId, 'target'),
      ].filter((x): x is string => Boolean(x))
    : [];

  const activeCloneSourceDsId = cloneSource ? watchedCloneSourceDsId ?? cloneSource.sourceDsId : watchedCloneSourceDsId;
  const activeCloneTargetDsId = cloneSource ? watchedCloneTargetDsId ?? cloneSource.targetDsId : watchedCloneTargetDsId;
  const cloneSrcCompat = checkDsCompat(activeCloneSourceDsId, 'source');
  const cloneTgtCompat = checkDsCompat(activeCloneTargetDsId, 'target');
  const cloneCompatIssues = cloneSource
    ? [
        describeDsCompatIssue(activeCloneSourceDsId, 'source'),
        describeDsCompatIssue(activeCloneTargetDsId, 'target'),
      ].filter((x): x is string => Boolean(x))
    : [];

  const renderDsOption = (oriOption: { data?: unknown }) => {
    const data = oriOption.data as DsSelectOption | undefined;
    if (!data) return null;
    const meta = DS_ROLE_META[data.role];
    const pillTone: PillTone = data.deleted || data.roleMismatch ? 'red' : meta.tone;
    const pillText = data.deleted ? '已删除' : data.roleMismatch ? `已为${meta.label}` : meta.label;
    return (
      <div
        style={{
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: 8,
          minWidth: 0,
        }}
      >
        <span
          style={{
            overflow: 'hidden',
            textOverflow: 'ellipsis',
            whiteSpace: 'nowrap',
            minWidth: 0,
            flex: 1,
          }}
        >
          {data.name}
          {data.dbType && (
            <>
              {' '}
              <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                ({data.dbType})
              </span>
            </>
          )}
        </span>
        <StatusPill tone={pillTone} style={{ flexShrink: 0 }}>
          {pillText}
        </StatusPill>
      </div>
    );
  };

  const renderDsNotFound = (side: 'source' | 'target') => {
    const hasEligible = side === 'source' ? sourceDatasources.length > 0 : targetDatasources.length > 0;
    const sideLabel = side === 'source' ? '来源库' : '目标库';
    return (
      <div
        style={{
          padding: '8px 4px',
          fontSize: 'var(--fs-xs)',
          color: 'var(--text-muted)',
          textAlign: 'center',
        }}
      >
        {hasEligible
          ? `未找到匹配的${sideLabel}`
          : `暂无「${sideLabel}」或「通用库」，请先在数据库连接管理中配置`}
      </div>
    );
  };

  const filterDsOption = (input: string, option?: DsSelectOption) =>
    String(option?.searchText || '').includes(input.trim().toLowerCase());

  const loadSchemasFor = async (
    dsId: string,
    side: 'source' | 'target',
    preserveCurrent = false,
    clearBeforeFetch = !preserveCurrent
  ) => {
    const seqRef = side === 'source' ? srcSchemaSeqRef : tgtSchemaSeqRef;
    const reqSeq = ++seqRef.current;

    if (clearBeforeFetch) {
      if (side === 'source') setSrcSchemas([]);
      else setTgtSchemas([]);
    }
    if (side === 'source') setSrcSchemaLoading(true);
    else setTgtSchemaLoading(true);

    try {
      const list = await api.listSchemas(dsId);
      if (reqSeq !== seqRef.current) return;
      if (side === 'source') setSrcSchemas(list);
      else setTgtSchemas(list);
      if (preserveCurrent) return;
      const ds = dsMap.get(dsId);
      const trimmedDef = (ds?.defaultSchema || '').trim();
      if (trimmedDef) {
        const matched =
          list.find((s) => s === trimmedDef) ||
          list.find((s) => s.toLowerCase() === trimmedDef.toLowerCase()) ||
          trimmedDef;
        form.setFieldValue(side === 'source' ? 'sourceSchema' : 'targetSchema', matched);
        if (side === 'source' && lastInheritedDsRef.current.sourceDsId === dsId) {
          lastInheritedDsRef.current.sourceSchema = matched;
        } else if (side === 'target' && lastInheritedDsRef.current.targetDsId === dsId) {
          lastInheritedDsRef.current.targetSchema = matched;
        }
      } else if (list.length > 0) {
        form.setFieldValue(side === 'source' ? 'sourceSchema' : 'targetSchema', list[0]);
        if (side === 'source' && lastInheritedDsRef.current.sourceDsId === dsId) {
          lastInheritedDsRef.current.sourceSchema = list[0];
        } else if (side === 'target' && lastInheritedDsRef.current.targetDsId === dsId) {
          lastInheritedDsRef.current.targetSchema = list[0];
        }
      }
    } catch {
      if (reqSeq !== seqRef.current) return;
      if (!preserveCurrent) {
        const ds = dsMap.get(dsId);
        if (ds?.defaultSchema) {
          form.setFieldValue(side === 'source' ? 'sourceSchema' : 'targetSchema', ds.defaultSchema);
          if (side === 'source' && lastInheritedDsRef.current.sourceDsId === dsId) {
            lastInheritedDsRef.current.sourceSchema = ds.defaultSchema;
          } else if (side === 'target' && lastInheritedDsRef.current.targetDsId === dsId) {
            lastInheritedDsRef.current.targetSchema = ds.defaultSchema;
          }
        }
      }
    } finally {
      if (reqSeq === seqRef.current) {
        if (side === 'source') setSrcSchemaLoading(false);
        else setTgtSchemaLoading(false);
      }
    }
  };

  const applyModuleDefaultsForCreate = (modId?: string | null) => {
    const reqSeq = ++nextOrderReqSeqRef.current;
    const mod = modId ? moduleMap.get(String(modId)) : undefined;

    const resetInheritedSide = (side: 'source' | 'target') => {
      const prev = lastInheritedDsRef.current;
      if (side === 'source') {
        if (prev.sourceDsId && form.getFieldValue('sourceDsId') === prev.sourceDsId) {
          srcSchemaSeqRef.current += 1;
          setSrcSchemas([]);
          setSrcSchemaLoading(false);
          form.setFieldValue('sourceDsId', undefined);
          if (
            prev.sourceSchema === undefined ||
            form.getFieldValue('sourceSchema') === prev.sourceSchema
          ) {
            form.setFieldValue('sourceSchema', undefined);
          }
        }
        prev.sourceDsId = undefined;
        prev.sourceSchema = undefined;
      } else {
        if (prev.targetDsId && form.getFieldValue('targetDsId') === prev.targetDsId) {
          tgtSchemaSeqRef.current += 1;
          setTgtSchemas([]);
          setTgtSchemaLoading(false);
          form.setFieldValue('targetDsId', undefined);
          if (
            prev.targetSchema === undefined ||
            form.getFieldValue('targetSchema') === prev.targetSchema
          ) {
            form.setFieldValue('targetSchema', undefined);
          }
        }
        prev.targetDsId = undefined;
        prev.targetSchema = undefined;
      }
    };

    const curOrder = form.getFieldValue('sortOrder') as number | null | undefined;
    const currentCode = String(form.getFieldValue('projectCode') || '').trim();

    if (mod) {
      const estimatedNextOrder = (mod.batchCount ?? 0) + 1;
      if (curOrder === undefined || curOrder === null || curOrder === lastSuggestedOrderRef.current) {
        lastSuggestedOrderRef.current = estimatedNextOrder;
        form.setFieldValue('sortOrder', estimatedNextOrder);
      }

      if (mod.moduleCode) {
        if (!currentCode || currentCode === lastSuggestedCodeRef.current) {
          const suggested = `${mod.moduleCode}_B${estimatedNextOrder}`;
          lastSuggestedCodeRef.current = suggested;
          form.setFieldValue('projectCode', suggested);
        }
      } else if (currentCode && currentCode === lastSuggestedCodeRef.current) {
        lastSuggestedCodeRef.current = '';
        form.setFieldValue('projectCode', undefined);
      }

      void api
        .pageProjects({ moduleId: mod.id, page: 1, pageSize: 100 })
        .then((res) => {
          if (reqSeq !== nextOrderReqSeqRef.current) return;
          const maxOrder = res.records.reduce((max, item) => Math.max(max, item.sortOrder ?? 0), 0);
          const exactNext = Math.max(maxOrder + 1, 1);
          const latestOrder = form.getFieldValue('sortOrder') as number | null | undefined;
          if (latestOrder === undefined || latestOrder === null || latestOrder === lastSuggestedOrderRef.current) {
            lastSuggestedOrderRef.current = exactNext;
            form.setFieldValue('sortOrder', exactNext);
          }
          const curCode = String(form.getFieldValue('projectCode') || '').trim();
          if (mod.moduleCode && (!curCode || curCode === lastSuggestedCodeRef.current)) {
            const suggested = `${mod.moduleCode}_B${exactNext}`;
            lastSuggestedCodeRef.current = suggested;
            form.setFieldValue('projectCode', suggested);
          }
        })
        .catch(() => {
          // Keep estimated order on transient error
        });
    } else {
      if (curOrder !== undefined && curOrder !== null && curOrder === lastSuggestedOrderRef.current) {
        lastSuggestedOrderRef.current = undefined;
        form.setFieldValue('sortOrder', undefined);
      }
      if (currentCode && currentCode === lastSuggestedCodeRef.current) {
        lastSuggestedCodeRef.current = '';
        form.setFieldValue('projectCode', undefined);
      }
    }

    const skippedIssues: string[] = [];
    let anyApplied = false;

    if (mod?.defaultSourceDsId) {
      if (checkDsCompat(mod.defaultSourceDsId, 'source').status === 'ok') {
        form.setFieldValue('sourceDsId', mod.defaultSourceDsId);
        const nextSrcSchema = mod.defaultSourceSchema || undefined;
        form.setFieldValue('sourceSchema', nextSrcSchema);
        lastInheritedDsRef.current.sourceDsId = mod.defaultSourceDsId;
        lastInheritedDsRef.current.sourceSchema = nextSrcSchema;
        anyApplied = true;
        void loadSchemasFor(mod.defaultSourceDsId, 'source', Boolean(mod.defaultSourceSchema), true);
      } else {
        srcSchemaSeqRef.current += 1;
        setSrcSchemas([]);
        setSrcSchemaLoading(false);
        form.setFieldValue('sourceDsId', undefined);
        form.setFieldValue('sourceSchema', undefined);
        lastInheritedDsRef.current.sourceDsId = undefined;
        lastInheritedDsRef.current.sourceSchema = undefined;
        skippedIssues.push(describeDsCompatIssue(mod.defaultSourceDsId, 'source') || '默认来源库不可用');
      }
    } else {
      resetInheritedSide('source');
    }

    if (mod?.defaultTargetDsId) {
      if (checkDsCompat(mod.defaultTargetDsId, 'target').status === 'ok') {
        form.setFieldValue('targetDsId', mod.defaultTargetDsId);
        const nextTgtSchema = mod.defaultTargetSchema || undefined;
        form.setFieldValue('targetSchema', nextTgtSchema);
        lastInheritedDsRef.current.targetDsId = mod.defaultTargetDsId;
        lastInheritedDsRef.current.targetSchema = nextTgtSchema;
        anyApplied = true;
        void loadSchemasFor(mod.defaultTargetDsId, 'target', Boolean(mod.defaultTargetSchema), true);
      } else {
        tgtSchemaSeqRef.current += 1;
        setTgtSchemas([]);
        setTgtSchemaLoading(false);
        form.setFieldValue('targetDsId', undefined);
        form.setFieldValue('targetSchema', undefined);
        lastInheritedDsRef.current.targetDsId = undefined;
        lastInheritedDsRef.current.targetSchema = undefined;
        skippedIssues.push(describeDsCompatIssue(mod.defaultTargetDsId, 'target') || '默认目标库不可用');
      }
    } else {
      resetInheritedSide('target');
    }

    setInheritedTemplateModName(mod && anyApplied ? mod.name : null);
    setSkippedTemplateDsIssues(skippedIssues);
  };

  const closeProjectModal = () => {
    nextOrderReqSeqRef.current += 1;
    srcSchemaSeqRef.current += 1;
    tgtSchemaSeqRef.current += 1;
    setModalOpen(false);
  };

  const openCreate = () => {
    form.resetFields();
    srcSchemaSeqRef.current += 1;
    tgtSchemaSeqRef.current += 1;
    nextOrderReqSeqRef.current += 1;
    lastSuggestedCodeRef.current = '';
    lastSuggestedOrderRef.current = undefined;
    lastInheritedDsRef.current = {};
    setEditing(null);
    setInheritedTemplateModName(null);
    setSkippedTemplateDsIssues([]);
    setSrcSchemas([]);
    setTgtSchemas([]);
    setSrcSchemaLoading(false);
    setTgtSchemaLoading(false);

    if (activeModule) {
      form.setFieldValue('moduleId', activeModule.id);
      applyModuleDefaultsForCreate(activeModule.id);
    }
    setModalOpen(true);
  };

  const openEdit = (p: MigProject) => {
    form.resetFields();
    srcSchemaSeqRef.current += 1;
    tgtSchemaSeqRef.current += 1;
    nextOrderReqSeqRef.current += 1;
    lastSuggestedCodeRef.current = '';
    lastSuggestedOrderRef.current = undefined;
    lastInheritedDsRef.current = {};
    setEditing(p);
    setInheritedTemplateModName(null);
    setSkippedTemplateDsIssues([]);
    setSrcSchemas([]);
    setTgtSchemas([]);
    setSrcSchemaLoading(false);
    setTgtSchemaLoading(false);
    form.setFieldsValue({
      ...p,
      moduleId: p.moduleId || undefined,
      sortOrder: p.sortOrder && p.sortOrder > 0 ? p.sortOrder : undefined,
    });
    if (p.sourceDsId && (!metaLoaded || dsMap.has(p.sourceDsId))) {
      void loadSchemasFor(p.sourceDsId, 'source', true, true);
    }
    if (p.targetDsId && (!metaLoaded || dsMap.has(p.targetDsId))) {
      void loadSchemasFor(p.targetDsId, 'target', true, true);
    }
    setModalOpen(true);
  };

  const handleCreateModalModuleChange = (val?: string) => {
    if (!editing) {
      applyModuleDefaultsForCreate(val ?? null);
      return;
    }
    const nextModId = val || null;
    const origModId = editing.moduleId || null;
    if (nextModId !== origModId) {
      form.setFieldValue('sortOrder', undefined);
    } else if (editing.sortOrder && editing.sortOrder > 0) {
      form.setFieldValue('sortOrder', editing.sortOrder);
    }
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

  const handleSave = async (enterWorkspaceAfter = false) => {
    let vals: Partial<MigProject>;
    try {
      vals = await form.validateFields();
    } catch {
      return;
    }
    setSaving(true);
    try {
      const nextModuleId = vals.moduleId || null;
      const nextSortOrder =
        typeof vals.sortOrder === 'number' && vals.sortOrder > 0 ? vals.sortOrder : undefined;

      if (editing) {
        const payload: Partial<MigProject> & { clearModule?: boolean } = {
          ...vals,
          name: vals.name?.trim(),
          projectCode: vals.projectCode?.trim() || undefined,
          moduleId: nextModuleId,
          sortOrder: nextSortOrder,
          clearModule: Boolean(editing.moduleId && !nextModuleId),
        };
        await api.updateProject(editing.id, payload);
        message.success('迁移批次已更新');
        setModalOpen(false);
        void refreshProjectsAndStats();
      } else {
        const payload: Partial<MigProject> = {
          ...vals,
          name: vals.name?.trim(),
          projectCode: vals.projectCode?.trim() || undefined,
          moduleId: nextModuleId,
          sortOrder: nextSortOrder,
        };
        const created = await api.createProject(payload);
        message.success('迁移批次已创建');
        setModalOpen(false);
        void refreshProjectsAndStats();
        if (enterWorkspaceAfter && created?.id) {
          navigate(`/projects/${created.id}/workspace`);
        }
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '保存迁移批次失败');
    } finally {
      setSaving(false);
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
          loadProjectsPage(page, pageSize, keyword, statusFilter, selectedModuleFilter),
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
      await loadProjectsPage(page, pageSize, keyword, statusFilter, selectedModuleFilter);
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

  const loadCloneSchemasFor = async (
    dsId: string,
    side: 'source' | 'target',
    preserveCurrent = false,
    clearBeforeFetch = !preserveCurrent
  ) => {
    const seqRef = side === 'source' ? cloneSrcSeqRef : cloneTgtSeqRef;
    const reqSeq = ++seqRef.current;

    if (clearBeforeFetch) {
      if (side === 'source') setCloneSrcSchemas([]);
      else setCloneTgtSchemas([]);
    }
    if (side === 'source') setCloneSrcSchemaLoading(true);
    else setCloneTgtSchemaLoading(true);

    try {
      const list = await api.listSchemas(dsId);
      if (reqSeq !== seqRef.current) return;
      if (side === 'source') setCloneSrcSchemas(list);
      else setCloneTgtSchemas(list);
      if (preserveCurrent) return;
      const ds = dsMap.get(dsId);
      const trimmedDef = (ds?.defaultSchema || '').trim();
      if (trimmedDef) {
        const matched =
          list.find((s) => s === trimmedDef) ||
          list.find((s) => s.toLowerCase() === trimmedDef.toLowerCase()) ||
          trimmedDef;
        cloneForm.setFieldValue(side === 'source' ? 'sourceSchema' : 'targetSchema', matched);
      } else if (list.length > 0) {
        cloneForm.setFieldValue(side === 'source' ? 'sourceSchema' : 'targetSchema', list[0]);
      }
    } catch {
      if (reqSeq !== seqRef.current) return;
      if (!preserveCurrent) {
        const ds = dsMap.get(dsId);
        if (ds?.defaultSchema) {
          cloneForm.setFieldValue(side === 'source' ? 'sourceSchema' : 'targetSchema', ds.defaultSchema);
        }
      }
    } finally {
      if (reqSeq === seqRef.current) {
        if (side === 'source') setCloneSrcSchemaLoading(false);
        else setCloneTgtSchemaLoading(false);
      }
    }
  };

  const openClone = (p: MigProject) => {
    cloneForm.resetFields();
    cloneSrcSeqRef.current += 1;
    cloneTgtSeqRef.current += 1;
    setCloneSource(p);
    setCloneSrcSchemas([]);
    setCloneTgtSchemas([]);
    setCloneSrcSchemaLoading(false);
    setCloneTgtSchemaLoading(false);
    const suffix = Date.now().toString(36).slice(-4).toUpperCase();
    cloneForm.setFieldsValue({
      projectName: `${p.name} (副本)`,
      projectCode: `${p.projectCode || 'PROJ'}_COPY_${suffix}`,
      moduleId: p.moduleId || undefined,
      sourceDsId: p.sourceDsId,
      sourceSchema: p.sourceSchema,
      targetDsId: p.targetDsId,
      targetSchema: p.targetSchema,
      includeDisabled: true,
    });
    if (p.sourceDsId && (!metaLoaded || dsMap.has(p.sourceDsId))) {
      void loadCloneSchemasFor(p.sourceDsId, 'source', true, true);
    }
    if (p.targetDsId && (!metaLoaded || dsMap.has(p.targetDsId))) {
      void loadCloneSchemasFor(p.targetDsId, 'target', true, true);
    }
  };

  const handleCloneSubmit = async (enterWorkspaceAfter = false) => {
    if (!cloneSource) return;
    let vals: {
      projectCode: string;
      projectName: string;
      moduleId?: string | null;
      sourceDsId?: string;
      targetDsId?: string;
      sourceSchema?: string;
      targetSchema?: string;
      includeDisabled?: boolean;
    };
    try {
      vals = await cloneForm.validateFields();
    } catch {
      return;
    }
    setCloning(true);
    try {
      const created = await api.cloneProject(cloneSource.id, {
        projectCode: vals.projectCode.trim(),
        projectName: vals.projectName.trim(),
        moduleId: vals.moduleId || null,
        clearModule: Boolean(cloneSource.moduleId && !vals.moduleId),
        sourceDsId: vals.sourceDsId || undefined,
        targetDsId: vals.targetDsId || undefined,
        sourceSchema: vals.sourceSchema?.trim() || undefined,
        targetSchema: vals.targetSchema?.trim() || undefined,
        includeDisabled: Boolean(vals.includeDisabled),
      });
      message.success(`已克隆迁移批次「${created.name}」`);
      setCloneSource(null);
      void refreshProjectsAndStats();
      if (enterWorkspaceAfter && created?.id) {
        navigate(`/projects/${created.id}/workspace`);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '克隆迁移批次失败');
    } finally {
      setCloning(false);
    }
  };

  const openImportModal = async (p: MigProject) => {
    setImportLoadingId(p.id);
    try {
      const jobs = await api.listJobs(p.id, false, true).catch(() => [] as MigMappingJob[]);
      setImportModalJobs(jobs);
      setImportModalProject(p);
    } finally {
      setImportLoadingId(null);
    }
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
        label: importLoadingId === r.id ? '正在打开导入向导...' : '导入迁移模板 JSON',
        icon: <UploadIcon size={13} strokeWidth={1.8} />,
        disabled: importLoadingId === r.id,
        onClick: () => void openImportModal(r),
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

  const tableColumns: ColumnsType<MigProject> = [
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
                        onClick={() => void handleMoveBatchOrder(r, -1)}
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
                        onClick={() => void handleMoveBatchOrder(r, 1)}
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
            render: (_: unknown, r: MigProject) => renderModuleBadgeForProject(r),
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
                  onPressEnter={() => void saveInlineRename(r)}
                  onKeyDown={(e) => {
                    if (e.key === 'Escape') cancelInlineRename();
                  }}
                />
                <Tooltip title="保存 (Enter)">
                  <Button
                    size="small"
                    type="primary"
                    loading={renamingSaving}
                    aria-label="保存批次名称"
                    icon={<Check size={12} strokeWidth={2.2} />}
                    onClick={() => void saveInlineRename(r)}
                  />
                </Tooltip>
                <Tooltip title="取消 (Esc)">
                  <Button
                    size="small"
                    disabled={renamingSaving}
                    aria-label="取消重命名"
                    icon={<X size={12} strokeWidth={2} />}
                    onClick={cancelInlineRename}
                  />
                </Tooltip>
              </div>
            ) : (
              <div className="projects-batch-name-row">
                <a
                  href={workspaceUrl}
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
                      startInlineRename(r);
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
          <Dropdown menu={buildRowMoreMenu(r)} trigger={['click']} placement="bottomRight">
            <Button
              size="small"
              aria-label="更多批次操作"
              loading={exportingId === r.id || importLoadingId === r.id}
              icon={<MoreHorizontal size={14} strokeWidth={1.9} />}
              onClick={(e) => e.stopPropagation()}
            />
          </Dropdown>
        </Space>
      ),
    },
  ];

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
                                  loading={exportingId === r.id || importLoadingId === r.id}
                                  icon={<MoreHorizontal size={14} strokeWidth={1.9} />}
                                />
                              </Dropdown>
                              <Button
                                type="primary"
                                size="small"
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
      <Modal
        title={editing ? '编辑迁移批次' : '新建迁移批次'}
        open={modalOpen}
        centered
        destroyOnHidden
        styles={{ body: { maxHeight: 'calc(100vh - 210px)', overflowY: 'auto', paddingRight: 4 } }}
        onCancel={closeProjectModal}
        footer={
          <Space>
            <Button onClick={closeProjectModal}>取消</Button>
            {editing ? (
              <Button type="primary" loading={saving} onClick={() => handleSave(false)}>
                保存修改
              </Button>
            ) : (
              <>
                <Button loading={saving} onClick={() => handleSave(false)}>
                  仅创建
                </Button>
                <Button type="primary" loading={saving} onClick={() => handleSave(true)}>
                  创建并进入工作台
                </Button>
              </>
            )}
          </Space>
        }
        width={660}
      >
        <Form form={form} layout="vertical">
          {editing && editCompatIssues.length > 0 && (
            <Alert
              type="warning"
              showIcon
              icon={<AlertTriangle size={14} strokeWidth={2} style={{ marginTop: 2 }} />}
              style={{ marginBottom: 14, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
              message={`当前批次原关联的${editCompatIssues.join('；')}。若仅修改名称、备注或 Schema 可保留原配置；如需更换数据源或克隆新批次，须选择合规的「来源库/目标库」或「通用库」。`}
            />
          )}

          <div className="form-section-group">
            <div className="form-section-title">归属业务模块与批次顺序</div>
            <Row gutter={16}>
              <Col span={16}>
                <Form.Item
                  name="moduleId"
                  label="所属业务模块"
                  tooltip="可将批次归入对应业务模块；新建时若模块配置了默认源/目标库模板将自动继承"
                  style={{
                    marginBottom:
                      !editing && (inheritedTemplateModName || skippedTemplateDsIssues.length > 0) ? 12 : 0,
                  }}
                >
                  <Select
                    allowClear
                    showSearch
                    placeholder="可选，不选则归入「未分组」"
                    options={moduleSelectOptions}
                    optionRender={renderModuleOption}
                    filterOption={(input, option) =>
                      String(option?.searchText || '').includes(input.trim().toLowerCase())
                    }
                    onChange={(val) => handleCreateModalModuleChange(val)}
                  />
                </Form.Item>
              </Col>
              <Col span={8}>
                <Form.Item
                  name="sortOrder"
                  label="模块内批次序号"
                  tooltip="编排同一业务模块下的执行先后顺序（如第 1 批、第 2 批）"
                  style={{
                    marginBottom:
                      !editing && (inheritedTemplateModName || skippedTemplateDsIssues.length > 0) ? 12 : 0,
                  }}
                >
                  <InputNumber
                    min={1}
                    max={9999}
                    precision={0}
                    style={{ width: '100%' }}
                    className="mono"
                    placeholder="自动顺延"
                  />
                </Form.Item>
              </Col>
            </Row>

            {!editing && inheritedTemplateModName && (
              <div
                className="batch-inherit-banner"
                style={{ marginBottom: skippedTemplateDsIssues.length > 0 ? 8 : 0 }}
              >
                <Info size={14} strokeWidth={2} style={{ marginTop: 2, flexShrink: 0 }} />
                <span>
                  已自动继承「<strong>{inheritedTemplateModName}</strong>」的默认源/目标库模板（可按需手动修改）
                </span>
              </div>
            )}

            {!editing && skippedTemplateDsIssues.length > 0 && (
              <Alert
                type="warning"
                showIcon
                icon={<AlertTriangle size={14} strokeWidth={2} style={{ marginTop: 2 }} />}
                style={{ marginBottom: 0, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
                message={`模块默认模板中的${skippedTemplateDsIssues.join('；')}，已跳过自动预填，请手动选择合规数据源。`}
              />
            )}
          </div>

          <div className="form-section-group">
            <div className="form-section-title">批次基本信息</div>
            <Row gutter={16}>
              <Col span={14}>
                <Form.Item
                  name="name"
                  label="批次名称"
                  rules={[
                    { required: true, whitespace: true, message: '请输入批次名称' },
                    {
                      validator: (_, value?: string) => {
                        const trimmed = (value || '').trim().toLowerCase();
                        if (!trimmed) return Promise.resolve();
                        const dup = projects.some(
                          (p) => p.id !== editing?.id && p.name.trim().toLowerCase() === trimmed
                        );
                        return dup
                          ? Promise.reject(new Error('批次名称已存在，请更换其他名称'))
                          : Promise.resolve();
                      },
                    },
                  ]}
                >
                  <Input placeholder="如 第一批-核心基础档案（不可重名）" />
                </Form.Item>
              </Col>
              <Col span={10}>
                <Form.Item
                  name="projectCode"
                  label="批次编码"
                  tooltip="可选，留空自动生成；选择业务模块时将友好建议前缀编码，可随时修改"
                >
                  <Input className="mono" placeholder="留空自动生成，如 CREDIT_B1" />
                </Form.Item>
              </Col>
            </Row>

            <Form.Item name="remark" label="批次说明" style={{ marginBottom: 0 }}>
              <Input.TextArea rows={2} placeholder="记录业务背景、源库字符集或注意事项" />
            </Form.Item>
          </div>

          <div className="form-section-group" style={{ marginBottom: editing ? 14 : 0 }}>
            <div className="form-section-title">来源库 / 目标库迁移链路配置</div>
            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="sourceDsId"
                  label="来源库（老库）"
                  tooltip="仅筛选数据库连接管理中用途为「来源库」或「通用库」的连接"
                  rules={[{ required: true, message: '请选择来源库' }]}
                >
                  <Select
                    showSearch
                    placeholder="请选择要迁出数据的老库"
                    popupMatchSelectWidth={false}
                    styles={{ popup: { root: { minWidth: 360, maxWidth: 520 } } }}
                    onChange={(id) => loadSchemasFor(id, 'source', false, true)}
                    options={modalSourceDsOptions}
                    filterOption={filterDsOption}
                    optionRender={renderDsOption}
                    notFoundContent={renderDsNotFound('source')}
                  />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="sourceSchema"
                  label="来源模式 (Schema)"
                  tooltip="可从下拉列表中选择，也可直接手动输入目标库未连通时的 Schema 名称"
                  rules={[{ required: true, whitespace: true, message: '请指定来源 Schema' }]}
                >
                  <AutoComplete
                    allowClear
                    options={srcSchemas.map((s) => ({ value: s }))}
                    filterOption={(inputValue, option) =>
                      String(option?.value || '')
                        .toUpperCase()
                        .includes(inputValue.trim().toUpperCase())
                    }
                    notFoundContent={srcSchemaLoading ? <Spin size="small" /> : undefined}
                    onOpenChange={(open) => {
                      const dsId = form.getFieldValue('sourceDsId');
                      if (open && dsId && srcSchemas.length === 0 && !srcSchemaLoading) {
                        void loadSchemasFor(dsId, 'source', true, false);
                      }
                    }}
                  >
                    <Input
                      className="mono"
                      placeholder={srcSchemaLoading ? '正在获取 Schema 列表...' : '选择或手动输入，如 LEGACY'}
                      suffix={srcSchemaLoading ? <Spin size="small" /> : undefined}
                    />
                  </AutoComplete>
                </Form.Item>
              </Col>
            </Row>

            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="targetDsId"
                  label="目标库（新库）"
                  tooltip="仅筛选数据库连接管理中用途为「目标库」或「通用库」的连接"
                  rules={[{ required: true, message: '请选择目标库' }]}
                  style={{ marginBottom: 0 }}
                >
                  <Select
                    showSearch
                    placeholder="请选择要写入数据的新库"
                    popupMatchSelectWidth={false}
                    styles={{ popup: { root: { minWidth: 360, maxWidth: 520 } } }}
                    onChange={(id) => loadSchemasFor(id, 'target', false, true)}
                    options={modalTargetDsOptions}
                    filterOption={filterDsOption}
                    optionRender={renderDsOption}
                    notFoundContent={renderDsNotFound('target')}
                  />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="targetSchema"
                  label="目标模式 (Schema)"
                  tooltip="可从下拉列表中选择，也可直接手动输入自定义 Schema 名称"
                  rules={[{ required: true, whitespace: true, message: '请指定目标 Schema' }]}
                  style={{ marginBottom: 0 }}
                >
                  <AutoComplete
                    allowClear
                    options={tgtSchemas.map((s) => ({ value: s }))}
                    filterOption={(inputValue, option) =>
                      String(option?.value || '')
                        .toUpperCase()
                        .includes(inputValue.trim().toUpperCase())
                    }
                    notFoundContent={tgtSchemaLoading ? <Spin size="small" /> : undefined}
                    onOpenChange={(open) => {
                      const dsId = form.getFieldValue('targetDsId');
                      if (open && dsId && tgtSchemas.length === 0 && !tgtSchemaLoading) {
                        void loadSchemasFor(dsId, 'target', true, false);
                      }
                    }}
                  >
                    <Input
                      className="mono"
                      placeholder={tgtSchemaLoading ? '正在获取 Schema 列表...' : '选择或手动输入，如 new_app'}
                      suffix={tgtSchemaLoading ? <Spin size="small" /> : undefined}
                    />
                  </AutoComplete>
                </Form.Item>
              </Col>
            </Row>

            {(watchedSourceDsId || watchedTargetDsId) && (
              <div
                className="readonly-field-box"
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: 8,
                  flexWrap: 'wrap',
                  padding: '8px 12px',
                  marginTop: 12,
                  fontSize: 'var(--fs-xs)',
                }}
              >
                <span style={{ color: 'var(--text-muted)', fontWeight: 500 }}>迁移链路预览</span>
                <StatusPill
                  tone={editSrcCompat.status === 'deleted' || editSrcCompat.status === 'mismatch' ? 'red' : 'neutral'}
                  mono
                >
                  {watchedSourceDsId
                    ? `${formatPreviewDsName(watchedSourceDsId)} · ${watchedSourceSchema || '未选 Schema'}`
                    : '待选来源库'}
                </StatusPill>
                <ArrowRight size={13} color="var(--text-subtle)" />
                <StatusPill
                  tone={editTgtCompat.status === 'deleted' || editTgtCompat.status === 'mismatch' ? 'red' : 'green'}
                  mono
                >
                  {watchedTargetDsId
                    ? `${formatPreviewDsName(watchedTargetDsId)} · ${watchedTargetSchema || '未选 Schema'}`
                    : '待选目标库'}
                </StatusPill>
              </div>
            )}
          </div>

          {editing && (
            <Alert
              type="info"
              showIcon
              icon={<Info size={14} strokeWidth={2} style={{ marginTop: 2 }} />}
              style={{ marginBottom: 0, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
              message="修改来源或目标 Schema 并保存后，系统将自动批量同步本批次下所有使用旧 Schema 的映射任务（跨 Schema 关联的表不受影响）。"
            />
          )}
        </Form>
      </Modal>

      {/* Clone Migration Batch Modal */}
      <Modal
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Copy size={16} strokeWidth={1.9} />
            <span>克隆迁移批次</span>
          </div>
        }
        open={Boolean(cloneSource)}
        centered
        destroyOnHidden
        width="min(640px, 94vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
        onCancel={() => {
          if (!cloning) setCloneSource(null);
        }}
        footer={
          <Space>
            <Button disabled={cloning} onClick={() => setCloneSource(null)}>
              取消
            </Button>
            <Button loading={cloning} onClick={() => void handleCloneSubmit(false)}>
              仅克隆
            </Button>
            <Button type="primary" loading={cloning} onClick={() => void handleCloneSubmit(true)}>
              克隆并进入工作台
            </Button>
          </Space>
        }
      >
        {cloneSource && (
          <Alert
            type="info"
            showIcon
            icon={<Info size={14} strokeWidth={2} style={{ marginTop: 2 }} />}
            style={{ marginBottom: 14, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
            message={
              <span>
                将基于「<strong>{cloneSource.name}</strong>」深拷贝其名下的映射任务配置，并自动改写为新批次的源/目标 Schema。
              </span>
            }
          />
        )}
        {cloneSource && cloneCompatIssues.length > 0 && (
          <Alert
            type="error"
            showIcon
            icon={<AlertCircle size={14} strokeWidth={2} style={{ marginTop: 2 }} />}
            style={{ marginBottom: 14, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
            message={`原批次关联的${cloneCompatIssues.join('；')}。克隆新批次必须选择合规的来源库与目标库，请重新选择后再提交。`}
          />
        )}
        <Form form={cloneForm} layout="vertical">
          <div className="form-section-group">
            <div className="form-section-title">新批次基本信息与归属</div>
            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="projectName"
                  label="新批次名称"
                  rules={[
                    { required: true, whitespace: true, message: '请输入新批次名称' },
                    {
                      validator: (_, value?: string) => {
                        const trimmed = (value || '').trim().toLowerCase();
                        if (!trimmed) return Promise.resolve();
                        const dup = projects.some((p) => p.name.trim().toLowerCase() === trimmed);
                        return dup
                          ? Promise.reject(new Error('批次名称已存在，请更换其他名称'))
                          : Promise.resolve();
                      },
                    },
                  ]}
                >
                  <Input placeholder="输入新批次名称" />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="projectCode"
                  label="新批次编码"
                  tooltip="唯一标识该迁移批次的编码，建议使用字母、数字与下划线"
                  rules={[{ required: true, whitespace: true, message: '请输入新批次编码' }]}
                >
                  <Input className="mono" placeholder="如 BATCH_02_COPY" />
                </Form.Item>
              </Col>
            </Row>
            <Form.Item
              name="moduleId"
              label="目标所属业务模块"
              tooltip="默认沿用原批次的所属业务模块，也可指定到其他业务模块或设为未分组"
              style={{ marginBottom: 0 }}
            >
              <Select
                allowClear
                showSearch
                placeholder="不选则归入「未分组」"
                options={moduleSelectOptions}
                optionRender={renderModuleOption}
                filterOption={(input, option) =>
                  String(option?.searchText || '').includes(input.trim().toLowerCase())
                }
              />
            </Form.Item>
          </div>

          <div className="form-section-group">
            <div className="form-section-title">来源库 / 目标库迁移链路配置</div>
            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="sourceDsId"
                  label="来源库（可选替换）"
                  tooltip="默认沿用原批次来源库，也可切换为其他「来源库」或「通用库」"
                  rules={[
                    { required: true, message: '请选择合规的来源库' },
                    {
                      validator: (_, value?: string) => {
                        if (!value) return Promise.resolve();
                        const ds = dsMap.get(value);
                        if (!ds) {
                          if (!metaLoaded) return Promise.resolve();
                          return Promise.reject(new Error('当前来源库已被删除，请重新选择有效的「来源库」或「通用库」'));
                        }
                        const role = normalizeDsRole(ds.role);
                        if (role !== 'SOURCE' && role !== 'BOTH') {
                          return Promise.reject(
                            new Error(`「${ds.name}」用途为「${DS_ROLE_META[role].label}」，不可作为来源库，请更换为「来源库」或「通用库」`)
                          );
                        }
                        return Promise.resolve();
                      },
                    },
                  ]}
                >
                  <Select
                    showSearch
                    placeholder="沿用原来源库"
                    popupMatchSelectWidth={false}
                    styles={{ popup: { root: { minWidth: 360, maxWidth: 520 } } }}
                    onChange={(id) => void loadCloneSchemasFor(id, 'source', false, true)}
                    options={cloneSourceDsOptions}
                    filterOption={filterDsOption}
                    optionRender={renderDsOption}
                    notFoundContent={renderDsNotFound('source')}
                  />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="sourceSchema"
                  label="来源模式 (Schema)"
                  tooltip="可选择或手动输入新批次的来源 Schema"
                >
                  <AutoComplete
                    allowClear
                    options={cloneSrcSchemas.map((s) => ({ value: s }))}
                    filterOption={(inputValue, option) =>
                      String(option?.value || '')
                        .toUpperCase()
                        .includes(inputValue.trim().toUpperCase())
                    }
                    notFoundContent={cloneSrcSchemaLoading ? <Spin size="small" /> : undefined}
                    onOpenChange={(open) => {
                      const dsId = cloneForm.getFieldValue('sourceDsId');
                      if (open && dsId && cloneSrcSchemas.length === 0 && !cloneSrcSchemaLoading) {
                        void loadCloneSchemasFor(dsId, 'source', true, false);
                      }
                    }}
                  >
                    <Input
                      className="mono"
                      placeholder={cloneSrcSchemaLoading ? '正在获取 Schema 列表...' : '选择或手动输入'}
                      suffix={cloneSrcSchemaLoading ? <Spin size="small" /> : undefined}
                    />
                  </AutoComplete>
                </Form.Item>
              </Col>
            </Row>

            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="targetDsId"
                  label="目标库（可选替换）"
                  tooltip="默认沿用原批次目标库，也可切换为其他「目标库」或「通用库」"
                  rules={[
                    { required: true, message: '请选择合规的目标库' },
                    {
                      validator: (_, value?: string) => {
                        if (!value) return Promise.resolve();
                        const ds = dsMap.get(value);
                        if (!ds) {
                          if (!metaLoaded) return Promise.resolve();
                          return Promise.reject(new Error('当前目标库已被删除，请重新选择有效的「目标库」或「通用库」'));
                        }
                        const role = normalizeDsRole(ds.role);
                        if (role !== 'TARGET' && role !== 'BOTH') {
                          return Promise.reject(
                            new Error(`「${ds.name}」用途为「${DS_ROLE_META[role].label}」，不可作为目标库，请更换为「目标库」或「通用库」`)
                          );
                        }
                        return Promise.resolve();
                      },
                    },
                  ]}
                  style={{ marginBottom: 0 }}
                >
                  <Select
                    showSearch
                    placeholder="沿用原目标库"
                    popupMatchSelectWidth={false}
                    styles={{ popup: { root: { minWidth: 360, maxWidth: 520 } } }}
                    onChange={(id) => void loadCloneSchemasFor(id, 'target', false, true)}
                    options={cloneTargetDsOptions}
                    filterOption={filterDsOption}
                    optionRender={renderDsOption}
                    notFoundContent={renderDsNotFound('target')}
                  />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="targetSchema"
                  label="目标模式 (Schema)"
                  tooltip="可选择或手动输入新批次的目标 Schema"
                  style={{ marginBottom: 0 }}
                >
                  <AutoComplete
                    allowClear
                    options={cloneTgtSchemas.map((s) => ({ value: s }))}
                    filterOption={(inputValue, option) =>
                      String(option?.value || '')
                        .toUpperCase()
                        .includes(inputValue.trim().toUpperCase())
                    }
                    notFoundContent={cloneTgtSchemaLoading ? <Spin size="small" /> : undefined}
                    onOpenChange={(open) => {
                      const dsId = cloneForm.getFieldValue('targetDsId');
                      if (open && dsId && cloneTgtSchemas.length === 0 && !cloneTgtSchemaLoading) {
                        void loadCloneSchemasFor(dsId, 'target', true, false);
                      }
                    }}
                  >
                    <Input
                      className="mono"
                      placeholder={cloneTgtSchemaLoading ? '正在获取 Schema 列表...' : '选择或手动输入'}
                      suffix={cloneTgtSchemaLoading ? <Spin size="small" /> : undefined}
                    />
                  </AutoComplete>
                </Form.Item>
              </Col>
            </Row>

            {(watchedCloneSourceDsId || watchedCloneTargetDsId) && (
              <div
                className="readonly-field-box"
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: 8,
                  flexWrap: 'wrap',
                  padding: '8px 12px',
                  marginTop: 12,
                  fontSize: 'var(--fs-xs)',
                }}
              >
                <span style={{ color: 'var(--text-muted)', fontWeight: 500 }}>目标链路预览</span>
                <StatusPill
                  tone={cloneSrcCompat.status === 'deleted' || cloneSrcCompat.status === 'mismatch' ? 'red' : 'neutral'}
                  mono
                >
                  {watchedCloneSourceDsId
                    ? `${formatPreviewDsName(watchedCloneSourceDsId)} · ${watchedCloneSourceSchema || '沿用原 Schema'}`
                    : '沿用原来源库'}
                </StatusPill>
                <ArrowRight size={13} color="var(--text-subtle)" />
                <StatusPill
                  tone={cloneTgtCompat.status === 'deleted' || cloneTgtCompat.status === 'mismatch' ? 'red' : 'green'}
                  mono
                >
                  {watchedCloneTargetDsId
                    ? `${formatPreviewDsName(watchedCloneTargetDsId)} · ${watchedCloneTargetSchema || '沿用原 Schema'}`
                    : '沿用原目标库'}
                </StatusPill>
              </div>
            )}
          </div>

          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div className="form-section-title">克隆选项</div>
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 12,
              }}
            >
              <div>
                <div style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                  包含已禁用任务
                </div>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                  开启后将同时复制原批次中处于禁用状态的映射任务；关闭则仅克隆已启用的任务
                </div>
              </div>
              <Form.Item name="includeDisabled" valuePropName="checked" style={{ marginBottom: 0, flexShrink: 0 }}>
                <Switch size="small" />
              </Form.Item>
            </div>
          </div>
        </Form>
      </Modal>

      {/* Business Module Create / Edit Modal */}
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

      {/* Move Batch(es) to Business Module Modal */}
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

      {importModalProject && (
        <JobImportModal
          open={Boolean(importModalProject)}
          project={importModalProject}
          existingJobs={importModalJobs}
          onClose={() => {
            setImportModalProject(null);
            setImportModalJobs([]);
          }}
          onImported={() => {
            void refreshProjectsAndStats();
          }}
        />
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
