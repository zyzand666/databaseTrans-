package com.company.migrator.engine;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.spi.DbDialect;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Target-table Post-Migration Cleanup SQL (Post-SQL) validator and transactional executor.
 *
 * Security & execution guarantees:
 * - Single statement only (optional single trailing semicolon allowed; multi-statement rejected).
 * - Whitelist statement verbs: UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE.
 * - Explicitly forbids CALL/EXEC/BEGIN/DROP/TRUNCATE/ALTER/CREATE/GRANT/REVOKE/SHUTDOWN/COMMIT/ROLLBACK/SELECT.
 * - Warns (without blocking) when UPDATE or DELETE lacks a top-level WHERE clause.
 * - Switches session default schema via SourceSqlBuilder.applySessionSchema and restores original schema in finally.
 * - Runs each statement in an independent autoCommit=false transaction with queryTimeout and cancel support.
 */
@Component
public class PostSqlExecutor {
    private static final Logger log = LoggerFactory.getLogger(PostSqlExecutor.class);

    public static final String WARN_NO_WHERE = "检测到无 WHERE 条件的整表更新/删除，请确认是否预期清洗整表";
    private static final int DEFAULT_TIMEOUT_SEC = 300;
    private static final int MAX_TIMEOUT_SEC = 86400;
    private static final int SQL_PREVIEW_MAX_LEN = 500;

    private static final Set<String> ALLOWED_TOP_VERBS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "UPDATE", "DELETE", "MERGE", "INSERT", "WITH", "ANALYZE"
    )));

    private static final Set<String> ALLOWED_WITH_MAIN_VERBS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "UPDATE", "DELETE", "MERGE", "INSERT"
    )));

    private static final Set<String> FORBIDDEN_PROC_VERBS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "CALL", "EXEC", "EXECUTE", "BEGIN", "DECLARE", "DO"
    )));

    private static final Set<String> FORBIDDEN_DDL_DCL_TCL_VERBS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "DROP", "TRUNCATE", "ALTER", "CREATE", "GRANT", "REVOKE", "SHUTDOWN", "COMMIT", "ROLLBACK",
            "SAVEPOINT", "RENAME", "LOCK", "UNLOCK", "PREPARE", "DEALLOCATE", "COPY", "LOAD", "IMPORT"
    )));

    private static final Set<String> FORBIDDEN_INNER_KEYWORDS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "DROP", "TRUNCATE", "ALTER", "CREATE", "GRANT", "REVOKE", "SHUTDOWN", "COMMIT", "ROLLBACK",
            "CALL", "EXEC", "EXECUTE"
    )));

    private final DynamicDataSourceManager dsManager;

    public PostSqlExecutor(DynamicDataSourceManager dsManager) {
        this.dsManager = dsManager;
    }

    @Data
    public static class PostSqlValidateResult {
        private boolean valid;
        private String statementType;
        private String error;
        private List<String> warnings = new ArrayList<String>();
        private String renderedSql;
        private boolean explainChecked;
        private String explainError;
    }

    @Data
    public static class PostSqlRunResult {
        private boolean success;
        private String statementType;
        private long affectedRows;
        private long elapsedMs;
        private String renderedSql;
        private String error;
        private List<String> warnings = new ArrayList<String>();
    }

    @Data
    public static class PostSqlExecItem {
        private String id;
        private String name;
        private String phase = "POST"; // PRE | POST
        private String targetTable;
        private String statementType;
        private String status; // SUCCESS | FAILED | WARN_FAILED | SKIPPED
        private long affectedRows;
        private long elapsedMs;
        private String message;
        private String sqlPreview;
    }

    private static final class SimpleToken {
        final String text;
        final String upper;
        final int depth;
        final boolean symbol;
        final boolean quoted;

        SimpleToken(String text, int depth, boolean symbol, boolean quoted) {
            this.text = text;
            this.upper = text.toUpperCase(Locale.ROOT);
            this.depth = depth;
            this.symbol = symbol;
            this.quoted = quoted;
        }
    }

    /**
     * Pure static security and syntax validation (safe to call from DSL save / batch pre-check / lint without DB).
     */
    public static PostSqlValidateResult validateStatic(String rawSql) {
        return validateStaticInternal(rawSql, true);
    }

    private static PostSqlValidateResult validateStaticInternal(String rawSql, boolean allowTrailingSemicolon) {
        PostSqlValidateResult res = new PostSqlValidateResult();
        if (rawSql == null || rawSql.trim().isEmpty()) {
            res.setValid(false);
            res.setError("清洗 SQL 不能为空");
            return res;
        }

        String stripped;
        try {
            stripped = SourceSqlBuilder.stripSqlLiteralsAndComments(rawSql, "清洗 SQL");
        } catch (BizException ex) {
            res.setValid(false);
            res.setError(ex.getMessage());
            return res;
        }

        String trimmedStripped = stripped.trim();
        if (trimmedStripped.isEmpty()) {
            res.setValid(false);
            res.setError("清洗 SQL 不能为空（仅包含注释或空白字符）");
            return res;
        }

        // Allow at most ONE trailing semicolon; reject any semicolon inside the statement or multiple semicolons
        if (allowTrailingSemicolon && trimmedStripped.endsWith(";")) {
            trimmedStripped = trimmedStripped.substring(0, trimmedStripped.length() - 1).trim();
        }
        if (trimmedStripped.isEmpty()) {
            res.setValid(false);
            res.setError("清洗 SQL 不能为空");
            return res;
        }
        if (trimmedStripped.contains(";")) {
            res.setValid(false);
            res.setError("每个清洗步骤仅允许配置单条 SQL，严禁使用分号分隔多条语句");
            return res;
        }

        List<SimpleToken> tokens = tokenizeStripped(trimmedStripped);
        if (tokens.isEmpty()) {
            res.setValid(false);
            res.setError("清洗 SQL 不能为空");
            return res;
        }

        SimpleToken first = tokens.get(0);
        if (first.symbol || first.quoted) {
            res.setValid(false);
            res.setError("清洗 SQL 必须以合法 DML 关键字开头（UPDATE / DELETE / MERGE / INSERT / WITH / ANALYZE）");
            return res;
        }

        String topVerb = first.upper;
        if (FORBIDDEN_PROC_VERBS.contains(topVerb)) {
            res.setValid(false);
            res.setError("暂不支持存储过程或匿名块（" + topVerb + "），仅支持单条 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE 语句");
            return res;
        }
        if ("SELECT".equals(topVerb)) {
            res.setValid(false);
            res.setError("禁止纯 SELECT 查询语句（无清洗写入意义），仅允许 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE");
            return res;
        }
        if (FORBIDDEN_DDL_DCL_TCL_VERBS.contains(topVerb)) {
            res.setValid(false);
            res.setError("出于安全管控要求，禁止执行 " + topVerb + " 语句，仅允许单条 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE");
            return res;
        }
        if (!ALLOWED_TOP_VERBS.contains(topVerb)) {
            res.setValid(false);
            res.setError("不支持的 SQL 语句类型「" + topVerb + "」，仅允许 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE");
            return res;
        }

        String effectiveStmtType = topVerb;
        String effectiveMainVerb = topVerb;
        int mainVerbIdx = 0;

        if ("WITH".equals(topVerb)) {
            int resolvedIdx = locateWithMainVerbIndex(tokens);
            if (resolvedIdx < 0 || resolvedIdx >= tokens.size()) {
                res.setValid(false);
                res.setError("WITH 公用表表达式（CTE）语法不完整，后方必须紧跟 UPDATE / DELETE / INSERT / MERGE 语句");
                return res;
            }
            SimpleToken mainTok = tokens.get(resolvedIdx);
            if (mainTok.symbol || mainTok.quoted) {
                res.setValid(false);
                res.setError("WITH 后必须紧跟 UPDATE / DELETE / INSERT / MERGE 语句");
                return res;
            }
            String mainVerb = mainTok.upper;
            if ("SELECT".equals(mainVerb)) {
                res.setValid(false);
                res.setError("禁止纯 WITH ... SELECT 查询语句（无清洗意义），WITH 后仅允许 UPDATE / DELETE / INSERT / MERGE");
                return res;
            }
            if (!ALLOWED_WITH_MAIN_VERBS.contains(mainVerb)) {
                res.setValid(false);
                res.setError("WITH 后不支持「" + mainVerb + "」语句，仅允许 UPDATE / DELETE / INSERT / MERGE");
                return res;
            }
            effectiveStmtType = "WITH_" + mainVerb;
            effectiveMainVerb = mainVerb;
            mainVerbIdx = resolvedIdx;
        }

        // Secondary scan across all unquoted tokens for forbidden DDL/DCL/TCL/file-export constructs
        for (int i = 0; i < tokens.size(); i++) {
            SimpleToken tk = tokens.get(i);
            if (tk.quoted || tk.symbol) {
                continue;
            }
            if (FORBIDDEN_INNER_KEYWORDS.contains(tk.upper)) {
                boolean qualifiedColumn = i > 0
                        && tokens.get(i - 1).symbol
                        && ".".equals(tokens.get(i - 1).text);
                boolean truncateFuncCall = "TRUNCATE".equals(tk.upper)
                        && i + 1 < tokens.size()
                        && tokens.get(i + 1).symbol
                        && "(".equals(tokens.get(i + 1).text);
                if (!qualifiedColumn && !truncateFuncCall) {
                    res.setValid(false);
                    res.setError("检测到受限关键字「" + tk.upper + "」，清洗 SQL 禁止包含 DDL / 权限 / 事务控制 / 存储过程调用");
                    return res;
                }
            }
            if ("INTO".equals(tk.upper) && i + 1 < tokens.size() && !tokens.get(i + 1).quoted) {
                String nextUp = tokens.get(i + 1).upper;
                if ("OUTFILE".equals(nextUp) || "DUMPFILE".equals(nextUp)) {
                    res.setValid(false);
                    res.setError("检测到受限子句 INTO " + nextUp + "，已拒绝执行");
                    return res;
                }
            }
        }

        // Detect full-table UPDATE / DELETE without top-level WHERE clause (warning only, does not block)
        if ("UPDATE".equals(effectiveMainVerb) || "DELETE".equals(effectiveMainVerb)) {
            boolean hasTopLevelWhere = false;
            for (int i = mainVerbIdx + 1; i < tokens.size(); i++) {
                SimpleToken tk = tokens.get(i);
                if (tk.depth == 0 && !tk.quoted && !tk.symbol && "WHERE".equals(tk.upper)) {
                    hasTopLevelWhere = true;
                    break;
                }
            }
            if (!hasTopLevelWhere) {
                res.getWarnings().add(WARN_NO_WHERE);
            }
        }

        res.setValid(true);
        res.setStatementType(effectiveStmtType);
        res.setRenderedSql(allowTrailingSemicolon ? stripTrailingSemicolon(rawSql) : rawSql);
        return res;
    }

    /**
     * Renders ${targetSchema}, ${targetTable}, and ${batchNo} placeholders safely and strips any single trailing semicolon.
     */
    public static String renderPlaceholders(String rawSql, String targetSchema, String targetTable, String batchNo) {
        if (rawSql == null) {
            return "";
        }
        String schemaVal = validateIdentifierPlaceholder(targetSchema, "${targetSchema}");
        String tableVal = validateIdentifierPlaceholder(targetTable, "${targetTable}");
        String batchVal = sanitizeBatchNoPlaceholder(batchNo);

        String rendered = rawSql;
        if (schemaVal.isEmpty()) {
            rendered = rendered
                    .replace("\"${targetSchema}\".", "")
                    .replace("`${targetSchema}`.", "")
                    .replace("[${targetSchema}].", "")
                    .replace("${targetSchema}.", "");
        }
        rendered = rendered.replace("${targetSchema}", schemaVal);
        rendered = rendered.replace("${targetTable}", tableVal);
        rendered = rendered.replace("${batchNo}", batchVal);
        return stripTrailingSemicolon(rendered);
    }

    /**
     * Static validation + placeholder rendering + optional live EXPLAIN syntax pre-check against target DB.
     */
    public PostSqlValidateResult validate(MigDatasource ds, DbDialect dialect,
                                          String defaultSchema, String targetTable, String sql) {
        if (sql == null || sql.trim().isEmpty()) {
            return validateStaticInternal(sql, true);
        }
        String rendered;
        try {
            rendered = renderPlaceholders(sql, defaultSchema, targetTable, "PREVIEW_BATCH");
        } catch (BizException ex) {
            PostSqlValidateResult err = new PostSqlValidateResult();
            err.setValid(false);
            err.setError(ex.getMessage());
            return err;
        }

        PostSqlValidateResult res = validateStaticInternal(rendered, false);
        res.setRenderedSql(rendered);
        if (!res.isValid()) {
            return res;
        }

        if (ds == null) {
            return res;
        }

        String stmtType = res.getStatementType() != null ? res.getStatementType().toUpperCase(Locale.ROOT) : "";
        if ("ANALYZE".equals(stmtType)) {
            res.setExplainChecked(false);
            return res;
        }

        String dbType = resolveDbType(ds, dialect);
        try (Connection conn = dsManager.getConnection(ds)) {
            SchemaRestoreState restoreState = captureSessionSchema(conn, dbType);
            boolean prevAutoCommit = true;
            try {
                prevAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                SourceSqlBuilder.applySessionSchema(conn, dbType, defaultSchema);

                String explainSql = buildExplainSql(dbType, stmtType, rendered);
                if (explainSql == null) {
                    res.setExplainChecked(false);
                    return res;
                }
                try (Statement st = conn.createStatement()) {
                    try {
                        st.setQueryTimeout(15);
                    } catch (Throwable ignored) {
                    }
                    boolean hasRs = st.execute(explainSql);
                    if (hasRs) {
                        try (ResultSet rs = st.getResultSet()) {
                            // consume/close silently
                        }
                    }
                    res.setExplainChecked(true);
                    res.setExplainError(null);
                } catch (SQLException explainEx) {
                    String errMsg = explainEx.getMessage() != null ? explainEx.getMessage().trim() : explainEx.toString();
                    if (isExplainUnsupportedError(errMsg)) {
                        res.setExplainChecked(false);
                        res.setExplainError("目标库不支持该语句的 EXPLAIN 预检，已通过静态安全校验（" + errMsg + "）");
                    } else {
                        res.setValid(false);
                        res.setExplainChecked(true);
                        res.setExplainError(errMsg);
                        res.setError("目标库语法预检未通过: " + errMsg);
                    }
                }
            } finally {
                try {
                    conn.rollback();
                } catch (Throwable ignored) {
                }
                restoreSessionSchema(conn, dbType, restoreState);
                try {
                    conn.setAutoCommit(prevAutoCommit);
                } catch (Throwable ignored) {
                }
            }
        } catch (Exception connEx) {
            String msg = connEx.getMessage() != null ? connEx.getMessage().trim() : connEx.toString();
            res.setExplainChecked(false);
            res.setExplainError("连接目标库进行 EXPLAIN 预检失败（已通过静态安全校验）: " + msg);
            log.debug("Post-SQL live EXPLAIN skipped due to connection error: {}", msg);
        }
        return res;
    }

    /**
     * Standalone single-step execution for editor "立即单独试跑" button (independent transaction, commits on success).
     */
    public PostSqlRunResult executeOnce(MigDatasource ds, DbDialect dialect,
                                        String defaultSchema, String targetTable,
                                        String name, String sql, int timeoutSec) {
        PostSqlRunResult out = new PostSqlRunResult();
        long startMs = System.currentTimeMillis();

        if (sql == null || sql.trim().isEmpty()) {
            PostSqlValidateResult emptyCheck = validateStaticInternal(sql, true);
            out.setSuccess(false);
            out.setError(emptyCheck.getError());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }

        String manualBatchNo = "MANUAL_" + System.currentTimeMillis();
        String rendered;
        try {
            rendered = renderPlaceholders(sql, defaultSchema, targetTable, manualBatchNo);
        } catch (BizException ex) {
            out.setSuccess(false);
            out.setError(ex.getMessage());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }
        out.setRenderedSql(rendered);

        PostSqlValidateResult check = validateStaticInternal(rendered, false);
        out.setWarnings(new ArrayList<String>(check.getWarnings()));
        out.setStatementType(check.getStatementType());
        if (!check.isValid()) {
            out.setSuccess(false);
            out.setError(check.getError());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }

        String dbType = resolveDbType(ds, dialect);
        try (Connection conn = dsManager.getConnection(ds)) {
            return executeOnConnection(conn, dbType, defaultSchema, rendered,
                    check.getStatementType(), out.getWarnings(), timeoutSec, "清洗 SQL", null, null, null);
        } catch (Exception ex) {
            out.setSuccess(false);
            out.setError(ex.getMessage() != null ? ex.getMessage() : ex.toString());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }
    }

    /**
     * Reusable per-connection session that captures & restores session schema and autoCommit once
     * across multiple sequential Pre-SQL or Post-SQL steps on the same connection.
     */
    public static final class BatchSession implements AutoCloseable {
        private final Connection conn;
        private final String dbType;
        private final SchemaRestoreState restoreState;
        private final boolean prevAutoCommit;
        private String currentAppliedSchema;
        private boolean closed;

        BatchSession(Connection conn, String dbType) throws SQLException {
            this.conn = conn;
            this.dbType = dbType;
            this.restoreState = captureSessionSchema(conn, dbType);
            this.prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
        }

        void ensureSchema(String targetSchema) {
            String normalized = targetSchema != null ? targetSchema.trim() : "";
            if (normalized.isEmpty()) {
                if (currentAppliedSchema != null) {
                    restoreSessionSchema(conn, dbType, restoreState);
                    currentAppliedSchema = null;
                }
                return;
            }
            if (!normalized.equals(currentAppliedSchema)) {
                SourceSqlBuilder.applySessionSchema(conn, dbType, normalized);
                currentAppliedSchema = normalized;
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                restoreSessionSchema(conn, dbType, restoreState);
            } catch (Throwable ignored) {
            }
            try {
                conn.setAutoCommit(prevAutoCommit);
            } catch (Throwable ignored) {
            }
        }
    }

    public BatchSession openBatchSession(Connection conn, String dbType) throws SQLException {
        return new BatchSession(conn, dbType);
    }

    /**
     * Runtime execution for BatchOrchestrator reusing a shared BatchSession across multiple steps
     * on the same connection (single schema capture/restore + single static validation).
     */
    public PostSqlRunResult executeInBatch(BatchSession session,
                                           String targetSchema, String targetTable,
                                           String batchNo, MappingJobDsl.PostSqlSpec spec,
                                           AtomicBoolean cancelled,
                                           Consumer<Statement> onStmtStart,
                                           Consumer<Statement> onStmtEnd) {
        PostSqlRunResult out = new PostSqlRunResult();
        long startMs = System.currentTimeMillis();

        String rawSql = spec != null ? spec.getSql() : null;
        if (rawSql == null || rawSql.trim().isEmpty()) {
            PostSqlValidateResult emptyCheck = validateStaticInternal(rawSql, true);
            out.setSuccess(false);
            out.setError(emptyCheck.getError());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }

        String rendered;
        try {
            rendered = renderPlaceholders(rawSql, targetSchema, targetTable, batchNo);
        } catch (BizException ex) {
            out.setSuccess(false);
            out.setError(ex.getMessage());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }
        out.setRenderedSql(rendered);

        PostSqlValidateResult check = validateStaticInternal(rendered, false);
        out.setWarnings(new ArrayList<String>(check.getWarnings()));
        out.setStatementType(check.getStatementType());
        if (!check.isValid()) {
            out.setSuccess(false);
            out.setError(check.getError());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }

        int timeoutSec = (spec != null && spec.getTimeoutSec() > 0) ? spec.getTimeoutSec() : DEFAULT_TIMEOUT_SEC;
        String phaseLabel = resolveCancelPhaseLabel(spec);
        if (cancelled != null && cancelled.get()) {
            out.setSuccess(false);
            out.setError("批次已取消，跳过执行" + phaseLabel);
            out.setElapsedMs(0L);
            return out;
        }
        session.ensureSchema(targetSchema);
        return executeOnPreparedConnection(session.conn, rendered,
                check.getStatementType(), out.getWarnings(), timeoutSec, phaseLabel,
                cancelled, onStmtStart, onStmtEnd);
    }

    /**
     * Runtime execution for BatchOrchestrator with batchNo rendering, cancel signal and active statement hook.
     */
    public PostSqlRunResult executeInBatch(Connection conn, String dbType,
                                           String targetSchema, String targetTable,
                                           String batchNo, MappingJobDsl.PostSqlSpec spec,
                                           AtomicBoolean cancelled,
                                           Consumer<Statement> onStmtStart,
                                           Consumer<Statement> onStmtEnd) {
        PostSqlRunResult out = new PostSqlRunResult();
        long startMs = System.currentTimeMillis();

        String rawSql = spec != null ? spec.getSql() : null;
        if (rawSql == null || rawSql.trim().isEmpty()) {
            PostSqlValidateResult emptyCheck = validateStaticInternal(rawSql, true);
            out.setSuccess(false);
            out.setError(emptyCheck.getError());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }

        String rendered;
        try {
            rendered = renderPlaceholders(rawSql, targetSchema, targetTable, batchNo);
        } catch (BizException ex) {
            out.setSuccess(false);
            out.setError(ex.getMessage());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }
        out.setRenderedSql(rendered);

        PostSqlValidateResult check = validateStaticInternal(rendered, false);
        out.setWarnings(new ArrayList<String>(check.getWarnings()));
        out.setStatementType(check.getStatementType());
        if (!check.isValid()) {
            out.setSuccess(false);
            out.setError(check.getError());
            out.setElapsedMs(Math.max(0L, System.currentTimeMillis() - startMs));
            return out;
        }

        int timeoutSec = (spec != null && spec.getTimeoutSec() > 0) ? spec.getTimeoutSec() : DEFAULT_TIMEOUT_SEC;
        String phaseLabel = resolveCancelPhaseLabel(spec);
        return executeOnConnection(conn, dbType, targetSchema, rendered,
                check.getStatementType(), out.getWarnings(), timeoutSec, phaseLabel,
                cancelled, onStmtStart, onStmtEnd);
    }

    private static String resolveCancelPhaseLabel(MappingJobDsl.PostSqlSpec spec) {
        if (spec == null) {
            return "清洗 SQL";
        }
        return "PRE".equals(MappingJobDsl.normalizePostSqlPhase(spec.getPhase()))
                ? "迁前清洗 SQL" : "迁后清洗 SQL";
    }

    private PostSqlRunResult executeOnConnection(Connection conn, String dbType,
                                                 String targetSchema, String renderedSql,
                                                 String statementType, List<String> warnings,
                                                 int timeoutSec, String phaseLabel,
                                                 AtomicBoolean cancelled,
                                                 Consumer<Statement> onStmtStart,
                                                 Consumer<Statement> onStmtEnd) {
        if (cancelled != null && cancelled.get()) {
            PostSqlRunResult out = new PostSqlRunResult();
            out.setStatementType(statementType);
            out.setRenderedSql(renderedSql);
            if (warnings != null) {
                out.setWarnings(new ArrayList<String>(warnings));
            }
            out.setSuccess(false);
            out.setError("批次已取消，跳过执行" + phaseLabel);
            out.setElapsedMs(0L);
            return out;
        }

        SchemaRestoreState restoreState = captureSessionSchema(conn, dbType);
        boolean prevAutoCommit = true;
        try {
            prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            SourceSqlBuilder.applySessionSchema(conn, dbType, targetSchema);
            return executeOnPreparedConnection(conn, renderedSql, statementType, warnings,
                    timeoutSec, phaseLabel, cancelled, onStmtStart, onStmtEnd);
        } catch (Exception ex) {
            PostSqlRunResult out = new PostSqlRunResult();
            out.setStatementType(statementType);
            out.setRenderedSql(renderedSql);
            if (warnings != null) {
                out.setWarnings(new ArrayList<String>(warnings));
            }
            out.setSuccess(false);
            out.setError(ex.getMessage() != null ? ex.getMessage().trim() : ex.toString());
            out.setElapsedMs(1L);
            return out;
        } finally {
            restoreSessionSchema(conn, dbType, restoreState);
            try {
                conn.setAutoCommit(prevAutoCommit);
            } catch (Throwable ignored) {
            }
        }
    }

    private PostSqlRunResult executeOnPreparedConnection(Connection conn, String renderedSql,
                                                         String statementType, List<String> warnings,
                                                         int timeoutSec, String phaseLabel,
                                                         AtomicBoolean cancelled,
                                                         Consumer<Statement> onStmtStart,
                                                         Consumer<Statement> onStmtEnd) {
        PostSqlRunResult out = new PostSqlRunResult();
        out.setStatementType(statementType);
        out.setRenderedSql(renderedSql);
        if (warnings != null) {
            out.setWarnings(new ArrayList<String>(warnings));
        }
        long startMs = System.currentTimeMillis();

        if (cancelled != null && cancelled.get()) {
            out.setSuccess(false);
            out.setError("批次已取消，跳过执行" + phaseLabel);
            out.setElapsedMs(0L);
            return out;
        }

        int effectiveTimeout = timeoutSec > 0 ? Math.min(timeoutSec, MAX_TIMEOUT_SEC) : DEFAULT_TIMEOUT_SEC;
        boolean committed = false;

        try {
            try (Statement st = conn.createStatement()) {
                try {
                    st.setQueryTimeout(effectiveTimeout);
                } catch (Throwable ignored) {
                }
                if (onStmtStart != null) {
                    onStmtStart.accept(st);
                }
                try {
                    if (cancelled != null && cancelled.get()) {
                        try {
                            st.cancel();
                        } catch (Throwable ignored) {
                        }
                        throw new SQLException("批次已取消，" + phaseLabel + "已中止并回滚");
                    }
                    boolean currentIsRs = st.execute(renderedSql);
                    long totalRsRows = 0L;
                    long totalUpdateCount = 0L;
                    int resultLoopGuard = 0;
                    while (resultLoopGuard++ < 100) {
                        if (currentIsRs) {
                            try (ResultSet rs = st.getResultSet()) {
                                if (rs != null) {
                                    while (rs.next()) {
                                        if (cancelled != null && cancelled.get()) {
                                            throw new SQLException("批次已取消，" + phaseLabel + "已中止并回滚");
                                        }
                                        totalRsRows++;
                                    }
                                }
                            }
                        } else {
                            long uc = readRawUpdateCount(st);
                            if (uc < 0L) {
                                break;
                            }
                            totalUpdateCount += uc;
                        }
                        try {
                            currentIsRs = st.getMoreResults();
                        } catch (SQLException moreEx) {
                            break;
                        }
                    }
                    long affected = totalUpdateCount > 0L ? totalUpdateCount : totalRsRows;

                    if (cancelled != null && cancelled.get()) {
                        throw new SQLException("批次已取消，" + phaseLabel + "已中止并回滚");
                    }

                    conn.commit();
                    committed = true;
                    out.setSuccess(true);
                    out.setAffectedRows(Math.max(0L, affected));
                    out.setElapsedMs(Math.max(1L, System.currentTimeMillis() - startMs));
                    return out;
                } finally {
                    if (onStmtEnd != null) {
                        onStmtEnd.accept(st);
                    }
                }
            }
        } catch (Exception ex) {
            if (!committed) {
                try {
                    conn.rollback();
                } catch (Throwable rbEx) {
                    log.debug("Post-SQL rollback note: {}", rbEx.getMessage());
                }
            }
            out.setSuccess(false);
            if (cancelled != null && cancelled.get()) {
                out.setError("批次已取消，" + phaseLabel + "已中止并回滚");
            } else {
                out.setError(ex.getMessage() != null ? ex.getMessage().trim() : ex.toString());
            }
            out.setElapsedMs(Math.max(1L, System.currentTimeMillis() - startMs));
            return out;
        } finally {
            if (!committed) {
                try {
                    conn.rollback();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static String truncateSqlPreview(String sql) {
        if (sql == null) {
            return "";
        }
        String trimmed = sql.trim();
        if (trimmed.length() <= SQL_PREVIEW_MAX_LEN) {
            return trimmed;
        }
        return trimmed.substring(0, SQL_PREVIEW_MAX_LEN) + "...";
    }

    private static long readRawUpdateCount(Statement st) throws SQLException {
        try {
            return st.getLargeUpdateCount();
        } catch (UnsupportedOperationException | AbstractMethodError ignored) {
            return st.getUpdateCount();
        }
    }

    private static String resolveDbType(MigDatasource ds, DbDialect dialect) {
        if (dialect != null && dialect.dbType() != null && !dialect.dbType().trim().isEmpty()) {
            return dialect.dbType().trim().toUpperCase(Locale.ROOT);
        }
        if (ds != null && ds.getDbType() != null && !ds.getDbType().trim().isEmpty()) {
            return ds.getDbType().trim().toUpperCase(Locale.ROOT);
        }
        return "";
    }

    static String buildExplainSql(String dbType, String stmtType, String renderedSql) {
        String dt = dbType != null ? dbType.toUpperCase(Locale.ROOT) : "";
        if (dt.contains("ORACLE")) {
            return "EXPLAIN PLAN FOR " + renderedSql;
        }
        if ("DM8".equals(dt) || "DM".equals(dt) || dt.contains("DAMENG")
                || dt.contains("POSTGRES") || dt.contains("OPENGAUSS") || dt.contains("GAUSS") || "H2".equals(dt)) {
            return "EXPLAIN " + renderedSql;
        }
        if (dt.contains("MYSQL") || dt.contains("MARIA")) {
            if ("MERGE".equals(stmtType)) {
                return null;
            }
            return "EXPLAIN " + renderedSql;
        }
        return null;
    }

    private static boolean isExplainUnsupportedError(String errMsg) {
        if (errMsg == null) {
            return false;
        }
        String lower = errMsg.toLowerCase(Locale.ROOT);
        return lower.contains("plan_table")
                || lower.contains("ora-02402")
                || lower.contains("cannot explain")
                || lower.contains("explain is not supported")
                || lower.contains("不支持explain")
                || lower.contains("不支持 explain");
    }

    private static final class SchemaRestoreState {
        String schema;
        String pgSearchPath;
    }

    private static SchemaRestoreState captureSessionSchema(Connection conn, String dbType) {
        SchemaRestoreState state = new SchemaRestoreState();
        if (conn == null) {
            return state;
        }
        String dt = detectDialect(conn, dbType);
        if ("POSTGRESQL".equals(dt) || "OPENGAUSS".equals(dt)) {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SHOW search_path")) {
                if (rs.next()) {
                    state.pgSearchPath = rs.getString(1);
                }
            } catch (Throwable ignored) {
            }
            return state;
        }
        try {
            String sc = conn.getSchema();
            if (sc != null && !sc.trim().isEmpty()) {
                state.schema = sc.trim();
                return state;
            }
        } catch (Throwable ignored) {
        }
        String probeSql = null;
        if ("ORACLE".equals(dt) || "DM8".equals(dt)) {
            probeSql = "SELECT SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA') FROM DUAL";
        } else if ("MYSQL".equals(dt)) {
            probeSql = "SELECT DATABASE()";
        } else if ("H2".equals(dt)) {
            probeSql = "SELECT SCHEMA()";
        }
        if (probeSql != null) {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(probeSql)) {
                if (rs.next()) {
                    state.schema = rs.getString(1);
                }
            } catch (Throwable ignored) {
            }
        }
        return state;
    }

    private static void restoreSessionSchema(Connection conn, String dbType, SchemaRestoreState state) {
        if (conn == null || state == null) {
            return;
        }
        String dt = detectDialect(conn, dbType);
        if ("POSTGRESQL".equals(dt) || "OPENGAUSS".equals(dt)) {
            try (Statement st = conn.createStatement()) {
                if (state.pgSearchPath != null && !state.pgSearchPath.trim().isEmpty()
                        && !state.pgSearchPath.contains(";")) {
                    st.execute("SET search_path TO " + state.pgSearchPath.trim());
                } else {
                    st.execute("RESET search_path");
                }
            } catch (Throwable ignored) {
            }
            return;
        }
        if (state.schema != null && !state.schema.trim().isEmpty()) {
            SourceSqlBuilder.applySessionSchema(conn, dbType, state.schema);
        }
    }

    private static String detectDialect(Connection conn, String explicitDbType) {
        if (explicitDbType != null && !explicitDbType.trim().isEmpty()) {
            String t = explicitDbType.trim().toUpperCase(Locale.ROOT);
            if (t.contains("ORACLE")) return "ORACLE";
            if ("DM8".equals(t) || "DM".equals(t) || t.contains("DAMENG")) return "DM8";
            if (t.contains("OPENGAUSS") || t.contains("GAUSS")) return "OPENGAUSS";
            if (t.contains("POSTGRES") || "PG".equals(t)) return "POSTGRESQL";
            if (t.contains("MYSQL") || t.contains("MARIADB")) return "MYSQL";
            if ("H2".equals(t)) return "H2";
        }
        try {
            DatabaseMetaData md = conn.getMetaData();
            if (md != null) {
                String prod = md.getDatabaseProductName() != null ? md.getDatabaseProductName().toLowerCase(Locale.ROOT) : "";
                String url = md.getURL() != null ? md.getURL().toLowerCase(Locale.ROOT) : "";
                if (url.startsWith("jdbc:oracle:") || prod.contains("oracle")) return "ORACLE";
                if (url.startsWith("jdbc:dm:") || prod.contains("dm ") || prod.contains("dameng")) return "DM8";
                if (url.startsWith("jdbc:opengauss:") || prod.contains("opengauss")) return "OPENGAUSS";
                if (url.startsWith("jdbc:postgresql:") || prod.contains("postgres")) return "POSTGRESQL";
                if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")
                        || prod.contains("mysql") || prod.contains("mariadb")) return "MYSQL";
                if (url.startsWith("jdbc:h2:") || prod.contains("h2")) return "H2";
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static void mergeWarnings(List<String> target, List<String> additions) {
        if (target == null || additions == null || additions.isEmpty()) {
            return;
        }
        for (String w : additions) {
            if (w != null && !w.isEmpty() && !target.contains(w)) {
                target.add(w);
            }
        }
    }

    private static String validateIdentifierPlaceholder(String raw, String placeholderName) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.contains("--") || trimmed.contains("/*") || trimmed.contains("*/")) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "安全拦截：占位符 " + placeholderName + " 包含非法注释符号");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (Character.isWhitespace(ch) || Character.isISOControl(ch)
                    || ch == ';' || ch == '\'' || ch == '"' || ch == '`'
                    || ch == '[' || ch == ']' || ch == '\\' || ch == '/' || ch == '*') {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "安全拦截：占位符 " + placeholderName + " 包含非法字符「" + ch + "」");
            }
            boolean allowed = Character.isLetterOrDigit(ch) || ch == '_' || ch == '$' || ch == '#';
            if (!allowed) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "安全拦截：占位符 " + placeholderName + " 包含非法标识符字符「" + ch + "」");
            }
            if (ch == '#' && (i == 0 || i == trimmed.length() - 1)) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "安全拦截：占位符 " + placeholderName + " 不允许以 '#' 开头或结尾");
            }
        }
        return trimmed;
    }

    private static String sanitizeBatchNoPlaceholder(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.') {
                sb.append(ch);
            }
        }
        return sb.toString().replace("--", "_");
    }

    /**
     * Strips at most ONE trailing semicolon outside string literals and comments,
     * preserving all literals, identifiers, and interior formatting intact.
     */
    static String stripTrailingSemicolon(String sql) {
        if (sql == null) {
            return "";
        }
        int len = sql.length();
        int i = 0;
        int lastSemiIdx = -1;
        int lastSignificantAfterSemi = -1;
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i += 2;
                boolean closed = false;
                while (i + 1 < len) {
                    if (sql.charAt(i) == '/' && sql.charAt(i + 1) == '*') {
                        throw new BizException(ErrorCode.INVALID_PARAM,
                                "安全拦截：禁止在 SQL 中使用嵌套块注释 /* ... /* ... */");
                    }
                    if (sql.charAt(i) == '*' && sql.charAt(i + 1) == '/') {
                        closed = true;
                        i += 2;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new BizException(ErrorCode.INVALID_PARAM,
                            "安全拦截：SQL 包含未闭合的块注释 /* ... */");
                }
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                char q = c;
                i++;
                while (i < len) {
                    if (sql.charAt(i) == q) {
                        if (i + 1 < len && sql.charAt(i + 1) == q) {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                if (lastSemiIdx >= 0) {
                    lastSignificantAfterSemi = i;
                }
                continue;
            }
            if (c == ';') {
                lastSemiIdx = i;
                lastSignificantAfterSemi = -1;
                i++;
                continue;
            }
            if (lastSemiIdx >= 0) {
                lastSignificantAfterSemi = i;
            }
            i++;
        }
        if (lastSemiIdx >= 0 && lastSignificantAfterSemi < 0) {
            return (sql.substring(0, lastSemiIdx) + sql.substring(lastSemiIdx + 1)).trim();
        }
        return sql.trim();
    }

    /**
     * Locates the main statement verb token index after WITH [RECURSIVE] cte1 AS (...), cte2 AS (...).
     */
    private static int locateWithMainVerbIndex(List<SimpleToken> tokens) {
        int n = tokens.size();
        int i = 1; // skip WITH
        if (i < n && !tokens.get(i).symbol && !tokens.get(i).quoted && "RECURSIVE".equals(tokens.get(i).upper)) {
            i++;
        }
        int cteCount = 0;
        while (i < n) {
            // CTE name
            if (tokens.get(i).symbol) {
                return -1;
            }
            i++;
            // Optional CTE column list: (col1, col2)
            if (i < n && tokens.get(i).symbol && "(".equals(tokens.get(i).text) && tokens.get(i).depth == 0) {
                i = skipBalancedParens(tokens, i);
                if (i < 0) {
                    return -1;
                }
            }
            // Required AS keyword
            if (i >= n || tokens.get(i).symbol || tokens.get(i).quoted || !"AS".equals(tokens.get(i).upper)) {
                return -1;
            }
            i++;
            // Optional [NOT] MATERIALIZED
            if (i < n && !tokens.get(i).symbol && !tokens.get(i).quoted && "NOT".equals(tokens.get(i).upper)) {
                i++;
                if (i < n && !tokens.get(i).symbol && !tokens.get(i).quoted && "MATERIALIZED".equals(tokens.get(i).upper)) {
                    i++;
                } else {
                    return -1;
                }
            } else if (i < n && !tokens.get(i).symbol && !tokens.get(i).quoted && "MATERIALIZED".equals(tokens.get(i).upper)) {
                i++;
            }
            // Required CTE query body (...)
            if (i >= n || !tokens.get(i).symbol || !"(".equals(tokens.get(i).text) || tokens.get(i).depth != 0) {
                return -1;
            }
            i = skipBalancedParens(tokens, i);
            if (i < 0) {
                return -1;
            }
            cteCount++;
            // If followed by comma at depth 0, parse next CTE; otherwise done with WITH clause
            if (i < n && tokens.get(i).symbol && ",".equals(tokens.get(i).text) && tokens.get(i).depth == 0) {
                i++;
                continue;
            }
            break;
        }
        return (cteCount > 0 && i < n) ? i : -1;
    }

    private static int skipBalancedParens(List<SimpleToken> tokens, int openIdx) {
        int targetDepth = tokens.get(openIdx).depth;
        int i = openIdx + 1;
        while (i < tokens.size()) {
            SimpleToken tk = tokens.get(i);
            if (tk.symbol && ")".equals(tk.text) && tk.depth == targetDepth) {
                return i + 1;
            }
            i++;
        }
        return -1;
    }

    private static List<SimpleToken> tokenizeStripped(String strippedSql) {
        List<SimpleToken> out = new ArrayList<SimpleToken>();
        int len = strippedSql.length();
        int i = 0;
        int depth = 0;
        while (i < len) {
            char c = strippedSql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            // Empty placeholder literals produced by stripSqlLiteralsAndComments: '' or ""
            if (c == '\'' && i + 1 < len && strippedSql.charAt(i + 1) == '\'') {
                out.add(new SimpleToken("''", depth, false, true));
                i += 2;
                continue;
            }
            if (c == '"' && i + 1 < len && strippedSql.charAt(i + 1) == '"') {
                out.add(new SimpleToken("\"\"", depth, false, true));
                i += 2;
                continue;
            }
            // Preserve ${placeholder} as a single identifier token so ${targetSchema} doesn't confuse CTE/verb parser
            if (c == '$' && i + 1 < len && strippedSql.charAt(i + 1) == '{') {
                int close = strippedSql.indexOf('}', i + 2);
                if (close > i) {
                    out.add(new SimpleToken(strippedSql.substring(i, close + 1), depth, false, false));
                    i = close + 1;
                    continue;
                }
            }
            if (c == '(') {
                out.add(new SimpleToken("(", depth, true, false));
                depth++;
                i++;
                continue;
            }
            if (c == ')') {
                depth = Math.max(0, depth - 1);
                out.add(new SimpleToken(")", depth, true, false));
                i++;
                continue;
            }
            if (Character.isLetter(c) || c == '_' || Character.isDigit(c) || c == '$') {
                int start = i++;
                while (i < len && (Character.isLetterOrDigit(strippedSql.charAt(i))
                        || strippedSql.charAt(i) == '_' || strippedSql.charAt(i) == '$'
                        || strippedSql.charAt(i) == '#')) {
                    i++;
                }
                out.add(new SimpleToken(strippedSql.substring(start, i), depth, false, false));
                continue;
            }
            out.add(new SimpleToken(String.valueOf(c), depth, true, false));
            i++;
        }
        return out;
    }
}
