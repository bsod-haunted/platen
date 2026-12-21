package io.github.zsozso01.platen.printservice

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PrintJobId
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import io.github.zsozso01.platen.PlatenApp
import io.github.zsozso01.platen.R
import io.github.zsozso01.platen.core.engine.PlanningException
import io.github.zsozso01.platen.core.engine.PrintPlanner
import io.github.zsozso01.platen.core.engine.PrinterProbe
import io.github.zsozso01.platen.core.model.JobEvent
import io.github.zsozso01.platen.data.SavedPrinter
import io.github.zsozso01.platen.job.RefCountedDocument
import io.github.zsozso01.platen.job.asSource
import io.github.zsozso01.platen.ui.failureText
import io.github.zsozso01.platen.ui.issueText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileInputStream

/**
 * Makes Platen's printers show up in Android's system print dialog, so any app can print through them.
 * The framework hands each job over as a PDF through a pipe; this service adapts that into Platen's own
 * document → planner → [io.github.zsozso01.platen.job.JobManager] pipeline, so a system job gets the
 * same rendering, imposition and progress reporting as one started from the app's own UI.
 *
 * Every [PrintJob] method must run on the main thread: the framework object is read there in
 * [onPrintJobQueued], only plain values go to the background, and the job's events come back to the
 * main thread before they touch the framework object.
 */
class PlatenPrintService : PrintService() {
    private val container get() = (application as PlatenApp).container
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Main thread only: the id of the framework job the engine is currently printing. The framework wraps
     * every callback in a fresh [PrintJob] object, so jobs are recognised by their id, not by identity.
     */
    private var runningJobId: PrintJobId? = null

    /**
     * Main thread writes, background reads: the id of the framework job the user asked to cancel. A cancel
     * can arrive while the job is still being set up (copied, probed, planned); it is remembered and
     * honoured when the job reaches the engine, instead of being dropped.
     */
    @Volatile private var cancelledJobId: PrintJobId? = null

    /** Main thread only: the framework job is blocked because Platen waits for the paper to be turned. */
    private var waitingForReload = false

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession =
        PlatenPrinterDiscoverySession(
            container.printerStore.printers,
            container.applicationScope,
            ::probePrinter,
            ::generatePrinterId,
        )

    /** Probes a saved printer for the system dialog; null when it cannot be reached. */
    private suspend fun probePrinter(printer: SavedPrinter): PrinterProbe? = withContext(Dispatchers.IO) {
        runCatching { container.printerRouter.open(printer, connectTimeoutMillis = 3_000).use { it.protocol.probe() } }.getOrNull()
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        // Main thread: read everything the framework gives us here, then do the heavy work elsewhere.
        printJob.start()
        val jobId = printJob.info.id
        val localId = printJob.info.printerId?.localId
        val printer = localId?.let { id -> container.printerStore.printers.value.firstOrNull { it.id == id } }
        if (printer == null) {
            fail(printJob, getString(R.string.printservice_printer_unknown))
            return
        }
        val request = SystemPrintRequest.from(printJob.info)
        val pipe = printJob.document.data
        val name = printJob.document.info.name.takeIf { it.isNotBlank() }
            ?: printJob.info.label.takeIf { it.isNotBlank() }
            ?: "Document"
        container.applicationScope.launch(Dispatchers.IO) { runSystemJob(printJob, jobId, printer, request, pipe, name) }
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        // Main thread. Remember the request either way: a job that has not reached the engine yet is
        // cancelled as soon as it does; the engine-running job is cancelled straight away.
        val jobId = printJob.info.id
        cancelledJobId = jobId
        if (jobId != null && jobId == runningJobId) container.jobManager.cancel()
    }

    private suspend fun runSystemJob(printJob: PrintJob, jobId: PrintJobId?, printer: SavedPrinter, request: SystemPrintRequest, pipe: ParcelFileDescriptor?, name: String) {
        val document = try {
            // The pipe is non-seekable; DocumentOpener copies it to a seekable file and owns the copy.
            // The framework keeps ownership of the pipe itself, so only the file descriptor is read from.
            pipe?.let { pfd ->
                RefCountedDocument(container.documentOpener.open(FileInputStream(pfd.fileDescriptor), name))
            } ?: throw IllegalStateException("The print job has no document")
        } catch (e: Exception) {
            fail(printJob, e.message ?: "The document could not be read")
            return
        }
        val capabilities = try {
            container.printerRouter.open(printer).use { it.protocol.probe() }.capabilities
        } catch (e: Exception) {
            document.close()
            fail(printJob, e.message ?: "The printer could not be reached")
            return
        }
        val settings = request.toPrintSettings()
        val plan = try {
            PrintPlanner.plan(document.asSource(), settings, capabilities, output = printer.output)
        } catch (e: PlanningException) {
            document.close()
            fail(printJob, e.message ?: "The document cannot be planned for this printer")
            return
        }
        if (jobId != null && cancelledJobId == jobId) {
            // The user cancelled while the job was being set up; nothing was sent, so just cancel it.
            cancelledJobId = null
            document.close()
            mainHandler.post { printJob.cancel() }
            return
        }
        val started = container.jobManager.start(
            document,
            printer,
            capabilities,
            settings,
            plan,
            onEvent = { event -> mainHandler.post { handleEvent(printJob, event) } },
        )
        if (!started) {
            document.close()
            fail(printJob, getString(R.string.printservice_job_busy))
            return
        }
        // The framework job becomes visible to cancel requests on the main thread, together with a last
        // check for a cancel that arrived while the job was starting.
        mainHandler.post {
            runningJobId = jobId
            if (jobId != null && cancelledJobId == jobId) {
                cancelledJobId = null
                container.jobManager.cancel()
            }
        }
    }

    /** Main thread: Platen's job events drive the framework job's state, so the system print UI shows what happens. */
    private fun handleEvent(printJob: PrintJob, event: JobEvent) {
        val terminal = event is JobEvent.Completed || event == JobEvent.Canceled ||
            event is JobEvent.Failed || event is JobEvent.Detached
        if (terminal) {
            runningJobId = null
            cancelledJobId = null
            waitingForReload = false
        } else if (waitingForReload) {
            // The job moved on after the reload: lift the framework block so progress and completion can land.
            waitingForReload = false
            printJob.start()
        }
        when (event) {
            JobEvent.NeedsReload -> {
                waitingForReload = true
                printJob.block(getString(R.string.printservice_blocked_reload))
            }
            is JobEvent.Completed -> printJob.complete()
            JobEvent.Canceled -> printJob.cancel()
            is JobEvent.Failed -> printJob.fail(failureText(this, event.failure))
            is JobEvent.Detached -> printJob.fail(getString(R.string.printservice_job_detached))
            is JobEvent.Attention -> printJob.setStatus(event.issues.joinToString("\n") { issueText(this, it) })
            is JobEvent.Printing -> printJob.setStatus(getString(R.string.job_printing))
            is JobEvent.Preparing -> printJob.setProgress(event.page.toFloat() / maxOf(1, event.totalPages))
            is JobEvent.Sending -> event.totalBytes?.takeIf { it > 0 }?.let {
                printJob.setProgress((event.bytesSent.toFloat() / it).coerceIn(0f, 1f))
            }
            is JobEvent.Accepted -> Unit
        }
    }

    /** [PrintJob.fail] must run on the main thread; the message is what the system print UI shows. */
    private fun fail(printJob: PrintJob, message: String) {
        container.diagnostics.log("printservice: job failed: $message")
        mainHandler.post { printJob.fail(message) }
    }
}