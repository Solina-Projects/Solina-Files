package ir.solina.files.core.sync

import ir.solina.files.core.remote.WebDavFileSystem
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class WebDavSyncListingTest {
    private fun response(href: String, status: Int = 200, props: String = "<d:resourcetype/><d:getcontentlength>3</d:getcontentlength>") =
        """<d:response><d:href>$href</d:href><d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 $status Result</d:status></d:propstat></d:response>"""
    private fun parse(vararg responses: String) = WebDavFileSystem.parseMultistatus(
        ("<d:multistatus xmlns:d=\"DAV:\">" + responses.joinToString("") + "</d:multistatus>").byteInputStream(), strict = true)

    @Test fun unsafeOrDuplicateHrefsAreRejected() {
        for (href in listOf("/%2fother", "/%5Cother", "/a%00b", "/a%0db", "/a//b", "/%C0%AF", "https://other.invalid/file")) {
            assertThrows(IOException::class.java) { parse(response(href)) }
        }
        assertThrows(IOException::class.java) { parse(response("/file"), response("/file")) }
        assertThrows(IOException::class.java) {
            WebDavFileSystem.parseMultistatus(
                """<!DOCTYPE d:multistatus [<!ENTITY x SYSTEM "file:///etc/passwd">]><d:multistatus xmlns:d="DAV:">&x;</d:multistatus>""".byteInputStream(), strict = true)
        }
    }

    @Test fun strictListingRequiresCompleteEntries() {
        val list = parse(response("/", props = "<d:resourcetype><d:collection/></d:resourcetype>"), response("/file"))
        assertTrue(list.first().isDirectory)
        assertEquals(3L, list[1].size)
        assertThrows(IOException::class.java) { parse(response("/inaccessible", status = 403)) }
        assertThrows(IOException::class.java) { parse(response("/missing-size", props = "<d:resourcetype/>")) }
        assertThrows(IOException::class.java) { parse(response("/folder/%2e%2e/file")) }
    }
}
