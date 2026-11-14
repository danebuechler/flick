package org.flick.android.ui

import android.graphics.Bitmap
import android.util.Log
import android.util.Size
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.flick.android.R
import org.flick.android.gesture.GestureConfig
import org.flick.android.gesture.GestureResult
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

/** What the finger holds: where it was picked up, where it is now, and where on the card it grabbed. */
private data class Held(val item: ShareItem, val start: Offset, val current: Offset, val lifted: Boolean, val grab: Offset)

/** A missed throw on its way back to the hand, carrying the release velocity. */
private data class Returning(val item: ShareItem, val from: Offset, val to: Offset, val velocity: Offset, val grab: Offset)

private val GhostWidth = 216.dp
private val GhostHeight = 76.dp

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

    var screen by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val bounds = remember { mutableStateMapOf<String, Rect>() }
    var held by remember { mutableStateOf<Held?>(null) }
    var returning by remember { mutableStateOf<Returning?>(null) }
    var carousel by remember { mutableStateOf(false) }
    val flights = remember { FlightState() }
    val flare = c.flare

    fun boundsOf(id: String, coords: LayoutCoordinates) {
        screen?.let { s -> if (s.isAttached && coords.isAttached) bounds[id] = s.localBoundingBoxOf(coords) }
    }

    fun sendBack(h: Held, velocity: Vec) {
        returning = if (reduceMotion) null else Returning(h.item, h.current, h.start, Offset(velocity.x, velocity.y), h.grab)
    }

    fun deliver(h: Held, dev: DeviceUi?, to: Offset, velocity: Vec) {
        val item = h.item
        if (dev == null) {
            haptics.error()
            sendBack(h, velocity)
            showMessage(ctx.getString(R.string.pair_first))
            return
        }
        if (!wifiOk || !dev.online) {
            haptics.error()
            sendBack(h, velocity)
            Log.i(TAG, "send blocked: ${dev.id.take(8)} $NOT_REACHABLE")
            showMessage(ctx.getString(R.string.device_not_reachable, dev.name))
            return
        }
        flights.launch(h.current, to, flare, reduceMotion)
        vm.remove(item)
        carousel = false
        scope.launch {
            try {
                val tid = repo.send(item, dev.id)
                haptics.sent()
                repo.emitSent(item.key, tid)
            } catch (e: FlickException) {
                haptics.error()
                vm.restore(item)
                showMessage(if (e.code == "not_reachable") ctx.getString(R.string.device_not_reachable, dev.name) else e.message)
            } catch (e: Exception) {
                haptics.error()
                vm.restore(item)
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
            for (d in paired) bounds["card:${d.id}"]?.let { r ->
                targets += Target(d.id, Vec(r.center.x, r.center.y), radius = r.width / 2)
            }
        } else {
            bounds[UP_ID]?.let { r -> targets += Target(UP_ID, Vec(r.center.x, r.center.y), Vec.UP, radius = r.width / 2) }
            for (d in paired) bounds["row:${d.id}"]?.let { r ->
                targets += Target(d.id, Vec(r.center.x, r.center.y), radius = r.height / 2, flickable = false)
            }
        }
        val start = Vec(h.start.x, h.start.y)
        val end = Vec(h.current.x, h.current.y)
        val res = classify(start, end, velocity, targets, cfg, carouselOnSides = !carousel)
        Log.i(TAG, "gesture: travel=${(end - start).length.roundToInt()}px speed=${velocity.length.roundToInt()}px/s ${res.describe()}")
        when (res) {
            is GestureResult.Flick, is GestureResult.Drop -> {
                val id = if (res is GestureResult.Flick) res.targetId else (res as GestureResult.Drop).targetId
                val dev = if (id == UP_ID) up else devices.firstOrNull { it.id == id }
                val rect = if (id == UP_ID) bounds[UP_ID] else bounds["card:$id"] ?: bounds["row:$id"]
                deliver(h, dev, rect?.center ?: h.current, velocity)
            }
            is GestureResult.OpenCarousel -> {
                sendBack(h, velocity)
                if (paired.isEmpty()) showMessage(ctx.getString(R.string.pair_first)) else carousel = true
            }
            is GestureResult.None -> sendBack(h, velocity)
        }
    }

    // The callbacks object lives across recompositions; always call the latest release().
    val latestRelease = rememberUpdatedState<(Vec) -> Unit> { v -> release(v) }
    val callbacks = remember {
        object : DragCallbacks {
            override fun start(item: ShareItem, at: Offset, lifted: Boolean, grab: Offset) {
                returning = null
                held = Held(item, at, at, lifted, grab)
                if (lifted) haptics.pickup()
            }
            override fun move(at: Offset) {
                val h = held ?: return
                val lifted = h.lifted || (at - h.start).getDistance() > 12f
                if (lifted && !h.lifted) haptics.pickup()
                held = h.copy(current = at, lifted = lifted)
            }
            override fun end(velocityX: Float, velocityY: Float) = latestRelease.value(Vec(velocityX, velocityY))
            override fun cancel() { held = null }
        }
    }

    val lifted = held?.takeIf { it.lifted }
    val padRect = bounds[UP_ID]
    val near = lifted != null && padRect != null &&
        (lifted.current - padRect.center).getDistance() < padRect.width * 0.75f

    Box(Modifier.fillMaxSize().background(c.background).onGloballyPositioned { screen = it }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            ScreenTitle(stringResource(R.string.app_name))
            if (!nearbyGranted) Notice(stringResource(R.string.nearby_denied), stringResource(R.string.open_settings), onOpenPermission)
            else if (!wifiOk) Notice(stringResource(R.string.no_wifi_banner))

            Box(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp), contentAlignment = Alignment.Center) {
                LandingPad(
                    device = up, wifiOk = wifiOk, armed = lifted != null && up != null, near = near,
                    modifier = Modifier.size(208.dp).onGloballyPositioned { boundsOf(UP_ID, it) }
                        .semantics { contentDescription = "flick target" },
                    onClick = { if (up == null) onPair() },
                )
            }

            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                SectionTitle(stringResource(R.string.desktops))
                paired.forEachIndexed { i, d ->
                    if (i > 0) Hairline(inset = 36.dp)
                    val online = d.online && wifiOk
                    ListRow(
                        title = d.name,
                        detail = statusText(d, wifiOk),
                        detailColor = if (online) c.ready else c.graphite,
                        leading = { StatusDot(online) },
                        trailing = { if (up?.id == d.id) Icon(FlickIcons.Check, stringResource(R.string.throw_target), tint = c.ink, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.onGloballyPositioned { boundsOf("row:${d.id}", it) },
                        onClick = { repo.saveSettings(settings.copy(lastUsed = d.id, defaultTarget = d.id)) },
                    )
                }
                if (paired.isNotEmpty()) Hairline(inset = 36.dp)
                ListRow(
                    title = stringResource(R.string.pair_desktop),
                    leading = { Icon(FlickIcons.Plus, null, tint = c.flare, modifier = Modifier.size(20.dp)) },
                    onClick = onPair,
                )
                Spacer(Modifier.height(12.dp))
            }

            Hand(vm.items, callbacks, hiddenKey = lifted?.item?.key ?: returning?.item?.key, coords = { screen })
            Row(Modifier.padding(top = 12.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(stringResource(R.string.add_photo), FlickIcons.Photo, onClick = onPickPhoto)
                Pill(stringResource(R.string.add_file), FlickIcons.File, onClick = onPickFile)
                Pill(stringResource(R.string.add_text), FlickIcons.Text, onClick = onWriteText)
            }
        }

        AnimatedVisibility(carousel, enter = fadeIn(tween(160)), exit = fadeOut(tween(120))) {
            Carousel(paired, wifiOk, onClose = { carousel = false }, onBounds = { id, coords -> boundsOf("card:$id", coords) })
        }

        returning?.let { r -> ReturnGhost(r) { if (returning === r) returning = null } }
        lifted?.let { h -> Ghost(h.item, h.current, h.grab) }
        FlightLayer(flights, cfg)
    }
}

@Composable
private fun statusText(d: DeviceUi, wifiOk: Boolean): String = when {
    d.online && wifiOk -> stringResource(R.string.ready)
    d.revoked -> stringResource(R.string.removed_on_desktop)
    else -> stringResource(R.string.not_reachable_cap)
}

interface DragCallbacks {
    fun start(item: ShareItem, at: Offset, lifted: Boolean, grab: Offset)
    fun move(at: Offset)
    fun end(velocityX: Float, velocityY: Float)
    fun cancel()
}

/**
 * Pointer handling for a throwable item. Items in the tray are picked up with a long press; the
 * hand card (the item on top) can be thrown straight away. `grab` is where on the item the finger
 * landed, as a fraction of its size, so the ghost stays under the finger at the same spot.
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

// ---------------------------------------------------------------- landing pad

/**
 * The one bold element. At rest: a quiet disc with a hairline. Armed (an item is lifted): a flare
 * ring and a soft glow. Near (the item is over it): the disc warms. Springs, no overshoot.
 */
@Composable
private fun LandingPad(device: DeviceUi?, wifiOk: Boolean, armed: Boolean, near: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = Flick.colors
    val armedT by animateFloatAsState(if (armed) 1f else 0f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow), label = "armed")
    val nearT by animateFloatAsState(if (near) 1f else 0f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMedium), label = "near")
    val scale by animateFloatAsState(if (near) 1.05f else if (armed) 1.02f else 1f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow), label = "padScale")
    val online = device?.online == true && wifiOk
    Box(modifier.scale(scale).clip(CircleShape).pressable(onClick = onClick), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2
            drawCircle(Brush.radialGradient(listOf(c.flare.copy(alpha = 0.16f * armedT), Color.Transparent), radius = r), radius = r)
            drawCircle(c.surface, radius = r - 10.dp.toPx())
            drawCircle(c.flareSoft.copy(alpha = nearT), radius = r - 10.dp.toPx())
            drawCircle(c.hairline, radius = r - 10.dp.toPx(), style = Stroke(1.dp.toPx()))
            if (armedT > 0.01f) drawCircle(c.flare.copy(alpha = armedT), radius = r - 10.dp.toPx(), style = Stroke(2.dp.toPx() * armedT))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(36.dp)) {
            Icon(FlickIcons.Throw, null, tint = if (online || device == null) c.flare else c.faint, modifier = Modifier.size(30.dp))
            Spacer(Modifier.height(10.dp))
            Text(device?.name ?: stringResource(R.string.pair_a_desktop_short), style = FlickType.name, color = c.ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Spacer(Modifier.height(2.dp))
            Text(
                when {
                    device == null -> stringResource(R.string.tap_to_pair)
                    armed && online -> stringResource(R.string.throw_up_to_send)
                    online -> stringResource(R.string.ready)
                    else -> stringResource(R.string.not_reachable_cap)
                },
                style = FlickType.caption, color = if (online) c.graphite else c.faint, textAlign = TextAlign.Center, maxLines = 2,
            )
        }
    }
}

// ---------------------------------------------------------------- carousel

@Composable
private fun Carousel(devs: List<DeviceUi>, wifiOk: Boolean, onClose: () -> Unit, onBounds: (String, LayoutCoordinates) -> Unit) {
    val c = Flick.colors
    Box(Modifier.fillMaxSize().background(c.background.copy(alpha = 0.94f)).semantics { contentDescription = "device carousel" }) {
        Column(Modifier.fillMaxWidth().padding(top = 96.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.carousel_hint), style = FlickType.heading, color = c.ink)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.carousel_sub), style = FlickType.caption, color = c.graphite)
            Spacer(Modifier.height(28.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (d in devs) {
                    val online = d.online && wifiOk
                    Column(
                        Modifier.size(136.dp).clip(RoundedCornerShape(28.dp)).background(c.surface)
                            .border(1.dp, if (online) c.flare.copy(alpha = 0.5f) else c.hairline, RoundedCornerShape(28.dp))
                            .onGloballyPositioned { onBounds(d.id, it) }
                            .semantics { contentDescription = "device card ${d.name}" }
                            .padding(14.dp),
                        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(FlickIcons.Desktop, null, tint = if (online) c.ink else c.faint, modifier = Modifier.size(26.dp))
                        Spacer(Modifier.height(10.dp))
                        Text(d.name, style = FlickType.name.copy(fontSize = FlickType.body.fontSize), color = c.ink, maxLines = 2,
                            textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
                        Text(if (online) stringResource(R.string.ready) else stringResource(R.string.offline_short), style = FlickType.caption,
                            color = if (online) c.ready else c.faint)
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            QuietButton(stringResource(R.string.close), color = c.graphite, onClick = onClose)
        }
    }
}

// ---------------------------------------------------------------- the hand

@Composable
private fun Hand(items: List<ShareItem>, cb: DragCallbacks, hiddenKey: String?, coords: () -> LayoutCoordinates?) {
    val c = Flick.colors
    if (items.isEmpty()) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).border(1.dp, c.hairline, RoundedCornerShape(24.dp)).padding(20.dp),
        ) {
            Text(stringResource(R.string.hand_empty_title), style = FlickType.name, color = c.ink)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.hand_empty), style = FlickType.caption, color = c.graphite)
        }
        return
    }
    val top = items.first()
    var me by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val hidden = hiddenKey == top.key
    val alpha by animateFloatAsState(if (hidden) 0f else 1f, tween(if (hidden) 60 else 140), label = "handAlpha")
    HandCard(
        top,
        Modifier.fillMaxWidth().alpha(alpha)
            .onGloballyPositioned { me = it }
            .throwable(top, longPress = false, cb, coords) { me }
            .semantics { contentDescription = "hand card" },
    )
    if (items.size > 1) {
        Row(Modifier.padding(top = 10.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (it in items.drop(1)) {
                var lc by remember(it.key) { mutableStateOf<LayoutCoordinates?>(null) }
                Thumb(it, Modifier.size(56.dp).alpha(if (hiddenKey == it.key) 0f else 1f)
                    .onGloballyPositioned { x -> lc = x }
                    .throwable(it, longPress = true, cb, coords) { lc })
            }
        }
    }
}

@Composable
private fun HandCard(item: ShareItem, modifier: Modifier) {
    val c = Flick.colors
    Row(
        modifier.shadow(10.dp, RoundedCornerShape(24.dp), ambientColor = c.ink.copy(alpha = 0.10f), spotColor = c.ink.copy(alpha = 0.14f))
            .clip(RoundedCornerShape(24.dp)).background(c.raised).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumb(item, Modifier.size(56.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(itemTitle(item), style = FlickType.name, color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(itemDetail(item), style = FlickType.caption, color = c.graphite, maxLines = 1)
        }
        Icon(FlickIcons.Up, null, tint = c.faint, modifier = Modifier.size(20.dp))
    }
}

private fun itemTitle(item: ShareItem): String = when (item) {
    is ShareItem.Files -> if (item.files.size == 1) item.files[0].name else "${item.files.size} files"
    is ShareItem.Text -> item.text.trim().replace(Regex("\\s+"), " ")
    is ShareItem.Link -> item.url.removePrefix("https://").removePrefix("http://")
}

@Composable
private fun itemDetail(item: ShareItem): String = when (item) {
    is ShareItem.Files -> stringResource(R.string.size_throw_hint, Repository.human(item.files.sumOf { it.size }))
    is ShareItem.Text -> stringResource(R.string.text_throw_hint)
    is ShareItem.Link -> stringResource(R.string.link_throw_hint)
}

private fun itemIcon(item: ShareItem): ImageVector = when (item) {
    is ShareItem.Files -> if (item.files.first().mime.startsWith("image/")) FlickIcons.Photo else FlickIcons.File
    is ShareItem.Text -> FlickIcons.Text
    is ShareItem.Link -> FlickIcons.Link
}

/** Square thumbnail: the image itself for photos, otherwise a quiet tile with the item's icon. */
@Composable
private fun Thumb(item: ShareItem, modifier: Modifier) {
    val ctx = LocalContext.current
    val c = Flick.colors
    val src = (item as? ShareItem.Files)?.files?.first()
    val bmp by produceState<Bitmap?>(null, src) {
        value = if (src == null || !src.mime.startsWith("image/")) null else withContext(Dispatchers.IO) {
            runCatching {
                if (src.uri != null) ctx.contentResolver.loadThumbnail(src.uri, Size(256, 256), null)
                else android.graphics.BitmapFactory.decodeFile(src.file!!.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 })
            }.getOrNull()
        }
    }
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(c.background), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Icon(itemIcon(item), null, tint = c.graphite, modifier = Modifier.size(24.dp))
    }
}

/** The lifted item: a compact copy of the hand card that keeps the grab point under the finger. */
@Composable
private fun BoxScope.Ghost(item: ShareItem, at: Offset, grab: Offset) {
    val d = LocalDensity.current
    val w = with(d) { GhostWidth.toPx() }
    val h = with(d) { GhostHeight.toPx() }
    val lift by animateFloatAsState(1.04f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium), label = "lift")
    GhostCard(item, Modifier.offset { IntOffset((at.x - w * grab.x).roundToInt(), (at.y - h * grab.y).roundToInt()) }.scale(lift))
}

@Composable
private fun ReturnGhost(r: Returning, onDone: () -> Unit) {
    val d = LocalDensity.current
    val w = with(d) { GhostWidth.toPx() }
    val h = with(d) { GhostHeight.toPx() }
    val pos = remember(r) { Animatable(r.from, Offset.VectorConverter) }
    LaunchedEffect(r) {
        // Momentum carried from the release, a little bounce because the gesture had momentum.
        pos.animateTo(r.to, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow), initialVelocity = r.velocity)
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
            .shadow(18.dp, RoundedCornerShape(20.dp), ambientColor = c.ink.copy(alpha = 0.18f), spotColor = c.ink.copy(alpha = 0.22f))
            .clip(RoundedCornerShape(20.dp)).background(c.raised).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumb(item, Modifier.size(56.dp))
        Spacer(Modifier.width(10.dp))
        Text(itemTitle(item), style = FlickType.caption.copy(fontWeight = FlickType.name.fontWeight), color = c.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun <T> StateFlow<T>.collectAsStateCompat() = collectAsStateWithLifecycle()
