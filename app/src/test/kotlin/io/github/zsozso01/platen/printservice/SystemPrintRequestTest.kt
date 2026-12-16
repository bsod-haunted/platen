package io.github.zsozso01.platen.printservice

import android.print.PrintAttributes
import io.github.zsozso01.platen.core.model.ColorMode
import io.github.zsozso01.platen.core.model.Sides
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The framework's `PrintAttributes.*` constants are compile-time constants, so they are inlined and
 * usable here even though the framework classes themselves do not exist on the JVM test classpath.
 */
class SystemPrintRequestTest {
    private fun request(
        copies: Int = 1,
        pageRanges: List<IntRange>? = null,
        duplexMode: Int = PrintAttributes.DUPLEX_MODE_NONE,
        colorMode: Int = PrintAttributes.COLOR_MODE_COLOR,
        paperMils: Pair<Int, Int>? = null,
    ) = SystemPrintRequest(copies, pageRanges, duplexMode, colorMode, paperMils)

    @Test
    fun `framework page ranges become one-based inclusive platen ranges`() {
        val settings = request(pageRanges = listOf(IntRange(0, 4), IntRange(7, 7), IntRange(0, Int.MAX_VALUE))).toPrintSettings()
        assertEquals(listOf(IntRange(1, 5), IntRange(8, 8), IntRange(1, Int.MAX_VALUE)), settings.pages.ranges)
    }

    @Test
    fun `missing or empty page ranges mean every page`() {
        assertNull(request().toPrintSettings().pages.ranges)
        assertNull(request(pageRanges = emptyList()).toPrintSettings().pages.ranges)
    }

    @Test
    fun `duplex modes map to sides`() {
        assertEquals(Sides.TWO_SIDED_LONG_EDGE, request(duplexMode = PrintAttributes.DUPLEX_MODE_LONG_EDGE).toPrintSettings().sides)
        assertEquals(Sides.TWO_SIDED_SHORT_EDGE, request(duplexMode = PrintAttributes.DUPLEX_MODE_SHORT_EDGE).toPrintSettings().sides)
        assertEquals(Sides.ONE_SIDED, request(duplexMode = PrintAttributes.DUPLEX_MODE_NONE).toPrintSettings().sides)
        assertEquals(Sides.ONE_SIDED, request(duplexMode = 0).toPrintSettings().sides)
    }

    @Test
    fun `colour modes map`() {
        assertEquals(ColorMode.MONOCHROME, request(colorMode = PrintAttributes.COLOR_MODE_MONOCHROME).toPrintSettings().color)
        assertEquals(ColorMode.COLOR, request(colorMode = PrintAttributes.COLOR_MODE_COLOR).toPrintSettings().color)
        assertEquals(ColorMode.AUTO, request(colorMode = 0).toPrintSettings().color)
    }

    @Test
    fun `paper in mils becomes hundredths of a millimetre`() {
        val paper = request(paperMils = 1000 to 2000).toPrintSettings().paper
        assertEquals(2540, paper?.widthHundredthsMm)
        assertEquals(5080, paper?.heightHundredthsMm)
        assertNull(request().toPrintSettings().paper)
    }

    @Test
    fun `copies are clamped to what platen accepts`() {
        assertEquals(1, request(copies = 0).toPrintSettings().copies)
        assertEquals(999, request(copies = 5000).toPrintSettings().copies)
        assertEquals(3, request(copies = 3).toPrintSettings().copies)
    }
}