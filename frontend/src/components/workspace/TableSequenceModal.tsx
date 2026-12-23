import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Alert,
  Button,
  Col,
  Drawer,
  Empty,
  Input,
  Radio,
  Row,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import { AlertTriangle, CheckCircle2, Copy, Hash, Play, RefreshCw, Save, Sparkles } from 'lucide-react';
import { api } from '../../api/client';
import type {
  ColumnMeta,
  MigProject,
  TableSequenceConfig,
  TableSequenceEntry,
  TableSequencePreviewRes,
  TableSummary,
} from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import { copyTextToClipboard } from '../../utils/clipboard';

interface Props {
  open: boolean;
  project: MigProject | null;
  onClose: () => void;
  onSaved?: (config: TableSequenceConfig, entries: TableSequenceEntry[]) => void;
}

const DEFAULT_CONFIG: TableSequenceConfig = {
  enabled: false,
  schema: '',
  tableName: '',
  codeColumn: '',
  valueColumn: '',
  valueMode: 'LAST_USED',
  autoSync: true,
};

function guessColumn(columns: ColumnMeta[], patterns: RegExp[], excludeName?: string): string | undefined {
  const ex = (excludeName || '').toLowerCase();
  for (const pat of patterns) {
    const hit = columns.find((c) => c.name.toLowerCase() !== ex && pat.test(c.name));
    if (hit) return hit.name;
  }
  return undefined;
}

export default function TableSequenceModal({ open, project, onClose, onSaved }: Props) {
  const [config, setConfig] = useState<TableSequenceConfig>(DEFAULT_CONFIG);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);

  const [targetTables, setTargetTables] = useState<TableSummary[]>([]);
  const [tablesLoading, setTablesLoading] = useState(false);
  const [tableColumns, setTableColumns] = useState<ColumnMeta[]>([]);
  const [columnsLoading, setColumnsLoading] = useState(false);

  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewRes, setPreviewRes] = useState<TableSequencePreviewRes | null>(null);
  const [previewStale, setPreviewStale] = useState(false);
  const [codeFilter, setCodeFilter] = useState('');

  const resolvedSchema = useMemo(
    () => (config.schema?.trim() || project?.targetSchema || ''),
    [config.schema, project?.targetSchema]
  );

  const loadTargetTables = useCallback(
    async (schemaName: string, forceRefresh = false) => {
      if (!project?.targetDsId) return;
      setTablesLoading(true);
      try {
        const list = await api.listTables(project.targetDsId, schemaName || project.targetSchema, forceRefresh);
        setTargetTables(list || []);
      } catch {
        setTargetTables([]);
      } finally {
        setTablesLoading(false);
      }
    },
    [project?.targetDsId, project?.targetSchema]
  );

  const loadColumnsForTable = useCallback(
    async (schemaName: string, tableName: string, autoFillEmpty: boolean) => {
      if (!project?.targetDsId || !tableName.trim()) {
        setTableColumns([]);
        return;
      }
      setColumnsLoading(true);
      try {
        const meta = await api.inspectTable(project.targetDsId, tableName.trim(), schemaName || project.targetSchema);
        const cols = meta?.columns || [];
        setTableColumns(cols);
        if (autoFillEmpty && cols.length > 0) {
          setConfig((prev) => {
            if ((prev.tableName || '').trim() !== tableName.trim()) {
              return prev;
            }
            let nextCode = prev.codeColumn || '';
            let nextVal = prev.valueColumn || '';
            if (!nextCode) {
              nextCode =
                guessColumn(cols, [
                  /^(seq_?)?(code|key|name|type|biz_?code|table_?name)$/i,
                  /(code|key|name)/i,
                ]) || '';
            }
            if (!nextVal) {
              nextVal =
                guessColumn(
                  cols,
                  [
                    /^(cur|curr|current|next|last|seq|max)_?(val|value|num|no|id|seq)$/i,
                    /(val|value|num|no|seq|curr|next)/i,
                  ],
                  nextCode
                ) || '';
            }
            return { ...prev, codeColumn: nextCode, valueColumn: nextVal };
          });
        }
      } catch {
        setTableColumns([]);
      } finally {
        setColumnsLoading(false);
      }
    },
    [project?.targetDsId, project?.targetSchema]
  );

  const runPreview = useCallback(
    async (draft: TableSequenceConfig, silent = false) => {
      if (!project?.id) return null;
      if (!draft.tableName?.trim() || !draft.codeColumn?.trim() || !draft.valueColumn?.trim()) {
        if (!silent) message.warning('请先选择序列表、序列编码列与当前值列');
        return null;
      }
      setPreviewLoading(true);
      try {
        const res = await api.previewTableSequence(project.id, draft);
        setPreviewRes(res);
        setPreviewStale(false);
        if (!silent) {
          if (res.valid) {
            if ((res.invalidRowCount ?? 0) > 0) {
              message.warning(
                res.message?.includes('跳过')
                  ? res.message
                  : `${res.message}（已跳过 ${res.invalidRowCount} 行非整数记录）`
              );
            } else {
              message.success(res.message);
            }
          } else {
            message.error(res.message || '序列表预览失败');
          }
        }
        return res;
      } catch (e: unknown) {
        const msg = e instanceof Error ? e.message : '预览序列表失败';
        setPreviewRes({
          valid: false,
          message: msg,
          totalCount: 0,
          truncated: false,
          entries: [],
        });
        setPreviewStale(false);
        if (!silent) message.error(msg);
        return null;
      } finally {
        setPreviewLoading(false);
      }
    },
    [project?.id]
  );

  useEffect(() => {
    if (!open || !project?.id) return;
    let cancelled = false;
    setLoading(true);
    setConfig(DEFAULT_CONFIG);
    setTargetTables([]);
    setTableColumns([]);
    setPreviewRes(null);
    setPreviewStale(false);
    setCodeFilter('');

    api
      .getTableSequenceConfig(project.id)
      .then(async (cfg) => {
        if (cancelled) return;
        const normalized: TableSequenceConfig = {
          ...DEFAULT_CONFIG,
          ...cfg,
          valueMode: cfg?.valueMode === 'NEXT_VALUE' ? 'NEXT_VALUE' : 'LAST_USED',
          autoSync: cfg?.autoSync !== false,
        };
        setConfig(normalized);
        const effSchema = normalized.schema?.trim() || project.targetSchema;
        void loadTargetTables(effSchema, false);
        if (normalized.tableName?.trim()) {
          void loadColumnsForTable(effSchema, normalized.tableName.trim(), false);
          if (normalized.codeColumn?.trim() && normalized.valueColumn?.trim()) {
            void runPreview(normalized, true);
          }
        } else {
          setTableColumns([]);
        }
      })
      .catch((e: unknown) => {
        if (!cancelled) {
          message.error(e instanceof Error ? e.message : '加载业务序列表配置失败');
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });

    return () => {
      cancelled = true;
    };
  }, [open, project?.id, project?.targetSchema, loadTargetTables, loadColumnsForTable, runPreview]);

  const handleTableChange = (tbl: string) => {
    setPreviewRes(null);
    setPreviewStale(true);
    setConfig((prev) => ({
      ...prev,
      enabled: true,
      tableName: tbl || '',
      codeColumn: '',
      valueColumn: '',
    }));
    if (tbl) {
      void loadColumnsForTable(resolvedSchema, tbl, true);
    } else {
      setTableColumns([]);
    }
  };

  const computedEntries = useMemo<TableSequenceEntry[]>(() => {
    const list = previewRes?.entries || [];
    return list.map((item) => ({
      ...item,
      nextPreview:
        config.valueMode === 'NEXT_VALUE'
          ? (item.currentValue ?? 1)
          : (item.currentValue ?? 0) + 1,
    }));
  }, [previewRes?.entries, config.valueMode]);

  const handleSave = async () => {
    if (!project?.id) return;
    if (config.enabled) {
      if (!config.tableName?.trim()) {
        message.warning('启用后请选择新库序列表');
        return;
      }
      if (!config.codeColumn?.trim()) {
        message.warning('启用后请选择序列编码列');
        return;
      }
      if (!config.valueColumn?.trim()) {
        message.warning('启用后请选择当前值列');
        return;
      }
    }
    setSaving(true);
    try {
      const saved = await api.saveTableSequenceConfig(project.id, config);
      setConfig(saved);
      let entries: TableSequenceEntry[] = [];
      if (saved.enabled && saved.tableName && saved.codeColumn && saved.valueColumn) {
        if (!previewStale && previewRes?.valid) {
          entries = computedEntries;
        } else {
          const res = await runPreview(saved, true);
          if (res?.valid) {
            entries = (res.entries || []).map((item) => ({
              ...item,
              nextPreview:
                saved.valueMode === 'NEXT_VALUE'
                  ? (item.currentValue ?? 1)
                  : (item.currentValue ?? 0) + 1,
            }));
          }
        }
      }
      message.success(saved.enabled ? '业务序列表配置已保存，可在任意映射公式中使用 tableSeq(...)' : '已关闭业务序列表配置');
      onSaved?.(saved, entries);
      onClose();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '保存业务序列表配置失败');
    } finally {
      setSaving(false);
    }
  };

  const filteredEntries = useMemo(() => {
    const q = codeFilter.trim().toLowerCase();
    if (!q) return computedEntries;
    return computedEntries.filter((item) => item.code.toLowerCase().includes(q));
  }, [computedEntries, codeFilter]);

  const handleCopyExpr = async (expr: string) => {
    const ok = await copyTextToClipboard(expr);
    if (ok) {
      message.success(`已复制公式：${expr}`);
    } else {
      message.warning('复制失败，请手工选中复制');
    }
  };

  return (
    <Drawer
      title={
        <Space size={8}>
          <Hash size={16} strokeWidth={2} color="var(--brand-primary)" />
          <span>业务序列表配置</span>
          <StatusPill tone={config.enabled ? 'green' : 'neutral'} dot={config.enabled}>
            {config.enabled ? '已启用' : '未启用'}
          </StatusPill>
        </Space>
      }
      open={open}
      onClose={onClose}
      width={780}
      destroyOnClose={false}
      extra={
        <Space size={8}>
          <Button onClick={onClose}>取消</Button>
          <Button
            type="primary"
            icon={<Save size={14} strokeWidth={1.9} />}
            loading={saving}
            onClick={handleSave}
          >
            保存配置
          </Button>
        </Space>
      }
    >
      <Spin spinning={loading}>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <Alert
            type="info"
            showIcon
            icon={<Sparkles size={15} strokeWidth={1.9} />}
            message="一次登记，全项目复用：主键前后拼接 + 迁完自动回写序列表"
            description={
              <div style={{ fontSize: 'var(--fs-xs)', lineHeight: 1.65 }}>
                在下方选定新库公共序列表后，任意映射任务的主键或 <span className="code-inline">$ctx</span> 表达式只需写{' '}
                <span className="code-inline">concat(&apos;ORD_&apos;, tableSeq(&apos;BIZ_ORDER&apos;, 8), &apos;_CN&apos;)</span>
                ：启动时仅查 1 次基准值、内存无锁高速递增（不跳号、多线程安全），任务落库完成后自动将最新序号回写到新库序列表；Dry-Run 试跑只读不回写。
              </div>
            }
          />

          <div className="form-section-group">
            <div className="form-section-title">1. 基础开关与目标序列表</div>
            <Row gutter={[16, 12]} align="middle" style={{ marginBottom: 12 }}>
              <Col span={12}>
                <Space size={10}>
                  <Switch
                    checked={config.enabled}
                    onChange={(v) => setConfig((prev) => ({ ...prev, enabled: v }))}
                  />
                  <span style={{ fontWeight: 550, color: 'var(--text-primary)' }}>
                    启用项目业务序列表（<span className="mono">tableSeq</span>）
                  </span>
                </Space>
              </Col>
              <Col span={12}>
                <Space size={10}>
                  <Switch
                    checked={config.autoSync}
                    disabled={!config.enabled}
                    onChange={(v) => setConfig((prev) => ({ ...prev, autoSync: v }))}
                  />
                  <Tooltip title="开启后，任务所有分片成功落库时自动执行单调 UPDATE 将最新值写回新库序列表；Dry-Run 试跑绝不回写">
                    <span style={{ color: 'var(--text-secondary)' }}>迁移成功后自动回写序列表</span>
                  </Tooltip>
                </Space>
              </Col>
            </Row>

            <Row gutter={16}>
              <Col span={8}>
                <div
                  style={{
                    height: 22,
                    display: 'flex',
                    alignItems: 'center',
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  目标 Schema（默认项目目标库）
                </div>
                <Input
                  className="mono"
                  placeholder={project?.targetSchema || '默认目标 Schema'}
                  value={config.schema || ''}
                  onChange={(e) => {
                    const nextSchema = e.target.value;
                    setConfig((prev) => ({ ...prev, schema: nextSchema }));
                    setPreviewRes(null);
                    setPreviewStale(true);
                  }}
                  onBlur={() => void loadTargetTables(config.schema?.trim() || project?.targetSchema || '', false)}
                />
              </Col>
              <Col span={16}>
                <div
                  style={{
                    height: 22,
                    display: 'flex',
                    justifyContent: 'space-between',
                    alignItems: 'center',
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  <span>新库序列表名 *</span>
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, height: 20, lineHeight: '20px', fontSize: 'var(--fs-xs)' }}
                    icon={<RefreshCw size={11} />}
                    loading={tablesLoading}
                    onClick={() => void loadTargetTables(resolvedSchema, true)}
                  >
                    刷新表清单
                  </Button>
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  loading={tablesLoading}
                  placeholder="选择目标库中的公共序列表（如 SYS_SEQ_TABLE）"
                  value={config.tableName || undefined}
                  onChange={(v) => handleTableChange(v || '')}
                  optionFilterProp="label"
                  options={targetTables.map((t) => ({
                    value: t.tableName,
                    label: t.comment ? `${t.tableName} (${t.comment})` : t.tableName,
                  }))}
                />
              </Col>
            </Row>

            <Row gutter={16} style={{ marginTop: 12 }}>
              <Col span={12}>
                <div
                  style={{
                    height: 22,
                    display: 'flex',
                    alignItems: 'center',
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  序列编码列（区分不同表的 Code 列）*
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  loading={columnsLoading}
                  placeholder="选择编码列（如 SEQ_CODE）"
                  value={config.codeColumn || undefined}
                  onChange={(v) => {
                    setConfig((prev) => ({ ...prev, codeColumn: v || '' }));
                    setPreviewRes(null);
                    setPreviewStale(true);
                  }}
                  optionFilterProp="label"
                  options={tableColumns.map((c) => ({
                    value: c.name,
                    label: c.comment ? `${c.name} (${c.comment})` : `${c.name} [${c.nativeType || c.canonicalType}]`,
                  }))}
                />
              </Col>
              <Col span={12}>
                <div
                  style={{
                    height: 22,
                    display: 'flex',
                    alignItems: 'center',
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  当前值列（数字序号列，迁完自动 +N 回写）*
                </div>
                <Select
                  showSearch
                  allowClear
                  style={{ width: '100%' }}
                  loading={columnsLoading}
                  placeholder="选择数值列（如 CUR_VAL）"
                  value={config.valueColumn || undefined}
                  onChange={(v) => {
                    setConfig((prev) => ({ ...prev, valueColumn: v || '' }));
                    setPreviewRes(null);
                    setPreviewStale(true);
                  }}
                  optionFilterProp="label"
                  options={tableColumns.map((c) => ({
                    value: c.name,
                    label: c.comment ? `${c.name} (${c.comment})` : `${c.name} [${c.nativeType || c.canonicalType}]`,
                  }))}
                />
              </Col>
            </Row>

            <div style={{ marginTop: 14 }}>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', marginBottom: 6 }}>
                表内当前值语义
              </div>
              <Radio.Group
                value={config.valueMode}
                onChange={(e) => setConfig((prev) => ({ ...prev, valueMode: e.target.value }))}
              >
                <Space direction="vertical" size={4}>
                  <Radio value="LAST_USED">
                    <span>
                      <strong>已用最大值</strong>（默认：如当前为 <span className="mono">1000</span>，首条取{' '}
                      <span className="mono">1001</span>，迁入 50 条后回写 <span className="mono">1050</span>）
                    </span>
                  </Radio>
                  <Radio value="NEXT_VALUE">
                    <span>
                      <strong>下一个待发值</strong>（如当前为 <span className="mono">1001</span>，首条直接取{' '}
                      <span className="mono">1001</span>，迁入 50 条后回写 <span className="mono">1051</span>）
                    </span>
                  </Radio>
                </Space>
              </Radio.Group>
            </div>
          </div>

          <div className="form-section-group">
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                marginBottom: 10,
              }}
            >
              <div className="form-section-title" style={{ marginBottom: 0 }}>
                2. 实时连接校验与可用序列编码预览
              </div>
              <Space size={8}>
                <Input
                  size="small"
                  allowClear
                  placeholder="筛选序列编码..."
                  style={{ width: 170 }}
                  value={codeFilter}
                  onChange={(e) => setCodeFilter(e.target.value)}
                />
                <Button
                  size="small"
                  icon={<Play size={12} strokeWidth={2} />}
                  loading={previewLoading}
                  onClick={() => void runPreview(config, false)}
                >
                  测试并预览序列表
                </Button>
              </Space>
            </div>

            {previewStale && !previewRes && (
              <Alert
                type="warning"
                showIcon
                icon={<AlertTriangle size={14} />}
                message="序列表或字段配置已变更，请点击右上角「测试并预览序列表」重新校验连接"
                style={{ marginBottom: 10 }}
              />
            )}

            {previewRes && (
              <Alert
                type={
                  !previewRes.valid
                    ? 'error'
                    : (previewRes.invalidRowCount ?? 0) > 0
                      ? 'warning'
                      : 'success'
                }
                showIcon
                icon={
                  !previewRes.valid
                    ? undefined
                    : (previewRes.invalidRowCount ?? 0) > 0
                      ? <AlertTriangle size={14} />
                      : <CheckCircle2 size={14} />
                }
                message={previewRes.message}
                description={
                  previewRes.valid && (previewRes.invalidRowCount ?? 0) > 0 ? (
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      检测到 <span className="mono">{previewRes.invalidRowCount}</span> 行当前值不是有效整数，已自动跳过；请核对「当前值列」是否选对或清理异常行。
                    </span>
                  ) : undefined
                }
                style={{ marginBottom: 10 }}
              />
            )}

            {filteredEntries.length > 0 ? (
              <Table<TableSequenceEntry>
                size="small"
                rowKey="code"
                dataSource={filteredEntries}
                pagination={{ pageSize: 8, showSizeChanger: false, showTotal: (t) => `共 ${t} 个编码` }}
                columns={[
                  {
                    title: '序列编码 (Code)',
                    dataIndex: 'code',
                    width: 210,
                    render: (v: string) => <span className="mono" style={{ fontWeight: 600 }}>{v}</span>,
                  },
                  {
                    title: '当前值',
                    dataIndex: 'currentValue',
                    width: 110,
                    align: 'right',
                    render: (v: number) => <span className="mono">{v}</span>,
                  },
                  {
                    title: '首条预计发号',
                    dataIndex: 'nextPreview',
                    width: 120,
                    align: 'right',
                    render: (v: number) => (
                      <StatusPill tone="blue" mono>
                        {v}
                      </StatusPill>
                    ),
                  },
                  {
                    title: '一键复制公式',
                    key: 'copy',
                    align: 'right',
                    render: (_: unknown, r: TableSequenceEntry) => (
                      <Space size={4}>
                        <Tooltip title={`复制 tableSeq('${r.code}', 8)`}>
                          <Button
                            size="small"
                            icon={<Copy size={11} />}
                            onClick={() => void handleCopyExpr(`tableSeq('${r.code}', 8)`)}
                          >
                            8位补零
                          </Button>
                        </Tooltip>
                        <Tooltip title={`复制 concat('PREFIX_', tableSeq('${r.code}', 8), '_SUFFIX')`}>
                          <Button
                            size="small"
                            type="dashed"
                            icon={<Copy size={11} />}
                            onClick={() =>
                              void handleCopyExpr(`concat('PREFIX_', tableSeq('${r.code}', 8), '_SUFFIX')`)
                            }
                          >
                            前后拼接模板
                          </Button>
                        </Tooltip>
                      </Space>
                    ),
                  },
                ]}
              />
            ) : (
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description={
                  previewRes
                    ? '未匹配到序列编码'
                    : '选好序列表与字段后，点击右上角「测试并预览序列表」查看目标库现有序列编码'
                }
              />
            )}
          </div>
        </div>
      </Spin>
    </Drawer>
  );
}
