package com.company.migrator.preimport;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigPreimportJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigPreimportJobMapper;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.ProjectService;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Pluggable Pre-Import service supporting BYPASS schema binding, local Oracle impdp,
 * remote SSH impdp, live log tailing, cancellation, and low-privilege table cleanup.
 */
@Service
public class PreImportService {
    private static final Logger log = LoggerFactory.getLogger(PreImportService.class);
    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z0-9_$.#-]{1,128}$");
    // Allow % for Oracle Data Pump parallel wildcard dumpfiles such as exp_%U.dmp
    private static final Pattern SAFE_PATH = Pattern.compile("^[A-Za-z0-9_./:%\\\\-]{1,256}$");
    private static final int MAX_MEMORY_LOG_LINES = 5000;

    private final MigPreimportJobMapper mapper;
    private final ProjectService projectService;
    private final DatasourceService datasourceService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final AesGcmCryptoUtil cryptoUtil;
    private final WorkDirManager workDirManager;
    private final ObjectMapper objectMapper;

    private final ExecutorService executor;
    private final Map<Long, RunningHandle> runningHandles = new ConcurrentHashMap<Long, RunningHandle>();
    private final Map<Long, Deque<String>> logBuffers = new ConcurrentHashMap<Long, Deque<String>>();
    private final Map<Long, BufferedWriter> activeLogWriters = new ConcurrentHashMap<Long, BufferedWriter>();

    public PreImportService(MigPreimportJobMapper mapper,
                            ProjectService projectService,
                            DatasourceService datasourceService,
                            DynamicDataSourceManager dsManager,
                            DialectRegistry dialectRegistry,
                            AesGcmCryptoUtil cryptoUtil,
                            WorkDirManager workDirManager,
                            ObjectMapper objectMapper,
                            @org.springframework.beans.factory.annotation.Qualifier("controlPlaneIoExecutor") ExecutorService executor) {
        this.mapper = mapper;
        this.projectService = projectService;
        this.datasourceService = datasourceService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.cryptoUtil = cryptoUtil;
        this.workDirManager = workDirManager;
        this.objectMapper = objectMapper;
        this.executor = executor;
    }

    public boolean isJobRunningInMemory(Long jobId) {
        return jobId != null && runningHandles.containsKey(jobId);
    }

    public List<String> getLogsFromMemoryOrDisk(Long jobId) {
        return getLogs(jobId);
    }

    public List<MigPreimportJob> listByProject(Long projectId) {
        return mapper.selectList(new LambdaQueryWrapper<MigPreimportJob>()
                .eq(MigPreimportJob::getProjectId, projectId)
                .orderByDesc(MigPreimportJob::getCreatedAt));
    }

    public MigPreimportJob getById(Long jobId) {
        MigPreimportJob job = mapper.selectById(jobId);
        if (job == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "前置导入任务不存在: " + jobId);
        }
        return job;
    }

    public MigPreimportJob start(Long projectId, PreImportStartReq req) {
        MigProject project = projectService.getById(projectId);
        Long dsId = req.getDatasourceId() != null ? req.getDatasourceId() : project.getSourceDsId();
        MigDatasource ds = datasourceService.getEntityRaw(dsId);

        String importType = req.getImportType() != null ? req.getImportType().trim().toUpperCase() : "BYPASS";
        String targetSchema = (req.getTargetSchema() != null && !req.getTargetSchema().trim().isEmpty())
                ? req.getTargetSchema().trim() : project.getSourceSchema();
        validateIdentifier("targetSchema", targetSchema);

        MigPreimportJob job = new MigPreimportJob();
        job.setProjectId(projectId);
        job.setDatasourceId(dsId);
        job.setImportType(importType);
        job.setFilePath(req.getFilePath());
        job.setTargetSchema(targetSchema);
        try {
            // Never persist plaintext SSH password into migzyz_preimport_job.params_json
            String savedPwd = req.getSshPassword();
            if (savedPwd != null && !savedPwd.isEmpty()) {
                req.setSshPassword("******");
            }
            job.setParamsJson(objectMapper.writeValueAsString(req));
            req.setSshPassword(savedPwd);
        } catch (Exception ignored) {
        }
        job.setStatus("PENDING");
        job.setCreatedAt(LocalDateTime.now());
        mapper.insert(job);

        Path logFile = workDirManager.getWorkDir().resolve("logs").resolve("preimport_" + job.getId() + ".log");
        job.setLogFilePath(logFile.toAbsolutePath().toString());
        logBuffers.put(job.getId(), new ArrayDeque<String>(256));

        if ("BYPASS".equals(importType)) {
            job.setRenderedCmd("BYPASS -> 绑定已有源端 Schema: " + targetSchema);
            job.setStartTime(LocalDateTime.now());
            job.setEndTime(LocalDateTime.now());
            job.setStatus("SUCCESS");
            mapper.updateById(job);
            appendLog(job.getId(), logFile, "[INFO] 已采用旁路直连模式，直接绑定已有中转/源端 Schema: " + targetSchema);
            return job;
        }

        List<String> cmdArgs = buildImpdpArgs(ds, req, targetSchema, false);
        List<String> maskedArgs = buildImpdpArgs(ds, req, targetSchema, true);
        job.setRenderedCmd(joinArgs(maskedArgs));
        job.setStatus("RUNNING");
        job.setStartTime(LocalDateTime.now());
        mapper.updateById(job);

        RunningHandle handle = new RunningHandle();
        runningHandles.put(job.getId(), handle);
        executor.submit(() -> executeImport(job, ds, req, cmdArgs, logFile, handle));
        return job;
    }

    public void cancel(Long jobId) {
        MigPreimportJob job = getById(jobId);
        RunningHandle handle = runningHandles.get(jobId);
        if (handle != null) {
            handle.cancelled = true;
            if (handle.process != null) {
                handle.process.destroyForcibly();
            }
            if (handle.sshChannel != null) {
                handle.sshChannel.disconnect();
            }
            if (handle.sshSession != null) {
                handle.sshSession.disconnect();
            }
        }
        if ("RUNNING".equals(job.getStatus()) || "PENDING".equals(job.getStatus())) {
            job.setStatus("CANCELLED");
            job.setEndTime(LocalDateTime.now());
            mapper.updateById(job);
        }
    }

    public List<String> getLogs(Long jobId) {
        Deque<String> mem = logBuffers.get(jobId);
        if (mem != null) {
            synchronized (mem) {
                if (!mem.isEmpty()) {
                    return new ArrayList<String>(mem);
                }
            }
        }
        MigPreimportJob job = getById(jobId);
        if (job.getLogFilePath() != null) {
            Path p = java.nio.file.Paths.get(job.getLogFilePath());
            if (Files.exists(p)) {
                try {
                    return Files.readAllLines(p, StandardCharsets.UTF_8);
                } catch (Exception ignored) {
                }
            }
        }
        return Collections.emptyList();
    }

    /**
     * Low-privilege table cleanup: drops only explicitly selected tables inside the staging schema (never drops schema/user).
     */
    public CleanupResult cleanupTables(Long jobId, List<String> tables) {
        MigPreimportJob job = getById(jobId);
        if (tables == null || tables.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择一张需要清理的表");
        }
        MigDatasource ds = datasourceService.getEntityRaw(job.getDatasourceId());
        DbDialect dialect = dialectRegistry.get(ds.getDbType());
        CleanupResult res = new CleanupResult();
        try (Connection conn = dsManager.getConnection(ds); Statement st = conn.createStatement()) {
            for (String tbl : tables) {
                validateIdentifier("table", tbl);
                String qualified = dialect.sqlQuoter().qualifyTable(job.getTargetSchema(), tbl);
                try {
                    st.execute("DROP TABLE " + qualified);
                    res.getDropped().add(tbl);
                } catch (Exception ex) {
                    res.getFailed().add(tbl + ": " + ex.getMessage());
                }
            }
        } catch (Exception e) {
            throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "清理表失败: " + e.getMessage(), e);
        }
        return res;
    }

    private void executeImport(MigPreimportJob job, MigDatasource ds, PreImportStartReq req,
                               List<String> cmdArgs, Path logFile, RunningHandle handle) {
        try {
            appendLog(job.getId(), logFile, "[INFO] 启动前置导入任务: " + job.getImportType());
            appendLog(job.getId(), logFile, "[CMD] " + job.getRenderedCmd());
            int exitCode;
            if ("ORACLE_IMPDP_SSH".equals(job.getImportType())) {
                exitCode = runRemoteSsh(job.getId(), req, cmdArgs, logFile, handle);
            } else {
                exitCode = runLocalProcess(job.getId(), cmdArgs, logFile, handle);
            }
            if (handle.cancelled) {
                job.setStatus("CANCELLED");
                appendLog(job.getId(), logFile, "[WARN] 任务已被用户取消");
            } else if (exitCode == 0) {
                job.setStatus("SUCCESS");
                appendLog(job.getId(), logFile, "[INFO] 前置导入执行成功 (exitCode=0)");
            } else {
                job.setStatus("FAILED");
                job.setErrorMsg("impdp 退出码非 0: " + exitCode);
                appendLog(job.getId(), logFile, "[ERROR] 导入失败，退出码=" + exitCode);
            }
        } catch (Exception e) {
            log.error("PreImport failed jobId={}", job.getId(), e);
            job.setStatus(handle.cancelled ? "CANCELLED" : "FAILED");
            job.setErrorMsg(e.getMessage());
            appendLog(job.getId(), logFile, "[ERROR] 执行异常: " + e.getMessage());
        } finally {
            closeLogWriter(job.getId());
            job.setEndTime(LocalDateTime.now());
            mapper.updateById(job);
            runningHandles.remove(job.getId());
        }
    }

    private int runLocalProcess(Long jobId, List<String> cmdArgs, Path logFile, RunningHandle handle) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmdArgs);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        handle.process = p;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                appendLog(jobId, logFile, line);
            }
        }
        return p.waitFor();
    }

    private int runRemoteSsh(Long jobId, PreImportStartReq req, List<String> cmdArgs,
                             Path logFile, RunningHandle handle) throws Exception {
        if (req.getSshHost() == null || req.getSshHost().trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "SSH 模式必须填写 sshHost");
        }
        JSch jsch = new JSch();
        int port = req.getSshPort() != null && req.getSshPort() > 0 ? req.getSshPort() : 22;
        Session session = jsch.getSession(req.getSshUser(), req.getSshHost().trim(), port);
        session.setPassword(req.getSshPassword());
        Properties cfg = new Properties();
        cfg.put("StrictHostKeyChecking", "no");
        session.setConfig(cfg);
        session.connect(15000);
        handle.sshSession = session;

        ChannelExec channel = (ChannelExec) session.openChannel("exec");
        channel.setCommand(joinArgs(cmdArgs) + " 2>&1");
        InputStream in = channel.getInputStream();
        channel.connect(15000);
        handle.sshChannel = channel;

        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                appendLog(jobId, logFile, line);
            }
        }
        while (!channel.isClosed()) {
            Thread.sleep(200L);
        }
        int code = channel.getExitStatus();
        channel.disconnect();
        session.disconnect();
        return code;
    }

    private List<String> buildImpdpArgs(MigDatasource ds, PreImportStartReq req, String targetSchema, boolean maskPwd) {
        String plainPwd = cryptoUtil.decrypt(ds.getPasswordEnc());
        String host = ds.getHost() != null ? ds.getHost() : "127.0.0.1";
        int port = ds.getPort() != null ? ds.getPort() : 1521;
        String service = ds.getDatabaseName() != null ? ds.getDatabaseName() : "ORCL";
        validateIdentifier("host", host);
        validateIdentifier("service", service);

        String cred = ds.getUsername() + "/" + (maskPwd ? "******" : plainPwd) + "@//" + host + ":" + port + "/" + service;
        List<String> args = new ArrayList<String>();
        args.add("impdp");
        args.add(cred);
        if (req.getDirectoryObj() != null && !req.getDirectoryObj().trim().isEmpty()) {
            validateIdentifier("directoryObj", req.getDirectoryObj().trim());
            args.add("DIRECTORY=" + req.getDirectoryObj().trim());
        }
        if (req.getFilePath() != null && !req.getFilePath().trim().isEmpty()) {
            validatePath("filePath", req.getFilePath().trim());
            args.add("DUMPFILE=" + req.getFilePath().trim());
        }
        if (req.getSourceDmpSchema() != null && !req.getSourceDmpSchema().trim().isEmpty()) {
            validateIdentifier("sourceDmpSchema", req.getSourceDmpSchema().trim());
            args.add("REMAP_SCHEMA=" + req.getSourceDmpSchema().trim() + ":" + targetSchema);
        }
        if (req.getRemapTablespace() != null && !req.getRemapTablespace().trim().isEmpty()) {
            String[] parts = req.getRemapTablespace().trim().split(":");
            if (parts.length == 2) {
                validateIdentifier("srcTs", parts[0].trim());
                validateIdentifier("tgtTs", parts[1].trim());
                args.add("REMAP_TABLESPACE=" + parts[0].trim() + ":" + parts[1].trim());
            }
        }
        String existsAction = req.getTableExistsAction() != null ? req.getTableExistsAction().trim().toUpperCase() : "REPLACE";
        if (!("SKIP".equals(existsAction) || "APPEND".equals(existsAction) || "TRUNCATE".equals(existsAction) || "REPLACE".equals(existsAction))) {
            existsAction = "REPLACE";
        }
        args.add("TABLE_EXISTS_ACTION=" + existsAction);
        int parallel = req.getParallel() != null && req.getParallel() > 0 ? Math.min(req.getParallel(), 16) : 4;
        args.add("PARALLEL=" + parallel);
        args.add("TRANSFORM=SEGMENT_ATTRIBUTES:n");
        return args;
    }

    private void appendLog(Long jobId, Path logFile, String line) {
        Deque<String> buf = logBuffers.computeIfAbsent(jobId, k -> new ArrayDeque<String>(256));
        synchronized (buf) {
            if (buf.size() >= MAX_MEMORY_LOG_LINES) {
                buf.pollFirst();
            }
            buf.addLast(line);
        }
        try {
            BufferedWriter bw = activeLogWriters.get(jobId);
            if (bw == null) {
                Files.createDirectories(logFile.getParent());
                bw = Files.newBufferedWriter(logFile, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                BufferedWriter prev = activeLogWriters.putIfAbsent(jobId, bw);
                if (prev != null) {
                    bw.close();
                    bw = prev;
                }
            }
            synchronized (bw) {
                bw.write(line);
                bw.newLine();
                bw.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private void closeLogWriter(Long jobId) {
        BufferedWriter bw = activeLogWriters.remove(jobId);
        if (bw != null) {
            try {
                synchronized (bw) {
                    bw.flush();
                    bw.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void validateIdentifier(String field, String val) {
        if (val == null || !SAFE_IDENT.matcher(val).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法参数格式 [" + field + "]: " + val);
        }
    }

    private void validatePath(String field, String val) {
        if (val == null || !SAFE_PATH.matcher(val).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法文件路径 [" + field + "]: " + val);
        }
    }

    private String joinArgs(List<String> args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(args.get(i));
        }
        return sb.toString();
    }

    private static class RunningHandle {
        volatile boolean cancelled;
        volatile Process process;
        volatile Session sshSession;
        volatile ChannelExec sshChannel;
    }

    @Data
    public static class PreImportStartReq {
        private Long datasourceId;
        private String importType = "BYPASS"; // BYPASS / ORACLE_IMPDP_LOCAL / ORACLE_IMPDP_SSH
        private String directoryObj;
        private String filePath;
        private String sourceDmpSchema;
        private String targetSchema;
        private String remapTablespace;
        private String tableExistsAction = "REPLACE";
        private Integer parallel = 4;
        private String sshHost;
        private Integer sshPort = 22;
        private String sshUser;
        private String sshPassword;
    }

    @Data
    public static class CleanupResult {
        private List<String> dropped = new ArrayList<String>();
        private List<String> failed = new ArrayList<String>();
    }
}
