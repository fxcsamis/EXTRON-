package com.jarvis.assistant.shizuku

import java.util.Locale

/**
 * Safety rules for raw shell commands that ARKITAK (or the voice model) wants to run through Shizuku.
 * DENY: could wipe or brick the phone: never run. CONFIRM: risky or hard to undo: only with the user's clear yes.
 * Everything else runs. Several commands joined with ; && | are each checked, the worst result wins.
 */
object ShizukuGuard {
    enum class Risk { SAFE, CONFIRM, DENY }
    class Verdict(val risk: Risk, val why: String)

    private val DENY = listOf(
        Regex("""\brm\s+(-[a-z]*\s+)*-?[a-z]*[rf][a-z]*\s+(-[a-z]*\s+)*/((system|data|vendor|product|odm|apex|boot|cache|sdcard|mnt|storage(/emulated(/0)?)?)(/\*)?)?\*?(\s|$)"""),
        Regex("""\bmkfs"""),
        Regex("""\bdd\b.*\bof=/dev/"""),
        Regex("""--wipe_data|--wipe-data|\bwipe\s+data|\bwipedata"""),
        Regex("""\bfastboot\b"""),
        Regex("""\breboot\s+(bootloader|recovery|edl|fastboot|sideload)"""),
        Regex("""\bbusybox\s+(rm|dd|mkfs)"""),
        Regex("""\bsetprop\s+persist\."""),
        Regex("""\bvdc\s+(cryptfs|volume\s+format)"""),
        Regex("""/dev/block/""")
    )

    private val CONFIRM = listOf(
        Regex("""^\s*(reboot|shutdown|poweroff)\b"""),
        Regex("""\bsvc\s+power\s+(reboot|shutdown)"""),
        Regex("""\bpm\s+(uninstall|clear|disable|disable-user|hide|suspend|trim-caches)\b"""),
        Regex("""\bcmd\s+package\s+(uninstall|clear|disable)"""),
        Regex("""\brm\b"""),
        Regex("""\brmdir\b"""),
        Regex("""\bmv\s+/"""),
        Regex("""\bwm\s+(size|density)"""),
        Regex("""\bsettings\s+put\s+(global|secure)\b"""),
        Regex("""\bcontent\s+(delete|update|insert)\b"""),
        Regex("""\bpm\s+(grant|revoke)\b"""),
        Regex("""\bappops\s+set\b"""),
        Regex("""\bcmd\s+appops\s+set\b"""),
        Regex("""\bam\s+force-stop\s+com\.android\.(systemui|phone|settings)"""),
        Regex("""\bcmd\s+(role|jobscheduler)\b""")
    )

    private val SPLIT = Regex("""\s*(;|&&|\|\||\||\n)\s*""")

    fun classify(command: String): Verdict {
        val full = command.lowercase(Locale.ROOT).trim()
        if (full.isEmpty()) return Verdict(Risk.DENY, "empty command")
        if (full.contains('`') || full.contains("$(")) return Verdict(Risk.CONFIRM, "it builds a command from another command")
        var worst = Verdict(Risk.SAFE, "")
        for (part in full.split(SPLIT).filter { it.isNotBlank() }) {
            DENY.firstOrNull { it.containsMatchIn(part) }?.let { return Verdict(Risk.DENY, "it could wipe or brick the phone ('${part.take(40)}')") }
            if (worst.risk == Risk.SAFE) {
                CONFIRM.firstOrNull { it.containsMatchIn(part) }?.let { worst = Verdict(Risk.CONFIRM, "it changes or removes things ('${part.take(40)}')") }
            }
        }
        return worst
    }
}
