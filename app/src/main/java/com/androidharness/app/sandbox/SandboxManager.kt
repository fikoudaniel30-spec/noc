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
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Where the sandbox stands, for the UI and for tool callers. */
sealed class SandboxState {
    object NotInstalled : SandboxState()
    data class Installing(val step: String, val percent: Int? = null) : SandboxState()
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

/** One downloadable root filesystem. Pinned URL + checksum, never "latest". */
data class SandboxArchive(val url: String, val sha256: String, val compression: String)

/**
 * The Linux distributions NOC can run commands in. Each one gets its own
 * directory under `filesDir/sandbox`, its own marker file and its own pin, so
 * installing Debian never touches an existing Alpine tree.
 */
enum class SandboxImage(
    val id: String,
    val label: String,
    val version: String,
    val loginShell: String,
    /** Real ELF binary used for the first exec; /bin/sh and /usr/bin/env are symlinks. */
    val shellBinary: String,
    /** Arguments appended before the command, e.g. ["sh", "-c"] for busybox. */
    val shellArgs: List<String>,
    val sizeHint: String,
    val archives: Map<String, SandboxArchive>,
) {
    ALPINE(
        id = "alpine",
        label = "Alpine",
        version = "3.22.8",
        loginShell = "/bin/sh",
        shellBinary = "/bin/busybox",
        shellArgs = listOf("sh", "-c"),
        sizeHint = "≈4 MB download",
        archives = mapOf(
            "aarch64" to SandboxArchive(
                "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.8-aarch64.tar.gz",
                "36091efacd083c1cf5a8c837272530bff4fc72db1fbfdef559f52de0d890bca4", "gz",
            ),
            "x86_64" to SandboxArchive(
                "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/x86_64/alpine-minirootfs-3.22.8-x86_64.tar.gz",
                "2d7f46af9b7e86ad64ebeba3fe9b75b62dd5b259e708afb2ab21268f627696e5", "gz",
            ),
        ),
    ),
    DEBIAN(
        id = "debian",
        label = "Debian 12",
        version = "bookworm",
        loginShell = "/bin/bash",
        shellBinary = "/usr/bin/dash",
        shellArgs = listOf("-c"),
        sizeHint = "≈95 MB download",
        archives = mapOf(
            "aarch64" to SandboxArchive(
                "https://images.linuxcontainers.org/images/debian/bookworm/arm64/default/20261204_05%3A24/rootfs.tar.xz",
                "9ffe4b2ba55e95a9b68958aa1e6767b46526963f8f66fae134788c98edc169ad", "xz",
            ),
            "x86_64" to SandboxArchive(
                "https://images.linuxcontainers.org/images/debian/bookworm/amd64/default/20261204_05%3A24/rootfs.tar.xz",
                "cf3485d5e610fb063286cc9bcbd3d69dac3ec84b7320bfd0ad8d996e19c93c41", "xz",
            ),
        ),
    ),
}

/**
 * An isolated Linux root filesystem entered through PRoot, deliberately separate
 * from the phone and from the app's own Termux-style prefix.
 *
 * Shared with the device: the kernel, the network, and three bind mounts
 * (`/dev`, `/proc`, `/sys`) that every Linux userspace expects. Nothing else.
 * `/share` is the explicit two-way bridge; `/work` is a *copy* of a project, so
 * the sandbox writes into the copy and the phone's files stay untouched.
 *
 * PRoot is a fake-root tracer, not a hardened hypervisor: the app's UID and
 * SELinux domain still own the processes. Use it to keep the agent away from the
 * phone, not to run hostile code.
 */
class SandboxManager(
    private val context: Context,
    private val linuxEnv: LinuxEnvironmentManager,
    private val secrets: com.androidharness.app.data.env.SecretsStore? = null,
) {
    companion object {
        private const val TAG = "NocSandbox"
        const val ALPINE_VERSION = "3.22.8"

        /** Written at the root of a finished rootfs; its content is the version. */
        private const val MARKER = ".noc-sandbox"

        /** Never copied into a project export: build output, VCS data, caches. */
        private val SKIP_DIRS = setOf(".git", "node_modules", "build", ".gradle", ".idea", "__pycache__", ".cxx")

        private const val MAX_EXPORT_BYTES = 200L * 1024 * 1024

        private val SECRET_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        private const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        /** What the guest sees. Nothing from the phone's environment leaks in. */
        private val GUEST_ENV = mapOf(
            "HOME" to "/root",
            "PATH" to GUEST_PATH,
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            "DEBIAN_FRONTEND" to "noninteractive",
        )
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .build()

    private val prefs = context.getSharedPreferences("noc-sandbox", Context.MODE_PRIVATE)

    /** Serialize rootfs replacement and all PRoot executions across Run/Desktop/Terminal. */
    private val executionMutex = kotlinx.coroutines.sync.Mutex()

    /** One install at a time: a second tap must not delete the tree being written. */
    private val installMutex = kotlinx.coroutines.sync.Mutex()

    /** Everything this feature owns lives under one directory, easy to wipe. */
    val sandboxDir: File = File(context.filesDir, "sandbox")

    /** The only two-way bridge: a folder the user and the agent can both see. */
    val shareDir: File = File(sandboxDir, "share")

    /** PRoot needs a host-side scratch directory for its link2symlink translations. */
    private val prootTmp: File = File(context.cacheDir, "proot-tmp")

    private val _state = MutableStateFlow<SandboxState>(SandboxState.NotInstalled)
    val state: StateFlow<SandboxState> = _state.asStateFlow()

    /** The image the tool and the terminal use unless they name another one. */
    @Volatile
    var active: SandboxImage = SandboxImage.entries.firstOrNull { it.id == prefs.getString("image", null) }
        ?: SandboxImage.ALPINE
        private set

    fun selectImage(image: SandboxImage) {
        active = image
        prefs.edit().putString("image", image.id).apply()
        refreshState()
    }

    init {
        // A rootfs installed by an earlier run is ready without any setup work.
        refreshState()
    }

    private fun refreshState() {
        val marker = File(rootfsOf(active), MARKER)
        _state.value = if (marker.isFile && prootBinary() != null) {
            SandboxState.Ready(marker.readText().trim().ifBlank { active.version })
        } else {
            SandboxState.NotInstalled
        }
    }

    fun rootfsOf(image: SandboxImage): File = File(sandboxDir, image.id)

    /** Root directory of the active image. */
    val rootfs: File get() = rootfsOf(active)

    fun isInstalled(image: SandboxImage = active): Boolean =
        File(rootfsOf(image), MARKER).isFile && prootBinary() != null

    val isInstalled: Boolean get() = isInstalled(active)

    fun installedVersion(image: SandboxImage = active): String? =
        File(rootfsOf(image), MARKER).takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }

    /** Bytes occupied by every installed image, for the settings page. */
    fun diskUsageBytes(): Long = runCatching {
        sandboxDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    private fun guestArch(): String? = when {
        Build.SUPPORTED_ABIS.any { it == "arm64-v8a" } -> "aarch64"
        Build.SUPPORTED_ABIS.any { it == "x86_64" } -> "x86_64"
        else -> null
    }

    /**
     * Source copy of the Termux PRoot package. Android blocks direct app-data
     * exec, so [launcherPrefix] starts this ELF through linker64 with argv[0]
     * explicitly set to the ELF path.
     */
    /**
     * PRoot copied out of the APK. The build that `pkg install proot` provides
     * (5.1.107) cannot execve a guest program on Android 15: every attempt
     * returns EACCES, so neither image would ever start. The static 5.4.0 build
     * from Alpine runs them, so it ships with the app and is preferred whenever
     * it is present.
     */
    private fun bundledProot(): File = File(sandboxDir, "bin/proot")

    private fun ensureBundledProot(): File? = runCatching {
        val target = bundledProot()
        if (target.isFile && target.length() > 0) return@runCatching target
        val arch = guestArch() ?: return@runCatching null
        val bytes = context.assets.open("sandbox/proot-$arch").use { it.readBytes() }
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        target.setExecutable(true, false)
        target
    }.getOrNull()

    private fun prootBinary(): File? =
        bundledProot().takeIf { it.isFile } ?: File(linuxEnv.prefix, "bin/proot").takeIf { it.isFile }

    /** App-private source path, retained for diagnostics and package repair. */
    private fun sourceProot(): File = File(linuxEnv.prefix, "bin/proot")

    private fun hasElfHeader(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val bytes = ByteArray(4)
            input.read(bytes) == 4 && bytes.contentEquals(byteArrayOf(0x7f, 0x45, 0x4c, 0x46))
        }
    }.getOrDefault(false)

    /**
     * Installs PRoot (through the app's Termux package manager) and unpacks the
     * chosen image. Safe to call when everything is already there.
     */
    suspend fun install(
        image: SandboxImage = active,
        onProgress: suspend (String) -> Unit = {},
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (isInstalled(image)) return@withContext Result.success(Unit)
        installMutex.lock()
        try {
          executionMutex.lock()
          try { installLocked(image, onProgress) }
          finally { executionMutex.unlock() }
        } finally {
          installMutex.unlock()
        }
    }

    private suspend fun installLocked(
        image: SandboxImage,
        onProgress: suspend (String) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (isInstalled(image)) return@withContext Result.success(Unit)
        val arch = guestArch()
            ?: return@withContext Result.failure(IllegalStateException("NOC sandboxes need an arm64-v8a or x86_64 device."))
        val archiveSpec = image.archives[arch]
            ?: return@withContext Result.failure(IllegalStateException("No pinned ${image.label} image for $arch."))

        try {
            prootTmp.mkdirs()
            shareDir.mkdirs()

            if (ensureBundledProot() == null && prootBinary() == null) {
                _state.value = SandboxState.Installing("Installing PRoot…")
                onProgress("Installing PRoot…")
                val proot = linuxEnv.install(listOf("proot"), requester = "NOC sandbox")
                if (proot.isFailure || prootBinary() == null) {
                    val reason = proot.exceptionOrNull()?.message ?: "PRoot could not be installed."
                    _state.value = SandboxState.Failed(reason)
                    return@withContext Result.failure(IllegalStateException(reason))
                }
            }

            val archive = File(context.cacheDir, "${image.id}-${image.version}-$arch.${archiveSpec.compression}")
            if (!archive.isFile || sha256(archive) != archiveSpec.sha256) {
                _state.value = SandboxState.Installing("Downloading ${image.label} (${image.sizeHint})…", 0)
                onProgress("Downloading ${image.label}…")
                archive.delete()
                download(archiveSpec.url, archive) { read, total ->
                    val pct = if (total > 0) (read * 100 / total).toInt() else null
                    _state.value = SandboxState.Installing("Downloading ${image.label} (${image.sizeHint})…", pct)
                }
                val actual = sha256(archive)
                if (actual != archiveSpec.sha256) {
                    archive.delete()
                    val reason = "${image.label} image failed its checksum (expected ${archiveSpec.sha256.take(12)}…, got ${actual.take(12)}…)."
                    _state.value = SandboxState.Failed(reason)
                    return@withContext Result.failure(IllegalStateException(reason))
                }
            }

            _state.value = SandboxState.Installing("Unpacking ${image.label}…")
            onProgress("Unpacking ${image.label}…")
            val staging = File(sandboxDir, "${image.id}.new")
            staging.deleteRecursively()
            staging.mkdirs()
            for (dir in listOf("etc", "root", "tmp", "share", "work", "usr", "var", "bin", "sbin", "lib", "proc", "dev")) {
                File(staging, dir).mkdirs()
            }
            val entries = extract(archive, staging, archiveSpec.compression)
            if (!File(staging, "etc").isDirectory) {
                staging.deleteRecursively()
                val reason = "Unpacking ${image.label} produced $entries entries but no /etc; " +
                    "the download was probably truncated. Retry the install."
                _state.value = SandboxState.Failed(reason)
                return@withContext Result.failure(IllegalStateException(reason))
            }

            File(staging, MARKER).writeText(image.version)
            File(staging, "etc").mkdirs()
            // Debian ships /etc/resolv.conf as a symlink into /run/systemd/resolve/…
            // Writing through it fails with ENOENT because that target does not exist
            // on Android: delete the link itself (delete() never follows it) and write
            // a regular file in its place. Alpine has no such file, so this is a no-op.
            for (name in listOf("etc/resolv.conf", "etc/hosts")) {
                val file = File(staging, name)
                if (file.delete() || !file.exists()) {
                    // deleted the link, or nothing was there
                }
            }
            File(staging, "etc/resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
            File(staging, "etc/hosts").writeText("127.0.0.1 localhost localhost.localdomain\n::1 localhost\n10.0.2.3 host\n")
            File(staging, "root").mkdirs()
            File(staging, "tmp").apply { mkdirs(); Os.chmod(absolutePath, 511) }
            File(staging, "share").mkdirs()
            File(staging, "work").mkdirs()

            val target = rootfsOf(image)
            target.deleteRecursively()
            if (!staging.renameTo(target)) {
                staging.copyRecursively(target, overwrite = true)
                staging.deleteRecursively()
            }
            // `state` always mirrors the active image, whichever one finished.
            prootBinary()?.let { calibrateLauncher(it) }
            refreshState()
            onProgress("${image.label} ready — ${image.version}")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "install failed", e)
            _state.value = SandboxState.Failed(e.message ?: "Sandbox installation failed.")
            Result.failure(e)
        }
    }

    /** Deletes one image's root filesystem. The shared folder survives on purpose. */
    suspend fun reset(image: SandboxImage = active) = withContext(Dispatchers.IO) {
        executionMutex.lock()
        try {
            rootfsOf(image).deleteRecursively()
            File(sandboxDir, "${image.id}.new").deleteRecursively()
            if (image == active) refreshState()
            Unit
        } finally {
            executionMutex.unlock()
        }
    }

    /**
     * Runs [command] inside the sandbox. Returns captured output and the exit
     * status; a timeout kills the traced process tree.
     */
    suspend fun exec(
        command: String,
        cwd: String = "/root",
        timeoutSeconds: Int = 120,
        image: SandboxImage = active,
    ): SandboxRun = withContext(Dispatchers.IO) {
        executionMutex.lock()
        try { execLocked(command, cwd, timeoutSeconds, image) }
        finally { executionMutex.unlock() }
    }

    private suspend fun execLocked(
        command: String,
        cwd: String,
        timeoutSeconds: Int,
        image: SandboxImage,
    ): SandboxRun = withContext(Dispatchers.IO) {
        val proot = ensureBundledProot() ?: prootBinary()
            ?: throw IllegalStateException("The sandbox is not installed yet.")
        // Installs made before the launcher was calibrated get one probe here.
        if (prefs.getString("launcher", null) == null) calibrateLauncher(proot)
        val started = System.nanoTime()
        val process = try {
            ProcessBuilder(argv(proot, shellCommand(image, command), cwd, image))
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

    /**
     * Copies a project into the image's `/work` and returns the guest path.
     * The sandbox then edits the copy: the phone's directory is never written
     * by anything running inside PRoot. Build output and VCS data are skipped.
     */
    suspend fun exportProject(source: File, image: SandboxImage = active): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (!source.isDirectory) return@withContext Result.failure(IllegalStateException("${source.name} is not a folder."))
            if (!isInstalled(image)) return@withContext Result.failure(IllegalStateException("Install ${image.label} first."))
            val dest = File(rootfsOf(image), "work/${source.name}")
            dest.deleteRecursively()
            var total = 0L
            source.walkTopDown().forEach { file ->
                val rel = file.relativeTo(source).path
                if (rel.split('/').any { it in SKIP_DIRS }) return@forEach
                if (file.isFile) {
                    total += file.length()
                    if (total > MAX_EXPORT_BYTES) throw IllegalStateException("Project is larger than 200 MB; export a subfolder instead.")
                    val target = File(dest, rel)
                    target.parentFile?.mkdirs()
                    file.copyTo(target, overwrite = true)
                } else {
                    File(dest, rel).mkdirs()
                }
            }
            Result.success("/work/${source.name}")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** The full PRoot command line, exposed so an interactive terminal can reuse it. */
    fun argv(
        proot: File,
        guestCommand: List<String>,
        cwd: String = "/root",
        image: SandboxImage = active,
    ): List<String> {
        val guestCwd = if (cwd.startsWith("/") && !cwd.contains("..")) cwd else "/root"
        val args = mutableListOf(
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r", rootfsOf(image).absolutePath,
            "-b", "/dev:/dev",
            "-b", "/proc:/proc",
            "-b", "/sys:/sys",
            "-b", "${shareDir.absolutePath}:/share",
            "-w", guestCwd,
        )
        args += guestCommand
        return launcherPrefix(proot) + args
    }

    /**
     * Android 10+ blocks execve of app-data files for targetSdk 29+, so the
     * Termux binaries normally go through /system/bin/linker64. Every form is
     * tried at install time and the one that actually answers `--version` is
     * remembered; this reads that answer back instead of assuming one.
     */
    private fun launcherPrefix(proot: File): List<String> {
        // The bundled PRoot is a static ELF: Android's loader cannot start it, so
        // a direct exec is the only usable form, and only a build targeting 28 or
        // lower is allowed to perform one.
        if (proot.absolutePath == bundledProot().absolutePath &&
            context.applicationInfo.targetSdkVersion < 30
        ) {
            return listOf(proot.absolutePath)
        }
        val linker = linuxEnv.linkerPath()
        return when (prefs.getString("launcher", null)) {
            // Only permitted when the app targets API 28 or lower.
            "direct" -> listOf(proot.absolutePath)
            "linker" -> loaderOrDirect(linker, proot)
            // Older loaders accepted --argv0 to keep PRoot as argv[0]. Android 15
            // rejects it outright with "expected absolute path: --argv0", and it
            // is not needed there: the loader already passes the program path as
            // argv[0]. Kept only for devices that were calibrated that way.
            "linker-argv0" -> if (linker != null) {
                listOf(linker, "--argv0", proot.absolutePath, proot.absolutePath)
            } else {
                listOf(proot.absolutePath)
            }
            // Not calibrated yet: the plain loader form works on every Android
            // that refuses a direct exec.
            else -> loaderOrDirect(linker, proot)
        }
    }

    private fun loaderOrDirect(linker: String?, proot: File): List<String> =
        if (linker != null) listOf(linker, proot.absolutePath) else listOf(proot.absolutePath)

    /** Tests PRoot through Android's linker while preserving PRoot as argv[0]. */
    private suspend fun calibrateLauncher(proot: File) = withContext(Dispatchers.IO) {
        val linker = linuxEnv.linkerPath()
        val candidates = buildList {
            add("direct" to listOf(proot.absolutePath, "--version"))
            if (linker != null) add("linker" to listOf(linker, proot.absolutePath, "--version"))
            if (linker != null) add("linker-argv0" to listOf(linker, "--argv0", proot.absolutePath, proot.absolutePath, "--version"))
        }
        for ((name, cmd) in candidates) {
            val ok = runCatching {
                val process = ProcessBuilder(cmd)
                    .directory(sandboxDir)
                    .apply { environment().putAll(hostEnvironment()) }
                    .redirectErrorStream(true)
                    .start()
                val text = process.inputStream.bufferedReader().readText()
                val finished = process.waitFor(20, TimeUnit.SECONDS)
                finished && process.exitValue() == 0 && text.contains("proot", ignoreCase = true)
            }.getOrDefault(false)
            if (ok) {
                prefs.edit().putString("launcher", name).apply()
                Log.i(TAG, "PRoot launcher: $name")
                return@withContext name
            }
        }
        prefs.edit().remove("launcher").apply()
        "unresolved"
    }

    /** Human-readable probe used by the settings card when a command does nothing. */
    suspend fun diagnose(): String = withContext(Dispatchers.IO) {
        val proot = prootBinary()
        val linker = linuxEnv.linkerPath()
        val sb = StringBuilder()
        sb.appendLine("rootfs: ${rootfs.absolutePath}")
        sb.appendLine("rootfs exists: ${rootfs.isDirectory}")
        sb.appendLine("proot: ${proot?.absolutePath ?: "MISSING"}")
        sb.appendLine("proot app copy: ${sourceProot().absolutePath} (exists: ${sourceProot().isFile})")
        sb.appendLine("proot size: ${proot?.length() ?: 0}")
        sb.appendLine("proot ELF: ${proot?.let { hasElfHeader(it) } ?: false}")
        sb.appendLine("proot executable bit: ${proot?.canExecute() ?: false}")
        sb.appendLine("proot launcher: linker64 --argv0 <proot> <proot> …")
        sb.appendLine("linker: ${linker ?: "none"}")
        sb.appendLine("launcher preference: ${prefs.getString("launcher", null) ?: "unset"}")
        sb.appendLine("shell: ${active.shellBinary} (exists: ${File(rootfs, active.shellBinary.removePrefix("/")).exists()})")
        if (proot != null) {
            for ((name, cmd) in buildList {
                add("direct" to listOf(proot.absolutePath, "--version"))
                if (linker != null) add("linker-argv0" to listOf(linker, "--argv0", proot.absolutePath, proot.absolutePath, "--version"))
            }) {
                val line = runCatching {
                    val p = ProcessBuilder(cmd).directory(sandboxDir)
                        .apply { environment().putAll(hostEnvironment()) }
                        .redirectErrorStream(true).start()
                    val text = p.inputStream.bufferedReader().readText().lines().firstOrNull().orEmpty()
                    val done = p.waitFor(15, TimeUnit.SECONDS)
                    "$name -> exit=${if (done) p.exitValue() else "timeout"} ${text.take(80)}"
                }.getOrElse { "$name -> ${it.message}" }
                sb.appendLine(line)
            }
        }
        sb.toString()
    }

    /** Names of the user's environment secrets, for the agent to know what exists. */
    fun secretNames(): List<String> = secrets?.names().orEmpty()

    /** Values only for the redactor; never put these in a prompt or a file. */
    fun secretValues(): Collection<String> = secrets?.snapshot()?.values.orEmpty()

    /**
     * The environment PRoot itself needs on the host side plus exactly what the
     * guest should see. Passed to ProcessBuilder, never through `/usr/bin/env`:
     * that binary is a symlink in both images and PRoot's first exec does not
     * always resolve it.
     */
    fun hostEnvironment(): Map<String, String> = buildHostEnv()

    /** Variables injected into the guest, secrets included. */
    fun guestEnvironment(): Map<String, String> = buildMap {
        putAll(GUEST_ENV)
        secrets?.snapshot()?.forEach { (name, value) -> if (SECRET_NAME.matches(name)) put(name, value) }
    }

    /** Executable + arguments that run a shell command inside the image. */
    fun shellCommand(image: SandboxImage, command: String): List<String> =
        listOf(image.shellBinary) + image.shellArgs + listOf(command)

    /** Interactive login shell for the PTY, again on a real binary. */
    fun loginCommand(image: SandboxImage): List<String> =
        listOf(image.shellBinary) + image.shellArgs.dropLast(1) + "-l"

    /** The PRoot binary, once installed. */
    fun prootExecutable(): File? = prootBinary()

    private fun buildHostEnv(): Map<String, String> = buildMap {
        // PRoot itself is a Termux binary: it needs the prefix libraries, and
        // nothing else from the phone's environment.
        linuxEnv.processEnv()["LD_LIBRARY_PATH"]?.let { put("LD_LIBRARY_PATH", it) }
        put("PROOT_TMP_DIR", prootTmp.absolutePath)
        // PROOT_NO_SECCOMP is deliberately not set: on Android 15 with the 5.4.0
        // build, the slow ptrace-only path kills the guest with SIGSYS as soon as
        // it executes a second program, while the seccomp-accelerated path runs it.
        putAll(guestEnvironment())
    }

    private fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit) {
        val request = Request.Builder().url(url).header("User-Agent", "NOC/0.1 (Android sandbox installer)").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Download failed: HTTP ${response.code}")
            val total = response.body?.contentLength() ?: -1L
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { sink ->
                response.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(256 * 1024)
                    var read = 0L
                    var lastTick = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        sink.write(buffer, 0, n)
                        read += n
                        if (read - lastTick > 2L * 1024 * 1024) {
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
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Unpacks a rootfs, preserving symlinks, hard links and modes. Returns the entry count. */
    private fun extract(archive: File, target: File, compression: String): Int {
        var written = 0
        val root = target.canonicalFile
        val raw = archive.inputStream().buffered()
        val decompressed: InputStream = when (compression) {
            "gz" -> GzipCompressorInputStream(raw)
            "xz" -> XZCompressorInputStream(raw)
            else -> raw
        }
        decompressed.use { stream ->
            TarArchiveInputStream(stream).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val name = entry.name.removePrefix("./").trimStart('/')
                    if (name.isBlank()) continue
                    if (name == "dev" || name.startsWith("dev/")) continue
                    val file = File(root, name)
                    val canonical = try {
                        file.canonicalFile
                    } catch (_: Exception) {
                        continue
                    }
                    if (canonical.path != root.path && !canonical.path.startsWith(root.path + File.separator)) continue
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
                            val source = File(root, entry.linkName.removePrefix("./").trimStart('/')).canonicalFile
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
                    written++
                }
            }
        }
        return written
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
