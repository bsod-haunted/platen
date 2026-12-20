package io.github.zsozso01.platen.protocol.raster

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** The input is not valid Apple Raster. */
public class UrfRasterException(message: String) : IOException(message)

/**
 * Reads Apple Raster (`image/urf`) back. Used by tests and for previews. Hardened: page dimensions are
 * bounded and every length is checked, so a hostile file cannot make it allocate more than one line.
 *
 * The file layout is what [UrfWriter] produces and what the CUPS raster reader accepts: `UNIR` sync, the
 * one-off `AST` page-count block, then per page a 32-byte header and the compressed bitmap.
 */
public class UrfReader(private val input: InputStream) {
    private var syncChecked = false
    private var current: UrfPageHeader? = null
    private var rowsRead = 0
    private var repeatLeft = 0
    private var lastLine: ByteArray? = null

    /** Moves to the next page and returns its header, or null at the end of the file. */
    @Throws(IOException::class)
    public fun nextPage(): UrfPageHeader? {
        current?.let { skipRemainingRows(it) }
        if (!syncChecked) {
            val sync = readFully(4, allowEofAtStart = true) ?: return null
            if (!sync.contentEquals(UrfWriter.SYNC_WORD)) throw UrfRasterException("missing UNIR synchronisation word")
            val magic = readFully(4)!!
            if (magic[0] != 'A'.code.toByte() || magic[1] != 'S'.code.toByte() || magic[2] != 'T'.code.toByte()) {
                throw UrfRasterException("missing page-count block after the sync word")
            }
            readUInt32() // the total page count; like CUPS, the reader does not need it
            syncChecked = true
        }
        val raw = readFully(UrfPageHeader.SIZE, allowEofAtStart = true) ?: return null
        val header = UrfPageHeader.decode(raw) { throw UrfRasterException(it) }
        current = header
        rowsRead = 0
        repeatLeft = 0
        lastLine = null
        return header
    }

    /** Reads the next uncompressed line of the current page, or null after the last line. */
    @Throws(IOException::class)
    public fun readLine(): ByteArray? {
        val h = checkNotNull(current) { "nextPage() was not called" }
        if (rowsRead >= h.heightPixels) return null
        if (repeatLeft == 0) {
            val repeat = readByte() + 1
            val line = decodeLine(h)
            lastLine = line
            repeatLeft = repeat
        }
        repeatLeft--
        rowsRead++
        return lastLine!!.copyOf()
    }

    private fun skipRemainingRows(h: UrfPageHeader) {
        while (rowsRead < h.heightPixels) readLine()
    }

    private fun decodeLine(h: UrfPageHeader): ByteArray {
        val unit = h.bitsPerPixel / 8
        val total = h.bytesPerLine
        val line = ByteArray(total)
        var pos = 0
        while (pos < total) {
            val control = readByte()
            if (control <= 127) {
                val bytes = (control + 1) * unit
                if (bytes > total - pos) throw UrfRasterException("run overruns the line")
                val pixel = readFully(unit)!!
                var written = 0
                while (written < bytes) {
                    System.arraycopy(pixel, 0, line, pos + written, unit)
                    written += unit
                }
                pos += bytes
            } else if (control == 128) {
                // "Clear to end of line": fill with the colour space's white, as the CUPS reader does.
                java.util.Arrays.fill(line, pos, total, whiteByte(h.colorSpace))
                pos = total
            } else {
                val count = 257 - control
                val bytes = count * unit
                if (bytes > total - pos) throw UrfRasterException("literal run overruns the line")
                val data = readFully(bytes)!!
                System.arraycopy(data, 0, line, pos, bytes)
                pos += bytes
            }
        }
        return line
    }

    /**
     * The byte value of white in [space]: 0xFF in the light-based grey and RGB spaces, 0x00 in the ink and
     * other spaces (CMYK, CIE Lab), where 0 means no ink.
     */
    private fun whiteByte(space: UrfColorSpace): Byte = when (space) {
        UrfColorSpace.STANDARD_GRAY, UrfColorSpace.GRAY, UrfColorSpace.SRGB, UrfColorSpace.RGB, UrfColorSpace.ADOBE_RGB -> 0xFF.toByte()
        UrfColorSpace.CMYK, UrfColorSpace.CIELAB -> 0x00
    }

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw EOFException("unexpected end of Apple Raster data")
        return b
    }

    private fun readUInt32(): Int {
        var value = 0
        repeat(4) { value = (value shl 8) or readByte() }
        return value
    }

    private fun readFully(n: Int, allowEofAtStart: Boolean = false): ByteArray? {
        val bytes = ByteArray(n)
        var read = 0
        while (read < n) {
            val r = input.read(bytes, read, n - read)
            if (r < 0) {
                if (read == 0 && allowEofAtStart) return null
                throw EOFException("unexpected end of Apple Raster data")
            }
            read += r
        }
        return bytes
    }
}
