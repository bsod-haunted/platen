package io.github.zsozso01.platen.protocol.raster

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

/**
 * Streams an Apple Raster (`image/urf`, "UNIR") document: synchronisation word, a one-off page-count
 * block, then per page a 32-byte header and the compressed bitmap.
 *
 * The file layout and the line compression are the ones the CUPS raster library writes in its
 * `CUPS_RASTER_WRITE_APPLE` mode (CUPS `raster-stream.c`): big-endian throughout, each line prefixed by
 * a repeat count, then a modified PackBits of the line's pixels. Memory use is one line plus the repeat
 * buffer, however large the page. Usage:
 *
 * ```
 * UrfWriter(out).use { w ->
 *     w.startPage(header)
 *     repeat(header.heightPixels) { w.writeLine(nextLine()) }
 *     w.endPage()
 * }
 * ```
 */
public class UrfWriter(private val out: OutputStream) : Closeable {
    private var wroteSync = false
    private var wrotePageCount = false
    private var header: UrfPageHeader? = null
    private var linesWritten = 0
    private var previousLine: ByteArray? = null
    private var repeatCount = 0
    private val encoded = ByteArrayBuilder()

    @Throws(IOException::class)
    public fun startPage(header: UrfPageHeader) {
        check(this.header == null) { "endPage() was not called for the previous page" }
        if (!wroteSync) {
            out.write(SYNC_WORD)
            wroteSync = true
        }
        if (!wrotePageCount) {
            // The page-count block follows the sync word once per file; CUPS writes it with the first page header.
            out.write(pageCountBlock(header.totalPageCount))
            wrotePageCount = true
        }
        out.write(header.encode())
        this.header = header
        linesWritten = 0
        previousLine = null
        repeatCount = 0
    }

    /** Writes the next line, exactly `header.bytesPerLine` bytes. Identical consecutive lines are collapsed. */
    @Throws(IOException::class)
    public fun writeLine(line: ByteArray) {
        val h = checkNotNull(header) { "startPage() was not called" }
        require(line.size == h.bytesPerLine) { "Line is ${line.size} bytes, expected ${h.bytesPerLine}" }
        check(linesWritten < h.heightPixels) { "More lines than the declared height ${h.heightPixels}" }
        linesWritten++
        val previous = previousLine
        if (previous != null && repeatCount < MAX_LINE_REPEAT && previous.contentEquals(line)) {
            repeatCount++
            return
        }
        flushLine()
        previousLine = line.copyOf()
        repeatCount = 1
    }

    @Throws(IOException::class)
    public fun endPage() {
        val h = checkNotNull(header) { "startPage() was not called" }
        check(linesWritten == h.heightPixels) { "Page has $linesWritten lines but the header says ${h.heightPixels}" }
        flushLine()
        header = null
    }

    @Throws(IOException::class)
    override fun close() {
        check(header == null) { "Closed in the middle of a page" }
        out.flush()
    }

    private fun flushLine() {
        val h = header ?: return
        val line = previousLine ?: return
        encoded.reset()
        encoded.write(repeatCount - 1)
        encodeLine(line, h.bitsPerPixel / 8, encoded)
        out.write(encoded.buffer, 0, encoded.size)
        previousLine = null
        repeatCount = 0
    }

    public companion object {
        /** `UNIR`, the Apple Raster synchronisation word. */
        public val SYNC_WORD: ByteArray = byteArrayOf(0x55, 0x4E, 0x49, 0x52)

        private const val MAX_LINE_REPEAT = 256
        private const val MAX_RUN = 128

        /** The 8-byte block after the sync word: `AST`, a zero byte, then the total page count, big-endian. */
        internal fun pageCountBlock(totalPages: Int): ByteArray {
            val block = ByteArray(8)
            block[0] = 'A'.code.toByte()
            block[1] = 'S'.code.toByte()
            block[2] = 'T'.code.toByte()
            block[3] = 0
            block[4] = (totalPages ushr 24).toByte()
            block[5] = (totalPages ushr 16).toByte()
            block[6] = (totalPages ushr 8).toByte()
            block[7] = totalPages.toByte()
            return block
        }

        /**
         * Modified PackBits encoding of one line, byte for byte what CUPS's `cups_raster_write()` produces
         * (CUPS `raster-stream.c`): runs of 2 to 128 equal pixels are `count-1` followed by the pixel;
         * sequences of differing pixels are `257-count` followed by the pixels; a lone pixel left at the end
         * of the line is control 0 plus the pixel. Control 128 ("clear to end of line") is never emitted.
         *
         * A unit is [unit] bytes — one pixel.
         */
        internal fun encodeLine(line: ByteArray, unit: Int, out: ByteArrayBuilder) {
            val units = line.size / unit

            fun same(a: Int, b: Int): Boolean {
                val ao = a * unit
                val bo = b * unit
                for (k in 0 until unit) if (line[ao + k] != line[bo + k]) return false
                return true
            }

            var i = 0 // index of the first pixel of the current group
            while (i < units) {
                val start = i
                i += 1
                if (i == units) {
                    // A single pixel at the end of the line.
                    out.write(0)
                    out.write(line, start * unit, unit)
                } else if (same(start, i)) {
                    // A sequence of repeating pixels...
                    var count = 2
                    while (count < MAX_RUN && i < units - 1 && same(i, i + 1)) {
                        count++
                        i++
                    }
                    out.write(count - 1)
                    out.write(line, start * unit, unit)
                    i += 1
                } else {
                    // A sequence of non-repeating pixels...
                    var count = 1
                    while (count < MAX_RUN && i < units - 1 && !same(i, i + 1)) {
                        count++
                        i++
                    }
                    if (i >= units - 1 && count < MAX_RUN) {
                        count++
                        i++
                    }
                    out.write(257 - count)
                    out.write(line, start * unit, count * unit)
                }
            }
        }
    }
}
