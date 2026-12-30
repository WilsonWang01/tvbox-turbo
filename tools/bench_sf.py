"""Zero-blind-spot Android SurfaceFlinger & AudioFlinger telemetry collector (reference template).
WARNING: Default package, fps10= heartbeat tag, 4-core CPU scaling, and /sys/class/mpgpu nodes
target Android 4.4 / KitKat MiBOX2. Adapt selectors and DO NOT publish raw device logs.
Designed for low-RAM TV boxes (including Android 4.4 / KitKat):
  - Anchors [win_start_ns, win_end_ns] to device CLOCK_MONOTONIC (/proc/timer_list).
  - Read-only by default (clear_log=False); slices logcat strictly to [win_start_log_ts, win_end_log_ts]
    using threadtime timestamps, keeping warmup_logs separate from window_logs.
  - Reports gt250/gt500/gt1000, freeze_250_s/freeze_500_s/freeze_1000_s, worst 1s/4s/5s sliding-window FPS,
    audio_restarts, audio_session_changed, and layer_changed flags.
  - Preserves raw SurfaceFlinger triples, per-poll layer rects, thermal/cooling states, and logs.
"""
import bisect, json, re, statistics, subprocess as sp, sys, time
from collections import Counter
from datetime import datetime
from pathlib import Path

LOG_TS_RE = re.compile(r'^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+\d+\s+[A-Z]\s+')
LOG_TS_ONLY_RE = re.compile(r'^(\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3})\s+')

def sh(cmd, timeout=15):
    return sp.check_output(['adb', 'shell', cmd], timeout=timeout).decode(errors='replace').replace('\r', '')

def get_pid(package='com.fongmi.android.tv'):
    for l in sh('ps').splitlines():
        if l.endswith(f' {package}'):
            return l.split()[1]
    raise RuntimeError(f'{package} not running')

def read_tasks(pid):
    out = {}
    raw = sh(f'cat /proc/{pid}/task/*/stat 2>/dev/null')
    for l in raw.splitlines():
        m = re.match(r'^(\d+)\s+\(([^)]+)\)\s+\S+\s+(.*)$', l)
        if not m:
            continue
        tid, comm, rest = m.group(1), m.group(2), m.group(3).split()
        if len(rest) >= 13:
            out[tid] = (comm, int(rest[10]), int(rest[11]))
    return out

def read_cpu_stat():
    vals = [int(x) for x in sh('head -1 /proc/stat').strip().split()[1:]]
    total = sum(vals)
    idle = vals[3] + (vals[4] if len(vals) > 4 else 0)
    return total, idle

def parse_mono_ns(timer_txt):
    m = re.search(r'now at\s+(\d+)\s+nsecs', timer_txt)
    return int(m.group(1)) if m else 0

def parse_log_header(line):
    m = LOG_TS_RE.match(line)
    if m:
        return m.group(1), m.group(2)
    m2 = LOG_TS_ONLY_RE.match(line)
    return (m2.group(1), None) if m2 else (None, None)

def parse_log_ts(line):
    ts, _ = parse_log_header(line)
    return ts

def log_ts_to_ms(ts_str, ref_year=None, ref_month=None):
    if not ts_str:
        return None
    s = ts_str.strip()
    if len(s) >= 15 and s[4] == '-':
        dt = datetime.strptime(s, "%Y-%m-%d %H:%M:%S.%f")
        return dt.timestamp() * 1000.0
    y = ref_year if ref_year is not None else datetime.now().year
    mm = int(s[0:2])
    if ref_month is not None:
        if ref_month == 12 and mm == 1:
            y += 1
        elif ref_month == 1 and mm == 12:
            y -= 1
    dt = datetime.strptime(f"{y}-{s}", "%Y-%m-%d %H:%M:%S.%f")
    return dt.timestamp() * 1000.0

def slice_logs_by_ts(raw_logs, start_ts, end_ts, base_year=None):
    """Slices threadtime logcat lines strictly to [start_ts, end_ts] with year-rollover safety.
    Never falls back to returning all logs when timestamps are missing."""
    if not start_ts or not end_ts:
        return '', ''
    ref_year = base_year
    ref_month = None
    if len(start_ts) >= 15 and start_ts[4] == '-':
        ref_year = int(start_ts[0:4])
        ref_month = int(start_ts[5:7])
    else:
        ref_month = int(start_ts[0:2])
        if ref_year is None:
            ref_year = datetime.now().year
    start_ms = log_ts_to_ms(start_ts, ref_year, ref_month)
    end_ms = log_ts_to_ms(end_ts, ref_year, ref_month)
    if start_ms is None or end_ms is None or end_ms < start_ms:
        return '', ''
    warmup, inside = [], []
    cur_bucket = None
    for line in raw_logs.splitlines():
        ts = parse_log_ts(line)
        if ts:
            t_ms = log_ts_to_ms(ts, ref_year, ref_month)
            if t_ms is None:
                continue
            if t_ms < start_ms:
                cur_bucket = 'pre'
            elif t_ms <= end_ms:
                cur_bucket = 'in'
            else:
                cur_bucket = 'post'
        if cur_bucket == 'pre':
            warmup.append(line)
        elif cur_bucket == 'in':
            inside.append(line)
    return '\n'.join(warmup), '\n'.join(inside)

def parse_sf_rows(sf_txt):
    rows = []
    for l in sf_txt.splitlines():
        parts = l.split()
        if len(parts) == 3 and all(p.isdigit() for p in parts):
            d, a, r = int(parts[0]), int(parts[1]), int(parts[2])
            if 0 < a < 2**62:
                rows.append([d, a, r])
    return rows

def parse_layer_info(layer_txt):
    lines = [l.strip() for l in layer_txt.splitlines() if l.strip()]
    sv_rect = None
    for l in lines:
        if 'SurfaceView' in l and '[' in l:
            nums = [int(x) for x in re.findall(r'\d+', l[l.rfind('['):])]
            if len(nums) == 4:
                sv_rect = [nums[2] - nums[0], nums[3] - nums[1]]
    return lines, sv_rect

def parse_audio_tracks(aud_txt):
    tracks = []
    for l in aud_txt.splitlines():
        parts = l.split()
        if len(parts) >= 3 and parts[-1].isdigit():
            tracks.append(l.strip())
    return tracks

def _validate_label(label):
    if not label or label in ('.', '..') or not re.fullmatch(r'[A-Za-z0-9._-]+', label):
        raise ValueError(f'unsafe label={label!r}')

def layer_signature(layers):
    # Preserve normalized GLES layer row order (Z-order) and attributes,
    # masking column 2 only when it is a non-zero rotating GraphicBuffer pointer on KitKat.
    sigs = []
    for l in layers:
        norm = ' '.join(l.split())
        if not norm:
            continue
        cols = [c.strip() for c in norm.split('|')]
        if (len(cols) >= 9 and cols[0] == 'GLES'
                and re.fullmatch(r'[0-9a-fA-F]{6,16}', cols[1])
                and int(cols[1], 16) != 0):
            cols[1] = '<BUF>'
            sigs.append(' | '.join(cols))
        else:
            sigs.append(norm)
    return tuple(sigs)

def extract_audio_track_id(aud_line):
    if not aud_line:
        return None
    parts = aud_line.split()
    if len(parts) > 6:
        return f"{parts[0]}:{parts[5]}:{parts[6]}"
    if len(parts) > 5:
        return f"{parts[0]}:{parts[5]}"
    return None

def parse_log_metrics(logs, pid=None):
    keeps = Counter()
    tcaps = Counter()
    locks, fps10s, lus, bus, pus, skips = [], [], [], [], [], []
    ahot = tcap_hits = total_hb = 0
    cand_sum = omit_sum = 0
    fallbacks, retries = [], []
    audio_restarts = 0
    pid_str = str(pid) if pid is not None else None
    for l in logs.splitlines():
        _, line_pid = parse_log_header(l)
        if pid_str is not None and line_pid != pid_str:
            continue
        if 'previous underrun, restarting' in l:
            audio_restarts += 1
        if 'fps10=' in l:
            total_hb += 1
            m_k = re.search(r'\bkeep=(\d+)', l)
            if m_k: keeps[int(m_k.group(1))] += 1
            m_tc = re.search(r'\btcap=(\d+)', l)
            if m_tc: tcaps[int(m_tc.group(1))] += 1
            m_l = re.search(r'\blockMs=(\d+)', l)
            if m_l: locks.append(int(m_l.group(1)))
            m_f = re.search(r'\bfps10=(\d+)', l)
            if m_f: fps10s.append(int(m_f.group(1)) / 10.0)
            m_lu = re.search(r'\blUs=(\d+)', l)
            if m_lu: lus.append(int(m_lu.group(1)))
            m_bu = re.search(r'\bbUs=(\d+)', l)
            if m_bu: bus.append(int(m_bu.group(1)))
            m_pu = re.search(r'\bpUs=(\d+)', l)
            if m_pu: pus.append(int(m_pu.group(1)))
            m_sp = re.search(r'\bskipP=(\d+)', l)
            if m_sp: skips.append(int(m_sp.group(1)))
            m_ca = re.search(r'\bcand=(\d+)', l)
            m_om = re.search(r'\bomit=(\d+)', l)
            if m_ca and m_om:
                cand_sum += int(m_ca.group(1))
                omit_sum += int(m_om.group(1))
            if ' AHOT' in l: ahot += 1
            if ' TCAP' in l: tcap_hits += 1
        if 'fallback ' in l:
            fallbacks.append(l.strip())
        if 'auto-retry ' in l:
            retries.append(l.strip())
    kept_pct = round(100.0 * (cand_sum - omit_sum) / cand_sum, 2) if cand_sum > 0 else None
    return {
        'hb_lines': total_hb,
        'keep_dist': dict(sorted(keeps.items())),
        'tcap_dist': dict(sorted(tcaps.items())),
        'actual_kept_pct': kept_pct,
        'cand_total': cand_sum,
        'omit_total': omit_sum,
        'ahot_count': ahot,
        'tcap_flag_count': tcap_hits,
        'audio_restarts': audio_restarts,
        'lock_ms_min': min(locks) if locks else None,
        'lock_ms_med': round(statistics.median(locks), 1) if locks else None,
        'lock_ms_max': max(locks) if locks else None,
        'lock_us_med': round(statistics.median(lus), 0) if lus else None,
        'blit_us_med': round(statistics.median(bus), 0) if bus else None,
        'post_us_med': round(statistics.median(pus), 0) if pus else None,
        'skip_pct_med': round(statistics.median(skips), 1) if skips else None,
        'fps10_min': min(fps10s) if fps10s else None,
        'fps10_med': round(statistics.median(fps10s), 1) if fps10s else None,
        'fps10_max': max(fps10s) if fps10s else None,
        'fallback_events': fallbacks,
        'retry_events': retries,
    }

def worst_sliding_fps(win_start_ns, win_end_ns, st, width_s):
    """Exact minimum frame count in any half-open window (a, a + width] inside [win_start_ns, win_end_ns]."""
    w_ns = int(round(width_s * 1_000_000_000))
    if win_end_ns - win_start_ns < w_ns:
        return None
    max_start = win_end_ns - w_ns
    candidates = [win_start_ns, max_start]
    for t in st:
        if win_start_ns <= t <= max_start:
            candidates.append(t)
    candidates.sort()
    best = None
    for a in candidates:
        cnt = bisect.bisect_right(st, a + w_ns) - bisect.bisect_right(st, a)
        if best is None or cnt < best:
            best = cnt
    return round(best / width_s, 2) if best is not None else None

def compute_frame_metrics(win_start_ns, win_end_ns, raw_polls):
    prev_set = None
    overlaps = []
    all_ts = set()
    for p in raw_polls:
        cur_set = {r[1] for r in p['sf']}
        if prev_set is not None:
            overlaps.append(len(prev_set & cur_set))
        prev_set = cur_set
        all_ts.update(cur_set)

    st = sorted(t for t in all_ts if win_start_ns < t <= win_end_ns)
    win_dur_s = max(0.0, (win_end_ns - win_start_ns) / 1e9)
    full_points = [win_start_ns] + st + [win_end_ns] if win_end_ns > win_start_ns else []
    full_dt = [(b - a) / 1e6 for a, b in zip(full_points, full_points[1:])]
    full_dt_sorted = sorted(full_dt)
    span_dt = sorted((b - a) / 1e6 for a, b in zip(st, st[1:]))
    span_dur_s = sum(span_dt) / 1000.0 if span_dt else 0.0
    return {
        'window_dur_s': round(win_dur_s, 3),
        'frames_in_window': len(st),
        'window_fps': round(len(st) / win_dur_s, 2) if win_dur_s > 0 else 0.0,
        'span_dur_s': round(span_dur_s, 3),
        'span_fps': round(1000.0 / statistics.mean(span_dt), 2) if span_dt else 0.0,
        'p50_ms': round(statistics.median(span_dt), 1) if span_dt else 0.0,
        'p95_ms': round(span_dt[int(0.95 * len(span_dt))], 1) if span_dt else 0.0,
        'span_max_ms': round(span_dt[-1], 1) if span_dt else 0.0,
        'max_gap_ms': round(full_dt_sorted[-1], 1) if full_dt_sorted else 0.0,
        'leading_gap_ms': round((st[0] - win_start_ns) / 1e6, 1) if st else round(win_dur_s * 1000.0, 1),
        'trailing_gap_ms': round((win_end_ns - st[-1]) / 1e6, 1) if st else round(win_dur_s * 1000.0, 1),
        'gt250': sum(x >= 250.0 for x in full_dt),
        'gt500': sum(x >= 500.0 for x in full_dt),
        'gt1000': sum(x >= 1000.0 for x in full_dt),
        'freeze_250_s': round(sum(x for x in full_dt if x >= 250.0) / 1000.0, 3),
        'freeze_500_s': round(sum(x for x in full_dt if x >= 500.0) / 1000.0, 3),
        'freeze_1000_s': round(sum(x for x in full_dt if x >= 1000.0) / 1000.0, 3),
        'worst_1s_fps': worst_sliding_fps(win_start_ns, win_end_ns, st, 1.0),
        'worst_4s_fps': worst_sliding_fps(win_start_ns, win_end_ns, st, 4.0),
        'worst_5s_fps': worst_sliding_fps(win_start_ns, win_end_ns, st, 5.0),
        'gt60': sum(x > 60.0 for x in span_dt),
        'intervals': len(span_dt),
        'gt60_pct': round(100.0 * sum(x > 60.0 for x in span_dt) / len(span_dt), 2) if span_dt else 0.0,
        'full_gt60': sum(x > 60.0 for x in full_dt),
        'full_intervals': len(full_dt),
        'overlap_min': min(overlaps, default=0),
        'zero_overlap_polls': sum(o == 0 for o in overlaps),
        'stamps_in_window': st,
    }

def compute_audio_delta(raw_polls):
    track_ids = set()
    multi_tracks = False
    incomplete = False
    series = []
    for p in raw_polls:
        all_lines = p.get('audio_lines')
        if all_lines is None:
            single = p.get('audio_line', '')
            all_lines = [single] if single else []
        if not all_lines:
            # Any missing audio poll breaks continuous underrun tracking.
            incomplete = True
            continue
        # KitKat audio_flinger prints the same track identically under "tracks" and "active tracks".
        # Skip blanks, require valid track_id, deduplicate only exact normalized rows, and verify
        # trailing integer underrun field and p['audio_ur'] match.
        seen_in_poll = {}
        poll_multi = False
        chosen_line = None
        for ln in all_lines:
            norm_ln = ' '.join(ln.split())
            if not norm_ln:
                continue
            tid = extract_audio_track_id(norm_ln)
            if not tid:
                poll_multi = True
                continue
            if tid in seen_in_poll:
                if seen_in_poll[tid] != norm_ln:
                    poll_multi = True
            else:
                seen_in_poll[tid] = norm_ln
            chosen_line = norm_ln
        if not seen_in_poll or len(seen_in_poll) > 1 or poll_multi:
            multi_tracks = True
        if chosen_line:
            tid = extract_audio_track_id(chosen_line)
            if tid:
                track_ids.add(tid)
            parts = chosen_line.split()
            parsed_ur = int(parts[-1]) if (parts and parts[-1].isdigit()) else None
            given_ur = p.get('audio_ur')
            if parsed_ur is None:
                incomplete = True
            elif given_ur is not None and int(given_ur) != parsed_ur:
                multi_tracks = True
            else:
                series.append(parsed_ur)
    session_changed = len(track_ids) > 1
    counter_reset = any(b < a for a, b in zip(series, series[1:]))
    if session_changed or counter_reset or multi_tracks or incomplete or len(series) < 2:
        delta = None
    else:
        delta = series[-1] - series[0]
    return {
        'audio_delta': delta,
        'audio_session_changed': session_changed,
        'audio_counter_reset': counter_reset,
        'audio_multi_tracks': multi_tracks,
        'audio_incomplete': incomplete,
        'audio_sessions': sorted(track_ids),
    }

def validate_window(win_start_ns, win_end_ns, raw_polls, fm, lm, layer_changed, log_slice_valid,
                    start_pid=None, end_pid=None):
    reasons = []
    if len(raw_polls) < 2:
        reasons.append(f"insufficient_polls={len(raw_polls)}")
    if win_start_ns <= 0 or win_end_ns <= win_start_ns:
        reasons.append('invalid_monotonic_bounds')
    dev_ns_list = [p.get('dev_ns', 0) for p in raw_polls]
    if any(x <= 0 for x in dev_ns_list) or any(b <= a for a, b in zip(dev_ns_list, dev_ns_list[1:])):
        reasons.append('non_monotonic_polls')
    if start_pid is not None and end_pid is not None and str(start_pid) != str(end_pid):
        reasons.append(f"pid_changed:{start_pid}->{end_pid}")
    win_dur_s = fm.get('window_dur_s', 0.0)
    if win_dur_s <= 0.0:
        reasons.append('zero_duration')
    if fm.get('frames_in_window', 0) <= 0:
        reasons.append('no_frames')
    if any(p.get('layer_count', 0) <= 0 for p in raw_polls):
        reasons.append('missing_layers')
    if fm.get('zero_overlap_polls', 0) > 0:
        reasons.append(f"zero_overlap_polls={fm['zero_overlap_polls']}")
    if layer_changed:
        reasons.append('layer_changed')
    if not log_slice_valid:
        reasons.append('log_slice_invalid')
    hb = lm.get('hb_lines', 0)
    if hb <= 0:
        reasons.append('missing_hb_logs')
    elif win_dur_s >= 6.0 and hb < max(2, int(win_dur_s / 4.0)):
        reasons.append(f"sparse_hb_logs={hb}")
    return (len(reasons) == 0), reasons

def sample_window(label, dur_s=22.0, clear_log=False, out_dir='results', write_json=True, package='com.fongmi.android.tv'):
    _validate_label(label)
    pid = get_pid(package)
    tag_filter = 'LivePipe:V FramePipe:V LivingTune:V LivingBoost:V AudioTrack:W'
    c0_tot, c0_idle = read_cpu_stat()
    t0 = read_tasks(pid)
    raw_polls = []
    zero = time.monotonic()
    poll_cmd = (
        "date '+%Y-%m-%d %H:%M:%S'; echo __M__; "
        "head -n 3 /proc/timer_list; echo __SF__; "
        "dumpsys SurfaceFlinger --latency SurfaceView; echo __L__; "
        "dumpsys SurfaceFlinger | grep 'GLES |'; echo __S__; "
        "cat /sys/class/mpgpu/cur_pp /sys/class/mpgpu/max_pp /sys/class/mpgpu/cur_freq /sys/class/mpgpu/max_freq "
        "/sys/class/thermal/thermal_zone1/temp /sys/devices/system/cpu/online "
        "/sys/class/thermal/cooling_device0/cur_state /sys/class/thermal/cooling_device1/cur_state "
        "/sys/class/thermal/cooling_device2/cur_state /sys/class/thermal/cooling_device3/cur_state; echo __F__; "
        "cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq 2>/dev/null; echo __A__; "
        f"dumpsys media.audio_flinger | grep ' {pid} ' | grep ' A 3 '"
    )
    win_start_ns = 0
    win_end_ns = 0
    win_start_log_ts = ''
    win_end_log_ts = ''
    while True:
        elapsed = time.monotonic() - zero
        data = sh(poll_cmd)
        date_part, rest = data.split('__M__')
        mono_part, rest = rest.split('__SF__')
        sf_part, rest = rest.split('__L__')
        layer_part, rest = rest.split('__S__')
        sens_part, rest = rest.split('__F__')
        freq_part, aud_part = rest.split('__A__')
        dev_wall = date_part.strip()
        dev_ns = parse_mono_ns(mono_part)
        if not win_start_ns:
            win_start_ns = dev_ns
            win_start_log_ts = f"{dev_wall}.000" if dev_wall else ''
        win_end_ns = dev_ns
        win_end_log_ts = f"{dev_wall}.999" if dev_wall else ''
        sf_rows = parse_sf_rows(sf_part)
        layers, sv_rect = parse_layer_info(layer_part)
        sv = sens_part.strip().splitlines()
        aud_lines = parse_audio_tracks(aud_part)
        aud_ur = int(aud_lines[-1].split()[-1]) if aud_lines and aud_lines[-1].split()[-1].isdigit() else None
        raw_polls.append({
            'host_t': round(elapsed, 3),
            'dev_wall': dev_wall,
            'dev_ns': dev_ns,
            'sf': sf_rows,
            'layer_count': len(layers),
            'sv_rect': sv_rect,
            'layers': layers,
            'layer_sig': list(layer_signature(layers)),
            'cur_pp': sv[0] if len(sv) > 0 else '?',
            'max_pp': sv[1] if len(sv) > 1 else '?',
            'cur_freq': sv[2] if len(sv) > 2 else '?',
            'max_freq': sv[3] if len(sv) > 3 else '?',
            'temp': int(sv[4]) if len(sv) > 4 and sv[4].isdigit() else -1,
            'cpu_online': sv[5] if len(sv) > 5 else '?',
            'cool': sv[6:10],
            'cpu_khz': freq_part.strip().splitlines()[0] if freq_part.strip() else '?',
            'audio_ur': aud_ur,
            'audio_line': aud_lines[-1] if aud_lines else '',
            'audio_lines': aud_lines,
        })
        if elapsed >= dur_s:
            break
        target_next = elapsed + 1.0
        time.sleep(max(0.05, target_next - (time.monotonic() - zero)))

    c1_tot, c1_idle = read_cpu_stat()
    t1 = read_tasks(pid)
    try:
        end_pid = get_pid(package)
    except RuntimeError:
        end_pid = 'MISSING'
    raw_logs = sh(f'logcat -d -v threadtime -s {tag_filter}')
    log_slice_valid = bool(win_start_log_ts and win_end_log_ts)
    warmup_logs, window_logs = slice_logs_by_ts(raw_logs, win_start_log_ts, win_end_log_ts)

    cpu_by_comm = Counter()
    for tid, (comm, u1, s1) in t1.items():
        if tid in t0:
            _, u0, s0 = t0[tid]
            cpu_by_comm[comm] += (u1 - u0) + (s1 - s0)
    wall_jiffies = max(1.0, (c1_tot - c0_tot) / 4.0)
    cpu_pct = {k: round(100.0 * v / wall_jiffies, 1) for k, v in cpu_by_comm.items() if v > 0}
    total_busy_pct = round(100.0 * ((c1_tot - c0_tot) - (c1_idle - c0_idle)) / max(1, c1_tot - c0_tot), 1)

    fm = compute_frame_metrics(win_start_ns, win_end_ns, raw_polls)
    lm = parse_log_metrics(window_logs, pid=pid)
    aud_info = compute_audio_delta(raw_polls)
    temps = [p['temp'] for p in raw_polls if p['temp'] > 0]
    layer_count_dist = dict(Counter(p['layer_count'] for p in raw_polls))
    sv_rect_dist = dict(Counter(str(p['sv_rect']) for p in raw_polls))
    layer_sigs = {tuple(p['layer_sig']) for p in raw_polls}
    layer_changed = len(layer_count_dist) > 1 or len(sv_rect_dist) > 1 or len(layer_sigs) > 1
    window_valid, invalid_reasons = validate_window(
        win_start_ns, win_end_ns, raw_polls, fm, lm, layer_changed, log_slice_valid,
        start_pid=pid, end_pid=end_pid
    )
    res = {
        'label': label,
        'schema': 'bench_v3.3',
        'pid': pid,
        'end_pid': end_pid,
        'win_start_ns': win_start_ns,
        'win_end_ns': win_end_ns,
        'win_start_log_ts': win_start_log_ts,
        'win_end_log_ts': win_end_log_ts,
        'log_slice_valid': log_slice_valid,
        'log_align_rounding_s': 1.0,
        'window_valid': window_valid,
        'invalid_reasons': invalid_reasons,
        **fm,
        **lm,
        **aud_info,
        'pp_dist': dict(Counter(p['cur_pp'] for p in raw_polls)),
        'max_pp_dist': dict(Counter(p['max_pp'] for p in raw_polls)),
        'freq_dist': dict(Counter(p['cur_freq'] for p in raw_polls)),
        'cpu_online_dist': dict(Counter(p['cpu_online'] for p in raw_polls)),
        'cpu_khz_dist': dict(Counter(p['cpu_khz'] for p in raw_polls)),
        'cool_dist': dict(Counter('/'.join(p['cool']) for p in raw_polls)),
        'layer_count_dist': layer_count_dist,
        'sv_rect_dist': sv_rect_dist,
        'layer_changed': layer_changed,
        'temp_min': min(temps) if temps else -1,
        'temp_max': max(temps) if temps else -1,
        'temp_end': temps[-1] if temps else -1,
        'total_cpu_pct': total_busy_pct,
        'cpu_by_comm_1core_pct': cpu_pct,
        'warmup_logs': warmup_logs,
        'window_logs': window_logs,
        'raw_polls': raw_polls,
    }
    if write_json:
        od = Path(out_dir)
        od.mkdir(parents=True, exist_ok=True)
        (od / f'{label}.json').write_text(json.dumps(res, ensure_ascii=False, indent=2))
    print(
        f"[{label}] valid={res['window_valid']} winFps={res['window_fps']} spanFps={res['span_fps']} dur={res['window_dur_s']}s "
        f"w1/4={res['worst_1s_fps']}/{res['worst_4s_fps']} p50/95={res['p50_ms']}/{res['p95_ms']} "
        f"maxG={res['max_gap_ms']}ms gt250/500/1k={res['gt250']}/{res['gt500']}/{res['gt1000']} "
        f">60ms={res['gt60']}/{res['intervals']}({res['gt60_pct']}%) ovl={res['overlap_min']}(z={res['zero_overlap_polls']}) "
        f"pp={res['pp_dist']} lyChg={res['layer_changed']} T={res['temp_min']}-{res['temp_max']}C "
        f"aud={res['audio_delta']}(chg={res['audio_session_changed']},rst={res['audio_counter_reset']},multi={res['audio_multi_tracks']},warn={res['audio_restarts']}) "
        f"cpu={res['total_cpu_pct']}% kept%={res['actual_kept_pct']} "
        f"keep={res['keep_dist']} tcap={res['tcap_dist']} "
        f"us={res['lock_us_med']}/{res['blit_us_med']}/{res['post_us_med']} "
        f"fb={len(res['fallback_events'])} rty={len(res['retry_events'])}"
    )
    return res

def selftest():
    # 1. Trailing 10s freeze detection + exact sliding window
    base = 1_000_000_000_000
    step = int(1e9 / 30)
    frames = [base + i * step for i in range(1, 601)]
    raw_polls = []
    for sec in range(31):
        now = base + sec * 1_000_000_000
        vis = [f for f in frames if f <= now][-127:]
        raw_polls.append({'dev_ns': now, 'sf': [[f, f, f] for f in vis]})
    fm = compute_frame_metrics(base, base + 30 * 1_000_000_000, raw_polls)
    assert fm['window_dur_s'] == 30.0
    assert fm['frames_in_window'] == 600
    assert fm['window_fps'] == 20.0, fm
    assert fm['span_fps'] == 30.0, fm
    assert fm['trailing_gap_ms'] >= 9999.0, fm
    assert fm['max_gap_ms'] >= 9999.0, fm
    assert fm['gt1000'] == 1 and fm['freeze_1000_s'] >= 9.9, fm
    assert fm['worst_1s_fps'] == 0.0 and fm['worst_4s_fps'] == 0.0, fm

    # 2. Threadtime log slicing keeps warmup separate, filters PID strictly (rejecting missing PID too)
    sample_log = "\n".join([
        "12-30 16:00:01.100  123  456 I LivePipe: pos=1 fps10=100 keep=0 tcap=1000 cand=10 omit=10",
        "12-30 16:00:05.000  123  456 I LivePipe: pos=2 fps10=450 clockMs=-10 lockMs=6 keep=400 tcap=600 cand=20 omit=10",
        "12-30 16:00:05.200  I LivePipe: pos=2 fps10=999 clockMs=0 lockMs=99 keep=0 tcap=0 cand=10 omit=10",
        "12-30 16:00:05.500  999  456 I LivePipe: pos=2 fps10=999 clockMs=0 lockMs=99 keep=0 tcap=0 cand=10 omit=10",
        "12-30 16:00:06.100  123  456 W AudioTrack: releaseBuffer() track 0x1 previous underrun, restarting",
        "12-30 16:00:06.200  999  456 W AudioTrack: releaseBuffer() track 0x2 previous underrun, restarting",
        "12-30 16:00:10.000  123  456 I LivePipe: pos=3 fps10=200 keep=0 tcap=0 cand=10 omit=10",
    ])
    pre, inside = slice_logs_by_ts(sample_log, "2026-12-30 16:00:04.000", "2026-12-30 16:00:08.999")
    assert 'pos=1' in pre and 'pos=1' not in inside and 'pos=3' not in inside
    lm = parse_log_metrics(inside, pid='123')
    assert lm['hb_lines'] == 1 and lm['lock_ms_med'] == 6 and lm['fps10_med'] == 45.0
    assert lm['keep_dist'] == {400: 1} and lm['tcap_dist'] == {600: 1}
    assert lm['actual_kept_pct'] == 50.0 and lm['audio_restarts'] == 1
    assert slice_logs_by_ts(sample_log, '', '') == ('', '')

    # 3. Year rollover slicing (Dec 31 -> Jan 1)
    ny_log = "\n".join([
        "12-31 23:59:55.000  123  456 I LivePipe: pos=1 fps10=300",
        "12-31 23:59:59.500  123  456 I LivePipe: pos=2 fps10=400",
        "01-01 00:00:02.100  123  456 I LivePipe: pos=3 fps10=420",
        "01-01 00:00:10.000  123  456 I LivePipe: pos=4 fps10=430",
    ])
    ny_pre, ny_in = slice_logs_by_ts(ny_log, "2026-12-31 23:59:58.000", "2027-01-01 00:00:05.999")
    assert 'pos=1' in ny_pre and 'pos=2' in ny_in and 'pos=3' in ny_in and 'pos=4' not in ny_in

    # 4. Audio session change, counter reset, and multi-track must null out delta
    aud_chg = compute_audio_delta([
        {'audio_ur': 100, 'audio_lines': ['2 763 3 1 3 4627 7526 A 3 44100 0 0 0 0 0 0 100']},
        {'audio_ur': 5,   'audio_lines': ['2 763 3 1 3 4628 7527 A 3 44100 0 0 0 0 0 0 5']},
    ])
    assert aud_chg['audio_delta'] is None and aud_chg['audio_session_changed'] is True
    aud_rst = compute_audio_delta([
        {'audio_ur': 100, 'audio_lines': ['2 763 3 1 3 4627 7526 A 3 44100 0 0 0 0 0 0 100']},
        {'audio_ur': 5,   'audio_lines': ['2 763 3 1 3 4627 7526 A 3 44100 0 0 0 0 0 0 5']},
    ])
    assert aud_rst['audio_delta'] is None and aud_rst['audio_counter_reset'] is True
    aud_mul = compute_audio_delta([
        {'audio_ur': 10, 'audio_lines': ['2 763 3 1 3 4627 7526 A 3 1', '2 763 3 1 3 4628 7527 A 3 10']},
    ])
    assert aud_mul['audio_delta'] is None and aud_mul['audio_multi_tracks'] is True

    aud_dup = compute_audio_delta([
        {'audio_ur': 151870, 'audio_lines': [
            '1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 151870',
            '1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 151870',
        ]},
        {'audio_ur': 151870, 'audio_lines': [
            '1 10156 3 1 3 4653 7526 A 3 44100 0 0 001B925C B8DBDF58 00000000 0x000 151870',
            '1 10156 3 1 3 4653 7526 A 3 44100 0 0 001B925C B8DBDF58 00000000 0x000 151870',
        ]},
    ])
    assert aud_dup['audio_delta'] == 0 and aud_dup['audio_multi_tracks'] is False

    # B-CE-2: same tid+ur but different sample rate/bufPtr must be rejected as multi_tracks
    aud_diff = compute_audio_delta([
        {'audio_ur': 100, 'audio_lines': [
            '1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 100',
            '1 10156 3 1 3 4653 7526 A 3 48000 0 0 00074000 C0000000 00000000 0x000 100',
        ]},
        {'audio_ur': 105, 'audio_lines': [
            '1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 105',
        ]},
    ])
    assert aud_diff['audio_delta'] is None and aud_diff['audio_multi_tracks'] is True
    # B-CE-3 / B-CE-5: missing tid short lines and mismatched audio_ur must return delta=None
    aud_notid = compute_audio_delta([
        {'audio_ur': 10, 'audio_lines': ['1 10156 3 10']},
        {'audio_ur': 20, 'audio_lines': ['2 10156 3 20']},
    ])
    assert aud_notid['audio_delta'] is None and aud_notid['audio_multi_tracks'] is True
    aud_mismatch = compute_audio_delta([
        {'audio_ur': 100, 'audio_lines': ['1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 999']},
        {'audio_ur': 102, 'audio_lines': ['1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 999']},
    ])
    assert aud_mismatch['audio_delta'] is None and aud_mismatch['audio_multi_tracks'] is True
    # B-CE-6: blank lines are ignored safely
    aud_blank = compute_audio_delta([
        {'audio_ur': 100, 'audio_lines': ['', '1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 100']},
        {'audio_ur': 100, 'audio_lines': ['1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 100']},
    ])
    assert aud_blank['audio_delta'] == 0 and aud_blank['audio_multi_tracks'] is False

    # 5. Layer signature ignores non-zero rotating GraphicBuffer pointer (col 2), keeps zero handle and all other fields
    s1 = layer_signature(['GLES | b7e3a2b8 | 00000000 | 00000000 | 00 | 00100 | 32315659 | [0,0,540,960] | [656,0,1264,1080] SurfaceView'])
    s2 = layer_signature(['GLES | b7e49638 | 00000000 | 00000000 | 00 | 00100 | 32315659 | [0,0,540,960] | [656,0,1264,1080] SurfaceView'])
    s3 = layer_signature(['GLES | b7e49638 | 00000000 | 00000000 | 00 | 00100 | 00000001 | [0,0,540,960] | [656,0,1264,1080] SurfaceView'])
    s0 = layer_signature(['GLES | 00000000 | 00000000 | 00000000 | 00 | 00100 | 32315659 | [0,0,540,960] | [656,0,1264,1080] SurfaceView'])
    assert s1 == s2 and s1 != s3 and s1 != s0
    # Z-order swap (A, B) vs (B, A) must yield distinct signatures
    z1 = layer_signature(['GLES | b7e3a2b8 | 00 | 00 | 00 | 00100 | 32315659 | [0,0,540,960] | [0,0,1920,1080] A',
                          'GLES | b7e3a2b9 | 00 | 00 | 00 | 00100 | 32315659 | [0,0,540,960] | [0,0,1920,1080] B'])
    z2 = layer_signature(['GLES | b7e3a2b9 | 00 | 00 | 00 | 00100 | 32315659 | [0,0,540,960] | [0,0,1920,1080] B',
                          'GLES | b7e3a2b8 | 00 | 00 | 00 | 00100 | 32315659 | [0,0,540,960] | [0,0,1920,1080] A'])
    assert z1 != z2
    # Empty poll gap or non-numeric trailing token must mark incomplete and return delta=None
    aud_gap = compute_audio_delta([
        {'audio_ur': 151870, 'audio_lines': ['1 10156 3 1 3 4653 7526 A 3 44100 0 0 00074000 B8DBDF58 00000000 0x000 151870']},
        {'audio_ur': None, 'audio_lines': []},
        {'audio_ur': 151870, 'audio_lines': ['1 10156 3 1 3 4653 7526 A 3 44100 0 0 001B925C B8DBDF58 00000000 0x000 151870']},
    ])
    assert aud_gap['audio_delta'] is None and aud_gap['audio_incomplete'] is True
    aud_bad = compute_audio_delta([
        {'audio_ur': 4, 'audio_lines': ['x y z a b 1 2 BAD']},
        {'audio_ur': 4, 'audio_lines': ['x y z a b 1 2 BAD']},
    ])
    assert aud_bad['audio_delta'] is None and aud_bad['audio_incomplete'] is True
    # Path traversal and absolute labels must be rejected
    for bad_lbl in ('../evil', '/tmp/abs', 'a/b', '', '..'):
        try:
            _validate_label(bad_lbl)
            raise AssertionError(f'must reject {bad_lbl!r}')
        except ValueError:
            pass
    # PID change and sparse heartbeats must invalidate window
    ok_pid, r_pid = validate_window(
        1, 10_000_000_001,
        [{'dev_ns': 1, 'layer_count': 1}, {'dev_ns': 10_000_000_001, 'layer_count': 1}],
        {'window_dur_s': 20.0, 'frames_in_window': 600, 'zero_overlap_polls': 0},
        {'hb_lines': 1}, False, True, start_pid='123', end_pid='999'
    )
    assert not ok_pid and any('pid_changed' in x for x in r_pid) and any('sparse_hb_logs' in x for x in r_pid)

    # 6. Invalid degenerate samples MUST be rejected by validate_window
    ok_bad, reasons = validate_window(
        0, 0,
        [{'dev_ns': 0, 'layer_count': 0}, {'dev_ns': 0, 'layer_count': 0}],
        {'window_dur_s': 0.0, 'frames_in_window': 0, 'zero_overlap_polls': 0},
        {'hb_lines': 0}, False, False
    )
    assert not ok_bad and 'invalid_monotonic_bounds' in reasons and 'missing_layers' in reasons and 'missing_hb_logs' in reasons, reasons
    print("bench_sf selftest passed: exact sliding-window, rollover, PID/path/Z-order/audio-gap checks OK")

if __name__ == '__main__':
    if len(sys.argv) >= 2 and sys.argv[1] == '--selftest':
        selftest()
    else:
        pkg = sys.argv[3] if len(sys.argv) > 3 else 'com.fongmi.android.tv'
        sample_window(sys.argv[1], float(sys.argv[2]) if len(sys.argv) > 2 else 22.0, package=pkg)
