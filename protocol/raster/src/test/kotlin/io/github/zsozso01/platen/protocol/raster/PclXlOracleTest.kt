package io.github.zsozso01.platen.protocol.raster

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Opt-in check against an independent PCL XL interpreter: GhostPCL's `gpcl6` renders what [PclXlWriter]
 * writes, and every rendered pixel must match the pixel Platen wrote, within the rounding of its colour management. GhostPCL is AGPL software and is
 * only run as an external program on the developer's machine; nothing of it is linked or shipped.
 *
 * Runs only when `PLATEN_GPCL6` names the `gpcl6` executable, for example
 * `PLATEN_GPCL6=/usr/bin/gpcl6 ./gradlew :protocol:raster:test --tests '*PclXlOracleTest*'`.
 */
class PclXlOracleTest {
    private companion object {
        const val MAX_COLOUR_ROUNDING = 2
    }

    private val gpcl6: String? = System.getenv("PLATEN_GPCL6")?.takeIf { it.isNotBlank() }

    private class Image(val width: Int, val height: Int, val channels: Int, val pixels: ByteArray) {
        fun at(x: Int, y: Int, c: Int): Int = pixels[(y * width + x) * channels + c].toInt() and 0xFF
    }

    /** Reads a binary PGM (P5) or PPM (P6) with maxval 255, as `gpcl6` writes them. */
    private fun readPnm(file: File): Image {
        val b = file.readBytes()
        var i = 0
        fun token(): String {
            while (b[i].toInt().toChar().isWhitespace() || b[i] == '#'.code.toByte()) {
                if (b[i] == '#'.code.toByte()) while (b[i] != '\n'.code.toByte()) i++
                i++
            }
            val start = i
            while (!b[i].toInt().toChar().isWhitespace()) i++
            return String(b, start, i - start, Charsets.US_ASCII)
        }
        val magic = token()
        val w = token().toInt()
        val h = token().toInt()
        assertEquals("255", token())
        i++ // the single whitespace byte before the pixels
        val channels = if (magic == "P6") 3 else 1
        return Image(w, h, channels, b.copyOfRange(i, i + w * h * channels))
    }

    private fun render(gpcl6: String, pxl: ByteArray, device: String, dpi: Int, work: File): List<Image> {
        val input = File(work, "in.pxl").apply { writeBytes(pxl) }
        val process = ProcessBuilder(gpcl6, "-dNOPAUSE", "-dBATCH", "-dSAFER", "-sDEVICE=$device", "-r$dpi", "-o", File(work, "page-%d.pnm").path, input.path)
            .redirectErrorStream(true)
            .start()
        val log = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "gpcl6 did not finish")
        assertEquals(0, process.exitValue(), "gpcl6 failed:\n$log")
        assertTrue("error" !in log.lowercase(), "gpcl6 reported an error:\n$log")
        return generateSequence(1) { it + 1 }.map { File(work, "page-$it.pnm") }.takeWhile { it.exists() }.map(::readPnm).toList()
    }

    /** A deterministic page with gradients, hard edges, noise and white space. */
    private fun pixels(page: PclXlPage, seed: Int): List<ByteArray> {
        val random = kotlin.random.Random(seed)
        val bpp = page.colorSpace.bytesPerPixel
        return List(page.heightPixels) { y ->
            ByteArray(page.bytesPerLine) { i ->
                val x = i / bpp
                val c = i % bpp
                when {
                    y < 20 || x < 20 -> 0xFF // white border
                    y % 97 < 3 -> 0 // black rules
                    x in 200..260 -> random.nextInt(256) // noise
                    else -> (x * (c + 1) + y * (2 - c % 2) + seed * 40) and 0xFF
                }.toByte()
            }
        }
    }

    private fun check(space: PclXlColorSpace, media: PclXlMediaSize, widthIn: Double, heightIn: Double, dpi: Int) {
        val gpcl6 = gpcl6 ?: return
        val work = createTempDirectory("platen-gpcl6").toFile()
        try {
            val width = Math.round(widthIn * dpi).toInt()
            val height = Math.round(heightIn * dpi).toInt()
            val pages = (1..2).map { n ->
                val page = PclXlPage(width, height, space, media, if (n == 1) null else PclXlDuplex(shortEdge = false, back = false))
                page to pixels(page, n)
            }
            val out = ByteArrayOutputStream()
            PclXlWriter(out, dpi).use { w ->
                for ((page, rows) in pages) {
                    w.startPage(page)
                    rows.forEach(w::writeLine)
                    w.endPage()
                }
            }
            val rendered = render(gpcl6, out.toByteArray(), if (space == PclXlColorSpace.GRAY) "pgmraw" else "ppmraw", dpi, work)
            assertEquals(pages.size, rendered.size, "page count")
            for ((index, image) in rendered.withIndex()) {
                val (page, rows) = pages[index]
                // The rendered page is the paper's size at the same resolution, give or take a rounding pixel.
                assertTrue(abs(image.width - width) <= 1 && abs(image.height - height) <= 1, "page ${index + 1} rendered as ${image.width}x${image.height}, expected ${width}x$height")
                var worst = 0
                for (y in 0 until minOf(height, image.height)) {
                    for (x in 0 until minOf(width, image.width)) {
                        for (c in 0 until page.colorSpace.bytesPerPixel) {
                            val expected = rows[y][x * page.colorSpace.bytesPerPixel + c].toInt() and 0xFF
                            worst = maxOf(worst, abs(image.at(x, y, c) - expected))
                        }
                    }
                }
                // GhostPCL passes the pixels through its colour management, which may round a level up or down; a
                // misplaced, mis-scaled or misdecoded image differs by far more.
                assertTrue(worst <= MAX_COLOUR_ROUNDING, "largest difference on page ${index + 1} is $worst")
            }
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun `gpcl6 renders grey A4 pages pixel for pixel`() = check(PclXlColorSpace.GRAY, PclXlMediaSize.Standard(PclXlMediaSize.Named.A4), 8.2677, 11.6929, 100)

    @Test
    fun `gpcl6 renders RGB letter pages pixel for pixel`() = check(PclXlColorSpace.RGB, PclXlMediaSize.Standard(PclXlMediaSize.Named.LETTER), 8.5, 11.0, 72)

    @Test
    fun `gpcl6 renders a custom paper size pixel for pixel`() = check(PclXlColorSpace.GRAY, PclXlMediaSize.Custom(5.8268f, 8.2677f), 5.8268, 8.2677, 150)
}
