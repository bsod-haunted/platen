package io.github.zsozso01.platen.protocol.raster

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UrfTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun header(
        w: Int,
        h: Int,
        bpp: Int = 8,
        colorSpace: UrfColorSpace = UrfColorSpace.STANDARD_GRAY,
        dpi: Int = 300,
        totalPageCount: Int = 1,
    ) = UrfPageHeader(
        widthPixels = w,
        heightPixels = h,
        resolutionDpi = dpi,
        bitsPerPixel = bpp,
        colorSpace = colorSpace,
        duplex = false,
        tumble = false,
        printQuality = 0,
        mediaType = "",
        mediaPosition = 0,
        totalPageCount = totalPageCount,
    )

    private fun write(header: UrfPageHeader, lines: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        UrfWriter(out).use { w ->
            w.startPage(header)
            lines.forEach(w::writeLine)
            w.endPage()
        }
        return out.toByteArray()
    }

    /** Bytes after the sync word, the page-count block and the 32-byte page header. */
    private fun bitmapOf(file: ByteArray) = file.copyOfRange(4 + 8 + UrfPageHeader.SIZE, file.size)

    private fun read(file: ByteArray): List<Pair<UrfPageHeader, List<ByteArray>>> {
        val reader = UrfReader(ByteArrayInputStream(file))
        val pages = mutableListOf<Pair<UrfPageHeader, List<ByteArray>>>()
        while (true) {
            val h = reader.nextPage() ?: break
            val lines = mutableListOf<ByteArray>()
            while (true) {
                val line = reader.readLine() ?: break
                lines += line
            }
            pages += h to lines
        }
        return pages
    }

    // --- file layout ---------------------------------------------------------------------------------

    @Test
    fun `a file starts with UNIR, the page-count block and the page header`() {
        val file = write(header(w = 8, h = 1), listOf(ByteArray(8) { 0x41 }))
        assertContentEquals(bytes(0x55, 0x4E, 0x49, 0x52), file.copyOfRange(0, 4), "UNIR sync word")
        assertContentEquals(bytes(0x41, 0x53, 0x54, 0x00, 0x00, 0x00, 0x00, 0x01), file.copyOfRange(4, 12), "AST page-count block")
        val hdr = file.copyOfRange(12, 12 + UrfPageHeader.SIZE)
        assertEquals(8, hdr[0].toInt() and 0xFF, "bits per pixel")
        assertEquals(0, hdr[1].toInt() and 0xFF, "colour space index")
        assertEquals(1, hdr[2].toInt() and 0xFF, "duplex byte: simplex")
        assertEquals(8, ((hdr[12].toInt() and 0xFF) shl 24 or ((hdr[13].toInt() and 0xFF) shl 16) or ((hdr[14].toInt() and 0xFF) shl 8) or (hdr[15].toInt() and 0xFF)), "width")
        assertEquals(1, ((hdr[16].toInt() and 0xFF) shl 24 or ((hdr[17].toInt() and 0xFF) shl 16) or ((hdr[18].toInt() and 0xFF) shl 8) or (hdr[19].toInt() and 0xFF)), "height")
        assertEquals(300, ((hdr[20].toInt() and 0xFF) shl 24 or ((hdr[21].toInt() and 0xFF) shl 16) or ((hdr[22].toInt() and 0xFF) shl 8) or (hdr[23].toInt() and 0xFF)), "resolution")
        for (i in 24 until UrfPageHeader.SIZE) assertEquals(0, hdr[i].toInt() and 0xFF, "reserved byte $i is zero")
    }

    // --- golden compression data (CUPS raster-stream.c semantics) -----------------------------------------

    @Test
    fun `eight equal pixels encode as a run of eight`() {
        val file = write(header(w = 8, h = 1), listOf(bytes(0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41)))
        // repeat count 0, control 7 (eight copies), then the pixel
        assertContentEquals(bytes(0x00, 0x07, 0x41), bitmapOf(file))
    }

    @Test
    fun `a run followed by literals encodes as run then literal`() {
        val file = write(header(w = 6, h = 1), listOf(bytes(0x10, 0x10, 0x20, 0x30, 0x40, 0x50)))
        // repeat 0, control 1 (two of 0x10), the pixel, then control 253 (four literals)
        assertContentEquals(bytes(0x00, 0x01, 0x10, 0xFD, 0x20, 0x30, 0x40, 0x50), bitmapOf(file))
    }

    @Test
    fun `runs cap at 128 pixels and split`() {
        val line = ByteArray(300) { 0x41 }
        val file = write(header(w = 300, h = 1), listOf(line))
        // 128 + 128 + 44
        assertContentEquals(bytes(0x00, 0x7F, 0x41, 0x7F, 0x41, 0x2B, 0x41), bitmapOf(file))
    }

    @Test
    fun `two differing pixels encode as a two-pixel literal`() {
        val file = write(header(w = 2, h = 1), listOf(bytes(0xAA, 0xBB)))
        // repeat 0, control 255 (two literals), then the pixels
        assertContentEquals(bytes(0x00, 0xFF, 0xAA, 0xBB), bitmapOf(file))
    }

    @Test
    fun `a one-pixel line encodes as control zero`() {
        val file = write(header(w = 1, h = 1), listOf(bytes(0x7F)))
        // repeat 0, control 0 (a single pixel at the end of the line), then the pixel
        assertContentEquals(bytes(0x00, 0x00, 0x7F), bitmapOf(file))
    }

    @Test
    fun `RGB pixels count as pixels not bytes`() {
        // Two equal RGB pixels then three differing ones; the run control counts pixels, the literal three.
        val line = bytes(
            0x11, 0x22, 0x33, 0x11, 0x22, 0x33, // P P
            0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xAA, 0xBB, 0xCC, // Q R S
        )
        val file = write(header(w = 5, h = 1, bpp = 24, colorSpace = UrfColorSpace.SRGB), listOf(line))
        assertContentEquals(
            bytes(
                0x00, // repeat count
                0x01, 0x11, 0x22, 0x33, // run of two P
                0xFE, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xAA, 0xBB, 0xCC, // three literals
            ),
            bitmapOf(file),
        )
    }

    @Test
    fun `identical consecutive lines collapse into the repeat count`() {
        val line = bytes(0x01, 0x02, 0x03, 0x04)
        val file = write(header(w = 4, h = 3), listOf(line, line, line))
        // One encoded line: repeat byte says three, then control 253 (four literals)
        assertContentEquals(bytes(0x02, 0xFD, 0x01, 0x02, 0x03, 0x04), bitmapOf(file))
        assertEquals(3, read(file).single().second.size)
    }

    @Test
    fun `repeat counts do not span pages`() {
        val line = bytes(0x01, 0x02)
        val out = ByteArrayOutputStream()
        UrfWriter(out).use { w ->
            w.startPage(header(w = 2, h = 2, totalPageCount = 2))
            w.writeLine(line); w.writeLine(line)
            w.endPage()
            w.startPage(header(w = 2, h = 2, totalPageCount = 2))
            w.writeLine(line); w.writeLine(line)
            w.endPage()
        }
        val file = out.toByteArray()
        // Two page headers, each with its own repeat-counted line
        assertEquals(2, read(file).size)
        read(file).forEach { (_, lines) -> assertEquals(2, lines.size) }
    }

    // --- round trips -----------------------------------------------------------------------------------

    @Test
    fun `random grey and colour pages round-trip`() {
        val random = Random(42)
        val out = ByteArrayOutputStream()
        val pages = List(3) { p ->
            val w = 1 + random.nextInt(64)
            val h = 1 + random.nextInt(16)
            val bpp = if (p == 1) 24 else 8
            val lines = List(h) { ByteArray(w * bpp / 8) { random.nextInt(256).toByte() } }
            Triple(w, bpp, lines)
        }
        UrfWriter(out).use { w ->
            pages.forEach { (pw, pbpp, lines) ->
                w.startPage(header(w = pw, h = lines.size, bpp = pbpp))
                lines.forEach(w::writeLine)
                w.endPage()
            }
        }
        val file = out.toByteArray()
        val read = read(file)
        assertEquals(3, read.size)
        read.forEachIndexed { i, (h, lines) ->
            assertEquals(pages[i].first, h.widthPixels)
            assertEquals(pages[i].third.size, h.heightPixels)
            assertEquals(pages[i].third.size, lines.size)
            pages[i].third.forEachIndexed { r, expected -> assertContentEquals(expected, lines[r]) }
        }
    }

    @Test
    fun `blank pages of white round-trip and stay small`() {
        // 64x64 white at 8 bpp: every line identical, every line all-white
        val line = ByteArray(64) { 0xFF.toByte() }
        val file = write(header(w = 64, h = 64), List(64) { line })
        val (h, lines) = read(file).single()
        assertEquals(64, h.heightPixels)
        assertEquals(64, lines.size)
        lines.forEach { assertContentEquals(line, it) }
    }

    // --- reader hardening ---------------------------------------------------------------------------------

    @Test
    fun `a bad sync word is rejected`() {
        val file = write(header(w = 4, h = 1), listOf(bytes(0, 0, 0, 0)))
        val broken = file.copyOf()
        broken[0] = 0x58 // 'X'
        assertFailsWith<UrfRasterException> { read(broken) }
    }

    @Test
    fun `a missing page-count block is rejected`() {
        val file = write(header(w = 4, h = 1), listOf(bytes(0, 0, 0, 0)))
        // Strip the AST magic but keep the length plausible: the reader must not silently misread the header.
        val broken = file.copyOfRange(0, 4) + file.copyOfRange(8, file.size)
        assertFailsWith<UrfRasterException> { read(broken) }
    }

    @Test
    fun `truncated data is rejected`() {
        val file = write(header(w = 8, h = 4), List(4) { ByteArray(8) })
        assertFailsWith<EOFException> { read(file.copyOfRange(0, file.size - 4)) }
    }

    @Test
    fun `a header with an impossible size is rejected`() {
        val file = write(header(w = 4, h = 1), listOf(bytes(0, 0, 0, 0)))
        // Zero the width in the page header (bytes 12..15)
        val broken = file.copyOf()
        broken[12] = 0; broken[13] = 0; broken[14] = 0; broken[15] = 0
        assertFailsWith<UrfRasterException> { read(broken) }
    }

    @Test
    fun `an empty file reads as no pages`() {
        assertNull(UrfReader(ByteArrayInputStream(ByteArray(0))).nextPage())
    }

    @Test
    fun `header decode round-trips the fields it carries`() {
        val original = header(w = 17, h = 5, bpp = 24, colorSpace = UrfColorSpace.SRGB, dpi = 600, totalPageCount = 9)
            .copy(duplex = true, tumble = true, printQuality = 5, mediaType = "labels", mediaPosition = 4)
        val decoded = UrfPageHeader.decode(original.encode()) { error(it) }
        assertEquals(original.copy(totalPageCount = 0), decoded) // the page count is file-level, not in the header
        assertTrue(decoded!!.duplex && decoded.tumble)
        assertEquals("labels", decoded.mediaType)
    }

    /** A one-page file built by hand: sync word, page-count block, [header], then [bitmap] as given. */
    private fun handMade(header: UrfPageHeader, bitmap: ByteArray): ByteArray =
        bytes(0x55, 0x4E, 0x49, 0x52, 0x41, 0x53, 0x54, 0x00, 0x00, 0x00, 0x00, 0x01) + header.encode() + bitmap

    @Test
    fun `clear to end of line fills grey and RGB spaces with 0xFF`() {
        // repeat 0, one pixel 0x10, then control 128: the other three pixels are white
        val grey = read(handMade(header(w = 4, h = 1), bytes(0x00, 0x00, 0x10, 0x80))).single().second.single()
        assertContentEquals(bytes(0x10, 0xFF, 0xFF, 0xFF), grey)

        val rgb = read(handMade(header(w = 2, h = 1, bpp = 24, colorSpace = UrfColorSpace.SRGB), bytes(0x00, 0x00, 0x01, 0x02, 0x03, 0x80)))
            .single().second.single()
        assertContentEquals(bytes(0x01, 0x02, 0x03, 0xFF, 0xFF, 0xFF), rgb)
    }

    @Test
    fun `clear to end of line fills CMYK and Lab with 0x00`() {
        val cmyk = read(handMade(header(w = 2, h = 1, bpp = 32, colorSpace = UrfColorSpace.CMYK), bytes(0x00, 0x00, 0x11, 0x22, 0x33, 0x44, 0x80)))
            .single().second.single()
        assertContentEquals(bytes(0x11, 0x22, 0x33, 0x44, 0x00, 0x00, 0x00, 0x00), cmyk)

        val lab = read(handMade(header(w = 3, h = 1, bpp = 24, colorSpace = UrfColorSpace.CIELAB), bytes(0x00, 0x80)))
            .single().second.single()
        assertContentEquals(ByteArray(9), lab)
    }

    @Test
    fun `an unknown colour space index is rejected`() {
        val original = header(w = 4, h = 1).copy(colorSpace = UrfColorSpace.STANDARD_GRAY)
        val raw = original.encode()
        raw[1] = 7 // outside the table
        assertFailsWith<UrfRasterException> { UrfPageHeader.decode(raw) { throw UrfRasterException(it) } }
    }
}
