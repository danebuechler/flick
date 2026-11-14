package org.flick.android.net

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.flick.android.BuildConfig
import org.flick.android.data.PairedDesktop
import org.flick.android.data.SecureStore
import org.flick.android.data.Settings
import org.flick.android.proto.FlickCrypto
import org.flick.android.proto.Frame
import org.flick.android.proto.Proto
import org.flick.android.proto.ProtocolException
import org.flick.android.proto.sanitizeName
import org.flick.android.service.Notifier
import org.flick.android.service.TransferService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "Flick"

/** A file to send: either a content Uri (share sheet, picker) or a file in Flick's own storage. */
data class Source(val uri: Uri?, val file: File?, val name: String, val size: Long, val mime: String) {
    fun open(ctx: Context): InputStream = file?.inputStream() ?: ctx.contentResolver.openInputStream(uri!!)
        ?: throw java.io.IOException("cannot open item")
}

sealed interface ShareItem {
    val key: String

    data class Files(val files: List<Source>, override val key: String = Proto.newId()) : ShareItem
    data class Text(val text: String, override val key: String = Proto.newId()) : ShareItem
    data class Link(val url: String, override val key: String = Proto.newId()) : ShareItem
}

data class DeviceUi(
    val id: String,
    val name: String,
    val platform: String,
    val paired: Boolean,
    val online: Boolean,
    val host: String?,
    val port: Int?,
    val revoked: Boolean = false,
) {
    val status: String get() = when {
        online -> "online"
        revoked -> "removed by the desktop, pair again"
        else -> NOT_REACHABLE
    }
}

data class TransferUi(
    val id: String,
    val outgoing: Boolean,
    val peerId: String,
    val peerName: String,
    val kind: String, // files, text, url
    val title: String,
    val done: Long,
    val total: Long,
    val state: String, // waiting, running, done, failed
    val detail: String = "",
    val time: Long = System.currentTimeMillis(),
    val content: String? = null,
    val savedUri: Uri? = null,
)

sealed interface UiEvent {
    data class Sent(val itemKey: String, val transferId: String) : UiEvent
    data class Failed(val itemKey: String?, val message: String) : UiEvent
    data class Paired(val name: String) : UiEvent
}

private class OutFile(val index: Int, val src: Source, val sha256: String)

private class OutJob(val id: String, val peerId: String, val files: List<OutFile>) {
    val acked = LongArray(files.size)
    val verified = mutableSetOf<Int>()
    var sender: Job? = null
    @Volatile var state = "offered"
    val total get() = files.sumOf { it.src.size }
}

private class InFile(val index: Int, val name: String, val size: Long, val sha256: String, val mime: String) {
    var received = 0L
    var raf: RandomAccessFile? = null
    var lastAck = 0L
    var status = "pending"
    var saved: Uri? = null
}

private class InJob(val id: String, val peerId: String, val files: List<InFile>, val dir: File) {
    val total get() = files.sumOf { it.size }
    fun part(i: Int) = File(dir, "$id.$i.part")
    val stateFile get() = File(dir, "$id.json")
    fun done() = files.sumOf { it.received }
    fun closeAll() = files.forEach { f -> runCatching { f.raf?.close() }; f.raf = null }
}

class Repository(val app: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val store = SecureStore(app)
    private val _settings = MutableStateFlow(store.settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    val identity = object : LocalIdentity {
        override val deviceId get() = store.deviceId
        override val name get() = _settings.value.deviceName
        override val fingerprint get() = store.fingerprint
        override val xPrivate get() = store.xPrivate
        override val xPublic get() = store.xPublic
    }

    private val discovered = ConcurrentHashMap<String, Discovered>()
    private val conns = ConcurrentHashMap<String, Connection>()
    private val revoked = ConcurrentHashMap.newKeySet<String>()
    private val connectLocks = ConcurrentHashMap<String, Mutex>()
    private val outJobs = ConcurrentHashMap<String, OutJob>()
    private val inJobs = ConcurrentHashMap<String, InJob>()
    private val textWaiters = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val progressAt = ConcurrentHashMap<String, Long>()
    private val ackSignal = ConcurrentHashMap<String, Long>()

    private val _devices = MutableStateFlow<List<DeviceUi>>(emptyList())
    val devices: StateFlow<List<DeviceUi>> = _devices.asStateFlow()
    private val _transfers = MutableStateFlow<List<TransferUi>>(emptyList())
    val transfers: StateFlow<List<TransferUi>> = _transfers.asStateFlow()
    private val _wifiOk = MutableStateFlow(false)
    val wifiOk: StateFlow<Boolean> = _wifiOk.asStateFlow()
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private val partialDir = File(app.filesDir, "partial").apply { mkdirs() }
    private val discovery = Discovery(app, ::onFound, ::onLost)
    private var started = false

    // ------------------------------------------------------------ lifecycle
    fun start() {
        if (started) return
        started = true
        refreshDevices()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        _wifiOk.value = cm.getNetworkCapabilities(cm.activeNetwork)?.let(::isLocal) ?: false
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = setWifi(isLocal(caps))
            override fun onLost(network: Network) = setWifi(false)
        })
        if (_wifiOk.value) discovery.start()
        scope.launch { reconnectLoop() }
        cleanupPartials()
    }

    /** Called again after the user grants the nearby-devices permission. */
    fun restartDiscovery() {
        discovery.stop()
        if (_wifiOk.value) discovery.start()
    }

    /**
     * The app came to the front. Android may have frozen it in the background, which leaves
     * sockets dead without a close. Drop connections that have been silent longer than two
     * keepalive intervals and reconnect to every paired desktop right away.
     */
    fun onForeground() {
        if (!started || !_wifiOk.value) return
        val now = System.currentTimeMillis()
        for (c in conns.values) if (now - c.lastRx > 32_000) {
            Log.i(TAG, "connection to ${c.peerId?.take(8)} went stale in the background; reconnecting")
            c.close(1001, "stale")
        }
        restartDiscovery()
        for (rec in store.pairings()) if (conns[rec.id]?.closed != false && rec.id !in revoked) scope.launch { tryConnect(rec.id) }
    }

    private fun isLocal(c: NetworkCapabilities) =
        c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

    private fun setWifi(ok: Boolean) {
        if (_wifiOk.value == ok) return
        _wifiOk.value = ok
        Log.i(TAG, if (ok) "local network available" else "no local network: devices $NOT_REACHABLE")
        if (ok) discovery.start() else {
            discovery.stop()
            discovered.clear()
            conns.values.forEach { it.close(1001, "network changed") }
        }
        refreshDevices()
    }

    private suspend fun reconnectLoop() {
        while (scope.isActive) {
            if (_wifiOk.value) {
                for (rec in store.pairings()) {
                    if (!conns.containsKey(rec.id) && rec.id !in revoked) scope.launch { tryConnect(rec.id) }
                }
            }
            delay(4000)
        }
    }

    private fun onFound(d: Discovered) {
        if (d.id == identity.deviceId) return
        discovered[d.id] = d
        refreshDevices()
        if (store.pairings().any { it.id == d.id } && !conns.containsKey(d.id)) scope.launch { tryConnect(d.id) }
    }

    private fun onLost(id: String) {
        discovered.remove(id)
        refreshDevices()
    }

    private fun refreshDevices() {
        val paired = store.pairings()
        val out = mutableListOf<DeviceUi>()
        for (p in paired) {
            val d = discovered[p.id]
            out += DeviceUi(p.id, conns[p.id]?.peerName?.ifEmpty { null } ?: p.name, p.platform, true,
                conns[p.id]?.closed == false && _wifiOk.value, d?.host ?: p.lastHost, d?.port ?: p.lastPort, p.id in revoked)
        }
        for (d in discovered.values) if (paired.none { it.id == d.id } && d.platform == "linux")
            out += DeviceUi(d.id, d.name, d.platform, false, false, d.host, d.port)
        _devices.value = out.sortedWith(compareBy({ !it.paired }, { !it.online }, { it.name.lowercase() }))
    }

    // ------------------------------------------------------------ connections
    /** Connect to a paired desktop. Background retries skip if a connect is running; sends wait for it. */
    suspend fun tryConnect(id: String, wait: Boolean = false): Boolean {
        val lock = connectLocks.getOrPut(id) { Mutex() }
        if (lock.isLocked && !wait) return false
        return lock.withLock {
            if (conns[id]?.closed == false) return@withLock true
            val rec = store.pairings().firstOrNull { it.id == id } ?: return@withLock false
            val d = discovered[id]
            val candidates = listOfNotNull(d?.let { it.host to it.port }, rec.lastHost?.let { h -> rec.lastPort?.let { h to it } }).distinct()
            for ((host, port) in candidates) {
                val c = Connection(identity, host, port, rec.fingerprint)
                try {
                    c.open()
                    val updated = c.handshake(rec, null)
                    store.putPairing(updated)
                    attach(c)
                    return@withLock true
                } catch (e: FlickException) {
                    c.close()
                    if (e.code == "not_paired") {
                        revoked += id
                        Log.i(TAG, "desktop ${id.take(8)} removed this pairing")
                        refreshDevices()
                        return@withLock false
                    }
                    if (e.code == "fingerprint") Log.w(TAG, "desktop ${id.take(8)}: certificate mismatch")
                } catch (e: Exception) {
                    c.close()
                    Log.d(TAG, "connect ${id.take(8)} failed: ${e.javaClass.simpleName}")
                }
            }
            false
        }
    }

    suspend fun pair(host: String, port: Int, code: String): PairedDesktop = withContext(Dispatchers.IO) { pairIo(host, port, code) }

    private suspend fun pairIo(host: String, port: Int, code: String): PairedDesktop {
        if (!_wifiOk.value) throw FlickException("not_reachable", NOT_REACHABLE)
        val c = Connection(identity, host, port, null)
        val digits = try {
            FlickCrypto.parseCode(code)
        } catch (e: IllegalArgumentException) {
            throw FlickException("bad_code", "The code has 6 digits.")
        }
        try {
            c.open()
            val rec = c.handshake(null, digits)
            store.putPairing(rec)
            revoked -= rec.id
            val s = _settings.value
            if (s.defaultTarget == null) saveSettings(s.copy(defaultTarget = rec.id, lastUsed = s.lastUsed ?: rec.id))
            attach(c)
            Log.i(TAG, "paired with desktop ${rec.id.take(8)}")
            _events.tryEmit(UiEvent.Paired(rec.name))
            return rec
        } catch (e: FlickException) {
            c.close()
            throw e
        } catch (e: ProtocolException) {
            c.close()
            throw FlickException(e.code, "The desktop sent an unexpected reply. Try again.")
        } catch (e: Exception) {
            c.close()
            throw FlickException("not_reachable", NOT_REACHABLE)
        }
    }

    private fun attach(c: Connection) {
        val id = c.peerId!!
        conns.put(id, c)?.takeIf { it !== c }?.close(4009, "duplicate")
        Log.i(TAG, "desktop ${id.take(8)} online")
        refreshDevices()
        scope.launch { readLoop(c) }
        scope.launch { keepalive(c) }
        for (job in outJobs.values) if (job.peerId == id && job.state in setOf("waiting", "offered")) offer(c, job)
    }

    private suspend fun keepalive(c: Connection) {
        while (!c.closed) {
            delay(15_000)
            if (!c.closed) runCatching { c.send("ping", JSONObject()) }
        }
    }

    private suspend fun readLoop(c: Connection) {
        val id = c.peerId!!
        try {
            while (true) {
                val m = try {
                    withTimeout(45_000) { c.receive() }
                } catch (e: ProtocolException) {
                    Log.w(TAG, "protocol error from ${id.take(8)}: ${e.code}")
                    if (e.code == "unknown_type") continue
                    runCatching { c.send("error", JSONObject().put("code", e.code).put("message", e.message)) }
                    c.close(4001, "protocol error")
                    break
                } ?: break
                try {
                    when (m) {
                        is ByteArray -> onChunk(c, m)
                        is Frame -> if (m.from == id) dispatch(c, m) else { c.close(4001, "sender changed"); break }
                    }
                } catch (e: ProtocolException) {
                    runCatching { c.send("error", JSONObject().put("code", e.code).put("message", e.message)) }
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            Log.i(TAG, "desktop ${id.take(8)} idle")
        } finally {
            c.close()
            if (conns[id] === c) conns.remove(id)
            Log.i(TAG, "desktop ${id.take(8)} offline")
            for (job in outJobs.values) if (job.peerId == id && job.state != "done") {
                job.sender?.cancel()
                job.state = "waiting"
                updateTransfer(job.id) { it.copy(state = "waiting", detail = "paused: $NOT_REACHABLE") }
            }
            for (j in inJobs.values) if (j.peerId == id) {
                j.closeAll()
                updateTransfer(j.id) { it.copy(state = "waiting", detail = "paused, resumes when the desktop reconnects") }
            }
            textWaiters.values.forEach { it.completeExceptionally(FlickException("not_reachable", NOT_REACHABLE)) }
            syncService()
            refreshDevices()
        }
    }

    private fun dispatch(c: Connection, f: Frame) {
        val p = f.payload
        when (f.type) {
            "ping" -> if (!p.has("reply_to")) c.send("ping", JSONObject().put("reply_to", f.id))
            "offer" -> onOffer(c, p)
            "accept" -> onAccept(c, p)
            "decline" -> outJobs[p.getString("transfer_id")]?.takeIf { it.peerId == c.peerId }?.let { finishOut(it, false, "declined by the desktop") }
            "chunk" -> outJobs[p.getString("transfer_id")]?.takeIf { it.peerId == c.peerId }?.let { j ->
                val i = p.getInt("index")
                if (i in j.acked.indices) j.acked[i] = maxOf(j.acked[i], p.getLong("received"))
            }
            "done" -> onDone(c, p)
            "cancel" -> {
                val tid = p.getString("transfer_id")
                inJobs.remove(tid)?.let { j -> discardIn(j); updateTransfer(tid) { it.copy(state = "failed", detail = "cancelled by the desktop") } }
                outJobs[tid]?.takeIf { it.peerId == c.peerId }?.let { finishOut(it, false, "cancelled by the desktop") }
                syncService()
            }
            "text", "url" -> onText(c, f)
            "error" -> if (p.optString("code") == "not_paired") {
                revoked += c.peerId!!
                refreshDevices()
            } else Log.i(TAG, "desktop reported error ${p.optString("code")}")
            "device_list" -> onDeviceList(p)
            else -> runCatching { c.send("error", JSONObject().put("code", "bad_frame").put("message", "unexpected ${f.type}")) }
        }
    }

    private fun onDeviceList(p: JSONObject) {
        // Discovery fallback when multicast is blocked: only addresses on our own /24.
        val mine = discovered.values.firstOrNull()?.host?.substringBeforeLast('.') ?: return
        val arr = p.optJSONArray("devices") ?: return
        for (i in 0 until arr.length()) {
            val d = arr.getJSONObject(i)
            val host = d.optString("host")
            if (d.optString("platform") == "linux" && host.substringBeforeLast('.') == mine && d.has("port")) {
                discovered.putIfAbsent(d.getString("id"), Discovered(d.getString("id"), d.optString("name"), "linux", host, d.getInt("port")))
            }
        }
        refreshDevices()
    }

    // ------------------------------------------------------------ sending
    fun nameOf(id: String) = store.pairings().firstOrNull { it.id == id }?.name ?: "desktop"

    /** Send [item] to [deviceId]. Returns the transfer id. Throws FlickException("not_reachable") when offline. */
    suspend fun send(item: ShareItem, deviceId: String): String = withContext(Dispatchers.IO) { sendIo(item, deviceId) }

    private suspend fun sendIo(item: ShareItem, deviceId: String): String {
        if (!_wifiOk.value) throw FlickException("not_reachable", NOT_REACHABLE)
        val c = conns[deviceId]?.takeIf { !it.closed } ?: run {
            if (tryConnect(deviceId, wait = true)) conns[deviceId] else null
        } ?: throw FlickException("not_reachable", NOT_REACHABLE)
        saveSettings(_settings.value.copy(lastUsed = deviceId))
        val peer = nameOf(deviceId)
        return when (item) {
            is ShareItem.Text -> sendText(c, "text", item.text, peer)
            is ShareItem.Link -> sendText(c, "url", item.url, peer)
            is ShareItem.Files -> sendFiles(c, item.files, peer)
        }
    }

    private suspend fun sendText(c: Connection, kind: String, content: String, peer: String): String {
        if (kind == "url" && !Proto.validUrl(content)) throw FlickException("bad_url", "Only http, https and mailto links can be sent.")
        if (content.toByteArray().size > (if (kind == "url") Proto.MAX_URL_BYTES else Proto.MAX_TEXT_BYTES))
            throw FlickException("too_long", "That text is too long to send.")
        val waiter = CompletableDeferred<Unit>()
        val ref = c.send(kind, JSONObject().put(kind, content))
        textWaiters[ref] = waiter
        val preview = content.take(80)
        addTransfer(TransferUi(ref, true, c.peerId!!, peer, kind, preview, 0, 1, "running", content = content))
        Log.i(TAG, "$kind ${ref.take(8)} sent to ${c.peerId!!.take(8)}")
        try {
            withTimeout(15_000) { waiter.await() }
            updateTransfer(ref) { it.copy(state = "done", done = 1, detail = "delivered") }
            Log.i(TAG, "$kind ${ref.take(8)} delivered")
        } catch (e: Exception) {
            updateTransfer(ref) { it.copy(state = "failed", detail = NOT_REACHABLE) }
            throw FlickException("not_reachable", NOT_REACHABLE)
        } finally {
            textWaiters.remove(ref)
        }
        return ref
    }

    private suspend fun sendFiles(c: Connection, sources: List<Source>, peer: String): String {
        val files = withContext(Dispatchers.IO) {
            sources.mapIndexed { i, s -> OutFile(i, s, sha256(s.open(app))) }
        }
        val job = OutJob(Proto.newId(), c.peerId!!, files)
        outJobs[job.id] = job
        val title = if (files.size == 1) files[0].src.name else "${files.size} files"
        addTransfer(TransferUi(job.id, true, job.peerId, peer, "files", title, 0, job.total, "waiting", "offered"))
        Log.i(TAG, "transfer ${job.id.take(8)}: offering ${files.size} files, ${human(job.total)}")
        if (BuildConfig.DEBUG) files.forEach { Log.d(TAG, "transfer ${job.id.take(8)}: file ${it.index} sha256 ${it.sha256}") }
        offer(c, job)
        return job.id
    }

    private fun offer(c: Connection, job: OutJob) {
        job.state = "offered"
        val arr = JSONArray()
        job.files.forEach {
            arr.put(JSONObject().put("index", it.index).put("name", it.src.name).put("size", it.src.size)
                .put("mime", it.src.mime).put("sha256", it.sha256))
        }
        runCatching { c.send("offer", JSONObject().put("transfer_id", job.id).put("files", arr).put("total_size", job.total)) }
    }

    private fun onAccept(c: Connection, p: JSONObject) {
        val job = outJobs[p.getString("transfer_id")]?.takeIf { it.peerId == c.peerId } ?: return
        val offsets = LongArray(job.files.size)
        val r = p.getJSONArray("resume")
        for (i in 0 until r.length()) {
            val e = r.getJSONObject(i)
            val idx = e.getInt("index")
            val off = e.getLong("offset")
            if (idx !in offsets.indices) throw ProtocolException("bad_frame", "resume index")
            val size = job.files[idx].src.size
            if (off > size || (off != size && off % Proto.CHUNK_SIZE != 0L)) throw ProtocolException("bad_frame", "resume offset")
            offsets[idx] = off
        }
        val resumed = offsets.sum()
        Log.i(TAG, "transfer ${job.id.take(8)}: accepted" + if (resumed > 0) ", resuming at ${human(resumed)}" else "")
        job.sender?.cancel()
        job.state = "sending"
        job.sender = scope.launch { runSend(c, job, offsets) }
        syncService()
    }

    private suspend fun runSend(c: Connection, job: OutJob, offsets: LongArray) {
        updateTransfer(job.id) { it.copy(state = "running", detail = "sending") }
        try {
            for (f in job.files) {
                val start = offsets[f.index]
                job.acked[f.index] = start
                val size = f.src.size
                if (start < size) {
                    f.src.open(app).use { input ->
                        skipFully(input, start)
                        val buf = ByteArray(Proto.CHUNK_SIZE)
                        var pos = start
                        while (pos < size) {
                            val n = readFully(input, buf, minOf(Proto.CHUNK_SIZE.toLong(), size - pos).toInt())
                            if (n <= 0) throw java.io.IOException("file shrank while sending")
                            while (pos - job.acked[f.index] >= Proto.MAX_UNACKED || c.queueSize() > 4L * 1024 * 1024) {
                                if (c.closed) throw java.io.IOException("closed")
                                delay(4)
                            }
                            if (!c.sendBinary(Proto.packChunk(job.id, f.index, pos, buf, n))) throw java.io.IOException("send failed")
                            pos += n
                            val sentTotal = job.files.filter { it.index < f.index }.sumOf { it.src.size } + pos
                            progress(job.id, sentTotal, job.total)
                        }
                    }
                }
                c.send("done", JSONObject().put("transfer_id", job.id).put("index", f.index).put("size", size).put("sha256", f.sha256))
            }
            updateTransfer(job.id) { it.copy(detail = "checking SHA-256 on the desktop") }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "transfer ${job.id.take(8)}: interrupted (${e.javaClass.simpleName})")
            job.state = "waiting"
            updateTransfer(job.id) { it.copy(state = "waiting", detail = "paused: $NOT_REACHABLE") }
        }
    }

    private fun finishOut(job: OutJob, ok: Boolean, detail: String) {
        outJobs.remove(job.id)
        job.state = "done"
        job.sender?.cancel()
        updateTransfer(job.id) { it.copy(state = if (ok) "done" else "failed", done = if (ok) it.total else it.done, detail = detail) }
        Log.i(TAG, "transfer ${job.id.take(8)}: ${if (ok) "complete, SHA-256 verified by the desktop" else detail}")
        syncService()
    }

    fun cancel(id: String) {
        outJobs[id]?.let { job ->
            conns[job.peerId]?.let { c -> runCatching { c.send("cancel", JSONObject().put("transfer_id", id).put("reason", "user")) } }
            finishOut(job, false, "cancelled")
        }
        inJobs.remove(id)?.let { j ->
            conns[j.peerId]?.let { c -> runCatching { c.send("cancel", JSONObject().put("transfer_id", id).put("reason", "user")) } }
            discardIn(j)
            updateTransfer(id) { it.copy(state = "failed", detail = "cancelled") }
            syncService()
        }
    }

    // ------------------------------------------------------------ receiving
    private fun onOffer(c: Connection, p: JSONObject) {
        val tid = p.getString("transfer_id")
        val existing = inJobs[tid]
        val arr = p.getJSONArray("files")
        val files = (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            InFile(it, sanitizeName(o.getString("name")), o.getLong("size"), o.getString("sha256"), o.optString("mime", "application/octet-stream"))
        }
        val job = if (existing != null && existing.peerId == c.peerId) existing else InJob(tid, c.peerId!!, files, partialDir)
        val total = job.total
        if (partialDir.usableSpace < total * 2 + 64L * 1024 * 1024) {
            c.send("decline", JSONObject().put("transfer_id", tid).put("reason", "no_space"))
            return
        }
        // Resume: keep chunk-aligned partial data from an earlier attempt with the same id and peer.
        val old = runCatching { JSONObject(job.stateFile.readText()) }.getOrNull()
        val same = old != null && old.optString("peer") == job.peerId
        val resume = JSONArray()
        for (f in job.files) {
            runCatching { f.raf?.close() }
            f.raf = null
            val part = job.part(f.index)
            if (f.status == "verified") {
                resume.put(JSONObject().put("index", f.index).put("offset", f.size)); continue
            }
            var have = if (same && part.exists()) part.length() else 0L
            if (have > f.size) have = 0
            if (have != f.size) have -= have % Proto.CHUNK_SIZE
            if (part.exists()) RandomAccessFile(part, "rw").use { it.setLength(have) }
            f.received = have
            f.lastAck = have
            resume.put(JSONObject().put("index", f.index).put("offset", have))
        }
        job.stateFile.writeText(JSONObject().put("peer", job.peerId).toString())
        inJobs[tid] = job
        val title = if (files.size == 1) files[0].name else "${files.size} files"
        if (existing == null && _transfers.value.none { it.id == tid })
            addTransfer(TransferUi(tid, false, job.peerId, c.peerName, "files", title, job.done(), total, "running", "receiving"))
        else updateTransfer(tid) { it.copy(state = "running", detail = "resuming", done = job.done()) }
        Log.i(TAG, "transfer ${tid.take(8)}: receiving ${files.size} files, ${human(total)}" + if (job.done() > 0) " (resume at ${human(job.done())})" else "")
        c.send("accept", JSONObject().put("transfer_id", tid).put("resume", resume))
        syncService()
    }

    private fun onChunk(c: Connection, data: ByteArray) {
        val ch = Proto.unpackChunk(data)
        val job = inJobs[ch.transferId]?.takeIf { it.peerId == c.peerId } ?: throw ProtocolException("unknown_transfer", "chunk for unknown transfer")
        val f = job.files.getOrNull(ch.index) ?: throw ProtocolException("bad_frame", "chunk index")
        if (ch.offset != f.received || ch.offset + ch.length > f.size || f.status == "verified") {
            c.send("cancel", JSONObject().put("transfer_id", job.id).put("reason", "protocol"))
            inJobs.remove(job.id); discardIn(job)
            updateTransfer(job.id) { it.copy(state = "failed", detail = "protocol error") }
            return
        }
        val raf = f.raf ?: RandomAccessFile(job.part(f.index), "rw").also { it.seek(f.received); f.raf = it }
        raf.write(ch.data, ch.dataOffset, ch.length)
        f.received += ch.length
        if (f.received - f.lastAck >= Proto.ACK_EVERY || f.received == f.size) {
            f.lastAck = f.received
            c.send("chunk", JSONObject().put("transfer_id", job.id).put("index", f.index).put("received", f.received))
        }
        progress(job.id, job.done(), job.total)
    }

    private fun onDone(c: Connection, p: JSONObject) {
        if (p.has("ref")) {
            textWaiters[p.getString("ref")]?.complete(Unit)
            return
        }
        val tid = p.getString("transfer_id")
        if (p.has("status")) {
            val job = outJobs[tid]?.takeIf { it.peerId == c.peerId } ?: return
            if (p.getString("status") == "verified") {
                job.verified += p.getInt("index")
                if (job.verified.size == job.files.size) finishOut(job, true, "SHA-256 verified")
            } else finishOut(job, false, "SHA-256 mismatch")
            return
        }
        val job = inJobs[tid]?.takeIf { it.peerId == c.peerId } ?: throw ProtocolException("unknown_transfer", "done for unknown transfer")
        val f = job.files[p.getInt("index")]
        scope.launch {
            val status = verifyAndSave(job, f, p.getLong("size"), p.getString("sha256"))
            runCatching { c.send("done", JSONObject().put("transfer_id", tid).put("index", f.index).put("status", status)) }
            if (status != "verified") {
                inJobs.remove(tid); discardIn(job)
                Log.w(TAG, "transfer ${tid.take(8)}: SHA-256 mismatch")
                updateTransfer(tid) { it.copy(state = "failed", detail = "SHA-256 mismatch") }
                _events.tryEmit(UiEvent.Failed(null, "A received file failed its SHA-256 check."))
            } else if (job.files.all { it.status == "verified" }) {
                inJobs.remove(tid)
                job.stateFile.delete()
                Log.i(TAG, "transfer ${tid.take(8)}: received, SHA-256 verified, saved to Downloads/Flick")
                updateTransfer(tid) { it.copy(state = "done", done = it.total, detail = "saved to Downloads/Flick", savedUri = job.files[0].saved) }
                Notifier.received(app, nameOf(job.peerId), if (job.files.size == 1) job.files[0].name else "${job.files.size} files")
            }
            syncService()
        }
    }

    private fun verifyAndSave(job: InJob, f: InFile, size: Long, sha: String): String {
        synchronized(f) {
            if (f.status == "verified") return "verified"
            runCatching { f.raf?.close() }
            f.raf = null
            val part = job.part(f.index)
            if (f.size == 0L) part.createNewFile()
            val ok = size == f.size && sha == f.sha256 && f.received == f.size && sha256(part.inputStream()) == f.sha256
            if (!ok) {
                part.delete(); f.received = 0; f.status = "hash_mismatch"
                return "hash_mismatch"
            }
            f.saved = saveToDownloads(part, f.name, f.mime)
            part.delete()
            f.status = "verified"
            return "verified"
        }
    }

    private fun saveToDownloads(part: File, name: String, mime: String): Uri {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime.ifEmpty { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Flick")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw java.io.IOException("MediaStore insert failed")
        resolver.openOutputStream(uri)!!.use { out -> part.inputStream().use { it.copyTo(out, 1 shl 20) } }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    private fun discardIn(j: InJob) {
        j.closeAll()
        j.files.forEach { j.part(it.index).delete() }
        j.stateFile.delete()
    }

    private fun cleanupPartials() {
        val cutoff = System.currentTimeMillis() - 24 * 3600_000L
        partialDir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
    }

    private fun onText(c: Connection, f: Frame) {
        val kind = f.type
        val content = f.payload.getString(kind)
        if (kind == "url" && !Proto.validUrl(content)) {
            c.send("error", JSONObject().put("code", "bad_url").put("message", "Only http, https and mailto links are accepted.").put("ref", f.id))
            return
        }
        addTransfer(TransferUi(f.id, false, c.peerId!!, c.peerName, kind, content.take(80), 1, 1, "done", "received", content = content))
        c.send("done", JSONObject().put("ref", f.id).put("status", "delivered"))
        Log.i(TAG, "$kind ${f.id.take(8)} received from ${c.peerId!!.take(8)}")
        Notifier.text(app, c.peerName, kind, content)
    }

    // ------------------------------------------------------------ settings and pairing records
    fun saveSettings(s: Settings) {
        store.saveSettings(s)
        _settings.value = s
    }

    fun clearPairings() {
        val ids = store.pairings().map { it.id }
        store.clearPairings()
        ids.forEach { id -> conns.remove(id)?.close(1000, "forgotten") }
        revoked.clear()
        _settings.value = store.settings()
        Log.i(TAG, "cleared ${ids.size} paired devices")
        refreshDevices()
    }

    fun forget(id: String) {
        store.removePairing(id)
        conns.remove(id)?.close(1000, "forgotten")
        revoked -= id
        val s = _settings.value
        saveSettings(s.copy(defaultTarget = s.defaultTarget.takeIf { it != id }, lastUsed = s.lastUsed.takeIf { it != id }))
        refreshDevices()
    }

    /** The desktop an upward flick goes to: the last used one, then the default, then any online one. */
    fun upTarget(): DeviceUi? {
        val devs = _devices.value.filter { it.paired }
        val s = _settings.value
        return devs.firstOrNull { it.id == s.lastUsed } ?: devs.firstOrNull { it.id == s.defaultTarget }
            ?: devs.firstOrNull { it.online } ?: devs.firstOrNull()
    }

    // ------------------------------------------------------------ ui state helpers
    private fun addTransfer(t: TransferUi) = _transfers.update { (listOf(t) + it.filter { x -> x.id != t.id }).take(100) }

    private fun updateTransfer(id: String, fn: (TransferUi) -> TransferUi) =
        _transfers.update { list -> list.map { if (it.id == id) fn(it) else it } }

    private fun progress(id: String, done: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (done >= total || now - (progressAt[id] ?: 0) > 200) {
            progressAt[id] = now
            updateTransfer(id) { it.copy(done = done, state = "running") }
            TransferService.progress(app, done, total)
        }
    }

    private fun syncService() {
        val active = outJobs.values.count { it.state == "sending" } + inJobs.size
        TransferService.sync(app, active)
    }

    fun emitFailure(itemKey: String?, message: String) = _events.tryEmit(UiEvent.Failed(itemKey, message))
    fun emitSent(itemKey: String, tid: String) = _events.tryEmit(UiEvent.Sent(itemKey, tid))

    // ------------------------------------------------------------ item helpers
    fun sourceFor(uri: Uri): Source {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cur ->
            if (cur.moveToFirst()) {
                cur.getString(0)?.let { name = it }
                if (!cur.isNull(1)) size = cur.getLong(1)
            }
        }
        if (size < 0) size = app.contentResolver.openInputStream(uri)?.use { countBytes(it) } ?: 0
        val mime = app.contentResolver.getType(uri) ?: "application/octet-stream"
        return Source(uri, null, name, size, mime)
    }

    companion object {
        fun sha256(input: InputStream): String = input.use {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            FlickCrypto.hex(md.digest())
        }

        fun human(n: Long): String = when {
            n < 1024 -> "$n B"
            n < 1024 * 1024 -> "%.1f KiB".format(n / 1024.0)
            n < 1024L * 1024 * 1024 -> "%.1f MiB".format(n / 1048576.0)
            else -> "%.2f GiB".format(n / 1073741824.0)
        }

        private fun countBytes(i: InputStream): Long {
            val b = ByteArray(1 shl 16); var t = 0L
            while (true) { val n = i.read(b); if (n < 0) return t; t += n }
        }

        private fun skipFully(i: InputStream, n: Long) {
            var left = n
            while (left > 0) {
                val s = i.skip(left)
                if (s <= 0) {
                    if (i.read() < 0) throw java.io.IOException("short file")
                    left -= 1
                } else left -= s
            }
        }

        private fun readFully(i: InputStream, buf: ByteArray, len: Int): Int {
            var off = 0
            while (off < len) {
                val n = i.read(buf, off, len - off)
                if (n < 0) break
                off += n
            }
            return off
        }
    }
}
