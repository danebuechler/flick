package org.flick.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.flick.android.BuildConfig
import org.flick.android.R
import org.flick.android.net.FlickException
import org.flick.android.net.Repository
import org.flick.android.net.TransferUi
import java.text.DateFormat
import java.util.Date

// ---------------------------------------------------------------- Pair

@Composable
fun PairScreen(repo: Repository, onDone: () -> Unit, showMessage: (String) -> Unit) {
    val devices by repo.devices.collectAsStateCompat()
    val wifiOk by repo.wifiOk.collectAsStateCompat()
    val unpaired = devices.filter { !it.paired && it.host != null }
    var selected by remember { mutableStateOf<String?>(null) }
    var manual by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val failedCodes = remember { mutableSetOf<String>() }
    val scope = rememberCoroutineScope()

    fun address(): Pair<String, Int>? {
        unpaired.firstOrNull { it.id == selected }?.let { return it.host!! to it.port!! }
        val m = Regex("^\\s*\\[?([0-9A-Za-z.:-]+?)]?:(\\d{1,5})\\s*$").find(manual) ?: return null
        return m.groupValues[1] to m.groupValues[2].toInt()
    }

    Column(Modifier.fillMaxSize().imePadding().padding(20.dp).verticalScroll(rememberScrollState())) {
        Text(stringResource(R.string.pair_title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.pair_instructions), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!wifiOk) Banner(stringResource(R.string.no_wifi_banner), null, null)
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.desktops_nearby), style = MaterialTheme.typography.titleSmall)
        if (unpaired.isEmpty()) Text(stringResource(R.string.none_nearby), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (d in unpaired) Row(Modifier.fillMaxWidth().clickable { selected = d.id; manual = "" }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected == d.id, onClick = { selected = d.id; manual = "" })
            Column {
                Text(d.name)
                Text("${d.host}:${d.port}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(manual, { manual = it; selected = null }, label = { Text(stringResource(R.string.manual_address)) },
            placeholder = { Text("192.168.1.20:40123") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(code, { v -> code = v.filter { it.isDigit() }.take(6); error = null }, label = { Text(stringResource(R.string.code_label)) },
            singleLine = true, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "pairing code" },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done))
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !busy && code.length == 6 && address() != null, onClick = {
                val addr = address() ?: return@Button
                if (code in failedCodes) { error = repo.app.getString(R.string.code_used); return@Button }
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
            }) { Text(stringResource(R.string.pair)) }
            Spacer(Modifier.width(12.dp))
            if (busy) CircularProgressIndicator(Modifier.padding(4.dp))
            TextButton(onClick = onDone) { Text(stringResource(R.string.cancel)) }
        }
    }
}

// ---------------------------------------------------------------- Activity

@Composable
fun ActivityScreen(repo: Repository) {
    val items by repo.transfers.collectAsStateCompat()
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.activity), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        if (items.isEmpty()) Text(stringResource(R.string.activity_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { it.id }) { t -> TransferRow(t, repo, ctx) }
        }
    }
}

@Composable
private fun TransferRow(t: TransferUi, repo: Repository, ctx: android.content.Context) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (t.outgoing) "↑" else "↓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    val dir = if (t.outgoing) stringResource(R.string.to_device, t.peerName) else stringResource(R.string.from_device, t.peerName)
                    Text("$dir · ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(t.time))}",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (t.kind == "files") {
                Spacer(Modifier.height(8.dp))
                val frac = if (t.total > 0) (t.done.toFloat() / t.total).coerceIn(0f, 1f) else 1f
                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                Text("${Repository.human(t.done)} / ${Repository.human(t.total)} · ${stateLabel(t)}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            } else {
                Text(stateLabel(t), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (t.content != null) TextButton(onClick = {
                    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Flick", t.content))
                }) { Text(stringResource(R.string.copy)) }
                if (t.kind == "url" && t.content != null && !t.outgoing) TextButton(onClick = {
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.content)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }) { Text(stringResource(R.string.open_link)) }
                if (t.savedUri != null) TextButton(onClick = {
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, t.savedUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }) { Text(stringResource(R.string.open_file)) }
                if (t.state == "running" || t.state == "waiting") TextButton(onClick = { repo.cancel(t.id) }) { Text(stringResource(R.string.cancel)) }
            }
        }
    }
}

@Composable
private fun stateLabel(t: TransferUi): String = when (t.state) {
    "done" -> t.detail.ifEmpty { stringResource(R.string.done) }
    "failed" -> stringResource(R.string.failed_detail, t.detail)
    "waiting" -> t.detail.ifEmpty { stringResource(R.string.waiting) }
    else -> t.detail.ifEmpty { stringResource(R.string.in_progress) }
}

// ---------------------------------------------------------------- Settings

@Composable
fun SettingsScreen(repo: Repository, nearbyGranted: Boolean, onOpenPermission: () -> Unit) {
    val s by repo.settings.collectAsStateCompat()
    val devices by repo.devices.collectAsStateCompat()
    val paired = devices.filter { it.paired }
    var name by remember(s.deviceName) { mutableStateOf(s.deviceName) }
    var confirmClear by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.settings), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(name, { name = it.take(63) }, label = { Text(stringResource(R.string.device_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            TextButton(enabled = name.isNotBlank() && name != s.deviceName, onClick = { repo.saveSettings(s.copy(deviceName = name.trim())) }) { Text(stringResource(R.string.save)) }
        }
        Text(stringResource(R.string.device_name_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        Text(stringResource(R.string.default_target), style = MaterialTheme.typography.titleSmall)
        if (paired.isEmpty()) Text(stringResource(R.string.no_devices), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (d in paired) Row(Modifier.fillMaxWidth().clickable { repo.saveSettings(s.copy(defaultTarget = d.id)) }, verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = s.defaultTarget == d.id, onClick = { repo.saveSettings(s.copy(defaultTarget = d.id)) })
            Text(d.name)
        }
        Text(stringResource(R.string.default_target_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.reduce_motion), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.reduce_motion_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = s.reduceMotion, onCheckedChange = { repo.saveSettings(s.copy(reduceMotion = it)) })
        }

        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        Text(stringResource(R.string.background_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.background_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        Text(stringResource(R.string.permission_title), style = MaterialTheme.typography.titleSmall)
        Text(if (nearbyGranted) stringResource(R.string.permission_ok) else stringResource(R.string.nearby_denied),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!nearbyGranted) OutlinedButton(onClick = onOpenPermission) { Text(stringResource(R.string.open_settings)) }

        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        Text(stringResource(R.string.paired_devices), style = MaterialTheme.typography.titleSmall)
        for (d in paired) Text("• ${d.name}", style = MaterialTheme.typography.bodyMedium)
        Button(enabled = paired.isNotEmpty(), onClick = { confirmClear = true }, modifier = Modifier.padding(top = 8.dp)) { Text(stringResource(R.string.clear_paired)) }
        Text(stringResource(R.string.clear_paired_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        Text("Flick ${BuildConfig.VERSION_NAME} · ${repo.identity.deviceId.take(8)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.fingerprint_label, repo.identity.fingerprint.take(16)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(24.dp))
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(stringResource(R.string.clear_paired_q)) },
        text = { Text(stringResource(R.string.clear_paired_body)) },
        confirmButton = { TextButton(onClick = { repo.clearPairings(); confirmClear = false }) { Text(stringResource(R.string.clear)) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
