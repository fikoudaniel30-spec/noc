package com.androidharness.app.tools

import com.androidharness.app.sandbox.SandboxManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

private const val SANDBOX_MAX_OUTPUT = 100_000

/**
 * The agent's door into the Alpine sandbox. Unlike `shell`, nothing here can
 * touch the phone: the working tree is the sandbox rootfs, and the only shared
 * folder is the explicit bridge at `/share`.
 */
class SandboxTool(
    private val sandbox: SandboxManager,
) : Tool {
    override val name = "sandbox"

    override val description =
        "Run a command inside NOC's isolated Alpine Linux sandbox (PRoot, musl, aarch64). " +
            "This is a separate root filesystem: it cannot read /sdcard, the app's files or Android system paths, " +
            "and it has its own apk package manager (`apk add python3 nodejs git …`). " +
            "Only /dev, /proc and /sys are shared with the device, plus the dedicated folder /share " +
            "(host path: the app's sandbox/share) for handing files in and out. " +
            "Use it for anything you do not want to run against the phone itself: builds, installs, " +
            "untrusted scripts, throwaway experiments. The install is automatic on first use " +
            "(Alpine " + SandboxManager.ALPINE_VERSION + ", ~4 MB). " +
            "Returns the exit code plus stdout and stderr."

    override val parametersSchema = Schema.obj(
        mapOf(
            "command" to Schema.string("The shell command to run inside the sandbox."),
            "cwd" to Schema.string("Working directory inside the sandbox (default: /root)."),
            "timeout_seconds" to Schema.integer("Kill the command after this many seconds. Defaults to 180, max 900."),
        ),
        required = listOf("command"),
    )

    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val command = args["command"]?.jsonPrimitive?.content
            ?: throw ToolFailure("Missing required argument: command")
        val cwd = args["cwd"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "/root"
        if (!cwd.startsWith("/") || cwd.contains("..")) {
            return@withContext ToolResult(false, "cwd must be an absolute path inside the sandbox, without '..'.")
        }
        val timeout = (args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 180).coerceIn(1, 900)

        if (!sandbox.isInstalled) {
            val install = sandbox.install()
            if (install.isFailure) {
                return@withContext ToolResult(
                    false,
                    "The sandbox is not installed and could not be set up: " +
                        (install.exceptionOrNull()?.message ?: "unknown error"),
                )
            }
        }

        val run = sandbox.exec(command, cwd = cwd, timeoutSeconds = timeout)
        val body = buildString {
            appendLine("exit code: ${run.exitCode}  (${"%.1f".format(run.seconds)}s, tier: sandbox)")
            appendLine("--- stdout ---")
            appendLine(run.stdout.trimEnd())
            if (run.stderr.isNotBlank()) {
                appendLine("--- stderr ---")
                appendLine(run.stderr.trimEnd())
            }
        }
        val truncated = if (body.length > SANDBOX_MAX_OUTPUT) {
            body.take(SANDBOX_MAX_OUTPUT) + "\n… output truncated at $SANDBOX_MAX_OUTPUT characters."
        } else body
        ToolResult(ok = run.exitCode == 0 && !run.timedOut, output = truncated)
    }
}
