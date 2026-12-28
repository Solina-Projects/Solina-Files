package ir.solina.files.core.res

import ir.solina.files.BuildConfig
import ir.solina.files.core.nativebridge.NativeTooling
import ir.solina.files.core.nativebridge.NativeBridge
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.security.MessageDigest

data class AxmlString(
    val entry: String,
    val line: Int,
    val attribute: String,
    val value: String,
    /** Exact value start in the displayed XML, not an occurrence search. */
    val valueOffset: Int = -1,
    val revision: String? = null,
)
data class AxmlFileStrings(val entry: String, val text: String, val strings: List<AxmlString>)

/** XML lexical ranges only. The Android codec still owns resource resolution. */
internal object AxmlLiteralText {
    const val MAX_UNITS = 8_000_000
    private const val MAX_ROWS = 200_000
    private val attributes = setOf("text","hint","title","contentDescription","label","summary","textOn","textOff","dialogTitle","subtitle")
    internal data class Range(val line: Int,val nameStart: Int,val nameEnd: Int,val valueStart: Int,val valueEnd: Int)
    private fun units(s: String) = ByteArray(s.length*2).also { bytes ->
        s.forEachIndexed { i,c -> bytes[i*2]=(c.code ushr 8).toByte(); bytes[i*2+1]=c.code.toByte() }
    }
    private fun revision(s: String): String = MessageDigest.getInstance("SHA-256").digest(units(s))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    internal fun nativeRanges(text: String, enabled: Boolean = BuildConfig.NATIVE_TOOLING): List<Range>? {
        if (!enabled || text.length > MAX_UNITS) return null
        val packet = NativeBridge.tryToolBytes(57,units(text)) ?: return null
        return runCatching {
            DataInputStream(ByteArrayInputStream(packet)).use { input ->
                val n=input.readInt(); require(n in 0..MAX_ROWS && input.available()==n*20)
                var last = -1
                List(n) {
                    val r=Range(input.readInt(),input.readInt(),input.readInt(),input.readInt(),input.readInt())
                    require(r.line>0 && r.nameStart>last && r.nameEnd in r.nameStart+1..r.valueStart &&
                        r.valueEnd in r.valueStart+1 until text.length && r.valueStart>0 &&
                        text[r.valueStart-1] in listOf('\'','"') && text[r.valueEnd]==text[r.valueStart-1])
                    last=r.valueEnd
                    r
                }
            }
        }.getOrNull()
    }

    /** Compatibility scanner with the same lexical limits, no DTD expansion. */
    internal fun jvmRanges(text: String): List<Range>? = runCatching {
        require(text.length <= MAX_UNITS)
        fun ws(c: Char) = c in " \t\r\n"
        fun nameChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._:" || c.code>=128
        var i=0; var line=1; var previousCR=false
        fun peek(): Char? = text.getOrNull(i)
        fun step(): Char {
            val c=text[i++]
            if (c=='\r' || c=='\n' && !previousCR) line++
            previousCR=c=='\r'; return c
        }
        fun skip(n: Int) { repeat(n) { step() } }
        fun spaces() { while (peek()?.let(::ws)==true) step() }
        fun start(s: String)=text.startsWith(s,i)
        fun name(): Pair<Int,Int> {
            val a=i
            while (peek()?.let(::nameChar)==true) { step();require(i-a<=4096) }
            require(i>a);return a to i
        }
        fun until(s: String) { while (!start(s)) step();skip(s.length) }
        fun expect(c: Char) { require(step()==c) }
        val stack=ArrayDeque<String>()
        val rows=ArrayList<Range>()
        var root=false; var budget=0
        while (i<text.length) {
            if (peek()!='<') {
                require(stack.isNotEmpty() || ws(text[i]) || i==0 && text[i]=='\uFEFF')
                step();continue
            }
            if (start("<!--")) { skip(4);until("-->");continue }
            if (start("<![CDATA[")) { require(stack.isNotEmpty());skip(9);until("]]>");continue }
            if (start("<?")) { skip(2);until("?>");continue }
            require(!start("<!"));step()
            if (peek()=='/') {
                step();val (a,b)=name();spaces();expect('>')
                require(stack.removeLast()==text.substring(a,b));continue
            }
            val (a,b)=name()
            if (stack.isEmpty()) { require(!root);root=true }
            require(stack.size<128);stack.addLast(text.substring(a,b))
            val seen=HashSet<String>()
            while (true) {
                val before=i;spaces()
                if (peek()=='>') { step();break }
                if (start("/>")) { skip(2);stack.removeLast();break }
                require(i>before)
                val rowLine=line; val (ns,ne)=name()
                val attribute=text.substring(ns,ne)
                require(seen.add(attribute));require(++budget<=MAX_ROWS)
                spaces();expect('=');spaces();val quote=step()
                require(quote=='"' || quote=='\'')
                val v=i
                while (peek()!=quote) require(step()!='<')
                val z=i;step()
                if (attribute.substringAfterLast(':') in attributes && v<z && text[v] !in "@?" &&
                    (v until z).any { !ws(text[it]) }) rows+=Range(rowLine,ns,ne,v,z)
            }
            require(++budget<=MAX_ROWS)
        }
        require(root && stack.isEmpty());rows
    }.getOrNull()

    fun parse(entry: String,text: String,enabled: Boolean = BuildConfig.NATIVE_TOOLING): AxmlFileStrings {
        val ranges=nativeRanges(text,enabled) ?: jvmRanges(text).orEmpty()
        if (ranges.isEmpty()) return AxmlFileStrings(entry,text,emptyList())
        val rev=revision(text)
        val rows=ranges.mapNotNull { r ->
            val raw=text.substring(r.valueStart,r.valueEnd)
            if (raw.isBlank()) return@mapNotNull null
            val attr=text.substring(r.nameStart,r.nameEnd)
            if (attr.substringAfterLast(':') !in attributes || raw.startsWith('@') || raw.startsWith('?')) return@mapNotNull null
            AxmlString(entry,r.line,attr,unescape(raw),r.valueStart,rev)
        }
        return AxmlFileStrings(entry,text,rows)
    }

    fun replace(text: String,item: AxmlString,newValue: String): String? {
        if (text.length>MAX_UNITS || newValue.length>MAX_UNITS || item.revision!=null && revision(text)!=item.revision) return null
        val ranges=nativeRanges(text) ?: jvmRanges(text) ?: return null
        val matching=ranges.filter { r ->
            (item.valueOffset<0 || r.valueStart==item.valueOffset) && r.line==item.line &&
                text.substring(r.nameStart,r.nameEnd)==item.attribute &&
                unescape(text.substring(r.valueStart,r.valueEnd))==item.value
        }
        val r=matching.singleOrNull() ?: return null
        val escaped=escape(newValue,text[r.valueStart-1])
        if (text.length.toLong()-r.valueEnd+r.valueStart+escaped.length>MAX_UNITS) return null
        return text.replaceRange(r.valueStart,r.valueEnd,escaped)
    }

    fun escape(s: String,quote: Char = '"'): String =
        NativeTooling.text(NativeTooling.XML_ESCAPE, s, quote.code)?.concatToString() ?: escapeJvm(s, quote)

    internal fun escapeJvm(s: String, quote: Char): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> if (quote=='\'') append("&apos;") else append(c)
            '\n' -> append("&#10;")
            '\r' -> append("&#13;")
            '\t' -> append("&#9;")
            else -> append(c)
        }
    }

    /** Decode one level; a literal '&amp;lt;' must remain '&lt;'. */
    fun unescape(s: String): String =
        NativeTooling.text(NativeTooling.XML_UNESCAPE, s)?.concatToString() ?: unescapeJvm(s)

    internal fun unescapeJvm(s: String): String = buildString(s.length) {
        var i=0
        while (i<s.length) {
            if (s[i]!='&') { append(s[i++]);continue }
            val end=(i+1 until minOf(s.length,i+16)).firstOrNull { s[it]==';' }
            if (end==null) { append(s[i++]);continue }
            val code=when (val entity=s.substring(i+1,end)) {
                "amp" -> 38; "lt" -> 60; "gt" -> 62; "quot" -> 34; "apos" -> 39
                else -> when {
                    entity.startsWith("#x") -> entity.substring(2).toIntOrNull(16)
                    entity.startsWith("#") -> entity.substring(1).toIntOrNull()
                    else -> null
                }
            }
            if (code==null || code !in 1..0x10ffff || code in 0xd800..0xdfff) { append(s[i++]);continue }
            appendCodePoint(code);i=end+1
        }
    }
}
