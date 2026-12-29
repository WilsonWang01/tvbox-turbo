import unittest

from rank_engine import add_board_entry, dedup_head, norm_title, score_item


class RankEngineTests(unittest.TestCase):
    def test_norm_title_seasons_and_suffixes(self):
        self.assertEqual(norm_title("凡人修仙传 第一季 (2020)"), norm_title("凡人修仙传s1"))
        self.assertEqual(norm_title("悲惨世界2026"), "悲惨世界")
        self.assertEqual(norm_title("某某：第十二季"), "某某s12")

    def test_tier1_strictly_above_tier2_classic(self):
        bucket = {}
        add_board_entry(bucket, "2026新番A", 0, 235, 138, 40, "db_ani", tier=1)
        add_board_entry(bucket, "经典老番B", 0, 82, 35, 40, "bili_gc", tier=2)

        _, raw_new, t1_new, _ = score_item(bucket, "anime", "2026新番A", 2026, 72, cur_year=2026)
        _, raw_old, t1_old, _ = score_item(bucket, "anime", "经典老番B", 2011, 98, cur_year=2026)
        self.assertTrue(t1_new)
        self.assertFalse(t1_old)
        self.assertGreater(raw_new, raw_old + 150)

    def test_year_guard_blocks_old_same_name_remake(self):
        bucket = {}
        add_board_entry(bucket, "悲惨世界", 0, 240, 195, 10, "db_mrt", tier=1, subtitle="2026 / 法国 / 剧情")

        _, raw_2026, t1_2026, _ = score_item(bucket, "movie", "悲惨世界2026", 2026, 84, cur_year=2026)
        _, raw_1958, t1_1958, _ = score_item(bucket, "movie", "悲惨世界", 1958, 88, cur_year=2026)
        self.assertTrue(t1_2026)
        self.assertFalse(t1_1958)
        self.assertGreater(raw_2026, raw_1958 + 200)

    def test_airing_series_sits_between_tier1_and_completed_old(self):
        bucket = {}
        add_board_entry(bucket, "当季热播", 0, 235, 138, 40, "db_ani", tier=1)
        add_board_entry(bucket, "连载年番", 0, 128, 95, 40, "bili_tl_gc", tier=15)
        add_board_entry(bucket, "完结老番", 0, 82, 35, 40, "bili_gc", tier=2)

        _, r_t1, _, _ = score_item(bucket, "anime", "当季热播", 2026, 75, cur_year=2026)
        _, r_air, _, is_air = score_item(bucket, "anime", "连载年番", 2020, 80, cur_year=2026)
        _, r_t2, _, _ = score_item(bucket, "anime", "完结老番", 2018, 95, cur_year=2026)
        self.assertTrue(is_air)
        self.assertGreater(r_t1, r_air)
        self.assertGreater(r_air, r_t2)

    def test_dedup_head_defers_adjacent_year_duplicate(self):
        items = [
            {"title": "奥德赛", "year": 2026, "score": 372},
            {"title": "奥德赛", "year": 2025, "score": 350},
            {"title": "峡湾", "year": 2026, "score": 340},
        ]
        out = dedup_head(items, head_limit=10)
        self.assertEqual([x["title"] for x in out], ["奥德赛", "峡湾", "奥德赛"])


if __name__ == "__main__":
    unittest.main()
