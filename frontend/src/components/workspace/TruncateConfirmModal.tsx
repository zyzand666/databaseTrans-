import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Input, Modal, Space, type InputRef } from 'antd';
import { AlertTriangle, Database } from 'lucide-react';
import type { MappingJobDsl, MigMappingJob } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';

export interface TruncateTargetHit {
  jobName: string;
  tableName: string;
}

export function collectTruncateTargets(jobs: MigMappingJob[]): TruncateTargetHit[] {
  const hits: TruncateTargetHit[] = [];
  for (const job of jobs) {
    if (job.enabled !== 1 || !job.dslJson) continue;
    try {
      const dsl: MappingJobDsl = JSON.parse(job.dslJson);
      for (const t of dsl.targets || []) {
        if (t.writeStrategy?.preCleanMode === 'TRUNCATE' && t.table) {
          hits.push({ jobName: job.jobName, tableName: t.table });
        }
      }
    } catch {
      // ignore invalid JSON
    }
  }
  return hits;
}

interface Props {
  open: boolean;
  hits: TruncateTargetHit[];
  loading?: boolean;
  projectName?: string;
  targetDsName?: string;
  targetSchema?: string;
  onCancel: () => void;
  onConfirm: () => void;
}

interface GroupedTruncateTarget {
  key: string;
  tableName: string;
  jobNames: string[];
}

export default function TruncateConfirmModal({
  open,
  hits,
  loading,
  projectName,
  targetDsName,
  targetSchema,
  onCancel,
  onConfirm,
}: Props) {
  const [confirmText, setConfirmText] = useState('');
  const inputRef = useRef<InputRef>(null);

  useEffect(() => {
    if (open) {
      setConfirmText('');
    }
  }, [open]);

  const groupedHits = useMemo<GroupedTruncateTarget[]>(() => {
    const map = new Map<string, GroupedTruncateTarget>();
    for (const h of hits) {
      const key = h.tableName.trim().toLowerCase();
      if (!key) continue;
      const existing = map.get(key);
      if (existing) {
        existing.jobNames.push(h.jobName);
      } else {
        map.set(key, {
          key,
          tableName: h.tableName.trim(),
          jobNames: [h.jobName],
        });
      }
    }
    return Array.from(map.values());
  }, [hits]);

  const conflictingTargets = useMemo(
    () => groupedHits.filter((g) => g.jobNames.length > 1),
    [groupedHits]
  );

  const normalizedInput = confirmText.trim().toUpperCase();
  const confirmed = normalizedInput === 'TRUNCATE';
  const inputMismatch = normalizedInput.length > 0 && !'TRUNCATE'.startsWith(normalizedInput);
  const hasEnvContext = !!(projectName || targetDsName || targetSchema);
  const schemaPrefix = targetSchema?.trim() ? `${targetSchema.trim()}.` : '';

  return (
    <Modal
      title={
        <Space size={8} style={{ color: 'var(--status-red-text)' }}>
          <AlertTriangle size={17} strokeWidth={2} />
          <span>高危操作二次确认：本次执行将清空目标表数据</span>
        </Space>
      }
      open={open}
      afterOpenChange={(opened) => {
        if (opened) {
          inputRef.current?.focus();
        }
      }}
      onCancel={() => {
        if (!loading) onCancel();
      }}
      maskClosable={false}
      closable={!loading}
      keyboard={!loading}
      centered
      width="min(600px, 94vw)"
      footer={
        <Space size={8}>
          <Button disabled={loading} onClick={onCancel}>
            取消执行
          </Button>
          <Button
            danger
            type="primary"
            disabled={!confirmed}
            loading={loading}
            onClick={onConfirm}
          >
            确认清空并立即启动迁移
          </Button>
        </Space>
      }
    >
      <Space direction="vertical" style={{ width: '100%' }} size={12}>
        {hasEnvContext && (
          <div
            style={{
              display: 'flex',
              flexWrap: 'wrap',
              alignItems: 'center',
              gap: '6px 14px',
              padding: '9px 12px',
              borderRadius: 8,
              background: 'var(--status-red-soft)',
              border: '1px solid var(--status-red-border)',
              fontSize: 'var(--fs-xs)',
            }}
          >
            <span
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: 5,
                fontWeight: 650,
                color: 'var(--status-red-text)',
              }}
            >
              <Database size={13} strokeWidth={2} />
              目标环境核对
            </span>
            {projectName && (
              <span style={{ color: 'var(--text-secondary)' }}>
                迁移批次：<strong style={{ color: 'var(--text-primary)' }}>{projectName}</strong>
              </span>
            )}
            {targetDsName && (
              <span style={{ color: 'var(--text-secondary)' }}>
                目标库：<strong style={{ color: 'var(--text-primary)' }}>{targetDsName}</strong>
              </span>
            )}
            {targetSchema && (
              <span style={{ color: 'var(--text-secondary)' }}>
                目标 Schema：<span className="code-inline">{targetSchema}</span>
              </span>
            )}
          </div>
        )}

        <Alert
          type="error"
          showIcon
          message={`即将对以下 ${groupedHits.length} 张目标表执行 TRUNCATE TABLE（不可回滚），请核对目标环境确认无误！`}
        />

        {conflictingTargets.length > 0 && (
          <Alert
            type="warning"
            showIcon
            message={`并发清表冲突预警：有 ${conflictingTargets.length} 张目标表同时被多个任务配置了 TRUNCATE，后执行的任务可能会清空先写入的数据！`}
            description={
              <Space size={6} wrap style={{ marginTop: 4 }}>
                {conflictingTargets.map((c) => (
                  <StatusPill key={c.key} tone="amber" mono>
                    {schemaPrefix}
                    {c.tableName}（{c.jobNames.length} 个任务）
                  </StatusPill>
                ))}
              </Space>
            }
          />
        )}

        <div
          style={{
            maxHeight: 200,
            overflowY: 'auto',
            border: '1px solid var(--border-default)',
            borderRadius: 8,
            padding: '10px 12px',
            background: 'var(--bg-canvas)',
          }}
        >
          <Space direction="vertical" size={8} style={{ width: '100%' }}>
            {groupedHits.map((g) => {
              const joinedJobs = g.jobNames.join('、');
              const isMulti = g.jobNames.length > 1;
              return (
                <div
                  key={g.key}
                  style={{
                    display: 'flex',
                    justifyContent: 'space-between',
                    alignItems: 'center',
                    gap: 10,
                    minWidth: 0,
                  }}
                >
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      gap: 6,
                      minWidth: 0,
                      flex: 1,
                    }}
                  >
                    <span
                      title={joinedJobs}
                      style={{
                        fontSize: 'var(--fs-sm)',
                        fontWeight: 500,
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                        minWidth: 0,
                      }}
                    >
                      {joinedJobs}
                    </span>
                    {isMulti && (
                      <StatusPill tone="amber" mono style={{ flexShrink: 0 }}>
                        ×{g.jobNames.length} 冲突
                      </StatusPill>
                    )}
                  </div>
                  <StatusPill tone="red" mono style={{ flexShrink: 0 }}>
                    TRUNCATE {schemaPrefix}
                    {g.tableName}
                  </StatusPill>
                </div>
              );
            })}
          </Space>
        </div>

        <div>
          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', marginBottom: 6 }}>
            为防止生产误操作，请在下方输入 <span className="code-inline">TRUNCATE</span> 以解锁启动按钮（操作将按当前内网 IP 记入审计日志）：
          </div>
          <Input
            ref={inputRef}
            className="mono"
            status={inputMismatch ? 'error' : undefined}
            placeholder="请输入 TRUNCATE"
            value={confirmText}
            disabled={loading}
            onChange={(e) => setConfirmText(e.target.value)}
            onPressEnter={() => {
              if (confirmed && !loading) {
                onConfirm();
              }
            }}
          />
          <div
            style={{
              marginTop: 5,
              fontSize: 'var(--fs-xs)',
              color: confirmed
                ? 'var(--status-green-text)'
                : inputMismatch
                  ? 'var(--status-red-text)'
                  : 'var(--text-muted)',
              fontWeight: confirmed || inputMismatch ? 550 : 400,
            }}
          >
            {confirmed
              ? '✓ 确认口令校验通过，点击下方红色按钮即可启动迁移'
              : inputMismatch
                ? '✕ 输入不匹配，请准确输入 TRUNCATE'
                : normalizedInput.length > 0
                  ? `已匹配 ${normalizedInput.length} / 8 个字符...`
                  : '等待输入确认口令 TRUNCATE'}
          </div>
        </div>
      </Space>
    </Modal>
  );
}
