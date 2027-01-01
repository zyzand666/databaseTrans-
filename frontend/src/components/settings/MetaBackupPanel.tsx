import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Checkbox,
  Col,
  Drawer,
  Dropdown,
  Form,
  Input,
  InputNumber,
  Popconfirm,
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
  AlertTriangle,
  Archive,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Clock,
  Download,
  FolderOpen,
  HardDrive,
  History,
  KeyRound,
  RefreshCw,
  RotateCcw,
  Save,
  Search,
  ShieldCheck,
  Trash2,
  Upload,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  MetaBackupConfig,
  MetaBackupDetail,
  MetaBackupOverview,
  MetaBackupRecord,
  MetaBackupRestoreResult,
} from '../../types/migrator';
import { KpiCard, StatusPill } from '../ui/GeistUI';

interface MetaBackupPanelProps {
  onRestored?: () => void;
  onCountChange?: (count: number, maxRetain: number) => void;
}

const INTERVAL_OPTIONS = [
  { value: 10, label: '每 10 分钟' },
  { value: 30, label: '每 30 分钟（推荐）' },
  { value: 60, label: '每 1 小时' },
  { value: 120, label: '每 2 小时' },
  { value: 360, label: '每 6 小时' },
  { value: 720, label: '每 12 小时' },
  { value: 1440, label: '每天 1 次（24 小时）' },
];

function formatBytes(bytes?: number): string {
  const b = bytes || 0;
  if (b < 1024) return `${b} B`;
  if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${(b / (1024 * 1024)).toFixed(2)} MB`;
}

function renderTriggerPill(trigger: string) {
  const up = (trigger || '').toUpperCase();
  if (up === 'SCHEDULED') return <StatusPill tone="blue">定时备份</StatusPill>;
  if (up === 'CHANGE') return <StatusPill tone="violet">变更触发</StatusPill>;
  if (up === 'MANUAL') return <StatusPill tone="green">手动备份</StatusPill>;
  if (up === 'PRE_RESTORE') return <StatusPill tone="amber">恢复前保护</StatusPill>;
  if (up === 'IMPORTED') return <StatusPill tone="blue">离线导入</StatusPill>;
  if (up === 'STARTUP') return <StatusPill tone="neutral">启动基线</StatusPill>;
  return <StatusPill tone="neutral">{up || '备份'}</StatusPill>;
}

export default function MetaBackupPanel({ onRestored, onCountChange }: MetaBackupPanelProps) {
  const [overview, setOverview] = useState<MetaBackupOverview | null>(null);
  const [loading, setLoading] = useState(false);
  const [savingCfg, setSavingCfg] = useState(false);
  const [backingUp, setBackingUp] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [form] = Form.useForm<MetaBackupConfig>();
  const uploadInputRef = useRef<HTMLInputElement | null>(null);
  const onCountChangeRef = useRef(onCountChange);
  onCountChangeRef.current = onCountChange;
  const inspectReqSeqRef = useRef(0);

  // Restore drawer state
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detail, setDetail] = useState<MetaBackupDetail | null>(null);
  const [restoreMode, setRestoreMode] = useState<'SELECTIVE' | 'FULL'>('SELECTIVE');
  const [selectedProjectIds, setSelectedProjectIds] = useState<string[]>([]);
  const [selectedJobIds, setSelectedJobIds] = useState<string[]>([]);
  const [drawerSearch, setDrawerSearch] = useState('');
  const [expandedProjectIds, setExpandedProjectIds] = useState<string[]>([]);
  const [includeDatasources, setIncludeDatasources] = useState(true);
  const [includeDicts, setIncludeDicts] = useState(true);
  const [includeSnapshots, setIncludeSnapshots] = useState(true);
  const [includeBatches, setIncludeBatches] = useState(false);
  const [reviveDeleted, setReviveDeleted] = useState(true);
  const [restoring, setRestoring] = useState(false);
  const [lastRestoreResult, setLastRestoreResult] = useState<MetaBackupRestoreResult | null>(null);
  const [fullConfirmText, setFullConfirmText] = useState('');

  const loadOverview = useCallback(
    async (syncForm = false) => {
      setLoading(true);
      try {
        const res = await api.getMetaBackups();
        setOverview(res);
        onCountChangeRef.current?.(res.backupCount, res.config?.maxRetainCount || 100);
        if (syncForm && res.config) {
          form.setFieldsValue({
            enabled: res.config.enabled,
            intervalMinutes: res.config.intervalMinutes,
            maxRetainCount: res.config.maxRetainCount,
            backupOnChange: res.config.backupOnChange,
            changeDebounceSeconds: res.config.changeDebounceSeconds,
            backupDir: res.config.backupDir || '',
          });
        }
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '加载备份状态失败');
      } finally {
        setLoading(false);
      }
    },
    [form]
  );

  useEffect(() => {
    void loadOverview(true);
  }, [loadOverview]);

  const handleSaveConfig = async () => {
    try {
      const vals = await form.validateFields();
      setSavingCfg(true);
      const saved = await api.updateMetaBackupConfig({
        enabled: Boolean(vals.enabled),
        intervalMinutes: Number(vals.intervalMinutes || 30),
        maxRetainCount: Number(vals.maxRetainCount || 100),
        backupOnChange: Boolean(vals.backupOnChange),
        changeDebounceSeconds: Number(vals.changeDebounceSeconds || 30),
        backupDir: (vals.backupDir || '').trim(),
      });
      form.setFieldsValue(saved);
      message.success('自动备份策略已保存并即时生效');
      await loadOverview(false);
    } catch (e: unknown) {
      if (e && typeof e === 'object' && 'errorFields' in e) return;
      message.error(e instanceof Error ? e.message : '保存备份策略失败');
    } finally {
      setSavingCfg(false);
    }
  };

  const handleManualBackup = async () => {
    setBackingUp(true);
    try {
      const res = await api.triggerMetaBackup('页面手动立即备份', true);
      message.success(res.message || '核心配置备份成功');
      await loadOverview(false);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '手动备份失败');
    } finally {
      setBackingUp(false);
    }
  };

  const handleUploadFile = async (file: File) => {
    setUploading(true);
    try {
      const rec = await api.uploadMetaBackup(file);
      message.success(`已导入离线备份 ${rec.backupId}（共 ${rec.summary?.totalRows || 0} 条核心记录）`);
      await loadOverview(false);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导入离线备份文件失败');
    } finally {
      setUploading(false);
      if (uploadInputRef.current) uploadInputRef.current.value = '';
    }
  };

  const handleDelete = async (backupId: string) => {
    try {
      await api.deleteMetaBackup(backupId);
      message.success('已删除该历史备份');
      await loadOverview(false);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '删除备份失败');
    }
  };

  const openInspectDrawer = async (rec: MetaBackupRecord) => {
    const seq = ++inspectReqSeqRef.current;
    setDrawerOpen(true);
    setDetail(null);
    setLastRestoreResult(null);
    setRestoreMode('SELECTIVE');
    setSelectedProjectIds([]);
    setSelectedJobIds([]);
    setDrawerSearch('');
    setExpandedProjectIds([]);
    setIncludeDatasources(true);
    setIncludeDicts(true);
    setIncludeSnapshots(true);
    setIncludeBatches(false);
    setReviveDeleted(true);
    setFullConfirmText('');
    setDetailLoading(true);
    try {
      const d = await api.inspectMetaBackup(rec.backupId);
      if (inspectReqSeqRef.current !== seq) return;
      setDetail(d);
      // Expand first 3 projects by default so users see job items immediately without heavy DOM bloat
      setExpandedProjectIds((d.projects || []).slice(0, 3).map((p) => String(p.id)));
    } catch (e: unknown) {
      if (inspectReqSeqRef.current !== seq) return;
      message.error(e instanceof Error ? e.message : '读取备份详情失败');
      setDrawerOpen(false);
    } finally {
      if (inspectReqSeqRef.current === seq) {
        setDetailLoading(false);
      }
    }
  };

  const toggleProjectSelection = (projectId: string, checked: boolean, childJobIds: string[]) => {
    const childSet = new Set(childJobIds);
    setSelectedProjectIds((prev) =>
      checked ? Array.from(new Set([...prev, projectId])) : prev.filter((id) => id !== projectId)
    );
    setSelectedJobIds((prev) => prev.filter((id) => !childSet.has(id)));
  };

  const toggleJobSelection = (
    projectId: string,
    childJobIds: string[],
    jobId: string,
    checked: boolean
  ) => {
    const isProjectFullySelected = selectedProjectIds.includes(projectId);
    if (isProjectFullySelected) {
      if (!checked) {
        // Demote project to partial selection of remaining sibling jobs
        setSelectedProjectIds((prev) => prev.filter((id) => id !== projectId));
        const remaining = childJobIds.filter((id) => id !== jobId);
        setSelectedJobIds((prev) => Array.from(new Set([...prev, ...remaining])));
      }
      return;
    }

    setSelectedJobIds((prev) => {
      const nextSet = new Set(prev);
      if (checked) nextSet.add(jobId);
      else nextSet.delete(jobId);

      if (checked && childJobIds.length > 0 && childJobIds.every((id) => nextSet.has(id))) {
        // Promote to full project selection when every child job is checked
        childJobIds.forEach((id) => nextSet.delete(id));
        setSelectedProjectIds((pPrev) => Array.from(new Set([...pPrev, projectId])));
      }
      return Array.from(nextSet);
    });
  };

  const handleExecuteRestore = async () => {
    if (!detail) return;
    if (restoreMode === 'SELECTIVE' && selectedProjectIds.length === 0 && selectedJobIds.length === 0) {
      message.warning('请至少勾选 1 个迁移项目或 1 个表映射任务');
      return;
    }
    if (restoreMode === 'FULL' && fullConfirmText.trim().toUpperCase() !== 'RESTORE') {
      message.warning('请在确认框中输入 RESTORE 以确认执行全量核心恢复');
      return;
    }
    setRestoring(true);
    try {
      const res = await api.restoreMetaBackup(detail.record.backupId, {
        mode: restoreMode,
        projectIds: restoreMode === 'SELECTIVE' ? selectedProjectIds : undefined,
        jobIds: restoreMode === 'SELECTIVE' ? selectedJobIds : undefined,
        includeDatasources,
        includeDicts,
        includeSnapshots,
        includeBatches,
        reviveDeleted,
        createPreRestoreBackup: true,
      });
      setLastRestoreResult(res);
      message.success(res.message || '恢复成功');
      await loadOverview(false);
      onRestored?.();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '恢复失败');
    } finally {
      setRestoring(false);
    }
  };

  const coreTableCount = overview?.coreTables?.length || 9;
  const maxRetain = overview?.config?.maxRetainCount || 100;
  const backupCount = overview?.backupCount || 0;

  const selectedProjectSet = useMemo(() => new Set(selectedProjectIds), [selectedProjectIds]);
  const selectedJobSet = useMemo(() => new Set(selectedJobIds), [selectedJobIds]);
  const expandedProjectSet = useMemo(() => new Set(expandedProjectIds), [expandedProjectIds]);

  const effectiveSelectedJobCount = useMemo(() => {
    if (!detail) return selectedJobIds.length;
    const jobIdsCovered = new Set<string>(selectedJobIds);
    detail.projects.forEach((p) => {
      if (selectedProjectSet.has(String(p.id))) {
        p.jobs.forEach((j) => jobIdsCovered.add(String(j.id)));
      }
    });
    return jobIdsCovered.size;
  }, [detail, selectedJobIds, selectedProjectSet]);

  const selectedSelectiveCount = selectedProjectIds.length + selectedJobIds.length;

  const filteredDrawerProjects = useMemo(() => {
    const projects = detail?.projects || [];
    const q = drawerSearch.trim().toLowerCase();
    if (!q) return projects;
    return projects
      .map((p) => {
        const projHit =
          (p.name || '').toLowerCase().includes(q) ||
          (p.projectCode || '').toLowerCase().includes(q);
        if (projHit) return p;
        const matchedJobs = p.jobs.filter(
          (j) =>
            (j.jobCode || '').toLowerCase().includes(q) ||
            (j.name || '').toLowerCase().includes(q)
        );
        if (matchedJobs.length > 0) {
          return { ...p, jobs: matchedJobs };
        }
        return null;
      })
      .filter((x): x is NonNullable<typeof x> => x !== null);
  }, [detail, drawerSearch]);

  const toggleProjectExpanded = (pid: string) => {
    setExpandedProjectIds((prev) =>
      prev.includes(pid) ? prev.filter((id) => id !== pid) : [...prev, pid]
    );
  };

  const allDrawerProjectsExpanded = useMemo(() => {
    const expandable = filteredDrawerProjects.filter((p) => p.jobs.length > 0);
    return expandable.length > 0 && expandable.every((p) => expandedProjectSet.has(String(p.id)));
  }, [filteredDrawerProjects, expandedProjectSet]);

  const toggleExpandAllDrawerProjects = () => {
    if (allDrawerProjectsExpanded) {
      setExpandedProjectIds([]);
    } else {
      setExpandedProjectIds(filteredDrawerProjects.map((p) => String(p.id)));
    }
  };

  return (
    <Space direction="vertical" size={16} style={{ width: '100%' }}>
      {/* Top 4-Card KPI Strip */}
      <div className="geist-kpi-grid is-compact">
        <KpiCard
          label="自动备份状态"
          value={overview?.config?.enabled ? '已开启' : '已暂停'}
          valueTone={overview?.config?.enabled ? 'green' : 'amber'}
          icon={<ShieldCheck size={15} strokeWidth={1.8} />}
          sub={
            overview?.config?.enabled
              ? `每 ${overview.config.intervalMinutes} 分钟${overview.config.backupOnChange ? ' + 变更防抖' : ''}`
              : '仅手动备份生效'
          }
        />
        <KpiCard
          label="已保留快照（滚动上限）"
          value={`${backupCount} / ${maxRetain}`}
          valueTone="blue"
          icon={<History size={15} strokeWidth={1.8} />}
          sub={`仅核心 ${coreTableCount} 表 · 无变更自动去重`}
        />
        <KpiCard
          label="备份总占用空间"
          value={formatBytes(overview?.totalSizeBytes)}
          icon={<HardDrive size={15} strokeWidth={1.8} />}
          sub="GZIP 压缩 UTF-8 JSON"
        />
        <KpiCard
          label="最近备份时间"
          value={overview?.lastRunTime ? overview.lastRunTime.slice(5, 16) : '暂无'}
          valueTone={overview?.lastRunStatus === 'FAILED' ? 'red' : 'default'}
          className="meta-backup-kpi-time"
          icon={<Clock size={15} strokeWidth={1.8} />}
          sub={overview?.lastRunMessage || '等待首次备份落盘'}
        />
      </div>

      {/* Strategy Configuration Card */}
      <section className="settings-panel">
        <div className="settings-panel-head">
          <div>
            <div className="settings-panel-title">
              <Archive size={15} strokeWidth={1.8} />
              <span>核心配置定时备份策略（库外独立 JSON 归档）</span>
              <StatusPill tone="green" mono>
                核心 {coreTableCount} 表全量
              </StatusPill>
            </div>
            <div className="settings-panel-desc">
              物理独立于管控库落盘，即使外部或本地管控库被误删清空，所有历史快照依然完好，支持整库恢复或单项目/单表映射挑拣恢复
            </div>
          </div>
          <Space size={8} wrap>
            <input
              ref={uploadInputRef}
              type="file"
              accept=".json,.gz"
              style={{ display: 'none' }}
              onChange={(e) => {
                const f = e.target.files?.[0];
                if (f) void handleUploadFile(f);
              }}
            />
            <Button
              size="small"
              loading={uploading}
              icon={<Upload size={13} strokeWidth={1.8} />}
              onClick={() => uploadInputRef.current?.click()}
            >
              上传离线备份
            </Button>
            <Button
              size="small"
              type="primary"
              loading={backingUp}
              icon={<Archive size={13} strokeWidth={1.8} />}
              onClick={() => void handleManualBackup()}
            >
              立即备份
            </Button>
          </Space>
        </div>

        <div style={{ padding: '16px 20px', display: 'flex', flexDirection: 'column', gap: 14 }}>
          <Form form={form} layout="vertical" requiredMark={false}>
            <Row gutter={16}>
              <Col xs={12} sm={6}>
                <Form.Item
                  className="meta-backup-switch-item"
                  name="enabled"
                  label="定时自动备份"
                  valuePropName="checked"
                  tooltip="开启后按设定周期自动导出核心 9 表压缩 JSON 快照，内容无变化时自动跳过重复写盘"
                >
                  <Switch checkedChildren="开启" unCheckedChildren="关闭" />
                </Form.Item>
              </Col>
              <Col xs={12} sm={6}>
                <Form.Item
                  className="meta-backup-switch-item"
                  name="backupOnChange"
                  label="变更即时补备"
                  valuePropName="checked"
                  tooltip="保存/删除映射任务、项目、数据源、字典或批次结束时，经 30 秒防抖自动补一份快照"
                >
                  <Switch checkedChildren="开启" unCheckedChildren="关闭" />
                </Form.Item>
              </Col>
              <Col xs={12} sm={6}>
                <Form.Item
                  name="intervalMinutes"
                  label="定时周期"
                  tooltip="建议 30 分钟或 1 小时；无变更时不会产生重复文件"
                >
                  <Select options={INTERVAL_OPTIONS} style={{ width: '100%' }} />
                </Form.Item>
              </Col>
              <Col xs={12} sm={6}>
                <Form.Item
                  name="maxRetainCount"
                  label="滚动保留份数"
                  tooltip="默认保留最近 100 份，超出后自动清理最早的旧备份"
                  rules={[{ required: true, message: '请填写保留份数' }]}
                >
                  <InputNumber min={5} max={500} style={{ width: '100%' }} className="mono" />
                </Form.Item>
              </Col>
            </Row>

            <Row gutter={16} align="bottom">
              <Col xs={24} sm={18}>
                <Form.Item
                  name="backupDir"
                  label="独立备份目录"
                  tooltip="留空则默认写入 ./data/backups；可填写本机其他磁盘或共享盘/NAS 目录实现物理异盘灾备"
                  style={{ marginBottom: 0 }}
                >
                  <Input
                    className="mono"
                    allowClear
                    prefix={<FolderOpen size={13} color="var(--text-subtle)" />}
                    placeholder={`留空默认：${overview?.effectiveBackupDir || './data/backups'}`}
                  />
                </Form.Item>
              </Col>
              <Col xs={24} sm={6} style={{ display: 'flex', justifyContent: 'flex-end' }}>
                <Button
                  type="primary"
                  loading={savingCfg}
                  icon={<Save size={13} strokeWidth={1.8} />}
                  onClick={() => void handleSaveConfig()}
                >
                  保存备份策略
                </Button>
              </Col>
            </Row>
          </Form>

          {/* Core tables scope & secret key reminder */}
          <div
            style={{
              padding: '10px 12px',
              borderRadius: 8,
              background: 'var(--bg-canvas)',
              border: '1px solid var(--border-default)',
              display: 'flex',
              flexDirection: 'column',
              gap: 8,
              fontSize: 'var(--fs-xs)',
              color: 'var(--text-secondary)',
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 6 }}>
              <span>
                当前生效落盘路径：<span className="code-inline">{overview?.effectiveBackupDir || './data/backups'}</span>
              </span>
              {overview?.secretKeyFingerprint && (
                <Tooltip title="数据源密码采用本地 ./data/.secret.key 加密；跨机器灾备恢复时请妥善一并保管 .secret.key 文件">
                  <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4, color: 'var(--text-muted)' }}>
                    <KeyRound size={12} strokeWidth={1.8} />
                    密钥指纹：<span className="mono">{overview.secretKeyFingerprint}</span>
                  </span>
                </Tooltip>
              )}
            </div>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, alignItems: 'center' }}>
              <span style={{ color: 'var(--text-muted)' }}>备份范围（核心 {coreTableCount} 表）：</span>
              {(overview?.coreTables || []).map((tb) => (
                <StatusPill key={tb.tableName} tone="neutral">
                  {tb.label}
                </StatusPill>
              ))}
            </div>
          </div>
        </div>
      </section>

      {/* Historical Backups List */}
      <section className="settings-panel">
        <div className="settings-panel-head">
          <div>
            <div className="settings-panel-title">
              <History size={15} strokeWidth={1.8} />
              <span>历史核心配置快照</span>
              <StatusPill tone="neutral" mono>
                {backupCount} 份
              </StatusPill>
            </div>
            <div className="settings-panel-desc">
              点击「预览与恢复」可查看该快照包含的全部项目与表映射清单，支持挑拣恢复单张表映射或全量重建管控库
            </div>
          </div>
          <Button
            size="small"
            loading={loading}
            icon={<RefreshCw size={13} strokeWidth={1.8} />}
            onClick={() => void loadOverview(false)}
          >
            刷新列表
          </Button>
        </div>

        <Table<MetaBackupRecord>
          size="small"
          loading={loading}
          rowKey="fileName"
          scroll={{ x: 920 }}
          dataSource={overview?.backups || []}
          pagination={{ pageSize: 10, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }}
          locale={{ emptyText: '暂无历史备份，点击上方「立即备份」生成首份核心配置快照' }}
          columns={[
            {
              title: '备份时间',
              dataIndex: 'createdAt',
              width: 162,
              render: (v: string, rec) => (
                <div>
                  <div className="mono" style={{ fontWeight: 500, color: 'var(--text-primary)', whiteSpace: 'nowrap' }}>
                    {v || '-'}
                  </div>
                  <div className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                    {rec.sourceDbType || 'H2'}
                    {rec.sourceSchema ? ` · ${rec.sourceSchema}` : ''}
                  </div>
                </div>
              ),
            },
            {
              title: '触发方式与说明',
              dataIndex: 'trigger',
              width: 186,
              render: (tr: string, rec) => (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 3 }}>
                  <div>{renderTriggerPill(tr)}</div>
                  <Tooltip title={rec.reason}>
                    <span
                      style={{
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-muted)',
                        maxWidth: 170,
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                      }}
                    >
                      {rec.reason || '-'}
                    </span>
                  </Tooltip>
                </div>
              ),
            },
            {
              title: '核心数据摘要',
              key: 'summary',
              render: (_, rec) => {
                const s = rec.summary;
                return (
                  <Space size={6} wrap>
                    <StatusPill tone="neutral" mono>
                      {s?.projectCount ?? 0} 项目
                    </StatusPill>
                    <StatusPill tone="blue" mono>
                      {s?.mappingJobCount ?? 0} 映射
                    </StatusPill>
                    <StatusPill tone="neutral" mono>
                      {s?.batchCount ?? 0} 批次
                    </StatusPill>
                    <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', whiteSpace: 'nowrap' }}>
                      共 {s?.totalRows ?? 0} 行
                    </span>
                  </Space>
                );
              },
            },
            {
              title: '体积',
              dataIndex: 'fileSizeBytes',
              width: 108,
              align: 'right',
              render: (sz: number) => (
                <span className="mono" style={{ whiteSpace: 'nowrap' }}>
                  {formatBytes(sz)}
                </span>
              ),
            },
            {
              title: '操作',
              key: 'actions',
              width: 228,
              align: 'right',
              render: (_, rec) => (
                <Space size={4}>
                  <Button
                    size="small"
                    type="primary"
                    icon={<RotateCcw size={12} strokeWidth={1.9} />}
                    onClick={() => void openInspectDrawer(rec)}
                  >
                    预览与恢复
                  </Button>
                  <Dropdown
                    menu={{
                      items: [
                        {
                          key: 'json',
                          label: '下载可读 JSON (.json)',
                          onClick: () => {
                            window.open(api.getMetaBackupDownloadUrl(rec.backupId, 'json'), '_blank');
                          },
                        },
                        {
                          key: 'gz',
                          label: '下载压缩归档 (.json.gz)',
                          onClick: () => {
                            window.open(api.getMetaBackupDownloadUrl(rec.backupId, 'gz'), '_blank');
                          },
                        },
                      ],
                    }}
                  >
                    <Button size="small" icon={<Download size={12} strokeWidth={1.8} />}>
                      下载
                    </Button>
                  </Dropdown>
                  <Popconfirm
                    title="确认删除该备份快照？"
                    description="删除后无法撤销，请确认不再需要此时间点备份。"
                    okText="删除"
                    cancelText="取消"
                    okButtonProps={{ danger: true }}
                    onConfirm={() => void handleDelete(rec.backupId)}
                  >
                    <Button size="small" danger type="text" icon={<Trash2 size={13} strokeWidth={1.8} />} />
                  </Popconfirm>
                </Space>
              ),
            },
          ]}
        />
      </section>

      {/* Backup Detail & Safe Restore Drawer */}
      <Drawer
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        width="min(760px, 92vw)"
        destroyOnHidden
        title={
          <Space size={8}>
            <RotateCcw size={15} strokeWidth={1.9} />
            <span>备份内容预览与安全恢复</span>
            {detail?.record?.createdAt && (
              <StatusPill tone="neutral" mono>
                {detail.record.createdAt}
              </StatusPill>
            )}
          </Space>
        }
        footer={
          detail && (
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                恢复前系统将自动生成 <span className="code-inline">PRE_RESTORE</span> 保护快照，支持随时回滚
              </span>
              <Space size={8}>
                <Button onClick={() => setDrawerOpen(false)}>关闭</Button>
                <Button
                  type="primary"
                  danger={restoreMode === 'FULL'}
                  loading={restoring}
                  disabled={
                    restoreMode === 'SELECTIVE'
                      ? selectedSelectiveCount === 0
                      : fullConfirmText.trim().toUpperCase() !== 'RESTORE'
                  }
                  icon={<RotateCcw size={13} strokeWidth={1.9} />}
                  onClick={() => void handleExecuteRestore()}
                >
                  {restoreMode === 'FULL'
                    ? '确认全量恢复'
                    : `合并恢复 (${selectedProjectIds.length} 项 · ${effectiveSelectedJobCount} 映射)`}
                </Button>
              </Space>
            </div>
          )
        }
      >
        {detailLoading ? (
          <div style={{ padding: 64, display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 10 }}>
            <Spin />
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>正在解析备份快照内容...</span>
          </div>
        ) : detail ? (
          <Space direction="vertical" size={14} style={{ width: '100%' }}>
            {lastRestoreResult && (
              <Alert
                type="success"
                showIcon
                icon={<CheckCircle2 size={15} />}
                style={{ borderRadius: 8 }}
                message={lastRestoreResult.message}
                description={
                  <div className="mono" style={{ fontSize: 'var(--fs-xs)', marginTop: 4 }}>
                    {Object.entries(lastRestoreResult.tableCounts || {})
                      .filter(([, cnt]) => cnt > 0)
                      .map(([k, cnt]) => `${k}: ${cnt}`)
                      .join(' · ')}
                    {lastRestoreResult.preRestoreBackupId
                      ? ` ｜ 恢复前保护快照：${lastRestoreResult.preRestoreBackupId}`
                      : ''}
                  </div>
                }
              />
            )}

            {!detail.secretKeyMatched && (
              <Alert
                type="warning"
                showIcon
                icon={<AlertTriangle size={15} />}
                style={{ borderRadius: 8 }}
                message="检测到加密密钥指纹与备份时不一致"
                description={
                  <span style={{ fontSize: 'var(--fs-xs)' }}>
                    备份密钥指纹 <span className="code-inline">{detail.record.secretKeyFingerprint || '无'}</span>，当前机器{' '}
                    <span className="code-inline">{detail.currentSecretKeyFingerprint || '无'}</span>。
                    项目、映射与批次配置会正常恢复；若恢复数据源，请确保原 <span className="code-inline">./data/.secret.key</span> 已拷入或恢复后重填数据源密码。
                  </span>
                }
              />
            )}

            {/* Mode Switch */}
            <div
              style={{
                padding: '12px 14px',
                borderRadius: 8,
                border: '1px solid var(--border-default)',
                background: 'var(--bg-canvas)',
                display: 'flex',
                flexDirection: 'column',
                gap: 10,
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
                <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>选择恢复模式</span>
                <Segmented
                  size="small"
                  value={restoreMode}
                  onChange={(v) => setRestoreMode(v as 'SELECTIVE' | 'FULL')}
                  options={[
                    { value: 'SELECTIVE', label: '挑拣安全合并恢复（推荐）' },
                    { value: 'FULL', label: '全量核心恢复（删库救急）' },
                  ]}
                />
              </div>

              {restoreMode === 'SELECTIVE' ? (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                    仅按 ID 合并/复活下方勾选的项目或表映射，<strong>绝不清空其他未选中的项目与同事刚改的配置</strong>。
                  </div>
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 14 }}>
                    <Checkbox checked={includeDatasources} onChange={(e) => setIncludeDatasources(e.target.checked)}>
                      附带恢复关联数据源
                    </Checkbox>
                    <Checkbox checked={includeDicts} onChange={(e) => setIncludeDicts(e.target.checked)}>
                      附带恢复字典
                    </Checkbox>
                    <Checkbox checked={includeSnapshots} onChange={(e) => setIncludeSnapshots(e.target.checked)}>
                      附带恢复映射历史快照
                    </Checkbox>
                    <Checkbox checked={includeBatches} onChange={(e) => setIncludeBatches(e.target.checked)}>
                      附带恢复项目批次记录
                    </Checkbox>
                    <Checkbox checked={reviveDeleted} onChange={(e) => setReviveDeleted(e.target.checked)}>
                      复活逻辑删除记录
                    </Checkbox>
                  </div>
                </div>
              ) : (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                  <Alert
                    type="error"
                    showIcon
                    style={{ borderRadius: 6, fontSize: 'var(--fs-xs)' }}
                    message="高危操作：将清空当前管控库核心 9 张表并用此快照整库重建（适用于误删库/清空表后的整库急救）"
                  />
                  <Input
                    size="small"
                    className="mono"
                    value={fullConfirmText}
                    onChange={(e) => setFullConfirmText(e.target.value)}
                    placeholder="请输入 RESTORE 以解锁全量覆盖恢复按钮"
                  />
                </div>
              )}
            </div>

            {/* Projects & Mapping Jobs Checklist */}
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
                <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>
                  快照内包含的迁移项目与表映射（{detail.projects.length} 个项目 · {detail.record.summary.mappingJobCount} 个映射 · {detail.record.summary.batchCount} 个批次）
                </span>
                {detail.projects.length > 0 && (
                  <Space size={8}>
                    {!drawerSearch.trim() && (
                      <Button
                        size="small"
                        type="link"
                        style={{ padding: 0 }}
                        onClick={toggleExpandAllDrawerProjects}
                      >
                        {allDrawerProjectsExpanded ? '收起全部' : '展开全部'}
                      </Button>
                    )}
                    {restoreMode === 'SELECTIVE' && (
                      <>
                        <Button
                          size="small"
                          type="link"
                          style={{ padding: 0 }}
                          onClick={() => {
                            const visibleIds = filteredDrawerProjects.map((p) => String(p.id));
                            const visibleChildSet = new Set(
                              filteredDrawerProjects.flatMap((p) => p.jobs.map((j) => String(j.id)))
                            );
                            setSelectedProjectIds((prev) => Array.from(new Set([...prev, ...visibleIds])));
                            setSelectedJobIds((prev) => prev.filter((id) => !visibleChildSet.has(id)));
                          }}
                        >
                          全选当前项目
                        </Button>
                        <Button
                          size="small"
                          type="link"
                          style={{ padding: 0 }}
                          onClick={() => {
                            setSelectedProjectIds([]);
                            setSelectedJobIds([]);
                          }}
                        >
                          清空勾选
                        </Button>
                      </>
                    )}
                  </Space>
                )}
              </div>

              {detail.projects.length > 0 && (
                <Input
                  size="small"
                  allowClear
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  value={drawerSearch}
                  onChange={(e) => setDrawerSearch(e.target.value)}
                  placeholder="搜索项目名称 / 编码 / 表映射任务编码或名称..."
                />
              )}

              {filteredDrawerProjects.length === 0 ? (
                <div
                  style={{
                    padding: 24,
                    textAlign: 'center',
                    borderRadius: 8,
                    border: '1px dashed var(--border-default)',
                    color: 'var(--text-muted)',
                    fontSize: 'var(--fs-xs)',
                  }}
                >
                  {drawerSearch.trim() ? '未匹配到符合搜索条件的项目或表映射' : '该备份快照中暂无迁移项目记录'}
                </div>
              ) : (
                filteredDrawerProjects.map((prj) => {
                  const pid = String(prj.id);
                  const childJobIds = prj.jobs.map((j) => String(j.id));
                  const prjChecked = selectedProjectSet.has(pid);
                  const selectedChildCount = prjChecked
                    ? childJobIds.length
                    : childJobIds.filter((jid) => selectedJobSet.has(jid)).length;
                  const isPrjIndeterminate =
                    !prjChecked && selectedChildCount > 0 && selectedChildCount < childJobIds.length;
                  const isPrjFullyChecked =
                    prjChecked || (childJobIds.length > 0 && selectedChildCount === childJobIds.length);
                  const isExpanded = Boolean(drawerSearch.trim()) || expandedProjectSet.has(pid);
                  return (
                    <div
                      key={pid}
                      style={{
                        borderRadius: 8,
                        border:
                          isPrjFullyChecked || isPrjIndeterminate
                            ? '1px solid var(--accent-blue-border)'
                            : '1px solid var(--border-default)',
                        background:
                          isPrjFullyChecked || isPrjIndeterminate
                            ? 'var(--accent-blue-soft)'
                            : 'var(--bg-surface)',
                        overflow: 'hidden',
                      }}
                    >
                      <div
                        style={{
                          padding: '9px 12px',
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'space-between',
                          gap: 8,
                          borderBottom: isExpanded && prj.jobs.length > 0 ? '1px solid var(--border-muted)' : 'none',
                        }}
                      >
                        <Space size={8} wrap>
                          {prj.jobs.length > 0 && (
                            <button
                              type="button"
                              onClick={() => toggleProjectExpanded(pid)}
                              aria-label={isExpanded ? '折叠映射列表' : '展开映射列表'}
                              style={{
                                border: 'none',
                                background: 'transparent',
                                padding: 0,
                                display: 'inline-flex',
                                alignItems: 'center',
                                cursor: 'pointer',
                                color: 'var(--text-muted)',
                              }}
                            >
                              {isExpanded ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                            </button>
                          )}
                          {restoreMode === 'SELECTIVE' && (
                            <Checkbox
                              checked={isPrjFullyChecked}
                              indeterminate={isPrjIndeterminate}
                              onChange={(e) => toggleProjectSelection(pid, e.target.checked, childJobIds)}
                            />
                          )}
                          <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>{prj.name}</span>
                          <span className="code-inline">{prj.projectCode}</span>
                          {prj.deleted && <StatusPill tone="amber">已删标记</StatusPill>}
                        </Space>
                        <Space size={6} wrap>
                          <StatusPill tone="blue" mono>
                            {isPrjIndeterminate
                              ? `${selectedChildCount}/${prj.jobCount} 映射`
                              : `${prj.jobCount} 映射`}
                          </StatusPill>
                          <StatusPill tone="neutral" mono>
                            {prj.batchCount} 批次
                          </StatusPill>
                        </Space>
                      </div>

                      {isExpanded && prj.jobs.length > 0 && (
                        <div style={{ padding: '6px 12px', display: 'flex', flexDirection: 'column', gap: 4, background: 'var(--bg-surface)' }}>
                          {prj.jobs.map((j) => {
                            const jid = String(j.id);
                            const jobChecked = prjChecked || selectedJobSet.has(jid);
                            return (
                              <div
                                key={jid}
                                style={{
                                  display: 'flex',
                                  alignItems: 'center',
                                  justifyContent: 'space-between',
                                  gap: 8,
                                  padding: '4px 6px',
                                  borderRadius: 5,
                                  background: jobChecked ? 'var(--bg-canvas)' : 'transparent',
                                  fontSize: 'var(--fs-xs)',
                                }}
                              >
                                <Space size={8} style={{ minWidth: 0 }}>
                                  {restoreMode === 'SELECTIVE' && (
                                    <Checkbox
                                      checked={jobChecked}
                                      onChange={(e) =>
                                        toggleJobSelection(pid, childJobIds, jid, e.target.checked)
                                      }
                                    />
                                  )}
                                  <span className="mono" style={{ fontWeight: 500, color: 'var(--text-primary)' }}>
                                    {j.jobCode}
                                  </span>
                                  <span style={{ color: 'var(--text-secondary)' }}>{j.name}</span>
                                  {j.deleted && <StatusPill tone="amber">已删</StatusPill>}
                                </Space>
                                <Space size={6} style={{ flexShrink: 0 }}>
                                  <span className="mono" style={{ color: 'var(--text-muted)' }}>
                                    v{j.version}
                                  </span>
                                  <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                                    {j.snapshotCount} 快照
                                  </span>
                                </Space>
                              </div>
                            );
                          })}
                        </div>
                      )}
                    </div>
                  );
                })
              )}
            </div>
          </Space>
        ) : null}
      </Drawer>
    </Space>
  );
}
