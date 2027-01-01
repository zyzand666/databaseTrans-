import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import '@xyflow/react/dist/style.css';
import {
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MarkerType,
  MiniMap,
  Position,
  ReactFlow,
  type Edge,
  type Node,
  type NodeProps,
} from '@xyflow/react';
import {
  Alert,
  Button,
  Drawer,
  Empty,
  Input,
  Segmented,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  Typography,
  message,
} from 'antd';
import {
  AlertTriangle,
  ArrowRight,
  ChevronDown,
  ChevronRight,
  Crosshair,
  Download,
  ExternalLink,
  GitBranch,
  KeyRound,
  Map as MapIcon,
  Network,
  RefreshCw,
  ScanEye,
  Search,
  Table2,
  X,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  LineageColumnNode,
  LineageCrossJobLink,
  LineageFieldEdge,
  LineageJobNode,
  LineageTableNode,
  ProjectLineageGraph,
} from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';

const { Text } = Typography;

// Module-level instant cache so reopening Lineage X-Ray for the same project renders in 0ms
const CLIENT_LINEAGE_CACHE = new Map<string, ProjectLineageGraph>();
const LARGE_GRAPH_JOB_THRESHOLD = 20;

interface ProjectLineageDrawerProps {
  open: boolean;
  projectId: string;
  projectName?: string;
  onClose: () => void;
}

type XRayFocus =
  | { kind: 'source_table'; table: string }
  | { kind: 'target_table'; table: string }
  | { kind: 'source_col'; table: string; col: string }
  | { kind: 'target_col'; table: string; col: string }
  | { kind: 'job'; jobId: string };

interface TableNodeData extends Record<string, unknown> {
  side: 'source' | 'target';
  table: LineageTableNode;
  expanded: boolean;
  isHighlighted: boolean;
  isDimmed: boolean;
  highlightedCols: Set<string>;
  searchKeyword: string;
  onToggleExpand: (nodeId: string) => void;
  onFocusTable: (side: 'source' | 'target', tableName: string) => void;
  onFocusColumn: (side: 'source' | 'target', tableName: string, colName: string) => void;
}

interface JobNodeData extends Record<string, unknown> {
  job: LineageJobNode;
  isHighlighted: boolean;
  isDimmed: boolean;
  onFocusJob: (jobId: string) => void;
  onOpenEditor: (jobId: string) => void;
}

const REF_KIND_META: Record<string, { label: string; tone: PillTone; stroke: string }> = {
  DIRECT: { label: '字段映射', tone: 'neutral', stroke: 'var(--text-subtle)' },
  TRANSFORM: { label: '清洗映射', tone: 'neutral', stroke: 'var(--text-muted)' },
  DICT: { label: '字典翻译', tone: 'blue', stroke: 'var(--accent-blue)' },
  EXPR: { label: '公式计算', tone: 'violet', stroke: 'var(--status-violet)' },
  CTX_VAR: { label: '$ctx 变量', tone: 'violet', stroke: 'var(--status-violet)' },
  EXPLODE: { label: '一拆多行', tone: 'violet', stroke: 'var(--status-violet)' },
  ID_LOOKUP: { label: 'ID 对照', tone: 'blue', stroke: 'var(--accent-blue)' },
  TARGET_LOOKUP: { label: '目标反查', tone: 'blue', stroke: 'var(--accent-blue)' },
  CONST: { label: '常量', tone: 'amber', stroke: 'var(--status-amber)' },
};

function getRefMeta(kind?: string) {
  return REF_KIND_META[(kind || 'DIRECT').toUpperCase()] || REF_KIND_META.DIRECT;
}

const LineageTableCard = React.memo(function LineageTableCard({ id, data }: NodeProps<Node<TableNodeData>>) {
  const {
    side,
    table,
    expanded,
    isHighlighted,
    isDimmed,
    highlightedCols,
    searchKeyword,
    onToggleExpand,
    onFocusTable,
    onFocusColumn,
  } = data;

  const isSource = side === 'source';
  const kw = searchKeyword.trim().toLowerCase();

  const visibleCols = useMemo(() => {
    if (!expanded) return [];
    const cols = table.columns || [];
    if (!kw) return cols.slice(0, 40);
    const matched = cols.filter(
      (c) =>
        c.name.toLowerCase().includes(kw) ||
        (c.comment || '').toLowerCase().includes(kw) ||
        highlightedCols.has(c.name.toLowerCase())
    );
    return (matched.length > 0 ? matched : cols).slice(0, 40);
  }, [expanded, table.columns, kw, highlightedCols]);

  return (
    <div
      className={`lineage-node-card is-${side} ${isHighlighted ? 'is-highlighted' : ''} ${isDimmed ? 'is-dimmed' : ''}`}
      onClick={(e) => {
        e.stopPropagation();
        onFocusTable(side, table.tableName);
      }}
    >
      {!isSource && (
        <Handle
          type="target"
          position={Position.Left}
          style={{ width: 8, height: 8, background: 'var(--status-green)', border: '2px solid var(--bg-surface)' }}
        />
      )}
      {isSource && (
        <Handle
          type="source"
          position={Position.Right}
          style={{ width: 8, height: 8, background: 'var(--status-amber)', border: '2px solid var(--bg-surface)' }}
        />
      )}

      <div className="lineage-node-header">
        <div style={{ minWidth: 0, flex: 1 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
            <span className={`vfm-pane-badge ${isSource ? 'is-source' : 'is-target'}`}>
              {isSource ? 'SRC' : 'TGT'}
            </span>
            <span className="mono lineage-table-title" title={table.tableName}>
              {table.tableName}
            </span>
          </div>
          {table.comment && (
            <div className="lineage-table-comment" title={table.comment}>
              {table.comment}
            </div>
          )}
        </div>

        <button
          type="button"
          className="lineage-expand-btn"
          title={expanded ? '收起字段列表' : '展开字段并启用字段级 X-Ray 透视'}
          onClick={(e) => {
            e.stopPropagation();
            onToggleExpand(id);
          }}
        >
          {expanded ? <ChevronDown size={13} strokeWidth={2} /> : <ChevronRight size={13} strokeWidth={2} />}
          <span className="mono">
            {table.mappedColumnCount}/{table.totalColumnCount}
          </span>
        </button>
      </div>

      {!isSource && table.unmappedRequiredCount > 0 && (
        <div className="lineage-node-warn">
          <AlertTriangle size={11} strokeWidth={2.2} />
          <span>{table.unmappedRequiredCount} 个必填列尚未映射</span>
        </div>
      )}

      {expanded && (
        <div className="lineage-col-list nodrag nowheel">
          {visibleCols.map((col: LineageColumnNode) => {
            const colLower = col.name.toLowerCase();
            const isColHl = highlightedCols.has(colLower);
            const isReqGap = !isSource && col.mappedCount === 0 && !col.nullable && !col.autoIncrement && !col.defaultValue;
            return (
              <div
                key={col.name}
                className={`lineage-col-row ${isColHl ? 'is-col-highlighted' : ''} ${isReqGap ? 'is-col-gap' : ''}`}
                onClick={(e) => {
                  e.stopPropagation();
                  onFocusColumn(side, table.tableName, col.name);
                }}
              >
                <div style={{ display: 'flex', alignItems: 'center', gap: 4, minWidth: 0, flex: 1 }}>
                  {col.primaryKey && <KeyRound size={10} color="var(--status-amber-text)" strokeWidth={2.2} />}
                  <span className="mono lineage-col-name" title={`${col.name}${col.comment ? ` · ${col.comment}` : ''}`}>
                    {col.name}
                  </span>
                </div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 4, flexShrink: 0 }}>
                  {col.nativeType && (
                    <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                      {col.nativeType}
                    </span>
                  )}
                  {col.mappedCount > 0 ? (
                    <span className="lineage-col-count mono">×{col.mappedCount}</span>
                  ) : isReqGap ? (
                    <span className="lineage-col-gap-dot" title="必填未映射" />
                  ) : null}
                </div>
              </div>
            );
          })}
          {table.columns.length > 40 && (
            <div style={{ padding: '4px 8px', fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)', textAlign: 'center' }}>
              仅展示前 40 列（共 {table.columns.length} 列），可顶部搜索精确定位
            </div>
          )}
        </div>
      )}
    </div>
  );
});

const LineageJobCard = React.memo(function LineageJobCard({ data }: NodeProps<Node<JobNodeData>>) {
  const { job, isHighlighted, isDimmed, onFocusJob, onOpenEditor } = data;
  const topologyTone: PillTone =
    job.mappingType === 'ONE_TO_N'
      ? 'blue'
      : job.mappingType === 'N_TO_ONE' || job.mappingType === 'M_TO_N'
        ? 'violet'
        : 'neutral';

  return (
    <div
      className={`lineage-job-card ${isHighlighted ? 'is-highlighted' : ''} ${isDimmed ? 'is-dimmed' : ''} ${!job.enabled ? 'is-disabled' : ''}`}
      onClick={(e) => {
        e.stopPropagation();
        onFocusJob(job.jobId);
      }}
    >
      <Handle
        type="target"
        id="left"
        position={Position.Left}
        style={{ width: 8, height: 8, background: 'var(--brand-primary)', border: '2px solid var(--bg-surface)' }}
      />
      <Handle
        type="source"
        id="right"
        position={Position.Right}
        style={{ width: 8, height: 8, background: 'var(--brand-primary)', border: '2px solid var(--bg-surface)' }}
      />
      <Handle
        type="target"
        id="top"
        position={Position.Top}
        style={{ width: 7, height: 7, background: 'var(--accent-blue)', border: '2px solid var(--bg-surface)' }}
      />
      <Handle
        type="source"
        id="bottom"
        position={Position.Bottom}
        style={{ width: 7, height: 7, background: 'var(--accent-blue)', border: '2px solid var(--bg-surface)' }}
      />

      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
        <Space size={4}>
          <GitBranch size={12} color="var(--text-secondary)" strokeWidth={2} />
          <span style={{ fontWeight: 650, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
            {job.jobName}
          </span>
        </Space>
        <Tooltip title="打开该任务映射编辑器">
          <button
            type="button"
            className="lineage-open-btn"
            onClick={(e) => {
              e.stopPropagation();
              onOpenEditor(job.jobId);
            }}
          >
            <ExternalLink size={11} strokeWidth={2} />
          </button>
        </Tooltip>
      </div>

      <div style={{ display: 'flex', alignItems: 'center', gap: 4, flexWrap: 'wrap', marginTop: 6 }}>
        <StatusPill tone={topologyTone} style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
          {job.sourceMode}
        </StatusPill>
        <StatusPill tone="neutral" mono style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
          {job.fieldCount} 字段
        </StatusPill>
        {!job.enabled && (
          <StatusPill tone="neutral" style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
            已停用
          </StatusPill>
        )}
        {job.idMapDomain && (
          <StatusPill tone="blue" mono style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
            idMap:{job.idMapDomain}
          </StatusPill>
        )}
        {job.hasRouteCondition && (
          <StatusPill tone="amber" style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
            路由
          </StatusPill>
        )}
        {job.hasRowExplode && (
          <StatusPill tone="violet" style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
            拆行
          </StatusPill>
        )}
        {job.dictCodes.length > 0 && (
          <StatusPill tone="blue" style={{ padding: '0 6px', fontSize: 'var(--fs-2xs)' }}>
            {job.dictCodes.length} 字典
          </StatusPill>
        )}
      </div>
    </div>
  );
});

const LINEAGE_NODE_TYPES = {
  lineageTable: LineageTableCard,
  lineageJob: LineageJobCard,
};

export default function ProjectLineageDrawer({
  open,
  projectId,
  projectName,
  onClose,
}: ProjectLineageDrawerProps) {
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);
  const [graph, setGraph] = useState<ProjectLineageGraph | null>(null);
  const [viewMode, setViewMode] = useState<'graph' | 'matrix'>('graph');
  const [searchKeyword, setSearchKeyword] = useState('');
  const [onlyEnabled, setOnlyEnabled] = useState(false);
  const [onlyTransforms, setOnlyTransforms] = useState(false);
  const [isolateFocused, setIsolateFocused] = useState(false);
  const [showMiniMap, setShowMiniMap] = useState(false);
  const [expandedNodes, setExpandedNodes] = useState<Set<string>>(() => new Set());
  const [xrayFocus, setXrayFocus] = useState<XRayFocus | null>(null);
  const autoHydrateTimerRef = useRef<number | null>(null);

  const clearAutoHydrateTimer = useCallback(() => {
    if (autoHydrateTimerRef.current !== null) {
      window.clearTimeout(autoHydrateTimerRef.current);
      autoHydrateTimerRef.current = null;
    }
  }, []);

  const loadLineage = useCallback(
    async (refresh = false, silent = false) => {
      if (!projectId) return;
      clearAutoHydrateTimer();
      if (!silent) setLoading(true);
      try {
        const res = await api.getProjectLineage(projectId, refresh);
        CLIENT_LINEAGE_CACHE.set(projectId, res);
        setGraph(res);
        // Auto-expand first 2 source and target tables only for compact projects
        if (!silent && res.sourceTables.length <= 4 && res.targetTables.length <= 4) {
          const autoExp = new Set<string>();
          res.sourceTables.slice(0, 3).forEach((t) => autoExp.add(`src::${t.tableName.toLowerCase()}`));
          res.targetTables.slice(0, 3).forEach((t) => autoExp.add(`tgt::${t.tableName.toLowerCase()}`));
          setExpandedNodes(autoExp);
        }
        // Automatically turn on subgraph isolation for large projects so searching/focusing is silky smooth
        if (!silent && res.jobs.length > LARGE_GRAPH_JOB_THRESHOLD) {
          setIsolateFocused(true);
        }
        // If backend returned fast DSL-only graph while warming remote DB metadata, silently hydrate once after 2.2s
        if (!silent && res.metadataDegraded) {
          autoHydrateTimerRef.current = window.setTimeout(() => {
            autoHydrateTimerRef.current = null;
            void loadLineage(false, true);
          }, 2200);
        }
      } catch (e: unknown) {
        if (!silent) {
          message.error(e instanceof Error ? e.message : '加载全链路血缘图失败');
        }
      } finally {
        if (!silent) setLoading(false);
      }
    },
    [projectId, clearAutoHydrateTimer]
  );

  useEffect(() => {
    if (open) {
      const cached = CLIENT_LINEAGE_CACHE.get(projectId);
      if (cached) {
        setGraph(cached);
        // Background silent refresh so cached view opens in 0ms while staying fresh
        void loadLineage(false, true);
      } else {
        setGraph(null);
        void loadLineage(false, false);
      }
    } else {
      clearAutoHydrateTimer();
      setXrayFocus(null);
    }
    return () => {
      clearAutoHydrateTimer();
    };
  }, [open, projectId, loadLineage, clearAutoHydrateTimer]);

  const handleToggleExpand = useCallback((nodeId: string) => {
    setExpandedNodes((prev) => {
      const next = new Set(prev);
      if (next.has(nodeId)) next.delete(nodeId);
      else next.add(nodeId);
      return next;
    });
  }, []);

  const handleFocusTable = useCallback((side: 'source' | 'target', tableName: string) => {
    setXrayFocus((prev) => {
      const targetKind = side === 'source' ? 'source_table' : 'target_table';
      if (prev && prev.kind === targetKind && prev.table.toLowerCase() === tableName.toLowerCase()) {
        return null;
      }
      return { kind: targetKind, table: tableName };
    });
  }, []);

  const handleFocusColumn = useCallback((side: 'source' | 'target', tableName: string, colName: string) => {
    setXrayFocus((prev) => {
      const targetKind = side === 'source' ? 'source_col' : 'target_col';
      if (
        prev &&
        prev.kind === targetKind &&
        prev.table.toLowerCase() === tableName.toLowerCase() &&
        prev.col.toLowerCase() === colName.toLowerCase()
      ) {
        return null;
      }
      return { kind: targetKind, table: tableName, col: colName };
    });
  }, []);

  const handleFocusJob = useCallback((jobId: string) => {
    setXrayFocus((prev) => (prev && prev.kind === 'job' && prev.jobId === jobId ? null : { kind: 'job', jobId }));
  }, []);

  const handleOpenEditor = useCallback(
    (jobId: string, targetTable?: string, targetCol?: string) => {
      const params = new URLSearchParams();
      if (targetTable) params.set('targetTable', targetTable);
      if (targetCol) params.set('targetCol', targetCol);
      const qs = params.toString();
      onClose();
      navigate(`/projects/${projectId}/jobs/${jobId}/editor${qs ? `?${qs}` : ''}`);
    },
    [navigate, onClose, projectId]
  );

  // Filter field edges & jobs based on toggles
  const filteredEdges = useMemo<LineageFieldEdge[]>(() => {
    if (!graph) return [];
    const kw = searchKeyword.trim().toLowerCase();
    return graph.fieldEdges.filter((e) => {
      if (onlyEnabled && !e.enabled) return false;
      if (onlyTransforms && e.referenceKind === 'DIRECT') return false;
      if (kw) {
        return (
          e.sourceTable.toLowerCase().includes(kw) ||
          e.sourceCol.toLowerCase().includes(kw) ||
          e.targetTable.toLowerCase().includes(kw) ||
          e.targetCol.toLowerCase().includes(kw) ||
          e.jobName.toLowerCase().includes(kw) ||
          (e.expr || '').toLowerCase().includes(kw) ||
          (e.dictCode || '').toLowerCase().includes(kw) ||
          (e.idMapDomain || '').toLowerCase().includes(kw)
        );
      }
      return true;
    });
  }, [graph, onlyEnabled, onlyTransforms, searchKeyword]);

  // Compute X-Ray highlight sets (from either explicit xrayFocus or searchKeyword)
  const xrayState = useMemo(() => {
    if (!graph) {
      return {
        active: false,
        srcTables: new Set<string>(),
        tgtTables: new Set<string>(),
        jobs: new Set<string>(),
        srcColsByTable: new Map<string, Set<string>>(),
        tgtColsByTable: new Map<string, Set<string>>(),
        matchedEdges: [] as LineageFieldEdge[],
        matchedCrossLinks: [] as LineageCrossJobLink[],
      };
    }

    const activeEdges = graph.fieldEdges.filter((e) => !onlyEnabled || e.enabled);
    const kw = searchKeyword.trim().toLowerCase();

    if (!xrayFocus && !kw) {
      return {
        active: false,
        srcTables: new Set<string>(),
        tgtTables: new Set<string>(),
        jobs: new Set<string>(),
        srcColsByTable: new Map<string, Set<string>>(),
        tgtColsByTable: new Map<string, Set<string>>(),
        matchedEdges: [] as LineageFieldEdge[],
        matchedCrossLinks: [] as LineageCrossJobLink[],
      };
    }

    const matchedEdges = activeEdges.filter((e) => {
      if (xrayFocus) {
        if (xrayFocus.kind === 'source_table') return e.sourceTable.toLowerCase() === xrayFocus.table.toLowerCase();
        if (xrayFocus.kind === 'target_table') return e.targetTable.toLowerCase() === xrayFocus.table.toLowerCase();
        if (xrayFocus.kind === 'source_col') {
          return (
            e.sourceTable.toLowerCase() === xrayFocus.table.toLowerCase() &&
            e.sourceCol.toLowerCase() === xrayFocus.col.toLowerCase()
          );
        }
        if (xrayFocus.kind === 'target_col') {
          return (
            e.targetTable.toLowerCase() === xrayFocus.table.toLowerCase() &&
            e.targetCol.toLowerCase() === xrayFocus.col.toLowerCase()
          );
        }
        if (xrayFocus.kind === 'job') return e.jobId === xrayFocus.jobId;
      }
      if (kw) {
        return (
          e.sourceTable.toLowerCase().includes(kw) ||
          e.sourceCol.toLowerCase().includes(kw) ||
          e.targetTable.toLowerCase().includes(kw) ||
          e.targetCol.toLowerCase().includes(kw) ||
          e.jobName.toLowerCase().includes(kw) ||
          (e.expr || '').toLowerCase().includes(kw) ||
          (e.dictCode || '').toLowerCase().includes(kw) ||
          (e.idMapDomain || '').toLowerCase().includes(kw)
        );
      }
      return false;
    });

    const srcTables = new Set<string>();
    const tgtTables = new Set<string>();
    const jobs = new Set<string>();
    const srcColsByTable = new Map<string, Set<string>>();
    const tgtColsByTable = new Map<string, Set<string>>();

    if (xrayFocus) {
      if (xrayFocus.kind === 'source_table') srcTables.add(xrayFocus.table.toLowerCase());
      if (xrayFocus.kind === 'target_table') tgtTables.add(xrayFocus.table.toLowerCase());
      if (xrayFocus.kind === 'source_col') {
        const tl = xrayFocus.table.toLowerCase();
        srcTables.add(tl);
        srcColsByTable.set(tl, new Set([xrayFocus.col.toLowerCase()]));
      }
      if (xrayFocus.kind === 'target_col') {
        const tl = xrayFocus.table.toLowerCase();
        tgtTables.add(tl);
        tgtColsByTable.set(tl, new Set([xrayFocus.col.toLowerCase()]));
      }
      if (xrayFocus.kind === 'job') jobs.add(xrayFocus.jobId);
    }

    matchedEdges.forEach((e) => {
      const st = e.sourceTable.toLowerCase();
      const tt = e.targetTable.toLowerCase();
      if (!st.startsWith('__')) {
        srcTables.add(st);
        const sSet = srcColsByTable.get(st) || new Set<string>();
        sSet.add(e.sourceCol.toLowerCase());
        srcColsByTable.set(st, sSet);
      }
      tgtTables.add(tt);
      const tSet = tgtColsByTable.get(tt) || new Set<string>();
      tSet.add(e.targetCol.toLowerCase());
      tgtColsByTable.set(tt, tSet);
      jobs.add(e.jobId);
    });

    // Also include cross-job links touching highlighted jobs
    const matchedCrossLinks = graph.crossJobLinks.filter(
      (cl) => jobs.has(cl.fromJobId) || jobs.has(cl.toJobId)
    );
    matchedCrossLinks.forEach((cl) => {
      jobs.add(cl.fromJobId);
      jobs.add(cl.toJobId);
    });

    return {
      active: true,
      srcTables,
      tgtTables,
      jobs,
      srcColsByTable,
      tgtColsByTable,
      matchedEdges,
      matchedCrossLinks,
    };
  }, [graph, xrayFocus, searchKeyword, onlyEnabled]);

  const isLargeGraph = Boolean(graph && graph.jobs.length > LARGE_GRAPH_JOB_THRESHOLD);

  // Build ReactFlow Nodes & Edges (3-column layered layout with large-graph optimization)
  const { rfNodes, rfEdges } = useMemo(() => {
    if (!graph) return { rfNodes: [] as Node[], rfEdges: [] as Edge[] };

    const shouldIsolate = isolateFocused && xrayState.active;

    let visibleJobs = graph.jobs.filter((j) => !onlyEnabled || j.enabled);
    if (shouldIsolate) {
      visibleJobs = visibleJobs.filter((j) => xrayState.jobs.has(j.jobId));
    }
    const visibleJobIds = new Set(visibleJobs.map((j) => j.jobId));

    let visibleSrcTables = graph.sourceTables.filter(
      (t) => !onlyEnabled || t.jobIds.some((id) => visibleJobIds.has(id))
    );
    let visibleTgtTables = graph.targetTables.filter(
      (t) => !onlyEnabled || t.jobIds.some((id) => visibleJobIds.has(id))
    );
    if (shouldIsolate) {
      visibleSrcTables = visibleSrcTables.filter((t) => xrayState.srcTables.has(t.tableName.toLowerCase()));
      visibleTgtTables = visibleTgtTables.filter((t) => xrayState.tgtTables.has(t.tableName.toLowerCase()));
    }

    const visibleSrcSet = new Set(visibleSrcTables.map((t) => t.tableName.toLowerCase()));
    const visibleTgtSet = new Set(visibleTgtTables.map((t) => t.tableName.toLowerCase()));
    const compactEdges = isLargeGraph && !xrayState.active;

    const nodes: Node[] = [];
    const edges: Edge[] = [];

    const estimateTableHeight = (t: LineageTableNode, nodeId: string) => {
      if (!expandedNodes.has(nodeId)) return 76;
      const shown = Math.min(40, t.columns.length);
      return 86 + Math.min(260, shown * 26 + 12);
    };

    // Column 1: Source Tables
    let curY = 24;
    visibleSrcTables.forEach((t) => {
      const tl = t.tableName.toLowerCase();
      const nodeId = `src::${tl}`;
      const isHl = xrayState.active ? xrayState.srcTables.has(tl) : false;
      const isDim = !shouldIsolate && xrayState.active && !isHl;
      nodes.push({
        id: nodeId,
        type: 'lineageTable',
        position: { x: 24, y: curY },
        data: {
          side: 'source',
          table: t,
          expanded: expandedNodes.has(nodeId),
          isHighlighted: isHl,
          isDimmed: isDim,
          highlightedCols: xrayState.srcColsByTable.get(tl) || new Set<string>(),
          searchKeyword,
          onToggleExpand: handleToggleExpand,
          onFocusTable: handleFocusTable,
          onFocusColumn: handleFocusColumn,
        } satisfies TableNodeData,
      });
      curY += estimateTableHeight(t, nodeId) + 22;
    });

    // Column 2: Job Transformation Hubs
    let jobY = 36;
    visibleJobs.forEach((j) => {
      const nodeId = `job::${j.jobId}`;
      const isHl = xrayState.active ? xrayState.jobs.has(j.jobId) : false;
      const isDim = !shouldIsolate && xrayState.active && !isHl;
      nodes.push({
        id: nodeId,
        type: 'lineageJob',
        position: { x: 400, y: jobY },
        data: {
          job: j,
          isHighlighted: isHl,
          isDimmed: isDim,
          onFocusJob: handleFocusJob,
          onOpenEditor: (jid: string) => handleOpenEditor(jid),
        } satisfies JobNodeData,
      });
      jobY += 108;
    });

    // Column 3: Target Tables
    let tgtY = 24;
    visibleTgtTables.forEach((t) => {
      const tl = t.tableName.toLowerCase();
      const nodeId = `tgt::${tl}`;
      const isHl = xrayState.active ? xrayState.tgtTables.has(tl) : false;
      const isDim = !shouldIsolate && xrayState.active && !isHl;
      nodes.push({
        id: nodeId,
        type: 'lineageTable',
        position: { x: 780, y: tgtY },
        data: {
          side: 'target',
          table: t,
          expanded: expandedNodes.has(nodeId),
          isHighlighted: isHl,
          isDimmed: isDim,
          highlightedCols: xrayState.tgtColsByTable.get(tl) || new Set<string>(),
          searchKeyword,
          onToggleExpand: handleToggleExpand,
          onFocusTable: handleFocusTable,
          onFocusColumn: handleFocusColumn,
        } satisfies TableNodeData,
      });
      tgtY += estimateTableHeight(t, nodeId) + 22;
    });

    // Aggregate table -> job and job -> table edges
    const srcJobCount = new Map<string, number>();
    const jobTgtCount = new Map<string, { total: number; kinds: Set<string> }>();
    const activeEdges = graph.fieldEdges.filter((e) => !onlyEnabled || e.enabled);
    activeEdges.forEach((e) => {
      if (!e.sourceTable.startsWith('__')) {
        const k1 = `${e.sourceTable.toLowerCase()}||${e.jobId}`;
        srcJobCount.set(k1, (srcJobCount.get(k1) || 0) + 1);
      }
      const k2 = `${e.jobId}||${e.targetTable.toLowerCase()}`;
      const entry = jobTgtCount.get(k2) || { total: 0, kinds: new Set<string>() };
      entry.total++;
      entry.kinds.add(e.referenceKind);
      jobTgtCount.set(k2, entry);
    });

    const hlEdgeKeys = new Set<string>();
    if (xrayState.active) {
      xrayState.matchedEdges.forEach((e) => {
        if (!e.sourceTable.startsWith('__')) {
          hlEdgeKeys.add(`s2j::${e.sourceTable.toLowerCase()}::${e.jobId}`);
        }
        hlEdgeKeys.add(`j2t::${e.jobId}::${e.targetTable.toLowerCase()}`);
      });
    }

    visibleJobs.forEach((j) => {
      j.sourceTables.forEach((st) => {
        const sl = st.toLowerCase();
        if (!visibleSrcSet.has(sl)) return;
        const edgeId = `s2j::${sl}::${j.jobId}`;
        const cnt = srcJobCount.get(`${sl}||${j.jobId}`) || 0;
        const isHl = xrayState.active && hlEdgeKeys.has(edgeId);
        const isDim = !shouldIsolate && xrayState.active && !isHl;
        edges.push({
          id: edgeId,
          source: `src::${sl}`,
          target: `job::${j.jobId}`,
          targetHandle: 'left',
          animated: isHl,
          label: !compactEdges && cnt > 0 ? `${cnt} 列` : undefined,
          labelStyle: compactEdges
            ? undefined
            : { fontSize: 'var(--fs-2xs)', fontFamily: 'var(--font-mono)', fill: isHl ? 'var(--brand-primary)' : 'var(--text-subtle)' },
          labelBgStyle: compactEdges ? undefined : { fill: 'var(--bg-surface)', fillOpacity: 0.9 },
          style: {
            stroke: isHl ? 'var(--accent-blue)' : 'var(--border-strong)',
            strokeWidth: isHl ? 2.4 : 1.35,
            opacity: isDim ? 0.14 : 0.88,
          },
          markerEnd: compactEdges
            ? undefined
            : {
                type: MarkerType.ArrowClosed,
                color: isHl ? 'var(--accent-blue)' : 'var(--border-strong)',
              },
        });
      });

      j.targetTables.forEach((tt) => {
        const tl = tt.toLowerCase();
        if (!visibleTgtSet.has(tl)) return;
        const edgeId = `j2t::${j.jobId}::${tl}`;
        const info = jobTgtCount.get(`${j.jobId}||${tl}`);
        const isHl = xrayState.active && hlEdgeKeys.has(edgeId);
        const isDim = !shouldIsolate && xrayState.active && !isHl;
        const hasComplex = info ? info.kinds.has('EXPR') || info.kinds.has('DICT') || info.kinds.has('EXPLODE') : false;
        const strokeColor = isHl ? 'var(--status-violet)' : hasComplex ? 'var(--accent-blue)' : 'var(--status-green)';

        edges.push({
          id: edgeId,
          source: `job::${j.jobId}`,
          sourceHandle: 'right',
          target: `tgt::${tl}`,
          animated: isHl,
          label: !compactEdges && info && info.total > 0 ? `${info.total} 映射` : undefined,
          labelStyle: compactEdges
            ? undefined
            : { fontSize: 'var(--fs-2xs)', fontFamily: 'var(--font-mono)', fill: isHl ? 'var(--status-violet-text)' : 'var(--text-muted)' },
          labelBgStyle: compactEdges ? undefined : { fill: 'var(--bg-surface)', fillOpacity: 0.92 },
          style: {
            stroke: strokeColor,
            strokeWidth: isHl ? 2.5 : 1.4,
            opacity: isDim ? 0.14 : 0.9,
          },
          markerEnd: compactEdges
            ? undefined
            : {
                type: MarkerType.ArrowClosed,
                color: strokeColor,
              },
        });
      });
    });

    // Cross-job dependency edges (DEPENDS_ON / ID_MAP / TARGET_LOOKUP)
    graph.crossJobLinks.forEach((cl, idx) => {
      if (!visibleJobIds.has(cl.fromJobId) || !visibleJobIds.has(cl.toJobId)) return;
      const isHl = xrayState.active && xrayState.jobs.has(cl.fromJobId) && xrayState.jobs.has(cl.toJobId);
      const isDim = !shouldIsolate && xrayState.active && !isHl;
      const stroke = cl.kind === 'ID_MAP' ? 'var(--accent-blue)' : cl.kind === 'TARGET_LOOKUP' ? 'var(--status-violet)' : 'var(--status-amber)';
      edges.push({
        id: `cross::${idx}`,
        source: `job::${cl.fromJobId}`,
        sourceHandle: 'bottom',
        target: `job::${cl.toJobId}`,
        targetHandle: 'top',
        animated: !compactEdges || isHl,
        label: !compactEdges || isHl ? cl.detail || cl.kind : undefined,
        labelStyle: { fontSize: 'var(--fs-2xs)', fontFamily: 'var(--font-mono)', fill: stroke, fontWeight: 600 },
        labelBgStyle: { fill: 'var(--bg-surface)', fillOpacity: 0.95 },
        style: {
          stroke,
          strokeWidth: isHl ? 2.4 : 1.6,
          strokeDasharray: '5 4',
          opacity: isDim ? 0.15 : 0.95,
        },
        markerEnd: {
          type: MarkerType.ArrowClosed,
          color: stroke,
        },
      });
    });

    return { rfNodes: nodes, rfEdges: edges };
  }, [
    graph,
    onlyEnabled,
    isolateFocused,
    isLargeGraph,
    expandedNodes,
    xrayState,
    searchKeyword,
    handleToggleExpand,
    handleFocusTable,
    handleFocusColumn,
    handleFocusJob,
    handleOpenEditor,
  ]);

  const handleExportCsv = () => {
    if (!graph) return;
    const headers = ['任务名称', '任务编码', '启用状态', '来源表', '来源列', '映射方式', '血缘类型', '表达式/字典/常量', '目标表', '目标列', '路由条件'];
    const escapeCsv = (s?: string | null) => `"${String(s ?? '').replace(/"/g, '""')}"`;
    const rows = filteredEdges.map((e) => {
      const detail =
        e.mode === 'EXPR'
          ? e.expr || ''
          : e.mode === 'DICT'
            ? `DICT:${e.dictCode || ''}`
            : e.mode === 'CONST'
              ? `CONST:${e.constVal || ''}`
              : (e.transforms || []).join(',');
      return [
        e.jobName,
        e.jobCode,
        e.enabled ? '启用' : '停用',
        e.sourceTable,
        e.sourceCol,
        e.mode,
        e.referenceKind,
        detail,
        e.targetTable,
        e.targetCol,
        e.routeCondition || '',
      ]
        .map(escapeCsv)
        .join(',');
    });
    const csv = '\uFEFF' + [headers.map(escapeCsv).join(','), ...rows].join('\r\n');
    const blob = new Blob([csv], { type: 'text/csv;charset=utf-8;' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `lineage_${projectName || projectId}.csv`;
    a.click();
    URL.revokeObjectURL(url);
    message.success(`已导出 ${filteredEdges.length} 条字段血缘记录`);
  };

  const handleExpandAll = (expand: boolean) => {
    if (!graph) return;
    if (!expand) {
      setExpandedNodes(new Set());
      return;
    }
    const all = new Set<string>();
    graph.sourceTables.forEach((t) => all.add(`src::${t.tableName.toLowerCase()}`));
    graph.targetTables.forEach((t) => all.add(`tgt::${t.tableName.toLowerCase()}`));
    setExpandedNodes(all);
  };

  const focusTitle = useMemo(() => {
    if (!xrayFocus) return null;
    if (xrayFocus.kind === 'source_table') return `源表 · ${xrayFocus.table}`;
    if (xrayFocus.kind === 'target_table') return `目标表 · ${xrayFocus.table}`;
    if (xrayFocus.kind === 'source_col') return `源字段 · ${xrayFocus.table}.${xrayFocus.col}`;
    if (xrayFocus.kind === 'target_col') return `目标字段 · ${xrayFocus.table}.${xrayFocus.col}`;
    const job = graph?.jobs.find((j) => j.jobId === xrayFocus.jobId);
    return `迁移任务 · ${job?.jobName || xrayFocus.jobId}`;
  }, [xrayFocus, graph]);

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width="min(1440px, 96vw)"
      destroyOnHidden
      title={
        <Space size={10} wrap>
          <ScanEye size={17} color="var(--accent-blue)" strokeWidth={2} />
          <span style={{ fontWeight: 650 }}>全链路字段血缘 X-Ray</span>
          {projectName && <StatusPill tone="neutral">{projectName}</StatusPill>}
          {graph && (
            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              {graph.sourceSchema} → {graph.targetSchema}
            </span>
          )}
        </Space>
      }
      extra={
        <Space size={8}>
          <Button
            size="small"
            icon={<Download size={13} strokeWidth={1.8} />}
            disabled={!graph || filteredEdges.length === 0}
            onClick={handleExportCsv}
          >
            导出血缘 CSV
          </Button>
          <Button
            size="small"
            icon={<RefreshCw size={13} strokeWidth={1.8} />}
            loading={loading}
            onClick={() => void loadLineage(true, false)}
          >
            刷新元数据
          </Button>
        </Space>
      }
      styles={{ body: { padding: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
    >
      {loading && !graph ? (
        <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 12, padding: 100 }}>
          <Spin size="large" />
          <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
            正在扫描本批次映射 DSL 与表字段血缘...
          </span>
        </div>
      ) : !graph || graph.jobs.length === 0 ? (
        <div style={{ padding: 80 }}>
          <Empty description="当前批次尚无迁移任务，创建映射任务后即可查看全链路字段血缘 X-Ray" />
        </div>
      ) : (
        <div className="lineage-drawer-layout">
          {/* Top KPI & Control Bar */}
          <div className="lineage-topbar">
            <div className="lineage-kpi-strip">
              <StatusPill tone="amber" mono>
                源表 {graph.summary.sourceTableCount}
              </StatusPill>
              <ArrowRight size={12} color="var(--text-subtle)" />
              <StatusPill tone="neutral" mono>
                任务 {graph.summary.enabledJobCount}/{graph.summary.jobCount}
              </StatusPill>
              <ArrowRight size={12} color="var(--text-subtle)" />
              <StatusPill tone="green" mono>
                目标表 {graph.summary.targetTableCount}
              </StatusPill>
              <StatusPill tone="blue" mono>
                字段血缘 {graph.summary.fieldEdgeCount} 条
              </StatusPill>
              {graph.summary.crossJobLinkCount > 0 && (
                <StatusPill tone="violet" mono>
                  跨任务关联 {graph.summary.crossJobLinkCount}
                </StatusPill>
              )}
              {graph.summary.exprCount > 0 && (
                <StatusPill tone="violet" mono>
                  公式 {graph.summary.exprCount}
                </StatusPill>
              )}
              {graph.summary.dictUsageCount > 0 && (
                <StatusPill tone="blue" mono>
                  字典 {graph.summary.dictUsageCount}
                </StatusPill>
              )}
              {graph.summary.unmappedRequiredTargetCols > 0 && (
                <StatusPill tone="red" mono>
                  必填缺口 {graph.summary.unmappedRequiredTargetCols}
                </StatusPill>
              )}
              {typeof graph.elapsedMs === 'number' && (
                <Tooltip title={graph.fromCache ? '命中服务端指纹缓存，零数据库扫描秒开' : '实时解析耗时'}>
                  <StatusPill tone="neutral" mono>
                    {graph.fromCache ? `缓存 ${graph.elapsedMs}ms` : `${graph.elapsedMs}ms`}
                  </StatusPill>
                </Tooltip>
              )}
            </div>

            {graph.metadataDegraded && graph.metadataNotice && (
              <Alert
                type="info"
                showIcon
                banner
                style={{ borderRadius: 6, padding: '4px 10px', fontSize: 'var(--fs-xs)' }}
                message={graph.metadataNotice}
                action={
                  <Button size="small" type="link" onClick={() => void loadLineage(true, false)}>
                    补拉元数据
                  </Button>
                }
              />
            )}

            <div className="lineage-controls-row">
              <Space size={8} wrap>
                <Input
                  size="small"
                  allowClear
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  placeholder="X-Ray 穿透搜索：表名 / 字段名 / 表达式 / 字典 / idMap..."
                  value={searchKeyword}
                  onChange={(e) => setSearchKeyword(e.target.value)}
                  style={{ width: 320 }}
                />
                <Segmented
                  size="small"
                  value={viewMode}
                  onChange={(v) => setViewMode(v as 'graph' | 'matrix')}
                  options={[
                    {
                      value: 'graph',
                      label: (
                        <Space size={4}>
                          <Network size={12} strokeWidth={2} />
                          <span>全链路星图</span>
                        </Space>
                      ),
                    },
                    {
                      value: 'matrix',
                      label: (
                        <Space size={4}>
                          <Table2 size={12} strokeWidth={2} />
                          <span>字段追溯矩阵 ({filteredEdges.length})</span>
                        </Space>
                      ),
                    },
                  ]}
                />
                <label className="lineage-switch-label">
                  <Switch size="small" checked={onlyEnabled} onChange={setOnlyEnabled} />
                  <span>仅已启用</span>
                </label>
                {viewMode === 'graph' && (
                  <Tooltip title="开启后，在搜索或点击聚焦节点时自动隐藏无关表和任务，大批次缩放更流畅">
                    <label className="lineage-switch-label">
                      <Switch size="small" checked={isolateFocused} onChange={setIsolateFocused} />
                      <span>聚焦时隔离无关节点</span>
                    </label>
                  </Tooltip>
                )}
                {viewMode === 'matrix' && (
                  <label className="lineage-switch-label">
                    <Switch size="small" checked={onlyTransforms} onChange={setOnlyTransforms} />
                    <span>仅公式/字典/特殊</span>
                  </label>
                )}
              </Space>

              <Space size={6}>
                {viewMode === 'graph' && (
                  <>
                    <Button size="small" onClick={() => handleExpandAll(true)}>
                      全部展开字段
                    </Button>
                    <Button size="small" onClick={() => handleExpandAll(false)}>
                      全部收起
                    </Button>
                    <Tooltip title={showMiniMap ? '隐藏画布缩略图（避免遮挡边缘节点）' : '展开画布缩略图便于快速平移定位'}>
                      <Button
                        size="small"
                        type={showMiniMap ? 'primary' : 'default'}
                        icon={<MapIcon size={12} strokeWidth={1.9} />}
                        onClick={() => setShowMiniMap((v) => !v)}
                      >
                        {showMiniMap ? '隐藏缩略图' : '缩略图'}
                      </Button>
                    </Tooltip>
                  </>
                )}
                {xrayFocus && (
                  <Button
                    size="small"
                    type="primary"
                    icon={<X size={12} strokeWidth={2} />}
                    onClick={() => setXrayFocus(null)}
                  >
                    清除聚焦 ({focusTitle})
                  </Button>
                )}
              </Space>
            </div>
          </div>

          {/* Main Body */}
          {viewMode === 'graph' ? (
            <div className="lineage-graph-split">
              <div className="lineage-canvas-wrap">
                <ReactFlow
                  nodes={rfNodes}
                  edges={rfEdges}
                  nodeTypes={LINEAGE_NODE_TYPES}
                  fitView
                  fitViewOptions={{ padding: 0.2, maxZoom: 1 }}
                  minZoom={0.2}
                  maxZoom={1.6}
                  onlyRenderVisibleElements
                  onPaneClick={() => setXrayFocus(null)}
                  proOptions={{ hideAttribution: true }}
                >
                  <Background variant={BackgroundVariant.Dots} gap={18} size={1} color="var(--border-strong)" />
                  <Controls showInteractive={false} />
                  {showMiniMap && (!isLargeGraph || (isolateFocused && xrayState.active)) && (
                    <MiniMap
                      position="bottom-right"
                      pannable
                      zoomable
                      nodeColor={(n) => {
                        if (n.id.startsWith('src::')) return 'var(--status-amber)';
                        if (n.id.startsWith('tgt::')) return 'var(--status-green)';
                        return 'var(--brand-primary)';
                      }}
                      style={{
                        width: 140,
                        height: 86,
                        background: 'var(--bg-surface)',
                        opacity: 0.92,
                        border: '1px solid var(--border-default)',
                        borderRadius: 8,
                      }}
                    />
                  )}
                </ReactFlow>
              </div>

              {/* Right X-Ray Detail Side Panel */}
              <div className="lineage-xray-panel">
                <div className="lineage-xray-panel-header">
                  <Space size={6}>
                    <Crosshair size={14} color="var(--accent-blue)" strokeWidth={2} />
                    <span style={{ fontWeight: 650 }}>X-Ray 链路透视面板</span>
                  </Space>
                  {xrayFocus && (
                    <Button type="text" size="small" icon={<X size={13} />} onClick={() => setXrayFocus(null)} />
                  )}
                </div>

                {!xrayState.active ? (
                  <div className="lineage-xray-empty">
                    <div className="lineage-xray-empty-icon">
                      <ScanEye size={22} strokeWidth={1.7} />
                    </div>
                    <div style={{ fontWeight: 600, color: 'var(--text-primary)', marginBottom: 6 }}>
                      点击任意表、任务或展开后的字段
                    </div>
                    <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', lineHeight: 1.6 }}>
                      系统将自动淡出无关链路，精准透视该字段的上游来源、自定义公式、字典转换、跨任务
                      <span className="mono"> idLookup / targetLookup </span>
                      依赖与下游影响表。
                    </div>
                    {graph.crossJobLinks.length > 0 && (
                      <div style={{ marginTop: 18, width: '100%', textAlign: 'left' }}>
                        <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-muted)', marginBottom: 8 }}>
                          已识别跨任务血缘 ({graph.crossJobLinks.length})
                        </div>
                        <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                          {graph.crossJobLinks.slice(0, 8).map((cl, idx) => (
                            <div
                              key={idx}
                              className="lineage-trace-card"
                              style={{ cursor: 'pointer' }}
                              onClick={() => handleFocusJob(cl.toJobId)}
                            >
                              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
                                <StatusPill tone={cl.kind === 'ID_MAP' ? 'blue' : cl.kind === 'TARGET_LOOKUP' ? 'violet' : 'amber'}>
                                  {cl.detail || cl.kind}
                                </StatusPill>
                              </div>
                              <div style={{ fontSize: 'var(--fs-xs)', marginTop: 5, display: 'flex', alignItems: 'center', gap: 4, flexWrap: 'wrap' }}>
                                <span style={{ fontWeight: 600 }}>{cl.fromJobName}</span>
                                <ArrowRight size={11} color="var(--text-subtle)" />
                                <span style={{ fontWeight: 600 }}>{cl.toJobName}</span>
                              </div>
                            </div>
                          ))}
                        </div>
                      </div>
                    )}
                  </div>
                ) : (
                  <div className="lineage-xray-panel-body">
                    <div className="lineage-focus-banner">
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>当前透视对象</div>
                      <div className="mono" style={{ fontWeight: 650, fontSize: 'var(--fs-sm)', marginTop: 2 }}>
                        {focusTitle || `搜索 "${searchKeyword}"`}
                      </div>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 4 }}>
                        命中 <span className="mono" style={{ fontWeight: 600 }}>{xrayState.matchedEdges.length}</span> 条字段血缘 ·{' '}
                        涉及 <span className="mono" style={{ fontWeight: 600 }}>{xrayState.jobs.size}</span> 个任务
                      </div>
                    </div>

                    {xrayState.matchedCrossLinks.length > 0 && (
                      <div style={{ marginBottom: 12 }}>
                        <div className="lineage-section-label">跨任务关联依赖</div>
                        <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                          {xrayState.matchedCrossLinks.map((cl, i) => (
                            <div key={i} className="lineage-trace-card">
                              <Space size={6} wrap>
                                <StatusPill tone={cl.kind === 'ID_MAP' ? 'blue' : 'amber'}>{cl.detail || cl.kind}</StatusPill>
                                <span style={{ fontSize: 'var(--fs-xs)' }}>
                                  {cl.fromJobName} → {cl.toJobName}
                                </span>
                              </Space>
                            </div>
                          ))}
                        </div>
                      </div>
                    )}

                    <div className="lineage-section-label">字段级全链路明细 ({xrayState.matchedEdges.length})</div>
                    {xrayState.matchedEdges.length === 0 ? (
                      <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="该对象暂无已配置的字段映射边" />
                    ) : (
                      <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                        {xrayState.matchedEdges.slice(0, 60).map((e) => {
                          const refMeta = getRefMeta(e.referenceKind);
                          return (
                            <div key={e.id} className="lineage-trace-card">
                              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
                                <Space size={4} wrap>
                                  <StatusPill tone={refMeta.tone}>{refMeta.label}</StatusPill>
                                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>{e.jobName}</span>
                                </Space>
                                <Tooltip title="直达编辑器定位此字段">
                                  <Button
                                    size="small"
                                    type="link"
                                    style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                                    icon={<ExternalLink size={11} strokeWidth={2} />}
                                    onClick={() => handleOpenEditor(e.jobId, e.targetTable, e.targetCol)}
                                  >
                                    编辑
                                  </Button>
                                </Tooltip>
                              </div>

                              <div className="lineage-trace-path mono">
                                <span className="lineage-trace-end is-src">
                                  {e.sourceTable.startsWith('__') ? e.sourceCol : `${e.sourceTable}.${e.sourceCol}`}
                                </span>
                                <ArrowRight size={12} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
                                <span className="lineage-trace-end is-tgt">
                                  {e.targetTable}.{e.targetCol}
                                </span>
                              </div>

                              {e.expr && (
                                <div className="lineage-trace-code mono" title={e.expr}>
                                  {e.expr}
                                </div>
                              )}
                              {e.dictCode && (
                                <div style={{ marginTop: 4 }}>
                                  <StatusPill tone="blue" mono style={{ fontSize: 'var(--fs-2xs)' }}>
                                    字典: {e.dictCode}
                                    {e.defaultVal ? ` · 默认:${e.defaultVal}` : ''}
                                  </StatusPill>
                                </div>
                              )}
                              {e.routeCondition && (
                                <div style={{ marginTop: 4, fontSize: 'var(--fs-2xs)', color: 'var(--status-amber-text)' }}>
                                  路由条件：<span className="mono">{e.routeCondition}</span>
                                </div>
                              )}
                            </div>
                          );
                        })}
                        {xrayState.matchedEdges.length > 60 && (
                          <Text type="secondary" style={{ fontSize: 'var(--fs-xs)', textAlign: 'center' }}>
                            仅展示前 60 条，切换至「字段追溯矩阵」可查看全部 {xrayState.matchedEdges.length} 条
                          </Text>
                        )}
                      </div>
                    )}
                  </div>
                )}
              </div>
            </div>
          ) : (
            <div style={{ flex: 1, overflow: 'auto', padding: 16 }}>
              <Table
                size="small"
                rowKey="id"
                dataSource={filteredEdges}
                pagination={{ pageSize: 20, showSizeChanger: true, showTotal: (t) => `共 ${t} 条字段血缘` }}
                scroll={{ x: 'max-content' }}
                columns={[
                  {
                    title: '来源端 (老库)',
                    width: 240,
                    render: (_: unknown, e: LineageFieldEdge) =>
                      e.sourceTable.startsWith('__') ? (
                        <StatusPill tone={e.referenceKind === 'CONST' ? 'amber' : 'violet'} mono>
                          {e.sourceCol}
                        </StatusPill>
                      ) : (
                        <span className="mono">
                          <span style={{ color: 'var(--text-muted)' }}>{e.sourceTable}.</span>
                          <strong>{e.sourceCol}</strong>
                        </span>
                      ),
                  },
                  {
                    title: '转换逻辑 / 血缘类型',
                    width: 280,
                    render: (_: unknown, e: LineageFieldEdge) => {
                      const rm = getRefMeta(e.referenceKind);
                      return (
                        <Space direction="vertical" size={2} style={{ maxWidth: 260 }}>
                          <Space size={4} wrap>
                            <StatusPill tone={rm.tone}>{rm.label}</StatusPill>
                            {e.dictCode && (
                              <StatusPill tone="blue" mono>
                                {e.dictCode}
                              </StatusPill>
                            )}
                            {e.idMapDomain && (
                              <StatusPill tone="blue" mono>
                                idMap:{e.idMapDomain}
                              </StatusPill>
                            )}
                            {e.explodeEnabled && <StatusPill tone="violet">拆行</StatusPill>}
                          </Space>
                          {e.expr && (
                            <span
                              className="code-inline"
                              style={{
                                display: 'inline-block',
                                maxWidth: 250,
                                overflow: 'hidden',
                                textOverflow: 'ellipsis',
                                whiteSpace: 'nowrap',
                              }}
                              title={e.expr}
                            >
                              {e.expr}
                            </span>
                          )}
                        </Space>
                      );
                    },
                  },
                  {
                    title: '目标端 (新库)',
                    width: 240,
                    render: (_: unknown, e: LineageFieldEdge) => (
                      <span className="mono">
                        <span style={{ color: 'var(--status-green-text)' }}>{e.targetTable}.</span>
                        <strong>{e.targetCol}</strong>
                      </span>
                    ),
                  },
                  {
                    title: '所属迁移任务',
                    width: 200,
                    render: (_: unknown, e: LineageFieldEdge) => (
                      <Space size={4}>
                        <span>{e.jobName}</span>
                        {!e.enabled && <StatusPill tone="neutral">停用</StatusPill>}
                      </Space>
                    ),
                  },
                  {
                    title: '操作',
                    width: 110,
                    fixed: 'right',
                    render: (_: unknown, e: LineageFieldEdge) => (
                      <Button
                        size="small"
                        type="link"
                        icon={<ExternalLink size={12} strokeWidth={1.9} />}
                        onClick={() => handleOpenEditor(e.jobId, e.targetTable, e.targetCol)}
                      >
                        定位编辑
                      </Button>
                    ),
                  },
                ]}
              />
            </div>
          )}
        </div>
      )}
    </Drawer>
  );
}
