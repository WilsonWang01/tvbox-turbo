package io.tvboxturbo;

/**
 * Pure-logic policy engine for thermal hysteresis, smooth non-reference B-frame retention,
 * offscreen GPU micro-burst gating, and anti-panic presentation lead compensation.
 * Zero Android dependencies for fast JDK unit testing.
 *
 * <p><b>Reference-device warning:</b> Default constants ({@code 70..77C}, {@code kickTempMax=75},
 * Mali-450 {@code curPp/maxPp} 1-&gt;3 core heuristic, {@code 4K2K} cap) were calibrated on a
 * MiBOX2 (Android 4.4.2 / Cortex-A9 / Mali-450 / aml_thermal). When porting to other boxes/SoCs,
 * reuse the hysteresis and smooth-cap mechanism, but inspect the target device's thermal zones,
 * trip points, and GPU governor before reusing these numbers.
 */
public final class ThermalFramePolicy {
    public static final int TEMP_HOT = 75;          // Offscreen burst ceiling (5C below 80C trip 1)
    public static final int TEMP_CLIFF = 70;        // SoC thermal trip 0 reference
    public static final int TEMP_COOL_REARM = 71;   // Re-arm GPU burst (4C hysteresis)
    public static final int TEMP_ADAPT_MAX = 74;    // Legacy binary ceiling (thermalMode=0)
    public static final int TEMP_ADAPT_REARM = 69;  // Legacy binary re-arm (thermalMode=0)
    public static final int TEMP_SMOOTH_HARD = 77;  // Hard zero ceiling in smooth mode

    public static final int THERMAL_LEGACY_CLIFF = 0;
    public static final int THERMAL_SMOOTH = 1;

    public boolean hot;
    public boolean adaptHot;
    public boolean cliff;
    public boolean cap4k2k;
    public int kickAttempts;
    public int sustained3Pp;
    public long nextKickAtMs;
    public int lowPpStreak;
    public int keepPermille;
    public int goodKeepStreak;
    public int thermalCapPermille = 1000;
    public int lastTempC;

    public final int baseKeep;
    public final int maxKeep;
    public final boolean adaptiveKeep;
    public final int thermalMode;
    public final int kickTempMax;
    public final int kickTempRearm;

    public ThermalFramePolicy(int baseKeep, int maxKeep, boolean adaptiveKeep) {
        this(baseKeep, maxKeep, adaptiveKeep, THERMAL_SMOOTH, TEMP_HOT);
    }

    public ThermalFramePolicy(int baseKeep, int maxKeep, boolean adaptiveKeep, int thermalMode) {
        this(baseKeep, maxKeep, adaptiveKeep, thermalMode, TEMP_HOT);
    }

    public ThermalFramePolicy(int baseKeep, int maxKeep, boolean adaptiveKeep, int thermalMode, int kickTempMax) {
        this.baseKeep = Math.max(0, Math.min(1000, baseKeep));
        this.maxKeep = Math.max(this.baseKeep, Math.min(1000, maxKeep));
        this.adaptiveKeep = adaptiveKeep;
        this.thermalMode = (thermalMode == THERMAL_LEGACY_CLIFF) ? THERMAL_LEGACY_CLIFF : THERMAL_SMOOTH;
        this.kickTempMax = Math.max(60, Math.min(76, kickTempMax));
        this.kickTempRearm = this.kickTempMax - 4;
        this.keepPermille = adaptiveKeep ? 0 : this.baseKeep;
    }

    private static int updateSmoothCap(int prevCap, int tempC) {
        if (tempC <= 0) return prevCap;
        if (tempC >= TEMP_SMOOTH_HARD) return 0;
        if (tempC >= 76) return Math.min(prevCap > 200 ? 200 : prevCap, 200);
        if (tempC == 75) return prevCap >= 400 ? 400 : prevCap;
        if (tempC == 74) {
            if (prevCap > 600) return 600;
            if (prevCap < 400) return 400;
            return prevCap;
        }
        if (tempC == 73) return prevCap < 600 ? 600 : prevCap;
        return 1000;
    }

    public void updateSensors(int curPp, int maxPp, int tempC) {
        if (tempC > 0) lastTempC = tempC;
        cap4k2k = (maxPp >= 1 && maxPp < 3);
        if (tempC >= TEMP_CLIFF) {
            cliff = true;
        } else if (tempC > 0 && tempC <= TEMP_CLIFF - 3) {
            cliff = false;
        }
        if (tempC >= kickTempMax) {
            hot = true;
        } else if (tempC > 0 && tempC <= kickTempRearm) {
            hot = false;
        }
        if (thermalMode == THERMAL_LEGACY_CLIFF) {
            if (tempC >= TEMP_ADAPT_MAX) {
                adaptHot = true;
                thermalCapPermille = 0;
            } else if (tempC > 0 && tempC <= TEMP_ADAPT_REARM) {
                adaptHot = false;
                thermalCapPermille = 1000;
            }
        } else {
            thermalCapPermille = updateSmoothCap(thermalCapPermille, tempC);
            adaptHot = (thermalCapPermille == 0);
        }
        if (curPp >= 3) {
            lowPpStreak = 0;
            if (++sustained3Pp >= 4) {
                kickAttempts = 0;
            }
        } else if (curPp >= 1) {
            sustained3Pp = 0;
        }
    }

    public boolean shouldKickGpu(long nowMs, int curPp, int maxPp, int tempC, boolean eligible, boolean isStartup) {
        updateSensors(curPp, maxPp, tempC);
        if (!eligible || cap4k2k || maxPp <= 0 || hot || curPp < 1 || curPp >= 3 || tempC <= 0) {
            lowPpStreak = 0;
            return false;
        }
        if (nowMs < nextKickAtMs) return false;
        lowPpStreak++;
        int needed = isStartup ? 1 : 2;
        if (lowPpStreak < needed) return false;
        lowPpStreak = 0;
        kickAttempts++;
        long cooldown = (kickAttempts == 1) ? 10000L : (kickAttempts == 2 ? 20000L : 60000L);
        nextKickAtMs = nowMs + cooldown;
        return true;
    }

    public int updateKeep(int queueSize, int lateCount, int lockMs, int errMs, int curPp) {
        int cap = Math.min(maxKeep, thermalCapPermille);
        if (!adaptiveKeep) {
            keepPermille = Math.min(baseKeep, thermalCapPermille);
            return keepPermille;
        }
        if (cap <= 0 || curPp < 3) {
            goodKeepStreak = 0;
            keepPermille = 0;
            return keepPermille;
        }
        if (keepPermille > cap) {
            goodKeepStreak = 0;
            keepPermille = cap;
        }
        if (queueSize <= 6 || lateCount >= 8 || lockMs >= 18 || errMs < -120) {
            goodKeepStreak = 0;
            keepPermille = Math.max(0, keepPermille - 350);
            if (queueSize <= 3 || errMs < -200) keepPermille = 0;
            return keepPermille;
        }
        if (queueSize >= 12 && lateCount <= 4 && lockMs < 15 && errMs > -60) {
            if (++goodKeepStreak >= 2 && keepPermille < cap) {
                keepPermille = Math.min(cap, keepPermille + 200);
                goodKeepStreak = 0;
            }
        } else {
            goodKeepStreak = 0;
        }
        return keepPermille;
    }

    public boolean isThermallyCapped() {
        int target = adaptiveKeep ? maxKeep : baseKeep;
        return thermalCapPermille < target;
    }

    public void onSeek() {
        keepPermille = adaptiveKeep ? 0 : Math.min(baseKeep, thermalCapPermille);
        goodKeepStreak = 0;
        lowPpStreak = 0;
    }

    public static double clampLead(double prevComp, double avgLockMs, int queueSize) {
        double want = Math.max(0.0, Math.min(48.0, (avgLockMs - 14.0) * 3.0));
        if (queueSize < 6) want = Math.min(want, 12.0);
        double delta = want - prevComp;
        if (delta > 1.5) delta = 1.5;
        else if (delta < -2.5) delta = -2.5;
        return prevComp + delta;
    }
}
