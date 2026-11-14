package org.flick.android.data

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.flick.android.proto.FlickCrypto
import org.flick.android.proto.Proto
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.security.auth.x500.X500Principal

data class PairedDesktop(
    val id: String,
    val name: String,
    val platform: String,
    val fingerprint: String,
    val xpub: String,
    val pairKey: String,
    val pairedAt: Long,
    val lastHost: String? = null,
    val lastPort: Int? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("platform", platform)
        .put("fingerprint", fingerprint).put("xpub", xpub).put("pair_key", pairKey).put("paired_at", pairedAt)
        .put("last_host", lastHost ?: JSONObject.NULL).put("last_port", lastPort ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) = PairedDesktop(
            o.getString("id"), o.getString("name"), o.getString("platform"), o.getString("fingerprint"),
            o.getString("xpub"), o.getString("pair_key"), o.getLong("paired_at"),
            o.optString("last_host").takeIf { it.isNotEmpty() && it != "null" },
            if (o.isNull("last_port")) null else o.optInt("last_port"),
        )
    }
}

data class Settings(
    val deviceName: String,
    val defaultTarget: String? = null,
    val lastUsed: String? = null,
    val reduceMotion: Boolean = false,
    val gyroFlick: Boolean = true,
)

/**
 * Secrets and settings sealed with an AES-256-GCM key held in the Android Keystore
 * (security.md). The device's identity certificate is an EC P-256 key pair generated inside the
 * Keystore; its fingerprint is what this phone sends in `hello`.
 */
class SecureStore(context: Context, private val fileName: String = "flick_store_v1.bin", private val alias: String = "flick_store_v1") {
    private val file = File(context.noBackupFilesDir, fileName)
    private val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val certAlias = alias.replace("store", "identity")
    private var data: JSONObject = load()

    private fun key(): SecretKey {
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun load(): JSONObject {
        if (!file.exists()) return JSONObject()
        return try {
            val blob = file.readBytes()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, 12))
            c.updateAAD("flick-store-v1".toByteArray())
            JSONObject(String(c.doFinal(blob, 12, blob.size - 12)))
        } catch (e: Exception) {
            // Unreadable (for example the Keystore key was removed): start fresh.
            JSONObject()
        }
    }

    @Synchronized
    private fun save() {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        c.updateAAD("flick-store-v1".toByteArray())
        val sealed = c.iv + c.doFinal(data.toString().toByteArray())
        val tmp = File(file.parentFile, "$fileName.tmp")
        tmp.writeBytes(sealed)
        tmp.renameTo(file)
    }

    // ------------------------------------------------------------ identity
    @get:Synchronized
    val deviceId: String
        get() = data.optString("device_id").ifEmpty {
            UUID.randomUUID().toString().also { data.put("device_id", it); save() }
        }

    @get:Synchronized
    val xPrivate: ByteArray
        get() = data.optString("x25519").takeIf { it.isNotEmpty() }?.let { Proto.b64d(it, 32) }
            ?: FlickCrypto.x25519Generate().also { data.put("x25519", Proto.b64e(it)); save() }

    val xPublic: ByteArray get() = FlickCrypto.x25519Public(xPrivate)

    /** SHA-256 of the DER of the Keystore-generated identity certificate. */
    val fingerprint: String by lazy {
        if (!ks.containsAlias(certAlias)) {
            val g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            g.initialize(
                KeyGenParameterSpec.Builder(certAlias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setCertificateSubject(X500Principal("CN=flick-${deviceId.take(8)}"))
                    .build()
            )
            g.generateKeyPair()
        }
        FlickCrypto.hex(FlickCrypto.sha256(ks.getCertificate(certAlias).encoded))
    }

    // ------------------------------------------------------------ settings
    @Synchronized
    fun settings(): Settings {
        val s = data.optJSONObject("settings") ?: JSONObject()
        return Settings(
            deviceName = s.optString("device_name").ifEmpty { defaultName() },
            defaultTarget = s.optString("default_target").ifEmpty { null },
            lastUsed = s.optString("last_used").ifEmpty { null },
            reduceMotion = s.optBoolean("reduce_motion", false),
            gyroFlick = s.optBoolean("gyro_flick", true),
        )
    }

    @Synchronized
    fun saveSettings(s: Settings) {
        data.put("settings", JSONObject().put("device_name", s.deviceName.take(63))
            .put("default_target", s.defaultTarget ?: "").put("last_used", s.lastUsed ?: "")
            .put("reduce_motion", s.reduceMotion).put("gyro_flick", s.gyroFlick))
        save()
    }

    private fun defaultName(): String {
        val m = Build.MODEL ?: "Android"
        return (if (m.startsWith("SM-")) "Galaxy $m" else m).take(63)
    }

    // ------------------------------------------------------------ pairings
    @Synchronized
    fun pairings(): List<PairedDesktop> {
        val a = data.optJSONArray("pairings") ?: return emptyList()
        return (0 until a.length()).map { PairedDesktop.fromJson(a.getJSONObject(it)) }
    }

    @Synchronized
    fun putPairing(p: PairedDesktop) {
        val list = pairings().filter { it.id != p.id } + p
        data.put("pairings", JSONArray(list.map { it.toJson() }))
        save()
    }

    @Synchronized
    fun removePairing(id: String) {
        data.put("pairings", JSONArray(pairings().filter { it.id != id }.map { it.toJson() }))
        save()
    }

    @Synchronized
    fun clearPairings() {
        data.put("pairings", JSONArray())
        val s = settings()
        saveSettings(s.copy(defaultTarget = null, lastUsed = null))
    }

    /** Remove everything this store created (used by instrumented tests with their own alias). */
    fun destroy() {
        file.delete()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        if (ks.containsAlias(certAlias)) ks.deleteEntry(certAlias)
    }
}
