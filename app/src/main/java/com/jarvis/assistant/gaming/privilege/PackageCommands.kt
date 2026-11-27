package com.jarvis.assistant.gaming.privilege

/**
 * Command text and result parsing for package suspension and app-ops.
 * Adapted from FrameX-Android (MIT) with ARKITAK hard self-protection:
 * the assistant's own package can never be suspended through this helper.
 */
object PackageCommands {
    private const val APP_OP_MARKER = "FXOP:"
    private const val SUSPEND_MARKER = "FXS|"
    private const val SUSPEND_PARALLELISM = 8
    private const val NOT_INSTALLED_PATTERN = "unknown target package|does not exist|not found"
    private const val UNSUPPORTED_PATTERN = "cannot suspend|is required|protected|privileged|device owner|admin|not allowed"

    /**
     * Keeps only valid Android package names and strips [selfPackage] (never allow ARKITAK to freeze itself).
     */
    fun validPackages(packages: Collection<String>, selfPackage: String? = null): List<String> {
        val selfNorm = ShellSanitizer.sanitizePackageName(selfPackage)
        return packages
            .mapNotNull { ShellSanitizer.sanitizePackageName(it) }
            .filter { pkg -> selfNorm == null || !pkg.equals(selfNorm, ignoreCase = false) }
            .distinct()
    }

    fun suspendScript(packages: List<String>, suspended: Boolean, selfPackage: String? = null): String {
        val valid = validPackages(packages, selfPackage)
        return valid.chunked(SUSPEND_PARALLELISM).joinToString("\n") { chunk ->
            chunk.joinToString("\n") { pkg ->
                "( out=\$(cmd package ${verb(suspended)} --user 0 $pkg 2>&1); rc=\$?; " +
                    "if echo \"\$out\" | grep -qiE '$NOT_INSTALLED_PATTERN'; then gone=1; else gone=0; fi; " +
                    "if echo \"\$out\" | grep -qiE '$UNSUPPORTED_PATTERN'; then unsup=1; else unsup=0; fi; " +
                    "echo \"$SUSPEND_MARKER$pkg|\$rc|\$gone|\$unsup\" ) &"
            } + "\nwait"
        }
    }

    inline fun applySuspend(
        packages: List<String>,
        suspended: Boolean,
        selfPackage: String? = null,
        run: (String) -> Pair<Int, String>
    ): SuspendOutcome {
        val valid = validPackages(packages, selfPackage)
        if (valid.isEmpty()) return SuspendOutcome(emptyList(), 0, emptyList())
        val (_, output) = run(suspendScript(valid, suspended, selfPackage))
        return parseSuspendReport(valid, output)
    }

    fun parseSuspendReport(packages: List<String>, output: String): SuspendOutcome {
        val results = output.lineSequence()
            .filter { it.startsWith(SUSPEND_MARKER) }
            .mapNotNull { line ->
                val parts = line.removePrefix(SUSPEND_MARKER).split('|')
                when (parts.size) {
                    3 -> parts[0] to Triple(parts[1], parts[2], "0")
                    4 -> parts[0] to Triple(parts[1], parts[2], parts[3])
                    else -> null
                }
            }
            .toMap()

        val failed = mutableListOf<String>()
        val unsupported = mutableListOf<String>()
        var succeeded = 0
        for (pkg in packages) {
            val result = results[pkg]
            when {
                result == null -> failed.add(pkg)
                result.first == "0" -> succeeded++
                result.second == "1" -> { /* not installed; skip */ }
                result.third == "1" -> unsupported.add(pkg)
                else -> failed.add(pkg)
            }
        }
        return SuspendOutcome(failed, succeeded, unsupported)
    }

    fun appOpBatch(packages: List<String>, opCode: Int, mode: Int, selfPackage: String? = null): String {
        val modeName = when (mode) {
            1 -> "ignore"
            2 -> "deny"
            else -> "allow"
        }
        return validPackages(packages, selfPackage).joinToString("; ") { pkg ->
            "cmd appops set $pkg $opCode $modeName >/dev/null 2>&1; echo $APP_OP_MARKER\$?"
        }
    }

    fun countAppOpSuccesses(output: String): Int =
        output.lineSequence().count { it.trim() == "${APP_OP_MARKER}0" }

    private fun verb(suspended: Boolean) = if (suspended) "suspend" else "unsuspend"
}
