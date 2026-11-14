package org.flick.android.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.flick.android.BuildConfig
import org.flick.android.data.PairedDesktop
import org.flick.android.proto.FlickCrypto
import org.flick.android.proto.Frame
import org.flick.android.proto.PairingFailed
import org.flick.android.proto.PairingInitiator
import org.flick.android.proto.Proto
import org.flick.android.proto.ProtocolException
import org.json.JSONObject
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** What a connection needs to know about this phone. */
interface LocalIdentity {
    val deviceId: String
    val name: String
    val fingerprint: String
    val xPrivate: ByteArray
    val xPublic: ByteArray
}

class FlickException(val code: String, override val message: String) : Exception(message)

const val NOT_REACHABLE = "not reachable on this network"

/**
 * Trust comes from fingerprint pinning, not the CA system (security.md): before pairing any
 * certificate is accepted and its fingerprint recorded; after pairing only the pinned one is.
 */
private class PinningTrust(private val pinned: String?) : X509TrustManager {
    @Volatile var observed: String? = null

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
        val fp = FlickCrypto.hex(FlickCrypto.sha256(chain[0].encoded))
        observed = fp
        if (pinned != null && fp != pinned) throw CertificateException("certificate fingerprint does not match the paired desktop")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String?) =
        throw CertificateException("client certificates are not used")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private sealed interface Incoming {
    data class Text(val s: String) : Incoming
    class Binary(val b: ByteArray) : Incoming
    data class Closed(val code: Int, val reason: String, val error: Throwable?) : Incoming
}

/** One TLS WebSocket to a desktop. The phone is always the initiator. */
class Connection(
    private val me: LocalIdentity,
    val host: String,
    val port: Int,
    private val pinned: String?,
) {
    private val trust = PinningTrust(pinned)
    private val inbox = Channel<Incoming>(capacity = 64)
    private lateinit var ws: WebSocket
    private val opened = CompletableDeferred<Unit>()
    var peerId: String? = null
        private set
    var peerName: String = ""
        private set
    var peerPlatform: String = "linux"
        private set
    @Volatile var closed = false
        private set
    /** Last time anything arrived (ms, elapsedRealtime-free wall clock is fine for staleness). */
    @Volatile var lastRx = System.currentTimeMillis()
        private set

    private val client: OkHttpClient by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trust), null)
        OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, trust)
            .hostnameVerifier { _, _ -> true } // identity is the pinned fingerprint
            .connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(TlsVersion.TLS_1_3).build()))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(0, TimeUnit.SECONDS)
            .build()
    }

    suspend fun open() {
        val hostPart = if (host.contains(':')) "[$host]" else host
        val req = Request.Builder().url("https://$hostPart:$port${Proto.PATH}")
            .header("Sec-WebSocket-Protocol", Proto.SUBPROTOCOL).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                inbox.trySendBlocking(Incoming.Text(text))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Blocking here applies TCP backpressure when the consumer is slower than the network.
                inbox.trySendBlocking(Incoming.Binary(bytes.toByteArray()))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                finish(Incoming.Closed(code, reason, null))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(Incoming.Closed(code, reason, null))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                opened.completeExceptionally(t)
                finish(Incoming.Closed(1006, t.javaClass.simpleName, t))
            }
        })
        try {
            withTimeout(6000) { opened.await() }
        } catch (e: Exception) {
            close()
            if (e.cause is CertificateException || e is javax.net.ssl.SSLHandshakeException && pinned != null)
                throw FlickException("fingerprint", "The desktop presented a different certificate than the one paired. Pair again.")
            throw FlickException("not_reachable", NOT_REACHABLE)
        }
    }

    private fun finish(c: Incoming.Closed) {
        if (!closed) {
            closed = true
            inbox.trySend(c)
            inbox.close()
        }
    }

    fun send(type: String, payload: JSONObject): String {
        val f = Frame.make(type, payload, me.deviceId, peerId)
        if (!ws.send(f.toJson())) throw FlickException("not_reachable", NOT_REACHABLE)
        return f.id
    }

    fun sendBinary(data: ByteArray): Boolean = ws.send(data.toByteString())

    fun queueSize(): Long = ws.queueSize()

    fun close(code: Int = 1000, reason: String = "") {
        if (::ws.isInitialized) ws.close(code, reason.take(120))
        finish(Incoming.Closed(code, reason, null))
    }

    /** Next message: a Frame, a ByteArray chunk, or null when the connection closed. */
    suspend fun receive(): Any? {
        val next = inbox.receiveCatching().getOrNull() ?: return null
        lastRx = System.currentTimeMillis()
        return when (val m = next) {
            is Incoming.Text -> Frame.parse(m.s)
            is Incoming.Binary -> m.b
            is Incoming.Closed -> null
        }
    }

    private suspend fun recvFrame(timeoutMs: Long = 30_000): Frame {
        val m = withTimeout(timeoutMs) { receive() } ?: throw FlickException("not_reachable", NOT_REACHABLE)
        if (m !is Frame) throw ProtocolException("bad_frame", "binary frame before authentication")
        if (m.type == "error") throw FlickException(m.payload.optString("code", "internal"), m.payload.optString("message"))
        return m
    }

    private fun hello(extra: JSONObject.() -> Unit = {}) = JSONObject()
        .put("protocol", Proto.VERSION).put("min_protocol", Proto.MIN_VERSION)
        .put("name", me.name.take(63).ifEmpty { "Android" }).put("platform", "android")
        .put("app_version", BuildConfig.VERSION_NAME).put("fingerprint", me.fingerprint)
        .put("xpub", Proto.b64e(me.xPublic)).apply(extra)

    /**
     * Handshake (protocol.md section 5). With [code], runs pairing and returns the new record;
     * otherwise authenticates with [paired] and returns it. Throws FlickException on refusal.
     */
    suspend fun handshake(paired: PairedDesktop?, code: Int?): PairedDesktop {
        val h = recvFrame(10_000)
        if (h.type != "hello") throw ProtocolException("bad_frame", "expected hello")
        val p = h.payload
        try {
            Proto.negotiate(p.getInt("protocol"), p.getInt("min_protocol"))
        } catch (e: ProtocolException) {
            runCatching { send("error", JSONObject().put("code", e.code).put("message", e.message)) }
            close(4002, "incompatible")
            throw FlickException(e.code, e.message)
        }
        val observed = trust.observed ?: throw FlickException("fingerprint", "no certificate seen")
        if (p.getString("fingerprint") != observed) {
            close(4005, "fingerprint mismatch")
            throw FlickException("fingerprint", "The desktop's certificate does not match its hello.")
        }
        if (h.from == me.deviceId) throw FlickException("bad_frame", "connected to self")
        peerId = h.from
        peerName = p.getString("name")
        peerPlatform = p.getString("platform")
        val challenge = Proto.b64d(p.getString("challenge"), 32)

        val record: PairedDesktop
        if (code == null) {
            val rec = paired ?: throw FlickException("not_paired", "Not paired with this desktop.")
            if (rec.id != h.from || rec.fingerprint != observed || rec.xpub != p.getString("xpub")) {
                close(4005, "fingerprint mismatch")
                throw FlickException("fingerprint", "The desktop presented a different identity than the one paired. Pair again.")
            }
            val proof = FlickCrypto.authProof(Proto.b64d(rec.pairKey, 32), challenge, observed, me.deviceId)
            send("hello", hello { put("proof", Proto.b64e(proof)) })
            record = rec.copy(name = peerName, lastHost = host, lastPort = port)
        } else {
            send("hello", hello())
            val own = FlickCrypto.Party(me.deviceId, FlickCrypto.unhex(me.fingerprint), me.xPublic)
            val peer = FlickCrypto.Party(h.from, FlickCrypto.unhex(observed), Proto.b64d(p.getString("xpub"), 32))
            val machine = PairingInitiator(code, own, me.xPrivate)
            try {
                var out = machine.start(peer)
                while (true) {
                    out.forEach { (t, pl) -> send(t, pl) }
                    if (machine.done) break
                    val f = recvFrame()
                    out = when (f.type) {
                        "pair_request" -> machine.onPairRequest(f.payload)
                        "pair_confirm" -> machine.onPairConfirm(f.payload)
                        "ping" -> emptyList()
                        else -> throw PairingFailed("unexpected frame during pairing")
                    }
                }
            } catch (e: PairingFailed) {
                runCatching { send("pair_confirm", JSONObject().put("stage", "result").put("ok", false)) }
                close(4004, "pairing failed")
                throw FlickException("pairing_failed", "Pairing failed. Get a new code on the desktop and try again.")
            } catch (e: FlickException) {
                if (e.code == "pairing_failed") throw FlickException("pairing_failed", "Pairing failed. Get a new code on the desktop and try again.")
                throw e
            }
            record = PairedDesktop(h.from, peerName, peerPlatform, observed, p.getString("xpub"),
                Proto.b64e(machine.pairKey!!), System.currentTimeMillis(), host, port)
        }
        val dl = recvFrame()
        if (dl.type != "device_list") throw ProtocolException("bad_frame", "expected device_list")
        return record
    }
}
