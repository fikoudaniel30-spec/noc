package com.androidharness.app.github

import android.content.Context

/**
 * The GitHub OAuth Client ID used for Device Flow sign-in.
 *
 * A Client ID is a public identifier, not a secret: GitHub expects it to ship
 * inside the app. Storing it in preferences lets a build without a baked-in
 * Client ID still sign users in, by pasting the value in Settings → GitHub.
 * The Client Secret never belongs here — Device Flow does not use one.
 */
class GitHubOAuthConfig(context: Context) {
    private val prefs = context.getSharedPreferences("noc-github-oauth", Context.MODE_PRIVATE)

    fun clientId(): String = prefs.getString(KEY, "").orEmpty().trim()

    fun save(clientId: String) {
        prefs.edit().putString(KEY, clientId.trim()).apply()
    }

    companion object {
        private const val KEY = "client_id"

        /** GitHub Client IDs are short alphanumeric strings. */
        val VALID = Regex("[A-Za-z0-9]{8,64}")
    }
}
