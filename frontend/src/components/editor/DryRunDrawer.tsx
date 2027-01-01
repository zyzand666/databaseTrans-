import React, { useEffect, useState } from 'react';
import { Alert, Button, Card, Drawer, Input, Segmented, Select, Space, Spin, Switch, Table, Tabs, Tooltip, message } from 'antd';
import { ArrowUpRight, Copy, Database, Download, HardDrive, RefreshCw, Search, ShieldCheck, Zap } from 'lucide-react';
import type { DryRunResult, LookupDiagnosticsItem } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import { copyTextToClipboard } from '../../utils/clipboard';
import { lookupRowValue } from './inlineSampleEval';

function downloadCsvFile(filename: string, columns: string[], rows: Record<string, unknown>[]) {
  const escapeCsv = (val: unknown): string => {
    if (val === null || val === undefined) return '';
    const s = typeof val === 'object' ? JSON.stringify(val) : String(val);
    if (s.includes(',') || s.includes('"') || s.includes('\n') || s.includes('\r')) {
      return `"${s.replace(/"/g, '""')}"`;
    }
    return s;
  };
  const header = columns.map(escapeCsv).join(',');
  const body = rows.map((r) => columns.map((c) => escapeCsv(r[c])).join(',')).join('\r\n');
  const bom = '\uFEFF';
  const blob = new Blob([bom + header + '\r\n' + body], { type: 'text/csv;charset=utf-8;' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}

interface Props {
  open: boolean;
  loading: boolean;
  result: DryRunResult | null;
  sampleSize: number;
  sampleSizeOptions?: readonly number[];
  onChangeSampleSize?: (size: number) => void;
  sandboxWrite: boolean;
  onToggleSandboxWrite: (checked: boolean) => void;
  sourceColComments?: Record<string, string>;
  targetColComments?: Record<string, Record<string, string>>;
  targetTableComments?: Record<string, string>;
  fieldMappingsByTarget?: Record<string, Array<{ targetCol: string; sourceCol?: string; mode?: string }>>;
  onClose: () => void;
  onJumpToColumn?: (targetTable: string, targetCol: string) => void;
  onRerun?: (overrideSandbox?: boolean, overrideSampleSize?: number) => void;
  rerunning?: boolean;
}

function renderColTitle(col: string, comment?: string, onJump?: () => void) {
  const titleNode = (
    <div style={{ display: 'inline-flex', alignItems: 'center', gap: 4, maxWidth: '100%' }}>
      <span className="mono">{col}</span>
      {onJump && (
        <Tooltip title={`定位到「${col}」字段映射行`}>
          <button
            type="button"
            onClick={(e) => {
              e.stopPropagation();
              onJump();
            }}
            aria-label={`定位到列 ${col}`}
            style={{
              border: 'none',
              background: 'transparent',
              padding: 1,
              cursor: 'pointer',
              display: 'inline-flex',
              alignItems: 'center',
              color: 'var(--accent-blue-text)',
              borderRadius: 3,
              flexShrink: 0,
            }}
          >
            <ArrowUpRight size={11} strokeWidth={2} />
          </button>
        </Tooltip>
      )}
    </div>
  );
  if (!comment) {
    return titleNode;
  }
  return (
    <Tooltip title={`${col}：${comment}`}>
      <div style={{ lineHeight: 1.3 }}>
        {titleNode}
        <div
          style={{
            fontSize: 'var(--fs-xs)',
            fontWeight: 400,
            color: 'var(--text-muted)',
            maxWidth: 160,
            overflow: 'hidden',
            textOverflow: 'ellipsis',
            whiteSpace: 'nowrap',
          }}
        >
          {comment}
        </div>
      </div>
    </Tooltip>
  );
}

export default function DryRunDrawer({
  open,
  loading,
  result,
  sampleSize,
  sampleSizeOptions = [20, 50, 100, 200],
  onChangeSampleSize,
  sandboxWrite,
  onToggleSandboxWrite,
  sourceColComments,
  targetColComments,
  targetTableComments,
  fieldMappingsByTarget,
  onClose,
  onJumpToColumn,
  onRerun,
  rerunning,
}: Props) {
  const [showAllErrors, setShowAllErrors] = useState(false);
  const [targetPagination, setTargetPagination] = useState<Record<string, { current: number; pageSize: number }>>({});
  const [colFilterByTarget, setColFilterByTarget] = useState<Record<string, 'all' | 'errors' | 'changed'>>({});
  const [colSearchByTarget, setColSearchByTarget] = useState<Record<string, string>>({});

  useEffect(() => {
    setShowAllErrors(false);
    setTargetPagination({});
    setColFilterByTarget({});
    setColSearchByTarget({});
  }, [result]);

  const targetEntries = result ? Object.values(result.targets) : [];

  const lookupSourceComment = (col: string) => {
    if (!sourceColComments) return undefined;
    const direct = sourceColComments[col.toLowerCase()];
    if (direct) return direct;
    const dotIdx = col.indexOf('.');
    if (dotIdx >= 0) {
      return sourceColComments[col.slice(dotIdx + 1).toLowerCase()];
    }
    return undefined;
  };

  const resolveTargetTable = (targetId?: string) => {
    if (!result) return '';
    if (targetId) {
      const hit =
        result.targets[targetId] ||
        targetEntries.find(
          (t) =>
            t.targetId.toLowerCase() === targetId.toLowerCase() ||
            t.tableName.toLowerCase() === targetId.toLowerCase()
        );
      if (hit) return hit.tableName;
      return targetId;
    }
    if (targetEntries.length === 1) {
      return targetEntries[0].tableName;
    }
    return '';
  };

  const handleCopySql = async () => {
    if (!result?.sampleSql) return;
    const ok = await copyTextToClipboard(result.sampleSql);
    if (ok) {
      message.success('已复制老库查询 SQL');
    } else {
      message.error('复制失败，请手动选中复制');
    }
  };

  const visibleErrors = result
    ? showAllErrors
      ? result.errors
      : result.errors.slice(0, 6)
    : [];

  const activeLookupDiagnostics: LookupDiagnosticsItem[] = (result?.lookupDiagnostics || []).filter(
    (item) => item && item.totalRequests > 0
  );

  const lookupWarningMessages = activeLookupDiagnostics.flatMap((diag) => {
    const sideLabel = diag.side === 'SOURCE' ? '查老库' : '查新库';
    const items = (diag.warnings || []).filter(Boolean).map((w) => `[${sideLabel}] ${w}`);
    if (items.length === 0 && (diag.slowQueryCount > 0 || diag.errorCount > 0)) {
      const parts: string[] = [];
      if (diag.slowQueryCount > 0) {
        parts.push(
          `检测到 ${diag.slowQueryCount} 次慢查询（峰值 ${Math.round(diag.maxQueryMs)}ms），建议检查匹配列索引`
        );
      }
      if (diag.errorCount > 0) {
        parts.push(`查表失败 ${diag.errorCount} 次`);
      }
      items.push(`[${sideLabel}] ${parts.join('；')}`);
    }
    return items;
  });

  return (
    <Drawer
      title={
        <Space size={8}>
          <span>
            抽样试跑预览（前 <span className="mono">{sampleSize}</span> 条真实样本）
          </span>
          {result?.sandboxWriteExecuted && (
            <StatusPill tone={result.sandboxRolledBack ? 'green' : 'amber'}>
              <ShieldCheck size={11} strokeWidth={2} />
              <span>{result.sandboxRolledBack ? '事务沙盒已回滚 · 零落盘' : '事务沙盒预演'}</span>
            </StatusPill>
          )}
        </Space>
      }
      open={open}
      onClose={onClose}
      destroyOnHidden
      width="min(1060px, 94vw)"
      extra={
        <Space size={10}>
          <Tooltip title="开启后将在目标库单事务内真实执行 INSERT 试写以验证外键/唯一索引/CHECK/字节长度等底层约束，并在 finally 中强制 ROLLBACK，确保零数据落盘">
            <label
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: 6,
                fontSize: 'var(--fs-xs)',
                color: 'var(--text-secondary)',
                cursor: 'pointer',
                userSelect: 'none',
                padding: '2px 8px',
                borderRadius: 6,
                background: sandboxWrite ? 'var(--accent-blue-soft)' : 'var(--bg-subtle)',
                border: `1px solid ${sandboxWrite ? 'var(--accent-blue-border)' : 'var(--border-default)'}`,
              }}
            >
              <Switch
                size="small"
                checked={sandboxWrite}
                onChange={(checked) => {
                  onToggleSandboxWrite(checked);
                  onRerun?.(checked);
                }}
              />
              <span style={{ fontWeight: sandboxWrite ? 600 : 400 }}>事务沙盒预演</span>
            </label>
          </Tooltip>
          <Tooltip title="切换本次抽样试跑条数并立即重新试跑">
            <Select<number>
              size="small"
              className="mono"
              style={{ width: 88 }}
              disabled={Boolean(rerunning || loading)}
              value={sampleSize}
              options={sampleSizeOptions.map((n) => ({ value: n, label: `${n} 条` }))}
              onChange={(val) => {
                onChangeSampleSize?.(val);
                onRerun?.(undefined, val);
              }}
            />
          </Tooltip>
          {onRerun && (
            <Button
              size="small"
              icon={<RefreshCw size={13} strokeWidth={1.8} />}
              loading={Boolean(rerunning || loading)}
              onClick={() => onRerun()}
            >
              重新试跑
            </Button>
          )}
        </Space>
      }
    >
      {loading ? (
        <div
          style={{
            textAlign: 'center',
            padding: 80,
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            gap: 10,
          }}
        >
          <Spin size="large" />
          <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
            {sandboxWrite
              ? '正在抽取样本并在目标库隔离事务中执行真写预演（即将自动回滚）...'
              : '正在抽取老库真实样本并模拟转换效果...'}
          </span>
        </div>
      ) : !result ? (
        <Alert type="info" showIcon message="点击「抽样试跑」查看真实数据转换结果" />
      ) : (
        <Space direction="vertical" style={{ width: '100%' }} size={14}>
          {result.sandboxWriteExecuted && (
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                flexWrap: 'wrap',
                gap: 8,
                padding: '8px 12px',
                borderRadius: 8,
                background: 'var(--bg-subtle)',
                border: '1px solid var(--border-default)',
                fontSize: 'var(--fs-xs)',
              }}
            >
              <Space size={8} wrap>
                <ShieldCheck size={14} color="var(--status-green)" strokeWidth={2} />
                <span style={{ fontWeight: 600 }}>目标库真实约束验证结果：</span>
                <StatusPill tone="green" mono>
                  真写通过 {result.sandboxWriteOkCount ?? 0} 行
                </StatusPill>
                {(result.sandboxWriteFailCount ?? 0) > 0 && (
                  <StatusPill tone="red" mono>
                    底层库拦截 {result.sandboxWriteFailCount} 行
                  </StatusPill>
                )}
                {(result.sandboxSkippedDuplicateCount ?? 0) > 0 && (
                  <StatusPill tone="amber" mono>
                    主键已存在(按策略跳过/覆盖) {result.sandboxSkippedDuplicateCount} 行
                  </StatusPill>
                )}
              </Space>
              <span style={{ color: 'var(--status-green-text)', fontWeight: 550 }}>
                {result.sandboxRolledBack ? '✓ 事务已安全 ROLLBACK，目标库零数据变动' : ''}
              </span>
            </div>
          )}

          {result.errors.length > 0 ? (
            <Alert
              type="error"
              showIcon
              message={`检测到 ${result.errors.length} 处数据异常或约束冲突（点击任意项可直接定位到对应字段行）`}
              description={
                <div>
                  <ul style={{ margin: '6px 0 0', paddingLeft: 18 }}>
                    {visibleErrors.map((err, i) => {
                      const targetTable = resolveTargetTable(err.targetId);
                      const canJump = Boolean(onJumpToColumn && (targetTable || err.columnName));
                      const handleJump = () => {
                        if (!canJump || !onJumpToColumn) return;
                        onJumpToColumn(targetTable, err.columnName || '');
                        onClose();
                      };
                      return (
                        <li
                          key={i}
                          className="mono"
                          style={{
                            fontSize: 'var(--fs-sm)',
                            marginBottom: 4,
                            listStyle: 'disc',
                          }}
                        >
                          {canJump ? (
                            <span
                              role="button"
                              tabIndex={0}
                              onClick={handleJump}
                              onKeyDown={(e) => {
                                if (e.key === 'Enter' || e.key === ' ') {
                                  e.preventDefault();
                                  handleJump();
                                }
                              }}
                              style={{
                                cursor: 'pointer',
                                display: 'inline-flex',
                                alignItems: 'center',
                                gap: 6,
                                flexWrap: 'wrap',
                                textDecoration: 'underline',
                                textDecorationStyle: 'dotted',
                                textUnderlineOffset: 3,
                              }}
                              title="点击定位到对应目标表与字段映射行"
                            >
                              <span>
                                {err.rowIndex > 0 ? `第 ${err.rowIndex} 行 ` : ''}
                                {targetTable ? `[${targetTable}]` : err.targetId ? `[${err.targetId}]` : ''}{' '}
                                {err.columnName && !(err.message || '').startsWith('[字段 ')
                                  ? `列 ${err.columnName}: `
                                  : ''}
                                {err.message}
                              </span>
                              <span
                                style={{
                                  display: 'inline-flex',
                                  alignItems: 'center',
                                  gap: 2,
                                  fontSize: 'var(--fs-xs)',
                                  color: 'var(--accent-blue-text)',
                                  fontFamily: 'var(--font-sans)',
                                }}
                              >
                                定位
                                <ArrowUpRight size={11} strokeWidth={2} />
                              </span>
                            </span>
                          ) : (
                            <span>
                              {err.rowIndex > 0 ? `第 ${err.rowIndex} 行 ` : ''}
                              {targetTable ? `[${targetTable}]` : err.targetId ? `[${err.targetId}]` : ''}{' '}
                              {err.columnName ? `列 ${err.columnName}: ` : ''}
                              {err.message}
                            </span>
                          )}
                        </li>
                      );
                    })}
                  </ul>
                  {result.errors.length > 6 && (
                    <div style={{ marginTop: 8 }}>
                      <Button
                        size="small"
                        type="link"
                        style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                        onClick={() => setShowAllErrors((v) => !v)}
                      >
                        {showAllErrors
                          ? '收起（仅显示前 6 条）'
                          : `展开全部 (共 ${result.errors.length} 条)`}
                      </Button>
                    </div>
                  )}
                </div>
              }
            />
          ) : result.sourceRows.length === 0 ? (
            <Alert
              type="warning"
              showIcon
              message="老库抽样返回 0 条记录，请检查老表是否为空或 WHERE 过滤条件是否过于严格。"
            />
          ) : (
            <Alert
              type="success"
              showIcon
              message={
                result.sandboxWriteExecuted
                  ? `抽样 ${result.sourceRows.length} 条记录全部通过规则转换与目标库真实约束沙盒试写（已自动回滚）！`
                  : `抽样 ${result.sourceRows.length} 条老库记录全部转换通过，无异常！`
              }
            />
          )}

          {activeLookupDiagnostics.length > 0 && (
            <div
              className="form-section-group"
              style={{
                padding: '10px 12px',
                marginBottom: 0,
                display: 'flex',
                flexDirection: 'column',
                gap: 8,
              }}
            >
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  flexWrap: 'wrap',
                  gap: 8,
                }}
              >
                <div className="form-section-title" style={{ marginBottom: 0 }}>
                  查表性能诊断
                </div>
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  自动合并批次 <span className="mono">IN</span> 预取、小表内存预热与堆外 <span className="mono">MapDB</span> 索引
                </span>
              </div>

              <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                {activeLookupDiagnostics.map((diag) => {
                  const isSource = diag.side === 'SOURCE';
                  const dbQueries = (diag.batchSqlCount || 0) + (diag.pointSqlCount || 0);
                  const offHeapHits = diag.offHeapPreloadHits || 0;
                  const totalPreloadHits = Math.max(diag.preloadHits || 0, offHeapHits);
                  const inMemoryPreloadHits = Math.max(0, totalPreloadHits - offHeapHits);
                  const totalHits = Math.min(
                    diag.totalRequests,
                    (diag.cacheHits || 0) + totalPreloadHits
                  );
                  const hitRatePct =
                    diag.totalRequests > 0
                      ? Math.round((totalHits / diag.totalRequests) * 1000) / 10
                      : 0;
                  const hitRateLabel = Number.isInteger(hitRatePct)
                    ? `${hitRatePct}%`
                    : `${hitRatePct.toFixed(1)}%`;
                  const offHeapTables = (diag.offHeapPreloadedTables || []).filter(Boolean);
                  const offHeapTableLowerSet = new Set(offHeapTables.map((t) => t.toLowerCase()));
                  const inMemoryPreloadedTables = (diag.preloadedTables || []).filter(
                    (t) => Boolean(t) && !offHeapTableLowerSet.has(t.toLowerCase())
                  );
                  const hasOffHeapPreload = offHeapHits > 0 || offHeapTables.length > 0;
                  const hasInMemoryPreload =
                    inMemoryPreloadHits > 0 || inMemoryPreloadedTables.length > 0;
                  const hasAnyPreload = hasOffHeapPreload || hasInMemoryPreload;
                  const hasBatchIn =
                    (diag.batchSqlCount || 0) > 0 || (diag.batchPrefetchedKeys || 0) > 0;
                  const isPurePreload = dbQueries === 0 && totalPreloadHits > 0;
                  const formatMs = (ms: number) =>
                    ms > 0 && ms < 10 ? `${Number(ms.toFixed(1))}ms` : `${Math.round(ms || 0)}ms`;
                  const avgMsText = formatMs(diag.avgQueryMs || 0);
                  const maxMsText = formatMs(diag.maxQueryMs || 0);
                  const totalMsText = formatMs(diag.totalQueryMs || 0);

                  return (
                    <div
                      key={diag.side}
                      style={{
                        display: 'flex',
                        flexDirection: 'column',
                        gap: 6,
                        padding: '8px 10px',
                        borderRadius: 6,
                        background: 'var(--bg-surface)',
                        border: '1px solid var(--border-muted)',
                      }}
                    >
                      <div
                        style={{
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'space-between',
                          flexWrap: 'wrap',
                          gap: 8,
                        }}
                      >
                        <Space size={6} wrap>
                          <StatusPill tone={isSource ? 'amber' : 'green'}>
                            {isSource ? (
                              <Database size={11} strokeWidth={2} />
                            ) : (
                              <Search size={11} strokeWidth={2} />
                            )}
                            <span>{isSource ? '查老库' : '查新库'}</span>
                          </StatusPill>
                          {hasInMemoryPreload && (
                            <StatusPill tone="violet">
                              <Zap size={11} strokeWidth={2} />
                              <span>{hasOffHeapPreload ? '内存预热' : '全量预热'}</span>
                            </StatusPill>
                          )}
                          {hasOffHeapPreload && (
                            <StatusPill tone="violet">
                              <HardDrive size={11} strokeWidth={2} />
                              <span>堆外预热 (MapDB)</span>
                            </StatusPill>
                          )}
                          {hasBatchIn && <StatusPill tone="blue">批量预取 IN</StatusPill>}
                          {!hasAnyPreload && !hasBatchIn && (
                            <StatusPill tone="neutral">单点查询</StatusPill>
                          )}
                          {diag.slowQueryCount > 0 && (
                            <StatusPill tone="amber" mono>
                              慢查询 {diag.slowQueryCount}
                            </StatusPill>
                          )}
                          {diag.errorCount > 0 && (
                            <StatusPill tone="red" mono>
                              异常 {diag.errorCount}
                            </StatusPill>
                          )}
                        </Space>

                        <Space size={12} wrap style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                          <Tooltip
                            title={`批量 IN SQL: ${diag.batchSqlCount || 0} 次（预取 ${diag.batchPrefetchedKeys || 0} 个键）· 单点 SQL: ${diag.pointSqlCount || 0} 次 · 缓存命中: ${diag.cacheHits || 0} · 预热命中: ${totalPreloadHits}${offHeapHits > 0 ? `（含堆外 MapDB 命中 ${offHeapHits}）` : ''}`}
                          >
                            {isPurePreload ? (
                              <span>
                                预热{' '}
                                <span
                                  className="mono"
                                  style={{ fontWeight: 600, color: 'var(--text-primary)' }}
                                >
                                  0
                                </span>{' '}
                                次点查 /{' '}
                                <span className="mono" style={{ color: 'var(--text-primary)' }}>
                                  {diag.totalRequests}
                                </span>{' '}
                                次请求
                              </span>
                            ) : (
                              <span>
                                实际查库{' '}
                                <span
                                  className="mono"
                                  style={{ fontWeight: 600, color: 'var(--text-primary)' }}
                                >
                                  {dbQueries}
                                </span>{' '}
                                次 /{' '}
                                <span className="mono" style={{ color: 'var(--text-primary)' }}>
                                  {diag.totalRequests}
                                </span>{' '}
                                次请求
                              </span>
                            )}
                          </Tooltip>
                          <span>
                            命中率{' '}
                            <StatusPill
                              tone={hitRatePct >= 80 ? 'green' : hitRatePct >= 50 ? 'blue' : 'neutral'}
                              mono
                            >
                              {hitRateLabel}
                            </StatusPill>
                          </span>
                          <Tooltip
                            title={
                              isPurePreload
                                ? `${hasOffHeapPreload ? '预热累计耗时' : '小表预热累计耗时'} ${totalMsText}（单次均 ${avgMsText} / 峰 ${maxMsText}${hasOffHeapPreload ? '，含堆外 MapDB 索引' : ''}），行级查表 0 次 DB 往返`
                                : `查库累计耗时 ${totalMsText}`
                            }
                          >
                            {isPurePreload ? (
                              <span>
                                预热耗时{' '}
                                <span
                                  className="mono"
                                  style={{ fontWeight: 600, color: 'var(--text-primary)' }}
                                >
                                  {totalMsText}
                                </span>
                              </span>
                            ) : (
                              <span>
                                耗时{' '}
                                <span
                                  className="mono"
                                  style={{ fontWeight: 600, color: 'var(--text-primary)' }}
                                >
                                  均 {avgMsText}
                                </span>{' '}
                                /{' '}
                                <span className="mono" style={{ color: 'var(--text-secondary)' }}>
                                  峰 {maxMsText}
                                </span>
                              </span>
                            )}
                          </Tooltip>
                        </Space>
                      </div>

                      {(inMemoryPreloadedTables.length > 0 || offHeapTables.length > 0) && (
                        <div
                          style={{
                            display: 'flex',
                            flexDirection: 'column',
                            gap: 4,
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-muted)',
                            paddingTop: 4,
                            borderTop: '1px dashed var(--border-muted)',
                          }}
                        >
                          {inMemoryPreloadedTables.length > 0 && (
                            <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                              <span>已预热小表：</span>
                              {inMemoryPreloadedTables.map((tbl) => (
                                <span key={tbl} className="code-inline">
                                  {tbl}
                                </span>
                              ))}
                            </div>
                          )}
                          {offHeapTables.length > 0 && (
                            <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                              <span>堆外预热表 (MapDB)：</span>
                              {offHeapTables.map((tbl) => (
                                <span key={tbl} className="code-inline">
                                  {tbl}
                                </span>
                              ))}
                            </div>
                          )}
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>

              {lookupWarningMessages.length > 0 && (
                <Alert
                  type="warning"
                  showIcon
                  style={{ borderRadius: 6, padding: '6px 10px' }}
                  message={
                    lookupWarningMessages.length === 1 ? (
                      <span style={{ fontSize: 'var(--fs-xs)' }}>{lookupWarningMessages[0]}</span>
                    ) : (
                      <ul style={{ margin: 0, paddingLeft: 16, fontSize: 'var(--fs-xs)' }}>
                        {lookupWarningMessages.map((msg, idx) => (
                          <li key={idx}>{msg}</li>
                        ))}
                      </ul>
                    )
                  }
                />
              )}
            </div>
          )}

          <Card size="small" title="新库拟写入数据预览（按配置规则转换后的最终效果 · 变更值已微高亮）">
            <Tabs
              items={targetEntries.map((tp) => {
                const tblComment = targetTableComments?.[tp.tableName.toLowerCase()];
                const colComments = targetColComments?.[tp.tableName.toLowerCase()] || {};
                const pageState = targetPagination[tp.targetId] || { current: 1, pageSize: 10 };
                const colFilter = colFilterByTarget[tp.targetId] || 'all';
                const colSearch = colSearchByTarget[tp.targetId] || '';

                // Build cell error lookup (sourceRowNum_1based:colLower -> errorMessage)
                const cellErrMap = new Map<string, string>();
                const errorColsSet = new Set<string>();
                [...(result.errors || []), ...(result.sandboxErrors || [])].forEach((e) => {
                  if (e.targetId && e.targetId !== tp.targetId && e.targetId.toLowerCase() !== tp.tableName.toLowerCase()) {
                    return;
                  }
                  if (e.columnName && e.rowIndex > 0) {
                    const colLow = e.columnName.toLowerCase();
                    cellErrMap.set(`${e.rowIndex}:${colLow}`, e.message);
                    errorColsSet.add(colLow);
                  }
                });

                // Map each preview row back to its true 0-based source row index (handles routeCondition skips & rowExplode)
                const previewToSourceRow0: number[] = [];
                if (tp.previewRowsBySourceRow && Object.keys(tp.previewRowsBySourceRow).length > 0) {
                  const sortedSrcKeys = Object.keys(tp.previewRowsBySourceRow)
                    .map((k) => Number(k))
                    .filter((n) => Number.isFinite(n) && n >= 0)
                    .sort((a, b) => a - b);
                  for (const srcIdx0 of sortedSrcKeys) {
                    const bucket = tp.previewRowsBySourceRow[String(srcIdx0)] || [];
                    for (let j = 0; j < bucket.length; j++) {
                      previewToSourceRow0.push(srcIdx0);
                    }
                  }
                }
                const resolveSourceRowIdx0 = (globalRowIdx: number): number =>
                  previewToSourceRow0.length > 0 && globalRowIdx < previewToSourceRow0.length
                    ? previewToSourceRow0[globalRowIdx]
                    : globalRowIdx;

                // Resolve targetCol -> mapped sourceCol for renamed columns (e.g. OLD_COL -> NEW_COL)
                const rawTargetMappings = (() => {
                  if (!fieldMappingsByTarget) return undefined;
                  if (fieldMappingsByTarget[tp.targetId]) return fieldMappingsByTarget[tp.targetId];
                  if (fieldMappingsByTarget[tp.tableName]) return fieldMappingsByTarget[tp.tableName];
                  const tidLow = tp.targetId.toLowerCase();
                  const tblLow = tp.tableName.toLowerCase();
                  for (const [k, v] of Object.entries(fieldMappingsByTarget)) {
                    const kl = k.toLowerCase();
                    if (kl === tidLow || kl === tblLow) return v;
                  }
                  return undefined;
                })();
                const mappingByTargetCol = new Map<string, { targetCol: string; sourceCol?: string; mode?: string }>();
                (rawTargetMappings || []).forEach((m) => {
                  if (m.targetCol) {
                    mappingByTargetCol.set(m.targetCol.toLowerCase(), m);
                  }
                });

                const lookupRawSourceVal = (
                  srcIdx0: number,
                  targetCol: string
                ): { found: boolean; val: unknown; sourceColName: string } => {
                  const srcRow = result.sourceRows[srcIdx0];
                  const fm = mappingByTargetCol.get(targetCol.toLowerCase());
                  const lookupCol = fm?.sourceCol?.trim() || targetCol;
                  if (!srcRow) return { found: false, val: undefined, sourceColName: lookupCol };
                  const hit = lookupRowValue(srcRow, lookupCol);
                  return { found: hit.found, val: hit.value, sourceColName: lookupCol };
                };

                // Detect changed columns across all preview rows (for wide-table column filtering)
                const changedColsSet = new Set<string>();
                for (let gIdx = 0; gIdx < tp.previewRows.length; gIdx++) {
                  const rowObj = tp.previewRows[gIdx];
                  const srcIdx0 = resolveSourceRowIdx0(gIdx);
                  for (const col of tp.columns) {
                    const colLow = col.toLowerCase();
                    if (changedColsSet.has(colLow)) continue;
                    const v = rowObj[col];
                    const rawSrc = lookupRawSourceVal(srcIdx0, col);
                    if (rawSrc.found) {
                      const outStr = v === null || v === undefined ? 'NULL' : String(v);
                      const srcStr = rawSrc.val === null || rawSrc.val === undefined ? 'NULL' : String(rawSrc.val);
                      if (srcStr !== outStr) {
                        changedColsSet.add(colLow);
                      }
                    }
                  }
                }

                const searchKw = colSearch.trim().toLowerCase();
                const visibleCols = tp.columns.filter((col) => {
                  const colLow = col.toLowerCase();
                  if (colFilter === 'errors' && !errorColsSet.has(colLow)) return false;
                  if (colFilter === 'changed' && !changedColsSet.has(colLow)) return false;
                  if (searchKw) {
                    const cmt = (colComments[colLow] || '').toLowerCase();
                    const mappedSrc = (mappingByTargetCol.get(colLow)?.sourceCol || '').toLowerCase();
                    if (!colLow.includes(searchKw) && !cmt.includes(searchKw) && !mappedSrc.includes(searchKw)) {
                      return false;
                    }
                  }
                  return true;
                });

                const handleJumpCol = (colName: string) => {
                  if (!onJumpToColumn) return;
                  onJumpToColumn(tp.tableName, colName);
                  onClose();
                };

                return {
                  key: tp.targetId,
                  label: (
                    <Space size={6}>
                      <span className="mono" style={{ fontWeight: 550 }}>
                        {tp.tableName}
                      </span>
                      {tblComment && (
                        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 400 }}>
                          {tblComment}
                        </span>
                      )}
                      <StatusPill tone="green" mono>
                        {tp.previewRows.length} 行
                      </StatusPill>
                      {tp.skippedCount > 0 && (
                        <StatusPill tone="amber" mono>
                          条件跳过 {tp.skippedCount}
                        </StatusPill>
                      )}
                    </Space>
                  ),
                  children: (
                    <div>
                      {/* Compact Wide-Table Column Filter & Jump Bar */}
                      <div
                        style={{
                          display: 'flex',
                          justifyContent: 'space-between',
                          alignItems: 'center',
                          flexWrap: 'wrap',
                          gap: 8,
                          marginBottom: 8,
                          padding: '6px 8px',
                          borderRadius: 6,
                          background: 'var(--bg-subtle)',
                          border: '1px solid var(--border-default)',
                        }}
                      >
                        <Space size={8} wrap>
                          <Segmented
                            size="small"
                            value={colFilter}
                            onChange={(val) =>
                              setColFilterByTarget((prev) => ({
                                ...prev,
                                [tp.targetId]: val as 'all' | 'errors' | 'changed',
                              }))
                            }
                            options={[
                              { value: 'all', label: `全部列 (${tp.columns.length})` },
                              { value: 'errors', label: `仅看报错列 (${errorColsSet.size})` },
                              { value: 'changed', label: `仅看变更列 (${changedColsSet.size})` },
                            ]}
                          />
                          <Input
                            size="small"
                            allowClear
                            prefix={<Search size={12} color="var(--text-subtle)" />}
                            placeholder="搜索目标列名/源列/注释..."
                            style={{ width: 200 }}
                            value={colSearch}
                            onChange={(e) =>
                              setColSearchByTarget((prev) => ({
                                ...prev,
                                [tp.targetId]: e.target.value,
                              }))
                            }
                          />
                          {onJumpToColumn && tp.columns.length > 0 && (
                            <Select<string>
                              size="small"
                              showSearch
                              placeholder="定位到列..."
                              style={{ width: 165 }}
                              value={undefined}
                              filterOption={(input, opt) =>
                                String(opt?.value || '').toLowerCase().includes(input.toLowerCase()) ||
                                String(opt?.label || '').toLowerCase().includes(input.toLowerCase())
                              }
                              options={tp.columns.map((c) => ({
                                value: c,
                                label: colComments[c.toLowerCase()] ? `${c} · ${colComments[c.toLowerCase()]}` : c,
                              }))}
                              onChange={(colName) => handleJumpCol(colName)}
                            />
                          )}
                        </Space>
                        <Space size={8}>
                          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                            显示 <span className="mono">{visibleCols.length}</span>/{tp.columns.length} 列
                          </span>
                          <Button
                            size="small"
                            disabled={tp.previewRows.length === 0}
                            icon={<Download size={12} strokeWidth={1.9} />}
                            onClick={() => {
                              downloadCsvFile(`dryrun_${tp.tableName}.csv`, tp.columns, tp.previewRows);
                              message.success(`已导出 ${tp.previewRows.length} 行试跑结果 CSV`);
                            }}
                          >
                            导出 CSV
                          </Button>
                        </Space>
                      </div>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                        绿色高亮代表值在迁移过程中发生转换/兜底/脱敏，红色代表该列触发异常{onJumpToColumn ? '，点列头右上箭头可定位映射行（抽屉筛选与页码状态将保留）' : ''}。
                      </div>
                      <Table
                        size="small"
                        rowKey={(_, idx) => String((pageState.current - 1) * pageState.pageSize + (idx ?? 0))}
                        scroll={{ x: 'max-content', y: 300 }}
                        pagination={{
                          current: pageState.current,
                          pageSize: pageState.pageSize,
                          size: 'small',
                          showSizeChanger: true,
                          pageSizeOptions: ['10', '20', '50', '100'],
                          showTotal: (total) => `共 ${total} 条`,
                          onChange: (page, size) =>
                            setTargetPagination((prev) => ({
                              ...prev,
                              [tp.targetId]: {
                                current: size !== pageState.pageSize ? 1 : page,
                                pageSize: size,
                              },
                            })),
                        }}
                        dataSource={tp.previewRows}
                        locale={{
                          emptyText:
                            visibleCols.length === 0 && tp.columns.length > 0
                              ? '当前筛选条件下无匹配列'
                              : undefined,
                        }}
                        columns={visibleCols.map((col) => ({
                          title: renderColTitle(
                            col,
                            colComments[col.toLowerCase()],
                            onJumpToColumn ? () => handleJumpCol(col) : undefined
                          ),
                          dataIndex: col,
                          width: 170,
                          ellipsis: true,
                          render: (v: unknown, _row: Record<string, unknown>, rowIdx: number) => {
                            const globalRowIdx = (pageState.current - 1) * pageState.pageSize + rowIdx;
                            const srcIdx0 = resolveSourceRowIdx0(globalRowIdx);
                            const srcRowNum1 = srcIdx0 + 1;
                            const errMsg = cellErrMap.get(`${srcRowNum1}:${col.toLowerCase()}`);
                            const rawSrc = lookupRawSourceVal(srcIdx0, col);
                            const outStr = v === null || v === undefined ? 'NULL' : String(v);
                            const srcStr = rawSrc.val === null || rawSrc.val === undefined ? 'NULL' : String(rawSrc.val);
                            const isChanged = rawSrc.found && srcStr !== outStr;

                            if (errMsg) {
                              return (
                                <Tooltip title={`源第 ${srcRowNum1} 行错误：${errMsg}`}>
                                  <span
                                    className="mono"
                                    style={{
                                      display: 'inline-block',
                                      padding: '1px 6px',
                                      borderRadius: 4,
                                      background: 'var(--status-red-soft)',
                                      border: '1px solid var(--status-red-border)',
                                      color: 'var(--status-red-text)',
                                      fontSize: 'var(--fs-xs)',
                                    }}
                                  >
                                    {outStr}
                                  </span>
                                </Tooltip>
                              );
                            }
                            if (isChanged) {
                              const diffLabel =
                                rawSrc.sourceColName.toLowerCase() !== col.toLowerCase()
                                  ? `源值(${rawSrc.sourceColName})：${srcStr} → 转换后：${outStr}`
                                  : `源值：${srcStr} → 转换后：${outStr}`;
                              return (
                                <Tooltip title={diffLabel}>
                                  <span
                                    className="mono"
                                    style={{
                                      display: 'inline-block',
                                      padding: '1px 6px',
                                      borderRadius: 4,
                                      background: 'var(--status-green-soft)',
                                      border: '1px solid var(--status-green-border)',
                                      color: 'var(--status-green-text)',
                                      fontSize: 'var(--fs-xs)',
                                    }}
                                  >
                                    {outStr}
                                  </span>
                                </Tooltip>
                              );
                            }
                            return v === null || v === undefined ? (
                              <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                                NULL
                              </span>
                            ) : (
                              <span className="mono" style={{ fontSize: 'var(--fs-sm)' }} title={outStr}>
                                {outStr}
                              </span>
                            );
                          },
                        }))}
                      />
                    </div>
                  ),
                };
              })}
            />
          </Card>

          <Card size="small" styles={{ body: { paddingTop: 4 } }}>
            <Tabs
              size="small"
              defaultActiveKey="source_rows"
              items={[
                {
                  key: 'source_rows',
                  label: (
                    <Space size={6}>
                      <span>老库抽样原始数据</span>
                      <StatusPill tone="neutral" mono>
                        {result.sourceRows.length} 行
                      </StatusPill>
                    </Space>
                  ),
                  children: (
                    <Table
                      size="small"
                      rowKey={(_, idx) => String(idx)}
                      scroll={{ x: 'max-content', y: 220 }}
                      pagination={{
                        pageSize: 10,
                        size: 'small',
                        hideOnSinglePage: true,
                        showSizeChanger: true,
                        pageSizeOptions: ['10', '20', '50', '100'],
                        showTotal: (total) => `共 ${total} 条`,
                      }}
                      dataSource={result.sourceRows}
                      columns={result.sourceColumns.map((col) => ({
                        title: renderColTitle(col, lookupSourceComment(col)),
                        dataIndex: col,
                        width: 165,
                        ellipsis: true,
                        render: (v: unknown) =>
                          v === null || v === undefined ? (
                            <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                              NULL
                            </span>
                          ) : (
                            <span className="mono" style={{ fontSize: 'var(--fs-sm)' }} title={String(v)}>
                              {String(v)}
                            </span>
                          ),
                      }))}
                    />
                  ),
                },
                {
                  key: 'sample_sql',
                  label: '生成的老库查询 SQL',
                  children: (
                    <div>
                      <div style={{ display: 'flex', justifyContent: 'flex-end', marginBottom: 6 }}>
                        <Button
                          size="small"
                          icon={<Copy size={12} strokeWidth={1.8} />}
                          onClick={handleCopySql}
                        >
                          复制 SQL
                        </Button>
                      </div>
                      <div className="terminal-box" style={{ maxHeight: 180, padding: '10px 14px' }}>
                        {result.sampleSql}
                      </div>
                    </div>
                  ),
                },
              ]}
            />
          </Card>
        </Space>
      )}
    </Drawer>
  );
}
