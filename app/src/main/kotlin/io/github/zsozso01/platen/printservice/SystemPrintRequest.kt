package io.github.zsozso01.platen.printservice

import android.print.PrintAttributes
import android.print.PrintJobInfo
import io.github.zsozso01.platen.core.model.ColorMode
import io.github.zsozso01.platen.core.model.MediaSize
import io.github.zsozso01.platen.core.model.PageSelection
import io.github.zsozso01.platen.core.model.PrintSettings
import io.github.zsozso01.platen.core.model.Sides
import kotlin.math.roundToInt

/**
 * What the Android printing framework asked for, as plain values: [PlatenPrintService] extracts these
 * from a framework `PrintJob`, and [toPrintSettings] translates them into Platen's own settings.
 * Keeping the two apart means the translation can be unit tested without any framework classes.
 *
 * The framework can only express copies, page ranges, duplex, colour and paper size; everything else
 * (tray, n-up, booklet, margins) keeps Platen's default.
 */
internal data class SystemPrintRequest(
    val copies: Int,
    /** 0-based inclusive page ranges, the way the framework numbers them, or null for every page. */
    val pageRanges: List<IntRange>?,
    /** A framework `PrintAttributes.DUPLEX_MODE_*` value. */
    val duplexMode: Int,
    /** A framework `PrintAttributes.COLOR_MODE_*` value. */
    val colorMode: Int,
    /** Paper width and height in mils (1/1000 inch), or null when the framework did not say. */
    val paperMils: Pair<Int, Int>?,
) {
    fun toPrintSettings(): PrintSettings = PrintSettings(
        copies = copies.coerceIn(1, MAX_COPIES),
        pages = pageRanges?.takeIf { it.isNotEmpty() }?.let { ranges -> PageSelection(ranges.map(::toPlatenRange)) }
            ?: PageSelection.ALL,
        sides = when (duplexMode) {
            PrintAttributes.DUPLEX_MODE_LONG_EDGE -> Sides.TWO_SIDED_LONG_EDGE
            PrintAttributes.DUPLEX_MODE_SHORT_EDGE -> Sides.TWO_SIDED_SHORT_EDGE
            else -> Sides.ONE_SIDED
        },
        color = when (colorMode) {
            PrintAttributes.COLOR_MODE_MONOCHROME -> ColorMode.MONOCHROME
            PrintAttributes.COLOR_MODE_COLOR -> ColorMode.COLOR
            else -> ColorMode.AUTO
        },
        paper = paperMils?.let { (widthMils, heightMils) ->
            // 1 mil is 0.0254 mm; Platen measures paper in hundredths of a millimetre.
            MediaSize(milsToHundredthsMm(widthMils), milsToHundredthsMm(heightMils))
        },
    )

    internal companion object {
        /**
         * Reads a framework job into plain values. Every [PrintJobInfo] getter enforces the main thread,
         * so this runs there; after it, the rest of the service only sees plain values. The framework can
         * express copies, page ranges, duplex, colour and paper size — nothing else is mapped, and
         * [toPrintSettings] fills the rest with Platen's defaults.
         */
        fun from(info: PrintJobInfo): SystemPrintRequest {
            val attributes = info.attributes
            val media = attributes.mediaSize
            return SystemPrintRequest(
                copies = info.copies,
                pageRanges = info.pages?.map { IntRange(it.start, it.end) },
                duplexMode = attributes.duplexMode,
                colorMode = attributes.colorMode,
                paperMils = media?.let { it.widthMils to it.heightMils },
            )
        }

        private const val MAX_COPIES = 999

        fun milsToHundredthsMm(mils: Int): Int = (mils * 2.54).roundToInt()

        /**
         * The framework counts pages from 0 and uses `Integer.MAX_VALUE` for "all pages"; Platen counts
         * from 1 and clips ranges to the document anyway, so the open end just stays open.
         */
        fun toPlatenRange(framework: IntRange): IntRange =
            IntRange(framework.first + 1, if (framework.last == Int.MAX_VALUE) Int.MAX_VALUE else framework.last + 1)
    }
}