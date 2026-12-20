package com.company.migrator.spi;

import com.company.migrator.spi.model.BoundSql;
import com.company.migrator.spi.model.ShardSpec;
import com.company.migrator.spi.model.SourceSplitRequest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

public interface SplitStrategy {
    List<ShardSpec> planShards(Connection conn, SourceSplitRequest request) throws SQLException;
    BoundSql buildShardSql(String baseSelectSql, ShardSpec shard, SqlQuoter quoter);
}
