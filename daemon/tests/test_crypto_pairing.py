import itertools
import secrets

import pytest

from flickd import crypto
from flickd.pairing import Initiator, PairingFailed, Responder


def party(fp=None):
    key = crypto.generate_x25519()
    p = crypto.Party(str(__import__("uuid").uuid4()), fp or secrets.token_bytes(32), crypto.x25519_public_bytes(key))
    return p, key


def run(i_code, r_code, tamper=None):
    """Run both machines against each other in memory. Returns (initiator, responder)."""
    ip, ik = party()
    rp, rk = party()
    ini = Initiator(i_code, ip, ik)
    res = Responder(r_code, rp, rk)
    to_r = ini.start(rp)
    to_i = []
    # responder sees the initiator's identity from hello (optionally tampered by a MITM)
    seen_i = tamper(ip) if tamper else ip
    for _ in range(200):
        nxt_i = []
        for ftype, payload in to_r:
            if ftype == "pair_request":
                nxt_i += res.on_pair_request(payload, seen_i)
            else:
                nxt_i += res.on_pair_confirm(payload)
        to_i = nxt_i
        to_r = []
        for ftype, payload in to_i:
            if ftype == "pair_request":
                to_r += ini.on_pair_request(payload)
            else:
                to_r += ini.on_pair_confirm(payload)
        if ini.done and res.done:
            break
    return ini, res


def test_pairing_success():
    ini, res = run(123456, 123456)
    assert ini.done and res.done
    assert ini.pair_key == res.pair_key and len(ini.pair_key) == 32
    assert ini.t == res.t


@pytest.mark.parametrize("bad", [123457, 0, 999999, 123456 ^ (1 << 19)])
def test_wrong_code_fails(bad):
    with pytest.raises(PairingFailed):
        run(123456, bad)


def test_mitm_identity_swap_fails():
    # Responder is shown a different initiator key than the initiator used: transcripts differ.
    def swap(p):
        return crypto.Party(p.device_id, p.fingerprint, crypto.x25519_public_bytes(crypto.generate_x25519()))
    with pytest.raises(PairingFailed):
        run(42, 42, tamper=swap)


def test_fingerprint_bound():
    def swap(p):
        return crypto.Party(p.device_id, secrets.token_bytes(32), p.xpub)
    with pytest.raises(PairingFailed):
        run(42, 42, tamper=swap)


def test_wrong_guess_stops_at_first_differing_bit():
    """Commit-before-reveal: a peer with a guessed code fails at the first wrong bit, so it
    learns at most one bit beyond what it guessed correctly (security.md)."""
    code = 0b1011_0011_1000_1111_0000  # bits 0..3 are 0, bit 4 is 1
    holder = {}
    orig_init = Initiator.__init__

    def spy(self, *a, **kw):
        orig_init(self, *a, **kw)
        holder["ini"] = self
    Initiator.__init__ = spy
    try:
        with pytest.raises(PairingFailed):
            run(code, 0)  # the attacker guesses all zero bits
    finally:
        Initiator.__init__ = orig_init
    # Rounds 0..3 matched; the mismatch is detected in round 4, before any later bit is revealed.
    assert holder["ini"].round == 4


def test_auth_proof_binds_inputs():
    k = secrets.token_bytes(32)
    ch = secrets.token_bytes(32)
    fp = "ab" * 32
    p = crypto.auth_proof(k, ch, fp, "dev")
    assert p == crypto.auth_proof(k, ch, fp, "dev")
    assert p != crypto.auth_proof(k, ch, "cd" * 32, "dev")
    assert p != crypto.auth_proof(k, secrets.token_bytes(32), fp, "dev")
    assert p != crypto.auth_proof(k, ch, fp, "other")


def test_code_helpers():
    assert crypto.parse_code("123 456") == 123456
    for bad in ("12345", "abcdef", "1234567"):
        with pytest.raises(ValueError):
            crypto.parse_code(bad)
    c = crypto.new_code()
    assert len(c) == 6 and c.isdigit()
    assert all(crypto.code_bit(999999, k) in (0, 1) for k in range(20))
    assert sum(crypto.code_bit(999999, k) << k for k in range(20)) == 999999


def test_certificate_fingerprint():
    pem, key = crypto.generate_certificate("12345678-aaaa-bbbb-cccc-1234567890ab")
    fp = crypto.fingerprint_pem(pem)
    assert len(fp) == 64 and fp == fp.lower()
    assert b"PRIVATE KEY" in key


def test_x25519_rejects_low_order():
    k = crypto.generate_x25519()
    with pytest.raises(ValueError):
        crypto.x25519_shared(k, b"\0" * 32)
