package ir.solina.files.core.remote

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/** Optional loopback integration tests; supply fixture ports as JVM system properties. */
class RemoteProtocolFixtureTest {
    @Test fun ftp() = exercise(RemoteProtocol.FTP)
    @Test fun sftp() = exercise(RemoteProtocol.SFTP)
    @Test fun smb() = exercise(RemoteProtocol.SMB)
    @Test fun webdav() = exercise(RemoteProtocol.WEBDAV)

    private fun exercise(protocol: RemoteProtocol) {
        val port = System.getProperty("solina.fixture.${protocol.name.lowercase()}.port")?.toIntOrNull()
        assumeTrue("fixture is not configured", port != null)
        val root = if (protocol == RemoteProtocol.SMB) "/share" else "/"
        val connection = RemoteConnection("fixture", "fixture", protocol, "127.0.0.1",
            port = requireNotNull(port), username = "fixture", password = "fixture-pass",
            initialPath = root, hostKey = System.getProperty("solina.fixture.sftp.key", ""))
        val folder = RemotePaths.join(root, "test-${UUID.randomUUID()}")
        val name = "فایل-آزمایش.bin"
        val path = RemotePaths.join(folder, name)
        val renamed = RemotePaths.join(folder, "بعدی.bin")
        val payload = ByteArray(170_123) { (it * 31).toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it.toInt() and 255) }
        RemoteFileSystems.create(connection).use { fs ->
            fs.connect()
            fs.mkdir(folder)
            fs.upload(payload.inputStream(), path)
            assertEquals(payload.size.toLong(), fs.stat(path)?.size)
            assertTrue(fs.list(folder).any { it.name == name && it.path == path })
            val out = ByteArrayOutputStream()
            assertEquals(RemoteReceipt(payload.size.toLong(), hash), fs.downloadChecked(path, out, payload.size.toLong()))
            assertArrayEquals(payload, out.toByteArray())
            fs.rename(path, renamed)
            assertEquals(payload.size.toLong(), fs.stat(renamed)?.size)
            fs.delete(renamed, false)
            assertNull(fs.stat(renamed))
            fs.delete(folder, false)
        }
    }
}
