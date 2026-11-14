import json
import uuid

import pytest

from flickd import protocol as P


def frame(ftype, payload, **over):
    d = {"type": ftype, "id": str(uuid.uuid4()), "from": str(uuid.uuid4()), "to": None,
         "timestamp": 1, "payload": payload}
    d.update(over)
    return json.dumps(d)


def test_roundtrip_text():
    f = P.make_frame("text", {"text": "hi"}, str(uuid.uuid4()), None)
    g = P.parse_frame(f.to_json())
    assert g.type == "text" and g.payload == {"text": "hi"} and g.id == f.id


@pytest.mark.parametrize("raw,code", [
    ("not json", "bad_frame"),
    ("[]", "bad_frame"),
    (frame("nope", {}), "unknown_type"),
    (frame("text", {}), "bad_frame"),
    (frame("text", {"text": "x"}, id="abc"), "bad_frame"),
    (frame("text", {"text": "x"}, timestamp=True), "bad_frame"),
    (frame("text", {"text": "x" * (P.MAX_TEXT_BYTES + 1)}), "bad_frame"),
    (frame("pair_confirm", {"stage": "commit", "round": 20, "commit": P.b64e(b"x" * 32)}), "bad_frame"),
    (frame("pair_request", {"nonce": P.b64e(b"x" * 31)}), "bad_frame"),
])
def test_rejects(raw, code):
    with pytest.raises(P.ProtocolError) as e:
        P.parse_frame(raw)
    assert e.value.code == code


def test_offer_validation():
    tid = str(uuid.uuid4())
    good = {"transfer_id": tid, "total_size": 3,
            "files": [{"index": 0, "name": "a", "size": 3, "sha256": "0" * 64}]}
    assert P.parse_frame(frame("offer", good)).payload["total_size"] == 3
    bad = dict(good, total_size=4)
    with pytest.raises(P.ProtocolError):
        P.parse_frame(frame("offer", bad))
    bad = dict(good, files=[dict(good["files"][0], index=1)])
    with pytest.raises(P.ProtocolError):
        P.parse_frame(frame("offer", bad))


def test_oversized_frame():
    with pytest.raises(P.ProtocolError):
        P.parse_frame(frame("text", {"text": "x" * (P.MAX_JSON_FRAME + 10)}))


def test_chunk_roundtrip():
    tid = str(uuid.uuid4())
    data = bytes(range(256)) * 1024
    raw = P.pack_chunk(tid, 3, 262144 * 7, data)
    assert raw[:4] == b"FLK1" and len(raw) == 32 + len(data)
    t, i, off, body = P.unpack_chunk(raw)
    assert (t, i, off, bytes(body)) == (tid, 3, 262144 * 7, data)


def test_chunk_limits():
    tid = str(uuid.uuid4())
    with pytest.raises(ValueError):
        P.pack_chunk(tid, 0, 0, b"")
    with pytest.raises(ValueError):
        P.pack_chunk(tid, 0, 0, b"x" * (P.CHUNK_SIZE + 1))
    with pytest.raises(P.ProtocolError):
        P.unpack_chunk(b"XXXX" + b"\0" * 40)
    with pytest.raises(P.ProtocolError):
        P.unpack_chunk(b"FLK1" + b"\0" * 28)


def test_version_negotiation():
    assert P.negotiate_version(1, 1) == 1
    assert P.negotiate_version(5, 1) == 1
    with pytest.raises(P.ProtocolError) as e:
        P.negotiate_version(3, 2)
    assert e.value.code == "incompatible_version" and "protocol 2" in e.value.message


def test_valid_url():
    assert P.valid_url("https://example.com/x?y")
    assert P.valid_url("mailto:a@b.c")
    assert not P.valid_url("javascript:alert(1)")
    assert not P.valid_url("file:///etc/passwd")
    assert not P.valid_url("https://exa mple.com")
