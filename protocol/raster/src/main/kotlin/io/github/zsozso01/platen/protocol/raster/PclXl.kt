package io.github.zsozso01.platen.protocol.raster

/**
 * The byte values of PCL XL (PCL 6) that Platen writes and reads, as given in HP's *PCL XL Feature
 * Reference*: protocol class 2.0, and the delta-row compression of class 2.1. Only the subset needed for
 * raster pages is listed: a session, pages, a colour space, and images sent with `BeginImage` / `ReadImage` /
 * `EndImage`.
 *
 * A PCL XL stream is an ASCII stream header line followed by binary tokens. Every operator is preceded
 * by its attributes, and every attribute is a typed value followed by the attribute's id, so
 * `UnitsPerMeasure = 600 x 600` is `D1 58 02 58 02 F8 89`: tag `uint16_xy`, the two values low byte
 * first, then `attr_ubyte` and the id.
 */
public object PclXl {
    /**
     * The stream header for binary data with the low byte first, protocol class 2.0. The first byte (`)`)
     * says how multi-byte values are ordered; the free text after the last `;` is a comment.
     */
    public const val STREAM_HEADER: String = ") HP-PCL XL;2;0;Comment Platen\n"

    /** The same for protocol class 2.1, which adds `eDeltaRowCompression`. */
    public const val STREAM_HEADER_2_1: String = ") HP-PCL XL;2;1;Comment Platen\n"

    /** The PJL `ENTER LANGUAGE` name and the IPP `document-format` of a PCL XL stream. */
    public const val MIME_TYPE: String = "application/vnd.hp-pclxl"

    /** Data type tags. */
    internal object Tag {
        const val UBYTE = 0xC0
        const val UINT16 = 0xC1
        const val UINT32 = 0xC2
        const val SINT16 = 0xC3
        const val SINT32 = 0xC4
        const val REAL32 = 0xC5

        const val UBYTE_ARRAY = 0xC8
        const val UINT16_ARRAY = 0xC9
        const val UINT32_ARRAY = 0xCA
        const val SINT16_ARRAY = 0xCB
        const val SINT32_ARRAY = 0xCC
        const val REAL32_ARRAY = 0xCD

        const val UBYTE_XY = 0xD0
        const val UINT16_XY = 0xD1
        const val UINT32_XY = 0xD2
        const val SINT16_XY = 0xD3
        const val SINT32_XY = 0xD4
        const val REAL32_XY = 0xD5

        const val UBYTE_BOX = 0xE0
        const val UINT16_BOX = 0xE1
        const val UINT32_BOX = 0xE2
        const val SINT16_BOX = 0xE3
        const val SINT32_BOX = 0xE4
        const val REAL32_BOX = 0xE5

        /** An attribute id follows as one byte. */
        const val ATTR_UBYTE = 0xF8

        /** An attribute id follows as two bytes. */
        const val ATTR_UINT16 = 0xF9

        /** Embedded data follows, its length as four bytes. */
        const val DATA_LENGTH = 0xFA

        /** Embedded data follows, its length as one byte. */
        const val DATA_LENGTH_BYTE = 0xFB

        /** Size in bytes of one element of a value of type [tag], or null for a tag that is not a value. */
        fun elementSize(tag: Int): Int? = when (tag and 0x07) {
            0 -> 1
            1, 3 -> 2
            2, 4, 5 -> 4
            else -> null
        }

        /** Number of elements in a scalar, xy or box value, or null for an array or a tag that is not a value. */
        fun elementCount(tag: Int): Int? = when (tag and 0xF8) {
            0xC0 -> 1
            0xD0 -> 2
            0xE0 -> 4
            else -> null
        }
    }

    /** Operators. */
    internal object Op {
        const val BEGIN_SESSION = 0x41
        const val END_SESSION = 0x42
        const val BEGIN_PAGE = 0x43
        const val END_PAGE = 0x44
        const val COMMENT = 0x47
        const val OPEN_DATA_SOURCE = 0x48
        const val CLOSE_DATA_SOURCE = 0x49
        const val SET_COLOR_SPACE = 0x6A
        const val SET_CURSOR = 0x6B
        const val SET_ROP = 0x7B
        const val BEGIN_IMAGE = 0xB0
        const val READ_IMAGE = 0xB1
        const val END_IMAGE = 0xB2
    }

    /** Attribute ids. */
    internal object Attr {
        const val COLOR_SPACE = 0x03
        const val MEDIA_SIZE = 0x25
        const val ORIENTATION = 0x28
        const val ROP3 = 0x2C
        const val CUSTOM_MEDIA_SIZE = 0x2F
        const val CUSTOM_MEDIA_SIZE_UNITS = 0x30
        const val SIMPLEX_PAGE_MODE = 0x34
        const val DUPLEX_PAGE_MODE = 0x35
        const val DUPLEX_PAGE_SIDE = 0x36
        const val POINT = 0x4C
        const val COLOR_DEPTH = 0x62
        const val BLOCK_HEIGHT = 0x63
        const val COLOR_MAPPING = 0x64
        const val COMPRESS_MODE = 0x65
        const val DESTINATION_SIZE = 0x67
        const val SOURCE_HEIGHT = 0x6B
        const val SOURCE_WIDTH = 0x6C
        const val START_LINE = 0x6D
        const val DATA_ORG = 0x82
        const val MEASURE = 0x86
        const val SOURCE_TYPE = 0x88
        const val UNITS_PER_MEASURE = 0x89
        const val ERROR_REPORT = 0x8F
    }

    /** Enumerated attribute values. */
    internal object Enum {
        const val MEASURE_INCH = 0
        const val ERROR_PAGE = 2
        const val SOURCE_DEFAULT = 0
        const val DATA_LOW_BYTE_FIRST = 1
        const val PORTRAIT = 0
        const val SIMPLEX_FRONT_SIDE = 0
        const val DUPLEX_HORIZONTAL_BINDING = 0
        const val DUPLEX_VERTICAL_BINDING = 1
        const val FRONT_MEDIA_SIDE = 0
        const val BACK_MEDIA_SIDE = 1
        const val DIRECT_PIXEL = 0
        const val COLOR_DEPTH_8 = 2
        const val NO_COMPRESSION = 0
        const val RLE_COMPRESSION = 1
        const val DELTA_ROW_COMPRESSION = 3

        /** `ROP3` value that copies the source to the page unchanged. */
        const val ROP_SOURCE_COPY = 204
    }

    /** Image rows are padded to a multiple of this many bytes, before any compression. */
    internal const val ROW_ALIGNMENT = 4

    /** The length of an image row of [bytes] bytes, padded to [ROW_ALIGNMENT]. */
    internal fun paddedRowBytes(bytes: Int): Int = (bytes + ROW_ALIGNMENT - 1) / ROW_ALIGNMENT * ROW_ALIGNMENT
}

/** The colour space of a PCL XL raster page. */
public enum class PclXlColorSpace(
    /** The `ColorSpace` enumeration value. */
    internal val value: Int,
    /** Bytes per pixel at 8 bits per component. */
    public val bytesPerPixel: Int,
) {
    /** One byte per pixel, 0 black to 255 white. */
    GRAY(1, 1),

    /** Three bytes per pixel, red, green, blue. */
    RGB(2, 3),
    ;

    public companion object {
        internal fun fromValue(value: Int): PclXlColorSpace? = entries.firstOrNull { it.value == value }
    }
}

/**
 * The paper of a PCL XL page: one of the sizes PCL XL names by number, or a custom size. The printer
 * picks a tray holding paper of this size.
 */
public sealed class PclXlMediaSize {
    /** A paper size the `MediaSize` enumeration names. Only the sizes that exist under every protocol class are listed. */
    public enum class Named(internal val value: Int) {
        LETTER(0),
        LEGAL(1),
        A4(2),
        EXECUTIVE(3),
        LEDGER(4),
        A3(5),
    }

    /** A size the enumeration does not name. */
    public data class Custom(val widthInches: Float, val heightInches: Float) : PclXlMediaSize() {
        init {
            require(widthInches > 0f && heightInches > 0f) { "Custom media size must be positive" }
        }
    }

    /** Wraps a [Named] size. */
    public data class Standard(val size: Named) : PclXlMediaSize()
}

/** How a page is placed on the sheet when the printer prints both sides. */
public data class PclXlDuplex(
    /** True for binding on the short edge of a portrait page (`eDuplexHorizontalBinding`). */
    val shortEdge: Boolean,
    /** True for the back of the sheet. */
    val back: Boolean,
)

/** The description of one raster page: its size in pixels, its paper, and its colour. */
public data class PclXlPage(
    val widthPixels: Int,
    val heightPixels: Int,
    val colorSpace: PclXlColorSpace,
    val mediaSize: PclXlMediaSize,
    /** Null prints on one side. */
    val duplex: PclXlDuplex? = null,
) {
    init {
        require(widthPixels in 1..PclXlWriter.MAX_DIMENSION && heightPixels in 1..PclXlWriter.MAX_DIMENSION) {
            "Page of ${widthPixels}x$heightPixels pixels is outside 1..${PclXlWriter.MAX_DIMENSION}"
        }
    }

    /** Bytes in one unpadded row of pixels. */
    public val bytesPerLine: Int get() = widthPixels * colorSpace.bytesPerPixel
}
