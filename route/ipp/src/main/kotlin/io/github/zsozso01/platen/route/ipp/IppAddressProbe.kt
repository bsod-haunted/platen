package io.github.zsozso01.platen.route.ipp

import io.github.zsozso01.platen.core.engine.PrinterProbe
import io.github.zsozso01.platen.protocol.ipp.IppClient
import io.github.zsozso01.platen.protocol.ipp.IppHttpTransport
import io.github.zsozso01.platen.protocol.ipp.PrinterCredentials
import io.github.zsozso01.platen.protocol.ipp.IppConnector
import io.github.zsozso01.platen.protocol.ipp.IppHttpException
import io.github.zsozso01.platen.protocol.ipp.IppOperationException
import io.github.zsozso01.platen.protocol.ipp.IppParseException
import io.github.zsozso01.platen.protocol.ipp.IppStatus
import io.github.zsozso01.platen.transport.network.PrinterAddress
import java.io.IOException

/** A printer found at an address: where its IPP service lives and what it reported. */
public class ProbedPrinter(
    public val address: PrinterAddress,
    public val path: String,
    public val printerUri: String,
    public val probe: PrinterProbe,
)

/** Why an address did not lead to a printer. The UI maps [reason] to advice. */
public class AddressProbeException(public val reason: Reason, message: String, cause: Throwable? = null) : Exception(message, cause) {
    public enum class Reason {
        /** Nothing answered: wrong address, printer off or asleep, or a different network. */
        UNREACHABLE,

        /** Something answered but it is not an IPP printer (or not at any usual path). */
        NOT_A_PRINTER,

        /** The printer insists on an encrypted connection. */
        ENCRYPTION_REQUIRED,

        /** The user asked for `ipps://`, which is not supported yet. */
        SECURE_NOT_SUPPORTED,

        AUTHENTICATION_REQUIRED,

        /**
         * The server is a print server (CUPS and friends) that wants a user name and password. The user has
         * to supply credentials; see [io.github.zsozso01.platen.data.Credentials].
         */
        AUTHENTICATION_REQUIRED_CREDENTIALS,
    }
}

/** Finds the IPP service of a printer given only what a person typed. */
public object IppAddressProbe {
    /**
     * Tries the path in [address], or the usual ones if none was given, and returns the first that answers
     * `Get-Printer-Attributes`. A print server (CUPS and friends) usually keeps its queues at
     * `/printers/<queue>`; when no path was given, the server is asked for its queue list and each queue is
     * probed. Blocking.
     */
    @Throws(AddressProbeException::class)
    public fun probe(address: PrinterAddress, connectorFor: (PrinterAddress) -> IppConnector, credentials: PrinterCredentials? = null): ProbedPrinter {
        if (address.secure) {
            throw AddressProbeException(
                AddressProbeException.Reason.SECURE_NOT_SUPPORTED,
                "Encrypted (ipps) connections are not supported yet. Use the plain ipp:// address of the printer.",
            )
        }
        val connector = connectorFor(address)
        var lastNotFound: Exception? = null
        val paths = address.path?.let { listOf(it) } ?: PrinterAddress.COMMON_PATHS
        for (path in paths) {
            try {
                val probe = probePath(connector, address, path, credentials)
                return ProbedPrinter(address, path, address.printerUri(path), probe)
            } catch (e: IppHttpException) {
                when {
                    e.needsTls -> throw AddressProbeException(AddressProbeException.Reason.ENCRYPTION_REQUIRED, "The printer only accepts encrypted connections.", e)
                    e.needsAuthentication -> throw credentialsRequired(e)
                    else -> lastNotFound = e // 404 and friends: not this path
                }
            } catch (e: IppOperationException) {
                if (e.status == IppStatus.CLIENT_ERROR_NOT_AUTHENTICATED || e.status == IppStatus.CLIENT_ERROR_NOT_AUTHORIZED) {
                    throw credentialsRequired(e)
                }
                lastNotFound = e
            } catch (e: IppParseException) {
                lastNotFound = e // something answered, but not with IPP
            } catch (e: IOException) {
                // Could not connect or the connection died: no point trying other paths.
                throw AddressProbeException(
                    AddressProbeException.Reason.UNREACHABLE,
                    "Could not reach ${address.hostHeader}. Check the address, that the printer is on, and that this phone is on the same network.",
                    e,
                )
            }
        }
        // A print server that answered the usual paths but none of them is a queue: ask it for its queues.
        if (address.path == null && lastNotFound != null) {
            for (queue in printerQueuePaths(address, connectorFor, credentials)) {
                try {
                    val probe = probePath(connector, address, queue, credentials)
                    return ProbedPrinter(address, queue, address.printerUri(queue), probe)
                } catch (e: IppHttpException) {
                    when {
                        e.needsTls -> throw AddressProbeException(AddressProbeException.Reason.ENCRYPTION_REQUIRED, "The printer only accepts encrypted connections.", e)
                        e.needsAuthentication -> throw credentialsRequired(e)
                        else -> lastNotFound = e
                    }
                } catch (e: IppOperationException) {
                    if (e.status == IppStatus.CLIENT_ERROR_NOT_AUTHENTICATED || e.status == IppStatus.CLIENT_ERROR_NOT_AUTHORIZED) {
                        throw credentialsRequired(e)
                    }
                    lastNotFound = e
                } catch (e: IppParseException) {
                    lastNotFound = e
                }
            }
        }
        throw AddressProbeException(
            AddressProbeException.Reason.NOT_A_PRINTER,
            "${address.hostHeader} answered, but not as an IPP printer.",
            lastNotFound,
        )
    }

    private fun probePath(connector: IppConnector, address: PrinterAddress, path: String, credentials: PrinterCredentials?): PrinterProbe =
        IppJobProtocol(IppEndpoint(connector, address.hostHeader, path, address.printerUri(path), credentials = credentials)).probe()

    private fun credentialsRequired(e: Exception) = AddressProbeException(
        AddressProbeException.Reason.AUTHENTICATION_REQUIRED_CREDENTIALS,
        "The print server asks for a user name and password.",
        e,
    )
}

/**
 * Asks a print server (CUPS and friends) for its queue paths: `/printers/<queue>` for every printer it
 * serves. CUPS answers the CUPS-private `CUPS-Get-Printers` operation; the standard `Get-Printers` is not
 * supported by CUPS. Returns empty when the server does not offer such an operation — the caller then
 * reports the address as not-a-printer, as before.
 */
internal fun printerQueuePaths(address: PrinterAddress, connectorFor: (PrinterAddress) -> IppConnector, credentials: PrinterCredentials?): List<String> =
    try {
        val client = IppClient(
            IppHttpTransport(connectorFor(address), address.hostHeader, "/", credentials = credentials),
            address.printerUri("/"),
        )
        client.printerQueueNames().map { "/printers/$it" }
    } catch (e: IOException) {
        emptyList()
    } catch (e: IppParseException) {
        emptyList()
    }
