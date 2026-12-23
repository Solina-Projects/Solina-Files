package ir.solina.files.core.pdf.view

import ir.solina.files.core.nativebridge.NativeTooling

/** The viewer's visual-to-logical order, not a full Unicode BiDi algorithm. */
internal object PdfBidiOrder {
    fun order(kind: CharArray, separators: BooleanArray, rtl: Boolean, native: Boolean = true): IntArray {
        require(kind.size == separators.size)
        if (native && kind.size in 16..100_000 && NativeTooling.enabled) {
            nativeOrder(kind, separators, rtl)?.let { return it }
        }
        return reference(kind.copyOf(), separators, rtl)
    }

    internal fun nativeOrder(kind: CharArray, separators: BooleanArray, rtl: Boolean): IntArray? {
        if (kind.size != separators.size || kind.size > 100_000 || !NativeTooling.enabled) return null
        val data = ByteArray(kind.size * 2)
        for (i in kind.indices) {
            if (kind[i] !in "RLDN") return null
            data[i * 2] = kind[i].code.toByte()
            data[i * 2 + 1] = if (separators[i]) 1 else 0
        }
        val raw = NativeTooling.bytes(NativeTooling.PDF_BIDI_ORDER, data, if (rtl) 1 else 0) ?: return null
        if (raw.size != kind.size * 4) return null
        val p = NativeTooling.packet(raw)
        val used = BooleanArray(kind.size)
        return runCatching {
            IntArray(kind.size) { p.int.also { require(it in kind.indices && !used[it]); used[it] = true } }
        }.getOrNull()
    }

    private fun reference(kinds: CharArray, separators: BooleanArray, rtl: Boolean): IntArray {
        val n = kinds.size
        if (n <= 1) return IntArray(n) { it }
        for (i in 1 until n - 1) {
            if (kinds[i] == 'N' && kinds[i - 1] == 'D' && kinds[i + 1] == 'D' && separators[i]) {
                kinds[i] = 'D'
            }
        }
        val leftStrong = CharArray(n)
        val rightStrong = CharArray(n)
        var strong = ' '
        for (i in 0 until n) {
            leftStrong[i] = strong
            if (kinds[i] == 'R' || kinds[i] == 'L') strong = kinds[i]
        }
        strong = ' '
        for (i in n - 1 downTo 0) {
            rightStrong[i] = strong
            if (kinds[i] == 'R' || kinds[i] == 'L') strong = kinds[i]
        }
        val resolved = CharArray(n)
        val levels = IntArray(n)
        var i = 0
        while (i < n) {
            if (kinds[i] != 'D') {
                i++
                continue
            }
            var j = i
            while (j + 1 < n && kinds[j + 1] == 'D') j++
            val left = leftStrong[i].takeUnless { it == ' ' }
            val right = rightStrong[j].takeUnless { it == ' ' }
            val asLtr = if (rtl) left == 'L' else !(right == 'R' && (left == 'R' || left == null))
            for (k in i..j) {
                resolved[k] = if (asLtr) 'L' else 'R'
                levels[k] = if (rtl) 2 else if (asLtr) 0 else 2
            }
            i = j + 1
        }
        for (k in 0 until n) {
            when (kinds[k]) {
                'R' -> {
                    resolved[k] = 'R'
                    levels[k] = 1
                }
                'L' -> {
                    resolved[k] = 'L'
                    levels[k] = if (rtl) 2 else 0
                }
            }
        }
        i = 0
        while (i < n) {
            if (kinds[i] != 'N') { i++; continue }
            var j = i
            while (j + 1 < n && kinds[j + 1] == 'N') j++
            val left = if (i > 0) resolved[i - 1] else null
            val right = if (j + 1 < n) resolved[j + 1] else null
            val dir = if (left != null && left == right) left else if (rtl) 'R' else 'L'
            for (k in i..j) {
                resolved[k] = dir
                levels[k] = if (dir == 'R') 1 else if (rtl) 2 else 0
            }
            i = j + 1
        }
        val order = IntArray(n) { it }
        val maxLevel = levels.max()
        for (level in maxLevel downTo 1) {
            var s = 0
            while (s < n) {
                if (levels[order[s]] < level) {
                    s++
                    continue
                }
                var e = s
                while (e + 1 < n && levels[order[e + 1]] >= level) e++
                var x = s
                var y = e
                while (x < y) {
                    val tmp = order[x]
                    order[x] = order[y]
                    order[y] = tmp
                    x++
                    y--
                }
                s = e + 1
            }
        }
        return order
    }

}
