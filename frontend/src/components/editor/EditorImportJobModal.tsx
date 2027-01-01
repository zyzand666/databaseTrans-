import React from 'react';
import { Alert, Col, Modal, Row, Select, Space, Switch } from 'antd';
import { ArrowRight, Upload as UploadIcon } from 'lucide-react';
import { StatusPill } from '../ui/GeistUI';
import type { ParsedJobBundle } from '../../utils/jobPortability';

export interface EditorImportJobModalProps {
  open: boolean;
  bundle: ParsedJobBundle;
  fileName: string;
  jobIndex: number;
  onChangeJobIndex: (idx: number) => void;
  rewriteSchema: boolean;
  onChangeRewriteSchema: (checked: boolean) => void;
  importDicts: boolean;
  onChangeImportDicts: (checked: boolean) => void;
  applying: boolean;
  sourceSchema?: string;
  targetSchema?: string;
  onCancel: () => void;
  onOk: () => void;
}

export default function EditorImportJobModal({
  open,
  bundle,
  fileName,
  jobIndex,
  onChangeJobIndex,
  rewriteSchema,
  onChangeRewriteSchema,
  importDicts,
  onChangeImportDicts,
  applying,
  sourceSchema,
  targetSchema,
  onCancel,
  onOk,
}: EditorImportJobModalProps) {
  const picked = bundle.jobs[jobIndex] || bundle.jobs[0];

  return (
    <Modal
      open={open}
      onCancel={onCancel}
      onOk={onOk}
      confirmLoading={applying}
      okText="套用到当前编辑画布"
      cancelText="取消"
      width={580}
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <UploadIcon size={16} strokeWidth={1.9} />
          <span>导入任务 JSON 套用到当前任务</span>
        </div>
      }
    >
      <Space direction="vertical" size={14} style={{ width: '100%' }}>
        <Alert
          type="info"
          showIcon
          style={{ borderRadius: 8, fontSize: 'var(--fs-xs)' }}
          message="套用后会替换当前画布的源表、目标表与字段映射规则（保留当前任务编码与名称），支持 Ctrl+Z 撤销，需点击「保存版本」才会正式落库。"
        />
        <div
          className="form-section-group"
          style={{
            padding: '12px 14px',
            marginBottom: 0,
            fontSize: 'var(--fs-xs)',
          }}
        >
          <div className="form-section-title">导入文件与目标任务选择</div>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
            <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
              {fileName}
            </span>
            <StatusPill tone="blue" mono>
              含 {bundle.jobs.length} 条任务
            </StatusPill>
          </div>
          {bundle.jobs.length > 1 && (
            <div style={{ marginTop: 10 }}>
              <div style={{ color: 'var(--text-muted)', marginBottom: 4 }}>
                选择要套用的具体映射任务：
              </div>
              <Select
                size="small"
                showSearch
                style={{ width: '100%' }}
                value={jobIndex}
                onChange={onChangeJobIndex}
                optionFilterProp="label"
                options={bundle.jobs.map((j, idx) => ({
                  value: idx,
                  label: `${j.jobName}${j.jobCode ? ` (${j.jobCode})` : ''} · ${j.sourceLabel || '-'} → ${j.targetLabels.join(', ') || '-'}`,
                }))}
              />
            </div>
          )}
          {picked && (
            <div style={{ marginTop: 10, display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
              <StatusPill tone="neutral" mono>
                {picked.sourceLabel || '-'}
              </StatusPill>
              <ArrowRight size={12} color="var(--text-subtle)" />
              <StatusPill tone="green" mono>
                {picked.targetLabels.join(', ') || '-'}
              </StatusPill>
              <span className="mono" style={{ color: 'var(--text-muted)' }}>
                共 {picked.fieldCount} 条字段映射
              </span>
            </div>
          )}
        </div>

        <div className="form-section-group" style={{ padding: '12px 14px', marginBottom: 0 }}>
          <div className="form-section-title">批次 Schema 与字典适配</div>
          <Row gutter={16}>
            <Col span={13}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <Switch
                  size="small"
                  checked={rewriteSchema}
                  onChange={onChangeRewriteSchema}
                />
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
                  自动适配当前批次 Schema（<span className="mono">{sourceSchema}</span> →{' '}
                  <span className="mono">{targetSchema}</span>）
                </span>
              </div>
            </Col>
            <Col span={11}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <Switch
                  size="small"
                  disabled={bundle.dicts.length === 0}
                  checked={importDicts && bundle.dicts.length > 0}
                  onChange={onChangeImportDicts}
                />
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
                  {bundle.dicts.length > 0
                    ? `补齐缺失关联字典 (${bundle.dicts.length})`
                    : '文件无附带字典'}
                </span>
              </div>
            </Col>
          </Row>
        </div>
      </Space>
    </Modal>
  );
}
