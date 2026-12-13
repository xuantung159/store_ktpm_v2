"""Build a comparison table from Kaggle run folders without inventing results.

Example:
    python performance/compare_runs.py --runs /path/to/run1 /path/to/run2 --output E4-E8.md
"""

import argparse
import csv
import json
import statistics
from pathlib import Path


def read_run(run_dir):
    metadata_path = run_dir / "metadata.json"
    summary_path = run_dir / "summary.csv"
    if not metadata_path.is_file() or not summary_path.is_file():
        raise ValueError(f"{run_dir} must contain metadata.json and summary.csv")
    metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
    with summary_path.open(encoding="utf-8-sig", newline="") as stream:
        rows = list(csv.DictReader(stream))
    if not rows:
        raise ValueError(f"No measurement rows in {summary_path}")
    result = next((row for row in rows if row.get("phase") == "main"), rows[-1])
    experiment = metadata.get("experiment", {})
    configuration = experiment.get("configuration", {})
    application = configuration.get("application", {})
    return {
        "experiment": experiment.get("experiment_id", "baseline"),
        "scenario": experiment.get("scenario", result.get("phase", "unknown")),
        "cache": configuration.get("product_cache_enabled") or application.get("PRODUCT_CACHE_ENABLED", ""),
        "invalidation": configuration.get("product_cache_invalidation_mode") or
                        application.get("PRODUCT_CACHE_INVALIDATION_MODE", ""),
        "order_search": configuration.get("order_search_mode") or application.get("ORDER_SEARCH_MODE", ""),
        "product_search": configuration.get("product_search_mode") or
                          application.get("PRODUCT_SEARCH_MODE", ""),
        "rate_limit": configuration.get("rate_limit_backend") or application.get("RATE_LIMIT_BACKEND", ""),
        "auth_user_cache": configuration.get("auth_user_cache_enabled") or
                           application.get("AUTH_USER_CACHE_ENABLED", ""),
        "order_write_pct": configuration.get("order_write_percent", ""),
        "users": result.get("users", ""),
        "duration_s": result.get("duration_seconds", ""),
        "requests": result.get("requests", ""),
        "failures": result.get("failures", ""),
        "rps": result.get("rps", ""),
        "p95_ms": result.get("p95_ms", ""),
        "p99_ms": result.get("p99_ms", ""),
        "git_commit": metadata.get("git_commit", ""),
        "run_dir": str(run_dir),
    }


def render(rows):
    columns = [
        ("experiment", "Experiment"), ("scenario", "Scenario"),
        ("cache", "Product cache"), ("invalidation", "Invalidation"),
        ("order_search", "Order search"), ("product_search", "Product search"),
        ("rate_limit", "Rate limit"), ("auth_user_cache", "Auth cache"),
        ("order_write_pct", "Order writes %"), ("users", "Users"),
        ("duration_s", "Seconds"), ("requests", "Requests"),
        ("failures", "Failures"), ("rps", "RPS"),
        ("p95_ms", "p95 ms"), ("p99_ms", "p99 ms"),
        ("git_commit", "Commit"), ("run_dir", "Run directory"),
    ]
    lines = ["# Kaggle experiment comparison", "",
             "Values come from the saved run metadata and Locust summary CSVs.", "",
             "## Individual runs", "",
             "| " + " | ".join(title for _, title in columns) + " |",
             "|" + "|".join("---" for _ in columns) + "|"]
    for row in rows:
        lines.append("| " + " | ".join(str(row[key]).replace("|", "\\|").replace("\n", " ")
                                       for key, _ in columns) + " |")
    group_fields = ("experiment", "scenario", "cache", "invalidation", "order_search",
                    "product_search", "rate_limit", "auth_user_cache", "order_write_pct", "users", "duration_s")
    groups = {}
    for row in rows:
        groups.setdefault(tuple(row[field] for field in group_fields), []).append(row)
    lines += ["", "## Median and range by configuration", "",
              "Runs are grouped only when their workload and application settings match.", "",
              "| Experiment | Scenario | Cache | Invalidation | Order search | Product search | Rate limit | Auth cache | "
              "Writes % | Users | Seconds | RPS median [min, max] | p95 median [min, max] ms | "
              "p99 median [min, max] ms | Failures |",
              "|---|---|---|---|---|---|---|---|---:|---:|---:|---:|---:|---:|---:|"]
    for key, group in groups.items():
        values = {field: [float(row[field]) for row in group if row[field] not in ("", None)]
                  for field in ("rps", "p95_ms", "p99_ms")}
        formatted = {}
        for field, numbers in values.items():
            formatted[field] = (f"{statistics.median(numbers):.2f} "
                                f"[{min(numbers):.2f}, {max(numbers):.2f}]" if numbers else "")
        fields = [str(value) for value in key]
        failures = ", ".join(str(row["failures"]) for row in group)
        lines.append("| " + " | ".join(fields + [formatted["rps"], formatted["p95_ms"],
                                                   formatted["p99_ms"], failures]) + " |")
    lines += ["", "Run each case three times before treating the median/range as a completed experiment."]
    lines.append("")
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runs", nargs="+", required=True, type=Path)
    parser.add_argument("--output", type=Path, help="write Markdown here; defaults to stdout")
    args = parser.parse_args(argv)
    rows = [read_run(path) for path in args.runs]
    markdown = render(rows)
    if args.output:
        args.output.write_text(markdown, encoding="utf-8")
    else:
        print(markdown)


if __name__ == "__main__":
    main()
