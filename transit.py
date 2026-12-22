#!/usr/bin/env python3
"""
Secure Drop v2 (ПК / ноутбук) - защищенный обмен файлами с Android по Wi-Fi.

Безопасность (протокол v2):
  * TLS 1.3 (строго) с одноразовым сертификатом и проверкой SHA-256 отпечатка из QR;
  * 1-RTT гибридный постквантовый обмен ключами (FIPS 203 ML-KEM-768 + X25519 + PSK)
    с привязкой к транскрипту и немедленным удалением эфемерных секретов;
  * раздельные ключи управления и отдельные ключи AES-256-GCM на каждый файл
    со счетчиковыми nonce;
  * проверка целостности деревом хешей SHA-256 по блокам (512 КБ).

История и журналы не сохраняются на диск: состояние хранится только в памяти.
"""
from __future__ import annotations

import argparse
import atexit
import base64
import datetime
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

import sd_clipboard
import sd_crypto
import sd_hotspot
import sd_theme

APP_DIR = os.path.dirname(os.path.abspath(sys.executable if getattr(sys, "frozen", False) else __file__))

CHUNK = 512 * 1024                 # 512 КБ: быстро на 5 ГГц и стабильно при слабом Wi-Fi (1-2 палочки)
MAX_SIZE = 1 << 42                 # 4 ТБ
MAX_META = 8192
DISK_RESERVE = 256 * 1024 * 1024
STALL_SEC = 35
MAX_CONN = 64
MAX_PER_IP = 20
FAIL_LIMIT = 20
FAIL_WINDOW = 600

FID = re.compile(r"[0-9a-f]{16}")
SHA = re.compile(r"[0-9a-f]{64}")

OUT = "received"
RECEIVED = os.path.join(OUT, "принято")
INC = os.path.join(OUT, "неполные")
DUP = os.path.join(OUT, "дубликаты")
OUTBOX = os.path.join(OUT, "отдать")
SPECIAL = {"принято", "неполные", "дубликаты", "отдать"}

HASHES: dict[str, str] = {}
STATE: dict[str, dict] = {}
DONE: set[str] = set()
OUTMAP: dict[str, str] = {}
OUTHASH: dict[str, str] = {}
SEEN: set[str] = set()
LOCK = threading.Lock()

CONNS: dict[int, str] = {}
PER_IP: dict[str, int] = {}
FAILS: dict[str, list] = {}
CONN_LOCK = threading.Lock()
_last_drop = 0.0

EVENTS: deque[tuple[str, str, str]] = deque(maxlen=120)  # (time_str, level, text)
EVENTS_LOCK = threading.Lock()
SESSION_RX_BYTES = 0  # монотонный счётчик реально принятых байт для скользящей скорости
LAST_RX_ITEM: dict[str, object] = {"kind": "", "name": "", "path": "", "text": "", "seq": 0}

RESERVED = {"CON", "PRN", "AUX", "NUL", *(f"COM{i}" for i in range(1, 10)), *(f"LPT{i}" for i in range(1, 10))}

CGNAT = ipaddress.ip_network("100.64.0.0/10")
BAD_NETS = [
    ipaddress.ip_network(n)
    for n in (
        "172.19.0.0/24",    # NekoBox / sing-box TUN
        "198.18.0.0/15",    # Clash / sing-box fake-ip
        "169.254.0.0/16",   # link-local
        "192.168.56.0/24",  # VirtualBox host-only
        "100.64.0.0/10",    # CGNAT / Tailscale
    )
]


def log_event(level: str, msg: str) -> None:
    ts = time.strftime("%H:%M:%S")
    with EVENTS_LOCK:
        EVENTS.appendleft((ts, level, msg))
    prefix = {"ok": "✓", "dup": "⧉", "warn": "⚠", "err": "✗", "net": "↻", "info": "·"}.get(level, "·")
    try:
        if sys.stdout is not None:
            print(f"  {prefix} [{ts}] {msg}")
    except Exception:
        pass


def fmt_size(n: int | float) -> str:
    if n < 1024:
        return f"{int(n)} Б"
    if n < 1048576:
        return f"{n / 1024:.0f} КБ"
    if n < 1073741824:
        return f"{n / 1048576:.1f} МБ"
    return f"{n / 1073741824:.2f} ГБ"


def fmt_eta(eta_sec: float) -> str:
    if eta_sec < 0:
        return ""
    s = max(1, int(eta_sec + 0.999))
    if s < 60:
        return f"ост. {s} с"
    m, r = divmod(s, 60)
    if m < 10:
        return f"ост. {m} мин {r} с" if r else f"ост. {m} мин"
    if m < 60:
        return f"ост. {m} мин"
    h, rm = divmod(m, 60)
    return f"ост. {h} ч {rm} мин" if rm else f"ост. {h} ч"


class SlidingSpeedTracker:
    """Скользящее среднее скорости за последние ~4 с (реальная текущая скорость и ETA)."""

    def __init__(self, window_sec: float = 4.0):
        self.window_sec = window_sec
        self.samples: deque[tuple[float, int]] = deque()
        self.smoothed_bps = 0.0

    def reset(self) -> None:
        self.samples.clear()
        self.smoothed_bps = 0.0

    def update(self, total_new_bytes: int, now: float | None = None) -> tuple[float, float]:
        t = time.monotonic() if now is None else now
        if not self.samples:
            self.samples.append((t, total_new_bytes))
            return 0.0, 0.0
        self.samples.append((t, total_new_bytes))
        cutoff = t - self.window_sec
        while len(self.samples) > 2 and self.samples[0][0] < cutoff:
            self.samples.popleft()
        t0, b0 = self.samples[0]
        dt = t - t0
        db = max(0, total_new_bytes - b0)
        if dt < 0.35:
            return self.smoothed_bps / 1048576.0, self.smoothed_bps
        raw_bps = db / dt
        if db == 0:
            self.smoothed_bps *= 0.5
        elif self.smoothed_bps <= 1.0:
            self.smoothed_bps = raw_bps
        else:
            self.smoothed_bps = self.smoothed_bps * 0.35 + raw_bps * 0.65
        if self.smoothed_bps < 1024.0:
            self.smoothed_bps = 0.0
        return self.smoothed_bps / 1048576.0, self.smoothed_bps

    def eta_sec(self, remaining_bytes: int) -> float:
        if remaining_bytes <= 0:
            return 0.0
        if self.smoothed_bps < 16384.0:
            return -1.0
        return remaining_bytes / self.smoothed_bps


def set_out(out: str) -> None:
    global OUT, RECEIVED, INC, DUP, OUTBOX
    OUT = out
    RECEIVED = os.path.join(OUT, "принято")
    INC = os.path.join(OUT, "неполные")
    DUP = os.path.join(OUT, "дубликаты")
    OUTBOX = os.path.join(OUT, "отдать")
    for d in (OUT, RECEIVED, INC, DUP, OUTBOX):
        os.makedirs(d, exist_ok=True)


def clean_part(s: str) -> str:
    s = re.sub(r'[<>:"|?*\x00-\x1f]', "_", s).strip().rstrip(". ")[:150].rstrip(". ")
    if s.split(".")[0].upper() in RESERVED:
        s = "_" + s
    return s


def clean_rel(name: str) -> str:
    parts = [clean_part(p) for p in str(name).replace("\\", "/").split("/")]
    parts = [p for p in parts if p and p not in (".", "..")][-8:]
    if not parts:
        parts = ["file"]
    if len(os.path.join(*parts)) > 200:
        parts = parts[-1:]
    if len(parts) > 1 and parts[0].lower() in SPECIAL:
        parts[0] = "_" + parts[0]
    return os.path.join(*parts)


def unique_path(folder: str, name: str) -> str:
    os.makedirs(folder, exist_ok=True)
    base, ext = os.path.splitext(name)
    path, n = os.path.join(folder, name), 1
    while os.path.exists(path):
        path = os.path.join(folder, f"{base}({n}){ext}")
        n += 1
    return path


def open_folder(path: str) -> None:
    os.makedirs(path, exist_ok=True)
    try:
        if sys.platform == "win32":
            os.startfile(os.path.abspath(path))
        elif sys.platform == "darwin":
            subprocess.Popen(["open", os.path.abspath(path)])
        else:
            subprocess.Popen(["xdg-open", os.path.abspath(path)])
    except Exception as e:
        log_event("warn", f"Не удалось открыть папку: {e}")


_inhibit = None


def keep_awake() -> str:
    global _inhibit
    try:
        if sys.platform == "win32":
            import ctypes
            k = ctypes.windll.kernel32
            k.SetThreadExecutionState(0x80000000 | 0x00000001)
            try:
                h = k.GetStdHandle(-10)
                m = ctypes.c_uint32()
                if k.GetConsoleMode(h, ctypes.byref(m)):
                    k.SetConsoleMode(h, (m.value | 0x80) & ~0x40)
            except Exception:
                pass
            return "ПК не уснет"
        if sys.platform == "darwin":
            _inhibit = subprocess.Popen(["caffeinate", "-i", "-w", str(os.getpid())])
            return "ПК не уснет"
        if shutil.which("systemd-inhibit"):
            _inhibit = subprocess.Popen([
                "systemd-inhibit", "--what=sleep:idle", "--who=secure_drop",
                "--why=Прием файлов", "--mode=block", "sleep", "infinity",
            ])
            return "ПК не уснет"
    except Exception as e:
        return f"не удалось запретить сон ({type(e).__name__})"
    return "обычный режим"


def release_awake() -> None:
    try:
        if sys.platform == "win32":
            import ctypes
            ctypes.windll.kernel32.SetThreadExecutionState(0x80000000)
        elif _inhibit:
            _inhibit.terminate()
    except Exception:
        pass


def note_drop() -> None:
    global _last_drop
    now = time.time()
    if now - _last_drop > 5:
        _last_drop = now
        log_event("warn", "Связь прервалась - при повторе файл докачается с места обрыва")


# ---------- защита от перебора и перегрузки ----------

def banned(ip: str) -> bool:
    f = FAILS.get(ip)
    return bool(f and f[2] > time.time())


def note_fail(ip: str) -> None:
    now = time.time()
    with CONN_LOCK:
        f = FAILS.setdefault(ip, [0, now, 0.0])
        if now - f[1] > FAIL_WINDOW:
            f[0], f[1] = 0, now
        f[0] += 1
        if f[0] < FAIL_LIMIT:
            return
        f[0], f[2] = 0, now + FAIL_WINDOW
    log_event("err", f"{ip}: слишком много отказов, блокировка на {FAIL_WINDOW // 60} мин")


# ---------- приём и финализация ----------

def _close_fh(st: dict) -> None:
    fh = st.get("fh")
    if fh is not None:
        try:
            fh.flush()
            fh.close()
        except OSError:
            pass
        st["fh"] = None


def finalize(fid: str, st: dict, digest: str) -> tuple[str, bool]:
    _close_fh(st)
    el = max(st["t"] - st["t0"], 1e-6)
    mb = st["bytes"] / 1048576
    folder, base = os.path.split(st["rel"])
    dup_of = None
    try:
        same = os.path.join(RECEIVED, st["rel"])
        if os.path.isfile(same) and os.path.getsize(same) == st["size"]:
            if sd_crypto.tree_hash_file(same, CHUNK) == digest:
                dup_of = same
    except OSError:
        pass
    with LOCK:
        if dup_of is None and digest in HASHES and os.path.exists(HASHES[digest]):
            dup_of = HASHES[digest]
        final = st["path"]
        for k in range(10):
            try:
                final = unique_path(DUP if dup_of else os.path.join(RECEIVED, folder), base)
                os.replace(st["path"], final)
                if not dup_of:
                    HASHES[digest] = final
                break
            except OSError:
                final = st["path"]
                if k == 9:
                    log_event("warn", f"Не удалось перенести {st['rel']}, файл остался в {st['path']}")
                    break
                time.sleep(0.25)
        DONE.add(fid)
        STATE.pop(fid, None)
    rel_out = os.path.relpath(final, OUT)
    base_name = os.path.basename(final)
    abs_final = os.path.abspath(final)
    if base_name.lower().endswith(".txt") and 0 < st["size"] <= 128 * 1024:
        try:
            with open(final, "r", encoding="utf-8", errors="replace") as tf:
                txt_val = tf.read()
            if txt_val.strip():
                with LOCK:
                    LAST_RX_ITEM["kind"] = "text"
                    LAST_RX_ITEM["name"] = base_name
                    LAST_RX_ITEM["path"] = abs_final
                    LAST_RX_ITEM["text"] = txt_val
                    LAST_RX_ITEM["seq"] = int(LAST_RX_ITEM["seq"]) + 1  # type: ignore[arg-type]
        except OSError:
            pass
    elif os.path.isfile(abs_final):
        with LOCK:
            LAST_RX_ITEM["kind"] = "image" if sd_clipboard.is_image_filename(base_name) else "file"
            LAST_RX_ITEM["name"] = base_name
            LAST_RX_ITEM["path"] = abs_final
            LAST_RX_ITEM["text"] = ""
            LAST_RX_ITEM["seq"] = int(LAST_RX_ITEM["seq"]) + 1  # type: ignore[arg-type]
    if dup_of:
        log_event("dup", f"Дубликат: {rel_out} ({fmt_size(st['size'])})")
        return rel_out, True
    log_event("ok", f"Принято: {rel_out} ({fmt_size(st['size'])}, {mb / el:.1f} МБ/с)")
    return rel_out, False


def reaper(stop_event: threading.Event) -> None:
    while not stop_event.wait(5):
        now = time.time()
        with LOCK:
            for st in list(STATE.values()):
                if not st["warned"] and now - st["t"] > STALL_SEC:
                    st["warned"] = True
                    with st["lock"]:
                        _close_fh(st)
                    what = "не подтвержден" if st["fin"] else "оборвался"
                    log_event("warn", f"Файл {what}: {st['rel']} ({len(st['got'])}/{st['total']} частей)")


# ---------- HTTP/TLS сервер ----------

class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    wbufsize = 64 * 1024
    server_version = "sd2"
    sys_version = ""

    def setup(self) -> None:
        ip = self.client_address[0]
        self.request.settimeout(10)
        self.request.do_handshake()
        self.request.settimeout(60)
        with LOCK:
            is_new = ip not in SEEN
            if is_new:
                SEEN.add(ip)
        if is_new:
            log_event("info", f"Телефон {ip} подключился (TLS 1.3)")
        try:
            self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.request.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1024 * 1024)
            self.request.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 1024 * 1024)
        except OSError:
            pass
        super().setup()

    def log_message(self, *a) -> None:
        pass

    def _sm(self) -> sd_crypto.SessionManager:
        return self.server.session_manager  # type: ignore[attr-defined]

    def _send(self, code: int, body: bytes = b"", ctype: str = "application/octet-stream") -> None:
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        if body:
            self.wfile.write(body)
        self.wfile.flush()

    def _deny(self) -> None:
        note_fail(self.client_address[0])
        self.close_connection = True
        self._send(403)

    def _bad(self, code: int = 400) -> None:
        self.close_connection = True
        self._send(code)

    def _read_body(self, limit: int) -> bytes:
        n = int(self.headers.get("Content-Length", "-1"))
        if not 0 < n <= limit:
            raise ValueError("Invalid Content-Length")
        raw = self.rfile.read(n)
        if len(raw) != n:
            raise ConnectionError("Truncated request body")
        return raw

    def _session(self) -> sd_crypto.HybridSession | None:
        sid = self.headers.get("X-SD-Session", "").strip()
        return self._sm().get_session(sid)

    def _open_ctrl(self, limit: int) -> tuple[sd_crypto.HybridSession, bytes, bytes]:
        sess = self._session()
        if sess is None:
            raise PermissionError("Missing or expired session")
        raw = self._read_body(limit)
        aad = sess.session_id + self.path.encode("ascii")
        plain = sess.open_c2s_ctrl(raw, aad)
        return sess, raw, plain

    def _reply_ctrl(self, sess: sd_crypto.HybridSession, req_blob: bytes, obj: object) -> None:
        aad = sess.session_id + hashlib.sha256(req_blob).digest()
        sealed = sess.seal_s2c_ctrl(json.dumps(obj, separators=(",", ":")).encode("utf-8"), aad)
        self._send(200, sealed)

    def do_GET(self) -> None:
        self._bad(404)

    do_HEAD = do_PUT = do_DELETE = do_OPTIONS = do_GET

    def do_POST(self) -> None:
        routes = {
            "/k1": self.h_k1,
            "/k2": self.h_k2,
            "/q": self.h_query,
            "/u": self.h_chunk,
            "/f": self.h_finish,
            "/l": self.h_list,
            "/d": self.h_down,
            "/h": self.h_hash,
        }
        fn = routes.get(self.path)
        if not fn:
            return self._bad(404)
        try:
            fn()
        except (ConnectionError, socket.timeout, ssl.SSLEOFError, ssl.SSLZeroReturnError):
            self.close_connection = True
            note_drop()
        except Exception as e:
            log_event("err", f"Ошибка {self.path}: {type(e).__name__}: {e}")
            try:
                self._bad(500)
            except Exception:
                pass

    # ----- Post-Quantum Hybrid Handshake (/k1 -> /k2) -----

    def h_k1(self) -> None:
        try:
            raw = self._read_body(256)
            resp = self._sm().handle_k1(raw)
        except Exception:
            return self._deny()
        self._send(200, resp)

    def h_k2(self) -> None:
        try:
            raw = self._read_body(4096)
            resp = self._sm().handle_k2(raw, self.client_address[0])
        except Exception:
            return self._deny()
        log_event("ok", f"Подключен телефон ({self.client_address[0]}) - QR закрыт для других")
        self._send(200, resp)

    # ----- телефон -> ноутбук -----

    def h_query(self) -> None:
        try:
            sess, req_blob, plain = self._open_ctrl(512 * 1024)
            items = json.loads(plain)
        except Exception:
            return self._deny()
        res: dict[str, dict] = {}
        try:
            for it in items[:5000]:
                fid = str(it["id"])
                if not FID.fullmatch(fid):
                    continue
                with LOCK:
                    done, st = fid in DONE, STATE.get(fid)
                if done:
                    res[fid] = {"s": "done"}
                elif st:
                    with st["lock"]:
                        res[fid] = {"s": "part", "got": sorted(st["got"])}
                else:
                    p = os.path.join(RECEIVED, clean_rel(it["name"]))
                    same = os.path.isfile(p) and os.path.getsize(p) == int(it["size"])
                    res[fid] = {"s": "have" if same else "new"}
        except Exception:
            return self._bad()
        self._reply_ctrl(sess, req_blob, {"chunk": CHUNK, "items": res})

    def h_chunk(self) -> None:
        sess = self._session()
        if sess is None:
            return self._deny()
        try:
            n = int(self.headers.get("Content-Length", "-1"))
            m = base64.b64decode(self.headers.get("X-M", ""), validate=True)
            if not 28 < len(m) <= MAX_META:
                raise ValueError("Bad X-M length")
            meta = json.loads(sess.open_upload_meta(m, sess.session_id + b"/u-meta"))
        except Exception:
            return self._deny()

        try:
            fid = str(meta["id"])
            idx = int(meta["idx"])
            total = int(meta["total"])
            off = int(meta["off"])
            size = int(meta["size"])
            want = min(CHUNK, size - off)
            ok = (
                FID.fullmatch(fid)
                and 0 <= size <= MAX_SIZE
                and total == max(1, -(-size // CHUNK))
                and 0 <= idx < total
                and off == idx * CHUNK
                and want >= 0
                and n == 28 + want
            )
        except Exception:
            ok = False
        if not ok:
            if 0 <= n <= CHUNK + 28:
                self.rfile.read(n)
            return self._bad()

        t0 = time.time()
        raw = self.rfile.read(n)
        if len(raw) != n:
            raise ConnectionError("Соединение оборвано посреди куска")
        try:
            aad = sess.session_id + hashlib.sha256(m).digest()
            data = sess.open_upload_chunk(fid, raw, aad)
        except Exception:
            return self._deny()

        chunk_digest = hashlib.sha256(data).digest()

        with LOCK:
            if fid in DONE:
                return self._send(200, b"ok")
            st = STATE.get(fid)
            if st:
                if st["total"] != total or st["size"] != size:
                    return self._bad()
            else:
                if shutil.disk_usage(INC).free < size + DISK_RESERVE:
                    log_event("err", f"Мало места на диске для {clean_rel(meta['name'])} ({fmt_size(size)})")
                    return self._bad(507)
                rel = clean_rel(meta["name"])
                path = unique_path(INC, f"{fid[:6]}_{os.path.basename(rel)}.part")
                fh = open(path, "w+b")
                if size > 0:
                    fh.truncate(size)
                st = STATE[fid] = {
                    "path": path,
                    "fh": fh,
                    "rel": rel,
                    "got": set(),
                    "hashes": [None] * total,
                    "total": total,
                    "size": size,
                    "lock": threading.Lock(),
                    "fin": False,
                    "digest": None,
                    "closing": False,
                    "warned": False,
                    "t0": t0,
                    "t": time.time(),
                    "bytes": 0,
                }
        chunk_added = 0
        with st["lock"]:
            if not st["fin"] and idx not in st["got"]:
                if st["fh"] is None:
                    st["fh"] = open(st["path"], "r+b")
                st["fh"].seek(off)
                st["fh"].write(data)
                st["got"].add(idx)
                st["hashes"][idx] = chunk_digest
                chunk_added = len(data)
                st["bytes"] += chunk_added
                st["t"] = time.time()
                st["warned"] = False
                if len(st["got"]) == st["total"]:
                    _close_fh(st)
                    st["fin"] = True
                    st["digest"] = sd_crypto.tree_root(st["size"], st["hashes"])
        if chunk_added:
            with LOCK:
                global SESSION_RX_BYTES
                SESSION_RX_BYTES += chunk_added
        self._send(200, b"ok")

    def h_finish(self) -> None:
        try:
            sess, req_blob, plain = self._open_ctrl(4096)
            req = json.loads(plain)
            fid = str(req["id"])
            sha = str(req["sha"]).lower()
            if not FID.fullmatch(fid) or not SHA.fullmatch(sha):
                raise ValueError("Invalid finish params")
        except Exception:
            return self._deny()
        with LOCK:
            if fid in DONE:
                return self._reply_ctrl(sess, req_blob, {"s": "ok"})
            st = STATE.get(fid)
        if not st:
            return self._reply_ctrl(sess, req_blob, {"s": "none"})
        with st["lock"]:
            if not st["fin"]:
                return self._reply_ctrl(sess, req_blob, {"s": "part"})
            digest = st["digest"]
            if digest is None or st["closing"]:
                return self._reply_ctrl(sess, req_blob, {"s": "wait"})
            st["closing"] = True
        if hmac.compare_digest(digest, sha):
            rel_out, is_dup = finalize(fid, st, digest)
            return self._reply_ctrl(sess, req_blob, {"s": "ok", "file": rel_out, "dup": is_dup})
        with LOCK:
            STATE.pop(fid, None)
        _close_fh(st)
        try:
            os.remove(st["path"])
        except OSError:
            pass
        log_event("err", f"Контрольная сумма не совпала, отброшено: {st['rel']}")
        self._reply_ctrl(sess, req_blob, {"s": "bad"})

    # ----- ноутбук -> телефон (папка «отдать») -----

    def h_list(self) -> None:
        try:
            sess, req_blob, plain = self._open_ctrl(4096)
            if plain != b"ls":
                raise ValueError("Expected ls")
        except Exception:
            return self._deny()
        res = []
        with LOCK:
            OUTMAP.clear()
            for root_dir, _, filenames in os.walk(OUTBOX):
                for nm in sorted(filenames):
                    p = os.path.join(root_dir, nm)
                    if not os.path.isfile(p):
                        continue
                    rel = os.path.relpath(p, OUTBOX).replace("\\", "/")
                    sz, mt = os.path.getsize(p), int(os.path.getmtime(p))
                    fid = hashlib.sha256(f"{rel}|{sz}|{mt}".encode()).hexdigest()[:16]
                    OUTMAP[fid] = p
                    res.append({"id": fid, "name": rel, "size": sz})
            for fid in [k for k in OUTHASH if k not in OUTMAP]:
                del OUTHASH[fid]
        self._reply_ctrl(sess, req_blob, {"chunk": CHUNK, "files": res})

    def h_down(self) -> None:
        try:
            sess, req_blob, plain = self._open_ctrl(4096)
            req = json.loads(plain)
            fid = str(req["id"])
            idx = int(req["idx"])
        except Exception:
            return self._deny()
        with LOCK:
            p = OUTMAP.get(fid)
        if not p or not 0 <= idx <= MAX_SIZE // CHUNK:
            return self._bad(404)
        try:
            with open(p, "rb") as f:
                f.seek(idx * CHUNK)
                data = f.read(CHUNK)
        except OSError:
            return self._bad(404)
        aad = sess.session_id + hashlib.sha256(req_blob).digest()
        self._send(200, sess.seal_download_chunk(fid, data, aad))

    def h_hash(self) -> None:
        try:
            sess, req_blob, plain = self._open_ctrl(4096)
            req = json.loads(plain)
            fid = str(req["id"])
        except Exception:
            return self._deny()
        with LOCK:
            p = OUTMAP.get(fid)
            if not p:
                return self._bad(404)
            sha = OUTHASH.get(fid)
            if sha is None:
                OUTHASH[fid] = ""

                def work(target_fid: str = fid, target_path: str = p) -> None:
                    try:
                        d = sd_crypto.tree_hash_file(target_path, CHUNK)
                    except OSError:
                        d = "!"
                    with LOCK:
                        if target_fid in OUTHASH:
                            OUTHASH[target_fid] = d

                threading.Thread(target=work, daemon=True).start()
        res = {"s": "wait"} if not sha else {"s": "err"} if sha == "!" else {"s": "ok", "sha": sha}
        self._reply_ctrl(sess, req_blob, res)


class Srv(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 64

    def __init__(self, addr: tuple[str, int], handler, ctx: ssl.SSLContext, sm: sd_crypto.SessionManager):
        self.ctx = ctx
        self.session_manager = sm
        super().__init__(addr, handler)

    def get_request(self):
        sock, addr = self.socket.accept()
        return self.ctx.wrap_socket(sock, server_side=True, do_handshake_on_connect=False), addr

    def verify_request(self, request, client_address) -> bool:
        ip = client_address[0]
        try:
            a = ipaddress.ip_address(ip)
            local = a.is_private or a.is_link_local or a in CGNAT
        except ValueError:
            local = False
        with CONN_LOCK:
            if not local or banned(ip) or len(CONNS) >= MAX_CONN or PER_IP.get(ip, 0) >= MAX_PER_IP:
                return False
            CONNS[id(request)] = ip
            PER_IP[ip] = PER_IP.get(ip, 0) + 1
        return True

    def shutdown_request(self, request) -> None:
        with CONN_LOCK:
            ip = CONNS.pop(id(request), None)
            if ip:
                PER_IP[ip] -= 1
                if PER_IP[ip] <= 0:
                    del PER_IP[ip]
        super().shutdown_request(request)

    def handle_error(self, request, client_address) -> None:
        pass


# ---------- сеть и автопереключение интерфейсов ----------

def local_ips() -> list[str]:
    ips: list[str] = []
    for src in ("10.255.255.255", "192.168.1.1", "172.16.0.1"):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect((src, 1))
            ips.append(s.getsockname()[0])
            s.close()
        except Exception:
            pass
    try:
        for r in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.append(r[4][0])
    except Exception:
        pass
    out: list[str] = []
    for i in ips:
        if i not in out and not i.startswith("127."):
            out.append(i)
    return out


def rank_ip(i: str) -> int:
    try:
        a = ipaddress.ip_address(i)
    except ValueError:
        return 9
    if any(a in n for n in BAD_NETS):
        return 9
    if i.startswith("192.168.137."):    # Встроенная точка доступа Windows (прямой 5 ГГц канал — макс. скорость)
        return -1
    if i.startswith("192.168."):
        return 0
    if i.startswith("10."):
        return 1
    if a in ipaddress.ip_network("172.16.0.0/12"):
        return 2
    return 9


def pick_ips() -> list[str]:
    c = sorted(local_ips(), key=rank_ip)
    return [i for i in c if rank_ip(i) < 9]


def make_cert(ips: list[str]):
    k = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "secure-drop")])
    now = datetime.datetime.now(datetime.timezone.utc)
    sans = [x509.IPAddress(ipaddress.ip_address(i)) for i in ips]
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(k.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(minutes=5))
        .not_valid_after(now + datetime.timedelta(days=1))
        .add_extension(x509.SubjectAlternativeName(sans), False)
        .sign(k, hashes.SHA256())
    )
    return cert, k, hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()


def tls_context(cert, k) -> ssl.SSLContext:
    pw = secrets.token_bytes(32)
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = k.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.BestAvailableEncryption(pw),
    )
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    with tempfile.TemporaryDirectory() as d:
        cp, kp = os.path.join(d, "c.pem"), os.path.join(d, "k.pem")
        for p, data in ((cp, cert_pem), (kp, key_pem)):
            fd = os.open(p, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_BINARY", 0), 0o600)
            with os.fdopen(fd, "wb") as f:
                f.write(data)
        ctx.load_cert_chain(cp, kp, password=pw)
    return ctx


class ServerController:
    """Управляет жизненным циклом HTTPS-серверов, сменой Wi-Fi/сети и ротацией ключей."""

    def __init__(self, port: int, fixed_host: str | None = None):
        self.port = port
        self.fixed_host = fixed_host
        self._lock = threading.Lock()
        self.psk = secrets.token_bytes(32)
        self.fp = ""
        self.session_manager = sd_crypto.SessionManager(self.psk, "", on_paired=self._burn_qr_memory)
        self.servers: list[Srv] = []
        self.links: list[tuple[str, str]] = []
        self.active_ips: list[str] = []
        self.last_error = ""
        self.version = 0
        self._stop = threading.Event()

    def _burn_qr_memory(self) -> None:
        """Стирает копии QR-ключа и ссылок из оперативной памяти контроллера после подключения 1 устройства."""
        with self._lock:
            self.psk = b""
            self.links = []

    def _stop_servers_locked(self) -> None:
        old = self.servers
        self.servers = []
        for s in old:
            try:
                s.shutdown()
            except Exception:
                pass
            try:
                s.server_close()
            except Exception:
                pass

    def make_link(self, ip: str) -> str:
        k = base64.urlsafe_b64encode(self.psk).decode("ascii").rstrip("=")
        return f"https://{ip}:{self.port}/?fp={self.fp}&v=2#{k}"

    def refresh(self, rotate_key: bool = False, reason: str = "") -> tuple[bool, str]:
        """Пересканирует локальные IP и переподнимает серверы при смене сети или ротации ключа."""
        with self._lock:
            target_ips = [self.fixed_host] if self.fixed_host else pick_ips()
            if not rotate_key and target_ips == self.active_ips and self.servers:
                return False, "Сеть не изменилась"

            self._stop_servers_locked()
            self.links = []
            self.active_ips = []
            self.last_error = ""

            # При смене сети или ручной ротации всегда выпускаем свежий одноразовый PSK и QR
            self.psk = secrets.token_bytes(32)

            if not target_ips:
                self.fp = ""
                self.session_manager.rotate(self.psk, "")
                self.last_error = "Нет подключения к Wi-Fi. Подключитесь к сети и нажмите «Новый QR»."
                self.version += 1
                log_event("warn", self.last_error)
                return True, self.last_error

            cert, k, fp = make_cert(target_ips)
            ctx = tls_context(cert, k)
            self.fp = fp
            self.session_manager.rotate(self.psk, fp)

            bound_srvs: list[Srv] = []
            bound_ips: list[str] = []
            for ip in target_ips:
                try:
                    s = Srv((ip, self.port), H, ctx, self.session_manager)
                    threading.Thread(target=s.serve_forever, daemon=True).start()
                    bound_srvs.append(s)
                    bound_ips.append(ip)
                except OSError as e:
                    log_event("warn", f"Не удалось занять {ip}:{self.port}: {e}")

            if not bound_srvs:
                self.last_error = f"Порт {self.port} занят. Закройте другую копию Secure Drop или укажите --port."
                self.version += 1
                log_event("err", self.last_error)
                return True, self.last_error

            self.servers = bound_srvs
            self.active_ips = bound_ips
            self.links = [(ip, self.make_link(ip)) for ip in bound_ips]
            self.version += 1
            msg = reason if reason else "Сервер готов к подключению"
            log_event("net", msg)
            return True, msg

    def start_watchers(self) -> None:
        threading.Thread(target=reaper, args=(self._stop,), daemon=True).start()
        if not self.fixed_host:
            threading.Thread(target=self._watch_network, daemon=True).start()

    def _watch_network(self) -> None:
        while not self._stop.wait(2.5):
            cur = pick_ips()
            with self._lock:
                same = cur == self.active_ips and (bool(self.servers) == bool(cur))
            if not same:
                self.refresh(rotate_key=False, reason="Обнаружена смена сети")

    def stop(self) -> None:
        self._stop.set()
        with self._lock:
            self._stop_servers_locked()


# ---------- QR ----------

def qr_matrix(link: str):
    try:
        import qrcode
    except ImportError:
        raise SystemExit("Не найдена библиотека qrcode. Выполните:  " + sys.executable + " -m pip install qrcode")
    q = qrcode.QRCode(error_correction=qrcode.constants.ERROR_CORRECT_M, border=3)
    q.add_data(link)
    q.make(fit=True)
    return q


def show_console(ctrl: ServerController) -> None:
    if ctrl.links:
        qr_matrix(ctrl.links[0][1]).print_ascii()
    else:
        print(ctrl.last_error or "Нет доступного адреса для QR.")
    sys.stdout.flush()


# ---------- Полноценное окно в стиле Neuro-Slider ----------

def run_gui(ctrl: ServerController, awake_info: str) -> None:
    import tkinter as tk
    from tkinter import filedialog

    if sys.platform == "win32":
        try:
            import ctypes
            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except Exception:
            pass

    root = tk.Tk()
    root.title("Secure Drop")
    try:
        base_res = getattr(sys, "_MEIPASS", APP_DIR)
        ico_path = os.path.join(base_res, "assets", "securedrop.ico")
        if os.path.isfile(ico_path):
            root.iconbitmap(ico_path)
    except Exception:
        pass
    scale = max(1.0, min(1.5, root.winfo_fpixels("1i") / 96.0))
    scr_w, scr_h = root.winfo_screenwidth(), root.winfo_screenheight()
    win_w = min(int(1040 * scale), int(scr_w * 0.90))
    win_h = min(int(640 * scale), int(scr_h * 0.88))
    root.minsize(min(int(900 * scale), scr_w - 40), min(int(580 * scale), scr_h - 60))
    root.geometry(f"{win_w}x{win_h}")

    sans = "Segoe UI" if sys.platform == "win32" else "TkDefaultFont"
    serif = "Palatino Linotype" if sys.platform == "win32" else "Georgia"
    mono = "Consolas" if sys.platform == "win32" else "Courier"

    speed_tracker = SlidingSpeedTracker(window_sec=4.0)

    state = {
        "theme_id": sd_theme.load_saved_theme(),
        "qr_visible": True,
        "qr_mode": "sd",            # "sd" = QR Secure Drop | "wifi" = QR Wi-Fi точки доступа
        "selected_ip": "",
        "seen_version": -1,
        "seen_paired": False,
        "dismissed_rx_seq": 0,
        "log_scroll": 0,
        "log_cache_key": None,
        "clip_preview": None,
        "clip_photo_ref": None,
        "hs_status": sd_hotspot.HotspotStatus(supported=(sys.platform == "win32"), active=False),
        "hs_busy": False,
        "hs_started_by_app": False,
        "hs_needs_redraw": False,
        "banner_text": "",
        "banner_kind": "info",
        "banner_until": 0.0,
    }

    stop_flag: list[int] = []
    old_sig = signal.signal(signal.SIGINT, lambda *a: stop_flag.append(1))

    def set_banner(text: str, kind: str = "info", ttl: float = 6.0) -> None:
        state["banner_text"] = text
        state["banner_kind"] = kind
        state["banner_until"] = time.time() + ttl

    def add_outbox_files() -> None:
        paths = filedialog.askopenfilenames(title="Выберите файлы для отправки на телефон")
        if not paths:
            return
        added = 0
        for src in paths:
            try:
                dst = unique_path(OUTBOX, os.path.basename(src))
                shutil.copy2(src, dst)
                added += 1
            except OSError as e:
                log_event("err", f"Не удалось скопировать {os.path.basename(src)}: {e}")
        if added:
            log_event("ok", f"В «отдать» добавлено файлов: {added}")
            set_banner(f"В папку «отдать» добавлено файлов: {added}", "ok")

    def copy_last_rx_item() -> None:
        with LOCK:
            kind = str(LAST_RX_ITEM.get("kind") or "")
            name = str(LAST_RX_ITEM.get("name") or "")
            path = str(LAST_RX_ITEM.get("path") or "")
            txt = str(LAST_RX_ITEM.get("text") or "")
        if not kind:
            return
        try:
            if kind == "text" and txt:
                root.clipboard_clear()
                root.clipboard_append(txt)
                root.update()
                set_banner(f"Текст из {name} скопирован в буфер обмена", "ok", 5.0)
                return
            if not path or not os.path.isfile(path):
                set_banner("Файл уже перемещен или удален", "err", 5.0)
                return
            target_path = path
            stripped = False
            if kind == "image":
                clip_dir = os.path.join(tempfile.gettempdir(), "securedrop_clip")
                os.makedirs(clip_dir, exist_ok=True)
                clean_dst = os.path.join(clip_dir, name)
                stripped = sd_clipboard.copy_clean_to_dest(path, clean_dst)
                target_path = clean_dst
            if sd_clipboard.copy_files_to_clipboard([target_path]):
                suffix = " (метаданные удалены)" if stripped else ""
                set_banner(f"Скопировано в буфер: {name}{suffix} - можно вставить через Ctrl+V", "ok", 6.0)
            else:
                root.clipboard_clear()
                root.clipboard_append(target_path)
                root.update()
                set_banner(f"Путь скопирован в буфер: {name}", "ok", 5.0)
        except Exception as e:
            set_banner(f"Не удалось скопировать в буфер: {e}", "err", 6.0)

    def dismiss_last_rx_item() -> None:
        with LOCK:
            state["dismissed_rx_seq"] = int(LAST_RX_ITEM.get("seq") or 0)  # type: ignore[arg-type]

    def _copy_path_clean_to_outbox(src: str) -> tuple[list[str], int]:
        """Copies file or folder into OUTBOX with image metadata stripped. Returns (created_paths, stripped_count)."""
        created: list[str] = []
        stripped = 0
        if os.path.isfile(src):
            dst = unique_path(OUTBOX, os.path.basename(src))
            if sd_clipboard.copy_clean_to_dest(src, dst):
                stripped += 1
            return [dst], stripped
        if os.path.isdir(src):
            base_dir = os.path.basename(os.path.normpath(src)) or "folder"
            for r, _, fns in os.walk(src):
                rel_dir = os.path.relpath(r, src)
                for fn in fns:
                    if len(created) >= 2000:
                        return created, stripped
                    full = os.path.join(r, fn)
                    if not os.path.isfile(full):
                        continue
                    sub = base_dir if rel_dir == "." else os.path.join(base_dir, rel_dir)
                    dst_dir = os.path.join(OUTBOX, sub)
                    os.makedirs(dst_dir, exist_ok=True)
                    dst = unique_path(dst_dir, fn)
                    if sd_clipboard.copy_clean_to_dest(full, dst):
                        stripped += 1
                    created.append(dst)
        return created, stripped

    def render_clip_preview() -> None:
        bar: tk.Frame | None = widgets.get("clip_prev_bar")  # type: ignore[assignment]
        if bar is None:
            return
        info = state.get("clip_preview")
        if not info:
            if bar.winfo_ismapped():
                bar.pack_forget()
            state["clip_photo_ref"] = None
            return
        thumb_lbl: tk.Label = widgets["clip_prev_thumb"]  # type: ignore[assignment]
        title_lbl: tk.Label = widgets["clip_prev_title"]  # type: ignore[assignment]
        sub_lbl: tk.Label = widgets["clip_prev_sub"]      # type: ignore[assignment]
        pal = sd_theme.THEMES[state["theme_id"]]

        photo = None
        tpath = info.get("thumb_path")
        if tpath and os.path.isfile(tpath) and tpath.lower().endswith((".png", ".gif")):
            try:
                raw_img = tk.PhotoImage(file=tpath)
                max_side = int(46 * scale)
                iw, ih = max(1, raw_img.width()), max(1, raw_img.height())
                factor = max(1, int(max(iw, ih) / max_side + 0.999))
                photo = raw_img.subsample(factor, factor) if factor > 1 else raw_img
            except Exception:
                photo = None
        state["clip_photo_ref"] = photo
        if photo is not None:
            thumb_lbl.configure(image=photo, text="", width=0, height=0)
        else:
            ico = {"image": "🖼", "files": "📁", "text": "💬"}.get(info.get("kind", ""), "📎")
            thumb_lbl.configure(image="", text=ico, fg=pal.accent_soft, font=(sans, 16))
        title_lbl.configure(text=info.get("title", ""))
        sub_lbl.configure(text=info.get("subtitle", ""))
        if not bar.winfo_ismapped():
            bar.pack(fill="x", pady=(int(8 * scale), 0))

    def dismiss_clip_preview() -> None:
        state["clip_preview"] = None
        render_clip_preview()

    def undo_clip_preview() -> None:
        info = state.get("clip_preview")
        if info:
            for p in info.get("created_files", []):
                try:
                    if os.path.isfile(p):
                        os.remove(p)
                except OSError:
                    pass
            set_banner("Вставленные файлы убраны из «отдать»", "info", 4.0)
        state["clip_preview"] = None
        render_clip_preview()

    def paste_from_clipboard(_ev=None) -> str | None:
        # Inside text input (e.g. Send Text dialog): let plain text paste normally,
        # but intercept copied files / images so Ctrl+V works for anything everywhere!
        in_text_input = False
        if _ev is not None:
            focused = root.focus_get()
            if focused is not None and focused.winfo_class() in ("Text", "Entry", "TEntry"):
                in_text_input = True
        try:
            payload = sd_clipboard.read_clipboard()
            if payload.kind == "empty" and sys.platform != "win32":
                try:
                    clip = root.clipboard_get()
                except Exception:
                    clip = ""
                if clip and clip.strip():
                    pths = sd_clipboard.parse_existing_paths_from_text(clip)
                    if pths:
                        payload = sd_clipboard.ClipboardPayload("files", pths)
                    else:
                        payload = sd_clipboard.ClipboardPayload("text", [], text=clip)

            if in_text_input and payload.kind in ("text", "empty"):
                return None

            if payload.kind == "files":
                all_created: list[str] = []
                total_stripped = 0
                for p in payload.paths:
                    try:
                        c_paths, s = _copy_path_clean_to_outbox(p)
                        all_created.extend(c_paths)
                        total_stripped += s
                    except OSError as e:
                        log_event("err", f"Не удалось скопировать {os.path.basename(p)}: {e}")
                if all_created:
                    tot_sz = sum(os.path.getsize(x) for x in all_created if os.path.isfile(x))
                    meta_note = " · без метаданных" if total_stripped else ""
                    path_preview = payload.paths[0] if len(payload.paths) == 1 else f"{payload.paths[0]} (+{len(payload.paths) - 1})"
                    if len(path_preview) > 74:
                        path_preview = "..." + path_preview[-71:]
                    thumb = next((x for x in all_created if x.lower().endswith((".png", ".gif"))), None)
                    state["clip_preview"] = {
                        "kind": "image" if (len(all_created) == 1 and sd_clipboard.is_image_filename(all_created[0])) else "files",
                        "title": f"Вставлено: {len(all_created)} ф. · {fmt_size(tot_sz)}{meta_note}",
                        "subtitle": path_preview,
                        "thumb_path": thumb,
                        "created_files": all_created,
                    }
                    render_clip_preview()
                    log_event("ok", f"В «отдать» из буфера: {len(all_created)} ф.{meta_note}")
                else:
                    set_banner("Не удалось добавить файлы из буфера", "err", 5.0)
            elif payload.kind == "image" and payload.image_bytes:
                stamp = time.strftime("%Y%m%d-%H%M%S")
                dst = unique_path(OUTBOX, f"clipboard-{stamp}{payload.image_ext}")
                with open(dst, "wb") as f:
                    f.write(payload.image_bytes)
                fname = os.path.basename(dst)
                state["clip_preview"] = {
                    "kind": "image",
                    "title": f"Фото из буфера · {fmt_size(len(payload.image_bytes))} · без метаданных",
                    "subtitle": fname,
                    "thumb_path": dst,
                    "created_files": [dst],
                }
                render_clip_preview()
                log_event("ok", f"Фото из буфера: {fname} ({fmt_size(len(payload.image_bytes))}, без метаданных)")
            elif payload.kind == "text" and payload.text.strip():
                content = payload.text.strip()
                stamp = time.strftime("%Y%m%d-%H%M%S")
                dst = unique_path(OUTBOX, f"text-{stamp}.txt")
                with open(dst, "w", encoding="utf-8", newline="\n") as f:
                    f.write(content)
                fname = os.path.basename(dst)
                one_line = " ".join(content.split())
                if len(one_line) > 72:
                    one_line = one_line[:72] + "..."
                state["clip_preview"] = {
                    "kind": "text",
                    "title": f"Текст из буфера · {len(content)} симв. ({fname})",
                    "subtitle": one_line,
                    "thumb_path": None,
                    "created_files": [dst],
                }
                render_clip_preview()
                log_event("ok", f"Текст из буфера: {fname} ({len(content)} симв.)")
            else:
                set_banner("Буфер обмена пуст", "info", 4.0)
        except Exception as e:
            log_event("err", f"Ошибка чтения буфера: {e}")
            set_banner(f"Ошибка буфера обмена: {e}", "err", 6.0)
        return "break" if _ev is not None else None

    def _on_ctrl_key(ev) -> str | None:
        # Handle Ctrl+V on both English and Russian keyboard layouts (VK_V = 86)
        if getattr(ev, "keycode", 0) == 86 or getattr(ev, "keysym", "").lower() in ("v", "cyrillic_em"):
            return paste_from_clipboard(ev)
        return None

    root.bind_all("<Control-KeyPress>", _on_ctrl_key)

    def submit_inline_input(_ev=None) -> str:
        entry: tk.Entry | None = widgets.get("quick_entry")  # type: ignore[assignment]
        if entry is None:
            return "break"
        raw = entry.get()
        if state.get("quick_placeholder_active") or not raw.strip():
            return "break"
        content = raw.strip()
        paths = sd_clipboard.parse_existing_paths_from_text(content)
        if paths:
            all_created: list[str] = []
            total_stripped = 0
            for p in paths:
                try:
                    c_paths, s = _copy_path_clean_to_outbox(p)
                    all_created.extend(c_paths)
                    total_stripped += s
                except OSError as e:
                    log_event("err", f"Не удалось скопировать {os.path.basename(p)}: {e}")
            if all_created:
                tot_sz = sum(os.path.getsize(x) for x in all_created if os.path.isfile(x))
                meta_note = " · без метаданных" if total_stripped else ""
                path_preview = paths[0] if len(paths) == 1 else f"{paths[0]} (+{len(paths) - 1})"
                if len(path_preview) > 74:
                    path_preview = "..." + path_preview[-71:]
                thumb = next((x for x in all_created if x.lower().endswith((".png", ".gif"))), None)
                state["clip_preview"] = {
                    "kind": "image" if (len(all_created) == 1 and sd_clipboard.is_image_filename(all_created[0])) else "files",
                    "title": f"Добавлено: {len(all_created)} ф. · {fmt_size(tot_sz)}{meta_note}",
                    "subtitle": path_preview,
                    "thumb_path": thumb,
                    "created_files": all_created,
                }
                render_clip_preview()
                log_event("ok", f"В «отдать» добавлено файлов: {len(all_created)}{meta_note}")
                entry.delete(0, "end")
            else:
                set_banner("Не удалось добавить файл по пути", "err", 5.0)
            return "break"

        stamp = time.strftime("%Y%m%d-%H%M%S")
        try:
            dst = unique_path(OUTBOX, f"text-{stamp}.txt")
            with open(dst, "w", encoding="utf-8", newline="\n") as f:
                f.write(content)
            fname = os.path.basename(dst)
            one_line = " ".join(content.split())
            if len(one_line) > 72:
                one_line = one_line[:72] + "..."
            state["clip_preview"] = {
                "kind": "text",
                "title": f"Текст готов · {len(content)} симв. ({fname})",
                "subtitle": one_line,
                "thumb_path": None,
                "created_files": [dst],
            }
            render_clip_preview()
            log_event("ok", f"Текст добавлен в «отдать»: {fname} ({len(content)} симв.)")
            entry.delete(0, "end")
        except OSError as e:
            log_event("err", f"Не удалось сохранить текст: {e}")
            set_banner(f"Ошибка сохранения текста: {e}", "err", 6.0)
        return "break"

    def open_about_dialog() -> None:
        pal = sd_theme.THEMES[state["theme_id"]]
        dlg = tk.Toplevel(root)
        dlg.title("О приложении")
        dlg.configure(bg=pal.bg)
        dlg.transient(root)
        dlg.grab_set()
        dw, dh = int(460 * scale), int(350 * scale)
        x = root.winfo_rootx() + max(20, (root.winfo_width() - dw) // 2)
        y = root.winfo_rooty() + max(20, (root.winfo_height() - dh) // 2)
        dlg.geometry(f"{dw}x{dh}+{x}+{y}")
        dlg.resizable(False, False)
        try:
            base_res = getattr(sys, "_MEIPASS", APP_DIR)
            ico_path = os.path.join(base_res, "assets", "securedrop.ico")
            if os.path.isfile(ico_path):
                dlg.iconbitmap(ico_path)
        except Exception:
            pass
        apply_win_titlebar(pal, dlg)
        dlg.after(40, lambda: apply_win_titlebar(pal, dlg))

        wrap = tk.Frame(dlg, bg=pal.bg, padx=int(18 * scale), pady=int(16 * scale))
        wrap.pack(fill="both", expand=True)

        hdr_row = tk.Frame(wrap, bg=pal.bg)
        hdr_row.pack(fill="x")
        tk.Label(hdr_row, text="Secure Drop", bg=pal.bg, fg=pal.text, font=(sans, 14, "bold")).pack(side="left")
        tk.Label(
            hdr_row, text="v2.5.0", bg=pal.accent_bg, fg=pal.accent_soft,
            font=(mono, 9, "bold"), padx=7, pady=2,
        ).pack(side="left", padx=(8, 0))

        tk.Label(
            wrap,
            text="Прямая передача файлов и буфера обмена по локальному Wi-Fi без облака и аккаунтов.",
            bg=pal.bg, fg=pal.text_muted, font=(sans, 9), justify="left", wraplength=int(420 * scale),
        ).pack(anchor="w", pady=(6, int(12 * scale)))

        spec_border = tk.Frame(wrap, bg=pal.border, padx=1, pady=1)
        spec_border.pack(fill="x")
        spec = tk.Frame(spec_border, bg=pal.surface, padx=int(12 * scale), pady=int(10 * scale))
        spec.pack(fill="x")

        net_addr = f"{', '.join(ctrl.active_ips)}:{ctrl.port}" if ctrl.active_ips else "нет сети"
        rows = [
            ("Обмен ключами", "ML-KEM-768 (FIPS 203) + X25519 + PSK"),
            ("Канал", "TLS 1.3 с пиннингом сертификата в QR"),
            ("Одноразовый QR", "Ключ стирается после подключения"),
            ("Проверка файлов", "AES-256-GCM · SHA-256 по блокам 512 КБ"),
            ("Приватность", "Ключи только в ОЗУ · очистка EXIF/GPS/C2PA"),
            ("Питание", awake_info),
            ("Локальный адрес", net_addr),
        ]
        for k, v in rows:
            r = tk.Frame(spec, bg=pal.surface)
            r.pack(fill="x", pady=int(2 * scale))
            tk.Label(r, text=k, bg=pal.surface, fg=pal.text_muted, font=(sans, 9), anchor="w").pack(side="left")
            tk.Label(r, text=v, bg=pal.surface, fg=pal.text, font=(sans, 9, "bold"), anchor="e").pack(side="right")

        btn_row = tk.Frame(wrap, bg=pal.bg)
        btn_row.pack(fill="x", pady=(int(14 * scale), 0))
        b_ok, _ = make_btn(btn_row, "Закрыть", dlg.destroy, "primary", pal)
        b_ok.pack(side="right")
        dlg.bind("<Escape>", lambda _e: dlg.destroy())

    def on_rotate_qr() -> None:
        ctrl.refresh(rotate_key=True, reason="Создан новый ключ и QR")
        if ctrl.last_error:
            set_banner(ctrl.last_error, "err", 10.0)
        else:
            set_banner("Новый QR создан, старое подключение сброшено.", "ok", 7.0)

    def on_toggle_qr() -> None:
        state["qr_visible"] = not state["qr_visible"]
        redraw_qr()

    def on_set_qr_mode(mode: str) -> None:
        state["qr_mode"] = mode
        state["qr_visible"] = True
        redraw_qr()

    def on_toggle_hotspot() -> None:
        if state["hs_busy"]:
            return
        want_on = not state["hs_status"].active
        state["hs_busy"] = True
        set_banner(
            "Включаю раздачу Wi-Fi (интернет на ПК сохранится)..." if want_on
            else "Выключаю раздачу Wi-Fi...",
            "info", 20.0,
        )
        state["hs_needs_redraw"] = True

        def worker() -> None:
            if want_on:
                st = sd_hotspot.start_hotspot()
                if st.active:
                    state["hs_started_by_app"] = True
                    # Ждём появления 192.168.137.1, чтобы сразу перепривязать сервер на точку доступа
                    for _ in range(12):
                        if any(ip.startswith("192.168.137.") for ip in pick_ips()):
                            break
                        time.sleep(0.35)
                    ctrl.refresh(rotate_key=True, reason="Точка доступа включена")
                    state["selected_ip"] = next(
                        (ip for ip in ctrl.active_ips if ip.startswith("192.168.137.")),
                        ctrl.active_ips[0] if ctrl.active_ips else "",
                    )
                    log_event("net", f"Раздача Wi-Fi ВКЛ: {st.ssid} ({sd_hotspot.band_label(st.band)})")
                    set_banner(
                        f"Раздача включена ({st.ssid} · {sd_hotspot.band_label(st.band)}). "
                        f"Сначала отсканируйте «QR Wi-Fi», затем «QR Secure Drop».",
                        "ok", 14.0,
                    )
                else:
                    log_event("err", st.error or "Не удалось запустить точку доступа")
                    set_banner(st.error or "Не удалось запустить точку доступа", "err", 12.0)
            else:
                st = sd_hotspot.stop_hotspot()
                state["hs_started_by_app"] = False
                state["qr_mode"] = "sd"
                time.sleep(0.5)
                ctrl.refresh(rotate_key=False, reason="Точка доступа выключена")
                log_event("net", "Раздача Wi-Fi выключена")
                set_banner("Точка доступа выключена", "info", 5.0)
            state["hs_status"] = st
            state["hs_busy"] = False
            state["hs_needs_redraw"] = True

        threading.Thread(target=worker, daemon=True).start()

    # Фоновая проверка текущего статуса точки доступа при старте окна
    if sys.platform == "win32":
        def _init_hs() -> None:
            st = sd_hotspot.get_status()
            state["hs_status"] = st
            state["hs_needs_redraw"] = True
        threading.Thread(target=_init_hs, daemon=True).start()

    def on_select_theme(tid: str) -> None:
        state["theme_id"] = tid
        sd_theme.save_theme(tid)
        rebuild_ui()

    def draw_brand_badge(cv: tk.Canvas, pal: sd_theme.ThemePalette) -> None:
        cv.delete("all")
        s = int(34 * scale)
        cv.configure(width=s, height=s, bg=pal.surface)
        r = int(8 * scale)
        c1 = "#21897C" if pal.id == "journey" else "#D84A26"
        # Rounded squircle
        cv.create_oval(0, 0, 2 * r, 2 * r, fill=c1, outline="")
        cv.create_oval(s - 2 * r, 0, s, 2 * r, fill=c1, outline="")
        cv.create_oval(0, s - 2 * r, 2 * r, s, fill=c1, outline="")
        cv.create_oval(s - 2 * r, s - 2 * r, s, s, fill=c1, outline="")
        cv.create_rectangle(r, 0, s - r, s, fill=c1, outline="")
        cv.create_rectangle(0, r, s, s - r, fill=c1, outline="")
        # Bold bidirectional transfer arrows matching securedrop.ico
        lw = max(2, int(3.2 * scale))
        ah = int(4.6 * scale)
        x_l, x_r = int(8 * scale), int(25 * scale)
        y_top, y_bot = int(12.5 * scale), int(21.5 * scale)
        cv.create_line(x_l, y_top, x_r, y_top, fill="#FFFFFF", width=lw, capstyle="round")
        cv.create_line(x_r - ah, y_top - ah, x_r, y_top, x_r - ah, y_top + ah, fill="#FFFFFF", width=lw, capstyle="round", joinstyle="round")
        c2 = "#F0D080" if pal.id == "journey" else "#FFE0D6"
        x_l2, x_r2 = int(9 * scale), int(26 * scale)
        cv.create_line(x_r2, y_bot, x_l2, y_bot, fill=c2, width=lw, capstyle="round")
        cv.create_line(x_l2 + ah, y_bot - ah, x_l2, y_bot, x_l2 + ah, y_bot + ah, fill=c2, width=lw, capstyle="round", joinstyle="round")

    widgets: dict[str, tk.Widget] = {}

    def make_btn(parent, text: str, cmd, kind: str = "idle", pal: sd_theme.ThemePalette | None = None):
        p = pal or sd_theme.THEMES[state["theme_id"]]
        if kind == "primary":
            bg, fg, abg, bd = p.accent, "#FFFFFF", p.accent_hover, p.accent
        elif kind == "active":
            bg, fg, abg, bd = p.accent_bg, p.accent_soft, p.raised, p.accent
        else:
            bg, fg, abg, bd = p.raised, p.text, p.panel, p.border
        outer = tk.Frame(parent, bg=bd, padx=1, pady=1)
        btn = tk.Button(
            outer, text=text, command=cmd, bg=bg, fg=fg,
            activebackground=abg, activeforeground=fg,
            relief="flat", bd=0, padx=int(8 * scale), pady=int(4 * scale),
            font=(sans, 10, "bold" if kind == "primary" else "normal"),
            cursor="hand2",
        )
        btn.pack(fill="both", expand=True)
        return outer, btn

    def _blend_hex(fg_hex: str, bg_hex: str, alpha: float) -> str:
        a = max(0.0, min(1.0, alpha))
        f = fg_hex.lstrip("#")
        b = bg_hex.lstrip("#")
        r = int(int(f[0:2], 16) * a + int(b[0:2], 16) * (1.0 - a))
        g = int(int(f[2:4], 16) * a + int(b[2:4], 16) * (1.0 - a))
        bl = int(int(f[4:6], 16) * a + int(b[4:6], 16) * (1.0 - a))
        return f"#{r:02x}{g:02x}{bl:02x}"

    def _rotated_ellipse_pts(cx: float, cy: float, rx: float, ry: float, deg: float, steps: int = 12) -> list[float]:
        import math
        rad = math.radians(deg)
        ca, sa = math.cos(rad), math.sin(rad)
        pts: list[float] = []
        for i in range(steps):
            t = 2.0 * math.pi * i / steps
            px = rx * math.cos(t)
            py = ry * math.sin(t)
            pts.append(cx + px * ca - py * sa)
            pts.append(cy + px * sa + py * ca)
        return pts

    def draw_journey_flowers(cv: tk.Canvas, pal: sd_theme.ThemePalette, bg_hex: str | None = None, alpha_mult: float = 0.55) -> None:
        """Рисует полупрозрачные цветы темы «Странствие» (journey-flowers) на фоне правого нижнего угла."""
        import math
        w = max(1, cv.winfo_width())
        h = max(1, cv.winfo_height())
        if w < 120 or h < 60:
            return
        bg = bg_hex or pal.bg

        # Delicate night-sky stars across the lower/right background
        stars = [
            (0.14, 0.78, 1.3, pal.text, 0.20),
            (0.27, 0.88, 1.6, pal.gold, 0.30),
            (0.39, 0.72, 1.2, pal.accent_soft, 0.25),
            (0.52, 0.84, 1.5, pal.gold, 0.28),
            (0.66, 0.62, 1.2, pal.text, 0.22),
            (0.79, 0.44, 1.5, pal.accent_soft, 0.24),
            (0.91, 0.34, 1.3, pal.gold, 0.26),
        ]
        for fx, fy, r, col, al in stars:
            sx, sy = w * fx, h * fy
            rr = r * scale
            cv.create_oval(sx - rr, sy - rr, sx + rr, sy + rr, fill=_blend_hex(col, bg, al), outline="")

        # Faithful 520x260 journey-flowers.svg anchored cleanly to bottom-right
        src_w, src_h = 520.0, 260.0
        target_w = min(w * 0.78, 430.0 * scale)
        target_h = min(h * 0.82, 215.0 * scale)
        sc = min(target_w / src_w, target_h / src_h)
        ox = w - src_w * sc
        oy = h - src_h * sc

        def tx(x: float) -> float:
            return ox + x * sc

        def ty(y: float) -> float:
            return oy + y * sc

        def fade(x: float, base_alpha: float = 0.55) -> float:
            t = max(0.0, min(1.0, x / 290.0))
            return base_alpha * alpha_mult * t

        # Curved teal stems (#2f8f7f)
        stems = [
            (96, 260, 95, 232, 100, 204),
            (150, 260, 152, 230, 152, 198),
            (204, 260, 204, 234, 206, 210),
            (252, 260, 255, 222, 256, 176),
            (300, 260, 302, 232, 304, 206),
            (344, 260, 345, 220, 346, 168),
            (392, 260, 392, 228, 394, 196),
            (436, 260, 439, 212, 440, 150),
            (480, 260, 480, 224, 482, 186),
        ]
        sw = max(1.2, 1.6 * sc)
        for x0, y0, x1, y1, x2, y2 in stems:
            c = _blend_hex("#2f8f7f", bg, fade(x2, 0.72))
            cv.create_line(tx(x0), ty(y0), tx(x1), ty(y1), tx(x2), ty(y2), smooth=True, fill=c, width=sw, capstyle="round")

        # Delicate side leaves
        leaves = [
            (252, 226, 240, 220, 234, 208),
            (346, 220, 360, 214, 364, 200),
            (440, 214, 426, 206, 422, 192),
            (152, 232, 162, 228, 166, 218),
        ]
        for x0, y0, x1, y1, x2, y2 in leaves:
            c = _blend_hex("#2f8f7f", bg, fade(x0, 0.62))
            cv.create_line(tx(x0), ty(y0), tx(x1), ty(y1), tx(x2), ty(y2), smooth=True, fill=c, width=max(1.0, 1.3 * sc), capstyle="round")

        # 9 five-petal periwinkle flowers (#6f9df2) with golden centers (#e2be70)
        flowers = [
            (100, 204, 10, 1.00),
            (152, 198, -14, 1.15),
            (206, 210, 30, 1.00),
            (256, 176, 0, 1.30),
            (304, 206, -20, 1.00),
            (346, 168, 18, 1.40),
            (394, 196, -8, 1.10),
            (440, 150, 24, 1.50),
            (482, 186, -26, 1.20),
        ]
        for fx, fy, base_rot, fsc in flowers:
            al = fade(fx, 0.66)
            petal_col = _blend_hex("#6f9df2", bg, al)
            center_col = _blend_hex("#e2be70", bg, min(0.72, al * 1.35))
            cx, cy = tx(fx), ty(fy)
            prx = 5.2 * fsc * sc
            pry = 8.0 * fsc * sc
            dist = 9.0 * fsc * sc
            for k in range(5):
                ang = base_rot + k * 72.0
                rad = math.radians(ang)
                px = cx + math.sin(rad) * dist
                py = cy - math.cos(rad) * dist
                pts = _rotated_ellipse_pts(px, py, prx, pry, ang, steps=10)
                cv.create_polygon(pts, fill=petal_col, outline="")
            cr = 3.2 * fsc * sc
            cv.create_oval(cx - cr, cy - cr, cx + cr, cy + cr, fill=center_col, outline="")

        # 4 drifting petals (#8fb4f7)
        drifting = [
            (318, 112, 3.0, 5.0, 40),
            (402, 84, 3.0, 5.0, -30),
            (470, 104, 2.6, 4.4, 65),
            (226, 140, 2.6, 4.4, -55),
        ]
        for dx, dy, rx, ry, rot in drifting:
            col = _blend_hex("#8fb4f7", bg, fade(dx, 0.56))
            pts = _rotated_ellipse_pts(tx(dx), ty(dy), rx * sc, ry * sc, rot, steps=10)
            cv.create_polygon(pts, fill=col, outline="")

    def _hex_to_colorref(hex_col: str) -> int:
        h = hex_col.lstrip("#")
        r, g, b = int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
        return (b << 16) | (g << 8) | r

    def apply_win_titlebar(pal: sd_theme.ThemePalette, win=None) -> None:
        """Красит системный заголовок окна Windows 10/11 (с крестиком) строго в цвет активной темы."""
        if sys.platform != "win32":
            return
        try:
            import ctypes
            from ctypes import wintypes

            target = win or root
            target.update_idletasks()
            user32 = ctypes.windll.user32
            user32.GetParent.argtypes = [wintypes.HWND]
            user32.GetParent.restype = wintypes.HWND
            wid = target.winfo_id()
            hwnd = user32.GetParent(wid) or wid

            dwm = ctypes.windll.dwmapi
            dwm.DwmSetWindowAttribute.argtypes = [
                wintypes.HWND,
                wintypes.DWORD,
                ctypes.c_void_p,
                wintypes.DWORD,
            ]
            dwm.DwmSetWindowAttribute.restype = ctypes.c_long

            dark = ctypes.c_int(1 if pal.is_dark else 0)
            for attr in (20, 19):  # DWMWA_USE_IMMERSIVE_DARK_MODE (Win11 / Win10 1903+)
                dwm.DwmSetWindowAttribute(hwnd, attr, ctypes.byref(dark), ctypes.sizeof(dark))

            cap = ctypes.c_uint32(_hex_to_colorref(pal.surface))
            txt = ctypes.c_uint32(_hex_to_colorref(pal.text))
            brd = ctypes.c_uint32(_hex_to_colorref(pal.border))
            dwm.DwmSetWindowAttribute(hwnd, 35, ctypes.byref(cap), ctypes.sizeof(cap))  # DWMWA_CAPTION_COLOR
            dwm.DwmSetWindowAttribute(hwnd, 36, ctypes.byref(txt), ctypes.sizeof(txt))  # DWMWA_TEXT_COLOR
            dwm.DwmSetWindowAttribute(hwnd, 34, ctypes.byref(brd), ctypes.sizeof(brd))  # DWMWA_BORDER_COLOR
        except Exception:
            pass

    def rebuild_ui() -> None:
        for ch in root.winfo_children():
            ch.destroy()
        widgets.clear()
        pal = sd_theme.THEMES[state["theme_id"]]
        root.configure(bg=pal.bg)
        apply_win_titlebar(pal)
        root.after(40, lambda p=pal: apply_win_titlebar(p))

        pad_out = int(16 * scale)
        card_gap = int(12 * scale)
        card_pad = int(14 * scale)
        elem_gap = int(8 * scale)

        # ---- Fixed Top Header Bar (56px Neuro-Slider geometry) ----
        hdr = tk.Frame(root, bg=pal.surface, height=int(56 * scale))
        hdr.pack(fill="x", side="top")
        hdr.pack_propagate(False)
        tk.Frame(root, bg=pal.border, height=1).pack(fill="x", side="top")

        # Pack right toolbar FIRST so action buttons & theme swatches never clip off-screen
        right_hdr = tk.Frame(hdr, bg=pal.surface)
        right_hdr.pack(side="right", padx=(elem_gap, pad_out), pady=int(9 * scale))

        if sys.platform == "win32":
            hs = state["hs_status"]
            hs_kind = "active" if hs.active else "idle"
            hs_text = "⏳ Точка..." if state["hs_busy"] else ("📡 Раздача: ВКЛ" if hs.active else "📡 Раздать Wi-Fi")
            b_hs, btn_hs = make_btn(right_hdr, hs_text, on_toggle_hotspot, hs_kind, pal)
            b_hs.pack(side="left", padx=int(3 * scale))
            widgets["btn_hs"] = btn_hs
            widgets["b_hs"] = b_hs

        b_rot, _ = make_btn(right_hdr, "⟳ Новый QR", on_rotate_qr, "idle", pal)
        b_rot.pack(side="left", padx=int(3 * scale))
        b_out, _ = make_btn(right_hdr, "📁 Принятые", lambda: open_folder(RECEIVED), "idle", pal)
        b_out.pack(side="left", padx=int(3 * scale))
        b_box, _ = make_btn(right_hdr, "📤 Отдать", lambda: open_folder(OUTBOX), "idle", pal)
        b_box.pack(side="left", padx=int(3 * scale))
        b_info, _ = make_btn(right_hdr, "ⓘ", open_about_dialog, "idle", pal)
        b_info.pack(side="left", padx=int(3 * scale))

        # Compact Theme Swatch Pills (saves ~260px so header never clips at 125-150% DPI)
        tk.Frame(right_hdr, bg=pal.border, width=1, height=int(22 * scale)).pack(side="left", padx=int(6 * scale))
        theme_bar = tk.Frame(right_hdr, bg=pal.surface)
        theme_bar.pack(side="left")
        for tid in sd_theme.THEME_ORDER:
            tp = sd_theme.THEMES[tid]
            active = tid == pal.id
            outer = tk.Frame(theme_bar, bg=pal.accent if active else pal.border, padx=1, pady=1)
            outer.pack(side="left", padx=2)
            inner = tk.Frame(outer, bg=pal.accent_bg if active else pal.raised, padx=4, pady=4, cursor="hand2")
            inner.pack()
            sw_row = tk.Frame(inner, bg=inner["bg"])
            sw_row.pack(side="left")
            for sw in tp.swatches:
                f_sw = tk.Frame(sw_row, bg=sw, width=max(4, int(4 * scale)), height=max(14, int(14 * scale)))
                f_sw.pack(side="left")
                f_sw.bind("<Button-1>", lambda _e, x=tid: on_select_theme(x))
            for w in (outer, inner, sw_row):
                w.bind("<Button-1>", lambda _e, x=tid: on_select_theme(x))

        left_hdr = tk.Frame(hdr, bg=pal.surface)
        left_hdr.pack(side="left", padx=(pad_out, elem_gap), pady=int(8 * scale))

        badge = tk.Canvas(left_hdr, highlightthickness=0, bd=0, bg=pal.surface)
        badge.pack(side="left", padx=(0, int(10 * scale)))
        draw_brand_badge(badge, pal)

        title_box = tk.Frame(left_hdr, bg=pal.surface)
        title_box.pack(side="left")
        t_font = (serif, 15, "bold") if pal.id == "journey" else (sans, 14, "bold")
        tk.Label(title_box, text="Secure Drop", bg=pal.surface, fg=pal.text, font=t_font).pack(anchor="w")
        if pal.id == "journey":
            line_cv = tk.Canvas(title_box, width=int(124 * scale), height=2, bg=pal.surface, highlightthickness=0)
            line_cv.pack(anchor="w")
            line_cv.create_line(0, 1, int(88 * scale), 1, fill=pal.gold, width=1)
            line_cv.create_line(int(88 * scale), 1, int(124 * scale), 1, fill=pal.border, width=1)

        # ---- Status Banner (packed dynamically ONLY when active so margins stay symmetric) ----
        banner_frame = tk.Frame(root, bg=pal.bg)
        banner_lbl = tk.Label(
            banner_frame, text="", bg=pal.panel, fg=pal.text,
            font=(sans, 10), padx=card_pad, pady=elem_gap, anchor="w", justify="left",
        )
        banner_lbl.pack(fill="x")
        widgets["banner_frame"] = banner_frame
        widgets["banner_lbl"] = banner_lbl

        # ---- Main Two-Column Content (strictly equal margins & gaps across all cards) ----
        body = tk.Frame(root, bg=pal.bg)
        body.pack(fill="both", expand=True, padx=pad_out, pady=pad_out)
        widgets["body"] = body
        widgets["pad_out"] = pad_out

        # Left Column: QR Card
        left_border = tk.Frame(body, bg=pal.border, padx=1, pady=1)
        left_border.pack(side="left", fill="y", padx=(0, card_gap))
        left_card = tk.Frame(left_border, bg=pal.surface, padx=card_pad, pady=card_pad)
        left_card.pack(fill="both", expand=True)

        tk.Label(
            left_card, text="Подключение", bg=pal.surface, fg=pal.text,
            font=(sans, 11, "bold"),
        ).pack(anchor="w")
        tk.Label(
            left_card, text="Отсканируйте QR в приложении на телефоне",
            bg=pal.surface, fg=pal.text_muted, font=(sans, 9),
        ).pack(anchor="w", pady=(2, int(10 * scale)))

        # Переключатель QR: Secure Drop <-> Wi-Fi (появляется когда активна раздача с ноута)
        qr_tabs_frame = tk.Frame(left_card, bg=pal.surface)
        qr_tabs_frame.pack(fill="x")
        widgets["qr_tabs_frame"] = qr_tabs_frame

        qr_size = int(224 * scale)
        qr_wrap = tk.Frame(left_card, bg="#FFFFFF", padx=elem_gap, pady=elem_gap)
        qr_wrap.pack(pady=(elem_gap, elem_gap))
        qr_cv = tk.Canvas(qr_wrap, width=qr_size, height=qr_size, bg="#FFFFFF", highlightthickness=0)
        qr_cv.pack()
        widgets["qr_cv"] = qr_cv
        widgets["qr_size"] = qr_size

        ip_frame = tk.Frame(left_card, bg=pal.surface)
        ip_frame.pack(fill="x")
        widgets["ip_frame"] = ip_frame

        qr_actions = tk.Frame(left_card, bg=pal.surface)
        qr_actions.pack(fill="x", pady=(elem_gap, 0))
        b_toggle, btn_toggle = make_btn(qr_actions, "Скрыть QR", on_toggle_qr, "idle", pal)
        b_toggle.pack(side="left", fill="x", expand=True)
        widgets["btn_toggle"] = btn_toggle

        # Right Column: Live Transfers + Outbox + Session Events
        right_col = tk.Frame(body, bg=pal.bg)
        right_col.pack(side="left", fill="both", expand=True)

        # Card 1: Active Transfer Status
        act_border = tk.Frame(right_col, bg=pal.border, padx=1, pady=1)
        act_border.pack(fill="x", pady=(0, card_gap))
        act_card = tk.Frame(act_border, bg=pal.surface, padx=card_pad, pady=card_pad)
        act_card.pack(fill="x")

        act_hdr = tk.Frame(act_card, bg=pal.surface)
        act_hdr.pack(fill="x")
        net_pill = tk.Label(act_hdr, text="", bg=pal.ok_bg, fg=pal.ok, font=(sans, 9, "bold"), padx=elem_gap, pady=2)
        net_pill.pack(side="right")
        tk.Label(act_hdr, text="Передача", bg=pal.surface, fg=pal.text, font=(sans, 11, "bold")).pack(side="left")
        widgets["net_pill"] = net_pill

        act_detail = tk.Label(
            act_card, text="Ожидание подключения телефона...", bg=pal.surface, fg=pal.text_muted,
            font=(sans, 10), anchor="w", justify="left",
        )
        act_detail.pack(fill="x", pady=(elem_gap, elem_gap))
        widgets["act_detail"] = act_detail

        prog_cv = tk.Canvas(act_card, height=int(8 * scale), bg=pal.deep, highlightthickness=0)
        prog_cv.pack(fill="x")
        widgets["prog_cv"] = prog_cv

        # Optional 1-click bar when text/photo/file arrives from phone
        rx_text_bar = tk.Frame(act_card, bg=pal.accent_bg, padx=int(10 * scale), pady=elem_gap)
        b_rx_close, _ = make_btn(rx_text_bar, "✕", dismiss_last_rx_item, "idle", pal)
        b_rx_close.pack(side="right")
        b_rx_copy, _ = make_btn(rx_text_bar, "📋 В буфер", copy_last_rx_item, "primary", pal)
        b_rx_copy.pack(side="right", padx=(0, elem_gap))
        rx_text_lbl = tk.Label(
            rx_text_bar, text="", bg=pal.accent_bg, fg=pal.text, font=(sans, 9), anchor="w", justify="left",
        )
        rx_text_lbl.pack(side="left", fill="x", expand=True, padx=(0, elem_gap))
        widgets["rx_text_bar"] = rx_text_bar
        widgets["rx_text_lbl"] = rx_text_lbl

        # Card 2: Outbox («отдать») Quick Actions
        out_border = tk.Frame(right_col, bg=pal.border, padx=1, pady=1)
        out_border.pack(fill="x", pady=(0, card_gap))
        out_card = tk.Frame(out_border, bg=pal.surface, padx=card_pad, pady=card_pad)
        out_card.pack(fill="x")

        out_row = tk.Frame(out_card, bg=pal.surface)
        out_row.pack(fill="x")
        # Pack buttons FIRST so they are never pushed off-screen on narrower windows
        b_add, _ = make_btn(out_row, "+ Файлы", add_outbox_files, "primary", pal)
        b_add.pack(side="right")
        out_info = tk.Frame(out_row, bg=pal.surface)
        out_info.pack(side="left", fill="x", expand=True, padx=(0, elem_gap))
        tk.Label(out_info, text="Отдать на телефон", bg=pal.surface, fg=pal.text, font=(sans, 11, "bold")).pack(anchor="w")
        out_sub = tk.Label(out_info, text="", bg=pal.surface, fg=pal.text_muted, font=(sans, 9), anchor="w")
        out_sub.pack(anchor="w", fill="x")
        widgets["out_sub"] = out_sub

        # Inline input row (type/paste manually) + 1-click "Вставить" (pastes latest clipboard item)
        paste_row = tk.Frame(out_card, bg=pal.surface)
        paste_row.pack(fill="x", pady=(int(10 * scale), 0))
        b_paste, _ = make_btn(paste_row, "📋 Вставить", lambda: paste_from_clipboard(None), "idle", pal)
        b_paste.pack(side="right")
        b_send_txt, _ = make_btn(paste_row, "Добавить", submit_inline_input, "idle", pal)
        b_send_txt.pack(side="right", padx=(0, elem_gap))

        entry_border = tk.Frame(paste_row, bg=pal.border, padx=1, pady=1)
        entry_border.pack(side="left", fill="both", expand=True, padx=(0, elem_gap))
        entry_inner = tk.Frame(entry_border, bg=pal.deep, padx=int(10 * scale), pady=int(5 * scale))
        entry_inner.pack(fill="both", expand=True)
        quick_entry = tk.Entry(
            entry_inner, bg=pal.deep, fg=pal.text_hint, insertbackground=pal.accent,
            font=(sans, 10), relief="flat", bd=0, highlightthickness=0,
        )
        quick_entry.pack(fill="both", expand=True)
        placeholder_txt = "Текст, ссылка или путь (Enter)..."
        quick_entry.insert(0, placeholder_txt)
        state["quick_placeholder_active"] = True

        def _on_q_focus_in(_e) -> None:
            if state.get("quick_placeholder_active"):
                quick_entry.delete(0, "end")
                quick_entry.configure(fg=pal.text)
                state["quick_placeholder_active"] = False

        def _on_q_focus_out(_e) -> None:
            if not quick_entry.get().strip():
                quick_entry.delete(0, "end")
                quick_entry.insert(0, placeholder_txt)
                quick_entry.configure(fg=pal.text_hint)
                state["quick_placeholder_active"] = True

        quick_entry.bind("<FocusIn>", _on_q_focus_in)
        quick_entry.bind("<FocusOut>", _on_q_focus_out)
        quick_entry.bind("<Return>", submit_inline_input)
        widgets["quick_entry"] = quick_entry

        # Inline preview strip shown right after Ctrl+V paste (thumbnail / file count + path / text)
        clip_prev_bar = tk.Frame(out_card, bg=pal.raised, padx=int(10 * scale), pady=elem_gap)
        b_cp_close, _ = make_btn(clip_prev_bar, "✕", dismiss_clip_preview, "idle", pal)
        b_cp_close.pack(side="right")
        b_cp_undo, _ = make_btn(clip_prev_bar, "Убрать", undo_clip_preview, "idle", pal)
        b_cp_undo.pack(side="right", padx=(0, elem_gap))
        clip_prev_thumb = tk.Label(clip_prev_bar, bg=pal.raised, fg=pal.accent_soft)
        clip_prev_thumb.pack(side="left", padx=(0, elem_gap))
        clip_prev_txt = tk.Frame(clip_prev_bar, bg=pal.raised)
        clip_prev_txt.pack(side="left", fill="x", expand=True, padx=(0, elem_gap))
        clip_prev_title = tk.Label(clip_prev_txt, text="", bg=pal.raised, fg=pal.text, font=(sans, 9, "bold"), anchor="w")
        clip_prev_title.pack(anchor="w", fill="x")
        clip_prev_sub = tk.Label(clip_prev_txt, text="", bg=pal.raised, fg=pal.text_muted, font=(mono, 8), anchor="w")
        clip_prev_sub.pack(anchor="w", fill="x")
        widgets["clip_prev_bar"] = clip_prev_bar
        widgets["clip_prev_thumb"] = clip_prev_thumb
        widgets["clip_prev_title"] = clip_prev_title
        widgets["clip_prev_sub"] = clip_prev_sub
        render_clip_preview()

        # Card 3: Live Session Log (RAM-only)
        log_border = tk.Frame(right_col, bg=pal.border, padx=1, pady=1)
        log_border.pack(fill="both", expand=True)
        log_card = tk.Frame(log_border, bg=pal.surface, padx=card_pad, pady=card_pad)
        log_card.pack(fill="both", expand=True)

        log_hdr = tk.Frame(log_card, bg=pal.surface)
        log_hdr.pack(fill="x", pady=(0, elem_gap))
        tk.Label(log_hdr, text="События", bg=pal.surface, fg=pal.text, font=(sans, 11, "bold")).pack(side="left")

        log_cv = tk.Canvas(
            log_card, bg=pal.deep, bd=0,
            highlightthickness=1, highlightbackground=pal.border, highlightcolor=pal.border,
        )
        log_cv.pack(fill="both", expand=True)
        widgets["log_cv"] = log_cv
        state["log_scroll"] = 0
        state["log_cache_key"] = None

        def on_log_wheel(ev) -> None:
            delta = -1 if ev.delta > 0 else 1
            state["log_scroll"] = max(0, int(state["log_scroll"]) + delta * int(28 * scale))
            state["log_cache_key"] = None
            redraw_log(force=True)

        log_cv.bind("<MouseWheel>", on_log_wheel)
        log_cv.bind("<Configure>", lambda _e: redraw_log(force=True))

        state["seen_version"] = -1
        redraw_qr()
        refresh_dynamic()

    def redraw_log(force: bool = False) -> None:
        log_cv: tk.Canvas | None = widgets.get("log_cv")  # type: ignore[assignment]
        if log_cv is None:
            return
        pal = sd_theme.THEMES[state["theme_id"]]
        w = max(1, log_cv.winfo_width())
        h = max(1, log_cv.winfo_height())
        if w < 40 or h < 24:
            return
        with EVENTS_LOCK:
            snap = list(EVENTS)[:40]
        key = (pal.id, w, h, int(state["log_scroll"]), tuple(snap))
        if not force and state["log_cache_key"] == key:
            return
        state["log_cache_key"] = key

        log_cv.delete("all")
        # Layer 1: translucent Journey flowers glowing softly through the dark log background
        if pal.id == "journey":
            draw_journey_flowers(log_cv, pal, bg_hex=pal.deep, alpha_mult=0.52)

        # Layer 2: crisp session event lines on top
        lvl_colors = {
            "ok": pal.ok,
            "dup": pal.accent_soft,
            "warn": pal.warn,
            "err": pal.err,
            "net": pal.accent_soft,
            "info": pal.text_muted,
        }
        pad_x = int(10 * scale)
        pad_y = int(8 * scale)
        gap_y = int(4 * scale)
        max_w = max(120, w - pad_x * 2)
        scroll_y = int(state["log_scroll"])

        if not snap:
            log_cv.create_text(
                pad_x, pad_y, anchor="nw",
                text="События сеанса появятся здесь.",
                fill=pal.text_muted, font=(mono, 9), width=max_w,
            )
            return

        y = pad_y - scroll_y
        total_h = pad_y
        for ts, lvl, text in snap:
            icon = {"ok": "✓", "dup": "⧉", "warn": "⚠", "err": "✗", "net": "↻", "info": "·"}.get(lvl, "·")
            col = lvl_colors.get(lvl, pal.text_secondary)
            item = log_cv.create_text(
                pad_x, y, anchor="nw",
                text=f"[{ts}] {icon} {text}",
                fill=col, font=(mono, 9), width=max_w,
            )
            bb = log_cv.bbox(item)
            lh = (bb[3] - bb[1]) if bb else int(16 * scale)
            y += lh + gap_y
            total_h += lh + gap_y
        max_scroll = max(0, total_h + pad_y - h)
        if scroll_y > max_scroll:
            state["log_scroll"] = max_scroll
            state["log_cache_key"] = None
            redraw_log(force=True)

    def redraw_qr() -> None:
        pal = sd_theme.THEMES[state["theme_id"]]
        qr_cv: tk.Canvas = widgets["qr_cv"]  # type: ignore[assignment]
        qr_size: int = widgets["qr_size"]    # type: ignore[assignment]
        btn_toggle: tk.Button = widgets["btn_toggle"]  # type: ignore[assignment]
        ip_frame: tk.Frame = widgets["ip_frame"]       # type: ignore[assignment]
        qr_tabs_frame: tk.Frame = widgets["qr_tabs_frame"]  # type: ignore[assignment]

        paired, paired_ip = ctrl.session_manager.status()
        hs: sd_hotspot.HotspotStatus = state["hs_status"]

        for ch in ip_frame.winfo_children():
            ch.destroy()
        for ch in qr_tabs_frame.winfo_children():
            ch.destroy()

        # Обновляем подпись кнопки раздачи в шапке
        if "btn_hs" in widgets:
            btn_hs: tk.Button = widgets["btn_hs"]  # type: ignore[assignment]
            b_hs: tk.Frame = widgets["b_hs"]       # type: ignore[assignment]
            if state["hs_busy"]:
                btn_hs.configure(text="⏳ Точка…", bg=pal.raised, fg=pal.text_muted)
                b_hs.configure(bg=pal.border)
            elif hs.active:
                btn_hs.configure(text="📡 Раздача: ВКЛ", bg=pal.accent_bg, fg=pal.accent_soft)
                b_hs.configure(bg=pal.accent)
            else:
                btn_hs.configure(text="📡 Раздать Wi-Fi", bg=pal.raised, fg=pal.text)
                b_hs.configure(bg=pal.border)

        if hs.active:
            tab_sd, _ = make_btn(
                qr_tabs_frame, "🔐 QR Secure Drop",
                lambda: on_set_qr_mode("sd"),
                "active" if state["qr_mode"] == "sd" else "idle", pal,
            )
            tab_sd.pack(side="left", fill="x", expand=True, padx=(0, 4))
            tab_wf, _ = make_btn(
                qr_tabs_frame, f"📶 QR Wi-Fi ({sd_hotspot.band_label(hs.band)})",
                lambda: on_set_qr_mode("wifi"),
                "active" if state["qr_mode"] == "wifi" else "idle", pal,
            )
            tab_wf.pack(side="left", fill="x", expand=True, padx=(4, 0))

        # Режим QR для быстрого подключения телефона к Wi-Fi точке ноутбука
        if hs.active and state["qr_mode"] == "wifi":
            btn_toggle.configure(text="→ Перейти к QR Secure Drop", command=lambda: on_set_qr_mode("sd"))
            tk.Label(
                ip_frame,
                text=f"Сеть: {hs.ssid}   Пароль: {hs.passphrase}",
                bg=pal.surface, fg=pal.accent_soft, font=(mono, 9, "bold"),
            ).pack(anchor="w")
            qr_cv.delete("all")
            qr_cv.configure(bg="#FFFFFF")
            m = qr_matrix(sd_hotspot.wifi_qr_string(hs.ssid, hs.passphrase)).get_matrix()
            n = len(m)
            cell = max(1, qr_size // n)
            pad = (qr_size - cell * n) // 2
            for y, row_bits in enumerate(m):
                x = 0
                while x < n:
                    if row_bits[x]:
                        x0 = x
                        while x < n and row_bits[x]:
                            x += 1
                        qr_cv.create_rectangle(
                            pad + x0 * cell, pad + y * cell,
                            pad + x * cell, pad + (y + 1) * cell,
                            fill="#0A111F", outline="",
                        )
                    else:
                        x += 1
            return

        if paired:
            # Одноразовый QR уничтожен сразу после подключения одного устройства!
            btn_toggle.configure(text="⟳ Сбросить и показать новый QR", command=on_rotate_qr)
            qr_cv.delete("all")
            qr_cv.configure(bg=pal.ok_bg)
            cx = qr_size // 2
            max_w = max(120, qr_size - int(22 * scale))
            gap1 = int(6 * scale)
            gap2 = int(10 * scale)

            i_ico = qr_cv.create_text(
                cx, 0, anchor="n",
                text="🛡",
                fill=pal.ok, font=(sans, 28),
            )
            b_ico = qr_cv.bbox(i_ico) or (0, 0, 0, 42)
            i_ttl = qr_cv.create_text(
                cx, b_ico[3] + gap1, anchor="n",
                text="Телефон подключен\nQR больше не активен",
                fill=pal.ok, font=(sans, 11, "bold"), justify="center", width=max_w,
            )
            b_ttl = qr_cv.bbox(i_ttl) or (0, 0, 0, b_ico[3] + 44)
            i_sub = qr_cv.create_text(
                cx, b_ttl[3] + gap2, anchor="n",
                text="Другой телефон подключиться не сможет.\n\nЕсли это не вы - нажмите\n«Сбросить и показать новый QR».",
                fill=pal.text_secondary, font=(sans, 9), justify="center", width=max_w,
            )
            b_sub = qr_cv.bbox(i_sub) or (0, 0, 0, b_ttl[3] + 80)
            total_h = b_sub[3] - b_ico[1]
            dy = max(int(8 * scale), (qr_size - total_h) // 2) - b_ico[1]
            for it in (i_ico, i_ttl, i_sub):
                qr_cv.move(it, 0, dy)
            tk.Label(
                ip_frame, text="Сессия активна (1/1)",
                bg=pal.surface, fg=pal.ok, font=(sans, 9, "bold"),
            ).pack(anchor="w")
            return

        btn_toggle.configure(text="Скрыть QR" if state["qr_visible"] else "Показать QR", command=on_toggle_qr)

        links = list(ctrl.links)
        if not links:
            qr_cv.delete("all")
            qr_cv.configure(bg=pal.deep)
            qr_cv.create_text(
                qr_size // 2, qr_size // 2,
                text="Нет сети Wi-Fi.\nПодключитесь и нажмите\n«⟳ Новый QR».",
                fill=pal.text_muted, font=(sans, 11), justify="center",
                width=max(120, qr_size - int(22 * scale)),
            )
            return

        ips = [ip for ip, _ in links]
        if state["selected_ip"] not in ips:
            state["selected_ip"] = ips[0]
        cur_link = dict(links)[state["selected_ip"]]

        # Show adapter selector only when multiple networks are active
        if len(links) > 1:
            tk.Label(ip_frame, text="Сеть:", bg=pal.surface, fg=pal.text_muted, font=(sans, 9)).pack(anchor="w")
            row = tk.Frame(ip_frame, bg=pal.surface)
            row.pack(fill="x", pady=(3, 0))
            for idx_ip, ip in enumerate(ips, 1):
                active = ip == state["selected_ip"]
                lbl = "Точка доступа" if ip.startswith("192.168.137.") else f"Wi-Fi {idx_ip}"
                b, _ = make_btn(
                    row, lbl,
                    lambda x=ip: (state.__setitem__("selected_ip", x), redraw_qr()),
                    "active" if active else "idle", pal,
                )
                b.pack(side="left", padx=(0, 6))

        qr_cv.delete("all")
        if not state["qr_visible"]:
            qr_cv.configure(bg=pal.deep)
            qr_cv.create_text(
                qr_size // 2, qr_size // 2,
                text="QR скрыт.\nСервер продолжает принимать файлы.\nНажмите «Показать QR» для нового подключения.",
                fill=pal.text_muted, font=(sans, 10), justify="center",
                width=max(120, qr_size - int(22 * scale)),
            )
            return

        qr_cv.configure(bg="#FFFFFF")
        m = qr_matrix(cur_link).get_matrix()
        n = len(m)
        cell = max(1, qr_size // n)
        pad = (qr_size - cell * n) // 2
        for y, row_bits in enumerate(m):
            x = 0
            while x < n:
                if row_bits[x]:
                    x0 = x
                    while x < n and row_bits[x]:
                        x += 1
                    qr_cv.create_rectangle(
                        pad + x0 * cell, pad + y * cell,
                        pad + x * cell, pad + (y + 1) * cell,
                        fill="#0A111F", outline="",
                    )
                else:
                    x += 1

    def refresh_dynamic() -> None:
        if stop_flag:
            root.destroy()
            return
        pal = sd_theme.THEMES[state["theme_id"]]

        if state["hs_needs_redraw"]:
            state["hs_needs_redraw"] = False
            redraw_qr()

        # Auto-burn QR immediately when the single phone completes PQ handshake
        paired_now, paired_ip = ctrl.session_manager.status()
        if paired_now != state["seen_paired"]:
            state["seen_paired"] = paired_now
            if paired_now:
                set_banner("Телефон подключен - QR закрыт для других", "ok", 9.0)
            redraw_qr()

        # Auto-update QR when network watcher detects Wi-Fi change
        if ctrl.version != state["seen_version"]:
            prev = state["seen_version"]
            state["seen_version"] = ctrl.version
            state["seen_paired"] = paired_now
            if prev != -1:
                if ctrl.last_error:
                    set_banner(ctrl.last_error, "err", 12.0)
                else:
                    set_banner("Сеть изменилась - QR обновлен", "ok", 10.0)
            redraw_qr()

        # Banner (only takes space when active, keeping equal 4-side margins at rest)
        b_frame: tk.Frame = widgets["banner_frame"]  # type: ignore[assignment]
        b_lbl: tk.Label = widgets["banner_lbl"]      # type: ignore[assignment]
        body_w: tk.Frame = widgets["body"]           # type: ignore[assignment]
        pad_out: int = widgets["pad_out"]            # type: ignore[assignment]
        if state["banner_text"] and time.time() < state["banner_until"]:
            kind = state["banner_kind"]
            bg = pal.ok_bg if kind == "ok" else pal.err_bg if kind == "err" else pal.accent_bg
            fg = pal.ok if kind == "ok" else pal.err if kind == "err" else pal.accent_soft
            b_lbl.configure(text=state["banner_text"], bg=bg, fg=fg)
            if not b_frame.winfo_ismapped():
                b_frame.pack(fill="x", before=body_w, padx=pad_out, pady=(pad_out, 0))
        elif b_frame.winfo_ismapped():
            b_frame.pack_forget()

        # Network status pill (no raw IP clutter on main screen)
        net_pill: tk.Label = widgets["net_pill"]  # type: ignore[assignment]
        if paired_now:
            net_pill.configure(text="● Телефон подключен", bg=pal.ok_bg, fg=pal.ok)
        elif ctrl.active_ips:
            net_pill.configure(text="● Готов к подключению", bg=pal.ok_bg, fg=pal.ok)
        else:
            net_pill.configure(text="● Нет сети", bg=pal.err_bg, fg=pal.err)

        # Active transfers
        with LOCK:
            active_list = [
                (st["rel"], len(st["got"]), st["total"], st["bytes"], st["size"], st["t0"], st["t"])
                for st in STATE.values()
            ]
            done_count = len(DONE)
            rx_cum = SESSION_RX_BYTES
            rx_seq = int(LAST_RX_ITEM.get("seq") or 0)  # type: ignore[arg-type]
            rx_kind = str(LAST_RX_ITEM.get("kind") or "")
            rx_name = str(LAST_RX_ITEM.get("name") or "")
            rx_txt_val = str(LAST_RX_ITEM.get("text") or "")

        rx_text_bar: tk.Frame = widgets["rx_text_bar"]  # type: ignore[assignment]
        rx_text_lbl: tk.Label = widgets["rx_text_lbl"]  # type: ignore[assignment]
        if rx_seq > state["dismissed_rx_seq"] and rx_kind:
            if rx_kind == "text":
                one_line = " ".join(rx_txt_val.split())
                if len(one_line) > 54:
                    one_line = one_line[:54] + "..."
                rx_text_lbl.configure(text=f"💬 Текст: {one_line}")
            elif rx_kind == "image":
                rx_text_lbl.configure(text=f"🖼 Фото: {rx_name}")
            else:
                rx_text_lbl.configure(text=f"📎 Файл: {rx_name}")
            if not rx_text_bar.winfo_ismapped():
                rx_text_bar.pack(fill="x", pady=(int(8 * scale), 0))
        elif rx_text_bar.winfo_ismapped():
            rx_text_bar.pack_forget()

        act_detail: tk.Label = widgets["act_detail"]  # type: ignore[assignment]
        prog_cv: tk.Canvas = widgets["prog_cv"]       # type: ignore[assignment]
        prog_cv.delete("all")
        pw = max(1, prog_cv.winfo_width())
        ph = max(4, prog_cv.winfo_height())

        if active_list:
            tot_sz = sum(x[4] for x in active_list)
            got_sz = sum(x[3] for x in active_list)
            frac = min(1.0, got_sz / max(1, tot_sz))
            names = ", ".join(os.path.basename(x[0]) for x in active_list[:2])
            if len(active_list) > 2:
                names += f" и еще {len(active_list) - 2}"
            spd_mbps, _ = speed_tracker.update(rx_cum)
            eta_s = speed_tracker.eta_sec(max(0, tot_sz - got_sz))
            spd_txt = f" · {spd_mbps:.1f} МБ/с" if spd_mbps >= 0.1 else ""
            eta_txt = fmt_eta(eta_s)
            eta_part = f" · {eta_txt}" if eta_txt else ""
            act_detail.configure(
                text=f"Прием: {names}\n{fmt_size(got_sz)} / {fmt_size(tot_sz)} ({int(frac * 100)}%){spd_txt}{eta_part}",
                fg=pal.text,
            )
            prog_cv.create_rectangle(0, 0, int(pw * frac), ph, fill=pal.accent, outline="")
        else:
            speed_tracker.reset()
            msg = f"Готов к приему. Принято: {done_count} ф." if done_count else "Ожидание подключения телефона..."
            act_detail.configure(text=msg, fg=pal.text_muted)

        # Outbox summary
        try:
            out_files = [
                os.path.getsize(os.path.join(r, fn))
                for r, _, fns in os.walk(OUTBOX)
                for fn in fns
                if os.path.isfile(os.path.join(r, fn))
            ]
            out_sub: tk.Label = widgets["out_sub"]  # type: ignore[assignment]
            if out_files:
                out_sub.configure(text=f"Готово: {len(out_files)} ф. ({fmt_size(sum(out_files))})")
            else:
                out_sub.configure(text="Пусто - добавьте файлы или вставьте из буфера")
        except OSError:
            pass

        # Session event log (with translucent Journey flowers in background)
        redraw_log()

        root.after(450, refresh_dynamic)

    rebuild_ui()
    try:
        root.mainloop()
    finally:
        signal.signal(signal.SIGINT, old_sig)
        if state["hs_started_by_app"]:
            try:
                sd_hotspot.stop_hotspot()
            except Exception:
                pass
    if stop_flag:
        raise KeyboardInterrupt


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default=None, help="IP ноутбука (по умолчанию - автопоиск локальной сети)")
    ap.add_argument("--port", type=int, default=8443)
    ap.add_argument("--out", default=APP_DIR if getattr(sys, "frozen", False) else "received")
    ap.add_argument("--console-qr", action="store_true", help="показать QR в консоли без окна")
    a = ap.parse_args()

    if sys.stdout is None:
        sys.stdout = open(os.devnull, "w", encoding="utf-8")
    if sys.stderr is None:
        sys.stderr = open(os.devnull, "w", encoding="utf-8")
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(errors="replace")
        except Exception:
            pass

    set_out(a.out)
    ctrl = ServerController(a.port, fixed_host=a.host)
    ctrl.refresh(rotate_key=False, reason="Сервер запущен")
    ctrl.start_watchers()

    awake = keep_awake()
    atexit.register(release_awake)
    atexit.register(ctrl.stop)

    print("\nSecure Drop v2 (ML-KEM-768 + X25519 + TLS 1.3)")
    print("Сохраняю в:", os.path.abspath(RECEIVED))
    print("Папка «отдать»:", os.path.abspath(OUTBOX))
    print("Питание:", awake)

    try:
        if a.console_qr:
            while True:
                show_console(ctrl)
                print("Enter - обновить сеть и показать QR, r - новый ключ, Ctrl+C - остановить.")
                cmd = input().strip().lower()
                ctrl.refresh(rotate_key=(cmd == "r"), reason="Обновлено вручную")
        else:
            try:
                run_gui(ctrl, awake)
            except KeyboardInterrupt:
                raise
            except Exception as e:
                print(f"Окно не открылось ({type(e).__name__}: {e}), переход в консольный режим.")
                show_console(ctrl)
                while True:
                    time.sleep(3600)
    except KeyboardInterrupt:
        print("\nОстановлено.")
    finally:
        ctrl.stop()
        release_awake()


if __name__ == "__main__":
    try:
        main()
    except BaseException as e:
        if getattr(sys, "frozen", False) and not isinstance(e, KeyboardInterrupt):
            import traceback
            traceback.print_exc()
            input("\nНажмите Enter, чтобы закрыть...")
        raise
