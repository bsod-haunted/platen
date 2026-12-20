package io.github.zsozso01.platen.route.usb

import io.github.zsozso01.platen.core.engine.ByteChannel
import io.github.zsozso01.platen.core.engine.CancelToken
import io.github.zsozso01.platen.core.engine.JobSubmission
import io.github.zsozso01.platen.core.engine.PrinterJobSettings
import io.github.zsozso01.platen.core.model.DocumentFormat
import io.github.zsozso01.platen.core.model.JobEvent
import io.github.zsozso01.platen.core.model.PrintFailure
import io.github.zsozso01.platen.route.pjl.PjlTiming
import io.github.zsozso01.platen.testing.fakeprinter.FakeIppPrinter
import io.github.zsozso01.platen.testing.fakeprinter.FakePjlPrinter
import io.github.zsozso01.platen.testing.fakeprinter.FakePrinterProfile
import io.github.zsozso01.platen.testing.usb.SimulatedUsbPrinterAccess
import io.github.zsozso01.platen.transport.usb.IppUsbConnector
import io.github.zsozso01.platen.transport.usb.UsbDeviceInfo
import io.github.zsozso01.platen.transport.usb.UsbInterfaceInfo
import io.github.zsozso01.platen.transport.usb.UsbPrinterAccess
import io.github.zsozso01.platen.transport.usb.UsbPrinterPlan
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbJobProtocolTest {
    private val ipp = FakeIppPrinter(FakePrinterProfile.laserPdf).also { it.behavior.requiredHost = "localhost" }
    private val pjl = FakePjlPrinter()
    private val spool: File = createTempDirectory("platen-usb").toFile()
    private val traces = CopyOnWriteArrayList<String>()

    @AfterTest
    fun tearDown() {
        ipp.close()
        pjl.close()
        spool.deleteRecursively()
    }

    private val deviceId = "MFG:HP;MDL:HP LaserJet MFP E42540;CMD:PJL,PCL,PCLXL,POSTSCRIPT,PDF;CLS:PRINTER;"

    private fun access(descriptors: UsbDeviceInfo = SimulatedUsbPrinterAccess.hpLaserDescriptors(), ippPrinter: FakeIppPrinter = ipp) =
        SimulatedUsbPrinterAccess(descriptors, ippPrinter, pjl, deviceId)

    private fun protocol(
        access: UsbPrinterAccess,
        mode: UsbMode = UsbMode.AUTO,
        busyRetries: Int = 3,
        sleeper: (Long) -> Unit = { Thread.sleep(20) },
    ) = UsbJobProtocol(
        access,
        mode = mode,
        pjlTiming = PjlTiming(readSliceMillis = 10, flushMillis = 5, queryFirstByteMillis = 300, statusPollMillis = 40, settleMillis = 30, maxSilentMillis = 400, writeChunkBytes = 64),
        ippPollIntervalMillis = 10,
        busyRetries = busyRetries,
        busyDelayMillis = 20,
        sleeper = sleeper,
        connectorFactory = { IppUsbConnector(it, acquireTimeoutMillis = 2_000, silenceTimeoutMillis = 2_000, sliceMillis = 20) },
        trace = { traces += it },
    )

    private fun submission(payload: ByteArray = "%PDF-1.7 hello".toByteArray()): JobSubmission {
        val settings = PrinterJobSettings(jobName = "Doc")
        val file = File.createTempFile("job", ".pdf", spool).also { it.writeBytes(payload) }
        return JobSubmission("Doc", DocumentFormat.PDF, file, settings, raster = null)
    }

    /** A document that starts like an Apple Raster file and is full of line-structure bytes: the sender must not care. */
    private val urfPayload = byteArrayOf(0x55, 0x4E, 0x49, 0x52) + ByteArray(300) { (it % 251).toByte() }

    /** The verified end-of-job marker, `ESC %-12345X` (PJL's UEL), pinned byte for byte. */
    private val uel = byteArrayOf(0x1B, 0x25, 0x2D, 0x31, 0x32, 0x33, 0x34, 0x35, 0x58)

    private fun urfSubmission(payload: ByteArray = urfPayload): JobSubmission {
        val settings = PrinterJobSettings(jobName = "Doc")
        val file = File.createTempFile("job", ".urf", spool).also { it.writeBytes(payload) }
        return JobSubmission("Doc", DocumentFormat.URF, file, settings, raster = null)
    }

    /** An access whose classic-interface writes are captured, one array per channel close. */
    private fun capturingAccess(descriptors: UsbDeviceInfo, captured: MutableList<ByteArray>): UsbPrinterAccess {
        val real = access(descriptors)
        return object : UsbPrinterAccess by real {
            override fun openLegacy(plan: UsbPrinterPlan.Legacy): ByteChannel = object : ByteChannel {
                private val out = ByteArrayOutputStream()
                private var added = false
                override fun write(data: ByteArray, offset: Int, length: Int) { out.write(data, offset, length) }
                override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int = -1
                override fun close() { if (!added) { added = true; captured += out.toByteArray() } }
            }
        }
    }

    private fun run(protocol: UsbJobProtocol, submission: JobSubmission = submission()): List<JobEvent> {
        val events = CopyOnWriteArrayList<JobEvent>()
        protocol.submit(submission, CancelToken()) { events += it }
        return events
    }

    // --- choosing a route -------------------------------------------------------------------------------

    @Test
    fun `a printer with IPP over USB is driven over IPP and its interfaces are released afterwards`() {
        val access = access()
        val protocol = protocol(access)
        val probe = protocol.probe()
        assertEquals("Fake LaserJet PDF", probe.makeAndModel, "described by IPP, not PJL")
        assertEquals("ipp-usb", protocol.routeName)
        assertEquals(0, access.legacyClaims.get())
        assertTrue(access.ippDevices.single().pipes.all { it.closed }, "the interfaces were released")

        val events = run(protocol)
        assertIs<JobEvent.Completed>(events.last())
        assertEquals("%PDF-1.7 hello", String(ipp.jobs.single().document))
        assertTrue(pjl.jobs.isEmpty())
        assertTrue(access.ippDevices.all { d -> d.pipes.all { it.closed } })
    }

    @Test
    fun `when the IPP interfaces cannot be claimed the classic interface with PJL is used`() {
        val access = access().also { it.ippClaimFails = true }
        val protocol = protocol(access)
        val probe = protocol.probe()
        assertEquals("Fake LaserJet", probe.makeAndModel)
        assertEquals("pjl", protocol.routeName)
        assertEquals(1, access.ippClaims.get())
        assertTrue(traces.any { "IPP over USB" in it && "failed" in it }, "the fallback is recorded for diagnostics: $traces")

        assertIs<JobEvent.Completed>(run(protocol).last())
        assertEquals(1, pjl.jobs.size)
        assertTrue(ipp.jobs.isEmpty())
    }

    @Test
    fun `a classic-only printer goes straight to PJL`() {
        val access = access(SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false))
        val protocol = protocol(access)
        protocol.probe()
        assertEquals("pjl", protocol.routeName)
        assertEquals(0, access.ippClaims.get())
    }

    @Test
    fun `a single IPP interface is not IPP over USB`() {
        val one = UsbInterfaceInfo(0, 1, 0, 7, 1, UsbInterfaceInfo.PROTOCOL_IPP_USB, SimulatedUsbPrinterAccess.hpLaserDescriptors().interfaces[0].endpoints)
        val d = SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false)
        val access = access(d.copy(interfaces = d.interfaces + one))
        val protocol = protocol(access)
        protocol.probe()
        assertEquals("pjl", protocol.routeName)
        assertEquals(0, access.ippClaims.get())
    }

    @Test
    fun `a user-chosen mode is respected and does not fall back`() {
        val access = access()
        val pjlOnly = protocol(access, UsbMode.PJL)
        assertEquals("Fake LaserJet", pjlOnly.probe().makeAndModel)
        assertEquals(0, access.ippClaims.get())

        val broken = access().also { it.ippClaimFails = true }
        val ippOnly = protocol(broken, UsbMode.IPP_USB)
        val e = assertFailsWith<IOException> { ippOnly.probe() }
        assertTrue("IPP over USB" in e.message.orEmpty(), e.message)
        assertEquals(0, broken.legacyClaims.get())
    }

    @Test
    fun `a device with no printer interface is explained`() {
        val none = access(SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false, legacy = false))
        val protocol = protocol(none)
        assertTrue("no printer interface" in assertFailsWith<IOException> { protocol.probe() }.message.orEmpty())
        val failed = assertIs<JobEvent.Failed>(run(protocol).single())
        assertIs<PrintFailure.UsbProblem>(failed.failure)
    }

    // --- a printer that is still starting up --------------------------------------------------------------------

    @Test
    fun `a printer that answers 503 while it starts is waited for`() {
        ipp.behavior.httpStatus = 503
        thread { Thread.sleep(150); ipp.behavior.httpStatus = null }
        val protocol = protocol(access(), busyRetries = 20)
        assertEquals("Fake LaserJet PDF", protocol.probe().makeAndModel)
        assertEquals("ipp-usb", protocol.routeName)
        assertTrue(traces.any { "busy (503)" in it })
    }

    @Test
    fun `a printer that stays busy falls back to PJL after the retries`() {
        ipp.behavior.httpStatus = 503
        val protocol = protocol(access(), busyRetries = 2)
        assertEquals("Fake LaserJet", protocol.probe().makeAndModel)
        assertEquals("pjl", protocol.routeName)
    }

    // --- jobs ---------------------------------------------------------------------------------------------------

    @Test
    fun `a job needs no earlier probe`() {
        val events = run(protocol(access()))
        assertIs<JobEvent.Completed>(events.last())
        assertEquals(1, ipp.jobs.size)
    }

    @Test
    fun `a transfer that fails on the classic interface is a USB problem with the cause kept`() {
        val real = access(SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false))
        val unplugged = object : UsbPrinterAccess by real {
            override fun openLegacy(plan: UsbPrinterPlan.Legacy): ByteChannel = object : ByteChannel {
                override fun write(data: ByteArray, offset: Int, length: Int) = throw IOException("device gone")
                override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int) = 0
                override fun close() {}
            }
        }
        val failed = assertIs<JobEvent.Failed>(run(protocol(unplugged)).last())
        val problem = assertIs<PrintFailure.UsbProblem>(failed.failure)
        assertTrue("device gone" in problem.reason, problem.reason)
        assertEquals("device gone", problem.cause?.cause?.message, "the original exception is kept at the bottom of the chain")
    }

    @Test
    fun `an IPP job whose connection fails is a USB problem too`() {
        val access = access()
        val protocol = protocol(access)
        protocol.probe()
        ipp.behavior.dropAfterBodyBytes = 5 // the "cable" drops mid-request
        val failed = assertIs<JobEvent.Failed>(run(protocol).last())
        assertIs<PrintFailure.UsbProblem>(failed.failure)
    }

    @Test
    fun `failing to claim the interface for a job is reported as a USB problem`() {
        val broken = access().also { it.ippClaimFails = true }
        val protocol = protocol(broken, UsbMode.IPP_USB)
        val failed = assertIs<JobEvent.Failed>(run(protocol).single())
        assertIs<PrintFailure.UsbProblem>(failed.failure)
    }

    @Test
    fun `raw mode sends the document without any PJL`() {
        val protocol = protocol(access(SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false)), UsbMode.RAW)
        assertEquals("raw", run(protocol).let { protocol.routeName })
        assertTrue(pjl.allPjlLines.isEmpty(), "no PJL was sent: ${pjl.allPjlLines}")
    }

    // --- Apple Raster over the classic interface ------------------------------------------------------------

    @Test
    fun `a URF job on the classic interface is the document followed by the UEL end marker`() {
        val captured = mutableListOf<ByteArray>()
        val protocol = protocol(capturingAccess(SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false), captured))
        protocol.probe() // the probe uses the classic interface too; its queries are captured as well
        assertEquals("pjl", protocol.routeName)

        val events = run(protocol, urfSubmission())
        assertIs<JobEvent.Completed>(events.last(), "events: $events")
        assertTrue(events.any { it is JobEvent.Sending && it.totalBytes == urfPayload.size.toLong() }, "progress was reported: $events")
        assertContentEquals(urfPayload + uel, captured.last(), "the document, then the end marker, nothing else")
        assertTrue(pjl.allPjlLines.isEmpty(), "no PJL was sent: ${pjl.allPjlLines}")
        assertTrue(pjl.jobs.isEmpty())
    }

    @Test
    fun `an unprobed URF job on the classic interface sends no PJL before the raster`() {
        val captured = mutableListOf<ByteArray>()
        val protocol = protocol(capturingAccess(SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false), captured))

        val events = run(protocol, urfSubmission())
        assertEquals(JobEvent.Completed.SENT, events.last(), "events: $events")
        assertEquals("pjl", protocol.routeName)
        assertEquals(1, captured.size, "one claim of the classic interface, for the job itself: ${captured.size}")
        val bytes = captured.single()
        assertContentEquals(byteArrayOf(0x55, 0x4E, 0x49, 0x52), bytes.copyOfRange(0, 4), "the first bytes on the wire are the UNIR sync word")
        assertContentEquals(urfPayload + uel, bytes, "no UEL or @PJL before the document")
        assertTrue(pjl.allPjlLines.isEmpty(), "no PJL was sent: ${pjl.allPjlLines}")
    }

    @Test
    fun `an unprobed URF job still prefers IPP over USB when the printer offers it`() {
        val urfIpp = FakeIppPrinter(FakePrinterProfile.urfOnly).also { it.behavior.requiredHost = "localhost" }
        try {
            val access = access(SimulatedUsbPrinterAccess.hpLaserDescriptors(), ippPrinter = urfIpp)
            val protocol = protocol(access)
            assertIs<JobEvent.Completed>(run(protocol, urfSubmission()).last())
            assertEquals("ipp-usb", protocol.routeName)
            assertEquals(0, access.legacyClaims.get(), "the classic interface was not touched")
            assertContentEquals(urfPayload, urfIpp.jobs.single().document)
        } finally {
            urfIpp.close()
        }
    }

    @Test
    fun `an unprobed URF job falls back to the classic interface without PJL when IPP over USB fails`() {
        val captured = mutableListOf<ByteArray>()
        val real = access().also { it.ippClaimFails = true }
        val capturing = object : UsbPrinterAccess by real {
            override fun openLegacy(plan: UsbPrinterPlan.Legacy): ByteChannel = object : ByteChannel {
                private val out = ByteArrayOutputStream()
                override fun write(data: ByteArray, offset: Int, length: Int) { out.write(data, offset, length) }
                override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int = -1
                override fun close() { captured += out.toByteArray() }
            }
        }
        val protocol = protocol(capturing)
        assertEquals(JobEvent.Completed.SENT, run(protocol, urfSubmission()).last())
        assertEquals("pjl", protocol.routeName)
        assertContentEquals(urfPayload + uel, captured.single())
    }

    @Test
    fun `a cancelled URF job closes the job with a UEL on a fresh connection`() {
        val captured = mutableListOf<ByteArray>()
        val cancel = CancelToken()
        val real = access(SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false))
        val access2 = object : UsbPrinterAccess by real {
            override fun openLegacy(plan: UsbPrinterPlan.Legacy): ByteChannel = object : ByteChannel {
                private val out = ByteArrayOutputStream()
                private var added = false
                override fun write(data: ByteArray, offset: Int, length: Int) {
                    // Cancel as soon as the first chunk of the URF document goes out ("UNIR").
                    if (length >= 4 && data[offset] == 0x55.toByte() && data[offset + 1] == 0x4E.toByte()) cancel.cancel()
                    out.write(data, offset, length)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int = -1
                override fun close() { if (!added) { added = true; captured += out.toByteArray() } }
            }
        }
        val events = CopyOnWriteArrayList<JobEvent>()
        protocol(access2).submit(urfSubmission(), cancel) { events += it }
        assertEquals(JobEvent.Canceled, events.last(), "events: $events")
        assertTrue(captured.size >= 2, "the job channel and a fresh one to close the job: ${captured.size}")
        assertContentEquals(uel, captured.last(), "the fresh connection carried only the end marker")
        val partial = captured[captured.size - 2]
        assertTrue(partial.size < urfPayload.size, "the job channel only got part of the document: ${partial.size}")
        assertContentEquals(urfPayload.copyOfRange(0, partial.size), partial, "and that part is the document's beginning")
    }

    @Test
    fun `a URF job whose transfer fails is a USB problem with the cause kept`() {
        val real = access(SimulatedUsbPrinterAccess.hpLaserDescriptors(ippUsb = false))
        val failing = object : UsbPrinterAccess by real {
            override fun openLegacy(plan: UsbPrinterPlan.Legacy): ByteChannel = object : ByteChannel {
                override fun write(data: ByteArray, offset: Int, length: Int): Unit = throw IOException("device gone")
                override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int = 0
                override fun close() {}
            }
        }
        val failed = assertIs<JobEvent.Failed>(run(protocol(failing), urfSubmission()).last())
        val problem = assertIs<PrintFailure.UsbProblem>(failed.failure)
        assertTrue("device gone" in problem.reason, problem.reason)
    }

    @Test
    fun `a URF job on a printer that offers IPP over USB goes over IPP, not the classic interface`() {
        val urfIpp = FakeIppPrinter(FakePrinterProfile.urfOnly).also { it.behavior.requiredHost = "localhost" }
        try {
            val protocol = protocol(access(SimulatedUsbPrinterAccess.hpLaserDescriptors(), ippPrinter = urfIpp))
            protocol.probe()
            assertEquals("ipp-usb", protocol.routeName)
            assertIs<JobEvent.Completed>(run(protocol, urfSubmission()).last())
            assertEquals("image/urf", urfIpp.jobs.single().documentFormat)
            assertContentEquals(urfPayload, urfIpp.jobs.single().document)
            assertEquals(0, pjl.jobs.size, "the classic interface was not touched")
        } finally {
            urfIpp.close()
        }
    }

    @Test
    fun `route name is unknown before the first probe`() {
        assertNull(protocol(access()).routeName)
    }
}
