import React, { useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Button,
  Card,
  Col,
  DatePicker,
  Input,
  Modal,
  Popconfirm,
  Radio,
  Row,
  Select,
  Space,
  Table,
  Tabs,
  Tooltip,
  message,
} from 'antd';
import {
  Check,
  Copy,
  Download,
  ExternalLink,
  Pencil,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  ShieldCheck,
  Trash2,
  Upload,
  Users,
} from 'lucide-react';
import { api } from '../api/client';
import type { AuditOperatorDirectoryView, AuditOperatorEntry, MigAuditLog } from '../types/migrator';
import { PageHeader, StatusPill, type PillTone } from '../components/ui/GeistUI';
import { copyTextToClipboard } from '../utils/clipboard';

type RangePickerValue = React.ComponentProps<typeof DatePicker.RangePicker>['value'];

const MODULE_OPTIONS = [
  { value: 'DATASOURCE', label: '数据源 (DATASOURCE)' },
  { value: 'MODULE', label: '业务模块 (MODULE)' },
  { value: 'PROJECT', label: '迁移批次 (PROJECT)' },
  { value: 'JOB', label: '映射任务 (JOB)' },
  { value: 'BATCH', label: '执行记录 (BATCH)' },
  { value: 'DDL', label: '结构迁移 (DDL)' },
  { value: 'DIRTY', label: '脏数据处置 (DIRTY)' },
  { value: 'VERIFY', label: '数据核验 (VERIFY)' },
  { value: 'WATERMARK', label: '增量水位线 (WATERMARK)' },
  { value: 'DICT', label: '代码字典 (DICT)' },
  { value: 'MCP', label: 'AI / MCP 接入 (MCP)' },
  { value: 'META_STORE', label: '系统存储库 (META_STORE)' },
  { value: 'META_BACKUP', label: '配置备份 (META_BACKUP)' },
  { value: 'SYSTEM', label: '系统配置 (SYSTEM)' },
  { value: 'CHAOS_SCAN', label: '雷区体检 (CHAOS_SCAN)' },
  { value: 'ADMIN_AUTH', label: '管理鉴权 (ADMIN_AUTH)' },
];

const MODULE_TONE: Record<string, PillTone> = {
  DATASOURCE: 'neutral',
  MODULE: 'blue',
  PROJECT: 'blue',
  JOB: 'violet',
  BATCH: 'green',
  DDL: 'amber',
  DIRTY: 'red',
  VERIFY: 'blue',
  WATERMARK: 'violet',
  DICT: 'neutral',
  MCP: 'blue',
  META_STORE: 'green',
  META_BACKUP: 'green',
  SYSTEM: 'neutral',
  CHAOS_SCAN: 'amber',
  ADMIN_AUTH: 'violet',
};

const MODULE_LABEL: Record<string, string> = {
  DATASOURCE: '数据源',
  MODULE: '业务模块',
  PROJECT: '迁移批次',
  JOB: '映射任务',
  BATCH: '执行记录',
  DDL: '结构迁移',
  DIRTY: '脏数据',
  VERIFY: '数据核验',
  WATERMARK: '水位线',
  DICT: '代码字典',
  MCP: 'AI / MCP',
  META_STORE: '系统存储库',
  META_BACKUP: '配置备份',
  SYSTEM: '系统配置',
  CHAOS_SCAN: '雷区体检',
  ADMIN_AUTH: '管理鉴权',
};

interface ActionMeta {
  code: string;
  label: string;
  tone: PillTone;
  modules: string[];
}

const ACTION_CATALOG: ActionMeta[] = [
  // 通用与生命周期
  { code: 'CREATE', label: '新建', tone: 'green', modules: ['DATASOURCE', 'MODULE', 'PROJECT', 'JOB', 'DICT'] },
  { code: 'UPDATE', label: '更新', tone: 'blue', modules: ['DATASOURCE', 'MODULE', 'PROJECT', 'JOB', 'DICT'] },
  { code: 'DELETE', label: '删除', tone: 'red', modules: ['DATASOURCE', 'MODULE', 'PROJECT', 'JOB', 'DICT', 'META_BACKUP'] },
  { code: 'MOVE_MODULE', label: '调整所属模块', tone: 'blue', modules: ['PROJECT'] },
  { code: 'REORDER', label: '调整顺序', tone: 'neutral', modules: ['MODULE', 'PROJECT'] },
  { code: 'CLONE', label: '克隆', tone: 'violet', modules: ['PROJECT', 'JOB'] },
  { code: 'RESTORE', label: '回收站恢复', tone: 'green', modules: ['PROJECT', 'JOB'] },
  { code: 'PURGE', label: '永久删除', tone: 'red', modules: ['PROJECT'] },
  { code: 'CLEAR_RECYCLE_BIN', label: '清空回收站', tone: 'red', modules: ['PROJECT'] },
  { code: 'ROLLBACK', label: '快照回滚', tone: 'amber', modules: ['JOB'] },
  // 批量与导入导出
  { code: 'BATCH_ENABLE', label: '批量启用', tone: 'green', modules: ['JOB'] },
  { code: 'BATCH_DISABLE', label: '批量停用', tone: 'amber', modules: ['JOB'] },
  { code: 'BATCH_DELETE', label: '批量删除', tone: 'red', modules: ['JOB'] },
  { code: 'BATCH_RESTORE', label: '批量恢复', tone: 'green', modules: ['JOB'] },
  { code: 'BATCH_UPDATE_CONFIG', label: '批量改配置', tone: 'blue', modules: ['JOB'] },
  { code: 'BATCH_GENERATE', label: '整库批量生成', tone: 'violet', modules: ['JOB'] },
  { code: 'EXPORT', label: '导出配置', tone: 'neutral', modules: ['JOB', 'DICT'] },
  { code: 'IMPORT', label: '导入配置', tone: 'blue', modules: ['JOB', 'DICT'] },
  { code: 'EXPORT_EXCEL', label: '导出 Excel', tone: 'neutral', modules: ['JOB'] },
  { code: 'IMPORT_EXCEL', label: '导入 Excel', tone: 'blue', modules: ['JOB'] },
  { code: 'IMPORT_TEMPLATE', label: '导入迁移模板', tone: 'blue', modules: ['PROJECT'] },
  // 审阅 / 盘点 / 血缘 / 缓存 / 清洗 SQL
  { code: 'FIELD_REVIEW', label: '字段审阅', tone: 'blue', modules: ['JOB'] },
  { code: 'EXPORT_FIELD_REVIEWS', label: '导出审阅清单', tone: 'neutral', modules: ['JOB'] },
  { code: 'POST_SQL_VALIDATE', label: '清洗SQL预检', tone: 'blue', modules: ['JOB'] },
  { code: 'POST_SQL_EXECUTE', label: '清洗SQL试跑', tone: 'violet', modules: ['JOB'] },
  { code: 'MARK_IGNORE_TABLES', label: '标记无需迁移表', tone: 'amber', modules: ['PROJECT'] },
  { code: 'UNMARK_IGNORE_TABLES', label: '恢复待迁表', tone: 'green', modules: ['PROJECT'] },
  { code: 'UPDATE_TABLE_SEQ', label: '更新业务序列表', tone: 'blue', modules: ['PROJECT'] },
  { code: 'APPLY_IMPLICIT_FK_DEPS', label: '应用隐式外键依赖', tone: 'violet', modules: ['PROJECT'] },
  { code: 'REFRESH_CACHE', label: '刷新元数据缓存', tone: 'blue', modules: ['DATASOURCE'] },
  { code: 'REFRESH_CACHE_ALL', label: '刷新全部缓存', tone: 'blue', modules: ['DATASOURCE'] },
  // 执行控制
  { code: 'START', label: '启动迁移', tone: 'green', modules: ['BATCH'] },
  { code: 'PAUSE', label: '暂停迁移', tone: 'amber', modules: ['BATCH'] },
  { code: 'RESUME', label: '断点续传恢复', tone: 'blue', modules: ['BATCH'] },
  { code: 'CANCEL', label: '取消迁移', tone: 'red', modules: ['BATCH'] },
  // 结构迁移 DDL
  { code: 'EXECUTE_CREATE_TABLE', label: '执行建表 DDL', tone: 'amber', modules: ['DDL'] },
  { code: 'EXECUTE_CREATE_INDEX', label: '执行建索引 DDL', tone: 'amber', modules: ['DDL'] },
  { code: 'EXECUTE_CREATE_SEQUENCE', label: '执行建序列 DDL', tone: 'amber', modules: ['DDL'] },
  { code: 'EXECUTE_ALTER_TABLE', label: '执行改表 DDL', tone: 'amber', modules: ['DDL'] },
  { code: 'EXECUTE_DROP_TABLE', label: '执行删表 DDL', tone: 'red', modules: ['DDL'] },
  { code: 'EXECUTE_ALL', label: '执行全量 DDL', tone: 'amber', modules: ['DDL'] },
  // 脏数据处置
  { code: 'FIX_RETRY', label: '修补并重放', tone: 'blue', modules: ['DIRTY'] },
  { code: 'IGNORE', label: '忽略脏数据', tone: 'neutral', modules: ['DIRTY'] },
  { code: 'BATCH_IGNORE', label: '批量忽略脏数据', tone: 'neutral', modules: ['DIRTY'] },
  { code: 'BATCH_RETRY', label: '批量重放脏数据', tone: 'blue', modules: ['DIRTY'] },
  { code: 'RETRY_ALL', label: '一键重放全部脏数据', tone: 'blue', modules: ['DIRTY'] },
  { code: 'RETRANSFORM_REPLAY', label: '按新规则重算重放', tone: 'violet', modules: ['DIRTY'] },
  { code: 'BATCH_PATCH_REPLAY', label: '批量列补丁重放', tone: 'violet', modules: ['DIRTY'] },
  // 核验 / 体检 / 水位线
  { code: 'RUN_VERIFY', label: '执行数据核验', tone: 'blue', modules: ['VERIFY'] },
  { code: 'BUCKET_VERIFY', label: '分桶指纹核验', tone: 'blue', modules: ['VERIFY'] },
  { code: 'BUCKET_REPAIR', label: '分桶差异修复', tone: 'violet', modules: ['VERIFY'] },
  { code: 'FULL_VERIFY_START', label: '启动全量逐行精校', tone: 'blue', modules: ['VERIFY'] },
  { code: 'FULL_VERIFY_CANCEL', label: '取消全量逐行精校', tone: 'amber', modules: ['VERIFY'] },
  { code: 'FULL_VERIFY_REPAIR', label: '全量精校差异修复', tone: 'violet', modules: ['VERIFY'] },
  { code: 'FULL_VERIFY_EXPORT', label: '导出全量精校差异', tone: 'neutral', modules: ['VERIFY'] },
  { code: 'EXPORT_REPORT', label: '导出验收报告', tone: 'neutral', modules: ['VERIFY'] },
  { code: 'EXPORT_CSV', label: '导出核验 CSV', tone: 'neutral', modules: ['VERIFY'] },
  { code: 'APPLY_FIXES', label: '应用体检修复', tone: 'violet', modules: ['CHAOS_SCAN'] },
  { code: 'RESET', label: '重置增量水位线', tone: 'amber', modules: ['WATERMARK'] },
  // 系统 / 存储库 / 备份
  { code: 'UPDATE_BRANDING', label: '更新品牌名称', tone: 'blue', modules: ['SYSTEM'] },
  { code: 'RESET_BRANDING', label: '恢复默认品牌', tone: 'neutral', modules: ['SYSTEM'] },
  { code: 'UPDATE_TUNING', label: '更新性能调优', tone: 'blue', modules: ['SYSTEM'] },
  { code: 'RESET_TUNING', label: '恢复默认调优', tone: 'neutral', modules: ['SYSTEM'] },
  { code: 'UPDATE_IP_DIRECTORY', label: '更新人员IP映射', tone: 'blue', modules: ['SYSTEM'] },
  { code: 'RESET_IP_DIRECTORY', label: '恢复默认IP映射', tone: 'neutral', modules: ['SYSTEM'] },
  { code: 'EVICT_POOL', label: '释放连接池', tone: 'amber', modules: ['SYSTEM'] },
  { code: 'SWITCH_STORAGE', label: '切换系统存储库', tone: 'amber', modules: ['META_STORE'] },
  { code: 'UPDATE_CONFIG', label: '更新策略配置', tone: 'blue', modules: ['MCP', 'META_BACKUP'] },
  { code: 'CREATE_MANUAL', label: '手动创建备份', tone: 'green', modules: ['META_BACKUP'] },
  { code: 'UPLOAD', label: '上传备份文件', tone: 'blue', modules: ['META_BACKUP'] },
  { code: 'RESTORE_FULL', label: '全量恢复备份', tone: 'amber', modules: ['META_BACKUP'] },
  { code: 'RESTORE_SELECTIVE', label: '选择性恢复备份', tone: 'amber', modules: ['META_BACKUP'] },
  // AI / MCP & 鉴权
  { code: 'VERIFY', label: '管理密码校验', tone: 'green', modules: ['ADMIN_AUTH'] },
  { code: 'VERIFY_FAIL', label: '管理密码校验失败', tone: 'red', modules: ['ADMIN_AUTH'] },
  { code: 'ACCESS_DENIED', label: '访问被拒绝', tone: 'red', modules: ['MCP', 'ADMIN_AUTH'] },
  { code: 'DENIED', label: '只读策略拦截', tone: 'red', modules: ['MCP', 'ADMIN_AUTH'] },
  { code: 'MIG_QUERY_PLATFORM', label: 'MCP·查平台概览', tone: 'neutral', modules: ['MCP'] },
  { code: 'MIG_INSPECT_METADATA', label: 'MCP·探查元数据', tone: 'neutral', modules: ['MCP'] },
  { code: 'MIG_QUERY_PROJECTS_AND_DICTS', label: 'MCP·查项目与字典', tone: 'neutral', modules: ['MCP'] },
  { code: 'MIG_QUERY_JOBS', label: 'MCP·查映射任务', tone: 'neutral', modules: ['MCP'] },
  { code: 'MIG_QUERY_RUNTIME_AND_AUDIT', label: 'MCP·查运行与审计', tone: 'neutral', modules: ['MCP'] },
  { code: 'MIG_DESIGN_AND_DRYRUN', label: 'MCP·智能设计与试跑', tone: 'blue', modules: ['MCP'] },
  { code: 'MIG_UPSERT_PROJECT', label: 'MCP·建改项目', tone: 'blue', modules: ['MCP'] },
  { code: 'MIG_UPSERT_DICT', label: 'MCP·建改字典', tone: 'blue', modules: ['MCP'] },
  { code: 'MIG_CREATE_MAPPING_JOB', label: 'MCP·新建任务', tone: 'green', modules: ['MCP'] },
  { code: 'MIG_UPDATE_MAPPING_JOB', label: 'MCP·修改任务', tone: 'blue', modules: ['MCP'] },
  { code: 'MIG_BATCH_GENERATE_JOBS', label: 'MCP·批量生成任务', tone: 'violet', modules: ['MCP'] },
];

const ACTION_META_MAP: Record<string, ActionMeta> = Object.fromEntries(
  ACTION_CATALOG.map((item) => [item.code, item])
);

function getActionLabel(action?: string): string {
  if (!action) return '-';
  const upper = action.trim().toUpperCase();
  const meta = ACTION_META_MAP[upper];
  if (meta) return meta.label;
  if (upper.startsWith('EXECUTE_')) {
    return `执行 ${upper.slice('EXECUTE_'.length)}`;
  }
  if (upper.startsWith('RESTORE_')) {
    return `恢复备份 (${upper.slice('RESTORE_'.length)})`;
  }
  if (upper.startsWith('MIG_')) {
    return `MCP·${upper.slice('MIG_'.length).toLowerCase()}`;
  }
  return action;
}

function getActionTone(action?: string): PillTone {
  if (!action) return 'neutral';
  const upper = action.trim().toUpperCase();
  const meta = ACTION_META_MAP[upper];
  if (meta) return meta.tone;
  if (upper.includes('DELETE') || upper.includes('PURGE') || upper.includes('CANCEL') || upper.includes('DENIED')) {
    return 'red';
  }
  if (upper.includes('CREATE') || upper.includes('START') || upper.includes('RESTORE') || upper.includes('ENABLE')) {
    return 'green';
  }
  if (upper.includes('EXECUTE') || upper.includes('DISABLE') || upper.includes('PAUSE') || upper.includes('RESET')) {
    return 'amber';
  }
  if (upper.includes('UPDATE') || upper.includes('IMPORT') || upper.includes('VERIFY') || upper.includes('RETRY')) {
    return 'blue';
  }
  return 'neutral';
}

interface AuditFilters {
  clientIp: string;
  module?: string;
  action?: string;
  status?: string;
  keyword: string;
}

const EMPTY_FILTERS: AuditFilters = {
  clientIp: '',
  module: undefined,
  action: undefined,
  status: undefined,
  keyword: '',
};

function formatTimeRangeParams(range: RangePickerValue): { startTime?: string; endTime?: string } {
  return {
    startTime: range?.[0] ? range[0].format('YYYY-MM-DD HH:mm:ss') : undefined,
    endTime: range?.[1] ? range[1].format('YYYY-MM-DD HH:mm:ss') : undefined,
  };
}

function csvCell(v: unknown): string {
  let s = v == null ? '' : String(v);
  if (/^[=+@\t\r]/.test(s) || (s.startsWith('-') && !/^-\d+(\.\d+)?$/.test(s))) {
    s = `'${s}`;
  }
  if (/[",\r\n]/.test(s)) {
    return `"${s.replace(/"/g, '""')}"`;
  }
  return s;
}

export default function AuditLogsPage() {
  const navigate = useNavigate();
  const [records, setRecords] = useState<MigAuditLog[]>([]);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [loading, setLoading] = useState(false);
  const [copiedId, setCopiedId] = useState<string | null>(null);

  const [myIp, setMyIp] = useState<string>('');
  const [myOperatorName, setMyOperatorName] = useState<string>('');
  const [observedActions, setObservedActions] = useState<string[]>([]);
  const [draftFilters, setDraftFilters] = useState<AuditFilters>(EMPTY_FILTERS);
  const [appliedFilters, setAppliedFilters] = useState<AuditFilters>(EMPTY_FILTERS);
  const [timeRange, setTimeRange] = useState<RangePickerValue>(null);
  const [appliedTimeRange, setAppliedTimeRange] = useState<RangePickerValue>(null);

  // 人员 IP 映射管理弹窗状态
  const [dirModalOpen, setDirModalOpen] = useState(false);
  const [dirTab, setDirTab] = useState<'list' | 'import'>('list');
  const [dirLoading, setDirLoading] = useState(false);
  const [dirSaving, setDirSaving] = useState(false);
  const [dirData, setDirData] = useState<AuditOperatorDirectoryView | null>(null);
  const [dirSearch, setDirSearch] = useState('');
  const [editIp, setEditIp] = useState('');
  const [editName, setEditName] = useState('');
  const [editingOriginalIp, setEditingOriginalIp] = useState<string | null>(null);
  const [importText, setImportText] = useState('');
  const [importMode, setImportMode] = useState<'MERGE' | 'REPLACE'>('MERGE');

  const refreshClientIdentity = () => {
    api
      .getClientIp()
      .then((r) => {
        setMyIp(r.clientIp || '');
        setMyOperatorName(r.operatorName || '');
      })
      .catch(() => {});
  };

  const loadDirectory = async () => {
    setDirLoading(true);
    try {
      const view = await api.listAuditOperators();
      setDirData(view);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载人员 IP 映射失败');
    } finally {
      setDirLoading(false);
    }
  };

  const handleOpenDirectoryModal = () => {
    setDirModalOpen(true);
    setDirTab('list');
    setDirSearch('');
    setImportText('');
    setImportMode('MERGE');
    setEditingOriginalIp(null);
    setEditIp('');
    setEditName('');
    loadDirectory();
  };

  const handleDirectoryMutated = (nextView: AuditOperatorDirectoryView) => {
    setDirData(nextView);
    refreshClientIdentity();
    loadLogs(page, pageSize, appliedFilters, appliedTimeRange);
  };

  const doSaveOperator = async (ip: string, name: string) => {
    setDirSaving(true);
    try {
      let view = await api.upsertAuditOperator({ ip, name });
      if (editingOriginalIp && editingOriginalIp !== ip) {
        view = await api.deleteAuditOperator(editingOriginalIp);
      }
      setEditIp('');
      setEditName('');
      setEditingOriginalIp(null);
      message.success(`已保存映射：${name} (${ip})`);
      handleDirectoryMutated(view);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '保存映射失败');
    } finally {
      setDirSaving(false);
    }
  };

  const handleSaveOperator = async () => {
    const ip = editIp.trim();
    const name = editName.trim();
    if (!name) {
      message.warning('请输入姓名');
      return;
    }
    if (!ip) {
      message.warning('请输入终端 IP');
      return;
    }
    const conflictEntry = (dirData?.entries || []).find((entry) => entry.ip === ip);
    if (editingOriginalIp && editingOriginalIp !== ip && conflictEntry) {
      Modal.confirm({
        title: '目标终端 IP 已绑定其他同事',
        content: `终端 IP「${ip}」当前已映射到「${conflictEntry.name}」。继续保存将把该 IP 覆盖为「${name}」，并移除原 IP「${editingOriginalIp}」的映射，是否确认覆盖？`,
        okText: '确认覆盖',
        cancelText: '取消',
        okButtonProps: { danger: true },
        onOk: () => doSaveOperator(ip, name),
      });
      return;
    }
    if (!editingOriginalIp && conflictEntry && conflictEntry.name !== name) {
      Modal.confirm({
        title: '该终端 IP 已存在映射',
        content: `终端 IP「${ip}」当前已映射到「${conflictEntry.name}」，继续保存将覆盖为「${name}」，是否确认覆盖？`,
        okText: '确认覆盖',
        cancelText: '取消',
        okButtonProps: { danger: true },
        onOk: () => doSaveOperator(ip, name),
      });
      return;
    }
    await doSaveOperator(ip, name);
  };

  const handleDeleteOperator = async (entry: AuditOperatorEntry) => {
    setDirSaving(true);
    try {
      const view = await api.deleteAuditOperator(entry.ip);
      if (editingOriginalIp === entry.ip) {
        setEditingOriginalIp(null);
        setEditIp('');
        setEditName('');
      }
      message.success(`已删除：${entry.name} (${entry.ip})`);
      handleDirectoryMutated(view);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '删除映射失败');
    } finally {
      setDirSaving(false);
    }
  };

  const executeImportOperatorsText = async () => {
    setDirSaving(true);
    try {
      const res = await api.importAuditOperatorsText({ text: importText, mode: importMode });
      const skipHint =
        res.skippedLines && res.skippedLines.length > 0
          ? `，忽略 ${res.skippedLines.length} 行无法识别内容`
          : '';
      message.success(
        `导入完成：识别 ${res.parsedCount} 条（新增 ${res.addedCount}，更新 ${res.updatedCount}${skipHint}）`
      );
      setImportText('');
      setDirTab('list');
      handleDirectoryMutated(res.directory);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量导入失败');
    } finally {
      setDirSaving(false);
    }
  };

  const handleImportOperatorsText = async () => {
    if (!importText.trim()) {
      message.warning('请粘贴需要导入的姓名与 IP 名单');
      return;
    }
    if (importMode === 'REPLACE') {
      Modal.confirm({
        title: '高危确认：全量覆盖现有人员 IP 映射名单？',
        content: `当前已配置 ${dirData?.totalCount ?? 0} 位同事的 IP 映射，选择「全量覆盖 (REPLACE)」将清空原有全部映射，仅保留本次粘贴解析出的名单。确认继续？`,
        okText: '确认全量覆盖',
        cancelText: '取消',
        okButtonProps: { danger: true },
        onOk: () => executeImportOperatorsText(),
      });
      return;
    }
    await executeImportOperatorsText();
  };

  const handleResetOperators = async () => {
    setDirSaving(true);
    try {
      const view = await api.resetAuditOperators();
      setEditingOriginalIp(null);
      setEditIp('');
      setEditName('');
      message.success(`已恢复内置默认名单（共 ${view.totalCount} 人）`);
      handleDirectoryMutated(view);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '恢复默认名单失败');
    } finally {
      setDirSaving(false);
    }
  };

  const filteredDirectoryEntries = useMemo(() => {
    const entries = dirData?.entries || [];
    const q = dirSearch.trim().toLowerCase();
    if (!q) return entries;
    return entries.filter(
      (item) => item.name.toLowerCase().includes(q) || item.ip.toLowerCase().includes(q)
    );
  }, [dirData, dirSearch]);

  const loadLogs = async (
    p = page,
    ps = pageSize,
    nextFilters?: AuditFilters,
    nextTimeRange?: RangePickerValue
  ) => {
    const active = nextFilters ?? appliedFilters;
    const activeRange = nextTimeRange !== undefined ? nextTimeRange : appliedTimeRange;
    if (nextFilters) {
      setAppliedFilters(nextFilters);
    }
    if (nextTimeRange !== undefined) {
      setAppliedTimeRange(nextTimeRange);
    }
    const { startTime, endTime } = formatTimeRangeParams(activeRange);
    setLoading(true);
    try {
      const res = await api.pageAuditLogs({
        clientIp: active.clientIp.trim() || undefined,
        module: active.module,
        action: active.action?.trim() || undefined,
        status: active.status || undefined,
        keyword: active.keyword.trim() || undefined,
        startTime,
        endTime,
        page: p,
        pageSize: ps,
      });
      setRecords(res.records || []);
      setTotal(res.total || 0);
      setPage(res.page || p);
      setPageSize(res.pageSize || ps);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载审计日志失败');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    refreshClientIdentity();
    loadLogs(1, pageSize, EMPTY_FILTERS, null);
  }, []);

  useEffect(() => {
    let active = true;
    api
      .listAuditActions(draftFilters.module)
      .then((list) => {
        if (active) {
          setObservedActions(Array.isArray(list) ? list : []);
        }
      })
      .catch(() => {
        if (active) setObservedActions([]);
      });
    return () => {
      active = false;
    };
  }, [draftFilters.module]);

  const actionOptions = useMemo(() => {
    const selectedModule = draftFilters.module;
    const seen = new Set<string>();
    const list: { value: string; label: string; searchText: string }[] = [];
    const pushCode = (code: string) => {
      const upper = code.trim().toUpperCase();
      if (!upper || seen.has(upper)) return;
      seen.add(upper);
      const cn = getActionLabel(upper);
      const display = cn !== upper ? `${cn} (${upper})` : upper;
      list.push({
        value: upper,
        label: display,
        searchText: `${cn} ${upper}`.toLowerCase(),
      });
    };

    for (const item of ACTION_CATALOG) {
      if (!selectedModule || item.modules.includes(selectedModule)) {
        pushCode(item.code);
      }
    }
    for (const code of observedActions) {
      pushCode(code);
    }
    if (draftFilters.action) {
      pushCode(draftFilters.action);
    }
    return list;
  }, [draftFilters.module, draftFilters.action, observedActions]);

  const appliedTimeParams = formatTimeRangeParams(appliedTimeRange);
  const hasTimeRange = Boolean(appliedTimeParams.startTime || appliedTimeParams.endTime);

  const isFilteringMyIp = Boolean(myIp && appliedFilters.clientIp.trim() === myIp);

  const handleToggleMyIp = () => {
    if (!myIp) return;
    const next: AuditFilters = {
      ...draftFilters,
      clientIp: isFilteringMyIp ? '' : myIp,
    };
    setDraftFilters(next);
    loadLogs(1, pageSize, next, timeRange);
  };

  const handleSearch = () => {
    loadLogs(1, pageSize, { ...draftFilters }, timeRange);
  };

  const handleReset = () => {
    setDraftFilters(EMPTY_FILTERS);
    setTimeRange(null);
    loadLogs(1, pageSize, EMPTY_FILTERS, null);
  };

  const handleExportCsv = () => {
    if (records.length === 0) {
      message.warning('当前没有可导出的审计日志');
      return;
    }
    const headers = [
      '操作时间',
      '姓名',
      '终端IP',
      '模块',
      '动作',
      '操作对象',
      '执行结果',
      '关联批次ID',
      '操作详情',
      '错误信息',
    ];
    const rows = records.map((r) =>
      [
        r.createdAt ? r.createdAt.replace('T', ' ').slice(0, 19) : '',
        r.operatorName || '',
        r.clientIp || '',
        `${r.module || ''}${MODULE_LABEL[r.module] ? ` (${MODULE_LABEL[r.module]})` : ''}`,
        r.action
          ? getActionLabel(r.action) !== r.action
            ? `${getActionLabel(r.action)} (${r.action})`
            : r.action
          : '',
        r.resourceName || '',
        r.status === 'SUCCESS' ? '成功' : r.status === 'FAILED' ? '失败' : r.status || '',
        r.projectId || '',
        r.detailText || '',
        r.errorMsg || '',
      ]
        .map(csvCell)
        .join(',')
    );
    const csvContent = `\uFEFF${[headers.map(csvCell).join(','), ...rows].join('\r\n')}`;
    const blob = new Blob([csvContent], { type: 'text/csv;charset=utf-8;' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    const nowTag = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14);
    a.href = url;
    a.download = `audit_logs_${nowTag}.csv`;
    a.click();
    URL.revokeObjectURL(url);
    message.success(`已导出当前页 ${records.length} 条 / 共匹配 ${total.toLocaleString()} 条`);
  };

  const handleCopyDetail = async (r: MigAuditLog) => {
    const lines = [
      `时间: ${r.createdAt ? r.createdAt.replace('T', ' ').slice(0, 19) : '-'}`,
      ...(r.operatorName ? [`姓名: ${r.operatorName}`] : []),
      `终端IP: ${r.clientIp}`,
      `模块: ${r.module} (${MODULE_LABEL[r.module] || r.module})`,
      `动作: ${getActionLabel(r.action)} (${r.action})`,
      `操作对象: ${r.resourceName || '-'}`,
      `结果: ${r.status}`,
      ...(r.projectId ? [`关联迁移批次ID: ${r.projectId}`] : []),
      ...(r.detailText ? [`详情:\n${r.detailText}`] : []),
      ...(r.errorMsg ? [`错误信息:\n${r.errorMsg}`] : []),
    ];
    const ok = await copyTextToClipboard(lines.join('\n'));
    if (ok) {
      setCopiedId(r.id);
      message.success('已复制审计详情');
      setTimeout(() => {
        setCopiedId((prev) => (prev === r.id ? null : prev));
      }, 2000);
    } else {
      message.error('复制失败，请手动选中复制');
    }
  };

  return (
    <div>
      <PageHeader
        title="操作审计日志"
        subtitle="免登录内网直连模式，自动按客户端固定 IP 留痕所有高危操作（建表 DDL、任务修改、执行启停、清空重导、脏数据修补与报告导出）"
        extra={
          <Space size={8}>
            {myIp && (
              <Tooltip
                title={
                  isFilteringMyIp
                    ? '当前已按本机 IP 筛选，点击取消筛选（后端直接读取 RemoteAddr）'
                    : '点击一键筛选当前终端 IP 的操作日志（后端直接读取 HttpServletRequest.getRemoteAddr()）'
                }
              >
                <span
                  role="button"
                  tabIndex={0}
                  onClick={handleToggleMyIp}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      handleToggleMyIp();
                    }
                  }}
                  style={{ cursor: 'pointer', display: 'inline-flex' }}
                >
                  <StatusPill tone={isFilteringMyIp ? 'green' : 'blue'} mono dot>
                    {myOperatorName ? `当前终端: ${myOperatorName} · ${myIp}` : `当前终端 IP: ${myIp}`}
                    {isFilteringMyIp ? ' · 已筛选' : ''}
                  </StatusPill>
                </span>
              </Tooltip>
            )}
            <Button
              icon={<Users size={14} strokeWidth={1.8} />}
              onClick={handleOpenDirectoryModal}
            >
              人员 IP 映射
            </Button>
            <Tooltip title="导出当前页展示的审计日志为 UTF-8 CSV 文件（如需更多记录可调整分页大小）">
              <Button
                icon={<Download size={14} strokeWidth={1.8} />}
                disabled={records.length === 0}
                onClick={handleExportCsv}
              >
                导出当前页 CSV
              </Button>
            </Tooltip>
            <Button
              icon={<RefreshCw size={14} strokeWidth={1.8} />}
              onClick={() => loadLogs(page, pageSize, appliedFilters, appliedTimeRange)}
            >
              刷新
            </Button>
          </Space>
        }
      />

      <Card size="small" style={{ marginBottom: 12 }}>
        <Row gutter={[8, 8]} align="middle">
          <Col xs={24} sm={12} lg={5}>
            <Input
              size="small"
              allowClear
              placeholder="姓名或终端 IP（如 苏鑫哲 / 99.6.）"
              value={draftFilters.clientIp}
              onChange={(e) => {
                const val = e.target.value;
                const next = { ...draftFilters, clientIp: val };
                setDraftFilters(next);
                if (val === '' && appliedFilters.clientIp !== '') {
                  loadLogs(1, pageSize, next);
                }
              }}
              onPressEnter={handleSearch}
            />
          </Col>
          <Col xs={24} sm={12} lg={5}>
            <Select
              size="small"
              allowClear
              style={{ width: '100%' }}
              listHeight={400}
              placeholder="按功能模块筛选"
              value={draftFilters.module}
              onChange={(v) => {
                const keepAction =
                  draftFilters.action &&
                  (!v ||
                    !ACTION_META_MAP[draftFilters.action] ||
                    ACTION_META_MAP[draftFilters.action].modules.includes(v));
                const next: AuditFilters = {
                  ...draftFilters,
                  module: v,
                  action: keepAction ? draftFilters.action : undefined,
                };
                setDraftFilters(next);
                loadLogs(1, pageSize, next);
              }}
              options={MODULE_OPTIONS}
            />
          </Col>
          <Col xs={24} sm={12} lg={5}>
            <Select
              size="small"
              allowClear
              showSearch
              style={{ width: '100%' }}
              listHeight={380}
              popupMatchSelectWidth={false}
              styles={{ popup: { root: { minWidth: 260, maxWidth: 400 } } }}
              placeholder="按操作动作筛选"
              optionFilterProp="label"
              filterOption={(input, option) => {
                const q = input.trim().toLowerCase();
                if (!q) return true;
                const item = option as { label?: string; value?: string; searchText?: string } | undefined;
                return (item?.searchText || `${item?.label || ''} ${item?.value || ''}`.toLowerCase()).includes(q);
              }}
              value={draftFilters.action}
              onChange={(v) => {
                const next: AuditFilters = { ...draftFilters, action: v };
                setDraftFilters(next);
                loadLogs(1, pageSize, next);
              }}
              options={actionOptions}
            />
          </Col>
          <Col xs={24} sm={12} lg={4}>
            <Select
              size="small"
              allowClear
              style={{ width: '100%' }}
              placeholder="执行结果"
              value={draftFilters.status}
              onChange={(v) => {
                const next = { ...draftFilters, status: v };
                setDraftFilters(next);
                loadLogs(1, pageSize, next);
              }}
              options={[
                { value: 'SUCCESS', label: '成功' },
                { value: 'FAILED', label: '失败' },
              ]}
            />
          </Col>
          <Col xs={24} sm={12} lg={5}>
            <Input
              size="small"
              allowClear
              placeholder="搜索姓名、对象名称或详情关键词"
              value={draftFilters.keyword}
              onChange={(e) => {
                const val = e.target.value;
                const next = { ...draftFilters, keyword: val };
                setDraftFilters(next);
                if (val === '' && appliedFilters.keyword !== '') {
                  loadLogs(1, pageSize, next);
                }
              }}
              onPressEnter={handleSearch}
            />
          </Col>
          <Col xs={24} sm={16} lg={10}>
            <DatePicker.RangePicker
              size="small"
              showTime
              allowClear
              style={{ width: '100%' }}
              placeholder={['开始时间', '结束时间']}
              value={timeRange}
              onChange={(values) => {
                setTimeRange(values);
                loadLogs(1, pageSize, draftFilters, values);
              }}
            />
          </Col>
          <Col xs={24} sm={8} lg={14} style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <Space size={6}>
              <Button
                size="small"
                type="primary"
                icon={<Search size={13} strokeWidth={2} />}
                onClick={handleSearch}
              >
                查询
              </Button>
              <Button
                size="small"
                icon={<RotateCcw size={13} strokeWidth={1.8} />}
                onClick={handleReset}
              >
                重置
              </Button>
            </Space>
          </Col>
        </Row>
      </Card>

      <Card
        size="small"
        styles={{ body: { padding: 0 } }}
        title={
          <Space size={8} wrap>
            <ShieldCheck size={15} strokeWidth={1.8} />
            <span>审计流水记录</span>
            <StatusPill tone="neutral" mono>
              共 {total.toLocaleString()} 条
            </StatusPill>
            {appliedFilters.action && (
              <StatusPill tone={getActionTone(appliedFilters.action)}>
                动作：{getActionLabel(appliedFilters.action)}
              </StatusPill>
            )}
            {appliedFilters.status && (
              <StatusPill tone={appliedFilters.status === 'SUCCESS' ? 'green' : 'red'}>
                执行结果：{appliedFilters.status === 'SUCCESS' ? '仅成功' : '仅失败'}
              </StatusPill>
            )}
            {hasTimeRange && (
              <StatusPill tone="blue" mono>
                时间范围：{appliedTimeParams.startTime || '不限'} ~ {appliedTimeParams.endTime || '不限'}
              </StatusPill>
            )}
          </Space>
        }
      >
        <Table<MigAuditLog>
          size="small"
          rowKey="id"
          loading={loading}
          scroll={{ x: 1160 }}
          dataSource={records}
          expandable={{
            rowExpandable: (r) => Boolean(r.detailText || r.errorMsg || r.projectId),
            expandedRowRender: (r) => {
              const workspaceUrl = r.projectId ? `/projects/${r.projectId}/workspace` : null;
              return (
                <div
                  style={{
                    padding: '10px 14px',
                    borderRadius: 8,
                    background: 'var(--bg-canvas)',
                    border: '1px solid var(--border-default)',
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
                    <Space size={8} wrap>
                      <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)' }}>
                        完整操作详情
                      </span>
                      {workspaceUrl && (
                        <a
                          href={workspaceUrl}
                          onClick={(e) => {
                            if (!e.metaKey && !e.ctrlKey && !e.shiftKey && e.button === 0) {
                              e.preventDefault();
                              navigate(workspaceUrl);
                            }
                          }}
                          style={{
                            display: 'inline-flex',
                            alignItems: 'center',
                            gap: 4,
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--accent-blue-text)',
                          }}
                        >
                          <ExternalLink size={12} strokeWidth={1.8} />
                          <span>进入关联批次工作台</span>
                          <span className="mono">(#{r.projectId})</span>
                        </a>
                      )}
                    </Space>
                    <Button
                      size="small"
                      icon={
                        copiedId === r.id ? (
                          <Check size={12} color="var(--status-green)" />
                        ) : (
                          <Copy size={12} strokeWidth={1.8} />
                        )
                      }
                      onClick={() => handleCopyDetail(r)}
                    >
                      {copiedId === r.id ? '已复制' : '复制详情'}
                    </Button>
                  </div>
                  {r.detailText && (
                    <div
                      className="mono"
                      style={{
                        padding: '8px 10px',
                        borderRadius: 6,
                        background: 'var(--bg-surface)',
                        border: '1px solid var(--border-default)',
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-primary)',
                        whiteSpace: 'pre-wrap',
                        wordBreak: 'break-word',
                        lineHeight: 1.55,
                      }}
                    >
                      {r.detailText}
                    </div>
                  )}
                  {r.errorMsg && (
                    <div
                      className="mono"
                      style={{
                        padding: '8px 10px',
                        borderRadius: 6,
                        background: 'var(--status-red-soft)',
                        border: '1px solid var(--status-red-border)',
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--status-red-text)',
                        whiteSpace: 'pre-wrap',
                        wordBreak: 'break-word',
                        lineHeight: 1.55,
                      }}
                    >
                      错误信息：{r.errorMsg}
                    </div>
                  )}
                </div>
              );
            },
          }}
          pagination={{
            current: page,
            pageSize,
            total,
            showSizeChanger: true,
            pageSizeOptions: [20, 50, 100],
            showTotal: (t) => `共 ${t.toLocaleString()} 条`,
            onChange: (p, ps) => loadLogs(p, ps, appliedFilters, appliedTimeRange),
          }}
          columns={[
            {
              title: '操作时间',
              dataIndex: 'createdAt',
              width: 176,
              render: (v?: string) => (
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', whiteSpace: 'nowrap' }}>
                  {v ? v.replace('T', ' ').slice(0, 19) : '-'}
                </span>
              ),
            },
            {
              title: '姓名',
              dataIndex: 'operatorName',
              width: 96,
              render: (v?: string) =>
                v ? (
                  <span style={{ fontWeight: 500, color: 'var(--text-primary)', whiteSpace: 'nowrap' }}>
                    {v}
                  </span>
                ) : null,
            },
            {
              title: '终端 IP',
              dataIndex: 'clientIp',
              width: 148,
              render: (v: string) => (
                <StatusPill tone="neutral" mono>
                  {v}
                </StatusPill>
              ),
            },
            {
              title: '模块',
              dataIndex: 'module',
              width: 108,
              render: (v: string) => (
                <StatusPill tone={MODULE_TONE[v] || 'neutral'}>
                  {MODULE_LABEL[v] || v}
                </StatusPill>
              ),
            },
            {
              title: '动作',
              dataIndex: 'action',
              width: 156,
              ellipsis: true,
              render: (v: string) => {
                const label = getActionLabel(v);
                return (
                  <Tooltip title={label !== v ? `${label} (${v})` : v} placement="topLeft">
                    <span style={{ display: 'inline-flex', maxWidth: '100%' }}>
                      <StatusPill
                        tone={getActionTone(v)}
                        style={{
                          maxWidth: '100%',
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                        }}
                      >
                        {label}
                      </StatusPill>
                    </span>
                  </Tooltip>
                );
              },
            },
            {
              title: '操作对象',
              dataIndex: 'resourceName',
              width: 156,
              ellipsis: true,
              render: (v?: string) => (
                <Tooltip title={v || '-'} placement="topLeft">
                  <span className="mono" style={{ fontWeight: 600 }}>
                    {v || '-'}
                  </span>
                </Tooltip>
              ),
            },
            {
              title: '操作详情',
              dataIndex: 'detailText',
              ellipsis: true,
              render: (v: string | undefined, r: MigAuditLog) => {
                const fullText = r.errorMsg ? `${v || '-'} (${r.errorMsg})` : v || '-';
                return (
                  <Tooltip title={fullText} placement="topLeft">
                    <span>
                      {v || '-'}
                      {r.errorMsg && (
                        <span style={{ color: 'var(--status-red-text)', marginLeft: 6 }}>
                          ({r.errorMsg})
                        </span>
                      )}
                    </span>
                  </Tooltip>
                );
              },
            },
            {
              title: '结果',
              dataIndex: 'status',
              width: 88,
              align: 'right',
              render: (st: string) => (
                <StatusPill tone={st === 'SUCCESS' ? 'green' : 'red'} dot>
                  {st === 'SUCCESS' ? '成功' : '失败'}
                </StatusPill>
              ),
            },
          ]}
        />
      </Card>

      <Modal
        title={
          <Space size={8}>
            <Users size={16} strokeWidth={1.8} />
            <span>人员 IP 映射管理</span>
            {dirData && (
              <StatusPill tone="neutral" mono>
                共 {dirData.totalCount} 人
              </StatusPill>
            )}
            {dirData && (
              <StatusPill tone={dirData.customized ? 'blue' : 'green'}>
                {dirData.customized ? '已自定义（data 持久化）' : '内置默认名单'}
              </StatusPill>
            )}
          </Space>
        }
        open={dirModalOpen}
        onCancel={() => setDirModalOpen(false)}
        width="min(720px, 94vw)"
        centered
        destroyOnHidden
        styles={{
          body: {
            maxHeight: 'calc(100vh - 220px)',
            overflowY: 'auto',
            paddingRight: 4,
          },
        }}
        footer={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <Popconfirm
              title="确认恢复内置默认名单？"
              description={`将清除本地自定义修改并恢复 JAR 内置的 ${dirData?.builtInCount ?? 0} 位同事映射`}
              okText="确认恢复"
              cancelText="取消"
              disabled={!dirData?.customized || dirSaving}
              onConfirm={handleResetOperators}
            >
              <Button
                icon={<RotateCcw size={13} strokeWidth={1.8} />}
                disabled={!dirData?.customized || dirSaving}
              >
                恢复内置默认 ({dirData?.builtInCount ?? 0} 人)
              </Button>
            </Popconfirm>
            <Button onClick={() => setDirModalOpen(false)}>关闭</Button>
          </div>
        }
      >
        <Tabs
          activeKey={dirTab}
          onChange={(k) => setDirTab(k as 'list' | 'import')}
          items={[
            {
              key: 'list',
              label: `人员名单 (${dirData?.totalCount ?? 0})`,
              children: (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                  <div className="form-section-group">
                    <div className="form-section-title">
                      {editingOriginalIp ? `编辑映射 (${editingOriginalIp})` : '新增 / 更新映射'}
                    </div>
                    <Row gutter={12} align="middle">
                      <Col span={8}>
                        <Input
                          placeholder="姓名（如 苏鑫哲）"
                          maxLength={40}
                          value={editName}
                          onChange={(e) => setEditName(e.target.value)}
                          onPressEnter={handleSaveOperator}
                        />
                      </Col>
                      <Col span={10}>
                        <Input
                          className="mono"
                          placeholder="终端 IP（如 99.6.147.81）"
                          maxLength={64}
                          value={editIp}
                          onChange={(e) => setEditIp(e.target.value)}
                          onPressEnter={handleSaveOperator}
                        />
                      </Col>
                      <Col span={6} style={{ display: 'flex', justifyContent: 'flex-end', gap: 6 }}>
                        <Button
                          type="primary"
                          icon={<Plus size={13} strokeWidth={2} />}
                          loading={dirSaving}
                          onClick={handleSaveOperator}
                        >
                          {editingOriginalIp ? '保存' : '添加'}
                        </Button>
                        {editingOriginalIp && (
                          <Button
                            onClick={() => {
                              setEditingOriginalIp(null);
                              setEditIp('');
                              setEditName('');
                            }}
                          >
                            取消
                          </Button>
                        )}
                      </Col>
                    </Row>
                  </div>

                  <Row gutter={12} align="middle">
                    <Col span={11}>
                      <Input
                        allowClear
                        prefix={<Search size={13} style={{ color: 'var(--text-subtle)' }} />}
                        placeholder="按姓名或 IP 筛选当前名单"
                        value={dirSearch}
                        onChange={(e) => setDirSearch(e.target.value)}
                      />
                    </Col>
                    <Col
                      span={13}
                      style={{
                        textAlign: 'right',
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-muted)',
                        whiteSpace: 'nowrap',
                      }}
                    >
                      未匹配到姓名的 IP 在审计日志中自动留空
                    </Col>
                  </Row>

                  <Table<AuditOperatorEntry>
                    size="small"
                    rowKey="ip"
                    loading={dirLoading}
                    dataSource={filteredDirectoryEntries}
                    rowClassName={(record) => (editingOriginalIp === record.ip ? 'audit-dir-row-editing' : '')}
                    pagination={{
                      pageSize: 6,
                      size: 'small',
                      showTotal: (t) => `共 ${t} 条`,
                    }}
                    columns={[
                      {
                        title: '姓名',
                        dataIndex: 'name',
                        width: 130,
                        render: (v: string) => (
                          <span style={{ fontWeight: 500, color: 'var(--text-primary)' }}>{v}</span>
                        ),
                      },
                      {
                        title: '终端 IP',
                        dataIndex: 'ip',
                        width: 168,
                        render: (v: string) => (
                          <StatusPill tone="neutral" mono>
                            {v}
                          </StatusPill>
                        ),
                      },
                      {
                        title: '来源',
                        dataIndex: 'builtIn',
                        width: 88,
                        render: (builtIn: boolean) => (
                          <StatusPill tone={builtIn ? 'neutral' : 'blue'}>
                            {builtIn ? '内置' : '自定义'}
                          </StatusPill>
                        ),
                      },
                      {
                        title: '操作',
                        width: 148,
                        align: 'right',
                        render: (_: unknown, record: AuditOperatorEntry) => (
                          <Space size={4} style={{ whiteSpace: 'nowrap' }}>
                            <Button
                              type="link"
                              size="small"
                              style={{ padding: '0 4px' }}
                              icon={<Pencil size={12} strokeWidth={1.8} />}
                              onClick={() => {
                                setEditingOriginalIp(record.ip);
                                setEditIp(record.ip);
                                setEditName(record.name);
                              }}
                            >
                              编辑
                            </Button>
                            <Popconfirm
                              title={`确认删除「${record.name}」的映射？`}
                              okText="删除"
                              cancelText="取消"
                              onConfirm={() => handleDeleteOperator(record)}
                            >
                              <Button
                                type="link"
                                size="small"
                                danger
                                style={{ padding: '0 4px' }}
                                icon={<Trash2 size={12} strokeWidth={1.8} />}
                              >
                                删除
                              </Button>
                            </Popconfirm>
                          </Space>
                        ),
                      },
                    ]}
                  />
                </div>
              ),
            },
            {
              key: 'import',
              label: '批量粘贴导入',
              children: (
                <div className="form-section-group" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                  <div className="form-section-title">批量粘贴文本导入</div>
                  <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.6 }}>
                    支持整段直接粘贴，自动识别 <span className="code-inline">姓名-IP</span>、
                    <span className="code-inline">姓名：IP</span>、
                    <span className="code-inline">IP 姓名</span> 以及「上一行姓名、下一行 IP」的换行格式。
                  </div>
                  <Radio.Group
                    value={importMode}
                    onChange={(e) => setImportMode(e.target.value)}
                    options={[
                      { value: 'MERGE', label: '合并追加（保留现有，同 IP 自动更新姓名）' },
                      { value: 'REPLACE', label: '全量覆盖（用本次粘贴名单替换全部）' },
                    ]}
                  />
                  <Input.TextArea
                    className="mono"
                    rows={9}
                    placeholder={'示例：\n苏鑫哲-99.6.147.81\n马潇畅：99.6.147.57\n马敬川\n99.6.147.44'}
                    value={importText}
                    onChange={(e) => setImportText(e.target.value)}
                  />
                  <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
                    <Button
                      type="primary"
                      icon={<Upload size={13} strokeWidth={1.8} />}
                      loading={dirSaving}
                      onClick={handleImportOperatorsText}
                    >
                      解析并导入
                    </Button>
                  </div>
                </div>
              ),
            },
          ]}
        />
      </Modal>
    </div>
  );
}
