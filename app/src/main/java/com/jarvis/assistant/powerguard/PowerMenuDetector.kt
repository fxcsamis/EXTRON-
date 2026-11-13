package com.jarvis.assistant.powerguard

import java.util.Locale

/** Recognises the system power menu ("Power off / Restart ...") from the texts and view ids of a window. */
object PowerMenuDetector {
    private val OFF = listOf(
        "power off", "poweroff", "switch off", "shut down", "shutdown", "turn off",
        "পাওয়ার অফ", "বন্ধ করুন", "স্যুইচ অফ", "पावर ऑफ", "स्विच ऑफ", "बंद करें"
    )
    private val RESTART = listOf(
        "restart", "reboot", "রিস্টার্ট", "রিবুট", "পুনরায় চালু", "रीस्टार्ट", "रीबूट", "पुनः आरंभ"
    )
    private val EXTRA = listOf("emergency", "জরুরি", "आपातकालीन")

    /** The power menu lives in the system UI (or the "android" system package on older versions). */
    fun isSystemUiPackage(pkg: String): Boolean = pkg == "android" || pkg.contains("systemui")

    fun looksLikePowerMenu(texts: List<String>, ids: List<String>): Boolean {
        val all = texts.joinToString(" | ").lowercase(Locale.ROOT)
        val idHit = ids.any {
            val l = it.lowercase(Locale.ROOT)
            l.contains("global_actions") || l.contains("globalactions") || l.contains("power_menu") || l.contains("powermenu")
        }
        if (idHit) return true
        val off = OFF.any { all.contains(it) }
        val restart = RESTART.any { all.contains(it) }
        val extra = EXTRA.any { all.contains(it) }
        return off && (restart || extra)
    }
}
