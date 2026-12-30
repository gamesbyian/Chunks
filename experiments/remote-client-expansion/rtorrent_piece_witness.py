"""Proof of stopped rTorrent piece geometry, with an optional installed app journey."""

import base64
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
from threading import Thread
import time
import xmlrpc.client

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools" / "interop"))
from loopback_tracker import bencode

READS = frozenset("""system.client_version system.listMethods directory.default download_list
    network.local_address network.bind_address network.listen.port d.hash d.name d.size_bytes d.completed_bytes
    d.state d.directory d.down.rate d.up.rate d.ratio d.is_multi_file d.size_chunks d.size_files d.bitfield
    d.is_private d.is_active d.is_open d.is_hash_checked d.completed_chunks d.peers_connected d.down.total
    d.up.total d.complete d.timestamp.finished d.throttle_name d.tracker_size d.custom5 d.message d.hashing
    d.hashing_failed d.is_hash_checking d.is_meta d.peers_complete d.peers_not_connected
    d.left_bytes d.wanted_chunks d.chunk_size d.custom1""".split())


def read_only(method, params):
    if method in READS:
        return True
    if method == "system.multicall":
        return (len(params) == 1 and isinstance(params[0], list) and len(params[0]) <= 256 and
                all(isinstance(call, dict) and call.get("methodName") in READS for call in params[0]))
    if method == "d.multicall2":
        return 2 < len(params) <= 32 and all(
            isinstance(getter, str) and
            (getter == "d.custom=addtime" or getter.endswith("=") and getter[:-1] in READS)
            for getter in params[2:]
        )
    return False


def run_installed(exchange, infohash, command):
    password = secrets.token_hex(18)
    authorization = "Basic " + base64.b64encode(f"fixture:{password}".encode()).decode()

    class Relay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            if self.path != "/RPC2":
                self.send_error(404)
                return
            if not hmac.compare_digest(self.headers.get("Authorization", ""), authorization):
                self.send_response(401)
                self.send_header("WWW-Authenticate", 'Basic realm="Disposable rTorrent"')
                self.end_headers()
                return
            try:
                length = int(self.headers.get("Content-Length", 0))
                if not 0 < length <= 65_536:
                    self.send_error(400)
                    return
                self.connection.settimeout(5)
                body = self.rfile.read(length)
                params, method = xmlrpc.client.loads(body)
                if not read_only(method, params):
                    self.send_error(403)
                    return
                result = exchange(body)
            except (ValueError, OSError, xmlrpc.client.Error):
                self.send_error(400)
                return
            self.send_response(200)
            self.send_header("Content-Type", "text/xml")
            self.send_header("Content-Length", str(len(result)))
            self.end_headers()
            self.wfile.write(result)

    with ThreadingHTTPServer(("127.0.0.1", 0), Relay) as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            subprocess.run(command, check=True, timeout=360, env=os.environ | {
                "CHUNKS_RTORRENT_PIECE_PORT": str(server.server_port),
                "CHUNKS_RTORRENT_PIECE_PASSWORD": password,
                "CHUNKS_RTORRENT_PIECE_HASH": infohash.lower(),
            })
        finally:
            server.shutdown()
            worker.join()


with tempfile.TemporaryDirectory(prefix='chunks-rt-piece-') as scratch:
    root = Path(scratch)
    (root / 'payload').mkdir()
    (root / 'session').mkdir()
    rpc = root / 'rpc'
    config = root / 'rtorrent.rc'
    config.write_text(f'''directory.default.set = {root}/payload
session.path.set = {root}/session
network.scgi.open_local = {rpc}
network.port_range.set = 51515-51515
network.port_random.set = no
protocol.pex.set = no
dht.mode.set = disable
system.daemon.set = true
''')
    log = (root / 'daemon-log').open('w+')
    daemon = subprocess.Popen(['rtorrent', '-n', '-o', f'import={config}'], stdin=subprocess.DEVNULL,
                              stdout=log, stderr=subprocess.STDOUT)
    def exchange(body):
        header = ('CONTENT_LENGTH\0' + str(len(body)) + '\0SCGI\0' + '1\0REQUEST_METHOD\0POST\0').encode()
        raw = b''
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
            client.settimeout(6)
            client.connect(str(rpc))
            client.sendall(str(len(header)).encode() + b':' + header + b',' + body)
            while piece := client.recv(65536):
                raw += piece
                if len(raw) > 524_288:
                    raise ValueError("Unexpected fixture reply size")
        return raw[raw.index(b'<?xml'):]

    def call(method, *values):
        return xmlrpc.client.loads(exchange(xmlrpc.client.dumps(values, methodname=method).encode()))[0][0]

    try:
        for _ in range(50):
            if rpc.exists():
                break
            if daemon.poll() is not None:
                log.seek(0)
                raise AssertionError(log.read())
            time.sleep(.1)
        version = call('system.client_version')
        assert version == '0.9.8', version
        command = sys.argv[1:]
        cases = [(3, {1})] if command else [(1, set()), (3, {1}), (7, {2, 4}), (8, {3, 5}), (9, {2})]
        for piece_count, missing in cases:
            piece_length = 16384
            source = b''.join(bytes((index + 1,)) * (piece_length if index != piece_count - 1 else 2000)
                              for index in range(piece_count))
            name = f'witness-{piece_count}.bin'
            info = {'length': len(source), 'name': name, 'piece length': piece_length, 'private': 1,
                    'pieces': b''.join(hashlib.sha1(source[start:start + piece_length]).digest()
                                       for start in range(0, len(source), piece_length))}
            hash_value = hashlib.sha1(bencode(info)).hexdigest().upper()
            torrent = root / (name + '.torrent')
            torrent.write_bytes(bencode({'announce': 'http://127.0.0.1:1/announce', 'info': info}))
            actual = bytearray(source)
            for index in missing:
                actual[index * piece_length] ^= 255
            payload = root / 'payload' / name
            payload.write_bytes(actual)
            call('load.normal', '', str(torrent))
            call('d.open', hash_value)
            call('d.check_hash', hash_value)
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                if call('d.is_hash_checked', hash_value) == 1 and call('d.hashing', hash_value) == 0:
                    break
                time.sleep(.1)
            expected_hex = sum(1 << (7 - index % 8 + 8 * (((piece_count + 7) // 8) - 1 - index // 8))
                               for index in range(piece_count) if index not in missing)
            expected = expected_hex.to_bytes((piece_count + 7) // 8, 'big').hex()
            reported = call('d.bitfield', hash_value)
            getters = ['d.hash', 'd.state', 'd.is_active', 'd.is_open', 'd.is_hash_checked', 'd.hashing', 'd.is_meta',
                       'd.directory', 'd.size_chunks', 'd.completed_chunks', 'd.bitfield']
            reviewed = call('system.multicall', [{'methodName': getter, 'params': [hash_value]} for getter in getters])
            assert reviewed == [[hash_value], [0], [0], [1], [1], [0], [0], [str(root / 'payload')], [piece_count],
                                [piece_count - len(missing)], [reported]], reviewed
            assert reported.lower() == expected, (piece_count, reported, expected)
            assert call('d.hash', hash_value) == hash_value
            assert call('d.size_chunks', hash_value) == piece_count
            assert call('d.completed_chunks', hash_value) == piece_count - len(missing)
            assert call('d.is_active', hash_value) == 0 and call('d.state', hash_value) == 0
            assert call('d.is_hash_checked', hash_value) == 1
            if command:
                run_installed(exchange, hash_value, command)
                assert reviewed == call('system.multicall',
                    [{'methodName': getter, 'params': [hash_value]} for getter in getters])
                assert call('download_list', '', 'main') == [hash_value]
            assert payload.read_bytes() == actual
            print(f'CHUNKS_RTORRENT_PIECES version={version} pieces={piece_count} checked={piece_count-len(missing)} bitfield={reported} stopped=true source_intact=true', flush=True)
    finally:
        daemon.terminate()
        try:
            daemon.wait(8)
        except subprocess.TimeoutExpired:
            daemon.kill()
