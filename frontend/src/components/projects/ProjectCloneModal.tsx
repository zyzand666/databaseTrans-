import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  AutoComplete,
  Button,
  Col,
  Form,
  Input,
  Modal,
  Row,
  Select,
  Space,
  Spin,
  Switch,
  message,
} from 'antd';
import { AlertCircle, ArrowRight, Copy, Info } from 'lucide-react';
import { api } from '../../api/client';
import type { MigBusinessModule, MigDatasource, MigProject } from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import { getModuleColorMeta } from '../modules/moduleColors';

export interface ProjectCloneModalProps {
  open: boolean;
  cloneSource: MigProject | null;
  modules: MigBusinessModule[];
  datasources: MigDatasource[];
  metaLoaded: boolean;
  existingProjects: MigProject[];
  onCancel: () => void;
  onCloned: (created: MigProject, enterWorkspaceAfter: boolean) => void;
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

export default function ProjectCloneModal({
  open,
  cloneSource,
  modules,
  datasources,
  metaLoaded,
  existingProjects,
  onCancel,
  onCloned,
}: ProjectCloneModalProps) {
  const [cloneForm] = Form.useForm();
  const [cloning, setCloning] = useState(false);
  const [cloneSrcSchemas, setCloneSrcSchemas] = useState<string[]>([]);
  const [cloneTgtSchemas, setCloneTgtSchemas] = useState<string[]>([]);
  const [cloneSrcSchemaLoading, setCloneSrcSchemaLoading] = useState(false);
  const [cloneTgtSchemaLoading, setCloneTgtSchemaLoading] = useState(false);

  const cloneSrcSeqRef = useRef(0);
  const cloneTgtSeqRef = useRef(0);
  const cloneSrcDsIdRef = useRef<string | null>(null);
  const cloneTgtDsIdRef = useRef<string | null>(null);

  const watchedCloneSourceDsId = Form.useWatch('sourceDsId', cloneForm);
  const watchedCloneSourceSchema = Form.useWatch('sourceSchema', cloneForm);
  const watchedCloneTargetDsId = Form.useWatch('targetDsId', cloneForm);
  const watchedCloneTargetSchema = Form.useWatch('targetSchema', cloneForm);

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

  const loadCloneSchemasFor = async (
    dsId: string,
    side: 'source' | 'target',
    preserveCurrent = false,
    clearBeforeFetch = !preserveCurrent
  ) => {
    const seqRef = side === 'source' ? cloneSrcSeqRef : cloneTgtSeqRef;
    const dsIdRef = side === 'source' ? cloneSrcDsIdRef : cloneTgtDsIdRef;
    const reqSeq = ++seqRef.current;

    if (clearBeforeFetch) {
      dsIdRef.current = null;
      if (side === 'source') setCloneSrcSchemas([]);
      else setCloneTgtSchemas([]);
    }
    if (side === 'source') setCloneSrcSchemaLoading(true);
    else setCloneTgtSchemaLoading(true);

    try {
      const list = await api.listSchemas(dsId);
      if (reqSeq !== seqRef.current) return;
      dsIdRef.current = dsId;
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

  useEffect(() => {
    if (!open || !cloneSource) {
      cloneSrcSeqRef.current += 1;
      cloneTgtSeqRef.current += 1;
      setCloneSrcSchemaLoading(false);
      setCloneTgtSchemaLoading(false);
      return;
    }

    cloneForm.resetFields();
    cloneSrcSeqRef.current += 1;
    cloneTgtSeqRef.current += 1;
    cloneSrcDsIdRef.current = null;
    cloneTgtDsIdRef.current = null;
    setCloneSrcSchemas([]);
    setCloneTgtSchemas([]);
    setCloneSrcSchemaLoading(false);
    setCloneTgtSchemaLoading(false);

    const suffix = Date.now().toString(36).slice(-4).toUpperCase();
    cloneForm.setFieldsValue({
      projectName: `${cloneSource.name} (副本)`,
      projectCode: `${cloneSource.projectCode || 'PROJ'}_COPY_${suffix}`,
      moduleId: cloneSource.moduleId || undefined,
      sourceDsId: cloneSource.sourceDsId,
      sourceSchema: cloneSource.sourceSchema,
      targetDsId: cloneSource.targetDsId,
      targetSchema: cloneSource.targetSchema,
      includeDisabled: true,
    });
    // Do NOT eagerly fetch api.listSchemas on open when source/target Schema already exists;
    // schemas will load on demand when the user expands the dropdown or switches datasource.
    if (
      cloneSource.sourceDsId &&
      !cloneSource.sourceSchema?.trim() &&
      (!metaLoaded || dsMap.has(cloneSource.sourceDsId))
    ) {
      void loadCloneSchemasFor(cloneSource.sourceDsId, 'source', true, true);
    }
    if (
      cloneSource.targetDsId &&
      !cloneSource.targetSchema?.trim() &&
      (!metaLoaded || dsMap.has(cloneSource.targetDsId))
    ) {
      void loadCloneSchemasFor(cloneSource.targetDsId, 'target', true, true);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, cloneSource]);

  const handleClose = () => {
    if (cloning) return;
    cloneSrcSeqRef.current += 1;
    cloneTgtSeqRef.current += 1;
    onCancel();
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
      onCloned(created, enterWorkspaceAfter);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '克隆迁移批次失败');
    } finally {
      setCloning(false);
    }
  };

  const activeCloneSourceDsId = cloneSource
    ? watchedCloneSourceDsId ?? cloneSource.sourceDsId
    : watchedCloneSourceDsId;
  const activeCloneTargetDsId = cloneSource
    ? watchedCloneTargetDsId ?? cloneSource.targetDsId
    : watchedCloneTargetDsId;
  const cloneSrcCompat = checkDsCompat(activeCloneSourceDsId, 'source');
  const cloneTgtCompat = checkDsCompat(activeCloneTargetDsId, 'target');
  const cloneCompatIssues = cloneSource
    ? [
        describeDsCompatIssue(activeCloneSourceDsId, 'source'),
        describeDsCompatIssue(activeCloneTargetDsId, 'target'),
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
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <Copy size={16} strokeWidth={1.9} />
          <span>克隆迁移批次</span>
        </div>
      }
      open={open}
      centered
      destroyOnHidden
      width="min(640px, 94vw)"
      styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
      onCancel={handleClose}
      footer={
        <Space>
          <Button disabled={cloning} onClick={handleClose}>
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
                      const dup = existingProjects.some((p) => p.name.trim().toLowerCase() === trimmed);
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
                        return Promise.reject(
                          new Error('当前来源库已被删除，请重新选择有效的「来源库」或「通用库」')
                        );
                      }
                      const role = normalizeDsRole(ds.role);
                      if (role !== 'SOURCE' && role !== 'BOTH') {
                        return Promise.reject(
                          new Error(
                            `「${ds.name}」用途为「${DS_ROLE_META[role].label}」，不可作为来源库，请更换为「来源库」或「通用库」`
                          )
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
                  onOpenChange={(isOpen) => {
                    const dsId = cloneForm.getFieldValue('sourceDsId');
                    if (
                      isOpen &&
                      dsId &&
                      (!metaLoaded || dsMap.has(dsId)) &&
                      (cloneSrcSchemas.length === 0 || cloneSrcDsIdRef.current !== dsId) &&
                      !cloneSrcSchemaLoading
                    ) {
                      void loadCloneSchemasFor(dsId, 'source', true, cloneSrcDsIdRef.current !== dsId);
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
                        return Promise.reject(
                          new Error('当前目标库已被删除，请重新选择有效的「目标库」或「通用库」')
                        );
                      }
                      const role = normalizeDsRole(ds.role);
                      if (role !== 'TARGET' && role !== 'BOTH') {
                        return Promise.reject(
                          new Error(
                            `「${ds.name}」用途为「${DS_ROLE_META[role].label}」，不可作为目标库，请更换为「目标库」或「通用库」`
                          )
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
                  onOpenChange={(isOpen) => {
                    const dsId = cloneForm.getFieldValue('targetDsId');
                    if (
                      isOpen &&
                      dsId &&
                      (!metaLoaded || dsMap.has(dsId)) &&
                      (cloneTgtSchemas.length === 0 || cloneTgtDsIdRef.current !== dsId) &&
                      !cloneTgtSchemaLoading
                    ) {
                      void loadCloneSchemasFor(dsId, 'target', true, cloneTgtDsIdRef.current !== dsId);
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
  );
}
