import React, { useEffect, useState } from 'react';
import {
  Alert,
  Checkbox,
  Col,
  Form,
  Input,
  InputNumber,
  Modal,
  Row,
  Select,
  Space,
  message,
} from 'antd';
import { SlidersHorizontal } from 'lucide-react';
import { api } from '../../api/client';
import type { BatchUpdateJobConfigRequest } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';

export interface BatchConfigModalProps {
  open: boolean;
  projectId: string;
  selectedJobIds: string[];
  onClose: () => void;
  onUpdated: () => Promise<void> | void;
}

export default function BatchConfigModal({
  open,
  projectId,
  selectedJobIds,
  onClose,
  onUpdated,
}: BatchConfigModalProps) {
  const [form] = Form.useForm<Omit<BatchUpdateJobConfigRequest, 'jobIds'>>();
  const [submitting, setSubmitting] = useState(false);

  const watchedBatchPreClean = Form.useWatch('preCleanMode', form) as string | undefined;
  const watchedClearWhere = Form.useWatch('clearWhereClause', form) as boolean | undefined;

  useEffect(() => {
    if (open) {
      form.resetFields();
    }
  }, [open, form]);

  const handleSubmit = async () => {
    if (selectedJobIds.length === 0) return;
    const vals = await form.validateFields();
    const payload: BatchUpdateJobConfigRequest = { jobIds: selectedJobIds };
    let hasAnyField = false;
    if (vals.writeMode) {
      payload.writeMode = vals.writeMode;
      hasAnyField = true;
    }
    if (vals.preCleanMode) {
      payload.preCleanMode = vals.preCleanMode;
      hasAnyField = true;
    }
    if (typeof vals.batchSize === 'number') {
      payload.batchSize = vals.batchSize;
      hasAnyField = true;
    }
    if (typeof vals.fetchSize === 'number') {
      payload.fetchSize = vals.fetchSize;
      hasAnyField = true;
    }
    if (typeof vals.parallelShards === 'number') {
      payload.parallelShards = vals.parallelShards;
      hasAnyField = true;
    }
    if (typeof vals.maxDirtyRows === 'number') {
      payload.maxDirtyRows = vals.maxDirtyRows;
      hasAnyField = true;
    }
    if (typeof vals.maxDirtyRatio === 'number') {
      payload.maxDirtyRatio = vals.maxDirtyRatio;
      hasAnyField = true;
    }
    if (vals.onExceedLen) {
      payload.onExceedLen = vals.onExceedLen;
      hasAnyField = true;
    }
    if (vals.clearWhereClause) {
      payload.clearWhereClause = true;
      hasAnyField = true;
    } else if (vals.whereClause && vals.whereClause.trim().length > 0) {
      payload.whereClause = vals.whereClause.trim();
      hasAnyField = true;
    }
    if (!hasAnyField) {
      message.warning('请至少填写或勾选一项需要批量修改的配置');
      return;
    }
    setSubmitting(true);
    try {
      const res = await api.batchUpdateJobConfig(projectId, payload);
      onClose();
      await onUpdated();
      if (res.errors && res.errors.length > 0) {
        message.warning(
          `批量改配置完成：更新 ${res.updatedCount} 个，跳过 ${res.skippedCount} 个，异常 ${res.errors.length} 个（${res.errors[0]}）`
        );
      } else {
        message.success(`已批量更新 ${res.updatedCount} 个映射任务的配置`);
      }
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '批量修改任务配置失败');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Modal
      open={open}
      centered
      destroyOnHidden
      onCancel={() => !submitting && onClose()}
      onOk={() => void handleSubmit()}
      confirmLoading={submitting}
      okText={`应用到已选 ${selectedJobIds.length} 个任务`}
      cancelText="取消"
      width="min(660px, 94vw)"
      styles={{ body: { maxHeight: 'calc(100vh - 200px)', overflowY: 'auto', paddingRight: 4 } }}
      title={
        <Space size={8}>
          <SlidersHorizontal size={15} strokeWidth={1.9} />
          <span>批量修改任务运行时与写入配置</span>
          <StatusPill tone="blue" mono>
            已选 {selectedJobIds.length} 项
          </StatusPill>
        </Space>
      }
    >
      <Space direction="vertical" style={{ width: '100%' }} size={12}>
        <Alert
          type="info"
          showIcon
          message="仅会更新您填写或选择的配置项，留空项将保持每个任务原有设置不变。"
        />
        {watchedBatchPreClean === 'TRUNCATE' && (
          <Alert
            type="warning"
            showIcon
            message="注意：已选择「执行前清空目标表 (TRUNCATE)」，目标表原有数据将在下次迁移开始前被清空。"
          />
        )}
        <Form form={form} layout="vertical">
          <div className="form-section-group">
            <div className="form-section-title">写入与迁前清理策略</div>
            <Row gutter={16}>
              <Col span={12}>
                <Form.Item
                  name="writeMode"
                  label="写入模式"
                  tooltip="留空保持不变"
                  style={{ marginBottom: 0 }}
                >
                  <Select
                    allowClear
                    placeholder="保持原配置不变"
                    options={[
                      { value: 'AUTO', label: '自动优选 (AUTO)' },
                      { value: 'COPY', label: '高速流式导入 (COPY)' },
                      { value: 'JDBC_BATCH', label: '标准批量写入 (JDBC_BATCH)' },
                      { value: 'UPSERT', label: '主键覆盖更新 (UPSERT)' },
                      { value: 'SKIP_DUPLICATE', label: '跳过重复主键 (SKIP_DUPLICATE)' },
                    ]}
                  />
                </Form.Item>
              </Col>
              <Col span={12}>
                <Form.Item
                  name="preCleanMode"
                  label="迁前清理策略"
                  tooltip="留空保持不变"
                  style={{ marginBottom: 0 }}
                >
                  <Select
                    allowClear
                    placeholder="保持原配置不变"
                    options={[
                      { value: 'NONE', label: '保留目标表数据 (NONE)' },
                      { value: 'TRUNCATE', label: '迁前清空目标表 (TRUNCATE)' },
                    ]}
                  />
                </Form.Item>
              </Col>
            </Row>
          </div>

          <div className="form-section-group">
            <div className="form-section-title">吞吐并发与脏数据容错</div>
            <Row gutter={16}>
              <Col span={8}>
                <Form.Item name="batchSize" label="批写行数" tooltip="每次提交批次大小，如 5000">
                  <InputNumber
                    min={100}
                    max={100000}
                    step={500}
                    className="mono"
                    style={{ width: '100%' }}
                    placeholder="不变"
                  />
                </Form.Item>
              </Col>
              <Col span={8}>
                <Form.Item name="fetchSize" label="游标抓取数" tooltip="JDBC FetchSize，0 表示自动跟随全局引擎默认">
                  <InputNumber
                    min={0}
                    max={50000}
                    step={500}
                    className="mono"
                    style={{ width: '100%' }}
                    placeholder="不变（0=自动）"
                  />
                </Form.Item>
              </Col>
              <Col span={8}>
                <Form.Item name="parallelShards" label="并行分片数" tooltip="填 0 表示按源表数据量自动调整分片数，>0 为手动指定">
                  <InputNumber
                    min={0}
                    max={32}
                    className="mono"
                    style={{ width: '100%' }}
                    placeholder="不变（0=自动）"
                  />
                </Form.Item>
              </Col>
            </Row>

            <Row gutter={16}>
              <Col span={8}>
                <Form.Item
                  name="maxDirtyRows"
                  label="最大容忍脏行数"
                  tooltip="超过该阈值触发熔断保护"
                  style={{ marginBottom: 0 }}
                >
                  <InputNumber
                    min={0}
                    max={10000000}
                    step={1000}
                    className="mono"
                    style={{ width: '100%' }}
                    placeholder="不变"
                  />
                </Form.Item>
              </Col>
              <Col span={8}>
                <Form.Item
                  name="maxDirtyRatio"
                  label="最大脏行比例"
                  tooltip="0~1 之间，如 0.05 表示 5%"
                  style={{ marginBottom: 0 }}
                >
                  <InputNumber
                    min={0}
                    max={1}
                    step={0.01}
                    className="mono"
                    style={{ width: '100%' }}
                    placeholder="不变"
                  />
                </Form.Item>
              </Col>
              <Col span={8}>
                <Form.Item
                  name="onExceedLen"
                  label="超长处理策略"
                  tooltip="批量设置字段映射的 onExceedLen"
                  style={{ marginBottom: 0 }}
                >
                  <Select
                    allowClear
                    placeholder="保持原配置"
                    options={[
                      { value: 'ERROR', label: '报错进脏表 (ERROR)' },
                      { value: 'TRUNCATE', label: '自动截断 (TRUNCATE)' },
                    ]}
                  />
                </Form.Item>
              </Col>
            </Row>
          </div>

          <div className="form-section-group" style={{ marginBottom: 0 }}>
            <div className="form-section-title">源端过滤条件覆写</div>
            <Row gutter={16}>
              <Col span={24}>
                <Form.Item
                  name="whereClause"
                  label="源端过滤条件 (WHERE)"
                  tooltip="不带 WHERE 关键字，如 UPDATE_TIME >= DATE '2025-01-01'"
                  style={{ marginBottom: 8 }}
                >
                  <Input.TextArea
                    className="mono"
                    rows={2}
                    disabled={Boolean(watchedClearWhere)}
                    placeholder="留空保持不变；输入后将统一覆盖所选任务的 WHERE 过滤条件"
                  />
                </Form.Item>
                <Form.Item name="clearWhereClause" valuePropName="checked" style={{ marginBottom: 0 }}>
                  <Checkbox>清空所选任务原有的 WHERE 过滤条件</Checkbox>
                </Form.Item>
              </Col>
            </Row>
          </div>
        </Form>
      </Space>
    </Modal>
  );
}
