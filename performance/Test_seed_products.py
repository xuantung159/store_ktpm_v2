"""Test the offline seed script; do not connect to MySQL or generate performance data."""

import unittest

from performance.seed_products import MAX_COUNT, MIN_COUNT, build_sql


class SeedProductsTest(unittest.TestCase):
    def test_sql_starts_with_the_requested_count(self):
        sql = build_sql(50_000)
        self.assertTrue(sql.startswith("SET @seed_count = 50000;\n"))
        self.assertIn("WITH RECURSIVE", sql)
        self.assertIn("OPENING_BALANCE", sql)

    def test_boundaries_are_accepted(self):
        for count in (MIN_COUNT, MAX_COUNT):
            self.assertIn(f"SET @seed_count = {count};", build_sql(count))

    def test_rejects_counts_outside_the_allowed_range_or_wrong_type(self):
        for bad in (0, MIN_COUNT - 1, MAX_COUNT + 1, -5, "100000", 1.5, True, None):
            with self.subTest(count=bad), self.assertRaises(ValueError):
                build_sql(bad)


if __name__ == "__main__":
    unittest.main()