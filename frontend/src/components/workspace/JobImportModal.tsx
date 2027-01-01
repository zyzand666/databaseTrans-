import React, { useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Col,
  Input,
  Modal,
  Row,
  Select,
  Space,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import {
  ArrowRight,
  FileJson,
  RefreshCw,
  Search,
  Upload as UploadIcon,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  ImportJobsResult,
  JobImportConflictStrategy,
  MigMappingJob,
  MigProject,
} from '../../types/migrator';
import {
  parseImportedJobPayload,
  type ParsedImportJobPreview,
  type ParsedJobBundle,
} from '../../utils/jobPortability';
import { StatusPill, type PillTone } from '../ui/GeistUI';

interface Props {
  open: boolean;
  project: MigProject;
  existingJobs: MigMappingJob[];
  loadingJobs?: boolean;
  onClose: () => void;
  onImported: (result: ImportJobsResult) => void;
}

const MAPPING_TONE: Record<string, PillTone> = {
  ONE_TO_ONE: 'neutral',
  N_TO_ONE: 'violet',
  ONE_TO_N: 'blue',
  M_TO_N: 'amber',
};

function formatMappingShort(mt: string): string {
  return mt
    .replace('ONE_TO_ONE', '1:1')
    .replace('N_TO_ONE', 'N:1')
    .replace('ONE_TO_N', '1:N')
    .replace('M_TO_N', 'M:N');
}

function formatScopeLabel(scope: string): string {
  if (scope === 'SINGLE_JOB') return '单任务导出包';
  if (scope === 'SELECTED_JOBS') return '多任务导出包';
  if (scope === 'BARE_DSL') return '任务 DSL 定义';
  return '项目批次模板';
}

export default function JobImportModal({
  open,
  project,
  existingJobs,
  loadingJobs = false,
  onClose,
  onImported,
}: Props) {
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const [dragActive, setDragActive] = useState(false);
  const [fileName, setFileName] = useState<string>('');
  const [bundle, setBundle] = useState<ParsedJobBundle | null>(null);
  const [parseError, setParseError] = useState<string | null>(null);
  const [selectedIndices, setSelectedIndices] = useState<number[]>([]);
  const [keyword, setKeyword] = useState('');
  const [conflictStrategy, setConflictStrategy] = useState<JobImportConflictStrategy>('RENAME');
  const [rewriteSchema, setRewriteSchema] = useState(true);
  const [importDicts, setImportDicts] = useState(true);
  const [importing, setImporting] = useState(false);

  const existingByCodeUpper = useMemo(() => {
    const m = new Map<string, MigMappingJob>();
    for (const j of existingJobs) {
      if (j.jobCode) m.set(j.jobCode.trim().toUpperCase(), j);
    }
    return m;
  }, [existingJobs]);

  const existingByNameLower = useMemo(() => {
    const m = new Map<string, MigMappingJob>();
    for (const j of existingJobs) {
      if (j.jobName) m.set(j.jobName.trim().toLowerCase(), j);
    }
    return m;
  }, [existingJobs]);

  const resetState = () => {
    setFileName('');
    setBundle(null);
    setParseError(null);
    setSelectedIndices([]);
    setKeyword('');
    setConflictStrategy('RENAME');
    setRewriteSchema(true);
    setImportDicts(true);
    setDragActive(false);
  };

  const handleClose = () => {
    if (importing) return;
    resetState();
    onClose();
  };

  const handleFile = async (file: File) => {
    setParseError(null);
    setFileName(file.name);
    try {
      const text = await file.text();
      const json = JSON.parse(text);
      const parsed = parseImportedJobPayload(json);
      setBundle(parsed);
      setSelectedIndices(parsed.jobs.map((j) => j.index));
      setKeyword('');
    } catch (e: unknown) {
      setBundle(null);
      setSelectedIndices([]);
      setParseError(e instanceof Error ? e.message : '解析 JSON 文件失败，请检查文件格式');
    }
  };

  const getConflictInfo = (item: ParsedImportJobPreview): {
    conflict: boolean;
    reason?: string;
    matchedName?: string;
  } => {
    const byCode = item.jobCode ? existingByCodeUpper.get(item.jobCode.trim().toUpperCase()) : undefined;
    if (byCode) {
      return { conflict: true, reason: '同编码已存在', matchedName: byCode.jobName };
    }
    const byName = item.jobName ? existingByNameLower.get(item.jobName.trim().toLowerCase()) : undefined;
    if (byName) {
      return { conflict: true, reason: '同名已存在', matchedName: byName.jobName };
    }
    return { conflict: false };
  };

  const filteredJobs = useMemo(() => {
    if (!bundle) return [];
    const q = keyword.trim().toLowerCase();
    if (!q) return bundle.jobs;
    return bundle.jobs.filter((j) => {
      const hay = [j.jobName, j.jobCode, j.sourceLabel, ...j.targetLabels].join(' ').toLowerCase();
      return hay.includes(q);
    });
  }, [bundle, keyword]);

  const conflictCountSelected = useMemo(() => {
    if (!bundle) return 0;
    const selSet = new Set(selectedIndices);
    return bundle.jobs.filter((j) => selSet.has(j.index) && getConflictInfo(j).conflict).length;
  }, [bundle, selectedIndices, existingByCodeUpper, existingByNameLower]);

  const handleConfirmImport = async () => {
    if (!bundle || selectedIndices.length === 0) return;
    setImporting(true);
    try {
      const sortedIndices = [...selectedIndices].sort((a, b) => a - b);
      const res = await api.importJobs(project.id, {
        payload: bundle.rawPayload,
        conflictStrategy,
        rewriteSchema,
        importDicts,
        selectedIndices: sortedIndices,
      });
      const parts: string[] = [];
      if (res.createdCount > 0) parts.push(`新建 ${res.createdCount} 条`);
      if (res.overwrittenCount > 0) parts.push(`覆盖 ${res.overwrittenCount} 条`);
      if (res.skippedCount > 0) parts.push(`跳过 ${res.skippedCount} 条`);
      if (res.importedDictsCount > 0) parts.push(`补齐字典 ${res.importedDictsCount} 个`);
      const summaryText = parts.length > 0 ? parts.join('，') : '无任务变更';
      if (res.createdCount > 0 || res.overwrittenCount > 0) {
        message.success(`映射任务导入完成：${summaryText}`);
      } else {
        message.info(`导入完成：${summaryText}`);
      }
      resetState();
      onImported(res);
      onClose();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导入映射任务失败');
    } finally {
      setImporting(false);
    }
  };

  return (
    <Modal
      open={open}
      onCancel={handleClose}
      centered
      width="min(860px, 94vw)"
      destroyOnHidden
      styles={{ body: { maxHeight: 'calc(100vh - 190px)', overflowY: 'auto', paddingRight: 4 } }}
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <UploadIcon size={16} strokeWidth={1.9} />
          <span>导入映射任务 JSON</span>
          {bundle && (
            <StatusPill tone="neutral">{formatScopeLabel(bundle.exportScope)}</StatusPill>
          )}
        </div>
      }
      footer={
        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            gap: 12,
            flexWrap: 'wrap',
          }}
        >
          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
            {bundle ? (
              <span>
                已选择 <strong className="mono">{selectedIndices.length}</strong> /{' '}
                <span className="mono">{bundle.jobs.length}</span> 条任务
                {loadingJobs ? (
                  <span style={{ color: 'var(--text-muted)', marginLeft: 8 }}>
                    （正在后台同步当前批次既有任务以校验冲突...）
                  </span>
                ) : (
                  conflictCountSelected > 0 && (
                    <span style={{ color: 'var(--status-amber-text)', marginLeft: 8 }}>
                      （含 <span className="mono">{conflictCountSelected}</span> 条同名或同编码冲突）
                    </span>
                  )
                )}
              </span>
            ) : (
              <span>
                支持单任务 JSON、多任务导出包或整批项目模板 JSON（可勾选部分任务导入）
                {loadingJobs ? ' · 正在后台加载既有任务基准...' : ''}
              </span>
            )}
          </div>
          <Space size={8}>
            <Button onClick={handleClose} disabled={importing}>
              取消
            </Button>
            <Button
              type="primary"
              icon={<UploadIcon size={13} strokeWidth={2} />}
              loading={importing}
              disabled={!bundle || selectedIndices.length === 0}
              onClick={() => void handleConfirmImport()}
            >
              确认导入
              {bundle && selectedIndices.length > 0 ? (
                <>
                  {' '}
                  (<span className="mono">{selectedIndices.length}</span>)
                </>
              ) : null}
            </Button>
          </Space>
        </div>
      }
    >
      <input
        ref={fileInputRef}
        type="file"
        accept=".json,application/json"
        style={{ display: 'none' }}
        onChange={(e) => {
          const f = e.target.files?.[0];
          if (f) void handleFile(f);
          e.target.value = '';
        }}
      />

      <Space direction="vertical" size={14} style={{ width: '100%' }}>
        {!bundle ? (
          <div
            role="button"
            tabIndex={0}
            onClick={() => fileInputRef.current?.click()}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                fileInputRef.current?.click();
              }
            }}
            onDragOver={(e) => {
              e.preventDefault();
              setDragActive(true);
            }}
            onDragLeave={() => setDragActive(false)}
            onDrop={(e) => {
              e.preventDefault();
              setDragActive(false);
              const f = e.dataTransfer.files?.[0];
              if (f) void handleFile(f);
            }}
            style={{
              padding: '38px 24px',
              borderRadius: 10,
              border: `1.5px dashed ${dragActive ? 'var(--brand-primary)' : 'var(--border-strong)'}`,
              background: dragActive ? 'var(--bg-subtle)' : 'var(--bg-canvas)',
              textAlign: 'center',
              cursor: 'pointer',
              transition: 'border-color 0.15s ease, background 0.15s ease',
            }}
          >
            <div
              style={{
                width: 44,
                height: 44,
                borderRadius: 10,
                background: 'var(--bg-surface)',
                border: '1px solid var(--border-default)',
                display: 'inline-flex',
                alignItems: 'center',
                justifyContent: 'center',
                marginBottom: 12,
                color: 'var(--text-primary)',
              }}
            >
              <FileJson size={20} strokeWidth={1.75} />
            </div>
            <div style={{ fontSize: 'var(--fs-md)', fontWeight: 600, color: 'var(--text-primary)' }}>
              点击选择或拖拽映射任务 JSON 文件到此处
            </div>
            <div
              style={{
                fontSize: 'var(--fs-xs)',
                color: 'var(--text-muted)',
                marginTop: 6,
                lineHeight: 1.6,
              }}
            >
              兼容单条映射任务导出、勾选批量导出包及整批迁移模板 JSON；解析后可自由勾选需要导入的具体任务
            </div>
          </div>
        ) : (
          <>
            {/* File metadata summary banner */}
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                gap: 10,
                flexWrap: 'wrap',
                padding: '10px 12px',
                borderRadius: 8,
                background: 'var(--bg-canvas)',
                border: '1px solid var(--border-default)',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, minWidth: 0, flexWrap: 'wrap' }}>
                <FileJson size={15} strokeWidth={1.9} color="var(--text-secondary)" />
                <span className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                  {fileName}
                </span>
                <StatusPill tone="blue" mono>
                  {bundle.jobs.length} 条任务
                </StatusPill>
                {bundle.dicts.length > 0 && (
                  <StatusPill tone="violet" mono>
                    附带 {bundle.dicts.length} 个字典
                  </StatusPill>
                )}
                {bundle.sourceProjectName && (
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    来源批次：{bundle.sourceProjectName}
                  </span>
                )}
              </div>
              <Button
                size="small"
                icon={<RefreshCw size={12} strokeWidth={1.9} />}
                onClick={() => fileInputRef.current?.click()}
              >
                重新选择文件
              </Button>
            </div>

            {/* Import options grid */}
            <div className="form-section-group" style={{ marginBottom: 0 }}>
              <div className="form-section-title">导入冲突策略与批次适配</div>
              <Row gutter={16} align="middle">
                <Col span={10}>
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                    同名 / 同编码冲突处理
                  </div>
                  <Select<JobImportConflictStrategy>
                    size="small"
                    style={{ width: '100%' }}
                    value={conflictStrategy}
                    onChange={setConflictStrategy}
                    options={[
                      { value: 'RENAME', label: '自动重命名并新建（默认，保留已有）' },
                      { value: 'OVERWRITE', label: '覆盖已有任务（自动生成新版本快照）' },
                      { value: 'SKIP', label: '跳过已存在的同名/同编码任务' },
                    ]}
                  />
                </Col>
                <Col span={8}>
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                    自动适配当前批次 Schema
                  </div>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, minHeight: 'var(--ctrl-h-sm)' }}>
                    <Switch size="small" checked={rewriteSchema} onChange={setRewriteSchema} />
                    <Tooltip
                      title={`开启后将把导入任务中的源/目标 Schema 自动改写为当前批次配置：${project.sourceSchema || '-'} → ${project.targetSchema || '-'}`}
                    >
                      <span
                        className="mono"
                        style={{
                          fontSize: 'var(--fs-xs)',
                          color: 'var(--text-secondary)',
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                        }}
                      >
                        {project.sourceSchema || '-'} <ArrowRight size={10} style={{ verticalAlign: 'middle' }} />{' '}
                        {project.targetSchema || '-'}
                      </span>
                    </Tooltip>
                  </div>
                </Col>
                <Col span={6}>
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                    关联码表字典
                  </div>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, minHeight: 'var(--ctrl-h-sm)' }}>
                    <Switch
                      size="small"
                      disabled={bundle.dicts.length === 0}
                      checked={importDicts && bundle.dicts.length > 0}
                      onChange={setImportDicts}
                    />
                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                      {bundle.dicts.length > 0 ? `自动补齐缺失 (${bundle.dicts.length})` : '无附带字典'}
                    </span>
                  </div>
                </Col>
              </Row>
            </div>

            {loadingJobs && (
              <Alert
                type="info"
                showIcon
                style={{ borderRadius: 8, fontSize: 'var(--fs-xs)' }}
                message="正在后台加载当前批次已有映射任务清单，加载完成后将自动刷新下方的冲突检测结果。"
              />
            )}

            {!loadingJobs && conflictStrategy === 'OVERWRITE' && conflictCountSelected > 0 && (
              <Alert
                type="warning"
                showIcon
                style={{ borderRadius: 8, fontSize: 'var(--fs-xs)' }}
                message={`覆盖模式提示：当前有 ${conflictCountSelected} 条选中任务将覆盖本批次中的已有同名/同编码任务；原有配置仍保留在「历史版本」中，随时可一键回滚。`}
              />
            )}

            {/* Filter & preview table */}
            {bundle.jobs.length > 5 && (
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                <Input
                  size="small"
                  allowClear
                  style={{ width: 280 }}
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  placeholder="筛选文件中的任务名、编码或表名..."
                  value={keyword}
                  onChange={(e) => setKeyword(e.target.value)}
                />
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  可勾选需要导入的具体任务，无需整批导入
                </span>
              </div>
            )}

            <Table<ParsedImportJobPreview>
              size="small"
              rowKey="index"
              dataSource={filteredJobs}
              scroll={{ y: 310 }}
              pagination={
                filteredJobs.length > 50
                  ? { pageSize: 50, showSizeChanger: false, showTotal: (t) => `共 ${t} 条` }
                  : false
              }
              rowSelection={{
                preserveSelectedRowKeys: true,
                selectedRowKeys: selectedIndices,
                onChange: (keys) => setSelectedIndices(keys.map((k) => Number(k))),
              }}
              columns={[
                {
                  title: '任务名称 / 编码',
                  dataIndex: 'jobName',
                  width: 220,
                  render: (_: unknown, r) => (
                    <div style={{ minWidth: 0 }}>
                      <div
                        title={r.jobName}
                        style={{
                          fontWeight: 600,
                          color: 'var(--text-primary)',
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                        }}
                      >
                        {r.jobName}
                      </div>
                      <div
                        className="mono"
                        style={{
                          fontSize: 'var(--fs-xs)',
                          color: 'var(--text-muted)',
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                        }}
                      >
                        {r.jobCode || '（导入时自动生成编码）'}
                      </div>
                    </div>
                  ),
                },
                {
                  title: '模式',
                  dataIndex: 'mappingType',
                  width: 72,
                  render: (mt: string) => (
                    <StatusPill tone={MAPPING_TONE[mt] || 'neutral'} mono>
                      {formatMappingShort(mt)}
                    </StatusPill>
                  ),
                },
                {
                  title: '源表 → 目标表',
                  key: 'tables',
                  render: (_: unknown, r) => (
                    <div style={{ fontSize: 'var(--fs-xs)' }}>
                      <span className="mono" style={{ color: 'var(--text-primary)' }}>
                        {r.sourceLabel || '-'}
                      </span>
                      <span style={{ color: 'var(--text-subtle)', margin: '0 6px' }}>→</span>
                      <span className="mono" style={{ color: 'var(--status-green-text)' }}>
                        {r.targetLabels.join(', ') || '-'}
                      </span>
                      <span className="mono" style={{ color: 'var(--text-subtle)', marginLeft: 8 }}>
                        ({r.fieldCount} 列)
                      </span>
                    </div>
                  ),
                },
                {
                  title: '冲突检测',
                  key: 'conflict',
                  width: 150,
                  align: 'right',
                  render: (_: unknown, r) => {
                    if (loadingJobs) {
                      return (
                        <StatusPill tone="neutral" dot pulse>
                          检测中...
                        </StatusPill>
                      );
                    }
                    const info = getConflictInfo(r);
                    if (!info.conflict) {
                      return <StatusPill tone="green">新增任务</StatusPill>;
                    }
                    const tip =
                      conflictStrategy === 'OVERWRITE'
                        ? `将覆盖已有任务「${info.matchedName}」`
                        : conflictStrategy === 'SKIP'
                          ? `与已有任务「${info.matchedName}」冲突，将跳过`
                          : `与已有任务「${info.matchedName}」冲突，将自动追加后缀新建`;
                    return (
                      <Tooltip title={tip}>
                        <span>
                          <StatusPill tone="amber">{info.reason}</StatusPill>
                        </span>
                      </Tooltip>
                    );
                  },
                },
              ]}
            />
          </>
        )}

        {parseError && (
          <Alert
            type="error"
            showIcon
            style={{ borderRadius: 8 }}
            message="解析导入文件失败"
            description={parseError}
          />
        )}
      </Space>
    </Modal>
  );
}
