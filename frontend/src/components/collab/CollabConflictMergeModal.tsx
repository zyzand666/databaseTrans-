import React, { useEffect, useMemo, useState } from 'react';
import { Alert, Button, Modal, Segmented, Space } from 'antd';
import { AlertTriangle, Check, GitMerge, Layers, Table2 } from 'lucide-react';
import type { MappingJobDsl } from '../../types/migrator';
import type { VersionConflictPayload } from '../../api/collabApi';
import {
  buildSemanticDslDiff,
  formatFieldShort,
  type DiffToken,
  type FieldSemanticDiff,
  type GlobalSemanticChange,
  type TargetGroupSemanticDiff,
  type TargetPolicyChange,
} from '../editor/snapshotSemanticDiff';
import { StatusPill } from '../ui/GeistUI';

export type MergePickSide = 'mine' | 'server';

export interface CollabConflictMergeModalProps {
  open: boolean;
  conflict: VersionConflictPayload | null;
  localDsl: MappingJobDsl | null;
  baseDsl?: MappingJobDsl | null;
  merging?: boolean;
  onCancel: () => void;
  onConfirmMerge: (mergedDsl: MappingJobDsl, latestVersion: number) => Promise<void> | void;
}

type ThreeWayOrigin = 'server_only' | 'mine_only' | 'both';

function collectChangedKeys(diff: ReturnType<typeof buildSemanticDslDiff> | null): Set<string> {
  const keys = new Set<string>();
  if (!diff) return keys;
  diff.globalChanges.forEach((g) => keys.add(g.key));
  diff.targetGroups.forEach((tg) => {
    if (tg.status === 'added' || tg.status === 'removed') {
      keys.add(tg.key);
      return;
    }
    tg.policyChanges.forEach((p) => keys.add(p.key));
    tg.fieldDiffs.forEach((f) => {
      if (f.status !== 'unchanged') keys.add(f.key);
    });
  });
  return keys;
}

function deepClone<T>(val: T): T {
  return JSON.parse(JSON.stringify(val)) as T;
}

function renderTokenInline(tokens: DiffToken[] | undefined, side: 'left' | 'right', fallback: string) {
  if (!tokens || tokens.length === 0) {
    return <span className="mono">{fallback}</span>;
  }
  return (
    <span className="mono">
      {tokens.map((tok, idx) => {
        if (tok.type === 'same') {
          return <React.Fragment key={idx}>{tok.text}</React.Fragment>;
        }
        if (side === 'left' && tok.type === 'removed') {
          return (
            <span key={idx} className="collab-diff-token-rem">
              {tok.text}
            </span>
          );
        }
        if (side === 'right' && tok.type === 'added') {
          return (
            <span key={idx} className="collab-diff-token-add">
              {tok.text}
            </span>
          );
        }
        return null;
      })}
    </span>
  );
}

function originPillFor(
  origin: ThreeWayOrigin,
  fallbackStatus: 'added' | 'removed' | 'modified'
): { label: string; tone: 'blue' | 'indigo' | 'red' | 'green' | 'amber' } {
  if (origin === 'server_only') return { label: '同事修改 · 自动采纳', tone: 'blue' };
  if (origin === 'mine_only') return { label: '我方修改 · 自动保留', tone: 'indigo' };
  if (fallbackStatus === 'added') return { label: '双方冲突 · 我方新增', tone: 'red' };
  if (fallbackStatus === 'removed') return { label: '双方冲突 · 同事新增/我方删', tone: 'red' };
  return { label: '双方同时修改 · 请确认', tone: 'red' };
}

const CollabConflictMergeModal: React.FC<CollabConflictMergeModalProps> = ({
  open,
  conflict,
  localDsl,
  baseDsl = null,
  merging = false,
  onCancel,
  onConfirmMerge,
}) => {
  const serverLatestDsl = useMemo<MappingJobDsl | null>(() => {
    if (!open || !conflict?.latestJob?.dslJson) return null;
    try {
      return JSON.parse(conflict.latestJob.dslJson) as MappingJobDsl;
    } catch {
      return null;
    }
  }, [open, conflict]);

  // left = serverLatestDsl (colleague's latest saved version), right = localDsl (my local draft)
  const diffResult = useMemo(() => {
    if (!open || !serverLatestDsl || !localDsl) return null;
    return buildSemanticDslDiff(serverLatestDsl, localDsl);
  }, [open, serverLatestDsl, localDsl]);

  // True 3-way origin classification against common ancestor baseDsl so colleague's unrelated edits default to 'server'
  const threeWayOrigins = useMemo<Record<string, ThreeWayOrigin>>(() => {
    if (!open || !diffResult || !baseDsl || !serverLatestDsl || !localDsl) {
      return {};
    }
    const serverChanged = collectChangedKeys(buildSemanticDslDiff(baseDsl, serverLatestDsl));
    const localChanged = collectChangedKeys(buildSemanticDslDiff(baseDsl, localDsl));
    const map: Record<string, ThreeWayOrigin> = {};
    const all = collectChangedKeys(diffResult);
    all.forEach((k) => {
      const s = serverChanged.has(k);
      const l = localChanged.has(k);
      if (s && !l) map[k] = 'server_only';
      else if (l && !s) map[k] = 'mine_only';
      else map[k] = 'both';
    });
    return map;
  }, [open, diffResult, baseDsl, serverLatestDsl, localDsl]);

  const allItemKeys = useMemo(() => {
    if (!diffResult) return [] as string[];
    const keys: string[] = [];
    diffResult.globalChanges.forEach((g) => keys.push(g.key));
    diffResult.targetGroups.forEach((tg) => {
      if (tg.status === 'added' || tg.status === 'removed') {
        keys.push(tg.key);
        return;
      }
      tg.policyChanges.forEach((p) => keys.push(p.key));
      tg.fieldDiffs.forEach((f) => {
        if (f.status !== 'unchanged') keys.push(f.key);
      });
    });
    return keys;
  }, [diffResult]);

  const [picks, setPicks] = useState<Record<string, MergePickSide>>({});
  const initSessionKey = open ? `${conflict?.latestVersion ?? ''}|${allItemKeys.join(',')}` : '';
  const lastInitKeyRef = React.useRef<string>('');

  useEffect(() => {
    if (!open) {
      lastInitKeyRef.current = '';
      return;
    }
    if (!initSessionKey || lastInitKeyRef.current === initSessionKey) return;
    lastInitKeyRef.current = initSessionKey;
    const init: Record<string, MergePickSide> = {};
    allItemKeys.forEach((k) => {
      init[k] = threeWayOrigins[k] === 'server_only' ? 'server' : 'mine';
    });
    setPicks(init);
  }, [open, initSessionKey, allItemKeys, threeWayOrigins]);

  const originOf = (key: string): ThreeWayOrigin => threeWayOrigins[key] || 'both';
  const pickOf = (key: string): MergePickSide =>
    picks[key] || (originOf(key) === 'server_only' ? 'server' : 'mine');

  const setPick = (key: string, side: MergePickSide) => {
    setPicks((prev) => (prev[key] === side ? prev : { ...prev, [key]: side }));
  };

  const setAllPicks = (side: MergePickSide) => {
    const next: Record<string, MergePickSide> = {};
    allItemKeys.forEach((k) => {
      next[k] = side;
    });
    setPicks(next);
  };

  const counts = useMemo(() => {
    let mine = 0;
    let server = 0;
    allItemKeys.forEach((k) => {
      if (pickOf(k) === 'server') server += 1;
      else mine += 1;
    });
    return { mine, server, total: allItemKeys.length };
  }, [allItemKeys, picks]);

  const buildMergedDsl = (): MappingJobDsl | null => {
    if (!serverLatestDsl || !localDsl || !diffResult) return null;
    if (allItemKeys.length === 0 || counts.mine === 0) {
      return deepClone(serverLatestDsl);
    }
    if (counts.server === 0) {
      return deepClone(localDsl);
    }

    // Start from localDsl and apply colleague's (left) value for every item picked as 'server'
    let draft = deepClone(localDsl);

    for (const g of diffResult.globalChanges) {
      if (pickOf(g.key) === 'server' && g.applyLeftToDraft) {
        draft = g.applyLeftToDraft(draft);
      }
    }

    // First apply policies and fields on existing modified target tables before adding/removing whole targets
    for (const tg of diffResult.targetGroups) {
      if (tg.status !== 'modified') continue;
      for (const p of tg.policyChanges) {
        if (pickOf(p.key) === 'server' && p.applyLeftToDraft) {
          draft = p.applyLeftToDraft(draft);
        }
      }
      for (const f of tg.fieldDiffs) {
        if (f.status === 'unchanged') continue;
        if (pickOf(f.key) === 'server' && f.applyLeftToDraft) {
          draft = f.applyLeftToDraft(draft);
        }
      }
    }

    // Handle whole target table additions (only in local) or removals (only in server)
    const addedTargetsToDrop = diffResult.targetGroups
      .filter((tg) => tg.status === 'added' && pickOf(tg.key) === 'server')
      .sort((a, b) => b.targetIdx - a.targetIdx);

    for (const tg of addedTargetsToDrop) {
      if (
        tg.targetIdx >= 0 &&
        tg.targetIdx < draft.targets.length &&
        (draft.targets[tg.targetIdx]?.table || '').toLowerCase() === tg.tableName.toLowerCase()
      ) {
        draft.targets.splice(tg.targetIdx, 1);
      } else {
        const idx = draft.targets.findIndex(
          (t) => (t.table || '').toLowerCase() === tg.tableName.toLowerCase()
        );
        if (idx >= 0) draft.targets.splice(idx, 1);
      }
    }

    const removedTargetsToRestore = diffResult.targetGroups.filter(
      (tg) => tg.status === 'removed' && pickOf(tg.key) === 'server'
    );
    for (const tg of removedTargetsToRestore) {
      if (tg.applyLeftTargetToDraft) {
        draft = tg.applyLeftTargetToDraft(draft);
      }
    }

    return draft;
  };

  const handleConfirm = () => {
    if (!conflict) return;
    const merged = buildMergedDsl();
    if (!merged) return;
    void onConfirmMerge(merged, conflict.latestVersion);
  };

  const renderSideToggle = (key: string) => (
    <Segmented
      size="small"
      value={pickOf(key)}
      onChange={(val) => setPick(key, val as MergePickSide)}
      options={[
        { label: '采纳同事的', value: 'server' },
        { label: '保留我的', value: 'mine' },
      ]}
    />
  );

  const renderGlobalChange = (g: GlobalSemanticChange) => {
    const picked = pickOf(g.key);
    const pill = originPillFor(originOf(g.key), g.status);
    return (
      <div key={g.key} className="collab-merge-item">
        <div className="collab-merge-item-head">
          <Space size={6} wrap>
            <StatusPill tone="neutral">{g.section}</StatusPill>
            <span style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
              {g.label}
            </span>
            <StatusPill tone={pill.tone}>{pill.label}</StatusPill>
          </Space>
          {renderSideToggle(g.key)}
        </div>
        <div className="collab-merge-columns">
          <div
            className={`collab-merge-side${picked === 'server' ? ' is-picked-server' : ''}`}
            onClick={() => setPick(g.key, 'server')}
          >
            <div className="collab-merge-side-label">
              <span>
                同事最新 (<span className="mono">v{conflict?.latestVersion}</span>)
              </span>
              {picked === 'server' && <Check size={12} strokeWidth={2.4} color="var(--status-blue)" />}
            </div>
            <div className="collab-merge-value">
              {renderTokenInline(g.tokenDiff, 'left', g.leftText)}
            </div>
          </div>
          <div
            className={`collab-merge-side${picked === 'mine' ? ' is-picked-mine' : ''}`}
            onClick={() => setPick(g.key, 'mine')}
          >
            <div className="collab-merge-side-label">
              <span>我的本地改动</span>
              {picked === 'mine' && <Check size={12} strokeWidth={2.4} color="var(--brand-primary)" />}
            </div>
            <div className="collab-merge-value">
              {renderTokenInline(g.tokenDiff, 'right', g.rightText)}
            </div>
          </div>
        </div>
      </div>
    );
  };

  const renderPolicyChange = (p: TargetPolicyChange) => {
    const picked = pickOf(p.key);
    const pill = originPillFor(originOf(p.key), 'modified');
    return (
      <div key={p.key} className="collab-merge-item">
        <div className="collab-merge-item-head">
          <Space size={6} wrap>
            <StatusPill tone="violet">表策略</StatusPill>
            <span style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
              {p.label}
            </span>
            <StatusPill tone={pill.tone}>{pill.label}</StatusPill>
          </Space>
          {renderSideToggle(p.key)}
        </div>
        <div className="collab-merge-columns">
          <div
            className={`collab-merge-side${picked === 'server' ? ' is-picked-server' : ''}`}
            onClick={() => setPick(p.key, 'server')}
          >
            <div className="collab-merge-side-label">
              <span>
                同事最新 (<span className="mono">v{conflict?.latestVersion}</span>)
              </span>
              {picked === 'server' && <Check size={12} strokeWidth={2.4} color="var(--status-blue)" />}
            </div>
            <div className="collab-merge-value">
              {renderTokenInline(p.tokenDiff, 'left', p.leftText)}
            </div>
          </div>
          <div
            className={`collab-merge-side${picked === 'mine' ? ' is-picked-mine' : ''}`}
            onClick={() => setPick(p.key, 'mine')}
          >
            <div className="collab-merge-side-label">
              <span>我的本地改动</span>
              {picked === 'mine' && <Check size={12} strokeWidth={2.4} color="var(--brand-primary)" />}
            </div>
            <div className="collab-merge-value">
              {renderTokenInline(p.tokenDiff, 'right', p.rightText)}
            </div>
          </div>
        </div>
      </div>
    );
  };

  const renderFieldChange = (f: FieldSemanticDiff) => {
    const picked = pickOf(f.key);
    const pill = originPillFor(originOf(f.key), f.status === 'unchanged' ? 'modified' : f.status);
    const includeConfirmed =
      f.status === 'modified' && f.attrChanges.some((a) => a.attr === '审阅状态');
    const serverShort = formatFieldShort(f.leftSpec, { includeConfirmedStatus: includeConfirmed });
    const mineShort = formatFieldShort(f.rightSpec, { includeConfirmedStatus: includeConfirmed });

    return (
      <div key={f.key} className="collab-merge-item">
        <div className="collab-merge-item-head">
          <Space size={6} wrap>
            <span className="code-inline" style={{ fontWeight: 600 }}>
              {f.targetCol}
            </span>
            <StatusPill tone={pill.tone}>{pill.label}</StatusPill>
            {f.attrChanges.length > 0 && (
              <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                变更项：{f.attrChanges.map((a) => a.attr).join('、')}
              </span>
            )}
          </Space>
          {renderSideToggle(f.key)}
        </div>
        <div className="collab-merge-columns">
          <div
            className={`collab-merge-side${picked === 'server' ? ' is-picked-server' : ''}`}
            onClick={() => setPick(f.key, 'server')}
          >
            <div className="collab-merge-side-label">
              <span>
                同事最新 (<span className="mono">v{conflict?.latestVersion}</span>)
              </span>
              {picked === 'server' && <Check size={12} strokeWidth={2.4} color="var(--status-blue)" />}
            </div>
            <div className="collab-merge-value mono">
              {f.exprTokenDiff ? (
                <div>
                  <div style={{ marginBottom: 3, color: 'var(--text-muted)' }}>{serverShort}</div>
                  <div>{renderTokenInline(f.exprTokenDiff, 'left', f.leftSpec?.expr || '')}</div>
                </div>
              ) : (
                serverShort
              )}
            </div>
          </div>
          <div
            className={`collab-merge-side${picked === 'mine' ? ' is-picked-mine' : ''}`}
            onClick={() => setPick(f.key, 'mine')}
          >
            <div className="collab-merge-side-label">
              <span>我的本地改动</span>
              {picked === 'mine' && <Check size={12} strokeWidth={2.4} color="var(--brand-primary)" />}
            </div>
            <div className="collab-merge-value mono">
              {f.exprTokenDiff ? (
                <div>
                  <div style={{ marginBottom: 3, color: 'var(--text-muted)' }}>{mineShort}</div>
                  <div>{renderTokenInline(f.exprTokenDiff, 'right', f.rightSpec?.expr || '')}</div>
                </div>
              ) : (
                mineShort
              )}
            </div>
          </div>
        </div>
      </div>
    );
  };

  const renderTargetGroup = (tg: TargetGroupSemanticDiff) => {
    if (tg.status === 'unchanged') return null;

    if (tg.status === 'added' || tg.status === 'removed') {
      const picked = pickOf(tg.key);
      const pill = originPillFor(originOf(tg.key), tg.status);
      return (
        <div key={tg.key} className="collab-merge-section">
          <div className="collab-merge-section-head">
            <Space size={6}>
              <Table2 size={14} strokeWidth={1.9} color="var(--brand-primary)" />
              <span className="mono">{tg.displayName}</span>
              <StatusPill tone={pill.tone}>{pill.label}</StatusPill>
            </Space>
            {renderSideToggle(tg.key)}
          </div>
          <div className="collab-merge-item">
            <div className="collab-merge-columns">
              <div
                className={`collab-merge-side${picked === 'server' ? ' is-picked-server' : ''}`}
                onClick={() => setPick(tg.key, 'server')}
              >
                <div className="collab-merge-side-label">
                  <span>
                    同事最新 (<span className="mono">v{conflict?.latestVersion}</span>)
                  </span>
                  {picked === 'server' && <Check size={12} strokeWidth={2.4} color="var(--status-blue)" />}
                </div>
                <div className="collab-merge-value">
                  {tg.leftTarget ? (
                    <>
                      包含该目标表（<span className="mono">{tg.leftTarget.fieldMappings?.length || 0}</span> 条字段映射）
                    </>
                  ) : (
                    '不包含该目标表'
                  )}
                </div>
              </div>
              <div
                className={`collab-merge-side${picked === 'mine' ? ' is-picked-mine' : ''}`}
                onClick={() => setPick(tg.key, 'mine')}
              >
                <div className="collab-merge-side-label">
                  <span>我的本地改动</span>
                  {picked === 'mine' && <Check size={12} strokeWidth={2.4} color="var(--brand-primary)" />}
                </div>
                <div className="collab-merge-value">
                  {tg.rightTarget ? (
                    <>
                      包含该目标表（<span className="mono">{tg.rightTarget.fieldMappings?.length || 0}</span> 条字段映射）
                    </>
                  ) : (
                    '已移除该目标表'
                  )}
                </div>
              </div>
            </div>
          </div>
        </div>
      );
    }

    const changedFields = tg.fieldDiffs.filter((f) => f.status !== 'unchanged');
    if (tg.policyChanges.length === 0 && changedFields.length === 0) return null;

    return (
      <div key={tg.key} className="collab-merge-section">
        <div className="collab-merge-section-head">
          <Space size={6}>
            <Table2 size={14} strokeWidth={1.9} color="var(--brand-primary)" />
            <span>目标表</span>
            <span className="mono">{tg.displayName}</span>
          </Space>
          <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
            {tg.policyChanges.length + changedFields.length} 处差异
          </span>
        </div>
        {tg.policyChanges.map(renderPolicyChange)}
        {changedFields.map(renderFieldChange)}
      </div>
    );
  };

  return (
    <Modal
      open={open}
      onCancel={onCancel}
      width="min(940px, 94vw)"
      destroyOnClose
      title={
        <Space size={8}>
          <GitMerge size={17} strokeWidth={2} color="var(--brand-primary)" />
          <span>语义级防覆盖冲突合并</span>
          {conflict && (
            <StatusPill tone="amber" mono>
              v{conflict.expectedVersion} → v{conflict.latestVersion}
            </StatusPill>
          )}
        </Space>
      }
      footer={
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12, flexWrap: 'wrap' }}>
          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
            合并后将基于最新版本 <span className="mono">v{conflict?.latestVersion ?? '?'}</span> 保存为{' '}
            <span className="mono">v{(conflict?.latestVersion ?? 0) + 1}</span>，不会静默覆盖同事改动
          </span>
          <Space size={8}>
            <Button onClick={onCancel} disabled={merging}>
              暂不保存
            </Button>
            <Button
              type="primary"
              loading={merging}
              disabled={!serverLatestDsl || !localDsl}
              icon={<GitMerge size={14} strokeWidth={2} />}
              onClick={handleConfirm}
            >
              合并并保存为 <span className="mono">v{(conflict?.latestVersion ?? 0) + 1}</span>
            </Button>
          </Space>
        </div>
      }
    >
      {conflict && (
        <div className="collab-merge-summary-bar">
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 'var(--fs-xs)', color: 'var(--status-amber-text)' }}>
            <AlertTriangle size={15} strokeWidth={2.1} style={{ flexShrink: 0 }} />
            <span>
              <strong>{conflict.updatedByName || '其他同事'}</strong>
              {conflict.updatedByIp ? <span className="mono"> ({conflict.updatedByIp})</span> : null}{' '}
              {conflict.updatedAt ? (
                <>
                  于 <span className="mono">{conflict.updatedAt}</span>{' '}
                </>
              ) : null}
              已将任务更新至 <strong className="mono">v{conflict.latestVersion}</strong>（你当前基于{' '}
              <strong className="mono">v{conflict.expectedVersion}</strong> 编辑）。系统已按三方基线自动保留同事修改与我方独立修改，请复核确认。
            </span>
          </div>
        </div>
      )}

      {!serverLatestDsl || !diffResult ? (
        <Alert
          type="error"
          showIcon
          message="无法解析服务端最新版本 DSL，请先刷新页面重新加载后再编辑。"
        />
      ) : allItemKeys.length === 0 ? (
        <Alert
          type="success"
          showIcon
          message={
            <>
              双方配置在语义层面完全一致（最新为 <span className="mono">v{conflict?.latestVersion}</span>），点击下方按钮即可直接保存同步。
            </>
          }
        />
      ) : (
        <>
          <div className="collab-merge-toolbar">
            <Space size={8} wrap>
              <StatusPill tone="neutral" mono>
                共 {counts.total} 项差异
              </StatusPill>
              <StatusPill tone="blue" mono>
                采纳同事 {counts.server}
              </StatusPill>
              <StatusPill tone="violet" mono>
                保留我的 {counts.mine}
              </StatusPill>
            </Space>
            <Space size={6}>
              <Button size="small" onClick={() => setAllPicks('server')}>
                全部采纳同事的
              </Button>
              <Button size="small" onClick={() => setAllPicks('mine')}>
                全部保留我的
              </Button>
            </Space>
          </div>

          <div className="collab-merge-list">
            {diffResult.globalChanges.length > 0 && (
              <div className="collab-merge-section">
                <div className="collab-merge-section-head">
                  <Space size={6}>
                    <Layers size={14} strokeWidth={1.9} color="var(--brand-primary)" />
                    <span>来源与全局策略配置</span>
                  </Space>
                  <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                    {diffResult.globalChanges.length} 处差异
                  </span>
                </div>
                {diffResult.globalChanges.map(renderGlobalChange)}
              </div>
            )}

            {diffResult.targetGroups.map(renderTargetGroup)}
          </div>
        </>
      )}
    </Modal>
  );
};

export default CollabConflictMergeModal;
