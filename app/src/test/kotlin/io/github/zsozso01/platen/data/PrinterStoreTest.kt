package io.github.zsozso01.platen.data

import io.github.zsozso01.platen.core.model.OutputFormat
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The format picked for a printer belongs to that printer and survives a restart; old lists load as automatic. */
class PrinterStoreTest {
    private val file = File(File(System.getProperty("java.io.tmpdir"), "platen-printers-${UUID.randomUUID()}").apply { mkdirs() }, "printers.json")

    private fun open() = PrinterStore(PlainPrinterListFile(file))

    @Test
    fun `the picked format is kept per printer and can be taken back`() {
        val store = open()
        store.add(SavedPrinter("a", "A", host = "a.local"))
        store.add(SavedPrinter("b", "B", host = "b.local"))
        store.setOutputFormat("a", OutputFormat.URF)
        assertEquals(listOf("a" to OutputFormat.URF, "b" to null), open().printers.value.map { it.id to it.output })
        store.setOutputFormat("a", null)
        assertNull(open().printers.value.first().output)
    }

    @Test
    fun `a list without the field or with an unknown name means automatic`() {
        file.writeText("""{"printers":[{"id":"a","name":"A"},{"id":"b","name":"B","outputFormat":"SOMETHING_NEW"}]}""")
        assertEquals(listOf(null, null), open().printers.value.map { it.output })
    }
}
