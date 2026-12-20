package com.company.migrator.spi.model;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;

@Data
public class TargetWriteSpec {
    private String schema;
    private String table;
    private List<ColumnMeta> targetColumns = new ArrayList<ColumnMeta>();
    private List<String> pkColumns = new ArrayList<String>();
    private String writeMode; // AUTO / COPY / JDBC_BATCH / UPSERT / SKIP_DUPLICATE
    private int batchSize = 5000;
    /** Number of executeBatch sub-batches grouped into one transaction commit (1 = commit every batch). */
    private int commitBatchCount = 1;
    /** True when only one target table uses this connection (avoids per-batch IDENTITY_INSERT toggles on DM8). */
    private boolean singleTargetSession = true;
    /** Allow session-level async commit (e.g. openGauss SET synchronous_commit = off) when supported. */
    private boolean asyncCommit = false;
    /** Allow optimized staging / batch merge paths for UPSERT & SKIP_DUPLICATE. */
    private boolean enableStagingUpsert = true;
}
