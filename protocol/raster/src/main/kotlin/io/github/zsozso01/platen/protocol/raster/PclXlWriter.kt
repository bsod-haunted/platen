package io.github.zsozso01.platen.protocol.raster

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

/**
 * Streams a PCL XL (PCL 6) document made of raster pages. Each page is the sheet's pixels at one pixel per
 * user unit, so the printer prints each pixel where the rasterizer put it; white is not sent at all.
 *
 * The stream is written from HP's *PCL XL Feature Reference* (protocol class 2.0, plus the class 2.1
 * `eDeltaRowCompression` when [deltaRow] is on):
 *
 * ```
 * ) HP-PCL XL;2;1;Comment Platen<LF>
 * BeginSession   UnitsPerMeasure = dpi x dpi, Measure = eInch, ErrorReport = eErrorPage
 * OpenDataSource SourceType = eDefaultDataSource, DataOrg = eBinaryLowByteFirst
 *   BeginPage    Orientation = ePortraitOrientation, MediaSize | CustomMediaSize, SimplexPageMode | DuplexPageMode + DuplexPageSide
 *     SetColorSpace, SetROP (source copy)
 *     for every band of rows that is not all white:
 *       SetCursor (0, first row of the band)
 *       BeginImage ColorMapping = eDirectPixel, ColorDepth = e8Bit, SourceWidth, SourceHeight, DestinationSize
 *         ReadImage StartLine = 0, BlockHeight = band height, CompressMode = eRLECompression | eDeltaRowCompression
 *       EndImage
 *   EndPage
 * CloseDataSource
 * EndSession
 * ```
 *
 * **Bands.** The page starts white and the images are painted with the source-copy ROP, so rows that are
 * all white need not be sent. Consecutive rows that are not white, with white gaps shorter than
 * [MIN_WHITE_GAP] rows folded in, form one band of at most [MAX_BAND_BYTES] bytes, sent as one image with exactly
 * one `ReadImage` block. One block per image means the delta-row seed (zero at the start of the image's
 * data) never has to carry over from one block to the next, so nothing depends on how a printer handles
 * that.
 *
 * **Compression.** Every image row is padded to a multiple of four bytes. A band is compressed with
 * `eRLECompression` (PackBits, runs never crossing a row) and, when [deltaRow] is on, also with
 * `eDeltaRowCompression`, and the smaller is sent. Delta rows make repeated and nearly repeated rows almost
 * free; PackBits wins on a band's first rows and on noise. With [deltaRow] off the stream is pure
 * protocol class 2.0, for printers older than class 2.1.
 *
 * Memory use is one band of rows and its two encodings. Usage:
 *
 * ```
 * PclXlWriter(out, resolutionDpi = 600).use { w ->
 *     w.startPage(page)
 *     repeat(page.heightPixels) { w.writeLine(nextLine()) }
 *     w.endPage()
 * }
 * ```
 *
 * Copies, paper tray and output bin are not written into the stream: a job that needs them carries them
 * in its PJL header or its IPP attributes, so a count is never applied twice.
 */
public class PclXlWriter(
    private val out: OutputStream,
    private val resolutionDpi: Int,
    private val deltaRow: Boolean = true,
    /** Rows per band; null sizes bands by [MAX_BAND_BYTES]. */
    private val bandRows: Int? = null,
) : Closeable {
    private val token = ByteArrayBuilder(256)
    private val rle = ByteArrayBuilder()
    private val delta = ByteArrayBuilder()
    private var sessionOpen = false
    private var page: PclXlPage? = null
    private var linesWritten = 0
    private var closed = false

    // The band being collected: padded rows, the page row of its first row, and white rows seen after it.
    private var band = ByteArray(0)
    private var paddedBytes = 0
    private var bandStart = 0
    private var bandLines = 0
    private var whiteRun = 0
    private var rowsPerBand = 0

    init {
        require(resolutionDpi in 1..MAX_DIMENSION) { "Resolution $resolutionDpi dpi is outside 1..$MAX_DIMENSION" }
        require(bandRows == null || bandRows in 1..MAX_DIMENSION) { "Band of $bandRows rows is outside 1..$MAX_DIMENSION" }
    }

    @Throws(IOException::class)
    public fun startPage(page: PclXlPage) {
        check(!closed) { "The writer is closed" }
        check(this.page == null) { "endPage() was not called for the previous page" }
        if (!sessionOpen) beginSession()

        // BeginPage
        ubyte(PclXl.Enum.PORTRAIT, PclXl.Attr.ORIENTATION)
        when (val size = page.mediaSize) {
            is PclXlMediaSize.Standard -> ubyte(size.size.value, PclXl.Attr.MEDIA_SIZE)
            is PclXlMediaSize.Custom -> {
                real32Xy(size.widthInches, size.heightInches, PclXl.Attr.CUSTOM_MEDIA_SIZE)
                ubyte(PclXl.Enum.MEASURE_INCH, PclXl.Attr.CUSTOM_MEDIA_SIZE_UNITS)
            }
        }
        val duplex = page.duplex
        if (duplex == null) {
            ubyte(PclXl.Enum.SIMPLEX_FRONT_SIDE, PclXl.Attr.SIMPLEX_PAGE_MODE)
        } else {
            ubyte(if (duplex.shortEdge) PclXl.Enum.DUPLEX_HORIZONTAL_BINDING else PclXl.Enum.DUPLEX_VERTICAL_BINDING, PclXl.Attr.DUPLEX_PAGE_MODE)
            ubyte(if (duplex.back) PclXl.Enum.BACK_MEDIA_SIDE else PclXl.Enum.FRONT_MEDIA_SIDE, PclXl.Attr.DUPLEX_PAGE_SIDE)
        }
        op(PclXl.Op.BEGIN_PAGE)

        ubyte(page.colorSpace.value, PclXl.Attr.COLOR_SPACE)
        op(PclXl.Op.SET_COLOR_SPACE)
        ubyte(PclXl.Enum.ROP_SOURCE_COPY, PclXl.Attr.ROP3)
        op(PclXl.Op.SET_ROP)
        flushTokens()

        this.page = page
        paddedBytes = PclXl.paddedRowBytes(page.bytesPerLine)
        rowsPerBand = (bandRows ?: (MAX_BAND_BYTES / paddedBytes)).coerceIn(1, page.heightPixels)
        if (band.size < rowsPerBand * paddedBytes) band = ByteArray(rowsPerBand * paddedBytes)
        linesWritten = 0
        bandLines = 0
        whiteRun = 0
    }

    /** Writes the next row, exactly `page.bytesPerLine` bytes. */
    @Throws(IOException::class)
    public fun writeLine(line: ByteArray) {
        val p = checkNotNull(page) { "startPage() was not called" }
        require(line.size == p.bytesPerLine) { "Line is ${line.size} bytes, expected ${p.bytesPerLine}" }
        check(linesWritten < p.heightPixels) { "More lines than the declared height ${p.heightPixels}" }
        val row = linesWritten++
        if (isWhite(line)) {
            whiteRun++
            if (bandLines > 0 && whiteRun >= MIN_WHITE_GAP) flushBand()
            return
        }
        if (bandLines > 0 && whiteRun > 0) {
            // A short white gap stays inside the band: a new image would cost more than the white rows.
            val whiteRow = ByteArray(p.bytesPerLine) { WHITE }
            repeat(whiteRun) { addToBand(whiteRow, row - whiteRun + it) }
        }
        whiteRun = 0
        addToBand(line, row)
    }

    @Throws(IOException::class)
    public fun endPage() {
        val p = checkNotNull(page) { "startPage() was not called" }
        check(linesWritten == p.heightPixels) { "Page has $linesWritten lines but the header says ${p.heightPixels}" }
        flushBand()
        op(PclXl.Op.END_PAGE)
        flushTokens()
        page = null
    }

    /** Ends the session. A writer that was given no page writes nothing at all. */
    @Throws(IOException::class)
    override fun close() {
        if (closed) return
        check(page == null) { "Closed in the middle of a page" }
        closed = true
        if (sessionOpen) {
            op(PclXl.Op.CLOSE_DATA_SOURCE)
            op(PclXl.Op.END_SESSION)
            flushTokens()
        }
        out.flush()
    }

    private fun beginSession() {
        out.write((if (deltaRow) PclXl.STREAM_HEADER_2_1 else PclXl.STREAM_HEADER).toByteArray(Charsets.US_ASCII))
        uint16Xy(resolutionDpi, resolutionDpi, PclXl.Attr.UNITS_PER_MEASURE)
        ubyte(PclXl.Enum.MEASURE_INCH, PclXl.Attr.MEASURE)
        ubyte(PclXl.Enum.ERROR_PAGE, PclXl.Attr.ERROR_REPORT)
        op(PclXl.Op.BEGIN_SESSION)
        ubyte(PclXl.Enum.SOURCE_DEFAULT, PclXl.Attr.SOURCE_TYPE)
        ubyte(PclXl.Enum.DATA_LOW_BYTE_FIRST, PclXl.Attr.DATA_ORG)
        op(PclXl.Op.OPEN_DATA_SOURCE)
        sessionOpen = true
    }

    private fun addToBand(line: ByteArray, row: Int) {
        if (bandLines == rowsPerBand) flushBand()
        if (bandLines == 0) bandStart = row
        val offset = bandLines * paddedBytes
        System.arraycopy(line, 0, band, offset, line.size)
        // The padding bytes are never painted; zero keeps them cheap in both encodings.
        band.fill(0, offset + line.size, offset + paddedBytes)
        bandLines++
    }

    private fun flushBand() {
        if (bandLines == 0) return
        val p = checkNotNull(page)
        rle.reset()
        for (r in 0 until bandLines) encodeRow(band, r * paddedBytes, paddedBytes, rle)
        val useDelta = deltaRow && encodeDeltaBand(band, bandLines, paddedBytes, delta) && delta.size < rle.size
        val data = if (useDelta) delta else rle

        sint16Xy(0, bandStart, PclXl.Attr.POINT)
        op(PclXl.Op.SET_CURSOR)
        ubyte(PclXl.Enum.DIRECT_PIXEL, PclXl.Attr.COLOR_MAPPING)
        ubyte(PclXl.Enum.COLOR_DEPTH_8, PclXl.Attr.COLOR_DEPTH)
        uint16(p.widthPixels, PclXl.Attr.SOURCE_WIDTH)
        uint16(bandLines, PclXl.Attr.SOURCE_HEIGHT)
        uint16Xy(p.widthPixels, bandLines, PclXl.Attr.DESTINATION_SIZE)
        op(PclXl.Op.BEGIN_IMAGE)
        uint16(0, PclXl.Attr.START_LINE)
        uint16(bandLines, PclXl.Attr.BLOCK_HEIGHT)
        ubyte(if (useDelta) PclXl.Enum.DELTA_ROW_COMPRESSION else PclXl.Enum.RLE_COMPRESSION, PclXl.Attr.COMPRESS_MODE)
        op(PclXl.Op.READ_IMAGE)
        token.write(PclXl.Tag.DATA_LENGTH)
        le32(data.size)
        flushTokens()
        out.write(data.buffer, 0, data.size)
        op(PclXl.Op.END_IMAGE)
        bandLines = 0
    }

    private fun isWhite(line: ByteArray): Boolean {
        for (b in line) if (b != WHITE) return false
        return true
    }

    // --- tokens ---------------------------------------------------------------------------------------

    private fun flushTokens() {
        out.write(token.buffer, 0, token.size)
        token.reset()
    }

    private fun op(code: Int) = token.write(code)

    private fun attr(id: Int) {
        token.write(PclXl.Tag.ATTR_UBYTE)
        token.write(id)
    }

    private fun ubyte(value: Int, id: Int) {
        token.write(PclXl.Tag.UBYTE)
        token.write(value)
        attr(id)
    }

    private fun uint16(value: Int, id: Int) {
        token.write(PclXl.Tag.UINT16)
        le16(value)
        attr(id)
    }

    private fun uint16Xy(x: Int, y: Int, id: Int) {
        token.write(PclXl.Tag.UINT16_XY)
        le16(x)
        le16(y)
        attr(id)
    }

    private fun sint16Xy(x: Int, y: Int, id: Int) {
        token.write(PclXl.Tag.SINT16_XY)
        le16(x)
        le16(y)
        attr(id)
    }

    private fun real32Xy(x: Float, y: Float, id: Int) {
        token.write(PclXl.Tag.REAL32_XY)
        le32(java.lang.Float.floatToIntBits(x))
        le32(java.lang.Float.floatToIntBits(y))
        attr(id)
    }

    private fun le16(value: Int) {
        token.write(value and 0xFF)
        token.write((value ushr 8) and 0xFF)
    }

    private fun le32(value: Int) {
        le16(value and 0xFFFF)
        le16(value ushr 16)
    }

    public companion object {
        /**
         * The most uncompressed bytes in one band, and so in one image and one `ReadImage` block: large enough to
         * spread a band's first row, which delta rows encode against a seed of zeros and so costs about as much as
         * the raw row, over many cheap repeated rows (about 1700 rows of A4 grey at 300 dpi, 280 of colour at
         * 600 dpi); small enough that neither Platen nor the printer has to hold more than a few megabytes of it.
         */
        public const val MAX_BAND_BYTES: Int = 4 * 1024 * 1024

        /** White rows that end a band. A shorter white gap is sent inside the band, which is cheaper than a new image. */
        public const val MIN_WHITE_GAP: Int = 4

        /** The largest width, height or resolution: image sizes are 16-bit, and the cursor that places a band is signed 16-bit. */
        public const val MAX_DIMENSION: Int = 0x7FFF

        private const val WHITE: Byte = -1
        private const val MAX_RUN = 128

        /** Largest delta-row command run: three bits of count, 1 to 8 bytes. */
        private const val MAX_DELTA_RUN = 8

        /** Offsets from 31 on continue in extra bytes. */
        private const val DELTA_OFFSET_ESCAPE = 31

        /**
         * PackBits, the run-length encoding of `eRLECompression`, of one padded row: a control byte `n` of 0
         * to 127 is followed by `n + 1` literal bytes; a control byte of -1 to -127 (255 to 129) is followed by
         * one byte repeated `1 - n` times (2 to 128). Control -128 is never written. Runs of two equal bytes
         * inside a literal sequence are kept literal, since splitting them would not make the row shorter.
         */
        internal fun encodeRow(row: ByteArray, from: Int, length: Int, out: ByteArrayBuilder) {
            val n = from + length
            var i = from
            while (i < n) {
                // A run of at least three equal bytes is worth a repeat code.
                var run = 1
                while (i + run < n && run < MAX_RUN && row[i + run] == row[i]) run++
                if (run >= 3 || (run == 2 && i + run == n)) {
                    out.write(257 - run) // = -(run - 1) as an unsigned byte
                    out.write(row[i].toInt() and 0xFF)
                    i += run
                    continue
                }
                // Literal bytes up to the next run of three, the end of the row, or 128 bytes.
                val start = i
                while (i < n && i - start < MAX_RUN) {
                    if (i + 2 < n && row[i] == row[i + 1] && row[i] == row[i + 2]) break
                    i++
                }
                val count = i - start
                out.write(count - 1)
                out.write(row, start, count)
            }
        }

        internal fun encodeRow(row: ByteArray, out: ByteArrayBuilder) = encodeRow(row, 0, row.size, out)

        /**
         * Delta-row encoding (`eDeltaRowCompression`) of [rows] padded rows of [length] bytes, each against
         * the row before it; the first against a seed row of zeros. Each row is a two-byte length, low byte
         * first, followed by commands: a command byte holds the count of bytes to replace less one in its top
         * three bits (1 to 8 bytes) and the offset from the end of the previous replacement in its low five;
         * an offset of 31 or more continues in further bytes, each 255 adding 255 and the first smaller byte
         * ending it; the replacement bytes follow. An unchanged row is a length of zero.
         *
         * Returns false, leaving [out] incomplete, when a row's commands would not fit the two-byte length.
         */
        internal fun encodeDeltaBand(band: ByteArray, rows: Int, length: Int, out: ByteArrayBuilder): Boolean {
            out.reset()
            val zero = ByteArray(length)
            for (r in 0 until rows) {
                val cur = r * length
                val seed = if (r == 0) zero else band
                val seedFrom = if (r == 0) 0 else cur - length
                val lengthAt = out.size
                out.write(0)
                out.write(0)
                var pos = 0 // first byte not yet covered by a replacement
                var i = 0
                while (i < length) {
                    if (band[cur + i] == seed[seedFrom + i]) {
                        i++
                        continue
                    }
                    val start = i
                    while (i < length && i - start < MAX_DELTA_RUN && band[cur + i] != seed[seedFrom + i]) i++
                    val count = i - start
                    val offset = start - pos
                    out.write(((count - 1) shl 5) or minOf(offset, DELTA_OFFSET_ESCAPE))
                    if (offset >= DELTA_OFFSET_ESCAPE) {
                        var rest = offset - DELTA_OFFSET_ESCAPE
                        while (rest >= 255) {
                            out.write(255)
                            rest -= 255
                        }
                        out.write(rest)
                    }
                    out.write(band, cur + start, count)
                    pos = i
                }
                val rowBytes = out.size - lengthAt - 2
                if (rowBytes > 0xFFFF) return false
                out.patch(lengthAt, rowBytes and 0xFF)
                out.patch(lengthAt + 1, rowBytes ushr 8)
            }
            return true
        }
    }
}
