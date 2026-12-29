package io.tvboxturbo;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generic HLS/m3u8 interstitial ad-block stripper.
 * - Handles playlists containing harmless #EXT-X-KEY:METHOD=NONE lines (does NOT skip stripping).
 * - Preserves truly encrypted playlists (e.g. AES-128 with non-NONE key URI).
 * - Strips middle DISCONTINUITY blocks flagged by ad path markers or matching short duration heuristics.
 */
public final class HlsAdStripper {
    private static final Pattern EXTINF_DUR = Pattern.compile("^#EXTINF:([0-9.]+)");

    public static final class Segment {
        public final List<String> tags;
        public final String uri;
        public final float durationSec;

        Segment(List<String> tags, String uri, float durationSec) {
            this.tags = tags;
            this.uri = uri;
            this.durationSec = durationSec;
        }
    }

    private static final class Block {
        final List<Segment> segs = new ArrayList<Segment>();
        double dur = 0.0;
        boolean adMarked = false;
    }

    public static final class Result {
        public final String playlistText;
        public final int strippedBlocks;
        public final boolean encrypted;

        Result(String playlistText, int strippedBlocks, boolean encrypted) {
            this.playlistText = playlistText;
            this.strippedBlocks = strippedBlocks;
            this.encrypted = encrypted;
        }
    }

    private HlsAdStripper() {}

    public static Result strip(String mediaBody) {
        if (mediaBody == null || !mediaBody.contains("#EXTM3U")) {
            return new Result(mediaBody == null ? "" : mediaBody, 0, false);
        }
        String[] lines = mediaBody.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String kl = lines[i].trim();
            if (kl.startsWith("#EXT-X-KEY:") && !kl.contains("METHOD=NONE")) {
                return new Result(mediaBody, 0, true);
            }
        }

        List<String> header = new ArrayList<String>();
        List<Block> blocks = new ArrayList<Block>();
        Block cur = null;
        boolean inSegs = false;
        List<String> pending = new ArrayList<String>();
        float pendingDur = 4.0f;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.length() == 0 || "#EXT-X-ENDLIST".equals(line)) continue;
            if ("#EXT-X-DISCONTINUITY".equals(line)) {
                inSegs = true;
                if (cur != null && !cur.segs.isEmpty()) {
                    blocks.add(cur);
                    cur = null;
                }
                pending.clear();
                pendingDur = 4.0f;
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                inSegs = true;
                if (cur == null) cur = new Block();
                pendingDur = parseDur(line);
                pending.add(line);
                continue;
            }
            if (line.charAt(0) == '#') {
                if (line.startsWith("#EXT-X-KEY:") && line.contains("METHOD=NONE")) continue;
                if (!inSegs) header.add(line);
                else pending.add(line);
                continue;
            }
            inSegs = true;
            if (cur == null) cur = new Block();
            if (line.contains("/adjump/")) cur.adMarked = true;
            cur.segs.add(new Segment(new ArrayList<String>(pending), line, pendingDur));
            cur.dur += pendingDur;
            pending.clear();
            pendingDur = 4.0f;
        }
        if (cur != null && !cur.segs.isEmpty()) blocks.add(cur);
        if (blocks.isEmpty()) return new Result(mediaBody, 0, false);

        double totalDur = 0.0;
        int longMainBlocks = 0;
        for (int i = 0; i < blocks.size(); i++) {
            totalDur += blocks.get(i).dur;
            if (blocks.get(i).segs.size() >= 20) longMainBlocks++;
        }
        boolean canStrip = blocks.size() >= 3 && blocks.size() <= 40 && longMainBlocks >= 2 && totalDur > 120.0;
        List<Block> kept = new ArrayList<Block>();
        int stripped = 0;
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            boolean isMiddle = i > 0 && i < blocks.size() - 1;
            boolean looksLikeAd = b.adMarked || (b.segs.size() >= 1 && b.segs.size() <= 12 && b.dur > 0.0 && b.dur <= 40.0);
            if (canStrip && isMiddle && looksLikeAd) {
                stripped++;
            } else {
                kept.add(b);
            }
        }
        if (stripped == 0 || kept.isEmpty()) {
            return new Result(mediaBody, 0, false);
        }

        StringBuilder sb = new StringBuilder(mediaBody.length());
        if (header.isEmpty()) sb.append("#EXTM3U\n#EXT-X-VERSION:3\n");
        else {
            for (int i = 0; i < header.size(); i++) sb.append(header.get(i)).append('\n');
        }
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) sb.append("#EXT-X-DISCONTINUITY\n");
            List<Segment> segs = kept.get(i).segs;
            for (int j = 0; j < segs.size(); j++) {
                Segment seg = segs.get(j);
                for (int k = 0; k < seg.tags.size(); k++) sb.append(seg.tags.get(k)).append('\n');
                sb.append(seg.uri).append('\n');
            }
        }
        sb.append("#EXT-X-ENDLIST\n");
        return new Result(sb.toString(), stripped, false);
    }

    private static float parseDur(String line) {
        Matcher m = EXTINF_DUR.matcher(line);
        if (m.find()) {
            try {
                float d = Float.parseFloat(m.group(1));
                if (d > 0.05f && d < 300.0f) return d;
            } catch (Throwable ignored) {}
        }
        return 4.0f;
    }
}
