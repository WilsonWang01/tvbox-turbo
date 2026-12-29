"""
Two-tier trending ranking engine for Android TV media shelves.

Design goals:
- Tier 1 (real-time / weekly / theatrical / subtype recent hot charts) strictly dominates.
- Tier 1.5 (actively airing weekly timelines / ongoing series) sits above completed classics.
- Tier 2 (cumulative / 3-day rank lists mixing evergreen classics) is strictly capped.
- Year guard blocks much-older same-name remakes from hijacking current Tier-1 entries.
- Head deduplication prevents duplicate same-title cards within +/-1 year.
"""

from __future__ import annotations

import math
import re
from typing import Dict, Iterable, List, Optional, Tuple

PUNCT = re.compile(r"[\s·：:，,。！!（）()？?\-—_\"'“”《》]+")
SUFFIX = re.compile(
    r"(国语|普通话|汉语普通话|粤语|英语|中配|中文|AI短剧|AI漫剧|漫剧|短剧|真人剧|202[4567])(版)?$",
    re.I,
)
YEAR_END = re.compile(r"[（(](?:19|20)[0-9]{2}[）)]$")
SEASON_CN = re.compile(r"第([一二三四五六七八九十0-9]+)[季部]")
DIGITS = "零一二三四五六七八九"


def _parse_cn(s: str) -> int:
    if s.isdigit():
        return int(s)
    if s == "十":
        return 10
    if len(s) == 1:
        return max(0, DIGITS.find(s))
    if len(s) == 2 and s[0] == "十":
        return 10 + max(0, DIGITS.find(s[1]))
    if len(s) == 2 and s[1] == "十":
        return max(1, DIGITS.find(s[0])) * 10
    return 0


def norm_title(raw: str) -> str:
    if not raw:
        return ""
    t = YEAR_END.sub("", raw.strip())
    t = SUFFIX.sub("", t)
    t = SEASON_CN.sub(lambda m: f"s{_parse_cn(m.group(1))}" if _parse_cn(m.group(1)) > 0 else m.group(0), t)
    t = PUNCT.sub("", t).lower()
    t = SUFFIX.sub("", t)
    return t


def add_board_entry(
    bucket: Dict[str, dict],
    title: str,
    rank_idx: int,
    base_pts: float,
    floor_pts: float,
    max_n: int,
    tag: str,
    tier: int,
    extra_bonus: float = 0.0,
    subtitle: str = "",
) -> None:
    """
    tier=1  -> Tier 1 (recent hot / weekly / showing / subtype hot), capped at 340.
    tier=15 -> Tier 1.5 (actively airing series timeline), capped at 135.
    tier=2  -> Tier 2 (cumulative / evergreen mixed rank), capped at 88.
    """
    k = norm_title(title)
    if not k:
        return
    if max_n > 1:
        pts = base_pts - (base_pts - floor_pts) * min(max_n - 1, max(0, rank_idx)) / float(max_n - 1)
    else:
        pts = float(base_pts)
    pts += extra_bonus

    is_t1 = tier == 1
    is_air = tier == 15
    prev = bucket.get(k)
    if prev is None:
        cap = 340.0 if is_t1 else (130.0 if is_air else 85.0)
        bucket[k] = {
            "pts": round(min(cap, pts), 2),
            "srcs": [tag],
            "title": title,
            "has_t1": is_t1,
            "has_air": is_air,
            "best_rank": rank_idx + 1,
            "sub": subtitle,
        }
        return

    prev["best_rank"] = min(prev["best_rank"], rank_idx + 1)
    if is_t1:
        prev["has_t1"] = True
    if is_air:
        prev["has_air"] = True
    if subtitle and not prev["sub"]:
        prev["sub"] = subtitle

    if tag not in prev["srcs"]:
        prev["srcs"].append(tag)
        if prev["has_t1"]:
            add_b = 18.0 if is_t1 else (8.0 if is_air else 4.0)
            prev["pts"] = round(min(340.0, max(prev["pts"], pts) + add_b), 2)
        elif prev["has_air"]:
            add_b = 8.0 if is_air else 4.0
            prev["pts"] = round(min(135.0, max(prev["pts"], pts) + add_b), 2)
        else:
            prev["pts"] = round(min(88.0, max(prev["pts"], pts) + 4.0), 2)
    else:
        cap = 340.0 if prev["has_t1"] else (135.0 if prev["has_air"] else 88.0)
        prev["pts"] = round(min(cap, max(prev["pts"], pts)), 2)


def score_item(
    bucket_map: Dict[str, dict],
    base_cat: str,
    title: str,
    year: int,
    grade_x10: int,
    vote_count: int = 0,
    source_count: int = 1,
    update_rank: int = 9999,
    cur_year: int = 2026,
) -> Tuple[int, float, bool, bool]:
    """
    Returns (hot_byte_0_255, raw_score, matched_tier1, matched_airing).
    """
    if year > cur_year:
        year = cur_year
    nt = norm_title(title)
    info = bucket_map.get(nt) if nt else None

    if info is not None:
        srcs_cand = info.get("srcs") or []
        sub = info.get("sub") or ""
        ym = re.match(r"((?:19|20)\d{2})", sub)
        board_yr = int(ym.group(1)) if ym else 0
        only_mgtv_or_bili = all(s.startswith(("mgtv_", "bili_")) for s in srcs_cand)
        has_bili_air = any(s.startswith("bili_tl_") or s.endswith("_air") for s in srcs_cand)
        if info.get("has_t1"):
            ref_yr = board_yr if board_yr > 0 else cur_year
            if 0 < year < ref_yr - 1 and not has_bili_air:
                info = None
            elif only_mgtv_or_bili and not has_bili_air and 0 < year < cur_year - 1:
                info = None

    bpts = float(info["pts"]) if info else 0.0
    has_t1 = bool(info and info.get("has_t1"))
    has_air = bool(info and info.get("has_air"))

    rpts = 0.0
    if 20 <= grade_x10 <= 100:
        conf = min(1.0, max(0.55, math.log10(vote_count + 1.0) / 3.5)) if vote_count > 0 else 0.85
        rpts = ((grade_x10 - 50) * 2.2 if grade_x10 >= 50 else (grade_x10 - 55) * 1.8) * conf
        rpts = min(95.0, rpts)

    if not has_t1:
        if has_air:
            if year <= cur_year - 3:
                rpts *= 0.65
        elif base_cat == "variety":
            if year == cur_year - 2:
                rpts *= 0.55
            elif year <= 0 or year <= cur_year - 3:
                rpts *= 0.25
        else:
            if year == cur_year - 2:
                rpts *= 0.72
            elif year <= 0 or year <= cur_year - 3:
                rpts *= 0.35

    if has_t1:
        ypts = 35 if year >= cur_year else (15 if year == cur_year - 1 else (-5 if year == cur_year - 2 else (0 if year <= 0 else -20)))
    elif has_air:
        ypts = 20 if year >= cur_year else (8 if year == cur_year - 1 else -5)
    else:
        if year >= cur_year:
            ypts = 35
        elif year == cur_year - 1:
            ypts = 5
        elif year == cur_year - 2:
            ypts = -55 if base_cat == "variety" else -30
        elif year <= 0:
            ypts = -55
        else:
            ypts = -130 if base_cat == "variety" else -105

    spts = min(30, max(0, source_count - 1) * 10)
    if update_rank < 100:
        fpts = max(0, 22 - update_rank // 5)
    elif update_rank < 450:
        fpts = max(0, 12 - (update_rank - 100) // 30)
    else:
        fpts = 0

    raw = bpts + rpts + ypts + spts + fpts
    scaled = max(0, min(255, int(round((raw + 100.0) * 255.0 / 510.0))))
    return scaled, raw, has_t1, has_air


def dedup_head(items: List[dict], head_limit: int = 250) -> List[dict]:
    """
    Expects items pre-sorted descending by score. Moves duplicate same-title
    entries within +/-1 year (or missing year) behind the first head window.
    """
    limit = min(len(items), head_limit)
    seen: Dict[str, List[int]] = {}
    kept: List[dict] = []
    deferred: List[dict] = []

    for it in items[:limit]:
        nt = norm_title(str(it.get("title") or ""))
        yr = int(it.get("year") or 0)
        dup = False
        if len(nt) >= 2:
            prev_yrs = seen.get(nt, [])
            for py in prev_yrs:
                if yr > 0 and py > 0 and abs(yr - py) <= 1:
                    dup = True
                    break
                if yr == 0 or py == 0:
                    dup = True
                    break
            if not dup:
                seen.setdefault(nt, []).append(yr)
        (deferred if dup else kept).append(it)

    return kept + deferred + items[limit:]


def build_compact_runtime_boards(buckets: Dict[str, Dict[str, dict]]) -> Dict[str, Dict[str, int]]:
    compact: Dict[str, Dict[str, int]] = {
        "movie": {},
        "teleplay": {},
        "variety": {},
        "anime": {},
        "doc": {},
    }
    for bkey, bmap in buckets.items():
        if bkey == "movie":
            cat = "movie"
        elif bkey.startswith("teleplay"):
            cat = "teleplay"
        elif bkey.startswith("variety"):
            cat = "variety"
        elif bkey.startswith("anime"):
            cat = "anime"
        else:
            cat = "doc"
        dst = compact[cat]
        for nt, info in bmap.items():
            sc = min(255, int(round(info["pts"] * 0.70)))
            if sc > dst.get(nt, 0):
                dst[nt] = sc
    return compact
