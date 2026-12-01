package ir.solina.files.core.dex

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

    private val REGISTER = Regex("v\\d+|p\\d+")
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
        return parseMethodLines(lines.subList(start, end), method.label, start + 1)
    }

    fun parseMethodLines(body: List<String>, methodName: String, firstLine: Int): SmaliFlowGraph {
        val rows = ArrayList<SmaliIrLine>()
        val switchTargets = HashMap<String, List<String>>()
        var offset = 0
        var sourceLine: Int? = null
        var i = 0
        while (i < body.size) {
            val raw = body[i]
            val trimmed = raw.trim()
            val lineNo = firstLine + i
            when {
                trimmed.isEmpty() || trimmed.startsWith("#") -> {
                    i++
                }
                trimmed.startsWith(".line ") -> {
                    sourceLine = trimmed.removePrefix(".line ").trim().split(' ', ',').firstOrNull()?.toIntOrNull()
                    i++
                }
                trimmed.startsWith(":") -> {
                    val label = LABEL.find(trimmed)?.value
                    if (label != null && label.endsWith("_data")) {
                        val targets = ArrayList<String>()
                        var j = i + 1
                        while (j < body.size) {
                            val inner = body[j].trim()
                            if (inner.startsWith(".end packed-switch") || inner.startsWith(".end sparse-switch") || inner.startsWith(".end array-data")) break
                            if (inner.startsWith(":")) LABEL.find(inner)?.value?.let { targets += it }
                            j++
                        }
                        switchTargets[label] = targets
                        i = j + 1
                    } else if (label != null) {
                        rows += SmaliIrLine(-1, lineNo, sourceLine, "", emptyList(), trimmed, SmaliIrKind.LABEL, null)
                        i++
                    } else {
                        i++
                    }
                }
                trimmed.startsWith(".") -> {
                    i++
                }
                else -> {
                    val code = SmaliText.commentStart(raw).takeIf { it >= 0 }?.let { raw.substring(0, it) } ?: raw
                    val opcode = code.trim().split(' ', '\t').firstOrNull().orEmpty()
                    val registers = REGISTER.findAll(code).map { it.value }.distinct().toList()
                    val kind = when {
                        opcode.startsWith("return") -> SmaliIrKind.RETURN
                        opcode == "throw" -> SmaliIrKind.THROW
                        opcode.startsWith("goto") || opcode in CONDITIONAL -> SmaliIrKind.BRANCH
                        opcode == "packed-switch" || opcode == "sparse-switch" -> SmaliIrKind.SWITCH
                        else -> SmaliIrKind.CODE
                    }
                    val target = if (kind == SmaliIrKind.BRANCH || kind == SmaliIrKind.SWITCH) {
                        code.trim().split(' ', '\t', ',').lastOrNull { it.startsWith(":") }
                    } else {
                        null
                    }
                    rows += SmaliIrLine(offset, lineNo, sourceLine, opcode, registers, trimmed, kind, target)
                    offset++
                    i++
                }
            }
        }
        return buildGraph(methodName, rows, switchTargets, offset)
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
                currentLabel = if (row.kind == SmaliIrKind.LABEL) row.text.substringBefore(' ').substringBefore('#').trim() else null
                rawLabels += currentLabel
                afterTerminator = false
            }
            current!!.add(row)
            if (row.kind == SmaliIrKind.BRANCH || row.kind == SmaliIrKind.RETURN || row.kind == SmaliIrKind.THROW || row.kind == SmaliIrKind.SWITCH) {
                afterTerminator = true
            }
        }
        val labelToId = HashMap<String, String>()
        val ids = rawBlocks.mapIndexed { index, blockRows ->
            val label = rawLabels[index]
            val firstCode = blockRows.firstOrNull { it.kind != SmaliIrKind.LABEL }
            val id = when {
                index == 0 && label == null -> "entry"
                label != null -> label.removePrefix(":")
                firstCode != null -> "b_" + firstCode.offset
                else -> "b_$index"
            }
            if (label != null) labelToId[label] = id
            id
        }
        val blocks = rawBlocks.mapIndexed { index, blockRows ->
            val codeRows = blockRows.filter { it.kind != SmaliIrKind.LABEL }
            val last = codeRows.lastOrNull()
            val nextId = ids.getOrNull(index + 1)
            val successors = ArrayList<String>()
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
                    targets.mapNotNullTo(successors) { labelToId[it] }
                    if (successors.isEmpty() && nextId != null) successors += nextId
                }
                else -> {
                    if (nextId != null) successors += nextId
                }
            }
            SmaliBlock(
                id = ids[index],
                label = rawLabels[index],
                startOffset = codeRows.firstOrNull()?.offset ?: 0,
                endOffset = codeRows.lastOrNull()?.offset ?: 0,
                startLine = blockRows.firstOrNull()?.line ?: 0,
                lines = blockRows.toList(),
                successors = successors.distinct(),
                endsWithReturn = endsWithReturn,
            )
        }
        return SmaliFlowGraph(methodName, blocks, instructionCount)
    }
}
