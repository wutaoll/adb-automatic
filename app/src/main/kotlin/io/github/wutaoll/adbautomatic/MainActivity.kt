package io.github.wutaoll.adbautomatic

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.wutaoll.adbautomatic.adb.AdbExecutionResult
import io.github.wutaoll.adbautomatic.module.InstalledModule
import io.github.wutaoll.adbautomatic.module.ModuleStore
import io.github.wutaoll.adbautomatic.service.AdbSessionService
import io.github.wutaoll.adbautomatic.service.AdbSessionSnapshot
import io.github.wutaoll.adbautomatic.service.ModuleRunSnapshot
import io.github.wutaoll.adbautomatic.service.RunPhase
import io.github.wutaoll.adbautomatic.service.SessionPhase
import io.github.wutaoll.adbautomatic.usb.AdbInterfaceInfo
import io.github.wutaoll.adbautomatic.usb.UsbDeviceScanner
import io.github.wutaoll.adbautomatic.usb.UsbPermission
import io.github.wutaoll.adbautomatic.usb.UsbTarget
import io.github.wutaoll.adbautomatic.usb.UsbTargetIdentity
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private lateinit var moduleStore: ModuleStore
    private lateinit var summaryView: TextView
    private lateinit var deviceList: LinearLayout
    private lateinit var consoleStatusView: TextView
    private lateinit var consoleInput: EditText
    private lateinit var consoleRunButton: Button
    private lateinit var consoleOutputView: TextView
    private lateinit var moduleSummaryView: TextView
    private lateinit var moduleList: LinearLayout
    private lateinit var moduleStatusView: TextView
    private lateinit var moduleLogView: TextView
    private lateinit var moduleLogScroll: ScrollView
    private lateinit var moduleCancelButton: Button
    private val moduleRunButtons = mutableListOf<Button>()
    private val moduleDeleteButtons = mutableListOf<Button>()
    private val uiExecutor = Executors.newSingleThreadExecutor()
    private var receiverRegistered = false
    private var serviceBound = false
    private var sessionService: AdbSessionService? = null
    private var sessionSnapshot = AdbSessionSnapshot()
    private var pendingConnectIdentity: UsbTargetIdentity? = null
    private var lastConnectedModel: String? = null
    private var lastRunLogTail = ""

    private val sessionListener: (AdbSessionSnapshot) -> Unit = { snapshot ->
        applySessionSnapshot(snapshot)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? AdbSessionService.LocalBinder ?: return
            val boundService = binder.getService()
            sessionService = boundService
            boundService.addListener(sessionListener)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            sessionService?.removeListener(sessionListener)
            sessionService = null
            applySessionSnapshot(AdbSessionSnapshot())
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbPermission.ACTION) {
                val device = extractUsbDevice(intent)
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (device != null) {
                    val label = runCatching { device.productName }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: device.deviceName
                    val message = if (granted) {
                        getString(R.string.toast_permission_granted, label)
                    } else {
                        getString(R.string.toast_permission_denied, label)
                    }
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                }
            }
            refreshDevices()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        usbManager = getSystemService(UsbManager::class.java)
        moduleStore = ModuleStore(File(filesDir, "modules"))
        setContentView(buildContentView())
        registerUsbReceiver()
        refreshDevices()
        refreshModules()
    }

    override fun onStart() {
        super.onStart()
        if (!serviceBound) {
            serviceBound = bindService(
                Intent(this, AdbSessionService::class.java),
                serviceConnection,
                Context.BIND_AUTO_CREATE,
            )
        }
    }

    override fun onStop() {
        sessionService?.removeListener(sessionListener)
        sessionService = null
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshDevices()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            if (device != null) {
                sessionService?.notifyUsbDeviceAttached(device)
            }
            refreshDevices()
        }
    }

    @Deprecated("Activity result APIs are used to remain compatible with the plain Activity host")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_IMPORT_MODULE || resultCode != RESULT_OK) {
            return
        }
        val uri = data?.data ?: return
        uiExecutor.execute {
            val result = runCatching {
                val stream = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException(getString(R.string.module_import_open_failed))
                stream.use { moduleStore.importStream(it) }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                result.onSuccess { module ->
                    Toast.makeText(
                        this@MainActivity,
                        getString(
                            R.string.module_import_success,
                            module.manifest.name,
                            module.manifest.version,
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                    refreshModules()
                }.onFailure { error ->
                    Toast.makeText(
                        this@MainActivity,
                        getString(
                            R.string.module_import_failed,
                            error.message ?: error.javaClass.simpleName,
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    override fun onDestroy() {
        uiExecutor.shutdownNow()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun buildContentView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.background))
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setOnApplyWindowInsetsListener { view, insets ->
                var left = 0
                var top = 0
                var right = 0
                var bottom = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bars = insets.getInsets(
                        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                    )
                    left = bars.left
                    top = bars.top
                    right = bars.right
                    bottom = bars.bottom
                } else {
                    @Suppress("DEPRECATION")
                    left = insets.systemWindowInsetLeft
                    @Suppress("DEPRECATION")
                    top = insets.systemWindowInsetTop
                    @Suppress("DEPRECATION")
                    right = insets.systemWindowInsetRight
                    @Suppress("DEPRECATION")
                    bottom = insets.systemWindowInsetBottom
                }
                view.setPadding(dp(20) + left, dp(18) + top, dp(20) + right, dp(20) + bottom)
                insets
            }
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        content.addView(
            buildBadge(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(
            textView(
                text = getString(R.string.app_name),
                sizeSp = 30f,
                textColor = color(R.color.text_primary),
                typeface = Typeface.create("sans-serif", Typeface.BOLD),
            ),
            matchWidth(topMargin = 12),
        )
        content.addView(
            textView(
                text = getString(R.string.brand_tagline),
                sizeSp = 14f,
                textColor = color(R.color.text_secondary),
            ),
            matchWidth(topMargin = 2),
        )
        content.addView(
            textView(
                text = getString(
                    R.string.version_format,
                    BuildConfig.VERSION_NAME,
                    BuildConfig.VERSION_CODE,
                ),
                sizeSp = 12f,
                textColor = color(R.color.accent),
                typeface = Typeface.MONOSPACE,
            ),
            matchWidth(topMargin = 8),
        )

        val notice = textView(
            text = getString(R.string.scaffold_notice),
            sizeSp = 13f,
            textColor = color(R.color.text_secondary),
        ).apply {
            background = roundedBackground(color(R.color.surface), color(R.color.surface_border), 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        content.addView(notice, matchWidth(topMargin = 18))

        val sectionHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sectionHeader.addView(
            textView(
                text = getString(R.string.devices_section),
                sizeSp = 18f,
                textColor = color(R.color.text_primary),
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        sectionHeader.addView(buildRefreshButton())
        content.addView(sectionHeader, matchWidth(topMargin = 24))

        summaryView = textView(
            text = getString(R.string.devices_summary_zero),
            sizeSp = 13f,
            textColor = color(R.color.text_secondary),
        )
        content.addView(summaryView, matchWidth(topMargin = 4))

        deviceList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(deviceList, matchWidth(topMargin = 14))
        content.addView(buildConsoleCard(), matchWidth(topMargin = 14))
        content.addView(buildModulesSection(), matchWidth(topMargin = 24))

        root.addView(
            ScrollView(this).apply {
                isFillViewport = true
                clipToPadding = false
                addView(
                    content,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        return root
    }

    private fun buildModulesSection(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(color(R.color.surface), color(R.color.surface_border), 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            textView(
                text = getString(R.string.modules_section),
                sizeSp = 18f,
                textColor = color(R.color.text_primary),
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(buildImportButton())
        container.addView(header, matchWidth())

        moduleSummaryView = textView(
            text = getString(R.string.modules_summary_loading),
            sizeSp = 13f,
            textColor = color(R.color.text_secondary),
        )
        container.addView(moduleSummaryView, matchWidth(topMargin = 4))

        moduleList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(moduleList, matchWidth(topMargin = 10))

        moduleStatusView = textView(
            text = getString(R.string.module_log_placeholder),
            sizeSp = 13f,
            textColor = color(R.color.text_secondary),
        ).apply {
            background = roundedBackground(color(R.color.background), null, 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setLineSpacing(0f, 1.2f)
        }
        container.addView(moduleStatusView, matchWidth(topMargin = 8))

        moduleLogView = textView(
            text = getString(R.string.module_log_placeholder),
            sizeSp = 11f,
            textColor = color(R.color.text_secondary),
            typeface = Typeface.MONOSPACE,
        ).apply {
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.1f)
        }
        moduleLogScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                moduleLogView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        container.addView(
            moduleLogScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(150),
            ).apply { topMargin = dp(8) },
        )

        moduleCancelButton = Button(this).apply {
            text = getString(R.string.module_cancel)
            isAllCaps = false
            textSize = 13f
            setTextColor(color(R.color.on_accent))
            backgroundTintList = ColorStateList.valueOf(color(R.color.error))
            stateListAnimator = null
            isEnabled = false
            setOnClickListener { sessionService?.cancelModule() }
        }
        container.addView(moduleCancelButton, matchWidth(topMargin = 8))
        return container
    }

    private fun buildImportButton(): Button = Button(this).apply {
        text = getString(R.string.import_module)
        isAllCaps = false
        textSize = 13f
        setTextColor(color(R.color.accent))
        backgroundTintList = ColorStateList.valueOf(color(R.color.background))
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        stateListAnimator = null
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { openModuleImporter() }
    }

    private fun buildBadge(): TextView = textView(
        text = getString(R.string.header_badge),
        sizeSp = 11f,
        textColor = color(R.color.accent),
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
    ).apply {
        letterSpacing = 0.12f
        setPadding(dp(10), dp(5), dp(10), dp(5))
        background = roundedBackground(withAlpha(color(R.color.accent), 28), null, 100)
    }

    private fun buildRefreshButton(): Button = Button(this).apply {
        text = getString(R.string.refresh)
        isAllCaps = false
        textSize = 13f
        setTextColor(color(R.color.accent))
        backgroundTintList = ColorStateList.valueOf(color(R.color.surface))
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        stateListAnimator = null
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { refreshDevices() }
    }

    private fun buildConsoleCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(color(R.color.surface), color(R.color.surface_border), 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(
            textView(
                text = getString(R.string.console_section),
                sizeSp = 16f,
                textColor = color(R.color.text_primary),
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
            ),
        )

        consoleStatusView = textView(
            text = getString(R.string.console_status_disconnected),
            sizeSp = 12f,
            textColor = color(R.color.text_secondary),
        ).apply {
            setLineSpacing(0f, 1.2f)
        }
        card.addView(consoleStatusView, matchWidth(topMargin = 4))

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        consoleInput = EditText(this).apply {
            setText(R.string.console_default_command)
            hint = getString(R.string.console_input_hint)
            textSize = 13f
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_secondary))
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            includeFontPadding = false
            background = roundedBackground(color(R.color.background), color(R.color.surface_border), 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        inputRow.addView(
            consoleInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        consoleRunButton = Button(this).apply {
            text = getString(R.string.console_run)
            isAllCaps = false
            textSize = 13f
            setTextColor(color(R.color.on_accent))
            backgroundTintList = ColorStateList.valueOf(color(R.color.accent))
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            isEnabled = false
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { runConsoleCommand() }
        }
        inputRow.addView(
            consoleRunButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(8) },
        )
        card.addView(inputRow, matchWidth(topMargin = 10))

        consoleOutputView = textView(
            text = getString(R.string.console_output_placeholder),
            sizeSp = 12f,
            textColor = color(R.color.text_secondary),
            typeface = Typeface.MONOSPACE,
        ).apply {
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.15f)
        }
        val outputScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                consoleOutputView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        card.addView(
            outputScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(108),
            ).apply { topMargin = dp(10) },
        )
        return card
    }

    private fun connectAdb(target: UsbTarget) {
        if (target.adbInterfaces.none { it.hasBulkEndpoints }) {
            showConsoleError(getString(R.string.console_connect_unavailable))
            return
        }
        if (sessionSnapshot.run.isActive) {
            showConsoleError(getString(R.string.module_run_busy))
            return
        }
        val identity = UsbTargetIdentity.from(target)
        if (sessionSnapshot.identity?.matches(target) == true) {
            when (sessionSnapshot.phase) {
                SessionPhase.CONNECTED,
                SessionPhase.CONNECTING,
                SessionPhase.WAITING_PERMISSION,
                SessionPhase.RECONNECTING,
                -> return

                else -> Unit
            }
        }
        pendingConnectIdentity = identity
        lastConnectedModel = null
        updateConsoleConnecting(target.displayName)
        refreshDevices()
        try {
            startForegroundService(AdbSessionService.connectIntent(this, identity))
        } catch (error: Throwable) {
            pendingConnectIdentity = null
            showConsoleError(error.message ?: getString(R.string.console_status_failed))
        }
    }

    private fun runConsoleCommand() {
        val line = consoleInput.text?.toString().orEmpty()
        if (line.isBlank()) {
            showConsoleError(getString(R.string.console_input_empty))
            return
        }
        val service = sessionService
        if (service == null || !canRunConsole()) {
            showConsoleError(getString(R.string.console_status_disconnected))
            return
        }

        val baseDirectory = getExternalFilesDir(null) ?: filesDir
        consoleRunButton.isEnabled = false
        consoleStatusView.text = getString(R.string.console_status_running)
        consoleStatusView.setTextColor(color(R.color.accent))

        service.executeConsole(line, baseDirectory) { result ->
            if (isFinishing || isDestroyed) {
                return@executeConsole
            }
            if (result.connectionFailed) {
                consoleStatusView.text = getString(R.string.console_status_connection_lost)
                consoleStatusView.setTextColor(color(R.color.error))
            } else {
                consoleStatusView.text = getString(
                    if (result.isSuccess) {
                        R.string.console_command_succeeded
                    } else {
                        R.string.console_command_failed
                    },
                )
                consoleStatusView.setTextColor(
                    color(if (result.isSuccess) R.color.success else R.color.error),
                )
            }
            consoleOutputView.setTextColor(color(R.color.text_primary))
            consoleOutputView.text = formatConsoleResult(result)
            consoleRunButton.isEnabled = canRunConsole()
            refreshDevices()
        }
    }

    private fun updateConsoleConnecting(label: String) {
        consoleStatusView.text = getString(R.string.console_status_connecting, label)
        consoleStatusView.setTextColor(color(R.color.warning))
        consoleRunButton.isEnabled = false
        consoleOutputView.setTextColor(color(R.color.text_secondary))
        consoleOutputView.text = getString(R.string.console_output_placeholder)
    }

    private fun showConsoleError(message: String) {
        consoleStatusView.text = getString(R.string.console_status_failed)
        consoleStatusView.setTextColor(color(R.color.error))
        consoleRunButton.isEnabled = canRunConsole()
        consoleOutputView.setTextColor(color(R.color.error))
        consoleOutputView.text = message
    }

    private fun applySessionSnapshot(snapshot: AdbSessionSnapshot) {
        if (!::consoleStatusView.isInitialized) {
            return
        }
        val previous = sessionSnapshot
        if (pendingConnectIdentity != null && snapshot.identity == pendingConnectIdentity) {
            pendingConnectIdentity = null
        }
        sessionSnapshot = snapshot

        when (snapshot.phase) {
            SessionPhase.IDLE -> {
                consoleStatusView.text = getString(R.string.console_status_disconnected)
                consoleStatusView.setTextColor(color(R.color.text_secondary))
                consoleRunButton.isEnabled = false
                lastConnectedModel = null
            }

            SessionPhase.CONNECTING -> {
                consoleStatusView.text = snapshot.message
                    ?: getString(R.string.console_status_connecting, snapshot.targetLabel.orEmpty())
                consoleStatusView.setTextColor(color(R.color.warning))
                consoleRunButton.isEnabled = false
            }

            SessionPhase.WAITING_PERMISSION -> {
                consoleStatusView.text = snapshot.message
                    ?: getString(R.string.session_waiting_permission)
                consoleStatusView.setTextColor(color(R.color.warning))
                consoleRunButton.isEnabled = false
            }

            SessionPhase.CONNECTED -> {
                consoleStatusView.text = getString(
                    R.string.console_status_connected,
                    snapshot.targetLabel ?: snapshot.serial.orEmpty(),
                )
                consoleStatusView.setTextColor(color(R.color.success))
                consoleRunButton.isEnabled = !snapshot.run.isActive
                if (snapshot.model != null && snapshot.model != lastConnectedModel) {
                    lastConnectedModel = snapshot.model
                    consoleOutputView.setTextColor(color(R.color.text_primary))
                    consoleOutputView.text = getString(R.string.console_device_model, snapshot.model)
                }
            }

            SessionPhase.RECONNECTING -> {
                consoleStatusView.text = snapshot.message
                    ?: getString(R.string.console_status_reconnecting)
                consoleStatusView.setTextColor(color(R.color.warning))
                consoleRunButton.isEnabled = false
            }

            SessionPhase.FAILED -> {
                consoleStatusView.text = snapshot.message ?: getString(R.string.console_status_failed)
                consoleStatusView.setTextColor(color(R.color.error))
                consoleRunButton.isEnabled = false
            }
        }

        updateModuleRunUi(snapshot.run)
        updateModuleControls()

        val keepScreenOn = snapshot.run.isActive ||
            snapshot.phase == SessionPhase.CONNECTING ||
            snapshot.phase == SessionPhase.RECONNECTING ||
            snapshot.phase == SessionPhase.WAITING_PERMISSION
        if (keepScreenOn) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        val deviceUiChanged = previous.phase != snapshot.phase ||
            previous.identity != snapshot.identity ||
            previous.serial != snapshot.serial ||
            previous.model != snapshot.model ||
            previous.run.isActive != snapshot.run.isActive
        if (deviceUiChanged && ::deviceList.isInitialized) {
            refreshDevices()
        }
    }

    private fun updateModuleRunUi(run: ModuleRunSnapshot) {
        if (!::moduleStatusView.isInitialized) {
            return
        }
        moduleStatusView.text = when (run.phase) {
            RunPhase.IDLE -> getString(R.string.module_log_placeholder)
            RunPhase.PREPARING -> getString(R.string.module_run_preparing, run.moduleName.orEmpty())
            RunPhase.RUNNING -> if (run.cancelling) {
                getString(R.string.module_run_cancelling)
            } else {
                getString(R.string.module_run_running, run.moduleName.orEmpty())
            }

            RunPhase.COMPLETED -> getString(R.string.module_run_completed, run.exitCode ?: 0)
            RunPhase.FAILED -> run.errorMessage?.let { message ->
                getString(R.string.module_run_failed_detail, run.exitCode ?: 1, message)
            } ?: getString(R.string.module_run_failed, run.exitCode ?: 1)

            RunPhase.CANCELLED -> getString(R.string.module_run_cancelled)
        }
        moduleStatusView.setTextColor(
            color(
                when (run.phase) {
                    RunPhase.COMPLETED -> R.color.success
                    RunPhase.FAILED -> R.color.error
                    RunPhase.CANCELLED -> R.color.warning
                    else -> R.color.text_secondary
                },
            ),
        )
        if (run.logTail != lastRunLogTail) {
            lastRunLogTail = run.logTail
            moduleLogView.text = run.logTail.ifBlank { getString(R.string.module_log_placeholder) }
            moduleLogView.setTextColor(
                color(if (run.logTail.isBlank()) R.color.text_secondary else R.color.text_primary),
            )
            moduleLogScroll.post { moduleLogScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun updateModuleControls() {
        if (!::moduleCancelButton.isInitialized) {
            return
        }
        val canRun = canRunModule()
        moduleRunButtons.forEach { it.isEnabled = canRun }
        moduleDeleteButtons.forEach { it.isEnabled = !sessionSnapshot.run.isActive }
        moduleCancelButton.isEnabled = sessionSnapshot.run.isActive && !sessionSnapshot.run.cancelling
    }

    private fun canRunConsole(): Boolean =
        sessionService != null &&
            sessionSnapshot.phase == SessionPhase.CONNECTED &&
            !sessionSnapshot.run.isActive

    private fun canRunModule(): Boolean = canRunConsole()

    private fun refreshModules() {
        if (!::moduleList.isInitialized) {
            return
        }
        uiExecutor.execute {
            val result = runCatching { moduleStore.listInstalled() }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                val modules = result.getOrElse { error ->
                    Toast.makeText(
                        this@MainActivity,
                        error.message ?: getString(R.string.module_import_open_failed),
                        Toast.LENGTH_LONG,
                    ).show()
                    emptyList()
                }
                populateModules(modules)
            }
        }
    }

    private fun populateModules(modules: List<InstalledModule>) {
        moduleRunButtons.clear()
        moduleDeleteButtons.clear()
        moduleList.removeAllViews()
        moduleSummaryView.text = when (modules.size) {
            0 -> getString(R.string.modules_summary_zero)
            1 -> getString(R.string.modules_summary_one, modules.size)
            else -> getString(R.string.modules_summary_many, modules.size)
        }
        if (modules.isEmpty()) {
            moduleList.addView(buildEmptyModuleCard())
        } else {
            modules.forEach { module ->
                moduleList.addView(buildModuleCard(module))
            }
        }
        updateModuleControls()
    }

    private fun buildEmptyModuleCard(): View = textView(
        text = getString(R.string.module_empty_body),
        sizeSp = 13f,
        textColor = color(R.color.text_secondary),
    ).apply {
        background = roundedBackground(color(R.color.background), null, 12)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setLineSpacing(0f, 1.2f)
    }

    private fun openModuleImporter() {
        if (sessionSnapshot.run.isActive) {
            Toast.makeText(this, R.string.module_run_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivityForResult(intent, REQUEST_IMPORT_MODULE) }
            .onFailure { error ->
                Toast.makeText(
                    this,
                    error.message ?: getString(R.string.module_import_open_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
    }

    private fun buildModuleCard(module: InstalledModule): View {
        val manifest = module.manifest
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(color(R.color.background), color(R.color.surface_border), 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            textView(
                text = manifest.name,
                sizeSp = 15f,
                textColor = color(R.color.text_primary),
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        titleRow.addView(
            textView(
                text = getString(R.string.module_version_badge, manifest.version),
                sizeSp = 11f,
                textColor = color(R.color.accent),
                typeface = Typeface.MONOSPACE,
            ).apply {
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = roundedBackground(withAlpha(color(R.color.accent), 24), null, 100)
            },
        )
        card.addView(titleRow, matchWidth())

        if (manifest.description.isNotBlank()) {
            card.addView(
                textView(
                    text = manifest.description,
                    sizeSp = 13f,
                    textColor = color(R.color.text_secondary),
                ).apply { setLineSpacing(0f, 1.2f) },
                matchWidth(topMargin = 6),
            )
        }

        val payloadText = if (manifest.payload.size == 1) {
            getString(R.string.module_payload_count_one, manifest.payload.size)
        } else {
            getString(R.string.module_payload_count_many, manifest.payload.size)
        }
        card.addView(
            textView(
                text = getString(R.string.module_meta, manifest.id, payloadText),
                sizeSp = 11f,
                textColor = color(R.color.text_secondary),
                typeface = Typeface.MONOSPACE,
            ),
            matchWidth(topMargin = 8),
        )
        card.addView(
            textView(
                text = moduleTargetText(module),
                sizeSp = 12f,
                textColor = color(R.color.text_secondary),
            ).apply { setLineSpacing(0f, 1.15f) },
            matchWidth(topMargin = 4),
        )

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val runButton = Button(this).apply {
            text = getString(R.string.module_run)
            isAllCaps = false
            textSize = 13f
            setTextColor(color(R.color.on_accent))
            backgroundTintList = ColorStateList.valueOf(color(R.color.accent))
            stateListAnimator = null
            setOnClickListener { runModule(module) }
        }
        actionRow.addView(
            runButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val deleteButton = Button(this).apply {
            text = getString(R.string.module_delete)
            isAllCaps = false
            textSize = 13f
            setTextColor(color(R.color.error))
            backgroundTintList = ColorStateList.valueOf(color(R.color.surface))
            stateListAnimator = null
            setOnClickListener { confirmDeleteModule(module) }
        }
        actionRow.addView(
            deleteButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(8) },
        )
        card.addView(actionRow, matchWidth(topMargin = 10))
        moduleRunButtons += runButton
        moduleDeleteButtons += deleteButton
        return card
    }

    private fun moduleTargetText(module: InstalledModule): String {
        val targets = module.manifest.targets
        val lines = mutableListOf<String>()
        if (targets.models.isNotEmpty()) {
            lines += getString(R.string.module_target_models, targets.models.joinToString(", "))
        }
        if (targets.buildContains.isNotEmpty()) {
            lines += getString(
                R.string.module_target_build_contains,
                targets.buildContains.joinToString(", "),
            )
        }
        return lines.joinToString("\n").ifEmpty { getString(R.string.module_target_any) }
    }

    private fun runModule(module: InstalledModule) {
        val service = sessionService
        if (service == null) {
            Toast.makeText(this, R.string.module_run_requires_connection, Toast.LENGTH_SHORT).show()
            return
        }
        val error = service.runModule(module)
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteModule(module: InstalledModule) {
        AlertDialog.Builder(this)
            .setTitle(R.string.module_delete_confirm_title)
            .setMessage(getString(R.string.module_delete_confirm_body, module.manifest.name))
            .setPositiveButton(R.string.module_delete_confirm) { _, _ ->
                deleteModule(module)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteModule(module: InstalledModule) {
        moduleDeleteButtons.forEach { it.isEnabled = false }
        uiExecutor.execute {
            val deleted = runCatching { moduleStore.delete(module.manifest.id) }.getOrDefault(false)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                if (!deleted) {
                    Toast.makeText(
                        this@MainActivity,
                        R.string.module_delete_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                refreshModules()
            }
        }
    }

    private fun formatConsoleResult(result: AdbExecutionResult): String {
        val output = StringBuilder()
        output.append(getString(R.string.console_exit_code, result.exitCode))
        if (result.stdout.isNotBlank()) {
            output.append('\n').append(result.stdout.trimEnd())
        }
        if (result.stderr.isNotBlank()) {
            output.append('\n').append(getString(R.string.console_stderr)).append('\n')
            output.append(result.stderr.trimEnd())
        }
        if (result.stdout.isBlank() && result.stderr.isBlank()) {
            output.append('\n').append(getString(R.string.console_no_output))
        }
        if (output.length > MAX_CONSOLE_OUTPUT_CHARS) {
            output.setLength(MAX_CONSOLE_OUTPUT_CHARS)
            output.append("\n…")
        }
        return output.toString()
    }

    private fun refreshDevices() {
        if (!::deviceList.isInitialized) {
            return
        }
        val targets = runCatching { UsbDeviceScanner.scan(usbManager) }.getOrElse {
            summaryView.text = it.message ?: getString(R.string.devices_summary_zero)
            emptyList()
        }
        val adbCount = targets.count { it.isAdbCapable }
        summaryView.text = when (targets.size) {
            0 -> getString(R.string.devices_summary_zero)
            1 -> getString(R.string.devices_summary_one, targets.size, adbCount)
            else -> getString(R.string.devices_summary_many, targets.size, adbCount)
        }

        deviceList.removeAllViews()
        if (targets.isEmpty()) {
            deviceList.addView(buildEmptyCard())
            return
        }
        targets.forEach { target ->
            deviceList.addView(buildDeviceCard(target))
        }
    }
    private fun buildEmptyCard(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBackground(color(R.color.surface), color(R.color.surface_border), 18)
        setPadding(dp(18), dp(20), dp(18), dp(20))
        addView(
            textView(
                text = getString(R.string.empty_title),
                sizeSp = 16f,
                textColor = color(R.color.text_primary),
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
            ),
        )
        addView(
            textView(
                text = getString(R.string.empty_body),
                sizeSp = 13f,
                textColor = color(R.color.text_secondary),
            ).apply { setLineSpacing(0f, 1.2f) },
            matchWidth(topMargin = 8),
        )
    }

    private fun buildDeviceCard(target: UsbTarget): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(color(R.color.surface), color(R.color.surface_border), 18)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            textView(
                text = target.displayName,
                sizeSp = 16f,
                textColor = color(R.color.text_primary),
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        titleRow.addView(buildDeviceBadge(target.isAdbCapable))
        card.addView(titleRow, matchWidth())

        target.manufacturerName?.let { manufacturer ->
            card.addView(
                textView(
                    text = manufacturer,
                    sizeSp = 13f,
                    textColor = color(R.color.text_secondary),
                ),
                matchWidth(topMargin = 4),
            )
        }

        card.addView(
            textView(
                text = getString(
                    R.string.device_usb_ids,
                    UsbDeviceScanner.formatUsbId(target.vendorId),
                    UsbDeviceScanner.formatUsbId(target.productId),
                    target.device.interfaceCount,
                ),
                sizeSp = 12f,
                textColor = color(R.color.text_secondary),
                typeface = Typeface.MONOSPACE,
            ),
            matchWidth(topMargin = 8),
        )

        card.addView(
            textView(
                text = target.serialNumber?.let { getString(R.string.device_serial, it) }
                    ?: getString(R.string.device_serial_after_permission),
                sizeSp = 12f,
                textColor = color(R.color.text_secondary),
                typeface = Typeface.MONOSPACE,
            ),
            matchWidth(topMargin = 2),
        )

        if (target.adbInterfaces.isEmpty()) {
            card.addView(
                textView(
                    text = getString(R.string.adb_interface_missing),
                    sizeSp = 12f,
                    textColor = color(R.color.warning),
                ),
                matchWidth(topMargin = 10),
            )
        } else {
            target.adbInterfaces.forEach { adbInterface ->
                card.addView(buildInterfaceText(adbInterface), matchWidth(topMargin = 10))
            }
        }

        if (target.isAdbCapable) {
            if (target.hasPermission) {
                card.addView(
                    textView(
                        text = getString(R.string.permission_granted),
                        sizeSp = 13f,
                        textColor = color(R.color.success),
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
                    ),
                    matchWidth(topMargin = 12),
                )
                if (target.adbInterfaces.any { it.hasBulkEndpoints }) {
                    val phase = sessionSnapshot.phase
                    val identityMatches = sessionSnapshot.identity?.matches(target) == true
                    val pendingMatches = pendingConnectIdentity?.matches(target) == true
                    val isConnected = identityMatches && phase == SessionPhase.CONNECTED
                    val isTransitioning = phase == SessionPhase.CONNECTING ||
                        phase == SessionPhase.WAITING_PERMISSION ||
                        phase == SessionPhase.RECONNECTING
                    val isConnecting = pendingMatches || (identityMatches && isTransitioning)
                    val connectButton = Button(this).apply {
                        text = when {
                            isConnected -> getString(R.string.console_connected_action)
                            isConnecting && identityMatches &&
                                phase == SessionPhase.WAITING_PERMISSION ->
                                getString(R.string.console_waiting_permission_action)

                            isConnecting -> getString(R.string.console_connecting_action)
                            else -> getString(R.string.console_connect)
                        }
                        isAllCaps = false
                        textSize = 14f
                        setTextColor(color(R.color.on_accent))
                        backgroundTintList = ColorStateList.valueOf(color(R.color.accent))
                        stateListAnimator = null
                        isEnabled = !isConnected && !isConnecting && !isTransitioning
                        setOnClickListener { connectAdb(target) }
                    }
                    card.addView(connectButton, matchWidth(topMargin = 10))
                } else {
                    card.addView(
                        textView(
                            text = getString(R.string.console_connect_unavailable),
                            sizeSp = 12f,
                            textColor = color(R.color.warning),
                        ),
                        matchWidth(topMargin = 8),
                    )
                }
            } else {
                val grantButton = Button(this).apply {
                    text = getString(R.string.grant_usb)
                    isAllCaps = false
                    textSize = 14f
                    setTextColor(color(R.color.on_accent))
                    backgroundTintList = ColorStateList.valueOf(color(R.color.accent))
                    stateListAnimator = null
                    setOnClickListener { requestUsbPermission(target.device) }
                }
                card.addView(grantButton, matchWidth(topMargin = 12))
                card.addView(
                    textView(
                        text = getString(R.string.permission_hint),
                        sizeSp = 12f,
                        textColor = color(R.color.text_secondary),
                    ).apply { setLineSpacing(0f, 1.2f) },
                    matchWidth(topMargin = 8),
                )
            }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(card, matchWidth())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
    }

    private fun buildDeviceBadge(isAdb: Boolean): TextView = textView(
        text = getString(if (isAdb) R.string.badge_adb else R.string.badge_usb),
        sizeSp = 11f,
        textColor = if (isAdb) color(R.color.accent) else color(R.color.text_secondary),
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL),
    ).apply {
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = roundedBackground(
            if (isAdb) withAlpha(color(R.color.accent), 28) else color(R.color.background),
            if (isAdb) null else color(R.color.surface_border),
            100,
        )
    }

    private fun buildInterfaceText(adbInterface: AdbInterfaceInfo): TextView {
        val detail = if (adbInterface.hasBulkEndpoints) {
            getString(
                R.string.adb_interface_detail,
                adbInterface.interfaceId,
                UsbDeviceScanner.formatEndpoint(adbInterface.endpointIn!!),
                UsbDeviceScanner.formatEndpoint(adbInterface.endpointOut!!),
            )
        } else {
            getString(R.string.adb_interface_no_endpoints, adbInterface.interfaceId)
        }
        return textView(
            text = detail,
            sizeSp = 12f,
            textColor = color(R.color.accent),
            typeface = Typeface.MONOSPACE,
        )
    }

    private fun requestUsbPermission(device: UsbDevice) {
        val identity = sessionSnapshot.identity
        val service = sessionService
        if (service != null && identity?.matchesUsbDevice(device, false) == true) {
            service.requestUsbPermission(device)
            return
        }
        runCatching {
            usbManager.requestPermission(
                device,
                UsbPermission.pendingIntent(this, device.deviceId),
            )
        }.onFailure { error ->
            Toast.makeText(
                this,
                error.message ?: getString(R.string.session_connect_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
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

    private fun textView(
        text: String,
        sizeSp: Float,
        textColor: Int,
        typeface: Typeface = Typeface.create("sans-serif", Typeface.NORMAL),
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(textColor)
        this.typeface = typeface
        includeFontPadding = false
        breakStrategy = LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
    }

    private fun matchWidth(topMargin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { this.topMargin = dp(topMargin) }

    private fun roundedBackground(
        fillColor: Int,
        strokeColor: Int?,
        radiusDp: Int,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(dp(1), strokeColor)
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun color(resourceId: Int): Int = getColor(resourceId)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val MAX_CONSOLE_OUTPUT_CHARS = 16_000
        private const val REQUEST_IMPORT_MODULE = 1001
    }
}
