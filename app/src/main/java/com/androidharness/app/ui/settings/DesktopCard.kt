package com.androidharness.app.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.desktop.DesktopState
import com.androidharness.app.desktop.LinuxDesktop
import kotlinx.coroutines.launch

/**
 * A complete desktop for the agent: XFCE, a real browser, files and commands,
 * all inside the Alpine sandbox and reachable as a noVNC page on localhost.
 */
@Composable
internal fun DesktopCard(container: AppContainer) {
    val state by container.desktop.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var error by remember { mutableStateOf("") }

    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "Linux desktop",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp),
        )
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("A whole computer for the agent", style = MaterialTheme.typography.titleMedium)
                Text(
                    "XFCE desktop with a terminal, a file manager and Firefox, running inside an Alpine " +
                        "sandbox in /data/local/tmp. The screen is served as a web page on this phone, so you " +
                        "can watch what the agent is doing and take over with a finger when it hits a CAPTCHA " +
                        "or a login. It runs through Shizuku, because Android blocks an app's own process " +
                        "from starting an X server, and needs about 1.5 GB of free storage.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val status = when (val s = state) {
                    is DesktopState.Running -> "Running · http://127.0.0.1:${LinuxDesktop.PORT}"
                    is DesktopState.Ready -> "Installed · stopped"
                    is DesktopState.Installing -> s.step
                    is DesktopState.Failed -> "Failed: ${s.message}"
                    DesktopState.NotInstalled -> "Not installed"
                }
                Text(status, style = MaterialTheme.typography.labelLarge)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = state !is DesktopState.Installing,
                        onClick = {
                            scope.launch {
                                error = ""
                                val result = container.desktop.install()
                                if (result.isFailure) error = result.exceptionOrNull()?.message.orEmpty()
                            }
                        },
                    ) { Text(if (state is DesktopState.Ready || state is DesktopState.Running) "Repair" else "Install") }

                    OutlinedButton(
                        enabled = state is DesktopState.Ready || state is DesktopState.Running,
                        onClick = {
                            if (state is DesktopState.Running) container.desktop.stop() else {
                                scope.launch {
                                    container.desktop.start().onFailure { error = it.message ?: "Could not start the desktop." }
                                }
                            }
                        },
                    ) { Text(if (state is DesktopState.Running) "Stop" else "Start") }

                    OutlinedButton(
                        enabled = state is DesktopState.Running,
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(LinuxDesktop.URL)))
                            }.onFailure { error = "No browser available to open the desktop." }
                        },
                    ) { Text("Open") }
                }

                if (error.isNotBlank()) {
                    Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
