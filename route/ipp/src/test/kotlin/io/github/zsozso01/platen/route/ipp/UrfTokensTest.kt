package io.github.zsozso01.platen.route.ipp

import io.github.zsozso01.platen.core.model.Quality
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UrfTokensTest {
    @Test
    fun `a real-world token set decodes to the capabilities it describes`() {
        // The exact token set a Windows print server queue reported for a real AirPrint printer.
        val decoded = UrfTokens.decode(
            listOf("CP1", "MT1-2-8-9-10-11", "PQ3-4-5", "RS600", "SRGB24", "OB10", "W8", "DEVW8", "DEVRGB24", "ADOBERGB24", "DM3", "IS19-1-2", "V1.4", "FN3"),
        )
        assertEquals(listOf(600), decoded.resolutionsDpi)
        assertEquals(setOf(Quality.DRAFT, Quality.NORMAL, Quality.HIGH), decoded.qualities)
        assertEquals(listOf("sgray_8", "srgb_8"), decoded.colorTypes)
        assertEquals(1, decoded.maxCopies)
        assertEquals("rotated", decoded.sheetBack)
    }

    @Test
    fun `an Apple-style token set decodes the same way`() {
        val decoded = UrfTokens.decode(listOf("W8", "SRGB24", "V1.5", "RS300", "IS7", "MT11", "PQ4", "OB9", "IFU0", "OFU0", "CP99"))
        assertEquals(listOf(300), decoded.resolutionsDpi)
        assertEquals(setOf(Quality.NORMAL), decoded.qualities)
        assertEquals(listOf("sgray_8", "srgb_8"), decoded.colorTypes)
        assertEquals(99, decoded.maxCopies)
        assertNull(decoded.sheetBack, "no DM token, no sheet-back")
    }

    @Test
    fun `DM1 to DM4 decode to the sheet-back keywords CUPS maps them to`() {
        assertEquals("normal", UrfTokens.decode(listOf("DM1")).sheetBack)
        assertEquals("flipped", UrfTokens.decode(listOf("DM2")).sheetBack)
        assertEquals("rotated", UrfTokens.decode(listOf("DM3")).sheetBack)
        assertEquals("manual-tumble", UrfTokens.decode(listOf("DM4")).sheetBack)
        assertEquals("flipped", UrfTokens.decode(listOf(" dm2 ")).sheetBack, "case and space do not matter")
    }

    @Test
    fun `the first known DM token counts, as in CUPS`() {
        assertEquals("flipped", UrfTokens.decode(listOf("DM2", "DM3")).sheetBack)
        assertEquals("rotated", UrfTokens.decode(listOf("DM9", "DM3", "DM1")).sheetBack, "an unknown DM value is skipped")
    }

    @Test
    fun `malformed DM tokens yield no sheet-back`() {
        assertNull(UrfTokens.decode(listOf("DM", "DM0", "DM5", "DM9", "DMx", "DM1-2", "DM-1", "DM01")).sheetBack)
    }

    @Test
    fun `RS ranges expand to both ends, single values stay single`() {
        assertEquals(listOf(200, 300), UrfTokens.decode(listOf("RS200-300")).resolutionsDpi)
        assertEquals(listOf(300, 600), UrfTokens.decode(listOf("RS300-600")).resolutionsDpi)
        assertEquals(listOf(120, 240), UrfTokens.decode(listOf("RS120-240")).resolutionsDpi)
        assertEquals(listOf(300), UrfTokens.decode(listOf("RS300")).resolutionsDpi)
    }

    @Test
    fun `RS lists of three or more resolutions keep every value`() {
        assertEquals(listOf(300, 600, 1200), UrfTokens.decode(listOf("RS300-600-1200")).resolutionsDpi)
        assertEquals(listOf(150, 300, 600, 1200), UrfTokens.decode(listOf("RS1200-150-600-300")).resolutionsDpi)
    }

    @Test
    fun `invalid values inside an RS list are dropped, the valid ones kept`() {
        assertEquals(listOf(300, 1200), UrfTokens.decode(listOf("RS300-abc-1200")).resolutionsDpi)
        assertEquals(listOf(600), UrfTokens.decode(listOf("RS-600-")).resolutionsDpi)
        assertEquals(listOf(300), UrfTokens.decode(listOf("RS0-300-99999")).resolutionsDpi)
    }

    @Test
    fun `the largest CP token wins`() {
        assertEquals(255, UrfTokens.decode(listOf("CP1", "CP255")).maxCopies)
        assertEquals(1, UrfTokens.decode(listOf("CP1")).maxCopies)
    }

    @Test
    fun `malformed and unknown tokens are ignored, never fatal`() {
        val decoded = UrfTokens.decode(listOf("RS", "RSabc", "PQ", "PQx", "CP", "CPx", "", "   ", "V1.4", "DM1", "MT1", "OB9", "IS1", "FN3", "IFU0", "OFU0"))
        assertEquals(emptyList(), decoded.resolutionsDpi)
        assertEquals(emptySet<Quality>(), decoded.qualities)
        assertEquals(emptyList(), decoded.colorTypes)
        assertNull(decoded.maxCopies)
    }

    @Test
    fun `token case and surrounding space do not matter`() {
        val decoded = UrfTokens.decode(listOf(" rs300 ", "w8", "srGb24", "cp99", "pq4"))
        assertEquals(listOf(300), decoded.resolutionsDpi)
        assertEquals(listOf("sgray_8", "srgb_8"), decoded.colorTypes)
        assertEquals(99, decoded.maxCopies)
        assertEquals(setOf(Quality.NORMAL), decoded.qualities)
    }

    @Test
    fun `an empty token list decodes to nothing`() {
        val decoded = UrfTokens.decode(emptyList())
        assertEquals(emptyList(), decoded.resolutionsDpi)
        assertEquals(emptySet<Quality>(), decoded.qualities)
        assertEquals(emptyList(), decoded.colorTypes)
        assertNull(decoded.maxCopies)
    }
}
