package io.github.zsozso01.platen.route.usb

import io.github.zsozso01.platen.core.engine.ByteChannel
import io.github.zsozso01.platen.core.engine.CancelToken
import io.github.zsozso01.platen.core.engine.JobSubmission
import io.github.zsozso01.platen.core.model.JobEvent
import io.github.zsozso01.platen.core.model.PrintFailure
import io.github.zsozso01.platen.protocol.pjl.Pjl
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * Sends an Apple Raster document over the classic USB printer interface: the URF bytes themselves,
 * then the UEL job-end marker that tells the printer the job is over.
 *
 * There is no PJL around it — no header, no queries, no job tracking. The completion semantics are
 * the classic "everything the port accepted" ones, the same as a RAW-mode PJL job. The UEL trailer
 * (`ESC %-12345X`) is what closes the job on the printer: without it a printer may sit waiting for
 * the rest of a job that will never come. The printers this was verified on are listed in docs/printers.
 */
internal class UrfUsbSender(
    private val open: () -> ByteChannel,
    private val ioFailure: (IOException) -> PrintFailure,
    private val writeChunkBytes: Int,
    private val trace: (String) -> Unit,
    /**
     * Sends the printer class `SOFT_RESET`, so the printer drops a half-received raster. Best effort;
     * returns false if it could not be sent.
     */
    private val softReset: () -> Boolean = { false },
) {
    /** `ESC %-12345X` — PJL's Universal Exit Language, reused as the job-end marker. */
    private val uel = Pjl.UEL.toByteArray(Charsets.ISO_8859_1)

    fun send(submission: JobSubmission, cancel: CancelToken, listener: (JobEvent) -> Unit) {
        val total = submission.payload.length()
        try {
            listener(JobEvent.Sending(0, total))
            val ch = open()
            cancel.onCancel { runCatching { ch.close() } }

            try {
                var sent = 0L
                FileInputStream(submission.payload).use { input ->
                    val chunk = ByteArray(writeChunkBytes)
                    while (true) {
                        if (cancel.isCancelled) throw CancellationException()
                        val n = input.read(chunk)
                        if (n < 0) break
                        ch.write(chunk, 0, n)
                        sent += n
                        listener(JobEvent.Sending(sent, total))
                    }
                }

                // The job-end marker. It is PJL's, and that is deliberate: it is the one end-of-job
                // signal every printer that accepts a URF job over this interface also understands.
                ch.write(uel, 0, uel.size)
            } finally {
                // Closing releases the USB interface; a close that fails after the bytes went out
                // must not fail the job.
                runCatching { ch.close() }
            }

            trace("done: the URF document and its UEL end marker went to the port")
            listener(JobEvent.Accepted(null))
            listener(JobEvent.Completed.SENT)
        } catch (e: CancellationException) {
            cancelled(listener)
        } catch (e: IOException) {
            if (cancel.isCancelled) cancelled(listener) else listener(JobEvent.Failed(ioFailure(e)))
        }
    }

    /**
     * The data stopped half way. A raster page has no end marker a printer could find in the middle of it,
     * so a UEL alone would be read as more pixels: on a fresh connection the printer is first told to drop
     * what it has (`SOFT_RESET`), then the UEL closes the job, as for a cancelled PJL job.
     */
    private fun cancelled(listener: (JobEvent) -> Unit) {
        runCatching {
            open().use { ch ->
                val reset = runCatching(softReset).getOrDefault(false)
                trace(if (reset) "cancel: the printer was told to drop the partial job (SOFT_RESET)" else "cancel: SOFT_RESET could not be sent")
                ch.write(uel, 0, uel.size)
            }
        }
        trace("cancel: the job was closed with a UEL on a fresh connection")
        listener(JobEvent.Canceled)
    }
}