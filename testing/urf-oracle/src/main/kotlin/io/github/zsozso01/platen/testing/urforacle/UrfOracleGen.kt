package io.github.zsozso01.platen.testing.urforacle

import io.github.zsozso01.platen.protocol.raster.UrfColorSpace
import io.github.zsozso01.platen.protocol.raster.UrfPageHeader
import io.github.zsozso01.platen.protocol.raster.UrfWriter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Generates the files for the URF oracle check (`scripts/urf-oracle-check.sh`).
 *
 * For two deterministic synthetic pages — 8 bpp grey and 24 bpp sRGB — it writes:
 *
 *  - `<case>-platen.urf`: Apple Raster, encoded by Platen's own [UrfWriter]
 *  - `<case>-input.raster`: the same pixels as a CUPS raster file (generic sync, v2 page header in
 *    host byte order, uncompressed lines), the input the check hands to the installed CUPS's
 *    `rastertopwg`
 *
 * The check requires CUPS to turn the input into URF byte-identically to Platen's output. The one
 * intended difference of the format — the page-count block, which Platen fills with the true page
 * count while a streaming CUPS pipeline normally writes 0 (ADR 0013) — is neutralised here by
 * setting `cupsInteger[0]` (`CUPS_RASTER_PWG_TotalPageCount`) to 1 in the input: the CUPS Apple
 * writer copies that field into the block, so both sides write the same bytes.
 */
fun main(args: Array<String>) {
    val work = File(args.getOrNull(0) ?: ".").apply { mkdirs() }
    for (case in listOf(
        Case("gray", width = 255, height = 512, bitsPerPixel = 8, cupsColorSpace = 18, urfColorSpace = UrfColorSpace.STANDARD_GRAY),
        Case("rgb", width = 255, height = 512, bitsPerPixel = 24, cupsColorSpace = 19, urfColorSpace = UrfColorSpace.SRGB),
    )) {
        generate(work, case)
    }
}

private data class Case(
    val name: String,
    val width: Int,
    val height: Int,
    val bitsPerPixel: Int,
    /** CUPS colour-space enum value for the input file: 18 = CUPS_CSPACE_SW, 19 = CUPS_CSPACE_SRGB. */
    val cupsColorSpace: Int,
    val urfColorSpace: UrfColorSpace,
) {
    val channels: Int get() = bitsPerPixel / 8
    val bytesPerLine: Int get() = width * channels
}

/** Row band boundaries of the synthetic page; see [syntheticLine]. The last band (rows 500..511) is the `else` branch. */
private const val SOLID_BAND = 301 // rows 0..300: identical lines, exercises line-repeat folding + its 256 cap
private const val CHECKER_BAND = 381 // rows 301..380: checkerboard
private const val GRADIENT_BAND = 441 // rows 381..440: every pixel different
private const val RUN_BAND = 500 // rows 441..499: runs around the encoder's 128 boundary

/** Run lengths (in pixels) the run-boundary band cycles through, including the 128-run boundary. */
private val RUN_LENGTHS = listOf(1, 2, 3, 127, 128, 129, 254, 255)

/** The sync word of a generic CUPS raster file, `CUPS_RASTER_SYNC` ("RaS3"), written in host order. */
private const val CUPS_RASTER_SYNC = 0x52615333

private fun generate(work: File, case: Case) {
    val lines = List(case.height) { syntheticLine(it, case) }

    // 1. Platen's own encoder.
    UrfWriter(work.resolve("${case.name}-platen.urf").outputStream()).use { out ->
        out.startPage(
            UrfPageHeader(
                widthPixels = case.width,
                heightPixels = case.height,
                resolutionDpi = 300,
                bitsPerPixel = case.bitsPerPixel,
                colorSpace = case.urfColorSpace,
                duplex = false,
                tumble = false,
                printQuality = 0,
                mediaType = "",
                mediaPosition = 0,
                totalPageCount = 1,
            ),
        )
        lines.forEach(out::writeLine)
        out.endPage()
    }

    // 2. The same pixels as CUPS raster input.
    writeCupsRasterInput(work.resolve("${case.name}-input.raster"), case, lines)
}

/**
 * Deterministic line content exercising the encoder's edge cases: 301 identical lines (line-repeat
 * folding and its 256 cap), a checkerboard, per-pixel gradients, run lengths around the 128
 * boundary, and isolated pixels inside long runs.
 *
 * For multi-channel pixels the channels differ from each other (`v`, `v+61`, `v+122`), so the
 * encoder's unit comparison sees genuinely multi-byte units rather than replicated bytes.
 */
private fun syntheticLine(row: Int, case: Case): ByteArray {
    val line = ByteArray(case.bytesPerLine)
    for (x in 0 until case.width) {
        val v = when {
            row < SOLID_BAND -> 0
            row < CHECKER_BAND -> if ((x + row) % 2 == 0) 0 else 255
            row < GRADIENT_BAND -> (x * 7 + row * 3) and 0xFF
            row < RUN_BAND -> {
                val t = RUN_LENGTHS[(row - GRADIENT_BAND) % RUN_LENGTHS.size]
                if (x < t) 0 else 255
            }
            else -> if ((x * 31 + row * 7) % 97 == 0) 0 else 255
        }
        for (c in 0 until case.channels) line[x * case.channels + c] = ((v + c * 61) and 0xFF).toByte()
    }
    return line
}

/**
 * Writes the lines as a CUPS raster file: sync word, then the v2 page header (`cups_page_header2_t`)
 * in host byte order, then the raw uncompressed lines — the layout the CUPS raster library writes in
 * its generic write mode (CUPS `raster-stream.c`, `_cupsRasterWriteHeader` / `_cupsRasterWritePixels`).
 *
 * Only the fields the CUPS filters actually consume are set; everything else stays zero:
 * `HWResolution` (square, so the Apple writer's `rowheight` is 1), `cupsWidth`/`cupsHeight`, the
 * pixel geometry (`cupsBitsPerColor`/`BitsPerPixel`/`BytesPerLine`, chunky order, no compression),
 * the colour space, and `cupsPageSize` in points (so `rastertopwg`'s pixel-size computation lands
 * exactly on the bitmap size). `cupsInteger[0]` carries the page count — see the file documentation.
 */
private fun writeCupsRasterInput(file: File, case: Case, lines: List<ByteArray>) {
    val host = ByteOrder.nativeOrder()
    val header = ByteBuffer.allocate(HEADER_SIZE).order(host)

    header.putInt(0, CUPS_RASTER_SYNC)
    // Bytes 4..259: the four 64-byte header strings (MediaClass, MediaColor, MediaType, OutputType),
    // all empty — a zeroed buffer already provides them.

    // Bytes 260..423: the 41 fields of cups_page_header_t, in declaration order.
    val v1 = IntArray(41)
    v1[5] = 300 // HWResolution[0]
    v1[6] = 300 // HWResolution[1]
    v1[21] = 1 // NumCopies
    v1[29] = case.width // cupsWidth
    v1[30] = case.height // cupsHeight
    v1[32] = 8 // cupsBitsPerColor
    v1[33] = case.bitsPerPixel // cupsBitsPerPixel
    v1[34] = case.bytesPerLine // cupsBytesPerLine
    v1[35] = 0 // cupsColorOrder: chunky
    v1[36] = case.cupsColorSpace // cupsColorSpace
    v1[37] = 0 // cupsCompression: none
    for (i in v1.indices) header.putInt(260 + i * 4, v1[i])

    // Bytes 424..: the v2-only fields.
    header.putFloat(428, 1.0f) // cupsBorderlessScalingFactor
    header.putFloat(432, case.width * 72.0f / 300.0f) // cupsPageSize[0], points at 300 dpi
    header.putFloat(436, case.height * 72.0f / 300.0f) // cupsPageSize[1]
    // cupsNumColors (424), cupsImagingBBox (440..455), cupsInteger[1..15], cupsReal, cupsString,
    // cupsMarkerType, cupsRenderingIntent, cupsPageSizeName: zero.
    header.putInt(456, 1) // cupsInteger[0] = CUPS_RASTER_PWG_TotalPageCount

    file.outputStream().use { out ->
        out.write(header.array())
        for (line in lines) out.write(line)
    }
}

/** Sync (4) + header strings (256) + v1 fields (164) + v2 extras: 1800 bytes, pixels follow. */
private const val HEADER_SIZE = 1800