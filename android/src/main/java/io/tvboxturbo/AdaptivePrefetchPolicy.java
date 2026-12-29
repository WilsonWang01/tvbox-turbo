package io.tvboxturbo;

/**
 * Adaptive RAM prefetch policy calculator driven by DeviceProfile.
 * Computes dynamic concurrency and RAM cap using live stream bitrate, playback speed,
 * single-connection throughput EWMA, and real JVM heap pressure.
 */
public final class AdaptivePrefetchPolicy {
    private final DeviceProfile profile;

    public AdaptivePrefetchPolicy(DeviceProfile profile) {
        this.profile = profile;
    }

    public int computeConcurrency(double streamBps, double singleConnBps, float speed,
                                  long bufferedBytes, boolean seekProtected) {
        if (seekProtected && bufferedBytes < profile.seekProtectBytes) {
            return profile.minConc;
        }
        if (singleConnBps <= 1024.0 || streamBps <= 1024.0) {
            return clamp(profile.initialConc, profile.minConc, profile.maxConc);
        }
        double estBufSec = (streamBps > 1024.0) ? (bufferedBytes / streamBps) : 0.0;
        double factor = (estBufSec < 8.0) ? 3.2 : (estBufSec < 16.0 ? 2.4 : 1.8);
        double required = streamBps * Math.max(0.75, speed) * factor;
        int need = (int) Math.ceil(required / singleConnBps);
        int floor = (speed >= 2.5f) ? 4 : (speed >= 1.75f ? 3 : profile.minConc);
        if (estBufSec < 6.0 && floor < 3) floor = 3;
        return clamp(Math.max(need, floor), profile.minConc, profile.maxConc);
    }

    public long computeRamCapBytes(double streamBps, float speed) {
        Runtime rt = Runtime.getRuntime();
        long total = rt.totalMemory();
        long used = total - rt.freeMemory();
        if (used >= profile.heapPressureUsedBytes || (total >= 64L * 1048576L && used * 100L > total * 72L)) {
            return profile.heapPressureCapBytes;
        }
        int targetSec = profile.targetBufferSeconds(speed);
        long cap = streamBps > 1024.0 ? (long) (streamBps * targetSec) : profile.minCapBytes;
        if (cap < profile.minCapBytes) return profile.minCapBytes;
        if (cap > profile.maxCapBytes) return profile.maxCapBytes;
        return cap;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
