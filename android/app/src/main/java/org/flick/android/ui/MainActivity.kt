package org.flick.android.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.launch
import org.flick.android.BuildConfig
import org.flick.android.FlickApp
import org.flick.android.R
import org.flick.android.net.ShareItem
import org.flick.android.net.Source
import org.flick.android.proto.Proto
import java.io.File

/** Items waiting in the hand to be flicked. */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    val items = mutableStateListOf<ShareItem>()
    fun add(item: ShareItem) { items.add(0, item) }
    fun remove(item: ShareItem) { items.removeAll { it.key == item.key } }
    fun restore(item: ShareItem) { if (items.none { it.key == item.key }) items.add(0, item) }
    /** Put the top item at the back so the next one is in hand. */
    fun cycle() { if (items.size > 1) items.add(items.removeAt(0)) }
}

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private var tabRequest by mutableStateOf<String?>(null)
    private var nearbyGranted by mutableStateOf(true)

    private val nearbyPermissions: Array<String>
        get() = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
            if (Build.VERSION.SDK_INT >= 37) add("android.permission.ACCESS_LOCAL_NETWORK")
        }.toTypedArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as FlickApp
        if (savedInstanceState == null) handleIntent(intent)
        nearbyGranted = checkNearby()
        setContent {
            FlickTheme {
                val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
                    nearbyGranted = checkNearby()
                    Log.i("Flick", "permissions: nearby=${nearbyGranted} notifications=${res[Manifest.permission.POST_NOTIFICATIONS]}")
                    if (nearbyGranted) app.repo.restartDiscovery()
                }
                LaunchedEffect(Unit) {
                    val wanted = nearbyPermissions.toMutableList()
                    if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
                    val missing = wanted.filter { ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED }
                    if (missing.isNotEmpty()) ask.launch(missing.toTypedArray())
                }
                Root(app, vm, nearbyGranted, tabRequest, onTabConsumed = { tabRequest = null }, openPermissionSettings = ::openAppSettings)
            }
        }
    }

    // Debug builds only: lets adb replay gyroscope samples through the wrist-flick detector,
    // because a test cannot physically flick the phone.
    private val gyroDebug = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) {
            val v = i.getFloatArrayExtra("samples") ?: return
            val step = i.getIntExtra("interval_ms", 20).toLong()
            val t0 = android.os.SystemClock.uptimeMillis()
            var k = 0
            while (k + 2 < v.size) {
                GyroDebug.samples.tryEmit(floatArrayOf((t0 + (k / 3) * step).toFloat(), v[k], v[k + 1], v[k + 2]))
                k += 3
            }
            Log.i("Flick", "debug: replayed ${v.size / 3} gyro samples")
        }
    }

    override fun onStart() {
        super.onStart()
        if (BuildConfig.DEBUG) ContextCompat.registerReceiver(this, gyroDebug,
            android.content.IntentFilter("org.flick.android.DEBUG_GYRO"), ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onStop() {
        if (BuildConfig.DEBUG) runCatching { unregisterReceiver(gyroDebug) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val was = nearbyGranted
        nearbyGranted = checkNearby()
        if (!was && nearbyGranted) (application as FlickApp).repo.restartDiscovery()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun checkNearby() = nearbyPermissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val repo = (application as FlickApp).repo
        intent.getStringExtra("tab")?.let { tabRequest = it }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    uri != null -> runCatching { vm.add(ShareItem.Files(listOf(repo.sourceFor(uri)))) }
                    text != null -> vm.add(textItem(text))
                }
                tabRequest = "devices"
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                if (uris.isNotEmpty()) runCatching { vm.add(ShareItem.Files(uris.map(repo::sourceFor))) }
                tabRequest = "devices"
            }
        }
        // Debug builds only: create a test file inside Flick's own cache (used by the adb tests).
        if (BuildConfig.DEBUG && intent.hasExtra("debug_generate_mb")) {
            val mb = intent.getIntExtra("debug_generate_mb", 5).coerceIn(1, 1024)
            val f = File(cacheDir, "flick-test-${mb}mb.bin")
            if (!f.exists() || f.length() != mb * 1048576L) {
                val rnd = java.security.SecureRandom()
                val buf = ByteArray(1 shl 20)
                f.outputStream().use { out -> repeat(mb) { rnd.nextBytes(buf); out.write(buf) } }
            }
            vm.add(ShareItem.Files(listOf(Source(null, f, f.name, f.length(), "application/octet-stream"))))
            Log.i("Flick", "debug: staged generated test file of $mb MiB")
            tabRequest = "devices"
        }
        // Debug builds only: a generated test photo (no personal photos are used in tests).
        if (BuildConfig.DEBUG && intent.getBooleanExtra("debug_generate_photo", false)) {
            val f = File(cacheDir, "flick-test-photo.png")
            val bmp = android.graphics.Bitmap.createBitmap(1200, 900, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            p.shader = android.graphics.LinearGradient(0f, 0f, 1200f, 900f, 0xFFFF5A36.toInt(), 0xFF7C5CFF.toInt(), android.graphics.Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, 1200f, 900f, p)
            p.shader = null; p.color = 0xFFFFC24B.toInt(); c.drawCircle(860f, 300f, 120f, p)
            p.color = 0xFFFFFFFF.toInt(); p.textSize = 96f; c.drawText("Flick test photo", 80f, 780f, p)
            f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            vm.add(ShareItem.Files(listOf(Source(null, f, f.name, f.length(), "image/png"))))
            Log.i("Flick", "debug: staged generated test photo")
            tabRequest = "devices"
        }
    }
}

fun textItem(text: String): ShareItem {
    val t = text.trim()
    return if (Proto.validUrl(t) && !t.contains(' ')) ShareItem.Link(t) else ShareItem.Text(text)
}

private enum class Tab(val route: String, val label: Int) {
    Devices("devices", R.string.tab_devices),
    Activity("activity", R.string.tab_activity),
    Settings("settings", R.string.tab_settings),
}

@Composable
private fun Root(app: FlickApp, vm: MainViewModel, nearbyGranted: Boolean, tabRequest: String?, onTabConsumed: () -> Unit, openPermissionSettings: () -> Unit) {
    val c = Flick.colors
    var tab by remember { mutableStateOf(Tab.Devices) }
    var pairing by remember { mutableStateOf(false) }
    var writing by remember { mutableStateOf(false) }
    val snack = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val settings by app.repo.settings.collectAsStateCompat()
    val systemReduce = remember {
        Settings.Global.getFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    val show: (String) -> Unit = { msg -> scope.launch { snack.currentSnackbarData?.dismiss(); snack.showSnackbar(msg) } }

    LaunchedEffect(tabRequest) {
        tabRequest?.let { r -> Tab.entries.firstOrNull { it.route == r }?.let { tab = it; pairing = false }; onTabConsumed() }
    }
    LaunchedEffect(Unit) {
        app.repo.events.collect { e ->
            if (e is org.flick.android.net.UiEvent.Paired) show(app.getString(R.string.paired_with, e.name))
        }
    }
    BackHandler(enabled = pairing) { pairing = false }

    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
        if (uris.isNotEmpty()) runCatching { vm.add(ShareItem.Files(uris.map(app.repo::sourceFor))) }
    }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) runCatching { vm.add(ShareItem.Files(uris.map(app.repo::sourceFor))) }
    }

    Scaffold(
        containerColor = c.paper,
        snackbarHost = {
            SnackbarHost(snack) { data ->
                Snackbar(data, containerColor = c.ink, contentColor = c.paper, shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.padding(horizontal = 16.dp))
            }
        },
        bottomBar = {
            if (!pairing) TabBar(
                listOf(
                    TabSpec(Tab.Devices.route, stringResource(Tab.Devices.label)),
                    TabSpec(Tab.Activity.route, stringResource(Tab.Activity.label)),
                    TabSpec(Tab.Settings.route, stringResource(Tab.Settings.label)),
                ),
                selectedKey = tab.route,
                onSelect = { r -> Tab.entries.firstOrNull { it.route == r }?.let { tab = it } },
            )
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            // Tabs swap with a short crossfade: frequent, so fast and without movement.
            Crossfade(tab, animationSpec = tween(140), label = "tabs") { t ->
                when (t) {
                    Tab.Devices -> DevicesScreen(
                        app.repo, vm, app.gesture, reduceMotion = settings.reduceMotion || systemReduce, nearbyGranted = nearbyGranted,
                        gyroCfg = app.gyro, gyroEnabled = settings.gyroFlick,
                        onPair = { pairing = true },
                        onPickPhoto = { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                        onPickFile = { file.launch(arrayOf("*/*")) },
                        onWriteText = { writing = true },
                        onOpenPermission = openPermissionSettings,
                        showMessage = show,
                    )
                    Tab.Activity -> ActivityScreen(app.repo)
                    Tab.Settings -> SettingsScreen(app.repo, nearbyGranted, openPermissionSettings)
                }
            }
            // Pairing comes in from the right and leaves the same way.
            AnimatedVisibility(
                pairing,
                enter = slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { it / 3 } + fadeIn(tween(180)),
                exit = slideOutHorizontally(tween(200)) { it / 3 } + fadeOut(tween(140)),
            ) {
                PairScreen(app.repo, onDone = { pairing = false }, showMessage = show)
            }
        }
    }

    if (writing) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { writing = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(12.dp),
            title = { Text(stringResource(R.string.text_title), style = FlickType.heading, color = c.ink) },
            text = {
                OutlinedTextField(
                    text, { text = it }, minLines = 3, placeholder = { Text(stringResource(R.string.text_placeholder), color = c.faint) },
                    shape = RoundedCornerShape(8.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.ink, unfocusedBorderColor = c.rule, cursorColor = c.accent),
                )
            },
            confirmButton = {
                TextAction(stringResource(R.string.add_to_hand), color = if (text.isNotBlank()) c.accent else c.faint) {
                    if (text.isNotBlank()) { vm.add(textItem(text)); writing = false }
                }
            },
            dismissButton = { TextAction(stringResource(R.string.cancel), color = c.graphite) { writing = false } },
        )
    }
}
