"""Identity keys, certificates, fingerprints and pairing math. No I/O beyond what callers pass in."""

from __future__ import annotations

import datetime
import hashlib
import hmac
import secrets
import struct
from dataclasses import dataclass

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.x509.oid import NameOID

PAIR_ROUNDS = 20
CODE_SPACE = 1_000_000  # 6 digits, < 2**20


# ---------------------------------------------------------------- identity keys

def generate_x25519() -> X25519PrivateKey:
    return X25519PrivateKey.generate()


def x25519_private_bytes(key: X25519PrivateKey) -> bytes:
    return key.private_bytes(serialization.Encoding.Raw, serialization.PrivateFormat.Raw,
                             serialization.NoEncryption())


def x25519_from_bytes(raw: bytes) -> X25519PrivateKey:
    return X25519PrivateKey.from_private_bytes(raw)


def x25519_public_bytes(key: X25519PrivateKey) -> bytes:
    return key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)


def x25519_shared(own: X25519PrivateKey, peer_pub: bytes) -> bytes:
    shared = own.exchange(X25519PublicKey.from_public_bytes(peer_pub))
    if shared == b"\x00" * 32:
        raise ValueError("low-order X25519 public key")
    return shared


# ---------------------------------------------------------------- certificates

def generate_certificate(device_id: str) -> tuple[bytes, bytes]:
    """Return (cert_pem, key_pem) for a self-signed ECDSA P-256 certificate."""
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, f"flick-{device_id[:8]}")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("flick.local")]), critical=False)
        .sign(key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                serialization.NoEncryption())
    return cert_pem, key_pem


def fingerprint_der(der: bytes) -> str:
    return hashlib.sha256(der).hexdigest()


def fingerprint_pem(pem: bytes) -> str:
    cert = x509.load_pem_x509_certificate(pem)
    return fingerprint_der(cert.public_bytes(serialization.Encoding.DER))


# ---------------------------------------------------------------- pairing

def new_code() -> str:
    return f"{secrets.randbelow(CODE_SPACE):06d}"


def parse_code(code: str) -> int:
    code = code.strip().replace(" ", "").replace("-", "")
    if len(code) != 6 or not code.isdigit():
        raise ValueError("pairing code must be 6 digits")
    return int(code)


def code_bit(code: int, k: int) -> int:
    return (code >> k) & 1


@dataclass(frozen=True)
class Party:
    device_id: str
    fingerprint: bytes  # raw 32 bytes
    xpub: bytes  # raw 32 bytes


def _lp(data: bytes) -> bytes:
    return struct.pack(">H", len(data)) + data


def transcript(initiator: Party, responder: Party, nonce_i: bytes, nonce_r: bytes) -> bytes:
    for p in (initiator, responder):
        if len(p.fingerprint) != 32 or len(p.xpub) != 32:
            raise ValueError("fingerprint and xpub must be 32 bytes")
    if len(nonce_i) != 32 or len(nonce_r) != 32:
        raise ValueError("nonces must be 32 bytes")
    h = hashlib.sha256()
    h.update(b"flick-pair-v1")
    h.update(_lp(initiator.device_id.encode()))
    h.update(_lp(responder.device_id.encode()))
    h.update(initiator.fingerprint)
    h.update(responder.fingerprint)
    h.update(initiator.xpub)
    h.update(responder.xpub)
    h.update(nonce_i)
    h.update(nonce_r)
    return h.digest()


def commitment(role: bytes, t: bytes, k: int, bit: int, nonce: bytes) -> bytes:
    if role not in (b"I", b"R") or bit not in (0, 1) or len(nonce) != 16:
        raise ValueError("bad commitment input")
    return hashlib.sha256(role + t + bytes([k, bit]) + nonce).digest()


def derive_pair_key(own: X25519PrivateKey, peer_xpub: bytes, t: bytes) -> bytes:
    shared = x25519_shared(own, peer_xpub)
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=t, info=b"flick pair key v1").derive(shared)


def confirm_mac(pair_key: bytes, role: bytes, t: bytes) -> bytes:
    return hmac.new(pair_key, b"flick-confirm-" + role + t, hashlib.sha256).digest()


def auth_proof(pair_key: bytes, challenge: bytes, responder_fp_hex: str, initiator_id: str) -> bytes:
    msg = b"flick-auth-v1" + challenge + bytes.fromhex(responder_fp_hex) + initiator_id.encode()
    return hmac.new(pair_key, msg, hashlib.sha256).digest()


def ct_equal(a: bytes, b: bytes) -> bool:
    return hmac.compare_digest(a, b)
