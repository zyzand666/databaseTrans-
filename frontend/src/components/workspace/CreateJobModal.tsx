import React, { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Col,
  Form,
  Input,
  Modal,
  Row,
  Segmented,
  Select,
  Space,
  message,
} from 'antd';
import { ChevronDown, ChevronUp, HelpCircle } from 'lucide-react';
import { api } from '../../api/client';
import type { MappingJobDsl, MigMappingJob, MigProject, TableSummary } from '../../types/migrator';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import { ModeSelectionGuideContent } from '../ui/ModeSelectionGuide';
import {
  buildTableSelectOptions,
  filterDualOption,
  matchesFuzzyFields,
  renderDualOption,
} from '../ui/MetaSelectOptions';

const SqlCodeEditor = lazy(() => import('../editor/SqlCodeEditor'));

function LazySqlCodeEditorField(props: React.ComponentProps<typeof SqlCodeEditor>) {
  return (
    <Suspense
      fallback={
        <div style={{ height: 280, padding: 16, color: 'var(--text-muted)' }}>
          加载 SQL 编辑器...
        </div>
      }
    >
      <SqlCodeEditor {...props} />
    </Suspense>
  );
}

const SELECT_POPUP_STYLES = { popup: { root: { minWidth: 360, maxWidth: 520 } } };

export interface CreateJobPrefill {
  jobName?: string;
  sourceTable?: string;
}

export interface CreateJobModalProps {
  open: boolean;
  project: MigProject;
  existingJobs: MigMappingJob[];
  initialPrefill?: CreateJobPrefill | null;
  onClose: () => void;
  onCreated: (createdJob: MigMappingJob) => void;
}

export default function CreateJobModal({
  open,
  project,
  existingJobs,
  initialPrefill,
  onClose,
  onCreated,
}: CreateJobModalProps) {
  const [form] = Form.useForm();
  const [creatingJob, setCreatingJob] = useState(false);
  const [createSourceMode, setCreateSourceMode] = useState<'SINGLE' | 'JOIN' | 'UNION' | 'CUSTOM_SQL'>('SINGLE');
  const [showModeGuide, setShowModeGuide] = useState(false);
  const [srcTables, setSrcTables] = useState<TableSummary[]>([]);
  const [tgtTables, setTgtTables] = useState<TableSummary[]>([]);
  const [srcTablesLoading, setSrcTablesLoading] = useState(false);
  const [tgtTablesLoading, setTgtTablesLoading] = useState(false);
  const lastSrcFetchRef = useRef(0);
  const lastTgtFetchRef = useRef(0);

  const watchedSourceTable = Form.useWatch('sourceTable', form) as string | undefined;
  const watchedJoinTables = Form.useWatch('joinTables', form) as string[] | undefined;
  const watchedUnionTables = Form.useWatch('unionTables', form) as string[] | undefined;
  const watchedTargetTables = Form.useWatch('targetTables', form) as string[] | undefined;

  const srcTableOptions = useMemo(() => buildTableSelectOptions(srcTables), [srcTables]);
  const tgtTableOptions = useMemo(() => buildTableSelectOptions(tgtTables), [tgtTables]);

  const dependsOnOptions = useMemo(
    () =>
      existingJobs.map((j) => ({
        value: j.jobCode,
        label: `${j.jobName} (${j.jobCode})`,
      })),
    [existingJobs]
  );

  const refreshSourceTables = useCallback(
    async (force = false) => {
      const now = Date.now();
      if (!force && now - lastSrcFetchRef.current < 1500) return;
      lastSrcFetchRef.current = now;
      setSrcTablesLoading(true);
      try {
        const list = await api.listTables(project.sourceDsId, project.sourceSchema);
        setSrcTables(list);
      } catch {
        // allow manual entry
      } finally {
        setSrcTablesLoading(false);
      }
    },
    [project.sourceDsId, project.sourceSchema]
  );

  const refreshTargetTables = useCallback(
    async (force = false) => {
      const now = Date.now();
      if (!force && now - lastTgtFetchRef.current < 1500) return;
      lastTgtFetchRef.current = now;
      setTgtTablesLoading(true);
      try {
        const list = await api.listTables(project.targetDsId, project.targetSchema);
        setTgtTables(list);
      } catch {
        // allow manual entry
      } finally {
        setTgtTablesLoading(false);
      }
    },
    [project.targetDsId, project.targetSchema]
  );

  useEffect(() => {
    if (!open) return;
    form.resetFields();
    setCreateSourceMode('SINGLE');
    setShowModeGuide(false);
    if (initialPrefill && (initialPrefill.jobName || initialPrefill.sourceTable)) {
      form.setFieldsValue({
        ...(initialPrefill.jobName ? { jobName: initialPrefill.jobName } : {}),
        ...(initialPrefill.sourceTable ? { sourceTable: initialPrefill.sourceTable } : {}),
      });
    }
    void refreshSourceTables(false);
    void refreshTargetTables(false);
  }, [open, initialPrefill, form, refreshSourceTables, refreshTargetTables]);

  const handleCreateJob = async () => {
    const vals = await form.validateFields();
    const sourceSpec: MappingJobDsl['source'] = {
      mode: createSourceMode,
      splitConfig: {
        strategy:
          createSourceMode === 'UNION' || createSourceMode === 'CUSTOM_SQL'
            ? 'SINGLE_STREAM'
            : 'AUTO',
        shardCount: createSourceMode === 'UNION' || createSourceMode === 'CUSTOM_SQL' ? 1 : 0,
      },
    };

    if (createSourceMode === 'SINGLE') {
      sourceSpec.baseTable = {
        alias: 's',
        schema: project.sourceSchema,
        table: vals.sourceTable,
        pkColumns: [],
      };
      sourceSpec.joins = [];
    } else if (createSourceMode === 'JOIN') {
      sourceSpec.baseTable = {
        alias: 't0',
        schema: project.sourceSchema,
        table: vals.sourceTable,
        pkColumns: [],
      };
      const joinList: string[] = vals.joinTables || [];
      sourceSpec.joins = joinList.map((tbl, idx) => ({
        type: 'LEFT_JOIN',
        alias: `j${idx + 1}`,
        schema: project.sourceSchema,
        table: tbl,
        on: '',
      }));
    } else if (createSourceMode === 'UNION') {
      const unionList: string[] = vals.unionTables || [];
      sourceSpec.unionSources = unionList.map((tbl) => ({
        schema: project.sourceSchema,
        table: tbl,
        selectColumns: [],
        whereClause: '',
      }));
    } else if (createSourceMode === 'CUSTOM_SQL') {
      sourceSpec.customSql = (vals.customSql || '').trim();
    }

    const trimmedJobName = (vals.jobName || '').trim();
    const dsl: MappingJobDsl = {
      jobName: trimmedJobName,
      dependsOn: vals.dependsOn || [],
      source: sourceSpec,
      contextVars: [],
      targets: (vals.targetTables as string[]).map((tbl, i) => ({
        targetId: `t_${i + 1}`,
        schema: project.targetSchema,
        table: tbl,
        pkStrategy: { mode: 'KEEP_SOURCE', autoSyncSeq: true },
        writeStrategy: { writeMode: 'AUTO', preCleanMode: 'NONE', batchSize: 5000 },
        routeCondition: 'true',
        fieldMappings: [],
      })),
      runtimePolicy: {
        maxDirtyRows: 10000,
        maxDirtyRatio: 0.05,
        stripNul: true,
        parallelShards: 4,
        fetchSize: 2000,
      },
    };
    setCreatingJob(true);
    try {
      const created = await api.createJob(
        {
          projectId: project.id,
          jobName: trimmedJobName,
          enabled: 1,
          dslJson: JSON.stringify(dsl, null, 2),
          dependsOnJson: JSON.stringify(vals.dependsOn || []),
        },
        '新建映射任务'
      );
      message.success('映射任务已创建，正在打开可视化映射编辑器...');
      onClose();
      onCreated(created);
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '创建任务失败');
    } finally {
      setCreatingJob(false);
    }
  };

  return (
    <Modal
      title="新建数据迁移任务（支持单表 / 多表合并 / 一表拆分）"
      open={open}
      centered
      destroyOnHidden
      onCancel={onClose}
      onOk={handleCreateJob}
      confirmLoading={creatingJob}
      width="min(720px, 94vw)"
      styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
    >
      <Form form={form} layout="vertical">
        <div className="form-section-group">
          <div className="form-section-title">任务基础标识</div>
          <Form.Item
            name="jobName"
            label="任务名称"
            style={{ marginBottom: 0 }}
            rules={[
              { required: true, whitespace: true, message: '请输入任务名称' },
              {
                validator: (_, value?: string) => {
                  const trimmed = (value || '').trim().toLowerCase();
                  if (!trimmed) return Promise.resolve();
                  const dup = existingJobs.some((j) => j.jobName.trim().toLowerCase() === trimmed);
                  return dup
                    ? Promise.reject(new Error('当前批次下已存在同名迁移任务，请更换其他名称'))
                    : Promise.resolve();
                },
              },
            ]}
          >
            <Input placeholder="如 节假日表迁移 或 客户信息多表合并（批次内不可重名）" />
          </Form.Item>
        </div>

        <div className="form-section-group">
          <div className="form-section-title">老表数据来源</div>
          <Form.Item
            label={
              <div
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  width: '100%',
                }}
              >
                <span>老表读取方式</span>
                <button
                  type="button"
                  className="mode-guide-trigger"
                  onClick={() => setShowModeGuide((v) => !v)}
                >
                  <HelpCircle size={13} strokeWidth={1.9} />
                  <span>{showModeGuide ? '收起选型速查表' : '不知道怎么选？查看模式速查表'}</span>
                  {showModeGuide ? <ChevronUp size={13} /> : <ChevronDown size={13} />}
                </button>
              </div>
            }
          >
            <Segmented
              block
              value={createSourceMode}
              onChange={(val) =>
                setCreateSourceMode(val as 'SINGLE' | 'JOIN' | 'UNION' | 'CUSTOM_SQL')
              }
              options={[
                { value: 'SINGLE', label: '单张老表' },
                { value: 'JOIN', label: '多老表关联合表 (JOIN)' },
                { value: 'UNION', label: '多老表纵向合并 (UNION)' },
                { value: 'CUSTOM_SQL', label: '自定义 SQL 查询' },
              ]}
            />
            {showModeGuide && (
              <div style={{ marginTop: 10 }}>
                <ModeSelectionGuideContent
                  compact
                  currentMode={createSourceMode}
                  onPickMode={(mode, row) => {
                    setCreateSourceMode(mode);
                    setShowModeGuide(false);
                    message.info(row.selectTip);
                  }}
                />
              </div>
            )}
          </Form.Item>

          {createSourceMode === 'SINGLE' && (
            <Form.Item
              name="sourceTable"
              label="主源表"
              rules={[{ required: true, message: '请选择源表' }]}
            >
              <Select
                showSearch
                filterOption={filterDualOption}
                optionRender={renderDualOption}
                popupMatchSelectWidth={false}
                styles={SELECT_POPUP_STYLES}
                loading={srcTablesLoading}
                onOpenChange={(isOpen) => isOpen && void refreshSourceTables()}
                placeholder="从源库元数据选择老表（支持搜表名或注释，展开自动刷新）"
                options={srcTableOptions}
              />
            </Form.Item>
          )}

          {createSourceMode === 'JOIN' && (
            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="sourceTable"
                  label="主源表"
                  tooltip="横向关联的驱动主表（默认别名 t0），如客户主表或订单主表"
                  rules={[{ required: true, message: '请选择主源表' }]}
                >
                  <Select
                    showSearch
                    filterOption={filterDualOption}
                    optionRender={renderDualOption}
                    popupMatchSelectWidth={false}
                    styles={SELECT_POPUP_STYLES}
                    loading={srcTablesLoading}
                    onOpenChange={(isOpen) => isOpen && void refreshSourceTables()}
                    placeholder="选择驱动主表（支持搜表名或注释）"
                    options={srcTableOptions}
                  />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="joinTables"
                  label="关联从表"
                  tooltip="可多选，自动生成 LEFT JOIN 草稿；进入编辑器后补充 ON 关联条件即可实现多老表横向聚合成宽表"
                  rules={[{ required: true, message: '请至少选择 1 张关联从表' }]}
                >
                  <Select
                    mode="multiple"
                    showSearch
                    filterOption={filterDualOption}
                    optionRender={renderDualOption}
                    popupMatchSelectWidth={false}
                    styles={SELECT_POPUP_STYLES}
                    loading={srcTablesLoading}
                    onOpenChange={(isOpen) => isOpen && void refreshSourceTables()}
                    placeholder="选择 1 张或多张关联老表（如扩展表/档案表）"
                    options={srcTableOptions}
                  />
                </Form.Item>
              </Col>
            </Row>
          )}

          {createSourceMode === 'UNION' && (
            <Form.Item
              name="unionTables"
              label="纵向合并源表"
              tooltip="可多选 2 张及以上同构老表，按顺序执行 UNION ALL 合并写入新表"
              rules={[
                { required: true, message: '请至少选择 2 张待合并的源表' },
                {
                  validator: (_, value?: string[]) =>
                    value && value.length >= 2
                      ? Promise.resolve()
                      : Promise.reject(new Error('纵向合并模式请至少选择 2 张源表')),
                },
              ]}
            >
              <Select
                mode="multiple"
                showSearch
                filterOption={filterDualOption}
                optionRender={renderDualOption}
                popupMatchSelectWidth={false}
                styles={SELECT_POPUP_STYLES}
                loading={srcTablesLoading}
                onOpenChange={(isOpen) => isOpen && void refreshSourceTables()}
                placeholder="选择 2 张及以上同构老表，按顺序执行 UNION ALL 合并"
                options={srcTableOptions}
              />
            </Form.Item>
          )}

          {createSourceMode === 'CUSTOM_SQL' && (
            <Form.Item
              name="customSql"
              label="只读汇聚 SELECT SQL"
              tooltip="支持多表 JOIN / UNION / GROUP BY 统计汇总（仅限单条 SELECT 语句）"
              rules={[{ required: true, whitespace: true, message: '请输入只读 SELECT SQL' }]}
              style={{ marginBottom: 0 }}
            >
              <LazySqlCodeEditorField
                sourceTables={srcTables}
                height={280}
                minHeight={280}
                maxHeight={560}
                placeholder="如 SELECT a.CUST_ID, a.NAME, COUNT(b.ORD_ID) AS ORD_CNT FROM OLD_CUST a LEFT JOIN OLD_ORD b ON a.CUST_ID = b.CUST_ID GROUP BY a.CUST_ID, a.NAME"
              />
            </Form.Item>
          )}
        </div>

        <div className="form-section-group" style={{ marginBottom: 0 }}>
          <div className="form-section-title">新表目标与前置执行顺序</div>
          <Form.Item
            name="targetTables"
            label="目标表"
            tooltip="选 1 张新表为 N:1 聚表，选多张新表为 1:N / M:N 拆表"
            rules={[{ required: true, message: '至少选择一张目标表' }]}
          >
            <Select
              mode="multiple"
              showSearch
              filterOption={filterDualOption}
              optionRender={renderDualOption}
              popupMatchSelectWidth={false}
              styles={SELECT_POPUP_STYLES}
              loading={tgtTablesLoading}
              onOpenChange={(isOpen) => isOpen && void refreshTargetTables()}
              placeholder="选择 1 张目标表（聚表）或多张目标表（拆表），支持搜表名或注释"
              options={tgtTableOptions}
            />
          </Form.Item>

          {(() => {
            const isCustomSql = createSourceMode === 'CUSTOM_SQL';
            const srcCount =
              createSourceMode === 'JOIN'
                ? (watchedSourceTable ? 1 : 0) + (watchedJoinTables?.length || 0)
                : createSourceMode === 'UNION'
                  ? watchedUnionTables?.length || 0
                  : isCustomSql
                    ? 1
                    : watchedSourceTable
                      ? 1
                      : 0;
            const tgtCount = watchedTargetTables?.length || 0;
            if (srcCount === 0 && tgtCount === 0) return null;
            const inferred = isCustomSql
              ? tgtCount > 1
                ? { code: 'SQL → N', desc: '自定义 SQL 结果拆分写入多张新表', tone: 'blue' as PillTone }
                : { code: 'SQL → 1', desc: '自定义 SQL 结果写入目标新表', tone: 'violet' as PillTone }
              : srcCount > 1 && tgtCount <= 1
                ? { code: 'N : 1', desc: '多表合并写入单新表', tone: 'violet' as PillTone }
                : srcCount <= 1 && tgtCount > 1
                  ? { code: '1 : N', desc: '一表拆分写入多新表', tone: 'blue' as PillTone }
                  : srcCount > 1 && tgtCount > 1
                    ? { code: 'M : N', desc: '合表并拆分写入多新表', tone: 'amber' as PillTone }
                    : { code: '1 : 1', desc: '单表迁移', tone: 'neutral' as PillTone };
            return (
              <div
                className="readonly-field-box"
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 10,
                  padding: '8px 12px',
                  marginBottom: 14,
                  fontSize: 'var(--fs-xs)',
                }}
              >
                <Space size={8}>
                  <StatusPill tone={inferred.tone} mono>
                    {inferred.code}
                  </StatusPill>
                  <span style={{ color: 'var(--text-secondary)', fontWeight: 500 }}>
                    {inferred.desc}
                  </span>
                </Space>
                <span className="mono" style={{ color: 'var(--text-muted)' }}>
                  源 {srcCount || '?'} 表 → 目标 {tgtCount || '?'} 表
                </span>
              </div>
            );
          })()}

          <Form.Item
            name="dependsOn"
            label="前置依赖任务"
            tooltip="可选；选择后本任务会等所选任务全部跑完再开始（例如：订单表依赖客户表先迁完）"
            style={{ marginBottom: 0 }}
          >
            <Select
              mode="multiple"
              showSearch
              allowClear
              filterOption={(input, opt) => matchesFuzzyFields([opt?.label, opt?.value], input)}
              placeholder="可选，搜索并选择需先执行完的任务"
              options={dependsOnOptions}
            />
          </Form.Item>
        </div>
      </Form>
    </Modal>
  );
}
