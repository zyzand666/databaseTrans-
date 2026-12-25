package com.company.migrator.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "migrator")
public class MigratorProperties {
    private String workDir = "./data";
    private String driversDir = "./drivers";

    // Concurrency & Sharding (Optimal Production Defaults)
    private int maxConcurrentJobs = 4;
    private int maxConcurrentShards = 16;
    private int sshMaxConcurrentShards = 8;
    private int maxAutoShards = 6;
    private int defaultParallelShards = 4;

    // Pipeline & Batch Buffering
    private int defaultFetchSize = 2000;
    private int defaultBatchSize = 5000;
    private int defaultCommitBatchCount = 4;
    private int defaultQueueCapacity = 16;
    private boolean enableAsyncWriter = true;
    private boolean enableColumnPruning = true;

    // Dialect Acceleration & Dirty Protection
    private boolean opengaussAsyncCommit = true;
    private boolean enableStagingUpsert = true;
    private boolean enableClientNotNullPrecheck = true;
    private int defaultMaxDirtyRows = 10000;
    private double defaultMaxDirtyRatio = 0.05;

    // Connection Pool & SSH Tunnel Robustness
    private int maxPoolSize = 40;
    private long connectionTimeoutMs = 15000L;
    private long sshConnectionTimeoutMs = 45000L;
    private int sshMinimumIdle = 4;
    private int oracleReadTimeoutMs = 300000;

    // Lookup Acceleration & Safety (dbLookup / targetRow / targetSql / sourceRow / sourceSql)
    private int lookupCacheMaxEntries = 200000;
    private int lookupBatchSize = 300;
    private int lookupCompositeBatchSize = 150;
    private int lookupSmallTablePreloadThreshold = 50000;
    private int lookupOffHeapPreloadThreshold = 1500000;
    private long lookupPreloadMaxTimeMs = 25000L;
    private int lookupQueryTimeoutSec = 15;
    private long lookupSlowQueryThresholdMs = 500L;
    private boolean enableSourceLookupJoinPushdown = true;
}
