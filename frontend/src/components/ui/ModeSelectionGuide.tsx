import React, { useState } from 'react';
import { Modal } from 'antd';
import { HelpCircle, Sparkles } from 'lucide-react';
import { StatusPill, type PillTone } from './GeistUI';

export type SourceModeKey = 'SINGLE' | 'JOIN' | 'UNION' | 'CUSTOM_SQL';

export interface ModeGuideRow {
  key: string;
  scenario: string;
  example: string;
  sourceMode: SourceModeKey;
  sourceModeLabel: string;
  sourceTone: PillTone;
  targetHint: string;
  multiTarget?: boolean;
  resultBadge: string;
  resultTone: PillTone;
  selectTip: string;
  editorTip?: string;
}

export const MODE_GUIDE_ROWS: ModeGuideRow[] = [
  {
    key: '1to1',
    scenario: '单表平移 / 清洗改名 / 条件过滤',
    example: '如：老节假日表 → 新节假日表',
    sourceMode: 'SINGLE',
    sourceModeLabel: '单表',
    sourceTone: 'neutral',
    targetHint: '选 1 张',
    multiTarget: false,
    resultBadge: '1:1 单表迁移',
    resultTone: 'neutral',
    selectTip: '已切换为「单表」，下方选择 1 张老表和 1 张新表即可。',
    editorTip: '已切换为「单表」模式，在左侧选择老表并在右侧配置字段对应关系即可。',
  },
  {
    key: '1toN',
    scenario: '一个老表拆成多个新表（纵拆 / 条件分流 / 列转行炸裂）',
    example: '如：一张大票据表 → 票面主表 + 出票人表',
    sourceMode: 'SINGLE',
    sourceModeLabel: '单表',
    sourceTone: 'neutral',
    targetHint: '多选多张',
    multiTarget: true,
    resultBadge: '1:N 一表拆分',
    resultTone: 'blue',
    selectTip: '已切换为「单表」，在下方「写入的新表」中多选几张目标表即可实现一表拆分！',
    editorTip: '已切换为「单表」模式，点击右侧「添加目标表」新增更多新表即可实现一表拆分。',
  },
  {
    key: 'join',
    scenario: '多张主外键关联老表横向拼宽表',
    example: '如：承兑明细表 LEFT JOIN 承兑批次表 → 承兑宽表',
    sourceMode: 'JOIN',
    sourceModeLabel: '多表 JOIN',
    sourceTone: 'violet',
    targetHint: '选 1 张',
    multiTarget: false,
    resultBadge: 'N:1 横向合表',
    resultTone: 'violet',
    selectTip: '已切换为「多表 JOIN」，选择驱动主表与关联从表（进入编辑器后填写 ON 关联条件）。',
    editorTip: '已切换为「多表 JOIN」模式，在左侧添加关联从表并填写 ON 关联条件即可。',
  },
  {
    key: 'union',
    scenario: '多张同类分表上下叠加合并（支持智能列对齐）',
    example: '如：电票表 ∪ 纸票表 → 统一票据总表；按年分表合并',
    sourceMode: 'UNION',
    sourceModeLabel: '纵向 UNION',
    sourceTone: 'violet',
    targetHint: '选 1 张',
    multiTarget: false,
    resultBadge: 'N:1 纵向合表',
    resultTone: 'violet',
    selectTip: '已切换为「纵向 UNION」，多选需要上下叠加的老表，进入编辑器可一键智能对齐字段。',
    editorTip: '已切换为「纵向 UNION」模式，在左侧添加多张同构老表后可打开智能字段对齐工作台。',
  },
  {
    key: 'mtoN',
    scenario: '多张老表先关联拼全，再按新模型重拆成多张新表',
    example: '如：老客户主表 + 扩展表 → 新账号表 + 资料表 + 标签表',
    sourceMode: 'JOIN',
    sourceModeLabel: '多表 JOIN',
    sourceTone: 'violet',
    targetHint: '多选多张',
    multiTarget: true,
    resultBadge: 'M:N 合表并拆分',
    resultTone: 'amber',
    selectTip: '已切换为「多表 JOIN」，搭配下方多选多张目标新表即可实现 M:N 重构迁移。',
    editorTip: '已切换为「多表 JOIN」模式，在右侧点击「添加目标表」即可实现 M:N 合表并拆分。',
  },
  {
    key: 'customSql',
    scenario: 'GROUP BY 聚合汇总 / 窗口去重 / 复杂子查询加工',
    example: '如：按批次汇总笔数与总金额、ROW_NUMBER 取最新一条',
    sourceMode: 'CUSTOM_SQL',
    sourceModeLabel: '自定义 SQL',
    sourceTone: 'amber',
    targetHint: '1 张或多张',
    resultBadge: '复杂 SQL 加工',
    resultTone: 'amber',
    selectTip: '已切换为「自定义 SQL」，请输入只读 SELECT 查询（大表若可用单表/JOIN 建议优先并行分片）。',
    editorTip: '已切换为「自定义 SQL」模式，在左侧编写只读 SELECT 查询即可。',
  },
];

interface GuideContentProps {
  currentMode?: SourceModeKey;
  targetCount?: number;
  context?: 'create' | 'editor';
  onPickMode?: (mode: SourceModeKey, row: ModeGuideRow) => void;
  compact?: boolean;
}

export function ModeSelectionGuideContent({
  currentMode,
  targetCount,
  onPickMode,
  compact = false,
}: GuideContentProps) {
  return (
    <div className={`mode-guide-box${compact ? ' is-compact' : ''}`}>
      <div className="mode-guide-tip">
        <Sparkles size={14} strokeWidth={2} color="var(--accent-blue)" style={{ flexShrink: 0, marginTop: 2 }} />
        <div>
          <b>核心规律：</b>
          先选「<b>怎么读老库</b>」（4 种源模式），再选「<b>写几张新表</b>」（1 张或多张）。
          想把 <b>1 张老表拆成多张新表</b>，源模式选「<b>单表</b>」+ 目标表<b>多选</b>即可。
          {onPickMode && (
            <span style={{ color: 'var(--accent-blue-text)', marginLeft: 4 }}>
              点击下方任意场景行可直接切换对应模式。
            </span>
          )}
        </div>
      </div>

      <div className="mode-guide-table-wrap">
        <table className="mode-guide-table">
          <thead>
            <tr>
              <th>你的迁移需求</th>
              <th style={{ width: 96 }}>老表模式</th>
              <th style={{ width: 82 }}>目标新表</th>
              <th style={{ width: 126 }}>最终形态</th>
            </tr>
          </thead>
          <tbody>
            {MODE_GUIDE_ROWS.map((row) => {
              const modeMatch = currentMode === row.sourceMode;
              const active =
                modeMatch &&
                (typeof targetCount !== 'number' ||
                  row.multiTarget === undefined ||
                  (row.multiTarget ? targetCount > 1 : targetCount <= 1));
              return (
                <tr
                  key={row.key}
                  className={`${onPickMode ? 'is-clickable' : ''}${active ? ' is-current-mode' : ''}`}
                  tabIndex={onPickMode ? 0 : undefined}
                  role={onPickMode ? 'button' : undefined}
                  onClick={() => onPickMode?.(row.sourceMode, row)}
                  onKeyDown={
                    onPickMode
                      ? (e) => {
                          if (e.key === 'Enter' || e.key === ' ') {
                            e.preventDefault();
                            onPickMode(row.sourceMode, row);
                          }
                        }
                      : undefined
                  }
                  title={onPickMode ? `点击切换为「${row.sourceModeLabel}」模式` : undefined}
                >
                  <td>
                    <div className="mode-guide-scenario" style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                      <span>{row.scenario}</span>
                      {active && (
                        <StatusPill
                          tone="blue"
                          style={{ fontSize: 'calc(var(--fs-xs) - 1px)', padding: '0 6px', lineHeight: 1.5 }}
                        >
                          当前源模式
                        </StatusPill>
                      )}
                    </div>
                    <div className="mode-guide-example">{row.example}</div>
                  </td>
                  <td>
                    <StatusPill tone={row.sourceTone}>{row.sourceModeLabel}</StatusPill>
                  </td>
                  <td>
                    <span className="mode-guide-target">{row.targetHint}</span>
                  </td>
                  <td>
                    <StatusPill tone={row.resultTone}>{row.resultBadge}</StatusPill>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </div>
  );
}

interface GuideTriggerModalProps {
  currentMode?: SourceModeKey;
  targetCount?: number;
  context?: 'create' | 'editor';
  onPickMode?: (mode: SourceModeKey, row: ModeGuideRow) => void;
  label?: string;
}

export function ModeSelectionGuideModalTrigger({
  currentMode,
  targetCount,
  context,
  onPickMode,
  label = '选型速查',
}: GuideTriggerModalProps) {
  const [open, setOpen] = useState(false);

  return (
    <>
      <button
        type="button"
        className="mode-guide-trigger"
        onClick={() => setOpen(true)}
      >
        <HelpCircle size={13} strokeWidth={1.9} />
        <span>{label}</span>
      </button>
      <Modal
        title="迁移模式选型速查表（单表 / JOIN / UNION / 拆表 / 自定义 SQL）"
        open={open}
        onCancel={() => setOpen(false)}
        footer={null}
        centered
        width="min(780px, 92vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 180px)', overflowY: 'auto' } }}
      >
        <ModeSelectionGuideContent
          currentMode={currentMode}
          targetCount={targetCount}
          context={context}
          onPickMode={
            onPickMode
              ? (mode, row) => {
                  onPickMode(mode, row);
                  setOpen(false);
                }
              : undefined
          }
        />
      </Modal>
    </>
  );
}
