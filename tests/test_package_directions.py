"""The torrent engine and the shared models must not depend on the app's screens.

Everything in the root package can draw, hold app state or start work, and most of it uses the engine and the models. A
reference back up makes a change to a screen a change to the engine too. What both sides need belongs in the package that
owns it: a rule about magnets in model, a file or preference primitive in storage, a fact about a transfer in engine.
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app/src/main/java/io/github/gamesbyian/chunks"
BELOW_THE_SCREENS = ("engine", "model")
# A lowercase last name is a function of the root package; a lowercase name followed by a dot is another package.
UPWARD = re.compile(r"\bio\.github\.gamesbyian\.chunks\.([A-Z]\w*|\*|[a-z]\w*(?![\w.]))|\bimport androidx\.compose\.")


def upward_references(source):
    return [line.strip() for line in source.splitlines() if UPWARD.search(line) and not line.startswith("package ")]


class PackageDirectionsTest(unittest.TestCase):
    def test_engine_and_model_do_not_reach_up_to_the_screens(self):
        found = {}
        for package in BELOW_THE_SCREENS:
            files = sorted((APP / package).rglob("*.kt"))
            self.assertGreater(len(files), 20, package)
            for path in files:
                if lines := upward_references(path.read_text(encoding="utf-8")):
                    found[str(path.relative_to(APP))] = lines
        self.assertEqual({}, found, "Move what is shared to the package that owns it")

    def test_every_form_of_reference_is_recognised(self):
        for line in ("import io.github.gamesbyian.chunks.MagnetDraftSummary", "import io.github.gamesbyian.chunks.*",
                     "import io.github.gamesbyian.chunks.remoteReview", "val a = io.github.gamesbyian.chunks.remoteReview(b)",
                     "import io.github.gamesbyian.chunks.remoteReview as review",
                     "val a = io.github.gamesbyian.chunks.LocalEngineHolder.current()",
                     "import androidx.compose.runtime.Composable"):
            self.assertEqual([line], upward_references(line))
        self.assertEqual([], upward_references("package io.github.gamesbyian.chunks.engine\nimport io.github.gamesbyian.chunks.l10n.tr\nimport io.github.gamesbyian.chunks.model.Units"))


if __name__ == "__main__":
    unittest.main()
