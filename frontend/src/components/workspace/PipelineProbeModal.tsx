import React, { useEffect, useMemo, useState } from 'react';
import { Alert, Button, Modal, Segmented, Space, Spin, Switch, Tooltip, message } from 'antd';
import {
  ArrowRight,
  Cpu,
  Database,
  Gauge,
  HardDriveUpload,
  Lightbulb,
  Play,
  ShieldCheck,
  Zap,
} from 'lucide-react';
import { runPipelineProbe } from '../../api/pipelineXRayApi';
import {
  formatEtaSeconds,
  formatPipelineMs,
  type PipelineProbeResult,
  type ProbeBottleneckPhase,
  type ProbeStageStatus,
} from '../../types/pipelineXRay';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import '../../styles/pipeline-xray.css';

interface PipelineProbeModalProps {
  open: boolean;
  jobId?: string;
  jobCode?: string;
  jobName?: string;
  onClose: () => void;
}

const SAMPLE_ROW_OPTIONS = [
  { label: <span className="mono">10,000 行</span>, value: 10000 },
  { label: <span className="mono">20,000 行</span>, value: 20000 },
  { label: <span className="mono">50,000 行</span>, value: 50000 },
];

function getProbeBottleneckTone(phase?: ProbeBottleneckPhase): PillTone {
  switch ((phase || '').toUpperCase()) {
    case 'SOURCE_READ':
      return 'blue';
    case 'TRANSFORM':
      return 'amber';
    case 'TARGET_WRITE':
      return 'green';
    case 'BALANCED':
      return 'indigo';
    default:
      return 'neutral';
  }
}

function getStageStatusMeta(status?: ProbeStageStatus): { tone: PillTone; label: string } {
  switch ((status || '').toUpperCase()) {
    case 'OK':
      return { tone: 'green', label: '已测通' };
    case 'FALLBACK':
      return { tone: 'amber', label: '已降级测 RTT' };
    case 'SKIPPED':
      return { tone: 'neutral', label: '已跳过' };
    case 'FAILED':
      return { tone: 'red', label: '探测失败' };
    default:
      return { tone: 'neutral', label: status || '-' };
  }
}

export default function PipelineProbeModal({
  open,
  jobId,
  jobCode,
  jobName,
  onClose,
}: PipelineProbeModalProps) {
  const [sampleRows, setSampleRows] = useState<number>(20000);
  const [testTargetWrite, setTestTargetWrite] = useState<boolean>(true);
  const [loading, setLoading] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [result, setResult] = useState<PipelineProbeResult | null>(null);

  // Reset stale result whenever modal switches to a different job
  useEffect(() => {
    setResult(null);
    setErrorMsg(null);
  }, [jobId]);

  const handleRunProbe = async () => {
    if (!jobId) return;
    setLoading(true);
    setErrorMsg(null);
    try {
      const targetWriteRows = sampleRows >= 50000 ? 10000 : 5000;
      const res = await runPipelineProbe(jobId, {
        sampleRows,
        testTargetWrite,
        targetWriteRows,
      });
      setResult(res);
      message.success(`链路探针完成，耗时 ${formatPipelineMs(res.totalElapsedMs)}`);
    } catch (e: unknown) {
      const msg = e instanceof Error ? e.message : '链路测速探针执行失败';
      setErrorMsg(msg);
      message.error(msg);
    } finally {
      setLoading(false);
    }
  };

  const maxTps = useMemo(() => {
    if (!result) return 1;
    const vals = [
      result.sourceRead?.status === 'OK' ? result.sourceRead.rowsPerSec || 0 : 0,
      result.transform?.status === 'OK' ? result.transform.rowsPerSec || 0 : 0,
      result.targetWrite?.status === 'OK' ? result.targetWrite.rowsPerSec || 0 : 0,
    ];
    return Math.max(1, ...vals);
  }, [result]);

  const barWidthPct = (tps: number, status?: ProbeStageStatus) => {
    if ((status || '').toUpperCase() !== 'OK' || !tps || tps <= 0) return 0;
    return Math.min(100, Math.max(5, Math.round((tps / maxTps) * 100)));
  };

  const displayName = jobName || result?.jobName || jobCode || '映射任务';
  const displayCode = jobCode || result?.jobCode;

  return (
    <Modal
      open={open}
      centered
      onCancel={() => {
        if (!loading) onClose();
      }}
      width="min(840px, 94vw)"
      styles={{
        body: {
          maxHeight: 'calc(100vh - 196px)',
          overflowY: 'auto',
          paddingRight: 4,
        },
      }}
      destroyOnClose={false}
      footer={
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            flexWrap: 'wrap',
            gap: 8,
          }}
        >
          <span
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: 5,
              fontSize: 'var(--fs-xs)',
              color: 'var(--text-muted)',
            }}
          >
            <ShieldCheck size={14} strokeWidth={2} color="var(--status-green)" />
            探针仅采样本测速：转换隔离序列号段，目标写入在事务内强制 ROLLBACK，保证零脏数据落库
          </span>
          <Button type="primary" size="small" disabled={loading} onClick={onClose}>
            关闭
          </Button>
        </div>
      }
      title={
        <div style={{ display: 'flex', flexDirection: 'column', gap: 3, paddingRight: 24 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <Gauge size={16} strokeWidth={2} color="var(--brand-primary)" />
            <span>10 秒端到端链路极限探针</span>
            {displayCode && <span className="code-inline">{displayCode}</span>}
          </div>
          <div
            style={{
              fontSize: 'var(--fs-xs)',
              fontWeight: 400,
              color: 'var(--text-muted)',
              overflow: 'hidden',
              textOverflow: 'ellipsis',
              whiteSpace: 'nowrap',
            }}
            title={displayName}
          >
            {displayName}
          </div>
        </div>
      }
    >
      <Space direction="vertical" style={{ width: '100%' }} size={14}>
        {/* Top Config Strip */}
        <div className="xray-probe-config">
          <div className="xray-probe-config-left">
            <div className="xray-probe-field">
              <span style={{ fontWeight: 550 }}>采样行数</span>
              <Segmented
                size="small"
                disabled={loading}
                value={sampleRows}
                onChange={(v) => setSampleRows(Number(v))}
                options={SAMPLE_ROW_OPTIONS}
              />
            </div>

            <label
              className="xray-probe-field"
              style={{ cursor: loading ? 'not-allowed' : 'pointer' }}
            >
              <Switch
                size="small"
                checked={testTargetWrite}
                disabled={loading}
                onChange={setTestTargetWrite}
              />
              <span>同时测目标库写入极限（事务内强制 ROLLBACK 零落库）</span>
            </label>
          </div>

          <Button
            type="primary"
            size="small"
            loading={loading}
            disabled={!jobId}
            icon={<Play size={13} strokeWidth={2} />}
            onClick={handleRunProbe}
          >
            {result ? '重新测速探针' : '开始测速探针'}
          </Button>
        </div>

        {errorMsg && (
          <Alert
            type="error"
            showIcon
            message="链路极限探针执行失败"
            description={errorMsg}
            action={
              <Button size="small" onClick={handleRunProbe} disabled={loading}>
                重试
              </Button>
            }
          />
        )}

        {loading && !result ? (
          <div className="xray-probe-loading-box">
            <Spin size="default" />
            <div style={{ fontWeight: 600, color: 'var(--text-primary)', fontSize: 'var(--fs-sm)' }}>
              正在执行 10 秒链路极限探针…
            </div>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', maxWidth: 520, lineHeight: 1.55 }}>
              依次探测 ① 源库 + 网络纯读 → ② 引擎规则纯转换 → ③ 目标库沙盒写入（事务自动回滚）
            </div>
          </div>
        ) : (
        <Spin
          spinning={loading}
          tip="正在重新测速探测，请稍候..."
        >
          {!result ? (
            <div className="xray-probe-empty">
              <Gauge size={28} strokeWidth={1.7} color="var(--brand-primary)" />
              <div style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
                无需全量跑批，10 秒摸清当前任务 3 段硬件与网络吞吐天花板
              </div>
              <div
                style={{
                  fontSize: 'var(--fs-xs)',
                  color: 'var(--text-muted)',
                  maxWidth: 560,
                  lineHeight: 1.6,
                }}
              >
                探针将按真实源 SQL 拉取样本测得源库首行延迟（TTFB）与网络带宽，再送入真实映射规则引擎测量纯内存转换极限，并在目标库开启事务沙盒压测写入吞吐后无条件回滚。
              </div>
              <Button
                type="primary"
                icon={<Play size={13} strokeWidth={2} />}
                disabled={!jobId || loading}
                onClick={handleRunProbe}
              >
                立即开始测速探针
              </Button>
            </div>
          ) : (
            <Space direction="vertical" style={{ width: '100%' }} size={12}>
              {/* Verdict Banner */}
              <div className="xray-probe-verdict">
                <div className="xray-probe-verdict-top">
                  <Space size={8} wrap>
                    <StatusPill tone={getProbeBottleneckTone(result.bottleneckPhase)} dot>
                      最短板：{result.bottleneckLabel}
                    </StatusPill>
                    {(result.sourceTable || result.targetTable) && (
                      <span
                        className="mono"
                        style={{
                          display: 'inline-flex',
                          alignItems: 'center',
                          gap: 5,
                          fontSize: 'var(--fs-xs)',
                          color: 'var(--text-secondary)',
                        }}
                      >
                        <span className="code-inline">{result.sourceTable || '-'}</span>
                        <ArrowRight size={12} color="var(--text-subtle)" />
                        <span className="code-inline">{result.targetTable || '-'}</span>
                      </span>
                    )}
                  </Space>
                  <span
                    className="mono"
                    style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}
                  >
                    探针总耗时 {formatPipelineMs(result.totalElapsedMs)}
                  </span>
                </div>

                {result.diagnosis && (
                  <div className="xray-probe-diagnosis">{result.diagnosis}</div>
                )}

                <div className="xray-probe-metrics-row">
                  <div className="xray-probe-metric-tile">
                    <span className="xray-probe-metric-label">预估源表总行数</span>
                    <span className="xray-probe-metric-value mono">
                      {result.estimatedSourceTotalRows != null
                        ? result.estimatedSourceTotalRows.toLocaleString()
                        : '-'}
                    </span>
                  </div>
                  <div className="xray-probe-metric-tile">
                    <span className="xray-probe-metric-label">预估全表理论最短耗时</span>
                    <span className="xray-probe-metric-value mono" style={{ color: 'var(--brand-text)' }}>
                      {formatEtaSeconds(result.estimatedMinEtaSeconds)}
                    </span>
                  </div>
                  <div className="xray-probe-metric-tile">
                    <span className="xray-probe-metric-label">建议并行分片数</span>
                    <span className="xray-probe-metric-value mono">
                      {result.recommendedShards != null ? `${result.recommendedShards} 分片` : '-'}
                    </span>
                  </div>
                </div>
              </div>

              {/* 3-Stage Ceiling Comparison Chart */}
              <div className="xray-probe-stages">
                {/* Stage 1: Source Read */}
                {(() => {
                  const st = result.sourceRead;
                  const statusMeta = getStageStatusMeta(st?.status);
                  const isBottleneck = (result.bottleneckPhase || '').toUpperCase() === 'SOURCE_READ';
                  const width = barWidthPct(st?.rowsPerSec || 0, st?.status);
                  return (
                    <div
                      className={`xray-probe-stage-card${isBottleneck ? ' is-bottleneck' : ''}`}
                    >
                      <div className="xray-probe-stage-head">
                        <div className="xray-probe-stage-title">
                          <Database size={15} strokeWidth={2} color="var(--status-blue)" />
                          <span>① 源库 + 网络纯读</span>
                          <StatusPill tone={statusMeta.tone}>{statusMeta.label}</StatusPill>
                          {isBottleneck && (
                            <StatusPill tone="blue" dot>
                              当前最短板
                            </StatusPill>
                          )}
                        </div>
                        <div className="xray-probe-stage-tps mono">
                          <span className="xray-probe-stage-tps-val" style={{ color: 'var(--status-blue-text)' }}>
                            {st?.status === 'OK'
                              ? Math.round(st.rowsPerSec || 0).toLocaleString()
                              : '-'}
                          </span>
                          <span className="xray-probe-stage-tps-unit">行/秒</span>
                        </div>
                      </div>

                      <div className="xray-probe-bar-track">
                        <div
                          className="xray-probe-bar-fill"
                          style={{ width: `${width}%`, background: 'var(--status-blue)' }}
                        />
                      </div>

                      <div className="xray-probe-stage-meta mono">
                        <span>样本 {(st?.sampleRows ?? 0).toLocaleString()} 行</span>
                        <span>首行延迟 TTFB {formatPipelineMs(st?.ttfbMs)}</span>
                        <span>
                          估算带宽 {(st?.estimatedMbPerSec ?? 0).toFixed(2)} MB/s
                        </span>
                        <span>耗时 {formatPipelineMs(st?.elapsedMs)}</span>
                      </div>

                      {st?.message && <div className="xray-probe-stage-msg">{st.message}</div>}
                    </div>
                  );
                })()}

                {/* Stage 2: Transform */}
                {(() => {
                  const st = result.transform;
                  const statusMeta = getStageStatusMeta(st?.status);
                  const isBottleneck = (result.bottleneckPhase || '').toUpperCase() === 'TRANSFORM';
                  const width = barWidthPct(st?.rowsPerSec || 0, st?.status);
                  return (
                    <div
                      className={`xray-probe-stage-card${isBottleneck ? ' is-bottleneck' : ''}`}
                    >
                      <div className="xray-probe-stage-head">
                        <div className="xray-probe-stage-title">
                          <Cpu size={15} strokeWidth={2} color="var(--status-amber)" />
                          <span>② 引擎规则纯转换</span>
                          <StatusPill tone={statusMeta.tone}>{statusMeta.label}</StatusPill>
                          {st?.zeroAviatorFastPath ? (
                            <Tooltip title="无复杂 Aviator 表达式，已命中引擎零脚本极致快路径">
                              <span>
                                <StatusPill tone="green">
                                  <Zap size={11} strokeWidth={2} />
                                  零脚本快路径
                                </StatusPill>
                              </span>
                            </Tooltip>
                          ) : (
                            <StatusPill tone="amber">含脚本表达式</StatusPill>
                          )}
                          {st?.hasLookups && <StatusPill tone="violet">含跨库反查</StatusPill>}
                          {isBottleneck && (
                            <StatusPill tone="amber" dot>
                              当前最短板
                            </StatusPill>
                          )}
                        </div>
                        <div className="xray-probe-stage-tps mono">
                          <span className="xray-probe-stage-tps-val" style={{ color: 'var(--status-amber-text)' }}>
                            {st?.status === 'OK'
                              ? Math.round(st.rowsPerSec || 0).toLocaleString()
                              : '-'}
                          </span>
                          <span className="xray-probe-stage-tps-unit">行/秒</span>
                        </div>
                      </div>

                      <div className="xray-probe-bar-track">
                        <div
                          className="xray-probe-bar-fill"
                          style={{ width: `${width}%`, background: 'var(--status-amber)' }}
                        />
                      </div>

                      <div className="xray-probe-stage-meta mono">
                        <span>样本 {(st?.sampleRows ?? 0).toLocaleString()} 行</span>
                        <span>耗时 {formatPipelineMs(st?.elapsedMs)}</span>
                        <span>
                          执行路径：{st?.zeroAviatorFastPath ? '原生 Java 零脚本快路径' : '表达式引擎求值'}
                        </span>
                      </div>

                      {st?.message && <div className="xray-probe-stage-msg">{st.message}</div>}
                    </div>
                  );
                })()}

                {/* Stage 3: Target Write */}
                {(() => {
                  const st = result.targetWrite;
                  const stageStatus = (st?.status || '').toUpperCase();
                  const isSkipped = stageStatus === 'SKIPPED';
                  const statusMeta = getStageStatusMeta(st?.status);
                  const isBottleneck = (result.bottleneckPhase || '').toUpperCase() === 'TARGET_WRITE';
                  const width = barWidthPct(st?.rowsPerSec || 0, st?.status);
                  return (
                    <div
                      className={`xray-probe-stage-card${isBottleneck ? ' is-bottleneck' : ''}`}
                    >
                      <div className="xray-probe-stage-head">
                        <div className="xray-probe-stage-title">
                          <HardDriveUpload size={15} strokeWidth={2} color="var(--status-green)" />
                          <span>③ 目标库沙盒写入</span>
                          <StatusPill tone={statusMeta.tone}>{statusMeta.label}</StatusPill>
                          {st?.rolledBack && (stageStatus === 'OK' || stageStatus === 'FALLBACK') && (
                            <StatusPill tone="green">
                              <ShieldCheck size={11} strokeWidth={2} />
                              已事务回滚 · 零落库
                            </StatusPill>
                          )}
                          {st?.writeModeTested && (
                            <StatusPill tone="neutral" mono>
                              {st.writeModeTested}
                            </StatusPill>
                          )}
                          {isBottleneck && (
                            <StatusPill tone="green" dot>
                              当前最短板
                            </StatusPill>
                          )}
                        </div>
                        <div className="xray-probe-stage-tps mono">
                          <span className="xray-probe-stage-tps-val" style={{ color: 'var(--status-green-text)' }}>
                            {stageStatus === 'OK'
                              ? Math.round(st?.rowsPerSec || 0).toLocaleString()
                              : '-'}
                          </span>
                          <span className="xray-probe-stage-tps-unit">行/秒</span>
                        </div>
                      </div>

                      <div className="xray-probe-bar-track">
                        <div
                          className="xray-probe-bar-fill"
                          style={{ width: `${width}%`, background: 'var(--status-green)' }}
                        />
                      </div>

                      <div className="xray-probe-stage-meta mono">
                        {isSkipped ? (
                          <span>目标库写入探测已关闭或无写入样本（未连接目标库）</span>
                        ) : (
                          <>
                            <span>写入样本 {(st?.sampleRows ?? 0).toLocaleString()} 行</span>
                            <span>目标库网络 RTT {formatPipelineMs(st?.rttMs)}</span>
                            <span>耗时 {formatPipelineMs(st?.elapsedMs)}</span>
                          </>
                        )}
                      </div>

                      {st?.message && <div className="xray-probe-stage-msg">{st.message}</div>}
                    </div>
                  );
                })()}
              </div>

              {/* Actionable Prescriptions */}
              {result.prescriptions && result.prescriptions.length > 0 && (
                <div className="xray-probe-rx-card">
                  <div
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: 6,
                      fontSize: 'var(--fs-sm)',
                      fontWeight: 600,
                      color: 'var(--text-primary)',
                    }}
                  >
                    <Lightbulb size={15} strokeWidth={2} color="var(--brand-primary)" />
                    <span>可执行调优处方</span>
                  </div>
                  <ol className="xray-rx-list">
                    {result.prescriptions.map((rx, idx) => (
                      <li key={idx} className="xray-rx-item">
                        <span className="xray-rx-idx mono">{idx + 1}</span>
                        <span>{rx}</span>
                      </li>
                    ))}
                  </ol>
                </div>
              )}
            </Space>
          )}
        </Spin>
        )}
      </Space>
    </Modal>
  );
}
