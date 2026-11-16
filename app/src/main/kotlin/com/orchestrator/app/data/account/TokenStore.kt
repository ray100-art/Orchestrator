package com.orchestrator.app.data.account

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable

@Serializable class SessionTokens(val access: String, val refresh: String)

interface TokenStore {
  fun load(): SessionTokens?

  /** Must be on disk before returning: a rotated refresh token can't be recovered if it's lost. */
  @Throws(IOException::class) fun save(tokens: SessionTokens)

  fun clear()
}

private const val KEY_ALIAS = "orchestrator_session_tokens"
private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV_BYTES = 12
private const val TAG_BITS = 128
private const val PREFS_NAME = "session_tokens" // Excluded from backup in res/xml.
private const val PREF_TOKENS = "tokens"

/** Holds tokens encrypted by a key that stays in the Android Keystore and can't be exported. */
class KeystoreTokenStore(context: Context) : TokenStore {
  private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private var cached: SessionTokens? = null

  @Synchronized
  override fun load(): SessionTokens? {
    cached?.let {
      return it
    }
    val stored = prefs.getString(PREF_TOKENS, null) ?: return null
    return try {
      decrypt(stored).also { cached = it }
    } catch (_: GeneralSecurityException) {
      forgetUnreadable()
    } catch (_: IllegalArgumentException) { // Includes bad JSON and bad Base64.
      forgetUnreadable()
    }
  }

  @Synchronized
  override fun save(tokens: SessionTokens) {
    val encrypted =
      try {
        encrypt(tokens)
      } catch (error: GeneralSecurityException) {
        throw IOException("Couldn't protect the session", error)
      }
    if (!prefs.edit().putString(PREF_TOKENS, encrypted).commit()) throw IOException("Couldn't save the session")
    cached = tokens
  }

  @Synchronized
  override fun clear() {
    cached = null
    prefs.edit().remove(PREF_TOKENS).commit()
  }

  /** The Keystore key can be lost, for example after a restore. That just means signing in again. */
  private fun forgetUnreadable(): SessionTokens? {
    clear()
    return null
  }

  private fun encrypt(tokens: SessionTokens): String {
    val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
    val json = ApiJson.encodeToString(SessionTokens.serializer(), tokens)
    return Base64.encodeToString(cipher.iv + cipher.doFinal(json.toByteArray()), Base64.NO_WRAP)
  }

  private fun decrypt(stored: String): SessionTokens {
    val bytes = Base64.decode(stored, Base64.NO_WRAP)
    val cipher =
      Cipher.getInstance(TRANSFORMATION).apply {
        init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
      }
    val plain = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
    return ApiJson.decodeFromString(SessionTokens.serializer(), String(plain))
  }

  private fun secretKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let {
      return it
    }
    val spec =
      KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
      .apply { init(spec) }
      .generateKey()
  }
}
