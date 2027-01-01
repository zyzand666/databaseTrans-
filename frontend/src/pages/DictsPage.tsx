import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Card,
  Col,
  Form,
  Input,
  Modal,
  Popover,
  Row,
  Segmented,
  Space,
  Switch,
  Table,
  Tooltip,
  message,
} from 'antd';
import {
  AlertTriangle,
  ClipboardPaste,
  Download,
  FileJson,
  Pencil,
  Plus,
  RefreshCw,
  Search,
  Trash2,
  Upload as UploadIcon,
} from 'lucide-react';
import { api } from '../api/client';
import type { DictGroupVo, MigDictItem } from '../types/migrator';
import { PageHeader, StatusPill } from '../components/ui/GeistUI';

const MAX_VISIBLE_PILLS = 6;

const LazyDictItemsPopover = React.memo(function LazyDictItemsPopover({
  list,
  hiddenCount,
}: {
  list: MigDictItem[];
  hiddenCount: number;
}) {
  const [open, setOpen] = useState(false);
  return (
    <Popover
      open={open}
      onOpenChange={setOpen}
      trigger="click"
      destroyOnHidden
      title={`全部 ${list.length} 项码值对照`}
      content={
        open ? (
          <div
            style={{
              maxWidth: 460,
              maxHeight: 280,
              overflowY: 'auto',
              display: 'flex',
              flexWrap: 'wrap',
              gap: 6,
              paddingTop: 4,
            }}
          >
            {list.map((it, idx) => (
              <StatusPill key={`${it.sourceVal}-all-${idx}`} tone="neutral" mono>
                {it.sourceVal} → {it.targetVal}
                {it.remark ? ` (${it.remark})` : ''}
              </StatusPill>
            ))}
          </div>
        ) : null
      }
    >
      <button
        type="button"
        aria-label={`展开其余 ${hiddenCount} 项码值`}
        style={{
          background: 'transparent',
          border: 'none',
          padding: 0,
          cursor: 'pointer',
          display: 'inline-flex',
          borderRadius: 999,
        }}
      >
        <StatusPill tone="blue" mono>
          +{hiddenCount} 项
        </StatusPill>
      </button>
    </Popover>
  );
});

export default function DictsPage() {
  const [dicts, setDicts] = useState<DictGroupVo[]>([]);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(10);
  const [keywordInput, setKeywordInput] = useState('');
  const [keyword, setKeyword] = useState('');
  const [scopeFilter, setScopeFilter] = useState<'ALL' | 'GLOBAL' | 'PROJECT'>('ALL');
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [exporting, setExporting] = useState(false);
  const [checkingDeleteId, setCheckingDeleteId] = useState<string | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<DictGroupVo | null>(null);
  const [items, setItems] = useState<MigDictItem[]>([]);
  const [modalItemKeyword, setModalItemKeyword] = useState('');
  const [modalItemPage, setModalItemPage] = useState(1);
  const [modalItemPageSize, setModalItemPageSize] = useState(50);
  const [batchPasteOpen, setBatchPasteOpen] = useState(false);
  const [batchPasteText, setBatchPasteText] = useState('');
  const [importModalOpen, setImportModalOpen] = useState(false);
  const [importFileName, setImportFileName] = useState('');
  const [importBundle, setImportBundle] = useState<unknown | null>(null);
  const [importPreviewCount, setImportPreviewCount] = useState<number | null>(null);
  const [importParseError, setImportParseError] = useState<string | null>(null);
  const [importOverwrite, setImportOverwrite] = useState(false);
  const [importing, setImporting] = useState(false);
  const [isDraggingImport, setIsDraggingImport] = useState(false);
  const importFileInputRef = useRef<HTMLInputElement | null>(null);
  const [form] = Form.useForm();

  const loadDicts = async (
    nextPage = page,
    nextSize = pageSize,
    nextKw = keyword,
    nextScope = scopeFilter
  ) => {
    setLoading(true);
    try {
      const res = await api.pageDicts({
        keyword: nextKw.trim() || undefined,
        scope: nextScope !== 'ALL' ? nextScope : undefined,
        page: nextPage,
        pageSize: nextSize,
      });
      setDicts(res.records);
      setTotal(res.total);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '加载字典失败');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    const t = setTimeout(() => {
      setPage(1);
      setKeyword(keywordInput);
    }, 250);
    return () => clearTimeout(t);
  }, [keywordInput]);

  useEffect(() => {
    loadDicts(page, pageSize, keyword, scopeFilter);
  }, [page, pageSize, keyword, scopeFilter]);

  const indexedItems = useMemo(
    () => items.map((it, idx) => ({ ...it, _idx: idx })),
    [items]
  );

  const filteredIndexedItems = useMemo(() => {
    const q = modalItemKeyword.trim().toLowerCase();
    if (!q) return indexedItems;
    return indexedItems.filter(
      (it) =>
        (it.sourceVal || '').toLowerCase().includes(q) ||
        (it.targetVal || '').toLowerCase().includes(q) ||
        (it.remark || '').toLowerCase().includes(q)
    );
  }, [indexedItems, modalItemKeyword]);

  const { duplicateSourceKeys, missingSourceIndices } = useMemo(() => {
    const counts = new Map<string, number>();
    const missing = new Set<number>();
    items.forEach((it, idx) => {
      const src = (it.sourceVal || '').trim();
      const tgt = (it.targetVal || '').trim();
      const rmk = (it.remark || '').trim();
      if (!src && (tgt !== '' || rmk !== '')) {
        missing.add(idx);
      }
      if (src !== '') {
        counts.set(src, (counts.get(src) || 0) + 1);
      }
    });
    const dupKeys = new Set<string>();
    counts.forEach((c, k) => {
      if (c > 1) dupKeys.add(k);
    });
    return { duplicateSourceKeys: dupKeys, missingSourceIndices: missing };
  }, [items]);

  const openCreate = () => {
    setEditing(null);
    form.resetFields();
    setItems([{ sourceVal: '', targetVal: '', remark: '' }]);
    setModalItemKeyword('');
    setModalItemPage(1);
    setBatchPasteOpen(false);
    setBatchPasteText('');
    setModalOpen(true);
  };

  const openEdit = (d: DictGroupVo) => {
    setEditing(d);
    form.setFieldsValue({ dictName: d.dictName, remark: d.remark });
    setItems(
      d.items.length > 0 ? d.items.map((x) => ({ ...x })) : [{ sourceVal: '', targetVal: '', remark: '' }]
    );
    setModalItemKeyword('');
    setModalItemPage(1);
    setBatchPasteOpen(false);
    setBatchPasteText('');
    setModalOpen(true);
  };

  const appendBlankRow = () => {
    setItems((prev) => {
      const next = [...prev, { sourceVal: '', targetVal: '', remark: '' }];
      if (next.length > 50) {
        setModalItemPage(Math.ceil(next.length / modalItemPageSize));
      }
      return next;
    });
  };

  const appendBlankRowIfLast = (idx: number) => {
    setItems((prev) => {
      if (idx !== prev.length - 1) return prev;
      const next = [...prev, { sourceVal: '', targetVal: '', remark: '' }];
      if (next.length > 50) {
        setModalItemPage(Math.ceil(next.length / modalItemPageSize));
      }
      return next;
    });
  };

  const updateItemField = (
    idx: number,
    field: 'sourceVal' | 'targetVal' | 'remark',
    value: string
  ) => {
    setItems((prev) => prev.map((it, i) => (i === idx ? { ...it, [field]: value } : it)));
  };

  const removeItemAt = (idx: number) => {
    setItems((prev) => prev.filter((_, i) => i !== idx));
  };

  const handleApplyBatchPaste = () => {
    const lines = batchPasteText
      .split(/\r?\n/)
      .map((l) => l.trim())
      .filter(Boolean);
    if (lines.length === 0) {
      message.warning('请输入至少一行码值映射');
      return;
    }
    const parsed: MigDictItem[] = [];
    for (const line of lines) {
      let parts: string[];
      if (line.includes('\t')) {
        parts = line.split('\t');
      } else if (line.includes('=')) {
        parts = line.split('=');
      } else if (line.includes(',')) {
        parts = line.split(',');
      } else {
        parts = [line, ''];
      }
      const sourceVal = (parts[0] || '').trim();
      const targetVal = (parts[1] || '').trim();
      const remark = parts.slice(2).join(' ').trim();
      if (sourceVal || targetVal) {
        parsed.push({ sourceVal, targetVal, remark });
      }
    }
    if (parsed.length === 0) {
      message.warning('未识别到有效的码值行');
      return;
    }
    setItems((prev) => {
      const nonEmptyPrev = prev.filter(
        (it) =>
          (it.sourceVal || '').trim() !== '' ||
          (it.targetVal || '').trim() !== '' ||
          (it.remark || '').trim() !== ''
      );
      return [...nonEmptyPrev, ...parsed];
    });
    setBatchPasteText('');
    setBatchPasteOpen(false);
    message.success(`已追加 ${parsed.length} 条码值对照项`);
  };

  const handleSave = async () => {
    let vals: { dictName: string; remark?: string };
    try {
      vals = await form.validateFields();
    } catch {
      return;
    }

    if (missingSourceIndices.size > 0) {
      message.error('存在已填写目标码值或备注但未填写源库码值的行，请补全或删除该行');
      return;
    }

    if (duplicateSourceKeys.size > 0) {
      message.error(`发现重复的源库码值：${Array.from(duplicateSourceKeys).join('、')}，请去重后再保存`);
      return;
    }

    const cleanedItems = items
      .filter((i) => (i.sourceVal || '').trim() !== '')
      .map((i) => ({
        ...i,
        sourceVal: i.sourceVal.trim(),
        targetVal: (i.targetVal ?? '').trim(),
        remark: (i.remark || '').trim() || undefined,
      }));

    if (cleanedItems.length === 0) {
      message.error('请至少填写一条有效的码值对照项');
      return;
    }

    const payload: DictGroupVo = {
      ...vals,
      dictName: (vals.dictName || '').trim(),
      id: editing?.id,
      dictCode: editing?.dictCode,
      projectId: editing?.projectId ?? null,
      items: cleanedItems,
    };

    setSaving(true);
    try {
      if (editing?.id) {
        await api.updateDict(editing.id, payload);
        message.success('代码字典已更新');
      } else {
        await api.createDict(payload);
        message.success('代码字典已创建');
      }
      setModalOpen(false);
      loadDicts(page, pageSize, keyword, scopeFilter);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '保存代码字典失败');
    } finally {
      setSaving(false);
    }
  };

  const handleDelete = async (r: DictGroupVo) => {
    if (!r.id) return;
    try {
      await api.deleteDict(r.id);
      message.success(`已删除代码字典「${r.dictName}」`);
      if (dicts.length <= 1 && page > 1) {
        setPage(page - 1);
      } else {
        loadDicts(page, pageSize, keyword, scopeFilter);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '删除代码字典失败');
    }
  };

  const handleRequestDelete = async (r: DictGroupVo) => {
    if (!r.id) return;
    setCheckingDeleteId(r.id);
    let refInfo: {
      dictCode: string;
      count: number;
      jobs: Array<{
        jobId: string;
        projectId: string;
        projectName?: string;
        jobCode: string;
        jobName: string;
      }>;
    } | null = null;
    try {
      refInfo = await api.getDictReferences(r.id);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '检查字典引用关系失败');
      return;
    } finally {
      setCheckingDeleteId(null);
    }

    const refCount = refInfo?.count ?? 0;
    const refJobs = refInfo?.jobs ?? [];
    const codeLabel = refInfo?.dictCode || r.dictCode || '';

    Modal.confirm({
      title: `确定删除代码字典「${r.dictName}」？`,
      width: 560,
      okText: refCount > 0 ? '仍要强制删除' : '确认删除',
      cancelText: '取消',
      okButtonProps: { danger: true },
      content: (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10, marginTop: 8 }}>
          {refCount > 0 ? (
            <>
              <Alert
                type="warning"
                showIcon
                icon={<AlertTriangle size={15} strokeWidth={2} style={{ marginTop: 2 }} />}
                message={`当前有 ${refCount} 个映射任务正在引用此字典${codeLabel ? ` (${codeLabel})` : ''}`}
                description="删除后，以下任务在执行字典翻译时将找不到对应码表，可能导致翻译失败或写入空值。"
              />
              <div
                className="readonly-field-box"
                style={{
                  maxHeight: 220,
                  overflowY: 'auto',
                  padding: '6px 10px',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 6,
                }}
              >
                {refJobs.map((j) => (
                  <div
                    key={j.jobId}
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      gap: 8,
                      fontSize: 'var(--fs-xs)',
                      padding: '4px 0',
                      borderBottom: '1px solid var(--border-muted)',
                    }}
                  >
                    <div style={{ minWidth: 0 }}>
                      <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                        {j.jobName}
                      </span>
                      {j.projectName && (
                        <span style={{ color: 'var(--text-muted)', marginLeft: 6 }}>
                          ({j.projectName})
                        </span>
                      )}
                    </div>
                    <span className="code-inline" style={{ flexShrink: 0 }}>
                      {j.jobCode}
                    </span>
                  </div>
                ))}
              </div>
            </>
          ) : (
            <div style={{ fontSize: 'var(--fs-sm)', color: 'var(--text-secondary)', lineHeight: 1.6 }}>
              经检查，当前没有任何映射任务引用字典
              {codeLabel ? (
                <>
                  {' '}
                  <span className="code-inline">{codeLabel}</span>
                </>
              ) : null}
              ，可安全删除。
            </div>
          )}
        </div>
      ),
      onOk: () => handleDelete(r),
    });
  };

  const handleExportDicts = async () => {
    setExporting(true);
    try {
      const bundle = await api.exportDicts();
      const blob = new Blob([JSON.stringify(bundle, null, 2)], {
        type: 'application/json;charset=utf-8',
      });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `db_migrator_dicts_${new Date().toISOString().slice(0, 10)}.json`;
      a.click();
      URL.revokeObjectURL(url);
      message.success('代码字典 JSON 已导出');
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导出代码字典失败');
    } finally {
      setExporting(false);
    }
  };

  const resetImportModal = () => {
    setImportFileName('');
    setImportBundle(null);
    setImportPreviewCount(null);
    setImportParseError(null);
    setImportOverwrite(false);
    setIsDraggingImport(false);
  };

  const handleImportFileSelected = async (file: File) => {
    setImportParseError(null);
    setImportFileName(file.name);
    try {
      const text = await file.text();
      const parsed = JSON.parse(text);
      let count: number | null = null;
      if (Array.isArray(parsed)) {
        count = parsed.length;
      } else if (parsed && typeof parsed === 'object') {
        const obj = parsed as Record<string, unknown>;
        if (Array.isArray(obj.dicts)) count = obj.dicts.length;
        else if (Array.isArray(obj.groups)) count = obj.groups.length;
        else if (Array.isArray(obj.items)) count = obj.items.length;
      }
      setImportBundle(parsed);
      setImportPreviewCount(count);
    } catch (e: unknown) {
      setImportBundle(null);
      setImportPreviewCount(null);
      setImportParseError(e instanceof Error ? e.message : 'JSON 解析失败，请检查文件格式');
    }
  };

  const handleConfirmImportDicts = async () => {
    if (!importBundle) return;
    setImporting(true);
    try {
      const res = await api.importDicts(importBundle, importOverwrite);
      message.success(
        `字典导入完成：新增 ${res.imported} 组，更新 ${res.updated} 组，跳过 ${res.skipped} 组`
      );
      setImportModalOpen(false);
      resetImportModal();
      loadDicts(1, pageSize, keyword, scopeFilter);
      setPage(1);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '导入代码字典失败');
    } finally {
      setImporting(false);
    }
  };

  return (
    <div>
      <PageHeader
        title="代码字典映射"
        subtitle={
          <>
            配置老系统与新系统的状态码/枚举值对照关系（例如把老库 <span className="code-inline">1</span> 自动转成新库 <span className="code-inline">ACTIVE</span>），在字段映射中选择「字典翻译」即可直接引用
          </>
        }
        extra={
          <>
            <Button
              icon={<Download size={14} strokeWidth={1.8} />}
              loading={exporting}
              onClick={() => void handleExportDicts()}
            >
              导出 JSON
            </Button>
            <Button
              icon={<UploadIcon size={14} strokeWidth={1.8} />}
              onClick={() => {
                resetImportModal();
                setImportModalOpen(true);
              }}
            >
              导入 JSON
            </Button>
            <Button
              icon={<RefreshCw size={14} strokeWidth={1.8} />}
              onClick={() => loadDicts(page, pageSize, keyword, scopeFilter)}
            >
              刷新
            </Button>
            <Button
              type="primary"
              icon={<Plus size={14} strokeWidth={2} />}
              onClick={openCreate}
            >
              新增代码字典
            </Button>
          </>
        }
      />

      <Card
        styles={{ body: { padding: 0 } }}
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <span>全部代码字典</span>
            <StatusPill tone="neutral" mono>
              {total.toLocaleString()}
            </StatusPill>
          </div>
        }
        extra={
          <Space size={8} wrap>
            <Segmented
              size="small"
              value={scopeFilter}
              onChange={(v) => {
                setPage(1);
                setScopeFilter(v as 'ALL' | 'GLOBAL' | 'PROJECT');
              }}
              options={[
                { value: 'ALL', label: '全部' },
                { value: 'GLOBAL', label: '全局共享' },
                { value: 'PROJECT', label: '项目私有' },
              ]}
            />
            <Input
              allowClear
              size="small"
              style={{ width: 240 }}
              prefix={<Search size={13} color="var(--text-subtle)" />}
              placeholder="搜索字典名称、编码或说明..."
              value={keywordInput}
              onChange={(e) => setKeywordInput(e.target.value)}
              onPressEnter={() => {
                setPage(1);
                setKeyword(keywordInput);
              }}
            />
          </Space>
        }
      >
        <Table
          size="small"
          rowKey="id"
          loading={loading}
          scroll={{ x: 960 }}
          dataSource={dicts}
          pagination={{
            current: page,
            pageSize,
            total,
            showSizeChanger: true,
            pageSizeOptions: ['10', '20', '50'],
            showTotal: (t) => `共 ${t.toLocaleString()} 组字典`,
            onChange: (p, ps) => {
              setPage(p);
              setPageSize(ps);
            },
          }}
          columns={[
            {
              title: '字典名称',
              dataIndex: 'dictName',
              width: 220,
              render: (v: string, r: DictGroupVo) => (
                <div style={{ minWidth: 0 }}>
                  <div style={{ fontWeight: 600, color: 'var(--text-primary)', wordBreak: 'break-word' }}>
                    {v}
                  </div>
                  {r.dictCode && (
                    <div
                      className="mono"
                      style={{
                        marginTop: 2,
                        fontSize: 'var(--fs-xs)',
                        color: 'var(--text-subtle)',
                      }}
                    >
                      {r.dictCode}
                    </div>
                  )}
                </div>
              ),
            },
            {
              title: '作用域',
              dataIndex: 'projectId',
              width: 112,
              render: (projectId?: string | null) => (
                <StatusPill tone={projectId ? 'violet' : 'green'}>
                  {projectId ? '项目私有' : '全局共享'}
                </StatusPill>
              ),
            },
            {
              title: '码值映射明细',
              dataIndex: 'items',
              render: (list: MigDictItem[]) => {
                if (!list || list.length === 0) {
                  return <span style={{ color: 'var(--text-subtle)' }}>-</span>;
                }
                const visible = list.slice(0, MAX_VISIBLE_PILLS);
                const hiddenCount = list.length - visible.length;
                return (
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, alignItems: 'center' }}>
                    {visible.map((it, idx) => (
                      <StatusPill key={`${it.sourceVal}-${idx}`} tone="neutral" mono>
                        {it.sourceVal} → {it.targetVal}
                        {it.remark ? ` (${it.remark})` : ''}
                      </StatusPill>
                    ))}
                    {hiddenCount > 0 && <LazyDictItemsPopover list={list} hiddenCount={hiddenCount} />}
                  </div>
                );
              },
            },
            {
              title: '说明',
              dataIndex: 'remark',
              width: 190,
              ellipsis: true,
              render: (v?: string) => (
                <Tooltip title={v || undefined} placement="topLeft">
                  <span style={{ color: 'var(--text-muted)' }}>{v || '-'}</span>
                </Tooltip>
              ),
            },
            {
              title: '操作',
              width: 156,
              fixed: 'right',
              align: 'right',
              render: (_: unknown, r: DictGroupVo) => (
                <Space size={6}>
                  <Button
                    size="small"
                    icon={<Pencil size={13} strokeWidth={1.8} />}
                    onClick={() => openEdit(r)}
                  >
                    编辑
                  </Button>
                  <Tooltip title="检查引用并删除字典">
                    <Button
                      size="small"
                      danger
                      loading={Boolean(r.id && checkingDeleteId === r.id)}
                      aria-label="删除字典"
                      icon={<Trash2 size={13} strokeWidth={1.8} />}
                      onClick={() => void handleRequestDelete(r)}
                    />
                  </Tooltip>
                </Space>
              ),
            },
          ]}
        />
      </Card>

      <Modal
        title={editing ? '编辑代码字典' : '新增代码字典'}
        open={modalOpen}
        centered
        maskClosable={false}
        destroyOnHidden
        onCancel={() => setModalOpen(false)}
        onOk={handleSave}
        confirmLoading={saving}
        width="min(720px, 94vw)"
        styles={{
          body: {
            maxHeight: 'calc(100vh - 200px)',
            overflowY: 'auto',
            paddingRight: 4,
          },
        }}
      >
        <Form form={form} layout="vertical">
          <div className="form-section-group">
            <div className="form-section-title">字典基本信息</div>
            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="dictName"
                  label="字典名称"
                  rules={[{ required: true, whitespace: true, message: '请输入字典名称' }]}
                  style={{ marginBottom: 0 }}
                >
                  <Input placeholder="如 客户状态映射(老->新)" />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item name="remark" label="备注说明" style={{ marginBottom: 0 }}>
                  <Input placeholder="可选备注说明" />
                </Form.Item>
              </Col>
            </Row>
          </div>
        </Form>

        <div className="form-section-group" style={{ marginBottom: 0 }}>
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              alignItems: 'center',
              marginBottom: 10,
              gap: 8,
            }}
          >
            <Space size={8}>
              <div className="form-section-title" style={{ marginBottom: 0 }}>
                码值对照项
              </div>
              <StatusPill tone="neutral" mono>
                {items.filter((i) => (i.sourceVal || '').trim() !== '').length} 项有效
              </StatusPill>
            </Space>
            <Space size={6} wrap>
              {items.length > 10 && (
                <Input
                  size="small"
                  allowClear
                  style={{ width: 176 }}
                  prefix={<Search size={12} color="var(--text-subtle)" />}
                  placeholder="搜索源值 / 目标值 / 备注..."
                  value={modalItemKeyword}
                  onChange={(e) => {
                    setModalItemKeyword(e.target.value);
                    setModalItemPage(1);
                  }}
                />
              )}
              <Button
                size="small"
                icon={<ClipboardPaste size={13} strokeWidth={1.8} />}
                onClick={() => setBatchPasteOpen((v) => !v)}
              >
                {batchPasteOpen ? '收起批量粘贴' : '批量粘贴'}
              </Button>
              <Button
                size="small"
                icon={<Plus size={13} strokeWidth={2} />}
                onClick={appendBlankRow}
              >
                添加一行
              </Button>
            </Space>
          </div>

          {batchPasteOpen && (
            <div
              style={{
                padding: '10px 12px',
                marginBottom: 10,
                borderRadius: 8,
                border: '1px solid var(--border-default)',
                background: 'var(--bg-surface)',
              }}
            >
              <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginBottom: 6 }}>
                每行一条，支持 <span className="code-inline">旧值=新值</span>、<span className="code-inline">旧值,新值</span> 或 Tab 分隔（可选第三列为备注）：
              </div>
              <Input.TextArea
                className="mono"
                rows={4}
                value={batchPasteText}
                onChange={(e) => setBatchPasteText(e.target.value)}
                placeholder={'1=ACTIVE=正常\n2=FROZEN=冻结\n0=CLOSED=注销'}
              />
              <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 6, marginTop: 8 }}>
                <Button size="small" onClick={() => setBatchPasteOpen(false)}>
                  取消
                </Button>
                <Button size="small" type="primary" onClick={handleApplyBatchPaste}>
                  解析并追加
                </Button>
              </div>
            </div>
          )}

          {(duplicateSourceKeys.size > 0 || missingSourceIndices.size > 0) && (
            <Alert
              type="error"
              showIcon
              style={{ marginBottom: 10 }}
              message={
                duplicateSourceKeys.size > 0
                  ? `存在重复的源库码值：${Array.from(duplicateSourceKeys).join('、')}，请修改或删除重复行。`
                  : '存在已填写目标码值或备注但未填写源库码值的行，请补全源库码值或删除该行。'
              }
            />
          )}

          <Table
            size="small"
            pagination={
              filteredIndexedItems.length > 50
                ? {
                    current: modalItemPage,
                    pageSize: modalItemPageSize,
                    showSizeChanger: true,
                    pageSizeOptions: ['20', '50', '100'],
                    size: 'small',
                    showTotal: (t) => `共 ${t.toLocaleString()} 项`,
                    onChange: (p, ps) => {
                      setModalItemPage(p);
                      setModalItemPageSize(ps);
                    },
                  }
                : false
            }
            scroll={{ y: batchPasteOpen ? 220 : 300 }}
            dataSource={filteredIndexedItems}
            rowKey="_idx"
            onRow={(record) => {
              const trimmedSrc = (record.sourceVal || '').trim();
              const hasError =
                missingSourceIndices.has(record._idx) ||
                (trimmedSrc !== '' && duplicateSourceKeys.has(trimmedSrc));
              return {
                style: hasError ? { background: 'var(--status-red-soft)' } : undefined,
              };
            }}
            columns={[
              {
                title: '源库码值',
                render: (_: unknown, r) => {
                  const trimmedSrc = (r.sourceVal || '').trim();
                  const isDup = trimmedSrc !== '' && duplicateSourceKeys.has(trimmedSrc);
                  const isMissing = missingSourceIndices.has(r._idx);
                  return (
                    <Input
                      size="small"
                      className="mono"
                      status={isDup || isMissing ? 'error' : undefined}
                      value={r.sourceVal}
                      placeholder="老值（必填）"
                      onChange={(e) => updateItemField(r._idx, 'sourceVal', e.target.value)}
                    />
                  );
                },
              },
              {
                title: '目标库码值',
                render: (_: unknown, r) => (
                  <Input
                    size="small"
                    className="mono"
                    value={r.targetVal}
                    placeholder="新值"
                    onChange={(e) => updateItemField(r._idx, 'targetVal', e.target.value)}
                    onPressEnter={() => appendBlankRowIfLast(r._idx)}
                  />
                ),
              },
              {
                title: '含义备注',
                render: (_: unknown, r) => (
                  <Input
                    size="small"
                    value={r.remark}
                    placeholder="可选（末行回车新增）"
                    onChange={(e) => updateItemField(r._idx, 'remark', e.target.value)}
                    onPressEnter={() => appendBlankRowIfLast(r._idx)}
                  />
                ),
              },
              {
                title: '',
                width: 52,
                align: 'center',
                render: (_: unknown, r) => (
                  <Tooltip title="移除该行">
                    <Button
                      size="small"
                      danger
                      type="text"
                      aria-label="移除该行"
                      icon={<Trash2 size={13} strokeWidth={1.8} />}
                      onClick={() => removeItemAt(r._idx)}
                    />
                  </Tooltip>
                ),
              },
            ]}
          />
        </div>
      </Modal>

      <Modal
        title={
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <UploadIcon size={16} strokeWidth={1.9} />
            <span>导入代码字典 JSON</span>
          </div>
        }
        open={importModalOpen}
        centered
        maskClosable={false}
        destroyOnHidden
        width={540}
        onCancel={() => {
          if (importing) return;
          setImportModalOpen(false);
          resetImportModal();
        }}
        footer={
          <Space size={8}>
            <Button
              disabled={importing}
              onClick={() => {
                setImportModalOpen(false);
                resetImportModal();
              }}
            >
              取消
            </Button>
            <Button
              type="primary"
              icon={<UploadIcon size={13} strokeWidth={2} />}
              loading={importing}
              disabled={!importBundle}
              onClick={() => void handleConfirmImportDicts()}
            >
              确认导入
            </Button>
          </Space>
        }
      >
        <input
          ref={importFileInputRef}
          type="file"
          accept=".json,application/json"
          style={{ display: 'none' }}
          onChange={(e) => {
            const f = e.target.files?.[0];
            if (f) void handleImportFileSelected(f);
            e.target.value = '';
          }}
        />
        <Space direction="vertical" size={14} style={{ width: '100%' }}>
          <div
            role="button"
            tabIndex={0}
            className={`dict-dropzone${isDraggingImport ? ' is-dragging' : ''}`}
            onClick={() => importFileInputRef.current?.click()}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                importFileInputRef.current?.click();
              }
            }}
            onDragEnter={(e) => {
              e.preventDefault();
              e.stopPropagation();
              setIsDraggingImport(true);
            }}
            onDragOver={(e) => {
              e.preventDefault();
              e.stopPropagation();
              if (!isDraggingImport) setIsDraggingImport(true);
            }}
            onDragLeave={(e) => {
              e.preventDefault();
              e.stopPropagation();
              if (e.currentTarget === e.target) {
                setIsDraggingImport(false);
              }
            }}
            onDrop={(e) => {
              e.preventDefault();
              e.stopPropagation();
              setIsDraggingImport(false);
              const file = e.dataTransfer?.files?.[0];
              if (file) {
                void handleImportFileSelected(file);
              }
            }}
          >
            <FileJson size={20} strokeWidth={1.75} style={{ marginBottom: 8, color: 'var(--brand-primary)' }} />
            <div style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
              {isDraggingImport
                ? '松开鼠标导入该 JSON 文件'
                : importFileName
                  ? `已选择：${importFileName}`
                  : '点击或拖拽代码字典 JSON 文件到此区域'}
            </div>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 4 }}>
              {importPreviewCount !== null
                ? `已解析到 ${importPreviewCount} 组字典配置，点击或重新拖拽可替换文件`
                : '支持由本平台「导出 JSON」生成的代码字典包'}
            </div>
          </div>

          {importParseError && (
            <Alert type="error" showIcon message="解析 JSON 失败" description={importParseError} />
          )}

          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div className="form-section-title">导入冲突策略</div>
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
                  覆盖同编码已有字典
                </div>
                <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                  关闭时若存在相同编码字典将自动跳过；开启后将用导入文件中的码值覆盖更新
                </div>
              </div>
              <Switch
                size="small"
                checked={importOverwrite}
                onChange={setImportOverwrite}
              />
            </div>
          </div>
        </Space>
      </Modal>
    </div>
  );
}
