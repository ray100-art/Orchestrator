package com.orchestrator.app.ui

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

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun SignInPreview() = OrchestratorTheme { SignInScreen(onSignedIn = {}) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ChatsPreview() = PreviewHost { state, store, nav -> ChatsScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ChatDetailPreview() = PreviewHost { state, store, nav -> ChatDetailScreen("chat-launch", state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ComparePreview() = PreviewHost { state, store, nav -> CompareScreen("Which oven should I buy?", state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AgentsPreview() = PreviewHost { state, _, nav -> AgentsScreen(state, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AgentDetailPreview() = PreviewHost { state, store, nav -> AgentDetailScreen("agent-team", state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun RunDetailPreview() = PreviewHost { state, store, nav -> RunDetailScreen("run-email", state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ApprovalsPreview() = PreviewHost { state, store, nav -> ApprovalsScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AutomationsPreview() = PreviewHost { state, store, nav -> AutomationsScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AutomationDetailPreview() = PreviewHost { state, store, nav -> AutomationDetailScreen("auto-orders", state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun NewAutomationPreview() = PreviewHost { _, store, nav -> NewAutomationScreen("Every morning, send me a summary", store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun LibraryPreview() = PreviewHost { state, store, nav -> LibraryScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ImportPreview() = PreviewHost { state, store, nav -> ImportScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun SettingsPreview() = PreviewHost { state, store, nav -> SettingsScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun ApiKeysPreview() = PreviewHost { state, store, nav -> ApiKeysScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AddKeyPreview() = PreviewHost { _, store, nav -> AddKeyScreen(Provider.GEMINI, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun UsagePreview() = PreviewHost { state, store, nav -> UsageScreen(state, store, nav) }

@Preview(showBackground = true, showSystemUi = true)
@Composable
private fun AccountPreview() = PreviewHost { _, store, nav -> AccountScreen(store, nav) }

@Preview(showBackground = true, showSystemUi = true, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ChatsDarkPreview() = PreviewHost { state, store, nav -> ChatsScreen(state, store, nav) }
