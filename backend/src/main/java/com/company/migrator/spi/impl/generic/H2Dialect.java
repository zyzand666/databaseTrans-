package com.company.migrator.spi.impl.generic;

import com.company.migrator.spi.BulkWriter;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.LifecycleHook;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SplitStrategy;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TableWriteSession;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.DialectDescriptor;
import com.company.migrator.spi.model.TableSummary;
import com.company.migrator.spi.model.TargetWriteSpec;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Built-in H2 dialect (for local demo / integration testing without external DB servers).
 */
@Component
public class H2Dialect implements DbDialect {
    private final SqlQuoter quoter = new GenericSqlQuoter("\"", "SELECT 1") {
        @Override
        public String wrapLimit(String baseSql, int limit) {
            return "SELECT * FROM (" + baseSql + "\n) _mig_sub FETCH FIRST " + Math.max(1, limit) + " ROWS ONLY";
        }
    };
    private final TypeMapper typeMapper = new GenericTypeMapper();
    private final MetadataInspector inspector = new H2MetadataInspector(typeMapper, quoter);
    private final SplitStrategy splitStrategy = new GenericSplitStrategy(quoter);
    private final BulkWriter bulkWriter = new H2BulkWriter(quoter);
    private final LifecycleHook lifecycleHook = new GenericLifecycleHook();

    private static class H2MetadataInspector extends GenericMetadataInspector {
        H2MetadataInspector(TypeMapper typeMapper, SqlQuoter quoter) {
            super(typeMapper, quoter);
        }

        @Override
        public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
            List<TableSummary> list = super.listTables(conn, schema);
            if (!list.isEmpty() || schema == null || schema.trim().isEmpty()) {
                return list;
            }
            String trimmed = schema.trim();
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (!lower.equals(trimmed)) {
                list = super.listTables(conn, lower);
                if (!list.isEmpty()) {
                    return list;
                }
            }
            String upper = trimmed.toUpperCase(Locale.ROOT);
            if (!upper.equals(trimmed) && !upper.equals(lower)) {
                list = super.listTables(conn, upper);
            }
            return list;
        }
    }

    private static class H2BulkWriter extends GenericJdbcBulkWriter {
        H2BulkWriter(SqlQuoter sqlQuoter) {
            super(sqlQuoter);
        }

        @Override
        public TableWriteSession openSession(Connection conn, TargetWriteSpec spec) throws SQLException {
            if ("UPSERT".equalsIgnoreCase(spec.getWriteMode())) {
                List<ColumnMeta> cols = spec.getTargetColumns();
                Map<String, String> exactByLower = new HashMap<String, String>();
                for (ColumnMeta c : cols) {
                    exactByLower.put(c.getName().toLowerCase(), c.getName());
                }
                List<String> pks = new ArrayList<String>();
                if (spec.getPkColumns() != null) {
                    for (String pk : spec.getPkColumns()) {
                        if (pk != null && exactByLower.containsKey(pk.toLowerCase())) {
                            String exact = exactByLower.get(pk.toLowerCase());
                            if (!pks.contains(exact)) pks.add(exact);
                        }
                    }
                }
                if (pks.isEmpty()) {
                    for (ColumnMeta c : cols) {
                        if (c.isPrimaryKey()) pks.add(c.getName());
                    }
                }
                if (!pks.isEmpty()) {
                    StringBuilder colList = new StringBuilder();
                    StringBuilder phList = new StringBuilder();
                    for (int i = 0; i < cols.size(); i++) {
                        if (i > 0) { colList.append(", "); phList.append(", "); }
                        colList.append(sqlQuoter.quoteIdentifier(cols.get(i).getName()));
                        phList.append("?");
                    }
                    StringBuilder pkList = new StringBuilder();
                    for (int i = 0; i < pks.size(); i++) {
                        if (i > 0) pkList.append(", ");
                        pkList.append(sqlQuoter.quoteIdentifier(pks.get(i)));
                    }
                    String mergeSql = "MERGE INTO " + sqlQuoter.qualifyTable(spec.getSchema(), spec.getTable())
                            + " (" + colList + ") KEY (" + pkList + ") VALUES (" + phList + ")";
                    return new JdbcBatchSession(conn, spec, sqlQuoter, mergeSql);
                }
            }
            return super.openSession(conn, spec);
        }
    }

    @Override
    public String dbType() {
        return "H2";
    }

    @Override
    public DialectDescriptor descriptor() {
        return new DialectDescriptor(
                "H2",
                "H2 嵌入式测试库（本地演练）",
                0,
                "org.h2.Driver",
                "jdbc:h2:file:./data/{database};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
                true);
    }

    @Override public MetadataInspector metadataInspector() { return inspector; }
    @Override public TypeMapper typeMapper() { return typeMapper; }
    @Override public SqlQuoter sqlQuoter() { return quoter; }
    @Override public SplitStrategy splitStrategy() { return splitStrategy; }
    @Override public BulkWriter bulkWriter() { return bulkWriter; }
    @Override public LifecycleHook lifecycleHook() { return lifecycleHook; }
}
