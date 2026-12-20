package com.company.migrator.spi;

public interface SqlQuoter {
    String quoteIdentifier(String identifier);
    String qualifyTable(String schema, String table);
    String wrapLimit(String baseSql, int limit);
    String validationQuery();
}
