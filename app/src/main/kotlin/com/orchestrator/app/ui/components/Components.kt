package com.orchestrator.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.data.mock.StepKind
import com.orchestrator.app.ui.theme.color

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScaffold(
  title: String,
  onBack: (() -> Unit)? = null,
  actions: @Composable RowScope.() -> Unit = {},
  floatingActionButton: @Composable () -> Unit = {},
  bottomBar: @Composable () -> Unit = {},
  titleContent: (@Composable () -> Unit)? = null,
  content: @Composable (PaddingValues) -> Unit,
) {
  Scaffold(
    topBar = {
      TopAppBar(
        title = { if (titleContent != null) titleContent() else Text(title, maxLines = 1) },
        navigationIcon = {
          if (onBack != null) {
            IconButton(onClick = onBack) {
              Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
            }
          }
        },
        actions = actions,
      )
    },
    floatingActionButton = floatingActionButton,
    bottomBar = bottomBar,
    content = content,
  )
}

/** Bell shown on the main tabs, so an approval is never more than one tap away. */
@Composable
fun ApprovalsBell(count: Int, onClick: () -> Unit) {
  val label = if (count == 0) "Approvals, none waiting" else "Approvals, $count waiting"
  IconButton(onClick = onClick) {
    BadgedBox(badge = { if (count > 0) Badge { Text("$count") } }) {
      Icon(Icons.Outlined.NotificationsNone, contentDescription = label)
    }
  }
}

@Composable
fun ProviderBadge(provider: Provider, size: Dp = 40.dp) {
  Box(
    modifier = Modifier.size(size).background(provider.color, CircleShape),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      provider.initial,
      color = Color.White,
      fontWeight = FontWeight.Bold,
      style = if (size < 32.dp) MaterialTheme.typography.labelSmall else MaterialTheme.typography.titleSmall,
    )
  }
}

enum class PillTone { GOOD, WAITING, BAD, NEUTRAL }

@Composable
fun StatusPill(text: String, tone: PillTone) {
  val colors = MaterialTheme.colorScheme
  val (container, content) =
    when (tone) {
      PillTone.GOOD -> colors.secondaryContainer to colors.onSecondaryContainer
      PillTone.WAITING -> colors.tertiaryContainer to colors.onTertiaryContainer
      PillTone.BAD -> colors.errorContainer to colors.onErrorContainer
      PillTone.NEUTRAL -> colors.surfaceContainerHigh to colors.onSurfaceVariant
    }
  Surface(color = container, contentColor = content, shape = RoundedCornerShape(8.dp)) {
    Text(
      text,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
      style = MaterialTheme.typography.labelSmall,
    )
  }
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
  Text(
    text,
    modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 6.dp),
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
  )
}

@Composable
fun EmptyState(icon: ImageVector, title: String, body: String, modifier: Modifier = Modifier) {
  Column(
    modifier = modifier.fillMaxSize().padding(32.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(40.dp))
    Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    Text(
      body,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
  }
}

/** Marks the parts of the mock-up that a real version would do differently. */
@Composable
fun SampleNotice(text: String, modifier: Modifier = Modifier) {
  Surface(
    modifier = modifier,
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
    shape = RoundedCornerShape(12.dp),
  ) {
    Text(
      text,
      modifier = Modifier.padding(12.dp),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
fun StepKindIcon(kind: StepKind, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
  val icon =
    when (kind) {
      StepKind.TRIGGER -> Icons.Outlined.AccountTree
      StepKind.AI -> Icons.Outlined.AutoAwesome
      StepKind.TOOL -> Icons.Outlined.Build
      StepKind.CONDITION -> Icons.AutoMirrored.Outlined.CallSplit
      StepKind.APPROVAL -> Icons.Outlined.PanTool
    }
  Icon(icon, contentDescription = kind.label, tint = tint, modifier = Modifier.size(20.dp))
}

/** Shown when a saved screen points at something that no longer exists. */
@Composable
fun MissingItem(title: String, onBack: () -> Unit) {
  AppScaffold(title = title, onBack = onBack) { padding ->
    EmptyState(
      Icons.Outlined.AutoAwesome,
      "This is no longer here",
      "Sample items you added disappear when the app restarts.",
      Modifier.padding(padding),
    )
  }
}

@Composable
fun LabelledRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
  Row(
    modifier = modifier,
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    content = content,
  )
}
