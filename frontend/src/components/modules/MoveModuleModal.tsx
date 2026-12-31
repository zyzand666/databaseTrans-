import React, { useEffect, useMemo, useState } from 'react';
import { Form, Modal, Select, message } from 'antd';
import { FolderInput, Inbox } from 'lucide-react';
import { api } from '../../api/client';
import type { MigBusinessModule, MigProject } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import { getModuleColorMeta } from './moduleColors';

const UNGROUPED_SENTINEL = '__UNGROUPED__';

export interface MoveModuleModalProps {
  open: boolean;
  projects: MigProject[];
  modules: MigBusinessModule[];
  onCancel: () => void;
  onMoved: () => void;
}

interface ModuleSelectOption {
  value: string;
  label: string;
  searchText: string;
  isUngrouped?: boolean;
  module?: MigBusinessModule;
  isCurrent?: boolean;
}

export default function MoveModuleModal({
  open,
  projects,
  modules,
  onCancel,
  onMoved,
}: MoveModuleModalProps) {
  const [form] = Form.useForm<{ targetModuleValue: string }>();
  const [submitting, setSubmitting] = useState(false);

  const moduleMap = useMemo(() => new Map(modules.map((m) => [m.id, m])), [modules]);

  const commonCurrentValue = useMemo(() => {
    if (projects.length === 0) return undefined;
    const first = projects[0].moduleId || UNGROUPED_SENTINEL;
    const allSame = projects.every((p) => (p.moduleId || UNGROUPED_SENTINEL) === first);
    return allSame ? first : undefined;
  }, [projects]);

  useEffect(() => {
    if (!open) return;
    form.resetFields();
    if (commonCurrentValue) {
      form.setFieldsValue({ targetModuleValue: commonCurrentValue });
    }
  }, [open, commonCurrentValue, form]);

  const selectOptions = useMemo<ModuleSelectOption[]>(() => {
    const list: ModuleSelectOption[] = [
      {
        value: UNGROUPED_SENTINEL,
        label: '移出模块（设为未分组）',
        searchText: '移出模块 未分组 ungrouped',
        isUngrouped: true,
        isCurrent: commonCurrentValue === UNGROUPED_SENTINEL,
      },
      ...modules.map((m) => ({
        value: m.id,
        label: m.name,
        searchText: `${m.name} ${m.moduleCode || ''} ${m.owner || ''}`.toLowerCase(),
        module: m,
        isCurrent: commonCurrentValue === m.id,
      })),
    ];
    return list;
  }, [modules, commonCurrentValue]);

  const handleSubmit = async () => {
    try {
      const { targetModuleValue } = await form.validateFields();
      if (projects.length === 0) {
        onCancel();
        return;
      }
      const targetModuleId = targetModuleValue === UNGROUPED_SENTINEL ? null : targetModuleValue;
      setSubmitting(true);
      const res = await api.batchMoveProjectsModule(
        projects.map((p) => p.id),
        targetModuleId
      );
      const movedCount = res?.movedCount ?? projects.length;
      if (targetModuleId) {
        const modName = moduleMap.get(targetModuleId)?.name || '目标模块';
        message.success(`已将 ${movedCount} 个迁移批次移入「${modName}」`);
      } else {
        message.success(`已将 ${movedCount} 个迁移批次设为未分组`);
      }
      onMoved();
    } catch (e: unknown) {
      if (e && typeof e === 'object' && 'errorFields' in e) {
        return;
      }
      message.error(e instanceof Error ? e.message : '调整所属业务模块失败');
    } finally {
      setSubmitting(false);
    }
  };

  const renderOption = (oriOption: { data?: unknown }) => {
    const data = oriOption.data as ModuleSelectOption | undefined;
    if (!data) return null;
    if (data.isUngrouped) {
      return (
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 8,
          }}
        >
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8, color: 'var(--text-secondary)' }}>
            <Inbox size={14} strokeWidth={1.85} color="var(--text-subtle)" />
            <span>移出模块（设为未分组）</span>
          </span>
          {data.isCurrent && <StatusPill tone="neutral">当前</StatusPill>}
        </div>
      );
    }
    const mod = data.module;
    if (!mod) return data.label;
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
          <span
            style={{
              width: 8,
              height: 8,
              borderRadius: '999px',
              background: color.hex,
              flexShrink: 0,
            }}
          />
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
              style={{
                fontSize: 'var(--fs-2xs)',
                color: 'var(--text-subtle)',
                flexShrink: 0,
              }}
            >
              {mod.moduleCode}
            </span>
          )}
        </span>
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, flexShrink: 0 }}>
          {data.isCurrent && <StatusPill tone="blue">当前</StatusPill>}
          <StatusPill tone="neutral" mono>
            {mod.batchCount ?? 0} 批
          </StatusPill>
        </span>
      </div>
    );
  };

  const isBatch = projects.length > 1;
  const maxVisibleProjects = 8;
  const visibleProjects = projects.slice(0, maxVisibleProjects);
  const hiddenCount = Math.max(0, projects.length - visibleProjects.length);

  return (
    <Modal
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <span
            style={{
              width: 24,
              height: 24,
              borderRadius: 6,
              background: 'var(--brand-soft)',
              border: '1px solid var(--brand-border)',
              color: 'var(--brand-primary)',
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
            }}
          >
            <FolderInput size={14} strokeWidth={2} />
          </span>
          <span>{isBatch ? '批量调整所属业务模块' : '调整所属业务模块'}</span>
        </div>
      }
      open={open}
      width={540}
      destroyOnHidden
      okText="确认调整"
      cancelText="取消"
      confirmLoading={submitting}
      okButtonProps={{ disabled: projects.length === 0 }}
      onOk={() => void handleSubmit()}
      onCancel={() => {
        if (!submitting) onCancel();
      }}
    >
      <Form form={form} layout="vertical" style={{ marginTop: 12 }}>
        <div className="form-section-group">
          <div className="form-section-title">
            待调整迁移批次（共 <span className="mono">{projects.length}</span> 个）
          </div>
          <div
            style={{
              display: 'flex',
              flexDirection: 'column',
              gap: 6,
              maxHeight: 176,
              overflowY: 'auto',
              paddingRight: 2,
            }}
          >
            {visibleProjects.map((p) => {
              const curMod = p.moduleId ? moduleMap.get(p.moduleId) : undefined;
              const curColor = curMod ? getModuleColorMeta(curMod.colorTone) : null;
              return (
                <div
                  key={p.id}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    padding: '6px 10px',
                    background: 'var(--bg-surface)',
                    border: '1px solid var(--border-muted)',
                    borderRadius: 7,
                    fontSize: 'var(--fs-xs)',
                  }}
                >
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      gap: 8,
                      minWidth: 0,
                      flex: 1,
                    }}
                  >
                    <span
                      style={{
                        fontWeight: 500,
                        color: 'var(--text-primary)',
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                      }}
                      title={p.name}
                    >
                      {p.name}
                    </span>
                    <span
                      className="mono"
                      style={{
                        fontSize: 'var(--fs-2xs)',
                        color: 'var(--text-subtle)',
                        flexShrink: 0,
                      }}
                    >
                      {p.projectCode}
                    </span>
                  </div>
                  {curMod && curColor ? (
                    <span
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 5,
                        padding: '1px 7px',
                        borderRadius: 999,
                        fontSize: 'var(--fs-2xs)',
                        background: curColor.soft,
                        border: `1px solid ${curColor.border}`,
                        color: curColor.text,
                        flexShrink: 0,
                      }}
                    >
                      <span
                        style={{
                          width: 6,
                          height: 6,
                          borderRadius: '999px',
                          background: curColor.hex,
                        }}
                      />
                      {curMod.name}
                    </span>
                  ) : (
                    <StatusPill tone="neutral" style={{ flexShrink: 0 }}>
                      未分组
                    </StatusPill>
                  )}
                </div>
              );
            })}
            {hiddenCount > 0 && (
              <div
                style={{
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-muted)',
                  padding: '2px 4px',
                }}
              >
                另有 <span className="mono">{hiddenCount}</span> 个批次未展开显示
              </div>
            )}
          </div>
        </div>

        <div className="form-section-group" style={{ marginBottom: 0 }}>
          <div className="form-section-title">目标业务模块</div>
          <Form.Item
            name="targetModuleValue"
            label="移入至"
            rules={[{ required: true, message: '请选择目标业务模块或选择未分组' }]}
            style={{ marginBottom: 0 }}
            extra="移入新模块后，批次将自动顺延追加至该模块末尾，原有映射任务与执行历史不受影响。"
          >
            <Select
              showSearch
              placeholder="选择目标业务模块，或移出模块设为未分组"
              options={selectOptions}
              optionRender={renderOption}
              filterOption={(input, option) =>
                String(option?.searchText || '').includes(input.trim().toLowerCase())
              }
            />
          </Form.Item>
        </div>
      </Form>
    </Modal>
  );
}
