package io.github.zsozso01.platen.core.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Saved presets store [PrintSettings] as JSON; these tests pin the round trip of every field. */
class SettingsSerializationTest {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    /** Every field set to a distinctive value, so a dropped or swapped field cannot hide. */
    private val rich = PrintSettings(
        copies = 7,
        collate = false,
        pages = PageSelection(listOf(IntRange(1, 5), IntRange(8, 9)), PageSelection.Parity.ODD_ONLY),
        reverseOrder = true,
        orientation = Orientation.LANDSCAPE,
        paper = MediaSize(21590, 27940, "na_letter_8.5x11in"),
        paperType = MediaType("photographic-glossy"),
        tray = MediaSource("tray-2"),
        scaling = Scaling.Custom(617),
        sides = Sides.TWO_SIDED_LONG_EDGE,
        manualBacksLastToFirst = true,
        color = ColorMode.MONOCHROME,
        quality = Quality.HIGH,
        resolutionDpi = 1200,
        economy = true,
        pagesPerSheet = PagesPerSheet(4, PagesPerSheet.Order.RIGHT_TO_LEFT_THEN_DOWN, border = true),
        margins = MarginSetting.Custom(Margins(100, 200, 300, 400)),
        booklet = true,
        bookletBinding = BookletBinding.RIGHT,
        outputBin = "bin-1",
    )

    @Test
    fun `a rich settings object survives a json round trip`() {
        val back = json.decodeFromString<PrintSettings>(json.encodeToString(PrintSettings.serializer(), rich))
        assertEquals(rich, back)
    }

    @Test
    fun `default settings round trip too`() {
        val back = json.decodeFromString<PrintSettings>(json.encodeToString(PrintSettings.serializer(), PrintSettings()))
        assertEquals(PrintSettings(), back)
    }

    @Test
    fun `page ranges survive the round trip, null and all`() {
        val stored = json.encodeToString(PageSelection.serializer(), rich.pages)
        assertEquals(rich.pages, json.decodeFromString<PageSelection>(stored))
        val all = PageSelection.ALL
        assertNull(json.decodeFromString<PageSelection>(json.encodeToString(PageSelection.serializer(), all)).ranges)
    }

    @Test
    fun `every scaling and margin variant round trips`() {
        val scalings: List<Scaling> = listOf(Scaling.ShrinkToFit, Scaling.FitToPage, Scaling.Fill, Scaling.ActualSize, Scaling.Custom(250))
        scalings.forEach { s ->
            assertEquals(s, json.decodeFromString<Scaling>(json.encodeToString(Scaling.serializer(), s)))
        }
        val margins: List<MarginSetting> = listOf(MarginSetting.PrinterDefault, MarginSetting.None, MarginSetting.Custom(Margins(1, 2, 3, 4)))
        margins.forEach { m ->
            assertEquals(m, json.decodeFromString<MarginSetting>(json.encodeToString(MarginSetting.serializer(), m)))
        }
    }

    @Test
    fun `stored ranges parse back with the page-range parser`() {
        // The serializer stores ranges as the text PageSelection.parse reads, so a preset file stays legible.
        val stored = json.encodeToString(PageSelection.serializer(), rich.pages)
        val parsed = json.decodeFromString<PageSelection>(stored)
        assertEquals(listOf(IntRange(1, 5), IntRange(8, 9)), parsed.ranges)
        assertEquals(listOf(1, 3, 5, 9), parsed.resolve(10))
    }

    @Test
    fun `formatRanges round-trips through parse`() {
        val text = PageSelection.formatRanges(listOf(IntRange(1, 5), IntRange(8, 9), IntRange(3, 3)))
        assertEquals("1-5, 8-9, 3", text)
        assertEquals(listOf(IntRange(1, 5), IntRange(8, 9), IntRange(3, 3)), PageSelection.parse(text, 20)?.ranges)
        assertEquals("", PageSelection.formatRanges(null))
        assertEquals("1-2147483647", PageSelection.formatRanges(listOf(IntRange(1, Int.MAX_VALUE))))
    }
}