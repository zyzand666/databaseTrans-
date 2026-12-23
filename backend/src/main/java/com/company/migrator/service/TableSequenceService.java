package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.engine.TableSequenceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.SqlQuoter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 项目级「业务序列表（Table Sequence）」配置读写与只读预览服务。
 */
@Slf4j
@Service
public class TableSequenceService {
    private static final int MAX_PREVIEW_ROWS = 200;

    private final ProjectService projectService;
    private final MigProjectMapper projectMapper;
    private final DatasourceService datasourceService;
    private final DynamicDataSourceManager dsManager;
    private final DialectRegistry dialectRegistry;
    private final ObjectMapper objectMapper;

    public TableSequenceService(ProjectService projectService,
                                MigProjectMapper projectMapper,
                                DatasourceService datasourceService,
                                DynamicDataSourceManager dsManager,
                                DialectRegistry dialectRegistry,
                                ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.projectMapper = projectMapper;
        this.datasourceService = datasourceService;
        this.dsManager = dsManager;
        this.dialectRegistry = dialectRegistry;
        this.objectMapper = objectMapper;
    }

    public TableSequenceConfig getConfig(Long projectId) {
        MigProject project = projectService.getById(projectId);
        return TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), objectMapper);
    }

    public TableSequenceConfig saveConfig(Long projectId, TableSequenceConfig req) {
        MigProject project = projectService.getById(projectId);
        TableSequenceConfig cfg = req != null ? req : TableSequenceConfig.defaultDisabled();
        cfg.setValueMode(cfg.normalizedValueMode());
        if (cfg.isEnabled()) {
            cfg.validateForUse();
        } else {
            // Even when disabled, validate any non-empty identifiers to prevent dirty config storage
            if (cfg.getTableName() != null && !cfg.getTableName().trim().isEmpty()) {
                TableSequenceConfig.validateIdentifier(cfg.getTableName(), "序列表名", false);
            }
            if (cfg.getCodeColumn() != null && !cfg.getCodeColumn().trim().isEmpty()) {
                TableSequenceConfig.validateIdentifier(cfg.getCodeColumn(), "序列编码列名", false);
            }
            if (cfg.getValueColumn() != null && !cfg.getValueColumn().trim().isEmpty()) {
                TableSequenceConfig.validateIdentifier(cfg.getValueColumn(), "当前值列名", false);
            }
            if (cfg.getSchema() != null && !cfg.getSchema().trim().isEmpty()) {
                TableSequenceConfig.validateIdentifier(cfg.getSchema(), "序列表 Schema", false);
            }
        }
        String merged = TableSequenceConfig.mergeIntoGlobalConfigJson(project.getGlobalConfigJson(), cfg, objectMapper);
        project.setGlobalConfigJson(merged);
        project.setUpdatedAt(LocalDateTime.now());
        projectMapper.updateById(project);
        return TableSequenceConfig.fromGlobalConfigJson(merged, objectMapper);
    }

    /**
     * 只读预览目标库业务序列表中的现有编码及当前值（最多返回 200 行，支撑前端配置校验与表达式 code 补全）。
     */
    public TableSequenceConfig.TableSequencePreviewRes previewEntries(Long projectId, TableSequenceConfig draftConfig) {
        MigProject project = projectService.getById(projectId);
        TableSequenceConfig cfg = (draftConfig != null)
                ? draftConfig
                : TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), objectMapper);

        TableSequenceConfig.TableSequencePreviewRes res = new TableSequenceConfig.TableSequencePreviewRes();
        if (cfg == null || cfg.getTableName() == null || cfg.getTableName().trim().isEmpty()) {
            res.setValid(false);
            res.setMessage("尚未配置业务序列表");
            return res;
        }
        cfg.validateForUse();

        MigDatasource tgtDs = datasourceService.getEntityRaw(project.getTargetDsId());
        DbDialect tgtDialect = dialectRegistry.get(tgtDs.getDbType());
        SqlQuoter quoter = tgtDialect.sqlQuoter();

        String resolvedSchema = (cfg.getSchema() != null && !cfg.getSchema().trim().isEmpty())
                ? cfg.getSchema().trim()
                : (project.getTargetSchema() != null ? project.getTargetSchema().trim() : "");
        String qualifiedTable = !resolvedSchema.isEmpty()
                ? quoter.qualifyTable(resolvedSchema, cfg.getTableName().trim())
                : quoter.quoteIdentifier(cfg.getTableName().trim());
        String codeCol = quoter.quoteIdentifier(cfg.getCodeColumn().trim());
        String valCol = quoter.quoteIdentifier(cfg.getValueColumn().trim());

        res.setResolvedSchema(resolvedSchema);
        res.setTableName(cfg.getTableName().trim());
        res.setCodeColumn(cfg.getCodeColumn().trim());
        res.setValueColumn(cfg.getValueColumn().trim());
        res.setValueMode(cfg.normalizedValueMode());

        String sql = "SELECT " + codeCol + ", " + valCol + " FROM " + qualifiedTable + " ORDER BY " + codeCol;
        boolean nextValMode = cfg.isNextValueMode();
        List<TableSequenceConfig.TableSequenceEntry> entries = new ArrayList<TableSequenceConfig.TableSequenceEntry>();
        boolean truncated = false;

        try (Connection conn = dsManager.getConnection(tgtDs);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            try { ps.setQueryTimeout(10); } catch (Throwable ignored) {}
            try { ps.setMaxRows(MAX_PREVIEW_ROWS + 1); } catch (Throwable ignored) {}
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (entries.size() >= MAX_PREVIEW_ROWS) {
                        truncated = true;
                        break;
                    }
                    Object rawCode = rs.getObject(1);
                    if (rawCode == null) {
                        continue;
                    }
                    String code = String.valueOf(rawCode).trim();
                    if (code.isEmpty()) {
                        continue;
                    }
                    Object rawVal = rs.getObject(2);
                    long curVal = TableSequenceManager.parseLongSequenceValue(rawVal, code);
                    TableSequenceConfig.TableSequenceEntry entry = new TableSequenceConfig.TableSequenceEntry();
                    entry.setCode(code);
                    entry.setCurrentValue(Long.valueOf(curVal));
                    entry.setNextPreview(Long.valueOf(nextValMode ? curVal : (curVal + 1L)));
                    entries.add(entry);
                }
            }
            res.setValid(true);
            res.setEntries(entries);
            res.setTotalCount(entries.size());
            res.setTruncated(truncated);
            res.setMessage(entries.isEmpty()
                    ? "连接成功，但序列表当前无任何记录（迁移前请先插入所需序列编码）"
                    : ("连接成功，已读取 " + entries.size() + (truncated ? "+" : "") + " 个可用序列编码"));
            return res;
        } catch (BizException bizEx) {
            throw bizEx;
        } catch (Exception ex) {
            log.warn("Preview table sequence failed for project {}: {}", projectId, ex.getMessage());
            res.setValid(false);
            res.setMessage("查询目标库序列表失败: " + ex.getMessage());
            return res;
        }
    }

    /**
     * 为运行时（BatchOrchestrator / DryRunExecutor / RowXRayService / DirtyRecordService）构建 TableSequenceManager。
     */
    public TableSequenceManager createManager(MigProject project,
                                              MigDatasource targetDs,
                                              DbDialect targetDialect,
                                              boolean readOnly) {
        TableSequenceConfig cfg = project != null
                ? TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), objectMapper)
                : TableSequenceConfig.defaultDisabled();
        String schema = project != null ? project.getTargetSchema() : "";
        return new TableSequenceManager(dsManager, targetDs, targetDialect, schema, cfg, readOnly);
    }
}
