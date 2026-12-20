package io.github.zsozso01.platen.job

import android.content.Context
import io.github.zsozso01.platen.core.engine.JobProtocol

/** Release builds keep no copy of a job: see the debug variant of this file. */
internal object JobCapture {
    @Suppress("UNUSED_PARAMETER")
    fun wrap(context: Context, protocol: JobProtocol, log: (String) -> Unit): JobProtocol = protocol
}
