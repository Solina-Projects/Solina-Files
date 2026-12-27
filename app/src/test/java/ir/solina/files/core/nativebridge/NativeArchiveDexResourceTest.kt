package ir.solina.files.core.nativebridge

import ir.solina.files.core.archive.NativeZipEdit
import ir.solina.files.core.dex.NativeDexIndex
import ir.solina.files.core.res.NativeArscIndex
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class NativeArchiveDexResourceTest {
    private fun temp(block: (File) -> Unit) {
        if (System.getProperty("solina.requireNative") == "true") assertTrue("Native JNI failed to load", NativeBridge.available)
        assumeTrue(NativeBridge.available)
        val root = Files.createTempDirectory("native-tooling").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun zip(file: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { z ->
            entries.forEach { (name, bytes) ->
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
    }
    @Test fun javaDescriptorZipRoundTrip() = temp { root ->
        val file = File(root, "data.zip")
        val content = "سلام".toByteArray()
        zip(file, linkedMapOf("dir/a.txt" to content, "dir/b.txt" to byteArrayOf(3), "other.txt" to byteArrayOf(4)))
        assertNotNull(NativeZipEdit.run(file, 1, listOf("dir", "new")))
        ZipFile(file).use { z ->
            assertArrayEquals(content, z.getInputStream(z.getEntry("new/a.txt")).readBytes())
            assertNull(z.getEntry("dir/a.txt"))
        }
        val replacement = File(root,"source").apply { writeText("new bytes") }
        assertNotNull(NativeZipEdit.run(file, 2, listOf("new/a.txt","extra.txt"), listOf(replacement,replacement)))
        assertEquals(2, NativeZipEdit.run(file, 0, listOf("new")))
        ZipFile(file).use { z ->
            assertEquals(setOf("other.txt","extra.txt"), z.entries().asSequence().map { it.name }.toSet())
            assertEquals("new bytes", z.getInputStream(z.getEntry("extra.txt")).reader().readText())
        }
        val before = file.readBytes()
        assertNull(NativeZipEdit.run(file, 0, listOf("other.txt"), enabled = false))
        assertArrayEquals(before,file.readBytes())
        val signed = File(root,"signed.zip")
        zip(signed, mapOf("META-INF/TEST.SF" to byteArrayOf(1), "x" to byteArrayOf(2)))
        val original = signed.readBytes()
        assertNull(NativeZipEdit.run(signed,0,listOf("x")))
        assertArrayEquals(original,signed.readBytes())
        assertFalse(root.listFiles()!!.any { it.name.endsWith(".part") })
    }
    private fun dex(): ByteArray {
        val strings = listOf("LFoo;", "Hello", "hELLo", "سلام")
        val bytes = ByteArrayOutputStream()
        val h = ByteBuffer.allocate(164).order(ByteOrder.LITTLE_ENDIAN)
        h.put("dex\n035\u0000".toByteArray())
        for ((at,n) in mapOf(36 to 112,40 to 0x12345678,56 to 4,60 to 112,64 to 1,68 to 128,96 to 1,100 to 132,108 to 164)) h.putInt(at,n)
        strings.forEachIndexed { index, s ->
            h.putInt(112+index*4,164+bytes.size())
            bytes.write(s.length)
            bytes.write(s.toByteArray())
            bytes.write(0)
        }
        h.putInt(32,164+bytes.size())
        h.putInt(104,bytes.size())
        return h.array()+bytes.toByteArray()
    }
    @Test fun dexInventoryAndStaleIdentity() = temp { root ->
        val raw = File(root,"classes.dex").apply { writeBytes(dex()) }
        val names = listOf("classes.dex")
        val identity = NativeDexIndex.identity(raw)!!
        assertEquals(listOf(listOf("LFoo;")),NativeDexIndex.scan(raw,names,expected=identity))
        assertEquals(listOf(listOf("سلام")),NativeDexIndex.scan(raw,names,"سلام"))
        assertEquals(listOf(listOf("Hello","hELLo","سلام")),NativeDexIndex.scan(raw,names,"hello",false))
        val container = File(root,"test.apk")
        zip(container, linkedMapOf("classes2.dex" to dex(),"classes.dex" to dex()))
        assertEquals(listOf(listOf("LFoo;"),listOf("LFoo;")),NativeDexIndex.scan(container,listOf("classes.dex","classes2.dex")))
        assertNull(NativeDexIndex.scan(container,listOf("missing.dex")))
        raw.appendBytes(byteArrayOf(0))
        assertNull(NativeDexIndex.scan(raw,names,expected=identity))
        assertNull(NativeDexIndex.scan(raw,names))
    }
    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    private fun header(b: ByteBuffer, kind: Int, header: Int) {
        b.putShort(0,kind.toShort()); b.putShort(2,header.toShort()); b.putInt(4,b.capacity())
    }
    private fun pool(vararg strings: String): ByteArray {
        val raw = ByteArrayOutputStream()
        val offsets = strings.map { s ->
            val start = raw.size()
            val utf = s.toByteArray()
            raw.write(s.length); raw.write(utf.size); raw.write(utf); raw.write(0)
            start
        }
        val start = 28 + strings.size*4
        val b = le((start+raw.size()+3)/4*4)
        header(b,1,28)
        b.putInt(8,strings.size); b.putInt(16,0x100); b.putInt(20,start)
        offsets.forEachIndexed { i,o -> b.putInt(28+i*4,o) }
        b.position(start); b.put(raw.toByteArray())
        return b.array()
    }
    private fun type(flags: Int, entry: Int): ByteArray {
        val b = le(44)
        header(b,0x201,24)
        b.put(8,1); b.put(9,flags.toByte())
        b.putInt(12,if(flags==2) 2 else 1); b.putInt(16,28); b.putInt(20,4)
        when(flags) {
            1 -> { b.putShort(24,entry.toShort()); b.putShort(26,0) }
            2 -> { b.putShort(24,(-1).toShort()); b.putShort(26,0) }
            else -> b.putInt(24,0)
        }
        b.putShort(28,8); b.putInt(32,0); b.putShort(36,8); b.put(39,0x10); b.putInt(40,42)
        return b.array()
    }
    private fun arsc(): ByteArray {
        val global = pool()
        val types = pool("string")
        val keys = pool("سلام")
        val children = types+keys+type(0,0)+type(1,1)+type(2,1)
        val pkg = le(288+children.size)
        header(pkg,0x200,288)
        pkg.putInt(8,0x7f)
        "test".forEachIndexed { i,c -> pkg.putChar(12+i*2,c) }
        pkg.putInt(268,288); pkg.putInt(276,288+types.size)
        pkg.position(288); pkg.put(children)
        val total = le(12+global.size+pkg.capacity())
        header(total,2,12); total.putInt(8,1)
        total.position(12); total.put(global); total.put(pkg.array())
        return total.array()
    }
    @Test fun arscDenseSparseAndOffset16() = temp { root ->
        val bytes = arsc()
        val file = File(root,"resources.arsc").apply { writeBytes(bytes) }
        val expected = "package test (0x7f)\n  0x7f010000  string/سلام\n  0x7f010001  string/سلام"
        assertEquals(expected,NativeArscIndex.dump(file,false))
        val apk = File(root,"test.apk")
        zip(apk,mapOf("resources.arsc" to bytes))
        assertEquals(expected+"\n  — 2 resources",NativeArscIndex.dump(apk,true))
        file.writeBytes(bytes.copyOf(bytes.size-1))
        assertNull(NativeArscIndex.dump(file,false))
        file.writeBytes(bytes)
        assertNull(NativeArscIndex.dump(file,false,enabled=false))
    }
}
