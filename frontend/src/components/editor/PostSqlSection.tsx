import React, { Suspense, lazy, useMemo, useState } from 'react';
import {
  Alert,
  Button,
  Col,
  Dropdown,
  Input,
  InputNumber,
  Popconfirm,
  Row,
  Segmented,
  Select,
  Space,
  Switch,
  Tooltip,
  message,
} from 'antd';
import {
  AlertTriangle,
  ArrowDown,
  ArrowLeftRight,
  ArrowUp,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Copy,
  HelpCircle,
  Info,
  Play,
  Plus,
  ShieldCheck,
  Sparkles,
  Trash2,
  X,
  XCircle,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  CleanSqlPhase,
  ColumnMeta,
  PostSqlRunResult,
  PostSqlSpec,
  PostSqlValidateResult,
  TableSummary,
} from '../../types/migrator';
import { copyTextToClipboard } from '../../utils/clipboard';
import { StatusPill } from '../ui/GeistUI';
import {
  POST_SQL_MAX_TIMEOUT_SEC,
  POST_SQL_MIN_TIMEOUT_SEC,
  analyzePostSqlStatic,
} from './postSqlValidator';

const SqlCodeEditor = lazy(() => import('./SqlCodeEditor'));

export interface PostSqlSectionProps {
  projectId: string;
  targetSchema?: string;
  targetTable: string;
  targetTables: TableSummary[];
  targetColumns: ColumnMeta[];
  postSqls: PostSqlSpec[];
  onChange: (next: PostSqlSpec[]) => void;
  loadTargetTableColumns?: (tableName: string, schema?: string) => Promise<ColumnMeta[]>;
  activePhase?: CleanSqlPhase;
  onActivePhaseChange?: (phase: CleanSqlPhase) => void;
}

export function normalizeCleanSqlPhase(phase?: string | null): CleanSqlPhase {
  return phase && phase.trim().toUpperCase() === 'PRE' ? 'PRE' : 'POST';
}

function createPostSqlId(phase: CleanSqlPhase): string {
  const prefix = phase === 'PRE' ? 'presql' : 'psql';
  return `${prefix}_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`;
}

interface ItemFeedback {
  kind: 'validate' | 'run';
  sqlSnapshot: string;
  validateResult?: PostSqlValidateResult;
  runResult?: PostSqlRunResult;
  errorText?: string;
}

const PLACEHOLDER_VARS = [
  { token: '${targetSchema}', desc: '当前目标表所属 Schema' },
  { token: '${targetTable}', desc: '当前目标表名' },
  { token: '${batchNo}', desc: '本次迁移执行批次号' },
];

type PreTemplateKey = 'pre_delete_cond' | 'pre_reset_status' | 'pre_seed_insert';
type PostTemplateKey = 'self_backfill' | 'join_aggregate' | 'clean_invalid';

export default function PostSqlSection({
  projectId,
  targetSchema,
  targetTable,
  targetTables,
  targetColumns,
  postSqls,
  onChange,
  loadTargetTableColumns,
  activePhase: controlledPhase,
  onActivePhaseChange,
}: PostSqlSectionProps) {
  const [internalPhase, setInternalPhase] = useState<CleanSqlPhase>(() => {
    const hasPre = postSqls.some((it) => it && normalizeCleanSqlPhase(it.phase) === 'PRE');
    const hasPost = postSqls.some((it) => it && normalizeCleanSqlPhase(it.phase) === 'POST');
    return hasPre && !hasPost ? 'PRE' : 'POST';
  });
  const currentPhase: CleanSqlPhase = controlledPhase ?? internalPhase;
  const setCurrentPhase = (nextPhase: CleanSqlPhase) => {
    if (onActivePhaseChange) {
      onActivePhaseChange(nextPhase);
    } else {
      setInternalPhase(nextPhase);
    }
  };

  const [collapsedMap, setCollapsedMap] = useState<Record<string, boolean>>({});
  const [validatingMap, setValidatingMap] = useState<Record<string, boolean>>({});
  const [runningMap, setRunningMap] = useState<Record<string, boolean>>({});
  const [feedbackMap, setFeedbackMap] = useState<Record<string, ItemFeedback>>({});

  const { preItems, postItems, preEnabledCount, postEnabledCount } = useMemo(() => {
    const pre: PostSqlSpec[] = [];
    const post: PostSqlSpec[] = [];
    let preEn = 0;
    let postEn = 0;
    for (const item of postSqls) {
      if (!item) continue;
      if (normalizeCleanSqlPhase(item.phase) === 'PRE') {
        pre.push(item);
        if (item.enabled !== false) preEn += 1;
      } else {
        post.push(item);
        if (item.enabled !== false) postEn += 1;
      }
    }
    return {
      preItems: pre,
      postItems: post,
      preEnabledCount: preEn,
      postEnabledCount: postEn,
    };
  }, [postSqls]);

  const visibleItems = currentPhase === 'PRE' ? preItems : postItems;
  const totalEnabledCount = preEnabledCount + postEnabledCount;

  const primaryKeyHint = useMemo(() => {
    const pk = targetColumns.find((c) => c.primaryKey);
    return pk?.name || 'ID';
  }, [targetColumns]);

  const tableDisplay = targetTable || '${targetTable}';

  const buildPreTemplateSpec = (tplKey: PreTemplateKey): PostSqlSpec => {
    const pk = primaryKeyHint;
    if (tplKey === 'pre_delete_cond') {
      return {
        id: createPostSqlId('PRE'),
        name: '按条件清理目标表旧数据',
        phase: 'PRE',
        enabled: true,
        sql: [
          `DELETE FROM \${targetTable}`,
          `WHERE TENANT_ID = 'REPLACE_ME'`,
          `  AND DATA_SOURCE = 'LEGACY'`,
        ].join('\n'),
        onError: 'FAIL_JOB',
        runWhenZeroRows: false,
        timeoutSec: 300,
      };
    }
    if (tplKey === 'pre_reset_status') {
      return {
        id: createPostSqlId('PRE'),
        name: '迁前标记/重置旧记录状态',
        phase: 'PRE',
        enabled: true,
        sql: [
          `UPDATE \${targetTable}`,
          `SET STATUS = 'OBSOLETE'`,
          `WHERE STATUS = 'ACTIVE'`,
          `  AND ${pk} IS NOT NULL`,
        ].join('\n'),
        onError: 'FAIL_JOB',
        runWhenZeroRows: false,
        timeoutSec: 300,
      };
    }
    return {
      id: createPostSqlId('PRE'),
      name: '迁前预置/补录基准记录',
      phase: 'PRE',
      enabled: true,
      sql: [
        `INSERT INTO \${targetTable} (${pk}, NAME)`,
        `SELECT 0, 'DEFAULT_ROOT'`,
        `WHERE NOT EXISTS (`,
        `  SELECT 1 FROM \${targetTable} WHERE ${pk} = 0`,
        `)`,
      ].join('\n'),
      onError: 'FAIL_JOB',
      runWhenZeroRows: false,
      timeoutSec: 300,
    };
  };

  const buildPostTemplateSpec = (tplKey: PostTemplateKey): PostSqlSpec => {
    const pk = primaryKeyHint;
    if (tplKey === 'self_backfill') {
      return {
        id: createPostSqlId('POST'),
        name: '同表自关联回填字段',
        phase: 'POST',
        enabled: true,
        sql: [
          `UPDATE \${targetTable} t`,
          `SET t.PARENT_NAME = (`,
          `  SELECT p.NAME`,
          `  FROM \${targetTable} p`,
          `  WHERE p.${pk} = t.PARENT_ID`,
          `)`,
          `WHERE t.PARENT_NAME IS NULL`,
          `  AND t.PARENT_ID IS NOT NULL`,
        ].join('\n'),
        onError: 'FAIL_JOB',
        runWhenZeroRows: false,
        timeoutSec: 300,
      };
    }
    if (tplKey === 'join_aggregate') {
      return {
        id: createPostSqlId('POST'),
        name: '按新库关联表聚合更新',
        phase: 'POST',
        enabled: true,
        sql: [
          `UPDATE \${targetTable} t`,
          `SET t.TOTAL_AMT = (`,
          `  SELECT COALESCE(SUM(d.AMT), 0)`,
          `  FROM DETAIL_TABLE d`,
          `  WHERE d.REF_ID = t.${pk}`,
          `)`,
          `WHERE EXISTS (`,
          `  SELECT 1`,
          `  FROM DETAIL_TABLE d`,
          `  WHERE d.REF_ID = t.${pk}`,
          `)`,
        ].join('\n'),
        onError: 'FAIL_JOB',
        runWhenZeroRows: false,
        timeoutSec: 300,
      };
    }
    return {
      id: createPostSqlId('POST'),
      name: '清理迁移后无效/空值记录',
      phase: 'POST',
      enabled: true,
      sql: [
        `DELETE FROM \${targetTable}`,
        `WHERE ${pk} IS NULL`,
        `   OR TRIM(CAST(${pk} AS VARCHAR(128))) = ''`,
      ].join('\n'),
      onError: 'FAIL_JOB',
      runWhenZeroRows: false,
      timeoutSec: 300,
    };
  };

  const handleAddEmpty = () => {
    const nextItem: PostSqlSpec = {
      id: createPostSqlId(currentPhase),
      name:
        currentPhase === 'PRE'
          ? `迁前清洗 ${preItems.length + 1}`
          : `迁后清洗 ${postItems.length + 1}`,
      phase: currentPhase,
      enabled: true,
      sql: '',
      onError: 'FAIL_JOB',
      runWhenZeroRows: false,
      timeoutSec: 300,
    };
    onChange([...postSqls, nextItem]);
    setCollapsedMap((prev) => ({ ...prev, [nextItem.id]: false }));
  };

  const handleAddTemplate = (tplKey: string) => {
    const nextItem =
      currentPhase === 'PRE'
        ? buildPreTemplateSpec(tplKey as PreTemplateKey)
        : buildPostTemplateSpec(tplKey as PostTemplateKey);
    onChange([...postSqls, nextItem]);
    setCollapsedMap((prev) => ({ ...prev, [nextItem.id]: false }));
    message.success(`已添加模板「${nextItem.name}」，请按实际目标表列名调整 SQL`);
  };

  const handlePatchItem = (id: string, patch: Partial<PostSqlSpec>) => {
    onChange(postSqls.map((it) => (it.id === id ? { ...it, ...patch } : it)));
  };

  const handleSwitchPhase = (item: PostSqlSpec) => {
    const nextPhase: CleanSqlPhase = normalizeCleanSqlPhase(item.phase) === 'PRE' ? 'POST' : 'PRE';
    onChange(postSqls.map((it) => (it.id === item.id ? { ...it, phase: nextPhase } : it)));
    setCurrentPhase(nextPhase);
    setCollapsedMap((prev) => ({ ...prev, [item.id]: false }));
    message.success(
      `已将「${item.name?.trim() || '当前步骤'}」切换至${nextPhase === 'PRE' ? '迁前清洗 (Pre-SQL)' : '迁后清洗 (Post-SQL)'}`
    );
  };

  // Reorder strictly within the active phase so #1/#2 ordering matches exact execution order
  const handleMoveInPhase = (phaseIndex: number, delta: -1 | 1) => {
    const targetPhaseIdx = phaseIndex + delta;
    if (targetPhaseIdx < 0 || targetPhaseIdx >= visibleItems.length) return;
    const srcId = visibleItems[phaseIndex].id;
    const dstId = visibleItems[targetPhaseIdx].id;
    const rawSrcIdx = postSqls.findIndex((it) => it.id === srcId);
    const rawDstIdx = postSqls.findIndex((it) => it.id === dstId);
    if (rawSrcIdx < 0 || rawDstIdx < 0) return;
    const next = [...postSqls];
    const tmp = next[rawSrcIdx];
    next[rawSrcIdx] = next[rawDstIdx];
    next[rawDstIdx] = tmp;
    onChange(next);
  };

  const handleDelete = (id: string) => {
    onChange(postSqls.filter((it) => it.id !== id));
    setFeedbackMap((prev) => {
      if (!(id in prev)) return prev;
      const copy = { ...prev };
      delete copy[id];
      return copy;
    });
  };

  const handleValidate = async (item: PostSqlSpec) => {
    if (!item.sql?.trim()) {
      message.warning('请先填写清洗 SQL 再执行语法预检');
      return;
    }
    const itemPhase = normalizeCleanSqlPhase(item.phase);
    setValidatingMap((prev) => ({ ...prev, [item.id]: true }));
    try {
      const res = await api.validatePostSql({
        projectId,
        targetSchema,
        targetTable,
        phase: itemPhase,
        sql: item.sql,
      });
      setFeedbackMap((prev) => ({
        ...prev,
        [item.id]: {
          kind: 'validate',
          sqlSnapshot: item.sql,
          validateResult: res,
        },
      }));
      if (res.valid) {
        if (res.warnings && res.warnings.length > 0) {
          message.warning(`语法预检通过（含 ${res.warnings.length} 条风险提示）`);
        } else {
          message.success('语法预检通过');
        }
      } else {
        message.error(res.error || '语法预检未通过');
      }
    } catch (e: unknown) {
      const errText = e instanceof Error ? e.message : '语法预检请求失败';
      setFeedbackMap((prev) => ({
        ...prev,
        [item.id]: {
          kind: 'validate',
          sqlSnapshot: item.sql,
          errorText: errText,
        },
      }));
      message.error(errText);
    } finally {
      setValidatingMap((prev) => ({ ...prev, [item.id]: false }));
    }
  };

  const handleExecuteOnce = async (item: PostSqlSpec) => {
    const check = analyzePostSqlStatic(item.sql, item.timeoutSec);
    if (check.isEmpty) {
      message.warning('请先填写清洗 SQL 再试跑');
      return;
    }
    if (check.errors.length > 0) {
      message.error(check.errors[0]);
      return;
    }
    const itemPhase = normalizeCleanSqlPhase(item.phase);
    setRunningMap((prev) => ({ ...prev, [item.id]: true }));
    try {
      const res = await api.executePostSqlOnce({
        projectId,
        targetSchema,
        targetTable,
        phase: itemPhase,
        name: item.name,
        sql: item.sql,
        timeoutSec: item.timeoutSec || 300,
      });
      setFeedbackMap((prev) => ({
        ...prev,
        [item.id]: {
          kind: 'run',
          sqlSnapshot: item.sql,
          runResult: res,
        },
      }));
      if (res.success) {
        message.success(
          `试跑成功：影响 ${res.affectedRows.toLocaleString()} 行，耗时 ${res.elapsedMs.toLocaleString()} ms`
        );
      } else {
        message.error(res.error || '试跑执行失败');
      }
    } catch (e: unknown) {
      const errText = e instanceof Error ? e.message : '试跑执行请求失败';
      setFeedbackMap((prev) => ({
        ...prev,
        [item.id]: {
          kind: 'run',
          sqlSnapshot: item.sql,
          errorText: errText,
        },
      }));
      message.error(errText);
    } finally {
      setRunningMap((prev) => ({ ...prev, [item.id]: false }));
    }
  };

  const handleCopyToken = async (token: string) => {
    const ok = await copyTextToClipboard(token);
    if (ok) {
      message.success(`已复制占位符 ${token}`);
    }
  };

  const templateMenuItems =
    currentPhase === 'PRE'
      ? [
          { key: 'pre_delete_cond', label: '1. 按条件清理目标表旧数据（DELETE）' },
          { key: 'pre_reset_status', label: '2. 迁前标记/重置旧记录状态（UPDATE）' },
          { key: 'pre_seed_insert', label: '3. 迁前预置/补录基准记录（INSERT）' },
        ]
      : [
          { key: 'self_backfill', label: '1. 同表自关联回填字段（UPDATE）' },
          { key: 'join_aggregate', label: '2. 按新库关联表聚合更新（UPDATE）' },
          { key: 'clean_invalid', label: '3. 清理迁移后无效/空值记录（DELETE）' },
        ];

  const summaryBadgeText = useMemo(() => {
    if (postSqls.length === 0) return '未配置';
    if (totalEnabledCount === 0) return `共 ${postSqls.length} 条（已停用）`;
    if (preEnabledCount > 0 && postEnabledCount > 0) {
      return `迁前 ${preEnabledCount} · 迁后 ${postEnabledCount}`;
    }
    if (preEnabledCount > 0) {
      return `迁前 ${preEnabledCount}`;
    }
    return `迁后 ${postEnabledCount}`;
  }, [postSqls.length, totalEnabledCount, preEnabledCount, postEnabledCount]);

  return (
    <div id="editor-target-post-sql" className="editor-advanced-card">
      <div className="editor-advanced-card-head" style={{ flexWrap: 'wrap' }}>
        <div className="editor-advanced-card-title" style={{ flexWrap: 'wrap' }}>
          <Sparkles size={13} strokeWidth={2} color="var(--brand-primary)" style={{ flexShrink: 0 }} />
          <span>目标表清洗 SQL（Pre / Post-SQL）</span>
          <Tooltip title="支持迁前清洗（写入前按条件 DELETE/UPDATE/INSERT）与迁后清洗（分片写入及序列同步后回填/聚合/ANALYZE）。每步以独立事务在目标库执行，支持 ${targetSchema}、${targetTable}、${batchNo} 占位符。">
            <HelpCircle
              size={13}
              strokeWidth={1.9}
              style={{ color: 'var(--text-muted)', cursor: 'help', flexShrink: 0 }}
            />
          </Tooltip>
          <StatusPill
            tone={
              totalEnabledCount === 0
                ? 'neutral'
                : preEnabledCount > 0 && postEnabledCount === 0
                  ? 'amber'
                  : 'violet'
            }
            mono
          >
            {summaryBadgeText}
          </StatusPill>
        </div>
        <Space size={6} wrap>
          <Dropdown
            trigger={['click']}
            menu={{
              items: templateMenuItems,
              onClick: ({ key }) => handleAddTemplate(key),
            }}
          >
            <Button size="small" icon={<Sparkles size={12} strokeWidth={1.9} />}>
              {currentPhase === 'PRE' ? '迁前模板' : '迁后模板'}{' '}
              <ChevronDown size={12} style={{ marginLeft: 2, verticalAlign: 'middle' }} />
            </Button>
          </Dropdown>
          <Button
            size="small"
            type="primary"
            icon={<Plus size={13} strokeWidth={2.1} />}
            onClick={handleAddEmpty}
          >
            {currentPhase === 'PRE' ? '添加迁前 SQL' : '添加迁后 SQL'}
          </Button>
        </Space>
      </div>

      {/* Phase Segmented Partition Bar */}
      <div
        style={{
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          flexWrap: 'wrap',
          gap: 8,
          marginBottom: 10,
        }}
      >
        <Segmented
          size="small"
          value={currentPhase}
          onChange={(val) => setCurrentPhase(val as CleanSqlPhase)}
          options={[
            {
              value: 'PRE',
              label: (
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                  <span>迁前清洗 (Pre-SQL)</span>
                  <span
                    className="mono"
                    style={{
                      fontSize: 'var(--fs-2xs)',
                      padding: '0 5px',
                      borderRadius: 999,
                      background:
                        preEnabledCount > 0
                          ? 'var(--status-amber-soft)'
                          : 'var(--bg-subtle)',
                      color:
                        preEnabledCount > 0
                          ? 'var(--status-amber-text)'
                          : 'var(--text-subtle)',
                    }}
                  >
                    {preEnabledCount > 0 ? preEnabledCount : preItems.length}
                  </span>
                </span>
              ),
            },
            {
              value: 'POST',
              label: (
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                  <span>迁后清洗 (Post-SQL)</span>
                  <span
                    className="mono"
                    style={{
                      fontSize: 'var(--fs-2xs)',
                      padding: '0 5px',
                      borderRadius: 999,
                      background:
                        postEnabledCount > 0
                          ? 'var(--status-violet-soft)'
                          : 'var(--bg-subtle)',
                      color:
                        postEnabledCount > 0
                          ? 'var(--status-violet-text)'
                          : 'var(--text-subtle)',
                    }}
                  >
                    {postEnabledCount > 0 ? postEnabledCount : postItems.length}
                  </span>
                </span>
              ),
            },
          ]}
        />
        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
          {currentPhase === 'PRE'
            ? '执行顺序：TRUNCATE(若开) → 迁前清洗 → 分片写入'
            : '执行顺序：分片写入 → 序列同步 → 迁后清洗 → 推进水位线'}
        </span>
      </div>

      {currentPhase === 'PRE' && (
        <div
          style={{
            display: 'flex',
            alignItems: 'flex-start',
            gap: 6,
            padding: '6px 10px',
            marginBottom: 10,
            borderRadius: 7,
            background: 'var(--status-amber-soft)',
            border: '1px solid var(--status-amber-border)',
            color: 'var(--status-amber-text)',
            fontSize: 'var(--fs-xs)',
            lineHeight: 1.5,
          }}
        >
          <Info size={13} strokeWidth={2} style={{ flexShrink: 0, marginTop: 2 }} />
          <span>
            迁前清洗适用于<strong>按条件局部清理</strong>（如 <span className="code-inline">DELETE FROM {tableDisplay} WHERE ...</span>）。
            断点续跑时若任务已有已完成分片将<strong>自动跳过迁前清洗</strong>，防止误删已写入数据；若需整表清空请使用顶部「前处理 → 先清空 TRUNCATE」。
          </span>
        </div>
      )}

      {visibleItems.length === 0 ? (
        <div className="editor-advanced-card-desc">
          {currentPhase === 'PRE' ? (
            <>
              尚未配置 <span className="code-inline">{tableDisplay}</span> 的迁前清洗 SQL。适用于迁移写入前先按条件{' '}
              <span className="code-inline">DELETE</span> 删除特定旧数据、重置历史状态或预置基准记录；点击上方「迁前模板」或「添加迁前 SQL」即可配置。
            </>
          ) : (
            <>
              尚未配置 <span className="code-inline">{tableDisplay}</span> 的迁后清洗 SQL。适用于全量/增量写入后的目标库就地清洗（如：同表父子关联回填、跨表聚合重算、清理无效脏记录、执行{' '}
              <span className="code-inline">ANALYZE</span> 刷新统计信息）。
            </>
          )}
        </div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          {visibleItems.map((item, idx) => {
            const isCollapsed = Boolean(collapsedMap[item.id]);
            const risk = analyzePostSqlStatic(item.sql, item.timeoutSec);
            const feedback = feedbackMap[item.id];
            const isFeedbackStale = Boolean(feedback && feedback.sqlSnapshot !== item.sql);
            const validating = Boolean(validatingMap[item.id]);
            const running = Boolean(runningMap[item.id]);
            const isPre = currentPhase === 'PRE';
            const hasNoWhereWarning = risk.warnings.some((w) => w.includes('WHERE'));
            const isDeleteStmt =
              risk.statementType === 'DELETE' || risk.statementType === 'WITH_DELETE';

            return (
              <div
                key={item.id}
                className={`post-sql-step-card${item.enabled === false ? ' is-disabled' : ''}`}
                style={{
                  borderColor:
                    risk.errors.length > 0 && item.enabled !== false
                      ? 'var(--status-red-border)'
                      : undefined,
                }}
              >
                {/* Step Card Header Toolbar */}
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    flexWrap: 'wrap',
                  }}
                >
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      gap: 6,
                      flex: 1,
                      minWidth: 220,
                    }}
                  >
                    <Tooltip title={isCollapsed ? '展开编辑' : '折叠收起'}>
                      <Button
                        size="small"
                        type="text"
                        aria-label={isCollapsed ? '展开清洗步骤' : '收起清洗步骤'}
                        icon={
                          isCollapsed ? (
                            <ChevronRight size={14} strokeWidth={2} />
                          ) : (
                            <ChevronDown size={14} strokeWidth={2} />
                          )
                        }
                        onClick={() =>
                          setCollapsedMap((prev) => ({ ...prev, [item.id]: !isCollapsed }))
                        }
                        style={{ padding: '0 4px', color: 'var(--text-muted)' }}
                      />
                    </Tooltip>
                    <StatusPill
                      tone={item.enabled === false ? 'neutral' : isPre ? 'amber' : 'blue'}
                      mono
                      style={{ flexShrink: 0 }}
                    >
                      {isPre ? `前#${idx + 1}` : `后#${idx + 1}`}
                    </StatusPill>
                    <Input
                      size="small"
                      style={{ maxWidth: 320, flex: 1 }}
                      placeholder={
                        isPre
                          ? `迁前清洗 ${idx + 1}（如：删除指定租户旧数据）`
                          : `迁后清洗 ${idx + 1}（如：同表回填父级名称）`
                      }
                      value={item.name}
                      onChange={(e) => handlePatchItem(item.id, { name: e.target.value })}
                    />
                    {risk.statementType && (
                      <StatusPill tone="neutral" mono style={{ flexShrink: 0 }}>
                        {risk.statementType}
                      </StatusPill>
                    )}
                    {isCollapsed && item.enabled === false && (
                      <StatusPill tone="neutral" style={{ flexShrink: 0 }}>
                        已停用
                      </StatusPill>
                    )}
                    {isCollapsed && item.enabled !== false && risk.errors.length > 0 && (
                      <StatusPill tone="red" style={{ flexShrink: 0 }}>
                        存在语法/安全错误
                      </StatusPill>
                    )}
                    {isCollapsed &&
                      item.enabled !== false &&
                      risk.errors.length === 0 &&
                      risk.warnings.length > 0 && (
                        <StatusPill tone="amber" style={{ flexShrink: 0 }}>
                          {hasNoWhereWarning ? '无 WHERE 风险' : '含风险提示'}
                        </StatusPill>
                      )}
                  </div>

                  <Space size={4} wrap>
                    <Tooltip
                      title={
                        isPre
                          ? '将该步骤切换为「迁后清洗 (Post-SQL)」执行'
                          : '将该步骤切换为「迁前清洗 (Pre-SQL)」执行'
                      }
                    >
                      <Button
                        size="small"
                        type="text"
                        icon={<ArrowLeftRight size={12} strokeWidth={1.9} />}
                        onClick={() => handleSwitchPhase(item)}
                        style={{
                          fontSize: 'var(--fs-xs)',
                          color: 'var(--text-secondary)',
                          padding: '0 6px',
                        }}
                      >
                        {isPre ? '转为迁后' : '转为迁前'}
                      </Button>
                    </Tooltip>
                    <Tooltip
                      title={
                        item.enabled === false
                          ? '已停用，迁移执行时将跳过此步骤'
                          : isPre
                            ? '已启用，分片写入前自动执行'
                            : '已启用，迁移完成后自动执行'
                      }
                    >
                      <span
                        style={{
                          display: 'inline-flex',
                          alignItems: 'center',
                          gap: 5,
                          fontSize: 'var(--fs-xs)',
                          color: 'var(--text-muted)',
                          marginRight: 4,
                        }}
                      >
                        <Switch
                          size="small"
                          checked={item.enabled !== false}
                          onChange={(checked) => handlePatchItem(item.id, { enabled: checked })}
                        />
                        <span>{item.enabled !== false ? '启用' : '停用'}</span>
                      </span>
                    </Tooltip>
                    <Tooltip title="上移本阶段执行顺序">
                      <Button
                        size="small"
                        type="text"
                        disabled={idx === 0}
                        aria-label="上移步骤"
                        icon={<ArrowUp size={13} strokeWidth={2} />}
                        onClick={() => handleMoveInPhase(idx, -1)}
                      />
                    </Tooltip>
                    <Tooltip title="下移本阶段执行顺序">
                      <Button
                        size="small"
                        type="text"
                        disabled={idx === visibleItems.length - 1}
                        aria-label="下移步骤"
                        icon={<ArrowDown size={13} strokeWidth={2} />}
                        onClick={() => handleMoveInPhase(idx, 1)}
                      />
                    </Tooltip>
                    <Popconfirm
                      title={`确认删除${isPre ? '迁前' : '迁后'}清洗步骤「${item.name?.trim() || `#${idx + 1}`}」？`}
                      okText="确认删除"
                      cancelText="取消"
                      okButtonProps={{ danger: true }}
                      placement="topRight"
                      onConfirm={() => handleDelete(item.id)}
                    >
                      <Tooltip title="删除步骤" placement="bottom">
                        <Button
                          size="small"
                          type="text"
                          danger
                          aria-label="删除步骤"
                          icon={<Trash2 size={13} strokeWidth={2} />}
                        />
                      </Tooltip>
                    </Popconfirm>
                  </Space>
                </div>

                {/* Expanded Body */}
                {!isCollapsed && (
                  <div style={{ marginTop: 10, display: 'flex', flexDirection: 'column', gap: 10 }}>
                    {/* Strategy Row (24-grid aligned) */}
                    <Row gutter={[12, 8]} align="bottom">
                      <Col xs={24} sm={10}>
                        <div className="editor-advanced-field-label">失败处理策略</div>
                        <Select
                          size="small"
                          style={{ width: '100%' }}
                          value={item.onError || 'FAIL_JOB'}
                          onChange={(val) =>
                            handlePatchItem(item.id, { onError: val as PostSqlSpec['onError'] })
                          }
                          options={[
                            {
                              value: 'FAIL_JOB',
                              label: isPre
                                ? '失败立即阻断，不开始写入（默认）'
                                : '失败阻断任务与下游（默认）',
                            },
                            {
                              value: 'WARN_CONTINUE',
                              label: '记警告并继续执行后续步骤',
                            },
                          ]}
                        />
                      </Col>
                      <Col xs={12} sm={7}>
                        <div
                          className="editor-advanced-field-label"
                          style={{ display: 'flex', alignItems: 'center', gap: 4 }}
                        >
                          <span>{isPre ? '增量空跑时执行' : '0 行写入时执行'}</span>
                          <Tooltip
                            title={
                              isPre
                                ? '默认关闭：开启增量同步且本次源库无新数据时自动跳过迁前清洗，防止无数据补入却误删目标表；全量迁移每次均会执行；断点续跑时若已有完成分片将自动跳过。'
                                : '默认关闭：当本次迁移写入 0 行（如增量同步空跑）时自动跳过本清洗 SQL，防止误刷全表；开启后无论写入行数是否为 0 都会执行。'
                            }
                          >
                            <HelpCircle
                              size={12}
                              strokeWidth={1.9}
                              style={{ color: 'var(--text-muted)', cursor: 'help', flexShrink: 0 }}
                            />
                          </Tooltip>
                        </div>
                        <div
                          style={{
                            height: 'var(--ctrl-h-sm, 32px)',
                            display: 'flex',
                            alignItems: 'center',
                            gap: 8,
                            padding: '0 8px',
                            background: 'var(--bg-surface)',
                            border: '1px solid var(--border-input, var(--border-default))',
                            borderRadius: 7,
                            boxShadow: 'var(--shadow-input)',
                          }}
                        >
                          <Switch
                            size="small"
                            checked={Boolean(item.runWhenZeroRows)}
                            onChange={(checked) =>
                              handlePatchItem(item.id, { runWhenZeroRows: checked })
                            }
                          />
                          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                            {isPre
                              ? item.runWhenZeroRows
                                ? '无新数据仍执行'
                                : '无新数据时跳过'
                              : item.runWhenZeroRows
                                ? '空跑仍执行'
                                : '0 行时跳过'}
                          </span>
                        </div>
                      </Col>
                      <Col xs={12} sm={7}>
                        <div className="editor-advanced-field-label">单步超时（秒）</div>
                        <InputNumber
                          size="small"
                          className="mono"
                          min={POST_SQL_MIN_TIMEOUT_SEC}
                          max={POST_SQL_MAX_TIMEOUT_SEC}
                          precision={0}
                          step={30}
                          style={{ width: '100%' }}
                          value={item.timeoutSec ?? 300}
                          onChange={(val) =>
                            handlePatchItem(item.id, {
                              timeoutSec:
                                typeof val === 'number' &&
                                Number.isFinite(val) &&
                                val >= POST_SQL_MIN_TIMEOUT_SEC
                                  ? Math.min(POST_SQL_MAX_TIMEOUT_SEC, Math.round(val))
                                  : 300,
                            })
                          }
                          addonAfter="s"
                        />
                      </Col>
                    </Row>

                    {/* Placeholder Reference Strip + SQL Code Editor */}
                    <div>
                      <div
                        style={{
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'space-between',
                          flexWrap: 'wrap',
                          gap: 6,
                          marginBottom: 4,
                        }}
                      >
                        <span className="editor-advanced-field-label" style={{ marginBottom: 0 }}>
                          {isPre
                            ? '目标库迁前清洗 SQL（仅允许单条 DML / ANALYZE，写入前自动切换至目标 Schema 执行）'
                            : '目标库迁后清洗 SQL（仅允许单条 DML / ANALYZE，写入后自动切换至目标 Schema 执行）'}
                        </span>
                        <Space size={4} wrap>
                          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                            可用占位符：
                          </span>
                          {PLACEHOLDER_VARS.map((pv) => (
                            <Tooltip key={pv.token} title={`${pv.desc}（点击复制）`}>
                              <button
                                type="button"
                                className="code-inline"
                                onClick={() => void handleCopyToken(pv.token)}
                                style={{
                                  border: '1px solid var(--border-default)',
                                  cursor: 'pointer',
                                  display: 'inline-flex',
                                  alignItems: 'center',
                                  gap: 3,
                                  fontSize: 'var(--fs-2xs)',
                                  padding: '0 5px',
                                }}
                              >
                                <span>{pv.token}</span>
                                <Copy size={10} strokeWidth={1.9} />
                              </button>
                            </Tooltip>
                          ))}
                        </Space>
                      </div>

                      <Suspense
                        fallback={
                          <div
                            className="readonly-field-box"
                            style={{ height: 110, display: 'flex', alignItems: 'center', justifyContent: 'center' }}
                          >
                            加载 SQL 编辑器...
                          </div>
                        }
                      >
                        <SqlCodeEditor
                          mode="dml"
                          value={item.sql || ''}
                          onChange={(val) => handlePatchItem(item.id, { sql: val })}
                          sourceTables={targetTables}
                          sourceColumns={targetColumns}
                          defaultSchema={targetSchema}
                          loadTableColumns={loadTargetTableColumns}
                          height={140}
                          minHeight={110}
                          maxHeight={220}
                          placeholder={
                            isPre
                              ? '如：DELETE FROM ${targetTable} WHERE ...（仅允许单条 DML / ANALYZE，输入 @ 或别名. 可自动补全新库表与字段）'
                              : '仅允许单条 UPDATE / DELETE / MERGE / INSERT / ANALYZE 语句，支持 ${targetSchema}、${targetTable}、${batchNo} 占位符，输入 @ 或别名. 可自动补全新库表与字段...'
                          }
                        />
                      </Suspense>
                    </div>

                    {/* Real-time Client-side Risk Alerts */}
                    {risk.errors.length > 0 && (
                      <Alert
                        type="error"
                        showIcon
                        icon={<XCircle size={14} strokeWidth={2} />}
                        message={risk.errors.join(' ')}
                        style={{ padding: '6px 10px' }}
                      />
                    )}
                    {risk.errors.length === 0 && risk.warnings.length > 0 && (
                      <Alert
                        type="warning"
                        showIcon
                        icon={<AlertTriangle size={14} strokeWidth={2} />}
                        message={risk.warnings.join(' ')}
                        style={{ padding: '6px 10px' }}
                      />
                    )}

                    {/* Bottom Action Bar */}
                    <div
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        flexWrap: 'wrap',
                        gap: 8,
                      }}
                    >
                      <Space size={8} wrap>
                        <Tooltip title="不写入数据，由后端校验安全白名单、占位符渲染及执行计划预检">
                          <Button
                            size="small"
                            loading={validating}
                            disabled={risk.isEmpty || running}
                            icon={<ShieldCheck size={13} strokeWidth={1.9} />}
                            onClick={() => void handleValidate(item)}
                          >
                            语法预检
                          </Button>
                        </Tooltip>
                        <Popconfirm
                          title={
                            hasNoWhereWarning
                              ? '高危确认：检测到无 WHERE 条件，确认立即整表执行？'
                              : isDeleteStmt
                                ? '确认立即在目标库真实执行此 DELETE 删除语句？'
                                : '确认立即在目标库真实执行此清洗 SQL？'
                          }
                          description={
                            <div style={{ maxWidth: 320 }}>
                              该操作将在目标库以独立事务真实执行并提交变更，直接修改目标表{' '}
                              <span className="code-inline">{tableDisplay}</span> 数据！建议先点击「语法预检」核对渲染后的 SQL。
                            </div>
                          }
                          okText="确认试跑"
                          cancelText="取消"
                          okButtonProps={{ danger: true }}
                          disabled={risk.isEmpty || risk.errors.length > 0 || validating || running}
                          onConfirm={() => void handleExecuteOnce(item)}
                        >
                          <Button
                            size="small"
                            loading={running}
                            disabled={risk.isEmpty || risk.errors.length > 0 || validating}
                            icon={<Play size={12} strokeWidth={2} />}
                          >
                            立即单独试跑
                          </Button>
                        </Popconfirm>
                      </Space>
                      {feedback && isFeedbackStale && (
                        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                          SQL 已修改，以下为上次检查结果
                        </span>
                      )}
                    </div>

                    {/* Validation / Trial-run Feedback Panel */}
                    {feedback && (
                      <div
                        style={{
                          background: 'var(--bg-surface)',
                          border: `1px solid ${
                            feedback.errorText ||
                            (feedback.kind === 'validate' && !feedback.validateResult?.valid) ||
                            (feedback.kind === 'run' && !feedback.runResult?.success)
                              ? 'var(--status-red-border)'
                              : (feedback.validateResult?.warnings?.length ||
                                    feedback.runResult?.warnings?.length ||
                                    feedback.validateResult?.explainError)
                                ? 'var(--status-amber-border)'
                                : 'var(--status-green-border)'
                          }`,
                          borderRadius: 8,
                          padding: '8px 10px',
                          fontSize: 'var(--fs-xs)',
                          display: 'flex',
                          flexDirection: 'column',
                          gap: 6,
                        }}
                      >
                        <div
                          style={{
                            display: 'flex',
                            alignItems: 'center',
                            justifyContent: 'space-between',
                            gap: 8,
                            flexWrap: 'wrap',
                          }}
                        >
                          <Space size={6} wrap>
                            {feedback.kind === 'validate' ? (
                              feedback.validateResult?.valid ? (
                                <StatusPill tone="green">
                                  <CheckCircle2 size={11} strokeWidth={2.1} />
                                  预检通过
                                </StatusPill>
                              ) : (
                                <StatusPill tone="red">
                                  <XCircle size={11} strokeWidth={2.1} />
                                  预检未通过
                                </StatusPill>
                              )
                            ) : feedback.runResult?.success ? (
                              <StatusPill tone="green">
                                <CheckCircle2 size={11} strokeWidth={2.1} />
                                试跑成功
                              </StatusPill>
                            ) : (
                              <StatusPill tone="red">
                                <XCircle size={11} strokeWidth={2.1} />
                                试跑失败
                              </StatusPill>
                            )}

                            {(feedback.validateResult?.statementType || feedback.runResult?.statementType) && (
                              <StatusPill tone="neutral" mono>
                                {feedback.validateResult?.statementType || feedback.runResult?.statementType}
                              </StatusPill>
                            )}

                            {feedback.kind === 'validate' && feedback.validateResult?.explainChecked && (
                              <StatusPill tone={feedback.validateResult.explainError ? 'amber' : 'blue'}>
                                {feedback.validateResult.explainError
                                  ? 'EXPLAIN 告警'
                                  : 'EXPLAIN 语法已核验'}
                              </StatusPill>
                            )}

                            {feedback.kind === 'run' && feedback.runResult && (
                              <span className="mono" style={{ color: 'var(--text-secondary)' }}>
                                影响{' '}
                                <b style={{ color: 'var(--text-primary)' }}>
                                  {feedback.runResult.affectedRows.toLocaleString()}
                                </b>{' '}
                                行 · 耗时{' '}
                                <b style={{ color: 'var(--text-primary)' }}>
                                  {feedback.runResult.elapsedMs.toLocaleString()} ms
                                </b>
                              </span>
                            )}
                          </Space>

                          <Button
                            size="small"
                            type="text"
                            aria-label="关闭反馈面板"
                            icon={<X size={12} />}
                            onClick={() =>
                              setFeedbackMap((prev) => {
                                const copy = { ...prev };
                                delete copy[item.id];
                                return copy;
                              })
                            }
                            style={{ padding: '0 4px', color: 'var(--text-muted)' }}
                          />
                        </div>

                        {(() => {
                          const errText =
                            feedback.errorText ||
                            feedback.validateResult?.error ||
                            feedback.runResult?.error ||
                            '';
                          const explainErr = (feedback.validateResult?.explainError || '').trim();
                          const showExplainHint = Boolean(explainErr && !errText.includes(explainErr));
                          return (
                            <>
                              {errText && (
                                <div style={{ color: 'var(--status-red-text)', lineHeight: 1.5 }}>
                                  {errText}
                                </div>
                              )}
                              {showExplainHint && (
                                <div style={{ color: 'var(--status-amber-text)', lineHeight: 1.5 }}>
                                  执行计划探测提示：{explainErr}
                                </div>
                              )}
                            </>
                          );
                        })()}

                        {((feedback.validateResult?.warnings &&
                          feedback.validateResult.warnings.length > 0) ||
                          (feedback.runResult?.warnings &&
                            feedback.runResult.warnings.length > 0)) && (
                          <div style={{ color: 'var(--status-amber-text)', lineHeight: 1.5 }}>
                            {(
                              feedback.validateResult?.warnings ||
                              feedback.runResult?.warnings ||
                              []
                            ).map((w, wi) => (
                              <div key={wi}>• {w}</div>
                            ))}
                          </div>
                        )}

                        {(feedback.validateResult?.renderedSql || feedback.runResult?.renderedSql) && (
                          <div>
                            <div
                              style={{
                                color: 'var(--text-muted)',
                                marginBottom: 4,
                              }}
                            >
                              渲染后 SQL 预览：
                            </div>
                            <pre
                              className="terminal-box"
                              style={{
                                margin: 0,
                                padding: '6px 8px',
                                maxHeight: 130,
                                overflow: 'auto',
                                fontSize: 'var(--fs-2xs)',
                              }}
                            >
                              {feedback.validateResult?.renderedSql || feedback.runResult?.renderedSql}
                            </pre>
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
