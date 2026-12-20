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
 * The log holds transfer sizes and timings and the first 16 bytes of each job, not the document. The
 * file is capped at [MAX_BYTES]; when it is full it is rotated once to `usb-wire.log.1`, so at most
 * twice that is kept. Nothing is sent to the printer for it.
 */
internal object UsbDebug {
    const val MAX_BYTES = 1L shl 20

    fun init(context: Context) {
        val app = context.applicationContext
        val wireFile = app.getExternalFilesDir("capture")?.let { File(it, "usb-wire.log") }
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        UsbWireDebug.sink = { line ->
            android.util.Log.d("PlatenWire", line)
            if (wireFile != null) {
                synchronized(this) {
                    runCatching {
                        if (wireFile.length() >= MAX_BYTES) {
                            val old = File(wireFile.parentFile, wireFile.name + ".1")
                            old.delete()
                            wireFile.renameTo(old)
                        }
                        wireFile.appendText("${stamp.format(Date())} $line\n")
                    }
                }
            }
        }
    }
}
