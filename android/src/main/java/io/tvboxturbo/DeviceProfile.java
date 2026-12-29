package io.tvboxturbo;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.Locale;

/**
 * Declarative device adaptation profile with automatic hardware detection
 * (MiBOX2 / Phicomm N1 API 25 & 28 / Generic Modern TV Box) and optional
 * runtime override from /sdcard/tvbox_turbo_profile.json.
 */
public final class DeviceProfile {
    private static final String TAG = "TvBoxTurbo";
    public static final String DEFAULT_OVERRIDE_PATH = "/sdcard/tvbox_turbo_profile.json";

    public final String id;
    public final boolean preferHttpDowngrade;
    public final boolean tls12Reliable;
    public final int connectTimeoutMs;
    public final int readTimeoutMs;
    public final int maxConnections;
    public final long hedgeWaitMs;
    public final double hedgeLowBps;

    public final int maxWorkers;
    public final int minConc;
    public final int maxConc;
    public final int initialConc;
    public final long minCapBytes;
    public final long maxCapBytes;
    public final long heapPressureUsedBytes;
    public final long heapPressureCapBytes;
    public final int targetBufferBaseSec;
    public final int targetBufferPerSpeedSec;
    public final int targetBufferMinSec;
    public final int targetBufferMaxSec;
    public final int chunkSizeBytes;
    public final int maxPoolChunks;
    public final int seekProtectBytes;

    public final int defaultDecode;
    public final float maxRenderTargetFps;
    public final float highSpeedThreshold;
    public final long startupGraceMs;
    public final int stallConfirmNormal;
    public final int stallConfirmHighSpeed;
    public final long glideTrimThresholdBytes;
    public final long glideTrimCooldownMs;
    public final boolean deepProbeOnMissingAudio;
    public final long deepProbeSizeBytes;
    public final long deepProbeAnalyzeUs;
    public final boolean preferTextureViewFor10Bit;
    public final int codecHealthCacheMaxEntries;
    public final long codecHealthCacheTtlMs;
    public final boolean turboSoftDecode;
    public final float turboSoftSkipNonRefSpeedThreshold;
    public final int turboSoftThreads;
    public final int turboSoftPictqSize;
    public final int turboSoftMaxFps;
    public final long speedSwitchDebounceMs;
    public final boolean boostNativeThreadPriority;

    private DeviceProfile(Builder b) {
        this.id = b.id;
        this.preferHttpDowngrade = b.preferHttpDowngrade;
        this.tls12Reliable = b.tls12Reliable;
        this.connectTimeoutMs = b.connectTimeoutMs;
        this.readTimeoutMs = b.readTimeoutMs;
        this.maxConnections = b.maxConnections;
        this.hedgeWaitMs = b.hedgeWaitMs;
        this.hedgeLowBps = b.hedgeLowBps;

        this.maxWorkers = b.maxWorkers;
        this.minConc = b.minConc;
        this.maxConc = b.maxConc;
        this.initialConc = b.initialConc;
        this.minCapBytes = b.minCapBytes;
        this.maxCapBytes = b.maxCapBytes;
        this.heapPressureUsedBytes = b.heapPressureUsedBytes;
        this.heapPressureCapBytes = b.heapPressureCapBytes;
        this.targetBufferBaseSec = b.targetBufferBaseSec;
        this.targetBufferPerSpeedSec = b.targetBufferPerSpeedSec;
        this.targetBufferMinSec = b.targetBufferMinSec;
        this.targetBufferMaxSec = b.targetBufferMaxSec;
        this.chunkSizeBytes = b.chunkSizeBytes;
        this.maxPoolChunks = b.maxPoolChunks;
        this.seekProtectBytes = b.seekProtectBytes;

        this.defaultDecode = b.defaultDecode;
        this.maxRenderTargetFps = b.maxRenderTargetFps;
        this.highSpeedThreshold = b.highSpeedThreshold;
        this.startupGraceMs = b.startupGraceMs;
        this.stallConfirmNormal = b.stallConfirmNormal;
        this.stallConfirmHighSpeed = b.stallConfirmHighSpeed;
        this.glideTrimThresholdBytes = b.glideTrimThresholdBytes;
        this.glideTrimCooldownMs = b.glideTrimCooldownMs;
        this.deepProbeOnMissingAudio = b.deepProbeOnMissingAudio;
        this.deepProbeSizeBytes = b.deepProbeSizeBytes;
        this.deepProbeAnalyzeUs = b.deepProbeAnalyzeUs;
        this.preferTextureViewFor10Bit = b.preferTextureViewFor10Bit;
        this.codecHealthCacheMaxEntries = b.codecHealthCacheMaxEntries;
        this.codecHealthCacheTtlMs = b.codecHealthCacheTtlMs;
        this.turboSoftDecode = b.turboSoftDecode;
        this.turboSoftSkipNonRefSpeedThreshold = b.turboSoftSkipNonRefSpeedThreshold;
        this.turboSoftThreads = b.turboSoftThreads;
        this.turboSoftPictqSize = b.turboSoftPictqSize;
        this.turboSoftMaxFps = b.turboSoftMaxFps;
        this.speedSwitchDebounceMs = b.speedSwitchDebounceMs;
        this.boostNativeThreadPriority = b.boostNativeThreadPriority;
    }

    public static DeviceProfile detect(Context context) {
        int sdk = Build.VERSION.SDK_INT;
        String model = safeLower(Build.MODEL);
        String device = safeLower(Build.DEVICE);
        String hardware = safeLower(Build.HARDWARE);
        String board = safeLower(Build.BOARD);
        long totalRamMB = queryRamMB(context);

        Builder b;
        boolean isPhicommN1 = model.contains("n1") || device.equals("p230") || device.equals("p231")
                || hardware.contains("s905d") || board.contains("p230");
        boolean isMiBox2 = model.contains("mibox2") || device.equals("dredd") || sdk <= 20;

        if (isMiBox2) {
            b = mibox2Api19();
        } else if (isPhicommN1 && sdk <= 26) {
            b = phicommN1Api25();
        } else if (isPhicommN1) {
            b = phicommN1Api28();
        } else if (sdk >= 29 && totalRamMB >= 3072L) {
            b = genericModern();
        } else if (sdk >= 27) {
            b = phicommN1Api28();
            b.id = "generic-api" + sdk;
        } else {
            b = phicommN1Api25();
            b.id = "generic-api" + sdk;
        }

        // Optional external JSON override generated by tools/detect_box.py
        File overrideFile = new File(DEFAULT_OVERRIDE_PATH);
        if (overrideFile.isFile()) {
            try {
                applyJsonOverride(b, overrideFile);
            } catch (Throwable e) {
                Log.w(TAG, "override profile ignored: " + e.getMessage());
            }
        }
        DeviceProfile profile = b.build();
        Log.i(TAG, "active profile=" + profile.id + " sdk=" + sdk + " ramMB=" + totalRamMB
                + " httpDowngrade=" + profile.preferHttpDowngrade + " capMB=" + (profile.minCapBytes / 1048576L)
                + ".." + (profile.maxCapBytes / 1048576L));
        return profile;
    }

    public int targetBufferSeconds(float speed) {
        float clampedSpeed = Math.max(0.5f, Math.min(4.0f, speed));
        int sec = Math.round(targetBufferBaseSec + targetBufferPerSpeedSec * clampedSpeed);
        if (sec < targetBufferMinSec) return targetBufferMinSec;
        if (sec > targetBufferMaxSec) return targetBufferMaxSec;
        return sec;
    }

    private static Builder mibox2Api19() {
        Builder b = new Builder("mibox2-api19");
        b.preferHttpDowngrade = true;
        b.tls12Reliable = false;
        b.connectTimeoutMs = 7000;
        b.readTimeoutMs = 12000;
        b.maxConnections = 18;
        b.hedgeWaitMs = 2500L;
        b.hedgeLowBps = 20480.0;
        b.maxWorkers = 8;
        b.minConc = 2;
        b.maxConc = 6;
        b.initialConc = 4;
        b.minCapBytes = 8L * 1024L * 1024L;
        b.maxCapBytes = 20L * 1024L * 1024L;
        b.heapPressureUsedBytes = 60L * 1024L * 1024L;
        b.heapPressureCapBytes = 8L * 1024L * 1024L;
        b.targetBufferBaseSec = 24;
        b.targetBufferPerSpeedSec = 12;
        b.targetBufferMinSec = 30;
        b.targetBufferMaxSec = 60;
        b.chunkSizeBytes = 32768;
        b.maxPoolChunks = 320;
        b.seekProtectBytes = 65536;
        b.maxRenderTargetFps = 60.0f;
        b.highSpeedThreshold = 1.75f;
        b.startupGraceMs = 2500L;
        b.stallConfirmNormal = 4;
        b.stallConfirmHighSpeed = 6;
        b.glideTrimThresholdBytes = 28L * 1024L * 1024L;
        b.glideTrimCooldownMs = 15000L;
        b.preferTextureViewFor10Bit = false;
        return b;
    }

    private static Builder phicommN1Api25() {
        Builder b = new Builder("phicomm-n1-api25");
        b.preferHttpDowngrade = false;
        b.tls12Reliable = true;
        b.connectTimeoutMs = 5000;
        b.readTimeoutMs = 10000;
        b.maxConnections = 24;
        b.hedgeWaitMs = 2000L;
        b.hedgeLowBps = 32768.0;
        b.maxWorkers = 10;
        b.minConc = 2;
        b.maxConc = 8;
        b.initialConc = 4;
        b.minCapBytes = 16L * 1024L * 1024L;
        b.maxCapBytes = 48L * 1024L * 1024L;
        b.heapPressureUsedBytes = 96L * 1024L * 1024L;
        b.heapPressureCapBytes = 16L * 1024L * 1024L;
        b.targetBufferBaseSec = 20;
        b.targetBufferPerSpeedSec = 10;
        b.targetBufferMinSec = 24;
        b.targetBufferMaxSec = 48;
        b.chunkSizeBytes = 32768;
        b.maxPoolChunks = 512;
        b.seekProtectBytes = 65536;
        b.maxRenderTargetFps = 60.0f;
        b.highSpeedThreshold = 2.0f;
        b.startupGraceMs = 2000L;
        b.stallConfirmNormal = 5;
        b.stallConfirmHighSpeed = 7;
        b.glideTrimThresholdBytes = 64L * 1024L * 1024L;
        b.glideTrimCooldownMs = 20000L;
        b.preferTextureViewFor10Bit = true;
        return b;
    }

    private static Builder phicommN1Api28() {
        Builder b = phicommN1Api25();
        b.id = "phicomm-n1-api28";
        b.hedgeWaitMs = 1800L;
        b.maxCapBytes = 56L * 1024L * 1024L;
        b.heapPressureUsedBytes = 110L * 1024L * 1024L;
        b.targetBufferMaxSec = 50;
        b.maxPoolChunks = 640;
        b.startupGraceMs = 1800L;
        b.glideTrimThresholdBytes = 72L * 1024L * 1024L;
        b.preferTextureViewFor10Bit = false;
        return b;
    }

    private static Builder genericModern() {
        Builder b = new Builder("generic-tvbox-modern");
        b.preferHttpDowngrade = false;
        b.tls12Reliable = true;
        b.connectTimeoutMs = 5000;
        b.readTimeoutMs = 10000;
        b.maxConnections = 24;
        b.hedgeWaitMs = 1800L;
        b.hedgeLowBps = 49152.0;
        b.maxWorkers = 8;
        b.minConc = 2;
        b.maxConc = 6;
        b.initialConc = 3;
        b.minCapBytes = 24L * 1024L * 1024L;
        b.maxCapBytes = 80L * 1024L * 1024L;
        b.heapPressureUsedBytes = 180L * 1024L * 1024L;
        b.heapPressureCapBytes = 24L * 1024L * 1024L;
        b.targetBufferBaseSec = 24;
        b.targetBufferPerSpeedSec = 12;
        b.targetBufferMinSec = 28;
        b.targetBufferMaxSec = 60;
        b.chunkSizeBytes = 65536;
        b.maxPoolChunks = 512;
        b.seekProtectBytes = 131072;
        b.maxRenderTargetFps = 60.0f;
        b.highSpeedThreshold = 2.0f;
        b.startupGraceMs = 1800L;
        b.stallConfirmNormal = 5;
        b.stallConfirmHighSpeed = 8;
        b.glideTrimThresholdBytes = 120L * 1024L * 1024L;
        b.glideTrimCooldownMs = 30000L;
        b.preferTextureViewFor10Bit = false;
        b.codecHealthCacheMaxEntries = 128;
        b.codecHealthCacheTtlMs = 14L * 86400L * 1000L;
        return b;
    }

    private static void applyJsonOverride(Builder b, File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        try {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        } finally {
            br.close();
        }
        JSONObject root = new JSONObject(sb.toString());
        if (root.has("id")) b.id = root.optString("id", b.id);

        JSONObject net = root.optJSONObject("network");
        if (net != null) {
            b.preferHttpDowngrade = net.optBoolean("preferHttpDowngrade", b.preferHttpDowngrade);
            b.tls12Reliable = net.optBoolean("tls12Reliable", b.tls12Reliable);
            b.connectTimeoutMs = net.optInt("connectTimeoutMs", b.connectTimeoutMs);
            b.readTimeoutMs = net.optInt("readTimeoutMs", b.readTimeoutMs);
            b.maxConnections = net.optInt("maxConnections", b.maxConnections);
            b.hedgeWaitMs = net.optLong("hedgeWaitMs", b.hedgeWaitMs);
            b.hedgeLowBps = net.optDouble("hedgeLowBps", b.hedgeLowBps);
        }

        JSONObject pf = root.optJSONObject("prefetch");
        if (pf != null) {
            b.maxWorkers = pf.optInt("maxWorkers", b.maxWorkers);
            b.minConc = pf.optInt("minConc", b.minConc);
            b.maxConc = pf.optInt("maxConc", b.maxConc);
            b.initialConc = pf.optInt("initialConc", b.initialConc);
            if (pf.has("minCapMB")) b.minCapBytes = pf.optLong("minCapMB") * 1048576L;
            if (pf.has("maxCapMB")) b.maxCapBytes = pf.optLong("maxCapMB") * 1048576L;
            if (pf.has("heapPressureUsedMB")) b.heapPressureUsedBytes = pf.optLong("heapPressureUsedMB") * 1048576L;
            if (pf.has("heapPressureCapMB")) b.heapPressureCapBytes = pf.optLong("heapPressureCapMB") * 1048576L;
            b.targetBufferBaseSec = pf.optInt("targetBufferBaseSec", b.targetBufferBaseSec);
            b.targetBufferPerSpeedSec = pf.optInt("targetBufferPerSpeedSec", b.targetBufferPerSpeedSec);
            b.targetBufferMinSec = pf.optInt("targetBufferMinSec", b.targetBufferMinSec);
            b.targetBufferMaxSec = pf.optInt("targetBufferMaxSec", b.targetBufferMaxSec);
            b.chunkSizeBytes = pf.optInt("chunkSizeBytes", b.chunkSizeBytes);
            b.maxPoolChunks = pf.optInt("maxPoolChunks", b.maxPoolChunks);
            b.seekProtectBytes = pf.optInt("seekProtectBytes", b.seekProtectBytes);
        }

        JSONObject dec = root.optJSONObject("decoder");
        if (dec != null) {
            b.defaultDecode = dec.optInt("defaultDecode", b.defaultDecode);
            b.maxRenderTargetFps = (float) dec.optDouble("maxRenderTargetFps", b.maxRenderTargetFps);
            b.highSpeedThreshold = (float) dec.optDouble("highSpeedThreshold", b.highSpeedThreshold);
            b.startupGraceMs = dec.optLong("startupGraceMs", b.startupGraceMs);
            b.stallConfirmNormal = dec.optInt("stallConfirmNormal", b.stallConfirmNormal);
            b.stallConfirmHighSpeed = dec.optInt("stallConfirmHighSpeed", b.stallConfirmHighSpeed);
            if (dec.has("glideTrimThresholdMB")) b.glideTrimThresholdBytes = dec.optLong("glideTrimThresholdMB") * 1048576L;
            b.glideTrimCooldownMs = dec.optLong("glideTrimCooldownMs", b.glideTrimCooldownMs);
            b.deepProbeOnMissingAudio = dec.optBoolean("deepProbeOnMissingAudio", b.deepProbeOnMissingAudio);
            b.deepProbeSizeBytes = dec.optLong("deepProbeSizeBytes", b.deepProbeSizeBytes);
            b.deepProbeAnalyzeUs = dec.optLong("deepProbeAnalyzeUs", b.deepProbeAnalyzeUs);
            b.preferTextureViewFor10Bit = dec.optBoolean("preferTextureViewFor10Bit", b.preferTextureViewFor10Bit);
            b.codecHealthCacheMaxEntries = dec.optInt("codecHealthCacheMaxEntries", b.codecHealthCacheMaxEntries);
            if (dec.has("codecHealthCacheTtlDays")) {
                b.codecHealthCacheTtlMs = dec.optLong("codecHealthCacheTtlDays") * 86400L * 1000L;
            }
            b.turboSoftDecode = dec.optBoolean("turboSoftDecode", b.turboSoftDecode);
            b.turboSoftSkipNonRefSpeedThreshold = (float) dec.optDouble(
                    "turboSoftSkipNonRefSpeedThreshold", b.turboSoftSkipNonRefSpeedThreshold);
            b.turboSoftThreads = dec.optInt("turboSoftThreads", b.turboSoftThreads);
            b.turboSoftPictqSize = dec.optInt("turboSoftPictqSize", b.turboSoftPictqSize);
            b.turboSoftMaxFps = dec.optInt("turboSoftMaxFps", b.turboSoftMaxFps);
            b.speedSwitchDebounceMs = dec.optLong("speedSwitchDebounceMs", b.speedSwitchDebounceMs);
            b.boostNativeThreadPriority = dec.optBoolean("boostNativeThreadPriority", b.boostNativeThreadPriority);
        }
    }

    private static long queryRamMB(Context context) {
        if (context == null) return 0L;
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 0L;
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return mi.totalMem / (1024L * 1024L);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static String safeLower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }

    private static final class Builder {
        String id;
        boolean preferHttpDowngrade;
        boolean tls12Reliable = true;
        int connectTimeoutMs = 5000;
        int readTimeoutMs = 10000;
        int maxConnections = 24;
        long hedgeWaitMs = 2000L;
        double hedgeLowBps = 32768.0;
        int maxWorkers = 10;
        int minConc = 2;
        int maxConc = 8;
        int initialConc = 4;
        long minCapBytes = 16L * 1048576L;
        long maxCapBytes = 48L * 1048576L;
        long heapPressureUsedBytes = 96L * 1048576L;
        long heapPressureCapBytes = 16L * 1048576L;
        int targetBufferBaseSec = 20;
        int targetBufferPerSpeedSec = 10;
        int targetBufferMinSec = 24;
        int targetBufferMaxSec = 48;
        int chunkSizeBytes = 32768;
        int maxPoolChunks = 512;
        int seekProtectBytes = 65536;
        int defaultDecode = 1;
        float maxRenderTargetFps = 60.0f;
        float highSpeedThreshold = 2.0f;
        long startupGraceMs = 2000L;
        int stallConfirmNormal = 5;
        int stallConfirmHighSpeed = 7;
        long glideTrimThresholdBytes = 64L * 1048576L;
        long glideTrimCooldownMs = 20000L;
        boolean deepProbeOnMissingAudio = true;
        long deepProbeSizeBytes = 2097152L;
        long deepProbeAnalyzeUs = 3000000L;
        boolean preferTextureViewFor10Bit = false;
        int codecHealthCacheMaxEntries = 64;
        long codecHealthCacheTtlMs = 7L * 86400L * 1000L;
        boolean turboSoftDecode = true;
        float turboSoftSkipNonRefSpeedThreshold = 2.5f;
        int turboSoftThreads = 6;
        int turboSoftPictqSize = 16;
        int turboSoftMaxFps = 60;
        long speedSwitchDebounceMs = 1500L;
        boolean boostNativeThreadPriority = true;

        Builder(String id) {
            this.id = id;
        }

        DeviceProfile build() {
            return new DeviceProfile(this);
        }
    }
}
