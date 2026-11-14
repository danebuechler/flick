package org.flick.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.flick.android.BuildConfig
import org.flick.android.R
import org.flick.android.net.FlickException
import org.flick.android.net.Repository
import org.flick.android.net.TransferUi

@Composable
private fun flatFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Flick.colors.ink, unfocusedBorderColor = Flick.colors.hairline,
    focusedContainerColor = Flick.colors.surface, unfocusedContainerColor = Flick.colors.surface,
    cursorColor = Flick.colors.flare, focusedLabelColor = Flick.colors.graphite, unfocusedLabelColor = Flick.colors.graphite,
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

    Column(Modifier.fillMaxSize().background(c.background).imePadding().padding(horizontal = 24.dp)) {
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).pressable(onClick = onDone), contentAlignment = Alignment.CenterStart) {
                Icon(FlickIcons.Back, stringResource(R.string.cancel), tint = c.ink, modifier = Modifier.size(24.dp))
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            ScreenTitle(stringResource(R.string.pair_title))
            Text(stringResource(R.string.pair_instructions), style = FlickType.body, color = c.graphite)
            if (!wifiOk) Notice(stringResource(R.string.no_wifi_banner))

            SectionTitle(stringResource(R.string.desktops_nearby))
            if (nearby.isEmpty() && !manualOpen) Text(stringResource(R.string.none_nearby), style = FlickType.caption, color = c.graphite)
            AnimatedVisibility(!manualOpen) {
                Column {
                    nearby.forEachIndexed { i, d ->
                        if (i > 0) Hairline(inset = 36.dp)
                        ListRow(
                            title = d.name, detail = "${d.host}:${d.port}",
                            leading = { Choice(d.id == chosen) },
                            onClick = { selected = d.id; error = null },
                        )
                    }
                }
            }
            QuietButton(
                stringResource(if (manualOpen) R.string.pick_from_list else R.string.enter_address),
                color = c.graphite, onClick = { manualOpen = !manualOpen; error = null },
            )
            AnimatedVisibility(manualOpen, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                OutlinedTextField(
                    manual, { manual = it; error = null }, singleLine = true,
                    label = { Text(stringResource(R.string.manual_address)) },
                    placeholder = { Text("192.168.1.20:35085", color = c.faint) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = RoundedCornerShape(14.dp), colors = flatFieldColors(),
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
            }

            SectionTitle(stringResource(R.string.code_label))
            CodeField(code, { code = it; error = null }, isError = error != null, onDone = ::submit, modifier = Modifier.fillMaxWidth())
            AnimatedVisibility(error != null) {
                Text(error ?: "", style = FlickType.caption, color = c.danger, modifier = Modifier.padding(top = 10.dp))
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
    Column(Modifier.fillMaxSize().background(c.background).padding(horizontal = 24.dp)) {
        ScreenTitle(stringResource(R.string.activity))
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(bottom = 80.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(FlickIcons.Activity, null, tint = c.faint, modifier = Modifier.size(28.dp))
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.activity_empty_title), style = FlickType.name, color = c.ink)
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.activity_empty), style = FlickType.caption, color = c.graphite)
                }
            }
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
            itemsIndexed(items, key = { _, t -> t.id }) { i, t ->
                if (i > 0) Hairline(inset = 48.dp)
                TransferRow(t, repo)
            }
        }
    }
}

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
    val whenText = DateUtils.getRelativeTimeSpanString(t.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
    val who = if (t.outgoing) stringResource(R.string.to_device, t.peerName) else stringResource(R.string.from_device, t.peerName)
    val detail = when {
        failed -> stringResource(R.string.failed_detail, t.detail)
        running && t.kind == "files" -> "${Repository.human(t.done)} of ${Repository.human(t.total)}, ${t.detail.ifEmpty { stringResource(R.string.in_progress) }}"
        else -> "$who, $whenText"
    }
    Column {
        ListRow(
            title = t.title,
            detail = detail,
            detailColor = if (failed) c.danger else c.graphite,
            leading = {
                Box(Modifier.size(32.dp).clip(CircleShape).background(if (running) c.flareSoft else c.surface), contentAlignment = Alignment.Center) {
                    Icon(if (t.outgoing) FlickIcons.Up else FlickIcons.Down, null, tint = if (running) c.flare else c.ink, modifier = Modifier.size(16.dp))
                }
            },
            trailing = {
                if (action != null) QuietButton(action, color = if (running) c.graphite else c.ink) {
                    if (running) repo.cancel(t.id) else primary?.invoke()
                }
            },
            onClick = if (running) null else primary,
        )
        if (t.kind == "files" && running) {
            val frac = if (t.total > 0) (t.done.toFloat() / t.total).coerceIn(0f, 1f) else 0f
            val shown by animateFloatAsState(frac, tween(200), label = "progress")
            Box(Modifier.padding(start = 36.dp, bottom = 10.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(c.hairline)) {
                Box(Modifier.fillMaxWidth(shown).height(3.dp).background(c.flare))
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

    Column(Modifier.fillMaxSize().background(c.background).padding(horizontal = 24.dp).verticalScroll(rememberScrollState())) {
        ScreenTitle(stringResource(R.string.settings))

        SectionTitle(stringResource(R.string.this_phone))
        OutlinedTextField(
            name, { name = it.take(63) }, singleLine = true, label = { Text(stringResource(R.string.device_name)) },
            shape = RoundedCornerShape(14.dp), colors = flatFieldColors(), modifier = Modifier.fillMaxWidth(),
            trailingIcon = {
                if (name.isNotBlank() && name.trim() != s.deviceName)
                    QuietButton(stringResource(R.string.save), color = c.flare, modifier = Modifier.padding(end = 8.dp)) {
                        repo.saveSettings(s.copy(deviceName = name.trim()))
                    }
            },
        )
        Text(stringResource(R.string.device_name_note), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(top = 6.dp))

        SectionTitle(stringResource(R.string.throw_to))
        if (paired.isEmpty()) Text(stringResource(R.string.no_devices), style = FlickType.caption, color = c.graphite)
        paired.forEachIndexed { i, d ->
            if (i > 0) Hairline(inset = 36.dp)
            val chosen = (s.lastUsed ?: s.defaultTarget) == d.id
            ListRow(d.name, leading = { Choice(chosen) }, onClick = { repo.saveSettings(s.copy(defaultTarget = d.id, lastUsed = d.id)) })
        }
        Text(stringResource(R.string.default_target_note), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(top = 6.dp))

        SectionTitle(stringResource(R.string.motion))
        ListRow(
            stringResource(R.string.reduce_motion), detail = stringResource(R.string.reduce_motion_note),
            trailing = {
                Switch(
                    checked = s.reduceMotion, onCheckedChange = { repo.saveSettings(s.copy(reduceMotion = it)) },
                    colors = SwitchDefaults.colors(checkedTrackColor = c.ink, checkedThumbColor = c.background,
                        uncheckedTrackColor = c.hairline, uncheckedThumbColor = c.surface, uncheckedBorderColor = Color.Transparent),
                )
            },
        )

        SectionTitle(stringResource(R.string.connection))
        ListRow(
            stringResource(R.string.permission_title),
            detail = if (nearbyGranted) stringResource(R.string.permission_ok) else stringResource(R.string.permission_missing),
            detailColor = if (nearbyGranted) c.graphite else c.danger,
            trailing = { if (!nearbyGranted) QuietButton(stringResource(R.string.allow), color = c.flare, onClick = onOpenPermission) },
        )
        Hairline()
        Text(stringResource(R.string.background_note), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(vertical = 12.dp))

        SectionTitle(stringResource(R.string.paired_devices))
        paired.forEachIndexed { i, d ->
            if (i > 0) Hairline(inset = 36.dp)
            ListRow(d.name, leading = { Icon(FlickIcons.Desktop, null, tint = c.graphite, modifier = Modifier.size(20.dp)) })
        }
        if (paired.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            QuietButton(stringResource(R.string.clear_paired), color = c.danger) { confirmClear = true }
        }
        Text(stringResource(R.string.clear_paired_note), style = FlickType.caption, color = c.graphite, modifier = Modifier.padding(top = 2.dp))

        Spacer(Modifier.height(36.dp))
        Text(stringResource(R.string.about_line, BuildConfig.VERSION_NAME), style = FlickType.caption, color = c.faint)
        Text(stringResource(R.string.fingerprint_label, repo.identity.fingerprint.take(16)), style = FlickType.caption, color = c.faint)
        Spacer(Modifier.height(32.dp))
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        containerColor = c.surface,
        title = { Text(stringResource(R.string.clear_paired_q), style = FlickType.heading, color = c.ink) },
        text = { Text(stringResource(R.string.clear_paired_body), style = FlickType.body, color = c.graphite) },
        confirmButton = { QuietButton(stringResource(R.string.clear), color = c.danger) { repo.clearPairings(); confirmClear = false } },
        dismissButton = { QuietButton(stringResource(R.string.cancel), color = c.ink) { confirmClear = false } },
    )
}
