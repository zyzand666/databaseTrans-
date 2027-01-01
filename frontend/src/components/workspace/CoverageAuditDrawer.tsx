import React, { useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import '../../styles/workspace-overlays.css';
import { useNavigate } from 'react-router-dom';
import {
  Alert,
  Button,
  Drawer,
  Dropdown,
  Empty,
  Input,
  Modal,
  Popconfirm,
  Segmented,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import {
  AlertTriangle,
  ArrowRight,
  Ban,
  ChevronDown,
  ClipboardCheck,
  Columns3,
  Copy,
  Download,
  ExternalLink,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  ColumnCoverageDetail,
  MigProject,
  SourceColumnCoverageItem,
  SourceTableCoverageItem,
  TableCoverageReport,
} from '../../types/migrator';
import { KpiCard, StatusPill, type PillTone } from '../ui/GeistUI';

const IGNORE_REASON_PRESETS = ['历史备份表', '临时中间表', '系统日志表', '新库已废弃'];

interface Props {
  open: boolean;
  project: MigProject;
  onClose: () => void;
  onCreateJobForTable?: (tableName: string, comment?: string) => void;
  onCoverageChanged?: (report: TableCoverageReport) => void;
}

const USAGE_BADGE: Record<string, { label: string; tone: PillTone }> = {
  DIRECT: { label: '直连', tone: 'green' },
  TRANSFORM: { label: '内置清洗', tone: 'blue' },
  DICT: { label: '字典转换', tone: 'blue' },
  EXPR: { label: '表达式', tone: 'violet' },
  CTX: { label: '公共变量', tone: 'violet' },
  EXPLODE: { label: '列转多行', tone: 'violet' },
  ID_MAP: { label: 'ID映射', tone: 'blue' },
  CONDITION: { label: '仅条件引用', tone: 'amber' },
};

export default function CoverageAuditDrawer({
  open,
  project,
  onClose,
  onCreateJobForTable,
  onCoverageChanged,
}: Props) {
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);
  const [report, setReport] = useState<TableCoverageReport | null>(null);

  const [statusFilter, setStatusFilter] = useState<string>('ALL');
  const [keyword, setKeyword] = useState('');
  const [onlyNonEmpty, setOnlyNonEmpty] = useState(false);
  const [selectedTables, setSelectedTables] = useState<string[]>([]);

  // Mark-ignored modal (supports single or batch with reason)
  const [ignoreModalTables, setIgnoreModalTables] = useState<string[]>([]);
  const [ignoreReason, setIgnoreReason] = useState('历史备份/临时表，无需迁移');
  const [ignoreSubmitting, setIgnoreSubmitting] = useState(false);

  // Column-level drill-down drawer
  const [colDrawerTable, setColDrawerTable] = useState<string | null>(null);
  const [colLoading, setColLoading] = useState(false);
  const [colDetail, setColDetail] = useState<ColumnCoverageDetail | null>(null);
  const [colFilter, setColFilter] = useState<'ALL' | 'UNMAPPED' | 'MAPPED' | 'CONDITION_ONLY' | 'DISABLED_ONLY'>('ALL');
  const [colKeyword, setColKeyword] = useState('');
  const [exportingCsv, setExportingCsv] = useState(false);
  const colReqSeqRef = useRef(0);

  const loadCoverage = async (forceRefresh = false) => {
    setLoading(true);
    try {
      const data = await api.getTableCoverage(project.id, forceRefresh);
      setReport(data);
      setSelectedTables([]);
      onCoverageChanged?.(data);
      if (forceRefresh) {
        message.success('已从源库实时拉取最新表清单并重新盘点');
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载迁库覆盖度盘点失败');
    } finally {
      setLoading(false);
    }
  };

  const lastProjectIdRef = useRef<string | null>(null);

  useEffect(() => {
    if (lastProjectIdRef.current !== project.id) {
      lastProjectIdRef.current = project.id;
      setStatusFilter('ALL');
      setKeyword('');
      setOnlyNonEmpty(false);
      setSelectedTables([]);
      setColDrawerTable(null);
      setColDetail(null);
      setColFilter('ALL');
      setColKeyword('');
    }
    if (open) {
      loadCoverage(false);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, project.id]);

  const openColumnAudit = async (tableName: string, forceRefresh = false) => {
    const seq = ++colReqSeqRef.current;
    setColDrawerTable(tableName);
    if (!forceRefresh) {
      setColDetail(null);
      setColFilter('ALL');
      setColKeyword('');
    }
    setColLoading(true);
    try {
      const det = await api.getColumnCoverage(project.id, tableName, forceRefresh);
      if (seq !== colReqSeqRef.current) return;
      setColDetail(det);
      if (forceRefresh) {
        message.success('已实时穿透缓存重新拉取源表与目标表结构');
      }
    } catch (e: unknown) {
      if (seq !== colReqSeqRef.current) return;
      message.error(e instanceof Error ? e.message : '读取表字段覆盖失败');
    } finally {
      if (seq === colReqSeqRef.current) {
        setColLoading(false);
      }
    }
  };

  const handleExportCsv = async () => {
    setExportingCsv(true);
    try {
      const blob = await api.exportCoverageCsv(project.id);
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `migration_coverage_${project.id}.csv`;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      URL.revokeObjectURL(url);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导出盘点 CSV 失败');
    } finally {
      setExportingCsv(false);
    }
  };

  const handleConfirmIgnore = async () => {
    if (ignoreModalTables.length === 0) return;
    setIgnoreSubmitting(true);
    try {
      await api.updateIgnoredTables(project.id, {
        tables: ignoreModalTables,
        ignored: true,
        reason: ignoreReason.trim() || '无需迁移',
      });
      message.success(`已将 ${ignoreModalTables.length} 张表标记为无需迁移`);
      setIgnoreModalTables([]);
      loadCoverage();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '标记失败');
    } finally {
      setIgnoreSubmitting(false);
    }
  };

  const handleRestoreTables = async (tableNames: string[]) => {
    if (tableNames.length === 0) return;
    try {
      await api.updateIgnoredTables(project.id, {
        tables: tableNames,
        ignored: false,
      });
      message.success(
        tableNames.length === 1
          ? `已将 ${tableNames[0]} 恢复为待迁移表`
          : `已批量恢复 ${tableNames.length} 张表参与迁移`
      );
      loadCoverage();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '恢复失败');
    }
  };

  const getJobEditorHref = (jobId: string) => `/projects/${project.id}/jobs/${jobId}/editor`;

  const handleJobLinkClick = (e: React.MouseEvent, jobId: string) => {
    if (!e.metaKey && !e.ctrlKey && !e.shiftKey && e.button === 0) {
      e.preventDefault();
      navigate(getJobEditorHref(jobId));
    }
  };

  const tableStatusMap = useMemo(() => {
    const map = new Map<string, SourceTableCoverageItem['status']>();
    (report?.tables || []).forEach((t) => map.set(t.tableName, t.status));
    return map;
  }, [report]);

  const selectedUnmappedTables = useMemo(
    () => selectedTables.filter((t) => tableStatusMap.get(t) === 'UNMAPPED'),
    [selectedTables, tableStatusMap]
  );

  const selectedIgnoredTables = useMemo(
    () => selectedTables.filter((t) => tableStatusMap.get(t) === 'IGNORED'),
    [selectedTables, tableStatusMap]
  );

  const colDrawerJobs = useMemo(() => {
    const map = new Map<string, { jobId: string; jobName: string; enabled: boolean }>();
    if (colDrawerTable) {
      const tableItem = (report?.tables || []).find((t) => t.tableName === colDrawerTable);
      (tableItem?.jobs || []).forEach((j) => {
        if (!map.has(j.jobId)) {
          map.set(j.jobId, { jobId: j.jobId, jobName: j.jobName, enabled: j.enabled });
        }
      });
    }
    if (colDetail) {
      (colDetail.columns || []).forEach((c) => {
        (c.usages || []).forEach((u) => {
          if (!map.has(u.jobId)) {
            map.set(u.jobId, { jobId: u.jobId, jobName: u.jobName, enabled: u.jobEnabled });
          }
        });
      });
      (colDetail.targetGaps || []).forEach((g) => {
        if (!map.has(g.jobId)) {
          map.set(g.jobId, { jobId: g.jobId, jobName: g.jobName, enabled: true });
        }
      });
      (colDetail.missingTargets || []).forEach((mt) => {
        if (!map.has(mt.jobId)) {
          map.set(mt.jobId, { jobId: mt.jobId, jobName: mt.jobName, enabled: true });
        }
      });
    }
    return Array.from(map.values());
  }, [colDrawerTable, report, colDetail]);

  const handleCopyUnmappedColumns = async () => {
    if (!colDetail) return;
    const unmappedNames = (colDetail.columns || [])
      .filter((c) => c.status === 'UNMAPPED')
      .map((c) => c.columnName);
    if (unmappedNames.length === 0) {
      message.info('当前表没有未映射字段');
      return;
    }
    try {
      const text = unmappedNames.join(', ');
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(text);
      } else {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.focus();
        ta.select();
        const ok = document.execCommand('copy');
        document.body.removeChild(ta);
        if (!ok) throw new Error('copy failed');
      }
      message.success(`已复制 ${unmappedNames.length} 个未映射列名`);
    } catch {
      message.error('复制失败，请检查浏览器剪贴板权限');
    }
  };

  const deferredKeyword = useDeferredValue(keyword);
  const deferredColKeyword = useDeferredValue(colKeyword);

  const filteredTables = useMemo(() => {
    const list = report?.tables || [];
    const kw = deferredKeyword.trim().toLowerCase();
    return list.filter((it) => {
      if (statusFilter !== 'ALL' && it.status !== statusFilter) return false;
      if (onlyNonEmpty && !(it.estimatedRows && it.estimatedRows > 0)) return false;
      if (!kw) return true;
      const inJobs = (it.jobs || []).some(
        (j) =>
          j.jobName.toLowerCase().includes(kw) ||
          (j.targetTables || []).some((t) => t.toLowerCase().includes(kw))
      );
      return (
        it.tableName.toLowerCase().includes(kw) ||
        (it.comment || '').toLowerCase().includes(kw) ||
        (it.ignoreReason || '').toLowerCase().includes(kw) ||
        inJobs
      );
    });
  }, [report, statusFilter, onlyNonEmpty, deferredKeyword]);

  const filteredColumns = useMemo(() => {
    const cols = colDetail?.columns || [];
    const kw = deferredColKeyword.trim().toLowerCase();
    return cols.filter((c) => {
      if (colFilter !== 'ALL' && c.status !== colFilter) return false;
      if (!kw) return true;
      const inUsage = (c.usages || []).some(
        (u) =>
          u.targetTable.toLowerCase().includes(kw) ||
          u.targetCol.toLowerCase().includes(kw) ||
          u.jobName.toLowerCase().includes(kw)
      );
      return (
        c.columnName.toLowerCase().includes(kw) ||
        (c.comment || '').toLowerCase().includes(kw) ||
        inUsage
      );
    });
  }, [colDetail, colFilter, deferredColKeyword]);

  const renderTableStatus = (it: SourceTableCoverageItem) => {
    if (it.status === 'MAPPED') {
      return (
        <StatusPill tone="green" dot>
          已覆盖
        </StatusPill>
      );
    }
    if (it.status === 'DISABLED_ONLY') {
      return (
        <Tooltip title="该表仅被已停用的任务引用，实际批量执行时不会迁移">
          <span>
            <StatusPill tone="amber" dot>
              仅停用任务
            </StatusPill>
          </span>
        </Tooltip>
      );
    }
    if (it.status === 'IGNORED') {
      return (
        <Tooltip title={it.ignoreReason || '已标记为无需迁移'}>
          <span>
            <StatusPill tone="neutral">无需迁移</StatusPill>
          </span>
        </Tooltip>
      );
    }
    const nonEmpty = (it.estimatedRows ?? 0) > 0;
    return (
      <StatusPill tone={nonEmpty ? 'red' : 'amber'} dot>
        {nonEmpty ? '未映射(有数据)' : '未映射'}
      </StatusPill>
    );
  };

  return (
    <>
      <Drawer
        title={
          <Space size={8} wrap>
            <ClipboardCheck size={16} strokeWidth={1.8} />
            <span>迁库覆盖度盘点（防漏表 / 漏字段审计）</span>
            <StatusPill tone="neutral" mono>
              {project.sourceSchema} → {project.targetSchema}
            </StatusPill>
          </Space>
        }
        open={open}
        onClose={onClose}
        width="min(1140px, 94vw)"
        destroyOnHidden
        extra={
          <Space size={8}>
            <Button
              size="small"
              icon={<Download size={13} strokeWidth={1.8} />}
              loading={exportingCsv}
              onClick={handleExportCsv}
            >
              导出盘点 CSV
            </Button>
            <Tooltip title="绕过 3 分钟元数据缓存，从老库实时拉取最新表清单并重新盘点">
              <Button
                size="small"
                icon={<RefreshCw size={13} strokeWidth={1.8} />}
                loading={loading}
                onClick={() => loadCoverage(true)}
              >
                实时刷新
              </Button>
            </Tooltip>
          </Space>
        }
      >
        <div className="geist-kpi-grid is-compact">
          <KpiCard
            label="老库源表总数"
            value={report ? report.totalSourceTables.toLocaleString() : '-'}
            sub={
              report ? (
                <span>
                  有效覆盖率 <span className="mono">{report.effectiveCoveragePct}%</span> (不含已忽略表)
                </span>
              ) : (
                '正在扫描源库表清单...'
              )
            }
            dotTone="neutral"
          />
          <KpiCard
            label="已覆盖迁移"
            value={report ? report.mappedCount.toLocaleString() : '-'}
            sub={
              report ? (
                <span>
                  其中已成功执行过 <span className="mono">{report.executedSuccessCount.toLocaleString()}</span> 张 · 仅停用{' '}
                  <span className="mono">{report.disabledOnlyCount.toLocaleString()}</span> 张
                </span>
              ) : (
                '-'
              )
            }
            dotTone="green"
            valueTone="green"
          />
          <KpiCard
            label="未映射待处理"
            value={report ? report.unmappedCount.toLocaleString() : '-'}
            sub={
              report ? (
                <span>
                  其中非空业务表 (&gt;<span className="mono">0</span> 行){' '}
                  <span className="mono">{report.unmappedNonEmptyCount.toLocaleString()}</span> 张
                </span>
              ) : (
                '-'
              )
            }
            dotTone={report && report.unmappedNonEmptyCount > 0 ? 'red' : 'amber'}
            valueTone={report && report.unmappedNonEmptyCount > 0 ? 'red' : 'default'}
          />
          <KpiCard
            label="已标记无需迁移"
            value={report ? report.ignoredCount.toLocaleString() : '-'}
            sub="废弃/备份/临时表，不计入有效覆盖分母"
            dotTone="neutral"
          />
        </div>

        {report && report.missingSourceTables && report.missingSourceTables.length > 0 && (
          <Alert
            type="error"
            showIcon
            style={{ marginBottom: 12 }}
            message={`结构变动预警：发现 ${report.missingSourceTables.length} 张被迁移任务引用的老表在当前源库中已不存在（可能被删除或改名）`}
            description={
              <div style={{ display: 'flex', flexDirection: 'column', gap: 4, marginTop: 4 }}>
                {report.missingSourceTables.map((ms) => (
                  <div
                    key={ms.tableName}
                    style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', fontSize: 'var(--fs-xs)' }}
                  >
                    <StatusPill tone="red" mono>
                      {ms.tableName}
                    </StatusPill>
                    <span style={{ color: 'var(--text-muted)' }}>受影响任务：</span>
                    {ms.jobs.map((j) => (
                      <a
                        key={`${ms.tableName}-${j.jobId}`}
                        href={getJobEditorHref(j.jobId)}
                        style={{ color: 'var(--accent-blue-text)', fontWeight: 500 }}
                        onClick={(e) => handleJobLinkClick(e, j.jobId)}
                      >
                        [{j.jobName}
                        {!j.enabled ? ' · 已停用' : ''}]
                      </a>
                    ))}
                  </div>
                ))}
              </div>
            }
          />
        )}

        <div
          style={{
            display: 'flex',
            flexWrap: 'wrap',
            alignItems: 'center',
            gap: 10,
            marginBottom: 12,
          }}
        >
          <Segmented
            size="small"
            value={statusFilter}
            onChange={(v) => {
              setStatusFilter(String(v));
              setSelectedTables([]);
            }}
            options={[
              { value: 'ALL', label: `全部 (${report?.totalSourceTables ?? 0})` },
              { value: 'UNMAPPED', label: `未映射 (${report?.unmappedCount ?? 0})` },
              { value: 'MAPPED', label: `已覆盖 (${report?.mappedCount ?? 0})` },
              { value: 'DISABLED_ONLY', label: `仅停用 (${report?.disabledOnlyCount ?? 0})` },
              { value: 'IGNORED', label: `无需迁移 (${report?.ignoredCount ?? 0})` },
            ]}
          />
          <div style={{ flex: '1 1 220px', minWidth: 200 }}>
            <Input
              allowClear
              size="small"
              prefix={<Search size={13} color="var(--text-subtle)" />}
              placeholder="搜索源表名、中文注释、任务名或目标表名..."
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
            />
          </div>
          <Space size={10} wrap>
            <Tooltip title="依据源库目录统计信息估算行数过滤；若源库尚未收集统计信息，预估行数可能为空或偏小">
              <Space size={6}>
                <Switch
                  size="small"
                  checked={onlyNonEmpty}
                  onChange={(v) => {
                    setOnlyNonEmpty(v);
                    setSelectedTables([]);
                  }}
                />
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', whiteSpace: 'nowrap' }}>
                  仅看有数据表
                </span>
              </Space>
            </Tooltip>
            {selectedUnmappedTables.length > 0 && (
              <Button
                size="small"
                icon={<Ban size={12} strokeWidth={1.8} />}
                onClick={() => {
                  setIgnoreReason('历史备份/临时表，无需迁移');
                  setIgnoreModalTables(selectedUnmappedTables);
                }}
              >
                批量标记无需迁移 ({selectedUnmappedTables.length})
              </Button>
            )}
            {selectedIgnoredTables.length > 0 && (
              <Popconfirm
                title={`确认将选中的 ${selectedIgnoredTables.length} 张表批量恢复参与迁移？`}
                onConfirm={() => handleRestoreTables(selectedIgnoredTables)}
              >
                <Button size="small" icon={<RotateCcw size={12} strokeWidth={1.8} />}>
                  批量恢复参与迁移 ({selectedIgnoredTables.length})
                </Button>
              </Popconfirm>
            )}
          </Space>
        </div>

        <Table<SourceTableCoverageItem>
          size="small"
          rowKey="tableName"
          loading={loading}
          dataSource={filteredTables}
          scroll={{ x: 'max-content' }}
          pagination={{
            pageSize: 20,
            showSizeChanger: true,
            pageSizeOptions: [20, 50, 100],
            showTotal: (t) => `共 ${t.toLocaleString()} 张表`,
          }}
          rowSelection={{
            selectedRowKeys: selectedTables,
            preserveSelectedRowKeys: true,
            onChange: (keys) => setSelectedTables(keys.map(String)),
            getCheckboxProps: (r: SourceTableCoverageItem) => ({
              disabled: r.status !== 'UNMAPPED' && r.status !== 'IGNORED',
            }),
          }}
          columns={[
            {
              title: '老库源表',
              dataIndex: 'tableName',
              width: 220,
              ellipsis: true,
              render: (v: string, r: SourceTableCoverageItem) => (
                <div style={{ minWidth: 0 }}>
                  <div
                    className="mono"
                    style={{
                      fontWeight: 600,
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                    }}
                    title={v}
                  >
                    {v}
                  </div>
                  {r.comment && (
                    <div
                      style={{
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-muted)',
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                      }}
                      title={r.comment}
                    >
                      {r.comment}
                    </div>
                  )}
                </div>
              ),
            },
            {
              title: '预估行数',
              dataIndex: 'estimatedRows',
              width: 96,
              align: 'right',
              sorter: (a, b) => (a.estimatedRows ?? -1) - (b.estimatedRows ?? -1),
              render: (v?: number, r?: SourceTableCoverageItem) => (
                <span
                  className="mono"
                  style={{
                    fontWeight: r?.status === 'UNMAPPED' && (v ?? 0) > 0 ? 650 : 400,
                    color: r?.status === 'UNMAPPED' && (v ?? 0) > 0 ? 'var(--status-red-text)' : 'var(--text-secondary)',
                  }}
                >
                  {v !== undefined && v !== null ? v.toLocaleString() : '-'}
                </span>
              ),
            },
            {
              title: '覆盖状态',
              dataIndex: 'status',
              width: 126,
              render: (_: string, r: SourceTableCoverageItem) => renderTableStatus(r),
            },
            {
              title: '关联任务 / 目标表 / 最近执行',
              render: (_: unknown, r: SourceTableCoverageItem) => {
                if (r.status === 'IGNORED') {
                  return (
                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                      忽略说明：{r.ignoreReason || '无需迁移'}
                    </span>
                  );
                }
                if (!r.jobs || r.jobs.length === 0) {
                  return <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>尚未配置映射任务</span>;
                }
                return (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                    {r.jobs.map((j) => (
                      <div
                        key={`${j.jobId}-${j.sourceRole}`}
                        style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', fontSize: 'var(--fs-xs)' }}
                      >
                        <a
                          href={getJobEditorHref(j.jobId)}
                          style={{ fontWeight: 600, color: j.enabled ? 'var(--text-primary)' : 'var(--text-muted)' }}
                          onClick={(e) => handleJobLinkClick(e, j.jobId)}
                        >
                          {j.jobName}
                        </a>
                        <StatusPill tone="neutral">{j.sourceRole}</StatusPill>
                        {j.targetTables && j.targetTables.length > 0 && (
                          <>
                            <ArrowRight size={11} color="var(--text-subtle)" />
                            <span className="code-inline">{j.targetTables.join(', ')}</span>
                          </>
                        )}
                        {j.lastRunStatus && (
                          <StatusPill
                            tone={
                              j.lastRunStatus === 'SUCCESS'
                                ? 'green'
                                : j.lastRunStatus === 'FAILED'
                                  ? 'red'
                                  : 'amber'
                            }
                            mono
                          >
                            {j.lastRunStatus === 'SUCCESS' ? '已跑通' : j.lastRunStatus}
                            {typeof j.lastWriteRows === 'number' ? ` · ${j.lastWriteRows.toLocaleString()}行` : ''}
                          </StatusPill>
                        )}
                      </div>
                    ))}
                  </div>
                );
              },
            },
            {
              title: '操作',
              width: 196,
              fixed: 'right',
              align: 'right',
              render: (_: unknown, r: SourceTableCoverageItem) => {
                if (r.status === 'MAPPED' || r.status === 'DISABLED_ONLY') {
                  const uniqueJobs = Array.from(
                    new Map(r.jobs.map((j) => [j.jobId, j])).values()
                  );
                  return (
                    <Space size={4}>
                      <Button
                        size="small"
                        type="primary"
                        ghost
                        icon={<Columns3 size={12} strokeWidth={1.8} />}
                        onClick={() => openColumnAudit(r.tableName)}
                      >
                        字段覆盖
                      </Button>
                      {uniqueJobs.length === 1 && (
                        <Tooltip title={`打开映射编辑器：${uniqueJobs[0].jobName}`}>
                          <Button
                            size="small"
                            href={getJobEditorHref(uniqueJobs[0].jobId)}
                            icon={<ExternalLink size={12} strokeWidth={1.8} />}
                            onClick={(e) => handleJobLinkClick(e, uniqueJobs[0].jobId)}
                          />
                        </Tooltip>
                      )}
                      {uniqueJobs.length > 1 && (
                        <Dropdown
                          trigger={['click']}
                          menu={{
                            items: uniqueJobs.map((j) => ({
                              key: j.jobId,
                              label: (
                                <a
                                  href={getJobEditorHref(j.jobId)}
                                  onClick={(e) => handleJobLinkClick(e, j.jobId)}
                                  style={{ color: 'inherit' }}
                                >
                                  {j.jobName}
                                  {!j.enabled ? ' (已停用)' : ''}
                                </a>
                              ),
                            })),
                          }}
                        >
                          <Tooltip title={`共关联 ${uniqueJobs.length} 个任务，点击选择打开`}>
                            <Button size="small" icon={<ExternalLink size={12} strokeWidth={1.8} />}>
                              <ChevronDown size={11} strokeWidth={2} />
                            </Button>
                          </Tooltip>
                        </Dropdown>
                      )}
                    </Space>
                  );
                }
                if (r.status === 'IGNORED') {
                  return (
                    <Popconfirm
                      title={`确认将「${r.tableName}」恢复为待迁移表？`}
                      onConfirm={() => handleRestoreTables([r.tableName])}
                    >
                      <Button
                        size="small"
                        icon={<RotateCcw size={12} strokeWidth={1.8} />}
                      >
                        恢复待迁
                      </Button>
                    </Popconfirm>
                  );
                }
                return (
                  <Space size={4}>
                    {onCreateJobForTable && (
                      <Button
                        size="small"
                        type="primary"
                        icon={<Plus size={12} strokeWidth={2} />}
                        onClick={() => {
                          onClose();
                          onCreateJobForTable(r.tableName, r.comment);
                        }}
                      >
                        去建任务
                      </Button>
                    )}
                    <Button
                      size="small"
                      onClick={() => {
                        setIgnoreReason('历史备份/临时表，无需迁移');
                        setIgnoreModalTables([r.tableName]);
                      }}
                    >
                      无需迁移
                    </Button>
                  </Space>
                );
              },
            },
          ]}
        />
      </Drawer>

      {/* Column-level lineage & coverage drill-down drawer */}
      <Drawer
        title={
          <Space size={8} wrap>
            <Columns3 size={16} strokeWidth={1.8} />
            <span>字段级迁移覆盖分析</span>
            {colDrawerTable && (
              <StatusPill tone="blue" mono>
                {colDrawerTable}
              </StatusPill>
            )}
          </Space>
        }
        open={!!colDrawerTable}
        onClose={() => {
          colReqSeqRef.current++;
          setColDrawerTable(null);
        }}
        width="min(940px, 94vw)"
        destroyOnHidden
        extra={
          colDrawerTable && (
            <Space size={8} wrap>
              {colDrawerJobs.length === 1 && (
                <Button
                  size="small"
                  type="primary"
                  href={getJobEditorHref(colDrawerJobs[0].jobId)}
                  icon={<ExternalLink size={12} strokeWidth={1.8} />}
                  onClick={(e) => handleJobLinkClick(e, colDrawerJobs[0].jobId)}
                >
                  打开编辑器补配
                </Button>
              )}
              {colDrawerJobs.length > 1 && (
                <Dropdown
                  trigger={['click']}
                  menu={{
                    items: colDrawerJobs.map((j) => ({
                      key: j.jobId,
                      label: (
                        <a
                          href={getJobEditorHref(j.jobId)}
                          onClick={(e) => handleJobLinkClick(e, j.jobId)}
                          style={{ color: 'inherit' }}
                        >
                          {j.jobName}
                          {!j.enabled ? ' (已停用)' : ''}
                        </a>
                      ),
                    })),
                  }}
                >
                  <Button
                    size="small"
                    type="primary"
                    icon={<ExternalLink size={12} strokeWidth={1.8} />}
                  >
                    打开编辑器补配 <ChevronDown size={12} strokeWidth={2} />
                  </Button>
                </Dropdown>
              )}
              <Tooltip title="绕过 3 分钟元数据缓存，从源库与目标库实时拉取最新字段结构并重新分析">
                <Button
                  size="small"
                  icon={<RefreshCw size={13} strokeWidth={1.8} />}
                  loading={colLoading}
                  onClick={() => openColumnAudit(colDrawerTable, true)}
                >
                  实时重新分析
                </Button>
              </Tooltip>
            </Space>
          )
        }
      >
        {colLoading ? (
          <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 10, padding: 64 }}>
            <Spin />
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              正在分析源表字段血缘与目标表必填列缺口...
            </span>
          </div>
        ) : !colDetail ? (
          <Empty description="暂无字段分析数据" />
        ) : (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                padding: '10px 12px',
                borderRadius: 8,
                background: 'var(--bg-canvas)',
                border: '1px solid var(--border-default)',
                flexWrap: 'wrap',
                gap: 8,
              }}
            >
              <Space size={8} wrap>
                <StatusPill tone="neutral" mono>
                  源表共 {colDetail.totalColumns} 列
                </StatusPill>
                <StatusPill tone="green" mono>
                  已迁移 {colDetail.mappedColumns} 列 ({colDetail.coveragePct}%)
                </StatusPill>
                {colDetail.conditionOnlyColumns > 0 && (
                  <StatusPill tone="amber" mono>
                    仅条件引用 {colDetail.conditionOnlyColumns} 列
                  </StatusPill>
                )}
                {(colDetail.disabledOnlyColumns ?? 0) > 0 && (
                  <StatusPill tone="amber" mono>
                    仅停用任务 {colDetail.disabledOnlyColumns} 列
                  </StatusPill>
                )}
                <StatusPill tone={colDetail.unmappedColumns > 0 ? 'red' : 'neutral'} mono>
                  未迁移 {colDetail.unmappedColumns} 列
                </StatusPill>
              </Space>
              <Space size={8} wrap>
                {colDetail.sourceComment && (
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    表注释：{colDetail.sourceComment}
                  </span>
                )}
                {colDetail.unmappedColumns > 0 && (
                  <Button
                    size="small"
                    icon={<Copy size={12} strokeWidth={1.8} />}
                    onClick={handleCopyUnmappedColumns}
                  >
                    复制未映射列名
                  </Button>
                )}
              </Space>
            </div>

            {colDetail.unmappedPkOrNotNullCount > 0 && (
              <Alert
                type="warning"
                showIcon
                icon={<AlertTriangle size={15} strokeWidth={2} />}
                message={`注意：源表存在 ${colDetail.unmappedPkOrNotNullCount} 个主键或 NOT NULL 字段尚未映射落库，请确认是否为新库废弃字段。`}
              />
            )}

            {colDetail.missingTargets && colDetail.missingTargets.length > 0 && (
              <Alert
                type="error"
                showIcon
                message={`目标库结构异常：发现 ${colDetail.missingTargets.length} 张关联目标表在目标库中不存在或无法读取`}
                description={
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 4, marginTop: 4 }}>
                    {colDetail.missingTargets.map((mt, idx) => (
                      <div
                        key={`${mt.jobId}-${mt.targetTable}-${idx}`}
                        style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', fontSize: 'var(--fs-xs)' }}
                      >
                        <StatusPill tone="red" mono>
                          {mt.targetTable}
                        </StatusPill>
                        <span style={{ color: 'var(--text-muted)' }}>{mt.reason}</span>
                        <a
                          href={getJobEditorHref(mt.jobId)}
                          style={{ color: 'var(--accent-blue-text)', fontWeight: 500 }}
                          onClick={(e) => handleJobLinkClick(e, mt.jobId)}
                        >
                          [{mt.jobName}]
                        </a>
                      </div>
                    ))}
                  </div>
                }
              />
            )}

            {colDetail.missingSourceColumns && colDetail.missingSourceColumns.length > 0 && (
              <Alert
                type="error"
                showIcon
                message={`老库字段变动预警：发现 ${colDetail.missingSourceColumns.length} 个被任务引用的源列在当前老表中已不存在`}
                description={
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 4 }}>
                    {colDetail.missingSourceColumns.map((mc, idx) => (
                      <Tooltip
                        key={`${mc.jobId}-${mc.columnName}-${idx}`}
                        title={`任务：${mc.jobName} · 目标映射：${mc.targetTable}.${mc.targetCol}（点击前往编辑器修正）`}
                      >
                        <a
                          href={getJobEditorHref(mc.jobId)}
                          onClick={(e) => handleJobLinkClick(e, mc.jobId)}
                        >
                          <StatusPill tone="red" mono>
                            {mc.columnName} → {mc.targetTable}.{mc.targetCol}
                          </StatusPill>
                        </a>
                      </Tooltip>
                    ))}
                  </div>
                }
              />
            )}

            {colDetail.targetGaps && colDetail.targetGaps.length > 0 && (
              <Alert
                type="error"
                showIcon
                message={`目标表反向核查发现 ${colDetail.targetGaps.length} 个必填列（NOT NULL 且无默认值）未配置映射`}
                description={
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 4 }}>
                    {colDetail.targetGaps.map((g, idx) => (
                      <Tooltip
                        key={`${g.jobId}-${g.targetTable}-${g.columnName}-${idx}`}
                        title={`任务：${g.jobName} · 类型：${g.nativeType || '-'}${g.comment ? ` · ${g.comment}` : ''}（点击前往编辑器补配）`}
                      >
                        <a
                          href={getJobEditorHref(g.jobId)}
                          onClick={(e) => handleJobLinkClick(e, g.jobId)}
                        >
                          <StatusPill tone="red" mono>
                            {g.targetTable}.{g.columnName}
                            {g.primaryKey ? ' [PK]' : ''}
                          </StatusPill>
                        </a>
                      </Tooltip>
                    ))}
                  </div>
                }
              />
            )}

            <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', gap: 10 }}>
              <Segmented
                size="small"
                value={colFilter}
                onChange={(v) =>
                  setColFilter(v as 'ALL' | 'UNMAPPED' | 'MAPPED' | 'CONDITION_ONLY' | 'DISABLED_ONLY')
                }
                options={[
                  { value: 'ALL', label: `全部 (${colDetail.totalColumns})` },
                  { value: 'UNMAPPED', label: `未迁移 (${colDetail.unmappedColumns})` },
                  { value: 'MAPPED', label: `已迁移 (${colDetail.mappedColumns})` },
                  { value: 'CONDITION_ONLY', label: `仅条件 (${colDetail.conditionOnlyColumns})` },
                  ...((colDetail.disabledOnlyColumns ?? 0) > 0
                    ? [{ value: 'DISABLED_ONLY', label: `仅停用 (${colDetail.disabledOnlyColumns})` }]
                    : []),
                ]}
              />
              <div style={{ flex: '1 1 220px', minWidth: 200 }}>
                <Input
                  allowClear
                  size="small"
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  placeholder="搜索源列名、注释、目标表或目标列名..."
                  value={colKeyword}
                  onChange={(e) => setColKeyword(e.target.value)}
                />
              </div>
            </div>

            <Table<SourceColumnCoverageItem>
              size="small"
              rowKey="columnName"
              dataSource={filteredColumns}
              pagination={{
                pageSize: 50,
                showSizeChanger: true,
                pageSizeOptions: [20, 50, 100],
                showTotal: (t) => `共 ${t.toLocaleString()} 列`,
              }}
              scroll={{ x: 'max-content' }}
              columns={[
                {
                  title: '源表字段',
                  dataIndex: 'columnName',
                  width: 210,
                  render: (v: string, r: SourceColumnCoverageItem) => (
                    <div style={{ minWidth: 0 }}>
                      <Space size={4} wrap>
                        <span className="code-inline" style={{ fontWeight: 600 }}>
                          {v}
                        </span>
                        {r.primaryKey && (
                          <StatusPill tone="amber" mono>
                            PK
                          </StatusPill>
                        )}
                        {!r.primaryKey && !r.nullable && (
                          <StatusPill tone="neutral" mono>
                            NOT NULL
                          </StatusPill>
                        )}
                      </Space>
                      {r.comment && (
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                          {r.comment}
                        </div>
                      )}
                    </div>
                  ),
                },
                {
                  title: '源类型',
                  dataIndex: 'nativeType',
                  width: 118,
                  render: (v?: string, r?: SourceColumnCoverageItem) => (
                    <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                      {v || r?.canonicalType || '-'}
                    </span>
                  ),
                },
                {
                  title: '状态',
                  dataIndex: 'status',
                  width: 104,
                  render: (st: string) =>
                    st === 'MAPPED' ? (
                      <StatusPill tone="green" dot>
                        已迁移
                      </StatusPill>
                    ) : st === 'CONDITION_ONLY' ? (
                      <StatusPill tone="amber" dot>
                        仅条件
                      </StatusPill>
                    ) : st === 'DISABLED_ONLY' ? (
                      <StatusPill tone="amber" dot>
                        仅停用
                      </StatusPill>
                    ) : (
                      <StatusPill tone="red" dot>
                        未迁移
                      </StatusPill>
                    ),
                },
                {
                  title: '目标流向与转换方式',
                  render: (_: unknown, r: SourceColumnCoverageItem) => {
                    if (!r.usages || r.usages.length === 0) {
                      return (
                        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
                          未被任何字段映射、表达式或条件引用
                        </span>
                      );
                    }
                    return (
                      <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                        {r.usages.map((u, idx) => {
                          const badge = USAGE_BADGE[u.usageType] || { label: u.usageType, tone: 'neutral' as PillTone };
                          return (
                            <div
                              key={`${u.jobId}-${u.targetTable}-${u.targetCol}-${idx}`}
                              style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', fontSize: 'var(--fs-xs)' }}
                            >
                              <StatusPill tone={badge.tone}>{badge.label}</StatusPill>
                              {u.targetTable !== '-' && (
                                <span className="code-inline">
                                  {u.targetTable}
                                  {u.targetCol && u.targetCol !== '-' ? `.${u.targetCol}` : ''}
                                </span>
                              )}
                              <span style={{ color: 'var(--text-muted)' }}>{u.detail}</span>
                              <a
                                href={getJobEditorHref(u.jobId)}
                                style={{
                                  color: u.jobEnabled ? 'var(--accent-blue-text)' : 'var(--text-muted)',
                                  fontWeight: 500,
                                }}
                                onClick={(e) => handleJobLinkClick(e, u.jobId)}
                              >
                                [{u.jobName}
                                {!u.jobEnabled ? ' · 已停用' : ''}]
                              </a>
                            </div>
                          );
                        })}
                      </div>
                    );
                  },
                },
              ]}
            />
          </Space>
        )}
      </Drawer>

      {/* Mark table(s) as ignored modal */}
      <Modal
        title={
          <span>
            标记为无需迁移（共 <span className="mono">{ignoreModalTables.length}</span> 张表）
          </span>
        }
        open={ignoreModalTables.length > 0}
        onCancel={() => setIgnoreModalTables([])}
        onOk={handleConfirmIgnore}
        confirmLoading={ignoreSubmitting}
        okText="确认标记"
        centered
        destroyOnHidden
        width="min(520px, 94vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 190px)', overflowY: 'auto', paddingRight: 4 } }}
      >
        <div className="form-section-group" style={{ marginBottom: 0 }}>
          <div className="form-section-title">待标记源表与原因留痕</div>
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
              已选源表（共 <strong className="mono">{ignoreModalTables.length}</strong> 张）：
              <div
                className="mono"
                style={{
                  marginTop: 6,
                  maxHeight: 96,
                  overflowY: 'auto',
                  padding: '6px 8px',
                  borderRadius: 6,
                  background: 'var(--bg-surface)',
                  border: '1px solid var(--border-default)',
                  color: 'var(--text-primary)',
                  fontWeight: 500,
                  lineHeight: 1.5,
                  wordBreak: 'break-word',
                }}
              >
                {ignoreModalTables.slice(0, 6).join(', ')}
                {ignoreModalTables.length > 6 ? (
                  <Tooltip title={ignoreModalTables.join(', ')}>
                    <span style={{ color: 'var(--text-muted)', marginLeft: 4 }}>
                      等共 <span className="mono">{ignoreModalTables.length}</span> 张表（悬停查看完整列表）
                    </span>
                  </Tooltip>
                ) : null}
              </div>
            </div>
            <div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                快捷原因模板
              </div>
              <Space size={6} wrap style={{ marginBottom: 8 }}>
                {IGNORE_REASON_PRESETS.map((preset) => {
                  const active = ignoreReason.trim() === preset;
                  return (
                    <button
                      key={preset}
                      type="button"
                      onClick={() => setIgnoreReason(preset)}
                      style={{
                        padding: 0,
                        border: 'none',
                        background: 'transparent',
                        cursor: 'pointer',
                      }}
                    >
                      <StatusPill tone={active ? 'blue' : 'neutral'}>{preset}</StatusPill>
                    </button>
                  );
                })}
              </Space>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                无需迁移原因（便于后续团队交接与验收留痕）
              </div>
              <Input
                value={ignoreReason}
                onChange={(e) => setIgnoreReason(e.target.value)}
                placeholder="如：历史备份表 / 中间临时表 / 新系统已废弃该模块"
                onPressEnter={handleConfirmIgnore}
              />
            </div>
          </Space>
        </div>
      </Modal>
    </>
  );
}
