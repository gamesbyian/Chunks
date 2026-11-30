from pathlib import Path
import sys
import tempfile
import unittest
import warnings
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from verify_native_dependency_notices import NOTICES, verify


class NativeDependencyNoticesTest(unittest.TestCase):
    def test_exact_notices_and_refusal_controls(self):
        with tempfile.TemporaryDirectory() as folder:
            apk = Path(folder) / "fixture.apk"
            for fault in (None, "missing", "changed", "duplicate"):
                with self.subTest(fault=fault):
                    with ZipFile(apk, "w") as archive:
                        for index, name in enumerate(NOTICES):
                            asset = "assets/licenses/" + name
                            content = (ROOT / "app/src/main" / asset).read_bytes()
                            if index == 0 and fault == "missing":
                                continue
                            if index == 0 and fault == "changed":
                                content = content[:-1] + bytes([content[-1] ^ 1])
                            archive.writestr(asset, content)
                            if index == 0 and fault == "duplicate":
                                with warnings.catch_warnings():
                                    warnings.simplefilter("ignore", UserWarning)
                                    archive.writestr(asset, content)
                    if fault is None:
                        verify(apk)
                    else:
                        with self.assertRaises(ValueError):
                            verify(apk)


if __name__ == "__main__":
    unittest.main()
