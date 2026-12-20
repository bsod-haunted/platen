package io.github.zsozso01.platen.platform.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import io.github.zsozso01.platen.transport.usb.UsbDeviceInfo
import io.github.zsozso01.platen.transport.usb.UsbEndpointInfo
import io.github.zsozso01.platen.transport.usb.UsbHostConnection
import io.github.zsozso01.platen.transport.usb.UsbInterfaceInfo
import java.util.concurrent.ConcurrentHashMap

/** Describes an attached device in Platen's terms: every interface of every configuration, alternate settings included. */
internal fun UsbDevice.toInfo(): UsbDeviceInfo {
    val interfaces = buildList {
        for (c in 0 until configurationCount) {
            val configuration = getConfiguration(c)
            for (i in 0 until configuration.interfaceCount) add(configuration.getInterface(i).toInfo(c))
        }
    }
    return UsbDeviceInfo(
        vendorId = vendorId,
        productId = productId,
        manufacturer = manufacturerName,
        product = productName,
        // Reading the serial number needs permission from Android 10 on.
        serialNumber = try {
            serialNumber
        } catch (e: SecurityException) {
            null
        },
        interfaces = interfaces,
    )
}

private fun UsbInterface.toInfo(configurationIndex: Int) = UsbInterfaceInfo(
    configurationIndex = configurationIndex,
    interfaceNumber = id,
    alternateSetting = alternateSetting,
    interfaceClass = interfaceClass,
    interfaceSubclass = interfaceSubclass,
    interfaceProtocol = interfaceProtocol,
    endpoints = (0 until endpointCount).map { index ->
        val endpoint = getEndpoint(index)
        UsbEndpointInfo(
            address = endpoint.address,
            isIn = endpoint.direction == UsbConstants.USB_DIR_IN,
            isBulk = endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK,
            maxPacketSize = endpoint.maxPacketSize,
        )
    },
)

/**
 * [UsbHostConnection] on Android's `UsbDeviceConnection`. Deliberately thin: all the rules about how a
 * printer is driven live in `HostUsbPrinterAccess`, which is tested against a simulated host. Android
 * addresses endpoints and interfaces by object, so descriptors are translated back through a lookup built
 * from the device.
 */
internal class AndroidUsbHost(device: UsbDevice, private val connection: UsbDeviceConnection) : UsbHostConnection {
    private data class Key(val configuration: Int, val number: Int, val alternate: Int)

    private val known: Map<Key, UsbInterface> = buildMap {
        for (c in 0 until device.configurationCount) {
            val configuration = device.getConfiguration(c)
            for (i in 0 until configuration.interfaceCount) {
                val iface = configuration.getInterface(i)
                put(Key(c, iface.id, iface.alternateSetting), iface)
            }
        }
    }

    /** The alternate setting currently selected per interface number, whose endpoints transfers address. */
    private val selected = ConcurrentHashMap<Int, UsbInterface>()

    private fun find(info: UsbInterfaceInfo): UsbInterface? = known[Key(info.configurationIndex, info.interfaceNumber, info.alternateSetting)]

    /** Debug wire log: the first OUT transfer on this connection has its first bytes logged. */
    @Volatile
    private var firstOutLogged = false

    override fun claimInterface(iface: UsbInterfaceInfo): Boolean {
        val target = find(iface)
        val r = target?.let { connection.claimInterface(it, true) } ?: false
        // Transfers address the claimed descriptor's endpoints until an alternate setting is selected: an
        // interface whose only alternate is 0 is never sent SET_INTERFACE (see HostUsbPrinterAccess).
        if (r) selected[iface.interfaceNumber] = target
        UsbWireDebug.log { "claim if${iface.interfaceNumber}/alt${iface.alternateSetting} force=true -> $r" }
        return r
    }

    override fun releaseInterface(iface: UsbInterfaceInfo): Boolean {
        selected.remove(iface.interfaceNumber)
        val r = find(iface)?.let { connection.releaseInterface(it) } ?: false
        UsbWireDebug.log { "release if${iface.interfaceNumber} -> $r" }
        return r
    }

    override fun selectAlternateSetting(iface: UsbInterfaceInfo): Boolean {
        val target = find(iface)
        if (target == null) {
            UsbWireDebug.log { "setInterface if${iface.interfaceNumber}/alt${iface.alternateSetting}: unknown interface" }
            return false
        }
        val ok = connection.setInterface(target)
        UsbWireDebug.log { "setInterface if${iface.interfaceNumber}/alt${iface.alternateSetting} (SET_INTERFACE) -> $ok" }
        if (!ok) return false
        selected[iface.interfaceNumber] = target
        return true
    }

    override fun bulkTransfer(endpointAddress: Int, buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
        var owner: UsbInterface? = null
        val endpoint = selected.values.firstNotNullOfOrNull { iface -> endpointOf(iface, endpointAddress)?.also { owner = iface } }
        if (endpoint == null) {
            UsbWireDebug.log { "bulk ep=0x${endpointAddress.toString(16)}: no selected interface has this endpoint -> -1" }
            return -1
        }
        if (UsbWireDebug.sink == null) return connection.bulkTransfer(endpoint, buffer, offset, length, timeoutMillis)
        val out = endpoint.direction == UsbConstants.USB_DIR_OUT
        val head = if (out && !firstOutLogged) {
            firstOutLogged = true
            " first16=" + buffer.copyOfRange(offset, offset + minOf(16, length)).joinToString(" ") { "%02x".format(it) }
        } else {
            ""
        }
        val started = System.nanoTime()
        val r = connection.bulkTransfer(endpoint, buffer, offset, length, timeoutMillis)
        val ms = (System.nanoTime() - started) / 1_000_000
        val iface = owner
        UsbWireDebug.log {
            "bulk ${if (out) "OUT" else "IN"} ep=0x${endpointAddress.toString(16)} if${iface?.id}/alt${iface?.alternateSetting} " +
                "off=$offset len=$length timeout=$timeoutMillis -> $r in ${ms}ms [${Thread.currentThread().name}]$head"
        }
        return r
    }

    private fun endpointOf(iface: UsbInterface, address: Int) =
        (0 until iface.endpointCount).map(iface::getEndpoint).firstOrNull { it.address == address }

    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        offset: Int,
        length: Int,
        timeoutMillis: Int,
    ): Int {
        val started = System.nanoTime()
        val r = connection.controlTransfer(requestType, request, value, index, buffer, offset, length, timeoutMillis)
        UsbWireDebug.log {
            "control type=0x${requestType.toString(16)} req=$request value=$value index=0x${index.toString(16)} len=$length -> $r " +
                "in ${(System.nanoTime() - started) / 1_000_000}ms [${Thread.currentThread().name}]"
        }
        return r
    }

    override fun close() {
        UsbWireDebug.log { "close connection [${Thread.currentThread().name}]" }
        connection.close()
    }
}
