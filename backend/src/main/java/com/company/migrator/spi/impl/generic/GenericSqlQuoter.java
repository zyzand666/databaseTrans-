package com.company.migrator.spi.impl.generic;

import com.company.migrator.spi.SqlQuoter;

public class GenericSqlQuoter implements SqlQuoter {
    private final String quoteChar;
    private final String validationSql;

    public GenericSqlQuoter(String quoteChar, String validationSql) {
        this.quoteChar = quoteChar;
        this.validationSql = validationSql;
    }

    @Override
    public String quoteIdentifier(String identifier) {
        if (identifier == null) {
            return "";
        }
        String trimmed = identifier.trim();
        if (quoteChar == null || quoteChar.isEmpty()) {
            return trimmed;
        }
        String doubled = quoteChar + quoteChar;
        int qLen = quoteChar.length();
        String inner = trimmed;
        if (trimmed.length() >= qLen * 2 && trimmed.startsWith(quoteChar) && trimmed.endsWith(quoteChar)) {
            inner = trimmed.substring(qLen, trimmed.length() - qLen);
            inner = inner.replace(doubled, quoteChar);
        }
        return quoteChar + inner.replace(quoteChar, doubled) + quoteChar;
    }

    @Override
    public String qualifyTable(String schema, String table) {
        if (schema == null || schema.trim().isEmpty()) {
            return quoteIdentifier(table);
        }
        return quoteIdentifier(schema) + "." + quoteIdentifier(table);
    }

    @Override
    public String wrapLimit(String baseSql, int limit) {
        return "SELECT * FROM (" + baseSql + "\n) _mig_sub LIMIT " + Math.max(1, limit);
    }

    @Override
    public String validationQuery() {
        return validationSql;
    }
}
