package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.entity.MigAuditLog;
import com.company.migrator.mapper.MigAuditLogMapper;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Slf4j
@Service
public class AuditLogService {
    private static final int ASYNC_QUEUE_CAPACITY = 2048;
    private static final DateTimeFormatter FMT_SPACE_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FMT_ISO_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final DateTimeFormatter FMT_DATE_ONLY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final Set<String> BACKUP_TRIGGER_MODULES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("JOB", "PROJECT", "DATASOURCE", "DICT", "BATCH", "WATERMARK", "META_STORE")));
    private static final Set<String> BACKUP_SKIP_ACTIONS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("POST_SQL_VALIDATE")));

    private final MigAuditLogMapper auditLogMapper;
    private final ExecutorService asyncWriter;

    @Autowired(required = false)
    private ObjectProvider<MetaBackupService> metaBackupServiceProvider;

    @Autowired(required = false)
    private AuditOperatorDirectoryService operatorDirectoryService;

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
        String normalizedAction = action != null ? action.trim().toUpperCase(Locale.ROOT) : "";
        if (module != null && BACKUP_TRIGGER_MODULES.contains(module.trim().toUpperCase(Locale.ROOT))
                && !BACKUP_SKIP_ACTIONS.contains(normalizedAction)
                && metaBackupServiceProvider != null) {
            try {
                MetaBackupService backupSvc = metaBackupServiceProvider.getIfAvailable();
                if (backupSvc != null) {
                    String reason = module.trim().toUpperCase(Locale.ROOT)
                            + "/" + (action != null ? action.trim().toUpperCase(Locale.ROOT) : "CHANGE")
                            + (StringUtils.hasText(resourceName) ? (" · " + resourceName.trim()) : "");
                    backupSvc.notifyConfigChanged(reason);
                }
            } catch (Throwable ignored) {
            }
        }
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
        return pageLogs(clientIp, module, action, null, keyword, null, null, page, pageSize);
    }

    public AuditPageResult pageLogs(String clientIp, String module, String action,
                                    String status, String keyword, int page, int pageSize) {
        return pageLogs(clientIp, module, action, status, keyword, null, null, page, pageSize);
    }

    public AuditPageResult pageLogs(String clientIp, String module, String action,
                                    String status, String keyword,
                                    String startTime, String endTime,
                                    int page, int pageSize) {
        int safePage = Math.min(100000, Math.max(1, page));
        int safeSize = Math.min(200, Math.max(1, pageSize));
        LambdaQueryWrapper<MigAuditLog> qw = new LambdaQueryWrapper<MigAuditLog>();
        if (StringUtils.hasText(clientIp)) {
            String ipTrim = clientIp.trim();
            String ipPrefix = escapeLikePattern(ipTrim) + "%";
            List<String> matchedIps = findIpsByOperatorName(ipTrim);
            if (matchedIps.isEmpty()) {
                qw.apply("client_ip LIKE {0} ESCAPE '!'", ipPrefix);
            } else {
                qw.and(w -> {
                    w.apply("client_ip LIKE {0} ESCAPE '!'", ipPrefix);
                    appendInChunks(w, matchedIps);
                });
            }
        }
        if (StringUtils.hasText(module)) {
            qw.eq(MigAuditLog::getModule, module.trim().toUpperCase(Locale.ROOT));
        }
        if (StringUtils.hasText(action)) {
            qw.apply("UPPER(action) = {0}", action.trim().toUpperCase(Locale.ROOT));
        }
        if (StringUtils.hasText(status)) {
            qw.eq(MigAuditLog::getStatus, status.trim().toUpperCase(Locale.ROOT));
        }
        LocalDateTime startDt = parseQueryDateTime(startTime, false);
        LocalDateTime endDt = parseQueryDateTime(endTime, true);
        if (startDt != null) {
            qw.ge(MigAuditLog::getCreatedAt, startDt);
        }
        if (endDt != null) {
            qw.le(MigAuditLog::getCreatedAt, endDt);
        }
        if (StringUtils.hasText(keyword)) {
            String kwTrim = keyword.trim();
            String kwPattern = "%" + escapeLikePattern(kwTrim) + "%";
            String kwUpperPattern = "%" + escapeLikePattern(kwTrim.toUpperCase(Locale.ROOT)) + "%";
            List<String> matchedIps = findIpsByOperatorName(kwTrim);
            qw.and(w -> {
                w.apply("UPPER(resource_name) LIKE {0} ESCAPE '!'", kwUpperPattern)
                        .or().apply("detail_text LIKE {0} ESCAPE '!'", kwPattern)
                        .or().apply("UPPER(client_ip) LIKE {0} ESCAPE '!'", kwUpperPattern)
                        .or().apply("error_msg LIKE {0} ESCAPE '!'", kwPattern);
                if (!matchedIps.isEmpty()) {
                    appendInChunks(w, matchedIps);
                }
            });
        }
        qw.orderByDesc(MigAuditLog::getCreatedAt).orderByDesc(MigAuditLog::getId);

        Page<MigAuditLog> mpPage = auditLogMapper.selectPage(new Page<MigAuditLog>(safePage, safeSize), qw);
        List<MigAuditLog> records = mpPage.getRecords();
        enrichOperatorNames(records);
        AuditPageResult res = new AuditPageResult();
        res.setRecords(records);
        res.setTotal(mpPage.getTotal());
        res.setPage(safePage);
        res.setPageSize(safeSize);
        return res;
    }

    private List<String> findIpsByOperatorName(String keyword) {
        if (operatorDirectoryService == null || !StringUtils.hasText(keyword)) {
            return Collections.emptyList();
        }
        List<String> raw = operatorDirectoryService.findIpsByNameKeyword(keyword);
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> expanded = new LinkedHashSet<String>();
        for (String ip : raw) {
            if (!StringUtils.hasText(ip)) {
                continue;
            }
            expanded.add(ip);
            if ("127.0.0.1".equals(ip)) {
                expanded.add("::1");
                expanded.add("0:0:0:0:0:0:0:1");
            }
        }
        return new ArrayList<String>(expanded);
    }

    private void appendInChunks(LambdaQueryWrapper<MigAuditLog> wrapper, List<String> ips) {
        final int chunkSize = 500;
        for (int i = 0; i < ips.size(); i += chunkSize) {
            List<String> slice = ips.subList(i, Math.min(i + chunkSize, ips.size()));
            wrapper.or().in(MigAuditLog::getClientIp, slice);
        }
    }

    private void enrichOperatorNames(List<MigAuditLog> records) {
        if (operatorDirectoryService == null || records == null || records.isEmpty()) {
            return;
        }
        for (MigAuditLog row : records) {
            if (row != null && StringUtils.hasText(row.getClientIp())) {
                row.setOperatorName(operatorDirectoryService.resolveName(row.getClientIp()));
            }
        }
    }

    public List<String> listDistinctActions(String module) {
        QueryWrapper<MigAuditLog> qw = new QueryWrapper<MigAuditLog>();
        qw.select("DISTINCT action");
        if (StringUtils.hasText(module)) {
            qw.eq("module", module.trim().toUpperCase(Locale.ROOT));
        }
        qw.isNotNull("action");
        qw.orderByAsc("action");
        List<Object> raw = auditLogMapper.selectObjs(qw);
        Set<String> seen = new LinkedHashSet<String>();
        if (raw != null) {
            for (Object item : raw) {
                if (item == null) {
                    continue;
                }
                String s = item.toString().trim().toUpperCase(Locale.ROOT);
                if (!s.isEmpty()) {
                    seen.add(s);
                }
            }
        }
        return new ArrayList<String>(seen);
    }

    private static String escapeLikePattern(String raw) {
        return raw.replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
    }

    private static LocalDateTime parseQueryDateTime(String raw, boolean isEnd) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String s = raw.trim();
        if (s.length() > 19 && s.charAt(10) == 'T') {
            try {
                return LocalDateTime.parse(s, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            } catch (DateTimeParseException ignored) {
            }
            try {
                return OffsetDateTime.parse(s).toLocalDateTime();
            } catch (DateTimeParseException ignored) {
            }
        }
        if (s.length() > 19 && s.charAt(10) == ' ') {
            try {
                return LocalDateTime.parse(s.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            } catch (DateTimeParseException ignored) {
            }
        }
        try {
            return LocalDateTime.parse(s, FMT_SPACE_SEC);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(s, FMT_ISO_SEC);
        } catch (DateTimeParseException ignored) {
        }
        try {
            LocalDate date = LocalDate.parse(s, FMT_DATE_ONLY);
            return isEnd ? date.atTime(23, 59, 59) : date.atStartOfDay();
        } catch (DateTimeParseException ignored) {
        }
        throw new BizException(ErrorCode.INVALID_PARAM,
                "时间参数格式不正确（支持 yyyy-MM-dd HH:mm:ss、yyyy-MM-dd'T'HH:mm:ss 或 yyyy-MM-dd）");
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
