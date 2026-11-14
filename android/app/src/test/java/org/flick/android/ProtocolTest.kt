package org.flick.android

import org.flick.android.proto.FlickCrypto
import org.flick.android.proto.Frame
import org.flick.android.proto.PairingInitiator
import org.flick.android.proto.Proto
import org.flick.android.proto.ProtocolException
import org.flick.android.proto.sanitizeName
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID

class ProtocolTest {
    private val me = UUID.randomUUID().toString()

    private fun raw(type: String, payload: JSONObject, mutate: JSONObject.() -> Unit = {}): String =
        JSONObject().put("type", type).put("id", UUID.randomUUID().toString()).put("from", me)
            .put("to", JSONObject.NULL).put("timestamp", 1L).put("payload", payload).apply(mutate).toString()

    private fun rejects(code: String, s: String) {
        try { Frame.parse(s); fail("accepted: $s") } catch (e: ProtocolException) { assertEquals(code, e.code) }
    }

    @Test fun roundTrip() {
        val f = Frame.make("text", JSONObject().put("text", "héllo ✓"), me, null)
        val g = Frame.parse(f.toJson())
        assertEquals("text", g.type); assertEquals("héllo ✓", g.payload.getString("text")); assertEquals(f.id, g.id)
    }

    @Test fun rejectsMalformed() {
        rejects("bad_frame", "nope")
        rejects("bad_frame", "[]")
        rejects("unknown_type", raw("teleport", JSONObject()))
        rejects("bad_frame", raw("text", JSONObject()))
        rejects("bad_frame", raw("text", JSONObject().put("text", "x")) { put("id", "abc") })
        rejects("bad_frame", raw("text", JSONObject().put("text", "x".repeat(Proto.MAX_TEXT_BYTES + 1))))
        rejects("bad_frame", raw("pair_confirm", JSONObject().put("stage", "commit").put("round", 20).put("commit", Proto.b64e(ByteArray(32)))))
        rejects("bad_frame", raw("pair_request", JSONObject().put("nonce", Proto.b64e(ByteArray(31)))))
        rejects("bad_frame", raw("hello", JSONObject().put("protocol", 1)))
    }

    @Test fun offerValidation() {
        val tid = UUID.randomUUID().toString()
        fun offer(total: Long, index: Int = 0) = JSONObject().put("transfer_id", tid).put("total_size", total)
            .put("files", JSONArray().put(JSONObject().put("index", index).put("name", "a").put("size", 3).put("sha256", "0".repeat(64))))
        assertEquals(3L, Frame.parse(raw("offer", offer(3))).payload.getLong("total_size"))
        rejects("bad_frame", raw("offer", offer(4)))
        rejects("bad_frame", raw("offer", offer(3, index = 1)))
    }

    @Test fun chunkRoundTrip() {
        val tid = UUID.randomUUID().toString()
        val data = ByteArray(Proto.CHUNK_SIZE) { (it % 251).toByte() }
        val frame = Proto.packChunk(tid, 2, 262144L * 9, data)
        assertEquals(32 + data.size, frame.size)
        assertArrayEquals("FLK1".toByteArray(), frame.copyOf(4))
        val c = Proto.unpackChunk(frame)
        assertEquals(tid, c.transferId); assertEquals(2, c.index); assertEquals(262144L * 9, c.offset)
        assertArrayEquals(data, c.data.copyOfRange(c.dataOffset, c.data.size))
        try { Proto.unpackChunk(ByteArray(32)); fail() } catch (e: ProtocolException) {}
        try { Proto.packChunk(tid, 0, 0, ByteArray(0)); fail() } catch (e: IllegalArgumentException) {}
    }

    @Test fun chunkHeaderMatchesPython() {
        // struct.pack(">4s16sIQ", b"FLK1", UUID(int=1).bytes, 7, 262144) from flickd
        val tid = "00000000-0000-0000-0000-000000000001"
        val f = Proto.packChunk(tid, 7, 262144, byteArrayOf(0x42))
        assertEquals("464c4b310000000000000000000000000000000100000007000000000004000042", FlickCrypto.hex(f))
    }

    @Test fun versionNegotiation() {
        assertEquals(1, Proto.negotiate(1, 1))
        assertEquals(1, Proto.negotiate(4, 1))
        try { Proto.negotiate(3, 2); fail() } catch (e: ProtocolException) {
            assertEquals("incompatible_version", e.code); assertTrue(e.message.contains("protocol 2"))
        }
    }

    @Test fun urlsAndNames() {
        assertTrue(Proto.validUrl("https://example.com/a?b"))
        assertTrue(Proto.validUrl("mailto:a@b.c"))
        assertFalse(Proto.validUrl("javascript:alert(1)"))
        assertFalse(Proto.validUrl("file:///sdcard"))
        assertEquals("passwd", sanitizeName("../../etc/passwd"))
        assertEquals("c.txt", sanitizeName("a\\b\\c.txt"))
        assertEquals("file", sanitizeName(".."))
        assertEquals("badname.txt", sanitizeName("bad\u0000name\n.txt"))
    }

    // ---------------------------------------------------------------- interop with flickd
    private val v: JSONObject = JSONObject(javaClass.classLoader!!.getResource("test-vectors.json")!!.readText())

    private fun party(o: JSONObject) = FlickCrypto.Party(o.getString("id"), FlickCrypto.unhex(o.getString("fingerprint")), Proto.b64d(o.getString("xpub"), 32))

    @Test fun cryptoMatchesFlickdVectors() {
        val i = v.getJSONObject("initiator"); val r = v.getJSONObject("responder")
        val iPriv = Proto.b64d(i.getString("x25519_private"), 32)
        assertEquals(i.getString("xpub"), Proto.b64e(FlickCrypto.x25519Public(iPriv)))
        val t = FlickCrypto.transcript(party(i), party(r), Proto.b64d(v.getString("nonce_i")), Proto.b64d(v.getString("nonce_r")))
        assertEquals(v.getString("transcript"), FlickCrypto.hex(t))
        val code = v.getInt("code"); val n = Proto.b64d(v.getString("commit_nonce"), 16)
        for (k in 0 until 20) {
            assertEquals(v.getJSONArray("commitments_I").getString(k), FlickCrypto.hex(FlickCrypto.commitment('I', t, k, FlickCrypto.codeBit(code, k), n)))
            assertEquals(v.getJSONArray("commitments_R").getString(k), FlickCrypto.hex(FlickCrypto.commitment('R', t, k, FlickCrypto.codeBit(code, k), n)))
        }
        val key = FlickCrypto.pairKey(iPriv, Proto.b64d(r.getString("xpub"), 32), t)
        assertEquals(v.getString("pair_key"), FlickCrypto.hex(key))
        val rKey = FlickCrypto.pairKey(Proto.b64d(r.getString("x25519_private"), 32), Proto.b64d(i.getString("xpub"), 32), t)
        assertArrayEquals(key, rKey)
        assertEquals(v.getString("confirm_I"), FlickCrypto.hex(FlickCrypto.confirmMac(key, 'I', t)))
        assertEquals(v.getString("confirm_R"), FlickCrypto.hex(FlickCrypto.confirmMac(key, 'R', t)))
        assertEquals(v.getString("auth_proof"), FlickCrypto.hex(FlickCrypto.authProof(key, Proto.b64d(v.getString("challenge")), r.getString("fingerprint"), i.getString("id"))))
    }

    /** Plays the responder side by hand (as flickd would) against the Kotlin initiator. */
    @Test fun initiatorAgainstScriptedResponder() {
        for ((iCode, rCode, ok) in listOf(Triple(424242, 424242, true), Triple(424242, 424243, false))) {
            val i = v.getJSONObject("initiator"); val r = v.getJSONObject("responder")
            val rPriv = Proto.b64d(r.getString("x25519_private"), 32)
            val ini = PairingInitiator(iCode, party(i), Proto.b64d(i.getString("x25519_private"), 32))
            var out = ini.start(party(r))
            val nonceI = Proto.b64d(out[0].second.getString("nonce"), 32)
            val nonceR = ByteArray(32) { 5 }
            val t = FlickCrypto.transcript(party(i), party(r), nonceI, nonceR)
            out = ini.onPairRequest(JSONObject().put("nonce", Proto.b64e(nonceR)))
            var failed = false
            try {
                for (k in 0 until 20) {
                    val cI = Proto.b64d(out[0].second.getString("commit"), 32)
                    val nR = ByteArray(16) { k.toByte() }
                    val cR = FlickCrypto.commitment('R', t, k, FlickCrypto.codeBit(rCode, k), nR)
                    out = ini.onPairConfirm(JSONObject().put("stage", "commit").put("round", k).put("commit", Proto.b64e(cR)))
                    val nI = Proto.b64d(out[0].second.getString("nonce"), 16)
                    if (!FlickCrypto.commitment('I', t, k, FlickCrypto.codeBit(rCode, k), nI).contentEquals(cI)) { failed = true; break }
                    out = ini.onPairConfirm(JSONObject().put("stage", "reveal").put("round", k).put("nonce", Proto.b64e(nR)))
                }
            } catch (e: org.flick.android.proto.PairingFailed) { failed = true }
            assertEquals("codes $iCode/$rCode", !ok, failed)
            if (ok) {
                val key = FlickCrypto.pairKey(rPriv, party(i).xpub, t)
                val macI = Proto.b64d(out[0].second.getString("mac"), 32)
                assertArrayEquals(FlickCrypto.confirmMac(key, 'I', t), macI)
                ini.onPairConfirm(JSONObject().put("stage", "result").put("ok", true).put("mac", Proto.b64e(FlickCrypto.confirmMac(key, 'R', t))))
                assertTrue(ini.done); assertArrayEquals(key, ini.pairKey)
            }
        }
    }
}
