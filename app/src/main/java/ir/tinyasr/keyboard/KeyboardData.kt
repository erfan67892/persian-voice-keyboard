package ir.tinyasr.keyboard

import android.graphics.Color
import kotlin.math.pow
import kotlin.math.roundToInt

/** A single character key with optional long-press/shift alternate character. */
data class KeySpec(val main: String, val alt: String? = null)

/** Resolved color set for rendering the keyboard. */
data class ThemeColors(
    val bg: Int,
    val key: Int,
    val special: Int,
    val accent: Int
)

/** Preset theme pair with light and dark variants matching Gboard_Keyboard_Fa_En.html. */
data class KbThemePreset(
    val id: String,
    val nameFa: String,
    val light: ThemeColors,
    val dark: ThemeColors
)

data class EmojiCategory(
    val nameFa: String,
    val icon: String,
    val items: List<String>
)

object KeyboardData {

    val faNumbers: List<String> = listOf("۱", "۲", "۳", "۴", "۵", "۶", "۷", "۸", "۹", "۰")

    // Visual left-to-right order exactly as the reference screenshot.
    val faLetters: List<List<KeySpec>> = listOf(
        listOf(
            KeySpec("ض"), KeySpec("ص"), KeySpec("ث"), KeySpec("ق"), KeySpec("ف"),
            KeySpec("غ"), KeySpec("ع"), KeySpec("ه", "ة"), KeySpec("خ"), KeySpec("ح"), KeySpec("ج")
        ),
        listOf(
            KeySpec("ش"), KeySpec("س"), KeySpec("ی", "ئ"), KeySpec("ب"), KeySpec("ل"),
            KeySpec("ا", "آ"), KeySpec("ت"), KeySpec("ن"), KeySpec("م"), KeySpec("ک"), KeySpec("گ")
        ),
        listOf(
            KeySpec("ظ"), KeySpec("ط"), KeySpec("ژ"), KeySpec("ز"), KeySpec("ر"),
            KeySpec("ذ"), KeySpec("د"), KeySpec("پ"), KeySpec("و", "ؤ"), KeySpec("چ")
        )
    )

    val enNumbers: List<String> = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

    val enLetters: List<List<KeySpec>> = listOf(
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p").map { KeySpec(it) },
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l").map { KeySpec(it) },
        listOf("z", "x", "c", "v", "b", "n", "m").map { KeySpec(it) }
    )

    val faSymbols: List<List<String>> = listOf(
        listOf("-", "/", ":", "؛", "(", ")", "٪", "&", "@", "\""),
        listOf(".", "،", "؟", "!", "'", "«", "»", "ـ", "#", "*"),
        listOf("\u0670", "\u0651", "\u064B", "\u064F", "\u0650", "\u064E", "\u0652")
    )

    val enSymbols: List<List<String>> = listOf(
        listOf("-", "/", ":", ";", "(", ")", "$", "&", "@", "\""),
        listOf(".", ",", "?", "!", "'", "*", "+", "=", "[", "]"),
        listOf("#", "~", "`", "|", "\\", "<", ">")
    )

    val faDefaults: List<String> = listOf("سلام", "ممنون", "لطفاً")
    val enDefaults: List<String> = listOf("Hello", "Thanks", "Please")

    val faWords: List<String> = listOf(
        "سلام", "ممنون", "لطفا", "لطفاً", "خداحافظ", "صبح", "بخیر", "شب", "بخیر",
        "خوبی", "خوبم", "چطوری", "امروز", "فردا", "دیروز", "الان", "بعدا", "بعداً",
        "حتما", "حتماً", "شاید", "بله", "نه", "آره", "باشه", "چشم", "قربانت",
        "دوست", "دارم", "دلتنگم", "تبریک", "تولد", "مبارک", "موفق", "باشی", "خسته",
        "نباشی", "نوش", "جان", "بفرمایید", "ببخشید", "معذرت", "میخوام", "می‌خوام",
        "نمی‌خوام", "می‌تونم", "نمی‌تونم", "میرم", "می‌رم", "میام", "می‌آیم",
        "رسیدم", "کجایی", "خونه", "خانه", "کار", "دانشگاه", "مدرسه", "کتاب", "غذا",
        "چای", "قهوه", "آب", "هوا", "بارون", "باران", "برف", "آفتاب", "زیبا", "قشنگ",
        "عالی", "فوق‌العاده", "بد", "نیست", "خیلی", "کم", "زیاد", "همیشه", "هرگز",
        "گاهی", "وقت", "زمان", "ساعت", "دقیقه", "هفته", "ماه", "سال", "شنبه",
        "یکشنبه", "دوشنبه", "سه‌شنبه", "چهارشنبه", "پنجشنبه", "جمعه", "تهران",
        "ایران", "فارسی", "انگلیسی", "پیام", "زنگ", "تماس", "عکس", "فیلم", "موسیقی",
        "آهنگ", "برنامه", "قرار", "ملاقات", "جلسه", "خرید", "بازار", "قیمت", "پول",
        "کارت", "بانک", "آدرس", "خیابان", "میدان", "شهر", "روستا", "سفر", "مسافرت",
        "ماشین", "قطار", "هواپیما", "هتل", "رزرو", "بلیط", "خبر", "مهم", "فوری",
        "لطفا", "جواب", "بده", "منتظرم", "دیر", "شد", "زود", "بیا", "مراقب", "خودت",
        "باش", "سلامت", "باشی", "خوش", "بگذره"
    ).distinct()

    val enWords: List<String> = listOf(
        "hello", "thanks", "thank", "please", "sorry", "welcome", "goodbye", "morning",
        "night", "today", "tomorrow", "yesterday", "now", "later", "maybe", "yes", "no",
        "okay", "sure", "great", "good", "bad", "beautiful", "happy", "birthday",
        "congratulations", "love", "miss", "you", "friend", "family", "home", "work",
        "school", "book", "food", "water", "coffee", "tea", "weather", "rain", "sun",
        "time", "week", "month", "year", "monday", "tuesday", "wednesday", "thursday",
        "friday", "saturday", "sunday", "message", "call", "photo", "music", "program",
        "meeting", "buy", "market", "price", "money", "card", "bank", "address", "street",
        "city", "travel", "car", "train", "plane", "hotel", "ticket", "news", "important",
        "urgent", "answer", "waiting", "careful", "health", "enjoy", "wonderful", "amazing",
        "awesome", "perfect", "really", "very", "much", "little", "always", "never",
        "sometimes", "people", "thing", "way", "day", "man", "world", "life", "hand",
        "part", "child", "eye", "woman", "place", "case", "point", "government", "company",
        "system", "number", "mother", "father", "brother", "sister"
    ).distinct()

    private fun tc(bg: String, key: String, special: String, accent: String) = ThemeColors(
        bg = Color.parseColor(bg),
        key = Color.parseColor(key),
        special = Color.parseColor(special),
        accent = Color.parseColor(accent)
    )

    val presets: List<KbThemePreset> = listOf(
        KbThemePreset(
            id = "eboard",
            nameFa = "Eboard",
            light = tc("#1e1e1e", "#1e1e1e", "#7a7a7a", "#0b4f6c"),
            dark = tc("#1e1e1e", "#1e1e1e", "#7a7a7a", "#0b4f6c")
        ),
        KbThemePreset(
            id = "purple",
            nameFa = "بنفش",
            light = tc("#efe9f7", "#fffbff", "#e3d9f2", "#6750a4"),
            dark = tc("#27222f", "#322c3d", "#241f30", "#cfbcff")
        ),
        KbThemePreset(
            id = "blue",
            nameFa = "آبی",
            light = tc("#e3ecfa", "#ffffff", "#c9dcf5", "#2f5fb3"),
            dark = tc("#1c2738", "#2a3a52", "#16202f", "#a8c7fa")
        ),
        KbThemePreset(
            id = "green",
            nameFa = "سبز",
            light = tc("#e2f2e4", "#ffffff", "#c4e6c9", "#2e7d32"),
            dark = tc("#1d2b20", "#2c4032", "#16241a", "#a5d6a7")
        ),
        KbThemePreset(
            id = "pink",
            nameFa = "صورتی",
            light = tc("#fde7f1", "#ffffff", "#f8c9dd", "#c2185b"),
            dark = tc("#33202a", "#472f3c", "#2a1a22", "#f8bbd0")
        ),
        KbThemePreset(
            id = "peach",
            nameFa = "نارنجی",
            light = tc("#fdeadd", "#fffaf5", "#f9d3b3", "#c75b12"),
            dark = tc("#33241a", "#473325", "#2a1d14", "#ffcc9e")
        ),
        KbThemePreset(
            id = "teal",
            nameFa = "فیروزه‌ای",
            light = tc("#dcf2f0", "#ffffff", "#b8e2de", "#00796b"),
            dark = tc("#17302d", "#244540", "#122622", "#80cbc4")
        ),
        KbThemePreset(
            id = "gray",
            nameFa = "خاکستری",
            light = tc("#e8e8ea", "#ffffff", "#d4d4d8", "#52525b"),
            dark = tc("#26262a", "#35353b", "#1d1d21", "#d4d4d8")
        ),
        KbThemePreset(
            id = "black",
            nameFa = "مشکی",
            light = tc("#171717", "#2b2b2b", "#0d0d0d", "#f5f5f5"),
            dark = tc("#101010", "#262626", "#050505", "#f5f5f5")
        ),
        KbThemePreset(
            id = "white",
            nameFa = "سفید",
            light = tc("#fafafa", "#ffffff", "#ececf0", "#3f3f46"),
            dark = tc("#e8e8e8", "#ffffff", "#d6d6da", "#27272a")
        )
    )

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

    /** Relative luminance matching Gboard_Keyboard_Fa_En.html formula. */
    fun relativeLuminance(color: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(Color.red(color)) +
            0.7152 * channel(Color.green(color)) +
            0.0722 * channel(Color.blue(color))
    }

    /** Returns dark ink (#211d2b) for light surfaces, white for dark surfaces. */
    fun inkFor(bgColor: Int): Int =
        if (relativeLuminance(bgColor) > 0.35) Color.parseColor("#211d2b") else Color.WHITE

    fun scaleColor(color: Int, factor: Double): Int {
        val r = (Color.red(color) * factor).roundToInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).roundToInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    fun blend(colorA: Int, colorB: Int, ratioB: Float): Int {
        val rB = ratioB.coerceIn(0f, 1f)
        val rA = 1f - rB
        return Color.rgb(
            (Color.red(colorA) * rA + Color.red(colorB) * rB).roundToInt(),
            (Color.green(colorA) * rA + Color.green(colorB) * rB).roundToInt(),
            (Color.blue(colorA) * rA + Color.blue(colorB) * rB).roundToInt()
        )
    }

    fun suggestionsFor(prefix: String, lang: String): List<String> {
        val words = if (lang == "fa") faWords else enWords
        val defaults = if (lang == "fa") faDefaults else enDefaults
        if (prefix.isBlank()) return defaults
        val lower = prefix.lowercase()
        val starts = words.filter {
            val w = it.lowercase()
            w.startsWith(lower) && w != lower
        }
        val contains = words.filter {
            val w = it.lowercase()
            !w.startsWith(lower) && w.contains(lower) && w != lower
        }
        val result = (starts + contains).take(3).toMutableList()
        for (d in defaults) {
            if (result.size >= 3) break
            if (!result.contains(d)) result.add(d)
        }
        return result.take(3)
    }
}
