package com.orchestrator.app.data.mock

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val CHAT = "chat-launch"
private const val WAITING_RUN = "run-email"

@OptIn(ExperimentalCoroutinesApi::class)
class MockStoreTest {
  private fun runStoreTest(block: suspend TestScope.(MockStore) -> Unit) = runTest {
    val scope = CoroutineScope(coroutineContext + Job())
    block(MockStore(scope))
    scope.cancel()
  }

  @Test
  fun sendingAddsPromptThenStreamsAReplyAndCountsItsCost() = runStoreTest { store ->
    val spentBefore = store.state.value.totalSpentCents

    store.send(CHAT, "  What about prices?  ")

    val during = store.state.value.chat(CHAT)!!.messages
    assertEquals("What about prices?", during[during.lastIndex - 1].text)
    assertTrue(during.last().streaming)

    advanceUntilIdle()

    val reply = store.state.value.chat(CHAT)!!.messages.last()
    assertFalse(reply.streaming)
    assertTrue(reply.text.startsWith("This is a sample answer"))
    assertEquals(spentBefore + reply.costCents, store.state.value.totalSpentCents)
  }

  @Test
  fun aBlankMessageIsIgnored() = runStoreTest { store ->
    val before = store.state.value.chat(CHAT)!!.messages.size
    store.send(CHAT, "   ")
    assertEquals(before, store.state.value.chat(CHAT)!!.messages.size)
  }

  @Test
  fun stoppingKeepsThePartialReplyAndMarksIt() = runStoreTest { store ->
    store.send(CHAT, "Hello")
    advanceTimeBy(200)
    runCurrent()

    store.stop(CHAT)
    val partial = store.state.value.chat(CHAT)!!.messages.last()
    advanceUntilIdle()

    val finished = store.state.value.chat(CHAT)!!.messages.last()
    assertTrue(finished.stopped)
    assertFalse(finished.streaming)
    assertTrue(finished.text.isNotEmpty())
    assertEquals("Stopping must end the reply", partial.text, finished.text)
  }

  @Test
  fun regenerateReplacesTheLastReplyInsteadOfAddingOne() = runStoreTest { store ->
    val before = store.state.value.chat(CHAT)!!.messages
    store.regenerate(CHAT)
    advanceUntilIdle()

    val after = store.state.value.chat(CHAT)!!.messages
    assertEquals(before.size, after.size)
    assertTrue(after.last().text.startsWith("This is a sample answer"))
  }

  @Test
  fun editingRemovesEverythingAfterTheEditedMessage() = runStoreTest { store ->
    store.editAndResend(CHAT, "m1", "A different question")
    advanceUntilIdle()

    val messages = store.state.value.chat(CHAT)!!.messages
    assertEquals(2, messages.size)
    assertEquals("A different question", messages.first().text)
  }

  @Test
  fun offlineMessagesFailThenSendOnRetry() = runStoreTest { store ->
    store.setOffline(true)
    store.send(CHAT, "Are you there?")
    val failed = store.state.value.chat(CHAT)!!.messages.last()
    assertTrue(failed.failed)

    store.retry(CHAT, failed.id)
    assertTrue("Retrying while offline must do nothing", store.state.value.chat(CHAT)!!.messages.last().failed)

    store.setOffline(false)
    store.retry(CHAT, failed.id)
    advanceUntilIdle()
    val messages = store.state.value.chat(CHAT)!!.messages
    assertFalse(messages.first { it.id == failed.id }.failed)
    assertEquals(MessageRole.ASSISTANT, messages.last().role)
  }

  @Test
  fun handingOffChangesProviderAndMarksTheChat() = runStoreTest { store ->
    store.handOff(CHAT, Provider.GEMINI)
    val chat = store.state.value.chat(CHAT)!!
    assertEquals(Provider.GEMINI, chat.provider)
    assertEquals(MessageRole.HANDOFF, chat.messages.last().role)
  }

  @Test
  fun approvingFinishesTheRun() = runStoreTest { store ->
    assertEquals(1, store.state.value.pendingApprovals.size)

    store.approve(WAITING_RUN)
    assertTrue(store.state.value.pendingApprovals.isEmpty())
    advanceUntilIdle()

    val run = store.state.value.run(WAITING_RUN)!!
    assertEquals(RunStatus.DONE, run.status)
    assertTrue(run.steps.all { it.status == StepStatus.DONE })
  }

  @Test
  fun rejectingStopsTheRunAndLaterStepsNeverHappen() = runStoreTest { store ->
    store.reject(WAITING_RUN)
    advanceUntilIdle()

    val run = store.state.value.run(WAITING_RUN)!!
    assertEquals(RunStatus.STOPPED, run.status)
    assertEquals(StepStatus.PENDING, run.steps.last().status)
  }

  @Test
  fun aNewRunPausesAtItsApprovalStep() = runStoreTest { store ->
    val runId = store.startRun("agent-research", "Find sources")!!
    advanceUntilIdle()

    val run = store.state.value.run(runId)!!
    assertEquals(RunStatus.WAITING, run.status)
    assertEquals(StepStatus.WAITING_FOR_APPROVAL, run.steps.last().status)
    assertTrue(run.steps.dropLast(1).all { it.status == StepStatus.DONE })
  }

  @Test
  fun rewindingRerunsFromThatStepAndAsksForApprovalAgain() = runStoreTest { store ->
    store.approve(WAITING_RUN)
    advanceUntilIdle()

    store.rewind(WAITING_RUN, 1)
    val during = store.state.value.run(WAITING_RUN)!!
    assertEquals(StepStatus.DONE, during.steps[0].status)
    assertEquals(StepStatus.PENDING, during.steps[1].status)
    assertNull(during.steps[1].output)
    advanceUntilIdle()

    val run = store.state.value.run(WAITING_RUN)!!
    assertEquals(RunStatus.WAITING, run.status)
    assertEquals(StepStatus.WAITING_FOR_APPROVAL, run.steps[2].status)
    assertEquals("The previous output should return", "Confirms the delivery on Friday morning.", run.steps[1].output)
  }

  @Test
  fun aRejectedKeyIsNotSaved() = runStoreTest { store ->
    val result = store.saveKey(Provider.GEMINI, "bad-key-1234567890")
    assertTrue(result is SaveKeyResult.Rejected)
    assertNull(store.state.value.keys.firstOrNull { it.provider == Provider.GEMINI })
  }

  @Test
  fun aKeyWithNoClearAnswerIsSavedAsUnchecked() = runStoreTest { store ->
    val result = store.saveKey(Provider.GEMINI, "unclear-key-1234567")
    assertEquals(SaveKeyResult.Saved(KeyStatus.UNCHECKED), result)
    assertEquals(KeyStatus.UNCHECKED, store.state.value.keys.first { it.provider == Provider.GEMINI }.status)
  }

  @Test
  fun onlyTheLastFourCharactersOfAKeyAreKept() = runStoreTest { store ->
    val secret = "MARKER-secret-key-WXYZ"
    store.saveKey(Provider.GEMINI, secret)

    val saved = store.state.value.keys.first { it.provider == Provider.GEMINI }
    assertEquals("WXYZ", saved.lastFour)
    assertFalse("The full key must not be in the state", store.state.value.toString().contains("MARKER-secret"))
  }

  @Test
  fun aKeyCantBeSavedWhileOffline() = runStoreTest { store ->
    store.setOffline(true)
    val result = store.saveKey(Provider.GEMINI, "a-good-key-1234567")
    assertTrue(result is SaveKeyResult.Failed)
    assertNull(store.state.value.keys.firstOrNull { it.provider == Provider.GEMINI })
  }

  @Test
  fun deletingAKeyMeansThatProviderIsNoLongerUsable() = runStoreTest { store ->
    assertNotNull(store.state.value.usableKey(Provider.CLAUDE))
    store.deleteKey(Provider.CLAUDE)
    assertNull(store.state.value.usableKey(Provider.CLAUDE))
  }

  @Test
  fun comparingOnlyUsesProvidersWithAKey() = runStoreTest { store ->
    val providers = store.compareAnswers("Which oven?").map { it.provider }
    assertEquals(listOf(Provider.CLAUDE, Provider.CHATGPT), providers)
  }

  @Test
  fun searchFindsMessagesInAnyChatRegardlessOfCase() = runStoreTest { store ->
    assertEquals(listOf("chat-garden"), store.search("TOMATOES").map { it.chat.id })
    assertTrue(store.search("no such words").isEmpty())
    assertTrue(store.search("   ").isEmpty())
  }

  @Test
  fun importAddsAChatToTheLibrary() = runStoreTest { store ->
    val before = store.state.value.chats.count { it.importedFrom != null }
    store.startImport(Provider.GEMINI)
    assertEquals(ImportStage.READING, store.state.value.importJob?.stage)
    advanceUntilIdle()

    assertEquals(ImportStage.DONE, store.state.value.importJob?.stage)
    assertEquals(before + 1, store.state.value.chats.count { it.importedFrom != null })
  }

  @Test
  fun aDraftAutomationIsOnlyAddedOnceItIsSaved() = runStoreTest { store ->
    val before = store.state.value.automations.size
    val draft = store.draftAutomation("Every morning send me a summary")
    assertEquals(before, store.state.value.automations.size)
    assertEquals("Every day at 8:00", draft.trigger)

    val id = store.saveAutomation(draft)
    assertEquals(before + 1, store.state.value.automations.size)
    assertTrue(store.state.value.automation(id)!!.enabled)
  }

  @Test
  fun resetRestoresSampleDataAndCancelsActiveWork() = runStoreTest { store ->
    store.deleteKey(Provider.CLAUDE)
    store.send("chat-spanish", "La cuenta, por favor")
    store.reset()
    advanceUntilIdle()

    assertNotNull(store.state.value.usableKey(Provider.CLAUDE))
    assertEquals(sampleState(), store.state.value)
  }
}
