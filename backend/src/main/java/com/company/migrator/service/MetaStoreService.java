package com.company.migrator.service;

import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.ControlPlaneDataSourceConfig;
import com.company.migrator.config.HotSwappableControlDataSource;
import com.company.migrator.config.MetaStoreConfig;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.controller.SystemController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.datasource.SshTunnelConfig;
import com.company.migrator.engine.BatchOrchestrator;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 系统管控库（元数据存储库）管理服务：
 * - 查看当前管控库连接信息与全部 MIGZYZ_* 受管表（V1 基线 + V2+ 增量建表）的实时行数
 * - 探测目标外部库（DM8 / openGauss / PostgreSQL / MySQL / Oracle / H2）连通性
 * - 一键在目标库初始化全部 MIGZYZ_* 表、无损迁移当前所有存量数据、落盘 meta-store.json 并在线热切换
 */
@Slf4j
@Service
public class MetaStoreService {
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> SUPPORTED_DDL_DB_TYPES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("DM8", "OPENGAUSS", "POSTGRESQL", "MYSQL", "ORACLE", "H2")));

    private final HotSwappableControlDataSource controlDs;
    private final ControlPlaneDataSourceConfig cpConfig;
    private final DynamicDataSourceManager dsManager;
    private final MigDatasourceMapper datasourceMapper;
    private final AesGcmCryptoUtil cryptoUtil;
    private final ObjectMapper objectMapper;
    private final AuditLogService auditLogService;
    private final ObjectProvider<BatchOrchestrator> batchOrchestratorProvider;

    @Autowired(required = false)
    private ObjectProvider<OverviewController> overviewControllerProvider;

    @Autowired(required = false)
    private ObjectProvider<SystemController> systemControllerProvider;

    @Autowired(required = false)
    private ObjectProvider<MappingJobService> mappingJobServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<BusinessModuleService> businessModuleServiceProvider;

    public MetaStoreService(HotSwappableControlDataSource controlDs,
                            ControlPlaneDataSourceConfig cpConfig,
                            DynamicDataSourceManager dsManager,
                            MigDatasourceMapper datasourceMapper,
                            AesGcmCryptoUtil cryptoUtil,
                            ObjectMapper objectMapper,
                            AuditLogService auditLogService,
                            ObjectProvider<BatchOrchestrator> batchOrchestratorProvider) {
        this.controlDs = controlDs;
        this.cpConfig = cpConfig;
        this.dsManager = dsManager;
        this.datasourceMapper = datasourceMapper;
        this.cryptoUtil = cryptoUtil;
        this.objectMapper = objectMapper;
        this.auditLogService = auditLogService;
        this.batchOrchestratorProvider = batchOrchestratorProvider;
    }

    public MetaStoreStatusVo getStatus() {
        MetaStoreConfig cur = controlDs.getCurrentConfig();
        MetaStoreStatusVo vo = new MetaStoreStatusVo();
        vo.setCurrentConfig(maskConfig(cur));
        vo.setConfigFilePath(formatRelativeConfigPath(cpConfig.getMetaStoreConfigFile()));
        vo.setTablePrefix(MetaStoreSchemaInitializer.TABLE_PREFIX);

        List<TableStatVo> stats = new ArrayList<TableStatVo>();
        long total = 0L;
        try (Connection conn = controlDs.getConnection()) {
            Map<String, Long> counts = MetaStoreSchemaInitializer.inspectTableCounts(
                    conn, cur.getDbType(), cur.getSchema());
            for (MetaStoreSchemaInitializer.TableDef td : MetaStoreSchemaInitializer.allManagedTables()) {
                long cnt = counts.getOrDefault(td.tableName, 0L);
                TableStatVo ts = new TableStatVo();
                ts.setTableName(td.tableName.toUpperCase());
                ts.setLabel(td.label);
                ts.setRowCount(Math.max(0L, cnt));
                ts.setExists(cnt >= 0L);
                stats.add(ts);
                if (cnt > 0L) total += cnt;
            }
        } catch (Exception e) {
            log.warn("读取管控库表行数统计失败: {}", e.getMessage());
        }
        vo.setTables(stats);
        vo.setTotalRows(total);
        return vo;
    }

    public MetaStoreDdlVo generateDdl(String dbType, String schema) {
        String dt = MetaStoreSchemaInitializer.normalizeDbType(dbType, null);
        if (!SUPPORTED_DDL_DB_TYPES.contains(dt)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "不支持的数据库方言: " + dbType);
        }
        String cleanSchema = MetaStoreSchemaInitializer.sanitizeSchema(schema);
        String sql = MetaStoreSchemaInitializer.generateFullDdlScript(dt, cleanSchema);
        MetaStoreDdlVo vo = new MetaStoreDdlVo();
        vo.setDbType(dt);
        vo.setSchema(cleanSchema);
        vo.setTablePrefix(MetaStoreSchemaInitializer.TABLE_PREFIX);
        vo.setTableCount(MetaStoreSchemaInitializer.allManagedTables().size());
        String suffix = "OPENGAUSS".equals(dt) ? "opengauss" : dt.toLowerCase();
        vo.setFileName("migzyz_init_" + suffix + (cleanSchema != null ? ("_" + cleanSchema.toLowerCase()) : "") + ".sql");
        vo.setSql(sql);
        return vo;
    }

    public DynamicDataSourceManager.TestConnectionResult testTarget(MetaStoreSwitchReq req) {
        MetaStoreConfig resolved = resolveTargetConfig(req);
        String plainPwd = decryptPlainPassword(resolved);
        return dsManager.testConnection(
                resolved.getDbType(),
                resolved.getJdbcUrl(),
                resolved.getDriverClass(),
                resolved.getDriverJar(),
                resolved.getUsername(),
                plainPwd,
                resolved.getExtParamsJson());
    }

    public synchronized MetaStoreSwitchResult migrateAndSwitch(MetaStoreSwitchReq req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标存储库配置不能为空");
        }
        BatchOrchestrator orchestrator = batchOrchestratorProvider != null
                ? batchOrchestratorProvider.getIfAvailable() : null;
        if (orchestrator != null && orchestrator.hasActiveBatches()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "当前存在正在执行的迁移批次，请等待任务完成或暂停/取消后再切换系统管控库");
        }
        MetaStoreConfig cur = controlDs.getCurrentConfig();
        MetaStoreConfig target = resolveTargetConfig(req);
        if (target.getJdbcUrl() == null || target.getJdbcUrl().trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标存储库 JDBC URL 不能为空");
        }
        boolean migrateData = req.getMigrateData() == null || req.getMigrateData();
        boolean overwriteTarget = req.getOverwriteTarget() == null || req.getOverwriteTarget();
        boolean switchImmediately = req.getSwitchImmediately() == null || req.getSwitchImmediately();

        boolean sameStore = isSameStore(cur, target);

        HikariDataSource newPool = null;
        MetaStoreSwitchResult result = new MetaStoreSwitchResult();
        result.setTargetDbType(target.getDbType());
        result.setTargetSchema(target.getSchema());
        result.setTargetJdbcUrl(DatasourceService.maskJdbcUrl(target.getJdbcUrl()));

        try {
            newPool = cpConfig.buildHikariPool(target);

            // 1. Initialize all managed MIGZYZ_* tables (V1 baseline + V2+ incremental CREATE_TABLE) on target DB
            try (Connection tgtConn = newPool.getConnection()) {
                int createdTables = MetaStoreSchemaInitializer.ensureSchema(tgtConn, target.getDbType(), target.getSchema());
                result.setCreatedTables(createdTables);
            }

            // 2. Migrate all managed MIGZYZ_* tables from current control-plane DB -> target DB
            if (migrateData && !sameStore) {
                long totalMigrated = 0L;
                try (Connection srcConn = controlDs.getConnection();
                     Connection tgtConn = newPool.getConnection()) {
                    String srcDbType = MetaStoreSchemaInitializer.normalizeDbType(cur.getDbType(), srcConn);
                    String tgtDbType = MetaStoreSchemaInitializer.normalizeDbType(target.getDbType(), tgtConn);
                    MetaStoreSchemaInitializer.applySchemaContext(tgtConn, tgtDbType, target.getSchema());
                    for (MetaStoreSchemaInitializer.TableDef td : MetaStoreSchemaInitializer.allManagedTables()) {
                        String srcRef = MetaStoreSchemaInitializer.qualifyTable(
                                srcDbType, cur.getSchema(), td.tableName);
                        String tgtRef = MetaStoreSchemaInitializer.qualifyTable(
                                tgtDbType, target.getSchema(), td.tableName);
                        if (!MetaStoreSchemaInitializer.tableExists(srcConn, srcDbType, cur.getSchema(), td.tableName)) {
                            log.warn("源管控库中未找到表 {}，跳过存量数据迁移（目标表已按最新结构初始化）", td.tableName.toUpperCase());
                            TableMigrateDetail detail = new TableMigrateDetail();
                            detail.setTableName(td.tableName.toUpperCase());
                            detail.setLabel(td.label);
                            detail.setSourceRows(0L);
                            detail.setMigratedRows(0L);
                            detail.setTargetRows(MetaStoreSchemaInitializer.countRows(tgtConn, tgtRef));
                            result.getTableDetails().add(detail);
                            continue;
                        }
                        long srcRows = MetaStoreSchemaInitializer.countRows(srcConn, srcRef);
                        long copied = MetaStoreSchemaInitializer.copyTableData(
                                srcConn, srcRef, tgtConn, tgtRef,
                                tgtDbType,
                                overwriteTarget);
                        long tgtRowsAfter = MetaStoreSchemaInitializer.countRows(tgtConn, tgtRef);
                        if (srcRows != copied || (overwriteTarget && tgtRowsAfter != srcRows)) {
                            throw new BizException(ErrorCode.ENGINE_ERR,
                                    String.format("管控表 %s 迁移校验不一致: 源=%d, 迁入=%d, 目标=%d",
                                            td.tableName.toUpperCase(), srcRows, copied, tgtRowsAfter));
                        }
                        TableMigrateDetail detail = new TableMigrateDetail();
                        detail.setTableName(td.tableName.toUpperCase());
                        detail.setLabel(td.label);
                        detail.setSourceRows(srcRows);
                        detail.setMigratedRows(copied);
                        detail.setTargetRows(tgtRowsAfter);
                        result.getTableDetails().add(detail);
                        totalMigrated += copied;
                    }
                }
                result.setTotalMigratedRows(totalMigrated);
            }

            // 3. Persist meta-store.json (password encrypted, plaintext stripped)
            target.setPassword(null);
            target.setTablePrefix(MetaStoreSchemaInitializer.TABLE_PREFIX);
            target.setUpdatedAt(LocalDateTime.now().format(DT_FMT));
            Path cfgFile = cpConfig.getMetaStoreConfigFile();
            Files.createDirectories(cfgFile.getParent());
            String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(target);
            Files.write(cfgFile, json.getBytes(StandardCharsets.UTF_8));

            // 4. Hot-swap live DataSource pool
            if (switchImmediately) {
                controlDs.hotSwap(newPool, target);
                newPool = null; // ownership transferred to controlDs
                invalidateCachesAfterSwitch();
                result.setSwitched(true);
                auditLogService.recordSuccess("META_STORE", "SWITCH_STORAGE",
                        target.getDbType() + (target.getSchema() != null ? "." + target.getSchema() : ""),
                        null,
                        String.format("切换系统管控库至 %s (%s)，建表 %d 张，迁移存量数据 %d 条",
                                target.getDbType(), DatasourceService.maskJdbcUrl(target.getJdbcUrl()),
                                result.getCreatedTables(), result.getTotalMigratedRows()));
            } else {
                result.setSwitched(false);
            }
            return result;
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            log.error("切换系统管控库失败: {}", e.getMessage(), e);
            throw new BizException(ErrorCode.ENGINE_ERR, "初始化或切换系统管控库失败: " + e.getMessage(), e);
        } finally {
            if (newPool != null) {
                try {
                    newPool.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private MetaStoreConfig resolveTargetConfig(MetaStoreSwitchReq req) {
        MetaStoreConfig out = new MetaStoreConfig();
        MetaStoreConfig cur = controlDs.getCurrentConfig();

        if ("EMBEDDED_H2".equalsIgnoreCase(req.getStorageType())) {
            return cpConfig.buildDefaultEmbeddedH2Config();
        }

        MigDatasource refDs = null;
        if (req.getCopyFromDatasourceId() != null) {
            refDs = datasourceMapper.selectById(req.getCopyFromDatasourceId());
        }

        out.setStorageType("EXTERNAL_DB");
        String dbType = firstNonBlank(req.getDbType(), refDs != null ? refDs.getDbType() : null, "DM8").toUpperCase();
        out.setDbType(dbType);
        out.setHost(firstNonBlank(req.getHost(), refDs != null ? refDs.getHost() : null, null));
        out.setPort(req.getPort() != null ? req.getPort() : (refDs != null ? refDs.getPort() : null));
        out.setDatabaseName(firstNonBlank(req.getDatabaseName(), refDs != null ? refDs.getDatabaseName() : null, null));
        out.setSchema(MetaStoreSchemaInitializer.sanitizeSchema(
                firstNonBlank(req.getSchema(), refDs != null ? refDs.getDefaultSchema() : null, null)));
        String fallbackUrl = (refDs != null && refDs.getJdbcUrl() != null && !refDs.getJdbcUrl().trim().isEmpty())
                ? refDs.getJdbcUrl()
                : (cur != null ? cur.getJdbcUrl() : null);
        String resolvedUrl = firstNonBlank(req.getJdbcUrl(), refDs != null ? refDs.getJdbcUrl() : null, null);
        out.setJdbcUrl(DatasourceService.resolveJdbcUrlForSave(resolvedUrl, fallbackUrl));
        out.setDriverClass(firstNonBlank(req.getDriverClass(), refDs != null ? refDs.getDriverClass() : null,
                ControlPlaneDataSourceConfig.resolveDriverClass(dbType, out.getJdbcUrl(), null)));
        out.setDriverJar(firstNonBlank(req.getDriverJar(), refDs != null ? refDs.getDriverJar() : null, null));
        out.setUsername(firstNonBlank(req.getUsername(), refDs != null ? refDs.getUsername() : null, null));
        String existingExt = (refDs != null && refDs.getExtParamsJson() != null && !refDs.getExtParamsJson().trim().isEmpty())
                ? refDs.getExtParamsJson()
                : (cur != null ? cur.getExtParamsJson() : null);
        String rawExt = firstNonBlank(req.getExtParamsJson(), refDs != null ? refDs.getExtParamsJson() : null, null);
        out.setExtParamsJson(prepareExtParamsForRuntime(rawExt, existingExt));
        out.setTablePrefix(MetaStoreSchemaInitializer.TABLE_PREFIX);

        // Encrypt / preserve password cleanly
        if (req.getPassword() != null && !req.getPassword().isEmpty() && !"******".equals(req.getPassword())) {
            out.setPasswordEnc(cryptoUtil.encrypt(req.getPassword()));
        } else if (refDs != null && refDs.getPasswordEnc() != null && !refDs.getPasswordEnc().isEmpty()) {
            out.setPasswordEnc(refDs.getPasswordEnc());
        } else if (cur != null && cur.getPasswordEnc() != null) {
            out.setPasswordEnc(cur.getPasswordEnc());
        } else {
            out.setPasswordEnc(cryptoUtil.encrypt(""));
        }
        return out;
    }

    private String decryptPlainPassword(MetaStoreConfig cfg) {
        if (cfg.getPassword() != null && !cfg.getPassword().isEmpty() && !"******".equals(cfg.getPassword())) {
            return cfg.getPassword();
        }
        if (cfg.getPasswordEnc() != null && !cfg.getPasswordEnc().isEmpty()) {
            return cryptoUtil.decrypt(cfg.getPasswordEnc());
        }
        return "";
    }

    private MetaStoreConfig maskConfig(MetaStoreConfig src) {
        MetaStoreConfig copy = new MetaStoreConfig();
        if (src == null) return copy;
        copy.setStorageType(src.getStorageType());
        copy.setDbType(src.getDbType());
        copy.setHost(src.getHost());
        copy.setPort(src.getPort());
        copy.setDatabaseName(src.getDatabaseName());
        copy.setSchema(src.getSchema());
        copy.setJdbcUrl(DatasourceService.maskJdbcUrl(src.getJdbcUrl()));
        copy.setDriverClass(src.getDriverClass());
        copy.setDriverJar(src.getDriverJar());
        copy.setUsername(src.getUsername());
        copy.setPassword("******");
        copy.setPasswordEnc(null);
        copy.setExtParamsJson(maskExtSsh(src.getExtParamsJson()));
        copy.setTablePrefix(MetaStoreSchemaInitializer.TABLE_PREFIX);
        copy.setUpdatedAt(src.getUpdatedAt());
        return copy;
    }

    private String prepareExtParamsForRuntime(String reqExt, String existingExt) {
        if (reqExt == null || reqExt.trim().isEmpty()) {
            return null;
        }
        try {
            SshTunnelConfig cfg = objectMapper.readValue(reqExt, SshTunnelConfig.class);
            SshTunnelConfig prev = null;
            if (existingExt != null && !existingExt.trim().isEmpty()) {
                try {
                    prev = objectMapper.readValue(existingExt, SshTunnelConfig.class);
                } catch (Exception ignored) {
                    prev = null;
                }
            }
            if (cfg.getSshPassword() != null && !cfg.getSshPassword().isEmpty() && !"******".equals(cfg.getSshPassword())) {
                cfg.setSshPasswordEnc(cryptoUtil.encrypt(cfg.getSshPassword()));
            } else if (cfg.getSshPasswordEnc() == null || cfg.getSshPasswordEnc().isEmpty()) {
                if (prev != null && prev.getSshPasswordEnc() != null && !prev.getSshPasswordEnc().isEmpty()) {
                    cfg.setSshPasswordEnc(prev.getSshPasswordEnc());
                } else if (prev != null && prev.getSshPassword() != null && !prev.getSshPassword().isEmpty()
                        && !"******".equals(prev.getSshPassword())) {
                    cfg.setSshPasswordEnc(cryptoUtil.encrypt(prev.getSshPassword()));
                }
            }
            cfg.setSshPassword(null);

            if (cfg.getSshPassphrase() != null && !cfg.getSshPassphrase().isEmpty() && !"******".equals(cfg.getSshPassphrase())) {
                cfg.setSshPassphraseEnc(cryptoUtil.encrypt(cfg.getSshPassphrase()));
            } else if (cfg.getSshPassphraseEnc() == null || cfg.getSshPassphraseEnc().isEmpty()) {
                if (prev != null && prev.getSshPassphraseEnc() != null && !prev.getSshPassphraseEnc().isEmpty()) {
                    cfg.setSshPassphraseEnc(prev.getSshPassphraseEnc());
                } else if (prev != null && prev.getSshPassphrase() != null && !prev.getSshPassphrase().isEmpty()
                        && !"******".equals(prev.getSshPassphrase())) {
                    cfg.setSshPassphraseEnc(cryptoUtil.encrypt(prev.getSshPassphrase()));
                }
            }
            cfg.setSshPassphrase(null);

            if (prev != null && DatasourceService.isMaskedPrivateKeyPath(cfg.getSshPrivateKeyPath(), prev.getSshPrivateKeyPath())) {
                cfg.setSshPrivateKeyPath(prev.getSshPrivateKeyPath());
            }
            return objectMapper.writeValueAsString(cfg);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private String maskExtSsh(String ext) {
        if (ext == null || ext.trim().isEmpty()) return ext;
        try {
            SshTunnelConfig c = objectMapper.readValue(ext, SshTunnelConfig.class);
            if ((c.getSshPasswordEnc() != null && !c.getSshPasswordEnc().isEmpty())
                    || (c.getSshPassword() != null && !c.getSshPassword().isEmpty())) {
                c.setSshPassword("******");
            }
            c.setSshPasswordEnc(null);
            if ((c.getSshPassphraseEnc() != null && !c.getSshPassphraseEnc().isEmpty())
                    || (c.getSshPassphrase() != null && !c.getSshPassphrase().isEmpty())) {
                c.setSshPassphrase("******");
            }
            c.setSshPassphraseEnc(null);
            if (c.getSshPrivateKeyPath() != null && !c.getSshPrivateKeyPath().trim().isEmpty()) {
                c.setSshPrivateKeyPath(DatasourceService.maskPrivateKeyPath(c.getSshPrivateKeyPath()));
            }
            return objectMapper.writeValueAsString(c);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private String formatRelativeConfigPath(Path cfgFile) {
        if (cfgFile == null) {
            return "./data/" + ControlPlaneDataSourceConfig.META_STORE_FILE;
        }
        try {
            Path cwd = Paths.get("").toAbsolutePath().normalize();
            Path abs = cfgFile.toAbsolutePath().normalize();
            if (abs.startsWith(cwd)) {
                Path rel = cwd.relativize(abs);
                String normalized = rel.toString().replace('\\', '/');
                return normalized.startsWith("./") ? normalized : ("./" + normalized);
            }
        } catch (Exception ignored) {
        }
        Path parent = cfgFile.getParent();
        String dirName = (parent != null && parent.getFileName() != null)
                ? parent.getFileName().toString() : "data";
        String fileName = cfgFile.getFileName() != null
                ? cfgFile.getFileName().toString() : ControlPlaneDataSourceConfig.META_STORE_FILE;
        return "./" + dirName + "/" + fileName;
    }

    private boolean isSameStore(MetaStoreConfig a, MetaStoreConfig b) {
        if (a == null || b == null) return false;
        String urlA = a.getJdbcUrl() != null ? a.getJdbcUrl().trim().toLowerCase() : "";
        String urlB = b.getJdbcUrl() != null ? b.getJdbcUrl().trim().toLowerCase() : "";
        String scA = a.getSchema() != null ? a.getSchema().trim().toLowerCase() : "";
        String scB = b.getSchema() != null ? b.getSchema().trim().toLowerCase() : "";
        return urlA.equals(urlB) && scA.equals(scB);
    }

    private String firstNonBlank(String a, String b, String c) {
        if (a != null && !a.trim().isEmpty()) return a.trim();
        if (b != null && !b.trim().isEmpty()) return b.trim();
        return c;
    }

    private void invalidateCachesAfterSwitch() {
        final OverviewController oc = overviewControllerProvider != null
                ? overviewControllerProvider.getIfAvailable() : null;
        final SystemController sc = systemControllerProvider != null
                ? systemControllerProvider.getIfAvailable() : null;
        final MappingJobService mjs = mappingJobServiceProvider != null
                ? mappingJobServiceProvider.getIfAvailable() : null;
        final BusinessModuleService bms = businessModuleServiceProvider != null
                ? businessModuleServiceProvider.getIfAvailable() : null;
        if (oc != null) {
            oc.invalidateCache();
        }
        if (sc != null) {
            sc.invalidateCountsCache();
        }
        if (mjs != null) {
            mjs.refreshSchemaCapabilitiesAndClearCaches();
        }
        if (bms != null) {
            bms.invalidateCache();
        }
        if ((oc != null || sc != null || mjs != null || bms != null)
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    if (oc != null) {
                        oc.invalidateCache();
                    }
                    if (sc != null) {
                        sc.invalidateCountsCache();
                    }
                    if (mjs != null) {
                        mjs.refreshSchemaCapabilitiesAndClearCaches();
                    }
                    if (bms != null) {
                        bms.invalidateCache();
                    }
                }
            });
        }
    }

    @Data
    public static class MetaStoreStatusVo {
        private MetaStoreConfig currentConfig;
        private String configFilePath;
        private String tablePrefix;
        private List<TableStatVo> tables = new ArrayList<TableStatVo>();
        private long totalRows;
    }

    @Data
    public static class TableStatVo {
        private String tableName;
        private String label;
        private long rowCount;
        private boolean exists;
    }

    @Data
    public static class MetaStoreSwitchReq {
        private String storageType = "EXTERNAL_DB"; // EMBEDDED_H2 | EXTERNAL_DB
        private Long copyFromDatasourceId;
        private String dbType;
        private String host;
        private Integer port;
        private String databaseName;
        private String schema;
        private String jdbcUrl;
        private String driverClass;
        private String driverJar;
        private String username;
        private String password;
        private String extParamsJson;
        private Boolean migrateData = true;
        private Boolean overwriteTarget = true;
        private Boolean switchImmediately = true;
    }

    @Data
    public static class TableMigrateDetail {
        private String tableName;
        private String label;
        private long sourceRows;
        private long migratedRows;
        private long targetRows;
    }

    @Data
    public static class MetaStoreSwitchResult {
        private boolean switched;
        private String targetDbType;
        private String targetSchema;
        private String targetJdbcUrl;
        private int createdTables;
        private long totalMigratedRows;
        private List<TableMigrateDetail> tableDetails = new ArrayList<TableMigrateDetail>();
    }

    @Data
    public static class MetaStoreDdlVo {
        private String dbType;
        private String schema;
        private String tablePrefix;
        private int tableCount;
        private String fileName;
        private String sql;
    }
}
