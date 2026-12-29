package io.tvboxturbo;

import android.util.Log;

/**
 * Pure-metric adaptive decoder state machine (profile-driven).
 *
 * Rules:
 * - No portrait/landscape hardcoding and no domain hardcoding.
 * - Hardware decode first; only switches to temp software decode on sustained
 *   real frame collapse / A-V desync / decoder deadlock.
 * - High-speed playback (>= profile.highSpeedThreshold) never trips on drop_frame_rate
 *   alone when decode throughput (vdps) and A/V sync remain healthy.
 * - Verifies software decode actually improves fluency before persisting to CodecHealthCache.
 * - Triggers deep probe reopen when audio track is missing/unselected (fixes silent HLS).
 */
public final class TurboEngineTune {
    private static final String TAG = "TvBoxTurboTune";
    private static final long SWITCH_TIMEOUT_MS = 8000L;
    private static final long SOFT_WARMUP_MS = 2000L;
    private static final long AUDIO_ZERO_RATE_CONFIRM_MS = 2200L;
    private static final long FIRST_PROBE_SIZE_BYTES = 1024L * 1024L;
    private static final long FIRST_PROBE_ANALYZE_US = 1500L * 1000L;
    private static final long VDEC_MEDIACODEC = 2L;

    public enum State {
        HARD_MONITORING,
        SWITCHING_TO_SOFT,
        SOFT_VERIFYING,
        SOFT_LOCKED,
        HARD_FALLBACK_LOCKED,
        USER_LOCKED
    }

    private final DeviceProfile profile;
    private final CodecHealthCache healthCache;
    private final TurboPlayerAdapter adapter;

    private State state = State.HARD_MONITORING;
    private String lastUrl = "";
    private String healthKey = "";
    private int lastKnownDecode = -1;
    private int deepProbeTier = 0; // 0=none, 1=1MB/1.5s, 2=profile max (e.g. 2MB/3s)
    private boolean audioZeroRateSuspect = false;
    private long audioZeroRateWall = 0L;
    private float lastSpeed = 1.0f;
    private float lastCacheCheckedSpeed = -1f;
    private float pendingRestoreSpeed = -1f;
    private long urlStartWall = 0L;
    private long lastChangeWall = 0L;
    private long lastPosMs = -1L;
    private boolean needPostBufferGrace = false;
    private long lastTrimWall = 0L;
    private long switchIssuedWall = 0L;
    private float switchSpeed = 1.0f;
    private int badStreak = 0;
    private int currentSoftSkipFrame = -1; // -1=native/hard, 0=full-frame turbo soft, 8=nonref B-skip
    private int softFullBadStreak = 0;
    private long lastSpeedChangeWall = 0L;
    private long lastTurboUpgradeWall = 0L;
    private long lastThreadBoostWall = 0L;
    private long hardFallbackEnteredWall = 0L;
    private int hardFallbackCollapseStreak = 0;
    private int hardFallbackRetries = 0;

    private float baseVfps = -1f;
    private float prevAbsDiff = -1f;
    private long verifyEnteredWall = 0L;
    private long verifyStartWall = 0L;
    private boolean verifyFirstFrameSeen = false;
    private int verifySamples = 0;
    private float verifyVfpsSum = 0f;
    private float verifyLastAvDiff = 0f;
    private float verifyLastDfr = 0f;

    public TurboEngineTune(DeviceProfile profile, CodecHealthCache healthCache, TurboPlayerAdapter adapter) {
        this.profile = profile;
        this.healthCache = healthCache;
        this.adapter = adapter;
    }

    public State state() {
        return state;
    }

    public void onTick(TurboPlayerAdapter.Metrics m, long nowMs) {
        if (m == null || m.realMediaUrl == null || m.realMediaUrl.length() == 0) return;

        if (!m.realMediaUrl.equals(lastUrl)) {
            boolean wasTempSoft = lastUrl.length() > 0 && m.currentDecode != m.defaultDecode && state != State.USER_LOCKED;
            resetForNewUrl(m, nowMs);
            maybeTrimImageMemory(nowMs);
            if (wasTempSoft || (m.currentDecode != m.defaultDecode && m.defaultDecode == 1)) {
                adapter.switchDecode(m.defaultDecode, m.positionMs > 2000L ? m.positionMs : 0L);
                return;
            }
        }

        // Reconcile decode transitions vs user manual toggle
        if (lastKnownDecode != -1 && m.currentDecode != lastKnownDecode) {
            audioZeroRateSuspect = false;
            audioZeroRateWall = 0L;
            prevAbsDiff = -1f;
            if (state == State.SWITCHING_TO_SOFT && m.currentDecode == 0) {
                state = State.SOFT_VERIFYING;
                resetVerify(nowMs);
                Log.i(TAG, "SWITCHING_TO_SOFT -> SOFT_VERIFYING key=" + healthKey + " spd=" + switchSpeed);
            } else {
                // External/manual decode switch: always allow deep-probe audio check on new decoder
                deepProbeTier = 0;
                currentSoftSkipFrame = -1;
                softFullBadStreak = 0;
                lastSpeedChangeWall = nowMs;
                state = State.USER_LOCKED;
                Log.i(TAG, "user decode switch -> USER_LOCKED (audio check reset)");
            }
        }
        lastKnownDecode = m.currentDecode;

        if (state == State.SWITCHING_TO_SOFT && nowMs - switchIssuedWall > SWITCH_TIMEOUT_MS) {
            state = (m.currentDecode == 0) ? State.SOFT_VERIFYING : State.HARD_FALLBACK_LOCKED;
            if (state == State.SOFT_VERIFYING) resetVerify(nowMs);
        }

        if (pendingRestoreSpeed > 0.1f && state != State.SWITCHING_TO_SOFT && m.playing) {
            if (Math.abs(m.speed - pendingRestoreSpeed) > 0.05f) {
                // Restore only if player reset back to default 1.0x; keep user's newer speed choice otherwise.
                if (Math.abs(m.speed - 1.0f) < 0.02f) {
                    adapter.setSpeed(pendingRestoreSpeed);
                    m.speed = pendingRestoreSpeed;
                    lastSpeed = m.speed;
                } else {
                    Log.i(TAG, "skip speed restore " + pendingRestoreSpeed + " -> keep user speed=" + m.speed);
                    lastSpeed = m.speed;
                    lastSpeedChangeWall = nowMs;
                }
            }
            pendingRestoreSpeed = -1f;
        }

        if (!m.playing || m.width <= 0 || m.height <= 0) return;
        if (state == State.SWITCHING_TO_SOFT) return;

        if (healthKey.length() == 0) {
            healthKey = CodecHealthCache.buildKey(m.realMediaUrl, m.width, m.height);
        }

        // Fix silent playback ALWAYS (including USER_LOCKED / SOFT_LOCKED / HARD_FALLBACK_LOCKED)
        // when small probesize misses audio past 128KB or parses PMT with sample_rate=0.
        boolean audioBroken = profile.deepProbeOnMissingAudio
                && (m.audioStreamIndex != -99)
                && (m.audioStreamIndex == -1 || m.audioSelected == -1L);
        if (deepProbeTier < 2 && audioBroken) {
            triggerDeepProbeReopen(m, nowMs, deepProbeTier + 1, "missing audio idx=" + m.audioStreamIndex + " sel=" + m.audioSelected);
            return;
        }
        if (profile.deepProbeOnMissingAudio && deepProbeTier == 0
                && m.audioStreamIndex >= 0 && m.audioSampleRate == 0) {
            if (!audioZeroRateSuspect) {
                audioZeroRateSuspect = true;
                audioZeroRateWall = nowMs;
            } else if (m.audioCacheMs > 0L) {
                audioZeroRateSuspect = false;
            } else if (nowMs - audioZeroRateWall >= AUDIO_ZERO_RATE_CONFIRM_MS && m.videoCacheMs >= 1500L) {
                audioZeroRateSuspect = false;
                triggerDeepProbeReopen(m, nowMs, 1, "sample_rate=0 & audioCacheMs=0 (vcd=" + m.videoCacheMs + ")");
                return;
            }
        } else {
            audioZeroRateSuspect = false;
        }

        // Track speed change (with fine step) for turbo soft-decode debounce and reset streak on big step/seek
        if (Math.abs(m.speed - lastSpeed) >= 0.05f) {
            boolean bigStep = Math.abs(m.speed - lastSpeed) >= 0.15f;
            lastSpeed = m.speed;
            lastSpeedChangeWall = nowMs;
            if (bigStep) {
                lastChangeWall = nowMs;
                badStreak = 0;
                prevAbsDiff = -1f;
            }
        } else if (lastPosMs >= 0L && (m.positionMs < lastPosMs - 2500L || m.positionMs > lastPosMs + 6000L)) {
            lastChangeWall = nowMs;
            badStreak = 0;
            prevAbsDiff = -1f;
        }
        lastPosMs = m.positionMs;

        if (profile.boostNativeThreadPriority && nowMs - lastThreadBoostWall >= 10000L) {
            lastThreadBoostWall = nowMs;
            boostNativePlaybackThreads();
        }

        // Unlock HARD_FALLBACK_LOCKED when user moves to a different speed tier
        // OR if hardware decode collapses catastrophically after cooldown (never deadlock at 4fps).
        if (state == State.HARD_FALLBACK_LOCKED) {
            if (Math.abs(m.speed - switchSpeed) >= 0.4f) {
                Log.i(TAG, "unlock HARD_FALLBACK_LOCKED on speed change " + switchSpeed + "->" + m.speed);
                state = State.HARD_MONITORING;
                badStreak = 0;
                hardFallbackCollapseStreak = 0;
                hardFallbackRetries = 0;
                lastCacheCheckedSpeed = -1f;
                prevAbsDiff = -1f;
            } else if (hardFallbackRetries < 3
                    && nowMs - hardFallbackEnteredWall >= 15000L
                    && m.videoCacheMs >= 5000L && m.outputFps > 0f && m.outputFps < 10.0f
                    && Math.abs(m.avDiffSec) >= 3.0f) {
                hardFallbackCollapseStreak++;
                if (hardFallbackCollapseStreak >= 3) {
                    hardFallbackRetries++;
                    Log.i(TAG, "unlock HARD_FALLBACK_LOCKED on severe collapse #" + hardFallbackRetries
                            + " vfps=" + m.outputFps + " diff=" + m.avDiffSec + " spd=" + m.speed);
                    state = State.HARD_MONITORING;
                    badStreak = 0;
                    hardFallbackCollapseStreak = 0;
                    lastCacheCheckedSpeed = -1f;
                    prevAbsDiff = -1f;
                }
            } else if (hardFallbackCollapseStreak > 0) {
                hardFallbackCollapseStreak--;
            }
        }

        // Turbo soft-decode manager: full-frame (sf=0) first to avoid B-frame judder;
        // escalate to AVDISCARD_NONREF (sf=8) when speed >= profile threshold or measured sf=0 stalls.
        if (profile.turboSoftDecode && m.currentDecode == 0
                && (state == State.SOFT_LOCKED || state == State.USER_LOCKED)) {
            if (maybeAdjustTurboSoft(m, nowMs)) return;
        } else {
            softFullBadStreak = 0;
        }

        if (state == State.USER_LOCKED || state == State.SOFT_LOCKED || state == State.HARD_FALLBACK_LOCKED) {
            return;
        }

        if (state == State.HARD_MONITORING && m.currentDecode == 1) {
            handleHardMonitoring(m, nowMs);
        } else if (state == State.SOFT_VERIFYING && m.currentDecode == 0) {
            handleSoftVerifying(m, nowMs);
        }
    }

    private boolean maybeAdjustTurboSoft(TurboPlayerAdapter.Metrics m, long nowMs) {
        float baseSrcFps = m.srcFps > 0f ? m.srcFps : 24.0f;
        float skipThr = profile.turboSoftSkipNonRefSpeedThreshold;
        if (currentSoftSkipFrame == TurboPlayerAdapter.SKIP_FRAME_DEFAULT
                && m.speed >= profile.highSpeedThreshold && m.speed < skipThr
                && nowMs - lastChangeWall >= profile.startupGraceMs
                && m.videoCacheMs >= 2000L && m.audioCacheMs >= 1000L) {
            float absDiff = Math.abs(m.avDiffSec);
            boolean sf0Starved = (m.decodeFps > 0f && m.decodeFps < baseSrcFps * m.speed * 0.85f && absDiff >= 0.45f)
                    || (m.outputFps > 0f && m.outputFps < 19.0f && absDiff >= 0.55f);
            if (sf0Starved) {
                softFullBadStreak++;
            } else if (softFullBadStreak > 0) {
                softFullBadStreak--;
            }
        } else {
            softFullBadStreak = 0;
        }

        if (nowMs - lastSpeedChangeWall < profile.speedSwitchDebounceMs || nowMs - lastTurboUpgradeWall <= 5000L) {
            return false;
        }
        int wantSkip = currentSoftSkipFrame;
        boolean needInitialTurbo = (currentSoftSkipFrame == -1 && m.speed >= 1.5f);
        if (needInitialTurbo) {
            wantSkip = (m.speed >= skipThr)
                    ? TurboPlayerAdapter.SKIP_FRAME_NONREF
                    : TurboPlayerAdapter.SKIP_FRAME_DEFAULT;
        } else if (currentSoftSkipFrame == TurboPlayerAdapter.SKIP_FRAME_DEFAULT
                && (m.speed >= skipThr || softFullBadStreak >= 3)) {
            wantSkip = TurboPlayerAdapter.SKIP_FRAME_NONREF;
        } else if (currentSoftSkipFrame > TurboPlayerAdapter.SKIP_FRAME_DEFAULT
                && m.speed <= profile.highSpeedThreshold) {
            wantSkip = TurboPlayerAdapter.SKIP_FRAME_DEFAULT;
        }
        if (!needInitialTurbo && (currentSoftSkipFrame == -1 || wantSkip == currentSoftSkipFrame)) {
            return false;
        }
        lastTurboUpgradeWall = nowMs;
        softFullBadStreak = 0;
        if (deepProbeTier < 1) deepProbeTier = 1;
        pendingRestoreSpeed = m.speed;
        lastChangeWall = nowMs;
        currentSoftSkipFrame = wantSkip;
        long probeSize = Math.min(FIRST_PROBE_SIZE_BYTES, profile.deepProbeSizeBytes);
        long analyzeUs = Math.min(FIRST_PROBE_ANALYZE_US, profile.deepProbeAnalyzeUs);
        Log.i(TAG, "turboSoft skip_frame adjust -> " + wantSkip + " spd=" + m.speed + " init=" + needInitialTurbo);
        adapter.reopenWithOptions(0, probeSize, analyzeUs, m.positionMs, m.speed, wantSkip);
        return true;
    }

    private void handleHardMonitoring(TurboPlayerAdapter.Metrics m, long nowMs) {
        if (healthKey.length() > 0 && Math.abs(m.speed - lastCacheCheckedSpeed) >= 0.15f) {
            lastCacheCheckedSpeed = m.speed;
            if (healthCache.shouldStartInSoft(healthKey, m.speed)) {
                Log.i(TAG, "health cache hit -> soft decode key=" + healthKey + " spd=" + m.speed);
                issueSoftSwitch(m, nowMs, -1f);
                return;
            }
        }

        if (nowMs - lastChangeWall < profile.startupGraceMs || nowMs - urlStartWall < profile.startupGraceMs) {
            badStreak = 0;
            return;
        }
        if (m.nativeVdecId != VDEC_MEDIACODEC) return;

        boolean bufferHealthy = (m.videoCacheMs >= 2000L && m.audioCacheMs >= 1000L) || (m.videoCacheMs >= 10000L);
        if (!bufferHealthy) {
            badStreak = 0;
            needPostBufferGrace = true;
            return;
        }
        if (needPostBufferGrace) {
            needPostBufferGrace = false;
            float preAbsDiff = Math.abs(m.avDiffSec);
            if (!(preAbsDiff >= 3.0f && m.outputFps > 0f && m.outputFps < 10.0f)) {
                lastChangeWall = nowMs;
                badStreak = 0;
                return;
            }
        }

        float baseSrcFps = m.srcFps > 0f ? m.srcFps : 24.0f;
        float renderTargetFps = Math.min(profile.maxRenderTargetFps, baseSrcFps * m.speed);
        boolean highSpeed = m.speed >= profile.highSpeedThreshold;
        float absDiff = Math.abs(m.avDiffSec);

        // Healthy hardware decode throughput fast-path: ignore high-speed frame pacing drops
        boolean decoderHealthy = (m.decodeFps > 0f && m.decodeFps >= Math.min(45.0f, baseSrcFps * m.speed * 0.65f))
                && absDiff < 0.8f
                && m.outputFps >= (highSpeed ? 14.0f : 16.0f);
        if (decoderHealthy) {
            if (badStreak > 0) badStreak--;
            return;
        }

        boolean severeCollapse = (m.outputFps > 0f && m.outputFps < Math.min(10.0f, renderTargetFps * 0.35f))
                && (absDiff >= 0.8f || (!highSpeed && m.dropFrameRate >= 0.35f));
        boolean sustainedDrop = highSpeed
                ? ((m.outputFps > 0f && m.outputFps < 14.0f && absDiff >= 1.2f) || (absDiff >= 2.0f && m.outputFps < 22.0f))
                : ((m.outputFps > 0f && m.outputFps < renderTargetFps * 0.50f) && (m.dropFrameRate >= 0.40f || absDiff >= 1.0f));
        boolean decoderDeadlock = (m.videoCacheMs >= 10000L && m.audioCacheMs <= 200L && absDiff >= 1.0f);
        boolean hardThroughputWall = highSpeed && m.decodeFps > 0f
                && (baseSrcFps * m.speed > m.decodeFps * 1.15f) && absDiff >= 0.45f;
        int needed = hardThroughputWall ? 2 : (highSpeed ? profile.stallConfirmHighSpeed : profile.stallConfirmNormal);

        // Do not accumulate stall streaks while A/V diff is actively converging (e.g. 5.0x -> 1.0x)
        boolean converging = (prevAbsDiff >= 0f && absDiff < prevAbsDiff - 0.15f);
        prevAbsDiff = absDiff;
        if (converging) {
            if (badStreak > 0) badStreak--;
            return;
        }

        if (severeCollapse || sustainedDrop || decoderDeadlock || hardThroughputWall) {
            badStreak++;
            if (badStreak >= needed) {
                Log.i(TAG, "metric stall -> temp soft key=" + healthKey + " vfps=" + m.outputFps
                        + " dfr=" + m.dropFrameRate + " avdiff=" + m.avDiffSec + " spd=" + m.speed);
                issueSoftSwitch(m, nowMs, m.outputFps);
            }
        } else if (badStreak > 0) {
            badStreak--;
        }
    }

    private void handleSoftVerifying(TurboPlayerAdapter.Metrics m, long nowMs) {
        if (!verifyFirstFrameSeen) {
            if (m.outputFps > 0f) {
                verifyFirstFrameSeen = true;
                verifyStartWall = nowMs;
            } else if (nowMs - verifyEnteredWall < 20000L) {
                return;
            } else {
                // Never decoded a sampled frame within 20s (network/startup stall):
                // keep SOFT_LOCKED without deleting cache or thrashing back to hard decode.
                state = State.SOFT_LOCKED;
                Log.i(TAG, "SOFT_VERIFY startup/network timeout (no samples) -> keep SOFT_LOCKED key=" + healthKey);
                return;
            }
        }
        if (nowMs - verifyStartWall < SOFT_WARMUP_MS) return;
        boolean bufOk = (m.videoCacheMs >= 1000L) || (m.videoCacheMs >= 500L && m.audioCacheMs >= 500L);
        if (m.outputFps > 0f && bufOk) {
            verifySamples++;
            verifyVfpsSum += m.outputFps;
            verifyLastAvDiff = Math.abs(m.avDiffSec);
            verifyLastDfr = m.dropFrameRate;
        }
        long elapsed = nowMs - verifyStartWall;
        if (verifySamples < 4 && elapsed < 6000L) return;
        if (verifySamples == 0) {
            if (elapsed < 20000L) return;
            state = State.SOFT_LOCKED;
            Log.i(TAG, "SOFT_VERIFY 0-sample timeout -> keep SOFT_LOCKED key=" + healthKey);
            return;
        }

        float avgVfps = verifySamples > 0 ? (verifyVfpsSum / verifySamples) : m.outputFps;
        boolean improved = (baseVfps < 0f && avgVfps >= 15.0f && verifyLastAvDiff < 0.8f)
                || (baseVfps >= 0f && avgVfps >= baseVfps + 4.0f && verifyLastAvDiff < 0.8f)
                || (verifyLastDfr < 0.15f && avgVfps >= 16.0f);

        if (improved) {
            state = State.SOFT_LOCKED;
            if (healthKey.length() > 0) healthCache.record(healthKey, switchSpeed);
            Log.i(TAG, "SOFT_VERIFY PASS -> SOFT_LOCKED avgVfps=" + avgVfps + " base=" + baseVfps);
        } else if (profile.turboSoftDecode && currentSoftSkipFrame == TurboPlayerAdapter.SKIP_FRAME_DEFAULT
                && switchSpeed >= profile.highSpeedThreshold) {
            // Escalate full-frame turbo soft decode to non-ref B-frame skip before reverting to hard decode
            resetVerify(nowMs);
            currentSoftSkipFrame = TurboPlayerAdapter.SKIP_FRAME_NONREF;
            pendingRestoreSpeed = switchSpeed;
            long probeSize = Math.min(FIRST_PROBE_SIZE_BYTES, profile.deepProbeSizeBytes);
            long analyzeUs = Math.min(FIRST_PROBE_ANALYZE_US, profile.deepProbeAnalyzeUs);
            Log.i(TAG, "SOFT_VERIFY sf=0 weak -> escalate sf=8 avgVfps=" + avgVfps + " spd=" + switchSpeed);
            adapter.reopenWithOptions(0, probeSize, analyzeUs, m.positionMs, switchSpeed,
                    TurboPlayerAdapter.SKIP_FRAME_NONREF);
        } else {
            state = State.HARD_FALLBACK_LOCKED;
            hardFallbackEnteredWall = nowMs;
            hardFallbackCollapseStreak = 0;
            currentSoftSkipFrame = -1;
            if (healthKey.length() > 0 && healthCache.covers(healthKey, switchSpeed)) {
                healthCache.invalidate(healthKey);
            }
            Log.i(TAG, "SOFT_VERIFY FAIL -> HARD_FALLBACK_LOCKED avgVfps=" + avgVfps + " base=" + baseVfps);
            adapter.switchDecode(1, m.positionMs);
        }
    }

    private void triggerDeepProbeReopen(TurboPlayerAdapter.Metrics m, long nowMs, int nextTier, String reason) {
        deepProbeTier = nextTier;
        audioZeroRateSuspect = false;
        pendingRestoreSpeed = m.speed;
        lastChangeWall = nowMs;
        badStreak = 0;
        long probeSize = (nextTier == 1)
                ? Math.min(FIRST_PROBE_SIZE_BYTES, profile.deepProbeSizeBytes)
                : profile.deepProbeSizeBytes;
        long analyzeUs = (nextTier == 1)
                ? Math.min(FIRST_PROBE_ANALYZE_US, profile.deepProbeAnalyzeUs)
                : profile.deepProbeAnalyzeUs;
        int targetDecode = m.currentDecode;
        if (m.currentDecode == 1 && state == State.HARD_MONITORING && healthKey.length() > 0
                && healthCache.shouldStartInSoft(healthKey, m.speed)) {
            targetDecode = 0;
            baseVfps = -1f;
            switchSpeed = m.speed;
            state = State.SWITCHING_TO_SOFT;
            switchIssuedWall = nowMs;
            int wantSkip = preferredSoftSkip(m.speed);
            currentSoftSkipFrame = wantSkip;
            Log.i(TAG, "merge deep probe + health cache soft key=" + healthKey + " tier=" + nextTier + " reason=" + reason);
            adapter.reopenWithOptions(0, probeSize, analyzeUs, m.positionMs, m.speed, wantSkip);
            return;
        }
        Log.i(TAG, "deep probe reopen tier=" + nextTier + " probeBytes=" + probeSize + " reason=" + reason);
        if (targetDecode == 0 && profile.turboSoftDecode) {
            int wantSkip = preferredSoftSkip(m.speed);
            currentSoftSkipFrame = wantSkip;
            adapter.reopenWithOptions(0, probeSize, analyzeUs, m.positionMs, m.speed, wantSkip);
        } else {
            adapter.reopenWithDeepProbe(probeSize, analyzeUs, m.positionMs, m.speed);
        }
    }

    private int preferredSoftSkip(float speed) {
        if (!profile.turboSoftDecode) return TurboPlayerAdapter.SKIP_FRAME_DEFAULT;
        return (speed >= profile.turboSoftSkipNonRefSpeedThreshold)
                ? TurboPlayerAdapter.SKIP_FRAME_NONREF
                : TurboPlayerAdapter.SKIP_FRAME_DEFAULT;
    }

    private void issueSoftSwitch(TurboPlayerAdapter.Metrics m, long nowMs, float prevVfps) {
        baseVfps = prevVfps;
        switchSpeed = m.speed;
        pendingRestoreSpeed = m.speed;
        state = State.SWITCHING_TO_SOFT;
        switchIssuedWall = nowMs;
        badStreak = 0;
        if (deepProbeTier < 1) deepProbeTier = 1;
        long probeSize = (deepProbeTier == 1)
                ? Math.min(FIRST_PROBE_SIZE_BYTES, profile.deepProbeSizeBytes)
                : profile.deepProbeSizeBytes;
        long analyzeUs = (deepProbeTier == 1)
                ? Math.min(FIRST_PROBE_ANALYZE_US, profile.deepProbeAnalyzeUs)
                : profile.deepProbeAnalyzeUs;
        int wantSkip = preferredSoftSkip(m.speed);
        currentSoftSkipFrame = wantSkip;
        adapter.reopenWithOptions(0, probeSize, analyzeUs, m.positionMs, m.speed, wantSkip);
    }

    private void resetForNewUrl(TurboPlayerAdapter.Metrics m, long nowMs) {
        lastUrl = m.realMediaUrl;
        healthKey = "";
        deepProbeTier = 0;
        audioZeroRateSuspect = false;
        audioZeroRateWall = 0L;
        lastSpeed = m.speed;
        lastCacheCheckedSpeed = -1f;
        pendingRestoreSpeed = -1f;
        urlStartWall = nowMs;
        lastChangeWall = nowMs;
        lastSpeedChangeWall = nowMs;
        lastPosMs = m.positionMs;
        needPostBufferGrace = false;
        badStreak = 0;
        currentSoftSkipFrame = -1;
        softFullBadStreak = 0;
        lastTurboUpgradeWall = 0L;
        hardFallbackEnteredWall = 0L;
        hardFallbackCollapseStreak = 0;
        hardFallbackRetries = 0;
        lastKnownDecode = m.currentDecode;
        baseVfps = -1f;
        resetVerify(nowMs);
        state = (m.defaultDecode == 1) ? State.HARD_MONITORING : State.USER_LOCKED;
    }

    private void resetVerify(long nowMs) {
        verifyEnteredWall = nowMs;
        verifyStartWall = nowMs;
        verifyFirstFrameSeen = false;
        verifySamples = 0;
        verifyVfpsSum = 0f;
        verifyLastAvDiff = 0f;
        verifyLastDfr = 0f;
    }

    /**
     * Raises in-process native playback thread priorities (no root required on Android)
     * so audio clock, video render, and parallel decode threads avoid background preemption.
     */
    public static int boostNativePlaybackThreads() {
        java.io.File taskDir = new java.io.File("/proc/self/task");
        java.io.File[] entries = taskDir.listFiles();
        if (entries == null) return 0;
        int boosted = 0;
        for (int i = 0; i < entries.length; i++) {
            int tid;
            try {
                tid = Integer.parseInt(entries[i].getName());
            } catch (Throwable ignored) {
                continue;
            }
            String comm = readSingleLine(new java.io.File(entries[i], "comm"));
            int target = Integer.MIN_VALUE;
            if ("ff_vout".equals(comm)) {
                target = -10;
            } else if ("ff_aout_android".equals(comm) || "ff_audio_dec".equals(comm)) {
                target = -12;
            } else if ("ff_read".equals(comm) || "ff_video_dec".equals(comm)) {
                target = -8;
            } else if (comm.startsWith("living-ts-")) {
                target = 0;
            }
            if (target == Integer.MIN_VALUE) continue;
            try {
                if (android.os.Process.getThreadPriority(tid) > target) {
                    try {
                        android.os.Process.setThreadPriority(tid, target);
                    } catch (Throwable retry) {
                        if (target < -8) {
                            android.os.Process.setThreadPriority(tid, -8);
                        } else {
                            continue;
                        }
                    }
                    boosted++;
                }
            } catch (Throwable ignored) {}
        }
        return boosted;
    }

    private static String readSingleLine(java.io.File f) {
        java.io.BufferedReader br = null;
        try {
            br = new java.io.BufferedReader(new java.io.FileReader(f));
            String s = br.readLine();
            return s != null ? s.trim() : "";
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void maybeTrimImageMemory(long nowMs) {
        if (nowMs - lastTrimWall < profile.glideTrimCooldownMs) return;
        Runtime rt = Runtime.getRuntime();
        long used = rt.totalMemory() - rt.freeMemory();
        if (used >= profile.glideTrimThresholdBytes) {
            lastTrimWall = nowMs;
            adapter.onTrimImageMemory();
        }
    }
}
