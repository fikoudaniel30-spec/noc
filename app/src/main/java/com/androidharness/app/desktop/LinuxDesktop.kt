package com.androidharness.app.desktop

import android.content.Context
import com.androidharness.app.data.BgProcessEntry
import com.androidharness.app.data.BgProcessStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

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
 * It cannot run from the app's own process. Android installs a seccomp filter
 * into every app process, that filter is inherited inside PRoot, and it kills
 * both the X server and Weston with SIGSYS (see the commit that added this
 * note). The same stack starts fine in the privileged shell's domain, so the
 * whole desktop lives in `/data/local/tmp` and is driven through Shizuku.
 *
 * Two limits of PRoot shape the scripts below and are not incidental:
 * binding a UNIX socket fails there, so Xvfb listens on TCP and dbus runs on a
 * TCP address; and `shmget` is refused, so x11vnc runs with `-noshm`.
 */
class LinuxDesktop(
    private val context: Context,
    private val background: BgProcessStore,
) {
    companion object {
        const val PORT = 6080
        const val URL = "http://127.0.0.1:$PORT/vnc.html?autoconnect=1&resize=scale"

        /** Needs Shizuku: the app process cannot start an X server. */
        val SUPPORTED = true

        private const val DIR = "/data/local/tmp/noc-desktop"
        private const val MARKER = "$DIR/.installed"
        private const val PREFS = "noc-desktop"

        private const val GUEST = "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        private val INSTALL_SCRIPT = """
            set -e
            D=$DIR
            mkdir -p ${'$'}D
            cd ${'$'}D
            if [ ! -x proot54 ]; then
              curl -sL -o proot.apk https://dl-cdn.alpinelinux.org/alpine/edge/community/aarch64/proot-static-5.4.0-r2.apk
              python3 -c "import tarfile,os; t=tarfile.open('proot.apk'); open('proot54','wb').write(t.extractfile('usr/bin/proot.static').read()); os.chmod('proot54',0o755)"
            fi
            if [ ! -x rootfs/bin/busybox ]; then
              curl -sL -o mini.tar.gz https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.8-aarch64.tar.gz
              rm -rf rootfs
              mkdir rootfs
              python3 -c "import tarfile; tarfile.open('mini.tar.gz').extractall('rootfs', filter='fully_trusted')"
            fi
            ./proot54 -0 -r ${'$'}D/rootfs -b /dev:/dev -b /proc:/proc -b /sys:/sys -w / /bin/sh -c '
              $GUEST
              printf "http://dl-cdn.alpinelinux.org/alpine/edge/main\nhttp://dl-cdn.alpinelinux.org/alpine/edge/community\n" > /etc/apk/repositories
              printf "nameserver 8.8.8.8\nnameserver 1.1.1.1\n" > /etc/resolv.conf
              apk update -q
              apk add -q --no-progress xfce4 xfce4-session xfce4-terminal dbus-x11 xvfb x11vnc \
                novnc websockify font-dejavu ca-certificates xkeyboard-config xkbcomp
            '
            touch ${'$'}D/.installed
        """.trimIndent()

        private val START_SCRIPT = """
            D=$DIR
            cd ${'$'}D
            exec ./proot54 --kill-on-exit -0 -r ${'$'}D/rootfs -b /dev:/dev -b /proc:/proc -b /sys:/sys -w /root /bin/sh -c '
              $GUEST
              export HOME=/root DISPLAY=localhost:1
              for n in Xvfb x11vnc xfce4-session python3; do kill ${'$'}(pidof ${'$'}n 2>/dev/null) 2>/dev/null; done
              sleep 1
              Xvfb :1 -screen 0 1280x800x24 -nolisten unix -listen tcp -ac -nolock >/tmp/x.log 2>&1 &
              sleep 3
              dbus-daemon --session --address=tcp:host=127.0.0.1,port=24800 >/tmp/dbus.log 2>&1 &
              sleep 1
              export DBUS_SESSION_BUS_ADDRESS=tcp:host=127.0.0.1,port=24800
              xfce4-session >/tmp/xfce.log 2>&1 &
              sleep 6
              x11vnc -display localhost:1 -forever -shared -nopw -rfbport 5900 -noshm -noxdamage >/tmp/vnc.log 2>&1 &
              sleep 2
              websockify --web=/usr/share/novnc $PORT 127.0.0.1:5900 >/tmp/ws.log 2>&1 &
              wait
            '
        """.trimIndent()
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Installs and starts outlive the Settings screen: they used to run on the
     * card's rememberCoroutineScope, so leaving the page cancelled them and
     * surfaced "rememberCoroutineScope left the composition".
     */
    private val work = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
    )

    fun installInBackground() {
        work.launch { install() }
    }

    fun startInBackground() {
        work.launch { start() }
    }
    private val _state = MutableStateFlow<DesktopState>(
        if (File(MARKER).isFile) DesktopState.Ready else DesktopState.NotInstalled,
    )
    val state: StateFlow<DesktopState> = _state.asStateFlow()

    val isInstalled: Boolean get() = File(MARKER).isFile

    /** Installs the Alpine desktop into /data/local/tmp through the privileged shell. */
    suspend fun install(): Result<Unit> = withContext(Dispatchers.IO) {
        _state.value = DesktopState.Installing("Downloading Alpine…")
        val started = try {
            background.start(INSTALL_SCRIPT, File("/data/local/tmp"))
        } catch (e: Exception) {
            _state.value = DesktopState.Failed(e.message ?: "Could not start the installer.")
            return@withContext Result.failure<Unit>(e)
        }
        if (!started.viaShizuku) {
            val reason = "The desktop needs Shizuku: the app's own process cannot start X."
            _state.value = DesktopState.Failed(reason)
            return@withContext Result.failure(IllegalStateException(reason))
        }
        val code = awaitExit(started.entry, timeoutSeconds = 3600)
        if (code == 0) {
            _state.value = DesktopState.Ready
            Result.success(Unit)
        } else {
            val reason = if (code == null) "The installation did not finish." else "The installation failed (exit $code)."
            _state.value = DesktopState.Failed(reason)
            Result.failure(IllegalStateException(reason))
        }
    }

    /** Starts Xvfb + XFCE + x11vnc + noVNC in the privileged shell. */
    suspend fun start(): Result<Unit> {
        if (!isInstalled) return Result.failure(IllegalStateException("Install the desktop first."))
        val runningId = prefs.getInt("job", 0)
        if (runningId > 0 && portOpen()) {
            _state.value = DesktopState.Running
            return Result.success(Unit)
        }
        return runCatching {
            val started = background.start(START_SCRIPT, File("/data/local/tmp"))
            if (!started.viaShizuku) {
                throw IllegalStateException("The desktop needs Shizuku: the app's own process cannot start X.")
            }
            prefs.edit().putInt("job", started.entry.id).apply()
            // The stack is only useful once noVNC answers, and a launch that dies
            // straight away must not report Running.
            var up = false
            for (attempt in 1..20) {
                delay(1_000)
                if (portOpen()) {
                    up = true
                    break
                }
            }
            if (!up) {
                prefs.edit().remove("job").apply()
                background.kill(started.entry.id)
                val tail = logTail(started.entry)
                throw IllegalStateException(
                    tail.ifBlank { "The desktop did not come up on port $PORT." },
                )
            }
            _state.value = DesktopState.Running
        }.onFailure {
            _state.value = DesktopState.Failed(it.message ?: "Could not start the desktop.")
        }
    }

    fun stop() {
        val job = prefs.getInt("job", 0)
        if (job > 0) {
            runCatching { kotlinx.coroutines.runBlocking { background.kill(job) } }
            prefs.edit().remove("job").apply()
        }
        _state.value = if (isInstalled) DesktopState.Ready else DesktopState.NotInstalled
    }

    /** True when something accepts connections on the noVNC port. */
    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 700) }
        true
    }.getOrDefault(false)

    private suspend fun awaitExit(entry: BgProcessEntry, timeoutSeconds: Int): Int? {
        val exitFile = File(entry.exitCodePath)
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            if (exitFile.isFile) {
                return exitFile.readText().trim().toIntOrNull()
            }
            delay(1_500)
        }
        return null
    }

    private fun logTail(entry: BgProcessEntry): String = runCatching {
        File(entry.logPath).readLines()
            .filter { it.isNotBlank() }
            .takeLast(3)
            .joinToString(" ")
            .take(300)
    }.getOrDefault("")
}
