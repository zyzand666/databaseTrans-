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
        if (trimmed.startsWith(quoteChar) && trimmed.endsWith(quoteChar)) {
            return trimmed;
        }
        return quoteChar + trimmed.replace(quoteChar, quoteChar + quoteChar) + quoteChar;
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
        return "SELECT * FROM (" + baseSql + ") _mig_sub LIMIT " + Math.max(1, limit);
    }

    @Override
    public String validationQuery() {
        return validationSql;
    }
}
