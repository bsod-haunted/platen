package io.github.zsozso01.platen.core.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

public enum class Sides {
    ONE_SIDED,
    TWO_SIDED_LONG_EDGE,
    TWO_SIDED_SHORT_EDGE,
    ;

    public val isDuplex: Boolean get() = this != ONE_SIDED
}

public enum class ColorMode { AUTO, COLOR, MONOCHROME }

public enum class Quality { DRAFT, NORMAL, HIGH }

/** How a page's contents are turned onto the paper. */
public enum class Orientation {
    /** Pick portrait or landscape per document so the content fits the paper best. */
    AUTO,
    PORTRAIT,
    LANDSCAPE,
}

/** How content is fitted to the printable area. Matches the IPP `print-scaling` vocabulary. */
@Serializable
public sealed interface Scaling {
    /** Shrink only if the content is too big for the paper; never enlarge. The sensible default. */
    @Serializable
    public data object ShrinkToFit : Scaling

    /** Scale up or down so the whole page fits the printable area. */
    @Serializable
    public data object FitToPage : Scaling

    /** Scale so the printable area is completely covered; the overflow is cropped. */
    @Serializable
    public data object Fill : Scaling

    /** 100%: print at the size the document asks for. */
    @Serializable
    public data object ActualSize : Scaling

    /** A fixed zoom, in percent (1 to 1000). */
    @Serializable
    public data class Custom(val percent: Int) : Scaling {
        init {
            require(percent in 1..1000) { "Scale must be between 1% and 1000%" }
        }
    }
}

/** Which pages of the document to print. Page numbers are 1-based. */
@Serializable
public data class PageSelection(
    /** Inclusive ranges in the order given, or null for every page. */
    @Serializable(with = IntRangesSerializer::class)
    val ranges: List<IntRange>? = null,
    val parity: Parity = Parity.ALL,
) {
    init {
        ranges?.forEach { require(it.first >= 1 && it.last >= it.first) { "Bad page range $it" } }
    }

    public enum class Parity { ALL, ODD_ONLY, EVEN_ONLY }

    /**
     * Resolves to concrete 1-based page numbers for a document of [pageCount] pages, in print order
     * (before any reversal). Ranges beyond the document are clipped; a page named twice prints twice.
     */
    public fun resolve(pageCount: Int): List<Int> {
        val base = ranges?.flatMap { r -> (r.first..minOf(r.last, pageCount)).toList() } ?: (1..pageCount).toList()
        return when (parity) {
            Parity.ALL -> base
            Parity.ODD_ONLY -> base.filter { it % 2 == 1 }
            Parity.EVEN_ONLY -> base.filter { it % 2 == 0 }
        }
    }

    public companion object {
        public val ALL: PageSelection = PageSelection()

        /** Formats [ranges] as the text [parse] reads back: `"1-5, 8"`; empty means every page. */
        public fun formatRanges(ranges: List<IntRange>?): String =
            ranges?.joinToString(", ") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }.orEmpty()

        /** Parses text like `1-3, 5, 8-` (an open end means "to the last page"). Returns null if it is malformed. */
        public fun parse(text: String, pageCount: Int): PageSelection? {
            val parts = text.split(',').map(String::trim).filter(String::isNotEmpty)
            if (parts.isEmpty()) return ALL
            val ranges = mutableListOf<IntRange>()
            for (part in parts) {
                val dash = part.indexOf('-')
                val range = if (dash < 0) {
                    val n = part.toIntOrNull() ?: return null
                    n..n
                } else {
                    val fromText = part.substring(0, dash).trim()
                    val toText = part.substring(dash + 1).trim()
                    if (fromText.isEmpty() && toText.isEmpty()) return null // a lone "-" is ambiguous
                    val from = fromText.ifEmpty { "1" }.toIntOrNull() ?: return null
                    val to = toText.ifEmpty { pageCount.toString() }.toIntOrNull() ?: return null
                    from..to
                }
                if (range.first < 1 || range.last < range.first) return null
                ranges += range
            }
            return PageSelection(ranges)
        }
    }
}

/** How much empty border to leave around the printed content. */
@Serializable
public sealed interface MarginSetting {
    /** Respect only the border the printer physically cannot print on. */
    @Serializable
    public data object PrinterDefault : MarginSetting

    /** Use the whole sheet; the printer clips whatever lies in its unprintable border. */
    @Serializable
    public data object None : MarginSetting

    /** At least these margins (never less than the printer's own unprintable border). */
    @Serializable
    public data class Custom(val margins: Margins) : MarginSetting
}

/** Which edge a booklet is bound on. */
public enum class BookletBinding { LEFT, RIGHT }

/** Several document pages on one sheet. */
@Serializable
public data class PagesPerSheet(
    val count: Int = 1,
    val order: Order = Order.LEFT_TO_RIGHT_THEN_DOWN,
    val border: Boolean = false,
) {
    init {
        require(count in SUPPORTED) { "Pages per sheet must be one of $SUPPORTED" }
    }

    public enum class Order { LEFT_TO_RIGHT_THEN_DOWN, TOP_TO_BOTTOM_THEN_RIGHT, RIGHT_TO_LEFT_THEN_DOWN, BOTTOM_TO_TOP_THEN_LEFT }

    public companion object {
        public val SUPPORTED: Set<Int> = setOf(1, 2, 4, 6, 9, 16)
        public val ONE: PagesPerSheet = PagesPerSheet()
    }
}

/** What the user asked for, independent of any printer. The planner turns this into a [PrintPlan]-style decision per printer. */
@Serializable
public data class PrintSettings(
    val copies: Int = 1,
    val collate: Boolean = true,
    val pages: PageSelection = PageSelection.ALL,
    val reverseOrder: Boolean = false,
    val orientation: Orientation = Orientation.AUTO,
    /** Null means the printer's default paper. */
    val paper: MediaSize? = null,
    val paperType: MediaType? = null,
    val tray: MediaSource? = null,
    val scaling: Scaling = Scaling.ShrinkToFit,
    val sides: Sides = Sides.ONE_SIDED,
    /**
     * Manual duplex only: print the back sides last-to-first. Right when the front sides are put back as they
     * came out of a face-down tray; leave off when the whole stack is flipped over before it goes back in.
     */
    val manualBacksLastToFirst: Boolean = false,
    val color: ColorMode = ColorMode.AUTO,
    val quality: Quality = Quality.NORMAL,
    /** Square resolution in dpi, or null to let quality decide. */
    val resolutionDpi: Int? = null,
    /** Save toner/ink. Honoured only where the printer or its language has such a mode. */
    val economy: Boolean = false,
    val pagesPerSheet: PagesPerSheet = PagesPerSheet.ONE,
    val margins: MarginSetting = MarginSetting.PrinterDefault,
    /** Print as a folded booklet (implies imposing two pages per side and duplex). */
    val booklet: Boolean = false,
    val bookletBinding: BookletBinding = BookletBinding.LEFT,
    val outputBin: String? = null,
) {
    init {
        require(copies in 1..999) { "Copies must be between 1 and 999" }
        resolutionDpi?.let { require(it in 72..2400) { "Resolution must be between 72 and 2400 dpi" } }
    }
}

/**
 * [IntRange] has no serializer of its own; store each range as the text `PageSelection.parse` reads
 * (`"1-5"` or `"5"`), so the stored presets stay readable and round-trip through [PageSelection.parse].
 */
internal object IntRangesSerializer : KSerializer<List<IntRange>?> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("platen.IntRanges", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: List<IntRange>?) {
        encoder.encodeString(value?.joinToString(",") { "${it.first}-${it.last}" }.orEmpty())
    }

    override fun deserialize(decoder: Decoder): List<IntRange>? {
        val text = decoder.decodeString()
        if (text.isEmpty()) return null
        return text.split(',').map { part ->
            val (first, last) = part.substringBefore('-').toInt() to part.substringAfter('-').toInt()
            first..last
        }
    }
}
