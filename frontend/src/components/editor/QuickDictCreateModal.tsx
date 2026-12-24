import React, { useEffect, useState } from 'react';
import { Button, Input, Modal, Popconfirm, Space, Table, Tooltip, message } from 'antd';
import { Plus, Sparkles, Trash2 } from 'lucide-react';
import { api } from '../../api/client';
import type { DictGroupVo, MigDictItem } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';

export interface QuickDictSeedItem {
  sourceVal: string;
  targetVal?: string;
  count?: number;
  ratio?: number;
}

interface QuickDictCreateModalProps {
  open: boolean;
  projectId: string;
  defaultDictName?: string;
  defaultRemark?: string;
  seedItems?: QuickDictSeedItem[];
  onCancel: () => void;
  onCreated: (created: DictGroupVo) => void;
}

interface DraftRow {
  key: number;
  sourceVal: string;
  targetVal: string;
  count?: number;
  ratio?: number;
}

export default function QuickDictCreateModal({
  open,
  projectId,
  defaultDictName = '',
  defaultRemark = '',
  seedItems = [],
  onCancel,
  onCreated,
}: QuickDictCreateModalProps) {
  const [dictName, setDictName] = useState('');
  const [dictCode, setDictCode] = useState('');
  const [remark, setRemark] = useState('');
  const [rows, setRows] = useState<DraftRow[]>([]);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (!open) return;
    setDictName(defaultDictName);
    const autoCode = defaultDictName
      .replace(/[^A-Za-z0-9_]/g, '_')
      .replace(/^_+|_+$/g, '')
      .toUpperCase();
    setDictCode(autoCode ? `DICT_${autoCode}` : '');
    setRemark(defaultRemark);
    if (seedItems.length > 0) {
      setRows(
        seedItems.map((s, idx) => ({
          key: idx + 1,
          sourceVal: s.sourceVal,
          targetVal: s.targetVal ?? s.sourceVal,
          count: s.count,
          ratio: s.ratio,
        }))
      );
    } else {
      setRows([
        { key: 1, sourceVal: '', targetVal: '' },
        { key: 2, sourceVal: '', targetVal: '' },
      ]);
    }
  }, [open, defaultDictName, defaultRemark, seedItems]);

  const handleAddRow = () => {
    setRows((prev) => [
      ...prev,
      { key: (prev[prev.length - 1]?.key || 0) + 1, sourceVal: '', targetVal: '' },
    ]);
  };

  const handleSave = async () => {
    const trimmedName = dictName.trim();
    if (!trimmedName) {
      message.warning('请填写字典名称');
      return;
    }
    const validItems: MigDictItem[] = rows
      .filter((r) => r.sourceVal.trim() !== '')
      .map((r, idx) => ({
        sourceVal: r.sourceVal.trim(),
        targetVal: r.targetVal.trim(),
        sortOrder: idx + 1,
      }));
    if (validItems.length === 0) {
      message.warning('请至少填写 1 条源值到目标值的映射');
      return;
    }
    setSaving(true);
    try {
      const created = await api.createDict({
        projectId,
        dictName: trimmedName,
        dictCode: dictCode.trim() || undefined,
        remark: remark.trim() || undefined,
        items: validItems,
      });
      message.success(`已创建字典「${created.dictName}」（${created.items.length} 条码值）并自动绑定当前字段`);
      onCreated(created);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '创建字典失败');
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open={open}
      title={
        <Space size={8}>
          <Sparkles size={15} color="var(--brand-primary)" strokeWidth={2} />
          <span>{seedItems.length > 0 ? '从源表真实枚举一键生成项目字典' : '原地快速新建项目字典'}</span>
        </Space>
      }
      width="min(680px, 94vw)"
      destroyOnClose
      onCancel={onCancel}
      onOk={() => void handleSave()}
      confirmLoading={saving}
      okText="保存字典并绑定当前列"
      cancelText="取消"
    >
      <div className="form-section-group">
        <div className="form-section-title">字典基本信息</div>
        <Space direction="vertical" style={{ width: '100%' }} size={10}>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 12 }}>
            <div>
              <div
                style={{
                  fontSize: 'var(--fs-xs)',
                  lineHeight: '20px',
                  color: 'var(--text-secondary)',
                  marginBottom: 4,
                }}
              >
                字典名称 <span style={{ color: 'var(--status-red)' }}>*</span>
              </div>
              <Input
                size="small"
                value={dictName}
                onChange={(e) => setDictName(e.target.value)}
                placeholder="例如：客户状态码表"
              />
            </div>
            <div>
              <Tooltip title="选填，留空将根据字典名称自动生成编码">
                <div
                  style={{
                    fontSize: 'var(--fs-xs)',
                    lineHeight: '20px',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                    width: 'fit-content',
                  }}
                >
                  字典编码
                </div>
              </Tooltip>
              <Input
                size="small"
                className="mono"
                value={dictCode}
                onChange={(e) => setDictCode(e.target.value)}
                placeholder="选填，留空自动生成（如 DICT_CUST_STATUS）"
              />
            </div>
          </div>

          <div>
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                lineHeight: '20px',
                color: 'var(--text-secondary)',
                marginBottom: 4,
              }}
            >
              备注说明
            </div>
            <Input
              size="small"
              value={remark}
              onChange={(e) => setRemark(e.target.value)}
              placeholder="选填，记录该字典适用字段或业务含义"
            />
          </div>
        </Space>
      </div>

      <div className="form-section-group" style={{ marginBottom: 0 }}>
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 8 }}>
          <div className="form-section-title" style={{ marginBottom: 0 }}>
            <span>码值映射明细</span>
            <StatusPill tone="neutral" mono>
              {rows.length} 项
            </StatusPill>
          </div>
          <Button size="small" icon={<Plus size={12} strokeWidth={2} />} onClick={handleAddRow}>
            新增码值行
          </Button>
        </div>
        <Table
          size="small"
          rowKey="key"
          pagination={false}
          scroll={{ y: 260 }}
          dataSource={rows}
          columns={[
            {
              title: '老库源值',
              width: '40%',
              render: (_: unknown, row: DraftRow) => (
                <Input
                  size="small"
                  className="mono"
                  value={row.sourceVal}
                  placeholder="老库原码值"
                  onChange={(e) =>
                    setRows((prev) =>
                      prev.map((r) => (r.key === row.key ? { ...r, sourceVal: e.target.value } : r))
                    )
                  }
                />
              ),
            },
            ...(seedItems.length > 0
              ? [
                  {
                    title: '抽样占比',
                    width: 96,
                    render: (_: unknown, row: DraftRow) =>
                      row.count !== undefined ? (
                        <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                          {row.count} ({Math.round((row.ratio || 0) * 100)}%)
                        </span>
                      ) : (
                        <span style={{ color: 'var(--text-subtle)' }}>—</span>
                      ),
                  },
                ]
              : []),
            {
              title: '新库目标值',
              width: '40%',
              render: (_: unknown, row: DraftRow) => (
                <Input
                  size="small"
                  className="mono"
                  value={row.targetVal}
                  placeholder="填写目标新码值"
                  onChange={(e) =>
                    setRows((prev) =>
                      prev.map((r) => (r.key === row.key ? { ...r, targetVal: e.target.value } : r))
                    )
                  }
                />
              ),
            },
            {
              title: '',
              width: 40,
              align: 'center',
              render: (_: unknown, row: DraftRow) => (
                <Popconfirm
                  title={`确认删除字典项「${row.sourceVal || row.targetVal || '该行'}」？`}
                  okText="确认删除"
                  cancelText="取消"
                  okButtonProps={{ danger: true }}
                  placement="topRight"
                  onConfirm={() => setRows((prev) => prev.filter((r) => r.key !== row.key))}
                >
                  <Tooltip title="删除字典项" placement="bottom">
                    <Button
                      size="small"
                      type="text"
                      danger
                      aria-label="删除字典项"
                      icon={<Trash2 size={12} strokeWidth={1.8} />}
                    />
                  </Tooltip>
                </Popconfirm>
              ),
            },
          ]}
        />
      </div>
    </Modal>
  );
}
