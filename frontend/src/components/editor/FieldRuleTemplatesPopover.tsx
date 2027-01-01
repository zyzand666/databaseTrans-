import React, { useMemo, useState } from 'react';
import { Button, Empty, Popover, Space, Spin, Tabs, Tooltip } from 'antd';
import { Brain, Check, Layers, Sparkles } from 'lucide-react';
import type { ColumnMeta, FieldMappingSpec, ProjectMappingMemoryVo } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';

interface BuiltinPreset {
  key: string;
  title: string;
  matchPatterns: RegExp[];
  buildRule: (targetCol: string, targetMeta?: ColumnMeta) => Partial<FieldMappingSpec>;
  ruleText: string;
}

const AUDIT_PRESETS: BuiltinPreset[] = [
  {
    key: 'create_time',
    title: '创建时间 / 落库时间',
    matchPatterns: [/^(create|created|crt|add|insert)_(time|date|at|dt|tm)$/i, /^gmt_create$/i],
    buildRule: () => ({ mode: 'EXPR', expr: 'now()', transforms: [] }),
    ruleText: 'EXPR: now()',
  },
  {
    key: 'update_time',
    title: '更新时间 / 修改时间',
    matchPatterns: [/^(update|updated|upd|mod|modify|modified)_(time|date|at|dt|tm)$/i, /^gmt_modified$/i],
    buildRule: () => ({ mode: 'EXPR', expr: 'now()', transforms: [] }),
    ruleText: 'EXPR: now()',
  },
  {
    key: 'is_deleted',
    title: '逻辑删除标志',
    matchPatterns: [/^(is_del|is_deleted|del_flag|deleted|delete_flag|del_flg)$/i],
    buildRule: () => ({ mode: 'CONST', constVal: '0', transforms: [] }),
    ruleText: "CONST: '0'",
  },
  {
    key: 'tenant_id',
    title: '多租户 / 机构默认标识',
    matchPatterns: [/^(tenant_id|tenant_code|org_tenant)$/i],
    buildRule: () => ({ mode: 'CONST', constVal: '0', transforms: [] }),
    ruleText: "CONST: '0'",
  },
  {
    key: 'version',
    title: '乐观锁版本号',
    matchPatterns: [/^(version|revision|opt_lock|ver_no)$/i],
    buildRule: () => ({ mode: 'CONST', constVal: '1', transforms: [] }),
    ruleText: "CONST: '1'",
  },
  {
    key: 'operator',
    title: '默认创建/更新人',
    matchPatterns: [/^(create|created|crt|update|updated|upd)_(by|user|usr|oper|opr)$/i, /^(creator|updater)$/i],
    buildRule: () => ({ mode: 'CONST', constVal: 'MIGRATION', transforms: [] }),
    ruleText: "CONST: 'MIGRATION'",
  },
];

interface FieldRuleTemplatesPopoverProps {
  memory: ProjectMappingMemoryVo | null;
  loadingMemory: boolean;
  targetCols: ColumnMeta[];
  existingTargetCols: Set<string>;
  onOpenLoadMemory: () => void;
  onApplyTemplates: (specs: FieldMappingSpec[], label: string) => void;
  open?: boolean;
  onOpenChange?: (open: boolean) => void;
  children?: React.ReactNode;
}

export default function FieldRuleTemplatesPopover({
  memory,
  loadingMemory,
  targetCols,
  existingTargetCols,
  onOpenLoadMemory,
  onApplyTemplates,
  open: controlledOpen,
  onOpenChange: controlledOnOpenChange,
  children,
}: FieldRuleTemplatesPopoverProps) {
  const [innerOpen, setInnerOpen] = useState(false);
  const open = controlledOpen !== undefined ? controlledOpen : innerOpen;
  const setOpen = (next: boolean) => {
    if (controlledOpen === undefined) setInnerOpen(next);
    controlledOnOpenChange?.(next);
  };

  const targetColMap = useMemo(() => {
    const m = new Map<string, ColumnMeta>();
    targetCols.forEach((c) => m.set(c.name.toLowerCase(), c));
    return m;
  }, [targetCols]);

  // Match built-in audit presets to unmapped (or all) columns of current target table
  const matchedAuditSpecs = useMemo(() => {
    const list: Array<{ preset: BuiltinPreset; col: ColumnMeta; alreadyMapped: boolean }> = [];
    for (const col of targetCols) {
      for (const preset of AUDIT_PRESETS) {
        if (preset.matchPatterns.some((re) => re.test(col.name))) {
          list.push({
            preset,
            col,
            alreadyMapped: existingTargetCols.has(col.name.toLowerCase()),
          });
          break;
        }
      }
    }
    return list;
  }, [targetCols, existingTargetCols]);

  const matchedMemoryTemplates = useMemo(() => {
    if (!memory?.templates) return [];
    return memory.templates
      .map((tpl) => {
        const hitCol = targetColMap.get(tpl.targetCol.toLowerCase());
        return {
          tpl,
          hitCol,
          alreadyMapped: hitCol ? existingTargetCols.has(hitCol.name.toLowerCase()) : false,
        };
      })
      .sort((a, b) => Number(Boolean(b.hitCol)) - Number(Boolean(a.hitCol)) || b.tpl.hits - a.tpl.hits);
  }, [memory, targetColMap, existingTargetCols]);

  const unmappedAuditCount = matchedAuditSpecs.filter((x) => !x.alreadyMapped).length;
  const hitMemoryCount = matchedMemoryTemplates.filter((x) => x.hitCol && !x.alreadyMapped).length;

  const handleOpenChange = (next: boolean) => {
    setOpen(next);
    if (next) onOpenLoadMemory();
  };

  const applyAllAuditUnmapped = () => {
    const specs: FieldMappingSpec[] = matchedAuditSpecs
      .filter((x) => !x.alreadyMapped)
      .map(({ preset, col }) => ({
        targetCol: col.name,
        mode: 'DIRECT',
        onExceedLen: 'ERROR',
        ...preset.buildRule(col.name, col),
      }));
    if (specs.length > 0) {
      onApplyTemplates(specs, `已一键套用 ${specs.length} 个通用审计列模板`);
      setOpen(false);
    }
  };

  const applyAllMemoryUnmapped = () => {
    const specs: FieldMappingSpec[] = matchedMemoryTemplates
      .filter((x) => x.hitCol && !x.alreadyMapped)
      .map(({ tpl, hitCol }) => ({
        targetCol: hitCol!.name,
        mode: tpl.mode || 'DIRECT',
        sourceCol: tpl.sourceCol || undefined,
        dictCode: tpl.dictCode || undefined,
        expr: tpl.expr || undefined,
        constVal: tpl.constVal,
        defaultVal: tpl.defaultVal,
        transforms: tpl.transforms || [],
        onExceedLen: tpl.onExceedLen || 'ERROR',
      }));
    if (specs.length > 0) {
      onApplyTemplates(specs, `已从项目映射记忆一键套用 ${specs.length} 条字段规则`);
      setOpen(false);
    }
  };

  const content = (
    <div style={{ width: 420 }}>
      <Tabs
        size="small"
        items={[
          {
            key: 'memory',
            label: (
              <Space size={5}>
                <Brain size={12} strokeWidth={2} />
                <span>项目记忆 ({memory?.templates?.length || 0})</span>
              </Space>
            ),
            children: loadingMemory ? (
              <div
                style={{
                  padding: 28,
                  textAlign: 'center',
                  display: 'flex',
                  flexDirection: 'column',
                  alignItems: 'center',
                  gap: 8,
                }}
              >
                <Spin size="small" />
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  正在聚合本项目其他表的映射记忆...
                </span>
              </div>
            ) : !memory || memory.templates.length === 0 ? (
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description="本项目其他任务暂未沉淀可复用的字段规则模板"
                style={{ margin: '18px 0' }}
              />
            ) : (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', fontSize: 'var(--fs-xs)' }}>
                  <span style={{ color: 'var(--text-muted)' }}>
                    已学习同项目 <span className="mono">{memory.analyzedJobs}</span> 张映射表的高频规则
                  </span>
                  {hitMemoryCount > 0 && (
                    <Button
                      size="small"
                      type="primary"
                      icon={<Sparkles size={11} strokeWidth={2} />}
                      onClick={applyAllMemoryUnmapped}
                    >
                      套用命中列 ({hitMemoryCount})
                    </Button>
                  )}
                </div>
                <div style={{ maxHeight: 260, overflowY: 'auto', display: 'flex', flexDirection: 'column', gap: 6 }}>
                  {matchedMemoryTemplates.slice(0, 24).map(({ tpl, hitCol, alreadyMapped }, idx) => (
                    <div
                      key={`${tpl.targetCol}_${idx}`}
                      style={{
                        padding: '6px 8px',
                        borderRadius: 6,
                        border: `1px solid ${hitCol ? 'var(--accent-blue-border)' : 'var(--border-default)'}`,
                        background: hitCol ? 'var(--accent-blue-soft)' : 'var(--bg-canvas)',
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 8,
                      }}
                    >
                      <div style={{ minWidth: 0, flex: 1 }}>
                        <Space size={5} wrap>
                          <span className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-xs)' }}>
                            {tpl.targetCol}
                          </span>
                          <StatusPill tone="neutral" mono>
                            ×{tpl.hits}表
                          </StatusPill>
                          {hitCol && (
                            <StatusPill tone={alreadyMapped ? 'neutral' : 'green'}>
                              {alreadyMapped ? '当前已配' : '命中当前表'}
                            </StatusPill>
                          )}
                        </Space>
                        <div
                          className="mono"
                          style={{
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-secondary)',
                            marginTop: 2,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                        >
                          {tpl.mode === 'EXPR'
                            ? `公式: ${tpl.expr}`
                            : tpl.mode === 'CONST'
                              ? `常量: "${tpl.constVal ?? ''}"`
                              : tpl.mode === 'DICT'
                                ? `字典: ${tpl.dictCode} ← ${tpl.sourceCol || ''}`
                                : `映射: ${tpl.sourceCol || ''}${tpl.transforms?.length ? ` [${tpl.transforms.join(', ')}]` : ''}`}
                        </div>
                      </div>
                      {hitCol && (
                        <Button
                          size="small"
                          onClick={() => {
                            onApplyTemplates(
                              [
                                {
                                  targetCol: hitCol.name,
                                  mode: tpl.mode || 'DIRECT',
                                  sourceCol: tpl.sourceCol || undefined,
                                  dictCode: tpl.dictCode || undefined,
                                  expr: tpl.expr || undefined,
                                  constVal: tpl.constVal,
                                  defaultVal: tpl.defaultVal,
                                  transforms: tpl.transforms || [],
                                  onExceedLen: tpl.onExceedLen || 'ERROR',
                                },
                              ],
                              `已应用项目记忆规则到列「${hitCol.name}」`
                            );
                            setOpen(false);
                          }}
                        >
                          {alreadyMapped ? '覆盖' : '套用'}
                        </Button>
                      )}
                    </div>
                  ))}
                </div>
              </div>
            ),
          },
          {
            key: 'audit',
            label: (
              <Space size={5}>
                <Layers size={12} strokeWidth={2} />
                <span>通用审计列预设 ({matchedAuditSpecs.length})</span>
              </Space>
            ),
            children: (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', fontSize: 'var(--fs-xs)' }}>
                  <span style={{ color: 'var(--text-muted)' }}>
                    自动识别当前目标表的审计/删除/租户/版本列
                  </span>
                  {unmappedAuditCount > 0 && (
                    <Button
                      size="small"
                      type="primary"
                      icon={<Check size={11} strokeWidth={2} />}
                      onClick={applyAllAuditUnmapped}
                    >
                      一键填充 ({unmappedAuditCount})
                    </Button>
                  )}
                </div>
                {matchedAuditSpecs.length === 0 ? (
                  <Empty
                    image={Empty.PRESENTED_IMAGE_SIMPLE}
                    description="当前目标表未检测到常见审计字段名（如 CREATE_TIME / IS_DELETED）"
                    style={{ margin: '18px 0' }}
                  />
                ) : (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 6, maxHeight: 240, overflowY: 'auto' }}>
                    {matchedAuditSpecs.map(({ preset, col, alreadyMapped }) => (
                      <div
                        key={col.name}
                        style={{
                          padding: '6px 8px',
                          borderRadius: 6,
                          border: '1px solid var(--border-default)',
                          background: 'var(--bg-canvas)',
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'space-between',
                          gap: 8,
                        }}
                      >
                        <div>
                          <Space size={6}>
                            <span className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-xs)' }}>
                              {col.name}
                            </span>
                            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>{preset.title}</span>
                          </Space>
                          <div className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--accent-blue-text)' }}>
                            {preset.ruleText}
                          </div>
                        </div>
                        <Button
                          size="small"
                          onClick={() => {
                            onApplyTemplates(
                              [
                                {
                                  targetCol: col.name,
                                  mode: 'DIRECT',
                                  onExceedLen: 'ERROR',
                                  ...preset.buildRule(col.name, col),
                                },
                              ],
                              `已为列「${col.name}」套用预设 ${preset.ruleText}`
                            );
                            setOpen(false);
                          }}
                        >
                          {alreadyMapped ? '覆盖' : '套用'}
                        </Button>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            ),
          },
        ]}
      />
    </div>
  );

  return (
    <Popover
      open={open}
      onOpenChange={handleOpenChange}
      trigger="click"
      placement="bottomRight"
      content={content}
    >
      {children ? (
        children
      ) : (
        <Tooltip title="复用同项目其他表的高频字段规则（映射记忆）或一键填充通用审计列">
          <Button size="small" icon={<Brain size={13} strokeWidth={1.8} />}>
            记忆与模板
          </Button>
        </Tooltip>
      )}
    </Popover>
  );
}
