package ir.solina.files.core.nativebridge

import ir.solina.files.core.apk.*
import ir.solina.files.core.vault.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class NativeVaultBundleTest {
    private fun native() {
        val supported = NativeBridge.supportsVaultIndex() && NativeBridge.supportsVaultCommit()
        if (System.getProperty("solina.requireNative") == "true") assertTrue(supported)
        assumeTrue(supported)
    }

    private val id = "0123456789abcdef".repeat(2)
    private val aad = "STRAVIDX\u0001".toByteArray()
    private fun temp(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("solina-vault-bundle").toFile()
        try { block(directory) } finally { directory.deleteRecursively() }
    }

    @Test fun v1IndexCompatibility() {
        native()
        val json = """{"version":1,"entries":[{"path":"/پوشه","dir":true,"future":17},{"path":"/پوشه/نام\".txt","blob":"$id","size":12,"modified":-1,"added":42,"origin":"a\\b"}]}"""
        val expected = listOf(VaultEntry("/پوشه",true),
            VaultEntry("/پوشه/نام\".txt",blob=id,size=12,modified=-1,added=42,origin="a\\b"))
        assertEquals(expected,NativeVaultIndex.decode(json.toByteArray()))
        val encoded = NativeVaultIndex.encode(expected)!!
        assertEquals(expected,NativeVaultIndex.decode(encoded))
        assertNull(NativeVaultIndex.encode(expected,false))
        val bad = listOf(
            """{"version":2,"entries":[]}""",
            """{"entries":[{"path":"/missing/file","blob":"$id"}]}""",
            """{"entries":[{"path":"/a","blob":"$id"},{"path":"/b","blob":"$id"}]}""",
            """{"entries":[{"path":"/../a","dir":true}]}""",
            """{"entries":[{"path":"/x","size":-1,"blob":"$id"}]}"""
        )
        for (invalid in bad) assertThrows(VaultDamagedException::class.java) {
            NativeVaultIndex.decode(invalid.toByteArray())
        }
        assertThrows(VaultDamagedException::class.java) {
            NativeVaultIndex.validate(listOf(VaultEntry("/missing/file",blob=id)))
        }
    }

    @Test fun publicationRotatesOnlyAuthenticatedGeneration() = temp { dir ->
        native()
        val key = ByteArray(32) { it.toByte() }
        fun generation(n: Int) = aad + VaultCipher.seal(key,byteArrayOf(n.toByte()),aad,SecureRandom())
        val a = generation(1); val b = generation(2); val c = generation(3)
        val primary = File(dir,"index.bin"); val backup = File(dir,"index.bin.bak")
        VaultIndexPublication.commit(dir,a)
        VaultIndexPublication.commit(dir,b,previous=VaultIndexPublication.digest(a))
        assertArrayEquals(b,primary.readBytes())
        assertArrayEquals(a,backup.readBytes())
        assertThrows(java.io.IOException::class.java) {
            VaultIndexPublication.commit(dir,c,previous=VaultIndexPublication.digest(a))
        }
        assertArrayEquals(b,primary.readBytes())
        assertArrayEquals(a,backup.readBytes())
        primary.writeBytes(byteArrayOf(1))
        VaultIndexPublication.commit(dir,c)
        assertArrayEquals(c,primary.readBytes())
        assertArrayEquals(a,backup.readBytes())
        assertArrayEquals(byteArrayOf(3),VaultCipher.open(key,c.copyOfRange(aad.size,c.size),aad))
    }

    @Test fun vaultStoreRetainsBackupBlobsAndRecovers() = temp { dir ->
        native()
        val key = ByteArray(32) { (it+17).toByte() }
        val empty = NativeVaultIndex.encode(emptyList())!!
        VaultIndexPublication.commit(dir,aad + VaultCipher.seal(key,empty,aad,SecureRandom()))
        val store = VaultStore(dir,chunkLog2=12)
        val primary = File(dir,"index.bin")
        val backup = File(dir,"index.bin.bak")
        val blobs = File(dir,"blobs")
        fun read(): String {
            val out = ByteArrayOutputStream()
            store.read("/name",out)
            return out.toString("UTF-8")
        }
        store.unlock(key)
        try {
            store.write("/name","old".byteInputStream())
            val oldBlob = blobs.listFiles()!!.single()
            store.write("/name","new".byteInputStream())
            assertEquals("new",read())
            assertTrue(oldBlob.isFile)
            store.lock(); store.unlock(key)
            assertTrue(oldBlob.isFile)
            val backupBefore = backup.readBytes()
            store.lock(); primary.writeBytes(byteArrayOf(5)); store.unlock(key)
            assertEquals("old",read())
            store.write("/name","restored".byteInputStream())
            assertArrayEquals(backupBefore,backup.readBytes())
            assertEquals("restored",read())
            store.lock(); primary.writeBytes(byteArrayOf(6)); store.unlock(key)
            assertEquals("old",read())
            store.write("/name","again".byteInputStream())
            store.delete("/name",false)
            store.lock(); store.unlock(key)
            assertTrue(store.list("/").isEmpty())
            // Backup still contains the last file; older generations are gone.
            assertEquals(1,blobs.listFiles()!!.size)
        } finally { store.lock() }
    }

    @Test fun createRefusesOrphanIndex() = temp { dir ->
        val old = byteArrayOf(1,2,3)
        val index = File(dir,"index.bin.bak").apply { writeBytes(old) }
        assertThrows(java.io.IOException::class.java) {
            VaultStore(dir).create("pass".toCharArray())
        }
        assertArrayEquals(old,index.readBytes())
        assertFalse(File(dir,"vault.json").exists())
    }

    @Test fun blobPublicationRejectsCollisionAndWrongIdentity() = temp { dir ->
        native()
        val bytes = VaultCipher.header(Hex.decode(id),ByteArray(19),12)+ByteArray(16)
        val part = File(dir,"$id.part"); val target = File(dir,id)
        part.writeBytes(bytes)
        assertEquals(0,NativeBridge.runVaultBlobPublish(dir.path,id))
        assertArrayEquals(bytes,target.readBytes())
        assertFalse(part.exists())
        part.writeBytes(bytes)
        assertNotEquals(0,NativeBridge.runVaultBlobPublish(dir.path,id))
        assertArrayEquals(bytes,target.readBytes())
        val other = "a".repeat(32)
        File(dir,"$other.part").writeBytes(bytes)
        assertNotEquals(0,NativeBridge.runVaultBlobPublish(dir.path,other))
        assertFalse(File(dir,other).exists())
    }

    private fun zip(items: List<Pair<String,ByteArray>>, stored: Set<String> = emptySet()): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name,data) in items) {
                val e = ZipEntry(name)
                if (name in stored) {
                    e.method = ZipEntry.STORED; e.size = data.size.toLong(); e.compressedSize = e.size
                    e.crc = CRC32().apply { update(data) }.value
                }
                z.putNextEntry(e); z.write(data); z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun splitInventoryAndStoredNestedManifestMatchJvm() = temp { dir ->
        native()
        val manifest = ByteArray(1024) { (it*7).toByte() }
        val apk = zip(listOf("AndroidManifest.xml" to manifest,"classes.dex" to ByteArray(5000)))
        val file = File(dir,"bundle.xapk")
        val entries = listOf("base.apk" to apk,"split_config.arm64_v8a.apk" to apk,
            "split_config.x86.apk" to apk,"split_config.xhdpi.apk" to apk,
            "split_config.xxhdpi.apk" to apk,"split_config.fa.apk" to apk,
            "split_config.en.apk" to apk,"split_feature.apk" to apk,
            "Android/obb/com.sample/main.1.com.sample.obb" to ByteArray(2),
            "manifest.json" to """{"package_name":"com.sample"}""".toByteArray())
        file.writeBytes(zip(entries,setOf("base.apk")))
        val jvm = SplitBundles.readJvm(file)
        assertEquals(jvm,NativeSplitBundle.read(file))
        assertEquals(jvm,SplitBundles.read(file))
        assertArrayEquals(manifest,NativeSplitBundle.baseManifest(file,"base.apk"))
        val rng = Random(23)
        repeat(200) {
            val device = DeviceConfig(listOf("arm64-v8a","x86","mips").shuffled(rng).take(rng.nextInt(4)),
                rng.nextInt(100,800),listOf("FA-ir","en_US","de").shuffled(rng).take(rng.nextInt(4)))
            assertEquals(SplitBundles.selectJvm(jvm,device),NativeSplitBundle.select(jvm,device))
        }
        file.writeBytes(zip(entries))
        assertNull(NativeSplitBundle.baseManifest(file,"base.apk"))
        assertEquals(jvm,NativeSplitBundle.read(file))
        file.writeBytes(zip(listOf("../escape.apk" to apk)))
        assertNull(NativeSplitBundle.read(file))
        assertThrows(java.io.IOException::class.java) { SplitBundles.readJvm(file) }
    }
}
