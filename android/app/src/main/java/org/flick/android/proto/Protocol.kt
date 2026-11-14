package org.flick.android.proto

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/** Flick protocol v1 (see /protocol/protocol.md). Pure JVM code: unit-tested without a device. */
object Proto {
    const val VERSION = 1
    const val MIN_VERSION = 1
    const val CHUNK_SIZE = 256 * 1024
    const val HEADER_SIZE = 32
    const val MAX_JSON = 64 * 1024
    const val MAX_TEXT_BYTES = 48 * 1024
    const val MAX_URL_BYTES = 8 * 1024
    const val ACK_EVERY = 4L * 1024 * 1024
    const val MAX_UNACKED = 16L * 1024 * 1024
    const val PATH = "/flick"
    const val SUBPROTOCOL = "flick.v1"
    const val SERVICE_TYPE = "_flick._tcp."
    val MAGIC = byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'K'.code.toByte(), '1'.code.toByte())

    val TYPES = setOf(
        "hello", "pair_request", "pair_confirm", "offer", "accept", "decline", "chunk", "done",
        "cancel", "ping", "text", "url", "device_list", "error",
    )

    private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val HEX64_RE = Regex("^[0-9a-f]{64}$")
    private val B64_RE = Regex("^[A-Za-z0-9_-]*$")

    fun isUuid(s: Any?) = s is String && UUID_RE.matches(s)
    fun isHex64(s: Any?) = s is String && HEX64_RE.matches(s)

    fun b64e(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    fun b64d(s: String, len: Int? = null): ByteArray {
        if (!B64_RE.matches(s)) throw ProtocolException("bad_frame", "invalid base64url field")
        val out = try {
            Base64.getUrlDecoder().decode(s)
        } catch (e: IllegalArgumentException) {
            throw ProtocolException("bad_frame", "invalid base64url field")
        }
        if (len != null && out.size != len) throw ProtocolException("bad_frame", "field must be $len bytes")
        return out
    }

    fun newId(): String = UUID.randomUUID().toString()

    fun negotiate(peerProtocol: Int, peerMin: Int): Int {
        val agreed = minOf(VERSION, peerProtocol)
        if (agreed < MIN_VERSION || agreed < peerMin) {
            val msg = if (peerMin > VERSION)
                "This device speaks Flick protocol $VERSION. The other device needs protocol $peerMin or later. Update this app."
            else
                "This app needs Flick protocol $MIN_VERSION or later. The other device speaks protocol $peerProtocol. Update the other device."
            throw ProtocolException("incompatible_version", msg)
        }
        return agreed
    }

    fun validUrl(url: String): Boolean {
        val l = url.trim().lowercase()
        if (l.startsWith("mailto:")) return l.length > 7
        return Regex("^https?://[^\\s/?#]+.*").matches(l) && url.none { it == ' ' || it == '\n' || it == '\r' || it == '\t' }
    }

    // ------------------------------------------------------------ binary chunks
    fun packChunk(transferId: String, index: Int, offset: Long, data: ByteArray, len: Int = data.size): ByteArray {
        require(len in 1..CHUNK_SIZE) { "chunk data must be 1..$CHUNK_SIZE bytes" }
        val u = UUID.fromString(transferId)
        val buf = ByteBuffer.allocate(HEADER_SIZE + len)
        buf.put(MAGIC).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits)
        buf.putInt(index).putLong(offset).put(data, 0, len)
        return buf.array()
    }

    data class Chunk(val transferId: String, val index: Int, val offset: Long, val data: ByteArray, val dataOffset: Int) {
        val length get() = data.size - dataOffset
    }

    fun unpackChunk(frame: ByteArray): Chunk {
        if (frame.size <= HEADER_SIZE || frame.size > HEADER_SIZE + CHUNK_SIZE)
            throw ProtocolException("bad_frame", "chunk frame size")
        val buf = ByteBuffer.wrap(frame)
        val magic = ByteArray(4).also { buf.get(it) }
        if (!magic.contentEquals(MAGIC)) throw ProtocolException("bad_frame", "chunk magic")
        val tid = UUID(buf.long, buf.long).toString()
        val index = buf.int
        val offset = buf.long
        if (index < 0 || offset < 0) throw ProtocolException("bad_frame", "chunk header")
        return Chunk(tid, index, offset, frame, HEADER_SIZE)
    }
}

class ProtocolException(val code: String, override val message: String) : Exception(message)

data class Frame(
    val type: String,
    val payload: JSONObject,
    val id: String,
    val from: String,
    val to: String?,
    val timestamp: Long,
) {
    fun toJson(): String = JSONObject()
        .put("type", type).put("id", id).put("from", from)
        .put("to", to ?: JSONObject.NULL).put("timestamp", timestamp)
        .put("payload", payload).toString()

    companion object {
        fun make(type: String, payload: JSONObject, from: String, to: String?): Frame {
            require(type in Proto.TYPES) { "unknown frame type" }
            return Frame(type, payload, Proto.newId(), from, to, System.currentTimeMillis())
        }

        fun parse(text: String): Frame {
            if (text.toByteArray().size > Proto.MAX_JSON) throw ProtocolException("bad_frame", "frame too large")
            val o = try {
                JSONObject(text)
            } catch (e: JSONException) {
                throw ProtocolException("bad_frame", "frame is not a JSON object")
            }
            val type = o.opt("type") as? String ?: throw ProtocolException("bad_frame", "missing type")
            val id = o.opt("id")
            val from = o.opt("from")
            if (!Proto.isUuid(id) || !Proto.isUuid(from)) throw ProtocolException("bad_frame", "missing id or from")
            val toRaw = o.opt("to")
            val to = if (toRaw == null || toRaw == JSONObject.NULL) null else toRaw as? String
            if (to != null && !Proto.isUuid(to)) throw ProtocolException("bad_frame", "invalid to")
            val ts = o.opt("timestamp")
            if (ts !is Number || ts is Double || ts.toLong() < 0) throw ProtocolException("bad_frame", "invalid timestamp")
            val payload = o.opt("payload") as? JSONObject ?: throw ProtocolException("bad_frame", "payload must be an object")
            if (type !in Proto.TYPES) throw ProtocolException("unknown_type", "unknown frame type")
            validate(type, payload)
            return Frame(type, payload, id as String, from as String, to, ts.toLong())
        }

        private fun str(p: JSONObject, k: String): String =
            p.opt(k) as? String ?: throw ProtocolException("bad_frame", "missing or invalid field $k")

        private fun int(p: JSONObject, k: String): Long {
            val v = p.opt(k)
            if (v !is Number || v is Double || v is Float) throw ProtocolException("bad_frame", "missing or invalid field $k")
            if (v.toLong() < 0) throw ProtocolException("bad_frame", "$k must be >= 0")
            return v.toLong()
        }

        private fun arr(p: JSONObject, k: String): JSONArray =
            p.opt(k) as? JSONArray ?: throw ProtocolException("bad_frame", "missing or invalid field $k")

        private fun tid(p: JSONObject) {
            if (!Proto.isUuid(p.opt("transfer_id"))) throw ProtocolException("bad_frame", "transfer_id")
        }

        private fun round(p: JSONObject) {
            if (int(p, "round") > 19) throw ProtocolException("bad_frame", "round out of range")
        }

        fun validate(type: String, p: JSONObject) {
            when (type) {
                "hello" -> {
                    int(p, "protocol"); int(p, "min_protocol")
                    val name = str(p, "name")
                    if (name.isEmpty() || name.length > 63) throw ProtocolException("bad_frame", "name length")
                    if (p.opt("platform") !in setOf("linux", "android")) throw ProtocolException("bad_frame", "platform")
                    str(p, "app_version")
                    if (!Proto.isHex64(p.opt("fingerprint"))) throw ProtocolException("bad_frame", "fingerprint")
                    Proto.b64d(str(p, "xpub"), 32)
                    if (p.has("challenge")) Proto.b64d(str(p, "challenge"), 32)
                    if (p.has("proof")) Proto.b64d(str(p, "proof"), 32)
                }
                "pair_request" -> Proto.b64d(str(p, "nonce"), 32)
                "pair_confirm" -> when (p.opt("stage")) {
                    "commit" -> { round(p); Proto.b64d(str(p, "commit"), 32) }
                    "reveal" -> { round(p); Proto.b64d(str(p, "nonce"), 16) }
                    "result" -> {
                        val ok = p.opt("ok") as? Boolean ?: throw ProtocolException("bad_frame", "ok")
                        if (ok) Proto.b64d(str(p, "mac"), 32)
                    }
                    else -> throw ProtocolException("bad_frame", "pair_confirm stage")
                }
                "offer" -> {
                    tid(p)
                    val files = arr(p, "files")
                    if (files.length() !in 1..1000) throw ProtocolException("bad_frame", "file count")
                    var total = 0L
                    for (i in 0 until files.length()) {
                        val f = files.opt(i) as? JSONObject ?: throw ProtocolException("bad_frame", "file entry")
                        if (int(f, "index") != i.toLong()) throw ProtocolException("bad_frame", "file index order")
                        val n = str(f, "name")
                        if (n.isEmpty() || n.length > 1024) throw ProtocolException("bad_frame", "file name length")
                        total += int(f, "size")
                        if (!Proto.isHex64(f.opt("sha256"))) throw ProtocolException("bad_frame", "sha256")
                    }
                    if (int(p, "total_size") != total) throw ProtocolException("bad_frame", "total_size mismatch")
                }
                "accept" -> {
                    tid(p)
                    val r = arr(p, "resume")
                    for (i in 0 until r.length()) {
                        val e = r.opt(i) as? JSONObject ?: throw ProtocolException("bad_frame", "resume entry")
                        int(e, "index"); int(e, "offset")
                    }
                }
                "decline", "cancel" -> { tid(p); str(p, "reason") }
                "chunk" -> { tid(p); int(p, "index"); int(p, "received") }
                "done" -> if (p.has("ref")) {
                    if (!Proto.isUuid(p.opt("ref"))) throw ProtocolException("bad_frame", "ref")
                } else {
                    tid(p); int(p, "index")
                    if (p.has("status")) {
                        if (p.opt("status") !in setOf("verified", "hash_mismatch")) throw ProtocolException("bad_frame", "status")
                    } else {
                        int(p, "size")
                        if (!Proto.isHex64(p.opt("sha256"))) throw ProtocolException("bad_frame", "sha256")
                    }
                }
                "text" -> if (str(p, "text").toByteArray().size > Proto.MAX_TEXT_BYTES) throw ProtocolException("bad_frame", "text too long")
                "url" -> if (str(p, "url").toByteArray().size > Proto.MAX_URL_BYTES) throw ProtocolException("bad_frame", "url too long")
                "device_list" -> {
                    val d = arr(p, "devices")
                    for (i in 0 until d.length()) {
                        val e = d.opt(i) as? JSONObject ?: throw ProtocolException("bad_frame", "device entry")
                        if (!Proto.isUuid(e.opt("id"))) throw ProtocolException("bad_frame", "device id")
                    }
                }
                "error" -> { str(p, "code"); str(p, "message") }
                "ping" -> if (p.has("reply_to") && !Proto.isUuid(p.opt("reply_to"))) throw ProtocolException("bad_frame", "reply_to")
            }
        }
    }
}

/** Safe base name for received files (protocol.md section 9). */
fun sanitizeName(raw: String): String {
    var n = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFC)
    n = n.replace('\\', '/').substringAfterLast('/')
    n = n.filter { !it.isISOControl() }
    n = n.replace(Regex("[<>:\"|?*]"), "_").trim().trim('.')
    if (n.isEmpty()) n = "file"
    while (n.toByteArray().size > 200) n = n.dropLast(1)
    return n
}
