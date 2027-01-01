import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Button,
  Card,
  Col,
  Drawer,
  Input,
  Popconfirm,
  Row,
  Segmented,
  Space,
  Spin,
  Switch,
  Table,
  Tabs,
  Tooltip,
  message,
} from 'antd';
import {
  AlertTriangle,
  Check,
  ChevronDown,
  ChevronUp,
  Copy,
  Cpu,
  KeyRound,
  Lock,
  MessageSquare,
  Play,
  RefreshCw,
  RotateCcw,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Terminal,
} from 'lucide-react';
import { api } from '../api/client';
import type {
  McpOverviewPayload,
  McpResourceTemplateItem,
  McpToolItem,
} from '../types/migrator';
import { KpiCard, PageHeader, StatusPill, type PillTone } from '../components/ui/GeistUI';
import { copyTextToClipboard } from '../utils/clipboard';

type ClientTemplateTab = 'streamable-generic' | 'streamable-typed' | 'sse';

interface ColleaguePromptExample {
  key: string;
  badge: string;
  tone: PillTone;
  title: string;
  hint: string;
  prompt: string;
}

const COLLEAGUE_PROMPT_EXAMPLES: ColleaguePromptExample[] = [
  {
    key: 'split-shared-pk',
    badge: '1:N 拆表',
    tone: 'blue',
    title: '1 拆多表共享新主键与分流防跳号',
    hint: '页面里一步步怎么配',
    prompt:
      '我要把一张老表 1 拆多表写入新库主表和扩展表，主表需要新发主键、扩展表复用同一个新主键，而且按条件分流时不能浪费序号跳号。请结合 db-migrator 的页面菜单、按钮名和输入框，一步步告诉我怎么配。',
  },
  {
    key: 'tgt-derive',
    badge: '新表联动 $tgt',
    tone: 'violet',
    title: '新表 B 字段联动新表已算出的 A 字段',
    hint: '$tgt 在哪点、怎么填',
    prompt:
      '新表里的 B 字段需要根据新表已经算出来的 A 字段的值分情况赋值（或查码表/查维表）。在 db-migrator 表映射编辑器里「联动新表字段 ($tgt)」在哪里点、有哪些推导模式、每项怎么填？请给出一步步页面操作指南。',
  },
  {
    key: 'table-seq',
    badge: '业务序列表',
    tone: 'green',
    title: '配置项目级业务序列表（前缀补零与回写）',
    hint: 'tableSeq 发号与迁完自动回写',
    prompt:
      '新库有一张业务序列表，迁移时需要按编码取号、自动拼接表内前缀并按位数左补零，迁完后把最新序号自动回写到新库序列表。请告诉我在 db-migrator 页面里怎么配置项目级业务序列表，以及在字段映射中如何选用 tableSeq。',
  },
  {
    key: 'clean-sql-explain',
    badge: 'Pre / Post-SQL',
    tone: 'amber',
    title: '目标表迁前/迁后清洗 SQL 与 EXPLAIN 预检',
    hint: '占位符、预检试跑与续跑护栏',
    prompt:
      '我想给目标表配置迁前清洗 SQL（Pre-SQL）和迁后清洗 SQL（Post-SQL），并先做语法安全检查与目标库 EXPLAIN 预检。请告诉我在 db-migrator 界面哪里配置、可用哪些占位符、怎么单独试跑，以及断点续跑时会不会重复执行。',
  },
  {
    key: 'batch-lint-review',
    badge: '批量体检 / 审阅',
    tone: 'blue',
    title: '全项目一键体检与待审阅字段清单排查',
    hint: '跑批前全量扫描与跨表消标',
    prompt:
      '当前迁移批次有几十张表，我想在正式跑批前做一次全项目一键体检（查缺列、$tgt 环依赖、字典与表达式错误），并集中核对同事标记为「待确认 / AI 草稿」的字段清单。请告诉我页面入口在哪，也可以直接用 MCP 帮我只读排查当前项目。',
  },
  {
    key: 'row-xray-dirty',
    badge: 'X 光 / 脏数据',
    tone: 'red',
    title: '排查某条数据迁移失败或值不对',
    hint: '单行 X 光追踪 & 脏数据定位',
    prompt:
      '有一条具体业务数据迁移失败或者落库后字段值不对，我想定位它是源数据问题、转换规则问题还是超长/非空落库报错。请告诉我在 db-migrator 里怎么用「单行 X 光追踪（Row X-Ray）」和「脏数据聚类修复台」排查，或帮我用 MCP 只读诊断一下。',
  },
];

export default function McpHubPage() {
  const [data, setData] = useState<McpOverviewPayload | null>(null);
  const [loading, setLoading] = useState(true);
  const [savingPolicy, setSavingPolicy] = useState(false);
  const [tokenInput, setTokenInput] = useState('');
  const [profileMode, setProfileMode] = useState<'default' | 'readonly'>('default');
  const [transportTab, setTransportTab] = useState<ClientTemplateTab>('streamable-generic');
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const [safetyExpanded, setSafetyExpanded] = useState(false);

  // Online tool test drawer
  const [activeTool, setActiveTool] = useState<McpToolItem | null>(null);
  const [testArgsText, setTestArgsText] = useState('{}');
  const [testing, setTesting] = useState(false);
  const [testOutput, setTestOutput] = useState<string>('');

  const loadOverview = useCallback(async () => {
    setLoading(true);
    try {
      const res = await api.getMcpOverview();
      setData(res);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载 MCP 接入信息失败');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadOverview();
  }, [loadOverview]);

  const baseOrigin = useMemo(() => {
    if (typeof window !== 'undefined' && window.location?.origin) {
      return window.location.origin;
    }
    return `http://127.0.0.1:${data?.serverPort || 8899}`;
  }, [data?.serverPort]);

  const streamableUrl = useMemo(() => {
    const suffix = profileMode === 'readonly' ? '?profile=readonly' : '';
    return `${baseOrigin}${data?.streamableHttpPath || '/mcp'}${suffix}`;
  }, [baseOrigin, data?.streamableHttpPath, profileMode]);

  const sseUrl = useMemo(() => {
    const suffix = profileMode === 'readonly' ? '?profile=readonly' : '';
    return `${baseOrigin}${data?.ssePath || '/mcp/sse'}${suffix}`;
  }, [baseOrigin, data?.ssePath, profileMode]);

  const isStreamableTab = transportTab !== 'sse';

  const clientJsonSnippet = useMemo(() => {
    const tokenRequired = data?.policy?.tokenRequired;
    const serverObj: Record<string, unknown> = {};
    if (transportTab === 'streamable-typed') {
      serverObj.type = 'streamable-http';
      serverObj.url = streamableUrl;
    } else if (transportTab === 'streamable-generic') {
      serverObj.url = streamableUrl;
    } else {
      serverObj.url = sseUrl;
    }
    if (tokenRequired) {
      serverObj.headers = {
        Authorization: 'Bearer <请替换为你的MCP访问口令>',
      };
    }
    return JSON.stringify({ mcpServers: { 'db-migrator': serverObj } }, null, 2);
  }, [data?.policy?.tokenRequired, streamableUrl, sseUrl, transportTab]);

  const copyText = async (key: string, text: string, label: string) => {
    const ok = await copyTextToClipboard(text);
    if (ok) {
      setCopiedKey(key);
      message.success(`已复制${label}`);
      window.setTimeout(() => {
        setCopiedKey((prev) => (prev === key ? null : prev));
      }, 1800);
    } else {
      message.error('复制失败，请手动选中复制');
    }
  };

  const handleToggleEnabled = async (checked: boolean) => {
    setSavingPolicy(true);
    try {
      const nextPolicy = await api.updateMcpConfig({ enabled: checked });
      setData((prev) => (prev ? { ...prev, policy: nextPolicy } : prev));
      message.success(checked ? '已开启 MCP 接入服务' : '已关闭 MCP 接入服务');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '更新 MCP 开关失败');
    } finally {
      setSavingPolicy(false);
    }
  };

  const handleSaveToken = async () => {
    const trimmed = tokenInput.trim();
    if (!trimmed) {
      message.warning('请输入要设置的访问口令（如恢复免密请点「清空口令」）');
      return;
    }
    setSavingPolicy(true);
    try {
      const nextPolicy = await api.updateMcpConfig({ token: trimmed });
      setData((prev) => (prev ? { ...prev, policy: nextPolicy } : prev));
      setTokenInput('');
      message.success('MCP 访问口令已更新并即刻生效');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '设置口令失败');
    } finally {
      setSavingPolicy(false);
    }
  };

  const handleClearToken = async () => {
    setSavingPolicy(true);
    try {
      const nextPolicy = await api.updateMcpConfig({ clearToken: true });
      setData((prev) => (prev ? { ...prev, policy: nextPolicy } : prev));
      setTokenInput('');
      message.success('已清空访问口令，恢复内网免密模式');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '清空口令失败');
    } finally {
      setSavingPolicy(false);
    }
  };

  const openToolTester = (tool: McpToolItem) => {
    setActiveTool(tool);
    setTestArgsText(JSON.stringify(tool.exampleArguments || {}, null, 2));
    setTestOutput('');
  };

  const handleRunTest = async () => {
    if (!activeTool) return;
    let parsed: Record<string, unknown>;
    try {
      parsed = testArgsText.trim() ? JSON.parse(testArgsText) : {};
    } catch {
      message.error('入参 JSON 格式有误，请检查括号与引号');
      return;
    }
    setTesting(true);
    try {
      const res = await api.testMcpTool(activeTool.name, parsed, profileMode);
      setTestOutput(JSON.stringify(res, null, 2));
    } catch (e: unknown) {
      setTestOutput(JSON.stringify({ ok: false, error: e instanceof Error ? e.message : '调用失败' }, null, 2));
    } finally {
      setTesting(false);
    }
  };

  if (loading && !data) {
    return (
      <div
        style={{
          display: 'flex',
          flexDirection: 'column',
          alignItems: 'center',
          justifyContent: 'center',
          gap: 12,
          padding: 96,
        }}
      >
        <Spin size="large" />
        <span style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-muted)' }}>
          加载 AI / MCP 接入中心...
        </span>
      </div>
    );
  }

  return (
    <Space direction="vertical" style={{ width: '100%' }} size={12}>
      <PageHeader
        title="AI / MCP 接入中心"
        subtitle={`开放原生 Streamable HTTP 与 SSE 双协议 MCP Server，面向内网 128k 上下文大模型精简聚合 ${data?.toolCount ?? 12} 个高内聚工具，提供界面操作问答导航、全栈只读诊断（极值体检 / 批量体检 / 隐式外键 / 单行 X 光 / 分桶核验）与 128k 深度压缩编排`}
        extra={
          <Space size={8}>
            <StatusPill
              tone={data?.policy?.enabled ? 'green' : 'red'}
              dot
              pulse={Boolean(data?.policy?.enabled)}
            >
              {data?.policy?.enabled ? 'MCP 服务在线' : 'MCP 服务已关闭'}
            </StatusPill>
            <Button
              size="small"
              icon={<RefreshCw size={13} strokeWidth={1.8} />}
              loading={loading}
              onClick={() => void loadOverview()}
            >
              刷新
            </Button>
          </Space>
        }
      />

      {/* KPI Strip (compact) */}
      <div className="geist-kpi-grid is-compact">
        <KpiCard
          label="高内聚聚合工具"
          value={data?.toolCount ?? 12}
          sub={`${data?.readToolCount ?? 7} 只读问答/诊断 · ${data?.writeToolCount ?? 5} 受控配置写`}
          dotTone="blue"
          valueTone="blue"
        />
        <KpiCard
          label="安全防线"
          value="0 删除 / 0 执行"
          sub="严禁删除数据与触发真实迁移 / DDL / 写库"
          dotTone="green"
          valueTone="green"
        />
        <KpiCard
          label="128k 深度压缩护栏"
          value={`${Math.round((data?.maxResponseChars || 24000) / 1000)}K 字符`}
          sub="界面操作问答按需检索 + 宽表 Patch + 渐进精简"
          dotTone="neutral"
        />
        <KpiCard
          label="访问鉴权"
          value={data?.policy?.tokenRequired ? '口令校验' : '内网免密'}
          sub={
            data?.policy?.tokenRequired
              ? `当前口令 ${data.policy.tokenPreview}`
              : `协议支持 ${(data?.protocolVersions || []).join(' / ')}`
          }
          dotTone={data?.policy?.tokenRequired ? 'amber' : 'neutral'}
          valueTone={data?.policy?.tokenRequired ? 'amber' : 'default'}
        />
      </div>

      {/* Compact Safety Boundaries Strip */}
      <div className="mcp-safety-strip">
        <div style={{ display: 'flex', alignItems: 'flex-start', gap: 8, minWidth: 0, flex: 1 }}>
          <ShieldCheck size={15} strokeWidth={1.9} style={{ flexShrink: 0, marginTop: 2 }} />
          <div style={{ minWidth: 0, flex: 1 }}>
            <div style={{ fontWeight: 600 }}>
              安全边界与只读/受控写硬隔离：
              <span style={{ fontWeight: 400, marginLeft: 4 }}>
                {(data?.safetyBoundaries || [])[0] ||
                  '仅允许只读诊断与受控配置写，严禁删除数据及触发真实迁移 / DDL / 目标库写入。'}
              </span>
            </div>
            {safetyExpanded && (data?.safetyBoundaries?.length ?? 0) > 1 && (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 3, marginTop: 6 }}>
                {(data?.safetyBoundaries || []).slice(1).map((item, idx) => (
                  <div key={idx}>• {item}</div>
                ))}
              </div>
            )}
          </div>
        </div>
        {(data?.safetyBoundaries?.length ?? 0) > 1 && (
          <Button
            size="small"
            type="link"
            style={{ padding: 0, height: 'auto', flexShrink: 0, fontSize: 'var(--fs-xs)' }}
            icon={safetyExpanded ? <ChevronUp size={13} /> : <ChevronDown size={13} />}
            onClick={() => setSafetyExpanded((v) => !v)}
          >
            {safetyExpanded ? '收起' : `查看全部 ${(data?.safetyBoundaries || []).length} 条`}
          </Button>
        )}
      </div>

      {/* Config & Quick Connect */}
      <Row gutter={[16, 16]}>
        <Col xs={24} lg={10}>
          <Card
            size="small"
            title={
              <Space size={6}>
                <Lock size={14} strokeWidth={1.9} />
                <span>运行时开关与访问口令</span>
              </Space>
            }
            style={{ height: '100%' }}
          >
            <Space direction="vertical" style={{ width: '100%' }} size={12}>
              <div className="form-section-group" style={{ marginBottom: 0 }}>
                <div className="form-section-title">服务运行开关</div>
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 12,
                  }}
                >
                  <div>
                    <div style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                      启用 MCP Server 服务
                    </div>
                    <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                      关闭后所有 <span className="mono">/mcp</span> 与 <span className="mono">/mcp/sse</span> 请求将立即返回 403
                    </div>
                  </div>
                  <Switch
                    checked={Boolean(data?.policy?.enabled)}
                    loading={savingPolicy}
                    onChange={handleToggleEnabled}
                  />
                </div>
              </div>

              <div className="form-section-group" style={{ marginBottom: 0 }}>
                <div className="form-section-title">访问鉴权口令</div>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 8 }}>
                  可选访问口令（留空为内网免密；设置后需通过 <span className="mono">Authorization: Bearer</span> 或 <span className="mono">X-MIG-AI-Token</span> 鉴权）
                </div>
                <Row gutter={8}>
                  <Col flex="1">
                    <Input.Password
                      size="small"
                      placeholder={
                        data?.policy?.tokenRequired
                          ? `已启用口令（${data.policy.tokenPreview}），输入新口令覆盖`
                          : '输入访问口令（可选，最多 128 位）'
                      }
                      value={tokenInput}
                      onChange={(e) => setTokenInput(e.target.value)}
                      onPressEnter={() => void handleSaveToken()}
                    />
                  </Col>
                  <Col>
                    <Button
                      size="small"
                      type="primary"
                      icon={<KeyRound size={12} strokeWidth={1.9} />}
                      loading={savingPolicy}
                      onClick={() => void handleSaveToken()}
                    >
                      保存口令
                    </Button>
                  </Col>
                  {data?.policy?.tokenRequired && (
                    <Col>
                      <Popconfirm
                        title="确认清空访问口令并恢复内网免密模式？"
                        okText="确认清空"
                        cancelText="取消"
                        onConfirm={handleClearToken}
                      >
                        <Button size="small" danger loading={savingPolicy}>
                          清空
                        </Button>
                      </Popconfirm>
                    </Col>
                  )}
                </Row>
              </div>

              <div
                className="readonly-field-box"
                style={{
                  padding: '10px 12px',
                  fontSize: 'var(--fs-xs)',
                  lineHeight: 1.65,
                }}
              >
                <div style={{ fontWeight: 600, color: 'var(--text-primary)', marginBottom: 4 }}>
                  界面操作问答导航 + 全栈诊断 + 128k 深度压缩
                </div>
                <div>• 工具数精简至 <strong>{data?.toolCount ?? 12} 个</strong>（含 <span className="mono">mig_query_ui_guide</span> 界面操作问答导航，低上下文占用减少模型选型幻觉）</div>
                <div>• 全栈只读诊断：双端并行拉取元数据、极值雷区体检、全项目批量体检、隐式外键嗅探、清洗 SQL <span className="mono">EXPLAIN</span> 预检、单行 X 光与分桶指纹核验</div>
                <div>• 128k 深度压缩：宽表列过滤投影、<span className="mono">patch</span> 局部增删列与清洗 SQL 更新、乐观锁防覆盖、草稿强存、TRUNCATE 二次确认与快照回滚</div>
              </div>
            </Space>
          </Card>
        </Col>

        <Col xs={24} lg={14}>
          <Card
            size="small"
            title={
              <Space size={6}>
                <Terminal size={14} strokeWidth={1.9} />
                <span>IDEA 插件 / MCP 客户端一键接入配置</span>
              </Space>
            }
            style={{ height: '100%' }}
          >
            <div style={{ display: 'flex', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between', gap: 8, marginBottom: 10 }}>
              <Segmented
                size="small"
                value={profileMode}
                onChange={(v) => setProfileMode(v as 'default' | 'readonly')}
                options={[
                  { value: 'default', label: '标准 (查+配)' },
                  { value: 'readonly', label: '纯只读' },
                ]}
              />
              <Segmented
                size="small"
                value={transportTab}
                onChange={(v) => setTransportTab(v as ClientTemplateTab)}
                options={[
                  { value: 'streamable-generic', label: '通用 HTTP' },
                  { value: 'streamable-typed', label: 'IDEA (显式type)' },
                  { value: 'sse', label: 'Legacy SSE' },
                ]}
              />
            </div>
            <Space direction="vertical" style={{ width: '100%' }} size={10}>
              <div
                className="readonly-field-box"
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  padding: '7px 10px',
                }}
              >
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-primary)', wordBreak: 'break-all' }}>
                  {isStreamableTab ? `POST ${streamableUrl}` : `GET ${sseUrl}`}
                </span>
                <Button
                  size="small"
                  icon={copiedKey === 'url' ? <Check size={12} /> : <Copy size={12} />}
                  onClick={() =>
                    void copyText(
                      'url',
                      isStreamableTab ? streamableUrl : sseUrl,
                      '接入地址'
                    )
                  }
                >
                  复制地址
                </Button>
              </div>

              <div style={{ position: 'relative' }}>
                <div className="terminal-box" style={{ maxHeight: 200, padding: '12px 14px', fontSize: 'var(--fs-xs)' }}>
                  {clientJsonSnippet}
                </div>
                <Button
                  size="small"
                  style={{ position: 'absolute', top: 8, right: 8 }}
                  icon={copiedKey === 'json' ? <Check size={12} /> : <Copy size={12} />}
                  onClick={() => void copyText('json', clientJsonSnippet, '客户端配置 JSON')}
                >
                  复制 JSON
                </Button>
              </div>

              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', lineHeight: 1.55 }}>
                提示：通用客户端选「通用 HTTP」；IDEA 插件或显式校验传输类型的客户端选「IDEA (显式type)」；Dify / FastGPT 等旧客户端选「Legacy SSE」。局域网同事接入请将 <span className="mono">127.0.0.1</span> 替换为本机局域网 IP。
              </div>
            </Space>
          </Card>
        </Col>
      </Row>

      {/* Catalog Tabs: Tools / Prompt Examples / Resources / Recent MCP Audits */}
      <Card size="small" styles={{ body: { padding: '0 14px 14px' } }}>
        <Tabs
          items={[
            {
              key: 'tools',
              label: (
                <Space size={6}>
                  <Cpu size={13} strokeWidth={1.8} />
                  <span>聚合工具目录 ({data?.tools?.length ?? 0})</span>
                </Space>
              ),
              children: (
                <Table
                  size="small"
                  rowKey="name"
                  pagination={false}
                  scroll={{ x: 960 }}
                  dataSource={data?.tools || []}
                  columns={[
                    {
                      title: '工具名称 / 标题',
                      dataIndex: 'name',
                      width: 240,
                      render: (v: string, r: McpToolItem) => (
                        <div>
                          <div className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                            {v}
                          </div>
                          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                            {r.title}
                          </div>
                        </div>
                      ),
                    },
                    {
                      title: '权限级别',
                      dataIndex: 'accessMode',
                      width: 112,
                      render: (m: string) =>
                        m === 'READ' ? (
                          <StatusPill tone="green">纯只读</StatusPill>
                        ) : (
                          <StatusPill tone="blue">受控配置写</StatusPill>
                        ),
                    },
                    {
                      title: '能力说明与上下文优化',
                      dataIndex: 'description',
                      render: (d: string, r: McpToolItem) => (
                        <div>
                          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.55 }}>
                            {d}
                          </div>
                          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 3 }}>
                            安全约束：{r.safetyConstraint}
                          </div>
                        </div>
                      ),
                    },
                    {
                      title: '操作',
                      width: 96,
                      align: 'right',
                      render: (_: unknown, r: McpToolItem) => (
                        <Button
                          size="small"
                          icon={<Play size={12} strokeWidth={2} />}
                          onClick={() => openToolTester(r)}
                        >
                          试调
                        </Button>
                      ),
                    },
                  ]}
                />
              ),
            },
            {
              key: 'examples',
              label: (
                <Space size={6}>
                  <MessageSquare size={13} strokeWidth={1.8} />
                  <span>高频提问范例 ({COLLEAGUE_PROMPT_EXAMPLES.length})</span>
                </Space>
              ),
              children: (
                <div>
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      flexWrap: 'wrap',
                      gap: 8,
                      marginBottom: 12,
                    }}
                  >
                    <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                      接入上方 MCP 后，直接复制以下高频场景提问发给内网 AI，即可检索最新 Web 操作手册并结合当前项目给出精确落地指引：
                    </span>
                    <StatusPill tone="violet">直连 mig_query_ui_guide 精准答疑</StatusPill>
                  </div>
                  <Row gutter={[12, 12]}>
                    {COLLEAGUE_PROMPT_EXAMPLES.map((item) => {
                      const isCopied = copiedKey === `prompt:${item.key}`;
                      return (
                        <Col xs={24} md={12} xl={8} key={item.key}>
                          <div
                            className="form-section-group"
                            style={{
                              height: '100%',
                              marginBottom: 0,
                              display: 'flex',
                              flexDirection: 'column',
                              gap: 8,
                            }}
                          >
                            <div
                              style={{
                                display: 'flex',
                                alignItems: 'flex-start',
                                justifyContent: 'space-between',
                                gap: 8,
                              }}
                            >
                              <div style={{ minWidth: 0 }}>
                                <div
                                  className="form-section-title"
                                  style={{ marginBottom: 4, color: 'var(--text-primary)' }}
                                >
                                  <span>{item.title}</span>
                                </div>
                                <Space size={6} wrap>
                                  <StatusPill tone={item.tone}>{item.badge}</StatusPill>
                                  <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                                    {item.hint}
                                  </span>
                                </Space>
                              </div>
                              <Button
                                size="small"
                                icon={isCopied ? <Check size={12} /> : <Copy size={12} />}
                                onClick={() => void copyText(`prompt:${item.key}`, item.prompt, '提问范例')}
                              >
                                {isCopied ? '已复制' : '复制'}
                              </Button>
                            </div>
                            <div
                              style={{
                                flex: 1,
                                background: 'var(--bg-surface)',
                                border: '1px solid var(--border-muted)',
                                borderRadius: 7,
                                padding: '8px 10px',
                                fontSize: 'var(--fs-xs)',
                                color: 'var(--text-secondary)',
                                lineHeight: 1.6,
                              }}
                            >
                              {item.prompt}
                            </div>
                          </div>
                        </Col>
                      );
                    })}
                  </Row>
                </div>
              ),
            },
            {
              key: 'resources',
              label: (
                <Space size={6}>
                  <Sparkles size={13} strokeWidth={1.8} />
                  <span>
                    内置知识 Resources ({data?.resources?.length ?? 0}) · 模板 ({data?.resourceTemplates?.length ?? 0}) &amp; Prompts ({data?.prompts?.length ?? 0})
                  </span>
                </Space>
              ),
              children: (
                <Space direction="vertical" style={{ width: '100%' }} size={16}>
                  <Row gutter={[14, 14]}>
                    <Col xs={24} lg={12}>
                      <div style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 8 }}>
                        MCP RESOURCES（模型按需读取规范、UI 操作指南与实时概览）
                      </div>
                      <Table
                        size="small"
                        rowKey="uri"
                        pagination={false}
                        dataSource={data?.resources || []}
                        columns={[
                          {
                            title: 'URI',
                            dataIndex: 'uri',
                            width: 240,
                            render: (u: string) => <span className="mono">{u}</span>,
                          },
                          {
                            title: '说明',
                            dataIndex: 'name',
                            render: (n: string, r: { description: string }) => (
                              <div>
                                <div style={{ fontWeight: 550 }}>{n}</div>
                                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>{r.description}</div>
                              </div>
                            ),
                          },
                        ]}
                      />
                    </Col>
                    <Col xs={24} lg={12}>
                      <div style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 8 }}>
                        MCP PROMPTS（一键引导专家编排与界面操作答疑流程）
                      </div>
                      <Table
                        size="small"
                        rowKey="name"
                        pagination={false}
                        dataSource={data?.prompts || []}
                        columns={[
                          {
                            title: 'Prompt 名称',
                            dataIndex: 'name',
                            width: 190,
                            render: (n: string) => <span className="mono">{n}</span>,
                          },
                          {
                            title: '用途',
                            dataIndex: 'title',
                            render: (t: string, r: { description: string }) => (
                              <div>
                                <div style={{ fontWeight: 550 }}>{t}</div>
                                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>{r.description}</div>
                              </div>
                            ),
                          },
                        ]}
                      />
                    </Col>
                  </Row>

                  <div>
                    <div style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 8 }}>
                      MCP RESOURCE TEMPLATES（按参数动态读取项目 / 任务 / 操作指南模板）
                    </div>
                    <Table<McpResourceTemplateItem>
                      size="small"
                      rowKey="uriTemplate"
                      pagination={false}
                      scroll={{ x: 760 }}
                      dataSource={data?.resourceTemplates || []}
                      columns={[
                        {
                          title: 'URI 模板',
                          dataIndex: 'uriTemplate',
                          width: 290,
                          render: (u: string) => (
                            <span className="mono" style={{ fontWeight: 550, color: 'var(--text-primary)' }}>
                              {u}
                            </span>
                          ),
                        },
                        {
                          title: '名称与说明',
                          dataIndex: 'name',
                          render: (n: string, r: McpResourceTemplateItem) => (
                            <div>
                              <div style={{ fontWeight: 550 }}>{n}</div>
                              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                                {r.description}
                              </div>
                            </div>
                          ),
                        },
                        {
                          title: 'MIME 类型',
                          dataIndex: 'mimeType',
                          width: 160,
                          render: (m?: string) => (
                            <StatusPill tone="neutral" mono>
                              {m || 'application/json'}
                            </StatusPill>
                          ),
                        },
                      ]}
                    />
                  </div>
                </Space>
              ),
            },
            {
              key: 'audits',
              label: (
                <Space size={6}>
                  <ShieldAlert size={13} strokeWidth={1.8} />
                  <span>最近 MCP 写操作审计 ({data?.recentAudits?.length ?? 0})</span>
                </Space>
              ),
              children: (
                <Table
                  size="small"
                  rowKey="id"
                  pagination={false}
                  scroll={{ x: 960 }}
                  dataSource={data?.recentAudits || []}
                  columns={[
                    {
                      title: '时间',
                      dataIndex: 'createdAt',
                      width: 164,
                      render: (v?: string) => (
                        <span className="mono" style={{ fontSize: 'var(--fs-xs)', whiteSpace: 'nowrap' }}>
                          {v ? v.replace('T', ' ').slice(0, 19) : '-'}
                        </span>
                      ),
                    },
                    {
                      title: '客户端 IP',
                      dataIndex: 'clientIp',
                      width: 128,
                      render: (v?: string) => <span className="mono">{v || '-'}</span>,
                    },
                    {
                      title: '动作',
                      dataIndex: 'action',
                      width: 184,
                      render: (v: string) => <StatusPill tone="blue" mono>{v}</StatusPill>,
                    },
                    {
                      title: '对象',
                      dataIndex: 'resourceName',
                      width: 190,
                      ellipsis: true,
                      render: (v?: string) => (
                        <Tooltip title={v || '-'}>
                          <span className="mono">{v || '-'}</span>
                        </Tooltip>
                      ),
                    },
                    {
                      title: '结果',
                      dataIndex: 'status',
                      width: 92,
                      render: (s: string) => {
                        const upper = (s || '').toUpperCase();
                        if (upper === 'SUCCESS') {
                          return (
                            <StatusPill tone="green" dot>
                              成功
                            </StatusPill>
                          );
                        }
                        if (upper === 'DENIED' || upper === 'ACCESS_DENIED') {
                          return (
                            <StatusPill tone="amber" dot>
                              已拦截
                            </StatusPill>
                          );
                        }
                        return (
                          <StatusPill tone="red" dot>
                            {upper === 'FAILED' ? '失败' : s || '失败'}
                          </StatusPill>
                        );
                      },
                    },
                    {
                      title: '详情 / 报错',
                      dataIndex: 'detailText',
                      ellipsis: true,
                      render: (d: string, r: { errorMsg?: string }) => (
                        <Tooltip title={r.errorMsg || d}>
                          <span style={{ fontSize: 'var(--fs-xs)', color: r.errorMsg ? 'var(--status-red-text)' : 'var(--text-secondary)' }}>
                            {r.errorMsg || d}
                          </span>
                        </Tooltip>
                      ),
                    },
                  ]}
                />
              ),
            },
          ]}
        />
      </Card>

      {/* Online Tool Tester Drawer */}
      <Drawer
        title={
          activeTool ? (
            <Space size={8} wrap>
              <span className="mono">{activeTool.name}</span>
              <StatusPill tone={activeTool.accessMode === 'READ' ? 'green' : 'amber'}>
                {activeTool.accessMode === 'READ' ? '纯只读' : '受控配置写'}
              </StatusPill>
            </Space>
          ) : (
            '工具在线试调'
          )
        }
        open={Boolean(activeTool)}
        destroyOnHidden
        onClose={() => setActiveTool(null)}
        width="min(680px, 92vw)"
        extra={
          <Space size={8}>
            <Segmented
              size="small"
              value={profileMode}
              onChange={(v) => setProfileMode(v as 'default' | 'readonly')}
              options={[
                { value: 'default', label: '标准模式' },
                { value: 'readonly', label: '只读模式' },
              ]}
            />
            {activeTool && activeTool.accessMode !== 'READ' ? (
              <Popconfirm
                placement="bottomRight"
                title="确认执行受控配置写试调？"
                description={
                  profileMode === 'readonly'
                    ? '当前处于「只读模式」，写操作将被服务端拦截并记录审计。确认继续测试？'
                    : '此操作将按当前 JSON 入参真实修改项目 / 任务 / 字典配置并留痕审计（不会执行迁移或删除）。'
                }
                okText="确认执行"
                cancelText="取消"
                onConfirm={() => void handleRunTest()}
              >
                <Button
                  size="small"
                  type="primary"
                  icon={<Play size={12} strokeWidth={2} />}
                  loading={testing}
                >
                  执行试调
                </Button>
              </Popconfirm>
            ) : (
              <Button
                size="small"
                type="primary"
                icon={<Play size={12} strokeWidth={2} />}
                loading={testing}
                onClick={() => void handleRunTest()}
              >
                执行试调
              </Button>
            )}
          </Space>
        }
      >
        {activeTool && (
          <Space direction="vertical" style={{ width: '100%' }} size={12}>
            {activeTool.accessMode !== 'READ' && (
              <div className="mcp-write-warning" role="alert">
                <AlertTriangle size={15} strokeWidth={2} style={{ flexShrink: 0, marginTop: 2 }} />
                <div>
                  <strong>受控配置写工具警示：</strong>
                  {profileMode === 'readonly'
                    ? '当前试调处于「只读模式」，执行此写工具会被策略拦截并返回拒绝提示；如需真实写入，请先切换为「标准模式」。'
                    : '执行后将按下方 JSON 入参真实写入元数据配置并记录操作审计日志，请仔细核对项目 / 任务标识与字段内容。'}
                </div>
              </div>
            )}

            <div
              className="readonly-field-box"
              style={{
                padding: '9px 12px',
                fontSize: 'var(--fs-xs)',
                lineHeight: 1.6,
              }}
            >
              {activeTool.description}
            </div>

            <div className="form-section-group" style={{ marginBottom: 0 }}>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  marginBottom: 8,
                }}
              >
                <div className="form-section-title" style={{ marginBottom: 0 }}>
                  JSON 入参（当前视图：<span className="mono">{profileMode === 'readonly' ? '纯只读' : '标准'}</span>）
                </div>
                <Button
                  size="small"
                  icon={<RotateCcw size={12} strokeWidth={1.8} />}
                  onClick={() => {
                    setTestArgsText(JSON.stringify(activeTool.exampleArguments || {}, null, 2));
                    message.info('已恢复默认示例入参');
                  }}
                >
                  恢复示例入参
                </Button>
              </div>
              <Input.TextArea
                className="mono"
                rows={8}
                value={testArgsText}
                onChange={(e) => setTestArgsText(e.target.value)}
              />
            </div>

            <div>
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  marginBottom: 6,
                }}
              >
                <div className="form-section-title" style={{ marginBottom: 0 }}>
                  返回结果
                </div>
                <Button
                  size="small"
                  disabled={!testOutput}
                  icon={copiedKey === 'test-output' ? <Check size={12} /> : <Copy size={12} />}
                  onClick={() => void copyText('test-output', testOutput, '返回结果')}
                >
                  {copiedKey === 'test-output' ? '已复制' : '复制返回结果'}
                </Button>
              </div>
              <div
                className="terminal-box"
                style={{ minHeight: 220, maxHeight: 420, padding: '12px 14px', fontSize: 'var(--fs-xs)' }}
              >
                {testOutput || '// 点击右上角「执行试调」查看实时 JSON 返回结果'}
              </div>
            </div>
          </Space>
        )}
      </Drawer>
    </Space>
  );
}
