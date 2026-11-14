package org.flick.android.proto

import org.bouncycastle.math.ec.rfc7748.X25519
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Pairing math shared with flickd (protocol.md section 6). Pure JVM; vectors are checked in unit tests. */
object FlickCrypto {
    const val ROUNDS = 20
    val random = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { mac.update(it) }
        return mac.doFinal()
    }

    /** RFC 5869 HKDF-SHA256. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < len) {
            t = hmac(prk, t, info, byteArrayOf(i.toByte()))
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(len)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // ------------------------------------------------------------ X25519
    fun x25519Generate(): ByteArray = ByteArray(32).also { X25519.generatePrivateKey(random, it) }

    fun x25519Public(priv: ByteArray): ByteArray = ByteArray(32).also { X25519.generatePublicKey(priv, 0, it, 0) }

    fun x25519Shared(priv: ByteArray, peerPub: ByteArray): ByteArray {
        val out = ByteArray(32)
        if (!X25519.calculateAgreement(priv, 0, peerPub, 0, out, 0)) throw SecurityException("low-order X25519 public key")
        return out
    }

    // ------------------------------------------------------------ pairing
    data class Party(val deviceId: String, val fingerprint: ByteArray, val xpub: ByteArray)

    private fun lp(b: ByteArray): ByteArray = ByteBuffer.allocate(2 + b.size).putShort(b.size.toShort()).put(b).array()

    fun transcript(initiator: Party, responder: Party, nonceI: ByteArray, nonceR: ByteArray): ByteArray {
        require(initiator.fingerprint.size == 32 && responder.fingerprint.size == 32)
        require(initiator.xpub.size == 32 && responder.xpub.size == 32)
        require(nonceI.size == 32 && nonceR.size == 32)
        return sha256(
            "flick-pair-v1".toByteArray(),
            lp(initiator.deviceId.toByteArray()), lp(responder.deviceId.toByteArray()),
            initiator.fingerprint, responder.fingerprint,
            initiator.xpub, responder.xpub,
            nonceI, nonceR,
        )
    }

    fun codeBit(code: Int, k: Int) = (code shr k) and 1

    fun commitment(role: Char, t: ByteArray, k: Int, bit: Int, nonce: ByteArray): ByteArray {
        require(role == 'I' || role == 'R'); require(bit == 0 || bit == 1); require(nonce.size == 16)
        return sha256(byteArrayOf(role.code.toByte()), t, byteArrayOf(k.toByte(), bit.toByte()), nonce)
    }

    fun pairKey(ownPriv: ByteArray, peerPub: ByteArray, t: ByteArray): ByteArray =
        hkdf(x25519Shared(ownPriv, peerPub), t, "flick pair key v1".toByteArray(), 32)

    fun confirmMac(pairKey: ByteArray, role: Char, t: ByteArray): ByteArray =
        hmac(pairKey, "flick-confirm-$role".toByteArray(), t)

    fun authProof(pairKey: ByteArray, challenge: ByteArray, responderFpHex: String, initiatorId: String): ByteArray =
        hmac(pairKey, "flick-auth-v1".toByteArray(), challenge, unhex(responderFpHex), initiatorId.toByteArray())

    fun parseCode(s: String): Int {
        val c = s.filter { it.isDigit() }
        require(c.length == 6 && s.trim().all { it.isDigit() || it == ' ' || it == '-' }) { "The code has 6 digits." }
        return c.toInt()
    }
}

class PairingFailed(message: String) : Exception(message)

/**
 * Initiator side of the commit-and-reveal pairing (the phone is always the initiator).
 * Sans-IO: feed payloads in, get (type, payload) pairs out.
 */
class PairingInitiator(
    private val code: Int,
    private val own: FlickCrypto.Party,
    private val ownPriv: ByteArray,
    private val rng: (Int) -> ByteArray = FlickCrypto::randomBytes,
) {
    private enum class S { START, AWAIT_NONCE, AWAIT_COMMIT, AWAIT_REVEAL, AWAIT_RESULT, DONE }

    private var state = S.START
    private val nonceI = rng(32)
    private lateinit var peer: FlickCrypto.Party
    lateinit var transcript: ByteArray
        private set
    var round = 0
        private set
    private var ownNonce = ByteArray(0)
    private var peerCommit: ByteArray? = null
    var pairKey: ByteArray? = null
        private set
    val done get() = state == S.DONE

    init {
        require(code in 0 until 1_000_000)
    }

    fun start(responder: FlickCrypto.Party): List<Pair<String, org.json.JSONObject>> {
        if (state != S.START) throw PairingFailed("already started")
        peer = responder
        state = S.AWAIT_NONCE
        return listOf("pair_request" to org.json.JSONObject().put("nonce", Proto.b64e(nonceI)))
    }

    private fun commit(): Pair<String, org.json.JSONObject> {
        ownNonce = rng(16)
        val c = FlickCrypto.commitment('I', transcript, round, FlickCrypto.codeBit(code, round), ownNonce)
        return "pair_confirm" to org.json.JSONObject().put("stage", "commit").put("round", round).put("commit", Proto.b64e(c))
    }

    fun onPairRequest(p: org.json.JSONObject): List<Pair<String, org.json.JSONObject>> {
        if (state != S.AWAIT_NONCE) throw PairingFailed("unexpected pair_request")
        transcript = FlickCrypto.transcript(own, peer, nonceI, Proto.b64d(p.getString("nonce"), 32))
        state = S.AWAIT_COMMIT
        return listOf(commit())
    }

    fun onPairConfirm(p: org.json.JSONObject): List<Pair<String, org.json.JSONObject>> {
        val stage = p.optString("stage")
        if (stage == "result" && !p.optBoolean("ok")) throw PairingFailed("The desktop rejected the code.")
        when {
            state == S.AWAIT_COMMIT && stage == "commit" -> {
                if (p.getInt("round") != round) throw PairingFailed("round out of order")
                peerCommit = Proto.b64d(p.getString("commit"), 32)
                state = S.AWAIT_REVEAL
                return listOf("pair_confirm" to org.json.JSONObject().put("stage", "reveal").put("round", round).put("nonce", Proto.b64e(ownNonce)))
            }
            state == S.AWAIT_REVEAL && stage == "reveal" -> {
                if (p.getInt("round") != round) throw PairingFailed("round out of order")
                val n = Proto.b64d(p.getString("nonce"), 16)
                val expect = FlickCrypto.commitment('R', transcript, round, FlickCrypto.codeBit(code, round), n)
                if (!FlickCrypto.constantTimeEquals(expect, peerCommit ?: ByteArray(0))) throw PairingFailed("code mismatch")
                round++
                if (round < FlickCrypto.ROUNDS) {
                    state = S.AWAIT_COMMIT
                    return listOf(commit())
                }
                val key = FlickCrypto.pairKey(ownPriv, peer.xpub, transcript)
                pairKey = key
                state = S.AWAIT_RESULT
                val mac = FlickCrypto.confirmMac(key, 'I', transcript)
                return listOf("pair_confirm" to org.json.JSONObject().put("stage", "result").put("ok", true).put("mac", Proto.b64e(mac)))
            }
            state == S.AWAIT_RESULT && stage == "result" -> {
                val mac = Proto.b64d(p.getString("mac"), 32)
                if (!FlickCrypto.constantTimeEquals(mac, FlickCrypto.confirmMac(pairKey!!, 'R', transcript))) {
                    pairKey = null
                    throw PairingFailed("key confirmation failed")
                }
                state = S.DONE
                return emptyList()
            }
        }
        throw PairingFailed("unexpected pair_confirm $stage")
    }
}
