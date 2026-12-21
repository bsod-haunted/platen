package io.github.zsozso01.platen.backend.raster

import io.github.zsozso01.platen.core.engine.Backend
import io.github.zsozso01.platen.core.engine.BackendJob
import io.github.zsozso01.platen.core.engine.SideRasterizer
import io.github.zsozso01.platen.protocol.raster.PwgColorType
import io.github.zsozso01.platen.protocol.raster.UrfColorSpace
import io.github.zsozso01.platen.protocol.raster.UrfPageHeader
import io.github.zsozso01.platen.protocol.raster.UrfWriter
import io.github.zsozso01.platen.core.model.DocumentFormat
import io.github.zsozso01.platen.core.model.JobEvent
import io.github.zsozso01.platen.core.model.Quality
import java.io.OutputStream

/**
 * Writes the planned faces as an Apple Raster (`image/urf`) document: every face is rendered by the job's
 * [io.github.zsozso01.platen.core.engine.SideRasterizer] in bands and streamed straight into the encoder,
 * so memory use is a few bands, never a whole page.
 *
 * Apple Raster is what AirPrint printers take natively. Its page header is much leaner than PWG Raster's:
 * no page size or page name, no per-page copies, and the duplex information is a single byte.
 */
public class UrfBackend(private val bandRows: Int = DEFAULT_BAND_ROWS) : Backend {
    override val format: DocumentFormat = DocumentFormat.URF

    override fun write(job: BackendJob, out: OutputStream, progress: (JobEvent) -> Unit) {
        val plan = job.plan
        val raster = requireNotNull(plan.raster) { "UrfBackend needs a raster plan" }
        val rasterizer = requireNotNull(job.rasterizer) { "UrfBackend needs a rasterizer" }
        val type = requireNotNull(PwgColorType.fromKeyword(raster.pwgType)) { "Unsupported raster type ${raster.pwgType}" }
        val sheet = plan.layout.sheet
        val width = sheet.widthPixels(raster.dpi)
        val height = sheet.heightPixels(raster.dpi)
        val bytesPerLine = type.bytesPerLine(width)
        require(raster.pixelFormat.bytesPerPixel * width == bytesPerLine) { "Pixel format ${raster.pixelFormat} does not match ${raster.pwgType}" }
        val quality = when (plan.printer.quality) {
            Quality.DRAFT -> 3
            Quality.NORMAL -> 4
            Quality.HIGH -> 5
            null -> 0
        }
        // The CUPS URF writer maps these colour spaces to index bytes and writes 0 for anything else; its
        // reader reads 0 back as luminance-with-gamma. The planner only offers srgb_8 and sgray_8.
        val colorSpace = when (type) {
            PwgColorType.SRGB_8 -> UrfColorSpace.SRGB
            PwgColorType.SGRAY_8 -> UrfColorSpace.STANDARD_GRAY
            PwgColorType.RGB_8 -> UrfColorSpace.RGB
            PwgColorType.ADOBE_RGB_8 -> UrfColorSpace.ADOBE_RGB
            PwgColorType.CMYK_8 -> UrfColorSpace.CMYK
            else -> UrfColorSpace.STANDARD_GRAY
        }

        UrfWriter(out).use { writer ->
            job.faces.forEachIndexed { index, face ->
                progress(JobEvent.Preparing(page = index + 1, totalPages = job.faces.size))
                writer.startPage(
                    UrfPageHeader(
                        widthPixels = width,
                        heightPixels = height,
                        resolutionDpi = raster.dpi,
                        bitsPerPixel = type.bitsPerPixel,
                        colorSpace = colorSpace,
                        duplex = face.duplex,
                        tumble = face.tumble,
                        printQuality = quality,
                        // The job's `copies` attribute carries the count; the file-level page count below is
                        // the number of pages in the document, like PWG Raster's total page count.
                        mediaType = "",
                        mediaPosition = 0,
                        totalPageCount = job.faces.size,
                    ),
                )
                val line = ByteArray(bytesPerLine)
                if (face.side == null) {
                    line.fill(0xFF.toByte()) // blank face: white
                    repeat(height) { writer.writeLine(line) }
                } else {
                    rasterizer.rasterize(face.side!!, sheet, raster.dpi, raster.pixelFormat).use { side ->
                        check(side.widthPx == width && side.heightPx == height) { "Rasterizer returned ${side.widthPx}x${side.heightPx}, expected ${width}x$height" }
                        val band = ByteArray(bandRows * bytesPerLine)
                        var row = 0
                        while (row < height) {
                            val n = minOf(bandRows, height - row)
                            side.readRows(row, n, band)
                            for (r in 0 until n) {
                                System.arraycopy(band, r * bytesPerLine, line, 0, bytesPerLine)
                                writer.writeLine(line)
                            }
                            row += n
                        }
                    }
                }
                writer.endPage()
            }
        }
    }

    public companion object {
        /**
         * The rasterizer's own band, so each read renders one band and no page is drawn twice as often as
         * needed. 256 rows of an A4 page at 600 dpi in RGB is about 3.8 MB.
         */
        public const val DEFAULT_BAND_ROWS: Int = SideRasterizer.BAND_ROWS
    }
}
