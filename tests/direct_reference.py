"""The Wi-Fi link between MT5 PC Alarm for Windows and the phone app, written out plainly.

The phone listens; the PC finds it and connects out, so the PC needs no firewall change:

1. Search (UDP, port 47823): the PC broadcasts  "MT5PCA?1" + nonce(16) + proof("probe", nonce).
   The phone answers the sender with             "MT5PCA!1" + nonce(16) + port(2, big-endian)
                                                  + proof("reply", nonce, port).
2. Handshake (TCP, that port): phone sends Np(16); PC sends Nc(16) + proof("pc", Np, Nc);
   phone sends proof("phone", Nc, Np). Unproven connections are dropped after 3 s.
3. Frames: 4-byte big-endian length + an "m1." sealed message (the same sealing as Firebase messages).
   The PC sends the same JSON it sends through Firebase (with a "mid", so the phone acts on it once),
   plus {"type":"ping"} every 20 s; the phone answers {"type":"pong"}. 50 s of silence = dead.
   The phone says {"type":"hello","app":version,"push":its Firebase address} once linked, and
   {"type":"ack","mid":mid} for each message it got; the PC sends a message through Firebase only if
   that ack doesn't come within 2 s.

proof(label, parts...) = HMAC-SHA256(authKey, label + parts); authKey = HMAC-SHA256(secret, "mt5pcalarm-auth").

The emulator test plays the PC with this; the Windows test plays the phone.
"""
import base64
import hashlib
import hmac
import os
import socket
import struct
import subprocess

PORT = 47823
PROBE = b"MT5PCA?1"
REPLY = b"MT5PCA!1"


class Keys:
    def __init__(self, secret: bytes):
        self.enc = hmac.new(secret, b"mt5pcalarm-enc", hashlib.sha256).digest()
        self.mac = hmac.new(secret, b"mt5pcalarm-mac", hashlib.sha256).digest()
        self.auth = hmac.new(secret, b"mt5pcalarm-auth", hashlib.sha256).digest()

    def proof(self, label: bytes, *parts: bytes) -> bytes:
        return hmac.new(self.auth, label + b"".join(parts), hashlib.sha256).digest()

    def seal(self, text: str) -> str:
        iv = os.urandom(16)
        ct = subprocess.run(
            ["openssl", "enc", "-aes-256-cbc", "-K", self.enc.hex(), "-iv", iv.hex()],
            input=text.encode(), capture_output=True, check=True,
        ).stdout
        body = iv + ct
        return "m1." + base64.b64encode(body + hmac.new(self.mac, body, hashlib.sha256).digest()).decode()

    def open(self, sealed: str):
        if not sealed.startswith("m1."):
            return None
        raw = base64.b64decode(sealed[3:])
        body, tag = raw[:-32], raw[-32:]
        if not hmac.compare_digest(hmac.new(self.mac, body, hashlib.sha256).digest(), tag):
            return None
        return subprocess.run(
            ["openssl", "enc", "-d", "-aes-256-cbc", "-K", self.enc.hex(), "-iv", body[:16].hex()],
            input=body[16:], capture_output=True, check=True,
        ).stdout.decode()


def probe(keys: Keys):
    nonce = os.urandom(16)
    return nonce, PROBE + nonce + keys.proof(b"probe", nonce)


def parse_reply(keys: Keys, data: bytes, nonce: bytes):
    """The phone's TCP port, or None if the answer isn't genuine."""
    if len(data) != 58 or not data.startswith(REPLY) or data[8:24] != nonce:
        return None
    port = data[24:26]
    if not hmac.compare_digest(data[26:], keys.proof(b"reply", nonce, port)):
        return None
    return struct.unpack(">H", port)[0]


def answer_probe(keys: Keys, data: bytes, port: int):
    """The phone's side of the search: the answer to send back, or None."""
    if len(data) != 56 or not data.startswith(PROBE):
        return None
    nonce = data[8:24]
    if not hmac.compare_digest(data[24:], keys.proof(b"probe", nonce)):
        return None
    p = struct.pack(">H", port)
    return REPLY + nonce + p + keys.proof(b"reply", nonce, p)


def read_exact(sock: socket.socket, n: int) -> bytes:
    data = b""
    while len(data) < n:
        chunk = sock.recv(n - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def send_frame(sock: socket.socket, sealed: str):
    data = sealed.encode()
    sock.sendall(struct.pack(">I", len(data)) + data)


def read_frame(sock: socket.socket) -> str:
    (n,) = struct.unpack(">I", read_exact(sock, 4))
    if n > 65536:
        raise ValueError("frame too big")
    return read_exact(sock, n).decode()


def pc_connect(keys: Keys, host: str, port: int = PORT, timeout: float = 5.0, honest: bool = True) -> socket.socket:
    """Connects and proves itself as the PC. With honest=False it sends a wrong proof (to test refusal)."""
    sock = socket.create_connection((host, port), timeout=timeout)
    np_ = read_exact(sock, 16)
    nc = os.urandom(16)
    proof = keys.proof(b"pc", np_, nc) if honest else os.urandom(32)
    sock.sendall(nc + proof)
    answer = read_exact(sock, 32)
    if not hmac.compare_digest(answer, keys.proof(b"phone", nc, np_)):
        sock.close()
        raise ConnectionError("the phone's proof is wrong")
    return sock


def phone_accept(keys: Keys, sock: socket.socket) -> bool:
    """The phone's side of the handshake on an accepted socket."""
    sock.settimeout(3)
    np_ = os.urandom(16)
    sock.sendall(np_)
    got = read_exact(sock, 48)
    nc, proof = got[:16], got[16:]
    if not hmac.compare_digest(proof, keys.proof(b"pc", np_, nc)):
        return False
    sock.sendall(keys.proof(b"phone", nc, np_))
    sock.settimeout(None)
    return True
