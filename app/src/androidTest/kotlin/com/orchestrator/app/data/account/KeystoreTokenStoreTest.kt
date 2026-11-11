package com.orchestrator.app.data.account

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Needs a device, because the Android Keystore doesn't exist on a computer. */
class KeystoreTokenStoreTest {
  private val context = ApplicationProvider.getApplicationContext<Context>()

  @After fun tearDown() = KeystoreTokenStore(context).clear()

  @Test
  fun tokensSurviveAnAppRestart() {
    KeystoreTokenStore(context).save(SessionTokens("access", "refresh"))

    val reopened = KeystoreTokenStore(context).load()

    assertEquals("access", reopened?.access)
    assertEquals("refresh", reopened?.refresh)
  }

  @Test
  fun tokensAreNotReadableOnDisk() {
    KeystoreTokenStore(context).save(SessionTokens("visible-access", "visible-refresh"))

    val onDisk = context.getSharedPreferences("session_tokens", Context.MODE_PRIVATE).all.toString()

    assertFalse(onDisk.contains("visible"))
  }

  @Test
  fun clearingForgetsTheTokens() {
    val store = KeystoreTokenStore(context)
    store.save(SessionTokens("access", "refresh"))

    store.clear()

    assertNull(store.load())
    assertNull(KeystoreTokenStore(context).load())
  }

  @Test
  fun damagedDataMeansSigningInAgainRatherThanACrash() {
    context.getSharedPreferences("session_tokens", Context.MODE_PRIVATE).edit().putString("tokens", "not-valid").commit()

    assertNull(KeystoreTokenStore(context).load())
  }
}
