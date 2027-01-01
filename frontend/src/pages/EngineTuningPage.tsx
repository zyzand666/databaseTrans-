import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  InputNumber,
  Popconfirm,
  Slider,
  Space,
  Spin,
  Switch,
  Tooltip,
  message,
} from 'antd';
import {
  AlertTriangle,
  ArrowRight,
  Check,
  ChevronDown,
  ChevronUp,
  Copy,
  Cpu,
  Database,
  FileText,
  Laptop,
  Layers,
  Monitor,
  Network,
  RefreshCw,
  RotateCcw,
  Save,
  Server,
  ShieldCheck,
  SlidersHorizontal,
  Zap,
} from 'lucide-react';
import { api } from '../api/client';
import type { EngineTuningConfig, EngineTuningPreset, EngineTuningView } from '../types/migrator';
import { PageHeader, StatusPill } from '../components/ui/GeistUI';
import { copyTextToClipboard } from '../utils/clipboard';

type TuningSectionId = 'concurrency' | 'pipeline' | 'lookup' | 'features' | 'pool' | 'deploy';
type StartupEnvTab = 'linux_8c32g' | 'windows';

type NormalizedTuningConfig = Required<EngineTuningConfig>;

type NumericConfigKey = {
  [K in keyof NormalizedTuningConfig]: NormalizedTuningConfig[K] extends number ? K : never;
}[keyof NormalizedTuningConfig];

type BooleanConfigKey = {
  [K in keyof NormalizedTuningConfig]: NormalizedTuningConfig[K] extends boolean ? K : never;
}[keyof NormalizedTuningConfig];

const FALLBACK_8C32G_JVM_ARGS =
  'java -Xms16g -Xmx16g -XX:+UseG1GC -XX:MaxGCPauseMillis=150 -XX:G1HeapRegionSize=16m -XX:InitiatingHeapOccupancyPercent=45 -XX:ParallelGCThreads=8 -XX:ConcGCThreads=2 -XX:+ParallelRefProcEnabled -XX:+AlwaysPreTouch -XX:+UseStringDeduplication -XX:MetaspaceSize=256m -XX:MaxMetaspaceSize=512m -XX:MaxDirectMemorySize=2g -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=./data/logs -jar db-migrator-app.jar --server.port=8899';

const FALLBACK_WINDOWS_JVM_ARGS =
  'java -Xms1g -Xmx4g -XX:+UseG1GC -XX:MaxGCPauseMillis=150 -jar db-migrator-app.jar --server.port=8899';

const HIGH_MEMORY_HEAP_THRESHOLD_MB = 8192;

const LOOKUP_DEFAULT_FALLBACKS = {
  lookupSmallTablePreloadThreshold: 50000,
  lookupOffHeapPreloadThreshold: 1500000,
  lookupCacheMaxEntries: 200000,
  lookupBatchSize: 300,
  lookupCompositeBatchSize: 150,
  lookupPreloadMaxTimeMs: 25000,
  enableSourceLookupJoinPushdown: true,
} as const;

function normalizeTuningConfig(cfg: EngineTuningConfig): Required<EngineTuningConfig> {
  return {
    ...cfg,
    lookupSmallTablePreloadThreshold:
      cfg.lookupSmallTablePreloadThreshold ?? LOOKUP_DEFAULT_FALLBACKS.lookupSmallTablePreloadThreshold,
    lookupOffHeapPreloadThreshold:
      cfg.lookupOffHeapPreloadThreshold ?? LOOKUP_DEFAULT_FALLBACKS.lookupOffHeapPreloadThreshold,
    lookupCacheMaxEntries:
      cfg.lookupCacheMaxEntries ?? LOOKUP_DEFAULT_FALLBACKS.lookupCacheMaxEntries,
    lookupBatchSize: cfg.lookupBatchSize ?? LOOKUP_DEFAULT_FALLBACKS.lookupBatchSize,
    lookupCompositeBatchSize:
      cfg.lookupCompositeBatchSize ?? LOOKUP_DEFAULT_FALLBACKS.lookupCompositeBatchSize,
    lookupPreloadMaxTimeMs:
      cfg.lookupPreloadMaxTimeMs ?? LOOKUP_DEFAULT_FALLBACKS.lookupPreloadMaxTimeMs,
    enableSourceLookupJoinPushdown:
      cfg.enableSourceLookupJoinPushdown ?? LOOKUP_DEFAULT_FALLBACKS.enableSourceLookupJoinPushdown,
  };
}

interface NumericParamMeta {
  key: NumericConfigKey;
  label: string;
  desc: string;
  min: number;
  max: number;
  step: number;
  unit?: string;
}

interface BooleanParamMeta {
  key: BooleanConfigKey;
  label: string;
  impact: string;
  desc: string;
}

const CONCURRENCY_PARAMS: NumericParamMeta[] = [
  {
    key: 'maxConcurrentJobs',
    label: '单次执行最大并行任务',
    desc: 'DAG 同层无依赖任务的最大并发执行数（范围 1~16）',
    min: 1,
    max: 16,
    step: 1,
    unit: '任务',
  },
  {
    key: 'maxConcurrentShards',
    label: '全局最大并行分片',
    desc: '本地/内网直连时单次执行允许同时运行的最高分片线程数（范围 1~64）',
    min: 1,
    max: 64,
    step: 1,
    unit: '分片',
  },
  {
    key: 'sshMaxConcurrentShards',
    label: 'SSH 隧道分片上限',
    desc: '检测到数据源启用 SSH 隧道时自动生效的并发硬上限，防止单条隧道带宽打满触发建连超时',
    min: 1,
    max: 32,
    step: 1,
    unit: '分片',
  },
  {
    key: 'maxAutoShards',
    label: 'AUTO 自动分片上限',
    desc: '单表分片策略为 AUTO 且未手填分片数时的最高自动拆分数（范围 1~16）',
    min: 1,
    max: 16,
    step: 1,
    unit: '片',
  },
  {
    key: 'defaultParallelShards',
    label: '单任务默认并行分片',
    desc: '任务未显式设置 parallelShards 时的默认单表并发分片数（范围 1~16）',
    min: 1,
    max: 16,
    step: 1,
    unit: '片',
  },
];

const PIPELINE_PARAMS: NumericParamMeta[] = [
  {
    key: 'defaultFetchSize',
    label: '源库流式抓取行数 (fetchSize)',
    desc: 'JDBC ResultSet 默认流式抓取行数（含 CLOB/BLOB 大字段表自动收敛至 ≤500）',
    min: 200,
    max: 20000,
    step: 200,
    unit: '行',
  },
  {
    key: 'defaultBatchSize',
    label: '单次批量写入行数 (batchSize)',
    desc: '目标库单次微批 executeBatch / CopyIn 默认行数（LOB 表自动限流至 ≤500）',
    min: 200,
    max: 20000,
    step: 500,
    unit: '行',
  },
  {
    key: 'defaultCommitBatchCount',
    label: '合并提交批次数',
    desc: '每积攒 N 个微批执行一次事务提交（单次上限 50,000 行；LOB 表固定为 1）',
    min: 1,
    max: 10,
    step: 1,
    unit: '批',
  },
  {
    key: 'defaultQueueCapacity',
    label: '读转背压队列深度',
    desc: 'Reader → Transform 之间的有界阻塞队列块数，平衡吞吐与堆内存占用',
    min: 4,
    max: 64,
    step: 2,
    unit: '块',
  },
  {
    key: 'defaultMaxDirtyRows',
    label: '默认熔断脏数据行数',
    desc: '单任务未配置熔断阈值时的默认最大容忍异常记录行数',
    min: 100,
    max: 200000,
    step: 500,
    unit: '行',
  },
  {
    key: 'defaultMaxDirtyRatio',
    label: '默认熔断脏数据比例',
    desc: '异常脏数据占已读行数比例上限（0.05 表示 5%，范围 0.001~1.0）',
    min: 0.001,
    max: 1,
    step: 0.01,
    unit: '',
  },
];

const LOOKUP_PARAMS: NumericParamMeta[] = [
  {
    key: 'lookupSmallTablePreloadThreshold',
    label: 'L1 内存预热表行数上限',
    desc: '静态维表行数 ≤ 此值时单遍全量加载至 JVM 内存哈希表，行级反查 0 次 DB 往返（0 表示关闭 L1，范围 0~1,000,000）',
    min: 0,
    max: 1000000,
    step: 10000,
    unit: '行',
  },
  {
    key: 'lookupOffHeapPreloadThreshold',
    label: 'L2 堆外 MapDB 预热行数上限',
    desc: '静态维表超过 L1 但 ≤ 此值时自动溢写至本地堆外 MapDB 哈希索引，几乎不占 JVM 堆（0 表示关闭 L2，范围 0~10,000,000）',
    min: 0,
    max: 10000000,
    step: 50000,
    unit: '行',
  },
  {
    key: 'lookupPreloadMaxTimeMs',
    label: '单表预热最长耗时保护',
    desc: '单张维表预热加载墙钟超时硬上限，超时自动中止并回退批量 IN 预取，防止超大表阻塞启动（范围 3,000~180,000 ms）',
    min: 3000,
    max: 180000,
    step: 1000,
    unit: 'ms',
  },
  {
    key: 'lookupCacheMaxEntries',
    label: '热点反查缓存容量',
    desc: '共享热点反查缓存最大键数，配合 2-Hit 准入过滤器防百万级唯一键冲刷热点（范围 10,000~5,000,000）',
    min: 10000,
    max: 5000000,
    step: 10000,
    unit: '条',
  },
  {
    key: 'lookupBatchSize',
    label: '单列批量 IN 预取大小',
    desc: '未预热大表单列等值反查时每次批次合并 IN 查询的去重键上限（范围 50~500）',
    min: 50,
    max: 500,
    step: 10,
    unit: '键',
  },
  {
    key: 'lookupCompositeBatchSize',
    label: '多列组合元组批量 IN 大小',
    desc: '2~4 列多条件反查使用元组 IN ((?,?),...) 预取时的每批元组上限（自动按列数安全限流，范围 20~300）',
    min: 20,
    max: 300,
    step: 10,
    unit: '组',
  },
];

const FEATURE_PARAMS: BooleanParamMeta[] = [
  {
    key: 'enableAsyncWriter',
    label: '双缓冲异步写流水线',
    impact: '吞吐 +45%',
    desc: '开启独立 Writer 线程与 Transform 线程并行重叠执行，显著消除网络往返空闲等待。',
  },
  {
    key: 'enableColumnPruning',
    label: '投影下推（列裁剪）',
    impact: '弱网最高 2.5×',
    desc: '源端 SELECT 仅查询映射/表达式/条件引用的列，宽表自动跳过未映射的 CLOB 与冗余列。',
  },
  {
    key: 'enableSourceLookupJoinPushdown',
    label: '查老库主键自动下推 LEFT JOIN',
    impact: '零查库往返',
    desc: '正式批次自动将按完整主键等值且类型兼容的 sourceRow/sourceSql 查老库规则下推为源库原生 LEFT JOIN（抽样试跑保持原 SQL）。',
  },
  {
    key: 'opengaussAsyncCommit',
    label: 'openGauss 异步提交',
    impact: '低 RTT 刷盘',
    desc: '写入会话自动执行 SET synchronous_commit = off，大幅降低高 RTT 链路 WAL 刷盘延迟。',
  },
  {
    key: 'enableStagingUpsert',
    label: '高速 UPSERT / 去重通道',
    impact: '批量 MERGE',
    desc: 'openGauss 使用 pg_temp 临时表 CopyIn+MERGE，DM8 使用多行 UNION ALL MERGE 及 SELECT IN 预检。',
  },
  {
    key: 'enableClientNotNullPrecheck',
    label: '客户端非空前置拦截',
    impact: '防 COPY 回滚',
    desc: '在进入目标库 CopyIn/Batch 前于内存拦截目标 NOT NULL 列空值并归档至脏数据表，避免整批回滚二分。',
  },
];

const POOL_PARAMS: NumericParamMeta[] = [
  {
    key: 'maxPoolSize',
    label: '连接池最大连接数',
    desc: '单个动态数据源 HikariCP 最大活跃连接数（范围 10~128）',
    min: 10,
    max: 128,
    step: 2,
    unit: '条',
  },
  {
    key: 'sshMinimumIdle',
    label: 'SSH 预热空闲连接数',
    desc: 'SSH 隧道数据源连接池保持的最小空闲连接数，降低多表并发突发时的建连抖动',
    min: 1,
    max: 16,
    step: 1,
    unit: '条',
  },
  {
    key: 'connectionTimeoutMs',
    label: '普通库建连超时',
    desc: '本地/内网直连数据源获取连接的等待超时毫秒数（范围 3,000~120,000 ms）',
    min: 3000,
    max: 120000,
    step: 1000,
    unit: 'ms',
  },
  {
    key: 'sshConnectionTimeoutMs',
    label: 'SSH 隧道建连超时',
    desc: 'SSH 隧道数据源在高并发数据流抢占带宽时的获取连接超时（范围 5,000~180,000 ms）',
    min: 5000,
    max: 180000,
    step: 5000,
    unit: 'ms',
  },
  {
    key: 'oracleReadTimeoutMs',
    label: 'Oracle Socket 读超时',
    desc: 'Oracle Thin JDBC Socket ReadTimeout 毫秒数，防止超大表或大 CLOB 查询假死',
    min: 10000,
    max: 1800000,
    step: 10000,
    unit: 'ms',
  },
];

const SECTIONS: Array<{
  id: TuningSectionId;
  title: string;
  desc: string;
  badge?: string;
  icon: React.ReactNode;
  keys: Array<keyof EngineTuningConfig>;
}> = [
  {
    id: 'concurrency',
    title: '并发与分片调度',
    desc: '控制 DAG 同层任务并发度、全局分片线程上限及 SSH 隧道防抖动护栏',
    badge: '核心',
    icon: <SlidersHorizontal size={15} strokeWidth={1.8} />,
    keys: CONCURRENCY_PARAMS.map((p) => p.key),
  },
  {
    id: 'pipeline',
    title: '流水线与批处理',
    desc: '调节源库流式抓取、内存背压队列深度、目标微批提交窗口与脏数据熔断阈值',
    badge: '吞吐',
    icon: <Layers size={15} strokeWidth={1.8} />,
    keys: PIPELINE_PARAMS.map((p) => p.key),
  },
  {
    id: 'lookup',
    title: '查表与预热加速',
    desc: '配置 L1 内存预热、L2 堆外 MapDB 溢写上限、热点缓存及单列/多列元组批量 IN 预取',
    badge: '百万级',
    icon: <Database size={15} strokeWidth={1.8} />,
    keys: LOOKUP_PARAMS.map((p) => p.key),
  },
  {
    id: 'features',
    title: '加速特性开关',
    desc: '6 项实测验证的架构级零侵入优化特性，支持按部署环境独立启停',
    badge: '6 项特性',
    icon: <ShieldCheck size={15} strokeWidth={1.8} />,
    keys: FEATURE_PARAMS.map((p) => p.key),
  },
  {
    id: 'pool',
    title: '连接池与超时',
    desc: 'HikariCP 连接池上限、SSH 空闲预热及超长链路超时保护（专家级参数）',
    badge: '高级',
    icon: <Network size={15} strokeWidth={1.8} />,
    keys: POOL_PARAMS.map((p) => p.key),
  },
  {
    id: 'deploy',
    title: '部署与启动命令',
    desc: '自动探测当前运行主机环境，提供内网 8C32G 服务器与 Windows 本机推荐 JVM 启动参数',
    badge: 'JVM',
    icon: <Monitor size={15} strokeWidth={1.8} />,
    keys: [],
  },
];

const ALL_PARAM_LABELS: Record<keyof EngineTuningConfig, { label: string; unit?: string }> = {
  ...Object.fromEntries(CONCURRENCY_PARAMS.map((p) => [p.key, { label: p.label, unit: p.unit }])),
  ...Object.fromEntries(PIPELINE_PARAMS.map((p) => [p.key, { label: p.label, unit: p.unit }])),
  ...Object.fromEntries(LOOKUP_PARAMS.map((p) => [p.key, { label: p.label, unit: p.unit }])),
  ...Object.fromEntries(FEATURE_PARAMS.map((p) => [p.key, { label: p.label }])),
  ...Object.fromEntries(POOL_PARAMS.map((p) => [p.key, { label: p.label, unit: p.unit }])),
} as Record<keyof EngineTuningConfig, { label: string; unit?: string }>;

const ALL_PARAM_KEYS = Object.keys(ALL_PARAM_LABELS) as Array<keyof EngineTuningConfig>;

function valueEquals(a: unknown, b: unknown): boolean {
  if (typeof a === 'number' && typeof b === 'number') {
    return Math.abs(a - b) < 1e-6;
  }
  return a === b;
}

function configEquals(a?: EngineTuningConfig | null, b?: EngineTuningConfig | null): boolean {
  if (!a || !b) return false;
  const na = normalizeTuningConfig(a);
  const nb = normalizeTuningConfig(b);
  return ALL_PARAM_KEYS.every((k) => valueEquals(na[k], nb[k]));
}

function formatCompactRows(n?: number): string {
  const v = n ?? 0;
  if (v <= 0) return '关闭';
  if (v >= 10000 && v % 10000 === 0) return `${v / 10000}万`;
  if (v >= 10000) return `${(v / 10000).toFixed(1).replace(/\.0$/, '')}万`;
  return v.toLocaleString();
}

function formatHeapSize(mb?: number): string {
  if (!mb || mb <= 0) return '-';
  if (mb >= 1024) {
    const gb = mb / 1024;
    return `${Number.isInteger(gb) ? gb : gb.toFixed(1)} GB`;
  }
  return `${mb} MB`;
}

function formatParamValue(val: number | boolean, unit?: string): string {
  if (typeof val === 'boolean') return val ? '开启' : '关闭';
  if (unit === 'ms' && val >= 1000 && val % 1000 === 0) {
    return `${val / 1000}s`;
  }
  if (!Number.isInteger(val)) {
    return `${Number(val.toFixed(3))}`;
  }
  return `${val.toLocaleString()}${unit ? ` ${unit}` : ''}`;
}

export default function EngineTuningPage() {
  const [view, setView] = useState<EngineTuningView | null>(null);
  const [draft, setDraft] = useState<Required<EngineTuningConfig> | null>(null);
  const [activeSection, setActiveSection] = useState<TuningSectionId>('concurrency');
  const [startupEnvTab, setStartupEnvTab] = useState<StartupEnvTab>('linux_8c32g');
  const envTabInitializedRef = useRef(false);
  const [showDiffDetails, setShowDiffDetails] = useState(false);
  const [copiedJvmEnv, setCopiedJvmEnv] = useState<StartupEnvTab | null>(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [resetting, setResetting] = useState(false);

  const loadTuning = useCallback(async () => {
    setLoading(true);
    try {
      const data = await api.getEngineTuning();
      setView(data);
      setDraft(normalizeTuningConfig(data.current));
      setShowDiffDetails(false);
      if (!envTabInitializedRef.current) {
        envTabInitializedRef.current = true;
        const isWin = Boolean(data.detectedOsName && /win/i.test(data.detectedOsName));
        const isLowHeap =
          typeof data.detectedJvmMaxHeapMb === 'number' &&
          data.detectedJvmMaxHeapMb > 0 &&
          data.detectedJvmMaxHeapMb < HIGH_MEMORY_HEAP_THRESHOLD_MB;
        setStartupEnvTab(isWin || isLowHeap ? 'windows' : 'linux_8c32g');
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载性能调优参数失败');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadTuning();
  }, [loadTuning]);

  const normalizedCurrent = useMemo(
    () => (view?.current ? normalizeTuningConfig(view.current) : null),
    [view]
  );
  const normalizedDefaults = useMemo(
    () => (view?.defaults ? normalizeTuningConfig(view.defaults) : null),
    [view]
  );

  const dirtyEntries = useMemo(() => {
    if (!normalizedCurrent || !draft) return [];
    const out: Array<{
      key: keyof EngineTuningConfig;
      label: string;
      unit?: string;
      from: number | boolean;
      to: number | boolean;
    }> = [];
    for (const k of ALL_PARAM_KEYS) {
      if (!valueEquals(normalizedCurrent[k], draft[k])) {
        const meta = ALL_PARAM_LABELS[k];
        out.push({
          key: k,
          label: meta?.label || k,
          unit: meta?.unit,
          from: normalizedCurrent[k],
          to: draft[k],
        });
      }
    }
    return out;
  }, [normalizedCurrent, draft]);

  const dirtyKeySet = useMemo(() => new Set(dirtyEntries.map((e) => e.key)), [dirtyEntries]);
  const isDirty = dirtyEntries.length > 0;

  useEffect(() => {
    if (!isDirty) return;
    const onBeforeUnload = (e: BeforeUnloadEvent) => {
      e.preventDefault();
      e.returnValue = '';
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => window.removeEventListener('beforeunload', onBeforeUnload);
  }, [isDirty]);

  const matchedPresetCode = useMemo(() => {
    if (!view || !draft) return '';
    const hit = view.presets.find((p) => configEquals(p.config, draft));
    return hit ? hit.code : '';
  }, [view, draft]);

  const isWindowsRuntime = useMemo(
    () => Boolean(view?.detectedOsName && /win/i.test(view.detectedOsName)),
    [view?.detectedOsName]
  );

  const lowHeapGuardrail = useMemo(() => {
    if (!view || !draft) return null;
    const heapMb = view.detectedJvmMaxHeapMb;
    if (typeof heapMb !== 'number' || heapMb <= 0 || heapMb >= HIGH_MEMORY_HEAP_THRESHOLD_MB) {
      return null;
    }
    const isTurboPreset = matchedPresetCode === 'DEDICATED_8C32G_TURBO';
    const reasons: string[] = [];
    if (isTurboPreset) {
      reasons.push('已选「8C32G 独享服务器极限模式」');
    }
    if (draft.maxPoolSize >= 64) {
      reasons.push(`连接池上限 ${draft.maxPoolSize}（≥64）`);
    }
    if (draft.lookupSmallTablePreloadThreshold >= 200000) {
      reasons.push(`L1 内存预热 ${formatCompactRows(draft.lookupSmallTablePreloadThreshold)}行（≥20万）`);
    }
    if (draft.lookupCacheMaxEntries >= 500000) {
      reasons.push(`热点缓存 ${formatCompactRows(draft.lookupCacheMaxEntries)}条（≥50万）`);
    }
    if (reasons.length === 0) {
      return null;
    }
    const heapGbLabel = (heapMb / 1024).toFixed(1);
    return {
      heapMb,
      heapGbLabel,
      isTurboPreset,
      reasons,
    };
  }, [view, draft, matchedPresetCode]);

  const footprint = useMemo(() => {
    if (!draft) return null;
    const peakConns = Math.min(draft.maxPoolSize, draft.maxConcurrentShards * 2 + 2);
    const commitRows = draft.defaultBatchSize * draft.defaultCommitBatchCount;
    const memMB = Math.max(
      8,
      Math.round((draft.maxConcurrentShards * draft.defaultQueueCapacity * draft.defaultFetchSize * 0.22) / 1024)
    );
    const featuresOn = FEATURE_PARAMS.filter((f) => Boolean(draft[f.key])).length;
    const sshSafe = draft.sshMaxConcurrentShards <= 8 && draft.sshConnectionTimeoutMs >= 45000;
    return { peakConns, commitRows, memMB, featuresOn, sshSafe };
  }, [draft]);

  const updateField = <K extends keyof Required<EngineTuningConfig>>(
    key: K,
    value: Required<EngineTuningConfig>[K]
  ) => {
    setDraft((prev) => (prev ? { ...prev, [key]: value } : prev));
  };

  const handleApplyPreset = (preset: EngineTuningPreset) => {
    setDraft(normalizeTuningConfig(preset.config));
    message.info(`已填充「${preset.name}」参数，可在底部悬浮条预览差异并保存热生效`);
  };

  const handleDiscard = () => {
    if (!normalizedCurrent) return;
    setDraft({ ...normalizedCurrent });
    setShowDiffDetails(false);
    message.info('已放弃未保存修改');
  };

  const handleCopyJvmArgs = async (targetEnv: StartupEnvTab) => {
    const cmd =
      targetEnv === 'windows'
        ? view?.recommendedWindowsJvmArgs || FALLBACK_WINDOWS_JVM_ARGS
        : view?.recommended8c32gJvmArgs || FALLBACK_8C32G_JVM_ARGS;
    const ok = await copyTextToClipboard(cmd);
    if (ok) {
      setCopiedJvmEnv(targetEnv);
      message.success(
        targetEnv === 'windows' ? '已复制 Windows 本机启动命令' : '已复制 8C32G 服务器启动命令'
      );
      window.setTimeout(() => {
        setCopiedJvmEnv((prev) => (prev === targetEnv ? null : prev));
      }, 1800);
    } else {
      message.error('复制失败，请手动选中复制');
    }
  };

  const handleFallbackToBalanced = () => {
    const balanced = view?.presets.find((p) => p.code === 'PRODUCTION_OPTIMAL');
    if (balanced) {
      handleApplyPreset(balanced);
    } else if (normalizedDefaults) {
      setDraft({ ...normalizedDefaults });
      message.info('已切换为「生产均衡最优（默认）」参数');
    }
  };

  const handleSave = async () => {
    if (!draft) return;
    setSaving(true);
    try {
      const res = await api.updateEngineTuning(draft);
      message.success(res.message);
      if (res.current) {
        setView((prev) =>
          prev
            ? {
                ...prev,
                current: res.current,
                activeBatchRunning: res.activeBatchRunning,
                customized: true,
              }
            : prev
        );
        setDraft(normalizeTuningConfig(res.current));
        setShowDiffDetails(false);
      } else {
        await loadTuning();
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '保存性能参数失败');
    } finally {
      setSaving(false);
    }
  };

  const handleReset = async () => {
    setResetting(true);
    try {
      const res = await api.resetEngineTuning();
      message.success(res.message);
      if (res.current) {
        setView((prev) =>
          prev
            ? {
                ...prev,
                current: res.current,
                activeBatchRunning: res.activeBatchRunning,
                customized: false,
              }
            : prev
        );
        setDraft(normalizeTuningConfig(res.current));
        setShowDiffDetails(false);
      } else {
        await loadTuning();
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '恢复默认参数失败');
    } finally {
      setResetting(false);
    }
  };

  if (loading && !view) {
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
          加载引擎性能调优配置...
        </span>
      </div>
    );
  }

  const currentSection = SECTIONS.find((s) => s.id === activeSection) || SECTIONS[0];

  const renderNumericList = (items: NumericParamMeta[]) => {
    if (!draft) return null;
    const defaults = normalizedDefaults;
    return items.map((item) => {
      const val = draft[item.key];
      const recVal = defaults ? defaults[item.key] : undefined;
      const isModified = dirtyKeySet.has(item.key);
      const isDeviatingDefault = recVal !== undefined && !valueEquals(val, recVal);

      return (
        <div
          key={item.key}
          className={`settings-row${isModified ? ' is-modified' : ''}`}
          style={{ padding: '12px 4px' }}
        >
          <div style={{ minWidth: 0 }}>
            <div className="settings-row-label">
              {isModified && <span className="settings-dirty-dot" title="已修改（未保存）" />}
              <span>{item.label}</span>
              {isDeviatingDefault && recVal !== undefined && (
                <button
                  type="button"
                  className="settings-reset-link mono"
                  onClick={() => updateField(item.key, recVal)}
                >
                  恢复推荐 ({formatParamValue(recVal, item.unit)})
                </button>
              )}
            </div>
            <div className="settings-row-help">{item.desc}</div>
          </div>

          <div className="settings-row-control">
            <Slider
              min={item.min}
              max={item.max}
              step={item.step}
              value={val}
              tooltip={{ formatter: (v) => (v !== undefined ? formatParamValue(v, item.unit) : '') }}
              onChange={(v) => {
                if (typeof v === 'number') updateField(item.key, v);
              }}
              style={{ flex: 1, margin: '0 4px' }}
            />
            <InputNumber
              className="mono"
              min={item.min}
              max={item.max}
              step={item.step}
              value={val}
              onChange={(v) => {
                if (typeof v === 'number' && !Number.isNaN(v)) {
                  updateField(item.key, v);
                }
              }}
              addonAfter={
                item.unit ? (
                  <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                    {item.unit}
                  </span>
                ) : undefined
              }
              style={{ width: item.unit ? 148 : 112, flexShrink: 0 }}
            />
          </div>
        </div>
      );
    });
  };

  const renderFeatureList = () => {
    if (!draft) return null;
    const defaults = normalizedDefaults;
    return FEATURE_PARAMS.map((item) => {
      const checked = Boolean(draft[item.key]);
      const recVal = defaults ? Boolean(defaults[item.key]) : true;
      const isModified = dirtyKeySet.has(item.key);
      return (
        <div
          key={item.key}
          className={`settings-row settings-row-toggle${isModified ? ' is-modified' : ''}`}
          style={{ padding: '12px 4px' }}
        >
          <div style={{ minWidth: 0 }}>
            <div className="settings-row-label">
              {isModified && <span className="settings-dirty-dot" title="已修改（未保存）" />}
              <span>{item.label}</span>
              <StatusPill tone={checked ? 'green' : 'neutral'} mono>
                {item.impact}
              </StatusPill>
              {checked !== recVal && (
                <button
                  type="button"
                  className="settings-reset-link"
                  onClick={() => updateField(item.key, recVal)}
                >
                  恢复推荐 ({recVal ? '开启' : '关闭'})
                </button>
              )}
            </div>
            <div className="settings-row-help">{item.desc}</div>
          </div>

          <Switch
            checked={checked}
            checkedChildren="开启"
            unCheckedChildren="关闭"
            onChange={(next) => updateField(item.key, next)}
          />
        </div>
      );
    });
  };

  return (
    <div style={{ paddingBottom: isDirty ? 86 : 12 }}>
      <PageHeader
        title="引擎性能调优"
        subtitle="出厂默认采用实测最优生产参数，支持按内网直连 / 公网 SSH 隧道等场景一键预设或分组微调，保存后立即热生效"
        extra={
          <Space size={8} wrap>
            <StatusPill tone={view?.customized ? 'blue' : 'green'} dot>
              {view?.customized ? '自定义持久化' : '默认最优配置'}
            </StatusPill>
            <Button
              icon={<RefreshCw size={14} strokeWidth={1.8} />}
              onClick={() => void loadTuning()}
              loading={loading}
            >
              刷新
            </Button>
            <Popconfirm
              title="恢复生产推荐最优默认参数？"
              description="将覆盖自定义配置并恢复实测最优基准值，无需重启服务。"
              okText="确认恢复"
              cancelText="取消"
              onConfirm={handleReset}
            >
              <Button icon={<RotateCcw size={14} strokeWidth={1.8} />} loading={resetting}>
                恢复最优默认
              </Button>
            </Popconfirm>
            <Button
              type="primary"
              icon={<Save size={14} strokeWidth={1.8} />}
              onClick={() => void handleSave()}
              loading={saving}
              disabled={!isDirty}
            >
              保存并热生效
            </Button>
          </Space>
        }
      />

      {view?.activeBatchRunning && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16, borderRadius: 8 }}
          message="当前存在运行中的迁移执行"
          description="线程池与调度参数可立即保存并在新执行中生效；连接池超时/上限调整将在活跃执行结束后下一次重建连接池时生效。"
        />
      )}

      {/* Compact One-click Scenario Presets */}
      <div className="settings-preset-grid">
        {(view?.presets || []).map((preset) => {
          const active = matchedPresetCode === preset.code;
          const isTurbo = preset.code === 'DEDICATED_8C32G_TURBO';
          return (
            <button
              key={preset.code}
              type="button"
              className={`settings-preset-card${active ? ' is-active' : ''}`}
              onClick={() => handleApplyPreset(preset)}
            >
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                <span style={{ fontWeight: 650, fontSize: 'var(--fs-base)', color: 'var(--text-primary)' }}>
                  {preset.name}
                </span>
                <StatusPill tone={active ? 'green' : isTurbo ? 'violet' : 'neutral'}>
                  {active ? (
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                      <Check size={12} strokeWidth={2.2} /> 当前匹配
                    </span>
                  ) : (
                    preset.tag
                  )}
                </StatusPill>
              </div>
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.55 }}>
                {preset.description}
              </div>
              <div className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                {preset.config.maxConcurrentJobs} 任务 · {preset.config.maxConcurrentShards} 分片 ·{' '}
                {isTurbo
                  ? `池${preset.config.maxPoolSize} · L1 ${formatCompactRows(preset.config.lookupSmallTablePreloadThreshold)} / L2 ${formatCompactRows(preset.config.lookupOffHeapPreloadThreshold)}`
                  : `SSH≤${preset.config.sshMaxConcurrentShards} · ${preset.config.defaultBatchSize.toLocaleString()}×${preset.config.defaultCommitBatchCount} 批`}
              </div>
            </button>
          );
        })}
      </div>

      {/* Low-Hardware / Windows Desktop Guardrail Banner (non-blocking) */}
      {lowHeapGuardrail && (
        <div className="tuning-guardrail-banner" role="alert">
          <div className="tuning-guardrail-banner-body">
            <AlertTriangle size={17} strokeWidth={2} className="tuning-guardrail-icon" />
            <div style={{ minWidth: 0 }}>
              <div className="tuning-guardrail-title">
                <span>
                  低堆内存安全护栏：当前 JVM 最大堆仅{' '}
                  <span className="mono">{lowHeapGuardrail.heapGbLabel} GB</span>（&lt; 8 GB）
                </span>
                <StatusPill tone="amber" mono>
                  {view?.detectedOsName || '当前主机'} · {view?.detectedCpuCores ?? '-'}C
                </StatusPill>
              </div>
              <div className="tuning-guardrail-desc">
                触发项：<span className="mono">{lowHeapGuardrail.reasons.join(' / ')}</span>。
                在普通 Windows 办公电脑或低堆环境中直接保存 8C32G 极限配置，可能触发堆内存 OOM
                或耗尽数据库连接池；建议 Windows 本机保持「生产均衡最优（默认）」，或先前往「部署与启动命令」按推荐命令调大{' '}
                <span className="mono">-Xmx</span> 后再启用（若确为预览或即将迁移至 8C32G 服务器，仍可直接保存）。
              </div>
            </div>
          </div>
          <Space size={8} style={{ flexShrink: 0 }}>
            <Button size="small" onClick={() => setActiveSection('deploy')}>
              查看启动命令
            </Button>
            <Button size="small" onClick={handleFallbackToBalanced}>
              切回生产均衡最优
            </Button>
          </Space>
        </div>
      )}

      {/* Vercel / Linear Sidebar Settings Layout */}
      <div className="settings-shell settings-shell--tuning">
        <aside className="settings-aside">
          <nav className="settings-nav-card" aria-label="引擎性能调优分组">
            <div className="settings-nav-heading">调优参数分组</div>
            {SECTIONS.map((sec) => {
              const active = sec.id === activeSection;
              const dirtyCount = sec.keys.filter((k) => dirtyKeySet.has(k)).length;
              return (
                <button
                  key={sec.id}
                  type="button"
                  className={`settings-nav-btn${active ? ' is-active' : ''}`}
                  onClick={() => setActiveSection(sec.id)}
                >
                  <span className="settings-nav-btn-left">
                    {sec.icon}
                    <span>{sec.title}</span>
                  </span>
                  <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5, flexShrink: 0 }}>
                    {dirtyCount > 0 && (
                      <StatusPill tone="amber" mono>
                        {dirtyCount}
                      </StatusPill>
                    )}
                    {sec.id === 'pool' && dirtyCount === 0 && (
                      <span style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>高级</span>
                    )}
                    {sec.id === 'deploy' && (
                      <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                        JVM
                      </span>
                    )}
                  </span>
                </button>
              );
            })}
          </nav>

          {/* Live Resource Footprint Telemetry */}
          {footprint && draft && (
            <div className="settings-footprint-card">
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 6,
                  paddingBottom: 6,
                  borderBottom: '1px solid var(--border-muted)',
                }}
              >
                <span
                  style={{
                    fontSize: 'var(--fs-xs)',
                    fontWeight: 650,
                    color: 'var(--text-primary)',
                    display: 'inline-flex',
                    alignItems: 'center',
                    gap: 6,
                  }}
                >
                  <Cpu size={13} strokeWidth={1.9} />
                  实时资源水位估算
                </span>
                <StatusPill tone={footprint.sshSafe ? 'green' : 'amber'} dot>
                  {footprint.sshSafe ? 'SSH 稳健' : 'SSH 高压'}
                </StatusPill>
              </div>
              <div className="settings-footprint-row">
                <span>峰值连接估算</span>
                <span className="mono settings-footprint-val">
                  ~{footprint.peakConns} / {draft.maxPoolSize}
                </span>
              </div>
              <div className="settings-footprint-row">
                <span>单事务提交窗口</span>
                <span className="mono settings-footprint-val">
                  {footprint.commitRows.toLocaleString()} 行
                </span>
              </div>
              <div className="settings-footprint-row">
                <span>背压缓冲内存</span>
                <span className="mono settings-footprint-val">~{footprint.memMB} MB</span>
              </div>
              <div className="settings-footprint-row">
                <span>SSH 隧道保护</span>
                <span className="mono settings-footprint-val">
                  ≤{draft.sshMaxConcurrentShards} 片 / {Math.round(draft.sshConnectionTimeoutMs / 1000)}s
                </span>
              </div>
              <div className="settings-footprint-row">
                <span>查表 L1 / L2 预热上限</span>
                <span className="mono settings-footprint-val">
                  {formatCompactRows(draft.lookupSmallTablePreloadThreshold)} /{' '}
                  {formatCompactRows(draft.lookupOffHeapPreloadThreshold)}
                </span>
              </div>
              <div className="settings-footprint-row">
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                  <Zap size={12} strokeWidth={1.9} />
                  加速特性开启
                </span>
                <span className="mono settings-footprint-val">
                  {footprint.featuresOn} / {FEATURE_PARAMS.length}
                </span>
              </div>
              {view?.configFilePath && (
                <div
                  className="readonly-field-box"
                  style={{
                    padding: '6px 9px',
                    marginTop: 2,
                    fontSize: 'var(--fs-xs)',
                    display: 'flex',
                    alignItems: 'center',
                    gap: 6,
                  }}
                >
                  <FileText size={12} strokeWidth={1.8} style={{ flexShrink: 0 }} />
                  <Tooltip title={`持久化配置文件：${view.configFilePath}`}>
                    <span
                      className="mono"
                      style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}
                    >
                      {view.configFilePath}
                    </span>
                  </Tooltip>
                </div>
              )}
            </div>
          )}
        </aside>

        {/* Focused Single-Column Settings Panel */}
        <section className="settings-panel">
          <div className="settings-panel-head">
            <div>
              <div className="settings-panel-title">
                {currentSection.icon}
                <span>{currentSection.title}</span>
              </div>
              <div className="settings-panel-desc">{currentSection.desc}</div>
            </div>
            <Space size={6}>
              {currentSection.badge && <StatusPill tone="neutral">{currentSection.badge}</StatusPill>}
              {isDirty && (
                <StatusPill tone="amber" mono dot>
                  {dirtyEntries.length} 项待保存
                </StatusPill>
              )}
            </Space>
          </div>

          <div style={{ padding: '16px 20px' }}>
            {activeSection === 'concurrency' && (
              <>
                <div className="form-section-group">
                  <div className="form-section-title">全局与 SSH 并发上限</div>
                  {renderNumericList(CONCURRENCY_PARAMS.slice(0, 3))}
                </div>
                <div className="form-section-group" style={{ marginBottom: 0 }}>
                  <div className="form-section-title">单表自动分片默认策略</div>
                  {renderNumericList(CONCURRENCY_PARAMS.slice(3))}
                </div>
              </>
            )}
            {activeSection === 'pipeline' && (
              <>
                <div className="form-section-group">
                  <div className="form-section-title">读写流式吞吐与背压队列</div>
                  {renderNumericList(PIPELINE_PARAMS.slice(0, 4))}
                </div>
                <div className="form-section-group" style={{ marginBottom: 0 }}>
                  <div className="form-section-title">脏数据熔断阈值</div>
                  {renderNumericList(PIPELINE_PARAMS.slice(4))}
                </div>
              </>
            )}
            {activeSection === 'lookup' && (
              <>
                <div className="form-section-group">
                  <div className="form-section-title">维表分层预热（L1 内存 → L2 堆外 MapDB）</div>
                  {renderNumericList(LOOKUP_PARAMS.slice(0, 3))}
                </div>
                <div className="form-section-group" style={{ marginBottom: 0 }}>
                  <div className="form-section-title">热点缓存与单列 / 多列元组批量 IN 预取</div>
                  {renderNumericList(LOOKUP_PARAMS.slice(3))}
                </div>
              </>
            )}
            {activeSection === 'features' && (
              <div className="form-section-group" style={{ marginBottom: 0 }}>
                <div className="form-section-title">架构级零侵入优化特性</div>
                {renderFeatureList()}
              </div>
            )}
            {activeSection === 'pool' && (
              <>
                <div className="form-section-group">
                  <div className="form-section-title">HikariCP 连接池规模</div>
                  {renderNumericList(POOL_PARAMS.slice(0, 2))}
                </div>
                <div className="form-section-group" style={{ marginBottom: 0 }}>
                  <div className="form-section-title">链路与 Socket 超时保护</div>
                  {renderNumericList(POOL_PARAMS.slice(2))}
                </div>
              </>
            )}
            {activeSection === 'deploy' && view && (
              <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
                <div className="form-section-group" style={{ marginBottom: 0 }}>
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      gap: 8,
                      marginBottom: 12,
                    }}
                  >
                    <div className="form-section-title" style={{ marginBottom: 0 }}>
                      当前主机运行环境探测
                    </div>
                    {typeof view.detectedJvmMaxHeapMb === 'number' && view.detectedJvmMaxHeapMb > 0 && (
                      <StatusPill
                        tone={view.detectedJvmMaxHeapMb >= HIGH_MEMORY_HEAP_THRESHOLD_MB ? 'green' : 'blue'}
                        dot
                      >
                        {view.detectedJvmMaxHeapMb >= HIGH_MEMORY_HEAP_THRESHOLD_MB
                          ? '高内存服务器'
                          : isWindowsRuntime
                            ? '本机桌面环境'
                            : '标准 / 轻量堆'}
                      </StatusPill>
                    )}
                  </div>
                  <div
                    style={{
                      display: 'grid',
                      gridTemplateColumns: 'repeat(3, minmax(0, 1fr))',
                      gap: 12,
                    }}
                  >
                    <div className="readonly-field-box" style={{ padding: '10px 12px' }}>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>当前操作系统</div>
                      <div
                        className="mono"
                        style={{ fontSize: 'var(--fs-sm)', fontWeight: 600, color: 'var(--text-primary)', marginTop: 4 }}
                      >
                        {view.detectedOsName || '未知'}
                      </div>
                    </div>
                    <div className="readonly-field-box" style={{ padding: '10px 12px' }}>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>当前实测 CPU</div>
                      <div
                        className="mono"
                        style={{ fontSize: 'var(--fs-sm)', fontWeight: 600, color: 'var(--text-primary)', marginTop: 4 }}
                      >
                        {view.detectedCpuCores ?? '-'} 核
                      </div>
                    </div>
                    <div className="readonly-field-box" style={{ padding: '10px 12px' }}>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>当前 JVM 最大堆</div>
                      <div
                        className="mono"
                        style={{ fontSize: 'var(--fs-sm)', fontWeight: 600, color: 'var(--text-primary)', marginTop: 4 }}
                      >
                        {formatHeapSize(view.detectedJvmMaxHeapMb)}
                        {view.detectedJvmMaxHeapMb
                          ? ` (${view.detectedJvmMaxHeapMb.toLocaleString()} MB)`
                          : ''}
                      </div>
                    </div>
                  </div>
                </div>

                <div className="form-section-group" style={{ marginBottom: 0 }}>
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      flexWrap: 'wrap',
                      gap: 10,
                      marginBottom: 12,
                    }}
                  >
                    <div className="form-section-title" style={{ marginBottom: 0 }}>
                      双环境推荐 JVM 启动命令
                    </div>
                    <div
                      className="tuning-env-switch"
                      role="tablist"
                      aria-label="部署环境启动命令切换"
                      style={{ maxWidth: 360 }}
                    >
                      <button
                        type="button"
                        role="tab"
                        aria-selected={startupEnvTab === 'linux_8c32g'}
                        className={`tuning-env-btn${startupEnvTab === 'linux_8c32g' ? ' is-active' : ''}`}
                        onClick={() => setStartupEnvTab('linux_8c32g')}
                      >
                        <Server size={13} strokeWidth={1.9} />
                        <span>内网 8C32G 服务器</span>
                      </button>
                      <button
                        type="button"
                        role="tab"
                        aria-selected={startupEnvTab === 'windows'}
                        className={`tuning-env-btn${startupEnvTab === 'windows' ? ' is-active' : ''}`}
                        onClick={() => setStartupEnvTab('windows')}
                      >
                        <Laptop size={13} strokeWidth={1.9} />
                        <span>Windows 本机运行</span>
                      </button>
                    </div>
                  </div>

                  {startupEnvTab === 'linux_8c32g' ? (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.65 }}>
                        32G 独享服务器推荐 <span className="code-inline">-Xms16g -Xmx16g</span>（锁定堆大小防扩容抖动 +{' '}
                        <span className="code-inline">16m Region</span> 防大对象进 Humongous + 字符串去重），余下{' '}
                        <span className="code-inline">16G OS Page Cache</span> 专供堆外{' '}
                        <span className="code-inline">MapDB</span> L2 索引与 <span className="code-inline">IdMapStore</span>{' '}
                        高速缓存，可稳撑 4000 万级单表迁移与流式精校。
                      </div>
                      <div
                        className="terminal-box"
                        style={{
                          padding: '12px 14px',
                          fontSize: 'var(--fs-xs)',
                          lineHeight: 1.6,
                          wordBreak: 'break-all',
                          userSelect: 'text',
                        }}
                      >
                        {view.recommended8c32gJvmArgs || FALLBACK_8C32G_JVM_ARGS}
                      </div>
                      <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
                        <Button
                          type="primary"
                          size="small"
                          icon={
                            copiedJvmEnv === 'linux_8c32g' ? (
                              <Check size={13} strokeWidth={2.2} />
                            ) : (
                              <Copy size={13} strokeWidth={1.9} />
                            )
                          }
                          onClick={() => void handleCopyJvmArgs('linux_8c32g')}
                        >
                          {copiedJvmEnv === 'linux_8c32g' ? '已复制 8C32G 启动命令' : '复制 8C32G 服务器启动命令'}
                        </Button>
                      </div>
                    </div>
                  ) : (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)', lineHeight: 1.65 }}>
                        16G 办公机推荐 <span className="code-inline">-Xms1g -Xmx4g</span>（8G 内存 PC 建议改用{' '}
                        <span className="code-inline">-Xmx2g</span>）并保持「生产均衡最优」；堆外{' '}
                        <span className="code-inline">MapDB</span> L2 与 <span className="code-inline">IdMapStore</span>{' '}
                        自动适配小堆并在批次结束后干净释放 Windows NTFS 文件锁。
                      </div>
                      <div
                        className="terminal-box"
                        style={{
                          padding: '12px 14px',
                          fontSize: 'var(--fs-xs)',
                          lineHeight: 1.6,
                          wordBreak: 'break-all',
                          userSelect: 'text',
                        }}
                      >
                        {view.recommendedWindowsJvmArgs || FALLBACK_WINDOWS_JVM_ARGS}
                      </div>
                      <div style={{ display: 'flex', justifyContent: 'flex-end' }}>
                        <Button
                          type="primary"
                          size="small"
                          icon={
                            copiedJvmEnv === 'windows' ? (
                              <Check size={13} strokeWidth={2.2} />
                            ) : (
                              <Copy size={13} strokeWidth={1.9} />
                            )
                          }
                          onClick={() => void handleCopyJvmArgs('windows')}
                        >
                          {copiedJvmEnv === 'windows' ? '已复制 Windows 启动命令' : '复制 Windows 本机启动命令'}
                        </Button>
                      </div>
                    </div>
                  )}
                </div>
              </div>
            )}
          </div>
        </section>
      </div>

      {/* Sticky Floating Diff & Save Bar */}
      {isDirty && (
        <div className="settings-save-bar" role="region" aria-label="未保存调优参数操作条">
          {showDiffDetails && (
            <div className="settings-save-diff">
              <div style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-primary)' }}>
                待热生效参数变更明细（共 {dirtyEntries.length} 项）
              </div>
              {dirtyEntries.map((d) => (
                <div key={d.key} className="settings-save-diff-row">
                  <span style={{ color: 'var(--text-secondary)', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                    {d.label}
                  </span>
                  <span className="mono" style={{ display: 'inline-flex', alignItems: 'center', gap: 6, flexShrink: 0 }}>
                    <span style={{ textDecoration: 'line-through', color: 'var(--text-subtle)' }}>
                      {formatParamValue(d.from, d.unit)}
                    </span>
                    <ArrowRight size={11} color="var(--text-subtle)" />
                    <span style={{ fontWeight: 650, color: 'var(--brand-text, var(--accent-blue-text))' }}>
                      {formatParamValue(d.to, d.unit)}
                    </span>
                  </span>
                </div>
              ))}
            </div>
          )}
          <div className="settings-save-bar-main">
            <div style={{ display: 'flex', alignItems: 'center', gap: 10, fontSize: 'var(--fs-sm)' }}>
              <span className="settings-dirty-dot" />
              <span>
                已修改 <strong className="mono">{dirtyEntries.length}</strong> 项参数
              </span>
              <button
                type="button"
                className="settings-reset-link"
                style={{ display: 'inline-flex', alignItems: 'center', gap: 3 }}
                onClick={() => setShowDiffDetails((v) => !v)}
              >
                <span>{showDiffDetails ? '收起对比' : '查看差异对比'}</span>
                {showDiffDetails ? <ChevronDown size={13} /> : <ChevronUp size={13} />}
              </button>
            </div>
            <Space size={8}>
              <Button size="small" onClick={handleDiscard} disabled={saving}>
                放弃修改
              </Button>
              <Button
                size="small"
                type="primary"
                icon={<Save size={13} strokeWidth={2} />}
                loading={saving}
                onClick={() => void handleSave()}
              >
                保存并热生效
              </Button>
            </Space>
          </div>
        </div>
      )}
    </div>
  );
}
