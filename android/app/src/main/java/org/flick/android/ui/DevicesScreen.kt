package org.flick.android.ui

import android.graphics.Bitmap
import android.util.Log
import android.util.Size
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size as GSize
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.flick.android.R
import org.flick.android.gesture.GestureConfig
import org.flick.android.gesture.GestureResult
import org.flick.android.gesture.GyroConfig
import org.flick.android.gesture.GyroFlickDetector
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.DisposableEffect
import org.flick.android.BuildConfig
import org.flick.android.gesture.Target
import org.flick.android.gesture.Vec
import org.flick.android.gesture.classify
import org.flick.android.gesture.describe
import org.flick.android.net.DeviceUi
import org.flick.android.net.FlickException
import org.flick.android.net.NOT_REACHABLE
import org.flick.android.net.Repository
import org.flick.android.net.ShareItem
import kotlin.math.roundToInt

private const val TAG = "Flick"
private const val UP_ID = "__up__"

/** What the finger holds. Position lives in a separate state so moves don't recompose the screen. */
private data class Held(val item: ShareItem, val start: Offset, val lifted: Boolean, val grab: Offset)

/** A missed throw on its way back, seeded with the release velocity. */
private data class Returning(val item: ShareItem, val from: Offset, val to: Offset, val velocity: Offset, val grab: Offset)

private val GhostWidth = 208.dp
private val GhostHeight = 72.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DevicesScreen(
    repo: Repository,
    vm: MainViewModel,
    cfg: GestureConfig,
    reduceMotion: Boolean,
    nearbyGranted: Boolean,
    onPair: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
    onWriteText: () -> Unit,
    onOpenPermission: () -> Unit,
    showMessage: (String) -> Unit,
    gyroCfg: GyroConfig = GyroConfig(),
    gyroEnabled: Boolean = true,
) {
    val ctx = LocalContext.current
    val c = Flick.colors
    val haptics = remember { Haptics(ctx) }
    val scope = rememberCoroutineScope()
    val devices by repo.devices.collectAsStateCompat()
    val wifiOk by repo.wifiOk.collectAsStateCompat()
    val settings by repo.settings.collectAsStateCompat()
    val paired = devices.filter { it.paired }
    val up = remember(devices, settings) { repo.upTarget() }
    val others = paired.filter { it.id != up?.id }

    var screen by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val bounds = remember { mutableStateMapOf<String, Rect>() }
    var held by remember { mutableStateOf<Held?>(null) }
    val pointer = remember { mutableStateOf(Offset.Zero) }
    var returning by remember { mutableStateOf<Returning?>(null) }
    var carousel by remember { mutableStateOf(false) }
    var landed by remember { mutableIntStateOf(0) }
    val flights = remember { FlightState() }
    val accent = c.accent

    fun boundsOf(id: String, coords: LayoutCoordinates) {
        screen?.let { s -> if (s.isAttached && coords.isAttached) bounds[id] = s.localBoundingBoxOf(coords) }
    }

    fun sendBack(h: Held, velocity: Vec) {
        val far = (pointer.value - h.start).getDistance() > 4f
        returning = if (reduceMotion || !far) null else Returning(h.item, pointer.value, h.start, Offset(velocity.x, velocity.y), h.grab)
    }

    fun deliver(h: Held, dev: DeviceUi?, to: Offset, velocity: Vec) {
        val item = h.item
        if (dev == null) {
            haptics.error(); sendBack(h, velocity)
            showMessage(ctx.getString(R.string.pair_first))
            return
        }
        if (!wifiOk || !dev.online) {
            haptics.error(); sendBack(h, velocity)
            Log.i(TAG, "send blocked: ${dev.id.take(8)} $NOT_REACHABLE")
            showMessage(ctx.getString(R.string.device_not_reachable, dev.name))
            return
        }
        flights.launch(pointer.value, to, accent, reduceMotion)
        landed++
        vm.remove(item)
        carousel = false
        scope.launch {
            try {
                val tid = repo.send(item, dev.id)
                haptics.sent()
                repo.emitSent(item.key, tid)
            } catch (e: FlickException) {
                haptics.error(); vm.restore(item)
                showMessage(if (e.code == "not_reachable") ctx.getString(R.string.device_not_reachable, dev.name) else e.message)
            } catch (e: Exception) {
                haptics.error(); vm.restore(item)
                showMessage(ctx.getString(R.string.send_failed))
            }
        }
    }

    fun release(velocity: Vec) {
        val h = held ?: return
        held = null
        if (!h.lifted) return
        val targets = mutableListOf<Target>()
        if (carousel) {
            for (d in paired) bounds["card:${d.id}"]?.let { r -> targets += Target(d.id, Vec(r.center.x, r.center.y), radius = r.width / 2) }
        } else {
            // The whole destination area is the target: an upward throw anywhere, or a slow drop inside it.
            bounds[UP_ID]?.let { r -> targets += Target(UP_ID, Vec(r.center.x, r.center.y), Vec.UP, radius = minOf(r.width, r.height) / 2) }
            for (d in others) bounds["row:${d.id}"]?.let { r -> targets += Target(d.id, Vec(r.center.x, r.center.y), radius = r.height, flickable = false) }
        }
        val now = pointer.value
        val start = Vec(h.start.x, h.start.y)
        val end = Vec(now.x, now.y)
        val res = classify(start, end, velocity, targets, cfg, carouselOnSides = !carousel)
        Log.i(TAG, "gesture: travel=${(end - start).length.roundToInt()}px speed=${velocity.length.roundToInt()}px/s ${res.describe()}")
        when (res) {
            is GestureResult.Flick, is GestureResult.Drop -> {
                val id = if (res is GestureResult.Flick) res.targetId else (res as GestureResult.Drop).targetId
                val dev = if (id == UP_ID) up else devices.firstOrNull { it.id == id }
                val rect = if (id == UP_ID) bounds["name"] ?: bounds[UP_ID] else bounds["card:$id"] ?: bounds["row:$id"]
                deliver(h, dev, rect?.center ?: now, velocity)
            }
            is GestureResult.OpenCarousel -> {
                sendBack(h, velocity)
                if (paired.isEmpty()) showMessage(ctx.getString(R.string.pair_first)) else carousel = true
            }
            is GestureResult.None -> sendBack(h, velocity)
        }
    }

    /** Wrist flick while holding the item: throw it to the current destination. */
    fun gyroThrow(peak: Float) {
        // Holding is optional: without a finger on it, the item in hand is thrown from where it sits.
        val h = held ?: run {
            val top = vm.items.firstOrNull() ?: return
            val at = bounds["hand"]?.center ?: return
            pointer.value = at
            Held(top, at, lifted = true, grab = Offset(0.5f, 0.5f))
        }
        held = null
        Log.i(TAG, "gesture: wrist flick rate=${"%.1f".format(peak)}rad/s -> send")
        val to = bounds["name"]?.center ?: bounds[UP_ID]?.center ?: pointer.value
        deliver(h.copy(lifted = true), up, to, Vec(0f, 0f))
    }

    val latestRelease = rememberUpdatedState<(Vec) -> Unit> { v -> release(v) }
    val latestGyro = rememberUpdatedState<(Float) -> Unit> { p -> gyroThrow(p) }

    // The gyroscope listens only while a finger is on the item and there is somewhere to send it.
    // The gyroscope is read only while the Throw screen is in front (resumed) with an item in hand
    // (and, if the spec requires it, a finger on the item). Screen off, other tab, background: off.
    val resumed by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val gyroActive = gyroEnabled && up != null && vm.items.isNotEmpty() &&
        (!gyroCfg.requireHold || held != null) && resumed.isAtLeast(Lifecycle.State.RESUMED)
    DisposableEffect(gyroActive) {
        if (!gyroActive) return@DisposableEffect onDispose { }
        val detector = GyroFlickDetector(gyroCfg)
        val sm = ctx.getSystemService(SensorManager::class.java)
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val listener = object : SensorEventListener {
            // Debug builds: log each burst of rotation (peak per axis, numbers only) to tune the detector.
            var burst = FloatArray(3); var inBurst = false; var quietSince = 0L
            override fun onSensorChanged(e: SensorEvent) {
                val t = e.timestamp / 1_000_000
                val (x, y, z) = Triple(e.values[0], e.values[1], e.values[2])
                if (BuildConfig.DEBUG) {
                    val big = maxOf(kotlin.math.abs(x), kotlin.math.abs(y), kotlin.math.abs(z)) > 3f
                    if (big) {
                        if (!inBurst) { burst = FloatArray(3); inBurst = true }
                        for ((i, v) in floatArrayOf(x, y, z).withIndex()) if (kotlin.math.abs(v) > kotlin.math.abs(burst[i])) burst[i] = v
                        quietSince = t
                    } else if (inBurst && t - quietSince > 150) {
                        inBurst = false
                        Log.d(TAG, "gyro burst peak x=${"%.1f".format(burst[0])} y=${"%.1f".format(burst[1])} z=${"%.1f".format(burst[2])} rad/s")
                    }
                }
                detector.onSample(t, x, y, z)?.let { latestGyro.value(it) }
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit
        }
        if (sensor != null) sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        val replay = if (BuildConfig.DEBUG) scope.launch {
            GyroDebug.samples.collect { s -> detector.onSample(s[0].toLong(), s[1], s[2], s[3])?.let { latestGyro.value(it) } }
        } else null
        onDispose {
            if (sensor != null) sm.unregisterListener(listener)
            replay?.cancel()
        }
    }
    val callbacks = remember {
        object : DragCallbacks {
            override fun start(item: ShareItem, at: Offset, lifted: Boolean, grab: Offset) {
                returning = null
                pointer.value = at
                held = Held(item, at, lifted, grab)
                if (lifted) haptics.pickup()
            }
            override fun move(at: Offset) {
                val h = held ?: return
                pointer.value = at // track phase: 1:1, no recomposition
                if (!h.lifted && (at - h.start).getDistance() > 12f) {
                    held = h.copy(lifted = true)
                    haptics.pickup()
                }
            }
            override fun end(velocityX: Float, velocityY: Float) = latestRelease.value(Vec(velocityX, velocityY))
            override fun cancel() { held = null }
        }
    }

    val lifted = held?.takeIf { it.lifted }
    val inZone by remember { derivedStateOf { val r = bounds[UP_ID]; held?.lifted == true && r != null && r.contains(pointer.value) } }

    // Short receive pulse on the destination name when an item lands.
    val namePulse = remember { Animatable(1f) }
    LaunchedEffect(landed) {
        if (landed == 0 || reduceMotion) return@LaunchedEffect
        delay(cfg.arcDurationMs.toLong())
        namePulse.animateTo(1.03f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessHigh))
        namePulse.animateTo(1f, spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMedium))
    }

    Box(Modifier.fillMaxSize().background(c.paper).onGloballyPositioned { screen = it }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            // ---------------------------------------------------------- the destination (and throw zone)
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .onGloballyPositioned { boundsOf(UP_ID, it) }
                    .armedZone(held, pointer, c.accent, c.accentWash)
                    .semantics { contentDescription = "flick target" },
            ) {
                Spacer(Modifier.height(28.dp))
                Text(if (up != null) stringResource(R.string.to) else stringResource(R.string.no_desktop_yet), style = FlickType.label, color = c.graphite)
                Crossfade(up?.name, animationSpec = tween(150), label = "dest") { n ->
                    Text(
                        n ?: stringResource(R.string.pair_a_desktop),
                        style = FlickType.display, color = if (n == null) c.faint else c.ink, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp).scale(namePulse.value)
                            .onGloballyPositioned { boundsOf("name", it) }
                            .then(if (n == null) Modifier.pressable(onClick = onPair) else Modifier),
                    )
                }
                if (up != null) {
                    val online = up.online && wifiOk
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                        StatusDot(online)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when { lifted != null && online -> stringResource(if (inZone) R.string.let_go_to_send else R.string.throw_up_to_send); online -> stringResource(R.string.ready); up.revoked -> stringResource(R.string.removed_on_desktop); else -> stringResource(R.string.not_reachable_cap) },
                            style = FlickType.caption, color = if (online) c.graphite else c.danger,
                        )
                    }
                }
                if (!nearbyGranted) Notice(stringResource(R.string.nearby_denied), stringResource(R.string.open_settings), onOpenPermission)
                else if (!wifiOk) Notice(stringResource(R.string.no_wifi_banner))

                // Other destinations: tap to switch, or drop the item on one.
                FlowRow(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    for (d in others) {
                        TextAction(
                            d.name, color = if (d.online && wifiOk) c.ink else c.graphite,
                            modifier = Modifier.onGloballyPositioned { boundsOf("row:${d.id}", it) },
                        ) { repo.saveSettings(settings.copy(lastUsed = d.id, defaultTarget = d.id)) }
                    }
                    TextAction(stringResource(R.string.pair_desktop), color = c.accent, icon = FlickIcons.Plus, onClick = onPair)
                }
                // At rest, the empty zone says what it is for.
                Spacer(Modifier.weight(1f))
                AnimatedVisibility(vm.items.isNotEmpty() && lifted == null && up != null && returning == null, enter = fadeIn(tween(200)), exit = fadeOut(tween(100)),
                    modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 16.dp)) {
                        Icon(FlickIcons.Up, null, tint = c.faint, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(if (gyroEnabled) R.string.throw_or_wrist else R.string.throw_up_to_send), style = FlickType.caption, color = c.graphite)
                    }
                }
            }

            // ---------------------------------------------------------- the hand
            Rule()
            Hand(
                vm.items, callbacks, hiddenKey = lifted?.item?.key ?: returning?.item?.key, coords = { screen },
                onNext = { vm.cycle() }, onBounds = { boundsOf("hand", it) },
            )
            Row(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                TextAction(stringResource(R.string.add_photo), icon = FlickIcons.Photo, onClick = onPickPhoto)
                TextAction(stringResource(R.string.add_file), icon = FlickIcons.File, onClick = onPickFile)
                TextAction(stringResource(R.string.add_text), icon = FlickIcons.Text, onClick = onWriteText)
            }
        }

        AnimatedVisibility(carousel, enter = fadeIn(tween(160)), exit = fadeOut(tween(120))) {
            Carousel(paired, wifiOk, onClose = { carousel = false }, onBounds = { id, coords -> boundsOf("card:$id", coords) })
        }

        returning?.let { r -> ReturnGhost(r) { if (returning === r) returning = null } }
        lifted?.let { h -> Ghost(h.item, pointer, h.grab) }
        FlightLayer(flights, cfg)
    }
}

/**
 * The armed state, drawn (not composed): a wash that deepens and an accent line along the top of
 * the zone that grows as the item rises toward it. Both read the pointer in the draw phase.
 */
private fun Modifier.armedZone(held: Held?, pointer: MutableState<Offset>, accent: androidx.compose.ui.graphics.Color, wash: androidx.compose.ui.graphics.Color): Modifier =
    drawBehind {
        val h = held ?: return@drawBehind
        if (!h.lifted) return@drawBehind
        val zoneTop = 0f
        // Local pointer y relative to this zone isn't known here; use the share of the rise toward the zone.
        val startY = h.start.y
        val p = ((startY - pointer.value.y) / (startY - size.height * 0.5f).coerceAtLeast(1f)).coerceIn(0f, 1f)
        drawRoundRect(wash.copy(alpha = 0.35f + 0.65f * p), topLeft = Offset(-12.dp.toPx(), zoneTop + 8.dp.toPx()),
            size = GSize(size.width + 24.dp.toPx(), size.height - 8.dp.toPx()), cornerRadius = CornerRadius(12.dp.toPx()))
        val w = size.width * (0.18f + 0.82f * p)
        drawRect(accent, topLeft = Offset((size.width - w) / 2, zoneTop + 8.dp.toPx()), size = GSize(w, 3.dp.toPx()))
    }

interface DragCallbacks {
    fun start(item: ShareItem, at: Offset, lifted: Boolean, grab: Offset)
    fun move(at: Offset)
    fun end(velocityX: Float, velocityY: Float)
    fun cancel()
}

/**
 * Pointer handling for a throwable item. The item in hand can be thrown straight away (or picked
 * up with a long press, which is the same gesture held longer). `grab` is where on the item the
 * finger landed, as a fraction of its size, so the ghost stays under the finger at that spot.
 */
fun Modifier.throwable(item: ShareItem, longPress: Boolean, cb: DragCallbacks, coords: () -> LayoutCoordinates?, self: () -> LayoutCoordinates?): Modifier =
    pointerInput(item.key, longPress) {
        fun toScreen(p: Offset): Offset {
            val s = coords(); val me = self()
            return if (s != null && me != null && s.isAttached && me.isAttached) s.localPositionOf(me, p) else p
        }
        fun grabOf(p: Offset) = Offset((p.x / size.width).coerceIn(0f, 1f), (p.y / size.height).coerceIn(0f, 1f))
        val tracker = VelocityTracker()
        if (longPress) {
            detectDragGesturesAfterLongPress(
                onDragStart = { p -> tracker.resetTracking(); cb.start(item, toScreen(p), lifted = true, grab = grabOf(p)) },
                onDrag = { change, _ -> tracker.addPointerInputChange(change); change.consume(); cb.move(toScreen(change.position)) },
                onDragEnd = { val v = tracker.calculateVelocity(); cb.end(v.x, v.y) },
                onDragCancel = { cb.cancel() },
            )
        } else {
            awaitEachGesture {
                val down = awaitFirstDown()
                tracker.resetTracking()
                tracker.addPointerInputChange(down)
                cb.start(item, toScreen(down.position), lifted = false, grab = grabOf(down.position))
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: run { cb.cancel(); return@awaitEachGesture }
                    tracker.addPointerInputChange(ch)
                    if (!ch.pressed) {
                        cb.move(toScreen(ch.position))
                        val v = tracker.calculateVelocity()
                        cb.end(v.x, v.y)
                        return@awaitEachGesture
                    }
                    cb.move(toScreen(ch.position))
                    ch.consume()
                }
            }
        }
    }

// ---------------------------------------------------------------- carousel

@Composable
private fun Carousel(devs: List<DeviceUi>, wifiOk: Boolean, onClose: () -> Unit, onBounds: (String, LayoutCoordinates) -> Unit) {
    val c = Flick.colors
    Box(Modifier.fillMaxSize().background(c.paper.copy(alpha = 0.97f)).semantics { contentDescription = "device carousel" }) {
        Column(Modifier.fillMaxWidth().padding(top = 72.dp)) {
            Text(stringResource(R.string.carousel_hint), style = FlickType.title, color = c.ink, modifier = Modifier.padding(horizontal = 24.dp))
            Text(stringResource(R.string.carousel_sub), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp))
            Spacer(Modifier.height(28.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (d in devs) {
                    val online = d.online && wifiOk
                    Column(
                        Modifier.size(144.dp).clip(RoundedCornerShape(12.dp))
                            .border(if (online) 1.5.dp else 1.dp, if (online) c.ink else c.rule, RoundedCornerShape(12.dp))
                            .onGloballyPositioned { onBounds(d.id, it) }
                            .semantics { contentDescription = "device card ${d.name}" }
                            .padding(16.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Icon(FlickIcons.Desktop, null, tint = if (online) c.ink else c.faint, modifier = Modifier.size(24.dp))
                        Column {
                            Text(d.name, style = FlickType.name, color = c.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(if (online) stringResource(R.string.ready) else stringResource(R.string.offline_short), style = FlickType.caption,
                                color = if (online) c.ready else c.graphite)
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            TextAction(stringResource(R.string.close), color = c.graphite, modifier = Modifier.padding(horizontal = 24.dp), onClick = onClose)
        }
    }
}

// ---------------------------------------------------------------- the hand

@Composable
private fun Hand(items: List<ShareItem>, cb: DragCallbacks, hiddenKey: String?, coords: () -> LayoutCoordinates?, onNext: () -> Unit, onBounds: (LayoutCoordinates) -> Unit = {}) {
    val c = Flick.colors
    if (items.isEmpty()) {
        Column(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 12.dp)) {
            Text(stringResource(R.string.hand_empty_title), style = FlickType.heading, color = c.ink)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.hand_empty), style = FlickType.body, color = c.graphite)
        }
        return
    }
    val top = items.first()
    var me by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val hidden = hiddenKey == top.key
    val alpha by animateFloatAsState(if (hidden) 0f else 1f, tween(if (hidden) 60 else 140), label = "handAlpha")
    Column(Modifier.fillMaxWidth().padding(top = 20.dp)) {
        Preview(
            top,
            Modifier.fillMaxWidth().height(168.dp).alpha(alpha)
                .onGloballyPositioned { me = it; onBounds(it) }
                .throwable(top, longPress = false, cb, coords) { me }
                .semantics { contentDescription = "hand card" },
        )
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(itemTitle(top), style = FlickType.name, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(itemDetail(top), style = FlickType.caption, color = c.graphite, maxLines = 1)
            }
            if (items.size > 1) {
                Spacer(Modifier.width(12.dp))
                TextAction(stringResource(R.string.next_of, 1, items.size), color = c.graphite, icon = FlickIcons.Next, onClick = onNext)
            }
        }
    }
}

/** The item, presented large: the photo itself, the text set as type, or the file's kind. */
@Composable
private fun Preview(item: ShareItem, modifier: Modifier, compact: Boolean = false) {
    val c = Flick.colors
    val ctx = LocalContext.current
    val src = (item as? ShareItem.Files)?.files?.first()
    val bmp by produceState<Bitmap?>(null, src) {
        value = if (src == null || !src.mime.startsWith("image/")) null else withContext(Dispatchers.IO) {
            runCatching {
                if (src.uri != null) ctx.contentResolver.loadThumbnail(src.uri, Size(720, 540), null)
                else android.graphics.BitmapFactory.decodeFile(src.file!!.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 })
            }.getOrNull()
        }
    }
    Box(modifier.clip(RoundedCornerShape(12.dp)).background(c.wash), contentAlignment = Alignment.Center) {
        val b = bmp
        when {
            b != null -> Image(b.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            compact -> Icon(itemIcon(item), null, tint = c.graphite, modifier = Modifier.size(22.dp))
            item is ShareItem.Text -> Text(item.text.trim(), style = FlickType.heading, color = c.ink, maxLines = 4, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(20.dp))
            item is ShareItem.Link -> Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Icon(FlickIcons.Link, null, tint = c.graphite, modifier = Modifier.size(22.dp))
                Spacer(Modifier.height(10.dp))
                Text(item.url.removePrefix("https://").removePrefix("http://"), style = FlickType.heading, color = c.ink, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(itemIcon(item), null, tint = c.graphite, modifier = Modifier.size(28.dp))
                Spacer(Modifier.height(8.dp))
                Text(src?.name?.substringAfterLast('.', "")?.uppercase()?.take(5) ?: "", style = FlickType.label, color = c.graphite)
            }
        }
    }
}

private fun itemTitle(item: ShareItem): String = when (item) {
    is ShareItem.Files -> if (item.files.size == 1) item.files[0].name else "${item.files.size} files"
    is ShareItem.Text -> item.text.trim().replace(Regex("\\s+"), " ")
    is ShareItem.Link -> item.url.removePrefix("https://").removePrefix("http://")
}

@Composable
private fun itemDetail(item: ShareItem): String = when (item) {
    is ShareItem.Files -> Repository.human(item.files.sumOf { it.size })
    is ShareItem.Text -> stringResource(R.string.kind_text)
    is ShareItem.Link -> stringResource(R.string.kind_link)
}

private fun itemIcon(item: ShareItem): ImageVector = when (item) {
    is ShareItem.Files -> if (item.files.first().mime.startsWith("image/")) FlickIcons.Photo else FlickIcons.File
    is ShareItem.Text -> FlickIcons.Text
    is ShareItem.Link -> FlickIcons.Link
}

@Composable
private fun Ghost(item: ShareItem, pointer: MutableState<Offset>, grab: Offset) {
    val d = LocalDensity.current
    val w = with(d) { GhostWidth.toPx() }
    val h = with(d) { GhostHeight.toPx() }
    val lift by animateFloatAsState(1.04f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium), label = "lift")
    Box(Modifier.fillMaxSize()) {
        GhostCard(item, Modifier.offset { val p = pointer.value; IntOffset((p.x - w * grab.x).roundToInt(), (p.y - h * grab.y).roundToInt()) }.scale(lift))
    }
}

@Composable
private fun ReturnGhost(r: Returning, onDone: () -> Unit) {
    val d = LocalDensity.current
    val w = with(d) { GhostWidth.toPx() }
    val h = with(d) { GhostHeight.toPx() }
    val pos = remember(r) { Animatable(r.from, Offset.VectorConverter) }
    LaunchedEffect(r) {
        // Snap-back is fast; a touch of bounce because the release carried force.
        pos.animateTo(r.to, spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMedium), initialVelocity = r.velocity)
        onDone()
    }
    Box(Modifier.fillMaxSize()) {
        GhostCard(r.item, Modifier.offset { IntOffset((pos.value.x - w * r.grab.x).roundToInt(), (pos.value.y - h * r.grab.y).roundToInt()) })
    }
}

@Composable
private fun GhostCard(item: ShareItem, modifier: Modifier) {
    val c = Flick.colors
    Row(
        modifier.size(GhostWidth, GhostHeight)
            .shadow(16.dp, RoundedCornerShape(12.dp), ambientColor = c.ink.copy(alpha = 0.2f), spotColor = c.ink.copy(alpha = 0.25f))
            .clip(RoundedCornerShape(12.dp)).background(c.raised).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Preview(item, Modifier.size(56.dp), compact = true)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(itemTitle(item), style = FlickType.label, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Start)
            Text(itemDetail(item), style = FlickType.caption, color = c.graphite, maxLines = 1)
        }
    }
}

@Composable
fun <T> StateFlow<T>.collectAsStateCompat() = collectAsStateWithLifecycle()

/** Debug builds only: gyroscope samples replayed from adb as (time ms, x, y, z). */
object GyroDebug {
    val samples = kotlinx.coroutines.flow.MutableSharedFlow<FloatArray>(extraBufferCapacity = 256)
}
