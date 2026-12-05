/*
 * Adapted from AmniShield BaseBlocker
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.blocker

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

open class BaseBlocker(private val defaultCooldownMs: Long = 1_200L) {

    private val cooldowns = ConcurrentHashMap<String, Long>()

    @Volatile
    internal var clockOverrideMs: (() -> Long)? = null

    private fun nowElapsed(): Long = clockOverrideMs?.invoke() ?: SystemClock.elapsedRealtime()

    fun isInCooldown(key: String, cooldownMs: Long = defaultCooldownMs): Boolean {
        val last = cooldowns[key] ?: return false
        return (nowElapsed() - last) < cooldownMs
    }

    fun markCooldown(key: String) {
        cooldowns[key] = nowElapsed()
    }

    fun checkAndMarkCooldown(key: String, cooldownMs: Long = defaultCooldownMs): Boolean {
        if (isInCooldown(key, cooldownMs)) return true
        markCooldown(key)
        return false
    }

    fun clearCooldown(key: String) {
        cooldowns.remove(key)
    }

    open fun clearAllCooldowns() {
        cooldowns.clear()
    }
}
