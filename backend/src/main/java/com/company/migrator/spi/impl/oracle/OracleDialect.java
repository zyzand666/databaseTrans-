package com.company.migrator.spi.impl.oracle;

import com.company.migrator.spi.BulkWriter;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.LifecycleHook;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SplitStrategy;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.impl.generic.GenericJdbcBulkWriter;
import com.company.migrator.spi.impl.generic.GenericLifecycleHook;
import com.company.migrator.spi.impl.generic.GenericMetadataInspector;
import com.company.migrator.spi.impl.generic.GenericSplitStrategy;
import com.company.migrator.spi.impl.generic.GenericSqlQuoter;
import com.company.migrator.spi.impl.generic.GenericTypeMapper;
import com.company.migrator.spi.model.BoundSql;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.DialectDescriptor;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.SourceSplitRequest;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class OracleDialect implements DbDialect {
    private static final Logger log = LoggerFactory.getLogger(OracleDialect.class);

    private static final Set<String> SYSTEM_SCHEMAS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "ANONYMOUS", "APPQOSSYS", "AUDSYS", "CTXSYS", "DBSFWUSER", "DBSNMP", "DIP",
            "DVF", "DVSYS", "EXFSYS", "GGSYS", "GSMADMIN_INTERNAL", "GSMCATUSER", "GSMROOTUSER",
            "GSMUSER", "INFORMATION_SCHEMA", "LBACSYS", "MDDATA", "MDSYS", "MGMT_VIEW",
            "OJVMSYS", "OLAPSYS", "ORACLE_OCM", "ORDDATA", "ORDPLUGINS", "ORDSYS", "OUTLN",
            "OWBSYS", "OWBSYS_AUDIT", "PDBADMIN", "REMOTE_SCHEDULER_AGENT", "SI_INFORMTN_SCHEMA",
            "SYS", "SYS$UMF", "SYSBACKUP", "SYSDG", "SYSKM", "SYSMAN", "SYSRAC", "SYSTEM",
            "WMSYS", "XDB", "XS$NULL"
    )));

    private final SqlQuoter quoter = new OracleSqlQuoter();
    private final TypeMapper typeMapper = new OracleTypeMapper();
    private final MetadataInspector inspector = new OracleMetadataInspector(typeMapper, quoter);
    private final SplitStrategy splitStrategy = new OracleSplitStrategy(quoter);
    private final BulkWriter bulkWriter = new GenericJdbcBulkWriter(quoter);
    private final LifecycleHook lifecycleHook = new GenericLifecycleHook();

    @Override
    public String dbType() {
        return "ORACLE";
    }

    @Override
    public DialectDescriptor descriptor() {
        return new DialectDescriptor(
                "ORACLE",
                "Oracle (10g / 11g / 12c / 19c)",
                1521,
                "oracle.jdbc.OracleDriver",
                "jdbc:oracle:thin:@//{host}:{port}/{database}",
                true);
    }

    @Override public MetadataInspector metadataInspector() { return inspector; }
    @Override public TypeMapper typeMapper() { return typeMapper; }
    @Override public SqlQuoter sqlQuoter() { return quoter; }
    @Override public SplitStrategy splitStrategy() { return splitStrategy; }
    @Override public BulkWriter bulkWriter() { return bulkWriter; }
    @Override public LifecycleHook lifecycleHook() { return lifecycleHook; }

    private static class OracleSqlQuoter extends GenericSqlQuoter {
        OracleSqlQuoter() {
            super("\"", "SELECT 1 FROM DUAL");
        }

        @Override
        public String qualifyTable(String schema, String table) {
            if (schema == null || schema.trim().isEmpty()) {
                return quoteIdentifier(table);
            }
            String s = schema.trim();
            // Oracle schema/owner names are uppercase unless explicitly double-quoted;
            // normalize unquoted lowercase/mixed-case schemas to avoid ORA-00942.
            if (!(s.startsWith("\"") && s.endsWith("\""))) {
                s = s.toUpperCase();
            }
            return quoteIdentifier(s) + "." + quoteIdentifier(table);
        }

        @Override
        public String wrapLimit(String baseSql, int limit) {
            return "SELECT * FROM (" + baseSql + "\n) WHERE ROWNUM <= " + Math.max(1, limit);
        }
    }

    private static class OracleTypeMapper extends GenericTypeMapper {
        @Override
        public CanonicalType toCanonical(ColumnMeta col) {
            if (col != null && col.getNativeType() != null) {
                String nt = col.getNativeType().trim().toUpperCase();
                if (nt.startsWith("TIMESTAMPTZ") || (nt.startsWith("TIMESTAMP") && nt.contains("TIME ZONE"))) {
                    return CanonicalType.TIMESTAMPTZ;
                }
                if ("DATE".equals(nt) || nt.startsWith("TIMESTAMP")) {
                    // Oracle DATE stores date + time to seconds; never drop time component
                    return CanonicalType.TIMESTAMP;
                }
                if ("BINARY_FLOAT".equals(nt)) {
                    return CanonicalType.FLOAT;
                }
                if ("BINARY_DOUBLE".equals(nt)) {
                    return CanonicalType.DOUBLE;
                }
                if ("FLOAT".equals(nt) || nt.startsWith("FLOAT(")) {
                    // Oracle FLOAT defaults to FLOAT(126) (~38 decimal digits); only precision <= 24 fits in 32-bit float
                    if (col.getPrecision() > 0 && col.getPrecision() <= 24) {
                        return CanonicalType.FLOAT;
                    }
                    return CanonicalType.DOUBLE;
                }
                if (nt.startsWith("NUMBER")) {
                    if (col.getScale() == 0 && col.getPrecision() > 0 && col.getPrecision() <= 9) {
                        return CanonicalType.INT;
                    }
                    if (col.getScale() == 0 && col.getPrecision() > 9 && col.getPrecision() <= 18) {
                        return CanonicalType.BIGINT;
                    }
                    return CanonicalType.DECIMAL;
                }
            }
            return super.toCanonical(col);
        }

        @Override
        public Object readValue(ResultSet rs, int colIndex, ColumnMeta meta) throws SQLException {
            if (meta != null && meta.getNativeType() != null) {
                String nt = meta.getNativeType().toUpperCase();
                if ("DATE".equals(nt) || nt.startsWith("TIMESTAMP")) {
                    return rs.getTimestamp(colIndex);
                }
                if (nt.startsWith("NUMBER")) {
                    if (meta.getScale() == 0 && meta.getPrecision() > 0 && meta.getPrecision() <= 9) {
                        int iv = rs.getInt(colIndex);
                        return rs.wasNull() ? null : Integer.valueOf(iv);
                    }
                    if (meta.getScale() == 0 && meta.getPrecision() > 9 && meta.getPrecision() <= 18) {
                        long lv = rs.getLong(colIndex);
                        return rs.wasNull() ? null : Long.valueOf(lv);
                    }
                    return rs.getBigDecimal(colIndex);
                }
            }
            Object raw = super.readValue(rs, colIndex, meta);
            if (raw != null) {
                String cls = raw.getClass().getName();
                if (cls.startsWith("oracle.sql.TIMESTAMP") || cls.startsWith("oracle.sql.DATE")) {
                    return rs.getTimestamp(colIndex);
                }
            }
            return raw;
        }

        @Override
        protected boolean usesByteLength(ColumnMeta targetCol) {
            if (targetCol == null) {
                return false;
            }
            String nt = targetCol.getNativeType() != null ? targetCol.getNativeType().toUpperCase() : "";
            if (!nt.contains("CHAR") || nt.contains("CLOB") || nt.startsWith("NCHAR") || nt.startsWith("NVARCHAR")) {
                return false;
            }
            String charUsed = targetCol.getCharUsed();
            if ("C".equalsIgnoreCase(charUsed)) {
                return false;
            }
            if ("B".equalsIgnoreCase(charUsed)) {
                return true;
            }
            return targetCol.getCharLength() <= 0 || targetCol.getCharLength() == targetCol.getLength();
        }
    }

    private static class OracleMetadataInspector extends GenericMetadataInspector {
        OracleMetadataInspector(TypeMapper typeMapper, SqlQuoter quoter) {
            super(typeMapper, quoter);
        }

        private static boolean isSystemSchema(String schema) {
            if (schema == null) {
                return true;
            }
            String s = schema.trim().toUpperCase();
            if (SYSTEM_SCHEMAS.contains(s)) {
                return true;
            }
            return s.startsWith("APEX_")
                    || s.startsWith("FLOWS_")
                    || s.startsWith("SPATIAL_")
                    || s.startsWith("WWV_");
        }

        @Override
        public List<String> listSchemas(Connection conn) throws SQLException {
            List<String> all = super.listSchemas(conn);
            List<String> filtered = new ArrayList<String>();
            for (String s : all) {
                if (!isSystemSchema(s)) {
                    filtered.add(s);
                }
            }
            return filtered.isEmpty() ? all : filtered;
        }

        @Override
        public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
            String owner = resolveOracleOwner(conn, schema);
            // Combine ALL_TABLES.NUM_ROWS with ALL_TAB_MODIFICATIONS (inserts - deletes / truncated)
            // so newly inserted/deleted/truncated tables show fresher estimates without full-table COUNT(*).
            String liveSql = "SELECT t.owner, t.table_name, c.comments, "
                    + "CASE "
                    + "  WHEN m.truncated = 'YES' THEN GREATEST(0, NVL(m.inserts, 0) - NVL(m.deletes, 0)) "
                    + "  WHEN t.num_rows IS NOT NULL OR m.table_name IS NOT NULL "
                    + "       THEN GREATEST(0, NVL(t.num_rows, 0) + NVL(m.inserts, 0) - NVL(m.deletes, 0)) "
                    + "  ELSE NULL "
                    + "END "
                    + "FROM all_tables t "
                    + "LEFT JOIN all_tab_comments c ON t.owner = c.owner AND t.table_name = c.table_name "
                    + "LEFT JOIN all_tab_modifications m "
                    + "  ON t.owner = m.table_owner AND t.table_name = m.table_name "
                    + " AND m.partition_name IS NULL AND m.subpartition_name IS NULL "
                    + "WHERE t.owner = ? ORDER BY t.table_name";
            try {
                return queryOracleTables(conn, liveSql, owner);
            } catch (SQLException liveEx) {
                log.debug("Oracle ALL_TAB_MODIFICATIONS listTables fallback to num_rows: {}", liveEx.getMessage());
            }
            String statsSql = "SELECT t.owner, t.table_name, c.comments, t.num_rows "
                    + "FROM all_tables t "
                    + "LEFT JOIN all_tab_comments c ON t.owner = c.owner AND t.table_name = c.table_name "
                    + "WHERE t.owner = ? ORDER BY t.table_name";
            try {
                return queryOracleTables(conn, statsSql, owner);
            } catch (SQLException e) {
                log.warn("Fallback to generic listTables for Oracle: {}", e.getMessage());
                return super.listTables(conn, owner);
            }
        }

        private List<TableSummary> queryOracleTables(Connection conn, String sql, String owner) throws SQLException {
            List<TableSummary> list = new ArrayList<TableSummary>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, owner);
                ps.setFetchSize(2000);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Long rows = rs.getObject(4) != null ? Long.valueOf(Math.max(0L, rs.getLong(4))) : null;
                        list.add(new TableSummary(rs.getString(1), rs.getString(2), "TABLE",
                                trimComment(rs.getString(3)), rows));
                    }
                }
            }
            return list;
        }

        @Override
        public TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException {
            String owner = resolveOracleOwner(conn, schema);
            String tbl = table.trim();
            TableMeta meta = super.inspectTable(conn, owner, tbl);

            // Load Oracle table comment from ALL_TAB_COMMENTS
            String tabCommentSql = "SELECT comments FROM all_tab_comments WHERE owner = ? AND table_name = ?";
            try (PreparedStatement ps = conn.prepareStatement(tabCommentSql)) {
                ps.setString(1, owner);
                ps.setString(2, tbl);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String tc = trimComment(rs.getString(1));
                        if (tc != null) {
                            meta.setComment(tc);
                        }
                    }
                }
            } catch (SQLException ignored) {
            }

            Map<String, ColumnMeta> byName = new HashMap<String, ColumnMeta>();
            for (ColumnMeta c : meta.getColumns()) {
                byName.put(c.getName().toUpperCase(), c);
            }

            // Enrich CHAR_USED (BYTE vs CHAR), CHAR_LENGTH, and column comments from ALL_TAB_COLUMNS + ALL_COL_COMMENTS
            String sql = "SELECT t.column_name, t.data_type, t.data_length, t.char_length, t.char_used, "
                    + "t.data_precision, t.data_scale, c.comments "
                    + "FROM all_tab_columns t "
                    + "LEFT JOIN all_col_comments c ON t.owner = c.owner AND t.table_name = c.table_name AND t.column_name = c.column_name "
                    + "WHERE t.owner = ? AND t.table_name = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, owner);
                ps.setString(2, tbl);
                ps.setFetchSize(500);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ColumnMeta c = byName.get(rs.getString(1).toUpperCase());
                        if (c != null) {
                            c.setNativeType(rs.getString(2));
                            c.setLength(rs.getInt(3));
                            c.setCharLength(rs.getInt(4));
                            c.setCharUsed(rs.getString(5));
                            // Explicitly clear JDBC precision / -127 scale sentinels when ALL_TAB_COLUMNS reports NULL
                            c.setPrecision(rs.getObject(6) != null ? rs.getInt(6) : 0);
                            c.setScale(rs.getObject(7) != null ? rs.getInt(7) : 0);
                            String cc = trimComment(rs.getString(8));
                            if (cc != null) {
                                c.setComment(cc);
                            }
                            c.setCanonicalType(typeMapper.toCanonical(c));
                        }
                    }
                }
            } catch (SQLException ignored) {
            }
            return meta;
        }

        private static String resolveOracleOwner(Connection conn, String schema) {
            if (schema != null && !schema.trim().isEmpty()) {
                return schema.trim().toUpperCase();
            }
            try {
                String cs = conn.getSchema();
                if (cs != null && !cs.trim().isEmpty()) {
                    return cs.trim().toUpperCase();
                }
            } catch (Throwable ignored) {
                // Older Oracle 11g JDBC drivers (ojdbc6) may throw AbstractMethodError / SQLFeatureNotSupportedException
            }
            try {
                String user = conn.getMetaData() != null ? conn.getMetaData().getUserName() : null;
                if (user != null && !user.trim().isEmpty()) {
                    return user.trim().toUpperCase();
                }
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    private static class OracleSplitStrategy extends GenericSplitStrategy {
        OracleSplitStrategy(SqlQuoter quoter) {
            super(quoter);
        }

        @Override
        public List<ShardSpec> planShards(Connection conn, SourceSplitRequest request) throws SQLException {
            int desired = Math.max(1, request.getShardCount());
            if (desired <= 1 || "SINGLE_STREAM".equalsIgnoreCase(request.getPreferredStrategy())) {
                return singleShard();
            }
            if (!"PK_RANGE".equalsIgnoreCase(request.getPreferredStrategy())) {
                List<ShardSpec> rowidShards = tryPlanByRowIdExtents(conn, request, desired);
                if (rowidShards != null && !rowidShards.isEmpty()) {
                    return rowidShards;
                }
            }
            return super.planShards(conn, request);
        }

        /**
         * High-performance ROWID extent chunking supporting BOTH regular and partitioned/subpartitioned Oracle tables.
         * Uses DBA_EXTENTS joined with ALL_OBJECTS (handles TABLE, TABLE PARTITION, TABLE SUBPARTITION),
         * and only falls back to USER_EXTENTS when target owner equals the current Oracle session user.
         */
        private List<ShardSpec> tryPlanByRowIdExtents(Connection conn, SourceSplitRequest req, int shardCount) {
            String owner = (req.getSchema() != null && !req.getSchema().trim().isEmpty())
                    ? req.getSchema().trim().toUpperCase() : null;
            String table = (req.getTable() != null && !req.getTable().trim().isEmpty())
                    ? req.getTable().trim().toUpperCase() : null;
            if (table == null) {
                return null;
            }
            // 1. Prefer DBA_EXTENTS joined with ALL_OBJECTS (works across schemas AND for partitioned tables)
            String dbaSql = buildJoinedExtentSplitSql("dba_extents", true);
            List<ShardSpec> shards = queryJoinedExtentShards(conn, dbaSql, shardCount, owner, table, req.getAlias(), true);
            if (shards != null && !shards.isEmpty()) {
                return shards;
            }

            // 2. Fallback to USER_EXTENTS ONLY when owner matches current Oracle session USER (avoids cross-schema collision)
            if (isCurrentOracleUser(conn, owner)) {
                String userSql = buildJoinedExtentSplitSql("user_extents", false);
                shards = queryJoinedExtentShards(conn, userSql, shardCount, owner, table, req.getAlias(), false);
                if (shards != null && !shards.isEmpty()) {
                    return shards;
                }
            }
            return null;
        }

        private boolean isCurrentOracleUser(Connection conn, String owner) {
            if (owner == null || owner.isEmpty()) {
                return true;
            }
            try (java.sql.Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT USER FROM DUAL")) {
                if (rs.next()) {
                    return owner.equalsIgnoreCase(rs.getString(1));
                }
            } catch (SQLException ignored) {
            }
            return false;
        }

        private String buildJoinedExtentSplitSql(String extentView, boolean includeOwnerFilter) {
            String ownerJoin = includeOwnerFilter ? "AND e.owner = o.owner " : "";
            String ownerWhere = includeOwnerFilter ? "e.owner = ? AND " : "";
            return "SELECT data_object_id, grp, "
                    + "DBMS_ROWID.ROWID_CREATE(1, data_object_id, lo_fno, lo_block, 0) AS start_rowid, "
                    + "DBMS_ROWID.ROWID_CREATE(1, data_object_id, hi_fno, hi_block, 32767) AS end_rowid "
                    + "FROM ( "
                    + "  SELECT data_object_id, grp, "
                    + "    FIRST_VALUE(relative_fno) OVER (PARTITION BY data_object_id, grp ORDER BY relative_fno, block_id) AS lo_fno, "
                    + "    FIRST_VALUE(block_id) OVER (PARTITION BY data_object_id, grp ORDER BY relative_fno, block_id) AS lo_block, "
                    + "    LAST_VALUE(relative_fno) OVER (PARTITION BY data_object_id, grp ORDER BY relative_fno, block_id "
                    + "      ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS hi_fno, "
                    + "    LAST_VALUE(block_id + blocks - 1) OVER (PARTITION BY data_object_id, grp ORDER BY relative_fno, block_id "
                    + "      ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS hi_block "
                    + "  FROM ( "
                    + "    SELECT o.data_object_id, e.relative_fno, e.block_id, e.blocks, "
                    + "      LEAST(TRUNC((SUM(e.blocks) OVER (ORDER BY o.data_object_id, e.relative_fno, e.block_id) - 0.01) "
                    + "        / (SUM(e.blocks) OVER () / ?)), ? - 1) AS grp "
                    + "    FROM " + extentView + " e "
                    + "    JOIN all_objects o ON o.object_name = e.segment_name " + ownerJoin
                    + "      AND NVL(o.subobject_name, '-') = NVL(e.partition_name, '-') "
                    + "      AND o.object_type IN ('TABLE', 'TABLE PARTITION', 'TABLE SUBPARTITION') "
                    + "      AND o.data_object_id IS NOT NULL "
                    + "    WHERE " + ownerWhere + "e.segment_name = ? AND e.segment_type LIKE 'TABLE%' "
                    + (includeOwnerFilter ? "" : "AND o.owner = USER ")
                    + "  ) "
                    + ") GROUP BY data_object_id, grp, lo_fno, lo_block, hi_fno, hi_block "
                    + "ORDER BY grp, data_object_id";
        }

        private List<ShardSpec> queryJoinedExtentShards(Connection conn, String extentSql, int shardCount,
                                                        String owner, String table, String alias, boolean includeOwnerFilter) {
            List<ShardSpec> shards = new ArrayList<ShardSpec>();
            try (PreparedStatement ps = conn.prepareStatement(extentSql)) {
                int p = 1;
                ps.setInt(p++, shardCount);
                ps.setInt(p++, shardCount);
                if (includeOwnerFilter) {
                    ps.setString(p++, owner);
                }
                ps.setString(p, table);
                try (ResultSet rs = ps.executeQuery()) {
                    int idx = 0;
                    while (rs.next()) {
                        ShardSpec s = new ShardSpec();
                        s.setShardIndex(idx++);
                        s.setStrategy("ORACLE_ROWID");
                        s.setSplitTableAlias(alias);
                        s.setLowerBound(rs.getString("start_rowid"));
                        s.setUpperBound(rs.getString("end_rowid"));
                        s.setIncludeUpper(true);
                        shards.add(s);
                    }
                }
            } catch (SQLException e) {
                log.debug("Oracle extent ROWID split via {} unavailable: {}",
                        includeOwnerFilter ? "DBA_EXTENTS" : "USER_EXTENTS", e.getMessage());
                return null;
            }
            return shards;
        }

        @Override
        public BoundSql buildShardSql(String baseSelectSql, ShardSpec shard, SqlQuoter quoter) {
            if (shard != null && "ORACLE_ROWID".equalsIgnoreCase(shard.getStrategy())) {
                String rowIdExpr = "ROWID";
                if (shard.getSplitTableAlias() != null && !shard.getSplitTableAlias().trim().isEmpty()) {
                    rowIdExpr = shard.getSplitTableAlias().trim() + ".ROWID";
                }
                String predicate = rowIdExpr + " BETWEEN CHARTOROWID(?) AND CHARTOROWID(?)";
                String finalSql = appendWhere(baseSelectSql, predicate);
                List<Object> params = new ArrayList<Object>();
                params.add(shard.getLowerBound());
                params.add(shard.getUpperBound());
                return new BoundSql(finalSql, params);
            }
            return super.buildShardSql(baseSelectSql, shard, quoter);
        }
    }
}
