package io.tvboxturbo;

import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Pure-Java HTTP 206 Content-Range integrity helpers and rolling hedged-request budget
 * with atomic pre-read byte reservation and separate emergency category cap.
 * Zero Android dependencies for fast JDK unit testing.
 */
public final class SegmentIntegrity {
    public static final class RangeInfo {
        public final long start;
        public final long end;   // inclusive
        public final long total; // -1 if '*'

        public RangeInfo(long start, long end, long total) {
            this.start = start;
            this.end = end;
            this.total = total;
        }
    }

    private SegmentIntegrity() {}

    public static boolean isMultipartContentType(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.US).contains("multipart/");
    }

    /**
     * Parses HTTP Content-Range header strictly in form "bytes start-end/total".
     * Returns null for missing, malformed, inverted, or out-of-bounds ranges.
     */
    public static RangeInfo parseContentRange(String raw) {
        if (raw == null || raw.length() == 0) return null;
        String s = raw.trim().toLowerCase(Locale.US);
        if (!s.startsWith("bytes ")) return null;
        int slash = s.indexOf('/', 6);
        if (slash <= 6) return null;
        String rangeSpec = s.substring(6, slash).trim();
        String totalSpec = s.substring(slash + 1).trim();
        int dash = rangeSpec.indexOf('-');
        if (dash <= 0 || dash >= rangeSpec.length() - 1) return null;
        try {
            long start = Long.parseLong(rangeSpec.substring(0, dash).trim());
            long end = Long.parseLong(rangeSpec.substring(dash + 1).trim());
            if (start < 0L || end < start) return null;
            long total = -1L;
            if (!"*".equals(totalSpec)) {
                total = Long.parseLong(totalSpec);
                if (total <= end) return null;
            }
            return new RangeInfo(start, end, total);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Validates a 206 partial response against requested offset and optional Content-Length.
     * Rejects unknown totals ("/*"), gaps, non-zero starts on full GET, and length mismatches.
     */
    public static boolean isValidPartialResponse(RangeInfo ri, long startOff, boolean sentRange,
                                                 long contentLength, long expectedTotalBytes) {
        if (ri == null || ri.total < 0L) return false;
        if (ri.start > startOff || ri.end < startOff || (!sentRange && ri.start != 0L)) return false;
        long rangeLen = ri.end - ri.start + 1L;
        if (contentLength >= 0L && contentLength != rangeLen) return false;
        if (expectedTotalBytes >= 0L && expectedTotalBytes != ri.total) return false;
        return true;
    }

    /**
     * Rolling-window hedge budget enforcing:
     * - at most maxRegular regular hedges,
     * - at most maxEmergency TTFB emergency hedges,
     * - at most maxRegular + maxEmergency total hedges per window,
     * - atomic reserve-before-read / settle-after-read speculative byte budget.
     */
    public static final class HedgeBudget {
        private final long windowMs;
        private final int maxRegular;
        private final int maxEmergency;
        private final long minBudgetBytes;

        private final ArrayDeque<Long> allTimestamps = new ArrayDeque<Long>();
        private final ArrayDeque<Long> emergencyTimestamps = new ArrayDeque<Long>();
        private final ArrayDeque<long[]> byteEvents = new ArrayDeque<long[]>();
        private long reservedBytes = 0L;

        public HedgeBudget() {
            this(30000L, 3, 1, 1024L * 1024L);
        }

        public HedgeBudget(long windowMs, int maxRegular, int maxEmergency, long minBudgetBytes) {
            this.windowMs = windowMs;
            this.maxRegular = maxRegular;
            this.maxEmergency = maxEmergency;
            this.minBudgetBytes = minBudgetBytes;
        }

        private long pruneLocked(long nowMs) {
            long cutoff = nowMs - windowMs;
            while (!allTimestamps.isEmpty() && allTimestamps.peekFirst().longValue() < cutoff) {
                allTimestamps.pollFirst();
            }
            while (!emergencyTimestamps.isEmpty() && emergencyTimestamps.peekFirst().longValue() < cutoff) {
                emergencyTimestamps.pollFirst();
            }
            while (!byteEvents.isEmpty() && byteEvents.peekFirst()[0] < cutoff) {
                byteEvents.pollFirst();
            }
            long sum = 0L;
            for (long[] ev : byteEvents) sum += ev[1];
            return sum;
        }

        public long maxBudgetBytes(double streamBps) {
            double bps = streamBps > 10000.0 ? streamBps : 300000.0;
            return Math.max(minBudgetBytes, (long) (bps * (windowMs / 1000.0) * 0.25));
        }

        public synchronized boolean tryAcquire(long nowMs, double streamBps, boolean emergency) {
            long used = pruneLocked(nowMs);
            long maxB = maxBudgetBytes(streamBps);
            int total = allTimestamps.size();
            int emg = emergencyTimestamps.size();
            int reg = Math.max(0, total - emg);
            if (total >= maxRegular + maxEmergency || (used + reservedBytes) >= maxB) {
                return false;
            }
            if (emergency) {
                if (emg >= maxEmergency) return false;
            } else {
                if (reg >= maxRegular) return false;
            }
            allTimestamps.addLast(Long.valueOf(nowMs));
            if (emergency) emergencyTimestamps.addLast(Long.valueOf(nowMs));
            return true;
        }

        public synchronized long remainingBytes(long nowMs, double streamBps) {
            long used = pruneLocked(nowMs);
            return Math.max(0L, maxBudgetBytes(streamBps) - used - reservedBytes);
        }

        public synchronized long reserveBytes(long nowMs, double streamBps, int want) {
            if (want <= 0) return 0L;
            long used = pruneLocked(nowMs);
            long rem = Math.max(0L, maxBudgetBytes(streamBps) - used - reservedBytes);
            long grant = Math.min(want, rem);
            if (grant > 0L) reservedBytes += grant;
            return grant;
        }

        public synchronized void settleBytes(long nowMs, long reserved, long actualRead) {
            pruneLocked(nowMs);
            if (reserved > 0L) {
                reservedBytes = Math.max(0L, reservedBytes - reserved);
            }
            if (actualRead > 0L) {
                byteEvents.addLast(new long[]{nowMs, actualRead});
            }
        }

        public synchronized long getReservedBytes() {
            return reservedBytes;
        }
    }
}
