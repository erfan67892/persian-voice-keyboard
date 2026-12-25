package ir.tinyasr.keyboard

/**
 * Pure-Kotlin offline Persian -> English phrase replacement engine.
 *
 * Design goals:
 * - Normalizes Arabic/Persian variants (`ي`/`ى` -> `ی`, `ك` -> `ک`, `ة` -> `ه`), strips harakat/tatweel,
 *   and treats ZWNJ (`\u200C`) as a flexible separator during matching while preserving untouched
 *   ZWNJs and original characters in non-matching Persian text.
 * - Matches longest normalized phrases first (e.g., `سی تی اسکن` before `سی تی`).
 * - Enforces Unicode letter/digit word boundaries so normal Persian words are never partially corrupted.
 * - Keeps natural single-space formatting around inserted English acronyms without double spaces.
 */
data class GlossaryRule(
    val source: String,
    val target: String,
    val category: String = "custom"
)

class GlossaryEngine(rules: List<GlossaryRule>) {

    private data class CompiledRule(
        val normalizedSource: String,
        val target: String,
        val category: String
    )

    private val compiledRules: List<CompiledRule> = rules
        .mapNotNull { rule ->
            val norm = normalizeForMatching(rule.source).text.trim()
            val target = rule.target.trim()
            if (norm.isEmpty() || target.isEmpty()) null
            else CompiledRule(norm, target, rule.category)
        }
        // Deduplicate by normalized source, preferring custom rules over built-in ones if both exist.
        .sortedWith(
            compareByDescending<CompiledRule> { it.category == "custom" }
                .thenByDescending { it.normalizedSource.length }
                .thenBy { it.normalizedSource }
        )
        .distinctBy { it.normalizedSource }
        .sortedWith(
            compareByDescending<CompiledRule> { it.normalizedSource.length }
                .thenBy { it.normalizedSource }
        )

    // Group by first character for fast lookup during dictation.
    private val rulesByFirstChar: Map<Char, List<CompiledRule>> =
        compiledRules.groupBy { it.normalizedSource[0] }

    val ruleCount: Int get() = compiledRules.size

    fun apply(input: String): String {
        if (input.isEmpty() || compiledRules.isEmpty()) return input

        val norm = normalizeForMatching(input)
        val text = norm.text
        if (text.isEmpty()) return input

        val out = StringBuilder(input.length + 16)
        var origCursor = 0
        var i = 0
        var replacedAny = false

        while (i < text.length) {
            val ch = text[i]
            val candidates = rulesByFirstChar[ch]
            if (candidates != null && isLeftBoundary(text, i)) {
                val matched = candidates.firstOrNull { rule ->
                    val end = i + rule.normalizedSource.length
                    end <= text.length &&
                        text.regionMatches(i, rule.normalizedSource, 0, rule.normalizedSource.length) &&
                        isRightBoundary(text, end)
                }
                if (matched != null) {
                    val matchStartOrig = norm.startMap[i]
                    val matchEndOrig = norm.endMap[i + matched.normalizedSource.length - 1]

                    // Copy untouched original prefix up to match start
                    if (matchStartOrig > origCursor) {
                        out.append(input, origCursor, matchStartOrig)
                    }

                    // Ensure no accidental double space before replacement
                    val needSpaceBefore = out.isNotEmpty() &&
                        out.last().isLetterOrDigit()
                    if (needSpaceBefore) out.append(' ')

                    out.append(matched.target)

                    // Ensure single space if immediately followed by a word char without whitespace
                    if (matchEndOrig < input.length && input[matchEndOrig].isLetterOrDigit()) {
                        out.append(' ')
                    }

                    origCursor = matchEndOrig
                    i += matched.normalizedSource.length
                    replacedAny = true
                    continue
                }
            }
            i++
        }

        if (!replacedAny) return input

        if (origCursor < input.length) {
            out.append(input, origCursor, input.length)
        }

        return cleanupSpacing(out.toString())
    }

    private fun isLeftBoundary(text: String, index: Int): Boolean {
        if (index <= 0) return true
        return !isWordChar(text[index - 1])
    }

    private fun isRightBoundary(text: String, endExclusive: Int): Boolean {
        if (endExclusive >= text.length) return true
        return !isWordChar(text[endExclusive])
    }

    private fun isWordChar(ch: Char): Boolean {
        return ch.isLetterOrDigit()
    }

    private fun cleanupSpacing(s: String): String {
        val sb = StringBuilder(s.length)
        var prevSpace = false
        for (idx in s.indices) {
            val ch = s[idx]
            if (ch == ' ') {
                // Remove space immediately before closing punctuation
                val next = if (idx + 1 < s.length) s[idx + 1] else '\u0000'
                if (next in PUNCT_NO_SPACE_BEFORE) continue
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                }
                prevSpace = true
            } else {
                sb.append(ch)
                prevSpace = false
            }
        }
        return sb.toString().trimEnd(' ')
    }

    companion object {
        private val PUNCT_NO_SPACE_BEFORE = setOf('.', ',', '،', '؛', '؟', '?', '!', ':', ')', '»')

        data class NormalizedText(
            val text: String,
            val startMap: IntArray,
            val endMap: IntArray
        )

        fun normalizeChar(ch: Char): Char? {
            return when (ch) {
                '\u064A', '\u0649', '\u06D0', '\u0626' -> '\u06CC' // Arabic/variant Yeh -> Persian ی
                '\u0643' -> '\u06A9'                               // Arabic Kaf -> Persian ک
                '\u0629' -> '\u0647'                               // Teh Marbuta -> ه
                '\u0640' -> null                                   // Tatweel
                in '\u064B'..'\u065F', '\u0670' -> null            // Harakat / diacritics
                '\u200C', '\u200B', '\u00A0', '\t', '\r', '\n' -> ' ' // ZWNJ & whitespace -> space
                else -> ch
            }
        }

        fun normalizeForMatching(input: String): NormalizedText {
            val sb = StringBuilder(input.length)
            val starts = IntArray(input.length)
            val ends = IntArray(input.length)
            var outLen = 0
            var prevWasSpace = false

            for (idx in input.indices) {
                val raw = input[idx]
                val mapped = normalizeChar(raw) ?: continue
                if (mapped == ' ') {
                    if (outLen == 0 || prevWasSpace) {
                        // Extend previous space's end index if collapsing consecutive whitespace
                        if (outLen > 0) ends[outLen - 1] = idx + 1
                        continue
                    }
                    sb.append(' ')
                    starts[outLen] = idx
                    ends[outLen] = idx + 1
                    outLen++
                    prevWasSpace = true
                } else {
                    sb.append(mapped.lowercaseChar())
                    starts[outLen] = idx
                    ends[outLen] = idx + 1
                    outLen++
                    prevWasSpace = false
                }
            }

            // Trim trailing space
            while (outLen > 0 && sb[outLen - 1] == ' ') {
                sb.deleteCharAt(outLen - 1)
                outLen--
            }

            return NormalizedText(
                text = sb.toString(),
                startMap = starts.copyOf(outLen),
                endMap = ends.copyOf(outLen)
            )
        }
    }
}
