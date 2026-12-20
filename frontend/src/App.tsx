import React, { Suspense, lazy, useCallback, useEffect, useRef, useState } from 'react';
import { Navigate, Route, Routes, useLocation, useNavigate } from 'react-router-dom';
import { Button, Layout, Popconfirm, Space, Spin, Tooltip, message } from 'antd';
import {
  Activity,
  BookOpen,
  ClipboardList,
  Cpu,
  Database,
  FlaskConical,
  FolderKanban,
  HardDrive,
  PanelLeftClose,
  PanelLeftOpen,
  SlidersHorizontal,
} from 'lucide-react';
import { api } from './api/client';
import type { SystemInfo } from './types/migrator';
import { StatusPill } from './components/ui/GeistUI';
import { FontScaleSwitcher } from './theme/FontScaleContext';

const OverviewMonitorPage = lazy(() => import('./pages/OverviewMonitorPage'));
const ProjectsPage = lazy(() => import('./pages/ProjectsPage'));
const DatasourcesPage = lazy(() => import('./pages/DatasourcesPage'));
const DictsPage = lazy(() => import('./pages/DictsPage'));
const AuditLogsPage = lazy(() => import('./pages/AuditLogsPage'));
const MetaStoreSettingsPage = lazy(() => import('./pages/MetaStoreSettingsPage'));
const EngineTuningPage = lazy(() => import('./pages/EngineTuningPage'));
const McpHubPage = lazy(() => import('./pages/McpHubPage'));
const ProjectWorkspacePage = lazy(() => import('./pages/ProjectWorkspacePage'));
const MappingEditorPage = lazy(() => import('./pages/MappingEditorPage'));

const { Header, Sider, Content } = Layout;

const NAV_ITEMS = [
  { key: '/overview', label: '迁移总览监控', icon: Activity },
  { key: '/projects', label: '迁移批次管理', icon: FolderKanban },
  { key: '/datasources', label: '数据库连接管理', icon: Database },
  { key: '/dicts', label: '代码字典映射', icon: BookOpen },
  { key: '/audit-logs', label: '操作审计日志', icon: ClipboardList },
  { key: '/mcp-hub', label: 'AI / MCP 接入', icon: Cpu },
  { key: '/engine-tuning', label: '引擎性能调优', icon: SlidersHorizontal },
  { key: '/storage-settings', label: '系统存储库配置', icon: HardDrive },
];

function RouteFallback() {
  return (
    <div
      style={{
        display: 'flex',
        flexDirection: 'column',
        justifyContent: 'center',
        alignItems: 'center',
        gap: 12,
        padding: 96,
      }}
    >
      <Spin size="large" />
      <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>加载页面中...</span>
    </div>
  );
}

/**
 * Isolated leaf engine-status store & widget so 15s system-info polling NEVER re-renders App / Routes / active pages.
 */
type SysSnapshot = { info: SystemInfo | null; online: boolean };
let latestSysSnapshot: SysSnapshot = { info: null, online: true };
let sysInFlight = false;
const sysListeners = new Set<() => void>();

function notifySysListeners() {
  sysListeners.forEach((fn) => fn());
}

function triggerRefreshSysInfo(force = false, isFullscreenEditor = false) {
  if (!force && (document.hidden || isFullscreenEditor)) return;
  if (sysInFlight) return;
  sysInFlight = true;
  api
    .getSystemInfo(false)
    .then((info) => {
      latestSysSnapshot = { info, online: true };
      notifySysListeners();
    })
    .catch(() => {
      if (latestSysSnapshot.online) {
        latestSysSnapshot = { ...latestSysSnapshot, online: false };
        notifySysListeners();
      }
    })
    .finally(() => {
      sysInFlight = false;
    });
}

function useSysSnapshot(): SysSnapshot {
  const [snap, setSnap] = useState<SysSnapshot>(latestSysSnapshot);
  useEffect(() => {
    const onUpdate = () => setSnap(latestSysSnapshot);
    sysListeners.add(onUpdate);
    return () => {
      sysListeners.delete(onUpdate);
    };
  }, []);
  return snap;
}

const AppVersionPill = React.memo(function AppVersionPill() {
  const { info } = useSysSnapshot();
  return (
    <StatusPill tone="neutral" mono style={{ marginLeft: 4 }}>
      v{info?.version || '1.0'}
    </StatusPill>
  );
});

const EngineStatusCard = React.memo(function EngineStatusCard({ collapsed }: { collapsed: boolean }) {
  const { info: sysInfo, online: sysOnline } = useSysSnapshot();

  useEffect(() => {
    triggerRefreshSysInfo(false, false);
    const timer = window.setInterval(() => triggerRefreshSysInfo(false, false), 15000);
    const onVisibilityChange = () => {
      if (!document.hidden) {
        triggerRefreshSysInfo(false, false);
      }
    };
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  }, []);

  const heapPct =
    sysInfo && sysInfo.heapMaxMb > 0
      ? Math.min(100, Math.round((sysInfo.heapUsedMb / sysInfo.heapMaxMb) * 100))
      : 0;

  const engineTooltip = sysOnline
    ? sysInfo
      ? `服务运行中 · JDK ${sysInfo.javaVersion} · 内存 ${sysInfo.heapUsedMb}/${sysInfo.heapMaxMb}M (${heapPct}%) · 存储 ${sysInfo.metaStoreDbType || 'H2'} · 工作目录: ${sysInfo.workDir}`
      : '服务运行中'
    : '后端服务连接断开，正在每 15 秒自动重连检查';

  if (collapsed) {
    return (
      <Tooltip placement="right" title={engineTooltip}>
        <div className="geist-engine-collapsed" aria-label={sysOnline ? '服务运行中' : '服务离线'}>
          <span
            className={`geist-pill-dot${sysOnline ? ' is-pulse' : ''}`}
            style={{ color: sysOnline ? (heapPct > 80 ? 'var(--status-amber)' : 'var(--status-green)') : 'var(--status-red)' }}
          />
        </div>
      </Tooltip>
    );
  }
  if (!sysInfo && sysOnline) return null;
  return (
    <Tooltip placement="right" title={engineTooltip}>
      <div className="geist-engine-card">
        <div className="geist-engine-row">
          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
            <span
              className={`geist-pill-dot${sysOnline ? ' is-pulse' : ''}`}
              style={{ color: sysOnline ? 'var(--status-green)' : 'var(--status-red)' }}
            />
            {sysOnline ? '服务运行中' : '服务已断开'}
          </span>
          {sysInfo && (
            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              JDK {sysInfo.javaVersion}
            </span>
          )}
        </div>
        {sysInfo && (
          <>
            <div className="geist-engine-bar">
              <div
                className="geist-engine-bar-fill"
                style={{
                  width: `${heapPct}%`,
                  background: !sysOnline
                    ? 'var(--status-red)'
                    : heapPct > 80
                      ? 'var(--status-red)'
                      : 'var(--brand-primary)',
                }}
              />
            </div>
            <div
              className="mono"
              style={{ display: 'flex', justifyContent: 'space-between', fontSize: 'var(--fs-xs)' }}
            >
              <span>
                内存 {sysInfo.heapUsedMb}/{sysInfo.heapMaxMb}M
              </span>
              <span>存储 {sysInfo.metaStoreDbType || 'H2'}</span>
            </div>
          </>
        )}
      </div>
    </Tooltip>
  );
});

export default function App() {
  const navigate = useNavigate();
  const location = useLocation();
  const [collapsed, setCollapsed] = useState(false);
  const [demoLoading, setDemoLoading] = useState(false);
  const [workspaceProjectName, setWorkspaceProjectName] = useState<string>('');

  const isFullscreenEditor = location.pathname.includes('/editor');
  const isWorkspaceRoute = location.pathname.includes('/workspace');
  const isProjectsListRoute = location.pathname === '/projects';

  useEffect(() => {
    if (!isWorkspaceRoute) {
      setWorkspaceProjectName('');
    }
  }, [isWorkspaceRoute]);

  const handleInitDemo = useCallback(async () => {
    setDemoLoading(true);
    try {
      const res = await api.initDemoSandbox();
      message.success(res.message);
      triggerRefreshSysInfo(true, false);
      navigate(`/projects/${res.projectId}/workspace?tab=dag`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '初始化体验示例失败');
    } finally {
      setDemoLoading(false);
    }
  }, [navigate]);

  const handleProjectLoaded = useCallback((p: { name?: string } | null) => {
    setWorkspaceProjectName(p?.name || '');
  }, []);

  const selectedKey = location.pathname.startsWith('/overview') || location.pathname === '/'
    ? '/overview'
    : location.pathname.startsWith('/datasources')
      ? '/datasources'
      : location.pathname.startsWith('/dicts')
        ? '/dicts'
        : location.pathname.startsWith('/audit-logs')
          ? '/audit-logs'
          : location.pathname.startsWith('/mcp-hub')
            ? '/mcp-hub'
            : location.pathname.startsWith('/engine-tuning')
              ? '/engine-tuning'
              : location.pathname.startsWith('/storage-settings')
                ? '/storage-settings'
                : '/projects';

  const currentSectionLabel = isWorkspaceRoute
    ? workspaceProjectName || '批次工作台'
    : NAV_ITEMS.find((i) => i.key === selectedKey)?.label || '迁移总览监控';

  if (isFullscreenEditor) {
    return (
      <Suspense fallback={<RouteFallback />}>
        <Routes>
          <Route path="/projects/:projectId/jobs/:jobId/editor" element={<MappingEditorPage />} />
        </Routes>
      </Suspense>
    );
  }

  return (
    <Layout className="geist-shell">
      <Sider
        className="geist-sider"
        collapsible
        collapsed={collapsed}
        trigger={null}
        width={244}
        collapsedWidth={64}
      >
        <div>
          <div
            className="geist-logo"
            role="button"
            tabIndex={0}
            aria-label="返回迁移总览监控"
            onClick={() => navigate('/overview')}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                navigate('/overview');
              }
            }}
          >
            <span className="geist-logo-mark">DM</span>
            {!collapsed && (
              <div style={{ minWidth: 0 }}>
                <div className="geist-logo-title">DB Migrator</div>
                <div className="geist-logo-sub">异构数据库可视化迁移平台</div>
              </div>
            )}
          </div>

          <div className="geist-nav-section">
            {!collapsed && <div className="geist-nav-label">功能菜单</div>}
            <nav className="geist-nav-list">
              {NAV_ITEMS.map((item) => {
                const Icon = item.icon;
                const active = selectedKey === item.key;
                const btn = (
                  <button
                    key={item.key}
                    type="button"
                    aria-label={item.label}
                    aria-current={active ? 'page' : undefined}
                    title={collapsed ? item.label : undefined}
                    className={`geist-nav-item${active ? ' is-active' : ''}${collapsed ? ' is-collapsed' : ''}`}
                    onClick={() => navigate(item.key)}
                  >
                    <Icon size={16} strokeWidth={active ? 2 : 1.75} />
                    {!collapsed && <span>{item.label}</span>}
                  </button>
                );
                return collapsed ? (
                  <Tooltip key={item.key} title={item.label} placement="right">
                    <span style={{ display: 'block' }}>{btn}</span>
                  </Tooltip>
                ) : (
                  btn
                );
              })}
            </nav>
          </div>
        </div>

        <div className="geist-sider-footer">
          <EngineStatusCard collapsed={collapsed} />

          <button
            type="button"
            className="geist-collapse-btn"
            onClick={() => setCollapsed((c) => !c)}
            aria-label={collapsed ? '展开侧边栏' : '收起侧边栏'}
          >
            {collapsed ? (
              <PanelLeftOpen size={15} strokeWidth={1.75} />
            ) : (
              <>
                <PanelLeftClose size={15} strokeWidth={1.75} />
                <span>收起导航</span>
              </>
            )}
          </button>
        </div>
      </Sider>

      <Layout style={{ background: 'var(--bg-canvas)' }}>
        <Header className="geist-header">
          <div className="geist-header-crumb">
            <button
              type="button"
              className="geist-breadcrumb-btn"
              onClick={() => navigate('/overview')}
            >
              DB Migrator
            </button>
            {isWorkspaceRoute && (
              <>
                <span className="geist-header-sep">/</span>
                <button
                  type="button"
                  className="geist-breadcrumb-btn"
                  style={{ whiteSpace: 'nowrap' }}
                  onClick={() => navigate('/projects')}
                >
                  迁移批次管理
                </button>
              </>
            )}
            <span className="geist-header-sep">/</span>
            <span
              style={{
                fontWeight: 600,
                color: 'var(--text-primary)',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
              title={currentSectionLabel}
            >
              {currentSectionLabel}
            </span>
            <AppVersionPill />
          </div>

          <Space size={10}>
            <FontScaleSwitcher />
            {isProjectsListRoute && (
              <Popconfirm
                title="初始化内置体验示例？"
                description="将创建本地 H2 示例库、示例迁移批次与测试数据（不影响现有外部数据源）。"
                okText="立即创建"
                cancelText="取消"
                onConfirm={handleInitDemo}
              >
                <Tooltip title="一键创建内置示例库与测试数据（200 条客户 + 350 条订单 + 3 条异常记录），无需外部数据库即可完整体验迁移流程">
                  <Button
                    icon={<FlaskConical size={15} strokeWidth={1.8} />}
                    loading={demoLoading}
                  >
                    一键体验示例
                  </Button>
                </Tooltip>
              </Popconfirm>
            )}
          </Space>
        </Header>

        <Content className="geist-content">
          <Suspense fallback={<RouteFallback />}>
            <Routes>
              <Route path="/" element={<Navigate to="/overview" replace />} />
              <Route path="/overview" element={<OverviewMonitorPage />} />
              <Route
                path="/projects"
                element={<ProjectsPage onInitDemo={handleInitDemo} demoLoading={demoLoading} />}
              />
              <Route path="/datasources" element={<DatasourcesPage />} />
              <Route path="/dicts" element={<DictsPage />} />
              <Route path="/audit-logs" element={<AuditLogsPage />} />
              <Route path="/mcp-hub" element={<McpHubPage />} />
              <Route path="/engine-tuning" element={<EngineTuningPage />} />
              <Route path="/storage-settings" element={<MetaStoreSettingsPage />} />
              <Route
                path="/projects/:projectId/workspace"
                element={<ProjectWorkspacePage onProjectLoaded={handleProjectLoaded} />}
              />
              <Route path="*" element={<Navigate to="/overview" replace />} />
            </Routes>
          </Suspense>
        </Content>
      </Layout>
    </Layout>
  );
}
