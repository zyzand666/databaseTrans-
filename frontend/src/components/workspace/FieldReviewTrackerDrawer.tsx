import React, { useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Button,
  Drawer,
  Empty,
  Input,
  Popover,
  Segmented,
  Select,
  Space,
  Table,
  Tooltip,
  message,
} from 'antd';
import {
  Check,
  CheckCircle2,
  Copy,
  Download,
  ExternalLink,
  Flag,
  MessageSquareText,
  Pencil,
  RefreshCw,
  Search,
  Sparkles,
  X,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  FieldReviewResolveItemReq,
  FieldReviewStatus,
  ProjectFieldReviewItem,
  ProjectFieldReviewResponse,
} from '../../types/migrator';
import { copyTextToClipboard } from '../../utils/clipboard';
import { sanitizeDownloadFileName } from '../../utils/jobPortability';
import { KpiCard, StatusPill, type PillTone } from '../ui/GeistUI';

export interface FieldReviewTrackerDrawerProps {
  open: boolean;
  projectId: string;
  projectName?: string;
  initialJobFilter?: string | null;
  onClose: () => void;
  onChanged?: () => void;
}

type ReviewFilterTab = 'ALL' | 'PENDING' | 'AI_DRAFT' | 'REMARKED';

const QUICK_REMARK_PHRASES = [
  '待业务确认口径',
  '待核对字典码值',
  '疑似废弃字段',
  '临时兜底方案',
];

const MODE_BADGE: Record<string, { label: string; tone: PillTone }> = {
  DIRECT: { label: '直连', tone: 'green' },
  TRANSFORM: { label: '清洗', tone: 'blue' },
  DICT: { label: '字典', tone: 'blue' },
  EXPR: { label: '表达式', tone: 'violet' },
  CONST: { label: '常量', tone: 'neutral' },
};

const REVIEW_STATUS_LABEL: Record<FieldReviewStatus, string> = {
  PENDING: '待确认',
  AI_DRAFT: 'AI待核',
  CONFIRMED: '已确认',
};

function getItemKey(item: ProjectFieldReviewItem): string {
  return `${item.jobId}::${item.targetIdx}::${item.rowIdx}::${item.targetCol}`;
}

function formatDateTime(v?: string): string {
  if (!v) return '-';
  return v.replace('T', ' ').slice(0, 19);
}

function escapeMarkdownCell(val: string | undefined | null): string {
  if (!val) return '-';
  return val
    .replace(/\|/g, '\\|')
    .replace(/\r?\n/g, '<br/>')
    .trim() || '-';
}

interface InlineRemarkPopoverProps {
  item: ProjectFieldReviewItem;
  saving: boolean;
  onSave: (
    item: ProjectFieldReviewItem,
    nextStatus: FieldReviewStatus,
    nextRemark: string
  ) => Promise<void>;
}

function InlineRemarkPopover({ item, saving, onSave }: InlineRemarkPopoverProps) {
  const [open, setOpen] = useState(false);
  const [draftStatus, setDraftStatus] = useState<FieldReviewStatus>(item.reviewStatus || 'CONFIRMED');
  const [draftRemark, setDraftRemark] = useState(item.remark || '');

  const handleOpenChange = (nextOpen: boolean) => {
    if (nextOpen) {
      setDraftStatus(item.reviewStatus || 'CONFIRMED');
      setDraftRemark(item.remark || '');
    }
    setOpen(nextOpen);
  };

  const handleAppendPhrase = (phrase: string) => {
    setDraftRemark((prev) => {
      const trimmed = prev.trim();
      if (!trimmed) return phrase;
      if (trimmed.includes(phrase)) return prev;
      const joined = `${trimmed}；${phrase}`;
      return joined.length <= 500 ? joined : trimmed;
    });
  };

  const handleSubmit = async (overrideStatus?: FieldReviewStatus) => {
    const statusToSave = overrideStatus ?? draftStatus;
    try {
      await onSave(item, statusToSave, draftRemark.trim());
      setOpen(false);
    } catch {
      // error toast handled by caller
    }
  };

  return (
    <Popover
      open={open}
      onOpenChange={handleOpenChange}
      trigger="click"
      placement="left"
      destroyOnHidden
      title={
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
          <span className="mono" style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>
            {item.targetTable}.{item.targetCol}
          </span>
          {item.remarkUpdatedAt && (
            <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', fontWeight: 400 }}>
              {formatDateTime(item.remarkUpdatedAt)}
            </span>
          )}
        </div>
      }
      content={
        <div
          style={{ width: 340, display: 'flex', flexDirection: 'column', gap: 10 }}
          onKeyDown={(e) => {
            if (e.key === 'Escape') {
              setOpen(false);
            }
          }}
        >
          <div>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 5 }}>
              审阅状态
            </div>
            <Segmented
              block
              size="small"
              value={draftStatus}
              onChange={(val) => setDraftStatus(val as FieldReviewStatus)}
              options={[
                { value: 'PENDING', label: '待确认' },
                { value: 'AI_DRAFT', label: 'AI待核' },
                { value: 'CONFIRMED', label: '已确认' },
              ]}
            />
          </div>

          <div>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 5 }}>
              字段批注 / 疑点说明
            </div>
            <Input.TextArea
              rows={3}
              maxLength={500}
              showCount
              value={draftRemark}
              disabled={saving}
              placeholder="记录映射疑点、业务口径或临时兜底说明（Ctrl+Enter 快速保存）..."
              onChange={(e) => setDraftRemark(e.target.value)}
              onKeyDown={(e) => {
                if ((e.ctrlKey || e.metaKey) && e.key === 'Enter' && !saving) {
                  e.preventDefault();
                  void handleSubmit();
                }
              }}
            />
          </div>

          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 5 }}>
            {QUICK_REMARK_PHRASES.map((phrase) => (
              <button
                key={phrase}
                type="button"
                disabled={saving}
                onClick={() => handleAppendPhrase(phrase)}
                style={{
                  border: '1px solid var(--border-default)',
                  background: 'var(--bg-subtle)',
                  color: 'var(--text-secondary)',
                  borderRadius: 999,
                  padding: '2px 8px',
                  fontSize: 'var(--fs-2xs)',
                  cursor: 'pointer',
                }}
              >
                + {phrase}
              </button>
            ))}
          </div>

          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              gap: 8,
              paddingTop: 6,
              borderTop: '1px solid var(--border-muted)',
            }}
          >
            <Button
              size="small"
              type="text"
              disabled={saving || !draftRemark}
              onClick={() => setDraftRemark('')}
              style={{ color: 'var(--text-muted)', paddingInline: 4 }}
            >
              清空备注
            </Button>
            <Space size={6}>
              <Button size="small" disabled={saving} onClick={() => setOpen(false)}>
                取消
              </Button>
              {draftStatus !== 'CONFIRMED' && (
                <Button
                  size="small"
                  loading={saving}
                  onClick={() => void handleSubmit('CONFIRMED')}
                >
                  保存并确认
                </Button>
              )}
              <Button
                size="small"
                type="primary"
                loading={saving}
                onClick={() => void handleSubmit()}
              >
                保存
              </Button>
            </Space>
          </div>
        </div>
      }
    >
      <Tooltip title="编辑审阅状态与批注">
        <Button size="small" icon={<Pencil size={12} strokeWidth={1.8} />}>
          批注
        </Button>
      </Tooltip>
    </Popover>
  );
}

export default function FieldReviewTrackerDrawer({
  open,
  projectId,
  projectName,
  initialJobFilter,
  onClose,
  onChanged,
}: FieldReviewTrackerDrawerProps) {
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);
  const [data, setData] = useState<ProjectFieldReviewResponse | null>(null);

  const [filterTab, setFilterTab] = useState<ReviewFilterTab>('ALL');
  const [keyword, setKeyword] = useState('');
  const [jobFilter, setJobFilter] = useState<string | undefined>(undefined);
  const [selectedKeys, setSelectedKeys] = useState<string[]>([]);

  const [resolvingKey, setResolvingKey] = useState<string | null>(null);
  const [batchResolving, setBatchResolving] = useState(false);
  const [exportingExcel, setExportingExcel] = useState(false);

  const reqSeqRef = useRef(0);
  const deferredKeyword = useDeferredValue(keyword);

  const loadReviews = useCallback(
    async (silent = false) => {
      const seq = ++reqSeqRef.current;
      if (!silent) setLoading(true);
      try {
        const res = await api.listProjectFieldReviews(projectId, 'all');
        if (seq !== reqSeqRef.current) return;
        setData(res);
        // Prune selected keys that are no longer pending/ai_draft
        const selectableSet = new Set(
          (res.items || [])
            .filter((it) => it.reviewStatus === 'PENDING' || it.reviewStatus === 'AI_DRAFT')
            .map(getItemKey)
        );
        setSelectedKeys((prev) => prev.filter((k) => selectableSet.has(k)));
      } catch (e: unknown) {
        if (seq !== reqSeqRef.current) return;
        message.error(e instanceof Error ? e.message : '加载待确认与批注清单失败');
      } finally {
        if (seq === reqSeqRef.current && !silent) {
          setLoading(false);
        }
      }
    },
    [projectId]
  );

  useEffect(() => {
    if (!open) return;
    setFilterTab('ALL');
    setKeyword('');
    setJobFilter(initialJobFilter || undefined);
    setSelectedKeys([]);
    void loadReviews(false);
  }, [open, projectId, initialJobFilter, loadReviews]);

  const allItems = useMemo(() => data?.items || [], [data]);

  const jobOptions = useMemo(() => {
    const map = new Map<string, { value: string; label: string; code: string; pendingCnt: number; totalCnt: number }>();
    for (const it of allItems) {
      const existing = map.get(it.jobId);
      const isPending = it.reviewStatus === 'PENDING' || it.reviewStatus === 'AI_DRAFT';
      if (existing) {
        existing.totalCnt += 1;
        if (isPending) existing.pendingCnt += 1;
      } else {
        map.set(it.jobId, {
          value: it.jobId,
          code: it.jobCode,
          label: `${it.jobName} (${it.jobCode})`,
          pendingCnt: isPending ? 1 : 0,
          totalCnt: 1,
        });
      }
    }
    return Array.from(map.values()).map((j) => ({
      value: j.value,
      label: j.pendingCnt > 0 ? `${j.label} · ${j.pendingCnt}待确认` : `${j.label} · ${j.totalCnt}批注`,
    }));
  }, [allItems]);

  const jobScopedItems = useMemo(() => {
    if (!jobFilter) return allItems;
    return allItems.filter((it) => it.jobId === jobFilter || it.jobCode === jobFilter);
  }, [allItems, jobFilter]);

  const tabCounts = useMemo(() => {
    let pending = 0;
    let aiDraft = 0;
    let remarked = 0;
    for (const it of jobScopedItems) {
      if (it.reviewStatus === 'PENDING') pending += 1;
      if (it.reviewStatus === 'AI_DRAFT') aiDraft += 1;
      if (it.remark && it.remark.trim().length > 0) remarked += 1;
    }
    return {
      all: jobScopedItems.length,
      pending,
      aiDraft,
      remarked,
    };
  }, [jobScopedItems]);

  const filteredItems = useMemo(() => {
    const kw = deferredKeyword.trim().toLowerCase();
    return jobScopedItems.filter((it) => {
      if (filterTab === 'PENDING' && it.reviewStatus !== 'PENDING') return false;
      if (filterTab === 'AI_DRAFT' && it.reviewStatus !== 'AI_DRAFT') return false;
      if (filterTab === 'REMARKED' && !(it.remark && it.remark.trim().length > 0)) return false;
      if (!kw) return true;
      return (
        (it.jobName || '').toLowerCase().includes(kw) ||
        (it.jobCode || '').toLowerCase().includes(kw) ||
        (it.targetTable || '').toLowerCase().includes(kw) ||
        (it.targetCol || '').toLowerCase().includes(kw) ||
        `${it.targetTable}.${it.targetCol}`.toLowerCase().includes(kw) ||
        (it.sourceSummary || '').toLowerCase().includes(kw) ||
        (it.mode || '').toLowerCase().includes(kw) ||
        (it.remark || '').toLowerCase().includes(kw)
      );
    });
  }, [jobScopedItems, filterTab, deferredKeyword]);

  const handleLocateEditor = (item: ProjectFieldReviewItem) => {
    onClose();
    navigate(
      `/projects/${projectId}/jobs/${item.jobId}/editor?targetIdx=${item.targetIdx}&targetCol=${encodeURIComponent(item.targetCol)}`
    );
  };

  const handleQuickConfirm = async (item: ProjectFieldReviewItem) => {
    const key = getItemKey(item);
    setResolvingKey(key);
    try {
      const req: FieldReviewResolveItemReq = {
        targetIdx: item.targetIdx,
        targetTable: item.targetTable,
        targetCol: item.targetCol,
        reviewStatus: 'CONFIRMED',
        keepExistingRemark: true,
      };
      await api.resolveJobFieldReviews(item.jobId, [req], projectId);
      message.success(`已将 ${item.targetTable}.${item.targetCol} 标为已确认`);
      await loadReviews(true);
      onChanged?.();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '标为已确认失败');
    } finally {
      setResolvingKey(null);
    }
  };

  const handleEditRemarkSave = async (
    item: ProjectFieldReviewItem,
    nextStatus: FieldReviewStatus,
    nextRemark: string
  ) => {
    const key = getItemKey(item);
    setResolvingKey(key);
    try {
      const req: FieldReviewResolveItemReq = {
        targetIdx: item.targetIdx,
        targetTable: item.targetTable,
        targetCol: item.targetCol,
        reviewStatus: nextStatus,
        remark: nextRemark,
        keepExistingRemark: false,
      };
      await api.resolveJobFieldReviews(item.jobId, [req], projectId);
      message.success(`已更新 ${item.targetTable}.${item.targetCol} 审阅批注`);
      await loadReviews(true);
      onChanged?.();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '更新审阅批注失败');
      throw e;
    } finally {
      setResolvingKey(null);
    }
  };

  const handleBatchConfirm = async () => {
    if (selectedKeys.length === 0) return;
    const keySet = new Set(selectedKeys);
    const targets = allItems.filter(
      (it) =>
        keySet.has(getItemKey(it)) &&
        (it.reviewStatus === 'PENDING' || it.reviewStatus === 'AI_DRAFT')
    );
    if (targets.length === 0) {
      setSelectedKeys([]);
      return;
    }

    const byJob = new Map<string, FieldReviewResolveItemReq[]>();
    for (const it of targets) {
      const list = byJob.get(it.jobId) || [];
      list.push({
        targetIdx: it.targetIdx,
        targetTable: it.targetTable,
        targetCol: it.targetCol,
        reviewStatus: 'CONFIRMED',
        keepExistingRemark: true,
      });
      byJob.set(it.jobId, list);
    }

    setBatchResolving(true);
    try {
      const entries = Array.from(byJob.entries());
      const settled = await Promise.allSettled(
        entries.map(([jobId, reqItems]) => api.resolveJobFieldReviews(jobId, reqItems, projectId))
      );
      let okFields = 0;
      let failedJobs = 0;
      let firstError = '';
      settled.forEach((r, idx) => {
        if (r.status === 'fulfilled') {
          okFields += r.value.updatedCount || entries[idx][1].length;
        } else {
          failedJobs += 1;
          if (!firstError) {
            firstError = r.reason instanceof Error ? r.reason.message : '部分任务消标失败';
          }
        }
      });

      if (failedJobs > 0) {
        message.warning(`已批量确认 ${okFields} 列，另有 ${failedJobs} 个任务更新失败（${firstError}）`);
      } else {
        message.success(`已批量将 ${okFields} 个字段标为已确认（原有批注已保留）`);
      }
      setSelectedKeys([]);
      await loadReviews(true);
      onChanged?.();
    } finally {
      setBatchResolving(false);
    }
  };

  const handleExportExcel = async () => {
    setExportingExcel(true);
    try {
      const scope: 'all' | 'pending' | 'remarked' =
        filterTab === 'PENDING' || filterTab === 'AI_DRAFT'
          ? 'pending'
          : filterTab === 'REMARKED'
            ? 'remarked'
            : 'all';
      const baseName = sanitizeDownloadFileName(projectName || projectId || 'project');
      const fileName = await api.exportProjectFieldReviewsExcel(
        projectId,
        scope,
        `${baseName}_field_reviews.xlsx`
      );
      message.success(`已导出评审清单 Excel：${fileName}`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导出待确认字段清单失败');
    } finally {
      setExportingExcel(false);
    }
  };

  const handleCopyMarkdown = async () => {
    if (filteredItems.length === 0) {
      message.info('当前筛选条件下暂无可复制的字段记录');
      return;
    }
    const scopeLabel =
      filterTab === 'PENDING'
        ? '仅待确认'
        : filterTab === 'AI_DRAFT'
          ? '仅AI待核'
          : filterTab === 'REMARKED'
            ? '含批注'
            : '全部审阅与批注';
    const pendingCnt = filteredItems.filter((it) => it.reviewStatus === 'PENDING').length;
    const aiCnt = filteredItems.filter((it) => it.reviewStatus === 'AI_DRAFT').length;
    const remarkCnt = filteredItems.filter((it) => it.remark && it.remark.trim().length > 0).length;

    const lines: string[] = [
      `### 字段映射审阅清单 — ${projectName || projectId}`,
      `> 筛选范围：${scopeLabel}${jobFilter ? '（已按单个任务过滤）' : ''} · 共 ${filteredItems.length} 项（待确认 ${pendingCnt} · AI待核 ${aiCnt} · 含批注 ${remarkCnt}）`,
      '',
      '| 任务名称 (编码) | 目标表.字段 | 映射方式 | 映射简览 | 审阅状态 | 批注说明 | 更新时间 |',
      '| --- | --- | --- | --- | --- | --- | --- |',
    ];

    for (const it of filteredItems) {
      const modeLabel = MODE_BADGE[it.mode]?.label || it.mode || '-';
      const statusLabel = REVIEW_STATUS_LABEL[it.reviewStatus] || it.reviewStatus || '已确认';
      lines.push(
        `| ${escapeMarkdownCell(`${it.jobName} (${it.jobCode})`)} | \`${escapeMarkdownCell(`${it.targetTable}.${it.targetCol}`)}\` | ${escapeMarkdownCell(modeLabel)} | \`${escapeMarkdownCell(it.sourceSummary)}\` | ${statusLabel} | ${escapeMarkdownCell(it.remark)} | ${formatDateTime(it.remarkUpdatedAt)} |`
      );
    }

    const ok = await copyTextToClipboard(lines.join('\n'));
    if (ok) {
      message.success(`已复制 ${filteredItems.length} 条记录为 Markdown 表格，可直接粘贴到钉钉/企微群评审`);
    } else {
      message.error('复制失败，请检查浏览器剪贴板权限');
    }
  };

  const renderStatusPill = (status: FieldReviewStatus) => {
    if (status === 'PENDING') {
      return (
        <StatusPill tone="amber" dot>
          待确认
        </StatusPill>
      );
    }
    if (status === 'AI_DRAFT') {
      return (
        <StatusPill tone="violet" dot>
          AI待核
        </StatusPill>
      );
    }
    return (
      <StatusPill tone="green" dot>
        已确认
      </StatusPill>
    );
  };

  const pendingCount = data?.totalPendingCount ?? 0;
  const aiDraftCount = data?.totalAiDraftCount ?? 0;
  const remarkedCount = data?.totalRemarkedCount ?? 0;
  const jobCount = data?.totalJobCount ?? 0;

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width="min(1180px, 94vw)"
      destroyOnHidden
      title={
        <Space size={8} wrap>
          <Flag size={16} strokeWidth={1.9} color="var(--status-amber)" />
          <span>字段映射审阅追踪清单（待确认标旗与批注）</span>
          {projectName && (
            <StatusPill tone="neutral">{projectName}</StatusPill>
          )}
          {jobFilter && (
            <StatusPill tone="blue">单任务过滤中</StatusPill>
          )}
        </Space>
      }
      extra={
        <Space size={8} wrap>
          <Tooltip title="复制当前筛选列表为 Markdown 表格，方便发钉钉/企微群评审">
            <Button
              size="small"
              icon={<Copy size={13} strokeWidth={1.8} />}
              disabled={filteredItems.length === 0}
              onClick={() => void handleCopyMarkdown()}
            >
              复制 Markdown
            </Button>
          </Tooltip>
          <Button
            size="small"
            icon={<Download size={13} strokeWidth={1.8} />}
            loading={exportingExcel}
            onClick={() => void handleExportExcel()}
          >
            导出 Excel 清单
          </Button>
          <Tooltip title="重新拉取全项目字段审阅与批注清单">
            <Button
              size="small"
              icon={<RefreshCw size={13} strokeWidth={1.8} />}
              loading={loading}
              onClick={() => void loadReviews(false)}
            >
              刷新
            </Button>
          </Tooltip>
        </Space>
      }
    >
      {/* Top 4 KPI Summary Cards */}
      <div className="geist-kpi-grid" style={{ marginBottom: 14 }}>
        <KpiCard
          label="待确认字段数"
          value={data ? pendingCount.toLocaleString() : '-'}
          sub="人工标旗待业务/研发核对"
          dotTone="amber"
          valueTone={pendingCount > 0 ? 'amber' : 'default'}
        />
        <KpiCard
          label="AI待核字段数"
          value={
            data ? (
              <span style={{ color: aiDraftCount > 0 ? 'var(--status-violet-text)' : undefined }}>
                {aiDraftCount.toLocaleString()}
              </span>
            ) : (
              '-'
            )
          }
          sub="Excel / AI 生成待二次复核"
          dotTone="violet"
        />
        <KpiCard
          label="含批注字段数"
          value={data ? remarkedCount.toLocaleString() : '-'}
          sub="含业务口径或临时说明备注"
          dotTone="neutral"
        />
        <KpiCard
          label="涉及任务数"
          value={data ? jobCount.toLocaleString() : '-'}
          sub={
            data
              ? `全项目共 ${allItems.length.toLocaleString()} 条审阅/批注记录`
              : '正在聚合全项目字段审阅状态...'
          }
          dotTone="blue"
          valueTone={jobCount > 0 ? 'blue' : 'default'}
        />
      </div>

      {/* Filter & Search Toolbar */}
      <div
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: 10,
          marginBottom: 12,
        }}
      >
        <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 8, flex: '1 1 auto' }}>
          <Segmented
            size="small"
            value={filterTab}
            onChange={(v) => setFilterTab(v as ReviewFilterTab)}
            options={[
              { value: 'ALL', label: `全部 (${tabCounts.all})` },
              { value: 'PENDING', label: `仅待确认 (${tabCounts.pending})` },
              { value: 'AI_DRAFT', label: `仅AI待核 (${tabCounts.aiDraft})` },
              { value: 'REMARKED', label: `含批注 (${tabCounts.remarked})` },
            ]}
          />
          <Select
            allowClear
            showSearch
            size="small"
            style={{ width: 240 }}
            placeholder="按映射任务筛选（全部任务）"
            optionFilterProp="label"
            value={jobFilter}
            onChange={(val) => {
              setJobFilter(val || undefined);
              setSelectedKeys([]);
            }}
            options={jobOptions}
          />
          {jobFilter && (
            <Button
              size="small"
              icon={<X size={12} strokeWidth={2} />}
              onClick={() => {
                setJobFilter(undefined);
                setSelectedKeys([]);
              }}
            >
              看全项目
            </Button>
          )}
          <div style={{ flex: '1 1 220px', minWidth: 200 }}>
            <Input
              allowClear
              size="small"
              prefix={<Search size={13} color="var(--text-subtle)" />}
              placeholder="搜任务名、编码、目标表/列、映射简览或批注..."
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
            />
          </div>
        </div>
      </div>

      {/* Batch Action Strip when rows selected */}
      {selectedKeys.length > 0 && (
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            flexWrap: 'wrap',
            gap: 10,
            padding: '8px 12px',
            marginBottom: 12,
            borderRadius: 8,
            background: 'var(--bg-subtle)',
            border: '1px solid var(--border-default)',
          }}
        >
          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
            已勾选 <strong className="mono" style={{ color: 'var(--text-primary)' }}>{selectedKeys.length}</strong> 个待确认 / AI待核字段（批量消标将完整保留各自原有批注）
          </span>
          <Space size={8}>
            <Button
              size="small"
              disabled={batchResolving}
              onClick={() => setSelectedKeys([])}
            >
              取消选择
            </Button>
            <Button
              size="small"
              type="primary"
              loading={batchResolving}
              icon={<CheckCircle2 size={13} strokeWidth={2} />}
              onClick={() => void handleBatchConfirm()}
            >
              批量标为已确认 ({selectedKeys.length})
            </Button>
          </Space>
        </div>
      )}

      {/* Main List Table */}
      <Table<ProjectFieldReviewItem>
        size="small"
        rowKey={getItemKey}
        loading={loading}
        dataSource={filteredItems}
        scroll={{ x: 1020 }}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={
                allItems.length === 0
                  ? '当前项目暂无待确认标旗或字段批注，所有映射均已确认'
                  : '当前筛选条件下没有匹配的字段审阅记录'
              }
            />
          ),
        }}
        pagination={{
          pageSize: 20,
          showSizeChanger: true,
          pageSizeOptions: [20, 50, 100],
          showTotal: (t) => `共 ${t.toLocaleString()} 条记录`,
        }}
        rowSelection={{
          selectedRowKeys: selectedKeys,
          preserveSelectedRowKeys: true,
          onChange: (keys) => setSelectedKeys(keys.map(String)),
          getCheckboxProps: (record) => ({
            disabled: record.reviewStatus !== 'PENDING' && record.reviewStatus !== 'AI_DRAFT',
          }),
        }}
        columns={[
          {
            title: '映射任务',
            key: 'job',
            width: 164,
            render: (_: unknown, r: ProjectFieldReviewItem) => (
              <div style={{ minWidth: 0 }}>
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    gap: 5,
                    minWidth: 0,
                  }}
                >
                  <span
                    title={r.jobName}
                    style={{
                      fontWeight: 600,
                      color: 'var(--text-primary)',
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                      maxWidth: 132,
                    }}
                  >
                    {r.jobName}
                  </span>
                  {r.enabled !== 1 && <StatusPill tone="neutral">停用</StatusPill>}
                </div>
                <div
                  className="mono"
                  style={{
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-muted)',
                    marginTop: 2,
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                  }}
                  title={r.jobCode}
                >
                  {r.jobCode}
                </div>
              </div>
            ),
          },
          {
            title: '目标表 . 目标列',
            key: 'target',
            width: 172,
            render: (_: unknown, r: ProjectFieldReviewItem) => (
              <div style={{ minWidth: 0 }} title={`${r.targetTable}.${r.targetCol}`}>
                <div
                  className="mono"
                  style={{
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-muted)',
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                    maxWidth: 160,
                  }}
                >
                  {r.targetTable}
                </div>
                <div
                  className="mono"
                  style={{
                    fontWeight: 600,
                    color: 'var(--text-primary)',
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                    maxWidth: 160,
                  }}
                >
                  {r.targetCol}
                </div>
              </div>
            ),
          },
          {
            title: '映射方式 / 简览',
            key: 'mapping',
            width: 178,
            render: (_: unknown, r: ProjectFieldReviewItem) => {
              const badge = MODE_BADGE[r.mode] || { label: r.mode || '-', tone: 'neutral' as PillTone };
              return (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 4, minWidth: 0 }}>
                  <div>
                    <StatusPill tone={badge.tone} mono>
                      {badge.label}
                    </StatusPill>
                  </div>
                  <Tooltip title={r.sourceSummary || '-'}>
                    <span
                      className="mono"
                      style={{
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-secondary)',
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                        maxWidth: 166,
                        display: 'block',
                      }}
                    >
                      {r.sourceSummary || '-'}
                    </span>
                  </Tooltip>
                </div>
              );
            },
          },
          {
            title: '审阅状态',
            dataIndex: 'reviewStatus',
            width: 88,
            render: (status: FieldReviewStatus) => (
              <div style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                {status === 'AI_DRAFT' ? (
                  <StatusPill tone="violet">
                    <Sparkles size={10} strokeWidth={2} />
                    AI待核
                  </StatusPill>
                ) : (
                  renderStatusPill(status)
                )}
              </div>
            ),
          },
          {
            title: '批注说明 / 更新时间',
            key: 'remark',
            render: (_: unknown, r: ProjectFieldReviewItem) => (
              <div style={{ minWidth: 180 }}>
                {r.remark && r.remark.trim().length > 0 ? (
                  <div
                    style={{
                      fontSize: 'var(--fs-xs)',
                      color: 'var(--text-primary)',
                      lineHeight: 1.5,
                      whiteSpace: 'pre-wrap',
                      wordBreak: 'break-word',
                    }}
                  >
                    <MessageSquareText
                      size={12}
                      strokeWidth={1.8}
                      color="var(--text-subtle)"
                      style={{ marginRight: 5, verticalAlign: '-2px', flexShrink: 0 }}
                    />
                    {r.remark}
                  </div>
                ) : (
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                    — 暂无批注 —
                  </span>
                )}
                {r.remarkUpdatedAt && (
                  <div
                    className="mono"
                    style={{
                      fontSize: 'var(--fs-2xs)',
                      color: 'var(--text-subtle)',
                      marginTop: 3,
                    }}
                  >
                    更新于 {formatDateTime(r.remarkUpdatedAt)}
                  </div>
                )}
              </div>
            ),
          },
          {
            title: '操作',
            key: 'actions',
            width: 218,
            align: 'right',
            render: (_: unknown, r: ProjectFieldReviewItem) => {
              const rowKey = getItemKey(r);
              const isBusy = resolvingKey === rowKey || batchResolving;
              const isPending = r.reviewStatus === 'PENDING' || r.reviewStatus === 'AI_DRAFT';
              return (
                <Space size={4}>
                  {isPending && (
                    <Tooltip title="就地标为已确认（完整保留原有批注）">
                      <Button
                        size="small"
                        type="primary"
                        ghost
                        loading={resolvingKey === rowKey}
                        disabled={isBusy && resolvingKey !== rowKey}
                        icon={<Check size={12} strokeWidth={2.2} />}
                        onClick={() => void handleQuickConfirm(r)}
                      >
                        已确认
                      </Button>
                    </Tooltip>
                  )}
                  <InlineRemarkPopover
                    item={r}
                    saving={resolvingKey === rowKey}
                    onSave={handleEditRemarkSave}
                  />
                  <Tooltip title={`跳转到映射编辑器并定位至 ${r.targetTable}.${r.targetCol}`}>
                    <Button
                      size="small"
                      icon={<ExternalLink size={12} strokeWidth={1.8} />}
                      onClick={() => handleLocateEditor(r)}
                    >
                      定位编辑
                    </Button>
                  </Tooltip>
                </Space>
              );
            },
          },
        ]}
      />
    </Drawer>
  );
}
