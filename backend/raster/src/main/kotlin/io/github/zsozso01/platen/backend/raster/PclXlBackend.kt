package io.github.zsozso01.platen.backend.raster

import io.github.zsozso01.platen.core.engine.Backend
import io.github.zsozso01.platen.core.engine.BackendJob
import io.github.zsozso01.platen.core.engine.RasterPixelFormat
import io.github.zsozso01.platen.core.engine.SideRasterizer
import io.github.zsozso01.platen.core.model.DocumentFormat
import io.github.zsozso01.platen.core.model.JobEvent
import io.github.zsozso01.platen.core.model.MediaSize
import io.github.zsozso01.platen.protocol.raster.PclXlColorSpace
import io.github.zsozso01.platen.protocol.raster.PclXlDuplex
import io.github.zsozso01.platen.protocol.raster.PclXlMediaSize
import io.github.zsozso01.platen.protocol.raster.PclXlPage
import io.github.zsozso01.platen.protocol.raster.PclXlWriter
import java.io.OutputStream

/**
 * Writes the planned faces as PCL XL (PCL 6, `application/vnd.hp-pclxl`): every face becomes one page
 * holding one image the size of the sheet, rendered by the job's
 * [io.github.zsozso01.platen.core.engine.SideRasterizer] in bands and streamed straight into the encoder.
 *
 * PCL XL is what many laser printers without PDF, PWG Raster or Apple Raster take. Platen sends it only
 * as raster pages, the same pixels the other raster backends send, so a page looks the same whichever
 * format carries it. The printer turns the back of a duplex sheet itself, as with PDF, so the faces are
 * never pre-rotated for it.
 */
public class PclXlBackend(
    private val bandRows: Int = DEFAULT_BAND_ROWS,
    /** False writes pure protocol class 2.0, without delta-row compression, for printers older than class 2.1. */
    private val deltaRow: Boolean = true,
) : Backend {
    override val format: DocumentFormat = DocumentFormat.PCLXL

    override fun write(job: BackendJob, out: OutputStream, progress: (JobEvent) -> Unit) {
        val plan = job.plan
        val raster = requireNotNull(plan.raster) { "PclXlBackend needs a raster plan" }
        val rasterizer = requireNotNull(job.rasterizer) { "PclXlBackend needs a rasterizer" }
        val colorSpace = when (raster.pixelFormat) {
            RasterPixelFormat.GRAY8 -> PclXlColorSpace.GRAY
            RasterPixelFormat.RGB24 -> PclXlColorSpace.RGB
        }
        val sheet = plan.layout.sheet
        val width = sheet.widthPixels(raster.dpi)
        val height = sheet.heightPixels(raster.dpi)
        val media = mediaSizeOf(sheet)
        val bytesPerLine = width * colorSpace.bytesPerPixel

        PclXlWriter(out, raster.dpi, deltaRow).use { writer ->
            job.faces.forEachIndexed { index, face ->
                progress(JobEvent.Preparing(page = index + 1, totalPages = job.faces.size))
                // In a printer-duplex pass the faces alternate front and back; RasterFaces pads them into pairs.
                val duplex = if (face.duplex) PclXlDuplex(shortEdge = face.tumble, back = index % 2 == 1) else null
                writer.startPage(PclXlPage(width, height, colorSpace, media, duplex))
                val line = ByteArray(bytesPerLine)
                val side = face.side
                if (side == null) {
                    line.fill(0xFF.toByte()) // blank face: white
                    repeat(height) { writer.writeLine(line) }
                } else {
                    rasterizer.rasterize(side, sheet, raster.dpi, raster.pixelFormat).use { pixels ->
                        check(pixels.widthPx == width && pixels.heightPx == height) { "Rasterizer returned ${pixels.widthPx}x${pixels.heightPx}, expected ${width}x$height" }
                        val band = ByteArray(bandRows * bytesPerLine)
                        var row = 0
                        while (row < height) {
                            val n = minOf(bandRows, height - row)
                            pixels.readRows(row, n, band)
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
        /** The rasterizer's own band, so each read renders one band (see [UrfBackend.DEFAULT_BAND_ROWS]). */
        public const val DEFAULT_BAND_ROWS: Int = SideRasterizer.BAND_ROWS

        /** The paper sizes PCL XL names, matched within half a millimetre by [MediaSize.samePaperAs]. */
        private val NAMED = listOf(
            MediaSize.LETTER to PclXlMediaSize.Named.LETTER,
            MediaSize.LEGAL to PclXlMediaSize.Named.LEGAL,
            MediaSize.A4 to PclXlMediaSize.Named.A4,
            MediaSize(18415, 26670, "na_executive_7.25x10.5in") to PclXlMediaSize.Named.EXECUTIVE,
            MediaSize(27940, 43180, "na_ledger_11x17in") to PclXlMediaSize.Named.LEDGER,
            MediaSize.A3 to PclXlMediaSize.Named.A3,
        )

        /**
         * The PCL XL paper of a sheet: the size PCL XL names when there is one, so the printer matches it to
         * its trays by name, otherwise the sheet's own dimensions in inches.
         */
        internal fun mediaSizeOf(sheet: MediaSize): PclXlMediaSize {
            // samePaperAs ignores which way round the paper is; a landscape sheet keeps its own dimensions.
            if (!sheet.isLandscape) NAMED.firstOrNull { (size, _) -> size.samePaperAs(sheet) }?.let { return PclXlMediaSize.Standard(it.second) }
            return PclXlMediaSize.Custom(
                widthInches = (sheet.widthHundredthsMm / HUNDREDTHS_MM_PER_INCH).toFloat(),
                heightInches = (sheet.heightHundredthsMm / HUNDREDTHS_MM_PER_INCH).toFloat(),
            )
        }

        private const val HUNDREDTHS_MM_PER_INCH = 2540.0
    }
}
