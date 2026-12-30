package io.tvboxturbo;

public class RecoveryPolicyTest {
    public static void main(String[] args) {
        RecoveryPolicy r = new RecoveryPolicy();
        assert r.canEnterInitial() && !r.isCoolingDown() && !r.permanentBlocked;

        assert !r.recordFallback(1000L, "net_stall", 30000L);
        assert r.consecutiveFailures == 1 && r.remainingCooldownMs(1000L) == 15000L;
        assert !r.canRetry(15999L, 20.0, 10000L);
        assert !r.canRetry(16000L, 11.9, 10000L);
        assert !r.canRetry(16000L, Double.NaN, 10000L);
        assert !r.canRetry(16000L, Double.POSITIVE_INFINITY, 10000L);
        assert !r.canRetry(16000L, Double.NEGATIVE_INFINITY, 10000L);
        assert !r.canRetry(16000L, 15.0, 4999L);
        assert r.canRetry(16000L, 12.0, 5000L);
        r.markRetryStarted();
        assert r.totalRetries == 1;

        assert !r.recordFallback(20000L, "net_timeout", 10000L);
        assert r.remainingCooldownMs(20000L) == 35000L;
        assert !r.recordFallback(60000L, "decode_stall", 15000L);
        assert r.remainingCooldownMs(60000L) == 75000L;

        assert !r.recordFallback(300000L, "net_stall", 120000L);
        assert r.consecutiveFailures == 1 && r.remainingCooldownMs(300000L) == 15000L;

        r.recordFallback(320000L, "net_stall", 5000L);
        r.recordFallback(360000L, "net_stall", 5000L);
        assert r.recordFallback(450000L, "net_stall", 5000L) && r.permanentBlocked;
        assert !r.canRetry(9999999L, 60.0, 60000L);

        assert RecoveryPolicy.BACKOFF_MS.length == RecoveryPolicy.MAX_CONSEC_FAILURES - 1;

        RecoveryPolicy.HostStabilityTracker ht = new RecoveryPolicy.HostStabilityTracker();
        long st = 0L;
        for (long t = 1000L; t <= 16000L; t += 600L) st = ht.tick(t, true, 55000L);
        assert st == 0L;

        ht.reset();
        assert ht.tick(1000L, true, 10000L) == 0L;
        assert ht.tick(1600L, true, 11800L) == 0L;
        long pos = 11800L;
        long prog = 0L;
        for (long t = 2200L; t <= 6600L; t += 600L) {
            pos += 1800L;
            prog = ht.tick(t, true, pos);
        }
        assert prog == 4800L;
        assert ht.tick(7000L, true, pos + 1200L) == 5400L;
        assert ht.tick(7600L, false, pos + 1200L) == 0L;

        // Missed polling gap and alternating +550/0ms crawl (<0.5x) must be rejected.
        ht.reset();
        assert ht.tick(1000L, true, 5L) == 0L;
        assert ht.tick(1600L, true, 1000L) == 0L;
        assert ht.tick(121600L, true, 1001L) == 0L;

        ht.reset();
        long altPos = 10000L;
        long altMax = 0L;
        for (int i = 0; i <= 10; i++) {
            if (i > 0 && i % 2 == 1) altPos += 550L;
            altMax = Math.max(altMax, ht.tick(1000L + i * 600L, true, altPos));
        }
        assert altMax < 5000L : "altMax=" + altMax;

        RecoveryPolicy.HealthyRunClock hc = new RecoveryPolicy.HealthyRunClock();
        hc.onFramePresented(1000L, true);
        for (long t = 1500L; t <= 6000L; t += 500L) hc.onFramePresented(t, true);
        assert hc.healthyDurationMs() == 5000L && hc.continuousHealthyDurationMs() == 5000L;
        hc.onSeek(6200L);
        assert hc.healthyDurationMs() == 5000L && hc.continuousHealthyDurationMs() == 0L;
        hc.onPauseOrStall(6500L);
        hc.onFramePresented(126500L, true);
        assert hc.healthyDurationMs() == 5000L && hc.continuousHealthyDurationMs() == 0L;

        System.out.println("RecoveryPolicyTest passed");
    }
}
