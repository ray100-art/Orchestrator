package com.orchestrator.app.ui.signin

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.orchestrator.app.ui.components.InlineMessage
import com.orchestrator.app.ui.components.LoadingButton
import com.orchestrator.app.ui.components.MessageTone
import kotlinx.coroutines.launch

@Composable
fun SignInScreen(
  notice: String?,
  googleAvailable: Boolean,
  previewAvailable: Boolean,
  onSignIn: suspend (Context) -> String?,
  onPreview: () -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var signingIn by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }

  // Scrolls, so nothing is cut off with large text or a short screen.
  Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
    Column(
      modifier =
        Modifier.widthIn(max = 480.dp)
          .fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 24.dp, vertical = 32.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.size(88.dp),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(Icons.Outlined.AccountTree, contentDescription = null, modifier = Modifier.size(44.dp))
        }
      }
      Spacer(Modifier.height(24.dp))
      Text(
        "Orchestrator",
        style = MaterialTheme.typography.headlineLarge,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.semantics { heading() },
      )
      Spacer(Modifier.height(8.dp))
      Text(
        "All your AI chats, agents and automations in one place.",
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      Spacer(Modifier.height(32.dp))

      Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ValuePoint(
          Icons.Outlined.Key,
          "Your own API keys",
          "Claude, ChatGPT, Gemini, Groq, OpenRouter, DeepSeek, Mistral and Grok. Some have free tiers.",
        )
        ValuePoint(Icons.Outlined.Lock, "Keys stay protected", "Stored encrypted on the server and never shown again.")
        ValuePoint(Icons.Outlined.AutoAwesome, "Everything together", "Compare models, run agents and automate work.")
      }
      Spacer(Modifier.height(32.dp))

      (error ?: notice)?.let {
        InlineMessage(it, if (error != null) MessageTone.ERROR else MessageTone.INFO)
        Spacer(Modifier.height(16.dp))
      }
      LoadingButton(
        text = "Continue with Google",
        busyText = "Signing in…",
        busy = signingIn,
        enabled = googleAvailable,
        onClick = {
          signingIn = true
          error = null
          scope.launch {
            error = onSignIn(context)
            signingIn = false
          }
        },
      )
      if (!googleAvailable) {
        Spacer(Modifier.height(8.dp))
        Text(
          "Sign-in isn't available in this version of the app yet.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
        )
      }
      if (previewAvailable) {
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onPreview, enabled = !signingIn) { Text("Preview with sample data") }
      }
      Spacer(Modifier.height(16.dp))
      Text(
        "Signing in shares your name and email address with Orchestrator.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
    }
  }
}

@Composable
private fun ValuePoint(icon: ImageVector, title: String, body: String) {
  Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
    Box(
      Modifier.size(36.dp).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(10.dp)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        icon,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.size(20.dp),
      )
    }
    Column(Modifier.weight(1f)) {
      Text(title, style = MaterialTheme.typography.titleSmall)
      Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}
