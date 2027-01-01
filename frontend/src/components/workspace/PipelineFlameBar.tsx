import React, { useMemo } from 'react';
import { Popover, Tooltip } from 'antd';
import { Activity, AlertTriangle, Gauge, Lightbulb } from 'lucide-react';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import {
  PIPELINE_STAGES,
  formatPipelineMs,
  parsePipelineProfile,
  type BottleneckType,
  type PipelineProfileSummary,
} from '../../types/pipelineXRay';
import '../../styles/pipeline-xray.css';

interface PipelineFlameBarProps {
  profile?: string | PipelineProfileSummary | null;
  mode?: 'compact' | 'detailed';
  onClick?: () => void;
  extraActions?: React.ReactNode;
  emptyText?: React.ReactNode;
  className?: string;
}

export function getBottleneckPillTone(bottleneck: BottleneckType): PillTone {
  switch (bottleneck) {
    case 'SOURCE_READ':
      return 'blue';
    case 'LOOKUP':
      return 'violet';
    case 'TRANSFORM':
      return 'amber';
    case 'TARGET_WRITE':
      return 'green';
    case 'TARGET_COMMIT':
      return 'indigo';
    default:
      return 'neutral';
  }
}

function getCompactBottleneckText(p: PipelineProfileSummary): string {
  if (p.primaryBottleneck === 'BALANCED') {
    return '均衡';
  }
  const stage = PIPELINE_STAGES.find((s) => s.bottleneckKey === p.primaryBottleneck);
  if (!stage) return p.bottleneckLabel || '均衡';
  const pct = Math.round(p[stage.pctField] || 0);
  return pct > 0 ? `${stage.shortLabel} ${pct}%` : stage.shortLabel;
}

function buildVisibleSegments(p: PipelineProfileSummary) {
  const raw = PIPELINE_STAGES.map((stage) => ({
    stage,
    ms: p[stage.msField] || 0,
    pct: p[stage.pctField] || 0,
  }));
  const sumPct = raw.reduce((acc, item) => acc + item.pct, 0);
  if (sumPct > 0) {
    return raw.map((item) => ({
      ...item,
      widthPct: (item.pct / sumPct) * 100,
    }));
  }
  const sumMs = raw.reduce((acc, item) => acc + item.ms, 0);
  return raw.map((item) => ({
    ...item,
    widthPct: sumMs > 0 ? (item.ms / sumMs) * 100 : 0,
  }));
}

function getBackpressureVerdict(p: PipelineProfileSummary): string {
  const starve = p.readStarveMs || 0;
  const writeBp = p.writeBackpressureMs || 0;
  const readerBp = p.readerBackpressureMs || 0;
  if (starve <= 0 && writeBp <= 0 && readerBp <= 0) {
    return '队列流转顺畅，无显著阻塞';
  }
  if (starve > writeBp * 1.4 && starve >= 100) {
    return '下游在等上游供数（偏向源库读取慢）';
  }
  if ((writeBp > starve * 1.4 || readerBp > starve * 1.4) && Math.max(writeBp, readerBp) >= 100) {
    return '上游被下游反压限速（偏向写入/转换慢）';
  }
  return '上下游吞吐基本匹配';
}

export const PipelineFlameMicroStrip = React.memo(function PipelineFlameMicroStrip({
  profile,
}: {
  profile?: string | PipelineProfileSummary | null;
}) {
  const parsed = useMemo(() => parsePipelineProfile(profile), [profile]);
  if (!parsed) return null;
  const segments = buildVisibleSegments(parsed).filter((seg) => seg.widthPct > 0.2);
  if (segments.length === 0) return null;

  return (
    <div className="xray-flame-track is-micro" aria-hidden="true">
      {segments.map((seg) => (
        <div
          key={seg.stage.key}
          className="xray-flame-seg"
          style={{
            width: `${seg.widthPct}%`,
            background: seg.stage.color,
          }}
        />
      ))}
    </div>
  );
});

const PipelineFlameBar = React.memo(function PipelineFlameBar({
  profile,
  mode = 'compact',
  onClick,
  extraActions,
  emptyText = '-',
  className,
}: PipelineFlameBarProps) {
  const parsed = useMemo(() => parsePipelineProfile(profile), [profile]);

  if (!parsed) {
    return (
      <span className="mono" style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)' }}>
        {emptyText}
      </span>
    );
  }

  const segments = buildVisibleSegments(parsed);
  const nonZeroSegments = segments.filter((s) => s.widthPct > 0.2);
  const pillTone = getBottleneckPillTone(parsed.primaryBottleneck);
  const hasSkew = parsed.skewRatio !== null && parsed.skewRatio !== undefined && parsed.skewRatio >= 1.8;
  const starveHot =
    parsed.readStarveMs >= 100 && parsed.readStarveMs >= parsed.writeBackpressureMs * 1.3;
  const writeBpHot =
    parsed.writeBackpressureMs >= 100 && parsed.writeBackpressureMs > parsed.readStarveMs * 1.3;
  const readerBpHot =
    parsed.readerBackpressureMs >= 100 && parsed.readerBackpressureMs > parsed.readStarveMs * 1.3;

  if (mode === 'detailed') {
    return (
      <div className={`xray-detailed-card${className ? ` ${className}` : ''}`}>
        <div className="xray-detailed-head">
          <div style={{ minWidth: 0 }}>
            <div className="xray-detailed-title-row">
              <Activity size={15} strokeWidth={2} color="var(--brand-primary)" />
              <span style={{ fontWeight: 650, color: 'var(--text-primary)' }}>
                5 段流水线瓶颈 X 光
              </span>
              <StatusPill tone={pillTone} dot>
                {parsed.bottleneckLabel}
              </StatusPill>
              {hasSkew && parsed.skewRatio != null && (
                <StatusPill tone="amber" mono>
                  倾斜比 {parsed.skewRatio.toFixed(2)}x
                </StatusPill>
              )}
            </div>
            <div className="xray-detailed-meta">
              <span>
                挂钟总耗时{' '}
                <b className="mono" style={{ color: 'var(--text-primary)' }}>
                  {formatPipelineMs(parsed.wallClockMs)}
                </b>
              </span>
              <span>
                统计分片数{' '}
                <b className="mono" style={{ color: 'var(--text-primary)' }}>
                  {parsed.shardCount}
                </b>
              </span>
              <span>
                分段说明：多阶段并行流水执行，5 段累计 CPU/IO 时间之和可能大于挂钟时间
              </span>
            </div>
          </div>
          {extraActions && <div style={{ flexShrink: 0 }}>{extraActions}</div>}
        </div>

        {hasSkew && parsed.skewRatio != null && (
          <div className="xray-skew-alert">
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
              <AlertTriangle size={14} strokeWidth={2} style={{ flexShrink: 0 }} />
              <span>
                检测到分片数据倾斜（最慢分片 / 平均耗时 ={' '}
                <b className="mono">{parsed.skewRatio.toFixed(2)}x</b>
                ），长尾慢分片拖累整体完成时间，建议检查下方分片火焰对比并调整拆分键或增加分片数。
              </span>
            </span>
          </div>
        )}

        <div className="xray-flame-track is-detailed">
          {nonZeroSegments.map((seg) => (
            <Tooltip
              key={seg.stage.key}
              title={`${seg.stage.label}: ${formatPipelineMs(seg.ms)} (${seg.pct.toFixed(1)}%)`}
            >
              <div
                className="xray-flame-seg"
                style={{
                  width: `${seg.widthPct}%`,
                  background: seg.stage.color,
                }}
              />
            </Tooltip>
          ))}
        </div>

        <div className="xray-legend-grid">
          {segments.map(({ stage, ms, pct }) => {
            const isPrimary = parsed.primaryBottleneck === stage.bottleneckKey;
            return (
              <div
                key={stage.key}
                className={`xray-legend-cell${isPrimary ? ' is-primary' : ''}`}
              >
                <div className="xray-legend-top">
                  <span className="xray-stage-dot" style={{ background: stage.color }} />
                  <span>{stage.label}</span>
                </div>
                <div className="xray-legend-pct mono">{pct.toFixed(1)}%</div>
                <div className="xray-legend-ms mono">{formatPipelineMs(ms)}</div>
              </div>
            );
          })}
        </div>

        <div className="xray-bp-box">
          <div className="xray-bp-header">
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
              <Gauge size={12} strokeWidth={2} />
              队列背压裁判指标
            </span>
            <span style={{ fontWeight: 500, color: 'var(--text-secondary)' }}>
              {getBackpressureVerdict(parsed)}
            </span>
          </div>
          <div className="xray-bp-grid">
            <div className={`xray-bp-item${starveHot ? ' is-hot' : ''}`}>
              <span className="xray-bp-label">源库空等 (Read Starve)</span>
              <span className="xray-bp-val mono">{formatPipelineMs(parsed.readStarveMs)}</span>
            </div>
            <div className={`xray-bp-item${writeBpHot ? ' is-hot' : ''}`}>
              <span className="xray-bp-label">目标写反压 (Write BP)</span>
              <span className="xray-bp-val mono">
                {formatPipelineMs(parsed.writeBackpressureMs)}
              </span>
            </div>
            <div className={`xray-bp-item${readerBpHot ? ' is-hot' : ''}`}>
              <span className="xray-bp-label">读队列阻塞 (Reader BP)</span>
              <span className="xray-bp-val mono">
                {formatPipelineMs(parsed.readerBackpressureMs)}
              </span>
            </div>
          </div>
        </div>

        {parsed.summary && <div className="xray-summary-line">{parsed.summary}</div>}

        {parsed.prescriptions.length > 0 && (
          <div>
            <div
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: 5,
                fontSize: 'var(--fs-xs)',
                fontWeight: 600,
                color: 'var(--text-primary)',
                marginBottom: 6,
              }}
            >
              <Lightbulb size={13} strokeWidth={2} color="var(--brand-primary)" />
              <span>可执行调优处方</span>
            </div>
            <ol className="xray-rx-list">
              {parsed.prescriptions.map((rx, idx) => (
                <li key={idx} className="xray-rx-item">
                  <span className="xray-rx-idx mono">{idx + 1}</span>
                  <span>{rx}</span>
                </li>
              ))}
            </ol>
          </div>
        )}
      </div>
    );
  }

  const popoverBody = (
    <div className="xray-popover-content">
      <div className="xray-popover-head">
        <span className="xray-popover-title">
          <Activity size={13} strokeWidth={2} color="var(--brand-primary)" />
          <span>流水线 5 段耗时剖析</span>
        </span>
        <StatusPill tone={pillTone} dot>
          {parsed.bottleneckLabel}
        </StatusPill>
      </div>

      <table className="xray-stage-table">
        <tbody>
          {segments.map(({ stage, ms, pct, widthPct }) => {
            const isPrimary = parsed.primaryBottleneck === stage.bottleneckKey;
            return (
              <tr key={stage.key} className={isPrimary ? 'is-primary' : undefined}>
                <td>
                  <span className="xray-stage-name-cell">
                    <span className="xray-stage-dot" style={{ background: stage.color }} />
                    <span>{stage.label}</span>
                  </span>
                </td>
                <td className="xray-stage-bar-cell">
                  <div className="xray-stage-mini-track">
                    <div
                      className="xray-stage-mini-fill"
                      style={{
                        width: `${Math.min(100, Math.max(widthPct > 0 ? 4 : 0, widthPct))}%`,
                        background: stage.color,
                      }}
                    />
                  </div>
                </td>
                <td className="xray-stage-num-cell mono">{formatPipelineMs(ms)}</td>
                <td className="xray-stage-pct-cell mono">{pct.toFixed(1)}%</td>
              </tr>
            );
          })}
        </tbody>
      </table>

      <div className="xray-bp-box">
        <div className="xray-bp-header">
          <span>队列背压裁判</span>
          <span className="mono" style={{ fontWeight: 500 }}>
            挂钟 {formatPipelineMs(parsed.wallClockMs)} · {parsed.shardCount}分片
          </span>
        </div>
        <div className="xray-bp-grid">
          <div className={`xray-bp-item${starveHot ? ' is-hot' : ''}`}>
            <span className="xray-bp-label">源库空等</span>
            <span className="xray-bp-val mono">{formatPipelineMs(parsed.readStarveMs)}</span>
          </div>
          <div className={`xray-bp-item${writeBpHot ? ' is-hot' : ''}`}>
            <span className="xray-bp-label">目标写反压</span>
            <span className="xray-bp-val mono">
              {formatPipelineMs(parsed.writeBackpressureMs)}
            </span>
          </div>
          <div className={`xray-bp-item${readerBpHot ? ' is-hot' : ''}`}>
            <span className="xray-bp-label">读队列阻塞</span>
            <span className="xray-bp-val mono">
              {formatPipelineMs(parsed.readerBackpressureMs)}
            </span>
          </div>
        </div>
      </div>

      {hasSkew && parsed.skewRatio != null && (
        <div className="xray-skew-alert" style={{ padding: '6px 9px' }}>
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
            <AlertTriangle size={13} strokeWidth={2} />
            <span>
              存在分片倾斜（倾斜比 <b className="mono">{parsed.skewRatio.toFixed(2)}x</b>）
            </span>
          </span>
        </div>
      )}

      {parsed.summary && <div className="xray-summary-line">{parsed.summary}</div>}

      {parsed.prescriptions.length > 0 && (
        <ol className="xray-rx-list">
          {parsed.prescriptions.slice(0, 3).map((rx, idx) => (
            <li key={idx} className="xray-rx-item">
              <span className="xray-rx-idx mono">{idx + 1}</span>
              <span>{rx}</span>
            </li>
          ))}
        </ol>
      )}
    </div>
  );

  return (
    <Popover
      content={popoverBody}
      trigger="hover"
      placement="bottomLeft"
      mouseEnterDelay={0.18}
    >
      <div
        role={onClick ? 'button' : undefined}
        tabIndex={onClick ? 0 : undefined}
        className={`xray-flame-compact${onClick ? ' is-clickable' : ''}${className ? ` ${className}` : ''}`}
        onClick={onClick}
        onKeyDown={(e) => {
          if (onClick && (e.key === 'Enter' || e.key === ' ')) {
            e.preventDefault();
            onClick();
          }
        }}
      >
        <div className="xray-flame-track">
          {nonZeroSegments.map((seg) => (
            <div
              key={seg.stage.key}
              className="xray-flame-seg"
              style={{
                width: `${seg.widthPct}%`,
                background: seg.stage.color,
              }}
            />
          ))}
        </div>
        <div className="xray-flame-compact-meta">
          <StatusPill tone={pillTone} dot className="xray-flame-pill" mono>
            {getCompactBottleneckText(parsed)}
          </StatusPill>
          {hasSkew && parsed.skewRatio != null && (
            <StatusPill tone="amber" className="xray-flame-pill" mono title="分片倾斜比">
              倾斜 {parsed.skewRatio.toFixed(1)}x
            </StatusPill>
          )}
        </div>
      </div>
    </Popover>
  );
});

export default PipelineFlameBar;
