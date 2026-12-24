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
    private static final int MAX_PREVIEW_SCAN_ROWS = 1000;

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
        // 先校验 valueMode（无论 enabled 为 true 还是 false），避免先归一化吞掉非法值
        cfg.validateValueMode();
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
            if (cfg.getPrefixColumn() != null && !cfg.getPrefixColumn().trim().isEmpty()) {
                TableSequenceConfig.validateIdentifier(cfg.getPrefixColumn(), "前缀列名", false);
            }
            if (cfg.getLengthColumn() != null && !cfg.getLengthColumn().trim().isEmpty()) {
                TableSequenceConfig.validateIdentifier(cfg.getLengthColumn(), "编码位数列名", false);
            }
            if (cfg.getSchema() != null && !cfg.getSchema().trim().isEmpty()) {
                TableSequenceConfig.validateIdentifier(cfg.getSchema(), "序列表 Schema", false);
            }
            cfg.validateDistinctColumns();
        }
        // 校验通过后再归一化 valueMode
        cfg.setValueMode(cfg.normalizedValueMode());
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
        TableSequenceConfig saved = TableSequenceConfig.fromGlobalConfigJson(project.getGlobalConfigJson(), objectMapper);
        TableSequenceConfig cfg = mergePreviewConfig(saved, draftConfig);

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
        boolean hasPrefixCol = cfg.hasPrefixColumn();
        boolean hasLengthCol = cfg.hasLengthColumn();

        res.setResolvedSchema(resolvedSchema);
        res.setTableName(cfg.getTableName().trim());
        res.setCodeColumn(cfg.getCodeColumn().trim());
        res.setValueColumn(cfg.getValueColumn().trim());
        res.setPrefixColumn(hasPrefixCol ? cfg.getPrefixColumn().trim() : "");
        res.setLengthColumn(hasLengthCol ? cfg.getLengthColumn().trim() : "");
        res.setValueMode(cfg.normalizedValueMode());

        StringBuilder selectCols = new StringBuilder();
        selectCols.append(codeCol).append(" AS ").append(quoter.quoteIdentifier("_mig_seq_code"))
                .append(", ").append(valCol).append(" AS ").append(quoter.quoteIdentifier("_mig_seq_val"));
        int prefixIdx = -1;
        int lengthIdx = -1;
        int colCursor = 3;
        if (hasPrefixCol) {
            selectCols.append(", ").append(quoter.quoteIdentifier(cfg.getPrefixColumn().trim()))
                    .append(" AS ").append(quoter.quoteIdentifier("_mig_seq_prefix"));
            prefixIdx = colCursor++;
        }
        if (hasLengthCol) {
            selectCols.append(", ").append(quoter.quoteIdentifier(cfg.getLengthColumn().trim()))
                    .append(" AS ").append(quoter.quoteIdentifier("_mig_seq_len"));
            lengthIdx = colCursor++;
        }

        String baseSql = "SELECT " + selectCols + " FROM " + qualifiedTable + " ORDER BY " + codeCol;
        String sql = quoter.wrapLimit(baseSql, MAX_PREVIEW_SCAN_ROWS + 1);
        boolean nextValMode = cfg.isNextValueMode();
        List<TableSequenceConfig.TableSequenceEntry> entries = new ArrayList<TableSequenceConfig.TableSequenceEntry>();
        boolean truncated = false;
        int fetchedRows = 0;
        int invalidValueRowCount = 0;
        int invalidLengthRowCount = 0;
        List<String> invalidSampleCodes = new ArrayList<String>();

        try (Connection conn = dsManager.getConnection(tgtDs);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            try { ps.setQueryTimeout(10); } catch (Throwable ignored) {}
            try { ps.setMaxRows(MAX_PREVIEW_SCAN_ROWS + 1); } catch (Throwable ignored) {}
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    fetchedRows++;
                    if (fetchedRows > MAX_PREVIEW_SCAN_ROWS) {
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
                    long curVal;
                    boolean isNullOrBlank = (rawVal == null)
                            || (!(rawVal instanceof Number) && String.valueOf(rawVal).trim().isEmpty());
                    if (isNullOrBlank) {
                        // 与运行时 TableSequenceManager 保持一致：NULL 在 LAST_USED 下视为 0（首条发 1），NEXT_VALUE 下视为 1（首条发 1）
                        curVal = nextValMode ? 1L : 0L;
                    } else {
                        try {
                            curVal = TableSequenceManager.parseLongSequenceValue(rawVal, code);
                        } catch (BizException | ArithmeticException | NumberFormatException parseEx) {
                            invalidValueRowCount++;
                            if (invalidSampleCodes.size() < 3) {
                                invalidSampleCodes.add(code);
                            }
                            log.warn("Skip invalid table sequence row for project {}, table={}, code={}, rawVal={}: {}",
                                    projectId, cfg.getTableName(), code, rawVal, parseEx.getMessage());
                            continue;
                        }
                    }

                    String prefix = "";
                    if (prefixIdx > 0) {
                        Object rawPrefix = rs.getObject(prefixIdx);
                        if (rawPrefix != null) {
                            prefix = String.valueOf(rawPrefix).trim();
                        }
                    }

                    Integer codeLength = null;
                    if (lengthIdx > 0) {
                        Object rawLen = rs.getObject(lengthIdx);
                        try {
                            codeLength = Integer.valueOf(TableSequenceManager.parsePadWidthValue(rawLen, code));
                        } catch (BizException | ArithmeticException | NumberFormatException lenEx) {
                            invalidLengthRowCount++;
                            if (invalidSampleCodes.size() < 3) {
                                invalidSampleCodes.add(code);
                            }
                            log.warn("Skip invalid table sequence length row for project {}, table={}, code={}, rawLen={}: {}",
                                    projectId, cfg.getTableName(), code, rawLen, lenEx.getMessage());
                            continue;
                        }
                    }

                    if (entries.size() >= MAX_PREVIEW_ROWS) {
                        truncated = true;
                        break;
                    }
                    TableSequenceConfig.TableSequenceEntry entry = new TableSequenceConfig.TableSequenceEntry();
                    entry.setCode(code);
                    entry.setCurrentValue(Long.valueOf(curVal));
                    long nextPreview = nextValMode
                            ? curVal
                            : (curVal == Long.MAX_VALUE ? Long.MAX_VALUE : (curVal + 1L));
                    entry.setNextPreview(Long.valueOf(nextPreview));
                    entry.setPrefix(prefix);
                    entry.setCodeLength(codeLength);
                    int effectiveWidth = codeLength != null ? codeLength.intValue() : 0;
                    entry.setFormattedNextPreview(
                            TableSequenceConfig.formatSequenceValue(prefix, nextPreview, effectiveWidth));
                    entries.add(entry);
                }
            }
            int invalidRowCount = invalidValueRowCount + invalidLengthRowCount;
            res.setEntries(entries);
            res.setTotalCount(entries.size());
            res.setInvalidRowCount(invalidRowCount);
            res.setInvalidValueRowCount(invalidValueRowCount);
            res.setInvalidLengthRowCount(invalidLengthRowCount);
            res.setTruncated(truncated);
            if (entries.isEmpty() && invalidRowCount > 0) {
                res.setValid(false);
                res.setMessage("序列表内未读取到任何有效编码，"
                        + formatInvalidRowSummary(invalidValueRowCount, invalidLengthRowCount, invalidSampleCodes)
                        + "，请核对「当前值列」" + (hasLengthCol ? "与「编码位数列」" : "") + "是否配置正确");
            } else {
                res.setValid(true);
                String baseMsg = entries.isEmpty()
                        ? "连接成功，但序列表当前无任何记录（迁移前请先插入所需序列编码）"
                        : ("连接成功，已读取 " + entries.size() + (truncated ? "+" : "") + " 个可用序列编码");
                if (invalidRowCount > 0) {
                    baseMsg = baseMsg + "；"
                            + formatInvalidRowSummary(invalidValueRowCount, invalidLengthRowCount, invalidSampleCodes);
                }
                res.setMessage(baseMsg);
            }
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

    private static TableSequenceConfig mergePreviewConfig(TableSequenceConfig saved, TableSequenceConfig draft) {
        boolean hasAnyDraftField = draft != null && (
                hasText(draft.getTableName())
                        || hasText(draft.getCodeColumn())
                        || hasText(draft.getValueColumn())
                        || hasText(draft.getPrefixColumn())
                        || hasText(draft.getLengthColumn())
                        || hasText(draft.getSchema())
        );
        if (!hasAnyDraftField) {
            return saved;
        }
        TableSequenceConfig base = saved != null ? saved : TableSequenceConfig.defaultDisabled();
        TableSequenceConfig merged = new TableSequenceConfig();
        boolean fullDraft = hasText(draft.getTableName());
        merged.setEnabled(draft.isEnabled() || base.isEnabled());
        merged.setAutoSync(draft.isAutoSync());
        if (fullDraft) {
            merged.setTableName(draft.getTableName());
            merged.setCodeColumn(draft.getCodeColumn() != null ? draft.getCodeColumn() : base.getCodeColumn());
            merged.setValueColumn(draft.getValueColumn() != null ? draft.getValueColumn() : base.getValueColumn());
            merged.setSchema(draft.getSchema() != null ? draft.getSchema() : base.getSchema());
            merged.setPrefixColumn(draft.getPrefixColumn() != null ? draft.getPrefixColumn() : base.getPrefixColumn());
            merged.setLengthColumn(draft.getLengthColumn() != null ? draft.getLengthColumn() : base.getLengthColumn());
            merged.setValueMode(hasText(draft.getValueMode()) ? draft.getValueMode() : base.getValueMode());
        } else {
            // 局部草稿（仅填写 schema / prefixColumn / lengthColumn 等部分字段而未传 tableName）：自动与已保存配置合并
            merged.setTableName(base.getTableName());
            merged.setCodeColumn(hasText(draft.getCodeColumn()) ? draft.getCodeColumn() : base.getCodeColumn());
            merged.setValueColumn(hasText(draft.getValueColumn()) ? draft.getValueColumn() : base.getValueColumn());
            merged.setSchema(hasText(draft.getSchema()) ? draft.getSchema() : base.getSchema());
            merged.setPrefixColumn(hasText(draft.getPrefixColumn()) ? draft.getPrefixColumn() : base.getPrefixColumn());
            merged.setLengthColumn(hasText(draft.getLengthColumn()) ? draft.getLengthColumn() : base.getLengthColumn());
            boolean draftModeIsDefault = !hasText(draft.getValueMode())
                    || TableSequenceConfig.MODE_LAST_USED.equals(draft.getValueMode().trim());
            merged.setValueMode((draftModeIsDefault && hasText(base.getValueMode()))
                    ? base.getValueMode()
                    : draft.getValueMode());
        }
        return merged;
    }

    private static boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String formatInvalidRowSummary(int invalidValueRowCount,
                                                  int invalidLengthRowCount,
                                                  List<String> sampleCodes) {
        int total = invalidValueRowCount + invalidLengthRowCount;
        String samples = String.join(", ", sampleCodes);
        if (invalidValueRowCount > 0 && invalidLengthRowCount > 0) {
            return "已跳过 " + total + " 条非整数或非法位数异常行（非整数 " + invalidValueRowCount
                    + " 条、非法位数 " + invalidLengthRowCount + " 条，示例编码: " + samples + "）";
        }
        if (invalidLengthRowCount > 0) {
            return "已跳过 " + total + " 条非法位数异常行（示例编码: " + samples + "）";
        }
        return "已跳过 " + total + " 条非整数异常行（示例编码: " + samples + "）";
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
