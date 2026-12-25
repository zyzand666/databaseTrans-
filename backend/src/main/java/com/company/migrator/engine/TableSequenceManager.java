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
import java.sql.ResultSetMetaData;
import java.sql.Types;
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
    private final ConcurrentHashMap<String, Object> codeLocks = new ConcurrentHashMap<String, Object>();
    private final ConcurrentHashMap<String, Object> syncLocks = new ConcurrentHashMap<String, Object>();

    /**
     * 标记编码位数列（lengthColumn）存在非法配置值：无论 LIVE 还是 Dry-Run 都必须透传报错，绝不静默降级为 0。
     */
    private static final class InvalidSequenceLengthException extends BizException {
        InvalidSequenceLengthException(BizException cause) {
            super(cause.getCode(), cause.getMessage(), cause);
        }
    }

    /**
     * 单任务作用域代理视图：底层仍共享同一批次的 TableSequenceManager 无锁游标（多任务并行零撞号），
     * 同时线程安全地记录本任务实际领用过的全部 seqCode（含静态字面量与动态列参数 tableSeq(t0.CODE)），
     * 供任务完成或部分写入兜底时精确仅回写本任务相关编码，避免误提前回写并行兄弟任务尚未提交的编码。
     */
    public static final class JobScopedSequenceView implements TransformEngine.TableSequenceProvider {
        private final TableSequenceManager delegate;
        private final Set<String> usedCodes = ConcurrentHashMap.newKeySet();
        private volatile SequenceState fastState;

        JobScopedSequenceView(TableSequenceManager delegate, Collection<String> staticCodes) {
            this.delegate = delegate;
            if (staticCodes != null) {
                for (String c : staticCodes) {
                    if (c != null && !c.trim().isEmpty()) {
                        usedCodes.add(c.trim());
                    }
                }
            }
        }

        @Override
        public long nextId(String seqCode) {
            SequenceState st = this.fastState;
            if (st != null && st.code.equals(seqCode)) {
                return st.nextId();
            }
            return nextAllocation(seqCode).getValue();
        }

        @Override
        public TransformEngine.TableSequenceAllocation nextAllocation(String seqCode) {
            SequenceState st = this.fastState;
            if (st != null && st.code.equals(seqCode)) {
                long val = st.nextId();
                return new TransformEngine.TableSequenceAllocation(val, st.prefix, st.padWidth);
            }
            if (seqCode == null || seqCode.trim().isEmpty()) {
                throw new IllegalArgumentException("tableSeq(...) 序列编码参数不能为空");
            }
            String trimmed = seqCode.trim();
            st = this.fastState;
            if (st != null && st.code.equals(trimmed)) {
                long val = st.nextId();
                return new TransformEngine.TableSequenceAllocation(val, st.prefix, st.padWidth);
            }
            st = delegate.resolveState(trimmed);
            long val = st.nextId();
            if (!usedCodes.contains(trimmed)) {
                usedCodes.add(trimmed);
            }
            if (this.fastState == null) {
                this.fastState = st;
            }
            return new TransformEngine.TableSequenceAllocation(val, st.prefix, st.padWidth);
        }

        public Set<String> snapshotUsedCodes() {
            return new LinkedHashSet<String>(usedCodes);
        }

        public boolean hasUsedCodes() {
            return !usedCodes.isEmpty();
        }
    }

    public JobScopedSequenceView newJobScopedView(Collection<String> staticCodes) {
        return new JobScopedSequenceView(this, staticCodes);
    }

    private static final class QueriedSequenceValue {
        final long value;
        final boolean stringColumn;
        final String prefix;
        final int padWidth;

        QueriedSequenceValue(long value, boolean stringColumn, String prefix, int padWidth) {
            this.value = value;
            this.stringColumn = stringColumn;
            this.prefix = prefix == null ? "" : prefix;
            this.padWidth = Math.max(0, padWidth);
        }
    }

    private static final class SequenceState {
        private static final long OVERFLOW_GUARD_THRESHOLD = Long.MAX_VALUE - 10_000_000_000L;

        final String code;
        final long initialDbValue;
        final boolean nextValueMode;
        final boolean stringValueColumn;
        final String prefix;
        final int padWidth;
        final long startCursor;
        final boolean overflowGuardRequired;
        final AtomicLong cursor; // last issued value (initialized to baseValue - 1 for NEXT_VALUE, baseValue for LAST_USED)

        SequenceState(String code,
                      long initialDbValue,
                      boolean nextValueMode,
                      boolean stringValueColumn,
                      String prefix,
                      int padWidth) {
            this.code = code;
            this.initialDbValue = initialDbValue;
            this.nextValueMode = nextValueMode;
            this.stringValueColumn = stringValueColumn;
            this.prefix = prefix == null ? "" : prefix;
            this.padWidth = Math.max(0, padWidth);
            this.startCursor = nextValueMode ? (initialDbValue - 1L) : initialDbValue;
            this.overflowGuardRequired = initialDbValue >= OVERFLOW_GUARD_THRESHOLD
                    || this.startCursor >= OVERFLOW_GUARD_THRESHOLD;
            this.cursor = new AtomicLong(this.startCursor);
        }

        long nextId() {
            if (!overflowGuardRequired) {
                return cursor.incrementAndGet();
            }
            while (true) {
                long cur = cursor.get();
                if (cur >= Long.MAX_VALUE) {
                    throw new BizException(ErrorCode.ENGINE_ERR,
                            "业务序列表编码 [" + code + "] 序号已达 Long 最大值，无法继续发号");
                }
                long next = cur + 1L;
                if (cursor.compareAndSet(cur, next)) {
                    return next;
                }
            }
        }

        long getIssuedCount() {
            return issuedCountFromCursor(cursor.get());
        }

        long issuedCountFromCursor(long cur) {
            if (cur <= startCursor) {
                return 0L;
            }
            long diff = cur - startCursor;
            return diff < 0L ? Long.MAX_VALUE : diff;
        }

        long computeSyncBackValue() {
            return computeSyncBackValueFromCursor(cursor.get());
        }

        long computeSyncBackValueFromCursor(long lastIssued) {
            if (nextValueMode) {
                return lastIssued >= Long.MAX_VALUE ? Long.MAX_VALUE : (lastIssued + 1L);
            }
            return lastIssued;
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
        return nextAllocation(seqCode).getValue();
    }

    @Override
    public TransformEngine.TableSequenceAllocation nextAllocation(String seqCode) {
        if (seqCode == null || seqCode.isEmpty()) {
            throw new IllegalArgumentException("tableSeq(...) 序列编码参数不能为空");
        }
        String code = seqCode.trim();
        if (code.isEmpty()) {
            throw new IllegalArgumentException("tableSeq(...) 序列编码参数不能为空");
        }
        SequenceState state = resolveState(code);
        long val = state.nextId();
        return new TransformEngine.TableSequenceAllocation(val, state.prefix, state.padWidth);
    }

    SequenceState resolveState(String trimmedCode) {
        SequenceState state = states.get(trimmedCode);
        if (state == null) {
            state = loadOrInitState(trimmedCode);
        }
        return state;
    }

    private SequenceState loadOrInitState(String code) {
        Object lock = codeLocks.computeIfAbsent(code, k -> new Object());
        synchronized (lock) {
            SequenceState existing = states.get(code);
            if (existing != null) {
                return existing;
            }
            if (!isConfiguredAndEnabled()) {
                if (readOnly) {
                    // Dry-Run / expression sample fallback when sequence table is not yet configured
                    SequenceState mock = new SequenceState(code, 0L, false, false, "", 0);
                    states.put(code, mock);
                    return mock;
                }
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "表达式调用了 tableSeq('" + code + "')，但当前项目尚未启用并配置「业务序列表」，请先在项目工作台顶部点击「业务序列表」完成配置");
            }
            config.validateForUse();
            boolean nextValMode = config.isNextValueMode();
            long defaultInitialVal = nextValMode ? 1L : 0L;
            QueriedSequenceValue queried;
            try {
                queried = queryCurrentValueFromTarget(code);
            } catch (InvalidSequenceLengthException lenEx) {
                throw lenEx;
            } catch (BizException bizEx) {
                if (readOnly) {
                    log.debug("Read-only tableSeq('{}') fallback to {}: {}", code, defaultInitialVal, bizEx.getMessage());
                    SequenceState mock = new SequenceState(code, defaultInitialVal, nextValMode, false, "", 0);
                    states.put(code, mock);
                    return mock;
                }
                throw bizEx;
            } catch (Exception ex) {
                if (readOnly) {
                    log.debug("Read-only tableSeq('{}') fallback to {} on DB error: {}", code, defaultInitialVal, ex.getMessage());
                    SequenceState mock = new SequenceState(code, defaultInitialVal, nextValMode, false, "", 0);
                    states.put(code, mock);
                    return mock;
                }
                throw new BizException(ErrorCode.ENGINE_ERR,
                        "读取目标库业务序列表 [" + config.getTableName() + "] 编码 [" + code + "] 失败: " + ex.getMessage());
            }
            SequenceState created = new SequenceState(
                    code, queried.value, nextValMode, queried.stringColumn, queried.prefix, queried.padWidth);
            states.put(code, created);
            log.info("Initialized tableSeq('{}') from {}.{} (mode={}, initialValue={}, prefix='{}', padWidth={}, stringCol={})",
                    code, resolveSchema(), config.getTableName(), config.normalizedValueMode(),
                    queried.value, queried.prefix, queried.padWidth, queried.stringColumn);
            return created;
        }
    }

    private QueriedSequenceValue queryCurrentValueFromTarget(String code) throws Exception {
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
        boolean hasPrefixCol = config.hasPrefixColumn();
        boolean hasLengthCol = config.hasLengthColumn();
        StringBuilder selectCols = new StringBuilder(valCol);
        int prefixIdx = -1;
        int lengthIdx = -1;
        int colCursor = 2;
        if (hasPrefixCol) {
            selectCols.append(", ").append(quoter.quoteIdentifier(config.getPrefixColumn().trim()));
            prefixIdx = colCursor++;
        }
        if (hasLengthCol) {
            selectCols.append(", ").append(quoter.quoteIdentifier(config.getLengthColumn().trim()));
            lengthIdx = colCursor++;
        }
        String sql = "SELECT " + selectCols + " FROM " + qualifiedTable + " WHERE " + codeCol + " = ?";

        try (Connection conn = dsManager.getConnection(targetDs);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            try { ps.setQueryTimeout(15); } catch (Throwable ignored) {}
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new BizException(ErrorCode.INVALID_PARAM,
                            "目标库业务序列表 [" + config.getTableName() + "] 中未找到序列编码 [" + code + "]，请先在序列表中初始化该编码");
                }
                boolean stringCol = false;
                try {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    if (rsmd != null && rsmd.getColumnCount() >= 1) {
                        stringCol = isStringColumnType(rsmd.getColumnType(1));
                    }
                } catch (Throwable ignored) {}
                Object raw = stringCol ? rs.getString(1) : rs.getObject(1);
                if (!stringCol && raw instanceof CharSequence) {
                    stringCol = true;
                }
                long defaultWhenNull = config.isNextValueMode() ? 1L : 0L;
                long val = parseLongSequenceValue(raw, code, defaultWhenNull);

                String prefix = "";
                if (prefixIdx > 0) {
                    Object rawPrefix = rs.getObject(prefixIdx);
                    if (rawPrefix != null) {
                        prefix = String.valueOf(rawPrefix).trim();
                    }
                }

                int padWidth = 0;
                if (lengthIdx > 0) {
                    Object rawLen = rs.getObject(lengthIdx);
                    try {
                        padWidth = parsePadWidthValue(rawLen, code);
                    } catch (BizException lenEx) {
                        throw new InvalidSequenceLengthException(lenEx);
                    }
                }

                return new QueriedSequenceValue(val, stringCol, prefix, padWidth);
            }
        }
    }

    public static int parsePadWidthValue(Object raw, String code) {
        if (raw == null) {
            return 0;
        }
        long widthLong;
        if (raw instanceof BigDecimal) {
            try {
                widthLong = ((BigDecimal) raw).longValueExact();
            } catch (ArithmeticException ex) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "业务序列表编码 [" + code + "] 编码位数 [" + raw + "] 必须是 0..64 之间的整数");
            }
        } else if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long) {
            widthLong = ((Number) raw).longValue();
        } else if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || Math.rint(d) != d) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "业务序列表编码 [" + code + "] 编码位数 [" + raw + "] 必须是 0..64 之间的整数");
            }
            try {
                widthLong = BigDecimal.valueOf(d).longValueExact();
            } catch (ArithmeticException ex) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "业务序列表编码 [" + code + "] 编码位数 [" + raw + "] 必须是 0..64 之间的整数");
            }
        } else {
            String s = String.valueOf(raw).trim();
            if (s.isEmpty()) {
                return 0;
            }
            try {
                widthLong = new BigDecimal(s).longValueExact();
            } catch (Exception ex) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "业务序列表编码 [" + code + "] 编码位数 [" + s + "] 必须是 0..64 之间的整数");
            }
        }
        if (widthLong < 0L || widthLong > 64L) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "业务序列表编码 [" + code + "] 编码位数 [" + widthLong + "] 超出合法范围（必须是 0..64 之间的整数）");
        }
        return (int) widthLong;
    }

    private static boolean isStringColumnType(int sqlType) {
        switch (sqlType) {
            case Types.CHAR:
            case Types.VARCHAR:
            case Types.LONGVARCHAR:
            case Types.NCHAR:
            case Types.NVARCHAR:
            case Types.LONGNVARCHAR:
            case Types.CLOB:
            case Types.NCLOB:
                return true;
            default:
                return false;
        }
    }

    public static long parseLongSequenceValue(Object raw, String code) {
        return parseLongSequenceValue(raw, code, 0L);
    }

    public static long parseLongSequenceValue(Object raw, String code, long defaultWhenNull) {
        if (raw == null) {
            return defaultWhenNull;
        }
        if (raw instanceof BigDecimal) {
            try {
                return ((BigDecimal) raw).longValueExact();
            } catch (ArithmeticException ex) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "业务序列表编码 [" + code + "] 当前值 [" + raw + "] 不是合法整数");
            }
        }
        if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "业务序列表编码 [" + code + "] 当前值 [" + raw + "] 不是合法整数");
            }
            try {
                return BigDecimal.valueOf(d).longValueExact();
            } catch (ArithmeticException ex) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "业务序列表编码 [" + code + "] 当前值 [" + raw + "] 不是合法整数");
            }
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return defaultWhenNull;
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
        Set<String> targetCodes = new java.util.TreeSet<String>();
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
        String numericUpdateSql = "UPDATE " + qualifiedTable + " SET " + valCol + " = ? WHERE "
                + codeCol + " = ? AND (" + valCol + " IS NULL OR " + valCol + " < ?)";
        String stringSelectSql = "SELECT " + valCol + " FROM " + qualifiedTable + " WHERE " + codeCol + " = ?";
        String stringUpdateSql = "UPDATE " + qualifiedTable + " SET " + valCol + " = ? WHERE "
                + codeCol + " = ? AND (" + valCol + " IS NULL OR " + valCol + " = ?)";

        boolean originalAutoCommit = true;
        try {
            originalAutoCommit = tgtConn.getAutoCommit();
        } catch (Throwable ignored) {}

        PreparedStatement numericPs = null;
        PreparedStatement stringSelectPs = null;
        PreparedStatement stringUpdatePs = null;
        try {
            for (String code : targetCodes) {
                SequenceState st = states.get(code);
                if (st == null || st.getIssuedCount() <= 0L) {
                    continue;
                }
                long newVal;
                long issuedSnapshot;
                int updated;
                Object syncLock = syncLocks.computeIfAbsent(code, k -> new Object());
                synchronized (syncLock) {
                    long lastIssued = st.cursor.get();
                    issuedSnapshot = st.issuedCountFromCursor(lastIssued);
                    if (issuedSnapshot <= 0L) {
                        continue;
                    }
                    newVal = st.computeSyncBackValueFromCursor(lastIssued);
                    if (st.stringValueColumn) {
                        if (stringSelectPs == null) {
                            stringSelectPs = tgtConn.prepareStatement(stringSelectSql);
                            try { stringSelectPs.setQueryTimeout(30); } catch (Throwable ignored) {}
                        }
                        if (stringUpdatePs == null) {
                            stringUpdatePs = tgtConn.prepareStatement(stringUpdateSql);
                            try { stringUpdatePs.setQueryTimeout(30); } catch (Throwable ignored) {}
                        }
                        updated = syncStringColumnCode(stringSelectPs, stringUpdatePs, code, newVal);
                    } else {
                        if (numericPs == null) {
                            numericPs = tgtConn.prepareStatement(numericUpdateSql);
                            try { numericPs.setQueryTimeout(30); } catch (Throwable ignored) {}
                        }
                        numericPs.setLong(1, newVal);
                        numericPs.setString(2, code);
                        numericPs.setLong(3, newVal);
                        updated = numericPs.executeUpdate();
                    }
                }
                SyncItemResult item = new SyncItemResult();
                item.setCode(code);
                item.setInitialValue(st.initialDbValue);
                item.setSyncedValue(newVal);
                item.setIssuedCount(issuedSnapshot);
                item.setUpdatedRows(updated);
                results.add(item);
                log.info("Synced tableSeq('{}') to {}.{}: {} -> {} (+{}, updatedRows={}, stringCol={})",
                        code, schema, config.getTableName(), st.initialDbValue, newVal,
                        issuedSnapshot, updated, st.stringValueColumn);
            }
            if (!originalAutoCommit) {
                tgtConn.commit();
            }
        } catch (Exception ex) {
            if (!originalAutoCommit) {
                try { tgtConn.rollback(); } catch (Throwable ignored) {}
            }
            throw ex;
        } finally {
            closeQuietly(numericPs);
            closeQuietly(stringSelectPs);
            closeQuietly(stringUpdatePs);
        }
        return results;
    }

    private static int syncStringColumnCode(PreparedStatement selectPs,
                                            PreparedStatement updatePs,
                                            String code,
                                            long newVal) throws Exception {
        String newValStr = String.valueOf(newVal);
        for (int attempt = 0; attempt < 5; attempt++) {
            selectPs.setString(1, code);
            String currentRaw = null;
            boolean found = false;
            try (ResultSet rs = selectPs.executeQuery()) {
                if (rs.next()) {
                    found = true;
                    currentRaw = rs.getString(1);
                }
            }
            if (!found) {
                return 0;
            }
            boolean isEmptyOrNull = (currentRaw == null || currentRaw.trim().isEmpty());
            if (!isEmptyOrNull) {
                long dbVal = parseLongSequenceValue(currentRaw, code);
                if (dbVal >= newVal) {
                    return 0;
                }
            }
            updatePs.setString(1, newValStr);
            updatePs.setString(2, code);
            if (currentRaw == null) {
                updatePs.setNull(3, Types.VARCHAR);
            } else {
                updatePs.setString(3, currentRaw);
            }
            int updated = updatePs.executeUpdate();
            if (updated > 0) {
                return updated;
            }
        }
        return 0;
    }

    private static void closeQuietly(PreparedStatement ps) {
        if (ps != null) {
            try {
                ps.close();
            } catch (Throwable ignored) {}
        }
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
            snap.put(e.getKey(), Long.valueOf(e.getValue().getIssuedCount()));
        }
        return snap;
    }
}
