from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZIP_DEFLATED, ZipFile


SCRIPT = Path(__file__).resolve().parents[1] / "experiments/libtorrent-resume-map/repack_debug_overlay.py"


class MappedResumeRepackTest(unittest.TestCase):
    def test_replaces_only_the_two_JNI_members_and_preserves_original_offsets_for_readback(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            overlay = root / "overlay"
            stock = root / "stock.apk"
            output = root / "unsigned.apk"
            unchanged = {"classes.dex": b"dex bytes", "AndroidManifest.xml": b"manifest bytes"}
            libraries = [f"lib/{abi}/libtorrent4j.so" for abi in ("x86_64", "arm64-v8a")]
            with ZipFile(stock, "w", compression=ZIP_DEFLATED) as archive:
                archive.writestr("classes.dex", unchanged["classes.dex"])
                for member in libraries:
                    archive.writestr(member, b"stock")
                    target = overlay / member
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(bytes(range(251)) * 4190)
                archive.writestr("META-INF/DEBUG.SF", b"old signature")
                archive.writestr("AndroidManifest.xml", unchanged["AndroidManifest.xml"])

            subprocess.run([sys.executable, str(SCRIPT), str(stock), str(overlay), str(output)], check=True)
            with ZipFile(output) as archive:
                self.assertEqual(set(archive.namelist()), set(unchanged) | set(libraries))
                for name, original in unchanged.items():
                    self.assertEqual(archive.read(name), original)
                for name in libraries:
                    self.assertEqual(archive.read(name), (overlay / name).read_bytes())
