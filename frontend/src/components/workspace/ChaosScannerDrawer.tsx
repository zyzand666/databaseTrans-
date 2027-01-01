import React, { useEffect, useMemo, useRef, useState } from 'react';
import '../../styles/workspace-overlays.css';
import {
  Alert,
  Button,
  Drawer,
  Empty,
  Input,
  Modal,
  Popconfirm,
  Segmented,
  Select,
  Space,
  Spin,
  Table,
  Tooltip,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  AlertTriangle,
  ArrowRight,
  CheckCircle2,
  Clock,
  Code2,
  Copy,
  Database,
  Download,
  Radar,
  RefreshCw,
  Search,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Wrench,
  Zap,
} from 'lucide-react';
import {
  chaosScanApi,
  type ChaosQuickFixAction,
  type ChaosRiskItem,
  type ChaosRiskType,
  type ChaosScanMode,
  type ChaosScanReport,
  type QuickFixItem,
  type WidenDdlItemReq,
  type WidenDdlReport,
} from '../../api/chaosScanApi';
import { KpiCard, StatusPill, type PillTone } from '../ui/GeistUI';

export interface ChaosScannerDrawerProps {
  open: boolean;
  projectId: string;
  initialReport?: ChaosScanReport | null;
  onReportUpdated?: (report: ChaosScanReport) => void;
  onClose: () => void;
  onFixesApplied?: () => void;
}

const RISK_META: Record<ChaosRiskType, { label: string; shortLabel: string; tone: PillTone }> = {
  BYTE_LENGTH_OVERFLOW: { label: '字节语义超长', shortLabel: '字节超长', tone: 'red' },
  CHAR_LENGTH_OVERFLOW: { label: '字符数超长', shortLabel: '字符超长', tone: 'red' },
  NUL_BYTE_DETECTED: { label: 'NUL 空字符', shortLabel: 'NUL 字符', tone: 'red' },
  NOT_NULL_VIOLATION: { label: '非空列含 NULL', shortLabel: '非空违规', tone: 'red' },
  NUMERIC_PRECISION_OVERFLOW: { label: '数值精度溢出', shortLabel: '数值溢出', tone: 'red' },
  TRAILING_SPACE_RISK: { label: '首尾空格风险', shortLabel: '首尾空格', tone: 'amber' },
};

const ACTION_LABEL: Record<ChaosQuickFixAction, string> = {
  ADD_STRIP_NUL: '追加 STRIP_NUL',
  ADD_TRIM: '追加 TRIM',
  SET_TRUNCATE: '设为自动截断',
  ADD_NULL_DEFAULT: '追加空值兜底',
};

const SAMPLE_LIMIT_OPTIONS = [
  { label: '1,000 行/表', value: 1000 },
  { label: '5,000 行/表', value: 5000 },
  { label: '20,000 行/表', value: 20000 },
  { label: '50,000 行/表', value: 50000 },
];

export function ChaosScannerDrawer({
  open,
  projectId,
  initialReport,
  onReportUpdated,
  onClose,
  onFixesApplied,
}: ChaosScannerDrawerProps) {
  const [scanMode, setScanMode] = useState<ChaosScanMode>('FAST_SAMPLE');
  const [sampleLimit, setSampleLimit] = useState<number>(5000);
  const [scanning, setScanning] = useState(false);
  const [report, setReport] = useState<ChaosScanReport | null>(null);

  const [riskTypeFilter, setRiskTypeFilter] = useState<string>('ALL');
  const [keyword, setKeyword] = useState('');
  const [selectedRiskIds, setSelectedRiskIds] = useState<string[]>([]);

  const [applyingFix, setApplyingFix] = useState(false);
  const [generatingDdl, setGeneratingDdl] = useState(false);
  const [ddlReport, setDdlReport] = useState<WidenDdlReport | null>(null);
  const [ddlModalOpen, setDdlModalOpen] = useState(false);
  const [showWarnings, setShowWarnings] = useState(false);

  const scanSeqRef = useRef(0);
  const lastProjectIdRef = useRef<string | null>(null);

  const executeScan = async (targetMode: ChaosScanMode = scanMode, targetLimit: number = sampleLimit) => {
    if (!projectId) return;
    const seq = ++scanSeqRef.current;
    setScanning(true);
    try {
      const res = await chaosScanApi.runChaosScan(projectId, {
        mode: targetMode,
        sampleLimit: targetMode === 'FAST_SAMPLE' ? targetLimit : undefined,
      });
      if (seq !== scanSeqRef.current) return;
      setReport(res);
      onReportUpdated?.(res);
      setSelectedRiskIds([]);
      if (res.totalRisks === 0) {
        message.success(`全库预体检通过：扫描 ${res.scannedTables} 表 / ${res.scannedColumns} 列，未发现长尾雷区`);
      }
    } catch (e: unknown) {
      if (seq !== scanSeqRef.current) return;
      message.error(e instanceof Error ? e.message : '全库长尾雷区预体检执行失败');
    } finally {
      if (seq === scanSeqRef.current) {
        setScanning(false);
      }
    }
  };

  useEffect(() => {
    if (lastProjectIdRef.current !== projectId) {
      lastProjectIdRef.current = projectId;
      setReport(null);
      setDdlReport(null);
      setDdlModalOpen(false);
      setRiskTypeFilter('ALL');
      setKeyword('');
      setSelectedRiskIds([]);
      setShowWarnings(false);
    }
    if (open && projectId) {
      if (initialReport && initialReport.projectId === projectId) {
        setReport(initialReport);
        setScanMode(initialReport.scanMode);
        setSampleLimit(initialReport.sampleLimit || 5000);
        setSelectedRiskIds([]);
      } else {
        executeScan('FAST_SAMPLE', sampleLimit);
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, projectId]);

  const filteredRisks = useMemo(() => {
    const all = report?.risks || [];
    const kw = keyword.trim().toLowerCase();
    return all.filter((item) => {
      if (riskTypeFilter !== 'ALL' && item.riskType !== riskTypeFilter) {
        return false;
      }
      if (kw) {
        const hay = `${item.jobName} ${item.sourceTable} ${item.sourceColumn} ${item.targetTable} ${item.targetColumn} ${item.message}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [report, riskTypeFilter, keyword]);

  const selectedItems = useMemo(() => {
    if (!report || selectedRiskIds.length === 0) return [];
    const idSet = new Set(selectedRiskIds);
    return report.risks.filter((r) => idSet.has(r.riskId));
  }, [report, selectedRiskIds]);

  const selectedFixableItems = useMemo(
    () => selectedItems.filter((r) => Boolean(r.suggestedAction)),
    [selectedItems]
  );

  const selectedWidenableItems = useMemo(
    () => selectedItems.filter((r) => r.canWidenDdl),
    [selectedItems]
  );

  const totalFixableCount = useMemo(
    () => (report?.risks || []).filter((r) => Boolean(r.suggestedAction)).length,
    [report]
  );

  const totalWidenableCount = useMemo(
    () => (report?.risks || []).filter((r) => r.canWidenDdl).length,
    [report]
  );

  const handleApplyFixes = async (items: ChaosRiskItem[]) => {
    const fixes: QuickFixItem[] = items
      .filter((it): it is ChaosRiskItem & { suggestedAction: ChaosQuickFixAction } => Boolean(it.suggestedAction))
      .map((it) => ({
        jobId: it.jobId,
        targetTable: it.targetTable,
        targetColumn: it.targetColumn,
        action: it.suggestedAction,
      }));
    if (fixes.length === 0) {
      message.warning('所选风险项中不包含可通过映射规则自动加固的条目（数值溢出请使用扩容 DDL）');
      return;
    }
    setApplyingFix(true);
    try {
      const res = await chaosScanApi.applyFixes(projectId, { fixes });
      if (res.appliedFixes > 0) {
        message.success(
          `已自动加固 ${res.updatedJobs} 个映射任务（生效 ${res.appliedFixes} 条清洗策略，已自动保存可回滚版本快照）`
        );
        // Refresh chaos scan in the user's current scanMode first and sync back via onReportUpdated,
        // while notifying parent to refresh structure precheck only (avoids concurrent FAST_SAMPLE overwrite).
        onFixesApplied?.();
        await executeScan(scanMode, sampleLimit);
      } else {
        message.info('所选字段均已配置对应加固策略，无需重复修改');
      }
      if (res.errors && res.errors.length > 0) {
        message.warning(`部分任务加固提示：${res.errors[0]}`);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量加固映射规则失败');
    } finally {
      setApplyingFix(false);
    }
  };

  const handleGenerateDdl = async (items: ChaosRiskItem[]) => {
    const widenItems: WidenDdlItemReq[] = items
      .filter((it) => it.canWidenDdl)
      .map((it) => ({
        targetSchema: it.targetSchema,
        targetTable: it.targetTable,
        targetColumn: it.targetColumn,
        recommendedLength: it.recommendedLength,
        measuredLength: it.measuredLength,
        recommendedPrecision: it.recommendedPrecision,
        recommendedScale: it.recommendedScale,
        canonicalType: it.canonicalType,
        charUsed: it.charUsed,
      }));
    if (widenItems.length === 0) {
      message.warning('所选风险项中没有需要扩容目标表结构的条目');
      return;
    }
    setGeneratingDdl(true);
    try {
      const res = await chaosScanApi.generateWidenDdl(projectId, { items: widenItems });
      setDdlReport(res);
      setDdlModalOpen(true);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '生成目标库扩容 DDL 失败');
    } finally {
      setGeneratingDdl(false);
    }
  };

  const handleCopySql = async () => {
    if (!ddlReport?.combinedSql) return;
    try {
      await navigator.clipboard.writeText(ddlReport.combinedSql);
      message.success('已复制目标库扩容 DDL 脚本到剪贴板');
    } catch {
      message.error('复制失败，请手动选中脚本复制');
    }
  };

  const handleDownloadSql = () => {
    if (!ddlReport?.combinedSql) return;
    const blob = new Blob([ddlReport.combinedSql], { type: 'text/sql;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `chaos_widen_ddl_${projectId}_${(ddlReport.targetDialect || 'target').toLowerCase()}.sql`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(url);
  };

  const handleSelectPreset = (kind: 'FIXABLE' | 'WIDENABLE') => {
    if (!report) return;
    const ids = report.risks
      .filter((r) => (kind === 'FIXABLE' ? Boolean(r.suggestedAction) : r.canWidenDdl))
      .map((r) => r.riskId);
    setSelectedRiskIds(ids);
  };

  const columns: ColumnsType<ChaosRiskItem> = [
    {
      title: '级别 / 雷区类型',
      dataIndex: 'riskType',
      width: 175,
      render: (_val, row) => {
        const meta = RISK_META[row.riskType] || { label: row.riskType, shortLabel: row.riskType, tone: 'neutral' as PillTone };
        return (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <div>
              <StatusPill tone={row.severity === 'HIGH' ? 'red' : 'amber'} dot>
                {row.severity === 'HIGH' ? '高危' : '中危'}
              </StatusPill>
            </div>
            <div>
              <StatusPill tone={meta.tone}>{meta.label}</StatusPill>
            </div>
          </div>
        );
      },
    },
    {
      title: '映射链路（源表.列 → 目标表.列）',
      key: 'lineage',
      width: 300,
      render: (_val, row) => (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 500 }}>
            {row.jobName}
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
            <span className="code-inline">
              {row.sourceTable}.{row.sourceColumn}
            </span>
            <ArrowRight size={12} style={{ color: 'var(--text-subtle)', flexShrink: 0 }} />
            <span className="code-inline" style={{ fontWeight: 600 }}>
              {row.targetTable}.{row.targetColumn}
            </span>
          </div>
        </div>
      ),
    },
    {
      title: '实测极值 vs 目标容量',
      key: 'extremes',
      width: 220,
      render: (_val, row) => (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
          <div className="mono" style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: row.severity === 'HIGH' ? 'var(--status-red-text)' : 'var(--status-amber-text)' }}>
            实测: {row.measuredValue}
          </div>
          <div className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
            目标: {row.targetLimit}
          </div>
          {row.recommendedLength != null && row.canWidenDdl && (
            <div className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--accent-blue-text)' }}>
              建议扩容: {row.canonicalType === 'DECIMAL' && row.recommendedPrecision
                ? `DECIMAL(${row.recommendedPrecision},${row.recommendedScale ?? 0})`
                : `${row.recommendedLength}`}
            </div>
          )}
        </div>
      ),
    },
    {
      title: '诊断说明',
      dataIndex: 'message',
      ellipsis: false,
      render: (msg: string) => (
        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.5 }}>
          {msg}
        </span>
      ),
    },
    {
      title: '一键处置',
      key: 'actions',
      width: 190,
      fixed: 'right',
      render: (_val, row) => (
        <Space size={6} wrap>
          {row.suggestedAction && (
            <Tooltip title={`为当前映射列${ACTION_LABEL[row.suggestedAction]}（自动生成可回滚版本快照）`}>
              <Button
                size="small"
                icon={<Wrench size={12} />}
                loading={applyingFix}
                onClick={() => handleApplyFixes([row])}
              >
                {ACTION_LABEL[row.suggestedAction]}
              </Button>
            </Tooltip>
          )}
          {row.canWidenDdl && (
            <Tooltip title="生成目标库方言可执行的 ALTER TABLE 精准扩容脚本">
              <Button
                size="small"
                className="geist-btn-blue"
                icon={<Code2 size={12} />}
                loading={generatingDdl}
                onClick={() => handleGenerateDdl([row])}
              >
                扩容 DDL
              </Button>
            </Tooltip>
          )}
        </Space>
      ),
    },
  ];

  const riskFilterOptions = useMemo(() => {
    const counts = report?.riskTypeCounts || {};
    const total = report?.totalRisks || 0;
    const opts: Array<{ key: string; label: string; count: number; tone: PillTone }> = [
      { key: 'ALL', label: '全部雷区', count: total, tone: 'neutral' },
    ];
    (Object.keys(RISK_META) as ChaosRiskType[]).forEach((rt) => {
      const cnt = counts[rt] || 0;
      if (cnt > 0) {
        opts.push({
          key: rt,
          label: RISK_META[rt].shortLabel,
          count: cnt,
          tone: RISK_META[rt].tone,
        });
      }
    });
    return opts;
  }, [report]);

  return (
    <>
      <Drawer
        open={open}
        onClose={onClose}
        width="min(1240px, 94vw)"
        destroyOnHidden
        styles={{
          header: {
            borderBottom: '1px solid var(--border-default)',
            background: 'var(--bg-surface)',
            padding: '14px 20px',
          },
          body: {
            background: 'var(--bg-canvas)',
            padding: '18px 20px 24px',
          },
        }}
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <span className="wo-drawer-icon">
              <Radar size={16} strokeWidth={2} />
            </span>
            <div style={{ minWidth: 0 }}>
              <div style={{ fontSize: 'var(--fs-md)', fontWeight: 650, color: 'var(--text-primary)', lineHeight: 1.25 }}>
                全库长尾雷区极值预体检
              </div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 400, marginTop: 2 }}>
                全表快速扫描，迁移前提前拦截中文超长、空字符、非空列为空、首尾空格与数值溢出等风险
              </div>
            </div>
          </div>
        }
        extra={
          <Space size={8} wrap>
            <Segmented
              size="small"
              value={scanMode}
              disabled={scanning}
              onChange={(val) => {
                const nextMode = val as ChaosScanMode;
                setScanMode(nextMode);
                executeScan(nextMode, sampleLimit);
              }}
              options={[
                {
                  label: (
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                      <Zap size={13} />
                      极速采样体检 ({sampleLimit.toLocaleString()}行/表)
                    </span>
                  ),
                  value: 'FAST_SAMPLE',
                },
                {
                  label: (
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5 }}>
                      <Database size={13} />
                      全表极值深扫 (库内聚合)
                    </span>
                  ),
                  value: 'FULL_SCAN',
                },
              ]}
            />
            {scanMode === 'FAST_SAMPLE' && (
              <Select
                size="small"
                style={{ width: 132 }}
                value={sampleLimit}
                disabled={scanning}
                options={SAMPLE_LIMIT_OPTIONS}
                onChange={(val) => {
                  setSampleLimit(val);
                  executeScan('FAST_SAMPLE', val);
                }}
              />
            )}
            <Button
              type="primary"
              size="small"
              icon={<RefreshCw size={13} />}
              loading={scanning}
              onClick={() => executeScan(scanMode, sampleLimit)}
            >
              {report ? '重新体检' : '开始体检'}
            </Button>
          </Space>
        }
      >
        <Spin spinning={scanning} tip={scanMode === 'FULL_SCAN' ? '正在执行库内全表聚合极值扫描...' : '正在执行极速采样体检...'}>
          {/* 4-grid Geist KPI summary */}
          <div className="geist-kpi-grid is-compact">
            <KpiCard
              label="扫描表 / 映射列"
              value={
                report ? (
                  <>
                    <span className="mono">{report.scannedTables.toLocaleString()}</span>
                    <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 500, color: 'var(--text-muted)', marginLeft: 4 }}>
                      表 / <span className="mono">{report.scannedColumns.toLocaleString()}</span> 列
                    </span>
                  </>
                ) : (
                  '—'
                )
              }
              sub={
                report ? (
                  <span>
                    合并 SQL <span className="mono">{report.executedSqlBatches}</span> 次 · 扫描{' '}
                    <span className="mono">{report.scannedRows.toLocaleString()}</span> 行 ·{' '}
                    <span className="mono">{report.scannedJobs}</span> 个任务
                  </span>
                ) : (
                  '等待扫描'
                )
              }
              icon={<Database size={15} />}
            />
            <KpiCard
              label="高危雷区"
              value={report ? report.highRiskCount.toLocaleString() : '—'}
              valueTone={report ? (report.highRiskCount > 0 ? 'red' : 'green') : 'default'}
              sub={report ? (report.highRiskCount > 0 ? '直接导致落库报错或脏数据' : '无阻塞性高危风险') : '等待扫描'}
              icon={<ShieldAlert size={15} />}
            />
            <KpiCard
              label="中危提醒"
              value={report ? report.mediumRiskCount.toLocaleString() : '—'}
              valueTone={report && report.mediumRiskCount > 0 ? 'amber' : 'default'}
              sub={report ? (report.mediumRiskCount > 0 ? '首尾空格等潜在匹配/超长隐患' : '无中危提醒') : '等待扫描'}
              icon={<AlertTriangle size={15} />}
            />
            <KpiCard
              label="体检耗时"
              value={
                report ? (
                  <>
                    <span className="mono">{report.elapsedMs.toLocaleString()}</span>
                    <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 500, color: 'var(--text-muted)', marginLeft: 4 }}>
                      ms
                    </span>
                  </>
                ) : (
                  '—'
                )
              }
              sub={
                report ? (
                  <span>
                    <span className="mono">{report.sourceDbType}</span> → <span className="mono">{report.targetDbType}</span> ·{' '}
                    {report.scanMode === 'FULL_SCAN' ? (
                      '全表聚合'
                    ) : (
                      <>
                        Top <span className="mono">{report.sampleLimit.toLocaleString()}</span>
                      </>
                    )}
                  </span>
                ) : (
                  '单表多列合并聚合'
                )
              }
              icon={<Clock size={15} />}
            />
          </div>

          {/* Warnings banner if any single table degraded */}
          {report && report.warnings && report.warnings.length > 0 && (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 14, borderRadius: 'var(--radius-md)' }}
              message={
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12 }}>
                  <span>{report.warnings.length} 项局部降级或跳过提示（不影响其余表体检结果）</span>
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, height: 'auto' }}
                    onClick={() => setShowWarnings((prev) => !prev)}
                  >
                    {showWarnings ? '收起明细' : '查看明细'}
                  </Button>
                </div>
              }
              description={
                showWarnings ? (
                  <ul style={{ margin: '6px 0 0', paddingLeft: 18, fontSize: 'var(--fs-xs)' }}>
                    {report.warnings.map((w, idx) => (
                      <li key={idx}>
                        <span className="mono" style={{ fontWeight: 600 }}>{w.target}</span>：{w.message}
                      </li>
                    ))}
                  </ul>
                ) : undefined
              }
            />
          )}

          {/* Filter & Batch Action Toolbar */}
          <div
            className="geist-card"
            style={{
              padding: '12px 14px',
              marginBottom: 14,
              display: 'flex',
              flexDirection: 'column',
              gap: 10,
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 10, flexWrap: 'wrap' }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                {riskFilterOptions.map((opt) => {
                  const active = riskTypeFilter === opt.key;
                  return (
                    <button
                      key={opt.key}
                      type="button"
                      className="sem-filter-chip"
                      onClick={() => setRiskTypeFilter(opt.key)}
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 6,
                        padding: '4px 10px',
                        borderRadius: 999,
                        fontSize: 'var(--fs-xs)',
                        fontWeight: active ? 600 : 500,
                        cursor: 'pointer',
                        border: active ? '1px solid var(--brand-primary)' : '1px solid var(--border-default)',
                        background: active ? 'var(--brand-primary)' : 'var(--bg-surface)',
                        color: active ? '#ffffff' : 'var(--text-secondary)',
                        transition: 'all 0.15s ease',
                      }}
                    >
                      <span>{opt.label}</span>
                      <span
                        className="mono"
                        style={{
                          fontSize: 'var(--fs-2xs)',
                          opacity: active ? 0.9 : 0.75,
                        }}
                      >
                        {opt.count}
                      </span>
                    </button>
                  );
                })}
              </div>

              <Input
                allowClear
                size="small"
                style={{ width: 240 }}
                prefix={<Search size={13} style={{ color: 'var(--text-subtle)' }} />}
                placeholder="筛选任务、表名、列名..."
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
              />
            </div>

            {report && report.totalRisks > 0 && (
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 10,
                  flexWrap: 'wrap',
                  paddingTop: 10,
                  borderTop: '1px solid var(--border-muted)',
                }}
              >
                <Space size={8} wrap>
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    已勾选 <strong className="mono" style={{ color: 'var(--text-primary)' }}>{selectedRiskIds.length}</strong> /{' '}
                    <span className="mono">{report.totalRisks}</span> 项
                  </span>
                  {totalFixableCount > 0 && (
                    <Button size="small" onClick={() => handleSelectPreset('FIXABLE')}>
                      全选可规则加固 (<span className="mono">{totalFixableCount}</span>)
                    </Button>
                  )}
                  {totalWidenableCount > 0 && (
                    <Button size="small" onClick={() => handleSelectPreset('WIDENABLE')}>
                      全选需扩容列 (<span className="mono">{totalWidenableCount}</span>)
                    </Button>
                  )}
                  {selectedRiskIds.length > 0 && (
                    <Button size="small" type="text" onClick={() => setSelectedRiskIds([])}>
                      清空勾选
                    </Button>
                  )}
                </Space>

                <Space size={8} wrap>
                  <Button
                    size="small"
                    className="geist-btn-blue"
                    icon={<Code2 size={13} />}
                    loading={generatingDdl}
                    disabled={selectedWidenableItems.length === 0 && totalWidenableCount === 0}
                    onClick={() =>
                      handleGenerateDdl(
                        selectedWidenableItems.length > 0
                          ? selectedWidenableItems
                          : (report.risks || []).filter((r) => r.canWidenDdl)
                      )
                    }
                  >
                    一键生成目标库扩容 DDL
                    {selectedWidenableItems.length > 0 ? ` (${selectedWidenableItems.length})` : ''}
                  </Button>

                  <Popconfirm
                    title="确认一键加固映射清洗规则？"
                    description={`将为 ${selectedFixableItems.length > 0 ? selectedFixableItems.length : totalFixableCount} 处雷区自动追加清洗算子或截断策略，并自动留存可回滚版本快照。`}
                    okText="立即加固并复检"
                    cancelText="取消"
                    disabled={selectedFixableItems.length === 0 && totalFixableCount === 0}
                    onConfirm={() =>
                      handleApplyFixes(
                        selectedFixableItems.length > 0
                          ? selectedFixableItems
                          : (report.risks || []).filter((r) => Boolean(r.suggestedAction))
                      )
                    }
                  >
                    <Button
                      type="primary"
                      size="small"
                      icon={<Sparkles size={13} />}
                      loading={applyingFix}
                      disabled={selectedFixableItems.length === 0 && totalFixableCount === 0}
                    >
                      一键加固映射规则
                      {selectedFixableItems.length > 0 ? ` (${selectedFixableItems.length})` : ''}
                    </Button>
                  </Popconfirm>
                </Space>
              </div>
            )}
          </div>

          {/* Main Risk Table or Clean Pass Hero */}
          {report && report.totalRisks === 0 ? (
            <div className="geist-empty-hero">
              <div
                style={{
                  width: 44,
                  height: 44,
                  borderRadius: '50%',
                  background: 'var(--status-green-soft)',
                  border: '1px solid var(--status-green-border)',
                  color: 'var(--status-green-text)',
                  display: 'inline-flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  marginBottom: 12,
                }}
              >
                <ShieldCheck size={22} />
              </div>
              <div style={{ fontSize: 'var(--fs-md)', fontWeight: 650, color: 'var(--text-primary)' }}>
                全库长尾雷区预体检零告警通过
              </div>
              <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)', marginTop: 6 }}>
                已完成 <span className="mono">{report.scannedTables.toLocaleString()}</span> 张源表、
                <span className="mono">{report.scannedColumns.toLocaleString()}</span> 个映射列、
                <span className="mono">{report.scannedRows.toLocaleString()}</span> 行数据的极值核验，可安全启动正式迁移。
              </div>
              {report.scanMode === 'FAST_SAMPLE' && (
                <div style={{ marginTop: 14 }}>
                  <Button
                    size="small"
                    icon={<Database size={13} />}
                    onClick={() => {
                      setScanMode('FULL_SCAN');
                      executeScan('FULL_SCAN', sampleLimit);
                    }}
                  >
                    切换至全表极值深扫做最终确认
                  </Button>
                </div>
              )}
            </div>
          ) : (
            <div className="geist-card" style={{ overflow: 'hidden' }}>
              <Table<ChaosRiskItem>
                rowKey="riskId"
                size="small"
                dataSource={filteredRisks}
                columns={columns}
                scroll={{ x: 1080 }}
                pagination={{
                  pageSize: 15,
                  showSizeChanger: true,
                  showTotal: (total) => `共 ${total} 条雷区项`,
                }}
                rowSelection={{
                  selectedRowKeys: selectedRiskIds,
                  onChange: (keys) => setSelectedRiskIds(keys.map(String)),
                }}
                locale={{
                  emptyText: (
                    <Empty
                      image={Empty.PRESENTED_IMAGE_SIMPLE}
                      description={report ? '当前筛选条件下无匹配雷区' : '点击右上角「开始体检」执行全库长尾雷区扫描'}
                    />
                  ),
                }}
              />
            </div>
          )}
        </Spin>
      </Drawer>

      {/* Widen DDL Script Preview Modal */}
      <Modal
        open={ddlModalOpen}
        onCancel={() => setDdlModalOpen(false)}
        centered
        destroyOnHidden
        width="min(860px, 94vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 190px)', overflowY: 'auto', paddingRight: 4 } }}
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Code2 size={16} />
            <span>目标库精准扩容 DDL 脚本</span>
            {ddlReport && (
              <StatusPill tone="blue" mono>
                {ddlReport.targetDialect} · {ddlReport.statementCount} 条语句
              </StatusPill>
            )}
          </div>
        }
        footer={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 10 }}>
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', display: 'inline-flex', alignItems: 'center', gap: 5 }}>
              <CheckCircle2 size={13} style={{ color: 'var(--status-green)' }} />
              已自动按 1.25x 安全余量规整至标准长度档位，交由 DBA 执行后点击「重新体检」复核
            </span>
            <Space size={8}>
              <Button icon={<Download size={13} />} onClick={handleDownloadSql}>
                下载 .sql
              </Button>
              <Button type="primary" icon={<Copy size={13} />} onClick={handleCopySql}>
                一键复制脚本
              </Button>
            </Space>
          </div>
        }
      >
        {ddlReport && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            <div className="terminal-box" style={{ maxHeight: 420 }}>
              {ddlReport.combinedSql}
            </div>
          </div>
        )}
      </Modal>
    </>
  );
}

export default ChaosScannerDrawer;
