package com.androidharness.app.ui.settings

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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.sandbox.SandboxState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The sandbox lives with the other Linux-environment settings: it is the
 * counterpart of the app shell, except that nothing outside its own rootfs is
 * reachable from it.
 */
@Composable
internal fun SandboxCard(container: AppContainer) {
    val state by container.sandbox.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var command by remember { mutableStateOf("cat /etc/alpine-release && uname -m") }
    var output by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sizeText by remember { mutableStateOf("") }

    LaunchedEffect(state) {
        sizeText = if (state is SandboxState.Ready) {
            withContext(Dispatchers.IO) {
                val bytes = container.sandbox.diskUsageBytes()
                if (bytes > 0) " · %.1f MB on disk".format(bytes / 1_048_576.0) else ""
            }
        } else ""
    }

    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "Isolated Linux sandbox",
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
                Text("Alpine " + com.androidharness.app.sandbox.SandboxManager.ALPINE_VERSION, style = MaterialTheme.typography.titleMedium)
                Text(
                    "A separate Linux root filesystem, entered through PRoot. It cannot read /sdcard, " +
                        "your other apps or Android system paths — only /dev, /proc, /sys and the shared folder at " +
                        "sandbox/share are visible. Install packages inside it with apk; nothing leaks into the phone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val status = when (val s = state) {
                    is SandboxState.Ready -> "Ready · Alpine ${s.version}$sizeText"
                    is SandboxState.Installing -> s.step
                    is SandboxState.Failed -> "Failed: ${s.message}"
                    SandboxState.NotInstalled -> "Not installed"
                }
                Text(status, style = MaterialTheme.typography.labelLarge)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !busy && state !is SandboxState.Installing,
                        onClick = {
                            busy = true
                            scope.launch {
                                val result = container.sandbox.install()
                                if (result.isFailure) {
                                    output = result.exceptionOrNull()?.message ?: "Install failed."
                                }
                                busy = false
                            }
                        },
                    ) { Text(if (state is SandboxState.Ready) "Repair" else "Install") }

                    OutlinedButton(
                        enabled = !busy && state is SandboxState.Ready,
                        onClick = {
                            busy = true
                            scope.launch {
                                container.sandbox.reset()
                                output = "Sandbox removed. The shared folder was kept."
                                busy = false
                            }
                        },
                    ) { Text("Reset") }
                }

                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    label = { Text("Run a command in the sandbox") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = false,
                    maxLines = 4,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !busy && state is SandboxState.Ready && command.isNotBlank(),
                        onClick = {
                            busy = true
                            scope.launch {
                                val run = container.sandbox.exec(command, timeoutSeconds = 120)
                                output = buildString {
                                    appendLine("\$ $command")
                                    appendLine("exit ${run.exitCode} · %.1fs".format(run.seconds))
                                    append(run.stdout)
                                    if (run.stderr.isNotBlank()) appendLine().append(run.stderr)
                                }.trim()
                                busy = false
                            }
                        },
                    ) { Text(if (busy) "Working…" else "Run") }
                    if (output.isNotBlank()) {
                        TextButton(onClick = { output = "" }) { Text("Clear") }
                    }
                }

                if (output.isNotBlank()) {
                    Text(
                        output,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
