"""
Pure-Python implementation of NIST FIPS 203 ML-KEM-768 (Module-Lattice-Based
Key-Encapsulation Mechanism, Security Category 3).

Uses only Python standard library (`hashlib` SHA3/SHAKE + `secrets`), so it has
zero binary/DLL dependencies across Windows, Linux, macOS, and PyInstaller builds.
Interoperates bit-for-bit with BouncyCastle FIPS 203 `MLKEMParameters.ml_kem_768`.
"""
from __future__ import annotations

import hashlib
import secrets

# FIPS 203 ML-KEM-768 parameter set
N = 256
Q = 3329
K = 3
ETA1 = 2
ETA2 = 2
DU = 10
DV = 4

EK_BYTES = 384 * K + 32          # 1184
DK_BYTES = 768 * K + 96          # 2400
CT_BYTES = 32 * (DU * K + DV)    # 1088
SS_BYTES = 32

_ZETA = 17


def _bit_rev7(i: int) -> int:
    return int(f"{i:07b}"[::-1], 2)


# Precomputed NTT twiddle factors (FIPS 203 Algorithms 9, 10, 11)
_ZETAS = [pow(_ZETA, _bit_rev7(i), Q) for i in range(128)]
_GAMMAS = [pow(_ZETA, 2 * _bit_rev7(i) + 1, Q) for i in range(128)]
_INV_N = 3303  # 128^(-1) mod 3329


def _h(data: bytes) -> bytes:
    return hashlib.sha3_256(data).digest()


def _g(data: bytes) -> tuple[bytes, bytes]:
    d = hashlib.sha3_512(data).digest()
    return d[:32], d[32:]


def _j(data: bytes) -> bytes:
    return hashlib.shake_256(data).digest(32)


def _prf(eta: int, seed: bytes, b: int) -> bytes:
    return hashlib.shake_256(seed + bytes((b,))).digest(64 * eta)


def _ntt(f: list[int]) -> list[int]:
    a = list(f)
    i = 1
    length = 128
    while length >= 2:
        for start in range(0, 256, 2 * length):
            zeta = _ZETAS[i]
            i += 1
            for j in range(start, start + length):
                t = (zeta * a[j + length]) % Q
                a[j + length] = (a[j] - t) % Q
                a[j] = (a[j] + t) % Q
        length >>= 1
    return a


def _inv_ntt(f: list[int]) -> list[int]:
    a = list(f)
    i = 127
    length = 2
    while length <= 128:
        for start in range(0, 256, 2 * length):
            zeta = _ZETAS[i]
            i -= 1
            for j in range(start, start + length):
                t = a[j]
                a[j] = (t + a[j + length]) % Q
                a[j + length] = (zeta * (a[j + length] - t)) % Q
        length <<= 1
    return [(x * _INV_N) % Q for x in a]


def _mul_ntt(f: list[int], g: list[int]) -> list[int]:
    out = [0] * 256
    for i in range(128):
        a0, a1 = f[2 * i], f[2 * i + 1]
        b0, b1 = g[2 * i], g[2 * i + 1]
        gm = _GAMMAS[i]
        out[2 * i] = (a0 * b0 + a1 * b1 * gm) % Q
        out[2 * i + 1] = (a0 * b1 + a1 * b0) % Q
    return out


def _poly_add(a: list[int], b: list[int]) -> list[int]:
    return [(x + y) % Q for x, y in zip(a, b)]


def _poly_sub(a: list[int], b: list[int]) -> list[int]:
    return [(x - y) % Q for x, y in zip(a, b)]


def _sample_ntt(rho: bytes, j_idx: int, i_idx: int) -> list[int]:
    """FIPS 203 Algorithm 7: SampleNTT(rho || j || i)."""
    stream = hashlib.shake_128(rho + bytes((j_idx, i_idx))).digest(840)
    a = [0] * 256
    pos = 0
    count = 0
    while count < 256:
        if pos + 3 > len(stream):
            stream = hashlib.shake_128(rho + bytes((j_idx, i_idx))).digest(len(stream) + 504)
        b0, b1, b2 = stream[pos], stream[pos + 1], stream[pos + 2]
        pos += 3
        d1 = b0 | ((b1 & 0x0F) << 8)
        d2 = (b1 >> 4) | (b2 << 4)
        if d1 < Q:
            a[count] = d1
            count += 1
        if d2 < Q and count < 256:
            a[count] = d2
            count += 1
    return a


def _sample_cbd(eta: int, data: bytes) -> list[int]:
    """FIPS 203 Algorithm 8: SamplePolyCBD_eta."""
    bits = int.from_bytes(data, "little")
    f = [0] * 256
    mask = (1 << eta) - 1
    for i in range(256):
        x = (bits >> (2 * i * eta)) & mask
        y = (bits >> ((2 * i + 1) * eta)) & mask
        f[i] = (x.bit_count() - y.bit_count()) % Q
    return f


def _compress(d: int, x: int) -> int:
    return (((x << (d + 1)) + Q) // (2 * Q)) & ((1 << d) - 1)


def _decompress(d: int, y: int) -> int:
    return ((y * Q) + (1 << (d - 1))) >> d


def _byte_encode(d: int, f: list[int]) -> bytes:
    """FIPS 203 Algorithm 5: ByteEncode_d."""
    val = 0
    shift = 0
    mask = (1 << d) - 1
    for c in f:
        val |= (c & mask) << shift
        shift += d
    return val.to_bytes(32 * d, "little")


def _byte_decode(d: int, data: bytes, check_mod_q: bool = False) -> list[int]:
    """FIPS 203 Algorithm 6: ByteDecode_d."""
    val = int.from_bytes(data, "little")
    mask = (1 << d) - 1
    out = [0] * 256
    for i in range(256):
        c = (val >> (i * d)) & mask
        if check_mod_q and c >= Q:
            raise ValueError("ML-KEM encapsulation key coefficient >= q")
        out[i] = c
    return out


def _vec_dot_ntt(u: list[list[int]], v: list[list[int]]) -> list[int]:
    acc = [0] * 256
    for a, b in zip(u, v):
        acc = _poly_add(acc, _mul_ntt(a, b))
    return acc


def _kpke_keygen(d_seed: bytes) -> tuple[bytes, bytes]:
    """FIPS 203 Algorithm 13: K-PKE.KeyGen (includes domain separation byte K)."""
    rho, sigma = _g(d_seed + bytes((K,)))
    a_hat = [[_sample_ntt(rho, j, i) for j in range(K)] for i in range(K)]

    n_ctr = 0
    s = []
    for _ in range(K):
        s.append(_sample_cbd(ETA1, _prf(ETA1, sigma, n_ctr)))
        n_ctr += 1
    e = []
    for _ in range(K):
        e.append(_sample_cbd(ETA1, _prf(ETA1, sigma, n_ctr)))
        n_ctr += 1

    s_hat = [_ntt(p) for p in s]
    e_hat = [_ntt(p) for p in e]
    t_hat = [_poly_add(_vec_dot_ntt(a_hat[i], s_hat), e_hat[i]) for i in range(K)]

    ek_pke = b"".join(_byte_encode(12, p) for p in t_hat) + rho
    dk_pke = b"".join(_byte_encode(12, p) for p in s_hat)
    return ek_pke, dk_pke


def _kpke_encrypt(ek_pke: bytes, msg: bytes, r_coin: bytes) -> bytes:
    """FIPS 203 Algorithm 14: K-PKE.Encrypt."""
    if len(ek_pke) != EK_BYTES:
        raise ValueError("Invalid ML-KEM-768 encapsulation key length")
    t_hat = [_byte_decode(12, ek_pke[384 * i : 384 * (i + 1)], check_mod_q=True) for i in range(K)]
    rho = ek_pke[384 * K :]

    a_hat_t = [[_sample_ntt(rho, i, j) for j in range(K)] for i in range(K)]  # A^T[i][j] = A[j][i]

    n_ctr = 0
    y = []
    for _ in range(K):
        y.append(_sample_cbd(ETA1, _prf(ETA1, r_coin, n_ctr)))
        n_ctr += 1
    e1 = []
    for _ in range(K):
        e1.append(_sample_cbd(ETA2, _prf(ETA2, r_coin, n_ctr)))
        n_ctr += 1
    e2 = _sample_cbd(ETA2, _prf(ETA2, r_coin, n_ctr))

    y_hat = [_ntt(p) for p in y]
    u = [_poly_add(_inv_ntt(_vec_dot_ntt(a_hat_t[i], y_hat)), e1[i]) for i in range(K)]

    mu = [_decompress(1, c) for c in _byte_decode(1, msg)]
    v = _poly_add(_poly_add(_inv_ntt(_vec_dot_ntt(t_hat, y_hat)), e2), mu)

    c1 = b"".join(_byte_encode(DU, [_compress(DU, c) for c in p]) for p in u)
    c2 = _byte_encode(DV, [_compress(DV, c) for c in v])
    return c1 + c2


def _kpke_decrypt(dk_pke: bytes, ct: bytes) -> bytes:
    """FIPS 203 Algorithm 15: K-PKE.Decrypt."""
    c1_len = 32 * DU * K
    c1, c2 = ct[:c1_len], ct[c1_len:]
    step = 32 * DU
    u = [[_decompress(DU, c) for c in _byte_decode(DU, c1[step * i : step * (i + 1)])] for i in range(K)]
    v = [_decompress(DV, c) for c in _byte_decode(DV, c2)]
    s_hat = [_byte_decode(12, dk_pke[384 * i : 384 * (i + 1)]) for i in range(K)]
    u_hat = [_ntt(p) for p in u]
    w = _poly_sub(v, _inv_ntt(_vec_dot_ntt(s_hat, u_hat)))
    return _byte_encode(1, [_compress(1, c) for c in w])


def keygen(seed: bytes | None = None) -> tuple[bytes, bytes]:
    """
    FIPS 203 Algorithm 19: ML-KEM.KeyGen (ML-KEM-768).
    Returns (ek: 1184 bytes, dk: 2400 bytes).
    Optional 64-byte deterministic seed (d || z) for KAT testing.
    """
    if seed is None:
        d = secrets.token_bytes(32)
        z = secrets.token_bytes(32)
    else:
        if len(seed) != 64:
            raise ValueError("Seed must be 64 bytes (d || z)")
        d, z = seed[:32], seed[32:]
    ek, dk_pke = _kpke_keygen(d)
    dk = dk_pke + ek + _h(ek) + z
    return ek, dk


def validate_ek(ek: bytes) -> None:
    """FIPS 203 Section 7.2 Encapsulation Key Check."""
    if len(ek) != EK_BYTES:
        raise ValueError(f"Expected {EK_BYTES}-byte ML-KEM-768 encapsulation key, got {len(ek)}")
    for i in range(K):
        _byte_decode(12, ek[384 * i : 384 * (i + 1)], check_mod_q=True)


def encaps(ek: bytes, m: bytes | None = None) -> tuple[bytes, bytes]:
    """
    FIPS 203 Algorithm 20: ML-KEM.Encaps (ML-KEM-768).
    Returns (shared_secret: 32 bytes, ciphertext: 1088 bytes).
    """
    validate_ek(ek)
    if m is None:
        m = secrets.token_bytes(32)
    elif len(m) != 32:
        raise ValueError("Encapsulation randomness m must be 32 bytes")
    k_bar, r_coin = _g(m + _h(ek))
    ct = _kpke_encrypt(ek, m, r_coin)
    return k_bar, ct


def decaps(dk: bytes, ct: bytes) -> bytes:
    """
    FIPS 203 Algorithm 21: ML-KEM.Decaps (ML-KEM-768).
    Returns shared_secret: 32 bytes (implicit rejection on ciphertext tampering).
    """
    if len(dk) != DK_BYTES:
        raise ValueError("Invalid ML-KEM-768 decapsulation key length")
    if len(ct) != CT_BYTES:
        raise ValueError("Invalid ML-KEM-768 ciphertext length")
    dk_pke = dk[: 384 * K]
    ek_pke = dk[384 * K : 768 * K + 32]
    h_ek = dk[768 * K + 32 : 768 * K + 64]
    z = dk[768 * K + 64 :]

    m_prime = _kpke_decrypt(dk_pke, ct)
    k_prime, r_prime = _g(m_prime + h_ek)
    k_bar = _j(z + ct)
    c_prime = _kpke_encrypt(ek_pke, m_prime, r_prime)
    # Constant-time selection between k_prime and implicit rejection key k_bar
    if secrets.compare_digest(ct, c_prime):
        return k_prime
    return k_bar
