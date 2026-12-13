import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from tools.check_network_traffic_census import ROOT, check_sources


class NetworkTrafficCensusPreflightTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.sources = Path(directory.name)
        policy = json.loads((ROOT / "tools/network_traffic_census.json").read_text(encoding="utf-8"))
        self.policy = {
            "primitive": policy["primitive"],
            "native_engine": "Engine.kt",
            "literal_only": ["Address.kt"],
            "classified": {"Engine.kt": "PEERS", "Known.kt": "REMOTE_CLIENTS"},
        }
        self.write("Engine.kt", "import org.libtorrent4j.TorrentHandle")
        self.write("Known.kt", "delegate.openConnection()")
        self.write("Address.kt", "InetAddress.getByName(literal)")

    def write(self, filename, text):
        (self.sources / filename).write_text(text, encoding="utf-8")

    def test_unclassified_connection_points_to_its_source_and_line(self):
        self.write("New.kt", "// delegate.openConnection()\n\nval client = delegate.openConnection()")
        self.assertEqual(
            ["New.kt:3: unclassified network path. Review the traffic class and proxy coverage declarations."],
            check_sources(self.sources, self.policy),
        )
        self.policy["classified"]["New.kt"] = "REMOTE_CLIENTS"
        self.assertEqual([], check_sources(self.sources, self.policy))

    def test_stale_entries_and_missing_native_owner_fail(self):
        self.write("Known.kt", "// delegate.openConnection()")
        (self.sources / "Engine.kt").unlink()
        self.assertEqual(
            ["Known.kt: census entry has no remaining primitive",
             "Engine.kt: native traffic owner is missing from the census"],
            check_sources(self.sources, self.policy),
        )
