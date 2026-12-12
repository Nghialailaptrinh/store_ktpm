"""Compare equivalent inventory reservation transactions on a fresh MySQL 8.4 container."""
import argparse
import hashlib
import json
import math
import os
import platform
import random
import secrets
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier

import mysql.connector

MODES = ("pessimistic", "optimistic", "atomic")
WORKLOADS = ("low", "medium", "high", "last", "multi", "mixed")


def shell(*args, env=None):
    return subprocess.check_output(args, text=True, env=env).strip()


def checkout(cur, mode, order_id, ids):
    for product_id in sorted(ids):
        if mode == "atomic":
            cur.execute("UPDATE item SET stock=stock-1, version=version+1 WHERE id=%s AND stock>0", (product_id,))
            if not cur.rowcount:
                return "sold_out"
        else:
            lock = " FOR UPDATE" if mode == "pessimistic" else ""
            cur.execute("SELECT stock,version FROM item WHERE id=%s" + lock, (product_id,))
            stock, version = cur.fetchone()
            if not stock:
                return "sold_out"
            cur.execute("UPDATE item SET stock=stock-1,version=version+1 WHERE id=%s AND version=%s",
                        (product_id, version))
            if not cur.rowcount:
                return "conflict"
        cur.execute("INSERT INTO movement VALUES(%s,%s)", (order_id, product_id))
    cur.execute("INSERT INTO purchase VALUES(%s)", (order_id,))
    return "ok"


def trial(config, cid, mode, workload, clients, operations, seed):
    initial = 1 if workload == "last" else operations * 2
    pool_size = {"low": 128, "medium": 16, "high": 1, "last": 1, "multi": 8, "mixed": 16}[workload]
    rng = random.Random(seed)
    jobs = []
    for i in range(operations):
        ids = rng.sample(range(pool_size), 2 if workload == "multi" else 1)
        jobs.append((i, ids, workload == "mixed" and i % 3 == 0))
    with mysql.connector.connect(**config, autocommit=True) as db, db.cursor() as cur:
        for table in ("movement", "purchase", "item"):
            cur.execute("TRUNCATE TABLE " + table)
        cur.executemany("INSERT INTO item VALUES(%s,%s,0)", [(i, initial) for i in range(pool_size)])
    barrier = Barrier(clients + 1, timeout=45)

    def worker(index):
        durations = []
        counts = dict(ok=0, sold_out=0, reads=0, conflict=0, deadlock=0, timeout=0, exhausted=0)
        with mysql.connector.connect(**config) as db, db.cursor() as cur:
            barrier.wait()
            for order_id, ids, read in jobs[index::clients]:
                start = time.perf_counter()
                if read:
                    cur.execute("SELECT stock FROM item WHERE id=%s", (ids[0],))
                    cur.fetchone()
                    db.commit()
                    counts["reads"] += 1
                    continue
                for attempt in range(12):
                    try:
                        status = checkout(cur, mode, order_id, ids)
                    except mysql.connector.Error as exc:
                        if exc.errno not in (1205, 1213):
                            raise
                        status = "timeout" if exc.errno == 1205 else "deadlock"
                    counts[status] += 1
                    if status == "ok":
                        db.commit()
                        durations.append(1000 * (time.perf_counter() - start))
                        break
                    db.rollback()
                    if status == "sold_out":
                        break
                else:
                    counts["exhausted"] += 1
        return counts, durations

    def counters(cur):
        cur.execute("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_time','Innodb_row_lock_waits')")
        return {name.lower(): int(value) for name, value in cur.fetchall()}

    def cpu_usage():
        raw = shell("docker", "exec", cid, "cat", "/sys/fs/cgroup/cpu.stat")
        return int(dict(line.split() for line in raw.splitlines())["usage_usec"])

    with mysql.connector.connect(**config, autocommit=True) as db, db.cursor() as cur, ThreadPoolExecutor(clients) as pool:
        futures = [pool.submit(worker, i) for i in range(clients)]
        before = counters(cur)
        cpu = cpu_usage()
        start = time.perf_counter()
        barrier.wait()
        results = [f.result() for f in futures]
        elapsed = time.perf_counter() - start
        cpu_delta = cpu_usage() - cpu
        after = counters(cur)
        counts = {k: sum(c[k] for c, _ in results) for k in results[0][0]}
        times = sorted(t for _, durations in results for t in durations)
        cur.execute("SELECT COUNT(*) FROM purchase")
        orders = cur.fetchone()[0]
        cur.execute("SELECT COUNT(*) FROM movement")
        movements = cur.fetchone()[0]
        cur.execute("SELECT SUM(stock),MIN(stock) FROM item")
        remaining, minimum = cur.fetchone()
        cur.execute("SELECT COUNT(*) FROM movement m LEFT JOIN purchase p ON p.id=m.order_id WHERE p.id IS NULL")
        orphan_lines = cur.fetchone()[0]
        assert counts["ok"] == orders and not orphan_lines and minimum >= 0
        assert initial * pool_size - remaining == movements == orders * (2 if workload == "multi" else 1)
        assert orders + counts["reads"] + counts["sold_out"] + counts["exhausted"] == operations
        pct = lambda q: times[math.ceil(q * len(times)) - 1] if times else None
        return dict(mode=mode, workload=workload, seed=seed, clients=clients, operations=operations,
                    seconds=elapsed, counts=counts, successful_orders_s=orders/elapsed,
                    success_p95_ms=pct(.95), success_p99_ms=pct(.99),
                    cpu_core_equivalents=cpu_delta/1e6/elapsed,
                    lock_wait_ms=after["innodb_row_lock_time"]-before["innodb_row_lock_time"],
                    lock_waits=after["innodb_row_lock_waits"]-before["innodb_row_lock_waits"],
                    audit_rows=movements, remaining_stock=int(remaining), conservation=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--clients", type=int, default=8)
    parser.add_argument("--operations", type=int, default=192)
    parser.add_argument("--repeats", type=int, default=3)
    args = parser.parse_args()
    if args.output.exists() or min(args.clients, args.operations, args.repeats) < 1:
        parser.error("choose a new output file and positive run parameters")
    password = secrets.token_hex(16)
    cid = shell("docker", "run", "-d", "--rm", "-p", "127.0.0.1::3306", "-e", "MYSQL_ROOT_PASSWORD",
                "-e", "MYSQL_USER=bench", "-e", "MYSQL_PASSWORD", "-e", "MYSQL_DATABASE=bench", "mysql:8.4",
                env={**os.environ, "MYSQL_ROOT_PASSWORD": secrets.token_hex(16), "MYSQL_PASSWORD": password})
    try:
        port = int(shell("docker", "port", cid, "3306/tcp").split(":")[-1])
        config = dict(host="127.0.0.1", port=port, user="bench", password=password, database="bench")
        deadline = time.monotonic() + 90
        while True:
            try:
                db = mysql.connector.connect(**config)
                break
            except mysql.connector.Error:
                if time.monotonic() > deadline:
                    raise
                time.sleep(1)
        with db, db.cursor() as cur:
            cur.execute("CREATE TABLE item(id INT PRIMARY KEY,stock INT NOT NULL,version INT NOT NULL)")
            cur.execute("CREATE TABLE purchase(id INT PRIMARY KEY)")
            cur.execute("CREATE TABLE movement(order_id INT,product_id INT,PRIMARY KEY(order_id,product_id))")
            cur.execute("SELECT VERSION(),@@transaction_isolation")
            version, isolation = cur.fetchone()
        results = []
        for w in WORKLOADS:
            for mode in MODES:
                trial(config, cid, mode, w, args.clients, 40, 0)
            for rep in range(args.repeats):
                modes = list(MODES)
                random.Random(rep).shuffle(modes)
                for mode in modes:
                    results.append(trial(config, cid, mode, w, args.clients, args.operations, rep+1))
        data = dict(sha=shell("git","rev-parse","HEAD"), dirty=shell("git","status","--porcelain"),
                    runner_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                    host=platform.platform(), image=shell("docker","inspect","--format","{{.Image}}",cid),
                    docker_resources=shell("docker","info","--format","{{.NCPU}} CPUs, {{.MemTotal}} bytes"),
                    mysql_version=version, isolation=isolation, warmup_ops=40, results=results)
        with args.output.open("x", encoding="utf8") as out:
            json.dump(data, out, indent=2)
    finally:
        shell("docker", "stop", cid)


if __name__ == "__main__":
    main()
