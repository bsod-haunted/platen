package io.github.zsozso01.platen.backend.raster

import io.github.zsozso01.platen.core.engine.BackendJob
import io.github.zsozso01.platen.core.engine.ManualDuplexOptions
import io.github.zsozso01.platen.core.engine.Pass
import io.github.zsozso01.platen.core.engine.PrintPlan
import io.github.zsozso01.platen.core.engine.PrintPlanner
import io.github.zsozso01.platen.core.engine.RasterFaces
import io.github.zsozso01.platen.core.model.ColorMode
import io.github.zsozso01.platen.core.model.DocumentFormat
import io.github.zsozso01.platen.core.model.JobEvent
import io.github.zsozso01.platen.core.model.MarginSetting
import io.github.zsozso01.platen.core.model.MediaSize
import io.github.zsozso01.platen.core.model.PrintSettings
import io.github.zsozso01.platen.core.model.PrinterCapabilities
import io.github.zsozso01.platen.core.model.RasterProfile
import io.github.zsozso01.platen.core.model.Sides
import io.github.zsozso01.platen.protocol.raster.PclXlColorSpace
import io.github.zsozso01.platen.protocol.raster.PclXlMediaSize
import io.github.zsozso01.platen.protocol.raster.PclXlRasterPage
import io.github.zsozso01.platen.protocol.raster.PclXlReader
import io.github.zsozso01.platen.testing.support.SolidBlockRasterizer
import io.github.zsozso01.platen.testing.support.SyntheticDocument
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PclXlBackendTest {
    /** A PCL XL laser as the PJL route reports it, at a resolution low enough for pixel-exact checks in milliseconds. */
    private val laser = PrinterCapabilities(
        formats = listOf(DocumentFormat.PCLXL),
        colorModes = setOf(ColorMode.AUTO, ColorMode.COLOR, ColorMode.MONOCHROME),
        sides = setOf(Sides.ONE_SIDED, Sides.TWO_SIDED_LONG_EDGE, Sides.TWO_SIDED_SHORT_EDGE),
        mediaSizes = listOf(MediaSize.A4, MediaSize.LETTER, MediaSize.A5),
        raster = RasterProfile(colorTypes = listOf("sgray_8", "srgb_8"), resolutionsDpi = listOf(50)),
    )

    /** A page as the printer would print it: the images composed on the white sheet. */
    private class Decoded(val page: PclXlRasterPage, val widthPixels: Int, val heightPixels: Int) {
        val rows: List<ByteArray> = page.compose(widthPixels, heightPixels)
        val colorSpace get() = page.colorSpace
        val resolutionDpi get() = page.resolutionDpi
        fun gray(x: Int, y: Int): Int = rows[y][x * colorSpace.bytesPerPixel].toInt() and 0xFF
        fun int(attribute: Int): Int? = page.beginPage.int(attribute)
    }

    private fun write(plan: PrintPlan, document: SyntheticDocument, pass: Pass = plan.passes.first(), events: MutableList<JobEvent> = mutableListOf()): List<Decoded> {
        val out = ByteArrayOutputStream()
        PclXlBackend(bandRows = 7).write(BackendJob(plan, document, SolidBlockRasterizer(), RasterFaces.build(plan, pass, ManualDuplexOptions())), out, events::add)
        val sheet = plan.layout.sheet
        val dpi = plan.raster!!.dpi
        return PclXlReader(ByteArrayInputStream(out.toByteArray())).rasterPages().map { Decoded(it, sheet.widthPixels(dpi), sheet.heightPixels(dpi)) }
    }

    private fun plan(pages: Int, settings: PrintSettings = PrintSettings(), caps: PrinterCapabilities = laser): Pair<PrintPlan, SyntheticDocument> {
        val doc = SyntheticDocument.a4Pages(pages, asPdf = false)
        return PrintPlanner.plan(doc, settings, caps) to doc
    }

    @Test
    fun `pages come out in order, the size of the sheet at the planned resolution`() {
        val (plan, doc) = plan(3, PrintSettings(color = ColorMode.MONOCHROME))
        assertEquals(DocumentFormat.PCLXL, plan.format)
        val events = mutableListOf<JobEvent>()
        val pages = write(plan, doc, events = events)
        assertEquals(3, pages.size)
        pages.forEach {
            // A4 at 50 dpi is 413 x 585 pixels
            assertEquals(413, it.widthPixels)
            assertEquals(585, it.heightPixels)
            assertEquals(50, it.resolutionDpi)
            assertEquals(PclXlColorSpace.GRAY, it.colorSpace)
            assertEquals(2, it.int(0x25), "MediaSize eA4Paper")
            assertEquals(0, it.int(0x34), "SimplexPageMode")
        }
        assertEquals(listOf(1, 2, 3).map(SolidBlockRasterizer::shade), pages.map { it.gray(200, 300) })
        assertEquals<List<JobEvent>>(listOf(JobEvent.Preparing(1, 3), JobEvent.Preparing(2, 3), JobEvent.Preparing(3, 3)), events)
    }

    @Test
    fun `colour jobs write RGB pixels`() {
        val (plan, doc) = plan(1, PrintSettings(color = ColorMode.COLOR))
        val page = write(plan, doc).single()
        assertEquals(PclXlColorSpace.RGB, page.colorSpace)
        assertEquals(413 * 3, page.rows[0].size)
    }

    @Test
    fun `the page lands where the layout put it`() {
        val (plan, doc) = plan(1, PrintSettings(margins = MarginSetting.None, color = ColorMode.MONOCHROME))
        val page = write(plan, doc).single()
        assertEquals(SolidBlockRasterizer.MARKER, page.gray(3, 3), "marker in the top-left corner")
        assertEquals(SolidBlockRasterizer.shade(1), page.gray(page.widthPixels - 3, page.heightPixels - 3))
    }

    @Test
    fun `printer duplex alternates front and back and never turns the back`() {
        // A profile asking PWG-style rotated backs must not affect PCL XL: the printer turns the sheet itself.
        val caps = laser.copy(raster = laser.raster!!.copy(sheetBack = "rotated"))
        val (plan, doc) = plan(3, PrintSettings(sides = Sides.TWO_SIDED_LONG_EDGE, margins = MarginSetting.None, color = ColorMode.MONOCHROME), caps)
        val pages = write(plan, doc)
        assertEquals(4, pages.size, "three pages padded to two sheets")
        assertEquals(listOf(0, 1, 0, 1), pages.map { it.int(0x36) }, "DuplexPageSide front, back, front, back")
        assertTrue(pages.all { it.int(0x35) == 1 }, "long edge is vertical binding")
        assertTrue(pages.all { it.int(0x34) == null }, "no SimplexPageMode on duplex pages")
        assertEquals(SolidBlockRasterizer.MARKER, pages[1].gray(3, 3), "the back keeps its marker top-left")
        assertTrue(pages[3].rows.all { row -> row.all { it == 0xFF.toByte() } }, "the padding face is white")
    }

    @Test
    fun `short-edge duplex is horizontal binding`() {
        val (plan, doc) = plan(2, PrintSettings(sides = Sides.TWO_SIDED_SHORT_EDGE, color = ColorMode.MONOCHROME))
        assertTrue(write(plan, doc).all { it.int(0x35) == 0 })
    }

    @Test
    fun `manual duplex passes are one-sided`() {
        val (plan, doc) = plan(4, PrintSettings(sides = Sides.TWO_SIDED_LONG_EDGE, color = ColorMode.MONOCHROME), laser.copy(sides = setOf(Sides.ONE_SIDED)))
        val (fronts, backs) = plan.passes
        assertEquals(listOf(1, 3).map(SolidBlockRasterizer::shade), write(plan, doc, fronts).map { it.gray(200, 300) })
        val backPages = write(plan, doc, backs)
        assertEquals(listOf(2, 4).map(SolidBlockRasterizer::shade), backPages.map { it.gray(200, 300) })
        assertTrue(backPages.all { it.int(0x34) == 0 && it.int(0x35) == null })
    }

    @Test
    fun `sizes PCL XL names are sent by name and others by their dimensions`() {
        assertEquals(PclXlMediaSize.Standard(PclXlMediaSize.Named.A4), PclXlBackend.mediaSizeOf(MediaSize.A4))
        assertEquals(PclXlMediaSize.Standard(PclXlMediaSize.Named.LETTER), PclXlBackend.mediaSizeOf(MediaSize(21600, 27900)))
        assertEquals(PclXlMediaSize.Standard(PclXlMediaSize.Named.A3), PclXlBackend.mediaSizeOf(MediaSize.A3))
        val a5 = PclXlBackend.mediaSizeOf(MediaSize.A5) as PclXlMediaSize.Custom
        assertEquals(5.827f, a5.widthInches, 0.001f)
        assertEquals(8.268f, a5.heightInches, 0.001f)
        // A landscape sheet is not matched to the portrait size of the same paper.
        assertTrue(PclXlBackend.mediaSizeOf(MediaSize.A4.rotated()) is PclXlMediaSize.Custom)
    }

    @Test
    fun `an A5 job carries a custom media size`() {
        val (plan, doc) = plan(1, PrintSettings(paper = MediaSize.A5, color = ColorMode.MONOCHROME))
        val page = write(plan, doc).single()
        assertNull(page.int(0x25))
        assertEquals(0x2F in page.page.beginPage.attributes, true)
    }

    @Test
    fun `blank faces send no image, and the class 2_0 switch avoids delta rows`() {
        val (plan, doc) = plan(1, PrintSettings(sides = Sides.TWO_SIDED_LONG_EDGE, color = ColorMode.MONOCHROME))
        val pages = write(plan, doc)
        assertTrue(pages[1].page.images.isEmpty(), "the padding back is an empty page")
        val out = ByteArrayOutputStream()
        PclXlBackend(deltaRow = false).write(BackendJob(plan, doc, SolidBlockRasterizer(), RasterFaces.build(plan, plan.passes.first(), ManualDuplexOptions())), out) {}
        assertTrue(String(out.toByteArray(), 0, 20, Charsets.ISO_8859_1).startsWith(") HP-PCL XL;2;0;"))
        val decoded = PclXlReader(ByteArrayInputStream(out.toByteArray())).rasterPages()
        assertEquals(2, decoded.size)
    }

    @Test
    fun `a pass-through plan cannot be written`() {
        val pdfDoc = SyntheticDocument.a4Pages(1)
        val pdfPlan = PrintPlanner.plan(pdfDoc, PrintSettings(), io.github.zsozso01.platen.testing.support.laserCaps)
        assertFailsWith<IllegalArgumentException> {
            PclXlBackend().write(BackendJob(pdfPlan, pdfDoc, SolidBlockRasterizer()), ByteArrayOutputStream()) {}
        }
    }
}
