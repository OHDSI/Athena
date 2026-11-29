#!/usr/bin/env python3
"""Capture search quality or replay a fixed arrival schedule against a local Athena replica."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import json
import math
from pathlib import Path
import threading
import time
from urllib.parse import urlencode, urlsplit


class Client:
    def __init__(self, base):
        url = urlsplit(base)
        if url.scheme != "http" or url.hostname not in {"localhost", "127.0.0.1", "::1"} or url.path not in ("", "/"):
            raise ValueError("Use the loopback URL of a dedicated local Athena replica")
        self.host, self.port = url.hostname, url.port
        self.local = threading.local()

    def get(self, params, headers=None):
        conn = getattr(self.local, "connection", None)
        if conn is None:
            conn = http.client.HTTPConnection(self.host, self.port, timeout=30)
            self.local.connection = conn
        try:
            conn.request("GET", "/api/v1/concepts?" + urlencode(params, doseq=True), headers=headers or {})
            response = conn.getresponse()
            raw = response.read()
            if response.status != 200:
                raise RuntimeError(f"HTTP {response.status}")
            return raw
        except Exception:
            conn.close()
            self.local.connection = None
            raise


def capture(client, cases):
    output = []
    for case in cases:
        kind, params, target = case["kind"], case["params"], case.get("target")
        response = json.loads(client.get({"page": 1, "pageSize": 15, **params}))
        output.append(dict(kind=kind, params=params, target=target, ids=[d["id"] for d in response["content"][:10]],
                           total=response["totalElements"], facets=response["facets"]))
    return output


def percentile(values, fraction):
    return sorted(values)[math.ceil(len(values) * fraction) - 1]


def timed_request(client, params, due):
    start = time.monotonic()
    try:
        raw = client.get(params)
        end = time.monotonic()
        parsed = json.loads(raw)
        if not isinstance(parsed.get("content"), list) or not isinstance(parsed.get("facets"), dict):
            raise ValueError("Incomplete search response")
        return dict(ok=True, latency_ms=(end-due)*1000, service_ms=(end-start)*1000)
    except Exception as error:
        return dict(ok=False, error=str(error), latency_ms=(time.monotonic()-due)*1000)


def replay(client, trace, rate, count, offset, arrivals=None):
    sequence = [trace[i % len(trace)] for i in range(offset, offset + count)]
    begin = time.monotonic()

    with ThreadPoolExecutor(max_workers=16) as workers:
        pending = []
        for index in range(count):
            due = begin + (arrivals[index] if arrivals is not None else index / rate)
            time.sleep(max(0, due - time.monotonic()))
            pending.append(workers.submit(timed_request, client, sequence[index], due))
        rows = [future.result() for future in pending]
    elapsed = time.monotonic()-begin
    latency = [r["latency_ms"] for r in rows if r["ok"]]
    return dict(rate=rate, count=count, offset=offset, elapsed_seconds=elapsed, errors=count-len(latency),
                p50=percentile(latency,.5) if latency else None, p95=percentile(latency,.95) if latency else None,
                p99=percentile(latency,.99) if latency else None, samples=rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["quality", "load"])
    parser.add_argument("url")
    parser.add_argument("output", type=Path)
    parser.add_argument("--trace", type=Path)
    parser.add_argument("--cases", type=Path, help="JSON array of quality cases with kind, params and optional target ID")
    parser.add_argument("--count", type=int)
    parser.add_argument("--rate", type=float)
    parser.add_argument("--peak-profile", type=Path, help="Replay the observed per-second counts for one minute")
    parser.add_argument("--offset", type=int, default=0)
    args = parser.parse_args()
    client = Client(args.url)
    if args.mode == "quality":
        if not args.cases:
            parser.error("Quality mode requires --cases")
        result = capture(client, json.loads(args.cases.read_text()))
    else:
        if not args.trace or (not args.peak_profile and (not args.rate or not math.isfinite(args.rate)
                or args.rate <= 0 or not args.count or args.count < 1)):
            parser.error("Load requires a trace, positive rate and count")
        arrivals = None
        if args.peak_profile:
            profile = args.peak_profile.read_bytes()
            bins = json.loads(profile)["per_second"]
            if len(bins) != 60 or any(not isinstance(n, int) or n < 0 for n in bins) or not sum(bins):
                parser.error("Peak profile must contain 60 nonnegative counts with positive sum")
            arrivals = [second + i/n for second, n in enumerate(bins) for i in range(n)]
            args.count, args.rate = len(arrivals), len(arrivals)/60
        trace = args.trace.read_bytes()
        queries = json.loads(trace)
        if not queries or not isinstance(queries, list) or not all(isinstance(q, dict) for q in queries):
            parser.error("Expected a nonempty JSON array of query objects")
        result = replay(client, queries, args.rate, args.count, args.offset, arrivals)
        result["trace_sha256"] = hashlib.sha256(trace).hexdigest()
        if args.peak_profile:
            result["profile_sha256"] = hashlib.sha256(profile).hexdigest()
    args.output.write_text(json.dumps(result) + "\n")
    print("captured", len(result) if args.mode == "quality" else {k:v for k,v in result.items() if k != "samples"})


if __name__ == "__main__":
    main()
