import React, { useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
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
  Modal,
  Popconfirm,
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
import type { MenuProps } from 'antd';
import {
  AlertCircle,
  AlertTriangle,
  ArrowRight,
  Check,
  Copy,
  Database,
  Download,
  FlaskConical,
  FolderKanban,
  GitBranch,
  Info,
  LayoutGrid,
  List,
  MoreHorizontal,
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
import type { DeletedProjectVo, MigDatasource, MigMappingJob, MigProject, SystemInfo } from '../types/migrator';
import { KpiCard, PageHeader, StatusPill, type PillTone } from '../components/ui/GeistUI';
import JobImportModal from '../components/workspace/JobImportModal';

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

export default function ProjectsPage({ onInitDemo, demoLoading }: Props) {
  const navigate = useNavigate();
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
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<MigProject | null>(null);
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [renameDraft, setRenameDraft] = useState('');
  const [renamingSaving, setRenamingSaving] = useState(false);
  const [recycleOpen, setRecycleOpen] = useState(false);
  const [deletedProjects, setDeletedProjects] = useState<DeletedProjectVo[]>([]);
  const [recycleLoading, setRecycleLoading] = useState(false);
  const [restoringProjectId, setRestoringProjectId] = useState<string | null>(null);
  const [purgingProjectId, setPurgingProjectId] = useState<string | null>(null);
  const [clearingRecycleBin, setClearingRecycleBin] = useState(false);
  const [recycleKeyword, setRecycleKeyword] = useState('');
  const keywordDebounceInitRef = useRef(true);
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

  const loadProjectsPage = async (
    nextPage = page,
    nextSize = pageSize,
    nextKw = keyword,
    nextStatusGroup = statusFilter
  ) => {
    setLoading(true);
    try {
      const res = await api.pageProjects({
        keyword: nextKw.trim() || undefined,
        statusGroup: nextStatusGroup !== 'ALL' ? nextStatusGroup : undefined,
        page: nextPage,
        pageSize: nextSize,
      });
      setProjects(res.records);
      setProjectTotal(res.total);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载迁移批次失败');
    } finally {
      setLoading(false);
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

  const refreshProjectsAndStats = async () => {
    await Promise.all([
      loadProjectsPage(page, pageSize, keyword, statusFilter),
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
    await Promise.all([loadProjectsPage(page, pageSize, keyword, statusFilter), loadMeta(true)]);
  };

  useEffect(() => {
    loadMeta(false);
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
    loadProjectsPage(page, pageSize, keyword, statusFilter);
  }, [page, pageSize, keyword, statusFilter]);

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
      } else if (list.length > 0) {
        form.setFieldValue(side === 'source' ? 'sourceSchema' : 'targetSchema', list[0]);
      }
    } catch {
      if (reqSeq !== seqRef.current) return;
      // Allow manual typing via AutoComplete if DB is temporarily unreachable
      if (!preserveCurrent) {
        const ds = dsMap.get(dsId);
        if (ds?.defaultSchema) {
          form.setFieldValue(side === 'source' ? 'sourceSchema' : 'targetSchema', ds.defaultSchema);
        }
      }
    } finally {
      if (reqSeq === seqRef.current) {
        if (side === 'source') setSrcSchemaLoading(false);
        else setTgtSchemaLoading(false);
      }
    }
  };

  const openCreate = () => {
    form.resetFields();
    srcSchemaSeqRef.current += 1;
    tgtSchemaSeqRef.current += 1;
    setEditing(null);
    setSrcSchemas([]);
    setTgtSchemas([]);
    setSrcSchemaLoading(false);
    setTgtSchemaLoading(false);
    setModalOpen(true);
  };

  const openEdit = (p: MigProject) => {
    form.resetFields();
    srcSchemaSeqRef.current += 1;
    tgtSchemaSeqRef.current += 1;
    setEditing(p);
    setSrcSchemas([]);
    setTgtSchemas([]);
    setSrcSchemaLoading(false);
    setTgtSchemaLoading(false);
    form.setFieldsValue(p);
    if (p.sourceDsId && (!metaLoaded || dsMap.has(p.sourceDsId))) {
      void loadSchemasFor(p.sourceDsId, 'source', true, true);
    }
    if (p.targetDsId && (!metaLoaded || dsMap.has(p.targetDsId))) {
      void loadSchemasFor(p.targetDsId, 'target', true, true);
    }
    setModalOpen(true);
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
      setProjects((prev) => prev.map((item) => (item.id === p.id ? { ...item, name: updated.name, updatedAt: updated.updatedAt } : item)));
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
      if (editing) {
        await api.updateProject(editing.id, vals);
        message.success('迁移批次已更新');
        setModalOpen(false);
        refreshProjectsAndStats();
      } else {
        const created = await api.createProject(vals);
        message.success('迁移批次已创建');
        setModalOpen(false);
        refreshProjectsAndStats();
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
        sourceDsId: vals.sourceDsId || undefined,
        targetDsId: vals.targetDsId || undefined,
        sourceSchema: vals.sourceSchema?.trim() || undefined,
        targetSchema: vals.targetSchema?.trim() || undefined,
        includeDisabled: Boolean(vals.includeDisabled),
      });
      message.success(`已克隆迁移批次「${created.name}」`);
      setCloneSource(null);
      refreshProjectsAndStats();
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
        refreshSystemInfoOnly();
      } else {
        refreshProjectsAndStats();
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
      content: '移入回收站后该批次将从列表中隐藏，但其名下的映射任务、历史版本快照与执行记录均会完整保留，可随时在「回收站」一键恢复。',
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
    try {
      window.localStorage.setItem('dbm.projects.viewMode', next);
    } catch {
      // ignore storage errors
    }
  };

  return (
    <div>
      <PageHeader
        title="迁移批次管理"
        subtitle="按业务阶段或机构分批管理本项目的跨库数据迁移，每个批次可独立配置表映射、执行顺序、试运行与异常核对"
        extra={
          <>
            <Button
              icon={<Trash2 size={14} strokeWidth={1.8} />}
              onClick={() => {
                setRecycleOpen(true);
                void loadDeletedProjects(false);
              }}
            >
              回收站{deletedProjects.length > 0 ? ` (${deletedProjects.length})` : ''}
            </Button>
            <Button
              icon={<RefreshCw size={14} strokeWidth={1.8} />}
              onClick={loadAll}
            >
              刷新
            </Button>
            <Button
              type="primary"
              icon={<Plus size={14} strokeWidth={2} />}
              onClick={openCreate}
            >
              新建迁移批次
            </Button>
          </>
        }
      />

      <div className="geist-kpi-grid">
        <KpiCard
          label="迁移批次"
          value={(sysInfo?.projectCount ?? projectTotal).toLocaleString()}
          sub="支持模板导出与跨环境复用"
          icon={<FolderKanban size={15} strokeWidth={1.75} />}
        />
        <KpiCard
          label="已配置数据库"
          value={(sysInfo?.datasourceCount ?? datasources.length).toLocaleString()}
          sub={`内置支持 ${sysInfo?.dialectCount ?? 0} 类常见数据库`}
          icon={<Database size={15} strokeWidth={1.75} />}
        />
        <KpiCard
          label="数据迁移任务"
          value={(sysInfo?.jobCount ?? 0).toLocaleString()}
          sub="支持单表迁移、多表合并、一表拆分及条件筛选"
          icon={<GitBranch size={15} strokeWidth={1.75} />}
        />
        <KpiCard
          label="累计执行记录"
          value={(sysInfo?.batchCount ?? 0).toLocaleString()}
          sub="支持中断后继续迁移与异常数据单独留存"
          icon={<Play size={15} strokeWidth={1.75} />}
        />
      </div>

      {projectTotal === 0 && !keyword.trim() && statusFilter === 'ALL' && !loading ? (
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
            您可以先在「数据库连接管理」中配置真实 Oracle / openGauss / 达梦 DM8 连接，或者点击下方按钮一键生成体验示例，直接上手体验合表拆表、进度监控与异常记录在线修改。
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
              icon={<Plus size={15} strokeWidth={1.8} />}
              onClick={openCreate}
            >
              手动新建批次
            </Button>
          </Space>
        </div>
      ) : (
        <Card
          styles={{ body: { padding: 0 } }}
          title={
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <span>全部迁移批次</span>
              <StatusPill tone="neutral" mono>
                {projectTotal.toLocaleString()}
              </StatusPill>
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
                style={{ width: 220 }}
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
          {viewMode === 'cards' ? (
            <Spin spinning={loading}>
              {projects.length === 0 ? (
                <div style={{ padding: '44px 20px', textAlign: 'center', color: 'var(--text-muted)', fontSize: 'var(--fs-sm)' }}>
                  当前筛选条件下暂无匹配批次
                </div>
              ) : (
                <div className="project-card-grid">
                  {projects.map((r) => {
                    const s = dsMap.get(r.sourceDsId);
                    const t = dsMap.get(r.targetDsId);
                    const srcLabel = `${s ? `${s.name} [${s.dbType}]` : `DS#${r.sourceDsId}`} · ${r.sourceSchema}`;
                    const tgtLabel = `${t ? `${t.name} [${t.dbType}]` : `DS#${r.targetDsId}`} · ${r.targetSchema}`;
                    const meta = PROJECT_STATUS_META[(r.status || '').toUpperCase()] || {
                      label: r.status || '未知',
                      tone: 'neutral' as PillTone,
                    };
                    return (
                      <div key={r.id} className="project-card">
                        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 10 }}>
                          <div style={{ minWidth: 0, flex: 1 }}>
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
                              <div style={{ display: 'inline-flex', alignItems: 'center', gap: 6, maxWidth: '100%' }}>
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
                              <div className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)', marginTop: 2 }}>
                                {r.projectCode}
                              </div>
                            )}
                          </div>
                          <StatusPill tone={meta.tone} dot pulse={meta.pulse}>
                            {meta.label}
                          </StatusPill>
                        </div>

                        <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                          <Tooltip title={srcLabel}>
                            <StatusPill tone="neutral" mono style={{ maxWidth: '100%', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                              {srcLabel}
                            </StatusPill>
                          </Tooltip>
                          <ArrowRight size={13} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                          <Tooltip title={tgtLabel}>
                            <StatusPill tone="green" mono style={{ maxWidth: '100%', overflow: 'hidden', textOverflow: 'ellipsis' }}>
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
            rowKey="id"
            loading={loading}
            scroll={{ x: 1120 }}
            dataSource={projects}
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
            columns={[
              {
                title: '批次名称',
                dataIndex: 'name',
                width: 380,
                render: (v: string, r: MigProject) => {
                  const workspaceUrl = `/projects/${r.id}/workspace`;
                  return (
                    <div style={{ minWidth: 0 }}>
                      {renamingId === r.id ? (
                        <div style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                          <Input
                            size="small"
                            autoFocus
                            style={{ flex: 1, minWidth: 200 }}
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
                        <div style={{ display: 'inline-flex', alignItems: 'center', gap: 6, maxWidth: '100%' }}>
                          <a
                            href={workspaceUrl}
                            onClick={(e) => {
                              if (!e.metaKey && !e.ctrlKey && !e.shiftKey && e.button === 0) {
                                e.preventDefault();
                                navigate(workspaceUrl);
                              }
                            }}
                            style={{
                              fontWeight: 600,
                              fontSize: 'var(--fs-base)',
                              color: 'var(--text-primary)',
                              wordBreak: 'break-word',
                            }}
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
                        </div>
                      )}
                      {r.projectCode && (
                        <div
                          className="mono"
                          style={{
                            marginTop: 2,
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-subtle)',
                          }}
                        >
                          {r.projectCode}
                        </div>
                      )}
                      {r.remark && (
                        <div
                          style={{
                            marginTop: 4,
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
                    </div>
                  );
                },
              },
              {
                title: '迁移链路 (源库 → 目标库)',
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
                width: 100,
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
                width: 158,
                fixed: 'right',
                align: 'right',
                render: (_: unknown, r: MigProject) => (
                  <Space size={6}>
                    <Button
                      type="primary"
                      size="small"
                      onClick={() => navigate(`/projects/${r.id}/workspace`)}
                    >
                      进入工作台
                    </Button>
                    <Dropdown menu={buildRowMoreMenu(r)} trigger={['click']} placement="bottomRight">
                      <Button
                        size="small"
                        aria-label="更多批次操作"
                        loading={exportingId === r.id || importLoadingId === r.id}
                        icon={<MoreHorizontal size={14} strokeWidth={1.9} />}
                      />
                    </Dropdown>
                  </Space>
                ),
              },
            ]}
          />
          )}
        </Card>
      )}

      <Modal
        title={editing ? '编辑迁移批次' : '新建迁移批次'}
        open={modalOpen}
        destroyOnHidden
        onCancel={() => setModalOpen(false)}
        footer={
          <Space>
            <Button onClick={() => setModalOpen(false)}>取消</Button>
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
        width={640}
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
            <div className="form-section-title">批次基本信息</div>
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
              <Input placeholder="如 第一批-核心基础档案（Oracle 迁达梦 DM8，不可重名）" />
            </Form.Item>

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
                        loadSchemasFor(dsId, 'source', true, false);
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
                        loadSchemasFor(dsId, 'target', true, false);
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
      <Modal
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Copy size={16} strokeWidth={1.9} />
            <span>克隆迁移批次</span>
          </div>
        }
        open={Boolean(cloneSource)}
        destroyOnHidden
        width={640}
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
            <div className="form-section-title">新批次基本信息</div>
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
                  style={{ marginBottom: 0 }}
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
                  style={{ marginBottom: 0 }}
                >
                  <Input className="mono" placeholder="如 BATCH_02_COPY" />
                </Form.Item>
              </Col>
            </Row>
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

      <Drawer
        open={recycleOpen}
        destroyOnHidden
        onClose={() => setRecycleOpen(false)}
        width={780}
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
            <Popconfirm
              title="确认清空回收站？"
              description={`将永久物理删除回收站内全部 ${deletedProjects.length} 个已软删批次及其历史配置与执行记录，操作不可恢复！`}
              okText="确认清空"
              cancelText="取消"
              okButtonProps={{ danger: true }}
              disabled={deletedProjects.length === 0 || recycleLoading}
              onConfirm={() => void handleClearRecycleBin()}
            >
              <Button
                size="small"
                danger
                icon={<Trash2 size={13} strokeWidth={1.8} />}
                loading={clearingRecycleBin}
                disabled={deletedProjects.length === 0 || recycleLoading}
              >
                清空回收站
              </Button>
            </Popconfirm>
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
    </div>
  );
}
