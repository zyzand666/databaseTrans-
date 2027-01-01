import React, { useEffect, useMemo, useState } from 'react';
import { Button, Dropdown, Input, Modal, Popover, Space, Switch, Tooltip } from 'antd';
import {
  ArrowLeft,
  Check,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  CloudOff,
  Download,
  Edit3,
  Eye,
  GitMerge,
  History,
  Keyboard,
  Loader2,
  Lock,
  MoreHorizontal,
  Play,
  Power,
  Redo2,
  RefreshCw,
  Save,
  Search,
  Undo2,
  Upload as UploadIcon,
  X,
} from 'lucide-react';
import type { ColumnMeta, MappingJobDsl, MigBusinessModule, MigMappingJob, MigProject, ServerLintResult } from '../../types/migrator';
import type { VersionConflictPayload } from '../../api/collabApi';
import { FontScaleSwitcher, useFontScale } from '../../theme/FontScaleContext';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import { getModuleColorMeta } from '../modules/moduleColors';
import GlobalPresenceBar from '../collab/GlobalPresenceBar';
import type { MappingValidationIssue, MappingValidationSummary } from './mappingValidator';
import ValidationStatusPopover from './ValidationStatusPopover';

export interface EditorTopBarProps {
  project: MigProject;
  businessModule?: MigBusinessModule | null;
  job: MigMappingJob;
  allJobs: MigMappingJob[];
  dsl: MappingJobDsl;
  liveMappingTopology: { label: string; tone: PillTone };
  autoSaveStatus: 'saved' | 'dirty' | 'saving' | 'draft_only';
  autoSaveEnabled: boolean;
  autoSaveReason: string;
  lastSavedAt: string | null;
  lastSaveKind: 'auto' | 'manual' | null;
  historyMeta: { canUndo: boolean; canRedo: boolean; undoCount: number; redoCount: number };
  metaRefreshing: boolean;
  metaLoading?: boolean;
  validationOpen: boolean;
  validationSummary: MappingValidationSummary;
  targetColsMap: Record<string, ColumnMeta[]>;
  exportingCurrentJob: boolean;
  saving: boolean;
  saveNotePopoverOpen: boolean;
  customChangeNote: string;
  runningCurrentJob: boolean;
  isDirty: boolean;
  mappingProgress: { mapped: number; total: number; missingRequired: number; percent: number };
  buildAutoChangeNote: (d: MappingJobDsl) => string;
  onBack: () => void;
  onNavigateModule?: (moduleId: string) => void;
  onSwitchJob: (targetJobId: string) => void;
  onUndo: () => void;
  onRedo: () => void;
  onRefreshMetadata: () => void;
  onValidationOpenChange: (open: boolean) => void;
  onLocateIssue: (issue: MappingValidationIssue) => void;
  onFillMissingNotNull: (targetIdx: number) => void;
  onQuickFixIssue: (issue: MappingValidationIssue) => void;
  onQuickFixAllSafe: () => void;
  onOpenSnapshots: () => void;
  onExportCurrentJob: () => void;
  onTriggerImportFile: () => void;
  dryRunSampleSize?: number;
  dryRunSampleOptions?: readonly number[];
  onChangeDryRunSampleSize?: (size: number) => void;
  onDryRun: (overrideSampleSize?: number) => void;
  onToggleAutoSave: (checked: boolean) => void;
  onSave: (noteOverride?: string) => void;
  onSaveNotePopoverChange: (open: boolean) => void;
  onChangeCustomNote: (val: string) => void;
  onRunCurrentJob: () => void;
  onRenameJob?: (nextName: string) => void;
  onToggleJobEnabled?: () => void;
  togglingEnabled?: boolean;
  navigating?: boolean;
  onDraftBadgeClick?: () => void;
  serverLintResult?: ServerLintResult | null;
  serverLintLoading?: boolean;
  onRunServerLint?: () => void;
  onJumpToTargetCol?: (targetTable?: string, targetCol?: string) => void;
  onLocatePendingField?: (targetIdx: number, rowIdx: number, targetCol?: string) => void;
  onAddDependsOn?: (jobCodeOrId: string) => void;
  collabMode?: 'EDIT' | 'READONLY_WATCH';
  versionConflict?: VersionConflictPayload | null;
  onOpenConflictMerge?: () => void;
  currentTargetTable?: string;
}

const EditorTopBar = React.memo(function EditorTopBar({
  project,
  businessModule,
  job,
  allJobs,
  dsl,
  liveMappingTopology,
  autoSaveStatus,
  autoSaveEnabled,
  autoSaveReason,
  lastSavedAt,
  lastSaveKind,
  historyMeta,
  metaRefreshing,
  metaLoading = false,
  validationOpen,
  validationSummary,
  targetColsMap,
  exportingCurrentJob,
  saving,
  saveNotePopoverOpen,
  customChangeNote,
  runningCurrentJob,
  isDirty,
  mappingProgress,
  buildAutoChangeNote,
  onBack,
  onNavigateModule,
  onSwitchJob,
  onUndo,
  onRedo,
  onRefreshMetadata,
  onValidationOpenChange,
  onLocateIssue,
  onFillMissingNotNull,
  onQuickFixIssue,
  onQuickFixAllSafe,
  onOpenSnapshots,
  onExportCurrentJob,
  onTriggerImportFile,
  dryRunSampleSize = 20,
  dryRunSampleOptions = [20, 50, 100, 200],
  onChangeDryRunSampleSize,
  onDryRun,
  onToggleAutoSave,
  onSave,
  onSaveNotePopoverChange,
  onChangeCustomNote,
  onRunCurrentJob,
  onRenameJob,
  onToggleJobEnabled,
  togglingEnabled = false,
  navigating = false,
  onDraftBadgeClick,
  serverLintResult,
  serverLintLoading = false,
  onRunServerLint,
  onJumpToTargetCol,
  onLocatePendingField,
  onAddDependsOn,
  collabMode = 'EDIT',
  versionConflict = null,
  onOpenConflictMerge,
  currentTargetTable,
}: EditorTopBarProps) {
  const isReadOnlyWatch = collabMode === 'READONLY_WATCH';
  const [jobSwitcherOpen, setJobSwitcherOpen] = useState(false);
  const [jobSwitchSearch, setJobSwitchSearch] = useState('');
  const [jobMetaOpen, setJobMetaOpen] = useState(false);
  const [renaming, setRenaming] = useState(false);
  const [renameDraft, setRenameDraft] = useState('');
  const [moreMenuOpen, setMoreMenuOpen] = useState(false);
  const [dryRunMenuOpen, setDryRunMenuOpen] = useState(false);
  const [shortcutsOpen, setShortcutsOpen] = useState(false);
  const { scale: fontScale } = useFontScale();
  const [viewportWidth, setViewportWidth] = useState<number>(() =>
    typeof window !== 'undefined' ? window.innerWidth : 1920
  );

  useEffect(() => {
    const onResize = () => setViewportWidth(window.innerWidth);
    window.addEventListener('resize', onResize, { passive: true });
    return () => window.removeEventListener('resize', onResize);
  }, []);

  const effectiveWidth =
    fontScale === 'large'
      ? viewportWidth - 180
      : fontScale === 'comfort'
        ? viewportWidth - 60
        : viewportWidth;
  const isCompactTopbar = effectiveWidth <= 1460;
  const businessModuleColor = businessModule ? getModuleColorMeta(businessModule.colorTone) : null;

  useEffect(() => {
    if (!shortcutsOpen) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setShortcutsOpen(false);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [shortcutsOpen]);

  const curJobIdx = useMemo(() => allJobs.findIndex((j) => j.id === job.id), [allJobs, job.id]);
  const prevJob = curJobIdx > 0 ? allJobs[curJobIdx - 1] : null;
  const nextJob = curJobIdx >= 0 && curJobIdx < allJobs.length - 1 ? allJobs[curJobIdx + 1] : null;

  const filteredSwitchJobs = useMemo(() => {
    const q = jobSwitchSearch.trim().toLowerCase();
    if (!q) return allJobs;
    return allJobs.filter(
      (j) =>
        (j.jobName || '').toLowerCase().includes(q) ||
        (j.jobCode || '').toLowerCase().includes(q)
    );
  }, [allJobs, jobSwitchSearch]);

  const progressColor =
    mappingProgress.missingRequired > 0
      ? 'var(--status-amber)'
      : mappingProgress.percent >= 100
        ? 'var(--status-green)'
        : 'var(--brand-primary)';

  const jobSwitcherContent = (
    <div style={{ width: 340, display: 'flex', flexDirection: 'column', gap: 8 }}>
      <Input
        size="small"
        allowClear
        autoFocus
        prefix={<Search size={12} color="var(--text-subtle)" />}
        placeholder={`快速切换同项目任务（共 ${allJobs.length} 个）...`}
        value={jobSwitchSearch}
        onChange={(e) => setJobSwitchSearch(e.target.value)}
      />
      <div style={{ maxHeight: 280, overflowY: 'auto', display: 'flex', flexDirection: 'column', gap: 3 }}>
        {filteredSwitchJobs.map((j) => {
          const isCurrent = j.id === job.id;
          const pendingCnt = j.pendingReviewFieldCount || 0;
          const remarkedCnt = j.remarkedFieldCount || 0;
          return (
            <button
              key={j.id}
              type="button"
              className={`job-switcher-item${isCurrent ? ' is-active' : ''}`}
              onClick={() => {
                setJobSwitcherOpen(false);
                setJobSwitchSearch('');
                if (!isCurrent) onSwitchJob(j.id);
              }}
            >
              <div style={{ minWidth: 0, flex: 1 }}>
                <div
                  style={{
                    fontWeight: isCurrent ? 600 : 500,
                    fontSize: 'var(--fs-sm)',
                    color: 'var(--text-primary)',
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                  }}
                >
                  {j.jobName}
                </div>
                <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                  {j.jobCode} · v{j.version}
                </div>
              </div>
              <div style={{ display: 'inline-flex', alignItems: 'center', gap: 4, flexShrink: 0 }}>
                {pendingCnt > 0 && (
                  <Tooltip
                    title={
                      remarkedCnt > 0
                        ? `${pendingCnt} 列待确认 · ${remarkedCnt} 列有批注备注`
                        : `${pendingCnt} 列待确认审阅`
                    }
                  >
                    <span style={{ display: 'inline-flex' }}>
                      <StatusPill tone="amber" mono style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
                        待核 {pendingCnt}
                      </StatusPill>
                    </span>
                  </Tooltip>
                )}
                {isCurrent && <StatusPill tone="blue">当前</StatusPill>}
                {j.enabled !== 1 && !isCurrent && <StatusPill tone="neutral">停用</StatusPill>}
              </div>
            </button>
          );
        })}
        {filteredSwitchJobs.length === 0 && (
          <div style={{ textAlign: 'center', padding: 16, fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
            未找到匹配任务
          </div>
        )}
      </div>
    </div>
  );

  return (
    <div
      className={`editor-topbar${isCompactTopbar ? ' is-compact' : ''}`}
      style={{ position: 'relative' }}
    >
      <div className="editor-topbar-left">
        <Button size="small" loading={navigating} icon={<ArrowLeft size={14} strokeWidth={1.8} />} onClick={onBack}>
          返回
        </Button>

        {allJobs.length > 1 && (
          <Space.Compact size="small">
            <Tooltip title={prevJob ? `上一张表：${prevJob.jobName} (Alt+[)` : '已是第一张表'}>
              <Button
                size="small"
                disabled={!prevJob || navigating}
                loading={navigating}
                aria-label="上一张表"
                icon={<ChevronLeft size={13} strokeWidth={2} />}
                onClick={() => prevJob && onSwitchJob(prevJob.id)}
              />
            </Tooltip>
            <Tooltip title={nextJob ? `下一张表：${nextJob.jobName} (Alt+])` : '已是最后一张表'}>
              <Button
                size="small"
                disabled={!nextJob || navigating}
                loading={navigating}
                aria-label="下一张表"
                icon={<ChevronRight size={13} strokeWidth={2} />}
                onClick={() => nextJob && onSwitchJob(nextJob.id)}
              />
            </Tooltip>
          </Space.Compact>
        )}

        <div className="editor-topbar-meta">
          {renaming ? (
            <div style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
              <Input
                size="small"
                autoFocus
                style={{ width: 220 }}
                maxLength={128}
                value={renameDraft}
                onChange={(e) => setRenameDraft(e.target.value)}
                onPressEnter={() => {
                  const trimmed = renameDraft.trim();
                  if (trimmed && trimmed !== (dsl.jobName || job.jobName) && onRenameJob) {
                    onRenameJob(trimmed);
                  }
                  setRenaming(false);
                }}
                onKeyDown={(e) => {
                  if (e.key === 'Escape') setRenaming(false);
                }}
              />
              <Tooltip title="确认修改 (Enter)">
                <Button
                  size="small"
                  type="primary"
                  aria-label="确认修改任务名称"
                  icon={<Check size={12} strokeWidth={2.2} />}
                  onClick={() => {
                    const trimmed = renameDraft.trim();
                    if (trimmed && trimmed !== (dsl.jobName || job.jobName) && onRenameJob) {
                      onRenameJob(trimmed);
                    }
                    setRenaming(false);
                  }}
                />
              </Tooltip>
              <Tooltip title="取消 (Esc)">
                <Button
                  size="small"
                  aria-label="取消修改任务名称"
                  icon={<X size={12} strokeWidth={2} />}
                  onClick={() => setRenaming(false)}
                />
              </Tooltip>
            </div>
          ) : (
            <div className="editor-job-title-wrap">
              <Popover
                open={jobSwitcherOpen}
                onOpenChange={(o) => {
                  setJobSwitcherOpen(o);
                  if (!o) setJobSwitchSearch('');
                }}
                trigger="click"
                placement="bottomLeft"
                content={jobSwitcherContent}
              >
                <button
                  type="button"
                  className="editor-job-switcher-btn"
                  title={`${businessModule ? `${businessModule.name} / ` : ''}${project.name} · ${liveMappingTopology.label}${
                    mappingProgress.total > 0
                      ? ` · 覆盖 ${mappingProgress.mapped}/${mappingProgress.total} (${mappingProgress.percent}%)`
                      : ''
                  } · 点击切换同项目其他任务，双击可原地重命名`}
                  onDoubleClick={(e) => {
                    if (!onRenameJob || isReadOnlyWatch) return;
                    e.stopPropagation();
                    setJobSwitcherOpen(false);
                    setRenameDraft(dsl.jobName || job.jobName || '');
                    setRenaming(true);
                  }}
                >
                  <span
                    style={{
                      flex: 1,
                      minWidth: 0,
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                      textAlign: 'left',
                    }}
                  >
                    {dsl.jobName || job.jobName}
                  </span>
                  {allJobs.length > 1 && (
                    <ChevronDown size={13} strokeWidth={2} color="var(--text-muted)" style={{ flexShrink: 0 }} />
                  )}
                </button>
              </Popover>
              {onRenameJob && !isReadOnlyWatch && (
                <Tooltip title="修改映射任务名称">
                  <button
                    type="button"
                    className="inline-rename-btn"
                    aria-label="修改映射任务名称"
                    onClick={() => {
                      setRenameDraft(dsl.jobName || job.jobName || '');
                      setRenaming(true);
                    }}
                  >
                    <Edit3 size={13} strokeWidth={1.9} />
                  </button>
                </Tooltip>
              )}
            </div>
          )}

          {/* Consolidated Task Overview & Enable Toggle Pill (replaces Module + Topology + Version + Enabled + Coverage pills) */}
          <Popover
            open={jobMetaOpen}
            onOpenChange={setJobMetaOpen}
            trigger="click"
            placement="bottomLeft"
            content={
              <div className="editor-job-meta-popover">
                <div className="editor-job-meta-pop-head">
                  <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>任务概览与状态</span>
                  <StatusPill tone="neutral" mono>v{job.version}</StatusPill>
                </div>
                <div className="editor-job-meta-pop-rows">
                  {businessModule && businessModuleColor && (
                    <div className="editor-job-meta-pop-row">
                      <span className="editor-job-meta-pop-k">所属模块</span>
                      <button
                        type="button"
                        onClick={() => {
                          setJobMetaOpen(false);
                          onNavigateModule?.(businessModule.id);
                        }}
                        style={{
                          display: 'inline-flex',
                          alignItems: 'center',
                          gap: 5,
                          padding: '2px 8px',
                          height: 22,
                          borderRadius: 999,
                          border: `1px solid ${businessModuleColor.border}`,
                          background: businessModuleColor.soft,
                          color: businessModuleColor.text,
                          fontSize: 'var(--fs-2xs)',
                          fontWeight: 550,
                          cursor: onNavigateModule ? 'pointer' : 'default',
                          lineHeight: 1,
                        }}
                      >
                        <span
                          style={{
                            width: 6,
                            height: 6,
                            borderRadius: '50%',
                            background: businessModuleColor.hex,
                            flexShrink: 0,
                          }}
                        />
                        <span>{businessModule.name}</span>
                      </button>
                    </div>
                  )}
                  <div className="editor-job-meta-pop-row">
                    <span className="editor-job-meta-pop-k">所属批次</span>
                    <span style={{ color: 'var(--text-primary)', fontWeight: 500, maxWidth: 180, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                      {project.name}
                    </span>
                  </div>
                  <div className="editor-job-meta-pop-row">
                    <span className="editor-job-meta-pop-k">映射拓扑</span>
                    <StatusPill tone={liveMappingTopology.tone}>{liveMappingTopology.label}</StatusPill>
                  </div>
                  {mappingProgress.total > 0 && (
                    <div className="editor-job-meta-pop-row">
                      <span className="editor-job-meta-pop-k">字段覆盖</span>
                      <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                        {mappingProgress.mapped}/{mappingProgress.total} ({mappingProgress.percent}%)
                        {mappingProgress.missingRequired > 0 && (
                          <span style={{ color: 'var(--status-amber-text)', marginLeft: 4 }}>
                            缺{mappingProgress.missingRequired}必填
                          </span>
                        )}
                      </span>
                    </div>
                  )}
                  <div className="editor-job-meta-pop-row">
                    <span className="editor-job-meta-pop-k">任务编码</span>
                    <span className="mono" style={{ color: 'var(--text-secondary)' }}>{job.jobCode}</span>
                  </div>
                </div>
                {onToggleJobEnabled && (
                  <div className="editor-job-meta-pop-footer">
                    <span style={{ color: 'var(--text-secondary)', fontWeight: 500 }}>任务启用状态</span>
                    <Button
                      size="small"
                      loading={togglingEnabled}
                      disabled={isReadOnlyWatch}
                      icon={<Power size={12} strokeWidth={2.1} />}
                      onClick={() => onToggleJobEnabled()}
                      style={
                        job.enabled === 1
                          ? {
                              background: 'var(--status-green-soft)',
                              borderColor: 'var(--status-green-border)',
                              color: 'var(--status-green-text)',
                            }
                          : undefined
                      }
                    >
                      {job.enabled === 1 ? '启用中（点击停用）' : '已停用（点击启用）'}
                    </Button>
                  </div>
                )}
              </div>
            }
          >
            <Tooltip
              open={jobMetaOpen ? false : undefined}
              title={`${businessModule ? `模块：${businessModule.name} · ` : ''}批次：${project.name} · ${liveMappingTopology.label}${
                mappingProgress.total > 0
                  ? ` · 覆盖 ${mappingProgress.mapped}/${mappingProgress.total} (${mappingProgress.percent}%)`
                  : ''
              } · 点击查看概览或切换启停`}
            >
              <button
                type="button"
                className={`editor-meta-summary-pill${job.enabled === 1 ? ' is-enabled' : ' is-disabled'}${jobMetaOpen ? ' is-open' : ''}`}
                aria-label="查看任务概览与启停状态"
              >
                <span className="editor-meta-summary-dot" />
                <span className="mono" style={{ fontWeight: 600 }}>v{job.version}</span>
                <span style={{ opacity: 0.55 }}>·</span>
                <span>{job.enabled === 1 ? '启用' : '停用'}</span>
                <ChevronDown size={11} strokeWidth={2.1} style={{ opacity: 0.7 }} />
              </button>
            </Tooltip>
          </Popover>
        </div>

        {/* Always-visible autosave / dirty / conflict / meta-sync indicator OUTSIDE overflow:hidden */}
        <div
          className="editor-topbar-save-slot"
          style={{ flexShrink: 0, display: 'inline-flex', alignItems: 'center', gap: 6 }}
        >
          {metaLoading && (
            <Tooltip title="正在后台同步源库与目标库表结构，当前界面已就绪可直接编辑">
              <span className="editor-save-indicator is-saving">
                <Loader2 size={12} strokeWidth={2} className="geist-spin" />
                <span>同步结构</span>
              </span>
            </Tooltip>
          )}
          {versionConflict ? (
            <Tooltip
              title={`${versionConflict.updatedByName || '其他同事'} 已将本表保存至 v${versionConflict.latestVersion}，自动保存已暂停，点击打开语义级防覆盖合并`}
            >
              <button
                type="button"
                className="collab-conflict-pill"
                onClick={() => onOpenConflictMerge?.()}
              >
                <GitMerge size={12} strokeWidth={2.2} />
                <span>版本已过时 · 点击合并</span>
              </button>
            </Tooltip>
          ) : isReadOnlyWatch ? (
            <Tooltip title="当前处于只读围观模式，可在下方协作栏点击「请求接管」或「仍要并行编辑」">
              <span style={{ display: 'inline-flex' }}>
                <StatusPill tone="amber">
                  <Lock size={11} strokeWidth={2.2} />
                  <span>只读围观</span>
                </StatusPill>
              </span>
            </Tooltip>
          ) : (
            <>
              {autoSaveStatus === 'saving' && (
                <span className="editor-save-indicator is-saving">
                  <Loader2 size={12} strokeWidth={2} className="geist-spin" />
                  <span>保存中...</span>
                </span>
              )}
              {autoSaveStatus === 'dirty' && (
                <Tooltip
                  title={
                    autoSaveEnabled
                      ? '停顿 3 秒或每 30 秒将自动静默保存'
                      : '自动保存已关闭，请按 Ctrl+S 或点击右侧保存按钮'
                  }
                >
                  <span className="editor-save-indicator is-dirty">
                    <span
                      style={{
                        width: 6,
                        height: 6,
                        borderRadius: '50%',
                        background: 'var(--status-amber)',
                        display: 'inline-block',
                      }}
                    />
                    <span>未保存</span>
                  </span>
                </Tooltip>
              )}
              {autoSaveStatus === 'draft_only' && (
                <Tooltip
                  title={`${autoSaveReason || '暂未同步到服务端，已自动备份至浏览器本地草稿'}（点击查看校验详情或手动保存）`}
                >
                  <button
                    type="button"
                    className="editor-save-indicator is-draft editor-save-indicator-btn"
                    onClick={() => onDraftBadgeClick?.()}
                  >
                    <CloudOff size={12} strokeWidth={2} />
                    <span>本地草稿</span>
                  </button>
                </Tooltip>
              )}
              {autoSaveStatus === 'saved' && lastSavedAt && (
                <Tooltip title={`${lastSaveKind === 'auto' ? '已自动保存' : '已保存'}于 ${lastSavedAt}`}>
                  <span className="editor-save-indicator is-saved">
                    <Check size={12} strokeWidth={2.2} />
                    <span className="mono">{lastSavedAt}</span>
                  </span>
                </Tooltip>
              )}
            </>
          )}
        </div>
      </div>

      {/* Right Streamlined Action Cluster */}
      <Space size={isCompactTopbar ? 4 : 6} wrap={false} style={{ flexShrink: 0 }}>
        <GlobalPresenceBar
          compact
          currentProjectId={project.id}
          currentJobId={job.id}
          currentJobCode={job.jobCode}
          currentTargetTable={currentTargetTable}
        />

        <Space.Compact size="small">
          <Tooltip
            title={
              isReadOnlyWatch
                ? '只读围观模式下不可撤销'
                : historyMeta.canUndo
                  ? `撤销上一步修改（Ctrl+Z，可撤销 ${historyMeta.undoCount} 步）`
                  : '暂无可撤销的修改'
            }
          >
            <Button
              size="small"
              disabled={!historyMeta.canUndo || isReadOnlyWatch}
              aria-label="撤销"
              icon={<Undo2 size={13} strokeWidth={1.9} />}
              onClick={onUndo}
            />
          </Tooltip>
          <Tooltip
            title={
              isReadOnlyWatch
                ? '只读围观模式下不可重做'
                : historyMeta.canRedo
                  ? `重做修改（Ctrl+Shift+Z，可重做 ${historyMeta.redoCount} 步）`
                  : '暂无可重做的修改'
            }
          >
            <Button
              size="small"
              disabled={!historyMeta.canRedo || isReadOnlyWatch}
              aria-label="重做"
              icon={<Redo2 size={13} strokeWidth={1.9} />}
              onClick={onRedo}
            />
          </Tooltip>
        </Space.Compact>

        <ValidationStatusPopover
          open={validationOpen}
          onOpenChange={onValidationOpenChange}
          summary={validationSummary}
          dsl={dsl}
          targetColsMap={targetColsMap}
          onLocateIssue={onLocateIssue}
          onFillMissingNotNull={onFillMissingNotNull}
          onQuickFixIssue={onQuickFixIssue}
          onQuickFixAllSafe={onQuickFixAllSafe}
          serverLintResult={serverLintResult}
          serverLintLoading={serverLintLoading}
          onRunServerLint={onRunServerLint}
          onJumpToTargetCol={onJumpToTargetCol}
          onLocatePendingField={onLocatePendingField}
          onAddDependsOn={onAddDependsOn}
        />

        <span className="editor-strip-sep" />

        <Space.Compact size="small">
          <Tooltip title={`抽取源库前 ${dryRunSampleSize} 条真实样本模拟转换并预演目标库约束`}>
            <Button
              size="small"
              className="editor-topbar-neutral-btn"
              icon={<Eye size={13} strokeWidth={1.9} color="var(--status-green)" />}
              onClick={() => onDryRun()}
            >
              <span>{isCompactTopbar ? '试跑' : '抽样试跑'}</span>
              <span className="mono editor-topbar-sample-badge">
                {dryRunSampleSize}
              </span>
            </Button>
          </Tooltip>
          <Dropdown
            open={dryRunMenuOpen}
            onOpenChange={setDryRunMenuOpen}
            trigger={['click']}
            placement="bottomRight"
            menu={{
              items: dryRunSampleOptions.map((size) => ({
                key: String(size),
                label: (
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      gap: 16,
                      minWidth: 112,
                    }}
                  >
                    <span>
                      试跑前 <span className="mono" style={{ fontWeight: 600 }}>{size}</span> 条
                    </span>
                    {dryRunSampleSize === size && (
                      <Check size={12} strokeWidth={2.4} color="var(--status-green-text)" />
                    )}
                  </div>
                ),
                onClick: () => {
                  setDryRunMenuOpen(false);
                  onChangeDryRunSampleSize?.(size);
                  onDryRun(size);
                },
              })),
            }}
          >
            <Tooltip
              title="选择抽样试跑条数（20 / 50 / 100 / 200）"
              open={dryRunMenuOpen ? false : undefined}
            >
              <Button
                size="small"
                className="editor-topbar-neutral-btn"
                aria-label="选择抽样试跑条数"
                style={{ paddingInline: 6 }}
                icon={<ChevronDown size={12} strokeWidth={2.1} color="var(--status-green-text)" />}
              />
            </Tooltip>
          </Dropdown>
        </Space.Compact>

        <Space.Compact size="small">
          <Tooltip
            title={
              isReadOnlyWatch
                ? '只读围观模式下禁止保存，请在下方协作条点击「请求接管」或「仍要并行编辑」'
                : versionConflict
                  ? '服务端版本已更新，点击合并冲突并保存'
                  : '立即保存并生成新历史版本快照（快捷键 Ctrl+S）'
            }
          >
            <Button
              size="small"
              type="primary"
              disabled={isReadOnlyWatch}
              icon={versionConflict ? <GitMerge size={13} strokeWidth={1.9} /> : <Save size={13} strokeWidth={1.8} />}
              loading={saving}
              onClick={() => {
                if (versionConflict && onOpenConflictMerge) {
                  onOpenConflictMerge();
                } else {
                  onSave();
                }
              }}
            >
              {versionConflict ? '合并保存' : isCompactTopbar ? '保存' : '保存版本'}
            </Button>
          </Tooltip>
          <Popover
            open={!isReadOnlyWatch && saveNotePopoverOpen}
            onOpenChange={(o) => {
              if (!isReadOnlyWatch) onSaveNotePopoverChange(o);
            }}
            trigger="click"
            placement="bottomRight"
            content={
              <div style={{ width: 290, display: 'flex', flexDirection: 'column', gap: 8 }}>
                <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)' }}>
                  自定义本次版本变更说明（选填）
                </div>
                <Input.TextArea
                  rows={2}
                  size="small"
                  value={customChangeNote}
                  onChange={(e) => onChangeCustomNote(e.target.value)}
                  placeholder={`留空将自动生成：${buildAutoChangeNote(dsl)}`}
                />
                <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 6 }}>
                  <Button size="small" onClick={() => onSaveNotePopoverChange(false)}>
                    取消
                  </Button>
                  <Button
                    size="small"
                    type="primary"
                    loading={saving}
                    onClick={() => onSave(customChangeNote)}
                  >
                    保存新版本
                  </Button>
                </div>
              </div>
            }
          >
            <Tooltip
              title={isReadOnlyWatch ? '只读围观模式下禁止保存' : '填写自定义变更说明后保存版本'}
              open={saveNotePopoverOpen ? false : undefined}
            >
              <Button
                size="small"
                type="primary"
                disabled={isReadOnlyWatch}
                aria-label="填写版本备注并保存"
                icon={<Edit3 size={12} strokeWidth={1.9} />}
              />
            </Tooltip>
          </Popover>
        </Space.Compact>

        <Tooltip
          title={
            job.enabled !== 1
              ? '当前任务已停用，点击可一键启用并立即执行本任务'
              : isDirty
                ? '将自动保存最新修改后，立即单独执行当前迁移任务并进入监控页'
                : '无需返回任务列表，立即单独执行当前迁移任务并进入监控页'
          }
        >
          <Button
            size="small"
            className="editor-topbar-neutral-btn"
            loading={runningCurrentJob}
            icon={<Play size={13} strokeWidth={2.1} color="var(--accent-blue)" />}
            onClick={onRunCurrentJob}
          >
            {isCompactTopbar ? '执行' : '执行任务'}
          </Button>
        </Tooltip>

        {/* Secondary Tools Consolidated Menu */}
        <Dropdown
          open={moreMenuOpen}
          onOpenChange={setMoreMenuOpen}
          trigger={['click']}
          placement="bottomRight"
          menu={{
            items: [
              {
                key: 'refresh-meta',
                label: metaRefreshing ? '正在刷新表结构...' : '刷新来源与目标表结构',
                icon: <RefreshCw size={13} strokeWidth={1.8} />,
                disabled: metaRefreshing,
                onClick: onRefreshMetadata,
              },
              {
                key: 'snapshots',
                label: '历史版本与语义 Diff',
                icon: <History size={13} strokeWidth={1.8} />,
                onClick: onOpenSnapshots,
              },
              { type: 'divider' },
              {
                key: 'export-job',
                label: exportingCurrentJob ? '正在导出任务...' : '导出当前任务 JSON',
                icon: <Download size={13} strokeWidth={1.8} />,
                disabled: exportingCurrentJob,
                onClick: onExportCurrentJob,
              },
              {
                key: 'import-job',
                label: '导入 JSON 套用到当前任务',
                icon: <UploadIcon size={13} strokeWidth={1.8} />,
                disabled: isReadOnlyWatch,
                onClick: onTriggerImportFile,
              },
              { type: 'divider' },
              {
                key: 'shortcuts',
                label: '键盘快捷键速查',
                icon: <Keyboard size={13} strokeWidth={1.8} />,
                onClick: () => {
                  setMoreMenuOpen(false);
                  setShortcutsOpen(true);
                },
              },
              {
                key: 'autosave',
                label: (
                  <div
                    style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 16 }}
                    onClick={(e) => e.stopPropagation()}
                  >
                    <span>静默自动保存（3s 防抖）</span>
                    <Switch size="small" checked={autoSaveEnabled} onChange={onToggleAutoSave} />
                  </div>
                ),
              },
              {
                key: 'fontscale',
                label: (
                  <div
                    style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12 }}
                    onClick={(e) => e.stopPropagation()}
                  >
                    <span>界面字号</span>
                    <FontScaleSwitcher />
                  </div>
                ),
              },
            ],
          }}
        >
          <Tooltip
            title="更多工具（刷新表结构 / 历史版本 / 导入导出 / 自动保存 / 字号）"
            open={moreMenuOpen ? false : undefined}
          >
            <Button
              size="small"
              loading={metaRefreshing || exportingCurrentJob}
              aria-label="更多工具"
              icon={<MoreHorizontal size={14} strokeWidth={1.9} />}
            />
          </Tooltip>
        </Dropdown>
      </Space>

      {/* Keyboard Shortcuts Modal (moved from topbar into More menu to save space) */}
      <Modal
        open={shortcutsOpen}
        onCancel={() => setShortcutsOpen(false)}
        footer={null}
        width={420}
        title={
          <Space size={8}>
            <Keyboard size={15} strokeWidth={1.9} color="var(--brand-primary)" />
            <span>编辑器快捷键速查</span>
          </Space>
        }
      >
        <div style={{ fontSize: 'var(--fs-xs)', display: 'flex', flexDirection: 'column', gap: 8, paddingTop: 4 }}>
          {[
            ['Ctrl + S', '立即保存新版本'],
            ['Ctrl + Z / Y', '撤销 / 重做（支持 30 步）'],
            ['Ctrl + F', '聚焦字段搜索框'],
            ['Alt + N', '新增映射行并聚焦'],
            ['Alt + [ / Alt + ]', '切换上一个 / 下一个任务'],
            ['Tab / Shift+Tab', '网格单元格向右 / 向左切换'],
            ['↑ / ↓ + Enter', '上下切行并激活单元格编辑'],
            ['Shift + 点击勾选', '批量区间勾选映射行'],
            ['Esc', '退出当前单元格编辑'],
          ].map(([k, desc]) => (
            <div
              key={k}
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                gap: 12,
                padding: '4px 0',
                borderBottom: '1px dashed var(--border-muted)',
              }}
            >
              <span style={{ color: 'var(--text-secondary)' }}>{desc}</span>
              <kbd
                className="mono"
                style={{
                  padding: '2px 6px',
                  borderRadius: 5,
                  border: '1px solid var(--border-strong)',
                  background: 'var(--bg-subtle)',
                  fontSize: 'var(--fs-2xs)',
                  whiteSpace: 'nowrap',
                  flexShrink: 0,
                }}
              >
                {k}
              </kbd>
            </div>
          ))}
        </div>
      </Modal>

      {/* Bottom 2px Mapping Completion Progress Hairline */}
      {mappingProgress.total > 0 && (
        <Tooltip
          title={`目标表字段覆盖率：${mappingProgress.mapped}/${mappingProgress.total} (${mappingProgress.percent}%)${
            mappingProgress.missingRequired > 0
              ? `，尚有 ${mappingProgress.missingRequired} 个必填列未映射`
              : '，全部必填列已覆盖'
          }`}
        >
          <div className="editor-topbar-progress-track">
            <div
              className="editor-topbar-progress-fill"
              style={{
                width: `${Math.min(100, mappingProgress.percent)}%`,
                background: progressColor,
              }}
            />
          </div>
        </Tooltip>
      )}
    </div>
  );
});

export default EditorTopBar;
