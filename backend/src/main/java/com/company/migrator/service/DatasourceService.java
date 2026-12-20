package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.datasource.SshTunnelConfig;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Pattern;
import lombok.Data;
import org.springframework.stereotype.Service;

@Service
public class DatasourceService {
    private static final Pattern JDBC_PARAM_PWD_PATTERN =
            Pattern.compile("(?i)((?:^|[?&;])(?:password|passwd|pwd)=)([^&;\\s#]+)");
    private static final Pattern JDBC_USERINFO_PWD_PATTERN =
            Pattern.compile("(://[^/?#@:\\s]+:)([^/?#@\\s]+)(@)");
    private static final Pattern JDBC_ORACLE_USER_PWD_PATTERN =
            Pattern.compile("(?i)(jdbc:oracle:[^:@\\s]+:[^/@\\s]+/)([^@\\s]+)(@)");

    private final MigDatasourceMapper mapper;
    private final MigProjectMapper projectMapper;
    private final DynamicDataSourceManager dsManager;
    private final AesGcmCryptoUtil cryptoUtil;
    private final ObjectMapper objectMapper;

    public DatasourceService(MigDatasourceMapper mapper, MigProjectMapper projectMapper,
                             DynamicDataSourceManager dsManager, AesGcmCryptoUtil cryptoUtil,
                             ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.projectMapper = projectMapper;
        this.dsManager = dsManager;
        this.cryptoUtil = cryptoUtil;
        this.objectMapper = objectMapper;
    }

    public List<MigDatasource> listAll() {
        List<MigDatasource> list = mapper.selectList(
                new LambdaQueryWrapper<MigDatasource>().orderByDesc(MigDatasource::getUpdatedAt));
        for (MigDatasource ds : list) {
            maskDatasourceForResponse(ds);
        }
        return list;
    }

    public MigDatasource getEntityRaw(Long id) {
        MigDatasource ds = mapper.selectById(id);
        if (ds == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "数据源不存在: " + id);
        }
        return ds;
    }

    public MigDatasource create(DatasourceUpsertReq req) {
        MigDatasource entity = new MigDatasource();
        copyFields(req, entity, null, null);
        entity.setPasswordEnc(cryptoUtil.encrypt(req.getPassword() != null ? req.getPassword() : ""));
        if ("SUCCESS".equalsIgnoreCase(req.getLastTestStatus()) || "FAILED".equalsIgnoreCase(req.getLastTestStatus())) {
            entity.setLastTestStatus(req.getLastTestStatus().toUpperCase());
            entity.setLastTestTime(LocalDateTime.now());
        }
        entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        mapper.insert(entity);
        maskDatasourceForResponse(entity);
        return entity;
    }

    public MigDatasource update(Long id, DatasourceUpsertReq req) {
        MigDatasource existing = getEntityRaw(id);
        String oldExt = existing.getExtParamsJson();
        String oldJdbcUrl = existing.getJdbcUrl();
        copyFields(req, existing, oldExt, oldJdbcUrl);
        if (req.getPassword() != null && !req.getPassword().isEmpty() && !"******".equals(req.getPassword())) {
            existing.setPasswordEnc(cryptoUtil.encrypt(req.getPassword()));
        }
        if ("SUCCESS".equalsIgnoreCase(req.getLastTestStatus()) || "FAILED".equalsIgnoreCase(req.getLastTestStatus())) {
            existing.setLastTestStatus(req.getLastTestStatus().toUpperCase());
            existing.setLastTestTime(LocalDateTime.now());
        }
        existing.setUpdatedAt(LocalDateTime.now());
        mapper.updateById(existing);
        dsManager.evict(id);
        maskDatasourceForResponse(existing);
        return existing;
    }

    public void delete(Long id) {
        Long refCount = projectMapper.selectCount(
                new LambdaQueryWrapper<MigProject>()
                        .eq(MigProject::getSourceDsId, id)
                        .or()
                        .eq(MigProject::getTargetDsId, id));
        if (refCount != null && refCount > 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "该数据源正被迁移项目引用，无法删除");
        }
        mapper.deleteById(id);
        dsManager.evict(id);
    }

    public DynamicDataSourceManager.TestConnectionResult test(DatasourceUpsertReq req) {
        String plainPwd = req.getPassword();
        String existingExt = null;
        String effectiveJdbcUrl = req.getJdbcUrl();
        if (req.getId() != null) {
            MigDatasource existing = getEntityRaw(req.getId());
            existingExt = existing.getExtParamsJson();
            if (plainPwd == null || plainPwd.isEmpty() || "******".equals(plainPwd)) {
                plainPwd = cryptoUtil.decrypt(existing.getPasswordEnc());
            }
            effectiveJdbcUrl = resolveJdbcUrlForSave(req.getJdbcUrl(), existing.getJdbcUrl());
        }
        String mergedExt = prepareExtParamsForRuntime(req.getExtParamsJson(), existingExt);
        DynamicDataSourceManager.TestConnectionResult res = dsManager.testConnection(
                req.getDbType(), effectiveJdbcUrl, req.getDriverClass(),
                req.getDriverJar(), req.getUsername(), plainPwd, mergedExt);
        if (req.getId() != null) {
            MigDatasource upd = new MigDatasource();
            upd.setId(req.getId());
            upd.setLastTestStatus(res.isSuccess() ? "SUCCESS" : "FAILED");
            upd.setLastTestTime(LocalDateTime.now());
            mapper.updateById(upd);
        }
        return res;
    }

    private void copyFields(DatasourceUpsertReq req, MigDatasource e,
                            String existingExtParamsJson, String existingJdbcUrl) {
        e.setName(req.getName());
        e.setRole(req.getRole() != null ? req.getRole() : "BOTH");
        e.setDbType(req.getDbType() != null ? req.getDbType().toUpperCase() : "GENERIC");
        e.setHost(req.getHost());
        e.setPort(req.getPort());
        e.setDatabaseName(req.getDatabaseName() != null ? req.getDatabaseName().trim() : null);
        e.setDefaultSchema(req.getDefaultSchema() != null ? req.getDefaultSchema().trim() : null);
        e.setJdbcUrl(resolveJdbcUrlForSave(req.getJdbcUrl(), existingJdbcUrl));
        e.setDriverClass(req.getDriverClass());
        e.setDriverJar(req.getDriverJar());
        e.setUsername(req.getUsername());
        e.setExtParamsJson(prepareExtParamsForRuntime(req.getExtParamsJson(), existingExtParamsJson));
        e.setRemark(req.getRemark());
    }

    private void maskDatasourceForResponse(MigDatasource ds) {
        if (ds == null) {
            return;
        }
        ds.setPasswordEnc("******");
        ds.setJdbcUrl(maskJdbcUrl(ds.getJdbcUrl()));
        ds.setExtParamsJson(maskSshSecrets(ds.getExtParamsJson()));
    }

    private String prepareExtParamsForRuntime(String reqExt, String existingExt) {
        if (reqExt == null || reqExt.trim().isEmpty()) {
            return existingExt;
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
            if (prev != null && isMaskedPrivateKeyPath(cfg.getSshPrivateKeyPath(), prev.getSshPrivateKeyPath())) {
                cfg.setSshPrivateKeyPath(prev.getSshPrivateKeyPath());
            }
            return objectMapper.writeValueAsString(cfg);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private String maskSshSecrets(String ext) {
        if (ext == null || ext.trim().isEmpty()) {
            return ext;
        }
        try {
            SshTunnelConfig cfg = objectMapper.readValue(ext, SshTunnelConfig.class);
            if ((cfg.getSshPasswordEnc() != null && !cfg.getSshPasswordEnc().isEmpty())
                    || (cfg.getSshPassword() != null && !cfg.getSshPassword().isEmpty())) {
                cfg.setSshPassword("******");
            }
            cfg.setSshPasswordEnc(null);
            if ((cfg.getSshPassphraseEnc() != null && !cfg.getSshPassphraseEnc().isEmpty())
                    || (cfg.getSshPassphrase() != null && !cfg.getSshPassphrase().isEmpty())) {
                cfg.setSshPassphrase("******");
            }
            cfg.setSshPassphraseEnc(null);
            if (cfg.getSshPrivateKeyPath() != null && !cfg.getSshPrivateKeyPath().trim().isEmpty()) {
                cfg.setSshPrivateKeyPath(maskPrivateKeyPath(cfg.getSshPrivateKeyPath()));
            }
            return objectMapper.writeValueAsString(cfg);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    /**
     * 对 JDBC URL 中的内联密码（password=xxx / passwd=xxx / pwd=xxx / user:pass@ / oracle user/pass@）做掩码脱敏。
     */
    public static String maskJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isEmpty()) {
            return jdbcUrl;
        }
        String masked = JDBC_PARAM_PWD_PATTERN.matcher(jdbcUrl).replaceAll("$1******");
        masked = JDBC_USERINFO_PWD_PATTERN.matcher(masked).replaceAll("$1******$3");
        masked = JDBC_ORACLE_USER_PWD_PATTERN.matcher(masked).replaceAll("$1******$3");
        return masked;
    }

    /**
     * 若前端编辑回传的 JDBC URL 与既有 URL 脱敏结果一致，则保留原真实 JDBC URL，防止掩码覆盖内联凭据。
     */
    public static String resolveJdbcUrlForSave(String incomingUrl, String existingUrl) {
        if (incomingUrl != null && existingUrl != null && !existingUrl.isEmpty()
                && incomingUrl.equals(maskJdbcUrl(existingUrl))) {
            return existingUrl;
        }
        return incomingUrl;
    }

    /**
     * 对 SSH 私钥路径进行目录脱敏，仅保留文件名（如 &#42;&#42;&#42;/zyz.pem），不暴露服务器真实绝对目录。
     */
    public static String maskPrivateKeyPath(String rawPath) {
        if (rawPath == null) {
            return null;
        }
        String trimmed = rawPath.trim();
        if (trimmed.isEmpty()) {
            return trimmed;
        }
        if ("******".equals(trimmed) || trimmed.startsWith("***/")) {
            return trimmed;
        }
        int lastSlash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String fileName = lastSlash >= 0 ? trimmed.substring(lastSlash + 1).trim() : trimmed;
        if (fileName.isEmpty()) {
            return "******";
        }
        return "***/" + fileName;
    }

    /**
     * 判断提交的私钥路径是否为未修改的脱敏占位值，若是则应保留库中原真实私钥路径。
     */
    public static boolean isMaskedPrivateKeyPath(String incomingPath, String existingRealPath) {
        if (incomingPath == null || existingRealPath == null || existingRealPath.trim().isEmpty()) {
            return false;
        }
        String t = incomingPath.trim();
        if (t.isEmpty()) {
            return false;
        }
        if ("******".equals(t)) {
            return true;
        }
        return t.equals(maskPrivateKeyPath(existingRealPath));
    }

    @Data
    public static class DatasourceUpsertReq {
        private Long id;
        private String name;
        private String role;
        private String dbType;
        private String host;
        private Integer port;
        private String databaseName;
        private String defaultSchema;
        private String jdbcUrl;
        private String driverClass;
        private String driverJar;
        private String username;
        private String password;
        private String extParamsJson;
        private String remark;
        private String lastTestStatus;
    }
}
