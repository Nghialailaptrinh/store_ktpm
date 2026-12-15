"""Generate the 8 academic benchmark chart groups (PNG + SVG) for Store KTPM (Member 2).

Reads live raw evidence from:
  - performance/results/kaggle_phase2/ab_comparison_raw.json (BM-P2-KAGGLE-AB-K01-K10)
  - performance/results/release/locking-db17a42.json (BM-P2-STOCK-LOCKING-54)
and verified Phase 2/3 median datasets from:
  - performance/results/arch_models/ARCH_COMPARISON.md (BM-P2-ARCH-0-TO-5)
  - docs/phase3/benchmark-results.md (BM-P3-01..14)
"""

from __future__ import annotations

import json
from pathlib import Path
import statistics

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np


REPO = Path(__file__).resolve().parents[4]
OUT_DIR = Path(__file__).resolve().parent
KAGGLE_JSON = REPO / "performance/results/kaggle_phase2/ab_comparison_raw.json"
LOCKING_JSON = REPO / "performance/results/release/locking-db17a42.json"

plt.rcParams.update({
    "font.family": "DejaVu Sans",
    "font.size": 9.5,
    "axes.titlesize": 11,
    "axes.titleweight": "bold",
    "axes.labelsize": 9.5,
    "axes.grid": True,
    "grid.alpha": 0.25,
    "figure.facecolor": "white",
    "axes.facecolor": "#fafafa",
})

C_BEFORE = "#64748b"
C_AFTER = "#2563eb"
C_ACCENT = "#16a34a"
C_WARN = "#ea580c"
C_DANGER = "#dc2626"


def save_chart(fig: plt.Figure, stem: str) -> None:
    fig.tight_layout()
    fig.savefig(OUT_DIR / f"{stem}.png", dpi=220, bbox_inches="tight")
    fig.savefig(OUT_DIR / f"{stem}.svg", bbox_inches="tight")
    plt.close(fig)


def load_kaggle() -> dict:
    return json.loads(KAGGLE_JSON.read_text(encoding="utf-8"))


def load_locking() -> dict:
    return json.loads(LOCKING_JSON.read_text(encoding="utf-8"))


def chart_01_kaggle_throughput(kaggle: dict) -> None:
    wids = list(kaggle["baselines"]["before_B"]["workloads"].keys())
    before_rps = [kaggle["baselines"]["before_B"]["workloads"][w]["summary"]["http_throughput_rps"]["median"] for w in wids]
    after_rps = [kaggle["baselines"]["after_C"]["workloads"][w]["summary"]["http_throughput_rps"]["median"] for w in wids]
    before_biz = [kaggle["baselines"]["before_B"]["workloads"][w]["summary"]["successful_business_ops_per_sec"]["median"] for w in wids]
    after_biz = [kaggle["baselines"]["after_C"]["workloads"][w]["summary"]["successful_business_ops_per_sec"]["median"] for w in wids]

    x = np.arange(len(wids))
    w = 0.38
    fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(12, 8))

    b1 = ax1.bar(x - w / 2, before_rps, w, label="Before (Baseline B: 01c069b1)", color=C_BEFORE)
    b2 = ax1.bar(x + w / 2, after_rps, w, label="After (Candidate C: f0ee1065)", color=C_AFTER)
    ax1.set_xticks(x)
    ax1.set_xticklabels(wids)
    ax1.set_ylabel("HTTP Throughput (RPS)")
    ax1.set_title("Group 1A: Kaggle CPU HTTP Throughput — Before vs After (K01–K10, Median n=3, 30u)")
    ax1.legend(loc="lower right")
    ax1.set_ylim(0, max(after_rps) * 1.18)
    for bar in b2:
        h = bar.get_height()
        ax1.text(bar.get_x() + bar.get_width() / 2, h + 3, f"{h:.1f}", ha="center", va="bottom", fontsize=7.5)

    ax2.bar(x - w / 2, before_biz, w, label="Before Biz Ops/s (01c069b1)", color=C_BEFORE)
    b4 = ax2.bar(x + w / 2, after_biz, w, label="After Biz Ops/s (f0ee1065)", color=C_ACCENT)
    ax2.set_xticks(x)
    ax2.set_xticklabels(wids)
    ax2.set_ylabel("Successful Business Ops/s")
    ax2.set_title("Group 1B: Successful Business Ops/s (K07 separates 201 orders [0.83/s] from valid 409 rejections)")
    ax2.legend(loc="lower right")
    ax2.set_ylim(0, max(after_biz) * 1.18)
    for idx, bar in enumerate(b4):
        h = bar.get_height()
        label = f"{h:.2f}" if wids[idx] == "K07" else f"{h:.1f}"
        ax2.text(bar.get_x() + bar.get_width() / 2, h + 3, label, ha="center", va="bottom", fontsize=7.5)

    fig.text(
        0.5, -0.01,
        "Env: Kaggle CPU (4 vCPUs, 31.35 GiB RAM, MySQL 8.0.46, JDK 21, Pool=20, 2000 products, 30s warmup + 3x60s) | All invariants PASS",
        ha="center", fontsize=8, color="#475569",
    )
    save_chart(fig, "01_kaggle_throughput_before_after")


def chart_02_kaggle_latency(kaggle: dict) -> None:
    wids = list(kaggle["baselines"]["before_B"]["workloads"].keys())
    b_p95 = [kaggle["baselines"]["before_B"]["workloads"][w]["summary"]["p95_ms"]["median"] for w in wids]
    a_p95 = [kaggle["baselines"]["after_C"]["workloads"][w]["summary"]["p95_ms"]["median"] for w in wids]
    b_p99 = [kaggle["baselines"]["before_B"]["workloads"][w]["summary"]["p99_ms"]["median"] for w in wids]
    a_p99 = [kaggle["baselines"]["after_C"]["workloads"][w]["summary"]["p99_ms"]["median"] for w in wids]

    x = np.arange(len(wids))
    w = 0.38
    fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(12, 8))

    r1 = ax1.bar(x - w / 2, b_p95, w, label="Before P95 (01c069b1)", color=C_BEFORE)
    r2 = ax1.bar(x + w / 2, a_p95, w, label="After P95 (f0ee1065)", color=C_AFTER)
    ax1.set_xticks(x)
    ax1.set_xticklabels(wids)
    ax1.set_ylabel("P95 Latency (ms)")
    ax1.set_title("Group 2A: Kaggle CPU P95 Latency — Before vs After (Lower is Better, Median n=3)")
    ax1.legend()
    ax1.set_ylim(0, max(b_p95) * 1.2)
    for bar in list(r1) + list(r2):
        h = bar.get_height()
        ax1.text(bar.get_x() + bar.get_width() / 2, h + 0.8, f"{h:.0f}", ha="center", va="bottom", fontsize=7.5)

    r3 = ax2.bar(x - w / 2, b_p99, w, label="Before P99 (01c069b1)", color=C_BEFORE)
    r4 = ax2.bar(x + w / 2, a_p99, w, label="After P99 (f0ee1065)", color=C_WARN)
    ax2.set_xticks(x)
    ax2.set_xticklabels(wids)
    ax2.set_ylabel("P99 Latency (ms)")
    ax2.set_title("Group 2B: Kaggle CPU P99 Latency — Before vs After (Lower is Better, Median n=3)")
    ax2.legend()
    ax2.set_ylim(0, max(b_p99) * 1.2)
    for bar in list(r3) + list(r4):
        h = bar.get_height()
        ax2.text(bar.get_x() + bar.get_width() / 2, h + 1.0, f"{h:.0f}", ha="center", va="bottom", fontsize=7.5)

    fig.text(
        0.5, -0.01,
        "Source: performance/results/kaggle_phase2/ab_comparison_raw.json | K02 P95: 22->4ms (-81.8%), K09 P95: 29->17ms (-41.4%)",
        ha="center", fontsize=8, color="#475569",
    )
    save_chart(fig, "02_kaggle_latency_p95_p99")


def chart_03_kaggle_resources(kaggle: dict) -> None:
    wids = list(kaggle["baselines"]["before_B"]["workloads"].keys())
    b_cpu = [kaggle["baselines"]["before_B"]["workloads"][w]["summary"]["jvm_cpu_host_avg_pct"]["median"] for w in wids]
    a_cpu = [kaggle["baselines"]["after_C"]["workloads"][w]["summary"]["jvm_cpu_host_avg_pct"]["median"] for w in wids]
    b_ram = [kaggle["baselines"]["before_B"]["workloads"][w]["summary"]["jvm_memory_peak_mib"]["median"] for w in wids]
    a_ram = [kaggle["baselines"]["after_C"]["workloads"][w]["summary"]["jvm_memory_peak_mib"]["median"] for w in wids]

    x = np.arange(len(wids))
    w = 0.38
    fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(12, 8))

    c1 = ax1.bar(x - w / 2, b_cpu, w, label="Before JVM CPU % (01c069b1)", color=C_BEFORE)
    c2 = ax1.bar(x + w / 2, a_cpu, w, label="After JVM CPU % (f0ee1065)", color=C_ACCENT)
    ax1.set_xticks(x)
    ax1.set_xticklabels(wids)
    ax1.set_ylabel("JVM Host Avg CPU (%)")
    ax1.set_title("Group 3A: JVM CPU Usage — Before vs After on Kaggle CPU (4 vCPUs)")
    ax1.legend()
    ax1.set_ylim(0, max(b_cpu) * 1.2)
    for bar in list(c1) + list(c2):
        h = bar.get_height()
        ax1.text(bar.get_x() + bar.get_width() / 2, h + 0.3, f"{h:.1f}%", ha="center", va="bottom", fontsize=7)

    m1 = ax2.bar(x - w / 2, b_ram, w, label="Before JVM Peak RAM MiB (01c069b1)", color=C_BEFORE)
    m2 = ax2.bar(x + w / 2, a_ram, w, label="After JVM Peak RAM MiB (f0ee1065)", color=C_AFTER)
    ax2.set_xticks(x)
    ax2.set_xticklabels(wids)
    ax2.set_ylabel("JVM Peak Memory (MiB)")
    ax2.set_title("Group 3B: JVM Peak RAM — Before vs After (Caffeine Cache Trade-off: +~90–120 MiB)")
    ax2.legend()
    ax2.set_ylim(0, max(a_ram) * 1.18)
    for bar in list(m1) + list(m2):
        h = bar.get_height()
        ax2.text(bar.get_x() + bar.get_width() / 2, h + 15, f"{h:.0f}", ha="center", va="bottom", fontsize=7)

    fig.text(
        0.5, -0.01,
        "Source: ab_comparison_raw.json | Cache-Aside cuts read CPU by >50% (K01: 6.37%->2.98%, K09: 13.94%->6.08%) in exchange for ~100 MiB JVM cache",
        ha="center", fontsize=8, color="#475569",
    )
    save_chart(fig, "03_kaggle_cpu_ram")


def chart_04_stock_locking(locking: dict) -> None:
    rows = locking["results"]
    workloads = ["low", "medium", "high", "last", "multi", "mixed"]
    modes = [("pessimistic", "Pessimistic (FOR UPDATE)", C_AFTER),
             ("optimistic", "Optimistic (@Version)", C_WARN),
             ("atomic", "Atomic SQL Update", C_ACCENT)]

    x = np.arange(len(workloads))
    w = 0.26
    fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(12, 8))

    for i, (mode, label, color) in enumerate(modes):
        ops = [statistics.median(r["successful_orders_s"] for r in rows if r["workload"] == wl and r["mode"] == mode) for wl in workloads]
        p95 = [statistics.median(r["success_p95_ms"] for r in rows if r["workload"] == wl and r["mode"] == mode) for wl in workloads]
        ax1.bar(x + (i - 1) * w, ops, w, label=label, color=color)
        ax2.bar(x + (i - 1) * w, p95, w, label=label, color=color)

    ax1.set_xticks(x)
    ax1.set_xticklabels([wl.upper() for wl in workloads])
    ax1.set_ylabel("Successful Orders / sec")
    ax1.set_title("Group 4A: Stock Locking Throughput Across 6 Contention Workloads (MySQL 8.4.13, 54 runs)")
    ax1.legend()

    ax2.set_xticks(x)
    ax2.set_xticklabels([wl.upper() for wl in workloads])
    ax2.set_ylabel("Success P95 Latency (ms)")
    ax2.set_title("Group 4B: Stock Locking P95 Latency (Pessimistic achieves 0 deadlocks, 0 exhausted retries, 0 oversell)")
    ax2.legend()

    fig.text(
        0.5, -0.01,
        "Source: performance/results/release/locking-db17a42.json (commit db17a42e8b) | 8 clients x 192 ops x 3 reps = 54 runs",
        ha="center", fontsize=8, color="#475569",
    )
    save_chart(fig, "04_stock_locking_comparison")


def chart_05_arch_models() -> None:
    models = ["ARCH-1\nDirect", "ARCH-2\n+Gateway", "ARCH-3\n+BFF", "ARCH-4\n+Replica", "ARCH-5\n+Sidecar"]
    w1_rps = [1196.0, 1199.57, 1128.54, 1120.67, 1141.91]
    w2_rps = [1051.93, 1095.04, 1103.11, 976.82, 1063.19]
    w4_rps = [1050.0, 1048.24, 1013.66, 923.0, 965.38]
    peak_ram = [1184.02, 1061.79, 1186.59, 1671.53, 1707.09]
    cpu_sum = [277.71, 233.06, 197.14, 322.26, 246.29]

    x = np.arange(len(models))
    w = 0.26
    fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(11.5, 8))

    ax1.bar(x - w, w1_rps, w, label="W1 Catalog Cached (RPS)", color=C_AFTER)
    ax1.bar(x, w2_rps, w, label="W2 Deep-Page Uncached (RPS)", color=C_ACCENT)
    ax1.bar(x + w, w4_rps, w, label="W4 Mixed 85/15 (RPS)", color=C_WARN)
    ax1.set_xticks(x)
    ax1.set_xticklabels(models)
    ax1.set_ylabel("Median Throughput (RPS)")
    ax1.set_title("Group 5A: Phase 2 Architecture Topology Comparison on MySQL 8.4 (Fixed 20-Conn Budget)")
    ax1.legend()
    ax1.set_ylim(0, 1450)

    ax2_twin = ax2.twinx()
    b_ram = ax2.bar(x - 0.18, peak_ram, 0.36, label="Simultaneous Peak RAM (MiB)", color="#0ea5e9")
    b_cpu = ax2_twin.bar(x + 0.18, cpu_sum, 0.36, label="Total Docker CPU Avg (%)", color="#f97316")
    ax2.set_xticks(x)
    ax2.set_xticklabels(models)
    ax2.set_ylabel("Simultaneous Peak RAM (MiB)")
    ax2_twin.set_ylabel("Total Docker CPU Avg (%, 100%=1 core)")
    ax2.set_title("Group 5B: Infrastructure Cost — Simultaneous Peak RAM & Total Docker CPU (ARCH-1..ARCH-5)")
    ax2.set_ylim(0, 2100)
    ax2_twin.set_ylim(0, 400)
    lines1, labels1 = ax2.get_legend_handles_labels()
    lines2, labels2 = ax2_twin.get_legend_handles_labels()
    ax2.legend(lines1 + lines2, labels1 + labels2, loc="upper left")

    fig.text(
        0.5, -0.01,
        "Source: performance/results/arch_models/ARCH_COMPARISON.md (commit a4a55fe576) | ARCH-4/5 route 100% W2 reads to MySQL Replica",
        ha="center", fontsize=8, color="#475569",
    )
    save_chart(fig, "05_architecture_models_arch1_to_5")


def chart_06_scaling_workers_and_api() -> None:
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(12.5, 5))

    workers = ["1 Worker", "2 Workers", "4 Workers"]
    jobs_s = [6.54, 13.06, 19.60]
    bars = ax1.bar(workers, jobs_s, color=[C_BEFORE, C_AFTER, C_ACCENT], width=0.5)
    ax1.set_ylabel("Throughput (jobs/s)")
    ax1.set_title("Group 6A: Competing Consumers (BM-P3-04)\n40 jobs x 120ms, prefetch=1 (3.00x Linear Scale)")
    ax1.set_ylim(0, 24)
    for b, val in zip(bars, jobs_s):
        ax1.text(b.get_x() + b.get_width() / 2, val + 0.5, f"{val:.2f} jobs/s", ha="center", fontsize=8.5)

    nodes = np.array([1, 2, 3])
    grp_a = [112.38, 78.03, 76.91]
    grp_b = [50.67, 88.65, 107.63]
    ax2.plot(nodes, grp_a, marker="o", linewidth=2.2, color=C_BEFORE, label="Group A: Fixed CPU/Pool (3.0 CPU, 20 conns)")
    ax2.plot(nodes, grp_b, marker="s", linewidth=2.2, color=C_AFTER, label="Group B: +1.5 CPU & +10 conns per node (2.12x)")
    ax2.set_xticks(nodes)
    ax2.set_xticklabels(["1 Node", "2 Nodes", "3 Nodes"])
    ax2.set_ylabel("Median Throughput (RPS)")
    ax2.set_title("Group 6B: Horizontal API Scaling (BM-P3-12)\nFixed Resource Contention vs True Scale-Out")
    ax2.set_ylim(0, 135)
    ax2.legend(fontsize=8)
    for n, va, vb in zip(nodes, grp_a, grp_b):
        ax2.text(n, va + 3, f"{va:.1f}", ha="center", fontsize=8, color=C_BEFORE)
        ax2.text(n, vb - 8, f"{vb:.1f}", ha="center", fontsize=8, color=C_AFTER)

    fig.text(
        0.5, -0.02,
        "Source: docs/phase3/benchmark-results.md (BM-P3-04 commit 48279df, BM-P3-12 commit 2686259) | Docker MySQL 8.4 + RabbitMQ 4",
        ha="center", fontsize=8, color="#475569",
    )
    save_chart(fig, "06_worker_and_api_scaling")


def chart_07_reliability_patterns() -> None:
    fig, ((ax1, ax2), (ax3, ax4)) = plt.subplots(2, 2, figsize=(12.5, 8.5))

    # BM-P3-07: Resilience R0..R3
    modes = ["R0\n(None)", "R1\n(Timeout+Retry)", "R2\n(+CircuitBreaker)", "R3\n(+Bulkhead)"]
    p50_res = [1013.09, 1219.0, 4.10, 3.65]
    calls = [28, 84, 4, 4]
    ax1_t = ax1.twinx()
    ax1.bar(np.arange(4) - 0.18, p50_res, 0.36, color=C_AFTER, label="P50 Latency (ms)")
    ax1_t.bar(np.arange(4) + 0.18, calls, 0.36, color=C_DANGER, label="Network Calls")
    ax1.set_xticks(np.arange(4))
    ax1.set_xticklabels(modes, fontsize=8)
    ax1.set_ylabel("P50 Latency (ms)")
    ax1_t.set_ylabel("Outbound Calls")
    ax1.set_title("BM-P3-07: Resilience Modes (R1 Retry 3x Storm -> R3 Fail-Fast)")
    l1, lb1 = ax1.get_legend_handles_labels()
    l2, lb2 = ax1_t.get_legend_handles_labels()
    ax1.legend(l1 + l2, lb1 + lb2, loc="upper right", fontsize=7.5)

    # BM-P3-08: Bulkhead
    bh_labels = ["Shared Pool\n(No Bulkhead)", "Semaphore Bulkhead\n(max=3)"]
    bh_rps = [89.36, 149.82]
    b_bh = ax2.bar(bh_labels, bh_rps, color=[C_BEFORE, C_ACCENT], width=0.45)
    ax2.set_ylabel("Core Catalog+Checkout (RPS)")
    ax2.set_title("BM-P3-08: Bulkhead Isolating Core Storefront (+67.7% RPS)")
    ax2.set_ylim(0, 180)
    for b, v in zip(b_bh, bh_rps):
        ax2.text(b.get_x() + b.get_width() / 2, v + 4, f"{v:.2f} RPS", ha="center", fontsize=8.5)

    # BM-P3-10: Outbound Rate Limit
    rl_labels = ["No Rate Limiter\n(28 HTTP 429)", "Smooth Micro-Cycle\n18 req/s (0 HTTP 429)"]
    rl_pct = [41.67, 100.0]
    b_rl = ax3.bar(rl_labels, rl_pct, color=[C_DANGER, C_ACCENT], width=0.45)
    ax3.set_ylabel("Email Delivery Success (%)")
    ax3.set_title("BM-P3-10: Outbound Email Rate Limiter (41.67% -> 100%)")
    ax3.set_ylim(0, 118)
    for b, v in zip(b_rl, rl_pct):
        ax3.text(b.get_x() + b.get_width() / 2, v + 3, f"{v:.2f}%", ha="center", fontsize=8.5)

    # BM-P3-11: Hysteresis Throttling
    th_labels = ["No Throttling", "Load-Aware Hysteresis\n(high=6, low=2)"]
    th_p50 = [43.45, 16.63]
    b_th = ax4.bar(th_labels, th_p50, color=[C_BEFORE, C_AFTER], width=0.45)
    ax4.set_ylabel("Core Request P50 (ms)")
    ax4.set_title("BM-P3-11: Hysteresis Throttling Protects Core P50 (-61.7%)")
    ax4.set_ylim(0, 55)
    for b, v in zip(b_th, th_p50):
        ax4.text(b.get_x() + b.get_width() / 2, v + 1.5, f"{v:.2f} ms", ha="center", fontsize=8.5)

    fig.suptitle("Group 7: Phase 3 Reliability Patterns (Resilience4j, Bulkhead, Outbound Rate Limit, Hysteresis Throttling)", y=1.01, fontweight="bold")
    fig.text(
        0.5, -0.01,
        "Source: docs/phase3/benchmark-results.md (commits f57078d, bd57125) | Docker MySQL 8.4 + External Simulator",
        ha="center", fontsize=8, color="#475569",
    )
    save_chart(fig, "07_reliability_patterns")


def chart_08_cache_pipeline_cqrs(kaggle: dict) -> None:
    fig, (ax1, ax2, ax3) = plt.subplots(1, 3, figsize=(13.5, 4.8))

    # Cache Cold vs Warm (Kaggle K10) + Outbox Pub/Sub (BM-P3-02)
    k10_cold_p95 = kaggle["baselines"]["after_C"]["workloads"]["K10_COLD"]["summary"]["p95_ms"]["median"]
    k10_warm_p95 = kaggle["baselines"]["after_C"]["workloads"]["K10_WARM"]["summary"]["p95_ms"]["median"]
    b1 = ax1.bar(["K10_COLD\n(Uncached)", "K10_WARM\n(Cache 99.9%)"], [k10_cold_p95, k10_warm_p95], color=[C_BEFORE, C_AFTER], width=0.5)
    ax1.set_ylabel("P95 Latency (ms)")
    ax1.set_title("8A: Cache Cold vs Warm\n(Kaggle K10, P95 ms)")
    ax1.set_ylim(0, max(k10_cold_p95, k10_warm_p95) * 1.35)
    for b, v in zip(b1, [k10_cold_p95, k10_warm_p95]):
        ax1.text(b.get_x() + b.get_width() / 2, v + 0.25, f"{v:.1f} ms", ha="center", fontsize=8.5)

    # BM-P3-06: CSV Pipeline 10,000 rows
    b2 = ax2.bar(["Row-by-row\n(93,310 SQL)", "5-Stage Batch\n(1,515 SQL)"], [117.11, 3108.48], color=[C_BEFORE, C_ACCENT], width=0.5)
    ax2.set_ylabel("Throughput (rows/s)")
    ax2.set_title("8B: CSV Import Pipeline (BM-P3-06)\n10,000 rows (26.5x Faster, -98.4% SQL)")
    ax2.set_ylim(0, 3600)
    for b, v in zip(b2, [117.11, 3108.48]):
        ax2.text(b.get_x() + b.get_width() / 2, v + 90, f"{v:.1f} r/s", ha="center", fontsize=8.5)

    # BM-P3-13: CQRS Read Model
    b3 = ax3.bar(["Direct SQL Agg\n(90,057 rows/req)", "CQRS Read Model\n(30 rows/req)"], [46.35, 703.82], color=[C_BEFORE, C_AFTER], width=0.5)
    ax3.set_ylabel("Dashboard Queries (RPS)")
    ax3.set_title("8C: CQRS Admin Dashboard (BM-P3-13)\n15,001 Orders (15.18x RPS, -94.3% P50)")
    ax3.set_ylim(0, 820)
    for b, v in zip(b3, [46.35, 703.82]):
        ax3.text(b.get_x() + b.get_width() / 2, v + 20, f"{v:.2f} RPS", ha="center", fontsize=8.5)

    fig.text(
        0.5, -0.02,
        "Sources: ab_comparison_raw.json (f0ee1065) & docs/phase3/benchmark-results.md (commits 48279df, 62f73b1)",
        ha="center", fontsize=8, color="#475569",
    )
    save_chart(fig, "08_cache_csv_pipeline_cqrs")


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    kaggle = load_kaggle()
    locking = load_locking()

    chart_01_kaggle_throughput(kaggle)
    chart_02_kaggle_latency(kaggle)
    chart_03_kaggle_resources(kaggle)
    chart_04_stock_locking(locking)
    chart_05_arch_models()
    chart_06_scaling_workers_and_api()
    chart_07_reliability_patterns()
    chart_08_cache_pipeline_cqrs(kaggle)

    generated = sorted(p.name for p in OUT_DIR.iterdir() if p.suffix in (".png", ".svg"))
    print(f"Generated {len(generated)} chart files in {OUT_DIR}:")
    for name in generated:
        print(" -", name)


if __name__ == "__main__":
    main()
