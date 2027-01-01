package com.company.migrator.spi.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class WriteBatchResult {
    private int writtenCount;
    private int dirtyCount;
    private long commitNanos;

    public WriteBatchResult(int writtenCount, int dirtyCount) {
        this.writtenCount = writtenCount;
        this.dirtyCount = dirtyCount;
        this.commitNanos = 0L;
    }
}
