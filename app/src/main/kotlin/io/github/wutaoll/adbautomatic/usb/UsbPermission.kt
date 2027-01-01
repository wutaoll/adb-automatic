package io.github.wutaoll.adbautomatic.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

object UsbPermission {
    const val ACTION = "io.github.wutaoll.adbautomatic.action.USB_PERMISSION"

    fun pendingIntent(context: Context, requestCode: Int): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
        val intent = Intent(ACTION).setPackage(context.packageName)
        return PendingIntent.getBroadcast(context, requestCode, intent, flags)
    }
}
