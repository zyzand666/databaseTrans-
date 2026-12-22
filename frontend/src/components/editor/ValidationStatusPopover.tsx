import React, { useMemo } from 'react';
import { Button, Popover, Space, Tooltip } from 'antd';
import { AlertCircle, AlertTriangle, ArrowUpRight, CheckCircle2, Flag, Link2, ShieldCheck, Sparkles, Wrench } from 'lucide-react';
import type { ColumnMeta, MappingJobDsl, ServerLintResult } from '../../types/migrator';
import type { MappingValidationIssue, MappingValidationSummary } from './mappingValidator';
import { countSafeBatchFixes, getQuickFixForIssue } from './quickFixEngine';

interface ValidationStatusPopoverProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  summary: MappingValidationSummary;
  dsl?: MappingJobDsl | null;
  targetColsMap?: Record<string, ColumnMeta[]>;
  onLocateIssue: (issue: MappingValidationIssue) => void;
  onFillMissingNotNull: (targetIdx: number) => void;
  onQuickFixIssue?: (issue: MappingValidationIssue) => void;
  onQuickFixAllSafe?: () => void;
  serverLintResult?: ServerLintResult | null;
  serverLintLoading?: boolean;
  onRunServerLint?: () => void;
  onJumpToTargetCol?: (targetTable?: string, targetCol?: string) => void;
  onLocatePendingField?: (targetIdx: number, rowIdx: number, targetCol?: string) => void;
  onAddDependsOn?: (jobCodeOrId: string) => void;
}

export default function ValidationStatusPopover({
  open,
  onOpenChange,
  summary,
  dsl = null,
  targetColsMap = {},
  onLocateIssue,
  onFillMissingNotNull,
  onQuickFixIssue,
  onQuickFixAllSafe,
  serverLintResult,
  serverLintLoading = false,
  onRunServerLint,
  onJumpToTargetCol,
  onLocatePendingField,
  onAddDependsOn,
}: ValidationStatusPopoverProps) {
  const { errors, warnings, issues } = summary;
  const errCount = errors.length;
  const warnCount = warnings.length;

  const serverErrCount = useMemo(() => {
    if (!serverLintResult) return 0;
    if (typeof serverLintResult.errorCount === 'number') return serverLintResult.errorCount;
    return serverLintResult.issues.filter((i) => (i.severity || '').toUpperCase() === 'ERROR').length;
  }, [serverLintResult]);

  const serverWarnCount = useMemo(() => {
    if (!serverLintResult) return 0;
    if (typeof serverLintResult.warnCount === 'number') return serverLintResult.warnCount;
    return serverLintResult.issues.filter((i) => (i.severity || '').toUpperCase() !== 'ERROR').length;
  }, [serverLintResult]);

  const totalErrCount = errCount + serverErrCount;
  const totalWarnCount = warnCount + serverWarnCount;

  const safeBatchCount = useMemo(
    () => (onQuickFixAllSafe ? countSafeBatchFixes(issues, dsl, targetColsMap) : 0),
    [issues, dsl, targetColsMap, onQuickFixAllSafe]
  );

  // Collect PENDING / AI_DRAFT fields from DSL (never counted into totalErrCount / totalWarnCount)
  const pendingReviewFields = useMemo(() => {
    if (!dsl || !Array.isArray(dsl.targets)) return [];
    const list: Array<{
      key: string;
      targetIdx: number;
      rowIdx: number;
      targetTable: string;
      rawTargetCol: string;
      targetCol: string;
      status: 'PENDING' | 'AI_DRAFT';
      remark: string;
    }> = [];
    dsl.targets.forEach((t, tIdx) => {
      const tableName = t.table || `目标表#${tIdx + 1}`;
      (t.fieldMappings || []).forEach((fm, rIdx) => {
        if (fm.reviewStatus === 'PENDING' || fm.reviewStatus === 'AI_DRAFT') {
          list.push({
            key: `pending_${tIdx}_${rIdx}_${fm.targetCol || rIdx}`,
            targetIdx: tIdx,
            rowIdx: rIdx,
            targetTable: tableName,
            rawTargetCol: fm.targetCol || '',
            targetCol: fm.targetCol || `第 ${rIdx + 1} 行`,
            status: fm.reviewStatus,
            remark: (fm.remark || '').trim(),
          });
        }
      });
    });
    return list;
  }, [dsl]);

  const pendingCount = pendingReviewFields.length;

  const pillToneClass = totalErrCount > 0 ? 'is-error' : totalWarnCount > 0 ? 'is-warning' : 'is-ok';

  const renderPendingReviewGroup = () => {
    if (pendingCount === 0) return null;
    return (
      <div className="fm-review-val-group">
        <div className="fm-review-val-head">
          <Flag size={13} strokeWidth={2} />
          <span>待确认字段提示（<span className="mono">{pendingCount}</span> 项，不阻断保存）</span>
        </div>
        <div className="fm-review-val-items">
          {pendingReviewFields.map((item) => {
            const canJump = Boolean(onLocatePendingField || onJumpToTargetCol);
            const handleJump = () => {
              if (onLocatePendingField) {
                onLocatePendingField(item.targetIdx, item.rowIdx, item.rawTargetCol || undefined);
              } else if (onJumpToTargetCol) {
                onJumpToTargetCol(item.targetTable, item.rawTargetCol || undefined);
              } else {
                return;
              }
              onOpenChange(false);
            };
            return (
              <div
                key={item.key}
                role={canJump ? 'button' : undefined}
                tabIndex={canJump ? 0 : undefined}
                className={`fm-review-val-item${item.status === 'AI_DRAFT' ? ' is-aidraft' : ''}`}
                style={canJump ? { cursor: 'pointer' } : undefined}
                onClick={canJump ? handleJump : undefined}
                onKeyDown={
                  canJump
                    ? (e) => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          handleJump();
                        }
                      }
                    : undefined
                }
              >
                <div className="val-issue-top">
                  <span className="fm-review-val-scope-wrap">
                    <span className="fm-review-val-scope mono" title={`${item.targetTable}.${item.targetCol}`}>
                      {item.targetTable}.{item.targetCol}
                    </span>
                    <span className={`fm-review-val-tag ${item.status === 'AI_DRAFT' ? 'is-aidraft' : 'is-pending'}`}>
                      {item.status === 'AI_DRAFT' ? 'AI待核' : '待确认'}
                    </span>
                  </span>
                  {canJump && (
                    <span className="val-issue-jump">
                      定位
                      <ArrowUpRight size={11} strokeWidth={2} />
                    </span>
                  )}
                </div>
                <div className="fm-review-val-remark">
                  {item.remark || '已标记待确认（暂未填写备注）'}
                </div>
              </div>
            );
          })}
        </div>
      </div>
    );
  };

  const renderIssueList = (list: MappingValidationIssue[], severity: 'error' | 'warning') => (
    <div className="val-issue-group">
      <div className={`val-issue-group-title is-${severity}`}>
        {severity === 'error' ? (
          <>
            <AlertCircle size={13} strokeWidth={2} />
            <span>阻断错误（{list.length} 项，保存版本/试跑前需修正）</span>
          </>
        ) : (
          <>
            <AlertTriangle size={13} strokeWidth={2} />
            <span>风险提醒（{list.length} 项，建议确认）</span>
          </>
        )}
      </div>
      <div className="val-issue-items">
        {list.map((issue) => {
          const quickFix = onQuickFixIssue ? getQuickFixForIssue(issue, dsl, targetColsMap) : null;
          return (
            <div
              key={issue.id}
              role="button"
              tabIndex={0}
              aria-label={`${severity === 'error' ? '错误' : '提醒'}：${issue.scopeLabel} - ${issue.title}`}
              className={`val-issue-item is-${severity}`}
              onClick={() => {
                onLocateIssue(issue);
                onOpenChange(false);
              }}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  onLocateIssue(issue);
                  onOpenChange(false);
                }
              }}
            >
              <div className="val-issue-top">
                <span className="val-issue-scope mono">{issue.scopeLabel}</span>
                <span className="val-issue-jump">
                  定位
                  <ArrowUpRight size={11} strokeWidth={2} />
                </span>
              </div>
              <div className="val-issue-title">{issue.title}</div>
              <div className="val-issue-detail">{issue.detail}</div>
              {issue.location.area === 'target_missing_not_null' && (
                <div style={{ marginTop: 6 }} onClick={(e) => e.stopPropagation()}>
                  <Button
                    size="small"
                    icon={<Sparkles size={11} strokeWidth={2} />}
                    onClick={() => {
                      onFillMissingNotNull(
                        issue.location.area === 'target_missing_not_null' ? issue.location.targetIdx : 0
                      );
                      onOpenChange(false);
                    }}
                  >
                    一键补齐缺失必填列
                  </Button>
                </div>
              )}
              {quickFix && onQuickFixIssue && (
                <div style={{ marginTop: 6 }} onClick={(e) => e.stopPropagation()}>
                  <Tooltip title={quickFix.description}>
                    <Button
                      size="small"
                      style={{
                        background: 'var(--accent-blue-soft)',
                        borderColor: 'var(--accent-blue-border)',
                        color: 'var(--accent-blue-text)',
                      }}
                      icon={<Wrench size={11} strokeWidth={2} />}
                      onClick={() => onQuickFixIssue(issue)}
                    >
                      一键修复：{quickFix.label}
                    </Button>
                  </Tooltip>
                </div>
              )}
            </div>
          );
        })}
      </div>
    </div>
  );

  const content = (
    <div className="val-popover-body">
      <div className="val-popover-head">
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
          <div style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
            映射配置实时体检
          </div>
          <Space size={6}>
            {onRunServerLint && (
              <Tooltip title="调用服务端深度校验：核验公式内 dict() 字典存在性、idLookup() 域与前置依赖 dependsOn、$ctx 声明及真实库表列">
                <Button
                  size="small"
                  loading={serverLintLoading}
                  icon={<ShieldCheck size={11} strokeWidth={2} />}
                  onClick={onRunServerLint}
                >
                  服务端联检
                </Button>
              </Tooltip>
            )}
            {safeBatchCount > 0 && onQuickFixAllSafe && (
              <Tooltip title="自动修复日期格式化、CHAR 去尾空格、SQL 语法误写、冲突清洗等零数据损耗问题（支持 Ctrl+Z 撤销）">
                <Button
                  size="small"
                  type="primary"
                  icon={<Wrench size={11} strokeWidth={2} />}
                  onClick={onQuickFixAllSafe}
                >
                  一键修复 ({safeBatchCount})
                </Button>
              </Tooltip>
            )}
          </Space>
        </div>
        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
          {totalErrCount === 0 && totalWarnCount === 0
            ? '所有结构、字段映射、必填约束与表达式检查均已通过。'
            : '点击任意问题即可定位，或直接点「一键修复」自动修正。'}
        </div>
      </div>

      {totalErrCount === 0 && totalWarnCount === 0 && (!serverLintResult || serverLintResult.issues.length === 0) ? (
        <>
          <div className="val-all-pass">
            <CheckCircle2 size={18} strokeWidth={2} color="var(--status-green)" />
            <span>
              {serverLintResult?.passed
                ? '前端静态校验 + 服务端深度语义联检均已通过'
                : '当前映射配置完整合规，可直接保存版本或抽样试跑'}
            </span>
          </div>
          {pendingCount > 0 && (
            <div className="val-popover-scroll" style={{ paddingTop: 0 }}>
              {renderPendingReviewGroup()}
            </div>
          )}
        </>
      ) : (
        <div className="val-popover-scroll">
          {errCount > 0 && renderIssueList(errors, 'error')}
          {renderPendingReviewGroup()}
          {warnCount > 0 && renderIssueList(warnings, 'warning')}
          {serverLintResult && serverLintResult.issues.length > 0 && (
            <div className="val-issue-group">
              <div className={`val-issue-group-title is-${serverErrCount > 0 ? 'error' : 'warning'}`}>
                <ShieldCheck size={13} strokeWidth={2} />
                <span>
                  服务端深度联检发现（{serverLintResult.issues.length} 项
                  {serverErrCount > 0 ? ` · ${serverErrCount} 错误` : ''}
                  {serverWarnCount > 0 ? ` · ${serverWarnCount} 提醒` : ''}
                  {serverLintResult.truncated && serverLintResult.totalIssueCount
                    ? `，已截断显示前 ${serverLintResult.issues.length} / 共 ${serverLintResult.totalIssueCount} 项`
                    : ''}
                  ）
                </span>
              </div>
              <div className="val-issue-items">
                {serverLintResult.issues.map((si, idx) => {
                  const isErr = (si.severity || '').toUpperCase() === 'ERROR';
                  const canJump = Boolean(onJumpToTargetCol && (si.targetTable || si.targetCol));
                  const locLabel = [si.targetTable, si.targetCol].filter(Boolean).join('.');
                  const handleJump = () => {
                    if (!canJump || !onJumpToTargetCol) return;
                    onJumpToTargetCol(si.targetTable, si.targetCol);
                    onOpenChange(false);
                  };
                  return (
                    <div
                      key={`srv_lint_${idx}`}
                      role={canJump ? 'button' : undefined}
                      tabIndex={canJump ? 0 : undefined}
                      className={`val-issue-item is-${isErr ? 'error' : 'warning'}`}
                      style={canJump ? { cursor: 'pointer' } : undefined}
                      onClick={canJump ? handleJump : undefined}
                      onKeyDown={
                        canJump
                          ? (e) => {
                              if (e.key === 'Enter' || e.key === ' ') {
                                e.preventDefault();
                                handleJump();
                              }
                            }
                          : undefined
                      }
                    >
                      <div className="val-issue-top">
                        <span className="val-issue-scope mono">
                          {si.code || 'SERVER_LINT'}
                          {locLabel ? ` · ${locLabel}` : ''}
                        </span>
                        {canJump && (
                          <span className="val-issue-jump">
                            定位
                            <ArrowUpRight size={11} strokeWidth={2} />
                          </span>
                        )}
                      </div>
                      <div className="val-issue-detail">{si.message}</div>
                      {si.suggestion && (
                        <div
                          style={{
                            marginTop: 4,
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-muted)',
                            lineHeight: 1.45,
                          }}
                        >
                          建议：{si.suggestion}
                        </div>
                      )}
                      {si.missingDependsOnJobId && onAddDependsOn && (
                        <div style={{ marginTop: 6 }} onClick={(e) => e.stopPropagation()}>
                          <Button
                            size="small"
                            style={{
                              background: 'var(--accent-blue-soft)',
                              borderColor: 'var(--accent-blue-border)',
                              color: 'var(--accent-blue-text)',
                            }}
                            icon={<Link2 size={11} strokeWidth={2} />}
                            onClick={() => onAddDependsOn(si.missingDependsOnJobId!)}
                          >
                            补齐前置依赖 ({si.missingDependsOnJobId})
                          </Button>
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  );

  const triggerAriaLabel =
    totalErrCount > 0
      ? `映射配置体检：${totalErrCount} 项错误${totalWarnCount > 0 ? `，${totalWarnCount} 项提醒` : ''}${pendingCount > 0 ? `，${pendingCount} 列待确认` : ''}，点击查看详情`
      : totalWarnCount > 0
        ? `映射配置体检：${totalWarnCount} 项提醒${pendingCount > 0 ? `，${pendingCount} 列待确认` : ''}，点击查看详情`
        : pendingCount > 0
          ? `映射配置体检：配置通过，${pendingCount} 列待确认，点击查看详情`
          : '映射配置体检：校验通过，点击查看详情';

  return (
    <Popover
      open={open}
      onOpenChange={onOpenChange}
      trigger="click"
      placement="bottomRight"
      styles={{ body: { padding: 0 } }}
      content={content}
    >
      <button type="button" className={`val-status-pill ${pillToneClass}`} aria-label={triggerAriaLabel}>
        {totalErrCount > 0 ? (
          <Space size={5}>
            <AlertCircle size={13} strokeWidth={2} />
            <span className="mono">{totalErrCount}</span>
            <span>项错误</span>
            {totalWarnCount > 0 && (
              <span style={{ opacity: 0.78 }}>
                · <span className="mono">{totalWarnCount}</span> 提醒
              </span>
            )}
            {pendingCount > 0 && (
              <span className="fm-review-val-pill-hint">
                · <span className="mono">{pendingCount}</span>待确认
              </span>
            )}
          </Space>
        ) : totalWarnCount > 0 ? (
          <Space size={5}>
            <AlertTriangle size={13} strokeWidth={2} />
            <span className="mono">{totalWarnCount}</span>
            <span>项提醒</span>
            {pendingCount > 0 && (
              <span className="fm-review-val-pill-hint">
                · <span className="mono">{pendingCount}</span>待确认
              </span>
            )}
          </Space>
        ) : pendingCount > 0 ? (
          <Space size={5}>
            <CheckCircle2 size={13} strokeWidth={2} />
            <span>配置通过</span>
            <span className="fm-review-val-pill-hint">
              · <span className="mono">{pendingCount}</span>列待确认
            </span>
          </Space>
        ) : (
          <Space size={5}>
            <CheckCircle2 size={13} strokeWidth={2} />
            <span>校验通过</span>
          </Space>
        )}
      </button>
    </Popover>
  );
}
