package io.github.zsozso01.platen.protocol.raster

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

/**
 * Streams a PCL XL (PCL 6) document made of raster pages: per page one image as large as the page,
 * placed at its top left corner at one pixel per user unit, so the printer prints each pixel where the
 * rasterizer put it.
 *
 * The stream is written from HP's *PCL XL Feature Reference, Protocol Class 2.0*:
 *
 * ```
 * ) HP-PCL XL;2;0;Comment Platen<LF>
 * BeginSession   UnitsPerMeasure = dpi x dpi, Measure = eInch, ErrorReport = eErrorPage
 * OpenDataSource SourceType = eDefaultDataSource, DataOrg = eBinaryLowByteFirst
 *   BeginPage    Orientation = ePortraitOrientation, MediaSize | CustomMediaSize, SimplexPageMode | DuplexPageMode + DuplexPageSide
 *     SetColorSpace, SetROP (source copy), SetCursor (0, 0)
 *     BeginImage ColorMapping = eDirectPixel, ColorDepth = e8Bit, SourceWidth, SourceHeight, DestinationSize
 *       ReadImage StartLine, BlockHeight, CompressMode = eRLECompression, followed by the block's data
 *       ...
 *     EndImage
 *   EndPage
 * CloseDataSource
 * EndSession
 * ```
 *
 * Every image row is padded to a multiple of four bytes, then each block of rows is compressed with the
 * run-length encoding PCL XL calls `eRLECompression` (PackBits). Runs never cross a row, so a decoder
 * that decompresses row by row and one that decompresses the whole block read the same pixels. Memory use
 * is one block of rows. Usage:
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
    private val blockRows: Int = DEFAULT_BLOCK_ROWS,
) : Closeable {
    private val token = ByteArrayBuilder(256)
    private val block = ByteArrayBuilder()
    private var sessionOpen = false
    private var page: PclXlPage? = null
    private var paddedLine = ByteArray(0)
    private var linesWritten = 0
    private var blockStart = 0
    private var blockLines = 0
    private var closed = false

    init {
        require(resolutionDpi in 1..MAX_DIMENSION) { "Resolution $resolutionDpi dpi is outside 1..$MAX_DIMENSION" }
        require(blockRows in 1..MAX_DIMENSION) { "Block of $blockRows rows is outside 1..$MAX_DIMENSION" }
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
        sint16Xy(0, 0, PclXl.Attr.POINT)
        op(PclXl.Op.SET_CURSOR)

        ubyte(PclXl.Enum.DIRECT_PIXEL, PclXl.Attr.COLOR_MAPPING)
        ubyte(PclXl.Enum.COLOR_DEPTH_8, PclXl.Attr.COLOR_DEPTH)
        uint16(page.widthPixels, PclXl.Attr.SOURCE_WIDTH)
        uint16(page.heightPixels, PclXl.Attr.SOURCE_HEIGHT)
        uint16Xy(page.widthPixels, page.heightPixels, PclXl.Attr.DESTINATION_SIZE)
        op(PclXl.Op.BEGIN_IMAGE)
        flushTokens()

        this.page = page
        paddedLine = ByteArray(PclXl.paddedRowBytes(page.bytesPerLine))
        linesWritten = 0
        blockStart = 0
        blockLines = 0
        block.reset()
    }

    /** Writes the next row, exactly `page.bytesPerLine` bytes. */
    @Throws(IOException::class)
    public fun writeLine(line: ByteArray) {
        val p = checkNotNull(page) { "startPage() was not called" }
        require(line.size == p.bytesPerLine) { "Line is ${line.size} bytes, expected ${p.bytesPerLine}" }
        check(linesWritten < p.heightPixels) { "More lines than the declared height ${p.heightPixels}" }
        System.arraycopy(line, 0, paddedLine, 0, line.size)
        // The padding bytes stay zero: they are never painted.
        encodeRow(paddedLine, block)
        linesWritten++
        blockLines++
        if (blockLines == blockRows) flushBlock()
    }

    @Throws(IOException::class)
    public fun endPage() {
        val p = checkNotNull(page) { "startPage() was not called" }
        check(linesWritten == p.heightPixels) { "Page has $linesWritten lines but the header says ${p.heightPixels}" }
        flushBlock()
        op(PclXl.Op.END_IMAGE)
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
        out.write(PclXl.STREAM_HEADER.toByteArray(Charsets.US_ASCII))
        uint16Xy(resolutionDpi, resolutionDpi, PclXl.Attr.UNITS_PER_MEASURE)
        ubyte(PclXl.Enum.MEASURE_INCH, PclXl.Attr.MEASURE)
        ubyte(PclXl.Enum.ERROR_PAGE, PclXl.Attr.ERROR_REPORT)
        op(PclXl.Op.BEGIN_SESSION)
        ubyte(PclXl.Enum.SOURCE_DEFAULT, PclXl.Attr.SOURCE_TYPE)
        ubyte(PclXl.Enum.DATA_LOW_BYTE_FIRST, PclXl.Attr.DATA_ORG)
        op(PclXl.Op.OPEN_DATA_SOURCE)
        sessionOpen = true
    }

    private fun flushBlock() {
        if (blockLines == 0) return
        uint16(blockStart, PclXl.Attr.START_LINE)
        uint16(blockLines, PclXl.Attr.BLOCK_HEIGHT)
        ubyte(PclXl.Enum.RLE_COMPRESSION, PclXl.Attr.COMPRESS_MODE)
        op(PclXl.Op.READ_IMAGE)
        token.write(PclXl.Tag.DATA_LENGTH)
        le32(block.size)
        flushTokens()
        out.write(block.buffer, 0, block.size)
        block.reset()
        blockStart += blockLines
        blockLines = 0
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
        /** Image rows per `ReadImage` block: small enough for printers with little memory, large enough to keep the overhead negligible. */
        public const val DEFAULT_BLOCK_ROWS: Int = 64

        /** The largest width, height or resolution: the attributes that carry them are 16-bit. */
        public const val MAX_DIMENSION: Int = 0xFFFF

        private const val MAX_RUN = 128

        /**
         * PackBits, the run-length encoding of `eRLECompression`, of one padded row: a control byte `n` of 0
         * to 127 is followed by `n + 1` literal bytes; a control byte of -1 to -127 (255 to 129) is followed by
         * one byte repeated `1 - n` times (2 to 128). Control -128 is never written. Runs of two equal bytes
         * inside a literal sequence are kept literal, since splitting them would not make the row shorter.
         */
        internal fun encodeRow(row: ByteArray, out: ByteArrayBuilder) {
            val n = row.size
            var i = 0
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
    }
}
