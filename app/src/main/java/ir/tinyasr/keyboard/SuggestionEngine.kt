package ir.tinyasr.keyboard

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline Persian & English frequency-based suggestion engine powered by
 * cleaned FrequencyWords (CC BY-SA 4.0) dictionaries in assets/.
 *
 * Features:
 * - Runs completely off the main thread with generation-stamped cancellation.
 * - Frequency-ranked prefix search using normalized 2-char prefix buckets.
 * - Persian normalization (Arabic ي/ك/ة -> ی/ک/ه, strips harakat & ZWNJ for matching
 *   so typing "میروم" surfaces "می‌روم").
 * - SymSpell-style edit-distance-1 typo correction weighted by keyboard neighbor proximity.
 * - Local user word frequency learning (strictly bypassed in password & incognito fields).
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

    @Volatile
    private var faIndex: LangIndex? = null

    @Volatile
    private var enIndex: LangIndex? = null

    @Volatile
    private var userFaCounts: MutableMap<String, Int>? = null

    @Volatile
    private var userEnCounts: MutableMap<String, Int>? = null

    @Volatile
    private var faBigrams: Map<String, List<String>>? = null

    @Volatile
    private var enBigrams: Map<String, List<String>>? = null

    @Volatile
    private var userFaBigrams: MutableMap<String, MutableMap<String, Int>>? = null

    @Volatile
    private var userEnBigrams: MutableMap<String, MutableMap<String, Int>>? = null

    fun preloadAsync() {
        executor.execute {
            ensureLoaded("fa")
            ensureLoaded("en")
            ensureBigramsLoaded("fa")
            ensureBigramsLoaded("en")
        }
    }

    /**
     * Requests up to 3 suggestions ordered for the minimal center-emphasized strip:
     * [suggestion2, suggestion1 (best/center), suggestion3].
     */
    fun suggestAsync(
        rawPrefix: String,
        lang: String,
        onResult: (prefix: String, orderedSuggestions: List<String>) -> Unit
    ) {
        val gen = requestGen.incrementAndGet()
        if (rawPrefix.isBlank()) {
            mainHandler.post {
                if (requestGen.get() == gen) onResult(rawPrefix, emptyList())
            }
            return
        }
        executor.execute {
            if (requestGen.get() != gen) return@execute
            val index = ensureLoaded(lang)
            val userMap = ensureUserDict(lang)
            val ranked = computeSuggestions(rawPrefix, lang, index, userMap)
            val ordered = when (ranked.size) {
                0 -> emptyList()
                1 -> listOf(ranked[0])
                2 -> listOf(ranked[1], ranked[0])
                else -> listOf(ranked[1], ranked[0], ranked[2])
            }
            mainHandler.post {
                if (requestGen.get() == gen) {
                    onResult(rawPrefix, ordered)
                }
            }
        }
    }

    /**
     * Predicts up to 3 likely next words following [prevWord] using bundled
     * and locally learned bigrams. Ordered for the center-emphasized strip:
     * [next2, next1 (best/center), next3].
     */
    fun predictNextAsync(
        prevWord: String,
        lang: String,
        onResult: (prevWord: String, orderedSuggestions: List<String>) -> Unit
    ) {
        val gen = requestGen.incrementAndGet()
        if (prevWord.isBlank()) {
            mainHandler.post {
                if (requestGen.get() == gen) onResult(prevWord, emptyList())
            }
            return
        }
        executor.execute {
            if (requestGen.get() != gen) return@execute
            val normPrev = normalizeKey(prevWord, lang)
            val userMap = ensureUserBigrams(lang)[normPrev]
            val builtIn = ensureBigramsLoaded(lang)[normPrev]

            val scored = LinkedHashMap<String, Double>(12)
            // User-learned bigrams take top priority
            if (userMap != null) {
                for ((next, count) in userMap) {
                    scored[next] = 1_000_000.0 + count * 100.0
                }
            }
            // Bundled bigrams follow in curated priority order
            if (builtIn != null) {
                builtIn.forEachIndexed { idx, next ->
                    if (!scored.containsKey(next)) {
                        scored[next] = (1000 - idx * 50).toDouble()
                    }
                }
            }

            val ranked = scored.entries
                .sortedByDescending { it.value }
                .take(3)
                .map { it.key }
            val ordered = when (ranked.size) {
                0 -> emptyList()
                1 -> listOf(ranked[0])
                2 -> listOf(ranked[1], ranked[0])
                else -> listOf(ranked[1], ranked[0], ranked[2])
            }
            mainHandler.post {
                if (requestGen.get() == gen) onResult(prevWord, ordered)
            }
        }
    }

    /** Learns a local (prevWord -> nextWord) bigram unless [allowLearning] is false. */
    fun learnBigramAsync(prevWord: String, nextWord: String, lang: String, allowLearning: Boolean) {
        if (!allowLearning) return
        val cleanNext = nextWord.trim()
        if (prevWord.isBlank() || cleanNext.length < 2 || cleanNext.length > 32) return
        if (cleanNext.any { it.isDigit() }) return
        val normPrev = normalizeKey(prevWord, lang)
        if (normPrev.isEmpty()) return
        executor.execute {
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

    /** Learns a committed word locally unless [allowLearning] is false (password/incognito). */
    fun learnWordAsync(rawWord: String, lang: String, allowLearning: Boolean) {
        if (!allowLearning) return
        val clean = rawWord.trim()
        if (clean.length < 2 || clean.length > 32) return
        if (clean.any { it.isDigit() }) return
        executor.execute {
            val map = ensureUserDict(lang)
            val nextCount = (map[clean] ?: 0) + 1
            map[clean] = nextCount
            // Keep store bounded to 1000 personal words
            if (map.size > 1000) {
                val minKey = map.minByOrNull { it.value }?.key
                if (minKey != null) map.remove(minKey)
            }
            saveUserDict(lang, map)
        }
    }

    fun clearUserDictionary() {
        executor.execute {
            userFaCounts = mutableMapOf()
            userEnCounts = mutableMapOf()
            userFaBigrams = mutableMapOf()
            userEnBigrams = mutableMapOf()
            userPrefs.edit().clear().apply()
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun computeSuggestions(
        rawPrefix: String,
        lang: String,
        index: LangIndex,
        userMap: Map<String, Int>
    ): List<String> {
        val norm = normalizeKey(rawPrefix, lang)
        if (norm.isEmpty()) return emptyList()

        val scored = HashMap<String, Double>(32)

        fun addCandidate(display: String, baseScore: Double) {
            val prev = scored[display]
            if (prev == null || baseScore > prev) {
                scored[display] = baseScore
            }
        }

        // 1. User learned words (high priority boost)
        for ((word, count) in userMap) {
            val wNorm = normalizeKey(word, lang)
            if (wNorm.startsWith(norm) && word != rawPrefix) {
                addCandidate(word, 1_000_000_000.0 + count * 100_000.0)
            }
        }

        // 2. Exact normalized match with ZWNJ improvement (e.g., "میروم" -> "می‌روم")
        val exact = index.exactMap[norm]
        if (exact != null && exact.display != rawPrefix) {
            addCandidate(exact.display, 500_000_000.0 + exact.freq.toDouble())
        }

        // 3. Frequency-ranked prefix lookup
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
                    if (entry.display != rawPrefix) {
                        val isExact = entry.normKey == norm
                        val boost = if (isExact) 500_000_000.0 else 0.0
                        addCandidate(entry.display, boost + entry.freq.toDouble())
                    }
                    found++
                    if (found >= 12) break
                }
            }
        }

        // 4. SymSpell-lite edit-distance-1 typo correction (when prefix results are scarce)
        if (scored.size < 3 && norm.length >= 3) {
            val candidates = LinkedHashSet<Int>()
            // Deletes of query (matches words with 1 missing/extra char or substitution)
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
            // Direct lookup of query as a delete of a dictionary word (1 missing char)
            index.deleteIndex[norm]?.let { arr ->
                for (j in arr) {
                    candidates.add(j)
                    if (candidates.size >= 220) break
                }
            }

            for (idx in candidates) {
                val entry = index.entries[idx]
                if (entry.display == rawPrefix) continue
                val distInfo = editDistance1Info(norm, entry.normKey, index.neighbors) ?: continue
                // Weight substitutions on adjacent keyboard keys higher than random edits
                val proximityWeight = if (distInfo.isNeighborSubstitution) 0.85 else if (distInfo.isTranspose) 0.7 else 0.45
                val score = entry.freq.toDouble() * proximityWeight * 0.1
                addCandidate(entry.display, score)
            }
        }

        return scored.entries
            .sortedByDescending { it.value }
            .take(3)
            .map { it.key }
    }

    private data class Edit1Info(val isNeighborSubstitution: Boolean, val isTranspose: Boolean)

    private fun editDistance1Info(
        a: String,
        b: String,
        neighbors: Map<Char, Set<Char>>
    ): Edit1Info? {
        val la = a.length
        val lb = b.length
        if (kotlin.math.abs(la - lb) > 1) return null
        if (a == b) return null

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

        // Insertion or deletion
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
            } else {
                return null
            }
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

    private fun loadAssetIndex(
        assetName: String,
        lang: String,
        neighbors: Map<Char, Set<Char>>
    ): LangIndex {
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
                        if (!exactMap.containsKey(norm) || (word.contains(KeyboardData.ZWNJ) && !exactMap[norm]!!.display.contains(KeyboardData.ZWNJ))) {
                            exactMap[norm] = entry
                        }
                        f1.getOrPut(norm[0]) { ArrayList() }.add(idx)
                        if (norm.length >= 2) {
                            f2.getOrPut(norm.substring(0, 2)) { ArrayList() }.add(idx)
                        }
                        // Build SymSpell delete index for top 18k words (fast & compact RAM)
                        if (idx < 18_000 && norm.length in 3..14) {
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

    private fun ensureUserDict(lang: String): MutableMap<String, Int> {
        if (lang == "fa") {
            userFaCounts?.let { return it }
            val loaded = loadUserDict(KEY_USER_FA)
            userFaCounts = loaded
            return loaded
        } else {
            userEnCounts?.let { return it }
            val loaded = loadUserDict(KEY_USER_EN)
            userEnCounts = loaded
            return loaded
        }
    }

    private fun loadUserDict(key: String): MutableMap<String, Int> {
        val raw = userPrefs.getString(key, null) ?: return mutableMapOf()
        return try {
            val obj = JSONObject(raw)
            val map = mutableMapOf<String, Int>()
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                map[k] = obj.optInt(k, 1)
            }
            map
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

    private fun normalizeKey(input: String, lang: String): String {
        val sb = StringBuilder(input.length)
        for (raw in input) {
            val mapped = when (raw) {
                '\u064A', '\u0649', '\u06D0' -> '\u06CC' // Arabic Yeh -> Persian ی
                '\u0643' -> '\u06A9'                     // Arabic Kaf -> Persian ک
                '\u0629' -> '\u0647'                     // Teh Marbuta -> ه
                '\u0640', '\u200C', '\u200B', '\u200E', '\u200F' -> continue // Strip ZWNJ/tatweel for matching
                in '\u064B'..'\u065F', '\u0670' -> continue // Harakat
                else -> raw
            }
            sb.append(if (lang == "en") mapped.lowercaseChar() else mapped)
        }
        return sb.toString()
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
                        val tab = line.indexOf('	')
                        if (tab <= 0) continue
                        val prev = normalizeKey(line.substring(0, tab), lang)
                        val nexts = line.substring(tab + 1).split(',').map { it.trim() }.filter { it.isNotEmpty() }
                        if (prev.isNotEmpty() && nexts.isNotEmpty()) {
                            map[prev] = nexts
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return map
    }

    private fun ensureUserBigrams(lang: String): MutableMap<String, MutableMap<String, Int>> {
        if (lang == "fa") {
            userFaBigrams?.let { return it }
            val loaded = loadUserBigrams(KEY_USER_FA_BI)
            userFaBigrams = loaded
            return loaded
        } else {
            userEnBigrams?.let { return it }
            val loaded = loadUserBigrams(KEY_USER_EN_BI)
            userEnBigrams = loaded
            return loaded
        }
    }

    private fun loadUserBigrams(key: String): MutableMap<String, MutableMap<String, Int>> {
        val raw = userPrefs.getString(key, null) ?: return mutableMapOf()
        return try {
            val root = JSONObject(raw)
            val result = mutableMapOf<String, MutableMap<String, Int>>()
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
                if (inner.isNotEmpty()) result[prev] = inner
            }
            result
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

    companion object {
        private const val USER_DICT_PREFS = "tinyasr_user_dict"
        private const val KEY_USER_FA = "user_fa"
        private const val KEY_USER_EN = "user_en"
        private const val KEY_USER_FA_BI = "user_fa_bi"
        private const val KEY_USER_EN_BI = "user_en_bi"
    }
}
