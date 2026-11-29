#!/usr/bin/env python3
"""Rehearse publication and recovery on two user-managed staging Solr cores."""
import argparse
import base64
import csv
from datetime import datetime
import fcntl
import hashlib
import io
import json
import math
import os
import signal
from pathlib import Path, PurePosixPath
import subprocess
import sys
import tempfile
import time
import uuid
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from assess_peak import assess, interval
from compare import sql_expected
from stage_replay import StagingClient, direct_http


class CorePair:
    def __init__(self, args):
        self.base = args.solr_url.rstrip("/")
        self.url = self.base + "/admin/cores"
        self.names = (args.serving, args.candidate)
        self.original = tuple(PurePosixPath(p) for p in (args.original_dir, args.candidate_dir))
        if (self.names[0] == self.names[1] or self.original[0] == self.original[1]
                or not all(p.is_absolute() for p in self.original)):
            raise ValueError("Supply distinct core names and distinct absolute Solr instance paths")
        self.pending = args.runs_dir / "pending-swap.json"
        self.identity = [self.url, *self.names, *map(str, self.original)]
        self.headers = {}
        if "SOLR_USER" in os.environ:
            credentials = os.environ["SOLR_USER"] + ":" + os.environ["SOLR_PASSWORD"]
            self.headers["Authorization"] = "Basic " + base64.b64encode(credentials.encode()).decode()

    def call(self, action, **params):
        url = self.url + "?" + urlencode(dict(action=action, wt="json", **params))
        req = Request(url, method="POST" if action == "SWAP" else "GET", headers=self.headers)
        with direct_http.open(req, timeout=60) as response:
            result = json.load(response)
        if result["responseHeader"]["status"] != 0:
            raise RuntimeError(f"Solr {action} failed")
        return result

    def mapping(self):
        status = self.call("STATUS", indexInfo="false")
        if any(n in status.get("initFailures", {}) for n in self.names):
            raise RuntimeError("A rehearsal core failed initialization")
        dirs = tuple(PurePosixPath(status["status"][n]["instanceDir"]) for n in self.names)
        if dirs == self.original:
            return "original"
        if dirs == self.original[::-1]:
            return "candidate"
        raise RuntimeError(f"Unexpected instance directories {dirs}")

    def sync_journal_directory(self):
        fd = os.open(self.pending.parent, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)

    def write_pending(self, operation):
        tmp = tempfile.NamedTemporaryFile(mode="w", dir=self.pending.parent, delete=False)
        try:
            with tmp:
                json.dump(operation, tmp)
                tmp.flush()
                os.fsync(tmp.fileno())
            os.replace(tmp.name, self.pending)
        except BaseException:
            try:
                Path(tmp.name).unlink(missing_ok=True)
            except OSError as cleanup:
                print(f"Could not remove temporary journal: {cleanup}", file=sys.stderr)
            raise
        self.sync_journal_directory()

    def jvm_start(self):
        req = Request(self.base + "/admin/info/system?wt=json", headers=self.headers)
        with direct_http.open(req, timeout=60) as response:
            info = json.load(response)
        started = datetime.fromisoformat(info["jvm"]["jmx"]["startTime"].replace("Z", "+00:00"))
        if started.tzinfo is None:
            raise ValueError("Expected a timezone in the Solr JVM start time")
        return started.timestamp()

    def settle(self, *, recovering=False):
        """Reconcile a submitted SWAP before deciding whether another is necessary."""
        if not self.pending.exists():
            return
        operation = json.loads(self.pending.read_text())
        if operation["pair"] != self.identity:
            raise RuntimeError("Pending request belongs to another core pair in this runs directory")
        request_id = operation["id"]
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            state = self.call("REQUESTSTATUS", requestid=request_id)["STATUS"].lower()
            if recovering and state == "notfound":
                # Capture the process identity *after* the submission attempt. On a
                # direct standalone endpoint a terminated JVM cannot execute queued work.
                current = self.jvm_start()
                if "untracked_jvm_start" not in operation:
                    operation["untracked_jvm_start"] = current
                    self.write_pending(operation)
                if current == operation["untracked_jvm_start"]:
                    raise RuntimeError(f"Untracked SWAP {request_id}; retry restore after it settles "
                                       "or after restarting this dedicated Solr JVM")
                break
            if state in ("completed", "failed"):
                break
            time.sleep(0.5)
        else:
            raise RuntimeError(f"Unconfirmed SWAP {request_id}; inspect REQUESTSTATUS before recovery")
        self.pending.unlink()
        self.sync_journal_directory()
        if state == "failed" and not recovering:
            raise RuntimeError(f"Solr SWAP {request_id} failed")

    def move(self, source, target):
        self.settle()
        if self.mapping() != source:
            raise RuntimeError(f"Expected {source} before {target}")
        request_id = "athena-" + uuid.uuid4().hex
        self.write_pending({"id": request_id, "pair": self.identity})
        # Keep the request ID if the reply is lost. Recovery polls it before another SWAP.
        self.call("SWAP", core=self.names[0], other=self.names[1], **{"async": request_id})
        self.settle()
        if self.mapping() != target:
            raise RuntimeError(f"Solr did not confirm {target}")

    def restore(self):
        self.settle(recovering=True)
        if self.mapping() == "candidate":
            self.move("candidate", "original")


class ServingChecks:
    def __init__(self, args):
        self.base = args.athena_url.rstrip("/")
        self.client = StagingClient(self.base, ("basic", "licensed"))
        self.marker = args.marker
        self.marker_id = args.marker_id
        self.groups = [json.loads(line) for line in
                       (args.fixtures / "sql-facet-groups.jsonl").read_text().splitlines()]
        self.hidden = set((args.fixtures / "unavailable.txt").read_text().splitlines())
        self.ids = (args.fixtures / "ucum-ids.txt").read_text().splitlines()
        if "MedDRA" not in self.hidden or not any(row[0] == "MedDRA" and row[-1] > 0 for row in self.groups):
            raise ValueError("Expected distinct licensed and unlicensed MedDRA visibility")
        if len(self.ids) <= 1000 or not self.groups:
            raise ValueError("Expected a multi-page UCUM export and SQL facet groups")

    def search(self, identity="anonymous", **params):
        return json.loads(self.client.get(dict(_identity=identity, **params)))

    def __call__(self, phase):
        # A new connection per phase avoids reusing a socket left idle during a peak minute.
        conn = getattr(self.client.local, "connection", None)
        if conn is not None:
            conn.close()
            self.client.local.connection = None
        result = self.search(query=self.marker, vocabulary="SNOMED")
        expected = [self.marker_id] if phase == "candidate" else []
        if result["totalElements"] != len(expected) or [r["id"] for r in result["content"]] != expected:
            raise ValueError(f"Refresh marker mismatch on {phase}")
        synonym = self.search(query="MCncDiff", vocabulary="LOINC")
        if not synonym["content"] or synonym["content"][0]["id"] != 1005911:
            raise ValueError("LOINC synonym mismatch")
        for identity in self.client.headers:
            hidden = self.hidden - {"MedDRA"} if identity == "licensed" else self.hidden
            for filters in ({}, {"vocabulary": "MedDRA"}, {"domain": "Observation", "vocabulary": "LOINC"}):
                expected = sql_expected(self.groups, filters, hidden)
                result = self.search(identity, pageSize=10, **filters)
                if (result["totalElements"], result["facets"]) != expected:
                    raise ValueError(f"Incorrect totals or facets for {identity} and {filters}")
        with urlopen(self.base + "/api/v1/concepts/download/csv?query=UCUM&vocabulary=UCUM",
                     timeout=180) as response:
            reader = csv.reader(io.TextIOWrapper(response, encoding="utf-8", newline=""), delimiter="\t")
            header = ["Id", "Code", "Name", "Standard Class", "Domain", "Vocab", "Validity", "Concept"]
            if response.headers.get_content_type() != "text/csv" or next(reader) != header:
                raise ValueError("Unexpected UCUM export format")
            for expected_id in self.ids:
                row = next(reader, [])
                if len(row) != len(header) or row[0] != expected_id or row[5] != "UCUM":
                    raise ValueError("Incorrect UCUM export row")
            if next(reader, None) is not None:
                raise ValueError("Unexpected extra UCUM export row")


def latency(args, path, start, end=float("inf"), live=False, transition_phase=False):
    samples = interval(path, start, end, args.requests_per_minute, live=live, monotonic=True)
    result = assess(samples, args.p95_ms, args.p99_ms)
    if transition_phase:
        # Transitions may finish between scheduled arrivals.
        result["passed"] = not samples or result["passed"]
    else:
        result["passed"] = result["passed"] and len(samples) >= args.requests_per_minute
    return result


def wait_gate(args, path, start, process, cancelled):
    deadline = time.monotonic() + 240
    while time.monotonic() < deadline:
        if cancelled():
            raise InterruptedError("Rehearsal cancelled")
        if process.poll() is not None:
            raise RuntimeError(f"Replay exited unexpectedly ({process.returncode})")
        result = latency(args, path, start, live=True)
        if result["errors"] or (result["scheduled"] >= args.requests_per_minute and time.monotonic() >= start + 60):
            return result
        time.sleep(1)
    raise TimeoutError("No complete peak minute in four minutes")


def transition(pair, check, gate, record, cancelled):
    if pair.mapping() != "original":
        raise RuntimeError("Expected the original serving mapping before rehearsal")
    record("preflight")
    check("original")
    preflight = gate(float("-inf"))
    record("preflight_gate", result=preflight)
    if not preflight["passed"]:
        raise RuntimeError("Preflight peak gate failed")
    publishing = record("publish")
    if cancelled():
        raise InterruptedError("Rehearsal cancelled before publication")
    try:
        pair.move("original", "candidate")
        published = record("candidate_confirmed")
        check("candidate")
        candidate = gate(published)
        record("candidate_gate", result=candidate)
        if not candidate["passed"]:
            raise RuntimeError("Candidate peak gate failed")
    finally:
        try:
            rolling_back = record("rollback")
        finally:
            pair.restore()
        rolled_back = record("rollback_confirmed")
        check("original")
        record("original_verified")
    rollback = gate(rolled_back)
    record("rollback_gate", result=rollback)
    if not rollback["passed"]:
        raise RuntimeError("Rollback peak gate failed")
    return publishing, published, rolling_back, rolled_back


def stop_replay(process, stop):
    try:
        stop.touch()
        process.wait(timeout=360)
    except (OSError, subprocess.TimeoutExpired):
        process.kill()
        process.wait()
        raise


def rehearse(args, pair, directory, cancelled):
    trace = args.trace.read_bytes()
    queries = json.loads(trace)
    if not isinstance(queries, list) or not queries or not all(isinstance(q, dict) for q in queries):
        raise ValueError("Expected a nonempty array of Athena query objects")
    if pair.mapping() != "original":
        raise RuntimeError("Expected the original serving mapping")
    with tempfile.NamedTemporaryFile(dir=directory, prefix="trace-", suffix=".json", delete=False) as snapshot:
        snapshot.write(trace)
    check = ServingChecks(args)
    path = directory / "replay.jsonl"
    stop = directory / "stop"
    with (directory / "events.jsonl").open("x", buffering=1) as events:
        def record(event, **details):
            now = time.monotonic()
            print(json.dumps(dict(time=time.time(), monotonic=now, event=event, **details)), file=events, flush=True)
            return now

        record("start", trace_sha256=hashlib.sha256(trace).hexdigest())
        with path.open("xb") as out:
            cmd = [sys.executable, str(Path(__file__).with_name("stage_replay.py")),
                   args.athena_url, snapshot.name, "--requests-per-minute", str(args.requests_per_minute), "--stop-file", str(stop)]
            process = subprocess.Popen(cmd, stdout=out, start_new_session=True)
            try:
                bounds = transition(pair, check, lambda start: wait_gate(args, path, start, process, cancelled),
                                    record, cancelled)
            except Exception as error:
                record("failed", reason=str(error))
                raise
            finally:
                stop_replay(process, stop)
        if process.returncode:
            raise RuntimeError(f"Replay failed during drain ({process.returncode})")
        publishing, published, rolling_back, rolled_back = bounds
        phases = {phase: latency(args, path, begin, end, transition_phase=is_transition)
                  for phase, begin, end, is_transition in (
                      ("before", float("-inf"), publishing, False),
                      ("publishing", publishing, published, True),
                      ("candidate", published, rolling_back, False),
                      ("restoring", rolling_back, rolled_back, True),
                      ("rollback", rolled_back, float("inf"), False))}
        record("final_gates", phases=phases)
        print(json.dumps(phases))
        if cancelled():
            raise InterruptedError("Rehearsal cancelled")
        if not all(r["passed"] for r in phases.values()):
            raise RuntimeError("Full-interval peak gate failed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("rehearse", "restore"))
    parser.add_argument("--solr-url", required=True, help="Private staging URL ending in /solr")
    for name in ("serving", "candidate", "original-dir", "candidate-dir"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--runs-dir", type=Path, required=True, help="Shared staging rehearsal directory")
    parser.add_argument("--athena-url", default="http://127.0.0.1:8080")
    parser.add_argument("--trace", type=Path)
    parser.add_argument("--fixtures", type=Path)
    parser.add_argument("--marker", help="Candidate-only synonym on the SNOMED marker concept")
    parser.add_argument("--marker-id", type=int)
    parser.add_argument("--requests-per-minute", type=int)
    parser.add_argument("--p95-ms", type=float)
    parser.add_argument("--p99-ms", type=float)
    args = parser.parse_args()
    if args.action == "rehearse":
        if not all((args.trace, args.fixtures, args.marker, args.marker_id)):
            parser.error("rehearse requires --trace, --fixtures, --marker and --marker-id")
        if not args.requests_per_minute or args.requests_per_minute < 1:
            parser.error("rehearse requires a positive --requests-per-minute")
        if not all(n is not None and math.isfinite(n) and n > 0 for n in (args.p95_ms, args.p99_ms)):
            parser.error("rehearse requires finite, positive --p95-ms and --p99-ms")
    pair = CorePair(args)
    if not args.runs_dir.is_dir():
        parser.error("--runs-dir must be an existing durable directory")
    lock_fd = os.open(args.runs_dir, os.O_RDONLY)
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if args.action == "restore":
            pair.restore()
            print("Original physical core mapping verified")
        else:
            directory = Path(tempfile.mkdtemp(prefix="publication-", dir=args.runs_dir))
            print(directory, flush=True)
            interrupted = False

            def cancel(signum, frame):
                nonlocal interrupted
                interrupted = True

            signal.signal(signal.SIGTERM, cancel)
            signal.signal(signal.SIGINT, cancel)
            pair.settle()
            rehearse(args, pair, directory, lambda: interrupted)
    finally:
        os.close(lock_fd)


if __name__ == "__main__":
    main()
