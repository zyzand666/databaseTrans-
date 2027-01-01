package com.company.migrator.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.Result;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.entity.MigExecBatch;
import com.company.migrator.entity.MigExecJobRun;
import com.company.migrator.entity.MigExecShard;
import com.company.migrator.mapper.MigExecBatchMapper;
import com.company.migrator.mapper.MigExecJobRunMapper;
import com.company.migrator.mapper.MigExecShardMapper;
import com.company.migrator.service.AuditLogService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.PreDestroy;
import lombok.Data;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class BatchController {
    private static final int BATCH_LIST_LIMIT = 200;
    private static final int SHARD_ERR_PREVIEW_MAX = 240;
    private static final int SSE_MAX_TICKS = 600;

    private final BatchOrchestrator orchestrator;
    private final MigExecBatchMapper batchMapper;
    private final MigExecJobRunMapper jobRunMapper;
    private final MigExecShardMapper shardMapper;
    private final AuditLogService auditLogService;
    private final ScheduledExecutorService sseScheduler = Executors.newScheduledThreadPool(4, new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "batch-sse-metrics-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    @PreDestroy
    public void shutdownSseScheduler() {
        sseScheduler.shutdownNow();
    }

    public BatchController(BatchOrchestrator orchestrator,
                           MigExecBatchMapper batchMapper,
                           MigExecJobRunMapper jobRunMapper,
                           MigExecShardMapper shardMapper,
                           AuditLogService auditLogService) {
        this.orchestrator = orchestrator;
        this.batchMapper = batchMapper;
        this.jobRunMapper = jobRunMapper;
        this.shardMapper = shardMapper;
        this.auditLogService = auditLogService;
    }

    @GetMapping("/api/projects/{projectId}/batches")
    public Result<List<MigExecBatch>> listByProject(
            @PathVariable Long projectId,
            @RequestParam(required = false) Integer limit) {
        int pageSize = (limit != null && limit.intValue() > 0)
                ? Math.min(BATCH_LIST_LIMIT, Math.max(1, limit.intValue()))
                : BATCH_LIST_LIMIT;
        Page<MigExecBatch> page = new Page<MigExecBatch>(1, pageSize, false);
        LambdaQueryWrapper<MigExecBatch> qw = new LambdaQueryWrapper<MigExecBatch>()
                .select(MigExecBatch.class, info ->
                        !"selected_jobs_json".equalsIgnoreCase(info.getColumn())
                                && !"idmap_dir".equalsIgnoreCase(info.getColumn()))
                .eq(MigExecBatch::getProjectId, projectId)
                .orderByDesc(MigExecBatch::getCreatedAt);
        return Result.ok(batchMapper.selectPage(page, qw).getRecords());
    }

    @PostMapping("/api/projects/{projectId}/batches")
    public Result<MigExecBatch> start(@PathVariable Long projectId,
                                      @RequestBody(required = false) StartBatchReq req) {
        List<Long> jobIds = req != null ? req.getSelectedJobIds() : null;
        MigExecBatch batch = orchestrator.startBatch(projectId, jobIds, true);
        String scope = (jobIds == null || jobIds.isEmpty())
                ? "全量启用任务"
                : ("自选 " + jobIds.size() + " 个任务");
        auditLogService.recordSuccess("BATCH", "START", batch.getBatchNo(), projectId,
                String.format("启动迁移批次 %s (%s)", batch.getBatchNo(), scope));
        return Result.ok(batch);
    }

    @GetMapping("/api/batches/{batchId}")
    public Result<Map<String, Object>> detail(@PathVariable Long batchId) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        List<MigExecJobRun> jobRuns = jobRunMapper.selectList(
                new LambdaQueryWrapper<MigExecJobRun>()
                        .select(MigExecJobRun.class, info -> !"dsl_snapshot_json".equalsIgnoreCase(info.getColumn()))
                        .eq(MigExecJobRun::getBatchId, batchId)
                        .orderByAsc(MigExecJobRun::getId));
        List<MigExecShard> allShards = shardMapper.selectList(
                new LambdaQueryWrapper<MigExecShard>()
                        .select(MigExecShard.class, info ->
                                !"split_range_json".equalsIgnoreCase(info.getColumn())
                                        && !"id_block_json".equalsIgnoreCase(info.getColumn()))
                        .eq(MigExecShard::getBatchId, batchId)
                        .orderByAsc(MigExecShard::getJobRunId, MigExecShard::getShardIndex));

        Map<String, List<MigExecShard>> shardsByJobRun = new LinkedHashMap<String, List<MigExecShard>>();
        for (MigExecShard s : allShards) {
            if (s.getErrorMsg() != null && s.getErrorMsg().length() > SHARD_ERR_PREVIEW_MAX) {
                s.setErrorMsg(s.getErrorMsg().substring(0, SHARD_ERR_PREVIEW_MAX) + "...");
            }
            String key = String.valueOf(s.getJobRunId());
            shardsByJobRun.computeIfAbsent(key, k -> new ArrayList<MigExecShard>()).add(s);
        }

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("batch", batch);
        data.put("jobRuns", jobRuns);
        data.put("shardsByJobRun", shardsByJobRun);
        data.put("liveMetrics", orchestrator.getLiveMetrics(batch));
        return Result.ok(data);
    }

    @GetMapping("/api/shards/{shardId}")
    public Result<MigExecShard> shardDetail(@PathVariable Long shardId) {
        MigExecShard shard = shardMapper.selectById(shardId);
        if (shard == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "分片记录不存在: " + shardId);
        }
        return Result.ok(shard);
    }

    @PostMapping("/api/batches/{batchId}/pause")
    public Result<Void> pause(@PathVariable Long batchId) {
        MigExecBatch b = batchMapper.selectById(batchId);
        if (b == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        orchestrator.pauseBatch(batchId);
        auditLogService.recordSuccess("BATCH", "PAUSE", b.getBatchNo(),
                b.getProjectId(), "暂停迁移批次 " + b.getBatchNo() + " (ID=" + batchId + ")");
        return Result.ok();
    }

    @PostMapping("/api/batches/{batchId}/resume")
    public Result<MigExecBatch> resume(@PathVariable Long batchId) {
        MigExecBatch b = orchestrator.resumeBatch(batchId, true);
        auditLogService.recordSuccess("BATCH", "RESUME", b.getBatchNo(), b.getProjectId(),
                "断点续传恢复迁移批次 " + b.getBatchNo());
        return Result.ok(b);
    }

    @PostMapping("/api/batches/{batchId}/cancel")
    public Result<Void> cancel(@PathVariable Long batchId) {
        MigExecBatch b = batchMapper.selectById(batchId);
        if (b == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        orchestrator.cancelBatch(batchId);
        auditLogService.recordSuccess("BATCH", "CANCEL", b.getBatchNo(),
                b.getProjectId(), "取消迁移批次 " + b.getBatchNo() + " (ID=" + batchId + ")");
        return Result.ok();
    }

    @GetMapping("/api/batches/{batchId}/metrics/stream")
    public SseEmitter streamMetrics(@PathVariable Long batchId,
                                    @RequestHeader(value = "Accept", required = false) String accept) {
        MigExecBatch batch = batchMapper.selectById(batchId);
        if (batch == null) {
            String lowerAccept = accept != null ? accept.toLowerCase() : "";
            boolean sseOnlyAccept = lowerAccept.contains(MediaType.TEXT_EVENT_STREAM_VALUE)
                    && !lowerAccept.contains(MediaType.APPLICATION_JSON_VALUE)
                    && !lowerAccept.contains("*/*");
            if (sseOnlyAccept) {
                SseEmitter errEmitter = new SseEmitter(5_000L);
                try {
                    errEmitter.send(SseEmitter.event()
                            .name("error")
                            .data(Result.fail(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId),
                                    MediaType.APPLICATION_JSON));
                } catch (IOException ignored) {
                }
                errEmitter.complete();
                return errEmitter;
            }
            throw new BizException(ErrorCode.NOT_FOUND, "迁移批次不存在: " + batchId);
        }
        final SseEmitter emitter = new SseEmitter(600_000L);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicInteger ticks = new AtomicInteger(0);
        final AtomicReference<ScheduledFuture<?>> futureRef = new AtomicReference<ScheduledFuture<?>>();

        final Runnable cancelTask = new Runnable() {
            @Override
            public void run() {
                closed.set(true);
                ScheduledFuture<?> f = futureRef.get();
                if (f != null) {
                    f.cancel(false);
                }
            }
        };

        emitter.onCompletion(cancelTask);
        emitter.onTimeout(new Runnable() {
            @Override
            public void run() {
                cancelTask.run();
                emitter.complete();
            }
        });
        emitter.onError(ex -> cancelTask.run());

        ScheduledFuture<?> future = sseScheduler.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                if (closed.get()) {
                    cancelTask.run();
                    return;
                }
                try {
                    int tick = ticks.incrementAndGet();
                    BatchOrchestrator.LiveBatchMetrics metrics = orchestrator.getLiveMetrics(batchId);
                    emitter.send(SseEmitter.event().name("metrics").data(metrics));
                    String st = metrics.getStatus();
                    if (st != null && !"RUNNING".equals(st) && !"PENDING".equals(st)) {
                        emitter.send(SseEmitter.event().name("done").data(metrics));
                        if (closed.compareAndSet(false, true)) {
                            cancelTask.run();
                            emitter.complete();
                        }
                        return;
                    }
                    if (tick >= SSE_MAX_TICKS) {
                        if (closed.compareAndSet(false, true)) {
                            cancelTask.run();
                            emitter.complete();
                        }
                    }
                } catch (IOException ioEx) {
                    // Client disconnected cleanly
                    if (closed.compareAndSet(false, true)) {
                        cancelTask.run();
                        emitter.complete();
                    }
                } catch (Exception e) {
                    if (closed.compareAndSet(false, true)) {
                        cancelTask.run();
                        emitter.completeWithError(e);
                    }
                }
            }
        }, 0L, 1L, TimeUnit.SECONDS);

        futureRef.set(future);
        if (closed.get()) {
            future.cancel(false);
        }
        return emitter;
    }

    @Data
    public static class StartBatchReq {
        private List<Long> selectedJobIds;
    }
}
