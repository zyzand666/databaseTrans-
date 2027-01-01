import React from 'react';

export type PillTone = 'neutral' | 'blue' | 'green' | 'amber' | 'red' | 'violet' | 'indigo';

interface StatusPillProps {
  tone?: PillTone;
  dot?: boolean;
  pulse?: boolean;
  mono?: boolean;
  children: React.ReactNode;
  style?: React.CSSProperties;
  className?: string;
  title?: string;
}

export function StatusPill({
  tone = 'neutral',
  dot = false,
  pulse = false,
  mono = false,
  children,
  style,
  className,
  title,
}: StatusPillProps) {
  return (
    <span
      className={`geist-pill geist-pill-${tone}${mono ? ' mono' : ''}${className ? ` ${className}` : ''}`}
      style={style}
      title={title}
    >
      {dot && <span className={`geist-pill-dot${pulse ? ' is-pulse' : ''}`} />}
      {children}
    </span>
  );
}

interface KpiCardProps {
  label: string;
  value: React.ReactNode;
  sub?: React.ReactNode;
  dotTone?: PillTone;
  icon?: React.ReactNode;
  valueTone?: 'default' | 'green' | 'red' | 'blue' | 'amber' | 'indigo';
  compact?: boolean;
  className?: string;
}

export function KpiCard({
  label,
  value,
  sub,
  dotTone = 'neutral',
  icon,
  valueTone = 'default',
  compact = false,
  className,
}: KpiCardProps) {
  return (
    <div
      className={`geist-kpi-card${compact ? ' is-compact' : ''}${className ? ` ${className}` : ''}`}
    >
      <div className="geist-kpi-head">
        <span className="geist-kpi-label">{label}</span>
        {icon ? (
          <span className="geist-kpi-icon">{icon}</span>
        ) : (
          <span className={`geist-kpi-dot geist-dot-${dotTone}`} />
        )}
      </div>
      <div className="geist-kpi-body">
        <div className={`geist-kpi-value mono geist-val-${valueTone}`}>{value}</div>
        {sub && <div className="geist-kpi-sub">{sub}</div>}
      </div>
    </div>
  );
}

interface SectionHeadingProps {
  title: string;
  titleExtra?: React.ReactNode;
  subtitle?: React.ReactNode;
  extra?: React.ReactNode;
}

export function PageHeader({ title, titleExtra, subtitle, extra }: SectionHeadingProps) {
  return (
    <div className="page-header">
      <div style={{ minWidth: 0 }}>
        {titleExtra ? (
          <div className="page-title-row">
            <h1 className="page-title">{title}</h1>
            {titleExtra}
          </div>
        ) : (
          <h1 className="page-title">{title}</h1>
        )}
        {subtitle && <p className="page-subtitle">{subtitle}</p>}
      </div>
      {extra && <div className="page-header-actions">{extra}</div>}
    </div>
  );
}
