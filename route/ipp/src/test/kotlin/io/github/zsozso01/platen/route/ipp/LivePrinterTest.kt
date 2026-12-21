package io.github.zsozso01.platen.route.ipp

import io.github.zsozso01.platen.backend.raster.PclXlBackend
import io.github.zsozso01.platen.backend.raster.PwgRasterBackend
import io.github.zsozso01.platen.backend.raster.UrfBackend
import io.github.zsozso01.platen.core.engine.PrintEngine
import io.github.zsozso01.platen.core.engine.PrintRequest
import io.github.zsozso01.platen.core.model.DocumentFormat
import io.github.zsozso01.platen.core.model.JobEvent
import io.github.zsozso01.platen.core.model.PrintSettings
import io.github.zsozso01.platen.core.model.Sides
import io.github.zsozso01.platen.testing.support.SolidBlockRasterizer
import io.github.zsozso01.platen.testing.support.SyntheticDocument
import io.github.zsozso01.platen.transport.network.PrinterAddress
import io.github.zsozso01.platen.transport.network.TcpConnector
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * Prints to a real printer on the network, for example an `ippeveprinter` acting as an AirPrint printer.
 * Skipped unless `PLATEN_LIVE_IPP` names one, e.g. `PLATEN_LIVE_IPP=ipp://192.0.2.10:8631/ipp/print`.
 */
class LivePrinterTest {
    private val target = System.getenv("PLATEN_LIVE_IPP")?.takeIf { it.isNotBlank() }

    @Test
    fun `a live printer is probed and takes a two-sided job in each raster format it lists`() {
        val uri = target ?: return
        val address = requireNotNull(PrinterAddress.parse(uri)) { "Not an address: $uri" }
        val connector = { a: PrinterAddress -> TcpConnector(a.host, a.port, connectTimeoutMillis = 4_000) }
        val found = IppAddressProbe.probe(address, connector)
        val caps = found.probe.capabilities
        println("Probed ${found.printerUri}: formats=${caps.formats.map { it.mime }} sides=${caps.sides} colour=${caps.colorModes} dpi=${caps.resolutionsDpi} raster=${caps.raster}")
        val spool = createTempDirectory("platen-live").toFile()
        try {
            val engine = PrintEngine(
                backends = mapOf(DocumentFormat.PWG_RASTER to PwgRasterBackend(), DocumentFormat.URF to UrfBackend(), DocumentFormat.PCLXL to PclXlBackend()),
                spoolDir = spool,
                rasterizer = { SolidBlockRasterizer() },
                dispatcher = kotlinx.coroutines.Dispatchers.IO,
            )
            for (format in listOf(DocumentFormat.PWG_RASTER, DocumentFormat.URF, DocumentFormat.PCLXL).filter(caps::supports)) {
                val only = caps.copy(formats = listOf(format))
                val protocol = object : io.github.zsozso01.platen.core.engine.JobProtocol by IppJobProtocol(
                    IppEndpoint(connector(address), address.hostHeader, found.path, found.printerUri),
                ) {
                    override fun probe() = io.github.zsozso01.platen.core.engine.PrinterProbe(only, found.probe.state, found.probe.issues, found.probe.makeAndModel)
                }
                val sides = if (Sides.TWO_SIDED_LONG_EDGE in caps.sides) Sides.TWO_SIDED_LONG_EDGE else Sides.ONE_SIDED
                val events = runBlocking { engine.print(PrintRequest(protocol, SyntheticDocument.a4Pages(3, asPdf = false), PrintSettings(sides = sides, copies = 2), jobName = "Platen live ${format.mime}")).toList() }
                events.forEach { println("  ${format.mime}: $it") }
                assertIs<JobEvent.Completed>(events.last(), "Job in ${format.mime} did not complete")
            }
        } finally {
            spool.deleteRecursively()
        }
    }
}
