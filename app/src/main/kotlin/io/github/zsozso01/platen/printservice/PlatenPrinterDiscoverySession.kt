package io.github.zsozso01.platen.printservice

import android.os.Handler
import android.os.Looper
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrinterDiscoverySession
import io.github.zsozso01.platen.core.engine.PrinterProbe
import io.github.zsozso01.platen.core.model.PrinterState
import io.github.zsozso01.platen.data.SavedPrinter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Shows the printers the user added in Platen in the system print dialog. Discovery is deterministic:
 * whatever is in the printer store is what the system offers — no mDNS here, the system's own dialog
 * lists them under Platen's name. A printer the app no longer knows is dropped when the system
 * validates the list.
 *
 * Each printer is probed when discovery starts, so the dialog learns its real capabilities (and its
 * current state); a printer that cannot be reached is reported unavailable rather than hidden, so the
 * user can see that Platen still knows about it.
 */
internal class PlatenPrinterDiscoverySession(
    private val printers: StateFlow<List<SavedPrinter>>,
    private val scope: CoroutineScope,
    private val probe: suspend (SavedPrinter) -> PrinterProbe?,
    private val generatePrinterId: (String) -> PrinterId,
) : PrinterDiscoverySession() {
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartPrinterDiscovery(priorityList: List<PrinterId>) {
        scope.launch {
            val outcomes = coroutineScope {
                printers.value.map { printer -> async { printer to probe(printer) } }.awaitAll()
            }
            // The session's mutators all enforce the main thread; the probing happened in the background.
            mainHandler.post {
                if (!isDestroyed) addPrinters(outcomes.map { (printer, outcome) -> toPrinterInfo(printer, outcome) })
            }
        }
    }

    override fun onStopPrinterDiscovery() = Unit

    override fun onStartPrinterStateTracking(printerId: PrinterId) = Unit

    override fun onStopPrinterStateTracking(printerId: PrinterId) = Unit

    override fun onValidatePrinters(printerIds: List<PrinterId>) {
        val known = printers.value.map { it.id }.toSet()
        val stale = printerIds.filterNot { it.localId in known }
        if (stale.isNotEmpty()) removePrinters(stale)
    }

    override fun onDestroy() = Unit

    private fun toPrinterInfo(printer: SavedPrinter, outcome: PrinterProbe?): PrinterInfo {
        val printerId = generatePrinterId(printer.id)
        val status = if (outcome == null) PrinterInfo.STATUS_UNAVAILABLE else statusFor(outcome.state)
        return PrinterInfo.Builder(printerId, printer.name, status)
            .setCapabilities(toFrameworkCapabilities(printerId, outcome?.capabilities))
            .build()
    }

    private fun statusFor(state: PrinterState): Int = when (state) {
        PrinterState.PRINTING, PrinterState.STOPPED -> PrinterInfo.STATUS_BUSY
        else -> PrinterInfo.STATUS_IDLE
    }
}