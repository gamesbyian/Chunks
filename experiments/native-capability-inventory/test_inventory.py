import unittest
from inventory import compare, verify


class BindingComparison(unittest.TestCase):
    def test_exports_have_to_be_exact_even_at_same_count(self):
        expected = ["Java_a", "Java_b"]
        compare(list(reversed(expected)), expected, "test")
        for bad in [[], expected[:1], expected + ["Java_c"], ["Java_c", "Java_b"], ["Java_a"] * 2]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                compare(bad, expected, "test")

    def test_empty_surface_never_proves_coverage(self):
        with self.assertRaises(ValueError):
            compare([], [], "test")

    def test_unpinned_bytes_refused(self):
        with self.assertRaises(ValueError):
            verify(b"untrusted", "0" * 64, "test")
