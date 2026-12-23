import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Button, Input, Popover, Segmented, Space, Tooltip } from 'antd';
import type { PopoverProps, TooltipProps } from 'antd';
import type { TextAreaRef } from 'antd/es/input/TextArea';
import { CheckCircle2, Clock, Flag, MessageSquareText, Sparkles } from 'lucide-react';
import type { FieldMappingSpec, FieldReviewStatus } from '../../types/migrator';
import {
  formatReviewTimestamp as formatReviewTimeDisplay,
  nowReviewTimestamp,
} from '../../utils/reviewTime';

export interface FieldReviewPatch {
  reviewStatus?: FieldReviewStatus;
  remark?: string;
  remarkUpdatedAt?: string;
}

export interface FieldReviewPopoverProps {
  fm: FieldMappingSpec;
  targetColLabel?: string;
  onChange: (patch: FieldReviewPatch) => void;
  children: React.ReactNode;
  placement?: PopoverProps['placement'];
  tooltip?: React.ReactNode;
  tooltipPlacement?: TooltipProps['placement'];
  onOpenChange?: (open: boolean) => void;
}

export const PENDING_TARGET_COL_DEFAULT_REMARK = '新表暂缺此列，待评估是否新增字段';

export const QUICK_REVIEW_PHRASES = [
  PENDING_TARGET_COL_DEFAULT_REMARK,
  '待业务确认口径',
  '待核对字典码值',
  '疑似废弃字段',
  '临时兜底方案',
] as const;

export function normalizeFieldReviewStatus(status?: FieldReviewStatus | string): FieldReviewStatus {
  const upper = (status || '').trim().toUpperCase();
  if (upper === 'PENDING') return 'PENDING';
  if (upper === 'AI_DRAFT') return 'AI_DRAFT';
  return 'CONFIRMED';
}

export function formatDisplayReviewTime(raw?: string): string {
  return formatReviewTimeDisplay(raw, false);
}

const FieldReviewPopover = React.memo(function FieldReviewPopover({
  fm,
  targetColLabel,
  onChange,
  children,
  placement = 'bottomRight',
  tooltip,
  tooltipPlacement,
  onOpenChange,
}: FieldReviewPopoverProps) {
  const origStatus = normalizeFieldReviewStatus(fm.reviewStatus);
  const origRemark = fm.remark || '';

  const [open, setOpen] = useState(false);
  const [draftStatus, setDraftStatus] = useState<FieldReviewStatus>(origStatus);
  const [draftRemark, setDraftRemark] = useState<string>(origRemark);
  const textAreaRef = useRef<TextAreaRef | null>(null);

  const syncDraftOnOpen = useCallback(() => {
    const currentStatus = normalizeFieldReviewStatus(fm.reviewStatus);
    const currentRemark = fm.remark || '';
    // For untouched normal fields (CONFIRMED with no remark), default to PENDING so users can click -> type -> Ctrl+Enter to flag
    const smartInitialStatus: FieldReviewStatus =
      currentStatus === 'CONFIRMED' && !currentRemark.trim() ? 'PENDING' : currentStatus;
    setDraftStatus(smartInitialStatus);
    setDraftRemark(currentRemark);
  }, [fm.reviewStatus, fm.remark]);

  const handleOpenChange = useCallback(
    (nextOpen: boolean) => {
      if (nextOpen) {
        syncDraftOnOpen();
      }
      setOpen(nextOpen);
      onOpenChange?.(nextOpen);
    },
    [syncDraftOnOpen, onOpenChange]
  );

  useEffect(() => {
    if (!open) return;
    const timer = window.setTimeout(() => {
      textAreaRef.current?.focus({ cursor: 'end' });
    }, 50);
    return () => window.clearTimeout(timer);
  }, [open]);

  const commitSave = useCallback(
    (targetStatus: FieldReviewStatus, remarkVal: string) => {
      const trimmed = remarkVal.trim();
      const prevStatus = normalizeFieldReviewStatus(fm.reviewStatus);
      const prevTrimmed = (fm.remark || '').trim();
      const changed = targetStatus !== prevStatus || trimmed !== prevTrimmed;
      if (!changed) {
        setOpen(false);
        onOpenChange?.(false);
        return;
      }
      const shouldKeepTimestamp = Boolean(trimmed) || targetStatus !== 'CONFIRMED';

      onChange({
        reviewStatus: targetStatus,
        remark: trimmed || undefined,
        remarkUpdatedAt: shouldKeepTimestamp ? nowReviewTimestamp() : undefined,
      });
      setOpen(false);
      onOpenChange?.(false);
    },
    [fm.reviewStatus, fm.remark, onChange, onOpenChange]
  );

  const handleAppendPhrase = useCallback((phrase: string) => {
    setDraftRemark((prev) => {
      const trimmed = prev.trim();
      if (!trimmed) return phrase;
      if (trimmed.includes(phrase)) return prev;
      const next = `${trimmed}；${phrase}`;
      return next.length > 500 ? next.slice(0, 500) : next;
    });
    textAreaRef.current?.focus({ cursor: 'end' });
  }, []);

  const handleClearRemark = useCallback(() => {
    setDraftRemark('');
    textAreaRef.current?.focus();
  }, []);

  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        setOpen(false);
        onOpenChange?.(false);
        return;
      }
      if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') {
        e.preventDefault();
        e.stopPropagation();
        commitSave(draftStatus, draftRemark);
      }
    },
    [commitSave, draftStatus, draftRemark, onOpenChange]
  );

  const showAiDraftOption = origStatus === 'AI_DRAFT' || draftStatus === 'AI_DRAFT';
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

  const displayCol = targetColLabel || fm.targetCol || '未指定目标列';
  const showSaveAndConfirm = draftStatus === 'PENDING' || draftStatus === 'AI_DRAFT';

  const content = (
    <div
      className="fm-review-popover"
      onClick={(e) => e.stopPropagation()}
      onMouseDown={(e) => e.stopPropagation()}
      onKeyDown={handleKeyDown}
    >
      {/* Header: Field Name + Updated Time */}
      <div className="fm-review-popover-head">
        <div className="fm-review-popover-title-wrap">
          {draftStatus === 'PENDING' ? (
            <Flag size={13} strokeWidth={2.1} color="var(--status-amber-text)" style={{ flexShrink: 0 }} />
          ) : draftStatus === 'AI_DRAFT' ? (
            <Sparkles size={13} strokeWidth={2.1} color="var(--status-violet-text)" style={{ flexShrink: 0 }} />
          ) : (
            <MessageSquareText size={13} strokeWidth={2} color="var(--text-secondary)" style={{ flexShrink: 0 }} />
          )}
          <span className="mono fm-review-popover-col" title={displayCol}>
            {displayCol}
          </span>
        </div>
        {fm.remarkUpdatedAt && (
          <span
            className="mono fm-review-popover-time"
            title={`最近更新：${formatDisplayReviewTime(fm.remarkUpdatedAt)}`}
          >
            <Clock size={10} strokeWidth={2} />
            <span>{formatDisplayReviewTime(fm.remarkUpdatedAt)}</span>
          </span>
        )}
      </div>

      {/* Review Status Segmented */}
      <Segmented
        size="small"
        block
        value={draftStatus}
        onChange={(v) => setDraftStatus(v as FieldReviewStatus)}
        options={segmentedOptions}
      />

      {/* Remark Textarea */}
      <div>
        <Input.TextArea
          ref={textAreaRef}
          rows={3}
          maxLength={500}
          showCount
          value={draftRemark}
          onChange={(e) => setDraftRemark(e.target.value)}
          placeholder="记录映射疑点、临时方案或业务口径说明..."
          style={{ fontSize: 'var(--fs-xs)', resize: 'none' }}
        />
      </div>

      {/* Quick Phrase Chips */}
      <div className="fm-review-phrases">
        {QUICK_REVIEW_PHRASES.map((phrase) => (
          <button
            key={phrase}
            type="button"
            className="fm-review-phrase-chip"
            onClick={() => handleAppendPhrase(phrase)}
          >
            + {phrase}
          </button>
        ))}
      </div>

      {/* Footer Actions */}
      <div className="fm-review-popover-foot">
        <Button
          size="small"
          type="text"
          disabled={!draftRemark}
          style={{ paddingInline: 4, color: draftRemark ? 'var(--text-muted)' : undefined }}
          onClick={handleClearRemark}
        >
          清空备注
        </Button>
        <Space size={6}>
          {showSaveAndConfirm && (
            <Button
              size="small"
              onClick={() => commitSave('CONFIRMED', draftRemark)}
            >
              保存并标为已确认
            </Button>
          )}
          <Button
            size="small"
            type="primary"
            onClick={() => commitSave(draftStatus, draftRemark)}
          >
            保存
          </Button>
        </Space>
      </div>
    </div>
  );

  const triggerNode = tooltip ? (
    <Tooltip title={tooltip} placement={tooltipPlacement} open={open ? false : undefined}>
      {children}
    </Tooltip>
  ) : (
    children
  );

  return (
    <Popover
      open={open}
      onOpenChange={handleOpenChange}
      trigger="click"
      placement={placement}
      destroyOnHidden
      content={content}
    >
      {triggerNode}
    </Popover>
  );
});

export default FieldReviewPopover;
