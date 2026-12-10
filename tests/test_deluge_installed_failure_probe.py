from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import MagicMock, patch

from tools.interop.deluge_installed_failure_probe import daemon_exit_state, daemon_socket_state


class DelugeFailureProbeTests(TestCase):
    def test_reports_only_the_primary_daemon_exit_receipt(self):
        with TemporaryDirectory() as directory:
            log = Path(directory) / "process.log"
            self.assertEqual(daemon_exit_state(log), "UNOBSERVED")
            log.write_bytes(
                b"secret from a runner error\n" * 300
                + b"CHUNKS_DELUGE_PROCESS: fixture=de2 exit_status=1\n"
                + b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139\n"
            )
            self.assertEqual(daemon_exit_state(log), "139")
            with log.open("ab") as stream:
                stream.write(b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=0\n")
            self.assertEqual(daemon_exit_state(log), "AMBIGUOUS")

    def test_rejects_invalid_exit_status_and_trailing_content(self):
        with TemporaryDirectory() as directory:
            log = Path(directory) / "process.log"
            log.write_bytes(
                b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139 secret\n"
                b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=256\n"
            )
            self.assertEqual(daemon_exit_state(log), "UNOBSERVED")

    def test_reports_only_the_loopback_socket_state(self):
        with patch("tools.interop.deluge_installed_failure_probe.socket.create_connection") as connect:
            connect.return_value = MagicMock()
            self.assertEqual(daemon_socket_state(), "CONNECTED")
            connect.assert_called_once_with(("127.0.0.1", 58946), timeout=2)
            connect.side_effect = ConnectionRefusedError("private path")
            self.assertEqual(daemon_socket_state(), "REFUSED")
            connect.side_effect = TimeoutError("private path")
            self.assertEqual(daemon_socket_state(), "UNAVAILABLE")
