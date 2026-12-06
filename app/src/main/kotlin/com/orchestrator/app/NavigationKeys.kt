package com.orchestrator.app

import androidx.navigation3.runtime.NavKey
import com.orchestrator.app.data.mock.Provider
import kotlinx.serialization.Serializable

@Serializable data object SignIn : NavKey

// Main tabs
@Serializable data object Chats : NavKey

@Serializable data object Agents : NavKey

@Serializable data object Automations : NavKey

@Serializable data object Library : NavKey

@Serializable data object Settings : NavKey

// Chats
@Serializable data class ChatDetail(val chatId: String) : NavKey

/** A chat that isn't saved until its first message is sent. */
@Serializable data object NewChat : NavKey

@Serializable data class Compare(val prompt: String = "") : NavKey

// Agents
@Serializable data class AgentDetail(val agentId: String) : NavKey

@Serializable data class RunDetail(val runId: String) : NavKey

@Serializable data object Approvals : NavKey

/** A new agent when [agentId] is null, otherwise that agent. */
@Serializable data class EditAgent(val agentId: String? = null) : NavKey

@Serializable data object ToolServers : NavKey

@Serializable data object AddToolServer : NavKey

// Automations
@Serializable data class AutomationDetail(val automationId: String) : NavKey

@Serializable data class NewAutomation(val request: String = "") : NavKey

@Serializable data class EditAutomation(val automationId: String) : NavKey

// Library
@Serializable data object ImportChats : NavKey


// Settings
@Serializable data object ApiKeys : NavKey

@Serializable data class AddKey(val provider: Provider) : NavKey

@Serializable data object Usage : NavKey

@Serializable data object Account : NavKey

val MainTabs: List<NavKey> = listOf(Chats, Agents, Automations, Library, Settings)
