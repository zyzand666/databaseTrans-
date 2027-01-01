import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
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
  Checkbox,
  Drawer,
  Empty,
  Modal,
  Select,
  Space,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import {
  ArrowRight,
  Flag,
  GitBranch,
  GitFork,
  LayoutGrid,
  MessageSquareText,
  Play,
  Sparkles,
  Undo2,
  X,
} from 'lucide-react';
import { api } from '../../api/client';
import type { MappingJobDsl, MigMappingJob } from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import { matchesFuzzyFields } from '../ui/MetaSelectOptions';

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

interface InferredDepCandidate {
  key: string;
  fromJobCode: string;
  fromJobName: string;
  toJobId: string;
  toJobCode: string;
  toJobName: string;
  kind: string;
  detail?: string;
}

const MAPPING_TONE: Record<string, PillTone> = {
  ONE_TO_ONE: 'neutral',
  N_TO_ONE: 'violet',
  ONE_TO_N: 'blue',
  M_TO_N: 'amber',
};

const MAX_VISIBLE_TARGET_PILLS = 3;
const COL_GAP = 420;
const ROW_GAP = 240;
const ORIGIN_X = 48;
const ORIGIN_Y = 48;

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

  if (saved.size === 0) return null;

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

  const coords = Array.from(saved.values());
  for (let i = 0; i < coords.length; i++) {
    for (let k = i + 1; k < coords.length; k++) {
      if (Math.abs(coords[i].x - coords[k].x) < 280 && Math.abs(coords[i].y - coords[k].y) < 150) {
        return null;
      }
    }
  }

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
            {job.mappingType
              .replace('ONE_TO_ONE', '1:1')
              .replace('N_TO_ONE', 'N:1')
              .replace('ONE_TO_N', '1:N')
              .replace('M_TO_N', 'M:N')}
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
              title={`该任务有 ${job.pendingReviewFieldCount} 个字段处于「待确认」状态${(job.remarkedFieldCount ?? 0) > 0 ? `，共 ${job.remarkedFieldCount} 条字段批注` : ''}，点击打开待确认清单`}
            >
              <InteractivePillButton
                className="nodrag nopan"
                ariaLabel={`查看任务 ${job.jobName} 的 ${job.pendingReviewFieldCount} 个待确认字段`}
                onClick={(e) => {
                  e.stopPropagation();
                  onOpenFieldReviews(job.id);
                }}
              >
                <StatusPill tone="amber" mono style={{ padding: '1px 7px' }}>
                  <Flag size={10} strokeWidth={2.1} />
                  待确认 {job.pendingReviewFieldCount} 列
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

export interface DagCanvasDrawerProps {
  open: boolean;
  projectId: string;
  jobs: MigMappingJob[];
  enabledCount: number;
  selectedJobIds: string[];
  selectedEnabledIds: string[];
  runningJobId: string | null;
  startingBatch: boolean;
  onClose: () => void;
  onToggleSelectJob: (jobId: string) => void;
  onChangeSelectedJobIds: (ids: string[]) => void;
  onEditJob: (jobId: string) => void;
  onRunSingleJob: (jobId: string) => void;
  onRunSelectedJobs: (jobIds: string[]) => void;
  onOpenFieldReviews: (jobId: string) => void;
  onJobsUpdated: (updater: (prev: MigMappingJob[]) => MigMappingJob[]) => void;
}

export default function DagCanvasDrawer({
  open,
  projectId,
  jobs,
  enabledCount,
  selectedJobIds,
  selectedEnabledIds,
  runningJobId,
  startingBatch,
  onClose,
  onToggleSelectJob,
  onChangeSelectedJobIds,
  onEditJob,
  onRunSingleJob,
  onRunSelectedJobs,
  onOpenFieldReviews,
  onJobsUpdated,
}: DagCanvasDrawerProps) {
  const jobsRef = useRef<MigMappingJob[]>(jobs);
  jobsRef.current = jobs;
  const selectedIdsRef = useRef<string[]>(selectedJobIds);
  selectedIdsRef.current = selectedJobIds;

  const [nodes, setNodes, onNodesChange] = useNodesState<Node<JobNodeData>>([]);
  const [edges, setEdges, onEdgesChange] = useEdgesState<Edge<DependencyEdgeData>>([]);
  const [rfInstance, setRfInstance] = useState<ReactFlowInstance<
    Node<JobNodeData>,
    Edge<DependencyEdgeData>
  > | null>(null);
  const [layoutLoading, setLayoutLoading] = useState(false);
  const [onlyDepsInDag, setOnlyDepsInDag] = useState(false);
  const [searchNodeCode, setSearchNodeCode] = useState<string | undefined>(undefined);
  const [highlightedJobCode, setHighlightedJobCode] = useState<string | null>(null);
  const highlightTimerRef = useRef<number | null>(null);

  const [inferringDeps, setInferringDeps] = useState(false);
  const [applyingInferredDeps, setApplyingInferredDeps] = useState(false);
  const [inferredDepCandidates, setInferredDepCandidates] = useState<InferredDepCandidate[]>([]);
  const [selectedInferredKeys, setSelectedInferredKeys] = useState<string[]>([]);

  useEffect(() => {
    return () => {
      if (highlightTimerRef.current) {
        window.clearTimeout(highlightTimerRef.current);
      }
    };
  }, []);

  const dependentsByJobCode = useMemo(() => {
    const map = new Map<string, MigMappingJob[]>();
    for (const j of jobs) {
      for (const dep of parseDependsOn(j)) {
        if (dep === j.jobCode) continue;
        const arr = map.get(dep);
        if (arr) arr.push(j);
        else map.set(dep, [j]);
      }
    }
    return map;
  }, [jobs]);

  const nodeSearchOptions = useMemo(
    () =>
      jobs.map((j) => ({
        value: j.jobCode,
        label: `${j.jobName} (${j.jobCode})`,
      })),
    [jobs]
  );

  const syncWavesOntoNodes = useCallback(
    (nextList: MigMappingJob[]) => {
      const nextWaves = computeWaveMap(nextList);
      const byCode = new Map(nextList.map((j) => [j.jobCode, j]));
      setNodes((prev) =>
        prev.map((n) => {
          const nextWave = nextWaves.get(n.id) || 1;
          const updatedJob = byCode.get(n.id) || n.data.job;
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
      onJobsUpdated((prev) => prev.map((j) => (j.id === saved.id ? updated : j)));
      syncWavesOntoNodes(nextList);
      return updated;
    },
    [onJobsUpdated, syncWavesOntoNodes]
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

  const handleNodeDragStop = useCallback(
    async (_: unknown, node: Node<JobNodeData>) => {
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
        const updated = { ...saved, dslJson: undefined };
        jobsRef.current = jobsRef.current.map((j) => (j.id === saved.id ? updated : j));
        onJobsUpdated((prev) => prev.map((j) => (j.id === saved.id ? updated : j)));
      } catch {
        // silent fallback for layout save
      }
    },
    [onJobsUpdated]
  );

  const handleNodeClick = useCallback(
    (event: React.MouseEvent, node: Node<JobNodeData>) => {
      if (!(event.ctrlKey || event.metaKey || event.shiftKey)) return;
      onToggleSelectJob(node.data.job.id);
    },
    [onToggleSelectJob]
  );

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
            onEdit: onEditJob,
            onRunSingle: onRunSingleJob,
            onToggleSelect: onToggleSelectJob,
            onOpenFieldReviews,
          },
        };
      });

      const validCodes = new Set(graphList.map((j) => j.jobCode));
      const nextEdges: Edge<DependencyEdgeData>[] = [];
      for (const j of graphList) {
        const deps = parseDependsOn(j);
        for (const dep of deps) {
          if (validCodes.has(dep) && dep !== j.jobCode) {
            nextEdges.push(makeDependencyEdge(dep, j.jobCode));
          }
        }
      }
      setNodes(nextNodes);
      setEdges(nextEdges);
    },
    [
      makeDependencyEdge,
      onEditJob,
      onOpenFieldReviews,
      onRunSingleJob,
      onToggleSelectJob,
      onlyDepsInDag,
      setEdges,
      setNodes,
    ]
  );

  // Build graph when drawer opens or when the set of job codes changes
  const jobSetSignature = useMemo(() => jobs.map((j) => j.jobCode).sort().join('|'), [jobs]);
  useEffect(() => {
    if (!open) return;
    if (jobsRef.current.length > 0) {
      buildGraph(jobsRef.current);
    } else {
      setNodes([]);
      setEdges([]);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, projectId, jobSetSignature]);

  // Keep node metadata, selection, highlight, and running state synced without resetting positions
  useEffect(() => {
    const idSet = new Set(selectedJobIds);
    const byCode = new Map(jobs.map((j) => [j.jobCode, j]));
    const nextWaves = computeWaveMap(jobs);
    setNodes((prev) =>
      prev.map((n) => {
        const latestJob = byCode.get(n.id) || n.data.job;
        const nextWave = nextWaves.get(n.id) || 1;
        const nextSel = idSet.has(latestJob.id);
        const nextHl = highlightedJobCode === n.id;
        const nextRun = runningJobId === latestJob.id;
        if (
          n.data.job === latestJob &&
          n.data.wave === nextWave &&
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
            job: latestJob,
            wave: nextWave,
            isSelected: nextSel,
            isHighlighted: nextHl,
            isRunningSingle: nextRun,
          },
        };
      })
    );
  }, [jobs, selectedJobIds, highlightedJobCode, runningJobId, setNodes]);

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
    onJobsUpdated(() => syncedList);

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
        await api.batchUpdateJobLayouts(projectId, layoutUpdates);
      }
      message.success('已按拓扑波次自动整理画布布局');
    } catch {
      message.warning('画布已重新排列，但部分节点位置未能持久化到服务端');
    } finally {
      setLayoutLoading(false);
    }
  }, [buildGraph, onJobsUpdated, projectId, rfInstance]);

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

  const handleToggleOnlyDepsInDag = useCallback(
    (checked: boolean) => {
      setOnlyDepsInDag(checked);
      if (jobsRef.current.length > 0) {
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
    onChangeSelectedJobIds(Array.from(nextIds));
    if (added > 0) {
      message.success(`已自动追加选中 ${added} 个下游依赖任务（共选中 ${nextIds.size} 个任务）`);
    } else {
      message.info('所选任务当前没有未选中的下游依赖任务');
    }
  }, [dependentsByJobCode, onChangeSelectedJobIds, selectedJobIds]);

  const handleInferDepsFromLineage = useCallback(async () => {
    setInferringDeps(true);
    try {
      const lineage = await api.getProjectLineage(projectId, false);
      const currentJobs = jobsRef.current;
      const byId = new Map(currentJobs.map((j) => [j.id, j]));
      const depMap = new Map<string, string[]>();
      currentJobs.forEach((j) => depMap.set(j.jobCode, [...parseDependsOn(j)]));

      const seen = new Set<string>();
      const candidates: InferredDepCandidate[] = [];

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
  }, [projectId]);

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
      buildGraph(jobsRef.current, true);
      requestAnimationFrame(() => {
        rfInstance?.fitView({ padding: 0.18, duration: 280 });
      });
      message.success(`已自动补全 ${addedCount} 条前置依赖并重新排版 DAG`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '应用自动推演依赖失败');
    } finally {
      setApplyingInferredDeps(false);
    }
  }, [buildGraph, inferredDepCandidates, persistJobDependsOn, rfInstance, selectedInferredKeys]);

  return (
    <>
      <Drawer
        open={open}
        onClose={onClose}
        width="min(1440px, 94vw)"
        destroyOnHidden
        styles={{
          body: {
            padding: 12,
            display: 'flex',
            flexDirection: 'column',
            gap: 8,
            height: '100%',
            overflow: 'hidden',
          },
        }}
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
      >
        <div className="ws-dag-toolbar">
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
              style={{ width: 210 }}
              placeholder="搜索并定位节点..."
              value={searchNodeCode}
              onChange={handleLocateNode}
              options={nodeSearchOptions}
            />
          </Space>
          <Space size={6} wrap>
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
              onClick={() => onRunSelectedJobs(selectedEnabledIds)}
            >
              执行所选 <span className="mono">({selectedEnabledIds.length})</span>
            </Button>
          </Space>
        </div>
        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', flexShrink: 0 }}>
          执行方向：从左到右按波次推进（从前置任务右侧绿点拖线到下游任务左侧黑点）；点击卡片勾选框或 Ctrl/Shift 点选可局部执行。
        </div>
        <div className="dag-canvas-wrapper ws-dag-drawer-canvas" style={{ flex: 1, minHeight: 0 }}>
          {onlyDepsInDag && nodes.length === 0 ? (
            <div
              style={{
                display: 'flex',
                flexDirection: 'column',
                alignItems: 'center',
                justifyContent: 'center',
                height: '100%',
                gap: 12,
              }}
            >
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
          ) : (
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
              <Background
                variant={BackgroundVariant.Dots}
                gap={18}
                size={1}
                color="var(--border-strong)"
              />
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

      {/* Auto-Infer Lineage Dependencies Confirmation Modal */}
      <Modal
        open={inferredDepCandidates.length > 0}
        centered
        destroyOnHidden
        onCancel={() => !applyingInferredDeps && setInferredDepCandidates([])}
        onOk={() => void handleApplyInferredDeps()}
        confirmLoading={applyingInferredDeps}
        okText={`应用已选 ${selectedInferredKeys.length} 条依赖`}
        okButtonProps={{ disabled: selectedInferredKeys.length === 0 }}
        cancelText="取消"
        width="min(680px, 94vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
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
                render: (v: string, r: InferredDepCandidate) => (
                  <div>
                    <div style={{ fontWeight: 600 }}>{v}</div>
                    <span
                      className="mono"
                      style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}
                    >
                      {r.fromJobCode}
                    </span>
                  </div>
                ),
              },
              {
                title: '血缘依据',
                dataIndex: 'kind',
                width: 150,
                render: (kind: string, r: InferredDepCandidate) => (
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
                render: (v: string, r: InferredDepCandidate) => (
                  <div>
                    <div style={{ fontWeight: 600 }}>{v}</div>
                    <span
                      className="mono"
                      style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}
                    >
                      {r.toJobCode}
                    </span>
                  </div>
                ),
              },
            ]}
          />
        </Space>
      </Modal>
    </>
  );
}
