import React, { Suspense, lazy, useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import '@xyflow/react/dist/style.css';
import {
  Background,
  BackgroundVariant,
  BaseEdge,
  Controls,
  EdgeLabelRenderer,
  Handle,
  MarkerType,
  MiniMap,
  Position,
  ReactFlow,
  getBezierPath,
  type Connection,
  type Edge,
  type EdgeProps,
  type Node,
  type NodeProps,
  type ReactFlowInstance,
  useEdgesState,
  useNodesState,
} from '@xyflow/react';
import {
  Alert,
  Button,
  Card,
  Checkbox,
  Col,
  Drawer,
  Dropdown,
  Empty,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Popover,
  Row,
  Segmented,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import {
  ArrowRight,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  ClipboardCheck,
  Copy,
  Database,
  Download,
  ExternalLink,
  FileSpreadsheet,
  Flag,
  GitBranch,
  GitFork,
  HelpCircle,
  Layers,
  LayoutGrid,
  Link2,
  MessageSquareText,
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
  Undo2,
  Upload as UploadIcon,
  X,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  BatchLintJobItem,
  BatchLintResult,
  BatchUpdateJobConfigRequest,
  MappingJobDsl,
  MigMappingJob,
  MigProject,
  TableCoverageReport,
  TableSummary,
  TruncateTargetHit,
} from '../../types/migrator';
import { KpiCard, StatusPill, type PillTone } from '../ui/GeistUI';
import { ModeSelectionGuideContent } from '../ui/ModeSelectionGuide';
import { downloadJsonFile, sanitizeDownloadFileName } from '../../utils/jobPortability';

const BatchGenerateModal = lazy(() => import('./BatchGenerateModal'));
const CoverageAuditDrawer = lazy(() => import('./CoverageAuditDrawer'));
const FieldReviewTrackerDrawer = lazy(() => import('./FieldReviewTrackerDrawer'));
const DdlMigrationModal = lazy(() => import('./DdlMigrationModal'));
const ExcelMappingModal = lazy(() => import('./ExcelMappingModal'));
const JobImportModal = lazy(() => import('./JobImportModal'));
const ImplicitFkDrawer = lazy(() => import('./ImplicitFkDrawer'));
const ProjectLineageDrawer = lazy(() => import('./ProjectLineageDrawer'));
const TruncateConfirmModal = lazy(() => import('./TruncateConfirmModal'));
const SqlCodeEditor = lazy(() => import('../editor/SqlCodeEditor'));

function LazySqlCodeEditorField(props: React.ComponentProps<typeof SqlCodeEditor>) {
  return (
    <Suspense fallback={<div style={{ height: 280, padding: 16, color: 'var(--text-muted)' }}>加载 SQL 编辑器...</div>}>
      <SqlCodeEditor {...props} />
    </Suspense>
  );
}
import {
  buildTableSelectOptions,
  filterDualOption,
  matchesFuzzyFields,
  renderDualOption,
} from '../ui/MetaSelectOptions';

interface JobNodeData extends Record<string, unknown> {
  job: MigMappingJob;
  sourceLabel: string;
  targetLabels: string[];
  wave: number;
  isSelected: boolean;
  isHighlighted: boolean;
  isRunningSingle: boolean;
  onEdit: (jobId: string) => void;
  onRunSingle: (jobId: string) => void;
  onToggleSelect: (jobId: string) => void;
  onOpenFieldReviews: (jobId: string) => void;
}

interface DependencyEdgeData extends Record<string, unknown> {
  onDeleteEdge: (prerequisiteCode: string, dependentCode: string) => void;
}

const DeletableDependencyEdge = React.memo(function DeletableDependencyEdge({
  id,
  source,
  target,
  sourceX,
  sourceY,
  targetX,
  targetY,
  sourcePosition,
  targetPosition,
  style,
  markerEnd,
  selected,
  data,
}: EdgeProps<Edge<DependencyEdgeData>>) {
  const [hovered, setHovered] = useState(false);
  const [edgePath, labelX, labelY] = getBezierPath({
    sourceX,
    sourceY,
    sourcePosition,
    targetX,
    targetY,
    targetPosition,
  });

  const showDelete = hovered || Boolean(selected);

  return (
    <>
      <BaseEdge
        id={id}
        path={edgePath}
        markerEnd={markerEnd}
        style={{
          ...style,
          stroke: selected || hovered ? 'var(--accent-blue-text)' : 'var(--accent-blue)',
          strokeWidth: selected || hovered ? 2.4 : 1.8,
        }}
      />
      <EdgeLabelRenderer>
        <div
          className={`nodrag nopan dag-edge-pill${selected ? ' is-selected' : ''}`}
          style={{
            position: 'absolute',
            transform: `translate(-50%, -50%) translate(${labelX}px,${labelY}px)`,
            pointerEvents: 'all',
          }}
          title="执行顺序：左侧前置任务完成后再执行右侧下游任务（悬停或选中后可点击解除）"
          onMouseEnter={() => setHovered(true)}
          onMouseLeave={() => setHovered(false)}
        >
          <span>前置 →</span>
          <button
            type="button"
            className="dag-edge-del-btn"
            aria-label="解除该依赖关系"
            title="点击解除该依赖关系"
            style={{
              opacity: showDelete ? 1 : 0,
              width: showDelete ? 16 : 0,
              marginLeft: showDelete ? 2 : -4,
              pointerEvents: showDelete ? 'auto' : 'none',
              overflow: 'hidden',
              transition: 'opacity 0.14s ease, width 0.14s ease, margin-left 0.14s ease',
            }}
            onClick={(e) => {
              e.stopPropagation();
              data?.onDeleteEdge(source, target);
            }}
          >
            <X size={11} strokeWidth={2.2} />
          </button>
        </div>
      </EdgeLabelRenderer>
    </>
  );
});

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

const MAX_VISIBLE_TARGET_PILLS = 3;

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

const MappingJobNode = React.memo(function MappingJobNode({ data }: NodeProps<Node<JobNodeData>>) {
  const {
    job,
    sourceLabel,
    targetLabels,
    wave,
    isSelected,
    isHighlighted,
    isRunningSingle,
    onEdit,
    onRunSingle,
    onToggleSelect,
    onOpenFieldReviews,
  } = data;
  const tone = MAPPING_TONE[job.mappingType] || 'neutral';
  const disabled = job.enabled !== 1;
  const visibleTargets = targetLabels.slice(0, MAX_VISIBLE_TARGET_PILLS);
  const hiddenTargets = targetLabels.slice(MAX_VISIBLE_TARGET_PILLS);
  const { preCount: preSqlCount, postCount: postSqlCount } = getJobCleanSqlCounts(job);
  const cleanSqlTotal = preSqlCount + postSqlCount;

  return (
    <div
      className={`dag-node-card${disabled ? ' is-disabled' : ''}${isSelected ? ' is-selected' : ''}`}
      style={
        isHighlighted
          ? {
              borderColor: 'var(--accent-blue)',
              boxShadow: '0 0 0 3px var(--accent-blue-soft), var(--shadow-md)',
            }
          : undefined
      }
    >
      <Handle
        type="target"
        position={Position.Left}
        className="dag-handle"
        title="拖入连线至此：等待左侧前置任务完成后再执行本任务"
        style={{ background: 'var(--brand-primary)' }}
      />
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          gap: 6,
          marginBottom: 8,
        }}
      >
        <div style={{ display: 'inline-flex', alignItems: 'center', gap: 6, minWidth: 0 }}>
          <span
            className="nodrag nopan"
            onClick={(e) => e.stopPropagation()}
            title={isSelected ? '取消勾选此任务' : '勾选此任务以批量操作或局部执行'}
          >
            <Checkbox
              checked={isSelected}
              onChange={() => onToggleSelect(job.id)}
              aria-label={`选择任务 ${job.jobName}`}
            />
          </span>
          <StatusPill tone={wave === 1 ? 'green' : 'blue'} mono style={{ padding: '1px 7px' }}>
            波次 {wave}
          </StatusPill>
          <StatusPill tone={tone} mono style={{ padding: '1px 7px' }}>
            {job.mappingType.replace('ONE_TO_ONE', '1:1').replace('N_TO_ONE', 'N:1').replace('ONE_TO_N', '1:N').replace('M_TO_N', 'M:N')}
          </StatusPill>
        </div>
        <Space size={4}>
          <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
            v{job.version}
          </span>
          {job.configStatus === 'NEED_TARGET' && (
            <StatusPill tone="amber">待选目标表</StatusPill>
          )}
          {job.configStatus === 'NEED_FIELDS' && (
            <StatusPill tone="amber">
              {(job.mappedFieldCount ?? 0) > 0 ? '待配字段 (存在空表)' : '待配字段 (0列)'}
            </StatusPill>
          )}
          {disabled && <StatusPill tone="neutral">停用</StatusPill>}
        </Space>
      </div>

      <div
        title={job.jobName}
        style={{
          fontWeight: 650,
          fontSize: 'var(--fs-md)',
          color: 'var(--text-primary)',
          letterSpacing: '-0.01em',
          marginBottom: 2,
          lineHeight: 1.35,
          display: '-webkit-box',
          WebkitLineClamp: 2,
          WebkitBoxOrient: 'vertical',
          overflow: 'hidden',
        }}
      >
        {job.jobName}
      </div>

      {((job.pendingReviewFieldCount ?? 0) > 0 || (job.remarkedFieldCount ?? 0) > 0 || cleanSqlTotal > 0) && (
        <div style={{ display: 'flex', alignItems: 'center', gap: 5, flexWrap: 'wrap', marginTop: 4 }}>
          {preSqlCount > 0 && (
            <Tooltip
              title={`该任务配置了 ${preSqlCount} 条已启用的迁前清洗 SQL（Pre-SQL），将在分片写入前按序执行`}
            >
              <span>
                <StatusPill tone="amber" mono style={{ padding: '1px 7px' }}>
                  <Sparkles size={10} strokeWidth={2} />
                  迁前SQL ×{preSqlCount}
                </StatusPill>
              </span>
            </Tooltip>
          )}
          {postSqlCount > 0 && (
            <Tooltip
              title={`该任务配置了 ${postSqlCount} 条已启用的迁后清洗 SQL（Post-SQL），将在写入与序列同步完成后自动执行`}
            >
              <span>
                <StatusPill tone="violet" mono style={{ padding: '1px 7px' }}>
                  <Sparkles size={10} strokeWidth={2} />
                  迁后SQL ×{postSqlCount}
                </StatusPill>
              </span>
            </Tooltip>
          )}
          {(job.pendingReviewFieldCount ?? 0) > 0 ? (
            <Tooltip
              title={`该任务有 ${job.pendingReviewFieldCount} 个字段处于「待确认 / AI待核」状态${(job.remarkedFieldCount ?? 0) > 0 ? `，共 ${job.remarkedFieldCount} 条字段批注` : ''}，点击打开待确认 / AI待核清单`}
            >
              <InteractivePillButton
                className="nodrag nopan"
                ariaLabel={`查看任务 ${job.jobName} 的 ${job.pendingReviewFieldCount} 个待确认或AI待核字段`}
                onClick={(e) => {
                  e.stopPropagation();
                  onOpenFieldReviews(job.id);
                }}
              >
                <StatusPill tone="amber" mono style={{ padding: '1px 7px' }}>
                  <Flag size={10} strokeWidth={2.1} />
                  待确认/AI待核 {job.pendingReviewFieldCount} 列
                </StatusPill>
              </InteractivePillButton>
            </Tooltip>
          ) : (job.remarkedFieldCount ?? 0) > 0 ? (
            <Tooltip title={`该任务有 ${job.remarkedFieldCount} 条字段备注，点击查看`}>
              <InteractivePillButton
                className="nodrag nopan"
                ariaLabel={`查看任务 ${job.jobName} 的 ${job.remarkedFieldCount} 条字段备注`}
                onClick={(e) => {
                  e.stopPropagation();
                  onOpenFieldReviews(job.id);
                }}
              >
                <StatusPill tone="neutral" mono style={{ padding: '1px 7px' }}>
                  <MessageSquareText size={10} strokeWidth={1.9} />
                  {job.remarkedFieldCount} 条备注
                </StatusPill>
              </InteractivePillButton>
            </Tooltip>
          ) : null}
        </div>
      )}

      <div className="dag-node-divider" />

      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.65 }}>
        {sourceLabel || targetLabels.length > 0 ? (
          <>
            <div style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
              <span style={{ color: 'var(--text-muted)', flexShrink: 0 }}>源</span>
              <span
                className="mono"
                title={sourceLabel || '-'}
                style={{
                  fontWeight: 550,
                  color: 'var(--text-primary)',
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                }}
              >
                {sourceLabel || '-'}
              </span>
            </div>
            {targetLabels.length > 0 ? (
              <div style={{ display: 'flex', alignItems: 'flex-start', gap: 5, marginTop: 4 }}>
                <span style={{ color: 'var(--text-muted)', flexShrink: 0 }}>目</span>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
                  {visibleTargets.map((t) => (
                    <StatusPill key={t} tone="green" mono style={{ padding: '1px 7px' }}>
                      {t}
                    </StatusPill>
                  ))}
                  {hiddenTargets.length > 0 && (
                    <Tooltip title={hiddenTargets.join('、')}>
                      <span>
                        <StatusPill tone="neutral" mono style={{ padding: '1px 7px' }}>
                          +{hiddenTargets.length}
                        </StatusPill>
                      </span>
                    </Tooltip>
                  )}
                </div>
              </div>
            ) : job.configStatus === 'NEED_TARGET' ? (
              <div style={{ display: 'flex', alignItems: 'center', gap: 5, marginTop: 4 }}>
                <span style={{ color: 'var(--text-muted)', flexShrink: 0 }}>目</span>
                <StatusPill tone="amber" style={{ padding: '1px 7px' }}>
                  待选目标表
                </StatusPill>
              </div>
            ) : null}
          </>
        ) : (
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
            <span
              className="mono"
              style={{
                color: 'var(--text-muted)',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
                whiteSpace: 'nowrap',
              }}
            >
              {job.jobCode}
            </span>
            <span style={{ color: 'var(--text-subtle)', flexShrink: 0 }}>点击配置查看字段</span>
          </div>
        )}
      </div>

      <div
        style={{
          marginTop: 10,
          paddingTop: 8,
          borderTop: '1px solid var(--border-muted)',
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          gap: 8,
        }}
      >
        <button
          type="button"
          className="dag-node-run-btn nodrag nopan"
          disabled={disabled || isRunningSingle}
          title={disabled ? '该任务已停用，请先启用后再运行' : '单独执行此迁移任务'}
          onClick={(e) => {
            e.stopPropagation();
            onRunSingle(job.id);
          }}
        >
          <Play size={11} strokeWidth={2.2} />
          <span>{isRunningSingle ? '启动中...' : '单独运行'}</span>
        </button>
        <button
          type="button"
          className="nodrag nopan"
          onClick={(e) => {
            e.stopPropagation();
            onEdit(job.id);
          }}
          style={{
            border: 'none',
            background: 'transparent',
            color: 'var(--accent-blue-text)',
            fontSize: 'var(--fs-xs)',
            fontWeight: 550,
            display: 'inline-flex',
            alignItems: 'center',
            gap: 4,
            cursor: 'pointer',
            padding: 0,
          }}
        >
          <span>配置字段映射 / 抽样预览</span>
          <ArrowRight size={12} />
        </button>
      </div>

      <Handle
        type="source"
        position={Position.Right}
        className="dag-handle"
        title="向右拖拽至下游任务左侧圆点：本任务作为前置任务先执行，完成后执行目标任务"
        style={{ background: 'var(--status-green)' }}
      />
    </div>
  );
});

const nodeTypes = { mappingJob: MappingJobNode };
const edgeTypes = { dependency: DeletableDependencyEdge };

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
  // Adding dependency: dependentCode depends on prerequisiteCode (prerequisiteCode runs first).
  // Cycle exists iff prerequisiteCode already depends (directly or transitively) on dependentCode.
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

function wouldCreateCycle(
  allJobs: MigMappingJob[],
  dependentCode: string,
  prerequisiteCode: string
): boolean {
  if (dependentCode === prerequisiteCode) return true;
  const depMap = new Map<string, string[]>();
  allJobs.forEach((j) => depMap.set(j.jobCode, parseDependsOn(j)));
  return wouldCreateCycleWithMap(depMap, dependentCode, prerequisiteCode);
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

const COL_GAP = 420;
const ROW_GAP = 240;
const ORIGIN_X = 48;
const ORIGIN_Y = 48;

function computeTopologicalLayout(list: MigMappingJob[]): Map<string, { x: number; y: number }> {
  const validCodes = new Set(list.map((j) => j.jobCode));
  const depsMap = new Map<string, string[]>();
  const dependentsMap = new Map<string, string[]>();
  for (const j of list) {
    depsMap.set(j.jobCode, []);
    dependentsMap.set(j.jobCode, []);
  }
  for (const j of list) {
    const deps = parseDependsOn(j).filter((d) => validCodes.has(d) && d !== j.jobCode);
    depsMap.set(j.jobCode, deps);
    for (const d of deps) {
      dependentsMap.get(d)?.push(j.jobCode);
    }
  }

  const waveMap = computeWaveMap(list);

  // Separate connected DAG nodes (part of any dependency edge) vs standalone independent nodes
  const connected: MigMappingJob[] = [];
  const standalone: MigMappingJob[] = [];
  for (const j of list) {
    const hasEdge =
      (depsMap.get(j.jobCode)?.length || 0) > 0 ||
      (dependentsMap.get(j.jobCode)?.length || 0) > 0;
    if (hasEdge) connected.push(j);
    else standalone.push(j);
  }

  const posMap = new Map<string, { x: number; y: number }>();

  // 1. Lay out connected DAG nodes strictly left-to-right in execution order (prerequisite -> dependent):
  //    Wave 1 (prerequisites, run first) on the left (col 0), downstream dependents on the right (col 1, 2...).
  let nextStartY = ORIGIN_Y;
  if (connected.length > 0) {
    const byCol = new Map<number, MigMappingJob[]>();
    let maxRowsInConnected = 0;
    for (const j of connected) {
      const col = Math.max(0, (waveMap.get(j.jobCode) || 1) - 1);
      const arr = byCol.get(col) || [];
      arr.push(j);
      byCol.set(col, arr);
      maxRowsInConnected = Math.max(maxRowsInConnected, arr.length);
    }
    const cols = Array.from(byCol.keys()).sort((a, b) => a - b);
    for (const col of cols) {
      const group = byCol.get(col)!;
      group.forEach((j, rowIdx) => {
        posMap.set(j.jobCode, {
          x: ORIGIN_X + col * COL_GAP,
          y: ORIGIN_Y + rowIdx * ROW_GAP,
        });
      });
    }
    nextStartY = ORIGIN_Y + maxRowsInConnected * ROW_GAP + 30;
  }

  // 2. Lay out standalone nodes in a responsive square-ish multi-column grid
  const GRID_COLS =
    standalone.length <= 3
      ? Math.max(1, standalone.length)
      : Math.max(4, Math.ceil(Math.sqrt(standalone.length)));
  standalone.forEach((j, idx) => {
    const col = idx % GRID_COLS;
    const row = Math.floor(idx / GRID_COLS);
    posMap.set(j.jobCode, {
      x: ORIGIN_X + col * 380,
      y: nextStartY + row * ROW_GAP,
    });
  });

  return posMap;
}

function shouldUseSavedLayouts(list: MigMappingJob[]): Map<string, { x: number; y: number }> | null {
  const saved = new Map<string, { x: number; y: number }>();
  const missing: MigMappingJob[] = [];

  for (const j of list) {
    if (!j.uiLayoutJson) {
      missing.push(j);
      continue;
    }
    try {
      const parsed = JSON.parse(j.uiLayoutJson);
      if (typeof parsed.x === 'number' && typeof parsed.y === 'number') {
        saved.set(j.jobCode, { x: parsed.x, y: parsed.y });
      } else {
        missing.push(j);
      }
    } catch {
      missing.push(j);
    }
  }

  // If no saved positions exist at all, let full topological auto-layout run
  if (saved.size === 0) return null;

  // Validate saved edges follow left-to-right execution order: prerequisite (dep) left -> dependent (j) right
  for (const j of list) {
    const dependentPos = saved.get(j.jobCode);
    if (!dependentPos) continue;
    for (const dep of parseDependsOn(j)) {
      const prerequisitePos = saved.get(dep);
      if (prerequisitePos && dependentPos.x <= prerequisitePos.x + 120) {
        return null;
      }
    }
  }

  // Validate saved nodes do not overlap each other
  const coords = Array.from(saved.values());
  for (let i = 0; i < coords.length; i++) {
    for (let k = i + 1; k < coords.length; k++) {
      if (Math.abs(coords[i].x - coords[k].x) < 280 && Math.abs(coords[i].y - coords[k].y) < 150) {
        return null;
      }
    }
  }

  // Place newly added jobs without uiLayoutJson cleanly below existing saved nodes without discarding saved coords
  if (missing.length > 0) {
    let minX = ORIGIN_X;
    let maxY = ORIGIN_Y;
    for (const pos of coords) {
      minX = Math.min(minX, pos.x);
      maxY = Math.max(maxY, pos.y);
    }
    const startX = Math.max(ORIGIN_X, minX);
    const startY = maxY + ROW_GAP;
    const gridCols =
      missing.length <= 3
        ? Math.max(1, missing.length)
        : Math.max(4, Math.ceil(Math.sqrt(missing.length)));
    missing.forEach((j, idx) => {
      const deps = parseDependsOn(j);
      const savedDepCoords = deps
        .map((d) => saved.get(d))
        .filter((p): p is { x: number; y: number } => Boolean(p));
      if (savedDepCoords.length > 0) {
        const rightMostX = Math.max(...savedDepCoords.map((p) => p.x)) + COL_GAP;
        const avgY = Math.round(
          savedDepCoords.reduce((acc, p) => acc + p.y, 0) / savedDepCoords.length
        );
        let candidateY = avgY;
        const existing = Array.from(saved.values());
        while (
          existing.some(
            (p) => Math.abs(p.x - rightMostX) < 280 && Math.abs(p.y - candidateY) < 180
          )
        ) {
          candidateY += ROW_GAP;
        }
        saved.set(j.jobCode, { x: rightMostX, y: candidateY });
      } else {
        const col = idx % gridCols;
        const row = Math.floor(idx / gridCols);
        saved.set(j.jobCode, {
          x: startX + col * 380,
          y: startY + row * ROW_GAP,
        });
      }
    });
  }

  return saved;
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
          padding: '2px 5px',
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
                  maxWidth: 126,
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
          <span style={{ color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)' }}>
            无（波次 <span className="mono">1</span>）
          </span>
        )}
        <Link2 size={12} color={hovered || open ? 'var(--text-secondary)' : 'var(--text-subtle)'} style={{ marginLeft: 2, flexShrink: 0 }} />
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
  project: MigProject;
  targetDsName?: string;
  onBatchStarted: (batchId: string) => void;
  onJobsChanged?: () => void;
}

export default function DagOrchestrationTab({
  project,
  targetDsName,
  onBatchStarted,
  onJobsChanged,
}: Props) {
  const navigate = useNavigate();
  const [jobs, setJobs] = useState<MigMappingJob[]>([]);
  const [jobsLoaded, setJobsLoaded] = useState(false);
  const jobsRef = useRef<MigMappingJob[]>([]);
  jobsRef.current = jobs;
  const [loading, setLoading] = useState(false);
  const [layoutLoading, setLayoutLoading] = useState(false);

  // ReactFlow instance & node search highlight
  const [rfInstance, setRfInstance] = useState<ReactFlowInstance<
    Node<JobNodeData>,
    Edge<DependencyEdgeData>
  > | null>(null);
  const [searchNodeCode, setSearchNodeCode] = useState<string | undefined>(undefined);
  const [highlightedJobCode, setHighlightedJobCode] = useState<string | null>(null);
  const highlightTimerRef = useRef<number | null>(null);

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

  // Batch config update modal
  const [batchConfigOpen, setBatchConfigOpen] = useState(false);
  const [batchConfigSubmitting, setBatchConfigSubmitting] = useState(false);
  const [batchConfigForm] = Form.useForm<Omit<BatchUpdateJobConfigRequest, 'jobIds'>>();
  const watchedBatchPreClean = Form.useWatch('preCleanMode', batchConfigForm) as string | undefined;
  const watchedClearWhere = Form.useWatch('clearWhereClause', batchConfigForm) as boolean | undefined;

  // Batch lint drawer
  const [batchLintOpen, setBatchLintOpen] = useState(false);
  const [batchLintLoading, setBatchLintLoading] = useState(false);
  const [batchLintResult, setBatchLintResult] = useState<BatchLintResult | null>(null);
  const [batchLintFilter, setBatchLintFilter] = useState<'ALL' | 'ERROR' | 'WARN' | 'PASS'>('ALL');

  // DAG drawer advanced tools: only-dep filter & lineage auto-infer dependency modal
  const [onlyDepsInDag, setOnlyDepsInDag] = useState(false);
  const [inferringDeps, setInferringDeps] = useState(false);
  const [applyingInferredDeps, setApplyingInferredDeps] = useState(false);
  const [inferredDepCandidates, setInferredDepCandidates] = useState<
    Array<{
      key: string;
      fromJobCode: string;
      fromJobName: string;
      toJobId: string;
      toJobCode: string;
      toJobName: string;
      kind: string;
      detail?: string;
    }>
  >([]);
  const [selectedInferredKeys, setSelectedInferredKeys] = useState<string[]>([]);
  const [ignoredSourceTables, setIgnoredSourceTables] = useState<string[]>(() =>
    parseIgnoredTablesFromConfig(project.globalConfigJson)
  );

  const loadDeletedJobs = useCallback(
    async (silent = false) => {
      if (!silent) setJobRecycleLoading(true);
      try {
        const list = await api.listDeletedJobs(project.id);
        setDeletedJobs(list);
      } catch (e: unknown) {
        if (!silent) {
          message.error(e instanceof Error ? e.message : '加载映射任务回收站失败');
        }
      } finally {
        if (!silent) setJobRecycleLoading(false);
      }
    },
    [project.id]
  );

  // Recycle bin list is loaded on demand when the drawer opens (avoids eager request on tab mount)
  const [batchOpLoading, setBatchOpLoading] = useState<'enable' | 'disable' | 'delete' | 'export' | null>(null);

  // DAG canvas is completely tucked away in an on-demand Drawer (zero space on task list page)
  const [isDagCanvasVisible, setIsDagCanvasVisible] = useState(false);
  const dagVisibleRef = useRef(false);
  dagVisibleRef.current = isDagCanvasVisible;
  const [selectedJobIds, setSelectedJobIds] = useState<string[]>([]);
  const selectedIdsRef = useRef<string[]>([]);
  selectedIdsRef.current = selectedJobIds;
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
  const [nodes, setNodes, onNodesChange] = useNodesState<Node<JobNodeData>>([]);
  const [edges, setEdges, onEdgesChange] = useEdgesState<Edge<DependencyEdgeData>>([]);

  // Quick create Job modal
  const [createOpen, setCreateOpen] = useState(false);
  const [creatingJob, setCreatingJob] = useState(false);
  const [createSourceMode, setCreateSourceMode] = useState<'SINGLE' | 'JOIN' | 'UNION' | 'CUSTOM_SQL'>('SINGLE');
  const [showModeGuide, setShowModeGuide] = useState(false);
  const [srcTables, setSrcTables] = useState<TableSummary[]>([]);
  const [tgtTables, setTgtTables] = useState<TableSummary[]>([]);
  const [srcTablesLoading, setSrcTablesLoading] = useState(false);
  const [tgtTablesLoading, setTgtTablesLoading] = useState(false);
  const lastSrcFetchRef = useRef(0);
  const lastTgtFetchRef = useRef(0);
  const [form] = Form.useForm();
  const watchedSourceTable = Form.useWatch('sourceTable', form) as string | undefined;
  const watchedJoinTables = Form.useWatch('joinTables', form) as string[] | undefined;
  const watchedUnionTables = Form.useWatch('unionTables', form) as string[] | undefined;
  const watchedTargetTables = Form.useWatch('targetTables', form) as string[] | undefined;

  useEffect(() => {
    return () => {
      if (highlightTimerRef.current) {
        window.clearTimeout(highlightTimerRef.current);
      }
    };
  }, []);

  const jobCodeToName = useMemo(
    () => new Map(jobs.map((j) => [j.jobCode, j.jobName])),
    [jobs]
  );

  // Memoize source/target summary per job to avoid repeated JSON.parse in filters & table render()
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

  const srcTableOptions = useMemo(() => buildTableSelectOptions(srcTables), [srcTables]);
  const tgtTableOptions = useMemo(() => buildTableSelectOptions(tgtTables), [tgtTables]);

  const openEditor = useCallback(
    (jobId: string) => {
      navigate(`/projects/${project.id}/jobs/${jobId}/editor`);
    },
    [navigate, project.id]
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

  const syncWavesOntoNodes = useCallback(
    (nextList: MigMappingJob[]) => {
      const nextWaves = computeWaveMap(nextList);
      setNodes((prev) =>
        prev.map((n) => {
          const nextWave = nextWaves.get(n.id) || 1;
          const updatedJob = nextList.find((j) => j.jobCode === n.id) || n.data.job;
          if (n.data.wave === nextWave && n.data.job === updatedJob) return n;
          return {
            ...n,
            data: {
              ...n.data,
              job: updatedJob,
              wave: nextWave,
            },
          };
        })
      );
    },
    [setNodes]
  );

  const persistJobDependsOn = useCallback(
    async (targetJob: MigMappingJob, nextDeps: string[], note: string) => {
      const nextDependsOnJson = JSON.stringify(nextDeps);
      // Lightweight metadata update: omit dslJson so backend preserves stored CLOB and syncs dependsOn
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
      syncWavesOntoNodes(nextList);
      return updated;
    },
    [syncWavesOntoNodes]
  );

  const handleDeleteDependencyRef = useRef<
    (prerequisiteCode: string, dependentCode: string) => Promise<void>
  >(async () => {});

  const makeDependencyEdge = useCallback(
    (prerequisiteCode: string, dependentCode: string): Edge<DependencyEdgeData> => ({
      id: `${prerequisiteCode}->${dependentCode}`,
      type: 'dependency',
      source: prerequisiteCode,
      target: dependentCode,
      animated: true,
      style: { stroke: 'var(--accent-blue)', strokeWidth: 1.8 },
      markerEnd: { type: MarkerType.ArrowClosed, color: 'var(--accent-blue)' },
      data: {
        onDeleteEdge: (src, tgt) => {
          void handleDeleteDependencyRef.current(src, tgt);
        },
      },
    }),
    []
  );

  const handleDeleteDependency = useCallback(
    async (prerequisiteCode: string, dependentCode: string) => {
      // Edge prerequisiteCode (left) -> dependentCode (right): dependentCode depends on prerequisiteCode
      const currentJobs = jobsRef.current;
      const dependentJob = currentJobs.find((j) => j.jobCode === dependentCode);
      if (!dependentJob) return;
      const curDeps = parseDependsOn(dependentJob);
      if (!curDeps.includes(prerequisiteCode)) return;
      const nextDeps = curDeps.filter((d) => d !== prerequisiteCode);
      const prerequisiteName =
        currentJobs.find((j) => j.jobCode === prerequisiteCode)?.jobName || prerequisiteCode;
      try {
        await persistJobDependsOn(
          dependentJob,
          nextDeps,
          `画布解除依赖 ${prerequisiteCode} -> ${dependentCode}`
        );
        setEdges((prev) =>
          prev.filter((e) => !(e.source === prerequisiteCode && e.target === dependentCode))
        );
        const toastKey = `undo-dep-${prerequisiteCode}-${dependentCode}-${Date.now()}`;
        message.open({
          key: toastKey,
          type: 'success',
          duration: 6,
          content: (
            <span style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
              <span>
                已解除执行顺序：「{prerequisiteName}」→「{dependentJob.jobName}」
              </span>
              <Button
                type="link"
                size="small"
                style={{ padding: 0, height: 'auto' }}
                icon={<Undo2 size={12} />}
                onClick={async () => {
                  message.destroy(toastKey);
                  const latestDep = jobsRef.current.find((j) => j.jobCode === dependentCode);
                  if (!latestDep) return;
                  const latestDeps = parseDependsOn(latestDep);
                  if (latestDeps.includes(prerequisiteCode)) return;
                  if (wouldCreateCycle(jobsRef.current, dependentCode, prerequisiteCode)) {
                    message.error('撤销失败：当前连线已导致循环依赖');
                    return;
                  }
                  try {
                    await persistJobDependsOn(
                      latestDep,
                      [...latestDeps, prerequisiteCode],
                      `撤销解除依赖 ${prerequisiteCode} -> ${dependentCode}`
                    );
                    setEdges((prev) => {
                      if (
                        prev.some(
                          (e) => e.source === prerequisiteCode && e.target === dependentCode
                        )
                      ) {
                        return prev;
                      }
                      return [...prev, makeDependencyEdge(prerequisiteCode, dependentCode)];
                    });
                    message.success('已撤销删除依赖');
                  } catch (err: unknown) {
                    message.error(err instanceof Error ? err.message : '撤销删除依赖失败');
                  }
                }}
              >
                撤销删除依赖
              </Button>
            </span>
          ),
        });
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '解除依赖失败');
      }
    },
    [makeDependencyEdge, persistJobDependsOn, setEdges]
  );

  handleDeleteDependencyRef.current = handleDeleteDependency;

  const handleConnect = useCallback(
    async (connection: Connection) => {
      const { source, target } = connection;
      if (!source || !target) return;
      if (source === target) {
        message.warning('不能将任务连接到自身');
        return;
      }
      // Intuitive left-to-right execution order:
      // source = prerequisite (runs first, left) -> target = dependent (runs after, right)
      const currentJobs = jobsRef.current;
      const prerequisiteJob = currentJobs.find((j) => j.jobCode === source);
      const dependentJob = currentJobs.find((j) => j.jobCode === target);
      if (!prerequisiteJob || !dependentJob) return;

      const curDeps = parseDependsOn(dependentJob);
      if (curDeps.includes(source)) {
        message.info(`「${dependentJob.jobName}」已设置前置任务「${prerequisiteJob.jobName}」`);
        return;
      }
      if (wouldCreateCycle(currentJobs, target, source)) {
        message.error(
          `无法连接：「${prerequisiteJob.jobName}」→「${dependentJob.jobName}」会形成循环依赖！`
        );
        return;
      }

      const nextDeps = [...curDeps, source];
      try {
        await persistJobDependsOn(
          dependentJob,
          nextDeps,
          `画布建立前置顺序 ${source} -> ${target}`
        );
        setEdges((prev) => {
          if (prev.some((e) => e.source === source && e.target === target)) return prev;
          return [...prev, makeDependencyEdge(source, target)];
        });
        message.success(
          `已建立执行顺序：「${prerequisiteJob.jobName}」完成后再执行「${dependentJob.jobName}」`
        );
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '保存依赖关系失败');
      }
    },
    [makeDependencyEdge, persistJobDependsOn, setEdges]
  );

  const handleEdgesDelete = useCallback(
    async (deletedEdges: Edge[]) => {
      if (deletedEdges.length === 0) return;
      if (deletedEdges.length === 1) {
        await handleDeleteDependency(deletedEdges[0].source, deletedEdges[0].target);
        return;
      }
      // Group deleted edges by dependentCode (target) so each dependent job persists in a single PUT
      const grouped = new Map<string, Set<string>>();
      for (const edge of deletedEdges) {
        const set = grouped.get(edge.target) || new Set<string>();
        set.add(edge.source);
        grouped.set(edge.target, set);
      }
      let removedCount = 0;
      const removedPairs = new Set<string>();
      const tasks = Array.from(grouped.entries()).map(async ([dependentCode, prereqsToRemove]) => {
        const dependentJob = jobsRef.current.find((j) => j.jobCode === dependentCode);
        if (!dependentJob) return;
        const curDeps = parseDependsOn(dependentJob);
        const nextDeps = curDeps.filter((d) => !prereqsToRemove.has(d));
        if (nextDeps.length === curDeps.length) return;
        try {
          await persistJobDependsOn(
            dependentJob,
            nextDeps,
            `画布批量解除 ${curDeps.length - nextDeps.length} 条前置依赖`
          );
          for (const src of prereqsToRemove) {
            if (curDeps.includes(src)) {
              removedPairs.add(`${src}->${dependentCode}`);
              removedCount += 1;
            }
          }
        } catch (e: unknown) {
          message.error(e instanceof Error ? e.message : `解除「${dependentJob.jobName}」依赖失败`);
        }
      });
      await Promise.allSettled(tasks);
      if (removedPairs.size > 0) {
        setEdges((prev) => prev.filter((e) => !removedPairs.has(`${e.source}->${e.target}`)));
        message.success(`已解除 ${removedCount} 条执行依赖关系`);
      }
    },
    [handleDeleteDependency, persistJobDependsOn, setEdges]
  );

  const handleSaveInlineDeps = useCallback(
    async (job: MigMappingJob, nextDeps: string[]) => {
      try {
        await persistJobDependsOn(job, nextDeps, `表格编辑前置依赖 ${job.jobCode}`);
        setEdges((prev) => {
          const others = prev.filter((e) => e.target !== job.jobCode);
          const validCodes = new Set(jobsRef.current.map((j) => j.jobCode));
          const added = nextDeps
            .filter((dep) => validCodes.has(dep) && dep !== job.jobCode)
            .map((dep) => makeDependencyEdge(dep, job.jobCode));
          return [...others, ...added];
        });
        message.success(`已更新「${job.jobName}」的前置依赖`);
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '更新前置依赖失败');
        throw e;
      }
    },
    [makeDependencyEdge, persistJobDependsOn, setEdges]
  );

  const handleNodeDragStop = useCallback(async (_: unknown, node: Node<JobNodeData>) => {
    const job = jobsRef.current.find((j) => j.jobCode === node.id);
    if (!job) return;
    const nextX = Math.round(node.position.x);
    const nextY = Math.round(node.position.y);
    if (job.uiLayoutJson) {
      try {
        const oldPos = JSON.parse(job.uiLayoutJson);
        if (Math.abs((oldPos.x ?? 0) - nextX) <= 2 && Math.abs((oldPos.y ?? 0) - nextY) <= 2) {
          return;
        }
      } catch {
        // continue saving
      }
    }
    const nextLayout = JSON.stringify({ x: nextX, y: nextY });
    try {
      const saved = await api.updateJob(
        job.id,
        {
          id: job.id,
          projectId: job.projectId,
          jobCode: job.jobCode,
          jobName: job.jobName,
          enabled: job.enabled,
          dependsOnJson: job.dependsOnJson,
          uiLayoutJson: nextLayout,
        },
        '画布调整节点位置',
        true
      );
      setJobs((prev) => prev.map((j) => (j.id === saved.id ? { ...saved, dslJson: undefined } : j)));
    } catch {
      // silent fallback for layout save
    }
  }, []);

  const runBatchConfirmed = useCallback(
    async (jobIds?: string[], singleJobId?: string) => {
      if (singleJobId) setRunningJobId(singleJobId);
      else setStartingBatch(true);
      try {
        const isPartial = Array.isArray(jobIds) && jobIds.length > 0;
        const batch = await api.startBatch(project.id, isPartial ? jobIds : undefined);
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
    [onBatchStarted, project.id]
  );

  const executeBatch = useCallback(
    async (jobIds?: string[], singleJobId?: string, skipPendingReviewPrompt = false) => {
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
        const hits = await api.checkTruncateTargets(project.id, isPartial ? jobIds : undefined);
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
    [project.id, runBatchConfirmed]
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
        executeBatch(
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

  const handleNodeClick = useCallback((event: React.MouseEvent, node: Node<JobNodeData>) => {
    if (!(event.ctrlKey || event.metaKey || event.shiftKey)) return;
    const job = node.data.job;
    setSelectedJobIds((prev) =>
      prev.includes(job.id) ? prev.filter((id) => id !== job.id) : [...prev, job.id]
    );
  }, []);

  // Sync visual selection ring, search highlight, and single-run loading onto DAG nodes
  useEffect(() => {
    const idSet = new Set(selectedJobIds);
    setNodes((prev) =>
      prev.map((n) => {
        const nextSel = idSet.has(n.data.job.id);
        const nextHl = highlightedJobCode === n.id;
        const nextRun = runningJobId === n.data.job.id;
        if (
          n.data.isSelected === nextSel &&
          n.data.isHighlighted === nextHl &&
          n.data.isRunningSingle === nextRun
        ) {
          return n;
        }
        return {
          ...n,
          data: {
            ...n.data,
            isSelected: nextSel,
            isHighlighted: nextHl,
            isRunningSingle: nextRun,
          },
        };
      })
    );
  }, [selectedJobIds, highlightedJobCode, runningJobId, setNodes]);

  const buildGraph = useCallback(
    (list: MigMappingJob[], forceAutoLayout = false, onlyDepsOverride?: boolean) => {
      const filterOnlyDeps = onlyDepsOverride ?? onlyDepsInDag;
      const validAllCodes = new Set(list.map((j) => j.jobCode));
      let graphList = list;
      if (filterOnlyDeps) {
        const connectedCodes = new Set<string>();
        for (const j of list) {
          const deps = parseDependsOn(j).filter((d) => validAllCodes.has(d) && d !== j.jobCode);
          if (deps.length > 0) {
            connectedCodes.add(j.jobCode);
            deps.forEach((d) => connectedCodes.add(d));
          }
        }
        graphList = list.filter((j) => connectedCodes.has(j.jobCode));
      }

      const autoPositions = computeTopologicalLayout(graphList);
      const validSaved = forceAutoLayout || filterOnlyDeps ? null : shouldUseSavedLayouts(graphList);
      const selectedSet = new Set(selectedIdsRef.current);
      const nextWaves = computeWaveMap(list);

      const nextNodes: Node<JobNodeData>[] = graphList.map((j) => {
        const pos = validSaved?.get(j.jobCode) || autoPositions.get(j.jobCode) || { x: 60, y: 80 };
        const { sourceLabel, targetLabels } = extractSourceTargetSummary(j);
        return {
          id: j.jobCode,
          type: 'mappingJob',
          position: pos,
          deletable: false,
          data: {
            job: j,
            sourceLabel,
            targetLabels,
            wave: nextWaves.get(j.jobCode) || 1,
            isSelected: selectedSet.has(j.id),
            isHighlighted: false,
            isRunningSingle: false,
            onEdit: openEditor,
            onRunSingle: handleRunSingle,
            onToggleSelect: handleToggleSelectJob,
            onOpenFieldReviews: handleOpenReviewTracker,
          },
        };
      });

      const validCodes = new Set(graphList.map((j) => j.jobCode));
      const nextEdges: Edge<DependencyEdgeData>[] = [];
      for (const j of graphList) {
        const deps = parseDependsOn(j);
        for (const dep of deps) {
          if (validCodes.has(dep) && dep !== j.jobCode) {
            // Left-to-right execution flow: prerequisite (dep) -> dependent (j)
            nextEdges.push(makeDependencyEdge(dep, j.jobCode));
          }
        }
      }
      setNodes(nextNodes);
      setEdges(nextEdges);
    },
    [
      handleOpenReviewTracker,
      handleRunSingle,
      handleToggleSelectJob,
      makeDependencyEdge,
      onlyDepsInDag,
      openEditor,
      setEdges,
      setNodes,
    ]
  );

  const handleAutoLayout = useCallback(async () => {
    const list = jobsRef.current;
    if (list.length === 0) return;
    setLayoutLoading(true);
    const autoPositions = computeTopologicalLayout(list);
    buildGraph(list, true);

    const syncedList = list.map((j) => {
      const pos = autoPositions.get(j.jobCode);
      return pos ? { ...j, uiLayoutJson: JSON.stringify(pos) } : j;
    });
    jobsRef.current = syncedList;
    setJobs(syncedList);

    requestAnimationFrame(() => {
      rfInstance?.fitView({ padding: 0.16, duration: 300 });
    });

    try {
      const layoutUpdates: Array<{ id: string; uiLayoutJson: string }> = [];
      for (const j of list) {
        const pos = autoPositions.get(j.jobCode);
        if (pos) {
          layoutUpdates.push({ id: j.id, uiLayoutJson: JSON.stringify(pos) });
        }
      }
      if (layoutUpdates.length > 0) {
        await api.batchUpdateJobLayouts(project.id, layoutUpdates);
      }
      message.success('已按拓扑波次自动整理画布布局');
    } catch {
      message.warning('画布已重新排列，但部分节点位置未能持久化到服务端');
    } finally {
      setLayoutLoading(false);
    }
  }, [buildGraph, project.id, rfInstance]);

  const handleLocateNode = useCallback(
    (jobCode: string | undefined) => {
      setSearchNodeCode(jobCode);
      if (!jobCode) {
        setHighlightedJobCode(null);
        return;
      }
      const targetNode = nodes.find((n) => n.id === jobCode);
      if (targetNode && rfInstance) {
        rfInstance.setCenter(targetNode.position.x + 160, targetNode.position.y + 85, {
          zoom: 0.95,
          duration: 350,
        });
        setHighlightedJobCode(jobCode);
        if (highlightTimerRef.current) {
          window.clearTimeout(highlightTimerRef.current);
        }
        highlightTimerRef.current = window.setTimeout(() => {
          setHighlightedJobCode(null);
        }, 2800);
      }
    },
    [nodes, rfInstance]
  );

  const loadDagSummary = useCallback(async () => {
    setLoading(true);
    try {
      const list = await api.listJobs(project.id);
      setJobs(list);
      setJobsLoaded(true);
      const existingIds = new Set(list.map((j) => j.id));
      setSelectedJobIds((prev) => prev.filter((id) => existingIds.has(id)));
      if (dagVisibleRef.current && list.length > 0) {
        buildGraph(list);
      } else {
        setNodes([]);
        setEdges([]);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载映射任务失败');
    } finally {
      setLoading(false);
    }
  }, [project.id, buildGraph, setNodes, setEdges]);

  const loadJobs = useCallback(async () => {
    await loadDagSummary();
  }, [loadDagSummary]);

  useEffect(() => {
    setIsDagCanvasVisible(false);
    setToolsMenuOpen(false);
    dagVisibleRef.current = false;
    setOnlyDepsInDag(false);
    setIgnoredSourceTables(parseIgnoredTablesFromConfig(project.globalConfigJson));
    setJobsLoaded(false);
    setPage(1);
    setKeywordInput('');
    setMappingTypeFilter(undefined);
    setEnabledFilter(undefined);
    setOnlyNeedConfig(false);
    setOnlyPendingReview(false);
    setReviewTrackerOpen(false);
    setReviewTrackerJobFilter(null);
    setPendingRunConfirm(null);
    loadDagSummary();
  }, [project.id]);

  useEffect(() => {
    const consumePending = (detail?: { projectId?: string; createdTables?: string[] }) => {
      let targetProjectId = detail?.projectId;
      let createdTables = detail?.createdTables;
      if (!targetProjectId) {
        try {
          const raw = sessionStorage.getItem(PENDING_BATCH_GEN_KEY);
          if (!raw) return;
          const parsed = JSON.parse(raw) as { projectId?: string; createdTables?: string[]; ts?: number };
          if (!parsed || parsed.projectId !== project.id) return;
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
      if (targetProjectId !== project.id) return;
      try {
        sessionStorage.removeItem(PENDING_BATCH_GEN_KEY);
      } catch {
        // ignore storage errors
      }
      void refreshTargetTables(true);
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
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [project.id]);

  const refreshSourceTables = async (force = false) => {
    const now = Date.now();
    if (!force && now - lastSrcFetchRef.current < 1500) return;
    lastSrcFetchRef.current = now;
    setSrcTablesLoading(true);
    try {
      const list = await api.listTables(project.sourceDsId, project.sourceSchema);
      setSrcTables(list);
    } catch {
      // allow manual entry
    } finally {
      setSrcTablesLoading(false);
    }
  };

  const refreshTargetTables = async (force = false) => {
    const now = Date.now();
    if (!force && now - lastTgtFetchRef.current < 1500) return;
    lastTgtFetchRef.current = now;
    setTgtTablesLoading(true);
    try {
      const list = await api.listTables(project.targetDsId, project.targetSchema);
      setTgtTables(list);
    } catch {
      // allow manual entry
    } finally {
      setTgtTablesLoading(false);
    }
  };

  const jobsCoverageKey = useMemo(() => {
    if (!jobsLoaded) return '';
    const enabledCount = jobs.filter((j) => j.enabled === 1).length;
    return `${jobs.length}:${enabledCount}:${coverageRefreshTick}`;
  }, [jobsLoaded, jobs, coverageRefreshTick]);

  useEffect(() => {
    if (!jobsCoverageKey) return;
    let active = true;
    api
      .getTableCoverage(project.id, false, true)
      .then((r) => {
        if (active) {
          setCoverageSummary({
            mappedCount: r.mappedCount,
            totalSourceTables: r.totalSourceTables,
            ignoredCount: r.ignoredCount,
            unmappedNonEmptyCount: r.unmappedNonEmptyCount,
          });
        }
      })
      .catch(() => {
        // non-blocking indicator
      });
    return () => {
      active = false;
    };
  }, [project.id, jobsCoverageKey]);

  const handleOpenCreate = () => {
    setToolsMenuOpen(false);
    form.resetFields();
    setCreateSourceMode('SINGLE');
    setShowModeGuide(false);
    setCreateOpen(true);
    refreshSourceTables(false);
    refreshTargetTables(false);
  };

  const handleOpenCreateForTable = (tableName: string, comment?: string) => {
    form.resetFields();
    setCreateSourceMode('SINGLE');
    setShowModeGuide(false);
    const baseName =
      comment && comment.trim().length > 0 && comment.trim().length <= 24
        ? `${comment.trim()}迁移`
        : `${tableName}迁移`;
    const uniqueName = jobs.some((j) => j.jobName.trim().toLowerCase() === baseName.toLowerCase())
      ? `${baseName}_${tableName}`
      : baseName;
    form.setFieldsValue({
      jobName: uniqueName,
      sourceTable: tableName,
    });
    setCreateOpen(true);
    refreshSourceTables(false);
    refreshTargetTables(false);
  };

  const handleCreateJob = async () => {
    const vals = await form.validateFields();
    const sourceSpec: MappingJobDsl['source'] = {
      mode: createSourceMode,
      splitConfig: {
        strategy:
          createSourceMode === 'UNION' || createSourceMode === 'CUSTOM_SQL'
            ? 'SINGLE_STREAM'
            : 'AUTO',
        shardCount: createSourceMode === 'UNION' || createSourceMode === 'CUSTOM_SQL' ? 1 : 0,
      },
    };

    if (createSourceMode === 'SINGLE') {
      sourceSpec.baseTable = {
        alias: 's',
        schema: project.sourceSchema,
        table: vals.sourceTable,
        pkColumns: [],
      };
      sourceSpec.joins = [];
    } else if (createSourceMode === 'JOIN') {
      sourceSpec.baseTable = {
        alias: 't0',
        schema: project.sourceSchema,
        table: vals.sourceTable,
        pkColumns: [],
      };
      const joinList: string[] = vals.joinTables || [];
      sourceSpec.joins = joinList.map((tbl, idx) => ({
        type: 'LEFT_JOIN',
        alias: `j${idx + 1}`,
        schema: project.sourceSchema,
        table: tbl,
        on: '',
      }));
    } else if (createSourceMode === 'UNION') {
      const unionList: string[] = vals.unionTables || [];
      sourceSpec.unionSources = unionList.map((tbl) => ({
        schema: project.sourceSchema,
        table: tbl,
        selectColumns: [],
        whereClause: '',
      }));
    } else if (createSourceMode === 'CUSTOM_SQL') {
      sourceSpec.customSql = (vals.customSql || '').trim();
    }

    const trimmedJobName = (vals.jobName || '').trim();
    const dsl: MappingJobDsl = {
      jobName: trimmedJobName,
      dependsOn: vals.dependsOn || [],
      source: sourceSpec,
      contextVars: [],
      targets: (vals.targetTables as string[]).map((tbl, i) => ({
        targetId: `t_${i + 1}`,
        schema: project.targetSchema,
        table: tbl,
        pkStrategy: { mode: 'KEEP_SOURCE', autoSyncSeq: true },
        writeStrategy: { writeMode: 'AUTO', preCleanMode: 'NONE', batchSize: 5000 },
        routeCondition: 'true',
        fieldMappings: [],
      })),
      runtimePolicy: {
        maxDirtyRows: 10000,
        maxDirtyRatio: 0.05,
        stripNul: true,
        parallelShards: 4,
        fetchSize: 2000,
      },
    };
    setCreatingJob(true);
    try {
      const created = await api.createJob(
        {
          projectId: project.id,
          jobName: trimmedJobName,
          enabled: 1,
          dslJson: JSON.stringify(dsl, null, 2),
          dependsOnJson: JSON.stringify(vals.dependsOn || []),
        },
        '新建映射任务'
      );
      message.success('映射任务已创建，正在打开可视化映射编辑器...');
      setCreateOpen(false);
      openEditor(created.id);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '创建任务失败');
    } finally {
      setCreatingJob(false);
    }
  };

  const handleStartRenameJob = (r: MigMappingJob) => {
    setRenamingJobId(r.id);
    setRenameJobDraft(r.jobName || '');
  };

  const handleCancelRenameJob = () => {
    if (savingJobName) return;
    setRenamingJobId(null);
    setRenameJobDraft('');
  };

  const handleSaveRenameJob = async (r: MigMappingJob) => {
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
      setNodes((prev) =>
        prev.map((n) =>
          n.data.job.id === r.id ? { ...n, data: { ...n.data, job: updated } } : n
        )
      );
      setRenamingJobId(null);
      onJobsChanged?.();
      message.success(`任务名称已修改为「${updated.jobName}」`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '修改任务名称失败');
    } finally {
      setSavingJobName(false);
    }
  };

  const handleToggleJobEnabled = async (r: MigMappingJob, checked: boolean) => {
    const nextEnabled: 0 | 1 = checked ? 1 : 0;
    setTogglingJobId(r.id);
    // Optimistically update jobs and the single DAG node without wiping viewport
    const patchJob = (j: MigMappingJob) => (j.id === r.id ? { ...j, enabled: nextEnabled } : j);
    setJobs((prev) => {
      const next = prev.map(patchJob);
      jobsRef.current = next;
      return next;
    });
    setNodes((prev) =>
      prev.map((n) =>
        n.data.job.id === r.id
          ? { ...n, data: { ...n.data, job: { ...n.data.job, enabled: nextEnabled } } }
          : n
      )
    );
    try {
      await api.batchSetJobsEnabled(project.id, [r.id], nextEnabled);
      message.success(checked ? `已启用任务「${r.jobName}」` : `已停用任务「${r.jobName}」`);
    } catch (e: unknown) {
      // Revert optimistic update
      const revert = (j: MigMappingJob) => (j.id === r.id ? { ...j, enabled: r.enabled } : j);
      setJobs((prev) => {
        const next = prev.map(revert);
        jobsRef.current = next;
        return next;
      });
      setNodes((prev) =>
        prev.map((n) =>
          n.data.job.id === r.id
            ? { ...n, data: { ...n.data, job: { ...n.data.job, enabled: r.enabled } } }
            : n
        )
      );
      message.error(e instanceof Error ? e.message : '更新任务启用状态失败');
    } finally {
      setTogglingJobId(null);
    }
  };

  const handleToggleOnlyDepsInDag = useCallback(
    (checked: boolean) => {
      setOnlyDepsInDag(checked);
      if (dagVisibleRef.current && jobsRef.current.length > 0) {
        buildGraph(jobsRef.current, false, checked);
        requestAnimationFrame(() => {
          rfInstance?.fitView({ padding: 0.2, duration: 260 });
        });
      }
    },
    [buildGraph, rfInstance]
  );

  const handleSelectDownstreamSubtree = useCallback(() => {
    if (selectedJobIds.length === 0) {
      message.info('请先勾选至少 1 个起始任务节点');
      return;
    }
    const byId = new Map(jobsRef.current.map((j) => [j.id, j]));
    const nextIds = new Set<string>(selectedJobIds);
    const visitedCodes = new Set<string>();
    const queue: string[] = [];
    selectedJobIds.forEach((id) => {
      const job = byId.get(id);
      if (job && !visitedCodes.has(job.jobCode)) {
        visitedCodes.add(job.jobCode);
        queue.push(job.jobCode);
      }
    });
    while (queue.length > 0) {
      const code = queue.shift()!;
      const children = dependentsByJobCode.get(code) || [];
      for (const child of children) {
        if (!visitedCodes.has(child.jobCode)) {
          visitedCodes.add(child.jobCode);
          nextIds.add(child.id);
          queue.push(child.jobCode);
        }
      }
    }
    const added = nextIds.size - selectedJobIds.length;
    setSelectedJobIds(Array.from(nextIds));
    if (added > 0) {
      message.success(`已自动追加选中 ${added} 个下游依赖任务（共选中 ${nextIds.size} 个任务）`);
    } else {
      message.info('所选任务当前没有未选中的下游依赖任务');
    }
  }, [dependentsByJobCode, selectedJobIds]);

  const handleInferDepsFromLineage = useCallback(async () => {
    setInferringDeps(true);
    try {
      const lineage = await api.getProjectLineage(project.id, false);
      const currentJobs = jobsRef.current;
      const byId = new Map(currentJobs.map((j) => [j.id, j]));
      const depMap = new Map<string, string[]>();
      currentJobs.forEach((j) => depMap.set(j.jobCode, [...parseDependsOn(j)]));

      const seen = new Set<string>();
      const candidates: Array<{
        key: string;
        fromJobCode: string;
        fromJobName: string;
        toJobId: string;
        toJobCode: string;
        toJobName: string;
        kind: string;
        detail?: string;
      }> = [];

      for (const cl of lineage.crossJobLinks || []) {
        if (cl.kind !== 'ID_MAP' && cl.kind !== 'TARGET_LOOKUP') continue;
        if (cl.fromJobId === cl.toJobId) continue;
        const fromJob = byId.get(cl.fromJobId);
        const toJob = byId.get(cl.toJobId);
        if (!fromJob || !toJob) continue;
        const existingDeps = depMap.get(toJob.jobCode) || [];
        if (existingDeps.includes(fromJob.jobCode)) continue;
        const pairKey = `${fromJob.jobCode}->${toJob.jobCode}`;
        if (seen.has(pairKey)) continue;
        if (wouldCreateCycleWithMap(depMap, toJob.jobCode, fromJob.jobCode)) continue;
        seen.add(pairKey);
        candidates.push({
          key: pairKey,
          fromJobCode: fromJob.jobCode,
          fromJobName: fromJob.jobName,
          toJobId: toJob.id,
          toJobCode: toJob.jobCode,
          toJobName: toJob.jobName,
          kind: cl.kind,
          detail: cl.detail,
        });
      }

      if (candidates.length === 0) {
        message.success('未发现缺失的 ID_MAP / TARGET_LOOKUP 跨任务依赖，当前 DAG 顺序已完整');
        return;
      }
      setInferredDepCandidates(candidates);
      setSelectedInferredKeys(candidates.map((c) => c.key));
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '自动推演跨任务依赖失败');
    } finally {
      setInferringDeps(false);
    }
  }, [project.id]);

  const handleApplyInferredDeps = useCallback(async () => {
    const picked = inferredDepCandidates.filter((c) => selectedInferredKeys.includes(c.key));
    if (picked.length === 0) {
      setInferredDepCandidates([]);
      return;
    }
    setApplyingInferredDeps(true);
    try {
      const grouped = new Map<string, string[]>();
      for (const item of picked) {
        const arr = grouped.get(item.toJobCode) || [];
        arr.push(item.fromJobCode);
        grouped.set(item.toJobCode, arr);
      }
      let addedCount = 0;
      for (const [toCode, newPrereqs] of grouped.entries()) {
        const toJob = jobsRef.current.find((j) => j.jobCode === toCode);
        if (!toJob) continue;
        const merged = Array.from(new Set([...parseDependsOn(toJob), ...newPrereqs]));
        await persistJobDependsOn(toJob, merged, `血缘自动推演补全 ${newPrereqs.length} 条依赖`);
        addedCount += newPrereqs.length;
      }
      setInferredDepCandidates([]);
      setSelectedInferredKeys([]);
      if (dagVisibleRef.current) {
        buildGraph(jobsRef.current, true);
        requestAnimationFrame(() => {
          rfInstance?.fitView({ padding: 0.18, duration: 280 });
        });
      }
      message.success(`已自动补全 ${addedCount} 条前置依赖并重新排版 DAG`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '应用自动推演依赖失败');
    } finally {
      setApplyingInferredDeps(false);
    }
  }, [buildGraph, inferredDepCandidates, persistJobDependsOn, rfInstance, selectedInferredKeys]);

  const handleCloneJob = async (r: MigMappingJob) => {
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
  };

  const handleOpenBatchConfig = () => {
    if (selectedJobIds.length === 0) return;
    batchConfigForm.resetFields();
    setBatchConfigOpen(true);
  };

  const handleSubmitBatchConfig = async () => {
    if (selectedJobIds.length === 0) return;
    const vals = await batchConfigForm.validateFields();
    const payload: BatchUpdateJobConfigRequest = { jobIds: selectedJobIds };
    let hasAnyField = false;
    if (vals.writeMode) {
      payload.writeMode = vals.writeMode;
      hasAnyField = true;
    }
    if (vals.preCleanMode) {
      payload.preCleanMode = vals.preCleanMode;
      hasAnyField = true;
    }
    if (typeof vals.batchSize === 'number') {
      payload.batchSize = vals.batchSize;
      hasAnyField = true;
    }
    if (typeof vals.fetchSize === 'number') {
      payload.fetchSize = vals.fetchSize;
      hasAnyField = true;
    }
    if (typeof vals.parallelShards === 'number') {
      payload.parallelShards = vals.parallelShards;
      hasAnyField = true;
    }
    if (typeof vals.maxDirtyRows === 'number') {
      payload.maxDirtyRows = vals.maxDirtyRows;
      hasAnyField = true;
    }
    if (typeof vals.maxDirtyRatio === 'number') {
      payload.maxDirtyRatio = vals.maxDirtyRatio;
      hasAnyField = true;
    }
    if (vals.onExceedLen) {
      payload.onExceedLen = vals.onExceedLen;
      hasAnyField = true;
    }
    if (vals.clearWhereClause) {
      payload.clearWhereClause = true;
      hasAnyField = true;
    } else if (vals.whereClause && vals.whereClause.trim().length > 0) {
      payload.whereClause = vals.whereClause.trim();
      hasAnyField = true;
    }
    if (!hasAnyField) {
      message.warning('请至少填写或勾选一项需要批量修改的配置');
      return;
    }
    setBatchConfigSubmitting(true);
    try {
      const res = await api.batchUpdateJobConfig(project.id, payload);
      setBatchConfigOpen(false);
      await loadJobs();
      onJobsChanged?.();
      if (res.errors && res.errors.length > 0) {
        message.warning(
          `批量改配置完成：更新 ${res.updatedCount} 个，跳过 ${res.skippedCount} 个，异常 ${res.errors.length} 个（${res.errors[0]}）`
        );
      } else {
        message.success(`已批量更新 ${res.updatedCount} 个映射任务的配置`);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量修改任务配置失败');
    } finally {
      setBatchConfigSubmitting(false);
    }
  };

  const handleRunBatchLint = async (targetJobIds?: string[]) => {
    setBatchLintOpen(true);
    setBatchLintLoading(true);
    setBatchLintFilter('ALL');
    setBatchLintResult(null);
    try {
      const res = await api.batchLintJobs(
        project.id,
        targetJobIds && targetJobIds.length > 0 ? targetJobIds : undefined
      );
      setBatchLintResult(res);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量体检失败');
    } finally {
      setBatchLintLoading(false);
    }
  };

  const filteredLintItems = useMemo<BatchLintJobItem[]>(() => {
    const items = batchLintResult?.results || [];
    if (batchLintFilter === 'ERROR') return items.filter((x) => x.errorCount > 0 || !x.passed);
    if (batchLintFilter === 'WARN') return items.filter((x) => x.warningCount > 0);
    if (batchLintFilter === 'PASS') return items.filter((x) => x.passed && x.errorCount === 0);
    return items;
  }, [batchLintResult, batchLintFilter]);

  const handleDeleteJob = async (r: MigMappingJob) => {
    setDeletingJobId(r.id);
    try {
      await api.deleteJob(r.id);
      message.success(`已将任务「${r.jobName}」移入回收站，可随时一键恢复`);
      setSelectedJobIds((prev) => prev.filter((id) => id !== r.id));
      await Promise.all([loadJobs(), loadDeletedJobs(true)]);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '删除任务失败');
    } finally {
      setDeletingJobId(null);
    }
  };

  const handleRestoreJob = async (r: MigMappingJob) => {
    setRestoringJobId(r.id);
    try {
      const restored = await api.restoreJob(r.id);
      message.success(`已一键恢复映射任务「${restored.jobName}」`);
      setSelectedDeletedJobIds((prev) => prev.filter((id) => id !== r.id));
      await Promise.all([loadDeletedJobs(false), loadJobs()]);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '恢复映射任务失败');
    } finally {
      setRestoringJobId(null);
    }
  };

  const handleBatchRestoreJobs = async () => {
    if (selectedDeletedJobIds.length === 0) return;
    setBatchRestoringJobs(true);
    try {
      const res = await api.batchRestoreJobs(project.id, selectedDeletedJobIds);
      message.success(`已一键恢复 ${res.restoredCount} 个映射任务`);
      setSelectedDeletedJobIds([]);
      await Promise.all([loadDeletedJobs(false), loadJobs()]);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量恢复映射任务失败');
    } finally {
      setBatchRestoringJobs(false);
    }
  };

  const handleBatchSetEnabled = async (enable: boolean) => {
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
      const res = await api.batchSetJobsEnabled(project.id, targetIdList, nextVal);
      setJobs((prev) => prev.map((x) => (targetIdSet.has(x.id) ? { ...x, enabled: nextVal } : x)));
      setNodes((prev) =>
        prev.map((n) =>
          targetIdSet.has(n.data.job.id)
            ? { ...n, data: { ...n.data, job: { ...n.data.job, enabled: nextVal } } }
            : n
        )
      );
      message.success(`已批量${enable ? '启用' : '停用'} ${res.updatedCount} 个任务`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : `批量${enable ? '启用' : '停用'}失败`);
    } finally {
      setBatchOpLoading(null);
    }
  };

  const handleBatchDelete = async () => {
    if (selectedJobIds.length === 0) return;
    setBatchOpLoading('delete');
    try {
      const res = await api.batchDeleteJobs(project.id, selectedJobIds);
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

  const handleExportSingleJob = async (r: MigMappingJob) => {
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
  };

  const handleBatchExportJobs = async () => {
    if (selectedJobIds.length === 0) return;
    setBatchOpLoading('export');
    try {
      const bundle = await api.exportJobs(project.id, selectedJobIds, true);
      const exportedCount = bundle.jobs?.length || selectedJobIds.length;
      let fileName: string;
      if (exportedCount === 1 && bundle.jobs?.[0]) {
        const first = bundle.jobs[0];
        fileName = `${sanitizeDownloadFileName(first.jobName || first.jobCode || 'mapping_job')}_job.json`;
      } else {
        fileName = `${sanitizeDownloadFileName(project.name || 'project')}_jobs_${exportedCount}.json`;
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

  const handleExportSingleJobExcel = async (r: MigMappingJob) => {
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
  };

  const handleBatchExportJobsExcel = async () => {
    if (selectedJobIds.length === 0) return;
    setBatchOpLoading('export');
    try {
      const fallback = `${sanitizeDownloadFileName(project.name || 'project')}_jobs_${selectedJobIds.length}.xlsx`;
      const fileName = await api.exportJobsExcel(project.id, selectedJobIds, true, fallback);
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

  const toggleDagCanvas = () => {
    const next = !isDagCanvasVisible;
    setIsDagCanvasVisible(next);
    dagVisibleRef.current = next;
    if (next && jobs.length > 0) {
      buildGraph(jobs);
    } else {
      setNodes([]);
      setEdges([]);
    }
  };

  const nodeSearchOptions = useMemo(
    () =>
      jobs.map((j) => ({
        value: j.jobCode,
        label: `${j.jobName} (${j.jobCode})`,
      })),
    [jobs]
  );

  const selectPopupStyles = { popup: { root: { minWidth: 360, maxWidth: 520 } } };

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
            <Space.Compact size="small">
              <Tooltip title="刷新任务列表">
                <Button
                  size="small"
                  loading={loading}
                  aria-label="刷新任务列表"
                  icon={<RefreshCw size={13} strokeWidth={1.8} />}
                  onClick={loadJobs}
                />
              </Tooltip>
              <Tooltip title="映射任务回收站：查看当前批次下已删除的映射任务并一键恢复">
                <Button
                  size="small"
                  aria-label="映射任务回收站"
                  icon={<Trash2 size={13} strokeWidth={1.8} />}
                  onClick={() => {
                    setToolsMenuOpen(false);
                    setJobRecycleOpen(true);
                    setSelectedDeletedJobIds([]);
                    void loadDeletedJobs(false);
                  }}
                >
                  {deletedJobs.length > 0 && (
                    <span className="mono">{deletedJobs.length}</span>
                  )}
                </Button>
              </Tooltip>
            </Space.Compact>

            <Tooltip title="隐式外键嗅探：无物理外键也能自动嗅探隐藏逻辑主外键与历史孤儿数据，支持防环一键补齐 DAG 依赖">
              <Button
                size="small"
                icon={<Link2 size={13} strokeWidth={1.9} />}
                onClick={() => {
                  setToolsMenuOpen(false);
                  setImplicitFkOpen(true);
                }}
                style={{
                  borderColor: 'var(--status-violet-border)',
                  background: 'var(--status-violet-soft)',
                  color: 'var(--status-violet-text)',
                  fontWeight: 550,
                }}
              >
                隐式外键
              </Button>
            </Tooltip>

            <Tooltip title="全链路字段血缘 X-Ray：可视化追踪本批次老表→任务→新表及跨任务 idLookup/targetLookup 依赖">
              <Button
                size="small"
                icon={<ScanEye size={13} strokeWidth={1.9} />}
                disabled={jobs.length === 0}
                onClick={() => {
                  setToolsMenuOpen(false);
                  setLineageOpen(true);
                }}
                style={{
                  borderColor: 'var(--accent-blue-border)',
                  background: 'var(--accent-blue-soft)',
                  color: 'var(--accent-blue-text)',
                  fontWeight: 550,
                }}
              >
                血缘 X-Ray
              </Button>
            </Tooltip>

            <Tooltip
              title={
                totalPendingReviewFields > 0
                  ? `当前批次有 ${jobsWithPendingReviewCount} 个任务共 ${totalPendingReviewFields} 个字段处于「待确认 / AI待核」状态，点击集中核对与批量消标`
                  : '查看全项目字段映射「待确认 / AI待核」标旗与批注清单'
              }
            >
              <Button
                size="small"
                icon={<Flag size={13} strokeWidth={1.9} />}
                disabled={jobs.length === 0}
                onClick={() => handleOpenReviewTracker(null)}
                style={
                  totalPendingReviewFields > 0
                    ? {
                        borderColor: 'var(--status-amber-border)',
                        background: 'var(--status-amber-soft)',
                        color: 'var(--status-amber-text)',
                        fontWeight: 550,
                      }
                    : undefined
                }
              >
                待确认 / AI待核
                {totalPendingReviewFields > 0 && (
                  <span
                    className="mono"
                    style={{
                      marginLeft: 5,
                      padding: '0 6px',
                      borderRadius: 999,
                      fontSize: 'var(--fs-2xs)',
                      background: 'var(--bg-surface)',
                      border: '1px solid var(--status-amber-border)',
                      color: 'var(--status-amber-text)',
                      fontWeight: 650,
                    }}
                  >
                    {totalPendingReviewFields}
                  </span>
                )}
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
                      setCoverageOpen(true);
                    },
                  },
                  {
                    key: 'ddl',
                    icon: <Database size={14} strokeWidth={1.8} />,
                    label: '结构迁移 DDL（建表与索引）',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setDdlOpen(true);
                    },
                  },
                  {
                    key: 'excel-import',
                    icon: <FileSpreadsheet size={14} strokeWidth={1.8} />,
                    label: 'Excel 批量导入映射',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setExcelModalTab('import');
                      setExcelModalOpen(true);
                    },
                  },
                  {
                    key: 'excel-template',
                    icon: <Sparkles size={14} strokeWidth={1.8} />,
                    label: '下载 Excel 模板 / 生成 AI 提示词',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setExcelModalTab('template');
                      setExcelModalOpen(true);
                    },
                  },
                  {
                    key: 'import',
                    icon: <UploadIcon size={14} strokeWidth={1.8} />,
                    label: '导入任务 JSON',
                    onClick: () => {
                      setToolsMenuOpen(false);
                      setImportModalOpen(true);
                    },
                  },
                  {
                    key: 'batch-lint-all',
                    icon: <ShieldCheck size={14} strokeWidth={1.8} />,
                    label: '全量任务批量体检 (Lint)',
                    disabled: jobs.length === 0,
                    onClick: () => {
                      setToolsMenuOpen(false);
                      void handleRunBatchLint();
                    },
                  },
                  { type: 'divider' },
                  {
                    key: 'dag-drawer',
                    icon: <GitBranch size={14} strokeWidth={1.8} />,
                    label: '任务执行流程图 (DAG 编排)',
                    disabled: jobs.length === 0,
                    onClick: () => {
                      setToolsMenuOpen(false);
                      if (!isDagCanvasVisible) {
                        toggleDagCanvas();
                      }
                    },
                  },
                ],
              }}
            >
              <Tooltip title="准备工具：覆盖盘点、结构 DDL、Excel/AI 模板、JSON 导入、批量体检与 DAG 编排">
                <Button size="small" icon={<ClipboardCheck size={13} strokeWidth={1.8} />}>
                  工具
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
              </Tooltip>
            </Dropdown>

            <div style={{ display: 'inline-flex', alignItems: 'center', gap: 6, flexWrap: 'nowrap', flexShrink: 0 }}>
              <Space.Compact size="small">
                <Tooltip title="新建单表 / 多表合并 (JOIN/UNION) / 一表拆分映射任务">
                  <Button
                    size="small"
                    icon={<Plus size={14} strokeWidth={2} />}
                    onClick={handleOpenCreate}
                  >
                    新建
                  </Button>
                </Tooltip>
                <Tooltip title="按表名与字段相似度一键批量生成 1:1 映射任务">
                  <Button
                    size="small"
                    icon={<Layers size={13} strokeWidth={1.8} />}
                    onClick={() => {
                      setToolsMenuOpen(false);
                      setBatchGenOpen(true);
                    }}
                  >
                    批量建
                  </Button>
                </Tooltip>
                <Tooltip title="上传标准 Excel (.xlsx) 批量导入映射，或下载模板与外网 AI 脱敏 Prompt">
                  <Button
                    size="small"
                    icon={<FileSpreadsheet size={13} strokeWidth={1.8} />}
                    onClick={() => {
                      setToolsMenuOpen(false);
                      setExcelModalTab('import');
                      setExcelModalOpen(true);
                    }}
                  >
                    Excel
                  </Button>
                </Tooltip>
              </Space.Compact>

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
                  icon={<Layers size={14} strokeWidth={1.8} />}
                  onClick={() => {
                    setToolsMenuOpen(false);
                    setBatchGenOpen(true);
                  }}
                >
                  批量建任务
                </Button>
                <Button
                  icon={<Plus size={14} strokeWidth={2} />}
                  onClick={handleOpenCreate}
                >
                  新建迁移任务
                </Button>
                <Button
                  icon={<FileSpreadsheet size={14} strokeWidth={1.8} />}
                  onClick={() => {
                    setExcelModalTab('import');
                    setExcelModalOpen(true);
                  }}
                >
                  Excel 导入 / AI 模板
                </Button>
                <Button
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
                  <Tooltip title="筛选存在「待确认 / AI待核」字段标旗的任务，快速定位映射疑点">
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
                      仅看待确认 / AI待核 <span className="mono">({jobsWithPendingReviewCount})</span>
                    </Button>
                  </Tooltip>
                )}
              </Space>
              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                {selectedJobIds.length > 0 ? (
                  <>
                    已勾选 <span className="mono">{selectedJobIds.length}</span> 项，可在底部悬浮栏批量操作
                  </>
                ) : (
                  '点击「前置依赖任务」列可直接编辑执行顺序'
                )}
              </span>
            </div>

            <Table
          size="small"
          rowKey="id"
          loading={loading}
          scroll={{ x: 1380 }}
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
            preserveSelectedRowKeys: true,
            selectedRowKeys: selectedJobIds,
            onChange: (keys) => setSelectedJobIds(keys.map(String)),
          }}
          columns={[
            {
              title: '任务名称 / 编码',
              dataIndex: 'jobName',
              width: 215,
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
                      }}
                    >
                      <span>{r.jobCode}</span>
                      {sourceLabel && targetLabels.length > 0 ? (
                        <Tooltip title={`${sourceLabel} → ${targetLabels.join(', ')}`}>
                          <span
                            style={{
                              color: 'var(--text-subtle)',
                              overflow: 'hidden',
                              textOverflow: 'ellipsis',
                              whiteSpace: 'nowrap',
                              maxWidth: 125,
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
                              maxWidth: 135,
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
              width: 182,
              render: (t: string, r: MigMappingJob) => {
                const isTruncate = Boolean(
                  r.preCleanModeSummary && r.preCleanModeSummary.toUpperCase().includes('TRUNCATE')
                );
                const { preCount: preSqlCount, postCount: postSqlCount } = getJobCleanSqlCounts(r);
                return (
                  <Space size={4} wrap>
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
                        title={`该任务有 ${r.pendingReviewFieldCount} 个字段处于「待确认 / AI待核」状态${(r.remarkedFieldCount ?? 0) > 0 ? `，共 ${r.remarkedFieldCount} 条字段批注` : ''}，点击查看并就地消标`}
                      >
                        <InteractivePillButton
                          ariaLabel={`查看任务 ${r.jobName} 的 ${r.pendingReviewFieldCount} 个待确认或AI待核字段`}
                          onClick={(e) => {
                            e.stopPropagation();
                            handleOpenReviewTracker(r.id);
                          }}
                        >
                          <StatusPill tone="amber" mono>
                            <Flag size={10} strokeWidth={2.1} />
                            待确认/AI待核 {r.pendingReviewFieldCount} 列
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
              width: 190,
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
                const fullText = `${label}${
                  typeof r.lastWriteRows === 'number'
                    ? ` · ${r.lastWriteRows.toLocaleString()}行`
                    : ''
                }`;
                return (
                  <Tooltip title={fullText}>
                    <span style={{ display: 'inline-flex', maxWidth: '100%' }}>
                      <StatusPill
                        tone={tone}
                        dot
                        pulse={st === 'RUNNING'}
                        mono
                        style={{ maxWidth: '100%', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}
                      >
                        {fullText}
                      </StatusPill>
                    </span>
                  </Tooltip>
                );
              },
            },
            {
              title: '波次',
              key: 'wave',
              width: 92,
              render: (_: unknown, r: MigMappingJob) => {
                const w = waveMap.get(r.jobCode) || 1;
                return (
                  <StatusPill tone={w === 1 ? 'green' : 'blue'} mono style={{ whiteSpace: 'nowrap' }}>
                    波次 {w}
                  </StatusPill>
                );
              },
            },
            {
              title: '前置依赖任务',
              dataIndex: 'dependsOnJson',
              width: 165,
              render: (_: unknown, r: MigMappingJob) => (
                <InlineDepsEditor
                  job={r}
                  allJobs={jobs}
                  parsedDepMap={parsedDepMap}
                  jobCodeToName={jobCodeToName}
                  onSave={handleSaveInlineDeps}
                />
              ),
            },
            {
              title: '版本',
              dataIndex: 'version',
              width: 56,
              render: (v: number) => <span className="mono">v{v}</span>,
            },
            {
              title: '创建时间',
              dataIndex: 'createdAt',
              width: 148,
              render: (v?: string) => {
                const full = v ? v.replace('T', ' ').slice(0, 19) : '-';
                return (
                  <Tooltip title={v ? full : undefined}>
                    <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', whiteSpace: 'nowrap' }}>
                      {v ? full.slice(0, 16) : '-'}
                    </span>
                  </Tooltip>
                );
              },
            },
            {
              title: '启用',
              dataIndex: 'enabled',
              width: 56,
              render: (v: number, r: MigMappingJob) => (
                <Tooltip title={v === 1 ? '已启用（点击停用）' : '已停用（点击启用）'}>
                  <Switch
                    className="job-enable-switch"
                    size="small"
                    checked={v === 1}
                    loading={togglingJobId === r.id}
                    onChange={(checked) => handleToggleJobEnabled(r, checked)}
                  />
                </Tooltip>
              ),
            },
            {
              title: '操作',
              width: 224,
              fixed: 'right',
              align: 'right',
              render: (_: unknown, r: MigMappingJob) => {
                const dependentJobs = dependentsByJobCode.get(r.jobCode) || [];
                return (
                  <Space size={4}>
                    <Tooltip
                      title={
                        r.enabled === 1 ? '单独执行此任务' : '该任务已停用，请先启用后再执行'
                      }
                    >
                      <span>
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
                        onClick={() => openEditor(r.id)}
                      >
                        映射
                      </Button>
                    </Tooltip>
                    <Tooltip title="克隆该任务（完整复制字段映射与运行时配置）">
                      <Button
                        size="small"
                        loading={cloningJobId === r.id}
                        aria-label="克隆任务"
                        icon={<Copy size={12} strokeWidth={1.8} />}
                        onClick={() => void handleCloneJob(r)}
                      />
                    </Tooltip>
                    <Dropdown
                      trigger={['click']}
                      placement="bottomRight"
                      disabled={exportingJobIds.has(r.id)}
                      menu={{
                        items: [
                          {
                            key: 'excel',
                            icon: <FileSpreadsheet size={14} strokeWidth={1.8} />,
                            label: '导出 Excel 映射表 (.xlsx)',
                            disabled: exportingJobIds.has(r.id),
                            onClick: () => void handleExportSingleJobExcel(r),
                          },
                          {
                            key: 'json',
                            icon: <Download size={14} strokeWidth={1.8} />,
                            label: '导出原生 JSON',
                            disabled: exportingJobIds.has(r.id),
                            onClick: () => void handleExportSingleJob(r),
                          },
                        ],
                      }}
                    >
                      <Tooltip title="导出该映射任务（Excel / JSON）">
                        <Button
                          size="small"
                          loading={exportingJobIds.has(r.id)}
                          disabled={exportingJobIds.has(r.id)}
                          aria-label="导出映射任务"
                          icon={<Download size={12} strokeWidth={1.8} />}
                        />
                      </Tooltip>
                    </Dropdown>
                    <Popconfirm
                      title={`确认将任务「${r.jobName}」移入回收站？`}
                      description={
                        dependentJobs.length > 0
                          ? `提示：任务「${dependentJobs
                              .slice(0, 3)
                              .map((d) => d.jobName)
                              .join('、')}${dependentJobs.length > 3 ? ` 等 ${dependentJobs.length} 个` : ''}」依赖本任务；移入回收站后可随时一键恢复。`
                          : '移入回收站后将保留全部字段映射与历史快照，随时可在「回收站」一键恢复。'
                      }
                      okText="移入回收站"
                      cancelText="取消"
                      okButtonProps={{ danger: true }}
                      onConfirm={() => handleDeleteJob(r)}
                    >
                      <Button
                        size="small"
                        danger
                        loading={deletingJobId === r.id}
                        aria-label="删除任务"
                        icon={<Trash2 size={12} strokeWidth={1.8} />}
                      />
                    </Popconfirm>
                  </Space>
                );
              },
            },
          ]}
            />
          </>
        )}
      </Card>

      {/* On-demand DAG Canvas Drawer (completely hidden from task list page unless explicitly opened from tools menu) */}
      <Drawer
        open={isDagCanvasVisible}
        onClose={toggleDagCanvas}
        width="92vw"
        destroyOnHidden
        styles={{ body: { padding: 14, display: 'flex', flexDirection: 'column', gap: 10 } }}
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <GitBranch size={16} strokeWidth={1.8} />
            <span>任务执行流程图 (DAG 依赖编排)</span>
            <StatusPill tone="neutral" mono>
              {enabledCount.toLocaleString()}/{jobs.length.toLocaleString()} 启用
            </StatusPill>
            {onlyDepsInDag && (
              <StatusPill tone="blue" mono>
                仅依赖节点 ({nodes.length})
              </StatusPill>
            )}
          </div>
        }
        extra={
          <Space size={8} wrap>
            <label
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: 6,
                fontSize: 'var(--fs-xs)',
                color: 'var(--text-secondary)',
                cursor: 'pointer',
              }}
            >
              <Switch size="small" checked={onlyDepsInDag} onChange={handleToggleOnlyDepsInDag} />
              <span>仅看有依赖节点</span>
            </label>
            <Select
              size="small"
              showSearch
              allowClear
              filterOption={(input, opt) => matchesFuzzyFields([opt?.label, opt?.value], input)}
              style={{ width: 200 }}
              placeholder="搜索并定位节点..."
              value={searchNodeCode}
              onChange={handleLocateNode}
              options={nodeSearchOptions}
            />
            <Tooltip title="扫描项目血缘中的 idLookup (ID_MAP) 与 targetLookup 跨任务关联，自动建议并补全缺失的 dependsOn 执行顺序">
              <Button
                size="small"
                loading={inferringDeps}
                disabled={jobs.length < 2}
                icon={<Sparkles size={13} strokeWidth={1.8} />}
                onClick={() => void handleInferDepsFromLineage()}
              >
                自动推演依赖
              </Button>
            </Tooltip>
            <Tooltip title="基于当前勾选节点，一键级联选中所有下游受影响的依赖子树">
              <Button
                size="small"
                disabled={selectedJobIds.length === 0}
                icon={<GitFork size={13} strokeWidth={1.8} />}
                onClick={handleSelectDownstreamSubtree}
              >
                选中下游子树
              </Button>
            </Tooltip>
            <Button
              size="small"
              loading={layoutLoading}
              disabled={jobs.length === 0}
              icon={<LayoutGrid size={13} strokeWidth={1.8} />}
              onClick={handleAutoLayout}
            >
              自动整理
            </Button>
            <Button
              size="small"
              type="primary"
              disabled={selectedEnabledIds.length === 0 || startingBatch}
              loading={startingBatch}
              icon={<Play size={12} strokeWidth={2} />}
              onClick={() => requestRunJobs(selectedEnabledIds)}
            >
              执行所选 <span className="mono">({selectedEnabledIds.length})</span>
            </Button>
          </Space>
        }
      >
        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
          执行方向：从左到右按波次推进（从前置任务右侧绿点拖线到下游任务左侧黑点）；点击卡片勾选框或 Ctrl/Shift 点选可局部执行。
        </div>
        <div className="dag-canvas-wrapper" style={{ flex: 1, height: 'calc(100vh - 140px)' }}>
          {isDagCanvasVisible && onlyDepsInDag && nodes.length === 0 ? (
            <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center', height: '100%', gap: 12 }}>
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description="当前批次下尚未配置任何跨任务前置依赖（可点击右上角「自动推演依赖」扫描血缘或关闭过滤显示全部节点）"
              />
              <Space size={8}>
                <Button size="small" onClick={() => handleToggleOnlyDepsInDag(false)}>
                  显示全部节点
                </Button>
                <Button
                  size="small"
                  type="primary"
                  loading={inferringDeps}
                  icon={<Sparkles size={13} strokeWidth={1.8} />}
                  onClick={() => void handleInferDepsFromLineage()}
                >
                  自动推演依赖
                </Button>
              </Space>
            </div>
          ) : isDagCanvasVisible && (
            <ReactFlow
              nodes={nodes}
              edges={edges}
              onInit={setRfInstance}
              onNodesChange={onNodesChange}
              onEdgesChange={onEdgesChange}
              onConnect={handleConnect}
              onEdgesDelete={handleEdgesDelete}
              onNodeDragStop={handleNodeDragStop}
              onNodeClick={handleNodeClick}
              nodeTypes={nodeTypes}
              edgeTypes={edgeTypes}
              connectionLineStyle={{
                stroke: 'var(--brand-primary)',
                strokeWidth: 2,
                strokeDasharray: '5 4',
              }}
              deleteKeyCode={['Delete', 'Backspace']}
              onlyRenderVisibleElements
              minZoom={0.2}
              maxZoom={1.5}
              fitView
              fitViewOptions={{ padding: 0.24, maxZoom: 0.92 }}
            >
              <Background variant={BackgroundVariant.Dots} gap={18} size={1} color="var(--border-strong)" />
              <Controls />
              <MiniMap
                position="bottom-right"
                pannable
                zoomable
                nodeColor="var(--border-default)"
                nodeStrokeColor="var(--text-subtle)"
                nodeStrokeWidth={1.5}
                style={{ width: 136, height: 84, borderRadius: 8 }}
              />
            </ReactFlow>
          )}
        </div>
      </Drawer>

      <Modal
        title="新建数据迁移任务（支持单表 / 多表合并 / 一表拆分）"
        open={createOpen}
        onCancel={() => setCreateOpen(false)}
        onOk={handleCreateJob}
        confirmLoading={creatingJob}
        width={720}
      >
        <Form form={form} layout="vertical">
          <div className="form-section-group">
            <div className="form-section-title">任务基础标识</div>
            <Form.Item
              name="jobName"
              label="任务名称"
              style={{ marginBottom: 0 }}
              rules={[
                { required: true, whitespace: true, message: '请输入任务名称' },
                {
                  validator: (_, value?: string) => {
                    const trimmed = (value || '').trim().toLowerCase();
                    if (!trimmed) return Promise.resolve();
                    const dup = jobs.some((j) => j.jobName.trim().toLowerCase() === trimmed);
                    return dup
                      ? Promise.reject(new Error('当前批次下已存在同名迁移任务，请更换其他名称'))
                      : Promise.resolve();
                  },
                },
              ]}
            >
              <Input placeholder="如 节假日表迁移 或 客户信息多表合并（批次内不可重名）" />
            </Form.Item>
          </div>

          <div className="form-section-group">
            <div className="form-section-title">老表数据来源</div>
            <Form.Item
            label={
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  width: '100%',
                }}
              >
                <span>老表读取方式</span>
                <button
                  type="button"
                  className="mode-guide-trigger"
                  onClick={() => setShowModeGuide((v) => !v)}
                >
                  <HelpCircle size={13} strokeWidth={1.9} />
                  <span>{showModeGuide ? '收起选型速查表' : '不知道怎么选？查看模式速查表'}</span>
                  {showModeGuide ? <ChevronUp size={13} /> : <ChevronDown size={13} />}
                </button>
              </div>
            }
          >
            <Segmented
              block
              value={createSourceMode}
              onChange={(val) =>
                setCreateSourceMode(val as 'SINGLE' | 'JOIN' | 'UNION' | 'CUSTOM_SQL')
              }
              options={[
                { value: 'SINGLE', label: '单张老表' },
                { value: 'JOIN', label: '多老表关联合表 (JOIN)' },
                { value: 'UNION', label: '多老表纵向合并 (UNION)' },
                { value: 'CUSTOM_SQL', label: '自定义 SQL 查询' },
              ]}
            />
            {showModeGuide && (
              <div style={{ marginTop: 10 }}>
                <ModeSelectionGuideContent
                  compact
                  currentMode={createSourceMode}
                  onPickMode={(mode, row) => {
                    setCreateSourceMode(mode);
                    setShowModeGuide(false);
                    message.info(row.selectTip);
                  }}
                />
              </div>
            )}
          </Form.Item>

          {createSourceMode === 'SINGLE' && (
            <Form.Item
              name="sourceTable"
              label="主源表"
              rules={[{ required: true, message: '请选择源表' }]}
            >
              <Select
                showSearch
                filterOption={filterDualOption}
                optionRender={renderDualOption}
                popupMatchSelectWidth={false}
                styles={selectPopupStyles}
                loading={srcTablesLoading}
                onOpenChange={(open) => open && refreshSourceTables()}
                placeholder="从源库元数据选择老表（支持搜表名或注释，展开自动刷新）"
                options={srcTableOptions}
              />
            </Form.Item>
          )}

          {createSourceMode === 'JOIN' && (
            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="sourceTable"
                  label="主源表"
                  tooltip="横向关联的驱动主表（默认别名 t0），如客户主表或订单主表"
                  rules={[{ required: true, message: '请选择主源表' }]}
                >
                  <Select
                    showSearch
                    filterOption={filterDualOption}
                    optionRender={renderDualOption}
                    popupMatchSelectWidth={false}
                    styles={selectPopupStyles}
                    loading={srcTablesLoading}
                    onOpenChange={(open) => open && refreshSourceTables()}
                    placeholder="选择驱动主表（支持搜表名或注释）"
                    options={srcTableOptions}
                  />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="joinTables"
                  label="关联从表"
                  tooltip="可多选，自动生成 LEFT JOIN 草稿；进入编辑器后补充 ON 关联条件即可实现多老表横向聚合成宽表"
                  rules={[{ required: true, message: '请至少选择 1 张关联从表' }]}
                >
                  <Select
                    mode="multiple"
                    showSearch
                    filterOption={filterDualOption}
                    optionRender={renderDualOption}
                    popupMatchSelectWidth={false}
                    styles={selectPopupStyles}
                    loading={srcTablesLoading}
                    onOpenChange={(open) => open && refreshSourceTables()}
                    placeholder="选择 1 张或多张关联老表（如扩展表/档案表）"
                    options={srcTableOptions}
                  />
                </Form.Item>
              </Col>
            </Row>
          )}

          {createSourceMode === 'UNION' && (
            <Form.Item
              name="unionTables"
              label="纵向合并源表"
              tooltip="可多选 2 张及以上同构老表，按顺序执行 UNION ALL 合并写入新表"
              rules={[
                { required: true, message: '请至少选择 2 张待合并的源表' },
                {
                  validator: (_, value?: string[]) =>
                    value && value.length >= 2
                      ? Promise.resolve()
                      : Promise.reject(new Error('纵向合并模式请至少选择 2 张源表')),
                },
              ]}
            >
              <Select
                mode="multiple"
                showSearch
                filterOption={filterDualOption}
                optionRender={renderDualOption}
                popupMatchSelectWidth={false}
                styles={selectPopupStyles}
                loading={srcTablesLoading}
                onOpenChange={(open) => open && refreshSourceTables()}
                placeholder="选择 2 张及以上同构老表，按顺序执行 UNION ALL 合并"
                options={srcTableOptions}
              />
            </Form.Item>
          )}

          {createSourceMode === 'CUSTOM_SQL' && (
            <Form.Item
              name="customSql"
              label="只读汇聚 SELECT SQL"
              tooltip="支持多表 JOIN / UNION / GROUP BY 统计汇总（仅限单条 SELECT 语句）"
              rules={[{ required: true, whitespace: true, message: '请输入只读 SELECT SQL' }]}
              style={{ marginBottom: 0 }}
            >
              <LazySqlCodeEditorField
                sourceTables={srcTables}
                height={280}
                minHeight={280}
                maxHeight={560}
                placeholder="如 SELECT a.CUST_ID, a.NAME, COUNT(b.ORD_ID) AS ORD_CNT FROM OLD_CUST a LEFT JOIN OLD_ORD b ON a.CUST_ID = b.CUST_ID GROUP BY a.CUST_ID, a.NAME"
              />
            </Form.Item>
          )}
          </div>

          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div className="form-section-title">新表目标与前置执行顺序</div>
            <Form.Item
              name="targetTables"
              label="目标表"
              tooltip="选 1 张新表为 N:1 聚表，选多张新表为 1:N / M:N 拆表"
              rules={[{ required: true, message: '至少选择一张目标表' }]}
            >
            <Select
              mode="multiple"
              showSearch
              filterOption={filterDualOption}
              optionRender={renderDualOption}
              popupMatchSelectWidth={false}
              styles={selectPopupStyles}
              loading={tgtTablesLoading}
              onOpenChange={(open) => open && refreshTargetTables()}
              placeholder="选择 1 张目标表（聚表）或多张目标表（拆表），支持搜表名或注释"
              options={tgtTableOptions}
            />
          </Form.Item>

          {(() => {
            const isCustomSql = createSourceMode === 'CUSTOM_SQL';
            const srcCount =
              createSourceMode === 'JOIN'
                ? (watchedSourceTable ? 1 : 0) + (watchedJoinTables?.length || 0)
                : createSourceMode === 'UNION'
                  ? watchedUnionTables?.length || 0
                  : isCustomSql
                    ? 1
                    : watchedSourceTable
                      ? 1
                      : 0;
            const tgtCount = watchedTargetTables?.length || 0;
            if (srcCount === 0 && tgtCount === 0) return null;
            const inferred = isCustomSql
              ? tgtCount > 1
                ? { code: 'SQL → N', desc: '自定义 SQL 结果拆分写入多张新表', tone: 'blue' as PillTone }
                : { code: 'SQL → 1', desc: '自定义 SQL 结果写入目标新表', tone: 'violet' as PillTone }
              : srcCount > 1 && tgtCount <= 1
                ? { code: 'N : 1', desc: '多表合并写入单新表', tone: 'violet' as PillTone }
                : srcCount <= 1 && tgtCount > 1
                  ? { code: '1 : N', desc: '一表拆分写入多新表', tone: 'blue' as PillTone }
                  : srcCount > 1 && tgtCount > 1
                    ? { code: 'M : N', desc: '合表并拆分写入多新表', tone: 'amber' as PillTone }
                    : { code: '1 : 1', desc: '单表迁移', tone: 'neutral' as PillTone };
            return (
              <div
                className="readonly-field-box"
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 10,
                  padding: '8px 12px',
                  marginBottom: 14,
                  fontSize: 'var(--fs-xs)',
                }}
              >
                <Space size={8}>
                  <StatusPill tone={inferred.tone} mono>
                    {inferred.code}
                  </StatusPill>
                  <span style={{ color: 'var(--text-secondary)', fontWeight: 500 }}>
                    {inferred.desc}
                  </span>
                </Space>
                <span className="mono" style={{ color: 'var(--text-muted)' }}>
                  源 {srcCount || '?'} 表 → 目标 {tgtCount || '?'} 表
                </span>
              </div>
            );
          })()}

            <Form.Item
              name="dependsOn"
              label="前置依赖任务"
              tooltip="可选；选择后本任务会等所选任务全部跑完再开始（例如：订单表依赖客户表先迁完）"
              style={{ marginBottom: 0 }}
            >
              <Select
                mode="multiple"
                showSearch
                allowClear
                filterOption={(input, opt) => matchesFuzzyFields([opt?.label, opt?.value], input)}
                placeholder="可选，搜索并选择需先执行完的任务"
                options={jobs.map((j) => ({
                  value: j.jobCode,
                  label: `${j.jobName} (${j.jobCode})`,
                }))}
              />
            </Form.Item>
          </div>
        </Form>
      </Modal>

      <Modal
        title="检测到未选中的前置依赖任务"
        open={!!depConfirm}
        onCancel={() => setDepConfirm(null)}
        width={560}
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
                      <span className="mono">{pendingTotal}</span> 个字段处于「待确认 / AI待核」状态，请确认是否继续启动迁移（仅提醒，不阻断执行）。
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
            <span>执行前待确认 / AI待核字段提醒</span>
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
                查看待确认 / AI待核清单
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
                  <span className="mono">{pendingRunConfirm.totalPendingFields}</span> 个字段处于「待确认 / AI待核」状态，请确认是否继续启动迁移
                </>
              }
              description="「待确认 / AI待核」标旗仅用于映射核对提醒，绝不阻断迁移执行。您可以先打开清单复核，或直接点击「仍继续执行」。"
            />
            <div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                涉及待确认 / AI待核字段的任务（<span className="mono">{pendingRunConfirm.affectedJobs.length}</span> 个）：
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
                    ariaLabel={`打开任务 ${j.jobName} 的待确认 / AI待核清单`}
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

      {reviewTrackerOpen && (
        <Suspense fallback={null}>
          <FieldReviewTrackerDrawer
            open={reviewTrackerOpen}
            projectId={project.id}
            projectName={project.name}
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

      {coverageOpen && (
        <Suspense fallback={null}>
          <CoverageAuditDrawer
            open={coverageOpen}
            project={project}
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

      {implicitFkOpen && (
        <Suspense fallback={null}>
          <ImplicitFkDrawer
            open={implicitFkOpen}
            projectId={project.id}
            onClose={() => setImplicitFkOpen(false)}
            onAppliedDeps={() => {
              void loadJobs();
              onJobsChanged?.();
            }}
          />
        </Suspense>
      )}

      {lineageOpen && (
        <Suspense fallback={null}>
          <ProjectLineageDrawer
            open={lineageOpen}
            projectId={project.id}
            projectName={project.name}
            onClose={() => setLineageOpen(false)}
          />
        </Suspense>
      )}

      {batchGenOpen && (
        <Suspense fallback={null}>
          <BatchGenerateModal
            open={batchGenOpen}
            project={project}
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

      {importModalOpen && (
        <Suspense fallback={null}>
          <JobImportModal
            open={importModalOpen}
            project={project}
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

      {excelModalOpen && (
        <Suspense fallback={null}>
          <ExcelMappingModal
            open={excelModalOpen}
            initialTab={excelModalTab}
            project={project}
            onClose={() => setExcelModalOpen(false)}
            onImported={() => {
              setCoverageRefreshTick((v) => v + 1);
              void loadJobs();
              onJobsChanged?.();
            }}
          />
        </Suspense>
      )}

      <Suspense fallback={null}>
        <DdlMigrationModal
          open={ddlOpen}
          project={project}
          excludedTables={ignoredSourceTables}
          onClose={() => setDdlOpen(false)}
          onExecuted={() => {
            refreshTargetTables(false);
          }}
          onAfterCreateGenerateMappings={(createdTables) => {
            setDdlOpen(false);
            void refreshTargetTables(true);
            setBatchGenTargetTables(createdTables && createdTables.length > 0 ? createdTables : undefined);
            setBatchGenOpen(true);
          }}
        />
      </Suspense>

      {Boolean(truncateGuard) && (
        <Suspense fallback={null}>
          <TruncateConfirmModal
            open={!!truncateGuard}
            hits={truncateGuard?.hits || []}
            loading={startingBatch}
            projectName={project.name}
            targetDsName={targetDsName}
            targetSchema={project.targetSchema}
            onCancel={() => setTruncateGuard(null)}
            onConfirm={() => runBatchConfirmed(truncateGuard?.jobIds)}
          />
        </Suspense>
      )}

      {selectedJobIds.length > 0 && (
        <div className="floating-batch-bar" role="region" aria-label="批量任务操作栏">
          <span className="mono" style={{ fontSize: 'var(--fs-xs)', fontWeight: 600 }}>
            已选 {selectedJobIds.length} 项任务
          </span>
          <span className="floating-batch-sep" />
          <button
            type="button"
            className="floating-batch-btn"
            disabled={batchOpLoading !== null}
            onClick={() => handleBatchSetEnabled(true)}
          >
            <CheckCircle2 size={13} strokeWidth={1.9} />
            批量启用
          </button>
          <button
            type="button"
            className="floating-batch-btn"
            disabled={batchOpLoading !== null}
            onClick={() => handleBatchSetEnabled(false)}
          >
            <PowerOff size={13} strokeWidth={1.9} />
            批量停用
          </button>
          <button
            type="button"
            className="floating-batch-btn"
            disabled={batchOpLoading !== null}
            onClick={handleOpenBatchConfig}
          >
            <SlidersHorizontal size={13} strokeWidth={1.9} />
            批量改配置
          </button>
          <button
            type="button"
            className="floating-batch-btn"
            disabled={batchOpLoading !== null}
            onClick={() => void handleRunBatchLint(selectedJobIds)}
          >
            <ShieldCheck size={13} strokeWidth={1.9} />
            批量体检
          </button>
          <Dropdown
            trigger={['click']}
            placement="top"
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
            <button
              type="button"
              className="floating-batch-btn"
              disabled={batchOpLoading !== null}
            >
              <Download size={13} strokeWidth={1.9} />
              {batchOpLoading === 'export' ? '导出中...' : '导出所选'}
              <ChevronDown size={11} strokeWidth={2} />
            </button>
          </Dropdown>
          <Popconfirm
            title={`确认将已选的 ${selectedJobIds.length} 个映射任务移入回收站？`}
            description="移入回收站后将保留全部字段映射与版本快照，可随时在「回收站」批量一键恢复。"
            okText="移入回收站"
            cancelText="取消"
            okButtonProps={{ danger: true }}
            onConfirm={handleBatchDelete}
          >
            <button
              type="button"
              className="floating-batch-btn is-danger"
              disabled={batchOpLoading !== null}
            >
              <Trash2 size={13} strokeWidth={1.9} />
              批量删除
            </button>
          </Popconfirm>
          <Tooltip
            title={
              selectedEnabledIds.length === 0
                ? '所选任务均已停用，请先启用后再执行'
                : undefined
            }
          >
            <button
              type="button"
              className="floating-batch-btn is-primary"
              disabled={selectedEnabledIds.length === 0 || startingBatch}
              onClick={() => requestRunJobs(selectedEnabledIds)}
            >
              <Play size={13} strokeWidth={2} />
              执行所选 <span className="mono">({selectedEnabledIds.length})</span>
            </button>
          </Tooltip>
          <button
            type="button"
            className="floating-batch-btn"
            onClick={() => setSelectedJobIds([])}
          >
            <X size={13} strokeWidth={2} />
            取消
          </button>
        </div>
      )}
      <Drawer
        open={jobRecycleOpen}
        onClose={() => setJobRecycleOpen(false)}
        width={780}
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

      {/* Batch Update Job Config Modal */}
      <Modal
        open={batchConfigOpen}
        onCancel={() => !batchConfigSubmitting && setBatchConfigOpen(false)}
        onOk={() => void handleSubmitBatchConfig()}
        confirmLoading={batchConfigSubmitting}
        okText={`应用到已选 ${selectedJobIds.length} 个任务`}
        cancelText="取消"
        width="min(660px, 94vw)"
        title={
          <Space size={8}>
            <SlidersHorizontal size={15} strokeWidth={1.9} />
            <span>批量修改任务运行时与写入配置</span>
            <StatusPill tone="blue" mono>
              已选 {selectedJobIds.length} 项
            </StatusPill>
          </Space>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={12}>
          <Alert
            type="info"
            showIcon
            message="仅会更新您填写或选择的配置项，留空项将保持每个任务原有设置不变。"
          />
          {watchedBatchPreClean === 'TRUNCATE' && (
            <Alert
              type="warning"
              showIcon
              message="注意：已选择「执行前清空目标表 (TRUNCATE)」，目标表原有数据将在下次迁移开始前被清空。"
            />
          )}
          <Form form={batchConfigForm} layout="vertical">
            <div className="form-section-group">
              <div className="form-section-title">写入与迁前清理策略</div>
              <Row gutter={16}>
                <Col span={12}>
                  <Form.Item name="writeMode" label="写入模式" tooltip="留空保持不变" style={{ marginBottom: 0 }}>
                    <Select
                      allowClear
                      placeholder="保持原配置不变"
                      options={[
                        { value: 'AUTO', label: '自动优选 (AUTO)' },
                        { value: 'COPY', label: '高速流式导入 (COPY)' },
                        { value: 'JDBC_BATCH', label: '标准批量写入 (JDBC_BATCH)' },
                        { value: 'UPSERT', label: '主键覆盖更新 (UPSERT)' },
                        { value: 'SKIP_DUPLICATE', label: '跳过重复主键 (SKIP_DUPLICATE)' },
                      ]}
                    />
                  </Form.Item>
                </Col>
                <Col span={12}>
                  <Form.Item name="preCleanMode" label="迁前清理策略" tooltip="留空保持不变" style={{ marginBottom: 0 }}>
                    <Select
                      allowClear
                      placeholder="保持原配置不变"
                      options={[
                        { value: 'NONE', label: '保留目标表数据 (NONE)' },
                        { value: 'TRUNCATE', label: '迁前清空目标表 (TRUNCATE)' },
                      ]}
                    />
                  </Form.Item>
                </Col>
              </Row>
            </div>

            <div className="form-section-group">
              <div className="form-section-title">吞吐并发与脏数据容错</div>
              <Row gutter={16}>
                <Col span={8}>
                  <Form.Item name="batchSize" label="批写行数" tooltip="每次提交批次大小，如 5000">
                    <InputNumber min={100} max={100000} step={500} className="mono" style={{ width: '100%' }} placeholder="不变" />
                  </Form.Item>
                </Col>
                <Col span={8}>
                  <Form.Item name="fetchSize" label="游标抓取数" tooltip="JDBC FetchSize，如 2000">
                    <InputNumber min={100} max={50000} step={500} className="mono" style={{ width: '100%' }} placeholder="不变" />
                  </Form.Item>
                </Col>
                <Col span={8}>
                  <Form.Item name="parallelShards" label="并行分片数" tooltip="每张表同时执行的分片并发度">
                    <InputNumber min={1} max={32} className="mono" style={{ width: '100%' }} placeholder="不变" />
                  </Form.Item>
                </Col>
              </Row>

              <Row gutter={16}>
                <Col span={8}>
                  <Form.Item name="maxDirtyRows" label="最大容忍脏行数" tooltip="超过该阈值触发熔断保护" style={{ marginBottom: 0 }}>
                    <InputNumber min={0} max={10000000} step={1000} className="mono" style={{ width: '100%' }} placeholder="不变" />
                  </Form.Item>
                </Col>
                <Col span={8}>
                  <Form.Item name="maxDirtyRatio" label="最大脏行比例" tooltip="0~1 之间，如 0.05 表示 5%" style={{ marginBottom: 0 }}>
                    <InputNumber min={0} max={1} step={0.01} className="mono" style={{ width: '100%' }} placeholder="不变" />
                  </Form.Item>
                </Col>
                <Col span={8}>
                  <Form.Item name="onExceedLen" label="超长处理策略" tooltip="批量设置字段映射的 onExceedLen" style={{ marginBottom: 0 }}>
                    <Select
                      allowClear
                      placeholder="保持原配置"
                      options={[
                        { value: 'ERROR', label: '报错进脏表 (ERROR)' },
                        { value: 'TRUNCATE', label: '自动截断 (TRUNCATE)' },
                      ]}
                    />
                  </Form.Item>
                </Col>
              </Row>
            </div>

            <div className="form-section-group" style={{ marginBottom: 0 }}>
              <div className="form-section-title">源端过滤条件覆写</div>
              <Row gutter={16}>
                <Col span={24}>
                  <Form.Item
                    name="whereClause"
                    label="源端过滤条件 (WHERE)"
                    tooltip="不带 WHERE 关键字，如 UPDATE_TIME >= DATE '2025-01-01'"
                    style={{ marginBottom: 8 }}
                  >
                    <Input.TextArea
                      className="mono"
                      rows={2}
                      disabled={Boolean(watchedClearWhere)}
                      placeholder="留空保持不变；输入后将统一覆盖所选任务的 WHERE 过滤条件"
                    />
                  </Form.Item>
                  <Form.Item name="clearWhereClause" valuePropName="checked" style={{ marginBottom: 0 }}>
                    <Checkbox>清空所选任务原有的 WHERE 过滤条件</Checkbox>
                  </Form.Item>
                </Col>
              </Row>
            </div>
          </Form>
        </Space>
      </Modal>

      {/* Batch Lint Drawer */}
      <Drawer
        open={batchLintOpen}
        onClose={() => setBatchLintOpen(false)}
        width="min(900px, 94vw)"
        destroyOnHidden
        title={
          <Space size={8} wrap>
            <ShieldCheck size={16} strokeWidth={1.8} />
            <span>映射任务批量体检报告 (Lint)</span>
            {batchLintResult && (
              <StatusPill tone={batchLintResult.errorJobs > 0 ? 'red' : 'green'} mono>
                {batchLintResult.passedJobs}/{batchLintResult.totalJobs} 通过
              </StatusPill>
            )}
          </Space>
        }
      >
        {batchLintLoading ? (
          <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 12, padding: 72 }}>
            <Spin size="large" />
            <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
              正在并行校验所选任务的字段类型、非空必填、字典引用与跨任务依赖...
            </span>
          </div>
        ) : !batchLintResult ? (
          <Empty description="暂无体检结果" />
        ) : (
          <Space direction="vertical" style={{ width: '100%' }} size={14}>
            <div className="geist-kpi-grid">
              <KpiCard label="已体检任务数" value={batchLintResult.totalJobs} dotTone="neutral" />
              <KpiCard label="体检通过" value={batchLintResult.passedJobs} dotTone="green" valueTone="green" />
              <KpiCard
                label="含阻断错误"
                value={batchLintResult.errorJobs}
                dotTone={batchLintResult.errorJobs > 0 ? 'red' : 'green'}
                valueTone={batchLintResult.errorJobs > 0 ? 'red' : 'green'}
              />
              <KpiCard
                label="含风险警告"
                value={batchLintResult.warningJobs}
                dotTone={batchLintResult.warningJobs > 0 ? 'amber' : 'neutral'}
                valueTone={batchLintResult.warningJobs > 0 ? 'amber' : 'default'}
              />
            </div>

            <Segmented
              size="small"
              value={batchLintFilter}
              onChange={(v) => setBatchLintFilter(v as 'ALL' | 'ERROR' | 'WARN' | 'PASS')}
              options={[
                { value: 'ALL', label: `全部 (${batchLintResult.totalJobs})` },
                { value: 'ERROR', label: `阻断错误 (${batchLintResult.errorJobs})` },
                { value: 'WARN', label: `含警告 (${batchLintResult.warningJobs})` },
                { value: 'PASS', label: `已通过 (${batchLintResult.passedJobs})` },
              ]}
            />

            <Table<BatchLintJobItem>
              size="small"
              rowKey="jobId"
              dataSource={filteredLintItems}
              pagination={{ pageSize: 15, showTotal: (t) => `共 ${t} 个任务` }}
              scroll={{ x: 'max-content' }}
              expandable={{
                rowExpandable: (item) => (item.issues || []).length > 0,
                defaultExpandAllRows: filteredLintItems.length <= 10,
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
                      <div className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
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
                        setBatchLintOpen(false);
                        openEditor(item.jobId);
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

      {/* Auto-Infer Lineage Dependencies Confirmation Modal */}
      <Modal
        open={inferredDepCandidates.length > 0}
        onCancel={() => !applyingInferredDeps && setInferredDepCandidates([])}
        onOk={() => void handleApplyInferredDeps()}
        confirmLoading={applyingInferredDeps}
        okText={`应用已选 ${selectedInferredKeys.length} 条依赖`}
        okButtonProps={{ disabled: selectedInferredKeys.length === 0 }}
        cancelText="取消"
        width="min(680px, 94vw)"
        title={
          <Space size={8}>
            <Sparkles size={15} strokeWidth={1.9} />
            <span>自动推演跨任务执行依赖（基于血缘 ID_MAP / TARGET_LOOKUP）</span>
          </Space>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={10}>
          <Alert
            type="info"
            showIcon
            message={`扫描发现 ${inferredDepCandidates.length} 条隐含跨任务数据依赖尚未配置到 DAG 执行顺序中，请确认勾选要自动补全的依赖边：`}
          />
          <Table
            size="small"
            rowKey="key"
            pagination={false}
            scroll={{ y: 320 }}
            dataSource={inferredDepCandidates}
            rowSelection={{
              selectedRowKeys: selectedInferredKeys,
              onChange: (keys) => setSelectedInferredKeys(keys.map(String)),
            }}
            columns={[
              {
                title: '前置任务 (先执行)',
                dataIndex: 'fromJobName',
                render: (v: string, r) => (
                  <div>
                    <div style={{ fontWeight: 600 }}>{v}</div>
                    <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                      {r.fromJobCode}
                    </span>
                  </div>
                ),
              },
              {
                title: '血缘依据',
                dataIndex: 'kind',
                width: 150,
                render: (kind: string, r) => (
                  <Tooltip title={r.detail}>
                    <span>
                      <StatusPill tone={kind === 'ID_MAP' ? 'blue' : 'violet'} mono>
                        {r.detail || kind}
                      </StatusPill>
                    </span>
                  </Tooltip>
                ),
              },
              {
                title: '下游任务 (后执行)',
                dataIndex: 'toJobName',
                render: (v: string, r) => (
                  <div>
                    <div style={{ fontWeight: 600 }}>{v}</div>
                    <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                      {r.toJobCode}
                    </span>
                  </div>
                ),
              },
            ]}
          />
        </Space>
      </Modal>
    </Space>
  );
}
