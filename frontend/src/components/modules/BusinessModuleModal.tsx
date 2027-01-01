import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, AutoComplete, Col, Form, Input, Modal, Row, Select, Spin, Tooltip, message } from 'antd';
import { AlertTriangle, ArrowRight, Check, Layers } from 'lucide-react';
import { api } from '../../api/client';
import type { MigBusinessModule, MigDatasource, ModuleColorTone } from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import { MODULE_COLOR_PALETTE, getModuleColorMeta } from './moduleColors';

export interface BusinessModuleModalProps {
  open: boolean;
  editingModule: MigBusinessModule | null;
  datasources: MigDatasource[];
  onCancel: () => void;
  onSaved: (saved: MigBusinessModule) => void;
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

interface ColorTonePickerProps {
  value?: string;
  onChange?: (val: ModuleColorTone) => void;
}

function ColorTonePicker({ value, onChange }: ColorTonePickerProps) {
  const activeKey = getModuleColorMeta(value).key;
  return (
    <div
      style={{
        display: 'flex',
        alignItems: 'center',
        gap: 10,
        minHeight: 'var(--ctrl-h)',
        padding: '0 2px',
      }}
    >
      {MODULE_COLOR_PALETTE.map((item) => {
        const selected = item.key === activeKey;
        return (
          <Tooltip key={item.key} title={item.label}>
            <button
              type="button"
              aria-label={`模块标识色：${item.label}`}
              aria-pressed={selected}
              onClick={() => onChange?.(item.key)}
              style={{
                width: 26,
                height: 26,
                borderRadius: '999px',
                border: selected ? `2px solid ${item.hex}` : '2px solid transparent',
                background: item.hex,
                display: 'inline-flex',
                alignItems: 'center',
                justifyContent: 'center',
                cursor: 'pointer',
                padding: 0,
                outline: 'none',
                boxShadow: selected
                  ? `0 0 0 2px var(--bg-surface), 0 0 0 4px ${item.hex}44`
                  : 'inset 0 0 0 1px rgba(15, 23, 42, 0.08)',
                transition: 'transform 0.14s ease, box-shadow 0.14s ease',
                transform: selected ? 'scale(1.06)' : 'scale(1)',
              }}
            >
              {selected && <Check size={14} strokeWidth={2.6} color="#ffffff" />}
            </button>
          </Tooltip>
        );
      })}
    </div>
  );
}

interface ModuleFormValues {
  name: string;
  moduleCode?: string;
  owner?: string;
  colorTone?: ModuleColorTone;
  remark?: string;
  defaultSourceDsId?: string | null;
  defaultSourceSchema?: string | null;
  defaultTargetDsId?: string | null;
  defaultTargetSchema?: string | null;
}

export default function BusinessModuleModal({
  open,
  editingModule,
  datasources,
  onCancel,
  onSaved,
}: BusinessModuleModalProps) {
  const [form] = Form.useForm<ModuleFormValues>();
  const [saving, setSaving] = useState(false);
  const [srcSchemas, setSrcSchemas] = useState<string[]>([]);
  const [tgtSchemas, setTgtSchemas] = useState<string[]>([]);
  const [srcSchemaLoading, setSrcSchemaLoading] = useState(false);
  const [tgtSchemaLoading, setTgtSchemaLoading] = useState(false);
  const srcSchemaSeqRef = useRef(0);
  const tgtSchemaSeqRef = useRef(0);

  const watchedSourceDsId = Form.useWatch('defaultSourceDsId', form);
  const watchedSourceSchema = Form.useWatch('defaultSourceSchema', form);
  const watchedTargetDsId = Form.useWatch('defaultTargetDsId', form);
  const watchedTargetSchema = Form.useWatch('defaultTargetSchema', form);
  const watchedColorTone = Form.useWatch('colorTone', form);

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

  const buildDsOptions = (side: 'source' | 'target', preservedId?: string | null): DsSelectOption[] => {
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
    if (preservedId && !opts.some((o) => o.value === preservedId)) {
      const existing = dsMap.get(preservedId);
      if (existing) {
        const role = normalizeDsRole(existing.role);
        opts.unshift({
          value: existing.id,
          label: `${existing.name} (${existing.dbType})`,
          searchText: `${existing.name} ${existing.dbType}`.toLowerCase(),
          name: existing.name,
          dbType: existing.dbType,
          role,
          roleMismatch: true,
          disabled: true,
        });
      } else {
        opts.unshift({
          value: preservedId,
          label: `已删除数据源 (#${preservedId})`,
          searchText: preservedId.toLowerCase(),
          name: `已删除数据源 (#${preservedId})`,
          dbType: '',
          role: 'BOTH',
          deleted: true,
          disabled: true,
        });
      }
    }
    return opts;
  };

  const sourceDsOptions = useMemo(
    () => buildDsOptions('source', editingModule?.defaultSourceDsId),
    [sourceDatasources, dsMap, editingModule?.defaultSourceDsId]
  );

  const targetDsOptions = useMemo(
    () => buildDsOptions('target', editingModule?.defaultTargetDsId),
    [targetDatasources, dsMap, editingModule?.defaultTargetDsId]
  );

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
      const fieldName = side === 'source' ? 'defaultSourceSchema' : 'defaultTargetSchema';
      if (trimmedDef) {
        const matched =
          list.find((s) => s === trimmedDef) ||
          list.find((s) => s.toLowerCase() === trimmedDef.toLowerCase()) ||
          trimmedDef;
        form.setFieldValue(fieldName, matched);
      } else if (list.length > 0) {
        form.setFieldValue(fieldName, list[0]);
      } else {
        form.setFieldValue(fieldName, undefined);
      }
    } catch {
      if (reqSeq !== seqRef.current) return;
      if (!preserveCurrent) {
        const ds = dsMap.get(dsId);
        const fieldName = side === 'source' ? 'defaultSourceSchema' : 'defaultTargetSchema';
        form.setFieldValue(fieldName, ds?.defaultSchema || undefined);
      }
    } finally {
      if (reqSeq === seqRef.current) {
        if (side === 'source') setSrcSchemaLoading(false);
        else setTgtSchemaLoading(false);
      }
    }
  };

  useEffect(() => {
    if (!open) {
      srcSchemaSeqRef.current += 1;
      tgtSchemaSeqRef.current += 1;
      setSrcSchemaLoading(false);
      setTgtSchemaLoading(false);
      return;
    }
    srcSchemaSeqRef.current += 1;
    tgtSchemaSeqRef.current += 1;
    setSrcSchemas([]);
    setTgtSchemas([]);
    setSrcSchemaLoading(false);
    setTgtSchemaLoading(false);

    if (editingModule) {
      form.setFieldsValue({
        name: editingModule.name,
        moduleCode: editingModule.moduleCode || '',
        owner: editingModule.owner || '',
        colorTone: getModuleColorMeta(editingModule.colorTone).key,
        remark: editingModule.remark || '',
        defaultSourceDsId: editingModule.defaultSourceDsId || undefined,
        defaultSourceSchema: editingModule.defaultSourceSchema || undefined,
        defaultTargetDsId: editingModule.defaultTargetDsId || undefined,
        defaultTargetSchema: editingModule.defaultTargetSchema || undefined,
      });
      if (
        editingModule.defaultSourceDsId &&
        !editingModule.defaultSourceSchema?.trim() &&
        dsMap.has(editingModule.defaultSourceDsId)
      ) {
        void loadSchemasFor(editingModule.defaultSourceDsId, 'source', true, true);
      }
      if (
        editingModule.defaultTargetDsId &&
        !editingModule.defaultTargetSchema?.trim() &&
        dsMap.has(editingModule.defaultTargetDsId)
      ) {
        void loadSchemasFor(editingModule.defaultTargetDsId, 'target', true, true);
      }
    } else {
      form.resetFields();
      form.setFieldsValue({ colorTone: 'indigo' });
    }
  }, [open, editingModule]);

  const handleSourceDsChange = (dsId?: string) => {
    if (!dsId) {
      srcSchemaSeqRef.current += 1;
      setSrcSchemas([]);
      setSrcSchemaLoading(false);
      form.setFieldValue('defaultSourceSchema', undefined);
      return;
    }
    void loadSchemasFor(dsId, 'source', false, true);
  };

  const handleTargetDsChange = (dsId?: string) => {
    if (!dsId) {
      tgtSchemaSeqRef.current += 1;
      setTgtSchemas([]);
      setTgtSchemaLoading(false);
      form.setFieldValue('defaultTargetSchema', undefined);
      return;
    }
    void loadSchemasFor(dsId, 'target', false, true);
  };

  const handleSubmit = async () => {
    try {
      const values = await form.validateFields();
      setSaving(true);
      const trimmedCode = (values.moduleCode || '').trim().toUpperCase();
      const payload: Partial<MigBusinessModule> = {
        name: values.name.trim(),
        moduleCode: trimmedCode || undefined,
        owner: (values.owner || '').trim(),
        colorTone: getModuleColorMeta(values.colorTone).key,
        remark: (values.remark || '').trim(),
        defaultSourceDsId: values.defaultSourceDsId || null,
        defaultSourceSchema: (values.defaultSourceSchema || '').trim() || null,
        defaultTargetDsId: values.defaultTargetDsId || null,
        defaultTargetSchema: (values.defaultTargetSchema || '').trim() || null,
      };
      const saved = editingModule
        ? await api.updateModule(editingModule.id, payload)
        : await api.createModule(payload);
      message.success(editingModule ? '业务模块已更新' : '业务模块已创建');
      onSaved(saved);
    } catch (e: unknown) {
      if (e && typeof e === 'object' && 'errorFields' in e) {
        return;
      }
      message.error(e instanceof Error ? e.message : '保存业务模块失败');
    } finally {
      setSaving(false);
    }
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

  const filterDsOption = (input: string, option?: DsSelectOption) =>
    String(option?.searchText || '').includes(input.trim().toLowerCase());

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

  const formatDsLabel = (dsId?: string | null) => {
    if (!dsId) return '';
    const ds = dsMap.get(dsId);
    return ds ? ds.name : `已删除数据源 (#${dsId})`;
  };

  const activeColor = getModuleColorMeta(watchedColorTone);

  const checkDsCompatIssue = (dsId: string | null | undefined, side: 'source' | 'target'): string | null => {
    if (!dsId) return null;
    const ds = dsMap.get(dsId);
    const sideLabel = side === 'source' ? '默认源数据源' : '默认目标数据源';
    if (!ds) {
      return `${sideLabel}（#${dsId}）已被删除`;
    }
    const role = normalizeDsRole(ds.role);
    const ok = side === 'source' ? role === 'SOURCE' || role === 'BOTH' : role === 'TARGET' || role === 'BOTH';
    if (!ok) {
      return `${sideLabel}「${ds.name}」用途已变更为「${DS_ROLE_META[role].label}」`;
    }
    return null;
  };

  const dsCompatIssues = [
    checkDsCompatIssue(watchedSourceDsId, 'source'),
    checkDsCompatIssue(watchedTargetDsId, 'target'),
  ].filter((x): x is string => Boolean(x));

  return (
    <Modal
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <span
            style={{
              width: 24,
              height: 24,
              borderRadius: 6,
              background: activeColor.soft,
              border: `1px solid ${activeColor.border}`,
              color: activeColor.hex,
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
            }}
          >
            <Layers size={14} strokeWidth={2} />
          </span>
          <span>{editingModule ? '编辑业务模块' : '新建业务模块'}</span>
        </div>
      }
      open={open}
      centered
      width="min(660px, 94vw)"
      destroyOnHidden
      styles={{ body: { maxHeight: 'calc(100vh - 190px)', overflowY: 'auto', paddingRight: 4 } }}
      okText={editingModule ? '保存修改' : '创建模块'}
      cancelText="取消"
      confirmLoading={saving}
      onOk={() => void handleSubmit()}
      onCancel={() => {
        if (!saving) onCancel();
      }}
    >
      <Form form={form} layout="vertical" style={{ marginTop: 12 }}>
        <div className="form-section-group">
          <div className="form-section-title">基础信息</div>
          <Row gutter={16}>
            <Col span={12}>
              <Form.Item
                name="name"
                label="业务模块名称"
                rules={[{ required: true, whitespace: true, message: '请输入业务模块名称' }]}
              >
                <Input placeholder="如 核心信贷业务、财务核算条线" maxLength={100} />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item
                name="moduleCode"
                label="模块编码"
                tooltip="选填，留空将自动生成唯一模块编码；保存时自动转为大写"
              >
                <Input
                  className="mono"
                  placeholder="留空自动生成，如 MOD_CREDIT"
                  maxLength={60}
                />
              </Form.Item>
            </Col>
          </Row>

          <Row gutter={16}>
            <Col span={12}>
              <Form.Item name="owner" label="责任人 / 条线团队">
                <Input placeholder="如 张三 / 核心信贷研发组" maxLength={100} />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="colorTone" label="模块标识色" initialValue="indigo">
                <ColorTonePicker />
              </Form.Item>
            </Col>
          </Row>

          <Form.Item name="remark" label="模块说明" style={{ marginBottom: 0 }}>
            <Input.TextArea
              rows={2}
              placeholder="补充该业务模块的迁移范围、割接窗口或协调注意事项"
              maxLength={480}
            />
          </Form.Item>
        </div>

        <div className="form-section-group" style={{ marginBottom: 0 }}>
          <div className="form-section-title">默认源 / 目标数据源模板（可选）</div>
          <div
            style={{
              fontSize: 'var(--fs-xs)',
              color: 'var(--text-muted)',
              marginBottom: 12,
              marginTop: -4,
            }}
          >
            配置后，在此模块下新建迁移批次时将自动预填默认数据源与 Schema，减少重复选择。
          </div>

          {dsCompatIssues.length > 0 && (
            <Alert
              type="warning"
              showIcon
              icon={<AlertTriangle size={14} strokeWidth={2} style={{ marginTop: 2 }} />}
              style={{ marginBottom: 12, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
              message={`当前配置的${dsCompatIssues.join('；')}。请在保存前清空或重新选择合规的数据源。`}
            />
          )}

          <Row gutter={16}>
            <Col span={12}>
              <Form.Item
                name="defaultSourceDsId"
                label="默认源数据源"
                tooltip="仅筛选用途为「来源库」或「通用库」的连接"
              >
                <Select
                  showSearch
                  allowClear
                  placeholder="可选，不限制默认源库"
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 480 } } }}
                  options={sourceDsOptions}
                  filterOption={filterDsOption}
                  optionRender={renderDsOption}
                  notFoundContent={renderDsNotFound('source')}
                  onChange={handleSourceDsChange}
                />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item
                name="defaultSourceSchema"
                label="默认源 Schema"
                tooltip="选择数据源后自动拉取列表并预填默认 Schema，也支持手动输入"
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
                    const dsId = form.getFieldValue('defaultSourceDsId');
                    if (isOpen && dsId && dsMap.has(dsId) && srcSchemas.length === 0 && !srcSchemaLoading) {
                      void loadSchemasFor(dsId, 'source', true, false);
                    }
                  }}
                >
                  <Input
                    className="mono"
                    placeholder={srcSchemaLoading ? '正在获取 Schema...' : '选择或手动输入'}
                    suffix={srcSchemaLoading ? <Spin size="small" /> : undefined}
                  />
                </AutoComplete>
              </Form.Item>
            </Col>
          </Row>

          <Row gutter={16}>
            <Col span={12}>
              <Form.Item
                name="defaultTargetDsId"
                label="默认目标数据源"
                tooltip="仅筛选用途为「目标库」或「通用库」的连接"
                style={{ marginBottom: 0 }}
              >
                <Select
                  showSearch
                  allowClear
                  placeholder="可选，不限制默认目标库"
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 480 } } }}
                  options={targetDsOptions}
                  filterOption={filterDsOption}
                  optionRender={renderDsOption}
                  notFoundContent={renderDsNotFound('target')}
                  onChange={handleTargetDsChange}
                />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item
                name="defaultTargetSchema"
                label="默认目标 Schema"
                tooltip="选择数据源后自动拉取列表并预填默认 Schema，也支持手动输入"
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
                    const dsId = form.getFieldValue('defaultTargetDsId');
                    if (isOpen && dsId && dsMap.has(dsId) && tgtSchemas.length === 0 && !tgtSchemaLoading) {
                      void loadSchemasFor(dsId, 'target', true, false);
                    }
                  }}
                >
                  <Input
                    className="mono"
                    placeholder={tgtSchemaLoading ? '正在获取 Schema...' : '选择或手动输入'}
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
                marginTop: 12,
                fontSize: 'var(--fs-xs)',
              }}
            >
              <span style={{ color: 'var(--text-muted)', fontWeight: 500 }}>默认链路模板</span>
              <StatusPill tone="neutral" mono>
                {watchedSourceDsId
                  ? `${formatDsLabel(watchedSourceDsId)}${watchedSourceSchema ? ` · ${watchedSourceSchema}` : ''}`
                  : '未指定源库'}
              </StatusPill>
              <ArrowRight size={13} color="var(--text-subtle)" />
              <StatusPill tone="green" mono>
                {watchedTargetDsId
                  ? `${formatDsLabel(watchedTargetDsId)}${watchedTargetSchema ? ` · ${watchedTargetSchema}` : ''}`
                  : '未指定目标库'}
              </StatusPill>
            </div>
          )}
        </div>
      </Form>
    </Modal>
  );
}
