import React, { Suspense, lazy, useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Alert,
  Button,
  Card,
  Drawer,
  Dropdown,
  Empty,
  Input,
  Modal,
  Popconfirm,
  Popover,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  Check,
  CheckCircle2,
  ChevronDown,
  ClipboardCheck,
  Copy,
  Database,
  Download,
  FileSpreadsheet,
  Flag,
  GitBranch,
  Layers,
  Link2,
  MessageSquareText,
  MoreHorizontal,
  Pencil,
  Play,
  Plus,
  PowerOff,
  RefreshCw,
  RotateCcw,
  ScanEye,
  Search,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Trash2,
  Upload as UploadIcon,
  X,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  MappingJobDsl,
  MigMappingJob,
  MigProject,
  TableCoverageReport,
  TruncateTargetHit,
} from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import { downloadJsonFile, sanitizeDownloadFileName } from '../../utils/jobPortability';
import { matchesFuzzyFields } from '../ui/MetaSelectOptions';
import type { CreateJobPrefill } from './CreateJobModal';
import '../../styles/workspace-ux.css';

const DagCanvasDrawer = lazy(() => import('./DagCanvasDrawer'));
const CreateJobModal = lazy(() => import('./CreateJobModal'));
const BatchConfigModal = lazy(() => import('./BatchConfigModal'));
const BatchLintDrawer = lazy(() => import('./BatchLintDrawer'));
const BatchGenerateModal = lazy(() => import('./BatchGenerateModal'));
const CoverageAuditDrawer = lazy(() => import('./CoverageAuditDrawer'));
const FieldReviewTrackerDrawer = lazy(() => import('./FieldReviewTrackerDrawer'));
const DdlMigrationModal = lazy(() => import('./DdlMigrationModal'));
const ExcelMappingModal = lazy(() => import('./ExcelMappingModal'));
const JobImportModal = lazy(() => import('./JobImportModal'));
const ImplicitFkDrawer = lazy(() => import('./ImplicitFkDrawer'));
const ProjectLineageDrawer = lazy(() => import('./ProjectLineageDrawer'));
const TruncateConfirmModal = lazy(() => import('./TruncateConfirmModal'));

let mappingEditorPrefetched = false;
function prefetchMappingEditor() {
  if (mappingEditorPrefetched) return;
  mappingEditorPrefetched = true;
  void import('../../pages/MappingEditorPage').catch(() => {
    mappingEditorPrefetched = false;
  });
}

const MAPPING_TONE: Record<string, PillTone> = {
  ONE_TO_ONE: 'neutral',
  N_TO_ONE: 'violet',
  ONE_TO_N: 'blue',
  M_TO_N: 'amber',
};

function formatMappingType(mt: string) {
  return mt
    .replace('ONE_TO_ONE', '单表迁移 (1:1)')
    .replace('N_TO_ONE', '多表合并 (N:1)')
    .replace('ONE_TO_N', '一表拆分 (1:N)')
    .replace('M_TO_N', '合表并拆分 (M:N)');
}

function extractSourceTargetSummary(j: MigMappingJob): {
  sourceLabel: string;
  targetLabels: string[];
} {
  if (j.sourceSummary || (Array.isArray(j.targetTables) && j.targetTables.length > 0)) {
    return {
      sourceLabel: j.sourceSummary || '',
      targetLabels: Array.isArray(j.targetTables) ? j.targetTables.filter(Boolean) : [],
    };
  }
  let sourceLabel = '';
  let targetLabels: string[] = [];
  if (j.dslJson) {
    try {
      const dsl: MappingJobDsl = JSON.parse(j.dslJson);
      if (dsl.source.mode === 'JOIN' && dsl.source.baseTable) {
        const joinNames = (dsl.source.joins || []).map((x) => x.table).filter(Boolean);
        sourceLabel = [dsl.source.baseTable.table, ...joinNames].join(' ⋈ ');
      } else if (dsl.source.mode === 'UNION') {
        const unionNames = (dsl.source.unionSources || []).map((u) => u.table).filter(Boolean);
        sourceLabel = unionNames.length > 0 ? unionNames.join(' ∪ ') : '多表 UNION';
      } else if (dsl.source.mode === 'CUSTOM_SQL') {
        sourceLabel = '自定义 SQL';
      } else if (dsl.source.baseTable) {
        sourceLabel = dsl.source.baseTable.table;
      }
      targetLabels = (dsl.targets || []).map((t) => t.table).filter(Boolean);
    } catch {
      // ignore invalid DSL JSON
    }
  } else if (j.jobName) {
    const arrowMatch = j.jobName.match(/^(.+?)\s*(?:->|→)\s*(.+)$/);
    if (arrowMatch) {
      sourceLabel = arrowMatch[1].trim();
      targetLabels = arrowMatch[2]
        .split(/[,，/]/)
        .map((s) => s.trim())
        .filter(Boolean);
    }
  }
  return { sourceLabel, targetLabels };
}

function getJobCleanSqlCounts(job: MigMappingJob): { preCount: number; postCount: number } {
  if (typeof job.preSqlCount === 'number' || typeof job.postSqlCount === 'number') {
    return {
      preCount: Math.max(0, job.preSqlCount ?? 0),
      postCount: Math.max(0, job.postSqlCount ?? 0),
    };
  }
  if (job.dslJson) {
    try {
      const dsl: MappingJobDsl = JSON.parse(job.dslJson);
      let preCount = 0;
      let postCount = 0;
      for (const t of dsl.targets || []) {
        for (const p of t.postSqls || []) {
          if (!p || p.enabled === false) continue;
          if ((p.phase || 'POST').toUpperCase() === 'PRE') {
            preCount += 1;
          } else {
            postCount += 1;
          }
        }
      }
      return { preCount, postCount };
    } catch {
      return { preCount: 0, postCount: 0 };
    }
  }
  return { preCount: 0, postCount: 0 };
}

function InteractivePillButton({
  onClick,
  className,
  children,
  style,
  ariaLabel,
}: {
  onClick: (e: React.MouseEvent<HTMLButtonElement>) => void;
  className?: string;
  children: React.ReactNode;
  style?: React.CSSProperties;
  ariaLabel?: string;
}) {
  const [hovered, setHovered] = useState(false);
  const [focusVisible, setFocusVisible] = useState(false);
  return (
    <button
      type="button"
      className={className}
      aria-label={ariaLabel}
      onClick={onClick}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => setHovered(false)}
      onFocus={(e) => {
        if (e.currentTarget.matches(':focus-visible')) setFocusVisible(true);
      }}
      onBlur={() => setFocusVisible(false)}
      style={{
        border: 'none',
        background: 'transparent',
        padding: 0,
        margin: 0,
        cursor: 'pointer',
        display: 'inline-flex',
        alignItems: 'center',
        borderRadius: 999,
        transition: 'filter 0.14s ease, box-shadow 0.14s ease, transform 0.12s ease',
        filter: hovered ? 'brightness(0.96)' : undefined,
        boxShadow: focusVisible
          ? '0 0 0 2px var(--accent-blue)'
          : hovered
            ? '0 0 0 1px var(--border-strong)'
            : undefined,
        outline: 'none',
        ...style,
      }}
    >
      {children}
    </button>
  );
}

function parseDependsOn(job: MigMappingJob): string[] {
  if (job.dependsOnJson) {
    try {
      const parsed = JSON.parse(job.dependsOnJson);
      if (Array.isArray(parsed)) {
        return parsed.filter((x): x is string => typeof x === 'string' && x.trim().length > 0);
      }
    } catch {
      // fallback to dslJson
    }
  }
  if (job.dslJson) {
    try {
      const dsl: MappingJobDsl = JSON.parse(job.dslJson);
      return Array.isArray(dsl.dependsOn) ? dsl.dependsOn.filter(Boolean) : [];
    } catch {
      return [];
    }
  }
  return [];
}

function wouldCreateCycleWithMap(
  depMap: Map<string, string[]>,
  dependentCode: string,
  prerequisiteCode: string
): boolean {
  if (dependentCode === prerequisiteCode) return true;
  const visited = new Set<string>();
  const stack = [prerequisiteCode];
  while (stack.length > 0) {
    const cur = stack.pop()!;
    if (cur === dependentCode) return true;
    if (visited.has(cur)) continue;
    visited.add(cur);
    const deps = depMap.get(cur) || [];
    for (const d of deps) {
      if (!visited.has(d)) stack.push(d);
    }
  }
  return false;
}

function computeWaveMap(list: MigMappingJob[]): Map<string, number> {
  const validCodes = new Set(list.map((j) => j.jobCode));
  const depsMap = new Map<string, string[]>();
  for (const j of list) {
    depsMap.set(
      j.jobCode,
      parseDependsOn(j).filter((d) => validCodes.has(d) && d !== j.jobCode)
    );
  }
  const waveMemo = new Map<string, number>();
  const calcWave = (code: string, visiting: Set<string>): number => {
    if (waveMemo.has(code)) return waveMemo.get(code)!;
    if (visiting.has(code)) return 1;
    visiting.add(code);
    const deps = depsMap.get(code) || [];
    let wave = 1;
    for (const d of deps) {
      wave = Math.max(wave, calcWave(d, visiting) + 1);
    }
    visiting.delete(code);
    waveMemo.set(code, wave);
    return wave;
  };
  for (const j of list) {
    calcWave(j.jobCode, new Set<string>());
  }
  return waveMemo;
}

function collectMissingDependencies(
  targetJobs: MigMappingJob[],
  allJobs: MigMappingJob[]
): { missingEnabled: MigMappingJob[]; missingDisabled: MigMappingJob[] } {
  const byCode = new Map(allJobs.map((j) => [j.jobCode, j]));
  const selectedCodes = new Set(targetJobs.map((j) => j.jobCode));
  const visited = new Set<string>(selectedCodes);
  const queue = targetJobs.map((j) => j.jobCode);
  const missingEnabled: MigMappingJob[] = [];
  const missingDisabled: MigMappingJob[] = [];

  while (queue.length > 0) {
    const curCode = queue.shift()!;
    const curJob = byCode.get(curCode);
    if (!curJob) continue;
    for (const depCode of parseDependsOn(curJob)) {
      if (visited.has(depCode)) continue;
      visited.add(depCode);
      const depJob = byCode.get(depCode);
      if (!depJob) continue;
      if (depJob.enabled === 1) missingEnabled.push(depJob);
      else missingDisabled.push(depJob);
      queue.push(depCode);
    }
  }
  return { missingEnabled, missingDisabled };
}

interface InlineDepsEditorProps {
  job: MigMappingJob;
  allJobs: MigMappingJob[];
  parsedDepMap: Map<string, string[]>;
  jobCodeToName: Map<string, string>;
  onSave: (job: MigMappingJob, nextDeps: string[]) => Promise<void>;
}

function InlineDepsEditor({
  job,
  allJobs,
  parsedDepMap,
  jobCodeToName,
  onSave,
}: InlineDepsEditorProps) {
  const currentDeps = useMemo(
    () => parsedDepMap.get(job.jobCode) ?? parseDependsOn(job),
    [parsedDepMap, job]
  );
  const [open, setOpen] = useState(false);
  const [draft, setDraft] = useState<string[]>(currentDeps);
  const [saving, setSaving] = useState(false);
  const [hovered, setHovered] = useState(false);
  const [focusVisible, setFocusVisible] = useState(false);

  const options = useMemo(() => {
    if (!open) return [];
    return allJobs
      .filter((candidate) => candidate.jobCode !== job.jobCode)
      .map((candidate) => {
        const cyclic = wouldCreateCycleWithMap(parsedDepMap, job.jobCode, candidate.jobCode);
        return {
          value: candidate.jobCode,
          label: cyclic
            ? `${candidate.jobName} (${candidate.jobCode}) [会形成循环]`
            : `${candidate.jobName} (${candidate.jobCode})`,
          disabled: cyclic,
        };
      });
  }, [open, allJobs, parsedDepMap, job.jobCode]);

  const handleOpenChange = (nextOpen: boolean) => {
    if (nextOpen) {
      setDraft(parsedDepMap.get(job.jobCode) ?? parseDependsOn(job));
    }
    setOpen(nextOpen);
  };

  const handleSave = async () => {
    for (const prereq of draft) {
      if (wouldCreateCycleWithMap(parsedDepMap, job.jobCode, prereq)) {
        message.error(`前置任务 ${jobCodeToName.get(prereq) || prereq} 会导致循环依赖`);
        return;
      }
    }
    setSaving(true);
    try {
      await onSave(job, draft);
      setOpen(false);
    } finally {
      setSaving(false);
    }
  };

  return (
    <Popover
      open={open}
      onOpenChange={handleOpenChange}
      trigger="click"
      placement="bottomLeft"
      title={
        <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 600 }}>
          编辑「{job.jobName}」的前置依赖
        </span>
      }
      content={
        <div style={{ width: 340 }}>
          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 8 }}>
            所选前置任务将优先执行，全部完成后再执行当前任务。
          </div>
          <Select
            mode="multiple"
            showSearch
            allowClear
            size="small"
            filterOption={(input, opt) => matchesFuzzyFields([opt?.label, opt?.value], input)}
            style={{ width: '100%' }}
            placeholder="搜索并选择前置依赖任务..."
            value={draft}
            onChange={(vals) => setDraft(vals)}
            options={options}
          />
          <div
            style={{
              display: 'flex',
              justifyContent: 'flex-end',
              gap: 6,
              marginTop: 10,
            }}
          >
            <Button size="small" onClick={() => setOpen(false)}>
              取消
            </Button>
            <Button size="small" type="primary" loading={saving} onClick={handleSave}>
              保存依赖
            </Button>
          </div>
        </div>
      }
    >
      <div
        role="button"
        tabIndex={0}
        onMouseEnter={() => setHovered(true)}
        onMouseLeave={() => setHovered(false)}
        onFocus={(e) => {
          if (e.currentTarget.matches(':focus-visible')) setFocusVisible(true);
        }}
        onBlur={() => setFocusVisible(false)}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            handleOpenChange(!open);
          }
        }}
        title="点击在线编辑前置依赖任务"
        style={{
          display: 'inline-flex',
          alignItems: 'center',
          flexWrap: 'wrap',
          gap: 4,
          maxWidth: '100%',
          overflow: 'hidden',
          cursor: 'pointer',
          padding: '1px 4px',
          marginLeft: -4,
          borderRadius: 6,
          background: hovered || open ? 'var(--bg-hover)' : 'transparent',
          outline: focusVisible ? '2px solid var(--accent-blue)' : 'none',
          outlineOffset: 1,
          transition: 'background-color 0.14s ease',
        }}
      >
        {currentDeps.length > 0 ? (
          currentDeps.map((d) => {
            const depLabel = jobCodeToName.get(d) || d;
            return (
              <StatusPill
                key={d}
                tone="neutral"
                style={{
                  maxWidth: 112,
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                  display: 'inline-flex',
                }}
              >
                <span
                  title={depLabel}
                  style={{
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                    minWidth: 0,
                  }}
                >
                  {depLabel}
                </span>
              </StatusPill>
            );
          })
        ) : (
          <span style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)', whiteSpace: 'nowrap' }}>
            无前置依赖
          </span>
        )}
        <Link2
          size={12}
          color={hovered || open ? 'var(--text-secondary)' : 'var(--text-subtle)'}
          style={{ marginLeft: 2, flexShrink: 0 }}
        />
      </div>
    </Popover>
  );
}

function parseIgnoredTablesFromConfig(globalConfigJson?: string): string[] {
  if (!globalConfigJson) return [];
  try {
    const parsed = JSON.parse(globalConfigJson) as Record<string, unknown>;
    const raw = parsed?.ignoredTables;
    if (!raw) return [];
    if (Array.isArray(raw)) {
      return raw.map((x) => String(x || '').trim()).filter((x) => x.length > 0);
    }
    if (typeof raw === 'object') {
      return Object.keys(raw as Record<string, unknown>)
        .map((k) => k.trim())
        .filter((k) => k.length > 0);
    }
  } catch {
    // ignore invalid json
  }
  return [];
}

const PENDING_BATCH_GEN_KEY = 'db_migrator_pending_batch_gen';
const OPEN_BATCH_GEN_EVENT = 'dbm:open-batch-gen';

interface Props {
  projectId?: string;
  project?: MigProject | null;
  targetDsName?: string;
  onBatchStarted: (batchId: string) => void;
  onJobsChanged?: () => void;
}

export default function DagOrchestrationTab({
  projectId,
  project = null,
  targetDsName,
  onBatchStarted,
  onJobsChanged,
}: Props) {
  const navigate = useNavigate();
  const resolvedProjectId = projectId || project?.id || '';
  const activeProject = project && project.id === resolvedProjectId ? project : null;

  const [jobs, setJobs] = useState<MigMappingJob[]>([]);
  const [jobsLoaded, setJobsLoaded] = useState(false);
  const jobsRef = useRef<MigMappingJob[]>([]);
  jobsRef.current = jobs;
  const [loading, setLoading] = useState(false);

  // Client-side instant filter & pagination state (all lightweight job summaries already loaded without dsl_json)
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [keywordInput, setKeywordInput] = useState('');
  const [mappingTypeFilter, setMappingTypeFilter] = useState<string | undefined>(undefined);
  const [enabledFilter, setEnabledFilter] = useState<number | undefined>(undefined);
  const [onlyNeedConfig, setOnlyNeedConfig] = useState(false);
  const [onlyPendingReview, setOnlyPendingReview] = useState(false);

  // Per-action loading states
  const [startingBatch, setStartingBatch] = useState(false);
  const [runningJobId, setRunningJobId] = useState<string | null>(null);
  const [togglingJobId, setTogglingJobId] = useState<string | null>(null);
  const [cloningJobId, setCloningJobId] = useState<string | null>(null);
  const [deletingJobId, setDeletingJobId] = useState<string | null>(null);
  const [exportingJobIds, setExportingJobIds] = useState<Set<string>>(() => new Set());
  const exportingJobIdsRef = useRef<Set<string>>(new Set());
  const [coverageRefreshTick, setCoverageRefreshTick] = useState(0);
  const [renamingJobId, setRenamingJobId] = useState<string | null>(null);
  const [renameJobDraft, setRenameJobDraft] = useState('');
  const [savingJobName, setSavingJobName] = useState(false);
  const [importModalOpen, setImportModalOpen] = useState(false);
  const [excelModalOpen, setExcelModalOpen] = useState(false);
  const [excelModalTab, setExcelModalTab] = useState<'import' | 'template'>('import');
  const [jobRecycleOpen, setJobRecycleOpen] = useState(false);
  const [deletedJobs, setDeletedJobs] = useState<MigMappingJob[]>([]);
  const [jobRecycleLoading, setJobRecycleLoading] = useState(false);
  const [restoringJobId, setRestoringJobId] = useState<string | null>(null);
  const [batchRestoringJobs, setBatchRestoringJobs] = useState(false);
  const [selectedDeletedJobIds, setSelectedDeletedJobIds] = useState<string[]>([]);
  const [jobRecycleKeyword, setJobRecycleKeyword] = useState('');

  // Lazy-mounted modal/drawer states
  const [createOpen, setCreateOpen] = useState(false);
  const [createPrefill, setCreatePrefill] = useState<CreateJobPrefill | null>(null);
  const [batchConfigOpen, setBatchConfigOpen] = useState(false);
  const [batchLintOpen, setBatchLintOpen] = useState(false);
  const [batchLintTargetIds, setBatchLintTargetIds] = useState<string[] | undefined>(undefined);
  const [batchLintNonce, setBatchLintNonce] = useState(0);

  const [ignoredSourceTables, setIgnoredSourceTables] = useState<string[]>(() =>
    parseIgnoredTablesFromConfig(activeProject?.globalConfigJson)
  );

  useEffect(() => {
    setIgnoredSourceTables(parseIgnoredTablesFromConfig(activeProject?.globalConfigJson));
  }, [activeProject?.globalConfigJson]);

  const loadDeletedJobs = useCallback(
    async (silent = false) => {
      if (!resolvedProjectId) return;
      if (!silent) setJobRecycleLoading(true);
      try {
        const list = await api.listDeletedJobs(resolvedProjectId);
        setDeletedJobs(list);
      } catch (e: unknown) {
        if (!silent) {
          message.error(e instanceof Error ? e.message : '加载映射任务回收站失败');
        }
      } finally {
        if (!silent) setJobRecycleLoading(false);
      }
    },
    [resolvedProjectId]
  );

  const [batchOpLoading, setBatchOpLoading] = useState<'enable' | 'disable' | 'delete' | 'export' | null>(null);

  // DAG canvas is tucked away in a lazy-loaded Drawer (0 KB ReactFlow on initial load)
  const [isDagCanvasVisible, setIsDagCanvasVisible] = useState(false);
  const [selectedJobIds, setSelectedJobIds] = useState<string[]>([]);
  const [depConfirm, setDepConfirm] = useState<{
    targetJobs: MigMappingJob[];
    missingEnabled: MigMappingJob[];
    missingDisabled: MigMappingJob[];
  } | null>(null);
  const [batchGenOpen, setBatchGenOpen] = useState(false);
  const [batchGenTargetTables, setBatchGenTargetTables] = useState<string[] | undefined>(undefined);
  const [ddlOpen, setDdlOpen] = useState(false);
  const [coverageOpen, setCoverageOpen] = useState(false);
  const [reviewTrackerOpen, setReviewTrackerOpen] = useState(false);
  const [reviewTrackerJobFilter, setReviewTrackerJobFilter] = useState<string | null>(null);
  const [pendingRunConfirm, setPendingRunConfirm] = useState<{
    jobIds?: string[];
    singleJobId?: string;
    execJobs: MigMappingJob[];
    affectedJobs: MigMappingJob[];
    totalPendingFields: number;
  } | null>(null);
  const [lineageOpen, setLineageOpen] = useState(false);
  const [implicitFkOpen, setImplicitFkOpen] = useState(false);
  const [toolsMenuOpen, setToolsMenuOpen] = useState(false);
  const [coverageSummary, setCoverageSummary] = useState<Pick<
    TableCoverageReport,
    'mappedCount' | 'totalSourceTables' | 'ignoredCount' | 'unmappedNonEmptyCount'
  > | null>(null);
  const [truncateGuard, setTruncateGuard] = useState<{
    jobIds?: string[];
    hits: TruncateTargetHit[];
  } | null>(null);

  const jobCodeToName = useMemo(
    () => new Map(jobs.map((j) => [j.jobCode, j.jobName])),
    [jobs]
  );

  const jobSummaryMap = useMemo(() => {
    const map = new Map<string, { sourceLabel: string; targetLabels: string[] }>();
    for (const j of jobs) {
      map.set(j.id, extractSourceTargetSummary(j));
    }
    return map;
  }, [jobs]);

  const { parsedDepMap, dependentsByJobCode } = useMemo(() => {
    const depMap = new Map<string, string[]>();
    const dependentsMap = new Map<string, MigMappingJob[]>();
    for (const j of jobs) {
      const deps = parseDependsOn(j);
      depMap.set(j.jobCode, deps);
      for (const dep of deps) {
        if (dep === j.jobCode) continue;
        const arr = dependentsMap.get(dep);
        if (arr) {
          arr.push(j);
        } else {
          dependentsMap.set(dep, [j]);
        }
      }
    }
    return { parsedDepMap: depMap, dependentsByJobCode: dependentsMap };
  }, [jobs]);

  const waveMap = useMemo(() => computeWaveMap(jobs), [jobs]);

  const openEditor = useCallback(
    (jobId: string) => {
      if (!resolvedProjectId) return;
      navigate(`/projects/${resolvedProjectId}/jobs/${jobId}/editor`);
    },
    [navigate, resolvedProjectId]
  );

  const handleOpenReviewTracker = useCallback((jobId: string | null = null) => {
    setToolsMenuOpen(false);
    setReviewTrackerJobFilter(jobId);
    setReviewTrackerOpen(true);
  }, []);

  const handleToggleSelectJob = useCallback((jobId: string) => {
    setSelectedJobIds((prev) =>
      prev.includes(jobId) ? prev.filter((id) => id !== jobId) : [...prev, jobId]
    );
  }, []);

  const handleJobsUpdatedFromDag = useCallback(
    (updater: (prev: MigMappingJob[]) => MigMappingJob[]) => {
      setJobs((prev) => {
        const next = updater(prev);
        jobsRef.current = next;
        return next;
      });
    },
    []
  );

  const persistJobDependsOn = useCallback(
    async (targetJob: MigMappingJob, nextDeps: string[], note: string) => {
      const nextDependsOnJson = JSON.stringify(nextDeps);
      const saved = await api.updateJob(
        targetJob.id,
        {
          id: targetJob.id,
          projectId: targetJob.projectId,
          jobCode: targetJob.jobCode,
          jobName: targetJob.jobName,
          enabled: targetJob.enabled,
          uiLayoutJson: targetJob.uiLayoutJson,
          dependsOnJson: nextDependsOnJson,
        },
        note,
        true
      );
      const updated = { ...saved, dslJson: undefined };
      const nextList = jobsRef.current.map((j) => (j.id === saved.id ? updated : j));
      jobsRef.current = nextList;
      setJobs(nextList);
      return updated;
    },
    []
  );

  const handleSaveInlineDeps = useCallback(
    async (job: MigMappingJob, nextDeps: string[]) => {
      try {
        await persistJobDependsOn(job, nextDeps, `表格编辑前置依赖 ${job.jobCode}`);
        message.success(`已更新「${job.jobName}」的前置依赖`);
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '更新前置依赖失败');
        throw e;
      }
    },
    [persistJobDependsOn]
  );

  const runBatchConfirmed = useCallback(
    async (jobIds?: string[], singleJobId?: string) => {
      if (!resolvedProjectId) return;
      if (singleJobId) setRunningJobId(singleJobId);
      else setStartingBatch(true);
      try {
        const isPartial = Array.isArray(jobIds) && jobIds.length > 0;
        const batch = await api.startBatch(resolvedProjectId, isPartial ? jobIds : undefined);
        message.success(
          isPartial
            ? `已发起自选执行 ${batch.batchNo}（共 ${jobIds.length} 个任务）`
            : `全量迁移执行 ${batch.batchNo} 已按依赖顺序开始运行！`
        );
        setDepConfirm(null);
        setTruncateGuard(null);
        onBatchStarted(batch.id);
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '发起执行失败');
      } finally {
        if (singleJobId) setRunningJobId(null);
        else setStartingBatch(false);
      }
    },
    [onBatchStarted, resolvedProjectId]
  );

  const executeBatch = useCallback(
    async (jobIds?: string[], singleJobId?: string, skipPendingReviewPrompt = false) => {
      if (!resolvedProjectId) return;
      const isPartial = Array.isArray(jobIds) && jobIds.length > 0;
      if (!skipPendingReviewPrompt) {
        const idSet = isPartial ? new Set(jobIds) : null;
        const execJobs = jobsRef.current.filter(
          (j) => j.enabled === 1 && (!idSet || idSet.has(j.id))
        );
        const affectedJobs = execJobs.filter((j) => (j.pendingReviewFieldCount || 0) > 0);
        const totalPendingFields = affectedJobs.reduce(
          (acc, j) => acc + (j.pendingReviewFieldCount || 0),
          0
        );
        if (totalPendingFields > 0) {
          setPendingRunConfirm({
            jobIds: isPartial ? jobIds : undefined,
            singleJobId,
            execJobs,
            affectedJobs,
            totalPendingFields,
          });
          return;
        }
      }
      if (singleJobId) setRunningJobId(singleJobId);
      else setStartingBatch(true);
      try {
        const hits = await api.checkTruncateTargets(resolvedProjectId, isPartial ? jobIds : undefined);
        if (hits.length > 0) {
          setDepConfirm(null);
          setTruncateGuard({ jobIds: isPartial ? jobIds : undefined, hits });
          if (singleJobId) setRunningJobId(null);
          else setStartingBatch(false);
          return;
        }
      } catch {
        // fallback: proceed to batch start if check fails
      }
      await runBatchConfirmed(jobIds, singleJobId);
    },
    [resolvedProjectId, runBatchConfirmed]
  );

  const requestRunJobs = useCallback(
    (jobIds: string[], singleJobId?: string) => {
      const currentJobs = jobsRef.current;
      const idSet = new Set(jobIds);
      const targetJobs = currentJobs.filter((j) => idSet.has(j.id) && j.enabled === 1);
      if (targetJobs.length === 0) {
        message.warning('所选任务均已停用，请先启用后再执行');
        return;
      }
      const { missingEnabled, missingDisabled } = collectMissingDependencies(targetJobs, currentJobs);
      if (missingEnabled.length === 0 && missingDisabled.length === 0) {
        void executeBatch(
          targetJobs.map((j) => j.id),
          singleJobId
        );
        return;
      }
      setDepConfirm({ targetJobs, missingEnabled, missingDisabled });
    },
    [executeBatch]
  );

  const handleRunSingle = useCallback(
    (jobId: string) => {
      requestRunJobs([jobId], jobId);
    },
    [requestRunJobs]
  );

  const loadJobsSeqRef = useRef(0);
  const loadJobs = useCallback(async () => {
    if (!resolvedProjectId) return;
    const seq = ++loadJobsSeqRef.current;
    setLoading(true);
    try {
      const list = await api.listJobs(resolvedProjectId);
      if (seq !== loadJobsSeqRef.current) return;
      setJobs(list);
      setJobsLoaded(true);
      const existingIds = new Set(list.map((j) => j.id));
      setSelectedJobIds((prev) => prev.filter((id) => existingIds.has(id)));
    } catch (e: unknown) {
      if (seq !== loadJobsSeqRef.current) return;
      message.error(e instanceof Error ? e.message : '加载映射任务失败');
    } finally {
      if (seq === loadJobsSeqRef.current) {
        setLoading(false);
      }
    }
  }, [resolvedProjectId]);

  useEffect(() => {
    setIsDagCanvasVisible(false);
    setToolsMenuOpen(false);
    setJobsLoaded(false);
    setJobs([]);
    setCoverageSummary(null);
    setPage(1);
    setKeywordInput('');
    setMappingTypeFilter(undefined);
    setEnabledFilter(undefined);
    setOnlyNeedConfig(false);
    setOnlyPendingReview(false);
    setReviewTrackerOpen(false);
    setReviewTrackerJobFilter(null);
    setPendingRunConfirm(null);
    setSelectedJobIds([]);
    void loadJobs();
  }, [resolvedProjectId, loadJobs]);

  useEffect(() => {
    if (!resolvedProjectId) return;
    const consumePending = (detail?: { projectId?: string; createdTables?: string[] }) => {
      let targetProjectId = detail?.projectId;
      let createdTables = detail?.createdTables;
      if (!targetProjectId) {
        try {
          const raw = sessionStorage.getItem(PENDING_BATCH_GEN_KEY);
          if (!raw) return;
          const parsed = JSON.parse(raw) as { projectId?: string; createdTables?: string[]; ts?: number };
          if (!parsed || parsed.projectId !== resolvedProjectId) return;
          if (typeof parsed.ts === 'number' && Date.now() - parsed.ts > 30000) {
            sessionStorage.removeItem(PENDING_BATCH_GEN_KEY);
            return;
          }
          targetProjectId = parsed.projectId;
          createdTables = Array.isArray(parsed.createdTables) ? parsed.createdTables : undefined;
        } catch {
          return;
        }
      }
      if (targetProjectId !== resolvedProjectId) return;
      try {
        sessionStorage.removeItem(PENDING_BATCH_GEN_KEY);
      } catch {
        // ignore storage errors
      }
      setBatchGenTargetTables(createdTables && createdTables.length > 0 ? createdTables : undefined);
      setBatchGenOpen(true);
    };

    consumePending();
    const handler = (ev: Event) => {
      const customEv = ev as CustomEvent<{ projectId?: string; createdTables?: string[] }>;
      consumePending(customEv.detail);
    };
    window.addEventListener(OPEN_BATCH_GEN_EVENT, handler);
    return () => window.removeEventListener(OPEN_BATCH_GEN_EVENT, handler);
  }, [resolvedProjectId]);

  const jobsCoverageKey = useMemo(() => {
    if (!jobsLoaded) return '';
    const enabledCountLocal = jobs.filter((j) => j.enabled === 1).length;
    return `${jobs.length}:${enabledCountLocal}:${coverageRefreshTick}`;
  }, [jobsLoaded, jobs, coverageRefreshTick]);

  // Cache-only lightweight badge check: never connects to remote source DB on workspace first paint
  useEffect(() => {
    if (!jobsCoverageKey || !resolvedProjectId) return;
    let active = true;
    api
      .getTableCoverage(resolvedProjectId, false, true, true)
      .then((r) => {
        if (!active) return;
        if (r && r.cached !== false) {
          setCoverageSummary({
            mappedCount: r.mappedCount,
            totalSourceTables: r.totalSourceTables,
            ignoredCount: r.ignoredCount,
            unmappedNonEmptyCount: r.unmappedNonEmptyCount,
          });
        } else {
          setCoverageSummary(null);
        }
      })
      .catch(() => {
        // non-blocking indicator
      });
    return () => {
      active = false;
    };
  }, [resolvedProjectId, jobsCoverageKey]);

  const handleOpenCreate = useCallback(() => {
    if (!activeProject) return;
    setToolsMenuOpen(false);
    setCreatePrefill(null);
    setCreateOpen(true);
  }, [activeProject]);

  const handleOpenCreateForTable = useCallback(
    (tableName: string, comment?: string) => {
      if (!activeProject) return;
      const baseName =
        comment && comment.trim().length > 0 && comment.trim().length <= 24
          ? `${comment.trim()}迁移`
          : `${tableName}迁移`;
      const uniqueName = jobsRef.current.some(
        (j) => j.jobName.trim().toLowerCase() === baseName.toLowerCase()
      )
        ? `${baseName}_${tableName}`
        : baseName;
      setCreatePrefill({
        jobName: uniqueName,
        sourceTable: tableName,
      });
      setCreateOpen(true);
    },
    [activeProject]
  );

  const handleStartRenameJob = useCallback((r: MigMappingJob) => {
    setRenamingJobId(r.id);
    setRenameJobDraft(r.jobName || '');
  }, []);

  const handleCancelRenameJob = useCallback(() => {
    if (savingJobName) return;
    setRenamingJobId(null);
    setRenameJobDraft('');
  }, [savingJobName]);

  const handleSaveRenameJob = useCallback(
    async (r: MigMappingJob) => {
      if (savingJobName) return;
      const trimmed = renameJobDraft.trim();
      if (!trimmed) {
        message.warning('映射任务名称不能为空');
        return;
      }
      if (trimmed === (r.jobName || '').trim()) {
        setRenamingJobId(null);
        return;
      }
      const dup = jobsRef.current.some(
        (j) => j.id !== r.id && (j.jobName || '').trim().toLowerCase() === trimmed.toLowerCase()
      );
      if (dup) {
        message.warning('当前批次下已存在同名映射任务，请更换其他名称');
        return;
      }
      setSavingJobName(true);
      try {
        const saved = await api.updateJob(
          r.id,
          {
            id: r.id,
            projectId: r.projectId,
            jobCode: r.jobCode,
            jobName: trimmed,
            enabled: r.enabled,
            dependsOnJson: r.dependsOnJson,
            uiLayoutJson: r.uiLayoutJson,
          },
          `重命名任务为 ${trimmed}`,
          false
        );
        const updated = { ...r, ...saved, jobName: saved.jobName || trimmed, dslJson: undefined };
        const nextList = jobsRef.current.map((j) => (j.id === r.id ? updated : j));
        jobsRef.current = nextList;
        setJobs(nextList);
        setRenamingJobId(null);
        onJobsChanged?.();
        message.success(`任务名称已修改为「${updated.jobName}」`);
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '修改任务名称失败');
      } finally {
        setSavingJobName(false);
      }
    },
    [onJobsChanged, renameJobDraft, savingJobName]
  );

  const handleToggleJobEnabled = useCallback(
    async (r: MigMappingJob, checked: boolean) => {
      if (!resolvedProjectId) return;
      const nextEnabled: 0 | 1 = checked ? 1 : 0;
      setTogglingJobId(r.id);
      const patchJob = (j: MigMappingJob) => (j.id === r.id ? { ...j, enabled: nextEnabled } : j);
      setJobs((prev) => {
        const next = prev.map(patchJob);
        jobsRef.current = next;
        return next;
      });
      try {
        await api.batchSetJobsEnabled(resolvedProjectId, [r.id], nextEnabled);
        message.success(checked ? `已启用任务「${r.jobName}」` : `已停用任务「${r.jobName}」`);
      } catch (e: unknown) {
        const revert = (j: MigMappingJob) => (j.id === r.id ? { ...j, enabled: r.enabled } : j);
        setJobs((prev) => {
          const next = prev.map(revert);
          jobsRef.current = next;
          return next;
        });
        message.error(e instanceof Error ? e.message : '更新任务启用状态失败');
      } finally {
        setTogglingJobId(null);
      }
    },
    [resolvedProjectId]
  );

  const handleCloneJob = useCallback(
    async (r: MigMappingJob) => {
      setCloningJobId(r.id);
      try {
        const cloned = await api.cloneJob(r.id);
        message.success(`已克隆任务「${cloned.jobName}」`);
        await loadJobs();
        onJobsChanged?.();
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '克隆映射任务失败');
      } finally {
        setCloningJobId(null);
      }
    },
    [loadJobs, onJobsChanged]
  );

  const handleOpenBatchConfig = useCallback(() => {
    if (selectedJobIds.length === 0) return;
    setBatchConfigOpen(true);
  }, [selectedJobIds.length]);

  const handleRunBatchLint = useCallback((targetJobIds?: string[]) => {
    setBatchLintTargetIds(targetJobIds && targetJobIds.length > 0 ? targetJobIds : undefined);
    setBatchLintNonce((n) => n + 1);
    setBatchLintOpen(true);
  }, []);

  const handleDeleteJob = useCallback(
    async (r: MigMappingJob) => {
      setDeletingJobId(r.id);
      try {
        await api.deleteJob(r.id, resolvedProjectId);
        message.success(`已将任务「${r.jobName}」移入回收站，可随时一键恢复`);
        setSelectedJobIds((prev) => prev.filter((id) => id !== r.id));
        await Promise.all([loadJobs(), loadDeletedJobs(true)]);
        onJobsChanged?.();
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '删除任务失败');
      } finally {
        setDeletingJobId(null);
      }
    },
    [loadDeletedJobs, loadJobs, onJobsChanged, resolvedProjectId]
  );

  const confirmDeleteJob = useCallback(
    (r: MigMappingJob) => {
      const dependentJobs = dependentsByJobCode.get(r.jobCode) || [];
      Modal.confirm({
        title: `确认将任务「${r.jobName}」移入回收站？`,
        content:
          dependentJobs.length > 0
            ? `提示：任务「${dependentJobs
                .slice(0, 3)
                .map((d) => d.jobName)
                .join('、')}${dependentJobs.length > 3 ? ` 等 ${dependentJobs.length} 个` : ''}」依赖本任务；移入回收站后可随时一键恢复。`
            : '移入回收站后将保留全部字段映射与历史快照，随时可在「回收站」一键恢复。',
        okText: '移入回收站',
        cancelText: '取消',
        okButtonProps: { danger: true },
        onOk: () => handleDeleteJob(r),
      });
    },
    [dependentsByJobCode, handleDeleteJob]
  );

  const handleRestoreJob = async (r: MigMappingJob) => {
    setRestoringJobId(r.id);
    try {
      const restored = await api.restoreJob(r.id);
      message.success(`已一键恢复映射任务「${restored.jobName}」`);
      setSelectedDeletedJobIds((prev) => prev.filter((id) => id !== r.id));
      await Promise.all([loadDeletedJobs(false), loadJobs()]);
      onJobsChanged?.();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '恢复映射任务失败');
    } finally {
      setRestoringJobId(null);
    }
  };

  const handleBatchRestoreJobs = async () => {
    if (!resolvedProjectId || selectedDeletedJobIds.length === 0) return;
    setBatchRestoringJobs(true);
    try {
      const res = await api.batchRestoreJobs(resolvedProjectId, selectedDeletedJobIds);
      message.success(`已一键恢复 ${res.restoredCount} 个映射任务`);
      setSelectedDeletedJobIds([]);
      await Promise.all([loadDeletedJobs(false), loadJobs()]);
      onJobsChanged?.();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量恢复映射任务失败');
    } finally {
      setBatchRestoringJobs(false);
    }
  };

  const handleBatchSetEnabled = async (enable: boolean) => {
    if (!resolvedProjectId) return;
    const idSet = new Set(selectedJobIds);
    const targets = jobs.filter((j) => idSet.has(j.id) && j.enabled !== (enable ? 1 : 0));
    if (targets.length === 0) {
      message.info(enable ? '所选任务均已处于启用状态' : '所选任务均已处于停用状态');
      return;
    }
    setBatchOpLoading(enable ? 'enable' : 'disable');
    const nextVal: 0 | 1 = enable ? 1 : 0;
    const targetIdList = targets.map((j) => j.id);
    const targetIdSet = new Set(targetIdList);
    try {
      const res = await api.batchSetJobsEnabled(resolvedProjectId, targetIdList, nextVal);
      setJobs((prev) => prev.map((x) => (targetIdSet.has(x.id) ? { ...x, enabled: nextVal } : x)));
      message.success(`已批量${enable ? '启用' : '停用'} ${res.updatedCount} 个任务`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : `批量${enable ? '启用' : '停用'}失败`);
    } finally {
      setBatchOpLoading(null);
    }
  };

  const handleBatchDelete = async () => {
    if (!resolvedProjectId || selectedJobIds.length === 0) return;
    setBatchOpLoading('delete');
    try {
      const res = await api.batchDeleteJobs(resolvedProjectId, selectedJobIds);
      setSelectedJobIds([]);
      await Promise.all([loadJobs(), loadDeletedJobs(true)]);
      onJobsChanged?.();
      message.success(`已将 ${res.deletedCount} 个映射任务移入回收站，可随时一键恢复`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量删除映射任务失败');
    } finally {
      setBatchOpLoading(null);
    }
  };

  const handleExportSingleJob = useCallback(async (r: MigMappingJob) => {
    if (exportingJobIdsRef.current.has(r.id)) return;
    exportingJobIdsRef.current.add(r.id);
    setExportingJobIds(new Set(exportingJobIdsRef.current));
    try {
      const bundle = await api.exportJob(r.id);
      const baseName = sanitizeDownloadFileName(r.jobName || r.jobCode || 'mapping_job');
      downloadJsonFile(bundle, `${baseName}_job.json`);
      const dictCount = bundle.dicts?.length || 0;
      message.success(
        dictCount > 0
          ? `已导出映射任务「${r.jobName}」（含 ${dictCount} 个关联字典）`
          : `已导出映射任务「${r.jobName}」`
      );
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导出映射任务失败');
    } finally {
      exportingJobIdsRef.current.delete(r.id);
      setExportingJobIds(new Set(exportingJobIdsRef.current));
    }
  }, []);

  const handleBatchExportJobs = async () => {
    if (!resolvedProjectId || selectedJobIds.length === 0) return;
    setBatchOpLoading('export');
    try {
      const bundle = await api.exportJobs(resolvedProjectId, selectedJobIds, true);
      const exportedCount = bundle.jobs?.length || selectedJobIds.length;
      let fileName: string;
      if (exportedCount === 1 && bundle.jobs?.[0]) {
        const first = bundle.jobs[0];
        fileName = `${sanitizeDownloadFileName(first.jobName || first.jobCode || 'mapping_job')}_job.json`;
      } else {
        fileName = `${sanitizeDownloadFileName(activeProject?.name || 'project')}_jobs_${exportedCount}.json`;
      }
      downloadJsonFile(bundle, fileName);
      const dictCount = bundle.dicts?.length || 0;
      message.success(
        dictCount > 0
          ? `已导出 ${exportedCount} 个映射任务 JSON（含 ${dictCount} 个关联字典）`
          : `已导出 ${exportedCount} 个映射任务 JSON`
      );
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量导出映射任务失败');
    } finally {
      setBatchOpLoading(null);
    }
  };

  const handleExportSingleJobExcel = useCallback(async (r: MigMappingJob) => {
    if (exportingJobIdsRef.current.has(r.id)) return;
    exportingJobIdsRef.current.add(r.id);
    setExportingJobIds(new Set(exportingJobIdsRef.current));
    try {
      const baseName = sanitizeDownloadFileName(r.jobName || r.jobCode || 'mapping_job');
      const fileName = await api.exportJobExcel(r.id, `${baseName}.xlsx`);
      message.success(`已导出映射任务 Excel：${fileName}`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导出映射任务 Excel 失败');
    } finally {
      exportingJobIdsRef.current.delete(r.id);
      setExportingJobIds(new Set(exportingJobIdsRef.current));
    }
  }, []);

  const handleBatchExportJobsExcel = async () => {
    if (!resolvedProjectId || selectedJobIds.length === 0) return;
    setBatchOpLoading('export');
    try {
      const fallback = `${sanitizeDownloadFileName(activeProject?.name || 'project')}_jobs_${selectedJobIds.length}.xlsx`;
      const fileName = await api.exportJobsExcel(resolvedProjectId, selectedJobIds, true, fallback);
      message.success(`已导出 ${selectedJobIds.length} 个映射任务到 Excel：${fileName}`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量导出映射任务 Excel 失败');
    } finally {
      setBatchOpLoading(null);
    }
  };

  const handleStartFullBatch = async () => {
    await executeBatch(undefined);
  };

  const enabledCount = useMemo(() => jobs.filter((j) => j.enabled === 1).length, [jobs]);
  const needConfigCount = useMemo(
    () => jobs.filter((j) => j.configStatus === 'NEED_TARGET' || j.configStatus === 'NEED_FIELDS').length,
    [jobs]
  );
  const { totalPendingReviewFields, jobsWithPendingReviewCount } = useMemo(() => {
    let total = 0;
    let jobCnt = 0;
    for (const j of jobs) {
      const cnt = j.pendingReviewFieldCount || 0;
      if (cnt > 0) {
        total += cnt;
        jobCnt += 1;
      }
    }
    return { totalPendingReviewFields: total, jobsWithPendingReviewCount: jobCnt };
  }, [jobs]);
  const selectedEnabledIds = useMemo(() => {
    const idSet = new Set(selectedJobIds);
    return jobs.filter((j) => idSet.has(j.id) && j.enabled === 1).map((j) => j.id);
  }, [jobs, selectedJobIds]);

  const sortedJobs = useMemo(() => {
    return [...jobs].sort((a, b) => {
      const timeCmp = (b.createdAt || '').localeCompare(a.createdAt || '');
      if (timeCmp !== 0) return timeCmp;
      if (a.id.length !== b.id.length) return b.id.length - a.id.length;
      return b.id.localeCompare(a.id);
    });
  }, [jobs]);

  const deferredKeywordInput = useDeferredValue(keywordInput);

  const filteredJobs = useMemo(() => {
    const q = deferredKeywordInput.trim();
    return sortedJobs.filter((j) => {
      if (mappingTypeFilter && j.mappingType !== mappingTypeFilter) return false;
      if (enabledFilter !== undefined && j.enabled !== enabledFilter) return false;
      if (onlyNeedConfig && j.configStatus !== 'NEED_TARGET' && j.configStatus !== 'NEED_FIELDS') return false;
      if (onlyPendingReview && !(j.pendingReviewFieldCount && j.pendingReviewFieldCount > 0)) return false;
      if (!q) return true;
      const summary = jobSummaryMap.get(j.id);
      const sourceLabel = summary?.sourceLabel || '';
      const targetLabels = summary?.targetLabels || [];
      return matchesFuzzyFields([j.jobName, j.jobCode, sourceLabel, ...targetLabels], q);
    });
  }, [
    sortedJobs,
    deferredKeywordInput,
    mappingTypeFilter,
    enabledFilter,
    onlyNeedConfig,
    onlyPendingReview,
    jobSummaryMap,
  ]);

  const effectivePage = useMemo(() => {
    const maxPage = Math.max(1, Math.ceil(filteredJobs.length / pageSize));
    return Math.min(page, maxPage);
  }, [filteredJobs.length, page, pageSize]);

  const pagedJobs = useMemo(() => {
    const start = (effectivePage - 1) * pageSize;
    return filteredJobs.slice(start, start + pageSize);
  }, [filteredJobs, effectivePage, pageSize]);

  const tableColumns = useMemo<ColumnsType<MigMappingJob>>(
    () => [
      {
        title: '任务名称 / 编码',
        dataIndex: 'jobName',
        render: (v: string, r: MigMappingJob) => {
          const summary = jobSummaryMap.get(r.id);
          const sourceLabel = summary?.sourceLabel || '';
          const targetLabels = summary?.targetLabels || [];
          const isRenaming = renamingJobId === r.id;
          return (
            <div style={{ minWidth: 0 }}>
              {isRenaming ? (
                <div style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                  <Input
                    size="small"
                    autoFocus
                    style={{ flex: 1, minWidth: 140 }}
                    value={renameJobDraft}
                    disabled={savingJobName}
                    maxLength={128}
                    placeholder="输入新的任务名称"
                    onChange={(e) => setRenameJobDraft(e.target.value)}
                    onPressEnter={() => void handleSaveRenameJob(r)}
                    onKeyDown={(e) => {
                      if (e.key === 'Escape') handleCancelRenameJob();
                    }}
                  />
                  <Tooltip title="保存 (Enter)">
                    <Button
                      size="small"
                      type="primary"
                      loading={savingJobName}
                      aria-label="保存任务名称"
                      icon={<Check size={12} strokeWidth={2.2} />}
                      onClick={() => void handleSaveRenameJob(r)}
                    />
                  </Tooltip>
                  <Tooltip title="取消 (Esc)">
                    <Button
                      size="small"
                      disabled={savingJobName}
                      aria-label="取消重命名"
                      icon={<X size={12} strokeWidth={2} />}
                      onClick={handleCancelRenameJob}
                    />
                  </Tooltip>
                </div>
              ) : (
                <div style={{ display: 'flex', alignItems: 'center', gap: 4, minWidth: 0 }}>
                  <div
                    title={`${v}（双击或点右侧铅笔图标重命名）`}
                    onDoubleClick={() => handleStartRenameJob(r)}
                    style={{
                      fontWeight: 600,
                      color: 'var(--text-primary)',
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                      cursor: 'text',
                    }}
                  >
                    {v}
                  </div>
                  <Tooltip title="修改任务名称">
                    <button
                      type="button"
                      className="inline-rename-btn"
                      aria-label={`修改任务 ${v} 名称`}
                      onClick={(e) => {
                        e.stopPropagation();
                        handleStartRenameJob(r);
                      }}
                    >
                      <Pencil size={12} strokeWidth={1.9} />
                    </button>
                  </Tooltip>
                </div>
              )}
              <div
                className="mono"
                style={{
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-muted)',
                  display: 'flex',
                  alignItems: 'center',
                  gap: 6,
                  marginTop: 2,
                  minWidth: 0,
                  overflow: 'hidden',
                }}
              >
                <span style={{ flexShrink: 0 }}>{r.jobCode}</span>
                {sourceLabel && targetLabels.length > 0 ? (
                  <Tooltip title={`${sourceLabel} → ${targetLabels.join(', ')}`}>
                    <span
                      style={{
                        color: 'var(--text-subtle)',
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                        minWidth: 0,
                        flex: '1 1 auto',
                      }}
                    >
                      · {sourceLabel} → {targetLabels.join(', ')}
                    </span>
                  </Tooltip>
                ) : sourceLabel && r.configStatus === 'NEED_TARGET' ? (
                  <Tooltip title={`${sourceLabel} → 待选目标表（请点击右侧「映射」选择目标表）`}>
                    <span
                      style={{
                        color: 'var(--status-amber-text)',
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                        minWidth: 0,
                        flex: '1 1 auto',
                      }}
                    >
                      · {sourceLabel} → 待选目标表
                    </span>
                  </Tooltip>
                ) : null}
              </div>
            </div>
          );
        },
      },
      {
        title: '迁移模式 / 策略',
        dataIndex: 'mappingType',
        width: 146,
        render: (t: string, r: MigMappingJob) => {
          const isTruncate = Boolean(
            r.preCleanModeSummary && r.preCleanModeSummary.toUpperCase().includes('TRUNCATE')
          );
          const { preCount: preSqlCount, postCount: postSqlCount } = getJobCleanSqlCounts(r);
          return (
            <Space size={[4, 4]} wrap>
              <StatusPill tone={MAPPING_TONE[t] || 'neutral'}>
                {formatMappingType(t)}
              </StatusPill>
              {r.configStatus === 'NEED_TARGET' && (
                <Tooltip title="尚未指定目标表，请点击右侧「映射」选择目标表并配置字段后启用">
                  <span>
                    <StatusPill tone="amber">待选目标表</StatusPill>
                  </span>
                </Tooltip>
              )}
              {r.configStatus === 'NEED_FIELDS' && (
                <Tooltip
                  title={
                    (r.mappedFieldCount ?? 0) > 0
                      ? '当前 1:N 多目标任务中仍有目标表未配置字段映射，请进入映射编辑器补齐后启用'
                      : '尚未配置任何字段映射（0 列），请进入映射编辑器完成字段配对后启用'
                  }
                >
                  <span>
                    <StatusPill tone="amber">
                      {(r.mappedFieldCount ?? 0) > 0 ? '待配字段 (存在空表)' : '待配字段 (0列)'}
                    </StatusPill>
                  </span>
                </Tooltip>
              )}
              {isTruncate && (
                <Tooltip title="该任务执行前将 TRUNCATE 清空目标表数据，请谨慎核对">
                  <span>
                    <StatusPill tone="amber" mono>
                      TRUNCATE
                    </StatusPill>
                  </span>
                </Tooltip>
              )}
              {r.incrementalEnabled && (
                <Tooltip title="已启用增量水位线同步（支持断点续传增量数据）">
                  <span>
                    <StatusPill tone="blue">增量</StatusPill>
                  </span>
                </Tooltip>
              )}
              {preSqlCount > 0 && (
                <Tooltip title={`该任务配置了 ${preSqlCount} 条已启用的迁前清洗 SQL（Pre-SQL），将在写入前执行`}>
                  <span>
                    <StatusPill tone="amber" mono>
                      <Sparkles size={10} strokeWidth={2} />
                      迁前SQL ×{preSqlCount}
                    </StatusPill>
                  </span>
                </Tooltip>
              )}
              {postSqlCount > 0 && (
                <Tooltip title={`该任务配置了 ${postSqlCount} 条已启用的迁后清洗 SQL（Post-SQL）`}>
                  <span>
                    <StatusPill tone="violet" mono>
                      <Sparkles size={10} strokeWidth={2} />
                      迁后SQL ×{postSqlCount}
                    </StatusPill>
                  </span>
                </Tooltip>
              )}
              {(r.pendingReviewFieldCount ?? 0) > 0 ? (
                <Tooltip
                  title={`该任务有 ${r.pendingReviewFieldCount} 个字段处于「待确认」状态${(r.remarkedFieldCount ?? 0) > 0 ? `，共 ${r.remarkedFieldCount} 条字段批注` : ''}，点击查看并就地消标`}
                >
                  <InteractivePillButton
                    ariaLabel={`查看任务 ${r.jobName} 的 ${r.pendingReviewFieldCount} 个待确认字段`}
                    onClick={(e) => {
                      e.stopPropagation();
                      handleOpenReviewTracker(r.id);
                    }}
                  >
                    <StatusPill tone="amber" mono>
                      <Flag size={10} strokeWidth={2.1} />
                      待确认 {r.pendingReviewFieldCount} 列
                    </StatusPill>
                  </InteractivePillButton>
                </Tooltip>
              ) : (r.remarkedFieldCount ?? 0) > 0 ? (
                <Tooltip title={`该任务有 ${r.remarkedFieldCount} 条字段备注，点击查看`}>
                  <InteractivePillButton
                    ariaLabel={`查看任务 ${r.jobName} 的 ${r.remarkedFieldCount} 条字段备注`}
                    onClick={(e) => {
                      e.stopPropagation();
                      handleOpenReviewTracker(r.id);
                    }}
                  >
                    <StatusPill tone="neutral" mono>
                      <MessageSquareText size={10} strokeWidth={1.9} />
                      {r.remarkedFieldCount}
                    </StatusPill>
                  </InteractivePillButton>
                </Tooltip>
              ) : null}
            </Space>
          );
        },
      },
      {
        title: '最近执行',
        key: 'lastRun',
        width: 112,
        render: (_: unknown, r: MigMappingJob) => {
          if (!r.lastRunStatus) {
            return <span style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)' }}>未执行</span>;
          }
          const st = r.lastRunStatus.toUpperCase();
          const tone: PillTone =
            st === 'SUCCESS'
              ? 'green'
              : st === 'RUNNING'
                ? 'blue'
                : st === 'PARTIAL_FAIL' || st === 'PAUSED'
                  ? 'amber'
                  : st === 'FAILED' || st === 'FUSED'
                    ? 'red'
                    : 'neutral';
          const label =
            st === 'SUCCESS'
              ? '已跑通'
              : st === 'RUNNING'
                ? '运行中'
                : st === 'FAILED' || st === 'FUSED'
                  ? '失败'
                  : st === 'PARTIAL_FAIL'
                    ? '部分失败'
                    : st;
          const rowsText =
            typeof r.lastWriteRows === 'number'
              ? `${r.lastWriteRows.toLocaleString()} 行`
              : null;
          const fullText = rowsText ? `${label} · ${rowsText}` : label;
          return (
            <Tooltip title={fullText}>
              <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-start', gap: 3, minWidth: 0 }}>
                <StatusPill tone={tone} dot pulse={st === 'RUNNING'} style={{ whiteSpace: 'nowrap' }}>
                  {label}
                </StatusPill>
                {rowsText && (
                  <span
                    className="mono"
                    style={{
                      fontSize: 'calc(var(--fs-xs) - 1px)',
                      color: 'var(--text-muted)',
                      whiteSpace: 'nowrap',
                      maxWidth: '100%',
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                    }}
                  >
                    {rowsText}
                  </span>
                )}
              </div>
            </Tooltip>
          );
        },
      },
      {
        title: '波次 / 前置依赖',
        key: 'waveAndDeps',
        width: 128,
        render: (_: unknown, r: MigMappingJob) => {
          const w = waveMap.get(r.jobCode) || 1;
          return (
            <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-start', gap: 3, minWidth: 0 }}>
              <StatusPill tone={w === 1 ? 'green' : 'blue'} mono style={{ whiteSpace: 'nowrap' }}>
                波次 {w}
              </StatusPill>
              <InlineDepsEditor
                job={r}
                allJobs={jobs}
                parsedDepMap={parsedDepMap}
                jobCodeToName={jobCodeToName}
                onSave={handleSaveInlineDeps}
              />
            </div>
          );
        },
      },
      {
        title: '版本 / 创建',
        dataIndex: 'createdAt',
        width: 108,
        render: (v: string | undefined, r: MigMappingJob) => {
          const full = v ? v.replace('T', ' ').slice(0, 19) : '-';
          const datePart = v ? full.slice(0, 10) : '-';
          const timePart = v ? full.slice(11, 16) : '';
          return (
            <Tooltip title={v ? `版本 v${r.version} · 创建于 ${full}` : `版本 v${r.version}`}>
              <div style={{ display: 'flex', flexDirection: 'column', lineHeight: 1.35 }}>
                <span
                  className="mono"
                  style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', whiteSpace: 'nowrap' }}
                >
                  {datePart}
                </span>
                <span
                  className="mono"
                  style={{ fontSize: 'calc(var(--fs-xs) - 1px)', color: 'var(--text-muted)', whiteSpace: 'nowrap' }}
                >
                  {timePart ? `${timePart} · v${r.version}` : `v${r.version}`}
                </span>
              </div>
            </Tooltip>
          );
        },
      },
      {
        title: '启用',
        dataIndex: 'enabled',
        width: 54,
        align: 'center',
        render: (v: number, r: MigMappingJob) => (
          <Tooltip title={v === 1 ? '已启用（点击停用）' : '已停用（点击启用）'}>
            <Switch
              className="job-enable-switch"
              size="small"
              checked={v === 1}
              loading={togglingJobId === r.id}
              onChange={(checked) => void handleToggleJobEnabled(r, checked)}
            />
          </Tooltip>
        ),
      },
      {
        title: '操作',
        key: 'actions',
        width: 192,
        align: 'right',
        className: 'dag-jobs-action-col',
        render: (_: unknown, r: MigMappingJob) => {
          const isExporting = exportingJobIds.has(r.id);
          const isBusy = cloningJobId === r.id || deletingJobId === r.id || isExporting;
          return (
            <div className="dag-jobs-action-group">
              <Tooltip
                title={
                  r.enabled === 1 ? '单独执行此任务' : '该任务已停用，请先启用后再执行'
                }
              >
                <span style={{ display: 'inline-flex' }}>
                  <Button
                    size="small"
                    disabled={r.enabled !== 1}
                    loading={runningJobId === r.id}
                    icon={<Play size={12} strokeWidth={2} />}
                    onClick={() => requestRunJobs([r.id], r.id)}
                  >
                    运行
                  </Button>
                </span>
              </Tooltip>
              <Tooltip title="配置字段映射与抽样预览">
                <Button
                  size="small"
                  icon={<Pencil size={12} strokeWidth={1.8} />}
                  onMouseEnter={prefetchMappingEditor}
                  onFocus={prefetchMappingEditor}
                  onClick={() => openEditor(r.id)}
                >
                  映射
                </Button>
              </Tooltip>
              <Dropdown
                trigger={['click']}
                placement="bottomRight"
                menu={{
                  items: [
                    {
                      key: 'clone',
                      icon: <Copy size={14} strokeWidth={1.8} />,
                      label: '克隆任务',
                      disabled: cloningJobId === r.id,
                      onClick: () => void handleCloneJob(r),
                    },
                    {
                      key: 'export-excel',
                      icon: <FileSpreadsheet size={14} strokeWidth={1.8} />,
                      label: '导出 Excel 映射表 (.xlsx)',
                      disabled: isExporting,
                      onClick: () => void handleExportSingleJobExcel(r),
                    },
                    {
                      key: 'export-json',
                      icon: <Download size={14} strokeWidth={1.8} />,
                      label: '导出原生 JSON',
                      disabled: isExporting,
                      onClick: () => void handleExportSingleJob(r),
                    },
                    { type: 'divider' },
                    {
                      key: 'delete',
                      danger: true,
                      icon: <Trash2 size={14} strokeWidth={1.8} />,
                      label: '移入回收站',
                      disabled: deletingJobId === r.id,
                      onClick: () => confirmDeleteJob(r),
                    },
                  ],
                }}
              >
                <Tooltip title="更多操作：克隆、导出、删除">
                  <Button
                    size="small"
                    loading={isBusy}
                    aria-label="更多任务操作"
                    icon={<MoreHorizontal size={14} strokeWidth={1.9} />}
                  />
                </Tooltip>
              </Dropdown>
            </div>
          );
        },
      },
    ],
    [
      cloningJobId,
      confirmDeleteJob,
      deletingJobId,
      exportingJobIds,
      handleCancelRenameJob,
      handleCloneJob,
      handleExportSingleJob,
      handleExportSingleJobExcel,
      handleOpenReviewTracker,
      handleSaveInlineDeps,
      handleSaveRenameJob,
      handleStartRenameJob,
      handleToggleJobEnabled,
      jobCodeToName,
      jobSummaryMap,
      jobs,
      openEditor,
      parsedDepMap,
      renameJobDraft,
      renamingJobId,
      requestRunJobs,
      runningJobId,
      savingJobName,
      togglingJobId,
      waveMap,
    ]
  );

  return (
    <Space direction="vertical" style={{ width: '100%' }} size={12}>
      <Card
        size="small"
        className="monitor-wrap-header-card"
        styles={{ body: { padding: 0 } }}
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <span style={{ fontWeight: 600, fontSize: 'var(--fs-base)', whiteSpace: 'nowrap' }}>
              映射任务清单
            </span>
            <StatusPill tone="neutral" mono>
              {enabledCount.toLocaleString()}/{jobs.length.toLocaleString()} 启用
            </StatusPill>
            {selectedJobIds.length > 0 && (
              <StatusPill tone="blue" mono>
                已选 {selectedJobIds.length} 项
              </StatusPill>
            )}
          </div>
        }
        extra={
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'flex-end',
              flexWrap: 'wrap',
              gap: 6,
            }}
          >
            <Tooltip title="刷新任务列表">
              <Button
                size="small"
                loading={loading}
                aria-label="刷新任务列表"
                icon={<RefreshCw size={13} strokeWidth={1.8} />}
                onClick={loadJobs}
              />
            </Tooltip>

            {jobs.length > 0 && (
              <Tooltip
                title={
                  totalPendingReviewFields > 0
                    ? `当前批次有 ${jobsWithPendingReviewCount} 个任务共 ${totalPendingReviewFields} 列处于「待确认」状态，点击集中核对与批量消标`
                    : '查看全项目字段映射「待确认」标旗与批注清单'
                }
              >
                <Button
                  size="small"
                  icon={
                    <Flag
                      size={13}
                      strokeWidth={1.9}
                      color={totalPendingReviewFields > 0 ? 'var(--status-amber-text)' : undefined}
                    />
                  }
                  onClick={() => handleOpenReviewTracker(null)}
                >
                  审阅清单
                  {totalPendingReviewFields > 0 && (
                    <span
                      className="mono"
                      style={{
                        marginLeft: 4,
                        color: 'var(--status-amber-text)',
                        fontWeight: 600,
                      }}
                    >
                      ({totalPendingReviewFields} 列)
                    </span>
                  )}
                </Button>
              </Tooltip>
            )}

            <Tooltip title="全链路血缘 X-Ray：按表或字段穿透查看来源去向与转换规则">
              <Button
                size="small"
                disabled={jobs.length === 0}
                icon={
                  <ScanEye
                    size={13}
                    strokeWidth={1.85}
                    color={jobs.length > 0 ? 'var(--brand-primary)' : undefined}
                  />
                }
                onClick={() => {
                  setToolsMenuOpen(false);
                  setLineageOpen(true);
                }}
              >
                血缘 X-Ray
              </Button>
            </Tooltip>

            <Dropdown
              trigger={['click']}
              placement="bottomRight"
              open={toolsMenuOpen}
              onOpenChange={setToolsMenuOpen}
              menu={{
                items: [
                  {
                    key: 'coverage',
                    icon: <ClipboardCheck size={14} strokeWidth={1.8} />,
                    disabled: !activeProject,
                    label: (
                      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 14 }}>
                        <span>迁库覆盖盘点</span>
                        {coverageSummary && (
                          <StatusPill tone={coverageSummary.unmappedNonEmptyCount > 0 ? 'amber' : 'green'} mono>
                            {coverageSummary.mappedCount}/
                            {Math.max(0, coverageSummary.totalSourceTables - coverageSummary.ignoredCount)}
                          </StatusPill>
                        )}
                      </div>
                    ),
                    onClick: () => {
                      setToolsMenuOpen(false);
                      if (activeProject) setCoverageOpen(true);
                    },
                  },
                  {
                    key: 'implicit-fk',
                    icon: <Link2 size={14} strokeWidth={1.8} />,
                    label: '隐式外键嗅探',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setImplicitFkOpen(true);
                    },
                  },
                  {
                    key: 'ddl',
                    icon: <Database size={14} strokeWidth={1.8} />,
                    disabled: !activeProject,
                    label: 'DDL 结构迁移（建表与索引）',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      if (activeProject) setDdlOpen(true);
                    },
                  },
                  {
                    key: 'batch-lint-all',
                    icon: <ShieldCheck size={14} strokeWidth={1.8} />,
                    label: '全量任务批量体检 (Lint)',
                    disabled: jobs.length === 0,
                    onClick: () => {
                      setToolsMenuOpen(false);
                      handleRunBatchLint();
                    },
                  },
                  {
                    key: 'dag-canvas',
                    icon: <GitBranch size={14} strokeWidth={1.8} />,
                    label: 'DAG 执行流程图',
                    disabled: jobs.length === 0,
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setIsDagCanvasVisible(true);
                    },
                  },
                  { type: 'divider' },
                  {
                    key: 'recycle',
                    icon: <Trash2 size={14} strokeWidth={1.8} />,
                    label: (
                      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 14 }}>
                        <span>映射任务回收站</span>
                        {deletedJobs.length > 0 && (
                          <StatusPill tone="neutral" mono>
                            {deletedJobs.length}
                          </StatusPill>
                        )}
                      </div>
                    ),
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setJobRecycleOpen(true);
                      setSelectedDeletedJobIds([]);
                      void loadDeletedJobs(false);
                    },
                  },
                ],
              }}
            >
              <Button size="small" icon={<ClipboardCheck size={13} strokeWidth={1.8} />}>
                盘点与诊断
                {coverageSummary && (
                  <span
                    className="mono"
                    style={{
                      marginLeft: 4,
                      padding: '0 5px',
                      borderRadius: 999,
                      fontSize: 'var(--fs-2xs)',
                      background:
                        coverageSummary.unmappedNonEmptyCount > 0
                          ? 'var(--status-amber-soft)'
                          : 'var(--bg-subtle)',
                      color:
                        coverageSummary.unmappedNonEmptyCount > 0
                          ? 'var(--status-amber-text)'
                          : 'var(--text-primary)',
                    }}
                  >
                    {coverageSummary.mappedCount}/
                    {Math.max(0, coverageSummary.totalSourceTables - coverageSummary.ignoredCount)}
                  </span>
                )}
                <ChevronDown size={12} strokeWidth={1.8} style={{ marginLeft: 3 }} />
              </Button>
            </Dropdown>

            <Dropdown
              trigger={['click']}
              placement="bottomRight"
              disabled={!activeProject}
              menu={{
                items: [
                  {
                    key: 'create-single',
                    icon: <Plus size={14} strokeWidth={2} />,
                    label: '新建单表 / 多表合并 / 拆分任务',
                    onClick: handleOpenCreate,
                  },
                  {
                    key: 'batch-gen',
                    icon: <Layers size={14} strokeWidth={1.8} />,
                    label: '整库批量建 1:1 映射任务',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setBatchGenOpen(true);
                    },
                  },
                  {
                    key: 'excel-import',
                    icon: <FileSpreadsheet size={14} strokeWidth={1.8} />,
                    label: 'Excel 批量导入与 AI 提示词模板',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setExcelModalTab('import');
                      setExcelModalOpen(true);
                    },
                  },
                  {
                    key: 'import-json',
                    icon: <UploadIcon size={14} strokeWidth={1.8} />,
                    label: '导入任务 JSON',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setImportModalOpen(true);
                    },
                  },
                ],
              }}
            >
              <Button size="small" disabled={!activeProject} icon={<Plus size={14} strokeWidth={2} />}>
                新建任务
                <ChevronDown size={12} strokeWidth={1.8} style={{ marginLeft: 3 }} />
              </Button>
            </Dropdown>

            <Tooltip
              title={
                enabledCount === 0
                  ? '当前没有已启用的迁移任务，请先创建或启用至少 1 个任务'
                  : undefined
              }
            >
              <span>
                <Button
                  size="small"
                  type="primary"
                  icon={<Play size={13} strokeWidth={2} />}
                  loading={startingBatch}
                  disabled={enabledCount === 0}
                  onClick={handleStartFullBatch}
                >
                  开始全量迁移
                </Button>
              </span>
            </Tooltip>
          </div>
        }
      >
        {jobs.length === 0 && jobsLoaded ? (
          <div style={{ padding: 14 }}>
            <div className="geist-empty-hero">
              <div
                style={{
                  width: 44,
                  height: 44,
                  borderRadius: 10,
                  background: 'var(--bg-subtle)',
                  border: '1px solid var(--border-default)',
                  display: 'inline-flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  marginBottom: 12,
                  color: 'var(--text-secondary)',
                }}
              >
                <GitBranch size={20} strokeWidth={1.8} />
              </div>
              <div style={{ fontSize: 'var(--fs-md)', fontWeight: 650, color: 'var(--text-primary)' }}>
                尚未配置任何数据迁移任务
              </div>
              <div
                style={{
                  fontSize: 'var(--fs-sm)',
                  color: 'var(--text-muted)',
                  margin: '6px auto 18px',
                  maxWidth: 460,
                }}
              >
                您可以按老库表清单一键批量生成 1:1 映射任务，或新建单表 / 多表合并 (JOIN/UNION) / 一表拆分任务。
              </div>
              <Space size={10} wrap>
                <Button
                  type="primary"
                  disabled={!activeProject}
                  icon={<Layers size={14} strokeWidth={1.8} />}
                  onClick={() => {
                    setToolsMenuOpen(false);
                    setBatchGenOpen(true);
                  }}
                >
                  批量建任务
                </Button>
                <Button
                  disabled={!activeProject}
                  icon={<Plus size={14} strokeWidth={2} />}
                  onClick={handleOpenCreate}
                >
                  新建迁移任务
                </Button>
                <Button
                  disabled={!activeProject}
                  icon={<FileSpreadsheet size={14} strokeWidth={1.8} />}
                  onClick={() => {
                    setExcelModalTab('import');
                    setExcelModalOpen(true);
                  }}
                >
                  Excel 导入 / AI 模板
                </Button>
                <Button
                  disabled={!activeProject}
                  icon={<UploadIcon size={14} strokeWidth={1.8} />}
                  onClick={() => setImportModalOpen(true)}
                >
                  导入任务 JSON
                </Button>
              </Space>
            </div>
          </div>
        ) : (
          <>
            <div
              style={{
                padding: '8px 12px',
                borderBottom: '1px solid var(--border-default)',
                background: 'var(--bg-group, #f7f8fb)',
                display: 'flex',
                flexWrap: 'wrap',
                gap: 8,
                alignItems: 'center',
                justifyContent: 'space-between',
              }}
            >
              <Space size={8} wrap>
                <Input
                  allowClear
                  size="small"
                  style={{ width: 280 }}
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  placeholder="搜表名 / 任务名 / 编码（忽略大小写与下划线）..."
                  value={keywordInput}
                  onChange={(e) => {
                    setPage(1);
                    setKeywordInput(e.target.value);
                  }}
                />
                <Select
                  allowClear
                  size="small"
                  style={{ width: 156 }}
                  placeholder="全部迁移模式"
                  value={mappingTypeFilter}
                  onChange={(v) => {
                    setPage(1);
                    setMappingTypeFilter(v);
                  }}
                  options={[
                    { value: 'ONE_TO_ONE', label: '单表迁移 (1:1)' },
                    { value: 'N_TO_ONE', label: '多表合并 (N:1)' },
                    { value: 'ONE_TO_N', label: '一表拆分 (1:N)' },
                    { value: 'M_TO_N', label: '合表并拆分 (M:N)' },
                  ]}
                />
                <Select
                  allowClear
                  size="small"
                  style={{ width: 112 }}
                  placeholder="全部状态"
                  value={enabledFilter}
                  onChange={(v) => {
                    setPage(1);
                    setEnabledFilter(v);
                  }}
                  options={[
                    { value: 1, label: '已启用' },
                    { value: 0, label: '已停用' },
                  ]}
                />
                {(needConfigCount > 0 || onlyNeedConfig) && (
                  <Tooltip title="筛选尚未选择目标表或尚未配置字段（0列）的骨架任务">
                    <Button
                      size="small"
                      onClick={() => {
                        setPage(1);
                        setOnlyNeedConfig((prev) => !prev);
                      }}
                      style={
                        onlyNeedConfig
                          ? {
                              borderColor: 'var(--status-amber)',
                              background: 'var(--status-amber-soft)',
                              color: 'var(--status-amber-text)',
                              fontWeight: 600,
                            }
                          : {
                              borderColor: 'var(--status-amber-border)',
                              background: 'var(--bg-surface)',
                              color: 'var(--status-amber-text)',
                            }
                      }
                    >
                      待配置 <span className="mono">({needConfigCount})</span>
                    </Button>
                  </Tooltip>
                )}
                {(jobsWithPendingReviewCount > 0 || onlyPendingReview) && (
                  <Tooltip title="在任务列表中仅展示存在待审阅字段的任务，快速定位映射疑点">
                    <Button
                      size="small"
                      icon={<Flag size={12} strokeWidth={1.9} />}
                      onClick={() => {
                        setPage(1);
                        setOnlyPendingReview((prev) => !prev);
                      }}
                      style={
                        onlyPendingReview
                          ? {
                              borderColor: 'var(--status-amber)',
                              background: 'var(--status-amber-soft)',
                              color: 'var(--status-amber-text)',
                              fontWeight: 600,
                            }
                          : {
                              borderColor: 'var(--status-amber-border)',
                              background: 'var(--bg-surface)',
                              color: 'var(--status-amber-text)',
                            }
                      }
                    >
                      筛选待审任务 <span className="mono">({jobsWithPendingReviewCount} 任务)</span>
                    </Button>
                  </Tooltip>
                )}
              </Space>
              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                点击「波次 / 前置依赖」列可直接编辑执行顺序
              </span>
            </div>

            {selectedJobIds.length > 0 && (
              <div className="ws-inline-batch-bar" role="region" aria-label="批量任务操作栏">
                <Space size={8} wrap>
                  <StatusPill tone="blue" mono>
                    已选 {selectedJobIds.length} 项任务
                  </StatusPill>
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--brand-text)' }}>
                    其中 <span className="mono">{selectedEnabledIds.length}</span> 项已启用可执行
                  </span>
                </Space>
                <div className="ws-inline-batch-actions">
                  <Button
                    size="small"
                    disabled={batchOpLoading !== null}
                    icon={<CheckCircle2 size={13} strokeWidth={1.9} />}
                    onClick={() => handleBatchSetEnabled(true)}
                  >
                    批量启用
                  </Button>
                  <Button
                    size="small"
                    disabled={batchOpLoading !== null}
                    icon={<PowerOff size={13} strokeWidth={1.9} />}
                    onClick={() => handleBatchSetEnabled(false)}
                  >
                    批量停用
                  </Button>
                  <Button
                    size="small"
                    disabled={batchOpLoading !== null}
                    icon={<SlidersHorizontal size={13} strokeWidth={1.9} />}
                    onClick={handleOpenBatchConfig}
                  >
                    批量改配置
                  </Button>
                  <Button
                    size="small"
                    disabled={batchOpLoading !== null}
                    icon={<ShieldCheck size={13} strokeWidth={1.9} />}
                    onClick={() => handleRunBatchLint(selectedJobIds)}
                  >
                    批量体检
                  </Button>
                  <Dropdown
                    trigger={['click']}
                    placement="bottomRight"
                    disabled={batchOpLoading !== null}
                    menu={{
                      items: [
                        {
                          key: 'excel',
                          icon: <FileSpreadsheet size={14} strokeWidth={1.8} />,
                          label: '导出 Excel 映射表 (.xlsx)',
                          onClick: () => void handleBatchExportJobsExcel(),
                        },
                        {
                          key: 'json',
                          icon: <Download size={14} strokeWidth={1.8} />,
                          label: '导出原生 JSON',
                          onClick: () => void handleBatchExportJobs(),
                        },
                      ],
                    }}
                  >
                    <Button
                      size="small"
                      loading={batchOpLoading === 'export'}
                      disabled={batchOpLoading !== null}
                      icon={<Download size={13} strokeWidth={1.9} />}
                    >
                      导出所选
                      <ChevronDown size={11} strokeWidth={2} style={{ marginLeft: 3 }} />
                    </Button>
                  </Dropdown>
                  <Popconfirm
                    title={`确认将已选的 ${selectedJobIds.length} 个映射任务移入回收站？`}
                    description="移入回收站后将保留全部字段映射与版本快照，可随时在「回收站」批量一键恢复。"
                    okText="移入回收站"
                    cancelText="取消"
                    okButtonProps={{ danger: true }}
                    onConfirm={handleBatchDelete}
                  >
                    <Button
                      size="small"
                      danger
                      disabled={batchOpLoading !== null}
                      icon={<Trash2 size={13} strokeWidth={1.9} />}
                    >
                      批量删除
                    </Button>
                  </Popconfirm>
                  <Tooltip
                    title={
                      selectedEnabledIds.length === 0
                        ? '所选任务均已停用，请先启用后再执行'
                        : undefined
                    }
                  >
                    <span>
                      <Button
                        size="small"
                        type="primary"
                        disabled={selectedEnabledIds.length === 0 || startingBatch}
                        loading={startingBatch}
                        icon={<Play size={13} strokeWidth={2} />}
                        onClick={() => requestRunJobs(selectedEnabledIds)}
                      >
                        执行所选 <span className="mono">({selectedEnabledIds.length})</span>
                      </Button>
                    </span>
                  </Tooltip>
                  <Button
                    size="small"
                    icon={<X size={13} strokeWidth={2} />}
                    onClick={() => setSelectedJobIds([])}
                  >
                    取消
                  </Button>
                </div>
              </div>
            )}

            <Table<MigMappingJob>
              className="dag-jobs-table"
              size="small"
              rowKey="id"
              tableLayout="fixed"
              loading={loading}
              pagination={{
                current: effectivePage,
                pageSize,
                total: filteredJobs.length,
                showSizeChanger: true,
                pageSizeOptions: ['10', '20', '50', '100'],
                showTotal: (t) =>
                  t !== jobs.length
                    ? `命中 ${t.toLocaleString()} / 共 ${jobs.length.toLocaleString()} 条任务`
                    : `共 ${t.toLocaleString()} 条任务`,
                onChange: (p, ps) => {
                  setPage(p);
                  setPageSize(ps);
                },
              }}
              dataSource={pagedJobs}
              rowSelection={{
                columnWidth: 36,
                preserveSelectedRowKeys: true,
                selectedRowKeys: selectedJobIds,
                onChange: (keys) => setSelectedJobIds(keys.map(String)),
              }}
              columns={tableColumns}
            />
          </>
        )}
      </Card>

      {/* On-demand Lazy DAG Canvas Drawer (ReactFlow bundle only loads when user opens DAG) */}
      {isDagCanvasVisible && resolvedProjectId && (
        <Suspense
          fallback={
            <Drawer
              open
              onClose={() => setIsDagCanvasVisible(false)}
              width="min(1440px, 94vw)"
              title={
                <Space size={8}>
                  <GitBranch size={16} strokeWidth={1.8} />
                  <span>任务执行流程图 (DAG 依赖编排)</span>
                </Space>
              }
            >
              <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 12, padding: 80 }}>
                <Spin size="large" />
                <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
                  正在加载 DAG 流程图画布...
                </span>
              </div>
            </Drawer>
          }
        >
          <DagCanvasDrawer
            open={isDagCanvasVisible}
            projectId={resolvedProjectId}
            jobs={jobs}
            enabledCount={enabledCount}
            selectedJobIds={selectedJobIds}
            selectedEnabledIds={selectedEnabledIds}
            runningJobId={runningJobId}
            startingBatch={startingBatch}
            onClose={() => setIsDagCanvasVisible(false)}
            onToggleSelectJob={handleToggleSelectJob}
            onChangeSelectedJobIds={setSelectedJobIds}
            onEditJob={openEditor}
            onRunSingleJob={handleRunSingle}
            onRunSelectedJobs={(ids) => requestRunJobs(ids)}
            onOpenFieldReviews={handleOpenReviewTracker}
            onJobsUpdated={handleJobsUpdatedFromDag}
          />
        </Suspense>
      )}

      {/* Lazy-mounted Quick Create Job Modal */}
      {createOpen && activeProject && (
        <Suspense fallback={null}>
          <CreateJobModal
            open={createOpen}
            project={activeProject}
            existingJobs={jobs}
            initialPrefill={createPrefill}
            onClose={() => setCreateOpen(false)}
            onCreated={(created) => openEditor(created.id)}
          />
        </Suspense>
      )}

      <Modal
        title="检测到未选中的前置依赖任务"
        open={!!depConfirm}
        centered
        destroyOnHidden
        onCancel={() => setDepConfirm(null)}
        width="min(560px, 94vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
        footer={
          depConfirm && (
            <Space size={8} wrap style={{ justifyContent: 'flex-end', width: '100%' }}>
              <Button onClick={() => setDepConfirm(null)}>取消</Button>
              <Button
                loading={startingBatch}
                onClick={() => executeBatch(depConfirm.targetJobs.map((j) => j.id), undefined, true)}
              >
                仅执行所选任务 ({depConfirm.targetJobs.length})
              </Button>
              {depConfirm.missingEnabled.length > 0 && (
                <Button
                  type="primary"
                  loading={startingBatch}
                  icon={<Play size={13} strokeWidth={2} />}
                  onClick={() =>
                    executeBatch(
                      [
                        ...depConfirm.targetJobs.map((j) => j.id),
                        ...depConfirm.missingEnabled.map((j) => j.id),
                      ],
                      undefined,
                      true
                    )
                  }
                >
                  自动带上前置依赖一起执行 (
                  {depConfirm.targetJobs.length + depConfirm.missingEnabled.length})
                </Button>
              )}
            </Space>
          )
        }
      >
        {depConfirm && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <Alert
              type="info"
              showIcon
              message="您选中的任务配置了前置依赖（下游任务需等前置任务完成后执行，如使用 idLookup 跨表关联新旧 ID 时需同批执行）。"
            />
            <div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                当前准备执行（{depConfirm.targetJobs.length} 个）：
              </div>
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                {depConfirm.targetJobs.map((j) => (
                  <StatusPill key={j.id} tone="blue">
                    {j.jobName}
                  </StatusPill>
                ))}
              </div>
            </div>
            {depConfirm.missingEnabled.length > 0 && (
              <div>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                  未选中的前置依赖任务（将优先执行，共 {depConfirm.missingEnabled.length} 个）：
                </div>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                  {depConfirm.missingEnabled.map((j) => (
                    <StatusPill key={j.id} tone="amber">
                      {j.jobName}
                    </StatusPill>
                  ))}
                </div>
              </div>
            )}
            {depConfirm.missingDisabled.length > 0 && (
              <Alert
                type="warning"
                showIcon
                message={`注意：前置依赖「${depConfirm.missingDisabled.map((j) => j.jobName).join('、')}」当前处于停用状态，不会自动带入；若需一并执行请先启用。`}
              />
            )}
            {(() => {
              const allPlanned = [...depConfirm.targetJobs, ...depConfirm.missingEnabled];
              const pendingTotal = allPlanned.reduce(
                (acc, j) => acc + (j.pendingReviewFieldCount || 0),
                0
              );
              if (pendingTotal <= 0) return null;
              return (
                <Alert
                  type="warning"
                  showIcon
                  message={
                    <>
                      本次执行的 <span className="mono">{allPlanned.length}</span> 个任务中共有{' '}
                      <span className="mono">{pendingTotal}</span> 个字段处于「待确认」状态，请确认是否继续启动迁移（仅提醒，不阻断执行）。
                    </>
                  }
                />
              );
            })()}
          </Space>
        )}
      </Modal>

      <Modal
        open={!!pendingRunConfirm}
        onCancel={() => !startingBatch && setPendingRunConfirm(null)}
        width="min(560px, 94vw)"
        centered
        title={
          <Space size={8}>
            <Flag size={16} strokeWidth={2} color="var(--status-amber)" />
            <span>执行前待确认字段提醒</span>
          </Space>
        }
        footer={
          pendingRunConfirm && (
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <Button
                disabled={startingBatch}
                icon={<Flag size={13} strokeWidth={1.9} />}
                onClick={() => {
                  const filterJobId =
                    pendingRunConfirm.affectedJobs.length === 1
                      ? pendingRunConfirm.affectedJobs[0].id
                      : null;
                  setPendingRunConfirm(null);
                  handleOpenReviewTracker(filterJobId);
                }}
              >
                查看待确认清单
              </Button>
              <Space size={8}>
                <Button disabled={startingBatch} onClick={() => setPendingRunConfirm(null)}>
                  取消
                </Button>
                <Button
                  type="primary"
                  loading={startingBatch}
                  icon={<Play size={13} strokeWidth={2} />}
                  onClick={() => {
                    const next = pendingRunConfirm;
                    setPendingRunConfirm(null);
                    void executeBatch(next.jobIds, next.singleJobId, true);
                  }}
                >
                  仍继续执行
                </Button>
              </Space>
            </div>
          )
        }
      >
        {pendingRunConfirm && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <Alert
              type="warning"
              showIcon
              message={
                <>
                  本次执行的 <span className="mono">{pendingRunConfirm.execJobs.length}</span> 个任务中共有{' '}
                  <span className="mono">{pendingRunConfirm.totalPendingFields}</span> 个字段处于「待确认」状态，请确认是否继续启动迁移
                </>
              }
              description="「待确认」标旗仅用于映射核对提醒，绝不阻断迁移执行。您可以先打开清单复核，或直接点击「仍继续执行」。"
            />
            <div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                涉及待确认字段的任务（<span className="mono">{pendingRunConfirm.affectedJobs.length}</span> 个）：
              </div>
              <div
                style={{
                  display: 'flex',
                  flexWrap: 'wrap',
                  gap: 6,
                  maxHeight: 160,
                  overflowY: 'auto',
                  padding: '8px 10px',
                  borderRadius: 8,
                  background: 'var(--bg-canvas)',
                  border: '1px solid var(--border-default)',
                }}
              >
                {pendingRunConfirm.affectedJobs.map((j) => (
                  <InteractivePillButton
                    key={j.id}
                    ariaLabel={`打开任务 ${j.jobName} 的待确认清单`}
                    onClick={() => {
                      setPendingRunConfirm(null);
                      handleOpenReviewTracker(j.id);
                    }}
                  >
                    <StatusPill tone="amber" mono>
                      {j.jobName} · {j.pendingReviewFieldCount} 列
                    </StatusPill>
                  </InteractivePillButton>
                ))}
              </div>
            </div>
          </Space>
        )}
      </Modal>

      {reviewTrackerOpen && resolvedProjectId && (
        <Suspense fallback={null}>
          <FieldReviewTrackerDrawer
            open={reviewTrackerOpen}
            projectId={resolvedProjectId}
            projectName={activeProject?.name || ''}
            initialJobFilter={reviewTrackerJobFilter}
            jobs={jobs}
            onClose={() => setReviewTrackerOpen(false)}
            onChanged={() => {
              void loadJobs();
              onJobsChanged?.();
            }}
          />
        </Suspense>
      )}

      {coverageOpen && activeProject && (
        <Suspense fallback={null}>
          <CoverageAuditDrawer
            open={coverageOpen}
            project={activeProject}
            onClose={() => setCoverageOpen(false)}
            onCreateJobForTable={handleOpenCreateForTable}
            onCoverageChanged={(r) => {
              setCoverageSummary({
                mappedCount: r.mappedCount,
                totalSourceTables: r.totalSourceTables,
                ignoredCount: r.ignoredCount,
                unmappedNonEmptyCount: r.unmappedNonEmptyCount,
              });
              const ignored = (r.tables || [])
                .filter((t) => t.status === 'IGNORED')
                .map((t) => t.tableName);
              setIgnoredSourceTables(ignored);
            }}
          />
        </Suspense>
      )}

      {implicitFkOpen && resolvedProjectId && (
        <Suspense fallback={null}>
          <ImplicitFkDrawer
            open={implicitFkOpen}
            projectId={resolvedProjectId}
            onClose={() => setImplicitFkOpen(false)}
            onAppliedDeps={() => {
              void loadJobs();
              onJobsChanged?.();
            }}
          />
        </Suspense>
      )}

      {lineageOpen && resolvedProjectId && (
        <Suspense fallback={null}>
          <ProjectLineageDrawer
            open={lineageOpen}
            projectId={resolvedProjectId}
            projectName={activeProject?.name || ''}
            onClose={() => setLineageOpen(false)}
          />
        </Suspense>
      )}

      {batchGenOpen && activeProject && (
        <Suspense fallback={null}>
          <BatchGenerateModal
            open={batchGenOpen}
            project={activeProject}
            initialTargetTables={batchGenTargetTables}
            onClose={() => {
              setBatchGenOpen(false);
              setBatchGenTargetTables(undefined);
            }}
            onGenerated={() => {
              void loadJobs();
              onJobsChanged?.();
            }}
          />
        </Suspense>
      )}

      {importModalOpen && activeProject && (
        <Suspense fallback={null}>
          <JobImportModal
            open={importModalOpen}
            project={activeProject}
            existingJobs={jobs}
            onClose={() => setImportModalOpen(false)}
            onImported={() => {
              setCoverageRefreshTick((v) => v + 1);
              void loadJobs();
              onJobsChanged?.();
            }}
          />
        </Suspense>
      )}

      {excelModalOpen && activeProject && (
        <Suspense fallback={null}>
          <ExcelMappingModal
            open={excelModalOpen}
            initialTab={excelModalTab}
            project={activeProject}
            onClose={() => setExcelModalOpen(false)}
            onImported={() => {
              setCoverageRefreshTick((v) => v + 1);
              void loadJobs();
              onJobsChanged?.();
            }}
          />
        </Suspense>
      )}

      {ddlOpen && activeProject && (
        <Suspense fallback={null}>
          <DdlMigrationModal
            open={ddlOpen}
            project={activeProject}
            excludedTables={ignoredSourceTables}
            onClose={() => setDdlOpen(false)}
            onAfterCreateGenerateMappings={(createdTables) => {
              setDdlOpen(false);
              setBatchGenTargetTables(createdTables && createdTables.length > 0 ? createdTables : undefined);
              setBatchGenOpen(true);
            }}
          />
        </Suspense>
      )}

      {Boolean(truncateGuard) && (
        <Suspense fallback={null}>
          <TruncateConfirmModal
            open={!!truncateGuard}
            hits={truncateGuard?.hits || []}
            loading={startingBatch}
            projectName={activeProject?.name || ''}
            targetDsName={targetDsName}
            targetSchema={activeProject?.targetSchema || ''}
            onCancel={() => setTruncateGuard(null)}
            onConfirm={() => runBatchConfirmed(truncateGuard?.jobIds)}
          />
        </Suspense>
      )}

      <Drawer
        open={jobRecycleOpen}
        destroyOnHidden
        onClose={() => setJobRecycleOpen(false)}
        width="min(780px, 92vw)"
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Trash2 size={16} strokeWidth={1.8} />
            <span>映射任务回收站</span>
            <StatusPill tone="neutral" mono>
              {deletedJobs.length}
            </StatusPill>
          </div>
        }
        extra={
          <Space size={8}>
            <Input
              size="small"
              allowClear
              style={{ width: 190 }}
              placeholder="搜索任务名称 / 编码..."
              prefix={<Search size={13} color="var(--text-subtle)" />}
              value={jobRecycleKeyword}
              onChange={(e) => setJobRecycleKeyword(e.target.value)}
            />
            {selectedDeletedJobIds.length > 0 && (
              <Button
                size="small"
                type="primary"
                icon={<RotateCcw size={12} strokeWidth={1.9} />}
                loading={batchRestoringJobs}
                onClick={() => void handleBatchRestoreJobs()}
              >
                批量恢复 ({selectedDeletedJobIds.length})
              </Button>
            )}
            <Button
              size="small"
              icon={<RefreshCw size={13} strokeWidth={1.8} />}
              loading={jobRecycleLoading}
              onClick={() => void loadDeletedJobs(false)}
            >
              刷新
            </Button>
          </Space>
        }
      >
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 14, borderRadius: 8, fontSize: 'var(--fs-xs)' }}
          message="恢复后的映射任务将完整还原字段映射、表达式、依赖关系与版本快照（如任务名或编码与现有任务重名，系统将自动追加后缀避免冲突）。"
        />
        {deletedJobs.length === 0 && !jobRecycleLoading ? (
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="当前迁移批次的回收站为空，暂无已删除的映射任务" />
        ) : (
          <Table
            rowKey="id"
            size="small"
            loading={jobRecycleLoading}
            rowSelection={{
              selectedRowKeys: selectedDeletedJobIds,
              onChange: (keys) => setSelectedDeletedJobIds(keys.map(String)),
            }}
            pagination={{ pageSize: 10, showTotal: (t) => `共 ${t} 个已删除任务` }}
            dataSource={deletedJobs.filter((item) => {
              const kw = jobRecycleKeyword.trim().toLowerCase();
              if (!kw) return true;
              return (
                (item.jobName || '').toLowerCase().includes(kw) ||
                (item.jobCode || '').toLowerCase().includes(kw)
              );
            })}
            columns={[
              {
                title: '映射任务',
                key: 'jobName',
                render: (_: unknown, r: MigMappingJob) => (
                  <div>
                    <div style={{ fontWeight: 600, color: 'var(--text-primary)' }}>{r.jobName}</div>
                    <div style={{ marginTop: 2 }}>
                      <span className="code-inline">{r.jobCode}</span>
                    </div>
                  </div>
                ),
              },
              {
                title: '模式 / 版本',
                key: 'type',
                width: 120,
                render: (_: unknown, r: MigMappingJob) => (
                  <Space size={4}>
                    <StatusPill tone="neutral" mono>
                      {r.mappingType === 'ONE_TO_ONE'
                        ? '1:1'
                        : r.mappingType === 'N_TO_ONE'
                          ? 'N:1'
                          : r.mappingType === 'ONE_TO_N'
                            ? '1:N'
                            : r.mappingType || '1:1'}
                    </StatusPill>
                    <StatusPill tone="blue" mono>
                      v{r.version || 1}
                    </StatusPill>
                  </Space>
                ),
              },
              {
                title: '删除时间',
                dataIndex: 'updatedAt',
                width: 165,
                render: (v?: string) => (
                  <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    {v ? v.replace('T', ' ').slice(0, 19) : '-'}
                  </span>
                ),
              },
              {
                title: '操作',
                key: 'action',
                width: 112,
                align: 'right' as const,
                render: (_: unknown, r: MigMappingJob) => (
                  <Button
                    size="small"
                    type="primary"
                    icon={<RotateCcw size={12} strokeWidth={1.9} />}
                    loading={restoringJobId === r.id}
                    onClick={() => void handleRestoreJob(r)}
                  >
                    一键恢复
                  </Button>
                ),
              },
            ]}
          />
        )}
      </Drawer>

      {/* Lazy-mounted Batch Update Job Config Modal */}
      {batchConfigOpen && resolvedProjectId && (
        <Suspense fallback={null}>
          <BatchConfigModal
            open={batchConfigOpen}
            projectId={resolvedProjectId}
            selectedJobIds={selectedJobIds}
            onClose={() => setBatchConfigOpen(false)}
            onUpdated={async () => {
              await loadJobs();
              onJobsChanged?.();
            }}
          />
        </Suspense>
      )}

      {/* Lazy-mounted Batch Lint Drawer */}
      {batchLintOpen && resolvedProjectId && (
        <Suspense fallback={null}>
          <BatchLintDrawer
            open={batchLintOpen}
            projectId={resolvedProjectId}
            targetJobIds={batchLintTargetIds}
            runNonce={batchLintNonce}
            onClose={() => setBatchLintOpen(false)}
            onOpenEditor={openEditor}
          />
        </Suspense>
      )}
    </Space>
  );
}
