import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { Button, Popover, Space, Tooltip, message, notification } from 'antd';
import {
  ArrowUpRight,
  Bell,
  Check,
  Edit3,
  Eye,
  Hand,
  Users,
  X,
} from 'lucide-react';
import {
  getCollabToneStyle,
  type ClientPresence,
  type CollabNudgeEvent,
} from '../../api/collabApi';
import { useCollab } from '../../context/CollabContext';
import { StatusPill } from '../ui/GeistUI';

function formatModeBadge(mode?: string): { label: string; tone: 'amber' | 'blue' | 'neutral' } {
  const m = (mode || '').toUpperCase();
  if (m === 'EDIT') return { label: '编辑中', tone: 'amber' };
  if (m === 'READONLY_WATCH') return { label: '围观中', tone: 'blue' };
  return { label: '浏览中', tone: 'neutral' };
}

function buildPeerLocationText(peer: ClientPresence): string {
  const parts: string[] = [];
  if (peer.projectName) parts.push(peer.projectName);
  if (peer.targetTable) {
    parts.push(peer.targetTable);
  } else if (peer.jobCode) {
    parts.push(peer.jobCode);
  } else if (peer.pageLabel) {
    parts.push(peer.pageLabel);
  }
  if (peer.focusCol) {
    parts.push(`聚焦 ${peer.focusCol}`);
  }
  return parts.join(' · ') || peer.routePath || '在线';
}

function resolvePeerDestination(peer: ClientPresence): string | null {
  if (peer.projectId && peer.jobId) {
    return `/projects/${encodeURIComponent(peer.projectId)}/jobs/${encodeURIComponent(peer.jobId)}/editor`;
  }
  if (peer.projectId) {
    return `/projects/${encodeURIComponent(peer.projectId)}/workspace`;
  }
  if (peer.routePath && peer.routePath.startsWith('/')) {
    return peer.routePath;
  }
  return null;
}

/**
 * Headless global nudge listener mounted once under CollabProvider so TAKEOVER_REQUEST
 * and PING notifications always work in both main shell and fullscreen MappingEditorPage.
 */
export const CollabNudgeListener = React.memo(function CollabNudgeListener() {
  const { lastNudge, me, sendNudge, invokeYieldEditForJob } = useCollab();
  const navigate = useNavigate();
  const handledIdsRef = useRef<Set<string>>(new Set());

  useEffect(() => {
    if (!lastNudge) return;
    const nudgeKey = lastNudge.id || `${lastNudge.type}_${lastNudge.sentAtMs}`;
    if (handledIdsRef.current.has(nudgeKey)) return;
    handledIdsRef.current.add(nudgeKey);
    if (handledIdsRef.current.size > 100) {
      const oldest = handledIdsRef.current.values().next().value;
      if (oldest) handledIdsRef.current.delete(oldest);
    }

    const handleNudge = (nudge: CollabNudgeEvent) => {
      const type = (nudge.type || '').toUpperCase();
      if (type === 'TAKEOVER_REQUEST') {
        const notifKey = `collab-takeover-${nudgeKey}`;
        const targetLabel = nudge.targetTable || nudge.jobCode || '当前映射表';
        notification.open({
          key: notifKey,
          duration: 30,
          placement: 'topRight',
          icon: <Hand size={18} strokeWidth={2} color="var(--status-amber)" />,
          message: (
            <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
              {nudge.fromName} 请求接管编辑权
            </span>
          ),
          description: (
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.55 }}>
              <div>
                <strong>{nudge.fromName}</strong>
                {nudge.fromIp ? <span className="mono"> ({nudge.fromIp})</span> : null} 请求接管{' '}
                <span className="code-inline">{targetLabel}</span> 的编辑权。
              </div>
              {nudge.message && (
                <div style={{ marginTop: 4, color: 'var(--text-muted)' }}>附言：{nudge.message}</div>
              )}
            </div>
          ),
          btn: (
            <Space size={8}>
              <Button
                size="small"
                icon={<X size={12} strokeWidth={2} />}
                onClick={() => {
                  notification.destroy(notifKey);
                  void sendNudge({
                    type: 'PING',
                    targetTabId: nudge.fromTabId,
                    targetIp: nudge.fromIp,
                    projectId: nudge.projectId,
                    jobId: nudge.jobId,
                    jobCode: nudge.jobCode,
                    targetTable: nudge.targetTable,
                    message: `${me?.operatorName || '当前编辑者'} 暂未让出 ${targetLabel} 的编辑权，请稍候`,
                  }).catch(() => {});
                  message.info(`已回复 ${nudge.fromName} 暂不让出`);
                }}
              >
                暂不让出
              </Button>
              <Button
                size="small"
                type="primary"
                icon={<Check size={12} strokeWidth={2.2} />}
                onClick={() => {
                  notification.destroy(notifKey);
                  void invokeYieldEditForJob(nudge.jobId, nudge)
                    .then(() => {
                      message.success(`已将 ${targetLabel} 编辑权让出给 ${nudge.fromName}，本页切为只读围观`);
                    })
                    .catch((err: unknown) => {
                      message.error(err instanceof Error ? err.message : '让出编辑权失败');
                    });
                }}
              >
                同意让出
              </Button>
            </Space>
          ),
        });
        return;
      }

      if (type === 'PING') {
        const notifKey = `collab-ping-${nudgeKey}`;
        const dest =
          nudge.projectId && nudge.jobId
            ? `/projects/${encodeURIComponent(nudge.projectId)}/jobs/${encodeURIComponent(nudge.jobId)}/editor`
            : nudge.routePath && nudge.routePath.startsWith('/')
              ? nudge.routePath
              : null;
        const targetLabel = nudge.targetTable || nudge.jobCode || nudge.routePath || '当前页面';

        notification.open({
          key: notifKey,
          duration: 12,
          placement: 'topRight',
          icon: <Bell size={18} strokeWidth={2} color="var(--brand-primary)" />,
          message: (
            <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
              {nudge.fromName} 轻拍提醒了你
            </span>
          ),
          description: (
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.55 }}>
              {nudge.message || `呼叫你查看 ${targetLabel}`}
              {nudge.fromIp ? (
                <div className="mono" style={{ marginTop: 3, fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                  来自 {nudge.fromIp}
                </div>
              ) : null}
            </div>
          ),
          btn: dest ? (
            <Button
              size="small"
              type="primary"
              icon={<ArrowUpRight size={12} strokeWidth={2} />}
              onClick={() => {
                notification.destroy(notifKey);
                navigate(dest);
              }}
            >
              一键前往
            </Button>
          ) : undefined,
        });
      }
    };

    handleNudge(lastNudge);
  }, [lastNudge, me?.operatorName, sendNudge, invokeYieldEditForJob, navigate]);

  return null;
});

export interface GlobalPresenceBarProps {
  compact?: boolean;
  currentProjectId?: string;
  currentJobId?: string;
  currentTargetTable?: string;
  currentJobCode?: string;
}

const GlobalPresenceBar = React.memo(function GlobalPresenceBar({
  compact = false,
  currentProjectId,
  currentJobId,
  currentTargetTable,
  currentJobCode,
}: GlobalPresenceBarProps) {
  const { tabId, me, onlineUsers, connectionState, sendNudge } = useCollab();
  const navigate = useNavigate();
  const location = useLocation();
  const [open, setOpen] = useState(false);
  const [pingingTabId, setPingingTabId] = useState<string | null>(null);

  const normCurrentJobId = currentJobId != null && String(currentJobId) !== '' ? String(currentJobId) : '';
  const normCurrentProjectId =
    currentProjectId != null && String(currentProjectId) !== '' ? String(currentProjectId) : '';

  const peers = useMemo(() => {
    const others = onlineUsers.filter((u) => u.tabId !== tabId);
    const score = (u: ClientPresence) => {
      if (normCurrentJobId && String(u.jobId ?? '') === normCurrentJobId) return 0;
      if (normCurrentProjectId && String(u.projectId ?? '') === normCurrentProjectId) return 1;
      return 2;
    };
    return [...others].sort((a, b) => {
      const diff = score(a) - score(b);
      if (diff !== 0) return diff;
      return (b.lastSeenMs || 0) - (a.lastSeenMs || 0);
    });
  }, [onlineUsers, tabId, normCurrentJobId, normCurrentProjectId]);

  const groupedPeers = useMemo(() => {
    const sameJob: ClientPresence[] = [];
    const sameProject: ClientPresence[] = [];
    const others: ClientPresence[] = [];

    for (const p of peers) {
      if (normCurrentJobId && String(p.jobId ?? '') === normCurrentJobId) {
        sameJob.push(p);
      } else if (normCurrentProjectId && String(p.projectId ?? '') === normCurrentProjectId) {
        sameProject.push(p);
      } else {
        others.push(p);
      }
    }
    return { sameJob, sameProject, others };
  }, [peers, normCurrentJobId, normCurrentProjectId]);

  const visibleAvatars = peers.slice(0, 4);
  const overflowCount = Math.max(0, peers.length - visibleAvatars.length);
  const totalOnlineCount = Math.max(1, onlineUsers.length);

  const handleJumpToPeer = useCallback(
    (peer: ClientPresence) => {
      const dest = resolvePeerDestination(peer);
      if (!dest) return;
      setOpen(false);
      if (dest !== location.pathname) {
        navigate(dest);
      }
    },
    [navigate, location.pathname]
  );

  const handlePingPeer = useCallback(
    async (peer: ClientPresence) => {
      setPingingTabId(peer.tabId);
      try {
        const whereLabel = currentTargetTable || currentJobCode || location.pathname;
        await sendNudge({
          type: 'PING',
          targetTabId: peer.tabId,
          targetIp: peer.clientIp,
          projectId: currentProjectId,
          jobId: currentJobId,
          jobCode: currentJobCode,
          targetTable: currentTargetTable,
          routePath: location.pathname,
          message: `呼叫你查看 ${whereLabel}`,
        });
        message.success(`已轻拍 @提醒 ${peer.operatorName}`);
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '发送提醒失败');
      } finally {
        setPingingTabId(null);
      }
    },
    [sendNudge, currentProjectId, currentJobId, currentJobCode, currentTargetTable, location.pathname]
  );

  const renderPeerRow = (peer: ClientPresence) => {
    const tone = getCollabToneStyle(peer.avatarTone);
    const modeInfo = formatModeBadge(peer.mode);
    const isSameIp = Boolean(me?.ip && peer.clientIp === me.ip);
    const dest = resolvePeerDestination(peer);
    const canJump = Boolean(dest && dest !== location.pathname);

    return (
      <div key={peer.tabId} className="collab-peer-row">
        <span className="collab-peer-avatar" style={{ background: tone.bg }}>
          {peer.avatarText || peer.operatorName.slice(-2)}
        </span>
        <div className="collab-peer-info">
          <div className="collab-peer-name-line">
            <span className="collab-peer-name">{peer.operatorName}</span>
            {isSameIp && <StatusPill tone="neutral">同工位标签页</StatusPill>}
            <StatusPill tone={modeInfo.tone}>
              {peer.mode === 'EDIT' ? (
                <Edit3 size={10} strokeWidth={2.2} />
              ) : peer.mode === 'READONLY_WATCH' ? (
                <Eye size={10} strokeWidth={2.2} />
              ) : null}
              <span>{modeInfo.label}</span>
            </StatusPill>
          </div>
          <div className="collab-peer-loc" title={buildPeerLocationText(peer)}>
            <span className="mono collab-peer-ip">{peer.clientIp}</span>
            <span> · {buildPeerLocationText(peer)}</span>
          </div>
        </div>
        <div className="collab-peer-actions">
          {canJump && (
            <Tooltip title="一键前往对方所在页面或映射表">
              <Button
                size="small"
                type="text"
                style={{ padding: '0 6px', height: 24, color: 'var(--brand-text)' }}
                icon={<ArrowUpRight size={13} strokeWidth={2} />}
                onClick={() => handleJumpToPeer(peer)}
              />
            </Tooltip>
          )}
          <Tooltip title={`轻拍 @提醒 ${peer.operatorName} 查看我当前所在位置`}>
            <Button
              size="small"
              type="text"
              loading={pingingTabId === peer.tabId}
              style={{ padding: '0 6px', height: 24, color: 'var(--text-secondary)' }}
              icon={<Bell size={12} strokeWidth={2} />}
              onClick={() => void handlePingPeer(peer)}
            />
          </Tooltip>
        </div>
      </div>
    );
  };

  const popoverContent = (
    <div className="collab-popover-panel">
      <div className="collab-popover-header">
        <span className="collab-popover-title">
          <Users size={15} strokeWidth={2} color="var(--brand-primary)" />
          <span>实时协作在线</span>
          <StatusPill tone="blue" mono>
            {totalOnlineCount}
          </StatusPill>
        </span>
        <StatusPill
          tone={
            connectionState === 'connected'
              ? 'green'
              : connectionState === 'reconnecting' || connectionState === 'connecting'
                ? 'amber'
                : 'neutral'
          }
          dot
        >
          {connectionState === 'connected'
            ? '实时同步'
            : connectionState === 'reconnecting'
              ? '重连中'
              : connectionState === 'connecting'
                ? '连接中'
                : '离线'}
        </StatusPill>
      </div>

      <div className="collab-popover-scroll">
        {me && (
          <div>
            <div className="collab-group-title">
              <span>当前工位（本标签页）</span>
              {!me.knownOperator && (
                <button
                  type="button"
                  style={{
                    border: 'none',
                    background: 'transparent',
                    color: 'var(--brand-text)',
                    cursor: 'pointer',
                    padding: 0,
                    fontSize: 'var(--fs-2xs)',
                    fontWeight: 550,
                  }}
                  onClick={() => {
                    setOpen(false);
                    navigate('/audit-logs');
                  }}
                >
                  登记实名 →
                </button>
              )}
            </div>
            <div className="collab-peer-row is-me">
              <span
                className="collab-peer-avatar"
                style={{ background: getCollabToneStyle(me.avatarTone).bg }}
              >
                {me.avatarText || me.operatorName.slice(-2)}
              </span>
              <div className="collab-peer-info">
                <div className="collab-peer-name-line">
                  <span className="collab-peer-name">{me.operatorName}</span>
                  <StatusPill tone="blue">我</StatusPill>
                </div>
                <div className="collab-peer-loc">
                  <span className="mono collab-peer-ip">{me.ip}</span>
                  <span> · {me.knownOperator ? '已识别内网实名' : '未登记 IP 通讯录'}</span>
                </div>
              </div>
            </div>
          </div>
        )}

        {groupedPeers.sameJob.length > 0 && (
          <div>
            <div className="collab-group-title">
              <span>同表协作中</span>
              <span className="mono">{groupedPeers.sameJob.length}</span>
            </div>
            <div className="collab-peer-list">{groupedPeers.sameJob.map(renderPeerRow)}</div>
          </div>
        )}

        {groupedPeers.sameProject.length > 0 && (
          <div>
            <div className="collab-group-title">
              <span>同批次在线</span>
              <span className="mono">{groupedPeers.sameProject.length}</span>
            </div>
            <div className="collab-peer-list">{groupedPeers.sameProject.map(renderPeerRow)}</div>
          </div>
        )}

        {groupedPeers.others.length > 0 && (
          <div>
            <div className="collab-group-title">
              <span>其他页面在线</span>
              <span className="mono">{groupedPeers.others.length}</span>
            </div>
            <div className="collab-peer-list">{groupedPeers.others.map(renderPeerRow)}</div>
          </div>
        )}

        {peers.length === 0 && (
          <div
            style={{
              textAlign: 'center',
              padding: '16px 8px',
              fontSize: 'var(--fs-xs)',
              color: 'var(--text-subtle)',
            }}
          >
            当前暂无其他同事在线
          </div>
        )}
      </div>
    </div>
  );

  const liveDotClass =
    connectionState === 'connected'
      ? 'collab-live-dot'
      : connectionState === 'reconnecting' || connectionState === 'connecting'
        ? 'collab-live-dot is-reconnecting'
        : 'collab-live-dot is-offline';

  return (
    <Popover
      open={open}
      onOpenChange={setOpen}
      trigger="click"
      placement="bottomRight"
      content={popoverContent}
    >
      <Tooltip
        open={open ? false : undefined}
        title={
          me
            ? `当前实名：${me.operatorName} (${me.ip}) · 共 ${totalOnlineCount} 个在线会话 · 点击查看在线同事与位置`
            : '实时在线协作状态 · 点击查看在线同事'
        }
      >
        <button
          type="button"
          className={`collab-presence-trigger${compact ? ' is-compact' : ''}`}
          aria-label="查看实时在线同事"
        >
          {compact ? (
            <>
              <span className={liveDotClass} />
              {visibleAvatars.length > 0 ? (
                <span className="collab-avatar-stack">
                  {visibleAvatars.map((peer) => {
                    const tone = getCollabToneStyle(peer.avatarTone);
                    return (
                      <span
                        key={peer.tabId}
                        className="collab-avatar-circle"
                        style={{ background: tone.bg }}
                      >
                        {peer.avatarText || peer.operatorName.slice(-2)}
                      </span>
                    );
                  })}
                  {overflowCount > 0 && (
                    <span className="collab-avatar-overflow mono">+{overflowCount}</span>
                  )}
                </span>
              ) : (
                <Users size={13} strokeWidth={1.9} color="var(--text-secondary)" />
              )}
            </>
          ) : (
            <>
              <span className="collab-me-badge">
                <span className={liveDotClass} />
                <span style={{ overflow: 'hidden', textOverflow: 'ellipsis' }}>
                  {me?.operatorName || '在线感知'}
                </span>
              </span>

              {visibleAvatars.length > 0 ? (
                <>
                  <span className="collab-divider" />
                  <span className="collab-avatar-stack">
                    {visibleAvatars.map((peer) => {
                      const tone = getCollabToneStyle(peer.avatarTone);
                      return (
                        <span
                          key={peer.tabId}
                          className="collab-avatar-circle"
                          style={{ background: tone.bg }}
                        >
                          {peer.avatarText || peer.operatorName.slice(-2)}
                        </span>
                      );
                    })}
                    {overflowCount > 0 && (
                      <span className="collab-avatar-overflow mono">+{overflowCount}</span>
                    )}
                  </span>
                </>
              ) : (
                <span className="collab-solo-count mono">1人</span>
              )}
            </>
          )}
        </button>
      </Tooltip>
    </Popover>
  );
});

export default GlobalPresenceBar;
