#!/usr/bin/env python3
"""
Fetches public trending chart signals from Douban, Maoyan, MangoTV, Baidu,
and Bilibili using only Python stdlib, producing region/category-isolated
buckets compatible with rank_engine.py and HotBoardsLoader.java.

Note: This script fetches public chart metadata (titles, ranks, ratings) ONLY.
It does NOT fetch or redistribute any copyrighted media files or stream URLs.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import time
import urllib.request
from typing import Dict, List

from rank_engine import add_board_entry, build_compact_runtime_boards


def http_get_json(url: str, referer: str = "", ua: str = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)") -> dict:
    headers = {"User-Agent": ua}
    if referer:
        headers["Referer"] = referer
    req = urllib.request.Request(url, headers=headers)
    for _ in range(2):
        try:
            with urllib.request.urlopen(req, timeout=12) as resp:
                return json.loads(resp.read().decode("utf-8", "replace"))
        except Exception:
            time.sleep(0.5)
    return {}


def parse_regions(subtitle: str) -> str:
    parts = [p.strip() for p in (subtitle or "").split("/")]
    return parts[1] if len(parts) >= 2 else ""


def dispatch_regions(score_cat: str, subtitle: str) -> List[str]:
    reg = parse_regions(subtitle)
    if score_cat == "anime":
        if any(w in reg for w in ("中国大陆", "中国香港", "中国台湾")):
            return ["anime_cn"]
        if "日本" in reg:
            return ["anime_jp"]
        if any(w in reg for w in ("美国", "英国", "加拿大", "澳大利亚", "法国", "德国", "波兰", "爱尔兰")):
            return ["anime_us"]
        return ["anime_other"]
    if score_cat == "variety":
        return ["variety_cn"] if "中国大陆" in reg else ["variety_gl"]
    if score_cat == "teleplay":
        if "中国香港" in reg:
            return ["teleplay_hk", "teleplay_cn"] if "中国大陆" in reg else ["teleplay_hk"]
        if "中国台湾" in reg:
            return ["teleplay_tw"]
        if "中国大陆" in reg:
            return ["teleplay_cn"]
        if "韩国" in reg:
            return ["teleplay_kr"]
        if "日本" in reg:
            return ["teleplay_jp"]
        if any(w in reg for w in ("美国", "英国", "加拿大", "澳大利亚", "爱尔兰", "法国", "德国", "西班牙", "意大利")):
            return ["teleplay_us"]
        return ["teleplay_other"]
    return [score_cat]


def fetch_all(cur_year: int) -> dict:
    bucket_names = [
        "movie",
        "teleplay_cn", "teleplay_hk", "teleplay_tw", "teleplay_kr", "teleplay_us", "teleplay_jp", "teleplay_other",
        "variety_cn", "variety_gl",
        "anime_cn", "anime_jp", "anime_us", "anime_other",
        "doc",
    ]
    buckets: Dict[str, Dict[str, dict]] = {b: {} for b in bucket_names}

    def put_db(items: List[dict], targets: List[str], base: float, floor: float, tag: str, extra: float, score_cat: str, by_region: bool = False) -> None:
        max_n = max(1, len(items))
        for idx, it in enumerate(items):
            t = it.get("title") or ""
            sub = it.get("card_subtitle") or ""
            rv = float((it.get("rating") or {}).get("value") or 0.0)
            rbon = 12 if rv >= 8.5 else (8 if rv >= 8.0 else (4 if rv >= 7.5 else 0))
            cats = dispatch_regions(score_cat, sub) if by_region else targets
            for b in cats:
                add_board_entry(buckets[b], t, idx, base, floor, max_n, tag, tier=1, extra_bonus=extra + rbon, subtitle=sub)

    # 1. Douban real-time, weekly, theatrical, and verified subtype charts (no fake tv_hongkong)
    for cid, maxn, base, floor, tag, ex in [
        ("movie_real_time_hotest", 10, 240, 195, "db_mrt", 15),
        ("movie_weekly_best", 20, 238, 185, "db_mw", 15),
        ("movie_showing", 40, 222, 138, "db_ms", 5),
        ("movie_hot_gaia", 200, 205, 95, "db_mh", 0),
    ]:
        items: List[dict] = []
        for st in range(0, maxn, 20):
            d = http_get_json(f"https://m.douban.com/rexxar/api/v2/subject_collection/{cid}/items?start={st}&count=20", "https://m.douban.com/")
            chunk = d.get("subject_collection_items") or d.get("items") or []
            if not chunk:
                break
            items.extend(chunk)
            if st + len(chunk) >= int(d.get("total") or 0):
                break
            time.sleep(0.18)
        put_db(items[:maxn], ["movie"], base, floor, tag, ex, "movie")

    for cid, maxn, base, floor, tag, ex in [
        ("tv_real_time_hotest", 10, 240, 195, "db_trt", 15),
        ("tv_chinese_best_weekly", 20, 238, 188, "db_tc", 15),
        ("tv_global_best_weekly", 20, 235, 182, "db_tg", 12),
        ("tv_hot", 240, 200, 90, "db_th", 0),
    ]:
        items = []
        for st in range(0, maxn, 20):
            d = http_get_json(f"https://m.douban.com/rexxar/api/v2/subject_collection/{cid}/items?start={st}&count=20", "https://m.douban.com/")
            chunk = d.get("subject_collection_items") or d.get("items") or []
            if not chunk:
                break
            items.extend(chunk)
            if st + len(chunk) >= int(d.get("total") or 0):
                break
            time.sleep(0.18)
        put_db(items[:maxn], [], base, floor, tag, ex, "teleplay", by_region=True)

    for tp, bkey, base, floor, tag in [
        ("tv_domestic", "teleplay_cn", 226, 130, "db_tcn"),
        ("tv_american", "teleplay_us", 226, 128, "db_tus"),
        ("tv_korean", "teleplay_kr", 226, 132, "db_tkr"),
        ("tv_japanese", "teleplay_jp", 226, 132, "db_tjp"),
    ]:
        d = http_get_json(f"https://m.douban.com/rexxar/api/v2/subject/recent_hot/tv?start=0&limit=50&category=tv&type={tp}", "https://m.douban.com/")
        put_db(d.get("items") or [], [bkey], base, floor, tag, 6, "teleplay")

    sh_items: List[dict] = []
    for st in range(0, 80, 20):
        d = http_get_json(f"https://m.douban.com/rexxar/api/v2/subject_collection/show_hot/items?start={st}&count=20", "https://m.douban.com/")
        chunk = d.get("subject_collection_items") or []
        if not chunk:
            break
        sh_items.extend(chunk)
        if st + len(chunk) >= int(d.get("total") or 0):
            break
    put_db(sh_items, [], 228, 118, "db_sh", 10, "variety", by_region=True)

    for tp, bkey, base, floor, tag in [
        ("show_domestic", "variety_cn", 230, 138, "db_vcn"),
        ("show_foreign", "variety_gl", 228, 132, "db_vgl"),
    ]:
        d = http_get_json(f"https://m.douban.com/rexxar/api/v2/subject/recent_hot/tv?start=0&limit=50&category=show&type={tp}", "https://m.douban.com/")
        put_db(d.get("items") or [], [bkey], base, floor, tag, 8, "variety")

    d_ani = http_get_json("https://m.douban.com/rexxar/api/v2/subject/recent_hot/tv?start=0&limit=60&category=tv&type=tv_animation", "https://m.douban.com/")
    put_db(d_ani.get("items") or [], [], 235, 138, "db_ani", 12, "anime", by_region=True)

    d_doc = http_get_json("https://m.douban.com/rexxar/api/v2/subject/recent_hot/tv?start=0&limit=50&category=tv&type=tv_documentary", "https://m.douban.com/")
    put_db(d_doc.get("items") or [], ["doc"], 232, 132, "db_doc", 10, "doc")

    # 2. Maoyan theatrical box office
    d_my = http_get_json("https://piaofang.maoyan.com/dashboard-ajax/movie?orderType=0", "https://piaofang.maoyan.com/dashboard/movie", "Mozilla/5.0")
    ml = (d_my.get("movieList") or {}).get("list") or []
    for idx, x in enumerate(ml):
        nm = (x.get("movieInfo") or {}).get("movieName") or ""
        if nm:
            add_board_entry(buckets["movie"], nm, idx, 195 if idx < 20 else 150, 95, max(1, len(ml)), "maoyan", tier=1)

    # 3. MangoTV recent hits (>= cur_year - 1)
    min_yr = str(cur_year - 1)
    for ch, bkey, tag in [("1", "variety_cn", "mgtv_v"), ("2", "teleplay_cn", "mgtv_t"), ("50", "anime_cn", "mgtv_a")]:
        d_mg = http_get_json(f"https://pianku.api.mgtv.com/rider/list/pcweb/v3?platform=pcweb&channelId={ch}&pn=1&pc=40&kind=a1&area=a1&year=all&chargeInfo=a1&sort=c2", "https://www.mgtv.com/")
        docs = (d_mg.get("data") or {}).get("hitDocs") or []
        for idx, x in enumerate(docs):
            nm = x.get("title") or ""
            yr = str(x.get("year") or "")
            if nm and (not yr or yr >= min_yr):
                add_board_entry(buckets[bkey], nm, idx, 178, 108, max(1, len(docs)), tag, tier=1)

    # 4. Baidu hot charts
    for tab, bkey, tag in [("movie", "movie", "baidu_m"), ("teleplay", "teleplay_cn", "baidu_t")]:
        d_bd = http_get_json(f"https://top.baidu.com/api/board?platform=wise&tab={tab}", "https://top.baidu.com/")
        try:
            items = d_bd["data"]["cards"][0]["content"][0]["content"]
            for idx, x in enumerate(items):
                nm = x.get("title") or x.get("query") or x.get("word") or ""
                if nm:
                    add_board_entry(buckets[bkey], nm, idx, 190, 125, max(1, len(items)), tag, tier=1)
        except Exception:
            pass

    # 5. Bilibili active timelines (Tier 1.5) & 3-day ranks (Tier 2 capped)
    for tp, bkey, tag in [(4, "anime_cn", "bili_tl_gc"), (1, "anime_jp", "bili_tl_a")]:
        d_tl = http_get_json(f"https://api.bilibili.com/pgc/web/timeline?types={tp}&before=6&after=0", "https://www.bilibili.com/")
        seen = set()
        tl_i = 0
        for day in d_tl.get("result") or []:
            for ep in day.get("episodes") or []:
                nm = ep.get("title") or ""
                if nm and nm not in seen:
                    seen.add(nm)
                    add_board_entry(buckets[bkey], nm, tl_i, 128, 95, 40, tag, tier=15)
                    tl_i += 1

    for st, bkey, tag in [(1, "anime_jp", "bili_a"), (2, "movie", "bili_m"), (3, "doc", "bili_d"), (4, "anime_cn", "bili_gc"), (5, "teleplay_cn", "bili_t")]:
        d_bl = http_get_json(f"https://api.bilibili.com/pgc/web/rank/list?season_type={st}&day=3", "https://www.bilibili.com/")
        lst = (d_bl.get("result") or {}).get("list") or []
        for idx, x in enumerate(lst):
            nm = x.get("title") or ""
            idx_show = (x.get("new_ep") or {}).get("index_show") or ""
            is_air = ("更新至" in idx_show) and st in (1, 4, 5)
            if nm:
                if is_air:
                    add_board_entry(buckets[bkey], nm, idx, 125, 85, max(1, len(lst)), tag + "_air", tier=15)
                else:
                    add_board_entry(buckets[bkey], nm, idx, 82, 35, max(1, len(lst)), tag, tier=2)

    return {
        "updated_at": int(time.time()),
        "year": cur_year,
        "buckets": buckets,
        "boards": build_compact_runtime_boards(buckets),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Fetch two-tier trending boards for TVBox Turbo.")
    parser.add_argument("--out-raw", default="hot_boards_raw.json")
    parser.add_argument("--out-box", default="hot_boards_box.json")
    parser.add_argument("--year", type=int, default=int(time.strftime("%Y")))
    args = parser.parse_args()

    data = fetch_all(args.year)
    with open(args.out_raw, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    with open(args.out_box, "w", encoding="utf-8") as f:
        json.dump({"updated_at": data["updated_at"], "boards": data["boards"]}, f, ensure_ascii=False, separators=(",", ":"))
    print(f"Saved {args.out_raw} and {args.out_box} ({os.path.getsize(args.out_box)} bytes)")
    for cat, cmap in data["boards"].items():
        print(f"  {cat:10s}: {len(cmap)} entries")


if __name__ == "__main__":
    main()
