import React, { useState } from 'react';
import { Modal, Tooltip, message } from 'antd';
import { Check, Copy, HelpCircle, Plus, Sparkles } from 'lucide-react';
import { StatusPill, type PillTone } from './GeistUI';
import { copyTextToClipboard } from '../../utils/clipboard';

export interface ContextVarTemplate {
  key: string;
  scene: string;
  why: string;
  varName: string;
  buildExpr: (ctx: { primaryTargetTable: string; targetSchema: string; sourceSchema: string; keyColRef: string }) => string;
  usageExample: string;
  tone: PillTone;
  badge: string;
}

const CONTEXT_VAR_TEMPLATES: ContextVarTemplate[] = [
  {
    key: 'cross_db_target_row',
    scene: '按条件查新库表，一次取回多列（如按日期倒序取最新一条评级或主档）',
    why: '一次查询取回新库表的多个字段，供当前行多个新表列共享，避免重复查库，也无需手写复杂子查询',
    varName: 'targetRec',
    buildExpr: ({ targetSchema, keyColRef }) =>
      `${keyColRef} != nil ? targetRow("SELECT COL_A, COL_B FROM ${targetSchema}.新库表名 WHERE KEY_COL = ? ORDER BY ENDDATE DESC", ${keyColRef}) : nil`,
    usageExample:
      '新表字段切「表达式」写 $ctx.targetRec != nil ? $ctx.targetRec.COL_A : nil（记得在前置依赖中先勾上该新库表的迁移任务）',
    tone: 'green',
    badge: '跨库查新库 · 多列',
  },
  {
    key: 'cross_db_target_sql',
    scene: '按条件查新库单个值（如查新库编码、状态或最新一条单值）',
    why: '按条件去新库查出单个值，后续多个新表字段或写入条件可直接复用',
    varName: 'targetVal',
    buildExpr: ({ targetSchema, keyColRef }) =>
      `${keyColRef} != nil ? targetSql("SELECT COL_A FROM ${targetSchema}.新库表名 WHERE KEY_COL = ? ORDER BY ID DESC", ${keyColRef}) : nil`,
    usageExample:
      "新表字段或写入条件直接写 $ctx.targetVal（查不到时返回 nil，可配 coalesce($ctx.targetVal, '默认值')）",
    tone: 'blue',
    badge: '跨库查新库 · 单值',
  },
  {
    key: 'source_lookup_row',
    scene: '查询与主表无直接关联的老库独立表，一次取回多列（如参数表、汇率表、机构配置表）',
    why: '无需把参数表/汇率表硬拼进主表关联，查出第 1 条记录后可供多个新表字段共同取值',
    varName: 'srcCfg',
    buildExpr: ({ sourceSchema }) =>
      `sourceRow("SELECT COL_A, COL_B FROM ${sourceSchema}.老库表名 WHERE PARAM_CODE = ?", 'DEFAULT_CODE')`,
    usageExample:
      '新表字段切「表达式」写 $ctx.srcCfg != nil ? $ctx.srcCfg.COL_A : nil（支持输入 . 自动提示列名）',
    tone: 'amber',
    badge: '查老库独立表 · 多列',
  },
  {
    key: 'source_lookup_sql',
    scene: '单独一条 SQL 查老库独立表的单个字段或配置值（支持无参或带 ? 参数）',
    why: '适合查与主表无直接关联的老库配置项或汇总值，算一次即可供多处字段复用',
    varName: 'srcVal',
    buildExpr: ({ sourceSchema }) =>
      `sourceSql("SELECT COL_A FROM ${sourceSchema}.老库表名 WHERE PARAM_CODE = ?", 'DEFAULT_CODE')`,
    usageExample:
      "字段公式直接写 $ctx.srcVal，或在单个字段里直接写 sourceSql(\"SELECT ... FROM 老库表 WHERE ...\")",
    tone: 'violet',
    badge: '查老库独立表 · 单值',
  },
  {
    key: 'shared_seq',
    scene: '1:N 一表拆多表，主表与子表共享同一个新自增主键',
    why: '避免主表和子表各调一次 seqNext() 拿到不同 ID 导致主外键错位',
    varName: 'newId',
    buildExpr: ({ primaryTargetTable }) => `seqNext('${primaryTargetTable}')`,
    usageExample: '主表 ID 与子表外键列均切「表达式」填 $ctx.newId',
    tone: 'blue',
    badge: '最常用 · 拆表共享 ID',
  },
  {
    key: 'table_seq_pk',
    scene: '从新库公共序列表取号（自动前缀+补零，迁完自动回写）',
    why: '自动按新库序列表规则生成带前缀补零的业务单号，迁完自动更新序列表；放 $ctx 可供主表、子表与新旧主键对照共同引用',
    varName: 'newBizPk',
    buildExpr: () => "tableSeq('BIZ_ORDER')",
    usageExample: '先在工作台配置「业务序列表」，主键及子表外键列直接填 $ctx.newBizPk',
    tone: 'green',
    badge: '业务序列表 · 自动回写',
  },
  {
    key: 'shared_snowflake',
    scene: '为单表或多表生成全局唯一 64 位雪花主键',
    why: '不依赖目标库自增序列，每行只生成一次，多张目标表可直接共用',
    varName: 'newId',
    buildExpr: () => 'snowflake()',
    usageExample: '目标表主键及关联子表外键均填 $ctx.newId',
    tone: 'violet',
    badge: '雪花主键',
  },
  {
    key: 'cross_job_idmap',
    scene: '跨任务重排主键（配合下方「记录新旧主键对照」）',
    why: '保证落库的新主键与写入 ID 映射表的新主键完全一致，供下游任务 idLookup() 使用',
    varName: 'newUid',
    buildExpr: ({ primaryTargetTable }) => `seqNext('${primaryTargetTable}')`,
    usageExample: '目标表 ID 与「新主键对照」的新主键表达式均填 $ctx.newUid',
    tone: 'green',
    badge: '跨任务外键还原',
  },
  {
    key: 'reuse_calc',
    scene: '多处字段或写入条件复用同一段复杂拼接 / 换算',
    why: '每行只计算一次，后续写入条件和多个目标字段直接引用，支持后面的变量引用前面的变量',
    varName: 'bizTag',
    buildExpr: () => "concat('MIG_', uuid32())",
    usageExample: '多个字段公式或写入条件中直接写 $ctx.bizTag',
    tone: 'amber',
    badge: '复用计算结果',
  },
];

interface Props {
  primaryTargetTable?: string;
  targetSchema?: string;
  sourceSchema?: string;
  sourceMode?: string;
  baseAlias?: string;
  onApplyTemplate?: (varName: string, expr: string, usageExample: string) => void;
}

export function ContextVarGuideModalTrigger({
  primaryTargetTable,
  targetSchema,
  sourceSchema,
  sourceMode,
  baseAlias,
  onApplyTemplate,
}: Props) {
  const [open, setOpen] = useState(false);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const resolvedTable = primaryTargetTable?.trim() || '目标表名';
  const resolvedTargetSchema = targetSchema?.trim() || 'TARGET_SCHEMA';
  const resolvedSourceSchema = sourceSchema?.trim() || 'SOURCE_SCHEMA';
  const isJoinMode = (sourceMode || '').toUpperCase() === 'JOIN';
  const resolvedKeyColRef = isJoinMode ? `${(baseAlias || 't0').trim() || 't0'}.CLTNO` : 'CLTNO';

  const handleCopyExpr = async (e: React.MouseEvent, key: string, expr: string) => {
    e.stopPropagation();
    const ok = await copyTextToClipboard(expr);
    if (ok) {
      setCopiedKey(key);
      message.success(`已复制公式：${expr}`);
      window.setTimeout(() => {
        setCopiedKey((prev) => (prev === key ? null : prev));
      }, 1600);
    } else {
      message.error('复制失败，请手动选中复制');
    }
  };

  return (
    <>
      <button
        type="button"
        className="mode-guide-trigger"
        onClick={() => setOpen(true)}
      >
        <HelpCircle size={13} strokeWidth={1.9} />
        <span>怎么用？</span>
      </button>
      <Modal
        title="公共临时变量 ($ctx) 使用说明与一键模板"
        open={open}
        onCancel={() => setOpen(false)}
        footer={null}
        centered
        width="min(920px, 94vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 180px)', overflowY: 'auto' } }}
      >
        <div className="mode-guide-box">
          <div className="mode-guide-tip">
            <Sparkles size={14} strokeWidth={2} color="var(--accent-blue)" style={{ flexShrink: 0, marginTop: 2 }} />
            <div>
              <b>一句话理解：</b>
              每处理 <b>1 行老数据</b>，系统会先按从上到下的顺序把这里的公式算一遍并存为{' '}
              <span className="code-inline">$ctx.变量名</span>；随后同一行对应的
              <b>所有目标表字段、写入条件及新旧主键对照</b>都可直接引用，保证只算一次、取值完全一致。
              <span style={{ color: 'var(--text-muted)', marginLeft: 4 }}>
                （普通 1:1 保留老主键迁移无需填写，留空即可。）
              </span>
            </div>
          </div>

          <div className="mode-guide-table-wrap">
            <table className="mode-guide-table">
              <thead>
                <tr>
                  <th>适用场景与原因</th>
                  <th style={{ width: 290, maxWidth: 320 }}>变量名与公式示例</th>
                  <th style={{ width: 132 }}>分类</th>
                  {onApplyTemplate && <th style={{ width: 78, textAlign: 'right' }}>操作</th>}
                </tr>
              </thead>
              <tbody>
                {CONTEXT_VAR_TEMPLATES.map((tpl) => {
                  const expr = tpl.buildExpr({
                    primaryTargetTable: resolvedTable,
                    targetSchema: resolvedTargetSchema,
                    sourceSchema: resolvedSourceSchema,
                    keyColRef: resolvedKeyColRef,
                  });
                  const isCopied = copiedKey === tpl.key;
                  const applyRow = () => {
                    if (!onApplyTemplate) return;
                    onApplyTemplate(tpl.varName, expr, tpl.usageExample);
                    setOpen(false);
                  };
                  return (
                    <tr
                      key={tpl.key}
                      className={onApplyTemplate ? 'is-clickable' : undefined}
                      tabIndex={onApplyTemplate ? 0 : undefined}
                      role={onApplyTemplate ? 'button' : undefined}
                      onClick={applyRow}
                      onKeyDown={
                        onApplyTemplate
                          ? (e) => {
                              if (e.key === 'Enter' || e.key === ' ') {
                                e.preventDefault();
                                applyRow();
                              }
                            }
                          : undefined
                      }
                    >
                      <td>
                        <div className="mode-guide-scenario">{tpl.scene}</div>
                        <div className="mode-guide-example">{tpl.why}</div>
                        <div className="mode-guide-example" style={{ color: 'var(--accent-blue-text)' }}>
                          用法：{tpl.usageExample}
                        </div>
                      </td>
                      <td style={{ maxWidth: 320, wordBreak: 'break-word', overflowWrap: 'anywhere' }}>
                        <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                          <span className="code-inline" style={{ alignSelf: 'flex-start', wordBreak: 'break-word' }}>
                            $ctx.{tpl.varName}
                          </span>
                          <div style={{ display: 'flex', alignItems: 'flex-start', gap: 6 }}>
                            <span
                              className="code-inline"
                              style={{
                                color: 'var(--text-secondary)',
                                whiteSpace: 'normal',
                                wordBreak: 'break-word',
                                overflowWrap: 'anywhere',
                                flex: 1,
                              }}
                            >
                              {expr}
                            </span>
                            <Tooltip title={isCopied ? '已复制' : '复制公式'}>
                              <button
                                type="button"
                                aria-label="复制公式"
                                className={`ctx-guide-copy-btn${isCopied ? ' is-copied' : ''}`}
                                onClick={(e) => handleCopyExpr(e, tpl.key, expr)}
                              >
                                {isCopied ? <Check size={12} strokeWidth={2.2} /> : <Copy size={12} strokeWidth={1.8} />}
                              </button>
                            </Tooltip>
                          </div>
                        </div>
                      </td>
                      <td>
                        <StatusPill tone={tpl.tone}>{tpl.badge}</StatusPill>
                      </td>
                      {onApplyTemplate && (
                        <td style={{ textAlign: 'right' }}>
                          <button
                            type="button"
                            className="mode-guide-apply-pill"
                            onClick={(e) => {
                              e.stopPropagation();
                              applyRow();
                            }}
                          >
                            <Plus size={11} strokeWidth={2.2} />
                            套用
                          </button>
                        </td>
                      )}
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          <div className="ctx-guide-steps">
            <span className="ctx-guide-step">
              <b>① 定义变量</b>：左侧只填变量名（如 <span className="code-inline">newId</span>，前缀{' '}
              <span className="code-inline">$ctx.</span> 自动带上）
            </span>
            <span className="ctx-guide-sep">→</span>
            <span className="ctx-guide-step">
              <b>② 引用变量</b>：右侧字段切为「表达式」输入 <span className="code-inline">$ctx.newId</span> 或{' '}
              <span className="code-inline">$ctx.targetRec.COL_A</span>（支持自动补全）
            </span>
            <span className="ctx-guide-sep">→</span>
            <span className="ctx-guide-step">
              <b>③ 验证效果</b>：点右上角「抽样试跑预览」立即查看真实计算结果
            </span>
          </div>
        </div>
      </Modal>
    </>
  );
}
