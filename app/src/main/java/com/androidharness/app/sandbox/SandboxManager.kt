package com.androidharness.app.sandbox

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import com.androidharness.app.data.env.LinuxEnvironmentManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Where the sandbox stands, for the UI and for tool callers. */
sealed class SandboxState {
    object NotInstalled : SandboxState()
    data class Installing(val step: String) : SandboxState()
    data class Ready(val version: String) : SandboxState()
    data class Failed(val message: String) : SandboxState()
}

data class SandboxRun(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val seconds: Double,
)

/**
 * An Alpine Linux root filesystem entered through PRoot, deliberately separate
 * from the phone and from the app's own Termux-style prefix.
 *
 * What is shared with the device: the kernel, the network, and three bind
 * mounts (`/dev`, `/proc`, `/sys`) that every Linux userspace expects. Nothing
 * else. There is no bind for `/sdcard`, `/storage` or `/data`, so a command run
 * here cannot read the user's files, other apps, or the Android system.
 *
 * PRoot is a fake-root tracer, not a hardened hypervisor: the app's own UID and
 * SELinux domain still own the processes. Use it to keep the agent away from
 * the phone, not to run hostile code.
 */
class SandboxManager(
    private val context: Context,
    private val linuxEnv: LinuxEnvironmentManager,
) {
    companion object {
        private const val TAG = "NocSandbox"
        const val ALPINE_VERSION = "3.22.8"

        /** Written at the root of a finished rootfs; its content is the version. */
        private const val MARKER = ".noc-sandbox"

        private val SHA256 = mapOf(
            "aarch64" to "36091efacd083c1cf5a8c837272530bff4fc72db1fbfdef559f52de0d890bca4",
            "x86_64" to "2d7f46af9b7e86ad64ebeba3fe9b75b62dd5b259e708afb2ab21268f627696e5",
        )

        private const val GUEST_PATH =
            "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        /** Runs in the guest before the real command, wiping the host environment. */
        private val CLEAN_ENV = listOf(
            "/usr/bin/env", "-i",
            "HOME=/root",
            "PATH=$GUEST_PATH",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "SHELL=/bin/sh",
        )
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    /** Everything this feature owns lives under one directory, easy to wipe. */
    val sandboxDir: File = File(context.filesDir, "sandbox")

    /** The Alpine tree. Never contains a bind of the phone's storage. */
    val rootfs: File = File(sandboxDir, "alpine")

    /** The only bridge outward: a folder the user and the agent can both see. */
    val shareDir: File = File(sandboxDir, "share")

    /** PRoot needs a host-side scratch directory for its link2symlink translations. */
    private val prootTmp: File = File(context.cacheDir, "proot-tmp")

    private val _state = MutableStateFlow<SandboxState>(SandboxState.NotInstalled)
    val state: StateFlow<SandboxState> = _state.asStateFlow()

    init {
        // A rootfs installed by an earlier run is ready without any setup work.
        val marker = File(rootfs, MARKER)
        if (marker.isFile && prootBinary() != null) {
            _state.value = SandboxState.Ready(marker.readText().trim().ifBlank { ALPINE_VERSION })
        }
    }

    val isInstalled: Boolean
        get() = File(rootfs, MARKER).isFile && prootBinary() != null

    /** The Alpine release currently unpacked, or null. */
    fun installedVersion(): String? =
        File(rootfs, MARKER).takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }

    /** Bytes occupied by the rootfs, for the settings page. */
    fun diskUsageBytes(): Long = runCatching { sandboxDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
        .getOrDefault(0L)

    private fun guestArch(): String? = when {
        Build.SUPPORTED_ABIS.any { it == "arm64-v8a" } -> "aarch64"
        Build.SUPPORTED_ABIS.any { it == "x86_64" } -> "x86_64"
        else -> null
    }

    private fun prootBinary(): File? = File(linuxEnv.prefix, "bin/proot").takeIf { it.isFile }

    /**
     * Installs PRoot (through the app's Termux package manager) and unpacks the
     * pinned Alpine minirootfs. Safe to call when everything is already there.
     */
    suspend fun install(onProgress: suspend (String) -> Unit = {}): Result<Unit> = withContext(Dispatchers.IO) {
        if (isInstalled) return@withContext Result.success(Unit)
        val arch = guestArch()
            ?: return@withContext Result.failure(IllegalStateException("NOC sandbox needs an arm64-v8a or x86_64 device."))

        try {
            prootTmp.mkdirs()
            shareDir.mkdirs()

            if (prootBinary() == null) {
                _state.value = SandboxState.Installing("Installing PRoot…")
                onProgress("Installing PRoot…")
                val proot = linuxEnv.install(listOf("proot"), requester = "NOC sandbox")
                if (proot.isFailure || prootBinary() == null) {
                    val reason = proot.exceptionOrNull()?.message ?: "PRoot could not be installed."
                    _state.value = SandboxState.Failed(reason)
                    return@withContext Result.failure(IllegalStateException(reason))
                }
            }

            val url = "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/$arch/alpine-minirootfs-$ALPINE_VERSION-$arch.tar.gz"
            val expected = SHA256[arch] ?: return@withContext Result.failure(IllegalStateException("No pinned Alpine image for $arch."))
            val archive = File(context.cacheDir, "alpine-$ALPINE_VERSION-$arch.tar.gz")

            if (!archive.isFile || sha256(archive) != expected) {
                _state.value = SandboxState.Installing("Downloading Alpine $ALPINE_VERSION…")
                onProgress("Downloading Alpine $ALPINE_VERSION…")
                archive.delete()
                download(url, archive) { read, total ->
                    val pct = if (total > 0) (read * 100 / total) else 0
                    _state.value = SandboxState.Installing("Downloading Alpine $ALPINE_VERSION… $pct%")
                }
                val actual = sha256(archive)
                if (actual != expected) {
                    archive.delete()
                    val reason = "Alpine image failed its checksum (expected ${expected.take(12)}…, got ${actual.take(12)}…)."
                    _state.value = SandboxState.Failed(reason)
                    return@withContext Result.failure(IllegalStateException(reason))
                }
            }

            _state.value = SandboxState.Installing("Unpacking the root filesystem…")
            onProgress("Unpacking the root filesystem…")
            val staging = File(sandboxDir, "alpine.new")
            staging.deleteRecursively()
            staging.mkdirs()
            extract(archive, staging)

            File(staging, MARKER).writeText(ALPINE_VERSION)
            File(staging, "etc/resolv.conf").apply {
                parentFile?.mkdirs()
                writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
            }
            File(staging, "etc/hosts").writeText(
                "127.0.0.1 localhost localhost.localdomain\n::1 localhost\n10.0.2.3 host\n",
            )
            File(staging, "root").mkdirs()
            File(staging, "tmp").apply { mkdirs(); Os.chmod(absolutePath, 511) }
            File(staging, "share").mkdirs()

            rootfs.deleteRecursively()
            if (!staging.renameTo(rootfs)) {
                // Some devices refuse a directory rename on internal storage; copy instead.
                staging.copyRecursively(rootfs, overwrite = true)
                staging.deleteRecursively()
            }
            _state.value = SandboxState.Ready(ALPINE_VERSION)
            onProgress("Sandbox ready — Alpine $ALPINE_VERSION")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "install failed", e)
            _state.value = SandboxState.Failed(e.message ?: "Sandbox installation failed.")
            Result.failure(e)
        }
    }

    /** Deletes the root filesystem. The shared folder survives on purpose. */
    suspend fun reset() = withContext(Dispatchers.IO) {
        rootfs.deleteRecursively()
        File(sandboxDir, "alpine.new").deleteRecursively()
        _state.value = SandboxState.NotInstalled
        Unit
    }

    /**
     * Runs [command] inside the sandbox. Returns captured output and the exit
     * status; a timeout kills the traced process tree.
     */
    suspend fun exec(
        command: String,
        cwd: String = "/root",
        timeoutSeconds: Int = 120,
    ): SandboxRun = withContext(Dispatchers.IO) {
        val proot = prootBinary() ?: throw IllegalStateException("The sandbox is not installed yet.")
        val started = System.nanoTime()
        val process = try {
            ProcessBuilder(argv(proot, listOf("/bin/sh", "-c", command), cwd))
                .directory(sandboxDir)
                .apply { environment().putAll(hostEnvironment()) }
                .start()
        } catch (e: Exception) {
            return@withContext SandboxRun(127, "", "Could not start PRoot: ${e.message}", false, 0.0)
        }

        val out = StringBuilder()
        val err = StringBuilder()
        val outThread = thread(name = "noc-sandbox-out") {
            process.inputStream.bufferedReader().use { reader -> out.appendFrom(reader) }
        }
        val errThread = thread(name = "noc-sandbox-err") {
            process.errorStream.bufferedReader().use { reader -> err.appendFrom(reader) }
        }

        val finished = process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)
        if (!finished) {
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(5, TimeUnit.SECONDS) }
        }
        runCatching { outThread.join(2000) }
        runCatching { errThread.join(2000) }

        SandboxRun(
            exitCode = if (finished) process.exitValue() else 124,
            stdout = out.toString(),
            stderr = err.toString().ifBlank { if (finished) "" else "Command timed out after ${timeoutSeconds}s." },
            timedOut = !finished,
            seconds = (System.nanoTime() - started) / 1_000_000_000.0,
        )
    }

    /** The full PRoot command line, exposed so an interactive terminal can reuse it. */
    fun argv(proot: File, guestCommand: List<String>, cwd: String = "/root"): List<String> {
        val guestCwd = if (cwd.startsWith("/") && !cwd.contains("..")) cwd else "/root"
        val args = mutableListOf(
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r", rootfs.absolutePath,
            "-b", "/dev:/dev",
            "-b", "/proc:/proc",
            "-b", "/sys:/sys",
            "-b", "${shareDir.absolutePath}:/share",
            "-w", guestCwd,
        )
        args += CLEAN_ENV
        args += guestCommand
        val linker = linuxEnv.linkerPath()
        return if (linker != null) listOf(linker, proot.absolutePath) + args
        else listOf(proot.absolutePath) + args
    }

    /** The environment PRoot itself needs on the host side (not the guest's). */
    fun hostEnvironment(): Map<String, String> = buildHostEnv()

    /** The PRoot binary, once installed. */
    fun prootExecutable(): File? = prootBinary()

    private fun buildHostEnv(): Map<String, String> = LinkedHashMap(linuxEnv.processEnv()).apply {
        // Termux's LD_PRELOAD shim rewrites interpreter paths for its own prefix;
        // wrapping PRoot with it would rewrite the guest's binaries too.
        remove("LD_PRELOAD")
        remove("BASH_ENV")
        put("PROOT_TMP_DIR", prootTmp.absolutePath)
        // Android's seccomp filter rejects some of PRoot's accelerations on a few
        // kernels; the slow path always works.
        putIfAbsent("PROOT_NO_SECCOMP", "1")
        remove("HOME")
    }

    private fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit) {
        val request = Request.Builder().url(url).header("User-Agent", "NOC/0.1 (Android sandbox installer)").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Download failed: HTTP ${response.code}")
            val total = response.body?.contentLength() ?: -1L
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { sink ->
                response.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var read = 0L
                    var lastTick = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        sink.write(buffer, 0, n)
                        read += n
                        if (read - lastTick > 512 * 1024) {
                            lastTick = read
                            onProgress(read, total)
                        }
                    }
                    onProgress(read, if (total > 0) total else read)
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Unpacks an Alpine minirootfs, preserving symlinks, hard links and modes. */
    private fun extract(archive: File, target: File) {
        val root = target.canonicalFile
        GzipCompressorInputStream(archive.inputStream().buffered()).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val name = entry.name.trimStart('/')
                    if (name.isBlank() || name == "dev" || name.startsWith("dev/")) continue
                    val file = File(root, name)
                    val canonical = try {
                        file.canonicalFile
                    } catch (_: Exception) {
                        continue
                    }
                    if (!canonical.path.startsWith(root.path + File.separator)) continue
                    // The rootfs ships device nodes; PRoot supplies /dev from the host.
                    if (entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO) continue

                    when {
                        entry.isDirectory -> canonical.mkdirs()
                        entry.isSymbolicLink -> {
                            canonical.parentFile?.mkdirs()
                            canonical.delete()
                            runCatching { Os.symlink(entry.linkName, canonical.absolutePath) }
                                .onFailure { Log.d(TAG, "symlink ${entry.name} -> ${entry.linkName} failed: ${it.message}") }
                        }
                        entry.isLink -> {
                            val source = File(root, entry.linkName.trimStart('/')).canonicalFile
                            canonical.parentFile?.mkdirs()
                            canonical.delete()
                            runCatching { Os.link(source.absolutePath, canonical.absolutePath) }
                        }
                        else -> {
                            canonical.parentFile?.mkdirs()
                            FileOutputStream(canonical).use { output -> tar.copyTo(output) }
                            runCatching { Os.chmod(canonical.absolutePath, entry.mode and 0xFFF) }
                        }
                    }
                }
            }
        }
    }

}

/** Drains a process stream into a builder without holding the pipe shut. */
private fun StringBuilder.appendFrom(reader: java.io.Reader) {
    val buffer = CharArray(4096)
    while (true) {
        val read = reader.read(buffer)
        if (read < 0) break
        append(buffer, 0, read)
    }
}
