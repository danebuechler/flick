package org.flick.android.ui

import android.graphics.Bitmap
import android.util.Log
import android.util.Size
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

private data class Held(val item: ShareItem, val start: Offset, val current: Offset, val lifted: Boolean)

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
    var carousel by remember { mutableStateOf(false) }
    val flights = remember { FlightState() }

    fun boundsOf(id: String, c: LayoutCoordinates) {
        screen?.let { s -> if (s.isAttached && c.isAttached) bounds[id] = s.localBoundingBoxOf(c) }
    }

    fun deliver(item: ShareItem, dev: DeviceUi?, from: Offset, to: Offset) {
        if (dev == null) {
            haptics.error()
            showMessage(ctx.getString(R.string.pair_first))
            return
        }
        if (!wifiOk || !dev.online) {
            haptics.error()
            Log.i(TAG, "send blocked: ${dev.id.take(8)} $NOT_REACHABLE")
            showMessage("${dev.name}: $NOT_REACHABLE")
            return
        }
        flights.launch(from, to, FlickColors.Ember, reduceMotion)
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
                showMessage(if (e.code == "not_reachable") "${dev.name}: $NOT_REACHABLE" else e.message)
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
                deliver(h.item, dev, h.current, rect?.center ?: h.current)
            }
            is GestureResult.OpenCarousel -> {
                if (paired.isEmpty()) showMessage(ctx.getString(R.string.pair_first)) else carousel = true
            }
            is GestureResult.None -> Unit
        }
    }

    // The callbacks object lives across recompositions; always call the latest release().
    val latestRelease = rememberUpdatedState<(Vec) -> Unit> { v -> release(v) }
    val callbacks = remember {
        object : DragCallbacks {
            override fun start(item: ShareItem, at: Offset, lifted: Boolean) {
                held = Held(item, at, at, lifted)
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

    Box(Modifier.fillMaxSize().onGloballyPositioned { screen = it }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                StatusChip(if (wifiOk) stringResource(R.string.on_wifi) else stringResource(R.string.no_wifi), wifiOk)
            }
            if (!nearbyGranted) Banner(stringResource(R.string.nearby_denied), stringResource(R.string.open_settings), onOpenPermission)
            else if (!wifiOk) Banner(stringResource(R.string.no_wifi_banner), null, null)

            // The big "flick here" target: an upward throw anywhere sends to this desktop.
            Box(Modifier.fillMaxWidth().padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                FlickTarget(
                    device = up, wifiOk = wifiOk, active = held?.lifted == true,
                    modifier = Modifier.size(196.dp).onGloballyPositioned { boundsOf(UP_ID, it) }
                        .semantics { contentDescription = "flick target" },
                    onClick = { if (up == null) onPair() },
                )
            }

            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.devices), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                if (paired.isEmpty()) Text(stringResource(R.string.no_devices), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (d in paired) DeviceRow(d, wifiOk, highlighted = held?.lifted == true,
                    modifier = Modifier.onGloballyPositioned { boundsOf("row:${d.id}", it) })
                TextButton(onClick = onPair) { Text(stringResource(R.string.pair_desktop)) }
            }

            Hand(vm.items, callbacks, onPickPhoto, onPickFile, onWriteText,
                hiddenKey = held?.takeIf { it.lifted }?.item?.key, coords = { screen })
            Spacer(Modifier.height(8.dp))
        }

        AnimatedVisibility(carousel, enter = fadeIn(), exit = fadeOut()) {
            Carousel(paired, wifiOk, onClose = { carousel = false }, onBounds = { id, c -> boundsOf("card:$id", c) })
        }

        held?.takeIf { it.lifted }?.let { h -> Ghost(h.item, h.current) }
        FlightLayer(flights, cfg)
    }
}

interface DragCallbacks {
    fun start(item: ShareItem, at: Offset, lifted: Boolean)
    fun move(at: Offset)
    fun end(velocityX: Float, velocityY: Float)
    fun cancel()
}

/**
 * Pointer handling for a throwable item. Items in the tray are picked up with a long press;
 * the hand card (the item on top) can be thrown straight away.
 */
fun Modifier.throwable(item: ShareItem, longPress: Boolean, cb: DragCallbacks, coords: () -> LayoutCoordinates?, self: () -> LayoutCoordinates?): Modifier =
    pointerInput(item.key, longPress) {
        fun toScreen(p: Offset): Offset {
            val s = coords(); val me = self()
            return if (s != null && me != null && s.isAttached && me.isAttached) s.localPositionOf(me, p) else p
        }
        val tracker = VelocityTracker()
        if (longPress) {
            detectDragGesturesAfterLongPress(
                onDragStart = { p -> tracker.resetTracking(); cb.start(item, toScreen(p), lifted = true) },
                onDrag = { change, _ -> tracker.addPointerInputChange(change); change.consume(); cb.move(toScreen(change.position)) },
                onDragEnd = { val v = tracker.calculateVelocity(); cb.end(v.x, v.y) },
                onDragCancel = { cb.cancel() },
            )
        } else {
            awaitEachGesture {
                val down = awaitFirstDown()
                tracker.resetTracking()
                tracker.addPointerInputChange(down)
                cb.start(item, toScreen(down.position), lifted = false)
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

@Composable
private fun FlickTarget(device: DeviceUi?, wifiOk: Boolean, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val scale by animateFloatAsState(if (active) 1.06f else 1f, label = "targetScale")
    val online = device?.online == true && wifiOk
    Box(modifier.scale(scale).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val ring = Brush.sweepGradient(listOf(FlickColors.Ember, FlickColors.Gold, FlickColors.Violet, FlickColors.Ember))
            drawCircle(ring, radius = size.minDimension / 2 - 6.dp.toPx(), style = Stroke(width = if (active) 10.dp.toPx() else 6.dp.toPx()), alpha = if (online) 1f else 0.35f)
            drawCircle(Brush.radialGradient(listOf(FlickColors.Ember.copy(alpha = if (active) 0.28f else 0.14f), Color.Transparent)), radius = size.minDimension / 2 - 12.dp.toPx())
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            Text("↑", fontSize = 30.sp, color = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.flick_here), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(device?.name ?: stringResource(R.string.tap_to_pair), style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            if (device != null) Text(if (online) stringResource(R.string.online) else NOT_REACHABLE,
                style = MaterialTheme.typography.labelSmall, color = if (online) FlickColors.Online else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun DeviceRow(d: DeviceUi, wifiOk: Boolean, highlighted: Boolean, modifier: Modifier) {
    val online = d.online && wifiOk
    Surface(
        modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = if (highlighted && online) androidx.compose.foundation.BorderStroke(2.dp, FlickColors.Gold) else null,
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (online) FlickColors.Online else FlickColors.Offline))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (online) stringResource(R.string.online) else if (!wifiOk) NOT_REACHABLE else d.status,
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(if (d.platform == "linux") "desktop" else d.platform, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Carousel(devs: List<DeviceUi>, wifiOk: Boolean, onClose: () -> Unit, onBounds: (String, LayoutCoordinates) -> Unit) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background.copy(alpha = 0.86f)).semantics { contentDescription = "device carousel" }) {
        Column(Modifier.fillMaxWidth().padding(top = 80.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.carousel_hint), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(18.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                for (d in devs) {
                    val online = d.online && wifiOk
                    Surface(
                        Modifier.size(132.dp).onGloballyPositioned { onBounds(d.id, it) }
                            .semantics { contentDescription = "device card ${d.name}" },
                        shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface,
                        border = androidx.compose.foundation.BorderStroke(2.dp, if (online) FlickColors.Gold else FlickColors.Offline),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(12.dp).clip(CircleShape).background(if (online) FlickColors.Online else FlickColors.Offline))
                            Spacer(Modifier.height(8.dp))
                            Text(d.name, maxLines = 2, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                            Text(if (online) stringResource(R.string.online) else NOT_REACHABLE, textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
        }
    }
}

@Composable
private fun Hand(
    items: List<ShareItem>, cb: DragCallbacks, onPickPhoto: () -> Unit, onPickFile: () -> Unit, onWriteText: () -> Unit,
    hiddenKey: String?, coords: () -> LayoutCoordinates?,
) {
    Column(Modifier.fillMaxWidth()) {
        if (items.isEmpty()) {
            Surface(Modifier.fillMaxWidth().heightIn(min = 120.dp), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                Box(contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.hand_empty), textAlign = TextAlign.Center, modifier = Modifier.padding(20.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            val top = items.first()
            var me by remember { mutableStateOf<LayoutCoordinates?>(null) }
            ItemCard(top, Modifier.fillMaxWidth().height(120.dp).alpha(if (hiddenKey == top.key) 0.25f else 1f)
                .onGloballyPositioned { me = it }
                .throwable(top, longPress = false, cb, coords) { me }
                .semantics { contentDescription = "hand card" }, big = true)
            if (items.size > 1) {
                Spacer(Modifier.height(8.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (it in items.drop(1)) {
                        var c by remember(it.key) { mutableStateOf<LayoutCoordinates?>(null) }
                        ItemCard(it, Modifier.size(96.dp).alpha(if (hiddenKey == it.key) 0.25f else 1f)
                            .onGloballyPositioned { lc -> c = lc }
                            .throwable(it, longPress = true, cb, coords) { c }, big = false)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onPickPhoto) { Text(stringResource(R.string.add_photo)) }
            OutlinedButton(onClick = onPickFile) { Text(stringResource(R.string.add_file)) }
            OutlinedButton(onClick = onWriteText) { Text(stringResource(R.string.add_text)) }
        }
    }
}

@Composable
fun ItemCard(item: ShareItem, modifier: Modifier, big: Boolean) {
    Surface(modifier, shape = RoundedCornerShape(if (big) 20.dp else 16.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 3.dp,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            when (item) {
                is ShareItem.Files -> {
                    val f = item.files.first()
                    Thumb(item, Modifier.size(if (big) 92.dp else 70.dp).clip(RoundedCornerShape(12.dp)))
                    if (big) {
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(if (item.files.size == 1) f.name else "${item.files.size} files", maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                            Text(Repository.human(item.files.sumOf { it.size }), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(stringResource(R.string.throw_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                is ShareItem.Text -> TextishCard("“", item.text, big)
                is ShareItem.Link -> TextishCard("↗", item.url, big)
            }
        }
    }
}

@Composable
private fun TextishCard(glyph: String, text: String, big: Boolean) {
    Text(glyph, fontSize = if (big) 34.sp else 24.sp, color = MaterialTheme.colorScheme.primary)
    Spacer(Modifier.width(8.dp))
    Column {
        Text(text, maxLines = if (big) 3 else 3, overflow = TextOverflow.Ellipsis, style = if (big) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodySmall)
        if (big) Text(stringResource(R.string.throw_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun Thumb(item: ShareItem.Files, modifier: Modifier) {
    val ctx = LocalContext.current
    val src = item.files.first()
    val bmp by produceState<Bitmap?>(null, src) {
        value = if (!src.mime.startsWith("image/")) null else withContext(Dispatchers.IO) {
            runCatching {
                if (src.uri != null) ctx.contentResolver.loadThumbnail(src.uri, Size(256, 256), null)
                else android.graphics.BitmapFactory.decodeFile(src.file!!.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 })
            }.getOrNull()
        }
    }
    Box(modifier.background(Brush.linearGradient(listOf(FlickColors.Ember.copy(alpha = 0.25f), FlickColors.Violet.copy(alpha = 0.25f)))), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Text(src.name.substringAfterLast('.', "file").take(4).uppercase(), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun BoxScope.Ghost(item: ShareItem, at: Offset) {
    val d = LocalDensity.current
    val w = with(d) { 120.dp.toPx() }
    val h = with(d) { 84.dp.toPx() }
    ItemCard(item, Modifier.offset { IntOffset((at.x - w / 2).roundToInt(), (at.y - h / 2).roundToInt()) }
        .size(120.dp, 84.dp).shadow(14.dp, RoundedCornerShape(16.dp)).scale(1.04f)
        .border(2.dp, FlickColors.Gold, RoundedCornerShape(16.dp)), big = false)
}

@Composable
private fun StatusChip(text: String, ok: Boolean) {
    Row(Modifier.clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (ok) FlickColors.Online else FlickColors.Offline))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
fun Banner(text: String, action: String?, onAction: (() -> Unit)?) {
    Surface(Modifier.fillMaxWidth().padding(top = 10.dp), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(12.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            if (action != null && onAction != null) Button(onClick = onAction, modifier = Modifier.padding(top = 6.dp)) { Text(action) }
        }
    }
}

@Composable
fun <T> StateFlow<T>.collectAsStateCompat() = collectAsStateWithLifecycle()
