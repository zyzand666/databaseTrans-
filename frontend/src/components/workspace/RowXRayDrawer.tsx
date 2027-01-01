import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import '../../styles/workspace-overlays.css';
import {
  Alert,
  Button,
  Col,
  Collapse,
  Drawer,
  Empty,
  Input,
  Row,
  Segmented,
  Select,
  Space,
  Spin,
  Table,
  Tooltip,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  AlertTriangle,
  ArrowRight,
  CheckCircle2,
  Copy,
  Database,
  FileJson,
  Filter,
  GitCompare,
  History,
  KeyRound,
  ScanSearch,
  Search,
  Sparkles,
  Zap,
} from 'lucide-react';
import {
  rowXRayApi,
  type RowXRayDirtyHistoryItem,
  type RowXRayFieldStatus,
  type RowXRayFieldTraceItem,
  type RowXRayLookupBy,
  type RowXRayOverallStatus,
  type RowXRayResult,
  type RowXRayTargetOption,
  type RowXRayTargetsResult,
} from '../../api/rowXRayApi';
import { StatusPill, type PillTone } from '../ui/GeistUI';

export interface RowXRayDrawerProps {
  open: boolean;
  projectId: string;
  initialTargetTable?: string;
  initialPkValue?: string;
  initialLookupBy?: 'SOURCE_PK' | 'TARGET_PK';
  zIndex?: number;
  onClose: () => void;
}

const MODE_META: Record<string, { label: string; tone: PillTone }> = {
  DIRECT: { label: '直连', tone: 'neutral' },
  TRANSFORM: { label: '清洗', tone: 'blue' },
  DICT: { label: '字典', tone: 'blue' },
  EXPR: { label: '公式', tone: 'violet' },
  CONST: { label: '常量', tone: 'amber' },
};

const FIELD_STATUS_META: Record<RowXRayFieldStatus, { label: string; tone: PillTone }> = {
  MATCH: { label: '一致', tone: 'green' },
  MISMATCH: { label: '差异', tone: 'red' },
  DYNAMIC_SEQ: { label: '动态生成', tone: 'violet' },
  TARGET_MISSING: { label: '目标缺失', tone: 'amber' },
  SOURCE_MISSING: { label: '源表缺失', tone: 'amber' },
};

const PK_RESOLUTION_LABELS: Record<string, string> = {
  DIRECT_SOURCE_PK: '老库主键直查',
  ID_MAP_FORWARD: 'IdMap 正向穿透',
  ID_MAP_REVERSE: 'IdMap 反向反查',
  TARGET_COL_DIRECT: '目标直连列反推',
  KEEP_SOURCE: 'KEEP_SOURCE 同值映射',
  UNRESOLVED: '未能反推老库主键',
};

function getOverallMeta(res: RowXRayResult): { label: string; tone: PillTone } {
  const status: RowXRayOverallStatus = res.overallStatus;
  switch (status) {
    case 'MATCH':
      return { label: '全链路一致', tone: 'green' };
    case 'MISMATCH':
      return { label: `${res.summary?.mismatchCount ?? 0} 处字段差异`, tone: 'red' };
    case 'TARGET_MISSING':
      return { label: '目标库缺失', tone: 'amber' };
    case 'SOURCE_MISSING':
      return { label: '源库缺失', tone: 'amber' };
    case 'ROUTE_SKIPPED':
      return { label: '路由 / 过滤跳过', tone: 'blue' };
    case 'BOTH_MISSING':
    default:
      return { label: '源/目标均未命中', tone: 'red' };
  }
}

function makeTargetKey(opt: RowXRayTargetOption): string {
  return `${opt.jobId}::${opt.targetTable}`;
}

function formatPkResolution(mode?: string | null): string {
  if (!mode) return '主键直查';
  if (PK_RESOLUTION_LABELS[mode]) return PK_RESOLUTION_LABELS[mode];
  if (mode.startsWith('TARGET_FK_')) {
    return `外键列 ${mode.substring('TARGET_FK_'.length)} 定位`;
  }
  return mode;
}

function copyText(text: string, label: string) {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard
      .writeText(text)
      .then(() => message.success(`已复制${label}`))
      .catch(() => message.error('复制失败，请手动选中复制'));
  } else {
    message.info('当前浏览器不支持剪贴板直写');
  }
}

export function RowXRayDrawer({
  open,
  projectId,
  initialTargetTable,
  initialPkValue,
  initialLookupBy,
  zIndex = 1060,
  onClose,
}: RowXRayDrawerProps) {
  const [targetsLoading, setTargetsLoading] = useState(false);
  const [targetsData, setTargetsData] = useState<RowXRayTargetsResult | null>(null);

  const [lookupBy, setLookupBy] = useState<RowXRayLookupBy>(initialLookupBy || 'SOURCE_PK');
  const [selectedTargetKey, setSelectedTargetKey] = useState<string | undefined>(undefined);
  const [pkValue, setPkValue] = useState<string>(initialPkValue || '');
  const [pkColumnOverride, setPkColumnOverride] = useState<string>('');

  const [tracing, setTracing] = useState(false);
  const [result, setResult] = useState<RowXRayResult | null>(null);
  const [fieldFilter, setFieldFilter] = useState<'ALL' | 'MISMATCH' | 'TRANSFORMED'>('ALL');
  const [fieldKeyword, setFieldKeyword] = useState<string>('');

  const reqSeqRef = useRef(0);

  const selectedTarget = useMemo<RowXRayTargetOption | undefined>(() => {
    if (!targetsData?.targets?.length) return undefined;
    if (!selectedTargetKey) return targetsData.targets[0];
    return targetsData.targets.find((t) => makeTargetKey(t) === selectedTargetKey) || targetsData.targets[0];
  }, [targetsData, selectedTargetKey]);

  const executeTrace = useCallback(
    async (override?: {
      targetOpt?: RowXRayTargetOption;
      lookup?: RowXRayLookupBy;
      pk?: string;
      pkCol?: string;
    }) => {
      const targetOpt = override?.targetOpt ?? selectedTarget;
      const effectiveLookup = override?.lookup ?? lookupBy;
      const effectivePk = (override?.pk ?? pkValue).trim();
      const effectivePkCol = (override?.pkCol ?? pkColumnOverride).trim();

      if (!effectivePk) {
        message.warning('请输入要穿透查询的主键值');
        return;
      }
      if (!targetOpt) {
        message.warning('当前项目暂无可追踪的映射任务');
        return;
      }

      const seq = ++reqSeqRef.current;
      setTracing(true);
      try {
        const res = await rowXRayApi.trace(projectId, {
          jobId: String(targetOpt.jobId),
          targetTable: targetOpt.targetTable,
          lookupBy: effectiveLookup,
          pkValue: effectivePk,
          pkColumn: effectivePkCol || undefined,
        });
        if (seq !== reqSeqRef.current) return;
        setResult(res);
        setFieldFilter('ALL');
        setFieldKeyword('');
      } catch (err: unknown) {
        if (seq !== reqSeqRef.current) return;
        message.error(err instanceof Error ? err.message : 'X 光穿透查询失败');
      } finally {
        if (seq === reqSeqRef.current) {
          setTracing(false);
        }
      }
    },
    [projectId, selectedTarget, lookupBy, pkValue, pkColumnOverride]
  );

  useEffect(() => {
    if (!open || !projectId) return;
    let cancelled = false;

    const nextLookup: RowXRayLookupBy = initialLookupBy || 'SOURCE_PK';
    const nextPk = (initialPkValue || '').trim();
    setLookupBy(nextLookup);
    if (initialPkValue !== undefined) {
      setPkValue(initialPkValue);
    }
    setPkColumnOverride('');

    const init = async () => {
      setTargetsLoading(true);
      try {
        const data = await rowXRayApi.listTargets(projectId);
        if (cancelled) return;
        setTargetsData(data);

        let matched: RowXRayTargetOption | undefined;
        if (initialTargetTable && data.targets.length > 0) {
          const want = initialTargetTable.trim().toLowerCase();
          matched = data.targets.find(
            (t) =>
              t.targetTable.toLowerCase() === want ||
              t.targetId.toLowerCase() === want
          );
        }
        if (!matched && data.targets.length > 0) {
          matched = data.targets[0];
        }
        setSelectedTargetKey(matched ? makeTargetKey(matched) : undefined);

        if (matched && nextPk) {
          await executeTrace({
            targetOpt: matched,
            lookup: nextLookup,
            pk: nextPk,
            pkCol: '',
          });
        }
      } catch (err: unknown) {
        if (!cancelled) {
          message.error(err instanceof Error ? err.message : '加载项目可追踪目标表失败');
        }
      } finally {
        if (!cancelled) {
          setTargetsLoading(false);
        }
      }
    };

    init();
    return () => {
      cancelled = true;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, projectId, initialTargetTable, initialPkValue, initialLookupBy]);

  const filteredFields = useMemo(() => {
    if (!result?.fields) return [];
    const kw = fieldKeyword.trim().toLowerCase();
    return result.fields.filter((f) => {
      if (fieldFilter === 'MISMATCH' && f.status !== 'MISMATCH' && !f.evalError) {
        return false;
      }
      if (
        fieldFilter === 'TRANSFORMED' &&
        (!f.transformSteps || f.transformSteps.length === 0) &&
        f.mode === 'DIRECT'
      ) {
        return false;
      }
      if (!kw) return true;
      return (
        (f.targetCol || '').toLowerCase().includes(kw) ||
        (f.sourceCol || '').toLowerCase().includes(kw) ||
        (f.dictCode || '').toLowerCase().includes(kw) ||
        (f.expr || '').toLowerCase().includes(kw) ||
        (f.rawValue || '').toLowerCase().includes(kw) ||
        (f.expectedValue || '').toLowerCase().includes(kw) ||
        (f.actualValue || '').toLowerCase().includes(kw)
      );
    });
  }, [result, fieldFilter, fieldKeyword]);

  const diffFieldCount = useMemo(() => {
    if (!result?.fields) return 0;
    return result.fields.filter((f) => f.status === 'MISMATCH' || Boolean(f.evalError)).length;
  }, [result]);

  const transformedFieldCount = useMemo(() => {
    if (!result?.fields) return 0;
    return result.fields.filter(
      (f) => (f.transformSteps && f.transformSteps.length > 0) || f.mode !== 'DIRECT'
    ).length;
  }, [result]);

  const defaultPkHint = useMemo(() => {
    if (!selectedTarget) return '输入主键值';
    if (lookupBy === 'SOURCE_PK') {
      const col = selectedTarget.sourcePkColumns?.[0];
      return col ? `老表主键 ${col}（回车穿透）` : '输入老表主键值（回车穿透）';
    }
    const col = selectedTarget.targetPkColumn || 'id';
    return `新表主键 ${col}（回车穿透）`;
  }, [selectedTarget, lookupBy]);

  const fieldColumns: ColumnsType<RowXRayFieldTraceItem> = useMemo(
    () => [
      {
        title: '目标列',
        dataIndex: 'targetCol',
        key: 'targetCol',
        width: 145,
        fixed: 'left',
        render: (_: unknown, row: RowXRayFieldTraceItem) => (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
              <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)', fontSize: 'var(--fs-xs)' }}>
                {row.targetCol}
              </span>
              {row.truncated && (
                <StatusPill tone="amber" style={{ fontSize: 'var(--fs-2xs)', padding: '0 6px' }}>
                  截断
                </StatusPill>
              )}
            </div>
            {row.targetType && (
              <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                {row.targetType}
              </span>
            )}
          </div>
        ),
      },
      {
        title: '来源 / 方式',
        key: 'source',
        width: 165,
        render: (_: unknown, row: RowXRayFieldTraceItem) => {
          const meta = MODE_META[row.mode] || MODE_META.DIRECT;
          return (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                <StatusPill tone={meta.tone} style={{ fontSize: 'var(--fs-2xs)', padding: '1px 7px' }}>
                  {meta.label}
                </StatusPill>
                {row.mode === 'DICT' && row.dictCode && (
                  <StatusPill
                    tone={row.dictHit ? 'green' : row.dictDefaultUsed ? 'amber' : 'red'}
                    mono
                    style={{ fontSize: 'var(--fs-2xs)', padding: '1px 6px' }}
                  >
                    {row.dictCode}
                  </StatusPill>
                )}
              </div>
              {row.sourceCol && (
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', wordBreak: 'break-all' }}>
                  {row.sourceCol}
                </span>
              )}
              {row.mode === 'EXPR' && row.expr && (
                <Tooltip title={row.expr}>
                  <code
                    className="mono"
                    style={{
                      fontSize: 'var(--fs-2xs)',
                      color: 'var(--status-violet-text)',
                      background: 'var(--status-violet-soft)',
                      border: '1px solid var(--status-violet-border)',
                      borderRadius: 4,
                      padding: '1px 5px',
                      display: 'inline-block',
                      maxWidth: 148,
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                    }}
                  >
                    {row.expr}
                  </code>
                </Tooltip>
              )}
              {row.mode === 'CONST' && (
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-amber-text)' }}>
                  &quot;{row.constVal ?? ''}&quot;
                </span>
              )}
            </div>
          );
        },
      },
      {
        title: '老库原始值',
        dataIndex: 'rawValue',
        key: 'rawValue',
        width: 135,
        render: (val: string | null | undefined, row: RowXRayFieldTraceItem) => {
          if (row.mode === 'EXPR' && !row.sourceCol && val == null) {
            return <span style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)' }}>—</span>;
          }
          if (val == null) {
            return (
              <span className="mono" style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)', fontStyle: 'italic' }}>
                NULL
              </span>
            );
          }
          return (
            <Tooltip title={val}>
              <div
                className="mono"
                style={{
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-secondary)',
                  maxWidth: 122,
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                }}
              >
                {val}
              </div>
            </Tooltip>
          );
        },
      },
      {
        title: '变换步进轨迹（清洗 / 字典 / 公式）',
        key: 'steps',
        width: 225,
        render: (_: unknown, row: RowXRayFieldTraceItem) => {
          if (!row.transformSteps || row.transformSteps.length === 0) {
            return (
              <span style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)' }}>
                直通无变换
              </span>
            );
          }
          return (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
              {row.transformSteps.map((step, idx) => {
                const isErr = step.op.includes('ERR') || step.op.includes('CHECK');
                return (
                  <div
                    key={`${step.op}-${idx}`}
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      gap: 5,
                      flexWrap: 'wrap',
                      fontSize: 'var(--fs-2xs)',
                      lineHeight: 1.4,
                      padding: '2px 6px',
                      borderRadius: 5,
                      background: isErr
                        ? 'var(--status-red-soft)'
                        : step.changed
                          ? 'var(--bg-subtle)'
                          : 'transparent',
                      border: isErr
                        ? '1px solid var(--status-red-border)'
                        : step.changed
                          ? '1px solid var(--border-default)'
                          : '1px dashed var(--border-default)',
                    }}
                  >
                    <span
                      className="mono"
                      style={{
                        fontWeight: 600,
                        color: isErr ? 'var(--status-red-text)' : 'var(--text-primary)',
                      }}
                    >
                      {step.op}
                    </span>
                    {step.before != null && step.after != null && step.changed ? (
                      <span className="mono" style={{ color: 'var(--text-muted)', wordBreak: 'break-all' }}>
                        {step.before} <ArrowRight size={10} style={{ verticalAlign: 'middle' }} />{' '}
                        <strong style={{ color: 'var(--text-primary)' }}>{step.after}</strong>
                      </span>
                    ) : step.detail ? (
                      <span style={{ color: isErr ? 'var(--status-red-text)' : 'var(--text-muted)', wordBreak: 'break-all' }}>
                        {step.detail}
                      </span>
                    ) : null}
                  </div>
                );
              })}
            </div>
          );
        },
      },
      {
        title: '理论写入值',
        dataIndex: 'expectedValue',
        key: 'expectedValue',
        width: 145,
        render: (val: string | null | undefined, row: RowXRayFieldTraceItem) => {
          if (row.dynamicKind) {
            return (
              <StatusPill tone="violet" mono style={{ fontSize: 'var(--fs-2xs)' }}>
                {val || '<运行时序列分配>'}
              </StatusPill>
            );
          }
          if (row.evalError) {
            return (
              <Tooltip title={row.evalError}>
                <span style={{ color: 'var(--status-red-text)', fontSize: 'var(--fs-xs)', fontWeight: 500 }}>
                  校验拦截
                </span>
              </Tooltip>
            );
          }
          if (val == null) {
            return (
              <span className="mono" style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)', fontStyle: 'italic' }}>
                NULL
              </span>
            );
          }
          return (
            <Tooltip title={val}>
              <div
                className="mono"
                style={{
                  fontSize: 'var(--fs-xs)',
                  fontWeight: 500,
                  color: 'var(--text-primary)',
                  maxWidth: 132,
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                }}
              >
                {val}
              </div>
            </Tooltip>
          );
        },
      },
      {
        title: '新库实际落盘值',
        dataIndex: 'actualValue',
        key: 'actualValue',
        width: 155,
        render: (val: string | null | undefined, row: RowXRayFieldTraceItem) => {
          if (row.status === 'TARGET_MISSING') {
            return <span style={{ color: 'var(--status-amber-text)', fontSize: 'var(--fs-xs)' }}>未落盘</span>;
          }
          if (val == null) {
            return (
              <span className="mono" style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)', fontStyle: 'italic' }}>
                NULL
              </span>
            );
          }
          const isMismatch = row.status === 'MISMATCH';
          return (
            <Tooltip title={val}>
              <div
                className="mono"
                style={{
                  fontSize: 'var(--fs-xs)',
                  fontWeight: isMismatch ? 650 : 500,
                  color: isMismatch ? 'var(--status-red-text)' : 'var(--text-primary)',
                  maxWidth: 142,
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                }}
              >
                {val}
              </div>
            </Tooltip>
          );
        },
      },
      {
        title: '比对结论',
        dataIndex: 'status',
        key: 'status',
        width: 105,
        fixed: 'right',
        render: (status: RowXRayFieldStatus, row: RowXRayFieldTraceItem) => {
          const meta = FIELD_STATUS_META[status] || { label: status, tone: 'neutral' as PillTone };
          const pill = (
            <StatusPill tone={meta.tone} dot>
              {meta.label}
            </StatusPill>
          );
          return row.diffNote ? <Tooltip title={row.diffNote}>{pill}</Tooltip> : pill;
        },
      },
    ],
    []
  );

  const dirtyColumns: ColumnsType<RowXRayDirtyHistoryItem> = useMemo(
    () => [
      {
        title: '批次号',
        dataIndex: 'batchNo',
        key: 'batchNo',
        width: 165,
        render: (v: string | null | undefined, r: RowXRayDirtyHistoryItem) => (
          <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>{v || r.batchId}</span>
        ),
      },
      {
        title: '目标表',
        dataIndex: 'targetTable',
        key: 'targetTable',
        width: 150,
        render: (v: string | null | undefined) => <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>{v || '-'}</span>,
      },
      {
        title: '错误类型',
        dataIndex: 'errorType',
        key: 'errorType',
        width: 135,
        render: (v: string | null | undefined) => (
          <StatusPill tone="red" mono style={{ fontSize: 'var(--fs-2xs)' }}>
            {v || 'UNKNOWN'}
          </StatusPill>
        ),
      },
      {
        title: '修复状态',
        dataIndex: 'fixStatus',
        key: 'fixStatus',
        width: 130,
        render: (v: string | null | undefined) => {
          const ok = v === 'FIXED_RETRY_OK';
          return (
            <StatusPill tone={ok ? 'green' : v === 'IGNORED' ? 'neutral' : 'amber'} dot>
              {ok ? '已修复重放' : v === 'IGNORED' ? '已忽略' : '待处理'}
            </StatusPill>
          );
        },
      },
      {
        title: '错误详情',
        dataIndex: 'errorMsg',
        key: 'errorMsg',
        render: (v: string | null | undefined) => (
          <Tooltip title={v}>
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                color: 'var(--text-secondary)',
                maxWidth: 340,
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
            >
              {v || '-'}
            </div>
          </Tooltip>
        ),
      },
      {
        title: '记录时间',
        dataIndex: 'createdAt',
        key: 'createdAt',
        width: 155,
        render: (v: string | null | undefined) => (
          <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
            {v ? v.replace('T', ' ').slice(0, 19) : '-'}
          </span>
        ),
      },
    ],
    []
  );

  const overallMeta = result ? getOverallMeta(result) : null;

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width="min(1120px, 92vw)"
      zIndex={zIndex}
      destroyOnHidden
      title={
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, paddingRight: 16 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <div className="wo-drawer-icon">
              <ScanSearch size={16} strokeWidth={1.85} />
            </div>
            <div>
              <div style={{ fontSize: 'var(--fs-md)', fontWeight: 650, color: 'var(--text-primary)', lineHeight: 1.25 }}>
                单条数据 X 光追踪器
              </div>
              <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 400, color: 'var(--text-muted)', marginTop: 2 }}>
                O(1) 主键毫秒级穿透 · 老库原值 → 逐字段清洗/字典/公式重演 → 新库实盘 Diff · 零写库副作用
              </div>
            </div>
          </div>
          {targetsData && (
            <Space size={8}>
              <StatusPill tone={targetsData.idMapAvailable ? 'green' : 'neutral'} dot>
                {targetsData.idMapAvailable
                  ? `IdMap 已就绪 (${targetsData.idMapDomains.length} 域)`
                  : '尚无 IdMap 映射文件'}
              </StatusPill>
            </Space>
          )}
        </div>
      }
      styles={{
        body: {
          background: 'var(--bg-canvas)',
          padding: '16px 20px 24px',
        },
        header: {
          background: 'var(--bg-surface)',
          borderBottom: '1px solid var(--border-default)',
          padding: '14px 20px',
        },
      }}
    >
      {/* Top Search & Control Card */}
      <div
        style={{
          background: 'var(--bg-surface)',
          border: '1px solid var(--border-default)',
          borderRadius: 'var(--radius-lg)',
          padding: '14px 16px',
          boxShadow: 'var(--shadow-xs)',
          marginBottom: 14,
        }}
      >
        <Row gutter={[12, 10]} align="middle">
          <Col flex="none">
            <Segmented<RowXRayLookupBy>
              value={lookupBy}
              onChange={(val) => setLookupBy(val)}
              options={[
                { label: '按老表主键查', value: 'SOURCE_PK' },
                { label: '按新表主键查', value: 'TARGET_PK' },
              ]}
            />
          </Col>

          <Col flex="1 1 280px" style={{ minWidth: 240 }}>
            <Select
              style={{ width: '100%' }}
              loading={targetsLoading}
              showSearch
              optionFilterProp="label"
              placeholder="选择要追踪的目标表 / 映射任务"
              value={selectedTargetKey}
              onChange={(val) => setSelectedTargetKey(val)}
              options={(targetsData?.targets || []).map((t) => ({
                value: makeTargetKey(t),
                label: `${t.sourceTable || t.sourceMode} → ${t.targetTable} (${t.jobCode})`,
                target: t,
              }))}
              optionRender={(option) => {
                const t = (option.data as { target: RowXRayTargetOption }).target;
                return (
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                    <div style={{ minWidth: 0, overflow: 'hidden', textOverflow: 'ellipsis' }}>
                      <span className="mono" style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)' }}>
                        {t.sourceTable || t.sourceMode}
                      </span>
                      <ArrowRight size={11} style={{ margin: '0 6px', verticalAlign: 'middle', color: 'var(--text-subtle)' }} />
                      <span className="mono" style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--accent-blue-text)' }}>
                        {t.targetTable}
                      </span>
                    </div>
                    <Space size={4}>
                      {t.idMappingEnabled && (
                        <StatusPill tone="violet" style={{ fontSize: 'var(--fs-2xs)', padding: '0 5px' }}>
                          IdMap
                        </StatusPill>
                      )}
                      <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                        {t.jobCode}
                      </span>
                    </Space>
                  </div>
                );
              }}
            />
          </Col>

          <Col flex="1 1 220px" style={{ minWidth: 200 }}>
            <Input
              className="mono"
              value={pkValue}
              onChange={(e) => setPkValue(e.target.value)}
              onPressEnter={() => executeTrace()}
              placeholder={defaultPkHint}
              prefix={<KeyRound size={14} style={{ color: 'var(--text-subtle)' }} />}
              allowClear
            />
          </Col>

          <Col flex="none" style={{ width: 130 }}>
            <Tooltip title="默认自动读取表主键列；如需按其他索引列点查，可在此显式指定列名">
              <Input
                className="mono"
                value={pkColumnOverride}
                onChange={(e) => setPkColumnOverride(e.target.value)}
                onPressEnter={() => executeTrace()}
                placeholder="主键列(可选)"
              />
            </Tooltip>
          </Col>

          <Col flex="none">
            <Button
              type="primary"
              loading={tracing}
              onClick={() => executeTrace()}
              icon={<ScanSearch size={14} />}
              style={{ fontWeight: 500 }}
            >
              X 光穿透
            </Button>
          </Col>
        </Row>
      </div>

      {/* Main Content */}
      <Spin spinning={tracing} tip="正在执行 O(1) 主键点查与内存零副作用变换重演...">
        {!result ? (
          <div
            style={{
              background: 'var(--bg-surface)',
              border: '1px solid var(--border-default)',
              borderRadius: 'var(--radius-lg)',
              padding: '56px 24px',
              textAlign: 'center',
            }}
          >
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={
                <div style={{ color: 'var(--text-muted)', fontSize: 'var(--fs-xs)' }}>
                  选择目标表并输入老库或新库主键值，点击「X 光穿透」即可在毫秒内追踪单条数据的完整转换链路与落盘比对
                </div>
              }
            />
          </div>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
            {/* Overview Strip */}
            <div
              style={{
                background: 'var(--bg-surface)',
                border: '1px solid var(--border-default)',
                borderRadius: 'var(--radius-lg)',
                padding: '14px 16px',
                boxShadow: 'var(--shadow-xs)',
                display: 'flex',
                flexDirection: 'column',
                gap: 12,
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 10 }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                  {overallMeta && (
                    <StatusPill tone={overallMeta.tone} dot style={{ fontWeight: 600 }}>
                      {overallMeta.label}
                    </StatusPill>
                  )}
                  <StatusPill tone="neutral" mono>
                    {result.jobCode} · {result.jobName}
                  </StatusPill>
                  <div
                    className="mono"
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: 6,
                      fontSize: 'var(--fs-xs)',
                      padding: '3px 10px',
                      borderRadius: 6,
                      background: 'var(--bg-subtle)',
                      border: '1px solid var(--border-default)',
                    }}
                  >
                    <Database size={12} style={{ color: 'var(--status-amber-text)' }} />
                    <span>
                      {result.sourceTable || result.sourceMode}
                      {result.sourcePkCol ? `(${result.sourcePkCol}=${result.sourcePkValue ?? '∅'})` : ''}
                    </span>
                    <ArrowRight size={12} style={{ color: 'var(--text-subtle)' }} />
                    <Database size={12} style={{ color: 'var(--status-green-text)' }} />
                    <span style={{ fontWeight: 600 }}>
                      {result.targetTable}
                      {result.targetPkCol ? `(${result.targetPkCol}=${result.targetPkValue ?? '∅'})` : ''}
                    </span>
                  </div>
                </div>

                <Space size={8}>
                  <StatusPill tone="neutral" mono>
                    <Zap size={11} style={{ marginRight: 3, verticalAlign: '-1px' }} />
                    {result.elapsedMs} ms
                  </StatusPill>
                </Space>
              </div>

              {/* Metadata Pills Row */}
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap', fontSize: 'var(--fs-xs)' }}>
                <StatusPill tone="neutral">
                  定位方式：{formatPkResolution(result.pkResolutionMode)}
                </StatusPill>
                <StatusPill tone="neutral" mono>
                  主键策略：{result.pkStrategyMode}
                </StatusPill>

                {result.idMapping?.enabled && (
                  <StatusPill tone={result.idMapping.hit ? 'green' : 'amber'} mono>
                    <KeyRound size={11} style={{ marginRight: 4, verticalAlign: '-1px' }} />
                    IdMap[{result.idMapping.domain}]: {result.idMapping.oldKey ?? '?'} →{' '}
                    {result.idMapping.hit ? result.idMapping.newKey : '未命中'}
                  </StatusPill>
                )}

                {result.routeCondition && (
                  <Tooltip title={`路由条件: ${result.routeCondition}`}>
                    <StatusPill tone={result.routeMatched ? 'green' : 'amber'} dot>
                      {result.routeMatched ? '路由条件命中' : '路由条件未命中'}
                    </StatusPill>
                  </Tooltip>
                )}

                {result.sourceWhereFiltered && (
                  <StatusPill tone="amber" dot>
                    被源表 WHERE 条件过滤
                  </StatusPill>
                )}

                {result.extraTargetRowsCount > 0 && (
                  <StatusPill tone="violet">
                    1:N 展开共命中 {result.extraTargetRowsCount + 1} 行（当前展示首行）
                  </StatusPill>
                )}
              </div>

              {/* Compact 4-stat bar */}
              <Row gutter={12}>
                <Col span={6}>
                  <div
                    style={{
                      padding: '8px 12px',
                      borderRadius: 'var(--radius-md)',
                      background: 'var(--bg-canvas)',
                      border: '1px solid var(--border-default)',
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                    }}
                  >
                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>映射字段总数</span>
                    <span className="mono" style={{ fontSize: 'var(--fs-md)', fontWeight: 650, color: 'var(--text-primary)' }}>
                      {result.summary.totalFields}
                    </span>
                  </div>
                </Col>
                <Col span={6}>
                  <div
                    style={{
                      padding: '8px 12px',
                      borderRadius: 'var(--radius-md)',
                      background: 'var(--bg-canvas)',
                      border: '1px solid var(--border-default)',
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                    }}
                  >
                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                      <CheckCircle2 size={13} style={{ color: 'var(--status-green)' }} />
                      严格一致
                    </span>
                    <span className="mono" style={{ fontSize: 'var(--fs-md)', fontWeight: 650, color: 'var(--status-green-text)' }}>
                      {result.summary.matchCount}
                    </span>
                  </div>
                </Col>
                <Col span={6}>
                  <div
                    style={{
                      padding: '8px 12px',
                      borderRadius: 'var(--radius-md)',
                      background: result.summary.mismatchCount > 0 ? 'var(--status-red-soft)' : 'var(--bg-canvas)',
                      border: result.summary.mismatchCount > 0 ? '1px solid var(--status-red-border)' : '1px solid var(--border-default)',
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                    }}
                  >
                    <span style={{ fontSize: 'var(--fs-xs)', color: result.summary.mismatchCount > 0 ? 'var(--status-red-text)' : 'var(--text-muted)', display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                      <GitCompare size={13} />
                      字段差异
                    </span>
                    <span
                      className="mono"
                      style={{
                        fontSize: 'var(--fs-md)',
                        fontWeight: 650,
                        color: result.summary.mismatchCount > 0 ? 'var(--status-red-text)' : 'var(--text-primary)',
                      }}
                    >
                      {result.summary.mismatchCount}
                    </span>
                  </div>
                </Col>
                <Col span={6}>
                  <div
                    style={{
                      padding: '8px 12px',
                      borderRadius: 'var(--radius-md)',
                      background: result.summary.dirtyHistoryCount > 0 ? 'var(--status-amber-soft)' : 'var(--bg-canvas)',
                      border: result.summary.dirtyHistoryCount > 0 ? '1px solid var(--status-amber-border)' : '1px solid var(--border-default)',
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                    }}
                  >
                    <span style={{ fontSize: 'var(--fs-xs)', color: result.summary.dirtyHistoryCount > 0 ? 'var(--status-amber-text)' : 'var(--text-muted)', display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                      <History size={13} />
                      历史脏数据
                    </span>
                    <span
                      className="mono"
                      style={{
                        fontSize: 'var(--fs-md)',
                        fontWeight: 650,
                        color: result.summary.dirtyHistoryCount > 0 ? 'var(--status-amber-text)' : 'var(--text-primary)',
                      }}
                    >
                      {result.summary.dirtyHistoryCount}
                    </span>
                  </div>
                </Col>
              </Row>

              {result.sourceWhereFiltered && result.sourceWhereClause && (
                <Alert
                  type="info"
                  showIcon
                  message={
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      源表存在该主键记录，但未满足任务过滤条件{' '}
                      <code className="mono">{result.sourceWhereClause}</code>，因此在正式迁移时被跳过。
                    </span>
                  }
                />
              )}

              {result.warnings && result.warnings.length > 0 && (
                <Alert
                  type="warning"
                  showIcon
                  icon={<AlertTriangle size={15} />}
                  message={result.warnings.join('；')}
                />
              )}
            </div>

            {/* Core Field-Level Pipeline Table */}
            <div
              style={{
                background: 'var(--bg-surface)',
                border: '1px solid var(--border-default)',
                borderRadius: 'var(--radius-lg)',
                overflow: 'hidden',
                boxShadow: 'var(--shadow-xs)',
              }}
            >
              <div
                style={{
                  padding: '10px 16px',
                  borderBottom: '1px solid var(--border-default)',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  flexWrap: 'wrap',
                  gap: 10,
                }}
              >
                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                  <Sparkles size={14} style={{ color: 'var(--text-secondary)' }} />
                  <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                    字段级转换流水线与实盘 Diff
                  </span>
                </div>
                <Space size={8} wrap>
                  <Segmented<'ALL' | 'MISMATCH' | 'TRANSFORMED'>
                    size="small"
                    value={fieldFilter}
                    onChange={(v) => setFieldFilter(v)}
                    options={[
                      { label: `全部 (${result.fields.length})`, value: 'ALL' },
                      { label: `仅差异 (${diffFieldCount})`, value: 'MISMATCH' },
                      { label: `含变换 (${transformedFieldCount})`, value: 'TRANSFORMED' },
                    ]}
                  />
                  <Input
                    size="small"
                    style={{ width: 190 }}
                    value={fieldKeyword}
                    onChange={(e) => setFieldKeyword(e.target.value)}
                    placeholder="过滤列名 / 值 / 字典..."
                    prefix={<Search size={12} style={{ color: 'var(--text-subtle)' }} />}
                    allowClear
                  />
                </Space>
              </div>

              <Table<RowXRayFieldTraceItem>
                size="small"
                rowKey="targetCol"
                columns={fieldColumns}
                dataSource={filteredFields}
                pagination={false}
                scroll={{ x: 1075 }}
                onRow={(record) => ({
                  style:
                    record.status === 'MISMATCH'
                      ? { backgroundColor: 'var(--status-red-soft)' }
                      : record.evalError
                        ? { backgroundColor: 'var(--status-amber-soft)' }
                        : undefined,
                })}
              />
            </div>

            {/* Bottom Collapsible Diagnostics: Dirty History + Raw Row JSON Snapshots */}
            <Collapse
              defaultActiveKey={result.dirtyRecords.length > 0 ? ['dirty'] : []}
              style={{
                background: 'var(--bg-surface)',
                border: '1px solid var(--border-default)',
                borderRadius: 'var(--radius-lg)',
              }}
              items={[
                {
                  key: 'dirty',
                  label: (
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                      <History size={14} style={{ color: 'var(--text-secondary)' }} />
                      <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>
                        关联历史脏数据与修复重放记录
                      </span>
                      <StatusPill
                        tone={result.dirtyRecords.length > 0 ? 'amber' : 'neutral'}
                        mono
                        style={{ fontSize: 'var(--fs-2xs)' }}
                      >
                        {result.dirtyRecords.length} 条
                      </StatusPill>
                    </div>
                  ),
                  children:
                    result.dirtyRecords.length === 0 ? (
                      <div style={{ color: 'var(--text-muted)', fontSize: 'var(--fs-xs)', padding: '6px 0' }}>
                        该主键在本项目历史迁移批次中无脏数据拦截记录。
                      </div>
                    ) : (
                      <Table<RowXRayDirtyHistoryItem>
                        size="small"
                        rowKey="id"
                        columns={dirtyColumns}
                        dataSource={result.dirtyRecords}
                        pagination={false}
                        expandable={{
                          rowExpandable: (r) => Boolean(r.fixedRowJson),
                          expandedRowRender: (r) => (
                            <div>
                              <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                                人工修正后重放快照（fixedRowJson）：
                              </div>
                              <pre className="terminal-box mono" style={{ margin: 0, maxHeight: 160, overflow: 'auto', fontSize: 'var(--fs-2xs)' }}>
                                {r.fixedRowJson}
                              </pre>
                            </div>
                          ),
                        }}
                      />
                    ),
                },
                {
                  key: 'snapshots',
                  label: (
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                      <FileJson size={14} style={{ color: 'var(--text-secondary)' }} />
                      <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>
                        原始行快照对比（老库源行 vs 新库落盘行 &amp; $ctx 上下文变量）
                      </span>
                    </div>
                  ),
                  children: (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                      {result.contextVars && Object.keys(result.contextVars).length > 0 && (
                        <div
                          style={{
                            padding: '8px 12px',
                            borderRadius: 'var(--radius-md)',
                            background: 'var(--status-violet-soft)',
                            border: '1px solid var(--status-violet-border)',
                            display: 'flex',
                            alignItems: 'center',
                            gap: 10,
                            flexWrap: 'wrap',
                            fontSize: 'var(--fs-xs)',
                          }}
                        >
                          <span style={{ fontWeight: 600, color: 'var(--status-violet-text)', display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                            <Filter size={12} />
                            行级变量 ($ctx)：
                          </span>
                          {Object.entries(result.contextVars).map(([k, v]) => (
                            <code key={k} className="mono" style={{ color: 'var(--text-primary)' }}>
                              $ctx.{k} = {String(v)}
                            </code>
                          ))}
                        </div>
                      )}
                      <Row gutter={16}>
                        <Col span={12}>
                          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 6 }}>
                            <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-secondary)' }}>
                              老库源行快照 ({result.sourceTable || result.sourceMode})
                            </span>
                            {result.sourceRow && (
                              <Button
                                size="small"
                                type="text"
                                icon={<Copy size={12} />}
                                onClick={() => copyText(JSON.stringify(result.sourceRow, null, 2), '老库行 JSON')}
                              >
                                复制
                              </Button>
                            )}
                          </div>
                          <pre className="terminal-box mono" style={{ margin: 0, maxHeight: 260, overflow: 'auto', fontSize: 'var(--fs-2xs)' }}>
                            {result.sourceRow ? JSON.stringify(result.sourceRow, null, 2) : '// 未在老库查到匹配行'}
                          </pre>
                        </Col>
                        <Col span={12}>
                          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 6 }}>
                            <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-secondary)' }}>
                              新库实际落盘快照 ({result.targetTable})
                            </span>
                            {result.targetRow && (
                              <Button
                                size="small"
                                type="text"
                                icon={<Copy size={12} />}
                                onClick={() => copyText(JSON.stringify(result.targetRow, null, 2), '新库行 JSON')}
                              >
                                复制
                              </Button>
                            )}
                          </div>
                          <pre className="terminal-box mono" style={{ margin: 0, maxHeight: 260, overflow: 'auto', fontSize: 'var(--fs-2xs)' }}>
                            {result.targetRow ? JSON.stringify(result.targetRow, null, 2) : '// 未在新库查到匹配行'}
                          </pre>
                        </Col>
                      </Row>
                    </div>
                  ),
                },
              ]}
            />
          </div>
        )}
      </Spin>
    </Drawer>
  );
}

export default RowXRayDrawer;
