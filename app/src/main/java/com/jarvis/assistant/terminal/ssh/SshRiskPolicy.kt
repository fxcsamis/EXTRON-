package com.jarvis.assistant.terminal.ssh

import com.jarvis.assistant.terminal.CommandRisk

/**
 * Remote SSH Command Risk Gate.
 *
 * Guarantees full parity with local [CommandRisk] (every command blocked or requiring confirmation
 * locally is ALSO blocked or confirmation-gated remotely) AND enforces stricter remote safeguards
 * around SSH key/auth tampering, remote service/firewall control, destructive deletions, and exfiltration.
 */
object SshRiskPolicy {

    data class SshRiskVerdict(
        val allowed: Boolean,
        val needsConfirmation: Boolean,
        val forbidden: Boolean,
        val reason: String = "",
        val enforcedStricterRemoteRule: Boolean = false
    )

    private val REMOTE_FORBIDDEN: List<Pair<Regex, String>> = listOf(
        Regex("""(^|[;&|\s])rm\s+(-\S*\s+)*(\S*\s+)?(/etc|/boot|/usr|/var|/lib|/bin|/sbin|/root|/dev|/proc|/sys)(/\S*)?(\s|$)""") to
            "would delete critical remote system directories",
        Regex("""(^|[;&|\s])(rm|shred|truncate|mv)\b[^;|&]*(authorized_keys|sshd_config|/etc/ssh)""") to
            "would destroy or tamper with remote SSH daemon/key configuration",
        Regex(""">\s*(~?/\.ssh/authorized_keys|/etc/ssh/sshd_config|/etc/passwd|/etc/shadow|/etc/sudoers)""") to
            "would overwrite remote authentication or SSH access files",
        Regex("""\b(cat|head|tail|less|more|grep|scp|rsync|curl|wget|nc)\b[^;|&]*(/etc/shadow|/etc/gshadow|\.ssh/id_(rsa|ed25519|ecdsa|dsa)\b)""") to
            "attempts to read or exfiltrate sensitive remote shadow credentials or private SSH keys",
        Regex("""\b(systemctl|service)\s+(stop|disable|mask)\s+(ssh|sshd|openssh)\b""") to
            "would lock you out by stopping or disabling the remote SSH server",
        Regex("""\b(bash|sh|zsh)\s+-i\s+>&\s*/dev/tcp/|\b(nc|ncat|socat)\b[^;|&]*\s(-e|exec:)""") to
            "looks like an interactive reverse shell"
    )

    private val REMOTE_CONFIRM_RULES: List<Pair<Regex, String>> = listOf(
        Regex("""(^|[;&|\s])rm(\s|$)""") to "deletes files on the remote server",
        Regex("""\b(systemctl|service)\s+(start|stop|restart|reload|enable|disable|mask)\b""") to
            "modifies a running remote service",
        Regex("""\b(kill|pkill|killall)\b""") to "terminates processes on the remote server",
        Regex("""\b(ufw|iptables|ip6tables|nft|firewall-cmd)\b""") to "changes remote firewall rules",
        Regex("""\b(useradd|userdel|usermod|groupadd|groupdel|passwd|chpasswd|visudo)\b""") to
            "modifies remote users or sudo privileges",
        Regex("""\b(apt|apt-get|yum|dnf|pacman|apk|pip|pip3|npm|yarn|pnpm)\s+(-\S+\s+)*(install|remove|purge|upgrade|dist-upgrade|autoremove|uninstall)\b""") to
            "installs, removes, or upgrades remote packages",
        Regex("""\b(docker|podman)\s+(rm|rmi|stop|kill|prune|system\s+prune|exec|run)\b""") to
            "modifies or executes remote containers",
        Regex("""\bcrontab\b|\bmv\b|\bcp\s+(-\S+\s+)*\S+\s+/etc/""") to
            "modifies remote schedules, files, or system configuration",
        Regex("""\btee\b|>{1,2}\s*\S+""") to "writes or overwrites files on the remote server"
    )

    fun assess(command: String): SshRiskVerdict {
        val clean = command.trim()
        if (clean.isEmpty()) {
            return SshRiskVerdict(
                allowed = false,
                needsConfirmation = false,
                forbidden = true,
                reason = "Remote command is empty.",
                enforcedStricterRemoteRule = true
            )
        }

        // 1. Local CommandRisk forbidden parity
        CommandRisk.forbidden(clean)?.let { localReason ->
            return SshRiskVerdict(
                allowed = false,
                needsConfirmation = false,
                forbidden = true,
                reason = localReason,
                enforcedStricterRemoteRule = false
            )
        }

        // 2. Stricter remote forbidden checks
        for ((rule, reason) in REMOTE_FORBIDDEN) {
            if (rule.containsMatchIn(clean)) {
                return SshRiskVerdict(
                    allowed = false,
                    needsConfirmation = false,
                    forbidden = true,
                    reason = reason,
                    enforcedStricterRemoteRule = true
                )
            }
        }

        // 3. Local CommandRisk confirmation parity
        val localVerdict = CommandRisk.assess(clean)
        if (localVerdict.needsConfirmation) {
            return SshRiskVerdict(
                allowed = false,
                needsConfirmation = true,
                forbidden = false,
                reason = localVerdict.reason,
                enforcedStricterRemoteRule = false
            )
        }

        // 4. Stricter remote confirmation checks
        for ((rule, reason) in REMOTE_CONFIRM_RULES) {
            if (rule.containsMatchIn(clean)) {
                return SshRiskVerdict(
                    allowed = false,
                    needsConfirmation = true,
                    forbidden = false,
                    reason = reason,
                    enforcedStricterRemoteRule = true
                )
            }
        }

        return SshRiskVerdict(allowed = true, needsConfirmation = false, forbidden = false)
    }

    fun evaluateForExecution(command: String, confirmed: Boolean): SshRiskVerdict {
        val verdict = assess(command)
        if (verdict.forbidden) return verdict
        if (verdict.needsConfirmation && !confirmed) return verdict
        return verdict.copy(allowed = true)
    }
}
