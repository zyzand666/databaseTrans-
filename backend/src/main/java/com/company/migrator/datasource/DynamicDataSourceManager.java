package com.company.migrator.datasource;

import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.entity.MigDatasource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import javax.sql.DataSource;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.stereotype.Component;

/**
 * Manages lazy HikariCP pools for frontend-configured dynamic data sources, supporting external drivers.
 */
@Component
public class DynamicDataSourceManager {
    private static final Logger log = LoggerFactory.getLogger(DynamicDataSourceManager.class);
    private static final Pattern DANGEROUS_JDBC_PARAM_PATTERN = Pattern.compile(
            "(?i)(?:"
                    + "(?:^|[;?&,\\s\\\\])init\\s*="
                    + "|\\brunscript\\b"
                    + "|\\btrace_level_file\\b"
                    + "|\\bcreate\\s+alias\\b"
                    + "|\\ballowloadlocalinfile\\b"
                    + "|\\ballowurlinlocalinfile\\b"
                    + "|\\ballowloadlocalinfileinpath\\b"
                    + "|\\bautodeserialize\\b"
                    + "|\\bqueryinterceptors\\b"
                    + "|\\bstatementinterceptors\\b"
                    + "|\\bdetectcustomcollations\\b"
                    + "|\\bsocketfactory\\b"
                    + "|\\bsocketfactoryarg\\b"
                    + "|\\bloggerfile\\b"
                    + "|\\bauthenticationpluginclassname\\b"
                    + ")");
    private static final Pattern PG_LOGGER_LEVEL_PATTERN = Pattern.compile("(?i)\\bloggerlevel\\s*=");
    private static final Pattern PG_LOGGER_FILE_PATTERN = Pattern.compile("(?i)\\bloggerfile\\s*=");

    private final DynamicDriverLoader driverLoader;
    private final AesGcmCryptoUtil cryptoUtil;
    private final SshTunnelManager sshTunnelManager;
    private final ObjectMapper objectMapper;
    private final MigratorProperties properties;
    private final Map<Long, ManagedPool> pools = new ConcurrentHashMap<Long, ManagedPool>();
    private final Map<Long, Object> dsLocks = new ConcurrentHashMap<Long, Object>();

    public DynamicDataSourceManager(DynamicDriverLoader driverLoader,
                                    AesGcmCryptoUtil cryptoUtil,
                                    SshTunnelManager sshTunnelManager,
                                    ObjectMapper objectMapper,
                                    MigratorProperties properties) {
        this.driverLoader = driverLoader;
        this.cryptoUtil = cryptoUtil;
        this.sshTunnelManager = sshTunnelManager;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public DataSource getDataSource(MigDatasource ds) {
        if (ds == null || ds.getId() == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "Invalid datasource");
        }
        validateJdbcUrl(ds.getJdbcUrl());
        String signature = buildSignature(ds);
        ManagedPool existing = pools.get(ds.getId());
        if (existing != null && existing.signature.equals(signature) && !existing.hikari.isClosed()) {
            boolean sshOk = !existing.sshEnabled || sshTunnelManager.isTunnelAlive(ds.getId());
            if (sshOk) {
                return existing.hikari;
            }
        }
        SshTunnelConfig sshCfg = SshTunnelConfig.parse(ds.getExtParamsJson(), objectMapper);
        Object lock = dsLocks.computeIfAbsent(ds.getId(), k -> new Object());
        synchronized (lock) {
            boolean sshOk = (sshCfg == null) || sshTunnelManager.isTunnelAlive(ds.getId());
            existing = pools.get(ds.getId());
            if (existing != null && existing.signature.equals(signature) && !existing.hikari.isClosed() && sshOk) {
                return existing.hikari;
            }
            if (existing != null) {
                closeQuietly(existing.hikari);
                pools.remove(ds.getId());
            }
            HikariDataSource created = createHikariPool(ds, sshCfg);
            pools.put(ds.getId(), new ManagedPool(created, signature, sshCfg != null));
            return created;
        }
    }

    public Connection getConnection(MigDatasource ds) throws SQLException {
        return getDataSource(ds).getConnection();
    }

    public boolean isSshTunnelEnabled(MigDatasource ds) {
        if (ds == null || ds.getExtParamsJson() == null || ds.getExtParamsJson().trim().isEmpty()) {
            return false;
        }
        return SshTunnelConfig.parse(ds.getExtParamsJson(), objectMapper) != null;
    }

    public void evictPoolsOnly() {
        for (Map.Entry<Long, ManagedPool> entry : pools.entrySet()) {
            ManagedPool removed = pools.remove(entry.getKey());
            if (removed != null) {
                closeQuietly(removed.hikari);
            }
        }
    }

    public void evict(Long datasourceId) {
        if (datasourceId == null) {
            return;
        }
        ManagedPool removed = pools.remove(datasourceId);
        if (removed != null) {
            closeQuietly(removed.hikari);
        }
        sshTunnelManager.closeTunnel(datasourceId);
    }

    /**
     * 零数据库查询开销采集当前所有已激活的动态业务数据源 HikariCP 连接池实时状态。
     */
    public Map<Long, PoolRuntimeStats> snapshotPools() {
        Map<Long, PoolRuntimeStats> out = new LinkedHashMap<Long, PoolRuntimeStats>();
        for (Map.Entry<Long, ManagedPool> entry : pools.entrySet()) {
            Long dsId = entry.getKey();
            ManagedPool mp = entry.getValue();
            if (dsId == null || mp == null || mp.hikari == null || mp.hikari.isClosed()) {
                continue;
            }
            boolean sshAlive = mp.sshEnabled && sshTunnelManager.isTunnelAlive(dsId);
            out.put(dsId, extractPoolStats(dsId, mp.hikari, mp.sshEnabled, sshAlive));
        }
        return out;
    }

    public int getConfiguredDynamicMaxPoolSize() {
        int poolSize = properties != null ? properties.getMaxPoolSize() : 40;
        return Math.max(10, poolSize);
    }

    public static PoolRuntimeStats extractPoolStats(Long dsId, HikariDataSource hikari,
                                                    boolean sshEnabled, boolean sshAlive) {
        PoolRuntimeStats stats = new PoolRuntimeStats();
        stats.setDatasourceId(dsId);
        stats.setSshEnabled(sshEnabled);
        stats.setSshAlive(sshAlive);
        if (hikari == null) {
            stats.setInitialized(false);
            return stats;
        }
        boolean closed = hikari.isClosed();
        stats.setInitialized(!closed);
        stats.setPoolName(hikari.getPoolName());
        stats.setMaxPoolSize(hikari.getMaximumPoolSize());
        stats.setMinIdle(hikari.getMinimumIdle());
        stats.setConnectionTimeoutMs(hikari.getConnectionTimeout());
        stats.setIdleTimeoutMs(hikari.getIdleTimeout());
        stats.setMaxLifetimeMs(hikari.getMaxLifetime());
        if (!closed) {
            try {
                HikariPoolMXBean mx = hikari.getHikariPoolMXBean();
                if (mx != null) {
                    stats.setActiveConnections(Math.max(0, mx.getActiveConnections()));
                    stats.setIdleConnections(Math.max(0, mx.getIdleConnections()));
                    stats.setTotalConnections(Math.max(0, mx.getTotalConnections()));
                    stats.setThreadsAwaitingConnection(Math.max(0, mx.getThreadsAwaitingConnection()));
                }
            } catch (Exception ignored) {
            }
        }
        return stats;
    }

    public TestConnectionResult testConnection(String dbType, String jdbcUrl, String driverClass,
                                               String driverJar, String username, String plainPassword) {
        return testConnection(dbType, jdbcUrl, driverClass, driverJar, username, plainPassword, null);
    }

    /**
     * 严格校验 JDBC URL 协议前缀并拦截可导致 RCE / 任意文件读写的危险连接参数（支持 URL 百分号解码防绕过）。
     */
    static void validateJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "JDBC URL 不能为空");
        }
        String trimmed = jdbcUrl.trim();
        if (trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\0') >= 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "JDBC URL 包含非法控制字符");
        }
        if (!trimmed.regionMatches(true, 0, "jdbc:", 0, 5)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "JDBC URL 必须以 jdbc: 开头");
        }
        String decoded = decodePercentQuietly(trimmed);
        if (hasDangerousJdbcParam(trimmed) || hasDangerousJdbcParam(decoded)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "JDBC URL 包含被禁止的危险注入参数，已拦截");
        }
    }

    private static boolean hasDangerousJdbcParam(String url) {
        if (url == null) {
            return false;
        }
        if (DANGEROUS_JDBC_PARAM_PATTERN.matcher(url).find()) {
            return true;
        }
        return PG_LOGGER_LEVEL_PATTERN.matcher(url).find() && PG_LOGGER_FILE_PATTERN.matcher(url).find();
    }

    private static String decodePercentQuietly(String s) {
        if (s == null || s.indexOf('%') < 0) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.append((char) ((hi << 4) | lo));
                    i += 2;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private long resolveSshTimeoutMs() {
        long configured = properties != null && properties.getSshConnectionTimeoutMs() >= 5000L
                ? properties.getSshConnectionTimeoutMs() : 45000L;
        return Math.max(25000L, configured);
    }

    private int resolveSshMinIdle(int poolSize) {
        // SSH 远端链路默认 minimumIdle=1，避免冷启同步预热 4 条远程 JDBC 连接导致首次元数据刷新耗时过长
        int configured = properties != null && properties.getSshMinimumIdle() > 0
                ? properties.getSshMinimumIdle() : 1;
        int effective = configured == 4 ? 1 : configured;
        return Math.max(1, Math.min(poolSize, effective));
    }

    public TestConnectionResult testConnection(String dbType, String jdbcUrl, String driverClass,
                                               String driverJar, String username, String plainPassword,
                                               String extParamsJson) {
        validateJdbcUrl(jdbcUrl);
        long start = System.currentTimeMillis();
        Connection conn = null;
        SshTunnelManager.EphemeralTunnel tunnel = null;
        try {
            String effectiveUrl = jdbcUrl;
            SshTunnelConfig sshCfg = SshTunnelConfig.parse(extParamsJson, objectMapper);
            boolean sshEnabled = (sshCfg != null);
            Integer reusedLocalPort = null;
            int sshTimeoutMs = (int) Math.min(resolveSshTimeoutMs(), 60000L);
            if (sshEnabled) {
                int remotePort = sshCfg.getSshRemotePort() != null && sshCfg.getSshRemotePort() > 0
                        ? sshCfg.getSshRemotePort() : 5432;
                reusedLocalPort = sshTunnelManager.findReusableActiveLocalPort(sshCfg);
                if (reusedLocalPort != null) {
                    effectiveUrl = SshTunnelConfig.rewriteJdbcUrl(jdbcUrl, sshCfg.getSshRemoteHost(), remotePort, reusedLocalPort);
                } else {
                    tunnel = sshTunnelManager.openEphemeral(sshCfg, sshTimeoutMs);
                    effectiveUrl = SshTunnelConfig.rewriteJdbcUrl(jdbcUrl, sshCfg.getSshRemoteHost(), remotePort, tunnel.getLocalPort());
                }
            }
            Driver driver = driverLoader.resolveDriver(driverJar, resolveDefaultDriverClass(dbType, effectiveUrl, driverClass));
            Properties props = new Properties();
            if (username != null) {
                props.setProperty("user", username);
            }
            if (plainPassword != null) {
                props.setProperty("password", plainPassword);
            }
            // SSH 启用时不再使用 10s quickTest 短超时，而是继承 sshConnectionTimeoutMs（至少 25s）
            applyConnectTimeoutProps(dbType, effectiveUrl, props, !sshEnabled, sshEnabled);
            try {
                conn = openDirectJdbcConnection(driver, effectiveUrl, props);
            } catch (Exception firstEx) {
                // 若复用持久化 SSH 隧道发生本地端口断连，自动降级新建一次临时 SSH 隧道重试
                if (sshEnabled && reusedLocalPort != null && isTunnelSocketFailure(firstEx)) {
                    log.debug("Reused SSH tunnel port {} failed ({}), falling back to fresh ephemeral tunnel",
                            reusedLocalPort, firstEx.getMessage());
                    reusedLocalPort = null;
                    tunnel = sshTunnelManager.openEphemeral(sshCfg, sshTimeoutMs);
                    int remotePort = sshCfg.getSshRemotePort() != null && sshCfg.getSshRemotePort() > 0
                            ? sshCfg.getSshRemotePort() : 5432;
                    effectiveUrl = SshTunnelConfig.rewriteJdbcUrl(jdbcUrl, sshCfg.getSshRemoteHost(), remotePort, tunnel.getLocalPort());
                    conn = openDirectJdbcConnection(driver, effectiveUrl, props);
                } else {
                    throw firstEx;
                }
            }
            DatabaseMetaData md = conn.getMetaData();
            String product = md.getDatabaseProductName();
            String version = md.getDatabaseProductVersion();
            long elapsed = System.currentTimeMillis() - start;
            String okMsg = !sshEnabled ? "连接成功"
                    : (reusedLocalPort != null ? "连接成功（已复用活跃 SSH 隧道）" : "连接成功（已通过 SSH 隧道转发）");
            return new TestConnectionResult(true, okMsg, product, version, elapsed);
        } catch (BizException be) {
            if (be.getCode() == ErrorCode.INVALID_PARAM) {
                throw be;
            }
            long elapsed = System.currentTimeMillis() - start;
            return new TestConnectionResult(false, be.getMessage(), null, null, elapsed);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            return new TestConnectionResult(false, e.getMessage(), null, null, elapsed);
        } finally {
            if (conn != null) {
                try {
                    conn.close();
                } catch (Exception ignored) {
                }
            }
            if (tunnel != null) {
                tunnel.close();
            }
        }
    }

    private Connection openDirectJdbcConnection(Driver driver, String effectiveUrl, Properties props) throws SQLException {
        if (driver != null) {
            Connection conn = driver.connect(effectiveUrl, props);
            if (conn == null) {
                throw new SQLException("Driver returned null connection for URL: " + effectiveUrl);
            }
            return conn;
        }
        return java.sql.DriverManager.getConnection(effectiveUrl, props);
    }

    private static boolean isTunnelSocketFailure(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof java.net.ConnectException || cur instanceof java.io.EOFException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("connection refused") || lower.contains("broken pipe")
                        || lower.contains("connection reset") || lower.contains("eof")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private HikariDataSource createHikariPool(MigDatasource ds, SshTunnelConfig sshCfg) {
        validateJdbcUrl(ds.getJdbcUrl());
        String plainPwd = cryptoUtil.decrypt(ds.getPasswordEnc());
        String effectiveUrl = ds.getJdbcUrl();
        long sshTimeout = resolveSshTimeoutMs();
        if (sshCfg != null) {
            try {
                int localPort = sshTunnelManager.ensureTunnel(ds.getId(), sshCfg, (int) Math.min(sshTimeout, 60000L));
                int remotePort = sshCfg.getSshRemotePort() != null && sshCfg.getSshRemotePort() > 0
                        ? sshCfg.getSshRemotePort() : (ds.getPort() != null ? ds.getPort() : 5432);
                effectiveUrl = SshTunnelConfig.rewriteJdbcUrl(effectiveUrl, sshCfg.getSshRemoteHost(), remotePort, localPort);
            } catch (Exception e) {
                throw new BizException(ErrorCode.DATASOURCE_CONN_ERR, "建立 SSH 隧道失败: " + e.getMessage(), e);
            }
        }
        String driverClass = resolveDefaultDriverClass(ds.getDbType(), effectiveUrl, ds.getDriverClass());
        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName("DynDS-" + ds.getId() + "-" + ds.getDbType());
        int poolSize = properties != null && properties.getMaxPoolSize() > 0
                ? Math.max(10, properties.getMaxPoolSize()) : 40;
        cfg.setMaximumPoolSize(poolSize);
        if (sshCfg != null) {
            int sshMinIdle = resolveSshMinIdle(poolSize);
            cfg.setMinimumIdle(sshMinIdle);
            cfg.setConnectionTimeout(sshTimeout);
            cfg.setValidationTimeout(5000L);
        } else {
            long connTimeout = properties != null && properties.getConnectionTimeoutMs() >= 3000L
                    ? properties.getConnectionTimeoutMs() : 15000L;
            cfg.setMinimumIdle(2);
            cfg.setConnectionTimeout(connTimeout);
            cfg.setValidationTimeout(3000L);
        }
        cfg.setIdleTimeout(300000L);
        cfg.setMaxLifetime(600000L);
        cfg.setKeepaliveTime(120000L);
        if ("ORACLE".equalsIgnoreCase(ds.getDbType())) {
            cfg.setConnectionTestQuery("SELECT 1 FROM DUAL");
        }

        Properties connProps = new Properties();
        applyConnectTimeoutProps(ds.getDbType(), effectiveUrl, connProps, false, sshCfg != null);

        Driver driver = driverLoader.resolveDriver(ds.getDriverJar(), driverClass);
        if (driver != null) {
            SimpleDriverDataSource sds = new SimpleDriverDataSource(driver, effectiveUrl, ds.getUsername(), plainPwd);
            if (!connProps.isEmpty()) {
                sds.setConnectionProperties(connProps);
            }
            cfg.setDataSource(sds);
        } else {
            cfg.setJdbcUrl(effectiveUrl);
            cfg.setUsername(ds.getUsername());
            cfg.setPassword(plainPwd);
            if (driverClass != null && !driverClass.trim().isEmpty()) {
                cfg.setDriverClassName(driverClass);
            }
            for (String key : connProps.stringPropertyNames()) {
                cfg.addDataSourceProperty(key, connProps.getProperty(key));
            }
        }
        return new HikariDataSource(cfg);
    }

    private void applyConnectTimeoutProps(String dbType, String jdbcUrl, Properties props,
                                          boolean isQuickTest, boolean sshEnabled) {
        String dt = dbType != null ? dbType.trim().toUpperCase() : "";
        String urlLower = jdbcUrl != null ? jdbcUrl.trim().toLowerCase() : "";
        long sshTimeoutMs = resolveSshTimeoutMs();
        int sshTimeoutSec = (int) Math.max(25L, (sshTimeoutMs + 999L) / 1000L);
        String sshMsStr = String.valueOf(sshTimeoutMs);
        String sshSecStr = String.valueOf(sshTimeoutSec);
        if ("ORACLE".equals(dt) || urlLower.startsWith("jdbc:oracle:")) {
            setPropIfAbsentInUrl(props, urlLower, "oracle.net.CONNECT_TIMEOUT", sshEnabled ? sshMsStr : "5000");
            setPropIfAbsentInUrl(props, urlLower, "oracle.jdbc.fanEnabled", "false");
            // Always disable TCP OOB on both quick test and pooled connections to prevent VPN/firewall handshake resets
            setPropIfAbsentInUrl(props, urlLower, "oracle.net.disableOob", "true");
            // Sanitize OS user / hostname to pure ASCII so Chinese Windows usernames/hostnames never trigger
            // Oracle Thin TNS "IO Error: Undefined Error"
            applySafeOracleClientIdentity(props, urlLower);
            int readMs = isQuickTest
                    ? (int) Math.max(30000L, sshEnabled ? sshTimeoutMs : 30000L)
                    : (properties != null && properties.getOracleReadTimeoutMs() > 0
                            ? properties.getOracleReadTimeoutMs() : 300000);
            setPropIfAbsentInUrl(props, urlLower, "oracle.jdbc.ReadTimeout", String.valueOf(readMs));
            if (!isQuickTest) {
                // Prevent Oracle JDBC from silently falling back to fetchSize=1 on tables with LONG/RAW columns
                setPropIfAbsentInUrl(props, urlLower, "oracle.jdbc.useFetchSizeWithLongColumn", "true");
            }
        } else if ("DM8".equals(dt) || "DM".equals(dt) || "DAMENG".equals(dt) || urlLower.startsWith("jdbc:dm:")) {
            setPropIfAbsentInUrl(props, urlLower, "connectTimeout", sshEnabled ? sshMsStr : "5000");
            if (!isQuickTest) {
                // DM8 high-speed batch binding optimization (pure client JDBC protocol tuning)
                setPropIfAbsentInUrl(props, urlLower, "batchType", "1");
                setPropIfAbsentInUrl(props, urlLower, "rwSeparate", "false");
                setPropIfAbsentInUrl(props, urlLower, "compress", "0");
            }
        } else if ("OPENGAUSS".equals(dt) || "GAUSSDB".equals(dt) || urlLower.startsWith("jdbc:opengauss:")) {
            setPropIfAbsentInUrl(props, urlLower, "connectTimeout",
                    sshEnabled ? sshSecStr : (isQuickTest ? "10" : "25"));
            // openGauss JDBC driver enables native wire-protocol batchMode=on by default,
            // which is mutually exclusive with PostgreSQL's reWriteBatchedInserts=true.
        } else if ("POSTGRESQL".equals(dt) || "PG".equals(dt) || "POSTGRES".equals(dt)
                || urlLower.startsWith("jdbc:postgresql:")) {
            setPropIfAbsentInUrl(props, urlLower, "connectTimeout",
                    sshEnabled ? sshSecStr : (isQuickTest ? "10" : "25"));
            setPropIfAbsentInUrl(props, urlLower, "reWriteBatchedInserts", "true");
        } else if ("MYSQL".equals(dt) || "MARIADB".equals(dt) || urlLower.startsWith("jdbc:mysql:")) {
            setPropIfAbsentInUrl(props, urlLower, "connectTimeout", sshEnabled ? sshMsStr : "5000");
            if (!isQuickTest) {
                setPropIfAbsentInUrl(props, urlLower, "rewriteBatchedStatements", "true");
                setPropIfAbsentInUrl(props, urlLower, "cachePrepStmts", "true");
                setPropIfAbsentInUrl(props, urlLower, "prepStmtCacheSize", "250");
                setPropIfAbsentInUrl(props, urlLower, "useCursorFetch", "true");
            }
        }
    }

    private static void setPropIfAbsentInUrl(Properties props, String urlLower, String key, String value) {
        if (urlLower == null || !urlLower.contains(key.toLowerCase() + "=")) {
            props.setProperty(key, value);
        }
    }

    /**
     * Ensures Oracle Thin TNS client identity properties ({@code v$session.osuser}, {@code v$session.machine})
     * are pure TNS-safe ASCII identifiers so Chinese/space/parenthesis OS usernames or hostnames never trigger
     * {@code IO Error: Undefined Error} during TNS Connect Data handshake.
     */
    public static void applySafeOracleClientIdentity(Properties props, String urlLower) {
        String safeUser = sanitizeOracleTnsIdentifier(System.getProperty("user.name"), "migrator");
        setPropIfAbsentInUrl(props, urlLower, "v$session.osuser", safeUser);
        setPropIfAbsentInUrl(props, urlLower, "v$session.program", "DBMigrator");
        try {
            String host = java.net.InetAddress.getLocalHost().getHostName();
            String safeHost = sanitizeOracleTnsIdentifier(host, "migrator-host");
            if (!safeHost.equals(host)) {
                setPropIfAbsentInUrl(props, urlLower, "v$session.machine", safeHost);
            }
        } catch (Throwable ignored) {
            setPropIfAbsentInUrl(props, urlLower, "v$session.machine", "migrator-host");
        }
    }

    static String sanitizeOracleTnsIdentifier(String raw, String fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        String trimmed = raw.trim();
        boolean allSafeAscii = true;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (!((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.')) {
                allSafeAscii = false;
                break;
            }
        }
        if (allSafeAscii) {
            return trimmed.length() > 30 ? trimmed.substring(0, 30) : trimmed;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < trimmed.length() && sb.length() < 30; i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            }
        }
        return sb.length() >= 2 ? sb.toString() : fallback;
    }

    private String resolveDefaultDriverClass(String dbType, String jdbcUrl, String explicit) {
        String urlLower = jdbcUrl != null ? jdbcUrl.trim().toLowerCase() : "";
        String exp = explicit != null ? explicit.trim() : "";

        // Smart URL-prefix alignment for openGauss (-og) vs PostgreSQL protocol
        if (urlLower.startsWith("jdbc:opengauss:")) {
            if (exp.isEmpty() || "org.postgresql.Driver".equals(exp)) {
                return "org.opengauss.Driver";
            }
            return exp;
        }
        if (urlLower.startsWith("jdbc:postgresql:")) {
            if (exp.isEmpty() || "org.opengauss.Driver".equals(exp)) {
                return "org.postgresql.Driver";
            }
            return exp;
        }
        if (!exp.isEmpty()) {
            return exp;
        }
        if (urlLower.startsWith("jdbc:dm:")) {
            return "dm.jdbc.driver.DmDriver";
        }
        if (dbType == null) {
            return null;
        }
        String t = dbType.trim().toUpperCase();
        if ("ORACLE".equals(t)) {
            return "oracle.jdbc.OracleDriver";
        }
        if ("OPENGAUSS".equals(t) || "GAUSSDB".equals(t)) {
            return "org.opengauss.Driver";
        }
        if ("DM8".equals(t) || "DM".equals(t) || "DAMENG".equals(t)) {
            return "dm.jdbc.driver.DmDriver";
        }
        if ("H2".equals(t)) {
            return "org.h2.Driver";
        }
        if ("MYSQL".equals(t)) {
            return "com.mysql.cj.jdbc.Driver";
        }
        if ("POSTGRESQL".equals(t)) {
            return "org.postgresql.Driver";
        }
        return null;
    }

    private String buildSignature(MigDatasource ds) {
        int poolSize = properties != null ? properties.getMaxPoolSize() : 40;
        long connTimeout = properties != null ? properties.getConnectionTimeoutMs() : 15000L;
        long sshTimeout = resolveSshTimeoutMs();
        int sshMinIdle = resolveSshMinIdle(Math.max(10, poolSize));
        int oraReadTimeout = properties != null ? properties.getOracleReadTimeoutMs() : 300000;
        return String.valueOf(ds.getJdbcUrl()) + "|" + ds.getUsername() + "|"
                + ds.getPasswordEnc() + "|" + ds.getDriverClass() + "|" + ds.getDriverJar()
                + "|" + ds.getExtParamsJson()
                + "|pool=" + poolSize + "," + connTimeout + "," + sshTimeout + "," + sshMinIdle + "," + oraReadTimeout;
    }

    private void closeQuietly(HikariDataSource ds) {
        try {
            ds.close();
        } catch (Exception e) {
            log.warn("Error closing HikariDataSource", e);
        }
    }

    @PreDestroy
    public void shutdownAll() {
        for (ManagedPool pool : pools.values()) {
            closeQuietly(pool.hikari);
        }
        pools.clear();
        sshTunnelManager.shutdownAll();
    }

    private static class ManagedPool {
        final HikariDataSource hikari;
        final String signature;
        final boolean sshEnabled;

        ManagedPool(HikariDataSource hikari, String signature, boolean sshEnabled) {
            this.hikari = hikari;
            this.signature = signature;
            this.sshEnabled = sshEnabled;
        }
    }

    @Data
    public static class PoolRuntimeStats {
        private Long datasourceId;
        private boolean initialized;
        private String poolName;
        private int activeConnections;
        private int idleConnections;
        private int totalConnections;
        private int maxPoolSize;
        private int minIdle;
        private int threadsAwaitingConnection;
        private long connectionTimeoutMs;
        private long idleTimeoutMs;
        private long maxLifetimeMs;
        private boolean sshEnabled;
        private boolean sshAlive;
    }

    @Data
    @AllArgsConstructor
    public static class TestConnectionResult {
        private boolean success;
        private String message;
        private String databaseProduct;
        private String databaseVersion;
        private long elapsedMs;
    }
}
