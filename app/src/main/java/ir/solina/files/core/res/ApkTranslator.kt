package ir.solina.files.core.res

/**
 * Batch B2, gap 37 — APK translation mode.
 *
 * A translation workflow over the existing ARSC editor ([ArscDocument]):
 * list the string resources of one locale, edit translations side by side
 * (source vs target language), add a new locale, and apply the result to
 * the APK through the existing runBuild path ([ArscDocument.writeInto]).
 *
 * What the ARSC layer can and cannot do, recorded honestly:
 * - Editing an existing locale works through [ArscDocument.setValue].
 * - Adding a NEW locale works through [ArscDocument.addLocaleValue]:
 *   it copies the default config of the resource, sets the new language
 *   (and region) on it, and creates the entry with
 *   ResourceEntry.getOrCreate. The entry is written back when the table
 *   is encoded, like any other edit.
 * - Complex values (plurals, arrays, styles) are not translatable here:
 *   they are type "plurals" / "array", not "string", so they never appear
 *   in the rows. That is a deliberate limit, not a silent skip.
 * - Strings that only exist as references (@string/...) have no literal
 *   text to translate; the row shows the resolved literal of the source
 *   locale only.
 */
data class TranslationRow(
    val id: Int,
    val name: String,
    val sourceText: String?,
    val targetText: String?,
    val targetQualifiers: String,
    val missing: Boolean,
) {
    val hexId: String get() = String.format(java.util.Locale.ROOT, "0x%08x", id)
}

data class TranslationApplyResult(
    val updated: Int,
    val created: Int,
    val failed: List<String>,
)

/**
 * Locale of an ARSC config, in the short form the UI uses: "" for the
 * default config, "fa", or "en-rUS". reandroid qualifiers look like
 * "-fa", "-en-rUS", or the BCP 47 form "-b+en+Latn+US"; anything that is
 * not a language qualifier (density, orientation, ...) maps to "".
 */
fun localeOfQualifiers(qualifiers: String): String {
    val q = qualifiers.removePrefix("-")
    if (q.isEmpty()) return ""
    if (q.startsWith("b+")) {
        val parts = q.removePrefix("b+").split('+')
        val lang = parts.getOrNull(0).orEmpty()
        if (lang.length !in 2..3 || !lang.all { it.isLetter() }) return ""
        val region = parts.getOrNull(2)?.takeIf { it.length == 2 }
        return if (region != null) "$lang-r$region" else lang
    }
    val lang = q.substringBefore('-')
    if (lang.length !in 2..3 || !lang.all { it.isLetter() }) return ""
    val region = Regex("-r([A-Za-z]{2})(?:-|$)").find(q)?.groupValues?.get(1)
    return if (region != null) "$lang-r$region" else lang
}

/** Split a UI locale ("fa", "en-rUS") into language and optional region. */
fun localeParts(locale: String): Pair<String, String?> {
    val clean = locale.trim()
    val lang = clean.substringBefore("-r")
    val region = clean.substringAfter("-r", "").takeIf { it.isNotEmpty() }
    return lang to region
}

/** ARSC qualifiers string for a UI locale: "" -> "", "fa" -> "-fa". */
fun qualifiersForLocale(locale: String): String {
    val clean = locale.trim()
    return if (clean.isEmpty()) "" else "-$clean"
}

object ApkTranslator {

    /** Languages offered when the user adds a new locale to an APK. */
    val COMMON_LOCALES = listOf(
        "en", "fa", "ar", "ru", "zh", "tr", "de", "fr", "es", "pt", "hi",
        "ur", "az", "ku", "ps", "tk", "id", "ms", "ja", "ko", "it", "nl",
        "pl", "uk", "bn", "vi", "th",
    )

    fun isValidLocale(locale: String): Boolean {
        val clean = locale.trim()
        if (clean.isEmpty()) return false
        val (lang, region) = localeParts(clean)
        if (lang.length !in 2..3 || !lang.all { it.isLetter() }) return false
        if (region != null && !Regex("^[A-Za-z]{2}$").matches(region)) return false
        // Reject anything after the region (e.g. "en-rUS-x").
        val expected = lang + (region?.let { "-r$it" } ?: "")
        return clean == expected
    }

    fun displayName(locale: String): String {
        if (locale.isEmpty()) return ir.solina.files.core.i18n.tr(ir.solina.files.R.string.b2_translate_default_locale)
        val (lang, _) = localeParts(locale)
        val base = runCatching { java.util.Locale(lang).getDisplayLanguage(java.util.Locale.getDefault()) }.getOrNull().orEmpty()
        return if (base.isNotBlank() && !base.equals(lang, ignoreCase = true)) "$base ($locale)" else locale
    }

    /**
     * One row per "string" resource. The source text falls back to the
     * default config when the resource has no value in the source locale
     * (that is what Android shows at runtime); the target text never
     * falls back, so a missing translation is visible as missing.
     */
    fun rows(
        doc: ArscDocument,
        sourceLocale: String,
        targetLocale: String,
        query: String = "",
        onlyMissing: Boolean = false,
    ): List<TranslationRow> {
        val sourceQ = qualifiersForLocale(sourceLocale)
        val targetQ = qualifiersForLocale(targetLocale)
        val q = query.trim()
        val resources = doc.resources("string")
        // Batch selection, without transferring text when there is no query.
        val input = resources.map { NativeTranslationPlan.Resource(it.name,
            it.values.filter { value -> value.valueType == "STRING" }.map { value -> NativeTranslationPlan.Value(value.qualifiers,value.text) }) }
        NativeTranslationPlan.select(input,sourceQ,targetQ,q,onlyMissing)?.let { plan ->
            return plan.mapNotNull { row ->
                val res = resources[row.resource]
                val resource = input[row.resource]
                val source = resource.values[row.source].text
                val target = row.target?.let { resource.values[it].text }
                if (!NativeTranslationPlan.matches(res.name,source,target,q)) null
                else TranslationRow(res.id,res.name,source,target,targetQ,target==null)
            }
        }
        return resources.mapNotNull { res ->
            val stringValues = res.values.filter { it.valueType == "STRING" }
            if (stringValues.isEmpty()) return@mapNotNull null
            val source = stringValues.firstOrNull { it.qualifiers == sourceQ }?.text
                ?: stringValues.firstOrNull { it.qualifiers.isEmpty() }?.text
                ?: return@mapNotNull null
            val target = stringValues.firstOrNull { it.qualifiers == targetQ }?.text
            val row = TranslationRow(res.id, res.name, source, target, targetQ, target == null)
            if (onlyMissing && !row.missing) return@mapNotNull null
            if (q.isNotEmpty() && !res.name.contains(q, ignoreCase = true) &&
                !source.contains(q, ignoreCase = true) &&
                !(target?.contains(q, ignoreCase = true) ?: false)
            ) return@mapNotNull null
            row
        }
    }

    /**
     * Apply in-memory edits to [doc]. Edits whose target config already
     * exists update it ([ArscDocument.setValue]); edits for a locale the
     * resource does not have yet create it ([ArscDocument.addLocaleValue]).
     * Nothing is written to disk here; the caller saves the document.
     */
    fun applyEdits(doc: ArscDocument, targetLocale: String, edits: Map<Int, String>): TranslationApplyResult {
        val targetQ = qualifiersForLocale(targetLocale)
        var updated = 0
        var created = 0
        val failed = ArrayList<String>()
        for ((id, text) in edits) {
            val res = doc.resource(id)
            if (res == null) {
                failed += String.format(java.util.Locale.ROOT, "0x%08x", id)
                continue
            }
            val exists = res.values.any { it.qualifiers == targetQ }
            val result = if (exists) doc.setValue(id, targetQ, text) else doc.addLocaleValue(id, targetQ, text)
            result.onSuccess { if (exists) updated++ else created++ }
                .onFailure { e -> failed += "${res.name}: ${e.message}" }
        }
        return TranslationApplyResult(updated, created, failed)
    }
}
