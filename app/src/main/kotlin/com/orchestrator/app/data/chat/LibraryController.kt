package com.orchestrator.app.data.chat

import com.orchestrator.app.data.account.FailReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchState(
  val query: String = "",
  val searching: Boolean = false,
  /** Null until the current query has been searched. */
  val hits: List<SearchHit>? = null,
  val error: ChatError? = null,
)

sealed interface ImportState {
  data object Idle : ImportState

  data class Uploading(val source: ExportSource) : ImportState

  data class Done(val source: ExportSource, val summary: ImportSummary) : ImportState

  data class Failed(val source: ExportSource, val error: ChatError) : ImportState
}

data class LibraryState(
  val imported: ChatListState = ChatListState(),
  val search: SearchState = SearchState(),
  val import: ImportState = ImportState.Idle,
)

/** The Library: chats imported from other apps, search over every chat, and importing. */
class LibraryController(
  private val gateway: () -> LibraryGateway,
  private val scope: CoroutineScope,
  private val onSessionEnded: () -> Unit,
  /** Waits this long after typing stops before searching, so each key press isn't a request. */
  private val searchDelayMillis: Long = 350,
) {
  private val _state = MutableStateFlow(LibraryState())
  val state: StateFlow<LibraryState> = _state.asStateFlow()

  private var searchJob: Job? = null
  private var importJob: Job? = null

  fun reset() {
    searchJob?.cancel()
    importJob?.cancel()
    _state.value = LibraryState()
  }

  fun loadImported() {
    scope.launch {
      _state.update { it.copy(imported = it.imported.copy(loading = it.imported.chats.isEmpty(), error = null)) }
      when (val result = gateway().importedChats()) {
        is ChatResult.Ok ->
          _state.update {
            it.copy(imported = ChatListState(result.value.chats, loading = false, nextCursor = result.value.nextCursor))
          }
        is ChatResult.Failed ->
          if (!ended(result.failure)) {
            _state.update { it.copy(imported = it.imported.copy(loading = false, error = listError(result.failure))) }
          }
      }
    }
  }

  fun loadMoreImported() {
    val list = _state.value.imported
    val cursor = list.nextCursor ?: return
    if (list.loadingMore) return
    _state.update { it.copy(imported = it.imported.copy(loadingMore = true)) }
    scope.launch {
      when (val result = gateway().importedChats(cursor)) {
        is ChatResult.Ok ->
          _state.update { state ->
            val known = state.imported.chats.map { it.id }.toSet()
            state.copy(
              imported =
                state.imported.copy(
                  chats = state.imported.chats + result.value.chats.filterNot { it.id in known },
                  nextCursor = result.value.nextCursor,
                  loadingMore = false,
                )
            )
          }
        is ChatResult.Failed ->
          if (!ended(result.failure)) {
            _state.update {
              it.copy(imported = it.imported.copy(loadingMore = false, error = listError(result.failure)))
            }
          }
      }
    }
  }

  /** Searches once typing pauses. A blank query clears the results. */
  fun search(query: String) {
    searchJob?.cancel()
    if (query.isBlank()) {
      _state.update { it.copy(search = SearchState(query)) }
      return
    }
    _state.update { it.copy(search = it.search.copy(query = query, searching = true, error = null)) }
    searchJob =
      scope.launch {
        delay(searchDelayMillis)
        val result = gateway().search(query.trim())
        // A newer query replaced this one while it ran.
        if (_state.value.search.query != query) return@launch
        when (result) {
          is ChatResult.Ok ->
            _state.update { it.copy(search = it.search.copy(searching = false, hits = result.value)) }
          is ChatResult.Failed ->
            if (!ended(result.failure)) {
              _state.update {
                it.copy(search = it.search.copy(searching = false, error = searchError(result.failure)))
              }
            }
        }
      }
  }

  fun retrySearch() = search(_state.value.search.query)

  fun importExport(source: ExportSource, file: ExportFile) {
    if (_state.value.import is ImportState.Uploading) return
    _state.update { it.copy(import = ImportState.Uploading(source)) }
    importJob =
      scope.launch {
        when (val result = gateway().importExport(source, file)) {
          is ChatResult.Ok -> {
            _state.update { it.copy(import = ImportState.Done(source, result.value)) }
            if (result.value.chatsAdded > 0) loadImported()
          }
          is ChatResult.Failed ->
            if (!ended(result.failure)) {
              _state.update { it.copy(import = ImportState.Failed(source, importError(result.failure))) }
            }
        }
      }
  }

  /** The chosen file couldn't be read on the phone, so nothing was sent. */
  fun fileUnreadable(source: ExportSource) {
    _state.update { it.copy(import = ImportState.Failed(source, ChatError.forCode("file_unreadable"))) }
  }

  fun clearImport() {
    if (_state.value.import !is ImportState.Uploading) _state.update { it.copy(import = ImportState.Idle) }
  }

  private fun ended(failure: ChatFailure): Boolean {
    if (failure.reason != FailReason.SESSION_ENDED) return false
    reset()
    onSessionEnded()
    return true
  }

  private fun listError(failure: ChatFailure): ChatError =
    if (failure.reason == FailReason.OFFLINE) ChatError("You're offline. Your imported chats will load when you're back online.", canRetry = true)
    else failure.error

  private fun searchError(failure: ChatFailure): ChatError =
    when {
      failure.reason == FailReason.OFFLINE -> ChatError("You're offline. Search works when you're back online.", canRetry = true)
      failure.code == "too_fast" -> ChatError("You're searching very quickly. Wait a moment, then try again.", canRetry = true)
      else -> failure.error
    }

  private fun importError(failure: ChatFailure): ChatError =
    when {
      failure.reason == FailReason.OFFLINE ->
        ChatError("The connection dropped, so the import didn't finish. Nothing was added. Try again.", canRetry = true)
      failure.code == "too_fast" ->
        ChatError("You've imported several exports in the last hour. Try again later.", canRetry = true)
      else -> failure.error
    }
}
