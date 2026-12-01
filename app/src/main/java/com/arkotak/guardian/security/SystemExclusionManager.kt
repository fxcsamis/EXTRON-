/*
 * Adapted from AmniShield SystemExclusionManager
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkotak.guardian.security

import android.content.Context
import android.view.inputmethod.InputMethodManager
import com.arkotak.guardian.core.AppCategoryClassifier
import com.arkotak.guardian.data.GuardianAppCategory
import com.arkotak.guardian.data.GuardianRepository
import com.jarvis.assistant.lifemonitor.LifeMonitorPreferences

object SystemExclusionManager {

    private val CORE_EXEMPT_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.phone",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.incallui",
        "com.android.emergency",
        "com.android.server.telecom",
        "com.android.contacts",
        "com.google.android.contacts",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.settings",
        "com.google.android.apps.safetyhub",
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.android.deskclock",
        "com.google.android.deskclock"
    )

    private val ESSENTIAL_CATEGORIES = setOf(GuardianAppCategory.ESSENTIAL)

    fun isSystemOrLauncherExcluded(context: Context, packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isBlank()) return true
        if (pkg == context.packageName) return true
        if (pkg in CORE_EXEMPT_PACKAGES) return true
        if (pkg in LifeMonitorPreferences.getLauncherPackages(context)) return true
        if (isEnabledInputMethod(context, pkg)) return true
        if (pkg.contains("inputmethod", ignoreCase = true) || pkg.contains("keyboard", ignoreCase = true)) {
            return true
        }
        return false
    }

    fun isEssentialForSafety(context: Context, packageName: String, allowUserRulesToOverride: Boolean = true): Boolean {
        val pkg = packageName.trim()
        if (isSystemOrLauncherExcluded(context, pkg)) return true
        val repo = GuardianRepository.getInstance(context)
        if (repo.isPackageAllowlistedCached(pkg)) return true
        if (allowUserRulesToOverride) {
            val explicitRule = repo.getCachedAppRule(pkg)
            if (explicitRule != null && explicitRule.isBlocked) {
                // User explicitly locked a non-core package; allow if not emergency dialer
                return false
            }
        }
        val cat = AppCategoryClassifier.classify(pkg, repo.resolveAppLabel(pkg))
        return cat in ESSENTIAL_CATEGORIES
    }

    private fun isEnabledInputMethod(context: Context, packageName: String): Boolean = try {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.enabledInputMethodList?.any { it.packageName == packageName } == true
    } catch (_: Throwable) {
        false
    }
}
