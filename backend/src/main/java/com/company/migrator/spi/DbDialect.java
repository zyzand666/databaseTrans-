package com.company.migrator.spi;

import com.company.migrator.spi.model.DialectDescriptor;

public interface DbDialect {
    String dbType();
    DialectDescriptor descriptor();
    MetadataInspector metadataInspector();
    TypeMapper typeMapper();
    SqlQuoter sqlQuoter();
    SplitStrategy splitStrategy();
    BulkWriter bulkWriter();
    LifecycleHook lifecycleHook();
}
