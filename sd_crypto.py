"""
Secure Drop v2 Cryptography & Transcript-Bound Hybrid Post-Quantum AKE.

Design grounded in NIST FIPS 203 (ML-KEM-768) + RFC 7748 (X25519) + RFC 5869 (HKDF-SHA256)
with transcript-bound downgrade-resilient hybrid combiner (arXiv:2609.21273v1),
per-file derived AES-256-GCM keys, deterministic counter nonces (zero nonce collision risk),
and single-pass chunk-tree SHA-256 commitment (zero redundant 2x disk reads).
"""
from __future__ import annotations

import hashlib
import hmac
import secrets
import struct
import threading
import time
from dataclasses import dataclass, field

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import mlkem768

PROTOCOL_TAG = b"SD-V2-HYBRID-MLKEM768-X25519"
TREE_TAG = b"SD-TREE-V2|"
DIR_C2S = 0x01
DIR_S2C = 0x02
PURPOSE_CTRL = 0x01
PURPOSE_META = 0x02
PURPOSE_CHUNK = 0x03


def hkdf_extract(salt: bytes, ikm: bytes) -> bytes:
    return hmac.new(salt, ikm, hashlib.sha256).digest()


def hkdf_expand(prk: bytes, info: bytes, length: int = 32) -> bytes:
    """Explicit RFC 5869 HKDF-Expand so Python and Kotlin implementations match byte-for-byte."""
    out = bytearray()
    t = b""
    counter = 1
    while len(out) < length:
        t = hmac.new(prk, t + info + bytes((counter,)), hashlib.sha256).digest()
        out.extend(t)
        counter += 1
    return bytes(out[:length])


_rfc5869_expand = hkdf_expand


def derive_auth_key(psk: bytes, fp_hex: str) -> bytes:
    prk = hkdf_extract(b"sd-v2-auth-salt|" + fp_hex.lower().encode("ascii"), psk)
    return _rfc5869_expand(prk, b"sd-v2-auth-aead", 32)


def build_transcript_hash(
    fp_hex: str,
    client_nonce: bytes,
    server_nonce: bytes,
    session_id: bytes,
    client_x25519_pk: bytes,
    server_x25519_pk: bytes,
    server_mlkem_ek: bytes,
    mlkem_ct: bytes,
) -> bytes:
    h = hashlib.sha256()
    for part in (
        PROTOCOL_TAG,
        fp_hex.lower().encode("ascii"),
        client_nonce,
        server_nonce,
        session_id,
        client_x25519_pk,
        server_x25519_pk,
        server_mlkem_ek,
        mlkem_ct,
    ):
        h.update(struct.pack(">I", len(part)))
        h.update(part)
    return h.digest()


def combine_hybrid_secret(
    th: bytes,
    ss_pq: bytes,
    ss_cl: bytes,
    psk: bytes,
    mlkem_ct: bytes,
    server_mlkem_ek: bytes,
) -> bytes:
    """
    Transcript-bound hybrid combiner:
    master_secret = HKDF-Extract(salt=th, IKM=ss_pq || ss_cl || psk || H(mlkem_ct || ek))
    Secure if EITHER ML-KEM-768 OR X25519 OR PSK remains unbroken, and bound to full handshake transcript.
    """
    kem_ctx = hashlib.sha256(mlkem_ct + server_mlkem_ek).digest()
    ikm = ss_pq + ss_cl + psk + kem_ctx
    return hkdf_extract(th, ikm)


def make_nonce(direction: int, purpose: int, seq: int) -> bytes:
    """Deterministic 96-bit nonce: direction(1) || purpose(1) || 0x0000(2) || seq_be64(8)."""
    return struct.pack(">BBHQ", direction, purpose, 0, seq)


def tree_root(size: int, chunk_hashes: list[bytes]) -> str:
    """Single-pass parallel-friendly chunk-tree SHA-256 commitment."""
    h = hashlib.sha256()
    h.update(TREE_TAG)
    h.update(struct.pack(">QI", size, len(chunk_hashes)))
    for ch in chunk_hashes:
        h.update(ch)
    return h.hexdigest()


def tree_hash_file(path: str, chunk_size: int) -> str:
    """Compute the same chunk-tree commitment for a file on disk (used for outbox/duplicate check)."""
    hashes_list: list[bytes] = []
    size = 0
    with open(path, "rb") as f:
        while True:
            buf = f.read(chunk_size)
            if not buf:
                break
            size += len(buf)
            hashes_list.append(hashlib.sha256(buf).digest())
    if not hashes_list:
        hashes_list.append(hashlib.sha256(b"").digest())
    return tree_root(size, hashes_list)


class ReplayWindow:
    """Thread-safe 256-packet sliding anti-replay window for parallel out-of-order streams."""

    def __init__(self, width: int = 256):
        self._lock = threading.Lock()
        self._width = width
        self._mask = (1 << width) - 1
        self._max_seq = 0
        self._bitmap = 0

    def check_and_mark(self, seq: int) -> bool:
        if seq <= 0:
            return False
        with self._lock:
            if seq > self._max_seq:
                shift = seq - self._max_seq
                if shift >= self._width:
                    self._bitmap = 1
                else:
                    self._bitmap = ((self._bitmap << shift) | 1) & self._mask
                self._max_seq = seq
                return True
            diff = self._max_seq - seq
            if diff >= self._width:
                return False
            bit = 1 << diff
            if self._bitmap & bit:
                return False
            self._bitmap |= bit
            return True


def parse_nonce_seq(nonce: bytes) -> int:
    return struct.unpack(">Q", nonce[4:12])[0]


@dataclass
class PendingHandshake:
    session_id: bytes
    client_nonce: bytes
    server_nonce: bytes
    client_x25519_pk: bytes
    server_x25519_sk: x25519.X25519PrivateKey
    server_x25519_pk: bytes
    server_mlkem_ek: bytes
    server_mlkem_dk: bytes
    created_at: float = field(default_factory=time.time)


class HybridSession:
    """Authenticated Post-Quantum Forward-Secret session established via /k1 -> /k2."""

    def __init__(self, session_id: bytes, master_secret: bytes, th: bytes):
        self.session_id = session_id
        self.session_hex = session_id.hex()
        self.th = th
        self.created_at = time.time()
        self.last_used = self.created_at

        self.k_c2s_ctrl = _rfc5869_expand(master_secret, b"sd-v2-c2s-ctrl", 32)
        self.k_s2c_ctrl = _rfc5869_expand(master_secret, b"sd-v2-s2c-ctrl", 32)
        self.k_upload_root = _rfc5869_expand(master_secret, b"sd-v2-upload-root", 32)
        self.k_download_root = _rfc5869_expand(master_secret, b"sd-v2-download-root", 32)
        self.k_confirm = _rfc5869_expand(master_secret, b"sd-v2-confirm", 32)

        self.aead_c2s_ctrl = AESGCM(self.k_c2s_ctrl)
        self.aead_s2c_ctrl = AESGCM(self.k_s2c_ctrl)
        self._s2c_seq = 0
        self._c2s_seq = 0
        self._seq_lock = threading.Lock()
        self._c2s_replay = ReplayWindow(256)
        self._s2c_replay = ReplayWindow(256)
        self._up_file_aeads: dict[str, AESGCM] = {}
        self._dn_file_aeads: dict[str, AESGCM] = {}
        self._key_lock = threading.Lock()

    def client_confirm_mac(self) -> bytes:
        return hmac.new(self.k_confirm, b"client-confirm|" + self.th, hashlib.sha256).digest()

    def server_confirm_mac(self) -> bytes:
        return hmac.new(self.k_confirm, b"server-confirm|" + self.th, hashlib.sha256).digest()

    def next_s2c_seq(self) -> int:
        with self._seq_lock:
            self._s2c_seq += 1
            return self._s2c_seq

    def next_c2s_seq(self) -> int:
        with self._seq_lock:
            self._c2s_seq += 1
            return self._c2s_seq

    def upload_aead(self, fid: str) -> AESGCM:
        with self._key_lock:
            a = self._up_file_aeads.get(fid)
            if a is None:
                k = _rfc5869_expand(self.k_upload_root, b"file-up|" + fid.encode("ascii"), 32)
                a = AESGCM(k)
                self._up_file_aeads[fid] = a
            return a

    def download_aead(self, fid: str) -> AESGCM:
        with self._key_lock:
            a = self._dn_file_aeads.get(fid)
            if a is None:
                k = _rfc5869_expand(self.k_download_root, b"file-dn|" + fid.encode("ascii"), 32)
                a = AESGCM(k)
                self._dn_file_aeads[fid] = a
            return a

    def seal_s2c_ctrl(self, plain: bytes, aad: bytes) -> bytes:
        seq = self.next_s2c_seq()
        nonce = make_nonce(DIR_S2C, PURPOSE_CTRL, seq)
        return nonce + self.aead_s2c_ctrl.encrypt(nonce, plain, aad)

    def open_c2s_ctrl(self, blob: bytes, aad: bytes) -> bytes:
        if len(blob) < 28:
            raise ValueError("Truncated ciphertext")
        nonce = blob[:12]
        if nonce[0] != DIR_C2S or nonce[1] != PURPOSE_CTRL:
            raise ValueError("Invalid control nonce header")
        plain = self.aead_c2s_ctrl.decrypt(nonce, blob[12:], aad)
        if not self._c2s_replay.check_and_mark(parse_nonce_seq(nonce)):
            raise ValueError("Replayed control nonce")
        self.last_used = time.time()
        return plain

    def open_upload_meta(self, blob: bytes, aad: bytes) -> bytes:
        if len(blob) < 28:
            raise ValueError("Truncated metadata ciphertext")
        nonce = blob[:12]
        if nonce[0] != DIR_C2S or nonce[1] != PURPOSE_META:
            raise ValueError("Invalid metadata nonce header")
        plain = self.aead_c2s_ctrl.decrypt(nonce, blob[12:], aad)
        if not self._c2s_replay.check_and_mark(parse_nonce_seq(nonce)):
            raise ValueError("Replayed metadata nonce")
        self.last_used = time.time()
        return plain

    def seal_c2s_ctrl(self, plain: bytes, aad: bytes) -> bytes:
        seq = self.next_c2s_seq()
        nonce = make_nonce(DIR_C2S, PURPOSE_CTRL, seq)
        return nonce + self.aead_c2s_ctrl.encrypt(nonce, plain, aad)

    def open_s2c_ctrl(self, blob: bytes, aad: bytes) -> bytes:
        if len(blob) < 28:
            raise ValueError("Truncated ciphertext")
        nonce = blob[:12]
        if nonce[0] != DIR_S2C or nonce[1] != PURPOSE_CTRL:
            raise ValueError("Invalid server control nonce header")
        plain = self.aead_s2c_ctrl.decrypt(nonce, blob[12:], aad)
        if not self._s2c_replay.check_and_mark(parse_nonce_seq(nonce)):
            raise ValueError("Replayed server control nonce")
        return plain

    def seal_download_chunk(self, fid: str, plain: bytes, aad: bytes) -> bytes:
        seq = self.next_s2c_seq()
        nonce = make_nonce(DIR_S2C, PURPOSE_CHUNK, seq)
        return nonce + self.download_aead(fid).encrypt(nonce, plain, aad)

    def open_upload_chunk(self, fid: str, blob: bytes, aad: bytes) -> bytes:
        if len(blob) < 28:
            raise ValueError("Truncated chunk ciphertext")
        nonce = blob[:12]
        if nonce[0] != DIR_C2S or nonce[1] != PURPOSE_CHUNK:
            raise ValueError("Invalid chunk nonce header")
        plain = self.upload_aead(fid).decrypt(nonce, blob[12:], aad)
        if not self._c2s_replay.check_and_mark(parse_nonce_seq(nonce)):
            raise ValueError("Replayed chunk nonce")
        self.last_used = time.time()
        return plain


class SessionManager:
    """
    Thread-safe server-side handshake & forward-secret session store.
    Enforces strict Single-Device Pairing (One-Time QR): once the first device
    completes /k2, the QR PSK is burned from RAM and no second device can pair
    until the user explicitly generates a new QR.
    """

    def __init__(self, psk: bytes, fp_hex: str, on_paired=None):
        self._lock = threading.Lock()
        self.psk = psk
        self.fp_hex = fp_hex.lower()
        self.auth_aead: AESGCM | None = AESGCM(derive_auth_key(psk, self.fp_hex))
        self.paired = False
        self.paired_ip = ""
        self.paired_at = 0.0
        self._on_paired = on_paired
        self._pending: dict[bytes, PendingHandshake] = {}
        self._active_session: HybridSession | None = None

    def rotate(self, psk: bytes, fp_hex: str) -> None:
        with self._lock:
            self.psk = psk
            self.fp_hex = fp_hex.lower()
            self.auth_aead = AESGCM(derive_auth_key(psk, self.fp_hex))
            self.paired = False
            self.paired_ip = ""
            self.paired_at = 0.0
            self._pending.clear()
            self._active_session = None

    def update_fp(self, fp_hex: str) -> None:
        with self._lock:
            self.fp_hex = fp_hex.lower()
            if self.psk and not self.paired:
                self.auth_aead = AESGCM(derive_auth_key(self.psk, self.fp_hex))

    def status(self) -> tuple[bool, str]:
        with self._lock:
            return self.paired, self.paired_ip

    def _prune_locked(self) -> None:
        now = time.time()
        for sid in [k for k, v in self._pending.items() if now - v.created_at > 60]:
            del self._pending[sid]
        if len(self._pending) > 64:
            oldest = sorted(self._pending.items(), key=lambda kv: kv[1].created_at)[:32]
            for sid, _ in oldest:
                del self._pending[sid]

    def handle_k1(self, sealed_body: bytes) -> bytes:
        """
        Client sends: nonce(12) || AEAD_auth(client_nonce(32) || client_x25519_pk(32), aad=b"SD-K1|" + fp)
        Server replies: nonce(12) || AEAD_auth(session_id(16) || server_nonce(32) || server_x25519_pk(32) || mlkem_ek(1184), aad=b"SD-K1-RESP|" + fp + client_nonce)
        """
        with self._lock:
            if self.paired or self.auth_aead is None:
                raise PermissionError("QR уже использован - другое устройство подключиться не может")
            auth = self.auth_aead
            fp = self.fp_hex
        if len(sealed_body) != 12 + 64 + 16:
            raise ValueError("Invalid /k1 size")
        plain = auth.decrypt(sealed_body[:12], sealed_body[12:], b"SD-K1|" + fp.encode("ascii"))
        client_nonce = plain[:32]
        client_x25519_pk = plain[32:64]
        x25519.X25519PublicKey.from_public_bytes(client_x25519_pk)

        srv_x_sk = x25519.X25519PrivateKey.generate()
        srv_x_pk = srv_x_sk.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw
        )
        ek, dk = mlkem768.keygen()
        session_id = secrets.token_bytes(16)
        server_nonce = secrets.token_bytes(32)

        pending = PendingHandshake(
            session_id=session_id,
            client_nonce=client_nonce,
            server_nonce=server_nonce,
            client_x25519_pk=client_x25519_pk,
            server_x25519_sk=srv_x_sk,
            server_x25519_pk=srv_x_pk,
            server_mlkem_ek=ek,
            server_mlkem_dk=dk,
        )
        with self._lock:
            if self.paired:
                raise PermissionError("QR уже использован")
            self._prune_locked()
            self._pending[session_id] = pending

        resp_plain = session_id + server_nonce + srv_x_pk + ek
        iv = secrets.token_bytes(12)
        aad = b"SD-K1-RESP|" + fp.encode("ascii") + client_nonce
        return iv + auth.encrypt(iv, resp_plain, aad)

    def handle_k2(self, sealed_body: bytes, client_ip: str = "") -> bytes:
        """
        Client sends: nonce(12) || AEAD_auth(session_id(16) || mlkem_ct(1088) || client_confirm(32), aad=b"SD-K2|" + fp)
        Server verifies client_confirm, burns QR PSK & ephemeral private keys immediately,
        locks the server strictly to this one session, and returns server_confirm.
        """
        with self._lock:
            if self.paired or self.auth_aead is None:
                raise PermissionError("QR уже использован - другое устройство подключиться не может")
            auth = self.auth_aead
            fp = self.fp_hex
            psk = self.psk
        expected = 12 + 16 + mlkem768.CT_BYTES + 32 + 16
        if len(sealed_body) != expected:
            raise ValueError("Invalid /k2 size")
        plain = auth.decrypt(sealed_body[:12], sealed_body[12:], b"SD-K2|" + fp.encode("ascii"))
        session_id = plain[:16]
        mlkem_ct = plain[16 : 16 + mlkem768.CT_BYTES]
        client_confirm = plain[16 + mlkem768.CT_BYTES :]

        with self._lock:
            if self.paired:
                raise PermissionError("QR уже использован")
            pending = self._pending.pop(session_id, None)
        if pending is None:
            raise ValueError("Unknown or expired handshake")

        ss_pq = mlkem768.decaps(pending.server_mlkem_dk, mlkem_ct)
        peer_x = x25519.X25519PublicKey.from_public_bytes(pending.client_x25519_pk)
        ss_cl = pending.server_x25519_sk.exchange(peer_x)
        pending.server_mlkem_dk = b""

        th = build_transcript_hash(
            fp_hex=fp,
            client_nonce=pending.client_nonce,
            server_nonce=pending.server_nonce,
            session_id=session_id,
            client_x25519_pk=pending.client_x25519_pk,
            server_x25519_pk=pending.server_x25519_pk,
            server_mlkem_ek=pending.server_mlkem_ek,
            mlkem_ct=mlkem_ct,
        )
        master = combine_hybrid_secret(
            th=th,
            ss_pq=ss_pq,
            ss_cl=ss_cl,
            psk=psk,
            mlkem_ct=mlkem_ct,
            server_mlkem_ek=pending.server_mlkem_ek,
        )
        session = HybridSession(session_id, master, th)
        if not hmac.compare_digest(client_confirm, session.client_confirm_mac()):
            raise ValueError("Client key confirmation failed")

        with self._lock:
            if self.paired:
                raise PermissionError("QR уже использован другим устройством")
            # Burn QR PSK and reject all further /k1 or /k2 attempts!
            self.paired = True
            self.paired_ip = client_ip
            self.paired_at = time.time()
            self._active_session = session
            self.psk = b""
            self.auth_aead = None
            self._pending.clear()

        if self._on_paired is not None:
            try:
                self._on_paired()
            except Exception:
                pass

        iv = secrets.token_bytes(12)
        aad = b"SD-K2-RESP|" + fp.encode("ascii") + session_id
        return iv + auth.encrypt(iv, session.server_confirm_mac(), aad)

    def get_session(self, sid_hex: str) -> HybridSession | None:
        if not sid_hex or len(sid_hex) != 32:
            return None
        try:
            sid = bytes.fromhex(sid_hex)
        except ValueError:
            return None
        with self._lock:
            if self._active_session is not None and hmac.compare_digest(self._active_session.session_id, sid):
                return self._active_session
            return None
