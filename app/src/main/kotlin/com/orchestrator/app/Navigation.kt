package com.orchestrator.app

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.orchestrator.app.data.account.AccountController
import com.orchestrator.app.data.account.ApiAccountGateway
import com.orchestrator.app.data.account.CredentialManagerGoogleAuth
import com.orchestrator.app.data.account.KeystoreTokenStore
import com.orchestrator.app.data.account.PreviewGateway
import com.orchestrator.app.data.account.createClients
import com.orchestrator.app.data.agent.AgentsController
import com.orchestrator.app.data.agent.ApiAgentGateway
import com.orchestrator.app.data.agent.PreviewAgentGateway
import com.orchestrator.app.data.automation.ApiAutomationGateway
import com.orchestrator.app.data.automation.AutomationsController
import com.orchestrator.app.data.automation.PreviewAutomationGateway
import com.orchestrator.app.data.chat.ApiChatGateway
import com.orchestrator.app.data.chat.ChatController
import com.orchestrator.app.data.chat.LibraryController
import com.orchestrator.app.data.chat.PreviewChatGateway
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.ui.agents.AddToolServerScreen
import com.orchestrator.app.ui.agents.AgentDetailScreen
import com.orchestrator.app.ui.agents.AgentsScreen
import com.orchestrator.app.ui.agents.ApprovalsScreen
import com.orchestrator.app.ui.agents.EditAgentScreen
import com.orchestrator.app.ui.agents.RunDetailScreen
import com.orchestrator.app.ui.agents.ToolServersScreen
import com.orchestrator.app.ui.automations.AutomationDetailScreen
import com.orchestrator.app.ui.automations.AutomationsScreen
import com.orchestrator.app.ui.automations.EditAutomationScreen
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

private const val APPROVALS_CHECK_MILLIS = 60_000L

/** Keeps the session and the sample data alive across screen rotation. */
class AppViewModel(application: Application) : AndroidViewModel(application) {
  val store = MockStore(viewModelScope)
  private val tokens = KeystoreTokenStore(application)
  private val clients = createClients(BuildConfig.API_BASE_URL, tokens)
  private val apiChats = ApiChatGateway(clients.chat, clients.streamer, tokens, clients.uploads)
  private val previewChats = PreviewChatGateway { provider -> store.state.value.usableKey(provider) != null }
  private val apiAgents = ApiAgentGateway(clients.agents, tokens)
  private val previewAgents = PreviewAgentGateway { provider -> store.state.value.usableKey(provider) != null }
  private val apiAutomations = ApiAutomationGateway(clients.automations, tokens, BuildConfig.API_BASE_URL)
  private val previewAutomations = PreviewAutomationGateway(previewAgents)
  val account =
    AccountController(
      gateway = ApiAccountGateway(clients.account, tokens),
      previewGateway = PreviewGateway(store),
      google = CredentialManagerGoogleAuth(BuildConfig.GOOGLE_WEB_CLIENT_ID),
      scope = viewModelScope,
      startSignedIn = tokens.load() != null,
      onRealKeys = store::setKeys,
    )
  val chats =
    ChatController(
      gateway = { if (account.state.value.preview) previewChats else apiChats },
      scope = viewModelScope,
      onSessionEnded = account::sessionEnded,
    )
  val library =
    LibraryController(
      gateway = { if (account.state.value.preview) previewChats else apiChats },
      scope = viewModelScope,
      onSessionEnded = account::sessionEnded,
    )

  val agents =
    AgentsController(
      gateway = { if (account.state.value.preview) previewAgents else apiAgents },
      scope = viewModelScope,
      onSessionEnded = account::sessionEnded,
    )

  val automations =
    AutomationsController(
      gateway = { if (account.state.value.preview) previewAutomations else apiAutomations },
      scope = viewModelScope,
      onSessionEnded = account::sessionEnded,
    )

  private val connectivity = application.getSystemService(ConnectivityManager::class.java)
  private val networkCallback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) = reportConnection(online = true)

      override fun onLost(network: Network) = reportConnection(online = false)
    }

  init {
    reportConnection(connectivity.activeNetwork != null)
    connectivity.registerDefaultNetworkCallback(networkCallback)
    // Saving or deleting a key changes which models can be used.
    viewModelScope.launch {
      account.state.map { it.signedIn to it.keys }.distinctUntilChanged().collect { (signedIn, _) ->
        if (signedIn) chats.loadModels(force = true)
      }
    }
    // The bell on every tab shows approvals waiting. There are no push notifications yet, so they
    // are checked now and then while the app is open.
    viewModelScope.launch {
      account.state.map { it.signedIn }.distinctUntilChanged().collectLatest { signedIn ->
        while (signedIn) {
          agents.refreshApprovals()
          delay(APPROVALS_CHECK_MILLIS)
        }
      }
    }
  }

  /** In the preview, the offline switch in Settings decides instead. */
  private fun reportConnection(online: Boolean) {
    if (!account.state.value.preview) store.setOffline(!online)
  }

  fun startPreview() {
    store.setOffline(false)
    account.startPreview()
  }

  fun resetSampleData() {
    store.reset()
    chats.reset()
    library.reset()
    agents.reset()
    previewAgents.reset()
    automations.reset()
    previewAutomations.reset()
    reportConnection(connectivity.activeNetwork != null)
  }

  override fun onCleared() = connectivity.unregisterNetworkCallback(networkCallback)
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
fun MainNavigation(viewModel: AppViewModel = viewModel()) {
  val controller = viewModel.account
  val account by controller.state.collectAsStateWithLifecycle()
  val start: NavKey = if (account.signedIn) Chats else SignIn
  val backStack = rememberNavBackStack(start)
  val nav = remember(backStack) { AppNavigator(backStack) }
  val store = viewModel.store
  val state by store.state.collectAsStateWithLifecycle()
  val chatState by viewModel.chats.state.collectAsStateWithLifecycle()
  val libraryState by viewModel.library.state.collectAsStateWithLifecycle()
  val agentsState by viewModel.agents.state.collectAsStateWithLifecycle()
  val automationsState by viewModel.automations.state.collectAsStateWithLifecycle()
  val approvalsWaiting = agentsState.approvals.size
  // Drafting an automation uses the first provider with a key, and its default model.
  val drafter = chatState.models.usable.firstOrNull()?.let { models -> models.defaultModel?.let { models.provider to it } }
  val current = backStack.lastOrNull()
  val showTabs = current in MainTabs

  // The session can end from anywhere, such as when a refresh is refused.
  LaunchedEffect(account.signedIn) {
    val top = backStack.lastOrNull()
    if (account.signedIn && top == SignIn) {
      nav.switchTab(Chats)
    } else if (!account.signedIn && top != SignIn) {
      viewModel.resetSampleData()
      nav.signedOut()
    }
  }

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
          entry<SignIn> {
            SignInScreen(
              notice = account.signInNotice,
              googleAvailable = controller.google.available,
              previewAvailable = BuildConfig.DEBUG,
              onSignIn = controller::signIn,
              onPreview = viewModel::startPreview,
            )
          }
          entry<Chats> { ChatsScreen(chatState, viewModel.chats, approvalsWaiting, nav) }
          entry<Agents> { AgentsScreen(agentsState, viewModel.agents, nav) }
          entry<Automations> { AutomationsScreen(automationsState, viewModel.automations, approvalsWaiting, nav) }
          entry<Library> { LibraryScreen(libraryState, viewModel.library, viewModel.chats, approvalsWaiting, nav) }
          entry<Settings> { SettingsScreen(state, store, account, approvalsWaiting, nav) }
          entry<ChatDetail> { ChatDetailScreen(it.chatId, chatState, viewModel.chats, nav) }
          entry<NewChat> { ChatDetailScreen(null, chatState, viewModel.chats, nav) }
          entry<Compare> { CompareScreen(it.prompt, chatState, viewModel.chats, nav) }
          entry<AgentDetail> { AgentDetailScreen(it.agentId, agentsState, viewModel.agents, nav) }
          entry<EditAgent> {
            EditAgentScreen(it.agentId, agentsState, viewModel.agents, chatState.models::forProvider, nav)
          }
          entry<RunDetail> { RunDetailScreen(it.runId, agentsState, viewModel.agents, nav) }
          entry<Approvals> { ApprovalsScreen(agentsState, viewModel.agents, nav) }
          entry<ToolServers> { ToolServersScreen(agentsState, viewModel.agents, nav) }
          entry<AddToolServer> { AddToolServerScreen(agentsState, viewModel.agents, nav) }
          entry<AutomationDetail> { AutomationDetailScreen(it.automationId, automationsState, viewModel.automations, nav) }
          entry<NewAutomation> {
            LaunchedEffect(Unit) { viewModel.agents.refresh() }
            EditAutomationScreen(null, it.request, automationsState, viewModel.automations, agentsState.agents, drafter, nav)
          }
          entry<EditAutomation> {
            LaunchedEffect(Unit) { viewModel.agents.refresh() }
            EditAutomationScreen(it.automationId, "", automationsState, viewModel.automations, agentsState.agents, drafter, nav)
          }
          entry<ImportChats> { ImportScreen(libraryState, viewModel.library, state.offline, account.preview, nav) }
          entry<ApiKeys> { ApiKeysScreen(account, controller, nav) }
          entry<AddKey> { AddKeyScreen(it.provider, account.preview, controller, nav) }
          entry<Usage> { UsageScreen(state, store, nav) }
          entry<Account> { AccountScreen(account, controller, nav) }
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
