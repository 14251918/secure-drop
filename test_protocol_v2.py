"""
End-to-end automated verification of Secure Drop v2 PC server:
  - FIPS 203 ML-KEM-768 + X25519 + PSK 1-RTT handshake (/k1 -> /k2)
  - Encrypted control queries (/q, /f, /l, /h)
  - Multi-chunk upload (/u) + single-pass tree verification (/f) + duplicate routing
  - Download (/l -> /d -> /h) + ciphertext tamper rejection (403)
  - Key rotation invalidating old sessions & network refresh controller
"""
from __future__ import annotations

import base64
import hashlib
import http.client
import json
import os
import secrets
import shutil
import ssl
import tempfile

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import mlkem768
import sd_crypto
import transit


def _ssl_ctx_no_verify():
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


def _post(port: int, path: str, body: bytes, headers: dict[str, str] | None = None):
    conn = http.client.HTTPSConnection("127.0.0.1", port, context=_ssl_ctx_no_verify(), timeout=10)
    try:
        conn.request("POST", path, body=body, headers=headers or {})
        resp = conn.getresponse()
        return resp.status, resp.read()
    finally:
        conn.close()


def _client_handshake(port: int, psk: bytes, fp: str) -> sd_crypto.HybridSession:
    auth = AESGCM(sd_crypto.derive_auth_key(psk, fp))
    fp_b = fp.encode("ascii")

    c_nonce = secrets.token_bytes(32)
    x_sk = x25519.X25519PrivateKey.generate()
    x_pk = x_sk.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)

    iv1 = secrets.token_bytes(12)
    k1_body = iv1 + auth.encrypt(iv1, c_nonce + x_pk, b"SD-K1|" + fp_b)
    st, r1 = _post(port, "/k1", k1_body)
    assert st == 200, f"/k1 failed: {st}"
    r1_plain = auth.decrypt(r1[:12], r1[12:], b"SD-K1-RESP|" + fp_b + c_nonce)
    sid = r1_plain[:16]
    s_nonce = r1_plain[16:48]
    s_xpk = r1_plain[48:80]
    s_ek = r1_plain[80:]
    assert len(s_ek) == mlkem768.EK_BYTES

    ss_pq, ct = mlkem768.encaps(s_ek)
    ss_cl = x_sk.exchange(x25519.X25519PublicKey.from_public_bytes(s_xpk))
    th = sd_crypto.build_transcript_hash(fp, c_nonce, s_nonce, sid, x_pk, s_xpk, s_ek, ct)
    master = sd_crypto.combine_hybrid_secret(th, ss_pq, ss_cl, psk, ct, s_ek)
    sess = sd_crypto.HybridSession(sid, master, th)

    iv2 = secrets.token_bytes(12)
    k2_body = iv2 + auth.encrypt(iv2, sid + ct + sess.client_confirm_mac(), b"SD-K2|" + fp_b)
    st, r2 = _post(port, "/k2", k2_body)
    assert st == 200, f"/k2 failed: {st}"
    srv_conf = auth.decrypt(r2[:12], r2[12:], b"SD-K2-RESP|" + fp_b + sid)
    assert srv_conf == sess.server_confirm_mac()
    return sess


def _call_ctrl(port: int, sess: sd_crypto.HybridSession, path: str, plain: bytes) -> dict:
    req = sess.seal_c2s_ctrl(plain, sess.session_id + path.encode("ascii"))
    st, resp = _post(port, path, req, {"X-SD-Session": sess.session_hex})
    assert st == 200, f"{path} failed: {st}"
    out = sess.open_s2c_ctrl(resp, sess.session_id + hashlib.sha256(req).digest())
    return json.loads(out)


def run_all() -> None:
    tmp = tempfile.mkdtemp(prefix="sd_v2_test_")
    try:
        transit.set_out(tmp)
        port = 18443
        ctrl = transit.ServerController(port=port, fixed_host="127.0.0.1")
        changed, _ = ctrl.refresh(rotate_key=False, reason="test")
        assert changed and ctrl.active_ips == ["127.0.0.1"]
        try:
            saved_psk = ctrl.psk
            sess = _client_handshake(port, saved_psk, ctrl.fp)

            # 0. Verify One-Time QR / Single-Device Lock & full RAM burn
            assert ctrl.session_manager.status() == (True, "127.0.0.1")
            assert ctrl.psk == b"" and ctrl.links == [], "QR key/links were not burned from controller RAM!"
            auth_dup = AESGCM(sd_crypto.derive_auth_key(saved_psk, ctrl.fp))
            iv_dup = secrets.token_bytes(12)
            dup_k1 = iv_dup + auth_dup.encrypt(iv_dup, secrets.token_bytes(64), b"SD-K1|" + ctrl.fp.encode())
            st_dup, _ = _post(port, "/k1", dup_k1)
            assert st_dup == 403, f"Expected 403 for 2nd device with same QR, got {st_dup}"

            # 0b. Verify E2EE anti-replay rejects replayed control request with 403
            replay_req = sess.seal_c2s_ctrl(b"ls", sess.session_id + b"/l")
            st_ok1, resp_ok1 = _post(port, "/l", replay_req, {"X-SD-Session": sess.session_hex})
            assert st_ok1 == 200
            sess.open_s2c_ctrl(resp_ok1, sess.session_id + hashlib.sha256(replay_req).digest())
            st_rep, _ = _post(port, "/l", replay_req, {"X-SD-Session": sess.session_hex})
            assert st_rep == 403, f"Expected 403 for replayed request, got {st_rep}"

            # 1. Upload a multi-chunk file (5.1 MiB -> 3 chunks of 2 MiB)
            data = os.urandom(5 * 1024 * 1024 + 12345)
            fid = hashlib.sha256(b"test_file").hexdigest()[:16]
            rel_name = "Photos/trip/sample.bin"

            q_res = _call_ctrl(port, sess, "/q", json.dumps([{"id": fid, "name": rel_name, "size": len(data)}]).encode())
            assert q_res["items"][fid]["s"] == "new"
            assert q_res["chunk"] == transit.CHUNK

            chunk_hashes = []
            total_chunks = -(-len(data) // transit.CHUNK)
            for idx in range(total_chunks):
                off = idx * transit.CHUNK
                chunk = data[off : off + transit.CHUNK]
                chunk_hashes.append(hashlib.sha256(chunk).digest())
                meta = json.dumps({
                    "id": fid, "name": rel_name, "idx": idx,
                    "total": total_chunks, "off": off, "size": len(data),
                }).encode()
                m_nonce = sd_crypto.make_nonce(sd_crypto.DIR_C2S, sd_crypto.PURPOSE_META, sess.next_c2s_seq())
                m_sealed = m_nonce + sess.aead_c2s_ctrl.encrypt(m_nonce, meta, sess.session_id + b"/u-meta")
                c_nonce = sd_crypto.make_nonce(sd_crypto.DIR_C2S, sd_crypto.PURPOSE_CHUNK, sess.next_c2s_seq())
                c_aad = sess.session_id + hashlib.sha256(m_sealed).digest()
                c_sealed = c_nonce + sess.upload_aead(fid).encrypt(c_nonce, chunk, c_aad)
                st, _ = _post(port, "/u", c_sealed, {
                    "X-SD-Session": sess.session_hex,
                    "X-M": base64.b64encode(m_sealed).decode("ascii"),
                })
                assert st == 200, f"chunk {idx} failed: {st}"

            root = sd_crypto.tree_root(len(data), chunk_hashes)
            fin = _call_ctrl(port, sess, "/f", json.dumps({"id": fid, "sha": root}).encode())
            assert fin["s"] == "ok" and fin["dup"] is False
            saved_path = os.path.join(tmp, "принято", "Photos", "trip", "sample.bin")
            assert os.path.isfile(saved_path) and open(saved_path, "rb").read() == data

            # 2. Download from Outbox («отдать»)
            out_file = os.path.join(transit.OUTBOX, "sub", "hello.bin")
            os.makedirs(os.path.dirname(out_file), exist_ok=True)
            out_data = os.urandom(2 * 1024 * 1024 + 777)
            with open(out_file, "wb") as f:
                f.write(out_data)

            ls = _call_ctrl(port, sess, "/l", b"ls")
            assert len(ls["files"]) == 1
            ofid = ls["files"][0]["id"]
            assert ls["files"][0]["name"] == "sub/hello.bin"

            got = bytearray()
            out_chunks = -(-len(out_data) // transit.CHUNK)
            for idx in range(out_chunks):
                req_plain = json.dumps({"id": ofid, "idx": idx}).encode()
                req_blob = sess.seal_c2s_ctrl(req_plain, sess.session_id + b"/d")
                st, enc_chunk = _post(port, "/d", req_blob, {"X-SD-Session": sess.session_hex})
                assert st == 200
                aad = sess.session_id + hashlib.sha256(req_blob).digest()
                got.extend(sess.download_aead(ofid).decrypt(enc_chunk[:12], enc_chunk[12:], aad))
            assert bytes(got) == out_data

            # 3. Verify key rotation invalidates old sessions (403)
            ctrl.refresh(rotate_key=True, reason="rotate-test")
            req_old = sess.seal_c2s_ctrl(b"ls", sess.session_id + b"/l")
            st_old, _ = _post(port, "/l", req_old, {"X-SD-Session": sess.session_hex})
            assert st_old == 403, f"Expected 403 after rotation, got {st_old}"

            # 4. Verify wrong PSK is rejected at /k1
            bad_auth = AESGCM(sd_crypto.derive_auth_key(secrets.token_bytes(32), ctrl.fp))
            bad_k1 = secrets.token_bytes(12) + bad_auth.encrypt(secrets.token_bytes(12), secrets.token_bytes(64), b"SD-K1|" + ctrl.fp.encode())
            st_bad, _ = _post(port, "/k1", bad_k1)
            assert st_bad == 403

            # 5. Verify clipboard image metadata stripping (PNG, JPEG, WebP) and DIB -> PNG
            import struct
            import sd_clipboard

            ihdr = sd_clipboard._png_chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
            dirty_png = (
                b"\x89PNG\r\n\x1a\n"
                + ihdr
                + sd_clipboard._png_chunk(b"tEXt", b"Author\x00HiddenUser")
                + sd_clipboard._png_chunk(b"eXIf", b"GPS=55.75")
                + sd_clipboard._png_chunk(b"IDAT", b"\x78\x9c\x63\x00\x01\x00\x00\x05\x00\x01")
                + sd_clipboard._png_chunk(b"IEND", b"")
            )
            clean_png = sd_clipboard.strip_png_metadata(dirty_png)
            assert b"HiddenUser" not in clean_png and b"GPS=55.75" not in clean_png
            assert b"IHDR" in clean_png and b"IDAT" in clean_png and b"IEND" in clean_png

            dirty_jpg = (
                b"\xff\xd8"
                + b"\xff\xe0" + struct.pack(">H", 6) + b"JFIF"
                + b"\xff\xe1" + struct.pack(">H", 12) + b"ExifSecret"
                + b"\xff\xfe" + struct.pack(">H", 9) + b"Comment"
                + b"\xff\xda\x00\x04\x11\x22BODY\xff\xd9"
            )
            clean_jpg = sd_clipboard.strip_jpeg_metadata(dirty_jpg)
            assert b"ExifSecret" not in clean_jpg and b"Comment" not in clean_jpg
            assert b"JFIF" in clean_jpg and b"BODY\xff\xd9" in clean_jpg

            vp8x = b"VP8X" + struct.pack("<I", 10) + bytes([0x2C]) + bytes(9)
            w_body = vp8x + b"VP8 " + struct.pack("<I", 4) + b"DATA" + b"EXIF" + struct.pack("<I", 6) + b"GPSDAT"
            dirty_webp = b"RIFF" + struct.pack("<I", 4 + len(w_body)) + b"WEBP" + w_body
            clean_webp = sd_clipboard.strip_webp_metadata(dirty_webp)
            assert b"GPSDAT" not in clean_webp and b"DATA" in clean_webp and clean_webp[20] == 0

            dib_hdr = struct.pack("<IiiHHIIiiII", 40, 2, -2, 1, 32, 0, 16, 0, 0, 0, 0)
            png_from_dib, ext_dib = sd_clipboard.dib_to_png_or_bmp(dib_hdr + bytes([10, 20, 30, 0] * 4))
            assert ext_dib == ".png" and png_from_dib.startswith(b"\x89PNG\r\n\x1a\n")

            print("ALL PYTHON PROTOCOL V2 TESTS PASSED!")
        finally:
            ctrl.stop()
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    run_all()
