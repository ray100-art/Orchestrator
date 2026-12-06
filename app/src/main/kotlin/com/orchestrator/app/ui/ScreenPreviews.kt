package com.orchestrator.app.ui

import android.content.Context
import com.orchestrator.app.data.account.AccountController
import com.orchestrator.app.data.account.AccountState
import com.orchestrator.app.data.account.GoogleAuth
import com.orchestrator.app.data.account.GoogleAuthResult
import com.orchestrator.app.data.account.PreviewGateway
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.tooling.preview.Preview
import androidx.navigation3.runtime.NavKey
import com.orchestrator.app.AppNavigator
import com.orchestrator.app.data.mock.MockState
import com.orchestrator.app.data.mock.MockStore
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.data.agent.AgentsController
import com.orchestrator.app.data.agent.AgentsState
import com.orchestrator.app.data.agent.PreviewAgentGateway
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
import com.orchestrator.app.data.automation.AutomationsController
import com.orchestrator.app.data.automation.AutomationsState
import com.orchestrator.app.data.automation.PreviewAutomationGateway
import com.orchestrator.app.data.chat.ChatController
import com.orchestrator.app.data.chat.LibraryController
import com.orchestrator.app.data.chat.LibraryState
import com.orchestrator.app.data.chat.ChatsState
import com.orchestrator.app.data.chat.PreviewChatGateway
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
import com.orchestrator.app.ui.theme.OrchestratorTheme

/** Gives a preview the sample data and a navigator that goes nowhere. */
@Composable
private fun PreviewHost(content: @Composable (MockState, MockStore, AppNavigator) -> Unit) {
  val scope = rememberCoroutineScope()
  val store = remember { MockStore(scope) }
  val nav = remember { AppNavigator(mutableListOf<NavKey>()) }
  val state by store.state.collectAsState()
  OrchestratorTheme { content(state, store, nav) }
}

/** Gives a preview chats on sample data, with keys for every provider. */
@Composable
private fun ChatPreviewHost(content: @Composable (ChatsState, ChatController, AppNavigator) -> Unit) {
  val scope = rememberCoroutineScope()
  val nav = remember { AppNavigator(mutableListOf<NavKey>()) }
  val controller = remember {
    val gateway = PreviewChatGateway { true }
    ChatController({ gateway }, scope).apply {
      loadModels()
      loadChats()
    }
  }
  val state by controller.state.collectAsState()
  OrchestratorTheme { content(state, controller, nav) }
}

/** Gives a preview the Library on chats kept in memory. */
@Composable
private fun LibraryPreviewHost(
  content: @Composable (LibraryState, LibraryController, ChatController, AppNavigator) -> Unit
) {
  val scope = rememberCoroutineScope()
  val nav = remember { AppNavigator(mutableListOf<NavKey>()) }
  val gateway = remember { PreviewChatGateway { true } }
  val chats = remember { ChatController({ gateway }, scope) }
  val library = remember { LibraryController({ gateway }, scope, onSessionEnded = {}) }
  val state by library.state.collectAsState()
  OrchestratorTheme { content(state, library, chats, nav) }
}

/** Gives a preview the sample agents, kept in memory. */
@Composable
private fun AgentsPreviewHost(content: @Composable (AgentsState, AgentsController, AppNavigator) -> Unit) {
  val scope = rememberCoroutineScope()
  val nav = remember { AppNavigator(mutableListOf<NavKey>()) }
  val controller = remember {
    val gateway = PreviewAgentGateway { true }
    AgentsController({ gateway }, scope, onSessionEnded = {}).apply { refresh() }
  }
  val state by controller.state.collectAsState()
  OrchestratorTheme { content(state, controller, nav) }
}

/** Gives a preview the sample automations, with the sample agents for their runs. */
@Composable
private fun AutomationsPreviewHost(
  content: @Composable (AutomationsState, AutomationsController, List<com.orchestrator.app.data.agent.AgentInfo>, AppNavigator) -> Unit
) {
  val scope = rememberCoroutineScope()
  val nav = remember { AppNavigator(mutableListOf<NavKey>()) }
  val agents = remember { PreviewAgentGateway { true } }
  val controller = remember {
    val gateway = PreviewAutomationGateway(agents)
    AutomationsController({ gateway }, scope, onSessionEnded = {}).apply { refresh() }
  }
  val agentsController = remember { AgentsController({ agents }, scope, onSessionEnded = {}).apply { refresh() } }
  val state by controller.state.collectAsState()
  val agentsState by agentsController.state.collectAsState()
  OrchestratorTheme { content(state, controller, agentsState.agents, nav) }
}

private object NoGoogle : GoogleAuth {
  override val available = false

  override suspend fun idToken(context: Context) = GoogleAuthResult.Cancelled
}

/** Gives a preview an account on sample data. */
@Composable
private fun AccountPreviewHost(content: @Composable (AccountState, AccountController, AppNavigator) -> Unit) {
  val scope = rememberCoroutineScope()
  val nav = remember { AppNavigator(mutableListOf<NavKey>()) }
  val controller = remember {
    val gateway = PreviewGateway(MockStore(scope))
    AccountController(gateway, gateway, NoGoogle, scope, startSignedIn = false).apply { startPreview() }
  }
  val account by controller.state.collectAsState()
  OrchestratorTheme { content(account, controller, nav) }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun SignInPreview() = OrchestratorTheme {
  SignInScreen(
    notice = null,
    googleAvailable = true,
    previewAvailable = true,
    onSignIn = { null },
    onPreview = {},
  )
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ChatsPreview() = ChatPreviewHost { state, controller, nav -> ChatsScreen(state, controller, 1, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ChatDetailPreview() = ChatPreviewHost { state, controller, nav -> ChatDetailScreen(null, state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ComparePreview() =
  ChatPreviewHost { state, controller, nav -> CompareScreen("Which oven should I buy?", state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AgentsPreview() = AgentsPreviewHost { state, controller, nav -> AgentsScreen(state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AgentDetailPreview() =
  AgentsPreviewHost { state, controller, nav -> AgentDetailScreen("agent-research", state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun EditAgentPreview() =
  AgentsPreviewHost { state, controller, nav -> EditAgentScreen("agent-research", state, controller, { null }, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun RunDetailPreview() =
  AgentsPreviewHost { state, controller, nav -> RunDetailScreen("run-waiting", state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ApprovalsPreview() = AgentsPreviewHost { state, controller, nav -> ApprovalsScreen(state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ToolServersPreview() =
  AgentsPreviewHost { state, controller, nav -> ToolServersScreen(state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AddToolServerPreview() =
  AgentsPreviewHost { state, controller, nav -> AddToolServerScreen(state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AutomationsPreview() =
  AutomationsPreviewHost { state, controller, _, nav -> AutomationsScreen(state, controller, 1, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AutomationDetailPreview() =
  AutomationsPreviewHost { state, controller, _, nav -> AutomationDetailScreen("automation-news", state, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun NewAutomationPreview() =
  AutomationsPreviewHost { state, controller, agents, nav ->
    EditAutomationScreen(null, "Every morning, send me a summary", state, controller, agents, Provider.CLAUDE to "sample", nav)
  }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun LibraryPreview() = LibraryPreviewHost { state, library, chats, nav -> LibraryScreen(state, library, chats, 1, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ImportPreview() =
  LibraryPreviewHost { state, library, _, nav -> ImportScreen(state, library, offline = false, preview = true, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun SettingsPreview() = PreviewHost { state, store, nav ->
  val account =
    AccountState(
      signedIn = true,
      preview = true,
      user = com.orchestrator.app.data.account.AccountUser("Sample Person", "sample@example.com"),
      keys = state.keys,
    )
  SettingsScreen(state, store, account, 1, nav)
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ApiKeysPreview() = AccountPreviewHost { account, controller, nav -> ApiKeysScreen(account, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AddKeyPreview() = AccountPreviewHost { _, controller, nav -> AddKeyScreen(Provider.GEMINI, preview = true, controller, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun UsagePreview() = PreviewHost { state, store, nav -> UsageScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AccountPreview() = AccountPreviewHost { account, controller, nav -> AccountScreen(account, controller, nav) }

@Preview(showBackground = true, showSystemUi = true, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ChatsDarkPreview() = ChatPreviewHost { state, controller, nav -> ChatsScreen(state, controller, 1, nav) }
