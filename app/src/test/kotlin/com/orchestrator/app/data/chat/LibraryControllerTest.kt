package com.orchestrator.app.data.chat

import com.orchestrator.app.data.account.FailReason
import com.orchestrator.app.data.mock.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val IMPORTED =
  ChatSummary("i1", "Tomato soil", Provider.CHATGPT, "gpt-x", "2026-11-20T10:00:00Z", ExportSource.CHATGPT)

private fun hit(chatId: String) =
  SearchHit(chatId, "Tomato soil", Provider.CHATGPT, "gpt-x", ExportSource.CHATGPT, "2026-11-20T10:00:00Z",
    listOf(0 until 6), null, emptyList(), null)

private fun failed(reason: FailReason, code: String? = null) =
  ChatResult.Failed(ChatFailure(reason, code, ChatError.forCode(code)))

private object NoFile : ExportFile {
  override val size: Long? = null

  override fun open() = ByteArray(0).inputStream()
}

private class FakeLibrary : LibraryGateway {
  var imported: ChatResult<ChatPage> = ChatResult.Ok(ChatPage(listOf(IMPORTED), null))
  val searches = mutableListOf<String>()
  var searchResult: ChatResult<List<SearchHit>> = ChatResult.Ok(listOf(hit("i1")))
  var importResult: ChatResult<ImportSummary> = ChatResult.Ok(ImportSummary(2, 1, 9))
  var importGate: CompletableDeferred<Unit>? = null
  var importedCalls = 0

  override suspend fun importedChats(before: String?): ChatResult<ChatPage> {
    importedCalls++
    return imported
  }

  override suspend fun search(query: String): ChatResult<List<SearchHit>> {
    searches += query
    return searchResult
  }

  override suspend fun importExport(source: ExportSource, file: ExportFile): ChatResult<ImportSummary> {
    importGate?.await()
    return importResult
  }
}

class LibraryControllerTest {
  private val gateway = FakeLibrary()
  private var sessionEnded = false

  private fun TestScope.controller() =
    LibraryController({ gateway }, this, onSessionEnded = { sessionEnded = true }, searchDelayMillis = 300)

  @Test
  fun loadsImportedChats() = runTest {
    val library = controller()
    library.loadImported()
    advanceUntilIdle()
    assertEquals(listOf("i1"), library.state.value.imported.chats.map { it.id })
  }

  @Test
  fun searchWaitsForTypingToPauseAndSendsOnlyTheLastQuery() = runTest {
    val library = controller()
    library.search("t")
    advanceTimeBy(100)
    library.search("tom")
    advanceTimeBy(100)
    library.search("tomat")
    assertTrue(library.state.value.search.searching)
    advanceUntilIdle()
    assertEquals(listOf("tomat"), gateway.searches)
    assertEquals(listOf("i1"), library.state.value.search.hits?.map { it.chatId })
  }

  @Test
  fun clearingTheQueryClearsTheResults() = runTest {
    val library = controller()
    library.search("tomat")
    advanceUntilIdle()
    library.search("  ")
    advanceUntilIdle()
    assertNull(library.state.value.search.hits)
    assertEquals(1, gateway.searches.size)
  }

  @Test
  fun searchingOfflineSaysSo() = runTest {
    gateway.searchResult = failed(FailReason.OFFLINE)
    val library = controller()
    library.search("tomat")
    advanceUntilIdle()
    assertTrue(library.state.value.search.error!!.message.contains("offline"))
  }

  @Test
  fun aFinishedImportReloadsTheImportedChats() = runTest {
    val library = controller()
    gateway.importGate = CompletableDeferred()
    library.importExport(ExportSource.CHATGPT, NoFile)
    advanceUntilIdle()
    assertEquals(ImportState.Uploading(ExportSource.CHATGPT), library.state.value.import)

    // A second import can't start while one runs.
    library.importExport(ExportSource.CLAUDE, NoFile)
    gateway.importGate!!.complete(Unit)
    advanceUntilIdle()

    assertEquals(ImportState.Done(ExportSource.CHATGPT, ImportSummary(2, 1, 9)), library.state.value.import)
    assertEquals(1, gateway.importedCalls)
    library.clearImport()
    assertEquals(ImportState.Idle, library.state.value.import)
  }

  @Test
  fun aRefusedImportShowsTheServersReason() = runTest {
    gateway.importResult = failed(FailReason.REJECTED, "export_damaged")
    val library = controller()
    library.importExport(ExportSource.CLAUDE, NoFile)
    advanceUntilIdle()
    val state = library.state.value.import as ImportState.Failed
    assertTrue(state.error.message.contains("damaged"))
    assertEquals(0, gateway.importedCalls)
  }

  @Test
  fun anEndedSessionResetsTheLibrary() = runTest {
    val library = controller()
    library.loadImported()
    advanceUntilIdle()
    gateway.searchResult = failed(FailReason.SESSION_ENDED)
    library.search("tomat")
    advanceUntilIdle()
    assertTrue(sessionEnded)
    assertEquals(LibraryState(), library.state.value)
  }
}
