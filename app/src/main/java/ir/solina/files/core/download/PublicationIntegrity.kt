package ir.solina.files.core.download

import ir.solina.files.core.remote.RemoteStreamPump
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Stream bytes through the checked native pump (or its existing JVM fallback).
 * Android still owns the public descriptor, durability, URI and journal. */
internal object PublicationIntegrity {
    fun copy(input: InputStream, output: OutputStream, expected: DownloadCheckpoint, active: () -> Unit) {
        val receipt = RemoteStreamPump.copy(input, output, expected.offset, hashing = true) { active() }
        if (receipt.sha256 != expected.sha256) throw IOException("publication integrity")
    }

    fun matches(input: InputStream?, expected: DownloadCheckpoint, active: () -> Unit): Boolean {
        if (input == null) return false
        return input.use {
            try {
                val receipt = RemoteStreamPump.copy(it, RemoteStreamPump.discard, expected.offset, hashing = true) { active() }
                receipt.sha256 == expected.sha256
            } catch (_: IOException) {
                false // incomplete/corrupt staging can be replaced; public rows are never reopened for writes.
            }
        }
    }
}
