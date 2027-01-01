package io.github.wutaoll.adbautomatic.module

import io.github.wutaoll.adbautomatic.adb.AdbClient
import io.github.wutaoll.adbautomatic.adb.AdbCommandDispatcher
import io.github.wutaoll.adbautomatic.adb.AdbCommandServer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

data class ModuleRunResult(
    val exitCode: Int,
    val logFile: File,
    val workDir: File,
    val durationMillis: Long,
    val cancelled: Boolean = false,
    val errorMessage: String? = null,
)

class ModuleRunControl {
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var process: Process? = null

    val isCancelled: Boolean
        get() = cancelled.get()

    fun cancel() {
        cancelled.set(true)
        val current = process ?: return
        runCatching { current.destroy() }
        Thread({
            Thread.sleep(CANCEL_GRACE_MILLIS)
            if (current.isAlive) {
                runCatching { current.destroyForcibly() }
            }
        }, "ModuleRunCancel").apply {
            isDaemon = true
            start()
        }
    }

    internal fun attach(newProcess: Process) {
        process = newProcess
        if (cancelled.get()) {
            runCatching { newProcess.destroy() }
        }
    }

    internal fun detach(processToDetach: Process) {
        if (process === processToDetach) {
            process = null
        }
    }

    private companion object {
        const val CANCEL_GRACE_MILLIS = 2_000L
    }
}

class ModuleRunner(
    private val runtimeRoot: File,
    private val adbBinDirectory: File,
    private val shellExecutable: String = DEFAULT_SHELL,
    private val waitTimeoutMillis: Long = DEFAULT_WAIT_TIMEOUT_MILLIS,
) {
    fun run(
        module: InstalledModule,
        client: AdbClient,
        serial: String,
        control: ModuleRunControl = ModuleRunControl(),
        onStarted: (File) -> Unit = {},
    ): ModuleRunResult {
        val startedNanos = System.nanoTime()
        val runId = "${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"
        val workDir = File(runtimeRoot, "work/${module.manifest.id}/$runId")
        val logFile = File(runtimeRoot, "logs/${module.manifest.id}/$runId.log")
        val result = { exitCode: Int, errorMessage: String? ->
            ModuleRunResult(
                exitCode = exitCode,
                logFile = logFile,
                workDir = workDir,
                durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos),
                cancelled = control.isCancelled,
                errorMessage = errorMessage,
            )
        }

        if (!workDir.isDirectory && !workDir.mkdirs()) {
            return result(1, "Unable to create module work directory")
        }
        val logParent = logFile.parentFile
        if (logParent != null && !logParent.isDirectory && !logParent.mkdirs()) {
            return result(1, "Unable to create module log directory")
        }
        runCatching { FileOutputStream(logFile, false).use { } }

        if (!module.entryFile.isFile) {
            return failRun(logFile, result, "Module entry script is missing: ${module.manifest.entry}")
        }
        val adbShim = File(adbBinDirectory, ADB_SHIM_NAME)
        if (!adbShim.exists()) {
            return failRun(logFile, result, "ADB runtime shim is unavailable")
        }
        if (serial.isBlank()) {
            return failRun(logFile, result, "ADB serial is unavailable")
        }
        if (control.isCancelled) {
            return result(130, "Module run was cancelled")
        }

        val dispatcher = AdbCommandDispatcher(
            client = client,
            serialProvider = { serial },
            localBaseDirectory = workDir,
            waitTimeoutMillis = waitTimeoutMillis,
        )

        val gateError = checkTarget(module.manifest, dispatcher)
        if (gateError != null) {
            appendLog(logFile, gateError.second)
            return result(gateError.first, gateError.second)
        }

        val token = randomToken()
        val server = AdbCommandServer(dispatcher, token)
        var process: Process? = null
        try {
            val port = server.start()
            val command = listOf(shellExecutable, module.entryFile.absolutePath)
            val builder = ProcessBuilder(command)
                .directory(workDir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
            val environment = builder.environment()
            val inheritedPath = environment["PATH"]?.takeIf { it.isNotBlank() } ?: DEFAULT_PATH
            environment["PATH"] = adbBinDirectory.absolutePath + File.pathSeparator + inheritedPath
            environment["ADB_SERIAL"] = serial
            environment["MODULE_DIR"] = module.directory.absolutePath
            environment["PAYLOAD_DIR"] = module.payloadDirectory.absolutePath
            environment["WORK_DIR"] = workDir.absolutePath
            environment["LOG_FILE"] = logFile.absolutePath
            environment["TMPDIR"] = workDir.absolutePath
            environment["HOME"] = workDir.absolutePath
            environment["ADB_AUTOMATIC_HOST"] = LOOPBACK_HOST
            environment["ADB_AUTOMATIC_PORT"] = port.toString()
            environment["ADB_AUTOMATIC_TOKEN"] = token

            process = builder.start()
            control.attach(process)
            onStarted(logFile)
            val rawExitCode = process.waitFor()
            val exitCode = if (control.isCancelled) 130 else rawExitCode
            return result(
                exitCode,
                if (control.isCancelled) "Module run was cancelled" else null,
            )
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            process?.let { runCatching { it.destroyForcibly() } }
            return result(130, "Module run was interrupted")
        } catch (error: IOException) {
            val message = "Unable to run module process: ${error.message ?: "I/O error"}"
            appendLog(logFile, message)
            return result(1, message)
        } finally {
            process?.let { control.detach(it) }
            runCatching { server.close() }
        }
    }

    private fun checkTarget(
        manifest: ModuleManifest,
        dispatcher: AdbCommandDispatcher,
    ): Pair<Int, String>? {
        val targets = manifest.targets
        if (targets.models.isNotEmpty()) {
            val modelResult = dispatcher.executeArguments(listOf("shell", "getprop", "ro.product.model"))
            if (!modelResult.isSuccess) {
                return 1 to "Unable to read device model: ${modelResult.stderr.trim()}"
            }
            val model = modelResult.stdout.trim()
            if (!targets.models.contains(model)) {
                return 5 to "Target model mismatch: expected ${targets.models.joinToString(", ")}, got $model"
            }
        }
        if (targets.buildContains.isNotEmpty()) {
            val buildResult = dispatcher.executeArguments(
                listOf("shell", "getprop", "ro.build.display.id"),
            )
            if (!buildResult.isSuccess) {
                return 1 to "Unable to read device build: ${buildResult.stderr.trim()}"
            }
            val build = buildResult.stdout.trim()
            if (targets.buildContains.none { build.contains(it) }) {
                return 5 to "Target build mismatch: expected one of " +
                    "${targets.buildContains.joinToString(", ")}, got $build"
            }
        }
        return null
    }

    private fun failRun(
        logFile: File,
        result: (Int, String?) -> ModuleRunResult,
        message: String,
    ): ModuleRunResult {
        appendLog(logFile, message)
        return result(1, message)
    }

    private fun appendLog(logFile: File, message: String) {
        runCatching { logFile.appendText("$message\n", Charsets.UTF_8) }
    }

    private fun randomToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    companion object {
        const val DEFAULT_SHELL = "/system/bin/sh"
        const val DEFAULT_WAIT_TIMEOUT_MILLIS = 60_000L
        const val ADB_SHIM_NAME = "adb"
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val DEFAULT_PATH = "/system/bin:/system/xbin"
    }
}
