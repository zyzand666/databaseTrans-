package com.company.migrator.engine;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import org.mapdb.DB;
import org.mapdb.DBException;
import org.mapdb.DBMaker;
import org.mapdb.DataInput2;
import org.mapdb.volume.CleanerUtil;
import org.mapdb.volume.Volume;

/**
 * Shared JDK-8-through-JDK-21-safe sliced MappedByteBuffer Volume for MapDB 3.0.9
 * (used by both OffHeapLookupStore and IdMapStore).
 *
 * Why this exists:
 * MapDB 3.0.9's built-in ByteBufferVol / MappedFileVol / FileChannelVol / DataInput2$ByteBuffer
 * were compiled on JDK 9+ without --release 8 and emit JDK 9+ covariant bytecode
 * (ByteBuffer.position(I)Ljava/nio/ByteBuffer;, limit, rewind), causing NoSuchMethodError on JDK 8.
 * Meanwhile, fileMmapEnableIfSupported() silently falls back to unbuffered RandomAccessFile syscalls on Windows.
 *
 * This Volume:
 * 1. Compiles all Buffer position/limit operations against java.nio.Buffer (JDK 8+ universal bytecode).
 * 2. Returns DataInput2.ByteArray for getDataInput / getDataInputOverlap (zero DataInput2$ByteBuffer).
 * 3. Supports cross-slice boundaries on all read/write ops (100% binary compatible when reopening legacy
 *    RandomAccessFileVol idmap.db files across restarts).
 * 4. Explicitly unmaps all MappedByteBuffer slices on close() via JDK 8 sun.misc.Cleaner / JDK 9+ Unsafe.invokeCleaner
 *    before closing FileChannel so Windows releases file handles immediately for delete/reopen.
 */
@Slf4j
public final class Jdk8SafeMmapVolume extends Volume {

    /** 16MB slices (1 << 24): only 64 slices for a 1GB store, well within OS mmap limits. */
    public static final int DEFAULT_SLICE_SHIFT = 24;
    /** 4MB slices (1 << 22): low initial disk footprint for short-lived L2 lookup spill files. */
    public static final int TEMP_LOOKUP_SLICE_SHIFT = 22;

    private static final byte[] ZERO_CHUNK = new byte[4096];

    // Cached reflective unmap handles (resolved once per JVM)
    private static final Method JDK8_DIRECT_CLEANER_METHOD;
    private static final Method JDK8_CLEAN_METHOD;
    private static final Object UNSAFE_INSTANCE;
    private static final Method JDK9_INVOKE_CLEANER_METHOD;

    static {
        Method cleanerMethod = null;
        Method cleanMethod = null;
        Object unsafeObj = null;
        Method invokeCleanerMethod = null;
        try {
            Class<?> directBufClass = Class.forName("sun.nio.ch.DirectBuffer");
            cleanerMethod = directBufClass.getMethod("cleaner");
            cleanerMethod.setAccessible(true);
            Class<?> cleanerClass = Class.forName("sun.misc.Cleaner");
            cleanMethod = cleanerClass.getMethod("clean");
            cleanMethod.setAccessible(true);
        } catch (Throwable ignored) {
            cleanerMethod = null;
            cleanMethod = null;
        }
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field f = unsafeClass.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            unsafeObj = f.get(null);
            invokeCleanerMethod = unsafeClass.getMethod("invokeCleaner", ByteBuffer.class);
            invokeCleanerMethod.setAccessible(true);
        } catch (Throwable ignored) {
            unsafeObj = null;
            invokeCleanerMethod = null;
        }
        JDK8_DIRECT_CLEANER_METHOD = cleanerMethod;
        JDK8_CLEAN_METHOD = cleanMethod;
        UNSAFE_INSTANCE = unsafeObj;
        JDK9_INVOKE_CLEANER_METHOD = invokeCleanerMethod;
    }

    private final File file;
    private RandomAccessFile raf;
    private FileChannel fileChannel;
    private final int sliceShift;
    private final int sliceSize;
    private final int sliceSizeModMask;
    private final boolean syncDisabled;
    private final ReentrantLock growLock = new ReentrantLock();
    private volatile MappedByteBuffer[] slices = new MappedByteBuffer[0];

    Jdk8SafeMmapVolume(File file, int sliceShift, long initSize, boolean syncDisabled) {
        if (sliceShift < 20 || sliceShift > 26) {
            throw new IllegalArgumentException("sliceShift must be in 20..26 (1MB..64MB), got " + sliceShift);
        }
        this.file = file;
        this.sliceShift = sliceShift;
        this.sliceSize = 1 << sliceShift;
        this.sliceSizeModMask = this.sliceSize - 1;
        this.syncDisabled = syncDisabled;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            this.raf = new RandomAccessFile(file, "rw");
            this.fileChannel = this.raf.getChannel();
            long existingLen = this.fileChannel.size();
            long target = Math.max(existingLen, initSize);
            if (target > 0L) {
                ensureAvailable(target);
            }
        } catch (Throwable t) {
            close();
            if (t instanceof DBException) {
                throw (DBException) t;
            }
            if (t instanceof IOException) {
                throw new DBException.VolumeIOError((IOException) t);
            }
            if (t instanceof Error) {
                throw (Error) t;
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            throw new DBException.VolumeIOError(new IOException(t));
        }
    }

    /**
     * Opens a MapDB DB backed by Jdk8SafeMmapVolume (16MB slices by default).
     * Works for both brand-new files and reopening existing files (including legacy RandomAccessFileVol idmap.db).
     * Gracefully falls back to DBMaker.fileDB(dbFile) (RandomAccessFileVol — NOT FileChannelVol!) if mmap fails.
     */
    public static DB openDb(File dbFile,
                            long allocateStartSize,
                            long allocateIncrement,
                            int concurrencyScale,
                            boolean syncDisabled,
                            boolean closeOnShutdownWeak) {
        return openDb(dbFile, DEFAULT_SLICE_SHIFT, allocateStartSize, allocateIncrement,
                concurrencyScale, syncDisabled, closeOnShutdownWeak);
    }

    public static DB openDb(File dbFile,
                            int sliceShift,
                            long allocateStartSize,
                            long allocateIncrement,
                            int concurrencyScale,
                            boolean syncDisabled,
                            boolean closeOnShutdownWeak) {
        boolean existed = dbFile.exists() && dbFile.length() > 0L;
        try {
            long initSize = existed ? Math.max(dbFile.length(), allocateStartSize) : allocateStartSize;
            Jdk8SafeMmapVolume vol = new Jdk8SafeMmapVolume(dbFile, sliceShift, initSize, syncDisabled);
            try {
                DBMaker.Maker maker = DBMaker.volumeDB(vol, existed)
                        .allocateStartSize(allocateStartSize)
                        .allocateIncrement(allocateIncrement)
                        .concurrencyScale(concurrencyScale);
                if (closeOnShutdownWeak) {
                    maker.closeOnJvmShutdownWeakReference();
                } else {
                    maker.closeOnJvmShutdown();
                }
                return maker.make();
            } catch (Throwable makeEx) {
                try {
                    vol.close();
                } catch (Throwable ignored) {
                }
                throw makeEx;
            }
        } catch (Throwable mmapEx) {
            log.debug("Jdk8SafeMmapVolume unavailable [file={}], falling back to RandomAccessFile DBMaker.fileDB: {}",
                    dbFile.getName(), mmapEx.getMessage());
            if (!existed) {
                try {
                    if (dbFile.exists()) {
                        dbFile.delete();
                    }
                } catch (Throwable ignored) {
                }
            }
            // IMPORTANT: default DBMaker.fileDB uses RandomAccessFileVol (JDK 8 safe).
            // Do NOT call .fileChannelEnable() because MapDB 3.0.9 FileChannelVol.clear() calls JDK 9+ ByteBuffer.rewind()!
            DBMaker.Maker fallback = DBMaker.fileDB(dbFile)
                    .allocateStartSize(allocateStartSize)
                    .allocateIncrement(allocateIncrement)
                    .concurrencyScale(concurrencyScale);
            if (syncDisabled) {
                fallback.fileSyncDisable();
            }
            if (closeOnShutdownWeak) {
                fallback.closeOnJvmShutdownWeakReference();
            } else {
                fallback.closeOnJvmShutdown();
            }
            return fallback.make();
        }
    }

    private MappedByteBuffer getSlice(long offset) {
        if (isClosed()) {
            throw new DBException.VolumeClosed("Volume already closed: " + file);
        }
        int idx = (int) (offset >>> sliceShift);
        MappedByteBuffer[] cur = this.slices;
        if (idx < 0 || idx >= cur.length) {
            if (isClosed()) {
                throw new DBException.VolumeClosed("Volume already closed: " + file);
            }
            throw new DBException.VolumeEOF("Offset out of mapped range: " + offset);
        }
        return cur[idx];
    }

    @Override
    public void ensureAvailable(long offset) {
        if (offset <= 0L) {
            return;
        }
        if (isClosed()) {
            throw new DBException.VolumeClosed("Volume already closed: " + file);
        }
        long neededLong = ((offset - 1L) >>> sliceShift) + 1L;
        if (neededLong > Integer.MAX_VALUE) {
            throw new DBException.VolumeIOError(new IOException("Requested offset exceeds max slice count: " + offset));
        }
        int neededSlices = (int) neededLong;
        if (neededSlices <= slices.length) {
            return;
        }
        growLock.lock();
        try {
            if (isClosed()) {
                throw new DBException.VolumeClosed("Volume already closed: " + file);
            }
            MappedByteBuffer[] cur = this.slices;
            if (neededSlices <= cur.length) {
                return;
            }
            MappedByteBuffer[] next = Arrays.copyOf(cur, neededSlices);
            int mappedUpTo = cur.length;
            try {
                for (int i = cur.length; i < neededSlices; i++) {
                    long mapPos = ((long) i) << sliceShift;
                    next[i] = fileChannel.map(FileChannel.MapMode.READ_WRITE, mapPos, sliceSize);
                    mappedUpTo = i + 1;
                }
                this.slices = next;
            } catch (Throwable t) {
                for (int j = cur.length; j < mappedUpTo; j++) {
                    unmapQuietly(next[j]);
                }
                if (t instanceof IOException) {
                    throw new DBException.VolumeIOError((IOException) t);
                }
                if (t instanceof Error) {
                    throw (Error) t;
                }
                if (t instanceof RuntimeException) {
                    throw (RuntimeException) t;
                }
                throw new DBException.VolumeIOError(new IOException(t));
            }
        } finally {
            growLock.unlock();
        }
    }

    @Override
    public void truncate(long size) {
        int neededSlices = (size <= 0L) ? 0 : (int) (((size - 1L) >>> sliceShift) + 1L);
        growLock.lock();
        try {
            if (isClosed()) {
                return;
            }
            MappedByteBuffer[] cur = this.slices;
            if (neededSlices < cur.length) {
                MappedByteBuffer[] next = Arrays.copyOf(cur, neededSlices);
                this.slices = next;
                for (int i = neededSlices; i < cur.length; i++) {
                    unmapQuietly(cur[i]);
                }
                try {
                    fileChannel.truncate(((long) neededSlices) << sliceShift);
                } catch (IOException ignored) {
                }
            }
        } finally {
            growLock.unlock();
        }
    }

    @Override
    public void putLong(long offset, long value) {
        int pos = (int) (offset & sliceSizeModMask);
        if (pos + 8 <= sliceSize) {
            getSlice(offset).putLong(pos, value);
            return;
        }
        byte[] tmp = new byte[]{
                (byte) (value >>> 56), (byte) (value >>> 48), (byte) (value >>> 40), (byte) (value >>> 32),
                (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
        };
        putDataOverlap(offset, tmp, 0, 8);
    }

    @Override
    public void putInt(long offset, int value) {
        int pos = (int) (offset & sliceSizeModMask);
        if (pos + 4 <= sliceSize) {
            getSlice(offset).putInt(pos, value);
            return;
        }
        byte[] tmp = new byte[]{
                (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
        };
        putDataOverlap(offset, tmp, 0, 4);
    }

    @Override
    public void putByte(long offset, byte value) {
        getSlice(offset).put((int) (offset & sliceSizeModMask), value);
    }

    @Override
    public void putData(long offset, byte[] src, int srcPos, int srcSize) {
        if (srcSize <= 0) {
            return;
        }
        int pos = (int) (offset & sliceSizeModMask);
        if ((long) pos + (long) srcSize <= (long) sliceSize) {
            ByteBuffer dup = getSlice(offset).duplicate();
            ((Buffer) dup).position(pos);
            dup.put(src, srcPos, srcSize);
            return;
        }
        putDataOverlap(offset, src, srcPos, srcSize);
    }

    @Override
    public void putDataOverlap(long offset, byte[] src, int srcPos, int srcSize) {
        long curOff = offset;
        int curSrc = srcPos;
        int remaining = srcSize;
        while (remaining > 0) {
            int pos = (int) (curOff & sliceSizeModMask);
            int chunk = Math.min(remaining, sliceSize - pos);
            ByteBuffer dup = getSlice(curOff).duplicate();
            ((Buffer) dup).position(pos);
            dup.put(src, curSrc, chunk);
            curOff += chunk;
            curSrc += chunk;
            remaining -= chunk;
        }
    }

    @Override
    public void putData(long offset, ByteBuffer buf) {
        int rem = buf.remaining();
        if (rem <= 0) {
            return;
        }
        int pos = (int) (offset & sliceSizeModMask);
        if ((long) pos + (long) rem <= (long) sliceSize) {
            ByteBuffer dup = getSlice(offset).duplicate();
            ((Buffer) dup).position(pos);
            dup.put(buf);
        } else {
            byte[] tmp = new byte[rem];
            buf.get(tmp);
            putDataOverlap(offset, tmp, 0, rem);
        }
    }

    @Override
    public long getLong(long offset) {
        int pos = (int) (offset & sliceSizeModMask);
        if (pos + 8 <= sliceSize) {
            return getSlice(offset).getLong(pos);
        }
        byte[] tmp = new byte[8];
        getData(offset, tmp, 0, 8);
        return (((long) tmp[0] & 0xFFL) << 56)
                | (((long) tmp[1] & 0xFFL) << 48)
                | (((long) tmp[2] & 0xFFL) << 40)
                | (((long) tmp[3] & 0xFFL) << 32)
                | (((long) tmp[4] & 0xFFL) << 24)
                | (((long) tmp[5] & 0xFFL) << 16)
                | (((long) tmp[6] & 0xFFL) << 8)
                | ((long) tmp[7] & 0xFFL);
    }

    @Override
    public int getInt(long offset) {
        int pos = (int) (offset & sliceSizeModMask);
        if (pos + 4 <= sliceSize) {
            return getSlice(offset).getInt(pos);
        }
        byte[] tmp = new byte[4];
        getData(offset, tmp, 0, 4);
        return ((tmp[0] & 0xFF) << 24)
                | ((tmp[1] & 0xFF) << 16)
                | ((tmp[2] & 0xFF) << 8)
                | (tmp[3] & 0xFF);
    }

    @Override
    public byte getByte(long offset) {
        return getSlice(offset).get((int) (offset & sliceSizeModMask));
    }

    @Override
    public void getData(long offset, byte[] dst, int dstPos, int dstSize) {
        if (dstSize <= 0) {
            return;
        }
        int pos = (int) (offset & sliceSizeModMask);
        if ((long) pos + (long) dstSize <= (long) sliceSize) {
            ByteBuffer dup = getSlice(offset).duplicate();
            ((Buffer) dup).position(pos);
            dup.get(dst, dstPos, dstSize);
            return;
        }
        long curOff = offset;
        int curDst = dstPos;
        int remaining = dstSize;
        while (remaining > 0) {
            int slicePos = (int) (curOff & sliceSizeModMask);
            int chunk = Math.min(remaining, sliceSize - slicePos);
            ByteBuffer dup = getSlice(curOff).duplicate();
            ((Buffer) dup).position(slicePos);
            dup.get(dst, curDst, chunk);
            curOff += chunk;
            curDst += chunk;
            remaining -= chunk;
        }
    }

    @Override
    public DataInput2 getDataInput(long offset, int size) {
        byte[] bytes = new byte[size];
        if (size > 0) {
            getData(offset, bytes, 0, size);
        }
        return new DataInput2.ByteArray(bytes);
    }

    @Override
    public DataInput2 getDataInputOverlap(long offset, int size) {
        return getDataInput(offset, size);
    }

    @Override
    public void clear(long startOffset, long endOffset) {
        long cur = startOffset;
        while (cur < endOffset) {
            int pos = (int) (cur & sliceSizeModMask);
            int toClear = (int) Math.min(Math.min(endOffset - cur, sliceSize - pos), ZERO_CHUNK.length);
            ByteBuffer dup = getSlice(cur).duplicate();
            ((Buffer) dup).position(pos);
            dup.put(ZERO_CHUNK, 0, toClear);
            cur += toClear;
        }
    }

    @Override
    public void sync() {
        if (syncDisabled || isClosed()) {
            return;
        }
        growLock.lock();
        try {
            if (isClosed()) {
                return;
            }
            MappedByteBuffer[] cur = this.slices;
            for (int i = 0; i < cur.length; i++) {
                MappedByteBuffer b = cur[i];
                if (b != null) {
                    try {
                        b.force();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } finally {
            growLock.unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        growLock.lock();
        try {
            MappedByteBuffer[] cur = this.slices;
            this.slices = new MappedByteBuffer[0];
            for (int i = 0; i < cur.length; i++) {
                unmapQuietly(cur[i]);
            }
            if (this.fileChannel != null) {
                try {
                    this.fileChannel.close();
                } catch (IOException ignored) {
                }
            }
            if (this.raf != null) {
                try {
                    this.raf.close();
                } catch (IOException ignored) {
                }
            }
        } finally {
            growLock.unlock();
        }
    }

    private static void unmapQuietly(MappedByteBuffer buf) {
        if (buf == null) {
            return;
        }
        // 1. JDK 8 DirectBuffer.cleaner().clean()
        if (JDK8_DIRECT_CLEANER_METHOD != null && JDK8_CLEAN_METHOD != null) {
            try {
                Object cleaner = JDK8_DIRECT_CLEANER_METHOD.invoke(buf);
                if (cleaner != null) {
                    JDK8_CLEAN_METHOD.invoke(cleaner);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        // 2. JDK 9+ Unsafe.invokeCleaner(ByteBuffer)
        if (UNSAFE_INSTANCE != null && JDK9_INVOKE_CLEANER_METHOD != null) {
            try {
                JDK9_INVOKE_CLEANER_METHOD.invoke(UNSAFE_INSTANCE, buf);
                return;
            } catch (Throwable ignored) {
            }
        }
        // 3. MapDB CleanerUtil fallback
        try {
            CleanerUtil.freeBuffer(buf);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int sliceSize() {
        return sliceSize;
    }

    @Override
    public boolean isSliced() {
        return true;
    }

    @Override
    public long length() {
        return ((long) slices.length) << sliceShift;
    }

    @Override
    public boolean isReadOnly() {
        return false;
    }

    @Override
    public File getFile() {
        return file;
    }

    @Override
    public boolean getFileLocked() {
        return false;
    }

    @Override
    public void deleteFile() {
        if (file != null) {
            file.delete();
        }
    }
}
