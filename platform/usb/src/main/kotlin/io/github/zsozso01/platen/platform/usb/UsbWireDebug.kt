package io.github.zsozso01.platen.platform.usb

/**
 * Debug hook for the USB wire. Inert by default: release builds never set it, and then nothing is
 * formatted or logged. The debug app sets [sink] to log every open, claim, release, alternate-setting
 * selection, control and bulk transfer.
 */
public object UsbWireDebug {
    /** Receives one line per USB operation; null logs nothing. */
    @Volatile
    public var sink: ((String) -> Unit)? = null

    internal fun log(line: () -> String) {
        sink?.invoke(line())
    }
}
