package org.flick.android

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.flick.android.data.PairedDesktop
import org.flick.android.data.SecureStore
import org.flick.android.gesture.GestureConfig
import org.flick.android.net.Connection
import org.flick.android.net.LocalIdentity
import org.flick.android.proto.FlickCrypto
import org.flick.android.proto.Frame
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses its own Keystore alias and file, so the app's real pairings are never touched. */
@RunWith(AndroidJUnit4::class)
class InstrumentedTests {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = SecureStore(ctx, "flick_store_test.bin", "flick_store_test")

    @After fun cleanup() = store.destroy()

    @Test fun keystoreSealedStoreRoundTrip() {
        val id = store.deviceId
        val x = store.xPrivate
        val rec = PairedDesktop("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", "Test", "linux", "ab".repeat(32), "x", "y", 1L, "10.0.0.2", 4242)
        store.putPairing(rec)
        val again = SecureStore(ctx, "flick_store_test.bin", "flick_store_test")
        assertEquals(id, again.deviceId)
        assertTrue(x.contentEquals(again.xPrivate))
        assertEquals(rec, again.pairings().single())
        assertEquals(64, again.fingerprint.length)
        // The file on disk is sealed: no plaintext device id in it.
        val raw = java.io.File(ctx.noBackupFilesDir, "flick_store_test.bin").readBytes()
        assertTrue(!String(raw, Charsets.ISO_8859_1).contains(id))
        again.clearPairings()
        assertTrue(SecureStore(ctx, "flick_store_test.bin", "flick_store_test").pairings().isEmpty())
    }

    @Test fun gestureSpecShippedInAssets() {
        val cfg = GestureConfig.fromJson(ctx.assets.open("gesture.json").bufferedReader().readText())
        assertEquals(GestureConfig(), cfg)
    }

    /**
     * Pairs with a real flickd on the LAN, then reconnects with the stored key and sends a text.
     * Arguments (from scripts/verify_all.sh): flickHost, flickPort, flickCode.
     */
    @Test fun pairWithDesktop() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val host = args.getString("flickHost")
        val port = args.getString("flickPort")?.toIntOrNull()
        val code = args.getString("flickCode")
        assumeTrue("no desktop pairing code supplied", host != null && port != null && code != null)
        val me = object : LocalIdentity {
            override val deviceId = store.deviceId
            override val name = "Flick instrumented test"
            override val fingerprint = store.fingerprint
            override val xPrivate = store.xPrivate
            override val xPublic = FlickCrypto.x25519Public(store.xPrivate)
        }
        Log.i("Flick", "instrumented test device ${me.deviceId}")
        val c1 = Connection(me, host!!, port!!, null)
        c1.open()
        val rec = withTimeout(30_000) { c1.handshake(null, FlickCrypto.parseCode(code!!)) }
        c1.close()
        assertNotNull(rec.pairKey)
        assertEquals(64, rec.fingerprint.length)
        store.putPairing(rec)

        // Reconnect: pinned certificate + HMAC proof, then a text that the desktop acknowledges.
        val c2 = Connection(me, host, port, rec.fingerprint)
        c2.open()
        withTimeout(10_000) { c2.handshake(rec, null) }
        val ref = c2.send("text", JSONObject().put("text", "instrumented pairing test"))
        val ack = withTimeout(10_000) {
            var f: Any?
            do { f = c2.receive() } while (!(f is Frame && f.type == "done"))
            f as Frame
        }
        assertEquals(ref, ack.payload.getString("ref"))
        assertEquals("delivered", ack.payload.getString("status"))
        c2.close()
    }
}
