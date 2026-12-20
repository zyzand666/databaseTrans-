package com.company.migrator.engine;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free in-memory Sequence Block Allocator for high-speed COPY writes with continuous auto-increment IDs.
 */
public class SequenceBlockAllocator {
    private static final long DEFAULT_BLOCK_SIZE = 1000L;

    private final Map<String, AtomicLong> cursors = new ConcurrentHashMap<String, AtomicLong>();

    public void initTableCursor(String targetTable, long startInclusive) {
        String key = targetTable.trim().toLowerCase();
        cursors.putIfAbsent(key, new AtomicLong(Math.max(1L, startInclusive)));
    }

    public LocalBlock allocateBlock(String targetTable, long blockSize) {
        String key = targetTable.trim().toLowerCase();
        AtomicLong cursor = cursors.computeIfAbsent(key, k -> new AtomicLong(1L));
        long size = Math.max(1L, blockSize);
        long start = cursor.getAndAdd(size);
        return new LocalBlock(start, start + size - 1);
    }

    public ThreadLocalSequence newShardSequenceView() {
        return new ThreadLocalSequence(this, DEFAULT_BLOCK_SIZE);
    }

    public static class LocalBlock {
        private long current;
        private final long endInclusive;

        public LocalBlock(long startInclusive, long endInclusive) {
            this.current = startInclusive;
            this.endInclusive = endInclusive;
        }

        public boolean hasNext() {
            return current <= endInclusive;
        }

        public long next() {
            return current++;
        }
    }

    public static class ThreadLocalSequence {
        private final SequenceBlockAllocator allocator;
        private final long blockSize;
        private final Map<String, LocalBlock> localBlocks = new ConcurrentHashMap<String, LocalBlock>();

        public ThreadLocalSequence(SequenceBlockAllocator allocator, long blockSize) {
            this.allocator = allocator;
            this.blockSize = blockSize;
        }

        public long nextId(String targetTable) {
            String key = targetTable.trim().toLowerCase();
            LocalBlock block = localBlocks.get(key);
            if (block == null || !block.hasNext()) {
                block = allocator.allocateBlock(key, blockSize);
                localBlocks.put(key, block);
            }
            return block.next();
        }
    }
}
