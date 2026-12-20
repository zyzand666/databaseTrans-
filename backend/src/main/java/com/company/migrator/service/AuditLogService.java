package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.entity.MigAuditLog;
import com.company.migrator.mapper.MigAuditLogMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.PreDestroy;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Slf4j
@Service
public class AuditLogService {
    private static final int ASYNC_QUEUE_CAPACITY = 2048;

    private final MigAuditLogMapper auditLogMapper;
    private final ExecutorService asyncWriter;

    public AuditLogService(MigAuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
        final AtomicInteger threadSeq = new AtomicInteger(1);
        this.asyncWriter = new ThreadPoolExecutor(
                1,
                2,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(ASYNC_QUEUE_CAPACITY),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "audit-log-writer-" + threadSeq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new RejectedExecutionHandler() {
                    @Override
                    public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                        // Queue full or shutting down: fallback synchronously on caller thread
                        r.run();
                    }
                }
        );
    }

    @PreDestroy
    public void shutdown() {
        asyncWriter.shutdown();
        try {
            if (!asyncWriter.awaitTermination(5, TimeUnit.SECONDS)) {
                asyncWriter.shutdownNow();
            }
        } catch (InterruptedException e) {
            asyncWriter.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public void recordSuccess(String module, String action, String resourceName,
                              Long projectId, String detailText) {
        record(ClientIpUtil.getCurrentClientIp(), module, action, resourceName, projectId,
                detailText, "SUCCESS", null);
    }

    public void recordFailure(String module, String action, String resourceName,
                              Long projectId, String detailText, String errorMsg) {
        record(ClientIpUtil.getCurrentClientIp(), module, action, resourceName, projectId,
                detailText, "FAILED", errorMsg);
    }

    public void record(String clientIp, String module, String action, String resourceName,
                       Long projectId, String detailText, String status, String errorMsg) {
        final MigAuditLog row = new MigAuditLog();
        row.setClientIp(truncate(StringUtils.hasText(clientIp) ? clientIp : "UNKNOWN", 64));
        row.setModule(truncate(module, 32));
        row.setAction(truncate(action, 32));
        row.setResourceName(truncate(resourceName, 256));
        row.setProjectId(projectId);
        row.setDetailText(truncate(detailText, 2000));
        row.setStatus(truncate(StringUtils.hasText(status) ? status : "SUCCESS", 16));
        row.setErrorMsg(truncate(errorMsg, 1000));
        row.setCreatedAt(LocalDateTime.now());
        try {
            asyncWriter.execute(new Runnable() {
                @Override
                public void run() {
                    insertQuietly(row);
                }
            });
        } catch (RejectedExecutionException rex) {
            insertQuietly(row);
        }
    }

    private void insertQuietly(MigAuditLog row) {
        try {
            auditLogMapper.insert(row);
        } catch (Exception e) {
            log.warn("写入操作审计日志失败 (不影响主业务): {}", e.getMessage());
        }
    }

    public AuditPageResult pageLogs(String clientIp, String module, String action,
                                    String keyword, int page, int pageSize) {
        return pageLogs(clientIp, module, action, null, keyword, page, pageSize);
    }

    public AuditPageResult pageLogs(String clientIp, String module, String action,
                                    String status, String keyword, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(200, Math.max(1, pageSize));
        LambdaQueryWrapper<MigAuditLog> qw = new LambdaQueryWrapper<MigAuditLog>();
        if (StringUtils.hasText(clientIp)) {
            qw.likeRight(MigAuditLog::getClientIp, clientIp.trim());
        }
        if (StringUtils.hasText(module)) {
            qw.eq(MigAuditLog::getModule, module.trim());
        }
        if (StringUtils.hasText(action)) {
            qw.eq(MigAuditLog::getAction, action.trim());
        }
        if (StringUtils.hasText(status)) {
            qw.eq(MigAuditLog::getStatus, status.trim().toUpperCase());
        }
        if (StringUtils.hasText(keyword)) {
            String kw = keyword.trim();
            qw.and(w -> w.like(MigAuditLog::getResourceName, kw)
                    .or().like(MigAuditLog::getDetailText, kw)
                    .or().like(MigAuditLog::getClientIp, kw));
        }
        qw.orderByDesc(MigAuditLog::getCreatedAt).orderByDesc(MigAuditLog::getId);

        Page<MigAuditLog> mpPage = auditLogMapper.selectPage(new Page<MigAuditLog>(safePage, safeSize), qw);
        AuditPageResult res = new AuditPageResult();
        res.setRecords(mpPage.getRecords());
        res.setTotal(mpPage.getTotal());
        res.setPage(safePage);
        res.setPageSize(safeSize);
        return res;
    }

    private String truncate(String s, int maxLen) {
        if (s == null) {
            return null;
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    @Data
    public static class AuditPageResult {
        private List<MigAuditLog> records;
        private long total;
        private int page;
        private int pageSize;
    }
}
