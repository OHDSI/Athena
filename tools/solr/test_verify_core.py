import hashlib
import io
import json
import unittest
from unittest.mock import patch

from verify_core import verify


def page(ids, next_cursor, partial=False):
    payload = {"responseHeader": {"status": 0, "partialResults": partial},
               "response": {"numFound": 2, "docs": [{"id": i} for i in ids]},
               "nextCursorMark": next_cursor}
    return io.BytesIO(json.dumps(payload).encode())


class VerifyCoreTest(unittest.TestCase):
    url = "http://127.0.0.1:8983/solr/candidate"
    digest = hashlib.sha256(b"0000000001\n0000000002\n").hexdigest()

    def test_verifies_all_pages(self):
        pages = [page(["0000000001"], "a"), page(["0000000002"], "b"), page([], "b")]
        with patch("verify_core.urlopen", side_effect=pages) as get:
            self.assertEqual(verify(self.url, 2, self.digest)["documents"], 2)
            self.assertIn("cursorMark=a", get.call_args_list[1].args[0].full_url)

    def test_same_count_with_different_id_fails(self):
        pages = [page(["0000000001", "0000000003"], "b"), page([], "b")]
        with patch("verify_core.urlopen", side_effect=pages), self.assertRaisesRegex(ValueError, "digest"):
            verify(self.url, 2, self.digest)

    def test_rejects_partial_results(self):
        with patch("verify_core.urlopen", return_value=page([], "*", partial=True)):
            with self.assertRaisesRegex(ValueError, "Incomplete"):
                verify(self.url, 2, self.digest)
