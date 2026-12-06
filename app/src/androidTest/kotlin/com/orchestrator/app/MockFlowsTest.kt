package com.orchestrator.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.orchestrator.app.ui.theme.OrchestratorTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val WAIT_MS = 10_000L

/** Walks the main journeys through the real screens, on sample data. */
class MockFlowsTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  @Before
  fun signIn() {
    rule.setContent { OrchestratorTheme { MainNavigation() } }
    rule.onNodeWithText("Preview with sample data").performClick()
    waitForText("New chat")
  }

  private fun waitForText(text: String) =
    rule.waitUntil(WAIT_MS) {
      rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

  private fun openTab(name: String) = rule.onNodeWithText(name).performClick()

  @Test
  fun everyTabOpens() {
    listOf(
        "Automations" to "Morning news brief",
        "Agents" to "Research assistant",
        "Library" to "No imported chats",
        "Settings" to "API keys",
      )
      .forEach { (tab, content) ->
        openTab(tab)
        waitForText(content)
        rule.onNodeWithText(content).assertIsDisplayed()
      }
  }

  @Test
  fun sendingAMessageShowsASampleReply() {
    rule.onNodeWithText("New chat").performClick()
    waitForText("Message")
    rule.onNodeWithText("Message").performTextInput("Any tips?")
    rule.onNodeWithContentDescription("Send").performClick()
    waitForText("sample reply")
    rule.waitUntil(WAIT_MS) {
      rule.onAllNodes(hasContentDescription("Regenerate reply")).fetchSemanticsNodes().isNotEmpty()
    }
    // The new chat is saved, titled with its first message.
    rule.onNodeWithContentDescription("Back").performClick()
    waitForText("Any tips?")
  }

  @Test
  fun approvingFromTheInboxClearsIt() {
    rule.waitUntil(WAIT_MS) {
      rule.onAllNodes(hasContentDescription("Approvals, 1 waiting")).fetchSemanticsNodes().isNotEmpty()
    }
    rule.onNode(hasContentDescription("Approvals, 1 waiting")).performClick()
    waitForText("Approve")
    rule.onNodeWithText("Approve").performClick()
    waitForText("Nothing needs you right now")
  }

  @Test
  fun anAgentAsksBeforeUsingAToolThenAnswers() {
    openTab("Agents")
    waitForText("Inbox helper")
    rule.onNodeWithText("Inbox helper").performClick()
    waitForText("What should it work on?")
    rule.onNodeWithText("What should it work on?").performTextInput("Plan my week")
    rule.onNodeWithText("Start").performClick()
    waitForText("It wants to use this tool")
    rule.onNodeWithText("Approve").performClick()
    waitForText("sample answer")
  }

  @Test
  fun aRejectedKeyShowsAnErrorAndAGoodKeyIsSaved() {
    openTab("Settings")
    waitForText("API keys")
    rule.onNodeWithText("API keys").performClick()
    waitForText("Add key")
    rule.onNodeWithText("Add key").performClick()

    waitForText("Add your Gemini key")
    rule.onNodeWithText("API key").performTextInput("bad-key-1234567890")
    rule.onNodeWithText("Check and save").performClick()
    waitForText("Gemini rejected this key")

    rule.onNode(hasSetTextAction()).performTextReplacement("a-working-key-EFGH")
    rule.onNodeWithText("Check and save").performClick()
    waitForText("•••• EFGH")
  }

  @Test
  fun searchFindsAChatByTheStartOfAWord() {
    rule.onNodeWithText("New chat").performClick()
    waitForText("Message")
    rule.onNodeWithText("Message").performTextInput("Tomatoes for a small balcony?")
    rule.onNodeWithContentDescription("Send").performClick()
    waitForText("sample reply")
    rule.onNodeWithContentDescription("Back").performClick()

    openTab("Library")
    waitForText("Search all your chats")
    rule.onNodeWithText("Search all your chats").performTextInput("balc")
    waitForText("Tomatoes for a small balcony?")
  }

  @Test
  fun signingOutReturnsToSignIn() {
    openTab("Settings")
    waitForText("Account")
    rule.onNodeWithText("Account").performClick()
    waitForText("Sign out")
    rule.onNodeWithText("Sign out").performClick()
    waitForText("Continue with Google")
  }
}
