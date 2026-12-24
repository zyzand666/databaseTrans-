package com.company.migrator.dto;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.Data;

/**
 * 项目级「业务序列表（Table Sequence）」配置：
 * 持久化于 mig_project.global_config_json 的 "tableSequence" 节点下，零管控库表结构变更。
 * 支撑表达式函数 tableSeq('CODE') 与 tableSeq('CODE', padWidth)，在迁移启动时只读 1 次基准值
 * （及可选的前缀列与编码位数列）、内存高速递增发号，迁移完成后自动回写实际发出的最大值至新库序列表。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TableSequenceConfig {
    public static final String GLOBAL_CONFIG_KEY = "tableSequence";
    public static final String MODE_LAST_USED = "LAST_USED";
    public static final String MODE_NEXT_VALUE = "NEXT_VALUE";

    private static final Pattern SAFE_IDENT_PATTERN = Pattern.compile(
            "^[A-Za-z0-9_$#\\u4e00-\\u9fa5][A-Za-z0-9_$#\\u4e00-\\u9fa5-]{0,127}$");

    /** 是否启用业务序列表发号 */
    private boolean enabled = false;
    /** 序列表所在 Schema（留空则默认使用项目目标 Schema） */
    private String schema;
    /** 序列表表名（如 SYS_SEQ_TABLE） */
    private String tableName;
    /** 序列编码列名（如 SEQ_CODE） */
    private String codeColumn;
    /** 当前值列名（如 CUR_VAL） */
    private String valueColumn;
    /** 固定前缀列名（如 SEQ_PREFIX，可选；配置后自动拼接在补零序号之前） */
    private String prefixColumn;
    /** 编码位数列名（如 SEQ_LEN，可选；配置后自动将数字序号左补零到指定位数） */
    private String lengthColumn;
    /**
     * 数值语义：
     * - LAST_USED：表内记录的是「已用最大值」（默认），下次分配从 CUR_VAL + 1 起，回写 maxIssued
     * - NEXT_VALUE：表内记录的是「下一个待发值」，下次分配从 CUR_VAL 起，回写 maxIssued + 1
     */
    private String valueMode = MODE_LAST_USED;
    /** 迁移成功后是否自动将最新序号回写到新库序列表（默认开启） */
    private boolean autoSync = true;

    public static TableSequenceConfig defaultDisabled() {
        return new TableSequenceConfig();
    }

    public String normalizedValueMode() {
        if (valueMode != null && MODE_NEXT_VALUE.equalsIgnoreCase(valueMode.trim())) {
            return MODE_NEXT_VALUE;
        }
        return MODE_LAST_USED;
    }

    @JsonIgnore
    public boolean isNextValueMode() {
        return MODE_NEXT_VALUE.equals(normalizedValueMode());
    }

    @JsonIgnore
    public boolean hasPrefixColumn() {
        return prefixColumn != null && !prefixColumn.trim().isEmpty();
    }

    @JsonIgnore
    public boolean hasLengthColumn() {
        return lengthColumn != null && !lengthColumn.trim().isEmpty();
    }

    public void validateValueMode() {
        String mode = valueMode == null ? "" : valueMode.trim();
        if (!mode.isEmpty() && !MODE_LAST_USED.equalsIgnoreCase(mode) && !MODE_NEXT_VALUE.equalsIgnoreCase(mode)) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "不支持的序列数值语义: " + valueMode + "（仅支持 LAST_USED 或 NEXT_VALUE）");
        }
    }

    public void validateDistinctColumns() {
        Map<String, String> seen = new LinkedHashMap<String, String>();
        String[][] cols = new String[][]{
                {codeColumn, "编码列"},
                {valueColumn, "当前值列"},
                {prefixColumn, "前缀列"},
                {lengthColumn, "编码位数列"}
        };
        for (String[] pair : cols) {
            String raw = pair[0];
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            String trimmed = raw.trim();
            String lower = trimmed.toLowerCase(Locale.ROOT);
            String prevLabel = seen.get(lower);
            if (prevLabel != null) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "编码列、当前值列、前缀列与编码位数列不能选择同一个字段（"
                                + prevLabel + "与" + pair[1] + "重复选择了字段: " + trimmed + "）");
            }
            seen.put(lower, pair[1]);
        }
    }

    public void validateForUse() {
        validateIdentifier(tableName, "序列表名", true);
        validateIdentifier(codeColumn, "序列编码列名", true);
        validateIdentifier(valueColumn, "当前值列名", true);
        if (prefixColumn != null && !prefixColumn.trim().isEmpty()) {
            validateIdentifier(prefixColumn, "前缀列名", false);
        }
        if (lengthColumn != null && !lengthColumn.trim().isEmpty()) {
            validateIdentifier(lengthColumn, "编码位数列名", false);
        }
        if (schema != null && !schema.trim().isEmpty()) {
            validateIdentifier(schema, "序列表 Schema", false);
        }
        validateDistinctColumns();
        validateValueMode();
    }

    /**
     * 按静态前缀 + 纯数字左补零位数格式化业务序列结果（溢出位数时保留完整数字，绝不截断）。
     */
    public static String formatSequenceValue(String prefix, long val, int width) {
        String safePrefix = prefix == null ? "" : prefix;
        String raw = String.valueOf(val);
        if (width <= 0 || raw.length() >= width) {
            return safePrefix.isEmpty() ? raw : (safePrefix + raw);
        }
        StringBuilder sb = new StringBuilder(safePrefix.length() + width);
        sb.append(safePrefix);
        if (val < 0L) {
            sb.append('-');
            int zeros = width - raw.length();
            for (int i = 0; i < zeros; i++) {
                sb.append('0');
            }
            sb.append(raw, 1, raw.length());
        } else {
            int zeros = width - raw.length();
            for (int i = 0; i < zeros; i++) {
                sb.append('0');
            }
            sb.append(raw);
        }
        return sb.toString();
    }

    public static void validateIdentifier(String raw, String label, boolean required) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            if (required) {
                throw new BizException(ErrorCode.INVALID_PARAM, label + "不能为空");
            }
            return;
        }
        if (s.contains("--") || !SAFE_IDENT_PATTERN.matcher(s).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    label + "包含非法字符（仅允许字母、数字、中文、下划线、$、# 或非首位连字符）: " + s);
        }
    }

    public static TableSequenceConfig fromGlobalConfigJson(String globalConfigJson, ObjectMapper om) {
        if (globalConfigJson == null || globalConfigJson.trim().isEmpty() || om == null) {
            return defaultDisabled();
        }
        try {
            Map<String, Object> root = om.readValue(globalConfigJson, new TypeReference<Map<String, Object>>() {});
            if (root == null || !root.containsKey(GLOBAL_CONFIG_KEY) || root.get(GLOBAL_CONFIG_KEY) == null) {
                return defaultDisabled();
            }
            TableSequenceConfig cfg = om.convertValue(root.get(GLOBAL_CONFIG_KEY), TableSequenceConfig.class);
            if (cfg == null) {
                return defaultDisabled();
            }
            cfg.setValueMode(cfg.normalizedValueMode());
            return cfg;
        } catch (Exception ex) {
            return defaultDisabled();
        }
    }

    public static String mergeIntoGlobalConfigJson(String existingGlobalConfigJson,
                                                   TableSequenceConfig config,
                                                   ObjectMapper om) {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        if (existingGlobalConfigJson != null && !existingGlobalConfigJson.trim().isEmpty()) {
            try {
                Map<String, Object> parsed = om.readValue(
                        existingGlobalConfigJson, new TypeReference<Map<String, Object>>() {});
                if (parsed != null) {
                    root.putAll(parsed);
                }
            } catch (Exception ignored) {
                // Keep fresh root map if previous JSON was malformed
            }
        }
        TableSequenceConfig clean = config != null ? config : defaultDisabled();
        Map<String, Object> node = new LinkedHashMap<String, Object>();
        node.put("enabled", clean.isEnabled());
        node.put("schema", clean.getSchema() != null ? clean.getSchema().trim() : "");
        node.put("tableName", clean.getTableName() != null ? clean.getTableName().trim() : "");
        node.put("codeColumn", clean.getCodeColumn() != null ? clean.getCodeColumn().trim() : "");
        node.put("valueColumn", clean.getValueColumn() != null ? clean.getValueColumn().trim() : "");
        node.put("prefixColumn", clean.getPrefixColumn() != null ? clean.getPrefixColumn().trim() : "");
        node.put("lengthColumn", clean.getLengthColumn() != null ? clean.getLengthColumn().trim() : "");
        node.put("valueMode", clean.normalizedValueMode());
        node.put("autoSync", clean.isAutoSync());
        root.put(GLOBAL_CONFIG_KEY, node);
        try {
            return om.writeValueAsString(root);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.INTERNAL_ERR, "序列化项目业务序列表配置失败: " + ex.getMessage());
        }
    }

    @Data
    public static class TableSequenceEntry {
        private String code;
        private Long currentValue;
        private Long nextPreview;
        private String prefix;
        private Integer codeLength;
        private String formattedNextPreview;
    }

    @Data
    public static class TableSequencePreviewRes {
        private boolean valid;
        private String message;
        private String resolvedSchema;
        private String tableName;
        private String codeColumn;
        private String valueColumn;
        private String prefixColumn;
        private String lengthColumn;
        private String valueMode;
        private int totalCount;
        private int invalidRowCount;
        private int invalidValueRowCount;
        private int invalidLengthRowCount;
        private boolean truncated;
        private List<TableSequenceEntry> entries = new ArrayList<TableSequenceEntry>();
    }
}
