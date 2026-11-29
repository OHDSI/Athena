#!/usr/bin/env python3
"""Replay a supplied search workload against a loopback Athena test instance."""
import argparse
from collections import deque
from concurrent.futures import Future, ThreadPoolExecutor
import json
import math
import os
from pathlib import Path
import time
import sys
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

from run import Client, timed_request


class RejectRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


# Authenticated calls go directly to the configured server.
direct_http = build_opener(ProxyHandler({}), RejectRedirects())


class StagingClient(Client):
    def __init__(self, base, identities):
        super().__init__(base)
        self.headers = {"anonymous": {}}
        for identity in set(identities) - {"anonymous"}:
            if identity not in ("basic", "licensed"):
                raise ValueError(f"Unknown replay identity: {identity}")
            prefix = "ATHENA_" + identity.upper()
            email = os.environ[prefix + "_EMAIL"]
            password = os.environ[prefix + "_PASSWORD"]
            login = Request(
                base + "/api/v1/users/login",
                headers={"Content-Type": "application/json"},
                data=json.dumps({"email": email, "password": password}).encode(),
            )
            with direct_http.open(login, timeout=90) as response:
                token = json.load(response)["result"]["token"]
            headers = {"Athena-Auth-Token": token}
            with direct_http.open(Request(base + "/api/v1/users/me", headers=headers), timeout=90) as response:
                if json.load(response)["username"] != email:
                    raise ValueError(f"Unexpected staging identity for {identity}")
            self.headers[identity] = headers

    def get(self, params):
        query = dict(params)
        identity = query.pop("_identity", "anonymous")
        return super().get(query, self.headers[identity])


def refresh_load(client, trace, stop_file, requests_per_minute):
    # Continue scheduling new arrivals while earlier minute windows drain.
    rate = requests_per_minute / 60
    queue_limit = 16 + math.ceil(rate * 30)
    clock = time.monotonic()
    epoch = time.time()
    pending = set()
    windows = deque()
    window = []
    issued = 0

    def emit(start_index, futures):
        rows = [f.result() for f in futures]
        elapsed = max(i / rate + row["latency_ms"] / 1000 for i, row in enumerate(rows))
        start = epoch + start_index / rate
        print(json.dumps(dict(label="refresh", start=start, end=start + elapsed,
                              monotonic_start=clock + start_index / rate, count=len(rows),
                              offset=start_index % len(trace), rate=rate, samples=rows)), flush=True)

    with ThreadPoolExecutor(max_workers=16) as pool:
        while not stop_file.exists():
            due = clock + issued / rate
            time.sleep(max(0, due - time.monotonic()))
            if stop_file.exists():
                break
            pending = {f for f in pending if not f.done()}
            if len(pending) >= queue_limit:  # 16 workers plus at most 30 seconds of queued arrivals
                future = Future()
                future.set_result(dict(ok=False, error="Replay queue full", latency_ms=0))
            else:
                query = trace[issued % len(trace)]
                future = pool.submit(timed_request, client, query, due)
                pending.add(future)
            window.append(future)
            issued += 1
            if len(window) == requests_per_minute:
                windows.append((issued - len(window), window))
                window = []
            while windows and all(f.done() for f in windows[0][1]):
                emit(*windows.popleft())
            if len(windows) >= 2:
                # A stuck request can outlive socket idle timeouts. This dedicated CLI
                # must exit without joining blocked executor threads.
                print("Replay stalled: two minute windows await completion", file=sys.stderr, flush=True)
                os._exit(1)
        if window:
            windows.append((issued - len(window), window))
        for start_index, futures in windows:
            emit(start_index, futures)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("url", help="Loopback Athena URL")
    parser.add_argument("trace", type=Path, help="JSON array of search parameter objects")
    parser.add_argument("--requests-per-minute", type=int, required=True)
    parser.add_argument("--stop-file", type=Path, required=True)
    args = parser.parse_args()
    if args.requests_per_minute <= 0 or args.stop_file.exists():
        parser.error("Provide a positive request rate and a new stop-file path")
    trace = json.loads(args.trace.read_text())
    if not isinstance(trace, list) or not trace or not all(isinstance(q, dict) for q in trace):
        parser.error("Expected a nonempty JSON array of query objects")
    identities = {q.get("_identity", "anonymous") for q in trace}
    client = StagingClient(args.url.rstrip("/"), identities)
    refresh_load(client, trace, args.stop_file, args.requests_per_minute)


if __name__ == "__main__":
    main()
