package com.orchestrator.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.LocalLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.ui.agents.AgentDetailScreen
import com.orchestrator.app.ui.agents.AgentsScreen
import com.orchestrator.app.ui.agents.ApprovalsScreen
import com.orchestrator.app.ui.agents.RunDetailScreen
import com.orchestrator.app.ui.automations.AutomationDetailScreen
import com.orchestrator.app.ui.automations.AutomationsScreen
import com.orchestrator.app.ui.automations.NewAutomationScreen
import com.orchestrator.app.ui.chats.ChatDetailScreen
import com.orchestrator.app.ui.chats.ChatsScreen
import com.orchestrator.app.ui.chats.CompareScreen
import com.orchestrator.app.ui.library.ImportScreen
import com.orchestrator.app.ui.library.LibraryScreen
import com.orchestrator.app.ui.settings.AccountScreen
import com.orchestrator.app.ui.settings.AddKeyScreen
import com.orchestrator.app.ui.settings.ApiKeysScreen
import com.orchestrator.app.ui.settings.SettingsScreen
import com.orchestrator.app.ui.settings.UsageScreen
import com.orchestrator.app.ui.signin.SignInScreen

/** Keeps the sample data alive across screen rotation. */
class MockViewModel : ViewModel() {
  val store = MockStore(viewModelScope)
}

class AppNavigator(private val backStack: MutableList<NavKey>) {
  fun go(key: NavKey) {
    backStack.add(key)
  }

  fun back() {
    if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
  }

  /** Swaps the current screen, so Back skips it. */
  fun replace(key: NavKey) {
    backStack[backStack.lastIndex] = key
  }

  /** Back from any tab returns to Chats, then leaves the app. */
  fun switchTab(tab: NavKey) {
    backStack.clear()
    backStack.add(Chats)
    if (tab != Chats) backStack.add(tab)
  }

  fun signedOut() {
    backStack.clear()
    backStack.add(SignIn)
  }
}

private data class TabItem(val key: NavKey, val label: String, val icon: ImageVector)

private val tabItems =
  listOf(
    TabItem(Chats, "Chats", Icons.AutoMirrored.Outlined.Chat),
    TabItem(Agents, "Agents", Icons.Outlined.AutoAwesome),
    TabItem(Automations, "Automations", Icons.Outlined.AccountTree),
    TabItem(Library, "Library", Icons.Outlined.LocalLibrary),
    TabItem(Settings, "Settings", Icons.Outlined.Settings),
  )

@Composable
fun MainNavigation(viewModel: MockViewModel = viewModel()) {
  val backStack = rememberNavBackStack(SignIn)
  val nav = remember(backStack) { AppNavigator(backStack) }
  val store = viewModel.store
  val state by store.state.collectAsStateWithLifecycle()
  val current = backStack.lastOrNull()
  val showTabs = current in MainTabs

  Column(Modifier.fillMaxSize()) {
    if (state.offline && current != SignIn) {
      Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Text(
          "You're offline. Showing what's saved on this phone.",
          modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 6.dp),
          color = MaterialTheme.colorScheme.onErrorContainer,
          style = MaterialTheme.typography.labelMedium,
        )
      }
    }

    var content = Modifier.weight(1f)
    if (state.offline && current != SignIn) content = content.consumeWindowInsets(WindowInsets.statusBars)
    if (showTabs) content = content.consumeWindowInsets(WindowInsets.navigationBars)

    NavDisplay(
      backStack = backStack,
      modifier = content,
      onBack = { nav.back() },
      entryProvider =
        entryProvider {
          entry<SignIn> { SignInScreen(onSignedIn = { nav.switchTab(Chats) }) }
          entry<Chats> { ChatsScreen(state, store, nav) }
          entry<Agents> { AgentsScreen(state, nav) }
          entry<Automations> { AutomationsScreen(state, store, nav) }
          entry<Library> { LibraryScreen(state, store, nav) }
          entry<Settings> { SettingsScreen(state, store, nav) }
          entry<ChatDetail> { ChatDetailScreen(it.chatId, state, store, nav) }
          entry<Compare> { CompareScreen(it.prompt, state, store, nav) }
          entry<AgentDetail> { AgentDetailScreen(it.agentId, state, store, nav) }
          entry<RunDetail> { RunDetailScreen(it.runId, state, store, nav) }
          entry<Approvals> { ApprovalsScreen(state, store, nav) }
          entry<AutomationDetail> { AutomationDetailScreen(it.automationId, state, store, nav) }
          entry<NewAutomation> { NewAutomationScreen(it.request, store, nav) }
          entry<ImportChats> { ImportScreen(state, store, nav) }
          entry<ApiKeys> { ApiKeysScreen(state, store, nav) }
          entry<AddKey> { AddKeyScreen(it.provider, store, nav) }
          entry<Usage> { UsageScreen(state, store, nav) }
          entry<Account> { AccountScreen(store, nav) }
        },
    )

    if (showTabs) {
      NavigationBar {
        tabItems.forEach { item ->
          NavigationBarItem(
            selected = current == item.key,
            onClick = { nav.switchTab(item.key) },
            icon = { Icon(item.icon, contentDescription = null) },
            label = { Text(item.label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) },
          )
        }
      }
    }
  }
}
