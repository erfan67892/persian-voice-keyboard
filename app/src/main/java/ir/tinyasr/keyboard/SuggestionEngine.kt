package ir.tinyasr.keyboard

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class SuggestionResult(
    /** Up to 3 suggestions ordered for the center-emphasized strip: [slot0, slot1(center), slot2]. */
    val items: List<String>,
    /** True if the suggestion at the corresponding index came from the user's learned dictionary. */
    val isUserLearned: List<Boolean>,
    /** High-confidence single-edit correction to apply automatically on Space (null if none). */
    val autoCorrect: String? = null
)

/**
 * Offline Persian & English frequency + context suggestion engine powered by
 * cleaned FrequencyWords (CC BY-SA 4.0) dictionaries in assets/.
 */
class SuggestionEngine(private val context: Context) {

    private data class WordEntry(
        val display: String,
        val normKey: String,
        val freq: Long
    )

    private class LangIndex(
        val entries: List<WordEntry>,
        val byFirst2: Map<String, IntArray>,
        val byFirst1: Map<Char, IntArray>,
        val exactMap: Map<String, WordEntry>,
        val deleteIndex: Map<String, IntArray>,
        val neighbors: Map<Char, Set<Char>>
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TinyAsr-Suggest").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestGen = AtomicInteger(0)

    private val userPrefs = context.getSharedPreferences(USER_DICT_PREFS, Context.MODE_PRIVATE)

    @Volatile private var cachedDictVersion: Int = -1
    @Volatile private var faIndex: LangIndex? = null
    @Volatile private var enIndex: LangIndex? = null
    @Volatile private var userFaCounts: MutableMap<String, Int>? = null
    @Volatile private var userEnCounts: MutableMap<String, Int>? = null
    @Volatile private var faBigrams: Map<String, List<String>>? = null
    @Volatile private var enBigrams: Map<String, List<String>>? = null
    @Volatile private var userFaBigrams: MutableMap<String, MutableMap<String, Int>>? = null
    @Volatile private var userEnBigrams: MutableMap<String, MutableMap<String, Int>>? = null

    fun preloadAsync() {
        executor.execute {
            ensureLoaded("fa")
            ensureLoaded("en")
            ensureBigramsLoaded("fa")
            ensureBigramsLoaded("en")
        }
    }

    /** Syncs in-memory user dictionary cache if SettingsActivity cleared it. */
    private fun syncUserDictVersion() {
        val diskVer = userPrefs.getInt(KEY_DICT_VERSION, 0)
        if (diskVer != cachedDictVersion) {
            userFaCounts = null
            userEnCounts = null
            userFaBigrams = null
            userEnBigrams = null
            cachedDictVersion = diskVer
        }
    }

    /**
     * Context-aware prefix + typo suggestions.
     * Combines prefix frequency, previous-word bigram bonus, and user learning.
     */
    fun suggestAsync(
        rawPrefix: String,
        prevWord: String,
        lang: String,
        onResult: (prefix: String, result: SuggestionResult) -> Unit
    ) {
        val gen = requestGen.incrementAndGet()
        if (rawPrefix.isBlank()) {
            mainHandler.post {
                if (requestGen.get() == gen) onResult(rawPrefix, SuggestionResult(emptyList(), emptyList()))
            }
            return
        }
        executor.execute {
            if (requestGen.get() != gen) return@execute
            syncUserDictVersion()
            val index = ensureLoaded(lang)
            val userMap = ensureUserDict(lang)
            val prevNorm = if (prevWord.isNotBlank()) normalizeKey(prevWord, lang) else ""
            val nextFromBigram = if (prevNorm.isNotEmpty()) {
                val set = LinkedHashMap<String, Int>()
                ensureUserBigrams(lang)[prevNorm]?.forEach { (w, c) -> set[normalizeKey(w, lang)] = 5 + c }
                ensureBigramsLoaded(lang)[prevNorm]?.forEachIndexed { idx, w ->
                    val k = normalizeKey(w, lang)
                    if (!set.containsKey(k)) set[k] = (5 - idx).coerceAtLeast(1)
                }
                set
            } else emptyMap()

            val result = computeSuggestions(rawPrefix, lang, index, userMap, nextFromBigram)
            mainHandler.post {
                if (requestGen.get() == gen) onResult(rawPrefix, result)
            }
        }
    }

    fun predictNextAsync(
        prevWord: String,
        lang: String,
        onResult: (prevWord: String, result: SuggestionResult) -> Unit
    ) {
        val gen = requestGen.incrementAndGet()
        if (prevWord.isBlank()) {
            mainHandler.post {
                if (requestGen.get() == gen) onResult(prevWord, SuggestionResult(emptyList(), emptyList()))
            }
            return
        }
        executor.execute {
            if (requestGen.get() != gen) return@execute
            syncUserDictVersion()
            val normPrev = normalizeKey(prevWord, lang)
            val userMap = ensureUserBigrams(lang)[normPrev]
            val builtIn = ensureBigramsLoaded(lang)[normPrev]

            val scored = LinkedHashMap<String, Pair<Double, Boolean>>(12)
            if (userMap != null) {
                for ((next, count) in userMap) {
                    if (count >= 2 || builtIn?.contains(next) == true) {
                        scored[next] = (10_000.0 + count * 100.0) to true
                    }
                }
            }
            if (builtIn != null) {
                builtIn.forEachIndexed { idx, next ->
                    if (!scored.containsKey(next)) {
                        scored[next] = (1000.0 - idx * 50.0) to false
                    }
                }
            }

            val top = scored.entries.sortedByDescending { it.value.first }.take(3)
            val ordered = orderForStrip(top.map { it.key to it.value.second })
            mainHandler.post {
                if (requestGen.get() == gen) onResult(prevWord, SuggestionResult(ordered.first, ordered.second))
            }
        }
    }

    fun learnWordAsync(rawWord: String, lang: String, allowLearning: Boolean) {
        if (!allowLearning) return
        val clean = rawWord.trim()
        if (clean.length < 2 || clean.length > 32) return
        if (clean.any { it.isDigit() }) return
        executor.execute {
            syncUserDictVersion()
            val map = ensureUserDict(lang)
            val nextCount = (map[clean] ?: 0) + 1
            map[clean] = nextCount
            if (map.size > 1000) {
                val minKey = map.minByOrNull { it.value }?.key
                if (minKey != null) map.remove(minKey)
            }
            saveUserDict(lang, map)
        }
    }

    fun forgetUserWordAsync(word: String, lang: String, onDone: () -> Unit = {}) {
        executor.execute {
            syncUserDictVersion()
            val map = ensureUserDict(lang)
            if (map.remove(word) != null) {
                saveUserDict(lang, map)
            }
            mainHandler.post { onDone() }
        }
    }

    fun learnBigramAsync(prevWord: String, nextWord: String, lang: String, allowLearning: Boolean) {
        if (!allowLearning) return
        val cleanNext = nextWord.trim()
        if (prevWord.isBlank() || cleanNext.length < 2 || cleanNext.length > 32) return
        if (cleanNext.any { it.isDigit() }) return
        val normPrev = normalizeKey(prevWord, lang)
        if (normPrev.isEmpty()) return
        executor.execute {
            syncUserDictVersion()
            val all = ensureUserBigrams(lang)
            val inner = all.getOrPut(normPrev) { mutableMapOf() }
            inner[cleanNext] = (inner[cleanNext] ?: 0) + 1
            if (inner.size > 12) {
                val minKey = inner.minByOrNull { it.value }?.key
                if (minKey != null) inner.remove(minKey)
            }
            if (all.size > 500) {
                val firstKey = all.keys.firstOrNull()
                if (firstKey != null) all.remove(firstKey)
            }
            saveUserBigrams(lang, all)
        }
    }

    fun clearUserDictionary() {
        executor.execute {
            val nextVer = userPrefs.getInt(KEY_DICT_VERSION, 0) + 1
            userFaCounts = mutableMapOf()
            userEnCounts = mutableMapOf()
            userFaBigrams = mutableMapOf()
            userEnBigrams = mutableMapOf()
            cachedDictVersion = nextVer
            userPrefs.edit()
                .clear()
                .putInt(KEY_DICT_VERSION, nextVer)
                .apply()
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun computeSuggestions(
        rawPrefix: String,
        lang: String,
        index: LangIndex,
        userMap: Map<String, Int>,
        bigramBoosts: Map<String, Int>
    ): SuggestionResult {
        val norm = normalizeKey(rawPrefix, lang)
        if (norm.isEmpty()) return SuggestionResult(emptyList(), emptyList())

        val rawHasValidExact = index.exactMap.containsKey(norm)
        val userKnownExact = (userMap[rawPrefix] ?: 0) >= USER_DICT_MIN_COUNT_OOV

        // display -> (score, isUserLearned, isTypoCorrection)
        val scored = HashMap<String, Triple<Double, Boolean, Boolean>>(40)

        fun addCandidate(display: String, score: Double, isUser: Boolean, isCorrection: Boolean) {
            val prev = scored[display]
            if (prev == null || score > prev.first) {
                scored[display] = Triple(score, isUser, isCorrection)
            }
        }

        // 1. User learned words: OOV words require >= 3 occurrences so typos aren't promoted
        for ((word, count) in userMap) {
            val wNorm = normalizeKey(word, lang)
            val inDict = index.exactMap.containsKey(wNorm)
            if (!inDict && count < USER_DICT_MIN_COUNT_OOV) continue
            if (wNorm.startsWith(norm) && word != rawPrefix) {
                val baseFreq = index.exactMap[wNorm]?.freq?.toDouble() ?: 0.0
                val userBoost = count.coerceAtMost(20) * 18_000.0
                addCandidate(applyCase(word, rawPrefix, lang), baseFreq + userBoost, true, false)
            }
        }

        // 2. Exact normalized match (handles ZWNJ "میروم" -> "می‌روم" and apostrophe "wont" -> "won't")
        index.exactMap[norm]?.let { exact ->
            val display = applyCase(exact.display, rawPrefix, lang)
            val contextMult = 1.0 + (bigramBoosts[exact.normKey] ?: 0) * 0.5
            addCandidate(display, (exact.freq.toDouble() + 250_000.0) * contextMult, false, display != rawPrefix)
        }

        // 3. Direct single-deletion & double-letter collapse lookup in exactMap (fixes "سلاام", "helllo")
        if (norm.length >= 3) {
            val collapsed = collapseRepeats(norm)
            if (collapsed != norm) {
                index.exactMap[collapsed]?.let { entry ->
                    val display = applyCase(entry.display, rawPrefix, lang)
                    addCandidate(display, entry.freq.toDouble() * 1.4 + 200_000.0, false, true)
                }
            }
            for (i in norm.indices) {
                val del = norm.removeRange(i, i + 1)
                index.exactMap[del]?.let { entry ->
                    val display = applyCase(entry.display, rawPrefix, lang)
                    addCandidate(display, entry.freq.toDouble() * 0.9 + 120_000.0, false, true)
                }
            }
        }

        // 4. Frequency-ranked prefix lookup (with bigram context weighting)
        val bucket = if (norm.length >= 2) {
            index.byFirst2[norm.substring(0, 2)]
        } else {
            index.byFirst1[norm[0]]
        }
        if (bucket != null) {
            var found = 0
            for (idx in bucket) {
                val entry = index.entries[idx]
                if (entry.normKey.startsWith(norm)) {
                    val display = applyCase(entry.display, rawPrefix, lang)
                    val contextMult = 1.0 + (bigramBoosts[entry.normKey] ?: 0) * 0.5
                    val exactBoost = if (entry.normKey == norm) 100_000.0 else 0.0
                    addCandidate(display, (entry.freq.toDouble() + exactBoost) * contextMult, false, false)
                    found++
                    if (found >= 24) break
                }
            }
        }

        // 5. SymSpell-lite edit-distance-1 typo correction (weighted by neighbor keys)
        if (scored.size < 4 && norm.length >= 3) {
            val candidates = LinkedHashSet<Int>()
            for (i in norm.indices) {
                val del = norm.removeRange(i, i + 1)
                index.deleteIndex[del]?.let { arr ->
                    for (j in arr) {
                        candidates.add(j)
                        if (candidates.size >= 160) break
                    }
                }
                if (candidates.size >= 160) break
            }
            index.deleteIndex[norm]?.let { arr ->
                for (j in arr) {
                    candidates.add(j)
                    if (candidates.size >= 220) break
                }
            }
            for (idx in candidates) {
                val entry = index.entries[idx]
                val distInfo = editDistance1Info(norm, entry.normKey, index.neighbors) ?: continue
                val weight = if (distInfo.isNeighborSubstitution) 0.9 else if (distInfo.isTranspose) 0.75 else 0.45
                val display = applyCase(entry.display, rawPrefix, lang)
                val contextMult = 1.0 + (bigramBoosts[entry.normKey] ?: 0) * 0.4
                addCandidate(display, entry.freq.toDouble() * weight * 0.25 * contextMult, false, true)
            }
        }

        val sorted = scored.entries
            .sortedByDescending { it.value.first }
            .map { Triple(it.key, it.value.second, it.value.third) }

        val topOther = sorted.filter { it.first != rawPrefix }.take(2)
        val rawInList = sorted.firstOrNull { it.first == rawPrefix }

        // Always keep the user's literal typed text accessible in the strip
        val finalList = mutableListOf<Pair<String, Boolean>>()
        val autoCorrectCandidate: String? = if (!rawHasValidExact && !userKnownExact && norm.length >= 3) {
            sorted.firstOrNull { it.third && it.first != rawPrefix }?.first
        } else if (lang == "en" && rawPrefix == "i") {
            "I"
        } else if (index.exactMap[norm]?.display?.contains(KeyboardData.ZWNJ) == true &&
            !rawPrefix.contains(KeyboardData.ZWNJ)
        ) {
            index.exactMap[norm]?.display
        } else null

        if (autoCorrectCandidate != null) {
            // Put best correction in center, typed word on the side so user can keep it
            finalList.add(autoCorrectCandidate to (sorted.firstOrNull { it.first == autoCorrectCandidate }?.second == true))
            finalList.add(rawPrefix to (rawInList?.second == true))
            sorted.firstOrNull { it.first != autoCorrectCandidate && it.first != rawPrefix }?.let {
                finalList.add(it.first to it.second)
            }
        } else {
            val top3 = sorted.take(3).toMutableList()
            if (top3.none { it.first == rawPrefix } && rawPrefix.length >= 2) {
                if (top3.size >= 3) top3[2] = Triple(rawPrefix, false, false)
                else top3.add(Triple(rawPrefix, false, false))
            }
            top3.forEach { finalList.add(it.first to it.second) }
        }

        val ordered = orderForStrip(finalList.take(3))
        return SuggestionResult(ordered.first, ordered.second, autoCorrectCandidate)
    }

    private fun orderForStrip(items: List<Pair<String, Boolean>>): Pair<List<String>, List<Boolean>> {
        val arranged = when (items.size) {
            0 -> emptyList()
            1 -> listOf(items[0])
            2 -> listOf(items[1], items[0])
            else -> listOf(items[1], items[0], items[2])
        }
        return arranged.map { it.first } to arranged.map { it.second }
    }

    private fun applyCase(suggestion: String, rawPrefix: String, lang: String): String {
        if (lang != "en") return suggestion
        if (suggestion == "i") return "I"
        if (suggestion.startsWith("i'")) return "I" + suggestion.substring(1)
        if (rawPrefix.length >= 2 && rawPrefix.all { !it.isLetter() || it.isUpperCase() }) {
            return suggestion.uppercase()
        }
        if (rawPrefix.firstOrNull()?.isUpperCase() == true) {
            return suggestion.replaceFirstChar { it.uppercaseChar() }
        }
        return suggestion
    }

    private fun collapseRepeats(s: String): String {
        if (s.length < 3) return s
        val sb = StringBuilder(s.length)
        var prev = '\u0000'
        for (ch in s) {
            if (ch != prev) {
                sb.append(ch)
                prev = ch
            }
        }
        return sb.toString()
    }

    private data class Edit1Info(val isNeighborSubstitution: Boolean, val isTranspose: Boolean)

    private fun editDistance1Info(a: String, b: String, neighbors: Map<Char, Set<Char>>): Edit1Info? {
        val la = a.length
        val lb = b.length
        if (kotlin.math.abs(la - lb) > 1 || a == b) return null
        if (la == lb) {
            var diffs = 0
            var first = -1
            var second = -1
            for (i in 0 until la) {
                if (a[i] != b[i]) {
                    diffs++
                    if (diffs == 1) first = i
                    else if (diffs == 2) second = i
                    else return null
                }
            }
            if (diffs == 1) {
                val isNbr = neighbors[a[first]]?.contains(b[first]) == true ||
                    neighbors[b[first]]?.contains(a[first]) == true
                return Edit1Info(isNeighborSubstitution = isNbr, isTranspose = false)
            }
            if (diffs == 2 && second == first + 1 && a[first] == b[second] && a[second] == b[first]) {
                return Edit1Info(isNeighborSubstitution = false, isTranspose = true)
            }
            return null
        }
        val shorter = if (la < lb) a else b
        val longer = if (la < lb) b else a
        var i = 0
        var j = 0
        var skipped = false
        while (i < shorter.length && j < longer.length) {
            if (shorter[i] == longer[j]) {
                i++
                j++
            } else if (!skipped) {
                skipped = true
                j++
            } else return null
        }
        return Edit1Info(isNeighborSubstitution = false, isTranspose = false)
    }

    private fun ensureLoaded(lang: String): LangIndex {
        if (lang == "fa") {
            faIndex?.let { return it }
            val loaded = loadAssetIndex("fa_words.tsv", "fa", KeyboardData.faNeighbors)
            faIndex = loaded
            return loaded
        } else {
            enIndex?.let { return it }
            val loaded = loadAssetIndex("en_words.tsv", "en", KeyboardData.enNeighbors)
            enIndex = loaded
            return loaded
        }
    }

    private fun loadAssetIndex(assetName: String, lang: String, neighbors: Map<Char, Set<Char>>): LangIndex {
        val entries = ArrayList<WordEntry>(48_000)
        val exactMap = HashMap<String, WordEntry>(48_000)
        val f1 = HashMap<Char, MutableList<Int>>(64)
        val f2 = HashMap<String, MutableList<Int>>(2048)
        val delMap = HashMap<String, MutableList<Int>>(64_000)

        try {
            context.assets.open(assetName).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8), 32 * 1024).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        val tab = line.indexOf('\t')
                        if (tab <= 0) continue
                        val word = line.substring(0, tab)
                        val freq = line.substring(tab + 1).toLongOrNull() ?: continue
                        val norm = normalizeKey(word, lang)
                        if (norm.isEmpty()) continue
                        val idx = entries.size
                        val entry = WordEntry(word, norm, freq)
                        entries.add(entry)
                        val existing = exactMap[norm]
                        if (existing == null ||
                            (lang == "fa" && word.contains(KeyboardData.ZWNJ) && !existing.display.contains(KeyboardData.ZWNJ)) ||
                            (lang == "en" && word.contains('\'') && !existing.display.contains('\''))
                        ) {
                            exactMap[norm] = entry
                        }
                        f1.getOrPut(norm[0]) { ArrayList() }.add(idx)
                        if (norm.length >= 2) {
                            f2.getOrPut(norm.substring(0, 2)) { ArrayList() }.add(idx)
                        }
                        if (idx < 20_000 && norm.length in 3..14) {
                            for (pos in norm.indices) {
                                val del = norm.removeRange(pos, pos + 1)
                                val list = delMap.getOrPut(del) { ArrayList(2) }
                                if (list.size < 8) list.add(idx)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        return LangIndex(
            entries = entries,
            byFirst2 = f2.mapValues { it.value.toIntArray() },
            byFirst1 = f1.mapValues { it.value.toIntArray() },
            exactMap = exactMap,
            deleteIndex = delMap.mapValues { it.value.toIntArray() },
            neighbors = neighbors
        )
    }

    private fun ensureBigramsLoaded(lang: String): Map<String, List<String>> {
        if (lang == "fa") {
            faBigrams?.let { return it }
            val loaded = loadAssetBigrams("fa_bigrams.tsv", "fa")
            faBigrams = loaded
            return loaded
        } else {
            enBigrams?.let { return it }
            val loaded = loadAssetBigrams("en_bigrams.tsv", "en")
            enBigrams = loaded
            return loaded
        }
    }

    private fun loadAssetBigrams(assetName: String, lang: String): Map<String, List<String>> {
        val map = HashMap<String, List<String>>(256)
        try {
            context.assets.open(assetName).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        val tab = line.indexOf('\t')
                        if (tab <= 0) continue
                        val prev = normalizeKey(line.substring(0, tab), lang)
                        val nexts = line.substring(tab + 1).split(',').map { it.trim() }.filter { it.isNotEmpty() }
                        if (prev.isNotEmpty() && nexts.isNotEmpty()) map[prev] = nexts
                    }
                }
            }
        } catch (_: Exception) {
        }
        return map
    }

    private fun ensureUserDict(lang: String): MutableMap<String, Int> {
        return if (lang == "fa") {
            userFaCounts ?: loadUserDict(KEY_USER_FA).also { userFaCounts = it }
        } else {
            userEnCounts ?: loadUserDict(KEY_USER_EN).also { userEnCounts = it }
        }
    }

    private fun loadUserDict(key: String): MutableMap<String, Int> {
        val raw = userPrefs.getString(key, null) ?: return mutableMapOf()
        return try {
            val obj = JSONObject(raw)
            mutableMapOf<String, Int>().apply {
                val it = obj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    put(k, obj.optInt(k, 1))
                }
            }
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun saveUserDict(lang: String, map: Map<String, Int>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        val key = if (lang == "fa") KEY_USER_FA else KEY_USER_EN
        userPrefs.edit().putString(key, obj.toString()).apply()
    }

    private fun ensureUserBigrams(lang: String): MutableMap<String, MutableMap<String, Int>> {
        return if (lang == "fa") {
            userFaBigrams ?: loadUserBigrams(KEY_USER_FA_BI).also { userFaBigrams = it }
        } else {
            userEnBigrams ?: loadUserBigrams(KEY_USER_EN_BI).also { userEnBigrams = it }
        }
    }

    private fun loadUserBigrams(key: String): MutableMap<String, MutableMap<String, Int>> {
        val raw = userPrefs.getString(key, null) ?: return mutableMapOf()
        return try {
            val root = JSONObject(raw)
            mutableMapOf<String, MutableMap<String, Int>>().apply {
                val keys = root.keys()
                while (keys.hasNext()) {
                    val prev = keys.next()
                    val innerObj = root.optJSONObject(prev) ?: continue
                    val inner = mutableMapOf<String, Int>()
                    val iKeys = innerObj.keys()
                    while (iKeys.hasNext()) {
                        val nxt = iKeys.next()
                        inner[nxt] = innerObj.optInt(nxt, 1)
                    }
                    if (inner.isNotEmpty()) put(prev, inner)
                }
            }
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun saveUserBigrams(lang: String, data: Map<String, Map<String, Int>>) {
        val root = JSONObject()
        for ((prev, inner) in data) {
            val innerObj = JSONObject()
            for ((nxt, cnt) in inner) innerObj.put(nxt, cnt)
            root.put(prev, innerObj)
        }
        val key = if (lang == "fa") KEY_USER_FA_BI else KEY_USER_EN_BI
        userPrefs.edit().putString(key, root.toString()).apply()
    }

    private fun normalizeKey(input: String, lang: String): String {
        val sb = StringBuilder(input.length)
        for (raw in input) {
            val mapped = when (raw) {
                '\u064A', '\u0649', '\u06D0' -> '\u06CC'
                '\u0643' -> '\u06A9'
                '\u0629' -> '\u0647'
                '\u0640', '\u200C', '\u200B', '\u200E', '\u200F' -> continue
                in '\u064B'..'\u065F', '\u0670' -> continue
                '\'' -> if (lang == "en") continue else raw
                else -> raw
            }
            sb.append(if (lang == "en") mapped.lowercaseChar() else mapped)
        }
        return sb.toString()
    }

    companion object {
        const val USER_DICT_PREFS = "tinyasr_user_dict"
        const val KEY_DICT_VERSION = "user_dict_version"
        private const val KEY_USER_FA = "user_fa"
        private const val KEY_USER_EN = "user_en"
        private const val KEY_USER_FA_BI = "user_fa_bi"
        private const val KEY_USER_EN_BI = "user_en_bi"
        private const val USER_DICT_MIN_COUNT_OOV = 3
    }
}
