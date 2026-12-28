package ir.solina.files.core.nativebridge

import ir.solina.files.core.apk.JksRecords
import ir.solina.files.core.pdf.view.PageText
import ir.solina.files.core.pdf.view.SearchHit
import ir.solina.files.core.pdf.view.PdfSearch
import ir.solina.files.core.pdf.view.SearchOptions
import ir.solina.files.core.dex.DexTree
import ir.solina.files.core.dex.DexClass
import ir.solina.files.core.dex.NativeDexIndex
import ir.solina.files.core.dex.NativeSmaliMembers
import ir.solina.files.core.dex.SmaliOutline
import ir.solina.files.core.dex.SmaliRefs
import ir.solina.files.core.res.AxmlLiteralText
import ir.solina.files.core.res.NativeTranslationPlan
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import ir.solina.files.core.docs.DocxWriter
import ir.solina.files.core.fs.*
import ir.solina.files.core.compare.*
import ir.solina.files.core.model.FileItem
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.KeyStore
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class NativeSpecialistTest {
    private fun native() {
        if (System.getProperty("solina.requireNative")=="true") assertTrue(NativeBridge.available)
        assumeTrue(NativeBridge.available)
    }

    @Test fun pdfSearchOffsetsAndSpelling() {
        native()
        val random = Random(66)
        val alphabet = (0..127).plus(0x600..0x6ff).filterNot { it in 0x675..0x678 }
            .map { it.toChar() }.joinToString("") + "  ّ‌‍—“”«»"
        repeat(100) {
            val text = "Ab-\nكِ  ي۲ " + alphabet.toList().shuffled(random).joinToString(" ") + " -\nس"
            val breaks = intArrayOf(2, text.lastIndexOf('-'))
            for (flags in 0..3) {
                val options = SearchOptions(matchCase = flags and 1 != 0, exactLetters = flags and 2 != 0)
                val expected = PdfSearch.foldJvm(text, options, breaks)
                val actual = requireNotNull(PdfSearch.foldNative(text, options, breaks))
                assertEquals(expected.text, actual.text)
                for (i in expected.text.indices) assertEquals(expected.original(i), actual.original(i))
            }
        }
        val mixed = "فارسی 😀 café".repeat(60)
        assertNull(PdfSearch.foldNative(mixed, SearchOptions(), intArrayOf()))
        assertEquals(PdfSearch.foldJvm(mixed, SearchOptions(), intArrayOf()).text, PdfSearch.fold(mixed).text)
    }

    @Test fun pdfPageSearchMatchesJvm() {
        native()
        val random = Random(67)
        val tokens = listOf("سلام", "سَلامـ", "كِ ي", "کی", "۱۲", "12", "ABC", "abc", "aa", "a", "ِِ", "؟")
        repeat(100) {
            val source = "ab-\nc! " + List(240) { tokens.random(random) }.joinToString(" ")
            val soft = intArrayOf(2)
            for (flags in 0..7) {
                val options = SearchOptions(flags and 1 != 0, flags and 4 != 0, flags and 2 != 0)
                val query = PdfSearch.fold(tokens.random(random), options)
                val needle = query.text.trim()
                val expected = PdfSearch.find(3, source, PdfSearch.foldJvm(source, options, soft), query, options, false)
                if (needle.isNotEmpty()) assertEquals(expected, PdfSearch.searchNative(3, source, soft, needle, options))
                assertEquals(expected, PdfSearch.searchPage(3, source, soft, query, options))
            }
        }
        val mixed = "😀 فارسی ".repeat(100)
        val query = PdfSearch.fold("😀")
        val opts = SearchOptions()
        assertNull(PdfSearch.searchNative(0, mixed, intArrayOf(), query.text, opts))
        assertEquals(100, PdfSearch.searchPage(0, mixed, intArrayOf(), query, opts).size)
    }

    @Test fun pdfHighlightGeometryMatchesJvm() {
        native()
        val random = Random(68)
        repeat(250) {
            val lines = List(12) { "س".repeat(random.nextInt(0, 40)) }
            val text = lines.joinToString("\n")
            val starts = mutableListOf(0)
            val boxes = FloatArray(text.length * 4)
            for ((i, c) in text.withIndex()) {
                if (c == '\n') { starts.add(i + 1); continue }
                if (random.nextInt(6) == 0) continue
                val x = random.nextInt(200).toFloat()
                val y = starts.size * 20f
                boxes[4*i] = x
                boxes[4*i+1] = y
                boxes[4*i+2] = x + random.nextInt(1, 10)
                boxes[4*i+3] = y + random.nextInt(1, 20)
            }
            val page = PageText(text, boxes, starts.toIntArray(), BooleanArray(lines.size) { true }, intArrayOf())
            val hits = List(32) {
                val start = random.nextInt(text.length)
                SearchHit(2, start, random.nextInt(start + 1, text.length + 1))
            }.sortedBy { it.start }
            val all = listOf(SearchHit(0, 0, 1)) + hits + SearchHit(3, 0, 1)
            assertEquals(hits, PdfSearch.pageHits(all, 2))
            assertTrue(PdfSearch.pageHits(all, 1).isEmpty())
            assertEquals(hits.flatMap { page.rects(it.start, it.end) }, page.nativeHighlights(hits))
        }
    }

    private fun memberDex(): ByteArray {
        val h=ByteBuffer.allocate(200).order(ByteOrder.LITTLE_ENDIAN)
        h.put("dex\n035\u0000".toByteArray())
        for ((at,value) in mapOf(36 to 112,40 to 0x12345678,56 to 4,60 to 112,64 to 1,68 to 128,
            80 to 1,84 to 132,88 to 2,92 to 140,96 to 1,100 to 156,108 to 200,
            136 to 1,144 to 2,152 to 3)) h.putInt(at,value)
        val data=ByteArrayOutputStream()
        listOf("LTest;","fieldName","methodName","unrelated").forEachIndexed { index,string ->
            h.putInt(112+index*4,200+data.size())
            data.write(string.length);data.write(string.toByteArray());data.write(0)
        }
        h.putInt(180,200+data.size())
        data.write(byteArrayOf(1,0,1,0,0,1,0,1,0))
        h.putInt(32,200+data.size());h.putInt(104,data.size())
        return h.array()+data.toByteArray()
    }

    @Test fun declaredDexMembersNotReferenceIds() {
        native()
        val dir=Files.createTempDirectory("solina-members").toFile()
        try {
            val file=dir.resolve("test.apk")
            ZipOutputStream(file.outputStream()).use { z ->
                for (name in listOf("classes2.dex","classes.dex")) {
                    z.putNextEntry(ZipEntry(name));z.write(memberDex());z.closeEntry()
                }
            }
            val names=listOf("classes.dex","classes2.dex")
            val hit=listOf(listOf("LTest;"),listOf("LTest;"))
            val none=listOf(emptyList<String>(),emptyList())
            assertEquals(hit,NativeDexIndex.scan(file,names,"METHOD",false,memberMode=2))
            assertEquals(hit,NativeDexIndex.scan(file,names,"field",true,memberMode=3))
            assertEquals(none,NativeDexIndex.scan(file,names,"unrelated",true,memberMode=2))
            assertEquals(none,NativeDexIndex.scan(file,names,"field",true,memberMode=2))
            val raw=dir.resolve("bad.dex")
            raw.writeBytes(memberDex().apply { this[size-3]=2 })
            assertNull(NativeDexIndex.scan(raw,listOf("classes.dex"),"method",true,memberMode=2))
        } finally { dir.deleteRecursively() }
    }

    @Test fun smaliRangesExactlyMatchKotlinAcrossUnicodeAndComments() {
        native()
        val names=listOf("name","سلام","mixed_42","foo\uD83D\uDE00","lone\uD800")
        val classes=listOf("Lcom/sample/A;","Lفارسی/کلاس;","[Lx;","[[I")
        val rng=Random(58)
        val lines=mutableListOf("const-string v0, \"Lx;->fake()V\" # Lx;->comment()V",
            "invoke-static {v0}, Lx;->run([Lx;I)Ly;",".method static foo([Lfoo;I)[Ljava/lang/String;")
        repeat(400) {
            val c=classes.random(rng);val n=names.random(rng)
            lines += when (rng.nextInt(4)) {
                0 -> "    invoke-virtual {v0}, $c->$n([I)Ljava/lang/String; # Lq;"
                1 -> ".field public static $n:$c = \"Lfoo;\""
                2 -> "iget-object v0, p0, Lx;->$n:$c"
                else -> ".method public $n($c)V"
            }
        }
        for(line in lines) assertEquals(line,SmaliRefs.spansJvm(line),NativeSmaliMembers.spans(line))
        val document=lines.joinToString("\r\n")
        assertEquals(SmaliOutline.parseJvm(document),NativeSmaliMembers.outline(document))
        assertEquals(SmaliOutline.parseJvm(document),SmaliOutline.parse(document))
    }

    @Test fun xmlLiteralSelectionIsExactAndRevisionBound() {
        native()
        val doc="""<?xml version="1.0"?>
<root android:text="same" hint='O&apos;Brien'>
<!-- text="not a value" -->
<a android:text="same" title="@string/ref"/>
<b text="سلام 😀" title="same" subtitle="same"/>
<![CDATA[text="hidden"]]>
</root>"""
        val jvm=AxmlLiteralText.jvmRanges(doc)
        assertNotNull(jvm)
        assertEquals(jvm,AxmlLiteralText.nativeRanges(doc))
        val rows=AxmlLiteralText.parse("res/layout/a.xml",doc)
        assertEquals(listOf("same","O'Brien","same","سلام 😀","same","same"),rows.strings.map { it.value })
        val second=rows.strings[2]
        val edited=AxmlLiteralText.replace(doc,second,"new & \"quote\"")!!
        assertTrue(edited.contains("<root android:text=\"same\""))
        assertTrue(edited.contains("<a android:text=\"new &amp; &quot;quote&quot;\""))
        assertNull(AxmlLiteralText.replace(edited,second,"stale"))
        val hint=AxmlLiteralText.replace(doc,rows.strings[1],"علی's")!!
        assertTrue(hint.contains("hint='علی&apos;s'"))
        assertEquals("&lt;",AxmlLiteralText.unescape("&amp;lt;"))
        for(bad in listOf("<!DOCTYPE x><x/>","<x><y></x>","<x text='a' text='b'/>","<x text='unterminated>")) {
            assertNull(AxmlLiteralText.nativeRanges(bad))
            assertNull(AxmlLiteralText.jvmRanges(bad))
        }
    }

    private fun jks(version: Int): ByteArray {
        val buffer=ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(0xFEEDFEED.toInt());out.writeInt(version);out.writeInt(2)
            fun blob(bytes: ByteArray) { out.writeInt(bytes.size);out.write(bytes) }
            fun cert(bytes: ByteArray) { if(version==2) out.writeUTF("X.509");blob(bytes) }
            out.writeInt(1);out.writeUTF("سلام😀");out.writeLong(42)
            blob(byteArrayOf(1,2,3));out.writeInt(2);cert(byteArrayOf(5));cert(byteArrayOf(6,7))
            out.writeInt(2);out.writeUTF("trusted");out.writeLong(-1);cert(byteArrayOf(8))
            out.write(ByteArray(20))
        }
        return buffer.toByteArray()
    }

    @Test fun jksEnvelopeAndRealJavaStoreIntegrity() {
        native()
        for(version in 1..2) {
            val bytes=jks(version)
            val index=JksRecords.native(bytes)!!
            assertEquals(JksRecords.jvm(bytes),index)
            assertEquals("سلام😀",index.records[0].alias)
            val key=index.records[0].key!!
            assertArrayEquals(byteArrayOf(1,2,3),bytes.copyOfRange(key.start,key.end))
            assertNull(JksRecords.native(bytes+0.toByte()))
            for (n in bytes.indices) assertNull(JksRecords.native(bytes.copyOf(n)))
        }
        // Real Java-produced store digest, rather than a synthetic digest.
        val password="سلام😀-pass".toCharArray()
        val javaStore=KeyStore.getInstance("JKS").apply { load(null,password) }
        val real=ByteArrayOutputStream().also { javaStore.store(it,password) }.toByteArray()
        val index=JksRecords.native(real)!!
        assertTrue(index.records.isEmpty())
        assertTrue(JksRecords.verify(real,password,index))
        assertFalse(JksRecords.verify(real,"wrong".toCharArray(),index))
        real[real.lastIndex]=(real.last().toInt() xor 1).toByte()
        assertFalse(JksRecords.verify(real,password,index))
    }

    @Test fun translationSelectionMatchesOriginalPolicy() {
        native()
        val random=Random(20)
        val qualifiers=listOf("","-fa","-en","-en-rUS","-hdpi")
        val texts=listOf("Hello","different","فارسی","Kelvin K","missIng","😀")
        val groups=List(250) { n ->
            NativeTranslationPlan.Resource("name$n",List(random.nextInt(7)) {
                NativeTranslationPlan.Value(qualifiers.random(random),texts.random(random))
            })
        }
        repeat(200) {
            val source=qualifiers.random(random);val target=qualifiers.random(random)
            val q=listOf("","hello","missing","k","name3","none").random(random)
            val missing=random.nextBoolean()
            val expected=groups.mapIndexedNotNull { i,r ->
                val s=r.values.indexOfFirst { it.qualifiers==source }.takeIf { it>=0 }
                    ?: r.values.indexOfFirst { it.qualifiers.isEmpty() }.takeIf { it>=0 } ?: return@mapIndexedNotNull null
                val t=r.values.indexOfFirst { it.qualifiers==target }.takeIf { it>=0 }
                if(missing && t!=null || !NativeTranslationPlan.matches(r.name,r.values[s].text,t?.let { r.values[it].text },q))
                    null else NativeTranslationPlan.Selection(i,s,t)
            }
            val actual=NativeTranslationPlan.select(groups,source,target,q,missing)!!.filter { s ->
                val r=groups[s.resource];NativeTranslationPlan.matches(r.name,r.values[s.source].text,s.target?.let { r.values[it].text },q)
            }
            assertEquals(expected,actual)
        }
    }

    @Test fun packageTreeMatchesNavigationAndOrdering() {
        native()
        val random = Random(60)
        val parts = listOf("سلام","😀","A","a","b","java","کام","nested")
        val classes = List(3000) { i ->
            val prefix = List(random.nextInt(7)) { parts.random(random) }
            DexClass("L"+(prefix+"Class$i").joinToString("/")+";")
        }
        val tree = DexTree(classes,true)
        val original = DexTree(classes,false)
        assertNotNull(tree.plan)
        for (path in tree.plan!!.paths + listOf("missing","a.unknown")) {
            assertEquals(original.children(path),tree.children(path))
            assertEquals(original.crumbs(path),tree.crumbs(path))
            assertEquals(original.landing(path),tree.landing(path))
            assertEquals(original.count(path),tree.count(path))
        }
        assertNull(DexTree(listOf(DexClass("La//b/X;")),true).plan)
    }

    @Test fun panelComparisonParity() {
        native()
        val random = Random(61)
        val names = listOf("سلام","a","A",".hidden","😀","\uD800","\uE000","dir","file")
        fun items() = List(random.nextInt(20)) {
            val name = names.random(random)
            FileItem(name,"/test/$name",random.nextBoolean(),0,random.nextLong(-1,5),
                name.startsWith('.'),random.nextInt(6)!=0,random.nextInt(7)==0)
        }
        repeat(1000) { i ->
            val left = items()
            val right = items()
            val hidden = random.nextBoolean()
            val changes = if (i%7==0) null else List(random.nextInt(30)) {
                val path = if (i%11==0) "." else names.random(random) + if (random.nextBoolean()) "/sub/file" else ""
                ArchiveEntryDiff(path,EntryDiff.entries.random(random),0,0)
            }
            val expected = PanelComparison.jvmRows(left,right,hidden,changes)
            assertEquals(expected,PanelComparison.nativeRows(left,right,hidden,changes))
            assertEquals(expected,PanelComparison.rows(left,right,hidden,changes))
        }
    }

    @Test fun apkInventoryComparison() {
        native()
        val random = Random(62)
        val strings = listOf("سلام","😀","\uD800","\uE000","a","b","|","")
        fun classes() = List(10) { strings.random(random) to strings.random(random) }.toMap()
        fun resources() = List(80) {
            random.nextInt(-40,40) to ApkInventory.Resource(strings.random(random),"string",
                List(random.nextInt(4)) { ApkInventory.Value(strings.random(random),"STRING",strings.random(random)) })
        }.toMap()
        repeat(200) {
            val a = classes(); val b = classes()
            assertEquals(ApkInventory.classes(a,b,false),ApkInventory.classes(a,b,true))
            val l = resources(); val r = resources()
            assertEquals(ApkInventory.resources(l,r,false),ApkInventory.resources(l,r,true))
        }
        val x = ApkInventory.Resource("label","string",listOf(ApkInventory.Value("","STRING","a|-fa=STRING:b")))
        val y = x.copy(values=listOf(ApkInventory.Value("","STRING","a"),ApkInventory.Value("-fa","STRING","b")))
        assertEquals(listOf(1),ApkInventory.resources(mapOf(1 to x),mapOf(1 to y),true))
        assertEquals(emptyList<Int>(),ApkInventory.resources(mapOf(1 to y),mapOf(1 to y.copy(values=y.values.reversed())),true))
    }

    @Test fun dragTargetsMatchAcrossPaneDirections() {
        native()
        val random = Random(63)
        repeat(1000) { iteration ->
            val rtl = iteration % 2
            val spots = mutableListOf(
                DropSpot("left","/a",DropKind.PANE,rtl,0f,0f,50f,100f),
                DropSpot("right","/b",DropKind.PANE,1-rtl,50f,0f,100f,100f))
            repeat(40) { i ->
                val x = random.nextInt(100).toFloat()
                val y = random.nextInt(100).toFloat()
                spots += DropSpot("$i","/سلام/$i",DropKind.FOLDER,i%2,x,y,x+20f,y+14f)
            }
            val x = random.nextInt(105).toFloat()
            val y = random.nextInt(105).toFloat()
            val expected = DropRules.jvmCandidate(spots,x,y)
            assertEquals(expected,spots.getOrNull(DropRules.nativeIndex(spots,x,y)!!))
            val paths = List(25) { "/سلام/$it/" }
            val dest = listOf("/سلام","/سلام/1/a","/سلام/25","/b","/سلام/1").random(random)
            assertEquals(DropRules.jvmVerdict(paths,dest),DropRules.nativeVerdict(paths,dest))
        }
        val drag = DragTargets(listOf("/a/item"))
        val spot = DropSpot("same","/b",DropKind.PANE,0,0f,0f,20f,20f)
        assertEquals(spot,drag.pick(listOf(spot),5f,5f))
        assertNull(drag.pick(listOf(spot.copy(dir="/a")),5f,5f))
        assertNull(drag.pick(emptyList(),5f,5f))
        assertEquals(DropVerdict.INTO_ITSELF,DropRules.verdict(listOf("/"),"/a"))
    }

    @Test fun docxPackageParityAndDirection() {
        native()
        fun unpack(bytes: ByteArray): Map<String,String> {
            val parts = linkedMapOf<String,String>()
            java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val xml = zip.readBytes()
                    javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                        isNamespaceAware = true
                    }.newDocumentBuilder().parse(xml.inputStream())
                    assertNull(parts.put(entry.name,xml.toString(Charsets.UTF_8)))
                }
            }
            assertEquals(7,parts.size)
            return parts
        }
        val pages = listOf(listOf("  ۱۲ سلام & <مثال> 😀", "English فارسی", "", "a\tb\r\nc"),
            emptyList(), listOf("سلام\u0000\uFFFF", "'quote'"))
        val title = "آزمون & <Word>"
        val result = unpack(requireNotNull(DocxWriter.native(pages,title)))
        assertEquals(unpack(DocxWriter.jvm(pages,title)),result)
        val xml = result.getValue("word/document.xml")
        assertEquals(2,xml.split("<w:bidi/>").size-1)
        assertEquals(2,xml.split("w:type=\"page\"").size-1)
        assertTrue(xml.contains("<w:tab/>"))
        assertTrue(xml.contains("سلام &amp; &lt;مثال&gt;"))
        assertNull(DocxWriter.native(List(20001) { emptyList() },""))
    }
}
