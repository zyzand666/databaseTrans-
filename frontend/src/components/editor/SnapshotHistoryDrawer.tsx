import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Button,
  Drawer,
  Empty,
  Input,
  Popconfirm,
  Segmented,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tabs,
  Tooltip,
  Typography,
  message,
} from 'antd';
import {
  ArrowLeftRight,
  ArrowRight,
  Check,
  ChevronDown,
  ChevronRight,
  Copy,
  FileText,
  GitCompare,
  GitPullRequestArrow,
  RotateCcw,
  Search,
} from 'lucide-react';
import type { FieldMappingSpec, MappingJobDsl, MigMappingSnapshot, TargetTableSpec } from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import {
  buildSemanticDslDiff,
  formatFieldShort,
  generateSemanticDiffMarkdown,
  type DiffToken,
  type FieldSemanticDiff,
  type TargetGroupSemanticDiff,
} from './snapshotSemanticDiff';

const { Text } = Typography;

interface SnapshotHistoryDrawerProps {
  open: boolean;
  loading?: boolean;
  snapshots: MigMappingSnapshot[];
  currentVersion?: number;
  currentDsl?: MappingJobDsl | null;
  onClose: () => void;
  onRollback: (snapshot: MigMappingSnapshot) => Promise<void>;
  onCherryPickPatch?: (updater: (draft: MappingJobDsl) => MappingJobDsl, summaryMsg: string) => void;
}

const SOURCE_MODE_LABELS: Record<string, string> = {
  SINGLE: '单表迁移',
  JOIN: '多表关联 (JOIN)',
  UNION: '纵向合并 (UNION ALL)',
  CUSTOM_SQL: '自定义 SQL',
};

const FIELD_MODE_LABELS: Record<string, string> = {
  DIRECT: '源字段',
  TRANSFORM: '源字段',
  DICT: '字典翻译',
  EXPR: '自定义公式',
  CONST: '固定常量',
};

const PK_MODE_LABELS: Record<string, string> = {
  KEEP_SOURCE: '沿用老表 ID',
  ALLOC_AUTO_INC: '重新生成自增 ID',
  EXPR: '按公式自定义',
};

const PRE_CLEAN_LABELS: Record<string, string> = {
  NONE: '保留原数据并追加',
  TRUNCATE: '先清空目标表',
};

function safeParseDsl(raw?: string): MappingJobDsl | null {
  if (!raw) return null;
  try {
    return JSON.parse(raw) as MappingJobDsl;
  } catch {
    return null;
  }
}

function summarizeDsl(dsl: MappingJobDsl | null) {
  if (!dsl) return { targetCount: 0, fieldCount: 0, hasCond: false, hasExplode: false };
  const targets = dsl.targets || [];
  let fieldCount = 0;
  let hasCond = false;
  let hasExplode = false;
  for (const t of targets) {
    fieldCount += t.fieldMappings?.length || 0;
    const rc = (t.routeCondition || '').trim();
    if (rc && rc.toLowerCase() !== 'true') hasCond = true;
    if (t.rowExplode?.enabled) hasExplode = true;
  }
  return { targetCount: targets.length, fieldCount, hasCond, hasExplode };
}

function InlineTokenDiff({ tokens }: { tokens: DiffToken[] }) {
  return (
    <div className="sem-token-diff mono">
      {tokens.map((tok, i) => (
        <span
          key={i}
          className={
            tok.type === 'removed'
              ? 'sem-tok-del'
              : tok.type === 'added'
                ? 'sem-tok-add'
                : 'sem-tok-same'
          }
        >
          {tok.text}
        </span>
      ))}
    </div>
  );
}

async function copyTextSafe(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
    } else {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      document.body.removeChild(ta);
    }
    return true;
  } catch {
    return false;
  }
}

export default function SnapshotHistoryDrawer({
  open,
  loading = false,
  snapshots,
  currentVersion,
  currentDsl,
  onClose,
  onRollback,
  onCherryPickPatch,
}: SnapshotHistoryDrawerProps) {
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [viewTab, setViewTab] = useState<'diff' | 'summary' | 'json'>('diff');
  const [diffBaseMode, setDiffBaseMode] = useState<'current' | 'snapshot'>('current');
  const [compareSnapId, setCompareSnapId] = useState<string | null>(null);
  const [swapSnapshotOrder, setSwapSnapshotOrder] = useState(false);
  const [activeTargetIdx, setActiveTargetIdx] = useState(0);
  const [rollingBackId, setRollingBackId] = useState<string | null>(null);

  // Semantic Diff filter states
  const [diffFilter, setDiffFilter] = useState<'all' | 'added' | 'removed' | 'modified' | 'policy'>('all');
  const [diffSearch, setDiffSearch] = useState('');
  const [showUnchanged, setShowUnchanged] = useState(false);
  const [collapsedGroups, setCollapsedGroups] = useState<Record<string, boolean>>({});
  const [justPickedKey, setJustPickedKey] = useState<string | null>(null);

  useEffect(() => {
    if (open && snapshots.length > 0) {
      setSelectedId((prev) => (prev && snapshots.some((s) => s.id === prev) ? prev : snapshots[0].id));
      setActiveTargetIdx(0);
    }
  }, [open, snapshots]);

  // Lazy on-demand JSON.parse cache (avoids synchronously parsing megabytes of historical snapshots before first paint)
  const parsedCacheRef = useRef<Map<string, { raw: string; parsed: MappingJobDsl | null }>>(new Map());
  const getParsedDsl = useCallback((snap: MigMappingSnapshot | null | undefined): MappingJobDsl | null => {
    if (!snap) return null;
    const hit = parsedCacheRef.current.get(snap.id);
    if (hit && hit.raw === snap.dslJson) {
      return hit.parsed;
    }
    const parsed = safeParseDsl(snap.dslJson);
    if (parsedCacheRef.current.size > 120) {
      parsedCacheRef.current.clear();
    }
    parsedCacheRef.current.set(snap.id, { raw: snap.dslJson, parsed });
    return parsed;
  }, []);

  const selectedIdx = useMemo(() => {
    const idx = snapshots.findIndex((s) => s.id === selectedId);
    return idx >= 0 ? idx : 0;
  }, [snapshots, selectedId]);

  const selectedSnap = snapshots[selectedIdx] || null;
  const selectedDsl = useMemo(() => getParsedDsl(selectedSnap), [getParsedDsl, selectedSnap]);

  const defaultPrevSnap = useMemo(() => {
    if (!selectedSnap) return null;
    return snapshots[selectedIdx + 1] || snapshots.find((s) => s.id !== selectedSnap.id) || null;
  }, [snapshots, selectedIdx, selectedSnap]);

  useEffect(() => {
    if (!selectedSnap) {
      setCompareSnapId(null);
      return;
    }
    setCompareSnapId((prev) => {
      if (prev && prev !== selectedSnap.id && snapshots.some((s) => s.id === prev)) {
        return prev;
      }
      return defaultPrevSnap?.id || null;
    });
  }, [selectedSnap, defaultPrevSnap, snapshots]);

  const compareSnap = useMemo(
    () => (compareSnapId ? snapshots.find((s) => s.id === compareSnapId) || defaultPrevSnap : defaultPrevSnap),
    [snapshots, compareSnapId, defaultPrevSnap]
  );

  // Only pretty-print DSL JSON when user actually views the JSON tab
  const formattedJson = useMemo(() => {
    if (viewTab !== 'json' || !selectedSnap) return '';
    if (selectedDsl) return JSON.stringify(selectedDsl, null, 2);
    return selectedSnap.dslJson || '';
  }, [viewTab, selectedSnap, selectedDsl]);

  const diffContext = useMemo(() => {
    if (diffBaseMode === 'snapshot' && selectedSnap && compareSnap) {
      const olderFirst = compareSnap.version < selectedSnap.version;
      const baseLeft = olderFirst ? compareSnap : selectedSnap;
      const baseRight = olderFirst ? selectedSnap : compareSnap;
      const leftSnap = swapSnapshotOrder ? baseRight : baseLeft;
      const rightSnap = swapSnapshotOrder ? baseLeft : baseRight;
      return {
        isComparingCurrent: false,
        leftLabel: `历史快照 v${leftSnap.version}`,
        rightLabel: `历史快照 v${rightSnap.version}`,
        leftDsl: getParsedDsl(leftSnap),
        rightDsl: getParsedDsl(rightSnap),
      };
    }
    return {
      isComparingCurrent: true,
      leftLabel: selectedSnap ? `历史快照 v${selectedSnap.version}` : '历史快照',
      rightLabel: '当前编辑器草稿',
      leftDsl: selectedDsl,
      rightDsl: currentDsl || null,
    };
  }, [diffBaseMode, selectedSnap, compareSnap, swapSnapshotOrder, getParsedDsl, selectedDsl, currentDsl]);

  const semanticDiffWithCurrent = useMemo(
    () => buildSemanticDslDiff(selectedDsl, currentDsl || null),
    [selectedDsl, currentDsl]
  );

  // Reuse semanticDiffWithCurrent when comparing against current editor draft (eliminates duplicate O(m*n) LCS diff)
  const semanticDiff = useMemo(
    () =>
      diffContext.isComparingCurrent
        ? semanticDiffWithCurrent
        : buildSemanticDslDiff(diffContext.leftDsl, diffContext.rightDsl),
    [diffContext.isComparingCurrent, diffContext.leftDsl, diffContext.rightDsl, semanticDiffWithCurrent]
  );

  const isIdenticalToCurrent = Boolean(
    selectedDsl && currentDsl && semanticDiffWithCurrent.summary.totalChanges === 0
  );

  const canCherryPick = Boolean(diffContext.isComparingCurrent && onCherryPickPatch);

  const handleCherryPick = (
    key: string,
    updater: ((draft: MappingJobDsl) => MappingJobDsl) | undefined,
    desc: string
  ) => {
    if (!updater || !onCherryPickPatch) return;
    onCherryPickPatch(updater, desc);
    setJustPickedKey(key);
    window.setTimeout(() => setJustPickedKey((prev) => (prev === key ? null : prev)), 1600);
  };

  const handleCopyJson = async () => {
    const ok = await copyTextSafe(formattedJson);
    if (ok) message.success('已复制该版本 JSON 配置');
    else message.error('复制失败，请手动选中复制');
  };

  const handleCopyMarkdownReport = async () => {
    const md = generateSemanticDiffMarkdown(
      currentDsl?.jobName || selectedDsl?.jobName || '迁移任务',
      diffContext.leftLabel,
      diffContext.rightLabel,
      semanticDiff
    );
    const ok = await copyTextSafe(md);
    if (ok) message.success('已复制 Markdown 变更评审单到剪贴板');
    else message.error('复制失败');
  };

  const handleConfirmRollback = async (snap: MigMappingSnapshot) => {
    setRollingBackId(snap.id);
    try {
      await onRollback(snap);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '回滚历史版本失败');
    } finally {
      setRollingBackId(null);
    }
  };

  // Filter global changes and target groups
  const kw = diffSearch.trim().toLowerCase();

  const visibleGlobalChanges = useMemo(() => {
    if (diffFilter === 'added' || diffFilter === 'removed' || diffFilter === 'modified') {
      return [];
    }
    return semanticDiff.globalChanges.filter((g) => {
      if (!kw) return true;
      return (
        g.label.toLowerCase().includes(kw) ||
        g.section.toLowerCase().includes(kw) ||
        g.leftText.toLowerCase().includes(kw) ||
        g.rightText.toLowerCase().includes(kw)
      );
    });
  }, [semanticDiff.globalChanges, diffFilter, kw]);

  const visibleTargetGroups = useMemo(() => {
    return semanticDiff.targetGroups
      .map((tg) => {
        const filteredPolicies =
          diffFilter === 'added' || diffFilter === 'removed' || diffFilter === 'modified'
            ? []
            : tg.policyChanges.filter((p) => {
                if (!kw) return true;
                return (
                  p.label.toLowerCase().includes(kw) ||
                  p.leftText.toLowerCase().includes(kw) ||
                  p.rightText.toLowerCase().includes(kw) ||
                  tg.displayName.toLowerCase().includes(kw)
                );
              });

        const filteredFields =
          diffFilter === 'policy'
            ? []
            : tg.fieldDiffs.filter((f) => {
                if (f.status === 'unchanged' && !showUnchanged) return false;
                if (diffFilter === 'added' && f.status !== 'added') return false;
                if (diffFilter === 'removed' && f.status !== 'removed') return false;
                if (diffFilter === 'modified' && f.status !== 'modified') return false;
                if (kw) {
                  return (
                    f.targetCol.toLowerCase().includes(kw) ||
                    tg.displayName.toLowerCase().includes(kw) ||
                    formatFieldShort(f.leftSpec).toLowerCase().includes(kw) ||
                    formatFieldShort(f.rightSpec).toLowerCase().includes(kw)
                  );
                }
                return true;
              });

        return {
          ...tg,
          visiblePolicies: filteredPolicies,
          visibleFields: filteredFields,
        };
      })
      .filter(
        (tg) =>
          tg.visiblePolicies.length > 0 ||
          tg.visibleFields.length > 0 ||
          (diffFilter === 'all' && (tg.status === 'added' || tg.status === 'removed'))
      );
  }, [semanticDiff.targetGroups, diffFilter, showUnchanged, kw]);

  const renderFieldStatusPill = (status: FieldSemanticDiff['status']) => {
    const map: Record<FieldSemanticDiff['status'], { tone: PillTone; label: string }> = {
      added: { tone: 'green', label: diffContext.isComparingCurrent ? '当前新增' : '+ 新增' },
      removed: { tone: 'red', label: diffContext.isComparingCurrent ? '当前已删' : '- 删除' },
      modified: { tone: 'amber', label: '~ 规则变更' },
      unchanged: { tone: 'neutral', label: '未变更' },
    };
    const cfg = map[status];
    return <StatusPill tone={cfg.tone}>{cfg.label}</StatusPill>;
  };

  const renderTargetDetail = (t: TargetTableSpec) => {
    const cond = (t.routeCondition || '').trim();
    const hasCond = Boolean(cond && cond.toLowerCase() !== 'true');
    return (
      <div>
        <div className="snap-meta-grid">
          <div>
            <span className="snap-meta-label">目标表</span>
            <span className="mono" style={{ fontWeight: 600 }}>{t.table || '（未指定）'}</span>
          </div>
          <div>
            <span className="snap-meta-label">主键处理</span>
            <span>{PK_MODE_LABELS[t.pkStrategy?.mode] || t.pkStrategy?.mode || '沿用老表 ID'}</span>
          </div>
          <div>
            <span className="snap-meta-label">写入前处理</span>
            <span>{PRE_CLEAN_LABELS[t.writeStrategy?.preCleanMode] || t.writeStrategy?.preCleanMode || '保留追加'}</span>
          </div>
          <div>
            <span className="snap-meta-label">条件写入</span>
            {hasCond ? (
              <span className="code-inline">{cond}</span>
            ) : (
              <span style={{ color: 'var(--text-muted)' }}>true（全部写入）</span>
            )}
          </div>
          {t.rowExplode?.enabled && (
            <div style={{ gridColumn: '1 / -1' }}>
              <span className="snap-meta-label">一列拆多行</span>
              <span className="code-inline">
                {t.rowExplode.sourceCols?.join(', ')} 按「{t.rowExplode.delimiter}」拆分为别名 {t.rowExplode.itemAlias || 'item'}
              </span>
            </div>
          )}
        </div>

        <Table
          size="small"
          rowKey={(_, idx) => String(idx)}
          pagination={false}
          scroll={{ x: 'max-content', y: 360 }}
          dataSource={t.fieldMappings || []}
          locale={{ emptyText: '该目标表尚未配置字段映射' }}
          columns={[
            {
              title: '目标列',
              dataIndex: 'targetCol',
              width: 170,
              render: (v: string) => <span className="mono" style={{ fontWeight: 600 }}>{v}</span>,
            },
            {
              title: '取值方式',
              dataIndex: 'mode',
              width: 100,
              render: (m: string) => (
                <StatusPill tone={m === 'EXPR' ? 'violet' : m === 'DICT' ? 'blue' : m === 'CONST' ? 'amber' : 'neutral'}>
                  {FIELD_MODE_LABELS[m] || m}
                </StatusPill>
              ),
            },
            {
              title: '来源列 / 公式 / 常量',
              width: 240,
              render: (_: unknown, fm: FieldMappingSpec) => {
                if (fm.mode === 'EXPR') return <span className="code-inline">{fm.expr || '(空)'}</span>;
                if (fm.mode === 'CONST') return <span className="mono">{fm.constVal ?? ''}</span>;
                return <span className="mono">{fm.sourceCol || '（未映射）'}</span>;
              },
            },
            {
              title: '清洗 / 字典',
              width: 160,
              render: (_: unknown, fm: FieldMappingSpec) => {
                if (fm.mode === 'DICT') {
                  return (
                    <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                      {fm.dictCode || '-'}
                      {fm.defaultVal ? ` (默认:${fm.defaultVal})` : ''}
                    </span>
                  );
                }
                if (fm.transforms && fm.transforms.length > 0) {
                  return <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>{fm.transforms.join(', ')}</span>;
                }
                return <span style={{ color: 'var(--text-subtle)' }}>—</span>;
              },
            },
            {
              title: '超长处理',
              dataIndex: 'onExceedLen',
              width: 92,
              render: (v: string) => (v === 'TRUNCATE' ? '自动截断' : '报错留存'),
            },
          ]}
        />
      </div>
    );
  };

  return (
    <Drawer
      title={
        <Space size={8}>
          <GitCompare size={16} color="var(--accent-blue)" strokeWidth={2} />
          <span>历史快照 · 语义级 Diff 对比与 Cherry-pick</span>
          <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 400, color: 'var(--text-muted)' }}>
            （支持表达式词级高亮、单条精准采纳与变更评审单导出）
          </span>
        </Space>
      }
      open={open}
      onClose={onClose}
      width="min(1240px, 94vw)"
      styles={{ body: { padding: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
    >
      {loading ? (
        <div
          style={{
            textAlign: 'center',
            padding: 80,
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            gap: 10,
          }}
        >
          <Spin size="large" />
          <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
            正在加载历史版本快照...
          </span>
        </div>
      ) : snapshots.length === 0 ? (
        <div style={{ padding: 64 }}>
          <Empty description="暂无历史版本快照，点击右上角「保存版本」后会自动记录" />
        </div>
      ) : (
        <div className="snap-drawer-split">
          {/* Left: Snapshot Timeline List */}
          <div className="snap-list-pane">
            {snapshots.map((s) => {
              const parsed = getParsedDsl(s);
              const sum = summarizeDsl(parsed);
              const isSelected = selectedSnap?.id === s.id;
              const isCurrent = currentVersion !== undefined && s.version === currentVersion;
              return (
                <div
                  key={s.id}
                  role="button"
                  tabIndex={0}
                  className={`snap-list-item ${isSelected ? 'is-selected' : ''}`}
                  onClick={() => {
                    setSelectedId(s.id);
                    setActiveTargetIdx(0);
                  }}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      setSelectedId(s.id);
                      setActiveTargetIdx(0);
                    }
                  }}
                >
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
                    <Space size={6}>
                      <StatusPill tone={isSelected ? 'blue' : 'neutral'} mono>
                        v{s.version}
                      </StatusPill>
                      {isCurrent && <StatusPill tone="green">当前版本</StatusPill>}
                    </Space>
                    <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                      {s.createdAt}
                    </span>
                  </div>
                  <div className="snap-list-note">{s.changeNote || '保存映射配置'}</div>
                  <div className="snap-list-meta">
                    <span>
                      <span className="mono">{sum.targetCount}</span> 目标表 ·{' '}
                      <span className="mono">{sum.fieldCount}</span> 字段
                    </span>
                    {sum.hasCond && <StatusPill tone="amber" style={{ padding: '0 5px', fontSize: 11 }}>路由</StatusPill>}
                    {sum.hasExplode && <StatusPill tone="violet" style={{ padding: '0 5px', fontSize: 11 }}>拆行</StatusPill>}
                  </div>
                </div>
              );
            })}
          </div>

          {/* Right: Semantic Diff / Detail / JSON */}
          <div className="snap-detail-pane">
            {selectedSnap && (
              <>
                <div className="snap-detail-header">
                  <div>
                    <Space size={8}>
                      <StatusPill tone="blue" mono>
                        v{selectedSnap.version}
                      </StatusPill>
                      <Text strong style={{ fontSize: 'var(--fs-base)' }}>
                        {selectedDsl?.jobName || '历史快照详情'}
                      </Text>
                      <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                        {selectedSnap.createdAt}
                      </span>
                    </Space>
                    <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                      变更说明：{selectedSnap.changeNote || '保存映射配置'}
                    </div>
                  </div>
                  <Space size={8} wrap>
                    <Segmented
                      size="small"
                      value={viewTab}
                      onChange={(v) => setViewTab(v as 'diff' | 'summary' | 'json')}
                      options={[
                        {
                          value: 'diff',
                          label: (
                            <Space size={4}>
                              <GitCompare size={12} strokeWidth={2} />
                              <span>
                                语义 Diff
                                {semanticDiff.summary.totalChanges > 0 ? ` (${semanticDiff.summary.totalChanges})` : ''}
                              </span>
                            </Space>
                          ),
                        },
                        { value: 'summary', label: '配置明细' },
                        { value: 'json', label: '原始 JSON' },
                      ]}
                    />
                    {isIdenticalToCurrent ? (
                      <Tooltip title="当前编辑配置与该版本一致">
                        <Button size="small" type="primary" disabled icon={<RotateCcw size={12} strokeWidth={1.9} />}>
                          整版回滚
                        </Button>
                      </Tooltip>
                    ) : (
                      <Popconfirm
                        placement="bottomRight"
                        title={`确认整版回滚到版本 v${selectedSnap.version}？`}
                        description="回滚会将当前编辑区与服务端配置恢复为该快照，并生成一条新版本记录。"
                        okText="确认回滚"
                        cancelText="取消"
                        onConfirm={() => handleConfirmRollback(selectedSnap)}
                      >
                        <Button
                          size="small"
                          type="primary"
                          loading={rollingBackId === selectedSnap.id}
                          icon={<RotateCcw size={12} strokeWidth={1.9} />}
                        >
                          整版回滚
                        </Button>
                      </Popconfirm>
                    )}
                  </Space>
                </div>

                <div className="snap-detail-body">
                  {/* Tab 1: Semantic PR-style Diff */}
                  {viewTab === 'diff' && (
                    <div className="sem-diff-root">
                      {/* Compare Controls Bar */}
                      <div className="sem-diff-toolbar">
                        <Space size={8} wrap>
                          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 500 }}>
                            对比模式：
                          </span>
                          <Segmented
                            size="small"
                            value={diffBaseMode}
                            onChange={(v) => {
                              setDiffBaseMode(v as 'current' | 'snapshot');
                              setSwapSnapshotOrder(false);
                            }}
                            options={[
                              { value: 'current', label: '对比当前编辑器草稿' },
                              {
                                value: 'snapshot',
                                label: '任意两历史版本对比',
                                disabled: snapshots.length < 2,
                              },
                            ]}
                          />
                          {diffBaseMode === 'snapshot' && snapshots.length >= 2 && (
                            <>
                              <Select
                                size="small"
                                style={{ minWidth: 190 }}
                                value={compareSnap?.id}
                                onChange={(val) => setCompareSnapId(val)}
                                options={snapshots
                                  .filter((s) => s.id !== selectedSnap.id)
                                  .map((s) => ({
                                    value: s.id,
                                    label: `v${s.version} (${s.changeNote || s.createdAt || '历史版本'})`,
                                  }))}
                              />
                              <Tooltip title="互换左右对比方向">
                                <Button
                                  size="small"
                                  icon={<ArrowLeftRight size={12} strokeWidth={2} />}
                                  onClick={() => setSwapSnapshotOrder((v) => !v)}
                                />
                              </Tooltip>
                            </>
                          )}
                        </Space>

                        <Space size={6} wrap>
                          <StatusPill tone="neutral" mono>
                            {diffContext.leftLabel} → {diffContext.rightLabel}
                          </StatusPill>
                          <Tooltip title="生成结构化 Markdown 变更评审单并复制到剪贴板">
                            <Button
                              size="small"
                              icon={<FileText size={12} strokeWidth={1.9} />}
                              disabled={semanticDiff.summary.totalChanges === 0}
                              onClick={() => void handleCopyMarkdownReport()}
                            >
                              复制评审单
                            </Button>
                          </Tooltip>
                        </Space>
                      </div>

                      {/* Semantic KPI Filter Strip */}
                      <div className="sem-diff-kpi-bar">
                        <Space size={6} wrap>
                          <button
                            type="button"
                            className={`sem-filter-chip ${diffFilter === 'all' ? 'is-active' : ''}`}
                            onClick={() => setDiffFilter('all')}
                          >
                            全部变更 <span className="mono">{semanticDiff.summary.totalChanges}</span>
                          </button>
                          <button
                            type="button"
                            className={`sem-filter-chip is-add ${diffFilter === 'added' ? 'is-active' : ''}`}
                            onClick={() => setDiffFilter('added')}
                          >
                            + 新增字段 <span className="mono">{semanticDiff.summary.addedFields}</span>
                          </button>
                          <button
                            type="button"
                            className={`sem-filter-chip is-del ${diffFilter === 'removed' ? 'is-active' : ''}`}
                            onClick={() => setDiffFilter('removed')}
                          >
                            - 删除字段 <span className="mono">{semanticDiff.summary.removedFields}</span>
                          </button>
                          <button
                            type="button"
                            className={`sem-filter-chip is-mod ${diffFilter === 'modified' ? 'is-active' : ''}`}
                            onClick={() => setDiffFilter('modified')}
                          >
                            ~ 修改字段 <span className="mono">{semanticDiff.summary.modifiedFields}</span>
                          </button>
                          <button
                            type="button"
                            className={`sem-filter-chip is-pol ${diffFilter === 'policy' ? 'is-active' : ''}`}
                            onClick={() => setDiffFilter('policy')}
                          >
                            策略变更{' '}
                            <span className="mono">
                              {semanticDiff.summary.globalChanges + semanticDiff.summary.targetPolicyChanges}
                            </span>
                          </button>
                        </Space>

                        <Space size={8} wrap>
                          <Input
                            size="small"
                            allowClear
                            prefix={<Search size={12} color="var(--text-subtle)" />}
                            placeholder="筛选字段名/表达式/策略..."
                            value={diffSearch}
                            onChange={(e) => setDiffSearch(e.target.value)}
                            style={{ width: 190 }}
                          />
                          <label className="lineage-switch-label">
                            <Switch size="small" checked={showUnchanged} onChange={setShowUnchanged} />
                            <span>显示未变更 ({semanticDiff.summary.unchangedFields})</span>
                          </label>
                        </Space>
                      </div>

                      {canCherryPick && semanticDiff.summary.totalChanges > 0 && (
                        <div className="sem-cherrypick-hint">
                          <GitPullRequestArrow size={13} color="var(--accent-blue)" strokeWidth={2} />
                          <span>
                            当前正在对比历史快照与编辑器草稿：可点击任意单项右侧的
                            <strong>「采纳 v{selectedSnap.version}」</strong>
                            精准局部还原（自动纳入 Ctrl+Z 撤销栈，不影响其余改动）。
                          </span>
                        </div>
                      )}

                      {semanticDiff.summary.totalChanges === 0 && !showUnchanged ? (
                        <div className="sem-diff-empty">
                          <StatusPill tone="green" dot>
                            完全一致
                          </StatusPill>
                          <div style={{ marginTop: 8, color: 'var(--text-muted)', fontSize: 'var(--fs-sm)' }}>
                            <span className="mono">{diffContext.leftLabel}</span> 与{' '}
                            <span className="mono">{diffContext.rightLabel}</span> 语义完全一致，无任何配置差异。
                          </div>
                        </div>
                      ) : (
                        <Space direction="vertical" style={{ width: '100%' }} size={12}>
                          {/* Global & Source Policy Changes */}
                          {visibleGlobalChanges.length > 0 && (
                            <div className="sem-group-card">
                              <div className="sem-group-header">
                                <Space size={8}>
                                  <span style={{ fontWeight: 650 }}>来源配置与全局策略变更</span>
                                  <StatusPill tone="amber" mono>
                                    {visibleGlobalChanges.length} 项
                                  </StatusPill>
                                </Space>
                              </div>
                              <div className="sem-group-body">
                                {visibleGlobalChanges.map((g) => (
                                  <div key={g.key} className="sem-policy-row">
                                    <div className="sem-policy-meta">
                                      <span style={{ fontSize: 11, color: 'var(--text-subtle)' }}>{g.section}</span>
                                      <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>{g.label}</span>
                                    </div>
                                    <div className="sem-policy-values">
                                      {g.tokenDiff ? (
                                        <InlineTokenDiff tokens={g.tokenDiff} />
                                      ) : (
                                        <div className="sem-side-pair mono">
                                          <span className="sem-pill-old">{g.leftText}</span>
                                          <ArrowRight size={12} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                                          <span className="sem-pill-new">{g.rightText}</span>
                                        </div>
                                      )}
                                    </div>
                                    {canCherryPick && g.applyLeftToDraft && (
                                      <div className="sem-row-pick">
                                        <Button
                                          size="small"
                                          icon={
                                            justPickedKey === g.key ? (
                                              <Check size={12} strokeWidth={2.2} />
                                            ) : (
                                              <GitPullRequestArrow size={12} strokeWidth={1.9} />
                                            )
                                          }
                                          onClick={() =>
                                            handleCherryPick(
                                              g.key,
                                              g.applyLeftToDraft,
                                              `已采纳 v${selectedSnap.version} 的「${g.label}」`
                                            )
                                          }
                                        >
                                          {justPickedKey === g.key ? '已采纳' : `采纳 v${selectedSnap.version}`}
                                        </Button>
                                      </div>
                                    )}
                                  </div>
                                ))}
                              </div>
                            </div>
                          )}

                          {/* Target Table Semantic Diff Cards */}
                          {visibleTargetGroups.map((tg: TargetGroupSemanticDiff & { visiblePolicies: TargetGroupSemanticDiff['policyChanges']; visibleFields: FieldSemanticDiff[] }) => {
                            const isCollapsed = Boolean(collapsedGroups[tg.key]);
                            return (
                              <div key={tg.key} className="sem-group-card">
                                <div
                                  className="sem-group-header is-clickable"
                                  onClick={() =>
                                    setCollapsedGroups((prev) => ({ ...prev, [tg.key]: !prev[tg.key] }))
                                  }
                                >
                                  <Space size={8} wrap>
                                    {isCollapsed ? (
                                      <ChevronRight size={14} color="var(--text-muted)" />
                                    ) : (
                                      <ChevronDown size={14} color="var(--text-muted)" />
                                    )}
                                    <span className="vfm-pane-badge is-target">TGT</span>
                                    <span className="mono" style={{ fontWeight: 650 }}>
                                      {tg.displayName}
                                    </span>
                                    {tg.status === 'added' && <StatusPill tone="green">新增目标表</StatusPill>}
                                    {tg.status === 'removed' && <StatusPill tone="red">移除目标表</StatusPill>}
                                    {tg.addedFieldCount > 0 && (
                                      <StatusPill tone="green" mono>
                                        +{tg.addedFieldCount}
                                      </StatusPill>
                                    )}
                                    {tg.removedFieldCount > 0 && (
                                      <StatusPill tone="red" mono>
                                        -{tg.removedFieldCount}
                                      </StatusPill>
                                    )}
                                    {tg.modifiedFieldCount > 0 && (
                                      <StatusPill tone="amber" mono>
                                        ~{tg.modifiedFieldCount}
                                      </StatusPill>
                                    )}
                                    {tg.policyChanges.length > 0 && (
                                      <StatusPill tone="blue" mono>
                                        策略 {tg.policyChanges.length}
                                      </StatusPill>
                                    )}
                                  </Space>

                                  {canCherryPick && tg.status === 'removed' && tg.applyLeftTargetToDraft && (
                                    <Button
                                      size="small"
                                      icon={<GitPullRequestArrow size={12} strokeWidth={1.9} />}
                                      onClick={(e) => {
                                        e.stopPropagation();
                                        handleCherryPick(
                                          `tgt::${tg.key}`,
                                          tg.applyLeftTargetToDraft,
                                          `已从 v${selectedSnap.version} 恢复目标表 ${tg.tableName}`
                                        );
                                      }}
                                    >
                                      恢复整张目标表
                                    </Button>
                                  )}
                                </div>

                                {!isCollapsed && (
                                  <div className="sem-group-body">
                                    {/* Target Policy Changes */}
                                    {tg.visiblePolicies.map((p) => (
                                      <div key={p.key} className="sem-policy-row">
                                        <div className="sem-policy-meta">
                                          <span style={{ fontSize: 11, color: 'var(--text-subtle)' }}>表级策略</span>
                                          <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>{p.label}</span>
                                        </div>
                                        <div className="sem-policy-values">
                                          {p.tokenDiff ? (
                                            <InlineTokenDiff tokens={p.tokenDiff} />
                                          ) : (
                                            <div className="sem-side-pair mono">
                                              <span className="sem-pill-old">{p.leftText}</span>
                                              <ArrowRight size={12} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                                              <span className="sem-pill-new">{p.rightText}</span>
                                            </div>
                                          )}
                                        </div>
                                        {canCherryPick && p.applyLeftToDraft && (
                                          <div className="sem-row-pick">
                                            <Button
                                              size="small"
                                              icon={
                                                justPickedKey === p.key ? (
                                                  <Check size={12} strokeWidth={2.2} />
                                                ) : (
                                                  <GitPullRequestArrow size={12} strokeWidth={1.9} />
                                                )
                                              }
                                              onClick={() =>
                                                handleCherryPick(
                                                  p.key,
                                                  p.applyLeftToDraft,
                                                  `已采纳 v${selectedSnap.version} 中 ${tg.tableName} 的「${p.label}」`
                                                )
                                              }
                                            >
                                              {justPickedKey === p.key ? '已采纳' : `采纳 v${selectedSnap.version}`}
                                            </Button>
                                          </div>
                                        )}
                                      </div>
                                    ))}

                                    {/* Field Semantic Diff Rows */}
                                    {tg.visibleFields.map((f) => (
                                      <div key={f.key} className={`sem-field-row is-${f.status}`}>
                                        <div className="sem-field-col-cell">
                                          <span className="mono" style={{ fontWeight: 650 }}>
                                            {f.targetCol}
                                          </span>
                                          <div style={{ marginTop: 4 }}>{renderFieldStatusPill(f.status)}</div>
                                        </div>

                                        <div className="sem-field-detail-cell">
                                          {f.status === 'modified' ? (
                                            <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                                              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                                                {f.attrChanges
                                                  .filter((a) => a.attr !== 'Aviator 表达式')
                                                  .map((a, idx) => (
                                                    <div key={idx} className="sem-attr-chip">
                                                      <span className="sem-attr-name">{a.attr}</span>
                                                      <span className="sem-pill-old mono">{a.leftVal}</span>
                                                      <ArrowRight size={10} color="var(--text-subtle)" />
                                                      <span className="sem-pill-new mono">{a.rightVal}</span>
                                                    </div>
                                                  ))}
                                              </div>
                                              {f.exprTokenDiff && (
                                                <div>
                                                  <div style={{ fontSize: 11, color: 'var(--text-subtle)', marginBottom: 3 }}>
                                                    Aviator 表达式词级对比：
                                                  </div>
                                                  <InlineTokenDiff tokens={f.exprTokenDiff} />
                                                </div>
                                              )}
                                            </div>
                                          ) : f.status === 'added' ? (
                                            <div className="sem-pill-new mono" style={{ display: 'inline-block' }}>
                                              + {formatFieldShort(f.rightSpec)}
                                            </div>
                                          ) : f.status === 'removed' ? (
                                            <div className="sem-pill-old mono" style={{ display: 'inline-block' }}>
                                              - {formatFieldShort(f.leftSpec)}
                                            </div>
                                          ) : (
                                            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                              {formatFieldShort(f.rightSpec)}
                                            </span>
                                          )}
                                        </div>

                                        {canCherryPick && f.status !== 'unchanged' && f.applyLeftToDraft && (
                                          <div className="sem-row-pick">
                                            <Tooltip
                                              title={
                                                f.status === 'added'
                                                  ? `移除当前新增的 ${f.targetCol} 映射以对齐 v${selectedSnap.version}`
                                                  : `将 ${f.targetCol} 局部还原为 v${selectedSnap.version} 的规则`
                                              }
                                            >
                                              <Button
                                                size="small"
                                                icon={
                                                  justPickedKey === f.key ? (
                                                    <Check size={12} strokeWidth={2.2} />
                                                  ) : (
                                                    <GitPullRequestArrow size={12} strokeWidth={1.9} />
                                                  )
                                                }
                                                onClick={() =>
                                                  handleCherryPick(
                                                    f.key,
                                                    f.applyLeftToDraft,
                                                    f.status === 'added'
                                                      ? `已按 v${selectedSnap.version} 移除列 ${f.targetCol} 映射`
                                                      : `已采纳 v${selectedSnap.version} 的列 ${f.targetCol} 映射规则`
                                                  )
                                                }
                                              >
                                                {justPickedKey === f.key
                                                  ? '已采纳'
                                                  : f.status === 'added'
                                                    ? '撤销新增'
                                                    : `采纳 v${selectedSnap.version}`}
                                              </Button>
                                            </Tooltip>
                                          </div>
                                        )}
                                      </div>
                                    ))}
                                  </div>
                                )}
                              </div>
                            );
                          })}
                        </Space>
                      )}
                    </div>
                  )}

                  {/* Tab 2: Summary Details */}
                  {viewTab === 'summary' && selectedDsl && (
                    <Space direction="vertical" style={{ width: '100%' }} size={12}>
                      <div className="snap-section-card">
                        <div className="snap-section-title">老表来源配置</div>
                        <div className="snap-meta-grid">
                          <div>
                            <span className="snap-meta-label">来源模式</span>
                            <span>{SOURCE_MODE_LABELS[selectedDsl.source?.mode] || selectedDsl.source?.mode || '单表迁移'}</span>
                          </div>
                          {selectedDsl.source?.baseTable?.table && (
                            <div>
                              <span className="snap-meta-label">主源表</span>
                              <span className="mono">
                                {selectedDsl.source.baseTable.table}
                                {selectedDsl.source.mode === 'JOIN' ? ` (${selectedDsl.source.baseTable.alias || 't0'})` : ''}
                              </span>
                            </div>
                          )}
                          {selectedDsl.source?.whereClause && (
                            <div style={{ gridColumn: '1 / -1' }}>
                              <span className="snap-meta-label">WHERE 过滤</span>
                              <span className="code-inline">{selectedDsl.source.whereClause}</span>
                            </div>
                          )}
                          {selectedDsl.source?.mode === 'JOIN' && selectedDsl.source.joins && selectedDsl.source.joins.length > 0 && (
                            <div style={{ gridColumn: '1 / -1' }}>
                              <span className="snap-meta-label">关联表</span>
                              <Space size={6} wrap>
                                {selectedDsl.source.joins.map((j, idx) => (
                                  <span key={idx} className="code-inline">
                                    {j.type.replace('_JOIN', ' JOIN')} {j.table} ({j.alias}) ON {j.on}
                                  </span>
                                ))}
                              </Space>
                            </div>
                          )}
                          {selectedDsl.source?.mode === 'UNION' && selectedDsl.source.unionSources && (
                            <div style={{ gridColumn: '1 / -1' }}>
                              <span className="snap-meta-label">UNION 源表</span>
                              <span className="mono">
                                {selectedDsl.source.unionSources.map((u) => u.table).join(' UNION ALL ')}
                              </span>
                            </div>
                          )}
                          {selectedDsl.source?.mode === 'CUSTOM_SQL' && selectedDsl.source.customSql && (
                            <div style={{ gridColumn: '1 / -1' }}>
                              <span className="snap-meta-label">自定义 SQL</span>
                              <div className="terminal-box" style={{ marginTop: 4, padding: '8px 10px', maxHeight: 110 }}>
                                {selectedDsl.source.customSql}
                              </div>
                            </div>
                          )}
                          {selectedDsl.contextVars && selectedDsl.contextVars.length > 0 && (
                            <div style={{ gridColumn: '1 / -1' }}>
                              <span className="snap-meta-label">公共临时变量</span>
                              <Space size={6} wrap>
                                {selectedDsl.contextVars.map((cv, i) => (
                                  <span key={i} className="code-inline">
                                    $ctx.{cv.name} = {cv.expr}
                                  </span>
                                ))}
                              </Space>
                            </div>
                          )}
                          {selectedDsl.dependsOn && selectedDsl.dependsOn.length > 0 && (
                            <div style={{ gridColumn: '1 / -1' }}>
                              <span className="snap-meta-label">前置依赖</span>
                              <span className="mono">{selectedDsl.dependsOn.join(', ')}</span>
                            </div>
                          )}
                        </div>
                      </div>

                      <div className="snap-section-card">
                        <div className="snap-section-title">目标表与字段映射明细</div>
                        {selectedDsl.targets && selectedDsl.targets.length > 1 ? (
                          <Tabs
                            size="small"
                            type="card"
                            activeKey={String(activeTargetIdx)}
                            onChange={(k) => setActiveTargetIdx(Number(k))}
                            items={selectedDsl.targets.map((t, idx) => ({
                              key: String(idx),
                              label: (
                                <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                                  {t.table || `目标表 ${idx + 1}`} ({t.fieldMappings?.length || 0})
                                </span>
                              ),
                              children: renderTargetDetail(t),
                            }))}
                          />
                        ) : selectedDsl.targets && selectedDsl.targets.length === 1 ? (
                          renderTargetDetail(selectedDsl.targets[0])
                        ) : (
                          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="该版本未配置目标表" />
                        )}
                      </div>
                    </Space>
                  )}

                  {/* Tab 3: Raw JSON */}
                  {viewTab === 'json' && (
                    <div>
                      <div style={{ display: 'flex', justifyContent: 'flex-end', marginBottom: 8 }}>
                        <Tooltip title="复制完整 DSL JSON">
                          <Button
                            size="small"
                            icon={<Copy size={12} strokeWidth={1.8} style={{ verticalAlign: '-1px' }} />}
                            onClick={() => void handleCopyJson()}
                          >
                            复制 JSON
                          </Button>
                        </Tooltip>
                      </div>
                      <pre
                        className="terminal-box"
                        style={{
                          margin: 0,
                          maxHeight: 'calc(100vh - 220px)',
                          overflow: 'auto',
                          padding: '12px 14px',
                          whiteSpace: 'pre-wrap',
                        }}
                      >
                        {formattedJson}
                      </pre>
                    </div>
                  )}
                </div>
              </>
            )}
          </div>
        </div>
      )}
    </Drawer>
  );
}
