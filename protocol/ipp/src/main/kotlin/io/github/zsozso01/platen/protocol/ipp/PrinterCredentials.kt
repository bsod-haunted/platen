package io.github.zsozso01.platen.protocol.ipp

/**
 * Credentials for a print server that asks for them (CUPS with `AuthType Default`, and friends). The
 * server decides whether they are needed; Platen only sends them when the server demands them.
 */
public data class PrinterCredentials(val userName: String, val password: String)
