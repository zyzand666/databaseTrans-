import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Drawer,
  Empty,
  Input,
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
  GitBranch,
  GitMerge,
  KeyRound,
  Radar,
  RefreshCw,
  Search,
  ShieldAlert,
  Terminal,
  Zap,
} from 'lucide-react';
import {
  implicitFkApi,
  type ImplicitFkDepEdge,
  type ImplicitFkDiscoverResp,
  type ImplicitFkRelation,
  type OrphanSampleRow,
  type OrphanScanResp,
} from '../../api/implicitFkApi';
import { KpiCard, StatusPill } from '../ui/GeistUI';

export interface ImplicitFkDrawerProps {
  open: boolean;
  projectId: string;
  onClose: () => void;
  onAppliedDeps?: () => void;
}

type QuickFilter = 'ALL' | 'ACTIONABLE' | 'ORPHAN' | 'PHYSICAL';

interface OrphanPanelState {
  loading: boolean;
  data?: OrphanScanResp;
  error?: string;
  showSql?: boolean;
}

function formatPct(ratio: number): string {
  return `${(Math.max(0, Math.min(1, ratio)) * 100).toFixed(1)}%`;
}

async function copyText(text: string, successHint: string) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
    } else {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.focus();
      ta.select();
      const ok = document.execCommand('copy');
      document.body.removeChild(ta);
      if (!ok) {
        throw new Error('copy failed');
      }
    }
    message.success(successHint);
  } catch {
    message.error('复制失败，请检查浏览器剪贴板权限');
  }
}

export function ImplicitFkDrawer({
  open,
  projectId,
  onClose,
  onAppliedDeps,
}: ImplicitFkDrawerProps) {
  const [loading, setLoading] = useState(false);
  const [applying, setApplying] = useState(false);
  const [report, setReport] = useState<ImplicitFkDiscoverResp | null>(null);

  const [onlyMappedTables, setOnlyMappedTables] = useState<boolean>(true);
  const [minConfidence, setMinConfidence] = useState<number>(0.55);
  const [quickFilter, setQuickFilter] = useState<QuickFilter>('ALL');
  const [keyword, setKeyword] = useState('');

  const [selectedKeys, setSelectedKeys] = useState<string[]>([]);
  const [expandedKeys, setExpandedKeys] = useState<string[]>([]);
  const [orphanStates, setOrphanStates] = useState<Record<string, OrphanPanelState>>({});

  const reqSeqRef = useRef(0);
  const lastProjectRef = useRef<string | null>(null);
  const scopeRef = useRef<boolean>(onlyMappedTables);
  const minConfRef = useRef<number>(minConfidence);
  scopeRef.current = onlyMappedTables;
  minConfRef.current = minConfidence;

  const runDiscover = useCallback(
    async (opts?: { forceRefresh?: boolean; mappedOnly?: boolean; confidence?: number }) => {
      if (!projectId) return;
      const seq = ++reqSeqRef.current;
      const mappedFlag = opts?.mappedOnly !== undefined ? opts.mappedOnly : scopeRef.current;
      const conf = opts?.confidence !== undefined ? opts.confidence : minConfRef.current;
      const force = Boolean(opts?.forceRefresh);

      setLoading(true);
      try {
        const res = await implicitFkApi.discover(projectId, {
          sampleSize: 300,
          minConfidence: conf,
          onlyMappedTables: mappedFlag,
          forceRefresh: force,
        });
        if (seq !== reqSeqRef.current) return;
        setReport(res);
        // Auto-select all actionable non-cycle DAG edges for one-click workflow
        const autoKeys = (res.relations || [])
          .filter((r) => r.canApplyDep)
          .map((r) => r.relationKey);
        setSelectedKeys(autoKeys);
        if (force) {
          setOrphanStates({});
          message.success(
            `实时扫描完成：共扫描 ${res.totalTablesScanned} 张源表，发现 ${res.discoveredCount} 条关系（${res.elapsedMs} ms）`
          );
        }
      } catch (e: unknown) {
        if (seq !== reqSeqRef.current) return;
        message.error(e instanceof Error ? e.message : '隐式主外键嗅探失败');
      } finally {
        if (seq === reqSeqRef.current) {
          setLoading(false);
        }
      }
    },
    [projectId]
  );

  useEffect(() => {
    if (lastProjectRef.current !== projectId) {
      lastProjectRef.current = projectId;
      setReport(null);
      setSelectedKeys([]);
      setExpandedKeys([]);
      setOrphanStates({});
      setKeyword('');
      setQuickFilter('ALL');
    }
    if (open && projectId) {
      runDiscover({ forceRefresh: false });
    }
  }, [open, projectId, runDiscover]);

  const handleScopeChange = (val: string) => {
    const nextMapped = val === 'MAPPED';
    setOnlyMappedTables(nextMapped);
    setExpandedKeys([]);
    setOrphanStates({});
    runDiscover({ mappedOnly: nextMapped, forceRefresh: false });
  };

  const handleMinConfidenceChange = (val: number) => {
    setMinConfidence(val);
    runDiscover({ confidence: val, forceRefresh: false });
  };

  const runOrphanScan = useCallback(
    async (rel: ImplicitFkRelation, force = false) => {
      const key = rel.relationKey;
      const existing = orphanStates[key];
      if (!force && existing && (existing.loading || existing.data)) {
        return;
      }
      setOrphanStates((prev) => ({
        ...prev,
        [key]: { ...prev[key], loading: true, error: undefined },
      }));
      try {
        const res = await implicitFkApi.scanOrphans(projectId, {
          childTable: rel.childTable,
          childColumn: rel.childColumn,
          parentTable: rel.parentTable,
          parentColumn: rel.parentColumn,
          sampleLimit: 50,
        });
        setOrphanStates((prev) => ({
          ...prev,
          [key]: { loading: false, data: res, showSql: prev[key]?.showSql ?? false },
        }));
      } catch (e: unknown) {
        setOrphanStates((prev) => ({
          ...prev,
          [key]: {
            loading: false,
            error: e instanceof Error ? e.message : '孤儿数据扫描失败',
          },
        }));
      }
    },
    [orphanStates, projectId]
  );

  const toggleOrphanRadar = useCallback(
    (rel: ImplicitFkRelation) => {
      const key = rel.relationKey;
      const isOpen = expandedKeys.includes(key);
      if (isOpen) {
        setExpandedKeys((prev) => prev.filter((k) => k !== key));
      } else {
        setExpandedKeys((prev) => (prev.includes(key) ? prev : [...prev, key]));
        runOrphanScan(rel, false);
      }
    },
    [expandedKeys, runOrphanScan]
  );

  const selectedEdges = useMemo<ImplicitFkDepEdge[]>(() => {
    if (!report?.relations || selectedKeys.length === 0) return [];
    const selectedSet = new Set(selectedKeys);
    const seen = new Set<string>();
    const edges: ImplicitFkDepEdge[] = [];
    for (const rel of report.relations) {
      if (!selectedSet.has(rel.relationKey) || !rel.canApplyDep) continue;
      if (!rel.childJobCode || !rel.parentJobCode) continue;
      const pairKey = `${rel.childJobCode}->${rel.parentJobCode}`;
      if (seen.has(pairKey)) continue;
      seen.add(pairKey);
      edges.push({
        childJobCode: rel.childJobCode,
        parentJobCode: rel.parentJobCode,
      });
    }
    return edges;
  }, [report, selectedKeys]);

  const handleApplySelectedDeps = async () => {
    if (selectedEdges.length === 0) {
      message.info('请先勾选可补全的 DAG 依赖关系');
      return;
    }
    setApplying(true);
    try {
      const res = await implicitFkApi.applyDeps(projectId, selectedEdges);
      if (res.appliedCount > 0) {
        const extra =
          res.rejectedCount > 0 ? `（拦截 ${res.rejectedCount} 条环路/无效依赖）` : '';
        message.success(`已自动补全 ${res.appliedCount} 条 DAG 依赖关系${extra}`);
        onAppliedDeps?.();
        await runDiscover({ forceRefresh: false });
      } else if (res.rejectedCount > 0) {
        const firstReason = res.rejected[0]?.reason || '存在 DAG 环路依赖';
        message.warning(`未写入新依赖：${firstReason}`);
      } else {
        message.info(`选中的 ${res.skippedCount} 条依赖均已在 DAG 中（幂等跳过）`);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '应用 DAG 依赖失败');
    } finally {
      setApplying(false);
    }
  };

  const filteredRelations = useMemo(() => {
    const list = report?.relations || [];
    const kw = keyword.trim().toLowerCase();
    return list.filter((rel) => {
      if (quickFilter === 'ACTIONABLE' && !rel.canApplyDep) return false;
      if (quickFilter === 'ORPHAN' && rel.orphanSampleCount <= 0) return false;
      if (quickFilter === 'PHYSICAL' && !rel.physicalFk) return false;
      if (!kw) return true;
      const hay = [
        rel.childTable,
        rel.childColumn,
        rel.childTableComment,
        rel.childColumnComment,
        rel.parentTable,
        rel.parentColumn,
        rel.parentTableComment,
        rel.childJobCode,
        rel.childJobName,
        rel.parentJobCode,
        rel.parentJobName,
      ]
        .filter(Boolean)
        .join(' ')
        .toLowerCase();
      return hay.includes(kw);
    });
  }, [report, quickFilter, keyword]);

  const columns: ColumnsType<ImplicitFkRelation> = [
    {
      title: '子表外键 -> 父表主键',
      key: 'relation',
      width: 250,
      render: (_: unknown, rel: ImplicitFkRelation) => (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 4, minWidth: 0 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
            <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
              {rel.childTable}
              <span style={{ color: 'var(--text-subtle)' }}>.</span>
              <span style={{ color: 'var(--accent-blue-text)' }}>{rel.childColumn}</span>
            </span>
            <ArrowRight size={13} strokeWidth={2} color="var(--text-subtle)" />
            <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
              {rel.parentTable}
              <span style={{ color: 'var(--text-subtle)' }}>.</span>
              <span style={{ color: 'var(--status-green-text)' }}>{rel.parentColumn}</span>
            </span>
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
            {rel.physicalFk ? (
              <StatusPill tone="neutral">物理外键</StatusPill>
            ) : (
              <StatusPill tone="violet">隐式推断</StatusPill>
            )}
            {rel.selfReference && <StatusPill tone="amber">自引用</StatusPill>}
            {rel.matchReason && (
              <span
                style={{
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-muted)',
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                  maxWidth: 180,
                }}
                title={rel.matchReason}
              >
                {rel.matchReason}
              </span>
            )}
          </div>
        </div>
      ),
    },
    {
      title: '关联任务与 DAG 状态',
      key: 'dag',
      width: 200,
      render: (_: unknown, rel: ImplicitFkRelation) => {
        const hasBothJobs = Boolean(rel.childJobCode && rel.parentJobCode);
        const isSameJob = Boolean(
          rel.childJobCode && rel.parentJobCode && rel.childJobCode === rel.parentJobCode
        );
        return (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            {isSameJob ? (
              <div
                className="mono"
                style={{
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-secondary)',
                  display: 'flex',
                  alignItems: 'center',
                  gap: 4,
                  flexWrap: 'wrap',
                }}
              >
                <Tooltip title={rel.childJobName || rel.childJobCode}>
                  <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                    {rel.childJobCode}
                  </span>
                </Tooltip>
                <span style={{ color: 'var(--text-subtle)' }}>（合表同任务）</span>
              </div>
            ) : hasBothJobs ? (
              <div
                className="mono"
                style={{
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-secondary)',
                  display: 'flex',
                  alignItems: 'center',
                  gap: 4,
                  flexWrap: 'wrap',
                }}
              >
                <Tooltip title={rel.childJobName || rel.childJobCode}>
                  <span>{rel.childJobCode}</span>
                </Tooltip>
                <span style={{ color: 'var(--text-subtle)' }}>依赖</span>
                <Tooltip title={rel.parentJobName || rel.parentJobCode}>
                  <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                    {rel.parentJobCode}
                  </span>
                </Tooltip>
              </div>
            ) : (
              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                {rel.childJobCode ? `子任务 ${rel.childJobCode}（父表未建任务）` : '尚未建立双端任务'}
              </span>
            )}
            <div>
              {rel.selfReference ? (
                <StatusPill tone="neutral">同表层级，无需 DAG 边</StatusPill>
              ) : isSameJob ? (
                <StatusPill tone="green" dot>
                  同任务合表关联（无需 DAG 边）
                </StatusPill>
              ) : rel.alreadyInDag ? (
                <StatusPill tone="green" dot>
                  已在 DAG 中
                </StatusPill>
              ) : rel.wouldCreateCycle ? (
                <StatusPill tone="red" dot>
                  会形成环路（已拦截）
                </StatusPill>
              ) : rel.canApplyDep ? (
                <StatusPill tone="blue" dot>
                  可自动补全 DAG
                </StatusPill>
              ) : (
                <StatusPill tone="neutral">未关联完整任务</StatusPill>
              )}
            </div>
          </div>
        );
      },
    },
    {
      title: '置信度 / 采样包含率',
      key: 'confidence',
      width: 145,
      sorter: (a, b) => a.confidence - b.confidence,
      render: (_: unknown, rel: ImplicitFkRelation) => {
        const pct = Math.round(rel.confidence * 100);
        const barColor =
          rel.confidence >= 0.85
            ? 'var(--status-green)'
            : rel.confidence >= 0.65
              ? 'var(--accent-blue)'
              : 'var(--status-amber)';
        return (
          <Tooltip
            title={`综合置信度 ${formatPct(rel.confidence)} = 命名语义 ${formatPct(rel.namingScore)} × 45% + 数据包含率 ${formatPct(rel.inclusionRatio)} × 55%（去重采样 ${rel.sampleChildDistinct} 个子键值，命中 ${rel.matchedSampleCount} 个）`}
          >
            <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'baseline',
                  justifyContent: 'space-between',
                  gap: 6,
                }}
              >
                <span className="mono" style={{ fontWeight: 650, color: 'var(--text-primary)' }}>
                  {formatPct(rel.confidence)}
                </span>
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  包含 {formatPct(rel.inclusionRatio)}
                </span>
              </div>
              <div
                style={{
                  height: 4,
                  width: '100%',
                  background: 'var(--border-default)',
                  borderRadius: 999,
                  overflow: 'hidden',
                }}
              >
                <div
                  style={{
                    height: '100%',
                    width: `${Math.min(100, Math.max(4, pct))}%`,
                    background: barColor,
                    borderRadius: 999,
                  }}
                />
              </div>
              <span className="mono" style={{ fontSize: 11, color: 'var(--text-subtle)' }}>
                采样 {rel.sampleChildDistinct} 值 · 命名 {formatPct(rel.namingScore)}
              </span>
            </div>
          </Tooltip>
        );
      },
    },
    {
      title: '孤儿数据风险',
      key: 'orphan',
      width: 135,
      sorter: (a, b) => a.orphanRatio - b.orphanRatio,
      render: (_: unknown, rel: ImplicitFkRelation) => {
        if (rel.orphanSampleCount <= 0) {
          return (
            <StatusPill tone="green" dot>
              0 孤儿样本
            </StatusPill>
          );
        }
        const preview = (rel.sampleOrphanValues || []).slice(0, 4).join(', ');
        return (
          <Tooltip
            title={
              preview
                ? `采样发现 ${rel.orphanSampleCount} 个未命中父表的孤儿外键值，示例：${preview}`
                : `采样发现 ${rel.orphanSampleCount} 个孤儿外键值`
            }
          >
            <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
              <StatusPill tone="red" dot mono>
                {formatPct(rel.orphanRatio)} ({rel.orphanSampleCount} 键)
              </StatusPill>
              {preview && (
                <span
                  className="mono"
                  style={{
                    fontSize: 11,
                    color: 'var(--status-red-text)',
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                    maxWidth: 120,
                  }}
                >
                  例: {preview}
                </span>
              )}
            </div>
          </Tooltip>
        );
      },
    },
    {
      title: '推荐 ID 映射表达式',
      key: 'expr',
      width: 215,
      render: (_: unknown, rel: ImplicitFkRelation) => (
        <div style={{ display: 'flex', alignItems: 'center', gap: 4, minWidth: 0 }}>
          <code
            className="code-inline"
            style={{
              flex: 1,
              minWidth: 0,
              maxWidth: 170,
              overflow: 'hidden',
              textOverflow: 'ellipsis',
              whiteSpace: 'nowrap',
              display: 'inline-block',
              padding: '2px 6px',
              borderRadius: 4,
              background: 'var(--bg-subtle)',
              border: '1px solid var(--border-default)',
              color: 'var(--text-primary)',
            }}
            title={rel.recommendedIdLookupExpr}
          >
            {rel.recommendedIdLookupExpr}
          </code>
          <Tooltip title="复制表达式">
            <Button
              size="small"
              type="text"
              style={{ flexShrink: 0 }}
              icon={<Copy size={13} strokeWidth={1.8} />}
              onClick={() => copyText(rel.recommendedIdLookupExpr, '已复制 idLookup 表达式')}
            />
          </Tooltip>
        </div>
      ),
    },
    {
      title: '操作',
      key: 'action',
      width: 105,
      fixed: 'right',
      render: (_: unknown, rel: ImplicitFkRelation) => {
        const isExpanded = expandedKeys.includes(rel.relationKey);
        const orphanState = orphanStates[rel.relationKey];
        return (
          <Button
            size="small"
            type={isExpanded ? 'primary' : 'default'}
            loading={orphanState?.loading}
            icon={<Radar size={13} strokeWidth={1.8} />}
            onClick={() => toggleOrphanRadar(rel)}
          >
            孤儿雷达
          </Button>
        );
      },
    },
  ];

  const renderOrphanExpandedRow = (rel: ImplicitFkRelation) => {
    const state = orphanStates[rel.relationKey];
    if (!state || state.loading) {
      return (
        <div
          style={{
            padding: '18px 20px',
            background: 'var(--bg-canvas)',
            border: '1px solid var(--border-default)',
            borderRadius: 'var(--radius-md)',
            display: 'flex',
            alignItems: 'center',
            gap: 10,
          }}
        >
          <Spin size="small" />
          <span style={{ color: 'var(--text-muted)', fontSize: 'var(--fs-xs)' }}>
            正在执行源库反连接实扫（LEFT JOIN ... WHERE p.{rel.parentColumn} IS NULL）...
          </span>
        </div>
      );
    }

    if (state.error) {
      return (
        <Alert
          type="error"
          showIcon
          message="孤儿数据实扫失败"
          description={state.error}
          action={
            <Button size="small" onClick={() => runOrphanScan(rel, true)}>
              重试
            </Button>
          }
        />
      );
    }

    const data = state.data;
    if (!data) return null;

    const pkCols = data.primaryKeyColumns || [];
    const sampleCols: ColumnsType<OrphanSampleRow> = [
      ...pkCols.map((pk) => ({
        title: `子表主键 (${pk})`,
        key: `pk_${pk}`,
        width: 160,
        render: (_: unknown, r: OrphanSampleRow) => (
          <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
            {r.primaryKeys?.[pk] ?? '-'}
          </span>
        ),
      })),
      {
        title: `孤儿外键值 (${data.childColumn})`,
        dataIndex: 'fkValue',
        key: 'fkValue',
        render: (val: string) => (
          <StatusPill tone="red" mono>
            {val}
          </StatusPill>
        ),
      },
      {
        title: '诊断说明',
        key: 'diag',
        render: (_: unknown, r: OrphanSampleRow) => (
          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
            父表 <span className="mono">{data.parentTable}.{data.parentColumn}</span> 中不存在值{' '}
            <span className="mono">{r.fkValue}</span>，迁移新库时若启用外键或严格 idLookup 将触发断链
          </span>
        ),
      },
    ];

    return (
      <div
        style={{
          padding: 14,
          background: 'var(--bg-canvas)',
          border: '1px solid var(--border-default)',
          borderRadius: 'var(--radius-md)',
          display: 'flex',
          flexDirection: 'column',
          gap: 12,
        }}
      >
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            flexWrap: 'wrap',
            gap: 8,
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            {data.orphanRowCount > 0 ? (
              <ShieldAlert size={16} strokeWidth={2} color="var(--status-red)" />
            ) : (
              <CheckCircle2 size={16} strokeWidth={2} color="var(--status-green)" />
            )}
            <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
              孤儿雷达实扫结果
            </span>
            <StatusPill tone={data.orphanRowCount > 0 ? 'red' : 'green'} dot mono>
              孤儿记录 {data.orphanRowCount.toLocaleString()}
              {data.countCapped ? '+' : ''} 行
            </StatusPill>
            <StatusPill tone="neutral" mono>
              涉及 {data.distinctOrphanKeyCount.toLocaleString()} 个断链键值
            </StatusPill>
            <StatusPill tone="neutral" mono>
              耗时 {data.elapsedMs} ms
            </StatusPill>
          </div>
          <Space size={8}>
            <Button
              size="small"
              icon={<Terminal size={12} strokeWidth={1.8} />}
              onClick={() =>
                setOrphanStates((prev) => ({
                  ...prev,
                  [rel.relationKey]: {
                    ...prev[rel.relationKey],
                    showSql: !prev[rel.relationKey]?.showSql,
                  },
                }))
              }
            >
              {state.showSql ? '隐藏检测 SQL' : '查看检测 SQL'}
            </Button>
            <Button
              size="small"
              icon={<RefreshCw size={12} strokeWidth={1.8} />}
              onClick={() => runOrphanScan(rel, true)}
            >
              重新实扫
            </Button>
          </Space>
        </div>

        {state.showSql && data.sampleSql && (
          <div
            style={{
              borderRadius: 'var(--radius-sm)',
              overflow: 'hidden',
              border: '1px solid var(--terminal-border)',
              background: 'var(--terminal-bg)',
            }}
          >
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                padding: '6px 10px',
                borderBottom: '1px solid var(--terminal-border)',
                color: 'var(--terminal-fg)',
                fontSize: 'var(--fs-xs)',
              }}
            >
              <span className="mono" style={{ opacity: 0.78 }}>
                孤儿反连接检测 SQL
              </span>
              <Button
                size="small"
                type="text"
                style={{
                  color: 'var(--terminal-fg)',
                  height: 24,
                  padding: '0 8px',
                }}
                icon={<Copy size={12} />}
                onClick={() => copyText(data.sampleSql, '已复制孤儿检测 SQL')}
              >
                复制 SQL
              </Button>
            </div>
            <div
              className="terminal-box mono"
              style={{
                padding: '10px 12px',
                border: 'none',
                borderRadius: 0,
                fontSize: 'var(--fs-xs)',
                lineHeight: 1.55,
                whiteSpace: 'pre-wrap',
                wordBreak: 'break-all',
              }}
            >
              {data.sampleSql}
            </div>
          </div>
        )}

        {data.orphanRowCount === 0 ? (
          <div
            style={{
              padding: '10px 12px',
              borderRadius: 'var(--radius-sm)',
              background: 'var(--status-green-soft)',
              border: '1px solid var(--status-green-border)',
              color: 'var(--status-green-text)',
              fontSize: 'var(--fs-xs)',
              display: 'flex',
              alignItems: 'center',
              gap: 8,
            }}
          >
            <CheckCircle2 size={14} />
            <span>
              老库全量反连接实扫未发现孤儿外键记录，<span className="mono">{data.childTable}.{data.childColumn}</span> 到{' '}
              <span className="mono">{data.parentTable}.{data.parentColumn}</span> 引用完整性 100% 正常。
            </span>
          </div>
        ) : (
          <Table<OrphanSampleRow>
            size="small"
            pagination={{ pageSize: 8, hideOnSinglePage: true }}
            rowKey={(r, idx) => `${r.fkValue}_${idx}`}
            dataSource={data.samples}
            columns={sampleCols}
          />
        )}
      </div>
    );
  };

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width={1180}
      destroyOnClose={false}
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
          <div
            style={{
              width: 28,
              height: 28,
              borderRadius: 7,
              background: 'var(--brand-primary)',
              color: '#ffffff',
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              flexShrink: 0,
            }}
          >
            <GitBranch size={15} strokeWidth={2} />
          </div>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <span style={{ fontWeight: 650, color: 'var(--text-primary)' }}>
                隐式主外键自动嗅探与孤儿数据雷达
              </span>
              {report?.sourceSchema && (
                <StatusPill tone="neutral" mono>
                  {report.sourceDbType ? `${report.sourceDbType} · ` : ''}
                  {report.sourceSchema}
                </StatusPill>
              )}
              {report && (
                <StatusPill tone={report.fromCache ? 'green' : 'blue'} dot>
                  {report.fromCache ? '指纹缓存命中' : '实时两阶段采样'}
                </StatusPill>
              )}
            </div>
            <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 400, color: 'var(--text-muted)' }}>
              基于表结构语义召回与并发单表去重采样，自动识别无物理外键的隐式父子关系，一键补全 DAG 拓扑并预警老库孤儿记录
            </span>
          </div>
        </div>
      }
      extra={
        <Space size={8}>
          <Button
            icon={<RefreshCw size={14} strokeWidth={1.8} />}
            loading={loading}
            onClick={() => runDiscover({ forceRefresh: true })}
          >
            刷新扫描
          </Button>
          <Button
            type="primary"
            icon={<GitMerge size={14} strokeWidth={1.8} />}
            loading={applying}
            disabled={selectedEdges.length === 0}
            onClick={handleApplySelectedDeps}
          >
            一键应用勾选依赖到 DAG ({selectedEdges.length})
          </Button>
        </Space>
      }
    >
      {/* 4-cell Geist KPI Grid */}
      <div className="geist-kpi-grid" style={{ marginBottom: 14 }}>
        <KpiCard
          label="发现隐式/物理关系数"
          value={report ? report.discoveredCount.toLocaleString() : '-'}
          sub={
            report
              ? `扫描 ${report.totalTablesScanned} 表 · 采样查询 ${report.samplingQueryCount} 次`
              : '等待扫描'
          }
          icon={<KeyRound size={15} strokeWidth={1.8} />}
          dotTone="blue"
        />
        <KpiCard
          label="可自动补全 DAG 依赖"
          value={report ? report.actionableDepCount.toLocaleString() : '-'}
          sub={
            report
              ? `已有 ${report.alreadyInDagCount} 条关系在当前 DAG 中`
              : '含环路检测保护'
          }
          icon={<GitMerge size={15} strokeWidth={1.8} />}
          valueTone={report && report.actionableDepCount > 0 ? 'green' : 'default'}
          dotTone="green"
        />
        <KpiCard
          label="含孤儿风险关系数"
          value={report ? report.orphanRiskCount.toLocaleString() : '-'}
          sub={
            report && report.orphanRiskCount > 0
              ? '建议点击「孤儿雷达」核查老库断链记录'
              : '采样未发现明显孤儿断链'
          }
          icon={<AlertTriangle size={15} strokeWidth={1.8} />}
          valueTone={report && report.orphanRiskCount > 0 ? 'red' : 'default'}
          dotTone={report && report.orphanRiskCount > 0 ? 'red' : 'neutral'}
        />
        <KpiCard
          label="扫描耗时"
          value={report ? `${report.elapsedMs.toLocaleString()} ms` : '-'}
          sub={
            report
              ? report.fromCache
                ? '5 分钟内存指纹缓存毫秒返回'
                : `候选 ${report.phase1CandidateCount} 对 · IN 回表 ${report.inVerificationQueryCount} 次`
              : '并发只读采样'
          }
          icon={<Zap size={15} strokeWidth={1.8} />}
          dotTone="neutral"
        />
      </div>

      {report?.tableListTruncated && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 12 }}
          message="当前源 Schema 表数量较多，已优先对已建任务表与高行数表（前 250 张）完成嗅探；建议切换「仅看已建任务表」聚焦核心迁移链路。"
        />
      )}

      {/* Filter & Controls Toolbar */}
      <div
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: 10,
          padding: '10px 12px',
          marginBottom: 12,
          background: 'var(--bg-surface)',
          border: '1px solid var(--border-default)',
          borderRadius: 'var(--radius-md)',
        }}
      >
        <Space size={10} wrap>
          <Segmented
            size="small"
            value={onlyMappedTables ? 'MAPPED' : 'ALL'}
            onChange={(v) => handleScopeChange(String(v))}
            options={[
              {
                value: 'MAPPED',
                label: (
                  <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                    <Database size={12} />
                    仅看已建任务表
                  </span>
                ),
              },
              { value: 'ALL', label: '全部源表' },
            ]}
          />
          <Segmented
            size="small"
            value={quickFilter}
            onChange={(v) => setQuickFilter(v as QuickFilter)}
            options={[
              { value: 'ALL', label: `全部 (${report?.discoveredCount ?? 0})` },
              { value: 'ACTIONABLE', label: `可补全 DAG (${report?.actionableDepCount ?? 0})` },
              { value: 'ORPHAN', label: `含孤儿风险 (${report?.orphanRiskCount ?? 0})` },
              { value: 'PHYSICAL', label: `物理外键 (${report?.physicalFkCount ?? 0})` },
            ]}
          />
        </Space>

        <Space size={8} wrap>
          <Select
            size="small"
            style={{ width: 136 }}
            value={minConfidence}
            onChange={handleMinConfidenceChange}
            options={[
              { value: 0.45, label: '置信度 ≥ 45%' },
              { value: 0.55, label: '置信度 ≥ 55%' },
              { value: 0.70, label: '置信度 ≥ 70%' },
              { value: 0.85, label: '置信度 ≥ 85%' },
            ]}
          />
          <Input
            allowClear
            size="small"
            style={{ width: 220 }}
            prefix={<Search size={13} color="var(--text-subtle)" />}
            placeholder="搜索表名、列名或任务编码..."
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
          />
        </Space>
      </div>

      {/* Relations Table with Inline Expandable Orphan Radar */}
      <Table<ImplicitFkRelation>
        size="small"
        rowKey="relationKey"
        loading={loading}
        dataSource={filteredRelations}
        columns={columns}
        scroll={{ x: 1050 }}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={
                onlyMappedTables
                  ? '当前已建任务源表中未发现满足置信度阈值的隐式主外键关系，可尝试切换「全部源表」或调低置信度阈值'
                  : '未发现满足当前筛选条件的隐式主外键关系'
              }
            />
          ),
        }}
        rowSelection={{
          selectedRowKeys: selectedKeys,
          preserveSelectedRowKeys: true,
          onChange: (keys) => setSelectedKeys(keys.map(String)),
          getCheckboxProps: (rel: ImplicitFkRelation) => ({
            disabled: !rel.canApplyDep,
          }),
        }}
        expandable={{
          expandedRowKeys: expandedKeys,
          onExpand: (expanded, rel) => {
            if (expanded) {
              setExpandedKeys((prev) =>
                prev.includes(rel.relationKey) ? prev : [...prev, rel.relationKey]
              );
              runOrphanScan(rel, false);
            } else {
              setExpandedKeys((prev) => prev.filter((k) => k !== rel.relationKey));
            }
          },
          expandedRowRender: renderOrphanExpandedRow,
        }}
        pagination={{
          pageSize: 15,
          showSizeChanger: true,
          pageSizeOptions: [15, 30, 50],
          showTotal: (t) => `共 ${t.toLocaleString()} 条关系`,
        }}
      />
    </Drawer>
  );
}

export default ImplicitFkDrawer;
