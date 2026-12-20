package io.github.zsozso01.platen.protocol.raster

import java.nio.ByteBuffer

/**
 * The fields of an Apple Raster (`image/urf`) page header: a flat 32-byte, big-endian record. Apple never
 * published a specification; this layout is what the CUPS raster writer emits and its reader accepts back
 * (CUPS `raster-stream.c`, the `CUPS_RASTER_WRITE_APPLE` mode), and it is stable across CUPS versions.
 *
 * The header carries far less than a PWG Raster page header: no page size, no page-name, no copies, no
 * duplex transforms. The total page count lives once per file, before the first page header (see
 * [UrfWriter]); [totalPageCount] here names that value.
 */
public data class UrfPageHeader(
    /** Page bitmap width in pixels. The bitmap is the *full* page ("full bleed"); the printer clips. */
    val widthPixels: Int,
    val heightPixels: Int,
    /** Square resolution in dpi; the URF header has a single resolution field. */
    val resolutionDpi: Int,
    /** Bits per pixel of the bitmap: 8 for grey, 24 for sRGB. */
    val bitsPerPixel: Int,
    val colorSpace: UrfColorSpace,
    val duplex: Boolean,
    val tumble: Boolean,
    /** `PrintQualityEnum`: 0 default, 3 draft, 4 normal, 5 high. */
    val printQuality: Int,
    /**
     * Apple media-type name (one of [mediaTypeNames]), e.g. `stationery`. Empty means "auto", which is
     * index 0; the writer maps any name outside the table to 0 as well.
     */
    val mediaType: String,
    /** `MediaPositionEnum`: 0 auto, 1 main, 4 manual, 19 by-pass, 20+ tray N. */
    val mediaPosition: Int,
    /** Total pages in the file, written once before the first page header; 0 when unknown (streaming). */
    val totalPageCount: Int,
) {
    init {
        require(widthPixels in 1..MAX_DIMENSION && heightPixels in 1..MAX_DIMENSION) { "Bad bitmap size ${widthPixels}x$heightPixels" }
        require(resolutionDpi in 1..MAX_DPI) { "Bad resolution $resolutionDpi" }
        require(bitsPerPixel in 8..32 && bitsPerPixel % 8 == 0) { "Bad bits per pixel $bitsPerPixel" }
    }

    /** Bytes in one uncompressed line of [widthPixels] pixels: `(bitsPerPixel * width + 7) / 8`. */
    public val bytesPerLine: Int get() = ((bitsPerPixel.toLong() * widthPixels + 7) / 8).toInt()

    /** The duplex byte: 1 simplex, 2 duplex short-edge (tumble), 3 duplex long-edge. */
    internal val duplexByte: Int get() = if (!duplex) 1 else if (tumble) 2 else 3

    internal fun encode(): ByteArray {
        val b = ByteBuffer.allocate(SIZE) // big-endian by default, zero-filled
        b.put(0, bitsPerPixel.toByte())
        b.put(1, colorSpace.index.toByte())
        b.put(2, duplexByte.toByte())
        b.put(3, printQuality.toByte())
        b.put(4, mediaTypeIndex(mediaType).toByte())
        b.put(5, mediaPosition.toByte())
        b.putInt(12, widthPixels)
        b.putInt(16, heightPixels)
        b.putInt(20, resolutionDpi)
        return b.array()
    }

    internal companion object {
        const val SIZE = 32
        const val MAX_DIMENSION = 1 shl 20 // ~1M pixels per side; bounds memory when reading hostile files
        const val MAX_DPI = 9600

        /** The media-type names the format defines; the index in this list is the header's media-type byte. */
        val mediaTypeNames = listOf(
            "auto", "stationery", "transparency", "envelope", "cardstock", "labels", "stationery-letterhead",
            "disc", "photographic-matte", "photographic-satin", "photographic-semi-gloss", "photographic-glossy",
            "photographic-high-gloss", "other",
        )

        /** The index for a media-type name; anything unknown, including the empty string, is 0 ("auto"). */
        fun mediaTypeIndex(name: String): Int = mediaTypeNames.indexOf(name).takeIf { it >= 0 } ?: 0

        /** Parses a header, or returns null with the reason in [error]. Never throws on bad content. */
        fun decode(bytes: ByteArray, error: (String) -> Unit): UrfPageHeader? {
            if (bytes.size < SIZE) return error("short page header").let { null }
            val b = ByteBuffer.wrap(bytes)
            fun u32(offset: Int): Int = b.getInt(offset)
            val width = u32(12)
            val height = u32(16)
            val bitsPerPixel = b.get(0).toInt() and 0xFF
            if (width !in 1..MAX_DIMENSION || height !in 1..MAX_DIMENSION) return error("bad bitmap size ${width}x$height").let { null }
            val dpi = u32(20)
            if (dpi !in 1..MAX_DPI) return error("bad resolution $dpi").let { null }
            if (bitsPerPixel !in 8..32 || bitsPerPixel % 8 != 0) return error("bad bits per pixel $bitsPerPixel").let { null }
            val colorSpaceIndex = b.get(1).toInt() and 0xFF
            val colorSpace = UrfColorSpace.fromIndex(colorSpaceIndex)
                ?: return error("unsupported colour space index $colorSpaceIndex").let { null }
            val duplexByte = b.get(2).toInt() and 0xFF
            val mediaIndex = b.get(4).toInt() and 0xFF
            return UrfPageHeader(
                widthPixels = width,
                heightPixels = height,
                resolutionDpi = dpi,
                bitsPerPixel = bitsPerPixel,
                colorSpace = colorSpace,
                duplex = duplexByte >= 2,
                tumble = duplexByte == 2,
                printQuality = b.get(3).toInt() and 0xFF,
                mediaType = mediaTypeNames.getOrNull(mediaIndex).orEmpty(),
                mediaPosition = b.get(5).toInt() and 0xFF,
                totalPageCount = 0, // file-level; the reader attaches it from the page-count block
            )
        }
    }
}
