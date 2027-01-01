import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { Button, Drawer, Empty, Input, Popconfirm, Space, Spin, Switch, message } from 'antd';
import {
  Activity,
  ChevronDown,
  ChevronRight,
  Database,
  HardDrive,
  RefreshCw,
  Search,
  Shield,
  Trash2,
} from 'lucide-react';
import { api } from '../api/client';
import type { ConnectionPoolItem, ConnectionPoolsSnapshot } from '../types/migrator';
import { StatusPill, type PillTone } from './ui/GeistUI';

interface ConnectionPoolDrawerProps {
  open: boolean;
  onClose: () => void;
  onPoolChanged?: () => void;
}

const ROLE_META: Record<string, { label: string; tone: PillTone }> = {
  CONTROL_PLANE: { label: '管控库', tone: 'violet' },
  SOURCE: { label: '来源库', tone: 'amber' },
  TARGET: { label: '目标库', tone: 'green' },
  BOTH: { label: '通用库', tone: 'blue' },
};

function formatDurationMs(ms?: number): string {
  if (!ms || ms <= 0) return '-';
  if (ms >= 60000 && ms % 60000 === 0) return `${ms / 60000}m`;
  if (ms >= 1000 && ms % 1000 === 0) return `${ms / 1000}s`;
  return `${ms}ms`;
}

function PoolBar({ item }: { item: ConnectionPoolItem }) {
  const max = Math.max(1, item.maxPoolSize || 1);
  const rawActivePct = Math.round((item.activeConnections / max) * 100);
  const activePct = item.activeConnections > 0 ? Math.min(100, Math.max(2, rawActivePct)) : 0;
  const rawIdlePct = Math.round((item.idleConnections / max) * 100);
  const idlePct =
    item.idleConnections > 0 ? Math.min(100 - activePct, Math.max(2, rawIdlePct)) : 0;
  const isWaiting = item.threadsAwaitingConnection > 0;
  const isHigh = !isWaiting && activePct >= 80;
  const activeColor = isWaiting
    ? 'var(--status-red)'
    : isHigh
      ? 'var(--status-amber)'
      : 'var(--brand-primary)';

  return (
    <div className="pool-stacked-bar" aria-label={`活跃 ${item.activeConnections}，空闲 ${item.idleConnections}，上限 ${item.maxPoolSize}`}>
      {activePct > 0 && (
        <div
          className="pool-stacked-seg"
          style={{ width: `${activePct}%`, background: activeColor }}
        />
      )}
      {idlePct > 0 && (
        <div
          className="pool-stacked-seg"
          style={{ width: `${idlePct}%`, background: 'var(--pool-idle-bar, #93c5fd)' }}
        />
      )}
    </div>
  );
}

export default function ConnectionPoolDrawer({
  open,
  onClose,
  onPoolChanged,
}: ConnectionPoolDrawerProps) {
  const [data, setData] = useState<ConnectionPoolsSnapshot | null>(null);
  const [loading, setLoading] = useState(false);
  const [autoRefresh, setAutoRefresh] = useState(true);
  const [evictingId, setEvictingId] = useState<string | null>(null);
  const [searchKeyword, setSearchKeyword] = useState('');
  const [showStandby, setShowStandby] = useState(false);
  const [lastRefreshedAt, setLastRefreshedAt] = useState('');

  const stampRefreshedNow = () => {
    const now = new Date();
    setLastRefreshedAt(
      `${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(2, '0')}:${String(
        now.getSeconds()
      ).padStart(2, '0')}`
    );
  };

  const fetchPools = useCallback(async (silent = false) => {
    if (!silent) setLoading(true);
    try {
      const snap = await api.getConnectionPools();
      setData(snap);
      stampRefreshedNow();
    } catch (e: unknown) {
      if (!silent) {
        message.error(e instanceof Error ? e.message : '加载连接池状态失败');
      }
    } finally {
      if (!silent) setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!open) return;
    void fetchPools(false);
  }, [open, fetchPools]);

  useEffect(() => {
    if (!open || !autoRefresh) return;
    const timer = window.setInterval(() => {
      if (!document.hidden) {
        void fetchPools(true);
      }
    }, 3000);
    return () => window.clearInterval(timer);
  }, [open, autoRefresh, fetchPools]);

  const handleEvict = async (item: ConnectionPoolItem) => {
    if (!item.datasourceId) return;
    setEvictingId(item.datasourceId);
    try {
      const next = await api.evictConnectionPool(item.datasourceId);
      setData(next);
      stampRefreshedNow();
      message.success(`已释放「${item.name}」连接池，下次查询时将自动懒加载重建`);
      onPoolChanged?.();
      window.dispatchEvent(new CustomEvent('db-migrator:pools-changed'));
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '释放连接池失败');
    } finally {
      setEvictingId(null);
    }
  };

  const summary = data?.summary;
  const ctrl = data?.controlPlane;
  const dsList = data?.datasources || [];
  const filteredDsList = useMemo(() => {
    const q = searchKeyword.trim().toLowerCase();
    if (!q) return dsList;
    return dsList.filter(
      (d) =>
        (d.name || '').toLowerCase().includes(q) ||
        (d.dbType || '').toLowerCase().includes(q) ||
        (d.host || '').toLowerCase().includes(q) ||
        (d.schema || '').toLowerCase().includes(q) ||
        (d.poolName || '').toLowerCase().includes(q)
    );
  }, [dsList, searchKeyword]);
  const activeDsPools = filteredDsList.filter((d) => d.initialized);
  const idleDsPools = filteredDsList.filter((d) => !d.initialized);
  const standbyExpanded = showStandby || (Boolean(searchKeyword.trim()) && idleDsPools.length > 0);

  const renderPoolCard = (item: ConnectionPoolItem, isControlPlane: boolean) => {
    const roleInfo = ROLE_META[item.role || ''] || { label: item.role || '通用库', tone: 'neutral' as PillTone };
    const isWaiting = item.threadsAwaitingConnection > 0;
    const utilPct = item.maxPoolSize > 0 ? Math.round((item.activeConnections / item.maxPoolSize) * 100) : 0;
    const isHot = item.initialized && (isWaiting || utilPct >= 80);

    return (
      <div
        key={isControlPlane ? 'control-plane' : item.datasourceId}
        className={`pool-item-card${isWaiting ? ' is-alert' : !item.initialized ? ' is-standby' : ''}`}
      >
        <div className="pool-item-head">
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, minWidth: 0, flexWrap: 'wrap' }}>
            <StatusPill tone={roleInfo.tone}>{roleInfo.label}</StatusPill>
            <span
              style={{
                fontWeight: 600,
                color: 'var(--text-primary)',
                fontSize: 'var(--fs-sm)',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
                maxWidth: 260,
              }}
              title={item.name}
            >
              {item.name}
            </span>
            <StatusPill tone="neutral" mono>
              {item.dbType}
            </StatusPill>
            {item.sshEnabled && (
              <StatusPill tone={item.sshAlive ? 'violet' : 'neutral'} dot={item.initialized}>
                {item.initialized ? (item.sshAlive ? 'SSH 在线' : 'SSH 断开') : 'SSH 隧道'}
              </StatusPill>
            )}
          </div>

          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexShrink: 0 }}>
            {isWaiting && (
              <StatusPill tone="red" dot pulse mono>
                排队 {item.threadsAwaitingConnection}
              </StatusPill>
            )}
            {!item.initialized && <StatusPill tone="neutral">未激活 · 懒加载</StatusPill>}
            {!isControlPlane && item.initialized && item.datasourceId && (
              <Popconfirm
                placement="left"
                title={`释放「${item.name}」连接池？`}
                description="将关闭当前 HikariCP 连接池及关联 SSH 隧道，不影响配置，下次访问时自动重建。"
                okText="确认释放"
                cancelText="取消"
                okButtonProps={{ danger: true }}
                onConfirm={() => handleEvict(item)}
              >
                <Button
                  size="small"
                  type="text"
                  danger
                  aria-label={`释放 ${item.name} 连接池`}
                  loading={evictingId === item.datasourceId}
                  icon={<Trash2 size={13} strokeWidth={1.8} />}
                >
                  释放
                </Button>
              </Popconfirm>
            )}
          </div>
        </div>

        {item.initialized ? (
          <>
            <PoolBar item={item} />
            <div className="pool-item-metrics mono">
              <span>
                活跃 <strong style={{ color: isHot ? 'var(--status-red-text)' : 'var(--text-primary)' }}>{item.activeConnections}</strong>
                {' · '}空闲 <strong style={{ color: 'var(--text-primary)' }}>{item.idleConnections}</strong>
                {' · '}已建 <strong style={{ color: 'var(--text-primary)' }}>{item.totalConnections}</strong>
                {' / '}上限 {item.maxPoolSize}
                {item.maxPoolSize > 0 ? ` (${utilPct}%)` : ''}
              </span>
              <span style={{ color: 'var(--text-subtle)' }}>
                {item.poolName || '-'}
                {item.connectionTimeoutMs ? ` · 超时 ${formatDurationMs(item.connectionTimeoutMs)}` : ''}
                {item.minIdle > 0 ? ` · 最小空闲 ${item.minIdle}` : ''}
              </span>
            </div>
          </>
        ) : (
          <div className="pool-item-metrics mono" style={{ color: 'var(--text-subtle)' }}>
            <span>
              当前未建立物理连接 · 配置上限 {item.maxPoolSize}
              {item.host ? ` · ${item.host}${item.port ? `:${item.port}` : ''}` : ''}
              {item.schema ? ` · Schema: ${item.schema}` : ''}
            </span>
          </div>
        )}
      </div>
    );
  };

  return (
    <Drawer
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <Activity size={16} strokeWidth={1.9} color="var(--brand-primary)" />
          <span>数据库连接池实时监控</span>
          {summary && (
            <StatusPill tone={summary.threadsAwaitingConnection > 0 ? 'red' : 'blue'} mono>
              {summary.poolCount} 个活跃池
            </StatusPill>
          )}
        </div>
      }
      width="min(720px, 92vw)"
      open={open}
      onClose={onClose}
      destroyOnHidden={false}
      extra={
        <Space size={10}>
          <label
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: 6,
              fontSize: 'var(--fs-xs)',
              color: 'var(--text-secondary)',
              cursor: 'pointer',
            }}
          >
            <Switch size="small" checked={autoRefresh} onChange={setAutoRefresh} />
            <span>3s 自动刷新</span>
          </label>
          <Button
            size="small"
            icon={<RefreshCw size={13} strokeWidth={1.8} />}
            loading={loading}
            onClick={() => void fetchPools(false)}
          >
            刷新
          </Button>
        </Space>
      }
    >
      {loading && !data ? (
        <div style={{ display: 'flex', justifyContent: 'center', padding: 64 }}>
          <Spin />
        </div>
      ) : !data ? (
        <Empty description="暂无连接池监控数据" />
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          {/* 顶部 4 格汇总 KPI */}
          <div className="pool-kpi-grid">
            <div className="pool-kpi-card">
              <div className="pool-kpi-label">活跃连接</div>
              <div className="pool-kpi-val mono" style={{ color: 'var(--brand-primary)' }}>
                {summary?.activeConnections ?? 0}
              </div>
              <div className="pool-kpi-sub mono">上限总计 {summary?.maxPoolSize ?? 0}</div>
            </div>
            <div className="pool-kpi-card">
              <div className="pool-kpi-label">空闲连接</div>
              <div className="pool-kpi-val mono">{summary?.idleConnections ?? 0}</div>
              <div className="pool-kpi-sub mono">已建总连接 {summary?.totalConnections ?? 0}</div>
            </div>
            <div
              className="pool-kpi-card"
              style={
                (summary?.threadsAwaitingConnection ?? 0) > 0
                  ? { background: 'var(--status-red-soft)', borderColor: 'var(--status-red-border)' }
                  : undefined
              }
            >
              <div className="pool-kpi-label">排队等待线程</div>
              <div
                className="pool-kpi-val mono"
                style={{
                  color:
                    (summary?.threadsAwaitingConnection ?? 0) > 0
                      ? 'var(--status-red-text)'
                      : 'var(--status-green)',
                }}
              >
                {summary?.threadsAwaitingConnection ?? 0}
              </div>
              <div className="pool-kpi-sub">
                {(summary?.threadsAwaitingConnection ?? 0) > 0 ? '存在连接池争抢' : '无排队阻塞'}
              </div>
            </div>
            <div className="pool-kpi-card">
              <div className="pool-kpi-label">已激活连接池</div>
              <div className="pool-kpi-val mono">{summary?.poolCount ?? 0}</div>
              <div className="pool-kpi-sub mono">
                管控 {ctrl?.initialized ? 1 : 0} + 业务 {summary?.dynamicPoolCount ?? 0}/{summary?.configuredDatasourceCount ?? 0}
              </div>
            </div>
          </div>

          {/* 图例说明 */}
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              flexWrap: 'wrap',
              gap: 8,
              fontSize: 'var(--fs-xs)',
              color: 'var(--text-muted)',
              padding: '0 2px',
            }}
          >
            <Space size={12} wrap>
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                <span className="pool-legend-dot" style={{ background: 'var(--brand-primary)' }} />
                活跃使用中
              </span>
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                <span className="pool-legend-dot" style={{ background: 'var(--pool-idle-bar, #93c5fd)' }} />
                池内空闲
              </span>
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                <span className="pool-legend-dot" style={{ background: 'var(--border-default)' }} />
                剩余可扩容量
              </span>
              <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                <span className="pool-legend-dot" style={{ background: 'var(--status-red)' }} />
                排队预警
              </span>
            </Space>
            <span className="mono" style={{ color: 'var(--text-subtle)' }}>
              {lastRefreshedAt ? `上次刷新 ${lastRefreshedAt} · ` : ''}HikariCP MXBean
            </span>
          </div>

          {/* 系统管控库 */}
          {ctrl && (
            <div className="form-section-group" style={{ marginBottom: 0 }}>
              <div className="form-section-title" style={{ marginBottom: 10 }}>
                <HardDrive size={13} strokeWidth={1.8} />
                <span>系统管控库连接池</span>
                {ctrl.schema && (
                  <span className="mono" style={{ fontWeight: 400, color: 'var(--text-muted)', marginLeft: 4 }}>
                    Schema: {ctrl.schema}
                  </span>
                )}
              </div>
              {renderPoolCard(ctrl, true)}
            </div>
          )}

          {/* 业务数据源连接池 */}
          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div className="pool-section-toolbar">
              <div className="form-section-title" style={{ marginBottom: 0 }}>
                <Database size={13} strokeWidth={1.8} />
                <span>
                  业务数据源连接池（已激活 {dsList.filter((d) => d.initialized).length} / 总计 {dsList.length}）
                </span>
              </div>
              {dsList.length > 0 && (
                <Space size={8} wrap>
                  <Input
                    size="small"
                    allowClear
                    style={{ width: 200 }}
                    prefix={<Search size={12} color="var(--text-subtle)" />}
                    placeholder="按数据源名 / 类型筛选..."
                    value={searchKeyword}
                    onChange={(e) => setSearchKeyword(e.target.value)}
                  />
                  {idleDsPools.length > 0 && (
                    <label
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 5,
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-secondary)',
                        cursor: 'pointer',
                        whiteSpace: 'nowrap',
                      }}
                    >
                      <Switch size="small" checked={standbyExpanded} onChange={setShowStandby} />
                      <span>展开待机池 ({idleDsPools.length})</span>
                    </label>
                  )}
                </Space>
              )}
            </div>
            {dsList.length === 0 ? (
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="尚未配置任何业务数据源" />
            ) : filteredDsList.length === 0 ? (
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="未匹配到符合条件的数据源连接池" />
            ) : (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                {activeDsPools.map((item) => renderPoolCard(item, false))}
                {idleDsPools.length > 0 && (
                  <>
                    <button
                      type="button"
                      className="pool-standby-toggle"
                      aria-expanded={standbyExpanded}
                      onClick={() => setShowStandby((v) => !v)}
                    >
                      <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                        {standbyExpanded ? <ChevronDown size={13} /> : <ChevronRight size={13} />}
                        <Shield size={12} strokeWidth={1.8} />
                        <span>
                          未初始化 / 待机连接池（{idleDsPools.length} 个，按需懒加载不占用连接）
                        </span>
                      </span>
                      <span style={{ color: 'var(--brand-text)', fontWeight: 500 }}>
                        {standbyExpanded ? '收起' : '展开查看'}
                      </span>
                    </button>
                    {standbyExpanded && idleDsPools.map((item) => renderPoolCard(item, false))}
                  </>
                )}
              </div>
            )}
          </div>
        </div>
      )}
    </Drawer>
  );
}
