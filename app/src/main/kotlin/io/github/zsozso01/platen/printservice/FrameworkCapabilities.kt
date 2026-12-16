package io.github.zsozso01.platen.printservice

import android.print.PrintAttributes
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import io.github.zsozso01.platen.core.model.ColorMode
import io.github.zsozso01.platen.core.model.PrinterCapabilities
import io.github.zsozso01.platen.core.model.Sides
import io.github.zsozso01.platen.ui.paperLabel
import kotlin.math.roundToInt

/**
 * Translates Platen's capability model into the framework's [PrinterCapabilitiesInfo]. The system print
 * dialog only lets a printer be printed to when it carries capabilities, and the framework builder
 * insists on a media size, a resolution, a colour mode and margins — all with a default — so a printer
 * that said nothing gets Platen's own defaults (A4, 300 dpi, monochrome, no unprintable margin) rather
 * than an empty report. When the probe succeeded, these are the printer's real capabilities and the
 * dialog offers exactly what the printer supports.
 *
 * The framework spells colour and duplex as bitmasks with one default mode; Platen spells them as sets.
 * Defaults: colour prefers the printer's colour when it has any (a colour document should not come out
 * monochrome by accident), duplex prefers single-sided (never surprise anyone with duplex).
 */
internal fun toFrameworkCapabilities(printerId: PrinterId, capabilities: PrinterCapabilities?): PrinterCapabilitiesInfo {
    val builder = PrinterCapabilitiesInfo.Builder(printerId)

    val mediaSizes = capabilities?.mediaSizes.orEmpty()
    if (mediaSizes.isEmpty()) {
        builder.addMediaSize(PrintAttributes.MediaSize.ISO_A4, true)
    } else {
        val defaultIndex = mediaSizes.indexOfFirst { it == capabilities?.defaultMedia }.takeIf { it >= 0 } ?: 0
        mediaSizes.forEachIndexed { index, size ->
            val id = size.pwgName ?: "custom-${size.widthHundredthsMm}x${size.heightHundredthsMm}"
            builder.addMediaSize(
                PrintAttributes.MediaSize(id, paperLabel(size), mils(size.widthHundredthsMm), mils(size.heightHundredthsMm)),
                index == defaultIndex,
            )
        }
    }

    val resolutions = capabilities?.resolutionsDpi.orEmpty()
    if (resolutions.isEmpty()) {
        builder.addResolution(PrintAttributes.Resolution("resolution-300-dpi", "300 dpi", 300, 300), true)
    } else {
        resolutions.forEachIndexed { index, dpi ->
            builder.addResolution(PrintAttributes.Resolution("resolution-${dpi}dpi", "$dpi dpi", dpi, dpi), index == 0)
        }
    }

    var colorMask = 0
    capabilities?.colorModes?.let { modes ->
        if (ColorMode.MONOCHROME in modes) colorMask = colorMask or PrintAttributes.COLOR_MODE_MONOCHROME
        if (ColorMode.COLOR in modes) colorMask = colorMask or PrintAttributes.COLOR_MODE_COLOR
    }
    if (colorMask == 0) colorMask = PrintAttributes.COLOR_MODE_MONOCHROME
    builder.setColorModes(
        colorMask,
        if (colorMask and PrintAttributes.COLOR_MODE_COLOR != 0) PrintAttributes.COLOR_MODE_COLOR else PrintAttributes.COLOR_MODE_MONOCHROME,
    )

    var duplexMask = 0
    capabilities?.sides?.let { sides ->
        if (Sides.ONE_SIDED in sides) duplexMask = duplexMask or PrintAttributes.DUPLEX_MODE_NONE
        if (Sides.TWO_SIDED_LONG_EDGE in sides) duplexMask = duplexMask or PrintAttributes.DUPLEX_MODE_LONG_EDGE
        if (Sides.TWO_SIDED_SHORT_EDGE in sides) duplexMask = duplexMask or PrintAttributes.DUPLEX_MODE_SHORT_EDGE
    }
    val defaultDuplex = when {
        duplexMask and PrintAttributes.DUPLEX_MODE_NONE != 0 -> PrintAttributes.DUPLEX_MODE_NONE
        duplexMask != 0 -> Integer.lowestOneBit(duplexMask)
        else -> PrintAttributes.DUPLEX_MODE_NONE
    }
    builder.setDuplexModes(duplexMask, defaultDuplex)

    val margins = capabilities?.unprintableMargins
    builder.setMinMargins(
        if (margins == null) PrintAttributes.Margins(0, 0, 0, 0)
        else PrintAttributes.Margins(mils(margins.left), mils(margins.top), mils(margins.right), mils(margins.bottom)),
    )

    return builder.build()
}

/** Platen measures paper in hundredths of a millimetre; the framework in mils (1 mil = 2.54 hundredths of a mm). */
private fun mils(hundredthsMm: Int): Int = (hundredthsMm / 2.54).roundToInt()