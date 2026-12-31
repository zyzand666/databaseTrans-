import React from 'react';
import { Tooltip } from 'antd';
import {
  Code2,
  Database,
  GitBranch,
  Hash,
  KeyRound,
  Link2,
  Search,
} from 'lucide-react';
import type { TableSequenceEntry } from '../../types/migrator';
import {
  isRichSourceIntent,
  type DeriveOutputSpec,
  type LookupCondition,
  type SourceIntent,
} from './sourceIntentCodec';

export interface SemanticBridgeDisplay {
  label: string;
  tone: 'neutral' | 'blue' | 'violet' | 'slate' | 'green' | 'amber';
}

export function getSemanticBridgeDisplay(
  intent: SourceIntent,
  normalizedMode: string
): SemanticBridgeDisplay {
  if (normalizedMode === 'DICT') return { label: '字典翻译', tone: 'blue' };
  if (normalizedMode === 'CONST' || intent.kind === 'CONST') return { label: '固定值', tone: 'slate' };
  if (intent.kind === 'PARENT_PK') return { label: '关联主表', tone: 'blue' };
  if (intent.kind === 'SHARED_SPLIT_PK') {
    return { label: intent.isPkShare === false ? '引用拆表' : '共用主键', tone: 'blue' };
  }
  if (intent.kind === 'TARGET_LOOKUP' || intent.kind === 'TARGET_LOOKUP_SQL') {
    return { label: '查新库', tone: 'green' };
  }
  if (intent.kind === 'SOURCE_LOOKUP' || intent.kind === 'SOURCE_LOOKUP_SQL') {
    return { label: '查老库', tone: 'amber' };
  }
  if (intent.kind === 'ID_GEN') return { label: '生成ID', tone: 'violet' };
  if (intent.kind === 'TARGET_DERIVE') return { label: '联动新表', tone: 'violet' };
  if (intent.kind === 'RAW_EXPR' && intent.backedByCtxVar) {
    return { label: '共享公式', tone: 'violet' };
  }
  if (normalizedMode === 'EXPR' || intent.kind === 'RAW_EXPR') return { label: '公式', tone: 'violet' };
  return { label: '直连', tone: 'neutral' };
}

export function isRichVisualIntent(intent: SourceIntent): boolean {
  return isRichSourceIntent(intent);
}

export interface SourceIntentPillProps {
  intent: SourceIntent;
  rawExpr?: string;
  tableSeqEntries?: TableSequenceEntry[];
  status?: 'error' | 'warning';
  focusedStyle?: React.CSSProperties;
  onClick: () => void;
}

function formatLookupConditionVal(c: LookupCondition): string {
  if (c.valType === 'TARGET_COL') return `新表.${c.val}`;
  if (c.valType === 'SOURCE_COL') return c.val;
  return `'${c.val}'`;
}

function formatDeriveOutputBrief(spec?: DeriveOutputSpec): string {
  if (!spec || spec.kind === 'NULL') return 'NULL';
  if (spec.kind === 'SELF_TGT') return '沿用原值';
  if (spec.kind === 'SOURCE_COL') return spec.value?.trim() || '老表列';
  if (spec.kind === 'TARGET_COL') return spec.value?.trim() ? `新表.${spec.value.trim()}` : '新表字段';
  if (spec.kind === 'EXPR') return '公式';
  const v = spec.value ?? '';
  if (v === '') return '空串';
  return v.length > 14 ? `${v.slice(0, 14)}…` : v;
}

export default function SourceIntentPill({
  intent,
  rawExpr,
  tableSeqEntries,
  status,
  focusedStyle,
  onClick,
}: SourceIntentPillProps) {
  let toneClass = 'is-violet';
  let icon: React.ReactNode = <Code2 size={12} strokeWidth={2} />;
  let tag = '';
  let mainText = '';
  let subText = '';
  let extraBadge = '';
  let subBadge = '';

  if (intent.kind === 'PARENT_PK') {
    toneClass = 'is-blue';
    icon = <KeyRound size={12} strokeWidth={2} />;
    tag = '主表ID';
    mainText = intent.parentTargetTable || intent.parentJobName || intent.domain;
    subText = `按 ${intent.localCol}${intent.trimKey ? ' (去空格)' : ''} 匹配${intent.defaultVal ? ` · 默认:${intent.defaultVal}` : ''}`;
  } else if (intent.kind === 'SHARED_SPLIT_PK') {
    toneClass = 'is-blue';
    icon = <Link2 size={12} strokeWidth={2} />;
    const isFormulaShare = intent.sourceKind === 'FORMULA' || intent.sourceKind === 'CTX_VAR';
    tag = intent.isPkShare === false ? '引用拆表' : '共用主键';
    const tablePrefix =
      typeof intent.primaryTargetIdx === 'number' ? `表${intent.primaryTargetIdx + 1} ` : '';
    mainText = intent.primaryTable
      ? `${tablePrefix}${intent.primaryTable}.${intent.primaryTargetCol || 'ID'}`
      : `$ctx.${intent.ctxVarName || 'newId'}`;
    if (isFormulaShare) {
      subText = intent.genSummary
        ? `与拆表共用公式：${intent.genSummary}`
        : '与拆表共用同一公式计算结果';
    } else {
      subText = intent.genSummary
        ? `与拆表共用 ${intent.genSummary}`
        : '与拆表共用同一个新ID';
    }
    if (intent.routeGuarded) {
      subBadge = '分流守卫';
    }
  } else if (intent.kind === 'RAW_EXPR' && intent.backedByCtxVar) {
    toneClass = 'is-violet';
    icon = <Code2 size={12} strokeWidth={2} />;
    tag = '共享公式';
    const compactExpr = intent.expr.replace(/\s+/g, ' ').trim();
    mainText = compactExpr.length > 40 ? `${compactExpr.slice(0, 40)}…` : compactExpr;
    subText = '拆表共用此计算结果 · 点击可同步修改或单独编辑';
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `共用×${(intent.sharedPeerCount || 0) + 1}列`;
    }
    if (intent.routeGuarded) {
      subBadge = '分流守卫';
    }
  } else if (intent.kind === 'TARGET_LOOKUP') {
    toneClass = 'is-green';
    icon = <Search size={12} strokeWidth={2} />;
    tag = '查新库';
    mainText = `${intent.table}.${intent.returnCol}`;
    const condDesc = intent.conditions
      .map((c) => `${c.col}=${formatLookupConditionVal(c)}`)
      .join(' 且 ');
    const orderDesc = intent.orderByCol
      ? ` · 按 ${intent.orderByCol} ${intent.orderDir === 'ASC' ? '升序' : '取最新'}`
      : '';
    const defDesc = intent.defaultVal !== undefined && intent.defaultVal !== ''
      ? ` · 默认:${intent.defaultVal}`
      : '';
    subText = `${condDesc || '按条件查表'}${orderDesc}${defDesc}`;
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `共用×${(intent.sharedPeerCount || 0) + 1}列`;
    }
  } else if (intent.kind === 'TARGET_LOOKUP_SQL') {
    toneClass = 'is-green';
    icon = <Search size={12} strokeWidth={2} />;
    tag = '查新库(SQL)';
    mainText = intent.returnCol
      ? `${intent.tableHint || intent.backedByCtxVar || 'SQL'}.${intent.returnCol}`
      : intent.tableHint || '自定义查询';
    const compactSql = intent.sql.replace(/\s+/g, ' ').trim();
    const sqlExcerpt = compactSql.length > 48 ? `${compactSql.slice(0, 48)}…` : compactSql;
    const defDesc = intent.defaultVal !== undefined && intent.defaultVal !== ''
      ? ` · 默认:${intent.defaultVal}`
      : '';
    subText = `${sqlExcerpt}${defDesc}`;
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `共用×${(intent.sharedPeerCount || 0) + 1}列`;
    }
  } else if (intent.kind === 'SOURCE_LOOKUP') {
    toneClass = 'is-amber';
    icon = <Database size={12} strokeWidth={2} />;
    tag = '查老库';
    mainText = `${intent.table}.${intent.returnCol}`;
    const condDesc = intent.conditions
      .map((c) => `${c.col}=${formatLookupConditionVal(c)}`)
      .join(' 且 ');
    const orderDesc = intent.orderByCol
      ? ` · 按 ${intent.orderByCol} ${intent.orderDir === 'ASC' ? '升序' : '取最新'}`
      : '';
    const defDesc = intent.defaultVal !== undefined && intent.defaultVal !== ''
      ? ` · 默认:${intent.defaultVal}`
      : '';
    subText = `${condDesc || '按条件查表'}${orderDesc}${defDesc}`;
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `共用×${(intent.sharedPeerCount || 0) + 1}列`;
    }
  } else if (intent.kind === 'SOURCE_LOOKUP_SQL') {
    toneClass = 'is-amber';
    icon = <Database size={12} strokeWidth={2} />;
    tag = '查老库(SQL)';
    mainText = intent.returnCol
      ? `${intent.tableHint || intent.backedByCtxVar || 'SQL'}.${intent.returnCol}`
      : intent.tableHint || '自定义查询';
    const compactSql = intent.sql.replace(/\s+/g, ' ').trim();
    const sqlExcerpt = compactSql.length > 48 ? `${compactSql.slice(0, 48)}…` : compactSql;
    const defDesc = intent.defaultVal !== undefined && intent.defaultVal !== ''
      ? ` · 默认:${intent.defaultVal}`
      : '';
    subText = `${sqlExcerpt}${defDesc}`;
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `共用×${(intent.sharedPeerCount || 0) + 1}列`;
    }
  } else if (intent.kind === 'ID_GEN') {
    toneClass = 'is-violet';
    icon = <Hash size={12} strokeWidth={2} />;
    if (intent.genType === 'TABLE_SEQ') {
      tag = '序列表';
      mainText = intent.seqCode || '未选编码';
      const entry = tableSeqEntries?.find(
        (e) => e.code.toLowerCase() === (intent.seqCode || '').toLowerCase()
      );
      const previewVal =
        entry?.formattedNextPreview ||
        (entry?.nextPreview !== undefined && entry?.nextPreview !== null ? String(entry.nextPreview) : '');
      const padSuffix = intent.padWidth && intent.padWidth > 0 ? `${intent.padWidth}位` : '';
      if (previewVal && padSuffix) {
        extraBadge = `下号 ${previewVal} · ${padSuffix}`;
      } else if (previewVal) {
        extraBadge = `下号 ${previewVal}`;
      } else if (padSuffix) {
        extraBadge = `${padSuffix}补零`;
      }
    } else if (intent.genType === 'SEQ_NEXT') {
      tag = '数字自增';
      mainText = intent.seqTargetTable || '连续递增';
    } else if (intent.genType === 'SNOWFLAKE') {
      tag = '雪花 ID';
      mainText = '全局唯一数字';
    } else if (intent.genType === 'UUID7_32' || intent.genType === 'UUID7') {
      tag = 'UUIDv7';
      mainText = intent.genType === 'UUID7_32' ? '32位有序随机ID' : '36位有序随机ID';
    } else {
      tag = 'UUID';
      mainText = intent.genType === 'UUID32' ? '32位随机字符' : '36位随机字符';
    }
    subText = intent.exposeForChildren
      ? `可供子表关联（按 ${intent.oldKeyCol || 'PK'}）`
      : '点击修改，或开启子表关联';
  } else if (intent.kind === 'TARGET_DERIVE') {
    toneClass = 'is-violet';
    icon = <GitBranch size={12} strokeWidth={2} />;
    tag = '联动新表';
    const refCol = intent.targetCol || '未选列';
    if (intent.deriveMode === 'RULES') {
      const ruleCount = intent.rules?.length || 0;
      const elseLabel = formatDeriveOutputBrief(intent.elseOutput);
      mainText = `${refCol} → ${ruleCount} 条分支规则`;
      subText =
        intent.elseOutput && intent.elseOutput.kind !== 'NULL'
          ? `按新表字段推导 (兜底: ${elseLabel})`
          : '按新表字段推导 (兜底: NULL)';
      extraBadge = `${ruleCount}分支`;
    } else if (intent.deriveMode === 'DICT') {
      mainText = `${refCol} → 字典: ${intent.dictCode || '未选字典'}`;
      subText =
        intent.dictDefaultVal !== undefined && intent.dictDefaultVal !== ''
          ? `未命中默认: ${intent.dictDefaultVal}`
          : '按新表已算列查项目字典';
      extraBadge = '字典';
    } else if (intent.deriveMode === 'DIRECT') {
      mainText = `直接复用 ${refCol}`;
      subText = '读取新表该列最终结果（可叠加右侧清洗）';
    } else {
      mainText = `联动 ${refCol} · 公式`;
      const compactExpr = (intent.expr || '').replace(/\s+/g, ' ').trim();
      subText = compactExpr
        ? compactExpr.length > 42
          ? `${compactExpr.slice(0, 42)}…`
          : compactExpr
        : '基于新表字段自由公式';
      extraBadge = '公式';
    }
  }

  const tooltipContent = (
    <div style={{ maxWidth: 360, fontSize: 'var(--fs-xs)', lineHeight: 1.55 }}>
      <div style={{ fontWeight: 600, marginBottom: 4 }}>
        {tag} · {mainText}
      </div>
      {subText && <div style={{ opacity: 0.9, marginBottom: 4 }}>{subText}</div>}
      {rawExpr && (
        <div style={{ marginTop: 4 }}>
          <div style={{ fontSize: 'var(--fs-2xs)', opacity: 0.78, marginBottom: 2 }}>
            底层表达式：
          </div>
          <div
            className="mono"
            style={{
              fontSize: 'var(--fs-2xs)',
              padding: '4px 6px',
              borderRadius: 4,
              background: 'rgba(255,255,255,0.1)',
              wordBreak: 'break-all',
            }}
          >
            {rawExpr}
          </div>
        </div>
      )}
      <div style={{ marginTop: 4, opacity: 0.72, fontSize: 'var(--fs-2xs)' }}>
        点击修改配置
      </div>
    </div>
  );

  return (
    <Tooltip title={tooltipContent} mouseEnterDelay={0.35}>
      <div
        role="button"
        tabIndex={0}
        className={`fm-intent-pill ${toneClass}${status ? ` is-status-${status}` : ''}`}
        style={focusedStyle}
        onClick={onClick}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            onClick();
          }
        }}
      >
        <div className="fm-intent-pill-head">
          <span className="fm-intent-pill-icon">{icon}</span>
          <span className="fm-intent-pill-tag">{tag}</span>
          <span className="mono fm-intent-pill-main">{mainText}</span>
          {extraBadge && <span className="mono fm-intent-pill-badge">{extraBadge}</span>}
        </div>
        {(subText || subBadge) && (
          <div className="fm-intent-pill-sub-row">
            {subText && <span className="fm-intent-pill-sub">{subText}</span>}
            {subBadge && <span className="mono fm-intent-pill-badge is-guard">{subBadge}</span>}
          </div>
        )}
      </div>
    </Tooltip>
  );
}
