package org.flick.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.flick.android.BuildConfig
import org.flick.android.R
import org.flick.android.net.FlickException
import org.flick.android.net.Repository
import org.flick.android.net.TransferUi
import java.util.Date

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Flick.colors.ink, unfocusedBorderColor = Flick.colors.rule,
    focusedContainerColor = Flick.colors.paper, unfocusedContainerColor = Flick.colors.paper,
    cursorColor = Flick.colors.accent, focusedLabelColor = Flick.colors.graphite, unfocusedLabelColor = Flick.colors.graphite,
)

// ---------------------------------------------------------------- Pair

@Composable
fun PairScreen(repo: Repository, onDone: () -> Unit, showMessage: (String) -> Unit) {
    val c = Flick.colors
    val devices by repo.devices.collectAsStateCompat()
    val wifiOk by repo.wifiOk.collectAsStateCompat()
    val nearby = devices.filter { !it.paired && it.host != null }
    var selected by remember { mutableStateOf<String?>(null) }
    var manualOpen by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failedCodes = remember { mutableSetOf<String>() }
    val scope = rememberCoroutineScope()
    val chosen = selected ?: nearby.singleOrNull()?.id

    fun address(): Pair<String, Int>? {
        if (manualOpen) {
            val m = Regex("^\\s*\\[?([0-9A-Za-z.:-]+?)]?:(\\d{1,5})\\s*$").find(manual) ?: return null
            return m.groupValues[1] to m.groupValues[2].toInt()
        }
        return nearby.firstOrNull { it.id == chosen }?.let { it.host!! to it.port!! }
    }

    fun submit() {
        val addr = address() ?: return
        if (code.length != 6 || busy) return
        if (code in failedCodes) { error = repo.app.getString(R.string.code_used); return }
        busy = true
        scope.launch {
            try {
                val rec = repo.pair(addr.first, addr.second, code)
                showMessage(repo.app.getString(R.string.paired_with, rec.name))
                onDone()
            } catch (e: FlickException) {
                if (e.code == "pairing_failed" || e.code == "code_expired") failedCodes += code
                error = e.message
            } finally {
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().background(c.paper).imePadding().padding(horizontal = 24.dp)) {
        Box(Modifier.padding(top = 8.dp).size(48.dp).pressable(onClick = onDone), contentAlignment = Alignment.CenterStart) {
            Icon(FlickIcons.Back, stringResource(R.string.cancel), tint = c.ink, modifier = Modifier.size(24.dp))
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            ScreenTitle(stringResource(R.string.pair_title))
            Text(stringResource(R.string.pair_instructions), style = FlickType.body, color = c.graphite)
            if (!wifiOk) Notice(stringResource(R.string.no_wifi_banner))

            SectionLabel(stringResource(R.string.code_label))
            CodeField(code, { code = it; error = null }, isError = error != null, onDone = ::submit, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            AnimatedVisibility(error != null) {
                Text(error ?: "", style = FlickType.caption, color = c.danger, modifier = Modifier.padding(top = 12.dp))
            }

            SectionLabel(stringResource(R.string.desktops_nearby))
            AnimatedVisibility(!manualOpen, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                Column {
                    if (nearby.isEmpty()) Text(stringResource(R.string.none_nearby), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(vertical = 8.dp))
                    nearby.forEach { d ->
                        Row2(d.name, note = "${d.host}:${d.port}", leading = { Choice(d.id == chosen) }, onClick = { selected = d.id; error = null })
                    }
                }
            }
            AnimatedVisibility(manualOpen, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                OutlinedTextField(
                    manual, { manual = it; error = null }, singleLine = true,
                    label = { Text(stringResource(R.string.manual_address)) },
                    placeholder = { Text("192.168.1.20:35085", color = c.faint) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = RoundedCornerShape(8.dp), colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            TextAction(stringResource(if (manualOpen) R.string.pick_from_list else R.string.enter_address), color = c.graphite) {
                manualOpen = !manualOpen; error = null
            }
            Spacer(Modifier.height(24.dp))
        }
        PrimaryButton(
            stringResource(R.string.pair), enabled = code.length == 6 && address() != null, busy = busy,
            modifier = Modifier.padding(bottom = 20.dp), onClick = ::submit,
        )
    }
}

// ---------------------------------------------------------------- Activity

@Composable
fun ActivityScreen(repo: Repository) {
    val c = Flick.colors
    val items by repo.transfers.collectAsStateCompat()
    Column(Modifier.fillMaxSize().background(c.paper).padding(horizontal = 24.dp)) {
        ScreenTitle(stringResource(R.string.activity))
        if (items.isEmpty()) {
            Column(Modifier.padding(top = 40.dp)) {
                Text(stringResource(R.string.activity_empty_title), style = FlickType.heading, color = c.ink)
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.activity_empty), style = FlickType.body, color = c.graphite)
            }
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
            itemsIndexed(items, key = { _, t -> t.id }) { i, t ->
                if (i > 0) Rule(Modifier.padding(start = 64.dp))
                TransferRow(t, repo)
            }
        }
    }
}

/** Swiss list row: a fixed time column, then what and where, then one action. */
@Composable
private fun TransferRow(t: TransferUi, repo: Repository) {
    val ctx = LocalContext.current
    val c = Flick.colors
    val running = t.state == "running" || t.state == "waiting"
    val failed = t.state == "failed"
    val primary: (() -> Unit)? = when {
        t.savedUri != null -> { -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, t.savedUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)) } }
        t.kind == "url" && t.content != null && !t.outgoing -> { -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.content)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
        t.content != null -> { -> ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Flick", t.content)) }
        else -> null
    }
    val action = when {
        running -> stringResource(R.string.cancel)
        t.savedUri != null -> stringResource(R.string.open_file)
        t.kind == "url" && !t.outgoing -> stringResource(R.string.open_link)
        t.content != null -> stringResource(R.string.copy)
        else -> null
    }
    val time = DateFormat.getTimeFormat(ctx).format(Date(t.time))
    val where = if (t.outgoing) stringResource(R.string.to_device, t.peerName) else stringResource(R.string.from_device, t.peerName)
    val detail = when {
        failed -> stringResource(R.string.failed_detail, t.detail)
        running && t.kind == "files" -> stringResource(R.string.progress_of, Repository.human(t.done), Repository.human(t.total))
        else -> where
    }
    val base = Modifier.fillMaxWidth().defaultMinSize(minHeight = 64.dp)
    Column((if (!running && primary != null) base.pressable(onClick = primary) else base).padding(vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.width(64.dp)) {
                Text(time, style = FlickType.caption.copy(fontFeatureSettings = "tnum"), color = c.graphite)
                Icon(if (t.outgoing) FlickIcons.Up else FlickIcons.Down, if (t.outgoing) "Sent" else "Received",
                    tint = if (running) c.accent else c.faint, modifier = Modifier.padding(top = 4.dp).size(16.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(t.title, style = FlickType.name, color = c.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(detail, style = FlickType.caption, color = if (failed) c.danger else c.graphite, maxLines = 2)
            }
            if (action != null) TextAction(action, color = if (running) c.graphite else c.ink, modifier = Modifier.padding(start = 12.dp)) {
                if (running) repo.cancel(t.id) else primary?.invoke()
            }
        }
        if (t.kind == "files" && running) {
            val frac = if (t.total > 0) (t.done.toFloat() / t.total).coerceIn(0f, 1f) else 0f
            val shown by animateFloatAsState(frac, tween(200), label = "progress")
            Box(Modifier.padding(start = 64.dp, top = 10.dp).fillMaxWidth().height(2.dp).background(c.rule)) {
                Box(Modifier.fillMaxWidth(shown).height(2.dp).background(c.accent))
            }
        }
    }
}

// ---------------------------------------------------------------- Settings

@Composable
fun SettingsScreen(repo: Repository, nearbyGranted: Boolean, onOpenPermission: () -> Unit) {
    val c = Flick.colors
    val s by repo.settings.collectAsStateCompat()
    val devices by repo.devices.collectAsStateCompat()
    val paired = devices.filter { it.paired }
    var name by remember(s.deviceName) { mutableStateOf(s.deviceName) }
    var confirmClear by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(c.paper).padding(horizontal = 24.dp).verticalScroll(rememberScrollState())) {
        ScreenTitle(stringResource(R.string.settings))

        SectionLabel(stringResource(R.string.this_phone))
        OutlinedTextField(
            name, { name = it.take(63) }, singleLine = true, label = { Text(stringResource(R.string.device_name)) },
            shape = RoundedCornerShape(8.dp), colors = fieldColors(), modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            trailingIcon = {
                if (name.isNotBlank() && name.trim() != s.deviceName)
                    TextAction(stringResource(R.string.save), color = c.accent, modifier = Modifier.padding(end = 12.dp)) {
                        repo.saveSettings(s.copy(deviceName = name.trim()))
                    }
            },
        )
        Text(stringResource(R.string.device_name_note), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(top = 6.dp))

        SectionLabel(stringResource(R.string.throw_to))
        if (paired.isEmpty()) Text(stringResource(R.string.no_devices), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(vertical = 8.dp))
        paired.forEach { d ->
            val chosen = (s.lastUsed ?: s.defaultTarget) == d.id
            Row2(d.name, leading = { Choice(chosen) }, onClick = { repo.saveSettings(s.copy(defaultTarget = d.id, lastUsed = d.id)) })
        }

        SectionLabel(stringResource(R.string.throwing))
        Row2(
            stringResource(R.string.wrist_flick), note = stringResource(R.string.wrist_flick_note),
            trailing = { Toggle(s.gyroFlick, stringResource(R.string.wrist_flick)) { repo.saveSettings(s.copy(gyroFlick = it)) } },
        )

        SectionLabel(stringResource(R.string.motion))
        Row2(
            stringResource(R.string.reduce_motion), note = stringResource(R.string.reduce_motion_note),
            trailing = { Toggle(s.reduceMotion, stringResource(R.string.reduce_motion)) { repo.saveSettings(s.copy(reduceMotion = it)) } },
        )

        SectionLabel(stringResource(R.string.connection))
        Row2(
            stringResource(R.string.permission_title),
            note = if (nearbyGranted) stringResource(R.string.permission_ok) else stringResource(R.string.permission_missing),
            noteColor = if (nearbyGranted) c.graphite else c.danger,
            trailing = { if (!nearbyGranted) TextAction(stringResource(R.string.allow), color = c.accent, onClick = onOpenPermission) },
        )
        Text(stringResource(R.string.background_note), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(top = 4.dp))

        SectionLabel(stringResource(R.string.paired_devices))
        paired.forEach { d -> Row2(d.name, leading = { Icon(FlickIcons.Desktop, null, tint = c.graphite, modifier = Modifier.size(20.dp)) }) }
        if (paired.isNotEmpty()) TextAction(stringResource(R.string.clear_paired), color = c.danger) { confirmClear = true }
        Text(stringResource(R.string.clear_paired_note), style = FlickType.caption, color = c.graphite)

        Spacer(Modifier.height(40.dp))
        Rule()
        Text(stringResource(R.string.about_line, BuildConfig.VERSION_NAME), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(top = 12.dp))
        Text(stringResource(R.string.fingerprint_label, repo.identity.fingerprint.take(16)), style = FlickType.caption, color = c.graphite)
        Spacer(Modifier.height(32.dp))
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        containerColor = c.paper,
        shape = RoundedCornerShape(12.dp),
        title = { Text(stringResource(R.string.clear_paired_q), style = FlickType.heading, color = c.ink) },
        text = { Text(stringResource(R.string.clear_paired_body), style = FlickType.body, color = c.graphite) },
        confirmButton = { TextAction(stringResource(R.string.clear), color = c.danger) { repo.clearPairings(); confirmClear = false } },
        dismissButton = { TextAction(stringResource(R.string.cancel), color = c.ink) { confirmClear = false } },
    )
}
