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
import type { TextAreaRef } from 'antd/es/input/TextArea';
import {
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  Clock,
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
  FieldReviewScope,
  FieldReviewStatus,
  MigMappingJob,
  ProjectFieldReviewItem,
  ProjectFieldReviewResponse,
} from '../../types/migrator';
import { copyTextToClipboard } from '../../utils/clipboard';
import { sanitizeDownloadFileName } from '../../utils/jobPortability';
import { formatReviewTimestamp } from '../../utils/reviewTime';
import { KpiCard, StatusPill, type PillTone } from '../ui/GeistUI';
import { PENDING_TARGET_COL_DEFAULT_REMARK } from '../editor/FieldReviewPopover';

export interface FieldReviewTrackerDrawerProps {
  open: boolean;
  projectId: string;
  projectName?: string;
  initialJobFilter?: string | null;
  jobs?: MigMappingJob[];
  onClose: () => void;
  onChanged?: () => void;
}

type ReviewFilterTab = 'ALL' | 'PENDING' | 'AI_DRAFT' | 'REMARKED';

const QUICK_REMARK_PHRASES = [
  PENDING_TARGET_COL_DEFAULT_REMARK,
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

function formatTargetColDisplay(item: Pick<ProjectFieldReviewItem, 'targetCol' | 'rowIdx'>): string {
  const trimmed = (item.targetCol || '').trim();
  return trimmed || `(待评估 #${item.rowIdx + 1})`;
}

function formatFullTargetTitle(
  item: Pick<ProjectFieldReviewItem, 'targetTable' | 'targetCol' | 'rowIdx'>
): string {
  const colDisplay = formatTargetColDisplay(item);
  const table = (item.targetTable || '').trim();
  return table ? `${table}.${colDisplay}` : colDisplay;
}

function getItemKey(item: ProjectFieldReviewItem): string {
  return `${item.jobId}::${item.targetIdx}::${item.rowIdx}::${item.targetCol || ''}`;
}

function escapeMarkdownCell(val: string | undefined | null): string {
  if (!val) return '-';
  return val
    .replace(/\|/g, '\\|')
    .replace(/\r?\n/g, '<br/>')
    .trim() || '-';
}

function ExpandableRemark({ text }: { text: string }) {
  const [expanded, setExpanded] = useState(false);
  const [overflowing, setOverflowing] = useState(false);
  const textRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    setExpanded(false);
  }, [text]);

  useEffect(() => {
    const el = textRef.current;
    if (!el || expanded) return;
    const checkOverflow = () => {
      if (!textRef.current) return;
      setOverflowing(textRef.current.scrollHeight > textRef.current.clientHeight + 2);
    };
    checkOverflow();
    if (typeof ResizeObserver !== 'undefined') {
      const ro = new ResizeObserver(checkOverflow);
      ro.observe(el);
      return () => ro.disconnect();
    }
    return undefined;
  }, [text, expanded]);

  const collapsedStyle: React.CSSProperties = expanded
    ? {
        fontSize: 'var(--fs-xs)',
        color: 'var(--text-primary)',
        lineHeight: 1.5,
        whiteSpace: 'pre-wrap',
        wordBreak: 'break-word',
      }
    : {
        fontSize: 'var(--fs-xs)',
        color: 'var(--text-primary)',
        lineHeight: 1.5,
        whiteSpace: 'pre-wrap',
        wordBreak: 'break-word',
        display: '-webkit-box',
        WebkitLineClamp: 3,
        WebkitBoxOrient: 'vertical',
        overflow: 'hidden',
      };

  const contentNode = (
    <div ref={textRef} style={collapsedStyle}>
      <MessageSquareText
        size={12}
        strokeWidth={1.8}
        color="var(--text-subtle)"
        style={{ marginRight: 5, verticalAlign: '-2px', flexShrink: 0 }}
      />
      {text}
    </div>
  );

  return (
    <div>
      {overflowing && !expanded ? (
        <Tooltip
          overlayStyle={{ maxWidth: 420 }}
          title={
            <div style={{ maxHeight: 280, overflowY: 'auto', whiteSpace: 'pre-wrap', wordBreak: 'break-word' }}>
              {text}
            </div>
          }
        >
          {contentNode}
        </Tooltip>
      ) : (
        contentNode
      )}
      {(overflowing || expanded) && (
        <button
          type="button"
          onClick={() => setExpanded((prev) => !prev)}
          style={{
            marginTop: 2,
            padding: '1px 0',
            border: 'none',
            background: 'transparent',
            color: 'var(--accent-blue-text)',
            fontSize: 'var(--fs-2xs)',
            fontWeight: 550,
            display: 'inline-flex',
            alignItems: 'center',
            gap: 2,
            cursor: 'pointer',
          }}
        >
          {expanded ? (
            <>
              <span>收起</span>
              <ChevronUp size={11} strokeWidth={2} />
            </>
          ) : (
            <>
              <span>展开全文</span>
              <ChevronDown size={11} strokeWidth={2} />
            </>
          )}
        </button>
      )}
    </div>
  );
}

interface InlineRemarkPopoverProps {
  item: ProjectFieldReviewItem;
  saving: boolean;
  disabled?: boolean;
  onSave: (
    item: ProjectFieldReviewItem,
    nextStatus: FieldReviewStatus,
    nextRemark: string
  ) => Promise<void>;
}

function InlineRemarkPopover({ item, saving, disabled = false, onSave }: InlineRemarkPopoverProps) {
  const [open, setOpen] = useState(false);
  const [draftStatus, setDraftStatus] = useState<FieldReviewStatus>(item.reviewStatus || 'CONFIRMED');
  const [draftRemark, setDraftRemark] = useState(item.remark || '');
  const textAreaRef = useRef<TextAreaRef | null>(null);

  const isDisabled = disabled || saving;

  const handleOpenChange = (nextOpen: boolean) => {
    if (nextOpen && isDisabled) return;
    if (nextOpen) {
      setDraftStatus(item.reviewStatus || 'CONFIRMED');
      setDraftRemark(item.remark || '');
    }
    setOpen(nextOpen);
  };

  useEffect(() => {
    if (!open) return;
    const timer = window.setTimeout(() => {
      textAreaRef.current?.focus({ cursor: 'end' });
    }, 50);
    return () => window.clearTimeout(timer);
  }, [open]);

  const handleAppendPhrase = (phrase: string) => {
    if (isDisabled) return;
    const trimmed = draftRemark.trim();
    if (!trimmed) {
      setDraftRemark(phrase);
      textAreaRef.current?.focus({ cursor: 'end' });
      return;
    }
    if (trimmed.includes(phrase)) {
      textAreaRef.current?.focus({ cursor: 'end' });
      return;
    }
    const joined = `${trimmed}；${phrase}`;
    if (joined.length > 500) {
      message.warning('批注内容已接近 500 字上限，无法继续追加快捷短语');
      textAreaRef.current?.focus({ cursor: 'end' });
      return;
    }
    setDraftRemark(joined);
    textAreaRef.current?.focus({ cursor: 'end' });
  };

  const handleSubmit = async (overrideStatus?: FieldReviewStatus) => {
    if (isDisabled) return;
    const statusToSave = overrideStatus ?? draftStatus;
    try {
      await onSave(item, statusToSave, draftRemark.trim());
      setOpen(false);
    } catch {
      // error toast handled by caller
    }
  };

  const showAiDraftOption = item.reviewStatus === 'AI_DRAFT' || draftStatus === 'AI_DRAFT';
  const segmentedOptions = showAiDraftOption
    ? [
        {
          value: 'AI_DRAFT',
          label: (
            <span className="fm-review-seg-opt is-aidraft">
              <Sparkles size={11} strokeWidth={2.1} />
              <span>AI待核</span>
            </span>
          ),
        },
        {
          value: 'PENDING',
          label: (
            <span className="fm-review-seg-opt is-pending">
              <Flag size={11} strokeWidth={2.1} />
              <span>待确认</span>
            </span>
          ),
        },
        {
          value: 'CONFIRMED',
          label: (
            <span className="fm-review-seg-opt is-confirmed">
              <CheckCircle2 size={11} strokeWidth={2.1} />
              <span>已确认</span>
            </span>
          ),
        },
      ]
    : [
        {
          value: 'PENDING',
          label: (
            <span className="fm-review-seg-opt is-pending">
              <Flag size={11} strokeWidth={2.1} />
              <span>待确认</span>
            </span>
          ),
        },
        {
          value: 'CONFIRMED',
          label: (
            <span className="fm-review-seg-opt is-confirmed">
              <CheckCircle2 size={11} strokeWidth={2.1} />
              <span>已确认</span>
            </span>
          ),
        },
      ];

  const fullTargetTitle = formatFullTargetTitle(item);
  const formattedShortTime = item.remarkUpdatedAt ? formatReviewTimestamp(item.remarkUpdatedAt, false) : '';
  const formattedFullTime = item.remarkUpdatedAt ? formatReviewTimestamp(item.remarkUpdatedAt, true) : '';

  return (
    <Popover
      open={open}
      onOpenChange={handleOpenChange}
      trigger="click"
      placement="left"
      destroyOnHidden
      content={
        <div
          className="fm-review-popover"
          style={{ width: 344 }}
          onClick={(e) => e.stopPropagation()}
          onKeyDown={(e) => {
            if (e.key === 'Escape') {
              e.stopPropagation();
              setOpen(false);
            }
          }}
        >
          <div className="fm-review-popover-head">
            <div className="fm-review-popover-title-wrap">
              {draftStatus === 'PENDING' ? (
                <Flag size={13} strokeWidth={2.1} color="var(--status-amber-text)" style={{ flexShrink: 0 }} />
              ) : draftStatus === 'AI_DRAFT' ? (
                <Sparkles size={13} strokeWidth={2.1} color="var(--status-violet-text)" style={{ flexShrink: 0 }} />
              ) : (
                <MessageSquareText size={13} strokeWidth={2} color="var(--text-secondary)" style={{ flexShrink: 0 }} />
              )}
              <span className="mono fm-review-popover-col" title={fullTargetTitle}>
                {fullTargetTitle}
              </span>
            </div>
            {formattedShortTime && (
              <span
                className="mono fm-review-popover-time"
                title={`最近更新：${formattedFullTime}`}
              >
                <Clock size={10} strokeWidth={2} />
                <span>{formattedShortTime}</span>
              </span>
            )}
          </div>

          <Segmented
            block
            size="small"
            disabled={isDisabled}
            value={draftStatus}
            onChange={(val) => setDraftStatus(val as FieldReviewStatus)}
            options={segmentedOptions}
          />

          <div>
            <Input.TextArea
              ref={textAreaRef}
              rows={3}
              maxLength={500}
              showCount
              value={draftRemark}
              disabled={isDisabled}
              placeholder="记录映射疑点、业务口径或临时兜底说明（Ctrl+Enter 快速保存）..."
              style={{ fontSize: 'var(--fs-xs)', resize: 'none' }}
              onChange={(e) => setDraftRemark(e.target.value)}
              onKeyDown={(e) => {
                if ((e.ctrlKey || e.metaKey) && e.key === 'Enter' && !isDisabled) {
                  e.preventDefault();
                  e.stopPropagation();
                  void handleSubmit();
                }
              }}
            />
          </div>

          <div className="fm-review-phrases">
            {QUICK_REMARK_PHRASES.map((phrase) => (
              <button
                key={phrase}
                type="button"
                className="fm-review-phrase-chip"
                disabled={isDisabled}
                onClick={() => handleAppendPhrase(phrase)}
              >
                + {phrase}
              </button>
            ))}
          </div>

          <div className="fm-review-popover-foot">
            <Button
              size="small"
              type="text"
              disabled={isDisabled || !draftRemark}
              onClick={() => {
                setDraftRemark('');
                textAreaRef.current?.focus();
              }}
              style={{ color: draftRemark ? 'var(--text-muted)' : undefined, paddingInline: 4 }}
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
                  disabled={disabled && !saving}
                  onClick={() => void handleSubmit('CONFIRMED')}
                >
                  保存并确认
                </Button>
              )}
              <Button
                size="small"
                type="primary"
                loading={saving}
                disabled={disabled && !saving}
                onClick={() => void handleSubmit()}
              >
                保存
              </Button>
            </Space>
          </div>
        </div>
      }
    >
      <Tooltip title="编辑审阅状态与批注" open={open ? false : undefined}>
        <Button
          size="small"
          disabled={isDisabled}
          icon={<Pencil size={12} strokeWidth={1.8} />}
        >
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
  jobs,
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
  const jobMetaCacheRef = useRef<Map<string, { jobId: string; jobCode: string; jobName: string }>>(new Map());
  const deferredKeyword = useDeferredValue(keyword);

  // Sync job metadata cache from external jobs prop so single-job dropdown never exposes raw Snowflake IDs
  useEffect(() => {
    if (!jobs || jobs.length === 0) return;
    for (const j of jobs) {
      const meta = { jobId: j.id, jobCode: j.jobCode, jobName: j.jobName };
      jobMetaCacheRef.current.set(j.id, meta);
      if (j.jobCode) jobMetaCacheRef.current.set(j.jobCode, meta);
    }
  }, [jobs]);

  const loadReviews = useCallback(
    async (silent = false) => {
      const seq = ++reqSeqRef.current;
      if (!silent) setLoading(true);
      try {
        const res = await api.listProjectFieldReviews(projectId, 'all');
        if (seq !== reqSeqRef.current) return;
        for (const it of res.items || []) {
          const meta = { jobId: it.jobId, jobCode: it.jobCode, jobName: it.jobName };
          jobMetaCacheRef.current.set(it.jobId, meta);
          if (it.jobCode) jobMetaCacheRef.current.set(it.jobCode, meta);
        }
        setData(res);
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

    const ensureOptionForFilter = (filterKey?: string | null) => {
      if (!filterKey) return;
      if (map.has(filterKey)) return;
      for (const entry of map.values()) {
        if (entry.code === filterKey) return;
      }
      const fromProps = jobs?.find((j) => j.id === filterKey || j.jobCode === filterKey);
      const cached = jobMetaCacheRef.current.get(filterKey);
      const meta = fromProps
        ? { jobId: fromProps.id, jobCode: fromProps.jobCode, jobName: fromProps.jobName }
        : cached;
      if (meta) {
        map.set(filterKey, {
          value: filterKey,
          code: meta.jobCode,
          label: `${meta.jobName} (${meta.jobCode})`,
          pendingCnt: 0,
          totalCnt: 0,
        });
      } else {
        map.set(filterKey, {
          value: filterKey,
          code: filterKey,
          label: '当前筛选任务',
          pendingCnt: 0,
          totalCnt: 0,
        });
      }
    };

    ensureOptionForFilter(initialJobFilter);
    ensureOptionForFilter(jobFilter);

    return Array.from(map.values()).map((j) => ({
      value: j.value,
      label:
        j.pendingCnt > 0
          ? `${j.label} · ${j.pendingCnt}待确认`
          : j.totalCnt > 0
            ? `${j.label} · ${j.totalCnt}批注`
            : `${j.label} · 已全部确认`,
    }));
  }, [allItems, jobs, initialJobFilter, jobFilter]);

  const activeJobMeta = useMemo(() => {
    if (!jobFilter) return null;
    const fromItems = allItems.find((it) => it.jobId === jobFilter || it.jobCode === jobFilter);
    if (fromItems) return { jobName: fromItems.jobName, jobCode: fromItems.jobCode };
    const fromProps = jobs?.find((j) => j.id === jobFilter || j.jobCode === jobFilter);
    if (fromProps) return { jobName: fromProps.jobName, jobCode: fromProps.jobCode };
    const cached = jobMetaCacheRef.current.get(jobFilter);
    if (cached) return { jobName: cached.jobName, jobCode: cached.jobCode };
    return null;
  }, [jobFilter, allItems, jobs]);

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
        formatTargetColDisplay(it).toLowerCase().includes(kw) ||
        formatFullTargetTitle(it).toLowerCase().includes(kw) ||
        (it.sourceSummary || '').toLowerCase().includes(kw) ||
        (it.mode || '').toLowerCase().includes(kw) ||
        (it.remark || '').toLowerCase().includes(kw)
      );
    });
  }, [jobScopedItems, filterTab, deferredKeyword]);

  // Synchronize selectedKeys whenever filterTab, jobFilter, keyword or filteredItems changes
  useEffect(() => {
    const visibleSelectableKeys = new Set(
      filteredItems
        .filter((it) => it.reviewStatus === 'PENDING' || it.reviewStatus === 'AI_DRAFT')
        .map(getItemKey)
    );
    setSelectedKeys((prev) => {
      if (prev.length === 0) return prev;
      const next = prev.filter((k) => visibleSelectableKeys.has(k));
      return next.length === prev.length ? prev : next;
    });
  }, [filteredItems, filterTab, jobFilter, keyword]);

  const visibleSelectedTargets = useMemo(() => {
    if (selectedKeys.length === 0) return [];
    const keySet = new Set(selectedKeys);
    return filteredItems.filter(
      (it) =>
        keySet.has(getItemKey(it)) &&
        (it.reviewStatus === 'PENDING' || it.reviewStatus === 'AI_DRAFT')
    );
  }, [filteredItems, selectedKeys]);

  const handleLocateEditor = (item: ProjectFieldReviewItem) => {
    const params = new URLSearchParams();
    params.set('targetIdx', String(item.targetIdx));
    if (item.targetTable) params.set('targetTable', item.targetTable);
    if (item.targetCol?.trim()) params.set('targetCol', item.targetCol.trim());
    params.set('rowIdx', String(item.rowIdx));
    onClose();
    navigate(`/projects/${projectId}/jobs/${item.jobId}/editor?${params.toString()}`);
  };

  const handleQuickConfirm = async (item: ProjectFieldReviewItem) => {
    const key = getItemKey(item);
    setResolvingKey(key);
    try {
      const req: FieldReviewResolveItemReq = {
        targetIdx: item.targetIdx,
        targetTable: item.targetTable,
        rowIdx: item.rowIdx,
        targetCol: item.targetCol,
        reviewStatus: 'CONFIRMED',
        keepExistingRemark: true,
      };
      await api.resolveJobFieldReviews(item.jobId, [req], projectId);
      message.success(`已将 ${formatFullTargetTitle(item)} 标为已确认`);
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
        rowIdx: item.rowIdx,
        targetCol: item.targetCol,
        reviewStatus: nextStatus,
        remark: nextRemark,
        keepExistingRemark: false,
      };
      await api.resolveJobFieldReviews(item.jobId, [req], projectId);
      message.success(`已更新 ${formatFullTargetTitle(item)} 审阅批注`);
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
    if (visibleSelectedTargets.length === 0) {
      setSelectedKeys([]);
      return;
    }

    const byJob = new Map<string, FieldReviewResolveItemReq[]>();
    for (const it of visibleSelectedTargets) {
      const list = byJob.get(it.jobId) || [];
      list.push({
        targetIdx: it.targetIdx,
        targetTable: it.targetTable,
        rowIdx: it.rowIdx,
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
    if (filteredItems.length === 0) {
      message.info('当前筛选条件下暂无可导出的字段记录');
      return;
    }
    setExportingExcel(true);
    try {
      const scope: FieldReviewScope =
        filterTab === 'PENDING'
          ? 'pending'
          : filterTab === 'AI_DRAFT'
            ? 'ai_draft'
            : filterTab === 'REMARKED'
              ? 'remarked'
              : 'all';
      const baseName = sanitizeDownloadFileName(projectName || projectId || 'project');
      const fileName = await api.exportProjectFieldReviewsExcel(
        projectId,
        scope,
        `${baseName}_field_reviews.xlsx`,
        {
          jobId: jobFilter || undefined,
          keyword: keyword.trim() || undefined,
        }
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
      `> 筛选范围：${scopeLabel}${jobFilter ? `（已按单个任务过滤${activeJobMeta ? `：${activeJobMeta.jobName}` : ''}）` : ''} · 共 ${filteredItems.length} 项（待确认 ${pendingCnt} · AI待核 ${aiCnt} · 含批注 ${remarkCnt}）`,
      '',
      '| 任务名称 (编码) | 目标表.字段 | 映射方式 | 映射简览 | 审阅状态 | 批注说明 | 更新时间 |',
      '| --- | --- | --- | --- | --- | --- | --- |',
    ];

    for (const it of filteredItems) {
      const modeLabel = MODE_BADGE[it.mode]?.label || it.mode || '-';
      const statusLabel = REVIEW_STATUS_LABEL[it.reviewStatus] || it.reviewStatus || '已确认';
      lines.push(
        `| ${escapeMarkdownCell(`${it.jobName} (${it.jobCode})`)} | \`${escapeMarkdownCell(formatFullTargetTitle(it))}\` | ${escapeMarkdownCell(modeLabel)} | \`${escapeMarkdownCell(it.sourceSummary)}\` | ${statusLabel} | ${escapeMarkdownCell(it.remark)} | ${formatReviewTimestamp(it.remarkUpdatedAt) || '-'} |`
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
        <StatusPill tone="violet">
          <Sparkles size={10} strokeWidth={2} />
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

  const isSingleJobScoped = Boolean(jobFilter);
  const projectPendingCount = data?.totalPendingCount ?? 0;
  const projectAiDraftCount = data?.totalAiDraftCount ?? 0;
  const projectRemarkedCount = data?.totalRemarkedCount ?? 0;
  const projectJobCount = data?.totalJobCount ?? 0;

  const displayPendingCount = isSingleJobScoped ? tabCounts.pending : projectPendingCount;
  const displayAiDraftCount = isSingleJobScoped ? tabCounts.aiDraft : projectAiDraftCount;
  const displayRemarkedCount = isSingleJobScoped ? tabCounts.remarked : projectRemarkedCount;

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
          {isSingleJobScoped && (
            <StatusPill tone="blue">
              单任务过滤：{activeJobMeta ? activeJobMeta.jobName : '当前任务'}
            </StatusPill>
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
          <Tooltip
            title={
              filteredItems.length === 0
                ? '当前筛选条件下暂无可导出记录'
                : '按当前筛选口径（状态页签 / 任务 / 关键字）导出评审清单 Excel'
            }
          >
            <Button
              size="small"
              icon={<Download size={13} strokeWidth={1.8} />}
              loading={exportingExcel}
              disabled={filteredItems.length === 0}
              onClick={() => void handleExportExcel()}
            >
              导出 Excel 清单
            </Button>
          </Tooltip>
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
      footer={
        visibleSelectedTargets.length > 0 ? (
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'space-between',
              flexWrap: 'wrap',
              gap: 10,
            }}
          >
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
              已勾选{' '}
              <strong className="mono" style={{ color: 'var(--text-primary)' }}>
                {visibleSelectedTargets.length}
              </strong>{' '}
              个当前列表内的待确认 / AI待核字段（批量消标将完整保留各自原有批注）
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
                批量标为已确认 <span className="mono">({visibleSelectedTargets.length})</span>
              </Button>
            </Space>
          </div>
        ) : undefined
      }
    >
      {/* Top 4 KPI Summary Cards */}
      <div className="geist-kpi-grid" style={{ marginBottom: 14 }}>
        <KpiCard
          label={isSingleJobScoped ? '待确认字段（当前任务）' : '待确认字段数'}
          value={data ? displayPendingCount.toLocaleString() : '-'}
          sub={
            isSingleJobScoped
              ? `单任务统计 · 全项目共 ${projectPendingCount.toLocaleString()} 列`
              : '人工标旗待业务/研发核对'
          }
          dotTone="amber"
          valueTone={displayPendingCount > 0 ? 'amber' : 'default'}
        />
        <KpiCard
          label={isSingleJobScoped ? 'AI待核字段（当前任务）' : 'AI待核字段数'}
          value={
            data ? (
              <span style={{ color: displayAiDraftCount > 0 ? 'var(--status-violet-text)' : undefined }}>
                {displayAiDraftCount.toLocaleString()}
              </span>
            ) : (
              '-'
            )
          }
          sub={
            isSingleJobScoped
              ? `单任务统计 · 全项目共 ${projectAiDraftCount.toLocaleString()} 列`
              : 'Excel / AI 生成待二次复核'
          }
          dotTone="violet"
        />
        <KpiCard
          label={isSingleJobScoped ? '含批注字段（当前任务）' : '含批注字段数'}
          value={data ? displayRemarkedCount.toLocaleString() : '-'}
          sub={
            isSingleJobScoped
              ? `单任务统计 · 全项目共 ${projectRemarkedCount.toLocaleString()} 列`
              : '含业务口径或临时说明备注'
          }
          dotTone="neutral"
        />
        <KpiCard
          label={isSingleJobScoped ? '当前任务审阅记录' : '涉及任务数'}
          value={
            data
              ? (isSingleJobScoped ? jobScopedItems.length : projectJobCount).toLocaleString()
              : '-'
          }
          sub={
            data
              ? isSingleJobScoped
                ? `全项目涉及 ${projectJobCount.toLocaleString()} 个任务 · 共 ${allItems.length.toLocaleString()} 条`
                : `全项目共 ${allItems.length.toLocaleString()} 条审阅/批注记录`
              : '正在聚合全项目字段审阅状态...'
          }
          dotTone="blue"
          valueTone={(isSingleJobScoped ? jobScopedItems.length : projectJobCount) > 0 ? 'blue' : 'default'}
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
            onChange={(v) => {
              setFilterTab(v as ReviewFilterTab);
              setSelectedKeys([]);
            }}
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
            style={{ width: 256 }}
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

      {/* Main List Table */}
      <Table<ProjectFieldReviewItem>
        size="small"
        rowKey={getItemKey}
        loading={loading}
        dataSource={filteredItems}
        scroll={{ x: 1060 }}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={
                allItems.length === 0
                  ? '当前项目暂无待确认标旗或字段批注，所有映射均已确认'
                  : isSingleJobScoped && jobScopedItems.length === 0
                    ? '当前筛选任务下暂无待确认字段或批注，已全部确认'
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
          preserveSelectedRowKeys: false,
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
            render: (_: unknown, r: ProjectFieldReviewItem) => {
              const isPendingTarget = !(r.targetCol || '').trim();
              const fullTitle = formatFullTargetTitle(r);
              const colDisplay = formatTargetColDisplay(r);
              return (
                <div style={{ minWidth: 0 }} title={fullTitle}>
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
                      color: isPendingTarget ? 'var(--status-amber-text)' : 'var(--text-primary)',
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                      maxWidth: 160,
                    }}
                  >
                    {colDisplay}
                  </div>
                </div>
              );
            },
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
            width: 92,
            render: (status: FieldReviewStatus) => (
              <div style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                {renderStatusPill(status)}
              </div>
            ),
          },
          {
            title: '批注说明 / 更新时间',
            key: 'remark',
            render: (_: unknown, r: ProjectFieldReviewItem) => (
              <div style={{ minWidth: 180 }}>
                {r.remark && r.remark.trim().length > 0 ? (
                  <ExpandableRemark text={r.remark} />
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
                    更新于 {formatReviewTimestamp(r.remarkUpdatedAt) || '-'}
                  </div>
                )}
              </div>
            ),
          },
          {
            title: '操作',
            key: 'actions',
            width: 252,
            align: 'right',
            render: (_: unknown, r: ProjectFieldReviewItem) => {
              const rowKey = getItemKey(r);
              const isBusy = resolvingKey === rowKey || batchResolving;
              const isPending = r.reviewStatus === 'PENDING' || r.reviewStatus === 'AI_DRAFT';
              return (
                <Space size={4} wrap={false}>
                  {isPending && (
                    <Tooltip title="就地标为已确认（完整保留原有批注）">
                      <Button
                        size="small"
                        loading={resolvingKey === rowKey}
                        disabled={isBusy && resolvingKey !== rowKey}
                        icon={<Check size={12} strokeWidth={2.2} />}
                        style={{
                          background: '#ecfdf5',
                          borderColor: '#a7f3d0',
                          color: '#059669',
                          fontWeight: 550,
                        }}
                        onClick={() => void handleQuickConfirm(r)}
                      >
                        已确认
                      </Button>
                    </Tooltip>
                  )}
                  <InlineRemarkPopover
                    item={r}
                    saving={resolvingKey === rowKey}
                    disabled={batchResolving || (resolvingKey !== null && resolvingKey !== rowKey)}
                    onSave={handleEditRemarkSave}
                  />
                  <Tooltip title={`跳转到映射编辑器并定位至 ${formatFullTargetTitle(r)}`}>
                    <Button
                      size="small"
                      disabled={batchResolving}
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
