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
  Pencil,
  SlidersHorizontal,
} from 'lucide-react';
import { api } from './api/client';
import type { MigBusinessModule, MigProject, SystemBranding, SystemInfo } from './types/migrator';
import { StatusPill } from './components/ui/GeistUI';
import { getModuleColorMeta } from './components/modules/moduleColors';
import { FontScaleSwitcher } from './theme/FontScaleContext';
import SystemBrandingModal, {
  resolveBrandToneColor,
  resolveBrandToneShadow,
  resolveLogoMarkFontSize,
} from './components/SystemBrandingModal';
import ConnectionPoolDrawer from './components/ConnectionPoolDrawer';
import { CollabProvider, useCollabActions } from './context/CollabContext';
import GlobalPresenceBar, { CollabNudgeListener } from './components/collab/GlobalPresenceBar';
import './styles/admin-pages.css';
import './styles/collab.css';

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

const BRANDING_CACHE_KEY = 'db_migrator_system_branding_v1';
const SIDER_COLLAPSED_STORAGE_KEY = 'db_migrator_sider_collapsed_v1';
const NARROW_VIEWPORT_BREAKPOINT = 1360;

function readInitialSiderCollapsed(): boolean {
  try {
    const saved = window.localStorage.getItem(SIDER_COLLAPSED_STORAGE_KEY);
    if (saved === 'true') return true;
    if (saved === 'false') return false;
  } catch {
    // ignore storage errors
  }
  return typeof window !== 'undefined' && window.innerWidth < NARROW_VIEWPORT_BREAKPOINT;
}

const DEFAULT_BRANDING: SystemBranding = {
  projectName: '',
  subtitle: '',
  logoMark: '',
  badgeTone: 'indigo',
  displayProjectName: 'DB Migrator',
  displaySubtitle: '异构数据库可视化迁移平台',
  displayLogoMark: 'DM',
  customized: false,
};

function loadCachedBranding(): SystemBranding {
  try {
    const raw = window.localStorage.getItem(BRANDING_CACHE_KEY);
    if (!raw) return DEFAULT_BRANDING;
    const parsed = JSON.parse(raw) as Partial<SystemBranding>;
    if (!parsed || typeof parsed !== 'object') return DEFAULT_BRANDING;
    return {
      projectName: parsed.projectName || '',
      subtitle: parsed.subtitle || '',
      logoMark: parsed.logoMark || '',
      badgeTone: parsed.badgeTone || 'indigo',
      displayProjectName: parsed.displayProjectName || parsed.projectName || DEFAULT_BRANDING.displayProjectName,
      displaySubtitle: parsed.displaySubtitle || parsed.subtitle || DEFAULT_BRANDING.displaySubtitle,
      displayLogoMark: parsed.displayLogoMark || parsed.logoMark || DEFAULT_BRANDING.displayLogoMark,
      customized: Boolean(parsed.customized),
    };
  } catch {
    return DEFAULT_BRANDING;
  }
}

function isSameBranding(a: SystemBranding, b: SystemBranding): boolean {
  return (
    a.projectName === b.projectName &&
    a.subtitle === b.subtitle &&
    a.logoMark === b.logoMark &&
    a.badgeTone === b.badgeTone &&
    a.displayProjectName === b.displayProjectName &&
    a.displaySubtitle === b.displaySubtitle &&
    a.displayLogoMark === b.displayLogoMark &&
    a.customized === b.customized
  );
}

let latestBranding: SystemBranding = loadCachedBranding();
const brandingListeners = new Set<() => void>();

function applyBrandingUpdate(next?: SystemBranding | null) {
  if (!next) return;
  const normalized: SystemBranding = {
    projectName: next.projectName || '',
    subtitle: next.subtitle || '',
    logoMark: next.logoMark || '',
    badgeTone: next.badgeTone || 'indigo',
    displayProjectName: next.displayProjectName || next.projectName || DEFAULT_BRANDING.displayProjectName,
    displaySubtitle: next.displaySubtitle || next.subtitle || DEFAULT_BRANDING.displaySubtitle,
    displayLogoMark: next.displayLogoMark || next.logoMark || DEFAULT_BRANDING.displayLogoMark,
    customized: Boolean(next.customized),
  };
  if (isSameBranding(latestBranding, normalized)) return;
  latestBranding = normalized;
  try {
    window.localStorage.setItem(BRANDING_CACHE_KEY, JSON.stringify(normalized));
  } catch {
    // ignore storage quota errors
  }
  brandingListeners.forEach((fn) => fn());
}

function useSystemBranding(): SystemBranding {
  const [branding, setBranding] = useState<SystemBranding>(latestBranding);
  useEffect(() => {
    const onUpdate = () => setBranding(latestBranding);
    brandingListeners.add(onUpdate);
    return () => {
      brandingListeners.delete(onUpdate);
    };
  }, []);
  return branding;
}

function escapeXml(str: string): string {
  return str
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;');
}

const DocumentBrandingEffect = React.memo(function DocumentBrandingEffect({
  fetchBrandingStandalone = false,
}: {
  fetchBrandingStandalone?: boolean;
}) {
  const branding = useSystemBranding();

  useEffect(() => {
    if (fetchBrandingStandalone && !latestSysSnapshot.info) {
      api
        .getSystemBranding()
        .then((b) => applyBrandingUpdate(b))
        .catch(() => {});
    }
  }, [fetchBrandingStandalone]);

  useEffect(() => {
    const title = branding.projectName
      ? `${branding.displayProjectName} · DB Migrator`
      : `${branding.displayProjectName} · ${branding.displaySubtitle}`;
    document.title = title;

    const bg = resolveBrandToneColor(branding.badgeTone);
    const mark = branding.displayLogoMark || 'DM';
    const fontSize = resolveLogoMarkFontSize(mark) + 1;
    const svg = `<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'><rect width='32' height='32' rx='7' fill='${bg}'/><text x='16' y='21' text-anchor='middle' font-family='Inter,Segoe UI,PingFang SC,Microsoft YaHei,sans-serif' font-weight='700' font-size='${fontSize}' fill='#ffffff'>${escapeXml(mark)}</text></svg>`;
    const href = `data:image/svg+xml,${encodeURIComponent(svg)}`;
    let iconLink = document.querySelector<HTMLLinkElement>("link[rel='icon']");
    if (!iconLink) {
      iconLink = document.createElement('link');
      iconLink.rel = 'icon';
      iconLink.type = 'image/svg+xml';
      document.head.appendChild(iconLink);
    }
    iconLink.href = href;
  }, [branding]);

  return null;
});

const SidebarBrandLogo = React.memo(function SidebarBrandLogo({
  collapsed,
  onNavigateOverview,
  onOpenEdit,
}: {
  collapsed: boolean;
  onNavigateOverview: () => void;
  onOpenEdit: () => void;
}) {
  const branding = useSystemBranding();
  const badgeColor = resolveBrandToneColor(branding.badgeTone);
  const badgeShadow = resolveBrandToneShadow(branding.badgeTone);
  const markFontSize = resolveLogoMarkFontSize(branding.displayLogoMark);

  const handleLogoActivate = onNavigateOverview;

  const logoContent = (
    <div
      className={`geist-logo${collapsed ? ' is-collapsed' : ''}`}
      role="button"
      tabIndex={0}
      aria-label={`返回迁移总览监控（当前：${branding.displayProjectName}）`}
      onClick={handleLogoActivate}
      onKeyDown={(e) => {
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault();
          handleLogoActivate();
        }
      }}
    >
      <span
        className="geist-logo-mark"
        style={{ background: badgeColor, boxShadow: badgeShadow, fontSize: markFontSize }}
      >
        {branding.displayLogoMark}
      </span>
      {!collapsed && (
        <>
          <div className="geist-logo-text">
            <div className="geist-logo-title" title={branding.displayProjectName}>
              {branding.displayProjectName}
            </div>
            <div className="geist-logo-sub" title={branding.displaySubtitle}>
              {branding.displaySubtitle}
            </div>
          </div>
          <Tooltip title="配置左上角项目名称">
            <button
              type="button"
              className="geist-logo-edit-btn"
              aria-label="配置左上角项目名称"
              onClick={(e) => {
                e.stopPropagation();
                onOpenEdit();
              }}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.stopPropagation();
                }
              }}
            >
              <Pencil size={13} strokeWidth={1.8} />
            </button>
          </Tooltip>
        </>
      )}
    </div>
  );

  if (collapsed) {
    return (
      <Tooltip
        placement="right"
        title={`${branding.displayProjectName} · 点击返回迁移总览监控`}
      >
        {logoContent}
      </Tooltip>
    );
  }
  return logoContent;
});

const HeaderBrandCrumb = React.memo(function HeaderBrandCrumb({
  onNavigateOverview,
}: {
  onNavigateOverview: () => void;
}) {
  const branding = useSystemBranding();
  return (
    <button
      type="button"
      className="geist-breadcrumb-btn"
      style={{
        maxWidth: 200,
        overflow: 'hidden',
        textOverflow: 'ellipsis',
        whiteSpace: 'nowrap',
      }}
      title={branding.displayProjectName}
      onClick={onNavigateOverview}
    >
      {branding.displayProjectName}
    </button>
  );
});

const BrandingModalHost = React.memo(function BrandingModalHost({
  open,
  onClose,
}: {
  open: boolean;
  onClose: () => void;
}) {
  const branding = useSystemBranding();
  return (
    <SystemBrandingModal
      open={open}
      branding={branding}
      onClose={onClose}
      onSaved={(next) => applyBrandingUpdate(next)}
    />
  );
});

/**
 * Isolated leaf engine-status store & widget so 15s system-info polling NEVER re-renders App / Routes / active pages.
 */
type SysSnapshot = { info: SystemInfo | null; online: boolean };
let latestSysSnapshot: SysSnapshot = { info: null, online: true };
let sysInFlight = false;
let sysPendingForceRefresh = false;
let lastPoolSummaryFp = '';
const sysListeners = new Set<() => void>();

function notifySysListeners() {
  sysListeners.forEach((fn) => fn());
}

function poolSummaryFingerprint(info?: SystemInfo | null): string {
  const ps = info?.poolSummary;
  if (!ps) return '';
  return `${ps.poolCount}|${ps.dynamicPoolCount}|${ps.activeConnections}|${ps.idleConnections}|${ps.totalConnections}|${ps.maxPoolSize}|${ps.threadsAwaitingConnection}`;
}

function triggerRefreshSysInfo(force = false, isFullscreenEditor = false) {
  if (!force && (document.hidden || isFullscreenEditor)) return;
  if (sysInFlight) {
    if (force) {
      sysPendingForceRefresh = true;
    }
    return;
  }
  sysInFlight = true;
  const needCountsForProjects =
    typeof window !== 'undefined' &&
    window.location.pathname === '/projects' &&
    !latestSysSnapshot.info;
  api
    .getSystemInfo(needCountsForProjects, force)
    .then((info) => {
      const nextFp = poolSummaryFingerprint(info);
      const poolChanged = lastPoolSummaryFp !== '' && nextFp !== lastPoolSummaryFp;
      lastPoolSummaryFp = nextFp;
      latestSysSnapshot = { info, online: true };
      if (info?.branding) {
        applyBrandingUpdate(info.branding);
      }
      notifySysListeners();
      if (poolChanged && typeof window !== 'undefined') {
        window.dispatchEvent(new CustomEvent('db-migrator:pools-synced'));
      }
    })
    .catch(() => {
      if (latestSysSnapshot.online) {
        latestSysSnapshot = { ...latestSysSnapshot, online: false };
        notifySysListeners();
      }
    })
    .finally(() => {
      sysInFlight = false;
      if (sysPendingForceRefresh) {
        sysPendingForceRefresh = false;
        triggerRefreshSysInfo(true, false);
      }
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
  const [poolDrawerOpen, setPoolDrawerOpen] = useState(false);

  useEffect(() => {
    triggerRefreshSysInfo(false, false);
    const timer = window.setInterval(() => triggerRefreshSysInfo(false, false), 15000);
    const onVisibilityChange = () => {
      if (!document.hidden) {
        triggerRefreshSysInfo(false, false);
      }
    };
    const onOpenDrawer = () => setPoolDrawerOpen(true);
    const onPoolsChanged = () => triggerRefreshSysInfo(true, false);
    document.addEventListener('visibilitychange', onVisibilityChange);
    window.addEventListener('db-migrator:open-pool-drawer', onOpenDrawer);
    window.addEventListener('db-migrator:pools-changed', onPoolsChanged);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibilityChange);
      window.removeEventListener('db-migrator:open-pool-drawer', onOpenDrawer);
      window.removeEventListener('db-migrator:pools-changed', onPoolsChanged);
    };
  }, []);

  const heapPct =
    sysInfo && sysInfo.heapMaxMb > 0
      ? Math.min(100, Math.round((sysInfo.heapUsedMb / sysInfo.heapMaxMb) * 100))
      : 0;

  const ps = sysInfo?.poolSummary;
  const poolMax = ps && ps.maxPoolSize > 0 ? ps.maxPoolSize : 0;
  const rawPoolActivePct = ps && poolMax > 0 ? Math.round((ps.activeConnections / poolMax) * 100) : 0;
  const poolActivePct =
    ps && poolMax > 0 && ps.activeConnections > 0 ? Math.min(100, Math.max(2, rawPoolActivePct)) : 0;
  const rawPoolIdlePct = ps && poolMax > 0 ? Math.round((ps.idleConnections / poolMax) * 100) : 0;
  const poolIdlePct =
    ps && poolMax > 0 && ps.idleConnections > 0
      ? Math.min(100 - poolActivePct, Math.max(2, rawPoolIdlePct))
      : 0;
  const poolWaiting = ps?.threadsAwaitingConnection ?? 0;
  const poolHot = poolWaiting > 0 || poolActivePct >= 80;

  const engineTooltip = sysOnline
    ? sysInfo
      ? `服务运行中 · 内存 ${sysInfo.heapUsedMb}/${sysInfo.heapMaxMb}M (${heapPct}%) · 存储 ${sysInfo.metaStoreDbType || 'H2'}${
          ps
            ? ` · 连接池 ${ps.poolCount} 个 (${ps.activeConnections}活/${ps.idleConnections}闲/${ps.maxPoolSize}上限${
                poolWaiting > 0 ? `，排队 ${poolWaiting}` : ''
              })`
            : ''
        } · 点击查看实时连接池监控`
      : '服务运行中 · 点击查看实时连接池监控'
    : '后端服务连接断开，正在每 15 秒自动重连检查';

  const handleOpenPoolDrawer = () => setPoolDrawerOpen(true);

  if (collapsed) {
    return (
      <>
        <Tooltip placement="right" title={engineTooltip}>
          <div
            className="geist-engine-collapsed is-clickable"
            role="button"
            tabIndex={0}
            aria-label={sysOnline ? '查看数据库连接池监控' : '服务离线'}
            onClick={handleOpenPoolDrawer}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                handleOpenPoolDrawer();
              }
            }}
          >
            <span
              className={`geist-pill-dot${sysOnline ? ' is-pulse' : ''}`}
              style={{
                color: !sysOnline
                  ? 'var(--status-red)'
                  : poolWaiting > 0
                    ? 'var(--status-red)'
                    : heapPct > 80 || poolActivePct >= 80
                      ? 'var(--status-amber)'
                      : 'var(--status-green)',
              }}
            />
          </div>
        </Tooltip>
        <ConnectionPoolDrawer
          open={poolDrawerOpen}
          onClose={() => setPoolDrawerOpen(false)}
          onPoolChanged={() => triggerRefreshSysInfo(true, false)}
        />
      </>
    );
  }
  if (!sysInfo && sysOnline) {
    return (
      <div className="geist-engine-card geist-engine-skeleton" aria-busy="true" aria-label="正在加载引擎状态">
        <div className="geist-engine-row" style={{ marginBottom: 0 }}>
          <span className="geist-engine-skel-line" style={{ width: '44%' }} />
          <span className="geist-engine-skel-line" style={{ width: '30%' }} />
        </div>
        <div>
          <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 6 }}>
            <span className="geist-engine-skel-line" style={{ width: '48%' }} />
            <span className="geist-engine-skel-line" style={{ width: '28%' }} />
          </div>
          <div className="geist-engine-skel-bar" />
        </div>
        <div>
          <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 6 }}>
            <span className="geist-engine-skel-line" style={{ width: '54%' }} />
            <span className="geist-engine-skel-line" style={{ width: '22%' }} />
          </div>
          <div className="geist-engine-skel-bar" />
        </div>
      </div>
    );
  }
  return (
    <>
      <Tooltip placement="right" title={engineTooltip}>
        <div
          className="geist-engine-card is-clickable"
          role="button"
          tabIndex={0}
          aria-label="点击查看数据库连接池实时监控"
          onClick={handleOpenPoolDrawer}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault();
              handleOpenPoolDrawer();
            }
          }}
        >
          <div className="geist-engine-row">
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
              <span
                className={`geist-pill-dot${sysOnline ? ' is-pulse' : ''}`}
                style={{
                  color: !sysOnline
                    ? 'var(--status-red)'
                    : poolWaiting > 0
                      ? 'var(--status-red)'
                      : 'var(--status-green)',
                }}
              />
              {sysOnline ? '服务运行中' : '服务已断开'}
            </span>
            {ps && (
              <span
                className="mono"
                style={{
                  fontSize: 'calc(var(--fs-xs) - 0.5px)',
                  fontWeight: 600,
                  padding: '1px 6px',
                  borderRadius: 999,
                  background:
                    poolWaiting > 0
                      ? 'var(--status-red-soft)'
                      : poolHot
                        ? 'var(--status-amber-soft)'
                        : 'var(--brand-soft)',
                  color:
                    poolWaiting > 0
                      ? 'var(--status-red-text)'
                      : poolHot
                        ? 'var(--status-amber-text)'
                        : 'var(--brand-text)',
                }}
              >
                {poolWaiting > 0 ? `排队 ${poolWaiting} · ${ps.poolCount}池` : `${ps.poolCount} 个连接池`}
              </span>
            )}
          </div>
          {sysInfo && (
            <>
              <div
                className="mono"
                style={{ display: 'flex', justifyContent: 'space-between', fontSize: 'var(--fs-xs)', marginTop: 4 }}
              >
                <span>
                  内存 {sysInfo.heapUsedMb}/{sysInfo.heapMaxMb}M
                </span>
                <span>存储 {sysInfo.metaStoreDbType || 'H2'}</span>
              </div>
              <div className="geist-engine-bar" style={{ margin: '4px 0 7px' }}>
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
              {ps && (
                <>
                  <div
                    className="mono"
                    style={{ display: 'flex', justifyContent: 'space-between', fontSize: 'var(--fs-xs)' }}
                  >
                    <span>
                      连接 <strong style={{ color: 'var(--text-primary)' }}>{ps.activeConnections}</strong>活/{ps.idleConnections}闲/{ps.maxPoolSize}
                    </span>
                    <span style={{ color: 'var(--brand-primary)', fontWeight: 550 }}>详情 ↗</span>
                  </div>
                  <div className="pool-stacked-bar" style={{ height: 5, marginTop: 4 }}>
                    {poolActivePct > 0 && (
                      <div
                        className="pool-stacked-seg"
                        style={{
                          width: `${poolActivePct}%`,
                          background: poolWaiting > 0 ? 'var(--status-red)' : poolHot ? 'var(--status-amber)' : 'var(--brand-primary)',
                        }}
                      />
                    )}
                    {poolIdlePct > 0 && (
                      <div
                        className="pool-stacked-seg"
                        style={{ width: `${poolIdlePct}%`, background: 'var(--pool-idle-bar, #93c5fd)' }}
                      />
                    )}
                  </div>
                </>
              )}
            </>
          )}
        </div>
      </Tooltip>
      <ConnectionPoolDrawer
        open={poolDrawerOpen}
        onClose={() => setPoolDrawerOpen(false)}
        onPoolChanged={() => triggerRefreshSysInfo(true, false)}
      />
    </>
  );
});

function AppShell() {
  const navigate = useNavigate();
  const location = useLocation();
  const { setPresencePatch } = useCollabActions();
  const [collapsed, setCollapsed] = useState<boolean>(readInitialSiderCollapsed);
  const [demoLoading, setDemoLoading] = useState(false);
  const [workspaceContext, setWorkspaceContext] = useState<{
    project: MigProject;
    module: MigBusinessModule | null;
  } | null>(null);
  const [brandingModalOpen, setBrandingModalOpen] = useState(false);

  const handleToggleCollapsed = useCallback(() => {
    setCollapsed((prev) => {
      const next = !prev;
      try {
        window.localStorage.setItem(SIDER_COLLAPSED_STORAGE_KEY, String(next));
      } catch {
        // ignore storage errors
      }
      return next;
    });
  }, []);

  const handleNavigateOverview = useCallback(() => {
    navigate('/overview');
  }, [navigate]);

  const handleOpenBrandingModal = useCallback(() => {
    setBrandingModalOpen(true);
  }, []);

  const handleCloseBrandingModal = useCallback(() => {
    setBrandingModalOpen(false);
  }, []);

  const isFullscreenEditor = location.pathname.includes('/editor');
  const isWorkspaceRoute = location.pathname.includes('/workspace');
  const isProjectsListRoute = location.pathname === '/projects';

  useEffect(() => {
    if (!isWorkspaceRoute) {
      setWorkspaceContext(null);
    }
  }, [isWorkspaceRoute]);

  const handleInitDemo = useCallback(async () => {
    setDemoLoading(true);
    try {
      const res = await api.initDemoSandbox();
      message.success(res.message);
      api.invalidateCache('system:info:');
      triggerRefreshSysInfo(true, false);
      navigate(`/projects/${res.projectId}/workspace?tab=dag`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '初始化体验示例失败');
    } finally {
      setDemoLoading(false);
    }
  }, [navigate]);

  const handleProjectLoaded = useCallback(
    (p: MigProject | null, mod?: MigBusinessModule | null) => {
      if (!p) {
        setWorkspaceContext(null);
        return;
      }
      setWorkspaceContext({ project: p, module: mod ?? null });
    },
    []
  );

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
    ? workspaceContext?.project?.name || '批次工作台'
    : NAV_ITEMS.find((i) => i.key === selectedKey)?.label || '迁移总览监控';

  const workspaceModuleColor = workspaceContext?.module
    ? getModuleColorMeta(workspaceContext.module.colorTone)
    : null;

  useEffect(() => {
    if (isFullscreenEditor) return;
    setPresencePatch({
      routePath: location.pathname,
      pageLabel: currentSectionLabel,
      projectId: isWorkspaceRoute ? workspaceContext?.project?.id || '' : '',
      projectName: isWorkspaceRoute ? workspaceContext?.project?.name || '' : '',
      jobId: '',
      jobCode: '',
      targetTable: '',
      focusCol: '',
      mode: 'VIEW',
    });
  }, [
    isFullscreenEditor,
    isWorkspaceRoute,
    location.pathname,
    currentSectionLabel,
    workspaceContext?.project?.id,
    workspaceContext?.project?.name,
    setPresencePatch,
  ]);

  if (isFullscreenEditor) {
    return (
      <>
        <DocumentBrandingEffect fetchBrandingStandalone />
        <Suspense fallback={<RouteFallback />}>
          <Routes>
            <Route path="/projects/:projectId/jobs/:jobId/editor" element={<MappingEditorPage />} />
          </Routes>
        </Suspense>
      </>
    );
  }

  return (
    <Layout className="geist-shell">
      <DocumentBrandingEffect fetchBrandingStandalone={false} />
      <BrandingModalHost open={brandingModalOpen} onClose={handleCloseBrandingModal} />
      <Sider
        className="geist-sider"
        collapsible
        collapsed={collapsed}
        trigger={null}
        width={244}
        collapsedWidth={64}
      >
        <div className="geist-sider-top">
          <SidebarBrandLogo
            collapsed={collapsed}
            onNavigateOverview={handleNavigateOverview}
            onOpenEdit={handleOpenBrandingModal}
          />

          <div className="geist-nav-scroll">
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
        </div>

        <div className="geist-sider-footer">
          <EngineStatusCard collapsed={collapsed} />

          <button
            type="button"
            className="geist-collapse-btn"
            onClick={handleToggleCollapsed}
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
            <HeaderBrandCrumb onNavigateOverview={handleNavigateOverview} />
            {isWorkspaceRoute && (
              <>
                <span className="geist-header-sep">/</span>
                <button
                  type="button"
                  className="geist-breadcrumb-btn"
                  style={{ whiteSpace: 'nowrap', flexShrink: 0 }}
                  onClick={() => navigate('/projects')}
                >
                  迁移批次管理
                </button>
                {workspaceContext && (
                  <>
                    <span className="geist-header-sep">/</span>
                    <button
                      type="button"
                      className="geist-breadcrumb-btn"
                      style={{
                        maxWidth: 190,
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                        flexShrink: 0,
                      }}
                      title={
                        workspaceContext.module
                          ? `所属业务模块：${workspaceContext.module.name}（点击查看该模块全部批次）`
                          : '未分组批次（点击查看全部未分组批次）'
                      }
                      onClick={() =>
                        navigate(
                          workspaceContext.module
                            ? `/projects?moduleId=${encodeURIComponent(workspaceContext.module.id)}`
                            : '/projects?moduleId=UNGROUPED'
                        )
                      }
                    >
                      {workspaceModuleColor && (
                        <span
                          style={{
                            width: 7,
                            height: 7,
                            borderRadius: '50%',
                            background: workspaceModuleColor.hex,
                            flexShrink: 0,
                          }}
                        />
                      )}
                      <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                        {workspaceContext.module ? workspaceContext.module.name : '未分组'}
                      </span>
                    </button>
                  </>
                )}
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
            <GlobalPresenceBar currentProjectId={workspaceContext?.project?.id} />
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

export default function App() {
  return (
    <CollabProvider>
      <CollabNudgeListener />
      <AppShell />
    </CollabProvider>
  );
}
