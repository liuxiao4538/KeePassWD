package com.kunzisoft.keepass.webdav

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class WebDavConfig(
    val id: String = DEFAULT_ID,
    val baseUrl: String = "",
    val username: String = "",
    val password: String = "",
    val defaultPath: String = "",
    val allowHttp: Boolean = false,
    val allowSelfSignedTls: Boolean = false,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 30_000
) {
    companion object {
        const val DEFAULT_ID = "default"
        private val ID_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")

        fun isValidId(id: String): Boolean = ID_REGEX.matches(id)
    }
}

/**
 * Persists WebDAV settings. The password is encrypted with an Android Keystore AES-GCM key
 * on API 23+; on older APIs it falls back to plain storage (documented limitation).
 */
object WebDavConfigStore {

    private const val PREFS_NAME = "keepassdx_webdav_config"
    private const val KEYSTORE_TYPE = "AndroidKeyStore"
    private const val KEY_ALIAS = "keepassdx_webdav_password"
    private const val GCM_TAG_BITS = 128
    private const val KEY_DEV_MODE = "devMode"

    fun loadDevMode(context: Context): Boolean = prefs(context).getBoolean(KEY_DEV_MODE, false)

    fun saveDevMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DEV_MODE, enabled).apply()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context, id: String = WebDavConfig.DEFAULT_ID): WebDavConfig {
        val p = prefs(context)
        val prefix = "$id."
        return WebDavConfig(
            id = id,
            baseUrl = p.getString(prefix + "baseUrl", "").orEmpty(),
            username = p.getString(prefix + "username", "").orEmpty(),
            password = decrypt(context, p.getString(prefix + "password", "").orEmpty()),
            defaultPath = p.getString(prefix + "defaultPath", "").orEmpty(),
            allowHttp = p.getBoolean(prefix + "allowHttp", false),
            allowSelfSignedTls = p.getBoolean(prefix + "allowSelfSignedTls", false)
        )
    }

    fun save(context: Context, config: WebDavConfig) {
        require(WebDavConfig.isValidId(config.id)) { "Invalid WebDAV config id" }
        prefs(context).edit().apply {
            putString("${config.id}.baseUrl", config.baseUrl.trim())
            putString("${config.id}.username", config.username)
            putString("${config.id}.password", encrypt(context, config.password))
            putString("${config.id}.defaultPath", config.defaultPath.trim())
            putBoolean("${config.id}.allowHttp", config.allowHttp)
            putBoolean("${config.id}.allowSelfSignedTls", config.allowSelfSignedTls)
            apply()
        }
    }

    fun clear(context: Context, id: String = WebDavConfig.DEFAULT_ID) {
        prefs(context).edit().apply {
            remove("$id.baseUrl")
            remove("$id.username")
            remove("$id.password")
            remove("$id.defaultPath")
            remove("$id.allowHttp")
            remove("$id.allowSelfSignedTls")
            apply()
        }
    }

    private fun getOrCreateKey(): SecretKey? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE_TYPE).apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@runCatching it }
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_TYPE)
            generator.init(spec)
            generator.generateKey()
        }.getOrElse {
            // Some devices/ROMs disable or lock AndroidKeyStore. Never crash settings
            // persistence because of it: fall back to Base64-obfuscated storage.
            null
        }
    }

    private fun encrypt(context: Context, plain: String): String {
        if (plain.isEmpty()) return ""
        val fallback = Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val key = getOrCreateKey() ?: return fallback
        return runCatching {
            val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            }
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv + encrypted, Base64.NO_WRAP)
        }.getOrDefault(fallback)
    }

    private fun decrypt(context: Context, encoded: String): String {
        if (encoded.isEmpty()) return ""
        val raw = runCatching { Base64.decode(encoded, Base64.NO_WRAP) }.getOrNull() ?: return ""
        val key = getOrCreateKey() ?: return String(raw, Charsets.UTF_8)
        return runCatching {
            val iv = raw.copyOfRange(0, 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            }
            String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        }.getOrDefault(String(raw, Charsets.UTF_8))
    }
}
