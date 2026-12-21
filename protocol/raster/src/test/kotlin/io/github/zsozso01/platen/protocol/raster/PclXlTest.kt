package io.github.zsozso01.platen.protocol.raster

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PclXlTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun write(dpi: Int = 100, blockRows: Int = PclXlWriter.DEFAULT_BLOCK_ROWS, pages: List<Pair<PclXlPage, List<ByteArray>>>): ByteArray {
        val out = ByteArrayOutputStream()
        PclXlWriter(out, dpi, blockRows).use { w ->
            for ((page, rows) in pages) {
                w.startPage(page)
                rows.forEach(w::writeLine)
                w.endPage()
            }
        }
        return out.toByteArray()
    }

    private val a4 = PclXlMediaSize.Standard(PclXlMediaSize.Named.A4)

    // --- byte-exact ---------------------------------------------------------------------------------

    @Test
    fun `a tiny grey page is written byte for byte as the feature reference lays it out`() {
        val page = PclXlPage(3, 2, PclXlColorSpace.GRAY, a4)
        val actual = write(pages = listOf(page to listOf(bytes(0x00, 0x80, 0xFF), bytes(0xFF, 0xFF, 0xFF))))
        val expected = ") HP-PCL XL;2;0;Comment Platen\n".toByteArray(Charsets.US_ASCII) + bytes(
            // BeginSession: UnitsPerMeasure 100 x 100, Measure eInch, ErrorReport eErrorPage
            0xD1, 0x64, 0x00, 0x64, 0x00, 0xF8, 0x89, 0xC0, 0x00, 0xF8, 0x86, 0xC0, 0x02, 0xF8, 0x8F, 0x41,
            // OpenDataSource: SourceType eDefaultDataSource, DataOrg eBinaryLowByteFirst
            0xC0, 0x00, 0xF8, 0x88, 0xC0, 0x01, 0xF8, 0x82, 0x48,
            // BeginPage: Orientation ePortrait, MediaSize eA4Paper, SimplexPageMode eSimplexFrontSide
            0xC0, 0x00, 0xF8, 0x28, 0xC0, 0x02, 0xF8, 0x25, 0xC0, 0x00, 0xF8, 0x34, 0x43,
            // SetColorSpace eGray; SetROP 204; SetCursor (0, 0)
            0xC0, 0x01, 0xF8, 0x03, 0x6A,
            0xC0, 0xCC, 0xF8, 0x2C, 0x7B,
            0xD3, 0x00, 0x00, 0x00, 0x00, 0xF8, 0x4C, 0x6B,
            // BeginImage: eDirectPixel, e8Bit, SourceWidth 3, SourceHeight 2, DestinationSize 3 x 2
            0xC0, 0x00, 0xF8, 0x64, 0xC0, 0x02, 0xF8, 0x62, 0xC1, 0x03, 0x00, 0xF8, 0x6C, 0xC1, 0x02, 0x00, 0xF8, 0x6B,
            0xD1, 0x03, 0x00, 0x02, 0x00, 0xF8, 0x67, 0xB0,
            // ReadImage: StartLine 0, BlockHeight 2, eRLECompression, 9 bytes of data
            0xC1, 0x00, 0x00, 0xF8, 0x6D, 0xC1, 0x02, 0x00, 0xF8, 0x63, 0xC0, 0x01, 0xF8, 0x65, 0xB1,
            0xFA, 0x09, 0x00, 0x00, 0x00,
            // row 1 padded to 00 80 FF 00: four literals; row 2 padded to FF FF FF 00: FF three times, one literal 00
            0x03, 0x00, 0x80, 0xFF, 0x00, 0xFE, 0xFF, 0x00, 0x00,
            // EndImage, EndPage, CloseDataSource, EndSession
            0xB2, 0x44, 0x49, 0x42,
        )
        assertContentEquals(expected, actual)
    }

    @Test
    fun `duplex, custom paper and RGB are written as their attributes`() {
        val page = PclXlPage(1, 1, PclXlColorSpace.RGB, PclXlMediaSize.Custom(4f, 6f), PclXlDuplex(shortEdge = true, back = true))
        val ops = operators(write(pages = listOf(page to listOf(bytes(1, 2, 3)))))
        val begin = ops.single { it.code == PclXl.Op.BEGIN_PAGE }
        assertEquals(listOf(4.0, 6.0), begin.attributes[PclXl.Attr.CUSTOM_MEDIA_SIZE]?.elements?.toList())
        assertEquals(PclXl.Tag.REAL32_XY, begin.attributes[PclXl.Attr.CUSTOM_MEDIA_SIZE]?.tag)
        assertEquals(PclXl.Enum.MEASURE_INCH, begin.int(PclXl.Attr.CUSTOM_MEDIA_SIZE_UNITS))
        assertNull(begin.attributes[PclXl.Attr.MEDIA_SIZE])
        assertEquals(PclXl.Enum.DUPLEX_HORIZONTAL_BINDING, begin.int(PclXl.Attr.DUPLEX_PAGE_MODE))
        assertEquals(PclXl.Enum.BACK_MEDIA_SIDE, begin.int(PclXl.Attr.DUPLEX_PAGE_SIDE))
        assertNull(begin.attributes[PclXl.Attr.SIMPLEX_PAGE_MODE])
        assertEquals(PclXlColorSpace.RGB.value, ops.single { it.code == PclXl.Op.SET_COLOR_SPACE }.int(PclXl.Attr.COLOR_SPACE))

        val front = operators(write(pages = listOf(page.copy(duplex = PclXlDuplex(shortEdge = false, back = false)) to listOf(bytes(1, 2, 3)))))
            .single { it.code == PclXl.Op.BEGIN_PAGE }
        assertEquals(PclXl.Enum.DUPLEX_VERTICAL_BINDING, front.int(PclXl.Attr.DUPLEX_PAGE_MODE))
        assertEquals(PclXl.Enum.FRONT_MEDIA_SIDE, front.int(PclXl.Attr.DUPLEX_PAGE_SIDE))
    }

    @Test
    fun `the operators come in the order the feature reference requires`() {
        val page = PclXlPage(5, 5, PclXlColorSpace.GRAY, a4)
        val rows = List(5) { ByteArray(5) }
        val codes = operators(write(blockRows = 2, pages = listOf(page to rows, page to rows))).map { it.code }
        val pageOps = listOf(
            PclXl.Op.BEGIN_PAGE, PclXl.Op.SET_COLOR_SPACE, PclXl.Op.SET_ROP, PclXl.Op.SET_CURSOR, PclXl.Op.BEGIN_IMAGE,
            PclXl.Op.READ_IMAGE, PclXl.Op.READ_IMAGE, PclXl.Op.READ_IMAGE, PclXl.Op.END_IMAGE, PclXl.Op.END_PAGE,
        )
        assertEquals(
            listOf(PclXl.Op.BEGIN_SESSION, PclXl.Op.OPEN_DATA_SOURCE) + pageOps + pageOps + listOf(PclXl.Op.CLOSE_DATA_SOURCE, PclXl.Op.END_SESSION),
            codes,
        )
    }

    @Test
    fun `blocks are numbered by their first line and the last block is short`() {
        val page = PclXlPage(2, 5, PclXlColorSpace.GRAY, a4)
        val reads = operators(write(blockRows = 2, pages = listOf(page to List(5) { ByteArray(2) }))).filter { it.code == PclXl.Op.READ_IMAGE }
        assertEquals(listOf(0, 2, 4), reads.map { it.int(PclXl.Attr.START_LINE) })
        assertEquals(listOf(2, 2, 1), reads.map { it.int(PclXl.Attr.BLOCK_HEIGHT) })
    }

    @Test
    fun `a writer given no page writes nothing`() {
        val out = ByteArrayOutputStream()
        PclXlWriter(out, 300).close()
        assertEquals(0, out.size())
    }

    // --- round trips --------------------------------------------------------------------------------

    @Test
    fun `random pages read back pixel for pixel in both colour spaces and odd widths`() {
        val random = Random(42)
        for (space in PclXlColorSpace.entries) {
            for (width in listOf(1, 2, 3, 4, 5, 127, 130, 257)) {
                val page = PclXlPage(width, 23, space, a4)
                // Mixed content: noise, flat areas and short runs, so every PackBits path is taken.
                val rows = List(page.heightPixels) { y ->
                    ByteArray(page.bytesPerLine) { x ->
                        when (y % 4) {
                            0 -> random.nextInt(256).toByte()
                            1 -> 0xFF.toByte()
                            2 -> (x / 3).toByte()
                            else -> if (random.nextInt(4) == 0) random.nextInt(256).toByte() else 0
                        }
                    }
                }
                val decoded = PclXlReader(ByteArrayInputStream(write(dpi = 600, blockRows = 7, pages = listOf(page to rows)))).rasterPages().single()
                assertEquals(width, decoded.widthPixels)
                assertEquals(23, decoded.heightPixels)
                assertEquals(space, decoded.colorSpace)
                assertEquals(600, decoded.resolutionDpi)
                rows.forEachIndexed { y, row -> assertContentEquals(row, decoded.rows[y], "$space width $width row $y") }
            }
        }
    }

    @Test
    fun `PackBits never makes a row longer than one control byte per 128 bytes`() {
        val random = Random(7)
        repeat(200) {
            val row = ByteArray(random.nextInt(1, 2000)) { random.nextInt(256).toByte() }
            val out = ByteArrayBuilder()
            PclXlWriter.encodeRow(row, out)
            assertTrue(out.size <= row.size + (row.size + 127) / 128, "row of ${row.size} encoded to ${out.size}")
            assertContentEquals(row, PclXlReader.unpackBits(out.buffer.copyOf(out.size), row.size.toLong()))
        }
    }

    @Test
    fun `long runs are split at 128 bytes`() {
        val out = ByteArrayBuilder()
        PclXlWriter.encodeRow(ByteArray(300) { 7 }, out)
        // 128 + 128 + 44
        assertContentEquals(bytes(0x81, 7, 0x81, 7, 0xD5, 7), out.buffer.copyOf(out.size))
    }

    @Test
    fun `a big-endian stream with every data type is read`() {
        val stream = "( HP-PCL XL;2;0;\n".toByteArray() + bytes(
            0xC1, 0x01, 0x02, 0xF8, 0x10, // uint16 0x0102
            0xC3, 0xFF, 0xFE, 0xF8, 0x11, // sint16 -2
            0xC2, 0x00, 0x00, 0x01, 0x00, 0xF8, 0x12, // uint32 256
            0xC4, 0xFF, 0xFF, 0xFF, 0xFF, 0xF8, 0x13, // sint32 -1
            0xC5, 0x3F, 0xC0, 0x00, 0x00, 0xF8, 0x14, // real32 1.5
            0xC8, 0xC0, 0x02, 0x41, 0x42, 0xF8, 0x15, // ubyte_array "AB"
            0xE1, 0x00, 0x01, 0x00, 0x02, 0x00, 0x03, 0x00, 0x04, 0xF9, 0x00, 0x16, // uint16_box, attr_uint16
            0x47,
        )
        val reader = PclXlReader(ByteArrayInputStream(stream))
        val op = reader.nextOperator()!!
        assertEquals(PclXl.Op.COMMENT, op.code)
        assertEquals(0x0102, op.int(0x10))
        assertEquals(-2, op.int(0x11))
        assertEquals(256, op.int(0x12))
        assertEquals(-1, op.int(0x13))
        assertEquals(1.5, op.attributes[0x14]!!.elements.single())
        assertEquals(listOf(65.0, 66.0), op.attributes[0x15]!!.elements.toList())
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0), op.attributes[0x16]!!.elements.toList())
        assertNull(reader.nextOperator())
    }

    // --- malformed input ----------------------------------------------------------------------------

    private fun valid(): ByteArray = write(pages = listOf(PclXlPage(4, 3, PclXlColorSpace.GRAY, a4) to List(3) { bytes(1, 2, 3, 4) }))

    private fun operators(stream: ByteArray): List<PclXlOperator> {
        val reader = PclXlReader(ByteArrayInputStream(stream))
        return generateSequence { reader.nextOperator() }.toList()
    }

    private fun assertRejected(stream: ByteArray, message: String) {
        val e = assertFailsWith<PclXlException> { PclXlReader(ByteArrayInputStream(stream)).rasterPages() }
        assertTrue(message in e.message.orEmpty(), "expected \"$message\" in \"${e.message}\"")
    }

    @Test
    fun `a stream cut anywhere is rejected, never read as complete`() {
        val stream = valid()
        assertEquals(1, PclXlReader(ByteArrayInputStream(stream)).rasterPages().size)
        for (cut in 0 until stream.size) {
            assertFailsWith<PclXlException>("cut at $cut of ${stream.size}") {
                PclXlReader(ByteArrayInputStream(stream.copyOf(cut))).rasterPages()
            }
        }
    }

    @Test
    fun `missing or ASCII stream headers are rejected`() {
        assertRejected("%PDF-1.7\n".toByteArray(), "missing PCL XL stream header")
        assertRejected("' HP-PCL XL;2;0;\n".toByteArray(), "ASCII")
        assertRejected(ByteArray(1000) { 'x'.code.toByte() }, "longer than")
    }

    @Test
    fun `an unknown tag is rejected`() {
        assertRejected(PclXl.STREAM_HEADER.toByteArray() + bytes(0x3F), "unknown tag 0x3F")
        assertRejected(PclXl.STREAM_HEADER.toByteArray() + bytes(0xC6, 0, 0, 0, 0), "unknown tag 0xC6")
    }

    @Test
    fun `values and attribute ids that do not pair up are rejected`() {
        assertRejected(PclXl.STREAM_HEADER.toByteArray() + bytes(0xF8, 0x03, 0x6A), "has no value")
        assertRejected(PclXl.STREAM_HEADER.toByteArray() + bytes(0xC0, 0x01, 0xC0, 0x01, 0xF8, 0x03, 0x6A), "followed by another value")
        assertRejected(PclXl.STREAM_HEADER.toByteArray() + bytes(0xC0, 0x01, 0x6A), "has no attribute id")
    }

    @Test
    fun `a hostile embedded data length is refused before anything is allocated`() {
        val stream = valid()
        val at = indexOf(stream, bytes(0xB1, 0xFA))
        stream[at + 2] = 0xFF.toByte()
        stream[at + 3] = 0xFF.toByte()
        stream[at + 4] = 0xFF.toByte()
        stream[at + 5] = 0x7F
        assertRejected(stream, "exceeds")
    }

    @Test
    fun `RLE data that expands past its block is rejected`() {
        // 0x81 0x00 is 128 zero bytes, but the block is three rows of four padded bytes.
        val stream = valid()
        val at = indexOf(stream, bytes(0xB1, 0xFA))
        val head = stream.copyOf(at + 1)
        val tail = stream.copyOfRange(at + 6 + readLe32(stream, at + 2), stream.size)
        assertRejected(head + bytes(0xFA, 2, 0, 0, 0, 0x81, 0x00) + tail, "expands past")
    }

    @Test
    fun `image data that does not fill its block is rejected`() {
        val stream = valid()
        val at = indexOf(stream, bytes(0xB1, 0xFA))
        val head = stream.copyOf(at + 1)
        val tail = stream.copyOfRange(at + 6 + readLe32(stream, at + 2), stream.size)
        assertRejected(head + bytes(0xFA, 2, 0, 0, 0, 0x00, 0x01) + tail, "expected 12")
    }

    @Test
    fun `a page without its image or with lines missing is rejected`() {
        val header = PclXl.STREAM_HEADER.toByteArray()
        assertRejected(header + bytes(0xC0, 0x00, 0xF8, 0x28, 0x43, 0x44), "page without an image")
        assertRejected(header + bytes(0xC0, 0x00, 0xF8, 0x28, 0x43), "stream ends inside a page")
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int =
        (0..haystack.size - needle.size).first { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    private fun readLe32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}
