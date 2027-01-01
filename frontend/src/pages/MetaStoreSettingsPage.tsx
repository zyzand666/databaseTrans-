import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Col,
  Form,
  Input,
  InputNumber,
  Modal,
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
  Activity,
  AlertTriangle,
  Archive,
  ArrowRight,
  ArrowRightLeft,
  Check,
  Copy,
  Database,
  Download,
  FileCode2,
  HardDrive,
  Link2,
  PlugZap,
  RefreshCw,
  RotateCcw,
  Search,
  Table2,
  Unlink,
  Wand2,
} from 'lucide-react';
import { api } from '../api/client';
import type {
  DialectDescriptor,
  MetaStoreDdlVo,
  MetaStoreStatus,
  MetaStoreSwitchReq,
  MetaStoreSwitchResult,
  MigDatasource,
} from '../types/migrator';
import { PageHeader, StatusPill } from '../components/ui/GeistUI';
import MetaBackupPanel from '../components/settings/MetaBackupPanel';
import { copyTextToClipboard } from '../utils/clipboard';
import {
  isValidPort,
  parseJdbcUrl,
  syncJdbcUrlFromFields,
  type JdbcSyncTriggerField,
} from '../utils/jdbcUrlSync';

type MetaTabId = 'overview' | 'backup' | 'switch' | 'tables' | 'ddl';
type TableDomainGroup = '全部' | '核心配置' | '执行流水' | '质量与审计';

const DB_TYPE_TEMPLATES: Record<
  string,
  { port: number; driver: string; url: string; defaultDb: string; defaultSchema: string }
> = {
  DM8: {
    port: 5236,
    driver: 'dm.jdbc.driver.DmDriver',
    url: 'jdbc:dm://{host}:{port}?schema={schema}',
    defaultDb: 'DAMENG',
    defaultSchema: 'MIG_TEST',
  },
  OPENGAUSS: {
    port: 5432,
    driver: 'org.opengauss.Driver',
    url: 'jdbc:opengauss://{host}:{port}/{db}?currentSchema={schema}',
    defaultDb: 'ora_test',
    defaultSchema: 'mig_test',
  },
  POSTGRESQL: {
    port: 5432,
    driver: 'org.postgresql.Driver',
    url: 'jdbc:postgresql://{host}:{port}/{db}?currentSchema={schema}',
    defaultDb: 'postgres',
    defaultSchema: 'public',
  },
  MYSQL: {
    port: 3306,
    driver: 'com.mysql.cj.jdbc.Driver',
    url: 'jdbc:mysql://{host}:{port}/{db}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai',
    defaultDb: 'db_migrator',
    defaultSchema: '',
  },
  ORACLE: {
    port: 1521,
    driver: 'oracle.jdbc.OracleDriver',
    url: 'jdbc:oracle:thin:@//{host}:{port}/{db}',
    defaultDb: 'orcl',
    defaultSchema: 'MIG_META',
  },
};

const SUPPORTED_DDL_DB_TYPES = new Set([...Object.keys(DB_TYPE_TEMPLATES), 'H2']);

const META_STORE_DIALECTS: DialectDescriptor[] = Object.entries(DB_TYPE_TEMPLATES).map(
  ([dbType, tpl]) => ({
    dbType,
    displayName: dbType,
    defaultPort: tpl.port,
    defaultDriverClass: tpl.driver,
    jdbcUrlTemplate: tpl.url.replace(/\{db\}/g, '{database}'),
    builtInDriver: true,
  })
);

function classifyTableDomain(tableName: string): Exclude<TableDomainGroup, '全部'> {
  const upper = (tableName || '').toUpperCase();
  if (
    upper.includes('DATASOURCE') ||
    upper.includes('PROJECT') ||
    upper.includes('MAPPING_JOB') ||
    upper.includes('SNAPSHOT') ||
    upper.includes('DICT_')
  ) {
    return '核心配置';
  }
  if (
    upper.includes('EXEC_') ||
    upper.includes('PREIMPORT') ||
    upper.includes('WATERMARK')
  ) {
    return '执行流水';
  }
  return '质量与审计';
}

function isFormValidationError(e: unknown): boolean {
  return Boolean(e && typeof e === 'object' && 'errorFields' in e);
}

function parseSshSummary(extParamsJson?: string): { enabled: boolean; endpoint?: string } {
  if (!extParamsJson) return { enabled: false };
  try {
    const parsed = JSON.parse(extParamsJson);
    if (parsed?.sshEnabled) {
      return {
        enabled: true,
        endpoint: `${parsed.sshHost || ''}:${parsed.sshPort || 22}`,
      };
    }
  } catch {
    // ignore malformed json
  }
  return { enabled: false };
}

function computeTemplateUrl(
  dbType: string,
  hostVal?: string,
  portVal?: number,
  dbVal?: string,
  schemaVal?: string
): string | null {
  const tpl = DB_TYPE_TEMPLATES[dbType];
  if (!tpl) return null;
  const host = (hostVal || '').trim() || '127.0.0.1';
  const port = isValidPort(portVal) ? portVal : tpl.port;
  const db = (dbVal || '').trim() || tpl.defaultDb;
  const schema = (schemaVal || '').trim() || tpl.defaultSchema || db;
  return tpl.url
    .replace('{host}', () => host)
    .replace('{port}', () => String(port))
    .replace('{db}', () => db)
    .replace('{schema}', () => encodeURIComponent(schema));
}

export default function MetaStoreSettingsPage() {
  const [activeTab, setActiveTab] = useState<MetaTabId>('overview');
  const [status, setStatus] = useState<MetaStoreStatus | null>(null);
  const [datasources, setDatasources] = useState<MigDatasource[]>([]);
  const [loading, setLoading] = useState(false);
  const [testing, setTesting] = useState(false);
  const [switching, setSwitching] = useState(false);
  const [switchResult, setSwitchResult] = useState<MetaStoreSwitchResult | null>(null);

  const [storageType, setStorageType] = useState<'EXTERNAL_DB' | 'EMBEDDED_H2'>('EXTERNAL_DB');
  const [copyFromDsId, setCopyFromDsId] = useState<string | undefined>(undefined);
  const [migrateData, setMigrateData] = useState(true);
  const [overwriteTarget, setOverwriteTarget] = useState(false);
  const [switchImmediately, setSwitchImmediately] = useState(true);
  const [formDirty, setFormDirty] = useState(false);
  const [copiedCurrentUrl, setCopiedCurrentUrl] = useState(false);
  const [form] = Form.useForm();

  // Tables filter state
  const [tableDomainFilter, setTableDomainFilter] = useState<TableDomainGroup>('全部');
  const [tableSearch, setTableSearch] = useState('');

  // Inline DBA DDL Workbench state
  const [ddlDbType, setDdlDbType] = useState<string>('DM8');
  const [ddlSchema, setDdlSchema] = useState<string>('');
  const [ddlLoading, setDdlLoading] = useState(false);
  const [ddlData, setDdlData] = useState<MetaStoreDdlVo | null>(null);
  const [copiedSql, setCopiedSql] = useState(false);
  const ddlInitializedRef = useRef(false);
  const [backupBadge, setBackupBadge] = useState<{ count: number; maxRetain: number } | null>(null);

  const handleBackupCountChange = useCallback((count: number, maxRetain: number) => {
    setBackupBadge((prev) =>
      prev && prev.count === count && prev.maxRetain === maxRetain ? prev : { count, maxRetain }
    );
  }, []);

  const handleBackupRestored = useCallback(() => {
    void loadAll(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    api
      .getMetaBackups()
      .then((res) => setBackupBadge({ count: res.backupCount, maxRetain: res.config?.maxRetainCount || 100 }))
      .catch(() => {});
  }, []);

  const watchedExtParamsJson = Form.useWatch('extParamsJson', form) as string | undefined;
  const lastAutoUrlRef = useRef<string>('');
  const formDirtyRef = useRef<boolean>(false);
  const syncingUrlRef = useRef<boolean>(false);

  const markDirty = (dirty: boolean) => {
    formDirtyRef.current = dirty;
    setFormDirty(dirty);
  };

  useEffect(() => {
    if (!formDirty) return;
    const onBeforeUnload = (e: BeforeUnloadEvent) => {
      e.preventDefault();
      e.returnValue = '';
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => window.removeEventListener('beforeunload', onBeforeUnload);
  }, [formDirty]);

  const reusedDatasource = useMemo(
    () => (copyFromDsId ? datasources.find((d) => d.id === copyFromDsId) : undefined),
    [copyFromDsId, datasources]
  );

  const sshInfo = useMemo(() => parseSshSummary(watchedExtParamsJson), [watchedExtParamsJson]);

  const applyFromDatasource = (ds: MigDatasource, asDirty = true) => {
    setCopyFromDsId(ds.id);
    setStorageType('EXTERNAL_DB');
    const autoUrl = computeTemplateUrl(
      ds.dbType,
      ds.host || '127.0.0.1',
      ds.port,
      ds.databaseName || '',
      ds.defaultSchema || ''
    );
    lastAutoUrlRef.current = autoUrl && autoUrl === (ds.jdbcUrl || '').trim() ? autoUrl : '';
    form.setFieldsValue({
      dbType: ds.dbType,
      host: ds.host || '127.0.0.1',
      port: ds.port,
      databaseName: ds.databaseName || '',
      schema: ds.defaultSchema || '',
      jdbcUrl: ds.jdbcUrl,
      driverClass: ds.driverClass || DB_TYPE_TEMPLATES[ds.dbType]?.driver || '',
      driverJar: ds.driverJar || '',
      username: ds.username,
      password: '******',
      extParamsJson: ds.extParamsJson || '',
    });
    if (asDirty) markDirty(true);
  };

  const populateFormFromStatus = (st: MetaStoreStatus, dsList: MigDatasource[]) => {
    const cur = st.currentConfig;
    setCopyFromDsId(undefined);
    if (cur.storageType === 'EXTERNAL_DB') {
      setStorageType('EXTERNAL_DB');
      const autoUrl = computeTemplateUrl(
        cur.dbType || 'DM8',
        cur.host || '127.0.0.1',
        cur.port || 5236,
        cur.databaseName || '',
        cur.schema || ''
      );
      lastAutoUrlRef.current = autoUrl && autoUrl === (cur.jdbcUrl || '').trim() ? autoUrl : '';
      form.setFieldsValue({
        dbType: cur.dbType || 'DM8',
        host: cur.host || '127.0.0.1',
        port: cur.port || 5236,
        databaseName: cur.databaseName || '',
        schema: cur.schema || '',
        jdbcUrl: cur.jdbcUrl || '',
        driverClass: cur.driverClass || '',
        username: cur.username || '',
        password: '******',
        extParamsJson: cur.extParamsJson || '',
      });
    } else {
      setStorageType('EXTERNAL_DB');
      const dm = dsList.find((d) => d.dbType === 'DM8');
      if (dm) {
        applyFromDatasource(dm, false);
      } else {
        const initUrl = computeTemplateUrl('DM8', '127.0.0.1', 5236, 'DAMENG', 'MIG_TEST') || '';
        lastAutoUrlRef.current = initUrl;
        form.setFieldsValue({
          dbType: 'DM8',
          host: '127.0.0.1',
          port: 5236,
          databaseName: 'DAMENG',
          schema: 'MIG_TEST',
          jdbcUrl: initUrl,
          driverClass: 'dm.jdbc.driver.DmDriver',
          username: 'SYSDBA',
          password: '',
          extParamsJson: '',
        });
      }
    }
    markDirty(false);
  };

  const loadAll = async (forceResetForm = false) => {
    setLoading(true);
    try {
      const [st, dsList] = await Promise.all([api.getMetaStoreStatus(), api.listDatasources()]);
      setStatus(st);
      setDatasources(dsList);
      if (forceResetForm || !formDirtyRef.current) {
        populateFormFromStatus(st, dsList);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载系统存储库状态失败');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void loadAll(true);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const fetchDdlPreview = async (nextDbType: string, nextSchema: string) => {
    setDdlLoading(true);
    setCopiedSql(false);
    try {
      const res = await api.getMetaStoreDdl(nextDbType, nextSchema.trim() || undefined);
      setDdlData(res);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '生成建表 SQL 失败');
    } finally {
      setDdlLoading(false);
    }
  };

  const openDdlSection = (presetDbType?: string) => {
    setActiveTab('ddl');
    if (ddlInitializedRef.current && !presetDbType && ddlData) {
      return;
    }
    const formDbType = form.getFieldValue('dbType') as string | undefined;
    const curExternalType =
      status?.currentConfig.storageType === 'EXTERNAL_DB' ? status.currentConfig.dbType : undefined;
    const candidate = presetDbType || formDbType || curExternalType || 'DM8';
    const dt = SUPPORTED_DDL_DB_TYPES.has(candidate) ? candidate : 'DM8';
    const formSchema = form.getFieldValue('schema') as string | undefined;
    const sc =
      (dt === formDbType && formSchema) ||
      (dt === curExternalType && status?.currentConfig.schema) ||
      DB_TYPE_TEMPLATES[dt]?.defaultSchema ||
      '';
    ddlInitializedRef.current = true;
    setDdlDbType(dt);
    setDdlSchema(sc);
    void fetchDdlPreview(dt, sc);
  };

  const clearInheritedConnection = (clearPasswordIfMasked = false) => {
    setCopyFromDsId(undefined);
    form.setFieldValue('extParamsJson', '');
    if (
      clearPasswordIfMasked &&
      form.getFieldValue('password') === '******' &&
      status?.currentConfig.storageType !== 'EXTERNAL_DB'
    ) {
      form.setFieldValue('password', '');
    }
  };

  const handleDbTypeChange = (dbType: string) => {
    clearInheritedConnection(true);
    markDirty(true);
    const tpl = DB_TYPE_TEMPLATES[dbType];
    if (!tpl) return;
    const host = form.getFieldValue('host') || '127.0.0.1';
    const schema = tpl.defaultSchema;
    const db = tpl.defaultDb;
    const nextUrl = computeTemplateUrl(dbType, host, tpl.port, db, schema);
    const curDriver = String(form.getFieldValue('driverClass') || '').trim();
    const isBuiltInDriver =
      !curDriver ||
      Object.values(DB_TYPE_TEMPLATES).some((t) => t.driver && t.driver === curDriver);
    const patch: Record<string, unknown> = {
      port: tpl.port,
      databaseName: db,
      schema,
    };
    if (isBuiltInDriver) {
      patch.driverClass = tpl.driver;
    }
    if (nextUrl) {
      patch.jdbcUrl = nextUrl;
      lastAutoUrlRef.current = nextUrl;
    }
    syncingUrlRef.current = true;
    try {
      form.setFieldsValue(patch);
    } finally {
      syncingUrlRef.current = false;
    }
  };

  const handleMetaFormValuesChange = (
    changedValues: Record<string, unknown>,
    allValues: Record<string, unknown>
  ) => {
    if (syncingUrlRef.current) return;
    markDirty(true);
    const breakKeys = ['host', 'port', 'databaseName', 'jdbcUrl', 'username'];
    const touchedIdentity = breakKeys.some((k) => k in changedValues);
    if (touchedIdentity && (copyFromDsId || watchedExtParamsJson)) {
      clearInheritedConnection(false);
    }

    // Reverse sync when JDBC URL is edited or pasted
    if ('jdbcUrl' in changedValues) {
      const rawUrl = String(changedValues.jdbcUrl ?? '');
      const parsed = parseJdbcUrl(rawUrl, META_STORE_DIALECTS);
      if (!parsed) return;

      const patch: Record<string, unknown> = {};
      const prevDbType = String(allValues.dbType || '');
      let dbTypeChanged = false;
      let nextTpl = DB_TYPE_TEMPLATES[prevDbType];

      if (parsed.dbType && DB_TYPE_TEMPLATES[parsed.dbType] && parsed.dbType !== prevDbType) {
        dbTypeChanged = true;
        nextTpl = DB_TYPE_TEMPLATES[parsed.dbType];
        patch.dbType = parsed.dbType;
        const curDriver = String(allValues.driverClass || '').trim();
        const isBuiltInDriver =
          !curDriver ||
          Object.values(DB_TYPE_TEMPLATES).some((t) => t.driver && t.driver === curDriver);
        if (isBuiltInDriver) {
          patch.driverClass = nextTpl.driver;
        }
      }
      if (parsed.host !== undefined && parsed.host !== allValues.host) {
        patch.host = parsed.host;
      }
      if (parsed.port !== undefined) {
        if (parsed.port !== allValues.port) patch.port = parsed.port;
      } else if (dbTypeChanged && nextTpl) {
        patch.port = nextTpl.port;
      }
      if (parsed.databaseName !== undefined && parsed.databaseName !== allValues.databaseName) {
        patch.databaseName = parsed.databaseName;
      }
      const effectiveDbType = (patch.dbType as string) || prevDbType;
      const usesUrlSchema =
        effectiveDbType === 'DM8' ||
        effectiveDbType === 'OPENGAUSS' ||
        effectiveDbType === 'POSTGRESQL';
      if (parsed.defaultSchema !== undefined) {
        if (parsed.defaultSchema !== allValues.schema) patch.schema = parsed.defaultSchema;
      } else if ((dbTypeChanged || usesUrlSchema) && allValues.schema) {
        patch.schema = '';
      }

      if (Object.keys(patch).length > 0) {
        syncingUrlRef.current = true;
        try {
          form.setFieldsValue(patch);
        } finally {
          syncingUrlRef.current = false;
        }
      }
      return;
    }

    // Forward incremental sync (preserves custom query params & multi-host)
    let triggerField: JdbcSyncTriggerField | undefined;
    if ('host' in changedValues) triggerField = 'host';
    else if ('port' in changedValues) triggerField = 'port';
    else if ('databaseName' in changedValues) triggerField = 'databaseName';
    else if ('schema' in changedValues) triggerField = 'defaultSchema';
    if (!triggerField) return;

    const dbType = String(allValues.dbType || '');
    if (!DB_TYPE_TEMPLATES[dbType]) return;

    const nextUrl = syncJdbcUrlFromFields({
      currentUrl: String(allValues.jdbcUrl || ''),
      fields: {
        dbType,
        host: allValues.host as string | undefined,
        port: allValues.port as number | null | undefined,
        databaseName: allValues.databaseName as string | undefined,
        defaultSchema: allValues.schema as string | undefined,
      },
      changedField: triggerField,
      dialects: META_STORE_DIALECTS,
    });

    if (nextUrl && nextUrl !== String(allValues.jdbcUrl || '')) {
      lastAutoUrlRef.current = nextUrl;
      syncingUrlRef.current = true;
      try {
        form.setFieldValue('jdbcUrl', nextUrl);
      } finally {
        syncingUrlRef.current = false;
      }
    }
  };

  const forceRebuildUrl = () => {
    const nextUrl = computeTemplateUrl(
      form.getFieldValue('dbType'),
      form.getFieldValue('host'),
      form.getFieldValue('port'),
      form.getFieldValue('databaseName'),
      form.getFieldValue('schema')
    );
    if (nextUrl) {
      lastAutoUrlRef.current = nextUrl;
      form.setFieldValue('jdbcUrl', nextUrl);
      markDirty(true);
      message.success('已按上方参数重新生成 JDBC URL');
    }
  };

  const handleCopySql = async () => {
    if (!ddlData?.sql) return;
    const ok = await copyTextToClipboard(ddlData.sql);
    if (ok) {
      setCopiedSql(true);
      message.success(`已复制 ${ddlData.dbType} 全量建表 SQL（共 ${ddlData.tableCount} 张 MIGZYZ_* 表）`);
      setTimeout(() => setCopiedSql(false), 2500);
    } else {
      message.error('复制失败，请手动选中文本框内容复制或直接下载 .sql 文件');
    }
  };

  const handleDownloadSql = () => {
    if (!ddlData?.sql) return;
    const blob = new Blob([ddlData.sql], { type: 'text/sql;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = ddlData.fileName || `migzyz_meta_${ddlDbType.toLowerCase()}.sql`;
    a.click();
    URL.revokeObjectURL(url);
    message.success(`已导出 ${a.download}`);
  };

  const handleCopyCurrentJdbcUrl = async (jdbcUrl: string) => {
    const ok = await copyTextToClipboard(jdbcUrl);
    if (ok) {
      setCopiedCurrentUrl(true);
      message.success('已复制当前管控库 JDBC URL');
      setTimeout(() => setCopiedCurrentUrl(false), 2000);
    } else {
      message.error('复制失败，请手动选中复制');
    }
  };

  const buildReq = async (): Promise<MetaStoreSwitchReq> => {
    if (storageType === 'EMBEDDED_H2') {
      return {
        storageType: 'EMBEDDED_H2',
        dbType: 'H2',
        migrateData,
        overwriteTarget,
        switchImmediately,
      };
    }
    const vals = await form.validateFields();
    return {
      storageType: 'EXTERNAL_DB',
      copyFromDatasourceId: copyFromDsId,
      ...vals,
      migrateData,
      overwriteTarget,
      switchImmediately,
    };
  };

  const handleTest = async () => {
    let req: MetaStoreSwitchReq;
    try {
      req = await buildReq();
    } catch (e: unknown) {
      if (isFormValidationError(e)) return;
      message.error(e instanceof Error ? e.message : '表单校验失败');
      return;
    }
    setTesting(true);
    try {
      const res = await api.testMetaStoreTarget(req);
      if (res.success) {
        message.success(`目标管控库连通成功！${res.databaseProduct || ''} (${res.elapsedMs}ms)`);
      } else {
        message.error(`连接失败：${res.message}`);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '测试连通性失败');
    } finally {
      setTesting(false);
    }
  };

  const executeSwitch = async (req: MetaStoreSwitchReq) => {
    setSwitching(true);
    setSwitchResult(null);
    try {
      const res = await api.switchMetaStore(req);
      setSwitchResult(res);
      message.success(
        `管控库切换成功！已在 ${res.targetDbType}${res.targetSchema ? `.${res.targetSchema}` : ''} 初始化 ${res.createdTables} 张新表并迁移 ${res.totalMigratedRows} 条存量元数据`
      );
      await loadAll(true);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '迁移并切换管控库失败');
    } finally {
      setSwitching(false);
    }
  };

  const handleOpenSwitchConfirm = async () => {
    let req: MetaStoreSwitchReq;
    try {
      req = await buildReq();
    } catch (e: unknown) {
      if (isFormValidationError(e)) return;
      message.error(e instanceof Error ? e.message : '请检查目标库配置参数');
      return;
    }

    const isDestructiveOverwrite = Boolean(req.migrateData && req.overwriteTarget);
    const targetDesc =
      req.storageType === 'EMBEDDED_H2'
        ? '本地内嵌 H2 文件库'
        : `${req.dbType}${req.schema ? ` · ${req.schema}` : ''}`;

    Modal.confirm({
      title: isDestructiveOverwrite
        ? '高危确认：将清空覆盖目标库 MIGZYZ_* 表并切换'
        : '确认初始化目标库 MIGZYZ_* 表并执行切换？',
      width: 520,
      okText: isDestructiveOverwrite ? '确认清空覆盖并切换' : '确认迁移并切换',
      cancelText: '取消',
      okButtonProps: { danger: isDestructiveOverwrite },
      content: (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10, marginTop: 8 }}>
          <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-secondary)' }}>
            目标存储库：<span className="code-inline">{targetDesc}</span>
            {req.jdbcUrl && (
              <div
                className="mono"
                style={{
                  marginTop: 4,
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-muted)',
                  wordBreak: 'break-all',
                }}
              >
                {req.jdbcUrl}
              </div>
            )}
          </div>
          {isDestructiveOverwrite && (
            <div
              style={{
                padding: '10px 12px',
                borderRadius: 8,
                background: 'var(--status-red-soft)',
                border: '1px solid var(--status-red-border)',
                color: 'var(--status-red-text)',
                fontSize: 'var(--fs-xs)',
                lineHeight: 1.6,
                fontWeight: 500,
              }}
            >
              您已开启「迁移前先清空覆盖」：目标库中已有的全部 <span className="code-inline">MIGZYZ_*</span> 表数据将被清空（TRUNCATE/DELETE）后再写入当前管控库的存量数据，请务必确认目标 Schema 正确！
            </div>
          )}
          <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', lineHeight: 1.6 }}>
            系统将自动建表（若已存在则跳过）、逐表核验迁移行数后再执行在线热切换；当前原管控库中的存量数据不会被删除。
          </div>
        </div>
      ),
      onOk: () => executeSwitch(req),
    });
  };

  const cur = status?.currentConfig;
  const isExternal = cur?.storageType === 'EXTERNAL_DB';
  const tables = status?.tables || [];
  const tableCount = tables.length || 15;
  const readyTableCount = tables.filter((t) => t.exists).length;
  const totalRows = status?.totalRows ?? 0;
  const isSameH2Target = storageType === 'EMBEDDED_H2' && !isExternal;
  const dangerArmed = Boolean(migrateData && overwriteTarget && !isSameH2Target);

  const domainDistribution = useMemo(() => {
    const domains: Array<Exclude<TableDomainGroup, '全部'>> = ['核心配置', '执行流水', '质量与审计'];
    return domains.map((name) => {
      const matched = tables.filter((t) => classifyTableDomain(t.tableName) === name);
      const rows = matched.reduce((sum, t) => sum + (t.rowCount || 0), 0);
      const pct = totalRows > 0 ? Math.round((rows / totalRows) * 100) : 0;
      return { name, tableCount: matched.length, rows, pct };
    });
  }, [tables, totalRows]);

  const maxTableRows = useMemo(
    () => Math.max(1, ...tables.map((t) => t.rowCount || 0)),
    [tables]
  );

  const filteredTables = useMemo(() => {
    const kw = tableSearch.trim().toLowerCase();
    return tables.filter((t) => {
      if (tableDomainFilter !== '全部' && classifyTableDomain(t.tableName) !== tableDomainFilter) {
        return false;
      }
      if (!kw) return true;
      return (
        (t.tableName || '').toLowerCase().includes(kw) ||
        (t.label || '').toLowerCase().includes(kw)
      );
    });
  }, [tables, tableDomainFilter, tableSearch]);

  const navItems: Array<{
    id: MetaTabId;
    label: string;
    icon: React.ReactNode;
    badge?: React.ReactNode;
  }> = [
    {
      id: 'overview',
      label: '运行概览与健康',
      icon: <Activity size={15} strokeWidth={1.8} />,
      badge: (
        <StatusPill tone={isExternal ? 'green' : 'blue'} dot>
          在线
        </StatusPill>
      ),
    },
    {
      id: 'backup',
      label: '自动备份与恢复',
      icon: <Archive size={15} strokeWidth={1.8} />,
      badge: (
        <StatusPill tone="green" mono>
          {backupBadge ? `${backupBadge.count}/${backupBadge.maxRetain}` : '防删库'}
        </StatusPill>
      ),
    },
    {
      id: 'switch',
      label: '切换 / 迁移存储库',
      icon: <ArrowRightLeft size={15} strokeWidth={1.8} />,
      badge: formDirty ? <span className="settings-dirty-dot" title="有未提交配置" /> : undefined,
    },
    {
      id: 'tables',
      label: 'MIGZYZ_* 系统表',
      icon: <Table2 size={15} strokeWidth={1.8} />,
      badge: (
        <StatusPill tone="neutral" mono>
          {tableCount}
        </StatusPill>
      ),
    },
    {
      id: 'ddl',
      label: 'DBA 建表与升级 SQL',
      icon: <FileCode2 size={15} strokeWidth={1.8} />,
      badge: <StatusPill tone="neutral" mono>SQL</StatusPill>,
    },
  ];

  if (loading && !status) {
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
          加载系统存储库状态...
        </span>
      </div>
    );
  }

  return (
    <div>
      <PageHeader
        title="系统存储库配置"
        subtitle={
          <>
            管理平台自身元数据（数据源、迁移批次、任务 DSL、快照、执行记录、脏数据与审计日志）的持久化数据库；全量系统表统一采用{' '}
            <span className="code-inline">MIGZYZ_</span> 前缀，支持零重启无损迁移与热切换
          </>
        }
        extra={
          <Space size={8} wrap>
            {cur && (
              <StatusPill tone={isExternal ? 'green' : 'blue'} mono dot>
                当前管控库: {cur.dbType}
                {cur.schema ? ` · ${cur.schema}` : ''}
              </StatusPill>
            )}
            <Button
              icon={<RefreshCw size={14} strokeWidth={1.8} />}
              loading={loading}
              onClick={() => void loadAll(false)}
            >
              刷新状态
            </Button>
          </Space>
        }
      />

      {/* Vercel / Linear Sidebar Settings Layout */}
      <div className="settings-shell">
        <aside className="settings-aside">
          <nav className="settings-nav-card" aria-label="系统存储库导航">
            <div className="settings-nav-heading">存储库管理</div>
            {navItems.map((item) => {
              const active = item.id === activeTab;
              return (
                <button
                  key={item.id}
                  type="button"
                  className={`settings-nav-btn${active ? ' is-active' : ''}`}
                  onClick={() => {
                    if (item.id === 'ddl') {
                      openDdlSection();
                    } else {
                      setActiveTab(item.id);
                    }
                  }}
                >
                  <span className="settings-nav-btn-left">
                    {item.icon}
                    <span>{item.label}</span>
                  </span>
                  {item.badge}
                </button>
              );
            })}
          </nav>

          {/* Compact Active MetaStore Telemetry Card */}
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
                <Database size={13} strokeWidth={1.9} />
                当前存储摘要
              </span>
              <StatusPill tone={readyTableCount === tableCount ? 'green' : 'amber'} mono>
                {readyTableCount}/{tableCount} 就绪
              </StatusPill>
            </div>
            <div className="settings-footprint-row">
              <span>存储引擎</span>
              <span className="mono settings-footprint-val">{cur?.dbType || 'H2'}</span>
            </div>
            <div className="settings-footprint-row">
              <span>运行模式</span>
              <span className="settings-footprint-val">{isExternal ? '外部数据库' : '本地内嵌 H2'}</span>
            </div>
            <div className="settings-footprint-row">
              <span>表前缀规范</span>
              <span className="mono settings-footprint-val">{status?.tablePrefix || 'MIGZYZ_'}</span>
            </div>
            <div className="settings-footprint-row">
              <span>存量总记录</span>
              <span className="mono settings-footprint-val">{totalRows.toLocaleString()}</span>
            </div>
            <div
              className="readonly-field-box"
              style={{
                padding: '6px 9px',
                marginTop: 2,
                fontSize: 'var(--fs-xs)',
              }}
            >
              <Tooltip title={status?.configFilePath || './data/meta-store.json'}>
                <span
                  className="mono"
                  style={{
                    display: 'block',
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                  }}
                >
                  {status?.configFilePath || './data/meta-store.json'}
                </span>
              </Tooltip>
            </div>
          </div>
        </aside>

        {/* Focused Right Column Content */}
        <div style={{ minWidth: 0 }}>
          {/* 1. OVERVIEW TAB */}
          {activeTab === 'overview' && (
            <Space direction="vertical" size={16} style={{ width: '100%' }}>
              <section className="settings-panel">
                <div className="settings-panel-head">
                  <div>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                      <StatusPill tone={isExternal ? 'green' : 'blue'} dot>
                        {isExternal ? '外部关系型数据库运行中' : '本地内嵌 H2 文件库运行中'}
                      </StatusPill>
                      <StatusPill tone="neutral" mono>
                        {readyTableCount}/{tableCount} 张系统表就绪
                      </StatusPill>
                    </div>
                    <div
                      className="mono"
                      style={{
                        fontSize: 'var(--fs-lg)',
                        fontWeight: 700,
                        color: 'var(--text-primary)',
                        marginTop: 8,
                        letterSpacing: '-0.02em',
                      }}
                    >
                      {cur?.dbType || 'H2'}
                      {cur?.schema ? ` · ${cur.schema}` : isExternal ? ' · 默认 Schema' : ' · 本地单机库'}
                    </div>
                  </div>
                  <Space size={8} wrap>
                    <Button
                      icon={<Archive size={14} strokeWidth={1.8} />}
                      onClick={() => setActiveTab('backup')}
                    >
                      自动备份与恢复
                    </Button>
                    <Button
                      icon={<FileCode2 size={14} strokeWidth={1.8} />}
                      onClick={() => openDdlSection()}
                    >
                      DBA 建表 SQL
                    </Button>
                    <Button
                      type="primary"
                      icon={<ArrowRightLeft size={14} strokeWidth={1.8} />}
                      onClick={() => setActiveTab('switch')}
                    >
                      切换 / 迁移存储库
                    </Button>
                  </Space>
                </div>

                <div style={{ padding: '16px 20px', display: 'flex', flexDirection: 'column', gap: 16 }}>
                  {cur?.jdbcUrl && (
                    <div
                      className="readonly-field-box"
                      style={{
                        padding: '10px 12px',
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 10,
                      }}
                    >
                      <div style={{ minWidth: 0 }}>
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 2 }}>
                          当前管控库连接串 (JDBC URL)
                        </div>
                        <div
                          className="mono"
                          style={{
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-primary)',
                            wordBreak: 'break-all',
                          }}
                        >
                          {cur.jdbcUrl}
                        </div>
                      </div>
                      <Tooltip title={copiedCurrentUrl ? '已复制' : '复制当前 JDBC URL'}>
                        <Button
                          size="small"
                          style={{ flexShrink: 0 }}
                          icon={
                            copiedCurrentUrl ? (
                              <Check size={13} color="var(--status-green)" />
                            ) : (
                              <Copy size={13} />
                            )
                          }
                          onClick={() => void handleCopyCurrentJdbcUrl(cur.jdbcUrl!)}
                        >
                          {copiedCurrentUrl ? '已复制' : '复制'}
                        </Button>
                      </Tooltip>
                    </div>
                  )}

                  <Row gutter={[16, 12]}>
                    <Col xs={24} sm={8}>
                      <div
                        style={{
                          padding: '12px 14px',
                          borderRadius: 10,
                          border: '1px solid var(--border-default)',
                          background: 'var(--bg-group, #f7f8fb)',
                        }}
                      >
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                          存量元数据总行数
                        </div>
                        <div
                          className="mono"
                          style={{ fontSize: 'var(--fs-lg)', fontWeight: 700, marginTop: 4 }}
                        >
                          {totalRows.toLocaleString()}
                        </div>
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)', marginTop: 2 }}>
                          覆盖 {tableCount} 张 MIGZYZ_* 表
                        </div>
                      </div>
                    </Col>
                    <Col xs={24} sm={8}>
                      <div
                        style={{
                          padding: '12px 14px',
                          borderRadius: 10,
                          border: '1px solid var(--border-default)',
                          background: 'var(--bg-group, #f7f8fb)',
                        }}
                      >
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                          表结构命名规范
                        </div>
                        <div
                          className="mono"
                          style={{ fontSize: 'var(--fs-lg)', fontWeight: 700, marginTop: 4 }}
                        >
                          {status?.tablePrefix || 'MIGZYZ_'}*
                        </div>
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)', marginTop: 2 }}>
                          基线冻结 + 幂等增量升级
                        </div>
                      </div>
                    </Col>
                    <Col xs={24} sm={8}>
                      <div
                        style={{
                          padding: '12px 14px',
                          borderRadius: 10,
                          border: '1px solid var(--border-default)',
                          background: 'var(--bg-group, #f7f8fb)',
                        }}
                      >
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                          引导配置文件
                        </div>
                        <div
                          className="mono"
                          style={{
                            fontSize: 'var(--fs-base)',
                            fontWeight: 700,
                            marginTop: 6,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                          title={status?.configFilePath || './data/meta-store.json'}
                        >
                          meta-store.json
                        </div>
                        <div
                          className="mono"
                          style={{
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-subtle)',
                            marginTop: 4,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                          title={status?.configFilePath || './data/meta-store.json'}
                        >
                          {status?.configFilePath || './data/meta-store.json'}
                        </div>
                      </div>
                    </Col>
                  </Row>
                </div>
              </section>

              {/* Domain Distribution Breakdown */}
              <section className="settings-panel">
                <div className="settings-panel-head">
                  <div>
                    <div className="settings-panel-title">
                      <Table2 size={15} strokeWidth={1.8} />
                      <span>元数据存储分布</span>
                    </div>
                    <div className="settings-panel-desc">
                      按业务域统计当前管控库中的存量数据分布，点击右侧可检索全部 {tableCount} 张系统表明细
                    </div>
                  </div>
                  <Button
                    size="small"
                    onClick={() => setActiveTab('tables')}
                  >
                    查看全部 {tableCount} 张表 <ArrowRight size={12} style={{ marginLeft: 4 }} />
                  </Button>
                </div>
                <div style={{ padding: '16px 20px' }}>
                  <Row gutter={[14, 14]}>
                    {domainDistribution.map((dom) => (
                      <Col key={dom.name} xs={24} sm={8}>
                        <div
                          role="button"
                          tabIndex={0}
                          onClick={() => {
                            setTableDomainFilter(dom.name);
                            setActiveTab('tables');
                          }}
                          onKeyDown={(e) => {
                            if (e.key === 'Enter' || e.key === ' ') {
                              e.preventDefault();
                              setTableDomainFilter(dom.name);
                              setActiveTab('tables');
                            }
                          }}
                          style={{
                            padding: '14px 15px',
                            borderRadius: 10,
                            border: '1px solid var(--border-default)',
                            background: 'var(--bg-group, #f7f8fb)',
                            cursor: 'pointer',
                            transition: 'border-color 0.15s ease',
                          }}
                        >
                          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                            <span>{dom.name}</span>
                            <span className="mono">{dom.tableCount} 张表</span>
                          </div>
                          <div style={{ marginTop: 6, display: 'flex', alignItems: 'baseline', gap: 6 }}>
                            <span className="mono" style={{ fontSize: 'var(--fs-lg)', fontWeight: 700, color: 'var(--text-primary)' }}>
                              {dom.rows.toLocaleString()}
                            </span>
                            <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                              行 ({dom.pct}%)
                            </span>
                          </div>
                          <div className="settings-dist-track" style={{ marginTop: 10 }}>
                            <div className="settings-dist-fill" style={{ width: `${Math.max(dom.rows > 0 ? 4 : 0, dom.pct)}%` }} />
                          </div>
                        </div>
                      </Col>
                    ))}
                  </Row>
                </div>
              </section>
            </Space>
          )}

          {/* 2. SWITCH / MIGRATE TAB (kept mounted with display:none so editing state persists across tab switches) */}
          <div style={{ display: activeTab === 'switch' ? 'block' : 'none' }}>
            <Space direction="vertical" size={16} style={{ width: '100%' }}>
              <section className="settings-panel">
                <div className="settings-panel-head">
                  <div>
                    <div className="settings-panel-title">
                      <HardDrive size={15} strokeWidth={1.8} />
                      <span>目标存储库连接配置</span>
                      {formDirty && <StatusPill tone="amber">未提交变更</StatusPill>}
                    </div>
                    <div className="settings-panel-desc">
                      支持一键复用已配置数据源（自动继承加密密码与 SSH 隧道），或切回本地内嵌 H2 文件库
                    </div>
                  </div>
                  <Space size={8}>
                    {formDirty && status && (
                      <Button
                        size="small"
                        icon={<RotateCcw size={13} strokeWidth={1.8} />}
                        onClick={() => {
                          populateFormFromStatus(status, datasources);
                          message.info('已恢复为当前运行配置');
                        }}
                      >
                        重置为当前配置
                      </Button>
                    )}
                  </Space>
                </div>

                <div style={{ padding: '16px 20px' }}>
                  <Alert
                    type="info"
                    showIcon
                    style={{ marginBottom: 16, borderRadius: 8 }}
                    message={
                      <span>
                        若内网账号无建表权限，可先前往{' '}
                        <button
                          type="button"
                          className="settings-reset-link"
                          onClick={() => openDdlSection()}
                        >
                          DBA 建表与升级 SQL
                        </button>{' '}
                        下载建表脚本交由 DBA 预建 <span className="code-inline">MIGZYZ_*</span> 表，再在此填写连接信息并切换（已存在表将自动跳过建表）。
                      </span>
                    }
                  />

                  <div className="form-section-group">
                    <div className="form-section-title">目标存储模式</div>
                    <Segmented
                      block
                      value={storageType}
                      onChange={(v) => {
                        setStorageType(v as 'EXTERNAL_DB' | 'EMBEDDED_H2');
                        markDirty(true);
                      }}
                      options={[
                        { value: 'EXTERNAL_DB', label: '外部关系型数据库（推荐团队生产）' },
                        { value: 'EMBEDDED_H2', label: '本地内嵌 H2 文件库（零依赖单机）' },
                      ]}
                    />
                  </div>

                  {storageType === 'EMBEDDED_H2' ? (
                    <div
                      className="readonly-field-box"
                      style={{
                        padding: '14px 16px',
                        display: 'flex',
                        flexDirection: 'column',
                        gap: 10,
                      }}
                    >
                      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                        <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
                          本地内嵌 H2 文件库
                        </span>
                        <StatusPill tone={!isExternal ? 'green' : 'blue'} dot>
                          {!isExternal ? '当前运行模式' : '可切回本地模式'}
                        </StatusPill>
                      </div>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', lineHeight: 1.65 }}>
                        <div>
                          引导配置文件：<span className="code-inline">{status?.configFilePath || './data/meta-store.json'}</span>
                        </div>
                        <div style={{ marginTop: 4 }}>
                          {!isExternal && cur?.jdbcUrl ? (
                            <>
                              当前 H2 连接：<span className="code-inline">{cur.jdbcUrl}</span>
                            </>
                          ) : (
                            <>
                              默认存储路径：<span className="code-inline">./data/migrator_meta.mv.db</span>（零外部依赖，适合单机离线部署或演示环境）
                            </>
                          )}
                        </div>
                      </div>
                      {isSameH2Target && (
                        <Alert
                          type="warning"
                          showIcon
                          message="当前管控库已运行于本地内嵌 H2 文件库，无需重复执行 H2 → H2 迁移；如需迁移至外部数据库，请切换上方模式为「外部关系型数据库」。"
                        />
                      )}
                    </div>
                  ) : (
                    <>
                      <div className="form-section-group">
                        <div className="form-section-title">快捷复用已有数据源（可选）</div>
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 8 }}>
                          从已配置的数据源一键填入连接信息（自动继承加密密码与 SSH 隧道）
                        </div>
                        <Select
                          allowClear
                          style={{ width: '100%' }}
                          placeholder="选择已有数据源自动填充（可选）"
                          value={copyFromDsId}
                          onChange={(id) => {
                            if (!id) {
                              clearInheritedConnection(true);
                              markDirty(true);
                              return;
                            }
                            const hit = datasources.find((d) => d.id === id);
                            if (hit) applyFromDatasource(hit, true);
                          }}
                          options={datasources.map((d) => ({
                            value: d.id,
                            label: `${d.name} [${d.dbType}${d.defaultSchema ? ` · ${d.defaultSchema}` : ''}]`,
                          }))}
                        />

                        {(reusedDatasource || sshInfo.enabled) && (
                          <div
                            style={{
                              marginTop: 10,
                              padding: '8px 10px',
                              borderRadius: 6,
                              background: 'var(--status-blue-soft)',
                              border: '1px solid var(--status-blue-border)',
                              display: 'flex',
                              alignItems: 'center',
                              justifyContent: 'space-between',
                              flexWrap: 'wrap',
                              gap: 8,
                            }}
                          >
                            <Space size={6} wrap>
                              <Link2 size={13} color="var(--status-blue-text)" />
                              <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-blue-text)' }}>
                                {reusedDatasource
                                  ? `已复用数据源「${reusedDatasource.name}」的加密密码`
                                  : '当前配置包含继承的 SSH 隧道扩展参数'}
                              </span>
                              {sshInfo.enabled && (
                                <StatusPill tone="blue" mono>
                                  SSH {sshInfo.endpoint}
                                </StatusPill>
                              )}
                            </Space>
                            <Button
                              size="small"
                              type="link"
                              style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                              icon={<Unlink size={12} strokeWidth={1.8} />}
                              onClick={() => {
                                clearInheritedConnection(true);
                                markDirty(true);
                                message.info('已解除数据源复用与 SSH 隧道继承，请确认账号密码');
                              }}
                            >
                              解除复用
                            </Button>
                          </div>
                        )}
                      </div>

                      <Form
                        form={form}
                        layout="vertical"
                        onValuesChange={handleMetaFormValuesChange}
                      >
                        <div className="form-section-group">
                          <div className="form-section-title">目标数据库与网络参数</div>
                          <Row gutter={16}>
                            <Col xs={24} sm={8}>
                              <Form.Item name="dbType" label="数据库类型" rules={[{ required: true }]}>
                                <Select
                                  onChange={handleDbTypeChange}
                                  options={[
                                    { value: 'DM8', label: 'DM8 · 达梦 DM8' },
                                    { value: 'OPENGAUSS', label: 'OPENGAUSS · openGauss / GaussDB' },
                                    { value: 'POSTGRESQL', label: 'POSTGRESQL · PostgreSQL' },
                                    { value: 'MYSQL', label: 'MYSQL · MySQL' },
                                    { value: 'ORACLE', label: 'ORACLE · Oracle' },
                                  ]}
                                />
                              </Form.Item>
                            </Col>
                            <Col xs={24} sm={10}>
                              <Form.Item name="host" label="主机地址">
                                <Input className="mono" placeholder="127.0.0.1" />
                              </Form.Item>
                            </Col>
                            <Col xs={24} sm={6}>
                              <Form.Item name="port" label="端口">
                                <InputNumber
                                  className="mono"
                                  min={1}
                                  max={65535}
                                  precision={0}
                                  style={{ width: '100%' }}
                                />
                              </Form.Item>
                            </Col>
                          </Row>

                          <Row gutter={16}>
                            <Col xs={24} sm={12}>
                              <Form.Item name="databaseName" label="库名 / Service">
                                <Input className="mono" placeholder="DAMENG / ora_test" />
                              </Form.Item>
                            </Col>
                            <Col xs={24} sm={12}>
                              <Form.Item name="schema" label="保存 Schema">
                                <Input className="mono" placeholder="如 MIG_TEST / mig_test" />
                              </Form.Item>
                            </Col>
                          </Row>

                          <Form.Item
                            name="jdbcUrl"
                            label={
                              <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                                <span>JDBC URL</span>
                                <Button
                                  type="link"
                                  size="small"
                                  style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                                  icon={<Wand2 size={12} strokeWidth={1.8} />}
                                  onClick={forceRebuildUrl}
                                >
                                  按上方参数生成 URL
                                </Button>
                              </div>
                            }
                            tooltip="与上方参数双向实时同步（保留自定义扩展参数）；直接粘贴或修改 URL 也会自动回填上方参数；如需按默认模板重生成请点击「按上方参数生成 URL」"
                            rules={[{ required: true, whitespace: true, message: '请输入 JDBC URL' }]}
                          >
                            <Input className="mono" placeholder="jdbc:dm://127.0.0.1:5236?schema=MIG_TEST" />
                          </Form.Item>

                          <Form.Item
                            name="driverClass"
                            label="驱动类名"
                            tooltip="选填，留空将按所选数据库类型自动匹配默认驱动类"
                            style={{ marginBottom: 0 }}
                          >
                            <Input className="mono" placeholder="留空自动按数据库类型匹配" />
                          </Form.Item>
                        </div>

                        <div className="form-section-group" style={{ marginBottom: 0 }}>
                          <div className="form-section-title">目标库认证凭据</div>
                          <Row gutter={16}>
                            <Col xs={24} sm={12}>
                              <Form.Item
                                name="username"
                                label="账号"
                                rules={[{ required: true, whitespace: true, message: '请输入账号' }]}
                                style={{ marginBottom: 0 }}
                              >
                                <Input className="mono" placeholder="数据库登录账号" />
                              </Form.Item>
                            </Col>
                            <Col xs={24} sm={12}>
                              <Form.Item
                                name="password"
                                label="密码"
                                tooltip="若已从已有数据源一键填充或保持当前外部库连接，留 ****** 自动复用其加密密码"
                                style={{ marginBottom: 0 }}
                              >
                                <Input.Password
                                  placeholder={
                                    copyFromDsId || isExternal
                                      ? '留 ****** 表示复用已加密密码'
                                      : '请输入目标库密码'
                                  }
                                />
                              </Form.Item>
                            </Col>
                          </Row>
                        </div>
                        <Form.Item name="extParamsJson" hidden>
                          <Input />
                        </Form.Item>
                      </Form>
                    </>
                  )}
                </div>
              </section>

              {/* Isolated Migration Policy & Safety Guardrail Panel */}
              <section className={`settings-danger-box${dangerArmed ? ' is-armed' : ''}`}>
                <div className="settings-panel-head">
                  <div>
                    <div className="settings-panel-title">
                      {dangerArmed ? (
                        <AlertTriangle size={15} strokeWidth={1.9} color="var(--status-red-text)" />
                      ) : (
                        <ArrowRightLeft size={15} strokeWidth={1.8} />
                      )}
                      <span>迁移策略与安全护栏</span>
                    </div>
                    <div className="settings-panel-desc">
                      控制存量数据迁移范围与热切换行为；原管控库中的数据不会被删除，随时可回退
                    </div>
                  </div>
                  {dangerArmed && <StatusPill tone="red" dot>已开启清空覆盖</StatusPill>}
                </div>

                <div>
                  <div className="settings-row settings-row-toggle">
                    <div>
                      <div className="settings-row-label">
                        自动无损迁移当前管控库全部存量数据
                      </div>
                      <div className="settings-row-help">
                        将当前 <span className="mono">{tableCount}</span> 张 <span className="code-inline">MIGZYZ_*</span> 表共{' '}
                        <span className="mono">{totalRows.toLocaleString()}</span> 条元数据完整迁入目标库并逐表核验行数。
                      </div>
                    </div>
                    <Switch
                      checked={migrateData}
                      disabled={isSameH2Target}
                      onChange={setMigrateData}
                    />
                  </div>

                  <div
                    className="settings-row settings-row-toggle"
                    style={
                      dangerArmed
                        ? { background: 'var(--status-red-soft)' }
                        : undefined
                    }
                  >
                    <div>
                      <div
                        className="settings-row-label"
                        style={dangerArmed ? { color: 'var(--status-red-text)' } : undefined}
                      >
                        {dangerArmed && <AlertTriangle size={14} color="var(--status-red-text)" />}
                        <span>若目标库已有 MIGZYZ_* 表数据，迁移前先清空覆盖</span>
                        <StatusPill tone={dangerArmed ? 'red' : 'neutral'}>高危选项</StatusPill>
                      </div>
                      <div
                        className="settings-row-help"
                        style={dangerArmed ? { color: 'var(--status-red-text)' } : undefined}
                      >
                        {dangerArmed
                          ? '注意：开启后将清空目标库中已有的全部 MIGZYZ_* 表数据再覆盖写入，请务必确认目标库与 Schema 无误！'
                          : '默认关闭以防误清生产环境数据；仅在目标 Schema 存在测试残留数据时建议开启。'}
                      </div>
                    </div>
                    <Switch
                      checked={overwriteTarget}
                      disabled={!migrateData || isSameH2Target}
                      onChange={setOverwriteTarget}
                    />
                  </div>

                  <div className="settings-row settings-row-toggle">
                    <div>
                      <div className="settings-row-label">
                        迁移并核对一致后，立即在线热切换至新存储库（免重启）
                      </div>
                      <div className="settings-row-help">
                        切换后立即写入 <span className="code-inline">meta-store.json</span> 并热替换内存连接池，重启服务自动沿用新存储库。
                      </div>
                    </div>
                    <Switch
                      checked={switchImmediately}
                      disabled={isSameH2Target}
                      onChange={setSwitchImmediately}
                    />
                  </div>
                </div>
              </section>

              {/* Sticky Bottom Action Bar for Switch Tab */}
              <div
                className="meta-switch-sticky-bar"
                style={{
                  border: '1px solid var(--border-default)',
                  borderRadius: 'var(--radius-lg)',
                }}
              >
                <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  {dangerArmed ? (
                    <StatusPill tone="red" dot>
                      高危：将先清空目标库 MIGZYZ_* 表
                    </StatusPill>
                  ) : formDirty ? (
                    <StatusPill tone="amber" dot>
                      有未提交切换配置
                    </StatusPill>
                  ) : (
                    <span>
                      目标模式：{storageType === 'EMBEDDED_H2' ? '本地内嵌 H2 文件库' : '外部关系型数据库'}
                    </span>
                  )}
                </div>
                <Space size={8} wrap>
                  <Button
                    icon={<PlugZap size={14} strokeWidth={1.8} />}
                    loading={testing}
                    disabled={isSameH2Target}
                    onClick={() => void handleTest()}
                  >
                    测试目标库连通性
                  </Button>
                  <Button
                    type="primary"
                    danger={dangerArmed}
                    loading={switching}
                    disabled={isSameH2Target}
                    icon={<ArrowRightLeft size={14} strokeWidth={1.8} />}
                    onClick={() => void handleOpenSwitchConfirm()}
                  >
                    {dangerArmed ? '清空覆盖并热切换存储库' : '一键建表、迁移数据并切换'}
                  </Button>
                </Space>
              </div>

              {switchResult && (
                <section className="settings-panel">
                  <div style={{ padding: '14px 16px' }}>
                    <Alert
                      type="success"
                      showIcon
                      style={{ marginBottom: switchResult.tableDetails.length > 0 ? 12 : 0 }}
                      message={`已成功${switchResult.switched ? '热切换至' : '同步至'} ${switchResult.targetDbType}${switchResult.targetSchema ? `.${switchResult.targetSchema}` : ''}：新建 ${switchResult.createdTables} 张表，共无损迁移 ${switchResult.totalMigratedRows.toLocaleString()} 条记录。`}
                    />
                    {switchResult.tableDetails.length > 0 && (
                      <Table
                        size="small"
                        rowKey="tableName"
                        pagination={false}
                        scroll={{ y: 240 }}
                        dataSource={switchResult.tableDetails}
                        columns={[
                          {
                            title: '系统表',
                            dataIndex: 'tableName',
                            render: (v: string) => <span className="code-inline">{v}</span>,
                          },
                          {
                            title: '源行数',
                            dataIndex: 'sourceRows',
                            width: 96,
                            align: 'right',
                            render: (v: number) => <span className="mono">{v.toLocaleString()}</span>,
                          },
                          {
                            title: '迁移行数',
                            dataIndex: 'migratedRows',
                            width: 96,
                            align: 'right',
                            render: (v: number) => <span className="mono">{v.toLocaleString()}</span>,
                          },
                          {
                            title: '目标校验',
                            dataIndex: 'targetRows',
                            width: 110,
                            align: 'right',
                            render: (v: number, r) => {
                              const matched = r.targetRows === r.sourceRows;
                              return (
                                <Tooltip
                                  title={
                                    matched
                                      ? '目标行数与源库完全一致'
                                      : `行数存在差异：源库 ${r.sourceRows} 行，目标库 ${r.targetRows} 行`
                                  }
                                >
                                  <StatusPill tone={matched ? 'green' : 'red'} mono>
                                    {v.toLocaleString()}
                                  </StatusPill>
                                </Tooltip>
                              );
                            },
                          },
                        ]}
                      />
                    )}
                  </div>
                </section>
              )}
            </Space>
          </div>

          {/* 3. SYSTEM TABLES TAB */}
          {activeTab === 'tables' && (
            <section className="settings-panel">
              <div className="settings-panel-head">
                <div>
                  <div className="settings-panel-title">
                    <Table2 size={15} strokeWidth={1.8} />
                    <span>当前管控库 MIGZYZ_* 表清单</span>
                    <StatusPill tone="neutral" mono>
                      {tableCount} 张
                    </StatusPill>
                  </div>
                  <div className="settings-panel-desc">
                    按业务域筛选并实时查看每张管控元数据表的存在状态与记录数分布
                  </div>
                </div>
                <Input
                  size="small"
                  allowClear
                  style={{ width: 220 }}
                  prefix={<Search size={13} color="var(--text-subtle)" />}
                  placeholder="搜索表名或用途..."
                  value={tableSearch}
                  onChange={(e) => setTableSearch(e.target.value)}
                />
              </div>

              <div
                style={{
                  padding: '10px 20px',
                  borderBottom: '1px solid var(--border-default)',
                  background: 'var(--bg-group, #f7f8fb)',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  flexWrap: 'wrap',
                  gap: 8,
                }}
              >
                <Segmented
                  size="small"
                  value={tableDomainFilter}
                  onChange={(v) => setTableDomainFilter(v as TableDomainGroup)}
                  options={['全部', '核心配置', '执行流水', '质量与审计']}
                />
                <span className="mono" style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  显示 {filteredTables.length} / {tableCount} 张表 · 合计 {totalRows.toLocaleString()} 行
                </span>
              </div>

              <Table
                size="small"
                rowKey="tableName"
                loading={loading}
                pagination={false}
                scroll={{ x: 560 }}
                dataSource={filteredTables}
                columns={[
                  {
                    title: '系统表名 (MIGZYZ_)',
                    dataIndex: 'tableName',
                    width: 210,
                    render: (v: string) => <span className="code-inline">{v}</span>,
                  },
                  {
                    title: '业务域 / 用途说明',
                    dataIndex: 'label',
                    render: (v: string, r) => (
                      <Space size={8}>
                        <StatusPill tone="neutral">{classifyTableDomain(r.tableName)}</StatusPill>
                        <span style={{ color: 'var(--text-secondary)' }}>{v}</span>
                      </Space>
                    ),
                  },
                  {
                    title: '记录数与占比',
                    dataIndex: 'rowCount',
                    width: 170,
                    align: 'right',
                    sorter: (a, b) => (a.rowCount || 0) - (b.rowCount || 0),
                    sortDirections: ['descend', 'ascend'],
                    render: (v: number) => {
                      const pct = v > 0 ? Math.max(4, Math.round((v / maxTableRows) * 100)) : 0;
                      return (
                        <div style={{ display: 'inline-flex', alignItems: 'center', gap: 10 }}>
                          <div className="settings-dist-track" style={{ width: 72 }}>
                            <div className="settings-dist-fill" style={{ width: `${pct}%` }} />
                          </div>
                          <span
                            className="mono"
                            style={{ fontWeight: v > 0 ? 650 : 400, minWidth: 52, textAlign: 'right' }}
                          >
                            {v.toLocaleString()}
                          </span>
                        </div>
                      );
                    },
                  },
                  {
                    title: '状态',
                    dataIndex: 'exists',
                    width: 84,
                    align: 'right',
                    render: (ok: boolean) => (
                      <StatusPill tone={ok ? 'green' : 'red'} dot>
                        {ok ? '就绪' : '缺失'}
                      </StatusPill>
                    ),
                  },
                ]}
              />
            </section>
          )}

          {/* 2. AUTO-BACKUP & RESTORE TAB */}
          {activeTab === 'backup' && (
            <MetaBackupPanel
              onRestored={handleBackupRestored}
              onCountChange={handleBackupCountChange}
            />
          )}

          {/* 4. INLINE DBA DDL SQL WORKBENCH TAB */}
          {activeTab === 'ddl' && (
            <section className="settings-panel">
              <div className="settings-panel-head">
                <div>
                  <div className="settings-panel-title">
                    <FileCode2 size={15} strokeWidth={1.8} />
                    <span>DBA 全量建表与增量升级 SQL</span>
                    <StatusPill tone="neutral" mono>
                      {ddlData?.tableCount || tableCount} 张 MIGZYZ_* 表
                    </StatusPill>
                  </div>
                  <div className="settings-panel-desc">
                    内置 PART 1（V1 全新空库基线建表）与 PART 2（V2+ 老库无损原地增量升级），无需弹窗直接切换方言与导出
                  </div>
                </div>
                <Space size={8} wrap>
                  <Button
                    size="small"
                    icon={copiedSql ? <Check size={13} strokeWidth={2} /> : <Copy size={13} strokeWidth={1.8} />}
                    disabled={!ddlData?.sql}
                    onClick={() => void handleCopySql()}
                  >
                    {copiedSql ? '已复制 SQL' : '一键复制 SQL'}
                  </Button>
                  <Button
                    size="small"
                    type="primary"
                    icon={<Download size={13} strokeWidth={1.8} />}
                    disabled={!ddlData?.sql}
                    onClick={handleDownloadSql}
                  >
                    下载 {ddlData?.fileName || '.sql'}
                  </Button>
                </Space>
              </div>

              <div style={{ padding: '16px 20px', display: 'flex', flexDirection: 'column', gap: 14 }}>
                <div className="form-section-group" style={{ marginBottom: 0 }}>
                  <div className="form-section-title">方言与 Schema 参数</div>
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                    <div>
                      <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                        数据库方言版本
                      </div>
                      <div className="meta-ddl-segmented-wrap">
                        <Segmented
                          value={ddlDbType}
                          onChange={(val) => {
                            const next = String(val);
                            setDdlDbType(next);
                            const nextSc = DB_TYPE_TEMPLATES[next]?.defaultSchema ?? '';
                            setDdlSchema(nextSc);
                            void fetchDdlPreview(next, nextSc);
                          }}
                          options={[
                            { value: 'DM8', label: '达梦 DM8 版' },
                            { value: 'OPENGAUSS', label: 'openGauss / GaussDB 版' },
                            { value: 'POSTGRESQL', label: 'PostgreSQL' },
                            { value: 'MYSQL', label: 'MySQL' },
                            { value: 'ORACLE', label: 'Oracle' },
                            { value: 'H2', label: 'H2' },
                          ]}
                        />
                      </div>
                    </div>

                    <Row gutter={16} align="bottom">
                      <Col xs={16} sm={10}>
                        <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 4 }}>
                          目标 Schema（留空则不加前缀）
                        </div>
                        <Input
                          className="mono"
                          allowClear
                          placeholder="如 MIG_TEST 或留空"
                          value={ddlSchema}
                          onChange={(e) => setDdlSchema(e.target.value)}
                          onPressEnter={() => void fetchDdlPreview(ddlDbType, ddlSchema)}
                        />
                      </Col>
                      <Col xs={8} sm={5}>
                        <Button
                          loading={ddlLoading}
                          icon={<RefreshCw size={13} strokeWidth={1.8} />}
                          onClick={() => void fetchDdlPreview(ddlDbType, ddlSchema)}
                        >
                          刷新脚本
                        </Button>
                      </Col>
                      <Col
                        xs={24}
                        sm={9}
                        style={{
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'flex-end',
                          minHeight: 'var(--ctrl-h)',
                        }}
                      >
                        <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                          含索引、注释及 V2+ 增量脚本
                          {ddlData?.fileName ? (
                            <>
                              {' '}· <span className="mono">{ddlData.fileName}</span>
                            </>
                          ) : null}
                        </span>
                      </Col>
                    </Row>
                  </div>
                </div>

                <div
                  className="terminal-box"
                  style={{
                    minHeight: 240,
                    maxHeight: 'calc(100vh - 440px)',
                    overflowY: 'auto',
                    whiteSpace: 'pre',
                    lineHeight: 1.55,
                    userSelect: 'text',
                  }}
                >
                  {ddlLoading ? '正在生成建表与增量升级脚本...' : ddlData?.sql || ''}
                </div>
              </div>
            </section>
          )}
        </div>
      </div>
    </div>
  );
}
