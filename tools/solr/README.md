# Build a Solr 10 concept index

Athena uses the SolrJ 10.1.0 HTTP client and a standalone Solr 10.1.0 core. Rebuild the
index from the Athena v5 vocabulary database in a fresh core. The indexer reads the
`concepts_view` projection and sends JSON updates, replacing the Solr 8 DataImportHandler.
Keep the previous core and its matching Athena build available for rollback.

## Create and populate the core

Run these commands from the repository root with Docker, Python 3.9 or later and
`psql` available. The example creates a dedicated volume. Use a new volume name for
each independent rebuild.

```sh
docker volume create athena-solr10-example
docker run -d --name athena-solr10-example \
  -p 127.0.0.1:8984:8983 \
  -v athena-solr10-example:/var/solr \
  -v "$PWD/src/main/resources/solr10:/athena-config:ro" \
  solr:10.1.0 solr-precreate concepts /athena-config
```

Wait for `/solr/concepts/select?q=*:*&rows=0` to return HTTP 200. Point the standard
PostgreSQL client settings (`PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER` and, if needed,
`PGPASSFILE`) at an immutable restored Athena v5 database. The account needs read access
to the projection and its lookup tables. Use the same database snapshot for indexing
and verification. For Solr Basic authentication, set `SOLR_USER` and `SOLR_PASSWORD`.

```sh
CORE_URL=http://127.0.0.1:8984/solr/concepts
python3 tools/solr/index_snapshot.py "$CORE_URL"
```

The indexer checks the committed document count. It requires exclusive access to an
empty core. After an interrupted import, retry against a new empty core. For an
independent check of every ID, generate the expected count and digest from the source.

```sh
psql -XqAtw -v ON_ERROR_STOP=1 -c \
  "SELECT lpad(concept_id::text, 10, '0') FROM concepts_view ORDER BY concept_id" > source-ids.txt
python3 tools/solr/verify_core.py "$CORE_URL" "$(wc -l < source-ids.txt)" \
  "$(shasum -a 256 source-ids.txt | cut -d' ' -f1)"
```

Configure `athena.solrServerUrl` with the base URL ending in `/solr` and
`athena.solr.core.name` with the core name. For an API smoke test, start Athena with a
matching test database. The example verifier expects LOINC, ICD10CM and UCUM to be
visible to the anonymous user, a source synonym `MCncDiff` for LOINC concept 1005911,
and more UCUM rows than one export page. Use a fixture limited to those vocabularies.
It compares the synonym hit, filtered counts across five facet dimensions, and every
ordered ID in the tab-separated CSV export with PostgreSQL.

```sh
python3 tools/solr/verify_snapshot.py http://127.0.0.1:8080 --cursor-page-size 1000
```

## Transfer a prebuilt index

Use a closed, committed Solr 10.1.0 index and the matching configset. Create an
uncompressed tar containing `index/` and its regular files, excluding `write.lock`.
Record the SHA-256 of the archive at the source. Run the staging tool as a user with
write access to the destination Solr volume.

```sh
python3 tools/solr/stage_index.py "$NEW_INSTANCE_DIR" src/main/resources/solr10/conf \
  "$ARCHIVE_SHA256" < index.tar
```

The tool verifies the digest and installs the instance directory. Register it as a
new standalone core, then run `verify_core.py` against that core before using it.

## Compare search and rehearse publication

`benchmark/run.py quality` accepts a loopback Athena URL, output file, and `--cases`
JSON file. Each case has a `kind`, search `params`, and an optional expected concept
ID in `target`. Use `kind: "browse"` for SQL facet comparisons. For load tests,
`run.py load` accepts a JSON array of query parameter objects via `--trace` and an
explicit `--rate` in requests per second and `--count`. An optional `--peak-profile`
supplies 60 arrival counts in a `per_second` array. Use the same cases, trace and
schedule with each Athena/Solr pair.

`benchmark/compare.py DIRECTORY` reads `quality8.json`, `quality10.json`, and two
load rounds per version named, for example, `normal8-1.json`, `peak8-2.json` and
`burst10-1.json`. It compares ranked IDs, totals, facet buckets, errors and latency.
Place the facet groups and unavailable vocabulary list described below in that directory.

For a publication and rollback drill, prepare two **dedicated test cores** on one
standalone Solr server. Use a direct URL for that single server throughout recovery. Point the loopback test Athena at the serving core name. Give
the candidate an additional unique synonym on a chosen SNOMED concept. Both indexes
must otherwise match the check fixtures. The drill issues real CoreAdmin SWAP requests,
checks both mappings, restores the original and validates it again under load.

Supply the following files in a local fixture directory.

- `sql-facet-groups.jsonl` contains one JSON array per distinct group from
  `concepts_view`, in the order `vocabulary_id, domain_id, concept_class_id,
  standard_concept, invalid_reason, count(*)`. Preserve SQL nulls as JSON nulls.
- `unavailable.txt` lists vocabulary IDs hidden from anonymous and basic users, one
  per line. The licensed test account must additionally see MedDRA.
- `ucum-ids.txt` contains unpadded UCUM concept IDs in ascending numeric order, one per
  line. The drill expects more than 1,000 IDs and the LOINC synonym described above.

Set `ATHENA_BASIC_EMAIL`, `ATHENA_BASIC_PASSWORD`, `ATHENA_LICENSED_EMAIL` and
`ATHENA_LICENSED_PASSWORD` for dedicated test accounts. The trace accepts an optional
`_identity` per query (`anonymous`, `basic` or `licensed`), defaulting to anonymous.
Choose a rate and p95/p99 limits for the workload under test. Before starting, provide
an existing, durable runs directory for the journal and private trace copies. On macOS,
use Python 3.10 or later for a monotonic clock shared by the controller and replay process.

```sh
python3 tools/solr/benchmark/rehearse_publication.py rehearse \
  --solr-url "$SOLR_BASE_URL" --athena-url "$ATHENA_TEST_URL" \
  --serving "$SERVING_CORE" --candidate "$CANDIDATE_CORE" \
  --original-dir "$SERVING_INSTANCE_DIR" --candidate-dir "$CANDIDATE_INSTANCE_DIR" \
  --runs-dir "$RUNS_DIR" --trace "$TRACE_FILE" --fixtures "$FIXTURE_DIR" \
  --marker "$MARKER_TERM" --marker-id "$MARKER_ID" --requests-per-minute "$RATE" \
  --p95-ms "$P95_MS" --p99-ms "$P99_MS"
```

The instance directories must match the absolute paths reported by CoreAdmin STATUS.
A passing run requires at least one minute of scheduled arrivals in each phase,
zero failed requests and both latency percentiles within limits. Candidate and rollback
measurements start after CoreAdmin confirms each mapping. The report assesses arrivals
during each swap separately against the same limits, even for short transitions. Retain the runs
directory for recovery. After an interruption, use the `restore` action with the same
Solr URL, core names, instance paths and runs directory to reconcile the pending
request and verify the original mapping.

If CoreAdmin has lost the request ID, restore records the current JVM start time and
stops before inspecting or changing the mapping. Retry if the original request settles.
If it remains untracked, restart the dedicated standalone server after that observation
and rerun restore against the same endpoint. Restore checks the JVM start time through
the system information API before reconciling the physical core directories.
