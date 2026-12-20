package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.entity.MigPreimportJob;
import com.company.migrator.preimport.PreImportService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Data;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class PreImportController {
    private final PreImportService preImportService;
    private final ScheduledExecutorService scheduler;

    public PreImportController(PreImportService preImportService,
                               @Qualifier("controlPlaneScheduler") ScheduledExecutorService scheduler) {
        this.preImportService = preImportService;
        this.scheduler = scheduler;
    }

    @GetMapping("/api/projects/{projectId}/preimport")
    public Result<List<MigPreimportJob>> list(@PathVariable Long projectId) {
        return Result.ok(preImportService.listByProject(projectId));
    }

    @PostMapping("/api/projects/{projectId}/preimport")
    public Result<MigPreimportJob> start(@PathVariable Long projectId,
                                         @RequestBody PreImportService.PreImportStartReq req) {
        return Result.ok(preImportService.start(projectId, req));
    }

    @GetMapping("/api/preimport/{jobId}")
    public Result<MigPreimportJob> detail(@PathVariable Long jobId) {
        return Result.ok(preImportService.getById(jobId));
    }

    @GetMapping("/api/preimport/{jobId}/logs")
    public Result<List<String>> logs(@PathVariable Long jobId) {
        return Result.ok(preImportService.getLogs(jobId));
    }

    @GetMapping(value = "/api/preimport/{jobId}/logs/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamLogs(@PathVariable final Long jobId) {
        final SseEmitter emitter = new SseEmitter(300_000L);
        final AtomicInteger sentCount = new AtomicInteger(0);
        final AtomicInteger ticks = new AtomicInteger(0);
        final AtomicReference<ScheduledFuture<?>> futureRef = new AtomicReference<ScheduledFuture<?>>();

        Runnable cancelTask = new Runnable() {
            @Override
            public void run() {
                ScheduledFuture<?> f = futureRef.getAndSet(null);
                if (f != null) {
                    f.cancel(false);
                }
            }
        };
        emitter.onCompletion(cancelTask);
        emitter.onTimeout(cancelTask);
        emitter.onError(ex -> cancelTask.run());

        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                try {
                    if (ticks.incrementAndGet() > 300) {
                        cancelTask.run();
                        emitter.complete();
                        return;
                    }
                    List<String> allLogs = preImportService.getLogsFromMemoryOrDisk(jobId);
                    int prev = sentCount.get();
                    boolean active = preImportService.isJobRunningInMemory(jobId);
                    MigPreimportJob job = active ? null : preImportService.getById(jobId);
                    String status = active ? "RUNNING" : (job != null ? job.getStatus() : "FAILED");

                    if (allLogs.size() > prev) {
                        List<String> delta = new java.util.ArrayList<String>(allLogs.subList(prev, allLogs.size()));
                        sentCount.set(allLogs.size());
                        Map<String, Object> payload = new HashMap<String, Object>();
                        payload.put("status", status);
                        payload.put("lines", delta);
                        emitter.send(SseEmitter.event().name("log").data(payload));
                    }
                    if (!active && !"RUNNING".equals(status) && !"PENDING".equals(status)) {
                        Map<String, Object> done = new HashMap<String, Object>();
                        done.put("status", status);
                        done.put("errorMsg", job != null ? job.getErrorMsg() : null);
                        emitter.send(SseEmitter.event().name("done").data(done));
                        cancelTask.run();
                        emitter.complete();
                    }
                } catch (Exception e) {
                    cancelTask.run();
                    try {
                        emitter.completeWithError(e);
                    } catch (Exception ignored) {
                    }
                }
            }
        }, 0L, 1000L, TimeUnit.MILLISECONDS);
        futureRef.set(future);
        return emitter;
    }

    @PostMapping("/api/preimport/{jobId}/cancel")
    public Result<Void> cancel(@PathVariable Long jobId) {
        preImportService.cancel(jobId);
        return Result.ok();
    }

    @PostMapping("/api/preimport/{jobId}/cleanup-tables")
    public Result<PreImportService.CleanupResult> cleanupTables(@PathVariable Long jobId,
                                                                @RequestBody CleanupTablesReq req) {
        return Result.ok(preImportService.cleanupTables(jobId, req.getTables()));
    }

    @Data
    public static class CleanupTablesReq {
        private List<String> tables;
    }
}
