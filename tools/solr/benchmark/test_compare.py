import json
from pathlib import Path
from tempfile import TemporaryDirectory
import time
import unittest
from unittest.mock import Mock

from compare import latency, sql_expected
from run import timed_request


class BenchmarkTest(unittest.TestCase):
    def test_empty_selection_and_hidden_only_classes(self):
        groups = [["LOINC", "Observation", "Lab", None, "Valid", 2],
                  ["MedDRA", "Condition", "Hidden class", None, "Valid", 3]]
        total, facets = sql_expected(groups, {"domain": []}, {"MedDRA"})
        self.assertEqual(total, 2)
        self.assertEqual(facets["concept_class_id"], {"Lab": 2, "Hidden class": 0})
        self.assertEqual(facets["vocabulary_id"], {"LOINC": 2})

    def test_rejects_mixed_rates_before_pooling(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            for number in (1, 2):
                (root / f"normal8-{number}.json").write_text(json.dumps({"rate": number}))
            with self.assertRaisesRegex(ValueError, "Mixed offered rates"):
                latency(root)

    def test_search_response_types(self):
        for content, facets, ok in (([], {}, True), ({}, {}, False), ([], [], False)):
            client = Mock()
            client.get.return_value = json.dumps({"content": content, "facets": facets})
            self.assertEqual(timed_request(client, {}, time.monotonic())["ok"], ok)
