package com.dongpiandi.douyintv.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SessionStore(context: Context) {
    private val preferences =
        context.getSharedPreferences("douyin_tv_secure_session", Context.MODE_PRIVATE)

    fun cookieHeader(): String? {
        val encoded = preferences.getString(KEY_COOKIE, null) ?: return null
        return runCatching {
            decrypt(encoded)
        }.getOrNull()?.takeIf { SessionCookie.hasSession(it) }
    }

    @Synchronized
    fun saveCookieHeader(cookieHeader: String): Boolean {
        if (!SessionCookie.hasSession(cookieHeader)) return false
        return runCatching {
            val sameSession = cookieHeader()?.let(SessionCookie::loginSessionFingerprint) ==
                SessionCookie.loginSessionFingerprint(cookieHeader)
            preferences.edit().putString(KEY_COOKIE, encrypt(cookieHeader)).apply {
                if (!sameSession) remove(KEY_DEVICE_TICKET)
            }.apply()
            true
        }.getOrDefault(false)
    }

    @Synchronized
    internal fun saveLoginSession(
        cookieHeader: String,
        serverTicket: String?,
        privateKey: ByteArray,
        publicKey: String,
    ): Boolean {
        if (!SessionCookie.hasSession(cookieHeader)) return false
        return runCatching {
            val encryptedCookies = encrypt(cookieHeader)
            val encryptedTicket = serverTicket?.let {
                val ticket = JSONObject()
                    .put("server_data", it)
                    .put("private_key", Base64.encodeToString(privateKey, Base64.NO_WRAP))
                    .put("public_key", publicKey)
                    .put("session", SessionCookie.loginSessionFingerprint(cookieHeader))
                encrypt(ticket.toString())
            }
            val editor = preferences.edit().putString(KEY_COOKIE, encryptedCookies).apply {
                if (encryptedTicket == null) remove(KEY_DEVICE_TICKET)
                else putString(KEY_DEVICE_TICKET, encryptedTicket)
            }
            editor.commit()
        }.getOrDefault(false)
    }

    @Synchronized
    internal fun registeredDeviceTicket(cookieHeader: String): RegisteredDeviceTicket? {
        if (this.cookieHeader() != cookieHeader) return null
        val encryptedTicket = preferences.getString(KEY_DEVICE_TICKET, null) ?: return null
        return runCatching {
            val record = JSONObject(decrypt(encryptedTicket) ?: return null)
            if (record.optString("session") != SessionCookie.loginSessionFingerprint(cookieHeader)) return null
            RegisteredDeviceTicket(
                serverData = JSONObject(record.getString("server_data")),
                privateKey = Base64.decode(record.getString("private_key"), Base64.DEFAULT),
                publicKey = record.optString("public_key").takeIf(String::isNotBlank),
            )
        }.getOrNull()
    }

    @Synchronized
    fun mergeCookieHeader(freshCookieHeader: String?): Boolean {
        if (freshCookieHeader.isNullOrBlank()) return false
        val stored = cookieHeader().orEmpty()
        val merged = SessionCookie.merge(stored, freshCookieHeader) ?: return false
        if (merged == stored) return false
        return saveCookieHeader(merged)
    }

    @Synchronized
    fun mergeRuntimeCookieHeader(freshCookieHeader: String?, expectedSession: String? = null): Boolean {
        if (freshCookieHeader.isNullOrBlank()) return false
        val stored = cookieHeader().orEmpty()
        val merged = SessionCookie.mergeRuntime(stored, freshCookieHeader, expectedSession) ?: return false
        if (merged == stored) return false
        return saveCookieHeader(merged)
    }

    fun hasSession(): Boolean = cookieHeader() != null

    @Synchronized
    fun clear() {
        preferences.edit().clear().apply()
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        }
    }

    fun hasSessionCookie(cookieHeader: String): Boolean =
        SessionCookie.hasSession(cookieHeader)

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String? {
        val combined = Base64.decode(value, Base64.NO_WRAP)
        if (combined.size <= IV_SIZE) return null
        val iv = combined.copyOfRange(0, IV_SIZE)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(combined, IV_SIZE, combined.size - IV_SIZE), Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "douyin_tv_session"
        const val KEY_COOKIE = "cookie_ciphertext"
        const val KEY_DEVICE_TICKET = "device_ticket_ciphertext"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}

internal class RegisteredDeviceTicket(
    val serverData: JSONObject,
    val privateKey: ByteArray,
    val publicKey: String?,
)
