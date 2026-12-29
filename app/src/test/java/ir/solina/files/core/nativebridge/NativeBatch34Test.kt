package ir.solina.files.core.nativebridge

import ir.solina.files.core.bookmarks.Bookmark
import ir.solina.files.core.bookmarks.Bookmarks
import ir.solina.files.core.dex.SmaliPatch
import ir.solina.files.core.fs.MountEntry
import ir.solina.files.core.fs.Mounts
import ir.solina.files.core.hex.CopyFormat
import ir.solina.files.core.hex.HexCodec
import ir.solina.files.core.hex.PasteFormat
import ir.solina.files.core.model.ActionLayout
import ir.solina.files.core.model.BrowseAction
import ir.solina.files.core.model.FileItem
import ir.solina.files.core.rename.BatchRename
import ir.solina.files.core.rename.RenameRule
import ir.solina.files.core.rename.RenameStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parity checks for the batch-34 native engines (ops 96-101 + IL2CPP dump).
 * Inputs are sized past the native gates so the Rust path is exercised on
 * the host; expectations are computed independently in plain Kotlin.
 */
class NativeBatch34Test {

    @Test fun bookmarksBatchOperations() {
        val rows = (0 until 100).map { Bookmark("نشان $it", "/storage/پوشه$it", if (it % 3 == 0) "کاری" else "") }
        val (added, count) = Bookmarks.add(rows, listOf("/storage/پوشه1", "/storage/جدید/", "/storage/جدید"), " کاری ")
        assertEquals(1, count)
        assertEquals(101, added.size)
        assertEquals(Bookmark("جدید", "/storage/جدید", "کاری"), added.last())
        assertEquals(listOf("", "کاری"), Bookmarks.groups(added))
        assertEquals(added.count { it.group == "کاری" }, Bookmarks.inGroup(added, "کاری").size)
        val deleted = Bookmarks.deleteGroup(added, "کاری")
        assertEquals(added.size, deleted.size)
        assertTrue(deleted.none { it.group == "کاری" })
        // Kept rows keep order, moved rows follow in their original order.
        assertEquals(added.filter { it.group != "کاری" }, deleted.take(added.count { it.group != "کاری" }))
        val renamed = Bookmarks.renameGroup(added, "کاری", "شخصی")
        assertEquals(added.count { it.group == "کاری" }, renamed.count { it.group == "شخصی" })
        assertTrue(Bookmarks.contains(added, "/storage/جدید/"))
    }

    @Test fun mountsParseAndLongestPrefix() {
        val text = buildString {
            repeat(400) { append("/dev/block/dm-$it /mnt/point$it ext4 rw,seclabel 0 0\n") }
            append("/dev/fuse /storage/emulated fuse rw 0 0\n")
            append("tmpfs /storage/emulated/0/Android/data tmpfs ro 0 0\n")
            append("/dev/sd\\040a /mnt/my\\040disk ext4 ro 0 0\n")
        }
        val entries = Mounts.parse(text)
        assertEquals(403, entries.size)
        assertEquals("/mnt/my disk", entries.last().point)
        assertEquals("/dev/sd a", entries.last().device)
        val many = entries + (0 until 100).map { MountEntry("d$it", "/storage/emulated/0/f$it", "ext4", listOf("rw")) }
        assertEquals(
            "/storage/emulated/0/Android/data",
            Mounts.mountOf("/storage/emulated/0/Android/data/com.x/files", many)?.point,
        )
        assertEquals("/storage/emulated", Mounts.mountOf("/storage/emulated/0/DCIM", entries)?.point)
        assertNull(Mounts.mountOf("/nowhere/at/all", entries))
    }

    @Test fun batchRenameTemplateGeneration() {
        val items = (0 until 200).map {
            FileItem("عکس $it.jpg", "/dcim/عکس $it.jpg", false, it.toLong(), 0L, false, true)
        }
        val plan = BatchRename.plan(items, RenameRule(replace = "{P}-{z1}{S}"), emptyList())
        assertEquals(200, plan.entries.size)
        assertEquals("عکس 0-001.jpg", plan.entries[0].newName)
        assertEquals("عکس 199-200.jpg", plan.entries[199].newName)
        assertTrue(plan.entries.all { it.status == RenameStatus.OK })
        val plain = BatchRename.plan(items, RenameRule(find = "عکس", replace = "تصویر"), emptyList())
        assertEquals("تصویر 7.jpg", plain.entries[7].newName)
    }

    @Test fun actionLayoutRoundTripAndMove() {
        val layout = ActionLayout()
        val encoded = layout.encode()
        // Defaults omit some actions; decode home-inserts the missing ones,
        // so the first round trip grows the layout and then stabilises.
        val decoded = ActionLayout.decode(encoded)
        assertEquals(BrowseAction.entries.toSet(), decoded.browse.zones.flatten().toSet())
        assertEquals(decoded.encode(), ActionLayout.decode(decoded.encode()).encode())
        assertEquals(layout, ActionLayout.decode(null))
        assertEquals(layout, ActionLayout.decode("garbage without equals"))
        val moved = layout.browse.moveTo(BrowseAction.TERMINAL, 0, 0, ActionLayout.BROWSE_CAPS)
        assertEquals(BrowseAction.TERMINAL, moved.zones[0].first())
        assertEquals(
            layout.browse.zones.flatten().toSet(),
            moved.zones.flatten().toSet(),
        )
        assertEquals(0, moved.zoneOf(BrowseAction.TERMINAL))
    }

    @Test fun hexFormatsRoundTrip() {
        val data = ByteArray(8192) { (it * 37 + 11).toByte() }
        for (format in listOf(CopyFormat.DECIMAL, CopyFormat.BINARY, CopyFormat.BASE64)) {
            val text = HexCodec.copyAs(data, format)
            val paste = when (format) {
                CopyFormat.DECIMAL -> PasteFormat.DECIMAL
                CopyFormat.BINARY -> PasteFormat.BINARY
                else -> PasteFormat.BASE64
            }
            assertArrayEquals(data, HexCodec.pasteFrom(text, paste))
        }
        assertEquals(
            data.joinToString(" ") { (it.toInt() and 0xFF).toString() },
            HexCodec.copyAs(data, CopyFormat.DECIMAL),
        )
        assertEquals(
            java.util.Base64.getEncoder().encodeToString(data),
            HexCodec.copyAs(data, CopyFormat.BASE64),
        )
    }

    @Test fun smaliPatchBatchParse() {
        val lines = ArrayList<String>()
        repeat(300) { i ->
            lines += ".method public static m$i(ILjava/lang/String;J)V"
            lines += "    .locals 3"
            lines += "    return-void"
            lines += ".end method"
        }
        val methods = SmaliPatch.parseMethods(lines)
        assertEquals(300, methods.size)
        assertEquals("m0", methods[0].name)
        assertEquals("m299", methods[299].name)
        assertTrue(methods.all { it.isStatic && it.returnType == "V" })
        assertEquals(0, methods[0].headerIndex)
        assertEquals(3, methods[0].endIndex)
    }

    @Test fun il2cppDumpRejectsGarbage() {
        assertNull(NativeBridge.tryIl2CppDump(ByteArray(0), "app".toCharArray()))
        assertNull(NativeBridge.tryIl2CppDump(ByteArray(4096) { 0x41 }, "برنامه".toCharArray()))
    }
}
