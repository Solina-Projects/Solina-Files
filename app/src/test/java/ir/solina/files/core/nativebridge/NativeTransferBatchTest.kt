package ir.solina.files.core.nativebridge

import ir.solina.files.core.archive.ArchiveEntry
import ir.solina.files.core.archive.ArchiveTree
import ir.solina.files.core.archive.NativeArchiveTree
import ir.solina.files.core.download.DownloadCheckpoint
import ir.solina.files.core.download.DownloadJournal
import ir.solina.files.core.download.NativeDownload
import ir.solina.files.core.download.ResumePolicy
import ir.solina.files.core.remote.NativeDavListing
import ir.solina.files.core.sync.NativeSyncSnapshot
import ir.solina.files.core.sync.SyncKind
import ir.solina.files.core.vault.NativeVaultStream
import ir.solina.files.core.vault.VaultCipher
import ir.solina.files.core.vault.VaultLockedException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.UUID
import kotlin.random.Random

class NativeTransferBatchTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun host() {
        if (System.getProperty("solina.requireNative") == "true") assertTrue("Native JNI failed to load", NativeBridge.available)
        assumeTrue(NativeBridge.available)
    }

    @Test fun downloadJournalByteCompatibility() {
        val rng = Random(87)
        val root = temp.newFolder()
        val id = UUID.randomUUID().toString()
        val journal = DownloadJournal(root, id) { file, data -> file.writeBytes(data) }
        repeat(300) { i ->
            val total = rng.nextLong(1, Long.MAX_VALUE)
            val offset = if (i % 3 == 0) total else rng.nextLong(total)
            val checkpoint = DownloadCheckpoint(offset, total, if (i % 2 == 0) "\"v$i\"" else null,
                ResumePolicy.sha(rng.nextBytes(32)), ResumePolicy.sha(rng.nextBytes(32)), offset == total)
            val old = ByteArrayOutputStream().also { bytes ->
                DataOutputStream(bytes).use {
                    it.writeInt(0x444c4a31)
                    it.writeLong(offset); it.writeLong(total); it.writeUTF(checkpoint.etag.orEmpty())
                    it.writeUTF(checkpoint.resource); it.writeUTF(checkpoint.sha256); it.writeBoolean(checkpoint.complete)
                }
            }.toByteArray()
            val native = requireNotNull(NativeDownload.encode(checkpoint, true))
            assertArrayEquals(old, native)
            assertEquals(checkpoint, NativeDownload.decode(old, true))
            journal.save(checkpoint)
            assertArrayEquals(old, java.io.File(root, "$id.state").readBytes())
            assertEquals(checkpoint, journal.read())
            assertTrue(runCatching { NativeDownload.decode(native + byteArrayOf(1), true) }.isFailure)
            assertTrue(runCatching { NativeDownload.decode(native.copyOf(native.size-1), true) }.isFailure)
        }
    }

    @Test fun resumeDecisionParity() {
        val url = "https://example.test/سلام%20file"
        val tag = "\"v1\""
        val resource = ResumePolicy.resource(url)
        val prior = DownloadCheckpoint(5, 12, tag, resource, "0".repeat(64))
        val full = prior.copy(offset = 12)
        for (point in listOf(null, prior, full))
            for (code in listOf(200,206,416,404))
                for (length in listOf(-1L,0L,7L,12L))
                    for (range in listOf(null,"bytes 5-11/12","bytes 4-11/12","bytes */12"))
                        for (etag in listOf(null,tag,"\"other\"","W/$tag"))
                            for (encoding in listOf(null,"identity","gzip")) {
                                val jvm = runCatching { ResumePolicy.acceptJvm(point,code,length,range,etag,url,encoding) }
                                val native = runCatching { requireNotNull(NativeDownload.accept(point,code,length,range,etag,url,encoding,true)) }
                                assertEquals("point=$point code=$code length=$length range=$range tag=$etag encoding=$encoding",jvm.isSuccess,native.isSuccess)
                                if (jvm.isSuccess) assertEquals(jvm.getOrThrow(),native.getOrThrow())
                            }
    }

    @Test fun archiveTreeOrderingAndUnicode() {
        val rng = Random(119)
        val names = listOf("سلام", "路径", "a", "b", "c", "\uD800", "emoji😀", ".", "..")
        val entries = List(12_000) {
            val name = List(rng.nextInt(1,6)) { names.random(rng) }.joinToString(if (it%2==0) "/" else "\\")
            ArchiveEntry(name, rng.nextBoolean(), it.toLong(), it.toLong()/2, it.toLong(), it%3==0, it%5==0)
        }
        val tree = ArchiveTree(entries)
        val baseline = tree.buildJvm(entries)
        val actual = requireNotNull(NativeArchiveTree.build(entries,true))
        assertEquals(baseline.entries.toList(),actual.entries.toList())
        val paths = listOf("سلام","a/b","emoji😀","\uD800","")
        val wanted = paths.map(ArchiveTree::normalize).filter { it.isNotEmpty() }
        val raw = entries.map { it.path }
        val expected = raw.filter { p -> ArchiveTree.normalize(p).let { c -> wanted.any { c==it||c.startsWith("$it/") } } }
        assertEquals(expected,NativeArchiveTree.matching(raw,paths,true))
    }

    @Test fun nativeDavNamespaceAndMaliciousResponses() {
        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:" xmlns:x="notDAV">
          <d:response><d:href>/سلام&amp;world</d:href><d:propstat><d:prop><d:resourcetype/>
          <x:getcontentlength>1000</x:getcontentlength><d:getcontentlength>17</d:getcontentlength>
          </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
          <d:response><d:href>/dir/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype>
          </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        val rows = requireNotNull(NativeDavListing.parse(xml.toByteArray(),true,true))
        assertEquals(listOf(NativeDavListing.Row("/سلام&world",false,17,""),NativeDavListing.Row("/dir/",true,0,"")),rows)
        for (broken in listOf(xml.replace("DAV:","bad"),xml.replace("17</d:getcontentlength>","-1</d:getcontentlength>"),
            xml.replace("200 OK","404 Not Found"),xml.replace("&amp;","&foo;"),xml.dropLast(5),
            "<!DOCTYPE x [<!ENTITY foo SYSTEM 'file:///etc/passwd'>]>" + xml)) {
            assertTrue(runCatching { NativeDavListing.parse(broken.toByteArray(),true,true) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun nativeSyncInventoryAndFingerprint() {
        val dir = temp.newFolder().canonicalFile
        val data = Random(72).nextBytes(501_123)
        val file = java.io.File(dir,"سلام😀").apply { writeBytes(data); setLastModified(1_705_000_123_456L) }
        java.io.File(dir,"empty").mkdir()
        Files.createSymbolicLink(dir.toPath().resolve("link"),Paths.get("/nonexistent"))
        val snapshot = NativeSyncSnapshot.read(dir,true,null)
        assertEquals(setOf(file.name,"empty","link"),snapshot.keys)
        assertEquals(SyncKind.UNSAFE,snapshot.getValue("link").kind)
        assertEquals(SyncKind.DIRECTORY,snapshot.getValue("empty").kind)
        val entry = snapshot.getValue(file.name)
        assertEquals(file.length(),entry.size)
        assertEquals(file.lastModified(),entry.modified)
        assertEquals(ResumePolicy.sha(MessageDigest.getInstance("SHA-256").digest(data)),entry.sha256)
        assertEquals(snapshot.mapValues { (_,e) -> e.copy(sha256=null) },NativeSyncSnapshot.read(dir,false,null))
        val job=kotlinx.coroutines.Job().apply { cancel() }
        assertTrue(runCatching { NativeSyncSnapshot.read(dir,true,job) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        java.io.File(dir,".solina-sync-${UUID.randomUUID()}.part").writeText("partial")
        assertTrue(runCatching { NativeSyncSnapshot.read(dir,true,null) }.exceptionOrNull() is IOException)
    }

    @Test fun syncStateLegacyFormatAndWrongEndpoint() {
        val root = temp.newFolder()
        val pair = ir.solina.files.core.sync.SyncPair("id", "Pair", root.path, "connection", "/remote",
            ir.solina.files.core.sync.SyncDirection.UPLOAD)
        val state = ir.solina.files.core.sync.SyncStateStore(temp.newFolder(), pair, null)
        val file = ir.solina.files.core.sync.SyncEntry(SyncKind.FILE, 23, 1000, "a".repeat(64))
        val dir = ir.solina.files.core.sync.SyncEntry(SyncKind.DIRECTORY, 0, 0)
        val rows = linkedMapOf("سلام😀/a" to file, "empty" to dir)
        state.saveHistory(rows)
        assertEquals(rows, state.history())
        val old = state.historyFile.readBytes()
        val packet = requireNotNull(NativeBridge.trySyncRecord(old,false,false))
        assertTrue(packet.isNotEmpty())
        assertArrayEquals(old, NativeBridge.trySyncRecord(packet,true,false))
        val input = java.io.DataInputStream(ByteArrayInputStream(old))
        assertEquals(0x53594e31, input.readInt())
        assertEquals(64,input.readUTF().length)
        assertEquals(2,input.readInt())
        assertEquals("سلام😀/a",input.readUTF())
        assertTrue(input.readBoolean())
        assertEquals(0,input.readInt())
        assertEquals(23L,input.readLong())
        assertEquals(1000L,input.readLong())
        assertEquals("a".repeat(64),input.readUTF())
        val action = ir.solina.files.core.sync.SyncAction.UPLOAD
        val pending = ir.solina.files.core.sync.SyncCheckpoint(ir.solina.files.core.sync.SyncDiffItem("سلام😀/a", file, null, action), action)
        state.checkpoint(pending)
        assertEquals(pending,state.pending())
        val pendingBytes = state.pendingFile.readBytes()
        val pendingWire = requireNotNull(NativeBridge.trySyncRecord(pendingBytes,false,true))
        assertArrayEquals(pendingBytes,NativeBridge.trySyncRecord(pendingWire,true,true))
        val other=ir.solina.files.core.sync.SyncStateStore(state.historyFile.parentFile!!,pair.copy(remotePath="/different"),null)
        assertTrue(other.hasPending())
        assertTrue(runCatching{other.pending()}.exceptionOrNull() is IOException)
        assertTrue(other.history().isEmpty())
        state.pendingFile.writeBytes(pendingBytes.copyOf(pendingBytes.size-1))
        assertTrue(runCatching{state.pending()}.exceptionOrNull() is IOException)
        // Invalid deletion: both sides have a file; it must never be recoverable.
        val del = ir.solina.files.core.sync.SyncAction.DELETE_LOCAL
        val bad = ir.solina.files.core.sync.SyncCheckpoint(ir.solina.files.core.sync.SyncDiffItem("a", file, file, del), del)
        assertTrue(runCatching{state.checkpoint(bad)}.isFailure)
    }

    @Test fun vaultFramingMatchesExistingCipherByteForByte() {
        assertTrue(NativeVaultStream.supported())
        val rng=Random(902)
        val key=rng.nextBytes(32);val id=rng.nextBytes(16);val prefix=rng.nextBytes(19)
        for (size in listOf(0,1,4095,4096,4097,8192,8999,400_123)) {
            val plain=rng.nextBytes(size)
            val old=ByteArrayOutputStream().also {
                assertEquals(size.toLong(),VaultCipher.encryptJvm(ByteArrayInputStream(plain),it,key,id,prefix,12))
            }.toByteArray()
            val actual=ByteArrayOutputStream().also {
                assertEquals(size.toLong(),NativeVaultStream.run(ByteArrayInputStream(plain),it,key,id,prefix,12,false,{true},{}))
            }.toByteArray()
            assertArrayEquals(old,actual)
            assertArrayEquals(plain,VaultCipher.DecryptingStream(ByteArrayInputStream(actual),{key},id).use { it.readBytes() })
            val out=ByteArrayOutputStream()
            assertEquals(size.toLong(),NativeVaultStream.run(ByteArrayInputStream(old),out,key,id,ByteArray(0),0,true,{true},{}))
            assertArrayEquals(plain,out.toByteArray())
            assertTrue(runCatching { NativeVaultStream.run(ByteArrayInputStream(old.copyOf(old.size-1)),ByteArrayOutputStream(),key,id,ByteArray(0),0,true,{true},{}) }.isFailure)
        }
        val locked=runCatching { NativeVaultStream.run(ByteArrayInputStream(byteArrayOf(1)),ByteArrayOutputStream(),key,id,prefix,12,false,{false},{}) }.exceptionOrNull()
        assertTrue(locked is VaultLockedException)
    }
}
