import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Drawer,
  Empty,
  Popconfirm,
  Segmented,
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
  GitBranch,
  Layers,
  RefreshCw,
  ScanSearch,
  ShieldCheck,
  SkipForward,
  Wrench,
} from 'lucide-react';
import {
  bucketVerifyApi,
  type BisectResult,
  type BisectStep,
  type BucketFingerprintItem,
  type BucketVerifyBatchResult,
  type DiffRowItem,
  type TableBucketVerifyResult,
} from '../../api/bucketVerifyApi';
import { KpiCard, StatusPill, type PillTone } from '../ui/GeistUI';

export interface BucketVerifyDrawerProps {
  open: boolean;
  batchId: string | null;
  batchNo?: string;
  initialResult?: BucketVerifyBatchResult | null;
  initialTableKey?: string;
  onResultUpdated?: (result: BucketVerifyBatchResult) => void;
  onClose: () => void;
  onOpenRowXRay?: (targetTable: string, pkValue: string) => void;
}

const BUCKET_COUNT_OPTIONS = [
  { label: '8 桶', value: 8 },
  { label: '16 桶', value: 16 },
  { label: '32 桶', value: 32 },
  { label: '64 桶', value: 64 },
];

const DIFF_TYPE_META: Record<string, { label: string; tone: PillTone }> = {
  MISSING_IN_TARGET: { label: '目标缺失', tone: 'red' },
  VALUE_MISMATCH: { label: '字段篡改/不一致', tone: 'amber' },
  EXTRA_IN_TARGET: { label: '目标多余行', tone: 'violet' },
};

const BISECT_ACTION_META: Record<string, { label: string; tone: PillTone }> = {
  SPLIT: { label: '二分拆区', tone: 'blue' },
  PRUNED_MATCH: { label: '指纹一致·剪枝', tone: 'green' },
  LEAF_INSPECT: { label: '叶子逐行比对', tone: 'amber' },
  EMPTY: { label: '空区间', tone: 'neutral' },
};

function fmtVal(val: string | null | undefined): string {
  if (val === null || val === undefined) return 'NULL';
  if (val === '') return '""';
  return val.length > 48 ? `${val.slice(0, 48)}…` : val;
}

function shortenPk(val: string | undefined): string {
  if (!val) return '-';
  return val.length > 12 ? `${val.slice(0, 6)}…${val.slice(-4)}` : val;
}

export function BucketVerifyDrawer({
  open,
  batchId,
  batchNo,
  initialResult,
  initialTableKey,
  onResultUpdated,
  onClose,
  onOpenRowXRay,
}: BucketVerifyDrawerProps) {
  const [bucketCount, setBucketCount] = useState<number>(16);
  const [loading, setLoading] = useState(false);
  const [result, setResult] = useState<BucketVerifyBatchResult | null>(null);
  const [activeTableKey, setActiveTableKey] = useState<string>('');

  const [selectedBucket, setSelectedBucket] = useState<BucketFingerprintItem | null>(null);
  const [bisectLoading, setBisectLoading] = useState(false);
  const [bisectResult, setBisectResult] = useState<BisectResult | null>(null);
  const [selectedDiffPks, setSelectedDiffPks] = useState<string[]>([]);
  const [repairing, setRepairing] = useState(false);

  const reqSeqRef = useRef(0);
  const lastLoadedBatchRef = useRef<string | null>(null);
  const bucketCountRef = useRef(bucketCount);
  bucketCountRef.current = bucketCount;
  const onResultUpdatedRef = useRef(onResultUpdated);
  onResultUpdatedRef.current = onResultUpdated;
  const lastEmittedResultRef = useRef<BucketVerifyBatchResult | null>(null);
  const syncedInitRef = useRef<{
    open: boolean;
    batchId: string | null;
    initialResult: BucketVerifyBatchResult | null | undefined;
    initialTableKey: string | undefined;
  }>({ open: false, batchId: null, initialResult: undefined, initialTableKey: undefined });

  const runVerify = useCallback(
    async (
      targetBatchId: string,
      count: number,
      keepActiveTable?: string
    ): Promise<BucketVerifyBatchResult | null> => {
      const seq = ++reqSeqRef.current;
      setLoading(true);
      try {
        const data = await bucketVerifyApi.runBucketVerify(targetBatchId, { bucketCount: count });
        if (seq !== reqSeqRef.current) return null;
        lastEmittedResultRef.current = data;
        setResult(data);
        onResultUpdatedRef.current?.(data);
        setSelectedBucket(null);
        setBisectResult(null);
        setSelectedDiffPks([]);

        const verifiedTables = (data.tables || []).filter((t) => t.status !== 'SKIPPED');
        if (keepActiveTable && verifiedTables.some((t) => `${t.jobCode}::${t.targetTable}` === keepActiveTable)) {
          setActiveTableKey(keepActiveTable);
        } else {
          const firstMismatch = verifiedTables.find((t) => t.status === 'MISMATCH');
          const pick = firstMismatch || verifiedTables[0] || data.tables?.[0];
          setActiveTableKey(pick ? `${pick.jobCode}::${pick.targetTable}` : '');
        }
        return data;
      } catch (e: unknown) {
        if (seq !== reqSeqRef.current) return null;
        message.error(e instanceof Error ? e.message : '执行分桶指纹核对失败');
        return null;
      } finally {
        if (seq === reqSeqRef.current) {
          setLoading(false);
        }
      }
    },
    []
  );

  useEffect(() => {
    if (!open) {
      syncedInitRef.current.open = false;
      return;
    }
    if (!batchId) return;

    const prevSync = syncedInitRef.current;
    const justOpened = !prevSync.open;
    const batchChanged = prevSync.batchId !== batchId;
    const tableKeyChanged = prevSync.initialTableKey !== initialTableKey;
    const isExternalInitialResult =
      Boolean(initialResult) &&
      String(initialResult!.batchId) === String(batchId) &&
      initialResult !== lastEmittedResultRef.current;
    const hasNewExternalResult = isExternalInitialResult && initialResult !== prevSync.initialResult;

    if (isExternalInitialResult && (justOpened || batchChanged || hasNewExternalResult)) {
      syncedInitRef.current = { open: true, batchId, initialResult, initialTableKey };
      lastLoadedBatchRef.current = batchId;
      setResult(initialResult!);
      setBucketCount(initialResult!.bucketCount || 16);
      setSelectedBucket(null);
      setBisectResult(null);
      setSelectedDiffPks([]);
      const verified = (initialResult!.tables || []).filter((t) => t.status !== 'SKIPPED');
      if (initialTableKey && verified.some((t) => `${t.jobCode}::${t.targetTable}` === initialTableKey)) {
        setActiveTableKey(initialTableKey);
      } else {
        const firstMismatch = verified.find((t) => t.status === 'MISMATCH');
        const pick = firstMismatch || verified[0] || initialResult!.tables?.[0];
        setActiveTableKey(pick ? `${pick.jobCode}::${pick.targetTable}` : '');
      }
      return;
    }

    if (justOpened && tableKeyChanged && initialTableKey) {
      setActiveTableKey(initialTableKey);
    }

    syncedInitRef.current = { open: true, batchId, initialResult, initialTableKey };

    if (lastLoadedBatchRef.current !== batchId) {
      lastLoadedBatchRef.current = batchId;
      void runVerify(batchId, bucketCountRef.current, initialTableKey);
    }
  }, [open, batchId, initialResult, initialTableKey, runVerify]);

  const verifiedTables = useMemo(
    () => (result?.tables || []).filter((t) => t.status !== 'SKIPPED'),
    [result]
  );

  const skippedTables = useMemo(
    () => (result?.tables || []).filter((t) => t.status === 'SKIPPED'),
    [result]
  );

  const activeTable: TableBucketVerifyResult | null = useMemo(() => {
    if (!result?.tables?.length) return null;
    const hit = result.tables.find((t) => `${t.jobCode}::${t.targetTable}` === activeTableKey);
    return hit || verifiedTables[0] || result.tables[0] || null;
  }, [result, activeTableKey, verifiedTables]);

  const handleBucketCountChange = (val: string | number) => {
    const next = Number(val);
    setBucketCount(next);
    if (batchId) {
      void runVerify(batchId, next, activeTableKey);
    }
  };

  const handleBisect = useCallback(
    async (
      table: TableBucketVerifyResult,
      bucket: BucketFingerprintItem | null,
      overrideRange?: { minPk: string; maxPk: string; minInclusive: boolean; maxInclusive: boolean }
    ) => {
      if (!batchId) return;
      const minPk = overrideRange ? overrideRange.minPk : bucket?.minPk;
      const maxPk = overrideRange ? overrideRange.maxPk : bucket?.maxPk;
      if (!minPk || !maxPk) return;

      setSelectedBucket(bucket);
      setBisectLoading(true);
      setSelectedDiffPks([]);
      try {
        const res = await bucketVerifyApi.bisectBucket(batchId, {
          jobCode: table.jobCode,
          targetTable: table.targetTable,
          minPk,
          maxPk,
          pkIsNumeric: table.pkIsNumeric,
          minInclusive: overrideRange ? overrideRange.minInclusive : bucket?.minInclusive ?? true,
          maxInclusive: overrideRange ? overrideRange.maxInclusive : bucket?.maxInclusive ?? true,
          maxDiffRows: 200,
        });
        setBisectResult(res);
        // Auto-select repairable rows (MISSING_IN_TARGET & VALUE_MISMATCH) for quick one-click repair
        const autoSelect = res.diffRows
          .filter((r) => r.diffType !== 'EXTRA_IN_TARGET')
          .map((r) => r.pkValue);
        setSelectedDiffPks(autoSelect);
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : 'Merkle 二分下钻失败');
      } finally {
        setBisectLoading(false);
      }
    },
    [batchId]
  );

  const handleRepair = async (pkValues: string[]) => {
    if (!batchId || !activeTable || pkValues.length === 0) return;
    setRepairing(true);
    try {
      const res = await bucketVerifyApi.repairDiffRows(batchId, {
        jobCode: activeTable.jobCode,
        targetTable: activeTable.targetTable,
        pkValues,
      });
      if (res.failedCount === 0 && res.notFoundPks.length === 0) {
        message.success(
          `精准修复成功：已补写/覆写 ${res.repairedCount} 行（策略 ${res.writeModeUsed}，耗时 ${res.elapsedMs}ms），正在复核分桶指纹…`
        );
      } else {
        message.warning(
          `修复完成：成功 ${res.repairedCount} 行，失败 ${res.failedCount} 行，源库未命中 ${res.notFoundPks.length} 行`
        );
      }
      const prevBucket = selectedBucket;
      const prevKey = `${activeTable.jobCode}::${activeTable.targetTable}`;
      const refreshed = await runVerify(batchId, bucketCount, prevKey);
      if (prevBucket) {
        // Re-run bisect on the previously inspected bucket so user sees 0 diffs immediately
        const refreshedTable =
          refreshed?.tables?.find((t) => `${t.jobCode}::${t.targetTable}` === prevKey) || activeTable;
        await handleBisect(refreshedTable, prevBucket);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '一键精准修复失败');
    } finally {
      setRepairing(false);
    }
  };

  const diffColumns: ColumnsType<DiffRowItem> = useMemo(
    () => [
      {
        title: `主键 (${bisectResult?.pkColumn || activeTable?.pkColumn || 'PK'})`,
        dataIndex: 'pkValue',
        key: 'pkValue',
        width: 145,
        render: (pk: string) => <span className="code-inline mono">{pk}</span>,
      },
      {
        title: '差异类型',
        dataIndex: 'diffType',
        key: 'diffType',
        width: 135,
        render: (dt: string) => {
          const meta = DIFF_TYPE_META[dt] || { label: dt, tone: 'neutral' as PillTone };
          return (
            <StatusPill tone={meta.tone} dot>
              {meta.label}
            </StatusPill>
          );
        },
      },
      {
        title: '源期望值 vs 目标实际值（逐字段 Diff）',
        key: 'diffDetail',
        render: (_: unknown, row: DiffRowItem) => {
          if (row.diffType === 'MISSING_IN_TARGET') {
            const entries = Object.entries(row.sourceExpected || {}).slice(0, 4);
            return (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)', fontWeight: 500 }}>
                  目标库缺失该记录，可一键从源库重算补录
                </span>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                  {entries.map(([k, v]) => (
                    <span
                      key={k}
                      className="mono"
                      style={{
                        fontSize: 12,
                        padding: '1px 6px',
                        borderRadius: 4,
                        background: 'var(--bg-subtle)',
                        border: '1px solid var(--border-default)',
                        color: 'var(--text-secondary)',
                      }}
                    >
                      {k}={fmtVal(v)}
                    </span>
                  ))}
                </div>
              </div>
            );
          }
          if (row.diffType === 'EXTRA_IN_TARGET') {
            const entries = Object.entries(row.targetActual || {}).slice(0, 4);
            return (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-violet-text)', fontWeight: 500 }}>
                  源库不存在该主键（目标多余存量行）
                </span>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                  {entries.map(([k, v]) => (
                    <span
                      key={k}
                      className="mono"
                      style={{
                        fontSize: 12,
                        padding: '1px 6px',
                        borderRadius: 4,
                        background: 'var(--status-violet-soft)',
                        border: '1px solid var(--status-violet-border)',
                        color: 'var(--status-violet-text)',
                      }}
                    >
                      {k}={fmtVal(v)}
                    </span>
                  ))}
                </div>
              </div>
            );
          }
          return (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 5 }}>
              {(row.diffColumns || []).map((cd) => (
                <div
                  key={cd.col}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    flexWrap: 'wrap',
                    gap: 6,
                    fontSize: 12,
                    padding: '4px 8px',
                    borderRadius: 6,
                    background: 'var(--bg-canvas)',
                    border: '1px solid var(--border-default)',
                  }}
                >
                  <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                    {cd.col}
                  </span>
                  <span
                    className="mono"
                    style={{
                      padding: '1px 6px',
                      borderRadius: 4,
                      background: 'var(--status-green-soft)',
                      border: '1px solid var(--status-green-border)',
                      color: 'var(--status-green-text)',
                    }}
                    title={cd.expected ?? 'NULL'}
                  >
                    期望: {fmtVal(cd.expected)}
                  </span>
                  <ArrowRight size={12} style={{ color: 'var(--text-subtle)' }} />
                  <span
                    className="mono"
                    style={{
                      padding: '1px 6px',
                      borderRadius: 4,
                      background: 'var(--status-red-soft)',
                      border: '1px solid var(--status-red-border)',
                      color: 'var(--status-red-text)',
                    }}
                    title={cd.actual ?? 'NULL'}
                  >
                    实际: {fmtVal(cd.actual)}
                  </span>
                </div>
              ))}
            </div>
          );
        },
      },
      {
        title: '操作',
        key: 'actions',
        width: 185,
        align: 'right',
        render: (_: unknown, row: DiffRowItem) => (
          <Space size={6}>
            {onOpenRowXRay && activeTable && (
              <Tooltip title="联动打开单条数据 X 光全链路追踪">
                <Button
                  size="small"
                  icon={<ScanSearch size={13} />}
                  onClick={() => onOpenRowXRay(activeTable.targetTable, row.pkValue)}
                >
                  X 光穿透
                </Button>
              </Tooltip>
            )}
            {row.diffType !== 'EXTRA_IN_TARGET' && (
              <Popconfirm
                title={`确认按源库最新值精准修复主键 ${row.pkValue}？`}
                description="将从源库精确点查并经转换引擎重算后 UPSERT 覆写目标行。"
                okText="确认修复"
                cancelText="取消"
                onConfirm={() => void handleRepair([row.pkValue])}
              >
                <Button
                  size="small"
                  className="geist-btn-green"
                  icon={<Wrench size={13} />}
                  loading={repairing}
                >
                  修复
                </Button>
              </Popconfirm>
            )}
          </Space>
        ),
      },
    ],
    [activeTable, bisectResult, onOpenRowXRay, repairing]
  );

  const rowDiffDelta = result ? result.totalTargetRows - result.totalSourceRows : 0;

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width={1180}
      destroyOnClose={false}
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
          <span
            style={{
              width: 28,
              height: 28,
              borderRadius: 7,
              background: 'var(--brand-primary)',
              color: '#ffffff',
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
            }}
          >
            <Layers size={15} strokeWidth={2} />
          </span>
          <span style={{ fontWeight: 650, fontSize: 'var(--fs-md)', color: 'var(--text-primary)' }}>
            O(1) 异构分桶指纹核对 · Merkle 二分定位
          </span>
          {batchNo && (
            <StatusPill tone="neutral" mono>
              {batchNo}
            </StatusPill>
          )}
          {result && (
            <StatusPill tone={result.allPassed ? 'green' : result.mismatchBucketCount > 0 ? 'red' : 'neutral'} dot>
              {result.allPassed
                ? '全部分桶指纹一致'
                : result.mismatchBucketCount > 0
                ? `发现 ${result.mismatchBucketCount} 个异常分桶`
                : '无可分桶表'}
            </StatusPill>
          )}
        </div>
      }
      extra={
        <Space size={8}>
          <Segmented
            size="small"
            options={BUCKET_COUNT_OPTIONS}
            value={bucketCount}
            onChange={handleBucketCountChange}
            disabled={loading}
          />
          <Button
            type="primary"
            size="small"
            icon={<RefreshCw size={13} />}
            loading={loading}
            disabled={!batchId}
            onClick={() => batchId && void runVerify(batchId, bucketCount, activeTableKey)}
          >
            重新分桶核对
          </Button>
        </Space>
      }
      styles={{
        body: { background: 'var(--bg-canvas)', padding: '18px 20px' },
      }}
    >
      <Spin spinning={loading} tip="正在执行 DB 端全下推 O(1) 分桶指纹聚合…">
        {!result ? (
          <div className="geist-empty-hero">
            <Empty description="暂无分桶核对数据，请点击右上角开始核对" />
          </div>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
            {/* 1. 4-Card KPI Summary */}
            <div className="geist-kpi-grid" style={{ marginBottom: 0 }}>
              <KpiCard
                label="核对目标表"
                value={`${result.passedTableCount} / ${result.verifiedTableCount}`}
                valueTone={result.mismatchTableCount > 0 ? 'red' : 'green'}
                icon={<ShieldCheck size={15} />}
                sub={
                  result.skippedTableCount > 0
                    ? `异常 ${result.mismatchTableCount} 表 · 跳过 ${result.skippedTableCount} 表（非同源单主键）`
                    : `全部 ${result.verifiedTableCount} 张表均参与全下推对账`
                }
              />
              <KpiCard
                label="异常分桶数"
                value={`${result.mismatchBucketCount} / ${result.totalBucketCount}`}
                valueTone={result.mismatchBucketCount > 0 ? 'red' : 'green'}
                icon={<AlertTriangle size={15} />}
                sub="点击任意红色分桶触发 O(log N) Merkle 二分下钻"
              />
              <KpiCard
                label="源 / 目标总行数"
                value={result.totalTargetRows.toLocaleString()}
                valueTone={rowDiffDelta === 0 ? 'default' : 'red'}
                icon={<Layers size={15} />}
                sub={`源端 ${result.totalSourceRows.toLocaleString()} 行 · 差值 ${
                  rowDiffDelta > 0 ? `+${rowDiffDelta}` : rowDiffDelta
                }`}
              />
              <KpiCard
                label="全下推核对耗时"
                value={`${result.elapsedMs} ms`}
                valueTone="blue"
                icon={<Clock size={15} />}
                sub={`O(1) JVM 内存 · ${result.sourceDbType || 'SRC'} → ${result.targetDbType || 'TGT'}`}
              />
            </div>

            {/* 2. Verified Table Selector Bar */}
            {verifiedTables.length > 0 && (
              <div
                className="geist-card"
                style={{
                  padding: '10px 14px',
                  display: 'flex',
                  alignItems: 'center',
                  gap: 8,
                  flexWrap: 'wrap',
                }}
              >
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 500 }}>
                  核对表切换：
                </span>
                {verifiedTables.map((t) => {
                  const key = `${t.jobCode}::${t.targetTable}`;
                  const isActive = activeTable && `${activeTable.jobCode}::${activeTable.targetTable}` === key;
                  return (
                    <button
                      key={key}
                      type="button"
                      onClick={() => {
                        setActiveTableKey(key);
                        setSelectedBucket(null);
                        setBisectResult(null);
                        setSelectedDiffPks([]);
                      }}
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 6,
                        padding: '5px 10px',
                        borderRadius: 7,
                        border: isActive ? '1px solid var(--brand-primary)' : '1px solid var(--border-default)',
                        background: isActive ? 'var(--brand-primary)' : 'var(--bg-surface)',
                        color: isActive ? '#ffffff' : 'var(--text-primary)',
                        fontSize: 'var(--fs-xs)',
                        fontWeight: isActive ? 600 : 500,
                        cursor: 'pointer',
                        transition: 'all 0.14s ease',
                      }}
                    >
                      <span
                        style={{
                          width: 6,
                          height: 6,
                          borderRadius: '50%',
                          background:
                            t.status === 'PASS'
                              ? 'var(--status-green)'
                              : t.status === 'MISMATCH'
                              ? 'var(--status-red)'
                              : 'var(--status-amber)',
                        }}
                      />
                      <span className="mono">{t.targetTable}</span>
                      {t.mismatchBucketCount > 0 && (
                        <span
                          className="mono"
                          style={{
                            padding: '0 5px',
                            borderRadius: 999,
                            fontSize: 11,
                            background: isActive ? 'rgba(239, 68, 68, 0.25)' : 'var(--status-red-soft)',
                            color: isActive ? 'var(--status-red-border)' : 'var(--status-red-text)',
                          }}
                        >
                          {t.mismatchBucketCount} 异
                        </span>
                      )}
                    </button>
                  );
                })}
              </div>
            )}

            {/* 3. Active Table Bucket Heatmap Matrix */}
            {activeTable && activeTable.status !== 'SKIPPED' ? (
              <div className="geist-card" style={{ padding: '16px 18px' }}>
                <div
                  style={{
                    display: 'flex',
                    justifyContent: 'space-between',
                    alignItems: 'flex-start',
                    gap: 12,
                    flexWrap: 'wrap',
                    marginBottom: 12,
                  }}
                >
                  <div>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                      <span className="mono" style={{ fontSize: 'var(--fs-md)', fontWeight: 650 }}>
                        {activeTable.targetSchema ? `${activeTable.targetSchema}.` : ''}
                        {activeTable.targetTable}
                      </span>
                      <StatusPill
                        tone={activeTable.status === 'PASS' ? 'green' : activeTable.status === 'MISMATCH' ? 'red' : 'amber'}
                        dot
                      >
                        {activeTable.status === 'PASS'
                          ? '指纹完全一致'
                          : activeTable.status === 'MISMATCH'
                          ? `${activeTable.mismatchBucketCount} 个分桶异常`
                          : '核对异常'}
                      </StatusPill>
                      {activeTable.pkColumn && (
                        <StatusPill tone="neutral" mono>
                          PK: {activeTable.pkColumn} ({activeTable.pkIsNumeric ? '数值区间' : '有序分位'})
                        </StatusPill>
                      )}
                      {activeTable.executionMode && (
                        <StatusPill tone="blue" mono>
                          {activeTable.executionMode === 'SINGLE_SCAN_GROUP_BY'
                            ? '单扫描 GROUP BY 下推'
                            : '并行区间下推'}
                        </StatusPill>
                      )}
                    </div>
                    <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 6 }}>
                      <span>
                        源 <strong className="mono">{activeTable.sourceTotalRows.toLocaleString()}</strong> 行 · 目标{' '}
                        <strong className="mono">{activeTable.targetTotalRows.toLocaleString()}</strong> 行
                      </span>
                      {activeTable.compareColumns.length > 0 && (
                        <span>
                          {' '}
                          · 聚合指纹列：<span className="mono">{activeTable.compareColumns.join(', ')}</span>
                        </span>
                      )}
                      {activeTable.skippedTransformColumns.length > 0 && (
                        <span>
                          {' '}
                          · 变换列（下钻叶子层由引擎精算校验）：
                          <span className="mono">{activeTable.skippedTransformColumns.join(', ')}</span>
                        </span>
                      )}
                    </div>
                  </div>
                  <Space size={8}>
                    {activeTable.globalMinPk && activeTable.globalMaxPk && (
                      <Button
                        size="small"
                        className="geist-btn-blue"
                        icon={<GitBranch size={13} />}
                        loading={bisectLoading && !selectedBucket}
                        onClick={() =>
                          void handleBisect(activeTable, null, {
                            minPk: activeTable.globalMinPk!,
                            maxPk: activeTable.globalMaxPk!,
                            minInclusive: true,
                            maxInclusive: true,
                          })
                        }
                      >
                        全表 Merkle 二分下钻
                      </Button>
                    )}
                  </Space>
                </div>

                {activeTable.errorMessage ? (
                  <Alert type="error" showIcon message={activeTable.errorMessage} />
                ) : activeTable.buckets.length === 0 ? (
                  <Empty description="源表与目标表均为空表（0 行）" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                ) : (
                  <>
                    <div
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-muted)',
                        marginBottom: 4,
                      }}
                    >
                      <span>分桶指纹热力矩阵（点击任意分桶执行 Merkle 二分定位差异行）</span>
                      <Space size={12}>
                        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                          <CheckCircle2 size={12} color="var(--status-green)" /> 一致 ({activeTable.matchedBucketCount})
                        </span>
                        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                          <AlertTriangle size={12} color="var(--status-red)" /> 差异 ({activeTable.mismatchBucketCount})
                        </span>
                        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                          <SkipForward size={12} color="var(--text-subtle)" /> 空桶 ({activeTable.emptyBucketCount})
                        </span>
                      </Space>
                    </div>

                    <div className="shard-matrix">
                      {activeTable.buckets.map((b) => {
                        const statusClass =
                          b.status === 'MATCH'
                            ? 'shard-SUCCESS'
                            : b.status === 'MISMATCH'
                            ? 'shard-FAILED'
                            : 'shard-PENDING';
                        const isSelected = selectedBucket?.bucketIndex === b.bucketIndex;
                        const tooltipText =
                          `桶 #${b.bucketIndex + 1} · 范围 ${b.rangeLabel} | 源 ${b.sourceCount.toLocaleString()} 行 vs 目标 ${b.targetCount.toLocaleString()} 行 | 指纹 ${b.sourceFingerprint} vs ${b.targetFingerprint}` +
                          (b.mismatchSummary ? ` | 异常：${b.mismatchSummary}` : ' | 指纹完全一致');

                        return (
                          <Tooltip key={b.bucketIndex} title={tooltipText}>
                            <div
                              role="button"
                              tabIndex={0}
                              className={`shard-cell ${statusClass}`}
                              style={{
                                cursor: 'pointer',
                                outline: isSelected ? '2px solid var(--brand-primary)' : undefined,
                                outlineOffset: isSelected ? 1 : undefined,
                              }}
                              onClick={() => void handleBisect(activeTable, b)}
                              onKeyDown={(e) => {
                                if (e.key === 'Enter' || e.key === ' ') {
                                  e.preventDefault();
                                  void handleBisect(activeTable, b);
                                }
                              }}
                            >
                              <span style={{ fontSize: 12 }}>
                                #{b.bucketIndex + 1} {b.status === 'MISMATCH' ? '!' : ''}
                              </span>
                              <span style={{ fontSize: 11, fontWeight: 500, opacity: 0.9 }}>
                                {b.sourceCount.toLocaleString()} / {b.targetCount.toLocaleString()}
                              </span>
                              <span
                                style={{
                                  fontSize: 10,
                                  fontWeight: 400,
                                  opacity: 0.78,
                                  maxWidth: '100%',
                                  overflow: 'hidden',
                                  textOverflow: 'ellipsis',
                                  whiteSpace: 'nowrap',
                                }}
                              >
                                {shortenPk(b.minPk)}~{shortenPk(b.maxPk)}
                              </span>
                            </div>
                          </Tooltip>
                        );
                      })}
                    </div>
                  </>
                )}
              </div>
            ) : null}

            {/* 4. Merkle Bisect Path & Diff Rows Table */}
            {(bisectLoading || bisectResult) && (
              <div className="geist-card" style={{ padding: '16px 18px' }}>
                <Spin spinning={bisectLoading} tip="正在执行 Merkle 递归二分下钻与 TransformEngine 逐字段精算…">
                  {bisectResult && (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
                      <div
                        style={{
                          display: 'flex',
                          justifyContent: 'space-between',
                          alignItems: 'center',
                          flexWrap: 'wrap',
                          gap: 10,
                        }}
                      >
                        <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                          <GitBranch size={16} />
                          <span style={{ fontWeight: 650, fontSize: 'var(--fs-base)' }}>
                            Merkle 二分下钻结果
                          </span>
                          <span className="code-inline mono">
                            [{bisectResult.minPk}, {bisectResult.maxPk}]
                          </span>
                          <StatusPill tone="blue" mono>
                            共 {bisectResult.totalSteps} 步 · 剪枝 {bisectResult.prunedSteps} 次 · 深度{' '}
                            {bisectResult.maxDepthReached} · {bisectResult.elapsedMs} ms
                          </StatusPill>
                          {bisectResult.totalDiffRows === 0 ? (
                            <StatusPill tone="green" dot>
                              0 条差异行（完全一致）
                            </StatusPill>
                          ) : (
                            <StatusPill tone="red" dot>
                              定位 {bisectResult.totalDiffRows} 条差异行（缺 {bisectResult.missingCount} / 改{' '}
                              {bisectResult.valueMismatchCount} / 多 {bisectResult.extraCount}）
                            </StatusPill>
                          )}
                        </div>

                        {selectedDiffPks.length > 0 && (
                          <Popconfirm
                            title={`确认一键精准修复选中的 ${selectedDiffPks.length} 条差异行？`}
                            description="系统将按主键从源库实时点查、经映射转换引擎重算后，通过目标库 UPSERT 精准补录/覆写并记录审计日志。"
                            okText="立即精准修复"
                            cancelText="取消"
                            onConfirm={() => void handleRepair(selectedDiffPks)}
                          >
                            <Button
                              type="primary"
                              size="small"
                              icon={<Wrench size={13} />}
                              loading={repairing}
                            >
                              一键精准修复所选 ({selectedDiffPks.length} 行)
                            </Button>
                          </Popconfirm>
                        )}
                      </div>

                      {/* Merkle Bisect Path Chips */}
                      {bisectResult.bisectPath.length > 0 && (
                        <div
                          style={{
                            padding: '10px 12px',
                            borderRadius: 8,
                            background: 'var(--bg-canvas)',
                            border: '1px solid var(--border-default)',
                            display: 'flex',
                            flexDirection: 'column',
                            gap: 6,
                          }}
                        >
                          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 500 }}>
                            二分下钻追踪路径（O(log N) 剪枝日志）：
                          </div>
                          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                            {bisectResult.bisectPath.map((st: BisectStep) => {
                              const actMeta = BISECT_ACTION_META[st.action] || {
                                label: st.action,
                                tone: 'neutral' as PillTone,
                              };
                              return (
                                <Tooltip
                                  key={st.stepIndex}
                                  title={`深度 L${st.depth} · ${st.rangeLabel} · 源 ${st.sourceCount} / 目标 ${st.targetCount} · 耗时 ${st.elapsedMs}ms${
                                    st.mismatchSummary ? ` · ${st.mismatchSummary}` : ''
                                  }`}
                                >
                                  <div
                                    style={{
                                      display: 'inline-flex',
                                      alignItems: 'center',
                                      gap: 5,
                                      padding: '3px 8px',
                                      borderRadius: 6,
                                      background: 'var(--bg-surface)',
                                      border: '1px solid var(--border-default)',
                                      fontSize: 12,
                                    }}
                                  >
                                    <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                                      L{st.depth}
                                    </span>
                                    <span className="mono" style={{ color: 'var(--text-primary)' }}>
                                      {st.rangeLabel}
                                    </span>
                                    <StatusPill tone={actMeta.tone} style={{ padding: '0 6px', fontSize: 11 }}>
                                      {actMeta.label}
                                      {st.action === 'LEAF_INSPECT' ? ` (${st.foundDiffs}异)` : ''}
                                    </StatusPill>
                                  </div>
                                </Tooltip>
                              );
                            })}
                          </div>
                        </div>
                      )}

                      {(bisectResult as BisectResult & { leafTruncated?: boolean }).leafTruncated && (
                        <Alert
                          type="warning"
                          showIcon
                          message="该区间差异行超过 2,000 行上限已截断，建议缩小区间或定向修复后复核"
                        />
                      )}

                      {bisectResult.truncated && (
                        <Alert
                          type="warning"
                          showIcon
                          message={`当前区间差异行已达到单次展示上限 (${bisectResult.totalDiffRows} 行)，请修复当前批次后继续复核。`}
                        />
                      )}

                      {bisectResult.diffRows.length === 0 ? (
                        <Alert
                          type="success"
                          showIcon
                          message="该分桶区间经 TransformEngine 理论值逐行逐字段比对，源端与目标端 100% 一致！"
                        />
                      ) : (
                        <Table<DiffRowItem>
                          rowKey="pkValue"
                          size="small"
                          columns={diffColumns}
                          dataSource={bisectResult.diffRows}
                          pagination={{ pageSize: 10, showSizeChanger: false }}
                          rowSelection={{
                            selectedRowKeys: selectedDiffPks,
                            onChange: (keys) => setSelectedDiffPks(keys.map(String)),
                            getCheckboxProps: (record) => ({
                              disabled: record.diffType === 'EXTRA_IN_TARGET',
                            }),
                          }}
                        />
                      )}
                    </div>
                  )}
                </Spin>
              </div>
            )}

            {/* 5. Skipped Tables Notice (transparent honesty for M:N auto-inc / exploded tables) */}
            {skippedTables.length > 0 && (
              <div
                className="geist-card"
                style={{
                  padding: '12px 16px',
                  background: 'var(--bg-surface)',
                }}
              >
                <div
                  style={{
                    fontSize: 'var(--fs-xs)',
                    fontWeight: 600,
                    color: 'var(--text-secondary)',
                    marginBottom: 8,
                  }}
                >
                  已自动跳过 {skippedTables.length} 张非同源单主键表（不影响本批次标准 L1/L2 核验）：
                </div>
                <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                  {skippedTables.map((t) => (
                    <div
                      key={`${t.jobCode}::${t.targetTable}`}
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 10,
                        fontSize: 'var(--fs-xs)',
                        padding: '5px 8px',
                        borderRadius: 6,
                        background: 'var(--bg-canvas)',
                        border: '1px solid var(--border-muted)',
                      }}
                    >
                      <span className="mono" style={{ fontWeight: 550 }}>
                        {t.targetTable} <span style={{ color: 'var(--text-subtle)' }}>({t.jobCode})</span>
                      </span>
                      <span style={{ color: 'var(--text-muted)' }}>{t.skipReason}</span>
                    </div>
                  ))}
                </div>
              </div>
            )}
          </div>
        )}
      </Spin>
    </Drawer>
  );
}

export default BucketVerifyDrawer;
