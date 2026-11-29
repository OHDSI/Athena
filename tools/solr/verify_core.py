#!/usr/bin/env python3
"""Verify every ordered document ID on a committed, immutable Athena candidate."""
import argparse
import base64
import hashlib
import json
import os
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def verify(core_url, expected_count, expected_digest):
    if expected_count <= 0:
        raise ValueError("Expected document count must be positive")
    if len(expected_digest) != 64 or any(c not in "0123456789abcdef" for c in expected_digest):
        raise ValueError("Expected a lowercase SHA-256 digest")
    headers = {}
    if "SOLR_USER" in os.environ:
        credentials = os.environ["SOLR_USER"] + ":" + os.environ["SOLR_PASSWORD"]
        headers["Authorization"] = "Basic " + base64.b64encode(credentials.encode()).decode()

    digest = hashlib.sha256()
    count = 0
    previous_id = ""
    cursor = "*"
    while True:
        params = urlencode({"q": "*:*", "fl": "id", "rows": 20000, "sort": "id asc",
                            "cursorMark": cursor, "wt": "json"})
        request = Request(core_url.rstrip("/") + "/select?" + params, headers=headers)
        with urlopen(request, timeout=180) as response:
            result = json.load(response)
        header = result["responseHeader"]
        if header["status"] != 0 or header.get("partialResults"):
            raise ValueError("Incomplete Solr response")
        page = result["response"]
        if page["numFound"] != expected_count:
            raise ValueError(f"Expected {expected_count} documents, found {page['numFound']}")
        for doc in page["docs"]:
            doc_id = doc["id"]
            if doc_id <= previous_id:
                raise ValueError("Cursor returned unordered or duplicate IDs")
            digest.update((doc_id + "\n").encode())
            previous_id = doc_id
            count += 1
        next_cursor = result["nextCursorMark"]
        if next_cursor == cursor:
            break
        cursor = next_cursor

    actual = digest.hexdigest()
    if count != expected_count or actual != expected_digest:
        raise ValueError(f"Scanned {count} documents with digest {actual}")
    return {"documents": count, "ids_sha256": actual}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("core_url")
    parser.add_argument("source_count", type=int)
    parser.add_argument("source_ids_sha256", help="SHA-256 of the newline-terminated, sorted padded source IDs")
    args = parser.parse_args()
    print(json.dumps(verify(args.core_url, args.source_count, args.source_ids_sha256)))
