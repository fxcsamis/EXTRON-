package com.jarvis.assistant.terminal

/**
 * Command risk analyzer. A command that matches a rule is NOT run until the user confirms it
 * (a dialog in the terminal screen, or an explicit "yes" when ARKITAK runs it for the user).
 */
object CommandRisk {

    data class Verdict(val needsConfirmation: Boolean, val reason: String = "")

    private val RULES: List<Pair<Regex, String>> = listOf(
        Regex("""(^|[;&|\s])rm\s+(-\S*\s+)*-\S*[rRf]""") to "deletes files recursively or by force",
        Regex("""\b(mkfs\S*|wipefs|fdisk|parted)\b""") to "can erase or repartition storage",
        Regex("""\bdd\s+[^|;]*\bof=""") to "writes raw data to a file or device",
        Regex("""(^|[;&|\s])(sudo|su|tsu)(\s|$)""") to "runs with elevated (root) privileges",
        Regex("""\b(curl|wget)\b[^|;]*\|\s*(sudo\s+)?\S*sh\b""") to "downloads a script and runs it immediately",
        Regex("""\bchmod\s+(-\S+\s+)*[0-7]?777\b|\bchown\s+(-\S+\s+)*-R\b|\bchmod\s+-R\b""") to "changes permissions broadly",
        Regex("""(^|[;&|\s])(reboot|shutdown|poweroff|halt)(\s|$)""") to "restarts or powers off the phone",
        Regex("""\bpm\s+(uninstall|clear|disable|disable-user)\b""") to "removes or resets an app",
        Regex("""\b(apt|apt-get|dpkg)\s+(-\S+\s+)*(remove|purge|autoremove)\b|\bpkg\s+(uninstall|remove|autoclean)\b""") to "removes packages",
        Regex("""\bgit\s+(push\s+[^;|&]*(--force|-f)\b|reset\s+--hard|clean\s+-\S*f)""") to "can rewrite or discard work",
        Regex("""\bgit\s+push\b|\bnpm\s+publish\b""") to "publishes your work to a remote server",
        Regex(""":\s*\(\s*\)\s*\{""") to "looks like a fork bomb",
        Regex(""">\s*/(dev|proc|sys|system|data)/""") to "writes to a protected system path"
    )

    /** Never run for the AI or the agent, even with permission. (You can still type such a command yourself.) */
    private val FORBIDDEN: List<Pair<Regex, String>> = listOf(
        Regex("""(^|[;&|\s])rm\s+(-\S+\s+)+(--no-preserve-root\s+)?(/|/\*|~|~/|~/\*|[$]HOME|[$]HOME/\*|[$]PREFIX|[$]PREFIX/\*|/data|/data/\*|/sdcard|/sdcard/\*|/storage|/storage/\*)(\s|$)""") to "would erase the whole phone, home folder or Termux environment",
        Regex("""\bmkfs\S*|\bwipefs\b""") to "formats storage",
        Regex("""\bdd\s+[^|;]*\bof=/dev/""") to "writes raw data to a device",
        Regex(""":\s*\(\s*\)\s*\{""") to "is a fork bomb",
        Regex("""\bpm\s+(uninstall|clear|disable\S*)\s+(com\.termux|com\.arkitak\.assistant)""") to "would remove Termux or ARKITAK"
    )

    fun forbidden(command: String): String? {
        for ((rule, reason) in FORBIDDEN) if (rule.containsMatchIn(command)) return reason
        return null
    }

    private val NMAP = Regex("""(^|[;&|\s])nmap(\s|$)""")
    private val NMAP_INFO = Regex("""\s(--version|-V|-h|--help)(\s|$)""")
    private val IPV4 = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")

    private fun isPrivate(o: List<Int>): Boolean =
        o[0] == 10 || o[0] == 127 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168)

    /** Scanning is fine on your own network; anything else (public IPs, host names) needs a clear yes. */
    private fun nmapOutsideLocalNetwork(command: String): Boolean {
        if (!NMAP.containsMatchIn(command) || NMAP_INFO.containsMatchIn(command)) return false
        val targets = IPV4.findAll(command).map { m -> m.groupValues.drop(1).map { it.toIntOrNull() ?: 999 } }.toList()
        if (targets.isEmpty()) return true
        return targets.any { !isPrivate(it) }
    }

    fun assess(command: String): Verdict {
        for ((rule, reason) in RULES) {
            if (rule.containsMatchIn(command)) return Verdict(true, reason)
        }
        if (nmapOutsideLocalNetwork(command)) {
            return Verdict(true, "scans addresses outside your own local network (only scan networks you own or may test)")
        }
        return Verdict(false)
    }
}
