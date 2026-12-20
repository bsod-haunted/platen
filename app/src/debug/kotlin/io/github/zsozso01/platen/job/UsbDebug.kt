package io.github.zsozso01.platen.job

import android.content.Context
import io.github.zsozso01.platen.platform.usb.UsbWireDebug
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Debug builds only: the USB wire log. Every open, claim, release, `SET_INTERFACE`, control and bulk
 * transfer goes to logcat (tag `PlatenWire`) and to `Android/data/<app>/files/capture/usb-wire.log`.
 * Nothing is sent to the printer for it.
 */
internal object UsbDebug {
    fun init(context: Context) {
        val app = context.applicationContext
        val wireFile = app.getExternalFilesDir("capture")?.let { File(it, "usb-wire.log") }
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        UsbWireDebug.sink = { line ->
            android.util.Log.d("PlatenWire", line)
            if (wireFile != null) {
                synchronized(this) {
                    runCatching { wireFile.appendText("${stamp.format(Date())} $line\n") }
                }
            }
        }
    }
}
