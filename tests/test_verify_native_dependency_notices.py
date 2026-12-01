from pathlib import Path
import hashlib
import sys
import tempfile
import unittest
import warnings
from unittest.mock import patch
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from verify_native_dependency_notices import NOTICES, RAR_NOTICE, RAR_WORKERS, verify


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

    def test_optional_worker_requires_both_abis_and_exact_license(self):
        notice = b"archive notice fixture"
        notice_sha = hashlib.sha256(notice).hexdigest()
        workers = dict.fromkeys(sorted(RAR_WORKERS), b"non-empty worker fixture")
        full = {RAR_NOTICE: notice, **workers}
        with tempfile.TemporaryDirectory() as folder, patch(
            "verify_native_dependency_notices.RAR_NOTICE_SHA256", notice_sha
        ):
            apk = Path(folder) / "fixture.apk"
            cases = (
                ({}, False, False), ({}, True, None), (full, True, True),
                ({RAR_NOTICE: notice}, False, None), (workers, False, None),
                ({RAR_NOTICE: notice, next(iter(workers)): b"one ABI"}, False, None),
                ({**full, RAR_NOTICE: b"wrong notice"}, False, None),
                ({**full, next(iter(workers)): b""}, False, None),
                ({"libchunks_rar_worker.so": b"misplaced"}, False, None),
                ({**full, "lib/armeabi-v7a/libchunks_rar_worker.so": b"unexpected ABI"}, False, None),
                ({**full, "lib/arm64-v8a/libchunks_unrar_fd_probe.so": b"test-only"}, True, None),
            )
            for index, (extras, require, expected) in enumerate(cases):
                with self.subTest(case=index):
                    with ZipFile(apk, "w") as archive:
                        for name in NOTICES:
                            asset = "assets/licenses/" + name
                            archive.writestr(asset, (ROOT / "app/src/main" / asset).read_bytes())
                        for path, content in extras.items():
                            archive.writestr(path, content)
                    if expected is None:
                        with self.assertRaises(ValueError):
                            verify(apk, require_rar_worker=require)
                    else:
                        self.assertIs(verify(apk, require_rar_worker=require), expected)


if __name__ == "__main__":
    unittest.main()
