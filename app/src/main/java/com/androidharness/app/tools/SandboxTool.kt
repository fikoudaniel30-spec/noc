package com.androidharness.app.tools

import com.androidharness.app.sandbox.SandboxImage
import com.androidharness.app.sandbox.SandboxManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

private const val SANDBOX_MAX_OUTPUT = 100_000

/**
 * The agent's door into the isolated Linux sandbox. Unlike `shell`, nothing here
 * can touch the phone: the working tree is the sandbox rootfs, and the only
 * bridges are `/share` (two-way) and `/work` (a copy of a project).
 */
class SandboxTool(
    private val sandbox: SandboxManager,
) : Tool {
    override val name = "sandbox"

    override val description =
        "Run a command inside NOC's isolated Linux sandbox (PRoot). Pick the distribution with `image`: " +
            "alpine (default, ~4 MB, musl + apk) or debian (Debian 12 bookworm, ~95 MB, glibc + apt). " +
            "This is a separate root filesystem: it cannot read /sdcard, the app's files or Android system paths. " +
            "Only /dev, /proc and /sys are shared, plus /share (two-way hand-off folder) and /work. " +
            "Set project=true to copy the current workspace into /work and run there: the sandbox edits the copy, " +
            "your real project files are never written by code running inside PRoot. " +
            "Use it for builds, installs (apk add / apt-get install), untrusted scripts and throwaway experiments. " +
            "The chosen image installs automatically on first use. Returns the exit code plus stdout and stderr."

    override val parametersSchema = Schema.obj(
        mapOf(
            "command" to Schema.string("The shell command to run inside the sandbox."),
            "image" to Schema.string("alpine (default) or debian."),
            "cwd" to Schema.string("Working directory inside the sandbox (default: /root, or the exported /work folder)."),
            "project" to Schema.boolean("Copy the current workspace into /work and run the command there."),
            "timeout_seconds" to Schema.integer("Kill the command after this many seconds. Defaults to 180, max 900."),
        ),
        required = listOf("command"),
    )

    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val command = args["command"]?.jsonPrimitive?.content
            ?: throw ToolFailure("Missing required argument: command")

        val imageId = args["image"]?.jsonPrimitive?.content?.trim()?.lowercase()
        val image = if (imageId.isNullOrBlank()) sandbox.active else {
            SandboxImage.entries.firstOrNull { it.id == imageId }
                ?: return@withContext ToolResult(false, "Unknown image '$imageId'. Use alpine or debian.")
        }

        var cwd = args["cwd"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "/root"
        if (!cwd.startsWith("/") || cwd.contains("..")) {
            return@withContext ToolResult(false, "cwd must be an absolute path inside the sandbox, without '..'.")
        }
        val timeout = (args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 180).coerceIn(1, 900)

        if (!sandbox.isInstalled(image)) {
            val install = sandbox.install(image)
            if (install.isFailure) {
                return@withContext ToolResult(
                    false,
                    "The ${image.label} sandbox is not installed and could not be set up: " +
                        (install.exceptionOrNull()?.message ?: "unknown error"),
                )
            }
        }

        val wantsProject = args["project"]?.jsonPrimitive?.booleanOrNull == true
        if (wantsProject) {
            val root = ctx.workspace.shellRoot
                ?: return@withContext ToolResult(false, "This workspace has no real folder to export into /work.")
            val export = sandbox.exportProject(root, image)
            if (export.isFailure) {
                return@withContext ToolResult(false, "Could not export the workspace: " + (export.exceptionOrNull()?.message ?: "unknown error"))
            }
            if (cwd == "/root") cwd = export.getOrThrow()
        }

        val run = sandbox.exec(command, cwd = cwd, timeoutSeconds = timeout, image = image)
        val available = sandbox.secretNames()
        val body = buildString {
            appendLine("exit code: ${run.exitCode}  (${"%.1f".format(run.seconds)}s, tier: sandbox · ${image.label})")
            appendLine("--- stdout ---")
            appendLine(run.stdout.trimEnd())
            if (run.stderr.isNotBlank()) {
                appendLine("--- stderr ---")
                appendLine(run.stderr.trimEnd())
            }
            if (available.isNotEmpty()) {
                appendLine("--- environment ---")
                appendLine("set by the user (values hidden): " + available.joinToString(", "))
            }
        }
        // Secrets are injected into the process, so a command that prints `env`
        // must not teach the model what they are.
        val redacted = SecretRedactor.redact(body, sandbox.secretValues())
        val truncated = if (redacted.length > SANDBOX_MAX_OUTPUT) {
            redacted.take(SANDBOX_MAX_OUTPUT) + "\n… output truncated at $SANDBOX_MAX_OUTPUT characters."
        } else redacted
        ToolResult(ok = run.exitCode == 0 && !run.timedOut, output = truncated)
    }
}
