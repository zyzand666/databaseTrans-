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
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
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
    private static final Pattern SAFE_IDENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");
    private static final Pattern SAFE_HOST = Pattern.compile("^(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,253}[A-Za-z0-9])?|\\[[A-Fa-f0-9:]{2,45}\\])$");
    private static final Pattern SAFE_SERVICE = Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$");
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
        if (!("BYPASS".equals(importType) || "ORACLE_IMPDP_LOCAL".equals(importType) || "ORACLE_IMPDP_SSH".equals(importType))) {
            throw new BizException(ErrorCode.INVALID_PARAM, "不支持的前置导入模式: " + importType);
        }
        String targetSchema = (req.getTargetSchema() != null && !req.getTargetSchema().trim().isEmpty())
                ? req.getTargetSchema().trim() : project.getSourceSchema();
        validateIdentifier("targetSchema", targetSchema);

        List<String> nonCredArgs = null;
        String parfileUserId = null;
        String plainDbPwd = null;
        if (!"BYPASS".equals(importType)) {
            plainDbPwd = cryptoUtil.decrypt(ds.getPasswordEnc());
            parfileUserId = buildParfileUserId(ds, plainDbPwd);
            nonCredArgs = buildImpdpNonCredArgs(req, targetSchema);
            if ("ORACLE_IMPDP_SSH".equals(importType)) {
                validateSshParams(req);
            }
        }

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

        job.setRenderedCmd(buildMaskedRenderedCmd(ds, nonCredArgs));
        job.setStatus("RUNNING");
        job.setStartTime(LocalDateTime.now());
        mapper.updateById(job);

        RunningHandle handle = new RunningHandle();
        runningHandles.put(job.getId(), handle);
        final List<String> finalNonCredArgs = nonCredArgs;
        final String finalParfileUserId = parfileUserId;
        final String finalPlainDbPwd = plainDbPwd;
        executor.submit(() -> executeImport(job, ds, req, finalParfileUserId, finalNonCredArgs, finalPlainDbPwd, logFile, handle));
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
                               String parfileUserId, List<String> nonCredArgs, String plainDbPwd,
                               Path logFile, RunningHandle handle) {
        String dbUsername = ds.getUsername() != null ? ds.getUsername().trim() : "";
        String sshPwd = req.getSshPassword();
        try {
            appendLog(job.getId(), logFile, "[INFO] 启动前置导入任务: " + job.getImportType());
            appendLog(job.getId(), logFile, "[CMD] " + job.getRenderedCmd());
            int exitCode;
            if ("ORACLE_IMPDP_SSH".equals(job.getImportType())) {
                exitCode = runRemoteSsh(job.getId(), req, parfileUserId, nonCredArgs, dbUsername, plainDbPwd, logFile, handle);
            } else {
                exitCode = runLocalProcess(job.getId(), parfileUserId, nonCredArgs, dbUsername, plainDbPwd, sshPwd, logFile, handle);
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
            String safeMsg = maskSecrets(e.getMessage(), dbUsername, plainDbPwd, sshPwd);
            log.error("PreImport failed jobId={}: {}", job.getId(), safeMsg);
            job.setStatus(handle.cancelled ? "CANCELLED" : "FAILED");
            job.setErrorMsg(safeMsg);
            appendLog(job.getId(), logFile, "[ERROR] 执行异常: " + safeMsg);
        } finally {
            closeLogWriter(job.getId());
            job.setEndTime(LocalDateTime.now());
            mapper.updateById(job);
            runningHandles.remove(job.getId());
        }
    }

    private int runLocalProcess(Long jobId, String parfileUserId, List<String> nonCredArgs,
                                String dbUsername, String plainDbPwd, String sshPwd,
                                Path logFile, RunningHandle handle) throws Exception {
        Path parDir = workDirManager.getWorkDir().resolve("logs");
        Files.createDirectories(parDir);
        Path localParfile = parDir.resolve("impdp_" + jobId + "_"
                + UUID.randomUUID().toString().replace("-", "") + ".par");
        try {
            writeLocalParfileSecurely(localParfile, "userid=" + parfileUserId + System.lineSeparator());
            List<String> execArgs = new ArrayList<String>();
            execArgs.add("impdp");
            execArgs.add("PARFILE=" + localParfile.toAbsolutePath().toString());
            execArgs.addAll(nonCredArgs);

            ProcessBuilder pb = new ProcessBuilder(execArgs);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            handle.process = p;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    appendLog(jobId, logFile, maskSecrets(line, dbUsername, plainDbPwd, sshPwd));
                }
            }
            return p.waitFor();
        } finally {
            try {
                Files.deleteIfExists(localParfile);
            } catch (Exception ignored) {
            }
        }
    }

    private void writeLocalParfileSecurely(Path parFile, String content) throws IOException {
        try {
            Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
            Files.createFile(parFile, PosixFilePermissions.asFileAttribute(perms));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (e.g. Windows)
        } catch (FileAlreadyExistsException ignored) {
            // Will overwrite below
        }
        Files.write(parFile, content.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            if (Files.getFileStore(parFile).supportsFileAttributeView(PosixFileAttributeView.class)) {
                Files.setPosixFilePermissions(parFile, PosixFilePermissions.fromString("rw-------"));
            }
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (e.g. Windows)
        } catch (Exception e) {
            log.warn("Unable to set POSIX 600 permissions on local parfile {}: {}",
                    parFile.toAbsolutePath(), e.getMessage());
        }
    }

    private int runRemoteSsh(Long jobId, PreImportStartReq req, String parfileUserId,
                             List<String> nonCredArgs, String dbUsername, String plainDbPwd,
                             Path logFile, RunningHandle handle) throws Exception {
        validateSshParams(req);
        String sshHost = req.getSshHost().trim();
        String sshUser = req.getSshUser().trim();
        int port = req.getSshPort() != null && req.getSshPort() > 0 ? req.getSshPort() : 22;

        String remoteParfile = "/tmp/dbmig_impdp_" + jobId + "_"
                + UUID.randomUUID().toString().replace("-", "") + ".par";
        Session session = null;
        ChannelExec execChannel = null;
        boolean parfileCreated = false;
        try {
            JSch jsch = new JSch();
            session = jsch.getSession(sshUser, sshHost, port);
            if (req.getSshPassword() != null) {
                session.setPassword(req.getSshPassword());
            }
            Properties cfg = new Properties();
            cfg.put("StrictHostKeyChecking", "no");
            session.setConfig(cfg);
            session.connect(15000);
            handle.sshSession = session;

            // 1. Write remote temporary parfile (mode 600) via stdin so credentials never appear in remote ps/cmdline
            parfileCreated = true;
            writeRemoteParfile(session, remoteParfile, "userid=" + parfileUserId + "\n");

            // 2. Execute impdp with every argument strictly POSIX single-quoted and trap cleanup on exit/signal
            List<String> execArgs = new ArrayList<String>();
            execArgs.add("impdp");
            execArgs.add("PARFILE=" + remoteParfile);
            execArgs.addAll(nonCredArgs);

            String quotedPar = posixShellQuote(remoteParfile);
            String remoteCmd = "trap 'rm -f " + remoteParfile + "' EXIT INT TERM HUP; "
                    + "rc=0; " + joinPosixShellArgs(execArgs) + " 2>&1 || rc=$?; "
                    + "rm -f " + quotedPar + "; exit $rc";

            execChannel = (ChannelExec) session.openChannel("exec");
            execChannel.setCommand(remoteCmd);
            InputStream in = execChannel.getInputStream();
            execChannel.connect(15000);
            handle.sshChannel = execChannel;

            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    appendLog(jobId, logFile, maskSecrets(line, dbUsername, plainDbPwd, req.getSshPassword()));
                }
            }
            while (!execChannel.isClosed()) {
                Thread.sleep(200L);
            }
            return execChannel.getExitStatus();
        } finally {
            if (execChannel != null) {
                try {
                    execChannel.disconnect();
                } catch (Exception ignored) {
                }
            }
            if (parfileCreated && session != null && session.isConnected()) {
                deleteRemoteParfileBestEffort(session, remoteParfile);
            }
            if (session != null) {
                try {
                    session.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void writeRemoteParfile(Session session, String remoteParfile, String content) throws Exception {
        ChannelExec ch = null;
        try {
            ch = (ChannelExec) session.openChannel("exec");
            String quotedPar = posixShellQuote(remoteParfile);
            ch.setCommand("umask 077 && rm -f " + quotedPar + " && cat > " + quotedPar + " && chmod 600 " + quotedPar);
            OutputStream out = ch.getOutputStream();
            InputStream in = ch.getInputStream();
            InputStream err = ch.getErrStream();
            ch.connect(15000);

            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.close();

            StringBuilder errMsg = new StringBuilder();
            byte[] buf = new byte[512];
            while (true) {
                while (in.available() > 0) {
                    if (in.read(buf) < 0) {
                        break;
                    }
                }
                while (err.available() > 0) {
                    int n = err.read(buf);
                    if (n < 0) {
                        break;
                    }
                    errMsg.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
                if (ch.isClosed()) {
                    if (in.available() > 0 || err.available() > 0) {
                        continue;
                    }
                    break;
                }
                Thread.sleep(50L);
            }
            int status = ch.getExitStatus();
            if (status != 0) {
                throw new BizException(ErrorCode.DATASOURCE_CONN_ERR,
                        "远程创建临时 parfile 失败 (exitCode=" + status + ")"
                                + (errMsg.length() > 0 ? ": " + errMsg.toString().trim() : ""));
            }
        } finally {
            if (ch != null) {
                try {
                    ch.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void deleteRemoteParfileBestEffort(Session session, String remoteParfile) {
        ChannelExec ch = null;
        try {
            ch = (ChannelExec) session.openChannel("exec");
            ch.setCommand("rm -f " + posixShellQuote(remoteParfile));
            InputStream in = ch.getInputStream();
            ch.connect(5000);
            long deadline = System.currentTimeMillis() + 5000L;
            byte[] buf = new byte[256];
            while (!ch.isClosed() && System.currentTimeMillis() < deadline) {
                while (in.available() > 0) {
                    if (in.read(buf) < 0) {
                        break;
                    }
                }
                Thread.sleep(50L);
            }
        } catch (Exception e) {
            log.warn("Best-effort cleanup of remote parfile {} failed: {}", remoteParfile, e.getMessage());
        } finally {
            if (ch != null) {
                try {
                    ch.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void validateSshParams(PreImportStartReq req) {
        if (req.getSshHost() == null || req.getSshHost().trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "SSH 模式必须填写 sshHost");
        }
        validateHost("sshHost", req.getSshHost().trim());
        if (req.getSshUser() == null || req.getSshUser().trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "SSH 模式必须填写 sshUser");
        }
        validateCredentialPart("sshUser", req.getSshUser().trim(), false);
        int port = req.getSshPort() != null && req.getSshPort() > 0 ? req.getSshPort() : 22;
        if (port < 1 || port > 65535) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法 SSH 端口: " + port);
        }
    }

    private String buildParfileUserId(MigDatasource ds, String plainPwd) {
        String username = ds.getUsername() != null ? ds.getUsername().trim() : "";
        validateCredentialPart("username", username, false);
        validateCredentialPart("password", plainPwd, true);
        if (username.indexOf('"') >= 0 || username.indexOf('/') >= 0 || username.indexOf('@') >= 0
                || username.indexOf(' ') >= 0 || username.indexOf('\t') >= 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "数据源用户名包含非法字符");
        }
        if (plainPwd != null && plainPwd.indexOf('"') >= 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "数据源密码包含非法双引号字符");
        }

        String host = ds.getHost() != null && !ds.getHost().trim().isEmpty() ? ds.getHost().trim() : "127.0.0.1";
        int port = ds.getPort() != null ? ds.getPort() : 1521;
        if (port < 1 || port > 65535) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法数据库端口: " + port);
        }
        String service = ds.getDatabaseName() != null && !ds.getDatabaseName().trim().isEmpty()
                ? ds.getDatabaseName().trim() : "ORCL";
        validateHost("host", host);
        validateServiceName("service", service);

        String pwdPart = plainPwd != null ? plainPwd : "";
        boolean needsQuote = false;
        for (int i = 0; i < pwdPart.length(); i++) {
            char c = pwdPart.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
                needsQuote = true;
                break;
            }
        }
        String formattedPwd = needsQuote ? ("\"" + pwdPart + "\"") : pwdPart;
        return username + "/" + formattedPwd + "@//" + host + ":" + port + "/" + service;
    }

    private List<String> buildImpdpNonCredArgs(PreImportStartReq req, String targetSchema) {
        List<String> args = new ArrayList<String>();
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
            String[] parts = req.getRemapTablespace().trim().split(":", -1);
            if (parts.length != 2) {
                throw new BizException(ErrorCode.INVALID_PARAM, "非法表空间映射格式 [remapTablespace]，应为 SRC_TS:TGT_TS");
            }
            validateIdentifier("srcTs", parts[0].trim());
            validateIdentifier("tgtTs", parts[1].trim());
            args.add("REMAP_TABLESPACE=" + parts[0].trim() + ":" + parts[1].trim());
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

    private String buildMaskedRenderedCmd(MigDatasource ds, List<String> nonCredArgs) {
        String host = ds.getHost() != null && !ds.getHost().trim().isEmpty() ? ds.getHost().trim() : "127.0.0.1";
        int port = ds.getPort() != null ? ds.getPort() : 1521;
        String service = ds.getDatabaseName() != null && !ds.getDatabaseName().trim().isEmpty()
                ? ds.getDatabaseName().trim() : "ORCL";
        String user = ds.getUsername() != null ? ds.getUsername().trim() : "";
        List<String> args = new ArrayList<String>();
        args.add("impdp");
        args.add("PARFILE=<temp_600_parfile>");
        args.addAll(nonCredArgs);
        return joinArgs(args) + " [userid=" + user + "/******@//" + host + ":" + port + "/" + service + "]";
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

    void validateIdentifier(String field, String val) {
        if (val == null || !SAFE_IDENT.matcher(val).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法参数格式 [" + field + "]: " + val);
        }
    }

    void validateHost(String field, String val) {
        if (val == null || val.isEmpty() || val.contains("..") || !SAFE_HOST.matcher(val).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法主机地址 [" + field + "]: " + val);
        }
    }

    void validateServiceName(String field, String val) {
        if (val == null || val.isEmpty() || val.contains("..") || !SAFE_SERVICE.matcher(val).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法服务名 [" + field + "]: " + val);
        }
    }

    void validateCredentialPart(String field, String val, boolean allowEmpty) {
        if (val == null) {
            if (!allowEmpty) {
                throw new BizException(ErrorCode.INVALID_PARAM, "数据源凭据缺失 [" + field + "]");
            }
            return;
        }
        if (!allowEmpty && val.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "数据源凭据不能为空 [" + field + "]");
        }
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0' || c < 0x20 || c == 0x7f) {
                throw new BizException(ErrorCode.INVALID_PARAM, "数据源凭据 [" + field + "] 包含非法换行符或控制字符");
            }
        }
    }

    void validatePath(String field, String val) {
        if (val == null || val.isEmpty() || val.length() > 256) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法文件路径 [" + field + "]: 不能为空且长度不能超过 256");
        }
        if (val.contains("..") || val.startsWith("-")) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法文件路径 [" + field + "]: 禁止包含路径穿越或非法前缀");
        }
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            if (c == '`' || c == '$' || c == ';' || c == '|' || c == '&'
                    || c == '\r' || c == '\n' || c < 0x20 || c == 0x7f) {
                throw new BizException(ErrorCode.INVALID_PARAM, "非法文件路径 [" + field + "]: 包含禁止的特殊或控制字符");
            }
        }
        if (!SAFE_PATH.matcher(val).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法文件路径 [" + field + "]: " + val);
        }
    }

    static String posixShellQuote(String arg) {
        if (arg == null) {
            return "''";
        }
        return "'" + arg.replace("'", "'\\''") + "'";
    }

    static String joinPosixShellArgs(List<String> args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(posixShellQuote(args.get(i)));
        }
        return sb.toString();
    }

    static String maskSecrets(String text, String dbUsername, String plainDbPwd, String sshPwd) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = text;
        if (plainDbPwd != null && !plainDbPwd.isEmpty()) {
            if (dbUsername != null && !dbUsername.isEmpty()) {
                out = out.replace(dbUsername + "/" + plainDbPwd + "@", dbUsername + "/******@");
                out = out.replace(dbUsername + "/\"" + plainDbPwd + "\"@", dbUsername + "/******@");
            }
            if (plainDbPwd.length() >= 4) {
                out = out.replace(plainDbPwd, "******");
            }
        }
        if (sshPwd != null && sshPwd.length() >= 4) {
            out = out.replace(sshPwd, "******");
        }
        return out;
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
