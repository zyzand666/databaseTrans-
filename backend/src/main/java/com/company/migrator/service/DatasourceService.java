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
import lombok.Data;
import org.springframework.stereotype.Service;

@Service
public class DatasourceService {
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
            ds.setPasswordEnc("******");
            ds.setExtParamsJson(maskSshSecrets(ds.getExtParamsJson()));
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
        copyFields(req, entity, null);
        entity.setPasswordEnc(cryptoUtil.encrypt(req.getPassword() != null ? req.getPassword() : ""));
        if ("SUCCESS".equalsIgnoreCase(req.getLastTestStatus()) || "FAILED".equalsIgnoreCase(req.getLastTestStatus())) {
            entity.setLastTestStatus(req.getLastTestStatus().toUpperCase());
            entity.setLastTestTime(LocalDateTime.now());
        }
        entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        mapper.insert(entity);
        entity.setPasswordEnc("******");
        entity.setExtParamsJson(maskSshSecrets(entity.getExtParamsJson()));
        return entity;
    }

    public MigDatasource update(Long id, DatasourceUpsertReq req) {
        MigDatasource existing = getEntityRaw(id);
        String oldExt = existing.getExtParamsJson();
        copyFields(req, existing, oldExt);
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
        existing.setPasswordEnc("******");
        existing.setExtParamsJson(maskSshSecrets(existing.getExtParamsJson()));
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
        if (req.getId() != null) {
            MigDatasource existing = getEntityRaw(req.getId());
            existingExt = existing.getExtParamsJson();
            if (plainPwd == null || plainPwd.isEmpty() || "******".equals(plainPwd)) {
                plainPwd = cryptoUtil.decrypt(existing.getPasswordEnc());
            }
        }
        String mergedExt = prepareExtParamsForRuntime(req.getExtParamsJson(), existingExt);
        DynamicDataSourceManager.TestConnectionResult res = dsManager.testConnection(
                req.getDbType(), req.getJdbcUrl(), req.getDriverClass(),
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

    private void copyFields(DatasourceUpsertReq req, MigDatasource e, String existingExtParamsJson) {
        e.setName(req.getName());
        e.setRole(req.getRole() != null ? req.getRole() : "BOTH");
        e.setDbType(req.getDbType() != null ? req.getDbType().toUpperCase() : "GENERIC");
        e.setHost(req.getHost());
        e.setPort(req.getPort());
        e.setDatabaseName(req.getDatabaseName() != null ? req.getDatabaseName().trim() : null);
        e.setDefaultSchema(req.getDefaultSchema() != null ? req.getDefaultSchema().trim() : null);
        e.setJdbcUrl(req.getJdbcUrl());
        e.setDriverClass(req.getDriverClass());
        e.setDriverJar(req.getDriverJar());
        e.setUsername(req.getUsername());
        e.setExtParamsJson(prepareExtParamsForRuntime(req.getExtParamsJson(), existingExtParamsJson));
        e.setRemark(req.getRemark());
    }

    private String prepareExtParamsForRuntime(String reqExt, String existingExt) {
        if (reqExt == null || reqExt.trim().isEmpty()) {
            return existingExt;
        }
        try {
            SshTunnelConfig cfg = objectMapper.readValue(reqExt, SshTunnelConfig.class);
            SshTunnelConfig prev = (existingExt != null && !existingExt.trim().isEmpty())
                    ? objectMapper.readValue(existingExt, SshTunnelConfig.class) : null;
            if (cfg.getSshPassword() != null && !cfg.getSshPassword().isEmpty() && !"******".equals(cfg.getSshPassword())) {
                cfg.setSshPasswordEnc(cryptoUtil.encrypt(cfg.getSshPassword()));
            } else if (prev != null && prev.getSshPasswordEnc() != null) {
                cfg.setSshPasswordEnc(prev.getSshPasswordEnc());
            }
            cfg.setSshPassword(null);
            if (cfg.getSshPassphrase() != null && !cfg.getSshPassphrase().isEmpty() && !"******".equals(cfg.getSshPassphrase())) {
                cfg.setSshPassphraseEnc(cryptoUtil.encrypt(cfg.getSshPassphrase()));
            } else if (prev != null && prev.getSshPassphraseEnc() != null) {
                cfg.setSshPassphraseEnc(prev.getSshPassphraseEnc());
            }
            cfg.setSshPassphrase(null);
            return objectMapper.writeValueAsString(cfg);
        } catch (Exception ignored) {
            return reqExt;
        }
    }

    private String maskSshSecrets(String ext) {
        if (ext == null || ext.trim().isEmpty()) {
            return ext;
        }
        try {
            SshTunnelConfig cfg = objectMapper.readValue(ext, SshTunnelConfig.class);
            if (cfg.getSshPasswordEnc() != null && !cfg.getSshPasswordEnc().isEmpty()) {
                cfg.setSshPassword("******");
            }
            cfg.setSshPasswordEnc(null);
            if (cfg.getSshPassphraseEnc() != null && !cfg.getSshPassphraseEnc().isEmpty()) {
                cfg.setSshPassphrase("******");
            }
            cfg.setSshPassphraseEnc(null);
            return objectMapper.writeValueAsString(cfg);
        } catch (Exception ignored) {
            return ext;
        }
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
