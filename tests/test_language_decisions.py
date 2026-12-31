import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "tools"))
import build_language_catalog as catalog


class LanguageDecisionsTest(unittest.TestCase):
    """The catalog tool refuses a program that chooses by a text a language pack may change."""

    def found(self, source, **more):
        return catalog.decisions({"A": source, **more})

    def test_refuses_choices_by_shown_text(self):
        for source in (
            'val a = outcome.reason == tr("common.offline", "Offline")',
            'val a = tr("common.offline", "Offline") != reason',
            'when (reason) { tr("common.offline", "Offline") -> retry() }',
            'val a = reason in setOf(tr("common.offline", "Offline"))',
        ):
            self.assertTrue(self.found(source), source)

    def test_refuses_choices_by_a_property_that_holds_shown_text(self):
        holder = 'object Notes {\n    val BUSY: String get() = tr("a.busy", "Busy")\n}\n'
        self.assertTrue(self.found("val a = result.note == Notes.BUSY", B=holder))

    def test_accepts_showing_text_and_typed_choices(self):
        for source in (
            'Text(tr("common.offline", "Offline"))',
            'val a = if (offline) tr("common.offline", "Offline") else null',
            'val a = failure == Failure.OFFLINE',
        ):
            self.assertEqual([], self.found(source), source)


if __name__ == "__main__":
    unittest.main()
