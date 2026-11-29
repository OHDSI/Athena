#!/usr/bin/env python3
"""Index one restored Athena v5 snapshot into a fresh, exclusively owned Solr core."""
import argparse
import base64
import itertools
import json
import os
import subprocess
from urllib.request import Request, urlopen

MAX_TERM_BYTES = 32766

# Keep the DIH projection, including the padded string key used for CSV cursor ordering.
QUERY = """
SELECT json_strip_nulls(row_to_json(doc)) FROM (
    SELECT lpad(c.concept_id::text, 10, '0') AS id, c.concept_id, c.concept_code,
           c.concept_name, c.concept_class_id, c.domain_id, c.vocabulary_id,
           c.standard_concept, c.invalid_reason, d.domain_name, v.vocabulary_name,
           c.concept_synonym_name
    FROM concepts_view c
    JOIN domain d USING (domain_id)
    JOIN vocabulary v USING (vocabulary_id)
    ORDER BY c.concept_id
) doc
"""


def index_row(row):
    """Route an oversized synonym aggregate to the full-text-only source field."""
    # UTF-8 uses at most four bytes per lowercased code point in Lucene.
    if len(row) <= MAX_TERM_BYTES // 4:
        return row
    doc = json.loads(row)
    synonyms = doc.get("concept_synonym_name", "")
    if max(len(synonyms.encode()), len(synonyms.lower().encode())) <= MAX_TERM_BYTES:
        return row
    doc["concept_synonym_overflow"] = doc.pop("concept_synonym_name")
    return json.dumps(doc, ensure_ascii=False).encode()


def index(core_url, batch_size):
    headers = {"Content-Type": "application/json"}
    if "SOLR_USER" in os.environ:
        login = os.environ["SOLR_USER"] + ":" + os.environ["SOLR_PASSWORD"]
        headers["Authorization"] = "Basic " + base64.b64encode(login.encode()).decode()

    def request(path, data=None):
        req = Request(core_url.rstrip("/") + path, data=data, headers=headers)
        with urlopen(req, timeout=120) as response:
            result = json.load(response)
        if result["responseHeader"]["status"] != 0:
            raise RuntimeError("Solr rejected request to " + path)
        return result

    def count():
        return request("/select?q=*:*&rows=0&wt=json")["response"]["numFound"]

    if count():
        raise ValueError("Target core must be newly created and empty")
    total = 0
    # psql's cursor fetches bounded batches from a single SQL snapshot.
    with subprocess.Popen(
        ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-v", "FETCH_COUNT=1000", "-c", QUERY],
        stdout=subprocess.PIPE,
    ) as source:
        try:
            while batch := list(itertools.islice(source.stdout, batch_size)):
                request("/update?wt=json", b"[" + b",".join(map(index_row, batch)) + b"]")
                previous = total
                total += len(batch)
                if total // 300000 != previous // 300000:
                    request("/update?wt=json", b'{"commit":{"openSearcher":false}}')
        finally:
            source.stdout.close()
        if source.wait():
            raise RuntimeError("PostgreSQL export failed")
    if total == 0:
        raise ValueError("Empty vocabulary projection")
    request("/update?wt=json", b'{"commit":{"waitSearcher":true}}')
    committed = count()
    if committed != total:
        raise ValueError(f"Source returned {total} documents, core contains {committed}")
    print(json.dumps({"source_rows": total, "committed_documents": committed}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("core_url", help="URL of a fresh private target, including /solr/<core>")
    parser.add_argument("--batch-size", type=int, default=1000)
    args = parser.parse_args()
    if args.batch_size < 1:
        parser.error("--batch-size must be positive")
    index(args.core_url, args.batch_size)
