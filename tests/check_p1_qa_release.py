"""REL-02: dry-run the workflow's release asset arguments, never call GitHub."""
from pathlib import Path
import re
import shlex
import unittest

ROOT = Path(__file__).resolve().parents[1]
ASSETS = {"filesystem-tools-source.tar.gz", "terminal-tools-source.tar.gz"}


class SourceDistribution(unittest.TestCase):
    def test_both_corresponding_sources_are_in_signed_release_asset_arguments(self):
        workflow = (ROOT / ".github/workflows/release.yml").read_text()
        flat = re.sub(r"\\\s*\n\s*", " ", workflow)
        commands = [s for s in flat.splitlines() if s.strip().startswith("gh release create ")]
        self.assertEqual(len(commands), 1)
        # Expand only the release-dist glob against the exact two synthetic
        # archives. Shell commands in a workflow are never executed here.
        import fnmatch
        dist = ["release-dist/" + a for a in ASSETS]
        selected = {Path(f).name for arg in shlex.split(commands[0])
                    for f in dist if fnmatch.fnmatchcase(f,arg)}
        self.assertEqual(ASSETS, selected,
                         "missing corresponding source in gh release create assets")


if __name__ == "__main__":
    unittest.main()
