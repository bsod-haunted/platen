package io.github.zsozso01.platen.data

import io.github.zsozso01.platen.core.model.Endpoint
import io.github.zsozso01.platen.core.model.OutputFormat
import io.github.zsozso01.platen.core.model.Printer
import io.github.zsozso01.platen.core.model.PrinterId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * How to recognise a printer on the USB cable. The system name of a USB device changes on every replug, so
 * identity is the vendor and product id, plus the serial number when the device would tell it.
 */
@Serializable
data class SavedUsb(
    val vendorId: Int,
    val productId: Int,
    val serialNumber: String? = null,
    /** A `UsbMode` name. `AUTO` unless the user chose another way of talking to this printer. */
    val mode: String = "AUTO",
)

/**
 * Credentials for a print server that asks for them. Stored encrypted at rest: the printer list
 * (including these fields) is written through an Android Keystore key, so they never sit on disk in
 * the clear — see [KeystorePrinterListFile] and docs/adr/0011. A password never leaves the device
 * except as HTTP Basic authentication to the printer itself.
 */
@Serializable
data class SavedCredentials(val userName: String, val password: String)

/**
 * A printer the user added, as stored on disk. Only what is needed to reach it again; capabilities are
 * asked afresh each time. A network printer has [host], [port] and [path]; a USB printer has [usb] instead.
 */
@Serializable
data class SavedPrinter(
    val id: String,
    val name: String,
    val host: String = "",
    val port: Int = 631,
    val path: String = "",
    val makeAndModel: String? = null,
    val usb: SavedUsb? = null,
    /** Credentials for a print server that asks for them (CUPS with `AuthType Default`). Null: none. */
    val credentials: SavedCredentials? = null,
    /** An [OutputFormat] name if the user picked what to send this printer. Null: chosen automatically. */
    val outputFormat: String? = null,
) {
    val output: OutputFormat? get() = OutputFormat.fromName(outputFormat)
    val hostHeader: String get() = if (port == 631) host else "$host:$port"
    val uri: String get() = "ipp://$hostHeader$path"
    val isUsb: Boolean get() = usb != null

    fun toPrinter(): Printer = Printer(
        PrinterId(id),
        name,
        makeAndModel,
        endpoints = listOf(usb?.let { Endpoint.Usb(it.vendorId, it.productId, it.serialNumber, systemName = "") } ?: Endpoint.Ipp(uri)),
    )

    companion object {
        /** Stable id of a USB printer: `usb:03f0:d72a` or, with a serial number, `usb:03f0:d72a:SERIAL`. */
        fun usbId(vendorId: Int, productId: Int, serialNumber: String?): String =
            "usb:%04x:%04x".format(vendorId, productId) + (serialNumber?.let { ":$it" } ?: "")
    }
}

@Serializable
private data class PrinterFile(val version: Int = 1, val printers: List<SavedPrinter> = emptyList())

/**
 * The user's printers, kept in one small list. Writes are atomic (temp file then rename) and a stored
 * list that cannot be read is set aside rather than deleted, so a crash or a bad edit never loses the
 * list. How the bytes are kept on disk is up to the [PrinterListFile] given to the constructor.
 */
class PrinterStore(private val storage: PrinterListFile) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val state = MutableStateFlow(load())
    val printers: StateFlow<List<SavedPrinter>> = state.asStateFlow()

    @Synchronized
    fun add(printer: SavedPrinter) = update { list -> list.filterNot { it.id == printer.id } + printer }

    @Synchronized
    fun remove(id: String) = update { list -> list.filterNot { it.id == id } }

    @Synchronized
    fun rename(id: String, name: String) = update { list -> list.map { if (it.id == id) it.copy(name = name.trim().ifEmpty { it.name }) else it } }

    /** Remembers what to send this printer; null goes back to the automatic choice. */
    @Synchronized
    fun setOutputFormat(id: String, output: OutputFormat?) = update { list -> list.map { if (it.id == id) it.copy(outputFormat = output?.name) else it } }

    private fun update(change: (List<SavedPrinter>) -> List<SavedPrinter>) {
        val next = change(state.value)
        save(next)
        state.value = next
    }

    private fun load(): List<SavedPrinter> {
        val bytes = storage.read() ?: return emptyList()
        return try {
            json.decodeFromString<PrinterFile>(bytes.decodeToString()).printers
        } catch (e: Exception) {
            storage.setAsideUnreadable()
            emptyList()
        }
    }

    private fun save(list: List<SavedPrinter>) {
        storage.write(json.encodeToString(PrinterFile.serializer(), PrinterFile(printers = list)).toByteArray())
    }
}
