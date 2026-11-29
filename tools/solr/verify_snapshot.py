#!/usr/bin/env python3
"""Check the packaged Athena API against the restored LOINC/ICD10CM/UCUM search snapshot."""
import argparse
import csv
import hashlib
import io
import json
import subprocess
from urllib.parse import urlencode
from urllib.request import urlopen


def sql(query):
    return subprocess.check_output(
        ["psql", "-XAtqw", "-v", "ON_ERROR_STOP=1", "-c", query], encoding="utf-8"
    ).splitlines()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify(base_url, cursor_page_size):
    endpoint = base_url.rstrip("/") + "/api/v1/concepts"

    def search(**params):
        with urlopen(endpoint + "?" + urlencode(params), timeout=60) as response:
            return json.load(response)

    # Check the source before attributing this hit to the synonym field.
    synonym_id = 1005911
    matched = sql("""
        SELECT c.concept_id FROM concept c JOIN concept_synonym s USING (concept_id)
        WHERE c.concept_id = 1005911 AND lower(s.concept_synonym_name) = 'mcncdiff'
          AND position('mcncdiff' in lower(concat_ws(' ', c.concept_code, c.concept_name,
              c.domain_id, c.vocabulary_id, c.concept_class_id))) = 0
    """)
    require(str(synonym_id) in matched, "Expected LOINC synonym is absent in the source snapshot")
    hits = search(query="MCncDiff", vocabulary="LOINC", page=1, pageSize=50)
    ids = [hit["id"] for hit in hits["content"]]
    require(synonym_id in ids, "Synonym-only concept missing from Athena response")
    print(f"Synonym MCncDiff -> {synonym_id}, rank {ids.index(synonym_id) + 1}")

    filters = {"vocabulary_id": "vocabulary_id='LOINC'", "domain_id": "domain_id='Observation'"}
    result = search(vocabulary="LOINC", domain="Observation", page=1, pageSize=10)
    expected_total = int(sql("SELECT count(*) FROM concepts_view WHERE " + " AND ".join(filters.values()))[0])
    require(expected_total > 0 and result["totalElements"] == expected_total, "Filtered hit count differs")
    require(result["content"] and all(hit["domain"] == "Observation" and hit["vocabulary"] == "LOINC"
                                      for hit in result["content"]), "Filters did not constrain results")
    dimensions = {"vocabulary_id", "domain_id", "invalid_reason", "standard_concept", "concept_class_id"}
    require(result["facets"].keys() == dimensions, "Unexpected facet dimensions")
    for field in sorted(dimensions):
        # The current dimension excludes its own filter. mincount=0 retains empty buckets.
        where = " AND ".join(clause for key, clause in filters.items() if key != field)
        rows = sql(f"SELECT json_build_array({field}, count(*) FILTER (WHERE {where})) "
                   f"FROM concepts_view GROUP BY {field}")
        require(result["facets"][field] == dict(map(json.loads, rows)), f"{field} buckets differ from SQL")
    print(f"Filtered hits {expected_total}, all five facet maps match PostgreSQL")

    params = urlencode({"query": "UCUM", "vocabulary": "UCUM"})
    expected = sql("SELECT concept_id FROM concepts_view WHERE vocabulary_id='UCUM' ORDER BY concept_id")
    require(len(expected) > cursor_page_size > 0, "Snapshot must span multiple configured cursor pages")
    with urlopen(endpoint + "/download/csv?" + params, timeout=120) as response:
        require(response.headers.get_content_type() == "text/csv", "Unexpected export content type")
        reader = csv.reader(io.TextIOWrapper(response, encoding="utf-8", newline=""), delimiter="\t")
        header = next(reader)
        require(header == ["Id", "Code", "Name", "Standard Class", "Domain", "Vocab", "Validity", "Concept"],
                "Unexpected CSV header")
        actual = []
        for row in reader:
            require(len(row) == len(header) and row[5] == "UCUM", "Incomplete or unfiltered CSV row")
            actual.append(row[0])
    require(actual == expected, "CSV IDs differ from ordered source IDs")
    digest = hashlib.sha256(("\n".join(actual) + "\n").encode()).hexdigest()
    print(f"CSV matched all {len(actual)} ordered IDs, SHA-256 {digest}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base_url", help="Base URL of the local running Athena backend")
    parser.add_argument("--cursor-page-size", type=int, default=1000,
                        help="Value of solr.limit.max.page.size in the running application")
    args = parser.parse_args()
    verify(args.base_url, args.cursor_page_size)
