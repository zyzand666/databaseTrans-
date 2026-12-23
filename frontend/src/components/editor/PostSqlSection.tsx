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
  Select,
  Space,
  Switch,
  Tooltip,
  message,
} from 'antd';
import {
  AlertTriangle,
  ArrowDown,
  ArrowUp,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Copy,
  HelpCircle,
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
  ColumnMeta,
  PostSqlRunResult,
  PostSqlSpec,
  PostSqlValidateResult,
  TableSummary,
} from '../../types/migrator';
import { copyTextToClipboard } from '../../utils/clipboard';
import { StatusPill } from '../ui/GeistUI';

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
}

interface StaticRiskResult {
  errors: string[];
  warnings: string[];
  statementType?: string;
}

const ALLOWED_START_KEYWORDS = new Set(['UPDATE', 'DELETE', 'MERGE', 'INSERT', 'WITH', 'ANALYZE']);
const FORBIDDEN_START_KEYWORDS = new Set([
  'DROP',
  'TRUNCATE',
  'ALTER',
  'CREATE',
  'GRANT',
  'REVOKE',
  'CALL',
  'EXEC',
  'EXECUTE',
  'BEGIN',
  'DECLARE',
  'SHUTDOWN',
  'COMMIT',
  'ROLLBACK',
  'SELECT',
]);

/**
 * Strip SQL single-line comments, block comments, single-quoted strings and double-quoted identifiers
 * so client-side static risk detection won't be fooled by semicolons or keywords inside literals.
 */
function stripCommentsAndLiterals(raw: string): string {
  return (raw || '')
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/--[^\r\n]*/g, ' ')
    .replace(/'(?:''|[^'])*'/g, "''")
    .replace(/"(?:""|[^"])*"/g, '""');
}

function analyzePostSqlRisk(rawSql: string): StaticRiskResult {
  const errors: string[] = [];
  const warnings: string[] = [];
  const trimmed = (rawSql || '').trim();
  if (!trimmed) {
    return { errors, warnings };
  }

  const cleaned = stripCommentsAndLiterals(trimmed).trim();
  const withoutTrailingSemi = cleaned.replace(/;\s*$/, '').trim();
  if (!withoutTrailingSemi) {
    return { errors, warnings };
  }

  if (withoutTrailingSemi.includes(';')) {
    errors.push('检测到分号分隔的多条 SQL 语句：每个步骤仅允许配置单条清洗 SQL（请拆分为多个步骤）。');
  }

  const firstWordMatch = withoutTrailingSemi.match(/^([A-Za-z_]+)/);
  const firstWord = firstWordMatch ? firstWordMatch[1].toUpperCase() : '';
  let statementType: string | undefined = firstWord || undefined;

  if (firstWord && FORBIDDEN_START_KEYWORDS.has(firstWord)) {
    if (firstWord === 'SELECT') {
      errors.push('禁止配置纯 SELECT 查询语句，仅允许 UPDATE / DELETE / MERGE / INSERT / WITH+DML / ANALYZE。');
    } else if (firstWord === 'CALL' || firstWord === 'EXEC' || firstWord === 'EXECUTE' || firstWord === 'BEGIN') {
      errors.push(`暂不支持存储过程或匿名块（${firstWord}），请使用单条标准 DML 清洗语句。`);
    } else {
      errors.push(`禁止执行高危 DDL / 控制语句（${firstWord}），仅允许单条 DML 或 ANALYZE。`);
    }
  } else if (firstWord && !ALLOWED_START_KEYWORDS.has(firstWord)) {
    errors.push(`不支持以「${firstWord}」开头的语句，仅允许 UPDATE / DELETE / MERGE / INSERT / WITH / ANALYZE。`);
  }

  if (firstWord === 'WITH') {
    const dmlMatch = withoutTrailingSemi.match(/\b(UPDATE|DELETE|INSERT|MERGE)\b/i);
    if (dmlMatch) {
      statementType = `WITH ${dmlMatch[1].toUpperCase()}`;
    }
  }

  if ((firstWord === 'UPDATE' || firstWord === 'DELETE') && !/\bWHERE\b/i.test(withoutTrailingSemi)) {
    warnings.push(
      `检测到无 WHERE 条件的 ${firstWord} 语句，执行时将影响整张目标表，请确认是否符合预期。`
    );
  }

  return { errors, warnings, statementType };
}

function createPostSqlId(): string {
  return `psql_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`;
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

export default function PostSqlSection({
  projectId,
  targetSchema,
  targetTable,
  targetTables,
  targetColumns,
  postSqls,
  onChange,
  loadTargetTableColumns,
}: PostSqlSectionProps) {
  const [collapsedMap, setCollapsedMap] = useState<Record<string, boolean>>({});
  const [validatingMap, setValidatingMap] = useState<Record<string, boolean>>({});
  const [runningMap, setRunningMap] = useState<Record<string, boolean>>({});
  const [feedbackMap, setFeedbackMap] = useState<Record<string, ItemFeedback>>({});

  const enabledCount = useMemo(
    () => postSqls.filter((item) => item && item.enabled !== false).length,
    [postSqls]
  );

  const primaryKeyHint = useMemo(() => {
    const pk = targetColumns.find((c) => c.primaryKey);
    return pk?.name || 'ID';
  }, [targetColumns]);

  const tableDisplay = targetTable || '${targetTable}';

  const buildTemplateSpec = (tplKey: 'self_backfill' | 'join_aggregate' | 'clean_invalid'): PostSqlSpec => {
    const pk = primaryKeyHint;
    if (tplKey === 'self_backfill') {
      return {
        id: createPostSqlId(),
        name: '同表自关联回填字段',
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
        id: createPostSqlId(),
        name: '按新库关联表聚合更新',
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
      id: createPostSqlId(),
      name: '清理迁移后无效/空值记录',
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
      id: createPostSqlId(),
      name: `清洗步骤 ${postSqls.length + 1}`,
      enabled: true,
      sql: '',
      onError: 'FAIL_JOB',
      runWhenZeroRows: false,
      timeoutSec: 300,
    };
    onChange([...postSqls, nextItem]);
    setCollapsedMap((prev) => ({ ...prev, [nextItem.id]: false }));
  };

  const handleAddTemplate = (tplKey: 'self_backfill' | 'join_aggregate' | 'clean_invalid') => {
    const nextItem = buildTemplateSpec(tplKey);
    onChange([...postSqls, nextItem]);
    setCollapsedMap((prev) => ({ ...prev, [nextItem.id]: false }));
    message.success(`已添加模板「${nextItem.name}」，请按实际目标表列名调整 SQL`);
  };

  const handlePatchItem = (id: string, patch: Partial<PostSqlSpec>) => {
    onChange(postSqls.map((it) => (it.id === id ? { ...it, ...patch } : it)));
  };

  const handleMove = (index: number, delta: -1 | 1) => {
    const targetIdx = index + delta;
    if (targetIdx < 0 || targetIdx >= postSqls.length) return;
    const next = [...postSqls];
    const [moved] = next.splice(index, 1);
    next.splice(targetIdx, 0, moved);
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
    setValidatingMap((prev) => ({ ...prev, [item.id]: true }));
    try {
      const res = await api.validatePostSql({
        projectId,
        targetSchema,
        targetTable,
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
    if (!item.sql?.trim()) {
      message.warning('请先填写清洗 SQL 再试跑');
      return;
    }
    setRunningMap((prev) => ({ ...prev, [item.id]: true }));
    try {
      const res = await api.executePostSqlOnce({
        projectId,
        targetSchema,
        targetTable,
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

  return (
    <div id="editor-target-post-sql" className="editor-advanced-card">
      <div className="editor-advanced-card-head" style={{ flexWrap: 'wrap' }}>
        <div className="editor-advanced-card-title" style={{ flexWrap: 'wrap' }}>
          <Sparkles size={13} strokeWidth={2} color="var(--brand-primary)" style={{ flexShrink: 0 }} />
          <span>迁后清洗 SQL（Post-SQL）</span>
          <Tooltip title="目标表全部分片写入且自增序列同步完成后、在推进增量水位线之前，按序在目标库执行单条独立事务清洗 SQL。支持 ${targetSchema}、${targetTable}、${batchNo} 占位符。">
            <HelpCircle
              size={13}
              strokeWidth={1.9}
              style={{ color: 'var(--text-muted)', cursor: 'help', flexShrink: 0 }}
            />
          </Tooltip>
          <StatusPill tone={enabledCount > 0 ? 'violet' : 'neutral'} mono>
            {enabledCount > 0
              ? `已启用 ${enabledCount}/${postSqls.length}`
              : postSqls.length > 0
                ? `共 ${postSqls.length} 条（已停用）`
                : '未配置'}
          </StatusPill>
        </div>
        <Space size={6} wrap>
          <Dropdown
            trigger={['click']}
            menu={{
              items: [
                {
                  key: 'self_backfill',
                  label: '1. 同表自关联回填字段',
                },
                {
                  key: 'join_aggregate',
                  label: '2. 按新库关联表聚合更新',
                },
                {
                  key: 'clean_invalid',
                  label: '3. 清理迁移后无效/空值记录',
                },
              ],
              onClick: ({ key }) =>
                handleAddTemplate(key as 'self_backfill' | 'join_aggregate' | 'clean_invalid'),
            }}
          >
            <Button size="small" icon={<Sparkles size={12} strokeWidth={1.9} />}>
              常用模板 <ChevronDown size={12} style={{ marginLeft: 2, verticalAlign: 'middle' }} />
            </Button>
          </Dropdown>
          <Button
            size="small"
            type="primary"
            icon={<Plus size={13} strokeWidth={2.1} />}
            onClick={handleAddEmpty}
          >
            添加清洗 SQL
          </Button>
        </Space>
      </div>

      {postSqls.length === 0 ? (
        <div className="editor-advanced-card-desc">
          适用于全量/增量写入 <span className="code-inline">{tableDisplay}</span> 后的目标库就地清洗场景（如：同表父子关联回填、跨表聚合重算、清理无效脏记录、执行{' '}
          <span className="code-inline">ANALYZE</span> 刷新统计信息）。每条步骤以独立事务执行，支持语法预检与单独试跑。
        </div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          {postSqls.map((item, idx) => {
            const isCollapsed = Boolean(collapsedMap[item.id]);
            const risk = analyzePostSqlRisk(item.sql);
            const feedback = feedbackMap[item.id];
            const isFeedbackStale = Boolean(feedback && feedback.sqlSnapshot !== item.sql);
            const validating = Boolean(validatingMap[item.id]);
            const running = Boolean(runningMap[item.id]);

            return (
              <div
                key={item.id}
                className="form-section-group"
                style={{
                  marginBottom: 0,
                  padding: '10px 12px',
                  opacity: item.enabled === false ? 0.72 : 1,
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
                      tone={item.enabled === false ? 'neutral' : 'blue'}
                      mono
                      style={{ flexShrink: 0 }}
                    >
                      #{idx + 1}
                    </StatusPill>
                    <Input
                      size="small"
                      style={{ maxWidth: 320, flex: 1 }}
                      placeholder={`清洗步骤 ${idx + 1}（如：同表回填父级名称）`}
                      value={item.name}
                      onChange={(e) => handlePatchItem(item.id, { name: e.target.value })}
                    />
                    {risk.statementType && (
                      <StatusPill tone="neutral" mono style={{ flexShrink: 0 }}>
                        {risk.statementType}
                      </StatusPill>
                    )}
                    {isCollapsed && risk.errors.length > 0 && (
                      <StatusPill tone="red" style={{ flexShrink: 0 }}>
                        存在语法/安全错误
                      </StatusPill>
                    )}
                    {isCollapsed && risk.errors.length === 0 && risk.warnings.length > 0 && (
                      <StatusPill tone="amber" style={{ flexShrink: 0 }}>
                        无 WHERE 风险
                      </StatusPill>
                    )}
                  </div>

                  <Space size={4} wrap>
                    <Tooltip title={item.enabled === false ? '已停用，迁移执行时将跳过此步骤' : '已启用，迁移完成后自动执行'}>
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
                    <Tooltip title="上移执行顺序">
                      <Button
                        size="small"
                        type="text"
                        disabled={idx === 0}
                        aria-label="上移步骤"
                        icon={<ArrowUp size={13} strokeWidth={2} />}
                        onClick={() => handleMove(idx, -1)}
                      />
                    </Tooltip>
                    <Tooltip title="下移执行顺序">
                      <Button
                        size="small"
                        type="text"
                        disabled={idx === postSqls.length - 1}
                        aria-label="下移步骤"
                        icon={<ArrowDown size={13} strokeWidth={2} />}
                        onClick={() => handleMove(idx, 1)}
                      />
                    </Tooltip>
                    {item.sql?.trim() ? (
                      <Popconfirm
                        title="确认删除该条迁后清洗 SQL？"
                        okText="删除"
                        cancelText="取消"
                        okButtonProps={{ danger: true }}
                        onConfirm={() => handleDelete(item.id)}
                      >
                        <Tooltip title="删除步骤">
                          <Button
                            size="small"
                            type="text"
                            danger
                            aria-label="删除步骤"
                            icon={<Trash2 size={13} strokeWidth={2} />}
                          />
                        </Tooltip>
                      </Popconfirm>
                    ) : (
                      <Tooltip title="删除步骤">
                        <Button
                          size="small"
                          type="text"
                          danger
                          aria-label="删除步骤"
                          icon={<Trash2 size={13} strokeWidth={2} />}
                          onClick={() => handleDelete(item.id)}
                        />
                      </Tooltip>
                    )}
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
                              label: '失败阻断任务与下游（默认）',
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
                          <span>0 行写入时执行</span>
                          <Tooltip title="默认关闭：当本次迁移写入 0 行（如增量同步空跑）时自动跳过本清洗 SQL，防止误刷全表；开启后无论写入行数是否为 0 都会执行。">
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
                            borderRadius: 6,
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
                            {item.runWhenZeroRows ? '空跑仍执行' : '0 行时跳过'}
                          </span>
                        </div>
                      </Col>
                      <Col xs={12} sm={7}>
                        <div className="editor-advanced-field-label">单步超时（秒）</div>
                        <InputNumber
                          size="small"
                          className="mono"
                          min={5}
                          max={7200}
                          step={30}
                          style={{ width: '100%' }}
                          value={item.timeoutSec ?? 300}
                          onChange={(val) =>
                            handlePatchItem(item.id, {
                              timeoutSec: typeof val === 'number' && val > 0 ? val : 300,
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
                          目标库清洗 SQL（仅允许单条 DML / ANALYZE，自动切换至目标 Schema 执行）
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
                                  fontSize: 11,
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
                          placeholder="仅允许单条 UPDATE / DELETE / MERGE / INSERT / ANALYZE 语句，支持 ${targetSchema}、${targetTable}、${batchNo} 占位符，输入 @ 或别名. 可自动补全新库表与字段..."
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
                            disabled={!item.sql?.trim() || running}
                            icon={<ShieldCheck size={13} strokeWidth={1.9} />}
                            onClick={() => void handleValidate(item)}
                          >
                            语法预检
                          </Button>
                        </Tooltip>
                        <Popconfirm
                          title="确认立即在目标库真实执行此清洗 SQL？"
                          description={
                            <div style={{ maxWidth: 320 }}>
                              该操作将在目标库以独立事务真实执行并提交变更，直接修改目标表{' '}
                              <span className="code-inline">{tableDisplay}</span> 数据！建议先点击「语法预检」核对渲染后的 SQL。
                            </div>
                          }
                          okText="确认试跑"
                          cancelText="取消"
                          okButtonProps={{ danger: true }}
                          disabled={!item.sql?.trim() || risk.errors.length > 0 || validating || running}
                          onConfirm={() => void handleExecuteOnce(item)}
                        >
                          <Button
                            size="small"
                            loading={running}
                            disabled={!item.sql?.trim() || risk.errors.length > 0 || validating}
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

                        {(feedback.errorText ||
                          feedback.validateResult?.error ||
                          feedback.runResult?.error) && (
                          <div style={{ color: 'var(--status-red-text)', lineHeight: 1.5 }}>
                            {feedback.errorText ||
                              feedback.validateResult?.error ||
                              feedback.runResult?.error}
                          </div>
                        )}

                        {feedback.validateResult?.explainError && (
                          <div style={{ color: 'var(--status-amber-text)', lineHeight: 1.5 }}>
                            执行计划探测提示：{feedback.validateResult.explainError}
                          </div>
                        )}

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
                                fontSize: 11.5,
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
