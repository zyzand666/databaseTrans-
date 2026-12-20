package com.company.migrator.spi.impl.generic;

import com.company.migrator.spi.SplitStrategy;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.model.BoundSql;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.SourceSplitRequest;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class GenericSplitStrategy implements SplitStrategy {

    protected final SqlQuoter sqlQuoter;

    public GenericSplitStrategy(SqlQuoter sqlQuoter) {
        this.sqlQuoter = sqlQuoter;
    }

    @Override
    public List<ShardSpec> planShards(Connection conn, SourceSplitRequest request) throws SQLException {
        int desired = Math.max(1, request.getShardCount());
        if (desired <= 1 || "SINGLE_STREAM".equalsIgnoreCase(request.getPreferredStrategy())
                || request.getSplitColumn() == null || request.getSplitColumn().trim().isEmpty()) {
            return singleShard();
        }
        return planByNumericPkRange(conn, request, desired);
    }

    protected List<ShardSpec> planByNumericPkRange(Connection conn, SourceSplitRequest req, int shardCount) {
        String col = sqlQuoter.quoteIdentifier(req.getSplitColumn());
        String tbl = sqlQuoter.qualifyTable(req.getSchema(), req.getTable());
        String alias = (req.getAlias() != null && !req.getAlias().trim().isEmpty()) ? req.getAlias().trim() : null;
        String where = (req.getWhereClause() != null && !req.getWhereClause().trim().isEmpty())
                ? req.getWhereClause().trim() : null;
        String colExpr = alias != null ? (alias + "." + col) : col;
        String baseSql = "SELECT MIN(" + colExpr + "), MAX(" + colExpr + ") FROM " + tbl
                + (alias != null ? (" " + alias) : "");
        String filteredSql = where != null ? (baseSql + " WHERE " + where) : baseSql;
        try {
            Object[] bounds = queryMinMaxBounds(conn, filteredSql);
            if (bounds == null && where != null) {
                // Fallback if whereClause references a joined table alias absent in base table query
                bounds = queryMinMaxBounds(conn, baseSql);
            }
            if (bounds == null || !(bounds[0] instanceof Number) || !(bounds[1] instanceof Number)) {
                return singleShard();
            }
            BigInteger min = new BigDecimal(bounds[0].toString()).toBigInteger();
            BigInteger max = new BigDecimal(bounds[1].toString()).toBigInteger();
            if (max.compareTo(min) <= 0) {
                return singleShard();
            }
            BigInteger total = max.subtract(min).add(BigInteger.ONE);
            BigInteger desiredBi = BigInteger.valueOf(shardCount);
            int actualShards = total.compareTo(desiredBi) < 0 ? total.intValue() : shardCount;
            BigInteger step = total.divide(BigInteger.valueOf(actualShards));
            if (step.compareTo(BigInteger.ONE) < 0) {
                step = BigInteger.ONE;
            }
            List<ShardSpec> shards = new ArrayList<ShardSpec>(actualShards);
            BigInteger cur = min;
            for (int i = 0; i < actualShards; i++) {
                BigInteger end;
                if (i == actualShards - 1) {
                    end = max;
                } else {
                    end = cur.add(step).subtract(BigInteger.ONE);
                    if (end.compareTo(max) > 0) {
                        end = max;
                    }
                }
                ShardSpec s = new ShardSpec();
                s.setShardIndex(i);
                s.setStrategy("PK_RANGE");
                s.setSplitTableAlias(req.getAlias());
                s.setSplitColumn(req.getSplitColumn());
                s.setLowerBound(cur.toString());
                s.setUpperBound(end.toString());
                s.setIncludeUpper(true);
                shards.add(s);
                if (end.compareTo(max) >= 0) {
                    break;
                }
                cur = end.add(BigInteger.ONE);
            }
            return shards.isEmpty() ? singleShard() : shards;
        } catch (Exception e) {
            return singleShard();
        }
    }

    private Object[] queryMinMaxBounds(Connection conn, String sql) {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (!rs.next()) {
                return null;
            }
            Object minObj = rs.getObject(1);
            Object maxObj = rs.getObject(2);
            if (minObj == null || maxObj == null) {
                return null;
            }
            return new Object[]{minObj, maxObj};
        } catch (Exception ignored) {
            return null;
        }
    }

    protected List<ShardSpec> singleShard() {
        ShardSpec s = new ShardSpec();
        s.setShardIndex(0);
        s.setStrategy("SINGLE_STREAM");
        return Collections.singletonList(s);
    }

    @Override
    public BoundSql buildShardSql(String baseSelectSql, ShardSpec shard, SqlQuoter quoter) {
        if (shard == null || "SINGLE_STREAM".equalsIgnoreCase(shard.getStrategy())) {
            return new BoundSql(baseSelectSql, Collections.<Object>emptyList());
        }
        if ("PK_RANGE".equalsIgnoreCase(shard.getStrategy())) {
            String colExpr = quoter.quoteIdentifier(shard.getSplitColumn());
            if (shard.getSplitTableAlias() != null && !shard.getSplitTableAlias().trim().isEmpty()) {
                colExpr = shard.getSplitTableAlias().trim() + "." + colExpr;
            }
            String predicate = colExpr + " >= ? AND " + colExpr + (shard.isIncludeUpper() ? " <= ?" : " < ?");
            String finalSql = appendWhere(baseSelectSql, predicate);
            List<Object> params = new ArrayList<Object>();
            params.add(parseNumericBound(shard.getLowerBound()));
            params.add(parseNumericBound(shard.getUpperBound()));
            return new BoundSql(finalSql, params);
        }
        return new BoundSql(baseSelectSql, Collections.<Object>emptyList());
    }

    private static Object parseNumericBound(String bound) {
        try {
            return Long.valueOf(bound);
        } catch (NumberFormatException ex) {
            return new BigDecimal(bound);
        }
    }

    protected String appendWhere(String baseSql, String predicate) {
        if (baseSql == null) {
            return " WHERE " + predicate;
        }
        int len = baseSql.length();
        int depth = 0;
        int topWhereStart = -1;
        int topWhereEnd = -1;
        int trailingClauseStart = -1;

        int i = 0;
        while (i < len) {
            char c = baseSql.charAt(i);
            // Skip single-quoted SQL string literal (with '' escape)
            if (c == '\'') {
                i++;
                while (i < len) {
                    if (baseSql.charAt(i) == '\'') {
                        if (i + 1 < len && baseSql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            // Skip double-quoted identifier (with "" escape)
            if (c == '"') {
                i++;
                while (i < len) {
                    if (baseSql.charAt(i) == '"') {
                        if (i + 1 < len && baseSql.charAt(i + 1) == '"') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            // Skip backtick identifier
            if (c == '`') {
                i++;
                while (i < len) {
                    if (baseSql.charAt(i) == '`') {
                        if (i + 1 < len && baseSql.charAt(i + 1) == '`') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            // Skip -- line comment
            if (c == '-' && i + 1 < len && baseSql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && baseSql.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            // Skip /* block comment */
            if (c == '/' && i + 1 < len && baseSql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < len && !(baseSql.charAt(i) == '*' && baseSql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = (i + 1 < len) ? i + 2 : len;
                continue;
            }
            if (c == '(') {
                depth++;
                i++;
                continue;
            }
            if (c == ')') {
                if (depth > 0) {
                    depth--;
                }
                i++;
                continue;
            }
            if (depth == 0 && isIdentStart(c)) {
                int tokStart = i;
                i++;
                while (i < len && isIdentPart(baseSql.charAt(i))) {
                    i++;
                }
                String word = baseSql.substring(tokStart, i).toUpperCase();
                if ("WHERE".equals(word)) {
                    topWhereStart = tokStart;
                    topWhereEnd = i;
                } else if (trailingClauseStart < 0 && isTrailingClauseKeyword(word, baseSql, i)) {
                    trailingClauseStart = tokStart;
                }
                continue;
            }
            i++;
        }

        String suffix = trailingClauseStart >= 0 ? (" " + baseSql.substring(trailingClauseStart).trim()) : "";
        int effectiveEnd = trailingClauseStart >= 0 ? trailingClauseStart : len;

        if (topWhereStart >= 0 && topWhereEnd <= effectiveEnd) {
            String beforeWhere = baseSql.substring(0, topWhereStart).trim();
            String existingWhere = baseSql.substring(topWhereEnd, effectiveEnd).trim();
            return beforeWhere + " WHERE (" + existingWhere + ") AND (" + predicate + ")" + suffix;
        }
        String head = baseSql.substring(0, effectiveEnd).trim();
        return head + " WHERE " + predicate + suffix;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9') || c == '$';
    }

    private static boolean isTrailingClauseKeyword(String word, String sql, int afterPos) {
        if ("HAVING".equals(word) || "LIMIT".equals(word) || "OFFSET".equals(word)
                || "FETCH".equals(word) || "WINDOW".equals(word) || "FOR".equals(word)) {
            return true;
        }
        if ("GROUP".equals(word) || "ORDER".equals(word)) {
            int p = afterPos;
            int len = sql.length();
            while (p < len && Character.isWhitespace(sql.charAt(p))) {
                p++;
            }
            if (p + 2 <= len && sql.regionMatches(true, p, "BY", 0, 2)
                    && (p + 2 == len || !isIdentPart(sql.charAt(p + 2)))) {
                return true;
            }
        }
        return false;
    }
}
