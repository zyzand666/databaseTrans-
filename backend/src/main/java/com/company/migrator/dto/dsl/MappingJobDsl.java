package com.company.migrator.dto.dsl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.Data;

@Data
public class MappingJobDsl {
    private String jobCode;
    private String jobName;
    private List<String> dependsOn = new ArrayList<String>();
    private SourceSpec source = new SourceSpec();
    private List<ContextVarSpec> contextVars = new ArrayList<ContextVarSpec>();
    private IdMappingOutputSpec idMappingOutput;
    private List<TargetTableSpec> targets = new ArrayList<TargetTableSpec>();
    private RuntimePolicySpec runtimePolicy = new RuntimePolicySpec();

    /**
     * Returns true when a field mapping row specifies a non-blank target column.
     * Rows with blank/null targetCol are treated as pending-evaluation placeholder rows
     * that can be saved/annotated in the DSL but are automatically skipped during execution.
     */
    public static boolean hasTargetCol(FieldMappingSpec fm) {
        return fm != null && fm.getTargetCol() != null && !fm.getTargetCol().trim().isEmpty();
    }

    /**
     * Returns only the effective field mappings (with non-blank targetCol) for a target table,
     * preserving original declaration order so TransformEngine output arrays and writer column lists stay 1:1 aligned.
     */
    public static List<FieldMappingSpec> effectiveFieldMappings(TargetTableSpec ts) {
        if (ts == null || ts.getFieldMappings() == null || ts.getFieldMappings().isEmpty()) {
            return Collections.emptyList();
        }
        List<FieldMappingSpec> raw = ts.getFieldMappings();
        List<FieldMappingSpec> effective = new ArrayList<FieldMappingSpec>(raw.size());
        for (FieldMappingSpec fm : raw) {
            if (hasTargetCol(fm)) {
                effective.add(fm);
            }
        }
        return effective;
    }

    @Data
    public static class SourceSpec {
        private String mode = "SINGLE"; // SINGLE / JOIN / UNION / CUSTOM_SQL
        private TableRef baseTable;
        private List<JoinSpec> joins = new ArrayList<JoinSpec>();
        private List<UnionSourceSpec> unionSources = new ArrayList<UnionSourceSpec>();
        private List<UnionColumnSpec> unionColumns = new ArrayList<UnionColumnSpec>();
        private String customSql;
        private String whereClause;
        private SplitConfigSpec splitConfig = new SplitConfigSpec();
        private IncrementalSpec incremental;
    }

    @Data
    public static class IncrementalSpec {
        private boolean enabled;
        private String watermarkColumn;
        private String watermarkType = "TIMESTAMP"; // TIMESTAMP / NUMBER / STRING
        private String initialValue;
        /** Persisted inside jobRun dslSnapshotJson to preserve exact upper bound across RESUME. */
        private String lockedUpperBound;
    }

    @Data
    public static class TableRef {
        private String alias;
        private String schema;
        private String table;
        private List<String> pkColumns = new ArrayList<String>();
    }

    @Data
    public static class JoinSpec {
        private String type = "LEFT_JOIN"; // LEFT_JOIN / INNER_JOIN / RIGHT_JOIN
        private String alias;
        private String schema;
        private String table;
        private String on;
    }

    @Data
    public static class UnionSourceSpec {
        private String schema;
        private String table;
        private List<String> selectColumns = new ArrayList<String>();
        private String whereClause;
    }

    @Data
    public static class UnionColumnSpec {
        private String outputAlias;
        private String canonicalType; // STRING / NUMBER / DATE / BOOLEAN / BINARY
        private boolean autoCast;
        private List<UnionCellSpec> cells = new ArrayList<UnionCellSpec>();
    }

    @Data
    public static class UnionCellSpec {
        private String kind = "COLUMN"; // COLUMN / NULL / CONST
        private String value;
    }

    @Data
    public static class SplitConfigSpec {
        private String strategy = "AUTO"; // AUTO / ORACLE_ROWID / PK_RANGE / SINGLE_STREAM
        private String splitTableAlias;
        private String splitColumn;
        /** 0 means auto-decide based on source table row count (capped by maxAutoShards). */
        private int shardCount = 0;
    }

    @Data
    public static class ContextVarSpec {
        private String name;
        private String expr;
    }

    @Data
    public static class IdMappingOutputSpec {
        private boolean enabled;
        private String domain;
        private String oldKeyExpr;
        private String newKeyExpr;
    }

    @Data
    public static class TargetTableSpec {
        private String targetId;
        private String schema;
        private String table;
        private PkStrategySpec pkStrategy = new PkStrategySpec();
        private WriteStrategySpec writeStrategy = new WriteStrategySpec();
        private String routeCondition = "true";
        private RowExplodeSpec rowExplode;
        private List<FieldMappingSpec> fieldMappings = new ArrayList<FieldMappingSpec>();
        private List<PostSqlSpec> postSqls = new ArrayList<PostSqlSpec>();
    }

    public static String normalizePostSqlPhase(String phase) {
        if (phase != null && "PRE".equalsIgnoreCase(phase.trim())) {
            return "PRE";
        }
        return "POST";
    }

    @Data
    public static class PostSqlSpec {
        private String id;
        private String name;
        private String phase = "POST"; // PRE (迁前清洗) / POST (迁后清洗，默认向下兼容)
        private boolean enabled = true;
        private String sql;
        private String onError = "FAIL_JOB"; // FAIL_JOB / WARN_CONTINUE
        private boolean runWhenZeroRows = false;
        private int timeoutSec = 300;
    }

    @Data
    public static class PkStrategySpec {
        private String mode = "KEEP_SOURCE"; // KEEP_SOURCE / ALLOC_AUTO_INC / EXPR
        private String pkColumn;
        private String sequenceName;
        private boolean autoSyncSeq = true;
    }

    @Data
    public static class WriteStrategySpec {
        private String writeMode = "AUTO"; // AUTO / COPY / JDBC_BATCH / UPSERT / SKIP_DUPLICATE
        private String preCleanMode = "NONE"; // NONE / TRUNCATE
        private int batchSize = 5000;
    }

    @Data
    public static class RowExplodeSpec {
        private boolean enabled;
        private String mode = "COLUMNS"; // COLUMNS / SPLIT_STR
        private List<String> sourceCols = new ArrayList<String>();
        private String delimiter = ",";
        private String itemAlias = "item";
        private boolean skipEmpty = true;
    }

    @Data
    public static class FieldMappingSpec {
        private String targetCol;
        private String mode = "DIRECT"; // DIRECT / CONST / DICT / TRANSFORM / EXPR
        private String sourceCol;
        private String constVal;
        private String dictCode;
        private List<String> transforms = new ArrayList<String>();
        private String expr;
        private String defaultVal;
        private String onExceedLen = "ERROR"; // ERROR / TRUNCATE
        private String reviewStatus; // CONFIRMED / PENDING / AI_DRAFT (null treated as CONFIRMED)
        private String remark; // Field-level mapping remark (max 500 chars)
        private String remarkUpdatedAt; // ISO-8601 timestamp string
    }

    @Data
    public static class RuntimePolicySpec {
        private int maxDirtyRows = 10000;
        private double maxDirtyRatio = 0.05;
        private boolean stripNul = true;
        /** 0 means auto-match the planned shard count (bounded by engine concurrency caps). */
        private int parallelShards = 0;
        /** 0 means inherit global migrator.default-fetch-size. */
        private int fetchSize = 0;
    }
}
