import React, { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Button, Card, Col, DatePicker, Input, Row, Select, Space, Table, Tooltip, message } from 'antd';
import { Check, Copy, Download, ExternalLink, RefreshCw, RotateCcw, Search, ShieldCheck } from 'lucide-react';
import { api } from '../api/client';
import type { MigAuditLog } from '../types/migrator';
import { PageHeader, StatusPill, type PillTone } from '../components/ui/GeistUI';
import { copyTextToClipboard } from '../utils/clipboard';

type RangePickerValue = React.ComponentProps<typeof DatePicker.RangePicker>['value'];

const MODULE_OPTIONS = [
  { value: 'DATASOURCE', label: '数据源 (DATASOURCE)' },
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
  { value: 'SYSTEM', label: '系统配置 (SYSTEM)' },
  { value: 'CHAOS_SCAN', label: '雷区体检 (CHAOS_SCAN)' },
  { value: 'ADMIN_AUTH', label: '管理鉴权 (ADMIN_AUTH)' },
];

const MODULE_TONE: Record<string, PillTone> = {
  DATASOURCE: 'neutral',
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
  SYSTEM: 'neutral',
  CHAOS_SCAN: 'amber',
  ADMIN_AUTH: 'violet',
};

const MODULE_LABEL: Record<string, string> = {
  DATASOURCE: '数据源',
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
  SYSTEM: '系统配置',
  CHAOS_SCAN: '雷区体检',
  ADMIN_AUTH: '管理鉴权',
};

interface AuditFilters {
  clientIp: string;
  module?: string;
  action: string;
  status?: string;
  keyword: string;
}

const EMPTY_FILTERS: AuditFilters = {
  clientIp: '',
  module: undefined,
  action: '',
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
  const s = v == null ? '' : String(v);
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
  const [draftFilters, setDraftFilters] = useState<AuditFilters>(EMPTY_FILTERS);
  const [appliedFilters, setAppliedFilters] = useState<AuditFilters>(EMPTY_FILTERS);
  const [timeRange, setTimeRange] = useState<RangePickerValue>(null);
  const [appliedTimeRange, setAppliedTimeRange] = useState<RangePickerValue>(null);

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
        action: active.action.trim() || undefined,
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
    api.getClientIp().then((r) => setMyIp(r.clientIp)).catch(() => {});
    loadLogs(1, pageSize, EMPTY_FILTERS, null);
  }, []);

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
        r.clientIp || '',
        `${r.module || ''}${MODULE_LABEL[r.module] ? ` (${MODULE_LABEL[r.module]})` : ''}`,
        r.action || '',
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
    message.success(`已导出 ${records.length} 条审计日志 CSV`);
  };

  const handleCopyDetail = async (r: MigAuditLog) => {
    const lines = [
      `时间: ${r.createdAt ? r.createdAt.replace('T', ' ').slice(0, 19) : '-'}`,
      `终端IP: ${r.clientIp}`,
      `模块: ${r.module} (${MODULE_LABEL[r.module] || r.module})`,
      `动作: ${r.action}`,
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
                    当前终端 IP: {myIp}
                    {isFilteringMyIp ? ' · 已筛选' : ''}
                  </StatusPill>
                </span>
              </Tooltip>
            )}
            <Button
              icon={<Download size={14} strokeWidth={1.8} />}
              disabled={records.length === 0}
              onClick={handleExportCsv}
            >
              导出 CSV
            </Button>
            <Button
              icon={<RefreshCw size={14} strokeWidth={1.8} />}
              onClick={() => loadLogs(page, pageSize, appliedFilters, appliedTimeRange)}
            >
              刷新
            </Button>
          </Space>
        }
      />

      <Card size="small" style={{ marginBottom: 14 }}>
        <Row gutter={[12, 10]} align="middle">
          <Col xs={24} sm={12} lg={5}>
            <Input
              className="mono"
              allowClear
              placeholder="操作终端 IP（如 192.168.）"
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
              allowClear
              style={{ width: '100%' }}
              listHeight={400}
              placeholder="按功能模块筛选"
              value={draftFilters.module}
              onChange={(v) => {
                const next = { ...draftFilters, module: v };
                setDraftFilters(next);
                loadLogs(1, pageSize, next);
              }}
              options={MODULE_OPTIONS}
            />
          </Col>
          <Col xs={24} sm={12} lg={5}>
            <Input
              className="mono"
              allowClear
              placeholder="按动作筛选（如 EXECUTE）"
              value={draftFilters.action}
              onChange={(e) => {
                const val = e.target.value;
                const next = { ...draftFilters, action: val };
                setDraftFilters(next);
                if (val === '' && appliedFilters.action !== '') {
                  loadLogs(1, pageSize, next);
                }
              }}
              onPressEnter={handleSearch}
            />
          </Col>
          <Col xs={24} sm={12} lg={4}>
            <Select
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
              allowClear
              placeholder="搜索对象名称或详情关键词"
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
                type="primary"
                icon={<Search size={13} strokeWidth={2} />}
                onClick={handleSearch}
              >
                查询
              </Button>
              <Button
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
          scroll={{ x: 1060 }}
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
              width: 164,
              ellipsis: true,
              render: (v: string) => (
                <Tooltip title={v} placement="topLeft">
                  <span
                    className="code-inline"
                    style={{
                      fontSize: 'var(--fs-xs)',
                      display: 'inline-block',
                      maxWidth: '100%',
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                      verticalAlign: 'bottom',
                    }}
                  >
                    {v}
                  </span>
                </Tooltip>
              ),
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
    </div>
  );
}
