import unittest
from tools.ci_perfetto_calibration import FIELDS, summarize

def row(*values):
    return ",".join(FIELDS) + "\n" + ",".join(map(str, values)) + "\n"

class TestCalibration(unittest.TestCase):
    def test_positive(self):
        self.assertTrue(summarize(row(200, 2000000000, 80, 10, 5, 4, 0))["usable"])

    def test_loss_and_missing_coverage(self):
        for values in [(200, 2000000000, 80, 10, 5, 4, 1),
                       (0, 0, 0, 0, 0, 0, 0),
                       (200, 2000000000, 0, 10, 5, 4, 0),
                       (200, 10, 80, 10, 5, 4, 0)]:
            self.assertFalse(summarize(row(*values))["usable"])

    def test_optional_categories_do_not_prove_absence(self):
        result = summarize(row(200, 2000000000, 80, 0, 0, 0, 0))
        self.assertTrue(result["usable"])
        self.assertEqual(result["binder_slices"], 0)

    def test_invalid_receipts(self):
        good = row(200, 2000000000, 80, 10, 5, 4, 0)
        for data in ["", good + good, good.replace("80,", "missing,"),
                     good.replace("80,", "-1,"), good.rstrip() + ",9\n",
                     good.replace("sched_rows", "other")]:
            with self.assertRaises(ValueError):
                summarize(data)
