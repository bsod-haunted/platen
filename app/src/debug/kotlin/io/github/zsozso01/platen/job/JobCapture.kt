package io.github.zsozso01.platen.job

import android.content.Context
import io.github.zsozso01.platen.core.engine.CancelToken
import io.github.zsozso01.platen.core.engine.JobProtocol
import io.github.zsozso01.platen.core.engine.JobSubmission
import io.github.zsozso01.platen.core.engine.PrinterProbe
import io.github.zsozso01.platen.core.model.JobEvent
import java.io.File

/**
 * Debug builds only: every job document is copied to the app's external files
 * (`Android/data/<app>/files/capture/`) before it is sent, so the exact bytes can be pulled with adb.
 * The job itself is sent unchanged.
 */
internal object JobCapture {
    fun wrap(context: Context, protocol: JobProtocol, log: (String) -> Unit): JobProtocol = object : JobProtocol {
        override val id: String get() = protocol.id

        override fun probe(): PrinterProbe = protocol.probe()

        override fun submit(submission: JobSubmission, cancel: CancelToken, listener: (JobEvent) -> Unit) {
            val dir = context.getExternalFilesDir("capture")
            if (dir != null) {
                val copy = File(dir, "job-${System.currentTimeMillis()}.${submission.format.mime.substringAfterLast('/').substringAfterLast('-')}")
                runCatching { submission.payload.copyTo(copy, overwrite = true) }
                    .onSuccess { log("debug: captured ${copy.length()} bytes to ${copy.absolutePath}") }
                    .onFailure { log("debug: capture failed: ${it.message}") }
            }
            protocol.submit(submission, cancel, listener)
        }
    }
}
