import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Col,
  Drawer,
  Empty,
  Input,
  Radio,
  Row,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import { AlertTriangle, CheckCircle2, Copy, Hash, HelpCircle, Play, RefreshCw, Save, Sparkles } from 'lucide-react';
import { api } from '../../api/client';
import type {
  ColumnMeta,
  MigProject,
  TableSequenceConfig,
  TableSequenceEntry,
  TableSequencePreviewRes,
  TableSummary,
} from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import {
  buildColumnSelectOptions,
  buildTableSelectOptions,
  createTableLabelRender,
  filterDualOption,
  renderDualOption,
} from '../ui/MetaSelectOptions';
import { copyTextToClipboard } from '../../utils/clipboard';

interface Props {
  open: boolean;
  project: MigProject | null;
  zIndex?: number;
  onClose: () => void;
  onSaved?: (config: TableSequenceConfig, entries: TableSequenceEntry[]) => void;
}

const DEFAULT_CONFIG: TableSequenceConfig = {
  enabled: false,
  schema: '',
  tableName: '',
  codeColumn: '',
  valueColumn: '',
  prefixColumn: '',
  lengthColumn: '',
  valueMode: 'LAST_USED',
  autoSync: true,
};

function parseLocalTableSequenceConfig(globalConfigJson?: string): Partial<TableSequenceConfig> | null {
  if (!globalConfigJson) return null;
  try {
    const parsed = JSON.parse(globalConfigJson) as { tableSequence?: Partial<TableSequenceConfig> };
    if (parsed && parsed.tableSequence && typeof parsed.tableSequence === 'object') {
      return parsed.tableSequence;
    }
  } catch {
    // ignore invalid json
  }
  return null;
}

function guessColumn(columns: ColumnMeta[], patterns: RegExp[], excludeNames: string[] = []): string | undefined {
  const excluded = new Set(excludeNames.filter(Boolean).map((n) => n.toLowerCase()));
  for (const pat of patterns) {
    const hit = columns.find((c) => !excluded.has(c.name.toLowerCase()) && pat.test(c.name));
    if (hit) return hit.name;
  }
  return undefined;
}

const LONG_MAX_BIGINT = 9223372036854775807n;
const MAX_SAFE_BIGINT = BigInt(Number.MAX_SAFE_INTEGER);
const MIN_SAFE_BIGINT = BigInt(Number.MIN_SAFE_INTEGER);

type SeqColumnFieldKey = 'codeColumn' | 'valueColumn' | 'prefixColumn' | 'lengthColumn';

const SEQ_COLUMN_FIELD_LABELS: Record<SeqColumnFieldKey, string> = {
  codeColumn: '序列编码列',
  valueColumn: '当前值列',
  prefixColumn: '前缀列',
  lengthColumn: '编码位数列',
};

function detectSeqColumnConflicts(cfg: TableSequenceConfig): {
  conflictingFields: Set<SeqColumnFieldKey>;
  messages: string[];
} {
  const byCol = new Map<string, Array<{ key: SeqColumnFieldKey; label: string; raw: string }>>();
  const keys: SeqColumnFieldKey[] = ['codeColumn', 'valueColumn', 'prefixColumn', 'lengthColumn'];
  for (const key of keys) {
    const raw = (cfg[key] || '').trim();
    if (!raw) continue;
    const lower = raw.toLowerCase();
    const list = byCol.get(lower) || [];
    list.push({ key, label: SEQ_COLUMN_FIELD_LABELS[key], raw });
    byCol.set(lower, list);
  }
  const conflictingFields = new Set<SeqColumnFieldKey>();
  const messages: string[] = [];
  for (const group of byCol.values()) {
    if (group.length > 1) {
      group.forEach((g) => conflictingFields.add(g.key));
      const labels = group.map((g) => `「${g.label}」`).join('、');
      messages.push(`${labels} 不能同时选择同一列（${group[0].raw}）`);
    }
  }
  return { conflictingFields, messages };
}

function parseSeqBigInt(val: number | string | null | undefined): bigint | null {
  if (val === null || val === undefined) return null;
  if (typeof val === 'number') {
    if (!Number.isFinite(val)) return null;
    return BigInt(Math.trunc(val));
  }
  const trimmed = String(val).trim();
  if (!trimmed) return null;
  if (/^-?\d+$/.test(trimmed)) {
    try {
      return BigInt(trimmed);
    } catch {
      return null;
    }
  }
  return null;
}

function toSeqNumberOrString(val: bigint): number | string {
  if (val <= MAX_SAFE_BIGINT && val >= MIN_SAFE_BIGINT) {
    return Number(val);
  }
  return val.toString();
}

function computeNextSeqBigInt(
  item: TableSequenceEntry,
  targetMode: TableSequenceConfig['valueMode'],
  sourceMode?: TableSequenceConfig['valueMode']
): bigint {
  // If preview came back in the exact same valueMode, trust server nextPreview directly
  if (sourceMode && sourceMode === targetMode) {
    const serverNext = parseSeqBigInt(item.nextPreview);
    if (serverNext !== null) return serverNext;
  }
  // Backend NULL rows start at 1 under both LAST_USED and NEXT_VALUE
  const isNullVal =
    Boolean(item.currentValueNull) ||
    item.currentValue === null ||
    item.currentValue === undefined ||
    String(item.currentValue).trim() === '';
  if (isNullVal) {
    return 1n;
  }
  const cur = parseSeqBigInt(item.currentValue);
  if (cur === null) {
    return 1n;
  }
  // In LAST_USED mode, backend maps DB NULL -> currentValue=0 (nextPreview=1).
  // When switching locally to NEXT_VALUE, avoid mis-estimating such 0/NULL rows as 0.
  if (targetMode === 'NEXT_VALUE') {
    if (sourceMode === 'LAST_USED' && cur === 0n) {
      return 1n;
    }
    return cur;
  }
  return cur >= LONG_MAX_BIGINT ? LONG_MAX_BIGINT : cur + 1n;
}

function formatSeqPreview(
  prefix: string | undefined,
  val: number | string | bigint | null | undefined,
  codeLength?: number | null
): string {
  const safePrefix = (prefix || '').trim();
  const bi = typeof val === 'bigint' ? val : parseSeqBigInt(val);
  const raw = bi !== null ? bi.toString() : String(val ?? '');
  const width =
    typeof codeLength === 'number' && Number.isFinite(codeLength)
      ? Math.max(0, Math.floor(codeLength))
      : 0;
  if (width <= 0 || raw.length >= width) {
    return `${safePrefix}${raw}`;
  }
  if (raw.startsWith('-')) {
    const zeros = '0'.repeat(Math.max(0, width - raw.length));
    return `${safePrefix}-${zeros}${raw.slice(1)}`;
  }
  const zeros = '0'.repeat(Math.max(0, width - raw.length));
  return `${safePrefix}${zeros}${raw}`;
}

export default function TableSequenceModal({ open, project, zIndex = 1120, onClose, onSaved }: Props) {
  const [config, setConfig] = useState<TableSequenceConfig>(DEFAULT_CONFIG);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [missingRequiredFields, setMissingRequiredFields] = useState<Set<'tableName' | 'codeColumn' | 'valueColumn'>>(
    () => new Set()
  );

  const [targetTables, setTargetTables] = useState<TableSummary[]>([]);
  const [tablesLoading, setTablesLoading] = useState(false);
  const [tableColumns, setTableColumns] = useState<ColumnMeta[]>([]);
  const [columnsLoading, setColumnsLoading] = useState(false);
  const tablesReqSeqRef = useRef(0);
  const columnsReqSeqRef = useRef(0);
  const globalConfigJsonRef = useRef<string | undefined>(project?.globalConfigJson);
  globalConfigJsonRef.current = project?.globalConfigJson;

  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewRes, setPreviewRes] = useState<TableSequencePreviewRes | null>(null);
  const [previewStale, setPreviewStale] = useState(false);
  const [codeFilter, setCodeFilter] = useState('');

  const resolvedSchema = useMemo(
    () => (config.schema?.trim() || project?.targetSchema || ''),
    [config.schema, project?.targetSchema]
  );

  const columnConflictState = useMemo(() => detectSeqColumnConflicts(config), [config]);
  const hasColumnConflict = columnConflictState.messages.length > 0;

  const tableSelectOptions = useMemo(() => buildTableSelectOptions(targetTables), [targetTables]);
  const tableCommentMap = useMemo(() => {
    const map: Record<string, string> = {};
    targetTables.forEach((t) => {
      if (t.tableName && t.comment) {
        map[t.tableName.toLowerCase()] = t.comment;
      }
    });
    return map;
  }, [targetTables]);
  const tableLabelRender = useMemo(() => createTableLabelRender(tableCommentMap), [tableCommentMap]);

  const columnSelectOptions = useMemo(
    () =>
      buildColumnSelectOptions(
        tableColumns.map((c) => ({
          value: c.name,
          displayName: c.name,
          nativeType: c.nativeType,
          canonicalType: c.canonicalType,
          length: c.length,
          precision: c.precision,
          scale: c.scale,
          nullable: c.nullable,
          primaryKey: c.primaryKey,
          comment: c.comment,
        }))
      ),
    [tableColumns]
  );

  const loadTargetTables = useCallback(
    async (schemaName: string, forceRefresh = false) => {
      if (!project?.targetDsId) return;
      const reqSeq = ++tablesReqSeqRef.current;
      setTablesLoading(true);
      try {
        const list = await api.listTables(project.targetDsId, schemaName || project.targetSchema, forceRefresh);
        if (reqSeq !== tablesReqSeqRef.current) return;
        setTargetTables(list || []);
      } catch {
        if (reqSeq !== tablesReqSeqRef.current) return;
        setTargetTables([]);
      } finally {
        if (reqSeq === tablesReqSeqRef.current) {
          setTablesLoading(false);
        }
      }
    },
    [project?.targetDsId, project?.targetSchema]
  );

  const loadColumnsForTable = useCallback(
    async (schemaName: string, tableName: string, autoFillEmpty: boolean) => {
      if (!project?.targetDsId || !tableName.trim()) {
        columnsReqSeqRef.current += 1;
        setTableColumns([]);
        return;
      }
      const reqSeq = ++columnsReqSeqRef.current;
      setColumnsLoading(true);
      try {
        const meta = await api.inspectTable(project.targetDsId, tableName.trim(), schemaName || project.targetSchema);
        if (reqSeq !== columnsReqSeqRef.current) return;
        const cols = meta?.columns || [];
        setTableColumns(cols);
        if (autoFillEmpty && cols.length > 0) {
          setConfig((prev) => {
            if ((prev.tableName || '').trim() !== tableName.trim()) {
              return prev;
            }
            let nextCode = prev.codeColumn || '';
            let nextVal = prev.valueColumn || '';
            let nextPrefix = prev.prefixColumn || '';
            let nextLength = prev.lengthColumn || '';
            if (!nextCode) {
              nextCode =
                guessColumn(cols, [
                  /^(seq_?)?(code|key|name|type|biz_?code|table_?name)$/i,
                  /(code|key|name)/i,
                ]) || '';
            }
            if (!nextVal) {
              nextVal =
                guessColumn(
                  cols,
                  [
                    /^(cur|curr|current|next|last|seq|max)_?(val|value|num|no|id|seq)$/i,
                    /(val|value|num|no|seq|curr|next)/i,
                  ],
                  [nextCode]
                ) || '';
            }
            if (!nextPrefix) {
              nextPrefix =
                guessColumn(
                  cols,
                  [
                    /^(seq_?|code_?|biz_?)?(prefix|pre_?fix|head|pre)$/i,
                    /(prefix|pre_?fix)/i,
                  ],
                  [nextCode, nextVal]
                ) || '';
            }
            if (!nextLength) {
              nextLength =
                guessColumn(
                  cols,
                  [
                    /^(seq_?|code_?|num_?|pad_?)?(len|length|width|digits?|bit_?len|size)$/i,
                    /(length|pad_?width|digits?|_len$|len_)/i,
                  ],
                  [nextCode, nextVal, nextPrefix]
                ) || '';
            }
            return {
              ...prev,
              codeColumn: nextCode,
              valueColumn: nextVal,
              prefixColumn: nextPrefix,
              lengthColumn: nextLength,
            };
          });
        }
      } catch {
        if (reqSeq !== columnsReqSeqRef.current) return;
        setTableColumns([]);
      } finally {
        if (reqSeq === columnsReqSeqRef.current) {
          setColumnsLoading(false);
        }
      }
    },
    [project?.targetDsId, project?.targetSchema]
  );

  const runPreview = useCallback(
    async (draft: TableSequenceConfig, silent = false) => {
      if (!project?.id) return null;
      if (!draft.tableName?.trim() || !draft.codeColumn?.trim() || !draft.valueColumn?.trim()) {
        if (!silent) {
          const missing = new Set<'tableName' | 'codeColumn' | 'valueColumn'>();
          if (!draft.tableName?.trim()) missing.add('tableName');
          if (!draft.codeColumn?.trim()) missing.add('codeColumn');
          if (!draft.valueColumn?.trim()) missing.add('valueColumn');
          setMissingRequiredFields(missing);
          message.warning('请先选择序列表、序列编码列与当前值列');
        }
        return null;
      }
      const conflicts = detectSeqColumnConflicts(draft);
      if (conflicts.messages.length > 0) {
        if (!silent) message.error(`字段配置冲突：${conflicts.messages.join('；')}`);
        return null;
      }
      setPreviewLoading(true);
      try {
        const res = await api.previewTableSequence(project.id, draft);
        setPreviewRes(res);
        setPreviewStale(false);
        if (!silent) {
          if (res.valid) {
            if ((res.invalidRowCount ?? 0) > 0) {
              message.warning(
                res.message?.includes('跳过')
                  ? res.message
                  : `${res.message}（已跳过 ${res.invalidRowCount} 行非整数记录）`
              );
            } else {
              message.success(res.message);
            }
          } else {
            message.error(res.message || '序列表预览失败');
          }
        }
        return res;
      } catch (e: unknown) {
        const msg = e instanceof Error ? e.message : '预览序列表失败';
        const errRes: TableSequencePreviewRes = {
          valid: false,
          message: msg,
          totalCount: 0,
          truncated: false,
          entries: [],
        };
        setPreviewRes(errRes);
        setPreviewStale(false);
        if (!silent) message.error(msg);
        return errRes;
      } finally {
        setPreviewLoading(false);
      }
    },
    [project?.id]
  );

  useEffect(() => {
    if (!open || !project?.id) return;
    let cancelled = false;

    const localCfg = parseLocalTableSequenceConfig(globalConfigJsonRef.current);
    const initialConfig: TableSequenceConfig = localCfg
      ? {
          ...DEFAULT_CONFIG,
          ...localCfg,
          valueMode: localCfg.valueMode === 'NEXT_VALUE' ? 'NEXT_VALUE' : 'LAST_USED',
          autoSync: localCfg.autoSync !== false,
        }
      : DEFAULT_CONFIG;
    const initialSchema = (initialConfig.schema || '').trim() || project.targetSchema || '';
    const initialTable = (initialConfig.tableName || '').trim();

    setLoading(true);
    setConfig(initialConfig);
    setTargetTables([]);
    setTableColumns([]);
    setPreviewRes(null);
    setPreviewStale(false);
    setCodeFilter('');
    setMissingRequiredFields(new Set());

    // Launch target table list and known table column inspection in parallel with getTableSequenceConfig
    void loadTargetTables(initialSchema, false);
    if (initialTable) {
      void loadColumnsForTable(initialSchema, initialTable, false);
    }

    api
      .getTableSequenceConfig(project.id)
      .then((cfg) => {
        if (cancelled) return;
        const normalized: TableSequenceConfig = {
          ...DEFAULT_CONFIG,
          ...cfg,
          valueMode: cfg?.valueMode === 'NEXT_VALUE' ? 'NEXT_VALUE' : 'LAST_USED',
          autoSync: cfg?.autoSync !== false,
        };
        setConfig(normalized);
        const effSchema = (normalized.schema || '').trim() || project.targetSchema || '';
        const effTable = (normalized.tableName || '').trim();
        const schemaChanged = effSchema.toLowerCase() !== initialSchema.toLowerCase();
        const tableChanged = effTable.toLowerCase() !== initialTable.toLowerCase();

        if (schemaChanged) {
          void loadTargetTables(effSchema, false);
        }
        if (effTable) {
          if (schemaChanged || tableChanged) {
            void loadColumnsForTable(effSchema, effTable, false);
          }
          if (normalized.codeColumn?.trim() && normalized.valueColumn?.trim()) {
            void runPreview(normalized, true);
          }
        } else {
          columnsReqSeqRef.current += 1;
          setTableColumns([]);
        }
      })
      .catch((e: unknown) => {
        if (!cancelled) {
          message.error(e instanceof Error ? e.message : '加载业务序列表配置失败');
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });

    return () => {
      cancelled = true;
    };
  }, [open, project?.id, project?.targetSchema, loadTargetTables, loadColumnsForTable, runPreview]);

  const handleTableChange = (tbl: string) => {
    setPreviewRes(null);
    setPreviewStale(true);
    if (tbl) {
      setMissingRequiredFields((prev) => {
        if (!prev.has('tableName')) return prev;
        const next = new Set(prev);
        next.delete('tableName');
        return next;
      });
    }
    setConfig((prev) => ({
      ...prev,
      enabled: tbl ? true : prev.enabled,
      tableName: tbl || '',
      codeColumn: '',
      valueColumn: '',
      prefixColumn: '',
      lengthColumn: '',
    }));
    if (tbl) {
      void loadColumnsForTable(resolvedSchema, tbl, true);
    } else {
      setTableColumns([]);
    }
  };

  const hasPrefixCol = Boolean(config.prefixColumn?.trim() || previewRes?.prefixColumn?.trim());
  const hasLengthCol = Boolean(config.lengthColumn?.trim() || previewRes?.lengthColumn?.trim());
  const valueModeChangedSincePreview = Boolean(
    previewRes?.valid && previewRes.valueMode && previewRes.valueMode !== config.valueMode
  );

  const computedEntries = useMemo<TableSequenceEntry[]>(() => {
    const list = previewRes?.entries || [];
    return list.map((item) => {
      const nextBig = computeNextSeqBigInt(item, config.valueMode, previewRes?.valueMode);
      const nextVal = toSeqNumberOrString(nextBig);
      return {
        ...item,
        nextPreview: nextVal,
        formattedNextPreview: formatSeqPreview(item.prefix, nextBig, item.codeLength),
      };
    });
  }, [previewRes?.entries, previewRes?.valueMode, config.valueMode]);

  const handleSave = async () => {
    if (!project?.id) return;
    if (config.enabled) {
      const missing = new Set<'tableName' | 'codeColumn' | 'valueColumn'>();
      if (!config.tableName?.trim()) missing.add('tableName');
      if (!config.codeColumn?.trim()) missing.add('codeColumn');
      if (!config.valueColumn?.trim()) missing.add('valueColumn');
      if (missing.size > 0) {
        setMissingRequiredFields(missing);
        const missingLabels: string[] = [];
        if (missing.has('tableName')) missingLabels.push('新库序列表');
        if (missing.has('codeColumn')) missingLabels.push('序列编码列');
        if (missing.has('valueColumn')) missingLabels.push('当前值列');
        message.warning(`启用后请先补全必填项：${missingLabels.join('、')}`);
        return;
      }
      setMissingRequiredFields(new Set());
      if (hasColumnConflict) {
        message.error(`请先修正列配置冲突：${columnConflictState.messages.join('；')}`);
        return;
      }
    } else {
      setMissingRequiredFields(new Set());
    }
    setSaving(true);
    try {
      const saved = await api.saveTableSequenceConfig(project.id, config);
      setConfig(saved);
      let entries: TableSequenceEntry[] = [];
      let previewWarningMsg: string | null = null;
      if (saved.enabled && saved.tableName && saved.codeColumn && saved.valueColumn) {
        const needsRePreview =
          previewStale ||
          !previewRes?.valid ||
          (Boolean(previewRes.valueMode) && previewRes.valueMode !== saved.valueMode);
        if (!needsRePreview && previewRes?.valid) {
          entries = computedEntries;
        } else {
          const res = await runPreview(saved, true);
          if (res?.valid) {
            entries = (res.entries || []).map((item) => {
              const nextBig = computeNextSeqBigInt(item, saved.valueMode, res.valueMode);
              const nextVal = toSeqNumberOrString(nextBig);
              return {
                ...item,
                nextPreview: nextVal,
                formattedNextPreview: formatSeqPreview(item.prefix, nextBig, item.codeLength),
              };
            });
          } else {
            previewWarningMsg = res?.message || '序列表实时预览校验未通过，请稍后重新测试连接';
          }
        }
      }
      if (previewWarningMsg) {
        message.warning(`业务序列表配置已保存，但实时校验未通过：${previewWarningMsg}`);
      } else {
        message.success(
          saved.enabled
            ? '业务序列表配置已保存，可在任意映射公式中使用 tableSeq(...)'
            : '已关闭业务序列表配置'
        );
      }
      onSaved?.(saved, entries);
      onClose();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '保存业务序列表配置失败');
    } finally {
      setSaving(false);
    }
  };

  const filteredEntries = useMemo(() => {
    const q = codeFilter.trim().toLowerCase();
    if (!q) return computedEntries;
    return computedEntries.filter((item) => item.code.toLowerCase().includes(q));
  }, [computedEntries, codeFilter]);

  const handleCopyExpr = async (expr: string) => {
    const ok = await copyTextToClipboard(expr);
    if (ok) {
      message.success(`已复制公式：${expr}`);
    } else {
      message.warning('复制失败，请手工选中复制');
    }
  };

  return (
    <Drawer
      title={
        <Space size={8}>
          <Hash size={16} strokeWidth={2} color="var(--brand-primary)" />
          <span>业务序列表配置</span>
          <StatusPill tone={config.enabled ? 'green' : 'neutral'} dot={config.enabled}>
            {config.enabled ? '已启用' : '未启用'}
          </StatusPill>
        </Space>
      }
      open={open}
      onClose={onClose}
      width="min(860px, 94vw)"
      zIndex={zIndex}
      destroyOnHidden={false}
      extra={
        <Space size={8}>
          <Button onClick={onClose}>取消</Button>
          <Button
            type="primary"
            icon={<Save size={14} strokeWidth={1.9} />}
            loading={saving}
            onClick={handleSave}
          >
            保存配置
          </Button>
        </Space>
      }
    >
      <Spin spinning={loading}>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <Alert
            type="info"
            showIcon
            icon={<Sparkles size={15} strokeWidth={1.9} />}
            message="一次登记，全项目复用：支持静态前缀 + 编码位数自动补零 + 迁完自动回写"
            description={
              <div style={{ fontSize: 'var(--fs-xs)', lineHeight: 1.65 }}>
                选定新库公共序列表并配置可选的「前缀列」「编码位数列」后，映射公式直接写{' '}
                <span className="code-inline">tableSeq(&apos;BIZ_ORDER&apos;)</span>{' '}
                即可自动输出如 <span className="mono">ORD000001</span>（无需再外包 <span className="code-inline">concat</span>）：迁移时自动连续取号，迁完自动回写最新数字序号；试跑预览只读不改动序列表。
              </div>
            }
          />

          <div className="form-section-group">
            <div className="form-section-title">1. 基础开关与目标序列表</div>
            <Row gutter={[16, 12]} align="middle" style={{ marginBottom: 12 }}>
              <Col span={12}>
                <Space size={10}>
                  <Switch
                    checked={config.enabled}
                    onChange={(v) => {
                      if (!v) setMissingRequiredFields(new Set());
                      setConfig((prev) => ({ ...prev, enabled: v }));
                    }}
                  />
                  <span style={{ fontWeight: 550, color: 'var(--text-primary)' }}>
                    启用项目业务序列表（<span className="mono">tableSeq</span>）
                  </span>
                </Space>
              </Col>
              <Col span={12}>
                <Space size={10}>
                  <Switch
                    checked={config.autoSync}
                    disabled={!config.enabled}
                    onChange={(v) => setConfig((prev) => ({ ...prev, autoSync: v }))}
                  />
                  <Tooltip title="开启后，任务所有分片成功落库时自动执行单调 UPDATE 将最新值写回新库序列表；Dry-Run 试跑绝不回写">
                    <span style={{ color: 'var(--text-secondary)' }}>迁移成功后自动回写序列表</span>
                  </Tooltip>
                </Space>
              </Col>
            </Row>

            <Row gutter={16}>
              <Col span={8}>
                <div
                  style={{
                    minHeight: 22,
                    display: 'flex',
                    alignItems: 'center',
                    gap: 4,
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                    whiteSpace: 'nowrap',
                  }}
                >
                  <span>目标 Schema</span>
                  <Tooltip title="留空则默认使用项目目标库 Schema">
                    <HelpCircle size={12} style={{ color: 'var(--text-subtle)' }} />
                  </Tooltip>
                </div>
                <Input
                  className="mono"
                  placeholder={project?.targetSchema ? `默认：${project.targetSchema}` : '留空默认项目目标库 Schema'}
                  value={config.schema || ''}
                  onChange={(e) => {
                    const nextSchema = e.target.value;
                    setConfig((prev) => ({ ...prev, schema: nextSchema }));
                    setPreviewRes(null);
                    setPreviewStale(true);
                  }}
                  onBlur={() => void loadTargetTables(config.schema?.trim() || project?.targetSchema || '', false)}
                />
              </Col>
              <Col span={16}>
                <div
                  style={{
                    minHeight: 22,
                    display: 'flex',
                    justifyContent: 'space-between',
                    alignItems: 'center',
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  <span>新库序列表名 *</span>
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, height: 20, lineHeight: '20px', fontSize: 'var(--fs-xs)' }}
                    icon={<RefreshCw size={11} />}
                    loading={tablesLoading}
                    onClick={() => void loadTargetTables(resolvedSchema, true)}
                  >
                    刷新表清单
                  </Button>
                </div>
                <Select
                  showSearch
                  allowClear
                  className="mono"
                  status={missingRequiredFields.has('tableName') ? 'error' : undefined}
                  style={{ width: '100%' }}
                  loading={tablesLoading}
                  placeholder="选择目标库中的公共序列表（如 SYS_SEQ_TABLE）"
                  value={config.tableName || undefined}
                  onChange={(v) => handleTableChange(v || '')}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  labelRender={tableLabelRender}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 340, maxWidth: 480 } } }}
                  options={tableSelectOptions}
                />
                {missingRequiredFields.has('tableName') && (
                  <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--status-red-text)', marginTop: 4 }}>
                    请选择新库序列表
                  </div>
                )}
              </Col>
            </Row>

            <Row gutter={16} style={{ marginTop: 12 }}>
              <Col span={12}>
                <div
                  style={{
                    minHeight: 22,
                    display: 'flex',
                    alignItems: 'center',
                    gap: 4,
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  <span>序列编码列 *</span>
                  <Tooltip title="区分不同业务表/序列类型的编码列（如 SEQ_CODE）">
                    <HelpCircle size={12} style={{ color: 'var(--text-subtle)' }} />
                  </Tooltip>
                </div>
                <Select
                  showSearch
                  allowClear
                  className="mono"
                  status={
                    columnConflictState.conflictingFields.has('codeColumn') ||
                    missingRequiredFields.has('codeColumn')
                      ? 'error'
                      : undefined
                  }
                  style={{ width: '100%' }}
                  loading={columnsLoading}
                  placeholder="选择编码列（如 SEQ_CODE）"
                  value={config.codeColumn || undefined}
                  onChange={(v) => {
                    if (v) {
                      setMissingRequiredFields((prev) => {
                        if (!prev.has('codeColumn')) return prev;
                        const next = new Set(prev);
                        next.delete('codeColumn');
                        return next;
                      });
                    }
                    setConfig((prev) => ({ ...prev, codeColumn: v || '' }));
                    setPreviewRes(null);
                    setPreviewStale(true);
                  }}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 320, maxWidth: 460 } } }}
                  options={columnSelectOptions}
                />
                {missingRequiredFields.has('codeColumn') && (
                  <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--status-red-text)', marginTop: 4 }}>
                    请选择序列编码列
                  </div>
                )}
              </Col>
              <Col span={12}>
                <div
                  style={{
                    minHeight: 22,
                    display: 'flex',
                    alignItems: 'center',
                    gap: 4,
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  <span>当前值列 *</span>
                  <Tooltip title="存储数字序号的列，迁移完成后自动将最新数字值回写到此列（如 CUR_VAL）">
                    <HelpCircle size={12} style={{ color: 'var(--text-subtle)' }} />
                  </Tooltip>
                </div>
                <Select
                  showSearch
                  allowClear
                  className="mono"
                  status={
                    columnConflictState.conflictingFields.has('valueColumn') ||
                    missingRequiredFields.has('valueColumn')
                      ? 'error'
                      : undefined
                  }
                  style={{ width: '100%' }}
                  loading={columnsLoading}
                  placeholder="选择数值列（如 CUR_VAL）"
                  value={config.valueColumn || undefined}
                  onChange={(v) => {
                    if (v) {
                      setMissingRequiredFields((prev) => {
                        if (!prev.has('valueColumn')) return prev;
                        const next = new Set(prev);
                        next.delete('valueColumn');
                        return next;
                      });
                    }
                    setConfig((prev) => ({ ...prev, valueColumn: v || '' }));
                    setPreviewRes(null);
                    setPreviewStale(true);
                  }}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 320, maxWidth: 460 } } }}
                  options={columnSelectOptions}
                />
                {missingRequiredFields.has('valueColumn') && (
                  <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--status-red-text)', marginTop: 4 }}>
                    请选择当前值列
                  </div>
                )}
              </Col>
            </Row>

            <Row gutter={16} style={{ marginTop: 12 }}>
              <Col span={12}>
                <div
                  style={{
                    minHeight: 22,
                    display: 'flex',
                    alignItems: 'center',
                    gap: 4,
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  <span>前缀列（可选）</span>
                  <Tooltip title="存储固定静态前缀的列（如 SEQ_PREFIX）；配置后 tableSeq('CODE') 会自动拼在补零序号前，该行值为空则不拼前缀">
                    <HelpCircle size={12} style={{ color: 'var(--text-subtle)' }} />
                  </Tooltip>
                </div>
                <Select
                  showSearch
                  allowClear
                  className="mono"
                  status={columnConflictState.conflictingFields.has('prefixColumn') ? 'error' : undefined}
                  style={{ width: '100%' }}
                  loading={columnsLoading}
                  placeholder="不选则不自动拼接前缀（如 SEQ_PREFIX）"
                  value={config.prefixColumn || undefined}
                  onChange={(v) => {
                    setConfig((prev) => ({ ...prev, prefixColumn: v || '' }));
                    setPreviewRes(null);
                    setPreviewStale(true);
                  }}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 320, maxWidth: 460 } } }}
                  options={columnSelectOptions}
                />
              </Col>
              <Col span={12}>
                <div
                  style={{
                    minHeight: 22,
                    display: 'flex',
                    alignItems: 'center',
                    gap: 4,
                    fontSize: 'var(--fs-xs)',
                    color: 'var(--text-secondary)',
                    marginBottom: 4,
                  }}
                >
                  <span>编码位数列（可选）</span>
                  <Tooltip title="纯数字序号部分的左补零位数列（如 SEQ_LEN=6 时，1 -> 000001，500 -> 000500；超长不截断）">
                    <HelpCircle size={12} style={{ color: 'var(--text-subtle)' }} />
                  </Tooltip>
                </div>
                <Select
                  showSearch
                  allowClear
                  className="mono"
                  status={columnConflictState.conflictingFields.has('lengthColumn') ? 'error' : undefined}
                  style={{ width: '100%' }}
                  loading={columnsLoading}
                  placeholder="不选则不自动补零（如 SEQ_LEN）"
                  value={config.lengthColumn || undefined}
                  onChange={(v) => {
                    setConfig((prev) => ({ ...prev, lengthColumn: v || '' }));
                    setPreviewRes(null);
                    setPreviewStale(true);
                  }}
                  filterOption={filterDualOption}
                  optionRender={renderDualOption}
                  popupMatchSelectWidth={false}
                  styles={{ popup: { root: { minWidth: 320, maxWidth: 460 } } }}
                  options={columnSelectOptions}
                />
              </Col>
            </Row>

            {hasColumnConflict && (
              <Alert
                type="error"
                showIcon
                style={{ marginTop: 12 }}
                message="检测到字段选择冲突"
                description={
                  <div style={{ fontSize: 'var(--fs-xs)' }}>
                    {columnConflictState.messages.join('；')}。请为各个角色选择互不相同的列后再预览或保存。
                  </div>
                }
              />
            )}

            <div style={{ marginTop: 14 }}>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', marginBottom: 6 }}>
                表内当前值语义
              </div>
              <Radio.Group
                value={config.valueMode}
                onChange={(e) => setConfig((prev) => ({ ...prev, valueMode: e.target.value }))}
              >
                <Space direction="vertical" size={4}>
                  <Radio value="LAST_USED">
                    <span>
                      <strong>已用最大值</strong>（默认：如当前为 <span className="mono">1000</span>，首条取{' '}
                      <span className="mono">1001</span>，迁入 50 条后回写 <span className="mono">1050</span>）
                    </span>
                  </Radio>
                  <Radio value="NEXT_VALUE">
                    <span>
                      <strong>下一个待发值</strong>（如当前为 <span className="mono">1001</span>，首条直接取{' '}
                      <span className="mono">1001</span>，迁入 50 条后回写 <span className="mono">1051</span>）
                    </span>
                  </Radio>
                </Space>
              </Radio.Group>
            </div>
          </div>

          <div className="form-section-group">
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                marginBottom: 10,
              }}
            >
              <div className="form-section-title" style={{ marginBottom: 0 }}>
                2. 实时连接校验与可用序列编码预览
              </div>
              <Space size={8}>
                <Input
                  size="small"
                  allowClear
                  placeholder="筛选序列编码..."
                  style={{ width: 170 }}
                  value={codeFilter}
                  onChange={(e) => setCodeFilter(e.target.value)}
                />
                <Button
                  size="small"
                  icon={<Play size={12} strokeWidth={2} />}
                  loading={previewLoading}
                  onClick={() => void runPreview(config, false)}
                >
                  测试并预览序列表
                </Button>
              </Space>
            </div>

            {previewStale && !previewRes && (
              <Alert
                type="warning"
                showIcon
                icon={<AlertTriangle size={14} />}
                message="序列表或字段配置已变更，请点击右上角「测试并预览序列表」重新校验连接"
                style={{ marginBottom: 10 }}
              />
            )}

            {previewRes && (
              <Alert
                type={
                  !previewRes.valid
                    ? 'error'
                    : (previewRes.invalidRowCount ?? 0) > 0
                      ? 'warning'
                      : 'success'
                }
                showIcon
                icon={
                  !previewRes.valid
                    ? undefined
                    : (previewRes.invalidRowCount ?? 0) > 0
                      ? <AlertTriangle size={14} />
                      : <CheckCircle2 size={14} />
                }
                message={previewRes.message}
                description={
                  previewRes.valid && (previewRes.invalidRowCount ?? 0) > 0 ? (
                    <span style={{ fontSize: 'var(--fs-xs)' }}>
                      检测到 <span className="mono">{previewRes.invalidRowCount}</span> 行当前值或编码位数无效，已自动跳过；请核对「当前值列」{hasLengthCol ? '与「编码位数列」' : ''}是否选对或清理异常行。
                    </span>
                  ) : undefined
                }
                style={{ marginBottom: 10 }}
              />
            )}

            {valueModeChangedSincePreview && (
              <Alert
                type="info"
                showIcon
                icon={<AlertTriangle size={14} />}
                message="当前值语义已切换，下方「首条预计发号」为本地同步推算结果（NULL 空值行均按 1 起步），建议点击右上角「测试并预览序列表」以数据库实测值为准"
                style={{ marginBottom: 10 }}
              />
            )}

            {filteredEntries.length > 0 ? (
              <Table<TableSequenceEntry>
                size="small"
                rowKey="code"
                scroll={{ x: 'max-content' }}
                dataSource={filteredEntries}
                pagination={{ pageSize: 8, showSizeChanger: false, showTotal: (t) => `共 ${t} 个编码` }}
                columns={[
                  {
                    title: '序列编码 (Code)',
                    dataIndex: 'code',
                    width: 170,
                    render: (v: string) => <span className="mono" style={{ fontWeight: 600 }}>{v}</span>,
                  },
                  ...(hasPrefixCol
                    ? [
                        {
                          title: '前缀',
                          dataIndex: 'prefix',
                          width: 96,
                          render: (v?: string) =>
                            v ? (
                              <StatusPill tone="violet" mono>
                                {v}
                              </StatusPill>
                            ) : (
                              <span style={{ color: 'var(--text-subtle)' }}>-</span>
                            ),
                        },
                      ]
                    : []),
                  ...(hasLengthCol
                    ? [
                        {
                          title: '编码位数',
                          dataIndex: 'codeLength',
                          width: 82,
                          align: 'right' as const,
                          render: (v?: number | null) =>
                            v && v > 0 ? (
                              <span className="mono">{v} 位</span>
                            ) : (
                              <span style={{ color: 'var(--text-subtle)' }}>不补零</span>
                            ),
                        },
                      ]
                    : []),
                  {
                    title: '当前值',
                    dataIndex: 'currentValue',
                    width: 110,
                    align: 'right',
                    render: (v: number | string | null | undefined, r: TableSequenceEntry) =>
                      r.currentValueNull || v === null || v === undefined ? (
                        <span className="mono" style={{ color: 'var(--text-subtle)' }}>NULL</span>
                      ) : (
                        <span className="mono">{String(v)}</span>
                      ),
                  },
                  {
                    title: '首条预计发号',
                    dataIndex: 'formattedNextPreview',
                    width: 145,
                    align: 'right',
                    render: (v: string | undefined, r: TableSequenceEntry) => {
                      const display = v ?? String(r.nextPreview);
                      const isFormatted = display !== String(r.nextPreview);
                      const pill = (
                        <StatusPill tone="blue" mono>
                          {display}
                        </StatusPill>
                      );
                      return isFormatted ? (
                        <Tooltip title={`纯数字序号: ${r.nextPreview}`}>{pill}</Tooltip>
                      ) : (
                        pill
                      );
                    },
                  },
                  {
                    title: '一键复制公式',
                    key: 'copy',
                    align: 'right',
                    render: (_: unknown, r: TableSequenceEntry) => {
                      const autoFormatted = Boolean(
                        hasPrefixCol || hasLengthCol || r.prefix || (r.codeLength && r.codeLength > 0)
                      );
                      if (autoFormatted) {
                        return (
                          <Space size={4}>
                            <Tooltip title={`复制 tableSeq('${r.code}')（自动带表内前缀与补零）`}>
                              <Button
                                size="small"
                                icon={<Copy size={11} />}
                                onClick={() => void handleCopyExpr(`tableSeq('${r.code}')`)}
                              >
                                复制公式
                              </Button>
                            </Tooltip>
                            <Tooltip title={`复制 tableSeq('${r.code}', 8)（覆盖补零位数为 8，保留表内前缀）`}>
                              <Button
                                size="small"
                                type="dashed"
                                icon={<Copy size={11} />}
                                onClick={() => void handleCopyExpr(`tableSeq('${r.code}', 8)`)}
                              >
                                指定位数
                              </Button>
                            </Tooltip>
                          </Space>
                        );
                      }
                      return (
                        <Space size={4}>
                          <Tooltip title={`复制 tableSeq('${r.code}', 8)`}>
                            <Button
                              size="small"
                              icon={<Copy size={11} />}
                              onClick={() => void handleCopyExpr(`tableSeq('${r.code}', 8)`)}
                            >
                              8位补零
                            </Button>
                          </Tooltip>
                          <Tooltip title={`复制 concat('PREFIX_', tableSeq('${r.code}', 8), '_SUFFIX')`}>
                            <Button
                              size="small"
                              type="dashed"
                              icon={<Copy size={11} />}
                              onClick={() =>
                                void handleCopyExpr(`concat('PREFIX_', tableSeq('${r.code}', 8), '_SUFFIX')`)
                              }
                            >
                              前后拼接模板
                            </Button>
                          </Tooltip>
                        </Space>
                      );
                    },
                  },
                ]}
              />
            ) : (
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description={
                  previewRes
                    ? '未匹配到序列编码'
                    : '选好序列表与字段后，点击右上角「测试并预览序列表」查看目标库现有序列编码'
                }
              />
            )}
          </div>
        </div>
      </Spin>
    </Drawer>
  );
}
