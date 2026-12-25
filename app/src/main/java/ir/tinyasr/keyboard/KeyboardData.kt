package ir.tinyasr.keyboard

import android.graphics.Color
import kotlin.math.pow
import kotlin.math.roundToInt

/** A single character key with optional long-press alternate character. */
data class KeySpec(val main: String, val alt: String? = null)

/** High-contrast color palette for the minimal keyboard. */
data class ThemeColors(
    val bg: Int,
    val bar: Int,
    val key: Int,
    val keyInk: Int,
    val special: Int,
    val specialInk: Int,
    val hintInk: Int,
    val divider: Int,
    val accent: Int,
    val accentInk: Int,
    val danger: Int,
    val dangerBg: Int,
    val dangerInk: Int
)

data class EmojiCategory(
    val nameFa: String,
    val icon: String,
    val items: List<String>
)

object KeyboardData {

    const val ZWNJ = "\u200C"

    val lightTheme = ThemeColors(
        bg = Color.parseColor("#ECEEF1"),
        bar = Color.parseColor("#E2E5E9"),
        key = Color.parseColor("#FFFFFF"),
        keyInk = Color.parseColor("#1B1C1E"),
        special = Color.parseColor("#D5DAE2"),
        specialInk = Color.parseColor("#1B1C1E"),
        hintInk = Color.parseColor("#5F6368"),
        divider = Color.parseColor("#C7CDD6"),
        accent = Color.parseColor("#1D72B8"),
        accentInk = Color.WHITE,
        danger = Color.parseColor("#D93025"),
        dangerBg = Color.parseColor("#FCE8E6"),
        dangerInk = Color.parseColor("#A50E0E")
    )

    val darkTheme = ThemeColors(
        bg = Color.parseColor("#121417"),
        bar = Color.parseColor("#1B1F24"),
        key = Color.parseColor("#23282E"),
        keyInk = Color.parseColor("#F1F3F5"),
        special = Color.parseColor("#2F3640"),
        specialInk = Color.parseColor("#E4E7EB"),
        hintInk = Color.parseColor("#9AA0A6"),
        divider = Color.parseColor("#38404B"),
        accent = Color.parseColor("#2AABEE"),
        accentInk = Color.parseColor("#0B1620"),
        danger = Color.parseColor("#EF4444"),
        dangerBg = Color.parseColor("#3B1C1C"),
        dangerInk = Color.parseColor("#FCA5A5")
    )

    val faNumbers: List<String> = listOf("۱", "۲", "۳", "۴", "۵", "۶", "۷", "۸", "۹", "۰")
    val enNumbers: List<String> = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

    val faLetters: List<List<KeySpec>> = listOf(
        listOf(
            KeySpec("ض"), KeySpec("ص"), KeySpec("ث"), KeySpec("ق"), KeySpec("ف"),
            KeySpec("غ"), KeySpec("ع"), KeySpec("ه", "ة"), KeySpec("خ"), KeySpec("ح"), KeySpec("ج")
        ),
        listOf(
            KeySpec("ش"), KeySpec("س"), KeySpec("ی", "ئ"), KeySpec("ب"), KeySpec("ل"),
            KeySpec("ا", "آ"), KeySpec("ت"), KeySpec("ن"), KeySpec("م"), KeySpec("ک", "ك"), KeySpec("گ")
        ),
        listOf(
            KeySpec("ظ"), KeySpec("ط"), KeySpec("ژ"), KeySpec("ز"), KeySpec("ر"),
            KeySpec("ذ"), KeySpec("د"), KeySpec("پ"), KeySpec("و", "ؤ"), KeySpec("چ")
        )
    )

    val enLetters: List<List<KeySpec>> = listOf(
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p").map { KeySpec(it) },
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l").map { KeySpec(it) },
        listOf("z", "x", "c", "v", "b", "n", "m").map { KeySpec(it) }
    )

    // Persian symbols matching the reference layout (3 rows + bottom row = 4 rows total)
    val faSymbols: List<List<String>> = listOf(
        faNumbers,
        listOf("@", "#", "﷼", "_", "&", "-", "+", "(", ")", ","),
        listOf("/", "«", "»", ":", "؛", "!", "؟")
    )

    // Secondary Persian symbols page opened via =\<
    val faSymbolsMore: List<List<String>> = listOf(
        faNumbers,
        listOf("~", "`", "|", "•", "٪", "×", "÷", "\"", "'", "*"),
        listOf("=", "<", ">", "\\", "[", "]", "ـ", "\u064B", "\u0651")
    )

    // English symbols matched to the same compact 4-row structure
    val enSymbols: List<List<String>> = listOf(
        enNumbers,
        listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/"),
        listOf("*", "\"", "'", ":", ";", "!", "?")
    )

    val enSymbolsMore: List<List<String>> = listOf(
        enNumbers,
        listOf("~", "`", "|", "•", "%", "^", "=", "{", "}", "\\"),
        listOf("<", ">", "[", "]", "×", "÷", "°")
    )

    /** Spatial neighbor map for weighting SymSpell typo corrections. */
    val faNeighbors: Map<Char, Set<Char>> by lazy { buildNeighborMap(faLetters) }
    val enNeighbors: Map<Char, Set<Char>> by lazy { buildNeighborMap(enLetters) }

    private fun buildNeighborMap(rows: List<List<KeySpec>>): Map<Char, Set<Char>> {
        val map = mutableMapOf<Char, MutableSet<Char>>()
        for (r in rows.indices) {
            val row = rows[r]
            for (c in row.indices) {
                val ch = row[c].main[0]
                val set = map.getOrPut(ch) { mutableSetOf() }
                for (dr in -1..1) {
                    val nr = r + dr
                    if (nr !in rows.indices) continue
                    for (dc in -1..1) {
                        if (dr == 0 && dc == 0) continue
                        val nc = c + dc
                        if (nc in rows[nr].indices) {
                            set.add(rows[nr][nc].main[0])
                        }
                    }
                }
            }
        }
        return map
    }

    val emojiCategories: List<EmojiCategory> = listOf(
        EmojiCategory(
            nameFa = "صورتک‌ها",
            icon = "😀",
            items = listOf(
                "😀", "😁", "😂", "🤣", "😊", "😍", "😘", "😎", "🤩", "😋", "😜", "🤪",
                "😴", "🤔", "🤨", "😐", "🙄", "😏", "😌", "😔", "😪", "🤤", "😷", "🤒",
                "🤕", "🥳", "😇", "🤠", "🥺", "😢", "😭", "😱", "😡", "🥵", "🥶", "🤯",
                "😳", "🥴", "🤢", "🤮", "😈", "👻", "💀", "🤡", "👽", "🤖", "🎃"
            )
        ),
        EmojiCategory(
            nameFa = "دست‌ها",
            icon = "👍",
            items = listOf(
                "👍", "👎", "👏", "🙌", "🙏", "🤝", "✌️", "🤞", "🤟", "🤘", "👌", "🤌",
                "🤏", "👈", "👉", "👆", "👇", "☝️", "✋", "🤚", "🖐️", "🖖", "👋", "🤙",
                "💪", "🫶", "❤️‍🔥", "✍️", "💅", "🤳", "🫰", "🫵"
            )
        ),
        EmojiCategory(
            nameFa = "قلب‌ها",
            icon = "❤️",
            items = listOf(
                "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "🤎", "💔", "❣️", "💕",
                "💞", "💓", "💗", "💖", "💘", "💝", "💟", "♥️", "❤️‍🩹", "❤️‍🔥", "💌", "💋",
                "🌹", "🌸", "🌺", "🌻", "🌼", "🌷", "🪷"
            )
        ),
        EmojiCategory(
            nameFa = "حیوانات",
            icon = "🐶",
            items = listOf(
                "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼", "🐨", "🐯", "🦁", "🐮",
                "🐷", "🐸", "🐵", "🙈", "🙉", "🙊", "🐔", "🐧", "🐦", "🦆", "🦅", "🦉",
                "🦇", "🐺", "🐗", "🐴", "🦄", "🐝", "🦋", "🐌", "🐞", "🐢", "🐍", "🐙",
                "🦀", "🐠", "🐳", "🐬"
            )
        ),
        EmojiCategory(
            nameFa = "غذا",
            icon = "🍕",
            items = listOf(
                "🍎", "🍐", "🍊", "🍋", "🍉", "🍇", "🍓", "🫐", "🍒", "🍑", "🥭", "🍍",
                "🥥", "🥝", "🍅", "🥑", "🍆", "🥔", "🥕", "🌽", "🌶️", "🥒", "🥦", "🧄",
                "🧅", "🍞", "🥐", "🥖", "🧀", "🥚", "🍳", "🥞", "🧇", "🥓", "🍔", "🍟",
                "🍕", "🌭", "🥪", "🌮", "🌯", "🥗", "🍿", "🧂", "🍩", "🍪", "🎂", "🍰",
                "🧁", "🍫", "🍬", "☕", "🍵", "🧃", "🥤"
            )
        ),
        EmojiCategory(
            nameFa = "اشیا",
            icon = "⚽",
            items = listOf(
                "⚽", "🏀", "🏈", "⚾", "🎾", "🏐", "🎱", "🏓", "🏸", "🥅", "🎯", "🎮",
                "🎲", "🎸", "🎺", "🎻", "🥁", "🎤", "🎧", "📱", "💻", "⌨️", "📷", "📺",
                "⏰", "⌚", "💡", "🔦", "🕯️", "📚", "📖", "✏️", "📝", "📌", "✂️", "🔑",
                "🔒", "🎁", "🎈", "🎉", "🎊", "🏆", "🥇", "🚗", "🚕", "🚌", "🚲", "✈️",
                "🚀", "⛵", "🏠", "🏢", "🌍", "🌙", "⭐", "☀️", "🌈", "☁️", "❄️", "🔥",
                "💧", "⚡"
            )
        )
    )

    fun relativeLuminance(color: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(Color.red(color)) +
            0.7152 * channel(Color.green(color)) +
            0.0722 * channel(Color.blue(color))
    }

    fun inkFor(bgColor: Int): Int =
        if (relativeLuminance(bgColor) > 0.35) Color.parseColor("#1B1C1E") else Color.WHITE

    fun blend(colorA: Int, colorB: Int, ratioB: Float): Int {
        val rB = ratioB.coerceIn(0f, 1f)
        val rA = 1f - rB
        return Color.rgb(
            (Color.red(colorA) * rA + Color.red(colorB) * rB).roundToInt(),
            (Color.green(colorA) * rA + Color.green(colorB) * rB).roundToInt(),
            (Color.blue(colorA) * rA + Color.blue(colorB) * rB).roundToInt()
        )
    }

    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
