package com.jarvis.assistant.gaming.catalog

import com.jarvis.assistant.gaming.privilege.ShellSanitizer

/**
 * Validated, fixed allowlist of system/gaming tuning commands adapted from FrameX-Android (`GamingCommandCatalog.kt`, MIT).
 * Arbitrary shell strings from untrusted callers are never accepted.
 */
object GamingCommandCatalog {

    val entries: List<CommandEntry> = listOf(
        // -------------------- COMMON SECTION --------------------
        CommandEntry(
            target = CommandTarget.SettingsKey(SettingsTable.GLOBAL, "window_animation_scale"),
            section = CommandSection.COMMON,
            title = "Disable Window Animations",
            bnDescription = "উইন্ডো অ্যানিমেশন বন্ধ করে অ্যাপ ও গেম সুইচ দ্রুত করে (সেশন শেষে আগের মানে ফিরে যাবে)।",
            requiredPermissionLabel = "Shizuku / Root",
            risk = CommandRisk.SAFE,
            toggle = CommandToggle.ANIMATION_SCALE,
            restore = RestorePolicy.RESTORE_BASELINE,
            value = { "0" }
        ),
        CommandEntry(
            target = CommandTarget.SettingsKey(SettingsTable.GLOBAL, "transition_animation_scale"),
            section = CommandSection.COMMON,
            title = "Disable Transition Animations",
            bnDescription = "স্ক্রিন ট্রানজিশন ডিলে কমিয়ে তাৎক্ষণিক UI রেসপন্স দেয়।",
            requiredPermissionLabel = "Shizuku / Root",
            risk = CommandRisk.SAFE,
            toggle = CommandToggle.ANIMATION_SCALE,
            restore = RestorePolicy.RESTORE_BASELINE,
            value = { "0" }
        ),
        CommandEntry(
            target = CommandTarget.SettingsKey(SettingsTable.GLOBAL, "animator_duration_scale"),
            section = CommandSection.COMMON,
            title = "Ultra-Fast Animator Scale",
            bnDescription = "অ্যানিমেটর ডিউরেশন ০.৫x করে ফ্রেম ট্রানজিশন দ্রুত করে।",
            requiredPermissionLabel = "Shizuku / Root",
            risk = CommandRisk.SAFE,
            toggle = CommandToggle.ANIMATION_SCALE,
            restore = RestorePolicy.RESTORE_BASELINE,
            value = { "0.5" }
        ),
        CommandEntry(
            target = CommandTarget.SettingsKey(SettingsTable.SYSTEM, "peak_refresh_rate"),
            section = CommandSection.COMMON,
            title = "Lock Peak Refresh Rate",
            bnDescription = "গেমের জন্য সর্বোচ্চ রিফ্রেশ রেট (যেমন 90/120 Hz) সেট করে এবং বন্ধ হলে রিস্টোর করে।",
            requiredPermissionLabel = "WRITE_SETTINGS / Shizuku",
            risk = CommandRisk.SAFE,
            toggle = CommandToggle.REFRESH_RATE_LOCK,
            restore = RestorePolicy.RESTORE_BASELINE,
            value = { it.refreshRateHz.toString() }
        ),
        CommandEntry(
            target = CommandTarget.SettingsKey(SettingsTable.SYSTEM, "min_refresh_rate"),
            section = CommandSection.COMMON,
            title = "Lock Minimum Refresh Rate",
            bnDescription = "রিফ্রেশ রেট হঠাৎ নেমে ল্যাগ হওয়া কমাতে মিনিমাম রিফ্রেশ রেট ধরে রাখে।",
            requiredPermissionLabel = "WRITE_SETTINGS / Shizuku",
            risk = CommandRisk.SAFE,
            toggle = CommandToggle.REFRESH_RATE_LOCK,
            restore = RestorePolicy.RESTORE_BASELINE,
            value = { it.refreshRateHz.toString() }
        ),
        CommandEntry(
            target = CommandTarget.SettingsKey(SettingsTable.SYSTEM, "touch_response_speed"),
            section = CommandSection.COMMON,
            title = "Touch Response Boost",
            bnDescription = "টাচ রেসপন্স সেন্সিটিভিটি বাড়িয়ে গেমিং টাচ লেটেন্সি কমায়।",
            requiredPermissionLabel = "WRITE_SETTINGS / Shizuku",
            risk = CommandRisk.SAFE,
            toggle = CommandToggle.TOUCH_BOOST,
            restore = RestorePolicy.RESTORE_BASELINE,
            value = { "2" }
        ),

        // -------------------- GENERIC / SYSTEM & NETWORK SECTION --------------------
        CommandEntry(
            target = CommandTarget.ServiceCommand(
                stableId = "ram_trim_running",
                activate = { "am trim-memory-all RUNNING_LOW" },
                fixedRevert = null
            ),
            section = CommandSection.GENERIC,
            title = "Memory Pressure Trim",
            bnDescription = "অব্যবহৃত ব্যাকগ্রাউন্ড ক্যাশ মেমোরি পরিষ্কার করে গেমের জন্য RAM খালি করে।",
            requiredPermissionLabel = "Shizuku / Root",
            risk = CommandRisk.SAFE,
            toggle = CommandToggle.RAM_TRIM,
            restore = RestorePolicy.NONE
        ),
        CommandEntry(
            target = CommandTarget.ServiceCommand(
                stableId = "cpu_priority_bg_restriction",
                activate = { ctx ->
                    val pkg = ShellSanitizer.sanitizePackageName(ctx.packageOrDefault) ?: return@ServiceCommand null
                    "cmd activity set-bg-restriction-level --user 0 $pkg unrestricted"
                },
                fixedRevert = { ctx ->
                    val pkg = ShellSanitizer.sanitizePackageName(ctx.packageOrDefault) ?: return@ServiceCommand null
                    "cmd activity set-bg-restriction-level --user 0 $pkg adaptive_bucket"
                }
            ),
            section = CommandSection.GENERIC,
            title = "Unrestricted Game Background Bucket",
            bnDescription = "টার্গেট গেমকে হাই-প্রায়োরিটি অ্যাপ বাকেটে রাখে যাতে OS হঠাৎ মেমোরি সীমিত না করে।",
            requiredPermissionLabel = "Shizuku / Root",
            risk = CommandRisk.MEDIUM,
            toggle = CommandToggle.CPU_PRIORITY_LOCK,
            need = Need.PACKAGE
        ),
        CommandEntry(
            target = CommandTarget.ServiceCommand(
                stableId = "cpu_priority_standby_bucket",
                activate = { ctx ->
                    val pkg = ShellSanitizer.sanitizePackageName(ctx.packageOrDefault) ?: return@ServiceCommand null
                    "am set-standby-bucket --user 0 $pkg active"
                },
                fixedRevert = { ctx ->
                    val pkg = ShellSanitizer.sanitizePackageName(ctx.packageOrDefault) ?: return@ServiceCommand null
                    "am set-standby-bucket --user 0 $pkg working_set"
                }
            ),
            section = CommandSection.GENERIC,
            title = "Force Active Standby Bucket",
            bnDescription = "টার্গেট গেম অ্যাপকে 'active' মোডে রাখে যাতে স্লিপ বা Doze-এ না যায়।",
            requiredPermissionLabel = "Shizuku / Root",
            risk = CommandRisk.MEDIUM,
            toggle = CommandToggle.CPU_PRIORITY_LOCK,
            need = Need.PACKAGE
        ),
        CommandEntry(
            target = CommandTarget.ServiceCommand(
                stableId = "network_deviceidle_whitelist",
                activate = { ctx ->
                    val pkg = ShellSanitizer.sanitizePackageName(ctx.packageOrDefault) ?: return@ServiceCommand null
                    "cmd deviceidle whitelist +$pkg"
                },
                fixedRevert = { ctx ->
                    val pkg = ShellSanitizer.sanitizePackageName(ctx.packageOrDefault) ?: return@ServiceCommand null
                    "cmd deviceidle whitelist -$pkg"
                }
            ),
            section = CommandSection.GENERIC,
            title = "Doze Network Priority Whitelist",
            bnDescription = "টার্গেট গেমকে ব্যাটারি ডোজ রেস্ট্রিকশন থেকে মুক্ত রেখে পিং স্থিতিশীল রাখে।",
            requiredPermissionLabel = "Shizuku / Root",
            risk = CommandRisk.MEDIUM,
            toggle = CommandToggle.NETWORK_FIREWALL,
            need = Need.PACKAGE
        ),
        CommandEntry(
            target = CommandTarget.ServiceCommand(
                stableId = "network_restrict_bg_whitelist",
                activate = { ctx ->
                    if (ctx.uid <= 0) null else "cmd netpolicy add restrict-background-whitelist ${ctx.uid}"
                },
                fixedRevert = { ctx ->
                    if (ctx.uid <= 0) null else "cmd netpolicy remove restrict-background-whitelist ${ctx.uid}"
                }
            ),
            section = CommandSection.GENERIC,
            title = "Unrestricted Background Data (Game)",
            bnDescription = "ডেটা সেভার মোডে থাকলেও টার্গেট গেমের নেটওয়ার্ক প্যাকেট আটকে যাওয়া বন্ধ করে।",
            requiredPermissionLabel = "Shizuku / Root",
            risk = CommandRisk.MEDIUM,
            toggle = CommandToggle.NETWORK_FIREWALL,
            need = Need.PACKAGE_AND_UID
        ),

        // -------------------- EXPERIMENTAL SECTION --------------------
        CommandEntry(
            target = CommandTarget.ServiceCommand(
                stableId = "fixed_performance_mode",
                activate = { "cmd power set-fixed-performance-mode-enabled true" },
                fixedRevert = { "cmd power set-fixed-performance-mode-enabled false" }
            ),
            section = CommandSection.EXPERIMENTAL,
            title = "Android Fixed Performance Mode",
            bnDescription = "প্রসেসর ও GPU ক্লক স্থায়ীভাবে হাই পারফরম্যান্সে রাখে। এতে ব্যাটারি ও তাপ দ্রুত বাড়তে পারে।",
            requiredPermissionLabel = "Shizuku / Root (Android 11+)",
            risk = CommandRisk.EXPERIMENTAL_CONFIRM,
            toggle = CommandToggle.FIXED_PERFORMANCE_MODE
        ),
        CommandEntry(
            target = CommandTarget.ServiceCommand(
                stableId = "phantom_proc_max_override",
                activate = { "device_config put activity_manager max_phantom_processes 2147483647" },
                fixedRevert = { "device_config delete activity_manager max_phantom_processes" }
            ),
            section = CommandSection.EXPERIMENTAL,
            title = "Disable Phantom Process Killer",
            bnDescription = "Android 12+ ব্যাকগ্রাউন্ড ফ্যান্টম প্রসেস কিলার বন্ধ করে যাতে ভারী গেম/সেশন কিল না হয়।",
            requiredPermissionLabel = "Shizuku / Root (Android 12+)",
            risk = CommandRisk.EXPERIMENTAL_CONFIRM,
            toggle = CommandToggle.PHANTOM_PROC_KILLER
        ),
        CommandEntry(
            target = CommandTarget.ServiceCommand(
                stableId = CommandEntry.THERMAL_OVERRIDE_STABLE_ID,
                activate = { "cmd thermalservice override-status 0" },
                fixedRevert = { "cmd thermalservice reset" }
            ),
            section = CommandSection.EXPERIMENTAL,
            title = "Thermal Throttling Override (DANGER)",
            bnDescription = "সতর্কতা: শুধুমাত্র ওনার স্পষ্ট নির্দেশ দিলে Android থার্মাল থ্রটলিং সাময়িক বন্ধ করে। ফোন অতিরিক্ত গরম হলে ARKITAK নিজ থেকে এটি রিসেট করবে।",
            requiredPermissionLabel = "Shizuku / Root + Explicit Owner Confirm",
            risk = CommandRisk.EXPERIMENTAL_CONFIRM,
            toggle = CommandToggle.THERMAL_OVERRIDE // Disabled by default! Never runs automatically.
        )
    )

    fun findById(id: String): CommandEntry? = entries.firstOrNull { it.id == id }
}
