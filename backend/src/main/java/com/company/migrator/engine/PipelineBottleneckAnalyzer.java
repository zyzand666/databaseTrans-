package com.company.migrator.engine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import lombok.Data;

/**
 * 端到端流水线 5 段瓶颈 X 光机剖析器：
 * - 将 ShardMetrics（单分片或多分片聚合）或既有分片摘要聚合为 5 段耗时占比 + 队列背压裁判结论 + 可执行中文调优处方。
 * - 全程无外部依赖、纯内存计算，可用于实时 SSE 推送与落库持久化。
 */
public final class PipelineBottleneckAnalyzer {

    public static final String BOTTLENECK_SOURCE_READ = "SOURCE_READ";
    public static final String BOTTLENECK_LOOKUP = "LOOKUP";
    public static final String BOTTLENECK_TRANSFORM = "TRANSFORM";
    public static final String BOTTLENECK_TARGET_WRITE = "TARGET_WRITE";
    public static final String BOTTLENECK_TARGET_COMMIT = "TARGET_COMMIT";
    public static final String BOTTLENECK_BALANCED = "BALANCED";

    private static final double NS_PER_MS = 1_000_000.0;

    private PipelineBottleneckAnalyzer() {
    }

    @Data
    public static class PipelineProfileSummary {
        private long readMs;
        private long lookupMs;
        private long transformMs;
        private long writeMs;
        private long commitMs;
        private long wallClockMs;
        private long readStarveMs;
        private long writeBackpressureMs;
        private long readerBackpressureMs;
        private double readPct;
        private double lookupPct;
        private double transformPct;
        private double writePct;
        private double commitPct;
        private String primaryBottleneck;
        private String bottleneckLabel;
        private String summary;
        private List<String> prescriptions = new ArrayList<String>();
        private int shardCount;
        private Double skewRatio;
    }

    public static PipelineProfileSummary fromShard(ShardPipelineWorker.ShardMetrics m) {
        if (m == null) {
            return buildSummaryFromNanos(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0, null);
        }
        long readNs = Math.max(0L, m.readNs.get());
        long lookupNs = Math.max(0L, m.lookupNs.get());
        long transformNs = Math.max(0L, m.transformNs.get());
        long writeNs = Math.max(0L, m.writeExecNs.get());
        long commitNs = Math.max(0L, m.commitNs.get());
        long wallNs = resolveWallClockNs(m);
        long readStarveNs = Math.max(0L, m.readStarveNs.get());
        long writeBpNs = Math.max(0L, m.writeBackpressureNs.get());
        long readerBpNs = Math.max(0L, m.readerBackpressureNs.get());
        return buildSummaryFromNanos(readNs, lookupNs, transformNs, writeNs, commitNs,
                wallNs, readStarveNs, writeBpNs, readerBpNs, 1, null);
    }

    public static PipelineProfileSummary aggregateShards(Collection<ShardPipelineWorker.ShardMetrics> list) {
        if (list == null || list.isEmpty()) {
            return buildSummaryFromNanos(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0, null);
        }
        long readNs = 0L;
        long lookupNs = 0L;
        long transformNs = 0L;
        long writeNs = 0L;
        long commitNs = 0L;
        long readStarveNs = 0L;
        long writeBpNs = 0L;
        long readerBpNs = 0L;
        long maxWallNs = 0L;
        long sumWallNs = 0L;
        int count = 0;

        for (ShardPipelineWorker.ShardMetrics m : list) {
            if (m == null) {
                continue;
            }
            count++;
            readNs += Math.max(0L, m.readNs.get());
            lookupNs += Math.max(0L, m.lookupNs.get());
            transformNs += Math.max(0L, m.transformNs.get());
            writeNs += Math.max(0L, m.writeExecNs.get());
            commitNs += Math.max(0L, m.commitNs.get());
            readStarveNs += Math.max(0L, m.readStarveNs.get());
            writeBpNs += Math.max(0L, m.writeBackpressureNs.get());
            readerBpNs += Math.max(0L, m.readerBackpressureNs.get());
            long wNs = resolveWallClockNs(m);
            sumWallNs += wNs;
            if (wNs > maxWallNs) {
                maxWallNs = wNs;
            }
        }
        if (count == 0) {
            return buildSummaryFromNanos(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0, null);
        }
        Double skewRatio = null;
        if (count >= 2 && sumWallNs > 0L) {
            double avgWallNs = (double) sumWallNs / (double) count;
            if (avgWallNs > 0.0) {
                skewRatio = Double.valueOf(round2((double) maxWallNs / avgWallNs));
            }
        }
        return buildSummaryFromNanos(readNs, lookupNs, transformNs, writeNs, commitNs,
                maxWallNs, readStarveNs, writeBpNs, readerBpNs, count, skewRatio);
    }

    public static PipelineProfileSummary aggregateSummaries(List<PipelineProfileSummary> list) {
        if (list == null || list.isEmpty()) {
            return buildSummaryFromMillis(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0, null);
        }
        long readMs = 0L;
        long lookupMs = 0L;
        long transformMs = 0L;
        long writeMs = 0L;
        long commitMs = 0L;
        long readStarveMs = 0L;
        long writeBpMs = 0L;
        long readerBpMs = 0L;
        long maxWallMs = 0L;
        long sumWallMs = 0L;
        int totalShards = 0;
        int itemCount = 0;

        for (PipelineProfileSummary item : list) {
            if (item == null) {
                continue;
            }
            itemCount++;
            readMs += Math.max(0L, item.getReadMs());
            lookupMs += Math.max(0L, item.getLookupMs());
            transformMs += Math.max(0L, item.getTransformMs());
            writeMs += Math.max(0L, item.getWriteMs());
            commitMs += Math.max(0L, item.getCommitMs());
            readStarveMs += Math.max(0L, item.getReadStarveMs());
            writeBpMs += Math.max(0L, item.getWriteBackpressureMs());
            readerBpMs += Math.max(0L, item.getReaderBackpressureMs());
            long wMs = Math.max(0L, item.getWallClockMs());
            sumWallMs += wMs;
            if (wMs > maxWallMs) {
                maxWallMs = wMs;
            }
            totalShards += Math.max(1, item.getShardCount());
        }
        if (itemCount == 0) {
            return buildSummaryFromMillis(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0, null);
        }
        Double skewRatio = null;
        if (itemCount >= 2 && sumWallMs > 0L) {
            double avgWallMs = (double) sumWallMs / (double) itemCount;
            if (avgWallMs > 0.0) {
                skewRatio = Double.valueOf(round2((double) maxWallMs / avgWallMs));
            }
        }
        return buildSummaryFromMillis(readMs, lookupMs, transformMs, writeMs, commitMs,
                maxWallMs, readStarveMs, writeBpMs, readerBpMs, totalShards, skewRatio);
    }

    private static long resolveWallClockNs(ShardPipelineWorker.ShardMetrics m) {
        long wallNs = m.wallClockNs.get();
        if (wallNs > 0L) {
            return wallNs;
        }
        long startNs = m.startNanos;
        if (startNs > 0L) {
            return Math.max(0L, System.nanoTime() - startNs);
        }
        return 0L;
    }

    private static PipelineProfileSummary buildSummaryFromNanos(
            long readNs, long lookupNs, long transformNs, long writeNs, long commitNs,
            long wallNs, long readStarveNs, long writeBpNs, long readerBpNs,
            int shardCount, Double skewRatio) {
        PipelineProfileSummary s = new PipelineProfileSummary();
        s.setReadMs(nsToMs(readNs));
        s.setLookupMs(nsToMs(lookupNs));
        s.setTransformMs(nsToMs(transformNs));
        s.setWriteMs(nsToMs(writeNs));
        s.setCommitMs(nsToMs(commitNs));
        s.setWallClockMs(nsToMs(wallNs));
        s.setReadStarveMs(nsToMs(readStarveNs));
        s.setWriteBackpressureMs(nsToMs(writeBpNs));
        s.setReaderBackpressureMs(nsToMs(readerBpNs));
        s.setShardCount(shardCount);
        s.setSkewRatio(skewRatio);

        long totalNs = readNs + lookupNs + transformNs + writeNs + commitNs;
        populatePercentagesAndDiagnosis(s,
                (double) readNs, (double) lookupNs, (double) transformNs,
                (double) writeNs, (double) commitNs, (double) totalNs);
        return s;
    }

    private static PipelineProfileSummary buildSummaryFromMillis(
            long readMs, long lookupMs, long transformMs, long writeMs, long commitMs,
            long wallMs, long readStarveMs, long writeBpMs, long readerBpMs,
            int shardCount, Double skewRatio) {
        PipelineProfileSummary s = new PipelineProfileSummary();
        s.setReadMs(readMs);
        s.setLookupMs(lookupMs);
        s.setTransformMs(transformMs);
        s.setWriteMs(writeMs);
        s.setCommitMs(commitMs);
        s.setWallClockMs(wallMs);
        s.setReadStarveMs(readStarveMs);
        s.setWriteBackpressureMs(writeBpMs);
        s.setReaderBackpressureMs(readerBpMs);
        s.setShardCount(shardCount);
        s.setSkewRatio(skewRatio);

        long totalMs = readMs + lookupMs + transformMs + writeMs + commitMs;
        populatePercentagesAndDiagnosis(s,
                (double) readMs, (double) lookupMs, (double) transformMs,
                (double) writeMs, (double) commitMs, (double) totalMs);
        return s;
    }

    private static void populatePercentagesAndDiagnosis(
            PipelineProfileSummary s,
            double readVal, double lookupVal, double transformVal,
            double writeVal, double commitVal, double totalVal) {
        if (totalVal <= 0.0) {
            s.setReadPct(0.0);
            s.setLookupPct(0.0);
            s.setTransformPct(0.0);
            s.setWritePct(0.0);
            s.setCommitPct(0.0);
            s.setPrimaryBottleneck(BOTTLENECK_BALANCED);
            s.setBottleneckLabel(labelFor(BOTTLENECK_BALANCED));
            s.setSummary("暂无有效阶段耗时数据（任务可能尚未开始或处理 0 行）。");
            List<String> rx = new ArrayList<String>();
            rx.add("等待分片产生读写指标后再观察 5 段耗时占比与背压信号。");
            s.setPrescriptions(rx);
            return;
        }

        double[] pcts = new double[] {
                round1(readVal * 100.0 / totalVal),
                round1(lookupVal * 100.0 / totalVal),
                round1(transformVal * 100.0 / totalVal),
                round1(writeVal * 100.0 / totalVal),
                round1(commitVal * 100.0 / totalVal)
        };
        // Normalize minor rounding drift onto the largest bucket so 5 buckets sum cleanly to 100.0
        int maxIdx = 0;
        double sum = 0.0;
        for (int i = 0; i < pcts.length; i++) {
            sum += pcts[i];
            if (pcts[i] > pcts[maxIdx]) {
                maxIdx = i;
            }
        }
        double drift = round1(100.0 - sum);
        if (Math.abs(drift) > 0.0 && Math.abs(drift) <= 0.5 && pcts[maxIdx] + drift >= 0.0) {
            pcts[maxIdx] = round1(pcts[maxIdx] + drift);
        }

        s.setReadPct(pcts[0]);
        s.setLookupPct(pcts[1]);
        s.setTransformPct(pcts[2]);
        s.setWritePct(pcts[3]);
        s.setCommitPct(pcts[4]);

        String bottleneck = diagnoseBottleneck(s, pcts, maxIdx);
        s.setPrimaryBottleneck(bottleneck);
        s.setBottleneckLabel(labelFor(bottleneck));
        s.setSummary(buildSummarySentence(s, bottleneck, pcts[maxIdx]));
        s.setPrescriptions(buildPrescriptions(s, bottleneck));
    }

    private static String diagnoseBottleneck(PipelineProfileSummary s, double[] pcts, int maxIdx) {
        double readPct = pcts[0];
        double lookupPct = pcts[1];
        double transformPct = pcts[2];
        double writePct = pcts[3];
        double commitPct = pcts[4];
        double maxPct = pcts[maxIdx];
        long readStarveMs = s.getReadStarveMs();
        long writeBpMs = s.getWriteBackpressureMs();
        long readerBpMs = s.getReaderBackpressureMs();

        // 1. Cross-DB lookup dominance
        if (lookupPct >= 35.0 && maxIdx == 1) {
            return BOTTLENECK_LOOKUP;
        }
        // 2. Target commit / WAL fsync dominance
        if (commitPct >= 35.0 && maxIdx == 4) {
            return BOTTLENECK_TARGET_COMMIT;
        }
        // 3. Target write execution dominance
        if (writePct >= 35.0 && maxIdx == 3) {
            return BOTTLENECK_TARGET_WRITE;
        }
        // 4. Combined write + commit dominance confirmed by write backpressure
        if ((writePct + commitPct) >= 50.0 && writeBpMs > readStarveMs) {
            return commitPct > writePct ? BOTTLENECK_TARGET_COMMIT : BOTTLENECK_TARGET_WRITE;
        }
        // 5. Source read dominance, double-checked against reader backpressure referee
        if (readPct >= 40.0 && maxIdx == 0) {
            boolean strongDownstreamPressure = readerBpMs > 0L
                    && readerBpMs >= Math.max(50L, readStarveMs * 2L);
            if (strongDownstreamPressure) {
                if ((writePct + commitPct) >= 30.0) {
                    return commitPct > writePct ? BOTTLENECK_TARGET_COMMIT : BOTTLENECK_TARGET_WRITE;
                }
                if (lookupPct >= 25.0) {
                    return BOTTLENECK_LOOKUP;
                }
                if (transformPct >= 30.0) {
                    return BOTTLENECK_TRANSFORM;
                }
            }
            return BOTTLENECK_SOURCE_READ;
        }
        // 6. Transform CPU dominance
        if (transformPct >= 40.0 && maxIdx == 2) {
            return BOTTLENECK_TRANSFORM;
        }
        // 7. Generic dominance threshold
        if (maxPct >= 42.0) {
            return bottleneckByIndex(maxIdx);
        }
        // 8. Backpressure referee tie-breakers when stage shares are close
        if (readStarveMs > 0L && readStarveMs >= Math.max(writeBpMs, readerBpMs) * 2L && readPct >= 28.0) {
            return BOTTLENECK_SOURCE_READ;
        }
        if (writeBpMs > 0L && writeBpMs >= readStarveMs * 2L && (writePct + commitPct) >= 28.0) {
            return commitPct > writePct ? BOTTLENECK_TARGET_COMMIT : BOTTLENECK_TARGET_WRITE;
        }
        return BOTTLENECK_BALANCED;
    }

    private static String bottleneckByIndex(int idx) {
        switch (idx) {
            case 0: return BOTTLENECK_SOURCE_READ;
            case 1: return BOTTLENECK_LOOKUP;
            case 2: return BOTTLENECK_TRANSFORM;
            case 3: return BOTTLENECK_TARGET_WRITE;
            case 4: return BOTTLENECK_TARGET_COMMIT;
            default: return BOTTLENECK_BALANCED;
        }
    }

    public static String labelFor(String bottleneck) {
        if (BOTTLENECK_SOURCE_READ.equals(bottleneck)) return "源库读取瓶颈";
        if (BOTTLENECK_LOOKUP.equals(bottleneck)) return "跨库反查瓶颈";
        if (BOTTLENECK_TRANSFORM.equals(bottleneck)) return "规则转换瓶颈";
        if (BOTTLENECK_TARGET_WRITE.equals(bottleneck)) return "目标写入瓶颈";
        if (BOTTLENECK_TARGET_COMMIT.equals(bottleneck)) return "事务提交瓶颈";
        return "流水线均衡";
    }

    private static String buildSummarySentence(PipelineProfileSummary s, String bottleneck, double maxPct) {
        StringBuilder sb = new StringBuilder();
        if (BOTTLENECK_SOURCE_READ.equals(bottleneck)) {
            sb.append("源库查询与网络拉取占总耗时 ").append(s.getReadPct()).append("%");
            if (s.getReadStarveMs() > 0L) {
                sb.append("，转换线程空等队列 ").append(s.getReadStarveMs()).append(" ms");
            }
            sb.append("，读端为当前首要瓶颈。");
        } else if (BOTTLENECK_LOOKUP.equals(bottleneck)) {
            sb.append("跨库反查（targetSql/sourceSql/dbLookup）占总耗时 ").append(s.getLookupPct())
                    .append("%，主导了端到端流水线延迟。");
        } else if (BOTTLENECK_TRANSFORM.equals(bottleneck)) {
            sb.append("规则转换与表达式计算占总耗时 ").append(s.getTransformPct())
                    .append("%，CPU 规则计算成为当前主要瓶颈。");
        } else if (BOTTLENECK_TARGET_WRITE.equals(bottleneck)) {
            sb.append("目标库批量写入执行占总耗时 ").append(s.getWritePct()).append("%");
            if (s.getWriteBackpressureMs() > 0L) {
                sb.append("，写队列反压 ").append(s.getWriteBackpressureMs()).append(" ms");
            }
            sb.append("，目标写端为当前首要瓶颈。");
        } else if (BOTTLENECK_TARGET_COMMIT.equals(bottleneck)) {
            sb.append("目标库事务提交（WAL 刷盘/同步提交）占总耗时 ").append(s.getCommitPct())
                    .append("%，高频提交拖慢整体吞吐。");
        } else {
            sb.append("读、转、写各阶段耗时分布较均衡（最高单段占比 ").append(maxPct)
                    .append("%），未出现明显单点短板。");
        }
        if (s.getSkewRatio() != null && s.getSkewRatio().doubleValue() >= 1.8) {
            sb.append("另检测到分片数据倾斜（最大/均值=")
                    .append(s.getSkewRatio().doubleValue()).append("x）。");
        }
        return sb.toString();
    }

    private static List<String> buildPrescriptions(PipelineProfileSummary s, String bottleneck) {
        List<String> list = new ArrayList<String>(3);
        if (BOTTLENECK_SOURCE_READ.equals(bottleneck)) {
            list.add("适当调大分片并发数（parallelShards）与 JDBC fetchSize，并检查源表分片列与 WHERE 条件索引。");
            list.add("确认已启用列裁剪（Column Pruning）避免拉取无用大字段，或排查源库到迁移机的网络带宽/RTT。");
        } else if (BOTTLENECK_LOOKUP.equals(bottleneck)) {
            list.add("核查反查 SQL 关联字段是否已建索引，优先利用源库反查下推（LEFT JOIN）减少批查询往返。");
            list.add("适当调大小表预加载阈值（L1/L2 离堆缓存）或增大 lookupBatchSize 以降低数据库反查频次。");
        } else if (BOTTLENECK_TRANSFORM.equals(bottleneck)) {
            list.add("将高频简单规则改为直连或内置转换函数，以命中零脚本快路径（Zero-Aviator Fast Path）。");
            list.add("适当提高分片并发数，充分利用多核 CPU 并行执行数据转换。");
        } else if (BOTTLENECK_TARGET_WRITE.equals(bottleneck)) {
            list.add("优先选用原生高速写入模式（如 openGauss CopyIn 或批写），适当调大 batchSize 并开启异步写线程。");
            list.add("排查目标表是否存在过多二级索引、外键或触发器，大表迁移前可评估先迁数据后建非唯一索引。");
        } else if (BOTTLENECK_TARGET_COMMIT.equals(bottleneck)) {
            list.add("增大合批提交数（commitBatchCount）降低 COMMIT 频率，摊薄单次事务落盘开销。");
            list.add("若目标库为 openGauss/PostgreSQL，可在迁移窗口评估开启异步提交（synchronous_commit = off）。");
        } else {
            list.add("当前各阶段耗时较均衡；如需进一步提升总吞吐，可在连接池与数据库负载允许范围内小幅提高并发分片数。");
        }
        if (s.getSkewRatio() != null && s.getSkewRatio().doubleValue() >= 1.8 && list.size() < 3) {
            list.add("检测到分片执行不均（倾斜比 " + s.getSkewRatio().doubleValue()
                    + "x），建议改用分布更均匀的分片列以减少尾分片拖累。");
        }
        return list;
    }

    private static long nsToMs(long ns) {
        if (ns <= 0L) {
            return 0L;
        }
        return Math.round((double) ns / NS_PER_MS);
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
