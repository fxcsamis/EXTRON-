package com.jarvis.assistant.gaming.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent preferences for Monitor Overlay configuration, active Gaming/Balanced/Cooling
 * session markers, Gesture Lock, and External Cooler toggle.
 */
class GamingPreferencesStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _overlayConfig = MutableStateFlow(readOverlayConfig())
    val overlayConfig: StateFlow<OverlayConfig> = _overlayConfig.asStateFlow()

    private val _monitorEnabled = MutableStateFlow(prefs.getBoolean(KEY_MONITOR_ENABLED, false))
    val monitorEnabled: StateFlow<Boolean> = _monitorEnabled.asStateFlow()

    private val _activeRunMode = MutableStateFlow(
        GamingRunMode.entries.firstOrNull { it.key == prefs.getString(KEY_RUN_MODE, GamingRunMode.OFF.key) }
            ?: GamingRunMode.OFF
    )
    val activeRunMode: StateFlow<GamingRunMode> = _activeRunMode.asStateFlow()

    private val _activeGamePackage = MutableStateFlow(prefs.getString(KEY_ACTIVE_GAME_PKG, null))
    val activeGamePackage: StateFlow<String?> = _activeGamePackage.asStateFlow()

    private val _manualCoolerAttached = MutableStateFlow(prefs.getBoolean(KEY_MANUAL_COOLER, false))
    val manualCoolerAttached: StateFlow<Boolean> = _manualCoolerAttached.asStateFlow()

    private val _gestureLockActive = MutableStateFlow(prefs.getBoolean(KEY_GESTURE_LOCK, false))
    val gestureLockActive: StateFlow<Boolean> = _gestureLockActive.asStateFlow()

    private val _thermalOverrideEnabled = MutableStateFlow(prefs.getBoolean(KEY_THERMAL_OVERRIDE_ACTIVE, false))
    val thermalOverrideEnabled: StateFlow<Boolean> = _thermalOverrideEnabled.asStateFlow()

    private fun readOverlayConfig(): OverlayConfig {
        val layout = OverlayLayoutMode.entries.firstOrNull {
            it.key == prefs.getString(KEY_OVERLAY_LAYOUT, OverlayLayoutMode.COMPACT.key)
        } ?: OverlayLayoutMode.COMPACT
        val pres = OverlayPresentationMode.entries.firstOrNull {
            it.key == prefs.getString(KEY_OVERLAY_PRES, OverlayPresentationMode.SIMPLE.key)
        } ?: OverlayPresentationMode.SIMPLE
        val rawModules = prefs.getString(KEY_OVERLAY_MODULES, null)
        val modules = if (rawModules.isNullOrBlank()) {
            MetricModuleId.entries.toList()
        } else {
            rawModules.split(',')
                .mapNotNull { id -> MetricModuleId.entries.firstOrNull { it.id == id.trim() } }
                .ifEmpty { MetricModuleId.entries.toList() }
        }
        val rawTarget = prefs.getString(KEY_TARGETED_MODULES, "").orEmpty()
        val targeted = rawTarget.split(',')
            .mapNotNull { id -> MetricModuleId.entries.firstOrNull { it.id == id.trim() } }
            .toSet()

        return OverlayConfig(
            enabled = prefs.getBoolean(KEY_MONITOR_ENABLED, false),
            layoutMode = layout,
            presentationMode = pres,
            enabledModules = modules,
            targetedModules = targeted,
            posX = prefs.getInt(KEY_OVERLAY_X, 32),
            posY = prefs.getInt(KEY_OVERLAY_Y, 140),
            opacity = prefs.getFloat(KEY_OVERLAY_OPACITY, 0.88f),
            textScale = prefs.getFloat(KEY_OVERLAY_SCALE, 1.0f)
        )
    }

    fun updateOverlayConfig(transform: (OverlayConfig) -> OverlayConfig) {
        val next = transform(_overlayConfig.value)
        prefs.edit()
            .putString(KEY_OVERLAY_LAYOUT, next.layoutMode.key)
            .putString(KEY_OVERLAY_PRES, next.presentationMode.key)
            .putString(KEY_OVERLAY_MODULES, next.enabledModules.joinToString(",") { it.id })
            .putString(KEY_TARGETED_MODULES, next.targetedModules.joinToString(",") { it.id })
            .putInt(KEY_OVERLAY_X, next.posX)
            .putInt(KEY_OVERLAY_Y, next.posY)
            .putFloat(KEY_OVERLAY_OPACITY, next.opacity.coerceIn(0.4f, 1f))
            .putFloat(KEY_OVERLAY_SCALE, next.textScale.coerceIn(0.8f, 1.3f))
            .putBoolean(KEY_MONITOR_ENABLED, next.enabled)
            .apply()
        _overlayConfig.value = next
        _monitorEnabled.value = next.enabled
    }

    fun resetOverlayToDefault() {
        updateOverlayConfig {
            OverlayConfig(
                enabled = it.enabled,
                layoutMode = OverlayLayoutMode.COMPACT,
                presentationMode = OverlayPresentationMode.SIMPLE,
                enabledModules = MetricModuleId.entries.toList(),
                targetedModules = emptySet(),
                posX = 32,
                posY = 140,
                opacity = 0.88f,
                textScale = 1.0f
            )
        }
    }

    fun setMonitorEnabled(enabled: Boolean) {
        updateOverlayConfig { it.copy(enabled = enabled) }
    }

    fun setActiveRunMode(mode: GamingRunMode, gamePackage: String? = _activeGamePackage.value) {
        prefs.edit()
            .putString(KEY_RUN_MODE, mode.key)
            .putString(KEY_ACTIVE_GAME_PKG, if (mode == GamingRunMode.OFF) null else gamePackage)
            .apply()
        _activeRunMode.value = mode
        _activeGamePackage.value = if (mode == GamingRunMode.OFF) null else gamePackage
    }

    fun setManualCoolerAttached(attached: Boolean) {
        prefs.edit().putBoolean(KEY_MANUAL_COOLER, attached).apply()
        _manualCoolerAttached.value = attached
    }

    fun setGestureLockActive(active: Boolean) {
        prefs.edit().putBoolean(KEY_GESTURE_LOCK, active).apply()
        _gestureLockActive.value = active
    }

    fun setThermalOverrideActive(active: Boolean) {
        prefs.edit().putBoolean(KEY_THERMAL_OVERRIDE_ACTIVE, active).apply()
        _thermalOverrideEnabled.value = active
    }

    fun isCommandToggleEnabled(toggleKey: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean("cmd_toggle_$toggleKey", defaultValue)

    fun setCommandToggleEnabled(toggleKey: String, enabled: Boolean) {
        prefs.edit().putBoolean("cmd_toggle_$toggleKey", enabled).apply()
    }

    fun getTargetRefreshRateHz(): Int = prefs.getInt(KEY_REFRESH_HZ, 90)
    fun setTargetRefreshRateHz(hz: Int) {
        prefs.edit().putInt(KEY_REFRESH_HZ, hz.coerceIn(60, 144)).apply()
    }

    fun getDndPreviousFilter(): Int = prefs.getInt(KEY_DND_PREV_FILTER, -1)
    fun setDndPreviousFilter(filter: Int) {
        if (filter < 0) prefs.edit().remove(KEY_DND_PREV_FILTER).apply()
        else prefs.edit().putInt(KEY_DND_PREV_FILTER, filter).apply()
    }

    companion object {
        private const val PREFS_NAME = "arkitak_gaming_prefs"
        private const val KEY_MONITOR_ENABLED = "monitor_enabled"
        private const val KEY_OVERLAY_LAYOUT = "overlay_layout"
        private const val KEY_OVERLAY_PRES = "overlay_presentation"
        private const val KEY_OVERLAY_MODULES = "overlay_modules"
        private const val KEY_TARGETED_MODULES = "overlay_targeted_modules"
        private const val KEY_OVERLAY_X = "overlay_pos_x"
        private const val KEY_OVERLAY_Y = "overlay_pos_y"
        private const val KEY_OVERLAY_OPACITY = "overlay_opacity"
        private const val KEY_OVERLAY_SCALE = "overlay_scale"
        private const val KEY_RUN_MODE = "active_run_mode"
        private const val KEY_ACTIVE_GAME_PKG = "active_game_package"
        private const val KEY_MANUAL_COOLER = "manual_cooler_attached"
        private const val KEY_GESTURE_LOCK = "gesture_lock_active"
        private const val KEY_THERMAL_OVERRIDE_ACTIVE = "thermal_override_active"
        private const val KEY_REFRESH_HZ = "target_refresh_hz"
        private const val KEY_DND_PREV_FILTER = "dnd_prev_filter"

        @Volatile
        private var instance: GamingPreferencesStore? = null

        fun getInstance(context: Context): GamingPreferencesStore =
            instance ?: synchronized(this) {
                instance ?: GamingPreferencesStore(context.applicationContext).also { instance = it }
            }
    }
}
