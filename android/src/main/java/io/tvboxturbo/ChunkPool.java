package io.tvboxturbo;

import java.util.ArrayDeque;

/**
 * Bounded byte[] buffer pool to curb GC_FOR_ALLOC pauses on low-RAM Android TV boxes.
 * Refuses returning buffers when real heap usage crosses the active DeviceProfile pressure limit.
 */
public final class ChunkPool {
    private final int chunkSize;
    private final int maxChunks;
    private final long heapPressureUsedBytes;
    private final ArrayDeque<byte[]> pool;

    public ChunkPool(DeviceProfile profile) {
        this.chunkSize = Math.max(8192, profile.chunkSizeBytes);
        this.maxChunks = Math.max(16, profile.maxPoolChunks);
        this.heapPressureUsedBytes = profile.heapPressureUsedBytes;
        this.pool = new ArrayDeque<byte[]>(this.maxChunks);
    }

    public int chunkSize() {
        return chunkSize;
    }

    public byte[] acquire() {
        synchronized (this) {
            byte[] b = pool.pollLast();
            if (b != null) return b;
        }
        return new byte[chunkSize];
    }

    public void release(byte[] b) {
        if (b == null || b.length != chunkSize) return;
        Runtime rt = Runtime.getRuntime();
        long used = rt.totalMemory() - rt.freeMemory();
        if (used >= heapPressureUsedBytes) return;
        synchronized (this) {
            if (pool.size() < maxChunks) {
                pool.addLast(b);
            }
        }
    }

    public void clear() {
        synchronized (this) {
            pool.clear();
        }
    }

    public synchronized int pooledCount() {
        return pool.size();
    }
}
