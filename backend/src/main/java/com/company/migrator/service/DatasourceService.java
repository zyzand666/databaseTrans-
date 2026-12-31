package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.controller.OverviewController;
import com.company.migrator.controller.SystemController;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.datasource.SshTunnelConfig;
import com.company.migrator.entity.MigBusinessModule;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigBusinessModuleMapper;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
    private final MigBusinessModuleMapper businessModuleMapper;
    private final DynamicDataSourceManager dsManager;
    private final AesGcmCryptoUtil cryptoUtil;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<SystemController> systemControllerProvider;
    private final ObjectProvider<OverviewController> overviewControllerProvider;

    public DatasourceService(MigDatasourceMapper mapper, MigProjectMapper projectMapper,
                             MigBusinessModuleMapper businessModuleMapper,
                             DynamicDataSourceManager dsManager, AesGcmCryptoUtil cryptoUtil,
                             ObjectMapper objectMapper,
                             ObjectProvider<SystemController> systemControllerProvider,
                             ObjectProvider<OverviewController> overviewControllerProvider) {
        this.mapper = mapper;
        this.projectMapper = projectMapper;
        this.businessModuleMapper = businessModuleMapper;
        this.dsManager = dsManager;
        this.cryptoUtil = cryptoUtil;
        this.objectMapper = objectMapper;
        this.systemControllerProvider = systemControllerProvider;
        this.overviewControllerProvider = overviewControllerProvider;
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
        invalidateSystemCountsCache();
        maskDatasourceForResponse(entity);
        return entity;
    }

    public MigDatasource update(Long id, DatasourceUpsertReq req) {
        MigDatasource existing = getEntityRaw(id);
        String normalizedRole = normalizeAndValidateRole(req.getRole());
        validateRoleChangeAgainstProjects(id, normalizedRole);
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

    @Transactional
    public void delete(Long id) {
        Long refCount = projectMapper.selectCount(
                new LambdaQueryWrapper<MigProject>()
                        .eq(MigProject::getSourceDsId, id)
                        .or()
                        .eq(MigProject::getTargetDsId, id));
        if (refCount != null && refCount > 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "该数据源正被迁移项目引用，无法删除");
        }
        int clearedModules = 0;
        if (businessModuleMapper != null) {
            LocalDateTime now = LocalDateTime.now();
            clearedModules += businessModuleMapper.update(null, new LambdaUpdateWrapper<MigBusinessModule>()
                    .eq(MigBusinessModule::getDefaultSourceDsId, id)
                    .set(MigBusinessModule::getDefaultSourceDsId, null)
                    .set(MigBusinessModule::getDefaultSourceSchema, null)
                    .set(MigBusinessModule::getUpdatedAt, now));
            clearedModules += businessModuleMapper.update(null, new LambdaUpdateWrapper<MigBusinessModule>()
                    .eq(MigBusinessModule::getDefaultTargetDsId, id)
                    .set(MigBusinessModule::getDefaultTargetDsId, null)
                    .set(MigBusinessModule::getDefaultTargetSchema, null)
                    .set(MigBusinessModule::getUpdatedAt, now));
        }
        mapper.deleteById(id);
        dsManager.evict(id);
        invalidateSystemCountsCache();
        if (clearedModules > 0) {
            invalidateOverviewCache();
        }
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

    public static String normalizeAndValidateRole(String rawRole) {
        if (rawRole == null || rawRole.trim().isEmpty()) {
            return "BOTH";
        }
        String normalized = rawRole.trim().toUpperCase(Locale.ROOT);
        if (!"SOURCE".equals(normalized) && !"TARGET".equals(normalized) && !"BOTH".equals(normalized)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "数据源用途仅支持 SOURCE、TARGET 或 BOTH");
        }
        return normalized;
    }

    private void validateRoleChangeAgainstProjects(Long datasourceId, String newRole) {
        if ("BOTH".equals(newRole)) {
            return;
        }
        if ("TARGET".equals(newRole)) {
            List<MigProject> sourceRefs = projectMapper.selectList(
                    new LambdaQueryWrapper<MigProject>()
                            .select(MigProject::getId, MigProject::getName, MigProject::getProjectCode)
                            .eq(MigProject::getSourceDsId, datasourceId));
            if (sourceRefs != null && !sourceRefs.isEmpty()) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "无法将数据源用途改为「目标库(TARGET)」：当前正被以下项目作为来源库引用："
                                + formatProjectRefs(sourceRefs));
            }
            if (businessModuleMapper != null) {
                List<MigBusinessModule> modSrcRefs = businessModuleMapper.selectList(
                        new LambdaQueryWrapper<MigBusinessModule>()
                                .select(MigBusinessModule::getId, MigBusinessModule::getName, MigBusinessModule::getModuleCode)
                                .eq(MigBusinessModule::getDefaultSourceDsId, datasourceId));
                if (modSrcRefs != null && !modSrcRefs.isEmpty()) {
                    throw new BizException(ErrorCode.INVALID_PARAM,
                            "无法将数据源用途改为「目标库(TARGET)」：当前正被以下业务模块设为默认来源库："
                                    + formatModuleRefs(modSrcRefs));
                }
            }
        } else if ("SOURCE".equals(newRole)) {
            List<MigProject> targetRefs = projectMapper.selectList(
                    new LambdaQueryWrapper<MigProject>()
                            .select(MigProject::getId, MigProject::getName, MigProject::getProjectCode)
                            .eq(MigProject::getTargetDsId, datasourceId));
            if (targetRefs != null && !targetRefs.isEmpty()) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "无法将数据源用途改为「来源库(SOURCE)」：当前正被以下项目作为目标库引用："
                                + formatProjectRefs(targetRefs));
            }
            if (businessModuleMapper != null) {
                List<MigBusinessModule> modTgtRefs = businessModuleMapper.selectList(
                        new LambdaQueryWrapper<MigBusinessModule>()
                                .select(MigBusinessModule::getId, MigBusinessModule::getName, MigBusinessModule::getModuleCode)
                                .eq(MigBusinessModule::getDefaultTargetDsId, datasourceId));
                if (modTgtRefs != null && !modTgtRefs.isEmpty()) {
                    throw new BizException(ErrorCode.INVALID_PARAM,
                            "无法将数据源用途改为「来源库(SOURCE)」：当前正被以下业务模块设为默认目标库："
                                    + formatModuleRefs(modTgtRefs));
                }
            }
        }
    }

    private static String formatModuleRefs(List<MigBusinessModule> modules) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(modules.size(), 5);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("、");
            }
            MigBusinessModule m = modules.get(i);
            String label = (m.getName() != null && !m.getName().trim().isEmpty())
                    ? m.getName().trim()
                    : (m.getModuleCode() != null ? m.getModuleCode() : ("ID=" + m.getId()));
            sb.append("「").append(label).append("」");
        }
        if (modules.size() > limit) {
            sb.append(" 等共 ").append(modules.size()).append(" 个业务模块");
        }
        return sb.toString();
    }

    private static String formatProjectRefs(List<MigProject> projects) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(projects.size(), 5);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("、");
            }
            MigProject p = projects.get(i);
            String label = (p.getName() != null && !p.getName().trim().isEmpty())
                    ? p.getName().trim()
                    : (p.getProjectCode() != null ? p.getProjectCode() : ("ID=" + p.getId()));
            sb.append("「").append(label).append("」");
        }
        if (projects.size() > limit) {
            sb.append(" 等共 ").append(projects.size()).append(" 个项目");
        }
        return sb.toString();
    }

    private void invalidateSystemCountsCache() {
        if (systemControllerProvider == null) {
            return;
        }
        final SystemController sc = systemControllerProvider.getIfAvailable();
        if (sc == null) {
            return;
        }
        sc.invalidateCountsCache();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sc.invalidateCountsCache();
                }
            });
        }
    }

    private void invalidateOverviewCache() {
        if (overviewControllerProvider == null) {
            return;
        }
        final OverviewController oc = overviewControllerProvider.getIfAvailable();
        if (oc == null) {
            return;
        }
        oc.invalidateCache();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    oc.invalidateCache();
                }
            });
        }
    }

    private void copyFields(DatasourceUpsertReq req, MigDatasource e,
                            String existingExtParamsJson, String existingJdbcUrl) {
        e.setName(req.getName());
        e.setRole(normalizeAndValidateRole(req.getRole()));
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
     * 若前端编辑回传的 JDBC URL 与既有 URL 脱敏结果一致，则保留原真实 JDBC URL；
     * 若前端修改了 host/port/schema 但保留了被脱敏的 password/passwd/pwd=******、user:******@ 或 Oracle user/******@ 片段，
     * 则按参数段将脱敏占位符还原为既有 URL 中对应的原真实密码，防止掩码字面量覆盖真实凭据。
     */
    public static String resolveJdbcUrlForSave(String incomingUrl, String existingUrl) {
        if (incomingUrl == null || incomingUrl.isEmpty() || existingUrl == null || existingUrl.isEmpty()) {
            return incomingUrl;
        }
        if (incomingUrl.equals(maskJdbcUrl(existingUrl))) {
            return existingUrl;
        }
        if (!incomingUrl.contains("******")) {
            return incomingUrl;
        }
        String resolved = incomingUrl;

        // 1. 按参数段还原 password=/passwd=/pwd=******
        Map<String, String> existingParamPwds = new LinkedHashMap<String, String>();
        Matcher existingParamMatcher = JDBC_PARAM_PWD_PATTERN.matcher(existingUrl);
        while (existingParamMatcher.find()) {
            String key = extractParamKey(existingParamMatcher.group(1));
            String val = existingParamMatcher.group(2);
            if (val != null && !val.isEmpty() && !"******".equals(val)) {
                existingParamPwds.put(key, val);
            }
        }
        if (!existingParamPwds.isEmpty()) {
            String singleFallback = existingParamPwds.size() == 1
                    ? existingParamPwds.values().iterator().next() : null;
            Matcher inParamMatcher = JDBC_PARAM_PWD_PATTERN.matcher(resolved);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (inParamMatcher.find()) {
                String prefix = inParamMatcher.group(1);
                String val = inParamMatcher.group(2);
                if ("******".equals(val)) {
                    String key = extractParamKey(prefix);
                    String realPwd = existingParamPwds.get(key);
                    if (realPwd == null) {
                        realPwd = singleFallback;
                    }
                    if (realPwd != null) {
                        inParamMatcher.appendReplacement(sb, Matcher.quoteReplacement(prefix + realPwd));
                        changed = true;
                        continue;
                    }
                }
                inParamMatcher.appendReplacement(sb, Matcher.quoteReplacement(inParamMatcher.group(0)));
            }
            if (changed) {
                inParamMatcher.appendTail(sb);
                resolved = sb.toString();
            }
        }

        // 2. 还原 URI userinfo (://user:******@)
        resolved = restoreMaskedSegment(resolved, existingUrl, JDBC_USERINFO_PWD_PATTERN);

        // 3. 还原 Oracle user/******@
        resolved = restoreMaskedSegment(resolved, existingUrl, JDBC_ORACLE_USER_PWD_PATTERN);

        return resolved;
    }

    private static String extractParamKey(String prefix) {
        int start = 0;
        if (prefix.length() > 0 && (prefix.charAt(0) == '?' || prefix.charAt(0) == '&' || prefix.charAt(0) == ';')) {
            start = 1;
        }
        int end = prefix.endsWith("=") ? prefix.length() - 1 : prefix.length();
        return prefix.substring(start, end).toLowerCase(Locale.ROOT);
    }

    private static String restoreMaskedSegment(String incomingUrl, String existingUrl, Pattern pattern) {
        Matcher existingMatcher = pattern.matcher(existingUrl);
        if (!existingMatcher.find()) {
            return incomingUrl;
        }
        String realPwd = existingMatcher.group(2);
        if (realPwd == null || realPwd.isEmpty() || "******".equals(realPwd)) {
            return incomingUrl;
        }
        Matcher inMatcher = pattern.matcher(incomingUrl);
        StringBuffer sb = new StringBuffer();
        boolean changed = false;
        while (inMatcher.find()) {
            if ("******".equals(inMatcher.group(2))) {
                String replacement = inMatcher.group(1) + realPwd + inMatcher.group(3);
                inMatcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
                changed = true;
            } else {
                inMatcher.appendReplacement(sb, Matcher.quoteReplacement(inMatcher.group(0)));
            }
        }
        if (changed) {
            inMatcher.appendTail(sb);
            return sb.toString();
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
