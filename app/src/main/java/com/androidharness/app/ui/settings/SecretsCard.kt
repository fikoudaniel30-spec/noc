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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.androidharness.app.AppContainer

/**
 * Secrets the agent can use but cannot read: stored encrypted, listed by name,
 * injected into every sandbox command, redacted from tool output.
 */
@Composable
internal fun SecretsCard(container: AppContainer) {
    var names by remember { mutableStateOf(container.secrets.names()) }
    var newName by remember { mutableStateOf("") }
    var newValue by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }

    fun refresh() {
        names = container.secrets.names()
    }

    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "Environment variables",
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
                Text("Secrets the agent can use, never read", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Values are encrypted with the Android Keystore, injected into every sandbox command " +
                        "as environment variables, and stripped from tool output. The agent sees the names " +
                        "only, so it can run `curl -H \"Authorization: Bearer \$MY_TOKEN\"` without ever " +
                        "knowing the token. They are injected into both the sandbox and the phone-side shell.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (names.isEmpty()) {
                    Text("No variable yet. Add as many as you need: tokens, API keys, hostnames.", style = MaterialTheme.typography.bodySmall)
                } else {
                    names.forEachIndexed { index, name ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                name,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "••••••",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = {
                                container.secrets.remove(name)
                                refresh()
                                status = "Removed $name."
                            }) { Text("Remove") }
                        }
                        if (index != names.lastIndex) HorizontalDivider()
                    }
                }

                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it.uppercase().filter { c -> c.isLetterOrDigit() || c == '_' } },
                    label = { Text("Name — any variable, e.g. OPENAI_API_KEY") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = newValue,
                    onValueChange = { newValue = it },
                    label = { Text("Value") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        enabled = newName.isNotBlank() && newValue.isNotBlank(),
                        onClick = {
                            runCatching {
                                container.secrets.put(newName, newValue)
                                refresh()
                                status = "Saved $newName. The agent can use it; it cannot read it."
                                newName = ""; newValue = ""
                            }.onFailure { status = it.message ?: "Could not save the variable." }
                        },
                    ) { Text("Save") }
                    if (status.isNotBlank()) {
                        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
