#!/usr/bin/env python3
"""Evaluate a staging replay interval against scheduled-arrival latency and failure limits."""
import argparse
from collections import Counter
import json
import math
from pathlib import Path

from run import percentile


def assess(samples, p95_limit, p99_limit):
    latencies = [sample["latency_ms"] for sample in samples if sample["ok"]]
    errors = Counter(sample["error"] for sample in samples if not sample["ok"])
    p50, p95, p99 = (percentile(latencies, p) if latencies else None for p in (.50, .95, .99))
    return {
        "scheduled": len(samples), "success": len(latencies), "errors": dict(errors),
        "p50_ms": p50, "p95_ms": p95, "p99_ms": p99,
        "passed": bool(latencies and not errors and p95 <= p95_limit and p99 <= p99_limit),
    }


def interval(path, start, end, requests_per_minute, *, live=False, monotonic=False):
    samples = []
    next_start = None
    with path.open() as stream:
        for line in stream:
            if live and not line.endswith("\n"):
                break  # The producer is still writing the final window.
            window = json.loads(line)
            count = len(window["samples"])
            if window["label"] != "refresh" or count != window["count"] or not 1 <= count <= requests_per_minute:
                raise ValueError("Expected complete refresh replay windows")
            if not math.isclose(window["rate"], requests_per_minute / 60, rel_tol=1e-9):
                raise ValueError("Replay rate differs from the requested rate")
            first = window["monotonic_start"] if monotonic else window["start"]
            if not math.isfinite(first) or not math.isfinite(window["start"]):
                raise ValueError("Replay window start must be finite")
            if next_start is not None and abs(first - next_start) > 0.001:
                raise ValueError("Gap or overlap in scheduled replay arrivals")
            next_start = first + window["count"] / window["rate"]
            for i, sample in enumerate(window["samples"]):
                due = first + i / window["rate"]
                if start <= due < end:
                    samples.append(sample)
    return samples


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jsonl", type=Path)
    parser.add_argument("--start", type=float, default=float("-inf"), help="Inclusive Unix time")
    parser.add_argument("--end", type=float, default=float("inf"), help="Exclusive Unix time")
    parser.add_argument("--min-requests", type=int, default=1, help="Minimum scheduled requests in the interval")
    parser.add_argument("--p95-ms", type=float, required=True)
    parser.add_argument("--p99-ms", type=float, required=True)
    parser.add_argument("--requests-per-minute", type=int, required=True)
    args = parser.parse_args()
    if args.requests_per_minute <= 0 or not all(math.isfinite(n) and n > 0 for n in (args.p95_ms, args.p99_ms)):
        parser.error("Rate and latency limits must be positive and finite")
    result = assess(interval(args.jsonl, args.start, args.end, args.requests_per_minute), args.p95_ms, args.p99_ms)
    if args.min_requests < 1:
        parser.error("--min-requests must be positive")
    if result["scheduled"] < args.min_requests:
        result["passed"] = False
    print(json.dumps(result))
    raise SystemExit(0 if result["passed"] else 1)
