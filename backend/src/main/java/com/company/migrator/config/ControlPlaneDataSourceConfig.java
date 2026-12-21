package com.company.migrator.config;

import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.datasource.DynamicDriverLoader;
import com.company.migrator.datasource.SshTunnelConfig;
import com.company.migrator.datasource.SshTunnelManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

/**
 * 管控库数据源启动装配：
 * - 若 ${migrator.work-dir}/meta-store.json 存在，则加载外部管控库（如 DM8 / openGauss / PostgreSQL / MySQL / Oracle）
 * - 否则默认使用内嵌 H2 管控库（同时自动兼容单元/集成测试覆盖 spring.datasource.url）
 * - 启动时自动执行 MetaStoreSchemaInitializer.ensureSchema 初始化全部 15 张 MIGZYZ_* 表
 */
@Configuration
public class ControlPlaneDataSourceConfig {
    private static final Logger log = LoggerFactory.getLogger(ControlPlaneDataSourceConfig.class);
    public static final String META_STORE_FILE = "meta-store.json";
    public static final long CONTROL_PLANE_SSH_ID = -999L;

    private final WorkDirManager workDirManager;
    private final AesGcmCryptoUtil cryptoUtil;
    private final DynamicDriverLoader driverLoader;
    private final SshTunnelManager sshTunnelManager;
    private final ObjectMapper objectMapper;

    @Value("${spring.datasource.url:}")
    private String springDatasourceUrl;

    @Value("${spring.datasource.username:sa}")
    private String springDatasourceUsername;

    @Value("${spring.datasource.password:}")
    private String springDatasourcePassword;

    @Value("${spring.datasource.hikari.maximum-pool-size:24}")
    private int hikariMaxPoolSize;

    @Value("${spring.datasource.hikari.minimum-idle:4}")
    private int hikariMinIdle;

    @Value("${spring.datasource.hikari.connection-timeout:15000}")
    private long hikariConnectionTimeoutMs;

    public ControlPlaneDataSourceConfig(WorkDirManager workDirManager,
                                        AesGcmCryptoUtil cryptoUtil,
                                        DynamicDriverLoader driverLoader,
                                        SshTunnelManager sshTunnelManager,
                                        ObjectMapper objectMapper) {
        this.workDirManager = workDirManager;
        this.cryptoUtil = cryptoUtil;
        this.driverLoader = driverLoader;
        this.sshTunnelManager = sshTunnelManager;
        this.objectMapper = objectMapper;
    }

    @Bean
    @Primary
    public HotSwappableControlDataSource controlPlaneDataSource() {
        MetaStoreConfig cfg = loadBootstrapConfig();
        HikariDataSource pool = buildHikariPool(cfg);
        try (Connection conn = pool.getConnection()) {
            MetaStoreSchemaInitializer.ensureSchema(conn, cfg.getDbType(), cfg.getSchema());
            if ("H2".equalsIgnoreCase(cfg.getDbType())) {
                MetaStoreSchemaInitializer.autoMigrateLegacyH2PrefixIfNeeded(conn);
            }
        } catch (Exception e) {
            log.error("Failed to initialize control-plane schema for {} ({}): {}",
                    cfg.getDbType(), cfg.getJdbcUrl(), e.getMessage());
            throw new IllegalStateException("初始化系统管控库表结构失败: " + e.getMessage(), e);
        }
        return new HotSwappableControlDataSource(pool, cfg);
    }

    public Path getMetaStoreConfigFile() {
        return workDirManager.getWorkDir().resolve(META_STORE_FILE);
    }

    public MetaStoreConfig buildDefaultEmbeddedH2Config() {
        MetaStoreConfig cfg = new MetaStoreConfig();
        cfg.setStorageType("EMBEDDED_H2");
        cfg.setDbType("H2");
        String defaultUrl = (springDatasourceUrl != null && !springDatasourceUrl.trim().isEmpty())
                ? springDatasourceUrl.trim()
                : ("jdbc:h2:file:" + workDirManager.getWorkDir().toString()
                        + "/mig_meta;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=FALSE");
        cfg.setJdbcUrl(defaultUrl);
        cfg.setDriverClass("org.h2.Driver");
        cfg.setUsername(springDatasourceUsername != null ? springDatasourceUsername : "sa");
        String rawPwd = springDatasourcePassword != null ? springDatasourcePassword : "";
        cfg.setPasswordEnc(rawPwd.isEmpty() ? "" : cryptoUtil.encrypt(rawPwd));
        cfg.setTablePrefix(MetaStoreSchemaInitializer.TABLE_PREFIX);
        return cfg;
    }

    public MetaStoreConfig loadBootstrapConfig() {
        Path file = getMetaStoreConfigFile();
        if (Files.exists(file)) {
            try {
                String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                MetaStoreConfig parsed = objectMapper.readValue(json, MetaStoreConfig.class);
                if (parsed != null && parsed.getJdbcUrl() != null && !parsed.getJdbcUrl().trim().isEmpty()) {
                    parsed.setTablePrefix(MetaStoreSchemaInitializer.TABLE_PREFIX);
                    log.info("Loaded control-plane MetaStore config from {}: type={}, dbType={}, schema={}",
                            file.toAbsolutePath(), parsed.getStorageType(), parsed.getDbType(), parsed.getSchema());
                    return parsed;
                }
            } catch (Exception e) {
                log.warn("Failed reading {}, falling back to embedded H2: {}", file, e.getMessage());
            }
        }
        return buildDefaultEmbeddedH2Config();
    }

    public HikariDataSource buildHikariPool(MetaStoreConfig cfg) {
        String plainPwd = (cfg.getPassword() != null && !cfg.getPassword().isEmpty() && !"******".equals(cfg.getPassword()))
                ? cfg.getPassword()
                : (cfg.getPasswordEnc() != null && !cfg.getPasswordEnc().isEmpty()
                        ? cryptoUtil.decrypt(cfg.getPasswordEnc()) : "");
        String effectiveUrl = cfg.getJdbcUrl();

        SshTunnelConfig sshCfg = SshTunnelConfig.parse(cfg.getExtParamsJson(), objectMapper);
        if (sshCfg != null) {
            try {
                int localPort = sshTunnelManager.ensureTunnel(CONTROL_PLANE_SSH_ID, sshCfg);
                int remotePort = sshCfg.getSshRemotePort() != null && sshCfg.getSshRemotePort() > 0
                        ? sshCfg.getSshRemotePort() : (cfg.getPort() != null ? cfg.getPort() : 5432);
                effectiveUrl = SshTunnelConfig.rewriteJdbcUrl(effectiveUrl, sshCfg.getSshRemoteHost(), remotePort, localPort);
            } catch (Exception e) {
                throw new IllegalStateException("建立系统管控库 SSH 隧道失败: " + e.getMessage(), e);
            }
        }

        String dbType = cfg.getDbType() != null ? cfg.getDbType().trim().toUpperCase() : "H2";
        String driverClass = resolveDriverClass(dbType, effectiveUrl, cfg.getDriverClass());

        HikariConfig hc = new HikariConfig();
        hc.setPoolName("ControlPlane-" + dbType + "-" + (System.currentTimeMillis() % 10000));
        int maxPool = Math.max(12, hikariMaxPoolSize > 0 ? hikariMaxPoolSize : 24);
        int minIdle = Math.max(2, Math.min(maxPool, hikariMinIdle > 0 ? hikariMinIdle : 4));
        hc.setMaximumPoolSize(maxPool);
        hc.setMinimumIdle(minIdle);
        hc.setConnectionTimeout(hikariConnectionTimeoutMs > 0 ? hikariConnectionTimeoutMs : 15000L);
        hc.setIdleTimeout(300000L);
        hc.setMaxLifetime(600000L);
        if ("ORACLE".equals(dbType) || "DM8".equals(dbType)) {
            hc.setConnectionTestQuery("SELECT 1 FROM DUAL");
        }
        if ("DM8".equals(dbType) && cfg.getSchema() != null && !cfg.getSchema().trim().isEmpty()) {
            hc.setConnectionInitSql("SET SCHEMA \"" + cfg.getSchema().trim().toUpperCase() + "\"");
        } else if (("OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType))
                && cfg.getSchema() != null && !cfg.getSchema().trim().isEmpty()) {
            hc.setConnectionInitSql("SET search_path TO \"" + cfg.getSchema().trim() + "\", public");
        }

        Properties connProps = new Properties();
        if ("DM8".equals(dbType)) {
            connProps.setProperty("connectTimeout", "5000");
        } else if ("ORACLE".equals(dbType)) {
            connProps.setProperty("oracle.net.CONNECT_TIMEOUT", "5000");
            connProps.setProperty("oracle.jdbc.fanEnabled", "false");
            connProps.setProperty("oracle.net.disableOob", "true");
            com.company.migrator.datasource.DynamicDataSourceManager.applySafeOracleClientIdentity(
                    connProps, effectiveUrl != null ? effectiveUrl.toLowerCase() : "");
        } else if ("OPENGAUSS".equals(dbType) || "POSTGRESQL".equals(dbType)) {
            connProps.setProperty("connectTimeout", "5");
        }

        Driver driver = driverLoader.resolveDriver(cfg.getDriverJar(), driverClass);
        if (driver != null) {
            SimpleDriverDataSource sds = new SimpleDriverDataSource(driver, effectiveUrl, cfg.getUsername(), plainPwd);
            if (!connProps.isEmpty()) {
                sds.setConnectionProperties(connProps);
            }
            hc.setDataSource(sds);
        } else {
            hc.setJdbcUrl(effectiveUrl);
            hc.setUsername(cfg.getUsername());
            hc.setPassword(plainPwd);
            if (driverClass != null && !driverClass.isEmpty()) {
                hc.setDriverClassName(driverClass);
            }
        }
        return new HikariDataSource(hc);
    }

    public static String resolveDriverClass(String dbType, String jdbcUrl, String explicit) {
        if (explicit != null && !explicit.trim().isEmpty()) {
            return explicit.trim();
        }
        String url = jdbcUrl != null ? jdbcUrl.toLowerCase() : "";
        if (url.startsWith("jdbc:dm:") || "DM8".equals(dbType)) return "dm.jdbc.driver.DmDriver";
        if (url.startsWith("jdbc:opengauss:") || "OPENGAUSS".equals(dbType)) return "org.opengauss.Driver";
        if (url.startsWith("jdbc:postgresql:") || "POSTGRESQL".equals(dbType)) return "org.postgresql.Driver";
        if (url.startsWith("jdbc:oracle:") || "ORACLE".equals(dbType)) return "oracle.jdbc.OracleDriver";
        if (url.startsWith("jdbc:mysql:") || "MYSQL".equals(dbType)) return "com.mysql.cj.jdbc.Driver";
        if (url.startsWith("jdbc:h2:") || "H2".equals(dbType)) return "org.h2.Driver";
        return null;
    }
}
