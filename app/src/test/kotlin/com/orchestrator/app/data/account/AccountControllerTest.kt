package com.orchestrator.app.data.account

import android.content.Context
import com.orchestrator.app.data.mock.KeyStatus
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.data.mock.ProviderKey
import com.orchestrator.app.data.mock.SaveKeyResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private val SAVED_KEY = ProviderKey(Provider.CLAUDE, "WXYZ", KeyStatus.VALID, "Checked")
private val SESSION_ENDED = ApiResult.Failed(FailReason.SESSION_ENDED, "Signed out")

private class FakeGateway : AccountGateway {
  var keys: ApiResult<List<ProviderKey>> = ApiResult.Ok(listOf(SAVED_KEY))
  var saveResult: ApiResult<ProviderKey> = ApiResult.Ok(SAVED_KEY)
  var deleteResult: ApiResult<Unit> = ApiResult.Ok(Unit)
  var deleteAccountCalls = 0
  var logOutCalls = 0

  override suspend fun signIn(idToken: String): ApiResult<Unit> = ApiResult.Ok(Unit)

  override suspend fun logOut() {
    logOutCalls++
  }

  override suspend fun me(): ApiResult<AccountUser> = ApiResult.Ok(AccountUser("A", "a@example.com"))

  override suspend fun deleteAccount(idToken: String): ApiResult<Unit> {
    deleteAccountCalls++
    return deleteResult
  }

  override suspend fun listKeys() = keys

  override suspend fun saveKey(provider: Provider, key: String) = saveResult

  override suspend fun testKey(provider: Provider) = saveResult

  override suspend fun deleteKey(provider: Provider) = deleteResult
}

private class FakeGoogle(val result: GoogleAuthResult = GoogleAuthResult.Token("token")) : GoogleAuth {
  override val available = true

  override suspend fun idToken(context: Context) = result
}

class AccountControllerTest {
  private val gateway = FakeGateway()
  private val preview = FakeGateway()
  private val google = FakeGoogle()
  private val published = mutableListOf<List<ProviderKey>>()

  private fun TestScope.controller(signedIn: Boolean = true) =
    AccountController(gateway, preview, google, this, signedIn) { published += it }

  @Test
  fun aSavedSessionLoadsTheAccountOnStart() = runTest {
    val controller = controller()
    advanceUntilIdle()

    val state = controller.state.value
    assertTrue(state.signedIn)
    assertEquals("a@example.com", state.user?.email)
    assertEquals(listOf(SAVED_KEY), state.keys)
    assertEquals(listOf(emptyList(), listOf(SAVED_KEY)), published)
  }

  @Test
  fun beingOfflineOnStartKeepsTheSessionAndExplains() = runTest {
    gateway.keys = ApiResult.Failed(FailReason.OFFLINE, "Couldn't reach the server")
    val controller = controller()
    advanceUntilIdle()

    assertTrue(controller.state.value.signedIn)
    assertEquals("Couldn't reach the server", controller.state.value.loadError)
    assertFalse(controller.state.value.loading)
  }

  @Test
  fun aSessionEndedOnTheServerReturnsToSignInWithAReason() = runTest {
    gateway.keys = SESSION_ENDED
    val controller = controller()
    advanceUntilIdle()

    assertFalse(controller.state.value.signedIn)
    assertEquals("Signed out", controller.state.value.signInNotice)
  }

  @Test
  fun aRejectedKeyIsReportedAndNotAdded() = runTest {
    gateway.saveResult = ApiResult.Failed(FailReason.REJECTED, "Rejected")
    gateway.keys = ApiResult.Ok(emptyList())
    val controller = controller()
    advanceUntilIdle()

    assertEquals(SaveKeyResult.Rejected("Rejected"), controller.saveKey(Provider.CLAUDE, "key"))
    assertTrue(controller.state.value.keys.isEmpty())
  }

  @Test
  fun aNetworkFailureWhileSavingIsNotCalledARejection() = runTest {
    gateway.saveResult = ApiResult.Failed(FailReason.OFFLINE, "Offline")
    val controller = controller()

    assertEquals(SaveKeyResult.Failed("Offline"), controller.saveKey(Provider.CLAUDE, "key"))
  }

  @Test
  fun aSavedKeyReplacesTheOldOne() = runTest {
    val controller = controller()
    advanceUntilIdle()
    val replacement = SAVED_KEY.copy(lastFour = "AAAA", status = KeyStatus.UNCHECKED)
    gateway.saveResult = ApiResult.Ok(replacement)

    assertEquals(SaveKeyResult.Saved(KeyStatus.UNCHECKED), controller.saveKey(Provider.CLAUDE, "key"))
    assertEquals(listOf(replacement), controller.state.value.keys)
  }

  @Test
  fun aFailedKeyDeletionKeepsTheKeyAndExplains() = runTest {
    val controller = controller()
    advanceUntilIdle()
    gateway.deleteResult = ApiResult.Failed(FailReason.OFFLINE, "Offline")

    assertEquals("Offline", controller.deleteKey(Provider.CLAUDE))
    assertEquals(listOf(SAVED_KEY), controller.state.value.keys)
  }

  @Test
  fun signingOutEndsTheSessionQuietly() = runTest {
    val controller = controller()
    advanceUntilIdle()

    controller.signOut()

    assertEquals(1, gateway.logOutCalls)
    assertEquals(AccountState(), controller.state.value)
  }

  @Test
  fun previewDataNeverReachesTheRealGateway() = runTest {
    val controller = controller(signedIn = false)

    controller.startPreview()
    advanceUntilIdle()
    controller.signOut()

    assertEquals(0, gateway.logOutCalls)
    assertEquals(1, preview.logOutCalls)
    assertTrue(published.isEmpty())
  }
}
