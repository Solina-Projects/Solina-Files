package ir.solina.files.core.dex

import ir.solina.files.core.nativebridge.NativeTooling

// Smali flow chart / IR view / CodeOffset.
//
// A method body is parsed from smali text into basic blocks plus a flat
// per-instruction IR listing. CodeOffset is the sequential instruction
// index inside the method, starting at 0: smali text carries no raw dex
// byte offsets, so offsets count instructions, not bytes. Directives
// (.locals, .line, .catch, ...) are not instructions and take no offset.
// Exception edges from .catch / .catchall are not drawn as successors.

enum class SmaliIrKind { CODE, LABEL, BRANCH, RETURN, THROW, SWITCH }

data class SmaliIrLine(
    val offset: Int,
    val line: Int,
    val sourceLine: Int?,
    val opcode: String,
    val registers: List<String>,
    val text: String,
    val kind: SmaliIrKind,
    val target: String?,
)

data class SmaliBlock(
    val id: String,
    val label: String?,
    val startOffset: Int,
    val endOffset: Int,
    val startLine: Int,
    val lines: List<SmaliIrLine>,
    val successors: List<String>,
    val endsWithReturn: Boolean,
)

data class SmaliFlowGraph(
    val methodName: String,
    val blocks: List<SmaliBlock>,
    val instructionCount: Int,
) {
    val entry: SmaliBlock? get() = blocks.firstOrNull()
    fun block(id: String): SmaliBlock? = blocks.firstOrNull { it.id == id }
}

object SmaliFlow {

    private val LABEL = Regex("^:[A-Za-z0-9_]+")
    private val CONDITIONAL = setOf("if-eq", "if-ne", "if-lt", "if-ge", "if-gt", "if-le", "if-eqz", "if-nez", "if-ltz", "if-gez", "if-gtz", "if-lez")

    fun parseMethod(smali: String, method: ClassMember): SmaliFlowGraph? {
        val lines = smali.lines()
        val start = method.line - 1
        if (start !in lines.indices) return null
        var end = lines.size
        for (i in start + 1 until lines.size) {
            if (lines[i].trimStart().startsWith(".end method")) {
                end = i
                break
            }
        }
        return runCatching { parseMethodLines(lines.subList(start, end), method.label, start + 1) }.getOrNull()
    }

    fun parseMethodLines(body: List<String>, methodName: String, firstLine: Int, native: Boolean = true): SmaliFlowGraph {
        require(body.size <= 100_000 && body.sumOf { it.length.toLong() } <= 8L * 1024 * 1024)
        require(firstLine >= 0 && firstLine.toLong()+body.size <= Int.MAX_VALUE)
        val lines = body.map { it.trim() }
        if (native) SmaliFlowNative.parse(lines,methodName,firstLine)?.let { return it }
        val rows = ArrayList<SmaliIrLine>()
        val switchTargets = HashMap<String, List<String>>()
        var offset = 0
        var sourceLine: Int? = null
        var i = 0
        var items = 0L
        while (i < lines.size) {
            val trimmed = lines[i]
            val lineNo = firstLine + i
            when {
                trimmed.isEmpty() || trimmed.startsWith("#") -> Unit
                trimmed.startsWith(".line ") -> {
                    sourceLine = trimmed.removePrefix(".line ").trim().split(' ', ',').firstOrNull()?.toIntOrNull()
                }
                trimmed.startsWith(":") -> {
                    val label = LABEL.find(trimmed)?.value
                    if (label != null) {
                        var j = i + 1
                        while (j < lines.size && (lines[j].isEmpty() || lines[j].startsWith("#"))) j++
                        val payload = lines.getOrNull(j)?.let(::payload)
                        if (payload != null) {
                            val targets = ArrayList<String>()
                            j++
                            while (j < lines.size && code(lines[j]).trim() != payload.first) {
                                if (payload.second) {
                                    val text = code(lines[j]).trim()
                                    val target = LABEL.find(text)?.value ?: LABEL.find(text.substringAfterLast("->").trim())?.value
                                    if (target != null) {
                                        targets += target
                                        require(++items <= 1_000_000)
                                    }
                                }
                                j++
                            }
                            switchTargets[label] = targets
                            i = j + 1
                            continue
                        }
                        rows += SmaliIrLine(-1, lineNo, sourceLine, "", emptyList(), trimmed, SmaliIrKind.LABEL, null)
                    }
                }
                payload(trimmed) != null -> {
                    val end = payload(trimmed)!!.first
                    while (i + 1 < lines.size) {
                        i++
                        if (code(lines[i]).trim() == end) break
                    }
                }
                trimmed.startsWith(".") -> Unit
                else -> {
                    val code = code(trimmed).trim()
                    val opcode = code.split(' ', '\t').firstOrNull().orEmpty()
                    if (opcode.isNotEmpty()) {
                        val registers = registers(code)
                        items += registers.size
                        require(items <= 1_000_000)
                        val kind = when {
                            opcode.startsWith("return") -> SmaliIrKind.RETURN
                            opcode == "throw" -> SmaliIrKind.THROW
                            opcode.startsWith("goto") || opcode in CONDITIONAL -> SmaliIrKind.BRANCH
                            opcode == "packed-switch" || opcode == "sparse-switch" -> SmaliIrKind.SWITCH
                            else -> SmaliIrKind.CODE
                        }
                        val target = if (kind == SmaliIrKind.BRANCH || kind == SmaliIrKind.SWITCH) {
                            code.split(' ', '\t', ',').mapNotNull { LABEL.find(it)?.value }.lastOrNull()
                        } else null
                        rows += SmaliIrLine(offset++, lineNo, sourceLine, opcode, registers, trimmed, kind, target)
                    }
                }
            }
            i++
        }
        return buildGraph(methodName, rows, switchTargets, offset)
    }

    private fun code(text: String): String {
        var quote = ' '
        var skip = false
        for ((i,c) in text.withIndex()) {
            if (skip) { skip=false; continue }
            if (quote != ' ') {
                if (c == '\\') skip=true else if (c == quote) quote=' '
            } else if (c == '"' || c == '\'') quote=c
            else if (c == '#') return text.substring(0,i)
        }
        return text
    }

    private fun payload(text: String): Pair<String,Boolean>? = when (code(text).split(' ', '\t').firstOrNull()) {
        ".packed-switch" -> ".end packed-switch" to true
        ".sparse-switch" -> ".end sparse-switch" to true
        ".array-data" -> ".end array-data" to false
        else -> null
    }

    private fun registers(text: String): List<String> {
        val result=LinkedHashSet<String>()
        var i=0
        var quote=' '
        while (i<text.length) {
            val c=text[i]
            if (quote!=' ') {
                if (c=='\\') {i+=2;continue}
                if (c==quote) quote=' '
            } else if (c=='"' || c=='\'') quote=c
            else if ((c=='v'||c=='p') && (i==0 || text[i-1] in " \t,{")) {
                var end=i+1
                while (end<text.length && text[end] in '0'..'9') end++
                if (end>i+1 && (end==text.length || text[end] in " \t,}.")) {
                    result += text.substring(i,end)
                    i=end
                    continue
                }
            }
            i++
        }
        return result.toList()
    }

    private fun buildGraph(methodName: String, rows: List<SmaliIrLine>, switchTargets: Map<String, List<String>>, instructionCount: Int): SmaliFlowGraph {
        val rawBlocks = ArrayList<MutableList<SmaliIrLine>>()
        val rawLabels = ArrayList<String?>()
        var current: MutableList<SmaliIrLine>? = null
        var currentLabel: String? = null
        var afterTerminator = false
        for (row in rows) {
            val startsNew = current == null || row.kind == SmaliIrKind.LABEL || afterTerminator
            if (startsNew) {
                current = ArrayList()
                rawBlocks += current
                currentLabel = if (row.kind == SmaliIrKind.LABEL) LABEL.find(row.text)?.value else null
                rawLabels += currentLabel
                afterTerminator = false
            }
            current!!.add(row)
            if (row.kind == SmaliIrKind.BRANCH || row.kind == SmaliIrKind.RETURN || row.kind == SmaliIrKind.THROW || row.kind == SmaliIrKind.SWITCH) {
                afterTerminator = true
            }
        }
        val labelToId = HashMap<String, String>()
        val used = HashSet<String>()
        val ids = rawBlocks.mapIndexed { index, blockRows ->
            val label = rawLabels[index]
            val firstCode = blockRows.firstOrNull { it.kind != SmaliIrKind.LABEL }
            val base = when {
                index == 0 && label == null -> "entry"
                label != null -> label.removePrefix(":")
                firstCode != null -> "b_" + firstCode.offset
                else -> "b_$index"
            }
            val id = if (used.add(base)) base else "$base#$index"
            if (label != null) labelToId[label] = id
            id
        }
        var edgeCount = 0L
        var edgeWork = 0L
        val blocks = rawBlocks.mapIndexed { index, blockRows ->
            val codeRows = blockRows.filter { it.kind != SmaliIrKind.LABEL }
            val last = codeRows.lastOrNull()
            val nextId = ids.getOrNull(index + 1)
            val successors = LinkedHashSet<String>()
            var endsWithReturn = false
            when (last?.kind) {
                SmaliIrKind.RETURN -> endsWithReturn = true
                SmaliIrKind.THROW -> Unit
                SmaliIrKind.BRANCH -> {
                    val targetId = last.target?.let { labelToId[it] }
                    if (targetId != null) successors += targetId
                    if (!last.opcode.startsWith("goto") && nextId != null) successors += nextId
                }
                SmaliIrKind.SWITCH -> {
                    val targets = last.target?.let { switchTargets[it] }.orEmpty()
                    edgeWork += targets.size
                    require(edgeWork <= 1_000_000)
                    for (target in targets) labelToId[target]?.let { successors += it }
                    if (nextId != null) successors += nextId
                }
                else -> {
                    if (nextId != null) successors += nextId
                }
            }
            edgeCount += successors.size
            require(edgeCount <= 1_000_000)
            SmaliBlock(
                id = ids[index],
                label = rawLabels[index],
                startOffset = codeRows.firstOrNull()?.offset ?: 0,
                endOffset = codeRows.lastOrNull()?.offset ?: 0,
                startLine = blockRows.firstOrNull()?.line ?: 0,
                lines = blockRows.toList(),
                successors = successors.toList(),
                endsWithReturn = endsWithReturn,
            )
        }
        return SmaliFlowGraph(methodName, blocks, instructionCount)
    }
}
