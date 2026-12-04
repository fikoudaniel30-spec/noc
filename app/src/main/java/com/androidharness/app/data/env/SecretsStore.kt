package com.androidharness.app.data.env

import android.content.Context
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.GeneralSecurityException

/**
 * Secrets the agent may *use* but never *read*.
 *
 * Values live in EncryptedSharedPreferences (Android Keystore master key), are
 * listed by name only, and are injected into the sandbox process environment.
 * They are not part of the prompt and `SecretRedactor` strips them from tool
 * output, so a model that runs `env` gets `[redacted]` back.
 */
class SecretsStore(context: Context) {

    private val prefs = open(context)

    private fun open(context: Context): android.content.SharedPreferences = try {
        create(context)
    } catch (e: GeneralSecurityException) {
        // Keystore loss (restore onto another install) makes the file undecryptable.
        // Reset it once instead of crashing on every launch.
        Log.w(TAG, "Secret store is undecryptable; resetting", e)
        context.deleteSharedPreferences(PREFS)
        create(context)
    }

    private fun create(context: Context) = EncryptedSharedPreferences.create(
        context,
        PREFS,
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    /** Names only: never hand a value to the model or the UI list. */
    fun names(): List<String> = prefs.all.keys
        .filter { it.startsWith(KEY_PREFIX) }
        .map { it.removePrefix(KEY_PREFIX) }
        .sorted()

    fun get(name: String): String? = prefs.getString(KEY_PREFIX + name, null)

    fun put(name: String, value: String) {
        val clean = name.trim()
        require(clean.matches(NAME_PATTERN)) {
            "Name must look like an environment variable: A-Z, 0-9 and _, not starting with a digit."
        }
        check(prefs.edit().putString(KEY_PREFIX + clean, value).commit()) { "Could not save the secret." }
    }

    fun remove(name: String) {
        prefs.edit().remove(KEY_PREFIX + name).apply()
    }

    /** Everything to inject into a sandbox process, values included. */
    fun snapshot(): Map<String, String> = names().mapNotNull { name ->
        get(name)?.let { name to it }
    }.toMap()

    companion object {
        private const val TAG = "NocSecrets"
        private const val PREFS = "noc-env-secrets"
        private const val KEY_PREFIX = "env:"
        private val NAME_PATTERN = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}
