"""Disposable BEP 3 receiver for CertificateTorrent's loopback-only SSL seeder."""
import hashlib
from pathlib import Path
import socket
import ssl
import struct
import sys


def read_exact(peer, size):
    data = bytearray()
    while len(data) < size:
        chunk = peer.recv(size - len(data))
        if not chunk:
            raise EOFError("Seeder closed early")
        data.extend(chunk)
    return bytes(data)


def receive(peer, info_hash):
    protocol = b"\x13BitTorrent protocol"
    peer.sendall(protocol + bytes(8) + info_hash + b"-CF0001-SSL-loopback")
    header = read_exact(peer, 68)
    if header[:20] != protocol or header[28:48] != info_hash:
        raise ValueError("Wrong handshake or torrent")
    peer.sendall(struct.pack("!IB", 1, 2))  # interested
    pieces = {}
    requested = False
    for _ in range(32):
        size, = struct.unpack("!I", read_exact(peer, 4))
        if not 1 <= size <= 16384 + 9:
            raise ValueError("Unexpected peer message length")
        message = read_exact(peer, size)
        if message == b"\x01" and not requested:  # unchoke
            for index, count in enumerate((16384, 616)):
                peer.sendall(struct.pack("!IBIII", 13, 6, index, 0, count))
            requested = True
        elif message[0] == 7:
            index, offset = struct.unpack("!II", message[1:9])
            if not requested or index not in (0, 1) or index in pieces or offset:
                raise ValueError("Unrequested piece")
            pieces[index] = message[9:]
            if len(pieces) == 2:
                return pieces[0], pieces[1]
    raise ValueError("Missing pieces")


def main(port):
    info = Path("fixture.info").read_bytes()
    info_hash = hashlib.sha1(info).digest()
    issuer = Path("ca.crt").read_bytes()
    if b"8:ssl-cert" + str(len(issuer)).encode() + b":" + issuer not in info:
        raise ValueError("Wrong certificate in torrent")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations("ca.crt")
    context.load_cert_chain("recipient.crt", "recipient.key")
    # SSL torrents route by info hash in SNI. Authenticate the exact test leaf
    # separately before sending any BitTorrent message.
    context.check_hostname = False
    expected = ssl.PEM_cert_to_DER_cert(Path("source.crt").read_text())
    with socket.create_connection(("127.0.0.1", port), timeout=8) as connection:
        with context.wrap_socket(connection, server_hostname=info_hash.hex()) as peer:
            if peer.getpeercert(binary_form=True) != expected:
                raise ValueError("Wrong seeder certificate")
            pieces = receive(peer, info_hash)
    hashes = b"".join(hashlib.sha1(piece).digest() for piece in pieces)
    if (b"6:pieces40:" + hashes not in info or
            pieces != (b"5" * 16384, b"5" * 616)):
        raise ValueError("Wrong piece data")
    print("Independent TLS peer verified seeder leaf, v1 identity and 17000 bytes")


if __name__ == "__main__":
    main(int(sys.argv[1]))
