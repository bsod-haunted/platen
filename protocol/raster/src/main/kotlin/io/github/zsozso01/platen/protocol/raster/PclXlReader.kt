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

/** A decoded raster page: what `BeginPage` said and the pixels of its image, rows without padding. */
public class PclXlRasterPage internal constructor(
    public val beginPage: PclXlOperator,
    public val resolutionDpi: Int,
    public val colorSpace: PclXlColorSpace,
    public val widthPixels: Int,
    public val heightPixels: Int,
    public val rows: List<ByteArray>,
)

/**
 * Reads the PCL XL that [PclXlWriter] writes back: the stream header, then the binary tokens. Used by
 * tests to check the writer byte by byte and pixel by pixel. Hardened like the other raster readers:
 * every length is bounded, unknown tags are refused, and a truncated stream is an error, never a hang
 * or an allocation the size of a hostile length field.
 *
 * It understands binary streams in either byte order, every data type of protocol class 2.0, and the
 * compression modes Platen may write (none and RLE). It does not interpret graphics: [rasterPages] only
 * collects pages that hold one image each.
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
     * Reads the whole stream and returns its pages, each made of the one image the page holds. Fails on
     * a page with no image or with more than one, on image data that does not fill the image exactly, and on a
     * stream that stops before its `EndSession`.
     */
    @Throws(IOException::class)
    public fun rasterPages(): List<PclXlRasterPage> {
        val pages = mutableListOf<PclXlRasterPage>()
        var beginPage: PclXlOperator? = null
        var colorSpace: PclXlColorSpace? = null
        var image: ImageState? = null
        var finished: PclXlRasterPage? = null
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
                    finished = null
                }
                PclXl.Op.SET_COLOR_SPACE -> {
                    val value = op.int(PclXl.Attr.COLOR_SPACE) ?: throw PclXlException("SetColorSpace without ColorSpace")
                    colorSpace = PclXlColorSpace.fromValue(value) ?: throw PclXlException("unsupported colour space $value")
                }
                PclXl.Op.BEGIN_IMAGE -> {
                    val page = beginPage ?: throw PclXlException("BeginImage outside a page")
                    if (image != null || finished != null) throw PclXlException("more than one image on a page")
                    val space = colorSpace ?: throw PclXlException("BeginImage before SetColorSpace")
                    if (op.int(PclXl.Attr.COLOR_MAPPING) != PclXl.Enum.DIRECT_PIXEL) throw PclXlException("only direct-pixel images are supported")
                    if (op.int(PclXl.Attr.COLOR_DEPTH) != PclXl.Enum.COLOR_DEPTH_8) throw PclXlException("only 8-bit images are supported")
                    val w = op.int(PclXl.Attr.SOURCE_WIDTH) ?: throw PclXlException("BeginImage without SourceWidth")
                    val h = op.int(PclXl.Attr.SOURCE_HEIGHT) ?: throw PclXlException("BeginImage without SourceHeight")
                    if (w <= 0 || h <= 0) throw PclXlException("empty image ${w}x$h")
                    image = ImageState(page, space, w, h)
                }
                PclXl.Op.READ_IMAGE -> (image ?: throw PclXlException("ReadImage outside an image")).read(op)
                PclXl.Op.END_IMAGE -> {
                    val img = image ?: throw PclXlException("EndImage outside an image")
                    finished = img.finish(sessionResolution)
                    image = null
                }
                PclXl.Op.END_PAGE -> {
                    if (beginPage == null) throw PclXlException("EndPage outside a page")
                    if (image != null) throw PclXlException("EndPage inside an image")
                    pages += finished ?: throw PclXlException("page without an image")
                    beginPage = null
                }
            }
        }
        if (beginPage != null) throw PclXlException("stream ends inside a page")
        if (!ended) throw PclXlException("stream ends without EndSession")
        return pages
    }

    private class ImageState(val page: PclXlOperator, val space: PclXlColorSpace, val width: Int, val height: Int) {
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
                else -> throw PclXlException("unsupported compression mode $mode")
            }
            if (expanded.size.toLong() != count.toLong() * padded) {
                throw PclXlException("ReadImage data holds ${expanded.size} bytes, expected ${count.toLong() * padded}")
            }
            for (r in 0 until count) rows += expanded.copyOfRange(r * padded, r * padded + rowBytes)
        }

        fun finish(dpi: Int): PclXlRasterPage {
            if (rows.size != height) throw PclXlException("image has ${rows.size} lines, expected $height")
            return PclXlRasterPage(page, dpi, space, width, height, rows)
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

