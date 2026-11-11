package com.orchestrator.app.ui.settings

import androidx.activity.compose.LocalActivity
import android.view.WindowManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
import com.orchestrator.app.ui.components.LabelledRow
import com.orchestrator.app.ui.components.PillTone
import com.orchestrator.app.ui.components.ProviderBadge
import com.orchestrator.app.ui.components.SampleNotice
import com.orchestrator.app.ui.components.SectionHeader
import com.orchestrator.app.ui.components.StatusPill
import com.orchestrator.app.ui.theme.color
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(state: MockState, store: MockStore, preview: Boolean, nav: AppNavigator) {
  AppScaffold(
    title = "Settings",
    actions = { ApprovalsBell(state.pendingApprovals.size) { nav.go(Approvals) } },
  ) { padding ->
    LazyColumn(contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = 16.dp)) {
      item {
        SettingsRow("API keys", "${state.keys.size} of ${Provider.entries.size} providers added") { nav.go(ApiKeys) }
      }
      item {
        SettingsRow(
          "Usage and budget",
          "${state.totalSpentCents.asDollars()} of ${state.monthlyLimitCents.asDollars()} this month",
        ) {
          nav.go(Usage)
        }
      }
      item { SettingsRow("Account", "Sign out or delete your account") { nav.go(Account) } }
      if (preview) {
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
          if (preview) {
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
private fun SettingsRow(title: String, subtitle: String, onClick: () -> Unit) {
  ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    headlineContent = { Text(title) },
    supportingContent = { Text(subtitle) },
    trailingContent = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null) },
  )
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
  var deleting by remember { mutableStateOf<Provider?>(null) }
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
        )
      }
      deleteError?.let { message ->
        item { Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
      }
      account.loadError?.let { message ->
        item {
          Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
          TextButton(onClick = { scope.launch { controller.refresh() } }, enabled = !account.loading) {
            Text("Try again")
          }
        }
      }
      if (listUnknown) {
        if (account.loading) {
          item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
              CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading your keys" })
            }
          }
        }
      } else {
        items(Provider.entries, key = { it.name }) { provider ->
          KeyCard(
            provider = provider,
            key = account.keys.firstOrNull { it.provider == provider },
            controller = controller,
            onAdd = { nav.go(AddKey(provider)) },
            onDelete = {
              deleteError = null
              deleting = provider
            },
          )
        }
      }
    }
  }

  deleting?.let { provider ->
    AlertDialog(
      onDismissRequest = { deleting = null },
      title = { Text("Delete your ${provider.label} key?") },
      text = { Text("Chats and agents using ${provider.label} will stop working until you add a key again.") },
      confirmButton = {
        TextButton(
          onClick = {
            deleting = null
            scope.launch { deleteError = controller.deleteKey(provider) }
          }
        ) {
          Text("Delete", color = MaterialTheme.colorScheme.error)
        }
      },
      dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
    )
  }
}

@Composable
private fun KeyCard(
  provider: Provider,
  key: ProviderKey?,
  controller: AccountController,
  onAdd: () -> Unit,
  onDelete: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  var checking by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }

  Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      LabelledRow {
        ProviderBadge(provider, 32.dp)
        Text(provider.label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        key?.let { StatusPill(it.status.label, it.status.tone) }
      }
      if (key == null) {
        Text("No key added.", style = MaterialTheme.typography.bodyMedium)
        Button(onClick = onAdd) { Text("Add key") }
      } else {
        Text(
          "Ends in ${key.lastFour}",
          style = MaterialTheme.typography.bodyMedium,
        )
        Text(
          key.checked,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        error?.let {
          Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        LabelledRow {
          OutlinedButton(
            enabled = !checking,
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
              CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
              Text("Check")
            }
          }
          TextButton(onClick = onAdd) { Text("Replace") }
          TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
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
  var checking by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }
  var unchecked by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  AppScaffold(title = "${provider.label} key", onBack = nav::back) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text("Paste your ${provider.label} API key", style = MaterialTheme.typography.titleMedium)
      OutlinedTextField(
        value = key,
        onValueChange = {
          key = it
          error = null
          unchecked = false
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("API key") },
        singleLine = true,
        enabled = !checking,
        isError = error != null,
        supportingText = { error?.let { Text(it) } },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
      )
      if (unchecked) {
        Text(
          "Saved, but ${provider.label} didn't give a clear answer. You can check it again from the API keys screen.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.tertiary,
        )
        Button(onClick = nav::back) { Text("Done") }
      } else {
        Button(
          enabled = key.isNotBlank() && !checking,
          onClick = {
            checking = true
            error = null
            scope.launch {
              val result = controller.saveKey(provider, key)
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
          },
        ) {
          if (checking) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Text("  Checking…")
          } else {
            Text("Check and save")
          }
        }
      }
      if (preview) {
        SampleNotice(
          "This is a preview, so please use a made-up key. Any text of 12 or more characters works. Include “bad” to see a rejection, or “unclear” to see an unchecked key. Only the last four characters are kept.",
        )
      } else {
        Text(
          "Your key is sent once to be checked with ${provider.label}, then stored encrypted on the server. It's never kept on this phone.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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

@Composable
fun AccountScreen(account: AccountState, controller: AccountController, nav: AppNavigator) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var confirmDelete by remember { mutableStateOf(false) }
  var working by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }

  AppScaffold(title = "Account", onBack = nav::back) { padding ->
    Column(Modifier.fillMaxSize().padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      val user = account.user
      when {
        user != null -> {
          user.name?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
          Text(
            user.email,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        account.loading -> CircularProgressIndicator(Modifier.semantics { contentDescription = "Loading your account" })
        else -> {
          account.loadError?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
          }
          TextButton(onClick = { scope.launch { controller.refresh() } }) { Text("Try again") }
        }
      }
      error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
      OutlinedButton(
        enabled = !working,
        onClick = {
          working = true
          error = null
          scope.launch {
            controller.signOut()
            working = false
          }
        },
      ) {
        Text("Sign out")
      }
      Button(
        enabled = !working,
        onClick = {
          error = null
          confirmDelete = true
        },
        colors =
          ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
          ),
      ) {
        Text("Delete account")
      }
      if (working) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
      if (account.preview) {
        SampleNotice("In this preview, both buttons just return to the start with fresh sample data.")
      }
    }
  }
  if (confirmDelete) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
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
            working = true
            scope.launch {
              error = controller.deleteAccount(context)
              working = false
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
