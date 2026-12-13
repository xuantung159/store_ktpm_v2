"""Seed 1,000-1,000,000 demo products into MySQL for the E8 search experiment (Task 3.3).

Use the mysql client (as in performance/kaggle_run.py). If needed, set the password through the
MYSQL_PWD environment variable instead of passing it on the command line. Refuse to run if SEED-* products already exist.

    python performance/seed_products.py --count 100000 --database single_store_team
"""

import argparse
import subprocess
from pathlib import Path

SQL_FILE = Path(__file__).resolve().parent / "sql" / "Seed_products.sql"
MIN_COUNT = 1_000
MAX_COUNT = 1_000_000


def build_sql(count):
    if isinstance(count, bool) or not isinstance(count, int) or not MIN_COUNT <= count <= MAX_COUNT:
        raise ValueError(f"count must be an integer between {MIN_COUNT} and {MAX_COUNT}")
    return f"SET @seed_count = {count};\n" + SQL_FILE.read_text(encoding="utf-8")


def client_command(args):
    command = ["mysql", f"-u{args.user}", "--default-character-set=utf8mb4"]
    if args.host:
        command.append(f"-h{args.host}")
    if args.port:
        command.append(f"-P{args.port}")
    return command


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--count", type=int, default=100_000)
    parser.add_argument("--database", default="single_store_team")
    parser.add_argument("--user", default="root")
    parser.add_argument("--host", default="")
    parser.add_argument("--port", default="")
    args = parser.parse_args()
    sql = build_sql(args.count)  # validate parameters before accessing the database
    command = client_command(args)
    existing = subprocess.run(
        command + ["-N", args.database, "-e", "SELECT COUNT(*) FROM products WHERE sku LIKE 'SEED-%'"],
        check=True, capture_output=True, text=True).stdout.strip()
    if existing != "0":
        raise SystemExit(f"Found {existing} SEED-* products; use a new database instead of seeding again.")
    subprocess.run(command + [args.database], input=sql, text=True, check=True)
    print(f"Seeded {args.count} products into {args.database}.")


if __name__ == "__main__":
    main()
