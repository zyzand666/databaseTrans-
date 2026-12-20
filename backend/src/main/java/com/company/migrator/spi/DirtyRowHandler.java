package com.company.migrator.spi;

import com.company.migrator.spi.model.TargetRow;

public interface DirtyRowHandler {
    void onDirtyRow(String targetTable, TargetRow row, String stage, String errorType, String errorMsg);

    /**
     * Signals bulk writers / row-by-row fallbacks to stop immediately on cancellation or dirty fuse.
     */
    default boolean shouldStop() {
        return false;
    }
}
