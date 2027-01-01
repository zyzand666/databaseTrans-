import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Card,
  Col,
  Descriptions,
  Drawer,
  Dropdown,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Row,
  Select,
  Space,
  Spin,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import {
  AlertCircle,
  Check,
  CheckCircle2,
  ChevronDown,
  Copy,
  Database,
  Eraser,
  Eye,
  FolderCog,
  Pencil,
  PlugZap,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  Trash2,
  X,
} from 'lucide-react';
import { api } from '../api/client';
import type {
  ColumnMeta,
  ConnectionPoolItem,
  DialectDescriptor,
  DriverListPayload,
  MigDatasource,
  TableMeta,
  TableSummary,
} from '../types/migrator';
import { PageHeader, StatusPill } from '../components/ui/GeistUI';
import { copyTextToClipboard } from '../utils/clipboard';
import {
  buildJdbcUrlFromTemplate,
  computeDatasourceFormSyncPatch,
  defaultDbFor,
  isValidPort,
} from '../utils/jdbcUrlSync';

function formatNativeType(c: ColumnMeta): string {
  const v = c.nativeType || '';
  if (v.includes('(')) return v;
  if (c.precision > 0) {
    return c.scale > 0 ? `${v}(${c.precision},${c.scale})` : `${v}(${c.precision})`;
  }
  if (c.length > 0) {
    return `${v}(${c.length})`;
  }
  return v;
}

export default function DatasourcesPage() {
  const [datasources, setDatasources] = useState<MigDatasource[]>([]);
  const [poolByDsId, setPoolByDsId] = useState<Record<string, ConnectionPoolItem>>({});
  const [drivers, setDrivers] = useState<DriverListPayload | null>(null);
  const [loading, setLoading] = useState(false);
  const [reloadingDrivers, setReloadingDrivers] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<MigDatasource | null>(null);
  const [testing, setTesting] = useState(false);
  const [testingRowId, setTestingRowId] = useState<string | null>(null);
  const [refreshingCacheRowId, setRefreshingCacheRowId] = useState<string | null>(null);
  const [refreshingAllCache, setRefreshingAllCache] = useState(false);
  const [batchTesting, setBatchTesting] = useState(false);
  const [batchTestProgress, setBatchTestProgress] = useState<{ done: number; total: number } | null>(null);
  const [saving, setSaving] = useState(false);
  const [copiedUrlId, setCopiedUrlId] = useState<string | null>(null);
  const [modalTestResult, setModalTestResult] = useState<{
    success: boolean;
    summary: string;
    detail?: string;
    testedAt: string;
  } | null>(null);
  const [copiedTestErr, setCopiedTestErr] = useState(false);
  const [form] = Form.useForm();
  const sshEnabled = Form.useWatch('sshEnabled', form) as boolean | undefined;
  const sshAuthType = Form.useWatch('sshAuthType', form) as string | undefined;

  // Table toolbar filters
  const [keyword, setKeyword] = useState('');
  const [roleFilter, setRoleFilter] = useState<string | undefined>(undefined);
  const [dbTypeFilter, setDbTypeFilter] = useState<string | undefined>(undefined);
  const [statusFilter, setStatusFilter] = useState<string | undefined>(undefined);

  // Re-entrancy guard for real-time bidirectional JDBC URL <-> endpoint fields sync
  const syncingUrlRef = useRef(false);

  // Metadata explorer drawer
  const [metaDrawerDs, setMetaDrawerDs] = useState<MigDatasource | null>(null);
  const [schemas, setSchemas] = useState<string[]>([]);
  const [selectedSchema, setSelectedSchema] = useState<string>('');
  const [tables, setTables] = useState<TableSummary[]>([]);
  const [tableKeyword, setTableKeyword] = useState('');
  const [tableLoading, setTableLoading] = useState(false);
  const [metaTablePage, setMetaTablePage] = useState(1);
  const [metaTablePageSize, setMetaTablePageSize] = useState(50);
  const [inspectedTable, setInspectedTable] = useState<TableMeta | null>(null);
  const [columnKeyword, setColumnKeyword] = useState('');
  const [inspectLoading, setInspectLoading] = useState(false);
  const inspectReqSeqRef = useRef(0);
  const testedStateRef = useRef<{ fingerprint: string; status: 'SUCCESS' | 'FAILED' } | null>(null);

  const buildConnFingerprint = (payload: Partial<MigDatasource>) =>
    JSON.stringify([
      payload.dbType || '',
      payload.jdbcUrl || '',
      payload.driverClass || '',
      payload.driverJar || '',
      payload.username || '',
      payload.password || '',
      payload.extParamsJson || '',
    ]);

  const loadPoolsQuietly = async () => {
    try {
      const snap = await api.getConnectionPools();
      const map: Record<string, ConnectionPoolItem> = {};
      (snap.datasources || []).forEach((item) => {
        if (item.datasourceId) map[item.datasourceId] = item;
      });
      setPoolByDsId(map);
    } catch {
      // ignore non-critical pool status fetch error
    }
  };

  const loadAll = async (forceRefresh = false) => {
    setLoading(true);
    try {
      const [dsList, drv] = await Promise.all([api.listDatasources(forceRefresh), api.listDrivers()]);
      setDatasources(dsList);
      setDrivers(drv);
      void loadPoolsQuietly();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载数据库连接失败');
    } finally {
      setLoading(false);
    }
  };

  const reloadDatasourcesOnly = async () => {
    try {
      setDatasources(await api.listDatasources(true));
      void loadPoolsQuietly();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '刷新数据库连接列表失败');
    }
  };

  useEffect(() => {
    loadAll();
    const onPoolsChanged = () => void loadPoolsQuietly();
    window.addEventListener('db-migrator:pools-changed', onPoolsChanged);
    window.addEventListener('db-migrator:pools-synced', onPoolsChanged);
    return () => {
      window.removeEventListener('db-migrator:pools-changed', onPoolsChanged);
      window.removeEventListener('db-migrator:pools-synced', onPoolsChanged);
    };
  }, []);

  const sshSummaryMap = useMemo(() => {
    const map = new Map<string, string>();
    datasources.forEach((ds) => {
      if (!ds.extParamsJson) return;
      try {
        const ext = JSON.parse(ds.extParamsJson);
        if (ext?.sshEnabled) {
          map.set(ds.id, `SSH ${ext.sshHost}:${ext.sshPort || 22}`);
        }
      } catch {
        // ignore invalid JSON
      }
    });
    return map;
  }, [datasources]);

  const dialectMap = useMemo(() => {
    const m = new Map<string, DialectDescriptor>();
    (drivers?.dialects || []).forEach((d) => m.set(d.dbType, d));
    return m;
  }, [drivers]);

  const formatDbTypeLabel = (dbType: string) => {
    const desc = dialectMap.get(dbType);
    return desc?.displayName ? `${dbType} · ${desc.displayName}` : dbType;
  };

  const dbTypeFilterOptions = useMemo(() => {
    const seen = new Set<string>();
    const opts: Array<{ value: string; label: string }> = [];
    (drivers?.dialects || []).forEach((d) => {
      seen.add(d.dbType);
      opts.push({ value: d.dbType, label: `${d.dbType} · ${d.displayName}` });
    });
    datasources.forEach((ds) => {
      if (!seen.has(ds.dbType)) {
        seen.add(ds.dbType);
        opts.push({ value: ds.dbType, label: ds.dbType });
      }
    });
    return opts;
  }, [drivers, datasources]);

  const filteredDatasources = useMemo(() => {
    const q = keyword.trim().toLowerCase();
    return datasources.filter((ds) => {
      if (roleFilter && ds.role !== roleFilter) return false;
      if (dbTypeFilter && ds.dbType !== dbTypeFilter) return false;
      if (statusFilter) {
        if (statusFilter === 'UNTESTED' && ds.lastTestStatus) return false;
        if (statusFilter !== 'UNTESTED' && ds.lastTestStatus !== statusFilter) return false;
      }
      if (q) {
        const hay = `${ds.name} ${ds.host || ''} ${ds.jdbcUrl || ''} ${ds.dbType} ${ds.defaultSchema || ''} ${ds.remark || ''}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      return true;
    });
  }, [datasources, keyword, roleFilter, dbTypeFilter, statusFilter]);

  const hasActiveFilter = Boolean(keyword.trim() || roleFilter || dbTypeFilter || statusFilter);

  const filteredTables = useMemo(() => {
    const q = tableKeyword.trim().toLowerCase();
    if (!q) return tables;
    return tables.filter(
      (t) =>
        t.tableName.toLowerCase().includes(q) ||
        (t.comment || '').toLowerCase().includes(q)
    );
  }, [tables, tableKeyword]);

  const filteredInspectedColumns = useMemo(() => {
    const cols = inspectedTable?.columns || [];
    const q = columnKeyword.trim().toLowerCase();
    if (!q) return cols;
    return cols.filter(
      (c) =>
        (c.name || '').toLowerCase().includes(q) ||
        (c.comment || '').toLowerCase().includes(q) ||
        (c.nativeType || '').toLowerCase().includes(q) ||
        (c.canonicalType || '').toLowerCase().includes(q)
    );
  }, [inspectedTable, columnKeyword]);

  const handleReloadDrivers = async () => {
    setReloadingDrivers(true);
    try {
      const res = await api.reloadDrivers();
      setDrivers(res);
      message.success(`已重新扫描外置驱动目录，发现 ${res.externalDrivers.length} 个外置驱动 JAR`);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '刷新驱动失败');
    } finally {
      setReloadingDrivers(false);
    }
  };

  const openCreate = () => {
    setEditing(null);
    setModalTestResult(null);
    setCopiedTestErr(false);
    testedStateRef.current = null;
    form.resetFields();
    const defaultDialect =
      drivers?.dialects.find((d) => d.dbType === 'ORACLE') || drivers?.dialects[0];
    const dbType = defaultDialect?.dbType || 'ORACLE';
    const initialPort = isValidPort(defaultDialect?.defaultPort)
      ? defaultDialect!.defaultPort
      : undefined;
    const initialDb = defaultDbFor(dbType);
    const initialUrl =
      buildJdbcUrlFromTemplate(
        dbType,
        {
          host: '127.0.0.1',
          port: initialPort,
          databaseName: initialDb,
          defaultSchema: dbType === 'DM8' ? initialDb : '',
        },
        drivers?.dialects || []
      ) || '';
    form.setFieldsValue({
      role: 'SOURCE',
      dbType,
      host: '127.0.0.1',
      port: initialPort,
      databaseName: initialDb,
      defaultSchema: dbType === 'DM8' ? initialDb : '',
      driverClass: defaultDialect?.defaultDriverClass || '',
      jdbcUrl: initialUrl,
      sshEnabled: false,
      sshPort: 22,
      sshAuthType: 'PRIVATE_KEY',
      sshPrivateKeyPath: '',
      sshPassphrase: '',
      sshPassword: '',
      sshRemoteHost: '127.0.0.1',
      sshRemotePort: initialPort || 5432,
    });
    setModalOpen(true);
  };

  const openEdit = (record: MigDatasource) => {
    setEditing(record);
    setModalTestResult(null);
    setCopiedTestErr(false);
    testedStateRef.current = null;
    form.resetFields();
    let sshObj: Record<string, unknown> = {};
    if (record.extParamsJson) {
      try {
        sshObj = JSON.parse(record.extParamsJson);
      } catch {
        sshObj = {};
      }
    }
    const existingSshPassword =
      typeof sshObj.sshPassword === 'string' && sshObj.sshPassword.length > 0
        ? sshObj.sshPassword
        : sshObj.sshEnabled && sshObj.sshAuthType === 'PASSWORD'
          ? '******'
          : '';
    const existingSshPassphrase =
      typeof sshObj.sshPassphrase === 'string' && sshObj.sshPassphrase.length > 0
        ? sshObj.sshPassphrase
        : '';
    const safePort = isValidPort(record.port) ? record.port : undefined;
    form.setFieldsValue({
      ...record,
      port: safePort,
      password: '******',
      sshEnabled: !!sshObj.sshEnabled,
      sshHost: (sshObj.sshHost as string) || '',
      sshPort: (sshObj.sshPort as number) || 22,
      sshUsername: (sshObj.sshUsername as string) || '',
      sshAuthType: (sshObj.sshAuthType as string) || 'PRIVATE_KEY',
      sshPrivateKeyPath: (sshObj.sshPrivateKeyPath as string) || '',
      sshPassphrase: existingSshPassphrase,
      sshPassword: existingSshPassword,
      sshRemoteHost: (sshObj.sshRemoteHost as string) || '127.0.0.1',
      sshRemotePort: (sshObj.sshRemotePort as number) || safePort || 5432,
    });
    setModalOpen(true);
  };

  const buildPayloadWithSsh = (vals: Record<string, unknown>) => {
    const {
      sshEnabled: se,
      sshHost,
      sshPort,
      sshUsername,
      sshAuthType: sat,
      sshPrivateKeyPath,
      sshPassphrase,
      sshPassword,
      sshRemoteHost,
      sshRemotePort,
      ...rest
    } = vals;
    const extParamsJson = se
      ? JSON.stringify({
          sshEnabled: true,
          sshHost,
          sshPort: sshPort || 22,
          sshUsername,
          sshAuthType: sat || 'PRIVATE_KEY',
          sshPrivateKeyPath,
          sshPassphrase,
          sshPassword,
          sshRemoteHost: sshRemoteHost || '127.0.0.1',
          sshRemotePort: sshRemotePort || rest.port || 5432,
        })
      : JSON.stringify({ sshEnabled: false });
    return { ...rest, extParamsJson };
  };

  const handleFormValuesChange = (
    changedValues: Record<string, unknown>,
    allValues: Record<string, unknown>
  ) => {
    if (syncingUrlRef.current) return;
    const dialects = drivers?.dialects || [];
    if (dialects.length === 0) return;

    const patch = computeDatasourceFormSyncPatch({
      changedValues,
      allValues: {
        dbType: allValues.dbType as string | undefined,
        host: allValues.host as string | undefined,
        port: allValues.port as number | null | undefined,
        databaseName: allValues.databaseName as string | undefined,
        defaultSchema: allValues.defaultSchema as string | undefined,
        driverClass: allValues.driverClass as string | undefined,
        jdbcUrl: allValues.jdbcUrl as string | undefined,
      },
      dialects,
    });

    if (Object.keys(patch).length > 0) {
      syncingUrlRef.current = true;
      try {
        form.setFieldsValue(patch);
      } finally {
        syncingUrlRef.current = false;
      }
    }
  };

  const handleTest = async () => {
    let vals: Record<string, unknown>;
    try {
      vals = await form.validateFields();
    } catch {
      return;
    }
    setTesting(true);
    setCopiedTestErr(false);
    const now = new Date();
    const testedAt = `${String(now.getHours()).padStart(2, '0')}:${String(now.getMinutes()).padStart(2, '0')}:${String(
      now.getSeconds()
    ).padStart(2, '0')}`;
    try {
      const payload = buildPayloadWithSsh(vals);
      const res = await api.testDatasource({ ...payload, id: editing?.id });
      const nextStatus: 'SUCCESS' | 'FAILED' = res.success ? 'SUCCESS' : 'FAILED';
      testedStateRef.current = {
        fingerprint: buildConnFingerprint(payload),
        status: nextStatus,
      };
      if (res.success) {
        const product = res.databaseProduct || res.dbProduct || '数据库';
        const rawVer = res.databaseVersion || res.dbVersion || '';
        const shortVer = rawVer.split('\n')[0].slice(0, 80);
        const summaryText = `${res.message || '连接成功'} · ${product}${shortVer ? ` (${shortVer})` : ''} · 耗时 ${res.elapsedMs}ms`;
        setModalTestResult({
          success: true,
          summary: summaryText,
          testedAt,
        });
        message.success(
          `${res.message || '连接成功'}！${product}${shortVer ? ` · ${shortVer}` : ''} (${res.elapsedMs}ms)`
        );
      } else {
        const errMsg = res.message || '无法建立数据库连接';
        setModalTestResult({
          success: false,
          summary: '连通性测试失败',
          detail: errMsg,
          testedAt,
        });
        message.error(`连接失败：${errMsg}`);
      }
      if (editing?.id) {
        const nowIso = new Date().toISOString();
        setDatasources((prev) =>
          prev.map((d) =>
            d.id === editing.id ? { ...d, lastTestStatus: nextStatus, lastTestTime: nowIso } : d
          )
        );
        await reloadDatasourcesOnly();
      }
    } catch (e: unknown) {
      const errMsg = e instanceof Error ? e.message : '测试失败';
      setModalTestResult({
        success: false,
        summary: '连通性测试异常',
        detail: errMsg,
        testedAt,
      });
      message.error(errMsg);
    } finally {
      setTesting(false);
    }
  };

  const handleTestRow = async (record: MigDatasource) => {
    setTestingRowId(record.id);
    try {
      const res = await api.testDatasource({
        ...record,
        id: record.id,
        password: '******',
      });
      const nextStatus: 'SUCCESS' | 'FAILED' = res.success ? 'SUCCESS' : 'FAILED';
      const nowIso = new Date().toISOString();
      setDatasources((prev) =>
        prev.map((d) =>
          d.id === record.id ? { ...d, lastTestStatus: nextStatus, lastTestTime: nowIso } : d
        )
      );
      if (res.success) {
        const product = res.databaseProduct || res.dbProduct || record.dbType;
        message.success(`「${record.name}」连通成功！${product} (${res.elapsedMs}ms)`);
      } else {
        message.error(`「${record.name}」连接失败：${res.message}`);
      }
      await reloadDatasourcesOnly();
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '测试连通性失败');
    } finally {
      setTestingRowId(null);
    }
  };

  const handleBatchTestAll = async () => {
    const targets = datasources;
    if (targets.length === 0 || batchTesting) return;
    setBatchTesting(true);
    setBatchTestProgress({ done: 0, total: targets.length });
    let passed = 0;
    const failedNames: string[] = [];
    let completed = 0;
    const queue = [...targets];
    const concurrency = Math.min(3, queue.length);

    const worker = async () => {
      while (queue.length > 0) {
        const ds = queue.shift();
        if (!ds) break;
        let nextStatus: 'SUCCESS' | 'FAILED' = 'FAILED';
        try {
          const res = await api.testDatasource({
            ...ds,
            id: ds.id,
            password: '******',
          });
          if (res.success) {
            nextStatus = 'SUCCESS';
            passed += 1;
          } else {
            failedNames.push(ds.name);
          }
        } catch {
          failedNames.push(ds.name);
        } finally {
          const nowIso = new Date().toISOString();
          completed += 1;
          setBatchTestProgress({ done: completed, total: targets.length });
          setDatasources((prev) =>
            prev.map((d) =>
              d.id === ds.id ? { ...d, lastTestStatus: nextStatus, lastTestTime: nowIso } : d
            )
          );
        }
      }
    };

    try {
      await Promise.all(Array.from({ length: concurrency }, () => worker()));
      await reloadDatasourcesOnly();
      if (failedNames.length === 0) {
        message.success(`批量测试完成：全部 ${targets.length} 个数据库连接均已连通`);
      } else {
        const preview = failedNames.slice(0, 3).join('、');
        const suffix = failedNames.length > 3 ? ` 等 ${failedNames.length} 个` : '';
        message.warning(
          `批量测试完成：成功 ${passed} 个，失败 ${failedNames.length} 个（${preview}${suffix}）`
        );
      }
    } finally {
      setBatchTesting(false);
      setBatchTestProgress(null);
    }
  };

  const handleCopyJdbcUrl = async (url: string, id: string) => {
    const ok = await copyTextToClipboard(url);
    if (ok) {
      setCopiedUrlId(id);
      message.success('已复制 JDBC URL');
      setTimeout(() => {
        setCopiedUrlId((prev) => (prev === id ? null : prev));
      }, 2000);
    } else {
      message.error('复制失败，请手动选中复制');
    }
  };

  const handleSave = async () => {
    let vals: Record<string, unknown>;
    try {
      vals = await form.validateFields();
    } catch {
      return;
    }
    setSaving(true);
    try {
      if (typeof vals.defaultSchema === 'string') {
        vals.defaultSchema = vals.defaultSchema.trim();
      }
      const payload = buildPayloadWithSsh(vals);
      const fp = buildConnFingerprint(payload);
      const payloadWithTestStatus: Partial<MigDatasource> =
        testedStateRef.current && testedStateRef.current.fingerprint === fp
          ? { ...payload, lastTestStatus: testedStateRef.current.status }
          : payload;
      if (editing) {
        const saved = await api.updateDatasource(editing.id, payloadWithTestStatus);
        setDatasources((prev) => prev.map((d) => (d.id === saved.id ? saved : d)));
        message.success('数据库连接已更新，连接池已热刷新');
      } else {
        const saved = await api.createDatasource(payloadWithTestStatus);
        setDatasources((prev) => [saved, ...prev]);
        message.success('数据库连接已创建（密码已 AES-GCM 加密落库）');
      }
      setModalOpen(false);
      await reloadDatasourcesOnly();
      window.dispatchEvent(new CustomEvent('db-migrator:pools-changed'));
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '保存失败');
    } finally {
      setSaving(false);
    }
  };

  const resolvePreferredSchema = (preferredRaw: string | undefined, scList: string[]): {
    schema: string;
    options: string[];
  } => {
    const preferred = (preferredRaw || '').trim();
    if (!preferred) {
      return { schema: scList[0] || '', options: scList };
    }
    const exact = scList.find((s) => s === preferred);
    if (exact) {
      return { schema: exact, options: scList };
    }
    const ciMatch = scList.find((s) => s.toLowerCase() === preferred.toLowerCase());
    if (ciMatch) {
      return { schema: ciMatch, options: scList };
    }
    return { schema: preferred, options: [preferred, ...scList] };
  };

  const openMetadataExplorer = async (ds: MigDatasource) => {
    const reqSeq = ++inspectReqSeqRef.current;
    const initialDefault = (ds.defaultSchema || '').trim();
    setMetaDrawerDs(ds);
    setSchemas(initialDefault ? [initialDefault] : []);
    setSelectedSchema(initialDefault);
    setInspectedTable(null);
    setColumnKeyword('');
    setInspectLoading(false);
    setTables([]);
    setTableKeyword('');
    setMetaTablePage(1);
    setTableLoading(true);
    try {
      if (initialDefault) {
        const [scList, initialTbls] = await Promise.all([
          api.listSchemas(ds.id),
          api.listTables(ds.id, initialDefault).catch(() => null),
        ]);
        if (reqSeq !== inspectReqSeqRef.current) return;
        const { schema: initSchema, options: mergedSchemas } = resolvePreferredSchema(ds.defaultSchema, scList);
        setSchemas(mergedSchemas);
        setSelectedSchema(initSchema);
        if (initSchema === initialDefault && initialTbls !== null) {
          setTables(initialTbls);
        } else if (initSchema) {
          const tbls = await api.listTables(ds.id, initSchema);
          if (reqSeq !== inspectReqSeqRef.current) return;
          setTables(tbls);
        }
      } else {
        const scList = await api.listSchemas(ds.id);
        if (reqSeq !== inspectReqSeqRef.current) return;
        const { schema: initSchema, options: mergedSchemas } = resolvePreferredSchema(ds.defaultSchema, scList);
        setSchemas(mergedSchemas);
        setSelectedSchema(initSchema);
        if (initSchema) {
          const tbls = await api.listTables(ds.id, initSchema);
          if (reqSeq !== inspectReqSeqRef.current) return;
          setTables(tbls);
        }
      }
    } catch (e: unknown) {
      if (reqSeq === inspectReqSeqRef.current) {
        message.error(e instanceof Error ? e.message : '采集元数据失败');
      }
    } finally {
      if (reqSeq === inspectReqSeqRef.current) {
        setTableLoading(false);
      }
      window.dispatchEvent(new CustomEvent('db-migrator:pools-changed'));
    }
  };

  const handleSchemaSelect = async (schema: string) => {
    if (!metaDrawerDs) return;
    inspectReqSeqRef.current += 1;
    setSelectedSchema(schema);
    setInspectedTable(null);
    setColumnKeyword('');
    setMetaTablePage(1);
    setInspectLoading(false);
    setTableLoading(true);
    try {
      const tbls = await api.listTables(metaDrawerDs.id, schema);
      setTables(tbls);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '查询表列表失败');
    } finally {
      setTableLoading(false);
      window.dispatchEvent(new CustomEvent('db-migrator:pools-changed'));
    }
  };

  const handleRefreshMetadataDrawer = async () => {
    if (!metaDrawerDs) return;
    const reqSeq = ++inspectReqSeqRef.current;
    setTableLoading(true);
    try {
      const scList = await api.listSchemas(metaDrawerDs.id, true);
      if (reqSeq !== inspectReqSeqRef.current) return;
      const { schema: targetSc, options: mergedSchemas } = resolvePreferredSchema(
        selectedSchema || metaDrawerDs.defaultSchema,
        scList
      );
      setSchemas(mergedSchemas);
      setSelectedSchema(targetSc);
      if (targetSc) {
        const inspectTargetName = inspectedTable?.tableName;
        if (inspectTargetName) {
          setInspectLoading(true);
          const [tbls, metaRes] = await Promise.all([
            api.listTables(metaDrawerDs.id, targetSc, true),
            api.inspectTable(metaDrawerDs.id, inspectTargetName, targetSc, true).catch(() => null),
          ]);
          if (reqSeq !== inspectReqSeqRef.current) return;
          setTables(tbls);
          if (metaRes && tbls.some((t) => t.tableName === inspectTargetName)) {
            setInspectedTable(metaRes);
          }
          setInspectLoading(false);
        } else {
          const tbls = await api.listTables(metaDrawerDs.id, targetSc, true);
          if (reqSeq !== inspectReqSeqRef.current) return;
          setTables(tbls);
        }
      }
      message.success('已刷新最新模式与表结构');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '刷新表结构失败');
    } finally {
      setTableLoading(false);
      window.dispatchEvent(new CustomEvent('db-migrator:pools-changed'));
    }
  };

  const handleRefreshRowCache = async (record: MigDatasource) => {
    setRefreshingCacheRowId(record.id);
    try {
      const res = await api.refreshDatasourceCache(record.id);
      message.success(
        `已清空「${res.datasourceName}」缓存（清理 ${res.evictedMetadataCount} 项元数据${
          res.evictedDerivedProjects > 0 ? `及 ${res.evictedDerivedProjects} 个关联批次分析缓存` : ''
        }），后续查询将实时读取最新库表`
      );
      if (metaDrawerDs?.id === record.id) {
        await handleRefreshMetadataDrawer();
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '清空数据源缓存失败');
    } finally {
      setRefreshingCacheRowId(null);
    }
  };

  const handleRefreshAllCaches = async () => {
    setRefreshingAllCache(true);
    try {
      const res = await api.refreshAllDatasourceCaches();
      message.success(
        `已清空全部数据源缓存（清理 ${res.evictedMetadataCount} 项元数据${
          res.evictedDerivedProjects > 0 ? `及 ${res.evictedDerivedProjects} 个关联批次分析缓存` : ''
        }），后续查询将实时读取最新库表`
      );
      if (metaDrawerDs) {
        await handleRefreshMetadataDrawer();
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '清空全部数据源缓存失败');
    } finally {
      setRefreshingAllCache(false);
    }
  };

  const handleInspectTable = async (tableName: string) => {
    if (!metaDrawerDs) return;
    const reqSeq = ++inspectReqSeqRef.current;
    setColumnKeyword('');
    setInspectLoading(true);
    try {
      const meta = await api.inspectTable(metaDrawerDs.id, tableName, selectedSchema);
      if (reqSeq !== inspectReqSeqRef.current) return;
      setInspectedTable(meta);
    } catch (e: unknown) {
      if (reqSeq !== inspectReqSeqRef.current) return;
      message.error(e instanceof Error ? e.message : '读取表结构失败');
    } finally {
      if (reqSeq === inspectReqSeqRef.current) {
        setInspectLoading(false);
      }
    }
  };

  return (
    <div>
      <PageHeader
        title="数据库连接管理"
        subtitle={
          <>
            统一维护来源库（老库）与目标库（新库）连接，已内置 Oracle 10g/11g/19c、openGauss / GaussDB、达梦 DM8 驱动；如需接入其他数据库可将驱动 JAR 放入{' '}
            <span className="code-inline">./drivers/</span> 目录后点刷新
          </>
        }
        extra={
          <>
            <Button
              icon={<PlugZap size={14} strokeWidth={1.8} />}
              loading={batchTesting}
              disabled={datasources.length === 0}
              onClick={() => void handleBatchTestAll()}
            >
              {batchTesting && batchTestProgress
                ? `测试中 (${batchTestProgress.done}/${batchTestProgress.total})`
                : '批量测试全部连接'}
            </Button>
            <Dropdown
              menu={{
                items: [
                  {
                    key: 'clear-all-cache',
                    label: refreshingAllCache ? '正在清空全部库缓存...' : '清空全部库缓存',
                    icon: <Eraser size={14} strokeWidth={1.8} />,
                    disabled: datasources.length === 0 || refreshingAllCache,
                    onClick: () => void handleRefreshAllCaches(),
                  },
                  {
                    key: 'reload-drivers',
                    label: reloadingDrivers ? '正在扫描扩展驱动...' : '扫描扩展驱动',
                    icon: <FolderCog size={14} strokeWidth={1.8} />,
                    disabled: reloadingDrivers,
                    onClick: () => void handleReloadDrivers(),
                  },
                ],
              }}
            >
              <Button loading={refreshingAllCache || reloadingDrivers}>
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                  <span>更多维护</span>
                  <ChevronDown size={13} strokeWidth={1.9} />
                </span>
              </Button>
            </Dropdown>
            <Button
              icon={<RefreshCw size={14} strokeWidth={1.8} />}
              onClick={() => loadAll(true)}
            >
              刷新
            </Button>
            <Button
              type="primary"
              icon={<Plus size={14} strokeWidth={2} />}
              onClick={openCreate}
            >
              新增数据库连接
            </Button>
          </>
        }
      />

      {drivers && (
        <div className="geist-card ds-driver-bar">
          <div className="ds-driver-bar-pills">
            <span
              style={{
                fontSize: 'var(--fs-xs)',
                fontWeight: 600,
                color: 'var(--text-secondary)',
                whiteSpace: 'nowrap',
                flexShrink: 0,
              }}
            >
              支持方言
            </span>
            {drivers.dialects.map((d) => (
              <StatusPill key={d.dbType} tone={d.builtInDriver ? 'blue' : 'neutral'} mono>
                {d.dbType} · {d.displayName}
              </StatusPill>
            ))}
          </div>
          <Tooltip title={`外置驱动目录：${drivers.driversDir.replace(/\\/g, '/')}`}>
            <div className="ds-driver-bar-meta">
              扩展驱动{' '}
              <span className="mono" style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                {drivers.externalDrivers.length}
              </span>{' '}
              个 · <span className="code-inline">./drivers/</span>
            </div>
          </Tooltip>
        </div>
      )}

      {datasources.length === 0 && !loading ? (
        <div className="geist-empty-hero">
          <div
            style={{
              width: 44,
              height: 44,
              borderRadius: 10,
              background: 'var(--bg-subtle)',
              border: '1px solid var(--border-default)',
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              marginBottom: 14,
              color: 'var(--text-primary)',
            }}
          >
            <Database size={20} strokeWidth={1.75} />
          </div>
          <div style={{ fontSize: 'var(--fs-md)', fontWeight: 600, color: 'var(--text-primary)' }}>
            暂无数据库连接
          </div>
          <p
            style={{
              fontSize: 'var(--fs-sm)',
              color: 'var(--text-muted)',
              maxWidth: 540,
              margin: '6px auto 20px',
              lineHeight: 1.65,
            }}
          >
            添加您的来源库（如 Oracle / MySQL）与目标库（如 达梦 DM8 / openGauss）连接后，即可在线浏览表结构并创建可视化迁移批次。支持直连与 SSH 隧道转发。
          </p>
          <Button
            type="primary"
            size="large"
            icon={<Plus size={15} strokeWidth={1.8} />}
            onClick={openCreate}
          >
            新增数据库连接
          </Button>
        </div>
      ) : (
        <Card
          styles={{ body: { padding: 0 } }}
          title={
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <span>全部数据库连接</span>
              <StatusPill tone="neutral" mono>
                {hasActiveFilter
                  ? `${filteredDatasources.length} / ${datasources.length}`
                  : datasources.length}
              </StatusPill>
            </div>
          }
          extra={
            <Space size={8} wrap>
              <Input
                allowClear
                size="small"
                style={{ width: 210 }}
                prefix={<Search size={13} color="var(--text-subtle)" />}
                placeholder="搜索名称、主机、URL 或类型..."
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
              />
              <Select
                allowClear
                size="small"
                style={{ width: 112 }}
                placeholder="用途"
                value={roleFilter}
                onChange={setRoleFilter}
                options={[
                  { value: 'SOURCE', label: '来源库' },
                  { value: 'TARGET', label: '目标库' },
                  { value: 'BOTH', label: '通用库' },
                ]}
              />
              <Select
                allowClear
                size="small"
                style={{ width: 150 }}
                placeholder="数据库类型"
                value={dbTypeFilter}
                onChange={setDbTypeFilter}
                options={dbTypeFilterOptions}
              />
              <Select
                allowClear
                size="small"
                style={{ width: 116 }}
                placeholder="连通状态"
                value={statusFilter}
                onChange={setStatusFilter}
                options={[
                  { value: 'SUCCESS', label: '已连通' },
                  { value: 'FAILED', label: '连接失败' },
                  { value: 'UNTESTED', label: '未测试' },
                ]}
              />
            </Space>
          }
        >
          <Table
            size="small"
            rowKey="id"
            loading={loading}
            scroll={{ x: 1260 }}
            dataSource={filteredDatasources}
            pagination={{
              defaultPageSize: 10,
              showSizeChanger: true,
              pageSizeOptions: ['10', '20', '50'],
              showTotal: (t) => `共 ${t.toLocaleString()} 个数据库连接`,
            }}
            columns={[
              {
                title: '连接名称',
                dataIndex: 'name',
                width: 190,
                render: (v: string, r: MigDatasource) => (
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, minWidth: 0 }}>
                    <div
                      style={{
                        width: 28,
                        height: 28,
                        borderRadius: 7,
                        background: 'var(--bg-subtle)',
                        border: '1px solid var(--border-default)',
                        display: 'inline-flex',
                        alignItems: 'center',
                        justifyContent: 'center',
                        color: 'var(--text-primary)',
                        flexShrink: 0,
                      }}
                    >
                      <Database size={13} strokeWidth={1.8} />
                    </div>
                    <div style={{ minWidth: 0 }}>
                      <div style={{ fontWeight: 600, color: 'var(--text-primary)', wordBreak: 'break-word' }}>
                        {v}
                      </div>
                      {r.remark && (
                        <div
                          style={{
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-muted)',
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                          title={r.remark}
                        >
                          {r.remark}
                        </div>
                      )}
                    </div>
                  </div>
                ),
              },
              {
                title: '用途',
                dataIndex: 'role',
                width: 108,
                render: (role: string) => (
                  <StatusPill
                    tone={role === 'SOURCE' ? 'amber' : role === 'TARGET' ? 'green' : 'violet'}
                  >
                    {role === 'SOURCE' ? '来源库' : role === 'TARGET' ? '目标库' : '通用库'}
                  </StatusPill>
                ),
              },
              {
                title: '类型',
                dataIndex: 'dbType',
                width: 148,
                render: (t: string) => {
                  const label = formatDbTypeLabel(t);
                  return (
                    <Tooltip title={label}>
                      <StatusPill
                        tone="neutral"
                        mono
                        style={{
                          maxWidth: 132,
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                          display: 'inline-block',
                          verticalAlign: 'middle',
                        }}
                      >
                        {label}
                      </StatusPill>
                    </Tooltip>
                  );
                },
              },
              {
                title: 'JDBC 连接信息',
                dataIndex: 'jdbcUrl',
                render: (url: string, r: MigDatasource) => (
                  <div style={{ minWidth: 0 }}>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 4, minWidth: 0 }}>
                      <Tooltip title={url} placement="topLeft">
                        <span
                          className="code-inline"
                          style={{
                            display: 'inline-block',
                            maxWidth: 'calc(100% - 28px)',
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                            verticalAlign: 'bottom',
                          }}
                        >
                          {url}
                        </span>
                      </Tooltip>
                      <Tooltip title={copiedUrlId === r.id ? '已复制' : '复制 JDBC URL'}>
                        <Button
                          type="text"
                          size="small"
                          aria-label="复制 JDBC URL"
                          style={{ flexShrink: 0, width: 22, height: 22, padding: 0 }}
                          icon={
                            copiedUrlId === r.id ? (
                              <Check size={12} color="var(--status-green)" />
                            ) : (
                              <Copy size={12} color="var(--text-subtle)" />
                            )
                          }
                          onClick={() => handleCopyJdbcUrl(url, r.id)}
                        />
                      </Tooltip>
                    </div>
                    <div
                      style={{
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-muted)',
                        marginTop: 4,
                        display: 'flex',
                        alignItems: 'center',
                        gap: 6,
                        flexWrap: 'wrap',
                      }}
                    >
                      <span>
                        账号: <span className="mono">{r.username}</span> · Schema:{' '}
                        <span className="mono">{r.defaultSchema || '-'}</span>
                      </span>
                      {sshSummaryMap.has(r.id) && (
                        <StatusPill tone="blue" mono>
                          {sshSummaryMap.get(r.id)}
                        </StatusPill>
                      )}
                    </div>
                  </div>
                ),
              },
              {
                title: '连通状态',
                dataIndex: 'lastTestStatus',
                width: 124,
                render: (st: string | undefined, r: MigDatasource) => {
                  const testTip = r.lastTestTime
                    ? `最近测试：${r.lastTestTime.replace('T', ' ').slice(0, 19)}`
                    : '尚未执行连通性测试';
                  const pill =
                    st === 'SUCCESS' ? (
                      <StatusPill tone="green" dot>
                        已连通
                      </StatusPill>
                    ) : st === 'FAILED' ? (
                      <StatusPill tone="red" dot>
                        连接失败
                      </StatusPill>
                    ) : (
                      <StatusPill tone="neutral" dot>
                        未测试
                      </StatusPill>
                    );
                  const pool = poolByDsId[r.id];
                  const poolTip = pool?.initialized
                    ? `连接池已激活：活跃 ${pool.activeConnections} · 空闲 ${pool.idleConnections} · 已建 ${pool.totalConnections}/${pool.maxPoolSize}${
                        pool.threadsAwaitingConnection > 0 ? ` · 排队 ${pool.threadsAwaitingConnection}` : ''
                      }（点击打开实时监控）`
                    : '连接池待机（懒加载，查询或迁移时自动建立；点击查看全局连接池）';
                  const poolTone =
                    pool?.initialized
                      ? pool.threadsAwaitingConnection > 0
                        ? 'red'
                        : pool.activeConnections > 0
                          ? 'blue'
                          : 'neutral'
                      : 'neutral';
                  return (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 4, alignItems: 'flex-start' }}>
                      <Tooltip title={testTip}>{pill}</Tooltip>
                      {pool && (
                        <Tooltip title={poolTip}>
                          <span
                            role="button"
                            tabIndex={0}
                            style={{ cursor: 'pointer', display: 'inline-flex' }}
                            onClick={() => window.dispatchEvent(new CustomEvent('db-migrator:open-pool-drawer'))}
                            onKeyDown={(e) => {
                              if (e.key === 'Enter' || e.key === ' ') {
                                e.preventDefault();
                                window.dispatchEvent(new CustomEvent('db-migrator:open-pool-drawer'));
                              }
                            }}
                          >
                            <StatusPill tone={poolTone} mono style={{ fontSize: 'calc(var(--fs-xs) - 1px)' }}>
                              {pool.initialized
                                ? pool.threadsAwaitingConnection > 0
                                  ? `排队 ${pool.threadsAwaitingConnection} · ${pool.activeConnections}/${pool.maxPoolSize}`
                                  : `池 ${pool.activeConnections}活/${pool.idleConnections}闲`
                                : '池待机'}
                            </StatusPill>
                          </span>
                        </Tooltip>
                      )}
                    </div>
                  );
                },
              },
              {
                title: '操作',
                width: 276,
                fixed: 'right',
                align: 'right',
                render: (_: unknown, r: MigDatasource) => (
                  <Space size={4}>
                    <Tooltip title="测试连通性">
                      <Button
                        size="small"
                        aria-label="测试连通性"
                        loading={testingRowId === r.id}
                        icon={<PlugZap size={13} strokeWidth={1.8} />}
                        onClick={() => handleTestRow(r)}
                      >
                        测试
                      </Button>
                    </Tooltip>
                    <Button
                      size="small"
                      icon={<Eye size={13} strokeWidth={1.8} />}
                      onClick={() => openMetadataExplorer(r)}
                    >
                      表结构
                    </Button>
                    <Tooltip title="清空该库全部元数据缓存（Schema / 表清单 / 字段结构 / 索引 / 序列 / 血缘与体检），后续查询实时读取最新库表">
                      <Button
                        size="small"
                        aria-label="清空该库元数据缓存"
                        loading={refreshingCacheRowId === r.id}
                        icon={<RotateCcw size={13} strokeWidth={1.8} />}
                        onClick={() => void handleRefreshRowCache(r)}
                      />
                    </Tooltip>
                    <Tooltip title="编辑数据库连接">
                      <Button
                        size="small"
                        aria-label="编辑数据库连接"
                        icon={<Pencil size={13} strokeWidth={1.8} />}
                        onClick={() => openEdit(r)}
                      />
                    </Tooltip>
                    <Popconfirm
                      title={`确认删除数据库连接「${r.name}」？`}
                      description="如该连接已被迁移批次引用，将阻止删除；否则立即移除该连接配置。"
                      okText="确认删除"
                      cancelText="取消"
                      okButtonProps={{ danger: true }}
                      onConfirm={async () => {
                        try {
                          await api.deleteDatasource(r.id);
                          message.success(`已删除数据库连接「${r.name}」`);
                          reloadDatasourcesOnly();
                          window.dispatchEvent(new CustomEvent('db-migrator:pools-changed'));
                        } catch (e: unknown) {
                          message.error(e instanceof Error ? e.message : '删除失败');
                        }
                      }}
                    >
                      <Tooltip title="删除数据库连接">
                        <Button
                          size="small"
                          danger
                          aria-label="删除数据库连接"
                          icon={<Trash2 size={13} strokeWidth={1.8} />}
                        />
                      </Tooltip>
                    </Popconfirm>
                  </Space>
                ),
              },
            ]}
          />
        </Card>
      )}

      <Modal
        title={editing ? '编辑数据库连接' : '新增数据库连接'}
        open={modalOpen}
        centered
        maskClosable={false}
        destroyOnHidden
        onCancel={() => {
          setModalOpen(false);
          setModalTestResult(null);
        }}
        width="min(760px, 94vw)"
        styles={{
          body: {
            maxHeight: 'calc(100vh - 200px)',
            overflowY: 'auto',
            paddingRight: 4,
          },
        }}
        footer={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', width: '100%' }}>
            <Button
              key="test"
              icon={<PlugZap size={14} strokeWidth={1.8} />}
              loading={testing}
              onClick={handleTest}
            >
              一键测试连通性
            </Button>
            <Space size={8}>
              <Button
                key="cancel"
                onClick={() => {
                  setModalOpen(false);
                  setModalTestResult(null);
                }}
              >
                取消
              </Button>
              <Button key="save" type="primary" loading={saving} onClick={handleSave}>
                保存
              </Button>
            </Space>
          </div>
        }
      >
        {modalTestResult && (
          <div
            className={`ds-test-result-bar ${modalTestResult.success ? 'is-success' : 'is-error'}`}
            role="status"
          >
            <div style={{ display: 'flex', alignItems: 'flex-start', gap: 8, minWidth: 0, flex: 1 }}>
              {modalTestResult.success ? (
                <CheckCircle2 size={15} strokeWidth={2} style={{ flexShrink: 0, marginTop: 2 }} />
              ) : (
                <AlertCircle size={15} strokeWidth={2} style={{ flexShrink: 0, marginTop: 2 }} />
              )}
              <div style={{ minWidth: 0, flex: 1 }}>
                <div style={{ fontWeight: 600 }}>
                  {modalTestResult.summary}
                  <span className="mono" style={{ fontWeight: 400, opacity: 0.8, marginLeft: 8 }}>
                    {modalTestResult.testedAt}
                  </span>
                </div>
                {modalTestResult.detail && (
                  <div
                    className="mono"
                    style={{
                      marginTop: 4,
                      whiteSpace: 'pre-wrap',
                      wordBreak: 'break-word',
                      userSelect: 'text',
                    }}
                  >
                    {modalTestResult.detail}
                  </div>
                )}
              </div>
            </div>
            <Space size={4} style={{ flexShrink: 0 }}>
              {!modalTestResult.success && modalTestResult.detail && (
                <Button
                  size="small"
                  icon={copiedTestErr ? <Check size={12} /> : <Copy size={12} />}
                  onClick={async () => {
                    const ok = await copyTextToClipboard(modalTestResult.detail || '');
                    if (ok) {
                      setCopiedTestErr(true);
                      message.success('已复制错误信息');
                      window.setTimeout(() => setCopiedTestErr(false), 1800);
                    }
                  }}
                >
                  {copiedTestErr ? '已复制' : '复制错误'}
                </Button>
              )}
              <Button
                size="small"
                type="text"
                aria-label="关闭测试结果提示"
                icon={<X size={13} />}
                onClick={() => setModalTestResult(null)}
              />
            </Space>
          </div>
        )}
        <Form form={form} layout="vertical" onValuesChange={handleFormValuesChange}>
          <div className="form-section-group">
            <div className="form-section-title">基础标识与用途</div>
            <Row gutter={16}>
              <Col span={10}>
                <Form.Item
                  name="name"
                  label="连接名称"
                  rules={[{ required: true, whitespace: true, message: '请输入连接名称' }]}
                >
                  <Input placeholder="如：生产老库 Oracle / 测试目标达梦8" />
                </Form.Item>
              </Col>
              <Col span={6}>
                <Form.Item name="role" label="用途" rules={[{ required: true }]}>
                  <Select
                    options={[
                      { value: 'SOURCE', label: '来源库（老库）' },
                      { value: 'TARGET', label: '目标库（新库）' },
                      { value: 'BOTH', label: '通用库' },
                    ]}
                  />
                </Form.Item>
              </Col>
              <Col span={8}>
                <Form.Item name="dbType" label="数据库类型" rules={[{ required: true }]}>
                  <Select
                    options={(drivers?.dialects || []).map((d) => ({
                      value: d.dbType,
                      label: `${d.dbType} · ${d.displayName}`,
                    }))}
                  />
                </Form.Item>
              </Col>
            </Row>
            <Form.Item name="remark" label="备注" style={{ marginBottom: 0 }}>
              <Input placeholder="可选备注说明" />
            </Form.Item>
          </div>

          <div className="form-section-group">
            <div className="form-section-title">网络地址与 JDBC 参数</div>
            <Row gutter={16}>
              <Col span={9}>
                <Form.Item name="host" label="主机 IP / 域名">
                  <Input className="mono" placeholder="127.0.0.1" />
                </Form.Item>
              </Col>
              <Col span={4}>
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
              <Col span={6}>
                <Form.Item name="databaseName" label="库名 / Service">
                  <Input className="mono" placeholder="orcl / postgres" />
                </Form.Item>
              </Col>
              <Col span={5}>
                <Form.Item name="defaultSchema" label="默认 Schema">
                  <Input className="mono" placeholder="如 LEGACY" />
                </Form.Item>
              </Col>
            </Row>

            <Form.Item
              name="jdbcUrl"
              label="JDBC URL"
              tooltip="与上方连接参数双向实时同步：修改数据库类型/主机/端口/库名/Schema 会自动更新 URL（保留自定义扩展参数）；直接编辑或粘贴 URL 也会自动识别并反填上方参数"
              rules={[{ required: true, whitespace: true, message: '请输入 JDBC URL' }]}
            >
              <Input className="mono" placeholder="jdbc:oracle:thin:@//host:1521/orcl" />
            </Form.Item>

            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="driverClass"
                  label="JDBC 驱动类名"
                  tooltip="可选，默认按所选方言自动匹配"
                  style={{ marginBottom: 0 }}
                >
                  <Input className="mono" placeholder="oracle.jdbc.OracleDriver（可选）" />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="driverJar"
                  label="外置驱动 JAR"
                  tooltip="放在 ./drivers/ 目录下的外置驱动文件名，内置驱动留空"
                  style={{ marginBottom: 0 }}
                >
                  <Select
                    allowClear
                    placeholder="内置驱动留空"
                    options={(drivers?.externalDrivers || []).map((e) => ({
                      value: e.jarName,
                      label: `${e.jarName} (${e.driverClasses.join(', ')})`,
                    }))}
                  />
                </Form.Item>
              </Col>
            </Row>
          </div>

          <div className="form-section-group">
            <div className="form-section-title">数据库认证凭据</div>
            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="username"
                  label="用户名"
                  rules={[{ required: true, whitespace: true, message: '请输入用户名' }]}
                  style={{ marginBottom: 0 }}
                >
                  <Input className="mono" placeholder="数据库登录账号" />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="password"
                  label="密码"
                  tooltip="密码将通过 AES-256-GCM 加密后持久化存储"
                  style={{ marginBottom: 0 }}
                >
                  <Input.Password
                    placeholder={editing ? '留 ****** 或留空表示不修改原密码' : '请输入数据库登录密码'}
                  />
                </Form.Item>
              </Col>
            </Row>
          </div>

          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                gap: 12,
                marginBottom: sshEnabled ? 12 : 0,
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap', minWidth: 0 }}>
                <div className="form-section-title" style={{ marginBottom: 0 }}>
                  SSH 跳板机隧道（可选）
                </div>
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
                  适用于云端/跳板机隔离数据库，自动建立本地加密转发端口
                </span>
              </div>
              <Form.Item name="sshEnabled" valuePropName="checked" style={{ marginBottom: 0, flexShrink: 0 }}>
                <Switch size="small" />
              </Form.Item>
            </div>

            {sshEnabled && (
              <>
                <Row gutter={16}>
                  <Col span={10}>
                    <Form.Item
                      name="sshHost"
                      label="SSH 主机"
                      rules={[{ required: true, whitespace: true, message: '请输入 SSH 主机' }]}
                    >
                      <Input className="mono" placeholder="如 10.0.0.10" />
                    </Form.Item>
                  </Col>
                  <Col span={6}>
                    <Form.Item name="sshPort" label="SSH 端口">
                      <InputNumber className="mono" min={1} max={65535} precision={0} style={{ width: '100%' }} />
                    </Form.Item>
                  </Col>
                  <Col span={8}>
                    <Form.Item
                      name="sshUsername"
                      label="SSH 账号"
                      rules={[{ required: true, whitespace: true, message: '请输入 SSH 账号' }]}
                    >
                      <Input className="mono" placeholder="root" />
                    </Form.Item>
                  </Col>
                </Row>
                <Row gutter={16}>
                  <Col span={8}>
                    <Form.Item name="sshAuthType" label="认证方式">
                      <Select
                        options={[
                          { value: 'PRIVATE_KEY', label: '私钥文件 (.pem)' },
                          { value: 'PASSWORD', label: 'SSH 密码' },
                        ]}
                      />
                    </Form.Item>
                  </Col>
                  {sshAuthType === 'PASSWORD' ? (
                    <Col span={16}>
                      <Form.Item name="sshPassword" label="SSH 密码">
                        <Input.Password
                          placeholder={editing ? '留 ****** 或留空表示不修改原 SSH 密码' : '请输入 SSH 登录密码'}
                        />
                      </Form.Item>
                    </Col>
                  ) : (
                    <>
                      <Col span={9}>
                        <Form.Item
                          name="sshPrivateKeyPath"
                          label="私钥文件路径"
                          rules={[{ required: true, whitespace: true, message: '请输入私钥文件路径' }]}
                        >
                          <Input className="mono" placeholder="如 /path/to/id_rsa.pem" />
                        </Form.Item>
                      </Col>
                      <Col span={7}>
                        <Form.Item
                          name="sshPassphrase"
                          label="私钥口令"
                          tooltip="私钥加密口令（Passphrase），无口令可留空；将经 AES-256-GCM 加密存储"
                        >
                          <Input.Password
                            placeholder={editing ? '留 ****** 不修改 / 无口令留空' : '可选，无口令留空'}
                          />
                        </Form.Item>
                      </Col>
                    </>
                  )}
                </Row>
                <Row gutter={16}>
                  <Col span={12}>
                    <Form.Item name="sshRemoteHost" label="远端数据库内网地址" style={{ marginBottom: 0 }}>
                      <Input className="mono" placeholder="127.0.0.1" />
                    </Form.Item>
                  </Col>
                  <Col span={12}>
                    <Form.Item name="sshRemotePort" label="远端数据库端口" style={{ marginBottom: 0 }}>
                      <InputNumber className="mono" min={1} max={65535} precision={0} style={{ width: '100%' }} />
                    </Form.Item>
                  </Col>
                </Row>
              </>
            )}
          </div>
        </Form>
      </Modal>

      <Drawer
        title={
          metaDrawerDs
            ? `表结构浏览器 · ${metaDrawerDs.name} (${formatDbTypeLabel(metaDrawerDs.dbType)})`
            : '表结构浏览器'
        }
        open={!!metaDrawerDs}
        destroyOnHidden
        onClose={() => {
          inspectReqSeqRef.current += 1;
          setMetaDrawerDs(null);
          setColumnKeyword('');
          setInspectLoading(false);
        }}
        width="min(1440px, 92vw)"
        styles={{
          body: {
            display: 'flex',
            flexDirection: 'column',
            height: '100%',
            overflow: 'hidden',
            padding: '14px 18px',
          },
        }}
      >
        <div
          className="editor-sub-panel"
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            flexWrap: 'wrap',
            gap: 10,
            marginBottom: 12,
            padding: '9px 14px',
            background: 'var(--bg-group, #f7f8fb)',
            border: '1px solid var(--border-default)',
            borderRadius: 10,
            flexShrink: 0,
          }}
        >
          <Space size={10} wrap>
            <span style={{ fontSize: 'var(--fs-sm)', fontWeight: 600 }}>Schema</span>
            <Select
              size="small"
              showSearch
              style={{ width: 220 }}
              value={selectedSchema}
              onChange={handleSchemaSelect}
              onOpenChange={(open) => {
                if (open && metaDrawerDs && schemas.length === 0) {
                  api
                    .listSchemas(metaDrawerDs.id)
                    .then((scList) => {
                      const { options } = resolvePreferredSchema(selectedSchema || metaDrawerDs.defaultSchema, scList);
                      setSchemas(options);
                    })
                    .catch(() => {});
                }
              }}
              options={schemas.map((s) => ({ value: s, label: s }))}
            />
            <Button
              size="small"
              icon={<RefreshCw size={13} strokeWidth={1.8} />}
              loading={tableLoading}
              onClick={handleRefreshMetadataDrawer}
            >
              刷新表结构
            </Button>
            <StatusPill tone="neutral" mono>
              {tableKeyword.trim()
                ? `匹配 ${filteredTables.length.toLocaleString()} / ${tables.length.toLocaleString()} 张表`
                : `共 ${tables.length.toLocaleString()} 张表`}
            </StatusPill>
          </Space>
          <Input
            allowClear
            size="small"
            style={{ width: 260 }}
            prefix={<Search size={13} color="var(--text-subtle)" />}
            placeholder="快速筛选表名或表注释..."
            value={tableKeyword}
            onChange={(e) => {
              setTableKeyword(e.target.value);
              setMetaTablePage(1);
            }}
          />
        </div>

        <div className="ds-meta-split">
          <div className="ds-meta-left">
            <Table
              size="small"
              rowKey="tableName"
              loading={tableLoading}
              scroll={{ y: 'calc(100vh - 285px)' }}
              dataSource={filteredTables}
              pagination={{
                current: metaTablePage,
                pageSize: metaTablePageSize,
                showSizeChanger: true,
                pageSizeOptions: ['20', '50', '100', '200'],
                size: 'small',
                onChange: (p, ps) => {
                  setMetaTablePage(p);
                  setMetaTablePageSize(ps);
                },
              }}
              rowClassName={(record) =>
                inspectedTable?.tableName === record.tableName ? 'geist-row-selected' : ''
              }
              onRow={(record) => ({
                onClick: () => handleInspectTable(record.tableName),
                style: { cursor: 'pointer' },
              })}
              columns={[
                {
                  title: '表名 / 注释',
                  dataIndex: 'tableName',
                  render: (v: string, r: TableSummary) => (
                    <div>
                      <div
                        className="mono"
                        style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', wordBreak: 'break-all' }}
                      >
                        {v}
                      </div>
                      {r.comment && (
                        <div
                          style={{
                            fontSize: 'var(--fs-xs)',
                            color: 'var(--text-muted)',
                            marginTop: 2,
                            lineHeight: 1.4,
                          }}
                        >
                          {r.comment}
                        </div>
                      )}
                    </div>
                  ),
                },
                {
                  title: '估算行数',
                  dataIndex: 'estimatedRows',
                  width: 96,
                  align: 'right',
                  sorter: (a, b) => (a.estimatedRows ?? -1) - (b.estimatedRows ?? -1),
                  render: (v?: number) => (
                    <span className="mono">{v != null ? v.toLocaleString() : '-'}</span>
                  ),
                },
              ]}
            />
          </div>

          <div className="ds-meta-right">
            <Spin spinning={inspectLoading} tip="正在读取表结构...">
              {inspectedTable ? (
                <div style={{ display: 'flex', flexDirection: 'column', height: '100%', minHeight: 0 }}>
                  <Descriptions size="small" bordered column={3} style={{ marginBottom: 10, flexShrink: 0 }}>
                    <Descriptions.Item label="表名">
                      <span className="code-inline">
                        {inspectedTable.schema}.{inspectedTable.tableName}
                      </span>
                    </Descriptions.Item>
                    <Descriptions.Item label="主键">
                      <span className="mono">
                        {inspectedTable.primaryKeys.length > 0
                          ? inspectedTable.primaryKeys.join(', ')
                          : '无主键'}
                      </span>
                    </Descriptions.Item>
                    <Descriptions.Item label="字段数">
                      <span className="mono" style={{ fontWeight: 600 }}>
                        {inspectedTable.columns.length} 列
                      </span>
                    </Descriptions.Item>
                    {inspectedTable.comment && (
                      <Descriptions.Item label="表注释" span={3}>
                        <span style={{ color: 'var(--text-primary)' }}>{inspectedTable.comment}</span>
                      </Descriptions.Item>
                    )}
                  </Descriptions>

                  <div className="ds-meta-col-toolbar">
                    <Space size={8}>
                      <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-secondary)' }}>
                        字段明细
                      </span>
                      <StatusPill tone="neutral" mono>
                        {columnKeyword.trim()
                          ? `匹配 ${filteredInspectedColumns.length} / ${inspectedTable.columns.length} 列`
                          : `共 ${inspectedTable.columns.length} 列`}
                      </StatusPill>
                    </Space>
                    <Input
                      allowClear
                      size="small"
                      style={{ width: 240 }}
                      prefix={<Search size={13} color="var(--text-subtle)" />}
                      placeholder="筛选列名 / 注释 / 类型..."
                      value={columnKeyword}
                      onChange={(e) => setColumnKeyword(e.target.value)}
                    />
                  </div>

                  <div style={{ flex: 1, minHeight: 0, overflow: 'hidden' }}>
                    <Table
                      size="small"
                      rowKey="name"
                      pagination={
                        filteredInspectedColumns.length > 50
                          ? {
                              pageSize: 50,
                              showSizeChanger: true,
                              pageSizeOptions: ['30', '50', '100'],
                              size: 'small',
                              showTotal: (t) => `共 ${t.toLocaleString()} 列`,
                            }
                          : false
                      }
                      scroll={{
                        x: 'max-content',
                        y: inspectedTable.comment ? 'calc(100vh - 418px)' : 'calc(100vh - 372px)',
                      }}
                      dataSource={filteredInspectedColumns}
                    columns={[
                      {
                        title: '列名',
                        dataIndex: 'name',
                        width: 220,
                        render: (v: string, c: ColumnMeta) => (
                          <Space size={5} wrap>
                            <span className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-sm)' }}>
                              {v}
                            </span>
                            {c.primaryKey && (
                              <StatusPill tone="amber" mono>
                                PK
                              </StatusPill>
                            )}
                            {c.autoIncrement && (
                              <StatusPill tone="green" mono>
                                自增
                              </StatusPill>
                            )}
                          </Space>
                        ),
                      },
                      {
                        title: '原生类型',
                        dataIndex: 'nativeType',
                        width: 156,
                        render: (_: string, c: ColumnMeta) => (
                          <span className="mono" style={{ fontSize: 'var(--fs-xs)' }}>
                            {formatNativeType(c)}
                          </span>
                        ),
                      },
                      {
                        title: '通用类型',
                        dataIndex: 'canonicalType',
                        width: 124,
                        render: (t: string) => (
                          <StatusPill tone="blue" mono>
                            {t}
                          </StatusPill>
                        ),
                      },
                      {
                        title: '可空',
                        dataIndex: 'nullable',
                        width: 68,
                        align: 'center',
                        render: (n: boolean) =>
                          n ? (
                            <Check size={14} color="var(--text-subtle)" />
                          ) : (
                            <X size={14} color="var(--status-red)" />
                          ),
                      },
                      {
                        title: '默认值',
                        dataIndex: 'defaultValue',
                        width: 128,
                        ellipsis: true,
                        render: (v?: string) =>
                          v ? (
                            <Tooltip title={v} placement="topLeft">
                              <span
                                className="mono"
                                style={{
                                  fontSize: 'var(--fs-xs)',
                                  color: 'var(--text-secondary)',
                                }}
                              >
                                {v}
                              </span>
                            </Tooltip>
                          ) : (
                            <span style={{ color: 'var(--text-subtle)' }}>-</span>
                          ),
                      },
                      {
                        title: '注释',
                        dataIndex: 'comment',
                        width: 200,
                        render: (v?: string) => (
                          <span
                            style={{
                              color: v ? 'var(--text-secondary)' : 'var(--text-subtle)',
                              fontSize: 'var(--fs-xs)',
                              lineHeight: 1.45,
                            }}
                          >
                            {v || '-'}
                          </span>
                        ),
                      },
                    ]}
                  />
                  </div>
                </div>
              ) : (
                <Alert
                  type="info"
                  showIcon
                  message="点击左侧任意数据表，查看完整字段列表、主键、自增属性、数据类型、默认值与注释"
                />
              )}
            </Spin>
          </div>
        </div>
      </Drawer>
    </div>
  );
}
