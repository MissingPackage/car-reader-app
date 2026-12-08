#!/usr/bin/env python3
"""Regenerate every bundled OBDb table listed in tools/obdb/tables.tsv at its pinned commit.

Usage (from the repository root):
  python3 -I tools/obdb/regenerate.py [KotlinObjectName ...]

tables.tsv has one line per table: Kotlin object, OBDb repository, commit, brand module directory. To add a
table or move one to a newer commit, edit that file (and the brand's ATTRIBUTION.md), then run this script.
Each signal set is downloaded into a new empty directory outside the repository and handed to
generate_obdb_table.py as a path, so nothing downloaded is ever executed.
"""
import pathlib
import subprocess
import sys
import tempfile
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[2]
MANIFEST = ROOT / "tools" / "obdb" / "tables.tsv"
GENERATOR = ROOT / "tools" / "obdb" / "generate_obdb_table.py"


def main():
    wanted = set(sys.argv[1:])
    rows = [line.split("\t") for line in MANIFEST.read_text().splitlines() if line and not line.startswith("#")]
    for obj, repo, sha, brand in rows:
        if wanted and obj not in wanted:
            continue
        package = f"io.carreader.brands.{brand}.data"
        out = ROOT / "brands" / brand / "src" / "commonMain" / "kotlin" / "io" / "carreader" / "brands" / brand / "data" / f"{obj}.kt"
        url = f"https://raw.githubusercontent.com/OBDb/{repo}/{sha}/signalsets/v3/default.json"
        with tempfile.TemporaryDirectory() as tmp:
            src = pathlib.Path(tmp) / "default.json"
            with urllib.request.urlopen(url, timeout=60) as response:
                src.write_bytes(response.read())
            subprocess.run(
                [sys.executable, "-I", str(GENERATOR), str(src), repo, sha, obj, package, f"brands/{brand}/ATTRIBUTION.md", str(out)],
                check=True,
            )


if __name__ == "__main__":
    main()
