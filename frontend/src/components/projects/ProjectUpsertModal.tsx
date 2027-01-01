import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  AutoComplete,
  Button,
  Col,
  Form,
  Input,
  InputNumber,
  Modal,
  Row,
  Select,
  Space,
  Spin,
  message,
} from 'antd';
import { AlertTriangle, ArrowRight, Info } from 'lucide-react';
import { api } from '../../api/client';
import type { MigBusinessModule, MigDatasource, MigProject } from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import { getModuleColorMeta } from '../modules/moduleColors';

export interface ProjectUpsertModalProps {
  open: boolean;
  editing: MigProject | null;
  activeModule: MigBusinessModule | null;
  modules: MigBusinessModule[];
  datasources: MigDatasource[];
  metaLoaded: boolean;
  existingProjects: MigProject[];
  onCancel: () => void;
  onSaved: (saved: MigProject, enterWorkspaceAfter: boolean) => void;
}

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

export default function ProjectUpsertModal({
  open,
  editing,
  activeModule,
  modules,
  datasources,
  metaLoaded,
  existingProjects,
  onCancel,
  onSaved,
}: ProjectUpsertModalProps) {
  const [form] = Form.useForm();
  const [saving, setSaving] = useState(false);
  const [inheritedTemplateModName, setInheritedTemplateModName] = useState<string | null>(null);
  const [skippedTemplateDsIssues, setSkippedTemplateDsIssues] = useState<string[]>([]);
  const [srcSchemas, setSrcSchemas] = useState<string[]>([]);
  const [tgtSchemas, setTgtSchemas] = useState<string[]>([]);
  const [srcSchemaLoading, setSrcSchemaLoading] = useState(false);
  const [tgtSchemaLoading, setTgtSchemaLoading] = useState(false);

  const srcSchemaSeqRef = useRef(0);
  const tgtSchemaSeqRef = useRef(0);
  const srcSchemasDsIdRef = useRef<string | null>(null);
  const tgtSchemasDsIdRef = useRef<string | null>(null);
  const lastSuggestedCodeRef = useRef<string>('');
  const lastSuggestedOrderRef = useRef<number | undefined>(undefined);
  const lastInheritedDsRef = useRef<{
    sourceDsId?: string;
    sourceSchema?: string;
    targetDsId?: string;
    targetSchema?: string;
  }>({});

  const watchedSourceDsId = Form.useWatch('sourceDsId', form);
  const watchedSourceSchema = Form.useWatch('sourceSchema', form);
  const watchedTargetDsId = Form.useWatch('targetDsId', form);
  const watchedTargetSchema = Form.useWatch('targetSchema', form);

  const dsMap = useMemo(() => new Map(datasources.map((d) => [d.id, d])), [datasources]);
  const moduleMap = useMemo(() => new Map(modules.map((m) => [String(m.id), m])), [modules]);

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

  const loadSchemasFor = async (
    dsId: string,
    side: 'source' | 'target',
    preserveCurrent = false,
    clearBeforeFetch = !preserveCurrent
  ) => {
    const seqRef = side === 'source' ? srcSchemaSeqRef : tgtSchemaSeqRef;
    const dsIdRef = side === 'source' ? srcSchemasDsIdRef : tgtSchemasDsIdRef;
    const reqSeq = ++seqRef.current;

    if (clearBeforeFetch) {
      dsIdRef.current = null;
      if (side === 'source') setSrcSchemas([]);
      else setTgtSchemas([]);
    }
    if (side === 'source') setSrcSchemaLoading(true);
    else setTgtSchemaLoading(true);

    try {
      const list = await api.listSchemas(dsId);
      if (reqSeq !== seqRef.current) return;
      dsIdRef.current = dsId;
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
    const mod = modId ? moduleMap.get(String(modId)) : undefined;

    const resetInheritedSide = (side: 'source' | 'target') => {
      const prev = lastInheritedDsRef.current;
      if (side === 'source') {
        if (prev.sourceDsId && form.getFieldValue('sourceDsId') === prev.sourceDsId) {
          srcSchemaSeqRef.current += 1;
          srcSchemasDsIdRef.current = null;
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
          tgtSchemasDsIdRef.current = null;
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
      const nextOrder = Math.max((mod.maxSortOrder ?? mod.batchCount ?? 0) + 1, 1);
      if (curOrder === undefined || curOrder === null || curOrder === lastSuggestedOrderRef.current) {
        lastSuggestedOrderRef.current = nextOrder;
        form.setFieldValue('sortOrder', nextOrder);
      }

      if (mod.moduleCode) {
        if (!currentCode || currentCode === lastSuggestedCodeRef.current) {
          const suggested = `${mod.moduleCode}_B${nextOrder}`;
          lastSuggestedCodeRef.current = suggested;
          form.setFieldValue('projectCode', suggested);
        }
      } else if (currentCode && currentCode === lastSuggestedCodeRef.current) {
        lastSuggestedCodeRef.current = '';
        form.setFieldValue('projectCode', undefined);
      }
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
        srcSchemaSeqRef.current += 1;
        srcSchemasDsIdRef.current = null;
        setSrcSchemas([]);
        setSrcSchemaLoading(false);
        form.setFieldValue('sourceDsId', mod.defaultSourceDsId);
        const nextSrcSchema = mod.defaultSourceSchema?.trim() || undefined;
        form.setFieldValue('sourceSchema', nextSrcSchema);
        lastInheritedDsRef.current.sourceDsId = mod.defaultSourceDsId;
        lastInheritedDsRef.current.sourceSchema = nextSrcSchema;
        anyApplied = true;
        if (!nextSrcSchema) {
          void loadSchemasFor(mod.defaultSourceDsId, 'source', false, true);
        }
      } else {
        srcSchemaSeqRef.current += 1;
        srcSchemasDsIdRef.current = null;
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
        tgtSchemaSeqRef.current += 1;
        tgtSchemasDsIdRef.current = null;
        setTgtSchemas([]);
        setTgtSchemaLoading(false);
        form.setFieldValue('targetDsId', mod.defaultTargetDsId);
        const nextTgtSchema = mod.defaultTargetSchema?.trim() || undefined;
        form.setFieldValue('targetSchema', nextTgtSchema);
        lastInheritedDsRef.current.targetDsId = mod.defaultTargetDsId;
        lastInheritedDsRef.current.targetSchema = nextTgtSchema;
        anyApplied = true;
        if (!nextTgtSchema) {
          void loadSchemasFor(mod.defaultTargetDsId, 'target', false, true);
        }
      } else {
        tgtSchemaSeqRef.current += 1;
        tgtSchemasDsIdRef.current = null;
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

  useEffect(() => {
    if (!open) {
      srcSchemaSeqRef.current += 1;
      tgtSchemaSeqRef.current += 1;
      setSrcSchemaLoading(false);
      setTgtSchemaLoading(false);
      return;
    }

    form.resetFields();
    srcSchemaSeqRef.current += 1;
    tgtSchemaSeqRef.current += 1;
    srcSchemasDsIdRef.current = null;
    tgtSchemasDsIdRef.current = null;
    lastSuggestedCodeRef.current = '';
    lastSuggestedOrderRef.current = undefined;
    lastInheritedDsRef.current = {};
    setInheritedTemplateModName(null);
    setSkippedTemplateDsIssues([]);
    setSrcSchemas([]);
    setTgtSchemas([]);
    setSrcSchemaLoading(false);
    setTgtSchemaLoading(false);

    if (editing) {
      form.setFieldsValue({
        ...editing,
        moduleId: editing.moduleId || undefined,
        sortOrder: editing.sortOrder && editing.sortOrder > 0 ? editing.sortOrder : undefined,
      });
    } else if (activeModule) {
      form.setFieldValue('moduleId', activeModule.id);
      applyModuleDefaultsForCreate(activeModule.id);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, editing]);

  const handleClose = () => {
    if (saving) return;
    srcSchemaSeqRef.current += 1;
    tgtSchemaSeqRef.current += 1;
    onCancel();
  };

  const handleModuleChange = (val?: string) => {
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
        const updated = await api.updateProject(editing.id, payload);
        message.success('迁移批次已更新');
        onSaved(updated, false);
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
        onSaved(created, enterWorkspaceAfter);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '保存迁移批次失败');
    } finally {
      setSaving(false);
    }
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

  return (
    <Modal
      title={editing ? '编辑迁移批次' : '新建迁移批次'}
      open={open}
      centered
      destroyOnHidden
      styles={{ body: { maxHeight: 'calc(100vh - 210px)', overflowY: 'auto', paddingRight: 4 } }}
      onCancel={handleClose}
      footer={
        <Space>
          <Button disabled={saving} onClick={handleClose}>
            取消
          </Button>
          {editing ? (
            <Button type="primary" loading={saving} onClick={() => void handleSave(false)}>
              保存修改
            </Button>
          ) : (
            <>
              <Button loading={saving} onClick={() => void handleSave(false)}>
                仅创建
              </Button>
              <Button type="primary" loading={saving} onClick={() => void handleSave(true)}>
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
                  onChange={(val) => handleModuleChange(val)}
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
                      const dup = existingProjects.some(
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
                  onChange={(id) => void loadSchemasFor(id, 'source', false, true)}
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
                  onOpenChange={(isOpen) => {
                    const dsId = form.getFieldValue('sourceDsId');
                    if (
                      isOpen &&
                      dsId &&
                      (!metaLoaded || dsMap.has(dsId)) &&
                      (srcSchemas.length === 0 || srcSchemasDsIdRef.current !== dsId) &&
                      !srcSchemaLoading
                    ) {
                      void loadSchemasFor(dsId, 'source', true, srcSchemasDsIdRef.current !== dsId);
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
                  onChange={(id) => void loadSchemasFor(id, 'target', false, true)}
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
                  onOpenChange={(isOpen) => {
                    const dsId = form.getFieldValue('targetDsId');
                    if (
                      isOpen &&
                      dsId &&
                      (!metaLoaded || dsMap.has(dsId)) &&
                      (tgtSchemas.length === 0 || tgtSchemasDsIdRef.current !== dsId) &&
                      !tgtSchemaLoading
                    ) {
                      void loadSchemasFor(dsId, 'target', true, tgtSchemasDsIdRef.current !== dsId);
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
  );
}
