package dev.trooped.tvquickbars.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.trooped.tvquickbars.R

/**
 * Pure Compose screen displaying kjm Quickbars Plus status on community/sideloaded TV builds.
 */
class UpgradeActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val surfaceColor = colorResource(id = R.color.md_theme_surface)
            val surfaceContainer = colorResource(id = R.color.md_theme_surfaceContainer)
            val onSurface = colorResource(id = R.color.md_theme_onSurface)
            val onSurfaceVar = colorResource(id = R.color.md_theme_onSurfaceVariant)
            val primary = colorResource(id = R.color.md_theme_primary)
            val primaryContainer = colorResource(id = R.color.md_theme_primaryContainer)
            val onPrimaryContainer = colorResource(id = R.color.md_theme_onPrimaryContainer)
            val outline = colorResource(id = R.color.md_theme_outline)

            val closeFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                runCatching { closeFocus.requestFocus() }
            }

            MaterialTheme(
                colorScheme = MaterialTheme.colorScheme.copy(
                    surface = surfaceColor,
                    background = surfaceColor,
                    onSurface = onSurface,
                    onSurfaceVariant = onSurfaceVar,
                    primary = primary,
                    primaryContainer = primaryContainer,
                    onPrimaryContainer = onPrimaryContainer,
                    surfaceContainer = surfaceContainer,
                    outline = outline
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = surfaceColor) {
                    Box(modifier = Modifier.fillMaxSize().padding(32.dp)) {
                        var iconFocused by remember { mutableStateOf(false) }
                        IconButton(
                            onClick = { finish() },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .onFocusChanged { iconFocused = it.isFocused }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close",
                                tint = if (iconFocused) primary else onSurface
                            )
                        }

                        Card(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .widthIn(max = 560.dp)
                                .fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = surfaceContainer),
                            border = BorderStroke(1.dp, outline.copy(alpha = 0.4f)),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.StarOutline,
                                    contentDescription = null,
                                    tint = primary,
                                    modifier = Modifier.size(56.dp)
                                )
                                Text(
                                    text = "kjm Quickbars Plus — Unlocked",
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = onSurface,
                                    textAlign = TextAlign.Center
                                )
                                Text(
                                    text = "All premium features are active in this build",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = onSurfaceVar,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(6.dp))
                                listOf(
                                    "Unlimited kjm Quickbars & Trigger Keys",
                                    "Custom QuickBar grid layouts & multi-PiP slots",
                                    "Remote Home Assistant control, snapshots & OTA updates"
                                ).forEach { item ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = null,
                                            tint = primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = item,
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = onSurface
                                        )
                                    }
                                }
                                Spacer(Modifier.height(10.dp))
                                var btnFocused by remember { mutableStateOf(false) }
                                Button(
                                    onClick = { finish() },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(closeFocus)
                                        .onFocusChanged { btnFocused = it.isFocused },
                                    border = if (btnFocused) BorderStroke(2.dp, primary) else null,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = primaryContainer,
                                        contentColor = onPrimaryContainer
                                    ),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Text("Back to Settings", modifier = Modifier.padding(vertical = 4.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
