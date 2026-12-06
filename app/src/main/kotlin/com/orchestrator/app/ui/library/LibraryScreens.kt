package com.orchestrator.app.ui.library

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.LocalLibrary
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.ChatDetail
import com.orchestrator.app.ImportChats
import com.orchestrator.app.data.chat.ChatController
import com.orchestrator.app.data.chat.ChatSummary
import com.orchestrator.app.data.chat.ExportFile
import com.orchestrator.app.data.chat.ExportSource
import com.orchestrator.app.data.chat.ImportState
import com.orchestrator.app.data.chat.LibraryController
import com.orchestrator.app.data.chat.LibraryState
import com.orchestrator.app.data.chat.Role
import com.orchestrator.app.data.chat.SearchHit
import com.orchestrator.app.ui.chats.ChatSummaryRow
import com.orchestrator.app.ui.chats.shortTime
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.EmptyState
import com.orchestrator.app.ui.components.InlineMessage
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.LoadingButton
import com.orchestrator.app.ui.components.MessageTone
import com.orchestrator.app.ui.components.ProviderBadge
import com.orchestrator.app.ui.components.SampleNotice
import com.orchestrator.app.ui.components.SectionHeader
import java.io.FileNotFoundException
import java.io.InputStream

/** Imported chats, and search over every chat, imported or started here. */
@Composable
fun LibraryScreen(
  state: LibraryState,
  library: LibraryController,
  chats: ChatController,
  approvalsWaiting: Int,
  nav: AppNavigator,
) {
  val search = state.search
  val list = state.imported
  val listState = rememberLazyListState()
  LaunchedEffect(Unit) { library.loadImported() }
  val nearEnd by remember {
    derivedStateOf {
      val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
      last >= listState.layoutInfo.totalItemsCount - 5
    }
  }
  LaunchedEffect(nearEnd, list.nextCursor) { if (nearEnd && list.nextCursor != null) library.loadMoreImported() }

  val openChat = { summary: ChatSummary ->
    chats.remember(summary)
    nav.go(ChatDetail(summary.id))
  }

  AppScaffold(
    title = "Library",
    actions = {
      IconButton(onClick = { nav.go(ImportChats) }) {
        Icon(Icons.Outlined.UploadFile, contentDescription = "Import chats")
      }
      ApprovalsBell(approvalsWaiting) { nav.go(Approvals) }
    },
  ) { padding ->
    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
      OutlinedTextField(
        value = search.query,
        onValueChange = library::search,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        placeholder = { Text("Search all your chats") },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = {
          if (search.query.isNotEmpty()) {
            IconButton(onClick = { library.search("") }) {
              Icon(Icons.Outlined.Close, contentDescription = "Clear search")
            }
          }
        },
        singleLine = true,
      )
      if (search.query.isNotBlank()) {
        SearchResults(state, library) { hit -> openChat(hit.toSummary()) }
      } else {
        when {
          list.loading -> Loading("Loading imported chats")
          list.chats.isEmpty() && list.error != null ->
            InlineMessage(list.error.message, MessageTone.ERROR, Modifier.padding(16.dp)) {
              TextButton(onClick = library::loadImported) { Text("Retry") }
            }
          list.chats.isEmpty() ->
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
              EmptyState(
                Icons.Outlined.LocalLibrary,
                "No imported chats",
                "Bring your ChatGPT or Claude history here, then search it with everything else.",
              )
              OutlinedButton(onClick = { nav.go(ImportChats) }) { Text("Import chats") }
            }
          else ->
            LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
              item(key = "header") { SectionHeader("Imported chats") }
              list.error?.let { error ->
                item(key = "error") {
                  InlineMessage(error.message, MessageTone.ERROR, Modifier.padding(16.dp)) {
                    TextButton(onClick = library::loadImported) { Text("Retry") }
                  }
                }
              }
              items(list.chats, key = { it.id }) { chat -> ChatSummaryRow(chat) { openChat(chat) } }
              if (list.loadingMore) item(key = "more") { Loading("Loading more chats", small = true) }
            }
        }
      }
    }
  }
}

@Composable
private fun SearchResults(state: LibraryState, library: LibraryController, onOpen: (SearchHit) -> Unit) {
  val search = state.search
  val hits = search.hits
  val error = search.error
  when {
    error != null ->
      InlineMessage(error.message, MessageTone.ERROR, Modifier.padding(16.dp)) {
        if (error.canRetry) TextButton(onClick = library::retrySearch) { Text("Retry") }
      }
    hits == null -> Loading("Searching")
    hits.isEmpty() && !search.searching ->
      EmptyState(Icons.Outlined.Search, "Nothing found", "Try fewer words, or the start of a word, such as “gard”.")
    else ->
      LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
        if (search.searching) item(key = "busy") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        items(hits, key = { it.chatId }) { hit -> SearchHitRow(hit) { onOpen(hit) } }
      }
  }
}

@Composable
private fun SearchHitRow(hit: SearchHit, onClick: () -> Unit) {
  val snippet = hit.snippet
  val where = hit.importedFrom?.let { "Imported from ${it.label}" } ?: hit.provider.label
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { ProviderBadge(hit.provider) },
    headlineContent = {
      Text(highlighted(hit.title, hit.titleHighlights), maxLines = 1, overflow = TextOverflow.Ellipsis)
    },
    supportingContent = {
      Column {
        if (snippet != null) {
          val who = if (hit.snippetRole == Role.USER) "You: " else ""
          val shifted = hit.snippetHighlights.map { (it.first + who.length)..(it.last + who.length) }
          Text(highlighted(who + snippet, shifted), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(where, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    },
    trailingContent = { Text(shortTime(hit.updatedAt), style = MaterialTheme.typography.labelSmall) },
  )
}

/** The matched words in bold. Ranges that don't fit the text are ignored. */
internal fun highlighted(text: String, ranges: List<IntRange>): AnnotatedString = buildAnnotatedString {
  append(text)
  ranges
    .filter { !it.isEmpty() && it.first >= 0 && it.last < text.length }
    .forEach { addStyle(SpanStyle(fontWeight = FontWeight.Bold), it.first, it.last + 1) }
}

@Composable
private fun Loading(label: String, small: Boolean = false) {
  Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
    CircularProgressIndicator(Modifier.size(if (small) 24.dp else 40.dp).semantics { contentDescription = label })
  }
}

/** A file picked with the system file picker. Opened again for each upload attempt. */
private class PickedFile(private val resolver: ContentResolver, private val uri: Uri, override val size: Long?) :
  ExportFile {
  override fun open(): InputStream = resolver.openInputStream(uri) ?: throw FileNotFoundException("No stream")
}

private fun pickedFile(resolver: ContentResolver, uri: Uri): PickedFile? =
  try {
    val size =
      resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        val column = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (cursor.moveToFirst() && column >= 0 && !cursor.isNull(column)) cursor.getLong(column) else null
      }
    // Check it opens now, so a broken file is reported before anything is uploaded.
    PickedFile(resolver, uri, size).also { it.open().close() }
  } catch (_: FileNotFoundException) {
    null
  } catch (_: SecurityException) {
    null
  }

// Zip files often arrive labelled as plain binary data, so that's accepted too.
private val EXPORT_TYPES =
  arrayOf("application/zip", "application/x-zip-compressed", "application/json", "application/octet-stream")

@Composable
fun ImportScreen(state: LibraryState, library: LibraryController, offline: Boolean, preview: Boolean, nav: AppNavigator) {
  var source by rememberSaveable { mutableStateOf(ExportSource.CHATGPT) }
  val job = state.import
  val resolver = LocalContext.current.contentResolver
  val picker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        val file = pickedFile(resolver, uri)
        if (file == null) library.fileUnreadable(source) else library.importExport(source, file)
      }
    }

  // A finished import's result isn't shown again on the next visit. One still running carries on.
  DisposableEffect(Unit) { onDispose { library.clearImport() } }

  AppScaffold(title = "Import chats", onBack = nav::back) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Text("Bring your history with you", style = MaterialTheme.typography.titleLarge)
      Text(
        "This copies your chats once. It doesn't keep them in sync with the other app. Importing a newer export later adds only the chats that are new.",
        style = MaterialTheme.typography.bodyMedium,
      )
      LabelledRow {
        ExportSource.entries.forEach { option ->
          FilterChip(
            selected = source == option,
            onClick = { source = option },
            enabled = job !is ImportState.Uploading,
            label = { Text(option.label) },
          )
        }
      }
      Text(howToExport(source), style = MaterialTheme.typography.bodyMedium)
      if (offline) InlineMessage("You can import when you're back online.", MessageTone.INFO)
      LoadingButton(
        text = "Choose ${source.label} export",
        busyText = "Importing…",
        busy = job is ImportState.Uploading,
        enabled = !offline,
        onClick = { picker.launch(EXPORT_TYPES) },
      )
      when (job) {
        is ImportState.Uploading ->
          Text(
            "Uploading and reading your ${job.source.label} export. A large export can take a few minutes. You can leave this screen.",
            style = MaterialTheme.typography.bodyMedium,
          )
        is ImportState.Done -> InlineMessage(doneText(job), MessageTone.SUCCESS)
        is ImportState.Failed -> InlineMessage(job.error.message, MessageTone.ERROR)
        ImportState.Idle -> Unit
      }
      Text(
        "Only text is imported, not images, files or tool results. Gemini exports can't be imported yet.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      if (preview) SampleNotice("In this preview, the chosen file isn't read. Each import adds one sample chat.")
    }
  }
}

private fun howToExport(source: ExportSource): String =
  when (source) {
    ExportSource.CHATGPT ->
      "In ChatGPT, open Settings, then Data controls, then Export data. ChatGPT emails you a link to a zip file. Download it, then choose it here."
    ExportSource.CLAUDE ->
      "In Claude, open Settings, then Privacy, then Export data. Claude emails you a link to a zip file. Download it, then choose it here."
  }

internal fun doneText(job: ImportState.Done): String {
  val added = job.summary.chatsAdded
  val skipped = job.summary.chatsSkipped
  val addedText =
    when (added) {
      0 -> "No new chats were found"
      1 -> "Added 1 chat to your Library"
      else -> "Added $added chats to your Library"
    }
  val skippedText =
    when (skipped) {
      0 -> ""
      1 -> ". 1 chat was already here"
      else -> ". $skipped chats were already here"
    }
  return "$addedText$skippedText."
}
