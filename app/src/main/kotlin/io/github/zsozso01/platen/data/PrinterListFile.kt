package io.github.zsozso01.platen.data

import java.io.File

/**
 * Where the printer list lives on disk. [PrinterStore] only speaks this interface, so how the bytes
 * are kept — in the clear or encrypted — is a separate decision from what is stored.
 */
interface PrinterListFile {
    /** The stored bytes, or null when nothing readable is stored yet. */
    fun read(): ByteArray?

    /** Store [bytes] atomically: a crash or power loss must never leave a half-written list. */
    fun write(bytes: ByteArray)

    /** Set the stored bytes aside rather than deleting them, so a corrupt store can be inspected. */
    fun setAsideUnreadable()
}

/**
 * The printer list as plain JSON in the app's private files directory. The file is only readable by
 * the app (Android sandbox) and is not included in backups (`android:allowBackup="false"`), but on
 * disk the bytes are in the clear.
 */
class PlainPrinterListFile(private val file: File) : PrinterListFile {
    override fun read(): ByteArray? = file.takeIf { it.exists() }?.readBytes()

    override fun write(bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(file)) {
            file.delete()
            check(temp.renameTo(file)) { "Could not save the printer list" }
        }
    }

    override fun setAsideUnreadable() {
        file.renameTo(File(file.parentFile, file.name + ".unreadable"))
    }
}
