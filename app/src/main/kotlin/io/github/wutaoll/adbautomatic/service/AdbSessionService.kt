package io.github.wutaoll.adbautomatic.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import io.github.wutaoll.adbautomatic.MainActivity
import io.github.wutaoll.adbautomatic.R
import io.github.wutaoll.adbautomatic.adb.AdbCommandDispatcher
import io.github.wutaoll.adbautomatic.adb.AdbExecutionResult
import io.github.wutaoll.adbautomatic.adb.ReconnectingAdbClient
import io.github.wutaoll.adbautomatic.module.AdbShimInstaller
import io.github.wutaoll.adbautomatic.module.InstalledModule
import io.github.wutaoll.adbautomatic.module.ModuleRunControl
import io.github.wutaoll.adbautomatic.module.ModuleRunResult
import io.github.wutaoll.adbautomatic.module.ModuleRunner
import io.github.wutaoll.adbautomatic.usb.AdbKeyStore
import io.github.wutaoll.adbautomatic.usb.UsbPermission
import io.github.wutaoll.adbautomatic.usb.UsbTarget
import io.github.wutaoll.adbautomatic.usb.UsbTargetIdentity
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

class AdbSessionService : Service() {
    inner class LocalBinder : Binder() {
        fun getService(): AdbSessionService = this@AdbSessionService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(AdbSessionSnapshot) -> Unit>()
    private val commandExecutor = Executors.newSingleThreadExecutor(daemonFactory("AdbConsole"))
    private val reconnectExecutor = Executors.newSingleThreadExecutor(daemonFactory("AdbReconnect"))
    private val runExecutor = Executors.newSingleThreadExecutor(daemonFactory("AdbModuleRun"))

    private lateinit var usbManager: UsbManager
    private lateinit var keyStore: AdbKeyStore
    private lateinit var moduleRunner: ModuleRunner
    private var receiverRegistered = false
    private var foregroundStarted = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeIdentity: UsbTargetIdentity? = null
    private var requestedPermissionKey: String? = null
    private var deniedPermissionKey: String? = null
    private var unpermittedDeviceKey: String? = null
    private var unpermittedFirstSeenNanos: Long = 0L
    private var runControl: ModuleRunControl? = null

    @Volatile
    private var sessionClient: ReconnectingAdbClient? = null

    @Volatile
    private var snapshot = AdbSessionSnapshot()

    @Volatile
    private var connected = false

    @Volatile
    private var currentRunLogFile: File? = null
    
    private val monitorRunnable = Runnable {
        if (snapshot.run.isActive || sessionClient == null) {
            return@Runnable
        }
        reconnectExecutor.execute { attemptReconnect() }
    }

    private val runLogPollRunnable = object : Runnable {
        override fun run() {
            if (runControl == null) {
                return
            }
            val tail = currentRunLogFile?.let { readLogTail(it) }.orEmpty()
            if (tail != snapshot.run.logTail) {
                applySnapshot { current ->
                    current.copy(run = current.run.copy(logTail = tail))
                }
            }
            mainHandler.postDelayed(this, RUN_LOG_POLL_MILLIS)
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbPermission.ACTION -> handlePermissionResult(intent)
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> handleDeviceAttached(intent)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> handleDeviceDetached(intent)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        usbManager = getSystemService(UsbManager::class.java)
        keyStore = AdbKeyStore(File(filesDir, "adb-keys"))
        val runtimeRoot = File(filesDir, "adb-runtime")
        val shimDirectory = File(runtimeRoot, "bin")
        runCatching {
            AdbShimInstaller.install(File(applicationInfo.nativeLibraryDir), shimDirectory)
        }
        moduleRunner = ModuleRunner(
            runtimeRoot = runtimeRoot,
            adbBinDirectory = shimDirectory,
            shellExecutable = ModuleRunner.DEFAULT_SHELL,
        )
        createNotificationChannel()
        registerUsbReceiver()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                disconnectSession()
                return START_NOT_STICKY
            }

            ACTION_CONNECT -> {
                ensureForeground()
                val identity = identityFromIntent(intent)
                if (identity == null) {
                    failSession(getString(R.string.session_connect_failed))
                } else {
                    connectIdentity(identity)
                }
            }

            else -> ensureForeground()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        runControl?.cancel()
        runControl = null
        currentRunLogFile = null
        val client = sessionClient
        sessionClient = null
        if (client != null) {
            Thread({ runCatching { client.close() } }, "AdbSessionClose").apply {
                isDaemon = true
                start()
            }
        }
        commandExecutor.shutdownNow()
        reconnectExecutor.shutdownNow()
        runExecutor.shutdownNow()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
        releaseWakeLock()
        super.onDestroy()
    }

    fun addListener(listener: (AdbSessionSnapshot) -> Unit) {
        listeners += listener
        listener(snapshot)
    }

    fun removeListener(listener: (AdbSessionSnapshot) -> Unit) {
        listeners -= listener
    }

    fun currentSnapshot(): AdbSessionSnapshot = snapshot

    fun executeConsole(
        line: String,
        baseDirectory: File,
        callback: (AdbExecutionResult) -> Unit,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { executeConsole(line, baseDirectory, callback) }
            return
        }
        if (snapshot.run.isActive) {
            callback(failureResult(getString(R.string.module_run_busy)))
            return
        }
        val client = sessionClient
        if (client == null || snapshot.phase == SessionPhase.IDLE) {
            callback(failureResult(getString(R.string.console_status_disconnected)))
            return
        }
        val serial = snapshot.serial
        commandExecutor.execute {
            val dispatcher = AdbCommandDispatcher(
                client = client,
                serialProvider = { serial },
                localBaseDirectory = baseDirectory,
            )
            val result = runCatching { dispatcher.executeLine(line) }.getOrElse { error ->
                AdbExecutionResult(
                    exitCode = 1,
                    stderr = error.message ?: error.javaClass.simpleName,
                )
            }
            if (result.connectionFailed) {
                mainHandler.post {
                    if (sessionClient === client) {
                        connected = false
                        client.invalidate()
                        applySnapshot { current ->
                            current.copy(
                                phase = SessionPhase.RECONNECTING,
                                message = getString(R.string.console_status_connection_lost),
                            )
                        }
                        scheduleMonitor(0L)
                    }
                }
            }
            mainHandler.post { callback(result) }
        }
    }

    fun runModule(module: InstalledModule): String? {
        checkMainThread()
        if (snapshot.run.isActive) {
            return getString(R.string.module_run_busy)
        }
        val client = sessionClient
        val identity = activeIdentity
        if (client == null || identity == null || !connected ||
            snapshot.phase != SessionPhase.CONNECTED
        ) {
            return getString(R.string.module_run_requires_connection)
        }
        ensureForeground()
        mainHandler.removeCallbacks(monitorRunnable)

        val control = ModuleRunControl()
        runControl = control
        currentRunLogFile = null
        applySnapshot { current ->
            current.copy(
                run = ModuleRunSnapshot(
                    phase = RunPhase.PREPARING,
                    moduleId = module.manifest.id,
                    moduleName = module.manifest.name,
                ),
            )
        }
        mainHandler.postDelayed(runLogPollRunnable, RUN_LOG_POLL_MILLIS)

        runExecutor.execute {
            val target = client.findTarget()
            val serial = target?.serialNumber?.takeIf { it.isNotBlank() }
                ?: identity.serialNumber?.takeIf { it.isNotBlank() }
                ?: target?.displayName
                ?: identity.displayName.ifBlank { "unknown" }
            val result = try {
                moduleRunner.run(
                    module = module,
                    client = client,
                    serial = serial,
                    control = control,
                    onStarted = { logFile ->
                        currentRunLogFile = logFile
                        mainHandler.post {
                            if (runControl === control) {
                                applySnapshot { current ->
                                    current.copy(
                                        run = current.run.copy(
                                            phase = RunPhase.RUNNING,
                                            logFile = logFile.absolutePath,
                                        ),
                                    )
                                }
                            }
                        }
                    },
                )
            } catch (error: Throwable) {
                ModuleRunResult(
                    exitCode = 1,
                    logFile = currentRunLogFile ?: File(runtimeRoot(), "module-error.log"),
                    workDir = File(runtimeRoot(), "work"),
                    durationMillis = 0L,
                    cancelled = control.isCancelled,
                    errorMessage = error.message ?: error.javaClass.simpleName,
                )
            }
            mainHandler.post {
                if (runControl !== control) {
                    return@post
                }
                runControl = null
                currentRunLogFile = null
                mainHandler.removeCallbacks(runLogPollRunnable)
                connected = false
                val runPhase = when {
                    result.cancelled -> RunPhase.CANCELLED
                    result.exitCode == 0 -> RunPhase.COMPLETED
                    else -> RunPhase.FAILED
                }
                val tail = readLogTail(result.logFile)
                applySnapshot { current ->
                    current.copy(
                        phase = SessionPhase.RECONNECTING,
                        message = getString(R.string.console_status_reconnecting),
                        run = ModuleRunSnapshot(
                            phase = runPhase,
                            moduleId = module.manifest.id,
                            moduleName = module.manifest.name,
                            logTail = tail,
                            logFile = result.logFile.absolutePath,
                            exitCode = result.exitCode,
                            errorMessage = result.errorMessage,
                        ),
                    )
                }
                scheduleMonitor(0L)
            }
        }
        return null
    }

    fun cancelModule() {
        checkMainThread()
        val control = runControl ?: return
        control.cancel()
        applySnapshot { current ->
            current.copy(run = current.run.copy(cancelling = true))
        }
    }

    fun requestUsbPermission(device: UsbDevice) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { requestUsbPermission(device) }
            return
        }
        deniedPermissionKey = null
        requestedPermissionKey = null
        requestPermissionFromService(device)
    }

    fun notifyUsbDeviceAttached(device: UsbDevice) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { notifyUsbDeviceAttached(device) }
            return
        }
        val identity = activeIdentity ?: return
        val hasPermission = runCatching { usbManager.hasPermission(device) }.getOrDefault(false)
        if (!identity.matchesUsbDevice(device, hasPermission)) {
            return
        }
        deniedPermissionKey = null
        requestedPermissionKey = null
        unpermittedDeviceKey = null
        if (hasPermission && !snapshot.run.isActive) {
            scheduleMonitor(0L)
        }
    }

    private fun connectIdentity(identity: UsbTargetIdentity) {
        if (runControl != null) {
            failSession(getString(R.string.module_run_busy))
            return
        }
        val previousClient = sessionClient
        if (previousClient != null) {
            reconnectExecutor.execute { runCatching { previousClient.close() } }
        }
        activeIdentity = identity
        connected = false
        requestedPermissionKey = null
        deniedPermissionKey = null
        val client = ReconnectingAdbClient(
            usbManager = usbManager,
            targetIdentity = identity,
            keyStore = keyStore,
            permissionRequester = { target ->
                mainHandler.post {
                    if (activeIdentity == identity) {
                        requestPermissionFromService(target.device)
                    }
                }
            },
        )
        sessionClient = client
        applySnapshot { current ->
            current.copy(
                phase = SessionPhase.CONNECTING,
                identity = identity,
                targetLabel = identity.displayName,
                serial = identity.serialNumber,
                model = null,
                message = getString(R.string.console_status_connecting, identity.displayName),
                run = ModuleRunSnapshot(),
            )
        }
        scheduleMonitor(0L)
    }

    private fun attemptReconnect() {
        if (snapshot.run.isActive) {
            return
        }
        val client = sessionClient ?: return
        val target = runCatching { client.findTarget() }.getOrNull()
        if (target == null) {
            mainHandler.post {
                if (sessionClient !== client) return@post
                if (connected) {
                    connected = false
                    client.invalidate()
                }
                applySnapshot { current ->
                    current.copy(
                        phase = SessionPhase.RECONNECTING,
                        message = getString(R.string.session_waiting_device),
                    )
                }
                scheduleMonitor(RECONNECT_RETRY_MILLIS)
            }
            return
        }
        if (!target.hasPermission) {
            mainHandler.post {
                if (sessionClient !== client) return@post
                connected = false
                val key = permissionKey(target.device)
                val now = System.nanoTime()
                if (unpermittedDeviceKey != key) {
                    unpermittedDeviceKey = key
                    unpermittedFirstSeenNanos = now
                }
                applySnapshot { current ->
                    current.copy(
                        phase = SessionPhase.WAITING_PERMISSION,
                        targetLabel = target.displayName,
                        message = getString(R.string.session_waiting_permission),
                    )
                }
                val elapsedNanos = now - unpermittedFirstSeenNanos
                if (elapsedNanos >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(AUTO_PERMISSION_GRACE_MILLIS)) {
                    requestPermissionFromService(target.device)
                    scheduleMonitor(PERMISSION_RETRY_MILLIS)
                } else {
                    scheduleMonitor(AUTO_PERMISSION_POLL_MILLIS)
                }
            }
            return
        }
        unpermittedDeviceKey = null

        if (connected) {
            mainHandler.post {
                if (sessionClient !== client) return@post
                scheduleMonitor(RECONNECTED_CHECK_MILLIS)
            }
            return
        }

        try {
            client.waitForDevice(0L)
            val model = client.shell("getprop ro.product.model").stdout.trim()
            mainHandler.post {
                if (sessionClient !== client) return@post
                connected = true
                applySnapshot { current ->
                    current.copy(
                        phase = SessionPhase.CONNECTED,
                        identity = activeIdentity,
                        targetLabel = target.displayName,
                        serial = target.serialNumber ?: current.serial,
                        model = model.ifBlank { null },
                        message = null,
                    )
                }
                scheduleMonitor(RECONNECTED_CHECK_MILLIS)
            }
        } catch (error: Throwable) {
            mainHandler.post {
                if (sessionClient !== client) return@post
                connected = false
                client.invalidate()
                applySnapshot { current ->
                    current.copy(
                        phase = SessionPhase.RECONNECTING,
                        message = error.message ?: getString(R.string.console_status_connection_lost),
                    )
                }
                scheduleMonitor(RECONNECT_RETRY_MILLIS)
            }
        }
    }

    private fun scheduleMonitor(delayMillis: Long) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { scheduleMonitor(delayMillis) }
            return
        }
        if (sessionClient == null || snapshot.run.isActive) {
            return
        }
        mainHandler.removeCallbacks(monitorRunnable)
        mainHandler.postDelayed(monitorRunnable, delayMillis)
    }

    private fun handleDeviceAttached(intent: Intent) {
        val device = extractUsbDevice(intent) ?: return
        val identity = activeIdentity ?: return
        if (!identity.matchesUsbDevice(device, false)) {
            return
        }
        deniedPermissionKey = null
        requestedPermissionKey = null
        unpermittedDeviceKey = null
        connected = false
        sessionClient?.invalidate()
        applySnapshot { current ->
            current.copy(
                phase = SessionPhase.RECONNECTING,
                message = getString(R.string.session_device_attached),
            )
        }
        scheduleMonitor(AUTO_PERMISSION_INITIAL_DELAY_MILLIS)
    }

    private fun handleDeviceDetached(intent: Intent) {
        val device = extractUsbDevice(intent) ?: return
        val identity = activeIdentity ?: return
        val hasPermission = runCatching { usbManager.hasPermission(device) }.getOrDefault(false)
        if (!identity.matchesUsbDevice(device, hasPermission)) {
            return
        }
        connected = false
        sessionClient?.invalidate()
        applySnapshot { current ->
            current.copy(
                phase = SessionPhase.RECONNECTING,
                message = getString(R.string.console_status_usb_detached),
            )
        }
        scheduleMonitor(RECONNECT_RETRY_MILLIS)
    }

    private fun handlePermissionResult(intent: Intent) {
        val identity = activeIdentity ?: return
        val device = extractUsbDevice(intent)
        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
        if (device == null) {
            requestedPermissionKey = null
            scheduleMonitor(0L)
            return
        }
        if (!identity.matchesUsbDevice(device, granted)) {
            return
        }
        val key = permissionKey(device)
        requestedPermissionKey = null
        deniedPermissionKey = if (granted) null else key
        applySnapshot { current ->
            current.copy(
                phase = if (granted) SessionPhase.CONNECTING else SessionPhase.WAITING_PERMISSION,
                message = getString(
                    if (granted) {
                        R.string.session_permission_granted
                    } else {
                        R.string.session_permission_denied
                    },
                ),
            )
        }
        scheduleMonitor(if (granted) 0L else PERMISSION_RETRY_MILLIS)
    }

    private fun requestPermissionFromService(device: UsbDevice) {
        val identity = activeIdentity ?: return
        val hasPermission = runCatching { usbManager.hasPermission(device) }.getOrDefault(false)
        if (!identity.matchesUsbDevice(device, hasPermission)) {
            return
        }
        val key = permissionKey(device)
        if (key == deniedPermissionKey || key == requestedPermissionKey) {
            return
        }
        requestedPermissionKey = key
        applySnapshot { current ->
            current.copy(
                phase = SessionPhase.WAITING_PERMISSION,
                targetLabel = runCatching { device.productName }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: current.targetLabel,
                message = getString(R.string.session_waiting_permission),
            )
        }
        runCatching {
            usbManager.requestPermission(
                device,
                UsbPermission.pendingIntent(this, device.deviceId),
            )
        }.onFailure { error ->
            requestedPermissionKey = null
            applySnapshot { current ->
                current.copy(
                    phase = SessionPhase.FAILED,
                    message = error.message ?: getString(R.string.session_connect_failed),
                )
            }
        }
    }

    private fun failSession(message: String) {
        connected = false
        applySnapshot { current ->
            current.copy(phase = SessionPhase.FAILED, message = message)
        }
    }

    private fun disconnectSession() {
        mainHandler.removeCallbacks(monitorRunnable)
        runControl?.cancel()
        val client = sessionClient
        sessionClient = null
        activeIdentity = null
        connected = false
        requestedPermissionKey = null
        deniedPermissionKey = null
        if (client != null) {
            reconnectExecutor.execute { runCatching { client.close() } }
        }
        applySnapshot { AdbSessionSnapshot() }
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        releaseWakeLock()
    }

    private fun applySnapshot(transform: (AdbSessionSnapshot) -> AdbSessionSnapshot) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { applySnapshot(transform) }
            return
        }
        val updated = transform(snapshot)
        snapshot = updated
        listeners.forEach { listener -> listener(updated) }
        updateNotification()
    }

    private fun ensureForeground() {
        if (!foregroundStarted) {
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MILLIS)
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
            foregroundStarted = true
        } else {
            updateNotification()
        }
    }

    private fun updateNotification() {
        if (!foregroundStarted) {
            return
        }
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val text = notificationText()
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun notificationText(): String {
        val run = snapshot.run
        if (run.isActive) {
            return getString(R.string.notification_running_module, run.moduleName.orEmpty())
        }
        return when (snapshot.phase) {
            SessionPhase.IDLE -> getString(R.string.notification_idle)
            SessionPhase.CONNECTING -> getString(R.string.notification_connecting)
            SessionPhase.WAITING_PERMISSION -> getString(R.string.notification_waiting_permission)
            SessionPhase.CONNECTED -> getString(
                R.string.notification_connected,
                snapshot.model ?: snapshot.targetLabel.orEmpty(),
            )
            SessionPhase.RECONNECTING -> getString(R.string.notification_reconnecting)
            SessionPhase.FAILED -> snapshot.message ?: getString(R.string.console_status_failed)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(UsbPermission.ACTION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun extractUsbDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    private fun identityFromIntent(intent: Intent): UsbTargetIdentity? {
        val vendorId = intent.getIntExtra(EXTRA_VENDOR_ID, -1)
        val productId = intent.getIntExtra(EXTRA_PRODUCT_ID, -1)
        val displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)?.trim().orEmpty()
        if (vendorId < 0 || productId < 0 || displayName.isEmpty()) {
            return null
        }
        return UsbTargetIdentity(
            serialNumber = intent.getStringExtra(EXTRA_SERIAL)?.trim()?.takeIf { it.isNotEmpty() },
            vendorId = vendorId,
            productId = productId,
            displayName = displayName,
        )
    }

    private fun permissionKey(device: UsbDevice): String =
        "${device.deviceName}#${device.deviceId}"

    private fun readLogTail(file: File): String {
        if (!file.isFile) {
            return ""
        }
        return runCatching {
            RandomAccessFile(file, "r").use { input ->
                val length = input.length()
                val bytesToRead = minOf(length, MAX_LOG_TAIL_BYTES.toLong()).toInt()
                if (bytesToRead <= 0) {
                    return@use ""
                }
                val bytes = ByteArray(bytesToRead)
                input.seek(length - bytesToRead)
                input.readFully(bytes)
                String(bytes, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    private fun failureResult(message: String): AdbExecutionResult = AdbExecutionResult(
        exitCode = 1,
        stderr = message,
    )

    private fun runtimeRoot(): File = File(filesDir, "adb-runtime")

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        if (lock.isHeld) {
            runCatching { lock.release() }
        }
    }

    private fun checkMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "AdbSessionService calls must happen on the main thread"
        }
    }

    private fun daemonFactory(prefix: String): ThreadFactory {
        val sequence = AtomicInteger(1)
        return ThreadFactory { runnable ->
            Thread(runnable, "$prefix-${sequence.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    }

    companion object {
        const val ACTION_CONNECT = "io.github.wutaoll.adbautomatic.action.CONNECT"
        const val ACTION_DISCONNECT = "io.github.wutaoll.adbautomatic.action.DISCONNECT"
        const val EXTRA_SERIAL = "extra.serial"
        const val EXTRA_VENDOR_ID = "extra.vendor_id"
        const val EXTRA_PRODUCT_ID = "extra.product_id"
        const val EXTRA_DISPLAY_NAME = "extra.display_name"

        const val NOTIFICATION_CHANNEL_ID = "adb_session"
        const val NOTIFICATION_ID = 1027
        private const val WAKE_LOCK_TAG = "AdbAutomatic:Session"
        private const val WAKE_LOCK_TIMEOUT_MILLIS = 4L * 60L * 60L * 1000L
        private const val RECONNECT_RETRY_MILLIS = 600L
        private const val AUTO_PERMISSION_INITIAL_DELAY_MILLIS = 500L
        private const val AUTO_PERMISSION_POLL_MILLIS = 350L
        private const val AUTO_PERMISSION_GRACE_MILLIS = 3_000L
        private const val PERMISSION_RETRY_MILLIS = 1_000L
        private const val RECONNECTED_CHECK_MILLIS = 1_500L
        private const val RUN_LOG_POLL_MILLIS = 500L
        private const val MAX_LOG_TAIL_BYTES = 16_000

        fun connectIntent(context: Context, target: UsbTarget): Intent =
            connectIntent(context = context, identity = UsbTargetIdentity.from(target))

        fun connectIntent(context: Context, identity: UsbTargetIdentity): Intent =
            Intent(context, AdbSessionService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_SERIAL, identity.serialNumber)
                putExtra(EXTRA_VENDOR_ID, identity.vendorId)
                putExtra(EXTRA_PRODUCT_ID, identity.productId)
                putExtra(EXTRA_DISPLAY_NAME, identity.displayName)
            }
    }
}
