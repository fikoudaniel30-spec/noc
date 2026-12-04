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
import androidx.compose.material3.OutlinedButton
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
 * injected into the sandbox and the phone shell, redacted from tool output.
 * The list is unlimited — GitHub, NVIDIA, Hugging Face, anything.
 */
@Composable
internal fun SecretsCard(container: AppContainer) {
    var names by remember { mutableStateOf(container.secrets.names()) }
    var newName by remember { mutableStateOf("") }
    var newValue by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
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
                    "Values are encrypted with the Android Keystore, injected into every sandbox command and " +
                        "into the phone-side shell, then stripped from tool output. The agent sees the names " +
                        "only, so it can run `curl -H \"Authorization: Bearer \$MY_TOKEN\"` without ever " +
                        "knowing the token. Add as many as you want: GitHub, NVIDIA, Hugging Face, a database.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (names.isEmpty()) {
                    Text(
                        "No variable yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    names.forEachIndexed { index, name ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f)) {
                                Text(name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "••••••••  set",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = {
                                container.secrets.remove(name)
                                refresh()
                                status = "Removed $name."
                            }) { Text("Remove") }
                        }
                        if (index != names.lastIndex) HorizontalDivider()
                    }
                }

                if (!adding) {
                    OutlinedButton(
                        onClick = {
                            adding = true
                            newName = ""
                            newValue = ""
                            status = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("+  Add variable") }
                } else {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it.uppercase().filter { c -> c.isLetterOrDigit() || c == '_' } },
                        label = { Text("Name — e.g. GITHUB_TOKEN, NVIDIA_API_KEY, HF_TOKEN") },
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
                                    status = "Saved $newName — the agent can use it, not read it."
                                    newName = ""
                                    newValue = ""
                                    adding = false
                                }.onFailure { status = it.message ?: "Could not save the variable." }
                            },
                        ) { Text("Save") }
                        TextButton(onClick = {
                            adding = false
                            newName = ""
                            newValue = ""
                        }) { Text("Cancel") }
                    }
                }

                if (status.isNotBlank()) {
                    Text(
                        status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
