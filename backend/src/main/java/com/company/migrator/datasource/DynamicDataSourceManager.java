package com.company.migrator.datasource;

import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.entity.MigDatasource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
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

    public TestConnectionResult testConnection(String dbType, String jdbcUrl, String driverClass,
                                               String driverJar, String username, String plainPassword) {
        return testConnection(dbType, jdbcUrl, driverClass, driverJar, username, plainPassword, null);
    }

    public TestConnectionResult testConnection(String dbType, String jdbcUrl, String driverClass,
                                               String driverJar, String username, String plainPassword,
                                               String extParamsJson) {
        long start = System.currentTimeMillis();
        Connection conn = null;
        SshTunnelManager.EphemeralTunnel tunnel = null;
        try {
            String effectiveUrl = jdbcUrl;
            SshTunnelConfig sshCfg = SshTunnelConfig.parse(extParamsJson, objectMapper);
            if (sshCfg != null) {
                tunnel = sshTunnelManager.openEphemeral(sshCfg);
                int remotePort = sshCfg.getSshRemotePort() != null && sshCfg.getSshRemotePort() > 0
                        ? sshCfg.getSshRemotePort() : 5432;
                effectiveUrl = SshTunnelConfig.rewriteJdbcUrl(jdbcUrl, sshCfg.getSshRemoteHost(), remotePort, tunnel.getLocalPort());
            }
            Driver driver = driverLoader.resolveDriver(driverJar, resolveDefaultDriverClass(dbType, effectiveUrl, driverClass));
            Properties props = new Properties();
            if (username != null) {
                props.setProperty("user", username);
            }
            if (plainPassword != null) {
                props.setProperty("password", plainPassword);
            }
            applyConnectTimeoutProps(dbType, effectiveUrl, props, true);
            if (driver != null) {
                conn = driver.connect(effectiveUrl, props);
                if (conn == null) {
                    throw new SQLException("Driver returned null connection for URL: " + effectiveUrl);
                }
            } else {
                conn = java.sql.DriverManager.getConnection(effectiveUrl, props);
            }
            DatabaseMetaData md = conn.getMetaData();
            String product = md.getDatabaseProductName();
            String version = md.getDatabaseProductVersion();
            long elapsed = System.currentTimeMillis() - start;
            String okMsg = tunnel != null ? "连接成功（已通过 SSH 隧道转发）" : "连接成功";
            return new TestConnectionResult(true, okMsg, product, version, elapsed);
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

    private HikariDataSource createHikariPool(MigDatasource ds, SshTunnelConfig sshCfg) {
        String plainPwd = cryptoUtil.decrypt(ds.getPasswordEnc());
        String effectiveUrl = ds.getJdbcUrl();
        if (sshCfg != null) {
            try {
                int localPort = sshTunnelManager.ensureTunnel(ds.getId(), sshCfg);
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
            int sshMinIdle = properties != null && properties.getSshMinimumIdle() > 0
                    ? Math.min(poolSize, properties.getSshMinimumIdle()) : 4;
            long sshTimeout = properties != null && properties.getSshConnectionTimeoutMs() >= 5000L
                    ? properties.getSshConnectionTimeoutMs() : 45000L;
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
        applyConnectTimeoutProps(ds.getDbType(), effectiveUrl, connProps, false);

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

    private void applyConnectTimeoutProps(String dbType, String jdbcUrl, Properties props, boolean isQuickTest) {
        String dt = dbType != null ? dbType.trim().toUpperCase() : "";
        String urlLower = jdbcUrl != null ? jdbcUrl.trim().toLowerCase() : "";
        if ("ORACLE".equals(dt) || urlLower.startsWith("jdbc:oracle:")) {
            setPropIfAbsentInUrl(props, urlLower, "oracle.net.CONNECT_TIMEOUT", "5000");
            setPropIfAbsentInUrl(props, urlLower, "oracle.jdbc.fanEnabled", "false");
            int readMs = isQuickTest ? 30000 : (properties != null && properties.getOracleReadTimeoutMs() > 0
                    ? properties.getOracleReadTimeoutMs() : 300000);
            setPropIfAbsentInUrl(props, urlLower, "oracle.jdbc.ReadTimeout", String.valueOf(readMs));
            if (!isQuickTest) {
                // Prevent Oracle JDBC from silently falling back to fetchSize=1 on tables with LONG/RAW columns
                setPropIfAbsentInUrl(props, urlLower, "oracle.jdbc.useFetchSizeWithLongColumn", "true");
                setPropIfAbsentInUrl(props, urlLower, "oracle.net.disableOob", "true");
            }
        } else if ("DM8".equals(dt) || urlLower.startsWith("jdbc:dm:")) {
            setPropIfAbsentInUrl(props, urlLower, "connectTimeout", "5000");
            if (!isQuickTest) {
                // DM8 high-speed batch binding optimization (pure client JDBC protocol tuning)
                setPropIfAbsentInUrl(props, urlLower, "batchType", "1");
                setPropIfAbsentInUrl(props, urlLower, "rwSeparate", "false");
                setPropIfAbsentInUrl(props, urlLower, "compress", "0");
            }
        } else if ("OPENGAUSS".equals(dt) || urlLower.startsWith("jdbc:opengauss:")) {
            setPropIfAbsentInUrl(props, urlLower, "connectTimeout", isQuickTest ? "10" : "25");
            // openGauss JDBC driver enables native wire-protocol batchMode=on by default,
            // which is mutually exclusive with PostgreSQL's reWriteBatchedInserts=true.
        } else if ("POSTGRESQL".equals(dt) || urlLower.startsWith("jdbc:postgresql:")) {
            setPropIfAbsentInUrl(props, urlLower, "connectTimeout", isQuickTest ? "10" : "25");
            setPropIfAbsentInUrl(props, urlLower, "reWriteBatchedInserts", "true");
        } else if ("MYSQL".equals(dt) || urlLower.startsWith("jdbc:mysql:")) {
            setPropIfAbsentInUrl(props, urlLower, "connectTimeout", "5000");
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
        long sshTimeout = properties != null ? properties.getSshConnectionTimeoutMs() : 45000L;
        int sshMinIdle = properties != null ? properties.getSshMinimumIdle() : 4;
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
    @AllArgsConstructor
    public static class TestConnectionResult {
        private boolean success;
        private String message;
        private String databaseProduct;
        private String databaseVersion;
        private long elapsedMs;
    }
}
