"""Compare Phase 2 benchmark JSON artifacts across Baseline A, Baseline B, and Optimized C."""

from __future__ import annotations

import argparse
import csv
import json
from pathlib import Path


def pct_change(old_val: float | None, new_val: float | None, higher_is_better: bool = True) -> str:
    if old_val is None or new_val is None or old_val == 0:
        return "N/A"
    delta = ((new_val - old_val) / old_val) * 100.0
    if not higher_is_better:
        # For latency/SQL queries, negative delta means reduction (improvement)
        reduction = ((old_val - new_val) / old_val) * 100.0
        sign = "-" if reduction >= 0 else "+"
        return f"{sign}{abs(reduction):.1f}%"
    sign = "+" if delta >= 0 else ""
    return f"{sign}{delta:.1f}%"


def generate_comparison(results_dir: Path) -> str:
    raw = json.loads((results_dir / "raw_benchmarks.json").read_text(encoding="utf-8"))
    versions = raw["versions"]
    scenarios = raw["scenarios"]

    a_map = {s["id"]: s for s in versions.get("baseline_a", {}).get("scenarios", [])}
    b_map = {s["id"]: s for s in versions.get("baseline_b", {}).get("scenarios", [])}
    c_map = {s["id"]: s for s in versions.get("optimized_c", {}).get("scenarios", [])}

    csv_rows = []
    md = [
        "# Báo cáo Đối chiếu Thực nghiệm Benchmark: Baseline A vs Baseline B vs Optimized C",
        "",
        f"- **Thời gian chạy (UTC)**: `{raw['generated_at_utc']}`",
        f"- **Môi trường**: {raw['environment']['os']} | CPU `{raw['environment']['cpu_logical_cores']}` luồng | RAM `{raw['environment']['ram_total_gb']} GiB` | `{raw['environment']['java_version']}`",
        f"- **Baseline A**: `{versions['baseline_a']['commit']}` ({versions['baseline_a']['label']})",
        f"- **Baseline B**: `{versions['baseline_b']['commit']}` ({versions['baseline_b']['label']})",
        f"- **Optimized C**: `{versions['optimized_c']['commit']}` ({versions['optimized_c']['label']})",
        "",
        "## 1. Bảng So sánh Tổng hợp RPS & Độ trễ P95 (BM01 – BM12)",
        "",
        "| Mã | Kịch bản | Users | RPS (A) | RPS (B) | RPS (C) | Cải thiện RPS (B→C) | Cải thiện RPS (A→C) | P95 ms (A) | P95 ms (B) | P95 ms (C) | Giảm P95 (B→C) |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]

    for sc_meta in scenarios:
        sid = sc_meta["id"]
        sa = a_map.get(sid)
        sb = b_map.get(sid)
        sc = c_map.get(sid)

        rps_a = sa["rps"] if sa else None
        rps_b = sb["rps"] if sb else None
        rps_c = sc["rps"] if sc else None
        p95_a = sa["p95_ms"] if sa else None
        p95_b = sb["p95_ms"] if sb else None
        p95_c = sc["p95_ms"] if sc else None
        users = (sc or sb or sa)["concurrency"]

        md.append(
            f"| {sid} | {sc_meta['name']} | {users} | "
            f"{rps_a if rps_a is not None else 'N/A'} | "
            f"{rps_b if rps_b is not None else 'N/A'} | "
            f"{rps_c if rps_c is not None else 'N/A'} | "
            f"{pct_change(rps_b, rps_c, True)} | "
            f"{pct_change(rps_a, rps_c, True)} | "
            f"{p95_a if p95_a is not None else 'N/A'} | "
            f"{p95_b if p95_b is not None else 'N/A'} | "
            f"{p95_c if p95_c is not None else 'N/A'} | "
            f"{pct_change(p95_b, p95_c, False)} |"
        )

        csv_rows.append({
            "scenario_id": sid,
            "scenario_name": sc_meta["name"],
            "concurrency": users,
            "rps_a": rps_a,
            "rps_b": rps_b,
            "rps_c": rps_c,
            "rps_improvement_b_to_c": pct_change(rps_b, rps_c, True),
            "rps_improvement_a_to_c": pct_change(rps_a, rps_c, True),
            "p95_a_ms": p95_a,
            "p95_b_ms": p95_b,
            "p95_c_ms": p95_c,
            "p95_reduction_b_to_c": pct_change(p95_b, p95_c, False),
            "sql_queries_c": sc.get("sql_queries") if sc else None,
            "cache_hit_rate_c": sc.get("cache_hit_rate") if sc else None,
        })

    with (results_dir / "comparison_summary.csv").open("w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=list(csv_rows[0].keys()))
        writer.writeheader()
        writer.writerows(csv_rows)

    md.extend([
        "",
        "## 2. Chi tiết Tài nguyên, SQL Telemetry, Cache & Tính Đúng đắn trên Optimized C",
        "",
        "| Mã | Avg ms | P50 ms | P95 ms | P99 ms | Lỗi hệ thống (%) | CPU (%) | RAM (MB) | SQL Queries | Cache Hit Ratio | Oversell | Duplicate |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ])

    for sc_meta in scenarios:
        sid = sc_meta["id"]
        sc = c_map.get(sid)
        if not sc:
            continue
        hit_str = f"{sc['cache_hit_rate'] * 100:.1f}%" if sc.get("cache_hit_rate") is not None else "N/A"
        md.append(
            f"| {sid} | {sc['avg_ms']} | {sc['p50_ms']} | {sc['p95_ms']} | {sc['p99_ms']} | "
            f"{sc['system_error_pct']}% | {sc['cpu_pct']}% | {sc['ram_mb']} | "
            f"{sc.get('sql_queries', 'N/A')} | {hit_str} | "
            f"{sc.get('oversell_count', 0)} | {sc.get('duplicate_orders', 0)} |"
        )

    out_text = "\n".join(md) + "\n"
    (results_dir / "COMPARISON_REPORT.md").write_text(out_text, encoding="utf-8")
    return out_text


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results_dir", type=Path)
    args = parser.parse_args()
    print(generate_comparison(args.results_dir))
