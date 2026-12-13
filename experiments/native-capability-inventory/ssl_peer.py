"""Disposable BEP 3 peer for CertificateTorrent's loopback-only SSL seeder."""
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


def seed(info_hash, pieces):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.verify_mode = ssl.CERT_REQUIRED
    context.load_verify_locations("ca.crt")
    context.load_cert_chain("source.crt", "source.key")

    def select_torrent(connection, name, original):
        if name != info_hash.hex():
            return ssl.ALERT_DESCRIPTION_UNRECOGNIZED_NAME

    context.sni_callback = select_torrent
    expected = ssl.PEM_cert_to_DER_cert(Path("recipient.crt").read_text())
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        listener.settimeout(10)
        Path("ready.tmp").write_text(str(listener.getsockname()[1]))
        Path("ready.tmp").rename("ready.port")
        connection, _ = listener.accept()
        with connection:
            connection.settimeout(8)
            with context.wrap_socket(connection, server_side=True) as peer:
                if peer.getpeercert(binary_form=True) != expected:
                    raise ValueError("Wrong downloader certificate")
                protocol = b"\x13BitTorrent protocol"
                header = read_exact(peer, 68)
                if header[:20] != protocol or header[28:48] != info_hash:
                    raise ValueError("Wrong receiver handshake")
                peer.sendall(protocol + bytes(8) + info_hash + b"-CF0001-SSL-loopback")
                peer.sendall(struct.pack("!IBB", 2, 5, 0xc0))  # bitfield
                sent = set()
                interested = False
                for _ in range(32):
                    size, = struct.unpack("!I", read_exact(peer, 4))
                    if not 1 <= size <= 13:
                        raise ValueError("Unexpected receiver message length")
                    message = read_exact(peer, size)
                    if message == b"\x02":
                        interested = True
                        peer.sendall(struct.pack("!IB", 1, 1))  # unchoke
                    elif message[0] == 6:
                        index, offset, count = struct.unpack("!III", message[1:])
                        if (not interested or index not in (0, 1) or index in sent or
                                offset or count != len(pieces[index])):
                            raise ValueError("Unexpected block request")
                        peer.sendall(struct.pack("!IBII", 9 + count, 7, index, 0) + pieces[index])
                        sent.add(index)
                        if len(sent) == 2:
                            return
                raise ValueError("Missing block request")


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
    print("Independent TLS peer verified seeder leaf, v1 identity and 17000 bytes", flush=True)
    seed(info_hash, pieces)


if __name__ == "__main__":
    main(int(sys.argv[1]))
