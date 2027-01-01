package io.github.wutaoll.adbautomatic

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.wutaoll.adbautomatic.usb.AdbInterfaceInfo
import io.github.wutaoll.adbautomatic.usb.UsbDeviceScanner
import io.github.wutaoll.adbautomatic.usb.UsbTarget

class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private lateinit var summaryView: TextView
    private lateinit var deviceList: LinearLayout
    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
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
        setContentView(buildContentView())
        registerUsbReceiver()
        refreshDevices()
    }

    override fun onResume() {
        super.onResume()
        refreshDevices()
    }

    override fun onDestroy() {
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

        root.addView(
            buildBadge(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            textView(
                text = getString(R.string.app_name),
                sizeSp = 30f,
                textColor = color(R.color.text_primary),
                typeface = Typeface.create("sans-serif", Typeface.BOLD),
            ),
            matchWidth(topMargin = 12),
        )
        root.addView(
            textView(
                text = getString(R.string.brand_tagline),
                sizeSp = 14f,
                textColor = color(R.color.text_secondary),
            ),
            matchWidth(topMargin = 2),
        )
        root.addView(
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
        root.addView(notice, matchWidth(topMargin = 18))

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
        root.addView(sectionHeader, matchWidth(topMargin = 24))

        summaryView = textView(
            text = getString(R.string.devices_summary_zero),
            sizeSp = 13f,
            textColor = color(R.color.text_secondary),
        )
        root.addView(summaryView, matchWidth(topMargin = 4))

        deviceList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scrollView = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(
                deviceList,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        root.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(14)
            },
        )
        return root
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
        val pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
        val permissionIntent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            device.deviceId,
            permissionIntent,
            pendingIntentFlags,
        )
        usbManager.requestPermission(device, pendingIntent)
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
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
        private const val ACTION_USB_PERMISSION =
            "io.github.wutaoll.adbautomatic.action.USB_PERMISSION"
    }
}
