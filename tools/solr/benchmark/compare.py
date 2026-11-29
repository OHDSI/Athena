#!/usr/bin/env python3
"""Summarize paired API results, SQL facet checks and open-loop latency samples."""
import argparse
from collections import Counter
import json
from pathlib import Path
from statistics import mean

from run import percentile

DIMENSIONS = ["vocabulary_id", "domain_id", "concept_class_id", "standard_concept", "invalid_reason"]
PARAMS = ["vocabulary", "domain", "conceptClass", "standardConcept", "invalidReason"]


def read(path):
    return json.loads(path.read_text())


def sql_expected(groups, params, hidden):
    facets = {field: {} for field in DIMENSIONS}
    total = 0
    selected = {key: value if isinstance(value, list) else [value] for key, value in params.items() if value != []}
    for row in groups:
        count = row[-1]
        # mincount=0 retains indexed terms even when every document in a bucket is hidden.
        for index, field in enumerate(DIMENSIONS):
            if row[index] is not None and (index != 0 or row[0] not in hidden):
                facets[field].setdefault(row[index], 0)
        if row[0] in hidden:
            continue
        mismatches = {
            index for index, key in enumerate(PARAMS)
            if key in selected and row[index] not in selected[key]
        }
        if not mismatches:
            total += count
        for index, field in enumerate(DIMENSIONS):
            if row[index] is not None and not (mismatches - {index}):
                facets[field][row[index]] += count
    return total, facets


def quality(directory):
    old, new = [read(directory / f"quality{version}.json") for version in (8, 10)]
    hidden = set((directory / "unavailable.txt").read_text().splitlines())
    groups = [json.loads(line) for line in (directory / "sql-facet-groups.jsonl").read_text().splitlines()]
    if len(old) != len(new) or not old:
        raise ValueError("Quality runs have different or empty case sets")
    changes, targets, overlaps = [], [], []
    totals = Counter(total_differences=0, facets_differences=0)
    sql_misses = []
    for baseline, candidate in zip(old, new):
        if any(baseline[key] != candidate[key] for key in ("params", "target", "kind")):
            raise ValueError("Unpaired quality captures")
        params = baseline["params"]
        totals["queries"] += 1
        totals["bucket_comparisons"] += sum(len(buckets) for buckets in baseline["facets"].values())
        for key in ("total", "facets"):
            if baseline[key] != candidate[key]:
                totals[key + "_differences"] += 1
                changes.append({"params": params, "difference": key})

        target = baseline["target"]
        if target is not None:
            ranks = [r["ids"].index(target) + 1 if target in r["ids"] else None for r in (baseline, candidate)]
            targets.append([params, target, *ranks])
        if baseline["kind"] == "browse":
            total, facets = sql_expected(groups, params, hidden)
            totals["sql_browse_queries"] += 1
            for version, response in ((8, baseline), (10, candidate)):
                if total != response["total"] or facets != response["facets"]:
                    sql_misses.append({
                        "version": version, "params": params, "sql_count": total, "api_count": response["total"],
                        "dimensions": [field for field in DIMENSIONS if facets[field] != response["facets"].get(field)],
                    })
        elif baseline["ids"] or candidate["ids"]:
            old_ids, new_ids = baseline["ids"], candidate["ids"]
            overlap = len(set(old_ids) & set(new_ids)) / max(len(old_ids), len(new_ids))
            overlaps.append(overlap)
            totals["ranked_nonempty"] += 1
            totals["same_first"] += old_ids[:1] == new_ids[:1]
            totals["same_order"] += old_ids == new_ids
            if old_ids != new_ids:
                changes.append({"params": params, "difference": "rank", "old": old_ids, "new": new_ids, "overlap": overlap})
    mrr = [mean(1 / target[col] if target[col] else 0 for target in targets) for col in (2, 3)] if targets else [None, None]
    return dict(totals=dict(totals), mean_overlap=mean(overlaps) if overlaps else None, mrr_at_10=mrr,
                targets=targets, changes=changes, sql_misses=sql_misses)


def latency(directory):
    output = {}
    for profile in ("normal", "peak", "burst"):
        output[profile] = {}
        schedules = {}
        for version in (8, 10):
            rounds = [read(directory / f"{profile}{version}-{r}.json") for r in (1, 2)]
            if rounds[0]["rate"] != rounds[1]["rate"]:
                raise ValueError(f"Mixed offered rates for {profile} on Solr {version}")
            schedules[version] = [
                (r["rate"], r["count"], r["offset"], r["trace_sha256"], r.get("profile_sha256"))
                for r in rounds
            ]
            if any(len(r["samples"]) != r["count"] for r in rounds):
                raise ValueError(f"Incomplete {profile} samples for Solr {version}")
            samples = [s for r in rounds for s in r["samples"]]
            durations = [s["latency_ms"] for s in samples if s["ok"]]
            errors = Counter(s["error"] for s in samples if not s["ok"])
            percentiles = (("p50", .50), ("p95", .95), ("p99", .99))
            output[profile][version] = dict(
                offered_rps=rounds[0]["rate"], requests=len(samples), errors=dict(errors),
                achieved_rps=len(durations) / sum(r["elapsed_seconds"] for r in rounds),
                ms={label: percentile(durations, q) for label, q in percentiles} if durations else {},
                round_p95_ms=[r["p95"] for r in rounds],
            )
        if schedules[8] != schedules[10]:
            raise ValueError(f"Unpaired request schedules for {profile}")
    return output


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path)
    args = parser.parse_args()
    print(json.dumps({"quality": quality(args.results), "latency": latency(args.results)}, indent=2))
