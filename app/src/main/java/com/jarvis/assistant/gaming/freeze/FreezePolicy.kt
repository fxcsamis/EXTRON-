package com.jarvis.assistant.gaming.freeze

import com.jarvis.assistant.gaming.privilege.ShellSanitizer

/**
 * Pure, unit-testable policy governing which packages can be frozen/suspended.
 *
 * Security & Safety Invariants:
 * 1. ARKITAK (`selfPackage`) is ALWAYS immune and can NEVER be frozen or hidden via any flow.
 * 2. Critical Android runtime packages (SystemUI, Settings, Android, active IME, active Launcher,
 *    Shizuku helper, SMS) are always protected.
 * 3. Dialer / Phone / Telecom / Contacts remain PROTECTED BY DEFAULT so calls from saved contacts
 *    continue to ring normally, UNLESS the owner explicitly enables `includePhoneOverride = true`.
 */
object FreezePolicy {

    enum class ProtectionReason {
        NONE,
        SELF_ARKITAK,
        CORE_ANDROID_SYSTEM,
        LAUNCHER_OR_KEYBOARD,
        SHIZUKU_BRIDGE,
        PHONE_DIALER_DEFAULT_SAFE,
        EMERGENCY_OR_SMS
    }

    private val CORE_IMMUTABLE_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.shell",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.android.providers.settings",
        "com.android.providers.contacts",
        "com.android.providers.telephony",
        "moe.shizuku.privileged.api"
    )

    private val PHONE_DIALER_KEYWORDS = listOf(
        "dialer", "telecom", "incallui", "server.telecom", "callui", "contacts", ".phone", "com.android.phone"
    )

    private val ESSENTIAL_SYSTEM_KEYWORDS = listOf(
        "systemui", "inputmethod", "keyboard", "gboard", "swiftkey", "deskclock", "alarm",
        "emergency", "cellbroadcast", "permissioncontroller", "packageinstaller"
    )

    private val SMS_KEYWORDS = listOf("messaging", "mms", "sms")

    fun classifyProtection(
        packageName: String,
        selfPackage: String,
        defaultLauncherPkg: String? = null,
        defaultImePkg: String? = null,
        defaultDialerPkg: String? = null,
        includePhoneOverride: Boolean = false
    ): ProtectionReason {
        val pkg = ShellSanitizer.sanitizePackageName(packageName) ?: return ProtectionReason.CORE_ANDROID_SYSTEM
        val self = ShellSanitizer.sanitizePackageName(selfPackage)

        // Rule 1: ARKITAK self-immunity (CANNOT be overridden!)
        if (self != null && pkg == self) return ProtectionReason.SELF_ARKITAK
        if (pkg == "com.arkitak.assistant" || pkg == "com.jarvis.assistant") {
            return ProtectionReason.SELF_ARKITAK
        }

        // Rule 2: Shizuku & Core System
        if (pkg == "moe.shizuku.privileged.api") return ProtectionReason.SHIZUKU_BRIDGE
        if (pkg in CORE_IMMUTABLE_PACKAGES) return ProtectionReason.CORE_ANDROID_SYSTEM

        // Rule 3: Launcher & Input Method
        if (!defaultLauncherPkg.isNullOrBlank() && pkg == defaultLauncherPkg) {
            return ProtectionReason.LAUNCHER_OR_KEYBOARD
        }
        if (!defaultImePkg.isNullOrBlank() && pkg == defaultImePkg) {
            return ProtectionReason.LAUNCHER_OR_KEYBOARD
        }
        val lower = pkg.lowercase()
        if (ESSENTIAL_SYSTEM_KEYWORDS.any { lower.contains(it) }) {
            return ProtectionReason.CORE_ANDROID_SYSTEM
        }
        if (SMS_KEYWORDS.any { lower.contains(it) }) {
            return ProtectionReason.EMERGENCY_OR_SMS
        }

        // Rule 4: Phone / Dialer protection unless owner explicitly turns Phone freeze override ON
        val isPhoneApp = (!defaultDialerPkg.isNullOrBlank() && pkg == defaultDialerPkg) ||
            PHONE_DIALER_KEYWORDS.any { lower.contains(it) }
        if (isPhoneApp && !includePhoneOverride) {
            return ProtectionReason.PHONE_DIALER_DEFAULT_SAFE
        }

        return ProtectionReason.NONE
    }

    fun canFreezePackage(
        packageName: String,
        selfPackage: String,
        defaultLauncherPkg: String? = null,
        defaultImePkg: String? = null,
        defaultDialerPkg: String? = null,
        includePhoneOverride: Boolean = false,
        activeGamePackage: String? = null
    ): Boolean {
        if (!activeGamePackage.isNullOrBlank() && packageName == activeGamePackage) return false
        return classifyProtection(
            packageName = packageName,
            selfPackage = selfPackage,
            defaultLauncherPkg = defaultLauncherPkg,
            defaultImePkg = defaultImePkg,
            defaultDialerPkg = defaultDialerPkg,
            includePhoneOverride = includePhoneOverride
        ) == ProtectionReason.NONE
    }

    fun filterFreezablePackages(
        candidates: Collection<String>,
        selfPackage: String,
        defaultLauncherPkg: String? = null,
        defaultImePkg: String? = null,
        defaultDialerPkg: String? = null,
        includePhoneOverride: Boolean = false,
        activeGamePackage: String? = null
    ): Pair<List<String>, Map<String, ProtectionReason>> {
        val allowed = mutableListOf<String>()
        val blocked = LinkedHashMap<String, ProtectionReason>()
        for (raw in candidates.distinct()) {
            val sanitized = ShellSanitizer.sanitizePackageName(raw)
            if (sanitized == null) {
                blocked[raw] = ProtectionReason.CORE_ANDROID_SYSTEM
                continue
            }
            if (!activeGamePackage.isNullOrBlank() && sanitized == activeGamePackage) {
                blocked[sanitized] = ProtectionReason.CORE_ANDROID_SYSTEM
                continue
            }
            val reason = classifyProtection(
                packageName = sanitized,
                selfPackage = selfPackage,
                defaultLauncherPkg = defaultLauncherPkg,
                defaultImePkg = defaultImePkg,
                defaultDialerPkg = defaultDialerPkg,
                includePhoneOverride = includePhoneOverride
            )
            if (reason == ProtectionReason.NONE) allowed += sanitized
            else blocked[sanitized] = reason
        }
        return allowed to blocked
    }
}
