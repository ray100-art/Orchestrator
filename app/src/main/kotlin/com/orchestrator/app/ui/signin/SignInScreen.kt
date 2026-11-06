package com.orchestrator.app.ui.signin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.orchestrator.app.ui.components.SampleNotice
import kotlinx.coroutines.delay

@Composable
fun SignInScreen(onSignedIn: () -> Unit) {
  var signingIn by remember { mutableStateOf(false) }

  LaunchedEffect(signingIn) {
    if (signingIn) {
      delay(700)
      onSignedIn()
    }
  }

  Column(
    modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    Icon(
      Icons.Outlined.AccountTree,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.primary,
      modifier = Modifier.size(64.dp),
    )
    Spacer(Modifier.height(16.dp))
    Text("Orchestrator", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
    Text(
      "All your AI chats, agents and automations in one place, using your own API keys.",
      style = MaterialTheme.typography.bodyLarge,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(40.dp))
    Button(
      onClick = { signingIn = true },
      enabled = !signingIn,
      modifier = Modifier.fillMaxWidth().height(52.dp),
    ) {
      if (signingIn) {
        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
      } else {
        Text("Continue with Google")
      }
    }
    Spacer(Modifier.height(24.dp))
    SampleNotice(
      "This is a preview with sample data. It doesn't really sign in, and nothing leaves this phone.",
      Modifier.fillMaxWidth(),
    )
  }
}
