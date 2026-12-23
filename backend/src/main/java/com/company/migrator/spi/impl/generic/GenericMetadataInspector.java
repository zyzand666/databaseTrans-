package com.company.migrator.spi.impl.generic;

import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.SequenceMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class GenericMetadataInspector implements MetadataInspector {
    protected final TypeMapper typeMapper;
    protected final SqlQuoter sqlQuoter;

    public GenericMetadataInspector(TypeMapper typeMapper, SqlQuoter sqlQuoter) {
        this.typeMapper = typeMapper;
        this.sqlQuoter = sqlQuoter;
    }

    @Override
    public List<String> listSchemas(Connection conn) throws SQLException {
        List<String> schemas = new ArrayList<String>();
        DatabaseMetaData md = conn.getMetaData();
        try (ResultSet rs = md.getSchemas()) {
            while (rs.next()) {
                String s = rs.getString("TABLE_SCHEM");
                if (s != null && !s.equalsIgnoreCase("INFORMATION_SCHEMA")) {
                    schemas.add(s);
                }
            }
        }
        if (schemas.isEmpty()) {
            try (ResultSet rs = md.getCatalogs()) {
                while (rs.next()) {
                    schemas.add(rs.getString(1));
                }
            }
        }
        return schemas;
    }

    @Override
    public List<TableSummary> listTables(Connection conn, String schema) throws SQLException {
        List<TableSummary> list = new ArrayList<TableSummary>();
        DatabaseMetaData md = conn.getMetaData();
        boolean mysql = isMysqlLike(md);
        String trimmed = (schema == null || schema.trim().isEmpty()) ? null : schema.trim();
        String catalog = mysql ? (trimmed != null ? trimmed : safeGetCatalog(conn)) : null;
        String sPattern = mysql ? null : trimmed;
        try (ResultSet rs = md.getTables(catalog, sPattern, "%", new String[]{"TABLE", "VIEW"})) {
            while (rs.next()) {
                String tSchema = rs.getString("TABLE_SCHEM");
                if ((tSchema == null || tSchema.trim().isEmpty()) && mysql) {
                    tSchema = rs.getString("TABLE_CAT");
                }
                String tName = rs.getString("TABLE_NAME");
                String tType = rs.getString("TABLE_TYPE");
                String remarks = trimComment(rs.getString("REMARKS"));
                list.add(new TableSummary(tSchema, tName, tType, remarks, null));
            }
        }
        return list;
    }

    @Override
    public TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException {
        DatabaseMetaData md = conn.getMetaData();
        boolean mysql = isMysqlLike(md);
        String trimmed = (schema == null || schema.trim().isEmpty()) ? null : schema.trim();
        String catalog = mysql ? (trimmed != null ? trimmed : safeGetCatalog(conn)) : null;
        String sPattern = mysql ? null : trimmed;
        TableMeta meta = new TableMeta();
        meta.setSchema(trimmed != null ? trimmed : catalog);
        meta.setTableName(table);

        try (ResultSet rs = md.getTables(catalog, sPattern, table, new String[]{"TABLE", "VIEW"})) {
            if (rs.next()) {
                meta.setComment(trimComment(rs.getString("REMARKS")));
            }
        } catch (SQLException ignored) {
        }

        Set<String> pkSet = new HashSet<String>();
        List<int[]> pkSeqIdx = new ArrayList<int[]>();
        List<String> pkRawCols = new ArrayList<String>();
        try (ResultSet rs = md.getPrimaryKeys(catalog, sPattern, table)) {
            while (rs.next()) {
                String pkCol = rs.getString("COLUMN_NAME");
                if (pkCol != null) {
                    short keySeq = 0;
                    try {
                        keySeq = rs.getShort("KEY_SEQ");
                    } catch (SQLException ignored) {
                    }
                    pkSet.add(pkCol.toLowerCase());
                    pkSeqIdx.add(new int[]{keySeq, pkRawCols.size()});
                    pkRawCols.add(pkCol);
                }
            }
        }
        pkSeqIdx.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        for (int[] entry : pkSeqIdx) {
            meta.getPrimaryKeys().add(pkRawCols.get(entry[1]));
        }

        try (ResultSet rs = md.getColumns(catalog, sPattern, table, "%")) {
            while (rs.next()) {
                ColumnMeta col = new ColumnMeta();
                String name = rs.getString("COLUMN_NAME");
                col.setName(name);
                col.setNativeType(rs.getString("TYPE_NAME"));
                col.setJdbcType(rs.getInt("DATA_TYPE"));
                int size = rs.getInt("COLUMN_SIZE");
                col.setLength(size);
                col.setCharLength(size);
                col.setPrecision(size);
                int rawScale = rs.getInt("DECIMAL_DIGITS");
                col.setScale(rawScale == -127 ? 0 : rawScale);
                col.setNullable(rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls);
                col.setPrimaryKey(pkSet.contains(name.toLowerCase()));
                col.setDefaultValue(rs.getString("COLUMN_DEF"));
                col.setComment(trimComment(rs.getString("REMARKS")));
                try {
                    String autoInc = rs.getString("IS_AUTOINCREMENT");
                    col.setAutoIncrement("YES".equalsIgnoreCase(autoInc));
                } catch (SQLException ignored) {
                }
                col.setCanonicalType(typeMapper.toCanonical(col));
                meta.getColumns().add(col);
            }
        }
        return meta;
    }

    protected static boolean isMysqlLike(DatabaseMetaData md) {
        if (md == null) {
            return false;
        }
        try {
            String product = md.getDatabaseProductName();
            if (product != null) {
                String p = product.toLowerCase();
                if (p.contains("mysql") || p.contains("mariadb")) {
                    return true;
                }
            }
        } catch (SQLException ignored) {
        }
        try {
            String driver = md.getDriverName();
            if (driver != null) {
                String d = driver.toLowerCase();
                if (d.contains("mysql") || d.contains("mariadb")) {
                    return true;
                }
            }
        } catch (SQLException ignored) {
        }
        try {
            String url = md.getURL();
            if (url != null) {
                String u = url.toLowerCase();
                if (u.startsWith("jdbc:mysql:") || u.startsWith("jdbc:mariadb:")) {
                    return true;
                }
            }
        } catch (SQLException ignored) {
        }
        return false;
    }

    private static String safeGetCatalog(Connection conn) {
        if (conn == null) {
            return null;
        }
        try {
            String cat = conn.getCatalog();
            return (cat == null || cat.trim().isEmpty()) ? null : cat.trim();
        } catch (SQLException ignored) {
            return null;
        }
    }

    @Override
    public SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException {
        if (pkCol == null || pkCol.trim().isEmpty()) {
            return null;
        }
        Long maxVal = 0L;
        String sql = "SELECT MAX(" + sqlQuoter.quoteIdentifier(pkCol) + ") FROM " + sqlQuoter.qualifyTable(schema, table);
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                Object obj = rs.getObject(1);
                if (obj instanceof Number) {
                    maxVal = ((Number) obj).longValue();
                }
            }
        } catch (SQLException ignored) {
            return null;
        }
        return new SequenceMeta(null, maxVal, maxVal);
    }

    protected static String trimComment(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }
}
