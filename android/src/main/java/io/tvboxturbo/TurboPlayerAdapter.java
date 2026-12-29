package io.tvboxturbo;

/**
 * Host player abstraction so TurboEngineTune can integrate with FongMi TVBox,
 * custom IjkMediaPlayer wrappers, or any Android TV video shell without hardcoupling.
 */
public interface TurboPlayerAdapter {
    /** Full-frame FFmpeg skip_frame value (best smoothness; no B-frame judder). */
    int SKIP_FRAME_DEFAULT = 0;
    /** Skip non-reference frames (AVDISCARD_NONREF) for ultra-high speed software decode. */
    int SKIP_FRAME_NONREF = 8;
    /** Planar I420 overlay FourCC (matches FFmpeg YUV420P output directly; avoids U/V swap & RV32 overhead). */
    int OVERLAY_I420 = 0x30323449;
    /** Planar YV12 overlay FourCC (fallback when I420 is unsupported; ~62.5% less bandwidth than RV32). */
    int OVERLAY_YV12 = 0x32315659;

    /** Snapshot of current native playback metrics (IjkMediaPlayer properties). */
    final class Metrics {
        public String realMediaUrl = "";
        public int width;
        public int height;
        public float srcFps = 24.0f;
        public float speed = 1.0f;
        public long positionMs;
        public boolean playing;
        /** 1 = MediaCodec hardware decode, 0 = FFmpeg software decode */
        public int currentDecode = 1;
        public int defaultDecode = 1;
        /** Native decoder id (e.g. 2 = MediaCodec on IjkMediaPlayer) */
        public long nativeVdecId;
        public float decodeFps;      // PROP 10001 vdps
        public float outputFps;      // PROP 10002 vfps
        public float avDiffSec;      // PROP 10005 avdiff
        public float dropFrameRate;  // PROP 10007 drop_frame_rate
        public long videoCacheMs;    // PROP 20005 vcd
        public long audioCacheMs;    // PROP 20006 acd
        /** -99 unknown, -1 missing audio track, >=0 valid audio stream index */
        public int audioStreamIndex = -99;
        /** -1 unselected audio track, >=0 selected */
        public long audioSelected = -99L;
        /** -1 unknown/not populated, 0 parsed as 0 Hz (possible truncated probe), >0 valid Hz */
        public int audioSampleRate = -1;
    }

    /**
     * Switch decoder mode (0=soft, 1=hard) and seek back to positionMs.
     * Implementations should reopen with deepProbe enabled (never falling back to 128KB default
     * probesize), preserve the cached segment window around positionMs during probe reads of
     * segment 0/1, and avoid writing user shared_prefs.
     */
    void switchDecode(int targetDecode, long positionMs);

    /**
     * Reopen current URL with larger probesize / analyzeduration to fix silent HLS
     * streams where the first audio PES sits past 128KB.
     */
    void reopenWithDeepProbe(long probeSizeBytes, long analyzeDurationUs, long positionMs, float speed);

    /**
     * Optional hook to reopen with both a specific decoder and explicit probe window in one shot
     * (avoids double black-screen when audio deep-probe coincides with a codec health cache hit).
     */
    default void reopenWithOptions(int targetDecode, long probeSizeBytes, long analyzeDurationUs,
                                   long positionMs, float speed) {
        if (targetDecode == 0) {
            switchDecode(targetDecode, positionMs);
        } else {
            reopenWithDeepProbe(probeSizeBytes, analyzeDurationUs, positionMs, speed);
        }
    }

    /**
     * Optional hook to reopen with explicit decoder, probe window, and FFmpeg software
     * skip_frame mode (SKIP_FRAME_DEFAULT=0 or SKIP_FRAME_NONREF=8).
     * When targetDecode==0, turbo-soft implementations should also apply skip_loop_filter=48,
     * fast=1, flags2="fast", threads=profile.turboSoftThreads, video-pictq-size=profile.turboSoftPictqSize,
     * overlay-format=OVERLAY_I420, and max-fps=profile.turboSoftMaxFps.
     */
    default void reopenWithOptions(int targetDecode, long probeSizeBytes, long analyzeDurationUs,
                                   long positionMs, float speed, int softSkipFrame) {
        reopenWithOptions(targetDecode, probeSizeBytes, analyzeDurationUs, positionMs, speed);
    }

    /** Restore playback speed after decoder reopen. */
    void setSpeed(float speed);

    /** Optional callback to trim image caches (e.g. Glide.clearMemory()) under heap pressure. */
    void onTrimImageMemory();
}
