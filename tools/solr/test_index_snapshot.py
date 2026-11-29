import json
import unittest

from index_snapshot import index_row


class SynonymIndexingTest(unittest.TestCase):
    def test_exact_term_at_byte_limit(self):
        document = json.dumps({"concept_synonym_name": "é" * 16383}, ensure_ascii=False).encode()
        self.assertEqual(document, index_row(document))

    def test_oversized_terms_retain_every_synonym(self):
        for synonyms in ["a " * 16384 + "last", "界" * 10923, "Ⱥ" * 15000]:
            with self.subTest(length=len(synonyms)):
                row = json.dumps({"id": "1", "concept_synonym_name": synonyms}, ensure_ascii=False).encode()
                self.assertEqual({"id": "1", "concept_synonym_overflow": synonyms}, json.loads(index_row(row)))


if __name__ == "__main__":
    unittest.main()
