package io.github.zsozso01.platen.job

import android.content.Context
import io.github.zsozso01.platen.core.engine.CancelToken
import io.github.zsozso01.platen.core.engine.JobProtocol
import io.github.zsozso01.platen.core.engine.JobSubmission
import io.github.zsozso01.platen.core.engine.PrinterProbe
import io.github.zsozso01.platen.core.model.JobEvent
import java.io.File

/**
 * Debug builds only, and only when switched on: a copy of each job document in the app's external files
 * (`Android/data/<app>/files/capture/`), so the exact bytes can be pulled with adb. The job itself is sent
 * unchanged.
 *
 * Off by default. It is on while the switch file [SWITCH] exists in the app's internal files
 * (`adb shell run-as <app> touch files/capture-jobs`, see docs/DEVELOPMENT.md). Only the last [KEEP]
 * captures are kept, and while the switch is off any earlier captures are deleted, so a debug build
 * does not keep printed documents indefinitely.
 */
internal object JobCapture {
    const val SWITCH = "capture-jobs"
    const val KEEP = 3

    fun wrap(context: Context, protocol: JobProtocol, log: (String) -> Unit): JobProtocol = object : JobProtocol {
        override val id: String get() = protocol.id

        override fun probe(): PrinterProbe = protocol.probe()

        override fun submit(submission: JobSubmission, cancel: CancelToken, listener: (JobEvent) -> Unit) {
            runCatching { capture(context, submission, log) }.onFailure { log("debug: capture failed: ${it.message}") }
            protocol.submit(submission, cancel, listener)
        }
    }

    private fun capture(context: Context, submission: JobSubmission, log: (String) -> Unit) {
        val dir = context.getExternalFilesDir("capture") ?: return
        if (!File(context.filesDir, SWITCH).exists()) {
            captures(dir).forEach(File::delete)
            return
        }
        val extension = submission.format.mime.substringAfterLast('/').substringAfterLast('-')
        val copy = File(dir, "job-${System.currentTimeMillis()}.$extension")
        submission.payload.copyTo(copy, overwrite = true)
        log("debug: captured ${copy.length()} bytes to ${copy.absolutePath}")
        captures(dir).drop(KEEP).forEach(File::delete)
    }

    /** The captured job documents, newest first. */
    private fun captures(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith("job-") }.orEmpty()
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
}
