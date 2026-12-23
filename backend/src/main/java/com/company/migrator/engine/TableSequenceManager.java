package com.company.migrator.engine;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.TableSequenceConfig;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.SqlQuoter;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

/**
 * 业务序列表（Table Sequence）运行时发号与自动回写管理器：
 * - 同一批次内跨分片、跨并行任务共享同一序列编码游标，彻底杜绝并发撞号。
 * - 每个 seqCode 仅在首次使用时向目标库查询 1 次基准值，随后通过无锁 AtomicLong 高速递增，零行锁、零跳号浪费。
 * - LIVE 模式：任务/批次落库完成后，按实际发出的最大值原子回写目标库序列表（仅向上推高，绝不回退）。
 * - READ_ONLY 模式：用于 Dry-Run 试跑、表达式试算与单行 X-Ray，只读不写回目标库。
 */
@Slf4j
public class TableSequenceManager implements TransformEngine.TableSequenceProvider {

    public static final Pattern TABLE_SEQ_CALL_PATTERN = Pattern.compile(
            "\\btableSeq\\s*\\(\\s*(['\"])((?:\\\\.|[^'\"])+)\\1(?:\\s*,\\s*([^\\)]+))?\\s*\\)");

    private final DynamicDataSourceManager dsManager;
    private final MigDatasource targetDs;
    private final DbDialect targetDialect;
    private final String defaultTargetSchema;
    private final TableSequenceConfig config;
    private final boolean readOnly;

    private final ConcurrentHashMap<String, SequenceState> states = new ConcurrentHashMap<String, SequenceState>();
    private final Object loadLock = new Object();

    private static final class SequenceState {
        final String code;
        final long initialDbValue;
        final boolean nextValueMode;
        final AtomicLong cursor; // last issued value (initialized to baseValue - 1 for NEXT_VALUE, baseValue for LAST_USED)
        final AtomicLong issuedCount = new AtomicLong(0L);

        SequenceState(String code, long initialDbValue, boolean nextValueMode) {
            this.code = code;
            this.initialDbValue = initialDbValue;
            this.nextValueMode = nextValueMode;
            long startCursor = nextValueMode ? (initialDbValue - 1L) : initialDbValue;
            this.cursor = new AtomicLong(startCursor);
        }

        long nextId() {
            long id = cursor.incrementAndGet();
            issuedCount.incrementAndGet();
            return id;
        }

        long computeSyncBackValue() {
            long lastIssued = cursor.get();
            return nextValueMode ? (lastIssued + 1L) : lastIssued;
        }
    }

    @Data
    public static class SyncItemResult {
        private String code;
        private long initialValue;
        private long syncedValue;
        private long issuedCount;
        private int updatedRows;
    }

    public TableSequenceManager(DynamicDataSourceManager dsManager,
                                MigDatasource targetDs,
                                DbDialect targetDialect,
                                String defaultTargetSchema,
                                TableSequenceConfig config,
                                boolean readOnly) {
        this.dsManager = dsManager;
        this.targetDs = targetDs;
        this.targetDialect = targetDialect;
        this.defaultTargetSchema = defaultTargetSchema;
        this.config = config;
        this.readOnly = readOnly;
    }

    public boolean isConfiguredAndEnabled() {
        return config != null && config.isEnabled()
                && config.getTableName() != null && !config.getTableName().trim().isEmpty()
                && config.getCodeColumn() != null && !config.getCodeColumn().trim().isEmpty()
                && config.getValueColumn() != null && !config.getValueColumn().trim().isEmpty();
    }

    public boolean isAutoSyncEnabled() {
        return !readOnly && isConfiguredAndEnabled() && config.isAutoSync();
    }

    public String resolveSchema() {
        if (config != null && config.getSchema() != null && !config.getSchema().trim().isEmpty()) {
            return config.getSchema().trim();
        }
        return defaultTargetSchema != null ? defaultTargetSchema.trim() : "";
    }

    @Override
    public long nextId(String seqCode) {
        if (seqCode == null || seqCode.trim().isEmpty()) {
            throw new IllegalArgumentException("tableSeq(...) 序列编码参数不能为空");
        }
        String code = seqCode.trim();
        SequenceState state = states.get(code);
        if (state == null) {
            state = loadOrInitState(code);
        }
        return state.nextId();
    }

    private SequenceState loadOrInitState(String code) {
        synchronized (loadLock) {
            SequenceState existing = states.get(code);
            if (existing != null) {
                return existing;
            }
            if (!isConfiguredAndEnabled()) {
                if (readOnly) {
                    // Dry-Run / expression sample fallback when sequence table is not yet configured
                    SequenceState mock = new SequenceState(code, 0L, false);
                    states.put(code, mock);
                    return mock;
                }
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "表达式调用了 tableSeq('" + code + "')，但当前项目尚未启用并配置「业务序列表」，请先在项目工作台顶部点击「业务序列表」完成配置");
            }
            config.validateForUse();
            long dbVal;
            try {
                dbVal = queryCurrentValueFromTarget(code);
            } catch (BizException bizEx) {
                if (readOnly) {
                    log.debug("Read-only tableSeq('{}') fallback to 0: {}", code, bizEx.getMessage());
                    SequenceState mock = new SequenceState(code, 0L, config.isNextValueMode());
                    states.put(code, mock);
                    return mock;
                }
                throw bizEx;
            } catch (Exception ex) {
                if (readOnly) {
                    log.debug("Read-only tableSeq('{}') fallback to 0 on DB error: {}", code, ex.getMessage());
                    SequenceState mock = new SequenceState(code, 0L, config.isNextValueMode());
                    states.put(code, mock);
                    return mock;
                }
                throw new BizException(ErrorCode.ENGINE_ERR,
                        "读取目标库业务序列表 [" + config.getTableName() + "] 编码 [" + code + "] 失败: " + ex.getMessage());
            }
            SequenceState created = new SequenceState(code, dbVal, config.isNextValueMode());
            states.put(code, created);
            log.info("Initialized tableSeq('{}') from {}.{} (mode={}, initialValue={})",
                    code, resolveSchema(), config.getTableName(), config.normalizedValueMode(), dbVal);
            return created;
        }
    }

    private long queryCurrentValueFromTarget(String code) throws Exception {
        if (dsManager == null || targetDs == null || targetDialect == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标数据源未初始化，无法读取业务序列表");
        }
        SqlQuoter quoter = targetDialect.sqlQuoter();
        String schema = resolveSchema();
        String qualifiedTable = (schema != null && !schema.isEmpty())
                ? quoter.qualifyTable(schema, config.getTableName().trim())
                : quoter.quoteIdentifier(config.getTableName().trim());
        String valCol = quoter.quoteIdentifier(config.getValueColumn().trim());
        String codeCol = quoter.quoteIdentifier(config.getCodeColumn().trim());
        String sql = "SELECT " + valCol + " FROM " + qualifiedTable + " WHERE " + codeCol + " = ?";

        try (Connection conn = dsManager.getConnection(targetDs);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            try { ps.setQueryTimeout(15); } catch (Throwable ignored) {}
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new BizException(ErrorCode.INVALID_PARAM,
                            "目标库业务序列表 [" + config.getTableName() + "] 中未找到序列编码 [" + code + "]，请先在序列表中初始化该编码");
                }
                Object raw = rs.getObject(1);
                return parseLongSequenceValue(raw, code);
            }
        }
    }

    public static long parseLongSequenceValue(Object raw, String code) {
        if (raw == null) {
            return 0L;
        }
        if (raw instanceof BigDecimal) {
            return ((BigDecimal) raw).longValueExact();
        }
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return 0L;
        }
        try {
            return new BigDecimal(s).longValueExact();
        } catch (Exception ex) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "业务序列表编码 [" + code + "] 当前值 [" + s + "] 不是合法整数");
        }
    }

    /**
     * 预校验并在启动阶段提前加载任务用到的序列编码（Fail-Fast：避免跑到一半才发现序列表缺编码）。
     */
    public void preloadCodes(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) {
            return;
        }
        for (String code : codes) {
            if (code != null && !code.trim().isEmpty()) {
                loadOrInitState(code.trim());
            }
        }
    }

    /**
     * 将已消耗发号的序列编码原子回写到目标库序列表。
     * 采用跨库通用的单调防回退 SQL：
     *   UPDATE schema.seq_table SET val_col = ? WHERE code_col = ? AND (val_col IS NULL OR val_col < ?)
     *
     * @param tgtConn     目标库连接
     * @param filterCodes 若非空，仅同步该集合内且实际发出过号的编码；若为空，同步全部已发出过号的编码
     * @return 本次同步成功的条目明细
     */
    public List<SyncItemResult> syncToTarget(Connection tgtConn, Collection<String> filterCodes) throws Exception {
        List<SyncItemResult> results = new ArrayList<SyncItemResult>();
        if (!isAutoSyncEnabled() || tgtConn == null || states.isEmpty()) {
            return results;
        }
        config.validateForUse();
        Set<String> targetCodes = new LinkedHashSet<String>();
        if (filterCodes != null && !filterCodes.isEmpty()) {
            for (String c : filterCodes) {
                if (c != null && !c.trim().isEmpty() && states.containsKey(c.trim())) {
                    targetCodes.add(c.trim());
                }
            }
        } else {
            targetCodes.addAll(states.keySet());
        }
        if (targetCodes.isEmpty()) {
            return results;
        }

        SqlQuoter quoter = targetDialect.sqlQuoter();
        String schema = resolveSchema();
        String qualifiedTable = (schema != null && !schema.isEmpty())
                ? quoter.qualifyTable(schema, config.getTableName().trim())
                : quoter.quoteIdentifier(config.getTableName().trim());
        String valCol = quoter.quoteIdentifier(config.getValueColumn().trim());
        String codeCol = quoter.quoteIdentifier(config.getCodeColumn().trim());
        String updateSql = "UPDATE " + qualifiedTable + " SET " + valCol + " = ? WHERE "
                + codeCol + " = ? AND (" + valCol + " IS NULL OR " + valCol + " < ?)";

        boolean originalAutoCommit = true;
        try {
            originalAutoCommit = tgtConn.getAutoCommit();
        } catch (Throwable ignored) {}

        try (PreparedStatement ps = tgtConn.prepareStatement(updateSql)) {
            try { ps.setQueryTimeout(30); } catch (Throwable ignored) {}
            for (String code : targetCodes) {
                SequenceState st = states.get(code);
                if (st == null || st.issuedCount.get() <= 0L) {
                    continue;
                }
                long newVal = st.computeSyncBackValue();
                ps.setLong(1, newVal);
                ps.setString(2, code);
                ps.setLong(3, newVal);
                int updated = ps.executeUpdate();
                SyncItemResult item = new SyncItemResult();
                item.setCode(code);
                item.setInitialValue(st.initialDbValue);
                item.setSyncedValue(newVal);
                item.setIssuedCount(st.issuedCount.get());
                item.setUpdatedRows(updated);
                results.add(item);
                log.info("Synced tableSeq('{}') to {}.{}: {} -> {} (+{}, updatedRows={})",
                        code, schema, config.getTableName(), st.initialDbValue, newVal, st.issuedCount.get(), updated);
            }
            if (!originalAutoCommit) {
                tgtConn.commit();
            }
        } catch (Exception ex) {
            if (!originalAutoCommit) {
                try { tgtConn.rollback(); } catch (Throwable ignored) {}
            }
            throw ex;
        }
        return results;
    }

    public static String formatSyncSummary(List<SyncItemResult> results) {
        if (results == null || results.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            SyncItemResult r = results.get(i);
            if (i > 0) sb.append("；");
            sb.append(r.getCode()).append(": ")
                    .append(r.getInitialValue()).append(" -> ").append(r.getSyncedValue())
                    .append(" (+").append(r.getIssuedCount()).append(")");
        }
        return sb.toString();
    }

    /**
     * 静态提取映射任务 DSL 中所有 contextVars 与 fieldMappings 引用的 tableSeq('CODE'[, width]) 序列编码。
     */
    public static Set<String> extractTableSeqCodes(MappingJobDsl dsl) {
        Set<String> codes = new LinkedHashSet<String>();
        if (dsl == null) {
            return codes;
        }
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && cv.getExpr() != null) {
                    extractCodesFromExpr(cv.getExpr(), codes);
                }
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) continue;
                for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                    if (fm != null && fm.getExpr() != null) {
                        extractCodesFromExpr(fm.getExpr(), codes);
                    }
                }
            }
        }
        return codes;
    }

    public static boolean dslUsesTableSeq(MappingJobDsl dsl) {
        if (dsl == null) {
            return false;
        }
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null && cv.getExpr() != null && cv.getExpr().contains("tableSeq")) {
                    return true;
                }
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) continue;
                for (MappingJobDsl.FieldMappingSpec fm : MappingJobDsl.effectiveFieldMappings(ts)) {
                    if (fm != null && fm.getExpr() != null && fm.getExpr().contains("tableSeq")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static void extractCodesFromExpr(String expr, Set<String> out) {
        if (expr == null || !expr.contains("tableSeq")) {
            return;
        }
        Matcher m = TABLE_SEQ_CALL_PATTERN.matcher(expr);
        while (m.find()) {
            String rawCode = m.group(2);
            if (rawCode != null && !rawCode.trim().isEmpty()) {
                out.add(rawCode.trim());
            }
        }
    }

    public Map<String, Long> snapshotIssuedCounts() {
        Map<String, Long> snap = new LinkedHashMap<String, Long>();
        for (Map.Entry<String, SequenceState> e : states.entrySet()) {
            snap.put(e.getKey(), Long.valueOf(e.getValue().issuedCount.get()));
        }
        return snap;
    }
}
