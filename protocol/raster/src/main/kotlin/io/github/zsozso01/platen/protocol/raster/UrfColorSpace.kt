package io.github.zsozso01.platen.protocol.raster

/**
 * The colour-space index byte of an Apple Raster (`image/urf`) page header. The values are the ones the
 * CUPS raster writer emits and its reader accepts back (CUPS `raster-stream.c`): they name CUPS colour
 * spaces, so the numbering differs from [PwgColorType]'s `ColorSpaceEnum` — for example CUPS writes 0 for
 * the space PWG calls `sgray_8`, and its reader reads 0 back as that space.
 *
 * Platen only produces [STANDARD_GRAY] and [SRGB]; the rest document the format for readers.
 */
public enum class UrfColorSpace(
    /** The value of the header's colour-space byte. */
    public val index: Int,
) {
    /**
     * Luminance with gamma 2.2 — what PWG calls `sgray_8` (CUPS_CSPACE_SW). Also CUPS's fallback for any
     * colour space it does not map explicitly, which is why its reader reads 0 back as this space.
     */
    STANDARD_GRAY(0),

    /** sRGB (CUPS_CSPACE_SRGB). */
    SRGB(1),

    /** CIE L\*a\*b\* (CUPS_CSPACE_CIELab). */
    CIELAB(2),

    /** Adobe RGB (CUPS_CSPACE_ADOBERGB). */
    ADOBE_RGB(3),

    /** Device gray / luminance (CUPS_CSPACE_W). */
    GRAY(4),

    /** Device RGB (CUPS_CSPACE_RGB). */
    RGB(5),

    /** Device CMYK (CUPS_CSPACE_CMYK). */
    CMYK(6),
    ;

    public companion object {
        /** The space with this index byte, or null if the printer/file used an index outside the table. */
        public fun fromIndex(index: Int): UrfColorSpace? = entries.firstOrNull { it.index == index }
    }
}
