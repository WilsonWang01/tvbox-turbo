package io.tvboxturbo;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Per-stream codec health memory stored in app filesDir (never touches shared_prefs).
 * Key: normalized real media URL (scheme & query stripped) + "|" + WxH.
 * Value: minBadSpeed|timestampMs. LRU & TTL driven by DeviceProfile.
 */
public final class CodecHealthCache {
    private static final String TAG = "TvBoxTurboHealth";
    private static final String FILE_NAME = "codec_health.txt";

    private static final class Entry {
        float minBadSpeed;
        float maxGoodSoftSpeed;
        long tsMs;

        Entry(float minBadSpeed, float maxGoodSoftSpeed, long tsMs) {
            this.minBadSpeed = minBadSpeed;
            this.maxGoodSoftSpeed = maxGoodSoftSpeed;
            this.tsMs = tsMs;
        }
    }

    private final File cacheFile;
    private final int maxEntries;
    private final long ttlMs;
    private final LinkedHashMap<String, Entry> map = new LinkedHashMap<String, Entry>(64, 0.75f, true);
    private boolean loaded = false;

    public CodecHealthCache(Context context, DeviceProfile profile) {
        File dir = context != null ? context.getFilesDir() : null;
        this.cacheFile = dir != null ? new File(dir, FILE_NAME) : null;
        this.maxEntries = Math.max(8, profile.codecHealthCacheMaxEntries);
        this.ttlMs = Math.max(3600000L, profile.codecHealthCacheTtlMs);
        loadLocked();
        loaded = true;
    }

    public static String buildKey(String realMediaUrl, int width, int height) {
        if (realMediaUrl == null || realMediaUrl.length() == 0) return "";
        String s = realMediaUrl.trim();
        int schemeIdx = s.indexOf("://");
        if (schemeIdx >= 0) s = s.substring(schemeIdx + 3);
        int qIdx = s.indexOf('?');
        if (qIdx >= 0) s = s.substring(0, qIdx);
        int hIdx = s.indexOf('#');
        if (hIdx >= 0) s = s.substring(0, hIdx);
        int slashIdx = s.indexOf('/');
        if (slashIdx > 0) {
            s = s.substring(0, slashIdx).toLowerCase(Locale.US) + s.substring(slashIdx);
        } else {
            s = s.toLowerCase(Locale.US);
        }
        s = s.replace('\t', '_').replace('\n', '_').replace('\r', '_');
        if (s.length() > 180) {
            s = s.substring(0, 80) + "~" + s.substring(s.length() - 96);
        }
        return (width > 0 && height > 0) ? (s + "|" + width + "x" + height) : s;
    }

    public synchronized boolean shouldStartInSoft(String key, float speed) {
        if (key == null || key.length() == 0) return false;
        ensureLoadedLocked();
        Entry e = map.get(key);
        if (e == null) return false;
        long now = System.currentTimeMillis();
        if (now - e.tsMs > ttlMs || e.tsMs > now + 86400000L) {
            map.remove(key);
            saveLocked();
            return false;
        }
        return speed >= e.minBadSpeed - 0.15f && speed <= e.maxGoodSoftSpeed + 0.15f;
    }

    public synchronized boolean covers(String key, float speed) {
        return shouldStartInSoft(key, speed);
    }

    public synchronized void record(String key, float speed) {
        if (key == null || key.length() == 0 || speed <= 0.1f) return;
        ensureLoadedLocked();
        long now = System.currentTimeMillis();
        Entry existing = map.get(key);
        if (existing != null && now - existing.tsMs <= ttlMs) {
            existing.minBadSpeed = Math.min(existing.minBadSpeed, speed);
            existing.maxGoodSoftSpeed = Math.max(existing.maxGoodSoftSpeed, speed);
            existing.tsMs = now;
        } else {
            map.put(key, new Entry(speed, speed, now));
        }
        trimLocked(now);
        saveLocked();
        Entry saved = map.get(key);
        Log.i(TAG, "record key=" + key + " range=[" + saved.minBadSpeed + ".." + saved.maxGoodSoftSpeed + "] size=" + map.size());
    }

    public synchronized void invalidate(String key) {
        if (key == null || key.length() == 0) return;
        ensureLoadedLocked();
        if (map.remove(key) != null) {
            saveLocked();
            Log.i(TAG, "invalidate key=" + key + " size=" + map.size());
        }
    }

    public synchronized int size() {
        ensureLoadedLocked();
        return map.size();
    }

    private void ensureLoadedLocked() {
        if (!loaded && cacheFile != null) {
            loadLocked();
            loaded = true;
        }
    }

    private void trimLocked(long now) {
        Iterator<Map.Entry<String, Entry>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Entry val = it.next().getValue();
            if (val == null || now - val.tsMs > ttlMs) {
                it.remove();
            }
        }
        while (map.size() > maxEntries) {
            Iterator<String> kit = map.keySet().iterator();
            if (!kit.hasNext()) break;
            kit.next();
            kit.remove();
        }
    }

    private void loadLocked() {
        map.clear();
        if (cacheFile == null || !cacheFile.isFile()) return;
        BufferedReader br = null;
        long now = System.currentTimeMillis();
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(cacheFile), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.split("\t");
                if (parts.length == 3) {
                    float spd = Float.parseFloat(parts[1]);
                    long ts = Long.parseLong(parts[2]);
                    if (parts[0].length() > 0 && spd > 0.1f && now - ts <= ttlMs) {
                        map.put(parts[0], new Entry(spd, spd, ts));
                    }
                } else if (parts.length == 4) {
                    float minSpd = Float.parseFloat(parts[1]);
                    float maxSpd = Float.parseFloat(parts[2]);
                    long ts = Long.parseLong(parts[3]);
                    if (parts[0].length() > 0 && minSpd > 0.1f && maxSpd >= minSpd && now - ts <= ttlMs) {
                        map.put(parts[0], new Entry(minSpd, maxSpd, ts));
                    }
                }
            }
            trimLocked(now);
            Log.i(TAG, "loaded " + map.size() + " entries");
        } catch (Throwable e) {
            Log.w(TAG, "load err: " + e.getMessage());
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void saveLocked() {
        if (cacheFile == null) return;
        File tmp = new File(cacheFile.getParentFile(), FILE_NAME + ".tmp");
        BufferedWriter bw = null;
        try {
            bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8"));
            for (Map.Entry<String, Entry> en : map.entrySet()) {
                Entry v = en.getValue();
                bw.write(en.getKey());
                bw.write('\t');
                bw.write(Float.toString(v.minBadSpeed));
                bw.write('\t');
                bw.write(Float.toString(v.maxGoodSoftSpeed));
                bw.write('\t');
                bw.write(Long.toString(v.tsMs));
                bw.write('\n');
            }
            bw.flush();
            bw.close();
            bw = null;
            if (!tmp.renameTo(cacheFile)) {
                if (cacheFile.exists()) cacheFile.delete();
                tmp.renameTo(cacheFile);
            }
        } catch (Throwable e) {
            Log.w(TAG, "save err: " + e.getMessage());
        } finally {
            if (bw != null) {
                try { bw.close(); } catch (Throwable ignored) {}
            }
        }
    }
}
