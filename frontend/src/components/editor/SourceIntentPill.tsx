import React from 'react';
import { Tooltip } from 'antd';
import {
  Code2,
  Database,
  Hash,
  KeyRound,
  Link2,
  Search,
} from 'lucide-react';
import type { TableSequenceEntry } from '../../types/migrator';
import type { SourceIntent } from './sourceIntentCodec';

export interface SemanticBridgeDisplay {
  label: string;
  tone: 'neutral' | 'blue' | 'violet' | 'slate' | 'green' | 'amber';
}

export function getSemanticBridgeDisplay(
  intent: SourceIntent,
  normalizedMode: string
): SemanticBridgeDisplay {
  if (normalizedMode === 'DICT') return { label: '字典翻译', tone: 'blue' };
  if (normalizedMode === 'CONST' || intent.kind === 'CONST') return { label: '固定常量', tone: 'slate' };
  if (intent.kind === 'PARENT_PK') return { label: '主外键', tone: 'blue' };
  if (intent.kind === 'SHARED_SPLIT_PK') return { label: '共享主键', tone: 'blue' };
  if (intent.kind === 'TARGET_LOOKUP' || intent.kind === 'TARGET_LOOKUP_SQL') {
    return { label: '查新库', tone: 'green' };
  }
  if (intent.kind === 'SOURCE_LOOKUP' || intent.kind === 'SOURCE_LOOKUP_SQL') {
    return { label: '查老库', tone: 'amber' };
  }
  if (intent.kind === 'ID_GEN') return { label: '自动发号', tone: 'violet' };
  if (normalizedMode === 'EXPR' || intent.kind === 'RAW_EXPR') return { label: '公式计算', tone: 'violet' };
  return { label: '字段映射', tone: 'neutral' };
}

export function isRichVisualIntent(intent: SourceIntent): boolean {
  return (
    intent.kind === 'PARENT_PK' ||
    intent.kind === 'SHARED_SPLIT_PK' ||
    intent.kind === 'TARGET_LOOKUP' ||
    intent.kind === 'TARGET_LOOKUP_SQL' ||
    intent.kind === 'SOURCE_LOOKUP' ||
    intent.kind === 'SOURCE_LOOKUP_SQL' ||
    intent.kind === 'ID_GEN'
  );
}

interface SourceIntentPillProps {
  intent: SourceIntent;
  rawExpr?: string;
  tableSeqEntries?: TableSequenceEntry[];
  status?: 'error' | 'warning';
  focusedStyle?: React.CSSProperties;
  onClick: () => void;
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

  if (intent.kind === 'PARENT_PK') {
    toneClass = 'is-blue';
    icon = <KeyRound size={12} strokeWidth={2} />;
    tag = '主表新ID';
    mainText = intent.parentTargetTable || intent.parentJobName || intent.domain;
    subText = `按 ${intent.localCol}${intent.trimKey ? ' (去空格)' : ''} 换算${intent.defaultVal ? ` · 兜底:${intent.defaultVal}` : ''}`;
  } else if (intent.kind === 'SHARED_SPLIT_PK') {
    toneClass = 'is-blue';
    icon = <Link2 size={12} strokeWidth={2} />;
    tag = '共享主表主键';
    mainText = intent.primaryTable
      ? `${intent.primaryTable}.${intent.primaryTargetCol || 'ID'}`
      : `$ctx.${intent.ctxVarName || 'newId'}`;
    subText = intent.genSummary ? `与主表共用 ${intent.genSummary}` : '与主表共用同一新发号';
  } else if (intent.kind === 'TARGET_LOOKUP') {
    toneClass = 'is-green';
    icon = <Search size={12} strokeWidth={2} />;
    tag = '查新库';
    mainText = `${intent.table}.${intent.returnCol}`;
    const condDesc = intent.conditions
      .map((c) => `${c.col}=${c.valType === 'SOURCE_COL' ? c.val : `'${c.val}'`}`)
      .join(' & ');
    const orderDesc = intent.orderByCol
      ? ` · 按 ${intent.orderByCol} ${intent.orderDir === 'ASC' ? '升序' : '最新'}`
      : '';
    subText = `${condDesc || '条件查库'}${orderDesc}`;
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `合并×${(intent.sharedPeerCount || 0) + 1}列`;
    }
  } else if (intent.kind === 'TARGET_LOOKUP_SQL') {
    toneClass = 'is-green';
    icon = <Search size={12} strokeWidth={2} />;
    tag = '查新库(SQL)';
    mainText = intent.returnCol
      ? `${intent.tableHint || intent.backedByCtxVar || 'SQL'}.${intent.returnCol}`
      : intent.tableHint || '自定义查询';
    subText = intent.sql.length > 48 ? `${intent.sql.slice(0, 48)}…` : intent.sql;
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `合并×${(intent.sharedPeerCount || 0) + 1}列`;
    }
  } else if (intent.kind === 'SOURCE_LOOKUP') {
    toneClass = 'is-amber';
    icon = <Database size={12} strokeWidth={2} />;
    tag = '查老库';
    mainText = `${intent.table}.${intent.returnCol}`;
    const condDesc = intent.conditions
      .map((c) => `${c.col}=${c.valType === 'SOURCE_COL' ? c.val : `'${c.val}'`}`)
      .join(' & ');
    const orderDesc = intent.orderByCol
      ? ` · 按 ${intent.orderByCol} ${intent.orderDir === 'ASC' ? '升序' : '最新'}`
      : '';
    subText = `${condDesc || '老库独立表'}${orderDesc}`;
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `合并×${(intent.sharedPeerCount || 0) + 1}列`;
    }
  } else if (intent.kind === 'SOURCE_LOOKUP_SQL') {
    toneClass = 'is-amber';
    icon = <Database size={12} strokeWidth={2} />;
    tag = '查老库(SQL)';
    mainText = intent.returnCol
      ? `${intent.tableHint || intent.backedByCtxVar || 'SQL'}.${intent.returnCol}`
      : intent.tableHint || '自定义查询';
    subText = intent.sql.length > 48 ? `${intent.sql.slice(0, 48)}…` : intent.sql;
    if ((intent.sharedPeerCount || 0) > 0) {
      extraBadge = `合并×${(intent.sharedPeerCount || 0) + 1}列`;
    }
  } else if (intent.kind === 'ID_GEN') {
    toneClass = 'is-violet';
    icon = <Hash size={12} strokeWidth={2} />;
    if (intent.genType === 'TABLE_SEQ') {
      tag = '业务序号';
      mainText = intent.seqCode || '未选编码';
      const entry = tableSeqEntries?.find(
        (e) => e.code.toLowerCase() === (intent.seqCode || '').toLowerCase()
      );
      if (entry?.formattedNextPreview) {
        extraBadge = `预览 ${entry.formattedNextPreview}`;
      }
    } else if (intent.genType === 'SEQ_NEXT') {
      tag = '目标自增';
      mainText = intent.seqTargetTable || '自动递增';
    } else if (intent.genType === 'SNOWFLAKE') {
      tag = '雪花 ID';
      mainText = '64位全局唯一';
    } else {
      tag = intent.genType === 'UUID32' ? 'UUID32' : 'UUID';
      mainText = intent.genType === 'UUID32' ? '32位无横杠' : '36位标准串';
    }
    subText = intent.exposeForChildren
      ? `已开启跨任务对照（老键 ${intent.oldKeyCol || 'PK'}）`
      : '点击可修改发号方式或开启子表关联';
  }

  const tooltipContent = (
    <div style={{ maxWidth: 360, fontSize: 12, lineHeight: 1.55 }}>
      <div style={{ fontWeight: 600, marginBottom: 4 }}>
        {tag} · {mainText}
      </div>
      {subText && <div style={{ opacity: 0.9, marginBottom: 4 }}>{subText}</div>}
      {rawExpr && (
        <div
          className="mono"
          style={{
            fontSize: 11,
            padding: '4px 6px',
            borderRadius: 4,
            background: 'rgba(255,255,255,0.1)',
            wordBreak: 'break-all',
          }}
        >
          {rawExpr}
        </div>
      )}
      <div style={{ marginTop: 4, opacity: 0.72, fontSize: 11 }}>
        点击打开可视化表单编辑（支持随时转为源码公式）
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
        {subText && <div className="fm-intent-pill-sub">{subText}</div>}
      </div>
    </Tooltip>
  );
}
