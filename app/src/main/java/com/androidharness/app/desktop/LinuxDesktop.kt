package com.androidharness.app.desktop

import android.content.Context
import com.androidharness.app.sandbox.SandboxImage
import com.androidharness.app.sandbox.SandboxManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

sealed class DesktopState {
    object NotInstalled : DesktopState()
    data class Installing(val step: String) : DesktopState()
    object Ready : DesktopState()
    object Running : DesktopState()
    data class Failed(val message: String) : DesktopState()
}

/**
 * A full desktop for the agent: XFCE on Xvfb, a real browser, and a VNC server
 * exposed to the phone as a noVNC page on localhost.
 *
 * Everything runs inside the Alpine sandbox rootfs (PRoot), so the desktop sees
 * the sandbox's files, not the phone's. The app (or the user) then watches the
 * screen at [URL] and can take over with a touch: noVNC forwards pointer and
 * keyboard events, which is what makes CAPTCHA hand-off possible.
 *
 * Alpine rather than Debian: the glibc binaries of Debian die of SIGSYS under
 * PRoot on Android 15, while Alpine's musl userspace runs (see LinuxDesktop's
 * commit history and SandboxManager).
 */
class LinuxDesktop(
    private val context: Context,
    private val sandbox: SandboxManager,
) {
    companion object {
        const val PORT = 6080
        const val URL = "http://127.0.0.1:$PORT/vnc.html?autoconnect=1&resize=scale"
        private const val GUEST_DIR = "/opt/noc-desktop"

        /**
         * The desktop cannot start on this platform yet: Android installs a
         * seccomp filter into every app process, that filter is inherited inside
         * PRoot, and it kills both the X server (XKB/lock-file handling) and
         * Weston with SIGSYS. A seccomp filter cannot be removed from user space,
         * so Settings keeps the card hidden until a working path exists. Flip
         * this back once one does: [start] reports the real error either way.
         */
        val SUPPORTED = false

        private val INSTALL_SCRIPT = """
            set -e
            apk update -q
            apk add -q --no-progress \
              xfce4 xfce4-session xfce4-terminal dbus-x11 xvfb x11vnc \
              novnc websockify firefox-esr font-dejavu ca-certificates procps-ng
            mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix
            mkdir -p $GUEST_DIR
            touch $GUEST_DIR/.installed
        """.trimIndent()

        private val START_SCRIPT = """
            export DISPLAY=:1
            mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix
            Xvfb :1 -screen 0 1280x800x24 -nolisten tcp -ac >/dev/null 2>&1 &
            sleep 2
            dbus-launch --exit-with-session xfce4-session >/dev/null 2>&1 &
            sleep 3
            x11vnc -display :1 -forever -shared -nopw -rfbport 5900 -localhost >/dev/null 2>&1 &
            websockify --web=/usr/share/novnc $PORT 127.0.0.1:5900 >/dev/null 2>&1 &
            wait
        """.trimIndent()
    }

    private val _state = MutableStateFlow<DesktopState>(DesktopState.NotInstalled)
    val state: StateFlow<DesktopState> = _state.asStateFlow()

    @Volatile private var process: Process? = null

    private fun marker(): File = File(sandbox.rootfsOf(SandboxImage.ALPINE), "$GUEST_DIR/.installed")

    val isInstalled: Boolean get() = marker().isFile

    init {
        if (isInstalled) _state.value = DesktopState.Ready
    }

    /** Installs XFCE, Firefox and the VNC bridge inside the Alpine image. */
    suspend fun install(): Result<Unit> = withContext(Dispatchers.IO) {
        val image = SandboxImage.ALPINE
        if (!sandbox.isInstalled(image)) {
            return@withContext Result.failure(
                IllegalStateException("Install the Alpine sandbox first (Settings → Environment)."),
            )
        }
        _state.value = DesktopState.Installing("Installing XFCE, Firefox and the VNC bridge (several minutes)…")
        try {
            val run = sandbox.exec(INSTALL_SCRIPT, cwd = "/root", timeoutSeconds = 1800, image = image)
            if (run.exitCode != 0) {
                val details = buildString {
                    append("apk exit ").append(run.exitCode)
                    if (run.timedOut) append(" (timeout)")
                    if (run.stderr.isNotBlank()) appendLine().append(run.stderr.trimEnd())
                    if (run.stdout.isNotBlank()) appendLine().append(run.stdout.trimEnd())
                }
                val reason = details.takeLast(2500)
                _state.value = DesktopState.Failed(reason)
                return@withContext Result.failure(IllegalStateException(reason))
            }
            _state.value = DesktopState.Ready
            Result.success(Unit)
        } catch (e: Exception) {
            _state.value = DesktopState.Failed(e.message ?: "Desktop installation failed.")
            Result.failure(e)
        }
    }

    /** Starts Xvfb + XFCE + x11vnc + noVNC inside the sandbox. */
    suspend fun start(): Result<Unit> {
        if (!isInstalled) return Result.failure(IllegalStateException("Install the desktop first."))
        if (!sandbox.isInstalled(SandboxImage.ALPINE)) {
            return Result.failure(IllegalStateException("Install the Alpine sandbox first."))
        }
        // If Android killed the long-running desktop process, its marker is
        // stale. Detect it and reinstall instead of pretending it is running.
        if (process?.isAlive == false) {
            process = null
            _state.value = DesktopState.Ready
        }
        if (process?.isAlive == true) {
            _state.value = DesktopState.Running
            return Result.success(Unit)
        }
        val proot = sandbox.prootExecutable()
            ?: return Result.failure(IllegalStateException("PRoot is missing; reinstall the sandbox."))
        return runCatching {
            val started = ProcessBuilder(
                sandbox.argv(proot, sandbox.shellCommand(SandboxImage.ALPINE, START_SCRIPT), "/root", SandboxImage.ALPINE),
            )
                .directory(sandbox.sandboxDir)
                .apply { environment().putAll(sandbox.hostEnvironment()) }
                .start()
            process = started
            val stderr = StringBuilder()
            val reader = thread(name = "noc-desktop-err") {
                runCatching {
                    started.errorStream.bufferedReader().use { input ->
                        input.forEachLine { line -> stderr.appendLine(line) }
                    }
                }
            }
            // A desktop that dies within five seconds never drew a frame. Report
            // what it printed instead of leaving the card on Running.
            val diedEarly = withContext(Dispatchers.IO) { started.waitFor(5, TimeUnit.SECONDS) }
            if (diedEarly) {
                runCatching { reader.join(1500) }
                process = null
                val detail = stderr.lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" ")
                throw IllegalStateException(detail.ifBlank { "The desktop stopped right after starting." })
            }
            _state.value = DesktopState.Running
        }.onFailure {
            _state.value = DesktopState.Failed(it.message ?: "Could not start the desktop.")
        }
    }

    fun stop() {
        runCatching { process?.destroyForcibly() }
        process = null
        if (isInstalled) _state.value = DesktopState.Ready else _state.value = DesktopState.NotInstalled
    }
}
