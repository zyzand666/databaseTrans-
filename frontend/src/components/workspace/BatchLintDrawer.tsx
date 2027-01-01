import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Button, Drawer, Empty, Segmented, Space, Spin, Table, message } from 'antd';
import { ExternalLink, ShieldCheck } from 'lucide-react';
import { api } from '../../api/client';
import type { BatchLintJobItem, BatchLintResult } from '../../types/migrator';
import { KpiCard, StatusPill } from '../ui/GeistUI';

export interface BatchLintDrawerProps {
  open: boolean;
  projectId: string;
  targetJobIds?: string[];
  runNonce: number;
  onClose: () => void;
  onOpenEditor: (jobId: string) => void;
}

export default function BatchLintDrawer({
  open,
  projectId,
  targetJobIds,
  runNonce,
  onClose,
  onOpenEditor,
}: BatchLintDrawerProps) {
  const [loading, setLoading] = useState(false);
  const [result, setResult] = useState<BatchLintResult | null>(null);
  const [filter, setFilter] = useState<'ALL' | 'ERROR' | 'WARN' | 'PASS'>('ALL');
  const reqSeqRef = useRef(0);

  useEffect(() => {
    if (!open || !projectId) return;
    const reqSeq = ++reqSeqRef.current;
    setLoading(true);
    setFilter('ALL');
    setResult(null);
    api
      .batchLintJobs(projectId, targetJobIds && targetJobIds.length > 0 ? targetJobIds : undefined)
      .then((res) => {
        if (reqSeq !== reqSeqRef.current) return;
        setResult(res);
      })
      .catch((e: unknown) => {
        if (reqSeq !== reqSeqRef.current) return;
        message.error(e instanceof Error ? e.message : '批量体检失败');
      })
      .finally(() => {
        if (reqSeq === reqSeqRef.current) {
          setLoading(false);
        }
      });
  }, [open, projectId, targetJobIds, runNonce]);

  const filteredItems = useMemo<BatchLintJobItem[]>(() => {
    const items = result?.results || [];
    if (filter === 'ERROR') return items.filter((x) => x.errorCount > 0 || !x.passed);
    if (filter === 'WARN') return items.filter((x) => x.warningCount > 0);
    if (filter === 'PASS') return items.filter((x) => x.passed && x.errorCount === 0);
    return items;
  }, [result, filter]);

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width="min(900px, 94vw)"
      destroyOnHidden
      title={
        <Space size={8} wrap>
          <ShieldCheck size={16} strokeWidth={1.8} />
          <span>映射任务批量体检报告 (Lint)</span>
          {result && (
            <StatusPill tone={result.errorJobs > 0 ? 'red' : 'green'} mono>
              {result.passedJobs}/{result.totalJobs} 通过
            </StatusPill>
          )}
        </Space>
      }
    >
      {loading ? (
        <div
          style={{
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            gap: 12,
            padding: 72,
          }}
        >
          <Spin size="large" />
          <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
            正在并行校验所选任务的字段类型、非空必填、字典引用与跨任务依赖...
          </span>
        </div>
      ) : !result ? (
        <Empty description="暂无体检结果" />
      ) : (
        <Space direction="vertical" style={{ width: '100%' }} size={14}>
          <div className="geist-kpi-grid is-compact">
            <KpiCard label="已体检任务数" value={result.totalJobs} dotTone="neutral" />
            <KpiCard label="体检通过" value={result.passedJobs} dotTone="green" valueTone="green" />
            <KpiCard
              label="含阻断错误"
              value={result.errorJobs}
              dotTone={result.errorJobs > 0 ? 'red' : 'green'}
              valueTone={result.errorJobs > 0 ? 'red' : 'green'}
            />
            <KpiCard
              label="含风险警告"
              value={result.warningJobs}
              dotTone={result.warningJobs > 0 ? 'amber' : 'neutral'}
              valueTone={result.warningJobs > 0 ? 'amber' : 'default'}
            />
          </div>

          <Segmented
            size="small"
            value={filter}
            onChange={(v) => setFilter(v as 'ALL' | 'ERROR' | 'WARN' | 'PASS')}
            options={[
              { value: 'ALL', label: `全部 (${result.totalJobs})` },
              { value: 'ERROR', label: `阻断错误 (${result.errorJobs})` },
              { value: 'WARN', label: `含警告 (${result.warningJobs})` },
              { value: 'PASS', label: `已通过 (${result.passedJobs})` },
            ]}
          />

          <Table<BatchLintJobItem>
            size="small"
            rowKey="jobId"
            dataSource={filteredItems}
            pagination={{ pageSize: 15, showTotal: (t) => `共 ${t} 个任务` }}
            scroll={{ x: 'max-content' }}
            expandable={{
              rowExpandable: (item) => (item.issues || []).length > 0,
              defaultExpandAllRows: filteredItems.length <= 10,
              expandedRowRender: (item) => (
                <Space direction="vertical" style={{ width: '100%' }} size={6}>
                  {(item.issues || []).map((iss, idx) => (
                    <div
                      key={`${item.jobId}-${iss.code}-${idx}`}
                      style={{
                        display: 'flex',
                        alignItems: 'flex-start',
                        gap: 8,
                        padding: '6px 10px',
                        borderRadius: 6,
                        background:
                          iss.severity === 'ERROR'
                            ? 'var(--status-red-soft)'
                            : 'var(--status-amber-soft)',
                        border: `1px solid ${
                          iss.severity === 'ERROR'
                            ? 'var(--status-red-border)'
                            : 'var(--status-amber-border)'
                        }`,
                        fontSize: 'var(--fs-xs)',
                      }}
                    >
                      <StatusPill tone={iss.severity === 'ERROR' ? 'red' : 'amber'} mono>
                        {iss.severity}
                      </StatusPill>
                      <div style={{ flex: 1, minWidth: 0 }}>
                        <div style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                          {iss.targetTable ? (
                            <span className="mono" style={{ marginRight: 6 }}>
                              {iss.targetTable}
                              {iss.targetCol ? `.${iss.targetCol}` : ''}
                            </span>
                          ) : null}
                          {iss.message}
                        </div>
                        {iss.suggestion && (
                          <div style={{ color: 'var(--text-muted)', marginTop: 2 }}>
                            建议：{iss.suggestion}
                          </div>
                        )}
                      </div>
                    </div>
                  ))}
                </Space>
              ),
            }}
            columns={[
              {
                title: '映射任务',
                dataIndex: 'jobName',
                render: (v: string, item: BatchLintJobItem) => (
                  <div>
                    <div style={{ fontWeight: 600, color: 'var(--text-primary)' }}>{v}</div>
                    <div
                      className="mono"
                      style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}
                    >
                      {item.jobCode}
                    </div>
                  </div>
                ),
              },
              {
                title: '体检结论',
                width: 196,
                render: (_: unknown, item: BatchLintJobItem) => (
                  <Space size={6} wrap>
                    {item.passed && item.errorCount === 0 ? (
                      <StatusPill tone="green" dot>
                        通过
                      </StatusPill>
                    ) : (
                      <StatusPill tone="red" dot mono>
                        {item.errorCount} 错误
                      </StatusPill>
                    )}
                    {item.warningCount > 0 && (
                      <StatusPill tone="amber" mono>
                        {item.warningCount} 警告
                      </StatusPill>
                    )}
                  </Space>
                ),
              },
              {
                title: '操作',
                width: 130,
                fixed: 'right',
                align: 'right',
                render: (_: unknown, item: BatchLintJobItem) => (
                  <Button
                    size="small"
                    type={!item.passed || item.errorCount > 0 ? 'primary' : 'default'}
                    danger={!item.passed || item.errorCount > 0}
                    icon={<ExternalLink size={12} strokeWidth={1.8} />}
                    onClick={() => {
                      onClose();
                      onOpenEditor(item.jobId);
                    }}
                  >
                    去编辑器修复
                  </Button>
                ),
              },
            ]}
          />
        </Space>
      )}
    </Drawer>
  );
}
