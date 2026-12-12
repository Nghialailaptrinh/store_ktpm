"""Low-overhead Docker Compose project CPU & RAM collector for architecture benchmarks (R04).

Design guarantees:
  1. Strictly scoped to a single Docker Compose `project_name` via `com.docker.compose.project` label;
     never queries or aggregates unrelated containers on the user's machine.
  2. Distinguishes Docker multi-core CPU % (`100% = 1 logical core`, may exceed `100%`) from
     host-normalized CPU % (`docker_cpu_pct / logical_cpus`, `0..100%`), and records container
     CPU quota (`NanoCpus`) and `CpusetCpus` when configured.
  3. Normalizes all memory measurements (`B`, `KiB`, `MiB`, `GiB`, `TiB`, `kB`, `MB`, `GB`, `TB`) to `MiB`.
  4. Computes `total_resources.memory_peak_mib` and `total_resources.cpu_peak_pct` from simultaneous
     point-in-time snapshots rather than summing independent per-container peaks.
  5. Represents missing, unparseable, disabled, or stopped-container metrics as `None` (`null` in JSON)
     with explicit `measurement_status` (`MEASURED`, `CONTAINER_STOPPED`, `NOT_ENABLED`, `NOT_AVAILABLE`),
     never substituting fake `0` values.
"""
from __future__ import annotations

import json
import re
import statistics
import subprocess
import threading
import time


SERVICE_TO_CANONICAL: dict[str, str] = {
    "api": "api",
    "api-2": "api_2",
    "api-3": "api_3",
    "mysql": "mysql_primary",
    "mysql-replica": "mysql_replica",
    "gatekeeper": "gateway",
    "frontend": "frontend",
    "telemetry-sidecar": "sidecar",
    "telemetry-sidecar-2": "sidecar_2",
    "telemetry-sidecar-3": "sidecar_3",
    "object-storage": "object_storage",
    "rabbitmq": "rabbitmq",
    "job-worker": "job_worker",
    "worker": "worker",
    "worker-1": "worker_1",
    "worker-2": "worker_2",
    "worker-3": "worker_3",
    "worker-4": "worker_4",
    "provider-simulator": "provider_simulator",
    "ambassador": "ambassador",
    "waf": "waf",
}

ALL_CANONICAL_COMPONENTS: tuple[str, ...] = (
    "api",
    "mysql_primary",
    "mysql_replica",
    "gateway",
    "frontend",
    "sidecar",
)

_SIZE_RE = re.compile(r"^\s*([0-9]+(?:\.[0-9]+)?)\s*([A-Za-z]+)\s*$")
_CPU_RE = re.compile(r"^\s*([0-9]+(?:\.[0-9]+)?)\s*%\s*$")

_UNIT_TO_MIB: dict[str, float] = {
    "b": 1.0 / (1024.0 * 1024.0),
    "kib": 1.0 / 1024.0,
    "mib": 1.0,
    "gib": 1024.0,
    "tib": 1024.0 * 1024.0,
    "kb": 1_000.0 / (1024.0 * 1024.0),
    "mb": 1_000_000.0 / (1024.0 * 1024.0),
    "gb": 1_000_000_000.0 / (1024.0 * 1024.0),
    "tb": 1_000_000_000_000.0 / (1024.0 * 1024.0),
}


def parse_cpu_pct(raw: str | None) -> float | None:
    if raw is None:
        return None
    m = _CPU_RE.match(raw)
    if not m:
        return None
    return float(m.group(1))


def parse_mem_usage_to_mib(raw: str | None) -> float | None:
    if raw is None:
        return None
    usage_part = raw.split("/", 1)[0].strip()
    if not usage_part or usage_part in ("--", "N/A"):
        return None
    m = _SIZE_RE.match(usage_part)
    if not m:
        return None
    val = float(m.group(1))
    unit = m.group(2).lower()
    factor = _UNIT_TO_MIB.get(unit)
    if factor is None:
        return None
    return val * factor


def _percentile(sorted_vals: list[float], pct: float) -> float:
    idx = min(len(sorted_vals) - 1, max(0, int(round((pct / 100.0) * (len(sorted_vals) - 1)))))
    return round(sorted_vals[idx], 2)


def _null_component_entry(status: str, quota_cores: float | None = None, cpuset: str | None = None) -> dict:
    return {
        "cpu_avg_pct": None,
        "cpu_p95_pct": None,
        "cpu_peak_pct": None,
        "cpu_host_normalized_avg_pct": None,
        "cpu_host_normalized_peak_pct": None,
        "cpu_quota_cores": quota_cores,
        "cpuset_cpus": cpuset or None,
        "memory_avg_mib": None,
        "memory_peak_mib": None,
        "sample_count": 0,
        "measurement_status": status,
    }


def inspect_project_containers(project_name: str) -> dict[str, dict]:
    """Discover ONLY containers belonging to `project_name` via Docker Compose project label."""
    ps_proc = subprocess.run(
        ["docker", "ps", "-a", "--filter", f"label=com.docker.compose.project={project_name}", "-q"],
        capture_output=True,
        text=True,
        check=False,
    )
    if ps_proc.returncode != 0:
        return {}
    ids = [line.strip() for line in ps_proc.stdout.splitlines() if line.strip()]
    if not ids:
        return {}

    insp_proc = subprocess.run(["docker", "inspect", *ids], capture_output=True, text=True, check=False)
    if insp_proc.returncode != 0:
        return {}
    try:
        items = json.loads(insp_proc.stdout)
    except json.JSONDecodeError:
        return {}

    discovered: dict[str, dict] = {}
    for item in items:
        labels = (item.get("Config") or {}).get("Labels") or {}
        if labels.get("com.docker.compose.project") != project_name:
            continue
        service = labels.get("com.docker.compose.service", "")
        base_canonical = SERVICE_TO_CANONICAL.get(service)
        if not base_canonical:
            continue
        replica_num = (labels.get("com.docker.compose.container-number") or "").strip()
        if replica_num.isdigit() and int(replica_num) > 1:
            canonical = f"{base_canonical}_{replica_num}"
        elif base_canonical in discovered:
            idx = 2
            while f"{base_canonical}_{idx}" in discovered:
                idx += 1
            canonical = f"{base_canonical}_{idx}"
        else:
            canonical = base_canonical
        cid = item.get("Id", "")
        short_id = cid[:12]
        name = (item.get("Name") or "").lstrip("/")
        running = bool((item.get("State") or {}).get("Running"))
        host_cfg = item.get("HostConfig") or {}
        nano_cpus = host_cfg.get("NanoCpus") or 0
        quota_cores = round(nano_cpus / 1e9, 2) if nano_cpus > 0 else None
        cpuset = (host_cfg.get("CpusetCpus") or "").strip() or None
        discovered[canonical] = {
            "id": cid,
            "short_id": short_id,
            "name": name,
            "service": service,
            "running": running,
            "quota_cores": quota_cores,
            "cpuset": cpuset,
        }
    return discovered


def parse_docker_stats_output(stdout: str, id_or_name_to_component: dict[str, str]) -> dict[str, tuple[float | None, float | None]]:
    """Parse `docker stats --no-stream --format '{{json .}}'` lines for mapped project containers only."""
    tick: dict[str, tuple[float | None, float | None]] = {}
    for line in stdout.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            row = json.loads(line)
        except json.JSONDecodeError:
            continue
        cid = (row.get("ID") or row.get("Container") or "").strip()
        cname = (row.get("Name") or "").strip().lstrip("/")
        comp = id_or_name_to_component.get(cid) or id_or_name_to_component.get(cname)
        if not comp:
            continue
        cpu_val = parse_cpu_pct(row.get("CPUPerc"))
        mem_val = parse_mem_usage_to_mib(row.get("MemUsage"))
        tick[comp] = (cpu_val, mem_val)
    return tick


def summarize_resource_snapshots(
    discovered: dict[str, dict],
    ticks: list[dict[str, tuple[float | None, float | None]]],
    logical_cpus: int,
    sampling_interval_sec: float,
    collection_duration_sec: float,
    enabled_components: set[str],
) -> dict:
    cpus_denom = max(1, logical_cpus)
    per_component: dict[str, dict] = {}

    ordered_components = tuple(
        dict.fromkeys([*ALL_CANONICAL_COMPONENTS, *sorted(enabled_components), *sorted(discovered.keys())])
    )
    for comp in ordered_components:
        meta = discovered.get(comp)
        if meta is None:
            status = "NOT_AVAILABLE" if comp in enabled_components else "NOT_ENABLED"
            per_component[comp] = _null_component_entry(status)
            continue
        if not meta["running"]:
            per_component[comp] = _null_component_entry("CONTAINER_STOPPED", meta["quota_cores"], meta["cpuset"])
            continue

        cpu_samples = [t[comp][0] for t in ticks if comp in t and t[comp][0] is not None]
        mem_samples = [t[comp][1] for t in ticks if comp in t and t[comp][1] is not None]
        if not cpu_samples and not mem_samples:
            per_component[comp] = _null_component_entry("NOT_AVAILABLE", meta["quota_cores"], meta["cpuset"])
            continue

        cpu_sorted = sorted(cpu_samples)
        mem_sorted = sorted(mem_samples)
        cpu_avg = round(statistics.fmean(cpu_sorted), 2) if cpu_sorted else None
        cpu_p95 = _percentile(cpu_sorted, 95) if cpu_sorted else None
        cpu_peak = round(max(cpu_sorted), 2) if cpu_sorted else None
        per_component[comp] = {
            "cpu_avg_pct": cpu_avg,
            "cpu_p95_pct": cpu_p95,
            "cpu_peak_pct": cpu_peak,
            "cpu_host_normalized_avg_pct": round(cpu_avg / cpus_denom, 2) if cpu_avg is not None else None,
            "cpu_host_normalized_peak_pct": round(cpu_peak / cpus_denom, 2) if cpu_peak is not None else None,
            "cpu_quota_cores": meta["quota_cores"],
            "cpuset_cpus": meta["cpuset"],
            "memory_avg_mib": round(statistics.fmean(mem_sorted), 2) if mem_sorted else None,
            "memory_peak_mib": round(max(mem_sorted), 2) if mem_sorted else None,
            "sample_count": max(len(cpu_sorted), len(mem_sorted)),
            "measurement_status": "MEASURED",
        }

    # Simultaneous point-in-time totals across active containers in the same tick (R04.6.4)
    simultaneous_cpu_totals: list[float] = []
    simultaneous_mem_totals: list[float] = []
    for tick in ticks:
        valid_cpus = [vals[0] for vals in tick.values() if vals[0] is not None]
        valid_mems = [vals[1] for vals in tick.values() if vals[1] is not None]
        if valid_cpus:
            simultaneous_cpu_totals.append(sum(valid_cpus))
        if valid_mems:
            simultaneous_mem_totals.append(sum(valid_mems))

    has_samples = bool(simultaneous_cpu_totals or simultaneous_mem_totals)
    tot_cpu_avg = round(statistics.fmean(simultaneous_cpu_totals), 2) if simultaneous_cpu_totals else None
    tot_cpu_peak = round(max(simultaneous_cpu_totals), 2) if simultaneous_cpu_totals else None
    total_resources = {
        "cpu_avg_pct": tot_cpu_avg,
        "cpu_peak_pct": tot_cpu_peak,
        "cpu_host_normalized_avg_pct": round(tot_cpu_avg / cpus_denom, 2) if tot_cpu_avg is not None else None,
        "cpu_host_normalized_peak_pct": round(tot_cpu_peak / cpus_denom, 2) if tot_cpu_peak is not None else None,
        "memory_avg_mib": round(statistics.fmean(simultaneous_mem_totals), 2) if simultaneous_mem_totals else None,
        "memory_peak_mib": round(max(simultaneous_mem_totals), 2) if simultaneous_mem_totals else None,
    }

    return {
        "cpu_unit_convention": (
            f"cpu_*_pct follows Docker convention (100% = 1 full logical core; host has {cpus_denom} logical CPUs, "
            f"max={cpus_denom * 100}%). cpu_host_normalized_*_pct divides by {cpus_denom} (0..100% of host capacity). "
            "total_resources.memory_peak_mib is computed from simultaneous point-in-time snapshots."
        ),
        "sampling_interval_sec": sampling_interval_sec,
        "collection_duration_sec": round(collection_duration_sec, 2),
        "sample_count": max(len(simultaneous_cpu_totals), len(simultaneous_mem_totals)),
        "resource_measurement_status": "MEASURED" if has_samples else "NOT_AVAILABLE",
        "container_resources": per_component,
        "total_resources": total_resources,
    }


class ComposeResourceCollector:
    """Background sampler polling `docker stats --no-stream` only for running containers of `project_name`."""

    def __init__(
        self,
        project_name: str,
        logical_cpus: int,
        enabled_components: set[str],
        sampling_interval_sec: float = 1.0,
    ) -> None:
        self.project_name = project_name
        self.logical_cpus = max(1, logical_cpus)
        self.enabled_components = set(enabled_components)
        self.sampling_interval_sec = max(0.5, sampling_interval_sec)
        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None
        self._discovered: dict[str, dict] = {}
        self._lookup: dict[str, str] = {}
        self._running_ids: list[str] = []
        self._ticks: list[dict[str, tuple[float | None, float | None]]] = []
        self._t0: float = 0.0
        self._elapsed: float = 0.0

    def start(self) -> None:
        self._discovered = inspect_project_containers(self.project_name)
        self._lookup = {}
        self._running_ids = []
        for comp, meta in self._discovered.items():
            self._lookup[meta["id"]] = comp
            self._lookup[meta["short_id"]] = comp
            self._lookup[meta["name"]] = comp
            if meta["running"]:
                self._running_ids.append(meta["short_id"])
        self._ticks = []
        self._stop_event.clear()
        self._t0 = time.perf_counter()
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def _poll_once(self) -> None:
        if not self._running_ids:
            return
        proc = subprocess.run(
            ["docker", "stats", "--no-stream", "--format", "{{json .}}", *self._running_ids],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode == 0 and proc.stdout.strip():
            parsed = parse_docker_stats_output(proc.stdout, self._lookup)
            if parsed:
                self._ticks.append(parsed)

    def _loop(self) -> None:
        while not self._stop_event.is_set():
            t_tick = time.perf_counter()
            self._poll_once()
            remaining = self.sampling_interval_sec - (time.perf_counter() - t_tick)
            if remaining > 0:
                self._stop_event.wait(remaining)

    def stop_and_summarize(self) -> dict:
        self._stop_event.set()
        if self._thread is not None:
            self._thread.join(timeout=5.0)
            self._thread = None
        if not self._ticks and self._running_ids:
            self._poll_once()
        self._elapsed = max(0.0, time.perf_counter() - self._t0)
        return summarize_resource_snapshots(
            self._discovered,
            self._ticks,
            self.logical_cpus,
            self.sampling_interval_sec,
            self._elapsed,
            self.enabled_components,
        )
