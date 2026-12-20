import React, { useEffect, useMemo, useState } from 'react';
import { Alert, Button, Col, Input, Modal, Row, Select, Space, Switch, Table, Tooltip, message } from 'antd';
import { Layers, Sparkles } from 'lucide-react';
import { api } from '../../api/client';
import type { BatchPreviewItem, MigProject, TableSummary } from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import {
  buildTableSelectOptions,
  filterDualOption,
  renderDualOption,
  type DualSelectOption,
} from '../ui/MetaSelectOptions';

interface Props {
  open: boolean;
  project: MigProject;
  onClose: () => void;
  onGenerated: () => void;
}

const HIGH_CONFIDENCE_THRESHOLD = 85;

function isHighConfidence(it: BatchPreviewItem): boolean {
  if (!it.matchedTargetTable) return false;
  if (it.matchReason === 'EXACT' || it.matchReason === 'PREFIX_NORM' || it.matchReason === 'COMMENT_EXACT') {
    return true;
  }
  return (it.matchScore ?? 0) >= HIGH_CONFIDENCE_THRESHOLD;
}

function getReasonPill(it: BatchPreviewItem): { label: string; tone: PillTone; tooltip: string } {
  if (it.alreadyMapped) {
    return { label: '已有任务', tone: 'neutral', tooltip: '该源表已在当前项目中配置过迁移任务（含单表/JOIN/UNION/自定义SQL）' };
  }
  if (it.ignored) {
    return { label: '无需迁移', tone: 'neutral', tooltip: '该源表已在「迁库盘点」中标记为无需迁移，已自动排除勾选' };
  }
  const score = it.matchScore ?? 0;
  const detail = it.matchDetail || '';
  switch (it.matchReason) {
    case 'EXACT':
      return { label: '同名精准', tone: 'green', tooltip: detail || '源表与目标表同名完全一致 (100%)' };
    case 'PREFIX_NORM':
      return {
        label: `规范匹配 ${score}%`,
        tone: 'blue',
        tooltip: detail || '去除前后缀、符号或缩写规范化后一致（高置信，已默认勾选）',
      };
    case 'COMMENT_EXACT':
      return {
        label: `注释精准 ${score}%`,
        tone: 'blue',
        tooltip: detail || '源表与目标表注释清洗后完全一致（高置信，已默认勾选）',
      };
    case 'COMBINED':
      return {
        label: `综合推荐 ${score}%`,
        tone: score >= HIGH_CONFIDENCE_THRESHOLD ? 'blue' : 'violet',
        tooltip: `${detail || '表名与表注释双重印证'}${score < HIGH_CONFIDENCE_THRESHOLD ? '（疑似推荐，请核对后勾选）' : ''}`,
      };
    case 'COMMENT_FUZZY':
      return {
        label: `注释相似 ${score}%`,
        tone: 'violet',
        tooltip: `${detail || '表注释模糊相似'}（疑似推荐，请人工核对后勾选）`,
      };
    case 'NAME_FUZZY':
      return {
        label: `表名模糊 ${score}%`,
        tone: 'amber',
        tooltip: `${detail || '表名分词/编辑距离相似'}（疑似推荐，请人工核对后勾选）`,
      };
    default:
      return {
        label: '未匹配',
        tone: 'neutral',
        tooltip:
          it.candidates && it.candidates.length > 0
            ? `未达自动匹配阈值，右侧下拉框已置顶 ${it.candidates.length} 个相近候选表`
            : '未找到相近目标表，请手动选择或先执行「结构迁移 DDL」建表',
      };
  }
}

export default function BatchGenerateModal({ open, project, onClose, onGenerated }: Props) {
  const [loading, setLoading] = useState(false);
  const [generating, setGenerating] = useState(false);
  const [items, setItems] = useState<BatchPreviewItem[]>([]);
  const [targetTables, setTargetTables] = useState<TableSummary[]>([]);
  const [targetOverrides, setTargetOverrides] = useState<Record<string, string>>({});
  const [selectedSources, setSelectedSources] = useState<string[]>([]);

  const [keyword, setKeyword] = useState('');
  const [onlyUnmapped, setOnlyUnmapped] = useState(true);
  const [tierFilter, setTierFilter] = useState<'ALL' | 'HIGH' | 'FUZZY' | 'UNMATCHED'>('ALL');
  const [writeMode, setWriteMode] = useState<string>('AUTO');
  const [preCleanMode, setPreCleanMode] = useState<string>('NONE');
  const [defaultNullFallback, setDefaultNullFallback] = useState<boolean>(true);
  const [activeRowKey, setActiveRowKey] = useState<string | null>(null);

  const loadPreview = async () => {
    setLoading(true);
    try {
      const res = await api.batchPreviewJobs(project.id);
      const list = res.items || [];
      setItems(list);
      setTargetTables(res.targetTables || []);
      const initMap: Record<string, string> = {};
      const autoSelected: string[] = [];
      list.forEach((it) => {
        if (it.matchedTargetTable) {
          initMap[it.sourceTable] = it.matchedTargetTable;
          // Auto-check high-confidence matches only; exclude already-mapped & ignored tables
          if (!it.alreadyMapped && !it.ignored && isHighConfidence(it)) {
            autoSelected.push(it.sourceTable);
          }
        }
      });
      setTargetOverrides(initMap);
      setSelectedSources(autoSelected);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '扫描整库表匹配关系失败');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    if (open) {
      setKeyword('');
      setTierFilter('ALL');
      setOnlyUnmapped(true);
      setWriteMode('AUTO');
      setPreCleanMode('NONE');
      setActiveRowKey(null);
      loadPreview();
    } else {
      setKeyword('');
      setTierFilter('ALL');
      setPreCleanMode('NONE');
      setActiveRowKey(null);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, project.id]);

  const baseTargetOptions = useMemo(() => buildTableSelectOptions(targetTables), [targetTables]);

  const targetOptionMap = useMemo(() => {
    const map = new Map<string, DualSelectOption>();
    baseTargetOptions.forEach((o) => map.set(o.value, o));
    return map;
  }, [baseTargetOptions]);

  const itemBySourceMap = useMemo(() => {
    const map = new Map<string, BatchPreviewItem>();
    items.forEach((it) => map.set(it.sourceTable, it));
    return map;
  }, [items]);

  // Compute Top-3 promoted target options lazily ONLY for the single row whose dropdown is currently open
  const activeRowTargetOptions = useMemo(() => {
    if (!activeRowKey) return null;
    const row = itemBySourceMap.get(activeRowKey);
    if (!row || !row.candidates || row.candidates.length === 0) return null;
    const promoted: DualSelectOption[] = [];
    const seen = new Set<string>();
    row.candidates.forEach((c) => {
      const base = targetOptionMap.get(c.tableName);
      seen.add(c.tableName);
      const suffix = base?.metaType ? ` · ${base.metaType}` : '';
      promoted.push({
        value: c.tableName,
        label: c.tableName,
        metaType: `★ 推荐 ${c.score}%${suffix}`,
        comment: c.comment || base?.comment,
        searchText: `${c.tableName} ${c.comment || base?.comment || ''} 推荐`.toLowerCase(),
      });
    });
    const rest = baseTargetOptions.filter((o) => !seen.has(o.value));
    return [...promoted, ...rest];
  }, [activeRowKey, itemBySourceMap, targetOptionMap, baseTargetOptions]);

  const stats = useMemo(() => {
    const unmapped = items.filter((it) => !it.alreadyMapped && !it.ignored);
    const high = unmapped.filter((it) => isHighConfidence(it));
    const fuzzy = unmapped.filter((it) => !!it.matchedTargetTable && !isHighConfidence(it));
    const none = unmapped.filter((it) => !it.matchedTargetTable);
    return {
      allUnmappedCount: unmapped.length,
      highCount: high.length,
      fuzzyCount: fuzzy.length,
      unmatchedCount: none.length,
      highTables: high.map((h) => h.sourceTable),
      fuzzyTables: fuzzy.map((f) => f.sourceTable),
    };
  }, [items]);

  const filteredItems = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    return items.filter((it) => {
      if (onlyUnmapped && (it.alreadyMapped || it.ignored)) return false;
      if (tierFilter !== 'ALL') {
        if (it.alreadyMapped || it.ignored) return false;
        if (tierFilter === 'HIGH' && !isHighConfidence(it)) return false;
        if (tierFilter === 'FUZZY' && !(!!it.matchedTargetTable && !isHighConfidence(it))) return false;
        if (tierFilter === 'UNMATCHED' && !!it.matchedTargetTable) return false;
      }
      if (!kw) return true;
      return (
        it.sourceTable.toLowerCase().includes(kw) ||
        (it.sourceComment || '').toLowerCase().includes(kw) ||
        (targetOverrides[it.sourceTable] || '').toLowerCase().includes(kw) ||
        (it.matchDetail || '').toLowerCase().includes(kw)
      );
    });
  }, [items, keyword, onlyUnmapped, tierFilter, targetOverrides]);

  const { duplicateTargets, duplicateTargetKeySet } = useMemo(() => {
    const counts = new Map<string, { display: string; count: number }>();
    selectedSources.forEach((src) => {
      const tgt = targetOverrides[src];
      if (!tgt) return;
      const key = tgt.toLowerCase();
      const prev = counts.get(key);
      if (prev) {
        prev.count += 1;
      } else {
        counts.set(key, { display: tgt, count: 1 });
      }
    });
    const dups: Array<{ key: string; display: string; count: number }> = [];
    const keySet = new Set<string>();
    counts.forEach((entry, key) => {
      if (entry.count > 1) {
        dups.push({ key, display: entry.display, count: entry.count });
        keySet.add(key);
      }
    });
    return { duplicateTargets: dups, duplicateTargetKeySet: keySet };
  }, [selectedSources, targetOverrides]);

  const selectedSourceSet = useMemo(() => new Set(selectedSources), [selectedSources]);

  const handleSelectFuzzyToo = () => {
    const toAdd = stats.fuzzyTables.filter((src) => !!targetOverrides[src]);
    if (toAdd.length === 0) return;
    setSelectedSources((prev) => Array.from(new Set([...prev, ...toAdd])));
    message.info(`已一并勾选 ${toAdd.length} 张疑似推荐表，请确认目标表映射无误`);
  };

  const handleSelectHighOnly = () => {
    const highValid = stats.highTables.filter((src) => !!targetOverrides[src]);
    setSelectedSources(highValid);
    message.info(`已仅保留勾选 ${highValid.length} 张高置信匹配表`);
  };

  const handleClearSelection = () => {
    setSelectedSources([]);
  };

  const handleGenerate = async () => {
    const validItems = selectedSources
      .map((src) => ({
        sourceTable: src,
        targetTable: targetOverrides[src] || '',
      }))
      .filter((x) => {
        const it = itemBySourceMap.get(x.sourceTable);
        return !!x.targetTable && !!it && !it.alreadyMapped && !it.ignored;
      });

    if (validItems.length === 0) {
      message.warning('请勾选至少一张已指定目标表的源表');
      return;
    }

    setGenerating(true);
    try {
      const res = await api.batchGenerateJobs(project.id, {
        items: validItems,
        writeMode,
        preCleanMode,
        batchSize: 5000,
        defaultNullFallback,
      });
      if (res.failedCount === 0 && (!res.warnings || res.warnings.length === 0)) {
        message.success(`整库批量生成完成：成功创建 ${res.createdCount} 个 1:1 映射任务（已自动完成智能字段配对）`);
      } else {
        Modal.warning({
          title: `批量生成完成：成功 ${res.createdCount} 个${res.failedCount > 0 ? `，失败 ${res.failedCount} 个` : ''}`,
          width: 620,
          content: (
            <Space direction="vertical" style={{ width: '100%', marginTop: 8 }} size={10}>
              {res.errors && res.errors.length > 0 && (
                <div>
                  <div style={{ fontWeight: 600, color: 'var(--status-red-text)', marginBottom: 4 }}>
                    失败明细（{res.errors.length}）：
                  </div>
                  <div
                    className="mono"
                    style={{
                      maxHeight: 180,
                      overflow: 'auto',
                      fontSize: 'var(--fs-xs)',
                      background: 'var(--bg-canvas)',
                      border: '1px solid var(--border-default)',
                      borderRadius: 6,
                      padding: '8px 10px',
                      lineHeight: 1.6,
                    }}
                  >
                    {res.errors.map((err, i) => (
                      <div key={i}>{err}</div>
                    ))}
                  </div>
                </div>
              )}
              {res.warnings && res.warnings.length > 0 && (
                <div>
                  <div style={{ fontWeight: 600, color: 'var(--status-amber-text)', marginBottom: 4 }}>
                    含模糊匹配字段提醒（建议执行前抽检，{res.warnings.length}）：
                  </div>
                  <div
                    className="mono"
                    style={{
                      maxHeight: 140,
                      overflow: 'auto',
                      fontSize: 'var(--fs-xs)',
                      background: 'var(--bg-canvas)',
                      border: '1px solid var(--border-default)',
                      borderRadius: 6,
                      padding: '8px 10px',
                      lineHeight: 1.6,
                    }}
                  >
                    {res.warnings.map((w, i) => (
                      <div key={i}>{w}</div>
                    ))}
                  </div>
                </div>
              )}
            </Space>
          ),
        });
      }
      onGenerated();
      onClose();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量生成任务失败');
    } finally {
      setGenerating(false);
    }
  };

  const validSelectedCount = useMemo(
    () =>
      selectedSources.filter((s) => {
        const it = itemBySourceMap.get(s);
        return !!targetOverrides[s] && !!it && !it.alreadyMapped && !it.ignored;
      }).length,
    [selectedSources, itemBySourceMap, targetOverrides]
  );

  const chipBtnStyle = (active: boolean): React.CSSProperties => ({
    padding: 0,
    border: 'none',
    background: 'transparent',
    cursor: 'pointer',
    borderRadius: 999,
    outline: active ? '2px solid var(--accent-blue)' : 'none',
    outlineOffset: 1,
    opacity: active ? 1 : 0.85,
  });

  return (
    <Modal
      title={
        <Space size={8} wrap>
          <Layers size={16} strokeWidth={1.8} />
          <span>整库一键批量建 1:1 映射任务</span>
          <StatusPill tone="neutral" mono>
            {project.sourceSchema} → {project.targetSchema}
          </StatusPill>
        </Space>
      }
      open={open}
      onCancel={onClose}
      style={{ top: 24 }}
      width="min(1000px, 94vw)"
      okText={`批量生成 ${validSelectedCount} 个任务`}
      okButtonProps={{
        loading: generating,
        disabled: validSelectedCount === 0,
        icon: <Sparkles size={13} strokeWidth={2} />,
      }}
      onOk={handleGenerate}
    >
      <Space direction="vertical" style={{ width: '100%' }} size={12}>
        <Alert
          type="info"
          showIcon
          message="已启用多维智能匹配（表名规范化 + 缩写/编辑距离模糊 + 中文表注释相似度，1:1 防冲突分配）：高置信（≥85%）已自动勾选，疑似推荐（60–84%）已填入候选但需核对后勾选；下拉框自动置顶 Top-3 相近表。若目标库尚未建表，请先点击「结构迁移 DDL」一键建表与索引。"
        />

        <Row gutter={16} align="middle">
          <Col span={7}>
            <Input
              allowClear
              placeholder="搜索源表名 / 注释 / 目标表名 / 匹配依据"
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
            />
          </Col>
          <Col span={5}>
            <Select
              style={{ width: '100%' }}
              value={writeMode}
              onChange={setWriteMode}
              options={[
                { value: 'AUTO', label: '写入模式：自动最优' },
                { value: 'UPSERT', label: '写入模式：主键冲突覆盖 (UPSERT)' },
                { value: 'SKIP_DUPLICATE', label: '写入模式：主键冲突跳过 (SKIP)' },
                { value: 'JDBC_BATCH', label: '写入模式：标准 JDBC 批量写' },
              ]}
            />
          </Col>
          <Col span={4}>
            <Select
              style={{ width: '100%' }}
              value={preCleanMode}
              onChange={setPreCleanMode}
              options={[
                { value: 'NONE', label: '写入前：保留追加' },
                { value: 'TRUNCATE', label: '写入前：清空目标表 (TRUNCATE)' },
              ]}
            />
          </Col>
          <Col span={8} style={{ textAlign: 'right' }}>
            <Space size={14}>
              <Tooltip title="开启后，目标表所有非空（非主键）列自动附带「空值按类型兜底」清洗规则：文本→空格、数值→0、布尔→false、日期→1970-01-01">
                <Space size={6}>
                  <Switch size="small" checked={defaultNullFallback} onChange={setDefaultNullFallback} />
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', whiteSpace: 'nowrap' }}>
                    非空列空值兜底
                  </span>
                </Space>
              </Tooltip>
              <Space size={6}>
                <Switch size="small" checked={onlyUnmapped} onChange={setOnlyUnmapped} />
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', whiteSpace: 'nowrap' }}>
                  仅看未建任务
                </span>
              </Space>
            </Space>
          </Col>
        </Row>

        {preCleanMode === 'TRUNCATE' && (
          <Alert
            type="error"
            showIcon
            message="高危策略提醒：已选择「写入前：清空目标表 (TRUNCATE)」，本次批量生成的所有任务在启动执行前都将清空对应目标表数据（不可回滚），请确认仅用于初始化或可重建环境！"
          />
        )}

        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            padding: '6px 10px',
            borderRadius: 8,
            background: 'var(--bg-canvas)',
            border: '1px solid var(--border-default)',
            flexWrap: 'wrap',
            gap: 8,
          }}
        >
          <Space size={8} wrap>
            <button
              type="button"
              style={chipBtnStyle(tierFilter === 'ALL')}
              onClick={() => setTierFilter('ALL')}
            >
              <StatusPill tone={tierFilter === 'ALL' ? 'blue' : 'neutral'} mono>
                全部 {onlyUnmapped ? stats.allUnmappedCount : items.length}
              </StatusPill>
            </button>
            <button
              type="button"
              style={chipBtnStyle(tierFilter === 'HIGH')}
              onClick={() => setTierFilter((prev) => (prev === 'HIGH' ? 'ALL' : 'HIGH'))}
            >
              <StatusPill tone="green" mono>
                高置信自动勾选 {stats.highCount}
              </StatusPill>
            </button>
            <button
              type="button"
              style={chipBtnStyle(tierFilter === 'FUZZY')}
              onClick={() => setTierFilter((prev) => (prev === 'FUZZY' ? 'ALL' : 'FUZZY'))}
            >
              <StatusPill tone={stats.fuzzyCount > 0 ? 'violet' : 'neutral'} mono>
                疑似推荐待核对 {stats.fuzzyCount}
              </StatusPill>
            </button>
            <button
              type="button"
              style={chipBtnStyle(tierFilter === 'UNMATCHED')}
              onClick={() => setTierFilter((prev) => (prev === 'UNMATCHED' ? 'ALL' : 'UNMATCHED'))}
            >
              <StatusPill tone="neutral" mono>
                未匹配 {stats.unmatchedCount}
              </StatusPill>
            </button>
          </Space>
          <Space size={10} wrap>
            {stats.highCount > 0 && (
              <Button size="small" type="link" style={{ padding: 0, height: 'auto' }} onClick={handleSelectHighOnly}>
                仅选高置信 ({stats.highCount})
              </Button>
            )}
            {stats.fuzzyCount > 0 && (
              <Button size="small" type="link" style={{ padding: 0, height: 'auto' }} onClick={handleSelectFuzzyToo}>
                一并勾选疑似推荐 ({stats.fuzzyCount})
              </Button>
            )}
            {selectedSources.length > 0 && (
              <Button size="small" type="link" style={{ padding: 0, height: 'auto' }} onClick={handleClearSelection}>
                清空勾选
              </Button>
            )}
          </Space>
        </div>

        {duplicateTargets.length > 0 && (
          <Alert
            type="warning"
            showIcon
            message={`检测到 ${duplicateTargets.length} 张目标表被多张已勾选的源表重复指向，请确认是否预期多表写入同一目标表（若需合并建议使用 N:1 纵向合并模式）。`}
            description={
              <Space size={6} wrap style={{ marginTop: 4 }}>
                {duplicateTargets.map((d) => (
                  <StatusPill key={d.key} tone="amber" mono>
                    {d.display} (×{d.count})
                  </StatusPill>
                ))}
              </Space>
            }
          />
        )}

        <Table
          size="small"
          rowKey="sourceTable"
          loading={loading}
          scroll={{ y: 'min(360px, calc(100vh - 430px))' }}
          pagination={{
            pageSize: 20,
            showSizeChanger: true,
            pageSizeOptions: [20, 50, 100],
            showTotal: (t) => `共 ${t.toLocaleString()} 张表`,
          }}
          dataSource={filteredItems}
          onRow={(r: BatchPreviewItem) => {
            const tgt = targetOverrides[r.sourceTable];
            const isDupRow =
              !!tgt &&
              selectedSourceSet.has(r.sourceTable) &&
              duplicateTargetKeySet.has(tgt.toLowerCase());
            return isDupRow
              ? { style: { background: 'var(--status-amber-soft)' } }
              : {};
          }}
          rowSelection={{
            selectedRowKeys: selectedSources,
            preserveSelectedRowKeys: true,
            onChange: (keys) => {
              const filtered = keys.map(String).filter((src) => {
                const it = itemBySourceMap.get(src);
                return !!it && !it.alreadyMapped && !it.ignored && !!targetOverrides[src];
              });
              setSelectedSources(filtered);
            },
            getCheckboxProps: (r: BatchPreviewItem) => ({
              disabled: r.alreadyMapped || !!r.ignored || !targetOverrides[r.sourceTable],
            }),
          }}
          columns={[
            {
              title: '源库表名',
              dataIndex: 'sourceTable',
              width: 240,
              render: (v: string, r: BatchPreviewItem) => (
                <div style={{ minWidth: 0 }}>
                  <div
                    className="mono"
                    title={v}
                    style={{
                      fontWeight: 600,
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                    }}
                  >
                    {v}
                  </div>
                  {r.sourceComment && (
                    <Tooltip title={r.sourceComment} placement="topLeft">
                      <div
                        style={{
                          fontSize: 'var(--fs-xs)',
                          color: 'var(--text-muted)',
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                        }}
                      >
                        {r.sourceComment}
                      </div>
                    </Tooltip>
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
              render: (v?: number) => (
                <span className="mono" style={{ color: 'var(--text-secondary)' }}>
                  {v !== undefined && v !== null ? v.toLocaleString() : '-'}
                </span>
              ),
            },
            {
              title: '智能匹配依据',
              dataIndex: 'matchReason',
              width: 146,
              render: (_: string, r: BatchPreviewItem) => {
                const pill = getReasonPill(r);
                return (
                  <Tooltip title={pill.tooltip} placement="topLeft">
                    <span>
                      <StatusPill tone={pill.tone} mono>
                        {pill.label}
                      </StatusPill>
                    </span>
                  </Tooltip>
                );
              },
            },
            {
              title: '目标库表名（Top-3 推荐置顶，可手动调整）',
              dataIndex: 'matchedTargetTable',
              render: (_: unknown, r: BatchPreviewItem) => {
                const currentTarget = targetOverrides[r.sourceTable];
                const isDup =
                  !!currentTarget &&
                  selectedSourceSet.has(r.sourceTable) &&
                  duplicateTargetKeySet.has(currentTarget.toLowerCase());
                return (
                  <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                    <Select
                      size="small"
                      allowClear
                      showSearch
                      disabled={r.alreadyMapped || !!r.ignored}
                      status={isDup ? 'warning' : undefined}
                      style={{ flex: 1, minWidth: 0 }}
                      placeholder="请选择目标表"
                      value={currentTarget}
                      filterOption={filterDualOption}
                      optionRender={renderDualOption}
                      onDropdownVisibleChange={(visible) =>
                        setActiveRowKey((prev) =>
                          visible ? r.sourceTable : prev === r.sourceTable ? null : prev
                        )
                      }
                      options={
                        activeRowKey === r.sourceTable && activeRowTargetOptions
                          ? activeRowTargetOptions
                          : baseTargetOptions
                      }
                      onChange={(val) => {
                        setTargetOverrides((prev) => {
                          const next = { ...prev };
                          if (val) next[r.sourceTable] = val;
                          else delete next[r.sourceTable];
                          return next;
                        });
                        if (val) {
                          if (!selectedSourceSet.has(r.sourceTable) && !r.alreadyMapped && !r.ignored) {
                            setSelectedSources((prev) => [...prev, r.sourceTable]);
                          }
                        } else {
                          setSelectedSources((prev) => prev.filter((s) => s !== r.sourceTable));
                        }
                      }}
                    />
                    {isDup && (
                      <Tooltip title="目标表与其它已勾选源表重复，请核对是否预期多表写入同表">
                        <span style={{ flexShrink: 0 }}>
                          <StatusPill tone="amber" dot>
                            目标重复
                          </StatusPill>
                        </span>
                      </Tooltip>
                    )}
                  </div>
                );
              },
            },
          ]}
        />
      </Space>
    </Modal>
  );
}
