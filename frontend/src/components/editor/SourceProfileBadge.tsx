import React, { useState } from 'react';
import { Button, Popover, Space, Tooltip } from 'antd';
import { Activity, AlertTriangle, BookPlus, CheckCircle2, ShieldAlert, Sparkles, Wrench } from 'lucide-react';
import type { ColumnMeta, SourceColumnProfile } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import type { QuickDictSeedItem } from './QuickDictCreateModal';

interface SourceProfileBadgeProps {
  profile?: SourceColumnProfile;
  targetMeta?: ColumnMeta;
  onApplySuggestedTransforms?: (rules: string[]) => void;
  onCreateDictFromEnums?: (seedItems: QuickDictSeedItem[]) => void;
  onSuggestWidenDdl?: (measuredLen: number, currentCap: number) => void;
}

const SourceProfileBadge = React.memo(function SourceProfileBadge({
  profile,
  targetMeta,
  onApplySuggestedTransforms,
  onCreateDictFromEnums,
  onSuggestWidenDdl,
}: SourceProfileBadgeProps) {
  const [open, setOpen] = useState(false);

  if (!profile || profile.totalRows === 0) return null;

  const targetCap = targetMeta?.length && targetMeta.length > 0 ? targetMeta.length : 0;
  const targetIsString =
    targetMeta &&
    (targetMeta.canonicalType === 'STRING' ||
      /CHAR|VARCHAR/i.test(targetMeta.nativeType || '')) &&
    !/CLOB|TEXT/i.test(targetMeta.nativeType || '');
  const isByteSemantics = targetMeta?.charUsed === 'B';
  const measuredLen = isByteSemantics ? profile.maxUtf8Bytes : profile.maxCharLen;
  const overCapacity = Boolean(targetIsString && targetCap > 0 && measuredLen > targetCap);
  const nearCapacity = Boolean(
    targetIsString && targetCap > 0 && !overCapacity && measuredLen >= targetCap * 0.85
  );
  const nullRiskOnNotNull = Boolean(
    targetMeta && targetMeta.nullable === false && profile.nullCount > 0
  );
  const hasSensitivePatterns = Boolean(profile.sensitivePatterns && profile.sensitivePatterns.length > 0);
  const hasDirtyChars =
    profile.hasNulChar || profile.hasNewline || profile.hasLeadingOrTrailingSpace || profile.hasMixedDateFormats;

  const tone: 'red' | 'amber' | 'green' | 'blue' = overCapacity || nullRiskOnNotNull
    ? 'red'
    : hasDirtyChars || nearCapacity || hasSensitivePatterns
      ? 'amber'
      : profile.dictCandidate
        ? 'blue'
        : 'green';

  const nullPct = Math.round(profile.nullRatio * 100);

  const summaryParts: string[] = [];
  if (targetIsString && targetCap > 0) {
    summaryParts.push(`实测${measuredLen}${isByteSemantics ? 'B' : '字'}/${targetCap}`);
  } else if (profile.maxCharLen > 0) {
    summaryParts.push(`最大${profile.maxUtf8Bytes}B`);
  }
  if (nullPct > 0) {
    summaryParts.push(`空${nullPct}%`);
  }
  if (hasSensitivePatterns) {
    summaryParts.push(profile.sensitivePatterns![0].label);
  } else if (profile.dictCandidate) {
    summaryParts.push(`${profile.distinctCount}枚举`);
  } else if (hasDirtyChars) {
    summaryParts.push('含异常符');
  }

  // Lazy-build heavy Popover DOM only while actually opened (zero overhead for 100+ closed badges)
  const renderContent = () => (
    <div style={{ width: 356, display: 'flex', flexDirection: 'column', gap: 10 }}>
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <Space size={6}>
          <Activity size={13} color="var(--accent-blue)" strokeWidth={2} />
          <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>列数据画像雷达</span>
        </Space>
        <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
          抽样 {profile.totalRows} 行
        </span>
      </div>

      {/* Metrics grid */}
      <div
        style={{
          display: 'grid',
          gridTemplateColumns: 'repeat(3, 1fr)',
          gap: 6,
          padding: 8,
          borderRadius: 6,
          background: 'var(--bg-subtle)',
          border: '1px solid var(--border-default)',
          fontSize: 'var(--fs-xs)',
        }}
      >
        <div>
          <div style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-2xs)' }}>空值率</div>
          <div
            className="mono"
            style={{
              fontWeight: 600,
              color: nullRiskOnNotNull ? 'var(--status-red-text)' : 'var(--text-primary)',
            }}
          >
            {nullPct}% ({profile.nullCount})
          </div>
        </div>
        <div>
          <div style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-2xs)' }}>实测最大长</div>
          <div
            className="mono"
            style={{
              fontWeight: 600,
              color: overCapacity ? 'var(--status-red-text)' : 'var(--text-primary)',
            }}
          >
            {profile.maxCharLen}字 / {profile.maxUtf8Bytes}B
          </div>
        </div>
        <div>
          <div style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-2xs)' }}>唯一值基数</div>
          <div className="mono" style={{ fontWeight: 600 }}>
            {profile.distinctCount}
            {profile.distinctCapped ? '+' : ''}
          </div>
        </div>
      </div>

      {/* Capacity bar when target string col has explicit length */}
      {targetIsString && targetCap > 0 && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 'var(--fs-2xs)' }}>
            <span style={{ color: 'var(--text-muted)' }}>
              目标容量安全度（{isByteSemantics ? 'BYTE 语义' : '字符长度'}）
            </span>
            <span
              className="mono"
              style={{
                fontWeight: 600,
                color: overCapacity
                  ? 'var(--status-red-text)'
                  : nearCapacity
                    ? 'var(--status-amber-text)'
                    : 'var(--status-green-text)',
              }}
            >
              {measuredLen} / {targetCap} {overCapacity ? '· 必超长' : nearCapacity ? '· 偏紧' : '· 安全'}
            </span>
          </div>
          <div style={{ height: 5, borderRadius: 99, background: 'var(--border-default)', overflow: 'hidden' }}>
            <div
              style={{
                width: `${Math.min(100, Math.round((measuredLen / targetCap) * 100))}%`,
                height: '100%',
                background: overCapacity
                  ? 'var(--status-red)'
                  : nearCapacity
                    ? 'var(--status-amber)'
                    : 'var(--status-green)',
              }}
            />
          </div>
          {overCapacity && onSuggestWidenDdl && (
            <Button
              size="small"
              style={{
                marginTop: 2,
                background: 'var(--status-amber-soft)',
                borderColor: 'var(--status-amber-border)',
                color: 'var(--status-amber-text)',
              }}
              icon={<Wrench size={12} strokeWidth={2} />}
              onClick={() => {
                onSuggestWidenDdl(measuredLen, targetCap);
                setOpen(false);
              }}
            >
              生成目标列无损扩容 ALTER DDL（建议 ≥ {Math.ceil(measuredLen * 1.35)}）
            </Button>
          )}
        </div>
      )}

      {/* Detected anomalies & sensitive patterns */}
      {(hasDirtyChars || nullRiskOnNotNull || hasSensitivePatterns) && (
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
          {nullRiskOnNotNull && <StatusPill tone="red">含 NULL 但目标列 NOT NULL</StatusPill>}
          {profile.hasNulChar && <StatusPill tone="red">含 \u0000 空字节</StatusPill>}
          {profile.hasLeadingOrTrailingSpace && <StatusPill tone="amber">含首尾空格</StatusPill>}
          {profile.hasNewline && <StatusPill tone="amber">含回车换行</StatusPill>}
          {profile.hasMixedDateFormats && <StatusPill tone="amber">含混合日期格式</StatusPill>}
          {(profile.sensitivePatterns || []).map((sp) => (
            <StatusPill key={sp.kind} tone="violet">
              <ShieldAlert size={10} strokeWidth={2} style={{ marginRight: 2 }} />
              {sp.label} ({Math.round(sp.ratio * 100)}%)
            </StatusPill>
          ))}
        </div>
      )}

      {/* Suggested transforms */}
      {(profile.suggestedTransforms.length > 0 || nullRiskOnNotNull) && onApplySuggestedTransforms && (
        <Button
          size="small"
          type="primary"
          icon={<Sparkles size={12} strokeWidth={2} />}
          onClick={() => {
            const rules = [...profile.suggestedTransforms];
            if (nullRiskOnNotNull && !rules.includes('NULL_TO_DEFAULT')) {
              rules.push('NULL_TO_DEFAULT');
            }
            onApplySuggestedTransforms(rules);
            setOpen(false);
          }}
        >
          一键追加推荐清洗（
          {[
            ...profile.suggestedTransforms,
            ...(nullRiskOnNotNull && !profile.suggestedTransforms.includes('NULL_TO_DEFAULT')
              ? ['NULL_TO_DEFAULT']
              : []),
          ].join(' + ')}
          ）
        </Button>
      )}

      {/* Top distinct values & One-Click Create Dict */}
      {profile.topValues.length > 0 && (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
            <span style={{ fontSize: 'var(--fs-2xs)', fontWeight: 600, color: 'var(--text-secondary)' }}>
              {profile.dictCandidate ? '检测到离散枚举分布（适合建码表）' : '高频采样值 Top 6'}
            </span>
            {profile.dictCandidate && onCreateDictFromEnums && (
              <Button
                size="small"
                style={{
                  background: 'var(--accent-blue-soft)',
                  borderColor: 'var(--accent-blue-border)',
                  color: 'var(--accent-blue-text)',
                }}
                icon={<BookPlus size={12} strokeWidth={2} />}
                onClick={() => {
                  onCreateDictFromEnums(
                    profile.topValues.map((v) => ({
                      sourceVal: v.value,
                      targetVal: v.value,
                      count: v.count,
                      ratio: v.ratio,
                    }))
                  );
                  setOpen(false);
                }}
              >
                一键生成字典
              </Button>
            )}
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4, maxHeight: 96, overflowY: 'auto' }}>
            {profile.topValues.slice(0, profile.dictCandidate ? 12 : 6).map((v, idx) => (
              <span
                key={`${v.value}_${idx}`}
                className="mono"
                style={{
                  fontSize: 'var(--fs-2xs)',
                  padding: '1px 6px',
                  borderRadius: 4,
                  background: 'var(--bg-subtle)',
                  border: '1px solid var(--border-default)',
                  color: 'var(--text-secondary)',
                }}
              >
                {v.value === '' ? '""' : v.value.length > 18 ? `${v.value.slice(0, 18)}…` : v.value}{' '}
                <span style={{ color: 'var(--text-subtle)' }}>{Math.round(v.ratio * 100)}%</span>
              </span>
            ))}
          </div>
        </div>
      )}
    </div>
  );

  return (
    <Popover
      open={open}
      onOpenChange={setOpen}
      trigger="click"
      placement="bottomLeft"
      destroyOnHidden
      content={open ? renderContent() : <span />}
    >
      <Tooltip
        open={open ? false : undefined}
        title="点击查看该列真实采样画像（容量安全、空值率、脏字符、枚举一键生字典）"
      >
        <button
          type="button"
          className={`profile-micro-pill is-${tone}`}
          onClick={(e) => e.stopPropagation()}
        >
          {tone === 'red' || tone === 'amber' ? (
            <AlertTriangle size={10} strokeWidth={2.2} />
          ) : tone === 'green' ? (
            <CheckCircle2 size={10} strokeWidth={2.2} />
          ) : (
            <Activity size={10} strokeWidth={2.2} />
          )}
          <span className="mono">{summaryParts.join(' · ') || '已画像'}</span>
        </button>
      </Tooltip>
    </Popover>
  );
});

export default SourceProfileBadge;
