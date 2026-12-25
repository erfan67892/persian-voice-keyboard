package ir.tinyasr.keyboard

import org.junit.Assert.assertEquals
import org.junit.Test

class GlossaryEngineTest {

    private val engine = GlossaryEngine(
        listOf(
            GlossaryRule("سی تی اسکن", "CT scan", "medical"),
            GlossaryRule("سی تی", "CT", "medical"),
            GlossaryRule("ام آر آی", "MRI", "medical"),
            GlossaryRule("اوریف", "ORIF", "medical"),
            GlossaryRule("اکسونوتمز", "Axonotmesis", "medical"),
            GlossaryRule("دی وی تی", "DVT", "medical"),
            GlossaryRule("پی دی اف", "PDF", "tech"),
            GlossaryRule("چت جی پی تی", "ChatGPT", "tech"),
            GlossaryRule("جی پی تی", "GPT", "tech"),
            GlossaryRule("وی پی ان", "VPN", "tech"),
            GlossaryRule("گیت هاب", "GitHub", "tech"),
            GlossaryRule("گیت", "Git", "tech")
        )
    )

    @Test
    fun longestPhraseMatchesFirst() {
        assertEquals("لطفاً CT scan را چک کن", engine.apply("لطفاً سی تی اسکن را چک کن"))
        assertEquals("فقط CT انجام شد", engine.apply("فقط سی تی انجام شد"))
        assertEquals("روی GitHub پوش کن", engine.apply("روی گیت هاب پوش کن"))
        assertEquals("با ChatGPT تست کردم", engine.apply("با چت جی پی تی تست کردم"))
    }

    @Test
    fun normalizesArabicVariantsAndZwnj() {
        assertEquals("MRI مغز انجام شد.", engine.apply("ام آر آي مغز انجام شد."))
        assertEquals("CT scan فوری است،", engine.apply("سی‌تی‌اسکن فوری است،"))
        assertEquals("فایل PDF آماده است.", engine.apply("فايل پي دي اف آماده است."))
        assertEquals("GitHub باز نشد", engine.apply("گیت‌هاب باز نشد"))
    }

    @Test
    fun avoidsPartialWordCorruption() {
        assertEquals("من گیتار می‌نوازم.", engine.apply("من گیتار می‌نوازم."))
        assertEquals("کتاب‌های خوبی خواندم.", engine.apply("کتاب‌های خوبی خواندم."))
        assertEquals("می‌خواهم فردا بروم.", engine.apply("می‌خواهم فردا بروم."))
    }

    @Test
    fun preservesCleanSpacingAndPunctuation() {
        assertEquals("بیمار DVT ندارد.", engine.apply("بیمار دی وی تی ندارد."))
        assertEquals("آیا MRI و ORIF لازم است؟", engine.apply("آیا ام آر آی و اوریف لازم است؟"))
    }

    @Test
    fun customRuleOverridesBuiltIn() {
        val custom = GlossaryEngine(
            listOf(
                GlossaryRule("گیت", "Git", "tech"),
                GlossaryRule("گیت", "Git VCS", "custom")
            )
        )
        assertEquals("با Git VCS کار می‌کنم", custom.apply("با گیت کار می‌کنم"))
    }
}
