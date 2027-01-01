import React, { useEffect, useState } from 'react';
import { Button, Col, Form, Input, Modal, Popconfirm, Row, Space, Tooltip, message } from 'antd';
import { Check, RotateCcw } from 'lucide-react';
import { api } from '../api/client';
import type { BrandBadgeTone, SystemBranding } from '../types/migrator';

export const BRAND_TONE_OPTIONS: Array<{
  value: BrandBadgeTone;
  label: string;
  color: string;
  shadow: string;
}> = [
  { value: 'indigo', label: '靛蓝（推荐默认）', color: '#4f46e5', shadow: '0 2px 6px rgba(79, 70, 229, 0.28)' },
  { value: 'zinc', label: '深灰', color: '#18181b', shadow: '0 2px 6px rgba(15, 23, 42, 0.22)' },
  { value: 'blue', label: '蓝', color: '#2563eb', shadow: '0 2px 6px rgba(37, 99, 235, 0.24)' },
  { value: 'green', label: '绿', color: '#10b981', shadow: '0 2px 6px rgba(16, 185, 129, 0.24)' },
  { value: 'amber', label: '琥珀', color: '#f59e0b', shadow: '0 2px 6px rgba(245, 158, 11, 0.24)' },
  { value: 'red', label: '红', color: '#ef4444', shadow: '0 2px 6px rgba(239, 68, 68, 0.24)' },
  { value: 'purple', label: '紫', color: '#7c3aed', shadow: '0 2px 6px rgba(124, 58, 237, 0.24)' },
];

export function resolveBrandToneColor(tone?: string): string {
  const found = BRAND_TONE_OPTIONS.find((item) => item.value === tone);
  return found ? found.color : '#4f46e5';
}

export function resolveBrandToneShadow(tone?: string): string {
  const found = BRAND_TONE_OPTIONS.find((item) => item.value === tone);
  return found ? found.shadow : '0 2px 6px rgba(79, 70, 229, 0.28)';
}

export function resolveLogoMarkFontSize(mark: string): number {
  const len = Array.from(mark || '').length;
  const hasCjk = /[\u4e00-\u9fff]/.test(mark || '');
  if (hasCjk) {
    if (len >= 3) return 9;
    if (len === 2) return 11;
    return 13;
  }
  return len >= 3 ? 10 : 12;
}

interface Props {
  open: boolean;
  branding: SystemBranding;
  onClose: () => void;
  onSaved: (branding: SystemBranding) => void;
}

export default function SystemBrandingModal({ open, branding, onClose, onSaved }: Props) {
  const [form] = Form.useForm<{
    projectName: string;
    logoMark: string;
    badgeTone: BrandBadgeTone;
  }>();
  const [saving, setSaving] = useState(false);
  const [resetting, setResetting] = useState(false);

  const watchedProjectName = Form.useWatch('projectName', form) ?? '';
  const watchedLogoMark = Form.useWatch('logoMark', form) ?? '';
  const watchedBadgeTone = (Form.useWatch('badgeTone', form) || 'indigo') as BrandBadgeTone;

  useEffect(() => {
    if (open) {
      form.setFieldsValue({
        projectName: branding.projectName || '',
        logoMark: branding.logoMark || '',
        badgeTone: branding.badgeTone || 'indigo',
      });
    }
  }, [open, branding, form]);

  const previewTitle = watchedProjectName.trim() || 'DB Migrator';
  const previewSub = '异构数据库可视化迁移平台';
  const previewMark = watchedLogoMark.trim() || 'DM';
  const previewColor = resolveBrandToneColor(watchedBadgeTone);
  const previewShadow = resolveBrandToneShadow(watchedBadgeTone);

  const handleSave = async () => {
    try {
      const values = await form.validateFields();
      setSaving(true);
      const updated = await api.updateSystemBranding({
        projectName: values.projectName?.trim() || '',
        subtitle: '',
        logoMark: values.logoMark?.trim() || '',
        badgeTone: values.badgeTone || 'indigo',
      });
      message.success('项目显示名称已更新并持久化保存');
      onSaved(updated);
      onClose();
    } catch (e: unknown) {
      if (e && typeof e === 'object' && 'errorFields' in e) {
        return;
      }
      message.error(e instanceof Error ? e.message : '保存项目显示名称失败');
    } finally {
      setSaving(false);
    }
  };

  const handleReset = async () => {
    setResetting(true);
    try {
      const reset = await api.resetSystemBranding();
      message.success('已恢复默认显示名称');
      onSaved(reset);
      onClose();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '恢复默认失败');
    } finally {
      setResetting(false);
    }
  };

  return (
    <Modal
      open={open}
      title="自定义左上角项目名称"
      width={540}
      centered
      destroyOnHidden={false}
      onCancel={onClose}
      footer={
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <div>
            {branding.customized && (
              <Popconfirm
                title="恢复默认名称？"
                description="将清空当前实例的自定义项目名称与徽标配置。"
                okText="恢复默认"
                cancelText="取消"
                onConfirm={handleReset}
              >
                <Button icon={<RotateCcw size={13} strokeWidth={1.8} />} loading={resetting}>
                  恢复默认
                </Button>
              </Popconfirm>
            )}
          </div>
          <Space size={8}>
            <Button onClick={onClose}>取消</Button>
            <Button type="primary" loading={saving} onClick={handleSave}>
              保存配置
            </Button>
          </Space>
        </div>
      }
    >
      <div
        style={{
          marginBottom: 16,
          padding: '12px 14px',
          borderRadius: 8,
          background: 'var(--bg-canvas)',
          border: '1px solid var(--border-default)',
        }}
      >
        <div
          style={{
            fontSize: 'var(--fs-2xs)',
            color: 'var(--text-muted)',
            marginBottom: 8,
            display: 'flex',
            justifyContent: 'space-between',
          }}
        >
          <span>实时预览（同步生效于左上角、顶部面包屑与浏览器标签页）</span>
        </div>
        <div
          style={{
            display: 'inline-flex',
            alignItems: 'center',
            gap: 10,
            padding: '8px 14px',
            borderRadius: 8,
            background: 'var(--bg-surface)',
            border: '1px solid var(--border-default)',
            maxWidth: '100%',
            minWidth: 230,
          }}
        >
          <span
            className="geist-logo-mark"
            style={{
              background: previewColor,
              boxShadow: previewShadow,
              fontSize: resolveLogoMarkFontSize(previewMark),
            }}
          >
            {previewMark}
          </span>
          <div style={{ minWidth: 0 }}>
            <div className="geist-logo-title">{previewTitle}</div>
            <div className="geist-logo-sub">{previewSub}</div>
          </div>
        </div>
      </div>

      <Form form={form} layout="vertical" requiredMark={false}>
        <Row gutter={16}>
          <Col span={24}>
            <Form.Item
              name="projectName"
              label="项目显示名称"
              tooltip="显示在左侧栏左上角主标题、顶部面包屑与浏览器标签页标题，留空默认显示 DB Migrator"
              rules={[{ max: 40, message: '最多输入 40 个字符' }]}
            >
              <Input
                allowClear
                maxLength={40}
                placeholder="例如：中开财司迁移，淮矿迁移（留空默认 DB Migrator）"
                onPressEnter={handleSave}
              />
            </Form.Item>
          </Col>
        </Row>

        <Row gutter={16}>
          <Col span={10}>
            <Form.Item
              name="logoMark"
              label="徽标简称"
              tooltip="显示在左上角方块图标及浏览器标签页图标内，建议 1~2 个汉字或 2~3 个字母"
              rules={[{ max: 3, message: '最多输入 3 个字符' }]}
            >
              <Input allowClear maxLength={3} placeholder="默认 DM" onPressEnter={handleSave} />
            </Form.Item>
          </Col>
          <Col span={14}>
            <Form.Item
              name="badgeTone"
              label="徽标强调色"
              tooltip="为不同项目或环境选择辨识色，便于同时打开多个迁移平台时一眼区分"
            >
              <BrandTonePicker />
            </Form.Item>
          </Col>
        </Row>
      </Form>
    </Modal>
  );
}

function BrandTonePicker({
  value = 'indigo',
  onChange,
}: {
  value?: BrandBadgeTone;
  onChange?: (val: BrandBadgeTone) => void;
}) {
  return (
    <div style={{ display: 'flex', alignItems: 'center', gap: 8, minHeight: 'var(--ctrl-h)' }}>
      {BRAND_TONE_OPTIONS.map((opt) => {
        const active = value === opt.value;
        return (
          <Tooltip key={opt.value} title={opt.label}>
            <button
              type="button"
              aria-label={opt.label}
              aria-pressed={active}
              onClick={() => onChange?.(opt.value)}
              style={{
                width: 28,
                height: 28,
                borderRadius: 7,
                background: opt.color,
                border: active ? '2px solid var(--text-primary)' : '1px solid rgba(0, 0, 0, 0.08)',
                boxShadow: active ? '0 0 0 2px #ffffff inset' : 'none',
                display: 'inline-flex',
                alignItems: 'center',
                justifyContent: 'center',
                cursor: 'pointer',
                padding: 0,
                transition: 'transform 0.12s ease, box-shadow 0.12s ease',
              }}
            >
              {active && <Check size={13} strokeWidth={2.5} color="#ffffff" />}
            </button>
          </Tooltip>
        );
      })}
    </div>
  );
}
