package io.github.zsozso01.platen.route.ipp

import io.github.zsozso01.platen.core.model.Quality

/**
 * Decodes an Apple Raster `urf-supported` keyword list into the capability facets it encodes.
 *
 * AirPrint printers describe their URF capabilities as opaque-looking keywords (`RS300-600`,
 * `PQ3-4-5`, `W8`, ...). Apple publishes no specification; the grammar below is taken from how
 * CUPS itself decodes the attribute — `cups/testclient.c` reads `RS` as the raster resolution and
 * maps `W8`/`SRGB24` to the `sgray_8`/`srgb_8` colour types, and the CUPS PPD generator parses
 * `RS<low>[-<high>]` for the resolution range — plus the token sets observed from real printers, some of
 * which list three or more resolutions (`RS300-600-1200`).
 *
 * | Token prefix | Meaning | Decoded as |
 * |---|---|---|
 * | `RS<a>[-<b>...]` | URF raster resolution(s), dpi | every listed value |
 * | `PQ<levels>` | print-quality levels, the IPP `print-quality` enum values (3/4/5) | qualities |
 * | `W8`, `W8-16`, `DEVW8` | 8-bit grey pixel format | `sgray_8` colour type |
 * | `SRGB24`, `ADOBERGB24`, `DEVRGB24` | 24-bit RGB pixel format | `srgb_8` colour type |
 * | `CP<n>` | copies the printer generates itself | max copies |
 * | `DM1`..`DM4` | how the back side of a duplex sheet is oriented | sheet back: `normal`, `flipped`, `rotated`, `manual-tumble` |
 *
 * `DM` follows CUPS, whose PPD generator (`cups/ppd-cache.c`) maps `DM1`..`DM4` to the
 * `cupsBackSide` values Normal, Flipped, Rotated and ManualTumble, the same four the PWG
 * `pwg-raster-document-sheet-back` attribute names. As there, the first `DM` token counts.
 *
 * Tokens with no public grammar are deliberately not decoded: `V` (URF version), `MT` (media types), `OB` (output bins), `IS` (input slots), `FN` (finishing), `IFU` and
 * `OFU`. They are numeric indices into printer-specific enums; when a printer reports the standard
 * IPP attributes for the same facets (`print-quality-supported`, `media-supported`, ...) those win,
 * and guessing at the opaque ones would invent capabilities the printer never claimed.
 */
internal object UrfTokens {
    /** What a `urf-supported` list says about the printer, in the facets [IppCapabilityMapper] fills. */
    internal data class Decoded(
        val resolutionsDpi: List<Int>,
        val qualities: Set<Quality>,
        val colorTypes: List<String>,
        val maxCopies: Int?,
        /** The `pwg-raster-document-sheet-back` keyword a `DM` token stands for, or null when none is given. */
        val sheetBack: String? = null,
    )

    /** Parses the token list; unknown or malformed tokens are ignored, never fatal. */
    fun decode(tokens: List<String>): Decoded {
        val resolutions = sortedSetOf<Int>()
        val qualities = mutableSetOf<Quality>()
        val colorTypes = mutableSetOf<String>()
        var maxCopies: Int? = null
        var sheetBack: String? = null
        for (raw in tokens) {
            val token = raw.trim().uppercase()
            when {
                token.startsWith("RS") -> resolutions += parseResolutions(token)
                token.startsWith("PQ") -> token.removePrefix("PQ").split('-').mapNotNull { it.trim().toIntOrNull() }.forEach { level ->
                    when (level) {
                        3 -> qualities += Quality.DRAFT
                        4 -> qualities += Quality.NORMAL
                        5 -> qualities += Quality.HIGH
                        else -> Unit // not an IPP print-quality value; ignore rather than guess
                    }
                }
                token.startsWith("CP") -> token.removePrefix("CP").trim().toIntOrNull()?.let { copies ->
                    if (maxCopies == null || copies > maxCopies) maxCopies = copies
                }
                token.startsWith("DM") -> if (sheetBack == null) sheetBack = SHEET_BACK[token]
                token.contains("RGB") -> colorTypes += "srgb_8" // SRGB24, ADOBERGB24, DEVRGB24
                token.matches(Regex("^(DEV)?W\\d.*")) -> colorTypes += "sgray_8" // W8, W8-16, DEVW8
                else -> Unit // V, MT, OB, IS, FN, IFU, OFU: no public grammar, see the table above
            }
        }
        return Decoded(resolutions.toList(), qualities, colorTypes.toList().sorted(), maxCopies, sheetBack)
    }

    /**
     * Every resolution an `RS` token lists: `RS300` is [300], `RS300-600` is [300, 600], `RS300-600-1200` is
     * [300, 600, 1200]. Values that are not plausible resolutions are dropped, the others kept.
     */
    private fun parseResolutions(token: String): List<Int> =
        token.removePrefix("RS").split('-').mapNotNull { part -> part.trim().toIntOrNull()?.takeIf { it in 1..MAX_DPI } }

    /** CUPS's `DM` values; any other `DM` token is unknown and ignored. */
    private val SHEET_BACK = mapOf("DM1" to "normal", "DM2" to "flipped", "DM3" to "rotated", "DM4" to "manual-tumble")

    /** Far above any printer: a larger number is a malformed token, not a resolution. */
    private const val MAX_DPI = 9600
}
