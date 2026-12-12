package com.orchestrator.app.ui.settings

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.orchestrator.app.Account
import com.orchestrator.app.AddKey
import com.orchestrator.app.ApiKeys
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.Approvals
import com.orchestrator.app.Usage
import com.orchestrator.app.data.account.AccountController
import com.orchestrator.app.data.account.AccountState
import com.orchestrator.app.data.mock.KeyStatus
import com.orchestrator.app.data.mock.MockState
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.data.mock.ProviderKey
import com.orchestrator.app.data.mock.SaveKeyResult
import com.orchestrator.app.data.mock.asDollars
import com.orchestrator.app.ui.components.AppScaffold
import com.orchestrator.app.ui.components.ApprovalsBell
import com.orchestrator.app.ui.components.InitialAvatar
import com.orchestrator.app.ui.components.InlineMessage
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.LoadingButton
import com.orchestrator.app.ui.components.MessageTone
import com.orchestrator.app.ui.components.PillTone
import com.orchestrator.app.ui.components.ProviderBadge
import com.orchestrator.app.ui.components.SampleNotice
import com.orchestrator.app.ui.components.SectionHeader
import com.orchestrator.app.ui.components.StatusPill
import com.orchestrator.app.ui.theme.color
import kotlinx.coroutines.launch

/** What the key count can honestly say: a count only when the list really loaded. */
private fun keysSummary(account: AccountState): String =
  when {
    account.keys.isNotEmpty() -> "${account.keys.size} of ${Provider.entries.size} providers added"
    account.loading -> "Loading…"
    account.loadError != null -> "Couldn't load your keys"
    else -> "No keys added yet"
  }

@Composable
fun SettingsScreen(
  state: MockState,
  store: MockStore,
  account: AccountState,
  approvalsWaiting: Int,
  nav: AppNavigator,
) {
  AppScaffold(
    title = "Settings",
    actions = { ApprovalsBell(approvalsWaiting) { nav.go(Approvals) } },
  ) { padding ->
    LazyColumn(contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = 24.dp)) {
      item { ProfileHeader(account, onClick = { nav.go(Account) }) }
      item { SectionHeader("General") }
      item { SettingsRow(Icons.Outlined.Key, "API keys", keysSummary(account)) { nav.go(ApiKeys) } }
      item {
        SettingsRow(
          Icons.Outlined.Insights,
          "Usage and budget",
          "${state.totalSpentCents.asDollars()} of ${state.monthlyLimitCents.asDollars()} this month",
        ) {
          nav.go(Usage)
        }
      }
      item { SettingsRow(Icons.Outlined.Person, "Account", "Sign out or delete your account") { nav.go(Account) } }
      if (account.preview) {
        item { SectionHeader("Preview controls") }
        item {
          ListItem(
            headlineContent = { Text("Pretend to be offline") },
            supportingContent = { Text("See how the app behaves with no connection.") },
            trailingContent = {
              Switch(
                checked = state.offline,
                onCheckedChange = store::setOffline,
                modifier = Modifier.semantics { contentDescription = "Pretend to be offline" },
              )
            },
          )
        }
      }
      item {
        SampleNotice(
          if (account.preview) {
            "Everything here is sample data held on this phone. Replies, agents and imports are simulated."
          } else {
            "Your account and API keys are real. Chats, agents, automations, imports and usage are still sample data."
          },
          Modifier.fillMaxWidth().padding(16.dp),
        )
      }
    }
  }
}

@Composable
private fun ProfileHeader(account: AccountState, onClick: () -> Unit) {
  val user = account.user
  Card(
    onClick = onClick,
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Row(
      Modifier.padding(16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      InitialAvatar(user?.name ?: user?.email ?: "", 52.dp)
      Column(Modifier.weight(1f)) {
        Text(
          user?.name ?: user?.email ?: if (account.loading) "Loading your account…" else "Your account",
          style = MaterialTheme.typography.titleMedium,
          maxLines = 1,
        )
        if (user?.name != null) {
          Text(
            user.email,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
          )
        }
      }
      Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null)
    }
  }
}

@Composable
private fun SettingsRow(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { RowIcon(icon) },
    headlineContent = { Text(title) },
    supportingContent = { Text(subtitle) },
    trailingContent = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null) },
  )
}

@Composable
private fun RowIcon(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.onSecondaryContainer) {
  Box(
    Modifier.size(40.dp).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(12.dp)),
    contentAlignment = Alignment.Center,
  ) {
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
  }
}

private val KeyStatus.tone: PillTone
  get() =
    when (this) {
      KeyStatus.VALID -> PillTone.GOOD
      KeyStatus.UNCHECKED -> PillTone.WAITING
      KeyStatus.INVALID -> PillTone.BAD
    }

@Composable
fun ApiKeysScreen(account: AccountState, controller: AccountController, nav: AppNavigator) {
  val scope = rememberCoroutineScope()
  var confirmDelete by remember { mutableStateOf<Provider?>(null) }
  var deletingNow by remember { mutableStateOf<Provider?>(null) }
  var deleteError by remember { mutableStateOf<String?>(null) }
  // Without the list, "No key added" could be wrong, so offer a retry instead.
  val listUnknown = account.keys.isEmpty() && (account.loading || account.loadError != null)

  AppScaffold(title = "API keys", onBack = nav::back) { padding ->
    LazyColumn(
      Modifier.fillMaxSize().padding(padding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item {
        Text(
          "You pay each provider directly, using your own key. Once saved, the full key is never shown again.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      deleteError?.let { message -> item { InlineMessage(message, MessageTone.ERROR) } }
      account.loadError?.let { message ->
        item {
          InlineMessage(message, MessageTone.ERROR) {
            TextButton(onClick = { scope.launch { controller.refresh() } }, enabled = !account.loading) {
              Text("Try again")
            }
          }
        }
      }
      if (listUnknown) {
        if (account.loading) {
          item {
            Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
              CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading your keys" })
            }
          }
        }
      } else {
        items(Provider.entries, key = { it.name }) { provider ->
          KeyCard(
            provider = provider,
            key = account.keys.firstOrNull { it.provider == provider },
            deleting = deletingNow == provider,
            controller = controller,
            onAdd = { nav.go(AddKey(provider)) },
            onDelete = {
              deleteError = null
              confirmDelete = provider
            },
          )
        }
      }
    }
  }

  confirmDelete?.let { provider ->
    AlertDialog(
      onDismissRequest = { confirmDelete = null },
      icon = { Icon(Icons.Outlined.DeleteOutline, contentDescription = null) },
      title = { Text("Delete your ${provider.label} key?") },
      text = { Text("Chats and agents using ${provider.label} will stop working until you add a key again.") },
      confirmButton = {
        TextButton(
          onClick = {
            confirmDelete = null
            deletingNow = provider
            scope.launch {
              deleteError = controller.deleteKey(provider)
              deletingNow = null
            }
          }
        ) {
          Text("Delete", color = MaterialTheme.colorScheme.error)
        }
      },
      dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
    )
  }
}

@Composable
private fun KeyCard(
  provider: Provider,
  key: ProviderKey?,
  deleting: Boolean,
  controller: AccountController,
  onAdd: () -> Unit,
  onDelete: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  var checking by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }
  val busy = checking || deleting

  Card(
    Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ProviderBadge(provider, 40.dp)
        Column(Modifier.weight(1f)) {
          Text(provider.label, style = MaterialTheme.typography.titleMedium)
          if (key == null) {
            Text(
              "No key added",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          } else {
            Text(
              "•••• ${key.lastFour}",
              style = MaterialTheme.typography.bodyMedium,
              fontFamily = FontFamily.Monospace,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.semantics { contentDescription = "Key ending in ${key.lastFour}" },
            )
          }
        }
        key?.let { StatusPill(it.status.label, it.status.tone) }
      }

      if (key == null) {
        FilledTonalButton(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
          Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
          Text("Add key", Modifier.padding(start = 8.dp))
        }
      } else {
        Text(key.checked, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        error?.let { InlineMessage(it, MessageTone.ERROR) }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        LabelledRow(Modifier.fillMaxWidth()) {
          TextButton(
            enabled = !busy,
            onClick = {
              checking = true
              error = null
              scope.launch {
                error =
                  when (val result = controller.recheckKey(provider)) {
                    is SaveKeyResult.Saved -> null
                    is SaveKeyResult.Rejected -> result.message
                    is SaveKeyResult.Failed -> result.message
                  }
                checking = false
              }
            },
          ) {
            if (checking) {
              CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
              Text("Checking…", Modifier.padding(start = 8.dp))
            } else {
              Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
              Text("Check", Modifier.padding(start = 6.dp))
            }
          }
          TextButton(onClick = onAdd, enabled = !busy) { Text("Replace") }
          Box(Modifier.weight(1f))
          TextButton(
            onClick = onDelete,
            enabled = !busy,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
          ) {
            if (deleting) {
              CircularProgressIndicator(
                Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.error,
              )
              Text("Deleting…", Modifier.padding(start = 8.dp))
            } else {
              Text("Delete")
            }
          }
        }
      }
    }
  }
}

/** Stops screenshots and the app-switcher preview from capturing what's on screen. */
@Composable
private fun BlockScreenshots() {
  val activity = LocalActivity.current
  DisposableEffect(activity) {
    activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
  }
}

@Composable
fun AddKeyScreen(provider: Provider, preview: Boolean, controller: AccountController, nav: AppNavigator) {
  BlockScreenshots()
  // Deliberately not saved across rotation or process death, so a key is never written to saved state.
  var key by remember { mutableStateOf("") }
  var showKey by remember { mutableStateOf(false) }
  var checking by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }
  var unchecked by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  fun submit() {
    if (key.isBlank() || checking) return
    checking = true
    error = null
    scope.launch {
      val result = controller.saveKey(provider, key.trim())
      checking = false
      when (result) {
        is SaveKeyResult.Saved -> {
          key = ""
          if (result.status == KeyStatus.VALID) nav.back() else unchecked = true
        }
        is SaveKeyResult.Rejected -> error = result.message
        is SaveKeyResult.Failed -> error = result.message
      }
    }
  }

  AppScaffold(title = "${provider.label} key", onBack = nav::back) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        ProviderBadge(provider, 48.dp)
        Column(Modifier.weight(1f)) {
          Text(
            "Add your ${provider.label} key",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() },
          )
          Text(
            "We check it with ${provider.label} before saving.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      Text(provider.keyHelp, style = MaterialTheme.typography.bodyMedium)

      if (unchecked) {
        InlineMessage(
          "Saved, but ${provider.label} didn't give a clear answer. You can check it again from the API keys screen.",
          MessageTone.INFO,
        )
        LoadingButton(text = "Done", busyText = "", busy = false, onClick = nav::back)
      } else {
        OutlinedTextField(
          value = key,
          onValueChange = {
            key = it
            error = null
          },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("API key") },
          placeholder = { Text("Paste your key here") },
          singleLine = true,
          enabled = !checking,
          isError = error != null,
          supportingText = { error?.let { Text(it) } },
          visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
          trailingIcon = {
            IconButton(onClick = { showKey = !showKey }) {
              Icon(
                if (showKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                contentDescription = if (showKey) "Hide key" else "Show key",
              )
            }
          },
          keyboardOptions =
            KeyboardOptions(
              keyboardType = KeyboardType.Password,
              autoCorrectEnabled = false,
              imeAction = ImeAction.Done,
            ),
          keyboardActions = KeyboardActions(onDone = { submit() }),
        )
        LoadingButton(
          text = "Check and save",
          busyText = "Checking with ${provider.label}…",
          busy = checking,
          enabled = key.isNotBlank(),
          onClick = ::submit,
        )
      }

      if (preview) {
        SampleNotice(
          "This is a preview, so please use a made-up key. Any text of 12 or more characters works. Include “bad” to see a rejection, or “unclear” to see an unchecked key. Only the last four characters are kept.",
        )
      } else {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          Icon(
            Icons.Outlined.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
          )
          Text(
            "Your key is sent once to be checked with ${provider.label}, then stored encrypted on the server. It's never kept on this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
  }
}

@Composable
fun UsageScreen(state: MockState, store: MockStore, nav: AppNavigator) {
  val limit = state.monthlyLimitCents.coerceAtLeast(1)
  AppScaffold(title = "Usage and budget", onBack = nav::back) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(state.totalSpentCents.asDollars(), style = MaterialTheme.typography.displaySmall)
      Text(
        "spent this month, of your ${state.monthlyLimitCents.asDollars()} limit",
        style = MaterialTheme.typography.bodyMedium,
      )
      LinearProgressIndicator(
        progress = { (state.totalSpentCents.toFloat() / limit).coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth(),
      )
      Text("By provider", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
      Provider.entries.forEach { provider ->
        val spent = state.spentByProviderCents[provider] ?: 0
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          LabelledRow {
            Text(provider.label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(spent.asDollars(), style = MaterialTheme.typography.bodyMedium)
          }
          LinearProgressIndicator(
            progress = { (spent.toFloat() / limit).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = provider.color,
            trackColor = Color.Transparent,
            gapSize = 0.dp,
            drawStopIndicator = {},
          )
        }
      }
      Text("Monthly limit", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
      Slider(
        value = state.monthlyLimitCents.toFloat(),
        onValueChange = { store.setMonthlyLimit((it / 500).toInt() * 500) },
        valueRange = 500f..10000f,
        steps = 18,
        modifier = Modifier.semantics { contentDescription = "Monthly limit" },
      )
      Text(
        "When you reach ${state.monthlyLimitCents.asDollars()}, agents and automations pause and tell you. Providers may count costs differently, so these amounts are estimates.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

private enum class AccountAction { SIGN_OUT, DELETE }

@Composable
fun AccountScreen(account: AccountState, controller: AccountController, nav: AppNavigator) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var confirmDelete by remember { mutableStateOf(false) }
  var working by remember { mutableStateOf<AccountAction?>(null) }
  var error by remember { mutableStateOf<String?>(null) }

  AppScaffold(title = "Account", onBack = nav::back) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      val user = account.user
      Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
      ) {
        when {
          user != null ->
            Row(
              Modifier.padding(16.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
              InitialAvatar(user.name ?: user.email, 56.dp)
              Column(Modifier.weight(1f)) {
                user.name?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
                Text(
                  user.email,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                  "Signed in with Google",
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.padding(top = 4.dp),
                )
              }
            }
          account.loading ->
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
              CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading your account" })
            }
          else ->
            Column(Modifier.padding(12.dp)) {
              InlineMessage(account.loadError ?: "Couldn't load your account details.", MessageTone.ERROR) {
                TextButton(onClick = { scope.launch { controller.refresh() } }) { Text("Try again") }
              }
            }
        }
      }

      error?.let { InlineMessage(it, MessageTone.ERROR) }

      LoadingButton(
        text = "Sign out",
        busyText = "Signing out…",
        busy = working == AccountAction.SIGN_OUT,
        enabled = working == null,
        outlined = true,
        icon = Icons.AutoMirrored.Outlined.Logout,
        onClick = {
          working = AccountAction.SIGN_OUT
          error = null
          scope.launch {
            controller.signOut()
            working = null
          }
        },
      )

      // Kept apart and clearly marked, so the permanent action is never hit by mistake.
      Card(
        Modifier.fillMaxWidth().padding(top = 16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
      ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text(
            "Delete account",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { heading() },
          )
          Text(
            "Permanently removes your account, chats, agents, automations and API keys. This can't be undone.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          LoadingButton(
            text = "Delete account",
            busyText = "Deleting your account…",
            busy = working == AccountAction.DELETE,
            enabled = working == null,
            icon = Icons.Outlined.DeleteForever,
            colors =
              ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
              ),
            onClick = {
              error = null
              confirmDelete = true
            },
          )
        }
      }

      if (account.preview) {
        SampleNotice("In this preview, both buttons just return to the start with fresh sample data.")
      }
    }
  }

  if (confirmDelete) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
      icon = { Icon(Icons.Outlined.DeleteForever, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
      title = { Text("Delete your account?") },
      text = {
        Text(
          "This permanently deletes your account, chats, agents, automations and API keys. It can't be undone. Google will ask you to confirm it's you."
        )
      },
      confirmButton = {
        TextButton(
          onClick = {
            confirmDelete = false
            working = AccountAction.DELETE
            scope.launch {
              error = controller.deleteAccount(context)
              working = null
            }
          }
        ) {
          Text("Delete everything", color = MaterialTheme.colorScheme.error)
        }
      },
      dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
  }
}
