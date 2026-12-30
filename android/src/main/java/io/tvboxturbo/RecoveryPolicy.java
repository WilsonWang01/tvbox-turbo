package io.tvboxturbo;

/**
 * Pure-logic fallback classification, escalating cooldown, anti-flap gating,
 * and thread-safe healthy-run reset policy for adaptive playback pipelines.
 * Zero Android dependencies for fast JDK unit testing.
 */
public final class RecoveryPolicy {
    // 3 escalating cooldowns; 4th consecutive short failure permanently blocks the URL.
    public static final long[] BACKOFF_MS = {15000L, 35000L, 75000L};
    public static final int MAX_CONSEC_FAILURES = 4;
    public static final long HEALTHY_RESET_MS = 120000L;
    public static final double MIN_RETRY_BUF_MEDIA_SEC = 12.0; // 4.0s real runway at 3.0x
    public static final long MIN_RETRY_HOST_STABLE_MS = 5000L;
    public static final long HOST_STALL_RESET_MS = 1200L;
    public static final long HOST_MAX_TICK_GAP_MS = 2000L;
    public static final long HEALTHY_MAX_POST_GAP_MS = 1500L;

    /**
     * Tracks host playback progress stability. Only genuinely advancing playback sampled
     * without large polling gaps counts; pauses, zero positions, seeks, stalled positions,
     * single-step creeping, and cumulative <0.5x alternating crawls reset stability.
     */
    public static final class HostStabilityTracker {
        private long lastHostPos = -1L;
        private long hostStableSinceMs = 0L;
        private long windowStartPos = -1L;
        private long lastAdvanceMs = 0L;
        private long lastTickMs = 0L;

        public void reset() {
            lastHostPos = -1L;
            hostStableSinceMs = 0L;
            windowStartPos = -1L;
            lastAdvanceMs = 0L;
            lastTickMs = 0L;
        }

        public long tick(long nowMs, boolean playing, long posMs) {
            if (!playing || posMs <= 0L) {
                reset();
                return 0L;
            }
            if (lastTickMs > 0L && nowMs - lastTickMs > HOST_MAX_TICK_GAP_MS) {
                lastHostPos = posMs;
                hostStableSinceMs = 0L;
                windowStartPos = posMs;
                lastAdvanceMs = nowMs;
                lastTickMs = nowMs;
                return 0L;
            }
            if (lastHostPos < 0L || posMs < lastHostPos || posMs - lastHostPos > 6000L) {
                lastHostPos = posMs;
                hostStableSinceMs = 0L;
                windowStartPos = posMs;
                lastAdvanceMs = nowMs;
                lastTickMs = nowMs;
                return 0L;
            }
            if (posMs > lastHostPos) {
                long dt = lastTickMs > 0L ? (nowMs - lastTickMs) : 0L;
                long dPos = posMs - lastHostPos;
                // Guard against single-step creeping (e.g. +1ms per 1500ms).
                if (dt > 0L && dPos * 2L < dt) {
                    lastHostPos = posMs;
                    hostStableSinceMs = 0L;
                    windowStartPos = posMs;
                    lastAdvanceMs = nowMs;
                    lastTickMs = nowMs;
                    return 0L;
                }
                // Anchor timestamp and position from the SAME sample.
                if (hostStableSinceMs == 0L) {
                    hostStableSinceMs = nowMs;
                    windowStartPos = posMs;
                }
                lastHostPos = posMs;
                lastAdvanceMs = nowMs;
            } else if (nowMs - lastAdvanceMs > HOST_STALL_RESET_MS) {
                hostStableSinceMs = 0L;
                windowStartPos = posMs;
                lastTickMs = nowMs;
                return 0L;
            }
            lastTickMs = nowMs;
            if (hostStableSinceMs <= 0L) return 0L;
            long stableMs = Math.max(0L, nowMs - hostStableSinceMs);
            // Enforce cumulative window rate >= 0.5x so alternating step/stall crawls cannot pass.
            if (stableMs >= 1000L && windowStartPos >= 0L && (posMs - windowStartPos) * 2L < stableMs) {
                hostStableSinceMs = 0L;
                windowStartPos = posMs;
                return 0L;
            }
            return stableMs;
        }
    }

    /**
     * Thread-safe healthy playback clock separating cumulative active playback duration
     * (for 120s backoff reset) from continuous uninterrupted playback duration (for retry verification).
     */
    public static final class HealthyRunClock {
        private long cumulativeHealthyMs = 0L;
        private long continuousHealthyMs = 0L;
        private long lastPostMs = 0L;
        private boolean hasFirstFrame = false;

        public synchronized void reset() {
            cumulativeHealthyMs = 0L;
            continuousHealthyMs = 0L;
            lastPostMs = 0L;
            hasFirstFrame = false;
        }

        public synchronized void onPauseOrStall(long nowMs) {
            lastPostMs = 0L;
            continuousHealthyMs = 0L;
        }

        public synchronized void onSeek(long nowMs) {
            lastPostMs = 0L;
            continuousHealthyMs = 0L;
        }

        public synchronized void onFramePresented(long nowMs, boolean playing) {
            if (!playing) {
                lastPostMs = 0L;
                continuousHealthyMs = 0L;
                return;
            }
            if (!hasFirstFrame) {
                hasFirstFrame = true;
                lastPostMs = nowMs;
                return;
            }
            if (lastPostMs <= 0L) {
                lastPostMs = nowMs;
                return;
            }
            long delta = nowMs - lastPostMs;
            lastPostMs = nowMs;
            if (delta > 0L && delta <= HEALTHY_MAX_POST_GAP_MS) {
                cumulativeHealthyMs += delta;
                continuousHealthyMs += delta;
            } else if (delta > HEALTHY_MAX_POST_GAP_MS) {
                continuousHealthyMs = 0L;
            }
        }

        public synchronized long healthyDurationMs() {
            return cumulativeHealthyMs;
        }

        public synchronized long continuousHealthyDurationMs() {
            return continuousHealthyMs;
        }
    }

    public boolean permanentBlocked;
    public String blockReason = "";
    public int consecutiveFailures;
    public int totalRetries;
    public long retryEligibleAtMs;
    public long lastFallbackAtMs;

    public void reset() {
        permanentBlocked = false;
        blockReason = "";
        consecutiveFailures = 0;
        totalRetries = 0;
        retryEligibleAtMs = 0L;
        lastFallbackAtMs = 0L;
    }

    public boolean isPermanentReason(String reason) {
        if (reason == null) return false;
        return "ineligible".equals(reason)
                || "load_failed".equals(reason)
                || "user_lock".equals(reason)
                || "vn_unsupported".equals(reason);
    }

    public void blockPermanent(String reason) {
        permanentBlocked = true;
        blockReason = reason == null ? "blocked" : reason;
        retryEligibleAtMs = Long.MAX_VALUE;
    }

    public boolean recordFallback(long nowMs, String reason, long healthyRunMs) {
        lastFallbackAtMs = nowMs;
        if (isPermanentReason(reason)) {
            blockPermanent(reason);
            return true;
        }
        if (healthyRunMs >= HEALTHY_RESET_MS) {
            consecutiveFailures = 0;
        }
        consecutiveFailures++;
        if (consecutiveFailures >= MAX_CONSEC_FAILURES) {
            blockPermanent("max_retries:" + (reason == null ? "unknown" : reason));
            return true;
        }
        int idx = Math.min(BACKOFF_MS.length - 1, Math.max(0, consecutiveFailures - 1));
        retryEligibleAtMs = nowMs + BACKOFF_MS[idx];
        return false;
    }

    public boolean canEnterInitial() {
        return !permanentBlocked && consecutiveFailures == 0;
    }

    public boolean isCoolingDown() {
        return !permanentBlocked && consecutiveFailures > 0;
    }

    public long remainingCooldownMs(long nowMs) {
        if (permanentBlocked) return Long.MAX_VALUE;
        if (consecutiveFailures == 0) return 0L;
        return Math.max(0L, retryEligibleAtMs - nowMs);
    }

    public boolean canRetry(long nowMs, double contiguousMediaBufSec, long hostStableMs) {
        if (permanentBlocked || consecutiveFailures == 0) return false;
        if (nowMs < retryEligibleAtMs) return false;
        if (Double.isNaN(contiguousMediaBufSec) || Double.isInfinite(contiguousMediaBufSec)
                || contiguousMediaBufSec < MIN_RETRY_BUF_MEDIA_SEC) return false;
        if (hostStableMs < MIN_RETRY_HOST_STABLE_MS) return false;
        return true;
    }

    public void markRetryStarted() {
        totalRetries++;
    }
}
