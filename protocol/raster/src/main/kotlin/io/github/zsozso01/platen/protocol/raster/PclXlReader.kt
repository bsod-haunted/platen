package io.github.zsozso01.platen.protocol.raster

import java.io.IOException
import java.io.InputStream

/** The input is not PCL XL that this reader understands. */
public class PclXlException(message: String) : IOException(message)

/** One value of a PCL XL attribute: its data type tag and its elements, widened to [Double]. */
public class PclXlValue internal constructor(
    /** The data type tag, for example `0xC1` for `uint16`. */
    public val tag: Int,
    public val elements: DoubleArray,
) {
    /** The value as an integer, for a scalar. */
    public val int: Int get() = elements.single().toInt()

    override fun toString(): String = "0x%02X%s".format(tag, elements.joinToString(prefix = "[", postfix = "]"))
}

/** One operator with the attributes written before it and, for operators that take one, its embedded data. */
public class PclXlOperator internal constructor(
    public val code: Int,
    public val attributes: Map<Int, PclXlValue>,
    public val data: ByteArray?,
) {
    public fun int(attribute: Int): Int? = attributes[attribute]?.int

    override fun toString(): String = "0x%02X %s".format(code, attributes.entries.joinToString { "0x%02X=%s".format(it.key, it.value) })
}

/** One image of a page: where `SetCursor` put its top left corner, and its pixels, rows without padding. */
public class PclXlImage internal constructor(
    public val x: Int,
    public val y: Int,
    public val widthPixels: Int,
    public val heightPixels: Int,
    public val rows: List<ByteArray>,
)

/** A decoded raster page: what `BeginPage` said and the images painted on it, in order. */
public class PclXlRasterPage internal constructor(
    public val beginPage: PclXlOperator,
    public val resolutionDpi: Int,
    public val colorSpace: PclXlColorSpace,
    public val images: List<PclXlImage>,
) {
    /**
     * The page as a printer would print it: [widthPixels] x [heightPixels] of white, with every image copied
     * on top (the source-copy ROP). Fails if an image reaches outside the page.
     */
    public fun compose(widthPixels: Int, heightPixels: Int): List<ByteArray> {
        val bpp = colorSpace.bytesPerPixel
        val canvas = List(heightPixels) { ByteArray(widthPixels * bpp) { -1 } }
        for (image in images) {
            if (image.x < 0 || image.y < 0 || image.x + image.widthPixels > widthPixels || image.y + image.heightPixels > heightPixels) {
                throw PclXlException("image ${image.widthPixels}x${image.heightPixels} at (${image.x}, ${image.y}) reaches outside the ${widthPixels}x$heightPixels page")
            }
            image.rows.forEachIndexed { r, row -> System.arraycopy(row, 0, canvas[image.y + r], image.x * bpp, row.size) }
        }
        return canvas
    }
}

/**
 * Reads the PCL XL that [PclXlWriter] writes back: the stream header, then the binary tokens. Used by
 * tests to check the writer byte by byte and pixel by pixel. Hardened like the other raster readers:
 * every length is bounded, unknown tags are refused, and a truncated stream is an error, never a hang
 * or an allocation the size of a hostile length field.
 *
 * It understands binary streams in either byte order, every data type of protocol class 2.0, and the
 * compression modes Platen may write (none, RLE and delta rows). It does not interpret graphics: [rasterPages]
 * only collects the unscaled images of each page.
 */
public class PclXlReader(private val input: InputStream) {
    private var littleEndian = true
    private var headerRead = false
    private var sessionResolution = 0

    /** The stream header line, without its line feed. */
    @Throws(IOException::class)
    public fun readHeader(): String {
        check(!headerRead) { "The header was already read" }
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) throw PclXlException("stream ends inside the stream header")
            if (b == '\n'.code) break
            if (line.length >= MAX_HEADER) throw PclXlException("stream header is longer than $MAX_HEADER bytes")
            line.append(b.toChar())
        }
        val text = line.toString().trimEnd('\r')
        littleEndian = when (text.firstOrNull()) {
            ')' -> true
            '(' -> false
            '\'' -> throw PclXlException("ASCII-bound PCL XL streams are not supported")
            else -> throw PclXlException("missing PCL XL stream header")
        }
        if (!text.substring(1).trimStart().startsWith("HP-PCL XL;")) throw PclXlException("missing PCL XL stream header")
        headerRead = true
        return text
    }

    /** The next operator, or null at the end of the stream. Reads the header first if needed. */
    @Throws(IOException::class)
    public fun nextOperator(): PclXlOperator? {
        if (!headerRead) readHeader()
        val attributes = LinkedHashMap<Int, PclXlValue>()
        var pending: PclXlValue? = null
        while (true) {
            val tag = input.read()
            if (tag < 0) {
                if (pending != null || attributes.isNotEmpty()) throw PclXlException("stream ends before the operator of its attributes")
                return null
            }
            when {
                tag == PclXl.Tag.ATTR_UBYTE || tag == PclXl.Tag.ATTR_UINT16 -> {
                    val id = if (tag == PclXl.Tag.ATTR_UBYTE) byte() else u16()
                    val value = pending ?: throw PclXlException("attribute 0x%02X has no value".format(id))
                    attributes[id] = value
                    pending = null
                }
                tag in 0xC0..0xEF -> {
                    if (pending != null) throw PclXlException("value 0x%02X is followed by another value instead of an attribute id".format(pending.tag))
                    pending = value(tag)
                }
                tag in OPERATORS -> {
                    if (pending != null) throw PclXlException("value 0x%02X before operator 0x%02X has no attribute id".format(pending.tag, tag))
                    val data = if (tag == PclXl.Op.READ_IMAGE) embeddedData() else null
                    val op = PclXlOperator(tag, attributes, data)
                    if (tag == PclXl.Op.BEGIN_SESSION) {
                        sessionResolution = attributes[PclXl.Attr.UNITS_PER_MEASURE]?.elements?.first()?.toInt() ?: 0
                    }
                    return op
                }
                tag == PclXl.Tag.DATA_LENGTH || tag == PclXl.Tag.DATA_LENGTH_BYTE -> throw PclXlException("embedded data outside an operator that takes it")
                else -> throw PclXlException("unknown tag 0x%02X".format(tag))
            }
        }
    }

    /**
     * Reads the whole stream and returns its pages with their images. Fails on image data that does not
     * fill its image exactly, and on a stream that stops before its `EndSession`.
     */
    @Throws(IOException::class)
    public fun rasterPages(): List<PclXlRasterPage> {
        val pages = mutableListOf<PclXlRasterPage>()
        var beginPage: PclXlOperator? = null
        var colorSpace: PclXlColorSpace? = null
        var cursorX = 0
        var cursorY = 0
        var image: ImageState? = null
        val images = mutableListOf<PclXlImage>()
        var ended = false
        while (true) {
            val op = nextOperator() ?: break
            if (ended) throw PclXlException("operator 0x%02X after EndSession".format(op.code))
            when (op.code) {
                PclXl.Op.END_SESSION -> ended = true
                PclXl.Op.BEGIN_PAGE -> {
                    if (beginPage != null) throw PclXlException("BeginPage inside a page")
                    beginPage = op
                    colorSpace = null
                    cursorX = 0
                    cursorY = 0
                    images.clear()
                }
                PclXl.Op.SET_COLOR_SPACE -> {
                    val value = op.int(PclXl.Attr.COLOR_SPACE) ?: throw PclXlException("SetColorSpace without ColorSpace")
                    colorSpace = PclXlColorSpace.fromValue(value) ?: throw PclXlException("unsupported colour space $value")
                }
                PclXl.Op.SET_CURSOR -> {
                    val point = op.attributes[PclXl.Attr.POINT]?.elements ?: throw PclXlException("SetCursor without Point")
                    if (point.size != 2) throw PclXlException("SetCursor with a Point of ${point.size} values")
                    cursorX = point[0].toInt()
                    cursorY = point[1].toInt()
                }
                PclXl.Op.BEGIN_IMAGE -> {
                    if (beginPage == null) throw PclXlException("BeginImage outside a page")
                    if (image != null) throw PclXlException("BeginImage inside an image")
                    val space = colorSpace ?: throw PclXlException("BeginImage before SetColorSpace")
                    if (op.int(PclXl.Attr.COLOR_MAPPING) != PclXl.Enum.DIRECT_PIXEL) throw PclXlException("only direct-pixel images are supported")
                    if (op.int(PclXl.Attr.COLOR_DEPTH) != PclXl.Enum.COLOR_DEPTH_8) throw PclXlException("only 8-bit images are supported")
                    val w = op.int(PclXl.Attr.SOURCE_WIDTH) ?: throw PclXlException("BeginImage without SourceWidth")
                    val h = op.int(PclXl.Attr.SOURCE_HEIGHT) ?: throw PclXlException("BeginImage without SourceHeight")
                    if (w <= 0 || h <= 0) throw PclXlException("empty image ${w}x$h")
                    val destination = op.attributes[PclXl.Attr.DESTINATION_SIZE]?.elements?.map { it.toInt() }
                    if (destination != listOf(w, h)) throw PclXlException("image ${w}x$h is scaled to $destination; only unscaled images are supported")
                    image = ImageState(cursorX, cursorY, space, w, h)
                }
                PclXl.Op.READ_IMAGE -> (image ?: throw PclXlException("ReadImage outside an image")).read(op)
                PclXl.Op.END_IMAGE -> {
                    images += (image ?: throw PclXlException("EndImage outside an image")).finish()
                    image = null
                }
                PclXl.Op.END_PAGE -> {
                    val page = beginPage ?: throw PclXlException("EndPage outside a page")
                    if (image != null) throw PclXlException("EndPage inside an image")
                    pages += PclXlRasterPage(page, sessionResolution, colorSpace ?: PclXlColorSpace.GRAY, images.toList())
                    beginPage = null
                }
            }
        }
        if (beginPage != null) throw PclXlException("stream ends inside a page")
        if (!ended) throw PclXlException("stream ends without EndSession")
        return pages
    }

    private class ImageState(val x: Int, val y: Int, val space: PclXlColorSpace, val width: Int, val height: Int) {
        val rowBytes = width * space.bytesPerPixel
        val padded = PclXl.paddedRowBytes(rowBytes)
        val rows = ArrayList<ByteArray>(minOf(height, 4096))

        fun read(op: PclXlOperator) {
            val start = op.int(PclXl.Attr.START_LINE) ?: throw PclXlException("ReadImage without StartLine")
            val count = op.int(PclXl.Attr.BLOCK_HEIGHT) ?: throw PclXlException("ReadImage without BlockHeight")
            if (start != rows.size) throw PclXlException("ReadImage starts at line $start, expected ${rows.size}")
            if (count <= 0 || start + count > height) throw PclXlException("ReadImage block of $count lines at $start overflows the image height $height")
            val data = op.data ?: throw PclXlException("ReadImage without data")
            val expanded = when (val mode = op.int(PclXl.Attr.COMPRESS_MODE) ?: PclXl.Enum.NO_COMPRESSION) {
                PclXl.Enum.NO_COMPRESSION -> data
                PclXl.Enum.RLE_COMPRESSION -> unpackBits(data, count.toLong() * padded)
                PclXl.Enum.DELTA_ROW_COMPRESSION -> undoDeltaRows(data, count, padded)
                else -> throw PclXlException("unsupported compression mode $mode")
            }
            if (expanded.size.toLong() != count.toLong() * padded) {
                throw PclXlException("ReadImage data holds ${expanded.size} bytes, expected ${count.toLong() * padded}")
            }
            for (r in 0 until count) rows += expanded.copyOfRange(r * padded, r * padded + rowBytes)
        }

        fun finish(): PclXlImage {
            if (rows.size != height) throw PclXlException("image has ${rows.size} lines, expected $height")
            return PclXlImage(x, y, width, height, rows)
        }
    }

    // --- primitives -----------------------------------------------------------------------------------

    private fun value(tag: Int): PclXlValue {
        val size = PclXl.Tag.elementSize(tag) ?: throw PclXlException("unknown tag 0x%02X".format(tag))
        val group = tag and 0xF8
        if (group == 0xC8) {
            // An array: its length is itself a ubyte or uint16 value.
            val lengthTag = byte()
            val length = when (lengthTag) {
                PclXl.Tag.UBYTE -> byte()
                PclXl.Tag.UINT16 -> u16()
                else -> throw PclXlException("array length of type 0x%02X".format(lengthTag))
            }
            if (tag !in PclXl.Tag.UBYTE_ARRAY..PclXl.Tag.REAL32_ARRAY) throw PclXlException("unknown tag 0x%02X".format(tag))
            return PclXlValue(tag, DoubleArray(length) { element(tag, size) })
        }
        val count = PclXl.Tag.elementCount(tag)
        if (count == null || (tag and 0x07) > 5) throw PclXlException("unknown tag 0x%02X".format(tag))
        return PclXlValue(tag, DoubleArray(count) { element(tag, size) })
    }

    private fun element(tag: Int, size: Int): Double = when (tag and 0x07) {
        0 -> byte().toDouble()
        1 -> u16().toDouble()
        2 -> (u32() and 0xFFFFFFFFL).toDouble()
        3 -> u16().toShort().toDouble()
        4 -> u32().toInt().toDouble()
        5 -> java.lang.Float.intBitsToFloat(u32().toInt()).toDouble()
        else -> throw PclXlException("element of $size bytes")
    }

    private fun embeddedData(): ByteArray {
        val length = when (val tag = byte()) {
            PclXl.Tag.DATA_LENGTH -> u32()
            PclXl.Tag.DATA_LENGTH_BYTE -> byte().toLong()
            else -> throw PclXlException("ReadImage is followed by tag 0x%02X instead of its data".format(tag))
        }
        if (length < 0 || length > MAX_EMBEDDED) throw PclXlException("embedded data of $length bytes exceeds $MAX_EMBEDDED")
        val data = ByteArray(length.toInt())
        var off = 0
        while (off < data.size) {
            val n = input.read(data, off, data.size - off)
            if (n < 0) throw PclXlException("stream ends inside embedded data")
            off += n
        }
        return data
    }

    private fun byte(): Int {
        val b = input.read()
        if (b < 0) throw PclXlException("stream ends inside a token")
        return b
    }

    private fun u16(): Int {
        val a = byte()
        val b = byte()
        return if (littleEndian) a or (b shl 8) else (a shl 8) or b
    }

    private fun u32(): Long {
        val a = u16().toLong()
        val b = u16().toLong()
        return if (littleEndian) a or (b shl 16) else (a shl 16) or b
    }

    public companion object {
        private const val MAX_HEADER = 256

        /** Largest embedded data block accepted, compressed or expanded. */
        private const val MAX_EMBEDDED = 64L * 1024 * 1024

        private val OPERATORS = setOf(
            PclXl.Op.BEGIN_SESSION, PclXl.Op.END_SESSION, PclXl.Op.BEGIN_PAGE, PclXl.Op.END_PAGE,
            PclXl.Op.COMMENT, PclXl.Op.OPEN_DATA_SOURCE, PclXl.Op.CLOSE_DATA_SOURCE,
            PclXl.Op.SET_COLOR_SPACE, PclXl.Op.SET_CURSOR, PclXl.Op.SET_ROP,
            PclXl.Op.BEGIN_IMAGE, PclXl.Op.READ_IMAGE, PclXl.Op.END_IMAGE,
        )

        /**
         * Expands delta-row data of [rows] rows of [length] bytes, the seed row starting as zeros. Each row is a
         * two-byte length (low byte first) and that many bytes of commands; see [PclXlWriter.encodeDeltaBand].
         */
        internal fun undoDeltaRows(data: ByteArray, rows: Int, length: Int): ByteArray {
            if (rows.toLong() * length > MAX_EMBEDDED) throw PclXlException("image block of ${rows.toLong() * length} bytes exceeds $MAX_EMBEDDED")
            val out = ByteArray(rows * length)
            var i = 0
            for (r in 0 until rows) {
                val row = r * length
                if (r > 0) System.arraycopy(out, row - length, out, row, length)
                if (i + 2 > data.size) throw PclXlException("delta-row data ends before row $r")
                val rowBytes = (data[i].toInt() and 0xFF) or ((data[i + 1].toInt() and 0xFF) shl 8)
                i += 2
                val end = i + rowBytes
                if (end > data.size) throw PclXlException("delta row $r runs past the end of the data")
                var pos = 0
                while (i < end) {
                    val command = data[i++].toInt() and 0xFF
                    val count = (command ushr 5) + 1
                    var offset = command and 0x1F
                    if (offset == 31) {
                        while (true) {
                            if (i >= end) throw PclXlException("delta row $r ends inside an offset")
                            val more = data[i++].toInt() and 0xFF
                            offset += more
                            if (more < 255) break
                        }
                    }
                    pos += offset
                    if (i + count > end) throw PclXlException("delta row $r ends inside its replacement bytes")
                    if (pos + count > length) throw PclXlException("delta row $r replaces bytes past the end of the row")
                    System.arraycopy(data, i, out, row + pos, count)
                    i += count
                    pos += count
                }
            }
            if (i != data.size) throw PclXlException("${data.size - i} bytes of delta-row data are left over")
            return out
        }

        /** Expands PackBits data, refusing to produce more than [expected] bytes. */
        internal fun unpackBits(data: ByteArray, expected: Long): ByteArray {
            if (expected > MAX_EMBEDDED) throw PclXlException("image block of $expected bytes exceeds $MAX_EMBEDDED")
            val out = ByteArray(expected.toInt())
            var o = 0
            var i = 0
            while (i < data.size) {
                val control = data[i++].toInt()
                when {
                    control >= 0 -> {
                        val n = control + 1
                        if (i + n > data.size) throw PclXlException("RLE literal runs past the end of the data")
                        if (o + n > out.size) throw PclXlException("RLE data expands past the image block")
                        System.arraycopy(data, i, out, o, n)
                        i += n
                        o += n
                    }
                    control == -128 -> Unit
                    else -> {
                        val n = 1 - control
                        if (i >= data.size) throw PclXlException("RLE repeat runs past the end of the data")
                        if (o + n > out.size) throw PclXlException("RLE data expands past the image block")
                        out.fill(data[i++], o, o + n)
                        o += n
                    }
                }
            }
            return if (o == out.size) out else out.copyOf(o)
        }
    }
}

