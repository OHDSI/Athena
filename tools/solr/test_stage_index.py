import hashlib
import io
from pathlib import Path
import tarfile
import tempfile
import unittest

from stage_index import stage


def archive():
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w") as tar:
        commit = tarfile.TarInfo("index/segments_1")
        commit.size = 5
        tar.addfile(commit, io.BytesIO(b"index"))
    return output.getvalue()


class StageIndexTest(unittest.TestCase):
    def test_checksum_failure_allows_retry_and_published_directory_is_preserved(self):
        payload = archive()
        digest = hashlib.sha256(payload).hexdigest()
        with tempfile.TemporaryDirectory() as work:
            base = Path(work)
            conf = base / "config"
            conf.mkdir()
            (conf / "solrconfig.xml").write_text("<config/>")
            dst = base / "candidate"
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                stage(io.BytesIO(payload), dst, conf, "0" * 64)
            self.assertFalse(dst.exists())
            self.assertEqual(stage(io.BytesIO(payload), dst, conf, digest)["tar_sha256"], digest)
            with self.assertRaises(FileExistsError):
                stage(io.BytesIO(payload), dst, conf, digest)
            self.assertEqual((dst / "data/index/segments_1").read_bytes(), b"index")
            self.assertTrue((dst / "conf/solrconfig.xml").is_file())
            self.assertFalse((dst / "core.properties").exists())
