package com.company.migrator.spi.impl.generic;

import com.company.migrator.spi.BulkWriter;
import com.company.migrator.spi.DbDialect;
import com.company.migrator.spi.LifecycleHook;
import com.company.migrator.spi.MetadataInspector;
import com.company.migrator.spi.SplitStrategy;
import com.company.migrator.spi.SqlQuoter;
import com.company.migrator.spi.TypeMapper;
import com.company.migrator.spi.model.DialectDescriptor;
import org.springframework.stereotype.Component;

@Component
public class GenericJdbcDialect implements DbDialect {

    private final SqlQuoter quoter = new GenericSqlQuoter("\"", "SELECT 1");
    private final TypeMapper typeMapper = new GenericTypeMapper();
    private final MetadataInspector inspector = new GenericMetadataInspector(typeMapper, quoter);
    private final SplitStrategy splitStrategy = new GenericSplitStrategy(quoter);
    private final BulkWriter bulkWriter = new GenericJdbcBulkWriter(quoter);
    private final LifecycleHook lifecycleHook = new GenericLifecycleHook();

    @Override
    public String dbType() {
        return "GENERIC";
    }

    @Override
    public DialectDescriptor descriptor() {
        return new DialectDescriptor(
                "GENERIC",
                "通用 JDBC 数据库（扩展兜底）",
                3306,
                "",
                "jdbc:<vendor>://<host>:<port>/<db>",
                false);
    }

    @Override public MetadataInspector metadataInspector() { return inspector; }
    @Override public TypeMapper typeMapper() { return typeMapper; }
    @Override public SqlQuoter sqlQuoter() { return quoter; }
    @Override public SplitStrategy splitStrategy() { return splitStrategy; }
    @Override public BulkWriter bulkWriter() { return bulkWriter; }
    @Override public LifecycleHook lifecycleHook() { return lifecycleHook; }
}
