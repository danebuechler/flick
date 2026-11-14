import hashlib
import json
import os
import secrets
import uuid

import pytest

from flickd import protocol as P
from flickd.storage import (ConfigFile, EncryptedFileStore, MemoryStore, PairedDevice, PairingStore,
                            load_identity)
from flickd.transfer import (IncomingTransfer, OutgoingJob, cleanup_stale_partials, prepare_outgoing,
                             read_chunks, sanitize_name, unique_path)


@pytest.mark.parametrize("raw,expect", [
    ("photo.jpg", "photo.jpg"),
    ("../../etc/passwd", "passwd"),
    ("a\\b\\c.txt", "c.txt"),
    ("..", "file"),
    (".", "file"),
    ("", "file"),
    ("bad\x00name\n.txt", "badname.txt"),
    ("we<ird>:na|me?.png", "we_ird__na_me_.png"),
])
def test_sanitize(raw, expect):
    assert sanitize_name(raw) == expect


def test_sanitize_long_keeps_extension():
    name = sanitize_name("x" * 500 + ".tar.gz")
    assert len(name.encode()) <= 200 and name.endswith(".gz")


def test_unique_path(tmp_path):
    (tmp_path / "a.txt").write_text("1")
    (tmp_path / "a (1).txt").write_text("2")
    assert unique_path(tmp_path, "a.txt").name == "a (2).txt"
    assert unique_path(tmp_path, "b.txt").name == "b.txt"


def make_file(path, size):
    data = secrets.token_bytes(size)
    path.write_bytes(data)
    return hashlib.sha256(data).hexdigest()


def test_chunking_exact_and_partial(tmp_path):
    f = tmp_path / "f.bin"
    make_file(f, P.CHUNK_SIZE * 2 + 5)
    chunks = list(read_chunks(f, 0, f.stat().st_size))
    assert [len(c) for _, c in chunks] == [P.CHUNK_SIZE, P.CHUNK_SIZE, 5]
    assert [o for o, _ in chunks] == [0, P.CHUNK_SIZE, 2 * P.CHUNK_SIZE]
    resumed = list(read_chunks(f, P.CHUNK_SIZE, f.stat().st_size))
    assert resumed[0][0] == P.CHUNK_SIZE and len(resumed) == 2


def offer_for(files):
    return {"transfer_id": str(uuid.uuid4()), "files": [f.meta() for f in files],
            "total_size": sum(f.size for f in files)}


def receive(inc, out_file, start=0, stop=None):
    for off, data in read_chunks(out_file.path, start, out_file.size):
        if stop is not None and off >= stop:
            break
        inc.write_chunk(out_file.index, off, memoryview(data))


def test_receive_verify_and_resume(tmp_path):
    src = tmp_path / "src"
    src.mkdir()
    a = src / "a.bin"
    b = src / "empty.txt"
    make_file(a, P.CHUNK_SIZE * 5 + 123)
    b.write_bytes(b"")
    files = prepare_outgoing([str(a), str(b)])
    offer = offer_for(files)
    dest = tmp_path / "dest"
    peer = str(uuid.uuid4())

    inc = IncomingTransfer(offer["transfer_id"], peer, offer, dest)
    assert inc.prepare() == [{"index": 0, "offset": 0}, {"index": 1, "offset": 0}]
    receive(inc, files[0], stop=P.CHUNK_SIZE * 3)
    # simulate a torn write: a few extra bytes past the last full chunk
    inc.close_all()
    with open(inc.part_path(0), "ab") as fh:
        fh.write(b"xyz")

    inc2 = IncomingTransfer(offer["transfer_id"], peer, offer, dest)
    resume = inc2.prepare()
    assert resume[0] == {"index": 0, "offset": P.CHUNK_SIZE * 3}
    receive(inc2, files[0], start=P.CHUNK_SIZE * 3)
    assert inc2.finish_file(0, files[0].size, files[0].sha256) == "verified"
    assert inc2.finish_file(1, 0, files[1].sha256) == "verified"
    assert inc2.complete
    assert (dest / "a.bin").read_bytes() == a.read_bytes()
    assert (dest / "empty.txt").exists()
    inc2.cleanup_done()
    assert not inc2.state_path.exists()


def test_resume_ignored_for_other_peer(tmp_path):
    a = tmp_path / "a.bin"
    make_file(a, P.CHUNK_SIZE * 2)
    files = prepare_outgoing([str(a)])
    offer = offer_for(files)
    inc = IncomingTransfer(offer["transfer_id"], "peer-1", offer, tmp_path / "d")
    inc.prepare()
    receive(inc, files[0], stop=P.CHUNK_SIZE)
    inc.close_all()
    other = IncomingTransfer(offer["transfer_id"], "peer-2", offer, tmp_path / "d")
    assert other.prepare()[0]["offset"] == 0


def test_hash_mismatch_discards(tmp_path):
    a = tmp_path / "a.bin"
    make_file(a, 1000)
    files = prepare_outgoing([str(a)])
    offer = offer_for(files)
    offer["files"][0]["sha256"] = "0" * 64  # receiver expects a different hash
    inc = IncomingTransfer(offer["transfer_id"], "p", offer, tmp_path / "d")
    inc.prepare()
    receive(inc, files[0])
    assert inc.finish_file(0, 1000, "0" * 64) == "hash_mismatch"
    assert not inc.part_path(0).exists()
    assert not (tmp_path / "d" / "a.bin").exists()


def test_out_of_order_chunk_rejected(tmp_path):
    a = tmp_path / "a.bin"
    make_file(a, P.CHUNK_SIZE * 2)
    files = prepare_outgoing([str(a)])
    offer = offer_for(files)
    inc = IncomingTransfer(offer["transfer_id"], "p", offer, tmp_path / "d")
    inc.prepare()
    with pytest.raises(P.ProtocolError):
        inc.write_chunk(0, P.CHUNK_SIZE, memoryview(b"x" * 10))
    with pytest.raises(P.ProtocolError):
        inc.write_chunk(5, 0, memoryview(b"x"))


def test_resume_offsets_validation(tmp_path):
    a = tmp_path / "a.bin"
    make_file(a, P.CHUNK_SIZE * 2 + 1)
    job = OutgoingJob(str(uuid.uuid4()), "p", prepare_outgoing([str(a)]))
    assert job.resume_offsets({"resume": [{"index": 0, "offset": P.CHUNK_SIZE}]}) == {0: P.CHUNK_SIZE}
    assert job.resume_offsets({"resume": [{"index": 0, "offset": job.files[0].size}]})[0] == job.files[0].size
    with pytest.raises(P.ProtocolError):
        job.resume_offsets({"resume": [{"index": 0, "offset": 7}]})
    with pytest.raises(P.ProtocolError):
        job.resume_offsets({"resume": [{"index": 3, "offset": 0}]})
    restored = OutgoingJob.from_state(json.loads(json.dumps(job.to_state())))
    assert restored.offer_payload() == job.offer_payload()


def test_cleanup_stale(tmp_path):
    d = tmp_path / ".flick-partial"
    d.mkdir()
    old = d / "x.part"
    old.write_bytes(b"1")
    os.utime(old, (1, 1))
    (d / "new.part").write_bytes(b"2")
    assert cleanup_stale_partials(tmp_path) == 1
    assert (d / "new.part").exists()


def test_encrypted_file_store(tmp_path):
    s = EncryptedFileStore(tmp_path)
    s.set("pairing", "dev", b"\x00secret")
    assert EncryptedFileStore(tmp_path).get("pairing", "dev") == b"\x00secret"
    assert b"secret" not in (tmp_path / "secrets.enc").read_bytes()
    assert oct((tmp_path / "secrets.key").stat().st_mode & 0o777) == "0o600"
    s.delete("pairing", "dev")
    assert EncryptedFileStore(tmp_path).keys("pairing") == []


def test_pairing_store_and_identity(tmp_path):
    mem = MemoryStore()
    ps = PairingStore(mem)
    rec = PairedDevice(str(uuid.uuid4()), "Phone", "android", "ab" * 32, P.b64e(b"x" * 32), P.b64e(b"k" * 32))
    ps.put(rec)
    again = PairingStore(mem)
    assert again.get(rec.device_id).key_bytes() == b"k" * 32
    assert again.remove(rec.device_id) and PairingStore(mem).all() == []

    cfg = ConfigFile(tmp_path)
    ident = load_identity(cfg.config, tmp_path, mem)
    ident2 = load_identity(ConfigFile(tmp_path).config, tmp_path, mem)
    assert ident.fingerprint == ident2.fingerprint and ident.xpub == ident2.xpub
    assert oct((tmp_path / "tls" / "key.pem").stat().st_mode & 0o777) == "0o600"
    cfg.update("auto_accept", "true")
    assert ConfigFile(tmp_path).config.auto_accept is True
    with pytest.raises(KeyError):
        cfg.update("device_id", "x")
