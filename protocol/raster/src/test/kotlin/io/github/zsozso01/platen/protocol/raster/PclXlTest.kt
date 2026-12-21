package io.github.zsozso01.platen.protocol.raster

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PclXlTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun write(
        dpi: Int = 100,
        deltaRow: Boolean = true,
        bandRows: Int = PclXlWriter.DEFAULT_BAND_ROWS,
        pages: List<Pair<PclXlPage, List<ByteArray>>>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        PclXlWriter(out, dpi, deltaRow, bandRows).use { w ->
            for ((page, rows) in pages) {
                w.startPage(page)
                rows.forEach(w::writeLine)
                w.endPage()
            }
        }
        return out.toByteArray()
    }

    private val a4 = PclXlMediaSize.Standard(PclXlMediaSize.Named.A4)

    private fun operators(stream: ByteArray): List<PclXlOperator> {
        val reader = PclXlReader(ByteArrayInputStream(stream))
        return generateSequence { reader.nextOperator() }.toList()
    }

    private fun pages(stream: ByteArray) = PclXlReader(ByteArrayInputStream(stream)).rasterPages()

    private fun white(bytes: Int) = ByteArray(bytes) { -1 }

    // --- byte-exact ---------------------------------------------------------------------------------

    @Test
    fun `a tiny grey page is written byte for byte as the feature reference lays it out`() {
        val page = PclXlPage(3, 2, PclXlColorSpace.GRAY, a4)
        val actual = write(deltaRow = false, pages = listOf(page to listOf(bytes(0x00, 0x80, 0xFF), bytes(0xFF, 0xFF, 0x10))))
        val expected = ") HP-PCL XL;2;0;Comment Platen\n".toByteArray(Charsets.US_ASCII) + bytes(
            // BeginSession: UnitsPerMeasure 100 x 100, Measure eInch, ErrorReport eErrorPage
            0xD1, 0x64, 0x00, 0x64, 0x00, 0xF8, 0x89, 0xC0, 0x00, 0xF8, 0x86, 0xC0, 0x02, 0xF8, 0x8F, 0x41,
            // OpenDataSource: SourceType eDefaultDataSource, DataOrg eBinaryLowByteFirst
            0xC0, 0x00, 0xF8, 0x88, 0xC0, 0x01, 0xF8, 0x82, 0x48,
            // BeginPage: Orientation ePortrait, MediaSize eA4Paper, SimplexPageMode eSimplexFrontSide
            0xC0, 0x00, 0xF8, 0x28, 0xC0, 0x02, 0xF8, 0x25, 0xC0, 0x00, 0xF8, 0x34, 0x43,
            // SetColorSpace eGray; SetROP 204
            0xC0, 0x01, 0xF8, 0x03, 0x6A,
            0xC0, 0xCC, 0xF8, 0x2C, 0x7B,
            // SetCursor (0, 0): the band starts on the first row
            0xD3, 0x00, 0x00, 0x00, 0x00, 0xF8, 0x4C, 0x6B,
            // BeginImage: eDirectPixel, e8Bit, SourceWidth 3, SourceHeight 2, DestinationSize 3 x 2
            0xC0, 0x00, 0xF8, 0x64, 0xC0, 0x02, 0xF8, 0x62, 0xC1, 0x03, 0x00, 0xF8, 0x6C, 0xC1, 0x02, 0x00, 0xF8, 0x6B,
            0xD1, 0x03, 0x00, 0x02, 0x00, 0xF8, 0x67, 0xB0,
            // ReadImage: StartLine 0, BlockHeight 2, eRLECompression, 10 bytes of data
            0xC1, 0x00, 0x00, 0xF8, 0x6D, 0xC1, 0x02, 0x00, 0xF8, 0x63, 0xC0, 0x01, 0xF8, 0x65, 0xB1,
            0xFA, 0x0A, 0x00, 0x00, 0x00,
            // rows padded to 00 80 FF 00 and FF FF 10 00: four literal bytes each
            0x03, 0x00, 0x80, 0xFF, 0x00, 0x03, 0xFF, 0xFF, 0x10, 0x00,
            // EndImage, EndPage, CloseDataSource, EndSession
            0xB2, 0x44, 0x49, 0x42,
        )
        assertContentEquals(expected, actual)
    }

    @Test
    fun `delta rows are encoded as the feature reference describes`() {
        // Three padded rows of eight bytes: the first against zeros, the second changes two bytes, the third repeats it.
        val band = bytes(
            0, 5, 5, 0, 0, 0, 0, 9,
            0, 5, 7, 0, 0, 0, 0, 8,
            0, 5, 7, 0, 0, 0, 0, 8,
        )
        val out = ByteArrayBuilder()
        assertTrue(PclXlWriter.encodeDeltaBand(band, 3, 8, out))
        val expected = bytes(
            // row 1: replace 2 bytes at offset 1 (5 5), then 1 byte 4 further on (9)
            0x05, 0x00, 0x21, 5, 5, 0x04, 9,
            // row 2: replace 1 byte at offset 2 (7), then 1 byte 4 further on (8)
            0x04, 0x00, 0x02, 7, 0x04, 8,
            // row 3: unchanged
            0x00, 0x00,
        )
        assertContentEquals(expected, out.buffer.copyOf(out.size))
    }

    @Test
    fun `long delta offsets continue in extra bytes`() {
        for (offset in listOf(30, 31, 32, 285, 286, 287, 541, 1000)) {
            val row = ByteArray(PclXl.paddedRowBytes(offset + 9))
            row[offset] = 1
            val out = ByteArrayBuilder()
            assertTrue(PclXlWriter.encodeDeltaBand(row, 1, row.size, out))
            val encoded = out.buffer.copyOf(out.size)
            val extra = if (offset < 31) 0 else (offset - 31) / 255 + 1
            assertEquals(2 + 1 + extra + 1, encoded.size, "offset $offset")
            assertEquals(minOf(offset, 31), encoded[2].toInt() and 0x1F, "offset $offset")
            assertContentEquals(row, PclXlReader.undoDeltaRows(encoded, 1, row.size), "offset $offset")
        }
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
    fun `the stream header names protocol class 2_1 only when delta rows are allowed`() {
        val page = PclXlPage(4, 1, PclXlColorSpace.GRAY, a4) to listOf(ByteArray(4))
        assertTrue(String(write(pages = listOf(page)), Charsets.ISO_8859_1).startsWith(") HP-PCL XL;2;1;"))
        assertTrue(String(write(deltaRow = false, pages = listOf(page)), Charsets.ISO_8859_1).startsWith(") HP-PCL XL;2;0;"))
    }

    // --- bands --------------------------------------------------------------------------------------

    @Test
    fun `the operators come in the order the feature reference requires`() {
        val page = PclXlPage(5, 5, PclXlColorSpace.GRAY, a4)
        val rows = List(5) { ByteArray(5) }
        val codes = operators(write(bandRows = 2, pages = listOf(page to rows, page to rows))).map { it.code }
        val band = listOf(PclXl.Op.SET_CURSOR, PclXl.Op.BEGIN_IMAGE, PclXl.Op.READ_IMAGE, PclXl.Op.END_IMAGE)
        val pageOps = listOf(PclXl.Op.BEGIN_PAGE, PclXl.Op.SET_COLOR_SPACE, PclXl.Op.SET_ROP) + band + band + band + PclXl.Op.END_PAGE
        assertEquals(
            listOf(PclXl.Op.BEGIN_SESSION, PclXl.Op.OPEN_DATA_SOURCE) + pageOps + pageOps + listOf(PclXl.Op.CLOSE_DATA_SOURCE, PclXl.Op.END_SESSION),
            codes,
        )
    }

    @Test
    fun `a band is one image with one block, placed by the cursor, the last band short`() {
        val page = PclXlPage(2, 5, PclXlColorSpace.GRAY, a4)
        val stream = write(bandRows = 2, pages = listOf(page to List(5) { ByteArray(2) }))
        val ops = operators(stream)
        val reads = ops.filter { it.code == PclXl.Op.READ_IMAGE }
        assertEquals(listOf(0, 0, 0), reads.map { it.int(PclXl.Attr.START_LINE) })
        assertEquals(listOf(2, 2, 1), reads.map { it.int(PclXl.Attr.BLOCK_HEIGHT) })
        val images = pages(stream).single().images
        assertEquals(listOf(0, 2, 4), images.map { it.y })
        assertEquals(listOf(2, 2, 1), images.map { it.heightPixels })
    }

    @Test
    fun `white rows are not sent, and a short white gap stays inside its band`() {
        val w = 6
        val ink = ByteArray(w) { 0x20 }
        // rows: 2 white, 3 ink, 2 white (short gap), 1 ink, 6 white (long gap), 2 ink, 3 white
        val layout = "..###..#......##..."
        val rows = layout.map { if (it == '#') ink else white(w) }
        val page = PclXlPage(w, rows.size, PclXlColorSpace.GRAY, a4)
        val decoded = pages(write(pages = listOf(page to rows))).single()
        assertEquals(listOf(2 to 6, 14 to 2), decoded.images.map { it.y to it.heightPixels })
        decoded.compose(w, rows.size).forEachIndexed { y, row -> assertContentEquals(rows[y], row, "row $y") }
    }

    @Test
    fun `an all-white page has no image at all`() {
        val page = PclXlPage(8, 8, PclXlColorSpace.RGB, a4)
        val stream = write(pages = listOf(page to List(8) { white(24) }))
        assertTrue(operators(stream).none { it.code == PclXl.Op.BEGIN_IMAGE })
        assertEquals(1, pages(stream).size)
    }

    @Test
    fun `repeated rows go out as delta rows, noise as PackBits, never larger than PackBits alone`() {
        val random = Random(3)
        val flat = PclXlPage(500, 100, PclXlColorSpace.GRAY, a4) to List(100) { y -> ByteArray(500) { x -> ((x / 50) * 20 + y / 50).toByte() } }
        val noise = PclXlPage(500, 100, PclXlColorSpace.GRAY, a4) to List(100) { ByteArray(500) { random.nextInt(255).toByte() } }
        fun modes(stream: ByteArray) = operators(stream).filter { it.code == PclXl.Op.READ_IMAGE }.map { it.int(PclXl.Attr.COMPRESS_MODE) }.toSet()
        val flatDelta = write(pages = listOf(flat))
        val flatRle = write(deltaRow = false, pages = listOf(flat))
        assertEquals(setOf(PclXl.Enum.DELTA_ROW_COMPRESSION), modes(flatDelta))
        assertEquals(setOf(PclXl.Enum.RLE_COMPRESSION), modes(flatRle))
        assertTrue(flatDelta.size < flatRle.size, "delta rows ${flatDelta.size} bytes, PackBits ${flatRle.size}")
        val noiseDelta = write(pages = listOf(noise))
        assertEquals(setOf(PclXl.Enum.RLE_COMPRESSION), modes(noiseDelta))
        assertTrue(noiseDelta.size <= write(deltaRow = false, pages = listOf(noise)).size + PclXl.STREAM_HEADER_2_1.length)
    }

    @Test
    fun `a writer given no page writes nothing`() {
        val out = ByteArrayOutputStream()
        PclXlWriter(out, 300).close()
        assertEquals(0, out.size())
    }

    // --- round trips --------------------------------------------------------------------------------

    @Test
    fun `random pages read back pixel for pixel in both colour spaces and odd widths, with and without delta rows`() {
        val random = Random(42)
        for (deltaRow in listOf(true, false)) {
            for (space in PclXlColorSpace.entries) {
                for (width in listOf(1, 2, 3, 4, 5, 127, 130, 257)) {
                    val page = PclXlPage(width, 41, space, a4)
                    // Mixed content: noise, white, flat areas, repeats and sparse changes, so every path is taken.
                    var previous = ByteArray(page.bytesPerLine)
                    val rows = List(page.heightPixels) { y ->
                        val row = when (y % 7) {
                            0 -> ByteArray(page.bytesPerLine) { random.nextInt(256).toByte() }
                            1, 2 -> white(page.bytesPerLine)
                            3 -> ByteArray(page.bytesPerLine) { x -> (x / 3).toByte() }
                            4 -> previous.copyOf()
                            5 -> previous.copyOf().also { if (it.isNotEmpty()) it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
                            else -> ByteArray(page.bytesPerLine) { if (random.nextInt(4) == 0) random.nextInt(256).toByte() else 0 }
                        }
                        previous = row
                        row
                    }
                    val decoded = pages(write(dpi = 600, deltaRow = deltaRow, bandRows = 9, pages = listOf(page to rows))).single()
                    assertEquals(space, decoded.colorSpace)
                    assertEquals(600, decoded.resolutionDpi)
                    val canvas = decoded.compose(width, page.heightPixels)
                    rows.forEachIndexed { y, row -> assertContentEquals(row, canvas[y], "delta=$deltaRow $space width $width row $y") }
                }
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
    fun `delta rows round-trip random bands`() {
        val random = Random(11)
        repeat(100) {
            val length = random.nextInt(1, 700)
            val rows = random.nextInt(1, 12)
            val band = ByteArray(rows * length)
            for (r in 0 until rows) {
                if (r > 0) System.arraycopy(band, (r - 1) * length, band, r * length, length)
                repeat(random.nextInt(0, length + 1)) { band[r * length + random.nextInt(length)] = random.nextInt(256).toByte() }
            }
            val out = ByteArrayBuilder()
            assertTrue(PclXlWriter.encodeDeltaBand(band, rows, length, out))
            assertContentEquals(band, PclXlReader.undoDeltaRows(out.buffer.copyOf(out.size), rows, length))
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

    /** One page of one band: three rows of four grey bytes, with PackBits or delta rows. */
    private fun valid(deltaRow: Boolean): ByteArray =
        write(deltaRow = deltaRow, pages = listOf(PclXlPage(4, 3, PclXlColorSpace.GRAY, a4) to List(3) { bytes(1, 2, 3, 4) }))

    private fun assertRejected(stream: ByteArray, message: String) {
        val e = assertFailsWith<PclXlException> { pages(stream) }
        assertTrue(message in e.message.orEmpty(), "expected \"$message\" in \"${e.message}\"")
    }

    /** [stream] with the data of its only ReadImage replaced by [data]. */
    private fun withImageData(stream: ByteArray, data: ByteArray): ByteArray {
        val at = indexOf(stream, bytes(0xB1, 0xFA))
        val head = stream.copyOf(at + 1)
        val tail = stream.copyOfRange(at + 6 + readLe32(stream, at + 2), stream.size)
        return head + bytes(0xFA, data.size, 0, 0, 0) + data + tail
    }

    @Test
    fun `the fixtures use the compression each malformed test expects`() {
        fun mode(stream: ByteArray) = operators(stream).single { it.code == PclXl.Op.READ_IMAGE }.int(PclXl.Attr.COMPRESS_MODE)
        assertEquals(PclXl.Enum.RLE_COMPRESSION, mode(valid(deltaRow = false)))
        assertEquals(PclXl.Enum.DELTA_ROW_COMPRESSION, mode(valid(deltaRow = true)))
    }

    @Test
    fun `a stream cut anywhere is rejected, never read as complete`() {
        for (stream in listOf(valid(deltaRow = false), valid(deltaRow = true))) {
            assertEquals(1, pages(stream).size)
            for (cut in 0 until stream.size) {
                assertFailsWith<PclXlException>("cut at $cut of ${stream.size}") { pages(stream.copyOf(cut)) }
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
        val stream = valid(deltaRow = false)
        val at = indexOf(stream, bytes(0xB1, 0xFA))
        stream[at + 2] = 0xFF.toByte()
        stream[at + 3] = 0xFF.toByte()
        stream[at + 4] = 0xFF.toByte()
        stream[at + 5] = 0x7F
        assertRejected(stream, "exceeds")
    }

    @Test
    fun `RLE data that expands past its block is rejected`() {
        // 0x81 0x00 is 128 zero bytes, but the block is three rows of four bytes.
        assertRejected(withImageData(valid(deltaRow = false), bytes(0x81, 0x00)), "expands past")
    }

    @Test
    fun `image data that does not fill its block is rejected`() {
        assertRejected(withImageData(valid(deltaRow = false), bytes(0x00, 0x01)), "expected 12")
        assertRejected(withImageData(valid(deltaRow = true), bytes(0, 0, 0, 0)), "ends before row 2")
    }

    @Test
    fun `delta rows that reach past their row or their data are rejected`() {
        val ok = valid(deltaRow = true)
        // Replace 2 bytes 3 bytes in: past the end of a 4-byte row.
        assertRejected(withImageData(ok, bytes(3, 0, 0x23, 1, 2, 0, 0, 0, 0)), "past the end of the row")
        // A row that says it has 9 bytes of commands, with 3.
        assertRejected(withImageData(ok, bytes(9, 0, 0x00, 1, 2)), "runs past the end of the data")
        // An escaped offset that never ends.
        assertRejected(withImageData(ok, bytes(2, 0, 0x1F, 0xFF, 0, 0, 0, 0)), "inside an offset")
        // Replacement bytes cut off by the row's length.
        assertRejected(withImageData(ok, bytes(2, 0, 0x60, 1, 0, 0, 0, 0)), "inside its replacement bytes")
        // Bytes after the last row.
        assertRejected(withImageData(ok, bytes(0, 0, 0, 0, 0, 0, 7)), "left over")
    }

    @Test
    fun `a page with no image reads as an empty page, but a stream cut inside a page is rejected`() {
        val header = PclXl.STREAM_HEADER.toByteArray()
        assertEquals(0, pages(header + bytes(0xC0, 0x00, 0xF8, 0x28, 0x43, 0x44, 0x42)).single().images.size)
        assertRejected(header + bytes(0xC0, 0x00, 0xF8, 0x28, 0x43), "stream ends inside a page")
    }

    @Test
    fun `scaled images and images off the page are not taken for raster pages`() {
        val stream = valid(deltaRow = false)
        val at = indexOf(stream, bytes(0xD1, 0x04, 0x00, 0x03, 0x00, 0xF8, 0x67))
        stream[at + 1] = 8 // DestinationSize 8 x 3 for a 4 x 3 image
        assertRejected(stream, "scaled")
        val page = pages(valid(deltaRow = false)).single()
        assertFailsWith<PclXlException> { page.compose(3, 3) }
        assertFalse(page.images.isEmpty())
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int =
        (0..haystack.size - needle.size).first { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    private fun readLe32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
}
