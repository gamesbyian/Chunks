import hashlib
import io
import json
import sys
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
import dependency_sbom as tool  # noqa: E402

TREE = """
releaseRuntimeClasspath - Runtime classpath of '/release'.
+--- org.jetbrains.kotlin:kotlin-stdlib:2.2.10 -> 2.2.21
|    \\--- org.jetbrains:annotations:13.0 -> 23.0.0
+--- androidx.compose:compose-bom:2026.09.00
|    +--- androidx.compose.ui:ui:1.12.1 (c)
+--- androidx.compose.ui:ui -> 1.12.1
|    \\--- org.jetbrains.kotlin:kotlin-stdlib:2.2.21 (*)
+--- project :shared
\\--- org.libtorrent4j:libtorrent4j:2.1.0-39
"""
ARM = b"arm64 engine"
X86 = b"x86_64 engine"
LOCK = {"release_tag": "libtorrent4j-native-test-r1",
        "android_arm64_v8a_sha256": hashlib.sha256(ARM).hexdigest(),
        "android_x86_64_sha256": hashlib.sha256(X86).hexdigest()}
SHA = "a" * 40


def apk(path: Path, x86=X86, entries=None):
    with zipfile.ZipFile(path, "w") as archive:
        for name, data in (entries if entries is not None else
                           [("lib/arm64-v8a/libtorrent4j.so", ARM), ("lib/x86_64/libtorrent4j.so", x86)]):
            archive.writestr(name, data)
        archive.writestr("classes.dex", b"dex")
    return path


class DependencySbomTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())

    def test_release_scan_and_probe_only_consume_shared_gradle_caches(self):
        workflow = Path(__file__).resolve().parents[1] / ".github/workflows/dependency-assurance.yml"
        steps = workflow.read_text(encoding="utf-8").split("\n      - ")
        setups = [step for step in steps if step.startswith("uses: gradle/actions/setup-gradle@")]
        self.assertEqual(3, len(setups))
        for setup in setups:
            self.assertIn("          cache-read-only: true", setup.splitlines())
            self.assertNotIn("cache-write-only:", setup)

    def test_resolved_versions_only_without_constraints_or_projects(self):
        self.assertEqual(tool.resolved_maven(TREE), [
            ("androidx.compose", "compose-bom", "2026.09.00"), ("androidx.compose.ui", "ui", "1.12.1"),
            ("org.jetbrains", "annotations", "23.0.0"), ("org.jetbrains.kotlin", "kotlin-stdlib", "2.2.21"),
            ("org.libtorrent4j", "libtorrent4j", "2.1.0-39")])

    def test_unresolved_or_empty_trees_are_refused(self):
        with self.assertRaises(ValueError):
            tool.resolved_maven("+--- org.example:broken:1.0 FAILED\n")
        with self.assertRaises(ValueError):
            tool.resolved_maven("no dependencies\n")

    def test_sbom_hashes_packaged_engines_and_lists_embedded_components(self):
        document = tool.sbom(TREE, apk(self.dir / "a.apk"), SHA, LOCK)
        files = [c for c in document["components"] if c["type"] == "file"]
        self.assertEqual([f["hashes"][0]["content"] for f in files], [LOCK["android_arm64_v8a_sha256"],
                                                                     LOCK["android_x86_64_sha256"]])
        embedded = {c["name"]: c.get("version") for c in files[0]["components"]}
        self.assertEqual(embedded["openssl"], "3.5.10")
        self.assertIn("libdatachannel", embedded)
        self.assertEqual(document, tool.sbom(TREE, self.dir / "a.apk", SHA, LOCK), "deterministic")

    def test_an_engine_that_is_not_the_pin_is_refused(self):
        with self.assertRaisesRegex(ValueError, "not the pinned"):
            tool.sbom(TREE, apk(self.dir / "b.apk", x86=b"upstream 3.5.5"), SHA, LOCK)

    def test_unreviewed_advisories_fail_and_reviewed_ones_are_reported(self):
        document = tool.sbom(TREE, apk(self.dir / "c.apk"), SHA, LOCK)
        purls = sorted(c["purl"] for c in document["components"] if c.get("purl"))

        def post(body):
            queries = json.loads(body)["queries"]
            return json.dumps({"results": [
                {"vulns": [{"id": "GHSA-test-0001"}]} if "kotlin-stdlib" in q["package"]["purl"] else {}
                for q in queries]}).encode()

        report, unreviewed = tool.advisories(document, {}, post)
        self.assertEqual(unreviewed, ["GHSA-test-0001 pkg:maven/org.jetbrains.kotlin/kotlin-stdlib@2.2.21"])
        triage = {"GHSA-test-0001": {"packages": ["pkg:maven/org.jetbrains.kotlin/kotlin-stdlib"],
                                     "disposition": "not-applicable", "reason": "fixture"}}
        report, unreviewed = tool.advisories(document, triage, post)
        self.assertEqual(unreviewed, [])
        self.assertTrue(report[0].startswith("GHSA-test-0001"))
        self.assertTrue(report[-1].startswith("manual-upstream-review: boost"))
        self.assertEqual(len(purls), 5)

    def test_incomplete_or_paginated_osv_replies_are_unknown_not_clean(self):
        document = tool.sbom(TREE, apk(self.dir / "d.apk"), SHA, LOCK)
        with self.assertRaises(ValueError):
            tool.advisories(document, {}, lambda body: b'{"results": []}')
        with self.assertRaises(ValueError):
            tool.advisories(document, {}, lambda body: json.dumps({"results": [
                {"next_page_token": "x"}] * 5}).encode())

    def test_both_pinned_engines_are_required_exactly_once(self):
        # An APK with another native library and no engine must not yield an SBOM.
        for entries in ([("lib/arm64-v8a/libother.so", b"other")],
                        [("lib/arm64-v8a/libtorrent4j.so", ARM)],
                        [("lib/x86_64/libtorrent4j.so", X86), ("lib/arm64-v8a/libother.so", b"other")]):
            with self.subTest(entries=[n for n, _ in entries]), self.assertRaisesRegex(ValueError, "exactly"):
                tool.sbom(TREE, apk(self.dir / "e.apk", entries=entries), SHA, LOCK)

    def test_duplicate_engine_is_rejected_even_when_both_copies_match_the_pin(self):
        entries = [
            ("lib/arm64-v8a/libtorrent4j.so", ARM),
            ("lib/x86_64/libtorrent4j.so", X86),
            ("lib/x86_64/libtorrent4j.so", X86),
        ]
        with warnings.catch_warnings():
            warnings.filterwarnings("ignore", message="Duplicate name:")
            archive = apk(self.dir / "duplicate-engine.apk", entries=entries)
        with self.assertRaisesRegex(ValueError, "once each"):
            tool.sbom(TREE, archive, SHA, LOCK)

    def test_duplicate_native_name_cannot_share_one_inventory_identity(self):
        native = "lib/x86_64/libworker.so"
        entries = [("lib/arm64-v8a/libtorrent4j.so", ARM), ("lib/x86_64/libtorrent4j.so", X86),
                   (native, b"first"), (native, b"different")]
        with warnings.catch_warnings():
            warnings.filterwarnings("ignore", message="Duplicate name:")
            archive = apk(self.dir / "duplicate.apk", entries=entries)
        with self.assertRaisesRegex(ValueError, "duplicate native libraries"):
            tool.sbom(TREE, archive, SHA, LOCK)

    def test_an_empty_maven_scan_is_refused_without_querying_osv(self):
        document = tool.sbom(TREE, apk(self.dir / "f.apk"), SHA, LOCK)
        document["components"] = [c for c in document["components"] if not c.get("purl")]
        queried = []
        with self.assertRaisesRegex(ValueError, "no Maven components"):
            tool.advisories(document, {}, lambda body: queried.append(body) or b'{"results": []}')
        self.assertEqual(queried, [])

    def test_only_osvs_empty_object_is_a_clean_answer(self):
        document = tool.sbom(TREE, apk(self.dir / "g.apk"), SHA, LOCK)
        def replying(row):
            return lambda body: json.dumps({"results": [row] * len(json.loads(body)["queries"])}).encode()
        report, unreviewed = tool.advisories(document, {}, replying({}))
        self.assertEqual(unreviewed, [])
        for row in ({"error": "scan incomplete"}, {"vulns": [{"id": "X"}], "error": "partial"},
                    {"vulns": "none"}, {"vulns": [{}]}, {"vulns": [{"id": ""}]}, [], None, "ok"):
            with self.subTest(row=row), self.assertRaises(ValueError):
                tool.advisories(document, {}, replying(row))

    def test_triage_entries_need_package_disposition_and_reason(self):
        path = self.dir / "triage.json"
        path.write_text(json.dumps({"advisories": {"X": {"packages": ["p"], "disposition": "ignore", "reason": "r"}}}))
        with self.assertRaises(ValueError):
            tool.load_triage(path)
        self.assertEqual(tool.load_triage(tool.TRIAGE), {})


if __name__ == "__main__":
    unittest.main()
