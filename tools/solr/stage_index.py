#!/usr/bin/env python3
"""Install a closed, standalone Lucene index from an uncompressed tar stream."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tarfile
import tempfile


class DigestReader:
    def __init__(self, stream):
        self.stream = stream
        self.digest = hashlib.sha256()

    def read(self, size):
        data = self.stream.read(size)
        self.digest.update(data)
        return data


def sync_path(path):
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def stage(stream, destination, config, expected_digest):
    if not re.fullmatch("[a-f0-9]{64}", expected_digest):
        raise ValueError("Expected a lowercase SHA-256 of the uncompressed tar")
    if not (config / "solrconfig.xml").is_file():
        raise ValueError("Expected the conf directory of the matching Solr configset")

    if destination.exists() or destination.is_symlink():
        raise FileExistsError(destination)
    with tempfile.TemporaryDirectory(prefix=".athena-index-", dir=destination.parent) as scratch:
        instance = Path(scratch) / "instance"
        data = instance / "data"
        index = data / "index"
        index.mkdir(parents=True)
        reader = DigestReader(stream)
        with tarfile.open(fileobj=reader, mode="r|") as archive:
            for member in archive:
                if member.name == "index" and member.isdir():
                    continue
                match = re.fullmatch(r"index/([A-Za-z0-9_][A-Za-z0-9_.-]*)", member.name)
                if not match or not member.isfile() or match[1] == "write.lock":
                    raise ValueError(f"Unexpected index archive entry {member.name!r}")
                with (index / match[1]).open("xb") as out, archive.extractfile(member) as src:
                    shutil.copyfileobj(src, out, length=1024 * 1024)
        # tarfile may stop at the end marker before consuming the final padding.
        while reader.read(1024 * 1024):
            pass
        if reader.digest.hexdigest() != expected_digest:
            raise ValueError("Index archive SHA-256 mismatch")
        if not any(re.fullmatch(r"segments_[0-9a-z]+", f.name) for f in index.iterdir()):
            raise ValueError("Index archive contains no Lucene commit")
        shutil.copytree(config, instance / "conf")
        # Include writeback for this instance in the measured import, before registration.
        for directory, _, files in os.walk(instance, topdown=False):
            for name in files:
                sync_path(Path(directory) / name)
            sync_path(directory)
        if destination.exists() or destination.is_symlink():
            raise FileExistsError(destination)
        # Concurrent imports can never replace the winner's nonempty directory.
        instance.rename(destination)
        sync_path(destination.parent)
    return {"instance": destination.name, "tar_sha256": expected_digest}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path, help="New, unpublished Solr instance directory")
    parser.add_argument("config", type=Path, help="The matching configset's conf directory")
    parser.add_argument("tar_sha256")
    args = parser.parse_args()
    print(json.dumps(stage(sys.stdin.buffer, args.destination, args.config, args.tar_sha256)))
