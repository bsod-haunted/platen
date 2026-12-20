package io.github.zsozso01.platen.route.ipp

import io.github.zsozso01.platen.core.model.Quality

/**
 * Decodes an Apple Raster `urf-supported` keyword list into the capability facets it encodes.
 *
 * AirPrint printers describe their URF capabilities as opaque-looking keywords (`RS300-600`,
 * `PQ3-4-5`, `W8`, ...). Apple publishes no specification; the grammar below is taken from how
 * CUPS itself decodes the attribute — `cups/testclient.c` reads `RS` as the raster resolution and
 * maps `W8`/`SRGB24` to the `sgray_8`/`srgb_8` colour types, and the CUPS PPD generator parses
 * `RS<low>[-<high>]` for the resolution range — plus the token sets observed from real printers.
 *
 * | Token prefix | Meaning | Decoded as |
 * |---|---|---|
 * | `RS<low>[-<high>]` | URF raster resolution(s), dpi | [low] or [low, high] |
 * | `PQ<levels>` | print-quality levels, the IPP `print-quality` enum values (3/4/5) | qualities |
 * | `W8`, `W8-16`, `DEVW8` | 8-bit grey pixel format | `sgray_8` colour type |
 * | `SRGB24`, `ADOBERGB24`, `DEVRGB24` | 24-bit RGB pixel format | `srgb_8` colour type |
 * | `CP<n>` | copies the printer generates itself | max copies |
 *
 * Tokens with no public grammar are deliberately not decoded: `V` (URF version), `DM` (duplex
 * mode), `MT` (media types), `OB` (output bins), `IS` (input slots), `FN` (finishing), `IFU` and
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
    )

    /** Parses the token list; unknown or malformed tokens are ignored, never fatal. */
    fun decode(tokens: List<String>): Decoded {
        val resolutions = sortedSetOf<Int>()
        val qualities = mutableSetOf<Quality>()
        val colorTypes = mutableSetOf<String>()
        var maxCopies: Int? = null
        for (raw in tokens) {
            val token = raw.trim().uppercase()
            when {
                token.startsWith("RS") -> {
                    val (low, high) = parseResolution(token)
                    if (low > 0) {
                        resolutions += low
                        if (high > low) resolutions += high
                    }
                }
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
                token.contains("RGB") -> colorTypes += "srgb_8" // SRGB24, ADOBERGB24, DEVRGB24
                token.matches(Regex("^(DEV)?W\\d.*")) -> colorTypes += "sgray_8" // W8, W8-16, DEVW8
                else -> Unit // V, DM, MT, OB, IS, FN, IFU, OFU: no public grammar, see the table above
            }
        }
        return Decoded(resolutions.toList(), qualities, colorTypes.toList().sorted(), maxCopies)
    }

    /** `RS300` is [300, 300]; `RS300-600` is [300, 600]; malformed bodies yield [0, 0] and are dropped by the caller's range check. */
    private fun parseResolution(token: String): Pair<Int, Int> {
        val body = token.removePrefix("RS")
        val dash = body.lastIndexOf('-')
        val low = (if (dash >= 0) body.substring(0, dash) else body).trim().toIntOrNull() ?: 0
        val high = if (dash >= 0) body.substring(dash + 1).trim().toIntOrNull() ?: low else low
        return if (low > 0) low to maxOf(low, high) else 0 to 0
    }
}
